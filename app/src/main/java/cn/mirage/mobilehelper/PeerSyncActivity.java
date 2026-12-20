package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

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
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.mobilehelper.sync.SyncTrustStore;

/**
 * UI screen for Mirage Peer Sync ({@code MRGSYNC1}): manages discovery & auto-start toggles,
 * 6-digit PIN & QR pairing, and paired/nearby device management across Android and macOS Mirage apps.
 */
public final class PeerSyncActivity extends SimpleScreen {
    private static final long SERVICE_READY_TIMEOUT_MS = 6_000L;

    private record DeviceEntry(
            String key,
            String name,
            String summary,
            String statusLabel,
            boolean trusted,
            SyncTrustStore.TrustedPeer trustedPeer,
            SyncNsdDiscovery.DiscoveredPeer discoveredPeer) {}

    private record ParsedHostPort(String host, int port, String error) {}

    private PeerSyncService service;
    private boolean bound;
    private boolean notificationPermissionRequested;
    private String pendingScannedQrUri;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingReadyAction;
    private Consumer<String> pendingReadyFailure;
    private Runnable pendingReadyTimeout;

    private LinearLayout conflictBanner;
    private TextView conflictTextView;
    private MiuixToggle serviceToggle;
    private MiuixToggle autoStartToggle;
    private LinearLayout pairingGroup;
    private TextView pinView;
    private ImageView qrImageView;
    private TextView qrHintView;
    private MiuixButton pairingActionButton;
    private MiuixButton closePairingButton;
    private LinearLayout devicesListContainer;
    private MiuixDialog auxDialog;

    private List<DeviceEntry> renderedDevices;
    private Boolean renderedDevicesRunning;
    private String lastRenderedQrUri = "";
    private Bitmap cachedQrBitmap;
    private final Runnable observer = this::onServiceStateChanged;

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
            if (isFinishing() || isDestroyed() || !bound) {
                return;
            }
            PeerSyncService boundService = ((PeerSyncService.LocalBinder) binder).service();
            service = boundService;
            boundService.observe(observer);
            if (boundService.isRunning()) {
                boundService.refreshSavedPeerReachability(false);
            }
            checkPendingServiceReady();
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
    boolean observesPairing() {
        return true;
    }

    @Override
    void onPairingChanged(PairingService pairingService) {
        renderState();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        header(AppLocale.tr("Mirage 设备互传", "Mirage Peer Sync"));
        setHeaderRefresh(this::refreshDiscovery);
        styleSettingsPage();

        conflictBanner = settingsGroup(null);
        conflictBanner.setBackground(ripple(getColor(R.color.mirage_info), 0, MirageSpace.RADIUS_CARD, 0));
        conflictTextView = text(conflictBanner, "", MirageType.SUBHEAD);
        MiuixButton conflictSwitchButton = button(
                conflictBanner,
                AppLocale.tr("切换到 Mirage 互传", "Switch to Mirage Peer Sync"),
                v -> onConflictSwitchClicked());
        stylePrimary(conflictSwitchButton);
        conflictBanner.setVisibility(View.GONE);

        LinearLayout statusGroup = settingsGroup(AppLocale.tr("Mirage 互传", "Mirage Peer Sync"));
        serviceToggle = new MiuixToggle(
                this,
                AppLocale.tr("允许附近设备发现本机", "Allow nearby devices to find this device"),
                this::onDiscoveryToggleChanged);
        statusGroup.addView(serviceToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        settingsDivider(statusGroup);
        autoStartToggle = new MiuixToggle(
                this,
                AppLocale.tr("打开 Mirage 时自动开启互传", "Auto-start Peer Sync on launch"),
                enabled -> {
                    PeerSyncService.setAutoStartEnabled(this, enabled);
                    autoStartToggle.setChecked(enabled);
                });
        autoStartToggle.setSummary(AppLocale.tr(
                "启动应用时自动开启互传并连接已信任设备",
                "Automatically start Peer Sync when opening Mirage"));
        statusGroup.addView(autoStartToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        LinearLayout devicesGroup = settingsGroup(AppLocale.tr("设备", "Devices"));
        devicesListContainer = new LinearLayout(this);
        devicesListContainer.setOrientation(LinearLayout.VERTICAL);
        devicesGroup.addView(devicesListContainer, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        settingsDivider(devicesGroup);
        settingsRow(devicesGroup, AppLocale.tr("添加设备…", "Add Device…"), this::showAddDeviceMenu)
                .setSummary(AppLocale.tr(
                        "扫描二维码、输入配对码或手动输入 IP",
                        "Scan QR code, enter PIN, or enter IP manually"));

        pairingGroup = settingsGroup(AppLocale.tr("配对码与二维码", "Pairing PIN & QR"));
        qrHintView = text(pairingGroup, "", MirageType.FOOTNOTE);
        pinView = new TextView(this);
        pinView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pinView.setTextSize(MirageType.LARGE_TITLE);
        pinView.setLetterSpacing(0.22f);
        pinView.setGravity(Gravity.CENTER);
        pinView.setTextColor(getColor(R.color.mirage_accent));
        pinView.setPadding(dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.S));
        pairingGroup.addView(pinView);

        qrImageView = new ImageView(this);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(dp(212), dp(212));
        qrLp.gravity = Gravity.CENTER_HORIZONTAL;
        qrLp.topMargin = dp(MirageSpace.XS);
        qrLp.bottomMargin = dp(MirageSpace.S);
        qrImageView.setLayoutParams(qrLp);
        qrImageView.setBackgroundColor(0xFFFFFFFF);
        qrImageView.setPadding(dp(MirageSpace.M), dp(MirageSpace.M), dp(MirageSpace.M), dp(MirageSpace.M));
        qrImageView.setScaleType(ImageView.ScaleType.FIT_XY);
        pairingGroup.addView(qrImageView);

        pairingActionButton = button(pairingGroup, AppLocale.tr("生成配对码与二维码", "Generate PIN & QR"), v ->
                ensurePeerServiceAllowed(() -> {
                    requestNotificationPermissionIfNeeded();
                    runWhenServiceReady(() -> {
                        if (service != null) {
                            service.openPairingWindow();
                            renderState();
                        }
                    }, this::toast);
                }));
        closePairingButton = button(pairingGroup, AppLocale.tr("关闭配对窗口", "Close Pairing Window"), v -> {
            if (service != null) {
                service.closePairingWindow();
            }
        });

        LinearLayout helpGroup = settingsGroup(AppLocale.tr("帮助与诊断", "Help & Diagnostics"));
        settingsRow(helpGroup, AppLocale.tr("互传帮助", "Sync Guide"), this::showHelp)
                .setSummary(AppLocale.tr(
                        "查看 Wi-Fi 配对与原版壁纸互传步骤",
                        "Steps for Wi-Fi pairing and original wallpaper sync"));
        settingsRow(helpGroup, AppLocale.tr("互传诊断", "Sync Diagnostics"), this::showDiagnostics)
                .setSummary(AppLocale.tr(
                        "查看本机局域网地址、连接状态与互传日志",
                        "View LAN address, connection state, and sync logs"));
    }

    @Override
    protected void onStart() {
        super.onStart();
        Intent bindIntent = new Intent(this, PeerSyncService.class);
        bound = bindService(bindIntent, connection, Context.BIND_AUTO_CREATE);
        renderState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderState();
    }

    @Override
    protected void onStop() {
        Consumer<String> pendingFail = pendingReadyFailure;
        cancelPendingReady();
        if (pendingFail != null && !isDestroyed() && !isFinishing()) {
            pendingFail.accept(AppLocale.tr("配对已中断，请重试", "Pairing interrupted; please retry"));
        }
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

    private void onServiceStateChanged() {
        checkPendingServiceReady();
        renderState();
    }

    private void requestNotificationPermissionIfNeeded() {
        if (!notificationPermissionRequested) {
            notificationPermissionRequested = true;
            notifications();
        }
    }

    private void onConflictSwitchClicked() {
        if (PairingService.isTransferInProgress()) {
            confirmStopOfficialTransferAndRun(this::startSyncService);
            return;
        }
        PairingService.stopIfRunning();
        startSyncService();
        renderState();
    }

    private void ensurePeerServiceAllowed(Runnable afterAllowed) {
        if (!PairingService.isActiveService() && !PairingService.isTransferInProgress()) {
            afterAllowed.run();
            return;
        }
        if (PairingService.isTransferInProgress()) {
            confirmStopOfficialTransferAndRun(afterAllowed);
            return;
        }
        new MiuixDialog(this)
                .title(AppLocale.tr("切换到 Mirage 互传？", "Switch to Mirage Peer Sync?"))
                .message(AppLocale.tr(
                        "官方 App 配对正在使用，切换到 Mirage 互传将停止官方 App 配对。",
                        "Official app pairing is active. Switching to Mirage Peer Sync will stop it."))
                .positive(AppLocale.tr("切换到 Mirage 互传", "Switch to Mirage Peer Sync"), () -> {
                    PairingService.stopIfRunning();
                    afterAllowed.run();
                })
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .show();
    }

    private void confirmStopOfficialTransferAndRun(Runnable afterStopped) {
        new MiuixDialog(this)
                .title(AppLocale.tr("中断官方 App 传输？", "Stop official app transfer?"))
                .message(AppLocale.tr(
                        "当前正在向 Wallpaper Engine 传输壁纸，切换到 Mirage 互传将中断本次传输。",
                        "A Wallpaper Engine MPKG transfer is active. Switching to Mirage Peer Sync will stop it."))
                .destructive(AppLocale.tr("中断并切换", "Stop & Switch"), () -> {
                    PairingService.stopIfRunning();
                    afterStopped.run();
                })
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .show();
    }

    private void onDiscoveryToggleChanged(boolean enable) {
        if (enable) {
            ensurePeerServiceAllowed(this::startSyncService);
            return;
        }
        if (PeerSyncService.isTransferInProgress()) {
            new MiuixDialog(this)
                    .title(AppLocale.tr("停止互传并取消传输？", "Stop Peer Sync and cancel transfer?"))
                    .message(AppLocale.tr(
                            "当前正在互传壁纸，关闭服务将中断本次传输。",
                            "A wallpaper transfer is active. Turning off discovery will cancel it."))
                    .destructive(AppLocale.tr("停止并取消传输", "Stop & Cancel"), this::stopSyncService)
                    .negative(AppLocale.tr("继续传输", "Keep Running"), null)
                    .show();
            return;
        }
        stopSyncService();
    }

    private void refreshDiscovery() {
        ensurePeerServiceAllowed(() -> {
            if (service != null && service.isRunning()) {
                service.refreshNetwork();
                toast(AppLocale.tr("正在刷新附近设备…", "Refreshing nearby devices…"));
            } else {
                startSyncService();
                toast(AppLocale.tr("正在开启互传并搜索附近设备…", "Starting Peer Sync and scanning…"));
            }
        });
    }

    private boolean startSyncService() {
        try {
            startForegroundService(new Intent(this, PeerSyncService.class).setAction(PeerSyncService.ACTION_START));
            return true;
        } catch (RuntimeException error) {
            toast(AppLocale.tr("系统限制后台互传服务，请稍后重试", "Background sync service blocked by system; try again later"));
            return false;
        }
    }

    private void stopSyncService() {
        startService(new Intent(this, PeerSyncService.class).setAction(PeerSyncService.ACTION_STOP));
    }

    private void runWhenServiceReady(Runnable onReady, Consumer<String> onFailed) {
        if (isDestroyed() || isFinishing()) {
            return;
        }
        if (service != null && service.isRunning()) {
            onReady.run();
            return;
        }
        if (PairingService.isActiveService() || PairingService.isTransferInProgress()) {
            if (onFailed != null) {
                onFailed.accept(AppLocale.tr(
                        "官方 App 配对正在使用，请先在页面顶部切换到 Mirage 互传",
                        "Official app pairing is active; switch to Mirage Peer Sync at the top first"));
            }
            return;
        }
        cancelPendingReady();
        pendingReadyAction = onReady;
        pendingReadyFailure = onFailed;
        if (!bound) {
            bound = bindService(new Intent(this, PeerSyncService.class), connection, Context.BIND_AUTO_CREATE);
        }
        try {
            startForegroundService(new Intent(this, PeerSyncService.class).setAction(PeerSyncService.ACTION_START));
        } catch (RuntimeException error) {
            cancelPendingReady();
            if (onFailed != null) {
                onFailed.accept(AppLocale.tr(
                        "系统限制后台互传服务，请回到前台后重试",
                        "Background sync service blocked by system; return to the app and retry"));
            }
            return;
        }
        pendingReadyTimeout = () -> {
            Consumer<String> failure = pendingReadyFailure;
            cancelPendingReady();
            if (!isDestroyed() && !isFinishing() && failure != null) {
                String startErr = service != null ? service.lastStartError() : "";
                failure.accept(!startErr.isEmpty()
                        ? startErr
                        : AppLocale.tr("互传服务启动超时，请重试", "Peer Sync service timed out starting; please retry"));
            }
        };
        mainHandler.postDelayed(pendingReadyTimeout, SERVICE_READY_TIMEOUT_MS);
    }

    private void checkPendingServiceReady() {
        if (pendingReadyAction == null) {
            return;
        }
        if (service != null && service.isRunning()) {
            Runnable action = pendingReadyAction;
            cancelPendingReady();
            if (!isDestroyed() && !isFinishing()) {
                action.run();
            }
            return;
        }
        if (service != null && !service.lastStartError().isEmpty()) {
            Consumer<String> failure = pendingReadyFailure;
            String err = service.lastStartError();
            cancelPendingReady();
            if (!isDestroyed() && !isFinishing() && failure != null) {
                failure.accept(err);
            }
        }
    }

    private void cancelPendingReady() {
        if (pendingReadyTimeout != null) {
            mainHandler.removeCallbacks(pendingReadyTimeout);
            pendingReadyTimeout = null;
        }
        pendingReadyAction = null;
        pendingReadyFailure = null;
    }

    private void showAddDeviceMenu() {
        if (auxDialog != null && auxDialog.isShowing()) {
            return;
        }
        String[] options = new String[]{
                AppLocale.tr("扫描二维码", "Scan QR Code"),
                AppLocale.tr("输入配对码", "Enter Pairing PIN"),
                AppLocale.tr("手动输入 IP", "Enter IP Manually")
        };
        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.tr("添加设备", "Add Device"))
                .items(options, which -> {
                    if (which == 0) {
                        ensurePeerServiceAllowed(this::launchQrScanner);
                    } else if (which == 1) {
                        ensurePeerServiceAllowed(this::openEnterPinFlow);
                    } else if (which == 2) {
                        ensurePeerServiceAllowed(() -> openManualConnectDialog(null));
                    }
                })
                .negative(AppLocale.tr("取消", "Cancel"), null);
        auxDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (auxDialog == dialog) {
                auxDialog = null;
            }
        });
        dialog.show();
    }

    private void openEnterPinFlow() {
        List<SyncNsdDiscovery.DiscoveredPeer> unpaired = unpairedDiscoveredPeers();
        if (unpaired.size() == 1) {
            openPinPromptForPeer(unpaired.get(0));
            return;
        }
        if (unpaired.size() > 1) {
            String[] labels = new String[unpaired.size() + 1];
            for (int i = 0; i < unpaired.size(); i++) {
                SyncNsdDiscovery.DiscoveredPeer peer = unpaired.get(i);
                labels[i] = peer.name() + " · " + platformLabel(peer.platform());
            }
            labels[unpaired.size()] = AppLocale.tr("其他设备（手动输入 IP）…", "Other Device (Manual IP)…");
            new MiuixDialog(this)
                    .title(AppLocale.tr("选择要配对的设备", "Select Device to Pair"))
                    .items(labels, index -> {
                        if (index < unpaired.size()) {
                            openPinPromptForPeer(unpaired.get(index));
                        } else {
                            openManualConnectDialog(null);
                        }
                    })
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .show();
            return;
        }
        openManualConnectDialog(AppLocale.tr(
                "未自动发现附近待配对设备，请输入对方设备的局域网 IP（默认端口 7895）和 6 位配对码：",
                "No nearby unpaired devices were discovered automatically. "
                        + "Enter the device's LAN IP (default port 7895) and 6-digit PIN:"));
    }

    private List<SyncNsdDiscovery.DiscoveredPeer> unpairedDiscoveredPeers() {
        PeerSyncService svc = service;
        if (svc == null || !svc.isRunning()) {
            return List.of();
        }
        Set<String> trustedIds = new LinkedHashSet<>();
        for (SyncTrustStore.TrustedPeer tp : svc.trustedPeers()) {
            if (!tp.deviceId().isEmpty()) {
                trustedIds.add(tp.deviceId());
            }
        }
        List<SyncNsdDiscovery.DiscoveredPeer> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (SyncNsdDiscovery.DiscoveredPeer peer : svc.discoveredPeers()) {
            if (!peer.deviceId().isEmpty() && trustedIds.contains(peer.deviceId())) {
                continue;
            }
            String key = !peer.deviceId().isEmpty() ? peer.deviceId() : (peer.host() + ":" + peer.port());
            if (seen.add(key)) {
                result.add(peer);
            }
        }
        result.sort(Comparator.comparing(SyncNsdDiscovery.DiscoveredPeer::name, String.CASE_INSENSITIVE_ORDER));
        return result;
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
        if (uri == null || uri.isEmpty()) {
            return;
        }
        pendingScannedQrUri = null;
        ensurePeerServiceAllowed(() -> {
            requestNotificationPermissionIfNeeded();
            toast(AppLocale.tr("正在配对…", "Pairing via QR…"));
            runWhenServiceReady(() -> {
                PeerSyncService svc = service;
                if (svc == null) {
                    return;
                }
                svc.pairWithQrUriDetailed(uri, (peer, err) -> {
                    if (isDestroyed() || isFinishing()) {
                        return;
                    }
                    if (err != null) {
                        toast(AppLocale.tr("扫码配对失败：", "QR pairing failed: ") + err);
                        return;
                    }
                    toast(AppLocale.tr("扫码配对成功", "Paired via QR"));
                });
            }, err -> toast(AppLocale.tr("扫码配对失败：", "QR pairing failed: ") + err));
        });
    }

    private void renderState() {
        if (isDestroyed()) {
            return;
        }
        boolean officialActive = PairingService.isActiveService() || PairingService.isTransferInProgress();
        if (officialActive) {
            conflictBanner.setVisibility(View.VISIBLE);
            setTextIfChanged(conflictTextView, PairingService.isTransferInProgress()
                    ? AppLocale.tr(
                            "官方 App 正在传输壁纸 · 切换将中断当前传输",
                            "Official app transfer in progress · Switching will stop it")
                    : AppLocale.tr(
                            "官方 App 配对正在使用",
                            "Official app pairing is currently active"));
        } else {
            conflictBanner.setVisibility(View.GONE);
        }

        PeerSyncService svc = service;
        boolean running = svc != null && svc.isRunning();
        SyncIdentityStore fallbackStore = svc == null ? new SyncIdentityStore(this) : null;

        serviceToggle.setChecked(running);
        if (running) {
            String ips = svc.localAddressesText();
            serviceToggle.setSummary(ips.isEmpty()
                    ? AppLocale.tr("运行中 · 未检测到 Wi-Fi 连接", "Running · No Wi-Fi connection detected")
                    : AppLocale.tr("运行中 · 同 Wi-Fi 设备可发现本机", "Running · Discoverable on the same Wi-Fi"));
        } else {
            serviceToggle.setSummary(AppLocale.tr(
                    "已关闭 · 开启后可自动发现附近设备并接收壁纸",
                    "Off · Turn on to discover nearby devices and receive wallpapers"));
        }
        autoStartToggle.setChecked(PeerSyncService.isAutoStartEnabled(this));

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

        List<SyncTrustStore.TrustedPeer> trusted = svc != null ? svc.trustedPeers() : fallbackStore.list();
        List<SyncNsdDiscovery.DiscoveredPeer> discovered = running ? svc.discoveredPeers() : List.of();
        List<SyncNsdDiscovery.DiscoveredPeer> onlineTrusted = running ? svc.onlineTrustedPeers() : List.of();
        renderUnifiedDevices(trusted, discovered, onlineTrusted, running);
    }

    private void renderUnifiedDevices(
            List<SyncTrustStore.TrustedPeer> trusted,
            List<SyncNsdDiscovery.DiscoveredPeer> discovered,
            List<SyncNsdDiscovery.DiscoveredPeer> onlineTrusted,
            boolean running) {
        Map<String, SyncTrustStore.TrustedPeer> trustedById = new HashMap<>();
        for (SyncTrustStore.TrustedPeer tp : trusted) {
            if (!tp.deviceId().isEmpty()) {
                trustedById.put(tp.deviceId(), tp);
            }
        }
        Map<String, SyncNsdDiscovery.DiscoveredPeer> onlineById = new HashMap<>();
        for (SyncNsdDiscovery.DiscoveredPeer dp : onlineTrusted) {
            if (!dp.deviceId().isEmpty()) {
                onlineById.put(dp.deviceId(), dp);
            }
        }

        List<DeviceEntry> onlineEntries = new ArrayList<>();
        List<DeviceEntry> offlineEntries = new ArrayList<>();
        Set<String> onlineTrustedEndpoints = new LinkedHashSet<>();
        for (SyncTrustStore.TrustedPeer tp : trusted) {
            SyncNsdDiscovery.DiscoveredPeer online = onlineById.get(tp.deviceId());
            boolean isOnline = online != null && !online.host().isEmpty() && online.port() > 0;
            String host = isOnline ? online.host() : tp.lastHost();
            int port = isOnline ? online.port() : tp.lastPort();
            if (isOnline) {
                onlineTrustedEndpoints.add(host + ":" + port);
            }
            String name = (isOnline && !online.name().isEmpty()) ? online.name() : tp.deviceName();
            String platform = (isOnline && !online.platform().isEmpty()) ? online.platform() : tp.platform();
            List<String> caps = (isOnline && !online.capabilities().isEmpty())
                    ? online.capabilities() : tp.capabilities();
            DeviceEntry entry = new DeviceEntry(
                    "trusted:" + tp.deviceId(),
                    name,
                    deviceSummary(platform, caps),
                    isOnline ? AppLocale.tr("在线", "Online") : AppLocale.tr("离线", "Offline"),
                    true,
                    tp,
                    online);
            if (isOnline) {
                onlineEntries.add(entry);
            } else {
                offlineEntries.add(entry);
            }
        }

        List<DeviceEntry> unpairedEntries = new ArrayList<>();
        Set<String> seenUnpaired = new LinkedHashSet<>();
        for (SyncNsdDiscovery.DiscoveredPeer dp : discovered) {
            if (!dp.deviceId().isEmpty() && trustedById.containsKey(dp.deviceId())) {
                continue;
            }
            if (dp.deviceId().isEmpty() && onlineTrustedEndpoints.contains(dp.host() + ":" + dp.port())) {
                continue;
            }
            String key = !dp.deviceId().isEmpty()
                    ? "unpaired:" + dp.deviceId()
                    : "unpaired:" + dp.host() + ":" + dp.port();
            if (!seenUnpaired.add(key)) {
                continue;
            }
            unpairedEntries.add(new DeviceEntry(
                    key,
                    dp.name(),
                    deviceSummary(dp.platform(), dp.capabilities()),
                    AppLocale.tr("未配对", "Unpaired"),
                    false,
                    null,
                    dp));
        }

        Comparator<DeviceEntry> byName = Comparator
                .comparing(DeviceEntry::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(DeviceEntry::key);
        onlineEntries.sort(byName);
        unpairedEntries.sort(byName);
        offlineEntries.sort(byName);

        List<DeviceEntry> merged = new ArrayList<>(
                onlineEntries.size() + unpairedEntries.size() + offlineEntries.size());
        merged.addAll(onlineEntries);
        merged.addAll(unpairedEntries);
        merged.addAll(offlineEntries);

        if (merged.equals(renderedDevices) && Boolean.valueOf(running).equals(renderedDevicesRunning)) {
            return;
        }
        renderedDevices = merged;
        renderedDevicesRunning = running;

        devicesListContainer.removeAllViews();
        if (merged.isEmpty()) {
            TextView empty = text(
                    devicesListContainer,
                    running
                            ? AppLocale.tr(
                                    "正在搜索同一 Wi-Fi 下的 Mirage 设备…",
                                    "Searching for Mirage devices on this Wi-Fi…")
                            : AppLocale.tr(
                                    "暂无设备。开启上方开关以自动发现附近设备，或点击下方「添加设备…」。",
                                    "No devices yet. Turn on discovery above or tap \"Add Device…\" below."),
                    MirageType.FOOTNOTE);
            empty.setTextColor(getColor(R.color.mirage_muted));
            return;
        }

        for (int i = 0; i < merged.size(); i++) {
            if (i > 0) {
                settingsDivider(devicesListContainer);
            }
            DeviceEntry entry = merged.get(i);
            MiuixSettingRow row = new MiuixSettingRow(
                    this,
                    entry.name(),
                    () -> onDeviceClicked(entry));
            row.setSummary(entry.summary());
            row.setRightText(entry.statusLabel());
            devicesListContainer.addView(row, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        }
    }

    private void onDeviceClicked(DeviceEntry entry) {
        if (!entry.trusted()) {
            if (entry.discoveredPeer() != null) {
                ensurePeerServiceAllowed(() -> openPinPromptForPeer(entry.discoveredPeer()));
            }
            return;
        }
        showTrustedDeviceActions(entry);
    }

    private void showTrustedDeviceActions(DeviceEntry entry) {
        if (entry.trustedPeer() == null) {
            return;
        }
        new MiuixDialog(this)
                .title(entry.name())
                .message(entry.statusLabel() + (entry.summary().isEmpty() ? "" : " · " + entry.summary()))
                .destructive(AppLocale.tr("忘记设备", "Forget Device"), () -> confirmForgetPeer(entry.trustedPeer()))
                .negative(AppLocale.tr("关闭", "Close"), null)
                .show();
    }

    private void openPinPromptForPeer(SyncNsdDiscovery.DiscoveredPeer peer) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.XS));

        MiuixInput pinInput = new MiuixInput(this, AppLocale.tr("6 位配对码", "6-digit PIN"), InputType.TYPE_CLASS_NUMBER);
        pinInput.setMaxLength(6);
        pinInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        content.addView(pinInput, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        TextView statusView = new TextView(this);
        statusView.setText(AppLocale.tr("正在配对…", "Pairing…"));
        statusView.setTextSize(MirageType.FOOTNOTE);
        statusView.setTextColor(getColor(R.color.mirage_muted));
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.XS));
        statusView.setVisibility(View.GONE);
        content.addView(statusView, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        String actionLabel = AppLocale.tr("配对", "Pair");
        boolean[] pairingInFlight = {false};

        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.trf("与 %s 配对", "Pair with %s", peer.name()))
                .message(AppLocale.tr("请输入对方设备上显示的 6 位一次性配对码：", "Enter the 6-digit PIN shown on the target device:"))
                .content(content)
                .negative(AppLocale.tr("取消", "Cancel"), null);
        dialog.setPositiveEnabled(false);

        Runnable submitAction = () -> {
            if (pairingInFlight[0]) {
                return;
            }
            String pin = pinInput.getText().trim();
            if (pin.length() != 6) {
                pinInput.setError(AppLocale.tr("请输入 6 位数字配对码", "Please enter the 6-digit PIN"));
                return;
            }
            if (PairingService.isActiveService() || PairingService.isTransferInProgress()) {
                pinInput.setError(AppLocale.tr(
                        "官方 App 配对正在使用，请先在页面顶部切换到 Mirage 互传",
                        "Official app pairing is active; switch to Mirage Peer Sync at the top first"));
                return;
            }
            requestNotificationPermissionIfNeeded();
            pairingInFlight[0] = true;
            pinInput.setError(null);
            pinInput.setEnabled(false);
            dialog.setPositiveEnabled(false);
            dialog.setNegativeEnabled(false);
            dialog.setCancelable(false);
            statusView.setText(AppLocale.tr("正在配对…", "Pairing…"));
            statusView.setVisibility(View.VISIBLE);

            Consumer<String> onFailure = err -> {
                if (isDestroyed() || isFinishing() || !dialog.isShowing()) {
                    return;
                }
                pairingInFlight[0] = false;
                statusView.setVisibility(View.GONE);
                pinInput.setEnabled(true);
                dialog.setCancelable(true);
                dialog.setNegativeEnabled(true);
                dialog.setPositiveEnabled(pinInput.getText().trim().length() == 6);
                pinInput.setError(err != null && !err.isEmpty()
                        ? err
                        : AppLocale.tr("配对失败，请重试", "Pairing failed; please retry"));
            };

            runWhenServiceReady(() -> {
                if (isDestroyed() || isFinishing() || !dialog.isShowing()) {
                    return;
                }
                PeerSyncService svc = service;
                if (svc == null) {
                    onFailure.accept(AppLocale.tr("互传服务未就绪，请重试", "Peer Sync service is not ready"));
                    return;
                }
                svc.pairWithPinDetailed(peer.host(), peer.port(), pin, outcome -> {
                    if (isDestroyed() || isFinishing() || !dialog.isShowing()) {
                        return;
                    }
                    if (outcome.error() != null) {
                        onFailure.accept(outcome.error());
                        return;
                    }
                    pairingInFlight[0] = false;
                    dialog.dismiss();
                    toast(AppLocale.tr("配对成功", "Paired successfully"));
                });
            }, onFailure);
        };

        pinInput.setTextChanged(() -> {
            if (!pairingInFlight[0]) {
                dialog.setPositiveEnabled(pinInput.getText().trim().length() == 6);
            }
        });
        pinInput.setAction(submitAction);
        dialog.submit(actionLabel, submitAction);
        dialog.show();
    }

    private void openManualConnectDialog(String customMessage) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.XS));

        MiuixInput hostInput = new MiuixInput(
                this,
                AppLocale.tr("主机 IP 或 IP:端口", "Host IP or IP:Port"),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hostInput.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        content.addView(hostInput, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        TextView pinLabel = new TextView(this);
        pinLabel.setText(AppLocale.tr("6 位配对码", "6-digit PIN"));
        pinLabel.setTextSize(MirageType.FOOTNOTE);
        pinLabel.setTextColor(getColor(R.color.mirage_muted));
        pinLabel.setPadding(dp(MirageSpace.XS), dp(MirageSpace.M), dp(MirageSpace.XS), dp(MirageSpace.XS));
        content.addView(pinLabel, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        MiuixInput pinInput = new MiuixInput(this, AppLocale.tr("6 位配对码", "6-digit PIN"), InputType.TYPE_CLASS_NUMBER);
        pinInput.setMaxLength(6);
        pinInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        content.addView(pinInput, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        TextView statusView = new TextView(this);
        statusView.setText(AppLocale.tr("正在配对…", "Pairing…"));
        statusView.setTextSize(MirageType.FOOTNOTE);
        statusView.setTextColor(getColor(R.color.mirage_muted));
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.S), dp(MirageSpace.XS));
        statusView.setVisibility(View.GONE);
        content.addView(statusView, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        String actionLabel = AppLocale.tr("配对", "Pair");
        boolean[] pairingInFlight = {false};

        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.tr("手动输入 IP 与配对码", "Manual IP & PIN"))
                .message(customMessage != null ? customMessage : AppLocale.tr(
                        "输入对方设备的局域网 IP（默认端口 7895）和 6 位一次性配对码：",
                        "Enter target LAN IP (default port 7895) and its 6-digit PIN:"))
                .content(content)
                .negative(AppLocale.tr("取消", "Cancel"), null);
        dialog.setPositiveEnabled(false);

        Runnable submitAction = () -> {
            if (pairingInFlight[0]) {
                return;
            }
            hostInput.setError(null);
            pinInput.setError(null);

            ParsedHostPort parsed = parseHostAndPort(hostInput.getText());
            String pin = pinInput.getText().trim();
            boolean valid = true;
            if (parsed.error() != null) {
                hostInput.setError(parsed.error());
                valid = false;
            }
            if (pin.length() != 6) {
                pinInput.setError(AppLocale.tr("请输入 6 位数字配对码", "Please enter the 6-digit PIN"));
                valid = false;
            }
            if (!valid) {
                return;
            }
            if (PairingService.isActiveService() || PairingService.isTransferInProgress()) {
                pinInput.setError(AppLocale.tr(
                        "官方 App 配对正在使用，请先在页面顶部切换到 Mirage 互传",
                        "Official app pairing is active; switch to Mirage Peer Sync at the top first"));
                return;
            }

            requestNotificationPermissionIfNeeded();
            pairingInFlight[0] = true;
            hostInput.setEnabled(false);
            pinInput.setEnabled(false);
            dialog.setPositiveEnabled(false);
            dialog.setNegativeEnabled(false);
            dialog.setCancelable(false);
            statusView.setText(AppLocale.tr("正在配对…", "Pairing…"));
            statusView.setVisibility(View.VISIBLE);

            Runnable restoreInputs = () -> {
                pairingInFlight[0] = false;
                statusView.setVisibility(View.GONE);
                hostInput.setEnabled(true);
                pinInput.setEnabled(true);
                dialog.setCancelable(true);
                dialog.setNegativeEnabled(true);
                dialog.setPositiveEnabled(pinInput.getText().trim().length() == 6);
            };

            Consumer<String> onStartFailure = err -> {
                if (isDestroyed() || isFinishing() || !dialog.isShowing()) {
                    return;
                }
                restoreInputs.run();
                pinInput.setError(err != null && !err.isEmpty()
                        ? err
                        : AppLocale.tr("互传服务启动失败，请重试", "Failed to start Peer Sync; please retry"));
            };

            runWhenServiceReady(() -> {
                if (isDestroyed() || isFinishing() || !dialog.isShowing()) {
                    return;
                }
                PeerSyncService svc = service;
                if (svc == null) {
                    onStartFailure.accept(AppLocale.tr("互传服务未就绪，请重试", "Peer Sync service is not ready"));
                    return;
                }
                svc.pairWithPinDetailed(parsed.host(), parsed.port(), pin, outcome -> {
                    if (isDestroyed() || isFinishing() || !dialog.isShowing()) {
                        return;
                    }
                    if (outcome.error() != null) {
                        restoreInputs.run();
                        if (outcome.hostError()) {
                            hostInput.setError(outcome.error());
                        } else {
                            pinInput.setError(outcome.error());
                        }
                        return;
                    }
                    pairingInFlight[0] = false;
                    dialog.dismiss();
                    toast(AppLocale.tr("配对成功", "Paired successfully"));
                });
            }, onStartFailure);
        };

        hostInput.setAction(pinInput::focusInput);
        pinInput.setTextChanged(() -> {
            if (!pairingInFlight[0]) {
                dialog.setPositiveEnabled(pinInput.getText().trim().length() == 6);
            }
        });
        pinInput.setAction(submitAction);
        dialog.submit(actionLabel, submitAction);
        dialog.show();
    }

    private static ParsedHostPort parseHostAndPort(String rawInput) {
        String raw = rawInput == null ? "" : rawInput.trim();
        if (raw.isEmpty()) {
            return new ParsedHostPort("", 0, AppLocale.tr("请输入对方设备的 IP 地址", "Enter the target device's IP address"));
        }
        for (int i = 0; i < raw.length(); i++) {
            if (Character.isWhitespace(raw.charAt(i))) {
                return new ParsedHostPort("", 0, AppLocale.tr("IP 地址不能包含空格", "IP address cannot contain spaces"));
            }
        }
        String host = raw;
        int port = SyncProtocol.DEFAULT_PORT;
        if (raw.startsWith("[")) {
            int close = raw.indexOf(']');
            if (close <= 1) {
                return new ParsedHostPort("", 0, AppLocale.tr("请输入有效的 IP 或 IP:端口", "Enter a valid IP or IP:Port"));
            }
            host = raw.substring(1, close).trim();
            String rest = raw.substring(close + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":") || rest.length() == 1) {
                    return new ParsedHostPort("", 0, AppLocale.tr("请输入有效的 IP 或 IP:端口", "Enter a valid IP or IP:Port"));
                }
                port = parsePort(rest.substring(1));
                if (port < 0) {
                    return new ParsedHostPort(
                            "", 0, AppLocale.tr("端口号须在 1–65535 之间", "Port must be between 1 and 65535"));
                }
            }
        } else {
            int firstColon = raw.indexOf(':');
            int lastColon = raw.lastIndexOf(':');
            if (firstColon >= 0) {
                if (firstColon != lastColon || firstColon == 0 || firstColon == raw.length() - 1) {
                    return new ParsedHostPort("", 0, AppLocale.tr("请输入有效的 IP 或 IP:端口", "Enter a valid IP or IP:Port"));
                }
                host = raw.substring(0, firstColon).trim();
                port = parsePort(raw.substring(firstColon + 1));
                if (port < 0) {
                    return new ParsedHostPort(
                            "", 0, AppLocale.tr("端口号须在 1–65535 之间", "Port must be between 1 and 65535"));
                }
            }
        }
        if (host.isEmpty()) {
            return new ParsedHostPort("", 0, AppLocale.tr("请输入有效的 IP 或 IP:端口", "Enter a valid IP or IP:Port"));
        }
        return new ParsedHostPort(host, port, null);
    }

    private static int parsePort(String rawPort) {
        try {
            int parsed = Integer.parseInt(rawPort.trim());
            return (parsed >= 1 && parsed <= 65535) ? parsed : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private void showHelp() {
        if (auxDialog != null && auxDialog.isShowing()) {
            return;
        }
        String zh = "1. 确保两台设备连接同一 Wi-Fi，并开启「允许附近设备发现本机」。\n"
                + "2. 点击列表中未配对设备，或点击「添加设备…」扫描对方二维码、输入 6 位配对码或手动输入 IP。\n"
                + "3. 配对成功后，可在「已下载」列表或 macOS 端 Mirage Wallpaper "
                + "直接互传原版视频、场景与网页壁纸。\n\n"
                + "若未自动发现设备，可点击右上角刷新图标，或在对方「互传诊断」中查看 IP 后手动输入配对。";
        String en = "1. Keep both devices on the same Wi-Fi and turn on \"Allow nearby devices to find this device\".\n"
                + "2. Tap an unpaired device in the list, or tap \"Add Device…\" to scan a QR code, "
                + "enter a 6-digit PIN, or enter an IP manually.\n"
                + "3. Once paired, send original video, scene, or web wallpapers "
                + "from Downloaded Wallpapers or macOS Mirage Wallpaper.\n\n"
                + "If auto-discovery misses a device, tap the refresh icon in the header "
                + "or check the IP in Sync Diagnostics and pair manually.";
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
            if (auxDialog == dialog) {
                auxDialog = null;
            }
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
        if (auxDialog != null && auxDialog.isShowing()) {
            return;
        }
        ScrollView scroll = new ScrollView(this);
        TextView record = new TextView(this);
        record.setText(diagnostics());
        record.setTextSize(MirageType.FOOTNOTE);
        record.setTextIsSelectable(true);
        record.setTypeface(Typeface.MONOSPACE);
        record.setPadding(dp(MirageSpace.L), dp(MirageSpace.S), dp(MirageSpace.L), dp(MirageSpace.S));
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
            if (auxDialog == dialog) {
                auxDialog = null;
            }
        });
        dialog.show();
    }

    private void confirmForgetPeer(SyncTrustStore.TrustedPeer peer) {
        new MiuixDialog(this)
                .title(AppLocale.tr("忘记设备？", "Forget device?"))
                .message(AppLocale.trf(
                        "确定要忘记「%s」吗？之后再次互传需要重新配对。",
                        "Forget \"%s\"? Future transfers will require pairing again.",
                        peer.deviceName()))
                .destructive(AppLocale.tr("忘记设备", "Forget Device"), () -> {
                    if (service != null) {
                        service.forgetPeer(peer.deviceId(), err -> {
                            if (isDestroyed()) {
                                return;
                            }
                            if (err != null) {
                                toast(err);
                            } else {
                                toast(AppLocale.tr("已忘记设备", "Device forgotten"));
                                renderState();
                            }
                        });
                    } else {
                        try {
                            new SyncIdentityStore(this).remove(peer.deviceId());
                            toast(AppLocale.tr("已忘记设备", "Device forgotten"));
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

    private static String deviceSummary(String platform, List<String> caps) {
        String platformText = platformLabel(platform);
        String capsText = capsSummary(caps);
        if ("-".equals(capsText)) {
            return platformText;
        }
        return platformText + " · " + capsText;
    }

    private static String platformLabel(String rawPlatform) {
        if (rawPlatform == null || rawPlatform.trim().isEmpty()) {
            return "Mirage";
        }
        String lower = rawPlatform.trim().toLowerCase(Locale.ROOT);
        if ("macos".equals(lower) || "darwin".equals(lower)) {
            return "macOS";
        }
        if ("android".equals(lower)) {
            return "Android";
        }
        if ("windows".equals(lower)) {
            return "Windows";
        }
        if ("linux".equals(lower)) {
            return "Linux";
        }
        return rawPlatform.trim();
    }

    private static String capsSummary(List<String> caps) {
        if (caps == null || caps.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        if (caps.contains(SyncProtocol.CAP_RAW_VIDEO)) {
            sb.append(AppLocale.tr("视频", "Video"));
        }
        if (caps.contains(SyncProtocol.CAP_RAW_SCENE)) {
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(AppLocale.tr("场景", "Scene"));
        }
        if (caps.contains(SyncProtocol.CAP_RAW_WEB)) {
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(AppLocale.tr("网页", "Web"));
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }

    @Override
    protected void onDestroy() {
        if (auxDialog != null) {
            auxDialog.dismiss();
            auxDialog = null;
        }
        super.onDestroy();
    }
}
