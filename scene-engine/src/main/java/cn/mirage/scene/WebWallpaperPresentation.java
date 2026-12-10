package cn.mirage.scene;

import android.app.Presentation;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.Window;
import android.view.WindowManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Renders a {@link WebWallpaperView} onto an arbitrary {@link Surface} (used by
 * {@link MirageVideoWallpaperService}) via a private {@link VirtualDisplay} and
 * {@link Presentation}.
 */
final class WebWallpaperPresentation {
    private static final String TAG = "MirageScene";
    private static final float CENTER = 0.5f;
    static final long WEB_AUTO_PIXEL_BUDGET = 1_350_000L;
    static final float WEB_AUTO_MIN_SCALE = 0.55f;

    private final Context hostContext;
    private final DisplayManager displayManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private VirtualDisplay virtualDisplay;
    private Presentation presentation;
    private WebWallpaperView webView;
    private boolean tearingDown = false;
    private int displaySessionGen = 0;

    private String entryFilePath = "";
    private List<ScenePropertySpec> propertySpecs;
    private final Map<String, String> propertyOverrides = new LinkedHashMap<>();
    private int fps = SceneConfig.DEFAULT_FPS;
    private int configuredFps = SceneConfig.DEFAULT_FPS;
    private boolean muted = SceneConfig.DEFAULT_MUTED;
    private float volume = SceneConfig.DEFAULT_VOLUME;
    private int fillMode = SceneConfig.DEFAULT_FILL_MODE;
    private float renderScale = SceneConfig.MAX_SCALE;
    private float currentRequestedRefreshRate = 0.0f;
    private float zoom = PreviewViewportMath.MIN_ZOOM;
    private float posX = CENTER;
    private float posY = CENTER;
    private boolean paused = false;
    private int currentWidth = 0;
    private int currentHeight = 0;
    private int currentDpi = 0;
    private Surface currentSurface;
    private WebWallpaperView.ErrorListener errorListener;
    private Runnable audioStateListener;

    static float resolveWebRenderScale(float configuredScale, int width, int height) {
        return resolveWebRenderScale(configuredScale, width, height, false);
    }

    static float resolveWebRenderScale(
            float configuredScale, int width, int height, boolean lowEnd) {
        if (Float.isFinite(configuredScale) && configuredScale > 0.0f) {
            return WebWallpaperBridge.clampWebRenderScale(configuredScale);
        }
        if (width <= 0 || height <= 0) {
            return SceneConfig.MAX_SCALE;
        }
        final long budget = lowEnd
                ? DevicePerformanceProfile.LOW_END_WEB_PIXEL_BUDGET
                : WEB_AUTO_PIXEL_BUDGET;
        final float minScale = lowEnd
                ? DevicePerformanceProfile.LOW_END_WEB_MIN_SCALE
                : WEB_AUTO_MIN_SCALE;
        final long pixels = (long) width * (long) height;
        if (pixels <= budget) {
            return SceneConfig.MAX_SCALE;
        }
        final float raw = (float) Math.sqrt((double) budget / (double) pixels);
        final float rounded = Math.round(raw * 100.0f) / 100.0f;
        return Math.max(minScale, Math.min(SceneConfig.MAX_SCALE, rounded));
    }

    static int[] resolveVirtualDisplayMetrics(int width, int height, int baseDpi) {
        final int safeW = Math.max(1, width);
        final int safeH = Math.max(1, height);
        final int safeBaseDpi = baseDpi > 0 ? baseDpi : 320;
        // On Android 12+ BLASTBufferQueue wallpaper surfaces (and HyperOS), a VirtualDisplay
        // smaller than the wallpaper Surface is composited 1:1 into the top-left corner instead
        // of stretching to fill the window. Always size the VirtualDisplay to full surface pixel
        // bounds and apply renderScale inside WebWallpaperView's JS DPR shim instead.
        return new int[]{safeW, safeH, safeBaseDpi};
    }

    static int resolveRafThrottleFps(int targetFps, float virtualDisplayHz) {
        final int clamped = SceneConfig.clampFps(targetFps);
        if (Float.isFinite(virtualDisplayHz)
                && virtualDisplayHz >= 30.0f
                && clamped >= (virtualDisplayHz - 2.0f)) {
            return 0;
        }
        return clamped;
    }

    static float resolveVirtualDisplayRefreshRate(int targetFps, float displayMaxHz) {
        final int clamped = SceneConfig.clampFps(targetFps);
        if (Float.isFinite(displayMaxHz) && displayMaxHz >= 30.0f) {
            return Math.min((float) clamped, displayMaxHz);
        }
        return (float) clamped;
    }

    static boolean shouldRecreateForHigherRefreshRate(float targetHz, float currentRequestedHz) {
        return currentRequestedHz > 0.0f
                && Float.isFinite(targetHz)
                && targetHz > (currentRequestedHz + 1.0f);
    }

    static boolean canResizeInPlace(
            boolean hasLiveSession,
            boolean needsHigherRefreshRate,
            int currentWidth,
            int currentHeight,
            int currentDpi,
            int nextWidth,
            int nextHeight,
            int nextDpi) {
        return hasLiveSession
                && !needsHigherRefreshRate
                && (currentWidth != nextWidth || currentHeight != nextHeight || currentDpi != nextDpi)
                && nextWidth > 0
                && nextHeight > 0
                && nextDpi > 0;
    }

    private float resolveDisplayMaxRefreshRate() {
        return SurfaceFrameRate.resolveDisplayMaxRefreshRate(displayManager);
    }

    WebWallpaperPresentation(Context context) {
        this.hostContext = context;
        this.displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        WebWallpaperRuntime.ensureInitialized(context);
    }

    void setErrorListener(WebWallpaperView.ErrorListener listener) {
        this.errorListener = listener;
        if (webView != null) {
            webView.setErrorListener(listener);
        }
    }

    void setAudioStateListener(Runnable listener) {
        this.audioStateListener = listener;
        if (webView != null) {
            webView.setAudioStateListener(listener);
        }
    }

    boolean isLive() {
        final Display d = virtualDisplay != null ? virtualDisplay.getDisplay() : null;
        return !tearingDown
                && virtualDisplay != null
                && d != null
                && d.isValid()
                && presentation != null
                && presentation.isShowing()
                && webView != null
                && !webView.isRendererDead();
    }

    boolean isAudioActive() {
        return webView != null && webView.isAudioActive();
    }

    boolean hasAudioListener() {
        return webView != null && webView.hasAudioListener();
    }

    int getActiveAudioStreamCount() {
        return webView != null ? webView.getActiveAudioStreamCount() : 0;
    }

    float getContentAspect() {
        return webView != null ? webView.getContentAspect() : 0.0f;
    }

    private float currentVirtualDisplayHz() {
        final Display d = virtualDisplay != null ? virtualDisplay.getDisplay() : null;
        if (d != null && Float.isFinite(d.getRefreshRate()) && d.getRefreshRate() >= 30.0f) {
            return d.getRefreshRate();
        }
        return currentRequestedRefreshRate > 0.0f
                ? currentRequestedRefreshRate
                : resolveDisplayMaxRefreshRate();
    }

    /** Stages renderScale for the next {@link #configure} or {@link #onSurfaceChanged} call. */
    void setRenderScale(float scale) {
        this.renderScale = WebWallpaperBridge.clampWebRenderScale(
                scale <= 0.0f ? SceneConfig.MAX_SCALE : scale);
    }

    void configure(
            String entryFilePath,
            int fps,
            boolean muted,
            float volume,
            int fillMode,
            List<ScenePropertySpec> specs,
            Map<String, String> overrides) {
        this.entryFilePath = entryFilePath != null ? entryFilePath : "";
        this.fps = SceneConfig.clampFps(fps);
        this.configuredFps = this.fps;
        this.muted = muted;
        this.volume = SceneConfig.clampVolume(volume);
        this.fillMode = SceneConfig.clampFillMode(fillMode);
        this.propertySpecs = specs;
        this.propertyOverrides.clear();
        if (overrides != null && !overrides.isEmpty()) {
            this.propertyOverrides.putAll(overrides);
        }
        final boolean willRecreateForHigherHz = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                && virtualDisplay != null
                && shouldRecreateForHigherRefreshRate(
                        resolveVirtualDisplayRefreshRate(this.configuredFps, resolveDisplayMaxRefreshRate()),
                        currentRequestedRefreshRate);
        if (webView != null && !willRecreateForHigherHz) {
            webView.setRafThrottleFps(resolveRafThrottleFps(this.fps, currentVirtualDisplayHz()));
            webView.load(
                    this.entryFilePath,
                    this.fps,
                    this.muted,
                    this.volume,
                    this.fillMode,
                    this.renderScale,
                    this.propertySpecs,
                    this.propertyOverrides);
        }
    }

    void onSurfaceChanged(Surface surface, int width, int height, float scale) {
        if (surface == null || !surface.isValid() || width <= 0 || height <= 0) {
            onSurfaceDestroyed();
            return;
        }
        if (displayManager == null) {
            notifyError("DisplayManager unavailable");
            return;
        }
        final DisplayMetrics dm = hostContext.getResources().getDisplayMetrics();
        final int baseDpi = dm != null && dm.densityDpi > 0 ? dm.densityDpi : 320;
        this.renderScale = WebWallpaperBridge.clampWebRenderScale(
                scale <= 0.0f ? SceneConfig.MAX_SCALE : scale);
        final int[] vdMetrics = resolveVirtualDisplayMetrics(width, height, baseDpi);
        final int vdWidth = vdMetrics[0];
        final int vdHeight = vdMetrics[1];
        final int virtualDpi = vdMetrics[2];

        try {
            final Display vdDisplay = virtualDisplay != null ? virtualDisplay.getDisplay() : null;
            final boolean hasLiveSession = virtualDisplay != null
                    && vdDisplay != null
                    && vdDisplay.isValid()
                    && webView != null
                    && !webView.isRendererDead()
                    && presentation != null
                    && presentation.isShowing();
            final float targetHz = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    ? resolveVirtualDisplayRefreshRate(this.configuredFps, resolveDisplayMaxRefreshRate())
                    : 0.0f;
            final boolean needsHigherHz = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    && shouldRecreateForHigherRefreshRate(targetHz, currentRequestedRefreshRate);
            if (hasLiveSession && !needsHigherHz
                    && currentWidth == vdWidth && currentHeight == vdHeight && currentDpi == virtualDpi) {
                syncLiveSession(surface, false);
                return;
            } else if (canResizeInPlace(
                    hasLiveSession,
                    needsHigherHz,
                    currentWidth,
                    currentHeight,
                    currentDpi,
                    vdWidth,
                    vdHeight,
                    virtualDpi)) {
                try {
                    virtualDisplay.resize(vdWidth, vdHeight, virtualDpi);
                    currentWidth = vdWidth;
                    currentHeight = vdHeight;
                    currentDpi = virtualDpi;
                    syncLiveSession(surface, true);
                    Log.i(TAG, "web wallpaper resized in place to " + vdWidth + "x" + vdHeight
                            + " (surface=" + width + "x" + height + ", dpi=" + virtualDpi + ")");
                    return;
                } catch (RuntimeException resizeError) {
                    Log.w(TAG, "VirtualDisplay.resize failed ("
                            + resizeError.getClass().getSimpleName() + ": " + resizeError.getMessage()
                            + "), recreating");
                    onSurfaceDestroyed();
                }
            } else if (virtualDisplay != null || presentation != null || webView != null) {
                onSurfaceDestroyed();
            }

            currentSurface = surface;
            currentWidth = vdWidth;
            currentHeight = vdHeight;
            currentDpi = virtualDpi;
            final int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
            final int sessionGen = ++displaySessionGen;
            final VirtualDisplay.Callback sessionCallback = new VirtualDisplay.Callback() {
                @Override
                public void onStopped() {
                    mainHandler.post(() -> {
                        if (!tearingDown && displaySessionGen == sessionGen && virtualDisplay != null) {
                            Log.w(TAG, "WebWallpaperPresentation VirtualDisplay stopped externally");
                            onSurfaceDestroyed();
                            notifyError("VirtualDisplay stopped");
                        }
                    });
                }
            };
            final float requestedHz = resolveVirtualDisplayRefreshRate(
                    this.configuredFps, resolveDisplayMaxRefreshRate());
            VirtualDisplay created = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    final VirtualDisplayConfig config = new VirtualDisplayConfig.Builder(
                            "MirageWebWallpaper", vdWidth, vdHeight, virtualDpi)
                            .setSurface(surface)
                            .setFlags(flags)
                            .setRequestedRefreshRate(requestedHz)
                            .build();
                    created = displayManager.createVirtualDisplay(
                            config, mainHandler, sessionCallback);
                    currentRequestedRefreshRate = requestedHz;
                } catch (RuntimeException e) {
                    Log.w(TAG, "VirtualDisplayConfig.setRequestedRefreshRate failed ("
                            + e.getClass().getSimpleName() + ": " + e.getMessage()
                            + "), falling back");
                    created = null;
                    currentRequestedRefreshRate = 0.0f;
                }
            }
            if (created == null) {
                created = displayManager.createVirtualDisplay(
                        "MirageWebWallpaper",
                        vdWidth,
                        vdHeight,
                        virtualDpi,
                        surface,
                        flags,
                        sessionCallback,
                        mainHandler);
                currentRequestedRefreshRate = 0.0f;
            }
            virtualDisplay = created;
            if (virtualDisplay == null || virtualDisplay.getDisplay() == null) {
                onSurfaceDestroyed();
                notifyError("Failed to create VirtualDisplay for web wallpaper");
                return;
            }
            final Context displayCtx = hostContext.createDisplayContext(virtualDisplay.getDisplay());
            presentation = new Presentation(
                    displayCtx != null ? displayCtx : hostContext,
                    virtualDisplay.getDisplay(),
                    android.R.style.Theme_Black_NoTitleBar_Fullscreen);
            final Presentation createdPresentation = presentation;
            createdPresentation.setOnDismissListener(d -> {
                if (!tearingDown && presentation == createdPresentation) {
                    Log.w(TAG, "WebWallpaperPresentation Presentation dismissed unexpectedly");
                    onSurfaceDestroyed();
                    notifyError("Presentation dismissed");
                }
            });
            final Window win = presentation.getWindow();
            if (win != null) {
                win.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            }
            webView = new WebWallpaperView(presentation.getContext());
            webView.setErrorListener(errorListener);
            webView.setAudioStateListener(audioStateListener);
            presentation.setContentView(webView);
            presentation.show();
            if (paused) {
                webView.setPaused(true);
            }
            final int rafFps = resolveRafThrottleFps(fps, currentVirtualDisplayHz());
            webView.setRafThrottleFps(rafFps);
            webView.load(
                    entryFilePath,
                    fps,
                    muted,
                    volume,
                    fillMode,
                    this.renderScale,
                    propertySpecs,
                    propertyOverrides);
            webView.setViewport(zoom, posX, posY);
            Log.i(TAG, "web wallpaper presentation started " + vdWidth + "x" + vdHeight
                    + " (surface=" + width + "x" + height + ", dpi=" + virtualDpi
                    + ", scale=" + this.renderScale
                    + ", requestedHz=" + currentRequestedRefreshRate
                    + ", rafFps=" + rafFps + ")");
        } catch (RuntimeException e) {
            Log.e(TAG, "WebWallpaperPresentation start failed", e);
            onSurfaceDestroyed();
            notifyError(e.getMessage() != null ? e.getMessage() : "presentation failed");
        }
    }

    void onSurfaceDestroyed() {
        if (tearingDown) {
            return;
        }
        tearingDown = true;
        displaySessionGen++;
        try {
            currentSurface = null;
            currentWidth = 0;
            currentHeight = 0;
            currentDpi = 0;
            currentRequestedRefreshRate = 0.0f;
            if (virtualDisplay != null) {
                try {
                    virtualDisplay.setSurface(null);
                } catch (RuntimeException ignored) {
                    // Ignored: optional platform or media state transition failed.
                }
            }
            if (webView != null) {
                webView.release();
                webView = null;
            }
            if (presentation != null) {
                try {
                    presentation.setOnDismissListener(null);
                    presentation.dismiss();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
                presentation = null;
            }
            if (virtualDisplay != null) {
                try {
                    virtualDisplay.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
                virtualDisplay = null;
            }
        } finally {
            tearingDown = false;
        }
    }

    void setPaused(boolean paused) {
        this.paused = paused;
        if (webView != null) {
            webView.setPaused(paused);
        }
    }

    void setConfiguredFps(int fps) {
        this.configuredFps = SceneConfig.clampFps(fps);
        setFps(this.configuredFps);
    }

    private void syncLiveSession(Surface surface, boolean syncViewport) {
        if (currentSurface != surface) {
            currentSurface = surface;
            virtualDisplay.setSurface(surface);
        }
        // VirtualDisplay stays at full surface pixel bounds so Android BLASTBufferQueue
        // never clips scaled displays into the top-left corner; apply renderScale live
        // via the WebView DPR shim without tearing down or reloading the page.
        webView.setRenderScale(this.renderScale);
        webView.setFps(this.fps);
        webView.setRafThrottleFps(resolveRafThrottleFps(this.fps, currentVirtualDisplayHz()));
        if (syncViewport) {
            webView.setViewport(zoom, posX, posY);
        }
    }

    void setFps(int fps) {
        this.fps = SceneConfig.clampFps(fps);
        if (webView != null) {
            webView.setFps(this.fps);
            webView.setRafThrottleFps(resolveRafThrottleFps(this.fps, currentVirtualDisplayHz()));
        }
    }

    void pushAudioSpectrum(float[] left64, float[] right64) {
        if (webView != null) {
            webView.pushAudioSpectrum(left64, right64);
        }
    }

    void trimMemory(boolean aggressive) {
        if (webView != null) {
            webView.trimMemory(aggressive);
        }
    }

    void setMuted(boolean muted) {
        this.muted = muted;
        if (webView != null) {
            webView.setMuted(muted);
        }
    }

    void setVolume(float volume) {
        this.volume = SceneConfig.clampVolume(volume);
        if (webView != null) {
            webView.setVolume(this.volume);
        }
    }

    void setFillMode(int fillMode) {
        this.fillMode = SceneConfig.clampFillMode(fillMode);
        if (webView != null) {
            webView.setFillMode(this.fillMode);
        }
    }

    void setPosition(float x01, float y01) {
        setViewport(this.zoom, x01, y01);
    }

    void setViewport(float zoom, float x01, float y01) {
        this.zoom = PreviewViewportMath.clampZoom(zoom);
        this.posX = PreviewViewportMath.clampUnit(x01);
        this.posY = PreviewViewportMath.clampUnit(y01);
        if (webView != null) {
            webView.setViewport(this.zoom, this.posX, this.posY);
        }
    }

    void setUserProperties(List<ScenePropertySpec> specs, Map<String, String> overrides) {
        this.propertySpecs = specs;
        this.propertyOverrides.clear();
        if (overrides != null && !overrides.isEmpty()) {
            this.propertyOverrides.putAll(overrides);
        }
        if (webView != null) {
            webView.setUserProperties(specs, overrides);
        }
    }

    void dispatchNormalizedTouch(int action, float x01, float y01) {
        if (webView != null) {
            webView.dispatchNormalizedTouch(action, x01, y01);
        }
    }

    void release() {
        onSurfaceDestroyed();
    }

    private void notifyError(String reason) {
        if (errorListener != null) {
            errorListener.onWebError(reason);
        }
    }
}
