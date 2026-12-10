#pragma once

#include <android/log.h>
#include <jni.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <utility>

extern "C" {
int MirageSceneGetLogLevel() noexcept;
void SceneRendererSetLiveFrameCallback(void (*)(const uint8_t*, uint32_t, uint32_t, void*), void*);
void SceneRendererSetDiagnosticCacheDir(const char* path);
void SceneRendererSetForceSwBc(int force);
void SceneRendererSetLowEndProfile(int mode);
void SceneRendererSetFullQualityBake(int enabled);
std::size_t SceneRendererGetLastGpuName(char* out, std::size_t cap);
}

namespace mirage_scene_jni {

constexpr const char* kLogTag = "MirageScene";

template<typename T>
class JniLocalRef {
public:
    JniLocalRef(JNIEnv* env, T ref) noexcept : env_(env), ref_(ref) {}
    ~JniLocalRef() {
        if (env_ != nullptr && ref_ != nullptr) {
            env_->DeleteLocalRef(ref_);
        }
    }
    JniLocalRef(const JniLocalRef&) = delete;
    JniLocalRef& operator=(const JniLocalRef&) = delete;

    T get() const noexcept { return ref_; }
    T release() noexcept {
        T out = ref_;
        ref_ = nullptr;
        return out;
    }
    explicit operator bool() const noexcept { return ref_ != nullptr; }

private:
    JNIEnv* env_;
    T ref_;
};

// Thread-safe handle table backed by an intentionally leaked process-lifetime heap singleton,
// preventing static-destructor UAF on exit() while detached teardown threads drain Vulkan.
template<typename T>
class HandleRegistry {
public:
    static HandleRegistry& instance() {
        static auto* const reg = new HandleRegistry();
        return *reg;
    }

    jlong allocateId() noexcept {
        return static_cast<jlong>(next_id_.fetch_add(1, std::memory_order_relaxed));
    }

    void insert(jlong id, std::shared_ptr<T> handle) {
        std::lock_guard<std::mutex> lock(mutex_);
        map_.emplace(id, std::move(handle));
    }

    std::shared_ptr<T> lookup(jlong id) {
        if (id <= 0) {
            return nullptr;
        }
        std::lock_guard<std::mutex> lock(mutex_);
        const auto it = map_.find(id);
        return it == map_.end() ? nullptr : it->second;
    }

    std::shared_ptr<T> detach(jlong id) {
        if (id <= 0) {
            return nullptr;
        }
        std::lock_guard<std::mutex> lock(mutex_);
        const auto it = map_.find(id);
        if (it == map_.end()) {
            return nullptr;
        }
        auto handle = std::move(it->second);
        map_.erase(it);
        return handle;
    }

private:
    std::mutex mutex_;
    std::unordered_map<jlong, std::shared_ptr<T>> map_;
    std::atomic<int64_t> next_id_{1};
};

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

void ensureRstdLogger();
void ensureGlslangProcess();
void ensureBridgeJni(JNIEnv* env);
void configureDiagnosticCache(const std::string& cache_dir);
std::string jstringToStdString(JNIEnv* env, jstring jstr);
bool isDirectBufferReadOnly(JNIEnv* env, jobject buf);

}  // namespace mirage_scene_jni
