#define VK_USE_PLATFORM_ANDROID_KHR

#include <android/log.h>
#include <jni.h>
#include <vulkan/vulkan.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "SceneBridgeInternal.h"

import sr.scene_wallpaper;

namespace {

using mirage_scene_jni::configureDiagnosticCache;
using mirage_scene_jni::ensureBridgeJni;
using mirage_scene_jni::ensureGlslangProcess;
using mirage_scene_jni::ensureRstdLogger;
using mirage_scene_jni::guarded;
using mirage_scene_jni::HandleRegistry;
using mirage_scene_jni::isDirectBufferReadOnly;
using mirage_scene_jni::JniLocalRef;
using mirage_scene_jni::jstringToStdString;
using mirage_scene_jni::kLogTag;

constexpr jint kBakeErrInvalidOrClosed = -1;
constexpr jint kBakeErrTimeout = -2;
constexpr jint kBakeErrFrameMismatch = -3;
constexpr jint kBakeErrInternalOrJni = -4;

struct BakeSink {
    std::mutex mutex;
    std::vector<uint8_t> pixels;
    uint32_t width{0};
    uint32_t height{0};
};

struct ActiveBakeSinkState {
    std::mutex mutex;
    std::shared_ptr<BakeSink> sink;
};

// Intentionally leaked process-lifetime state: detached bake teardown threads may outlive static
// destructors.
ActiveBakeSinkState& activeBakeSinkState() {
    static auto* const state = new ActiveBakeSinkState();
    return *state;
}

void onBakeLiveFrame(const uint8_t* rgba, uint32_t width, uint32_t height, void*) {
    if (rgba == nullptr || width == 0 || height == 0 || width > 8192u || height > 8192u) {
        return;
    }
    try {
        std::shared_ptr<BakeSink> sink;
        {
            auto& sink_state = activeBakeSinkState();
            std::lock_guard<std::mutex> lock(sink_state.mutex);
            sink = sink_state.sink;
        }
        if (!sink) {
            return;
        }
        const size_t byte_count = static_cast<size_t>(width) * static_cast<size_t>(height) * 4u;
        std::lock_guard<std::mutex> lock(sink->mutex);
        sink->pixels.assign(rgba, rgba + byte_count);
        sink->width = width;
        sink->height = height;
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "onBakeLiveFrame: allocation failed");
    }
}

void setActiveBakeSink(std::shared_ptr<BakeSink> sink) {
    auto& sink_state = activeBakeSinkState();
    std::lock_guard<std::mutex> lock(sink_state.mutex);
    sink_state.sink = std::move(sink);
}

struct BakeLifecycleState {
    std::mutex mutex;
    bool active{false};
};

BakeLifecycleState& bakeLifecycleState() {
    static auto* const state = new BakeLifecycleState();
    return *state;
}

struct BakeCompletion {
    std::mutex mutex;
    std::condition_variable cv;
    bool done{false};
    bool cancelled{false};
    int status{1};
    std::vector<float> audio;
};

struct BakeWaitState {
    std::mutex mutex;
    std::shared_ptr<BakeCompletion> active_wait;

    void cancel() {
        std::shared_ptr<BakeCompletion> wait;
        {
            std::lock_guard<std::mutex> lock(mutex);
            wait = active_wait;
        }
        if (wait) {
            std::lock_guard<std::mutex> lock(wait->mutex);
            wait->cancelled = true;
            wait->cv.notify_all();
        }
    }
};

struct NativeBakeHandle {
    std::mutex op_mutex;
    std::shared_ptr<BakeWaitState> wait_state{std::make_shared<BakeWaitState>()};
    std::unique_ptr<sr::SceneWallpaper> wallpaper;
    std::shared_ptr<BakeSink> sink{std::make_shared<BakeSink>()};
    std::vector<jshort> pcm_scratch;
    uint32_t width{0};
    uint32_t height{0};
    uint32_t fps{30};
    bool include_audio{true};
    std::atomic<bool> closed{false};
    std::atomic<bool> timed_out{false};
    std::shared_ptr<std::atomic<bool>> init_failed{std::make_shared<std::atomic<bool>>(false)};
    bool owns_bake_slot{false};

    void cancelActiveWait() {
        if (wait_state) {
            wait_state->cancel();
        }
    }

    void teardownLocked() {
        try {
            if (owns_bake_slot) {
                SceneRendererSetLiveFrameCallback(nullptr, nullptr);
                setActiveBakeSink(nullptr);
            }
            wallpaper.reset();
        } catch (...) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "NativeBakeHandle::teardownLocked: exception during teardown");
        }
        if (owns_bake_slot) {
            owns_bake_slot = false;
            auto& lifecycle = bakeLifecycleState();
            std::lock_guard<std::mutex> lock(lifecycle.mutex);
            lifecycle.active = false;
        }
    }

    ~NativeBakeHandle() {
        cancelActiveWait();
        std::lock_guard<std::mutex> lock(op_mutex);
        teardownLocked();
    }
};

using BakeHandleRegistry = HandleRegistry<NativeBakeHandle>;

sr::FillMode toFillMode(jint mode) noexcept {
    switch (mode) {
    case 0: return sr::FillMode::STRETCH;
    case 1: return sr::FillMode::ASPECTFIT;
    case 2:
    default: return sr::FillMode::ASPECTCROP;
    }
}

sr::SceneWallpaperConfig makeBakeConfig(const std::string& pkg, const std::string& ast,
                                        const std::string& cch, jint fps, jboolean muted,
                                        jfloat volume, jint fill_mode, jfloat position_x,
                                        jfloat position_y) {
    sr::SceneWallpaperConfig config;
    config.source_pkg_path = pkg;
    config.assets_dir = ast;
    config.cache_dir = cch;
    if (!cch.empty()) {
        config.script_storage_dir = cch + "/script-storage";
    }
    config.fps = static_cast<uint32_t>(std::clamp<int>(fps, 5, 240));
    config.muted = (muted != JNI_FALSE);
    config.volume = std::isfinite(volume) ? std::clamp<float>(volume, 0.0f, 1.0f) : 1.0f;
    config.fill_mode = toFillMode(fill_mode);
    config.offline = true;
    config.random_seed = 0;
    config.speed = 1.0f;
    config.spectrum_enabled = false;
    const float cx = std::isfinite(position_x) ? std::clamp<float>(position_x, 0.0f, 1.0f) : 0.5f;
    const float cy = std::isfinite(position_y) ? std::clamp<float>(position_y, 0.0f, 1.0f) : 0.5f;
    config.position = sr::WallpaperPosition{cx, cy}.Normalized();
    return config;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeOpen(
    JNIEnv* env, jclass, jstring pkg_path, jstring assets_dir, jstring cache_dir, jint width,
    jint height, jint fps, jboolean muted, jfloat volume, jint fill_mode, jobjectArray prop_keys,
    jobjectArray prop_vals, jfloat position_x, jfloat position_y) {
    jlong result = 0;
    guarded("nativeBakeOpen", [&]() {
        ensureRstdLogger();
        ensureGlslangProcess();
        ensureBridgeJni(env);

        {
            auto& lifecycle = bakeLifecycleState();
            std::lock_guard<std::mutex> lock(lifecycle.mutex);
            if (lifecycle.active) {
                __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                    "nativeBakeOpen: another bake is active");
                return;
            }
            lifecycle.active = true;
        }

        struct ActiveBakeGuard {
            bool engaged{true};
            void dismiss() noexcept { engaged = false; }
            ~ActiveBakeGuard() {
                if (engaged) {
                    SceneRendererSetLiveFrameCallback(nullptr, nullptr);
                    setActiveBakeSink(nullptr);
                    auto& lifecycle = bakeLifecycleState();
                    std::lock_guard<std::mutex> lock(lifecycle.mutex);
                    lifecycle.active = false;
                }
            }
        } active_guard;

        const std::string pkg = jstringToStdString(env, pkg_path);
        const std::string ast = jstringToStdString(env, assets_dir);
        const std::string cch = jstringToStdString(env, cache_dir);
        configureDiagnosticCache(cch);

        auto handle = std::make_shared<NativeBakeHandle>();
        handle->owns_bake_slot = true;
        active_guard.dismiss();
        handle->width = static_cast<uint32_t>(std::clamp<int>(width, 64, 4096));
        handle->height = static_cast<uint32_t>(std::clamp<int>(height, 64, 4096));
        handle->fps = static_cast<uint32_t>(std::clamp<int>(fps, 5, 120));
        handle->include_audio = (muted == JNI_FALSE);
        handle->wallpaper = std::make_unique<sr::SceneWallpaper>();
        if (!handle->wallpaper->init()) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "nativeBakeOpen: SceneWallpaper::init failed");
            handle->wallpaper.reset();
            return;
        }

        const float cx =
            std::isfinite(position_x) ? std::clamp<float>(position_x, 0.0f, 1.0f) : 0.5f;
        const float cy =
            std::isfinite(position_y) ? std::clamp<float>(position_y, 0.0f, 1.0f) : 0.5f;
        handle->wallpaper->configure(makeBakeConfig(pkg, ast, cch, static_cast<jint>(handle->fps),
                                                    muted, volume, fill_mode, cx, cy));

        if (prop_keys != nullptr && prop_vals != nullptr) {
            const jsize key_len = env->GetArrayLength(prop_keys);
            const jsize val_len = env->GetArrayLength(prop_vals);
            const jsize count = std::min(key_len, val_len);
            for (jsize i = 0; i < count; ++i) {
                JniLocalRef<jstring> jk(
                    env, static_cast<jstring>(env->GetObjectArrayElement(prop_keys, i)));
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    break;
                }
                JniLocalRef<jstring> jv(
                    env, static_cast<jstring>(env->GetObjectArrayElement(prop_vals, i)));
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    break;
                }
                const std::string k = jstringToStdString(env, jk.get());
                const std::string v = jstringToStdString(env, jv.get());
                if (!k.empty()) {
                    handle->wallpaper->setUserPropertyRaw(k, v);
                }
            }
        }

        sr::RenderInitInfo info;
        info.offscreen = true;
        info.manual_frames = true;
        info.random_seed = 0;
        info.width = static_cast<uint16_t>(handle->width);
        info.height = static_cast<uint16_t>(handle->height);
        info.video_hwdec = "none";
        auto init_failed = handle->init_failed;
        auto wait_state = handle->wait_state;
        info.failure_callback = [init_failed, wait_state](VkResult res) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "bake render failure: VkResult=%d",
                                static_cast<int>(res));
            if (init_failed) {
                init_failed->store(true, std::memory_order_release);
            }
            if (wait_state) {
                wait_state->cancel();
            }
        };

        setActiveBakeSink(handle->sink);
        SceneRendererSetLiveFrameCallback(onBakeLiveFrame, nullptr);
        handle->wallpaper->initVulkan(std::move(info));

        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "nativeBakeOpen: %ux%u fps=%u audio=%d pos=(%.3f,%.3f) pkg=%s",
                            handle->width, handle->height, handle->fps,
                            handle->include_audio ? 1 : 0, cx, cy, pkg.c_str());

        auto& registry = BakeHandleRegistry::instance();
        const jlong handle_id = registry.allocateId();
        registry.insert(handle_id, std::move(handle));
        result = handle_id;
    });
    return result;
}

JNIEXPORT jboolean JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeHasFailed(JNIEnv*, jclass,
                                                                                jlong handle_id) {
    jboolean failed = JNI_TRUE;
    guarded("nativeBakeHasFailed", [handle_id, &failed]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle) {
            failed = JNI_TRUE;
            return;
        }
        const bool bad = handle->closed.load(std::memory_order_acquire) ||
                         handle->init_failed->load(std::memory_order_acquire);
        failed = bad ? JNI_TRUE : JNI_FALSE;
    });
    return failed;
}

JNIEXPORT jboolean JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeWaitReady(JNIEnv*, jclass,
                                                                                jlong handle_id,
                                                                                jint timeout_ms) {
    jboolean ready = JNI_FALSE;
    guarded("nativeBakeWaitReady", [handle_id, timeout_ms, &ready]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            return;
        }
        const int clamped_ms = std::clamp<int>(timeout_ms, 10, 10000);
        const auto deadline =
            std::chrono::steady_clock::now() + std::chrono::milliseconds(clamped_ms);
        while (true) {
            if (handle->closed.load(std::memory_order_acquire) ||
                handle->init_failed->load(std::memory_order_acquire)) {
                return;
            }
            {
                std::lock_guard<std::mutex> op_lock(handle->op_mutex);
                if (!handle->wallpaper || handle->closed.load(std::memory_order_acquire)) {
                    return;
                }
                if (handle->wallpaper->sceneReady()) {
                    ready = JNI_TRUE;
                    return;
                }
            }
            if (std::chrono::steady_clock::now() >= deadline) {
                return;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        }
    });
    return ready;
}

JNIEXPORT jfloat JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeGetContentAspect(
    JNIEnv*, jclass, jlong handle_id) {
    jfloat aspect = 0.0f;
    guarded("nativeBakeGetContentAspect", [handle_id, &aspect]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            return;
        }
        std::lock_guard<std::mutex> lock(handle->op_mutex);
        if (handle->wallpaper && !handle->closed.load(std::memory_order_acquire) &&
            !handle->init_failed->load(std::memory_order_acquire)) {
            aspect = handle->wallpaper->contentAspect();
        }
    });
    return aspect;
}

JNIEXPORT jint JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeRenderFrame(
    JNIEnv* env, jclass, jlong handle_id, jdouble time_sec, jdouble step_sec, jint audio_frames,
    jobject out_rgba_direct, jshortArray out_audio_pcm16) {
    jint out_code = kBakeErrInternalOrJni;
    if (env == nullptr) {
        return kBakeErrInvalidOrClosed;
    }
    guarded("nativeBakeRenderFrame", [&]() {
        if (!std::isfinite(time_sec) || time_sec < 0.0 || !std::isfinite(step_sec) ||
            step_sec <= 0.0 || step_sec > 1.0 || audio_frames < 0 || audio_frames > 48000) {
            out_code = kBakeErrInvalidOrClosed;
            return;
        }
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            out_code = kBakeErrInvalidOrClosed;
            return;
        }
        std::lock_guard<std::mutex> op_lock(handle->op_mutex);
        if (!handle->wallpaper || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            out_code = kBakeErrInvalidOrClosed;
            return;
        }
        void* dst_rgba = nullptr;
        const size_t expected_bytes =
            static_cast<size_t>(handle->width) * static_cast<size_t>(handle->height) * 4u;
        if (out_rgba_direct != nullptr) {
            if (isDirectBufferReadOnly(env, out_rgba_direct)) {
                out_code = kBakeErrInvalidOrClosed;
                return;
            }
            dst_rgba = env->GetDirectBufferAddress(out_rgba_direct);
            const jlong dst_cap = env->GetDirectBufferCapacity(out_rgba_direct);
            if (dst_rgba == nullptr || dst_cap < static_cast<jlong>(expected_bytes)) {
                out_code = kBakeErrInvalidOrClosed;
                return;
            }
        }

        auto completion = std::make_shared<BakeCompletion>();
        {
            std::lock_guard<std::mutex> wlock(handle->wait_state->mutex);
            if (handle->closed.load(std::memory_order_acquire)) {
                out_code = kBakeErrInvalidOrClosed;
                return;
            }
            handle->wait_state->active_wait = completion;
        }
        struct ActiveWaitReset {
            std::shared_ptr<BakeWaitState> wait_state;
            ~ActiveWaitReset() {
                std::lock_guard<std::mutex> wlock(wait_state->mutex);
                wait_state->active_wait.reset();
            }
        } wait_reset{handle->wait_state};

        {
            std::lock_guard<std::mutex> lock(handle->sink->mutex);
            handle->sink->pixels.clear();
            handle->sink->width = 0;
            handle->sink->height = 0;
        }

        const uint32_t req_samples = audio_frames > 0 ? static_cast<uint32_t>(audio_frames) : 0u;
        handle->wallpaper->renderOfflineFrame(
            time_sec, step_sec, req_samples, [completion](int status, std::vector<float> audio) {
                std::lock_guard<std::mutex> lock(completion->mutex);
                completion->status = status;
                completion->audio = std::move(audio);
                completion->done = true;
                completion->cv.notify_all();
            });

        {
            std::unique_lock<std::mutex> lock(completion->mutex);
            const bool completed = completion->cv.wait_for(lock, std::chrono::seconds(60), [&]() {
                return completion->done || completion->cancelled ||
                       handle->closed.load(std::memory_order_acquire) ||
                       handle->init_failed->load(std::memory_order_acquire);
            });
            if (!completed) {
                handle->timed_out.store(true, std::memory_order_release);
                out_code = kBakeErrTimeout;
                return;
            }
            if (completion->cancelled || handle->closed.load(std::memory_order_acquire) ||
                handle->init_failed->load(std::memory_order_acquire)) {
                out_code = kBakeErrInvalidOrClosed;
                return;
            }
        }
        if (completion->status != 0) {
            out_code = completion->status > 0 ? -completion->status : kBakeErrInternalOrJni;
            return;
        }
        if (dst_rgba != nullptr) {
            std::lock_guard<std::mutex> lock(handle->sink->mutex);
            if (handle->sink->pixels.size() < expected_bytes ||
                handle->sink->width != handle->width || handle->sink->height != handle->height) {
                out_code = kBakeErrFrameMismatch;
                return;
            }
            std::memcpy(dst_rgba, handle->sink->pixels.data(), expected_bytes);
        }

        jint shorts_written = 0;
        if (out_audio_pcm16 != nullptr && handle->include_audio && !completion->audio.empty()) {
            const jsize arr_len = env->GetArrayLength(out_audio_pcm16);
            if (arr_len > 0) {
                const size_t copy_size =
                    std::min<size_t>(static_cast<size_t>(arr_len), completion->audio.size());
                const jsize copy_len = static_cast<jsize>(copy_size);
                if (copy_len > 0) {
                    handle->pcm_scratch.resize(copy_size);
                    for (jsize i = 0; i < copy_len; ++i) {
                        const float sample = completion->audio[static_cast<size_t>(i)];
                        const float clamped =
                            std::isfinite(sample) ? std::clamp<float>(sample, -1.0f, 1.0f) : 0.0f;
                        const long q = std::lrint(clamped * 32767.0f);
                        handle->pcm_scratch[static_cast<size_t>(i)] =
                            static_cast<jshort>(std::clamp<long>(q, -32767L, 32767L));
                    }
                    env->SetShortArrayRegion(out_audio_pcm16, 0, copy_len,
                                             handle->pcm_scratch.data());
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        out_code = kBakeErrInternalOrJni;
                        return;
                    }
                    shorts_written = copy_len;
                }
            }
        }
        out_code = shorts_written;
    });
    return out_code;
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeClose(JNIEnv*, jclass,
                                                                        jlong handle_id) {
    guarded("nativeBakeClose", [handle_id]() {
        auto handle = BakeHandleRegistry::instance().detach(handle_id);
        if (!handle) {
            return;
        }
        // Mark closed AND immediately wake any blocked nativeBakeRenderFrame() wait.
        handle->closed.store(true, std::memory_order_release);
        handle->cancelActiveWait();
        if (handle->timed_out.load(std::memory_order_acquire)) {
            if (handle->owns_bake_slot) {
                SceneRendererSetLiveFrameCallback(nullptr, nullptr);
                setActiveBakeSink(nullptr);
            }
            std::thread([h = std::move(handle)]() mutable {
                guarded("nativeBakeClose.async", [&]() {
                    std::lock_guard<std::mutex> op_lock(h->op_mutex);
                    h->teardownLocked();
                });
            }).detach();
            return;
        }
        std::lock_guard<std::mutex> op_lock(handle->op_mutex);
        handle->teardownLocked();
    });
}

}  // extern "C"
