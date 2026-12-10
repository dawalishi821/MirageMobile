package cn.mirage.scene;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Hardware H.264/HEVC + optional 48kHz stereo AAC-LC MP4 encoder backed by {@link MediaCodec} and
 * {@link MediaMuxer}. Supports both direct RGBA frame uploads (top-down from Vulkan offscreen
 * readback) and {@link SurfaceTexture} external OES rendering (for {@code WebView} capture).
 */
final class Mp4BakeEncoder {
    private static final String TAG = "MirageScene.Encoder";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int SAMPLE_RATE = 48_000;
    private static final int AUDIO_CHANNELS = 2;
    private static final int AUDIO_BITRATE = 192_000;
    private static final long DRAIN_TIMEOUT_US = 10_000L;
    private static final long AUDIO_INPUT_WAIT_US = 1_500L;
    private static final long FINISH_AUDIO_DRAIN_TIMEOUT_US = 2_000L;
    private static final long MUXER_THREAD_JOIN_TIMEOUT_MS = 2_000L;
    private static final long PREVIEW_JOIN_TIMEOUT_MS = 5_000L;
    private static final int MAX_PENDING_AV_SAMPLES = 300;
    private static final int MAX_PENDING_PASSTHROUGH_SAMPLES = 600;
    private static final int MAX_PREVIEW_EDGE = 1080;
    private static final int MAX_OFFLINE_OPERATING_RATE = 240;
    private static volatile MediaCodecInfo[] cachedCodecInfos;

    private static final String VS_RGBA = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vTex;
            void main() {
              gl_Position = vec4(aPos, 0.0, 1.0);
              vTex = aTex;
            }
            """;

    private static final String FS_RGBA = """
            precision mediump float;
            varying vec2 vTex;
            uniform sampler2D uTex;
            void main() {
              gl_FragColor = texture2D(uTex, vTex);
            }
            """;

    private static final String VS_OES = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uStMatrix;
            varying vec2 vTex;
            void main() {
              gl_Position = vec4(aPos, 0.0, 1.0);
              vTex = (uStMatrix * vec4(aTex, 0.0, 1.0)).xy;
            }
            """;

    private static final String FS_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES uTex;
            void main() {
              gl_FragColor = texture2D(uTex, vTex);
            }
            """;

    private static final String VS_OES_VIDEO = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform vec4 uScaleOffset;
            uniform float uRotate90;
            uniform mat4 uStMatrix;
            varying vec2 vTex;
            void main() {
              vec2 logical = aPos * uScaleOffset.xy + uScaleOffset.zw;
              vec2 outPos = uRotate90 > 0.5 ? vec2(-logical.y, logical.x) : logical;
              gl_Position = vec4(outPos, 0.0, 1.0);
              vTex = (uStMatrix * vec4(aTex, 0.0, 1.0)).xy;
            }
            """;

    private static final String FS_OES_VIDEO = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            varying vec2 vTex;
            uniform samplerExternalOES uTex;
            uniform int uToneMapMode;

            vec3 pqToLinear(vec3 v) {
              vec3 p = pow(max(v, vec3(0.0)), vec3(1.0 / 78.84375));
              vec3 num = max(p - vec3(0.8359375), vec3(0.0));
              vec3 den = max(vec3(18.8515625) - vec3(18.6875) * p, vec3(1e-6));
              return pow(num / den, vec3(1.0 / 0.1593017578125)) * (100.0 / 2.03);
            }

            vec3 hlgToLinear(vec3 v) {
              vec3 s = clamp(v, 0.0, 1.0);
              vec3 low = (s * s) * (1.0 / 3.0);
              vec3 high = (exp((s - vec3(0.55991073)) / 0.17883277) + vec3(0.28466892)) / 12.0;
              vec3 sceneLin = mix(low, high, step(vec3(0.5), s));
              float y = max(dot(sceneLin, vec3(0.2627, 0.6780, 0.0593)), 1e-6);
              return sceneLin * pow(y, 0.2) * 3.0;
            }

            vec3 bt2020ToBt709(vec3 c) {
              mat3 m = mat3(
                  1.6605, -0.1246, -0.0182,
                 -0.5876,  1.1329, -0.1006,
                 -0.0728, -0.0083,  1.1187);
              return max(m * c, vec3(0.0));
            }

            vec3 acesToneMap(vec3 x) {
              return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
            }

            vec3 linearToSrgb(vec3 lin) {
              vec3 x = clamp(lin, 0.0, 1.0);
              vec3 low = x * 12.92;
              vec3 high = 1.055 * pow(x, vec3(1.0 / 2.4)) - 0.055;
              return mix(low, high, step(vec3(0.0031308), x));
            }

            void main() {
              vec4 sampleColor = texture2D(uTex, vTex);
              if (uToneMapMode == 0) {
                gl_FragColor = vec4(sampleColor.rgb, 1.0);
                return;
              }
              vec3 lin2020 = (uToneMapMode == 2)
                  ? hlgToLinear(sampleColor.rgb)
                  : pqToLinear(sampleColor.rgb);
              vec3 lin709 = bt2020ToBt709(lin2020);
              vec3 mapped = acesToneMap(lin709);
              gl_FragColor = vec4(linearToSrgb(mapped), 1.0);
            }
            """;

    // Top-down RGBA memory layout (PresentPass row 0 = top -> GL tex v=0 = top edge y=+1).
    private static final float[] QUAD_TOP_DOWN = {
            -1.0f,  1.0f, 0.0f, 0.0f,
            -1.0f, -1.0f, 0.0f, 1.0f,
             1.0f,  1.0f, 1.0f, 0.0f,
             1.0f, -1.0f, 1.0f, 1.0f,
    };

    // Top-down RGBA rotated 90° CCW so playback with orientationHint(90) displays upright.
    private static final float[] QUAD_TOP_DOWN_ROT90 = {
            -1.0f,  1.0f, 1.0f, 0.0f,
            -1.0f, -1.0f, 0.0f, 0.0f,
             1.0f,  1.0f, 1.0f, 1.0f,
             1.0f, -1.0f, 0.0f, 1.0f,
    };

    // Standard bottom-up texture coordinates used with SurfaceTexture + uStMatrix.
    private static final float[] QUAD_STANDARD = {
            -1.0f,  1.0f, 0.0f, 1.0f,
            -1.0f, -1.0f, 0.0f, 0.0f,
             1.0f,  1.0f, 1.0f, 1.0f,
             1.0f, -1.0f, 1.0f, 0.0f,
    };

    // Standard SurfaceTexture rotated 90° CCW so playback with orientationHint(90) displays upright.
    private static final float[] QUAD_STANDARD_ROT90 = {
            -1.0f,  1.0f, 1.0f, 1.0f,
            -1.0f, -1.0f, 0.0f, 1.0f,
             1.0f,  1.0f, 1.0f, 0.0f,
             1.0f, -1.0f, 0.0f, 0.0f,
    };

    interface SizeSupportChecker {
        boolean isSizeSupported(int w, int h);
    }

    static final class EncodeGeometry {
        final String codecName;
        final String mime;
        final int encodeWidth;
        final int encodeHeight;
        final boolean rotate90;

        EncodeGeometry(String codecName, int encodeWidth, int encodeHeight, boolean rotate90) {
            this(codecName, MediaFormat.MIMETYPE_VIDEO_AVC, encodeWidth, encodeHeight, rotate90);
        }

        EncodeGeometry(
                String codecName, String mime, int encodeWidth, int encodeHeight, boolean rotate90) {
            this.codecName = codecName;
            this.mime = mime != null ? mime : MediaFormat.MIMETYPE_VIDEO_AVC;
            this.encodeWidth = encodeWidth;
            this.encodeHeight = encodeHeight;
            this.rotate90 = rotate90;
        }
    }

    private static final class PendingSample {
        final boolean video;
        final ByteBuffer data;
        final MediaCodec.BufferInfo info;

        PendingSample(boolean video, ByteBuffer src, MediaCodec.BufferInfo srcInfo) {
            this.video = video;
            this.data = ByteBuffer.allocate(srcInfo.size);
            final int oldPos = src.position();
            final int oldLimit = src.limit();
            src.position(srcInfo.offset);
            src.limit(srcInfo.offset + srcInfo.size);
            this.data.put(src);
            this.data.flip();
            src.position(oldPos);
            src.limit(oldLimit);
            this.info = new MediaCodec.BufferInfo();
            this.info.set(0, srcInfo.size, srcInfo.presentationTimeUs, srcInfo.flags);
        }
    }

    private final int width;
    private final int height;
    private final int fps;
    private final int bitrateBps;
    private final boolean preferHevc;
    private boolean audioEnabled;
    private MediaFormat passthroughAudioFormat;
    private boolean audioPassthrough = false;
    private final File outFile;

    private String activeVideoMime = MediaFormat.MIMETYPE_VIDEO_AVC;
    private int encodeWidth;
    private int encodeHeight;
    private boolean rotate90 = false;

    private MediaCodec videoCodec;
    private MediaCodec audioCodec;
    private MediaMuxer muxer;
    private Surface inputSurface;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface pbufferSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface currentEglSurface = EGL14.EGL_NO_SURFACE;

    private int rgbaProgram = 0;
    private int rgbaPosLoc = -1;
    private int rgbaTexLoc = -1;
    private int rgbaSamplerLoc = -1;
    private final int[] rgbaTexIds = new int[2];
    private int rgbaTexIndex = 0;
    private int oesProgram = 0;
    private int oesPosLoc = -1;
    private int oesTexLoc = -1;
    private int oesSamplerLoc = -1;
    private int oesTexId = 0;
    private int oesStMatrixLoc = -1;
    private int videoOesFastProgram = 0;
    private int videoOesFastPosLoc = -1;
    private int videoOesFastTexLoc = -1;
    private int videoOesFastSamplerLoc = -1;
    private int videoOesFastStMatrixLoc = -1;
    private int videoOesFastScaleOffsetLoc = -1;
    private int videoOesFastRotate90Loc = -1;
    private int videoOesProgram = 0;
    private int videoOesPosLoc = -1;
    private int videoOesTexLoc = -1;
    private int videoOesSamplerLoc = -1;
    private int videoOesStMatrixLoc = -1;
    private int videoOesScaleOffsetLoc = -1;
    private int videoOesRotate90Loc = -1;
    private int videoOesToneMapLoc = -1;
    private int previewFbo = 0;
    private int previewTexId = 0;
    private int previewWidth = 0;
    private int previewHeight = 0;
    private FloatBuffer topDownQuadBuf;
    private FloatBuffer topDownRot90QuadBuf;
    private FloatBuffer standardQuadBuf;
    private FloatBuffer standardRot90QuadBuf;
    private final float[] stMatrix = new float[16];
    private final float[] identityMatrix = new float[16];

    private final Object muxerLock = new Object();
    private final AtomicReference<Throwable> asyncError = new AtomicReference<>(null);
    private HandlerThread muxerThread;
    private Handler muxerHandler;
    private boolean videoAsyncMode = false;
    private volatile boolean releasing = false;
    private Thread previewThread;
    private volatile boolean previewDispatched = false;

    private int videoTrackIndex = -1;
    private int audioTrackIndex = -1;
    private boolean videoFormatReady = false;
    private boolean audioFormatReady = false;
    private boolean audioMuxEnabled = false;
    private boolean muxerStarted = false;
    private boolean videoEos = false;
    private boolean audioEos = false;
    private long lastVideoPtsUs = Long.MIN_VALUE;
    private long lastAudioPtsUs = Long.MIN_VALUE;
    private volatile long audioSamplesFed = 0L;
    private boolean released = false;

    private final List<PendingSample> pendingSamples = new ArrayList<>();
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private final MediaCodec.BufferInfo videoCallbackInfo = new MediaCodec.BufferInfo();
    private final MediaCodec.BufferInfo passthroughCopyInfo = new MediaCodec.BufferInfo();

    Mp4BakeEncoder(File outFile, int width, int height, int fps, int bitrateBps, boolean audioEnabled) {
        this(outFile, width, height, fps, bitrateBps, audioEnabled, null, false);
    }

    Mp4BakeEncoder(
            File outFile,
            int width,
            int height,
            int fps,
            int bitrateBps,
            boolean audioEnabled,
            boolean preferHevc) {
        this(outFile, width, height, fps, bitrateBps, audioEnabled, null, preferHevc);
    }

    Mp4BakeEncoder(
            File outFile,
            int width,
            int height,
            int fps,
            int bitrateBps,
            boolean audioEnabled,
            MediaFormat passthroughAudioFormat) {
        this(outFile, width, height, fps, bitrateBps, audioEnabled, passthroughAudioFormat, false);
    }

    Mp4BakeEncoder(
            File outFile,
            int width,
            int height,
            int fps,
            int bitrateBps,
            boolean audioEnabled,
            MediaFormat passthroughAudioFormat,
            boolean preferHevc) {
        this.outFile = outFile;
        final boolean landscape = width > height;
        this.width = WallpaperBakeConfig.makeEvenDimension(
                width,
                WallpaperBakeConfig.MIN_DIMENSION,
                landscape ? WallpaperBakeConfig.MAX_LONG_EDGE : WallpaperBakeConfig.MAX_SHORT_EDGE);
        this.height = WallpaperBakeConfig.makeEvenDimension(
                height,
                WallpaperBakeConfig.MIN_DIMENSION,
                landscape ? WallpaperBakeConfig.MAX_SHORT_EDGE : WallpaperBakeConfig.MAX_LONG_EDGE);
        this.encodeWidth = this.width;
        this.encodeHeight = this.height;
        this.fps = WallpaperBakeConfig.clampFps(fps);
        this.bitrateBps = WallpaperBakeConfig.clampBitrate(bitrateBps);
        this.preferHevc = preferHevc;
        this.audioEnabled = audioEnabled;
        this.audioMuxEnabled = audioEnabled;
        this.passthroughAudioFormat = audioEnabled ? passthroughAudioFormat : null;
        Matrix.setIdentityM(identityMatrix, 0);
    }

    String getActiveVideoMime() {
        return activeVideoMime;
    }

    int getWidth() {
        return width;
    }

    int getHeight() {
        return height;
    }

    int getEncodeWidth() {
        return encodeWidth;
    }

    int getEncodeHeight() {
        return encodeHeight;
    }

    boolean isRotate90() {
        return rotate90;
    }

    Surface getInputSurface() {
        return inputSurface;
    }

    void drainOnce() throws IOException {
        checkAsyncError();
        drainEncoders(false);
    }

    boolean isAudioEnabled() {
        synchronized (muxerLock) {
            return audioEnabled && audioMuxEnabled;
        }
    }

    boolean isAudioPassthrough() {
        synchronized (muxerLock) {
            return audioEnabled && audioMuxEnabled && audioPassthrough;
        }
    }

    boolean isMuxerStarted() {
        synchronized (muxerLock) {
            return muxerStarted;
        }
    }

    boolean isPreviewSavedOrPending() {
        return previewDispatched;
    }

    long getAudioSamplesFed() {
        return audioSamplesFed;
    }

    void disableAudioTrack() {
        final MediaCodec codecToRelease;
        synchronized (muxerLock) {
            if (!audioEnabled || muxerStarted || audioSamplesFed > 0L || audioFormatReady) {
                return;
            }
            audioEnabled = false;
            audioMuxEnabled = false;
            audioEos = true;
            codecToRelease = audioCodec;
            audioCodec = null;
            if (!muxerStarted && canStartMuxerLocked()) {
                startMuxerWithPendingLocked();
            }
            muxerLock.notifyAll();
        }
        if (codecToRelease != null) {
            stopAndReleaseQuietly(codecToRelease);
        }
    }

    void start() throws IOException {
        startInternal(true);
    }

    /**
     * Starts codecs and muxer without binding Java EGL to {@link #inputSurface}, allowing a native
     * EGL/GLES zero-copy blitter or a dedicated encoder thread to own EGL on {@link #inputSurface}.
     */
    void startWithoutEgl() throws IOException {
        startInternal(false);
    }

    /**
     * Initializes Java EGL/GLES resources on the calling thread (used by the pipelined CPU fallback
     * encoder thread after {@link #startWithoutEgl()}).
     */
    void initEglOnCurrentThread() throws IOException {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            return;
        }
        initEgl();
        initGlResources();
    }

    /** Releases Java EGL/GLES resources on the same thread that initialized them. */
    void releaseEglOnCurrentThread() {
        releaseGlResources();
    }

    private void startInternal(boolean initializeEgl) throws IOException {
        try {
            // Configure MediaCodec async callback on a dedicated muxer thread so video output
            // draining and MP4 disk writes never stall the EGL / render / VSync thread.
            muxerThread = new HandlerThread(
                    "MirageBakeMuxer", Process.THREAD_PRIORITY_MORE_FAVORABLE);
            muxerThread.setDaemon(true);
            muxerThread.start();
            muxerHandler = new Handler(muxerThread.getLooper());
            final MediaCodec.Callback videoCallback = createVideoCodecCallback();
            videoAsyncMode = true;

            EncodeGeometry geometry = selectVideoEncoderGeometry(width, height, fps, preferHevc);
            try {
                prepareVideoEncoder(geometry, videoCallback, muxerHandler);
            } catch (IOException | RuntimeException hevcErr) {
                if (!MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(geometry.mime)) {
                    throw hevcErr;
                }
                Log.w(TAG, "HEVC hardware encoder init failed ("
                        + hevcErr.getClass().getSimpleName() + ": " + hevcErr.getMessage()
                        + "); falling back to H.264");
                resetFailedVideoCodec();
                geometry = selectVideoEncoderGeometry(width, height, fps, false);
                prepareVideoEncoder(geometry, videoCallback, muxerHandler);
            }

            final File parent = outFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotate90) {
                muxer.setOrientationHint(90);
            }

            if (audioEnabled && passthroughAudioFormat != null) {
                try {
                    audioTrackIndex = muxer.addTrack(passthroughAudioFormat);
                    audioFormatReady = true;
                    audioPassthrough = true;
                } catch (RuntimeException ignored) {
                    // Fall back to standard AAC-LC transcoding if source format is not muxer-compatible.
                    audioTrackIndex = -1;
                    audioFormatReady = false;
                    audioPassthrough = false;
                    passthroughAudioFormat = null;
                }
            }
            if (audioEnabled && !audioPassthrough) {
                startAacAudioEncoder();
            }

            try {
                videoCodec.start();
            } catch (RuntimeException startErr) {
                if (!MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(activeVideoMime)) {
                    throw startErr;
                }
                Log.w(TAG, "HEVC hardware encoder start failed ("
                        + startErr.getClass().getSimpleName() + ": " + startErr.getMessage()
                        + "); falling back to H.264");
                resetFailedVideoCodec();
                final boolean prevRotate90 = rotate90;
                final EncodeGeometry avcGeom = selectVideoEncoderGeometry(width, height, fps, false);
                prepareVideoEncoder(avcGeom, videoCallback, muxerHandler);
                if (rotate90 != prevRotate90) {
                    muxer.setOrientationHint(rotate90 ? 90 : 0);
                }
                videoCodec.start();
            }

            if (initializeEgl) {
                initEgl();
                initGlResources();
            }
        } catch (IOException | RuntimeException e) {
            release();
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            final String msg = e.getMessage();
            throw new IOException(SceneLocale.trf(
                    "初始化 MP4 编码器失败：%s",
                    "Failed to initialize MP4 encoder: %s",
                    msg != null ? msg : e.getClass().getSimpleName()), e);
        }
    }

    private void prepareVideoEncoder(
            EncodeGeometry geometry, MediaCodec.Callback videoCallback, Handler callbackHandler)
            throws IOException {
        this.activeVideoMime = geometry.mime;
        this.encodeWidth = geometry.encodeWidth;
        this.encodeHeight = geometry.encodeHeight;
        this.rotate90 = geometry.rotate90;

        videoCodec = geometry.codecName != null
                ? MediaCodec.createByCodecName(geometry.codecName)
                : MediaCodec.createEncoderByType(activeVideoMime);
        final boolean isHevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(activeVideoMime);
        int targetBitrate = bitrateBps;
        int offlineOperatingRate = 0;
        int profileLevel = 0;
        try {
            final MediaCodecInfo.CodecCapabilities caps =
                    videoCodec.getCodecInfo().getCapabilitiesForType(activeVideoMime);
            final MediaCodecInfo.VideoCapabilities vc =
                    caps != null ? caps.getVideoCapabilities() : null;
            final Range<Integer> bitrateRange = vc != null ? vc.getBitrateRange() : null;
            if (bitrateRange != null) {
                targetBitrate = clampEncoderBitrate(
                        bitrateBps, bitrateRange.getLower(), bitrateRange.getUpper());
            }
            if (vc != null) {
                final Range<Double> rates = vc.getSupportedFrameRatesFor(encodeWidth, encodeHeight);
                offlineOperatingRate = resolveOfflineOperatingRate(fps, rates);
            }
            profileLevel = isHevc ? findHighestHevcMainLevel(caps) : findHighestAvcHighLevel(caps);
        } catch (RuntimeException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }

        configureVideoCodec(
                videoCodec,
                activeVideoMime,
                encodeWidth,
                encodeHeight,
                targetBitrate,
                fps,
                offlineOperatingRate,
                profileLevel,
                videoCallback,
                callbackHandler);
        inputSurface = videoCodec.createInputSurface();
    }

    private void resetFailedVideoCodec() {
        if (inputSurface != null) {
            try {
                inputSurface.release();
            } catch (RuntimeException ignored) {
                // Best-effort cleanup before H.264 fallback.
            }
            inputSurface = null;
        }
        if (videoCodec != null) {
            stopAndReleaseQuietly(videoCodec);
            videoCodec = null;
        }
    }

    static int resolveOfflineOperatingRate(int fps, Range<Double> supportedRates) {
        if (supportedRates == null || supportedRates.getUpper() == null) {
            return 0;
        }
        return resolveOfflineOperatingRate(fps, supportedRates.getUpper());
    }

    static int resolveOfflineOperatingRate(int fps, double maxSupportedRate) {
        if (fps <= 0 || !Double.isFinite(maxSupportedRate) || maxSupportedRate <= fps) {
            return 0;
        }
        final int candidate = (int) Math.floor(
                Math.min(maxSupportedRate, (double) MAX_OFFLINE_OPERATING_RATE));
        return candidate > fps ? candidate : 0;
    }

    private void startAacAudioEncoder() throws IOException {
        final MediaFormat aFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, AUDIO_CHANNELS);
        aFormat.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        aFormat.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE);
        aFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32 * 1024);

        audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        audioCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        audioCodec.start();
    }

    static int findHighestAvcHighLevel(MediaCodecInfo.CodecCapabilities caps) {
        if (caps == null || caps.profileLevels == null) {
            return 0;
        }
        int bestLevel = 0;
        for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
            if (pl != null
                    && pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                    && pl.level > bestLevel) {
                bestLevel = pl.level;
            }
        }
        return bestLevel;
    }

    static int findHighestHevcMainLevel(MediaCodecInfo.CodecCapabilities caps) {
        if (caps == null || caps.profileLevels == null) {
            return 0;
        }
        int bestLevel = 0;
        for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
            if (pl != null
                    && pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                    && pl.level > bestLevel) {
                bestLevel = pl.level;
            }
        }
        return bestLevel;
    }

    private static void applySdrColorTags(MediaFormat format) {
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
    }

    private static void applyVideoProfile(MediaFormat format, String videoMime, int profileLevel) {
        if (profileLevel <= 0) {
            return;
        }
        final boolean isHevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(videoMime);
        format.setInteger(
                MediaFormat.KEY_PROFILE,
                isHevc
                        ? MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                        : MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
        format.setInteger(MediaFormat.KEY_LEVEL, profileLevel);
        format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
    }

    private static void applyOfflineSpeedHints(MediaFormat format, int operatingRate) {
        if (operatingRate > 0) {
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate);
        }
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
    }

    private static boolean tryConfigureVideoFormat(
            MediaCodec codec,
            MediaFormat format,
            MediaCodec.Callback callback,
            Handler callbackHandler) {
        try {
            if (callback != null) {
                codec.setCallback(callback, callbackHandler);
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return true;
        } catch (RuntimeException ignored) {
            try {
                codec.reset();
            } catch (RuntimeException ignoredReset) {
                // Best-effort reset before trying a more conservative encoder configuration.
            }
            return false;
        }
    }

    private static void configureVideoCodec(
            MediaCodec codec,
            String videoMime,
            int encW,
            int encH,
            int targetBitrate,
            int fps,
            int operatingRate,
            int profileLevel,
            MediaCodec.Callback callback,
            Handler callbackHandler) {
        final String codecName = codec.getName();
        final String profileTag = MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(videoMime)
                ? "hevc-main" : "high";
        if (profileLevel > 0) {
            final MediaFormat fmt = createBaseVideoFormat(videoMime, encW, encH, targetBitrate, fps);
            applySdrColorTags(fmt);
            applyVideoProfile(fmt, videoMime, profileLevel);
            applyOfflineSpeedHints(fmt, operatingRate);
            if (tryConfigureVideoFormat(codec, fmt, callback, callbackHandler)) {
                Log.i(TAG, "Encoder configured (" + codecName + ", " + videoMime + ", "
                        + encW + "x" + encH + ", " + profileTag + "+sdr+opRate=" + operatingRate + ")");
                return;
            }
        }
        final MediaFormat sdrFastFmt = createBaseVideoFormat(videoMime, encW, encH, targetBitrate, fps);
        applySdrColorTags(sdrFastFmt);
        applyOfflineSpeedHints(sdrFastFmt, operatingRate);
        if (tryConfigureVideoFormat(codec, sdrFastFmt, callback, callbackHandler)) {
            Log.i(TAG, "Encoder configured (" + codecName + ", " + videoMime + ", "
                    + encW + "x" + encH + ", sdr+opRate=" + operatingRate + ")");
            return;
        }
        if (operatingRate > 0) {
            final MediaFormat fastOnlyFmt = createBaseVideoFormat(videoMime, encW, encH, targetBitrate, fps);
            applyOfflineSpeedHints(fastOnlyFmt, operatingRate);
            if (tryConfigureVideoFormat(codec, fastOnlyFmt, callback, callbackHandler)) {
                Log.i(TAG, "Encoder configured (" + codecName + ", " + videoMime + ", "
                        + encW + "x" + encH + ", opRate=" + operatingRate + ")");
                return;
            }
        }
        if (profileLevel > 0) {
            final MediaFormat fmt = createBaseVideoFormat(videoMime, encW, encH, targetBitrate, fps);
            applySdrColorTags(fmt);
            applyVideoProfile(fmt, videoMime, profileLevel);
            if (tryConfigureVideoFormat(codec, fmt, callback, callbackHandler)) {
                Log.i(TAG, "Encoder configured (" + codecName + ", " + videoMime + ", "
                        + encW + "x" + encH + ", " + profileTag + "+sdr)");
                return;
            }
        }
        final MediaFormat sdrFmt = createBaseVideoFormat(videoMime, encW, encH, targetBitrate, fps);
        applySdrColorTags(sdrFmt);
        if (tryConfigureVideoFormat(codec, sdrFmt, callback, callbackHandler)) {
            Log.i(TAG, "Encoder configured (" + codecName + ", " + videoMime + ", "
                    + encW + "x" + encH + ", sdr)");
            return;
        }
        final MediaFormat baseFormat = createBaseVideoFormat(videoMime, encW, encH, targetBitrate, fps);
        if (callback != null) {
            codec.setCallback(callback, callbackHandler);
        }
        codec.configure(baseFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Log.i(TAG, "Encoder configured (" + codecName + ", " + videoMime + ", "
                + encW + "x" + encH + ", base)");
    }

    private static MediaFormat createBaseVideoFormat(
            String videoMime, int encW, int encH, int targetBitrate, int fps) {
        final MediaFormat vFormat = MediaFormat.createVideoFormat(videoMime, encW, encH);
        vFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        vFormat.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate);
        vFormat.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        vFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        return vFormat;
    }

    static EncodeGeometry negotiateGeometryForCodec(
            String codecName,
            int reqW,
            int reqH,
            int wAlign,
            int hAlign,
            int minW,
            int maxW,
            int minH,
            int maxH,
            SizeSupportChecker checker) {
        // 1. Prefer unscaled direct geometry when within encoder bounds.
        if (reqW <= maxW && reqH <= maxH) {
            final int[] direct = alignAndClampSize(reqW, reqH, wAlign, hAlign, minW, maxW, minH, maxH);
            if (direct != null && checker.isSizeSupported(direct[0], direct[1])) {
                return new EncodeGeometry(codecName, direct[0], direct[1], false);
            }
        }
        // 2. For portrait frames exceeding maxHeight (e.g. 1080x2400 / 2160x3840 on 4K-landscape chips),
        //    prefer unscaled 90°-rotated landscape encoding + MP4 orientationHint(90) over downscaling.
        if (reqH > reqW && reqH <= maxW && reqW <= maxH) {
            final int[] rotated = alignAndClampSize(reqH, reqW, wAlign, hAlign, minW, maxW, minH, maxH);
            if (rotated != null && checker.isSizeSupported(rotated[0], rotated[1])) {
                return new EncodeGeometry(codecName, rotated[0], rotated[1], true);
            }
        }
        // 3. Fall back to aspect-preserving clamped direct or rotated geometry (including binary
        //    search shrinking when width/height fit individually but exceed macroblock/area caps,
        //    such as 1200x1920 on 1920x1088 VPUs). Prefer whichever orientation preserves more area.
        final int[] directDims = shrinkToSupportedSize(
                reqW, reqH, wAlign, hAlign, minW, maxW, minH, maxH, checker);
        final int[] rotDims = (reqH > reqW)
                ? shrinkToSupportedSize(reqH, reqW, wAlign, hAlign, minW, maxW, minH, maxH, checker)
                : null;
        if (directDims != null && rotDims != null) {
            final long directArea = (long) directDims[0] * directDims[1];
            final long rotArea = (long) rotDims[0] * rotDims[1];
            if (rotArea > directArea) {
                return new EncodeGeometry(codecName, rotDims[0], rotDims[1], true);
            }
            return new EncodeGeometry(codecName, directDims[0], directDims[1], false);
        }
        if (directDims != null) {
            return new EncodeGeometry(codecName, directDims[0], directDims[1], false);
        }
        if (rotDims != null) {
            return new EncodeGeometry(codecName, rotDims[0], rotDims[1], true);
        }
        return null;
    }

    private static int[] shrinkToSupportedSize(
            int reqW,
            int reqH,
            int wAlign,
            int hAlign,
            int minW,
            int maxW,
            int minH,
            int maxH,
            SizeSupportChecker checker) {
        final int[] clamped = alignAndClampSize(reqW, reqH, wAlign, hAlign, minW, maxW, minH, maxH);
        if (clamped == null) {
            return null;
        }
        if (checker.isSizeSupported(clamped[0], clamped[1])) {
            return clamped;
        }
        final int wa = Math.max(2, wAlign);
        final int ha = Math.max(2, hAlign);
        final int baseW = clamped[0];
        final int baseH = clamped[1];
        double lo = 0.0;
        double hi = 1.0;
        int[] best = null;
        for (int i = 0; i < 14; i++) {
            final double mid = (lo + hi) * 0.5;
            final int candW = alignDown((int) Math.floor(baseW * mid), wa);
            final int candH = alignDown((int) Math.floor(baseH * mid), ha);
            if (candW < minW || candH < minH) {
                lo = mid;
                continue;
            }
            if (checker.isSizeSupported(candW, candH)) {
                best = new int[]{candW, candH};
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return best;
    }

    private static int[] alignAndClampSize(
            int reqW, int reqH, int wAlign, int hAlign, int minW, int maxW, int minH, int maxH) {
        if (reqW <= 0 || reqH <= 0 || maxW <= 0 || maxH <= 0) {
            return null;
        }
        final int wa = Math.max(2, wAlign);
        final int ha = Math.max(2, hAlign);
        double scale = 1.0;
        if (reqW > maxW) {
            scale = Math.min(scale, (double) maxW / (double) reqW);
        }
        if (reqH > maxH) {
            scale = Math.min(scale, (double) maxH / (double) reqH);
        }
        int w = alignDown((int) Math.floor(reqW * scale), wa);
        int h = alignDown((int) Math.floor(reqH * scale), ha);
        if (w < minW) {
            w = alignUp(minW, wa);
        }
        if (h < minH) {
            h = alignUp(minH, ha);
        }
        if (w > maxW) {
            w = alignDown(maxW, wa);
        }
        if (h > maxH) {
            h = alignDown(maxH, ha);
        }
        if (w <= 0 || h <= 0 || w < minW || h < minH || w > maxW || h > maxH) {
            return null;
        }
        return new int[]{w, h};
    }

    private static int alignDown(int value, int align) {
        return (value / align) * align;
    }

    private static int alignUp(int value, int align) {
        return ((value + align - 1) / align) * align;
    }

    static int clampEncoderBitrate(int requestedBps, int minBps, int maxBps) {
        if (maxBps > 0 && minBps <= maxBps) {
            return Math.max(minBps, Math.min(maxBps, requestedBps));
        }
        return requestedBps;
    }

    static int classifyGeometryTier(
            boolean isSoftware, EncodeGeometry candidate, int reqW, int reqH) {
        if (!isSoftware && !candidate.rotate90
                && candidate.encodeWidth == reqW && candidate.encodeHeight == reqH) {
            return 0;
        }
        if (!isSoftware && candidate.rotate90
                && candidate.encodeWidth == reqH && candidate.encodeHeight == reqW) {
            return 1;
        }
        if (!isSoftware) {
            return 2;
        }
        return 3;
    }

    private static MediaCodecInfo[] getRegularCodecInfos() {
        MediaCodecInfo[] infos = cachedCodecInfos;
        if (infos == null) {
            infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            cachedCodecInfos = infos;
        }
        return infos;
    }

    static EncodeGeometry selectVideoEncoderGeometry(int reqW, int reqH, int fps) {
        return selectVideoEncoderGeometry(reqW, reqH, fps, false);
    }

    static EncodeGeometry selectVideoEncoderGeometry(
            int reqW, int reqH, int fps, boolean preferHevc) {
        try {
            final MediaCodecInfo[] infos = getRegularCodecInfos();
            if (preferHevc) {
                final EncodeGeometry hevcRate = findBestGeometry(
                        infos, MediaFormat.MIMETYPE_VIDEO_HEVC, reqW, reqH, fps, true, true);
                if (hevcRate != null) {
                    return hevcRate;
                }
                final EncodeGeometry hevcSize = findBestGeometry(
                        infos, MediaFormat.MIMETYPE_VIDEO_HEVC, reqW, reqH, fps, false, true);
                if (hevcSize != null) {
                    return hevcSize;
                }
            }
            final EncodeGeometry rateMatched = findBestGeometry(
                    infos, MediaFormat.MIMETYPE_VIDEO_AVC, reqW, reqH, fps, true, false);
            if (rateMatched != null) {
                return rateMatched;
            }
            final EncodeGeometry sizeMatched = findBestGeometry(
                    infos, MediaFormat.MIMETYPE_VIDEO_AVC, reqW, reqH, fps, false, false);
            if (sizeMatched != null) {
                return sizeMatched;
            }
        } catch (RuntimeException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
        return new EncodeGeometry(null, MediaFormat.MIMETYPE_VIDEO_AVC, reqW, reqH, false);
    }

    static int[] resolveActualOutputSize(int reqW, int reqH, int fps) {
        return resolveActualOutputSize(reqW, reqH, fps, false);
    }

    static int[] resolveActualOutputSize(int reqW, int reqH, int fps, boolean preferHevc) {
        if (reqW <= 0 || reqH <= 0) {
            return new int[]{reqW, reqH};
        }
        final EncodeGeometry geometry = selectVideoEncoderGeometry(reqW, reqH, fps, preferHevc);
        return resolveLogicalRenderSize(reqW, reqH, geometry);
    }

    /**
     * Resolves the logical upright render size that matches a negotiated encoder geometry without
     * oversampling when the hardware encoder clamps output dimensions (for example, 1080x2400 ->
     * 1920x864 rot90 on 1080p-capped VPUs yields 864x1920 logical Vulkan render dimensions).
     */
    static int[] resolveLogicalRenderSize(
            int requestedWidth, int requestedHeight, EncodeGeometry geometry) {
        if (geometry == null || geometry.encodeWidth <= 0 || geometry.encodeHeight <= 0) {
            return new int[]{requestedWidth, requestedHeight};
        }
        final int logicalW = geometry.rotate90 ? geometry.encodeHeight : geometry.encodeWidth;
        final int logicalH = geometry.rotate90 ? geometry.encodeWidth : geometry.encodeHeight;
        if (logicalW > 0 && logicalH > 0
                && (logicalW < requestedWidth || logicalH < requestedHeight)) {
            return new int[]{logicalW, logicalH};
        }
        return new int[]{requestedWidth, requestedHeight};
    }

    private static EncodeGeometry findBestGeometry(
            MediaCodecInfo[] infos,
            String targetMime,
            int reqW,
            int reqH,
            int fps,
            boolean checkFrameRate,
            boolean hardwareOnly) {
        if (infos == null || targetMime == null) {
            return null;
        }
        final EncodeGeometry[] bestByTier = new EncodeGeometry[4];
        for (MediaCodecInfo info : infos) {
            if (info == null || !info.isEncoder()) {
                continue;
            }
            final boolean isSw = isSoftwareCodec(info.getName());
            if (hardwareOnly && isSw) {
                continue;
            }
            boolean supportsMime = false;
            for (String type : info.getSupportedTypes()) {
                if (targetMime.equalsIgnoreCase(type)) {
                    supportsMime = true;
                    break;
                }
            }
            if (!supportsMime) {
                continue;
            }
            final MediaCodecInfo.CodecCapabilities caps;
            try {
                caps = info.getCapabilitiesForType(targetMime);
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            if (caps == null) {
                continue;
            }
            final MediaCodecInfo.VideoCapabilities vc = caps.getVideoCapabilities();
            if (vc == null) {
                continue;
            }
            final Range<Integer> widths = vc.getSupportedWidths();
            final Range<Integer> heights = vc.getSupportedHeights();
            final SizeSupportChecker checker = checkFrameRate
                    ? (w, h) -> vc.areSizeAndRateSupported(w, h, fps)
                    : vc::isSizeSupported;
            final EncodeGeometry negotiated = negotiateGeometryForCodec(
                    info.getName(),
                    reqW,
                    reqH,
                    vc.getWidthAlignment(),
                    vc.getHeightAlignment(),
                    widths.getLower(),
                    widths.getUpper(),
                    heights.getLower(),
                    heights.getUpper(),
                    checker);
            if (negotiated == null) {
                continue;
            }
            final EncodeGeometry candidate = new EncodeGeometry(
                    negotiated.codecName,
                    targetMime,
                    negotiated.encodeWidth,
                    negotiated.encodeHeight,
                    negotiated.rotate90);
            final int tier = classifyGeometryTier(isSw, candidate, reqW, reqH);
            if (tier == 0) {
                return candidate;
            }
            if (bestByTier[tier] == null) {
                bestByTier[tier] = candidate;
            }
        }
        for (int i = 1; i < bestByTier.length; i++) {
            if (bestByTier[i] != null) {
                return bestByTier[i];
            }
        }
        return null;
    }

    static boolean isSoftwareCodec(String name) {
        if (name == null) {
            return false;
        }
        final String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("omx.google.")
                || lower.startsWith("c2.android.")
                || lower.contains(".sw.");
    }

    static int resolveDecoderOperatingRate(int targetFps, Range<Double> supportedRates) {
        final double upper = (supportedRates != null && supportedRates.getUpper() != null)
                ? supportedRates.getUpper()
                : Double.NaN;
        return resolveDecoderOperatingRate(targetFps, upper);
    }

    static int resolveDecoderOperatingRate(int targetFps, double maxSupportedRate) {
        if (targetFps <= 0) {
            return 0;
        }
        if (!Double.isFinite(maxSupportedRate) || maxSupportedRate <= 0.0) {
            return Math.min(MAX_OFFLINE_OPERATING_RATE, Math.max(120, targetFps * 2));
        }
        final int capped = (int) Math.floor(Math.min(maxSupportedRate, (double) MAX_OFFLINE_OPERATING_RATE));
        return Math.max(Math.min(targetFps, MAX_OFFLINE_OPERATING_RATE), capped);
    }

    int prepareExternalOesTexture() throws IOException {
        if (!makeCurrent(eglSurface)) {
            throw new IOException(SceneLocale.tr(
                    "无法绑定 EGL 上下文 (prepareExternalOesTexture)",
                    "Failed to bind EGL context (prepareExternalOesTexture)"));
        }
        if (oesTexId != 0) {
            return oesTexId;
        }
        final int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        oesTexId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        return oesTexId;
    }

    void drawRgbaFrame(ByteBuffer rgbaDirect, long ptsUs) throws IOException {
        checkAsyncError();
        if (!makeCurrent(eglSurface)) {
            throw new IOException(SceneLocale.tr(
                    "无法绑定 EGL 上下文 (drawRgbaFrame)",
                    "Failed to bind EGL context (drawRgbaFrame)"));
        }
        GLES20.glViewport(0, 0, encodeWidth, encodeHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        ensureRgbaTextures();
        rgbaDirect.rewind();
        final int texId = rgbaTexIds[rgbaTexIndex];
        rgbaTexIndex ^= 1;
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                0,
                0,
                width,
                height,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                rgbaDirect);

        drawProgram(
                rgbaProgram,
                rgbaPosLoc,
                rgbaTexLoc,
                rgbaSamplerLoc,
                rotate90 ? topDownRot90QuadBuf : topDownQuadBuf,
                false,
                null);
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsUs * 1000L);
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            throw new IOException(SceneLocale.tr(
                    "视频帧提交失败 (eglSwapBuffers)",
                    "Failed to submit video frame (eglSwapBuffers)"));
        }
        drainEncoders(false);
    }

    boolean ensureExternalContext() {
        return makeCurrent(eglSurface);
    }

    void drawExternalFrame(SurfaceTexture surfaceTexture, long ptsUs, File previewJpgOut)
            throws IOException {
        drawExternalFrame(surfaceTexture, ptsUs, previewJpgOut, true);
    }

    void drawExternalFrame(
            SurfaceTexture surfaceTexture, long ptsUs, File previewJpgOut, boolean drainAfter)
            throws IOException {
        checkAsyncError();
        if (!makeCurrent(eglSurface)) {
            throw new IOException(SceneLocale.tr(
                    "无法绑定 EGL 上下文 (drawExternalFrame)",
                    "Failed to bind EGL context (drawExternalFrame)"));
        }
        surfaceTexture.getTransformMatrix(stMatrix);

        if (previewJpgOut != null) {
            captureOesPreview(previewJpgOut);
            if (!makeCurrent(eglSurface)) {
                throw new IOException(SceneLocale.tr(
                        "恢复 EGL 编码表面失败",
                        "Failed to restore EGL encoder surface"));
            }
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, encodeWidth, encodeHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        drawProgram(
                oesProgram,
                oesPosLoc,
                oesTexLoc,
                oesSamplerLoc,
                rotate90 ? standardRot90QuadBuf : standardQuadBuf,
                true,
                stMatrix);

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsUs * 1000L);
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            throw new IOException(SceneLocale.tr(
                    "网页帧提交失败 (eglSwapBuffers)",
                    "Failed to submit web frame (eglSwapBuffers)"));
        }
        if (drainAfter) {
            drainEncoders(false);
        }
    }

    void drawExternalVideoFrame(
            SurfaceTexture surfaceTexture,
            long ptsUs,
            float scaleX,
            float scaleY,
            float offsetX,
            float offsetY,
            int toneMapMode,
            File previewJpgOut) throws IOException {
        checkAsyncError();
        if (!makeCurrent(eglSurface)) {
            throw new IOException(SceneLocale.tr(
                    "无法绑定 EGL 上下文 (drawExternalVideoFrame)",
                    "Failed to bind EGL context (drawExternalVideoFrame)"));
        }
        ensureVideoOesProgram(toneMapMode);
        surfaceTexture.getTransformMatrix(stMatrix);

        if (previewJpgOut != null) {
            captureVideoOesPreview(scaleX, scaleY, offsetX, offsetY, toneMapMode, previewJpgOut);
            if (!makeCurrent(eglSurface)) {
                throw new IOException(SceneLocale.tr(
                        "恢复 EGL 编码表面失败",
                        "Failed to restore EGL encoder surface"));
            }
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, encodeWidth, encodeHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        drawVideoOesQuad(scaleX, scaleY, offsetX, offsetY, rotate90, toneMapMode);

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsUs * 1000L);
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            throw new IOException(SceneLocale.tr(
                    "视频帧提交失败 (eglSwapBuffers)",
                    "Failed to submit video frame (eglSwapBuffers)"));
        }
        drainEncoders(false);
    }

    void writePassthroughAudioSample(ByteBuffer src, MediaCodec.BufferInfo info) throws IOException {
        checkAsyncError();
        if (src == null || info == null || info.size <= 0) {
            return;
        }
        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            return;
        }
        synchronized (muxerLock) {
            if (releasing || !audioEnabled || !audioPassthrough || !audioMuxEnabled || audioEos) {
                return;
            }
            if (muxerStarted) {
                passthroughCopyInfo.set(info.offset, info.size, info.presentationTimeUs, info.flags);
                enforceMonotonicPtsLocked(false, passthroughCopyInfo);
                src.position(passthroughCopyInfo.offset);
                src.limit(passthroughCopyInfo.offset + passthroughCopyInfo.size);
                muxer.writeSampleData(audioTrackIndex, src, passthroughCopyInfo);
            } else {
                if (pendingSamples.size() >= MAX_PENDING_PASSTHROUGH_SAMPLES) {
                    throw new IOException(SceneLocale.tr(
                            "等待视频编码格式就绪超时，已中止烘焙",
                            "Timed out waiting for video encoder format; bake aborted"));
                }
                pendingSamples.add(new PendingSample(false, src, info));
            }
        }
    }

    void finishPassthroughAudio() {
        synchronized (muxerLock) {
            if (audioPassthrough) {
                audioEos = true;
                muxerLock.notifyAll();
            }
        }
    }

    void captureExternalPreview(SurfaceTexture surfaceTexture, File previewJpgOut) {
        if (surfaceTexture == null || previewJpgOut == null) {
            return;
        }
        surfaceTexture.getTransformMatrix(stMatrix);
        captureOesPreview(previewJpgOut);
    }

    void feedAudioPcm16(short[] pcmShorts, int shortCount) throws IOException {
        checkAsyncError();
        final MediaCodec codec = audioCodec;
        if (!isAudioEnabled() || codec == null || pcmShorts == null || shortCount <= 0) {
            return;
        }
        final int alignedCount = shortCount - (shortCount % AUDIO_CHANNELS);
        if (alignedCount <= 0) {
            return;
        }
        int offset = 0;
        long stallDeadlineNs = System.nanoTime() + 10_000_000_000L;
        while (offset < alignedCount) {
            checkAsyncError();
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException(SceneLocale.tr("音频编码已中断", "Audio encoding was interrupted"));
            }
            int inputIdx = codec.dequeueInputBuffer(0L);
            if (inputIdx < 0) {
                drainEncoders(false);
                inputIdx = codec.dequeueInputBuffer(AUDIO_INPUT_WAIT_US);
                if (inputIdx < 0) {
                    if (System.nanoTime() >= stallDeadlineNs) {
                        throw new IOException(SceneLocale.tr("音频编码器输入超时", "Audio encoder input timed out"));
                    }
                    continue;
                }
            }
            final ByteBuffer buf = codec.getInputBuffer(inputIdx);
            if (buf == null) {
                try {
                    codec.queueInputBuffer(inputIdx, 0, 0, 0L, 0);
                } catch (RuntimeException ignored) {
                    // Ignored: optional platform or media state transition failed.
                }
                throw new IOException(SceneLocale.tr("音频编码器输入缓冲区不可用", "Audio encoder input buffer is unavailable"));
            }
            buf.clear();
            final int maxShorts = (buf.capacity() / 2) & ~(AUDIO_CHANNELS - 1);
            if (maxShorts <= 0) {
                throw new IOException(SceneLocale.tr("音频编码器输入缓冲区过小", "Audio encoder input buffer is too small"));
            }
            final int chunkShorts = Math.min(alignedCount - offset, maxShorts);
            final long ptsUs = (audioSamplesFed * 1_000_000L) / SAMPLE_RATE;
            buf.order(ByteOrder.LITTLE_ENDIAN);
            buf.asShortBuffer().put(pcmShorts, offset, chunkShorts);
            buf.position(chunkShorts * 2);
            codec.queueInputBuffer(inputIdx, 0, chunkShorts * 2, ptsUs, 0);
            audioSamplesFed += chunkShorts / AUDIO_CHANNELS;
            offset += chunkShorts;
            stallDeadlineNs = System.nanoTime() + 10_000_000_000L;
        }
        drainEncoders(false);
    }

    void finish() throws IOException {
        checkAsyncError();
        if (videoCodec != null) {
            final boolean needSignalEos;
            synchronized (muxerLock) {
                needSignalEos = !videoEos;
            }
            if (needSignalEos) {
                videoCodec.signalEndOfInputStream();
            }
        }
        final boolean hasSyncAudio;
        synchronized (muxerLock) {
            hasSyncAudio = audioEnabled && audioCodec != null && !audioPassthrough;
            if (!hasSyncAudio) {
                audioEos = true;
                muxerLock.notifyAll();
            }
        }
        if (hasSyncAudio) {
            queueAudioEndOfStream();
        }

        final long deadlineNs = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadlineNs) {
            checkAsyncError();
            final boolean done;
            final boolean needAudioDrain;
            final MediaCodec aCodec;
            synchronized (muxerLock) {
                if (audioEos && audioMuxEnabled && audioSamplesFed == 0L && !audioFormatReady) {
                    audioMuxEnabled = false;
                    if (!muxerStarted && canStartMuxerLocked()) {
                        startMuxerWithPendingLocked();
                    }
                }
                done = videoEos && (!audioMuxEnabled || audioEos);
                aCodec = audioCodec;
                needAudioDrain = audioMuxEnabled && aCodec != null && !audioEos;
            }
            if (done) {
                break;
            }
            if (needAudioDrain) {
                drainCodec(aCodec, false, FINISH_AUDIO_DRAIN_TIMEOUT_US);
            } else if (!videoAsyncMode) {
                drainCodec(videoCodec, true, DRAIN_TIMEOUT_US);
            } else {
                synchronized (muxerLock) {
                    if (!videoEos && asyncError.get() == null) {
                        try {
                            muxerLock.wait(10L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IOException(SceneLocale.tr("编码收尾已中断", "Encoder finish was interrupted"));
                        }
                    }
                }
            }
        }
        checkAsyncError();

        synchronized (muxerLock) {
            if (!muxerStarted && videoFormatReady && audioMuxEnabled
                    && audioSamplesFed == 0L && !audioFormatReady) {
                audioMuxEnabled = false;
                audioEos = true;
                startMuxerWithPendingLocked();
            }
            if (muxer == null || !muxerStarted) {
                throw new IOException(SceneLocale.tr(
                        "MP4 封装器未就绪或编码超时", "MP4 muxer is not ready or encoding timed out"));
            }
            if (!videoEos || (audioMuxEnabled && !audioEos)) {
                throw new IOException(SceneLocale.tr(
                        "编码结束刷新超时，输出视频不完整",
                        "Timed out flushing encoder; output video may be incomplete"));
            }
            muxer.stop();
            muxerStarted = false;
        }
        joinPreviewThread();
    }

    void release() {
        synchronized (muxerLock) {
            if (released) {
                return;
            }
            released = true;
            releasing = true;
            muxerLock.notifyAll();
        }
        joinPreviewThread();
        releaseGlResources();
        if (videoCodec != null) {
            stopAndReleaseQuietly(videoCodec);
            videoCodec = null;
        }
        if (muxerThread != null) {
            muxerThread.quitSafely();
            try {
                muxerThread.join(MUXER_THREAD_JOIN_TIMEOUT_MS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            muxerThread = null;
            muxerHandler = null;
        }
        final MediaCodec audioToRelease;
        final MediaMuxer muxerToRelease;
        final boolean wasMuxerStarted;
        synchronized (muxerLock) {
            pendingSamples.clear();
            audioToRelease = audioCodec;
            audioCodec = null;
            muxerToRelease = muxer;
            muxer = null;
            wasMuxerStarted = muxerStarted;
            muxerStarted = false;
        }
        if (audioToRelease != null) {
            stopAndReleaseQuietly(audioToRelease);
        }
        if (muxerToRelease != null) {
            if (wasMuxerStarted) {
                try {
                    muxerToRelease.stop();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            try {
                muxerToRelease.release();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
    }

    private void captureOesPreview(File previewJpgOut) {
        if (pbufferSurface == null || pbufferSurface == EGL14.EGL_NO_SURFACE) {
            return;
        }
        if (!makeCurrent(pbufferSurface)) {
            return;
        }
        if (!ensurePreviewFbo()) {
            return;
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, previewFbo);
        GLES20.glViewport(0, 0, previewWidth, previewHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        // Flip vertically relative to standard OES draw so GL_RGBA readback yields top-down image.
        drawProgram(
                oesProgram,
                oesPosLoc,
                oesTexLoc,
                oesSamplerLoc,
                standardQuadBuf,
                true,
                stMatrix);

        final ByteBuffer pixels;
        try {
            pixels = ByteBuffer.allocateDirect(previewWidth * previewHeight * 4);
        } catch (OutOfMemoryError oom) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            return;
        }
        pixels.order(ByteOrder.LITTLE_ENDIAN);
        GLES20.glReadPixels(
                0, 0, previewWidth, previewHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

        spawnPreviewSave(pixels, previewWidth, previewHeight, previewJpgOut, true);
    }

    private void captureVideoOesPreview(
            float scaleX,
            float scaleY,
            float offsetX,
            float offsetY,
            int toneMapMode,
            File previewJpgOut) {
        if (pbufferSurface == null || pbufferSurface == EGL14.EGL_NO_SURFACE) {
            return;
        }
        if (!makeCurrent(pbufferSurface)) {
            return;
        }
        if (!ensurePreviewFbo()) {
            return;
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, previewFbo);
        GLES20.glViewport(0, 0, previewWidth, previewHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        drawVideoOesQuad(scaleX, scaleY, offsetX, offsetY, false, toneMapMode);

        final ByteBuffer pixels;
        try {
            pixels = ByteBuffer.allocateDirect(previewWidth * previewHeight * 4);
        } catch (OutOfMemoryError oom) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            return;
        }
        pixels.order(ByteOrder.LITTLE_ENDIAN);
        GLES20.glReadPixels(
                0, 0, previewWidth, previewHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

        spawnPreviewSave(pixels, previewWidth, previewHeight, previewJpgOut, true);
    }

    private void spawnPreviewSave(
            ByteBuffer rgba, int w, int h, File outFile, boolean flipVertical) {
        joinPreviewThread();
        previewDispatched = true;
        final Thread t = new Thread(
                () -> saveRgbaTopDownOrFlippedJpeg(rgba, w, h, outFile, flipVertical),
                "MirageBakePreview");
        t.setDaemon(true);
        previewThread = t;
        t.start();
    }

    private void joinPreviewThread() {
        final Thread t = previewThread;
        previewThread = null;
        if (t == null) {
            return;
        }
        try {
            t.join(PREVIEW_JOIN_TIMEOUT_MS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void ensureVideoOesProgram(int toneMapMode) throws IOException {
        if (toneMapMode == VideoBakeProbe.TONE_MAP_NONE) {
            if (videoOesFastProgram != 0) {
                return;
            }
            videoOesFastProgram = linkProgram(VS_OES_VIDEO, FS_OES);
            videoOesFastPosLoc = GLES20.glGetAttribLocation(videoOesFastProgram, "aPos");
            videoOesFastTexLoc = GLES20.glGetAttribLocation(videoOesFastProgram, "aTex");
            videoOesFastSamplerLoc = GLES20.glGetUniformLocation(videoOesFastProgram, "uTex");
            videoOesFastStMatrixLoc = GLES20.glGetUniformLocation(videoOesFastProgram, "uStMatrix");
            videoOesFastScaleOffsetLoc = GLES20.glGetUniformLocation(videoOesFastProgram, "uScaleOffset");
            videoOesFastRotate90Loc = GLES20.glGetUniformLocation(videoOesFastProgram, "uRotate90");
            return;
        }
        if (videoOesProgram != 0) {
            return;
        }
        videoOesProgram = linkProgram(VS_OES_VIDEO, FS_OES_VIDEO);
        videoOesPosLoc = GLES20.glGetAttribLocation(videoOesProgram, "aPos");
        videoOesTexLoc = GLES20.glGetAttribLocation(videoOesProgram, "aTex");
        videoOesSamplerLoc = GLES20.glGetUniformLocation(videoOesProgram, "uTex");
        videoOesStMatrixLoc = GLES20.glGetUniformLocation(videoOesProgram, "uStMatrix");
        videoOesScaleOffsetLoc = GLES20.glGetUniformLocation(videoOesProgram, "uScaleOffset");
        videoOesRotate90Loc = GLES20.glGetUniformLocation(videoOesProgram, "uRotate90");
        videoOesToneMapLoc = GLES20.glGetUniformLocation(videoOesProgram, "uToneMapMode");
    }

    private void drawVideoOesQuad(
            float scaleX,
            float scaleY,
            float offsetX,
            float offsetY,
            boolean applyRotate90,
            int toneMapMode) {
        final boolean useHdr = toneMapMode != VideoBakeProbe.TONE_MAP_NONE && videoOesProgram != 0;
        final int program = useHdr ? videoOesProgram : videoOesFastProgram;
        final int posLoc = useHdr ? videoOesPosLoc : videoOesFastPosLoc;
        final int texLoc = useHdr ? videoOesTexLoc : videoOesFastTexLoc;
        final int samplerLoc = useHdr ? videoOesSamplerLoc : videoOesFastSamplerLoc;
        final int stMatrixLoc = useHdr ? videoOesStMatrixLoc : videoOesFastStMatrixLoc;
        final int scaleOffsetLoc = useHdr ? videoOesScaleOffsetLoc : videoOesFastScaleOffsetLoc;
        final int rotate90Loc = useHdr ? videoOesRotate90Loc : videoOesFastRotate90Loc;
        GLES20.glUseProgram(program);
        if (samplerLoc >= 0) {
            GLES20.glUniform1i(samplerLoc, 0);
        }
        if (stMatrixLoc >= 0) {
            GLES20.glUniformMatrix4fv(stMatrixLoc, 1, false, stMatrix, 0);
        }
        if (scaleOffsetLoc >= 0) {
            GLES20.glUniform4f(scaleOffsetLoc, scaleX, scaleY, offsetX, offsetY);
        }
        if (rotate90Loc >= 0) {
            GLES20.glUniform1f(rotate90Loc, applyRotate90 ? 1.0f : 0.0f);
        }
        if (useHdr && videoOesToneMapLoc >= 0) {
            GLES20.glUniform1i(videoOesToneMapLoc, toneMapMode);
        }
        if (posLoc >= 0) {
            standardQuadBuf.position(0);
            GLES20.glEnableVertexAttribArray(posLoc);
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, standardQuadBuf);
        }
        if (texLoc >= 0) {
            standardQuadBuf.position(2);
            GLES20.glEnableVertexAttribArray(texLoc);
            GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, standardQuadBuf);
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        if (posLoc >= 0) {
            GLES20.glDisableVertexAttribArray(posLoc);
        }
        if (texLoc >= 0) {
            GLES20.glDisableVertexAttribArray(texLoc);
        }
    }

    static void saveRgbaTopDownJpeg(ByteBuffer rgbaTopDown, int width, int height, File outFile) {
        saveRgbaTopDownOrFlippedJpeg(rgbaTopDown, width, height, outFile, false);
    }

    private static void saveRgbaTopDownOrFlippedJpeg(
            ByteBuffer rgba, int width, int height, File outFile, boolean flipVertical) {
        if (rgba == null || outFile == null || width <= 0 || height <= 0) {
            return;
        }
        final int rowBytes = width * 4;
        final ByteBuffer dup = rgba.duplicate();
        dup.rewind();
        if (dup.remaining() < (long) rowBytes * (long) height) {
            return;
        }
        final int[] target = computePreviewSize(width, height);
        final int outW = target[0];
        final int outH = target[1];
        Bitmap bmp = null;
        boolean written = false;
        try {
            if (!flipVertical && outW == width && outH == height) {
                bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
                bmp.setHasAlpha(false);
                bmp.copyPixelsFromBuffer(dup);
            } else {
                final int[] argb = new int[outW * outH];
                final byte[] row = new byte[rowBytes];
                for (int dy = 0; dy < outH; dy++) {
                    final int logicalY = (int) (((long) dy * height) / outH);
                    final int srcY = flipVertical ? (height - 1 - logicalY) : logicalY;
                    dup.position(srcY * rowBytes);
                    dup.get(row);
                    final int rowOffset = dy * outW;
                    for (int dx = 0; dx < outW; dx++) {
                        final int srcX = (int) (((long) dx * width) / outW);
                        final int px = srcX * 4;
                        final int r = row[px] & 0xff;
                        final int g = row[px + 1] & 0xff;
                        final int b = row[px + 2] & 0xff;
                        argb[rowOffset + dx] = (0xff << 24) | (r << 16) | (g << 8) | b;
                    }
                }
                bmp = Bitmap.createBitmap(argb, outW, outH, Bitmap.Config.ARGB_8888);
            }
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                written = bmp.compress(Bitmap.CompressFormat.JPEG, 90, fos);
            }
        } catch (IOException | OutOfMemoryError | RuntimeException ignored) {
            written = false;
        } finally {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
            if (!written && outFile.exists()) {
                outFile.delete();
            }
        }
    }

    static int[] computePreviewSize(int srcW, int srcH) {
        final int longest = Math.max(srcW, srcH);
        if (longest <= MAX_PREVIEW_EDGE) {
            return new int[]{srcW, srcH};
        }
        final float scale = (float) MAX_PREVIEW_EDGE / (float) longest;
        final int w = Math.max(2, Math.round(srcW * scale) & ~1);
        final int h = Math.max(2, Math.round(srcH * scale) & ~1);
        return new int[]{w, h};
    }

    private boolean ensurePreviewFbo() {
        if (previewFbo != 0) {
            return true;
        }
        final int[] dims = computePreviewSize(width, height);
        previewWidth = dims[0];
        previewHeight = dims[1];
        final int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        previewTexId = tex[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previewTexId);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                previewWidth,
                previewHeight,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                null);
        final int[] fbo = new int[1];
        GLES20.glGenFramebuffers(1, fbo, 0);
        previewFbo = fbo[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, previewFbo);
        GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                previewTexId,
                0);
        final int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            final int[] delFbo = new int[]{previewFbo};
            GLES20.glDeleteFramebuffers(1, delFbo, 0);
            final int[] delTex = new int[]{previewTexId};
            GLES20.glDeleteTextures(1, delTex, 0);
            previewFbo = 0;
            previewTexId = 0;
            return false;
        }
        return true;
    }

    private MediaCodec.Callback createVideoCodecCallback() {
        return new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec codec, int index) {
                // Video encoder uses COLOR_FormatSurface; input buffers are delivered via EGL.
            }

            @Override
            public void onOutputBufferAvailable(
                    MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                if (releasing || asyncError.get() != null) {
                    try {
                        codec.releaseOutputBuffer(index, false);
                    } catch (RuntimeException ignored) {
                        // Codec may already be stopping/released during teardown.
                    }
                    return;
                }
                final boolean isEos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                final boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                try {
                    if (!isConfig && info.size > 0) {
                        final ByteBuffer outBuf = codec.getOutputBuffer(index);
                        if (outBuf != null) {
                            synchronized (muxerLock) {
                                if (!releasing && !videoEos && muxer != null && asyncError.get() == null) {
                                    videoCallbackInfo.set(
                                            info.offset, info.size, info.presentationTimeUs, info.flags);
                                    writeOrQueueSampleLocked(true, outBuf, videoCallbackInfo);
                                }
                            }
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    recordAsyncError(e);
                } finally {
                    try {
                        codec.releaseOutputBuffer(index, false);
                    } catch (RuntimeException ignored) {
                        // Codec may already be stopping/released during teardown.
                    }
                }
                if (isEos) {
                    synchronized (muxerLock) {
                        videoEos = true;
                        muxerLock.notifyAll();
                    }
                }
            }

            @Override
            public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                if (!releasing) {
                    recordAsyncError(e);
                }
            }

            @Override
            public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                synchronized (muxerLock) {
                    if (releasing || videoFormatReady || muxer == null || asyncError.get() != null) {
                        return;
                    }
                    try {
                        videoTrackIndex = muxer.addTrack(format);
                        videoFormatReady = true;
                        if (!muxerStarted && canStartMuxerLocked()) {
                            startMuxerWithPendingLocked();
                        }
                    } catch (RuntimeException e) {
                        recordAsyncError(e);
                    } finally {
                        muxerLock.notifyAll();
                    }
                }
            }
        };
    }

    private void recordAsyncError(Throwable error) {
        if (error == null) {
            return;
        }
        asyncError.compareAndSet(null, error);
        synchronized (muxerLock) {
            muxerLock.notifyAll();
        }
    }

    private void checkAsyncError() throws IOException {
        final Throwable err = asyncError.get();
        if (err == null) {
            return;
        }
        if (err instanceof IOException) {
            throw (IOException) err;
        }
        final String msg = err.getMessage();
        throw new IOException(SceneLocale.trf(
                "视频编码失败：%s",
                "Video encoding failed: %s",
                msg != null ? msg : err.getClass().getSimpleName()), err);
    }

    private static void stopAndReleaseQuietly(MediaCodec codec) {
        if (codec == null) {
            return;
        }
        try {
            codec.stop();
        } catch (RuntimeException ignored) {
            // Ignored: best-effort cleanup.
        }
        try {
            codec.release();
        } catch (RuntimeException ignored) {
            // Ignored: best-effort cleanup.
        }
    }

    private void queueAudioEndOfStream() throws IOException {
        final MediaCodec codec = audioCodec;
        if (codec == null) {
            return;
        }
        final long deadlineNs = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < deadlineNs) {
            checkAsyncError();
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException(SceneLocale.tr("音频编码收尾已中断", "Audio encoder finish was interrupted"));
            }
            final int inputIdx = codec.dequeueInputBuffer(AUDIO_INPUT_WAIT_US);
            if (inputIdx >= 0) {
                final long ptsUs = (audioSamplesFed * 1_000_000L) / SAMPLE_RATE;
                codec.queueInputBuffer(inputIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                return;
            }
            drainEncoders(false, AUDIO_INPUT_WAIT_US);
        }
        throw new IOException(SceneLocale.tr("音频编码器 EOS 提交超时", "Timed out submitting audio encoder EOS"));
    }

    private void drainEncoders(boolean endOfStream) throws IOException {
        drainEncoders(endOfStream, 0L);
    }

    private void drainEncoders(boolean endOfStream, long dequeueTimeoutUs) throws IOException {
        checkAsyncError();
        if (!videoAsyncMode && videoCodec != null) {
            final boolean needVideoDrain;
            synchronized (muxerLock) {
                needVideoDrain = !videoEos;
            }
            if (needVideoDrain) {
                drainCodec(videoCodec, true, dequeueTimeoutUs);
            }
        }
        final MediaCodec aCodec;
        final boolean needAudioDrain;
        synchronized (muxerLock) {
            aCodec = audioCodec;
            needAudioDrain = audioMuxEnabled && aCodec != null && !audioEos;
        }
        if (needAudioDrain) {
            drainCodec(aCodec, false, dequeueTimeoutUs);
        }
        if (endOfStream) {
            synchronized (muxerLock) {
                if (!muxerStarted && canStartMuxerLocked()) {
                    startMuxerWithPendingLocked();
                }
            }
        }
    }

    private void drainCodec(MediaCodec codec, boolean isVideo, long dequeueTimeoutUs) throws IOException {
        if (codec == null) {
            return;
        }
        while (true) {
            final int status = codec.dequeueOutputBuffer(bufferInfo, dequeueTimeoutUs);
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return;
            }
            if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                final MediaFormat fmt = codec.getOutputFormat();
                synchronized (muxerLock) {
                    if (releasing || muxer == null) {
                        return;
                    }
                    if (isVideo) {
                        if (!videoFormatReady) {
                            videoTrackIndex = muxer.addTrack(fmt);
                            videoFormatReady = true;
                        }
                    } else {
                        if (!audioFormatReady) {
                            audioTrackIndex = muxer.addTrack(fmt);
                            audioFormatReady = true;
                        }
                    }
                    if (!muxerStarted && canStartMuxerLocked()) {
                        startMuxerWithPendingLocked();
                    }
                    muxerLock.notifyAll();
                }
                continue;
            }
            if (status < 0) {
                continue;
            }
            final boolean isEos = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            try {
                final ByteBuffer outBuf = codec.getOutputBuffer(status);
                if (outBuf != null) {
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0;
                    }
                    if (bufferInfo.size > 0) {
                        synchronized (muxerLock) {
                            if (!releasing && muxer != null) {
                                writeOrQueueSampleLocked(isVideo, outBuf, bufferInfo);
                            }
                        }
                    }
                }
            } finally {
                codec.releaseOutputBuffer(status, false);
            }
            if (isEos) {
                synchronized (muxerLock) {
                    if (isVideo) {
                        videoEos = true;
                    } else {
                        audioEos = true;
                    }
                    muxerLock.notifyAll();
                }
                return;
            }
        }
    }

    private void writeOrQueueSampleLocked(
            boolean isVideo, ByteBuffer outBuf, MediaCodec.BufferInfo info) throws IOException {
        if (muxerStarted) {
            enforceMonotonicPtsLocked(isVideo, info);
            outBuf.position(info.offset);
            outBuf.limit(info.offset + info.size);
            muxer.writeSampleData(isVideo ? videoTrackIndex : audioTrackIndex, outBuf, info);
        } else {
            if (pendingSamples.size() >= MAX_PENDING_AV_SAMPLES) {
                throw new IOException(SceneLocale.tr(
                        "等待音视频格式就绪超时，已中止烘焙",
                        "Timed out waiting for A/V formats; bake aborted"));
            }
            pendingSamples.add(new PendingSample(isVideo, outBuf, info));
        }
    }

    private boolean canStartMuxerLocked() {
        return videoFormatReady && (!audioMuxEnabled || audioFormatReady);
    }

    private void enforceMonotonicPtsLocked(boolean isVideo, MediaCodec.BufferInfo info) {
        if (isVideo) {
            if (lastVideoPtsUs != Long.MIN_VALUE && info.presentationTimeUs <= lastVideoPtsUs) {
                info.presentationTimeUs = lastVideoPtsUs + 1L;
            }
            lastVideoPtsUs = info.presentationTimeUs;
        } else {
            if (lastAudioPtsUs != Long.MIN_VALUE && info.presentationTimeUs <= lastAudioPtsUs) {
                info.presentationTimeUs = lastAudioPtsUs + 1L;
            }
            lastAudioPtsUs = info.presentationTimeUs;
        }
    }

    private void startMuxerWithPendingLocked() {
        if (muxerStarted || muxer == null) {
            return;
        }
        muxer.start();
        muxerStarted = true;
        for (PendingSample sample : pendingSamples) {
            final int track = sample.video ? videoTrackIndex : audioTrackIndex;
            if (track >= 0) {
                enforceMonotonicPtsLocked(sample.video, sample.info);
                muxer.writeSampleData(track, sample.data, sample.info);
            }
        }
        pendingSamples.clear();
        muxerLock.notifyAll();
    }

    private void initEgl() throws IOException {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new IOException(SceneLocale.tr("获取 EGL 显示设备失败", "Failed to get EGL display"));
        }
        final int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            eglDisplay = EGL14.EGL_NO_DISPLAY;
            throw new IOException(SceneLocale.tr("初始化 EGL 失败", "Failed to initialize EGL"));
        }
        final int[][] candidateAttribs = {
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                },
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                },
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                        EGL14.EGL_NONE
                }
        };
        final EGLConfig[] configs = new EGLConfig[1];
        final int[] numConfigs = new int[1];
        boolean supportsPbuffer = false;
        boolean chosen = false;
        for (int i = 0; i < candidateAttribs.length; i++) {
            numConfigs[0] = 0;
            if (EGL14.eglChooseConfig(
                    eglDisplay, candidateAttribs[i], 0, configs, 0, 1, numConfigs, 0)
                    && numConfigs[0] > 0 && configs[0] != null) {
                chosen = true;
                supportsPbuffer = (i == 0);
                break;
            }
        }
        if (!chosen) {
            throw new IOException(SceneLocale.tr("选择 EGL 配置失败", "Failed to choose EGL config"));
        }
        final int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(
                eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new IOException(SceneLocale.tr("创建 EGL 上下文失败", "Failed to create EGL context"));
        }
        final int[] surfAttribs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, configs[0], inputSurface, surfAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new IOException(SceneLocale.tr("创建 EGL 编码表面失败", "Failed to create EGL window surface"));
        }
        if (supportsPbuffer) {
            final int[] pbufAttribs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
            pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], pbufAttribs, 0);
            if (pbufferSurface == null) {
                pbufferSurface = EGL14.EGL_NO_SURFACE;
            }
        } else {
            pbufferSurface = EGL14.EGL_NO_SURFACE;
        }
    }

    private boolean makeCurrent(EGLSurface surface) {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY
                || eglContext == EGL14.EGL_NO_CONTEXT
                || surface == null
                || surface == EGL14.EGL_NO_SURFACE) {
            return false;
        }
        if (currentEglSurface == surface
                && eglContext.equals(EGL14.eglGetCurrentContext())
                && surface.equals(EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW))) {
            return true;
        }
        if (EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) {
            currentEglSurface = surface;
            return true;
        }
        currentEglSurface = EGL14.EGL_NO_SURFACE;
        return false;
    }

    private void initGlResources() throws IOException {
        if (!makeCurrent(eglSurface)) {
            throw new IOException(SceneLocale.tr("绑定 EGL 上下文失败", "Failed to bind EGL context"));
        }
        rgbaProgram = linkProgram(VS_RGBA, FS_RGBA);
        rgbaPosLoc = GLES20.glGetAttribLocation(rgbaProgram, "aPos");
        rgbaTexLoc = GLES20.glGetAttribLocation(rgbaProgram, "aTex");
        rgbaSamplerLoc = GLES20.glGetUniformLocation(rgbaProgram, "uTex");
        oesProgram = linkProgram(VS_OES, FS_OES);
        oesPosLoc = GLES20.glGetAttribLocation(oesProgram, "aPos");
        oesTexLoc = GLES20.glGetAttribLocation(oesProgram, "aTex");
        oesSamplerLoc = GLES20.glGetUniformLocation(oesProgram, "uTex");
        oesStMatrixLoc = GLES20.glGetUniformLocation(oesProgram, "uStMatrix");

        topDownQuadBuf = allocFloatBuffer(QUAD_TOP_DOWN);
        topDownRot90QuadBuf = allocFloatBuffer(QUAD_TOP_DOWN_ROT90);
        standardQuadBuf = allocFloatBuffer(QUAD_STANDARD);
        standardRot90QuadBuf = allocFloatBuffer(QUAD_STANDARD_ROT90);
    }

    private void ensureRgbaTextures() {
        if (rgbaTexIds[0] != 0) {
            return;
        }
        GLES20.glGenTextures(rgbaTexIds.length, rgbaTexIds, 0);
        for (int texId : rgbaTexIds) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D,
                    0,
                    GLES20.GL_RGBA,
                    width,
                    height,
                    0,
                    GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE,
                    null);
        }
        rgbaTexIndex = 0;
    }

    private void releaseGlResources() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                final EGLSurface surf = (pbufferSurface != null && pbufferSurface != EGL14.EGL_NO_SURFACE)
                        ? pbufferSurface : eglSurface;
                if (surf != null && surf != EGL14.EGL_NO_SURFACE
                        && EGL14.eglMakeCurrent(eglDisplay, surf, surf, eglContext)) {
                    final int[] tmp = new int[1];
                    if (previewFbo != 0) {
                        tmp[0] = previewFbo;
                        GLES20.glDeleteFramebuffers(1, tmp, 0);
                        previewFbo = 0;
                    }
                    if (previewTexId != 0) {
                        tmp[0] = previewTexId;
                        GLES20.glDeleteTextures(1, tmp, 0);
                        previewTexId = 0;
                    }
                    if (rgbaTexIds[0] != 0 || rgbaTexIds[1] != 0) {
                        GLES20.glDeleteTextures(rgbaTexIds.length, rgbaTexIds, 0);
                        rgbaTexIds[0] = 0;
                        rgbaTexIds[1] = 0;
                        rgbaTexIndex = 0;
                    }
                    if (oesTexId != 0) {
                        tmp[0] = oesTexId;
                        GLES20.glDeleteTextures(1, tmp, 0);
                        oesTexId = 0;
                    }
                    if (rgbaProgram != 0) {
                        GLES20.glDeleteProgram(rgbaProgram);
                        rgbaProgram = 0;
                    }
                    if (oesProgram != 0) {
                        GLES20.glDeleteProgram(oesProgram);
                        oesProgram = 0;
                    }
                    if (videoOesFastProgram != 0) {
                        GLES20.glDeleteProgram(videoOesFastProgram);
                        videoOesFastProgram = 0;
                    }
                    if (videoOesProgram != 0) {
                        GLES20.glDeleteProgram(videoOesProgram);
                        videoOesProgram = 0;
                    }
                }
                rgbaPosLoc = -1;
                rgbaTexLoc = -1;
                rgbaSamplerLoc = -1;
                oesPosLoc = -1;
                oesTexLoc = -1;
                oesSamplerLoc = -1;
                oesStMatrixLoc = -1;
                videoOesFastPosLoc = -1;
                videoOesFastTexLoc = -1;
                videoOesFastSamplerLoc = -1;
                videoOesFastStMatrixLoc = -1;
                videoOesFastScaleOffsetLoc = -1;
                videoOesFastRotate90Loc = -1;
                videoOesPosLoc = -1;
                videoOesTexLoc = -1;
                videoOesSamplerLoc = -1;
                videoOesStMatrixLoc = -1;
                videoOesScaleOffsetLoc = -1;
                videoOesRotate90Loc = -1;
                videoOesToneMapLoc = -1;
            }
            EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            currentEglSurface = EGL14.EGL_NO_SURFACE;
            if (pbufferSurface != null && pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface);
                pbufferSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            // Never call eglTerminate(EGL_DEFAULT_DISPLAY): WebView / HWUI share it in this process.
            EGL14.eglReleaseThread();
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    private void drawProgram(
            int program,
            int posLoc,
            int texLoc,
            int samplerLoc,
            FloatBuffer quad,
            boolean withMatrix,
            float[] matrix) {
        GLES20.glUseProgram(program);
        if (samplerLoc >= 0) {
            GLES20.glUniform1i(samplerLoc, 0);
        }
        if (withMatrix && oesStMatrixLoc >= 0) {
            GLES20.glUniformMatrix4fv(oesStMatrixLoc, 1, false, matrix != null ? matrix : identityMatrix, 0);
        }
        if (posLoc >= 0) {
            quad.position(0);
            GLES20.glEnableVertexAttribArray(posLoc);
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, quad);
        }
        if (texLoc >= 0) {
            quad.position(2);
            GLES20.glEnableVertexAttribArray(texLoc);
            GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, quad);
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        if (posLoc >= 0) {
            GLES20.glDisableVertexAttribArray(posLoc);
        }
        if (texLoc >= 0) {
            GLES20.glDisableVertexAttribArray(texLoc);
        }
    }

    private static FloatBuffer allocFloatBuffer(float[] data) {
        final ByteBuffer bb = ByteBuffer.allocateDirect(data.length * 4);
        bb.order(ByteOrder.nativeOrder());
        final FloatBuffer fb = bb.asFloatBuffer();
        fb.put(data);
        fb.position(0);
        return fb;
    }

    private static int linkProgram(String vsSrc, String fsSrc) throws IOException {
        final int vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc);
        final int fs;
        try {
            fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc);
        } catch (IOException e) {
            GLES20.glDeleteShader(vs);
            throw e;
        }
        final int program = GLES20.glCreateProgram();
        if (program == 0) {
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            throw new IOException(SceneLocale.tr("创建 GL 着色器程序失败", "Failed to create GL shader program"));
        }
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        final int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            final String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new IOException(SceneLocale.trf("链接 GL 着色器程序失败：%s", "GL program link failed: %s", log));
        }
        return program;
    }

    private static int compileShader(int type, String src) throws IOException {
        final int shader = GLES20.glCreateShader(type);
        if (shader == 0) {
            throw new IOException(SceneLocale.tr("创建 GL 着色器失败", "Failed to create GL shader"));
        }
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        final int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            final String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IOException(SceneLocale.trf("编译 GL 着色器失败：%s", "GL shader compile failed: %s", log));
        }
        return shader;
    }
}
