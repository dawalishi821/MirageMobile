#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wunused-function"
#define BCDEC_STATIC
#define BCDEC_IMPLEMENTATION
#include "bcdec.h"
#pragma clang diagnostic pop

#include <jni.h>
#include <pthread.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <climits>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <mutex>
#include <thread>
#include <type_traits>

#include "jni_local_ref.h"
#include "lz4/lz4.h"
#include "scene_etc2.h"

namespace {

constexpr size_t kMaxCodecBufferBytes = 64u * 1024u * 1024u;
constexpr size_t kScratchTrimBytes = 256u * 1024u;

constexpr int kTexFormatBc3 = 4;
constexpr int kTexFormatBc2 = 6;
constexpr int kTexFormatBc1 = 7;
constexpr int kTexFormatBc7 = 12;

template<typename T>
class ScratchBuffer {
    static_assert(std::is_trivially_copyable_v<T>, "ScratchBuffer requires trivially copyable T");

public:
    ScratchBuffer() = default;
    ~ScratchBuffer() { release(); }

    ScratchBuffer(const ScratchBuffer&) = delete;
    ScratchBuffer& operator=(const ScratchBuffer&) = delete;

    bool resize(size_t count) {
        if (count == 0) {
            size_ = 0;
            return true;
        }
        if (count > SIZE_MAX / sizeof(T)) {
            return false;
        }
        const size_t bytes = count * sizeof(T);
        if (bytes > kMaxCodecBufferBytes) {
            return false;
        }
        if (bytes > byte_capacity_) {
            void* fresh = std::malloc(bytes);
            if (fresh == nullptr) {
                return false;
            }
            std::free(data_);
            data_ = static_cast<T*>(fresh);
            byte_capacity_ = bytes;
        }
        size_ = count;
        return true;
    }

    void trim(size_t max_bytes) {
        if (byte_capacity_ > max_bytes) {
            release();
        }
    }

    void release() {
        std::free(data_);
        data_ = nullptr;
        size_ = 0;
        byte_capacity_ = 0;
    }

    T* data() { return data_; }
    const T* data() const { return data_; }

private:
    T* data_ = nullptr;
    size_t size_ = 0;
    size_t byte_capacity_ = 0;
};

template<typename T>
struct ScratchTrimGuard {
    ScratchBuffer<T>& buf_;
    size_t max_bytes_;
    ~ScratchTrimGuard() { buf_.trim(max_bytes_); }
};

ScratchBuffer<uint8_t>& tls_scratch_a() {
    thread_local ScratchBuffer<uint8_t> buf;
    return buf;
}

ScratchBuffer<uint8_t>& tls_scratch_b() {
    thread_local ScratchBuffer<uint8_t> buf;
    return buf;
}

struct BufferReadOnlyCache {
    std::mutex mutex;
    std::atomic<jmethodID> mid{nullptr};
    jclass buffer_cls{nullptr};
};

BufferReadOnlyCache& buffer_read_only_cache() {
    static auto* const cache = new BufferReadOnlyCache();
    return *cache;
}

bool is_buffer_read_only(JNIEnv* env, jobject buf) {
    if (env == nullptr || buf == nullptr) {
        return true;
    }
    auto& cache = buffer_read_only_cache();
    jmethodID mid = cache.mid.load(std::memory_order_acquire);
    if (mid == nullptr) {
        std::lock_guard<std::mutex> lock(cache.mutex);
        mid = cache.mid.load(std::memory_order_relaxed);
        if (mid == nullptr) {
            mirage_jni::LocalRef<jclass> buffer_cls(env, env->FindClass("java/nio/Buffer"));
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

class NativeEtcPool {
public:
    static NativeEtcPool& instance() {
        // Intentionally leaked process-lifetime pool: avoids atexit destruction racing with active
        // workers.
        static auto* const pool = new NativeEtcPool();
        return *pool;
    }

    void encode(const uint32_t* argb, int width, int block_rows, int requested_workers,
                uint8_t* out) {
        if (requested_workers <= 1 || block_rows <= 4 || max_helpers_ <= 0 ||
            in_use_.exchange(true, std::memory_order_acquire)) {
            mirage_etc2::encode_etc2_rgba8_argb_block_rows(argb, width, out, 0, block_rows);
            return;
        }

        const int target_helpers = std::min(max_helpers_, requested_workers - 1);
        int helper_count = 0;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            while (live_workers_ < target_helpers) {
                if (!spawn_detached_worker_locked()) {
                    break;
                }
            }
            helper_count = std::min(target_helpers, live_workers_);
            argb_ = argb;
            width_ = width;
            block_rows_ = block_rows;
            out_ = out;
            next_row_.store(0, std::memory_order_relaxed);
            if (helper_count > 0) {
                job_active_ = true;
                expected_helpers_ = helper_count;
                claimed_helpers_ = 0;
                active_helpers_ = helper_count;
                job_id_++;
            }
        }

        if (helper_count > 0) {
            work_cv_.notify_all();
        }

        run_chunks();

        {
            std::unique_lock<std::mutex> lock(mutex_);
            if (helper_count > 0) {
                done_cv_.wait(lock, [this]() { return active_helpers_ == 0; });
            }
            job_active_ = false;
            expected_helpers_ = 0;
            argb_ = nullptr;
            out_ = nullptr;
        }
        in_use_.store(false, std::memory_order_release);
    }

private:
    NativeEtcPool() {
        const unsigned int hw = std::thread::hardware_concurrency();
        const unsigned int total = std::clamp(hw == 0 ? 4U : hw, 1U, 8U);
        max_helpers_ = total > 1 ? static_cast<int>(total - 1) : 0;
    }

    ~NativeEtcPool() = default;

    static void* worker_trampoline(void* arg) {
        static_cast<NativeEtcPool*>(arg)->worker_loop();
        return nullptr;
    }

    // ndk-build compiles with -fno-exceptions; pthread_create returns an error code cleanly
    // without requiring C++ exception handling around std::thread construction.
    bool spawn_detached_worker_locked() {
        pthread_attr_t attr;
        if (pthread_attr_init(&attr) != 0) {
            return false;
        }
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_t tid;
        const int rc = pthread_create(&tid, &attr, &NativeEtcPool::worker_trampoline, this);
        pthread_attr_destroy(&attr);
        if (rc != 0) {
            return false;
        }
        live_workers_++;
        return true;
    }

    void run_chunks() {
        const int total = block_rows_;
        const int width = width_;
        const uint32_t* argb = argb_;
        uint8_t* out = out_;
        constexpr int kChunkRows = 4;
        while (true) {
            const int start = next_row_.fetch_add(kChunkRows, std::memory_order_relaxed);
            if (start >= total) {
                break;
            }
            const int end = std::min(total, start + kChunkRows);
            mirage_etc2::encode_etc2_rgba8_argb_block_rows(argb, width, out, start, end);
        }
    }

    void worker_loop() {
        uint64_t seen_job = 0;
        while (true) {
            bool active = false;
            {
                std::unique_lock<std::mutex> lock(mutex_);
                const bool woke =
                    work_cv_.wait_for(lock, std::chrono::seconds(5),
                                      [this, seen_job]() { return job_id_ != seen_job; });
                if (!woke && job_id_ == seen_job) {
                    live_workers_--;
                    return;
                }
                seen_job = job_id_;
                if (job_active_ && claimed_helpers_ < expected_helpers_) {
                    claimed_helpers_++;
                    active = true;
                }
            }
            if (!active) {
                continue;
            }

            run_chunks();

            std::lock_guard<std::mutex> lock(mutex_);
            if (--active_helpers_ == 0) {
                done_cv_.notify_one();
            }
        }
    }

    int max_helpers_ = 0;
    std::atomic<bool> in_use_{false};
    std::atomic<int> next_row_{0};
    std::mutex mutex_;
    std::condition_variable work_cv_;
    std::condition_variable done_cv_;
    const uint32_t* argb_ = nullptr;
    uint8_t* out_ = nullptr;
    int width_ = 0;
    int block_rows_ = 0;
    int live_workers_ = 0;
    int expected_helpers_ = 0;
    int claimed_helpers_ = 0;
    int active_helpers_ = 0;
    bool job_active_ = false;
    uint64_t job_id_ = 0;
};

int bc_block_bytes(int format) {
    switch (format) {
    case kTexFormatBc1: return 8;
    case kTexFormatBc3:
    case kTexFormatBc2:
    case kTexFormatBc7: return 16;
    default: return 0;
    }
}

inline bool decode_bc_block_rgba(int format, const uint8_t* src, uint8_t block[64]) {
    switch (format) {
    case kTexFormatBc3: bcdec_bc3(src, block, 16); return true;
    case kTexFormatBc2: bcdec_bc2(src, block, 16); return true;
    case kTexFormatBc1: bcdec_bc1(src, block, 16); return true;
    case kTexFormatBc7: bcdec_bc7(src, block, 16); return true;
    default: return false;
    }
}

inline bool ranges_overlap(const void* a, size_t a_len, const void* b, size_t b_len) {
    if (a_len == 0 || b_len == 0) {
        return false;
    }
    const auto a_start = reinterpret_cast<uintptr_t>(a);
    const auto b_start = reinterpret_cast<uintptr_t>(b);
    return a_start < b_start ? (b_start - a_start) < a_len : (a_start - b_start) < b_len;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL Java_cn_mirage_mobilehelper_SceneBlockTexture_decodeBcStrip(
    JNIEnv* env, jclass, jint format, jbyteArray source, jint source_offset, jint source_width,
    jint copy_width, jint height, jintArray output, jint output_offset, jint output_stride) {
    if (source == nullptr || output == nullptr || source_width < 1 || source_width > 16384 ||
        copy_width < 1 || copy_width > source_width || height < 1 || height > 512 ||
        output_stride < copy_width || output_stride > 16384 || source_offset < 0 ||
        output_offset < 0) {
        return JNI_FALSE;
    }
    const int block_bytes = bc_block_bytes(format);
    if (block_bytes == 0) {
        return JNI_FALSE;
    }

    const int src_blocks_x = (source_width + 3) / 4;
    const int copy_blocks_x = (copy_width + 3) / 4;
    const int blocks_y = (height + 3) / 4;
    const int64_t src_bytes = static_cast<int64_t>(blocks_y) * src_blocks_x * block_bytes;
    const int64_t dst_ints = static_cast<int64_t>(height) * output_stride;
    if (src_bytes <= 0 || src_bytes > 8 * 1024 * 1024 || dst_ints <= 0 ||
        dst_ints > 8 * 1024 * 1024) {
        return JNI_FALSE;
    }
    if (src_bytes > env->GetArrayLength(source) - source_offset ||
        dst_ints > env->GetArrayLength(output) - output_offset) {
        return JNI_FALSE;
    }

    ScratchBuffer<uint8_t>& src_buf = tls_scratch_a();
    ScratchBuffer<uint8_t>& dst_bytes = tls_scratch_b();
    ScratchTrimGuard<uint8_t> src_trim{src_buf, kScratchTrimBytes};
    ScratchTrimGuard<uint8_t> dst_trim{dst_bytes, kScratchTrimBytes};
    if (!src_buf.resize(static_cast<size_t>(src_bytes)) ||
        !dst_bytes.resize(static_cast<size_t>(dst_ints) * sizeof(uint32_t))) {
        return JNI_FALSE;
    }
    auto* dst_ptr = reinterpret_cast<uint32_t*>(dst_bytes.data());

    env->GetByteArrayRegion(source, source_offset, static_cast<jsize>(src_bytes),
                            reinterpret_cast<jbyte*>(src_buf.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }

    alignas(16) uint8_t block[64];
    const size_t row_src_stride = static_cast<size_t>(src_blocks_x) * block_bytes;
    for (int by = 0; by < blocks_y; ++by) {
        const uint8_t* block_row = src_buf.data() + static_cast<size_t>(by) * row_src_stride;
        const int valid_rows = std::min(4, height - by * 4);
        for (int bx = 0; bx < copy_blocks_x; ++bx) {
            if (!decode_bc_block_rgba(format, block_row + static_cast<size_t>(bx) * block_bytes,
                                      block)) {
                return JNI_FALSE;
            }
            const int x0 = bx * 4;
            const int valid_cols = std::min(4, copy_width - x0);
            for (int r = 0; r < valid_rows; ++r) {
                uint32_t* dst = dst_ptr + static_cast<size_t>(by * 4 + r) * output_stride + x0;
                const uint8_t* src_row = block + r * 16;
                for (int c = 0; c < valid_cols; ++c) {
                    const uint8_t* px = src_row + c * 4;
                    dst[c] = (static_cast<uint32_t>(px[3]) << 24) |
                             (static_cast<uint32_t>(px[0]) << 16) |
                             (static_cast<uint32_t>(px[1]) << 8) | static_cast<uint32_t>(px[2]);
                }
            }
        }
    }
    if (output_stride > copy_width) {
        for (int y = 0; y < height; ++y) {
            uint32_t* row = dst_ptr + static_cast<size_t>(y) * output_stride;
            const uint32_t edge = row[copy_width - 1] & UINT32_C(0x00ffffff);
            std::fill(row + copy_width, row + output_stride, edge);
        }
    }

    env->SetIntArrayRegion(output, output_offset, static_cast<jsize>(dst_ints),
                           reinterpret_cast<const jint*>(dst_ptr));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_cn_mirage_mobilehelper_SceneTexturePixels_encodeEtcRows(
    JNIEnv* env, jclass, jintArray pixels, jint width, jint height, jint requested_workers,
    jbyteArray output) {
    if (pixels == nullptr || output == nullptr || width < 4 || width > 16384 || (width & 3) != 0 ||
        height < 4 || height > 512 || (height & 3) != 0) {
        return JNI_FALSE;
    }
    // ETC2 RGBA8 stores 16 bytes for each 4x4 block (= 1 byte per pixel).
    const int64_t pixel_count_64 = static_cast<int64_t>(width) * height;
    if (pixel_count_64 > 8 * 1024 * 1024) {
        return JNI_FALSE;
    }
    const auto pixel_count = static_cast<jsize>(pixel_count_64);
    if (env->GetArrayLength(pixels) < pixel_count || env->GetArrayLength(output) < pixel_count) {
        return JNI_FALSE;
    }

    ScratchBuffer<uint8_t>& input_bytes = tls_scratch_a();
    ScratchBuffer<uint8_t>& out_buf = tls_scratch_b();
    ScratchTrimGuard<uint8_t> in_trim{input_bytes, kScratchTrimBytes};
    ScratchTrimGuard<uint8_t> out_trim{out_buf, kScratchTrimBytes};
    if (!input_bytes.resize(static_cast<size_t>(pixel_count) * sizeof(uint32_t)) ||
        !out_buf.resize(static_cast<size_t>(pixel_count))) {
        return JNI_FALSE;
    }
    auto* input_ptr = reinterpret_cast<uint32_t*>(input_bytes.data());

    env->GetIntArrayRegion(pixels, 0, pixel_count, reinterpret_cast<jint*>(input_ptr));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }

    const int workers = std::clamp(static_cast<int>(requested_workers), 1, 8);
    NativeEtcPool::instance().encode(input_ptr, width, height >> 2, workers, out_buf.data());

    env->SetByteArrayRegion(output, 0, pixel_count, reinterpret_cast<const jbyte*>(out_buf.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL Java_cn_mirage_mobilehelper_SceneLz4_compressArray(
    JNIEnv* env, jclass, jbyteArray input, jint length, jbyteArray output) {
    if (input == nullptr || output == nullptr || env->IsSameObject(input, output) || length <= 0 ||
        length > LZ4_MAX_INPUT_SIZE || static_cast<size_t>(length) > kMaxCodecBufferBytes ||
        length > env->GetArrayLength(input)) {
        return 0;
    }
    const int capacity = env->GetArrayLength(output);
    if (capacity <= 0 || static_cast<size_t>(capacity) > kMaxCodecBufferBytes) {
        return 0;
    }

    ScratchBuffer<uint8_t>& src_buf = tls_scratch_a();
    ScratchBuffer<uint8_t>& dst_buf = tls_scratch_b();
    ScratchTrimGuard<uint8_t> src_trim{src_buf, kScratchTrimBytes};
    ScratchTrimGuard<uint8_t> dst_trim{dst_buf, kScratchTrimBytes};
    if (!src_buf.resize(static_cast<size_t>(length)) ||
        !dst_buf.resize(static_cast<size_t>(capacity))) {
        return 0;
    }
    env->GetByteArrayRegion(input, 0, length, reinterpret_cast<jbyte*>(src_buf.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return 0;
    }
    const int size =
        LZ4_compress_default(reinterpret_cast<const char*>(src_buf.data()),
                             reinterpret_cast<char*>(dst_buf.data()), length, capacity);
    if (size > 0) {
        env->SetByteArrayRegion(output, 0, size, reinterpret_cast<const jbyte*>(dst_buf.data()));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return 0;
        }
    }
    return size;
}

extern "C" JNIEXPORT jint JNICALL Java_cn_mirage_mobilehelper_SceneLz4_compressBuffers(
    JNIEnv* env, jclass, jobject input, jobject output) {
    if (input == nullptr || output == nullptr || env->IsSameObject(input, output) ||
        is_buffer_read_only(env, output)) {
        return 0;
    }
    const auto* src = static_cast<const char*>(env->GetDirectBufferAddress(input));
    auto* dst = static_cast<char*>(env->GetDirectBufferAddress(output));
    const jlong in_cap = env->GetDirectBufferCapacity(input);
    const jlong out_cap = env->GetDirectBufferCapacity(output);
    if (src == nullptr || dst == nullptr || in_cap <= 0 || in_cap > LZ4_MAX_INPUT_SIZE ||
        out_cap <= 0 || out_cap > INT_MAX) {
        return 0;
    }
    if (ranges_overlap(src, static_cast<size_t>(in_cap), dst, static_cast<size_t>(out_cap))) {
        return 0;
    }
    return LZ4_compress_default(src, dst, static_cast<int>(in_cap), static_cast<int>(out_cap));
}

extern "C" JNIEXPORT jboolean JNICALL Java_cn_mirage_mobilehelper_SceneLz4_decompressBuffer(
    JNIEnv* env, jclass, jobject input, jint offset, jint length, jbyteArray output) {
    if (input == nullptr || output == nullptr) {
        return JNI_FALSE;
    }
    const auto* base = static_cast<const char*>(env->GetDirectBufferAddress(input));
    const jlong capacity = env->GetDirectBufferCapacity(input);
    const jint expected = env->GetArrayLength(output);
    if (base == nullptr || offset < 0 || length < 1 || expected < 1 ||
        static_cast<size_t>(expected) > kMaxCodecBufferBytes || offset > capacity ||
        length > capacity - offset) {
        return JNI_FALSE;
    }
    ScratchBuffer<uint8_t>& dst_buf = tls_scratch_b();
    ScratchTrimGuard<uint8_t> dst_trim{dst_buf, kScratchTrimBytes};
    if (!dst_buf.resize(static_cast<size_t>(expected))) {
        return JNI_FALSE;
    }
    const int decoded = LZ4_decompress_safe(base + offset, reinterpret_cast<char*>(dst_buf.data()),
                                            length, expected);
    if (decoded != expected) {
        return JNI_FALSE;
    }
    env->SetByteArrayRegion(output, 0, expected, reinterpret_cast<const jbyte*>(dst_buf.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_cn_mirage_mobilehelper_SceneLz4_decompressArray(
    JNIEnv* env, jclass, jbyteArray input, jint offset, jint length, jbyteArray output) {
    if (input == nullptr || output == nullptr || env->IsSameObject(input, output)) {
        return JNI_FALSE;
    }
    const jint in_len = env->GetArrayLength(input);
    const jint expected = env->GetArrayLength(output);
    if (offset < 0 || length < 1 || expected < 1 ||
        static_cast<size_t>(length) > kMaxCodecBufferBytes ||
        static_cast<size_t>(expected) > kMaxCodecBufferBytes || offset > in_len ||
        length > in_len - offset) {
        return JNI_FALSE;
    }
    ScratchBuffer<uint8_t>& src_buf = tls_scratch_a();
    ScratchBuffer<uint8_t>& dst_buf = tls_scratch_b();
    ScratchTrimGuard<uint8_t> src_trim{src_buf, kScratchTrimBytes};
    ScratchTrimGuard<uint8_t> dst_trim{dst_buf, kScratchTrimBytes};
    if (!src_buf.resize(static_cast<size_t>(length)) ||
        !dst_buf.resize(static_cast<size_t>(expected))) {
        return JNI_FALSE;
    }
    env->GetByteArrayRegion(input, offset, length, reinterpret_cast<jbyte*>(src_buf.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    const int decoded =
        LZ4_decompress_safe(reinterpret_cast<const char*>(src_buf.data()),
                            reinterpret_cast<char*>(dst_buf.data()), length, expected);
    if (decoded != expected) {
        return JNI_FALSE;
    }
    env->SetByteArrayRegion(output, 0, expected, reinterpret_cast<const jbyte*>(dst_buf.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}
