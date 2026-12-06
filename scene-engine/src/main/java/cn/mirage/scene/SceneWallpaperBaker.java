package cn.mirage.scene;

import android.content.Context;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Deterministic offline Vulkan baker for Wallpaper Engine {@code scene} wallpapers.
 */
final class SceneWallpaperBaker {
    interface ProgressCallback {
        void onProgress(String state, int progress, int total, String message);
    }

    private SceneWallpaperBaker() {
    }

    static boolean bake(
            Context context,
            WallpaperBakeConfig config,
            File videoOut,
            File previewOut,
            AtomicBoolean cancelled,
            ProgressCallback callback)
            throws IOException {
        if (!SceneNative.isAvailable()) {
            throw new IOException(SceneLocale.tr(
                    "当前设备不支持原生场景渲染引擎",
                    "This device does not support the native scene engine"));
        }
        final Context appCtx = context.getApplicationContext();
        final File assetsDir = SceneAssets.ensure(
                appCtx != null ? appCtx : context,
                (done, total) -> {
                    if (callback != null && !cancelled.get()) {
                        final int pct = total > 0
                                ? (int) Math.min(100L, (done * 100L) / total)
                                : 0;
                        callback.onProgress(
                                WallpaperBakeState.STATE_PREPARING,
                                pct,
                                100,
                                SceneLocale.tr("正在准备渲染引擎资源…", "Preparing render engine assets…"));
                    }
                });
        if (cancelled.get()) {
            return false;
        }

        final File cacheDir = new File(context.getCacheDir(), "scene-bake-cache");
        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }

        final Map<String, String> overrides = ScenePropertyStore.load(
                context, ScenePropertyStore.sceneKey(config.getSourceId(), config.getSourcePath()));
        final String[] propKeys = new String[overrides.size()];
        final String[] propVals = new String[overrides.size()];
        int idx = 0;
        for (Map.Entry<String, String> entry : overrides.entrySet()) {
            propKeys[idx] = entry.getKey() != null ? entry.getKey() : "";
            propVals[idx] = entry.getValue() != null ? entry.getValue() : "";
            idx++;
        }

        final int width = config.getWidth();
        final int height = config.getHeight();
        final int fps = config.getFps();
        final boolean includeAudio = config.isIncludeAudio();

        final long handle = SceneNative.nativeBakeOpen(
                config.getSourcePath(),
                assetsDir.getAbsolutePath(),
                cacheDir.getAbsolutePath(),
                width,
                height,
                fps,
                !includeAudio,
                config.getVolume(),
                config.getFillMode(),
                propKeys,
                propVals,
                config.getPositionX(),
                config.getPositionY());
        if (handle == 0L) {
            throw new IOException(SceneLocale.tr(
                    "无法初始化离线场景烘焙会话",
                    "Failed to initialize offline scene bake session"));
        }

        Mp4BakeEncoder encoder = null;
        try {
            if (callback != null) {
                callback.onProgress(
                        WallpaperBakeState.STATE_PREPARING,
                        0,
                        0,
                        SceneLocale.tr("正在加载场景并编译着色器…", "Loading scene and compiling shaders…"));
            }
            final long readyDeadlineMs = SystemClock.elapsedRealtime() + 90_000L;
            while (!SceneNative.nativeBakeWaitReady(handle, 200)) {
                if (cancelled.get()) {
                    return false;
                }
                if (SceneNative.nativeBakeHasFailed(handle)) {
                    throw new IOException(SceneLocale.tr(
                            "离线场景渲染初始化失败",
                            "Offline scene renderer failed to initialize"));
                }
                if (SystemClock.elapsedRealtime() >= readyDeadlineMs) {
                    throw new IOException(SceneLocale.tr(
                            "场景加载超时，请重试",
                            "Scene loading timed out; please retry"));
                }
            }
            if (cancelled.get()) {
                return false;
            }

            encoder = new Mp4BakeEncoder(
                    videoOut, width, height, fps, config.getBitrateBps(), includeAudio);
            encoder.start();

            final long rgbaBytesLong = (long) width * (long) height * 4L;
            if (rgbaBytesLong <= 0L || rgbaBytesLong > Integer.MAX_VALUE) {
                throw new IOException(SceneLocale.tr(
                        "烘焙帧缓冲尺寸超出限制", "Bake frame buffer size exceeds limit"));
            }
            final ByteBuffer rgbaBuf = ByteBuffer.allocateDirect((int) rgbaBytesLong);
            final int maxAudioFrames = (48_000 / fps) + 8;
            final short[] audioPcm = includeAudio ? new short[maxAudioFrames * 2] : null;
            final double stepSec = 1.0 / (double) fps;
            final int warmupFrames = config.getWarmupSeconds() * fps;
            final int bakeFrames = config.getDurationSeconds() * fps;
            final int totalFrames = Math.max(1, warmupFrames + bakeFrames);
            final int previewFrame = Math.min(Math.max(0, bakeFrames / 2), Math.max(0, fps));
            final int reportInterval = Math.max(1, fps / 4);

            for (int w = 0; w < warmupFrames; w++) {
                if (cancelled.get()) {
                    return false;
                }
                final long prevSample = Math.round(w * 48_000.0 / (double) fps);
                final long nextSample = Math.round((w + 1) * 48_000.0 / (double) fps);
                final int warmupAudioFrames = includeAudio
                        ? Math.max(0, (int) (nextSample - prevSample))
                        : 0;
                final int rc = SceneNative.nativeBakeRenderFrame(
                        handle, w * stepSec, stepSec, warmupAudioFrames, null, null);
                if (rc < 0) {
                    throw new IOException(SceneLocale.trf(
                            "场景预热渲染失败 (code=%d)", "Scene warmup render failed (code=%d)", rc));
                }
                if (callback != null && (w == 0 || (w + 1) % reportInterval == 0 || w + 1 == warmupFrames)) {
                    callback.onProgress(
                            WallpaperBakeState.STATE_WARMUP,
                            w + 1,
                            totalFrames,
                            SceneLocale.trf("正在预热场景 (%d/%d)", "Warming up scene (%d/%d)", w + 1, warmupFrames));
                }
            }

            for (int f = 0; f < bakeFrames; f++) {
                if (cancelled.get()) {
                    return false;
                }
                final long prevSample = Math.round((warmupFrames + f) * 48_000.0 / (double) fps);
                final long nextSample = Math.round((warmupFrames + f + 1) * 48_000.0 / (double) fps);
                final int audioFrames = includeAudio
                        ? Math.max(0, (int) (nextSample - prevSample))
                        : 0;
                final double timeSec = (warmupFrames + f) * stepSec;
                final int rc = SceneNative.nativeBakeRenderFrame(
                        handle, timeSec, stepSec, audioFrames, rgbaBuf, audioPcm);
                if (rc < 0) {
                    throw new IOException(SceneLocale.trf(
                            "场景离线渲染失败 (code=%d)", "Offline scene render failed (code=%d)", rc));
                }
                if (f == previewFrame && previewOut != null) {
                    Mp4BakeEncoder.saveRgbaTopDownJpeg(rgbaBuf, width, height, previewOut);
                }
                final long ptsUs = (f * 1_000_000L) / fps;
                encoder.drawRgbaFrame(rgbaBuf, ptsUs);
                if (includeAudio && audioFrames > 0) {
                    final int expectedShorts = audioFrames * 2;
                    final int validShorts = Math.min(Math.max(0, rc), expectedShorts);
                    if (validShorts < expectedShorts) {
                        Arrays.fill(audioPcm, validShorts, expectedShorts, (short) 0);
                    }
                    encoder.feedAudioPcm16(audioPcm, expectedShorts);
                }
                if (callback != null && (f == 0 || (f + 1) % reportInterval == 0 || f + 1 == bakeFrames)) {
                    callback.onProgress(
                            WallpaperBakeState.STATE_BAKING,
                            warmupFrames + f + 1,
                            totalFrames,
                            includeAudio
                                    ? SceneLocale.trf(
                                    "正在烘焙画面与音频 (%d/%d)", "Baking video and audio (%d/%d)", f + 1, bakeFrames)
                                    : SceneLocale.trf("正在烘焙画面 (%d/%d)", "Baking video (%d/%d)", f + 1, bakeFrames));
                }
            }

            if (callback != null) {
                callback.onProgress(
                        WallpaperBakeState.STATE_FINALIZING,
                        totalFrames,
                        totalFrames,
                        SceneLocale.tr("正在封装 MP4 视频文件…", "Muxing MP4 video…"));
            }
            encoder.finish();
            return !cancelled.get();
        } finally {
            if (encoder != null) {
                encoder.release();
            }
            SceneNative.nativeBakeClose(handle);
        }
    }
}
