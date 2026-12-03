package cn.mirage.mobilehelper;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.TextView;
import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

public final class DirectWorkshopActivity extends SimpleScreen {
    private final ExecutorService worker =
            MirageExecutors.singleDaemonExecutor("mirage-direct-workshop");
    private DirectWorkshop direct;
    private TextView status, device;
    private MiuixInput code;
    private MiuixToggle enabled;
    private MiuixButton activate, remove, retryDevice;
    private boolean busy;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        header(AppLocale.tr("免登录工坊下载", "Sign-in-free Workshop Downloads"));
        styleSettingsPage();
        direct = new DirectWorkshop(this);

        var card = settingsCard();
        if (!DirectWorkshop.available()) {
            text(card, DirectWorkshop.unconfiguredMessage(), 14);
            if (direct.rawModeEnabled()) {
                button(card, AppLocale.tr("切回 Steam 下载", "Switch Back to Steam Downloads"), view -> {
                    if (isDestroyed() || worker.isShutdown()) return;
                    view.setEnabled(false);
                    try {
                        worker.execute(() -> {
                            String failure = null;
                            try { direct.setEnabled(false); }
                            catch (IOException error) { failure = error.getMessage(); }
                            String msg = failure;
                            runOnUiThread(() -> {
                                if (isDestroyed()) return;
                                if (msg == null) view.setVisibility(View.GONE);
                                else { view.setEnabled(true); toast(msg); }
                            });
                        });
                    } catch (RejectedExecutionException rejected) {
                        view.setEnabled(true);
                    }
                });
            }
            return;
        }
        enabled = new MiuixToggle(this, AppLocale.tr("免登录下载", "Sign-in-free Downloads"), checked ->
                perform(() -> direct.setEnabled(checked), null, checked ? this::startPendingDownloads : null));
        card.addView(enabled);
        text(card, AppLocale.tr(
                "开启后以访客身份浏览和下载公开壁纸。关闭后可恢复 Steam 登录和订阅。",
                "When enabled, browse and download public wallpapers as a guest. Turn off to restore Steam sign-in and subscriptions."), 14);
        device = text(card, AppLocale.tr("正在读取设备码…", "Reading device code…"), 13);
        device.setTextIsSelectable(true);
        retryDevice = button(card, AppLocale.tr("重新读取设备码", "Retry Device Code"), view -> loadDeviceCode());
        retryDevice.setVisibility(View.GONE);
        button(card, AppLocale.tr("复制设备码", "Copy Device Code"), view -> {
            if (device.getText().length() != 64) return;
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard == null) {
                toast(AppLocale.tr("系统剪贴板不可用", "Clipboard unavailable"));
                return;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText(
                    AppLocale.tr("设备码", "Device Code"), device.getText()));
            toast(AppLocale.tr("已复制设备码", "Device code copied"));
        });
        code = input(card, AppLocale.tr("输入本机激活码", "Enter device activation code"),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        code.setImeOptions(EditorInfo.IME_ACTION_DONE);
        code.setAction(this::submitActivation);
        activate = button(card, AppLocale.tr("激活并开启", "Activate & Enable"), view -> submitActivation());
        stylePrimary(activate);
        remove = button(card, AppLocale.tr("移除激活", "Remove Activation"), view -> new MiuixDialog(this)
                .title(AppLocale.tr("移除本机激活？", "Remove activation?"))
                .message(AppLocale.tr(
                        "免登录下载将关闭，已下载壁纸仍保留在本机。",
                        "Sign-in-free downloads will turn off. Downloaded wallpapers remain on this device."))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("移除", "Remove"),
                        () -> perform(direct::removeActivation, AppLocale.tr("已移除激活", "Activation removed")))
                .show());
        status = text(card, "", 14);
        addQqGroupRow(settingsCard()).setSummary(AppLocale.tr(
                "加入QQ交流群" + QQ_GROUP_ID + "可以获取激活码",
                "Join QQ Group " + QQ_GROUP_ID + " to get an activation code"));
        render(null);
        loadDeviceCode();
    }

    private void submitActivation() {
        String value = code.getText();
        perform(() -> direct.activate(value), AppLocale.tr("激活成功", "Activated"), () -> {
            code.setText("");
            startPendingDownloads();
        });
    }

    private void loadDeviceCode() {
        if (isDestroyed() || worker.isShutdown()) return;
        device.setText(AppLocale.tr("正在读取设备码…", "Reading device code…"));
        retryDevice.setVisibility(View.GONE);
        try {
            worker.execute(() -> {
            String value = null, error = null;
            try { value = direct.deviceCode(); }
            catch (Exception failure) {
                error = failure instanceof java.io.IOException
                        ? failure.getMessage()
                        : AppLocale.tr("无法读取本机设备码", "Unable to read device code");
            }
            String resolved = value, failure = error;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (resolved != null) {
                    device.setText(resolved);
                    retryDevice.setVisibility(View.GONE);
                } else {
                    device.setText(failure);
                    retryDevice.setVisibility(View.VISIBLE);
                }
            });
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            device.setText(AppLocale.tr("无法读取本机设备码", "Unable to read device code"));
            retryDevice.setVisibility(View.VISIBLE);
        }
    }

    private void startPendingDownloads() {
        startWorkshopQueue(WorkshopTasks.Queue.DOWNLOAD);
    }

    @FunctionalInterface private interface Action { void run() throws Exception; }
    private void perform(Action action, String success) {
        perform(action, success, null);
    }
    private void perform(Action action, String success, Runnable completed) {
        if (busy || worker.isShutdown()) return;
        busy = true;
        render(null);
        try {
            worker.execute(() -> {
                String failure = null;
                try { action.run(); }
                catch (Exception error) {
                    failure = error instanceof java.io.IOException
                            ? error.getMessage()
                            : AppLocale.tr("无法读取或保存激活信息", "Unable to read or save activation info");
                }
                String errorMessage = failure;
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    render(errorMessage == null ? success : errorMessage);
                    if (errorMessage == null && completed != null) completed.run();
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            busy = false;
        }
    }

    private void render(String message) {
        boolean active = direct.activated();
        boolean hasStored = direct.hasStoredActivation();
        boolean directMode = direct.rawModeEnabled();
        enabled.setChecked(directMode);
        enabled.setEnabled((active || directMode) && !busy);
        code.setVisibility(active ? View.GONE : View.VISIBLE);
        code.setEnabled(!busy);
        activate.setVisibility(active ? View.GONE : View.VISIBLE);
        activate.setEnabled(!busy);
        // Keep remove button visible even after expiry so users can clean up stranded expired credentials.
        remove.setVisibility(hasStored ? View.VISIBLE : View.GONE);
        remove.setEnabled(!busy);
        if (message == null) {
            message = busy ? AppLocale.tr("正在处理…", "Processing…")
                    : active ? AppLocale.tr("本机已激活", "Device activated")
                    : hasStored ? AppLocale.tr("本机激活已过期", "Device activation expired")
                    : AppLocale.tr("尚未激活", "Not activated");
            if (active && direct.expiresAt() > 0)
                message += AppLocale.tr(" · 有效期至 ", " · Valid until ")
                        + DateFormat.getDateInstance(DateFormat.MEDIUM, AppLocale.currentLocale())
                                .format(new Date(direct.expiresAt() * 1000));
        }
        status.setText(message);
    }

    @Override protected void onDestroy() { worker.shutdownNow(); super.onDestroy(); }
}
