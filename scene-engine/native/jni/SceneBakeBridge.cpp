#define VK_USE_PLATFORM_ANDROID_KHR

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <poll.h>
#include <unistd.h>
#include <vulkan/vulkan.h>

#include <algorithm>
#include <array>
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
constexpr jint kBakeErrCancelled = -5;
constexpr jint kAhbPresentErr = -2;
constexpr uint32_t kMaxPreviewEdge = 1080u;

#ifndef EGL_RECORDABLE_ANDROID
#    define EGL_RECORDABLE_ANDROID 0x3142
#endif

constexpr const char* kVsOes = R"(
attribute vec2 aPos;
attribute vec2 aTex;
varying vec2 vTex;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vTex = aTex;
}
)";

constexpr const char* kFsOes = R"(
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTex;
uniform samplerExternalOES uTex;
void main() {
    gl_FragColor = texture2D(uTex, vTex);
}
)";

// Top-down Vulkan AHB layout (row 0 = top -> GL tex v=0 = top edge y=+1).
constexpr float kQuadTopDown[16] = {
    -1.0f, 1.0f, 0.0f, 0.0f, -1.0f, -1.0f, 0.0f, 1.0f,
    1.0f,  1.0f, 1.0f, 0.0f, 1.0f,  -1.0f, 1.0f, 1.0f,
};

// Top-down AHB rotated 90 deg CCW so playback with orientationHint(90) is upright.
constexpr float kQuadTopDownRot90[16] = {
    -1.0f, 1.0f, 1.0f, 0.0f, -1.0f, -1.0f, 0.0f, 0.0f,
    1.0f,  1.0f, 1.0f, 1.0f, 1.0f,  -1.0f, 0.0f, 1.0f,
};

// Flipped vertically for FBO glReadPixels so CPU bytes come out top-down.
constexpr float kQuadFboTopDown[16] = {
    -1.0f, 1.0f, 0.0f, 1.0f, -1.0f, -1.0f, 0.0f, 0.0f,
    1.0f,  1.0f, 1.0f, 1.0f, 1.0f,  -1.0f, 1.0f, 0.0f,
};

void closeFd(int& fd) noexcept {
    if (fd >= 0) {
        ::close(fd);
        fd = -1;
    }
}

void waitSyncFdCpu(int& fd) noexcept {
    if (fd < 0) {
        return;
    }
    struct pollfd pfd {};
    pfd.fd = fd;
    pfd.events = POLLIN;
    (void)::poll(&pfd, 1, 5000);
    closeFd(fd);
}

GLuint compileGlShader(GLenum type, const char* src) noexcept {
    const GLuint shader = glCreateShader(type);
    if (shader == 0) {
        return 0;
    }
    glShaderSource(shader, 1, &src, nullptr);
    glCompileShader(shader);
    GLint ok = 0;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (ok == 0) {
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

GLuint linkOesProgram() noexcept {
    const GLuint vs = compileGlShader(GL_VERTEX_SHADER, kVsOes);
    if (vs == 0) {
        return 0;
    }
    const GLuint fs = compileGlShader(GL_FRAGMENT_SHADER, kFsOes);
    if (fs == 0) {
        glDeleteShader(vs);
        return 0;
    }
    const GLuint prog = glCreateProgram();
    if (prog == 0) {
        glDeleteShader(vs);
        glDeleteShader(fs);
        return 0;
    }
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint linked = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &linked);
    if (linked == 0) {
        glDeleteProgram(prog);
        return 0;
    }
    return prog;
}

bool hasExtension(const char* list, const char* ext) noexcept {
    if (list == nullptr || ext == nullptr || ext[0] == '\0') {
        return false;
    }
    const size_t ext_len = std::strlen(ext);
    const char* cur = list;
    while (cur != nullptr && *cur != '\0') {
        while (*cur == ' ') {
            ++cur;
        }
        const char* end = cur;
        while (*end != '\0' && *end != ' ') {
            ++end;
        }
        if (static_cast<size_t>(end - cur) == ext_len && std::memcmp(cur, ext, ext_len) == 0) {
            return true;
        }
        cur = end;
    }
    return false;
}

class AhbEglBlitter {
public:
    ~AhbEglBlitter() { detach(); }

    bool attach(ANativeWindow* window, const std::vector<AHardwareBuffer*>& ahbs, uint32_t src_w,
                uint32_t src_h, uint32_t enc_w, uint32_t enc_h, bool rot90) {
        detach();
        if (window == nullptr || ahbs.empty() || src_w == 0 || src_h == 0 || enc_w == 0 ||
            enc_h == 0) {
            return false;
        }

        egl_get_native_buf_ = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(
            eglGetProcAddress("eglGetNativeClientBufferANDROID"));
        egl_create_image_ =
            reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(eglGetProcAddress("eglCreateImageKHR"));
        egl_destroy_image_ =
            reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(eglGetProcAddress("eglDestroyImageKHR"));
        egl_create_sync_ =
            reinterpret_cast<PFNEGLCREATESYNCKHRPROC>(eglGetProcAddress("eglCreateSyncKHR"));
        egl_destroy_sync_ =
            reinterpret_cast<PFNEGLDESTROYSYNCKHRPROC>(eglGetProcAddress("eglDestroySyncKHR"));
        egl_wait_sync_ =
            reinterpret_cast<PFNEGLWAITSYNCKHRPROC>(eglGetProcAddress("eglWaitSyncKHR"));
        egl_client_wait_sync_ = reinterpret_cast<PFNEGLCLIENTWAITSYNCKHRPROC>(
            eglGetProcAddress("eglClientWaitSyncKHR"));
        egl_dup_fence_fd_ = reinterpret_cast<PFNEGLDUPNATIVEFENCEFDANDROIDPROC>(
            eglGetProcAddress("eglDupNativeFenceFDANDROID"));
        egl_presentation_time_ = reinterpret_cast<PFNEGLPRESENTATIONTIMEANDROIDPROC>(
            eglGetProcAddress("eglPresentationTimeANDROID"));
        gl_egl_image_target_ = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
            eglGetProcAddress("glEGLImageTargetTexture2DOES"));

        if (!egl_get_native_buf_ || !egl_create_image_ || !egl_destroy_image_ ||
            !egl_presentation_time_ || !gl_egl_image_target_) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "AhbEglBlitter: required EGL/GLES extension entrypoints missing");
            return false;
        }

        display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (display_ == EGL_NO_DISPLAY) {
            return false;
        }
        EGLint major = 0;
        EGLint minor = 0;
        if (!eglInitialize(display_, &major, &minor)) {
            display_ = EGL_NO_DISPLAY;
            return false;
        }
        const char* egl_exts = eglQueryString(display_, EGL_EXTENSIONS);
        if (!hasExtension(egl_exts, "EGL_ANDROID_image_native_buffer") ||
            !hasExtension(egl_exts, "EGL_KHR_image_base") ||
            !hasExtension(egl_exts, "EGL_ANDROID_presentation_time")) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "AhbEglBlitter: required EGL extensions missing");
            display_ = EGL_NO_DISPLAY;
            return false;
        }
        has_native_fence_sync_ = hasExtension(egl_exts, "EGL_ANDROID_native_fence_sync") &&
                                 egl_create_sync_ != nullptr && egl_destroy_sync_ != nullptr;
        has_wait_sync_ = hasExtension(egl_exts, "EGL_KHR_wait_sync") && egl_wait_sync_ != nullptr;

        static constexpr EGLint kAttribsRecordable[] = {
            EGL_RED_SIZE,
            8,
            EGL_GREEN_SIZE,
            8,
            EGL_BLUE_SIZE,
            8,
            EGL_ALPHA_SIZE,
            8,
            EGL_RENDERABLE_TYPE,
            EGL_OPENGL_ES2_BIT,
            EGL_SURFACE_TYPE,
            EGL_WINDOW_BIT,
            EGL_RECORDABLE_ANDROID,
            1,
            EGL_NONE,
        };
        static constexpr EGLint kAttribsBasic[] = {
            EGL_RED_SIZE,
            8,
            EGL_GREEN_SIZE,
            8,
            EGL_BLUE_SIZE,
            8,
            EGL_ALPHA_SIZE,
            8,
            EGL_RENDERABLE_TYPE,
            EGL_OPENGL_ES2_BIT,
            EGL_SURFACE_TYPE,
            EGL_WINDOW_BIT,
            EGL_NONE,
        };
        EGLConfig config = nullptr;
        EGLint num_cfg = 0;
        if (!eglChooseConfig(display_, kAttribsRecordable, &config, 1, &num_cfg) || num_cfg <= 0 ||
            config == nullptr) {
            num_cfg = 0;
            if (!eglChooseConfig(display_, kAttribsBasic, &config, 1, &num_cfg) || num_cfg <= 0 ||
                config == nullptr) {
                display_ = EGL_NO_DISPLAY;
                return false;
            }
        }

        static constexpr EGLint kCtxAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
        context_ = eglCreateContext(display_, config, EGL_NO_CONTEXT, kCtxAttribs);
        if (context_ == EGL_NO_CONTEXT) {
            detach();
            return false;
        }

        ANativeWindow_acquire(window);
        window_ = window;
        static constexpr EGLint kSurfAttribs[] = {EGL_NONE};
        surface_ = eglCreateWindowSurface(display_, config, window_, kSurfAttribs);
        if (surface_ == EGL_NO_SURFACE) {
            detach();
            return false;
        }

        if (!eglMakeCurrent(display_, surface_, surface_, context_)) {
            detach();
            return false;
        }

        const char* gl_exts = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
        if (!hasExtension(gl_exts, "GL_OES_EGL_image_external")) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "AhbEglBlitter: GL_OES_EGL_image_external missing");
            detach();
            return false;
        }

        program_ = linkOesProgram();
        if (program_ == 0) {
            detach();
            return false;
        }
        pos_loc_ = glGetAttribLocation(program_, "aPos");
        tex_loc_ = glGetAttribLocation(program_, "aTex");
        sampler_loc_ = glGetUniformLocation(program_, "uTex");
        if (pos_loc_ < 0 || tex_loc_ < 0 || sampler_loc_ < 0) {
            detach();
            return false;
        }

        src_width_ = src_w;
        src_height_ = src_h;
        encode_width_ = enc_w;
        encode_height_ = enc_h;
        rotate90_ = rot90;

        slots_.resize(ahbs.size());
        for (size_t i = 0; i < ahbs.size(); ++i) {
            AHardwareBuffer* ahb = ahbs[i];
            if (ahb == nullptr) {
                detach();
                return false;
            }
            AHardwareBuffer_acquire(ahb);
            slots_[i].ahb = ahb;

            const EGLClientBuffer client_buf = egl_get_native_buf_(ahb);
            if (client_buf == nullptr) {
                detach();
                return false;
            }
            static constexpr EGLint kImgAttribs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
            const EGLImageKHR image = egl_create_image_(
                display_, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client_buf, kImgAttribs);
            if (image == EGL_NO_IMAGE_KHR) {
                detach();
                return false;
            }
            slots_[i].egl_image = image;

            GLuint tex = 0;
            glGenTextures(1, &tex);
            if (tex == 0) {
                detach();
                return false;
            }
            slots_[i].gl_tex = tex;
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, tex);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            gl_egl_image_target_(GL_TEXTURE_EXTERNAL_OES, static_cast<GLeglImageOES>(image));
            if (glGetError() != GL_NO_ERROR) {
                detach();
                return false;
            }
        }
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "AhbEglBlitter attached (%ux%u -> %ux%u rot90=%d slots=%zu fence=%d)",
                            src_w, src_h, enc_w, enc_h, rot90 ? 1 : 0, slots_.size(),
                            has_native_fence_sync_ ? 1 : 0);
        return true;
    }

    int presentSlot(uint32_t slot_idx, int vk_sync_fd, int64_t pts_ns, uint8_t* preview_dst,
                    size_t preview_cap, uint32_t* out_prev_w, uint32_t* out_prev_h) {
        if (display_ == EGL_NO_DISPLAY || surface_ == EGL_NO_SURFACE ||
            context_ == EGL_NO_CONTEXT || slot_idx >= slots_.size()) {
            closeFd(vk_sync_fd);
            return kAhbPresentErr;
        }
        if (eglGetCurrentContext() != context_ || eglGetCurrentSurface(EGL_DRAW) != surface_) {
            if (!eglMakeCurrent(display_, surface_, surface_, context_)) {
                closeFd(vk_sync_fd);
                return kAhbPresentErr;
            }
        }

        if (vk_sync_fd >= 0) {
            if (has_native_fence_sync_ && (has_wait_sync_ || egl_client_wait_sync_ != nullptr)) {
                const EGLint sync_attribs[] = {EGL_SYNC_NATIVE_FENCE_FD_ANDROID, vk_sync_fd,
                                               EGL_NONE};
                const EGLSyncKHR sync =
                    egl_create_sync_(display_, EGL_SYNC_NATIVE_FENCE_ANDROID, sync_attribs);
                if (sync != EGL_NO_SYNC_KHR) {
                    // EGL takes ownership of vk_sync_fd upon successful eglCreateSyncKHR.
                    vk_sync_fd = -1;
                    bool waited = false;
                    if (has_wait_sync_) {
                        waited = (egl_wait_sync_(display_, sync, 0) == EGL_TRUE);
                    }
                    if (!waited && egl_client_wait_sync_ != nullptr) {
                        (void)egl_client_wait_sync_(display_, sync, 0, 5'000'000'000ULL);
                    }
                    egl_destroy_sync_(display_, sync);
                } else {
                    waitSyncFdCpu(vk_sync_fd);
                }
            } else {
                waitSyncFdCpu(vk_sync_fd);
            }
        }

        const GLuint tex = slots_[slot_idx].gl_tex;
        if (preview_dst != nullptr && preview_cap > 0) {
            capturePreview(tex, preview_dst, preview_cap, out_prev_w, out_prev_h);
        }

        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, static_cast<GLsizei>(encode_width_), static_cast<GLsizei>(encode_height_));
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);
        drawQuad(tex, rotate90_ ? kQuadTopDownRot90 : kQuadTopDown);

        egl_presentation_time_(display_, surface_, static_cast<EGLnsecsANDROID>(pts_ns));
        if (!eglSwapBuffers(display_, surface_)) {
            return kAhbPresentErr;
        }

        int release_fd = -1;
        if (has_native_fence_sync_ && egl_dup_fence_fd_ != nullptr) {
            static constexpr EGLint kEmpty[] = {EGL_NONE};
            const EGLSyncKHR rel_sync =
                egl_create_sync_(display_, EGL_SYNC_NATIVE_FENCE_ANDROID, kEmpty);
            if (rel_sync != EGL_NO_SYNC_KHR) {
                glFlush();
                release_fd = egl_dup_fence_fd_(display_, rel_sync);
                egl_destroy_sync_(display_, rel_sync);
            }
        }
        if (release_fd < 0) {
            glFinish();
        }
        return release_fd;
    }

    void detach() {
        if (display_ != EGL_NO_DISPLAY) {
            if (context_ != EGL_NO_CONTEXT && surface_ != EGL_NO_SURFACE &&
                eglMakeCurrent(display_, surface_, surface_, context_)) {
                if (preview_fbo_ != 0) {
                    glDeleteFramebuffers(1, &preview_fbo_);
                    preview_fbo_ = 0;
                }
                if (preview_tex_ != 0) {
                    glDeleteTextures(1, &preview_tex_);
                    preview_tex_ = 0;
                }
                for (auto& slot : slots_) {
                    if (slot.gl_tex != 0) {
                        glDeleteTextures(1, &slot.gl_tex);
                        slot.gl_tex = 0;
                    }
                }
                if (program_ != 0) {
                    glDeleteProgram(program_);
                    program_ = 0;
                }
            }
            for (auto& slot : slots_) {
                if (slot.egl_image != EGL_NO_IMAGE_KHR && egl_destroy_image_ != nullptr) {
                    egl_destroy_image_(display_, slot.egl_image);
                    slot.egl_image = EGL_NO_IMAGE_KHR;
                }
            }
            eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (surface_ != EGL_NO_SURFACE) {
                eglDestroySurface(display_, surface_);
                surface_ = EGL_NO_SURFACE;
            }
            if (context_ != EGL_NO_CONTEXT) {
                eglDestroyContext(display_, context_);
                context_ = EGL_NO_CONTEXT;
            }
            // Never call eglTerminate(EGL_DEFAULT_DISPLAY): shared by HWUI/WebView in process.
            eglReleaseThread();
            display_ = EGL_NO_DISPLAY;
        }
        for (auto& slot : slots_) {
            if (slot.ahb != nullptr) {
                AHardwareBuffer_release(slot.ahb);
                slot.ahb = nullptr;
            }
        }
        slots_.clear();
        if (window_ != nullptr) {
            ANativeWindow_release(window_);
            window_ = nullptr;
        }
        preview_w_ = 0;
        preview_h_ = 0;
    }

private:
    struct Slot {
        AHardwareBuffer* ahb{nullptr};
        EGLImageKHR egl_image{EGL_NO_IMAGE_KHR};
        GLuint gl_tex{0};
    };

    void drawQuad(GLuint tex, const float* quad) noexcept {
        glUseProgram(program_);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, tex);
        if (sampler_loc_ >= 0) {
            glUniform1i(sampler_loc_, 0);
        }
        if (pos_loc_ >= 0) {
            glEnableVertexAttribArray(static_cast<GLuint>(pos_loc_));
            glVertexAttribPointer(static_cast<GLuint>(pos_loc_), 2, GL_FLOAT, GL_FALSE, 16, quad);
        }
        if (tex_loc_ >= 0) {
            glEnableVertexAttribArray(static_cast<GLuint>(tex_loc_));
            glVertexAttribPointer(static_cast<GLuint>(tex_loc_), 2, GL_FLOAT, GL_FALSE, 16,
                                  quad + 2);
        }
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        if (pos_loc_ >= 0) {
            glDisableVertexAttribArray(static_cast<GLuint>(pos_loc_));
        }
        if (tex_loc_ >= 0) {
            glDisableVertexAttribArray(static_cast<GLuint>(tex_loc_));
        }
    }

    void capturePreview(GLuint tex, uint8_t* dst, size_t cap, uint32_t* out_w,
                        uint32_t* out_h) noexcept {
        if (preview_fbo_ == 0) {
            const uint32_t longest = std::max(src_width_, src_height_);
            if (longest <= kMaxPreviewEdge) {
                preview_w_ = src_width_;
                preview_h_ = src_height_;
            } else {
                const float scale =
                    static_cast<float>(kMaxPreviewEdge) / static_cast<float>(longest);
                preview_w_ = std::max<uint32_t>(
                    2u, static_cast<uint32_t>(std::lround(src_width_ * scale)) & ~1u);
                preview_h_ = std::max<uint32_t>(
                    2u, static_cast<uint32_t>(std::lround(src_height_ * scale)) & ~1u);
            }
            glGenTextures(1, &preview_tex_);
            glBindTexture(GL_TEXTURE_2D, preview_tex_);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, static_cast<GLsizei>(preview_w_),
                         static_cast<GLsizei>(preview_h_), 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
            glGenFramebuffers(1, &preview_fbo_);
            glBindFramebuffer(GL_FRAMEBUFFER, preview_fbo_);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                                   preview_tex_, 0);
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                glBindFramebuffer(GL_FRAMEBUFFER, 0);
                glDeleteFramebuffers(1, &preview_fbo_);
                glDeleteTextures(1, &preview_tex_);
                preview_fbo_ = 0;
                preview_tex_ = 0;
                return;
            }
        }
        const size_t need = static_cast<size_t>(preview_w_) * static_cast<size_t>(preview_h_) * 4u;
        if (cap < need) {
            return;
        }
        glBindFramebuffer(GL_FRAMEBUFFER, preview_fbo_);
        glViewport(0, 0, static_cast<GLsizei>(preview_w_), static_cast<GLsizei>(preview_h_));
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);
        drawQuad(tex, kQuadFboTopDown);
        while (glGetError() != GL_NO_ERROR) {}
        glReadPixels(0, 0, static_cast<GLsizei>(preview_w_), static_cast<GLsizei>(preview_h_),
                     GL_RGBA, GL_UNSIGNED_BYTE, dst);
        if (glGetError() != GL_NO_ERROR) {
            return;
        }
        if (out_w != nullptr) {
            *out_w = preview_w_;
        }
        if (out_h != nullptr) {
            *out_h = preview_h_;
        }
    }

    EGLDisplay display_{EGL_NO_DISPLAY};
    EGLContext context_{EGL_NO_CONTEXT};
    EGLSurface surface_{EGL_NO_SURFACE};
    ANativeWindow* window_{nullptr};
    GLuint program_{0};
    GLint pos_loc_{-1};
    GLint tex_loc_{-1};
    GLint sampler_loc_{-1};
    GLuint preview_fbo_{0};
    GLuint preview_tex_{0};
    uint32_t preview_w_{0};
    uint32_t preview_h_{0};
    uint32_t src_width_{0};
    uint32_t src_height_{0};
    uint32_t encode_width_{0};
    uint32_t encode_height_{0};
    bool rotate90_{false};
    bool has_native_fence_sync_{false};
    bool has_wait_sync_{false};
    std::vector<Slot> slots_;

    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC egl_get_native_buf_{nullptr};
    PFNEGLCREATEIMAGEKHRPROC egl_create_image_{nullptr};
    PFNEGLDESTROYIMAGEKHRPROC egl_destroy_image_{nullptr};
    PFNEGLCREATESYNCKHRPROC egl_create_sync_{nullptr};
    PFNEGLDESTROYSYNCKHRPROC egl_destroy_sync_{nullptr};
    PFNEGLWAITSYNCKHRPROC egl_wait_sync_{nullptr};
    PFNEGLCLIENTWAITSYNCKHRPROC egl_client_wait_sync_{nullptr};
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC egl_dup_fence_fd_{nullptr};
    PFNEGLPRESENTATIONTIMEANDROIDPROC egl_presentation_time_{nullptr};
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC gl_egl_image_target_{nullptr};
};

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
    sr::OfflineFrameResult frame;
    int status{1};

    ~BakeCompletion() { closeFd(frame.ahb_sync_fd); }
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
    std::mutex blitter_mutex;
    std::shared_ptr<BakeWaitState> wait_state{std::make_shared<BakeWaitState>()};
    std::shared_ptr<std::atomic<bool>> cancel_flag{std::make_shared<std::atomic<bool>>(false)};
    std::unique_ptr<sr::SceneWallpaper> wallpaper;
    std::unique_ptr<AhbEglBlitter> ahb_blitter;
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
        if (cancel_flag) {
            cancel_flag->store(true, std::memory_order_release);
        }
        if (wait_state) {
            wait_state->cancel();
        }
    }

    void teardownLocked() {
        try {
            {
                std::lock_guard<std::mutex> block(blitter_mutex);
                ahb_blitter.reset();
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
                                        const std::string& cch,
                                        const std::string& script_storage_dir, jint fps,
                                        jboolean muted, jfloat volume, jint fill_mode,
                                        jfloat position_x, jfloat position_y) {
    sr::SceneWallpaperConfig config;
    config.source_pkg_path = pkg;
    config.assets_dir = ast;
    config.cache_dir = cch;
    if (!script_storage_dir.empty()) {
        config.script_storage_dir = script_storage_dir;
    } else if (!cch.empty()) {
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

jint writeAudioPcm16(JNIEnv* env, NativeBakeHandle& handle, const std::vector<float>& audio,
                     jshortArray out_audio_pcm16) {
    if (out_audio_pcm16 == nullptr || !handle.include_audio || audio.empty()) {
        return 0;
    }
    const jsize arr_len = env->GetArrayLength(out_audio_pcm16);
    if (arr_len <= 0) {
        return 0;
    }
    const size_t copy_size = std::min<size_t>(static_cast<size_t>(arr_len), audio.size());
    const jsize copy_len = static_cast<jsize>(copy_size);
    if (copy_len <= 0) {
        return 0;
    }
    handle.pcm_scratch.resize(copy_size);
    for (size_t i = 0; i < copy_size; ++i) {
        const float sample = audio[i];
        const float clamped = std::isfinite(sample) ? std::clamp<float>(sample, -1.0f, 1.0f) : 0.0f;
        const long q = std::lrint(clamped * 32767.0f);
        handle.pcm_scratch[i] = static_cast<jshort>(std::clamp<long>(q, -32767L, 32767L));
    }
    env->SetShortArrayRegion(out_audio_pcm16, 0, copy_len, handle.pcm_scratch.data());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return kBakeErrInternalOrJni;
    }
    return copy_len;
}

jlong openBakeSession(JNIEnv* env, jstring pkg_path, jstring assets_dir, jstring cache_dir,
                      jstring script_storage_dir, jint width, jint height, jint fps, jboolean muted,
                      jfloat volume, jint fill_mode, jobjectArray prop_keys, jobjectArray prop_vals,
                      jfloat position_x, jfloat position_y, jboolean enable_ahb_export) {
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
                    auto& lifecycle = bakeLifecycleState();
                    std::lock_guard<std::mutex> lock(lifecycle.mutex);
                    lifecycle.active = false;
                }
            }
        } active_guard;

        const std::string pkg = jstringToStdString(env, pkg_path);
        const std::string ast = jstringToStdString(env, assets_dir);
        const std::string cch = jstringToStdString(env, cache_dir);
        const std::string ssd =
            script_storage_dir != nullptr ? jstringToStdString(env, script_storage_dir) : "";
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
        handle->wallpaper->configure(makeBakeConfig(
            pkg, ast, cch, ssd, static_cast<jint>(handle->fps), muted, volume, fill_mode, cx, cy));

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
        info.offscreen_skip_ex_swapchain = true;
        info.offscreen_ahb_export = (enable_ahb_export != JNI_FALSE);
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

        handle->wallpaper->initVulkan(std::move(info));

        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "nativeBakeOpen: %ux%u fps=%u audio=%d ahb_req=%d pos=(%.3f,%.3f) "
                            "pkg=%s",
                            handle->width, handle->height, handle->fps,
                            handle->include_audio ? 1 : 0, enable_ahb_export != JNI_FALSE ? 1 : 0,
                            cx, cy, pkg.c_str());

        auto& registry = BakeHandleRegistry::instance();
        const jlong handle_id = registry.allocateId();
        registry.insert(handle_id, std::move(handle));
        result = handle_id;
    });
    return result;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeOpen(
    JNIEnv* env, jclass, jstring pkg_path, jstring assets_dir, jstring cache_dir, jint width,
    jint height, jint fps, jboolean muted, jfloat volume, jint fill_mode, jobjectArray prop_keys,
    jobjectArray prop_vals, jfloat position_x, jfloat position_y) {
    return openBakeSession(env, pkg_path, assets_dir, cache_dir, nullptr, width, height, fps, muted,
                           volume, fill_mode, prop_keys, prop_vals, position_x, position_y,
                           JNI_FALSE);
}

JNIEXPORT jlong JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeOpenEx(
    JNIEnv* env, jclass, jstring pkg_path, jstring assets_dir, jstring cache_dir,
    jstring script_storage_dir, jint width, jint height, jint fps, jboolean muted, jfloat volume,
    jint fill_mode, jobjectArray prop_keys, jobjectArray prop_vals, jfloat position_x,
    jfloat position_y, jboolean enable_ahb_export) {
    return openBakeSession(env, pkg_path, assets_dir, cache_dir, script_storage_dir, width, height,
                           fps, muted, volume, fill_mode, prop_keys, prop_vals, position_x,
                           position_y, enable_ahb_export);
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
        const auto clamped_ms = static_cast<uint32_t>(std::clamp<int>(timeout_ms, 10, 10000));
        std::lock_guard<std::mutex> op_lock(handle->op_mutex);
        if (!handle->wallpaper || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            return;
        }
        ready = handle->wallpaper->waitSceneReady(clamped_ms) ? JNI_TRUE : JNI_FALSE;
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

JNIEXPORT jboolean JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeHasAudio(JNIEnv*, jclass,
                                                                               jlong handle_id) {
    jboolean has_audio = JNI_FALSE;
    guarded("nativeBakeHasAudio", [handle_id, &has_audio]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            return;
        }
        std::lock_guard<std::mutex> lock(handle->op_mutex);
        if (handle->wallpaper && handle->include_audio && handle->wallpaper->hasAudioStreams()) {
            has_audio = JNI_TRUE;
        }
    });
    return has_audio;
}

JNIEXPORT jint JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeAhbSlotCount(JNIEnv*, jclass,
                                                                               jlong handle_id) {
    jint slots = 0;
    guarded("nativeBakeAhbSlotCount", [handle_id, &slots]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            return;
        }
        std::lock_guard<std::mutex> lock(handle->op_mutex);
        if (handle->wallpaper && handle->wallpaper->ahbExportAvailable()) {
            slots = static_cast<jint>(handle->wallpaper->ahbSlotCount());
        }
    });
    return slots;
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeCancel(JNIEnv*, jclass,
                                                                         jlong handle_id) {
    guarded("nativeBakeCancel", [handle_id]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (handle) {
            handle->cancelActiveWait();
        }
    });
}

JNIEXPORT jint JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeWarmup(
    JNIEnv*, jclass, jlong handle_id, jint warmup_frames, jdouble start_time_sec, jdouble step_sec,
    jboolean include_audio, jint fps) {
    jint out_code = kBakeErrInternalOrJni;
    guarded("nativeBakeWarmup", [&]() {
        if (warmup_frames <= 0) {
            out_code = 0;
            return;
        }
        if (!std::isfinite(start_time_sec) || start_time_sec < 0.0 || !std::isfinite(step_sec) ||
            step_sec <= 0.0 || step_sec > 1.0) {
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
        if (handle->cancel_flag && handle->cancel_flag->load(std::memory_order_acquire)) {
            out_code = kBakeErrCancelled;
            return;
        }
        auto completion = std::make_shared<BakeCompletion>();
        {
            std::lock_guard<std::mutex> wlock(handle->wait_state->mutex);
            if (handle->cancel_flag && handle->cancel_flag->load(std::memory_order_acquire)) {
                out_code = kBakeErrCancelled;
                return;
            }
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

        const uint32_t clamped_fps = static_cast<uint32_t>(std::clamp<int>(fps, 5, 120));
        handle->wallpaper->warmupOffline(static_cast<uint32_t>(warmup_frames), start_time_sec,
                                         step_sec, include_audio != JNI_FALSE, clamped_fps,
                                         handle->cancel_flag, nullptr, [completion](int status) {
                                             std::lock_guard<std::mutex> lock(completion->mutex);
                                             completion->status = status;
                                             completion->done = true;
                                             completion->cv.notify_all();
                                         });

        const auto timeout = std::chrono::seconds(std::clamp<int>(
            warmup_frames / std::max<int>(1, static_cast<int>(clamped_fps)) * 6 + 60, 60, 600));
        {
            std::unique_lock<std::mutex> lock(completion->mutex);
            const bool completed = completion->cv.wait_for(lock, timeout, [&]() {
                return completion->done || completion->cancelled ||
                       handle->closed.load(std::memory_order_acquire) ||
                       handle->init_failed->load(std::memory_order_acquire);
            });
            if (!completed) {
                handle->timed_out.store(true, std::memory_order_release);
                out_code = kBakeErrTimeout;
                return;
            }
            if (completion->cancelled ||
                (handle->cancel_flag && handle->cancel_flag->load(std::memory_order_acquire))) {
                out_code = kBakeErrCancelled;
                return;
            }
            if (handle->closed.load(std::memory_order_acquire) ||
                handle->init_failed->load(std::memory_order_acquire)) {
                out_code = kBakeErrInvalidOrClosed;
                return;
            }
        }
        if (completion->status == 2) {
            out_code = kBakeErrCancelled;
            return;
        }
        out_code = completion->status == 0 ? 0 : -completion->status;
    });
    return out_code;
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

        if (handle->cancel_flag && handle->cancel_flag->load(std::memory_order_acquire)) {
            out_code = kBakeErrCancelled;
            return;
        }
        auto completion = std::make_shared<BakeCompletion>();
        {
            std::lock_guard<std::mutex> wlock(handle->wait_state->mutex);
            if (handle->cancel_flag && handle->cancel_flag->load(std::memory_order_acquire)) {
                out_code = kBakeErrCancelled;
                return;
            }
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

        std::shared_ptr<sr::vulkan::DirectRgbaTarget> direct_target;
        if (dst_rgba != nullptr) {
            direct_target = std::make_shared<sr::vulkan::DirectRgbaTarget>();
            direct_target->ptr = static_cast<uint8_t*>(dst_rgba);
            direct_target->capacity = expected_bytes;
        }
        struct DirectTargetDetachGuard {
            std::shared_ptr<sr::vulkan::DirectRgbaTarget> target;
            ~DirectTargetDetachGuard() {
                if (target) {
                    target->detach();
                }
            }
        } direct_detach_guard{direct_target};

        sr::OfflineFrameRequest req;
        req.time = time_sec;
        req.step = step_sec;
        req.audio_frames = audio_frames > 0 ? static_cast<uint32_t>(audio_frames) : 0u;
        req.capture_frame = (dst_rgba != nullptr);
        req.direct_rgba_target = direct_target;
        req.ahb_slot = -1;
        req.ahb_release_fd = -1;

        handle->wallpaper->renderOfflineFrameEx(
            std::move(req), [completion](sr::OfflineFrameResult res) {
                std::lock_guard<std::mutex> lock(completion->mutex);
                completion->frame = std::move(res);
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
            if (completion->cancelled ||
                (handle->cancel_flag && handle->cancel_flag->load(std::memory_order_acquire))) {
                out_code = kBakeErrCancelled;
                return;
            }
            if (handle->closed.load(std::memory_order_acquire) ||
                handle->init_failed->load(std::memory_order_acquire)) {
                out_code = kBakeErrInvalidOrClosed;
                return;
            }
        }
        if (completion->frame.status != 0) {
            out_code =
                completion->frame.status > 0 ? -completion->frame.status : kBakeErrInternalOrJni;
            return;
        }
        if (dst_rgba != nullptr) {
            if (!completion->frame.rgba_written || completion->frame.width != handle->width ||
                completion->frame.height != handle->height) {
                out_code = kBakeErrFrameMismatch;
                return;
            }
        }
        out_code = writeAudioPcm16(env, *handle, completion->frame.audio, out_audio_pcm16);
    });
    return out_code;
}

JNIEXPORT jint JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeRenderAhbFrame(
    JNIEnv* env, jclass, jlong handle_id, jdouble time_sec, jdouble step_sec, jint audio_frames,
    jint ahb_slot, jint release_fence_fd, jshortArray out_audio_pcm16, jintArray out_sync_fd_arr) {
    jint out_code = kBakeErrInternalOrJni;
    int rel_fd = static_cast<int>(release_fence_fd);
    if (env == nullptr) {
        closeFd(rel_fd);
        return kBakeErrInvalidOrClosed;
    }
    guarded("nativeBakeRenderAhbFrame", [&]() {
        if (!std::isfinite(time_sec) || time_sec < 0.0 || !std::isfinite(step_sec) ||
            step_sec <= 0.0 || step_sec > 1.0 || audio_frames < 0 || audio_frames > 48000 ||
            ahb_slot < 0) {
            closeFd(rel_fd);
            out_code = kBakeErrInvalidOrClosed;
            return;
        }
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            closeFd(rel_fd);
            out_code = kBakeErrInvalidOrClosed;
            return;
        }
        std::lock_guard<std::mutex> op_lock(handle->op_mutex);
        if (!handle->wallpaper || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            closeFd(rel_fd);
            out_code = kBakeErrInvalidOrClosed;
            return;
        }

        if (handle->cancel_flag && handle->cancel_flag->load(std::memory_order_acquire)) {
            closeFd(rel_fd);
            out_code = kBakeErrCancelled;
            return;
        }
        auto completion = std::make_shared<BakeCompletion>();
        {
            std::lock_guard<std::mutex> wlock(handle->wait_state->mutex);
            if (handle->cancel_flag && handle->cancel_flag->load(std::memory_order_acquire)) {
                closeFd(rel_fd);
                out_code = kBakeErrCancelled;
                return;
            }
            if (handle->closed.load(std::memory_order_acquire)) {
                closeFd(rel_fd);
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

        sr::OfflineFrameRequest req;
        req.time = time_sec;
        req.step = step_sec;
        req.audio_frames = audio_frames > 0 ? static_cast<uint32_t>(audio_frames) : 0u;
        req.capture_frame = true;
        req.ahb_slot = static_cast<int>(ahb_slot);
        req.ahb_release_fd = rel_fd;
        rel_fd = -1;

        handle->wallpaper->renderOfflineFrameEx(
            std::move(req), [completion](sr::OfflineFrameResult res) {
                std::lock_guard<std::mutex> lock(completion->mutex);
                if (completion->cancelled) {
                    int leaked_fd = res.ahb_sync_fd;
                    closeFd(leaked_fd);
                    res.ahb_sync_fd = -1;
                }
                completion->frame = std::move(res);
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
                completion->cancelled = true;
                handle->timed_out.store(true, std::memory_order_release);
                out_code = kBakeErrTimeout;
                return;
            }
            if (completion->cancelled ||
                (handle->cancel_flag && handle->cancel_flag->load(std::memory_order_acquire))) {
                completion->cancelled = true;
                closeFd(completion->frame.ahb_sync_fd);
                out_code = kBakeErrCancelled;
                return;
            }
            if (handle->closed.load(std::memory_order_acquire) ||
                handle->init_failed->load(std::memory_order_acquire)) {
                completion->cancelled = true;
                closeFd(completion->frame.ahb_sync_fd);
                out_code = kBakeErrInvalidOrClosed;
                return;
            }
        }
        if (completion->frame.status != 0) {
            closeFd(completion->frame.ahb_sync_fd);
            out_code =
                completion->frame.status > 0 ? -completion->frame.status : kBakeErrInternalOrJni;
            return;
        }
        const jint audio_rc =
            writeAudioPcm16(env, *handle, completion->frame.audio, out_audio_pcm16);
        if (audio_rc < 0) {
            closeFd(completion->frame.ahb_sync_fd);
            out_code = audio_rc;
            return;
        }
        if (out_sync_fd_arr != nullptr && env->GetArrayLength(out_sync_fd_arr) > 0) {
            const jint sync_fd_val = static_cast<jint>(completion->frame.ahb_sync_fd);
            env->SetIntArrayRegion(out_sync_fd_arr, 0, 1, &sync_fd_val);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                closeFd(completion->frame.ahb_sync_fd);
                out_code = kBakeErrInternalOrJni;
                return;
            }
            completion->frame.ahb_sync_fd = -1;
        } else {
            closeFd(completion->frame.ahb_sync_fd);
        }
        out_code = audio_rc;
    });
    closeFd(rel_fd);
    return out_code;
}

JNIEXPORT jboolean JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeAttachAhbEncoder(
    JNIEnv* env, jclass, jlong handle_id, jobject surface, jint encode_width, jint encode_height,
    jboolean rotate90) {
    jboolean attached = JNI_FALSE;
    if (env == nullptr || surface == nullptr) {
        return JNI_FALSE;
    }
    guarded("nativeBakeAttachAhbEncoder", [&]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle || handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            return;
        }
        std::vector<AHardwareBuffer*> ahbs;
        struct AhbRefGuard {
            std::vector<AHardwareBuffer*>& refs;
            ~AhbRefGuard() {
                for (AHardwareBuffer* buf : refs) {
                    if (buf != nullptr) {
                        AHardwareBuffer_release(buf);
                    }
                }
            }
        } ahb_guard{ahbs};
        uint32_t src_w = 0;
        uint32_t src_h = 0;
        {
            std::lock_guard<std::mutex> op_lock(handle->op_mutex);
            if (!handle->wallpaper || handle->closed.load(std::memory_order_acquire) ||
                handle->init_failed->load(std::memory_order_acquire) ||
                !handle->wallpaper->ahbExportAvailable()) {
                return;
            }
            const uint32_t count = handle->wallpaper->ahbSlotCount();
            ahbs.reserve(count);
            for (uint32_t i = 0; i < count; ++i) {
                auto* ahb = static_cast<AHardwareBuffer*>(handle->wallpaper->ahbHandle(i));
                if (ahb == nullptr) {
                    return;
                }
                AHardwareBuffer_acquire(ahb);
                ahbs.push_back(ahb);
            }
            src_w = handle->width;
            src_h = handle->height;
        }
        ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            if (window != nullptr) {
                ANativeWindow_release(window);
            }
            return;
        }
        if (window == nullptr) {
            return;
        }
        auto blitter = std::make_unique<AhbEglBlitter>();
        const bool ok = blitter->attach(
            window, ahbs, src_w, src_h, static_cast<uint32_t>(std::max<int>(2, encode_width)),
            static_cast<uint32_t>(std::max<int>(2, encode_height)), rotate90 != JNI_FALSE);
        ANativeWindow_release(window);
        if (!ok) {
            return;
        }
        std::lock_guard<std::mutex> block(handle->blitter_mutex);
        if (handle->closed.load(std::memory_order_acquire) ||
            handle->init_failed->load(std::memory_order_acquire)) {
            blitter->detach();
            return;
        }
        handle->ahb_blitter = std::move(blitter);
        attached = JNI_TRUE;
    });
    return attached;
}

JNIEXPORT jint JNICALL Java_cn_mirage_scene_SceneNative_nativeBakePresentAhbFrame(
    JNIEnv* env, jclass, jlong handle_id, jint ahb_slot, jint vk_sync_fd, jlong pts_ns,
    jobject preview_rgba_direct, jintArray out_preview_dims) {
    jint out_fd = kAhbPresentErr;
    int sync_fd = static_cast<int>(vk_sync_fd);
    guarded("nativeBakePresentAhbFrame", [&]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle || handle->closed.load(std::memory_order_acquire) || ahb_slot < 0) {
            closeFd(sync_fd);
            return;
        }
        uint8_t* prev_dst = nullptr;
        size_t prev_cap = 0;
        if (env != nullptr && preview_rgba_direct != nullptr &&
            !isDirectBufferReadOnly(env, preview_rgba_direct)) {
            void* ptr = env->GetDirectBufferAddress(preview_rgba_direct);
            const jlong cap = env->GetDirectBufferCapacity(preview_rgba_direct);
            if (ptr != nullptr && cap > 0) {
                prev_dst = static_cast<uint8_t*>(ptr);
                prev_cap = static_cast<size_t>(cap);
            }
        }
        uint32_t prev_w = 0;
        uint32_t prev_h = 0;
        {
            std::lock_guard<std::mutex> block(handle->blitter_mutex);
            if (!handle->ahb_blitter) {
                closeFd(sync_fd);
                return;
            }
            const int fd_in = sync_fd;
            sync_fd = -1;
            out_fd = static_cast<jint>(handle->ahb_blitter->presentSlot(
                static_cast<uint32_t>(ahb_slot), fd_in, static_cast<int64_t>(pts_ns), prev_dst,
                prev_cap, &prev_w, &prev_h));
        }
        if (env != nullptr && out_preview_dims != nullptr && prev_w > 0 && prev_h > 0 &&
            env->GetArrayLength(out_preview_dims) >= 2) {
            const jint dims[2] = {static_cast<jint>(prev_w), static_cast<jint>(prev_h)};
            env->SetIntArrayRegion(out_preview_dims, 0, 2, dims);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
    });
    closeFd(sync_fd);
    return out_fd;
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeDetachAhbEncoder(
    JNIEnv*, jclass, jlong handle_id) {
    guarded("nativeBakeDetachAhbEncoder", [handle_id]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle) {
            return;
        }
        std::lock_guard<std::mutex> block(handle->blitter_mutex);
        handle->ahb_blitter.reset();
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeFlush(JNIEnv*, jclass,
                                                                        jlong handle_id) {
    guarded("nativeBakeFlush", [handle_id]() {
        auto handle = BakeHandleRegistry::instance().lookup(handle_id);
        if (!handle || handle->closed.load(std::memory_order_acquire)) {
            return;
        }
        std::lock_guard<std::mutex> op_lock(handle->op_mutex);
        if (!handle->wallpaper || handle->closed.load(std::memory_order_acquire)) {
            return;
        }
        auto done_state = std::make_shared<BakeCompletion>();
        handle->wallpaper->flushOffline([done_state]() {
            std::lock_guard<std::mutex> lock(done_state->mutex);
            done_state->done = true;
            done_state->cv.notify_all();
        });
        std::unique_lock<std::mutex> lock(done_state->mutex);
        (void)done_state->cv.wait_for(lock, std::chrono::seconds(15),
                                      [&]() { return done_state->done; });
    });
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeCloseFd(JNIEnv*, jclass,
                                                                          jint fd) {
    int native_fd = static_cast<int>(fd);
    closeFd(native_fd);
}

JNIEXPORT void JNICALL Java_cn_mirage_scene_SceneNative_nativeBakeClose(JNIEnv*, jclass,
                                                                        jlong handle_id) {
    guarded("nativeBakeClose", [handle_id]() {
        auto handle = BakeHandleRegistry::instance().detach(handle_id);
        if (!handle) {
            return;
        }
        handle->closed.store(true, std::memory_order_release);
        handle->cancelActiveWait();
        if (handle->timed_out.load(std::memory_order_acquire)) {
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
