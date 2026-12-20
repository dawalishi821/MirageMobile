package cn.mirage.scene;

import android.app.Presentation;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.Window;
import android.view.WindowManager;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Offline baker for Wallpaper Engine {@code web} wallpapers using an offscreen {@link VirtualDisplay},
 * {@link Presentation}, {@link WebWallpaperView}, and {@link SurfaceTexture}.
 *
 * <p>Uses pipelined deterministic virtual-clock stepping ({@code __mirageBakeEnterStepped} /
 * {@code __mirageBakeStartPipeline}) with batched warmup and zero-wait static-frame reuse for
 * smooth, drop-free CFR output. When audio is active and the device sustains target FPS in real
 * time (or an HTML5 {@code <video>} is playing), switches to single-pass live A/V capture so audio
 * and video remain synchronized without a second pass.
 */
final class WebWallpaperBaker {
    private static final String TAG = "MirageScene";
    private static final long SETTLE_DRAIN_MS = 300L;
    private static final long SILENT_AUDIO_GRACE_MS = 100L;
    private static final long AUDIO_CANDIDATE_PROBE_MS = 1_000L;
    private static final long LIVE_FPS_OBSERVE_MIN_MS = 350L;
    private static final long STEP_JS_TIMEOUT_MS = 4_000L;
    private static final long LOW_COMPUTE_STEP_JS_TIMEOUT_MS = 8_000L;
    private static final long STEP_FRAME_NUDGE_MS = 35L;
    private static final long STEP_FRAME_TIMEOUT_MS = 1_200L;
    private static final long LOW_COMPUTE_STEP_FRAME_TIMEOUT_MS = 3_000L;
    private static final long PAGE_LOAD_TIMEOUT_MS = 20_000L;
    private static final long LOW_COMPUTE_PAGE_LOAD_TIMEOUT_MS = 40_000L;
    private static final long FIRST_FRAME_TIMEOUT_MS = 5_000L;
    private static final long LOW_COMPUTE_FIRST_FRAME_TIMEOUT_MS = 12_000L;
    private static final int PASS1_AUDIO_THROTTLE_FPS = 4;
    private static final int LOW_COMPUTE_PASS1_AUDIO_THROTTLE_FPS = 1;
    private static final long PASS1_DRAIN_INTERVAL_MS = 200L;
    private static final long LOW_COMPUTE_PASS1_DRAIN_INTERVAL_MS = 500L;
    private static final int PIPELINE_MAX_IN_FLIGHT_DIRTY = 2;
    private static final int PIPELINE_HIGH_HZ_IN_FLIGHT_DIRTY = 3;
    private static final float PIPELINE_HIGH_HZ_THRESHOLD = 90.0f;
    private static final int PIPELINE_MAX_QUEUED_STEPS = 32;
    private static final int PIPELINE_PRIME_FRAMES = 5;
    private static final int STEPPED_AUDIO_BATCH_FRAMES = 4_096;
    private static final int WARMUP_MIN_BATCH_SIZE = 2;
    private static final int WARMUP_MAX_BATCH_SIZE = 30;
    private static final long WARMUP_GROW_THRESHOLD_MS = 40L;
    private static final long WARMUP_SHRINK_THRESHOLD_MS = 200L;

    private static final class BakeMetrics {
        long createMs;
        long loadMs;
        long firstFrameMs;
        long settleMs;
        long audioPassMs;
        long warmupMs;
        long bakeMs;
        long finishMs;
        long stepCount;
        long dirtySteps;
        long staticReuseSteps;
        long jsWaitNs;
        long frameWaitNs;
        long encodeNs;
        int jsTimeouts;
        int frameNudges;
        int frameTimeouts;
        int pipelineResumes;
        float vdRefreshRate;
        double liveMeasuredFps;
    }

    /** Result of polling one completed step from {@link StepPipeline}. */
    private static final class PolledStep {
        static final PolledStep TIMED_OUT = new PolledStep(true, false, 0);

        final boolean timedOut;
        final boolean dirty;
        final int pendingDirtyBeforeConsume;

        PolledStep(boolean timedOut, boolean dirty, int pendingDirtyBeforeConsume) {
            this.timedOut = timedOut;
            this.dirty = dirty;
            this.pendingDirtyBeforeConsume = pendingDirtyBeforeConsume;
        }
    }

    /** Result of waiting for a specific step/warmup token in {@link StepPipeline}. */
    private static final class TokenWaitResult {
        final boolean timedOut;
        final boolean dirty;

        TokenWaitResult(boolean timedOut, boolean dirty) {
            this.timedOut = timedOut;
            this.dirty = dirty;
        }
    }

    /**
     * Thread-safe credit controller bridging Chromium's JS bridge thread and the bake worker thread.
     * Supports both synchronous warmup batch waits and credit-paced pipelined frame stepping.
     */
    static final class StepPipeline {
        private final Object lock = new Object();
        private final ArrayDeque<Boolean> completedDirtyQueue = new ArrayDeque<>();
        private int lastCompletedToken = 0;
        private boolean lastCompletedDirty = true;
        private int completedDirtyCount = 0;
        private int consumedDirtyCount = 0;
        private int consumedTotalCount = 0;
        private int targetTotalTokens = 0;
        private int maxInFlightDirty = PIPELINE_MAX_IN_FLIGHT_DIRTY;
        private boolean pipelineMode = false;
        private boolean jsPausedForCredit = false;
        private boolean aborted = false;

        void resetForWarmup() {
            synchronized (lock) {
                pipelineMode = false;
                completedDirtyQueue.clear();
                lastCompletedToken = 0;
                lastCompletedDirty = true;
                completedDirtyCount = 0;
                consumedDirtyCount = 0;
                consumedTotalCount = 0;
                targetTotalTokens = 0;
                maxInFlightDirty = PIPELINE_MAX_IN_FLIGHT_DIRTY;
                jsPausedForCredit = false;
            }
        }

        void resetForPipeline(int totalFrames) {
            resetForPipeline(totalFrames, PIPELINE_MAX_IN_FLIGHT_DIRTY);
        }

        void resetForPipeline(int totalFrames, int maxDirtyInFlight) {
            synchronized (lock) {
                pipelineMode = true;
                completedDirtyQueue.clear();
                lastCompletedToken = 0;
                lastCompletedDirty = true;
                completedDirtyCount = 0;
                consumedDirtyCount = 0;
                consumedTotalCount = 0;
                targetTotalTokens = Math.max(0, totalFrames);
                maxInFlightDirty = Math.max(1, Math.min(4, maxDirtyInFlight));
                jsPausedForCredit = false;
            }
        }

        void abort() {
            synchronized (lock) {
                aborted = true;
                pipelineMode = false;
                lock.notifyAll();
            }
        }

        int onJsStepDone(
                int token, boolean dirty, AtomicBoolean cancelled, AtomicReference<String> errorRef) {
            synchronized (lock) {
                if (aborted || cancelled.get() || errorRef.get() != null) {
                    lock.notifyAll();
                    return -1;
                }
                if (!pipelineMode) {
                    if (token > lastCompletedToken) {
                        lastCompletedToken = token;
                        lastCompletedDirty = dirty;
                    }
                    lock.notifyAll();
                    return token;
                }
                if (token > lastCompletedToken) {
                    final int gap = token - lastCompletedToken;
                    for (int i = 1; i < gap; i++) {
                        completedDirtyQueue.addLast(Boolean.FALSE);
                    }
                    completedDirtyQueue.addLast(dirty);
                    if (dirty) {
                        completedDirtyCount++;
                    }
                    lastCompletedToken = token;
                    lastCompletedDirty = dirty;
                    lock.notifyAll();
                }
                final int inFlightDirty = completedDirtyCount - consumedDirtyCount;
                final int queuedTotal = lastCompletedToken - consumedTotalCount;
                final int dirtyCredit = maxInFlightDirty - inFlightDirty;
                final int queueCredit = PIPELINE_MAX_QUEUED_STEPS - queuedTotal;
                if (lastCompletedToken < targetTotalTokens && dirtyCredit > 0 && queueCredit > 0) {
                    final int grant = Math.min(dirtyCredit, queueCredit);
                    jsPausedForCredit = false;
                    return Math.min(targetTotalTokens, lastCompletedToken + grant);
                }
                jsPausedForCredit = (lastCompletedToken < targetTotalTokens);
                return lastCompletedToken;
            }
        }

        /**
         * Blocks until at least one pipelined step finishes or times out. Returns {@code null} if
         * cancelled/interrupted, or throws {@link IOException} if an asynchronous WebView error occurred.
         */
        PolledStep pollNextStep(
                long timeoutMs, AtomicBoolean cancelled, AtomicReference<String> errorRef)
                throws IOException {
            final long deadline = SystemClock.elapsedRealtime() + timeoutMs;
            synchronized (lock) {
                while (completedDirtyQueue.isEmpty()) {
                    if (aborted || cancelled.get() || Thread.currentThread().isInterrupted()) {
                        return null;
                    }
                    if (errorRef.get() != null) {
                        throw new IOException(errorRef.get());
                    }
                    final long remain = deadline - SystemClock.elapsedRealtime();
                    if (remain <= 0L) {
                        return PolledStep.TIMED_OUT;
                    }
                    try {
                        lock.wait(Math.min(50L, remain));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
                final boolean isDirty = Boolean.TRUE.equals(completedDirtyQueue.removeFirst());
                final int pendingDirty = Math.max(1, completedDirtyCount - consumedDirtyCount);
                return new PolledStep(false, isDirty, pendingDirty);
            }
        }

        /**
         * Marks one polled step as consumed and returns the next token JS should be resumed up to,
         * or {@code -1} if JS does not need a resume ping.
         */
        int markConsumedAndCheckResume(boolean isDirty) {
            synchronized (lock) {
                consumedTotalCount++;
                if (isDirty) {
                    consumedDirtyCount++;
                }
                final int inFlightDirty = completedDirtyCount - consumedDirtyCount;
                final int queuedTotal = lastCompletedToken - consumedTotalCount;
                final int dirtyCredit = maxInFlightDirty - inFlightDirty;
                final int queueCredit = PIPELINE_MAX_QUEUED_STEPS - queuedTotal;
                final boolean queueReady = queuedTotal <= (PIPELINE_MAX_QUEUED_STEPS / 2)
                        || completedDirtyQueue.isEmpty();
                if (jsPausedForCredit
                        && lastCompletedToken < targetTotalTokens
                        && dirtyCredit > 0
                        && queueCredit > 0
                        && queueReady) {
                    final int grant = Math.min(dirtyCredit, queueCredit);
                    jsPausedForCredit = false;
                    return Math.min(targetTotalTokens, lastCompletedToken + grant);
                }
                return -1;
            }
        }

        /**
         * Waits until {@code lastCompletedToken >= targetToken} or {@code timeoutMs} elapses.
         * Returns {@code null} if cancelled, interrupted, or {@code errorRef} became non-null.
         */
        TokenWaitResult waitForToken(
                int targetToken,
                long timeoutMs,
                AtomicBoolean cancelled,
                AtomicReference<String> errorRef) {
            final long deadline = SystemClock.elapsedRealtime() + timeoutMs;
            synchronized (lock) {
                boolean timedOut = false;
                while (lastCompletedToken < targetToken) {
                    if (aborted
                            || cancelled.get()
                            || Thread.currentThread().isInterrupted()
                            || errorRef.get() != null) {
                        return null;
                    }
                    final long remain = deadline - SystemClock.elapsedRealtime();
                    if (remain <= 0L) {
                        timedOut = true;
                        break;
                    }
                    try {
                        lock.wait(Math.min(50L, remain));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
                return new TokenWaitResult(timedOut, lastCompletedDirty);
            }
        }
    }

    private enum AudioPrepMode {
        NONE,
        LIVE_SINGLE_PASS,
        PRE_RECORDED_STEPPED
    }

    private static final class AudioPrepResult {
        final long consumedFrameSeq;
        final AudioPrepMode mode;
        final boolean warmupCompleted;
        final boolean aborted;
        final double measuredFps;

        AudioPrepResult(
                long consumedFrameSeq,
                AudioPrepMode mode,
                boolean warmupCompleted,
                boolean aborted,
                double measuredFps) {
            this.consumedFrameSeq = consumedFrameSeq;
            this.mode = mode;
            this.warmupCompleted = warmupCompleted;
            this.aborted = aborted;
            this.measuredFps = measuredFps;
        }
    }

    private WebWallpaperBaker() {
    }

    /** Resolves JS step wait timeout, widened for low-compute GPUs/CPUs (e.g. Snapdragon 680). */
    static long resolveStepJsTimeoutMs(boolean lowCompute) {
        return lowCompute ? LOW_COMPUTE_STEP_JS_TIMEOUT_MS : STEP_JS_TIMEOUT_MS;
    }

    /** Resolves SurfaceTexture frame arrival timeout, widened for low-compute GPUs. */
    static long resolveStepFrameTimeoutMs(boolean lowCompute) {
        return lowCompute ? LOW_COMPUTE_STEP_FRAME_TIMEOUT_MS : STEP_FRAME_TIMEOUT_MS;
    }

    /** Resolves rAF throttle rate during two-pass Pass-1 audio capture. */
    static int resolveAudioThrottleFps(boolean lowCompute) {
        return lowCompute ? LOW_COMPUTE_PASS1_AUDIO_THROTTLE_FPS : PASS1_AUDIO_THROTTLE_FPS;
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

    /**
     * Returns true when real-time single-pass A/V capture can safely sustain {@code targetFps}
     * without dropping frames on a VirtualDisplay running at {@code vdRefreshRate}.
     */
    static boolean canSustainRealtimeAv(int targetFps, float vdRefreshRate, double measuredFps) {
        if (targetFps <= 0 || !Double.isFinite(measuredFps) || measuredFps <= 0.0) {
            return false;
        }
        final float effectiveVdHz = (Float.isFinite(vdRefreshRate) && vdRefreshRate >= 30.0f)
                ? vdRefreshRate
                : 60.0f;
        return targetFps <= effectiveVdHz + 1.0f && measuredFps >= targetFps * 0.90;
    }

    /** Computes the number of Texture updates to consume for one dirty pipeline step. */
    static int computePipelineTexUpdates(long availableSeq, long consumedSeq, int pendingDirtyCount) {
        final long avail = availableSeq - consumedSeq;
        if (avail <= 0L) {
            return 0;
        }
        final int expected = Math.max(1, pendingDirtyCount);
        final long surplus = Math.max(0L, Math.min(8L, avail - expected));
        return 1 + (int) surplus;
    }

    /**
     * Resolves the maximum in-flight dirty frames for the JS stepping pipeline. High-refresh
     * displays (>= 90 Hz) have shorter VSync intervals than Chromium + SurfaceFlinger latency, so
     * allowing 3 dirty frames in flight prevents stalling every other VSync.
     */
    static int resolvePipelineMaxInFlightDirty(float vdRefreshRate) {
        if (Float.isFinite(vdRefreshRate) && vdRefreshRate >= PIPELINE_HIGH_HZ_THRESHOLD) {
            return PIPELINE_HIGH_HZ_IN_FLIGHT_DIRTY;
        }
        return PIPELINE_MAX_IN_FLIGHT_DIRTY;
    }

    /** Adjusts the batched warmup chunk size based on observed JS batch execution latency. */
    static int nextWarmupBatchSize(int currentBatchSize, long batchElapsedMs) {
        final int clamped = Math.max(WARMUP_MIN_BATCH_SIZE, Math.min(WARMUP_MAX_BATCH_SIZE, currentBatchSize));
        if (batchElapsedMs > WARMUP_SHRINK_THRESHOLD_MS && clamped > WARMUP_MIN_BATCH_SIZE) {
            return Math.max(WARMUP_MIN_BATCH_SIZE, clamped / 2);
        }
        if (batchElapsedMs < WARMUP_GROW_THRESHOLD_MS && clamped < WARMUP_MAX_BATCH_SIZE) {
            return Math.min(WARMUP_MAX_BATCH_SIZE, clamped * 2);
        }
        return clamped;
    }

    /** Returns true when pre-recorded stepped audio should be flushed to the AAC encoder. */
    static boolean shouldFlushSteppedAudio(
            long audioCursor, long targetSample, boolean muxerStarted, boolean lastFrame) {
        final long pending = targetSample - audioCursor;
        if (pending <= 0L) {
            return false;
        }
        return lastFrame || !muxerStarted || pending >= STEPPED_AUDIO_BATCH_FRAMES;
    }

    private static VirtualDisplay createBakeVirtualDisplay(
            DisplayManager displayManager,
            int width,
            int height,
            int virtualDpi,
            Surface targetSurface,
            Handler mainHandler) {
        final int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            final float requestedHz = SurfaceFrameRate.resolveDisplayMaxRefreshRate(displayManager);
            try {
                final VirtualDisplayConfig vdConfig = new VirtualDisplayConfig.Builder(
                        "MirageWebBake", width, height, virtualDpi)
                        .setSurface(targetSurface)
                        .setFlags(flags)
                        .setRequestedRefreshRate(requestedHz)
                        .build();
                final VirtualDisplay vd = displayManager.createVirtualDisplay(vdConfig, mainHandler, null);
                if (vd != null && vd.getDisplay() != null) {
                    return vd;
                }
                if (vd != null) {
                    try {
                        vd.setSurface(null);
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                    try {
                        vd.release();
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "WebWallpaperBaker high-Hz VirtualDisplay failed ("
                        + e.getClass().getSimpleName() + ": " + e.getMessage() + "), falling back");
            }
        }
        return displayManager.createVirtualDisplay(
                "MirageWebBake", width, height, virtualDpi, targetSurface, flags);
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

        final boolean lowCompute = DevicePerformanceProfile.isLowCompute(context);
        final long stepJsTimeoutMs = resolveStepJsTimeoutMs(lowCompute);
        final long stepFrameTimeoutMs = resolveStepFrameTimeoutMs(lowCompute);
        final int fps = config.getFps();
        final boolean includeAudio = config.isIncludeAudio();
        final Mp4BakeEncoder.EncodeGeometry preGeometry =
                Mp4BakeEncoder.selectVideoEncoderGeometry(
                        config.getWidth(), config.getHeight(), fps, config.isUseHevc());
        final int[] renderDims = Mp4BakeEncoder.resolveLogicalRenderSize(
                config.getWidth(), config.getHeight(), preGeometry);
        final int width = renderDims[0];
        final int height = renderDims[1];
        if (width != config.getWidth() || height != config.getHeight()) {
            Log.i(TAG, "Web bake matched encoder geometry: requested="
                    + config.getWidth() + "x" + config.getHeight()
                    + " -> render=" + width + "x" + height
                    + " (encoder=" + preGeometry.encodeWidth + "x" + preGeometry.encodeHeight
                    + ", rot90=" + preGeometry.rotate90 + ")");
        }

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

        final StepPipeline pipeline = new StepPipeline();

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
                videoOut,
                width,
                height,
                fps,
                config.getBitrateBps(),
                includeAudio,
                config.isUseHevc());
        HandlerThread listenerThread = null;
        SurfaceTexture surfaceTexture = null;
        Surface captureSurface = null;

        final AtomicReference<VirtualDisplay> vdRef = new AtomicReference<>();
        final AtomicReference<Presentation> presRef = new AtomicReference<>();
        final AtomicReference<WebWallpaperView> webRef = new AtomicReference<>();
        final AtomicReference<String> errorRef = new AtomicReference<>();
        final CountDownLatch createdLatch = new CountDownLatch(1);
        final CountDownLatch loadedLatch = new CountDownLatch(1);
        final BakeMetrics metrics = new BakeMetrics();
        final long bakeStartMs = SystemClock.elapsedRealtime();
        final int prevPriority = Process.getThreadPriority(Process.myTid());

        try {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
            } catch (RuntimeException ignored) {
                // Best-effort thread priority boost.
            }
            encoder.start();
            final int oesTexId = encoder.prepareExternalOesTexture();

            listenerThread = new HandlerThread(
                    "MirageWebBakeSurface", Process.THREAD_PRIORITY_URGENT_DISPLAY);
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
                    final VirtualDisplay vd = createBakeVirtualDisplay(
                            displayManager, width, height, virtualDpi, targetSurface, mainHandler);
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
                    webView.setBakeStepListener((token, dirty) ->
                            pipeline.onJsStepDone(token, dirty, cancelled, errorRef));
                    webView.setErrorListener(reason -> {
                        errorRef.compareAndSet(
                                null, reason != null ? reason : SceneLocale.tr("网页加载失败", "Failed to load web page"));
                        pipeline.abort();
                    });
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
                    pipeline.abort();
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
            final VirtualDisplay createdVd = vdRef.get();
            final float vdRefreshRate = (createdVd != null && createdVd.getDisplay() != null)
                    ? createdVd.getDisplay().getRefreshRate()
                    : 60.0f;
            metrics.vdRefreshRate = vdRefreshRate;
            final long tAfterCreate = SystemClock.elapsedRealtime();
            metrics.createMs = tAfterCreate - bakeStartMs;

            final long loadDeadline =
                    tAfterCreate + (lowCompute ? LOW_COMPUTE_PAGE_LOAD_TIMEOUT_MS : PAGE_LOAD_TIMEOUT_MS);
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
            final long tAfterLoad = SystemClock.elapsedRealtime();
            metrics.loadMs = tAfterLoad - tAfterCreate;

            // Ensure at least one composited WebView frame lands in SurfaceTexture before baking.
            final long firstFrameDeadline =
                    tAfterLoad + (lowCompute ? LOW_COMPUTE_FIRST_FRAME_TIMEOUT_MS : FIRST_FRAME_TIMEOUT_MS);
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
            final long tAfterFirstFrame = SystemClock.elapsedRealtime();
            metrics.firstFrameMs = tAfterFirstFrame - tAfterLoad;

            // Allow initial load listeners / stage auto-detection / property flushes to settle.
            // Keep SurfaceTexture drained frequently so BufferQueue never backpressures live FPS.
            final long settleStartSeq = availableFrameSeq.get();
            final long settleDeadline = tAfterFirstFrame + SETTLE_DRAIN_MS;
            while (true) {
                if (cancelled.get()) {
                    return false;
                }
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                final long remainMs = settleDeadline - SystemClock.elapsedRealtime();
                if (remainMs <= 0L) {
                    break;
                }
                if (availableFrameSeq.get() > consumedFrameSeq) {
                    encoder.ensureExternalContext();
                    consumedFrameSeq = drainLatestTexture(surfaceTexture, consumedFrameSeq, availableFrameSeq);
                } else {
                    waitBrieflyForFreshFrame(
                            frameLock, availableFrameSeq, consumedFrameSeq, Math.min(16L, remainMs), cancelled);
                }
            }
            final long tAfterSettle = SystemClock.elapsedRealtime();
            metrics.settleMs = tAfterSettle - tAfterFirstFrame;

            final String hasVideoRaw = evalSync(
                    mainHandler,
                    webRef,
                    "window.__mirageBakeHasActiveVideo&&window.__mirageBakeHasActiveVideo()",
                    1_000L);
            final boolean hasActiveVideo = "true".equalsIgnoreCase(hasVideoRaw);

            AudioPrepMode audioPrepMode = AudioPrepMode.NONE;
            boolean warmupAlreadyDone = false;
            final long tBeforeAudioPass = SystemClock.elapsedRealtime();
            if (!hasActiveVideo && includeAudio && audioCapture != null) {
                final AudioPrepResult audioRes = probeAndPrepareAudio(
                        config,
                        lowCompute,
                        vdRefreshRate,
                        tAfterFirstFrame,
                        settleStartSeq,
                        mainHandler,
                        webRef,
                        frameLock,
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
                metrics.liveMeasuredFps = audioRes.measuredFps;
                if (audioRes.aborted) {
                    return false;
                }
                audioPrepMode = audioRes.mode;
                warmupAlreadyDone = audioRes.warmupCompleted;
                if (audioPrepMode == AudioPrepMode.NONE) {
                    encoder.disableAudioTrack();
                }
            }
            metrics.audioPassMs = SystemClock.elapsedRealtime() - tBeforeAudioPass;

            final boolean recordedSteppedAudio = (audioPrepMode == AudioPrepMode.PRE_RECORDED_STEPPED);
            final boolean useLiveSinglePassAv = (audioPrepMode == AudioPrepMode.LIVE_SINGLE_PASS);

            boolean steppedActive = false;
            if (!hasActiveVideo && !useLiveSinglePassAv) {
                final String enterScript = includeAudio
                        ? "(function(){var ok=!!(window.__mirageBakeEnterStepped"
                                + "&&window.__mirageBakeEnterStepped());"
                                + "if(ok&&window.__mirageSetAudio)window.__mirageSetAudio(true,0);"
                                + "return ok;})()"
                        : "window.__mirageBakeEnterStepped&&window.__mirageBakeEnterStepped()";
                final String enterRaw = evalSync(mainHandler, webRef, enterScript, 1_000L);
                steppedActive = "true".equalsIgnoreCase(enterRaw);
            }

            final String modeLabel = steppedActive
                    ? "stepped_pipelined"
                    : (useLiveSinglePassAv ? "realtime_av_single_pass" : "realtime_video_sync");
            Log.i(TAG, "WebWallpaperBaker mode=" + modeLabel
                    + " size=" + width + "x" + height
                    + " dpi=" + virtualDpi
                    + " vdHz=" + String.format(Locale.US, "%.1f", vdRefreshRate)
                    + " fps=" + fps
                    + " hasActiveVideo=" + hasActiveVideo
                    + " includeAudio=" + includeAudio
                    + " audioMuxed=" + encoder.isAudioEnabled());

            final int warmupFrames = config.getWarmupSeconds() * fps;
            final int effectiveWarmupFrames =
                    (warmupAlreadyDone || (steppedActive && recordedSteppedAudio)) ? 0 : warmupFrames;
            final int bakeFrames = config.getDurationSeconds() * fps;
            final int totalFrames = Math.max(1, effectiveWarmupFrames + bakeFrames);
            final int reportInterval = Math.max(1, fps / 4);

            if (steppedActive) {
                Thread.sleep(24L);
                encoder.ensureExternalContext();
                consumedFrameSeq = drainLatestTexture(surfaceTexture, consumedFrameSeq, availableFrameSeq);

                final double stepMs = 1000.0 / (double) fps;
                final long tWarmupStart = SystemClock.elapsedRealtime();
                final int batchWarmupFrames = Math.max(0, effectiveWarmupFrames - PIPELINE_PRIME_FRAMES);
                final int primeWarmupFrames = effectiveWarmupFrames - batchWarmupFrames;
                if (batchWarmupFrames > 0) {
                    consumedFrameSeq = runBatchedWarmup(
                            batchWarmupFrames,
                            effectiveWarmupFrames,
                            totalFrames,
                            fps,
                            stepMs,
                            stepJsTimeoutMs,
                            mainHandler,
                            webRef,
                            availableFrameSeq,
                            consumedFrameSeq,
                            pipeline,
                            encoder,
                            surfaceTexture,
                            cancelled,
                            errorRef,
                            callback);
                    if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                        return false;
                    }
                    if (errorRef.get() != null) {
                        throw new IOException(errorRef.get());
                    }
                }
                // Drain any currently queued settle/warmup buffers before priming the pipeline.
                encoder.ensureExternalContext();
                drainQueueCompletely(surfaceTexture);
                consumedFrameSeq = availableFrameSeq.get();

                final int audioScratchFrames = Math.max(
                        STEPPED_AUDIO_BATCH_FRAMES,
                        (WebAudioCaptureBuffer.TARGET_SAMPLE_RATE / fps) + 16);
                final short[] frameAudioPcm = recordedSteppedAudio
                        ? new short[audioScratchFrames * WebAudioCaptureBuffer.CHANNELS]
                        : null;

                final int maxInFlightDirty = resolvePipelineMaxInFlightDirty(vdRefreshRate);
                final int totalPipelineSteps = PIPELINE_PRIME_FRAMES + bakeFrames;
                pipeline.resetForPipeline(totalPipelineSteps, maxInFlightDirty);
                final String startScript = String.format(
                        Locale.US,
                        "window.__mirageBakeStartPipeline&&window.__mirageBakeStartPipeline(%.4f,%d,%d,%d)",
                        stepMs,
                        totalPipelineSteps,
                        maxInFlightDirty,
                        PIPELINE_PRIME_FRAMES);
                final String startRaw = evalSync(mainHandler, webRef, startScript, 1_500L);
                final boolean pipelineStarted = "true".equalsIgnoreCase(startRaw);

                final boolean steppedOk = pipelineStarted
                        ? runPipelinedBakeLoop(
                                totalPipelineSteps,
                                bakeFrames,
                                effectiveWarmupFrames,
                                totalFrames,
                                fps,
                                reportInterval,
                                recordedSteppedAudio,
                                stepJsTimeoutMs,
                                stepFrameTimeoutMs,
                                tWarmupStart,
                                mainHandler,
                                webRef,
                                frameLock,
                                availableFrameSeq,
                                consumedFrameSeq,
                                pipeline,
                                encoder,
                                surfaceTexture,
                                audioCapture,
                                frameAudioPcm,
                                cancelled,
                                errorRef,
                                callback,
                                metrics)
                        : runSerialFallbackBakeLoop(
                                primeWarmupFrames,
                                bakeFrames,
                                effectiveWarmupFrames,
                                totalFrames,
                                fps,
                                stepMs,
                                reportInterval,
                                recordedSteppedAudio,
                                stepJsTimeoutMs,
                                stepFrameTimeoutMs,
                                tWarmupStart,
                                mainHandler,
                                webRef,
                                frameLock,
                                availableFrameSeq,
                                consumedFrameSeq,
                                pipeline,
                                encoder,
                                surfaceTexture,
                                audioCapture,
                                frameAudioPcm,
                                cancelled,
                                errorRef,
                                callback,
                                metrics);
                if (!steppedOk) {
                    return false;
                }
            } else {
                final boolean liveOk = runLiveBakeLoop(
                        fps,
                        effectiveWarmupFrames,
                        bakeFrames,
                        totalFrames,
                        reportInterval,
                        recordedSteppedAudio,
                        includeAudio,
                        targetTotalAudioFrames,
                        mainHandler,
                        webRef,
                        frameLock,
                        availableFrameSeq,
                        consumedFrameSeq,
                        encoder,
                        surfaceTexture,
                        audioCapture,
                        cancelled,
                        errorRef,
                        callback,
                        metrics);
                if (!liveOk) {
                    return false;
                }
            }

            final long tFinishStart = SystemClock.elapsedRealtime();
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
            metrics.finishMs = SystemClock.elapsedRealtime() - tFinishStart;

            final long stepDenom = Math.max(1L, metrics.stepCount);
            final long dirtyDenom = Math.max(1L, metrics.dirtySteps);
            Log.i(TAG, String.format(
                    Locale.US,
                    "WebWallpaperBaker profile mode=%s vdHz=%.1f liveFps=%.1f createMs=%d loadMs=%d "
                            + "firstFrameMs=%d settleMs=%d audioPassMs=%d warmupMs=%d bakeMs=%d finishMs=%d "
                            + "steps=%d dirty=%d staticReuse=%d avgJsWaitMs=%.2f avgFrameWaitMs=%.2f "
                            + "avgEncMs=%.2f resumes=%d jsTimeouts=%d nudges=%d frameTimeouts=%d",
                    modeLabel,
                    metrics.vdRefreshRate,
                    metrics.liveMeasuredFps,
                    metrics.createMs,
                    metrics.loadMs,
                    metrics.firstFrameMs,
                    metrics.settleMs,
                    metrics.audioPassMs,
                    metrics.warmupMs,
                    metrics.bakeMs,
                    metrics.finishMs,
                    metrics.stepCount,
                    metrics.dirtySteps,
                    metrics.staticReuseSteps,
                    metrics.jsWaitNs / 1_000_000.0 / stepDenom,
                    metrics.frameWaitNs / 1_000_000.0 / dirtyDenom,
                    metrics.encodeNs / 1_000_000.0 / Math.max(1, bakeFrames),
                    metrics.pipelineResumes,
                    metrics.jsTimeouts,
                    metrics.frameNudges,
                    metrics.frameTimeouts));
            return !cancelled.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pipeline.abort();
            final CountDownLatch destroyLatch = new CountDownLatch(1);
            mainHandler.post(() -> {
                try {
                    final WebWallpaperView wv = webRef.getAndSet(null);
                    if (wv != null) {
                        wv.setBakeAudioListener(null);
                        wv.setBakeStepListener(null);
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
            try {
                Process.setThreadPriority(prevPriority);
            } catch (RuntimeException ignored) {
                // Best-effort restore of worker thread priority.
            }
        }
    }

    private static boolean runPipelinedBakeLoop(
            int totalPipelineSteps,
            int bakeFrames,
            int effectiveWarmupFrames,
            int totalFrames,
            int fps,
            int reportInterval,
            boolean recordedSteppedAudio,
            long stepJsTimeoutMs,
            long stepFrameTimeoutMs,
            long tWarmupStart,
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            Object frameLock,
            AtomicLong availableFrameSeq,
            long consumedFrameSeq,
            StepPipeline pipeline,
            Mp4BakeEncoder encoder,
            SurfaceTexture surfaceTexture,
            WebAudioCaptureBuffer audioCapture,
            short[] frameAudioPcm,
            AtomicBoolean cancelled,
            AtomicReference<String> errorRef,
            SceneWallpaperBaker.ProgressCallback callback,
            BakeMetrics metrics)
            throws IOException {
        long tBakeStart = SystemClock.elapsedRealtime();
        long consumed = consumedFrameSeq;
        long steppedAudioCursor = 0L;
        int consecutiveJsTimeouts = 0;

        for (int s = 0; s < totalPipelineSteps; s++) {
            final boolean isPrime = (s < PIPELINE_PRIME_FRAMES);
            final boolean shouldEncode = !isPrime;
            final int f = s - PIPELINE_PRIME_FRAMES;
            if (s == PIPELINE_PRIME_FRAMES) {
                tBakeStart = SystemClock.elapsedRealtime();
                metrics.warmupMs = tBakeStart - tWarmupStart;
            }
            final long tJsWait0 = System.nanoTime();
            final PolledStep polled = pipeline.pollNextStep(stepJsTimeoutMs, cancelled, errorRef);
            if (polled == null) {
                return false;
            }
            final long tAfterJsNs = System.nanoTime();
            if (shouldEncode) {
                metrics.stepCount++;
                metrics.jsWaitNs += (tAfterJsNs - tJsWait0);
            }
            if (polled.timedOut) {
                metrics.jsTimeouts++;
                consecutiveJsTimeouts++;
                if (consecutiveJsTimeouts >= 3) {
                    final String msg = SceneLocale.tr(
                            "网页壁纸脚本响应超时，已中止烘焙",
                            "Web wallpaper script timed out repeatedly; bake aborted");
                    errorRef.compareAndSet(null, msg);
                    throw new IOException(msg);
                }
            } else {
                consecutiveJsTimeouts = 0;
            }

            long tEnc0 = 0L;
            if (polled.dirty) {
                if (shouldEncode) {
                    metrics.dirtySteps++;
                }
                if (!waitForNextSurfaceFrame(
                        mainHandler,
                        webRef,
                        frameLock,
                        availableFrameSeq,
                        consumed,
                        stepFrameTimeoutMs,
                        cancelled,
                        errorRef,
                        metrics)) {
                    if (errorRef.get() != null) {
                        throw new IOException(errorRef.get());
                    }
                    return false;
                }
                if (shouldEncode) {
                    metrics.frameWaitNs += (System.nanoTime() - tAfterJsNs);
                }

                tEnc0 = System.nanoTime();
                encoder.ensureExternalContext();
                consumed = consumeOnePipelineFrame(
                        surfaceTexture,
                        consumed,
                        availableFrameSeq,
                        polled.pendingDirtyBeforeConsume);
                if (shouldEncode) {
                    final long ptsUs = (f * 1_000_000L) / fps;
                    encoder.drawExternalFrame(surfaceTexture, ptsUs, null, false);
                }
            } else if (shouldEncode) {
                metrics.staticReuseSteps++;
                tEnc0 = System.nanoTime();
                encoder.ensureExternalContext();
                final long ptsUs = (f * 1_000_000L) / fps;
                encoder.drawExternalFrame(surfaceTexture, ptsUs, null, false);
            }

            // Release pipeline credit before codec drain / disk I/O / AAC audio encoding so
            // Chromium receives the resume signal before the next VSync boundary.
            final int resumeAllow = pipeline.markConsumedAndCheckResume(polled.dirty);
            if (resumeAllow > 0) {
                if (shouldEncode) {
                    metrics.pipelineResumes++;
                }
                mainHandler.post(() -> {
                    final WebWallpaperView wv = webRef.get();
                    if (wv != null) {
                        wv.evaluateBakeJs(
                                "window.__mirageBakeResume&&window.__mirageBakeResume("
                                        + resumeAllow + ")",
                                null);
                    }
                });
            }

            if (shouldEncode) {
                encoder.drainOnce();
                steppedAudioCursor = maybeFeedSteppedAudio(
                        recordedSteppedAudio,
                        audioCapture,
                        encoder,
                        frameAudioPcm,
                        steppedAudioCursor,
                        f,
                        bakeFrames,
                        fps);
                metrics.encodeNs += (System.nanoTime() - tEnc0);
                maybeReportBakeProgress(
                        callback,
                        f,
                        bakeFrames,
                        effectiveWarmupFrames,
                        totalFrames,
                        reportInterval,
                        recordedSteppedAudio);
            }
        }
        evalSync(
                mainHandler,
                webRef,
                "window.__mirageBakeStopPipeline&&window.__mirageBakeStopPipeline()",
                500L);
        metrics.bakeMs = SystemClock.elapsedRealtime() - tBakeStart;
        return true;
    }

    private static boolean runSerialFallbackBakeLoop(
            int primeWarmupFrames,
            int bakeFrames,
            int effectiveWarmupFrames,
            int totalFrames,
            int fps,
            double stepMs,
            int reportInterval,
            boolean recordedSteppedAudio,
            long stepJsTimeoutMs,
            long stepFrameTimeoutMs,
            long tWarmupStart,
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            Object frameLock,
            AtomicLong availableFrameSeq,
            long consumedFrameSeq,
            StepPipeline pipeline,
            Mp4BakeEncoder encoder,
            SurfaceTexture surfaceTexture,
            WebAudioCaptureBuffer audioCapture,
            short[] frameAudioPcm,
            AtomicBoolean cancelled,
            AtomicReference<String> errorRef,
            SceneWallpaperBaker.ProgressCallback callback,
            BakeMetrics metrics)
            throws IOException {
        final long tBakeStart = SystemClock.elapsedRealtime();
        metrics.warmupMs = tBakeStart - tWarmupStart;
        long consumed = consumedFrameSeq;

        // Fallback to serial single-frame stepping if pipeline init was unavailable.
        pipeline.resetForWarmup();
        int stepToken = 0;
        for (int w = 0; w < primeWarmupFrames; w++) {
            if (!stepOneFrameFallback(
                    mainHandler, webRef, frameLock, availableFrameSeq,
                    pipeline, ++stepToken, stepMs, stepJsTimeoutMs, stepFrameTimeoutMs,
                    cancelled, errorRef, null)) {
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                return false;
            }
            encoder.ensureExternalContext();
            consumed = drainLatestTexture(surfaceTexture, consumed, availableFrameSeq);
        }
        long steppedAudioCursor = 0L;
        for (int f = 0; f < bakeFrames; f++) {
            if (!stepOneFrameFallback(
                    mainHandler, webRef, frameLock, availableFrameSeq,
                    pipeline, ++stepToken, stepMs, stepJsTimeoutMs, stepFrameTimeoutMs,
                    cancelled, errorRef, metrics)) {
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                return false;
            }
            final long tEnc0 = System.nanoTime();
            encoder.ensureExternalContext();
            consumed = drainLatestTexture(surfaceTexture, consumed, availableFrameSeq);
            final long ptsUs = (f * 1_000_000L) / fps;
            encoder.drawExternalFrame(surfaceTexture, ptsUs, null);
            steppedAudioCursor = maybeFeedSteppedAudio(
                    recordedSteppedAudio,
                    audioCapture,
                    encoder,
                    frameAudioPcm,
                    steppedAudioCursor,
                    f,
                    bakeFrames,
                    fps);
            metrics.encodeNs += (System.nanoTime() - tEnc0);
            maybeReportBakeProgress(
                    callback,
                    f,
                    bakeFrames,
                    effectiveWarmupFrames,
                    totalFrames,
                    reportInterval,
                    recordedSteppedAudio);
        }
        metrics.bakeMs = SystemClock.elapsedRealtime() - tBakeStart;
        return true;
    }

    private static boolean runLiveBakeLoop(
            int fps,
            int effectiveWarmupFrames,
            int bakeFrames,
            int totalFrames,
            int reportInterval,
            boolean recordedSteppedAudio,
            boolean includeAudio,
            long targetTotalAudioFrames,
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            Object frameLock,
            AtomicLong availableFrameSeq,
            long consumedFrameSeq,
            Mp4BakeEncoder encoder,
            SurfaceTexture surfaceTexture,
            WebAudioCaptureBuffer audioCapture,
            AtomicBoolean cancelled,
            AtomicReference<String> errorRef,
            SceneWallpaperBaker.ProgressCallback callback,
            BakeMetrics metrics)
            throws IOException, InterruptedException {
        final long framePeriodNs = Math.max(1_000_000L, 1_000_000_000L / fps);
        final long syncGraceMs = Math.max(1L, Math.min(6L, framePeriodNs / 4_000_000L));
        long consumed = consumedFrameSeq;

        final long tWarmupStart = SystemClock.elapsedRealtime();
        long paceOriginNs = System.nanoTime();
        for (int w = 0; w < effectiveWarmupFrames; w++) {
            final long tickTargetNs = paceOriginNs + (long) w * framePeriodNs;
            if (!waitUntilTick(tickTargetNs, cancelled, errorRef)) {
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                return false;
            }
            waitBrieflyForFreshFrame(frameLock, availableFrameSeq, consumed, syncGraceMs, cancelled);
            encoder.ensureExternalContext();
            consumed = drainLatestTexture(surfaceTexture, consumed, availableFrameSeq);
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
        final long tBakeStart = SystemClock.elapsedRealtime();
        metrics.warmupMs = tBakeStart - tWarmupStart;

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
            waitBrieflyForFreshFrame(frameLock, availableFrameSeq, consumed, syncGraceMs, cancelled);
            final long tEnc0 = System.nanoTime();
            encoder.ensureExternalContext();
            consumed = drainLatestTexture(surfaceTexture, consumed, availableFrameSeq);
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
            metrics.encodeNs += (System.nanoTime() - tEnc0);
            final long nowAfter = System.nanoTime();
            if (nowAfter - tickTargetNs > framePeriodNs * 2L) {
                paceOriginNs = nowAfter - (long) f * framePeriodNs;
            }
            maybeReportBakeProgress(
                    callback,
                    f,
                    bakeFrames,
                    effectiveWarmupFrames,
                    totalFrames,
                    reportInterval,
                    (recordedSteppedAudio || liveCapture) && encoder.isAudioEnabled());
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
                    padRemainingAudioSilence(encoder, audioCursor, targetTotalAudioFrames, drainBuf);
                }
            }
        }
        metrics.bakeMs = SystemClock.elapsedRealtime() - tBakeStart;
        return true;
    }

    private static void maybeReportBakeProgress(
            SceneWallpaperBaker.ProgressCallback callback,
            int frameIndex,
            int bakeFrames,
            int effectiveWarmupFrames,
            int totalFrames,
            int reportInterval,
            boolean withAudio) {
        if (callback == null
                || (frameIndex != 0
                && (frameIndex + 1) % reportInterval != 0
                && frameIndex + 1 != bakeFrames)) {
            return;
        }
        callback.onProgress(
                WallpaperBakeState.STATE_BAKING,
                effectiveWarmupFrames + frameIndex + 1,
                totalFrames,
                withAudio
                        ? SceneLocale.trf(
                                "正在录制网页画面与音频 (%d/%d)",
                                "Recording web frames and audio (%d/%d)",
                                frameIndex + 1,
                                bakeFrames)
                        : SceneLocale.trf(
                                "正在录制网页画面 (%d/%d)",
                                "Recording web frames (%d/%d)",
                                frameIndex + 1,
                                bakeFrames));
    }

    private static long maybeFeedSteppedAudio(
            boolean recordedSteppedAudio,
            WebAudioCaptureBuffer audioCapture,
            Mp4BakeEncoder encoder,
            short[] frameAudioPcm,
            long steppedAudioCursor,
            int frameIndex,
            int bakeFrames,
            int fps)
            throws IOException {
        if (!recordedSteppedAudio
                || audioCapture == null
                || !encoder.isAudioEnabled()
                || frameAudioPcm == null) {
            return steppedAudioCursor;
        }
        final long targetSample = Math.round(
                (frameIndex + 1) * (double) WebAudioCaptureBuffer.TARGET_SAMPLE_RATE / (double) fps);
        final boolean lastFrame = (frameIndex + 1 >= bakeFrames);
        if (!shouldFlushSteppedAudio(
                steppedAudioCursor, targetSample, encoder.isMuxerStarted(), lastFrame)) {
            return steppedAudioCursor;
        }
        return drainCapturedAudioToEncoder(
                audioCapture, encoder, steppedAudioCursor, targetSample, frameAudioPcm);
    }

    private static long runBatchedWarmup(
            int batchWarmupFrames,
            int totalWarmupFrames,
            int totalFrames,
            int fps,
            double stepMs,
            long stepJsTimeoutMs,
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            AtomicLong availableFrameSeq,
            long consumedFrameSeq,
            StepPipeline pipeline,
            Mp4BakeEncoder encoder,
            SurfaceTexture surfaceTexture,
            AtomicBoolean cancelled,
            AtomicReference<String> errorRef,
            SceneWallpaperBaker.ProgressCallback callback) {
        pipeline.resetForWarmup();
        int batchSize = Math.min(15, Math.max(4, fps / 4));
        int done = 0;
        int token = 0;
        long consumed = consumedFrameSeq;

        while (done < batchWarmupFrames) {
            if (cancelled.get() || Thread.currentThread().isInterrupted() || errorRef.get() != null) {
                return consumed;
            }
            final int chunk = Math.min(batchWarmupFrames - done, batchSize);
            final boolean isLastBatch = (done + chunk >= batchWarmupFrames);
            final int batchToken = ++token;
            final long batchStartMs = SystemClock.elapsedRealtime();

            final String script = String.format(
                    Locale.US,
                    "window.__mirageBakeWarmupBatch&&window.__mirageBakeWarmupBatch(%.4f,%d,%d,%s)",
                    stepMs,
                    chunk,
                    batchToken,
                    isLastBatch ? "true" : "false");
            mainHandler.post(() -> {
                final WebWallpaperView wv = webRef.get();
                if (wv != null) {
                    wv.evaluateBakeJs(script, null);
                } else {
                    pipeline.onJsStepDone(batchToken, true, cancelled, errorRef);
                }
            });

            final long perChunkMs = stepJsTimeoutMs > STEP_JS_TIMEOUT_MS ? 1_000L : 600L;
            final long jsTimeoutMs = Math.max(stepJsTimeoutMs, chunk * perChunkMs);
            final TokenWaitResult waitResult =
                    pipeline.waitForToken(batchToken, jsTimeoutMs, cancelled, errorRef);
            if (waitResult == null) {
                return consumed;
            }
            if (waitResult.timedOut) {
                errorRef.compareAndSet(null, SceneLocale.tr(
                        "网页壁纸预热超时，已中止烘焙",
                        "Web wallpaper warmup timed out; bake aborted"));
                return consumed;
            }

            final long batchElapsedMs = SystemClock.elapsedRealtime() - batchStartMs;
            batchSize = nextWarmupBatchSize(batchSize, batchElapsedMs);

            encoder.ensureExternalContext();
            consumed = drainLatestTexture(surfaceTexture, consumed, availableFrameSeq);

            done += chunk;
            if (callback != null) {
                callback.onProgress(
                        WallpaperBakeState.STATE_WARMUP,
                        done,
                        totalFrames,
                        SceneLocale.trf(
                                "正在预热网页画面 (%d/%d)",
                                "Warming up web frames (%d/%d)",
                                done,
                                totalWarmupFrames));
            }
        }
        return consumed;
    }

    /**
     * Drains all currently queued buffers in {@link SurfaceTexture}'s BufferQueue until the
     * frame timestamp stops advancing, guaranteeing no stale pre-bake buffers remain queued.
     */
    private static void drainQueueCompletely(SurfaceTexture surfaceTexture) {
        if (surfaceTexture == null) {
            return;
        }
        long prevTs = surfaceTexture.getTimestamp();
        for (int i = 0; i < 8; i++) {
            try {
                surfaceTexture.updateTexImage();
            } catch (RuntimeException e) {
                Log.w(TAG, "WebWallpaperBaker drainQueueCompletely failed: " + e.getMessage());
                return;
            }
            final long nextTs = surfaceTexture.getTimestamp();
            if (i > 0 && nextTs == prevTs) {
                return;
            }
            prevTs = nextTs;
        }
    }

    private static boolean waitForNextSurfaceFrame(
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            Object frameLock,
            AtomicLong availableFrameSeq,
            long minExpectedSeq,
            long stepFrameTimeoutMs,
            AtomicBoolean cancelled,
            AtomicReference<String> errorRef,
            BakeMetrics metrics) {
        boolean nudged = false;
        boolean frameTimedOut = false;
        final long frameDeadline = SystemClock.elapsedRealtime() + stepFrameTimeoutMs;
        while (availableFrameSeq.get() <= minExpectedSeq) {
            if (cancelled.get() || Thread.currentThread().isInterrupted() || errorRef.get() != null) {
                return false;
            }
            final long remain = frameDeadline - SystemClock.elapsedRealtime();
            if (remain <= 0L) {
                frameTimedOut = true;
                break;
            }
            if (!nudged && (stepFrameTimeoutMs - remain) >= STEP_FRAME_NUDGE_MS) {
                nudged = true;
                if (metrics != null) {
                    metrics.frameNudges++;
                }
                mainHandler.post(() -> {
                    final WebWallpaperView wv = webRef.get();
                    if (wv != null) {
                        wv.triggerInvalidate();
                    }
                });
            }
            synchronized (frameLock) {
                if (availableFrameSeq.get() <= minExpectedSeq) {
                    try {
                        frameLock.wait(Math.min(STEP_FRAME_NUDGE_MS, remain));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
        }
        if (frameTimedOut && metrics != null) {
            metrics.frameTimeouts++;
        }
        return !cancelled.get() && errorRef.get() == null;
    }

    private static long consumeOnePipelineFrame(
            SurfaceTexture surfaceTexture,
            long consumedSeq,
            AtomicLong availableSeq,
            int pendingDirtyCount) {
        final long latest = availableSeq.get();
        final int updates = computePipelineTexUpdates(latest, consumedSeq, pendingDirtyCount);
        if (updates <= 0) {
            return consumedSeq;
        }
        long seq = consumedSeq;
        for (int i = 0; i < updates; i++) {
            try {
                surfaceTexture.updateTexImage();
                seq = Math.min(latest, seq + 1L);
            } catch (RuntimeException e) {
                Log.w(TAG, "WebWallpaperBaker updateTexImage failed: " + e.getMessage());
                return seq;
            }
        }
        return seq;
    }

    private static boolean stepOneFrameFallback(
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            Object frameLock,
            AtomicLong availableFrameSeq,
            StepPipeline pipeline,
            int token,
            double stepMs,
            long stepJsTimeoutMs,
            long stepFrameTimeoutMs,
            AtomicBoolean cancelled,
            AtomicReference<String> errorRef,
            BakeMetrics metrics) {
        final long tStartNs = System.nanoTime();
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
                pipeline.onJsStepDone(token, true, cancelled, errorRef);
            }
        });

        final TokenWaitResult waitRes = pipeline.waitForToken(
                token, stepJsTimeoutMs, cancelled, errorRef);
        if (waitRes == null) {
            return false;
        }
        final boolean jsTimedOut = waitRes.timedOut;
        final boolean isDirty = waitRes.dirty;
        final long tAfterJsNs = System.nanoTime();
        if (metrics != null) {
            metrics.stepCount++;
            metrics.jsWaitNs += (tAfterJsNs - tStartNs);
            if (jsTimedOut) {
                metrics.jsTimeouts++;
            }
        }

        if (cancelled.get() || Thread.currentThread().isInterrupted() || errorRef.get() != null) {
            return false;
        }
        if (!isDirty) {
            if (metrics != null) {
                metrics.staticReuseSteps++;
            }
            return true;
        }
        if (metrics != null) {
            metrics.dirtySteps++;
        }
        final boolean ok = waitForNextSurfaceFrame(
                mainHandler,
                webRef,
                frameLock,
                availableFrameSeq,
                seqBefore,
                stepFrameTimeoutMs,
                cancelled,
                errorRef,
                metrics);
        if (metrics != null) {
            metrics.frameWaitNs += (System.nanoTime() - tAfterJsNs);
        }
        return ok;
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

    private static int probeAudioState(Handler mainHandler, AtomicReference<WebWallpaperView> webRef) {
        final String raw = evalSync(
                mainHandler,
                webRef,
                "window.__mirageBakeAudioProbeState?window.__mirageBakeAudioProbeState():"
                        + "(window.__mirageBakeHasAudioSources&&window.__mirageBakeHasAudioSources()?2:0)",
                500L);
        if (raw == null || raw.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return "true".equalsIgnoreCase(raw.trim()) ? 2 : 0;
        }
    }

    private static long drainLatestTexture(
            SurfaceTexture surfaceTexture, long consumedSeq, AtomicLong availableSeq) {
        final long latest = availableSeq.get();
        if (latest <= consumedSeq && consumedSeq > 0L) {
            return consumedSeq;
        }
        final int steps = (int) Math.min(8L, Math.max(1L, latest - consumedSeq));
        long seq = consumedSeq;
        for (int i = 0; i < steps; i++) {
            try {
                surfaceTexture.updateTexImage();
                seq = Math.min(latest, seq + 1L);
            } catch (RuntimeException e) {
                Log.w(TAG, "WebWallpaperBaker updateTexImage failed: " + e.getMessage());
                return seq;
            }
        }
        return Math.max(seq, latest - 8L);
    }

    private static AudioPrepResult probeAndPrepareAudio(
            WallpaperBakeConfig config,
            boolean lowCompute,
            float vdRefreshRate,
            long settleStartMs,
            long settleStartSeq,
            Handler mainHandler,
            AtomicReference<WebWallpaperView> webRef,
            Object frameLock,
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
        boolean throttleEnabled = false;
        boolean captureArmed = false;
        try {
            final long warmupMs = config.getWarmupSeconds() * 1000L;
            final long probeStartMs = SystemClock.elapsedRealtime();
            long lastSourcePollMs = 0L;
            long lastProgressMs = 0L;
            int audioState = probeAudioState(mainHandler, webRef);
            final WebWallpaperView wvInit = webRef.get();
            boolean sawAudioCandidate = audioState >= 1
                    || (wvInit != null && wvInit.hasServedAudioAsset());

            // Fast-skip silent wallpapers that have no <audio>, <video>, AudioContext, or served audio asset.
            if (audioState == 0 && !sawAudioCandidate) {
                final long graceDeadline = probeStartMs + SILENT_AUDIO_GRACE_MS;
                while (true) {
                    if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                        return new AudioPrepResult(consumedFrameSeq, AudioPrepMode.NONE, false, true, 0.0);
                    }
                    if (errorRef.get() != null) {
                        throw new IOException(errorRef.get());
                    }
                    final long remainMs = graceDeadline - SystemClock.elapsedRealtime();
                    if (remainMs <= 0L) {
                        break;
                    }
                    if (availableFrameSeq.get() > consumedFrameSeq) {
                        encoder.ensureExternalContext();
                        consumedFrameSeq = drainLatestTexture(
                                surfaceTexture, consumedFrameSeq, availableFrameSeq);
                    } else {
                        waitBrieflyForFreshFrame(
                                frameLock, availableFrameSeq, consumedFrameSeq, Math.min(16L, remainMs), cancelled);
                    }
                }
                audioState = probeAudioState(mainHandler, webRef);
                final WebWallpaperView wvAfter = webRef.get();
                sawAudioCandidate = audioState >= 1
                        || (wvAfter != null && wvAfter.hasServedAudioAsset());
                if (audioState == 0 && !sawAudioCandidate) {
                    return new AudioPrepResult(consumedFrameSeq, AudioPrepMode.NONE, false, false, 0.0);
                }
            }

            // Wait for audio candidate activation and/or warmup while observing live render FPS.
            final long obsStartMs = settleStartMs;
            final long obsStartSeq = settleStartSeq;
            final long probeLimitMs = Math.max(AUDIO_CANDIDATE_PROBE_MS, warmupMs);
            final long liveObserveTargetMs = Math.max(warmupMs, LIVE_FPS_OBSERVE_MIN_MS);

            while (true) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    return new AudioPrepResult(consumedFrameSeq, AudioPrepMode.NONE, false, true, 0.0);
                }
                if (errorRef.get() != null) {
                    throw new IOException(errorRef.get());
                }
                final long nowMs = SystemClock.elapsedRealtime();
                final long elapsedMs = nowMs - probeStartMs;

                if (availableFrameSeq.get() > consumedFrameSeq) {
                    encoder.ensureExternalContext();
                    consumedFrameSeq = drainLatestTexture(
                            surfaceTexture, consumedFrameSeq, availableFrameSeq);
                }
                if (audioState < 2 && (lastSourcePollMs == 0L || nowMs - lastSourcePollMs >= 100L)) {
                    audioState = probeAudioState(mainHandler, webRef);
                    lastSourcePollMs = SystemClock.elapsedRealtime();
                }

                if (audioState >= 2 && (nowMs - obsStartMs) >= liveObserveTargetMs) {
                    break;
                }
                if (audioState < 2 && elapsedMs >= AUDIO_CANDIDATE_PROBE_MS) {
                    break;
                }
                if (elapsedMs >= probeLimitMs) {
                    break;
                }
                if (warmupMs > 0L && callback != null && nowMs - lastProgressMs >= 250L) {
                    final int pct = (int) Math.min(
                            100L, Math.max(0L, ((nowMs - obsStartMs) * 100L) / Math.max(1L, warmupMs)));
                    callback.onProgress(
                            WallpaperBakeState.STATE_PREPARING,
                            pct,
                            100,
                            SceneLocale.tr("正在预热网页音频…", "Warming up web audio…"));
                    lastProgressMs = nowMs;
                }
                waitBrieflyForFreshFrame(frameLock, availableFrameSeq, consumedFrameSeq, 16L, cancelled);
            }

            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                return new AudioPrepResult(consumedFrameSeq, AudioPrepMode.NONE, false, true, 0.0);
            }
            if (audioState < 2) {
                audioState = probeAudioState(mainHandler, webRef);
            }
            if (audioState < 2) {
                return new AudioPrepResult(consumedFrameSeq, AudioPrepMode.NONE, false, false, 0.0);
            }

            final long obsElapsedMs = Math.max(1L, SystemClock.elapsedRealtime() - obsStartMs);
            final long obsFrames = Math.max(0L, availableFrameSeq.get() - obsStartSeq);
            final double measuredFps = (obsFrames * 1000.0) / (double) obsElapsedMs;
            final boolean warmupCompleted = obsElapsedMs >= warmupMs;

            // If live rendering sustains target FPS, record video + audio together in one synced pass.
            if (canSustainRealtimeAv(config.getFps(), vdRefreshRate, measuredFps)) {
                return new AudioPrepResult(
                        consumedFrameSeq,
                        AudioPrepMode.LIVE_SINGLE_PASS,
                        warmupCompleted,
                        false,
                        measuredFps);
            }

            // Heavy wallpaper: throttle rendering during real-time audio pass, then bake video in stepped mode.
            final int audioThrottleFps = resolveAudioThrottleFps(lowCompute);
            final long pass1DrainIntervalMs =
                    lowCompute ? LOW_COMPUTE_PASS1_DRAIN_INTERVAL_MS : PASS1_DRAIN_INTERVAL_MS;
            evalSync(
                    mainHandler,
                    webRef,
                    "window.__mirageBakeSetAudioThrottle&&window.__mirageBakeSetAudioThrottle(true,"
                            + audioThrottleFps + ")",
                    1_000L);
            throttleEnabled = true;

            audioCapture.resetAndArm(System.nanoTime());
            captureArmed = true;
            evalSync(
                    mainHandler,
                    webRef,
                    "window.__mirageBakeSetAudioCapture&&window.__mirageBakeSetAudioCapture(true)",
                    1_000L);
            final long maxRecMs = (long) config.getDurationSeconds() * 1000L + 400L;
            final long recStartMs = SystemClock.elapsedRealtime();
            long lastDrainMs = recStartMs;
            lastProgressMs = 0L;

            while (true) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    return new AudioPrepResult(consumedFrameSeq, AudioPrepMode.NONE, false, true, measuredFps);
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
                if (nowMs - lastDrainMs >= pass1DrainIntervalMs) {
                    if (availableFrameSeq.get() > consumedFrameSeq) {
                        encoder.ensureExternalContext();
                        consumedFrameSeq = drainLatestTexture(
                                surfaceTexture, consumedFrameSeq, availableFrameSeq);
                    }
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
                            + "window.__mirageBakeSetAudioThrottle"
                            + "&&window.__mirageBakeSetAudioThrottle(false);",
                    1_000L);
            throttleEnabled = false;
            captureArmed = false;
            audioCapture.disarm();
            final boolean recorded =
                    audioCapture.getTotalFramesWritten() > 0L && audioCapture.hasNonSilentAudio();
            return new AudioPrepResult(
                    consumedFrameSeq,
                    recorded ? AudioPrepMode.PRE_RECORDED_STEPPED : AudioPrepMode.NONE,
                    recorded,
                    false,
                    measuredFps);
        } finally {
            if (captureArmed) {
                audioCapture.disarm();
            }
            if ((captureArmed || throttleEnabled)
                    && !cancelled.get()
                    && !Thread.currentThread().isInterrupted()
                    && errorRef.get() == null) {
                final StringBuilder cleanupJs = new StringBuilder();
                if (captureArmed) {
                    cleanupJs.append(
                            "window.__mirageBakeSetAudioCapture"
                                    + "&&window.__mirageBakeSetAudioCapture(false);");
                }
                if (throttleEnabled) {
                    cleanupJs.append(
                            "window.__mirageBakeSetAudioThrottle"
                                    + "&&window.__mirageBakeSetAudioThrottle(false);");
                }
                evalSync(mainHandler, webRef, cleanupJs.toString(), 500L);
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
