package cn.mirage.mobilehelper;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.mobilehelper.sync.SyncTrustStore;

/**
 * UI screen for Mirage Peer Sync ({@code MRGSYNC1}): manages LAN discovery, 6-digit PIN & QR
 * pairing, trusted device management, and sending/receiving original {@code video}, {@code scene},
 * and {@code web} wallpapers across Android and macOS Mirage apps.
 */
public final class PeerSyncActivity extends SimpleScreen {
    static final String EXTRA_SEND_WALLPAPER_ID = "send_wallpaper_id";

    private String sendWallpaperId;
    private WorkshopTasks.Downloaded sendTarget;

    private PeerSyncService service;
    private boolean bound;
    private boolean autoStartAttempted;
    private String pendingScannedQrUri;

    private TextView pendingView;
    private TextView statusTextView;
    private MiuixButton serviceToggleButton;
    private LinearLayout pairingGroup;
    private TextView pinView;
    private ImageView qrImageView;
    private TextView qrHintView;
    private MiuixButton pairingActionButton;
    private MiuixButton closePairingButton;
    private LinearLayout transferGroup;
    private TextView transferView;
    private MiuixButton cancelTransferButton;
    private LinearLayout discoveredListContainer;
    private LinearLayout trustedListContainer;
    private MiuixDialog auxDialog;

    private String lastRenderedQrUri = "";
    private Bitmap cachedQrBitmap;
    private final Runnable observer = this::renderState;

    private final ActivityResultLauncher<String> requestCameraPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(),
            granted -> {
                if (granted) {
                    openQrScannerActivity();
                } else {
                    toast(AppLocale.tr("需要相机权限才能扫描配对二维码", "Camera permission is required to scan QR codes"));
                }
            });

    private final ActivityResultLauncher<Intent> qrScanLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                Intent data = result.getData();
                if (result.getResultCode() == RESULT_OK && data != null) {
                    String uri = data.getStringExtra(QrScanActivity.EXTRA_QR_URI);
                    if (uri != null && !uri.isEmpty()) {
                        pendingScannedQrUri = uri;
                        maybeConsumePendingQrUri();
                    }
                }
            });

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            PeerSyncService boundService = ((PeerSyncService.LocalBinder) binder).service();
            service = boundService;
            boundService.observe(observer);
            maybeConsumePendingQrUri();
            renderState();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            if (service != null) {
                service.removeObserver(observer);
            }
            service = null;
            renderState();
        }
    };

    @Override
    BottomNavigation.Tab navigationTab() {
        return null;
    }

    @Override
    boolean showsConnectionBanner() {
        return false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sendWallpaperId = getIntent() != null ? getIntent().getStringExtra(EXTRA_SEND_WALLPAPER_ID) : null;
        if (sendWallpaperId != null && !sendWallpaperId.isEmpty()) {
            sendTarget = WorkshopTasks.find(this, sendWallpaperId);
        }

        header(AppLocale.tr("Mirage 设备互传", "Mirage Peer Sync"));
        styleSettingsPage();

        if (sendTarget != null) {
            LinearLayout pendingGroup = settingsGroup(AppLocale.tr("准备发送的原版壁纸", "Wallpaper Ready to Send"));
            pendingView = text(pendingGroup, "", 14);
        }

        LinearLayout statusGroup = settingsGroup(AppLocale.tr("Mirage 互传", "Mirage Peer Sync"));
        statusTextView = text(statusGroup, "", 14);
        serviceToggleButton = button(statusGroup, AppLocale.tr("启动服务", "Start Service"), v -> toggleService());
        stylePrimary(serviceToggleButton);
        button(statusGroup, AppLocale.tr("刷新局域网发现", "Refresh Discovery"), v -> {
            if (service != null) service.refreshNetwork();
            else startSyncService();
        });

        pairingGroup = settingsGroup(AppLocale.tr("配对码与二维码", "Pairing PIN & QR"));
        qrHintView = text(pairingGroup, "", 13);
        pinView = new TextView(this);
        pinView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pinView.setTextSize(28f);
        pinView.setLetterSpacing(0.22f);
        pinView.setGravity(Gravity.CENTER);
        pinView.setTextColor(getColor(R.color.mirage_accent));
        pinView.setPadding(dp(8), dp(8), dp(8), dp(8));
        pairingGroup.addView(pinView);

        qrImageView = new ImageView(this);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(dp(212), dp(212));
        qrLp.gravity = Gravity.CENTER_HORIZONTAL;
        qrLp.topMargin = dp(6);
        qrLp.bottomMargin = dp(8);
        qrImageView.setLayoutParams(qrLp);
        qrImageView.setBackgroundColor(0xFFFFFFFF);
        qrImageView.setPadding(dp(12), dp(12), dp(12), dp(12));
        qrImageView.setScaleType(ImageView.ScaleType.FIT_XY);
        pairingGroup.addView(qrImageView);

        pairingActionButton = button(pairingGroup, AppLocale.tr("生成配对码", "Generate PIN & QR"), v -> {
            if (service == null) {
                startSyncServiceWithGuard();
                return;
            }
            service.openPairingWindow();
            renderState();
        });
        closePairingButton = button(pairingGroup, AppLocale.tr("关闭配对窗口", "Close Pairing Window"), v -> {
            if (service != null) service.closePairingWindow();
        });

        transferGroup = settingsGroup(AppLocale.tr("传输状态", "Transfer Status"));
        transferView = text(transferGroup, "", 14);
        cancelTransferButton = button(transferGroup, AppLocale.tr("取消传输", "Cancel Transfer"), v -> {
            if (service != null) service.cancelTransfer();
        });

        LinearLayout discoveredGroup = settingsGroup(AppLocale.tr("局域网在线设备", "Discovered LAN Devices"));
        discoveredListContainer = new LinearLayout(this);
        discoveredListContainer.setOrientation(LinearLayout.VERTICAL);
        discoveredGroup.addView(discoveredListContainer);
        button(discoveredGroup, AppLocale.tr("手动输入 IP 与配对码", "Manual IP & PIN"), v -> openManualConnectDialog());

        LinearLayout trustedGroup = settingsGroup(AppLocale.tr("已信任设备", "Trusted Devices"));
        trustedListContainer = new LinearLayout(this);
        trustedListContainer.setOrientation(LinearLayout.VERTICAL);
        trustedGroup.addView(trustedListContainer);

        LinearLayout helpGroup = settingsGroup(AppLocale.tr("帮助与诊断", "Help & Diagnostics"));
        settingsRow(helpGroup, AppLocale.tr("互传帮助", "Sync Guide"), this::showHelp)
                .setSummary(AppLocale.tr(
                        "查看 Wi-Fi 配对与原版壁纸互传步骤",
                        "Steps for Wi-Fi pairing and original wallpaper sync"));
        settingsRow(helpGroup, AppLocale.tr("互传诊断", "Sync Diagnostics"), this::showDiagnostics)
                .setSummary(AppLocale.tr(
                        "查看连接状态与互传日志",
                        "View connection state and sync logs"));

        ImageButton scanQr = new ImageButton(this);
        scanQr.setImageResource(R.drawable.ic_qr_scan);
        scanQr.setBackground(ripple(getColor(R.color.mirage_header), 0, 28, 0x33ffffff));
        scanQr.setPadding(0, 0, 0, 0);
        scanQr.setScaleType(ImageView.ScaleType.CENTER);
        scanQr.setElevation(dp(4));
        scanQr.setContentDescription(AppLocale.tr("扫描配对二维码", "Scan pairing QR code"));
        scanQr.setTooltipText(AppLocale.tr("扫描配对二维码", "Scan pairing QR code"));
        scanQr.setOnClickListener(v -> launchQrScanner());
        FrameLayout.LayoutParams placement = new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM | Gravity.END);
        placement.setMarginEnd(dp(16));
        placement.bottomMargin = dp(16);
        addFloatingControls(scanQr, placement);
    }

    @Override
    protected void onStart() {
        super.onStart();
        Intent bindIntent = new Intent(this, PeerSyncService.class);
        bound = bindService(bindIntent, connection, Context.BIND_AUTO_CREATE);
        if (!autoStartAttempted) {
            autoStartAttempted = true;
            notifications();
            startSyncServiceWithGuard();
        }
        renderState();
    }

    @Override
    protected void onStop() {
        if (service != null) {
            service.removeObserver(observer);
        }
        if (bound) {
            unbindService(connection);
            bound = false;
        }
        service = null;
        super.onStop();
    }

    private void startSyncServiceWithGuard() {
        if (PairingService.isTransferInProgress()) {
            new MiuixDialog(this)
                    .title(AppLocale.tr("切换为 Mirage 互传", "Switch to Mirage Peer Sync"))
                    .message(AppLocale.tr(
                            "当前正在通过 Wallpaper Engine 传输壁纸，确认中断该传输并启动 Mirage 互传吗？",
                            "A Wallpaper Engine MPKG transfer is active. Stop it and start Mirage Peer Sync?"))
                    .positive(AppLocale.tr("中断并启动", "Stop & Start"), () -> {
                        PairingService.stopIfRunning();
                        startSyncService();
                    })
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .show();
            return;
        }
        PairingService.stopIfRunning();
        startSyncService();
    }

    private void startSyncService() {
        PairingService.stopIfRunning();
        startForegroundService(new Intent(this, PeerSyncService.class).setAction(PeerSyncService.ACTION_START));
    }

    private void toggleService() {
        if (service != null && service.isRunning()) {
            startService(new Intent(this, PeerSyncService.class).setAction(PeerSyncService.ACTION_STOP));
        } else {
            startSyncServiceWithGuard();
        }
    }

    private void launchQrScanner() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openQrScannerActivity();
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA);
        }
    }

    private void openQrScannerActivity() {
        qrScanLauncher.launch(new Intent(this, QrScanActivity.class));
    }

    private void maybeConsumePendingQrUri() {
        String uri = pendingScannedQrUri;
        if (uri == null || uri.isEmpty() || service == null) {
            return;
        }
        pendingScannedQrUri = null;
        if (!service.isRunning()) {
            startSyncService();
        }
        toast(AppLocale.tr("正在配对…", "Pairing via QR…"));
        service.pairWithQrUri(uri, err ->
                toast(err == null
                        ? AppLocale.tr("扫码配对成功", "Paired via QR")
                        : AppLocale.tr("扫码配对失败：", "QR pairing failed: ") + err));
    }

    private void renderState() {
        if (pendingView != null && sendTarget != null) {
            setTextIfChanged(pendingView, AppLocale.trf(
                    "%s\n类型：%s · 大小：%s\n点击下方已信任设备即可开始发送（未配对设备可点击输入配对码）。",
                    "%s\nType: %s · Size: %s\nTap a trusted peer below to send, or tap an unpaired peer to pair first.",
                    sendTarget.title != null && !sendTarget.title.isEmpty() ? sendTarget.title : sendTarget.id,
                    typeLabel(sendTarget.type),
                    formatBytes(sendTarget.size)));
        }

        PeerSyncService svc = service;
        boolean running = svc != null && svc.isRunning();
        SyncIdentityStore fallbackStore = svc == null ? new SyncIdentityStore(this) : null;

        String ips = svc != null ? svc.localAddressesText() : "";
        String statusText;
        if (running) {
            if (!ips.isEmpty()) {
                statusText = AppLocale.trf(
                        "地址：%s · 端口 %d",
                        "Address: %s · Port %d",
                        ips,
                        svc.listenPort());
            } else {
                statusText = AppLocale.trf(
                        "未检测到 Wi-Fi IPv4 · 端口 %d",
                        "No Wi-Fi IPv4 detected · Port %d",
                        svc.listenPort());
            }
        } else {
            statusText = AppLocale.tr("服务未运行", "Service stopped");
        }
        setTextIfChanged(statusTextView, statusText);
        serviceToggleButton.setText(running
                ? AppLocale.tr("停止服务", "Stop Service")
                : AppLocale.tr("启动服务", "Start Service"));

        PeerSyncService.PairingWindow window = svc != null ? svc.pairingWindow() : null;
        if (window != null) {
            long secLeft = Math.max(0L, (window.expiresAtMs - System.currentTimeMillis()) / 1000L);
            if (!window.pin.isEmpty()) {
                setTextIfChanged(qrHintView, AppLocale.trf(
                        "在另一台设备上输入下方 6 位配对码或扫描二维码（约 %d 秒内有效，使用后失效）：",
                        "Enter this 6-digit PIN or scan QR on another device (~%ds remaining, single-use):",
                        secLeft));
                setTextIfChanged(pinView, window.pin);
                pinView.setVisibility(View.VISIBLE);
            } else {
                setTextIfChanged(qrHintView, AppLocale.trf(
                        "配对码已使用，可继续扫描下方二维码或刷新配对码（约 %d 秒内有效）：",
                        "PIN used. Scan the QR code below or refresh (~%ds remaining):",
                        secLeft));
                pinView.setVisibility(View.GONE);
            }
            Bitmap bmp = qrBitmapFor(window.qrUri);
            if (bmp != null) {
                qrImageView.setImageBitmap(bmp);
                qrImageView.setVisibility(View.VISIBLE);
            } else {
                qrImageView.setVisibility(View.GONE);
            }
            pairingActionButton.setText(AppLocale.tr("刷新配对码", "Refresh PIN & QR"));
            closePairingButton.setVisibility(View.VISIBLE);
        } else {
            setTextIfChanged(qrHintView, AppLocale.tr(
                    "开启一次性配对窗口以允许电脑或其他手机配对本机。",
                    "Open a single-use pairing window to let macOS or another Android device pair."));
            pinView.setVisibility(View.GONE);
            qrImageView.setVisibility(View.GONE);
            pairingActionButton.setText(AppLocale.tr("生成配对码与二维码", "Generate PIN & QR"));
            closePairingButton.setVisibility(View.GONE);
        }

        PeerSyncService.TransferSnapshot snap = svc != null ? svc.transferSnapshot() : null;
        if (snap == null) {
            transferGroup.setVisibility(View.GONE);
        } else {
            transferGroup.setVisibility(View.VISIBLE);
            StringBuilder msg = new StringBuilder();
            msg.append(snap.incoming
                    ? AppLocale.tr("接收 <- ", "Receiving <- ")
                    : AppLocale.tr("发送 -> ", "Sending -> "))
                    .append(snap.peerName).append('\n')
                    .append(snap.title);
            if (snap.active) {
                int pct = snap.totalBytes > 0
                        ? (int) Math.min(100L, (snap.transferredBytes * 100L) / snap.totalBytes)
                        : 0;
                msg.append('\n').append(pct).append("% (")
                        .append(formatBytes(snap.transferredBytes)).append(" / ")
                        .append(formatBytes(snap.totalBytes)).append(')');
                if (!snap.currentPath.isEmpty()) {
                    msg.append('\n').append(snap.currentPath);
                }
            } else if (snap.completed) {
                msg.append('\n').append(AppLocale.tr("完成！保存 ID：", "Completed! Saved ID: "))
                        .append(snap.savedId);
            } else if (!snap.errorMessage.isEmpty()) {
                msg.append('\n').append(AppLocale.tr("失败：", "Failed: "))
                        .append(snap.errorMessage);
            }
            setTextIfChanged(transferView, msg.toString());
            cancelTransferButton.setVisibility(snap.active ? View.VISIBLE : View.GONE);
        }

        List<SyncTrustStore.TrustedPeer> trusted = svc != null ? svc.trustedPeers() : fallbackStore.list();
        Map<String, SyncTrustStore.TrustedPeer> trustedById = new HashMap<>();
        for (SyncTrustStore.TrustedPeer t : trusted) {
            trustedById.put(t.deviceId(), t);
        }

        discoveredListContainer.removeAllViews();
        List<SyncNsdDiscovery.DiscoveredPeer> peers = svc != null ? svc.discoveredPeers() : List.of();
        if (peers.isEmpty()) {
            TextView empty = text(discoveredListContainer, AppLocale.tr(
                    "正在扫描同一 Wi-Fi 下的 Mirage 设备…",
                    "Scanning for Mirage devices on this Wi-Fi…"), 13);
            empty.setTextColor(getColor(R.color.mirage_muted));
        } else {
            for (int i = 0; i < peers.size(); i++) {
                if (i > 0) settingsDivider(discoveredListContainer);
                SyncNsdDiscovery.DiscoveredPeer peer = peers.get(i);
                boolean isTrusted = !peer.deviceId().isEmpty() && trustedById.containsKey(peer.deviceId());
                MiuixSettingRow row = new MiuixSettingRow(
                        this,
                        peer.name(),
                        () -> onDiscoveredPeerClicked(peer, isTrusted));
                String platformLabel = peer.platform().isEmpty() ? "Mirage" : peer.platform();
                row.setSummary(platformLabel + " · " + peer.host() + ":" + peer.port()
                        + (peer.capabilities().isEmpty() ? "" : " · " + capsSummary(peer.capabilities())));
                if (isTrusted && sendTarget != null) {
                    row.setRightText(AppLocale.tr("发送", "Send"));
                } else {
                    row.setRightText(isTrusted
                            ? AppLocale.tr("已信任", "Trusted")
                            : AppLocale.tr("配对", "Pair"));
                }
                discoveredListContainer.addView(row);
            }
        }

        Map<String, SyncNsdDiscovery.DiscoveredPeer> onlineById = new HashMap<>();
        for (SyncNsdDiscovery.DiscoveredPeer dp : peers) {
            if (!dp.deviceId().isEmpty()) {
                onlineById.put(dp.deviceId(), dp);
            }
        }

        trustedListContainer.removeAllViews();
        if (trusted.isEmpty()) {
            TextView empty = text(trustedListContainer, AppLocale.tr(
                    "暂无已信任设备",
                    "No trusted devices yet"), 13);
            empty.setTextColor(getColor(R.color.mirage_muted));
        } else {
            for (int i = 0; i < trusted.size(); i++) {
                if (i > 0) settingsDivider(trustedListContainer);
                SyncTrustStore.TrustedPeer peer = trusted.get(i);
                SyncNsdDiscovery.DiscoveredPeer online = onlineById.get(peer.deviceId());
                String host = online != null ? online.host() : peer.lastHost();
                int port = online != null ? online.port() : peer.lastPort();
                List<String> caps = (online != null && !online.capabilities().isEmpty())
                        ? online.capabilities() : peer.capabilities();
                boolean canDirectSend = sendTarget != null && !host.isEmpty() && port > 0;
                MiuixSettingRow row = new MiuixSettingRow(
                        this,
                        peer.deviceName(),
                        canDirectSend
                                ? () -> onTrustedPeerSendClicked(peer, host, port, caps)
                                : () -> confirmForgetPeer(peer));
                String shortFp = peer.fingerprintHex().substring(
                        0, Math.min(12, peer.fingerprintHex().length())).toUpperCase(Locale.ROOT);
                String endpoint = (!host.isEmpty() && port > 0) ? (" · " + host + ":" + port) : "";
                row.setSummary((peer.platform().isEmpty() ? "Mirage" : peer.platform())
                        + " · " + shortFp + endpoint);
                row.setRightText(canDirectSend
                        ? AppLocale.tr("发送", "Send")
                        : AppLocale.tr("取消信任", "Forget"));
                trustedListContainer.addView(row);
            }
        }
    }

    private void onDiscoveredPeerClicked(SyncNsdDiscovery.DiscoveredPeer peer, boolean isTrusted) {
        if (service == null) {
            startSyncService();
            toast(AppLocale.tr("正在启动互传服务，请稍后再试", "Starting Peer Sync service…"));
            return;
        }
        if (isTrusted) {
            if (sendTarget != null) {
                service.sendWallpaper(sendTarget.id, peer, null, err ->
                        toast(err == null
                                ? AppLocale.tr("发送成功", "Transfer completed")
                                : AppLocale.tr("发送失败：", "Transfer failed: ") + err));
            } else {
                toast(AppLocale.trf("%s 已配对就绪", "%s is paired and online", peer.name()));
            }
            return;
        }
        openPinPromptForPeer(peer);
    }

    private void openPinPromptForPeer(SyncNsdDiscovery.DiscoveredPeer peer) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(8), dp(16), dp(4));
        MiuixInput pinInput = new MiuixInput(this, AppLocale.tr("6 位配对码", "6-digit PIN"), InputType.TYPE_CLASS_NUMBER);
        pinInput.setMaxLength(6);
        content.addView(pinInput);

        String actionLabel = sendTarget != null
                ? AppLocale.tr("配对并发送", "Pair & Send")
                : AppLocale.tr("配对", "Pair");
        new MiuixDialog(this)
                .title(AppLocale.trf("与 %s 配对", "Pair with %s", peer.name()))
                .message(AppLocale.tr("请输入对方设备上显示的 6 位一次性配对码：", "Enter the 6-digit PIN shown on the target device:"))
                .content(content)
                .positive(actionLabel, () -> {
                    String pin = pinInput.getText().trim();
                    if (pin.length() != 6) {
                        toast(AppLocale.tr("请输入 6 位数字配对码", "Please enter the 6-digit PIN"));
                        return;
                    }
                    if (service == null) return;
                    if (sendTarget != null) {
                        service.sendWallpaper(sendTarget.id, peer, pin, err ->
                                toast(err == null
                                        ? AppLocale.tr("配对并发送成功", "Paired and sent")
                                        : err));
                    } else {
                        service.pairWithPin(peer.host(), peer.port(), pin, err ->
                                toast(err == null
                                        ? AppLocale.tr("配对成功", "Paired successfully")
                                        : AppLocale.tr("配对失败：", "Pairing failed: ") + err));
                    }
                })
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .show();
    }

    private void openManualConnectDialog() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(8), dp(16), dp(4));

        MiuixInput hostInput = new MiuixInput(
                this,
                AppLocale.tr("主机 IP / IP:端口", "Host IP or IP:Port"),
                InputType.TYPE_CLASS_TEXT);
        content.addView(hostInput);

        MiuixInput pinInput = new MiuixInput(this, AppLocale.tr("6 位配对码", "6-digit PIN"), InputType.TYPE_CLASS_NUMBER);
        pinInput.setMaxLength(6);
        content.addView(pinInput);

        new MiuixDialog(this)
                .title(AppLocale.tr("手动输入 IP 与配对码", "Manual IP & PIN"))
                .message(AppLocale.tr(
                        "输入对方设备的局域网 IP（默认端口 7895）和 6 位一次性配对码：",
                        "Enter target LAN IP (default port 7895) and its 6-digit PIN:"))
                .content(content)
                .positive(AppLocale.tr("配对", "Pair"), () -> {
                    if (service == null) {
                        startSyncService();
                        toast(AppLocale.tr("正在启动互传服务，请重试", "Starting service, please try again"));
                        return;
                    }
                    String rawHost = hostInput.getText().trim();
                    String pin = pinInput.getText().trim();
                    if (rawHost.isEmpty() || pin.length() != 6) {
                        toast(AppLocale.tr("请输入有效地址和 6 位配对码", "Enter host and 6-digit PIN"));
                        return;
                    }
                    String host = rawHost;
                    int port = SyncProtocol.DEFAULT_PORT;
                    int colon = rawHost.lastIndexOf(':');
                    if (colon > 0 && rawHost.indexOf(':') == colon) {
                        host = rawHost.substring(0, colon).trim();
                        try {
                            port = Integer.parseInt(rawHost.substring(colon + 1).trim());
                        } catch (NumberFormatException ignored) {
                            toast(AppLocale.tr("端口号无效", "Invalid port"));
                            return;
                        }
                    }
                    service.pairWithPin(host, port, pin, err ->
                            toast(err == null
                                    ? AppLocale.tr("配对成功", "Paired successfully")
                                    : AppLocale.tr("配对失败：", "Pairing failed: ") + err));
                })
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .show();
    }

    private void showHelp() {
        if (auxDialog != null && auxDialog.isShowing()) return;
        String zh = "1. 确保两台设备连接同一 Wi-Fi，并保持「Mirage 互传」服务运行。\n"
                + "2. 点右下角扫码按钮扫描对方二维码，或点列表设备 /「手动输入 IP 与配对码」"
                + "输入 6 位 PIN。\n"
                + "3. 配对成功后，可在「已下载」列表或 macOS 端 Mirage Wallpaper "
                + "直接互传原版视频、场景与网页壁纸。\n\n"
                + "若列表未自动发现设备，可手动输入对方界面显示的 IP 与端口完成配对。";
        String en = "1. Keep both devices on the same Wi-Fi with Mirage Peer Sync running.\n"
                + "2. Tap the bottom-right QR button to scan the other device's QR code, "
                + "or select a device / \"Manual IP & PIN\" and enter the 6-digit PIN.\n"
                + "3. Once paired, send original video, scene, or web wallpapers "
                + "from Downloaded Wallpapers or macOS Mirage Wallpaper.\n\n"
                + "If auto-discovery misses a device, enter the IP and port shown on "
                + "the other device manually.";
        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.tr("互传帮助", "Sync Guide"))
                .message(AppLocale.tr(zh, en))
                .neutral(AppLocale.tr("Wi-Fi 设置", "Wi-Fi Settings"), () -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                    } catch (ActivityNotFoundException error) {
                        toast(AppLocale.tr("无法打开系统 Wi-Fi 设置", "Unable to open system Wi-Fi settings"));
                    }
                })
                .positive(AppLocale.tr("关闭", "Close"), null);
        auxDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (auxDialog == dialog) auxDialog = null;
        });
        dialog.show();
    }

    private String diagnostics() {
        PeerSyncService svc = service;
        SyncIdentityStore store = svc == null ? new SyncIdentityStore(this) : null;
        boolean running = svc != null && svc.isRunning();
        String fingerprint = svc != null ? svc.shortFingerprint() : store.shortFingerprint();
        List<String> caps = svc != null ? svc.localCapabilities() : store.supportedCapabilities();
        String ips = svc != null ? svc.localAddressesText() : "";
        String logs = svc != null ? svc.logsText() : "";

        StringBuilder sb = new StringBuilder();
        if (running) {
            sb.append(AppLocale.trf("运行中（端口 %d）", "Running (Port %d)", svc.listenPort())).append('\n');
            sb.append(AppLocale.tr("局域网地址：", "LAN Address: "))
                    .append(ips.isEmpty() ? AppLocale.tr("未检测到 Wi-Fi IPv4", "No Wi-Fi IPv4 detected") : ips)
                    .append('\n');
        } else {
            sb.append(AppLocale.tr("服务未运行", "Service stopped")).append('\n');
        }
        sb.append(AppLocale.tr("本机指纹：", "Fingerprint: ")).append(fingerprint).append('\n');
        sb.append(AppLocale.tr("支持接收：", "Supports: ")).append(capsSummary(caps));
        if (logs.isEmpty()) {
            sb.append(AppLocale.tr("\n\n暂无互传日志", "\n\nNo sync logs yet"));
        } else {
            sb.append("\n\n").append(logs);
        }
        return sb.toString();
    }

    private void showDiagnostics() {
        if (auxDialog != null && auxDialog.isShowing()) return;
        ScrollView scroll = new ScrollView(this);
        TextView record = new TextView(this);
        record.setText(diagnostics());
        record.setTextSize(13);
        record.setTextIsSelectable(true);
        record.setTypeface(Typeface.MONOSPACE);
        record.setPadding(dp(20), dp(8), dp(20), dp(8));
        scroll.addView(record);
        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.tr("互传诊断", "Sync Diagnostics"))
                .content(scroll)
                .neutral(AppLocale.tr("复制诊断记录", "Copy Diagnostics"), () -> {
                    ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                    if (clipboard == null) {
                        toast(AppLocale.tr("剪贴板不可用", "Clipboard unavailable"));
                        return;
                    }
                    clipboard.setPrimaryClip(ClipData.newPlainText(
                            AppLocale.tr("Mirage 互传诊断", "Mirage Sync Diagnostics"),
                            diagnostics()));
                    toast(AppLocale.tr("已复制诊断记录", "Diagnostics copied"));
                })
                .positive(AppLocale.tr("关闭", "Close"), null);
        auxDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (auxDialog == dialog) auxDialog = null;
        });
        dialog.show();
    }

    private void onTrustedPeerSendClicked(
            SyncTrustStore.TrustedPeer peer,
            String host,
            int port,
            List<String> caps) {
        if (sendTarget == null) {
            confirmForgetPeer(peer);
            return;
        }
        new MiuixDialog(this)
                .title(peer.deviceName())
                .message(AppLocale.trf(
                        "发送《%s》至 %s (%s:%d)？",
                        "Send \"%s\" to %s (%s:%d)?",
                        sendTarget.title != null ? sendTarget.title : sendTarget.id,
                        peer.deviceName(),
                        host,
                        port))
                .positive(AppLocale.tr("发送壁纸", "Send Wallpaper"), () -> {
                    if (service == null) {
                        startSyncService();
                        toast(AppLocale.tr(
                                "正在启动互传服务，请稍后再试",
                                "Starting Peer Sync service…"));
                        return;
                    }
                    service.sendToEndpoint(
                            sendTarget.id,
                            host,
                            port,
                            peer.deviceId(),
                            peer.deviceName(),
                            caps,
                            null,
                            err -> toast(err == null
                                    ? AppLocale.tr("发送成功", "Transfer completed")
                                    : AppLocale.tr("发送失败：", "Transfer failed: ") + err));
                })
                .neutral(AppLocale.tr("取消信任", "Forget"), () -> confirmForgetPeer(peer))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .show();
    }

    private void confirmForgetPeer(SyncTrustStore.TrustedPeer peer) {
        new MiuixDialog(this)
                .title(AppLocale.tr("移除信任设备", "Forget Trusted Device"))
                .message(AppLocale.trf(
                        "确认取消对 %s 的信任吗？移除后下次互传需要重新配对。",
                        "Remove trust for %s? Future transfers will require re-pairing.",
                        peer.deviceName()))
                .positive(AppLocale.tr("移除", "Forget"), () -> {
                    if (service != null) {
                        service.forgetPeer(peer.deviceId(), err -> {
                            if (err != null) toast(err);
                            else renderState();
                        });
                    } else {
                        try {
                            new SyncIdentityStore(this).remove(peer.deviceId());
                            renderState();
                        } catch (Exception error) {
                            toast(String.valueOf(error.getMessage()));
                        }
                    }
                })
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .show();
    }

    private Bitmap qrBitmapFor(String uri) {
        if (uri == null || uri.isEmpty()) {
            return null;
        }
        if (uri.equals(lastRenderedQrUri) && cachedQrBitmap != null) {
            return cachedQrBitmap;
        }
        try {
            int size = Math.max(320, dp(188));
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.L);
            hints.put(EncodeHintType.MARGIN, 2);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            BitMatrix matrix = new QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, size, size, hints);
            int[] pixels = new int[size * size];
            for (int y = 0; y < size; y++) {
                int offset = y * size;
                for (int x = 0; x < size; x++) {
                    pixels[offset + x] = matrix.get(x, y) ? 0xFF111111 : 0xFFFFFFFF;
                }
            }
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            bmp.setPixels(pixels, 0, size, 0, 0, size, size);
            lastRenderedQrUri = uri;
            cachedQrBitmap = bmp;
            return bmp;
        } catch (Exception error) {
            return null;
        }
    }

    private static String capsSummary(List<String> caps) {
        if (caps == null || caps.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        if (caps.contains(SyncProtocol.CAP_RAW_VIDEO)) sb.append(AppLocale.tr("视频", "Video"));
        if (caps.contains(SyncProtocol.CAP_RAW_SCENE)) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(AppLocale.tr("场景", "Scene"));
        }
        if (caps.contains(SyncProtocol.CAP_RAW_WEB)) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(AppLocale.tr("网页", "Web"));
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }

    private static String typeLabel(String rawType) {
        if ("video".equals(rawType)) return AppLocale.tr("视频壁纸", "Video");
        if ("scene".equals(rawType)) return AppLocale.tr("场景壁纸", "Scene");
        if ("web".equals(rawType)) return AppLocale.tr("网页壁纸", "Web");
        return rawType == null ? "" : rawType;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
