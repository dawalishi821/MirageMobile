package cn.mirage.scene;

import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hardware-accelerated {@link MediaPlayer} -> {@link SurfaceTexture} -> GLES20 renderer targeting
 * any Android {@link Surface} (fullscreen preview or {@code WallpaperService.Engine}).
 */
final class VideoWallpaperRenderer {
    interface ErrorListener {
        void onVideoError(String reason);
    }

    interface ViewportSampler {
        boolean sampleViewport(long nowNanos, float[] outZoomXY);

        default void onAnimationSettled() {}
    }

    private static final String TAG = "MirageScene";
    private static final long   SYNC_TIMEOUT_MS = 1500L;
    private static final long   STARTUP_WATCHDOG_MS = 5000L;
    private static final long   SW_STARTUP_WATCHDOG_MS = 12_000L;
    private static final long   WATCHDOG_INTERVAL_MS = 3500L;
    private static final int    WATCHDOG_MAX_MISSED_TICKS = 2;
    private static final ThreadPoolExecutor MEDIA_CLEANUP_EXECUTOR = createCleanupExecutor();

    static long computeAnimNextDelayMs(long frameDurationNs, float targetHz) {
        final float safeHz = (Float.isFinite(targetHz) && targetHz >= 30.0f)
                ? Math.min(targetHz, SceneConfig.MAX_FPS)
                : 60.0f;
        final long minIntervalNs = Math.round(1_000_000_000.0 / safeHz);
        final long remainingNs = minIntervalNs - Math.max(0L, frameDurationNs);
        return remainingNs <= 1_500_000L ? 0L : (remainingNs / 1_000_000L);
    }

    static boolean shouldFallbackFromThrottledChoreographer(long choreoDeltaNs, float targetHz) {
        final float safeHz = Float.isFinite(targetHz) ? targetHz : 60.0f;
        if (safeHz < 55.0f || choreoDeltaNs <= 0L) {
            return false;
        }
        // Threshold (~42.5 fps) separates OEM 30fps background Choreographer throttling from 60-144Hz VSync.
        return choreoDeltaNs > 23_500_000L;
    }

    static long computeNextPresentSampleNs(long prevSampleNs, long nowNs, long periodNs) {
        final long safePeriod = Math.max(4_000_000L, Math.min(20_000_000L, periodNs));
        if (prevSampleNs <= 0L) {
            return nowNs;
        }
        final long nextStep = prevSampleNs + safePeriod;
        if (nowNs >= nextStep) {
            return nowNs;
        }
        final long maxLead = nowNs + 2L * safePeriod;
        if (nextStep <= maxLead) {
            return nextStep;
        }
        return prevSampleNs + Math.max(1_000_000L, safePeriod / 4L);
    }

    static boolean isSwapIntervalNonBlocking(long swapElapsedNs, long frameDeltaNs) {
        return swapElapsedNs >= 0L
                && swapElapsedNs < 1_500_000L
                && frameDeltaNs > 0L
                && frameDeltaNs < 3_500_000L;
    }

    private static ThreadPoolExecutor createCleanupExecutor() {
        final AtomicInteger seq = new AtomicInteger(1);
        final ThreadPoolExecutor exec = new ThreadPoolExecutor(
                4,
                4,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    final Thread t = new Thread(r, "MirageVideoMediaCleanup-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static final String VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform vec2 uScale;
            uniform vec2 uOffset;
            uniform float uFlipX;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
              vec2 pos = vec2(aPosition.x * uFlipX, aPosition.y);
              gl_Position = vec4(pos * uScale + uOffset, 0.0, 1.0);
              vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vTexCoord;
            void main() {
              gl_FragColor = texture2D(uTexture, vTexCoord);
            }
            """;

    private static final String FRAGMENT_SHADER_CC_LINEAR = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            uniform vec4 uColorParams;
            varying vec2 vTexCoord;
            void main() {
              vec4 albedo = texture2D(uTexture, vTexCoord);
              vec3 c = clamp(mix(vec3(0.5), albedo.rgb, uColorParams.y), 0.0, 1.0);
              float v = max(c.r, max(c.g, c.b));
              float scale = (v > 1e-3) ? (min(v * uColorParams.x, 1.0) / v) : 0.0;
              gl_FragColor = vec4(c * scale, albedo.a);
            }
            """;

    private static final String FRAGMENT_SHADER_CC = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexture;
            uniform vec4 uColorParams;
            varying vec2 vTexCoord;
            vec3 hsv2rgb(vec3 c) {
              vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
              vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
              return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
            }
            vec3 rgb2hsv(vec3 c) {
              vec4 P = (c.g < c.b) ? vec4(c.bg, -1.0, 2.0 / 3.0) : vec4(c.gb, 0.0, -1.0 / 3.0);
              vec4 Q = (c.r < P.x) ? vec4(P.xyw, c.r) : vec4(c.r, P.yzx);
              float C = Q.x - min(Q.w, Q.y);
              float H = (C > 1e-5) ? abs((Q.w - Q.y) / (6.0 * C) + Q.z) : 0.0;
              float V = Q.x;
              float S = (V > 1e-5) ? (C / V) : 0.0;
              return vec3(H, S, V);
            }
            void main() {
              vec4 albedo = texture2D(uTexture, vTexCoord);
              albedo.rgb = clamp(mix(vec3(0.5), albedo.rgb, uColorParams.y), 0.0, 1.0);
              vec3 hsv = rgb2hsv(albedo.rgb);
              hsv.z = clamp(hsv.z * uColorParams.x, 0.0, 1.0);
              hsv.y = clamp(hsv.y * uColorParams.z, 0.0, 1.0);
              hsv.x = fract(hsv.x + uColorParams.w);
              albedo.rgb = hsv2rgb(hsv);
              gl_FragColor = albedo;
            }
            """;

    private static final class GlProgram {
        final int id;
        final int aPositionLoc;
        final int aTexCoordLoc;
        final int uScaleLoc;
        final int uOffsetLoc;
        final int uFlipXLoc;
        final int uTexMatrixLoc;
        final int uTextureLoc;
        final int uColorParamsLoc;

        GlProgram(int id, boolean hasColorParams) {
            this.id = id;
            this.aPositionLoc = GLES20.glGetAttribLocation(id, "aPosition");
            this.aTexCoordLoc = GLES20.glGetAttribLocation(id, "aTexCoord");
            this.uScaleLoc = GLES20.glGetUniformLocation(id, "uScale");
            this.uOffsetLoc = GLES20.glGetUniformLocation(id, "uOffset");
            this.uFlipXLoc = GLES20.glGetUniformLocation(id, "uFlipX");
            this.uTexMatrixLoc = GLES20.glGetUniformLocation(id, "uTexMatrix");
            this.uTextureLoc = GLES20.glGetUniformLocation(id, "uTexture");
            this.uColorParamsLoc = hasColorParams ? GLES20.glGetUniformLocation(id, "uColorParams") : -1;
        }
    }

    private static final float[] QUAD_POSITIONS = {
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f
    };

    private static final float[] QUAD_TEXCOORDS = {
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f
    };

    private final Handler       mainHandler = new Handler(Looper.getMainLooper());
    private final HandlerThread glThread;
    private final Handler       glHandler;
    private final float[]       texMatrix   = new float[16];

    private volatile ErrorListener errorListener;
    private volatile ViewportSampler viewportSampler;
    private volatile float animationTargetHz = 60.0f;
    private final    AtomicBoolean released           = new AtomicBoolean(false);
    private volatile boolean       fatalError         = false;
    private final    AtomicInteger surfaceGeneration  = new AtomicInteger(0);
    private volatile boolean       emittingAudioTrack = false;
    private final    Object        positionLock       = new Object();
    private          float         pendingZoom        = PreviewViewportMath.MIN_ZOOM;
    private          float         pendingPositionX   = 0.5f;
    private          float         pendingPositionY   = 0.5f;
    private final    AtomicBoolean positionDrawPending = new AtomicBoolean(false);
    private final    AtomicBoolean animStartPosted     = new AtomicBoolean(false);
    private volatile float         contentAspect      = 0.0f;
    /** Decoder-driven presentation cap in frames per second; {@code 0} disables throttling. */
    private volatile int           maxFps             = 0;

    // Accessed strictly on glThread:
    private EGLDisplay     eglDisplay     = EGL14.EGL_NO_DISPLAY;
    private EGLConfig      eglConfig      = null;
    private EGLContext     eglContext     = EGL14.EGL_NO_CONTEXT;
    private EGLSurface     eglSurface     = EGL14.EGL_NO_SURFACE;
    private EGLSurface     pbufferSurface = EGL14.EGL_NO_SURFACE;
    private boolean        eglSurfaceCurrent = false;
    private boolean        animLoopRunning   = false;
    private Choreographer  glChoreographer   = null;
    private boolean        singlePositionVsyncScheduled = false;
    private boolean        unpacedSwapSticky            = false;
    private boolean        animUseTimedPacing           = false;
    private int            animUnpacedSwapStreak        = 0;
    private long           animVirtualSampleNs          = 0L;
    private long           animLastSwapEndNs            = 0L;
    private long           measuredVsyncPeriodNs        = 0L;
    private long           animStatsStartNs             = 0L;
    private int            animStatsFrames              = 0;
    private long           lastSwapEndNs     = 0L;
    private final float[] sampledViewportScratch = new float[3];
    private final float[] transformScratch = new float[4];
    private GlProgram baseProgram = null;
    private GlProgram colorLinearProgram = null;
    private boolean colorLinearProgramFailed = false;
    private GlProgram colorProgram = null;
    private boolean colorProgramFailed = false;
    private int            oesTextureId   = 0;
    private FloatBuffer    posBuffer;
    private FloatBuffer    texBuffer;
    private SurfaceTexture surfaceTexture;
    private Surface        decoderSurface;
    private MediaPlayer    player;
    private SeamlessVideoLooper seamlessLooper;

    private Surface targetSurface;
    private int     surfaceWidth;
    private int     surfaceHeight;
    private int     videoWidth;
    private int     videoHeight;
    private String  sourcePath = "";
    private long    sourceOffset;
    private long    sourceLength;
    private String  loadedPath = "";
    private long    loadedOffset = -1L;
    private long    loadedLength = -1L;
    private int     fillMode     = SceneConfig.DEFAULT_FILL_MODE;
    private float   zoom         = PreviewViewportMath.MIN_ZOOM;
    private float   positionX    = 0.5f;
    private float   positionY    = 0.5f;
    private boolean muted        = SceneConfig.DEFAULT_MUTED;
    private float   volume       = SceneConfig.DEFAULT_VOLUME;
    private float   playbackSpeed    = VideoWallpaperState.DEFAULT_PLAYBACK_SPEED;
    private boolean flipHorizontal   = false;
    private boolean pixelArtFilter   = false;
    private float   brightness       = 1.0f;
    private float   contrast         = 1.0f;
    private float   saturation       = 1.0f;
    private float   hueShift         = 0.0f;
    private boolean paused       = false;
    private boolean prepared     = false;
    private boolean hasAudioTrack = false;
    private boolean audioTrackKnown = false;
    private boolean seamlessLoopEnabled = false;
    private boolean seamlessBlacklisted = false;
    private boolean softwareVideoRequired = false;
    private String  softwareProbePath = "";
    private long    softwareProbeOffset = -1L;
    private long    softwareProbeLength = -1L;
    private boolean framePending = false;
    private boolean hasFrame     = false;
    private long    startNanos   = 0L;
    private boolean firstLogged  = false;
    private final boolean manageSurfaceFrameRate;
    private final FramePacer framePacer = new FramePacer();
    private Surface lastVotedSurface = null;
    private int     lastVotedSurfaceFps = -1;
    private volatile boolean surfaceDetaching = false;
    private long    drawnFrameCount = 0L;
    private long    watchdogLastFrameCount = -1L;
    private int     watchdogStallTicks = 0;
    private boolean watchdogArmed = false;
    private boolean startupWatchdogArmed = false;
    private final Runnable applyPendingPositionOnGl = this::applyPendingPositionOnGlTask;
    private final Runnable startAnimLoopOnGl = this::startAnimLoopOnGlTask;
    private final Runnable animTickRunnable = this::onAnimTickOnGl;
    private final Runnable watchdogRunnable = this::onWatchdogTickOnGl;
    private final Runnable startupWatchdogRunnable = this::onStartupWatchdogTimeoutOnGl;
    private final Choreographer.FrameCallback singleViewportVsyncCallback =
            this::onSingleViewportVsyncFrame;

    private Choreographer ensureGlChoreographerOnGl() {
        if (glChoreographer == null && !released.get()) {
            try {
                glChoreographer = Choreographer.getInstance();
            } catch (RuntimeException e) {
                Log.w(TAG, "GL Choreographer unavailable, using Handler VSync loop: "
                        + e.getMessage());
                glChoreographer = null;
            }
        }
        return glChoreographer;
    }

    private void clearGlChoreographerCallbacksOnGl() {
        if (glChoreographer != null) {
            glChoreographer.removeFrameCallback(singleViewportVsyncCallback);
        }
        if (singlePositionVsyncScheduled) {
            singlePositionVsyncScheduled = false;
            positionDrawPending.set(false);
        }
    }

    private void applyPendingPositionOnGlTask() {
        positionDrawPending.set(false);
        if (animLoopRunning || singlePositionVsyncScheduled) {
            return;
        }
        final float nz;
        final float nx;
        final float ny;
        synchronized (positionLock) {
            nz = pendingZoom;
            nx = pendingPositionX;
            ny = pendingPositionY;
        }
        if (Float.compare(this.zoom, nz) == 0
                && Float.compare(this.positionX, nx) == 0
                && Float.compare(this.positionY, ny) == 0) {
            return;
        }
        final float safeHz = (Float.isFinite(animationTargetHz) && animationTargetHz >= 30.0f)
                ? Math.min(animationTargetHz, SceneConfig.MAX_FPS)
                : 60.0f;
        final long minIntervalNs = Math.round(1_000_000_000.0 / Math.max(60.0f, safeHz));
        final long sinceSwapNs = System.nanoTime() - lastSwapEndNs;
        if (lastSwapEndNs > 0L && sinceSwapNs >= 0L && sinceSwapNs < (minIntervalNs / 2L)) {
            final Choreographer choreo = ensureGlChoreographerOnGl();
            if (choreo != null) {
                choreo.removeFrameCallback(singleViewportVsyncCallback);
                choreo.postFrameCallback(singleViewportVsyncCallback);
                singlePositionVsyncScheduled = true;
                return;
            }
            glHandler.removeCallbacks(applyPendingPositionOnGl);
            final long delayMs = Math.max(1L, ((minIntervalNs / 2L) - sinceSwapNs) / 1_000_000L);
            glHandler.postDelayed(applyPendingPositionOnGl, delayMs);
            return;
        }
        this.zoom = nz;
        this.positionX = nx;
        this.positionY = ny;
        if (hasFrame) {
            drawFrameOnGl(false, true);
        }
    }

    private void onSingleViewportVsyncFrame(long frameTimeNanos) {
        singlePositionVsyncScheduled = false;
        if (animLoopRunning
                || released.get()
                || surfaceDetaching
                || targetSurface == null
                || eglSurface == EGL14.EGL_NO_SURFACE
                || surfaceWidth <= 0
                || surfaceHeight <= 0) {
            positionDrawPending.set(false);
            return;
        }
        positionDrawPending.set(false);
        final float nz;
        final float nx;
        final float ny;
        synchronized (positionLock) {
            nz = pendingZoom;
            nx = pendingPositionX;
            ny = pendingPositionY;
        }
        if (Float.compare(this.zoom, nz) == 0
                && Float.compare(this.positionX, nx) == 0
                && Float.compare(this.positionY, ny) == 0) {
            return;
        }
        this.zoom = nz;
        this.positionX = nx;
        this.positionY = ny;
        if (hasFrame) {
            drawFrameOnGl(false, true);
        }
    }

    private void startAnimLoopOnGlTask() {
        animStartPosted.set(false);
        if (animLoopRunning) {
            return;
        }
        final ViewportSampler sampler = viewportSampler;
        if (sampler == null
                || released.get()
                || paused
                || surfaceDetaching
                || targetSurface == null
                || eglSurface == EGL14.EGL_NO_SURFACE
                || surfaceWidth <= 0
                || surfaceHeight <= 0) {
            if (sampler != null && !released.get()) {
                mainHandler.post(sampler::onAnimationSettled);
            }
            return;
        }
        clearGlChoreographerCallbacksOnGl();
        positionDrawPending.set(false);
        animLoopRunning = true;
        animUseTimedPacing = unpacedSwapSticky;
        animUnpacedSwapStreak = 0;
        animVirtualSampleNs = 0L;
        animLastSwapEndNs = 0L;
        animStatsStartNs = System.nanoTime();
        animStatsFrames = 0;
        stepAnimFrameOnGl(animStatsStartNs);
    }

    private void onAnimTickOnGl() {
        if (!animLoopRunning) {
            return;
        }
        stepAnimFrameOnGl(System.nanoTime());
    }

    private void stepAnimFrameOnGl(long nowNs) {
        if (!animLoopRunning) {
            return;
        }
        final ViewportSampler sampler = viewportSampler;
        if (sampler == null
                || released.get()
                || paused
                || surfaceDetaching
                || targetSurface == null
                || eglSurface == EGL14.EGL_NO_SURFACE
                || surfaceWidth <= 0
                || surfaceHeight <= 0) {
            stopAnimLoopOnGl(true);
            return;
        }
        final boolean canDrawFrame = hasFrame || framePending;
        final long sampleTimeNs;
        if (animUseTimedPacing || !canDrawFrame) {
            sampleTimeNs = nowNs;
            if (animUseTimedPacing) {
                animVirtualSampleNs = sampleTimeNs;
            }
        } else {
            final float safeHz = (Float.isFinite(animationTargetHz) && animationTargetHz >= 60.0f)
                    ? Math.min(animationTargetHz, SceneConfig.MAX_FPS)
                    : 60.0f;
            final long periodNs = measuredVsyncPeriodNs > 0L
                    ? measuredVsyncPeriodNs
                    : Math.round(1_000_000_000.0 / safeHz);
            sampleTimeNs = computeNextPresentSampleNs(animVirtualSampleNs, nowNs, periodNs);
            animVirtualSampleNs = sampleTimeNs;
        }
        final boolean stillAnimating = sampler.sampleViewport(sampleTimeNs, sampledViewportScratch);
        final float nextZoom = PreviewViewportMath.clampZoom(sampledViewportScratch[0]);
        final float nextPanX = PreviewViewportMath.clampUnit(sampledViewportScratch[1]);
        final float nextPanY = PreviewViewportMath.clampUnit(sampledViewportScratch[2]);
        synchronized (positionLock) {
            pendingZoom = nextZoom;
            pendingPositionX = nextPanX;
            pendingPositionY = nextPanY;
        }
        if (canDrawFrame) {
            final long swapStartNs = System.nanoTime();
            drawFrameOnGl(false, false);
            final long swapEndNs = System.nanoTime();
            animStatsFrames++;
            if (!animUseTimedPacing && animLoopRunning) {
                if (animLastSwapEndNs > 0L) {
                    final long frameDeltaNs = swapEndNs - animLastSwapEndNs;
                    final long swapElapsedNs = swapEndNs - swapStartNs;
                    if (isSwapIntervalNonBlocking(swapElapsedNs, frameDeltaNs)) {
                        animUnpacedSwapStreak++;
                        if (animUnpacedSwapStreak >= 6) {
                            unpacedSwapSticky = true;
                            animUseTimedPacing = true;
                            Log.i(TAG,
                                    "Non-blocking eglSwapBuffers detected; switching animation loop to timed Handler "
                                    + "pacing");
                        }
                    } else {
                        animUnpacedSwapStreak = 0;
                        if (frameDeltaNs >= 4_000_000L && frameDeltaNs <= 25_000_000L) {
                            measuredVsyncPeriodNs = (measuredVsyncPeriodNs <= 0L)
                                    ? frameDeltaNs
                                    : ((measuredVsyncPeriodNs * 3L + frameDeltaNs) / 4L);
                        }
                    }
                }
                animLastSwapEndNs = swapEndNs;
            }
        }
        if (!animLoopRunning
                || released.get()
                || paused
                || surfaceDetaching
                || eglSurface == EGL14.EGL_NO_SURFACE) {
            stopAnimLoopOnGl(true);
            return;
        }
        if (!stillAnimating) {
            stopAnimLoopOnGl(true);
            if (framePending && !paused) {
                drawFrameOnGl(true, false);
            }
            return;
        }
        final long frameWorkNs = Math.max(0L, System.nanoTime() - nowNs);
        scheduleNextAnimStepOnGl(frameWorkNs, canDrawFrame);
    }

    private void scheduleNextAnimStepOnGl(long frameWorkNs, boolean canDrawFrame) {
        glHandler.removeCallbacks(animTickRunnable);
        final boolean posted;
        if (animUseTimedPacing || !canDrawFrame) {
            final long delayMs = computeAnimNextDelayMs(frameWorkNs, animationTargetHz);
            posted = delayMs > 0L
                    ? glHandler.postDelayed(animTickRunnable, delayMs)
                    : glHandler.post(animTickRunnable);
        } else {
            posted = glHandler.post(animTickRunnable);
        }
        if (!posted) {
            stopAnimLoopOnGl(true);
        }
    }

    private void stopAnimLoopOnGl(boolean notifySettled) {
        final boolean wasRunning = animLoopRunning;
        final boolean usedTimed = animUseTimedPacing;
        final int frames = animStatsFrames;
        final long startNs = animStatsStartNs;
        final long vsyncNs = measuredVsyncPeriodNs;
        animLoopRunning = false;
        animUseTimedPacing = false;
        animUnpacedSwapStreak = 0;
        animVirtualSampleNs = 0L;
        animLastSwapEndNs = 0L;
        animStatsFrames = 0;
        glHandler.removeCallbacks(animTickRunnable);
        clearGlChoreographerCallbacksOnGl();
        if (wasRunning && frames >= 4) {
            final long elapsedNs = Math.max(1L, System.nanoTime() - startNs);
            final double elapsedMs = elapsedNs / 1_000_000.0;
            final double fps = (frames * 1_000_000_000.0) / elapsedNs;
            final double vsyncMs = vsyncNs > 0L ? (vsyncNs / 1_000_000.0) : 0.0;
            Log.d(TAG, String.format(
                    Locale.US,
                    "video_anim_stats frames=%d duration_ms=%.1f fps=%.1f mode=%s measuredVsyncMs=%.2f targetHz=%.0f",
                    frames,
                    elapsedMs,
                    fps,
                    usedTimed ? "timed" : "direct",
                    vsyncMs,
                    animationTargetHz));
        }
        if (wasRunning && notifySettled) {
            final ViewportSampler sampler = viewportSampler;
            if (sampler != null && !released.get()) {
                mainHandler.post(sampler::onAnimationSettled);
            }
        }
    }

    static final class FramePacer {
        private long nextDeadlineNs = 0L;

        void reset() {
            nextDeadlineNs = 0L;
        }

        boolean shouldSkip(long nowNs, int capFps) {
            if (capFps <= 0 || nextDeadlineNs == 0L) {
                return false;
            }
            final long minIntervalNs = 1_000_000_000L / capFps;
            // 35% jitter tolerance absorbs MediaCodec decode variance while holding average cadence.
            final long toleranceNs = (minIntervalNs * 7L) / 20L;
            return (nextDeadlineNs - nowNs) > toleranceNs;
        }

        void onFramePresented(long nowNs, int capFps) {
            if (capFps <= 0) {
                nextDeadlineNs = 0L;
                return;
            }
            final long intervalNs = 1_000_000_000L / capFps;
            final long toleranceNs = (intervalNs * 7L) / 20L;
            if (nextDeadlineNs == 0L
                    || (nowNs - nextDeadlineNs) > intervalNs
                    || (nextDeadlineNs - nowNs) > toleranceNs) {
                nextDeadlineNs = nowNs + intervalNs;
            } else {
                nextDeadlineNs += intervalNs;
            }
        }
    }

    VideoWallpaperRenderer() {
        this(true);
    }

    VideoWallpaperRenderer(boolean manageSurfaceFrameRate) {
        this.manageSurfaceFrameRate = manageSurfaceFrameRate;
        glThread = new HandlerThread("MirageVideoGL", android.os.Process.THREAD_PRIORITY_DISPLAY);
        glThread.start();
        glHandler = new Handler(glThread.getLooper());
        Matrix.setIdentityM(texMatrix, 0);
    }

    boolean isHealthy() {
        return !released.get() && !fatalError;
    }

    boolean isEmittingAudioTrack() {
        return emittingAudioTrack;
    }

    float getContentAspect() {
        return contentAspect;
    }

    void setErrorListener(ErrorListener listener) {
        this.errorListener = listener;
    }

    void setViewportSampler(ViewportSampler sampler) {
        this.viewportSampler = sampler;
    }

    void setAnimationTargetHz(float hz) {
        this.animationTargetHz = (Float.isFinite(hz) && hz >= 30.0f)
                ? Math.max(60.0f, Math.min(hz, SceneConfig.MAX_FPS))
                : 60.0f;
    }

    void requestAnimationLoop() {
        if (!released.get()
                && viewportSampler != null
                && animStartPosted.compareAndSet(false, true)) {
            if (!postGl(startAnimLoopOnGl)) {
                animStartPosted.set(false);
            }
        }
    }

    void configure(
            String path,
            long offset,
            long length,
            int fillMode,
            boolean muted,
            float volume) {
        if (released.get()) {
            return;
        }
        final String cleanPath = path != null ? path : "";
        final long cleanOffset = Math.max(0L, offset);
        final long cleanLength = Math.max(0L, length);
        final int cleanFill = SceneConfig.clampFillMode(fillMode);
        final float cleanVol = SceneConfig.clampVolume(volume);
        postGl(() -> {
            if (released.get()) {
                return;
            }
            final boolean sourceChanged = !Objects.equals(sourcePath, cleanPath)
                    || sourceOffset != cleanOffset
                    || sourceLength != cleanLength;
            sourcePath = cleanPath;
            sourceOffset = cleanOffset;
            sourceLength = cleanLength;
            this.fillMode = cleanFill;
            this.muted = muted;
            this.volume = cleanVol;
            if (sourceChanged) {
                seamlessBlacklisted = false;
            }
            applyAudioOnGl();
            if (sourceChanged || (player == null && seamlessLooper == null)) {
                preparePlaybackIfReadyOnGl();
            } else if (!muted && seamlessLooper != null && hasAudioTrack) {
                preparePlaybackIfReadyOnGl();
            } else if (hasFrame) {
                drawFrameOnGl(false, true);
            }
        });
    }

    void onSurfaceChanged(Surface surface, int width, int height) {
        if (released.get()) {
            return;
        }
        final int gen = surfaceGeneration.incrementAndGet();
        postGl(() -> {
            if (released.get() || surfaceGeneration.get() != gen) {
                return;
            }
            if (surface == null || !surface.isValid() || width <= 0 || height <= 0) {
                stopAnimLoopOnGl(false);
                stopWatchdogOnGl();
                pausePlayerSafelyOnGl();
                if (manageSurfaceFrameRate) {
                    SurfaceFrameRate.apply(targetSurface, 0.0f);
                }
                destroyEglSurfaceOnGl();
                targetSurface = null;
                surfaceWidth = 0;
                surfaceHeight = 0;
                return;
            }
            final boolean sameSurface = (targetSurface == surface);
            if (!sameSurface && eglSurface != EGL14.EGL_NO_SURFACE) {
                destroyEglSurfaceOnGl();
            }
            targetSurface = surface;
            surfaceWidth = width;
            surfaceHeight = height;
            if (!ensureGlOnGl()) {
                return;
            }
            if (released.get() || surfaceDetaching || surfaceGeneration.get() != gen) {
                return;
            }
            final boolean createdNewSurface = (eglSurface == EGL14.EGL_NO_SURFACE);
            if (createdNewSurface) {
                final int[] surfaceAttribs = {EGL14.EGL_NONE};
                eglSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay, eglConfig, surface, surfaceAttribs, 0);
                if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
                    eglSurface = EGL14.EGL_NO_SURFACE;
                    eglSurfaceCurrent = false;
                    pausePlayerSafelyOnGl();
                    notifyError("eglCreateWindowSurface failed: 0x"
                            + Integer.toHexString(EGL14.eglGetError()));
                    return;
                }
            }
            if (!makeCurrentOnGl()) {
                final int err = EGL14.eglGetError();
                pausePlayerSafelyOnGl();
                destroyEglSurfaceOnGl();
                notifyError("eglMakeCurrent failed: 0x" + Integer.toHexString(err));
                return;
            }
            fatalError = false;
            if (createdNewSurface) {
                EGL14.eglSwapInterval(eglDisplay, 1);
            }
            applySurfaceFrameRateOnGl();
            if ((player == null && seamlessLooper == null)
                    || !Objects.equals(loadedPath, sourcePath)
                    || loadedOffset != sourceOffset
                    || loadedLength != sourceLength) {
                preparePlaybackIfReadyOnGl();
            } else {
                applyPlaybackOnGl();
                if (hasFrame) {
                    drawFrameOnGl(false, true);
                } else {
                    armStartupWatchdogOnGl();
                }
            }
        });
    }

    void onSurfaceDestroyed() {
        if (released.get()) {
            return;
        }
        surfaceGeneration.incrementAndGet();
        surfaceDetaching = true;
        // Detach EGLSurface FIRST and unblock caller immediately so SurfaceHolder teardown
        // never stalls behind slow mediaserver Binder IPC (MediaPlayer.pause/reset).
        if (Looper.myLooper() == glThread.getLooper()) {
            try {
                detachSurfaceAndPauseOnGl();
            } finally {
                surfaceDetaching = false;
            }
            return;
        }
        if (!glThread.isAlive()) {
            surfaceDetaching = false;
            return;
        }
        final CountDownLatch eglDetached = new CountDownLatch(1);
        final boolean posted = glHandler.postAtFrontOfQueue(() -> {
            try {
                emittingAudioTrack = false;
                stopAnimLoopOnGl(false);
                animStartPosted.set(false);
                glHandler.removeCallbacks(startAnimLoopOnGl);
                stopWatchdogOnGl();
                if (manageSurfaceFrameRate) {
                    SurfaceFrameRate.apply(targetSurface, 0.0f);
                }
                lastVotedSurface = null;
                lastVotedSurfaceFps = -1;
                targetSurface = null;
                surfaceWidth = 0;
                surfaceHeight = 0;
                destroyEglSurfaceOnGl();
            } finally {
                surfaceDetaching = false;
                eglDetached.countDown();
            }
            pausePlayerSafelyOnGl();
        });
        if (!posted) {
            surfaceDetaching = false;
            return;
        }
        try {
            eglDetached.await(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void detachSurfaceAndPauseOnGl() {
        emittingAudioTrack = false;
        stopAnimLoopOnGl(false);
        animStartPosted.set(false);
        glHandler.removeCallbacks(startAnimLoopOnGl);
        stopWatchdogOnGl();
        if (manageSurfaceFrameRate) {
            SurfaceFrameRate.apply(targetSurface, 0.0f);
        }
        lastVotedSurface = null;
        lastVotedSurfaceFps = -1;
        targetSurface = null;
        surfaceWidth = 0;
        surfaceHeight = 0;
        destroyEglSurfaceOnGl();
        pausePlayerSafelyOnGl();
    }

    private void pausePlayerSafelyOnGl() {
        emittingAudioTrack = false;
        stopStartupWatchdogOnGl();
        if (seamlessLooper != null) {
            seamlessLooper.setPaused(true);
        }
        if (player != null && prepared) {
            try {
                if (player.isPlaying()) {
                    player.pause();
                }
            } catch (IllegalStateException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    void setPaused(boolean paused) {
        if (released.get()) {
            return;
        }
        postGl(() -> {
            if (released.get() || this.paused == paused) {
                return;
            }
            this.paused = paused;
            if (paused) {
                stopAnimLoopOnGl(false);
            } else {
                framePacer.reset();
            }
            if (!paused && player == null && seamlessLooper == null
                    && !sourcePath.isEmpty()
                    && targetSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
                preparePlaybackIfReadyOnGl();
                applySurfaceFrameRateOnGl();
                return;
            }
            applyPlaybackOnGl();
            applySurfaceFrameRateOnGl();
            if (!paused && hasFrame) {
                drawFrameOnGl();
            }
        });
    }

    void setMuted(boolean muted) {
        if (released.get()) {
            return;
        }
        postGl(() -> {
            if (released.get() || this.muted == muted) {
                return;
            }
            this.muted = muted;
            if (seamlessLooper != null && softwareVideoRequired) {
                if (muted) {
                    releaseCompanionAudioPlayerOnGl();
                } else if (hasAudioTrack) {
                    ensureCompanionAudioPlayerOnGl();
                }
                return;
            }
            if (!muted && seamlessLooper != null && hasAudioTrack) {
                preparePlaybackIfReadyOnGl();
                return;
            }
            applyAudioOnGl();
        });
    }

    void setSeamlessLoop(boolean enabled) {
        if (released.get()) {
            return;
        }
        postGl(() -> {
            if (released.get() || this.seamlessLoopEnabled == enabled) {
                return;
            }
            this.seamlessLoopEnabled = enabled;
            this.seamlessBlacklisted = false;
            if (!sourcePath.isEmpty() && targetSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
                final boolean activeIsSeamless = seamlessLooper != null;
                final boolean wantSeamless = shouldUseSeamlessOnGl();
                if (activeIsSeamless != wantSeamless || (player == null && seamlessLooper == null)) {
                    preparePlaybackIfReadyOnGl();
                }
            }
        });
    }

    void trimMemoryWhenHidden() {
        if (released.get()) {
            return;
        }
        postGl(() -> {
            if (released.get() || !paused) {
                return;
            }
            releaseMediaPlayerOnGl();
        });
    }

    void setVolume(float volume) {
        if (released.get()) {
            return;
        }
        final float cleanVol = SceneConfig.clampVolume(volume);
        postGl(() -> {
            if (released.get() || Float.compare(this.volume, cleanVol) == 0) {
                return;
            }
            this.volume = cleanVol;
            applyAudioOnGl();
        });
    }

    void setFillMode(int fillMode) {
        if (released.get()) {
            return;
        }
        final int cleanFill = SceneConfig.clampFillMode(fillMode);
        postGl(() -> {
            if (released.get() || this.fillMode == cleanFill) {
                return;
            }
            this.fillMode = cleanFill;
            if (hasFrame) {
                drawFrameOnGl(false, true);
            }
        });
    }

    void setPosition(float x01, float y01) {
        if (released.get()) {
            return;
        }
        final float cleanX = PreviewViewportMath.clampUnit(x01);
        final float cleanY = PreviewViewportMath.clampUnit(y01);
        synchronized (positionLock) {
            pendingPositionX = cleanX;
            pendingPositionY = cleanY;
        }
        if (positionDrawPending.compareAndSet(false, true) && !postGl(applyPendingPositionOnGl)) {
            positionDrawPending.set(false);
        }
    }

    void setViewport(float zoom, float x01, float y01) {
        if (released.get()) {
            return;
        }
        final float cleanZoom = PreviewViewportMath.clampZoom(zoom);
        final float cleanX = PreviewViewportMath.clampUnit(x01);
        final float cleanY = PreviewViewportMath.clampUnit(y01);
        synchronized (positionLock) {
            pendingZoom = cleanZoom;
            pendingPositionX = cleanX;
            pendingPositionY = cleanY;
        }
        if (positionDrawPending.compareAndSet(false, true) && !postGl(applyPendingPositionOnGl)) {
            positionDrawPending.set(false);
        }
    }

    /**
     * Caps how often freshly decoded frames are composited (e.g. a 60 fps clip under a 30 fps or
     * power-saver/thermal budget). Decoded buffers are still consumed so playback speed and A/V
     * sync are unaffected; viewport moves (home scroll, parallax) always redraw immediately.
     */
    void setMaxFps(int fps) {
        final int cleanFps = fps > 0 ? SceneConfig.clampFps(fps) : 0;
        maxFps = cleanFps;
        postGl(() -> {
            if (released.get()) {
                return;
            }
            if (seamlessLooper != null) {
                seamlessLooper.setMaxFps(cleanFps);
            }
            framePacer.reset();
            applySurfaceFrameRateOnGl();
        });
    }

    void setVisualEffects(
            boolean flipHorizontal,
            boolean pixelArtFilter,
            float brightness,
            float contrast,
            float saturation,
            float hueShift) {
        if (released.get()) {
            return;
        }
        final float safeBrightness = VideoWallpaperState.clampBrightness(brightness);
        final float safeContrast = VideoWallpaperState.clampContrast(contrast);
        final float safeSaturation = VideoWallpaperState.clampSaturation(saturation);
        final float safeHueShift = VideoWallpaperState.clampHueShift(hueShift);
        postGl(() -> {
            if (released.get()) {
                return;
            }
            final boolean filterChanged = (this.pixelArtFilter != pixelArtFilter);
            final boolean changed = filterChanged
                    || this.flipHorizontal != flipHorizontal
                    || Float.compare(this.brightness, safeBrightness) != 0
                    || Float.compare(this.contrast, safeContrast) != 0
                    || Float.compare(this.saturation, safeSaturation) != 0
                    || Float.compare(this.hueShift, safeHueShift) != 0;
            if (!changed) {
                return;
            }
            this.flipHorizontal = flipHorizontal;
            this.pixelArtFilter = pixelArtFilter;
            this.brightness = safeBrightness;
            this.contrast = safeContrast;
            this.saturation = safeSaturation;
            this.hueShift = safeHueShift;
            if (filterChanged) {
                applyTextureFilterOnGl();
            }
            if (hasFrame) {
                drawFrameOnGl(false, true);
            }
        });
    }

    void setPlaybackSpeed(float speed) {
        if (released.get()) {
            return;
        }
        final float safeSpeed = VideoWallpaperState.clampPlaybackSpeed(speed);
        postGl(() -> {
            if (released.get() || Float.compare(this.playbackSpeed, safeSpeed) == 0) {
                return;
            }
            this.playbackSpeed = safeSpeed;
            if (seamlessLooper != null) {
                seamlessLooper.setPlaybackSpeed(safeSpeed);
            }
            applyPlaybackSpeedToMediaPlayerOnGl();
        });
    }

    private void applySurfaceFrameRateOnGl() {
        if (!manageSurfaceFrameRate
                || targetSurface == null
                || !targetSurface.isValid()
                || eglSurface == EGL14.EGL_NO_SURFACE) {
            lastVotedSurface = null;
            lastVotedSurfaceFps = -1;
            return;
        }
        final int voteFps = SurfaceFrameRate.wallpaperVoteFps(
                paused, maxFps > 0 ? maxFps : SceneConfig.DEFAULT_FPS);
        if (targetSurface == lastVotedSurface && voteFps == lastVotedSurfaceFps) {
            return;
        }
        SurfaceFrameRate.apply(targetSurface, voteFps);
        lastVotedSurface = targetSurface;
        lastVotedSurfaceFps = voteFps;
    }

    void release() {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        surfaceDetaching = true;
        positionDrawPending.set(false);
        animStartPosted.set(false);
        glHandler.removeCallbacks(applyPendingPositionOnGl);
        glHandler.removeCallbacks(startAnimLoopOnGl);
        glHandler.removeCallbacks(animTickRunnable);
        glHandler.removeCallbacks(watchdogRunnable);
        glHandler.removeCallbacks(startupWatchdogRunnable);
        runSyncOnGl(() -> {
            stopAnimLoopOnGl(false);
            clearGlChoreographerCallbacksOnGl();
            glChoreographer = null;
            stopWatchdogOnGl();
            releaseMediaPlayerOnGl();
            destroyGlOnGl();
        });
        glThread.quitSafely();
    }

    private void armStartupWatchdogOnGl() {
        final boolean shouldMonitor = !released.get()
                && !paused
                && !hasFrame
                && targetSurface != null
                && eglSurface != EGL14.EGL_NO_SURFACE
                && (player != null || seamlessLooper != null);
        if (!shouldMonitor) {
            stopStartupWatchdogOnGl();
            return;
        }
        if (!startupWatchdogArmed) {
            startupWatchdogArmed = true;
            final long timeoutMs = softwareVideoRequired ? SW_STARTUP_WATCHDOG_MS : STARTUP_WATCHDOG_MS;
            glHandler.postDelayed(startupWatchdogRunnable, timeoutMs);
        }
    }

    private void stopStartupWatchdogOnGl() {
        if (startupWatchdogArmed) {
            startupWatchdogArmed = false;
            glHandler.removeCallbacks(startupWatchdogRunnable);
        }
    }

    private void onStartupWatchdogTimeoutOnGl() {
        if (!startupWatchdogArmed) {
            return;
        }
        startupWatchdogArmed = false;
        if (released.get()
                || paused
                || hasFrame
                || targetSurface == null
                || eglSurface == EGL14.EGL_NO_SURFACE) {
            return;
        }
        if (seamlessLooper != null) {
            if (softwareVideoRequired) {
                Log.w(TAG, "Software video decoder startup stalled (" + SW_STARTUP_WATCHDOG_MS + "ms)");
                releaseMediaPlayerOnGl();
                notifyError("software video startup stalled (" + SW_STARTUP_WATCHDOG_MS + "ms)");
            } else {
                Log.w(TAG, "SeamlessVideoLooper startup stalled (" + STARTUP_WATCHDOG_MS
                        + "ms), falling back to MediaPlayer");
                seamlessBlacklisted = true;
                prepareMediaPlayerIfReadyOnGl();
            }
        } else if (player != null) {
            if (!seamlessBlacklisted) {
                Log.w(TAG, "MediaPlayer produced no video frames (" + STARTUP_WATCHDOG_MS
                        + "ms); retrying with software MediaCodec decoder");
                softwareVideoRequired = true;
                prepareSeamlessLooperIfReadyOnGl();
            } else {
                Log.w(TAG, "VideoWallpaperRenderer startup stalled (" + STARTUP_WATCHDOG_MS + "ms)");
                releaseMediaPlayerOnGl();
                notifyError("video startup stalled (" + STARTUP_WATCHDOG_MS + "ms)");
            }
        }
    }

    private void updateWatchdogOnGl() {
        final boolean shouldMonitor = !released.get()
                && !paused
                && prepared
                && player != null
                && targetSurface != null
                && eglSurface != EGL14.EGL_NO_SURFACE;
        if (!shouldMonitor) {
            stopWatchdogOnGl();
            return;
        }
        if (!watchdogArmed) {
            watchdogArmed = true;
            watchdogLastFrameCount = drawnFrameCount;
            watchdogStallTicks = 0;
            glHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
        }
    }

    private void stopWatchdogOnGl() {
        stopStartupWatchdogOnGl();
        if (watchdogArmed) {
            watchdogArmed = false;
            glHandler.removeCallbacks(watchdogRunnable);
        }
        watchdogLastFrameCount = -1L;
        watchdogStallTicks = 0;
    }

    private void onWatchdogTickOnGl() {
        if (!watchdogArmed) {
            return;
        }
        if (released.get() || paused || !prepared || player == null
                || targetSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            stopWatchdogOnGl();
            return;
        }
        boolean isPlaying = false;
        try {
            isPlaying = player.isPlaying();
        } catch (IllegalStateException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
        if (!isPlaying) {
            watchdogStallTicks = 0;
            watchdogLastFrameCount = drawnFrameCount;
            glHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
            return;
        }
        if (drawnFrameCount == watchdogLastFrameCount) {
            watchdogStallTicks++;
            if (watchdogStallTicks >= WATCHDOG_MAX_MISSED_TICKS) {
                Log.w(TAG, "VideoWallpaperRenderer frame stall detected ("
                        + (WATCHDOG_INTERVAL_MS * watchdogStallTicks) + "ms)");
                stopWatchdogOnGl();
                releaseMediaPlayerOnGl();
                notifyError("video playback stalled");
                return;
            }
        } else {
            watchdogLastFrameCount = drawnFrameCount;
            watchdogStallTicks = 0;
        }
        glHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
    }

    private boolean postGl(Runnable action) {
        if (!released.get() && glThread.isAlive()) {
            return glHandler.post(action);
        }
        return false;
    }

    private void runSyncOnGl(Runnable action) {
        if (Looper.myLooper() == glThread.getLooper()) {
            action.run();
            return;
        }
        if (!glThread.isAlive()) {
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean posted = glHandler.post(() -> {
            try {
                action.run();
            } finally {
                latch.countDown();
            }
        });
        if (!posted) {
            return;
        }
        try {
            latch.await(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean ensureGlOnGl() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY
                && eglContext != EGL14.EGL_NO_CONTEXT
                && baseProgram != null) {
            if (surfaceTexture == null
                    && (eglSurface != EGL14.EGL_NO_SURFACE
                    || (pbufferSurface != null && pbufferSurface != EGL14.EGL_NO_SURFACE))) {
                if (!createDecoderSurfaceOnGl()) {
                    notifyError("decoder surface recreate failed");
                    return false;
                }
            }
            return true;
        }
        if (eglContext != EGL14.EGL_NO_CONTEXT || eglDisplay != EGL14.EGL_NO_DISPLAY) {
            destroyGlOnGl();
        }
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            notifyError("eglGetDisplay failed");
            return false;
        }
        final int[] vers = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, vers, 0, vers, 1)) {
            eglDisplay = EGL14.EGL_NO_DISPLAY;
            notifyError("eglInitialize failed");
            return false;
        }
        final int[] pbufAttribs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
        final int[] winPbufAttribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
        };
        final int[] winOnlyAttribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE
        };
        final EGLConfig[] configs = new EGLConfig[1];
        final int[] numConfig = new int[1];
        final boolean hasPbufferCap = EGL14.eglChooseConfig(
                eglDisplay, winPbufAttribs, 0, configs, 0, 1, numConfig, 0)
                && numConfig[0] > 0 && configs[0] != null;
        if (!hasPbufferCap) {
            if (!EGL14.eglChooseConfig(eglDisplay, winOnlyAttribs, 0, configs, 0, 1, numConfig, 0)
                    || numConfig[0] <= 0 || configs[0] == null) {
                destroyGlOnGl();
                notifyError("eglChooseConfig failed");
                return false;
            }
        }
        eglConfig = configs[0];
        final int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
            eglContext = EGL14.EGL_NO_CONTEXT;
            destroyGlOnGl();
            notifyError("eglCreateContext failed");
            return false;
        }

        if (hasPbufferCap) {
            pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufAttribs, 0);
            if (pbufferSurface == null || pbufferSurface == EGL14.EGL_NO_SURFACE) {
                pbufferSurface = EGL14.EGL_NO_SURFACE;
            }
        }
        if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
            eglSurfaceCurrent = false;
            if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
                destroyGlOnGl();
                notifyError("eglMakeCurrent(pbuffer) failed");
                return false;
            }
        } else if (targetSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
            if (!makeCurrentOnGl()) {
                destroyGlOnGl();
                notifyError("eglMakeCurrent(window) failed");
                return false;
            }
        } else if (targetSurface != null) {
            eglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, targetSurface, new int[]{EGL14.EGL_NONE}, 0);
            if (eglSurface == null) {
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglSurface == EGL14.EGL_NO_SURFACE || !makeCurrentOnGl()) {
                eglSurfaceCurrent = false;
                destroyGlOnGl();
                notifyError("eglMakeCurrent(window) failed");
                return false;
            }
            EGL14.eglSwapInterval(eglDisplay, 1);
        } else {
            destroyGlOnGl();
            notifyError("eglChooseConfig failed");
            return false;
        }
        boolean ok = false;
        try {
            if (!initProgramAndBuffersOnGl()) {
                return false;
            }
            if (!createDecoderSurfaceOnGl()) {
                return false;
            }
            ok = true;
        } finally {
            eglSurfaceCurrent = false;
            EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (!ok) {
                destroyGlOnGl();
            }
        }
        return true;
    }

    private int linkProgramOnGl(String vertexSrc, String fragmentSrc, boolean fatal) {
        final int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc, fatal);
        final int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc, fatal);
        if (vs == 0 || fs == 0) {
            if (vs != 0) {
                GLES20.glDeleteShader(vs);
            }
            if (fs != 0) {
                GLES20.glDeleteShader(fs);
            }
            return 0;
        }
        final int linked = GLES20.glCreateProgram();
        GLES20.glAttachShader(linked, vs);
        GLES20.glAttachShader(linked, fs);
        GLES20.glLinkProgram(linked);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        final int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(linked, GLES20.GL_LINK_STATUS, linkStatus, 0);
        if (linkStatus[0] == 0) {
            final String log = GLES20.glGetProgramInfoLog(linked);
            GLES20.glDeleteProgram(linked);
            if (fatal) {
                notifyError("GL program link failed: " + log);
            } else {
                Log.w(TAG, "Optional GL program link failed: " + log);
            }
            return 0;
        }
        return linked;
    }

    private boolean initProgramAndBuffersOnGl() {
        final int linked = linkProgramOnGl(VERTEX_SHADER, FRAGMENT_SHADER, true);
        if (linked == 0) {
            return false;
        }
        baseProgram = new GlProgram(linked, false);

        posBuffer = ByteBuffer.allocateDirect(QUAD_POSITIONS.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        posBuffer.put(QUAD_POSITIONS).position(0);

        texBuffer = ByteBuffer.allocateDirect(QUAD_TEXCOORDS.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        texBuffer.put(QUAD_TEXCOORDS).position(0);
        return true;
    }

    private boolean ensureLinearColorProgramOnGl() {
        if (colorLinearProgram != null) {
            return true;
        }
        if (colorLinearProgramFailed) {
            return false;
        }
        final int linked = linkProgramOnGl(VERTEX_SHADER, FRAGMENT_SHADER_CC_LINEAR, false);
        if (linked == 0) {
            colorLinearProgramFailed = true;
            return false;
        }
        colorLinearProgram = new GlProgram(linked, true);
        return true;
    }

    private boolean ensureColorCorrectionProgramOnGl() {
        if (colorProgram != null) {
            return true;
        }
        if (colorProgramFailed) {
            return false;
        }
        final int linked = linkProgramOnGl(VERTEX_SHADER, FRAGMENT_SHADER_CC, false);
        if (linked == 0) {
            colorProgramFailed = true;
            return false;
        }
        colorProgram = new GlProgram(linked, true);
        return true;
    }

    private int compileShader(int type, String src, boolean fatal) {
        final int shader = GLES20.glCreateShader(type);
        if (shader == 0) {
            return 0;
        }
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        final int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            final String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            if (fatal) {
                notifyError("GL shader compile failed: " + log);
            } else {
                Log.w(TAG, "Optional GL shader compile failed: " + log);
            }
            return 0;
        }
        return shader;
    }

    private boolean createDecoderSurfaceOnGl() {
        final EGLSurface activeDraw =
                (eglSurface != EGL14.EGL_NO_SURFACE) ? eglSurface : pbufferSurface;
        if (eglDisplay == EGL14.EGL_NO_DISPLAY
                || eglContext == EGL14.EGL_NO_CONTEXT
                || activeDraw == null
                || activeDraw == EGL14.EGL_NO_SURFACE) {
            return false;
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, activeDraw, activeDraw, eglContext)) {
            eglSurfaceCurrent = false;
            return false;
        }
        eglSurfaceCurrent = (activeDraw == eglSurface && activeDraw != EGL14.EGL_NO_SURFACE);
        if (oesTextureId != 0) {
            GLES20.glDeleteTextures(1, new int[]{oesTextureId}, 0);
            oesTextureId = 0;
        }
        final int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        oesTextureId = tex[0];
        if (oesTextureId == 0) {
            return false;
        }
        final int filter = pixelArtFilter ? GLES20.GL_NEAREST : GLES20.GL_LINEAR;
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, filter);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, filter);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        final SurfaceTexture st = new SurfaceTexture(oesTextureId);
        st.setOnFrameAvailableListener(availableSt -> {
            if (surfaceTexture == availableSt) {
                framePending = true;
                if (!animLoopRunning) {
                    drawFrameOnGl(true, false);
                }
            }
        }, glHandler);
        surfaceTexture = st;
        decoderSurface = new Surface(st);
        return true;
    }

    private void applyTextureFilterOnGl() {
        if (oesTextureId == 0) {
            return;
        }
        boolean usedPbuffer = false;
        if (!makeCurrentOnGl()) {
            if (!makePbufferOrSkipOnGl()) {
                return;
            }
            usedPbuffer = true;
        }
        try {
            final int filter = pixelArtFilter ? GLES20.GL_NEAREST : GLES20.GL_LINEAR;
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId);
            GLES20.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, filter);
            GLES20.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, filter);
        } finally {
            if (usedPbuffer) {
                eglSurfaceCurrent = false;
                EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
            }
        }
    }

    private boolean isSoftwareVideoRequiredOnGl() {
        if (!sourcePath.equals(softwareProbePath)
                || sourceOffset != softwareProbeOffset
                || sourceLength != softwareProbeLength) {
            softwareProbePath = sourcePath;
            softwareProbeOffset = sourceOffset;
            softwareProbeLength = sourceLength;
            softwareVideoRequired = VideoBakeProbe.requiresSoftwareVideoDecode(
                    sourcePath, sourceOffset, sourceLength);
            if (softwareVideoRequired) {
                Log.i(TAG, "Source exceeds hardware decoder limits; using software MediaCodec video path");
            }
        }
        return softwareVideoRequired;
    }

    private boolean shouldUseSeamlessOnGl() {
        if (seamlessBlacklisted) {
            return false;
        }
        if (isSoftwareVideoRequiredOnGl()) {
            return true;
        }
        if (!seamlessLoopEnabled) {
            return false;
        }
        return muted || (audioTrackKnown && !hasAudioTrack);
    }

    private void preparePlaybackIfReadyOnGl() {
        if (sourcePath.isEmpty() || targetSurface == null) {
            return;
        }
        if (shouldUseSeamlessOnGl()) {
            prepareSeamlessLooperIfReadyOnGl();
        } else {
            prepareMediaPlayerIfReadyOnGl();
        }
    }

    private void prepareSeamlessLooperIfReadyOnGl() {
        if (sourcePath.isEmpty() || targetSurface == null) {
            return;
        }
        releaseMediaPlayerOnGl();
        if (decoderSurface == null && !createDecoderSurfaceOnGl()) {
            notifyError("decoder surface unavailable");
            return;
        }
        loadedPath = sourcePath;
        loadedOffset = sourceOffset;
        loadedLength = sourceLength;
        prepared = false;
        hasAudioTrack = false;
        audioTrackKnown = false;
        hasFrame = false;
        framePending = false;
        firstLogged = false;
        contentAspect = 0.0f;
        framePacer.reset();
        startNanos = System.nanoTime();

        final boolean startPaused = paused || eglSurface == EGL14.EGL_NO_SURFACE;
        final SeamlessVideoLooper[] holder = new SeamlessVideoLooper[1];
        final SeamlessVideoLooper looper = new SeamlessVideoLooper(
                sourcePath,
                sourceOffset,
                sourceLength,
                decoderSurface,
                startPaused,
                new SeamlessVideoLooper.Listener() {
                    @Override
                    public void onVideoSize(
                            int displayWidth, int displayHeight, boolean trackHasAudio) {
                        postGl(() -> {
                            if (seamlessLooper != holder[0]) {
                                return;
                            }
                            audioTrackKnown = true;
                            hasAudioTrack = trackHasAudio;
                            videoWidth = displayWidth;
                            videoHeight = displayHeight;
                            contentAspect = (displayWidth > 0 && displayHeight > 0)
                                    ? ((float) displayWidth / (float) displayHeight)
                                    : 0.0f;
                            if (!muted && trackHasAudio) {
                                if (softwareVideoRequired) {
                                    ensureCompanionAudioPlayerOnGl();
                                } else {
                                    preparePlaybackIfReadyOnGl();
                                    return;
                                }
                            }
                            if (hasFrame) {
                                drawFrameOnGl(false, true);
                            }
                        });
                    }

                    @Override
                    public void onLoopWrapped() {
                        postGl(() -> {
                            if (seamlessLooper != holder[0] || released.get()
                                    || !softwareVideoRequired || player == null || !prepared) {
                                return;
                            }
                            try {
                                player.seekTo(0);
                            } catch (IllegalStateException ignored) {
                                // Best-effort companion audio loop resync.
                            }
                        });
                    }

                    @Override
                    public void onFallbackToMediaPlayer(String reason) {
                        postGl(() -> {
                            if (seamlessLooper != holder[0] || released.get()) {
                                return;
                            }
                            if (softwareVideoRequired) {
                                Log.w(TAG, "Software video decoder failed: " + reason);
                                releaseMediaPlayerOnGl();
                                notifyError(reason);
                                return;
                            }
                            Log.w(TAG, "Falling back to MediaPlayer: " + reason);
                            seamlessBlacklisted = true;
                            prepareMediaPlayerIfReadyOnGl();
                        });
                    }
                });
        holder[0] = looper;
        seamlessLooper = looper;
        looper.setPlaybackSpeed(playbackSpeed);
        looper.setMaxFps(maxFps);
        looper.start();
        armStartupWatchdogOnGl();
    }

    private void releaseCompanionAudioPlayerOnGl() {
        emittingAudioTrack = false;
        prepared = false;
        final MediaPlayer old = player;
        player = null;
        if (old != null) {
            MEDIA_CLEANUP_EXECUTOR.execute(() -> {
                try {
                    old.reset();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
                try {
                    old.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            });
        }
    }

    private void ensureCompanionAudioPlayerOnGl() {
        if (released.get() || seamlessLooper == null || !softwareVideoRequired
                || muted || !hasAudioTrack || sourcePath.isEmpty() || player != null) {
            return;
        }
        final MediaPlayer mp = new MediaPlayer();
        player = mp;
        prepared = false;
        mp.setSurface(null);
        mp.setLooping(true);
        mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build());
        mp.setOnPreparedListener(p -> postGl(() -> {
            if (released.get() || player != p || seamlessLooper == null) {
                return;
            }
            prepared = true;
            applyAudioOnGl();
            final boolean hasAttachedSurface =
                    targetSurface != null && eglSurface != EGL14.EGL_NO_SURFACE;
            if (!paused && !muted && hasAttachedSurface) {
                try {
                    p.start();
                    applyPlaybackSpeedToMediaPlayerOnGl();
                    emittingAudioTrack = true;
                } catch (IllegalStateException ignored) {
                    releaseCompanionAudioPlayerOnGl();
                }
            }
        }));
        mp.setOnErrorListener((p, what, extra) -> {
            postGl(() -> {
                if (player == p) {
                    Log.w(TAG, "Companion audio player error (" + what + ", " + extra + ")");
                    releaseCompanionAudioPlayerOnGl();
                }
            });
            return true;
        });
        try {
            try (FileInputStream in = new FileInputStream(sourcePath)) {
                if (sourceLength > 0L) {
                    mp.setDataSource(in.getFD(), sourceOffset, sourceLength);
                } else if (sourceOffset > 0L) {
                    final long remaining = in.getChannel().size() - sourceOffset;
                    if (remaining <= 0L) {
                        releaseCompanionAudioPlayerOnGl();
                        return;
                    }
                    mp.setDataSource(in.getFD(), sourceOffset, remaining);
                } else {
                    mp.setDataSource(in.getFD());
                }
            }
            mp.prepareAsync();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Failed to prepare companion audio player: " + e.getMessage());
            releaseCompanionAudioPlayerOnGl();
        }
    }

    private void prepareMediaPlayerIfReadyOnGl() {
        if (sourcePath.isEmpty() || targetSurface == null) {
            return;
        }
        releaseMediaPlayerOnGl();
        if (decoderSurface == null && !createDecoderSurfaceOnGl()) {
            notifyError("decoder surface unavailable");
            return;
        }
        loadedPath = sourcePath;
        loadedOffset = sourceOffset;
        loadedLength = sourceLength;
        prepared = false;
        hasFrame = false;
        framePending = false;
        firstLogged = false;
        contentAspect = 0.0f;
        framePacer.reset();
        startNanos = System.nanoTime();

        final MediaPlayer mp = new MediaPlayer();
        player = mp;
        mp.setSurface(decoderSurface);
        mp.setLooping(true);
        mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build());
        mp.setOnVideoSizeChangedListener((p, w, h) -> postGl(() -> {
            if (released.get() || player != p) {
                return;
            }
            videoWidth = w;
            videoHeight = h;
            contentAspect = (w > 0 && h > 0) ? ((float) w / (float) h) : 0.0f;
            if (hasFrame) {
                drawFrameOnGl();
            }
        }));
        mp.setOnPreparedListener(p -> postGl(() -> {
            if (released.get() || player != p) {
                return;
            }
            prepared = true;
            hasAudioTrack = detectHasAudioTrack(p);
            audioTrackKnown = true;
            videoWidth = p.getVideoWidth();
            videoHeight = p.getVideoHeight();
            contentAspect = (videoWidth > 0 && videoHeight > 0)
                    ? ((float) videoWidth / (float) videoHeight) : 0.0f;
            applyAudioOnGl();
            final boolean hasAttachedSurface =
                    targetSurface != null && eglSurface != EGL14.EGL_NO_SURFACE;
            boolean started = false;
            if (!paused && hasAttachedSurface) {
                try {
                    p.start();
                    started = true;
                    applyPlaybackSpeedToMediaPlayerOnGl();
                } catch (IllegalStateException e) {
                    Log.w(TAG, "MediaPlayer start failed after prepare: " + e.getMessage());
                    releaseMediaPlayerOnGl();
                    notifyError("MediaPlayer start failed");
                    return;
                }
            } else {
                try {
                    p.seekTo(0);
                } catch (IllegalStateException ignored) {
                    // Ignored: optional platform or media state transition failed.
                }
            }
            emittingAudioTrack = (player != null && prepared && started && hasAudioTrack);
            updateWatchdogOnGl();
            armStartupWatchdogOnGl();
        }));
        mp.setOnCompletionListener(p -> postGl(() -> {
            if (released.get() || player != p || !prepared) {
                return;
            }
            final boolean hasAttachedSurface =
                    targetSurface != null && eglSurface != EGL14.EGL_NO_SURFACE;
            if (!paused && hasAttachedSurface) {
                try {
                    p.seekTo(0);
                    p.start();
                    applyPlaybackSpeedToMediaPlayerOnGl();
                    emittingAudioTrack = hasAudioTrack;
                    updateWatchdogOnGl();
                } catch (IllegalStateException e) {
                    Log.w(TAG, "MediaPlayer loop restart failed: " + e.getMessage());
                    releaseMediaPlayerOnGl();
                    notifyError("MediaPlayer loop restart failed");
                }
            }
        }));
        mp.setOnErrorListener((p, what, extra) -> {
            postGl(() -> {
                if (!released.get() && player == p) {
                    releaseMediaPlayerOnGl();
                    notifyError("MediaPlayer error (" + what + ", " + extra + ")");
                }
            });
            return true;
        });

        try (FileInputStream in = new FileInputStream(sourcePath)) {
            if (sourceLength > 0L) {
                mp.setDataSource(in.getFD(), sourceOffset, sourceLength);
            } else if (sourceOffset > 0L) {
                final long remaining = in.getChannel().size() - sourceOffset;
                if (remaining <= 0L) {
                    throw new IOException(SceneLocale.tr(
                            "视频源偏移超出文件长度", "Video source offset exceeds file length"));
                }
                mp.setDataSource(in.getFD(), sourceOffset, remaining);
            } else {
                mp.setDataSource(in.getFD());
            }
            mp.prepareAsync();
            armStartupWatchdogOnGl();
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "VideoWallpaperRenderer failed to open " + sourcePath, e);
            releaseMediaPlayerOnGl();
            notifyError(e.getMessage() != null ? e.getMessage() : "open failed");
        }
    }

    private static boolean detectHasAudioTrack(MediaPlayer mp) {
        try {
            final MediaPlayer.TrackInfo[] tracks = mp.getTrackInfo();
            if (tracks == null || tracks.length == 0) {
                return true;
            }
            for (MediaPlayer.TrackInfo info : tracks) {
                if (info != null && info.getTrackType() == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    private void releaseMediaPlayerOnGl() {
        stopWatchdogOnGl();
        prepared = false;
        hasAudioTrack = false;
        audioTrackKnown = false;
        emittingAudioTrack = false;
        hasFrame = false;
        framePending = false;
        contentAspect = 0.0f;
        loadedPath = "";
        loadedOffset = -1L;
        loadedLength = -1L;
        final SeamlessVideoLooper oldLooper = seamlessLooper;
        seamlessLooper = null;
        final Surface oldSurface = decoderSurface;
        final SurfaceTexture oldTexture = surfaceTexture;
        decoderSurface = null;
        surfaceTexture = null;
        if (oldTexture != null) {
            try {
                oldTexture.setOnFrameAvailableListener(null);
            } catch (RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
            if (makeCurrentOnGl() || makePbufferOrSkipOnGl()) {
                try {
                    oldTexture.detachFromGLContext();
                    oesTextureId = 0;
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                } finally {
                    eglSurfaceCurrent = false;
                    EGL14.eglMakeCurrent(
                            eglDisplay,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT);
                }
            }
        }
        final MediaPlayer old = player;
        player = null;
        if (old != null || oldLooper != null) {
            // Release MediaCodec/MediaPlayer + disconnect Surface BEFORE releasing Surface/SurfaceTexture
            // off the GL thread so SurfaceHolder/glThread never stalls and BufferQueue never tears down under an active
            // producer.
            MEDIA_CLEANUP_EXECUTOR.execute(() -> {
                boolean surfaceSafeToRelease = true;
                if (oldLooper != null) {
                    surfaceSafeToRelease = oldLooper.stopAndRelease();
                }
                if (old != null) {
                    try {
                        old.setSurface(null);
                    } catch (RuntimeException ignored) {
                        // Ignored: optional platform or media state transition failed.
                    }
                    try {
                        old.reset();
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                    try {
                        old.release();
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
                if (surfaceSafeToRelease) {
                    if (oldSurface != null) {
                        try {
                            oldSurface.release();
                        } catch (RuntimeException ignored) {
                            // Ignored: best-effort cleanup.
                        }
                    }
                    if (oldTexture != null) {
                        try {
                            oldTexture.release();
                        } catch (RuntimeException ignored) {
                            // Ignored: best-effort cleanup.
                        }
                    }
                }
            });
        } else {
            if (oldSurface != null) {
                try {
                    oldSurface.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (oldTexture != null) {
                try {
                    oldTexture.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }
    }

    private void applyAudioOnGl() {
        if (player != null && prepared) {
            final float gain = muted ? 0.0f : volume;
            try {
                player.setVolume(gain, gain);
            } catch (IllegalStateException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
        }
    }

    private void applyPlaybackSpeedToMediaPlayerOnGl() {
        if (player == null || !prepared || paused) {
            return;
        }
        try {
            if (!player.isPlaying()) {
                return;
            }
            final PlaybackParams params = player.getPlaybackParams();
            if (Math.abs(params.getSpeed() - playbackSpeed) > 1e-4f) {
                params.setSpeed(playbackSpeed);
                player.setPlaybackParams(params);
            }
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
    }

    private void applyPlaybackOnGl() {
        final boolean hasAttachedSurface =
                targetSurface != null && eglSurface != EGL14.EGL_NO_SURFACE;
        if (seamlessLooper != null) {
            stopWatchdogOnGl();
            final boolean shouldPause = paused || !hasAttachedSurface;
            seamlessLooper.setPaused(shouldPause);
            if (player != null && prepared) {
                try {
                    if (shouldPause || muted) {
                        if (player.isPlaying()) {
                            player.pause();
                        }
                        emittingAudioTrack = false;
                    } else {
                        applyAudioOnGl();
                        if (!player.isPlaying()) {
                            player.start();
                        }
                        applyPlaybackSpeedToMediaPlayerOnGl();
                        emittingAudioTrack = hasAudioTrack;
                    }
                } catch (IllegalStateException ignored) {
                    releaseCompanionAudioPlayerOnGl();
                }
            } else {
                emittingAudioTrack = false;
            }
            if (!shouldPause) {
                armStartupWatchdogOnGl();
            }
            return;
        }
        if (player == null || !prepared) {
            emittingAudioTrack = false;
            stopWatchdogOnGl();
            if (player != null && !paused && hasAttachedSurface) {
                armStartupWatchdogOnGl();
            }
            return;
        }
        try {
            if (paused || !hasAttachedSurface) {
                if (player.isPlaying()) {
                    player.pause();
                }
                emittingAudioTrack = false;
                stopWatchdogOnGl();
            } else {
                applyAudioOnGl();
                if (!player.isPlaying()) {
                    player.start();
                }
                applyPlaybackSpeedToMediaPlayerOnGl();
                emittingAudioTrack = hasAudioTrack;
                updateWatchdogOnGl();
                armStartupWatchdogOnGl();
            }
        } catch (IllegalStateException e) {
            emittingAudioTrack = false;
            Log.w(TAG, "MediaPlayer state error in applyPlaybackOnGl: " + e.getMessage());
            stopWatchdogOnGl();
            releaseMediaPlayerOnGl();
            notifyError("MediaPlayer state error");
        }
    }

    private boolean makeCurrentOnGl() {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY
                || eglSurface == EGL14.EGL_NO_SURFACE
                || eglContext == EGL14.EGL_NO_CONTEXT) {
            eglSurfaceCurrent = false;
            return false;
        }
        if (eglSurfaceCurrent) {
            return true;
        }
        final boolean ok = EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
        eglSurfaceCurrent = ok;
        return ok;
    }

    private void drawFrameOnGl() {
        drawFrameOnGl(false, false);
    }

    private void drawFrameOnGl(boolean decoderFrame, boolean allowWhenPaused) {
        if (surfaceTexture == null) {
            return;
        }
        if (eglSurface == EGL14.EGL_NO_SURFACE || surfaceWidth <= 0 || surfaceHeight <= 0) {
            // Drain pending frame buffer when detached so MediaCodec does not stall.
            if (framePending && makePbufferOrSkipOnGl()) {
                try {
                    surfaceTexture.updateTexImage();
                    surfaceTexture.getTransformMatrix(texMatrix);
                    hasFrame = true;
                    framePending = false;
                } catch (RuntimeException ignored) {
                    // Ignored: optional read or probe failed; fallback applies.
                } finally {
                    eglSurfaceCurrent = false;
                    EGL14.eglMakeCurrent(
                            eglDisplay,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT);
                }
            }
            return;
        }
        if (!makeCurrentOnGl()) {
            final int err = EGL14.eglGetError();
            Log.w(TAG, "VideoWallpaperRenderer eglMakeCurrent failed in drawFrame: 0x"
                    + Integer.toHexString(err));
            if (err == EGL14.EGL_CONTEXT_LOST) {
                stopAnimLoopOnGl(false);
                releaseMediaPlayerOnGl();
                destroyGlOnGl();
                notifyError("EGL context lost");
            } else {
                pausePlayerSafelyOnGl();
                destroyEglSurfaceOnGl();
                notifyError("eglMakeCurrent failed (0x" + Integer.toHexString(err) + ")");
            }
            return;
        }
        final boolean wasFirstFrame = !hasFrame && framePending;
        if (framePending) {
            framePending = false;
            try {
                surfaceTexture.updateTexImage();
                surfaceTexture.getTransformMatrix(texMatrix);
                hasFrame = true;
                stopStartupWatchdogOnGl();
            } catch (RuntimeException e) {
                Log.w(TAG, "updateTexImage failed: " + e.getMessage());
                return;
            }
        }
        if (paused && !allowWhenPaused && !wasFirstFrame) {
            return;
        }
        if (!hasFrame || baseProgram == null) {
            return;
        }
        final int capFps = maxFps;
        if (decoderFrame && framePacer.shouldSkip(System.nanoTime(), capFps)) {
            return;
        }

        synchronized (positionLock) {
            zoom = pendingZoom;
            positionX = pendingPositionX;
            positionY = pendingPositionY;
        }

        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight);
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        VideoViewportMath.computeInto(
                videoWidth,
                videoHeight,
                surfaceWidth,
                surfaceHeight,
                fillMode,
                positionX,
                positionY,
                zoom,
                transformScratch);

        final boolean needsColorCorrection = !VideoWallpaperState.isColorCorrectionDefault(
                brightness, contrast, saturation, hueShift);
        final boolean needsHsv = needsColorCorrection
                && (Math.abs(saturation - 1.0f) > 1e-3f
                || Math.abs(hueShift) > 1e-3f);
        final GlProgram active;
        final boolean useCc;
        if (needsHsv && ensureColorCorrectionProgramOnGl()) {
            active = colorProgram;
            useCc = true;
        } else if (needsColorCorrection && ensureLinearColorProgramOnGl()) {
            active = colorLinearProgram;
            useCc = true;
        } else if (needsColorCorrection && ensureColorCorrectionProgramOnGl()) {
            active = colorProgram;
            useCc = true;
        } else {
            active = baseProgram;
            useCc = false;
        }
        if (active == null) {
            return;
        }

        GLES20.glUseProgram(active.id);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId);
        GLES20.glUniform1i(active.uTextureLoc, 0);
        GLES20.glUniform2f(active.uScaleLoc, transformScratch[0], transformScratch[1]);
        GLES20.glUniform2f(active.uOffsetLoc, transformScratch[2], transformScratch[3]);
        GLES20.glUniform1f(active.uFlipXLoc, flipHorizontal ? -1.0f : 1.0f);
        GLES20.glUniformMatrix4fv(active.uTexMatrixLoc, 1, false, texMatrix, 0);
        if (useCc) {
            GLES20.glUniform4f(active.uColorParamsLoc, brightness, contrast, saturation, hueShift);
        }

        posBuffer.position(0);
        GLES20.glEnableVertexAttribArray(active.aPositionLoc);
        GLES20.glVertexAttribPointer(active.aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, posBuffer);

        texBuffer.position(0);
        GLES20.glEnableVertexAttribArray(active.aTexCoordLoc);
        GLES20.glVertexAttribPointer(active.aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(active.aPositionLoc);
        GLES20.glDisableVertexAttribArray(active.aTexCoordLoc);
        if (surfaceDetaching || targetSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            return;
        }
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            final int err = EGL14.eglGetError();
            Log.w(TAG, "VideoWallpaperRenderer eglSwapBuffers failed: 0x" + Integer.toHexString(err));
            if (err == EGL14.EGL_CONTEXT_LOST) {
                stopAnimLoopOnGl(false);
                releaseMediaPlayerOnGl();
                destroyGlOnGl();
                notifyError("EGL context lost");
            } else {
                pausePlayerSafelyOnGl();
                destroyEglSurfaceOnGl();
                notifyError("eglSwapBuffers failed (0x" + Integer.toHexString(err) + ")");
            }
            return;
        }
        lastSwapEndNs = System.nanoTime();
        drawnFrameCount++;
        if (decoderFrame) {
            framePacer.onFramePresented(lastSwapEndNs, capFps);
        }

        if (!firstLogged) {
            firstLogged = true;
            final long ms = TimeUnit.NANOSECONDS.toMillis(lastSwapEndNs - startNanos);
            Log.i(TAG, "video first_frame_ms=" + ms + " (" + surfaceWidth + "x"
                    + surfaceHeight + ", video=" + videoWidth + "x" + videoHeight
                    + ", fill=" + fillMode + ")");
        }
    }

    private boolean makePbufferOrSkipOnGl() {
        eglSurfaceCurrent = false;
        if (eglDisplay == EGL14.EGL_NO_DISPLAY
                || eglContext == EGL14.EGL_NO_CONTEXT
                || pbufferSurface == null
                || pbufferSurface == EGL14.EGL_NO_SURFACE) {
            return false;
        }
        return EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext);
    }

    private void destroyEglSurfaceOnGl() {
        stopAnimLoopOnGl(false);
        clearGlChoreographerCallbacksOnGl();
        unpacedSwapSticky = false;
        measuredVsyncPeriodNs = 0L;
        eglSurfaceCurrent = false;
        lastSwapEndNs = 0L;
        lastVotedSurface = null;
        lastVotedSurfaceFps = -1;
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
        }
    }

    private void destroyGlOnGl() {
        stopAnimLoopOnGl(false);
        destroyEglSurfaceOnGl();
        if (decoderSurface != null) {
            decoderSurface.release();
            decoderSurface = null;
        }
        if (surfaceTexture != null) {
            surfaceTexture.release();
            surfaceTexture = null;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            final EGLSurface cleanupSurf = (pbufferSurface != null && pbufferSurface != EGL14.EGL_NO_SURFACE)
                    ? pbufferSurface : EGL14.EGL_NO_SURFACE;
            eglSurfaceCurrent = false;
            if (cleanupSurf != EGL14.EGL_NO_SURFACE
                    && EGL14.eglMakeCurrent(eglDisplay, cleanupSurf, cleanupSurf, eglContext)) {
                if (oesTextureId != 0) {
                    GLES20.glDeleteTextures(1, new int[]{oesTextureId}, 0);
                    oesTextureId = 0;
                }
                if (baseProgram != null) {
                    GLES20.glDeleteProgram(baseProgram.id);
                    baseProgram = null;
                }
                if (colorLinearProgram != null) {
                    GLES20.glDeleteProgram(colorLinearProgram.id);
                    colorLinearProgram = null;
                }
                if (colorProgram != null) {
                    GLES20.glDeleteProgram(colorProgram.id);
                    colorProgram = null;
                }
            }
            colorLinearProgramFailed = false;
            colorProgramFailed = false;
            EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            if (pbufferSurface != null && pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface);
                pbufferSurface = EGL14.EGL_NO_SURFACE;
            }
            EGL14.eglDestroyContext(eglDisplay, eglContext);
            eglContext = EGL14.EGL_NO_CONTEXT;
        } else if (eglDisplay != EGL14.EGL_NO_DISPLAY
                && pbufferSurface != null
                && pbufferSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, pbufferSurface);
            pbufferSurface = EGL14.EGL_NO_SURFACE;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            // Never call eglTerminate(EGL_DEFAULT_DISPLAY): it tears down the shared process-wide
            // EGL display used concurrently by HWUI and WebView.
            EGL14.eglReleaseThread();
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
        eglSurfaceCurrent = false;
        eglConfig = null;
    }

    private void notifyError(String reason) {
        fatalError = true;
        final ErrorListener listener = errorListener;
        if (listener != null) {
            mainHandler.post(() -> listener.onVideoError(reason));
        }
    }
}
