package cn.mirage.scene;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared UI-thread lifecycle coordinator for native scene surfaces.
 */
final class SceneRendererHost<S> {
    public interface ErrorListener {
        void onStartFailed();

        default void onRenderFailure(int vkResult) {
            onStartFailed();
        }
    }

    public interface AudioDemandListener {
        void onAudioDemandChanged(boolean needed);
    }

    public interface FirstFrameListener {
        void onFirstFramePresented();
    }

    public interface NativeBridge<S> {
        default boolean supportsInitialPause() {
            return false;
        }

        long start(S surface, int width, int height, SceneConfig config);

        default long start(
                S surface,
                int width,
                int height,
                SceneConfig config,
                boolean startPaused,
                boolean warmFirstFrame) {
            return start(surface, width, height, config);
        }

        void stop(long handle);

        void setPaused(long handle, boolean paused);

        void touch(long handle, float x01, float y01, int action);

        void setFps(long handle, int fps);

        void setMuted(long handle, boolean muted);

        void setVolume(long handle, float volume);

        void setPosition(long handle, float x, float y);

        default void setViewport(long handle, float zoom, float x, float y) {
            setPosition(handle, x, y);
        }

        default float getContentAspect(long handle) {
            return 0.0f;
        }

        default boolean allowsVerticalCrop(long handle) {
            return true;
        }

        default void setFillMode(long handle, int fillMode) {}

        default void setUserProperty(long handle, String key, String rawValue) {}

        default void setFailureCallback(long handle, SceneNative.FailureCallback callback) {}

        default boolean isAudioActive(long handle) { return false; }

        default void setAudioSpectrumEnabled(long handle, boolean enabled) {}

        default void setAudioSpectrum(long handle, float[] left64, float[] right64) {}

        default boolean usesAudioSpectrum(long handle) { return false; }

        default void setAudioDemandCallback(long handle, SceneNative.AudioDemandCallback callback) {}

        default void setFirstFrameCallback(long handle, Runnable callback) {}

        default void trimMemory(long handle) {}
    }

    private final NativeBridge<S>     bridge;
    private final Map<String, String> userProperties = new LinkedHashMap<>();

    private SceneConfig         config              = null;
    private ErrorListener       errorListener       = null;
    private AudioDemandListener audioDemandListener = null;
    private FirstFrameListener  firstFrameListener  = null;
    private S             currentSurface = null;
    private S             activeSurface  = null;
    private int         surfaceWidth   = 0;
    private int         surfaceHeight  = 0;
    private int         activeWidth    = 0;
    private int         activeHeight   = 0;
    private long        nativeHandle   = 0L;
    private int         targetFps      = SceneConfig.DEFAULT_FPS;
    private boolean     muted          = SceneConfig.DEFAULT_MUTED;
    private float       volume         = SceneConfig.DEFAULT_VOLUME;
    private int         fillMode       = SceneConfig.DEFAULT_FILL_MODE;
    private float       zoom           = PreviewViewportMath.MIN_ZOOM;
    private float       positionX      = 0.5f;
    private float       positionY      = 0.5f;
    private boolean     paused                   = false;
    private boolean     warmFirstFrameWhenPaused = false;
    private boolean     audioSpectrumEnabled     = false;
    private boolean     sceneUsesAudioSpectrum   = false;
    private boolean     released                 = false;

    public SceneRendererHost(NativeBridge<S> bridge) {
        this.bridge = bridge;
    }

    public SceneConfig getConfig() {
        return config;
    }

    public void setErrorListener(ErrorListener listener) {
        this.errorListener = listener;
    }

    public void setAudioDemandListener(AudioDemandListener listener) {
        this.audioDemandListener = listener;
    }

    public void setFirstFrameListener(FirstFrameListener listener) {
        this.firstFrameListener = listener;
    }

    public void setWarmFirstFrameWhenPaused(boolean warm) {
        this.warmFirstFrameWhenPaused = warm;
    }

    public boolean usesAudioSpectrum() {
        return nativeHandle != 0L
                && (sceneUsesAudioSpectrum || bridge.usesAudioSpectrum(nativeHandle));
    }

    public boolean isRunning() {
        return nativeHandle != 0L;
    }

    public boolean isAudioOutputActive() {
        return nativeHandle != 0L && bridge.isAudioActive(nativeHandle);
    }

    public void configure(SceneConfig newConfig) {
        configure(newConfig, this.currentSurface, this.surfaceWidth, this.surfaceHeight, null);
    }

    public void configure(
            SceneConfig newConfig,
            S surface,
            int width,
            int height,
            Map<String, String> properties) {
        configure(newConfig, surface, width, height, properties, false);
    }

    /**
     * Atomically updates configuration, surface geometry, and optional user properties so a
     * scale or scene transition triggers at most one native teardown/startup cycle.
     */
    public void configure(
            SceneConfig newConfig,
            S surface,
            int width,
            int height,
            Map<String, String> properties,
            boolean forceRestart) {
        if (released) {
            return;
        }
        final SceneConfig prevConfig = this.config;
        final int prevFps = this.targetFps;
        final boolean prevMuted = this.muted;
        final float prevVolume = this.volume;
        final int prevFillMode = this.fillMode;
        final Map<String, String> prevProps = new LinkedHashMap<>(userProperties);
        final boolean pkgChanged = prevConfig != null
                && (newConfig == null || !prevConfig.getPkgPath().equals(newConfig.getPkgPath()));
        this.config = newConfig;
        this.currentSurface = surface;
        this.surfaceWidth = width;
        this.surfaceHeight = height;
        if (pkgChanged) {
            userProperties.clear();
            this.zoom = PreviewViewportMath.MIN_ZOOM;
            this.positionX = PreviewViewportMath.CENTER;
            this.positionY = PreviewViewportMath.CENTER;
        }
        if (properties != null) {
            userProperties.clear();
            for (Map.Entry<String, String> entry : properties.entrySet()) {
                final String k = entry.getKey();
                if (k != null && !k.isEmpty()) {
                    userProperties.put(k, entry.getValue() != null ? entry.getValue() : "");
                }
            }
        }
        if (newConfig != null) {
            this.targetFps = newConfig.getFps();
            this.muted = newConfig.isMuted();
            this.volume = newConfig.getVolume();
            this.fillMode = newConfig.getFillMode();
        }
        if (currentSurface == null || surfaceWidth <= 0 || surfaceHeight <= 0) {
            stopNative();
            return;
        }
        final boolean surfaceSame =
                currentSurface == activeSurface
                        && surfaceWidth == activeWidth
                        && surfaceHeight == activeHeight;
        if (nativeHandle != 0L
                && surfaceSame
                && newConfig != null
                && newConfig.isValid()
                && !forceRestart
                && !requiresRestart(prevConfig, newConfig)) {
            if (targetFps != prevFps) {
                bridge.setFps(nativeHandle, targetFps);
            }
            if (muted != prevMuted) {
                bridge.setMuted(nativeHandle, muted);
            }
            if (Float.compare(volume, prevVolume) != 0) {
                bridge.setVolume(nativeHandle, volume);
            }
            if (fillMode != prevFillMode) {
                bridge.setFillMode(nativeHandle, fillMode);
            }
            if (properties != null) {
                for (Map.Entry<String, String> entry : userProperties.entrySet()) {
                    final String k = entry.getKey();
                    final String v = entry.getValue();
                    if (!v.equals(prevProps.get(k))) {
                        bridge.setUserProperty(nativeHandle, k, v);
                    }
                }
            }
            return;
        }
        stopNative();
        startNativeIfReady();
    }

    static boolean requiresRestart(SceneConfig prev, SceneConfig next) {
        if (prev == null || next == null) {
            return true;
        }
        return !prev.getPkgPath().equals(next.getPkgPath())
                || !prev.getAssetsDir().equals(next.getAssetsDir())
                || !prev.getCacheDir().equals(next.getCacheDir())
                || Float.compare(prev.getRenderScale(), next.getRenderScale()) != 0;
    }

    public void onSurfaceChanged(S surface, int width, int height) {
        if (released) {
            return;
        }
        currentSurface = surface;
        surfaceWidth = width;
        surfaceHeight = height;
        if (surface == null || width <= 0 || height <= 0) {
            stopNative();
            return;
        }
        if (nativeHandle != 0L
                && surface == activeSurface
                && width == activeWidth
                && height == activeHeight) {
            return;
        }
        stopNative();
        startNativeIfReady();
    }

    public void onSurfaceDestroyed() {
        stopNative();
        currentSurface = null;
        surfaceWidth = 0;
        surfaceHeight = 0;
    }

    public void setPaused(boolean paused) {
        if (nativeHandle != 0L && paused == this.paused) {
            return;
        }
        this.paused = paused;
        if (nativeHandle != 0L) {
            bridge.setPaused(nativeHandle, paused);
        }
    }

    public void setFps(int fps) {
        final int clamped = SceneConfig.clampFps(fps);
        if (nativeHandle != 0L && clamped == this.targetFps) {
            return;
        }
        this.targetFps = clamped;
        if (nativeHandle != 0L) {
            bridge.setFps(nativeHandle, clamped);
        }
    }

    public void setMuted(boolean muted) {
        if (nativeHandle != 0L && muted == this.muted) {
            return;
        }
        this.muted = muted;
        if (nativeHandle != 0L) {
            bridge.setMuted(nativeHandle, muted);
        }
    }

    public void setVolume(float volume) {
        final float clamped = SceneConfig.clampVolume(volume);
        if (nativeHandle != 0L && Float.compare(clamped, this.volume) == 0) {
            return;
        }
        this.volume = clamped;
        if (nativeHandle != 0L) {
            bridge.setVolume(nativeHandle, clamped);
        }
    }

    public void setFillMode(int fillMode) {
        final int clamped = SceneConfig.clampFillMode(fillMode);
        if (nativeHandle != 0L && clamped == this.fillMode) {
            return;
        }
        this.fillMode = clamped;
        if (nativeHandle != 0L) {
            bridge.setFillMode(nativeHandle, clamped);
        }
    }

    public void setUserProperty(String key, String rawValue) {
        if (key == null || key.isEmpty()) {
            return;
        }
        final String clean = rawValue != null ? rawValue : "";
        final String prev = userProperties.put(key, clean);
        if (nativeHandle != 0L && !clean.equals(prev)) {
            bridge.setUserProperty(nativeHandle, key, clean);
        }
    }

    public void setUserProperties(Map<String, String> props) {
        final Map<String, String> previous = new LinkedHashMap<>(userProperties);
        userProperties.clear();
        if (props == null || props.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : props.entrySet()) {
            final String k = entry.getKey();
            if (k != null && !k.isEmpty()) {
                final String v = entry.getValue() != null ? entry.getValue() : "";
                userProperties.put(k, v);
                if (nativeHandle != 0L && !v.equals(previous.get(k))) {
                    bridge.setUserProperty(nativeHandle, k, v);
                }
            }
        }
    }

    public void setPosition(float x, float y) {
        final float nx = clampUnit(x);
        final float ny = clampUnit(y);
        if (nativeHandle != 0L
                && Float.compare(nx, this.positionX) == 0
                && Float.compare(ny, this.positionY) == 0) {
            return;
        }
        this.positionX = nx;
        this.positionY = ny;
        if (nativeHandle != 0L) {
            if (this.zoom > PreviewViewportMath.MIN_ZOOM) {
                bridge.setViewport(nativeHandle, this.zoom, nx, ny);
            } else {
                bridge.setPosition(nativeHandle, nx, ny);
            }
        }
    }

    public void setViewport(float zoom, float x, float y) {
        final float nz = PreviewViewportMath.clampZoom(zoom);
        final float nx = clampUnit(x);
        final float ny = clampUnit(y);
        if (nativeHandle != 0L
                && Float.compare(nz, this.zoom) == 0
                && Float.compare(nx, this.positionX) == 0
                && Float.compare(ny, this.positionY) == 0) {
            return;
        }
        this.zoom = nz;
        this.positionX = nx;
        this.positionY = ny;
        if (nativeHandle != 0L) {
            bridge.setViewport(nativeHandle, nz, nx, ny);
        }
    }

    public float getContentAspect() {
        return nativeHandle != 0L ? bridge.getContentAspect(nativeHandle) : 0.0f;
    }

    public boolean allowsVerticalCrop() {
        return nativeHandle == 0L || bridge.allowsVerticalCrop(nativeHandle);
    }

    public void touch(float x01, float y01, int action) {
        if (nativeHandle != 0L) {
            bridge.touch(nativeHandle, x01, y01, action);
        }
    }

    public void setAudioSpectrumEnabled(boolean enabled) {
        if (nativeHandle != 0L && enabled == this.audioSpectrumEnabled) {
            return;
        }
        this.audioSpectrumEnabled = enabled;
        if (nativeHandle != 0L) {
            bridge.setAudioSpectrumEnabled(nativeHandle, enabled);
        }
    }

    public void setAudioSpectrum(float[] left64, float[] right64) {
        if (nativeHandle != 0L && audioSpectrumEnabled) {
            bridge.setAudioSpectrum(nativeHandle, left64, right64);
        }
    }

    public void trimMemory() {
        if (nativeHandle != 0L) {
            bridge.trimMemory(nativeHandle);
        }
    }

    public void onNativeFailure(long handle, int vkResult) {
        if (released || handle == 0L || handle != nativeHandle) {
            return;
        }
        stopNative();
        if (errorListener != null) {
            errorListener.onRenderFailure(vkResult);
        }
    }

    public void release() {
        released = true;
        stopNative();
        currentSurface = null;
        surfaceWidth = 0;
        surfaceHeight = 0;
    }

    private void startNativeIfReady() {
        if (released || config == null || !config.isValid()
                || currentSurface == null || surfaceWidth <= 0 || surfaceHeight <= 0) {
            return;
        }
        final SceneConfig effectiveConfig = new SceneConfig(
                config.getPkgPath(),
                config.getAssetsDir(),
                config.getCacheDir(),
                targetFps,
                config.getRenderScale(),
                muted,
                volume,
                fillMode);
        final boolean initialPause = paused && bridge.supportsInitialPause();
        final boolean warmFirstFrame = initialPause && warmFirstFrameWhenPaused;
        nativeHandle = bridge.start(
                currentSurface, surfaceWidth, surfaceHeight, effectiveConfig, initialPause, warmFirstFrame);
        if (nativeHandle != 0L) {
            final long startedHandle = nativeHandle;
            sceneUsesAudioSpectrum = false;
            activeSurface = currentSurface;
            activeWidth = surfaceWidth;
            activeHeight = surfaceHeight;
            bridge.setFirstFrameCallback(startedHandle, () -> {
                if (released || nativeHandle != startedHandle) {
                    return;
                }
                if (firstFrameListener != null) {
                    firstFrameListener.onFirstFramePresented();
                }
            });
            if (nativeHandle != startedHandle) {
                return;
            }
            bridge.setFailureCallback(
                    startedHandle, vkResult -> onNativeFailure(startedHandle, vkResult));
            if (nativeHandle != startedHandle) {
                return;
            }
            bridge.setAudioDemandCallback(startedHandle, needed -> {
                if (released || nativeHandle != startedHandle) {
                    return;
                }
                if (sceneUsesAudioSpectrum != needed) {
                    sceneUsesAudioSpectrum = needed;
                    if (audioDemandListener != null) {
                        audioDemandListener.onAudioDemandChanged(needed);
                    }
                }
            });
            if (nativeHandle != startedHandle) {
                return;
            }
            if (paused && !initialPause) {
                bridge.setPaused(startedHandle, true);
            }
            if (zoom > PreviewViewportMath.MIN_ZOOM) {
                bridge.setViewport(startedHandle, zoom, positionX, positionY);
            } else if (positionX != 0.5f || positionY != 0.5f) {
                bridge.setPosition(startedHandle, positionX, positionY);
            }
            if (audioSpectrumEnabled) {
                bridge.setAudioSpectrumEnabled(startedHandle, true);
            }
            for (Map.Entry<String, String> entry : userProperties.entrySet()) {
                bridge.setUserProperty(startedHandle, entry.getKey(), entry.getValue());
            }
        } else if (errorListener != null) {
            errorListener.onStartFailed();
        }
    }

    private static float clampUnit(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) {
            return 0.5f;
        }
        return Math.max(0.0f, Math.min(1.0f, v));
    }

    private void stopNative() {
        activeSurface = null;
        activeWidth = 0;
        activeHeight = 0;
        sceneUsesAudioSpectrum = false;
        if (nativeHandle != 0L) {
            final long handle = nativeHandle;
            nativeHandle = 0L;
            bridge.stop(handle);
            bridge.setFailureCallback(handle, null);
            bridge.setAudioDemandCallback(handle, null);
            bridge.setFirstFrameCallback(handle, null);
        }
    }
}
