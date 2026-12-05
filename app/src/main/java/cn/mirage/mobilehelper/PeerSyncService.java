package cn.mirage.mobilehelper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.LinkAddress;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import cn.mirage.mobilehelper.sync.SyncClient;
import cn.mirage.mobilehelper.sync.SyncHandshake;
import cn.mirage.mobilehelper.sync.SyncManifestBuilder;
import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.mobilehelper.sync.SyncServer;
import cn.mirage.mobilehelper.sync.SyncTransferEngine;
import cn.mirage.mobilehelper.sync.SyncTrustStore;

/**
 * Foreground data-sync service hosting {@link SyncServer}, {@link SyncNsdDiscovery}, PIN/QR pairing
 * windows, and bidirectional original wallpaper transfers ({@code video}, {@code scene}, {@code web}).
 */
public final class PeerSyncService extends Service {
    static final String ACTION_START = "cn.mirage.mobilehelper.action.PEER_SYNC_START";
    static final String ACTION_STOP = "cn.mirage.mobilehelper.action.PEER_SYNC_STOP";

    private static final String CHANNEL_ID = "peer_sync";
    private static final int NOTIFICATION_ID = 2;
    private static final long PAIRING_WINDOW_MS = 180_000L;
    private static final long NOTIFICATION_THROTTLE_MS = 900L;
    private static final long TRANSFER_LOCK_TIMEOUT_MS = 30L * 60L * 1000L;
    private static final long NETWORK_CHANGE_DEBOUNCE_MS = 800L;

    static final class TransferSnapshot {
        final boolean active;
        final boolean incoming;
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
            this.active = active;
            this.incoming = incoming;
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

    static PeerSyncService activeInstance() {
        return sActiveInstance;
    }

    static boolean isActiveService() {
        PeerSyncService s = sActiveInstance;
        return s != null && !s.destroyed && s.isRunning();
    }

    static boolean isTransferInProgress() {
        PeerSyncService s = sActiveInstance;
        TransferSnapshot snap = s == null ? null : s.transferSnapshot();
        return snap != null && snap.active;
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
            s.mainHandler.post(s::stopServiceAndSelf);
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArraySet<Runnable> observers = new CopyOnWriteArraySet<>();
    private final Object logLock = new Object();
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private final Object transferLock = new Object();

    private final ExecutorService ioExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "mirage-peer-sync-io");
        t.setDaemon(true);
        return t;
    });

    private SyncIdentityStore identityStore;
    private SyncTrustStore.PairingGate pairingGate;
    private WifiDiscovery wifiDiscovery;
    private SyncNsdDiscovery nsdDiscovery;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock transferWakeLock;
    private WifiManager.WifiLock transferWifiLock;
    private SyncServer syncServer;
    private SyncHandshake.LocalIdentity cachedLocalIdentity;

    private boolean foreground;
    private boolean destroyed;
    private boolean started;
    private long lastNotificationMs;
    private boolean notifyQueued;

    private boolean transferBusy;
    private String activeIncomingPeerId = "";
    private AtomicBoolean activeCancelFlag = new AtomicBoolean(false);
    private SyncHandshake.SyncSession activeOutboundSession;
    private SyncHandshake.SyncSession activeIncomingSession;
    private TransferSnapshot transferSnapshot;

    private String activeQrToken = "";
    private String activeQrUri = "";
    private long pairingExpiresAtMs;
    private Runnable pairingExpiryRunnable;
    private List<String> lastObservedIps = List.of();
    private final Runnable networkRefreshTask = this::handleNetworkChanged;
    private List<SyncNsdDiscovery.DiscoveredPeer> discoveredPeers = List.of();

    @Override
    public void onCreate() {
        super.onCreate();
        identityStore = new SyncIdentityStore(this);
        pairingGate = new SyncTrustStore.PairingGate();
        wifiDiscovery = new WifiDiscovery(this, this::scheduleNetworkChangeCheck);
        nsdDiscovery = new SyncNsdDiscovery(this, new SyncNsdDiscovery.Listener() {
            @Override
            public void onPeersChanged(List<SyncNsdDiscovery.DiscoveredPeer> peers) {
                discoveredPeers = peers;
                ioExecutor.execute(() -> syncDiscoveredTrustedEndpoints(peers));
                notifyObservers();
            }

            @Override
            public void onLog(String message) {
                appendLog(message);
            }
        });
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID,
                    AppLocale.tr("Mirage 设备互传", "Mirage Peer Sync"),
                    NotificationManager.IMPORTANCE_LOW));
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        ensureForeground();
        if (ACTION_STOP.equals(action)) {
            stopServiceAndSelf();
            return START_NOT_STICKY;
        }
        PairingService.stopIfRunning();
        startServiceEngine();
        return START_NOT_STICKY;
    }

    void stopServiceAndSelf() {
        stopServiceEngine();
        if (foreground) {
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
        stopSelf();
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
        }
        ioExecutor.shutdownNow();
        super.onDestroy();
    }

    synchronized boolean isRunning() {
        return started && syncServer != null && syncServer.isRunning();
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

    List<SyncNsdDiscovery.DiscoveredPeer> onlineTrustedPeers() {
        List<SyncTrustStore.TrustedPeer> trusted = trustedPeers();
        if (trusted.isEmpty() || discoveredPeers.isEmpty()) {
            return List.of();
        }
        Set<String> trustedIds = new LinkedHashSet<>(trusted.size());
        for (SyncTrustStore.TrustedPeer tp : trusted) {
            trustedIds.add(tp.deviceId());
        }
        List<SyncNsdDiscovery.DiscoveredPeer> online = new ArrayList<>();
        for (SyncNsdDiscovery.DiscoveredPeer dp : discoveredPeers) {
            if (!dp.deviceId().isEmpty() && trustedIds.contains(dp.deviceId())) {
                online.add(dp);
            }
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
        return AppLocale.tr("Mirage 互传等待设备", "Mirage Sync waiting for peer");
    }

    TransferSnapshot transferSnapshot() {
        synchronized (transferLock) {
            return transferSnapshot;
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
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            return sb.toString();
        }
    }

    synchronized void startServiceEngine() {
        if (destroyed || isRunning()) {
            return;
        }
        PairingService.stopIfRunning();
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
                            notifyObservers();
                        }

                        @Override
                        public void onPeerDisconnected(String deviceId) {
                            cleanupAbortedIncoming(deviceId);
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
                    stagingRoot(), WallpaperIngestor.STALE_STAGE_MAX_AGE_MS));

            appendLog(AppLocale.trf(
                    "Mirage 互传服务已启动（端口 %d）",
                    "Mirage Peer Sync listening on port %d",
                    boundPort));
            refreshNotification(true);
            notifyObservers();
        } catch (Exception error) {
            appendLog(AppLocale.tr("互传服务启动失败：", "Failed to start Peer Sync: ") + reason(error));
            stopServiceEngine();
            notifyObservers();
        }
    }

    synchronized void stopServiceEngine() {
        started = false;
        sActiveInstance = null;
        closePairingWindowLocked();
        cancelTransfer();
        if (nsdDiscovery != null) {
            try {
                nsdDiscovery.close();
            } catch (Exception ignored) {
            }
        }
        discoveredPeers = List.of();
        if (syncServer != null) {
            try {
                syncServer.close();
            } catch (Exception ignored) {
            }
            syncServer = null;
        }
        mainHandler.removeCallbacks(networkRefreshTask);
        releaseTransferLocks();
        releaseMulticastLock();
        refreshNotification(true);
        notifyObservers();
    }

    synchronized void refreshNetwork() {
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
        notifyObservers();
    }

    synchronized PairingWindow openPairingWindow() {
        if (!isRunning()) {
            ensureForeground();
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
        ioExecutor.execute(() -> {
            String trimmedHost = host == null ? "" : host.trim();
            String trimmedPin = pin == null ? "" : pin.trim();
            if (trimmedHost.isEmpty() || port < 1 || port > 65535 || trimmedPin.isEmpty()) {
                postResult(onResult, AppLocale.tr("请输入有效的主机地址、端口和配对码", "Enter a valid host, port, and PIN"));
                return;
            }
            try {
                SyncHandshake.LocalIdentity local = identityStore.localIdentity();
                try (SyncHandshake.SyncSession session = SyncClient.connect(
                        trimmedHost, port, local, SyncHandshake.ClientAuthConfig.pin(trimmedPin), identityStore)) {
                    appendLog(AppLocale.trf(
                            "PIN 配对成功：%s（安全码 %s）",
                            "Paired via PIN with %s (safety code %s)",
                            session.remotePeer().deviceName(),
                            session.safetyCode()));
                }
                notifyObservers();
                postResult(onResult, null);
            } catch (Exception error) {
                String msg = reason(error);
                appendLog(AppLocale.tr("PIN 配对失败：", "PIN pairing failed: ") + msg);
                postResult(onResult, msg);
            }
        });
    }

    void pairWithQrUri(String rawUri, Consumer<String> onResult) {
        ioExecutor.execute(() -> {
            try {
                SyncProtocol.QrPairingPayload payload = SyncProtocol.QrPairingPayload.parseUri(rawUri);
                SyncHandshake.LocalIdentity local = identityStore.localIdentity();
                SyncHandshake.ClientAuthConfig auth = SyncHandshake.ClientAuthConfig.qr(
                        payload.token(), payload.fingerprintHex());
                try (SyncHandshake.SyncSession session = SyncClient.connect(
                        payload.host(), payload.port(), local, auth, identityStore)) {
                    appendLog(AppLocale.trf(
                            "扫码配对成功：%s（安全码 %s）",
                            "Paired via QR with %s (safety code %s)",
                            session.remotePeer().deviceName(),
                            session.safetyCode()));
                }
                notifyObservers();
                postResult(onResult, null);
            } catch (Exception error) {
                String msg = reason(error);
                appendLog(AppLocale.tr("二维码 URI 配对失败：", "QR URI pairing failed: ") + msg);
                postResult(onResult, msg);
            }
        });
    }

    void sendWallpaper(
            String wallpaperId,
            SyncNsdDiscovery.DiscoveredPeer peer,
            String pinIfUntrusted,
            Consumer<String> onResult) {
        if (peer == null) {
            postResult(onResult, AppLocale.tr("未选择目标设备", "No target device selected"));
            return;
        }
        sendToEndpoint(
                wallpaperId,
                peer.host(),
                peer.port(),
                peer.deviceId(),
                peer.name(),
                peer.capabilities(),
                pinIfUntrusted,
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
        ioExecutor.execute(() -> {
            if (wallpaperId == null || wallpaperId.isEmpty()) {
                postResult(onResult, AppLocale.tr("缺少壁纸标识", "Missing wallpaper ID"));
                return;
            }
            WorkshopTasks.Downloaded item = WorkshopTasks.find(this, wallpaperId);
            if (item == null || item.directory == null || !item.directory.isDirectory()) {
                postResult(onResult, AppLocale.tr("找不到壁纸原文件目录", "Original wallpaper directory not found"));
                return;
            }
            String type = item.type == null ? "" : item.type.trim().toLowerCase(Locale.ROOT);
            if (!SyncProtocol.isSupportedWallpaperType(type)) {
                postResult(onResult, AppLocale.tr("暂不支持发送此类型壁纸", "Unsupported wallpaper type"));
                return;
            }
            if (targetCapabilities != null && !targetCapabilities.isEmpty()
                    && !supportsType(targetCapabilities, type)) {
                postResult(onResult, AppLocale.tr(
                        "目标设备不支持直接运行此类型的原版壁纸",
                        "Target device does not support this original wallpaper type"));
                return;
            }

            final AtomicBoolean cancelFlag = new AtomicBoolean(false);
            String transferId = UUID.randomUUID().toString();
            String displayPeer = peerLabel == null || peerLabel.isEmpty() ? host : peerLabel;

            synchronized (transferLock) {
                if (transferBusy) {
                    postResult(onResult, AppLocale.tr("当前已有传输任务正在进行", "Another transfer is already in progress"));
                    return;
                }
                transferBusy = true;
                activeIncomingPeerId = "";
                activeCancelFlag = cancelFlag;
                transferSnapshot = new TransferSnapshot(
                        true, false, transferId,
                        nonNull(item.title, item.id), displayPeer,
                        0L, Math.max(1L, item.size),
                        AppLocale.tr("正在校验并计算 SHA-256…", "Hashing files…"),
                        false, "", "");
            }
            acquireTransferLocks();
            notifyObservers();
            refreshNotification(true);

            boolean reserved = false;
            try {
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
                        (hashed, total, path) -> updateTransferProgress(transferId, 0L, total,
                                AppLocale.tr("校验 ", "Hashing ") + path));

                SyncHandshake.LocalIdentity local = identityStore.localIdentity();
                SyncHandshake.ClientAuthConfig auth = buildClientAuth(expectedDeviceId, pinIfUntrusted);
                try (SyncHandshake.SyncSession session = SyncClient.connect(host, port, local, auth, identityStore)) {
                    synchronized (transferLock) {
                        activeOutboundSession = session;
                    }
                    if (!identityStore.isTrusted(
                            session.remotePeer().deviceId(),
                            session.remotePeer().fingerprintHex(),
                            session.trustGeneration())) {
                        throw new SyncHandshake.AuthException(
                                SyncProtocol.AUTH_STATUS_FAILED,
                                AppLocale.tr("该设备已从信任列表中移除", "Device trust has been revoked"));
                    }
                    String remoteName = session.remotePeer().deviceName();
                    appendLog(AppLocale.trf(
                            "开始发送《%s》到 %s",
                            "Sending \"%s\" to %s",
                            offer.title(), remoteName));
                    updateTransferProgress(transferId, 0L, offer.totalBytes(), "");

                    SyncProtocol.TransferResult result = SyncTransferEngine.sendDirectory(
                            session,
                            item.directory,
                            offer,
                            () -> cancelFlag.get() || !identityStore.isTrusted(
                                    session.remotePeer().deviceId(),
                                    session.remotePeer().fingerprintHex(),
                                    session.trustGeneration()),
                            (sent, total, path) -> updateTransferProgress(transferId, sent, total, path));

                    if (!result.ok()) {
                        throw new SyncTransferEngine.SyncTransferException(
                                result.errorCode(),
                                result.message().isEmpty() ? result.errorCode() : result.message());
                    }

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
                    postResult(onResult, null);
                }
            } catch (Exception error) {
                String msg = reason(error);
                synchronized (transferLock) {
                    TransferSnapshot prev = transferSnapshot;
                    transferSnapshot = new TransferSnapshot(
                            false, false, transferId,
                            prev != null ? prev.title : nonNull(item.title, item.id),
                            displayPeer,
                            prev != null ? prev.transferredBytes : 0L,
                            prev != null ? prev.totalBytes : 0L,
                            "", false, "", msg);
                }
                appendLog(AppLocale.tr("发送失败：", "Send failed: ") + msg);
                postResult(onResult, msg);
            } finally {
                if (reserved) {
                    WorkshopTasks.releaseShared(Set.of(item.id));
                }
                synchronized (transferLock) {
                    activeOutboundSession = null;
                    transferBusy = false;
                }
                releaseTransferLocks();
                refreshNotification(true);
                notifyObservers();
            }
        });
    }

    void cancelTransfer() {
        SyncHandshake.SyncSession outbound;
        SyncHandshake.SyncSession incoming;
        synchronized (transferLock) {
            activeCancelFlag.set(true);
            outbound = activeOutboundSession;
            incoming = activeIncomingSession;
        }
        if (outbound != null) {
            outbound.close();
        }
        if (incoming != null) {
            incoming.close();
        }
        notifyObservers();
    }

    void forgetPeer(String deviceId, Consumer<String> onResult) {
        ioExecutor.execute(() -> {
            try {
                identityStore.remove(deviceId);
                SyncServer server = syncServer;
                if (server != null) {
                    server.disconnectPeer(deviceId);
                }
                SyncHandshake.SyncSession outboundToClose = null;
                SyncHandshake.SyncSession incomingToClose = null;
                synchronized (transferLock) {
                    if (activeOutboundSession != null
                            && deviceId != null
                            && deviceId.equals(activeOutboundSession.remotePeer().deviceId())) {
                        activeCancelFlag.set(true);
                        outboundToClose = activeOutboundSession;
                    }
                    if (activeIncomingSession != null
                            && deviceId != null
                            && deviceId.equals(activeIncomingSession.remotePeer().deviceId())) {
                        activeCancelFlag.set(true);
                        incomingToClose = activeIncomingSession;
                    }
                }
                if (outboundToClose != null) {
                    outboundToClose.close();
                }
                if (incomingToClose != null) {
                    incomingToClose.close();
                }
                appendLog(AppLocale.tr("已移除信任设备：", "Removed trusted device: ") + deviceId);
                notifyObservers();
                postResult(onResult, null);
            } catch (Exception error) {
                postResult(onResult, reason(error));
            }
        });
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
                    transferSnapshot = new TransferSnapshot(
                            true, true, offer.transferId(),
                            offer.title(), sender.deviceName(),
                            0L, offer.totalBytes(), "",
                            false, "", "");
                }
                acquireTransferLocks();
                notifyObservers();
                refreshNotification(true);

                File stageDir = new File(stagingRoot(), offer.transferId());
                File existing = existingDirectory(offer);
                List<SyncProtocol.ResumePlan> plans = SyncTransferEngine.planResume(offer, stageDir, existing);
                String policy = SyncProtocol.SOURCE_WORKSHOP.equals(offer.sourceKind())
                        ? SyncProtocol.POLICY_REPLACE
                        : SyncProtocol.POLICY_KEEP_BOTH;
                appendLog(AppLocale.trf(
                        "正在接收 %s 的《%s》",
                        "Receiving \"%s\" from %s",
                        offer.title(), sender.deviceName()));
                return new SyncProtocol.TransferAccept(offer.transferId(), true, "", policy, plans);
            }

            @Override
            public void onReceiveSession(String transferId, SyncHandshake.SyncSession session) {
                boolean cancelNow = false;
                synchronized (transferLock) {
                    if (transferSnapshot != null
                            && transferSnapshot.active
                            && transferId.equals(transferSnapshot.transferId)) {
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
                synchronized (transferLock) {
                    if (transferSnapshot != null
                            && transferSnapshot.active
                            && transferId.equals(transferSnapshot.transferId)) {
                        matched = true;
                        transferBusy = false;
                        activeIncomingPeerId = "";
                        activeIncomingSession = null;
                        transferSnapshot = new TransferSnapshot(
                                false, true, transferId,
                                transferSnapshot.title, transferSnapshot.peerName,
                                transferSnapshot.transferredBytes, transferSnapshot.totalBytes, "",
                                false, "", msg);
                    }
                }
                if (matched) {
                    releaseTransferLocks();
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
                    File existing = WorkshopTasks.content(PeerSyncService.this, offer.wallpaperId());
                    if (existing.isDirectory()) {
                        return existing;
                    }
                }
                return null;
            }

            @Override
            public String onCommit(
                    SyncProtocol.PeerInfo sender,
                    SyncProtocol.TransferOffer offer,
                    File stagedDir) throws Exception {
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
                            PeerSyncService.this, stagedDir, request, cancelFlag::get);
                    if (result.replaced() && !result.skipped()) {
                        VideoWallpaperApplier.refreshIfActiveWallpaper(
                                PeerSyncService.this, result.savedId());
                    }
                    synchronized (transferLock) {
                        transferSnapshot = new TransferSnapshot(
                                false, true, offer.transferId(),
                                result.title(), sender.deviceName(),
                                offer.totalBytes(), offer.totalBytes(), "",
                                true, result.savedId(), "");
                    }
                    appendLog(AppLocale.trf(
                            "接收完成：《%s》（%s）",
                            "Received \"%s\" (%s)",
                            result.title(), result.savedId()));
                    return result.savedId();
                } catch (Exception error) {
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
                    throw error;
                } finally {
                    synchronized (transferLock) {
                        transferBusy = false;
                        activeIncomingPeerId = "";
                        activeIncomingSession = null;
                    }
                    releaseTransferLocks();
                    refreshNotification(true);
                    notifyObservers();
                }
            }
        };
    }

    private void cleanupAbortedIncoming(String deviceId) {
        boolean cleared = false;
        synchronized (transferLock) {
            if (transferBusy && deviceId != null && deviceId.equals(activeIncomingPeerId)) {
                cleared = true;
                transferBusy = false;
                activeIncomingPeerId = "";
                activeIncomingSession = null;
                if (transferSnapshot != null && transferSnapshot.active && transferSnapshot.incoming) {
                    transferSnapshot = new TransferSnapshot(
                            false, true, transferSnapshot.transferId,
                            transferSnapshot.title, transferSnapshot.peerName,
                            transferSnapshot.transferredBytes, transferSnapshot.totalBytes, "",
                            false, "", AppLocale.tr("连接断开，传输未完成", "Connection closed before completion"));
                }
            }
        }
        if (cleared) {
            releaseTransferLocks();
        }
        refreshNotification(true);
    }

    private void updateIncomingProgress(
            String transferId, long receivedBytes, long totalBytes, String currentPath) {
        updateTransferProgress(transferId, receivedBytes, totalBytes, currentPath);
    }

    private void updateTransferProgress(
            String transferId, long transferredBytes, long totalBytes, String currentPath) {
        synchronized (transferLock) {
            if (transferSnapshot == null || !transferSnapshot.active
                    || !transferId.equals(transferSnapshot.transferId)) {
                return;
            }
            transferSnapshot = new TransferSnapshot(
                    true, transferSnapshot.incoming, transferId,
                    transferSnapshot.title, transferSnapshot.peerName,
                    transferredBytes, totalBytes, currentPath,
                    false, "", "");
        }
        refreshNotification(false);
        notifyObservers();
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
            }
        }
        refreshNotification(true);
        notifyObservers();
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
            }
            try {
                if (transferWifiLock != null && transferWifiLock.isHeld()) {
                    transferWifiLock.release();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private File stagingRoot() {
        return new File(getCacheDir(), "mirage-peer-sync-staging");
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
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    private List<String> localIpv4Addresses() {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        if (wifiDiscovery != null) {
            for (WifiDiscovery.WifiLink link : wifiDiscovery.links()) {
                if (link.properties == null) continue;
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
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    Enumeration<InetAddress> addrs = nif.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress addr = addrs.nextElement();
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                            found.add(addr.getHostAddress());
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return new ArrayList<>(found);
    }

    private String primaryIpv4Host() {
        List<String> ips = localIpv4Addresses();
        return ips.isEmpty() ? "" : ips.get(0);
    }

    private void ensureForeground() {
        if (!foreground && !destroyed) {
            foreground = true;
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        }
    }

    private void refreshNotification(boolean force) {
        if (!foreground || destroyed) return;
        long now = android.os.SystemClock.uptimeMillis();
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
            nm.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, PeerSyncActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pending = PendingIntent.getActivity(
                this, 200, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        TransferSnapshot snap = transferSnapshot();
        String content;
        if (snap != null && snap.active) {
            int pct = snap.totalBytes > 0
                    ? (int) Math.min(100L, (snap.transferredBytes * 100L) / snap.totalBytes)
                    : 0;
            content = (snap.incoming
                    ? AppLocale.tr("正在接收 ", "Receiving ")
                    : AppLocale.tr("正在发送 ", "Sending "))
                    + snap.title + " (" + pct + "%)";
        } else if (isRunning()) {
            content = AppLocale.trf("正在监听局域网端口 %d", "Listening on LAN port %d", listenPort());
        } else {
            content = AppLocale.tr("互传服务待机中", "Peer Sync idle");
        }

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_pairing)
                .setContentTitle(AppLocale.tr("Mirage 设备互传", "Mirage Peer Sync"))
                .setContentText(content)
                .setContentIntent(pending)
                .setOngoing(isRunning())
                .setOnlyAlertOnce(true)
                .build();
    }

    private void appendLog(String line) {
        if (line == null || line.trim().isEmpty()) return;
        synchronized (logLock) {
            logLines.addLast(line.trim());
            while (logLines.size() > 80) {
                logLines.removeFirst();
            }
        }
        notifyObservers();
    }

    private void notifyObservers() {
        mainHandler.post(() -> {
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

    private void postResult(Consumer<String> onResult, String error) {
        if (onResult == null) return;
        mainHandler.post(() -> {
            if (!destroyed) {
                onResult.accept(error);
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
                }
            }
        }
        if (changed) {
            notifyObservers();
        }
    }

    private static boolean supportsType(List<String> capabilities, String type) {
        if ("video".equals(type)) return capabilities.contains(SyncProtocol.CAP_RAW_VIDEO);
        if ("scene".equals(type)) return capabilities.contains(SyncProtocol.CAP_RAW_SCENE);
        if ("web".equals(type)) return capabilities.contains(SyncProtocol.CAP_RAW_WEB);
        return false;
    }

    private static String nonNull(String value, String fallback) {
        return value != null && !value.trim().isEmpty() ? value : fallback;
    }

    private static String reason(Throwable error) {
        if (error == null) return "";
        if (error instanceof SyncTransferEngine.SyncTransferException ste) {
            if (SyncProtocol.ERR_CANCELLED.equals(ste.errorCode())) {
                return AppLocale.tr("互传已取消", "Transfer cancelled");
            }
            if (SyncProtocol.ERR_BUSY.equals(ste.errorCode())) {
                return AppLocale.tr(
                        "该壁纸传输正在进行中，请稍后重试",
                        "Transfer is already in progress; try again shortly");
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
        }
        String msg = error.getMessage();
        if (msg != null) {
            if (msg.contains("Untrusted peer identity key")
                    || msg.contains("Server fingerprint mismatch")) {
                return AppLocale.tr(
                        "对方设备密钥已变更，请先取消信任后重新配对",
                        "Peer key changed; forget the device and pair again");
            }
        }
        return msg != null && !msg.trim().isEmpty() ? msg.trim() : error.getClass().getSimpleName();
    }
}
