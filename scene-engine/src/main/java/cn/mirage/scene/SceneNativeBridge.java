package cn.mirage.scene;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

/**
 * Production {@link SceneRendererHost.NativeBridge} delegating to {@link SceneNative}.
 */
final class SceneNativeBridge implements SceneRendererHost.NativeBridge<Surface> {
    private static final String TAG = "MirageScene";
    private static final long GPU_CAPTURE_DELAY_MS = 2_500L;
    private final Handler       mainHandler = new Handler(Looper.getMainLooper());
    private final Context       appContext;

    SceneNativeBridge() {
        this(null);
    }

    SceneNativeBridge(Context context) {
        final Context app = context != null ? context.getApplicationContext() : null;
        this.appContext = app != null ? app : context;
    }

    @Override
    public boolean supportsInitialPause() {
        return true;
    }

    @Override
    public long start(Surface surface, int width, int height, SceneConfig config) {
        return start(surface, width, height, config, false, false);
    }

    @Override
    public long start(
            Surface surface,
            int width,
            int height,
            SceneConfig config,
            boolean startPaused,
            boolean warmFirstFrame) {
        if (!SceneNative.isAvailable() || surface == null || !surface.isValid() || config == null) {
            return 0L;
        }
        DevicePerformanceProfile.syncNativeProfile(appContext);
        final long t0 = SystemClock.elapsedRealtime();
        final long handle = SceneNative.nativeStart(
                surface,
                width,
                height,
                config.getPkgPath(),
                config.getAssetsDir(),
                config.getCacheDir(),
                config.getFps(),
                config.isMuted(),
                config.getVolume(),
                config.getFillMode(),
                startPaused,
                warmFirstFrame);
        final long elapsed = SystemClock.elapsedRealtime() - t0;
        Log.i(TAG, "nativeStart took " + elapsed + " ms (" + width + "x"
                + height + ", scale=" + config.getRenderScale()
                + ", muted=" + config.isMuted()
                + ", fill=" + config.getFillMode()
                + ", paused=" + startPaused
                + ", warm=" + warmFirstFrame + ")");
        if (handle != 0L && appContext != null) {
            mainHandler.postDelayed(
                    () -> DevicePerformanceProfile.captureNativeGpuRenderer(appContext),
                    GPU_CAPTURE_DELAY_MS);
        }
        return handle;
    }

    @Override
    public void stop(long handle) {
        if (SceneNative.isAvailable() && handle != 0L) {
            if (appContext != null) {
                DevicePerformanceProfile.captureNativeGpuRenderer(appContext);
            }
            SceneNative.nativeStop(handle);
        }
    }

    @Override
    public void setPaused(long handle, boolean paused) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeSetPaused(handle, paused);
        }
    }

    @Override
    public void touch(long handle, float x01, float y01, int action) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeTouch(handle, x01, y01, action);
        }
    }

    @Override
    public void setFps(long handle, int fps) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeSetFps(handle, fps);
        }
    }

    @Override
    public void setMuted(long handle, boolean muted) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeSetMuted(handle, muted);
        }
    }

    @Override
    public boolean isAudioActive(long handle) {
        return SceneNative.isAvailable() && handle != 0L && SceneNative.nativeIsAudioActive(handle);
    }

    @Override
    public void setVolume(long handle, float volume) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeSetVolume(handle, volume);
        }
    }

    @Override
    public void setPosition(long handle, float x, float y) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeSetPosition(handle, x, y);
        }
    }

    @Override
    public void setViewport(long handle, float zoom, float x, float y) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeSetViewport(handle, zoom, x, y);
        }
    }

    @Override
    public float getContentAspect(long handle) {
        return (SceneNative.isAvailable() && handle != 0L)
                ? SceneNative.nativeGetContentAspect(handle)
                : 0.0f;
    }

    @Override
    public boolean allowsVerticalCrop(long handle) {
        return !SceneNative.isAvailable()
                || handle == 0L
                || SceneNative.nativeAllowsVerticalCrop(handle);
    }

    @Override
    public void setFillMode(long handle, int fillMode) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeSetFillMode(handle, fillMode);
        }
    }

    @Override
    public void setUserProperty(long handle, String key, String rawValue) {
        if (SceneNative.isAvailable() && handle != 0L && key != null && !key.isEmpty()) {
            SceneNative.nativeSetUserProperty(handle, key, rawValue != null ? rawValue : "");
        }
    }

    @Override
    public void setAudioSpectrumEnabled(long handle, boolean enabled) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeSetAudioSpectrumEnabled(handle, enabled);
        }
    }

    @Override
    public void setAudioSpectrum(long handle, float[] left64, float[] right64) {
        if (SceneNative.isAvailable()
                && handle != 0L
                && left64 != null
                && right64 != null
                && left64.length >= 64
                && right64.length >= 64) {
            SceneNative.nativeSetAudioSpectrum(handle, left64, right64);
        }
    }

    @Override
    public boolean usesAudioSpectrum(long handle) {
        return SceneNative.isAvailable()
                && handle != 0L
                && SceneNative.nativeUsesAudioSpectrum(handle);
    }

    private void postToMain(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mainHandler.post(action);
        }
    }

    @Override
    public void setAudioDemandCallback(long handle, SceneNative.AudioDemandCallback callback) {
        if (callback == null) {
            SceneNative.unregisterAudioDemandCallback(handle);
            return;
        }
        SceneNative.registerAudioDemandCallback(
                handle, needed -> postToMain(() -> callback.onAudioDemandChanged(needed)));
    }

    @Override
    public void setFirstFrameCallback(long handle, Runnable callback) {
        if (callback == null) {
            SceneNative.unregisterFirstFrameCallback(handle);
            return;
        }
        SceneNative.registerFirstFrameCallback(handle, () -> postToMain(callback));
    }

    @Override
    public void trimMemory(long handle) {
        if (SceneNative.isAvailable() && handle != 0L) {
            SceneNative.nativeTrimMemory(handle);
        }
    }

    @Override
    public void setFailureCallback(long handle, SceneNative.FailureCallback callback) {
        if (callback == null) {
            SceneNative.unregisterFailureCallback(handle);
            return;
        }
        SceneNative.registerFailureCallback(
                handle, vkResult -> postToMain(() -> callback.onRenderFailure(vkResult)));
    }
}
