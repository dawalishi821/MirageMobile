package cn.mirage.scene;

import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JNI bindings for {@code libmirage_scene.so}.
 */
final class SceneNative {
    public interface FailureCallback {
        void onRenderFailure(int vkResult);
    }

    public interface AudioDemandCallback {
        void onAudioDemandChanged(boolean needed);
    }

    public interface FirstFrameCallback {
        void onFirstFrame();
    }

    public static final int LOG_OFF = 0;
    public static final int LOG_ERROR = 1;
    public static final int LOG_WARN = 2;
    public static final int LOG_INFO = 3;
    public static final int LOG_DEBUG = 4;
    public static final int LOG_TRACE = 5;
    public static final int LOW_END_MODE_OFF = -1;
    public static final int LOW_END_MODE_AUTO = 0;
    public static final int LOW_END_MODE_ON = 1;

    private static final String TAG = "MirageScene";
    private static final int MAX_PENDING_CALLBACKS = 16;
    private static final boolean AVAILABLE;
    private static final Object CALLBACK_LOCK = new Object();
    private static final Map<Long, FailureCallback> FAILURE_CALLBACKS = new HashMap<>();
    private static final LinkedHashMap<Long, Integer> PENDING_FAILURES = new LinkedHashMap<>();
    private static final Map<Long, AudioDemandCallback> AUDIO_DEMAND_CALLBACKS = new HashMap<>();
    private static final LinkedHashMap<Long, Boolean> PENDING_AUDIO_DEMAND = new LinkedHashMap<>();
    private static final Map<Long, FirstFrameCallback> FIRST_FRAME_CALLBACKS = new HashMap<>();
    private static final LinkedHashMap<Long, Boolean> PENDING_FIRST_FRAMES = new LinkedHashMap<>();

    static {
        boolean loaded = false;
        try {
            System.loadLibrary("mirage_scene");
            loaded = true;
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to load libmirage_scene.so", e);
        }
        AVAILABLE = loaded;
    }

    private SceneNative() {}

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static void registerFailureCallback(long handle, FailureCallback cb) {
        if (handle == 0L || cb == null) {
            return;
        }
        final Integer earlyFailure;
        synchronized (CALLBACK_LOCK) {
            earlyFailure = PENDING_FAILURES.remove(handle);
            if (earlyFailure == null) {
                FAILURE_CALLBACKS.put(handle, cb);
            } else {
                FAILURE_CALLBACKS.remove(handle);
            }
        }
        if (earlyFailure != null) {
            cb.onRenderFailure(earlyFailure);
        }
    }

    public static void unregisterFailureCallback(long handle) {
        if (handle == 0L) {
            return;
        }
        synchronized (CALLBACK_LOCK) {
            FAILURE_CALLBACKS.remove(handle);
            PENDING_FAILURES.remove(handle);
        }
    }

    public static void registerAudioDemandCallback(long handle, AudioDemandCallback cb) {
        if (handle == 0L || cb == null) {
            return;
        }
        final Boolean earlyDemand;
        synchronized (CALLBACK_LOCK) {
            AUDIO_DEMAND_CALLBACKS.put(handle, cb);
            earlyDemand = PENDING_AUDIO_DEMAND.remove(handle);
        }
        if (earlyDemand != null) {
            cb.onAudioDemandChanged(earlyDemand);
        }
    }

    public static void unregisterAudioDemandCallback(long handle) {
        if (handle == 0L) {
            return;
        }
        synchronized (CALLBACK_LOCK) {
            AUDIO_DEMAND_CALLBACKS.remove(handle);
            PENDING_AUDIO_DEMAND.remove(handle);
        }
    }

    public static void registerFirstFrameCallback(long handle, FirstFrameCallback cb) {
        if (handle == 0L || cb == null) {
            return;
        }
        final boolean alreadyPresented;
        synchronized (CALLBACK_LOCK) {
            alreadyPresented = PENDING_FIRST_FRAMES.remove(handle) != null;
            if (!alreadyPresented) {
                FIRST_FRAME_CALLBACKS.put(handle, cb);
            } else {
                FIRST_FRAME_CALLBACKS.remove(handle);
            }
        }
        if (alreadyPresented) {
            cb.onFirstFrame();
        }
    }

    public static void unregisterFirstFrameCallback(long handle) {
        if (handle == 0L) {
            return;
        }
        synchronized (CALLBACK_LOCK) {
            FIRST_FRAME_CALLBACKS.remove(handle);
            PENDING_FIRST_FRAMES.remove(handle);
        }
    }

    private static void evictOldestIfFull(LinkedHashMap<Long, ?> pending, long incomingHandle) {
        if (pending.size() >= MAX_PENDING_CALLBACKS && !pending.containsKey(incomingHandle)) {
            final Iterator<Long> oldest = pending.keySet().iterator();
            if (oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            }
        }
    }

    // Invoked asynchronously from native scene load threads via SceneBridge ensureBridgeJni().
    static void onNativeAudioDemand(long handle, boolean needed) {
        if (handle == 0L) {
            return;
        }
        final AudioDemandCallback cb;
        synchronized (CALLBACK_LOCK) {
            cb = AUDIO_DEMAND_CALLBACKS.get(handle);
            if (cb == null) {
                evictOldestIfFull(PENDING_AUDIO_DEMAND, handle);
                PENDING_AUDIO_DEMAND.put(handle, needed);
            }
        }
        if (cb != null) {
            cb.onAudioDemandChanged(needed);
        }
    }

    // Invoked asynchronously from native render/main threads via SceneBridge ensureBridgeJni().
    static void onNativeFirstFrame(long handle) {
        if (handle == 0L) {
            return;
        }
        final FirstFrameCallback cb;
        synchronized (CALLBACK_LOCK) {
            cb = FIRST_FRAME_CALLBACKS.remove(handle);
            if (cb == null) {
                evictOldestIfFull(PENDING_FIRST_FRAMES, handle);
                PENDING_FIRST_FRAMES.put(handle, Boolean.TRUE);
            }
        }
        if (cb != null) {
            cb.onFirstFrame();
        }
    }

    // Invoked asynchronously from native Vulkan threads via SceneBridge ensureBridgeJni().
    static void onNativeRenderFailure(long handle, int vkResult) {
        if (handle == 0L) {
            return;
        }
        final FailureCallback cb;
        synchronized (CALLBACK_LOCK) {
            cb = FAILURE_CALLBACKS.remove(handle);
            if (cb == null) {
                evictOldestIfFull(PENDING_FAILURES, handle);
                PENDING_FAILURES.put(handle, vkResult);
            }
        }
        if (cb != null) {
            cb.onRenderFailure(vkResult);
        }
    }

    /** Sets the global engine {@code rstd::log} verbosity level ({@code LOG_OFF..LOG_TRACE}). */
    public static native void nativeSetLogLevel(int level);

    /** Forces software BC1/BC2/BC3 to RGBA8 decoding when true (for device-fallback testing). */
    public static native void nativeSetForceSwBc(boolean force);

    /**
     * Configures the native low-end GPU/RAM profile mode: {@link #LOW_END_MODE_ON} forces low-end
     * limits, {@link #LOW_END_MODE_AUTO} falls back to GPU-name auto-detection in
     * {@code Device::Create}, and {@link #LOW_END_MODE_OFF} explicitly disables low-end limits.
     */
    public static native void nativeSetLowEndProfile(int mode);

    /**
     * Enables full-quality offline baking (HDR render targets, full bloom, MSAA, uncapped
     * particle counts and textures, full-quality ETC2) while preserving low-memory safety valves
     * when {@link #nativeSetLowEndProfile(int)} is {@link #LOW_END_MODE_ON}.
     */
    public static native void nativeSetFullQualityBake(boolean fullQuality);

    /** Returns the last initialized Vulkan physical device name, or {@code null} if unknown. */
    public static native String nativeGetLastGpuName();

    /** Creates and starts a native {@code SceneWallpaper} renderer bound to {@code surface}. */
    public static native long nativeStart(
            Surface surface,
            int width,
            int height,
            String pkgPath,
            String assetsDir,
            String cacheDir,
            int fps,
            boolean muted,
            float volume,
            int fillMode,
            boolean startPaused,
            boolean warmFirstFrame);

    /** Synchronously tears down the renderer and releases its {@code ANativeWindow}. */
    public static native void nativeStop(long handle);

    /** Pauses or resumes scene ticking and rendering. */
    public static native void nativeSetPaused(long handle, boolean paused);

    /** Dispatches a normalized touch event ({@code x01, y01 in [0, 1]}) to the scene. */
    public static native void nativeTouch(long handle, float x01, float y01, int action);

    /** Updates the target frame rate cap ({@code [5, 240]}). */
    public static native void nativeSetFps(long handle, int fps);

    /** Updates audio mute state for the running scene. */
    public static native void nativeSetMuted(long handle, boolean muted);

    /** Returns true when the scene's native audio output stream is currently open. */
    public static native boolean nativeIsAudioActive(long handle);

    /** Updates audio gain ({@code [0.0, 1.0]}) for the running scene. */
    public static native void nativeSetVolume(long handle, float volume);

    /** Updates normalized parallax offset ({@code x, y in [0, 1]}). */
    public static native void nativeSetPosition(long handle, float x, float y);

    /** Atomically updates preview zoom ({@code >= 1.0}) and normalized pan ({@code x, y in [0, 1]}). */
    public static native void nativeSetViewport(long handle, float zoom, float x, float y);

    /** Returns the loaded scene's authored content aspect ratio ({@code width / height}), or {@code 0}. */
    public static native float nativeGetContentAspect(long handle);

    /** Returns true when the loaded scene permits vertical cropping under {@code FILL_ASPECT_CROP}. */
    public static native boolean nativeAllowsVerticalCrop(long handle);

    /** Updates runtime scene fill mode ({@code FILL_STRETCH}, {@code FILL_ASPECT_FIT}, {@code FILL_ASPECT_CROP}). */
    public static native void nativeSetFillMode(long handle, int fillMode);

    /** Sets a runtime Wallpaper Engine user property ({@code setUserPropertyRaw}). */
    public static native void nativeSetUserProperty(long handle, String key, String rawValue);

    /** Enables or disables external 64-band stereo audio spectrum injection. */
    public static native void nativeSetAudioSpectrumEnabled(long handle, boolean enabled);

    /** Pushes 64-band left and right normalized spectrum bins ({@code [0, 1]}). */
    public static native void nativeSetAudioSpectrum(long handle, float[] left64, float[] right64);

    /** Returns true once the loaded scene declares audio spectrum usage. */
    public static native boolean nativeUsesAudioSpectrum(long handle);

    /** Trims unused native GPU/mesh allocations and persists pipeline cache. */
    public static native void nativeTrimMemory(long handle);

    /** Opens an offscreen Vulkan bake session for deterministic offline frame capture. */
    public static native long nativeBakeOpen(
            String pkgPath,
            String assetsDir,
            String cacheDir,
            int width,
            int height,
            int fps,
            boolean muted,
            float volume,
            int fillMode,
            String[] propKeys,
            String[] propValues,
            float positionX,
            float positionY);

    /**
     * Opens an offscreen Vulkan bake session with separated shared shader/pipeline cache and
     * script-storage directory plus optional AHardwareBuffer zero-copy export.
     */
    public static native long nativeBakeOpenEx(
            String pkgPath,
            String assetsDir,
            String cacheDir,
            String scriptStorageDir,
            int width,
            int height,
            int fps,
            boolean muted,
            float volume,
            int fillMode,
            String[] propKeys,
            String[] propValues,
            float positionX,
            float positionY,
            boolean enableAhbExport);

    /** Returns true if the offscreen bake session failed or was closed before/during rendering. */
    public static native boolean nativeBakeHasFailed(long handle);

    /** Waits up to {@code timeoutMs} for the offscreen scene to become ready. */
    public static native boolean nativeBakeWaitReady(long handle, int timeoutMs);

    /** Returns the offscreen bake scene's authored content aspect ratio ({@code width / height}), or {@code 0}. */
    public static native float nativeBakeGetContentAspect(long handle);

    /** Returns true if the loaded offline bake scene has at least one active audio stream. */
    public static native boolean nativeBakeHasAudio(long handle);

    /** Returns the number of AHardwareBuffer export slots available, or {@code 0} when unavailable. */
    public static native int nativeBakeAhbSlotCount(long handle);

    /** Signals cancellation to any in-flight native warmup or offline frame render. */
    public static native void nativeBakeCancel(long handle);

    /**
     * Runs a batch of offline warmup frames natively without frame readback. Returns {@code 0} on
     * success, {@code -5} if cancelled, or {@code < 0} on error.
     */
    public static native int nativeBakeWarmup(
            long handle,
            int warmupFrames,
            double startTimeSec,
            double stepSec,
            boolean includeAudio,
            int fps);

    /**
     * Renders one offline frame, copying RGBA8888 into {@code outRgbaDirect} and returning the
     * number of PCM16 stereo shorts written into {@code outAudioPcm16} (or {@code < 0} on failure).
     */
    public static native int nativeBakeRenderFrame(
            long handle,
            double timeSec,
            double stepSec,
            int audioFrames,
            ByteBuffer outRgbaDirect,
            short[] outAudioPcm16);

    /**
     * Submits one pipelined offline frame directly into {@code ahbSlot}, consuming
     * {@code releaseFenceFd}, writing the exported Vulkan completion sync FD into
     * {@code outSyncFdArr[0]}, and returning PCM16 shorts written (or {@code < 0} on failure).
     */
    public static native int nativeBakeRenderAhbFrame(
            long handle,
            double timeSec,
            double stepSec,
            int audioFrames,
            int ahbSlot,
            int releaseFenceFd,
            short[] outAudioPcm16,
            int[] outSyncFdArr);

    /** Attaches a native EGL/GLES2 zero-copy AHB blitter to {@code surface} on the calling thread. */
    public static native boolean nativeBakeAttachAhbEncoder(
            long handle,
            Surface surface,
            int encodeWidth,
            int encodeHeight,
            boolean rotate90);

    /**
     * Presents {@code ahbSlot} to the attached MediaCodec surface with GPU-side sync wait on
     * {@code vkSyncFd} and deterministic timestamp {@code ptsNs}. Returns a release sync FD
     * ({@code >= 0}), {@code -1} if already synchronized, or {@code -2} on error.
     */
    public static native int nativeBakePresentAhbFrame(
            long handle,
            int ahbSlot,
            int vkSyncFd,
            long ptsNs,
            ByteBuffer previewRgbaDirect,
            int[] outPreviewDims);

    /** Detaches and releases the native EGL/GLES2 blitter on the same thread that attached it. */
    public static native void nativeBakeDetachAhbEncoder(long handle);

    /** Drains all in-flight offscreen Vulkan frames before teardown. */
    public static native void nativeBakeFlush(long handle);

    /** Safely closes a native sync file descriptor if non-negative. */
    public static native void nativeBakeCloseFd(int fd);

    /** Tears down an offscreen Vulkan bake session and releases native resources. */
    public static native void nativeBakeClose(long handle);
}
