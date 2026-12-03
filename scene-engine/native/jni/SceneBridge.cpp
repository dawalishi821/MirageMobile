#define VK_USE_PLATFORM_ANDROID_KHR
#include "SceneBridgeInternal.h"

#include <vulkan/vulkan.h>

#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>

import rstd.cppstd;
import rstd.log;
import sr.scene_wallpaper;

// Provided by Vendor/glslang (libglslang.a); forward-declared to avoid pulling glslang
// headers into this Vulkan/JNI translation unit.
namespace glslang
{
bool InitializeProcess();
}

extern "C" void SceneRendererSetLiveFrameCallback(
    void (*)(const uint8_t*, uint32_t, uint32_t, void*), void*);
extern "C" void SceneRendererSetDiagnosticCacheDir(const char* path);
extern "C" void SceneRendererSetForceSwBc(int force);

namespace
{
constexpr const char* kLogTag       = "MirageScene";
constexpr jint        kActionDown   = 0;
constexpr jint        kActionUp     = 1;
constexpr jint        kActionMove   = 2;
constexpr jint        kActionCancel = 3;

struct NativeSceneHandle {
    std::mutex                          op_mutex;
    std::unique_ptr<sr::SceneWallpaper> wallpaper;
    ANativeWindow*                      window { nullptr };
    std::shared_ptr<std::atomic<bool>>  alive { std::make_shared<std::atomic<bool>>(true) };
    std::atomic<bool>                   stopping { false };

    void teardownLocked() {
        if (alive) {
            alive->store(false, std::memory_order_release);
        }
        // Destroy SceneWallpaper before releasing ANativeWindow so VkSwapchainKHR tears down first.
        wallpaper.reset();
        if (window != nullptr) {
            ANativeWindow_release(window);
            window = nullptr;
        }
    }

    ~NativeSceneHandle() {
        std::lock_guard<std::mutex> lock(op_mutex);
        teardownLocked();
    }
};

struct BakeSink {
    std::mutex           mutex;
    std::vector<uint8_t> pixels;
    uint32_t             width { 0 };
    uint32_t             height { 0 };
};

struct ActiveBakeSinkState {
    std::mutex                mutex;
    std::shared_ptr<BakeSink> sink;
};

// Intentionally leaked process-lifetime state: detached bake teardown threads may outlive static destructors.
ActiveBakeSinkState& activeBakeSinkState() {
    static auto* state = new ActiveBakeSinkState();
    return *state;
}

void onBakeLiveFrame(const uint8_t* rgba, uint32_t width, uint32_t height, void*) {
    if (rgba == nullptr || width == 0 || height == 0 || width > 8192u || height > 8192u) {
        return;
    }
    try {
        std::shared_ptr<BakeSink> sink;
        {
            auto&                      sink_state = activeBakeSinkState();
            std::lock_guard<std::mutex> lock(sink_state.mutex);
            sink = sink_state.sink;
        }
        if (! sink) {
            return;
        }
        const size_t byte_count =
            static_cast<size_t>(width) * static_cast<size_t>(height) * 4u;
        std::lock_guard<std::mutex> lock(sink->mutex);
        sink->pixels.assign(rgba, rgba + byte_count);
        sink->width  = width;
        sink->height = height;
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "onBakeLiveFrame: allocation failed");
    }
}

void setActiveBakeSink(std::shared_ptr<BakeSink> sink) {
    auto&                      sink_state = activeBakeSinkState();
    std::lock_guard<std::mutex> lock(sink_state.mutex);
    sink_state.sink = std::move(sink);
}

struct BakeLifecycleState {
    std::mutex mutex;
    bool       active { false };
};

BakeLifecycleState& bakeLifecycleState() {
    static auto* state = new BakeLifecycleState();
    return *state;
}

struct BakeCompletion {
    std::mutex              mutex;
    std::condition_variable cv;
    bool                    done { false };
    bool                    cancelled { false };
    int                     status { 1 };
    std::vector<float>      audio;
};

struct BakeWaitState {
    std::mutex                      mutex;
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
    std::mutex                          op_mutex;
    std::shared_ptr<BakeWaitState>      wait_state { std::make_shared<BakeWaitState>() };
    std::unique_ptr<sr::SceneWallpaper> wallpaper;
    std::shared_ptr<BakeSink>           sink { std::make_shared<BakeSink>() };
    std::vector<jshort>                 pcm_scratch;
    uint32_t                            width { 0 };
    uint32_t                            height { 0 };
    uint32_t                            fps { 30 };
    bool                                include_audio { true };
    std::atomic<bool>                   closed { false };
    std::atomic<bool>                   timed_out { false };
    std::shared_ptr<std::atomic<bool>>  init_failed { std::make_shared<std::atomic<bool>>(false) };
    bool                                owns_bake_slot { false };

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
            __android_log_print(
                ANDROID_LOG_ERROR, kLogTag, "NativeBakeHandle::teardownLocked: exception during teardown");
        }
        if (owns_bake_slot) {
            owns_bake_slot     = false;
            auto& lifecycle    = bakeLifecycleState();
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

struct SceneHandleRegistry {
    std::mutex                                                   mutex;
    std::unordered_map<jlong, std::shared_ptr<NativeSceneHandle>> map;
};

struct BakeHandleRegistry {
    std::mutex                                                  mutex;
    std::unordered_map<jlong, std::shared_ptr<NativeBakeHandle>> map;
};

// Process-lifetime heap singletons prevent static-destructor UAF on exit() when detached
// teardown threads are still draining Vulkan/ANativeWindow resources.
SceneHandleRegistry& sceneHandleRegistry() {
    static auto* const reg = new SceneHandleRegistry();
    return *reg;
}

BakeHandleRegistry& bakeHandleRegistry() {
    static auto* const reg = new BakeHandleRegistry();
    return *reg;
}

std::atomic<int64_t> g_next_scene_handle_id { 1 };
std::atomic<int64_t> g_next_bake_handle_id { 1 };

void configureDiagnosticCache(const std::string& cache_dir) {
    if (cache_dir.empty()) {
        return;
    }
    const std::string vk_cache = cache_dir + "/vulkan-pipeline";
    // Thread-safe in-process setter in Device.cpp (never calls POSIX-UB setenv()).
    SceneRendererSetDiagnosticCacheDir(vk_cache.c_str());
}

std::shared_ptr<NativeBakeHandle> lookupBakeHandle(jlong id) {
    if (id <= 0) {
        return nullptr;
    }
    auto&                       reg = bakeHandleRegistry();
    std::lock_guard<std::mutex> lock(reg.mutex);
    const auto                  it = reg.map.find(id);
    return it == reg.map.end() ? nullptr : it->second;
}

std::shared_ptr<NativeBakeHandle> detachBakeHandle(jlong id) {
    if (id <= 0) {
        return nullptr;
    }
    auto&                       reg = bakeHandleRegistry();
    std::lock_guard<std::mutex> lock(reg.mutex);
    const auto                  it = reg.map.find(id);
    if (it == reg.map.end()) {
        return nullptr;
    }
    auto handle = std::move(it->second);
    reg.map.erase(it);
    return handle;
}

std::shared_ptr<NativeSceneHandle> lookupSceneHandle(jlong id) {
    if (id <= 0) {
        return nullptr;
    }
    auto&                       reg = sceneHandleRegistry();
    std::lock_guard<std::mutex> lock(reg.mutex);
    const auto                  it = reg.map.find(id);
    return it == reg.map.end() ? nullptr : it->second;
}

std::shared_ptr<NativeSceneHandle> detachSceneHandle(jlong id) {
    if (id <= 0) {
        return nullptr;
    }
    auto&                       reg = sceneHandleRegistry();
    std::lock_guard<std::mutex> lock(reg.mutex);
    const auto                  it = reg.map.find(id);
    if (it == reg.map.end()) {
        return nullptr;
    }
    auto handle = std::move(it->second);
    reg.map.erase(it);
    return handle;
}

template<typename F>
void withActiveScene(jlong handle_id, F&& fn) {
    auto handle = lookupSceneHandle(handle_id);
    if (! handle || handle->stopping.load(std::memory_order_acquire)) {
        return;
    }
    std::lock_guard<std::mutex> lock(handle->op_mutex);
    if (handle->wallpaper && ! handle->stopping.load(std::memory_order_acquire)) {
        std::forward<F>(fn)(*handle->wallpaper);
    }
}

template<typename T>
class JniLocalRef {
public:
    JniLocalRef(JNIEnv* env, T ref) noexcept : env_(env), ref_(ref) {}
    ~JniLocalRef() {
        if (env_ != nullptr && ref_ != nullptr) {
            env_->DeleteLocalRef(ref_);
        }
    }
    JniLocalRef(const JniLocalRef&)            = delete;
    JniLocalRef& operator=(const JniLocalRef&) = delete;

    T get() const noexcept { return ref_; }
    explicit operator bool() const noexcept { return ref_ != nullptr; }

private:
    JNIEnv* env_;
    T       ref_;
};

struct BridgeJniState {
    std::mutex        mutex;
    std::atomic<bool> ready { false };
    JavaVM*           jvm { nullptr };
    jclass            scene_native_cls { nullptr };
    jmethodID         on_render_failure_mid { nullptr };
};

BridgeJniState& bridgeJniState() {
    static auto* const st = new BridgeJniState();
    return *st;
}

std::atomic<int>      g_log_level { static_cast<int>(rstd::log::LevelFilter::Warn) };
std::mutex&           loggerMutex() {
    static auto* const m = new std::mutex();
    return *m;
}
rstd::log::EnvLogger* g_logger { nullptr };

void notifyRenderFailure(jlong handle_id, jint vk_result) {
    auto& st = bridgeJniState();
    if (handle_id == 0 || ! st.ready.load(std::memory_order_acquire)) {
        return;
    }
    if (st.jvm == nullptr || st.scene_native_cls == nullptr || st.on_render_failure_mid == nullptr) {
        return;
    }
    JNIEnv*    env      = nullptr;
    bool       attached = false;
    const jint rc       = st.jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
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
        bool    attached;
        ~DetachGuard() {
            if (attached && jvm != nullptr) {
                jvm->DetachCurrentThread();
            }
        }
    } detach_guard { st.jvm, attached };

    env->CallStaticVoidMethod(st.scene_native_cls, st.on_render_failure_mid, handle_id, vk_result);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        __android_log_print(
            ANDROID_LOG_ERROR, kLogTag, "notifyRenderFailure: Java callback threw exception");
    }
}

template<class F>
void guarded(const char* fn, F&& f) {
    try {
        std::forward<F>(f)();
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "%s exception: %s", fn, e.what());
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "%s unknown exception", fn);
    }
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

void ensureRstdLogger() {
    std::lock_guard<std::mutex> lock(loggerMutex());
    if (g_logger != nullptr) return;
    // Intentionally leaked process-lifetime logger: prevents static-destruction-order UAF
    // if background render/engine threads emit logs during process teardown.
    // Keep default_level at Trace and control effective verbosity solely via rstd::log::set_max_level
    // so applyLogLevel() never mutates non-atomic EnvLogger fields concurrently with readers.
    auto* logger          = new rstd::log::EnvLogger();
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

void applyLogLevel(jint level) {
    const int clamped = std::clamp<int>(level, 0, 5);
    g_log_level.store(clamped, std::memory_order_relaxed);
    rstd::log::set_max_level(toLevelFilter(clamped));
}

std::string jstringToStdString(JNIEnv* env, jstring jstr) {
    if (env == nullptr || jstr == nullptr) return {};
    const jsize utf16_len = env->GetStringLength(jstr);
    if (utf16_len <= 0) return {};
    const jchar* chars = env->GetStringChars(jstr, nullptr);
    if (chars == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return {};
    }
    struct CharsGuard {
        JNIEnv*      env;
        jstring      str;
        const jchar* chars;
        ~CharsGuard() { env->ReleaseStringChars(str, chars); }
    } guard { env, jstr, chars };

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
    config.assets_dir      = ast;
    config.cache_dir       = cch;
    if (! cch.empty()) {
        config.script_storage_dir = cch + "/script-storage";
    }
    config.fps       = static_cast<uint32_t>(std::clamp<int>(fps, 5, 240));
    config.muted     = (muted != JNI_FALSE);
    config.volume    = std::isfinite(volume) ? std::clamp<float>(volume, 0.0f, 1.0f) : 1.0f;
    config.fill_mode = toFillMode(fill_mode);
    return config;
}

sr::RenderInitInfo makeRenderInitInfo(ANativeWindow* window, jint width, jint height,
                                      jlong handle_id, std::shared_ptr<std::atomic<bool>> alive) {
    sr::RenderInitInfo info;
    info.offscreen       = false;
    info.width           = static_cast<uint16_t>(std::clamp<int>(width, 1, 65535));
    info.height          = static_cast<uint16_t>(std::clamp<int>(height, 1, 65535));
    info.redraw_callback = []() {
    };
    info.failure_callback = [handle_id, alive = std::move(alive)](VkResult res) {
        __android_log_print(
            ANDROID_LOG_ERROR, kLogTag, "render failure: VkResult=%d", static_cast<int>(res));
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
        const VkAndroidSurfaceCreateInfoKHR ci {
            .sType  = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR,
            .pNext  = nullptr,
            .flags  = 0,
            .window = window,
        };
        return create_fn(inst, &ci, nullptr, out_surface);
    };
    return info;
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
    if (env->GetJavaVM(&vm) != JNI_OK || vm == nullptr) return;
    JniLocalRef<jclass> cls(env, env->FindClass("cn/mirage/scene/SceneNative"));
    if (env->ExceptionCheck() || ! cls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return;
    }
    jmethodID mid = env->GetStaticMethodID(cls.get(), "onNativeRenderFailure", "(JI)V");
    if (env->ExceptionCheck() || mid == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return;
    }
    jobject global_ref = env->NewGlobalRef(cls.get());
    if (env->ExceptionCheck() || global_ref == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (global_ref != nullptr) env->DeleteGlobalRef(global_ref);
        return;
    }
    st.scene_native_cls      = static_cast<jclass>(global_ref);
    st.on_render_failure_mid = mid;
    st.jvm                   = vm;
    st.ready.store(true, std::memory_order_release);
}
} // namespace

extern "C" {

int MirageSceneGetLogLevel() noexcept {
    return g_log_level.load(std::memory_order_relaxed);
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetLogLevel(JNIEnv*, jclass,
                                                                          jint level) {
    guarded("nativeSetLogLevel", [level]() {
        applyLogLevel(level);
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetForceSwBc(JNIEnv*, jclass,
                                                                           jboolean force) {
    guarded("nativeSetForceSwBc", [force]() {
        // Atomic process-local override in Device.cpp (never calls POSIX-UB setenv()).
        SceneRendererSetForceSwBc(force != JNI_FALSE ? 1 : 0);
    });
}

JNIEXPORT jlong JNICALL
Java_cn_mirage_scene_SceneNative_nativeStart(JNIEnv* env, jclass, jobject surface, jint width,
                                             jint height, jstring pkg_path, jstring assets_dir,
                                             jstring cache_dir, jint fps, jboolean muted,
                                             jfloat volume, jint fill_mode) {
    jlong result = 0;
    guarded("nativeStart", [&]() {
        ensureRstdLogger();
        ensureGlslangProcess();
        ensureBridgeJni(env);
        if (surface == nullptr) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "nativeStart: null surface");
            return;
        }
        const auto        start_time = std::chrono::steady_clock::now();
        const std::string pkg        = jstringToStdString(env, pkg_path);
        const std::string ast        = jstringToStdString(env, assets_dir);
        const std::string cch        = jstringToStdString(env, cache_dir);
        configureDiagnosticCache(cch);

        std::unique_ptr<ANativeWindow, decltype(&ANativeWindow_release)> window_guard(
            ANativeWindow_fromSurface(env, surface), &ANativeWindow_release);
        if (! window_guard) {
            __android_log_print(
                ANDROID_LOG_ERROR, kLogTag, "nativeStart: ANativeWindow_fromSurface failed");
            return;
        }

        auto handle       = std::make_shared<NativeSceneHandle>();
        handle->window    = window_guard.release();
        handle->wallpaper = std::make_unique<sr::SceneWallpaper>();

        if (! handle->wallpaper->init()) {
            __android_log_print(
                ANDROID_LOG_ERROR, kLogTag, "nativeStart: SceneWallpaper::init failed");
            return;
        }

        __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "nativeStart: %dx%d fps=%d muted=%d volume=%.2f fill=%d pkg=%s assets=%s cache=%s",
            width,
            height,
            fps,
            muted != JNI_FALSE ? 1 : 0,
            std::isfinite(volume) ? std::clamp<float>(volume, 0.0f, 1.0f) : 1.0f,
            fill_mode,
            pkg.c_str(),
            ast.c_str(),
            cch.c_str());

        handle->wallpaper->setOnFirstFrame([start_time, pkg]() {
            const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                std::chrono::steady_clock::now() - start_time)
                                .count();
            __android_log_print(ANDROID_LOG_INFO,
                                kLogTag,
                                "first_frame_ms=%lld pkg=%s",
                                static_cast<long long>(ms),
                                pkg.c_str());
        });

        const jlong handle_id = static_cast<jlong>(
            g_next_scene_handle_id.fetch_add(1, std::memory_order_relaxed));
        handle->wallpaper->configure(makeConfig(pkg, ast, cch, fps, muted, volume, fill_mode));
        handle->wallpaper->initVulkan(
            makeRenderInitInfo(handle->window, width, height, handle_id, handle->alive));
        handle->wallpaper->play();

        {
            auto&                       reg = sceneHandleRegistry();
            std::lock_guard<std::mutex> lock(reg.mutex);
            reg.map.emplace(handle_id, std::move(handle));
        }
        result = handle_id;
    });
    return result;
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeStop(JNIEnv*, jclass, jlong handle_id) {
    guarded("nativeStop", [handle_id]() {
        auto handle = detachSceneHandle(handle_id);
        if (! handle) return;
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
                                                                        jlong    handle_id,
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

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeTouch(JNIEnv*, jclass, jlong handle_id,
                                                                    jfloat x01, jfloat y01,
                                                                    jint action) {
    guarded("nativeTouch", [handle_id, x01, y01, action]() {
        withActiveScene(handle_id, [x01, y01, action](sr::SceneWallpaper& wp) {
            const double raw_x = std::isfinite(x01) ? static_cast<double>(x01) : 0.5;
            const double raw_y = std::isfinite(y01) ? static_cast<double>(y01) : 0.5;
            const double x     = std::clamp(raw_x, 0.0, 1.0);
            const double y     = std::clamp(raw_y, 0.0, 1.0);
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
                                                                       jlong    handle_id,
                                                                       jboolean muted) {
    guarded("nativeSetMuted", [handle_id, muted]() {
        withActiveScene(handle_id, [muted](sr::SceneWallpaper& wp) {
            wp.setMuted(muted != JNI_FALSE);
        });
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
                                                                        jlong  handle_id,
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
                                                                          jlong  handle_id,
                                                                          jfloat x, jfloat y) {
    guarded("nativeSetPosition", [handle_id, x, y]() {
        withActiveScene(handle_id, [x, y](sr::SceneWallpaper& wp) {
            const float cx = std::isfinite(x) ? std::clamp<float>(x, 0.0f, 1.0f) : 0.5f;
            const float cy = std::isfinite(y) ? std::clamp<float>(y, 0.0f, 1.0f) : 0.5f;
            wp.setPosition(sr::WallpaperPosition { cx, cy }.Normalized());
        });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetViewport(
    JNIEnv*, jclass, jlong handle_id, jfloat zoom, jfloat x, jfloat y) {
    guarded("nativeSetViewport", [handle_id, zoom, x, y]() {
        withActiveScene(handle_id, [zoom, x, y](sr::SceneWallpaper& wp) {
            const float cz =
                (std::isfinite(zoom) && zoom > 1.0f) ? std::clamp<float>(zoom, 1.0f, 16.0f) : 1.0f;
            const float cx = std::isfinite(x) ? std::clamp<float>(x, 0.0f, 1.0f) : 0.5f;
            const float cy = std::isfinite(y) ? std::clamp<float>(y, 0.0f, 1.0f) : 0.5f;
            wp.setViewport(cz, sr::WallpaperPosition { cx, cy }.Normalized());
        });
    });
}

JNIEXPORT jfloat JNICALL
Java_cn_mirage_scene_SceneNative_nativeGetContentAspect(JNIEnv*, jclass, jlong handle_id) {
    jfloat aspect = 0.0f;
    guarded("nativeGetContentAspect", [handle_id, &aspect]() {
        withActiveScene(handle_id, [&aspect](sr::SceneWallpaper& wp) {
            aspect = wp.contentAspect();
        });
    });
    return aspect;
}

JNIEXPORT jboolean JNICALL
Java_cn_mirage_scene_SceneNative_nativeAllowsVerticalCrop(JNIEnv*, jclass, jlong handle_id) {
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
                                                                          jint  fill_mode) {
    guarded("nativeSetFillMode", [handle_id, fill_mode]() {
        withActiveScene(handle_id, [fill_mode](sr::SceneWallpaper& wp) {
            wp.setFillMode(toFillMode(fill_mode));
        });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeSetUserProperty(JNIEnv* env, jclass,
                                                                              jlong   handle_id,
                                                                              jstring key,
                                                                              jstring raw_value) {
    guarded("nativeSetUserProperty", [env, handle_id, key, raw_value]() {
        if (key == nullptr) return;
        auto probe = lookupSceneHandle(handle_id);
        if (! probe || probe->stopping.load(std::memory_order_acquire)) return;
        const std::string k = jstringToStdString(env, key);
        const std::string v = jstringToStdString(env, raw_value);
        if (k.empty()) return;
        withActiveScene(handle_id, [&k, &v](sr::SceneWallpaper& wp) {
            wp.setUserPropertyRaw(k, v);
        });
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
        if (env == nullptr || left_arr == nullptr || right_arr == nullptr) return;
        const jsize left_len  = env->GetArrayLength(left_arr);
        const jsize right_len = env->GetArrayLength(right_arr);
        if (left_len < 64 || right_len < 64) return;
        auto probe = lookupSceneHandle(handle_id);
        if (! probe || probe->stopping.load(std::memory_order_acquire)) return;

        std::array<float, 64> left {};
        std::array<float, 64> right {};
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

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeTrimMemory(JNIEnv*, jclass,
                                                                         jlong handle_id) {
    guarded("nativeTrimMemory", [handle_id]() {
        withActiveScene(handle_id, [](sr::SceneWallpaper& wp) {
            wp.trimMemory();
        });
    });
}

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
            auto&                      lifecycle = bakeLifecycleState();
            std::lock_guard<std::mutex> lock(lifecycle.mutex);
            if (lifecycle.active) {
                __android_log_print(
                    ANDROID_LOG_ERROR, kLogTag, "nativeBakeOpen: another bake is active");
                return;
            }
            lifecycle.active = true;
        }

        struct ActiveBakeGuard {
            bool engaged { true };
            void dismiss() noexcept { engaged = false; }
            ~ActiveBakeGuard() {
                if (engaged) {
                    SceneRendererSetLiveFrameCallback(nullptr, nullptr);
                    setActiveBakeSink(nullptr);
                    auto&                      lifecycle = bakeLifecycleState();
                    std::lock_guard<std::mutex> lock(lifecycle.mutex);
                    lifecycle.active = false;
                }
            }
        } active_guard;

        const std::string pkg = jstringToStdString(env, pkg_path);
        const std::string ast = jstringToStdString(env, assets_dir);
        const std::string cch = jstringToStdString(env, cache_dir);
        configureDiagnosticCache(cch);

        auto handle            = std::make_shared<NativeBakeHandle>();
        handle->owns_bake_slot = true;
        active_guard.dismiss();
        handle->width          = static_cast<uint32_t>(std::clamp<int>(width, 64, 4096));
        handle->height        = static_cast<uint32_t>(std::clamp<int>(height, 64, 4096));
        handle->fps           = static_cast<uint32_t>(std::clamp<int>(fps, 5, 120));
        handle->include_audio = (muted == JNI_FALSE);
        handle->wallpaper     = std::make_unique<sr::SceneWallpaper>();
        if (! handle->wallpaper->init()) {
            __android_log_print(
                ANDROID_LOG_ERROR, kLogTag, "nativeBakeOpen: SceneWallpaper::init failed");
            handle->wallpaper.reset();
            return;
        }

        sr::SceneWallpaperConfig config = makeConfig(
            pkg, ast, cch, static_cast<jint>(handle->fps), muted, volume, fill_mode);
        config.offline          = true;
        config.random_seed      = 0;
        config.speed            = 1.0f;
        config.spectrum_enabled = false;
        const float cx =
            std::isfinite(position_x) ? std::clamp<float>(position_x, 0.0f, 1.0f) : 0.5f;
        const float cy =
            std::isfinite(position_y) ? std::clamp<float>(position_y, 0.0f, 1.0f) : 0.5f;
        config.position = sr::WallpaperPosition { cx, cy }.Normalized();

        handle->wallpaper->configure(std::move(config));

        if (prop_keys != nullptr && prop_vals != nullptr) {
            const jsize key_len = env->GetArrayLength(prop_keys);
            const jsize val_len = env->GetArrayLength(prop_vals);
            const jsize count   = std::min(key_len, val_len);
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
                if (! k.empty()) {
                    handle->wallpaper->setUserPropertyRaw(k, v);
                }
            }
        }

        sr::RenderInitInfo info;
        info.offscreen     = true;
        info.manual_frames = true;
        info.random_seed   = 0;
        info.width         = static_cast<uint16_t>(handle->width);
        info.height        = static_cast<uint16_t>(handle->height);
        info.video_hwdec   = "none";
        auto init_failed      = handle->init_failed;
        auto wait_state       = handle->wait_state;
        info.failure_callback = [init_failed, wait_state](VkResult res) {
            __android_log_print(
                ANDROID_LOG_ERROR, kLogTag, "bake render failure: VkResult=%d", static_cast<int>(res));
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

        __android_log_print(ANDROID_LOG_INFO,
                            kLogTag,
                            "nativeBakeOpen: %ux%u fps=%u audio=%d pos=(%.3f,%.3f) pkg=%s",
                            handle->width,
                            handle->height,
                            handle->fps,
                            handle->include_audio ? 1 : 0,
                            cx,
                            cy,
                            pkg.c_str());

        const jlong handle_id = static_cast<jlong>(
            g_next_bake_handle_id.fetch_add(1, std::memory_order_relaxed));
        {
            auto&                       reg = bakeHandleRegistry();
            std::lock_guard<std::mutex> lock(reg.mutex);
            reg.map.emplace(handle_id, std::move(handle));
        }
        result = handle_id;
    });
    return result;
}

JNIEXPORT jboolean JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeHasFailed(JNIEnv*, jclass,
                                                                               jlong handle_id) {
    jboolean failed = JNI_TRUE;
    guarded("nativeBakeHasFailed", [handle_id, &failed]() {
        auto handle = lookupBakeHandle(handle_id);
        if (! handle) {
            failed = JNI_TRUE;
            return;
        }
        const bool bad = handle->closed.load(std::memory_order_acquire)
                         || handle->init_failed->load(std::memory_order_acquire);
        failed = bad ? JNI_TRUE : JNI_FALSE;
    });
    return failed;
}

JNIEXPORT jboolean JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeWaitReady(JNIEnv*, jclass,
                                                                               jlong handle_id,
                                                                               jint  timeout_ms) {
    jboolean ready = JNI_FALSE;
    guarded("nativeBakeWaitReady", [handle_id, timeout_ms, &ready]() {
        auto handle = lookupBakeHandle(handle_id);
        if (! handle || handle->closed.load(std::memory_order_acquire)
            || handle->init_failed->load(std::memory_order_acquire)) {
            return;
        }
        const int  clamped_ms = std::clamp<int>(timeout_ms, 10, 10000);
        const auto deadline   = std::chrono::steady_clock::now() + std::chrono::milliseconds(clamped_ms);
        while (true) {
            if (handle->closed.load(std::memory_order_acquire)
                || handle->init_failed->load(std::memory_order_acquire)) {
                return;
            }
            {
                std::lock_guard<std::mutex> op_lock(handle->op_mutex);
                if (! handle->wallpaper || handle->closed.load(std::memory_order_acquire)) {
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
        auto handle = lookupBakeHandle(handle_id);
        if (! handle || handle->closed.load(std::memory_order_acquire)
            || handle->init_failed->load(std::memory_order_acquire)) {
            return;
        }
        std::lock_guard<std::mutex> lock(handle->op_mutex);
        if (handle->wallpaper
            && ! handle->closed.load(std::memory_order_acquire)
            && ! handle->init_failed->load(std::memory_order_acquire)) {
            aspect = handle->wallpaper->contentAspect();
        }
    });
    return aspect;
}

JNIEXPORT jint JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeRenderFrame(
    JNIEnv* env, jclass, jlong handle_id, jdouble time_sec, jdouble step_sec, jint audio_frames,
    jobject out_rgba_direct, jshortArray out_audio_pcm16) {
    jint out_code = -4;
    guarded("nativeBakeRenderFrame", [&]() {
        if (! std::isfinite(time_sec) || time_sec < 0.0
                || ! std::isfinite(step_sec) || step_sec <= 0.0 || step_sec > 1.0
                || audio_frames < 0 || audio_frames > 48000) {
            out_code = -1;
            return;
        }
        auto handle = lookupBakeHandle(handle_id);
        if (! handle || handle->closed.load(std::memory_order_acquire)
            || handle->init_failed->load(std::memory_order_acquire)) {
            out_code = -1;
            return;
        }
        std::lock_guard<std::mutex> op_lock(handle->op_mutex);
        if (! handle->wallpaper || handle->closed.load(std::memory_order_acquire)
            || handle->init_failed->load(std::memory_order_acquire)) {
            out_code = -1;
            return;
        }
        void*        dst_rgba       = nullptr;
        const size_t expected_bytes =
            static_cast<size_t>(handle->width) * static_cast<size_t>(handle->height) * 4u;
        if (out_rgba_direct != nullptr) {
            dst_rgba            = env->GetDirectBufferAddress(out_rgba_direct);
            const jlong dst_cap = env->GetDirectBufferCapacity(out_rgba_direct);
            if (dst_rgba == nullptr || dst_cap < static_cast<jlong>(expected_bytes)) {
                out_code = -1;
                return;
            }
        }

        auto completion = std::make_shared<BakeCompletion>();
        {
            std::lock_guard<std::mutex> wlock(handle->wait_state->mutex);
            if (handle->closed.load(std::memory_order_acquire)) {
                out_code = -1;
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
        } wait_reset { handle->wait_state };

        {
            std::lock_guard<std::mutex> lock(handle->sink->mutex);
            handle->sink->pixels.clear();
            handle->sink->width  = 0;
            handle->sink->height = 0;
        }

        const uint32_t req_samples =
            audio_frames > 0 ? static_cast<uint32_t>(audio_frames) : 0u;
        handle->wallpaper->renderOfflineFrame(
            time_sec,
            step_sec,
            req_samples,
            [completion](int status, std::vector<float> audio) {
                std::lock_guard<std::mutex> lock(completion->mutex);
                completion->status = status;
                completion->audio  = std::move(audio);
                completion->done   = true;
                completion->cv.notify_all();
            });

        {
            std::unique_lock<std::mutex> lock(completion->mutex);
            const bool completed = completion->cv.wait_for(
                lock, std::chrono::seconds(60), [&]() {
                    return completion->done
                           || completion->cancelled
                           || handle->closed.load(std::memory_order_acquire)
                           || handle->init_failed->load(std::memory_order_acquire);
                });
            if (! completed) {
                handle->timed_out.store(true, std::memory_order_release);
                out_code = -2;
                return;
            }
            if (completion->cancelled || handle->closed.load(std::memory_order_acquire)
                || handle->init_failed->load(std::memory_order_acquire)) {
                out_code = -1;
                return;
            }
        }
        if (completion->status != 0) {
            out_code = completion->status > 0 ? -completion->status : -4;
            return;
        }
        if (dst_rgba != nullptr) {
            std::lock_guard<std::mutex> lock(handle->sink->mutex);
            if (handle->sink->pixels.size() < expected_bytes ||
                handle->sink->width != handle->width ||
                handle->sink->height != handle->height) {
                out_code = -3;
                return;
            }
            std::memcpy(dst_rgba, handle->sink->pixels.data(), expected_bytes);
        }

        jint shorts_written = 0;
        if (out_audio_pcm16 != nullptr && handle->include_audio && ! completion->audio.empty()) {
            const jsize arr_len = env->GetArrayLength(out_audio_pcm16);
            if (arr_len > 0) {
                const size_t copy_size =
                    std::min<size_t>(static_cast<size_t>(arr_len), completion->audio.size());
                const jsize copy_len = static_cast<jsize>(copy_size);
                if (copy_len > 0) {
                    handle->pcm_scratch.resize(copy_size);
                    for (jsize i = 0; i < copy_len; ++i) {
                        const float sample  = completion->audio[static_cast<size_t>(i)];
                        const float clamped = std::isfinite(sample)
                                                  ? std::clamp<float>(sample, -1.0f, 1.0f)
                                                  : 0.0f;
                        const long q        = std::lrint(clamped * 32767.0f);
                        handle->pcm_scratch[static_cast<size_t>(i)] =
                            static_cast<jshort>(std::clamp<long>(q, -32767L, 32767L));
                    }
                    env->SetShortArrayRegion(
                        out_audio_pcm16, 0, copy_len, handle->pcm_scratch.data());
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        out_code = -4;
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
        auto handle = detachBakeHandle(handle_id);
        if (! handle) {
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
                std::lock_guard<std::mutex> op_lock(h->op_mutex);
                h->teardownLocked();
            }).detach();
            return;
        }
        std::lock_guard<std::mutex> op_lock(handle->op_mutex);
        handle->teardownLocked();
    });
}

} // extern "C"
