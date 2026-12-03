#include "direct_workshop_config_gen.h"
#include "jni_local_ref.h"

#include <cstddef>
#include <cstdint>
#include <jni.h>
#include <new>

namespace {

#if MIRAGE_DIRECT_CONFIGURED

void secure_zero(void* ptr, size_t len) {
    if (ptr == nullptr || len == 0) {
        return;
    }
    volatile uint8_t* p = static_cast<volatile uint8_t*>(ptr);
    for (size_t i = 0; i < len; ++i) {
        p[i] = 0;
    }
}

constexpr uint64_t kSplitMixGamma = 0x9E3779B97F4A7C15ULL;
constexpr uint64_t kSplitMixMul1 = 0xBF58476D1CE4E5B9ULL;
constexpr uint64_t kSplitMixMul2 = 0x94D049BB133111EBULL;
constexpr uint64_t kKeyStateDomain = 0x4B4559315F5631ULL;
constexpr uint64_t kProviderStateDomain = 0x505256325F5631ULL;

__attribute__((noinline))
uint8_t load_u8(const volatile uint8_t* p) {
    return *p;
}

__attribute__((noinline))
uint64_t load_u64(const volatile uint64_t* p) {
    return *p;
}

uint64_t next_sm64(uint64_t& state) {
    state += kSplitMixGamma;
    uint64_t z = state;
    z = (z ^ (z >> 30)) * kSplitMixMul1;
    z = (z ^ (z >> 27)) * kSplitMixMul2;
    return z ^ (z >> 31);
}

// Note: SplitMix64 masking is casual static-analysis deterrence only; it does not provide
// cryptographic secrecy because seed/mask tables reside alongside ciphertext in .rodata and
// nativeLoadConfig() returns plaintext Java String[] values on the ART heap.
__attribute__((noinline))
void decode_key(uint64_t k0, uint64_t k1, uint8_t* out_raw) {
    uint64_t st = k0 ^ k1 ^ kKeyStateDomain;
    for (size_t i = 0; i < kKeyLen; ++i) {
        const uint8_t ks = static_cast<uint8_t>(next_sm64(st) & 0xFFu);
        const uint8_t enc = load_u8(&kKeyEnc[i]);
        const uint8_t shifted = static_cast<uint8_t>(
                (enc ^ ks) - static_cast<uint8_t>((i * 37u + 11u) & 0xFFu));
        out_raw[i] = static_cast<uint8_t>((shifted >> 3) | (shifted << 5));
    }
}

__attribute__((noinline))
void decode_providers(uint64_t k2, uint64_t k3, char* out_str) {
    uint64_t st = k2 ^ k3 ^ kProviderStateDomain;
    for (size_t i = 0; i < kProvidersLen; ++i) {
        const uint8_t ks = static_cast<uint8_t>(next_sm64(st) & 0xFFu);
        const uint8_t enc = load_u8(&kProvidersEnc[i]);
        const uint8_t shifted = static_cast<uint8_t>(
                (enc ^ ks) - static_cast<uint8_t>((i * 53u + 29u) & 0xFFu));
        out_str[i] = static_cast<char>(static_cast<uint8_t>((shifted >> 5) | (shifted << 3)));
    }
    out_str[kProvidersLen] = '\0';
}

class ScopedSecretChars {
public:
    explicit ScopedSecretChars(size_t size) noexcept
        : data_(new (std::nothrow) char[size]), size_(data_ != nullptr ? size : 0) {
        if (data_ != nullptr && size > 0) {
            data_[size - 1] = '\0';
        }
    }

    ~ScopedSecretChars() {
        secure_zero(data_, size_);
        delete[] data_;
    }

    ScopedSecretChars(const ScopedSecretChars&) = delete;
    ScopedSecretChars& operator=(const ScopedSecretChars&) = delete;

    char* data() noexcept { return data_; }
    explicit operator bool() const noexcept { return data_ != nullptr; }

private:
    char* data_;
    size_t size_;
};

#endif

jboolean nativeConfigured(JNIEnv*, jclass) {
    return MIRAGE_DIRECT_CONFIGURED ? JNI_TRUE : JNI_FALSE;
}

jobjectArray nativeLoadConfig(JNIEnv* env, jclass) {
#if !MIRAGE_DIRECT_CONFIGURED
    (void) env;
    return nullptr;
#else
    if (env == nullptr) {
        return nullptr;
    }

    const uint64_t k0 = load_u64(&kSeedA[0]) ^ load_u64(&kSeedB[0]);
    const uint64_t k1 = load_u64(&kSeedA[1]) ^ load_u64(&kSeedB[1]);
    const uint64_t k2 = load_u64(&kSeedA[2]) ^ load_u64(&kSeedB[2]);
    const uint64_t k3 = load_u64(&kSeedA[3]) ^ load_u64(&kSeedB[3]);

    uint8_t raw_key[kKeyLen];
    char hex_key[kKeyLen * 2 + 1];
    decode_key(k0, k1, raw_key);
    static constexpr char kHexDigits[] = "0123456789abcdef";
    for (size_t i = 0; i < kKeyLen; ++i) {
        const uint8_t b = raw_key[i];
        hex_key[i * 2] = kHexDigits[(b >> 4) & 0x0Fu];
        hex_key[i * 2 + 1] = kHexDigits[b & 0x0Fu];
    }
    hex_key[kKeyLen * 2] = '\0';
    secure_zero(raw_key, sizeof(raw_key));

    mirage_jni::LocalRef<jstring> j_key(env, env->NewStringUTF(hex_key));
    secure_zero(hex_key, sizeof(hex_key));
    if (!j_key || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        return nullptr;
    }

    ScopedSecretChars providers(kProvidersLen + 1);
    if (!providers) {
        return nullptr;
    }
    decode_providers(k2, k3, providers.data());
    bool ascii_valid = true;
    for (size_t i = 0; i < kProvidersLen; ++i) {
        const auto c = static_cast<unsigned char>(providers.data()[i]);
        if (c < 0x20u || c > 0x7Eu) {
            ascii_valid = false;
            break;
        }
    }
    mirage_jni::LocalRef<jstring> j_providers(
            env, ascii_valid ? env->NewStringUTF(providers.data()) : nullptr);
    if (!j_providers || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        return nullptr;
    }

    mirage_jni::LocalRef<jclass> string_cls(env, env->FindClass("java/lang/String"));
    if (!string_cls || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        return nullptr;
    }

    mirage_jni::LocalRef<jobjectArray> result(
            env, env->NewObjectArray(2, string_cls.get(), nullptr));
    if (!result || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        return nullptr;
    }

    env->SetObjectArrayElement(result.get(), 0, j_key.get());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    env->SetObjectArrayElement(result.get(), 1, j_providers.get());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return result.release();
#endif
}

const JNINativeMethod kDirectWorkshopMethods[] = {
    {"nativeConfigured", "()Z", reinterpret_cast<void*>(&nativeConfigured)},
    {"nativeLoadConfig", "()[Ljava/lang/String;", reinterpret_cast<void*>(&nativeLoadConfig)},
};

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    if (vm == nullptr) {
        return JNI_ERR;
    }
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        return JNI_ERR;
    }
    // Register DirectWorkshopNative opportunistically: failure here must never break
    // unrelated BC7/ETC2/LZ4 native decoding exported from libmirage_scene_decoder.so.
    mirage_jni::LocalRef<jclass> cls(env, env->FindClass("cn/mirage/mobilehelper/DirectWorkshopNative"));
    if (!cls || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        return JNI_VERSION_1_6;
    }
    const jint rc = env->RegisterNatives(
            cls.get(),
            kDirectWorkshopMethods,
            static_cast<jint>(sizeof(kDirectWorkshopMethods) / sizeof(kDirectWorkshopMethods[0])));
    if (rc != JNI_OK && env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    return JNI_VERSION_1_6;
}
