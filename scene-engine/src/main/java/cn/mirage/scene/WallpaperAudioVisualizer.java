package cn.mirage.scene;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.audiofx.Visualizer;
import android.os.Handler;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Captures global mix FFT data via {@link Visualizer} (session 0) on-demand when an interactive
 * {@code scene} or {@code web} wallpaper requests live audio spectrum reactivity.
 */
public final class WallpaperAudioVisualizer {
    interface Listener {
        void onSpectrum(float[] left64, float[] right64);
    }

    static final int BANDS = 64;
    private static final String TAG = "MirageScene";
    private static final int PREFERRED_CAPTURE_SIZE = 512;
    private static final int MAX_CAPTURE_RATE_MILLIHZ = 20_000;
    private static final float DECAY_FACTOR = 0.82f;
    private static final float SNAP_EPS = 1e-3f;
    private static final float[] WEIGHT_LUT = new float[BANDS];

    static {
        for (int i = 0; i < BANDS; i++) {
            WEIGHT_LUT[i] = (float) (2.0d - Math.exp((1.0d - (i / 63.0d)) - 0.5d));
        }
    }

    private final Context context;
    private final Handler mainHandler;
    private final Listener listener;
    private final Object spectrumLock = new Object();
    private final float[] scratch64 = new float[BANDS];
    private final float[] smoothed64 = new float[BANDS];
    private final float[] pendingBands64 = new float[BANDS];
    private final float[] dispatchCopy64 = new float[BANDS];
    private final AtomicBoolean dispatchPending = new AtomicBoolean(false);
    private final Runnable dispatchRunnable = this::dispatchOnMain;

    private volatile boolean running = false;
    private boolean lastDispatchedAllZero = false;
    private Visualizer visualizer;

    WallpaperAudioVisualizer(Context context, Handler mainHandler, Listener listener) {
        this.context = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        this.mainHandler = mainHandler;
        this.listener = listener;
    }

    public static boolean hasAudioPermission(Context context) {
        if (context == null) {
            return false;
        }
        return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    static void convertFftTo64Bands(byte[] fft, float[] out64, float[] smoothed64) {
        if (out64 == null || out64.length < BANDS) {
            return;
        }
        if (fft == null || fft.length == 0) {
            for (int i = 0; i < BANDS; i++) {
                float v = 0.0f;
                if (smoothed64 != null && smoothed64.length >= BANDS) {
                    v = smoothed64[i] * DECAY_FACTOR;
                    if (v < SNAP_EPS || !Float.isFinite(v)) {
                        v = 0.0f;
                    }
                    smoothed64[i] = v;
                }
                out64[i] = v;
            }
            return;
        }
        for (int i = 0; i < BANDS; i++) {
            final int idx = (i + 2) * 2;
            float raw = 0.0f;
            if (idx + 1 < fft.length) {
                final float re = fft[idx];
                final float im = fft[idx + 1];
                final float mag2 = (re * re) + (im * im);
                final float logVal = mag2 > 0.0f ? ((float) Math.log10(mag2)) * 0.35f : 0.0f;
                final float weight = WEIGHT_LUT[i];
                raw = Math.max(0.0f, Math.min(1.0f, logVal * weight));
            }
            if (smoothed64 != null && smoothed64.length >= BANDS) {
                float v = Math.max(raw, smoothed64[i] * DECAY_FACTOR);
                if (v < SNAP_EPS || !Float.isFinite(v)) {
                    v = 0.0f;
                }
                smoothed64[i] = v;
                out64[i] = v;
            } else {
                out64[i] = raw;
            }
        }
    }

    boolean start() {
        if (running && visualizer != null) {
            return true;
        }
        if (!hasAudioPermission(context) || mainHandler == null) {
            return false;
        }
        Visualizer created = null;
        try {
            created = new Visualizer(0);
            created.setEnabled(false);
            int captureSize = PREFERRED_CAPTURE_SIZE;
            final int[] range = Visualizer.getCaptureSizeRange();
            if (range != null && range.length >= 2) {
                captureSize = Math.max(range[0], Math.min(range[1], captureSize));
            }
            final int captureStatus = created.setCaptureSize(captureSize);
            if (captureStatus != Visualizer.SUCCESS) {
                Log.w(TAG, "Visualizer setCaptureSize(" + captureSize + ") returned status="
                        + captureStatus);
            }
            try {
                created.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED);
            } catch (NoSuchMethodError | RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
            try {
                created.setMeasurementMode(Visualizer.MEASUREMENT_MODE_NONE);
            } catch (NoSuchMethodError | RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
            final int maxRate = Visualizer.getMaxCaptureRate();
            if (maxRate <= 0) {
                Log.w(TAG, "Visualizer max capture rate invalid: " + maxRate);
                safeRelease(created);
                return false;
            }
            final int rate = Math.min(MAX_CAPTURE_RATE_MILLIHZ, maxRate);
            final int status = created.setDataCaptureListener(
                    new Visualizer.OnDataCaptureListener() {
                        @Override
                        public void onWaveFormDataCapture(
                                Visualizer v, byte[] waveform, int samplingRate) {
                        }

                        @Override
                        public void onFftDataCapture(
                                Visualizer v, byte[] fft, int samplingRate) {
                            handleFftCapture(fft);
                        }
                    },
                    rate,
                    false,
                    true);
            if (status != Visualizer.SUCCESS) {
                Log.w(TAG, "Visualizer setDataCaptureListener returned status=" + status);
                safeRelease(created);
                return false;
            }
            synchronized (spectrumLock) {
                lastDispatchedAllZero = false;
            }
            running = true;
            final int enableStatus = created.setEnabled(true);
            if (enableStatus != Visualizer.SUCCESS) {
                Log.w(TAG, "Visualizer setEnabled(true) returned status=" + enableStatus);
                running = false;
                safeRelease(created);
                return false;
            }
            visualizer = created;
            return true;
        } catch (RuntimeException | LinkageError e) {
            Log.w(TAG, "Audio Visualizer unavailable: " + e.getMessage());
            running = false;
            safeRelease(created);
            return false;
        }
    }

    void stop() {
        running = false;
        dispatchPending.set(false);
        if (mainHandler != null) {
            mainHandler.removeCallbacks(dispatchRunnable);
        }
        final Visualizer existing = visualizer;
        visualizer = null;
        safeRelease(existing);
        synchronized (spectrumLock) {
            Arrays.fill(smoothed64, 0.0f);
            Arrays.fill(pendingBands64, 0.0f);
            Arrays.fill(scratch64, 0.0f);
            lastDispatchedAllZero = false;
        }
    }

    static boolean isAllZero(float[] bands) {
        if (bands == null) {
            return true;
        }
        final int len = Math.min(bands.length, BANDS);
        for (int i = 0; i < len; i++) {
            if (bands[i] != 0.0f) {
                return false;
            }
        }
        return true;
    }

    private void handleFftCapture(byte[] fft) {
        if (!running) {
            return;
        }
        final boolean shouldDispatch;
        synchronized (spectrumLock) {
            convertFftTo64Bands(fft, scratch64, smoothed64);
            final boolean allZero = isAllZero(scratch64);
            if (allZero && lastDispatchedAllZero) {
                shouldDispatch = false;
            } else {
                lastDispatchedAllZero = allZero;
                System.arraycopy(scratch64, 0, pendingBands64, 0, BANDS);
                shouldDispatch = true;
            }
        }
        if (shouldDispatch && mainHandler != null && dispatchPending.compareAndSet(false, true)) {
            if (!mainHandler.post(dispatchRunnable)) {
                dispatchPending.set(false);
            }
        }
    }

    private void dispatchOnMain() {
        dispatchPending.set(false);
        if (!running || listener == null) {
            return;
        }
        synchronized (spectrumLock) {
            System.arraycopy(pendingBands64, 0, dispatchCopy64, 0, BANDS);
        }
        listener.onSpectrum(dispatchCopy64, dispatchCopy64);
    }

    private static void safeRelease(Visualizer v) {
        if (v == null) {
            return;
        }
        try {
            v.setEnabled(false);
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
        try {
            v.release();
        } catch (RuntimeException ignored) {
            // Ignored: best-effort cleanup.
        }
    }
}
