package cn.mirage.scene;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Synchronous coordinator that executes an offline bake job via a bound connection to
 * {@link WallpaperBakeService} ({@code :scene_bake}), and seamlessly falls back to running
 * {@link WallpaperBakeRunner} in the caller's already-foreground host service process if the OS/OEM
 * prevents binding or launching {@code :scene_bake}.
 */
public final class WallpaperBakeClient {
    public interface ProgressListener {
        void onProgress(WallpaperBakeState state);
    }

    public static final class Session {
        final AtomicBoolean cancelled;
        private volatile Runnable cancelHook;

        public Session() {
            this(new AtomicBoolean(false));
        }

        public Session(AtomicBoolean cancelled) {
            this.cancelled = cancelled != null ? cancelled : new AtomicBoolean(false);
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public void cancel() {
            cancelled.set(true);
            final Runnable hook = cancelHook;
            if (hook != null) {
                hook.run();
            }
        }

        void setCancelHook(Runnable hook) {
            this.cancelHook = hook;
            if (cancelled.get() && hook != null) {
                hook.run();
            }
        }
    }

    private static final String TAG = "MirageScene";
    private static final long BIND_CONNECT_TIMEOUT_MS = 8_000L;
    private static final long IPC_ACK_TIMEOUT_MS = 12_000L;
    private static final long BAKE_JOB_TIMEOUT_MS = 25L * 60_000L;
    public static final long BAKE_PREPARE_STALL_MS = 110_000L;
    public static final long BAKE_PROGRESS_STALL_MS = 60_000L;
    private static final long CANCEL_WAIT_TIMEOUT_MS = 2_500L;

    public static boolean isProgressStalled(String bakeState, long idleMs) {
        final long limit = (bakeState == null
                || bakeState.isEmpty()
                || WallpaperBakeState.STATE_PREPARING.equals(bakeState))
                ? BAKE_PREPARE_STALL_MS
                : BAKE_PROGRESS_STALL_MS;
        return idleMs >= limit;
    }

    private WallpaperBakeClient() {
    }

    public static WallpaperBakeState runBake(
            Context context,
            WallpaperBakeConfig config,
            AtomicBoolean cancelled,
            ProgressListener progressListener) {
        return runBake(context, config, new Session(cancelled), progressListener);
    }

    public static WallpaperBakeState runBake(
            Context context,
            WallpaperBakeConfig config,
            Session session,
            ProgressListener progressListener) {
        final Session activeSession = session != null ? session : new Session();
        if (context == null || config == null || !config.isValid()) {
            return new WallpaperBakeState(
                    "",
                    WallpaperBakeState.STATE_FAILED,
                    SceneConfig.TYPE_SCENE,
                    "",
                    "",
                    "",
                    SceneLocale.tr("烘焙参数无效", "Invalid bake parameters"),
                    0,
                    0,
                    System.currentTimeMillis(),
                    false,
                    0);
        }
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        final WallpaperBakeConfig normalizedConfig = ensureJobId(config);
        final String jobId = normalizedConfig.getJobId();
        if (activeSession.isCancelled()) {
            return cancelledSnapshot(jobId, normalizedConfig);
        }

        final BindConnectionState ipcState = new BindConnectionState();

        final HandlerThread replyThread = new HandlerThread("MirageBakeClientReply");
        replyThread.start();
        final Messenger replyMessenger = new Messenger(
                new Handler(replyThread.getLooper(), msg -> {
                    if (msg.what == WallpaperBakeService.MSG_BAKE_EVENT) {
                        ipcState.onEvent(msg.arg1);
                        return true;
                    }
                    return false;
                }));

        final ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                ipcState.onConnected(new Messenger(service));
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                ipcState.onDisconnected();
            }

            @Override
            public void onBindingDied(ComponentName name) {
                ipcState.onDisconnected();
            }

            @Override
            public void onNullBinding(ComponentName name) {
                ipcState.onConnectFailed();
            }
        };

        final BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                ipcState.wakeWaiters();
            }
        };

        boolean bound = false;
        boolean receiverRegistered = false;
        try {
            ContextCompat.registerReceiver(
                    appCtx,
                    receiver,
                    new IntentFilter(WallpaperBakeState.ACTION_BAKE_STATE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
            receiverRegistered = true;

            activeSession.setCancelHook(() -> {
                final Messenger m = ipcState.messengerAndWake();
                if (!sendCancel(m)) {
                    WallpaperBakeLauncher.cancelBake(appCtx);
                }
            });

            final Intent bindIntent = new Intent(appCtx, WallpaperBakeService.class);
            try {
                bound = appCtx.bindService(
                        bindIntent,
                        conn,
                        Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
            } catch (RuntimeException e) {
                Log.w(TAG, "bindService(:scene_bake) threw: " + e.getMessage());
                bound = false;
            }

            if (bound) {
                final long connectDeadline = SystemClock.elapsedRealtime() + BIND_CONNECT_TIMEOUT_MS;
                synchronized (ipcState) {
                    while (!ipcState.connected
                            && !ipcState.connectFailed
                            && !activeSession.isCancelled()) {
                        final long remain = connectDeadline - SystemClock.elapsedRealtime();
                        if (remain <= 0L) {
                            break;
                        }
                        try {
                            ipcState.wait(remain);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            activeSession.cancelled.set(true);
                            break;
                        }
                    }
                }
            }

            final Messenger boundMessenger = ipcState.boundMessenger();

            if (boundMessenger == null) {
                // Binding never succeeded (OEM restricted :scene_bake launch or timed out before connect).
                if (receiverRegistered) {
                    try {
                        appCtx.unregisterReceiver(receiver);
                    } catch (IllegalArgumentException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                    receiverRegistered = false;
                }
                if (bound) {
                    try {
                        appCtx.unbindService(conn);
                    } catch (IllegalArgumentException | IllegalStateException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                    bound = false;
                }
                if (activeSession.isCancelled()) {
                    return cancelledSnapshot(jobId, normalizedConfig);
                }
                Log.w(TAG, "Unable to bind :scene_bake; running bake in host service process");
                final Thread bakeThread = Thread.currentThread();
                activeSession.setCancelHook(bakeThread::interrupt);
                try {
                    return WallpaperBakeRunner.run(
                            appCtx,
                            jobId,
                            normalizedConfig,
                            activeSession.cancelled,
                            new AtomicBoolean(false),
                            (state, progress, total, message) -> {
                                if (progressListener != null) {
                                    progressListener.onProgress(new WallpaperBakeState(
                                            jobId,
                                            state,
                                            normalizedConfig.getWallpaperType(),
                                            normalizedConfig.getSourceId(),
                                            normalizedConfig.getTitle(),
                                            "",
                                            message,
                                            progress,
                                            total,
                                            System.currentTimeMillis(),
                                            normalizedConfig.hasCustomOutputDir(),
                                            android.os.Process.myPid()));
                                }
                            });
                } finally {
                    activeSession.setCancelHook(null);
                    if (activeSession.isCancelled()) {
                        Thread.interrupted();
                    }
                }
            }

            // Send MSG_START_BAKE over the active bound IPC channel.
            final Message startMsg = Message.obtain(null, WallpaperBakeService.MSG_START_BAKE);
            startMsg.replyTo = replyMessenger;
            startMsg.setData(normalizedConfig.toBundle());
            try {
                boundMessenger.send(startMsg);
            } catch (RemoteException e) {
                Log.w(TAG, "Failed to send MSG_START_BAKE to :scene_bake", e);
                ipcState.markLostAfterConnect();
            }

            final long startMs = SystemClock.elapsedRealtime();
            long lastProgressAtMs = startMs;
            String lastProgressState = "";
            String lastEmissionKey = "";
            while (true) {
                if (activeSession.isCancelled() || Thread.currentThread().isInterrupted()) {
                    return handleClientCancelled(
                            appCtx, boundMessenger, jobId, normalizedConfig, ipcState, progressListener);
                }

                final WallpaperBakeState state = WallpaperBakeState.load(appCtx);
                if (jobId.equals(state.getJobId())) {
                    final String emissionKey = state.getState() + "|"
                            + state.getProgress() + "|" + state.getTotal() + "|" + state.getMessage();
                    if (!emissionKey.equals(lastEmissionKey)) {
                        lastEmissionKey = emissionKey;
                        lastProgressAtMs = SystemClock.elapsedRealtime();
                        lastProgressState = state.getState();
                        if (progressListener != null) {
                            progressListener.onProgress(state);
                        }
                    }
                    if (state.isTerminal()) {
                        return state;
                    }
                }

                final int evt;
                final boolean disconnected;
                synchronized (ipcState) {
                    evt = ipcState.eventCode;
                    disconnected = ipcState.lostAfterConnect;
                }

                if (evt == WallpaperBakeService.EVENT_BUSY) {
                    return failedSnapshot(
                            jobId, normalizedConfig,
                            SceneLocale.tr(
                                    "已有壁纸烘焙任务正在进行，请等待完成后重试",
                                    "Another wallpaper bake task is in progress; wait for it to finish"));
                }
                if (evt == WallpaperBakeService.EVENT_INVALID) {
                    return failedSnapshot(
                            jobId, normalizedConfig,
                            SceneLocale.tr("烘焙参数无效", "Invalid bake parameters"));
                }

                if (disconnected || evt == WallpaperBakeService.EVENT_FINISHED) {
                    SystemClock.sleep(200L);
                    final WallpaperBakeState recheck = WallpaperBakeState.load(appCtx);
                    if (jobId.equals(recheck.getJobId()) && recheck.isTerminal()) {
                        if (progressListener != null) {
                            progressListener.onProgress(recheck);
                        }
                        return recheck;
                    }
                    if (disconnected) {
                        return WallpaperBakeRunner.publishFailureState(
                                appCtx,
                                jobId,
                                normalizedConfig,
                                SceneLocale.tr(
                                        "离线烘焙进程异常退出，请降低分辨率后重试",
                                        "Offline bake process exited unexpectedly; lower resolution and retry"));
                    }
                    return WallpaperBakeRunner.publishFailureState(
                            appCtx, jobId, normalizedConfig,
                            SceneLocale.tr(
                                    "离线烘焙任务未返回结果，请重试",
                                    "Offline bake task did not return a result; please retry"));
                }

                final long nowMs = SystemClock.elapsedRealtime();
                final long elapsedMs = nowMs - startMs;
                if (evt == 0 && !jobId.equals(state.getJobId()) && elapsedMs > IPC_ACK_TIMEOUT_MS) {
                    sendCancel(boundMessenger);
                    return WallpaperBakeRunner.publishFailureState(
                            appCtx, jobId, normalizedConfig,
                            SceneLocale.tr(
                                    "离线烘焙服务未响应，请重试",
                                    "Offline bake service did not respond; please retry"));
                }
                if ((evt != 0 || jobId.equals(state.getJobId()))
                        && isProgressStalled(lastProgressState, nowMs - lastProgressAtMs)) {
                    if (!sendCancel(boundMessenger)) {
                        WallpaperBakeLauncher.cancelBake(appCtx);
                    }
                    return WallpaperBakeRunner.publishFailureState(
                            appCtx, jobId, normalizedConfig,
                            SceneLocale.tr(
                                    "离线烘焙卡住超时，已自动跳过",
                                    "Offline bake stalled and was skipped automatically"));
                }
                if (elapsedMs > BAKE_JOB_TIMEOUT_MS) {
                    sendCancel(boundMessenger);
                    return WallpaperBakeRunner.publishFailureState(
                            appCtx, jobId, normalizedConfig,
                            SceneLocale.tr("离线场景烘焙超时", "Offline scene bake timed out"));
                }

                synchronized (ipcState) {
                    try {
                        ipcState.wait(500L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        activeSession.cancelled.set(true);
                    }
                }
            }
        } finally {
            activeSession.setCancelHook(null);
            if (receiverRegistered) {
                try {
                    appCtx.unregisterReceiver(receiver);
                } catch (IllegalArgumentException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (bound) {
                try {
                    appCtx.unbindService(conn);
                } catch (IllegalArgumentException | IllegalStateException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            replyThread.quitSafely();
        }
    }

    private static final class BindConnectionState {
        boolean connected;
        boolean connectFailed;
        boolean lostAfterConnect;
        int eventCode;
        Messenger serviceMessenger;

        synchronized void onEvent(int code) {
            eventCode = code;
            notifyAll();
        }

        synchronized void onConnected(Messenger messenger) {
            serviceMessenger = messenger;
            connected = true;
            notifyAll();
        }

        synchronized void onDisconnected() {
            if (connected) {
                lostAfterConnect = true;
            } else {
                connectFailed = true;
            }
            serviceMessenger = null;
            notifyAll();
        }

        synchronized void onConnectFailed() {
            connectFailed = true;
            notifyAll();
        }

        synchronized void markLostAfterConnect() {
            lostAfterConnect = true;
            notifyAll();
        }

        synchronized void wakeWaiters() {
            notifyAll();
        }

        synchronized Messenger messengerAndWake() {
            notifyAll();
            return serviceMessenger;
        }

        synchronized Messenger boundMessenger() {
            return connected ? serviceMessenger : null;
        }
    }

    private static WallpaperBakeState handleClientCancelled(
            Context appCtx,
            Messenger serviceMessenger,
            String jobId,
            WallpaperBakeConfig config,
            BindConnectionState ipcState,
            ProgressListener progressListener) {
        if (!sendCancel(serviceMessenger)) {
            WallpaperBakeLauncher.cancelBake(appCtx);
        }
        final long deadline = SystemClock.elapsedRealtime() + CANCEL_WAIT_TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            final WallpaperBakeState state = WallpaperBakeState.load(appCtx);
            if (jobId.equals(state.getJobId()) && state.isTerminal()) {
                if (progressListener != null) {
                    progressListener.onProgress(state);
                }
                return state;
            }
            synchronized (ipcState) {
                if (ipcState.lostAfterConnect) {
                    break;
                }
                try {
                    ipcState.wait(150L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        final WallpaperBakeState cancelled = cancelledSnapshot(jobId, config);
        if (!WallpaperBakeState.isWorkerLockHeld(appCtx)) {
            cancelled.save(appCtx);
        }
        if (progressListener != null) {
            progressListener.onProgress(cancelled);
        }
        return cancelled;
    }

    private static boolean sendCancel(Messenger serviceMessenger) {
        if (serviceMessenger == null) {
            return false;
        }
        try {
            serviceMessenger.send(Message.obtain(null, WallpaperBakeService.MSG_CANCEL_BAKE));
            return true;
        } catch (RemoteException ignored) {
            return false;
        }
    }

    private static WallpaperBakeConfig ensureJobId(WallpaperBakeConfig config) {
        final String existing = config.getJobId();
        final String clean = WallpaperBakeRunner.sanitizeJobId(
                !existing.isEmpty() ? existing : UUID.randomUUID().toString());
        return config.withJobId(clean);
    }

    private static WallpaperBakeState failedSnapshot(
            String jobId, WallpaperBakeConfig config, String reason) {
        return new WallpaperBakeState(
                jobId,
                WallpaperBakeState.STATE_FAILED,
                config.getWallpaperType(),
                config.getSourceId(),
                config.getTitle(),
                "",
                reason != null ? reason : "",
                0,
                0,
                System.currentTimeMillis(),
                config.hasCustomOutputDir(),
                0);
    }

    private static WallpaperBakeState cancelledSnapshot(String jobId, WallpaperBakeConfig config) {
        return new WallpaperBakeState(
                jobId,
                WallpaperBakeState.STATE_CANCELLED,
                config.getWallpaperType(),
                config.getSourceId(),
                config.getTitle(),
                "",
                SceneLocale.tr("已取消壁纸烘焙", "Wallpaper bake cancelled"),
                0,
                0,
                System.currentTimeMillis(),
                config.hasCustomOutputDir(),
                0);
    }
}
