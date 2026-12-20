package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import cn.mirage.mobilehelper.protocol.PairingServer;

/** Dedicated screen for official Wallpaper Engine Wi-Fi pairing, paired devices, and diagnostics. */
public final class OfficialTransferActivity extends SimpleScreen {
    private static final String OFFICIAL = "io.wallpaperengine.weclient";

    private IdentityStore identityStore;
    private PairingService service;
    private LinearLayout conflictBanner;
    private TextView conflictText;
    private TextView pin;
    private TextView pinHint;
    private TextView network;
    private LinearLayout deviceRows;
    private MiuixDialog auxDialog;
    private List<DeviceRow> shownDevices;
    private List<String> shownDeviceIds;
    private final Map<String, DeviceRowHolder> deviceHolders = new HashMap<>();
    private MiuixButton start;
    private MiuixButton stop;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }
    @Override boolean observesPairing() { return true; }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        header(AppLocale.tr("发送到官方 App", "Send to Official App"));
        styleSettingsPage();
        identityStore = new IdentityStore(this);

        conflictBanner = settingsGroup(null);
        conflictBanner.setBackground(ripple(getColor(R.color.mirage_info), 0, MirageSpace.RADIUS_CARD, 0));
        conflictText = text(conflictBanner, "", MirageType.SUBHEAD);
        MiuixButton conflictSwitch = button(
                conflictBanner,
                AppLocale.tr("切换到官方 App 配对", "Switch to Official App Pairing"),
                view -> onConflictSwitchClicked());
        stylePrimary(conflictSwitch);
        conflictBanner.setVisibility(View.GONE);

        LinearLayout pairing = settingsGroup(AppLocale.tr("Wi-Fi 配对", "Wi-Fi Pairing"));
        pin = text(pairing, "", MirageType.DISPLAY);
        pin.setTextColor(getColor(R.color.mirage_accent));
        pin.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pin.setTextIsSelectable(true);
        pin.setVisibility(View.GONE);
        pinHint = text(pairing, "", MirageType.FOOTNOTE);
        pinHint.setVisibility(View.GONE);
        network = text(pairing, "", MirageType.FOOTNOTE);
        network.setVisibility(View.GONE);
        start = button(pairing, AppLocale.tr("开始 Wi-Fi 配对", "Start Wi-Fi Pairing"), view -> begin());
        stop = button(pairing, AppLocale.tr("停止配对服务", "Stop Pairing"), view -> {
            if (service != null) {
                service.stopPairing();
            }
        });
        stop.setVisibility(View.GONE);
        settingsDivider(pairing);
        settingsRow(pairing, AppLocale.tr("打开官方 App", "Open Official App"), this::openOfficial);

        LinearLayout devicesGroup = settingsGroup(AppLocale.tr("配对设备", "Paired Devices"));
        deviceRows = new LinearLayout(this);
        deviceRows.setOrientation(LinearLayout.VERTICAL);
        devicesGroup.addView(deviceRows, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        LinearLayout help = settingsGroup(AppLocale.tr("帮助与诊断", "Help & Diagnostics"));
        settingsRow(help, AppLocale.tr("配对帮助", "Pairing Guide"), this::showHelp)
                .setSummary(AppLocale.tr("查看 Wi-Fi 配对与同机传输步骤", "Steps for Wi-Fi pairing and same-device transfer"));
        settingsRow(help, AppLocale.tr("配对诊断", "Pairing Diagnostics"), this::showDiagnostics)
                .setSummary(AppLocale.tr("查看连接状态与配对日志", "View connection state and pairing logs"));

        render();
    }

    @Override protected void onResume() {
        super.onResume();
        render();
    }

    @Override void onPairingChanged(PairingService service) {
        this.service = service;
        render();
    }

    private Map<String, String> currentTargets() {
        return service != null ? service.targets() : identityStore.targets();
    }

    private void startPairingService(Intent intent) {
        try {
            startForegroundService(intent);
        } catch (RuntimeException error) {
            toast(AppLocale.tr("系统限制后台服务，请稍后重试", "Background service blocked by system; try again later"));
        }
    }

    private void onConflictSwitchClicked() {
        if (PeerSyncService.isTransferInProgress()) {
            confirmStopPeerTransferAndRun(this::startOfficialPairing);
            return;
        }
        PeerSyncService.stopIfRunning();
        startOfficialPairing();
        render();
    }

    private void ensureOfficialServiceAllowed(Runnable afterAllowed) {
        if (!PeerSyncService.isActiveService() && !PeerSyncService.isTransferInProgress()) {
            afterAllowed.run();
            return;
        }
        if (PeerSyncService.isTransferInProgress()) {
            confirmStopPeerTransferAndRun(afterAllowed);
            return;
        }
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("切换到官方 App 配对？", "Switch to Official App Pairing?"))
                .message(AppLocale.tr(
                        "Mirage 互传正在运行，切换到官方 App 配对将先停止 Mirage 互传。",
                        "Mirage Peer Sync is currently active. Switching will stop it first."))
                .positive(AppLocale.tr("切换到官方 App 配对", "Switch to Official App Pairing"), () -> {
                    PeerSyncService.stopIfRunning();
                    afterAllowed.run();
                })
                .negative(AppLocale.tr("取消", "Cancel"), null));
    }

    private void confirmStopPeerTransferAndRun(Runnable afterStopped) {
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("中断 Mirage 互传？", "Stop Mirage Peer Sync transfer?"))
                .message(AppLocale.tr(
                        "当前正在通过 Mirage 互传壁纸，切换到官方 App 配对将中断本次传输。",
                        "A Mirage Peer Sync transfer is active. Switching to official app pairing will stop it."))
                .destructive(AppLocale.tr("中断并切换", "Stop & Switch"), () -> {
                    PeerSyncService.stopIfRunning();
                    afterStopped.run();
                })
                .negative(AppLocale.tr("取消", "Cancel"), null));
    }

    private void startOfficialPairing() {
        notifications();
        startPairingService(new Intent(this, PairingService.class).setAction(PairingService.START));
    }

    private void begin() {
        ensureOfficialServiceAllowed(this::startOfficialPairing);
    }

    private void openOfficial() {
        Intent intent = getPackageManager().getLaunchIntentForPackage(OFFICIAL);
        if (intent == null) {
            Toast.makeText(this,
                    AppLocale.tr("请先安装官方 Wallpaper Engine App", "Install the official Wallpaper Engine app first"),
                    Toast.LENGTH_LONG).show();
            return;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this,
                    AppLocale.tr("无法打开官方 Wallpaper Engine App", "Unable to open official Wallpaper Engine app"),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void render() {
        if (isDestroyed()) {
            return;
        }
        boolean peerActive = PeerSyncService.isActiveService() || PeerSyncService.isTransferInProgress();
        if (peerActive) {
            conflictBanner.setVisibility(View.VISIBLE);
            SimpleScreen.setTextIfChanged(conflictText, PeerSyncService.isTransferInProgress()
                    ? AppLocale.tr(
                            "Mirage 互传正在传输壁纸 · 切换将中断当前传输",
                            "Mirage Peer Sync transfer in progress · Switching will stop it")
                    : AppLocale.tr(
                            "Mirage 互传正在使用",
                            "Mirage Peer Sync is currently active"));
        } else {
            conflictBanner.setVisibility(View.GONE);
        }

        PairingServer current = service == null ? null : service.server();
        boolean running = current != null && current.isRunning();
        boolean pairing = running && current.isPairingOpen();
        pin.setVisibility(pairing ? View.VISIBLE : View.GONE);
        pinHint.setVisibility(pairing ? View.VISIBLE : View.GONE);
        if (pairing) {
            SimpleScreen.setTextIfChanged(pin, current.pin());
            SimpleScreen.setTextIfChanged(
                    pinHint,
                    AppLocale.tr(
                    "在官方 App 中输入此 PIN · 有效期 10 分钟", "Enter this PIN in the official app · Valid for 10 min"));
        }
        start.setText(
                running ? AppLocale.tr("生成新 PIN", "Generate New PIN")
                : AppLocale.tr("开始 Wi-Fi 配对", "Start Wi-Fi Pairing"));
        stop.setVisibility(running ? View.VISIBLE : View.GONE);
        network.setVisibility(running ? View.VISIBLE : View.GONE);
        if (running) {
            SimpleScreen.setTextIfChanged(network, "Wi-Fi · " + service.addresses());
        }

        Map<String, String> targets = currentTargets();
        renderDevices(targets, running ? current.devices() : List.of());
    }

    private record DeviceRow(String id, String name, String detail, boolean online) {}

    private static final class DeviceRowHolder {
        final TextView name;
        final TextView detail;
        final MiuixButton forget;
        DeviceRow current;

        DeviceRowHolder(TextView name, TextView detail, MiuixButton forget, DeviceRow current) {
            this.name = name;
            this.detail = detail;
            this.forget = forget;
            this.current = current;
        }
    }

    private void renderDevices(Map<String, String> targets, List<PairingServer.Device> online) {
        Map<String, PairingServer.Device> live = new HashMap<>();
        for (var item : online) {
            live.put(item.identifier, item);
        }
        List<DeviceRow> rows = new ArrayList<>();
        targets.forEach((id, name) -> {
            var item = live.get(id);
            String detail = item == null
                    ? AppLocale.tr("离线", "Offline")
                    : AppLocale.tr("已连接", "Connected")
                            + (item.width > 0 && item.height > 0 ? " · " + item.width + " × " + item.height : "");
            rows.add(new DeviceRow(id, name, detail, item != null));
        });
        rows.sort(Comparator.comparing(DeviceRow::online).reversed()
                .thenComparing(DeviceRow::name, String.CASE_INSENSITIVE_ORDER).thenComparing(DeviceRow::id));
        if (rows.equals(shownDevices)) {
            return;
        }
        shownDevices = rows;
        List<String> ids = rows.stream().map(DeviceRow::id).toList();
        if (ids.equals(shownDeviceIds)) {
            for (DeviceRow device : rows) {
                DeviceRowHolder holder = deviceHolders.get(device.id());
                if (holder != null) {
                    holder.current = device;
                    SimpleScreen.setTextIfChanged(holder.name, device.name());
                    SimpleScreen.setTextIfChanged(holder.detail, device.detail());
                    holder.detail.setTextColor(
                            device.online() ? getColor(R.color.mirage_success) : getColor(R.color.mirage_muted));
                    holder.forget.setAccessibilityLabel(AppLocale.trf("忘记设备 %s", "Forget device %s", device.name()));
                }
            }
            return;
        }
        shownDeviceIds = ids;
        deviceHolders.clear();
        deviceRows.removeAllViews();
        if (rows.isEmpty()) {
            text(deviceRows, AppLocale.tr("暂无配对设备", "No paired devices"), MirageType.FOOTNOTE)
                    .setTextColor(getColor(R.color.mirage_muted));
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                settingsDivider(deviceRows);
            }
            DeviceRow device = rows.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(MirageSpace.XS), dp(MirageSpace.XS), dp(MirageSpace.XS), dp(MirageSpace.XS));
            deviceRows.addView(row, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

            LinearLayout labels = new LinearLayout(this);
            labels.setOrientation(LinearLayout.VERTICAL);
            row.addView(labels, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            TextView nameView = text(labels, device.name(), MirageType.BODY);
            nameView.setTypeface(null, Typeface.BOLD);
            TextView detailView = text(labels, device.detail(), MirageType.FOOTNOTE);
            detailView.setTextColor(
                    device.online() ? getColor(R.color.mirage_success) : getColor(R.color.mirage_muted));

            DeviceRowHolder[] holderRef = new DeviceRowHolder[1];
            MiuixButton forget = button(row, AppLocale.tr("忘记设备", "Forget Device"), view -> {
                if (holderRef[0] != null) {
                    confirmForget(holderRef[0].current);
                }
            });
            forget.setLayoutParams(new LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)));
            forget.setAccessibilityLabel(AppLocale.trf("忘记设备 %s", "Forget device %s", device.name()));
            holderRef[0] = new DeviceRowHolder(nameView, detailView, forget, device);
            deviceHolders.put(device.id(), holderRef[0]);
        }
    }

    private void showHelp() {
        if (auxDialog != null && auxDialog.isShowing()) {
            return;
        }
        MiuixDialog dialog = new MiuixDialog(this).title(AppLocale.tr("配对帮助", "Pairing Guide"))
                .message(AppLocale.tr(
                        "1. 连接 Wi-Fi，在此页点「开始 Wi-Fi 配对」。\n"
                                + "2. 在官方 Wallpaper Engine 中打开「添加 → 连接电脑」，选择 Mirage Mobile。\n"
                                + "3. 输入显示的四位 PIN。配对并连接后，在「已下载」中点击壁纸的「发送」选择目标设备即可直接发送，再打开官方壁纸库接收。\n\n"
                                + "找不到设备时，可在官方 App 手动输入地址。同机填 127.0.0.1，另一部手机与助手连接同一 Wi-Fi，填界面中显示的 Wi-Fi 地址。",
                        "1. Connect to Wi-Fi and tap \"Start Wi-Fi Pairing\".\n"
                                + "2. In the official Wallpaper Engine app, open \"Add -> Pair with Computer\" "
                                + "and select Mirage Mobile.\n"
                                + "3. Enter the 4-digit PIN. Once paired and connected, tap \"Send\" on any wallpaper "
                                + "in Downloads and pick the device, then open the official library to receive it.\n\n"
                                + "If the device isn't listed, enter the address manually in the official app: "
                                + "use 127.0.0.1 on the same device, or the Wi-Fi address shown on screen "
                                + "if another device is on the same Wi-Fi."))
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
        if (service == null) {
            return AppLocale.tr("服务尚未连接", "Service not connected");
        }
        String logs = service.logs();
        String networkText = service.addresses();
        return service.status() + (networkText.isEmpty() ? "" : "\nWi-Fi · " + networkText)
                + (logs.isEmpty() ? AppLocale.tr("\n\n暂无配对记录", "\n\nNo pairing logs") : "\n\n" + logs);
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
        MiuixDialog dialog = new MiuixDialog(this).title(AppLocale.tr("配对诊断", "Pairing Diagnostics")).content(scroll)
                .neutral(AppLocale.tr("复制诊断记录", "Copy Diagnostics"), () -> {
                    ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                    if (clipboard == null) {
                        toast(AppLocale.tr("剪贴板不可用", "Clipboard unavailable"));
                        return;
                    }
                    clipboard.setPrimaryClip(ClipData.newPlainText(
                            AppLocale.tr("Mirage 配对诊断", "Mirage Pairing Diagnostics"), diagnostics()));
                    toast(AppLocale.tr("已复制诊断记录", "Diagnostics copied"));
                }).positive(AppLocale.tr("关闭", "Close"), null);
        auxDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (auxDialog == dialog) {
                auxDialog = null;
            }
        });
        dialog.show();
    }

    private void confirmForget(DeviceRow device) {
        if (auxDialog != null && auxDialog.isShowing()) {
            return;
        }
        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.tr("忘记设备？", "Forget device?"))
                .message(AppLocale.trf(
                        "“%s”将断开连接，发往它的未完成传输将取消。下次连接需要重新输入 PIN。",
                        "\"%s\" will disconnect and any pending transfers to it will be cancelled. Next time, you will "
                        + "need a new PIN.",
                        device.name()))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .destructive(AppLocale.tr("忘记设备", "Forget Device"), () -> {
                    if (service != null) {
                        service.forgetDevice(device.id(), failure -> {
                            if (isDestroyed()) {
                                return;
                            }
                            render();
                            Toast.makeText(this, failure == null
                                            ? AppLocale.tr("已忘记设备", "Device forgotten")
                                            : AppLocale.tr("无法忘记设备：", "Unable to forget device: ") + failure,
                                    Toast.LENGTH_SHORT).show();
                        });
                    } else {
                        try {
                            identityStore.remove(device.id());
                            render();
                            toast(AppLocale.tr("已忘记设备", "Device forgotten"));
                        } catch (Exception error) {
                            toast(AppLocale.tr("无法忘记设备：", "Unable to forget device: ") + error.getMessage());
                        }
                    }
                });
        auxDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (auxDialog == dialog) {
                auxDialog = null;
            }
        });
        dialog.show();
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
