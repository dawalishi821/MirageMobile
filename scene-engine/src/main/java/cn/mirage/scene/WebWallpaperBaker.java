package cn.mirage.scene;

import android.app.Presentation;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.Window;
import android.view.WindowManager;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Offline baker for Wallpaper Engine {@code web} wallpapers using an offscreen {@link VirtualDisplay},
 * {@link Presentation}, {@link WebWallpaperView}, and {@link SurfaceTexture}.
 *
 * <p>Uses deterministic virtual-clock stepped capture ({@code __mirageBakeEnterStepped} /
 * {@code __mirageBakeStep}) for smooth, drop-free CFR output regardless of WebGL/CSS render time,
 * automatically falling back to frame-synchronized real-time capture if an actively playing
 * HTML5 {@code <video>} element is present.
 */
final class WebWallpaperBaker {
    private static final String TAG = "MirageScene";
    private static final long SETTLE_DRAIN_MS = 350L;
    private static final long STEP_JS_TIMEOUT_MS = 4_000L;
    private static final long STEP_FRAME_NUDGE_MS = 60L;
    private static final long STEP_FRAME_TIMEOUT_MS = 1_200L;

    private WebWallpaperBaker() {
    }

    static int computeVirtualDpi(int width, int height, int displayDpi, int displayShortEdge) {
        if (width <= 0 || height <= 0) {
            return DisplayMetrics.DENSITY_MEDIUM;
        }
        final int shortEdge = Math.min(width, height);
        if (width >= height) {
            if (shortEdge <= 1080) {
                return DisplayMetrics.DENSITY_MEDIUM;
            }
            return Math.max(
                    DisplayMetrics.DENSITY_MEDIUM,
                    Math.min(480, Math.round(DisplayMetrics.DENSITY_MEDIUM * (shortEdge / 1080.0f))));
        }
        final int baseDpi = displayDpi > 0 ? displayDpi : 320;
        final int srcShort = displayShortEdge > 0 ? displayShortEdge : shortEdge;
        final float dpiScale = shortEdge / (float) Math.max(1, srcShort);
        return Math.max(120, Math.round(baseDpi * dpiScale));
    }

    static boolean bake(
            Context context,
            WallpaperBakeConfig config,
            File videoOut,
            File previewOut,
            AtomicBoolean cancelled,
            SceneWallpaperBaker.ProgressCallback callback)
            throws IOException {
        if (!SceneEngineSupport.isWebSupported(context)) {
            throw new IOException(SceneLocale.tr(
                    "当前设备不支持 WebView，无法烘焙网页壁纸",
                    "WebView is not supported on this device; cannot bake web wallpapers"));
        }
        final DisplayManager displayManager =
                (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager == null) {
            throw new IOException(SceneLocale.tr("DisplayManager 不可用", "DisplayManager is unavailable"));
        }
        WebWallpaperRuntime.ensureInitialized(context);

        if (callback != null) {
            callback.onProgress(
                    WallpaperBakeState.STATE_PREPARING,
                    0,
                    0,
                    SceneLocale.tr("正在初始化网页引擎…", "Initializing web engine…"));
        }
        final List<ScenePropertySpec> specs = ScenePropertySpec.parseProjectFile(
                WebWallpaperView.resolveProjectFile(config.getSourcePath()));
        final Map<String, String> overrides = ScenePropertyStore.load(
                context, ScenePropertyStore.sceneKey(config.getSourceId(), config.getSourcePath()));

        final int width = config.getWidth();
        final int height = config.getHeight();
        final int fps = config.getFps();
        final boolean includeAudio = config.isIncludeAudio();

        final DisplayMetrics dm = context.getResources().getDisplayMetrics();
        final int baseDpi = dm != null && dm.densityDpi > 0 ? dm.densityDpi : 320;
        final int srcShort = dm != null && dm.widthPixels > 0 && dm.heightPixels > 0
                ? Math.min(dm.widthPixels, dm.heightPixels)
                : Math.min(width, height);
        final int virtualDpi = computeVirtualDpi(width, height, baseDpi, srcShort);

        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final Object frameLock = new Object();
        final AtomicLong availableFrameSeq = new AtomicLong(0L);
        long consumedFrameSeq = 0L;

        final Object stepLock = new Object();
        final AtomicInteger completedStepToken = new AtomicInteger(0);

        final long targetTotalAudioFrames =
                (long) config.getDurationSeconds() * (long) WebAudioCaptureBuffer.TARGET_SAMPLE_RATE;
        final File audioParent = videoOut.getParentFile() != null
                ? videoOut.getParentFile()
                : new File(".");
        final WebAudioCaptureBuffer audioCapture = includeAudio
                ? new WebAudioCaptureBuffer(
                        new File(audioParent, ".bake-audio.pcm"),
                        targetTotalAudioFrames + 2L * WebAudioCaptureBuffer.TARGET_SAMPLE_RATE)
                : null;

        final Mp4BakeEncoder encoder = new Mp4BakeEncoder(
                videoOut, width, height, fps, config.getBitrateBps(), includeAudio);
        HandlerThread listenerThread = null;
        SurfaceTexture surfaceTexture = null;
        Surface captureSurface = null;

        final AtomicReference<VirtualDisplay> vdRef = new AtomicReference<>();
        final AtomicReference<Presentation> presRef = new AtomicReference<>();
        final AtomicReference<WebWallpaperView> webRef = new AtomicReference<>();
        final AtomicReference<String> errorRef = new AtomicReference<>();
        final CountDownLatch createdLatch = new CountDownLatch(1);
        final CountDownLatch loadedLatch = new CountDownLatch(1);

        try {
            encoder.start();
            final int oesTexId = encoder.prepareExternalOesTexture();

            listenerThread = new HandlerThread("MirageWebBakeSurface");
            listenerThread.start();
            final Handler listenerHandler = new Handler(listenerThread.getLooper());

            surfaceTexture = new SurfaceTexture(oesTexId);
            surfaceTexture.setDefaultBufferSize(width, height);
            surfaceTexture.setOnFrameAvailableListener(st -> {
                synchronized (frameLock) {
                    availableFrameSeq.incrementAndGet();
                    frameLock.notifyAll();
                }
            }, listenerHandler);
            captureSurface = new Surface(surfaceTexture);

            final Surface targetSurface = captureSurface;
            mainHandler.post(() -> {
                try {
                    if (cancelled.get()) {
                        return;
                    }
                    final VirtualDisplay vd = displayManager.createVirtualDisplay(
                            "MirageWebBake",
                            width,
                            height,
                            virtualDpi,
                            targetSurface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
                    if (vd == null || vd.getDisplay() == null) {
                        if (vd != null) {
                            try {
                                vd.setSurface(null);
                            } catch (RuntimeException ignored) {
                                // Ignored: optional platform or media state transition failed.
                            }
                            try {
                                vd.release();
                            } catch (RuntimeException ignored) {
                                // Ignored: best-effort cleanup.
                            }
                        }
                        errorRef.compareAndSet(
                                null,
                                SceneLocale.tr("无法创建离线虚拟显示", "Failed to create offline virtual display"));
                        return;
                    }
                    vdRef.set(vd);

                    final Context displayCtx = context.createDisplayContext(vd.getDisplay());
                    final Presentation pres = new Presentation(
                            displayCtx != null ? displayCtx : context,
                            vd.getDisplay(),
                            android.R.style.Theme_Black_NoTitleBar_Fullscreen);
                    final Window win = pres.getWindow();
                    if (win != null) {
                        win.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
                    }
                    presRef.set(pres);

                    final WebWallpaperView webView = new WebWallpaperView(pres.getContext());
                    webRef.set(webView);
                    webView.setBakeMode(true);
                    webView.setBakeAudio(includeAudio);
                    if (audioCapture != null) {
                        webView.setBakeAudioListener((ctxId, sampleRate, base64Pcm16) ->
                                audioCapture.onBase64Pcm16(
                                        ctxId, sampleRate, base64Pcm16, System.nanoTime()));
                    }
                    webView.setBakeStepListener(token -> {
                        synchronized (stepLock) {
                            if (token > completedStepToken.get()) {
                                completedStepToken.set(token);
                            }
                            stepLock.notifyAll();
                        }
                    });
                    webView.setErrorListener(reason -> errorRef.compareAndSet(
                            null, reason != null ? reason : SceneLocale.tr("网页加载失败", "Failed to load web page")));
                    webView.setPageFinishedListener(loadedLatch::countDown);
                    webView.setPaused(false);
                    pres.setContentView(webView);
                    pres.show();
                    webView.setPosition(config.getPositionX(), config.getPositionY());
                    webView.load(
                            config.getSourcePath(),
                            fps,
                            !includeAudio,
                            includeAudio ? config.getVolume() : 0.0f,
                            config.getFillMode(),
                            specs,
                            overrides);
                } catch (RuntimeException e) {
                    errorRef.compareAndSet(
                            null,
                            e.getMessage() != null
                                    ? e.getMessage()
                                    : SceneLocale.tr("创建网页容器失败", "Failed to create web container"));
                } finally {
                    createdLatch.countDown();
                }
            });

            while (!createdLatch.await(150, TimeUnit.MILLISECONDS)) {
                if (cancelled.get()) {
                    return false;
                }
            }
            if (errorRef.get() != null) {
                throw new IOException(errorRef.get());
            }

            final long loadDeadline = SystemClock.elapsedRealtime() + 20_000L;
            while (!loadedLatch.await(150, TimeUnit.MILLISECONDS)) {
                if (cancelled.get()) {
                    return false;
                }
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                if (SystemClock.elapsedRealtime() >= loadDeadline) {
                    throw new IOException(SceneLocale.tr("网页加载超时", "Web page load timed out"));
                }
            }

            // Ensure at least one composited WebView frame lands in SurfaceTexture before baking.
            final long firstFrameDeadline = SystemClock.elapsedRealtime() + 5_000L;
            while (availableFrameSeq.get() == 0L && SystemClock.elapsedRealtime() < firstFrameDeadline) {
                if (cancelled.get()) {
                    return false;
                }
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                mainHandler.post(() -> {
                    final WebWallpaperView wv = webRef.get();
                    if (wv != null) {
                        wv.triggerInvalidate();
                    }
                });
                synchronized (frameLock) {
                    if (availableFrameSeq.get() == 0L) {
                        try {
                            frameLock.wait(100L);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }
                }
            }

            if (availableFrameSeq.get() == 0L) {
                throw new IOException(SceneLocale.tr("网页壁纸首帧渲染超时", "Timed out rendering first frame of web wallpaper"));
            }

            // Allow initial load listeners / stage auto-detection / property flushes to settle.
            final long settleDeadline = SystemClock.elapsedRealtime() + SETTLE_DRAIN_MS;
            while (SystemClock.elapsedRealtime() < settleDeadline) {
                if (cancelled.get()) {
                    return false;
                }
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                encoder.ensureExternalContext();
                consumedFrameSeq = drainLatestTexture(surfaceTexture, consumedFrameSeq, availableFrameSeq);
                Thread.sleep(30L);
            }

            final String hasVideoRaw = evalSync(
                    mainHandler,
                    webRef,
                    "window.__mirageBakeHasActiveVideo&&window.__mirageBakeHasActiveVideo()",
                    1_000L);
            final boolean hasActiveVideo = "true".equalsIgnoreCase(hasVideoRaw);

            boolean recordedSteppedAudio = false;
            if (!hasActiveVideo && includeAudio && audioCapture != null) {
                final CaptureAudioResult audioRes = probeAndRecordSteppedAudio(
                        config,
                        mainHandler,
                        webRef,
                        encoder,
                        surfaceTexture,
                        consumedFrameSeq,
                        availableFrameSeq,
                        audioCapture,
                        targetTotalAudioFrames,
                        cancelled,
                        errorRef,
                        callback);
                consumedFrameSeq = audioRes.consumedFrameSeq;
                if (audioRes.aborted) {
                    return false;
                }
                recordedSteppedAudio = audioRes.recordedAudio;
                if (!recordedSteppedAudio) {
                    encoder.disableAudioTrack();
                }
            }

            boolean steppedActive = false;
            if (!hasActiveVideo) {
                final String enterRaw = evalSync(
                        mainHandler,
                        webRef,
                        "window.__mirageBakeEnterStepped&&window.__mirageBakeEnterStepped()",
                        1_000L);
                steppedActive = "true".equalsIgnoreCase(enterRaw);
                if (steppedActive && includeAudio) {
                    evalSync(
                            mainHandler,
                            webRef,
                            "window.__mirageSetAudio&&window.__mirageSetAudio(true,0)",
                            1_000L);
                }
            }

            Log.i(TAG, "WebWallpaperBaker mode="
                    + (steppedActive ? "stepped_virtual_clock" : "realtime_video_sync")
                    + " size=" + width + "x" + height
                    + " dpi=" + virtualDpi
                    + " fps=" + fps
                    + " hasActiveVideo=" + hasActiveVideo
                    + " includeAudio=" + includeAudio
                    + " audioMuxed=" + encoder.isAudioEnabled());

            final int warmupFrames = config.getWarmupSeconds() * fps;
            final int effectiveWarmupFrames =
                    (steppedActive && recordedSteppedAudio) ? 0 : warmupFrames;
            final int bakeFrames = config.getDurationSeconds() * fps;
            final int totalFrames = Math.max(1, effectiveWarmupFrames + bakeFrames);
            final int reportInterval = Math.max(1, fps / 4);

            if (steppedActive) {
                Thread.sleep(32L);
                encoder.ensureExternalContext();
                consumedFrameSeq = drainLatestTexture(surfaceTexture, consumedFrameSeq, availableFrameSeq);

                final double stepMs = 1000.0 / (double) fps;
                final short[] frameAudioPcm = recordedSteppedAudio
                        ? new short[((WebAudioCaptureBuffer.TARGET_SAMPLE_RATE / fps) + 16)
                                * WebAudioCaptureBuffer.CHANNELS]
                        : null;
                int stepToken = 0;

                for (int w = 0; w < effectiveWarmupFrames; w++) {
                    if (!stepOneFrame(
                            mainHandler, webRef, frameLock, availableFrameSeq,
                            stepLock, completedStepToken, ++stepToken, stepMs,
                            cancelled, errorRef)) {
                        if (errorRef.get() != null) {
                            throw new IOException(errorRef.get());
                        }
                        return false;
                    }
                    encoder.ensureExternalContext();
                    consumedFrameSeq = drainLatestTexture(
                            surfaceTexture, consumedFrameSeq, availableFrameSeq);
                    if (callback != null
                            && (w == 0 || (w + 1) % reportInterval == 0 || w + 1 == effectiveWarmupFrames)) {
                        callback.onProgress(
                                WallpaperBakeState.STATE_WARMUP,
                                w + 1,
                                totalFrames,
                                SceneLocale.trf(
                                        "正在预热网页画面 (%d/%d)",
                                        "Warming up web frames (%d/%d)",
                                        w + 1,
                                        effectiveWarmupFrames));
                    }
                }

                for (int f = 0; f < bakeFrames; f++) {
                    if (!stepOneFrame(
                            mainHandler, webRef, frameLock, availableFrameSeq,
                            stepLock, completedStepToken, ++stepToken, stepMs,
                            cancelled, errorRef)) {
                        if (errorRef.get() != null) {
                            throw new IOException(errorRef.get());
                        }
                        return false;
                    }
                    encoder.ensureExternalContext();
                    consumedFrameSeq = drainLatestTexture(
                            surfaceTexture, consumedFrameSeq, availableFrameSeq);
                    final long ptsUs = (f * 1_000_000L) / fps;
                    encoder.drawExternalFrame(surfaceTexture, ptsUs, null);
                    if (recordedSteppedAudio && audioCapture != null && encoder.isAudioEnabled()) {
                        final long prevSample = Math.round(
                                f * (double) WebAudioCaptureBuffer.TARGET_SAMPLE_RATE / (double) fps);
                        final long nextSample = Math.round(
                                (f + 1) * (double) WebAudioCaptureBuffer.TARGET_SAMPLE_RATE / (double) fps);
                        final int audioFrames = Math.max(0, (int) (nextSample - prevSample));
                        if (audioFrames > 0) {
                            audioCapture.readFrames(prevSample, frameAudioPcm, audioFrames);
                            encoder.feedAudioPcm16(
                                    frameAudioPcm, audioFrames * WebAudioCaptureBuffer.CHANNELS);
                        }
                    }
                    if (callback != null && (f == 0 || (f + 1) % reportInterval == 0 || f + 1 == bakeFrames)) {
                        callback.onProgress(
                                WallpaperBakeState.STATE_BAKING,
                                effectiveWarmupFrames + f + 1,
                                totalFrames,
                                recordedSteppedAudio
                                        ? SceneLocale.trf(
                                        "正在录制网页画面与音频 (%d/%d)", "Recording web frames and audio (%d/%d)", f + 1,
                                        bakeFrames)
                                        : SceneLocale.trf(
                                        "正在录制网页画面 (%d/%d)", "Recording web frames (%d/%d)", f + 1, bakeFrames));
                    }
                }
            } else {
                final long framePeriodNs = Math.max(1_000_000L, 1_000_000_000L / fps);
                final long syncGraceMs = Math.max(1L, Math.min(6L, framePeriodNs / 4_000_000L));

                long paceOriginNs = System.nanoTime();
                for (int w = 0; w < effectiveWarmupFrames; w++) {
                    final long tickTargetNs = paceOriginNs + (long) w * framePeriodNs;
                    if (!waitUntilTick(tickTargetNs, cancelled, errorRef)) {
                        if (errorRef.get() != null) {
                            throw new IOException(errorRef.get());
                        }
                        return false;
                    }
                    waitBrieflyForFreshFrame(frameLock, availableFrameSeq, consumedFrameSeq, syncGraceMs, cancelled);
                    encoder.ensureExternalContext();
                    consumedFrameSeq = drainLatestTexture(surfaceTexture, consumedFrameSeq, availableFrameSeq);
                    final long nowAfter = System.nanoTime();
                    if (nowAfter - tickTargetNs > framePeriodNs * 2L) {
                        paceOriginNs = nowAfter - (long) w * framePeriodNs;
                    }
                    if (callback != null
                            && (w == 0 || (w + 1) % reportInterval == 0 || w + 1 == effectiveWarmupFrames)) {
                        callback.onProgress(
                                WallpaperBakeState.STATE_WARMUP,
                                w + 1,
                                totalFrames,
                                SceneLocale.trf(
                                        "正在预热网页画面 (%d/%d)",
                                        "Warming up web frames (%d/%d)",
                                        w + 1,
                                        effectiveWarmupFrames));
                    }
                }

                final boolean liveCapture = !recordedSteppedAudio
                        && includeAudio
                        && audioCapture != null
                        && encoder.isAudioEnabled();
                if (liveCapture) {
                    audioCapture.resetAndArm(System.nanoTime());
                    evalSync(
                            mainHandler,
                            webRef,
                            "window.__mirageBakeSetAudioCapture&&window.__mirageBakeSetAudioCapture(true)",
                            1_000L);
                }
                long audioCursor = 0L;
                final short[] drainBuf = encoder.isAudioEnabled()
                        ? new short[4096 * WebAudioCaptureBuffer.CHANNELS]
                        : null;
                final int safetyValveFrame = Math.min(bakeFrames - 1, Math.min(45, fps));

                paceOriginNs = System.nanoTime();
                for (int f = 0; f < bakeFrames; f++) {
                    final long tickTargetNs = paceOriginNs + (long) f * framePeriodNs;
                    if (!waitUntilTick(tickTargetNs, cancelled, errorRef)) {
                        if (errorRef.get() != null) {
                            throw new IOException(errorRef.get());
                        }
                        return false;
                    }
                    waitBrieflyForFreshFrame(frameLock, availableFrameSeq, consumedFrameSeq, syncGraceMs, cancelled);
                    encoder.ensureExternalContext();
                    consumedFrameSeq = drainLatestTexture(surfaceTexture, consumedFrameSeq, availableFrameSeq);
                    final long ptsUs = (f * 1_000_000L) / fps;
                    // Do not block inside the capture loop for synchronous glReadPixels + JPEG encoding;
                    // capture the preview frame immediately after the loop so motion stays steady.
                    encoder.drawExternalFrame(surfaceTexture, ptsUs, null);
                    if (recordedSteppedAudio && audioCapture != null && encoder.isAudioEnabled()) {
                        final long prevSample = Math.round(
                                f * (double) WebAudioCaptureBuffer.TARGET_SAMPLE_RATE / (double) fps);
                        final long nextSample = Math.round(
                                (f + 1) * (double) WebAudioCaptureBuffer.TARGET_SAMPLE_RATE / (double) fps);
                        final int audioFrames = Math.max(0, (int) (nextSample - prevSample));
                        if (audioFrames > 0) {
                            audioCursor = drainCapturedAudioToEncoder(
                                    audioCapture, encoder, prevSample, prevSample + audioFrames, drainBuf);
                        }
                    } else if (liveCapture && encoder.isAudioEnabled()) {
                        if (encoder.getAudioSamplesFed() > 0L || audioCapture.hasNonSilentAudio()) {
                            final long safeLimit = Math.min(
                                    targetTotalAudioFrames, audioCapture.getSafeDrainableFrames());
                            audioCursor = drainCapturedAudioToEncoder(
                                    audioCapture, encoder, audioCursor, safeLimit, drainBuf);
                        }
                        if (f >= safetyValveFrame
                                && encoder.getAudioSamplesFed() == 0L
                                && !audioCapture.hasNonSilentAudio()) {
                            encoder.disableAudioTrack();
                        }
                    }
                    final long nowAfter = System.nanoTime();
                    if (nowAfter - tickTargetNs > framePeriodNs * 2L) {
                        paceOriginNs = nowAfter - (long) f * framePeriodNs;
                    }
                    if (callback != null && (f == 0 || (f + 1) % reportInterval == 0 || f + 1 == bakeFrames)) {
                        callback.onProgress(
                                WallpaperBakeState.STATE_BAKING,
                                effectiveWarmupFrames + f + 1,
                                totalFrames,
                                ((recordedSteppedAudio || liveCapture) && encoder.isAudioEnabled())
                                        ? SceneLocale.trf(
                                        "正在录制网页画面与音频 (%d/%d)", "Recording web frames and audio (%d/%d)", f + 1,
                                        bakeFrames)
                                        : SceneLocale.trf(
                                        "正在录制网页画面 (%d/%d)", "Recording web frames (%d/%d)", f + 1, bakeFrames));
                    }
                }
                if (liveCapture) {
                    Thread.sleep(120L);
                    evalSync(
                            mainHandler,
                            webRef,
                            "window.__mirageBakeSetAudioCapture&&window.__mirageBakeSetAudioCapture(false)",
                            1_000L);
                    audioCapture.disarm();
                    if (encoder.isAudioEnabled()) {
                        if (encoder.getAudioSamplesFed() > 0L || audioCapture.hasNonSilentAudio()) {
                            final long finalLimit = Math.min(
                                    targetTotalAudioFrames, audioCapture.getTotalFramesWritten());
                            audioCursor = drainCapturedAudioToEncoder(
                                    audioCapture, encoder, audioCursor, finalLimit, drainBuf);
                        }
                        if (encoder.getAudioSamplesFed() == 0L) {
                            encoder.disableAudioTrack();
                        } else {
                            padRemainingAudioSilence(
                                    encoder, audioCursor, targetTotalAudioFrames, drainBuf);
                        }
                    }
                }
            }

            if (previewOut != null && !cancelled.get()) {
                encoder.captureExternalPreview(surfaceTexture, previewOut);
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
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            final CountDownLatch destroyLatch = new CountDownLatch(1);
            mainHandler.post(() -> {
                try {
                    final WebWallpaperView wv = webRef.getAndSet(null);
                    if (wv != null) {
                        wv.setBakeAudioListener(null);
                        wv.evaluateBakeJs(
                                "window.__mirageBakeExitStepped&&window.__mirageBakeExitStepped()",
                                null);
                        wv.release();
                    }
                    final Presentation pres = presRef.getAndSet(null);
                    if (pres != null) {
                        try {
                            pres.dismiss();
                        } catch (RuntimeException ignored) {
                            // Ignored: best-effort cleanup.
                        }
                    }
                    final VirtualDisplay vd = vdRef.getAndSet(null);
                    if (vd != null) {
                        try {
                            vd.setSurface(null);
                        } catch (RuntimeException ignored) {
                            // Ignored: optional platform or media state transition failed.
                        }
                        try {
                            vd.release();
                        } catch (RuntimeException ignored) {
                            // Ignored: best-effort cleanup.
                        }
                    }
                } finally {
                    destroyLatch.countDown();
                }
            });
            boolean interrupted = Thread.interrupted();
            boolean destroyedOnMain = false;
            try {
                final long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!destroyedOnMain) {
                    final long remainNs = deadlineNs - System.nanoTime();
                    if (remainNs <= 0L) {
                        break;
                    }
                    try {
                        destroyedOnMain = destroyLatch.await(remainNs, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException ignored) {
                        // Keep waiting until main thread tears down Presentation/WebView before releasing EGL/Surface.
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!destroyedOnMain) {
                final VirtualDisplay lingeringVd = vdRef.getAndSet(null);
                if (lingeringVd != null) {
                    try {
                        lingeringVd.setSurface(null);
                    } catch (RuntimeException ignored) {
                        // Ignored: optional platform or media state transition failed.
                    }
                    try {
                        lingeringVd.release();
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
            }
            if (surfaceTexture != null) {
                surfaceTexture.setOnFrameAvailableListener(null);
            }
            if (captureSurface != null) {
                captureSurface.release();
            }
            if (surfaceTexture != null) {
                surfaceTexture.release();
            }
            if (audioCapture != null) {
                audioCapture.closeAndDelete();
            }
            encoder.release();
            if (listenerThread != null) {
                listenerThread.quitSafely();
            }
        }
    }

    private static boolean stepOneFrame(
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            Object frameLock,
            AtomicLong availableFrameSeq,
            Object stepLock,
            AtomicInteger completedStepToken,
            int token,
            double stepMs,
            AtomicBoolean cancelled,
            AtomicReference<String> errorRef) {
        final long seqBefore = availableFrameSeq.get();
        final String script = String.format(
                Locale.US,
                "window.__mirageBakeStep&&window.__mirageBakeStep(%.4f,%d)",
                stepMs,
                token);
        mainHandler.post(() -> {
            final WebWallpaperView wv = webRef.get();
            if (wv != null) {
                wv.evaluateBakeJs(script, null);
            } else {
                synchronized (stepLock) {
                    completedStepToken.set(Math.max(completedStepToken.get(), token));
                    stepLock.notifyAll();
                }
            }
        });

        final long jsDeadline = SystemClock.elapsedRealtime() + STEP_JS_TIMEOUT_MS;
        synchronized (stepLock) {
            while (completedStepToken.get() < token) {
                if (cancelled.get() || Thread.currentThread().isInterrupted() || errorRef.get() != null) {
                    return false;
                }
                final long remain = jsDeadline - SystemClock.elapsedRealtime();
                if (remain <= 0L) {
                    break;
                }
                try {
                    stepLock.wait(Math.min(50L, remain));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }

        if (cancelled.get() || Thread.currentThread().isInterrupted() || errorRef.get() != null) {
            return false;
        }

        boolean nudged = false;
        final long frameDeadline = SystemClock.elapsedRealtime() + STEP_FRAME_TIMEOUT_MS;
        while (availableFrameSeq.get() <= seqBefore) {
            if (cancelled.get() || Thread.currentThread().isInterrupted() || errorRef.get() != null) {
                return false;
            }
            final long remain = frameDeadline - SystemClock.elapsedRealtime();
            if (remain <= 0L) {
                break;
            }
            if (!nudged && (STEP_FRAME_TIMEOUT_MS - remain) >= STEP_FRAME_NUDGE_MS) {
                nudged = true;
                mainHandler.post(() -> {
                    final WebWallpaperView wv = webRef.get();
                    if (wv != null) {
                        wv.triggerInvalidate();
                    }
                });
            }
            synchronized (frameLock) {
                if (availableFrameSeq.get() <= seqBefore) {
                    try {
                        frameLock.wait(Math.min(STEP_FRAME_NUDGE_MS, remain));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
        }
        return !cancelled.get() && errorRef.get() == null;
    }

    private static void waitBrieflyForFreshFrame(
            Object frameLock,
            AtomicLong availableFrameSeq,
            long consumedFrameSeq,
            long graceMs,
            AtomicBoolean cancelled) {
        if (graceMs <= 0L || availableFrameSeq.get() > consumedFrameSeq || cancelled.get()) {
            return;
        }
        final long deadline = SystemClock.elapsedRealtime() + graceMs;
        synchronized (frameLock) {
            while (availableFrameSeq.get() <= consumedFrameSeq && !cancelled.get()) {
                final long remain = deadline - SystemClock.elapsedRealtime();
                if (remain <= 0L) {
                    break;
                }
                try {
                    frameLock.wait(remain);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private static String evalSync(
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            String script,
            long timeoutMs) {
        final AtomicReference<String> resRef = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            final WebWallpaperView wv = webRef.get();
            if (wv == null) {
                latch.countDown();
                return;
            }
            wv.evaluateBakeJs(script, val -> {
                resRef.set(val);
                latch.countDown();
            });
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return resRef.get();
    }

    private static long drainLatestTexture(
            SurfaceTexture surfaceTexture, long consumedSeq, AtomicLong availableSeq) {
        final long latest = availableSeq.get();
        if (latest <= consumedSeq && consumedSeq > 0L) {
            return consumedSeq;
        }
        final int steps = consumedSeq == 0L
                ? 1
                : (int) Math.min(8L, Math.max(1L, latest - consumedSeq));
        long seq = consumedSeq;
        for (int i = 0; i < steps; i++) {
            try {
                surfaceTexture.updateTexImage();
                seq = (consumedSeq == 0L && i == steps - 1) ? latest : Math.min(latest, seq + 1L);
            } catch (RuntimeException e) {
                Log.w(TAG, "WebWallpaperBaker updateTexImage failed: " + e.getMessage());
                return seq;
            }
        }
        return Math.max(seq, latest - 8L);
    }

    private static final class CaptureAudioResult {
        final long consumedFrameSeq;
        final boolean recordedAudio;
        final boolean aborted;

        CaptureAudioResult(long consumedFrameSeq, boolean recordedAudio, boolean aborted) {
            this.consumedFrameSeq = consumedFrameSeq;
            this.recordedAudio = recordedAudio;
            this.aborted = aborted;
        }
    }

    private static CaptureAudioResult probeAndRecordSteppedAudio(
            WallpaperBakeConfig config,
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            Mp4BakeEncoder encoder,
            SurfaceTexture surfaceTexture,
            long consumedFrameSeq,
            AtomicLong availableFrameSeq,
            WebAudioCaptureBuffer audioCapture,
            long targetTotalAudioFrames,
            AtomicBoolean cancelled,
            AtomicReference<String> errorRef,
            SceneWallpaperBaker.ProgressCallback callback)
            throws IOException, InterruptedException {
        boolean jsAudioCleanupDone = false;
        evalSync(
                mainHandler,
                webRef,
                "window.__mirageBakeSetAudioThrottle&&window.__mirageBakeSetAudioThrottle(true)",
                1_000L);
        try {
            final long warmupMs = config.getWarmupSeconds() * 1000L;
            final long probeLimitMs = Math.max(1_000L, warmupMs);
            final long probeStartMs = SystemClock.elapsedRealtime();
            long lastDrainMs = probeStartMs;
            long lastSourcePollMs = 0L;
            long lastProgressMs = 0L;
            boolean hasAudioSources = false;

            while (true) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    return new CaptureAudioResult(consumedFrameSeq, false, true);
                }
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                final long nowMs = SystemClock.elapsedRealtime();
                final long elapsedMs = nowMs - probeStartMs;

                if (nowMs - lastDrainMs >= 160L) {
                    encoder.ensureExternalContext();
                    consumedFrameSeq = drainLatestTexture(
                            surfaceTexture, consumedFrameSeq, availableFrameSeq);
                    lastDrainMs = nowMs;
                }
                if (!hasAudioSources && (lastSourcePollMs == 0L || nowMs - lastSourcePollMs >= 120L)) {
                    final String hasRaw = evalSync(
                            mainHandler,
                            webRef,
                            "window.__mirageBakeHasAudioSources&&window.__mirageBakeHasAudioSources()",
                            500L);
                    hasAudioSources = "true".equalsIgnoreCase(hasRaw);
                    lastSourcePollMs = SystemClock.elapsedRealtime();
                }

                if (warmupMs == 0L && hasAudioSources) {
                    break;
                }
                if (elapsedMs >= 1_000L && !hasAudioSources) {
                    break;
                }
                if (elapsedMs >= probeLimitMs) {
                    break;
                }
                if (warmupMs > 0L && callback != null && nowMs - lastProgressMs >= 250L) {
                    final int pct = (int) Math.min(
                            100L, Math.max(0L, (elapsedMs * 100L) / Math.max(1L, warmupMs)));
                    callback.onProgress(
                            WallpaperBakeState.STATE_PREPARING,
                            pct,
                            100,
                            SceneLocale.tr("正在预热网页音频…", "Warming up web audio…"));
                    lastProgressMs = nowMs;
                }
                Thread.sleep(40L);
            }

            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                return new CaptureAudioResult(consumedFrameSeq, false, true);
            }
            if (!hasAudioSources) {
                final String finalCheck = evalSync(
                        mainHandler,
                        webRef,
                        "window.__mirageBakeHasAudioSources&&window.__mirageBakeHasAudioSources()",
                        500L);
                hasAudioSources = "true".equalsIgnoreCase(finalCheck);
            }
            if (!hasAudioSources) {
                return new CaptureAudioResult(consumedFrameSeq, false, false);
            }

            audioCapture.resetAndArm(System.nanoTime());
            evalSync(
                    mainHandler,
                    webRef,
                    "window.__mirageBakeSetAudioCapture&&window.__mirageBakeSetAudioCapture(true)",
                    1_000L);
            final long maxRecMs = (long) config.getDurationSeconds() * 1000L + 400L;
            final long recStartMs = SystemClock.elapsedRealtime();
            lastDrainMs = recStartMs;
            lastProgressMs = 0L;

            while (true) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    return new CaptureAudioResult(consumedFrameSeq, false, true);
                }
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                final long frames = audioCapture.getTotalFramesWritten();
                final long nowMs = SystemClock.elapsedRealtime();
                final long elapsedMs = nowMs - recStartMs;
                if (frames >= targetTotalAudioFrames || elapsedMs >= maxRecMs) {
                    break;
                }
                if (nowMs - lastDrainMs >= 200L) {
                    encoder.ensureExternalContext();
                    consumedFrameSeq = drainLatestTexture(
                            surfaceTexture, consumedFrameSeq, availableFrameSeq);
                    lastDrainMs = nowMs;
                }
                if (callback != null && (lastProgressMs == 0L || nowMs - lastProgressMs >= 250L)) {
                    final int pct = (int) Math.min(
                            100L, Math.max(0L, (frames * 100L) / Math.max(1L, targetTotalAudioFrames)));
                    final int recSec = (int) Math.min(
                            config.getDurationSeconds(),
                            Math.max(0L, frames / (long) WebAudioCaptureBuffer.TARGET_SAMPLE_RATE));
                    callback.onProgress(
                            WallpaperBakeState.STATE_PREPARING,
                            pct,
                            100,
                            SceneLocale.trf(
                                    "正在录制网页音频 (%d/%d秒)",
                                    "Recording web audio (%d/%ds)",
                                    recSec,
                                    config.getDurationSeconds()));
                    lastProgressMs = nowMs;
                }
                Thread.sleep(30L);
            }

            evalSync(
                    mainHandler,
                    webRef,
                    "window.__mirageBakeSetAudioCapture&&window.__mirageBakeSetAudioCapture(false);"
                            + "window.__mirageBakeSetAudioThrottle&&window.__mirageBakeSetAudioThrottle(false);",
                    1_000L);
            jsAudioCleanupDone = true;
            audioCapture.disarm();
            final boolean recorded =
                    audioCapture.getTotalFramesWritten() > 0L && audioCapture.hasNonSilentAudio();
            return new CaptureAudioResult(consumedFrameSeq, recorded, false);
        } finally {
            audioCapture.disarm();
            if (!jsAudioCleanupDone
                    && !cancelled.get()
                    && !Thread.currentThread().isInterrupted()
                    && errorRef.get() == null) {
                evalSync(
                        mainHandler,
                        webRef,
                        "window.__mirageBakeSetAudioCapture&&window.__mirageBakeSetAudioCapture(false);"
                                + "window.__mirageBakeSetAudioThrottle&&window.__mirageBakeSetAudioThrottle(false);",
                        500L);
            }
        }
    }

    private static long drainCapturedAudioToEncoder(
            WebAudioCaptureBuffer capture,
            Mp4BakeEncoder encoder,
            long cursorFrame,
            long targetFrame,
            short[] scratchBuf)
            throws IOException {
        if (capture == null || !encoder.isAudioEnabled() || scratchBuf == null || targetFrame <= cursorFrame) {
            return cursorFrame;
        }
        final int maxChunkFrames = scratchBuf.length / WebAudioCaptureBuffer.CHANNELS;
        long cursor = cursorFrame;
        while (cursor < targetFrame) {
            final int n = (int) Math.min(maxChunkFrames, targetFrame - cursor);
            capture.readFrames(cursor, scratchBuf, n);
            encoder.feedAudioPcm16(scratchBuf, n * WebAudioCaptureBuffer.CHANNELS);
            cursor += n;
        }
        return cursor;
    }

    private static void padRemainingAudioSilence(
            Mp4BakeEncoder encoder, long cursorFrame, long targetTotalFrames, short[] scratchBuf)
            throws IOException {
        if (!encoder.isAudioEnabled() || scratchBuf == null || cursorFrame >= targetTotalFrames) {
            return;
        }
        Arrays.fill(scratchBuf, (short) 0);
        final int maxChunkFrames = scratchBuf.length / WebAudioCaptureBuffer.CHANNELS;
        long cursor = cursorFrame;
        while (cursor < targetTotalFrames) {
            final int n = (int) Math.min(maxChunkFrames, targetTotalFrames - cursor);
            encoder.feedAudioPcm16(scratchBuf, n * WebAudioCaptureBuffer.CHANNELS);
            cursor += n;
        }
    }

    private static boolean waitUntilTick(
            long deadlineNs, AtomicBoolean cancelled, AtomicReference<String> errorRef) {
        while (true) {
            if (cancelled.get() || Thread.currentThread().isInterrupted() || errorRef.get() != null) {
                return false;
            }
            final long remainingNs = deadlineNs - System.nanoTime();
            if (remainingNs <= 0L) {
                return true;
            }
            final long sleepMs = Math.min(40L, Math.max(1L, remainingNs / 1_000_000L));
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }
}
