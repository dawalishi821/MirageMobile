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

/**
 * Hardware H.264 + optional 48kHz stereo AAC-LC MP4 encoder backed by {@link MediaCodec} and
 * {@link MediaMuxer}. Supports both direct RGBA frame uploads (top-down from Vulkan offscreen
 * readback) and {@link SurfaceTexture} external OES rendering (for {@code WebView} capture).
 */
final class Mp4BakeEncoder {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int SAMPLE_RATE = 48_000;
    private static final int AUDIO_CHANNELS = 2;
    private static final int AUDIO_BITRATE = 192_000;
    private static final long DRAIN_TIMEOUT_US = 10_000L;
    private static final int MAX_PREVIEW_EDGE = 1080;
    private static final int MAX_OFFLINE_OPERATING_RATE = 240;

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
        final int encodeWidth;
        final int encodeHeight;
        final boolean rotate90;

        EncodeGeometry(String codecName, int encodeWidth, int encodeHeight, boolean rotate90) {
            this.codecName = codecName;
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
    private boolean audioEnabled;
    private final File outFile;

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
    private long audioSamplesFed = 0L;
    private boolean released = false;

    private final List<PendingSample> pendingSamples = new ArrayList<>();
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

    Mp4BakeEncoder(File outFile, int width, int height, int fps, int bitrateBps, boolean audioEnabled) {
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
        this.audioEnabled = audioEnabled;
        this.audioMuxEnabled = audioEnabled;
        Matrix.setIdentityM(identityMatrix, 0);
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
        drainEncoders(false);
    }

    boolean isAudioEnabled() {
        return audioEnabled && audioMuxEnabled;
    }

    long getAudioSamplesFed() {
        return audioSamplesFed;
    }

    void disableAudioTrack() {
        if (!audioEnabled || muxerStarted || audioSamplesFed > 0L || audioFormatReady) {
            return;
        }
        audioEnabled = false;
        audioMuxEnabled = false;
        audioEos = true;
        if (audioCodec != null) {
            try {
                audioCodec.stop();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            try {
                audioCodec.release();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            audioCodec = null;
        }
        if (!muxerStarted && canStartMuxer()) {
            startMuxerWithPending();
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
            final EncodeGeometry geometry = selectVideoEncoderGeometry(width, height, fps);
            this.encodeWidth = geometry.encodeWidth;
            this.encodeHeight = geometry.encodeHeight;
            this.rotate90 = geometry.rotate90;

            videoCodec = geometry.codecName != null
                    ? MediaCodec.createByCodecName(geometry.codecName)
                    : MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            int targetBitrate = bitrateBps;
            int offlineOperatingRate = 0;
            try {
                final MediaCodecInfo.CodecCapabilities caps =
                        videoCodec.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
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
            } catch (RuntimeException ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }

            configureVideoCodec(videoCodec, encodeWidth, encodeHeight, targetBitrate, fps, offlineOperatingRate);
            inputSurface = videoCodec.createInputSurface();
            videoCodec.start();

            if (audioEnabled) {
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

            final File parent = outFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotate90) {
                muxer.setOrientationHint(90);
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

    private static void configureVideoCodec(
            MediaCodec codec, int encW, int encH, int targetBitrate, int fps, int operatingRate) {
        if (operatingRate > fps) {
            try {
                final MediaFormat fastFormat = createBaseVideoFormat(encW, encH, targetBitrate, fps);
                fastFormat.setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate);
                fastFormat.setInteger(MediaFormat.KEY_PRIORITY, 0);
                codec.configure(fastFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                return;
            } catch (RuntimeException ignored) {
                // Fall back to base format if vendor encoder rejects operating-rate/priority hints.
                try {
                    codec.reset();
                } catch (RuntimeException ignoredReset) {
                    // Best-effort reset before standard configure.
                }
            }
        }
        final MediaFormat baseFormat = createBaseVideoFormat(encW, encH, targetBitrate, fps);
        codec.configure(baseFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }

    private static MediaFormat createBaseVideoFormat(int encW, int encH, int targetBitrate, int fps) {
        final MediaFormat vFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH);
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
        // 3. Fall back to aspect-preserving clamped direct or rotated geometry.
        final int[] clampedDirect = alignAndClampSize(reqW, reqH, wAlign, hAlign, minW, maxW, minH, maxH);
        if (clampedDirect != null && checker.isSizeSupported(clampedDirect[0], clampedDirect[1])) {
            return new EncodeGeometry(codecName, clampedDirect[0], clampedDirect[1], false);
        }
        if (reqH > reqW) {
            final int[] clampedRot = alignAndClampSize(reqH, reqW, wAlign, hAlign, minW, maxW, minH, maxH);
            if (clampedRot != null && checker.isSizeSupported(clampedRot[0], clampedRot[1])) {
                return new EncodeGeometry(codecName, clampedRot[0], clampedRot[1], true);
            }
        }
        return null;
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

    private static EncodeGeometry selectVideoEncoderGeometry(int reqW, int reqH, int fps) {
        try {
            final MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            final MediaCodecInfo[] infos = list.getCodecInfos();
            final EncodeGeometry rateMatched = findBestGeometry(infos, reqW, reqH, fps, true);
            if (rateMatched != null) {
                return rateMatched;
            }
            final EncodeGeometry sizeMatched = findBestGeometry(infos, reqW, reqH, fps, false);
            if (sizeMatched != null) {
                return sizeMatched;
            }
        } catch (RuntimeException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
        return new EncodeGeometry(null, reqW, reqH, false);
    }

    private static EncodeGeometry findBestGeometry(
            MediaCodecInfo[] infos, int reqW, int reqH, int fps, boolean checkFrameRate) {
        if (infos == null) {
            return null;
        }
        final EncodeGeometry[] bestByTier = new EncodeGeometry[4];
        for (MediaCodecInfo info : infos) {
            if (info == null || !info.isEncoder()) {
                continue;
            }
            boolean supportsAvc = false;
            for (String type : info.getSupportedTypes()) {
                if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) {
                    supportsAvc = true;
                    break;
                }
            }
            if (!supportsAvc) {
                continue;
            }
            final MediaCodecInfo.CodecCapabilities caps;
            try {
                caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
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
            final EncodeGeometry candidate = negotiateGeometryForCodec(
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
            if (candidate == null) {
                continue;
            }
            final int tier = classifyGeometryTier(
                    isSoftwareCodec(info.getName()), candidate, reqW, reqH);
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

    private static boolean isSoftwareCodec(String name) {
        if (name == null) {
            return false;
        }
        final String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("omx.google.")
                || lower.startsWith("c2.android.")
                || lower.contains(".sw.");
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
        drainEncoders(false);
    }

    void captureExternalPreview(SurfaceTexture surfaceTexture, File previewJpgOut) {
        if (surfaceTexture == null || previewJpgOut == null) {
            return;
        }
        surfaceTexture.getTransformMatrix(stMatrix);
        captureOesPreview(previewJpgOut);
    }

    void feedAudioPcm16(short[] pcmShorts, int shortCount) throws IOException {
        if (!audioEnabled || audioCodec == null || pcmShorts == null || shortCount <= 0) {
            return;
        }
        final int alignedCount = shortCount - (shortCount % AUDIO_CHANNELS);
        if (alignedCount <= 0) {
            return;
        }
        int offset = 0;
        long stallDeadlineNs = System.nanoTime() + 10_000_000_000L;
        while (offset < alignedCount) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException(SceneLocale.tr("音频编码已中断", "Audio encoding was interrupted"));
            }
            drainEncoders(false);
            final int inputIdx = audioCodec.dequeueInputBuffer(DRAIN_TIMEOUT_US);
            if (inputIdx < 0) {
                if (System.nanoTime() >= stallDeadlineNs) {
                    throw new IOException(SceneLocale.tr("音频编码器输入超时", "Audio encoder input timed out"));
                }
                continue;
            }
            final ByteBuffer buf = audioCodec.getInputBuffer(inputIdx);
            if (buf == null) {
                try {
                    audioCodec.queueInputBuffer(inputIdx, 0, 0, 0L, 0);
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
            audioCodec.queueInputBuffer(inputIdx, 0, chunkShorts * 2, ptsUs, 0);
            audioSamplesFed += chunkShorts / AUDIO_CHANNELS;
            offset += chunkShorts;
            stallDeadlineNs = System.nanoTime() + 10_000_000_000L;
        }
        drainEncoders(false);
    }

    void finish() throws IOException {
        if (videoCodec != null && !videoEos) {
            videoCodec.signalEndOfInputStream();
        }
        if (audioEnabled && audioCodec != null) {
            queueAudioEndOfStream();
        } else {
            audioEos = true;
        }

        final long deadlineNs = System.nanoTime() + 10_000_000_000L;
        while ((!videoEos || (audioMuxEnabled && !audioEos)) && System.nanoTime() < deadlineNs) {
            drainEncoders(true, DRAIN_TIMEOUT_US);
            if (audioEos && audioMuxEnabled && audioSamplesFed == 0L && !audioFormatReady) {
                audioMuxEnabled = false;
                if (!muxerStarted && canStartMuxer()) {
                    startMuxerWithPending();
                }
            }
        }
        if (!muxerStarted && videoFormatReady && audioMuxEnabled && audioSamplesFed == 0L && !audioFormatReady) {
            audioMuxEnabled = false;
            audioEos = true;
            startMuxerWithPending();
        }
        if (muxer == null || !muxerStarted) {
            throw new IOException(SceneLocale.tr("MP4 封装器未就绪或编码超时", "MP4 muxer is not ready or encoding timed out"));
        }
        if (!videoEos || (audioMuxEnabled && !audioEos)) {
            throw new IOException(
                    SceneLocale.tr("编码结束刷新超时，输出视频不完整", "Timed out flushing encoder; output video may be incomplete"));
        }
        muxer.stop();
        muxerStarted = false;
    }

    void release() {
        if (released) {
            return;
        }
        released = true;
        pendingSamples.clear();
        releaseGlResources();
        if (muxer != null) {
            if (muxerStarted) {
                try {
                    muxer.stop();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            try {
                muxer.release();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            muxer = null;
        }
        if (videoCodec != null) {
            try {
                videoCodec.stop();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            try {
                videoCodec.release();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            videoCodec = null;
        }
        if (audioCodec != null) {
            try {
                audioCodec.stop();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            try {
                audioCodec.release();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            audioCodec = null;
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

        saveRgbaTopDownOrFlippedJpeg(pixels, previewWidth, previewHeight, previewJpgOut, true);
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

    private void queueAudioEndOfStream() throws IOException {
        final long deadlineNs = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < deadlineNs) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException(SceneLocale.tr("音频编码收尾已中断", "Audio encoder finish was interrupted"));
            }
            final int inputIdx = audioCodec.dequeueInputBuffer(DRAIN_TIMEOUT_US);
            if (inputIdx >= 0) {
                final long ptsUs = (audioSamplesFed * 1_000_000L) / SAMPLE_RATE;
                audioCodec.queueInputBuffer(inputIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                return;
            }
            drainEncoders(false, DRAIN_TIMEOUT_US);
        }
        throw new IOException(SceneLocale.tr("音频编码器 EOS 提交超时", "Timed out submitting audio encoder EOS"));
    }

    private void drainEncoders(boolean endOfStream) throws IOException {
        drainEncoders(endOfStream, 0L);
    }

    private void drainEncoders(boolean endOfStream, long dequeueTimeoutUs) throws IOException {
        if (!videoEos) {
            drainCodec(videoCodec, true, dequeueTimeoutUs);
        }
        if (audioMuxEnabled && audioCodec != null && !audioEos) {
            drainCodec(audioCodec, false, dequeueTimeoutUs);
        }
        if (endOfStream && !muxerStarted && canStartMuxer()) {
            startMuxerWithPending();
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
                if (!muxerStarted && canStartMuxer()) {
                    startMuxerWithPending();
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
                        if (muxerStarted) {
                            enforceMonotonicPts(isVideo, bufferInfo);
                            outBuf.position(bufferInfo.offset);
                            outBuf.limit(bufferInfo.offset + bufferInfo.size);
                            muxer.writeSampleData(
                                    isVideo ? videoTrackIndex : audioTrackIndex, outBuf, bufferInfo);
                        } else {
                            if (pendingSamples.size() >= 180) {
                                throw new IOException(SceneLocale.tr(
                                        "等待音视频格式就绪超时，已中止烘焙",
                                        "Timed out waiting for A/V formats; bake aborted"));
                            }
                            pendingSamples.add(new PendingSample(isVideo, outBuf, bufferInfo));
                        }
                    }
                }
            } finally {
                codec.releaseOutputBuffer(status, false);
            }
            if (isEos) {
                if (isVideo) {
                    videoEos = true;
                } else {
                    audioEos = true;
                }
                return;
            }
        }
    }

    private boolean canStartMuxer() {
        return videoFormatReady && (!audioMuxEnabled || audioFormatReady);
    }

    private void enforceMonotonicPts(boolean isVideo, MediaCodec.BufferInfo info) {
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

    private void startMuxerWithPending() {
        if (muxerStarted) {
            return;
        }
        muxer.start();
        muxerStarted = true;
        for (PendingSample sample : pendingSamples) {
            final int track = sample.video ? videoTrackIndex : audioTrackIndex;
            if (track >= 0) {
                enforceMonotonicPts(sample.video, sample.info);
                muxer.writeSampleData(track, sample.data, sample.info);
            }
        }
        pendingSamples.clear();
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
                }
                rgbaPosLoc = -1;
                rgbaTexLoc = -1;
                rgbaSamplerLoc = -1;
                oesPosLoc = -1;
                oesTexLoc = -1;
                oesSamplerLoc = -1;
                oesStMatrixLoc = -1;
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
