package cn.mirage.scene;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;

import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Isolated {@code :scene_bake} service rendering Scene and Web wallpapers into low-power SDR MP4
 * video wallpapers. Supports both bound IPC execution from {@link WallpaperBakeClient} (when the
 * caller is already a foreground service) and direct foreground service launches.
 */
public final class WallpaperBakeService extends Service {
    public static final String ACTION_START = "cn.mirage.scene.action.START_BAKE";
    public static final String ACTION_CANCEL = "cn.mirage.scene.action.CANCEL_BAKE";
    public static final String EXTRA_START_FOREGROUND = "cn.mirage.scene.extra.START_FOREGROUND";

    static final int MSG_START_BAKE = 1;
    static final int MSG_CANCEL_BAKE = 2;
    static final int MSG_BAKE_EVENT = 3;
    static final int EVENT_ACCEPTED = 1;
    static final int EVENT_BUSY = 2;
    static final int EVENT_INVALID = 3;
    static final int EVENT_FINISHED = 4;
    static final String KEY_JOB_ID = "job_id";

    private static final String TAG = "MirageScene";
    private static final DedicatedProcessLifecycle PROCESS_LIFECYCLE =
            DedicatedProcessLifecycle.forSuffix(":scene_bake");
    private static final String CHANNEL_ID = "mirage_bake";
    private static final int NOTIF_ID = 29041;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "MirageWallpaperBake");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService stateExecutor = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "MirageBakeState");
        t.setDaemon(true);
        return t;
    });
    private final Object stateLock = new Object();
    private final Object notificationLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean timedOut = new AtomicBoolean(false);
    private volatile boolean foregroundActive = false;
    private boolean activeFromCommand = false;
    private Messenger activeReplyTo = null;
    private volatile PendingIntent cachedLaunchIntent = null;
    private volatile Thread activeWorkerThread = null;
    private int latestStartId = -1;
    private String activeTitle = "";
    private String activeJobId = "";
    private WallpaperBakeConfig activeConfig = null;
    private Messenger incomingMessenger = null;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(SceneLocale.wrapContext(newBase));
    }

    private String currentActiveTitle() {
        return activeTitle != null && !activeTitle.isEmpty()
                ? activeTitle
                : SceneLocale.tr("壁纸", "Wallpaper");
    }

    private static final class IncomingHandler extends Handler {
        private final WeakReference<WallpaperBakeService> serviceRef;

        IncomingHandler(WallpaperBakeService service) {
            super(Looper.getMainLooper());
            this.serviceRef = new WeakReference<>(service);
        }

        @Override
        public void handleMessage(Message msg) {
            final WallpaperBakeService service = serviceRef.get();
            if (service == null) {
                return;
            }
            if (msg.what == MSG_START_BAKE) {
                final WallpaperBakeConfig cfg = WallpaperBakeConfig.fromBundle(msg.getData());
                service.handleBindStart(msg.replyTo, cfg);
            } else if (msg.what == MSG_CANCEL_BAKE) {
                service.requestCancel();
            } else {
                super.handleMessage(msg);
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        PROCESS_LIFECYCLE.onComponentStarted();
        incomingMessenger = new Messenger(new IncomingHandler(this));
        final NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.mirage_bake_channel_name),
                    NotificationManager.IMPORTANCE_LOW));
        }
        try {
            final Intent launchIntent = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launchIntent != null) {
                final int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
                cachedLaunchIntent = PendingIntent.getActivity(this, 0, launchIntent, flags);
            }
        } catch (RuntimeException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        if (incomingMessenger == null) {
            incomingMessenger = new Messenger(new IncomingHandler(this));
        }
        return incomingMessenger.getBinder();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SceneLocale.syncFromContext(this);
        final String action = intent != null ? intent.getAction() : null;
        final WallpaperBakeConfig config =
                ACTION_START.equals(action) ? WallpaperBakeConfig.fromIntent(intent) : null;
        final boolean expectForeground =
                intent == null || intent.getBooleanExtra(EXTRA_START_FOREGROUND, true);

        final String jobId;
        synchronized (stateLock) {
            latestStartId = startId;
            if (ACTION_CANCEL.equals(action)) {
                requestCancelLocked();
                if (running.get()) {
                    activeFromCommand = true;
                } else {
                    final int cancelStartId = startId;
                    try {
                        executor.execute(() -> {
                            try {
                                final WallpaperBakeState existing = WallpaperBakeState.load(
                                        WallpaperBakeState.statusFile(WallpaperBakeService.this));
                                if (existing.isRunning()) {
                                    new WallpaperBakeState(
                                            existing.getJobId(),
                                            WallpaperBakeState.STATE_CANCELLED,
                                            existing.getWallpaperType(),
                                            existing.getSourceId(),
                                            existing.getTitle(),
                                            "",
                                            SceneLocale.tr("已取消壁纸烘焙", "Wallpaper bake cancelled"),
                                            0,
                                            0,
                                            System.currentTimeMillis(),
                                            existing.isMpkgBake(),
                                            0)
                                            .save(WallpaperBakeService.this);
                                }
                            } finally {
                                synchronized (stateLock) {
                                    if (!running.get()) {
                                        stopSelf(cancelStartId);
                                    }
                                }
                            }
                        });
                    } catch (RuntimeException rejected) {
                        stopSelf(startId);
                    }
                }
                return START_NOT_STICKY;
            }

            if (!ACTION_START.equals(action) || config == null || !config.isValid()) {
                if (ACTION_START.equals(action) && expectForeground) {
                    // Always satisfy startForegroundService() contract even if another job is finishing.
                    promoteToForeground(
                            running.get() ? currentActiveTitle() : SceneLocale.tr("壁纸", "Wallpaper"),
                            running.get()
                                    ? SceneLocale.tr("正在执行烘焙任务…", "Baking task in progress…")
                                    : SceneLocale.tr("参数无效，正在结束…", "Invalid parameters; finishing…"),
                            0,
                            0,
                            true);
                }
                if (running.get()) {
                    activeFromCommand = true;
                } else {
                    if (ACTION_START.equals(action)) {
                        stopForegroundAndCancelNotification();
                    }
                    stopSelf(startId);
                }
                return START_NOT_STICKY;
            }

            if (!running.compareAndSet(false, true)) {
                if (expectForeground) {
                    // Satisfy startForegroundService() contract even when rejecting a duplicate start.
                    promoteToForeground(
                            currentActiveTitle(),
                            SceneLocale.tr("正在执行烘焙任务…", "Baking task in progress…"),
                            0,
                            0,
                            true);
                    activeFromCommand = true;
                }
                Log.w(TAG, "Bake start ignored: another bake job is already running");
                return START_NOT_STICKY;
            }
            jobId = resolveJobId(config);
            activeTitle = config.getTitle();
            activeJobId = jobId;
            activeConfig = config;
            activeFromCommand = true;
            activeReplyTo = null;
            cancelled.set(false);
            timedOut.set(false);
        }

        if (!promoteToForeground(
                config.getTitle(),
                SceneLocale.tr("准备开始烘焙…", "Preparing to start bake…"),
                0,
                100,
                true)) {
            if (expectForeground) {
                publishFailureAsync(
                        jobId,
                        config,
                        SceneLocale.tr(
                                "系统限制前台服务启动，请回到前台后重试",
                                "Foreground service blocked by system; return to the app and retry"));
                synchronized (stateLock) {
                    running.set(false);
                    activeJobId = "";
                    activeConfig = null;
                    activeFromCommand = false;
                    stopSelf(latestStartId);
                }
                return START_NOT_STICKY;
            }
            Log.w(TAG, "WallpaperBakeService continuing without foreground notification (startService fallback)");
        }

        enqueueBakeExecution(jobId, config, null);
        return START_NOT_STICKY;
    }

    private void handleBindStart(Messenger replyTo, WallpaperBakeConfig config) {
        SceneLocale.syncFromContext(this);
        if (config == null || !config.isValid()) {
            sendReplyEvent(replyTo, EVENT_INVALID, "");
            return;
        }
        final String jobId;
        synchronized (stateLock) {
            if (!running.compareAndSet(false, true)) {
                sendReplyEvent(replyTo, EVENT_BUSY, "");
                return;
            }
            jobId = resolveJobId(config);
            activeTitle = config.getTitle();
            activeJobId = jobId;
            activeConfig = config;
            activeFromCommand = false;
            activeReplyTo = replyTo;
            cancelled.set(false);
            timedOut.set(false);
        }
        sendReplyEvent(replyTo, EVENT_ACCEPTED, jobId);
        enqueueBakeExecution(jobId, config, replyTo);
    }

    private void enqueueBakeExecution(String jobId, WallpaperBakeConfig config, Messenger replyTo) {
        DevicePerformanceProfile.requestHiddenWallpaperYield(this);
        try {
            executor.execute(() -> {
                activeWorkerThread = Thread.currentThread();
                try {
                    WallpaperBakeRunner.run(
                            WallpaperBakeService.this,
                            jobId,
                            config,
                            cancelled,
                            timedOut,
                            (state, progress, total, message) -> {
                                if (!cancelled.get() && !timedOut.get() && foregroundActive) {
                                    updateNotification(
                                            config.getTitle(), message, progress, total, total <= 0);
                                }
                            });
                } finally {
                    activeWorkerThread = null;
                    final boolean stopCommandService;
                    final int stopStartId;
                    final Messenger finishedReply;
                    synchronized (stateLock) {
                        running.set(false);
                        activeJobId = "";
                        activeConfig = null;
                        stopCommandService = activeFromCommand;
                        stopStartId = latestStartId;
                        activeFromCommand = false;
                        finishedReply = activeReplyTo != null ? activeReplyTo : replyTo;
                        activeReplyTo = null;
                        if (stopCommandService || foregroundActive) {
                            stopForegroundAndCancelNotification();
                        }
                        if (stopCommandService) {
                            stopSelf(stopStartId);
                        }
                    }
                    sendReplyEvent(finishedReply, EVENT_FINISHED, jobId);
                }
            });
        } catch (RejectedExecutionException rejected) {
            Log.e(TAG, "Failed to enqueue bake job", rejected);
            publishFailureAsync(
                    jobId,
                    config,
                    SceneLocale.tr("烘焙任务调度失败，请重试", "Failed to schedule bake task; please retry"));
            final Messenger finishedReply;
            synchronized (stateLock) {
                running.set(false);
                activeJobId = "";
                activeConfig = null;
                final boolean stopCommandService = activeFromCommand;
                activeFromCommand = false;
                finishedReply = activeReplyTo != null ? activeReplyTo : replyTo;
                activeReplyTo = null;
                stopForegroundAndCancelNotification();
                if (stopCommandService) {
                    stopSelf(latestStartId);
                }
            }
            sendReplyEvent(finishedReply, EVENT_FINISHED, jobId);
        }
    }

    private static String resolveJobId(WallpaperBakeConfig config) {
        final String rawJobId = !config.getJobId().isEmpty()
                ? config.getJobId()
                : UUID.randomUUID().toString();
        return WallpaperBakeRunner.sanitizeJobId(rawJobId);
    }

    private void requestCancel() {
        synchronized (stateLock) {
            requestCancelLocked();
        }
    }

    private void requestCancelLocked() {
        cancelled.set(true);
        final Thread worker = activeWorkerThread;
        if (worker != null) {
            worker.interrupt();
        }
    }

    private static void sendReplyEvent(Messenger replyTo, int eventCode, String jobId) {
        if (replyTo == null) {
            return;
        }
        final Message msg = Message.obtain(null, MSG_BAKE_EVENT, eventCode, 0);
        if (jobId != null && !jobId.isEmpty()) {
            final Bundle b = new Bundle();
            b.putString(KEY_JOB_ID, jobId);
            msg.setData(b);
        }
        try {
            replyTo.send(msg);
        } catch (RemoteException ignored) {
            // Ignored: remote peer or IPC endpoint disconnected.
        }
    }

    private void publishFailureAsync(String jobId, WallpaperBakeConfig config, String message) {
        try {
            stateExecutor.execute(() ->
                    WallpaperBakeRunner.publishFailureState(this, jobId, config, message));
        } catch (RejectedExecutionException ignored) {
            // Ignored: executor is already shut down.
        }
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "WallpaperBakeService FGS timeout (startId=" + startId + ", type=" + fgsType + ")");
        timedOut.set(true);
        cancelled.set(true);
        final Thread worker = activeWorkerThread;
        if (worker != null) {
            worker.interrupt();
        }
        // Atomically stop foreground + prevent any late progress callback from re-posting an ongoing notification.
        stopForegroundAndCancelNotification();
        final String timedOutJobId;
        final WallpaperBakeConfig timedOutConfig;
        synchronized (stateLock) {
            timedOutJobId = activeJobId;
            timedOutConfig = activeConfig;
        }
        if (timedOutConfig != null && timedOutJobId != null && !timedOutJobId.isEmpty()) {
            try {
                stateExecutor.execute(() -> WallpaperBakeRunner.publishTimeoutFailure(
                        this,
                        timedOutJobId,
                        timedOutConfig,
                        SceneLocale.tr(
                                "后台烘焙超时，已被系统终止，请重试",
                                "Background bake timed out and was stopped by the system; please retry")));
            } catch (RejectedExecutionException ignored) {
                // Ignored: executor is already shut down.
            }
        }
        // Always call unconditional stopSelf() on Android 15+ FGS timeout; passing a stale startId
        // can become a no-op if a later onStartCommand arrived and trigger RemoteServiceException.
        stopSelf();
    }

    @Override
    public void onDestroy() {
        cancelled.set(true);
        final Thread worker = activeWorkerThread;
        if (worker != null) {
            worker.interrupt();
        }
        executor.shutdownNow();
        stateExecutor.shutdown();
        super.onDestroy();
        PROCESS_LIFECYCLE.onComponentDestroyed(stateExecutor, executor);
    }

    // Runtime SDK check uses the parameter so Lint cannot see the API 35 guard directly.
    @SuppressLint("InlinedApi")
    static int resolveForegroundServiceType(int sdkInt) {
        if (sdkInt >= 35) {
            return ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING;
        }
        if (sdkInt >= 34) {
            return ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        }
        return 0;
    }

    private boolean promoteToForeground(
            String title, String contentText, int progress, int total, boolean indeterminate) {
        synchronized (notificationLock) {
            final Notification notification =
                    buildNotification(title, contentText, progress, total, indeterminate);
            final int primaryType = resolveForegroundServiceType(Build.VERSION.SDK_INT);
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, notification, primaryType);
                foregroundActive = true;
                return true;
            } catch (RuntimeException primaryError) {
                if (Build.VERSION.SDK_INT >= 35
                        && primaryType != ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) {
                    Log.w(TAG, "WallpaperBakeService mediaProcessing startForeground rejected; retrying dataSync",
                            primaryError);
                    try {
                        ServiceCompat.startForeground(
                                this,
                                NOTIF_ID,
                                notification,
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                        foregroundActive = true;
                        return true;
                    } catch (RuntimeException fallbackError) {
                        foregroundActive = false;
                        Log.e(TAG, "WallpaperBakeService dataSync fallback startForeground rejected", fallbackError);
                        return false;
                    }
                }
                foregroundActive = false;
                Log.e(TAG, "WallpaperBakeService startForeground rejected", primaryError);
                return false;
            }
        }
    }

    private void stopForegroundAndCancelNotification() {
        synchronized (notificationLock) {
            foregroundActive = false;
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            final NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                try {
                    nm.cancel(NOTIF_ID);
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }
    }

    private void updateNotification(
            String title, String contentText, int progress, int total, boolean indeterminate) {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(
                        this, android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        synchronized (notificationLock) {
            if (!foregroundActive || cancelled.get() || timedOut.get() || !running.get()) {
                return;
            }
            final NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(title, contentText, progress, total, indeterminate));
            }
        }
    }

    private Notification buildNotification(
            String title, String contentText, int progress, int total, boolean indeterminate) {
        final Intent cancelIntent = new Intent(this, WallpaperBakeService.class)
                .setAction(ACTION_CANCEL);
        final int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        final PendingIntent cancelPi = PendingIntent.getService(this, 1, cancelIntent, flags);

        final Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mirage_bake)
                .setContentTitle(getString(R.string.mirage_bake_notif_title, title))
                .setContentText(contentText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        null,
                        getString(R.string.mirage_bake_notif_cancel),
                        cancelPi)
                        .build());

        final PendingIntent launchPi = cachedLaunchIntent;
        if (launchPi != null) {
            builder.setContentIntent(launchPi);
        }
        if (total > 0) {
            builder.setProgress(total, Math.max(0, Math.min(total, progress)), indeterminate);
        } else {
            builder.setProgress(0, 0, true);
        }
        return builder.build();
    }

    static void cleanupAbandonedStaging(File localRoot) {
        cleanupAbandonedStaging(localRoot, System.currentTimeMillis());
    }

    static void cleanupAbandonedStaging(File localRoot, long nowMs) {
        WallpaperBakeRunner.cleanupAbandonedStaging(localRoot, nowMs);
    }
}
