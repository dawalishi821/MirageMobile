package cn.mirage.mobilehelper;

import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.LinkAddress;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import cn.mirage.mobilehelper.sync.SyncClient;
import cn.mirage.mobilehelper.sync.SyncHandshake;
import cn.mirage.mobilehelper.sync.SyncManifestBuilder;
import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.mobilehelper.sync.SyncServer;
import cn.mirage.mobilehelper.sync.SyncTransferEngine;
import cn.mirage.mobilehelper.sync.SyncTrustStore;
import cn.mirage.scene.SceneConfig;

/**
 * Foreground data-sync service hosting {@link SyncServer}, {@link SyncNsdDiscovery}, PIN/QR pairing
 * windows, and bidirectional original wallpaper transfers ({@code video}, {@code scene}, {@code web}).
 */
public final class PeerSyncService extends Service {
    static final String ACTION_START = "cn.mirage.mobilehelper.action.PEER_SYNC_START";
    static final String ACTION_AUTO_START = "cn.mirage.mobilehelper.action.PEER_SYNC_AUTO_START";
    static final String ACTION_STOP = "cn.mirage.mobilehelper.action.PEER_SYNC_STOP";
    static final String STAGING_DIR_NAME = "mirage-peer-sync-staging";

    private static final String PREFS_NAME = "peer-sync-settings";
    private static final String KEY_AUTO_START = "auto_start_on_launch";
    private static final long PAIRING_WINDOW_MS = 180_000L;
    private static final long NOTIFICATION_THROTTLE_MS = 900L;
    private static final long PROGRESS_OBSERVER_THROTTLE_MS = 80L;
    private static final long AUTO_DISMISS_TRANSFER_BAR_MS = 4_000L;
    private static final long TRANSFER_LOCK_TIMEOUT_MS = 30L * 60L * 1000L;
    private static final long NETWORK_CHANGE_DEBOUNCE_MS = 800L;
    private static final int PROBE_POOL_THREADS = 4;
    private static final long PROBE_THREAD_KEEP_ALIVE_SEC = 30L;
    private static final long INITIAL_PROBE_DELAY_MS = 1_200L;
    private static final long INBOUND_PROBE_COOLDOWN_MS = 30_000L;
    private static final long VERIFIED_PEER_REVALIDATE_MS = 90_000L;

    private record ProbeInvalidation(long epoch, boolean wasInFlight, boolean hadOtherProbing) {}
    private record VerifiedEntry(SyncClient.VerifiedPeer peer, long verifiedAtUptimeMs) {}

    record PairOutcome(SyncProtocol.PeerInfo peer, String error, boolean hostError) {}

    record EnqueueFeedback(
            PeerTransferQueue.EnqueueStatus status,
            int queuePosition,
            String errorMessage) {}

    record TransferQueueSnapshot(
            TransferSnapshot active,
            long activeSpeedBytesPerSec,
            List<PeerTransferQueue.OutboundRequest> queued,
            List<PeerTransferQueue.FailedTransfer> failed) {}

    enum AutoStartAction {
        NONE,
        START_SERVICE,
        REFRESH_EXISTING
    }

    static final class TransferSnapshot {
        final boolean active;
        final boolean incoming;
        final boolean preparing;
        final String transferId;
        final String title;
        final String peerName;
        final long transferredBytes;
        final long totalBytes;
        final String currentPath;
        final boolean completed;
        final String savedId;
        final String errorMessage;

        TransferSnapshot(
                boolean active,
                boolean incoming,
                String transferId,
                String title,
                String peerName,
                long transferredBytes,
                long totalBytes,
                String currentPath,
                boolean completed,
                String savedId,
                String errorMessage) {
            this(active, incoming, false, transferId, title, peerName,
                    transferredBytes, totalBytes, currentPath, completed, savedId, errorMessage);
        }

        TransferSnapshot(
                boolean active,
                boolean incoming,
                boolean preparing,
                String transferId,
                String title,
                String peerName,
                long transferredBytes,
                long totalBytes,
                String currentPath,
                boolean completed,
                String savedId,
                String errorMessage) {
            this.active = active;
            this.incoming = incoming;
            this.preparing = active && preparing;
            this.transferId = transferId == null ? "" : transferId;
            this.title = title == null ? "" : title;
            this.peerName = peerName == null ? "" : peerName;
            this.transferredBytes = Math.max(0L, transferredBytes);
            this.totalBytes = Math.max(0L, totalBytes);
            this.currentPath = currentPath == null ? "" : currentPath;
            this.completed = completed;
            this.savedId = savedId == null ? "" : savedId;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
        }
    }

    static final class PairingWindow {
        final String pin;
        final String qrUri;
        final long expiresAtMs;

        PairingWindow(String pin, String qrUri, long expiresAtMs) {
            this.pin = pin == null ? "" : pin;
            this.qrUri = qrUri == null ? "" : qrUri;
            this.expiresAtMs = expiresAtMs;
        }
    }

    final class LocalBinder extends Binder {
        PeerSyncService service() {
            return PeerSyncService.this;
        }
    }

    private static final CopyOnWriteArraySet<Runnable> GLOBAL_OBSERVERS = new CopyOnWriteArraySet<>();
    private static volatile PeerSyncService sActiveInstance;
    private static volatile boolean sUserStoppedInSession;
    private static volatile String sDismissedTransferId = "";

    static PeerSyncService activeInstance() {
        return sActiveInstance;
    }

    static boolean isWallpaperQueuedOrActive(String wallpaperId) {
        PeerSyncService s = sActiveInstance;
        if (s == null || s.destroyed || wallpaperId == null || wallpaperId.isEmpty()) {
            return false;
        }
        synchronized (s.transferLock) {
            return s.transferQueue.containsWallpaperId(wallpaperId);
        }
    }

    static boolean isActiveService() {
        PeerSyncService s = sActiveInstance;
        return s != null && !s.destroyed && !s.stopping && s.isRunning();
    }

    static boolean isTransferInProgress() {
        PeerSyncService s = sActiveInstance;
        if (s == null || s.destroyed || s.stopping) {
            return false;
        }
        synchronized (s.transferLock) {
            return (s.transferSnapshot != null && s.transferSnapshot.active)
                    || s.transferQueue.queuedCount() > 0;
        }
    }

    static boolean isAutoStartEnabled(Context context) {
        if (context == null) {
            return false;
        }
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (prefs.contains(KEY_AUTO_START)) {
            return prefs.getBoolean(KEY_AUTO_START, false);
        }
        PeerSyncService existing = sActiveInstance;
        if (existing != null && !existing.destroyed && existing.identityStore != null) {
            return !existing.identityStore.list().isEmpty();
        }
        return !new SyncIdentityStore(context).list().isEmpty();
    }

    static void setAutoStartEnabled(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_START, enabled)
                .apply();
    }

    static AutoStartAction decideAutoStartAction(
            boolean peerServiceRunning,
            boolean pairingServiceActive,
            boolean pairingTransferActive,
            boolean userStoppedInSession) {
        return decideAutoStartAction(
                true,
                peerServiceRunning,
                pairingServiceActive,
                pairingTransferActive,
                userStoppedInSession);
    }

    static AutoStartAction decideAutoStartAction(
            boolean autoStartEnabled,
            boolean peerServiceRunning,
            boolean pairingServiceActive,
            boolean pairingTransferActive,
            boolean userStoppedInSession) {
        if (pairingServiceActive || pairingTransferActive) {
            return AutoStartAction.NONE;
        }
        if (peerServiceRunning) {
            return AutoStartAction.REFRESH_EXISTING;
        }
        if (!autoStartEnabled || userStoppedInSession) {
            return AutoStartAction.NONE;
        }
        return AutoStartAction.START_SERVICE;
    }

    static void ensureAutoDiscoveryStarted(Context context) {
        if (context == null) {
            return;
        }
        PeerSyncService existing = sActiveInstance;
        boolean peerRunning = existing != null && !existing.destroyed && !existing.stopping && existing.isRunning();
        boolean autoStartEnabled = peerRunning || isAutoStartEnabled(context);
        AutoStartAction action = decideAutoStartAction(
                autoStartEnabled,
                peerRunning,
                PairingService.isActiveService(),
                PairingService.isTransferInProgress(),
                sUserStoppedInSession);
        if (action == AutoStartAction.REFRESH_EXISTING && existing != null) {
            existing.onAppForegrounded();
        } else if (action == AutoStartAction.START_SERVICE) {
            try {
                context.startService(
                        new Intent(context, PeerSyncService.class).setAction(ACTION_AUTO_START));
            } catch (RuntimeException ignored) {
                // Background / OEM restrictions: user can still start manually from PeerSyncActivity.
            }
        }
    }

    static String dismissedTransferId() {
        return sDismissedTransferId;
    }

    static void dismissTransferBar(String transferId) {
        if (transferId == null || transferId.trim().isEmpty()) {
            return;
        }
        String canonical = SyncProtocol.canonicalTransferId(transferId);
        if (canonical.equals(sDismissedTransferId)) {
            return;
        }
        sDismissedTransferId = canonical;
        PeerSyncService active = sActiveInstance;
        if (active != null && !active.destroyed) {
            active.notifyGlobalObservers();
        } else {
            new Handler(Looper.getMainLooper()).post(() -> {
                for (Runnable r : GLOBAL_OBSERVERS) {
                    r.run();
                }
            });
        }
    }

    static void observeGlobal(Runnable observer) {
        if (observer != null) {
            GLOBAL_OBSERVERS.add(observer);
        }
    }

    static void removeGlobalObserver(Runnable observer) {
        if (observer != null) {
            GLOBAL_OBSERVERS.remove(observer);
        }
    }

    static void stopIfRunning() {
        PeerSyncService s = sActiveInstance;
        if (s != null && !s.destroyed && (s.foreground || s.isRunning())) {
            s.stopping = true;
            s.notifyGlobalObservers();
            s.mainHandler.post(s::stopServiceAndSelf);
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArraySet<Runnable> observers = new CopyOnWriteArraySet<>();
    private final AtomicBoolean observerNotifyQueued = new AtomicBoolean(false);
    private final Object progressNotifyLock = new Object();
    private long lastProgressObserverMs;
    private boolean progressNotifyDeferred;
    private final Runnable deferredProgressNotify = () -> {
        synchronized (progressNotifyLock) {
            progressNotifyDeferred = false;
            lastProgressObserverMs = SystemClock.uptimeMillis();
        }
        notifyObservers();
    };
    private final Object logLock = new Object();
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private final Object transferLock = new Object();
    private final Object probeLock = new Object();

    private final ExecutorService ioExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "mirage-peer-sync-io");
        t.setDaemon(true);
        return t;
    });
    private final ThreadPoolExecutor probeExecutor = createProbeExecutor();

    private static ThreadPoolExecutor createProbeExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                PROBE_POOL_THREADS,
                PROBE_POOL_THREADS,
                PROBE_THREAD_KEEP_ALIVE_SEC,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "mirage-peer-sync-probe");
                    t.setDaemon(true);
                    return t;
                });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private SyncIdentityStore identityStore;
    private SyncTrustStore.PairingGate pairingGate;
    private WifiDiscovery wifiDiscovery;
    private SyncNsdDiscovery nsdDiscovery;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock transferWakeLock;
    private WifiManager.WifiLock transferWifiLock;
    private SyncServer syncServer;
    private volatile SyncHandshake.LocalIdentity cachedLocalIdentity;

    private boolean foreground;
    private volatile boolean destroyed;
    private volatile boolean started;
    private volatile boolean stopping;
    private volatile String lastStartError = "";
    private long lastNotificationMs;
    private boolean notifyQueued;
    private Runnable autoDismissTransferBarTask;

    private boolean transferBusy;
    private String activeIncomingPeerId = "";
    private String activeOutboundPeerId = "";
    private AtomicBoolean activeCancelFlag = new AtomicBoolean(false);
    private Socket activeOutboundSocket;
    private SyncHandshake.SyncSession activeOutboundSession;
    private SyncHandshake.SyncSession activeIncomingSession;
    private TransferSnapshot transferSnapshot;
    private final PeerTransferQueue transferQueue = new PeerTransferQueue();
    private long transferSpeedBytesPerSec;
    private long speedWindowStartMs;
    private long speedWindowStartBytes;

    private String activeQrToken = "";
    private String activeQrUri = "";
    private long pairingExpiresAtMs;
    private Runnable pairingExpiryRunnable;
    private List<String> lastObservedIps = List.of();
    private final Runnable networkRefreshTask = this::handleNetworkChanged;
    private volatile List<SyncNsdDiscovery.DiscoveredPeer> discoveredPeers = List.of();
    private final Map<String, VerifiedEntry> verifiedOnlinePeers = new LinkedHashMap<>();
    private final Map<String, Long> probingDeviceIds = new HashMap<>();
    private final Map<String, Long> lastInboundProbeMs = new HashMap<>();
    private final Set<Socket> activeProbeSockets = new LinkedHashSet<>();
    private long probeEpoch = 0L;
    private boolean probeInFlight = false;
    private Runnable pendingProbeTask;
    private int latestStartId;

    private boolean submitIo(Runnable task) {
        if (destroyed || ioExecutor.isShutdown()) {
            return false;
        }
        try {
            ioExecutor.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        identityStore = new SyncIdentityStore(this);
        pairingGate = new SyncTrustStore.PairingGate();
        wifiDiscovery = new WifiDiscovery(this, this::scheduleNetworkChangeCheck);
        nsdDiscovery = new SyncNsdDiscovery(this, new SyncNsdDiscovery.Listener() {
            @Override
            public void onPeersChanged(List<SyncNsdDiscovery.DiscoveredPeer> peers) {
                List<SyncNsdDiscovery.DiscoveredPeer> previous = discoveredPeers;
                discoveredPeers = peers;
                reconcileVerifiedPeersWithNsd(previous, peers);
                submitIo(() -> syncDiscoveredTrustedEndpoints(peers));
                notifyObservers();
            }

            @Override
            public void onLog(String message) {
                appendLog(message);
            }
        });
        PeerSyncNotifications.ensureChannel(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            sUserStoppedInSession = true;
            stopping = true;
            stopServiceAndSelf(startId);
            return START_NOT_STICKY;
        }
        if (ACTION_AUTO_START.equals(action)) {
            // Keep idle auto-discovery non-foreground so Android 15's shared 6h/24h dataSync FGS
            // quota is reserved for user-started sessions and active transfers.
            if (PairingService.isActiveService()
                    || PairingService.isTransferInProgress()
                    || sUserStoppedInSession
                    || !isAutoStartEnabled(this)) {
                stopServiceAndSelf(startId);
                return START_NOT_STICKY;
            }
            stopping = false;
            startServiceEngine();
            return START_NOT_STICKY;
        }
        if (!ensureForeground()) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (PairingService.isActiveService() || PairingService.isTransferInProgress()) {
            lastStartError = AppLocale.tr(
                    "官方 App 配对正在使用，请先切换到 Mirage 互传",
                    "Official app pairing is active; switch to Mirage Peer Sync first");
            stopServiceAndSelf(startId);
            return START_NOT_STICKY;
        }
        sUserStoppedInSession = false;
        stopping = false;
        startServiceEngine();
        return START_NOT_STICKY;
    }

    void stopServiceAndSelf() {
        stopServiceAndSelf(latestStartId);
    }

    private void stopServiceAndSelf(int startId) {
        stopServiceEngine();
        stopping = false;
        boolean stopped = startId > 0 ? stopSelfResult(startId) : false;
        if (stopped || startId <= 0) {
            if (foreground) {
                foreground = false;
                stopForeground(STOP_FOREGROUND_REMOVE);
            }
            if (startId <= 0) {
                stopSelf();
            }
        }
        notifyGlobalObservers();
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        appendLog(AppLocale.tr("系统触发后台同步超时，正在停止服务", "Foreground sync timeout reached; stopping service"));
        stopServiceEngine();
        stopForeground(STOP_FOREGROUND_REMOVE);
        foreground = false;
        stopSelf(startId);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (sActiveInstance == this) {
            sActiveInstance = null;
        }
        stopServiceEngine();
        mainHandler.removeCallbacksAndMessages(null);
        observers.clear();
        notifyGlobalObservers();
        try {
            wifiDiscovery.close();
        } catch (Exception ignored) {
            // Ignored: best-effort cleanup.
        }
        ioExecutor.shutdownNow();
        probeExecutor.shutdownNow();
        super.onDestroy();
    }

    synchronized boolean isRunning() {
        return started && !stopping && syncServer != null && syncServer.isRunning();
    }

    String lastStartError() {
        return lastStartError;
    }

    synchronized int listenPort() {
        return syncServer != null ? syncServer.port() : 0;
    }

    String shortFingerprint() {
        return identityStore != null ? identityStore.shortFingerprint() : "";
    }

    List<String> localCapabilities() {
        return identityStore != null ? identityStore.supportedCapabilities() : List.of();
    }

    String localAddressesText() {
        List<String> ips = localIpv4Addresses();
        return ips.isEmpty() ? "" : String.join(", ", ips);
    }

    List<SyncNsdDiscovery.DiscoveredPeer> discoveredPeers() {
        return discoveredPeers;
    }

    List<SyncTrustStore.TrustedPeer> trustedPeers() {
        return identityStore != null ? identityStore.list() : List.of();
    }

    private boolean isSearchingPeers() {
        synchronized (probeLock) {
            return probeInFlight || pendingProbeTask != null;
        }
    }

    List<SyncNsdDiscovery.DiscoveredPeer> onlineTrustedPeers() {
        List<SyncTrustStore.TrustedPeer> trusted = trustedPeers();
        if (trusted.isEmpty()) {
            return List.of();
        }
        List<SyncNsdDiscovery.DiscoveredPeer> currentDiscovered = discoveredPeers;
        List<SyncClient.VerifiedPeer> discoveredConverted = new ArrayList<>(currentDiscovered.size());
        for (SyncNsdDiscovery.DiscoveredPeer dp : currentDiscovered) {
            discoveredConverted.add(new SyncClient.VerifiedPeer(
                    dp.serviceName(),
                    dp.deviceId(),
                    dp.name(),
                    dp.platform(),
                    dp.capabilities(),
                    dp.host(),
                    dp.port()));
        }
        List<SyncClient.VerifiedPeer> verifiedSnapshot;
        boolean needsRevalidate = false;
        long nowUptime = SystemClock.uptimeMillis();
        synchronized (probeLock) {
            if (verifiedOnlinePeers.isEmpty()) {
                verifiedSnapshot = List.of();
            } else {
                verifiedSnapshot = new ArrayList<>(verifiedOnlinePeers.size());
                for (VerifiedEntry entry : verifiedOnlinePeers.values()) {
                    verifiedSnapshot.add(entry.peer());
                    if (!probeInFlight
                            && pendingProbeTask == null
                            && nowUptime - entry.verifiedAtUptimeMs() >= VERIFIED_PEER_REVALIDATE_MS) {
                        needsRevalidate = true;
                    }
                }
            }
        }
        if (needsRevalidate && isRunning()) {
            scheduleSavedPeerReachabilityProbe(0L, false);
        }
        List<SyncClient.VerifiedPeer> merged = SyncClient.onlineTrustedPeers(
                discoveredConverted, verifiedSnapshot, trusted);
        if (merged.isEmpty()) {
            return List.of();
        }
        List<SyncNsdDiscovery.DiscoveredPeer> online = new ArrayList<>(merged.size());
        for (SyncClient.VerifiedPeer vp : merged) {
            online.add(new SyncNsdDiscovery.DiscoveredPeer(
                    vp.serviceName(),
                    vp.deviceId(),
                    vp.name(),
                    vp.platform(),
                    vp.capabilities(),
                    vp.host(),
                    vp.port()));
        }
        return online;
    }

    boolean hasOnlineTrustedPeer() {
        if (!isRunning()) {
            return false;
        }
        if (!onlineTrustedPeers().isEmpty()) {
            return true;
        }
        TransferSnapshot snap = transferSnapshot();
        return snap != null && snap.active;
    }

    String bannerStatus() {
        if (!isRunning()) {
            return AppLocale.tr("未连接", "Disconnected");
        }
        List<SyncNsdDiscovery.DiscoveredPeer> online = onlineTrustedPeers();
        if (!online.isEmpty()) {
            boolean hasDesktop = false;
            for (SyncNsdDiscovery.DiscoveredPeer dp : online) {
                if (!"android".equalsIgnoreCase(dp.platform())) {
                    hasDesktop = true;
                    break;
                }
            }
            return hasDesktop
                    ? AppLocale.tr("已连接 · Mirage Wallpaper", "Connected · Mirage Wallpaper")
                    : AppLocale.tr("已连接 · Mirage Mobile", "Connected · Mirage Mobile");
        }
        TransferSnapshot snap = transferSnapshot();
        if (snap != null && snap.active) {
            return AppLocale.tr("已连接 · Mirage Wallpaper", "Connected · Mirage Wallpaper");
        }
        List<SyncNsdDiscovery.DiscoveredPeer> nearby = discoveredPeers;
        if (!nearby.isEmpty()) {
            if (nearby.size() == 1) {
                return AppLocale.trf(
                        "发现 %s · 点击配对",
                        "Found %s · Tap to pair",
                        nearby.get(0).name());
            }
            return AppLocale.trf(
                    "发现 %d 台 Mirage 设备 · 点击配对",
                    "Found %d Mirage devices · Tap to pair",
                    nearby.size());
        }
        if (isSearchingPeers()) {
            return AppLocale.tr("正在搜寻 Mirage 互传设备…", "Searching for Mirage devices…");
        }
        return AppLocale.tr("Mirage 互传等待设备", "Mirage Sync waiting for peer");
    }

    TransferSnapshot transferSnapshot() {
        synchronized (transferLock) {
            return transferSnapshot;
        }
    }

    int queuedTransferCount() {
        synchronized (transferLock) {
            return transferQueue.queuedCount();
        }
    }

    int failedTransferCount() {
        synchronized (transferLock) {
            return transferQueue.failedCount();
        }
    }

    TransferQueueSnapshot transferQueueSnapshot() {
        synchronized (transferLock) {
            TransferSnapshot active = transferSnapshot != null && transferSnapshot.active ? transferSnapshot : null;
            long speed = active != null && !active.preparing ? transferSpeedBytesPerSec : 0L;
            return new TransferQueueSnapshot(
                    active,
                    speed,
                    transferQueue.queuedSnapshot(),
                    transferQueue.failedSnapshot());
        }
    }

    synchronized PairingWindow pairingWindow() {
        if (!pairingGate.isPinOpen() && !pairingGate.isQrOpen()) {
            return null;
        }
        long remaining = pairingExpiresAtMs - System.currentTimeMillis();
        if (remaining <= 0L) {
            closePairingWindowLocked();
            return null;
        }
        return new PairingWindow(pairingGate.activePin(), activeQrUri, pairingExpiresAtMs);
    }

    void observe(Runnable observer) {
        if (observer != null) {
            observers.add(observer);
        }
    }

    void removeObserver(Runnable observer) {
        if (observer != null) {
            observers.remove(observer);
        }
    }

    String logsText() {
        synchronized (logLock) {
            if (logLines.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (String line : logLines) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
            }
            return sb.toString();
        }
    }

    synchronized void startServiceEngine() {
        if (destroyed || isRunning()) {
            return;
        }
        if (PairingService.isActiveService() || PairingService.isTransferInProgress()) {
            lastStartError = AppLocale.tr(
                    "官方 App 配对正在使用，请先切换到 Mirage 互传",
                    "Official app pairing is active; switch to Mirage Peer Sync first");
            notifyObservers();
            return;
        }
        lastStartError = "";
        stopping = false;
        try {
            SyncHandshake.LocalIdentity local = identityStore.localIdentity();
            cachedLocalIdentity = local;

            acquireMulticastLock();

            SyncServer server = new SyncServer(
                    local,
                    identityStore,
                    pairingGate,
                    stagingRoot(),
                    createReceiveDelegate(local),
                    new SyncServer.Listener() {
                        @Override
                        public void onPeerConnected(SyncProtocol.PeerInfo peer, String safetyCode) {
                            appendLog(AppLocale.trf(
                                    "已连接：%s（安全码 %s）",
                                    "Connected: %s (safety code %s)",
                                    peer.deviceName(), safetyCode));
                            probeSavedPeerIfNeeded(peer.deviceId());
                            notifyObservers();
                        }

                        @Override
                        public void onPeerDisconnected(SyncHandshake.SyncSession session) {
                            cleanupAbortedIncoming(session);
                            notifyObservers();
                        }

                        @Override
                        public void onTransferProgress(
                                String transferId, long receivedBytes, long totalBytes, String currentPath) {
                            updateIncomingProgress(transferId, receivedBytes, totalBytes, currentPath);
                        }

                        @Override
                        public void onEvent(String message) {
                            appendLog(message);
                        }
                    });

            try {
                server.start(SyncProtocol.DEFAULT_PORT, false);
            } catch (Exception portBusy) {
                server.start(0, false);
            }

            syncServer = server;
            started = true;
            sActiveInstance = this;
            lastObservedIps = localIpv4Addresses();
            int boundPort = server.port();
            nsdDiscovery.start(local, boundPort);

            ioExecutor.execute(() -> WallpaperIngestor.cleanupAbandonedStages(
                    stagingRoot(), System.currentTimeMillis()));

            appendLog(AppLocale.trf(
                    "Mirage 互传服务已启动（端口 %d）",
                    "Mirage Peer Sync listening on port %d",
                    boundPort));
            scheduleSavedPeerReachabilityProbe(INITIAL_PROBE_DELAY_MS, true);
            refreshNotification(true);
            notifyObservers();
        } catch (Exception error) {
            String msg = reason(error);
            lastStartError = msg;
            appendLog(AppLocale.tr("互传服务启动失败：", "Failed to start Peer Sync: ") + msg);
            stopServiceEngine();
            notifyObservers();
        }
    }

    synchronized void stopServiceEngine() {
        started = false;
        sActiveInstance = null;
        cancelTransferBarAutoDismiss();
        cancelPendingProbeTask();
        List<Socket> probeSocketsToClose;
        synchronized (probeLock) {
            probeEpoch++;
            probeInFlight = false;
            verifiedOnlinePeers.clear();
            probingDeviceIds.clear();
            lastInboundProbeMs.clear();
            probeSocketsToClose = drainProbeSocketsLocked();
        }
        closeSocketsQuietly(probeSocketsToClose);
        closePairingWindowLocked();
        cancelAllTransfers();
        if (nsdDiscovery != null) {
            try {
                nsdDiscovery.close();
            } catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        discoveredPeers = List.of();
        if (syncServer != null) {
            try {
                syncServer.close();
            } catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
            syncServer = null;
        }
        mainHandler.removeCallbacks(networkRefreshTask);
        releaseTransferLocks();
        releaseMulticastLock();
        refreshNotification(true);
        notifyObservers();
    }

    void onAppForegrounded() {
        if (destroyed || !isRunning()) {
            return;
        }
        try {
            ioExecutor.execute(() -> {
                if (destroyed || !isRunning()) {
                    return;
                }
                List<String> currentIps = localIpv4Addresses();
                boolean ipChanged;
                synchronized (this) {
                    ipChanged = !currentIps.equals(lastObservedIps);
                }
                if (ipChanged) {
                    scheduleNetworkChangeCheck();
                    return;
                }
                if (isTransferInProgress()) {
                    return;
                }
                synchronized (this) {
                    if (isRunning() && nsdDiscovery != null && !nsdDiscovery.isDiscoveryHealthy()) {
                        try {
                            SyncHandshake.LocalIdentity local = cachedLocalIdentity != null
                                    ? cachedLocalIdentity : identityStore.localIdentity();
                            cachedLocalIdentity = local;
                            nsdDiscovery.start(local, syncServer.port());
                        } catch (Exception ignored) {
                            // Best-effort mDNS restart; saved-peer probe still runs below.
                        }
                    }
                }
                refreshSavedPeerReachability(false);
            });
        } catch (RuntimeException ignored) {
            // Executor already shut down during service teardown.
        }
    }

    void refreshNetwork() {
        boolean running;
        synchronized (this) {
            if (!isRunning()) {
                startServiceEngine();
                return;
            }
            try {
                SyncHandshake.LocalIdentity local = identityStore.localIdentity();
                cachedLocalIdentity = local;
                nsdDiscovery.start(local, syncServer.port());
                appendLog(AppLocale.tr("已刷新局域网广播与发现", "Refreshed mDNS announcement and discovery"));
            } catch (Exception error) {
                appendLog(AppLocale.tr("刷新网络失败：", "Network refresh failed: ") + reason(error));
            }
            running = isRunning();
        }
        if (running) {
            refreshSavedPeerReachability(true);
        }
        notifyObservers();
    }

    synchronized PairingWindow openPairingWindow() {
        if (!isRunning()) {
            if (!ensureForeground()) {
                return null;
            }
            startServiceEngine();
        }
        if (!isRunning()) {
            return null;
        }
        try {
            SyncHandshake.LocalIdentity local = cachedLocalIdentity != null
                    ? cachedLocalIdentity : identityStore.localIdentity();
            String pin = pairingGate.openPinWindow(PAIRING_WINDOW_MS);
            String token = pairingGate.openQrWindow(PAIRING_WINDOW_MS);
            String host = primaryIpv4Host();
            int port = syncServer.port();
            String uri = host.isEmpty() ? "" : new SyncProtocol.QrPairingPayload(
                    SyncProtocol.VERSION,
                    host,
                    port,
                    local.fingerprintHex(),
                    token,
                    "",
                    "").toUri();
            activeQrToken = token;
            activeQrUri = uri;
            pairingExpiresAtMs = System.currentTimeMillis() + PAIRING_WINDOW_MS;
            if (pairingExpiryRunnable != null) {
                mainHandler.removeCallbacks(pairingExpiryRunnable);
            }
            pairingExpiryRunnable = () -> {
                synchronized (PeerSyncService.this) {
                    if (!pairingGate.isPinOpen() && !pairingGate.isQrOpen()) {
                        activeQrToken = "";
                        activeQrUri = "";
                        pairingExpiresAtMs = 0L;
                    }
                }
                notifyObservers();
            };
            mainHandler.postDelayed(pairingExpiryRunnable, PAIRING_WINDOW_MS + 500L);
            appendLog(AppLocale.trf("已开启 3 分钟配对窗口（配对码 %s）", "Opened 3-minute pairing window (PIN %s)", pin));
            notifyObservers();
            return new PairingWindow(pin, uri, pairingExpiresAtMs);
        } catch (Exception error) {
            appendLog(AppLocale.tr("开启配对窗口失败：", "Failed to open pairing window: ") + reason(error));
            return null;
        }
    }

    synchronized void closePairingWindow() {
        closePairingWindowLocked();
        notifyObservers();
    }

    void pairWithPin(String host, int port, String pin, Consumer<String> onResult) {
        pairWithPinDetailed(host, port, pin, outcome -> {
            if (onResult != null) {
                onResult.accept(outcome.error());
            }
        });
    }

    void pairWithPinDetailed(String host, int port, String pin, Consumer<PairOutcome> onResult) {
        if (!submitIo(() -> {
            String trimmedHost = host == null ? "" : host.trim();
            String trimmedPin = pin == null ? "" : pin.trim();
            if (trimmedHost.isEmpty() || port < 1 || port > 65535 || trimmedPin.isEmpty()) {
                postOutcome(onResult, new PairOutcome(
                        null,
                        AppLocale.tr("请输入有效的主机地址、端口和配对码", "Enter a valid host, port, and PIN"),
                        trimmedHost.isEmpty() || port < 1 || port > 65535));
                return;
            }
            try {
                SyncHandshake.LocalIdentity local = identityStore.localIdentity();
                SyncProtocol.PeerInfo remotePeer;
                try (SyncHandshake.SyncSession session = SyncClient.connect(
                        trimmedHost, port, local, SyncHandshake.ClientAuthConfig.pin(trimmedPin), identityStore)) {
                    remotePeer = session.remotePeer();
                    markVerifiedOnlineIfSavedEndpoint(remotePeer, trimmedHost, port);
                    appendLog(AppLocale.trf(
                            "PIN 配对成功：%s（安全码 %s）",
                            "Paired via PIN with %s (safety code %s)",
                            remotePeer.deviceName(),
                            session.safetyCode()));
                }
                notifyObservers();
                postOutcome(onResult, new PairOutcome(remotePeer, null, false));
            } catch (Exception error) {
                String msg = reason(error);
                appendLog(AppLocale.tr("PIN 配对失败：", "PIN pairing failed: ") + msg);
                postOutcome(onResult, new PairOutcome(null, msg, isHostConnectionError(error)));
            }
        })) {
            postOutcome(onResult, new PairOutcome(
                    null,
                    AppLocale.tr("互传服务正在停止，请重试", "Peer sync service is stopping; please retry"),
                    false));
        }
    }

    void pairWithQrUri(String rawUri, Consumer<String> onResult) {
        pairWithQrUriDetailed(rawUri, (peer, err) -> {
            if (onResult != null) {
                onResult.accept(err);
            }
        });
    }

    void pairWithQrUriDetailed(String rawUri, BiConsumer<SyncProtocol.PeerInfo, String> onResult) {
        if (!submitIo(() -> {
            try {
                SyncProtocol.QrPairingPayload payload = SyncProtocol.QrPairingPayload.parseUri(rawUri);
                SyncHandshake.LocalIdentity local = identityStore.localIdentity();
                SyncHandshake.ClientAuthConfig auth = SyncHandshake.ClientAuthConfig.qr(
                        payload.token(), payload.fingerprintHex());
                SyncProtocol.PeerInfo remotePeer;
                try (SyncHandshake.SyncSession session = SyncClient.connect(
                        payload.host(), payload.port(), local, auth, identityStore)) {
                    remotePeer = session.remotePeer();
                    markVerifiedOnlineIfSavedEndpoint(remotePeer, payload.host(), payload.port());
                    appendLog(AppLocale.trf(
                            "扫码配对成功：%s（安全码 %s）",
                            "Paired via QR with %s (safety code %s)",
                            remotePeer.deviceName(),
                            session.safetyCode()));
                }
                notifyObservers();
                postPeerResult(onResult, remotePeer, null);
            } catch (Exception error) {
                String msg = reason(error);
                appendLog(AppLocale.tr("二维码 URI 配对失败：", "QR URI pairing failed: ") + msg);
                postPeerResult(onResult, null, msg);
            }
        })) {
            postPeerResult(onResult, null,
                    AppLocale.tr("互传服务正在停止，请重试", "Peer sync service is stopping; please retry"));
        }
    }

    void sendWallpaper(
            String wallpaperId,
            SyncNsdDiscovery.DiscoveredPeer peer,
            String pinIfUntrusted,
            Consumer<String> onResult) {
        enqueueWallpaper(wallpaperId, peer, pinIfUntrusted, null, onResult);
    }

    void enqueueWallpaper(
            String wallpaperId,
            SyncNsdDiscovery.DiscoveredPeer peer,
            String pinIfUntrusted,
            Consumer<EnqueueFeedback> onEnqueued,
            Consumer<String> onResult) {
        if (peer == null) {
            String err = AppLocale.tr("未选择目标设备", "No target device selected");
            postEnqueueFeedback(onEnqueued, new EnqueueFeedback(null, -1, err));
            postResult(onResult, err);
            return;
        }
        sendToEndpointInternal(
                wallpaperId,
                peer.host(),
                peer.port(),
                peer.deviceId(),
                peer.name(),
                peer.capabilities(),
                pinIfUntrusted,
                onEnqueued,
                onResult);
    }

    void sendToEndpoint(
            String wallpaperId,
            String host,
            int port,
            String expectedDeviceId,
            String peerLabel,
            List<String> targetCapabilities,
            String pinIfUntrusted,
            Consumer<String> onResult) {
        sendToEndpointInternal(
                wallpaperId,
                host,
                port,
                expectedDeviceId,
                peerLabel,
                targetCapabilities,
                pinIfUntrusted,
                null,
                onResult);
    }

    private void sendToEndpointInternal(
            String wallpaperId,
            String host,
            int port,
            String expectedDeviceId,
            String peerLabel,
            List<String> targetCapabilities,
            String pinIfUntrusted,
            Consumer<EnqueueFeedback> onEnqueued,
            Consumer<String> onResult) {
        if (!submitIo(() -> {
            if (wallpaperId == null || wallpaperId.isEmpty()) {
                String err = AppLocale.tr("缺少壁纸标识", "Missing wallpaper ID");
                postEnqueueFeedback(onEnqueued, new EnqueueFeedback(null, -1, err));
                postResult(onResult, err);
                return;
            }
            WorkshopTasks.Downloaded item = WorkshopTasks.find(this, wallpaperId);
            if (item == null || item.directory == null || !item.directory.isDirectory()) {
                String err = AppLocale.tr("找不到壁纸原文件目录", "Original wallpaper directory not found");
                postEnqueueFeedback(onEnqueued, new EnqueueFeedback(null, -1, err));
                postResult(onResult, err);
                return;
            }
            String type = item.type == null ? "" : item.type.trim().toLowerCase(Locale.ROOT);
            if (!SyncProtocol.isSupportedWallpaperType(type)) {
                String err = AppLocale.tr("暂不支持发送此类型壁纸", "Unsupported wallpaper type");
                postEnqueueFeedback(onEnqueued, new EnqueueFeedback(null, -1, err));
                postResult(onResult, err);
                return;
            }
            if (targetCapabilities != null && !targetCapabilities.isEmpty()
                    && !supportsType(targetCapabilities, type)) {
                String err = AppLocale.tr(
                        "目标设备不支持直接运行此类型的原版壁纸",
                        "Target device does not support this original wallpaper type");
                postEnqueueFeedback(onEnqueued, new EnqueueFeedback(null, -1, err));
                postResult(onResult, err);
                return;
            }

            String transferId = UUID.randomUUID().toString();
            String displayPeer = peerLabel == null || peerLabel.isEmpty() ? host : peerLabel;
            PeerTransferQueue.OutboundRequest request = new PeerTransferQueue.OutboundRequest(
                    transferId,
                    item.id,
                    nonNull(item.title, item.id),
                    Math.max(1L, item.size),
                    host,
                    port,
                    expectedDeviceId,
                    displayPeer,
                    targetCapabilities,
                    pinIfUntrusted,
                    onResult);

            final PeerTransferQueue.EnqueueOutcome outcome;
            final AtomicBoolean cancelFlag;
            synchronized (transferLock) {
                if (destroyed || stopping || !isRunning()) {
                    String err = AppLocale.tr("Mirage 互传服务未运行", "Mirage Peer Sync is not running");
                    postEnqueueFeedback(onEnqueued, new EnqueueFeedback(null, -1, err));
                    postResult(onResult, err);
                    return;
                }
                outcome = transferQueue.enqueue(request, transferBusy);
                if (outcome.status() == PeerTransferQueue.EnqueueStatus.STARTED) {
                    cancelFlag = beginOutboundLocked(request);
                } else {
                    cancelFlag = null;
                }
            }

            if (outcome.status() == PeerTransferQueue.EnqueueStatus.DUPLICATE) {
                String err = AppLocale.tr("该壁纸已在传输队列中", "This wallpaper is already in the transfer queue");
                postEnqueueFeedback(
                        onEnqueued,
                        new EnqueueFeedback(PeerTransferQueue.EnqueueStatus.DUPLICATE, -1, err));
                postResult(onResult, err);
                return;
            }
            if (outcome.status() == PeerTransferQueue.EnqueueStatus.QUEUED) {
                appendLog(AppLocale.trf(
                        "已加入传输队列：《%s》 -> %s（排在第 %d 位）",
                        "Queued \"%s\" -> %s (#%d)",
                        request.title(),
                        request.peerName(),
                        outcome.queuePosition()));
                postEnqueueFeedback(
                        onEnqueued,
                        new EnqueueFeedback(PeerTransferQueue.EnqueueStatus.QUEUED, outcome.queuePosition(), null));
                notifyObservers();
                refreshNotification(true);
                return;
            }
            postEnqueueFeedback(onEnqueued, new EnqueueFeedback(PeerTransferQueue.EnqueueStatus.STARTED, 0, null));
            runOutboundTransfer(request, cancelFlag);
        })) {
            String err = AppLocale.tr("互传服务正在停止，请重试", "Peer sync service is stopping; please retry");
            postEnqueueFeedback(onEnqueued, new EnqueueFeedback(null, -1, err));
            postResult(onResult, err);
        }
    }

    private AtomicBoolean beginOutboundLocked(PeerTransferQueue.OutboundRequest request) {
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        transferBusy = true;
        activeIncomingPeerId = "";
        activeOutboundPeerId = request.targetDeviceId();
        activeCancelFlag = cancelFlag;
        resetSpeedTrackerLocked();
        cancelTransferBarAutoDismissLocked();
        transferSnapshot = new TransferSnapshot(
                true, false, true, request.transferId(),
                request.title(), request.peerName(),
                0L, Math.max(1L, request.sizeBytes()),
                AppLocale.tr("正在校验文件…", "Hashing files…"),
                false, "", "");
        return cancelFlag;
    }

    private record PromotedOutbound(PeerTransferQueue.OutboundRequest request, AtomicBoolean cancelFlag) {}

    private PromotedOutbound promoteNextOutboundLocked() {
        if (destroyed || stopping || !isRunning() || transferBusy) {
            return null;
        }
        PeerTransferQueue.OutboundRequest next = transferQueue.pollNext();
        if (next == null) {
            return null;
        }
        AtomicBoolean flag = beginOutboundLocked(next);
        return new PromotedOutbound(next, flag);
    }

    private void launchPromotedOutbound(PromotedOutbound promoted) {
        if (promoted == null) {
            return;
        }
        try {
            ioExecutor.execute(() -> runOutboundTransfer(promoted.request(), promoted.cancelFlag()));
        } catch (RuntimeException rejected) {
            String err = AppLocale.tr("互传服务已停止", "Peer Sync stopped");
            synchronized (transferLock) {
                transferQueue.finishActive(promoted.request().transferId(), false, true, err);
                transferBusy = false;
                activeOutboundPeerId = "";
                resetSpeedTrackerLocked();
            }
            releaseTransferLocks();
            postResult(promoted.request().onResult(), err);
            notifyObservers();
        }
    }

    private void runOutboundTransfer(PeerTransferQueue.OutboundRequest req, AtomicBoolean cancelFlag) {
        acquireTransferLocks();
        notifyObservers();
        refreshNotification(true);

        String transferId = req.transferId();
        String expectedDeviceId = req.targetDeviceId();
        String host = req.host();
        int port = req.port();
        String displayPeer = req.peerName();

        if (!expectedDeviceId.isEmpty()) {
            for (SyncNsdDiscovery.DiscoveredPeer online : onlineTrustedPeers()) {
                if (expectedDeviceId.equals(online.deviceId())
                        && !online.host().isEmpty() && online.port() > 0) {
                    host = online.host();
                    port = online.port();
                    if (!online.name().isEmpty()) {
                        displayPeer = online.name();
                    }
                    break;
                }
            }
        }
        final String resolvedHost = host;
        final int resolvedPort = port;
        final String resolvedPeer = displayPeer;

        boolean reserved = false;
        boolean didStartConnect = false;
        boolean connectedToPeer = false;
        boolean succeeded = false;
        boolean wasCancelled = false;
        String failureMessage = "";
        WorkshopTasks.Downloaded item = null;
        try {
            item = WorkshopTasks.find(this, req.wallpaperId());
            if (item == null || item.directory == null || !item.directory.isDirectory()) {
                throw new IllegalStateException(
                        AppLocale.tr("找不到壁纸原文件目录", "Original wallpaper directory not found"));
            }
            String type = item.type == null ? "" : item.type.trim().toLowerCase(Locale.ROOT);
            if (!SyncProtocol.isSupportedWallpaperType(type)) {
                throw new IllegalStateException(AppLocale.tr("暂不支持发送此类型壁纸", "Unsupported wallpaper type"));
            }

            WorkshopTasks.reserveShared(item.id, cancelFlag::get);
            reserved = true;

            String sourceKind = (!item.local() && item.id != null && item.id.matches("[0-9]+"))
                    ? SyncProtocol.SOURCE_WORKSHOP
                    : SyncProtocol.SOURCE_LOCAL;
            SyncManifestBuilder.Metadata metadata = new SyncManifestBuilder.Metadata(
                    transferId,
                    SyncProtocol.SOURCE_WORKSHOP.equals(sourceKind) ? item.id : "",
                    sourceKind,
                    nonNull(item.rating, "Unknown"),
                    nonNull(item.description, ""),
                    item.baked,
                    "",
                    item.title,
                    null);

            SyncProtocol.TransferOffer offer = SyncManifestBuilder.build(
                    item.directory,
                    metadata,
                    cancelFlag::get,
                    (hashed, total, path) -> updateTransferProgress(
                            transferId, 0L, total,
                            AppLocale.tr("正在校验文件…", "Hashing files…"),
                            true, null, null, false));

            SyncHandshake.LocalIdentity local = identityStore.localIdentity();
            SyncHandshake.ClientAuthConfig auth = buildClientAuth(expectedDeviceId, req.pinIfUntrusted());
            if (cancelFlag.get()) {
                throw new SyncTransferEngine.SyncTransferException(
                        SyncProtocol.ERR_CANCELLED, "Transfer cancelled");
            }
            updateTransferProgress(
                    transferId, 0L, offer.totalBytes(),
                    AppLocale.tr("正在连接设备…", "Connecting to device…"),
                    true, offer.title(), resolvedPeer, true);
            didStartConnect = true;
            try (SyncHandshake.SyncSession session = SyncClient.connect(
                    resolvedHost,
                    resolvedPort,
                    local,
                    auth,
                    identityStore,
                    SyncClient.DEFAULT_CONNECT_TIMEOUT_MS,
                    SyncClient.DEFAULT_HANDSHAKE_TIMEOUT_MS,
                    cancelFlag::get,
                    sock -> {
                        boolean closeNow;
                        synchronized (transferLock) {
                            closeNow = cancelFlag.get();
                            if (!closeNow) {
                                activeOutboundSocket = sock;
                            }
                        }
                        if (closeNow) {
                            closeSocketQuietly(sock);
                        }
                    })) {
                connectedToPeer = true;
                synchronized (transferLock) {
                    activeOutboundSocket = null;
                    if (cancelFlag.get()) {
                        throw new SyncTransferEngine.SyncTransferException(
                                SyncProtocol.ERR_CANCELLED, "Transfer cancelled");
                    }
                    activeOutboundSession = session;
                }
                if (!identityStore.isTrusted(
                        session.remotePeer().deviceId(),
                        session.remotePeer().fingerprintHex(),
                        session.trustGeneration())) {
                    throw new SyncHandshake.AuthException(
                            SyncProtocol.AUTH_STATUS_FAILED,
                            AppLocale.tr("该设备已被忘记，请重新配对", "Device has been forgotten; pair again"));
                }
                String remoteName = session.remotePeer().deviceName();
                appendLog(AppLocale.trf(
                        "开始发送《%s》到 %s",
                        "Sending \"%s\" to %s",
                        offer.title(), remoteName));
                updateTransferProgress(
                        transferId, 0L, offer.totalBytes(), "",
                        false, offer.title(), remoteName, true);

                SyncProtocol.TransferResult result = SyncTransferEngine.sendDirectory(
                        session,
                        item.directory,
                        offer,
                        () -> cancelFlag.get() || !identityStore.isTrusted(
                                session.remotePeer().deviceId(),
                                session.remotePeer().fingerprintHex(),
                                session.trustGeneration()),
                        (sent, total, path) -> updateTransferProgress(
                                transferId, sent, total, path,
                                false, null, null, sent >= total));

                if (!result.ok()) {
                    throw new SyncTransferEngine.SyncTransferException(
                            result.errorCode(),
                            result.message().isEmpty() ? result.errorCode() : result.message());
                }

                markVerifiedOnlineIfSavedEndpoint(session.remotePeer(), resolvedHost, resolvedPort);
                succeeded = true;
                synchronized (transferLock) {
                    transferSnapshot = new TransferSnapshot(
                            false, false, transferId,
                            offer.title(), remoteName,
                            offer.totalBytes(), offer.totalBytes(), "",
                            true, result.savedId(), "");
                }
                appendLog(AppLocale.trf(
                        "发送完成：%s -> %s",
                        "Sent \"%s\" -> %s",
                        offer.title(), remoteName));
                postResult(req.onResult(), null);
            }
        } catch (Exception error) {
            Exception effectiveError = error;
            if (!(error instanceof SyncTransferEngine.SyncTransferException)
                    && !(error instanceof SyncHandshake.AuthException)) {
                boolean revoked = !expectedDeviceId.isEmpty()
                        && identityStore != null
                        && identityStore.find(expectedDeviceId) == null;
                if (revoked) {
                    effectiveError = new SyncTransferEngine.SyncTransferException(
                            SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked", error);
                } else if (cancelFlag.get()) {
                    effectiveError = new SyncTransferEngine.SyncTransferException(
                            SyncProtocol.ERR_CANCELLED, "Transfer cancelled", error);
                }
            }
            wasCancelled = effectiveError instanceof SyncTransferEngine.SyncTransferException ste
                    && SyncProtocol.ERR_CANCELLED.equals(ste.errorCode());
            if (!expectedDeviceId.isEmpty()) {
                if (SyncClient.shouldEvictVerifiedPeer(effectiveError, didStartConnect, connectedToPeer)) {
                    evictVerifiedOnlinePeerIfMatching(
                            expectedDeviceId,
                            resolvedHost == null ? "" : resolvedHost.trim(),
                            resolvedPort);
                } else if (connectedToPeer
                        && effectiveError instanceof IOException
                        && !wasCancelled) {
                    probeSavedPeer(expectedDeviceId, true);
                }
            }
            failureMessage = reason(effectiveError);
            synchronized (transferLock) {
                TransferSnapshot prev = transferSnapshot;
                transferSnapshot = new TransferSnapshot(
                        false, false, transferId,
                        prev != null ? prev.title : req.title(),
                        resolvedPeer,
                        prev != null ? prev.transferredBytes : 0L,
                        prev != null ? prev.totalBytes : 0L,
                        "", false, "", failureMessage);
            }
            appendLog(AppLocale.tr("发送失败：", "Send failed: ") + failureMessage);
            postResult(req.onResult(), failureMessage);
        } finally {
            if (reserved && item != null) {
                WorkshopTasks.releaseShared(Set.of(item.id));
            }
            PromotedOutbound next;
            synchronized (transferLock) {
                transferQueue.finishActive(transferId, succeeded, wasCancelled, failureMessage);
                activeOutboundSocket = null;
                activeOutboundSession = null;
                activeOutboundPeerId = "";
                transferBusy = false;
                resetSpeedTrackerLocked();
                next = promoteNextOutboundLocked();
            }
            if (next != null) {
                launchPromotedOutbound(next);
            } else {
                if (succeeded || wasCancelled) {
                    scheduleTransferBarAutoDismiss(transferId);
                }
                releaseTransferLocks();
            }
            refreshNotification(true);
            notifyObservers();
        }
    }

    void cancelTransfer() {
        Socket outboundSocket;
        SyncHandshake.SyncSession outbound;
        SyncHandshake.SyncSession incoming;
        synchronized (transferLock) {
            activeCancelFlag.set(true);
            outboundSocket = activeOutboundSocket;
            outbound = activeOutboundSession;
            incoming = activeIncomingSession;
        }
        closeSocketQuietly(outboundSocket);
        if (outbound != null) {
            outbound.close();
        }
        if (incoming != null) {
            incoming.close();
        }
        notifyObservers();
    }

    void cancelAllTransfers() {
        List<PeerTransferQueue.OutboundRequest> cleared;
        synchronized (transferLock) {
            cleared = transferQueue.clearQueued();
        }
        String cancelledMsg = AppLocale.tr("互传已取消", "Transfer cancelled");
        for (PeerTransferQueue.OutboundRequest req : cleared) {
            postResult(req.onResult(), cancelledMsg);
        }
        cancelTransfer();
        refreshNotification(true);
    }

    void cancelQueuedTransfer(String transferId) {
        PeerTransferQueue.OutboundRequest removed;
        synchronized (transferLock) {
            removed = transferQueue.cancelQueued(transferId);
        }
        if (removed != null) {
            postResult(removed.onResult(), AppLocale.tr("互传已取消", "Transfer cancelled"));
            refreshNotification(true);
            notifyObservers();
        }
    }

    void prioritizeQueuedTransfer(String transferId) {
        boolean moved;
        synchronized (transferLock) {
            moved = transferQueue.prioritizeQueued(transferId);
        }
        if (moved) {
            notifyObservers();
        }
    }

    void reorderQueuedTransfer(String fromTransferId, String toTransferId) {
        boolean moved;
        synchronized (transferLock) {
            moved = transferQueue.moveQueued(fromTransferId, toTransferId);
        }
        if (moved) {
            notifyObservers();
        }
    }

    void clearQueuedTransfers() {
        List<PeerTransferQueue.OutboundRequest> cleared;
        synchronized (transferLock) {
            cleared = transferQueue.clearQueued();
        }
        if (!cleared.isEmpty()) {
            String cancelledMsg = AppLocale.tr("互传已取消", "Transfer cancelled");
            for (PeerTransferQueue.OutboundRequest req : cleared) {
                postResult(req.onResult(), cancelledMsg);
            }
            refreshNotification(true);
            notifyObservers();
        }
    }

    void retryFailedTransfer(String transferId) {
        PeerTransferQueue.OutboundRequest retryReq;
        PromotedOutbound promoted = null;
        synchronized (transferLock) {
            if (destroyed || stopping || !isRunning()) {
                return;
            }
            retryReq = transferQueue.popFailedForRetry(transferId);
            if (retryReq == null) {
                return;
            }
            PeerTransferQueue.EnqueueOutcome outcome = transferQueue.enqueue(retryReq, transferBusy);
            if (outcome.status() == PeerTransferQueue.EnqueueStatus.STARTED) {
                promoted = new PromotedOutbound(retryReq, beginOutboundLocked(retryReq));
            }
        }
        if (promoted != null) {
            launchPromotedOutbound(promoted);
        }
        refreshNotification(true);
        notifyObservers();
    }

    void removeFailedTransfer(String transferId) {
        boolean removed;
        synchronized (transferLock) {
            removed = transferQueue.removeFailed(transferId);
            if (removed && transferSnapshot != null && !transferSnapshot.active
                    && !transferSnapshot.completed && transferId.equals(transferSnapshot.transferId)) {
                transferSnapshot = null;
            }
        }
        if (removed) {
            notifyObservers();
        }
    }

    void clearFailedTransfers() {
        synchronized (transferLock) {
            transferQueue.clearFailed();
            if (transferSnapshot != null && !transferSnapshot.active
                    && !transferSnapshot.completed && !transferSnapshot.errorMessage.isEmpty()) {
                transferSnapshot = null;
            }
        }
        notifyObservers();
    }

    void forgetPeer(String deviceId, Consumer<String> onResult) {
        if (!submitIo(() -> {
            try {
                identityStore.remove(deviceId);
                ProbeInvalidation inv;
                List<Socket> probeSocketsToClose;
                synchronized (probeLock) {
                    boolean wasInFlight = probeInFlight;
                    boolean hadOtherProbing = false;
                    for (String probingId : probingDeviceIds.keySet()) {
                        if (deviceId == null || !deviceId.equals(probingId)) {
                            hadOtherProbing = true;
                            break;
                        }
                    }
                    probeEpoch++;
                    probeInFlight = false;
                    if (deviceId != null && !deviceId.isEmpty()) {
                        verifiedOnlinePeers.remove(deviceId);
                        lastInboundProbeMs.remove(deviceId);
                    }
                    probingDeviceIds.clear();
                    probeSocketsToClose = drainProbeSocketsLocked();
                    inv = new ProbeInvalidation(probeEpoch, wasInFlight, hadOtherProbing);
                }
                closeSocketsQuietly(probeSocketsToClose);
                SyncServer server = syncServer;
                if (server != null) {
                    server.disconnectPeer(deviceId);
                }
                Socket outboundSocketToClose = null;
                SyncHandshake.SyncSession outboundToClose = null;
                SyncHandshake.SyncSession incomingToClose = null;
                List<PeerTransferQueue.OutboundRequest> prunedQueued = List.of();
                synchronized (transferLock) {
                    if (deviceId != null && !deviceId.isEmpty()) {
                        prunedQueued = transferQueue.removeForPeer(deviceId);
                        boolean outboundMatches = deviceId.equals(activeOutboundPeerId)
                                || (activeOutboundSession != null
                                        && deviceId.equals(activeOutboundSession.remotePeer().deviceId()));
                        if (outboundMatches) {
                            activeCancelFlag.set(true);
                            outboundSocketToClose = activeOutboundSocket;
                            if (activeOutboundSession != null
                                    && deviceId.equals(activeOutboundSession.remotePeer().deviceId())) {
                                outboundToClose = activeOutboundSession;
                            }
                        }
                        boolean incomingMatches = deviceId.equals(activeIncomingPeerId)
                                || (activeIncomingSession != null
                                        && deviceId.equals(activeIncomingSession.remotePeer().deviceId()));
                        if (incomingMatches) {
                            activeCancelFlag.set(true);
                            if (activeIncomingSession != null
                                    && deviceId.equals(activeIncomingSession.remotePeer().deviceId())) {
                                incomingToClose = activeIncomingSession;
                            }
                        }
                    }
                }
                String forgottenErr = AppLocale.tr("该设备已被忘记，请重新配对", "Device has been forgotten; pair again");
                for (PeerTransferQueue.OutboundRequest pruned : prunedQueued) {
                    postResult(pruned.onResult(), forgottenErr);
                }
                closeSocketQuietly(outboundSocketToClose);
                if (outboundToClose != null) {
                    outboundToClose.close();
                }
                if (incomingToClose != null) {
                    incomingToClose.close();
                }
                WallpaperIngestor.synchronizeRevocationBoundary();
                if (currentProbeEpoch() == inv.epoch()
                        && (inv.wasInFlight() || inv.hadOtherProbing())
                        && isRunning()) {
                    refreshSavedPeerReachability(false);
                }
                appendLog(AppLocale.tr("已忘记设备：", "Forgot device: ") + deviceId);
                notifyObservers();
                postResult(onResult, null);
            } catch (Exception error) {
                postResult(onResult, reason(error));
            }
        })) {
            postResult(onResult,
                    AppLocale.tr("互传服务正在停止，请重试", "Peer sync service is stopping; please retry"));
        }
    }

    private SyncHandshake.ClientAuthConfig buildClientAuth(
            String expectedDeviceId, String pinIfUntrusted) {
        if (expectedDeviceId != null && !expectedDeviceId.isEmpty()) {
            SyncTrustStore.TrustedPeer trusted = identityStore.find(expectedDeviceId);
            if (trusted != null) {
                return SyncHandshake.ClientAuthConfig.trusted(
                        trusted.deviceId(), trusted.fingerprintHex());
            }
        }
        if (pinIfUntrusted != null && !pinIfUntrusted.trim().isEmpty()) {
            return SyncHandshake.ClientAuthConfig.pin(pinIfUntrusted.trim());
        }
        throw new IllegalStateException(AppLocale.tr(
                "设备尚未配对，请输入对方显示的 6 位配对码",
                "Peer is not trusted yet; enter the 6-digit PIN"));
    }

    private SyncTransferEngine.ReceiveDelegate createReceiveDelegate(SyncHandshake.LocalIdentity local) {
        return new SyncTransferEngine.ReceiveDelegate() {
            @Override
            public SyncProtocol.TransferAccept onOffer(
                    SyncProtocol.PeerInfo sender, SyncProtocol.TransferOffer offer) {
                if (!supportsType(local.capabilities(), offer.type())) {
                    appendLog(AppLocale.trf(
                            "拒绝不支持的壁纸类型（%s）来自 %s",
                            "Rejected unsupported type (%s) from %s",
                            offer.type(), sender.deviceName()));
                    return new SyncProtocol.TransferAccept(
                            offer.transferId(), false, SyncProtocol.ERR_UNSUPPORTED_TYPE,
                            SyncProtocol.POLICY_REPLACE, List.of());
                }

                AtomicBoolean cancelFlag;
                synchronized (transferLock) {
                    if (transferBusy) {
                        return new SyncProtocol.TransferAccept(
                                offer.transferId(), false, SyncProtocol.ERR_BUSY,
                                SyncProtocol.POLICY_REPLACE, List.of());
                    }
                    transferBusy = true;
                    activeIncomingPeerId = sender.deviceId();
                    cancelFlag = new AtomicBoolean(false);
                    activeCancelFlag = cancelFlag;
                    resetSpeedTrackerLocked();
                    cancelTransferBarAutoDismissLocked();
                    transferSnapshot = new TransferSnapshot(
                            true, true, true, offer.transferId(),
                            offer.title(), sender.deviceName(),
                            0L, offer.totalBytes(),
                            AppLocale.tr("正在准备接收…", "Preparing to receive…"),
                            false, "", "");
                }
                boolean rollback = true;
                String rollbackReason = "";
                try {
                    acquireTransferLocks();
                    notifyObservers();
                    refreshNotification(true);

                    File stageDir = SyncTransferEngine.stagingDirectory(stagingRoot(), offer.transferId());
                    File existing = existingDirectory(offer);
                    List<SyncProtocol.ResumePlan> plans = SyncTransferEngine.planResume(
                            offer,
                            stageDir,
                            existing,
                            () -> cancelFlag.get() || identityStore.find(sender.deviceId()) == null);
                    if (identityStore.find(sender.deviceId()) == null) {
                        rollbackReason = AppLocale.tr("该设备已被忘记", "Device has been forgotten");
                        return new SyncProtocol.TransferAccept(
                                offer.transferId(), false, SyncProtocol.ERR_AUTH_FAILED,
                                SyncProtocol.POLICY_REPLACE, List.of());
                    }
                    if (cancelFlag.get()) {
                        rollbackReason = AppLocale.tr("互传已取消", "Transfer cancelled");
                        return new SyncProtocol.TransferAccept(
                                offer.transferId(), false, SyncProtocol.ERR_CANCELLED,
                                SyncProtocol.POLICY_REPLACE, List.of());
                    }
                    String policy = SyncProtocol.SOURCE_WORKSHOP.equals(offer.sourceKind())
                            ? SyncProtocol.POLICY_REPLACE
                            : SyncProtocol.POLICY_KEEP_BOTH;
                    appendLog(AppLocale.trf(
                            "正在接收 %s 的《%s》",
                            "Receiving \"%s\" from %s",
                            offer.title(), sender.deviceName()));
                    SyncProtocol.TransferAccept accept = new SyncProtocol.TransferAccept(
                            offer.transferId(), true, "", policy, plans);
                    rollback = false;
                    return accept;
                } catch (RuntimeException error) {
                    rollbackReason = reason(error);
                    throw error;
                } finally {
                    if (rollback) {
                        String msg = rollbackReason.isEmpty()
                                ? AppLocale.tr("接收初始化失败", "Failed to initialize receive")
                                : rollbackReason;
                        PromotedOutbound next = null;
                        synchronized (transferLock) {
                            if (activeCancelFlag == cancelFlag) {
                                transferBusy = false;
                                activeIncomingPeerId = "";
                                activeIncomingSession = null;
                                resetSpeedTrackerLocked();
                                if (transferSnapshot != null
                                        && transferSnapshot.active
                                        && transferSnapshot.incoming) {
                                    transferSnapshot = new TransferSnapshot(
                                            false, true, transferSnapshot.transferId,
                                            transferSnapshot.title, transferSnapshot.peerName,
                                            transferSnapshot.transferredBytes, transferSnapshot.totalBytes, "",
                                            false, "", msg);
                                }
                                next = promoteNextOutboundLocked();
                            }
                        }
                        if (next != null) {
                            launchPromotedOutbound(next);
                        } else {
                            releaseTransferLocks();
                        }
                        refreshNotification(true);
                        notifyObservers();
                    }
                }
            }

            @Override
            public void onReceiveSession(String transferId, SyncHandshake.SyncSession session) {
                boolean cancelNow = false;
                String canonicalId = SyncProtocol.canonicalTransferId(transferId);
                synchronized (transferLock) {
                    if (transferSnapshot != null
                            && transferSnapshot.active
                            && canonicalId.equals(SyncProtocol.canonicalTransferId(transferSnapshot.transferId))) {
                        activeIncomingSession = session;
                        cancelNow = activeCancelFlag.get();
                    }
                }
                if (cancelNow && session != null) {
                    session.close();
                }
            }

            @Override
            public BooleanSupplier cancelChecker(String transferId) {
                final AtomicBoolean flag;
                synchronized (transferLock) {
                    flag = activeCancelFlag;
                }
                return flag::get;
            }

            @Override
            public void onTransferAborted(String transferId, Exception error) {
                String msg = reason(error);
                boolean matched = false;
                boolean wasCancelled = false;
                String canonicalId = SyncProtocol.canonicalTransferId(transferId);
                PromotedOutbound next = null;
                synchronized (transferLock) {
                    if (transferSnapshot != null
                            && transferSnapshot.active
                            && canonicalId.equals(SyncProtocol.canonicalTransferId(transferSnapshot.transferId))) {
                        matched = true;
                        wasCancelled = activeCancelFlag.get();
                        transferBusy = false;
                        activeIncomingPeerId = "";
                        activeIncomingSession = null;
                        resetSpeedTrackerLocked();
                        transferSnapshot = new TransferSnapshot(
                                false, true, transferSnapshot.transferId,
                                transferSnapshot.title, transferSnapshot.peerName,
                                transferSnapshot.transferredBytes, transferSnapshot.totalBytes, "",
                                false, "", msg);
                        next = promoteNextOutboundLocked();
                    }
                }
                if (matched) {
                    if (next != null) {
                        launchPromotedOutbound(next);
                    } else {
                        if (wasCancelled) {
                            scheduleTransferBarAutoDismiss(transferId);
                        }
                        releaseTransferLocks();
                    }
                    appendLog(AppLocale.tr("接收中断：", "Receive aborted: ") + msg);
                    refreshNotification(true);
                    notifyObservers();
                }
            }

            @Override
            public File existingDirectory(SyncProtocol.TransferOffer offer) {
                if (SyncProtocol.SOURCE_WORKSHOP.equals(offer.sourceKind())
                        && offer.wallpaperId() != null
                        && offer.wallpaperId().matches("[0-9]+")) {
                    try {
                        File existing = WorkshopTasks.content(PeerSyncService.this, offer.wallpaperId());
                        if (existing.isDirectory()) {
                            return existing;
                        }
                    } catch (IllegalArgumentException ignored) {
                        return null;
                    }
                }
                return null;
            }

            @Override
            public String onCommit(
                    SyncProtocol.PeerInfo sender,
                    SyncProtocol.TransferOffer offer,
                    File stagedDir) throws Exception {
                return onCommit(sender, offer, stagedDir, () -> true, () -> false);
            }

            @Override
            public String onCommit(
                    SyncProtocol.PeerInfo sender,
                    SyncProtocol.TransferOffer offer,
                    File stagedDir,
                    BooleanSupplier authorized,
                    BooleanSupplier cancelled) throws Exception {
                final AtomicBoolean cancelFlag;
                synchronized (transferLock) {
                    cancelFlag = activeCancelFlag;
                }
                try {
                    WallpaperIngestor.ConflictPolicy policy =
                            SyncProtocol.SOURCE_WORKSHOP.equals(offer.sourceKind())
                                    ? WallpaperIngestor.ConflictPolicy.REPLACE
                                    : WallpaperIngestor.ConflictPolicy.KEEP_BOTH;
                    WallpaperIngestor.Request request = new WallpaperIngestor.Request(
                            offer.wallpaperId(),
                            offer.sourceKind(),
                            offer.contentRating(),
                            policy);
                    WallpaperIngestor.Result result = WallpaperIngestor.ingestDirectory(
                            PeerSyncService.this,
                            stagedDir,
                            request,
                            authorized,
                            () -> cancelFlag.get() || (cancelled != null && cancelled.getAsBoolean()),
                            committed -> {
                                if (committed.replaced() && !committed.skipped()) {
                                    WebWallpaperTrust.revoke(
                                            PeerSyncService.this, committed.savedId());
                                    if (SceneConfig.TYPE_WEB.equalsIgnoreCase(committed.type())) {
                                        appendLog(AppLocale.trf(
                                                "网页壁纸《%s》已更新，需重新确认信任后生效",
                                                "Web wallpaper \"%s\" replaced; trust reset",
                                                committed.title()));
                                    } else {
                                        VideoWallpaperApplier.refreshIfActiveWallpaper(
                                                PeerSyncService.this, committed.savedId());
                                    }
                                }
                                synchronized (transferLock) {
                                    transferSnapshot = new TransferSnapshot(
                                            false, true, offer.transferId(),
                                            committed.title(), sender.deviceName(),
                                            offer.totalBytes(), offer.totalBytes(), "",
                                            true, committed.savedId(), "");
                                }
                                scheduleTransferBarAutoDismiss(offer.transferId());
                                appendLog(AppLocale.trf(
                                        "接收完成：《%s》（%s）",
                                        "Received \"%s\" (%s)",
                                        committed.title(), committed.savedId()));
                            });
                    return result.savedId();
                } catch (Exception error) {
                    boolean wasCancelled = cancelFlag.get()
                            || (cancelled != null && cancelled.getAsBoolean());
                    synchronized (transferLock) {
                        TransferSnapshot prev = transferSnapshot;
                        transferSnapshot = new TransferSnapshot(
                                false, true, offer.transferId(),
                                prev != null ? prev.title : offer.title(),
                                sender.deviceName(),
                                prev != null ? prev.transferredBytes : 0L,
                                offer.totalBytes(), "",
                                false, "", reason(error));
                    }
                    if (wasCancelled) {
                        scheduleTransferBarAutoDismiss(offer.transferId());
                    }
                    throw error;
                } finally {
                    PromotedOutbound next;
                    synchronized (transferLock) {
                        transferBusy = false;
                        activeIncomingPeerId = "";
                        activeIncomingSession = null;
                        resetSpeedTrackerLocked();
                        next = promoteNextOutboundLocked();
                    }
                    if (next != null) {
                        launchPromotedOutbound(next);
                    } else {
                        releaseTransferLocks();
                    }
                    refreshNotification(true);
                    notifyObservers();
                }
            }
        };
    }

    private void cleanupAbortedIncoming(SyncHandshake.SyncSession session) {
        if (session == null) {
            return;
        }
        boolean cleared = false;
        boolean wasCancelled = false;
        String abortedId = "";
        PromotedOutbound next = null;
        synchronized (transferLock) {
            if (transferBusy && activeIncomingSession == session) {
                cleared = true;
                wasCancelled = activeCancelFlag.get();
                transferBusy = false;
                activeIncomingPeerId = "";
                activeIncomingSession = null;
                resetSpeedTrackerLocked();
                if (transferSnapshot != null && transferSnapshot.active && transferSnapshot.incoming) {
                    abortedId = transferSnapshot.transferId;
                    String msg = wasCancelled
                            ? AppLocale.tr("已取消", "Cancelled")
                            : AppLocale.tr("连接断开，传输未完成", "Connection closed before completion");
                    transferSnapshot = new TransferSnapshot(
                            false, true, transferSnapshot.transferId,
                            transferSnapshot.title, transferSnapshot.peerName,
                            transferSnapshot.transferredBytes, transferSnapshot.totalBytes, "",
                            false, "", msg);
                }
                next = promoteNextOutboundLocked();
            }
        }
        if (cleared) {
            if (next != null) {
                launchPromotedOutbound(next);
            } else {
                if (wasCancelled && !abortedId.isEmpty()) {
                    scheduleTransferBarAutoDismiss(abortedId);
                }
                releaseTransferLocks();
            }
            refreshNotification(true);
            notifyObservers();
        }
    }

    private void updateIncomingProgress(
            String transferId, long receivedBytes, long totalBytes, String currentPath) {
        updateTransferProgress(
                transferId, receivedBytes, totalBytes, currentPath,
                false, null, null, receivedBytes >= totalBytes);
    }

    private void updateTransferProgress(
            String transferId,
            long transferredBytes,
            long totalBytes,
            String currentPath,
            boolean preparing,
            String updatedTitle,
            String updatedPeerName,
            boolean forceNotify) {
        String canonicalId = SyncProtocol.canonicalTransferId(transferId);
        synchronized (transferLock) {
            if (transferSnapshot == null || !transferSnapshot.active
                    || !canonicalId.equals(SyncProtocol.canonicalTransferId(transferSnapshot.transferId))) {
                return;
            }
            if (!preparing) {
                updateSpeedTrackerLocked(transferredBytes);
            } else {
                resetSpeedTrackerLocked();
            }
            String title = updatedTitle != null && !updatedTitle.isEmpty()
                    ? updatedTitle : transferSnapshot.title;
            String peerName = updatedPeerName != null && !updatedPeerName.isEmpty()
                    ? updatedPeerName : transferSnapshot.peerName;
            transferSnapshot = new TransferSnapshot(
                    true, transferSnapshot.incoming, preparing, transferSnapshot.transferId,
                    title, peerName,
                    transferredBytes, totalBytes, currentPath,
                    false, "", "");
        }
        refreshNotification(false);
        notifyProgressObservers(forceNotify);
    }

    private void resetSpeedTrackerLocked() {
        transferSpeedBytesPerSec = 0L;
        speedWindowStartMs = 0L;
        speedWindowStartBytes = 0L;
    }

    private void updateSpeedTrackerLocked(long transferredBytes) {
        long now = SystemClock.uptimeMillis();
        if (speedWindowStartMs <= 0L || transferredBytes < speedWindowStartBytes) {
            speedWindowStartMs = now;
            speedWindowStartBytes = transferredBytes;
            transferSpeedBytesPerSec = 0L;
            return;
        }
        long elapsedMs = now - speedWindowStartMs;
        if (elapsedMs >= 500L) {
            long deltaBytes = Math.max(0L, transferredBytes - speedWindowStartBytes);
            long instant = (deltaBytes * 1000L) / elapsedMs;
            transferSpeedBytesPerSec = transferSpeedBytesPerSec <= 0L
                    ? instant
                    : (transferSpeedBytesPerSec * 3L + instant * 2L) / 5L;
            speedWindowStartMs = now;
            speedWindowStartBytes = transferredBytes;
        }
    }

    private void closePairingWindowLocked() {
        if (pairingExpiryRunnable != null) {
            mainHandler.removeCallbacks(pairingExpiryRunnable);
            pairingExpiryRunnable = null;
        }
        if (pairingGate != null) {
            pairingGate.closePairingWindows();
        }
        activeQrToken = "";
        activeQrUri = "";
        pairingExpiresAtMs = 0L;
    }

    private void scheduleNetworkChangeCheck() {
        if (destroyed) {
            return;
        }
        mainHandler.removeCallbacks(networkRefreshTask);
        mainHandler.postDelayed(networkRefreshTask, NETWORK_CHANGE_DEBOUNCE_MS);
    }

    private void handleNetworkChanged() {
        if (destroyed || !isRunning()) {
            return;
        }
        List<String> currentIps = localIpv4Addresses();
        synchronized (this) {
            if (currentIps.equals(lastObservedIps)) {
                return;
            }
            lastObservedIps = currentIps;
            try {
                SyncHandshake.LocalIdentity local = cachedLocalIdentity != null
                        ? cachedLocalIdentity : identityStore.localIdentity();
                cachedLocalIdentity = local;
                int port = syncServer != null ? syncServer.port() : 0;
                if (port > 0) {
                    nsdDiscovery.start(local, port);
                    if (pairingGate.isQrOpen() && !activeQrToken.isEmpty()) {
                        String host = currentIps.isEmpty() ? "" : currentIps.get(0);
                        activeQrUri = host.isEmpty() ? "" : new SyncProtocol.QrPairingPayload(
                                SyncProtocol.VERSION,
                                host,
                                port,
                                local.fingerprintHex(),
                                activeQrToken,
                                "",
                                "").toUri();
                    }
                }
            } catch (Exception ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
        }
        cancelPendingProbeTask();
        List<Socket> probeSocketsToClose;
        synchronized (probeLock) {
            probeEpoch++;
            probeInFlight = false;
            verifiedOnlinePeers.clear();
            probingDeviceIds.clear();
            lastInboundProbeMs.clear();
            probeSocketsToClose = drainProbeSocketsLocked();
        }
        closeSocketsQuietly(probeSocketsToClose);
        scheduleSavedPeerReachabilityProbe(INITIAL_PROBE_DELAY_MS, true);
        refreshNotification(true);
        notifyObservers();
    }

    void refreshSavedPeerReachability(boolean force) {
        if (destroyed || !isRunning()) {
            return;
        }
        final long myEpoch;
        List<Socket> staleSockets;
        Runnable cancelledPending;
        synchronized (probeLock) {
            if (!force && probeInFlight) {
                return;
            }
            cancelledPending = pendingProbeTask;
            pendingProbeTask = null;
            probeEpoch++;
            myEpoch = probeEpoch;
            probeInFlight = true;
            probingDeviceIds.clear();
            staleSockets = drainProbeSocketsLocked();
        }
        if (cancelledPending != null) {
            mainHandler.removeCallbacks(cancelledPending);
        }
        closeSocketsQuietly(staleSockets);
        notifyObservers();

        try {
            ioExecutor.execute(() -> runSavedPeerReachabilityRefresh(myEpoch));
        } catch (Exception rejected) {
            synchronized (probeLock) {
                if (probeEpoch == myEpoch) {
                    probeInFlight = false;
                }
            }
            notifyObservers();
        }
    }

    private void runSavedPeerReachabilityRefresh(long myEpoch) {
        if (destroyed || !isRunning() || currentProbeEpoch() != myEpoch) {
            finishProbeEpochIfEmpty(myEpoch);
            return;
        }
        List<SyncTrustStore.TrustedPeer> trusted = trustedPeers();
        Set<String> nsdIds = currentNsdDeviceIds();
        pruneVerifiedOnlinePeers(trusted, nsdIds);

        List<SyncTrustStore.TrustedPeer> candidates = new ArrayList<>();
        for (SyncTrustStore.TrustedPeer tp : trusted) {
            if (!tp.deviceId().isEmpty()
                    && !nsdIds.contains(tp.deviceId())
                    && !tp.lastHost().isEmpty()
                    && tp.lastPort() > 0) {
                candidates.add(tp);
            }
        }
        if (candidates.isEmpty()) {
            finishProbeEpochIfEmpty(myEpoch);
            notifyObservers();
            return;
        }

        SyncHandshake.LocalIdentity local = localIdentityForProbe();
        if (local == null) {
            finishProbeEpochIfEmpty(myEpoch);
            notifyObservers();
            return;
        }

        synchronized (probeLock) {
            if (destroyed || !started || probeEpoch != myEpoch) {
                return;
            }
            for (SyncTrustStore.TrustedPeer candidate : candidates) {
                probingDeviceIds.put(candidate.deviceId(), myEpoch);
            }
        }

        AtomicInteger remaining = new AtomicInteger(candidates.size());
        for (SyncTrustStore.TrustedPeer candidate : candidates) {
            try {
                probeExecutor.execute(() -> {
                    Socket[] activeSock = {null};
                    try {
                        if (destroyed || !isRunning() || currentProbeEpoch() != myEpoch) {
                            return;
                        }
                        SyncClient.PeerProbeResult result = SyncClient.probeTrustedPeer(
                                candidate,
                                local,
                                identityStore,
                                SyncClient.DEFAULT_PROBE_CONNECT_TIMEOUT_MS,
                                SyncClient.DEFAULT_PROBE_HANDSHAKE_TIMEOUT_MS,
                                () -> destroyed || !isRunning() || currentProbeEpoch() != myEpoch,
                                sock -> {
                                    activeSock[0] = sock;
                                    registerProbeSocket(myEpoch, sock);
                                });
                        applyProbeResult(myEpoch, result, candidate);
                    } finally {
                        unregisterProbeSocket(activeSock[0]);
                        synchronized (probeLock) {
                            Long active = probingDeviceIds.get(candidate.deviceId());
                            if (active != null && active == myEpoch) {
                                probingDeviceIds.remove(candidate.deviceId());
                            }
                            if (remaining.decrementAndGet() == 0 && probeEpoch == myEpoch) {
                                probeInFlight = false;
                            }
                        }
                        notifyObservers();
                    }
                });
            } catch (Exception rejected) {
                synchronized (probeLock) {
                    Long active = probingDeviceIds.get(candidate.deviceId());
                    if (active != null && active == myEpoch) {
                        probingDeviceIds.remove(candidate.deviceId());
                    }
                    if (remaining.decrementAndGet() == 0 && probeEpoch == myEpoch) {
                        probeInFlight = false;
                    }
                }
            }
        }
    }

    private void finishProbeEpochIfEmpty(long expectedEpoch) {
        synchronized (probeLock) {
            if (probeEpoch == expectedEpoch) {
                probeInFlight = false;
                probingDeviceIds.clear();
            }
        }
    }

    private void scheduleSavedPeerReachabilityProbe(long delayMs, boolean force) {
        if (destroyed) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                synchronized (probeLock) {
                    if (pendingProbeTask == this) {
                        pendingProbeTask = null;
                    }
                }
                refreshSavedPeerReachability(force);
            }
        };
        Runnable previous;
        synchronized (probeLock) {
            previous = pendingProbeTask;
            pendingProbeTask = task;
        }
        if (previous != null) {
            mainHandler.removeCallbacks(previous);
        }
        mainHandler.postDelayed(task, Math.max(0L, delayMs));
    }

    private void cancelPendingProbeTask() {
        Runnable task;
        synchronized (probeLock) {
            task = pendingProbeTask;
            pendingProbeTask = null;
        }
        if (task != null) {
            mainHandler.removeCallbacks(task);
        }
    }

    private long currentProbeEpoch() {
        synchronized (probeLock) {
            return probeEpoch;
        }
    }

    private void registerProbeSocket(long expectedEpoch, Socket socket) {
        if (socket == null) {
            return;
        }
        boolean closeNow;
        synchronized (probeLock) {
            closeNow = destroyed || !started || probeEpoch != expectedEpoch;
            if (!closeNow) {
                activeProbeSockets.add(socket);
            }
        }
        if (closeNow) {
            closeSocketQuietly(socket);
        }
    }

    private void unregisterProbeSocket(Socket socket) {
        if (socket == null) {
            return;
        }
        synchronized (probeLock) {
            activeProbeSockets.remove(socket);
        }
    }

    private List<Socket> drainProbeSocketsLocked() {
        if (activeProbeSockets.isEmpty()) {
            return List.of();
        }
        List<Socket> copy = new ArrayList<>(activeProbeSockets);
        activeProbeSockets.clear();
        return copy;
    }

    private static void closeSocketQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    private static void closeSocketsQuietly(List<Socket> sockets) {
        if (sockets == null || sockets.isEmpty()) {
            return;
        }
        for (Socket socket : sockets) {
            closeSocketQuietly(socket);
        }
    }

    private SyncHandshake.LocalIdentity localIdentityForProbe() {
        SyncHandshake.LocalIdentity local = cachedLocalIdentity;
        if (local != null) {
            return local;
        }
        if (identityStore == null) {
            return null;
        }
        try {
            local = identityStore.localIdentity();
            cachedLocalIdentity = local;
            return local;
        } catch (Exception ignored) {
            return null;
        }
    }

    private Set<String> currentNsdDeviceIds() {
        List<SyncNsdDiscovery.DiscoveredPeer> current = discoveredPeers;
        if (current.isEmpty()) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>(current.size() * 2);
        for (SyncNsdDiscovery.DiscoveredPeer dp : current) {
            if (!dp.deviceId().isEmpty() && !dp.host().isEmpty() && dp.port() > 0) {
                ids.add(dp.deviceId());
            }
        }
        return ids;
    }

    private void probeSavedPeerIfNeeded(String deviceId) {
        probeSavedPeer(deviceId, false);
    }

    private void probeSavedPeer(String deviceId, boolean ignoreCooldown) {
        if (destroyed || deviceId == null || deviceId.isEmpty() || !isRunning()) {
            return;
        }
        if (currentNsdDeviceIds().contains(deviceId)) {
            return;
        }
        SyncTrustStore.TrustedPeer peer = identityStore != null ? identityStore.find(deviceId) : null;
        if (peer == null || peer.lastHost().isEmpty() || peer.lastPort() <= 0) {
            return;
        }
        SyncHandshake.LocalIdentity local = localIdentityForProbe();
        if (local == null) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        final long myEpoch;
        synchronized (probeLock) {
            VerifiedEntry existing = verifiedOnlinePeers.get(deviceId);
            if (!ignoreCooldown
                    && existing != null
                    && existing.peer().host().equals(peer.lastHost())
                    && existing.peer().port() == peer.lastPort()
                    && now - existing.verifiedAtUptimeMs() < VERIFIED_PEER_REVALIDATE_MS) {
                return;
            }
            if (probingDeviceIds.containsKey(deviceId)) {
                return;
            }
            if (!ignoreCooldown) {
                Long lastAttempt = lastInboundProbeMs.get(deviceId);
                if (lastAttempt != null && now - lastAttempt < INBOUND_PROBE_COOLDOWN_MS) {
                    return;
                }
            }
            myEpoch = probeEpoch;
            probingDeviceIds.put(deviceId, myEpoch);
        }
        try {
            probeExecutor.execute(() -> {
                Socket[] activeSock = {null};
                boolean completed = false;
                try {
                    if (destroyed || !isRunning() || currentProbeEpoch() != myEpoch) {
                        return;
                    }
                    SyncClient.PeerProbeResult result = SyncClient.probeTrustedPeer(
                            peer,
                            local,
                            identityStore,
                            SyncClient.DEFAULT_PROBE_CONNECT_TIMEOUT_MS,
                            SyncClient.DEFAULT_PROBE_HANDSHAKE_TIMEOUT_MS,
                            () -> destroyed || !isRunning() || currentProbeEpoch() != myEpoch,
                            sock -> {
                                activeSock[0] = sock;
                                registerProbeSocket(myEpoch, sock);
                            });
                    if (currentProbeEpoch() == myEpoch) {
                        completed = true;
                        applyProbeResult(myEpoch, result, peer);
                    }
                } finally {
                    unregisterProbeSocket(activeSock[0]);
                    synchronized (probeLock) {
                        if (completed && probeEpoch == myEpoch) {
                            lastInboundProbeMs.put(deviceId, SystemClock.uptimeMillis());
                        }
                        Long active = probingDeviceIds.get(deviceId);
                        if (active != null && active == myEpoch) {
                            probingDeviceIds.remove(deviceId);
                        }
                    }
                    notifyObservers();
                }
            });
        } catch (Exception rejected) {
            synchronized (probeLock) {
                Long active = probingDeviceIds.get(deviceId);
                if (active != null && active == myEpoch) {
                    probingDeviceIds.remove(deviceId);
                }
            }
        }
    }

    private void applyProbeResult(
            long expectedEpoch,
            SyncClient.PeerProbeResult result,
            SyncTrustStore.TrustedPeer probedPeer) {
        if (destroyed || probedPeer == null || probedPeer.deviceId().isEmpty() || !isRunning()) {
            return;
        }
        String deviceId = probedPeer.deviceId();
        String probedHost = probedPeer.lastHost();
        int probedPort = probedPeer.lastPort();
        SyncTrustStore.TrustedPeer current = identityStore != null ? identityStore.find(deviceId) : null;
        boolean inNsd = currentNsdDeviceIds().contains(deviceId);
        long nowUptime = SystemClock.uptimeMillis();
        synchronized (probeLock) {
            if (destroyed || !started || probeEpoch != expectedEpoch) {
                return;
            }
            if (current == null || inNsd) {
                verifiedOnlinePeers.remove(deviceId);
                return;
            }
            if (result != null
                    && result.status() == SyncClient.ProbeStatus.REACHABLE
                    && result.peer() != null
                    && current.lastHost().equals(probedHost)
                    && current.lastPort() == probedPort) {
                verifiedOnlinePeers.put(deviceId, new VerifiedEntry(result.peer(), nowUptime));
            } else {
                VerifiedEntry existing = verifiedOnlinePeers.get(deviceId);
                if (existing != null
                        && existing.peer().host().equals(probedHost)
                        && existing.peer().port() == probedPort) {
                    verifiedOnlinePeers.remove(deviceId);
                }
            }
        }
    }

    private void pruneVerifiedOnlinePeers() {
        pruneVerifiedOnlinePeers(trustedPeers(), currentNsdDeviceIds());
    }

    private void pruneVerifiedOnlinePeers(
            List<SyncTrustStore.TrustedPeer> trusted, Set<String> nsdIds) {
        Map<String, SyncTrustStore.TrustedPeer> trustedById = new HashMap<>(trusted.size() * 2);
        for (SyncTrustStore.TrustedPeer tp : trusted) {
            if (!tp.deviceId().isEmpty()) {
                trustedById.put(tp.deviceId(), tp);
            }
        }
        synchronized (probeLock) {
            var it = verifiedOnlinePeers.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, VerifiedEntry> entry = it.next();
                String id = entry.getKey();
                SyncClient.VerifiedPeer vp = entry.getValue().peer();
                SyncTrustStore.TrustedPeer tp = trustedById.get(id);
                if (tp == null
                        || nsdIds.contains(id)
                        || tp.lastHost().isEmpty()
                        || tp.lastPort() <= 0
                        || !vp.host().equals(tp.lastHost())
                        || vp.port() != tp.lastPort()) {
                    it.remove();
                }
            }
        }
    }

    private void reconcileVerifiedPeersWithNsd(
            List<SyncNsdDiscovery.DiscoveredPeer> previous,
            List<SyncNsdDiscovery.DiscoveredPeer> current) {
        Set<String> prevIds = new LinkedHashSet<>();
        if (previous != null) {
            for (SyncNsdDiscovery.DiscoveredPeer dp : previous) {
                if (!dp.deviceId().isEmpty()) {
                    prevIds.add(dp.deviceId());
                }
            }
        }
        Set<String> currIds = new LinkedHashSet<>();
        if (current != null) {
            for (SyncNsdDiscovery.DiscoveredPeer dp : current) {
                if (!dp.deviceId().isEmpty() && !dp.host().isEmpty() && dp.port() > 0) {
                    currIds.add(dp.deviceId());
                }
            }
        }
        synchronized (probeLock) {
            for (String id : currIds) {
                verifiedOnlinePeers.remove(id);
            }
            for (String id : prevIds) {
                if (!currIds.contains(id)) {
                    verifiedOnlinePeers.remove(id);
                }
            }
        }
    }

    private void evictVerifiedOnlinePeerIfMatching(String deviceId, String host, int port) {
        if (deviceId == null || deviceId.isEmpty()) {
            return;
        }
        boolean removed = false;
        synchronized (probeLock) {
            VerifiedEntry existing = verifiedOnlinePeers.get(deviceId);
            if (existing != null
                    && existing.peer().host().equals(host)
                    && existing.peer().port() == port) {
                verifiedOnlinePeers.remove(deviceId);
                removed = true;
            }
        }
        if (removed) {
            notifyObservers();
        }
    }

    private void markVerifiedOnlineIfSavedEndpoint(
            SyncProtocol.PeerInfo remote, String connectedHost, int connectedPort) {
        if (destroyed || remote == null || remote.deviceId().isEmpty() || !isRunning()) {
            return;
        }
        String host = connectedHost == null ? "" : connectedHost.trim();
        if (host.isEmpty() || connectedPort < 1 || connectedPort > 65535) {
            return;
        }
        long epochBefore = currentProbeEpoch();
        if (currentNsdDeviceIds().contains(remote.deviceId())) {
            return;
        }
        SyncTrustStore.TrustedPeer saved = identityStore != null
                ? identityStore.find(remote.deviceId()) : null;
        if (saved == null
                || !saved.lastHost().equals(host)
                || saved.lastPort() != connectedPort) {
            return;
        }
        List<String> caps = remote.capabilities().isEmpty()
                ? saved.capabilities() : remote.capabilities();
        SyncClient.VerifiedPeer verified = new SyncClient.VerifiedPeer(
                "saved-" + saved.deviceId(),
                saved.deviceId(),
                saved.deviceName(),
                saved.platform(),
                caps,
                host,
                connectedPort);
        long nowUptime = SystemClock.uptimeMillis();
        synchronized (probeLock) {
            if (!destroyed
                    && started
                    && probeEpoch == epochBefore
                    && !currentNsdDeviceIds().contains(saved.deviceId())) {
                verifiedOnlinePeers.put(saved.deviceId(), new VerifiedEntry(verified, nowUptime));
            }
        }
    }

    private void acquireTransferLocks() {
        synchronized (transferLock) {
            try {
                if (transferWakeLock == null) {
                    PowerManager pm = getSystemService(PowerManager.class);
                    if (pm != null) {
                        transferWakeLock = pm.newWakeLock(
                                PowerManager.PARTIAL_WAKE_LOCK, "mirage:peer-sync-transfer");
                        transferWakeLock.setReferenceCounted(false);
                    }
                }
                if (transferWakeLock != null && !transferWakeLock.isHeld()) {
                    transferWakeLock.acquire(TRANSFER_LOCK_TIMEOUT_MS);
                }
            } catch (Exception ignored) {
                // Ignored: optional platform or media state transition failed.
            }
            try {
                if (transferWifiLock == null) {
                    WifiManager wm = (WifiManager) getApplicationContext()
                            .getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        transferWifiLock = wm.createWifiLock(
                                WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                                "mirage:peer-sync-wifi");
                        transferWifiLock.setReferenceCounted(false);
                    }
                }
                if (transferWifiLock != null && !transferWifiLock.isHeld()) {
                    transferWifiLock.acquire();
                }
            } catch (Exception ignored) {
                // Ignored: optional platform or media state transition failed.
            }
        }
    }

    private void releaseTransferLocks() {
        synchronized (transferLock) {
            if (transferBusy) {
                return;
            }
            try {
                if (transferWakeLock != null && transferWakeLock.isHeld()) {
                    transferWakeLock.release();
                }
            } catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
            try {
                if (transferWifiLock != null && transferWifiLock.isHeld()) {
                    transferWifiLock.release();
                }
            } catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    private File stagingRoot() {
        return new File(getCacheDir(), STAGING_DIR_NAME);
    }

    private void acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    multicastLock = wm.createMulticastLock("mirage-peer-sync-mdns");
                    multicastLock.setReferenceCounted(false);
                }
            }
            if (multicastLock != null && !multicastLock.isHeld()) {
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
            // Ignored: optional platform or media state transition failed.
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Exception ignored) {
            // Ignored: best-effort cleanup.
        }
    }

    private List<String> localIpv4Addresses() {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        if (wifiDiscovery != null) {
            for (WifiDiscovery.WifiLink link : wifiDiscovery.links()) {
                if (link.properties == null) {
                    continue;
                }
                for (LinkAddress la : link.properties.getLinkAddresses()) {
                    InetAddress addr = la.getAddress();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        found.add(addr.getHostAddress());
                    }
                }
            }
        }
        if (found.isEmpty()) {
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                while (ifaces != null && ifaces.hasMoreElements()) {
                    NetworkInterface nif = ifaces.nextElement();
                    if (!nif.isUp() || nif.isLoopback()) {
                        continue;
                    }
                    Enumeration<InetAddress> addrs = nif.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress addr = addrs.nextElement();
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                            found.add(addr.getHostAddress());
                        }
                    }
                }
            } catch (Exception ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
        }
        return new ArrayList<>(found);
    }

    private String primaryIpv4Host() {
        List<String> ips = localIpv4Addresses();
        return ips.isEmpty() ? "" : ips.get(0);
    }

    private boolean ensureForeground() {
        if (destroyed) {
            return false;
        }
        if (foreground) {
            return true;
        }
        try {
            startForeground(
                    PeerSyncNotifications.NOTIFICATION_ID,
                    PeerSyncNotifications.build(
                            this, transferSnapshot(), queuedTransferCount(), isRunning(), listenPort()),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            foreground = true;
            return true;
        } catch (RuntimeException error) {
            foreground = false;
            lastStartError = AppLocale.tr(
                    "系统限制后台启动互传服务，请回到前台后重试",
                    "Foreground sync service blocked by system; return to the app and retry");
            appendLog(lastStartError);
            return false;
        }
    }

    private void refreshNotification(boolean force) {
        if (!foreground || destroyed) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (!force && now - lastNotificationMs < NOTIFICATION_THROTTLE_MS) {
            if (!notifyQueued) {
                notifyQueued = true;
                mainHandler.postDelayed(() -> {
                    notifyQueued = false;
                    refreshNotification(true);
                }, NOTIFICATION_THROTTLE_MS);
            }
            return;
        }
        lastNotificationMs = now;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(
                    PeerSyncNotifications.NOTIFICATION_ID,
                    PeerSyncNotifications.build(
                            this, transferSnapshot(), queuedTransferCount(), isRunning(), listenPort()));
        }
    }

    private void appendLog(String line) {
        if (line == null || line.trim().isEmpty()) {
            return;
        }
        synchronized (logLock) {
            logLines.addLast(line.trim());
            while (logLines.size() > 80) {
                logLines.removeFirst();
            }
        }
        notifyObservers();
    }

    private void notifyProgressObservers(boolean force) {
        if (destroyed) {
            return;
        }
        if (force) {
            synchronized (progressNotifyLock) {
                progressNotifyDeferred = false;
                lastProgressObserverMs = SystemClock.uptimeMillis();
            }
            mainHandler.removeCallbacks(deferredProgressNotify);
            notifyObservers();
            return;
        }
        long now = SystemClock.uptimeMillis();
        long delayMs = -1L;
        synchronized (progressNotifyLock) {
            long elapsed = now - lastProgressObserverMs;
            if (elapsed >= PROGRESS_OBSERVER_THROTTLE_MS) {
                lastProgressObserverMs = now;
                progressNotifyDeferred = false;
                delayMs = 0L;
            } else if (!progressNotifyDeferred) {
                progressNotifyDeferred = true;
                delayMs = PROGRESS_OBSERVER_THROTTLE_MS - elapsed;
            }
        }
        if (delayMs == 0L) {
            notifyObservers();
        } else if (delayMs > 0L) {
            mainHandler.postDelayed(deferredProgressNotify, delayMs);
        }
    }

    private void notifyObservers() {
        if (!observerNotifyQueued.compareAndSet(false, true)) {
            return;
        }
        mainHandler.post(() -> {
            observerNotifyQueued.set(false);
            if (!destroyed) {
                for (Runnable r : observers) {
                    r.run();
                }
            }
            for (Runnable r : GLOBAL_OBSERVERS) {
                r.run();
            }
        });
    }

    private void notifyGlobalObservers() {
        mainHandler.post(() -> {
            for (Runnable r : GLOBAL_OBSERVERS) {
                r.run();
            }
        });
    }

    private void scheduleTransferBarAutoDismiss(String transferId) {
        if (destroyed || transferId == null || transferId.trim().isEmpty()) {
            return;
        }
        final String canonical = SyncProtocol.canonicalTransferId(transferId);
        Runnable task = () -> {
            boolean shouldDismiss;
            synchronized (transferLock) {
                shouldDismiss = transferSnapshot != null
                        && !transferSnapshot.active
                        && canonical.equals(SyncProtocol.canonicalTransferId(transferSnapshot.transferId));
            }
            if (shouldDismiss) {
                dismissTransferBar(canonical);
            }
        };
        synchronized (transferLock) {
            cancelTransferBarAutoDismissLocked();
            autoDismissTransferBarTask = task;
        }
        mainHandler.postDelayed(task, AUTO_DISMISS_TRANSFER_BAR_MS);
    }

    private void cancelTransferBarAutoDismiss() {
        synchronized (transferLock) {
            cancelTransferBarAutoDismissLocked();
        }
    }

    private void cancelTransferBarAutoDismissLocked() {
        if (autoDismissTransferBarTask != null) {
            mainHandler.removeCallbacks(autoDismissTransferBarTask);
            autoDismissTransferBarTask = null;
        }
    }

    private void postResult(Consumer<String> onResult, String error) {
        if (onResult == null) {
            return;
        }
        mainHandler.post(() -> {
            if (!destroyed) {
                onResult.accept(error);
            }
        });
    }

    private void postEnqueueFeedback(Consumer<EnqueueFeedback> onEnqueued, EnqueueFeedback feedback) {
        if (onEnqueued == null) {
            return;
        }
        mainHandler.post(() -> {
            if (!destroyed) {
                onEnqueued.accept(feedback);
            }
        });
    }

    private void postOutcome(Consumer<PairOutcome> onResult, PairOutcome outcome) {
        if (onResult == null) {
            return;
        }
        mainHandler.post(() -> {
            if (!destroyed) {
                onResult.accept(outcome);
            }
        });
    }

    private void postPeerResult(
            BiConsumer<SyncProtocol.PeerInfo, String> onResult,
            SyncProtocol.PeerInfo peer,
            String error) {
        if (onResult == null) {
            return;
        }
        mainHandler.post(() -> {
            if (!destroyed) {
                onResult.accept(peer, error);
            }
        });
    }

    private void syncDiscoveredTrustedEndpoints(List<SyncNsdDiscovery.DiscoveredPeer> peers) {
        if (identityStore == null || peers == null || peers.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (SyncNsdDiscovery.DiscoveredPeer dp : peers) {
            if (dp.deviceId().isEmpty() || dp.host().isEmpty() || dp.port() <= 0) {
                continue;
            }
            SyncTrustStore.TrustedPeerEntry entry = identityStore.findWithGeneration(dp.deviceId());
            if (entry == null) {
                continue;
            }
            SyncTrustStore.TrustedPeer existing = entry.peer();
            List<String> updatedCaps = dp.capabilities().isEmpty()
                    ? existing.capabilities() : dp.capabilities();
            String updatedPlatform = dp.platform().isEmpty()
                    ? existing.platform() : dp.platform();
            SyncTrustStore.TrustedPeer updated = new SyncTrustStore.TrustedPeer(
                    existing.deviceId(),
                    dp.name().isEmpty() ? existing.deviceName() : dp.name(),
                    updatedPlatform,
                    existing.fingerprintHex(),
                    existing.pairedAtMs(),
                    dp.host(),
                    dp.port(),
                    updatedCaps);
            if (!updated.equals(existing)) {
                try {
                    if (identityStore.updateIfTrusted(
                            updated, existing.fingerprintHex(), entry.generation())) {
                        changed = true;
                    }
                } catch (Exception ignored) {
                    // Ignored: optional read or probe failed; fallback applies.
                }
            }
        }
        if (changed) {
            pruneVerifiedOnlinePeers();
            notifyObservers();
        }
    }

    private static boolean supportsType(List<String> capabilities, String type) {
        if ("video".equals(type)) {
            return capabilities.contains(SyncProtocol.CAP_RAW_VIDEO);
        }
        if ("scene".equals(type)) {
            return capabilities.contains(SyncProtocol.CAP_RAW_SCENE);
        }
        if ("web".equals(type)) {
            return capabilities.contains(SyncProtocol.CAP_RAW_WEB);
        }
        return false;
    }

    private static String nonNull(String value, String fallback) {
        return value != null && !value.trim().isEmpty() ? value : fallback;
    }

    private static boolean isHostConnectionError(Throwable error) {
        return hasCause(error, UnknownHostException.class)
                || hasCause(error, ConnectException.class)
                || hasCause(error, NoRouteToHostException.class)
                || hasCause(error, SocketTimeoutException.class);
    }

    private static String reason(Throwable error) {
        if (error == null) {
            return "";
        }
        if (error instanceof SyncTransferEngine.SyncTransferException ste) {
            if (SyncProtocol.ERR_CANCELLED.equals(ste.errorCode())) {
                return AppLocale.tr("互传已取消", "Transfer cancelled");
            }
            if (SyncProtocol.ERR_BUSY.equals(ste.errorCode())) {
                return AppLocale.tr(
                        "该壁纸传输正在进行中，请稍后重试",
                        "Transfer is already in progress; try again shortly");
            }
            if (SyncProtocol.ERR_AUTH_FAILED.equals(ste.errorCode())) {
                return AppLocale.tr(
                        "该设备已忘记或身份验证失败，请重新配对",
                        "Device was forgotten or authentication failed; pair again");
            }
        }
        if (error instanceof SyncHandshake.AuthException ae) {
            if (SyncProtocol.AUTH_STATUS_VERSION_MISMATCH.equals(ae.status())) {
                return AppLocale.tr(
                        "互传协议版本不兼容，请升级两端客户端",
                        "Sync protocol version mismatch; update both clients");
            }
            if (SyncProtocol.AUTH_STATUS_LOCKED_OUT.equals(ae.status())) {
                return AppLocale.tr(
                        "验证失败次数过多，已暂时锁定连接",
                        "Too many failed attempts; connection temporarily locked");
            }
            if (SyncProtocol.AUTH_STATUS_PIN_REQUIRED.equals(ae.status())) {
                return AppLocale.tr(
                        "对方未开启配对窗口或配对码已过期，请重新生成配对码",
                        "Target pairing window is closed or expired; generate a new PIN");
            }
            String authMsg = ae.getMessage();
            if (authMsg != null && (authMsg.contains("Untrusted peer identity key")
                    || authMsg.contains("Server fingerprint mismatch"))) {
                return AppLocale.tr(
                        "对方设备密钥已变更，请先忘记设备后重新配对",
                        "Peer key changed; forget the device and pair again");
            }
            if (authMsg != null && authMsg.contains("SPAKE2")) {
                return AppLocale.tr(
                        "配对码不正确或已失效，请核对后重试",
                        "Incorrect or expired PIN; check and try again");
            }
            return AppLocale.tr(
                    "配对验证失败，请核对配对码后重试",
                    "Pairing verification failed; check the PIN and try again");
        }
        if (hasCause(error, UnknownHostException.class)) {
            return AppLocale.tr(
                    "无法解析该主机地址，请检查 IP 是否正确",
                    "Unable to resolve host address; check the IP");
        }
        if (hasCause(error, ConnectException.class)) {
            return AppLocale.tr(
                    "无法连接到目标设备，请确认对方已开启 Mirage 互传且在同一 Wi-Fi 下",
                    "Connection refused; check that Mirage Peer Sync is on and on the same Wi-Fi");
        }
        if (hasCause(error, NoRouteToHostException.class)) {
            return AppLocale.tr(
                    "无法访问该局域网地址，请确认两台设备在同一 Wi-Fi 下",
                    "No route to host; make sure both devices are on the same Wi-Fi");
        }
        if (hasCause(error, SocketTimeoutException.class)) {
            return AppLocale.tr(
                    "连接或等待对端响应超时，请确认地址正确且在同一 Wi-Fi 下",
                    "Timed out connecting or waiting for peer response");
        }
        if (hasCause(error, EOFException.class)) {
            return AppLocale.tr(
                    "对方意外断开了连接，请确认配对码或网络后重试",
                    "Peer closed the connection unexpectedly; check the PIN or network and retry");
        }
        String msg = error.getMessage();
        if (msg != null) {
            if (msg.contains("Untrusted peer identity key")
                    || msg.contains("Server fingerprint mismatch")) {
                return AppLocale.tr(
                        "对方设备密钥已变更，请先忘记设备后重新配对",
                        "Peer key changed; forget the device and pair again");
            }
        }
        return msg != null && !msg.trim().isEmpty() ? msg.trim() : error.getClass().getSimpleName();
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> target) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (target.isInstance(cursor)) {
                return true;
            }
            Throwable next = cursor.getCause();
            if (next == cursor) {
                break;
            }
            cursor = next;
        }
        return false;
    }
}
