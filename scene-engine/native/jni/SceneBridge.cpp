#define VK_USE_PLATFORM_ANDROID_KHR

#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <vulkan/vulkan.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <utility>

#include "SceneBridgeInternal.h"

import rstd.cppstd;
import rstd.log;
import sr.scene_wallpaper;

// Provided by Vendor/glslang (libglslang.a); forward-declared to avoid pulling glslang
// headers into this Vulkan/JNI translation unit.
namespace glslang {
bool InitializeProcess();
}

namespace {

using mirage_scene_jni::configureDiagnosticCache;
using mirage_scene_jni::ensureBridgeJni;
using mirage_scene_jni::ensureGlslangProcess;
using mirage_scene_jni::ensureRstdLogger;
using mirage_scene_jni::guarded;
using mirage_scene_jni::HandleRegistry;
using mirage_scene_jni::JniLocalRef;
using mirage_scene_jni::jstringToStdString;
using mirage_scene_jni::kLogTag;

constexpr jint kActionDown = 0;
constexpr jint kActionUp = 1;
constexpr jint kActionMove = 2;
constexpr jint kActionCancel = 3;

struct NativeSceneHandle {
    std::mutex op_mutex;
    std::unique_ptr<sr::SceneWallpaper> wallpaper;
    ANativeWindow* window{nullptr};
    bool override_buffer_geometry{false};
    std::shared_ptr<std::atomic<bool>> alive{std::make_shared<std::atomic<bool>>(true)};
    std::atomic<bool> stopping{false};
    std::atomic<bool> audio_demand{false};

    void teardownLocked() {
        if (alive) {
            alive->store(false, std::memory_order_release);
        }
        // Destroy SceneWallpaper before releasing ANativeWindow so VkSwapchainKHR tears down first.
        wallpaper.reset();
        if (window != nullptr) {
            if (override_buffer_geometry) {
                ANativeWindow_setBuffersGeometry(window, 0, 0, 0);
                override_buffer_geometry = false;
            }
            ANativeWindow_release(window);
            window = nullptr;
        }
    }

    ~NativeSceneHandle() {
        std::lock_guard<std::mutex> lock(op_mutex);
        teardownLocked();
    }
};

using SceneHandleRegistry = HandleRegistry<NativeSceneHandle>;

template<typename F>
void withActiveScene(jlong handle_id, F&& fn) {
    auto handle = SceneHandleRegistry::instance().lookup(handle_id);
    if (!handle || handle->stopping.load(std::memory_order_acquire)) {
        return;
    }
    std::lock_guard<std::mutex> lock(handle->op_mutex);
    if (handle->wallpaper && !handle->stopping.load(std::memory_order_acquire)) {
        std::forward<F>(fn)(*handle->wallpaper);
    }
}

struct BridgeJniState {
    std::mutex mutex;
    std::atomic<bool> ready{false};
    JavaVM* jvm{nullptr};
    jclass scene_native_cls{nullptr};
    jmethodID on_render_failure_mid{nullptr};
    jmethodID on_audio_demand_mid{nullptr};
    jmethodID on_first_frame_mid{nullptr};
};

BridgeJniState& bridgeJniState() {
    static auto* const st = new BridgeJniState();
    return *st;
}

struct BufferReadOnlyCache {
    std::mutex mutex;
    std::atomic<jmethodID> mid{nullptr};
    jclass buffer_cls{nullptr};
};

BufferReadOnlyCache& bufferReadOnlyCache() {
    static auto* const cache = new BufferReadOnlyCache();
    return *cache;
}

std::atomic<int> g_log_level{static_cast<int>(rstd::log::LevelFilter::Warn)};
std::mutex& loggerMutex() {
    static auto* const m = new std::mutex();
    return *m;
}
rstd::log::EnvLogger* g_logger{nullptr};

template<typename Fn>
void withAttachedBridgeEnv(jlong handle_id, jmethodID BridgeJniState::*mid_member,
                           const char* caller_name, Fn&& fn) {
    auto& st = bridgeJniState();
    if (handle_id == 0 || !st.ready.load(std::memory_order_acquire)) {
        return;
    }
    const jmethodID mid = st.*mid_member;
    if (st.jvm == nullptr || st.scene_native_cls == nullptr || mid == nullptr) {
        return;
    }
    JNIEnv* env = nullptr;
    bool attached = false;
    const jint rc = st.jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        if (st.jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
            return;
        }
        attached = true;
    } else if (rc != JNI_OK || env == nullptr) {
        return;
    }
    struct DetachGuard {
        JavaVM* jvm;
        bool attached;
        ~DetachGuard() {
            if (attached && jvm != nullptr) {
                jvm->DetachCurrentThread();
            }
        }
    } detach_guard{st.jvm, attached};

    std::forward<Fn>(fn)(env, st.scene_native_cls, mid);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "%s: Java callback threw exception",
                            caller_name);
    }
}

void notifyRenderFailure(jlong handle_id, jint vk_result) {
    withAttachedBridgeEnv(handle_id, &BridgeJniState::on_render_failure_mid, "notifyRenderFailure",
                          [handle_id, vk_result](JNIEnv* env, jclass cls, jmethodID mid) {
                              env->CallStaticVoidMethod(cls, mid, handle_id, vk_result);
                          });
}

void notifyAudioDemand(jlong handle_id, bool needed) {
    withAttachedBridgeEnv(handle_id, &BridgeJniState::on_audio_demand_mid, "notifyAudioDemand",
                          [handle_id, needed](JNIEnv* env, jclass cls, jmethodID mid) {
                              env->CallStaticVoidMethod(cls, mid, handle_id,
                                                        needed ? JNI_TRUE : JNI_FALSE);
                          });
}

void notifyFirstFrame(jlong handle_id) {
    withAttachedBridgeEnv(handle_id, &BridgeJniState::on_first_frame_mid, "notifyFirstFrame",
                          [handle_id](JNIEnv* env, jclass cls, jmethodID mid) {
                              env->CallStaticVoidMethod(cls, mid, handle_id);
                          });
}

rstd::log::LevelFilter toLevelFilter(jint level) noexcept {
    switch (std::clamp<int>(level, 0, 5)) {
    case 0: return rstd::log::LevelFilter::Off;
    case 1: return rstd::log::LevelFilter::Error;
    case 2: return rstd::log::LevelFilter::Warn;
    case 3: return rstd::log::LevelFilter::Info;
    case 4: return rstd::log::LevelFilter::Debug;
    default: return rstd::log::LevelFilter::Trace;
    }
}

void applyLogLevel(jint level) {
    const int clamped = std::clamp<int>(level, 0, 5);
    g_log_level.store(clamped, std::memory_order_relaxed);
    rstd::log::set_max_level(toLevelFilter(clamped));
}

sr::FillMode toFillMode(jint mode) noexcept {
    switch (mode) {
    case 0: return sr::FillMode::STRETCH;
    case 1: return sr::FillMode::ASPECTFIT;
    case 2:
    default: return sr::FillMode::ASPECTCROP;
    }
}

sr::SceneWallpaperConfig makeConfig(const std::string& pkg, const std::string& ast,
                                    const std::string& cch, jint fps, jboolean muted, jfloat volume,
                                    jint fill_mode) {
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
    return config;
}

sr::RenderInitInfo makeRenderInitInfo(ANativeWindow* window, jint width, jint height,
                                      jlong handle_id, std::shared_ptr<std::atomic<bool>> alive) {
    sr::RenderInitInfo info;
    info.offscreen = false;
    info.allow_on_demand = true;
    info.width = static_cast<uint16_t>(std::clamp<int>(width, 1, 65535));
    info.height = static_cast<uint16_t>(std::clamp<int>(height, 1, 65535));
    info.redraw_callback = []() {};
    info.failure_callback = [handle_id, alive = std::move(alive)](VkResult res) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "render failure: VkResult=%d",
                            static_cast<int>(res));
        if (alive && alive->load(std::memory_order_acquire)) {
            notifyRenderFailure(handle_id, static_cast<jint>(res));
        }
    };
    info.surface_info.instanceExts.emplace_back("VK_KHR_surface");
    info.surface_info.instanceExts.emplace_back("VK_KHR_android_surface");
    info.surface_info.createSurfaceOp = [window](VkInstance inst, VkSurfaceKHR* out_surface) {
        auto create_fn = reinterpret_cast<PFN_vkCreateAndroidSurfaceKHR>(
            vkGetInstanceProcAddr(inst, "vkCreateAndroidSurfaceKHR"));
        if (create_fn == nullptr) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "vkCreateAndroidSurfaceKHR not found");
            return VK_ERROR_EXTENSION_NOT_PRESENT;
        }
        const VkAndroidSurfaceCreateInfoKHR ci{
            .sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR,
            .pNext = nullptr,
            .flags = 0,
            .window = window,
        };
        return create_fn(inst, &ci, nullptr, out_surface);
    };
    return info;
}

}  // namespace

namespace mirage_scene_jni {

void configureDiagnosticCache(const std::string& cache_dir) {
    if (cache_dir.empty()) {
        return;
    }
    const std::string vk_cache = cache_dir + "/vulkan-pipeline";
    // Thread-safe in-process setter in Device.cpp (never calls POSIX-UB setenv()).
    SceneRendererSetDiagnosticCacheDir(vk_cache.c_str());
}

void ensureRstdLogger() {
    std::lock_guard<std::mutex> lock(loggerMutex());
    if (g_logger != nullptr) {
        return;
    }
    // Intentionally leaked process-lifetime logger: prevents static-destruction-order UAF
    // if background render/engine threads emit logs during process teardown.
    // Keep default_level at Trace and control effective verbosity solely via
    // rstd::log::set_max_level so applyLogLevel() never mutates non-atomic EnvLogger fields
    // concurrently with readers.
    auto* logger = new rstd::log::EnvLogger();
    logger->default_level = rstd::log::LevelFilter::Trace;
    logger->color_enabled = false;
    rstd::log::set_logger(*logger);
    rstd::log::set_max_level(toLevelFilter(g_log_level.load(std::memory_order_relaxed)));
    g_logger = logger;
}

// Engine ProcessObjects() calls glslang::InitializeProcess() / FinalizeProcess() per scene
// load. Holding one permanent host reference keeps NumberOfClients >= 1 across
// SceneWallpaper instances so shared glslang symbol tables remain valid instead of crashing
// in ShFinalize (~TSymbolTableLevel) on the second load in the same process. Never call
// FinalizeProcess; the OS reclaims at process exit.
void ensureGlslangProcess() {
    static std::once_flag once;
    std::call_once(once, []() {
        glslang::InitializeProcess();
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "glslang process pinned");
    });
}

void ensureBridgeJni(JNIEnv* env) {
    auto& st = bridgeJniState();
    if (env == nullptr || st.ready.load(std::memory_order_acquire)) {
        return;
    }
    std::lock_guard<std::mutex> lock(st.mutex);
    if (st.ready.load(std::memory_order_relaxed)) {
        return;
    }
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || vm == nullptr) {
        return;
    }
    JniLocalRef<jclass> cls(env, env->FindClass("cn/mirage/scene/SceneNative"));
    if (env->ExceptionCheck() || !cls) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        return;
    }
    jmethodID mid = env->GetStaticMethodID(cls.get(), "onNativeRenderFailure", "(JI)V");
    if (env->ExceptionCheck() || mid == nullptr) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                            "Failed to resolve SceneNative.onNativeRenderFailure(long, int)");
        return;
    }
    jmethodID audio_demand_mid = env->GetStaticMethodID(cls.get(), "onNativeAudioDemand", "(JZ)V");
    if (env->ExceptionCheck() || audio_demand_mid == nullptr) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                            "Failed to resolve SceneNative.onNativeAudioDemand(long, boolean)");
        audio_demand_mid = nullptr;
    }
    jmethodID first_frame_mid = env->GetStaticMethodID(cls.get(), "onNativeFirstFrame", "(J)V");
    if (env->ExceptionCheck() || first_frame_mid == nullptr) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                            "Failed to resolve SceneNative.onNativeFirstFrame(long)");
        first_frame_mid = nullptr;
    }
    jobject global_ref = env->NewGlobalRef(cls.get());
    if (env->ExceptionCheck() || global_ref == nullptr) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        if (global_ref != nullptr) {
            env->DeleteGlobalRef(global_ref);
        }
        return;
    }
    st.scene_native_cls = static_cast<jclass>(global_ref);
    st.on_render_failure_mid = mid;
    st.on_audio_demand_mid = audio_demand_mid;
    st.on_first_frame_mid = first_frame_mid;
    st.jvm = vm;
    st.ready.store(true, std::memory_order_release);
}

std::string jstringToStdString(JNIEnv* env, jstring jstr) {
    if (env == nullptr || jstr == nullptr) {
        return {};
    }
    const jsize utf16_len = env->GetStringLength(jstr);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return {};
    }
    if (utf16_len <= 0) {
        return {};
    }
    const jchar* chars = env->GetStringChars(jstr, nullptr);
    if (chars == nullptr) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        return {};
    }
    struct CharsGuard {
        JNIEnv* env;
        jstring str;
        const jchar* chars;
        ~CharsGuard() { env->ReleaseStringChars(str, chars); }
    } guard{env, jstr, chars};

    std::string out;
    out.reserve(static_cast<size_t>(utf16_len));
    for (jsize i = 0; i < utf16_len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800u && cp <= 0xDBFFu) {
            if (i + 1 < utf16_len) {
                const uint32_t low = chars[i + 1];
                if (low >= 0xDC00u && low <= 0xDFFFu) {
                    cp = 0x10000u + (((cp - 0xD800u) << 10) | (low - 0xDC00u));
                    ++i;
                } else {
                    cp = 0xFFFDu;
                }
            } else {
                cp = 0xFFFDu;
            }
        } else if (cp >= 0xDC00u && cp <= 0xDFFFu) {
            cp = 0xFFFDu;
        }
        if (cp <= 0x7Fu) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FFu) {
            out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp <= 0xFFFFu) {
            out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else {
            out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        }
    }
    return out;
}

bool isDirectBufferReadOnly(JNIEnv* env, jobject buf) {
    if (env == nullptr || buf == nullptr) {
        return true;
    }
    auto& cache = bufferReadOnlyCache();
    jmethodID mid = cache.mid.load(std::memory_order_acquire);
    if (mid == nullptr) {
        std::lock_guard<std::mutex> lock(cache.mutex);
        mid = cache.mid.load(std::memory_order_relaxed);
        if (mid == nullptr) {
            JniLocalRef<jclass> buffer_cls(env, env->FindClass("java/nio/Buffer"));
            if (!buffer_cls || env->ExceptionCheck()) {
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
                return true;
            }
            jmethodID resolved = env->GetMethodID(buffer_cls.get(), "isReadOnly", "()Z");
            if (resolved == nullptr || env->ExceptionCheck()) {
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
                return true;
            }
            jobject global_cls = env->NewGlobalRef(buffer_cls.get());
            if (global_cls == nullptr || env->ExceptionCheck()) {
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
                if (global_cls != nullptr) {
                    env->DeleteGlobalRef(global_cls);
                }
                return true;
            }
            cache.buffer_cls = static_cast<jclass>(global_cls);
            cache.mid.store(resolved, std::memory_order_release);
            mid = resolved;
        }
    }
    const jboolean ro = env->CallBooleanMethod(buf, mid);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return true;
    }
    return ro != JNI_FALSE;
}

}  // namespace mirage_scene_jni

extern "C" {

int MirageSceneGetLogLevel() noexcept {
    return g_log_level.load(std::memory_order_relaxed);
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetLogLevel(JNIEnv*, jclass,
                                                                          jint level) {
    guarded("nativeSetLogLevel", [level]() { applyLogLevel(level); });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetForceSwBc(JNIEnv*, jclass,
                                                                           jboolean force) {
    guarded("nativeSetForceSwBc", [force]() {
        // Atomic process-local override in Device.cpp (never calls POSIX-UB setenv()).
        SceneRendererSetForceSwBc(force != JNI_FALSE ? 1 : 0);
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetLowEndProfile(JNIEnv*, jclass,
                                                                               jint mode) {
    guarded("nativeSetLowEndProfile", [mode]() {
        // mode > 0: force ON; mode == 0: auto GPU-name detection; mode < 0: force OFF.
        SceneRendererSetLowEndProfile(mode > 0 ? 1 : (mode < 0 ? -1 : 0));
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetFullQualityBake(
    JNIEnv*, jclass, jboolean full_quality) {
    guarded("nativeSetFullQualityBake", [full_quality]() {
        SceneRendererSetFullQualityBake(full_quality != JNI_FALSE ? 1 : 0);
    });
}

JNIEXPORT jstring JNICALL Java_cn_mirage_scene_SceneNative_nativeGetLastGpuName(JNIEnv* env,
                                                                                jclass) {
    jstring result = nullptr;
    guarded("nativeGetLastGpuName", [env, &result]() {
        if (env == nullptr) {
            return;
        }
        std::array<char, 256> buf{};
        const std::size_t n = SceneRendererGetLastGpuName(buf.data(), buf.size());
        if (n > 0) {
            result = env->NewStringUTF(buf.data());
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                result = nullptr;
            }
        }
    });
    return result;
}

JNIEXPORT jlong JNICALL Java_cn_mirage_scene_SceneNative_nativeStart(
    JNIEnv* env, jclass, jobject surface, jint width, jint height, jstring pkg_path,
    jstring assets_dir, jstring cache_dir, jint fps, jboolean muted, jfloat volume, jint fill_mode,
    jboolean start_paused, jboolean warm_first_frame) {
    jlong result = 0;
    guarded("nativeStart", [&]() {
        ensureRstdLogger();
        ensureGlslangProcess();
        ensureBridgeJni(env);
        if (surface == nullptr) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "nativeStart: null surface");
            return;
        }
        const auto start_time = std::chrono::steady_clock::now();
        const std::string pkg = jstringToStdString(env, pkg_path);
        const std::string ast = jstringToStdString(env, assets_dir);
        const std::string cch = jstringToStdString(env, cache_dir);
        configureDiagnosticCache(cch);

        std::unique_ptr<ANativeWindow, decltype(&ANativeWindow_release)> window_guard(
            ANativeWindow_fromSurface(env, surface), &ANativeWindow_release);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }
        if (!window_guard) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "nativeStart: ANativeWindow_fromSurface failed");
            return;
        }

        auto handle = std::make_shared<NativeSceneHandle>();
        handle->window = window_guard.release();
        // Scale ANativeWindow buffer geometry directly to requested render resolution so the
        // Vulkan swapchain allocates scaled images (saving VRAM & avoiding full-res blit) and
        // SurfaceFlinger/HWC upscales cleanly without perturbing WallpaperService window bounds.
        const int32_t cur_w = ANativeWindow_getWidth(handle->window);
        const int32_t cur_h = ANativeWindow_getHeight(handle->window);
        const int32_t req_w = std::clamp<int32_t>(width, 1, 65535);
        const int32_t req_h = std::clamp<int32_t>(height, 1, 65535);
        if (cur_w > 0 && cur_h > 0 && (req_w != cur_w || req_h != cur_h)) {
            if (ANativeWindow_setBuffersGeometry(handle->window, req_w, req_h, 0) == 0) {
                handle->override_buffer_geometry = true;
            }
        }
        handle->wallpaper = std::make_unique<sr::SceneWallpaper>();

        if (!handle->wallpaper->init()) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "nativeStart: SceneWallpaper::init failed");
            return;
        }

        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "nativeStart: %dx%d (win=%dx%d) fps=%d muted=%d volume=%.2f fill=%d "
                            "paused=%d warm=%d pkg=%s assets=%s cache=%s",
                            width, height, cur_w, cur_h, fps, muted != JNI_FALSE ? 1 : 0,
                            std::isfinite(volume) ? std::clamp<float>(volume, 0.0f, 1.0f) : 1.0f,
                            fill_mode, start_paused != JNI_FALSE ? 1 : 0,
                            warm_first_frame != JNI_FALSE ? 1 : 0, pkg.c_str(), ast.c_str(),
                            cch.c_str());

        auto& registry = SceneHandleRegistry::instance();
        const jlong handle_id = registry.allocateId();
        std::weak_ptr<NativeSceneHandle> weak_handle = handle;
        auto alive = handle->alive;

        handle->wallpaper->setOnFirstFrame([start_time, pkg, handle_id, alive]() {
            const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                std::chrono::steady_clock::now() - start_time)
                                .count();
            __android_log_print(ANDROID_LOG_INFO, kLogTag, "first_frame_ms=%lld pkg=%s",
                                static_cast<long long>(ms), pkg.c_str());
            if (alive && alive->load(std::memory_order_acquire)) {
                notifyFirstFrame(handle_id);
            }
        });

        handle->wallpaper->setOnAudioDemand([handle_id, weak_handle, alive](bool needed) {
            if (!alive || !alive->load(std::memory_order_acquire)) {
                return;
            }
            if (auto sp = weak_handle.lock()) {
                sp->audio_demand.store(needed, std::memory_order_release);
            }
            notifyAudioDemand(handle_id, needed);
        });
        if (start_paused != JNI_FALSE) {
            if (warm_first_frame != JNI_FALSE) {
                handle->wallpaper->pauseWithWarmFirstFrame();
            } else {
                handle->wallpaper->pause();
            }
        }
        handle->wallpaper->configure(makeConfig(pkg, ast, cch, fps, muted, volume, fill_mode));
        handle->wallpaper->initVulkan(
            makeRenderInitInfo(handle->window, width, height, handle_id, handle->alive));
        if (start_paused == JNI_FALSE) {
            handle->wallpaper->play();
        }

        registry.insert(handle_id, std::move(handle));
        result = handle_id;
    });
    return result;
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeStop(JNIEnv*, jclass,
                                                                   jlong handle_id) {
    guarded("nativeStop", [handle_id]() {
        auto handle = SceneHandleRegistry::instance().detach(handle_id);
        if (!handle) {
            return;
        }
        handle->stopping.store(true, std::memory_order_release);
        if (handle->alive) {
            handle->alive->store(false, std::memory_order_release);
        }
        // Synchronously drain in-flight JNI operations and tear down Vulkan + ANativeWindow
        // BEFORE nativeStop returns to SurfaceHolder.Callback.surfaceDestroyed().
        std::lock_guard<std::mutex> lock(handle->op_mutex);
        handle->teardownLocked();
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetPaused(JNIEnv*, jclass,
                                                                        jlong handle_id,
                                                                        jboolean paused) {
    guarded("nativeSetPaused", [handle_id, paused]() {
        withActiveScene(handle_id, [paused](sr::SceneWallpaper& wp) {
            if (paused) {
                wp.pause();
            } else {
                wp.play();
            }
        });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeTouch(JNIEnv*, jclass,
                                                                    jlong handle_id, jfloat x01,
                                                                    jfloat y01, jint action) {
    guarded("nativeTouch", [handle_id, x01, y01, action]() {
        withActiveScene(handle_id, [x01, y01, action](sr::SceneWallpaper& wp) {
            const double raw_x = std::isfinite(x01) ? static_cast<double>(x01) : 0.5;
            const double raw_y = std::isfinite(y01) ? static_cast<double>(y01) : 0.5;
            const double x = std::clamp(raw_x, 0.0, 1.0);
            const double y = std::clamp(raw_y, 0.0, 1.0);
            switch (action) {
            case kActionDown:
                wp.mouseEnter(true);
                wp.mouseInput(x, y);
                wp.mouseButton(0, true);
                break;
            case kActionMove: wp.mouseInput(x, y); break;
            case kActionUp:
            case kActionCancel:
                wp.mouseInput(x, y);
                wp.mouseButton(0, false);
                break;
            default: break;
            }
        });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetFps(JNIEnv*, jclass,
                                                                     jlong handle_id, jint fps) {
    guarded("nativeSetFps", [handle_id, fps]() {
        withActiveScene(handle_id, [fps](sr::SceneWallpaper& wp) {
            wp.setFps(static_cast<uint32_t>(std::clamp<int>(fps, 5, 240)));
        });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetMuted(JNIEnv*, jclass,
                                                                       jlong handle_id,
                                                                       jboolean muted) {
    guarded("nativeSetMuted", [handle_id, muted]() {
        withActiveScene(handle_id,
                        [muted](sr::SceneWallpaper& wp) { wp.setMuted(muted != JNI_FALSE); });
    });
}

JNIEXPORT jboolean JNICALL Java_cn_mirage_scene_SceneNative_nativeIsAudioActive(JNIEnv*, jclass,
                                                                                jlong handle_id) {
    jboolean active = JNI_FALSE;
    guarded("nativeIsAudioActive", [handle_id, &active]() {
        withActiveScene(handle_id, [&active](sr::SceneWallpaper& wp) {
            if (wp.isAudioOutputOpen()) {
                active = JNI_TRUE;
            }
        });
    });
    return active;
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetVolume(JNIEnv*, jclass,
                                                                        jlong handle_id,
                                                                        jfloat volume) {
    guarded("nativeSetVolume", [handle_id, volume]() {
        withActiveScene(handle_id, [volume](sr::SceneWallpaper& wp) {
            const float clean =
                std::isfinite(volume) ? std::clamp<float>(volume, 0.0f, 1.0f) : 1.0f;
            wp.setVolume(clean);
        });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetPosition(JNIEnv*, jclass,
                                                                          jlong handle_id, jfloat x,
                                                                          jfloat y) {
    guarded("nativeSetPosition", [handle_id, x, y]() {
        withActiveScene(handle_id, [x, y](sr::SceneWallpaper& wp) {
            const float cx = std::isfinite(x) ? std::clamp<float>(x, 0.0f, 1.0f) : 0.5f;
            const float cy = std::isfinite(y) ? std::clamp<float>(y, 0.0f, 1.0f) : 0.5f;
            wp.setPosition(sr::WallpaperPosition{cx, cy}.Normalized());
        });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetViewport(JNIEnv*, jclass,
                                                                          jlong handle_id,
                                                                          jfloat zoom, jfloat x,
                                                                          jfloat y) {
    guarded("nativeSetViewport", [handle_id, zoom, x, y]() {
        withActiveScene(handle_id, [zoom, x, y](sr::SceneWallpaper& wp) {
            const float cz =
                (std::isfinite(zoom) && zoom > 1.0f) ? std::clamp<float>(zoom, 1.0f, 16.0f) : 1.0f;
            const float cx = std::isfinite(x) ? std::clamp<float>(x, 0.0f, 1.0f) : 0.5f;
            const float cy = std::isfinite(y) ? std::clamp<float>(y, 0.0f, 1.0f) : 0.5f;
            wp.setViewport(cz, sr::WallpaperPosition{cx, cy}.Normalized());
        });
    });
}

JNIEXPORT jfloat JNICALL Java_cn_mirage_scene_SceneNative_nativeGetContentAspect(JNIEnv*, jclass,
                                                                                 jlong handle_id) {
    jfloat aspect = 0.0f;
    guarded("nativeGetContentAspect", [handle_id, &aspect]() {
        withActiveScene(handle_id,
                        [&aspect](sr::SceneWallpaper& wp) { aspect = wp.contentAspect(); });
    });
    return aspect;
}

JNIEXPORT jboolean JNICALL Java_cn_mirage_scene_SceneNative_nativeAllowsVerticalCrop(
    JNIEnv*, jclass, jlong handle_id) {
    jboolean allowed = JNI_TRUE;
    guarded("nativeAllowsVerticalCrop", [handle_id, &allowed]() {
        withActiveScene(handle_id, [&allowed](sr::SceneWallpaper& wp) {
            allowed = wp.allowsVerticalCrop() ? JNI_TRUE : JNI_FALSE;
        });
    });
    return allowed;
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetFillMode(JNIEnv*, jclass,
                                                                          jlong handle_id,
                                                                          jint fill_mode) {
    guarded("nativeSetFillMode", [handle_id, fill_mode]() {
        withActiveScene(handle_id, [fill_mode](sr::SceneWallpaper& wp) {
            wp.setFillMode(toFillMode(fill_mode));
        });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetUserProperty(JNIEnv* env, jclass,
                                                                              jlong handle_id,
                                                                              jstring key,
                                                                              jstring raw_value) {
    guarded("nativeSetUserProperty", [env, handle_id, key, raw_value]() {
        if (key == nullptr) {
            return;
        }
        auto probe = SceneHandleRegistry::instance().lookup(handle_id);
        if (!probe || probe->stopping.load(std::memory_order_acquire)) {
            return;
        }
        const std::string k = jstringToStdString(env, key);
        const std::string v = jstringToStdString(env, raw_value);
        if (k.empty()) {
            return;
        }
        withActiveScene(handle_id,
                        [&k, &v](sr::SceneWallpaper& wp) { wp.setUserPropertyRaw(k, v); });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetAudioSpectrumEnabled(
    JNIEnv*, jclass, jlong handle_id, jboolean enabled) {
    guarded("nativeSetAudioSpectrumEnabled", [handle_id, enabled]() {
        withActiveScene(handle_id, [enabled](sr::SceneWallpaper& wp) {
            wp.setExternalAudioEnabled(enabled != JNI_FALSE);
        });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetAudioSpectrum(
    JNIEnv* env, jclass, jlong handle_id, jfloatArray left_arr, jfloatArray right_arr) {
    guarded("nativeSetAudioSpectrum", [env, handle_id, left_arr, right_arr]() {
        if (env == nullptr || left_arr == nullptr || right_arr == nullptr) {
            return;
        }
        const jsize left_len = env->GetArrayLength(left_arr);
        const jsize right_len = env->GetArrayLength(right_arr);
        if (left_len < 64 || right_len < 64) {
            return;
        }
        auto probe = SceneHandleRegistry::instance().lookup(handle_id);
        if (!probe || probe->stopping.load(std::memory_order_acquire)) {
            return;
        }

        std::array<float, 64> left{};
        std::array<float, 64> right{};
        env->GetFloatArrayRegion(left_arr, 0, 64, left.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }
        env->GetFloatArrayRegion(right_arr, 0, 64, right.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }
        for (float& v : left) {
            v = std::isfinite(v) ? std::clamp(v, 0.0f, 1.0f) : 0.0f;
        }
        for (float& v : right) {
            v = std::isfinite(v) ? std::clamp(v, 0.0f, 1.0f) : 0.0f;
        }
        withActiveScene(handle_id, [&left, &right](sr::SceneWallpaper& wp) {
            wp.setAudioSpectrum(std::move(left), std::move(right));
        });
    });
}

JNIEXPORT jboolean JNICALL Java_cn_mirage_scene_SceneNative_nativeUsesAudioSpectrum(
    JNIEnv*, jclass, jlong handle_id) {
    jboolean uses = JNI_FALSE;
    guarded("nativeUsesAudioSpectrum", [handle_id, &uses]() {
        auto handle = SceneHandleRegistry::instance().lookup(handle_id);
        if (handle && !handle->stopping.load(std::memory_order_acquire) &&
            handle->audio_demand.load(std::memory_order_acquire)) {
            uses = JNI_TRUE;
        }
    });
    return uses;
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeTrimMemory(JNIEnv*, jclass,
                                                                         jlong handle_id) {
    guarded("nativeTrimMemory", [handle_id]() {
        withActiveScene(handle_id, [](sr::SceneWallpaper& wp) { wp.trimMemory(); });
    });
}

}  // extern "C"
