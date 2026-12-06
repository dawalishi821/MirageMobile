#include <android/log.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <mutex>
#include <thread>

#include "SceneBridgeInternal.h"

namespace {
constexpr const char* kLogTag = "MirageScene";
constexpr size_t kMaxLineLength = 1024;

int dup2Retry(int oldfd, int newfd) noexcept {
    int rc = 0;
    do {
        rc = dup2(oldfd, newfd);
    } while (rc < 0 && errno == EINTR);
    return rc;
}

int relocateAboveStdio(int fd) noexcept {
    if (fd < 0 || fd > STDERR_FILENO) {
        return fd;
    }
    const int relocated = fcntl(fd, F_DUPFD_CLOEXEC, STDERR_FILENO + 1);
    close(fd);
    return relocated < 0 ? -1 : relocated;
}

int inferLogPriority(const char* line, size_t len) noexcept {
    if (len >= 3) {
        for (size_t i = 0; i + 2 < len; ++i) {
            if (line[i] == '[' && line[i + 2] == ']') {
                if (line[i + 1] == 'E')
                    return ANDROID_LOG_ERROR;
                if (line[i + 1] == 'W')
                    return ANDROID_LOG_WARN;
                if (line[i + 1] == 'D')
                    return ANDROID_LOG_DEBUG;
                if (line[i + 1] == 'T')
                    return ANDROID_LOG_VERBOSE;
            }
            if (i + 4 < len && line[i] == 'E' && line[i + 1] == 'R' && line[i + 2] == 'R' &&
                line[i + 3] == 'O' && line[i + 4] == 'R') {
                return ANDROID_LOG_ERROR;
            }
            if (i + 3 < len && line[i] == 'W' && line[i + 1] == 'A' && line[i + 2] == 'R' &&
                line[i + 3] == 'N') {
                return ANDROID_LOG_WARN;
            }
        }
    }
    return ANDROID_LOG_INFO;
}

void writeLogLine(const char* buf, size_t len) noexcept {
    if (len == 0)
        return;
    if (MirageSceneGetLogLevel() <= 0) {
        return;
    }
    char tmp[kMaxLineLength + 1];
    const size_t n = len < kMaxLineLength ? len : kMaxLineLength;
    for (size_t i = 0; i < n; ++i) {
        tmp[i] = (buf[i] == '\0') ? ' ' : buf[i];
    }
    tmp[n] = '\0';
    __android_log_write(inferLogPriority(tmp, n), kLogTag, tmp);
}

// Allocation-free pipe pump so OOM or Scudo allocator locks during crash logging can never
// abort/deadlock.
void pumpFdToLogcat(int read_fd) noexcept {
    pthread_setname_np(pthread_self(), "MirageLogPump");
    char line[kMaxLineLength];
    size_t line_len = 0;
    char buf[2048];
    for (;;) {
        const ssize_t n = read(read_fd, buf, sizeof(buf));
        if (n < 0) {
            if (errno == EINTR)
                continue;
            break;
        }
        if (n == 0)
            break;
        for (ssize_t i = 0; i < n; ++i) {
            const char c = buf[i];
            if (c == '\n') {
                if (line_len > 0 && line[line_len - 1] == '\r')
                    --line_len;
                writeLogLine(line, line_len);
                line_len = 0;
            } else {
                line[line_len++] = c;
                if (line_len >= kMaxLineLength) {
                    writeLogLine(line, line_len);
                    line_len = 0;
                }
            }
        }
    }
    if (line_len > 0) {
        writeLogLine(line, line_len);
    }
    close(read_fd);
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    try {
        static std::once_flag once;
        std::call_once(once, []() {
            fflush(stdout);
            fflush(stderr);
            int pfd[2]{-1, -1};
            if (pipe2(pfd, O_CLOEXEC) != 0) {
                return;
            }
            // Ensure neither pipe end occupies fd 0/1/2 so dup2 onto stdout/stderr can never
            // clobber the reader thread's read_fd.
            pfd[0] = relocateAboveStdio(pfd[0]);
            pfd[1] = relocateAboveStdio(pfd[1]);
            if (pfd[0] < 0 || pfd[1] < 0) {
                if (pfd[0] >= 0)
                    close(pfd[0]);
                if (pfd[1] >= 0)
                    close(pfd[1]);
                return;
            }
            // Start the reader thread BEFORE redirecting stdout/stderr so thread-spawn failure
            // can never leave process-wide stdout/stderr pointing at a readerless 64KB pipe.
            try {
                std::thread(pumpFdToLogcat, pfd[0]).detach();
            } catch (...) {
                close(pfd[0]);
                close(pfd[1]);
                return;
            }
            // Do NOT call setvbuf() on active stdout/stderr in a multithreaded process (ISO C11
            // UB).
            if (dup2Retry(pfd[1], STDOUT_FILENO) < 0) {
                __android_log_print(ANDROID_LOG_WARN, kLogTag, "dup2(stdout) failed: %d", errno);
            }
            if (dup2Retry(pfd[1], STDERR_FILENO) < 0) {
                __android_log_print(ANDROID_LOG_WARN, kLogTag, "dup2(stderr) failed: %d", errno);
            }
            close(pfd[1]);
        });
    } catch (...) {
        // Never allow C++ exceptions to cross extern "C" JNI_OnLoad.
    }
    return JNI_VERSION_1_6;
}
