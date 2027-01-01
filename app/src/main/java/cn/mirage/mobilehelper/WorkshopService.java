package cn.mirage.mobilehelper;

import android.Manifest;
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
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import androidx.core.content.ContextCompat;
import cn.mirage.scene.DevicePerformanceProfile;
import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.SceneEngineSupport;
import cn.mirage.scene.VideoWallpaperLauncher;
import cn.mirage.scene.WallpaperBakeClient;
import cn.mirage.scene.WallpaperBakeConfig;
import cn.mirage.scene.WallpaperBakeLauncher;
import cn.mirage.scene.WallpaperBakeState;
import cn.mirage.steam.WorkshopDownload;
import cn.mirage.mobilehelper.WorkshopTasks.Queue;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class WorkshopService extends Service {
    static final String DOWNLOAD = "cn.mirage.mobilehelper.DOWNLOAD_WORKSHOP";
    private static final String START_BATCH = "cn.mirage.mobilehelper.START_DOWNLOAD_BATCH";
    private static final String EXTRA_DIRECT = "batch_direct";
    static final String PAUSE = "cn.mirage.mobilehelper.PAUSE_WORKSHOP";
    static final String CANCEL = "cn.mirage.mobilehelper.CANCEL_WORKSHOP";
    static final String SKIP = "cn.mirage.mobilehelper.SKIP_WORKSHOP";
    static final String RESUME = "cn.mirage.mobilehelper.RESUME_WORKSHOP";
    static final String START_QUEUED = "cn.mirage.mobilehelper.START_QUEUED_WORKSHOP";
    static final String CANCEL_STANDALONE_BAKE = "cn.mirage.mobilehelper.CANCEL_STANDALONE_BAKE";
    static final String EXTRA_START_FOREGROUND = "start_foreground";
    private static final String SWITCHING_ZH = "正在切换任务…";
    private static final String SWITCHING_EN = "Switching tasks…";
    private static final String CANCELLING_ZH = "正在取消…";
    private static final String CANCELLING_EN = "Cancelling…";
    private static final String PAUSING_ZH = "正在暂停…";
    private static final String PAUSING_EN = "Pausing…";
    private static final String SKIPPING_ZH = "正在跳过当前任务…";
    private static final String SKIPPING_EN = "Skipping current task…";
    private static final String STALLED_ZH = "任务卡住超时，正在跳过…";
    private static final String STALLED_EN = "Task stalled; skipping…";
    private static final String WAITING_FOR_STEAM_ZH = "等待 Steam 登录后继续转换…";
    private static final String WAITING_FOR_STEAM_EN = "Waiting for Steam sign-in before resuming conversion…";

    static String switchingMessage() {
        return AppLocale.tr(SWITCHING_ZH, SWITCHING_EN);
    }

    static String cancellingMessage() {
        return AppLocale.tr(CANCELLING_ZH, CANCELLING_EN);
    }

    static String pausingMessage() {
        return AppLocale.tr(PAUSING_ZH, PAUSING_EN);
    }

    static String waitingForSteamMessage() {
        return AppLocale.tr(WAITING_FOR_STEAM_ZH, WAITING_FOR_STEAM_EN);
    }
    // Give an idle request time to finish cancellation and start bounded failover.
    static final long DOWNLOAD_STALL_MS = WorkshopDownload.REQUEST_IDLE_MS + 5_000L;
    static final long CONVERSION_STALL_MS = 90_000L;
    static final long BAKE_PREPARE_STALL_MS = 110_000L;
    static final long BAKE_STALL_MS = 60_000L;
    private static final long STALL_CHECK_INTERVAL_MS = 3_000L;
    private static final int MAX_START_ATTEMPTS = 12;
    private static final String CHANNEL = "workshop";
    // Distinct from PairingService (1), PeerSyncService (3), and WallpaperBakeService (29041).
    private static final int NOTIFICATION_ID = 2;
    private static final int COMPLETE_NOTIFICATION_BASE = 2000;
    private static final int COMPLETE_NOTIFICATION_SLOTS = 900;
    enum EnqueueResult { STARTED, QUEUED, DUPLICATE, FAILED }
    private record Active(WorkshopService owner, String key, long startedAtMs) {}
    private record Rate(String key, long bytesPerSecond, long sampledAt) {}
    private static final ConcurrentHashMap<Queue, Active> ACTIVE_KEYS = new ConcurrentHashMap<>();
    private static final Object BAKE_ENGINE_LOCK = new Object();
    private static boolean bakeEngineBusy;
    private static final long DATA_SYNC_COOLDOWN_MS = 60L * 60L * 1000L;
    private static volatile long sDataSyncCooldownUntilElapsedMs;
    private static volatile Rate rate;
    private static volatile WorkshopService service;
    static boolean running() { return !ACTIVE_KEYS.isEmpty(); }

    static boolean isActiveService() {
        WorkshopService current = service;
        return running() || (current != null && !current.destroyed);
    }

    static boolean running(Queue queue) { return ACTIVE_KEYS.containsKey(queue); }
    static boolean running(WorkshopTasks.Job job) {
        Active active = ACTIVE_KEYS.get(job.queue());
        return active != null && job.progressKey().equals(active.key());
    }
    /** Elapsed runtime in ms for an actively running job, or 0 if not running. */
    static long runningElapsedMs(WorkshopTasks.Job job) {
        if (job == null) {
            return 0L;
        }
        Active active = ACTIVE_KEYS.get(job.queue());
        if (active == null || !job.progressKey().equals(active.key())) {
            return 0L;
        }
        return Math.max(0L, SystemClock.elapsedRealtime() - active.startedAtMs());
    }
    static boolean isWorkerStalled(Queue queue, String bakeStage, long idleMs, boolean waitingExternal) {
        return isWorkerStalled(queue, bakeStage, idleMs, waitingExternal, BAKE_PREPARE_STALL_MS);
    }

    static boolean isWorkerStalled(
            Queue queue, String bakeStage, long idleMs, boolean waitingExternal, long bakePrepareStallMs) {
        if (waitingExternal || idleMs < 0L) {
            return false;
        }
        long limit = switch (queue) {
            case DOWNLOAD -> DOWNLOAD_STALL_MS;
            case CONVERSION -> CONVERSION_STALL_MS;
            case BAKE -> (bakeStage == null || bakeStage.isEmpty()
                    || WallpaperBakeState.STATE_PREPARING.equals(bakeStage))
                    ? Math.max(BAKE_PREPARE_STALL_MS, bakePrepareStallMs) : BAKE_STALL_MS;
        };
        return idleMs >= limit;
    }
    static boolean usingDownloadChannel() {
        WorkshopService current = service;
        return running(Queue.DOWNLOAD) || (current != null && current.conversions.downloadChannel != null);
    }
    static void downloadModeChanged() {
        WorkshopService current = service;
        if (current == null || current.destroyed) {
            return;
        }
        boolean direct = new DirectWorkshop(current).modeEnabled();
        current.downloads.pauseForMode(direct);
        current.conversions.pauseForMode(direct);
        current.downloads.startNext(null, null);
        current.refreshForeground();
    }

    static boolean startBatch(Context context, String key, boolean direct) {
        try {
            Intent intent = new Intent(context, WorkshopService.class).setAction(START_BATCH)
                    .putExtra("instance", key).putExtra(EXTRA_DIRECT, direct);
            return context.startForegroundService(intent) != null;
        } catch (RuntimeException rejected) {
            android.util.Log.w("MirageWorkshop", "Could not start the batch download service", rejected);
            return false;
        }
    }

    static void scheduleSteamDownloads(Context context) {
        if (running(Queue.DOWNLOAD) || new DirectWorkshop(context).modeEnabled()) {
            return;
        }
        var job = WorkshopTasks.steamDownloadToResume(context);
        if (job == null && WorkshopTasks.hasDeferredBatch(context)) {
            String key = WorkshopTasks.pendingBatchKey(WorkshopTasks.taskPreferences(context), false);
            if (key != null) {
                startBatch(context, key, false);
                return;
            }
        }
        Intent next;
        if (job != null) {
            next = command(context, RESUME, job);
        } else if (WorkshopTasks.hasStartableQueued(context, Queue.DOWNLOAD)) {
            next = new Intent(context, WorkshopService.class).setAction(DOWNLOAD);
        } else {
            return;
        }
        try { context.startForegroundService(next); }
        catch (RuntimeException backgroundStart) {
            // The persisted task remains available when the app returns to the foreground.
        }
    }
    static long downloadSpeed(WorkshopTasks.Job job) {
        Rate sample = rate;
        return sample != null && running(job) && sample.key().equals(job.progressKey())
                && SystemClock.elapsedRealtime() - sample.sampledAt() <= 4000L ? sample.bytesPerSecond() : 0;
    }

    static WorkshopDownload.Progress downloadEvents(
            StreamingVideo stream, String dependencyMessage,
            WorkshopDownload.PhaseConsumer report, Runnable onActivity) {
        return new WorkshopDownload.Progress() {
            private final AtomicLong dependencyBytes = new AtomicLong();

            @Override public void update(String phase, long done, long total) {
                update(null, phase, done, total);
            }

            @Override public void update(WorkshopDownload.Phase kind, String phase, long done, long total) {
                if (dependencyMessage == null) {
                    report.accept(kind, phase, done, total);
                    return;
                }
                // Dependency bytes keep the conversion alive without advancing its export percentage.
                // Parallel chunk callbacks can arrive out of order.
                if (kind == WorkshopDownload.Phase.DOWNLOADING
                        && done > dependencyBytes.getAndAccumulate(done, Math::max)) {
                    activity();
                }
                report.accept(null, kind == WorkshopDownload.Phase.SWITCHING_CDN ? phase : dependencyMessage, 0, 0);
            }

            @Override public void activity() {
                onActivity.run();
            }

            @Override public void verified(File file, long length, long offset, int bytes) {
                if (stream != null) {
                    stream.verified(file, length, offset, bytes);
                }
            }

            @Override public void onRangeRequester(WorkshopDownload.RangeRequester requester) {
                if (stream != null) {
                    stream.setRangeRequester(requester);
                }
            }
        };
    }

    static long scaleBakeToMpkgProgress(int bakeProgress, int bakeTotal, long previousScaled) {
        if (bakeTotal <= 0) {
            return -1L;
        }
        return Math.max(previousScaled, Math.min(950L, ((long) Math.max(0, bakeProgress) * 950L) / bakeTotal));
    }

    static long scaleMpkgPackageProgress(long written, long totalBytes, long previousScaled) {
        return Math.max(
                previousScaled,
                950L + (totalBytes > 0L ? Math.min(50L, (Math.max(0L, written) * 50L) / totalBytes) : 0L));
    }

    static EnqueueResult enqueueBake(Context context, WallpaperBakeConfig config) {
        return enqueueBake(context, config, false);
    }

    static EnqueueResult enqueueBake(
            Context context, WallpaperBakeConfig config, boolean exportVideoAfterBake) {
        if (context == null || config == null || !config.isValid()) {
            return EnqueueResult.FAILED;
        }
        String jobId = config.getJobId();
        WallpaperBakeConfig normalized = jobId.isEmpty()
                ? config.withJobId("bake-" + UUID.randomUUID())
                : config;
        WorkshopTasks.Job job = WorkshopTasks.Job.forBake(normalized, "");
        job.exportVideoAfterBake = exportVideoAfterBake;
        try {
            if (!WorkshopTasks.enqueue(context, job)) {
                return EnqueueResult.DUPLICATE;
            }
        } catch (RuntimeException error) {
            android.util.Log.e("MirageWorkshop", "Failed to enqueue bake job", error);
            return EnqueueResult.FAILED;
        }
        boolean alreadyBusy = running(Queue.BAKE);
        if (!startQueueService(context, DOWNLOAD)) {
            WorkshopTasks.cancelQueued(context, Queue.BAKE, job.progressKey());
            VideoWallpaperApplier.consumeAutoApplyAfterBake(context, job.progressKey());
            return EnqueueResult.FAILED;
        }
        return alreadyBusy ? EnqueueResult.QUEUED : EnqueueResult.STARTED;
    }

    private static boolean startQueueService(Context context, String action) {
        Intent fgs = new Intent(context, WorkshopService.class)
                .setAction(action)
                .putExtra(EXTRA_START_FOREGROUND, true);
        try {
            ContextCompat.startForegroundService(context, fgs);
            return true;
        } catch (RuntimeException fgsError) {
            android.util.Log.w(
                    "MirageWorkshop",
                    "startForegroundService rejected for " + action + "; falling back to startService", fgsError);
            Intent bg = new Intent(context, WorkshopService.class)
                    .setAction(action)
                    .putExtra(EXTRA_START_FOREGROUND, false);
            try {
                context.startService(bg);
                return true;
            } catch (RuntimeException startError) {
                android.util.Log.e("MirageWorkshop", "Failed to start service for " + action, startError);
                return false;
            }
        }
    }

    static void pauseActiveDownload() {
        WorkshopService current = service;
        if (current != null && !current.destroyed) {
            current.downloads.requestStop(false);
        }
    }

    static void cancelStandaloneBake(Context context) {
        if (context == null) {
            return;
        }
        WorkshopService current = service;
        if (current != null && !current.destroyed) {
            current.bakes.requestStop(true);
        }
        try {
            context.startService(new Intent(context, WorkshopService.class).setAction(CANCEL_STANDALONE_BAKE));
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
        if (current == null || !current.conversions.bakingToMpkg) {
            WallpaperBakeLauncher.cancelBake(context);
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Worker downloads = new Worker(Queue.DOWNLOAD);
    private final Worker conversions = new Worker(Queue.CONVERSION);
    private final Worker bakes = new Worker(Queue.BAKE);
    private ScheduledExecutorService stallWatchdog;
    private static final class ConversionLoginRequired extends IOException {
        ConversionLoginRequired() {
            super(AppLocale.tr(
                    "需要登录 Steam 下载基础场景，已自动跳过",
                    "Steam sign-in required to download base scene; skipped automatically"));
        }
    }
    private volatile boolean destroyed;
    private boolean foregroundStarted;
    private int latestStartId;
    private static volatile StreamingVideo preview;

    static StreamingVideo currentPreview() {
        return preview;
    }

    @Override public void onCreate() {
        super.onCreate();
        service = this;
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(
                        CHANNEL,
                        AppLocale.tr("创意工坊下载、转换与烘焙", "Workshop downloads, conversions & bakes"),
                        NotificationManager.IMPORTANCE_LOW));
        stallWatchdog = MirageExecutors.singleDaemonScheduledExecutor("MirageQueueWatchdog");
        stallWatchdog.scheduleWithFixedDelay(
                this::checkStalls, STALL_CHECK_INTERVAL_MS, STALL_CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }
    @Override public IBinder onBind(Intent intent) { return null; }

    private void checkStalls() {
        if (destroyed) {
            return;
        }
        downloads.checkStall();
        conversions.checkStall();
        bakes.checkStall();
    }

    private Worker workerFor(Queue queue) {
        return switch (queue) {
            case DOWNLOAD -> downloads;
            case CONVERSION -> conversions;
            case BAKE -> bakes;
        };
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        latestStartId = startId;
        String action = intent.getAction();
        boolean expectForeground = intent.getBooleanExtra(EXTRA_START_FOREGROUND, true);
        // Every new service instance must call startForeground when started via startForegroundService.
        if (!foregroundStarted && (DOWNLOAD.equals(action) || START_BATCH.equals(action) || START_QUEUED.equals(action)
                || RESUME.equals(action))) {
            if (!tryStartForeground(preparingNotification()) && expectForeground) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
        }
        if (CANCEL_STANDALONE_BAKE.equals(action)) {
            bakes.requestStop(true);
            if (!conversions.bakingToMpkg) {
                WallpaperBakeLauncher.cancelBake(this);
            }
            refreshForeground();
            return START_NOT_STICKY;
        }
        String key = intent.getStringExtra("instance");
        if (START_BATCH.equals(action)) {
            if (key != null && intent.hasExtra(EXTRA_DIRECT)) {
                downloads.startNext(null, key, intent.getBooleanExtra(EXTRA_DIRECT, false));
            }
            refreshForeground();
            return START_NOT_STICKY;
        }
        Worker worker = null;
        String queueName = intent.getStringExtra("queue");
        if (queueName != null) {
            try { worker = workerFor(Queue.valueOf(queueName)); }
            catch (IllegalArgumentException ignored) {
                // Ignored: invalid input falls back to default.
            }
        }
        if (worker == null) {
            worker = intent.getBooleanExtra("conversion", false) ? conversions : downloads;
            if (key != null && !intent.hasExtra("conversion")) {
                // Existing notification intents only carry the task key.
                for (Queue lane : Queue.values()) {
                    if (WorkshopTasks.tasks(this, lane).stream().anyMatch(job -> job.progressKey().equals(key))) {
                        worker = workerFor(lane);
                        break;
                    }
                }
            }
        }
        if (DOWNLOAD.equals(action)) {
            downloads.startNext(null, null);
            conversions.startNext(null, null);
            bakes.startNext(null, null);
        } else if (PAUSE.equals(action) || CANCEL.equals(action)) {
            if (worker.job != null && worker.job.progressKey().equals(key)) {
                worker.requestStop(CANCEL.equals(action));
            }
        } else if (SKIP.equals(action)) {
            if (worker.job != null && worker.job.progressKey().equals(key)) {
                worker.requestSkip();
            }
        } else if (START_QUEUED.equals(action)) {
            worker.prioritize(key);
        } else if (RESUME.equals(action) && key != null) {
            worker.startNext(key, null);
        }
        refreshForeground();
        return START_NOT_STICKY;
    }

    private void resumeAfterHandoff() {
        main.post(() -> {
            if (destroyed || service != this) {
                return;
            }
            downloads.startPending();
            conversions.startPending();
            bakes.startPending();
            refreshForeground();
        });
    }

    private Notification preparingNotification() {
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_pairing)
                .setContentTitle(AppLocale.tr("创意工坊下载、转换与烘焙", "Workshop downloads, conversions & bakes"))
                .setContentText(AppLocale.tr("正在准备任务…", "Preparing task…"))
                .setOngoing(true).build();
    }

    private boolean awaitingHandoff() {
        return ACTIVE_KEYS.values().stream().anyMatch(active -> active.owner() != this);
    }

    private boolean tryStartForeground(Notification notification) {
        final boolean skipDataSync = Build.VERSION.SDK_INT >= 35
                && SystemClock.elapsedRealtime() < sDataSyncCooldownUntilElapsedMs;
        if (!skipDataSync) {
            try {
                startForeground(
                        NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                foregroundStarted = true;
                return true;
            } catch (RuntimeException primaryError) {
                if (Build.VERSION.SDK_INT >= 35) {
                    sDataSyncCooldownUntilElapsedMs =
                            SystemClock.elapsedRealtime() + DATA_SYNC_COOLDOWN_MS;
                    android.util.Log.w(
                            "MirageWorkshop",
                            "dataSync startForeground rejected; retrying mediaProcessing",
                            primaryError);
                } else {
                    android.util.Log.e(
                            "MirageWorkshop", "startForeground rejected by system", primaryError);
                    return false;
                }
            }
        }
        try {
            startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
            foregroundStarted = true;
            return true;
        } catch (RuntimeException fallbackError) {
            android.util.Log.e(
                    "MirageWorkshop",
                    "mediaProcessing fallback startForeground rejected",
                    fallbackError);
            return false;
        }
    }

    private void refreshForeground() {
        if (destroyed) {
            return;
        }
        Notification combined = currentForegroundNotification();
        if (combined != null) {
            tryStartForeground(combined);
        } else if (awaitingHandoff()) {
            if (!foregroundStarted) {
                tryStartForeground(preparingNotification());
            }
        } else if (stopSelfResult(latestStartId)) {
            foregroundStarted = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
    }

    static Intent command(Context context, String action, WorkshopTasks.Job task) {
        return new Intent(context, WorkshopService.class).setAction(action)
                .putExtra("instance", task.progressKey())
                .putExtra("queue", task.queue().name())
                .putExtra("conversion", task.localConversion);
    }

    @Override public void onTimeout(int startId, int type) {
        if (Build.VERSION.SDK_INT >= 35 && (type & ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0) {
            sDataSyncCooldownUntilElapsedMs = SystemClock.elapsedRealtime() + DATA_SYNC_COOLDOWN_MS;
        }
        destroyed = true;
        foregroundStarted = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (stallWatchdog != null) {
            stallWatchdog.shutdownNow();
        }
        Thread cleanup = new Thread(() -> {
            downloads.requestStop(false);
            conversions.requestStop(false);
            bakes.requestStop(false);
            downloads.releaseWakeLock();
            conversions.releaseWakeLock();
            bakes.releaseWakeLock();
        }, "mirage-workshop-timeout");
        cleanup.setDaemon(true);
        cleanup.start();
        stopSelf(startId);
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (service == this) {
            service = null;
        }
        if (stallWatchdog != null) {
            stallWatchdog.shutdownNow();
        }
        downloads.shutdown();
        conversions.shutdown();
        bakes.shutdown();
        super.onDestroy();
    }

    private final class Worker {
        private final Queue queue;
        private final WorkshopService context = WorkshopService.this;
        private final ExecutorService executor;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean cancelRequested = new AtomicBoolean();
        private final AtomicBoolean skipRequested = new AtomicBoolean();
        private volatile WorkshopDownload downloader;
        private volatile DirectWorkshop.Download directDownloader;
        private volatile boolean bakingToMpkg;
        private volatile WallpaperBakeClient.Session activeBakeSession;
        private volatile Boolean downloadChannel;
        private volatile boolean waitingForBakeEngine;
        private volatile boolean waitingForSteamAuth;
        private volatile boolean waitingForReservation;
        private volatile boolean stalled;
        private volatile Thread workerThread;
        private boolean stoppedForMode;
        private volatile WorkshopTasks.Job job;
        private long lastUpdate;
        private long lastSampleBytes, lastSampleTime;
        private long cdnSwitchUntil;
        private final Set<String> reservedExclusive = new HashSet<>();
        private final Set<String> reservedShared = new HashSet<>();
        private String lastPhase = "";
        private String lastRawPhase = "";
        private long lastTotal = -1L;
        private volatile long lastActivityAtMs;
        private volatile long lastProgressValue;
        private volatile long lastProgressTotal = -1L;
        private volatile String lastProgressPhase = "";
        private volatile String lastBakeOutputId = "";
        private String preferredKey;
        private String pendingResumeKey, pendingQueuedKey;
        private PowerManager.WakeLock wake;

        private synchronized void releaseWakeLock() {
            if (wake != null && wake.isHeld()) {
                try {
                    wake.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }

        Worker(Queue queue) {
            this.queue = queue;
            this.executor = MirageExecutors.singleDaemonExecutor(
                    "mirage-workshop-" + queue.name().toLowerCase(Locale.ROOT));
        }

        private void touchActivity() {
            lastActivityAtMs = SystemClock.elapsedRealtime();
        }

        private void prioritize(String key) {
            if (key == null) {
                return;
            }
            if (job == null) {
                startNext(null, key);
            } else {
                boolean direct = new DirectWorkshop(context).modeEnabled();
                if (WorkshopTasks.queued(context, queue).stream()
                        .anyMatch(item -> item.canStartManually(key, direct))) {
                    preferredKey = key;
                    requestStop(false);
                }
            }
        }

        private void startPending() {
            String queuedKey = pendingQueuedKey;
            String resumeKey = pendingResumeKey;
            pendingQueuedKey = null;
            pendingResumeKey = null;
            if (queuedKey != null) {
                startNext(null, queuedKey);
            } else if (resumeKey != null) {
                startNext(resumeKey, null);
            }
            startNext(null, null);
        }

        private void startNext(String resumeKey, String queuedKey) {
            startNext(resumeKey, queuedKey, null);
        }

        private void startNext(String resumeKey, String queuedKey, Boolean batchMode) {
            if (job != null || destroyed) {
                return;
            }
            if (running(queue)) {
                if (batchMode != null) {
                    return;
                }
                if (queuedKey != null) {
                    pendingQueuedKey = queuedKey;
                } else if (resumeKey != null) {
                    pendingResumeKey = resumeKey;
                }
                return;
            }
            if (queue == Queue.DOWNLOAD) {
                if (!WorkshopConsent.isEnabled(context)) {
                    return;
                }
                boolean direct = new DirectWorkshop(context).modeEnabled();
                if (direct ? !DirectWorkshop.available() : SteamRuntime.get(context).authenticating) {
                    return;
                }
            }
            int attempts = 0;
            boolean autoAdvance = resumeKey == null && queuedKey == null;
            while (job == null && !destroyed && attempts < MAX_START_ATTEMPTS) {
                attempts++;
                WorkshopTasks.Job claimed = null;
                try {
                    if (batchMode != null) {
                        claimed = WorkshopTasks.claimBatch(context, queuedKey, batchMode);
                    } else {
                        claimed = queuedKey == null
                                ? WorkshopTasks.claim(context, queue, resumeKey)
                                : WorkshopTasks.claimQueued(context, queue, queuedKey);
                    }
                    if (claimed == null) {
                        return;
                    }
                    job = claimed;
                    if (!runJob()) {
                        return;
                    }
                    return;
                } catch (Exception error) {
                    android.util.Log.e("MirageWorkshop", "Could not start wallpaper task, skipping", error);
                    WorkshopTasks.Job failedClaim = job != null ? job : claimed;
                    job = null;
                    releaseWakeLock();
                    if (failedClaim != null && !running(failedClaim)) {
                        failedClaim.state = "FAILED";
                        failedClaim.message = AppLocale.tr(
                                "无法启动任务，已自动跳过", "Unable to start task; skipped automatically");
                        try {
                            WorkshopTasks.save(context, failedClaim);
                        } catch (Exception ignored) {
                            // Ignored: best-effort persistence or notification.
                        }
                    }
                    if (!autoAdvance) {
                        android.widget.Toast.makeText(
                                context,
                                AppLocale.tr("无法启动任务，已跳过", "Unable to start task; skipped"),
                                android.widget.Toast.LENGTH_SHORT).show();
                        return;
                    }
                }
            }
        }

        private boolean runJob() {
            lastUpdate = 0;
            lastPhase = "";
            lastRawPhase = "";
            lastTotal = -1L;
            lastProgressValue = 0L;
            lastProgressTotal = -1L;
            lastProgressPhase = "";
            lastBakeOutputId = "";
            lastSampleBytes = 0;
            lastSampleTime = 0;
            cdnSwitchUntil = 0;
            bakingToMpkg = false;
            waitingForBakeEngine = false;
            waitingForSteamAuth = false;
            stalled = false;
            lastActivityAtMs = SystemClock.elapsedRealtime();
            if (queue == Queue.DOWNLOAD) {
                rate = null;
            }
            cancelled.set(false);
            cancelRequested.set(false);
            skipRequested.set(false);
            downloadChannel = null;
            stoppedForMode = false;
            job.transition = WorkshopTasks.Transition.NONE;
            Active token = new Active(context, job.progressKey(), SystemClock.elapsedRealtime());
            if (ACTIVE_KEYS.putIfAbsent(queue, token) != null) {
                WorkshopTasks.Job rolledBack = job;
                job = null;
                if (rolledBack != null) {
                    rolledBack.state = "PAUSED";
                    rolledBack.transition = WorkshopTasks.Transition.NONE;
                    rolledBack.message = AppLocale.tr("队列繁忙，已暂停等待重试", "Queue busy; paused for retry");
                    try {
                        WorkshopTasks.save(context, rolledBack);
                    } catch (Exception ignored) {
                        // Ignored: best-effort persistence or notification.
                    }
                }
                return false;
            }
            try {
                synchronized (this) {
                    PowerManager pm = getSystemService(PowerManager.class);
                    if (pm != null) {
                        String wakeTag = queue == Queue.DOWNLOAD ? "mirage:workshop-download"
                                : queue == Queue.CONVERSION ? "mirage:workshop-conversion"
                                : "mirage:workshop-bake";
                        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, wakeTag);
                        wake.setReferenceCounted(false);
                        wake.acquire(60 * 60 * 1000L);
                    }
                }
                WorkshopTasks.Job work = job;
                executor.execute(() -> executeJob(work, token));
                return true;
            } catch (RuntimeException error) {
                releaseWakeLock();
                ACTIVE_KEYS.remove(queue, token);
                throw error;
            }
        }

        private void executeJob(WorkshopTasks.Job task, Active token) {
            workerThread = Thread.currentThread();
            try {
                if (queue == Queue.DOWNLOAD) {
                    reserveExclusive(task.id);
                } else if (!task.id.isEmpty()) {
                    reserveShared(task.id);
                }
                if (queue == Queue.CONVERSION) {
                    convert(WorkshopTasks.conversionSource(context, task.id), task);
                } else if (queue == Queue.BAKE) {
                    bake(task);
                } else {
                    download(task.id, null);
                    finishDownload(task);
                }
            } catch (Exception | LinkageError | OutOfMemoryError error) {
                markFailedOrStopped(task, error instanceof Exception ex ? ex : new RuntimeException(error));
            } finally {
                workerThread = null;
                // A conversion can reserve many sources, but downloads only one dependency at a time.
                if ("CANCELLED".equals(task.state) && !task.stagingItem().isEmpty()) {
                    // requestStop interrupts the worker to end network I/O. Do not let the old
                    // interrupt abort the preference commit that protects its staging files.
                    boolean interrupted = Thread.interrupted();
                    try {
                        var result = WorkshopTasks.finishActiveCancellation(
                                context, task, reservedExclusive.contains(task.stagingItem()));
                        if (result == WorkshopTasks.CancelResult.WRITE_FAILED) {
                            synchronized (this) {
                                task.state = "PAUSED";
                                task.message = AppLocale.tr("无法保存取消操作，已保留暂存文件，请重试",
                                        "Could not save cancellation. Staged files kept. Please retry.");
                            }
                        }
                    } catch (RuntimeException error) {
                        synchronized (this) {
                            task.state = "FAILED";
                            task.message = error.getMessage() != null
                                    ? error.getMessage()
                                    : AppLocale.tr(
                                    "无法清理下载暂存文件，请重试取消", "Failed to clear download staging files; retry cancelling");
                        }
                    } finally {
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                WorkshopTasks.releaseExclusive(reservedExclusive);
                reservedExclusive.clear();
                WorkshopTasks.releaseShared(reservedShared);
                reservedShared.clear();
                downloadChannel = null;
                releaseWakeLock();
                if (!main.post(() -> finishJob(task, token))) {
                    ACTIVE_KEYS.remove(queue, token);
                    try {
                        WorkshopTasks.save(context, task);
                    } catch (Exception ignored) {
                        // Ignored: best-effort persistence or notification.
                    }
                }
            }
        }

        private synchronized void finishDownload(WorkshopTasks.Job task) {
            // The downloader already checked cancellation immediately before the directory swap.
            // From this point the installed contents are authoritative.
            WorkshopTasks.rememberRating(context, task.id, task.rating);
            task.state = "RAW";
            task.transition = WorkshopTasks.Transition.NONE;
            task.message = AppLocale.tr("原始文件已保存到「已下载」", "Original files saved to Downloads");
        }

        private synchronized void markFailedOrStopped(WorkshopTasks.Job task, Exception error) {
            boolean switching = task.isSwitchingTransition();
            task.transition = WorkshopTasks.Transition.NONE;
            if (stalled) {
                task.state = "FAILED";
                task.message = AppLocale.tr("任务卡住超时，已自动跳过", "Task stalled and was skipped automatically");
                return;
            }
            if (skipRequested.get()) {
                task.state = "FAILED";
                task.message = AppLocale.tr("已手动跳过", "Skipped manually");
                return;
            }
            if (cancelRequested.get()) {
                task.state = "CANCELLED";
                task.message = AppLocale.tr("任务已取消", "Task cancelled");
                return;
            }
            if (stoppedForMode
                    || (!cancelled.get() && modeIncompatible(task, new DirectWorkshop(context).modeEnabled()))) {
                WorkshopTasks.pauseForMode(task);
                return;
            }
            if (!cancelled.get() && error instanceof ConversionLoginRequired) {
                task.state = "FAILED";
                task.message = error.getMessage();
                return;
            }
            if (cancelled.get()) {
                task.state = "PAUSED";
                if (switching && queue == Queue.DOWNLOAD) {
                    // Keep the reason until claimQueued moves this task behind the user's selection.
                    task.transition = WorkshopTasks.Transition.SWITCHING;
                }
                task.message = task.bakeTask
                        ? AppLocale.tr("烘焙已暂停", "Bake paused")
                        : task.localConversion
                        ? AppLocale.tr("转换已暂停，原始壁纸已保留", "Conversion paused; original files kept")
                        : task.directDownload
                        ? AppLocale.tr("下载已暂停，暂存文件已保留", "Download paused; staging files kept")
                        : AppLocale.tr("下载已暂停，已校验的内容块可继续使用", "Download paused; verified chunks kept");
                return;
            }
            task.state = "FAILED";
            task.message = safeError(error, task);
        }

        private void finishJob(WorkshopTasks.Job task, Active token) {
            releaseWakeLock();
            final String next;
            synchronized (this) {
                Rate currentRate = rate;
                if (queue == Queue.DOWNLOAD && currentRate != null && currentRate.key().equals(task.progressKey())) {
                    rate = null;
                }
                next = preferredKey;
                job = null;
                preferredKey = null;
            }
            boolean savedOk = true;
            try {
                if (queue == Queue.DOWNLOAD && !task.downloadOnly && "RAW".equals(task.state)) {
                    WorkshopTasks.handOffToConversion(context, task);
                    conversions.startNext(null, null);
                } else {
                    WorkshopTasks.save(context, task);
                    if (queue == Queue.CONVERSION && "READY".equals(task.state)) {
                        boolean autoSent = !task.officialSendTarget.isEmpty() && tryAutoSendConvertedMpkg(task);
                        if (autoSent) {
                            task.message = AppLocale.tr(
                                    "转换完成，已自动发送到官方 App",
                                    "Conversion complete; sending to official app automatically");
                            WorkshopTasks.save(context, task);
                        } else {
                            if (!task.officialSendTarget.isEmpty()) {
                                task.message = AppLocale.tr(
                                        "转换完成，但官方 App 已断开连接，重新连接后可发送",
                                        "Conversion complete, but official app disconnected; reconnect to send");
                                WorkshopTasks.save(context, task);
                            }
                            notifyTaskCompleted(task, Queue.CONVERSION, task.id);
                        }
                    } else if (queue == Queue.BAKE && "DONE".equals(task.state)) {
                        String outputId = lastBakeOutputId != null && !lastBakeOutputId.isEmpty()
                                ? lastBakeOutputId : task.id;
                        notifyTaskCompleted(task, Queue.BAKE, outputId);
                    } else if (queue == Queue.DOWNLOAD && task.downloadOnly && "RAW".equals(task.state)) {
                        notifyTaskCompleted(task, Queue.DOWNLOAD, task.id);
                    }
                }
            } catch (Exception error) {
                savedOk = false;
                android.util.Log.e("MirageWorkshop", "Could not save task outcome", error);
            } finally {
                // Keep activeKeys set until handOffToConversion/save completes so WorkshopTasks.inUse()
                // never lets concurrent delete() race against a finishing job.
                ACTIVE_KEYS.remove(queue, token);
                WorkshopTasks.resumeDeferredDeletions();
            }
            if (!destroyed) {
                if (savedOk) {
                    if (next != null) {
                        startNext(null, next);
                    }
                    startNext(null, null);
                    if (queue == Queue.DOWNLOAD && job == null && !new DirectWorkshop(context).modeEnabled()
                            && !SteamRuntime.get(context).authenticating && SteamRuntime.get(context).core.loggedIn()) {
                        var steamResume = WorkshopTasks.steamDownloadToResume(context);
                        if (steamResume != null) {
                            startNext(steamResume.progressKey(), null);
                        }
                    }
                }
            } else {
                WorkshopService replacement = service;
                if (replacement != null && replacement != context && !replacement.destroyed) {
                    replacement.resumeAfterHandoff();
                }
            }
            refreshAndRestore();
        }

        private boolean tryAutoSendConvertedMpkg(WorkshopTasks.Job task) {
            try {
                File output = WorkshopTasks.conversionOutput(context, task.id);
                if (!output.isFile()) {
                    return false;
                }
                return PackageSender.queueForAutoSend(
                        context,
                        output,
                        task.officialSendTarget,
                        task.deleteMpkgAfterSend ? task.id : null);
            } catch (Exception error) {
                android.util.Log.w("MirageWorkshop", "Auto-send after MPKG conversion failed", error);
                return false;
            }
        }

        private void refreshAndRestore() {
            refreshForeground();
            SteamRuntime.get(context).restoreAfterDownloadModeChange(context);
        }

        private void convert(File directory, WorkshopTasks.Job task) throws Exception {
            File projectFile = new File(directory, "project.json");
            if (!projectFile.isFile() || projectFile.length() > 1024 * 1024) {
                throw new IllegalStateException(WorkshopTasks.isLocalId(task.id)
                        ? AppLocale.tr("找不到有效的原始壁纸，请重新导入", "No valid original wallpaper found; re-import it")
                        : AppLocale.tr("找不到有效的原始壁纸，请重新下载", "No valid original wallpaper found; re-download it"));
            }
            JSONObject project = SceneJson.parseObject(Files.readAllBytes(projectFile.toPath()));
            String type = project.optString("type").toLowerCase(Locale.ROOT);
            if (!WallpaperFilters.canConvert(type)) {
                synchronized (this) {
                    ScenePackage.check(cancelled::get);
                    task.state = "RAW";
                    task.message = AppLocale.tr(
                            "原始文件已下载，此类型暂不支持转换",
                            "Original files downloaded; this wallpaper type does not support conversion");
                }
                return;
            }
            synchronized (this) {
                ScenePackage.check(cancelled::get);
                task.state = "CONVERTING";
                task.completed = task.total = 0;
            }
            update(task, AppLocale.tr("正在创建手机壁纸包…", "Creating mobile wallpaper package…"), 0, 0);
            File output = WorkshopTasks.conversionOutput(context, task.id);
            if (type.equals("scene")) {
                if (task.sceneOptions.bakeVideo()) {
                    bakeWallpaperToMpkg(directory, project, output, task, false);
                } else {
                    ScenePackage.export(directory, output, task.sceneOptions, cancelled::get, this::sceneDependency,
                            (phase, completed, total) -> update(task, phase, completed, total));
                }
            } else if (type.equals("web")) {
                bakeWallpaperToMpkg(directory, project, output, task, true);
            } else {
                VideoPackage.export(directory, output, cancelled::get,
                        (phase, completed, total) -> update(task, phase, completed, total));
            }
            synchronized (this) {
                ScenePackage.check(cancelled::get);
                task.state = "READY";
                task.message = AppLocale.tr(
                        "转换完成，可以发送到官方 App", "Conversion complete; ready to send to the official app");
            }
        }

        private void acquireBakeEngine(WorkshopTasks.Job task) throws IOException, InterruptedException {
            waitingForBakeEngine = true;
            boolean notifiedWaiting = false;
            try {
                synchronized (BAKE_ENGINE_LOCK) {
                    while (bakeEngineBusy || WallpaperBakeState.isWorkerLockHeld(context)) {
                        ScenePackage.check(cancelled::get);
                        if (!notifiedWaiting) {
                            notifiedWaiting = true;
                            updateStatusMessage(task, AppLocale.tr("等待烘焙引擎空闲…", "Waiting for bake engine…"));
                        }
                        BAKE_ENGINE_LOCK.wait(250L);
                    }
                    ScenePackage.check(cancelled::get);
                    bakeEngineBusy = true;
                }
            } finally {
                waitingForBakeEngine = false;
                touchActivity();
            }
        }

        private void releaseBakeEngine() {
            synchronized (BAKE_ENGINE_LOCK) {
                bakeEngineBusy = false;
                BAKE_ENGINE_LOCK.notifyAll();
            }
        }

        private void bake(WorkshopTasks.Job task) throws Exception {
            WallpaperBakeConfig cfg = task.bakeConfig;
            if (cfg == null || !cfg.isValid()) {
                VideoWallpaperApplier.consumeAutoApplyAfterBake(context, task.progressKey());
                throw new IOException(AppLocale.tr("烘焙参数无效", "Invalid bake parameters"));
            }
            acquireBakeEngine(task);
            WallpaperBakeClient.Session session = new WallpaperBakeClient.Session(cancelled);
            activeBakeSession = session;
            boolean succeeded = false;
            File exportWorkDir = null;
            try {
                updateStatusMessage(task, AppLocale.tr("正在启动离线壁纸烘焙…", "Starting offline wallpaper bake…"));
                // Derive a fresh per-attempt jobId so retries/resumes never read stale terminal state from
                // bake-status.json.
                String attemptJobId = "bake-" + UUID.randomUUID();
                WallpaperBakeConfig attemptCfg;
                if (task.exportVideoAfterBake) {
                    File exportRoot = new File(WorkshopTasks.root(context), ".bake-export");
                    if (exportRoot.isDirectory() && !Files.isSymbolicLink(exportRoot.toPath())) {
                        File[] stale = exportRoot.listFiles();
                        if (stale != null) {
                            for (File entry : stale) {
                                try {
                                    PackageIo.deleteTree(entry);
                                } catch (IOException ignored) {
                                    // Best-effort cleanup of stale export bake dirs while holding BAKE_ENGINE_LOCK.
                                }
                            }
                        }
                    }
                    exportWorkDir = new File(exportRoot, attemptJobId);
                    attemptCfg = cfg.withJobIdAndOutputDir(attemptJobId, exportWorkDir.getAbsolutePath());
                } else {
                    attemptCfg = cfg.withJobId(attemptJobId);
                }
                WallpaperBakeState finalState = WallpaperBakeClient.runBake(
                        context, attemptCfg, session, state -> updateBakeProgress(task, state));
                if (stalled || skipRequested.get() || cancelled.get() || Thread.currentThread().isInterrupted()
                        || WallpaperBakeState.STATE_CANCELLED.equals(finalState.getState())) {
                    throw new IOException(AppLocale.tr("已停止烘焙", "Bake stopped"));
                }
                if (!WallpaperBakeState.STATE_SUCCEEDED.equals(finalState.getState())) {
                    String err = finalState.getMessage();
                    throw new IOException(err == null || err.isEmpty()
                            ? AppLocale.tr("壁纸烘焙失败", "Wallpaper bake failed")
                            : err);
                }
                String doneMessage;
                if (task.exportVideoAfterBake) {
                    File bakedVideo = new File(exportWorkDir, "video.mp4");
                    if (!bakedVideo.isFile() || bakedVideo.length() <= 0L) {
                        throw new IOException(AppLocale.tr("找不到烘焙生成的视频文件", "Baked video file not found"));
                    }
                    updateStatusMessage(task, AppLocale.tr(
                            "烘焙完成，正在导出视频到相册…",
                            "Bake complete; saving video to Gallery…"));
                    WallpaperExport.saveFileVideoToGallery(context, bakedVideo, task.title, task.id);
                    succeeded = true;
                    lastBakeOutputId = "";
                    doneMessage = AppLocale.tr(
                            "已烘焙并保存视频到相册，临时产物已清理",
                            "Baked and saved video to Gallery; temporary files cleaned up");
                } else {
                    succeeded = true;
                    lastBakeOutputId = finalState.getOutputLocalId();
                    doneMessage = AppLocale.tr("烘焙完成，已保存到「已下载」", "Bake complete; saved to Downloads");
                    if (!finalState.getOutputLocalId().isEmpty()
                            && VideoWallpaperApplier.consumeAutoApplyAfterBake(context, task.progressKey())) {
                        VideoWallpaperApplier.ApplyResult applied =
                                VideoWallpaperApplier.stageSync(context, finalState.getOutputLocalId());
                        doneMessage = switch (applied.outcome()) {
                            case HOT_SWAPPED -> AppLocale.tr(
                                    "烘焙完成，已自动应用到桌面",
                                    "Bake complete; applied to wallpaper");
                            case STAGED_NEEDS_ENABLE -> AppLocale.tr(
                                    "烘焙完成，已准备为桌面壁纸（前往设置启用）",
                                    "Bake complete; ready as live wallpaper (enable in Settings)");
                            case FAILED -> AppLocale.tr(
                                    "烘焙完成，已保存到「已下载」（自动设为壁纸失败）",
                                    "Bake complete; saved to Downloads (auto-apply failed)");
                        };
                    }
                }
                synchronized (this) {
                    ScenePackage.check(cancelled::get);
                    task.state = "DONE";
                    task.bakeStage = WallpaperBakeState.STATE_SUCCEEDED;
                    if (task.total > 0L) {
                        task.completed = task.total;
                    }
                    task.message = doneMessage;
                }
            } finally {
                boolean transientPause = stoppedForMode
                        || (cancelled.get() && !cancelRequested.get()
                            && !skipRequested.get() && !stalled);
                if (!succeeded && !transientPause) {
                    VideoWallpaperApplier.consumeAutoApplyAfterBake(context, task.progressKey());
                }
                activeBakeSession = null;
                releaseBakeEngine();
                if (exportWorkDir != null) {
                    try {
                        PackageIo.deleteTree(exportWorkDir);
                    } catch (IOException ignored) {
                        // Best-effort cleanup of ephemeral bake-export staging folder.
                    }
                }
            }
        }

        private void bakeWallpaperToMpkg(
                File directory, JSONObject project, File output, WorkshopTasks.Job task, boolean isWeb)
                throws Exception {
            final File entryFile;
            if (isWeb) {
                if (!SceneEngineSupport.isWebSupported(context)) {
                    throw new IOException(AppLocale.tr(
                            "当前设备 WebView 不可用，无法烘焙网页壁纸为 MPKG",
                            "WebView is unavailable on this device; cannot bake web wallpaper to MPKG"));
                }
                entryFile = MirageSceneEntry.resolveWebFile(directory);
                if (entryFile == null) {
                    throw new IOException(AppLocale.tr(
                            "找不到可烘焙的网页壁纸入口文件",
                            "No bakeable web wallpaper entry file found"));
                }
            } else {
                if (!SceneEngineSupport.isSupported(context)) {
                    throw new IOException(AppLocale.tr(
                            "当前设备不支持原生场景渲染引擎，请改用「场景转换」",
                            "Native scene engine is unsupported on this device; use Scene Conversion instead"));
                }
                entryFile = MirageSceneEntry.resolveSceneFile(directory);
                if (entryFile == null) {
                    String dep = project.isNull("dependency") ? "" : project.optString("dependency", "").trim();
                    throw new IOException(!dep.isEmpty() && !"0".equals(dep)
                            ? AppLocale.tr(
                                    "该作品依赖基础场景预设，暂不支持烘焙为视频 MPKG，请改用「场景转换」",
                                    "This preset item requires a base scene and cannot be baked to video; "
                                            + "use Scene Conversion")
                            : AppLocale.tr("找不到可烘焙的场景入口文件", "No bakeable scene entry file found"));
                }
            }

            int[] screenSize = BakeDialogPrefs.resolveNativeScreenSize(context);
            int screenW = screenSize[0];
            int screenH = screenSize[1];
            SceneExportOptions opts = task.sceneOptions;
            float contentAspect = (isWeb || opts.bakeCropAlign() || opts.hasBakeCustomResolution())
                    ? 0f
                    : SceneProfileDetector.detectFromDirectory(directory).contentAspect();
            int[] dims = opts.resolveBakeDimensions(screenW, screenH, contentAspect);
            String title = project.optString("title", task.title).trim();
            if (title.isEmpty()) {
                title = task.title;
            }
            String description = project.optString("description", "");
            String rating = WallpaperFilters.rating(project.optString("contentrating", ""));

            String bakeJobId = "mpkg-" + UUID.randomUUID();
            File bakeWorkDir = new File(new File(WorkshopTasks.root(context), ".bake-mpkg"), bakeJobId);
            WallpaperBakeConfig bakeConfig = WallpaperBakeConfig.builder()
                    .wallpaperType(isWeb ? SceneConfig.TYPE_WEB : SceneConfig.TYPE_SCENE)
                    .sourcePath(entryFile.getAbsolutePath())
                    .sourceId(task.id)
                    .title(title)
                    .description(description)
                    .rating(rating)
                    .sourceDir(directory.getAbsolutePath())
                    .dimensions(dims[0], dims[1])
                    .fps(opts.bakeFps())
                    .durationSeconds(opts.bakeDurationSeconds())
                    .warmupSeconds(opts.bakeWarmupSeconds())
                    .bitrateBps(0)
                    .includeAudio(opts.bakeIncludeAudio())
                    .volume(1.0f)
                    .fillMode(opts.bakeFillMode())
                    .jobId(bakeJobId)
                    .outputDir(bakeWorkDir.getAbsolutePath())
                    .position(
                            opts.bakeCropAlign() ? opts.bakePositionX() : WallpaperBakeConfig.DEFAULT_POSITION,
                            opts.bakeCropAlign() ? opts.bakePositionY() : WallpaperBakeConfig.DEFAULT_POSITION)
                    .useHevc(opts.bakeUseHevc())
                    .build();

            acquireBakeEngine(task);
            WallpaperBakeClient.Session session = new WallpaperBakeClient.Session(cancelled);
            activeBakeSession = session;
            bakingToMpkg = true;
            try {
                update(
                        task,
                        isWeb
                                ? AppLocale.tr("正在启动离线网页烘焙…", "Starting offline web bake…")
                                : AppLocale.tr("正在启动离线场景烘焙…", "Starting offline scene bake…"),
                        0L,
                        0L);
                final long[] maxBakeScaled = {0L};
                WallpaperBakeState finalState = WallpaperBakeClient.runBake(
                        context,
                        bakeConfig,
                        session,
                        state -> {
                            if (state == null || state.getMessage().isEmpty()) {
                                return;
                            }
                            long scaled = scaleBakeToMpkgProgress(
                                    state.getProgress(), state.getTotal(), maxBakeScaled[0]);
                            if (scaled >= 0L) {
                                maxBakeScaled[0] = scaled;
                                update(task, state.getMessage(), maxBakeScaled[0], 1000L);
                            } else {
                                update(task, state.getMessage(), 0L, 0L);
                            }
                        });
                if (stalled || skipRequested.get() || cancelled.get() || Thread.currentThread().isInterrupted()
                        || WallpaperBakeState.STATE_CANCELLED.equals(finalState.getState())) {
                    throw new IOException(AppLocale.tr("转换已暂停", "Conversion paused"));
                }
                if (!WallpaperBakeState.STATE_SUCCEEDED.equals(finalState.getState())) {
                    throw new IOException(finalState.getMessage().isEmpty()
                            ? (isWeb
                                    ? AppLocale.tr("离线网页烘焙失败", "Offline web bake failed")
                                    : AppLocale.tr("离线场景烘焙失败", "Offline scene bake failed"))
                            : finalState.getMessage());
                }
                final long[] mpkgScaled = {maxBakeScaled[0]};
                VideoPackage.export(bakeWorkDir, output, cancelled::get,
                        (phase, completed, total) -> {
                            mpkgScaled[0] = scaleMpkgPackageProgress(completed, total, mpkgScaled[0]);
                            update(task, phase, mpkgScaled[0], 1000L);
                        });
            } finally {
                activeBakeSession = null;
                bakingToMpkg = false;
                releaseBakeEngine();
                try { PackageIo.deleteTree(bakeWorkDir); }
                catch (IOException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }

        private File sceneDependency(String id) throws Exception {
            File directory = WorkshopTasks.content(context, id);
            File projectFile = new File(directory, "project.json");
            if (projectFile.isFile() && !Files.isSymbolicLink(directory.toPath())
                    && !Files.isSymbolicLink(projectFile.toPath())) {
                reserveShared(id);
                if (projectFile.isFile() && !Files.isSymbolicLink(directory.toPath())
                        && !Files.isSymbolicLink(projectFile.toPath())) {
                    return directory;
                }
                reservedShared.remove(id);
                WorkshopTasks.releaseShared(Set.of(id));
            }
            reserveExclusive(id);
            if (projectFile.isFile() && !Files.isSymbolicLink(directory.toPath())
                    && !Files.isSymbolicLink(projectFile.toPath())) {
                return directory;
            }
            if (new DirectWorkshop(context).modeEnabled() && !DirectWorkshop.available()) {
                throw new IOException(DirectWorkshop.unconfiguredMessage());
            }
            WorkshopTasks.Job task = job;
            String message = AppLocale.trf("正在下载基础场景 %s…", "Downloading base scene %s…", id);
            update(task, message, 0, 0);
            try {
                return download(id, message);
            } catch (ConversionLoginRequired error) {
                throw error;
            } catch (Exception error) {
                ScenePackage.check(cancelled::get);
                throw new IOException(new DirectWorkshop(context).modeEnabled()
                        ? AppLocale.trf(
                                "无法下载基础场景 %s，请检查免登录下载是否已开启",
                                "Failed to download base scene %s; check if sign-in-free downloads are enabled", id)
                        : AppLocale.trf(
                                "无法下载基础场景 %s，请检查 Steam 登录和作品访问权限",
                                "Failed to download base scene %s; check your Steam sign-in and item access", id),
                        error);
            }
        }

        private void reserveExclusive(String id) throws Exception {
            if (reservedExclusive.contains(id) || reservedShared.contains(id)) {
                return;
            }
            waitingForReservation = true;
            try {
                WorkshopTasks.reserveExclusive(id, cancelled::get);
            } finally {
                waitingForReservation = false;
                touchActivity();
            }
            reservedExclusive.add(id);
        }

        private void reserveShared(String id) throws Exception {
            if (reservedShared.contains(id) || reservedExclusive.contains(id)) {
                return;
            }
            waitingForReservation = true;
            try {
                WorkshopTasks.reserveShared(id, cancelled::get);
            } finally {
                waitingForReservation = false;
                touchActivity();
            }
            reservedShared.add(id);
        }

        private synchronized void downloadActivity(WorkshopTasks.Job task) {
            if (job == task && !cancelled.get() && !destroyed && task.running()) {
                touchActivity();
            }
        }

        private File download(String id, String dependencyMessage) throws Exception {
            var directWorkshop = new DirectWorkshop(context);
            boolean mode = directWorkshop.modeEnabled();
            WorkshopTasks.Job current = job;
            boolean direct = current.localConversion ? mode : current.directDownload;
            downloadChannel = direct;
            if (direct != mode) {
                throw new IOException(current.unavailableInMode());
            }
            File root = WorkshopTasks.root(context);
            StreamingVideo stream = current.localConversion ? null : new StreamingVideo(current.progressKey(),
                    direct ? DirectWorkshop.stagingDirectory(context, id) : new File(root, ".staging/" + id));
            WorkshopDownload.Progress events = downloadEvents(
                    stream, dependencyMessage,
                    (kind, phase, done, total) -> update(current, kind, phase, done, total),
                    () -> downloadActivity(current));
            if (stream != null) {
                preview = stream;
            }
            boolean success = false;
            try {
                ScenePackage.check(cancelled::get);
                File result = direct ? downloadDirect(directWorkshop, current, id, events)
                        : downloadSteam(current, id, root, events);
                if (current.localConversion) {
                    synchronized (this) {
                        current.setDependencyStage("", direct);
                        WorkshopTasks.save(context, current);
                    }
                    downloadChannel = null;
                }
                success = true;
                return result;
            } finally {
                if (stream != null) {
                    stream.finish(success);
                    if (preview == stream) {
                        preview = null;
                    }
                }
            }
        }

        private synchronized void beginDownload(WorkshopTasks.Job task, String id, boolean direct) throws IOException {
            ScenePackage.check(cancelled::get);
            if (task.localConversion) {
                // Persist the channel actually used, even if settings change before cancellation.
                task.setDependencyStage(id, direct);
                WorkshopTasks.save(context, task);
            }
        }

        private File downloadDirect(DirectWorkshop direct, WorkshopTasks.Job task, String id,
                                    WorkshopDownload.Progress progress) throws Exception {
            var download = direct.newDownload();
            directDownloader = download;
            try {
                beginDownload(task, id, true);
                return download.run(id, progress);
            } finally { directDownloader = null; }
        }

        private File downloadSteam(WorkshopTasks.Job task, String id, File root,
                                   WorkshopDownload.Progress progress) throws Exception {
            SteamRuntime runtime = SteamRuntime.get(context);
            if (runtime.authenticating) {
                if (!task.localConversion) {
                    throw new IOException(
                            AppLocale.tr("请先完成 Steam 登录，再继续下载", "Complete Steam sign-in before resuming downloads"));
                }
                update(task, null, waitingForSteamMessage(), 0, 0);
                synchronized (this) {
                    task.transition = WorkshopTasks.Transition.WAITING_FOR_STEAM;
                }
                waitingForSteamAuth = true;
                try {
                    while (runtime.authenticating) {
                        ScenePackage.check(cancelled::get);
                        Thread.sleep(200);
                    }
                } finally {
                    waitingForSteamAuth = false;
                    synchronized (this) {
                        if (task.transition == WorkshopTasks.Transition.WAITING_FOR_STEAM) {
                            task.transition = WorkshopTasks.Transition.NONE;
                        }
                    }
                    touchActivity();
                }
                ScenePackage.check(cancelled::get);
                if (!runtime.core.loggedIn()) {
                    throw new ConversionLoginRequired();
                }
            }
            var download = new WorkshopDownload(runtime.core);
            downloader = download;
            try {
                beginDownload(task, id, false);
                return download.download(id, root, progress);
            } finally { downloader = null; }
        }

        private boolean modeIncompatible(WorkshopTasks.Job task, boolean direct) {
            Boolean channel = downloadChannel;
            return !task.matchesMode(direct) || channel != null && channel != direct;
        }

        private synchronized void pauseForMode(boolean direct) {
            if (job != null && job.running() && !cancelled.get() && modeIncompatible(job, direct)) {
                stoppedForMode = true;
                requestStop(false);
            }
        }

        private synchronized void updateStatusMessage(WorkshopTasks.Job task, String message) {
            if (job != task || cancelled.get() || destroyed || !task.running()) {
                return;
            }
            task.message = message;
            lastPhase = message;
            lastUpdate = SystemClock.elapsedRealtime();
            WorkshopTasks.saveProgress(context, task);
            main.post(() -> {
                if (!destroyed && job == task) {
                    updateNotification();
                }
            });
        }

        private synchronized void updateBakeProgress(WorkshopTasks.Job task, WallpaperBakeState state) {
            if (state == null || job != task || cancelled.get() || destroyed || !task.running()) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            String stage = state.getState();
            String msg = state.getMessage();
            long prog = Math.max(0L, state.getProgress());
            long tot = Math.max(0L, state.getTotal());
            boolean changed = !stage.equals(task.bakeStage) || prog != lastProgressValue
                    || tot != lastProgressTotal || !msg.equals(lastProgressPhase);
            task.bakeStage = stage;
            task.completed = tot > 0L ? Math.min(prog, tot) : prog;
            task.total = tot;
            if (!msg.isEmpty()) {
                task.message = msg;
            }
            if (changed) {
                lastProgressValue = task.completed;
                lastProgressTotal = tot;
                lastProgressPhase = msg;
                lastActivityAtMs = now;
            }
            if (now - lastUpdate > 250L || (tot > 0L && task.completed == tot) || !task.message.equals(lastPhase)) {
                lastUpdate = now;
                lastPhase = task.message;
                WorkshopTasks.saveProgress(context, task);
                main.post(() -> {
                    if (!destroyed && job == task) {
                        updateNotification();
                    }
                });
            }
        }

        private synchronized void update(WorkshopTasks.Job task, String phase, long completed, long total) {
            update(task, null, phase, completed, total);
        }

        private synchronized void update(
                WorkshopTasks.Job task,
                WorkshopDownload.Phase phaseKind,
                String phase,
                long completed,
                long total) {
            if (job != task || cancelled.get() || destroyed || !task.running()) {
                return;
            }
            task.transition = WorkshopTasks.Transition.NONE;
            long now = SystemClock.elapsedRealtime();
            boolean switchingCdn = phaseKind == WorkshopDownload.Phase.SWITCHING_CDN;
            boolean downloading = phaseKind == WorkshopDownload.Phase.DOWNLOADING;
            if (switchingCdn) {
                cdnSwitchUntil = now + 2500L;
            }
            task.message = now < cdnSwitchUntil && (switchingCdn || downloading)
                    ? WorkshopDownload.switchingCdnMessage() : phase;
            boolean phaseChanged = !phase.equals(lastRawPhase) || total != lastTotal;
            if (phaseChanged) {
                lastRawPhase = phase;
                lastTotal = total;
                task.completed = Math.max(0L, total > 0L ? Math.min(completed, total) : completed);
            } else {
                long clamped = Math.max(0L, total > 0L ? Math.min(completed, total) : completed);
                task.completed = Math.max(task.completed, clamped);
            }
            task.total = total;
            if (task.completed > lastProgressValue || total != lastProgressTotal || !phase.equals(lastProgressPhase)) {
                lastProgressValue = task.completed;
                lastProgressTotal = total;
                lastProgressPhase = phase;
                lastActivityAtMs = now;
            }
            if ("DOWNLOADING".equals(task.state) && total > 0 && (downloading || switchingCdn)) {
                if (lastSampleTime == 0) {
                    task.completed = Math.max(0L, Math.min(completed, total));
                    lastSampleBytes = task.completed;
                    lastSampleTime = now;
                } else if (now - lastSampleTime >= 750 && task.completed > lastSampleBytes) {
                    rate = new Rate(
                            task.progressKey(), (task.completed - lastSampleBytes) * 1000L / (now - lastSampleTime),
                            now);
                    lastSampleBytes = task.completed;
                    lastSampleTime = now;
                }
            } else if (queue == Queue.DOWNLOAD) {
                Rate currentRate = rate;
                if (currentRate != null && currentRate.key().equals(task.progressKey())) {
                    rate = null;
                }
            }
            long throttleMs = queue == Queue.CONVERSION ? 250L : 700L;
            if (now - lastUpdate > throttleMs || total > 0 && completed == total || !task.message.equals(lastPhase)) {
                lastUpdate = now; lastPhase = task.message; WorkshopTasks.saveProgress(context, task);
                main.post(() -> {
                    if (!destroyed && job == task) {
                        updateNotification();
                    }
                });
            }
        }

        private synchronized void checkStall() {
            if (job == null || !job.running() || cancelled.get() || destroyed) {
                return;
            }
            long idleMs = SystemClock.elapsedRealtime() - lastActivityAtMs;
            if (isWorkerStalled(
                    queue,
                    job.bakeStage,
                    idleMs,
                    waitingForBakeEngine || waitingForSteamAuth || waitingForReservation,
                    DevicePerformanceProfile.bakePrepareStallMs(context))) {
                abortForStall();
            }
        }

        private synchronized void abortForStall() {
            if (job == null || !job.running() || stalled) {
                return;
            }
            stalled = true;
            cancelled.set(true);
            cancelActiveHandles();
            job.transition = WorkshopTasks.Transition.STALLED;
            job.message = AppLocale.tr(STALLED_ZH, STALLED_EN);
            try {
                WorkshopTasks.saveProgress(context, job);
            } catch (Exception ignored) {
                // Ignored: best-effort persistence or notification.
            }
            Thread target = workerThread;
            if (target != null) {
                target.interrupt();
            }
        }

        private synchronized void requestSkip() {
            if (job == null || !job.running()) {
                return;
            }
            skipRequested.set(true);
            cancelled.set(true);
            cancelActiveHandles();
            job.transition = WorkshopTasks.Transition.SKIPPING;
            job.message = AppLocale.tr(SKIPPING_ZH, SKIPPING_EN);
            try {
                WorkshopTasks.saveProgress(context, job);
            } catch (Exception ignored) {
                // Ignored: best-effort persistence or notification.
            }
            Thread target = workerThread;
            if (target != null) {
                target.interrupt();
            }
            if (!destroyed) {
                updateNotification();
            }
        }

        private void cancelActiveHandles() {
            if (queue == Queue.DOWNLOAD && job != null) {
                Rate currentRate = rate;
                if (currentRate != null && currentRate.key().equals(job.progressKey())) {
                    rate = null;
                }
            }
            WorkshopDownload active = downloader;
            if (active != null) {
                active.cancel();
            }
            DirectWorkshop.Download direct = directDownloader;
            if (direct != null) {
                direct.cancel();
            }
            WallpaperBakeClient.Session bakeSession = activeBakeSession;
            if (bakeSession != null) {
                bakeSession.cancel();
            }
        }

        private synchronized NotificationSnapshot notificationSnapshot() {
            WorkshopTasks.Job task = job;
            return task == null
                    ? null
                    : new NotificationSnapshot(task.title, task.completed, task.total, task.progressKey());
        }

        private synchronized Notification notification() {
            WorkshopTasks.Job task = job;
            if (task == null) {
                return new Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_pairing)
                        .setContentTitle(AppLocale.tr("创意工坊下载、转换与烘焙", "Workshop downloads, conversions & bakes"))
                        .setContentText(AppLocale.tr("正在准备任务…", "Preparing task…"))
                        .setOngoing(true).build();
            }
            String key = task.progressKey();
            String title = queue == Queue.BAKE
                    ? AppLocale.trf("正在烘焙壁纸：%s", "Baking wallpaper: %s", task.title)
                    : task.title;
            String message = task.message;
            long completed = task.completed;
            long total = task.total;
            int baseCode = queue == Queue.DOWNLOAD ? 20 : queue == Queue.CONVERSION ? 22 : 26;
            Intent open = new Intent(context, DownloadProgressActivity.class)
                    .setData(android.net.Uri.fromParts("mirage-task-open", key, null))
                    .putExtra("instance", key);
            PendingIntent content = PendingIntent.getActivity(
                    context, baseCode, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_pairing)
                    .setContentTitle(title).setContentText(message).setContentIntent(content).setOngoing(true)
                    .setOnlyAlertOnce(true);
            if (!cancelled.get()) {
                String actionAction = queue == Queue.BAKE ? CANCEL : PAUSE;
                String actionTitle = queue == Queue.BAKE
                        ? AppLocale.tr("取消", "Cancel")
                        : AppLocale.tr("暂停", "Pause");
                Intent actionIntent = command(context, actionAction, task)
                        .setData(android.net.Uri.fromParts("mirage-task", key, null));
                PendingIntent actionPi = PendingIntent.getService(
                        context, baseCode + 1, actionIntent,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                builder.addAction(new Notification.Action.Builder(null, actionTitle, actionPi).build());
            }
            builder.setProgress(100, (int) Math.min(100, 100.0 * completed / Math.max(1, total)), total == 0);
            return builder.build();
        }

        private synchronized void requestStop(boolean discard) {
            if (job == null || !job.running() || cancelled.get() && !discard) {
                return;
            }
            if (discard) {
                cancelRequested.set(true);
            }
            cancelled.set(true);
            cancelActiveHandles();
            if (discard) {
                job.transition = WorkshopTasks.Transition.CANCELLING;
                job.message = cancellingMessage();
            } else if (preferredKey != null) {
                job.transition = WorkshopTasks.Transition.SWITCHING;
                job.message = switchingMessage();
            } else {
                job.transition = WorkshopTasks.Transition.PAUSING;
                job.message = pausingMessage();
            }
            try {
                WorkshopTasks.saveProgress(context, job);
            } catch (Exception ignored) {
                // Ignored: best-effort persistence or notification.
            }
            Thread target = workerThread;
            if (target != null) {
                target.interrupt();
            }
            if (!destroyed) {
                updateNotification();
            }
        }
        void shutdown() {
            requestStop(false);
            releaseWakeLock();
            // Do NOT clear activeKeys here: executeJob() removes its Active token only after
            // unwinding (via finishJob or its finally fallback), preventing a restarted service
            // instance from claiming the same queue concurrently and clobbering state.
            executor.shutdownNow();
        }
    }

    private record NotificationSnapshot(String title, long completed, long total, String progressKey) {}

    private Notification currentForegroundNotification() {
        NotificationSnapshot dl = downloads.notificationSnapshot();
        NotificationSnapshot conv = conversions.notificationSnapshot();
        NotificationSnapshot bake = bakes.notificationSnapshot();
        if (dl == null && conv == null && bake == null) {
            return null;
        }
        int activeCount = (dl != null ? 1 : 0) + (conv != null ? 1 : 0) + (bake != null ? 1 : 0);
        if (activeCount == 1) {
            return (dl != null ? downloads : conv != null ? conversions : bakes).notification();
        }
        StringBuilder summary = new StringBuilder();
        int pctSum = 0;
        boolean anyIndeterminate = false;
        String openKey = null;
        if (dl != null) {
            int dlPct = (int) Math.min(100, 100.0 * dl.completed() / Math.max(1, dl.total()));
            summary.append(AppLocale.tr("下载：", "Download: ")).append(dl.title())
                    .append(dl.total() > 0 ? " (" + dlPct + "%)" : "");
            pctSum += dlPct;
            if (dl.total() == 0) {
                anyIndeterminate = true;
            }
            openKey = dl.progressKey();
        }
        if (conv != null) {
            int convPct = (int) Math.min(100, 100.0 * conv.completed() / Math.max(1, conv.total()));
            if (summary.length() > 0) {
                summary.append(" · ");
            }
            summary.append(AppLocale.tr("转换：", "Conversion: ")).append(conv.title())
                    .append(conv.total() > 0 ? " (" + convPct + "%)" : "");
            pctSum += convPct;
            if (conv.total() == 0) {
                anyIndeterminate = true;
            }
            if (openKey == null) {
                openKey = conv.progressKey();
            }
        }
        if (bake != null) {
            int bakePct = (int) Math.min(100, 100.0 * bake.completed() / Math.max(1, bake.total()));
            if (summary.length() > 0) {
                summary.append(" · ");
            }
            summary.append(AppLocale.tr("烘焙：", "Bake: ")).append(bake.title())
                    .append(bake.total() > 0 ? " (" + bakePct + "%)" : "");
            pctSum += bakePct;
            if (bake.total() == 0) {
                anyIndeterminate = true;
            }
            if (openKey == null) {
                openKey = bake.progressKey();
            }
        }
        Intent open = new Intent(this, DownloadProgressActivity.class)
                .setData(android.net.Uri.fromParts("mirage-task-open", openKey, null))
                .putExtra("instance", openKey);
        PendingIntent content = PendingIntent.getActivity(
                this, 24, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        int combinedPct = pctSum / activeCount;
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_pairing)
                .setContentTitle(AppLocale.trf("后台任务进行中 (%d)", "Background tasks running (%d)", activeCount))
                .setContentText(summary.toString())
                .setContentIntent(content).setOngoing(true).setOnlyAlertOnce(true)
                .setProgress(100, combinedPct, anyIndeterminate).build();
    }

    private void notifyTaskCompleted(WorkshopTasks.Job task, Queue completedQueue, String targetId) {
        String displayTitle = task.title != null && !task.title.isEmpty() ? task.title : targetId;
        if (getApplication() instanceof MirageApplication app && app.foreground()) {
            String shortMessage = switch (completedQueue) {
                case DOWNLOAD -> AppLocale.trf("下载完成：%s", "Downloaded: %s", displayTitle);
                case CONVERSION -> AppLocale.trf("MPKG 转换完成：%s", "MPKG conversion complete: %s", displayTitle);
                case BAKE -> task.exportVideoAfterBake
                        ? AppLocale.trf(
                                "已烘焙并导出视频到相册：%s",
                                "Baked and exported video to Gallery: %s",
                                displayTitle)
                        : AppLocale.trf("壁纸烘焙完成：%s", "Wallpaper bake complete: %s", displayTitle);
            };
            android.widget.Toast.makeText(this, shortMessage, android.widget.Toast.LENGTH_SHORT).show();
        }
        if (targetId == null || targetId.isEmpty()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        int slot = Math.floorMod((completedQueue.name() + ":" + targetId).hashCode(), COMPLETE_NOTIFICATION_SLOTS);
        int notifId = COMPLETE_NOTIFICATION_BASE + slot;
        int launchFlags = Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP;
        String notifPath = completedQueue.name() + "/" + targetId;
        Intent openIntent = new Intent(this, DownloadedWallpapersActivity.class)
                .setData(android.net.Uri.fromParts("mirage-complete-open", notifPath, null))
                .putExtra(DownloadedWallpapersActivity.EXTRA_OPEN_WALLPAPER_ID, targetId)
                .putExtra(DownloadedWallpapersActivity.EXTRA_NOTIFICATION_ID, notifId)
                .addFlags(launchFlags);
        PendingIntent openPi = PendingIntent.getActivity(
                this, notifId, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String notifTitle = switch (completedQueue) {
            case DOWNLOAD -> AppLocale.trf("下载完成：%s", "Downloaded: %s", displayTitle);
            case CONVERSION -> AppLocale.trf("MPKG 转换完成：%s", "MPKG ready: %s", displayTitle);
            case BAKE -> task.exportVideoAfterBake
                    ? AppLocale.trf("视频已导出到相册：%s", "Video exported to Gallery: %s", displayTitle)
                    : AppLocale.trf("壁纸烘焙完成：%s", "Bake complete: %s", displayTitle);
        };
        String notifText = switch (completedQueue) {
            case DOWNLOAD -> AppLocale.tr("点按在「已下载」中查看或设为壁纸", "Tap to view in Downloads or set as wallpaper");
            case CONVERSION -> AppLocale.tr("点按在「已下载」中发送或导出", "Tap to send or export in Downloads");
            case BAKE -> task.exportVideoAfterBake
                    ? AppLocale.tr("临时烘焙产物已自动清理", "Temporary bake files cleaned up automatically")
                    : (task.message != null && !task.message.isEmpty())
                            ? task.message
                            : AppLocale.tr(
                                    "点按在「已下载」中查看或设为壁纸",
                                    "Tap to view in Downloads or set as wallpaper");
        };
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_pairing)
                .setContentTitle(notifTitle)
                .setContentText(notifText)
                .setContentIntent(openPi)
                .setAutoCancel(true);
        if ((completedQueue == Queue.DOWNLOAD || (completedQueue == Queue.BAKE && !task.exportVideoAfterBake))
                && VideoWallpaperLauncher.isLiveWallpaperSupported(this)) {
            Intent applyIntent = new Intent(this, DownloadedWallpapersActivity.class)
                    .setData(android.net.Uri.fromParts("mirage-complete-apply", notifPath, null))
                    .putExtra(DownloadedWallpapersActivity.EXTRA_APPLY_WALLPAPER_ID, targetId)
                    .putExtra(DownloadedWallpapersActivity.EXTRA_NOTIFICATION_ID, notifId)
                    .addFlags(launchFlags);
            PendingIntent applyPi = PendingIntent.getActivity(
                    this,
                    notifId + 1000,
                    applyIntent,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            builder.addAction(new Notification.Action.Builder(
                    null, AppLocale.tr("设为壁纸", "Set as Wallpaper"), applyPi).build());
        }
        try {
            nm.notify(notifId, builder.build());
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
    }

    private void updateNotification() {
        if (!foregroundStarted) {
            return;
        }
        Notification notification = currentForegroundNotification();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (notification != null && nm != null) {
            nm.notify(NOTIFICATION_ID, notification);
        }
    }

    private String safeError(Exception error, WorkshopTasks.Job task) {
        Throwable cause = error;
        while (cause.getCause() != null && (cause instanceof ExecutionException || cause instanceof CompletionException
                || (cause.getClass() == RuntimeException.class && cause.getCause() instanceof OutOfMemoryError))) {
            cause = cause.getCause();
        }
        if (cause instanceof OutOfMemoryError) {
            if (task.queue() == Queue.DOWNLOAD) {
                return AppLocale.tr("设备可用内存不足，请释放内存后继续下载",
                        "Out of memory. Free up memory and resume the download.");
            }
            return AppLocale.tr(
                    "设备可用内存不足，请降低转换分辨率档位或关闭后台应用后重试",
                    "Out of memory; choose a lower conversion quality preset or close background apps");
        }
        String value = cause.getMessage();
        String lower = value == null ? "" : value.toLowerCase(Locale.ROOT);
        if (value == null || value.isEmpty() || value.length() > 300
                || lower.contains("token") || lower.contains("http") || lower.contains("bearer")
                || lower.contains("refresh") || value.contains("/data/") || value.contains("/storage/")) {
            return task.bakeTask
                    ? AppLocale.tr("壁纸烘焙失败，已自动跳过", "Wallpaper bake failed; skipped automatically")
                    : task.localConversion
                    ? AppLocale.tr("转换未完成，原始壁纸仍在「已下载」", "Conversion incomplete; original files remain in Downloads")
                    : AppLocale.tr(
                    "下载未完成，请检查网络或 Steam 登录后继续", "Download incomplete; check your network or Steam sign-in and resume");
        }
        return value;
    }
}
