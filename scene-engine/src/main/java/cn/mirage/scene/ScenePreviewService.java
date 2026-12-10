package cn.mirage.scene;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.util.Log;

import androidx.core.os.BundleCompat;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Isolated bound service running in {@code :scene_preview} that renders lightweight offscreen Vulkan
 * frames for dialog alignment previews and streams them via double-buffered {@link SharedMemory},
 * keeping Vulkan initialization, shader compilation, and native teardown off the main UI process.
 */
public final class ScenePreviewService extends Service {
    static final int SLOT_COUNT = 2;
    static final int PREVIEW_FPS = 15;

    static final int MSG_START_PREVIEW = 1;
    static final int MSG_STOP_PREVIEW = 2;
    static final int MSG_SET_PAUSED = 3;
    static final int MSG_FRAME_ACK = 4;
    static final int MSG_FRAME_READY = 10;
    static final int MSG_PREVIEW_ERROR = 11;

    static final String KEY_SOURCE_PATH = "source_path";
    static final String KEY_SOURCE_ID = "source_id";
    static final String KEY_WIDTH = "width";
    static final String KEY_HEIGHT = "height";
    static final String KEY_SHARED_MEMORY = "shared_memory";
    static final String KEY_ASPECT = "aspect";
    static final String KEY_REASON = "reason";

    private static final String TAG = "MirageScene";
    private static final DedicatedProcessLifecycle PROCESS_LIFECYCLE =
            DedicatedProcessLifecycle.forSuffix(":scene_preview");
    private static final int MIN_PREVIEW_DIM = 64;
    private static final int MAX_PREVIEW_DIM = 640;

    private final ExecutorService previewExecutor = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "MirageSceneAlignPreview");
        t.setDaemon(true);
        return t;
    });

    private Messenger incomingMessenger;
    private volatile PreviewSession activeSession;

    private static final class PreviewSession {
        final int sessionId;
        final String sourcePath;
        final String sourceId;
        final int width;
        final int height;
        final SharedMemory sharedMemory;
        final Messenger replyTo;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean paused = new AtomicBoolean(false);
        final Object syncLock = new Object();
        final boolean[] slotBusy = new boolean[SLOT_COUNT];

        PreviewSession(
                int sessionId,
                String sourcePath,
                String sourceId,
                int width,
                int height,
                SharedMemory sharedMemory,
                Messenger replyTo) {
            this.sessionId = sessionId;
            this.sourcePath = sourcePath;
            this.sourceId = sourceId;
            this.width = width;
            this.height = height;
            this.sharedMemory = sharedMemory;
            this.replyTo = replyTo;
        }

        void cancel() {
            cancelled.set(true);
            synchronized (syncLock) {
                syncLock.notifyAll();
            }
        }

        void setPaused(boolean p) {
            paused.set(p);
            synchronized (syncLock) {
                syncLock.notifyAll();
            }
        }

        void releaseSlot(int slot) {
            if (slot < 0 || slot >= SLOT_COUNT) {
                return;
            }
            synchronized (syncLock) {
                slotBusy[slot] = false;
                syncLock.notifyAll();
            }
        }
    }

    private static final class IncomingHandler extends Handler {
        private final WeakReference<ScenePreviewService> serviceRef;

        IncomingHandler(ScenePreviewService service) {
            super(Looper.getMainLooper());
            this.serviceRef = new WeakReference<>(service);
        }

        @Override
        public void handleMessage(Message msg) {
            final ScenePreviewService service = serviceRef.get();
            if (service == null) {
                return;
            }
            switch (msg.what) {
                case MSG_START_PREVIEW:
                    service.handleStartPreview(msg.arg1, msg.replyTo, msg.getData());
                    break;
                case MSG_STOP_PREVIEW:
                    service.handleStopPreview(msg.arg1);
                    break;
                case MSG_SET_PAUSED:
                    service.handleSetPaused(msg.arg1, msg.arg2 != 0);
                    break;
                case MSG_FRAME_ACK:
                    service.handleFrameAck(msg.arg1, msg.arg2);
                    break;
                default:
                    super.handleMessage(msg);
                    break;
            }
        }
    }

    static boolean isValidPreviewGeometry(int width, int height, long sharedMemBytes) {
        if (width < MIN_PREVIEW_DIM || height < MIN_PREVIEW_DIM
                || width > MAX_PREVIEW_DIM || height > MAX_PREVIEW_DIM
                || (width & 1) != 0 || (height & 1) != 0) {
            return false;
        }
        final long required = (long) width * (long) height * 4L * SLOT_COUNT;
        return sharedMemBytes >= required;
    }

    /** Computes bounded wall-clock delta in seconds so slow or bursty frames keep real-time speed. */
    static double computeStepDeltaSec(long lastWallMs, long nowMs, double fallbackStepSec) {
        if (lastWallMs <= 0L || nowMs <= lastWallMs) {
            return fallbackStepSec;
        }
        final double elapsedSec = (nowMs - lastWallMs) / 1000.0;
        return Math.max(1.0 / 120.0, Math.min(0.25, elapsedSec));
    }

    static long computeRemainingWaitMs(long deadlineMs, long nowMs) {
        return Math.max(0L, deadlineMs - nowMs);
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(SceneLocale.wrapContext(newBase));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        PROCESS_LIFECYCLE.onComponentStarted();
        DevicePerformanceProfile.requestHiddenWallpaperYield(this);
        DevicePerformanceProfile.syncNativeProfile(this);
        incomingMessenger = new Messenger(new IncomingHandler(this));
    }

    @Override
    public IBinder onBind(Intent intent) {
        if (incomingMessenger == null) {
            incomingMessenger = new Messenger(new IncomingHandler(this));
        }
        return incomingMessenger.getBinder();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        cancelActiveSession();
        return false;
    }

    @Override
    public void onDestroy() {
        cancelActiveSession();
        previewExecutor.shutdown();
        super.onDestroy();
        PROCESS_LIFECYCLE.onComponentDestroyed(previewExecutor);
    }

    private void cancelActiveSession() {
        final PreviewSession prev = activeSession;
        activeSession = null;
        if (prev != null) {
            prev.cancel();
        }
    }

    private void handleStopPreview(int sessionId) {
        final PreviewSession cur = activeSession;
        if (cur != null && (sessionId <= 0 || cur.sessionId == sessionId)) {
            activeSession = null;
            cur.cancel();
        }
    }

    private void handleSetPaused(int sessionId, boolean paused) {
        final PreviewSession cur = activeSession;
        if (cur != null && (sessionId <= 0 || cur.sessionId == sessionId)) {
            cur.setPaused(paused);
        }
    }

    private void handleFrameAck(int sessionId, int slot) {
        final PreviewSession cur = activeSession;
        if (cur != null && cur.sessionId == sessionId) {
            cur.releaseSlot(slot);
        }
    }

    private void handleStartPreview(int sessionId, Messenger replyTo, Bundle data) {
        SceneLocale.syncFromContext(this);
        cancelActiveSession();
        if (data == null) {
            return;
        }
        data.setClassLoader(SharedMemory.class.getClassLoader());
        final SharedMemory shm = BundleCompat.getParcelable(data, KEY_SHARED_MEMORY, SharedMemory.class);
        if (replyTo == null) {
            if (shm != null) {
                shm.close();
            }
            return;
        }
        final String sourcePath = data.getString(KEY_SOURCE_PATH, "");
        final String sourceId = data.getString(KEY_SOURCE_ID, "");
        final int width = data.getInt(KEY_WIDTH, 0);
        final int height = data.getInt(KEY_HEIGHT, 0);

        if (sessionId <= 0
                || sourcePath.isEmpty()
                || shm == null
                || !isValidPreviewGeometry(width, height, shm.getSize())) {
            if (shm != null) {
                shm.close();
            }
            sendError(replyTo, sessionId, SceneLocale.tr("预览参数无效", "Invalid preview parameters"));
            return;
        }

        final PreviewSession session = new PreviewSession(
                sessionId, sourcePath, sourceId, width, height, shm, replyTo);
        activeSession = session;
        try {
            previewExecutor.execute(() -> runPreviewSession(session));
        } catch (RuntimeException rejected) {
            if (activeSession == session) {
                activeSession = null;
            }
            shm.close();
            sendError(replyTo, sessionId, SceneLocale.tr("场景实时预览调度失败", "Failed to schedule live scene preview"));
        }
    }

    private void runPreviewSession(PreviewSession session) {
        long nativeHandle = 0L;
        ByteBuffer mapped = null;
        try {
            if (session.cancelled.get()) {
                return;
            }
            if (!SceneNative.isAvailable()) {
                sendError(session.replyTo, session.sessionId,
                        SceneLocale.tr("当前设备不支持原生场景引擎", "Native scene engine is not supported on this device"));
                return;
            }
            mapped = session.sharedMemory.mapReadWrite();
            final Context appCtx = getApplicationContext() != null ? getApplicationContext() : this;
            final File assetsDir = SceneAssets.ensure(appCtx, null);
            final File cacheDir = new File(appCtx.getCacheDir(), "scene-cache");
            if (!cacheDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                cacheDir.mkdirs();
            }
            final Map<String, String> overrides = ScenePropertyStore.load(
                    appCtx, ScenePropertyStore.sceneKey(session.sourceId, session.sourcePath));
            final String[] propKeys = new String[overrides.size()];
            final String[] propVals = new String[overrides.size()];
            int idx = 0;
            for (Map.Entry<String, String> entry : overrides.entrySet()) {
                propKeys[idx] = entry.getKey() != null ? entry.getKey() : "";
                propVals[idx] = entry.getValue() != null ? entry.getValue() : "";
                idx++;
            }

            if (session.cancelled.get()) {
                return;
            }
            final int previewFps = DevicePerformanceProfile.scenePreviewFps(appCtx);
            final long frameIntervalMs = 1000L / Math.max(1, previewFps);
            DevicePerformanceProfile.syncNativeProfile(appCtx);
            nativeHandle = SceneNative.nativeBakeOpen(
                    session.sourcePath,
                    assetsDir.getAbsolutePath(),
                    cacheDir.getAbsolutePath(),
                    session.width,
                    session.height,
                    previewFps,
                    true,
                    0.0f,
                    SceneConfig.FILL_ASPECT_FIT,
                    propKeys,
                    propVals,
                    0.5f,
                    0.5f);
            if (nativeHandle == 0L) {
                sendError(session.replyTo, session.sessionId,
                        SceneLocale.tr("场景实时预览初始化失败", "Failed to initialize live scene preview"));
                return;
            }

            final long readyDeadline = SystemClock.elapsedRealtime()
                    + DevicePerformanceProfile.previewReadyTimeoutMs(appCtx);
            while (!session.cancelled.get() && !SceneNative.nativeBakeWaitReady(nativeHandle, 100)) {
                if (SceneNative.nativeBakeHasFailed(nativeHandle)) {
                    sendError(session.replyTo, session.sessionId,
                            SceneLocale.tr("场景实时预览渲染初始化失败", "Failed to initialize live scene preview renderer"));
                    return;
                }
                if (SystemClock.elapsedRealtime() >= readyDeadline) {
                    sendError(session.replyTo, session.sessionId,
                            SceneLocale.tr("场景实时预览加载超时", "Live scene preview load timed out"));
                    return;
                }
            }
            if (session.cancelled.get()) {
                return;
            }
            DevicePerformanceProfile.captureNativeGpuRenderer(appCtx);

            final float contentAspect = SceneNative.nativeBakeGetContentAspect(nativeHandle);
            final int frameBytes = session.width * session.height * 4;
            final ByteBuffer[] slotSlices = new ByteBuffer[SLOT_COUNT];
            boolean directShm = mapped.isDirect() && !mapped.isReadOnly();
            for (int i = 0; i < SLOT_COUNT; i++) {
                final int offset = i * frameBytes;
                final ByteBuffer dup = mapped.duplicate();
                dup.position(offset);
                dup.limit(offset + frameBytes);
                slotSlices[i] = dup.slice();
                if (!slotSlices[i].isDirect() || slotSlices[i].isReadOnly()) {
                    directShm = false;
                }
            }
            final ByteBuffer localRgba = directShm ? null : ByteBuffer.allocateDirect(frameBytes);
            final double defaultStepSec = 1.0 / (double) Math.max(1, previewFps);
            double simTimeSec = 0.0;
            long lastStepWallMs = 0L;
            int frameIdx = 0;

            while (!session.cancelled.get()) {
                boolean wasPaused = false;
                synchronized (session.syncLock) {
                    while (session.paused.get() && !session.cancelled.get()) {
                        wasPaused = true;
                        try {
                            session.syncLock.wait(250L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
                if (wasPaused) {
                    lastStepWallMs = 0L;
                }
                if (session.cancelled.get()) {
                    return;
                }

                final int slot = frameIdx % SLOT_COUNT;
                final long slotDeadline = SystemClock.elapsedRealtime() + 400L;
                boolean slotFree;
                synchronized (session.syncLock) {
                    while (session.slotBusy[slot] && !session.cancelled.get()) {
                        final long remain = slotDeadline - SystemClock.elapsedRealtime();
                        if (remain <= 0L) {
                            break;
                        }
                        try {
                            session.syncLock.wait(remain);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    slotFree = !session.slotBusy[slot];
                }
                if (session.cancelled.get()) {
                    return;
                }
                if (!slotFree) {
                    continue;
                }

                final long frameStartMs = SystemClock.elapsedRealtime();
                final double stepSec;
                if (frameIdx == 0 || lastStepWallMs <= 0L) {
                    stepSec = defaultStepSec;
                    if (frameIdx > 0) {
                        simTimeSec += stepSec;
                    }
                } else {
                    stepSec = computeStepDeltaSec(lastStepWallMs, frameStartMs, defaultStepSec);
                    simTimeSec += stepSec;
                }
                lastStepWallMs = frameStartMs;

                final ByteBuffer targetBuf = directShm ? slotSlices[slot] : localRgba;
                targetBuf.clear();
                final int rc = SceneNative.nativeBakeRenderFrame(
                        nativeHandle,
                        simTimeSec,
                        stepSec,
                        0,
                        targetBuf,
                        null);
                if (session.cancelled.get()) {
                    return;
                }
                if (rc < 0) {
                    sendError(session.replyTo, session.sessionId,
                            SceneLocale.trf(
                            "场景实时预览渲染中断 (code=%d)", "Live scene preview rendering interrupted (code=%d)", rc));
                    return;
                }

                if (!directShm) {
                    localRgba.position(0).limit(frameBytes);
                    final ByteBuffer slice = slotSlices[slot];
                    slice.clear();
                    slice.put(localRgba);
                }

                synchronized (session.syncLock) {
                    if (session.cancelled.get()) {
                        return;
                    }
                    session.slotBusy[slot] = true;
                }
                if (!sendFrameReady(
                        session.replyTo,
                        session.sessionId,
                        slot,
                        session.width,
                        session.height,
                        frameIdx == 0 ? contentAspect : 0.0f)) {
                    return;
                }

                frameIdx++;
                final long nextFrameDeadlineMs = frameStartMs + frameIntervalMs;
                synchronized (session.syncLock) {
                    while (!session.cancelled.get() && !session.paused.get()) {
                        final long remainMs = computeRemainingWaitMs(
                                nextFrameDeadlineMs, SystemClock.elapsedRealtime());
                        if (remainMs <= 0L) {
                            break;
                        }
                        try {
                            session.syncLock.wait(remainMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            }
        } catch (ErrnoException e) {
            Log.w(TAG, "ScenePreviewService SharedMemory map failed", e);
            if (!session.cancelled.get()) {
                sendError(session.replyTo, session.sessionId,
                        SceneLocale.tr("共享预览内存映射失败", "Failed to map shared preview memory"));
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "ScenePreviewService render loop failed", e);
            if (!session.cancelled.get()) {
                final String reason = e.getMessage() != null && !e.getMessage().isEmpty()
                        ? e.getMessage()
                        : SceneLocale.tr("场景实时预览不可用", "Live scene preview unavailable");
                sendError(session.replyTo, session.sessionId, reason);
            }
        } finally {
            if (nativeHandle != 0L) {
                SceneNative.nativeBakeClose(nativeHandle);
            }
            if (mapped != null) {
                try {
                    SharedMemory.unmap(mapped);
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            try {
                session.sharedMemory.close();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    private static boolean sendFrameReady(
            Messenger replyTo, int sessionId, int slot, int width, int height, float aspect) {
        final Message msg = Message.obtain(null, MSG_FRAME_READY, sessionId, slot);
        final Bundle b = new Bundle();
        b.putInt(KEY_WIDTH, width);
        b.putInt(KEY_HEIGHT, height);
        b.putFloat(KEY_ASPECT, aspect);
        msg.setData(b);
        try {
            replyTo.send(msg);
            return true;
        } catch (RemoteException e) {
            return false;
        }
    }

    private static void sendError(Messenger replyTo, int sessionId, String reason) {
        if (replyTo == null) {
            return;
        }
        final Message msg = Message.obtain(null, MSG_PREVIEW_ERROR, sessionId, 0);
        final Bundle b = new Bundle();
        b.putString(KEY_REASON, reason != null
                ? reason : SceneLocale.tr("实时预览不可用", "Live preview unavailable"));
        msg.setData(b);
        try {
            replyTo.send(msg);
        } catch (RemoteException ignored) {
            // Ignored: remote peer or IPC endpoint disconnected.
        }
    }
}
