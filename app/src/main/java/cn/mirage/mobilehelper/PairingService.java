package cn.mirage.mobilehelper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import cn.mirage.mobilehelper.protocol.PairingProtocol;
import cn.mirage.mobilehelper.protocol.PairingServer;
import cn.mirage.mobilehelper.protocol.Outbox;

public final class PairingService extends Service {
    public static final String START = "cn.mirage.mobilehelper.START";
    public static final String STOP = "cn.mirage.mobilehelper.STOP";
    public static final String QUEUE = "cn.mirage.mobilehelper.QUEUE";
    public static final String RETRY = "cn.mirage.mobilehelper.RETRY";
    public static final String RESUME = "cn.mirage.mobilehelper.RESUME";
    public static final String EXTRA_DELETE_MPKG_ID = "delete_mpkg_id";
    private static final String CHANNEL = "pairing";
    private static final int NOTIFICATION = 1;
    private static volatile PairingService sActiveInstance;
    private final LocalBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArraySet<Runnable> observers = new CopyOnWriteArraySet<>();
    private final AtomicBoolean observerUpdateQueued = new AtomicBoolean();
    private final AtomicBoolean notificationUpdateQueued = new AtomicBoolean();
    private static final Object PORT_LIFECYCLE_LOCK = new Object();
    private final Object lifecycle = new Object();
    private final Object transferTarget = new Object();
    private final ArrayDeque<String> logs = new ArrayDeque<>();
    private final ScheduledExecutorService worker =
            MirageExecutors.singleDaemonScheduledExecutor("mirage-pairing-worker");
    private final ExecutorService importer =
            MirageExecutors.singleDaemonExecutor("mirage-pairing-import");
    private final ExecutorService uploader =
            MirageExecutors.singleDaemonExecutor("mirage-pairing-upload");
    private final AtomicInteger activeImports = new AtomicInteger();
    private final AtomicInteger pendingStarts = new AtomicInteger();
    private final AtomicBoolean teardownStarted = new AtomicBoolean();
    private volatile Outbox outbox;
    private final Object outboxLock = new Object();
    private IdentityStore identityStore;
    private static final long AUTO_DISMISS_TRANSFER_BAR_MS = 4_000L;
    private static final long UI_PROGRESS_THROTTLE_MS = 120L;
    private static volatile String sDismissedTransferKey = "";
    private volatile long lastProgressNotice;
    private volatile long lastUiProgressNotice;
    private volatile String sessionTransferId = "";
    private volatile long activeTransferSpeedBytesPerSec;
    private long speedWindowStartMs;
    private long speedWindowStartBytes;
    private Runnable autoDismissTransferBarTask;
    private volatile PairingServer server;
    private volatile String guid = "";
    private volatile String status = "";

    boolean isIdle() {
        return server == null && status.isEmpty();
    }
    private volatile String wifiAddresses = "";
    private volatile boolean foreground;
    private volatile boolean destroyed;
    private volatile boolean stopping;
    private final AtomicInteger generation = new AtomicInteger();
    private int latestStartId;
    private volatile boolean wifiAvailable;
    private boolean pairingOpen;
    private boolean discoveryFailed;
    private String preparationError = "";
    private WifiDiscovery discovery;
    private WifiManager.MulticastLock multicastLock;
    private ScheduledFuture<?> discoveryTask;

    public final class LocalBinder extends Binder {
        PairingService service() { return PairingService.this; }
    }

    @Override public void onCreate() {
        super.onCreate();
        sActiveInstance = this;
        discovery = new WifiDiscovery(this);
        identityStore = new IdentityStore(this);
        MirageExecutors.executeQuietly(worker, () -> {
            try { ensureOutbox(); }
            catch (Exception error) { event(AppLocale.tr("无法恢复传输任务：", "Failed to resume transfer: ") + reason(error)); }
        });
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(
                        CHANNEL,
                        AppLocale.tr("Wallpaper Engine 配对", "Wallpaper Engine Pairing"),
                        NotificationManager.IMPORTANCE_LOW));
    }

    private Outbox ensureOutbox() throws Exception {
        Outbox existing = outbox;
        if (existing != null) {
            return existing;
        }
        synchronized (outboxLock) {
            if (outbox == null) {
                outbox = new Outbox(new File(getFilesDir(), "outbox"));
            }
            return outbox;
        }
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    static PairingService activeInstance() {
        PairingService s = sActiveInstance;
        return s != null && !s.destroyed && !s.stopping ? s : null;
    }

    static boolean isActiveService() {
        PairingService s = sActiveInstance;
        return s != null && !s.destroyed && !s.stopping && (s.foreground || s.server != null);
    }

    static String dismissedTransferKey() {
        return sDismissedTransferKey;
    }

    static void dismissTransferBar(String key) {
        if (key == null || key.trim().isEmpty()) {
            return;
        }
        String normalized = key.trim();
        if (normalized.equals(sDismissedTransferKey)) {
            return;
        }
        sDismissedTransferKey = normalized;
        PairingService active = sActiveInstance;
        if (active != null && !active.destroyed) {
            active.notifyObservers();
        }
    }

    String sessionTransferId() {
        return sessionTransferId;
    }

    private void markSessionTransfer(Outbox.Job job) {
        if (job == null) {
            return;
        }
        sessionTransferId = job.id == null ? "" : job.id;
        String key = PeerTransferBarState.officialKey(job);
        if (!key.isEmpty() && key.equals(sDismissedTransferKey)) {
            sDismissedTransferKey = "";
        }
        cancelTransferBarAutoDismiss();
    }

    private final Object dismissLock = new Object();

    private void scheduleTransferBarAutoDismiss(String key) {
        if (key == null || key.isEmpty() || destroyed) {
            return;
        }
        synchronized (dismissLock) {
            cancelTransferBarAutoDismissLocked();
            Runnable task = () -> {
                synchronized (dismissLock) {
                    autoDismissTransferBarTask = null;
                }
                Outbox.Job current = job();
                if (current != null && !current.active()
                        && key.equals(PeerTransferBarState.officialKey(current))) {
                    dismissTransferBar(key);
                }
            };
            autoDismissTransferBarTask = task;
            main.postDelayed(task, AUTO_DISMISS_TRANSFER_BAR_MS);
        }
    }

    private void cancelTransferBarAutoDismiss() {
        synchronized (dismissLock) {
            cancelTransferBarAutoDismissLocked();
        }
    }

    private void cancelTransferBarAutoDismissLocked() {
        Runnable task = autoDismissTransferBarTask;
        if (task != null) {
            main.removeCallbacks(task);
            autoDismissTransferBarTask = null;
        }
    }

    static boolean isTransferInProgress() {
        PairingService s = sActiveInstance;
        if (s == null || s.destroyed || s.stopping) {
            return false;
        }
        Outbox box = s.outbox;
        return box != null && box.hasActiveOrQueued();
    }

    static void stopIfRunning() {
        PairingService s = sActiveInstance;
        if (s != null && !s.destroyed && (s.foreground || s.server != null)) {
            s.stopping = true;
            s.notifyObservers();
            s.main.post(s::stopPairing);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            stopPairing();
            return START_NOT_STICKY;
        }
        if (intent == null) {
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (!START.equals(action) && !QUEUE.equals(action) && !RETRY.equals(action) && !RESUME.equals(action)) {
            return START_NOT_STICKY;
        }
        latestStartId = startId;
        try {
            startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            foreground = true;
        } catch (RuntimeException error) {
            status = AppLocale.tr(
                    "系统限制后台配对服务，请回到前台后重试", "Background pairing blocked by system; return to the app and retry");
            event(status);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (PeerSyncService.isActiveService() || PeerSyncService.isTransferInProgress()) {
            // PackageSender.queue() (outside this service) dispatches QUEUE after an explicit
            // "Send to Official App" action; never interrupt an active Peer Sync transfer silently.
            if (QUEUE.equals(action) && !PeerSyncService.isTransferInProgress()) {
                PeerSyncService.stopIfRunning();
            } else {
                status = AppLocale.tr(
                        "Mirage 互传正在使用，请先切换到官方 App 配对",
                        "Mirage Peer Sync is active; switch to official app pairing first");
                event(status);
                foreground = false;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf(startId);
                notifyObservers();
                return START_NOT_STICKY;
            }
        }
        stopping = false;
        if (QUEUE.equals(action)) {
            Uri uri = intent.getData();
            String target = intent.getStringExtra("target");
            String deleteMpkgId = intent.getStringExtra(EXTRA_DELETE_MPKG_ID);
            activeImports.incrementAndGet();
            try {
                importer.execute(() -> importPackage(uri, target, deleteMpkgId));
            } catch (RuntimeException rejected) {
                activeImports.decrementAndGet();
            }
        }
        if (RETRY.equals(action)) {
            MirageExecutors.executeQuietly(worker, () -> {
                try {
                    Outbox box = ensureOutbox();
                    synchronized (transferTarget) {
                        Outbox.Job job = box.job();
                        if (job == null || identityStore.get(job.target) == null) {
                            throw new IllegalStateException(AppLocale.tr(
                                    "目标设备已被忘记，请重新配对后再发送",
                                    "Target device was forgotten; pair again before sending"));
                        }
                        box.retry();
                        markSessionTransfer(box.job());
                    }
                    event(AppLocale.tr("任务已重新排队", "Transfer re-queued"));
                } catch (Exception error) {
                    event(AppLocale.tr("无法重试：", "Unable to retry: ") + reason(error));
                }
            });
        }
        int request = generation.incrementAndGet();
        pendingStarts.incrementAndGet();
        try {
            worker.execute(() -> {
                try {
                    if (destroyed || request != generation.get()) {
                        return;
                    }
                    if (server != null && server.isRunning()) {
                        if (START.equals(action)) {
                            server.rotatePin();
                        }
                        notifyObservers();
                        return;
                    }
                    status = AppLocale.tr("正在启动配对服务…", "Starting pairing service…");
                    notifyObservers();
                    var links = discovery.links();
                    wifiAvailable = !links.isEmpty();
                    wifiAddresses = discovery.addresses(links);
                    IdentityStore identity = identityStore;
                    guid = identity.guid();
                    PairingServer created = new PairingServer(identity.keyPair(), identity, this::event);
                    try {
                        synchronized (PORT_LIFECYCLE_LOCK) {
                            synchronized (lifecycle) {
                                if (destroyed || request != generation.get()) { created.close(); return; }
                                created.start(PairingProtocol.TCP_PORT, !wifiAvailable);
                                WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
                                if (wifi != null) {
                                    multicastLock = wifi.createMulticastLock("mirage-pairing");
                                    multicastLock.setReferenceCounted(false);
                                    multicastLock.acquire();
                                }
                                server = created;
                                discoveryTask = worker.scheduleWithFixedDelay(
                                        this::announce, 1250, 1250, TimeUnit.MILLISECONDS);
                            }
                        }
                        pairingOpen = created.isPairingOpen();
                        discoveryFailed = false;
                        status = AppLocale.tr("等待官方 App 配对", "Waiting for official app to pair");
                        event(wifiAvailable
                                ? AppLocale.tr("服务已启动，TCP 7889；正在发送本机及 Wi-Fi 发现报文",
                                        "Service started on TCP 7889; broadcasting local and Wi-Fi discovery")
                                : AppLocale.tr("服务已启动，TCP 7889；当前仅支持本机回环传输（未连接 Wi-Fi）",
                                        "Service started on TCP 7889; loopback only (Wi-Fi disconnected)"));
                        announce();
                    } catch (Exception error) {
                        created.close();
                        throw error;
                    }
                } catch (Exception error) {
                    status = AppLocale.tr("启动失败：", "Failed to start: ") + reason(error);
                    event(status);
                    cleanup();
                } finally {
                    if (pendingStarts.decrementAndGet() == 0 && server == null && !destroyed) {
                        main.post(this::stopIfIdle);
                    }
                }
            });
        } catch (RuntimeException rejected) {
            pendingStarts.decrementAndGet();
            if (server == null && !destroyed) {
                main.post(this::stopIfIdle);
            }
        }
        return START_NOT_STICKY;
    }

    private void stopIfIdle() {
        if (!destroyed && server == null && pendingStarts.get() == 0 && activeImports.get() == 0 && foreground) {
            if (stopSelfResult(latestStartId)) {
                foreground = false;
                stopping = false;
                stopForeground(STOP_FOREGROUND_REMOVE);
                notifyObservers();
            }
        }
    }

    private void announce() {
        PairingServer current = server;
        if (destroyed || current == null || !current.isRunning()) {
            return;
        }
        try {
            var links = discovery.links();
            boolean available = !links.isEmpty();
            String addresses = discovery.addresses(links);
            boolean open = current.isPairingOpen();
            if (!addresses.equals(wifiAddresses) || open != pairingOpen) {
                wifiAddresses = addresses;
                pairingOpen = open;
                notifyObservers();
            }
            boolean transitionedToWifi = available && current.isLoopbackOnly();
            boolean droppedWifi = !available && !current.isLoopbackOnly();
            if (available != wifiAvailable) {
                wifiAvailable = available;
                event(available
                        ? AppLocale.tr("Wi-Fi 已恢复，继续发送发现报文", "Wi-Fi restored; resuming discovery broadcasts")
                        : AppLocale.tr("Wi-Fi 已断开，已切换为仅本机回环传输", "Wi-Fi disconnected; switched to loopback only"));
            }
            if (transitionedToWifi || droppedWifi) {
                rebindServerForWifiState(available);
                current = server;
                if (current == null || !current.isRunning()) {
                    return;
                }
            }
            try {
                List<WifiDiscovery.WifiLink> announceLinks = current.isLoopbackOnly() ? Collections.emptyList() : links;
                int sent = discovery.announce(PairingProtocol.discovery(current.port(), guid), announceLinks);
                if (sent > 0) {
                    if (discoveryFailed) {
                        event(AppLocale.tr("发现报文发送已恢复", "Discovery broadcast recovered"));
                    }
                    discoveryFailed = false;
                }
            } catch (Exception error) {
                if (!discoveryFailed) {
                    event(AppLocale.tr("发现报文发送失败：", "Discovery broadcast failed: ") + reason(error));
                }
                discoveryFailed = true;
            }
            try {
                sendIfConnected(current);
                preparationError = "";
            } catch (Exception error) {
                String message = reason(error);
                if (!message.equals(preparationError)) {
                    event(AppLocale.tr("准备发送失败：", "Failed to prepare transfer: ") + message);
                }
                preparationError = message;
            }
        } catch (Exception error) {
            if (!discoveryFailed) {
                event(AppLocale.tr("发现报文发送失败：", "Discovery broadcast failed: ") + reason(error));
            }
            discoveryFailed = true;
        }
    }

    private void rebindServerForWifiState(boolean wifiNowAvailable) {
        if (destroyed) {
            return;
        }
        try {
            IdentityStore identity = identityStore;
            String currentGuid = guid;
            if (currentGuid == null || currentGuid.isEmpty()) {
                currentGuid = identity.guid();
            }
            guid = currentGuid;
            synchronized (PORT_LIFECYCLE_LOCK) {
                synchronized (lifecycle) {
                    if (destroyed) {
                        return;
                    }
                    PairingServer previous = server;
                    if (previous != null) {
                        previous.close();
                        server = null;
                    }
                    PairingServer replacement = new PairingServer(identity.keyPair(), identity, this::event);
                    try {
                        replacement.start(PairingProtocol.TCP_PORT, !wifiNowAvailable);
                        server = replacement;
                        pairingOpen = replacement.isPairingOpen();
                    } catch (Exception error) {
                        replacement.close();
                        throw error;
                    }
                }
            }
            notifyObservers();
        } catch (Exception error) {
            event(AppLocale.tr("切换监听接口失败：", "Failed to rebind listener: ") + reason(error));
        }
    }

    void stopPairing() {
        stopping = true;
        notifyObservers();
        int request = generation.incrementAndGet();
        try {
            worker.execute(() -> {
                pauseInFlight();
                cleanup();
                status = AppLocale.tr("配对服务已停止", "Pairing service stopped");
                event(status);
                main.post(() -> {
                    if (destroyed || request != generation.get()) {
                        return;
                    }
                    foreground = false;
                    stopping = false;
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                    notifyObservers();
                });
            });
        } catch (RuntimeException ignored) {
            foreground = false;
            stopping = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            notifyObservers();
        }
    }

    private void importPackage(Uri uri, String target, String deleteMpkgId) {
        Outbox.Job job = null;
        Outbox box = null;
        try {
            box = ensureOutbox();
            if (uri == null || !"content".equals(uri.getScheme())) {
                throw new IllegalArgumentException(
                        AppLocale.tr("请通过文件选择器选择 MPKG", "Select an MPKG file via the system file picker"));
            }
            String name = AppLocale.tr("待导入 MPKG", "Pending MPKG");
            try (Cursor cursor = getContentResolver()
                    .query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                    name = cursor.getString(0);
                }
            } catch (RuntimeException ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
            if (name.codePointCount(0, name.length()) > 160) {
                name = name.substring(0, name.offsetByCodePoints(0, 160));
            }
            boolean queuedInBackground;
            synchronized (transferTarget) {
                if (target == null || identityStore.get(target) == null) {
                    throw new IllegalArgumentException(AppLocale.tr("请先完成目标设备配对", "Please pair a target device first"));
                }
                Outbox.Job existing = box.job();
                queuedInBackground = existing != null && existing.active();
                if (!queuedInBackground) {
                    job = box.begin(target, name, deleteMpkgId);
                    markSessionTransfer(job);
                }
            }
            if (queuedInBackground) {
                event(AppLocale.tr("正在将 MPKG 加入传输队列…", "Adding MPKG to transfer queue…"));
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    if (input == null) {
                        throw new IllegalStateException(AppLocale.tr("无法打开所选文件", "Unable to open selected file"));
                    }
                    Outbox.Job queued = box.enqueueFromStream(target, name, deleteMpkgId, input);
                    Outbox.Job current = box.job();
                    if (current != null && current.id.equals(queued.id)) {
                        markSessionTransfer(current);
                    }
                }
                event(AppLocale.tr("MPKG 已加入传输队列", "MPKG added to transfer queue"));
                triggerSendIfConnectedAsync();
            } else {
                event(AppLocale.tr("正在读取所选 MPKG 文件", "Reading selected MPKG file"));
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    if (input == null) {
                        throw new IllegalStateException(AppLocale.tr("无法打开所选文件", "Unable to open selected file"));
                    }
                    box.importFile(job, input);
                }
                event(AppLocale.tr("MPKG 已就绪，请打开官方 App 接收", "MPKG ready; open the official app to receive"));
                triggerSendIfConnectedAsync();
            }
        } catch (Exception error) {
            if (job != null && box != null) {
                try {
                    Outbox.Job current = box.job();
                    if (current != null && current.id.equals(job.id) && current.active()) {
                        box.fail(job.id, reason(error));
                    }
                    Outbox.Job promoted = box.job();
                    if (promoted != null && promoted.active() && !promoted.id.equals(job.id)) {
                        markSessionTransfer(promoted);
                        triggerSendIfConnectedAsync();
                    }
                } catch (Exception ignored) {
                    // Ignored: best-effort operation.
                }
            }
            event(AppLocale.tr("文件未加入传输：", "File not queued for transfer: ") + reason(error));
        } finally {
            if (uri != null) {
                try {
                    getContentResolver().releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException ignored) {
                    // Ignored: optional read or probe failed; fallback applies.
                }
            }
            if (activeImports.decrementAndGet() == 0 && server == null && !destroyed) {
                main.post(this::stopIfIdle);
            }
        }
    }

    private void sendIfConnected(PairingServer current) throws Exception {
        Outbox box = ensureOutbox();
        Outbox.Job waiting = box.job();
        if (waiting == null || waiting.state != Outbox.State.WAITING || !current.isConnected(waiting.target)) {
            return;
        }
        Outbox.Job claimed = box.claim();
        if (claimed == null) {
            return;
        }
        markSessionTransfer(claimed);
        if (!current.isConnected(claimed.target)) {
            try {
                box.fail(claimed.id, AppLocale.tr(
                        "目标设备已断开连接，请重试发送",
                        "Target device disconnected; please retry transfer"));
            } catch (Exception ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
            return;
        }
        try {
            uploader.execute(() -> {
                resetTransferSpeed();
                try {
                    event(AppLocale.tr("开始发送 MPKG", "Starting MPKG transfer"));
                    current.sendMPKG(claimed.target, box.file(claimed), claimed.title, claimed.version,
                            () -> box.cancelled(claimed.id), (sent, total) -> {
                                box.progress(claimed.id, sent);
                                updateTransferSpeed(sent);
                                long now = SystemClock.elapsedRealtime();
                                boolean done = sent == total;
                                if (done || now - lastProgressNotice > 1000) {
                                    lastProgressNotice = now;
                                    refreshNotification();
                                }
                                if (done || now - lastUiProgressNotice >= UI_PROGRESS_THROTTLE_MS) {
                                    lastUiProgressNotice = now;
                                    notifyObservers();
                                }
                            });
                    if (box.sent(claimed.id)) {
                        if (!claimed.cleanupWallpaperId.isEmpty()) {
                            WorkshopTasks.deleteConvertedPackage(
                                    getApplicationContext(), claimed.cleanupWallpaperId);
                        }
                        Outbox.Job nextJob = box.job();
                        if (nextJob != null && nextJob.active()) {
                            markSessionTransfer(nextJob);
                            event(AppLocale.tr("文件已发送，继续发送队列中的下一项", "File sent; starting next queued transfer"));
                            triggerSendIfConnectedAsync();
                        } else {
                            scheduleTransferBarAutoDismiss(PeerTransferBarState.officialKey(claimed));
                            event(AppLocale.tr(
                                    "文件已发送，请在官方 App 确认导入和播放",
                                    "File sent; confirm import and playback in the official app"));
                        }
                    }
                } catch (Exception error) {
                    try {
                        boolean markedFailed = box.fail(claimed.id, AppLocale.trf(
                                "发送中断：%s；重试前请检查官方壁纸库",
                                "Transfer interrupted: %s; check the official app library before retrying",
                                reason(error)));
                        if (markedFailed) {
                            Outbox.Job nextJob = box.job();
                            if (nextJob != null && nextJob.active()) {
                                markSessionTransfer(nextJob);
                                triggerSendIfConnectedAsync();
                            }
                        }
                    } catch (Exception storeError) {
                        event(AppLocale.tr("无法保存任务状态：", "Failed to save transfer status: ") + reason(storeError));
                    }
                    event(AppLocale.tr("传输已结束：", "Transfer ended: ") + reason(error));
                } finally {
                    resetTransferSpeed();
                }
            });
        } catch (RuntimeException rejected) {
            try {
                box.fail(claimed.id, AppLocale.tr("服务正在停止，请重试发送", "Service is stopping; please retry transfer"));
            } catch (Exception ignored) {
                // Ignored: best-effort operation.
            }
        }
    }

    Outbox.Job job() {
        Outbox box = outbox;
        return box == null ? null : box.job();
    }

    List<Outbox.Job> queuedJobs() {
        Outbox box = outbox;
        return box == null ? List.of() : box.queuedJobs();
    }

    List<Outbox.Job> failedJobs() {
        Outbox box = outbox;
        return box == null ? List.of() : box.failedJobs();
    }

    int queuedTransferCount() {
        Outbox box = outbox;
        return box == null ? 0 : box.queuedCount();
    }

    int failedTransferCount() {
        Outbox box = outbox;
        return box == null ? 0 : box.failedCount();
    }

    long activeTransferSpeedBytesPerSec() {
        Outbox.Job current = job();
        return current != null && current.state == Outbox.State.SENDING ? activeTransferSpeedBytesPerSec : 0L;
    }

    private void resetTransferSpeed() {
        activeTransferSpeedBytesPerSec = 0L;
        speedWindowStartMs = 0L;
        speedWindowStartBytes = 0L;
    }

    private void updateTransferSpeed(long sentBytes) {
        long now = SystemClock.uptimeMillis();
        if (speedWindowStartMs <= 0L || sentBytes < speedWindowStartBytes) {
            speedWindowStartMs = now;
            speedWindowStartBytes = sentBytes;
            activeTransferSpeedBytesPerSec = 0L;
            return;
        }
        long elapsed = now - speedWindowStartMs;
        if (elapsed >= 500L) {
            long delta = Math.max(0L, sentBytes - speedWindowStartBytes);
            long instant = (delta * 1000L) / elapsed;
            long prev = activeTransferSpeedBytesPerSec;
            activeTransferSpeedBytesPerSec = prev <= 0L ? instant : (prev * 3L + instant * 2L) / 5L;
            speedWindowStartMs = now;
            speedWindowStartBytes = sentBytes;
        }
    }

    private void triggerSendIfConnectedAsync() {
        MirageExecutors.executeQuietly(worker, () -> {
            PairingServer current = server;
            if (destroyed || current == null || !current.isRunning()) {
                return;
            }
            try {
                sendIfConnected(current);
            } catch (Exception ignored) {
                // Next announce tick will retry automatically.
            }
        });
    }

    Map<String, String> targets() { return identityStore.targets(); }

    void forgetDevice(String identifier, Consumer<String> complete) {
        try {
            worker.execute(() -> {
                String failure = null;
                try {
                    synchronized (transferTarget) {
                        Outbox box = ensureOutbox();
                        Outbox.Job cancelled = box.purgeForTarget(identifier);
                        PairingServer current = server;
                        if (cancelled != null && current != null) {
                            current.cancelTransfer(cancelled.target);
                        }
                        if (current == null) {
                            identityStore.remove(identifier);
                        } else {
                            current.forget(identifier);
                        }
                    }
                    event(AppLocale.tr("已忘记设备", "Device forgotten"));
                } catch (Exception error) { failure = reason(error); }
                String result = failure;
                main.post(() -> complete.accept(result));
            });
        } catch (RuntimeException rejected) {
            main.post(() -> complete.accept(AppLocale.tr("配对服务已停止，请重试", "Pairing service stopped; please retry")));
        }
    }

    void cancelTransfer() {
        MirageExecutors.executeQuietly(worker, () -> {
            try {
                Outbox box = outbox;
                Outbox.Job cancelled = box == null ? null : box.cancel();
                PairingServer current = server;
                if (cancelled != null && current != null) {
                    current.cancelTransfer(cancelled.target);
                }
                Outbox.Job nextJob = box == null ? null : box.job();
                if (nextJob != null && nextJob.active()) {
                    markSessionTransfer(nextJob);
                    triggerSendIfConnectedAsync();
                }
                event(AppLocale.tr("传输任务已取消", "Transfer cancelled"));
            } catch (Exception error) {
                event(AppLocale.tr("无法取消：", "Unable to cancel: ") + reason(error));
            }
        });
    }

    void cancelAllTransfers() {
        MirageExecutors.executeQuietly(worker, () -> {
            try {
                Outbox box = outbox;
                Outbox.Job cancelled = box == null ? null : box.cancelAll();
                PairingServer current = server;
                if (cancelled != null && current != null) {
                    current.cancelTransfer(cancelled.target);
                }
                event(AppLocale.tr("已取消全部官方 App 传输任务", "Cancelled all official app transfers"));
            } catch (Exception error) {
                event(AppLocale.tr("无法取消：", "Unable to cancel: ") + reason(error));
            }
        });
    }

    void cancelQueuedTransfer(String id) {
        MirageExecutors.executeQuietly(worker, () -> {
            try {
                Outbox box = ensureOutbox();
                if (box.cancelQueued(id)) {
                    event(AppLocale.tr("已移除排队中的传输任务", "Removed queued transfer"));
                }
            } catch (Exception error) {
                event(AppLocale.tr("无法移除：", "Unable to remove: ") + reason(error));
            }
        });
    }

    void prioritizeQueuedTransfer(String id) {
        MirageExecutors.executeQuietly(worker, () -> {
            try {
                Outbox box = ensureOutbox();
                if (box.prioritizeQueued(id)) {
                    notifyObservers();
                }
            } catch (Exception error) {
                event(AppLocale.tr("无法调整顺序：", "Unable to reorder: ") + reason(error));
            }
        });
    }

    void reorderQueuedTransfer(String fromId, String toId) {
        MirageExecutors.executeQuietly(worker, () -> {
            try {
                Outbox box = ensureOutbox();
                if (box.reorderQueued(fromId, toId)) {
                    notifyObservers();
                }
            } catch (Exception error) {
                event(AppLocale.tr("无法调整顺序：", "Unable to reorder: ") + reason(error));
            }
        });
    }

    void retryTransfer(String id) {
        MirageExecutors.executeQuietly(worker, () -> {
            try {
                Outbox box = ensureOutbox();
                Outbox.Job retried;
                synchronized (transferTarget) {
                    retried = box.retryJob(id);
                    if (retried != null && identityStore.get(retried.target) == null) {
                        box.purgeForTarget(retried.target);
                        throw new IllegalStateException(AppLocale.tr(
                                "目标设备已被忘记，请重新配对后再发送",
                                "Target device was forgotten; pair again before sending"));
                    }
                    Outbox.Job current = box.job();
                    if (current != null && retried != null && current.id.equals(retried.id)) {
                        markSessionTransfer(current);
                    }
                }
                if (retried != null) {
                    event(AppLocale.tr("任务已重新排队", "Transfer re-queued"));
                    triggerSendIfConnectedAsync();
                }
            } catch (Exception error) {
                event(AppLocale.tr("无法重试：", "Unable to retry: ") + reason(error));
            }
        });
    }

    void removeFailedTransfer(String id) {
        MirageExecutors.executeQuietly(worker, () -> {
            try {
                Outbox box = ensureOutbox();
                if (box.removeFailed(id)) {
                    notifyObservers();
                }
            } catch (Exception error) {
                event(AppLocale.tr("无法移除：", "Unable to remove: ") + reason(error));
            }
        });
    }

    void clearFailedTransfers() {
        MirageExecutors.executeQuietly(worker, () -> {
            try {
                Outbox box = ensureOutbox();
                box.clearFailed();
                notifyObservers();
            } catch (Exception error) {
                event(AppLocale.tr("无法清理：", "Unable to clear: ") + reason(error));
            }
        });
    }

    void clearTransfer() {
        MirageExecutors.executeQuietly(worker, () -> {
            try {
                if (outbox != null) {
                    outbox.clear();
                }
                event(AppLocale.tr("传输任务与缓存已清理", "Transfer history and cache cleared"));
            } catch (Exception error) {
                event(AppLocale.tr("无法清理：", "Unable to clear: ") + reason(error));
            }
        });
    }

    private void pauseInFlight() {
        Outbox.Job job = job();
        if (job != null && (job.state == Outbox.State.SENDING || job.state == Outbox.State.IMPORTING)) {
            try {
                outbox.fail(job.id, AppLocale.tr(
                        "服务已停止，重试前请检查官方壁纸库",
                        "Service stopped; check the official app library before retrying"));
            } catch (Exception error) {
                event(AppLocale.tr("无法保存任务状态：", "Failed to save transfer status: ") + reason(error));
            }
        }
    }

    private void cleanup() {
        synchronized (PORT_LIFECYCLE_LOCK) {
            synchronized (lifecycle) {
                if (discoveryTask != null) {
                    discoveryTask.cancel(false);
                    discoveryTask = null;
                }
                if (server != null) {
                    server.close();
                }
                server = null;
                if (multicastLock != null && multicastLock.isHeld()) {
                    multicastLock.release();
                }
                multicastLock = null;
            }
        }
        notifyObservers();
    }

    void event(String message) {
        String timestamp = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        synchronized (logs) {
            logs.addLast(timestamp + "  " + message);
            while (logs.size() > 100) {
                logs.removeFirst();
            }
        }
        refreshNotification();
        notifyObservers();
    }

    void observe(Runnable observer) { observers.add(observer); }
    void removeObserver(Runnable observer) { observers.remove(observer); }

    private void notifyObservers() {
        if (destroyed || observers.isEmpty() || !observerUpdateQueued.compareAndSet(false, true)) {
            return;
        }
        main.post(() -> {
            observerUpdateQueued.set(false);
            for (Runnable observer : observers) {
                observer.run();
            }
        });
    }

    private void refreshNotification() {
        if (!foreground || destroyed || !notificationUpdateQueued.compareAndSet(false, true)) {
            return;
        }
        main.post(() -> {
            notificationUpdateQueued.set(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (foreground && !destroyed && nm != null) {
                nm.notify(NOTIFICATION, notification());
            }
        });
    }

    String logs() {
        synchronized (logs) { return String.join("\n", logs); }
    }

    PairingServer server() { return server; }
    String addresses() { return wifiAddresses; }
    boolean hasConnectedDevice() {
        PairingServer current = server;
        return current != null && current.hasConnectedDevice();
    }

    List<PairingServer.Device> connectedDevices() {
        PairingServer current = server;
        if (current == null || !current.isRunning()) {
            return List.of();
        }
        List<PairingServer.Device> all = current.devices();
        List<PairingServer.Device> connected = new ArrayList<>();
        for (PairingServer.Device device : all) {
            if (current.isConnected(device.identifier)) {
                connected.add(device);
            }
        }
        return connected;
    }
    String status() {
        PairingServer current = server;
        if (current == null) {
            return status.isEmpty() ? AppLocale.tr("尚未开始配对", "Pairing not started") : status;
        }
        if (current.hasConnectedDevice()) {
            return AppLocale.tr("已连接 · Wallpaper Engine", "Connected · Wallpaper Engine");
        }
        if (!wifiAvailable) {
            return AppLocale.tr("Wi-Fi 已断开，请重新连接", "Wi-Fi disconnected; please reconnect");
        }
        if (current.isPairingOpen()) {
            return AppLocale.tr("等待 Wallpaper Engine 配对", "Waiting for Wallpaper Engine to pair");
        }
        return AppLocale.tr(
                "等待已配对设备重连 · 可生成新 PIN", "Waiting for paired device to reconnect · You can generate a new PIN");
    }

    private Notification notification() {
        Outbox.Job job = job();
        int queued = queuedTransferCount();
        Intent targetIntent = (job != null && job.active()) || queued > 0
                ? new Intent(this, DownloadProgressActivity.class)
                        .putExtra(DownloadProgressActivity.EXTRA_FOCUS_TRANSFER, true)
                : new Intent(this, OfficialTransferActivity.class);
        PendingIntent open = PendingIntent.getActivity(this, 0, targetIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, PairingService.class).setAction(STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String bodyText;
        if (job != null && job.active()) {
            String queueSuffix = queued > 0 ? AppLocale.trf(" · 排队 +%d", " · +%d queued", queued) : "";
            bodyText = job.message + queueSuffix;
        } else {
            bodyText = status();
        }
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_pairing)
                .setContentTitle(getString(R.string.brand_name))
                .setContentText(bodyText)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, AppLocale.tr("停止", "Stop"), stop).build());
        if (job != null && job.state == Outbox.State.SENDING) {
            builder.setProgress(100, (int) (job.sent * 100 / Math.max(1, job.size)), false);
        }
        return builder.build();
    }

    @Override public void onTimeout(int startId, int fgsType) {
        generation.incrementAndGet();
        event(AppLocale.tr("系统已结束本次后台配对服务", "System ended the background pairing service"));
        status = AppLocale.tr("后台服务已到时，请重新开始", "Background service timed out; please restart");
        foreground = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        startSerializedTeardown("mirage-pair-timeout");
        stopSelf();
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (sActiveInstance == this) {
            sActiveInstance = null;
        }
        generation.incrementAndGet();
        worker.shutdownNow();
        importer.shutdownNow();
        uploader.shutdownNow();
        main.removeCallbacksAndMessages(null);
        if (discovery != null) {
            discovery.close();
        }
        // Run cleanup() off the main thread once under PORT_LIFECYCLE_LOCK; any immediate
        // restart's worker thread serializes on PORT_LIFECYCLE_LOCK before binding TCP 7889.
        startSerializedTeardown("mirage-pair-destroy");
        super.onDestroy();
    }

    private void startSerializedTeardown(String threadName) {
        if (!teardownStarted.compareAndSet(false, true)) {
            return;
        }
        Thread teardown = new Thread(() -> {
            pauseInFlight();
            cleanup();
        }, threadName);
        teardown.setDaemon(true);
        teardown.start();
    }

    private String reason(Exception error) {
        if (error instanceof java.net.BindException) {
            return AppLocale.tr(
                    "TCP 7889 端口被占用，请关闭其他配对服务后重试",
                    "Port TCP 7889 is already in use; close the other pairing service and retry");
        }
        String message = error.getMessage();
        return message == null ? error.getClass().getSimpleName() : message;
    }
}
