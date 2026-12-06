#pragma once

#include <jni.h>

namespace mirage_jni {

template<typename T>
class LocalRef {
public:
    LocalRef(JNIEnv* env, T ref) noexcept : env_(env), ref_(ref) {}
    ~LocalRef() {
        if (env_ != nullptr && ref_ != nullptr) {
            env_->DeleteLocalRef(ref_);
        }
    }

    LocalRef(const LocalRef&) = delete;
    LocalRef& operator=(const LocalRef&) = delete;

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

}  // namespace mirage_jni
