package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import cn.mirage.mobilehelper.protocol.Outbox;
import cn.mirage.mobilehelper.protocol.PairingServer;

/** Dedicated screen for official Wallpaper Engine Wi-Fi pairing, MPKG transfer, and diagnostics. */
public final class OfficialTransferActivity extends SimpleScreen {
    private static final String OFFICIAL = "io.wallpaperengine.weclient";

    private IdentityStore identityStore;
    private PairingService service;
    private TextView pin;
    private TextView pinHint;
    private TextView network;
    private LinearLayout deviceRows;
    private MiuixDialog devicesDialog;
    private MiuixDialog auxDialog;
    private List<DeviceRow> shownDevices;
    private List<String> shownDeviceIds;
    private final Map<String, DeviceRowHolder> deviceHolders = new HashMap<>();
    private MiuixButton start;
    private MiuixButton stop;
    private MiuixSettingRow devicesRow;
    private String pendingTarget;
    private final ActivityResultLauncher<Intent> pickPackage = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Intent data = result.getData();
                if (result.getResultCode() != RESULT_OK || data == null || data.getData() == null) return;
                Uri uri = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException ignored) {} // Some providers only grant temporary access.
                notifications();
                PackageSender.queue(this, uri, pendingTarget);
            });
    private TextView transfer;
    private ProgressBar progress;
    private MiuixButton choose, cancel, retry, clear;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        header(AppLocale.tr("发送到官方 App", "Send to Official App"));
        styleSettingsPage();
        if (savedInstanceState != null) pendingTarget = savedInstanceState.getString("pendingTarget");
        identityStore = new IdentityStore(this);

        LinearLayout pairing = settingsGroup(AppLocale.tr("Wi-Fi 配对", "Wi-Fi Pairing"));
        pin = text(pairing, "", 36);
        pin.setTextColor(getColor(R.color.mirage_accent));
        pin.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pin.setTextIsSelectable(true);
        pin.setVisibility(View.GONE);
        pinHint = text(pairing, "", 13);
        pinHint.setVisibility(View.GONE);
        network = text(pairing, "", 13);
        network.setVisibility(View.GONE);
        start = button(pairing, AppLocale.tr("开始 Wi-Fi 配对", "Start Wi-Fi Pairing"), view -> begin());
        stop = button(pairing, AppLocale.tr("停止配对服务", "Stop Pairing"), view -> {
            if (service != null) service.stopPairing();
        });
        stop.setVisibility(View.GONE);
        devicesRow = settingsRow(pairing, AppLocale.tr("配对设备", "Paired Devices"), this::showDevices);
        settingsRow(pairing, AppLocale.tr("打开官方 App", "Open Official App"), this::openOfficial);

        LinearLayout sending = settingsGroup(AppLocale.tr("MPKG 文件传输", "MPKG File Transfer"));
        transfer = text(sending, getString(R.string.transfer_empty), 14);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        sending.addView(progress, new LinearLayout.LayoutParams(MATCH_PARENT, dp(12)));
        choose = button(sending, AppLocale.tr("选择 MPKG 文件", "Choose MPKG File"), view -> chooseTarget());
        cancel = button(sending, AppLocale.tr("取消传输任务", "Cancel Transfer"), view -> {
            if (service != null) service.cancelTransfer();
        });
        retry = button(sending, AppLocale.tr("重新排队", "Re-queue Transfer"), view -> {
            notifications();
            Outbox.Job job = service == null ? null : service.job();
            startPairingService(new Intent(this, PairingService.class).setAction(
                    job != null && job.state == Outbox.State.WAITING ? PairingService.RESUME : PairingService.RETRY));
        });
        clear = button(sending, AppLocale.tr("清除任务与缓存", "Clear Transfer & Cache"), view -> {
            if (service != null) service.clearTransfer();
        });

        LinearLayout help = settingsGroup(AppLocale.tr("帮助与诊断", "Help & Diagnostics"));
        settingsRow(help, AppLocale.tr("配对帮助", "Pairing Guide"), this::showHelp)
                .setSummary(AppLocale.tr("查看 Wi-Fi 配对与同机传输步骤", "Steps for Wi-Fi pairing and same-device transfer"));
        settingsRow(help, AppLocale.tr("配对诊断", "Pairing Diagnostics"), this::showDiagnostics)
                .setSummary(AppLocale.tr("查看连接状态与配对日志", "View connection state and pairing logs"));

        render();
    }

    @Override void onPairingChanged(PairingService service) {
        this.service = service;
        render();
    }

    private void startPairingService(Intent intent) {
        try {
            startForegroundService(intent);
        } catch (RuntimeException error) {
            toast(AppLocale.tr("系统限制后台服务，请稍后重试", "Background service blocked by system; try again later"));
        }
    }

    private void begin() {
        if (PeerSyncService.isTransferInProgress()) {
            new MiuixDialog(this)
                    .title(AppLocale.tr("切换为 Wallpaper Engine (MPKG)", "Switch to Wallpaper Engine (MPKG)"))
                    .message(AppLocale.tr(
                            "当前正在通过 Mirage 互传壁纸，确认中断传输并启动 MPKG 配对吗？",
                            "A Mirage Peer Sync transfer is active. Stop it and start Wallpaper Engine pairing?"))
                    .positive(AppLocale.tr("中断并启动", "Stop & Start"), () -> {
                        PeerSyncService.stopIfRunning();
                        notifications();
                        startPairingService(new Intent(this, PairingService.class).setAction(PairingService.START));
                    })
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .show();
            return;
        }
        PeerSyncService.stopIfRunning();
        notifications();
        startPairingService(new Intent(this, PairingService.class).setAction(PairingService.START));
    }

    private void chooseTarget() {
        if (service == null) return;
        PackageSender.chooseTarget(this, service.targets(),
                AppLocale.tr("请先与官方 App 完成一次配对", "Complete pairing with the official app first"),
                false, this::chooseFile);
    }

    private void chooseFile(String target) {
        pendingTarget = target;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            pickPackage.launch(intent);
        } catch (ActivityNotFoundException error) {
            toast(AppLocale.tr("未找到可用的文件管理器", "No file manager app found"));
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("pendingTarget", pendingTarget);
        super.onSaveInstanceState(state);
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
        PairingServer current = service == null ? null : service.server();
        boolean running = current != null && current.isRunning();
        boolean pairing = running && current.isPairingOpen();
        pin.setVisibility(pairing ? View.VISIBLE : View.GONE);
        pinHint.setVisibility(pairing ? View.VISIBLE : View.GONE);
        if (pairing) {
            SimpleScreen.setTextIfChanged(pin, current.pin());
            SimpleScreen.setTextIfChanged(pinHint, AppLocale.tr("在官方 App 中输入此 PIN · 有效期 10 分钟", "Enter this PIN in the official app · Valid for 10 min"));
        }
        start.setText(running ? AppLocale.tr("生成新 PIN", "Generate New PIN") : AppLocale.tr("开始 Wi-Fi 配对", "Start Wi-Fi Pairing"));
        stop.setVisibility(running ? View.VISIBLE : View.GONE);
        network.setVisibility(running ? View.VISIBLE : View.GONE);
        if (running) SimpleScreen.setTextIfChanged(network, "Wi-Fi · " + service.addresses());

        Map<String, String> targets = service != null ? service.targets() : identityStore.targets();
        devicesRow.setRightText(targets.isEmpty()
                ? AppLocale.tr("暂无", "None")
                : AppLocale.trf("%d 台", "%d", targets.size()));
        if (deviceRows != null) renderDevices(targets, running ? current.devices() : List.of());

        Outbox.Job job = service == null ? null : service.job();
        choose.setEnabled(service != null && (job == null || !job.active()));
        progress.setVisibility(job != null && job.active() ? View.VISIBLE : View.GONE);
        progress.setIndeterminate(job != null && job.state == Outbox.State.IMPORTING);
        progress.setProgress(job == null ? 0 : (int) (job.sent * 100 / Math.max(1, job.size)));
        cancel.setVisibility(job != null && job.active() ? View.VISIBLE : View.GONE);
        boolean resumable = job != null && job.state == Outbox.State.WAITING && !running;
        retry.setVisibility(job != null && targets.containsKey(job.target) && (job.retryable() || resumable)
                ? View.VISIBLE : View.GONE);
        retry.setText(getString(resumable ? R.string.resume_transfer : R.string.retry_transfer));
        clear.setVisibility(job != null && !job.active() ? View.VISIBLE : View.GONE);
        if (job == null) SimpleScreen.setTextIfChanged(transfer, getString(R.string.transfer_empty));
        else {
            String target = targets.getOrDefault(job.target, AppLocale.tr("已移除设备", "Removed device"));
            String bytes = job.size == 0 ? "" : "\n" + Formatter.formatFileSize(this, job.sent)
                    + " / " + Formatter.formatFileSize(this, job.size);
            SimpleScreen.setTextIfChanged(transfer, getString(R.string.transfer_detail, job.title, target,
                    resumable ? getString(R.string.transfer_paused) : job.message, bytes));
        }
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

    private void showDevices() {
        if (devicesDialog != null && devicesDialog.isShowing()) return;
        ScrollView list = new ScrollView(this);
        deviceRows = new LinearLayout(this);
        deviceRows.setOrientation(LinearLayout.VERTICAL);
        deviceRows.setPadding(dp(14), 0, dp(14), dp(8));
        list.addView(deviceRows);
        shownDevices = null;
        shownDeviceIds = null;
        deviceHolders.clear();
        render();
        MiuixDialog dialog = new MiuixDialog(this).title(AppLocale.tr("配对设备", "Paired Devices"))
                .content(list).positive(AppLocale.tr("关闭", "Close"), null);
        devicesDialog = dialog;
        dialog.setOnDismissListener(closed -> {
            if (devicesDialog == dialog) {
                devicesDialog = null;
                deviceRows = null;
                shownDevices = null;
                shownDeviceIds = null;
                deviceHolders.clear();
            }
        });
        dialog.show();
    }

    private void renderDevices(Map<String, String> targets, List<PairingServer.Device> online) {
        Map<String, PairingServer.Device> live = new HashMap<>();
        for (var item : online) live.put(item.identifier, item);
        List<DeviceRow> rows = new ArrayList<>();
        targets.forEach((id, name) -> {
            var item = live.get(id);
            rows.add(new DeviceRow(id, name, item == null ? AppLocale.tr("离线", "Offline")
                    : AppLocale.tr("已连接 · ", "Connected · ") + item.address
                    + (item.width > 0 && item.height > 0 ? " · " + item.width + " × " + item.height : ""), item != null));
        });
        rows.sort(Comparator.comparing(DeviceRow::online).reversed()
                .thenComparing(DeviceRow::name, String.CASE_INSENSITIVE_ORDER).thenComparing(DeviceRow::id));
        if (rows.equals(shownDevices)) return;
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
            text(deviceRows, AppLocale.tr("暂无配对设备", "No paired devices"), 14)
                    .setTextColor(getColor(R.color.mirage_muted));
        }
        for (DeviceRow device : rows) {
            View divider = new View(this);
            divider.setBackgroundColor(getColor(R.color.mirage_divider));
            deviceRows.addView(divider, new LinearLayout.LayoutParams(MATCH_PARENT, dp(1)));
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(5), 0, dp(5));
            deviceRows.addView(row, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            LinearLayout labels = new LinearLayout(this);
            labels.setOrientation(LinearLayout.VERTICAL);
            row.addView(labels, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            TextView nameView = text(labels, device.name(), 16);
            nameView.setTypeface(null, Typeface.BOLD);
            TextView detailView = text(labels, device.detail(), 13);
            detailView.setTextColor(
                    device.online() ? getColor(R.color.mirage_success) : getColor(R.color.mirage_muted));
            DeviceRowHolder[] holderRef = new DeviceRowHolder[1];
            MiuixButton forget = button(row, AppLocale.tr("忘记", "Forget"), view -> {
                if (holderRef[0] != null) confirmForget(holderRef[0].current);
            });
            forget.setLayoutParams(new LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)));
            forget.setAccessibilityLabel(AppLocale.trf("忘记设备 %s", "Forget device %s", device.name()));
            holderRef[0] = new DeviceRowHolder(nameView, detailView, forget, device);
            deviceHolders.put(device.id(), holderRef[0]);
        }
    }

    private void showHelp() {
        if (auxDialog != null && auxDialog.isShowing()) return;
        MiuixDialog dialog = new MiuixDialog(this).title(AppLocale.tr("配对帮助", "Pairing Guide"))
                .message(AppLocale.tr(
                        "1. 连接 Wi-Fi，在此页点「开始 Wi-Fi 配对」。\n"
                                + "2. 在官方 Wallpaper Engine 中打开「添加 → 连接电脑」，选择 Mirage Mobile。\n"
                                + "3. 输入显示的四位 PIN。配对成功后，选择 MPKG 并打开官方壁纸库接收。\n\n"
                                + "找不到设备时，可在官方 App 手动输入地址。同机填 127.0.0.1，另一部手机与助手连接同一 Wi-Fi，填界面中显示的 Wi-Fi 地址。",
                        "1. Connect to Wi-Fi and tap \"Start Wi-Fi Pairing\".\n"
                                + "2. In the official Wallpaper Engine app, open \"Add -> Pair with Computer\" and select Mirage Mobile.\n"
                                + "3. Enter the 4-digit PIN. After pairing, pick an MPKG file and open the official library to receive it.\n\n"
                                + "If the device isn't listed, enter the address manually in the official app: use 127.0.0.1 on the same device, or the Wi-Fi address shown on screen if another device is on the same Wi-Fi."))
                .neutral(AppLocale.tr("Wi-Fi 设置", "Wi-Fi Settings"), () -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                    } catch (ActivityNotFoundException error) {
                        toast(AppLocale.tr("无法打开系统 Wi-Fi 设置", "Unable to open system Wi-Fi settings"));
                    }
                })
                .positive(AppLocale.tr("关闭", "Close"), null);
        auxDialog = dialog;
        dialog.setOnDismissListener(d -> { if (auxDialog == dialog) auxDialog = null; });
        dialog.show();
    }

    private String diagnostics() {
        if (service == null) return AppLocale.tr("服务尚未连接", "Service not connected");
        String logs = service.logs();
        String network = service.addresses();
        return service.status() + (network.isEmpty() ? "" : "\nWi-Fi · " + network)
                + (logs.isEmpty() ? AppLocale.tr("\n\n暂无配对记录", "\n\nNo pairing logs") : "\n\n" + logs);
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
        dialog.setOnDismissListener(d -> { if (auxDialog == dialog) auxDialog = null; });
        dialog.show();
    }

    private void confirmForget(DeviceRow device) {
        if (auxDialog != null && auxDialog.isShowing()) return;
        MiuixDialog dialog = new MiuixDialog(this).title(AppLocale.tr("忘记配对设备？", "Forget paired device?"))
                .message(AppLocale.trf(
                        "“%s”将断开连接，发往它的未完成传输将取消。下次连接需要重新输入 PIN。",
                        "\"%s\" will disconnect and any pending transfers to it will be cancelled. Next time, you will need a new PIN.",
                        device.name()))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("忘记设备", "Forget Device"), () -> {
                    if (service != null) service.forgetDevice(device.id(), failure -> {
                        if (isDestroyed()) return;
                        render();
                        Toast.makeText(this, failure == null
                                        ? AppLocale.tr("已忘记设备", "Device forgotten")
                                        : AppLocale.tr("无法忘记设备：", "Unable to forget device: ") + failure,
                                Toast.LENGTH_SHORT).show();
                    });
                });
        auxDialog = dialog;
        dialog.setOnDismissListener(d -> { if (auxDialog == dialog) auxDialog = null; });
        dialog.show();
    }
}
