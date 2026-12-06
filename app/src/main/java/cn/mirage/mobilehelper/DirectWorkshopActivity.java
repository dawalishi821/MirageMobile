package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

public final class DirectWorkshopActivity extends SimpleScreen {
    private final ExecutorService worker =
            MirageExecutors.singleDaemonExecutor("mirage-direct-workshop");
    private DirectWorkshop direct;
    private LinearLayout activationGroup, activatedInfoGroup;
    private TextView status, device, activeDevice;
    private MiuixInput code;
    private MiuixToggle enabled;
    private MiuixButton copyDevice, activeCopyDevice, pasteCode, activate, remove, retryDevice, activeRetryDevice;
    private String deviceCodeValue;
    private String deviceCodeError;
    private boolean deviceCodeLoading;
    private boolean busy;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!WorkshopConsent.isEnabled(this)) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        header(AppLocale.tr("免登录工坊下载", "Sign-in-free Workshop Downloads"));
        styleSettingsPage();
        direct = new DirectWorkshop(this);

        if (!DirectWorkshop.available()) {
            var card = settingsCard();
            text(card, DirectWorkshop.unconfiguredMessage(), MirageType.SUBHEAD);
            if (direct.rawModeEnabled()) {
                button(card, AppLocale.tr("切回 Steam 下载", "Switch Back to Steam Downloads"), view -> {
                    if (isDestroyed() || worker.isShutdown()) {
                        return;
                    }
                    view.setEnabled(false);
                    try {
                        worker.execute(() -> {
                            String failure = null;
                            try { direct.setEnabled(false); }
                            catch (IOException error) { failure = error.getMessage(); }
                            String msg = failure;
                            runOnUiThread(() -> {
                                if (isDestroyed()) {
                                    return;
                                }
                                if (msg == null) {
                                    view.setVisibility(View.GONE);
                                } else { view.setEnabled(true); toast(msg); }
                            });
                        });
                    } catch (RejectedExecutionException rejected) {
                        view.setEnabled(true);
                    }
                });
            }
            return;
        }

        var modeCard = settingsGroup(null);
        enabled = new MiuixToggle(this, AppLocale.tr("免登录下载", "Sign-in-free Downloads"), this::onToggleChanged);
        modeCard.addView(enabled, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        status = text(modeCard, "", MirageType.FOOTNOTE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        remove = button(modeCard, AppLocale.tr("移除激活", "Remove Activation"), view -> confirmRemoveActivation());

        activationGroup = settingsGroup(AppLocale.tr("激活步骤", "Activation Steps"));

        TextView step1Title = text(activationGroup, AppLocale.tr("① 复制设备码", "1. Copy Device Code"), MirageType.BODY);
        step1Title.setTypeface(null, Typeface.BOLD);
        LinearLayout deviceRow = new LinearLayout(this);
        deviceRow.setGravity(Gravity.CENTER_VERTICAL);
        deviceRow.setPadding(dp(MirageSpace.S), 0, dp(4), dp(MirageSpace.XS));
        activationGroup.addView(deviceRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        device = text(deviceRow, AppLocale.tr("正在读取设备码…", "Reading device code…"), MirageType.SUBHEAD);
        device.setTypeface(Typeface.MONOSPACE);
        device.setSingleLine(false);
        device.setEllipsize(null);
        device.setTextIsSelectable(true);
        device.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        copyDevice = button(deviceRow, AppLocale.tr("复制", "Copy"), view -> copyDeviceCode());
        var copyParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        copyParams.setMarginStart(dp(MirageSpace.S));
        copyDevice.setLayoutParams(copyParams);
        retryDevice = button(activationGroup, AppLocale.tr("重新读取设备码", "Retry Device Code"), view -> loadDeviceCode());
        retryDevice.setVisibility(View.GONE);

        settingsDivider(activationGroup);

        TextView step2Title = text(
                activationGroup,
                AppLocale.tr("② 加入 QQ 群获取激活码", "2. Join QQ Group for Activation Code"),
                MirageType.BODY);
        step2Title.setTypeface(null, Typeface.BOLD);
        addQqGroupRow(activationGroup).setSummary(AppLocale.tr(
                "群号：" + QQ_GROUP_ID + " · 进群后发送设备码获取激活码",
                "Group ID: " + QQ_GROUP_ID + " · Send your device code to get an activation code"));

        settingsDivider(activationGroup);

        TextView step3Title = text(
                activationGroup,
                AppLocale.tr("③ 粘贴激活码", "3. Paste Activation Code"),
                MirageType.BODY);
        step3Title.setTypeface(null, Typeface.BOLD);
        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setGravity(Gravity.TOP);
        var inputRowParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        inputRowParams.setMargins(dp(4), dp(MirageSpace.XS), dp(4), dp(MirageSpace.XS));
        activationGroup.addView(inputRow, inputRowParams);
        code = input(inputRow, AppLocale.tr("粘贴或输入本机激活码", "Paste or enter activation code"),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        code.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        code.setImeOptions(EditorInfo.IME_ACTION_DONE);
        code.setAction(this::submitActivation);
        pasteCode = button(inputRow, AppLocale.tr("粘贴", "Paste"), view -> pasteActivationCode());
        var pasteParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        pasteParams.setMarginStart(dp(MirageSpace.S));
        pasteCode.setLayoutParams(pasteParams);
        activate = button(activationGroup, AppLocale.tr("激活并开启", "Activate & Enable"), view -> submitActivation());
        stylePrimary(activate);

        activatedInfoGroup = settingsGroup(AppLocale.tr("设备与交流群", "Device & Community"));
        TextView deviceLabel = text(activatedInfoGroup, AppLocale.tr("本机设备码", "Device Code"), MirageType.FOOTNOTE);
        deviceLabel.setTextColor(getColor(R.color.mirage_muted));
        LinearLayout activeDeviceRow = new LinearLayout(this);
        activeDeviceRow.setGravity(Gravity.CENTER_VERTICAL);
        activeDeviceRow.setPadding(dp(MirageSpace.S), 0, dp(4), dp(MirageSpace.XS));
        activatedInfoGroup.addView(activeDeviceRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        activeDevice = text(activeDeviceRow, AppLocale.tr("正在读取设备码…", "Reading device code…"), MirageType.SUBHEAD);
        activeDevice.setTypeface(Typeface.MONOSPACE);
        activeDevice.setSingleLine(false);
        activeDevice.setEllipsize(null);
        activeDevice.setTextIsSelectable(true);
        activeDevice.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        activeCopyDevice = button(activeDeviceRow, AppLocale.tr("复制", "Copy"), view -> copyDeviceCode());
        var activeCopyParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        activeCopyParams.setMarginStart(dp(MirageSpace.S));
        activeCopyDevice.setLayoutParams(activeCopyParams);
        activeRetryDevice = button(
                activatedInfoGroup,
                AppLocale.tr("重新读取设备码", "Retry Device Code"),
                view -> loadDeviceCode());
        activeRetryDevice.setVisibility(View.GONE);
        settingsDivider(activatedInfoGroup);
        addQqGroupRow(activatedInfoGroup);

        render(null, false);
        loadDeviceCode();
    }

    private void onToggleChanged(boolean checked) {
        if (busy) {
            return;
        }
        if (checked) {
            perform(() -> direct.setEnabled(true), null, this::startPendingDownloads, null);
            return;
        }
        int activeDownloads = activeDirectDownloadCount();
        if (activeDownloads > 0) {
            new MiuixDialog(this)
                    .title(AppLocale.tr("关闭免登录下载？", "Turn Off Sign-in-free Downloads?"))
                    .message(cancelDownloadsSentence(activeDownloads))
                    .negative(AppLocale.tr("保持开启", "Keep On"), null)
                    .destructive(AppLocale.tr("关闭免登录下载", "Turn Off"),
                            () -> perform(() -> direct.setEnabled(false), null, null, null))
                    .show();
            return;
        }
        perform(() -> direct.setEnabled(false), null, null, null);
    }

    private void confirmRemoveActivation() {
        if (busy) {
            return;
        }
        int activeDownloads = activeDirectDownloadCount();
        String baseMessage = AppLocale.tr(
                "免登录下载将关闭，已下载壁纸仍保留在本机。",
                "Sign-in-free downloads will turn off. Downloaded wallpapers remain on this device.");
        String message = activeDownloads > 0
                ? cancelDownloadsSentence(activeDownloads) + "\n" + baseMessage
                : baseMessage;
        new MiuixDialog(this)
                .title(AppLocale.tr("移除本机激活？", "Remove Activation?"))
                .message(message)
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .destructive(AppLocale.tr("移除激活", "Remove"),
                        () -> perform(
                                direct::removeActivation,
                                AppLocale.tr("已移除激活", "Activation removed"),
                                null,
                                null))
                .show();
    }

    private int activeDirectDownloadCount() {
        int count = DirectWorkshop.activeDownloadCount();
        if (count > 0) {
            return count;
        }
        WorkshopTasks.Job current = WorkshopTasks.read(this, WorkshopTasks.Queue.DOWNLOAD);
        if (current != null && current.directDownload && WorkshopService.running(current)) {
            return 1;
        }
        return 0;
    }

    private static String cancelDownloadsSentence(int count) {
        if (AppLocale.isEnglish()) {
            return count == 1
                    ? "This will cancel 1 active sign-in-free download."
                    : String.format(Locale.US, "This will cancel %d active sign-in-free downloads.", count);
        }
        return String.format(Locale.SIMPLIFIED_CHINESE, "将取消 %d 个进行中的免登录下载。", count);
    }

    private void copyDeviceCode() {
        if (deviceCodeValue == null || deviceCodeValue.isEmpty()) {
            if (deviceCodeLoading) {
                toast(AppLocale.tr("正在读取设备码，请稍候", "Reading device code, please wait"));
            } else {
                toast(AppLocale.tr("设备码不可用，请重新读取后再复制", "Device code unavailable; retry reading it first"));
            }
            return;
        }
        try {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard == null) {
                toast(AppLocale.tr("系统剪贴板不可用", "Clipboard unavailable"));
                return;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText(
                    AppLocale.tr("设备码", "Device Code"), deviceCodeValue));
            toast(AppLocale.tr("已复制设备码", "Device code copied"));
        } catch (RuntimeException error) {
            toast(AppLocale.tr("系统剪贴板不可用", "Clipboard unavailable"));
        }
    }

    private void pasteActivationCode() {
        if (busy) {
            return;
        }
        try {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard == null) {
                toast(AppLocale.tr("系统剪贴板不可用", "Clipboard unavailable"));
                return;
            }
            if (!clipboard.hasPrimaryClip()) {
                toast(AppLocale.tr("剪贴板为空", "Clipboard is empty"));
                return;
            }
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                toast(AppLocale.tr("剪贴板为空", "Clipboard is empty"));
                return;
            }
            CharSequence raw = clip.getItemAt(0).coerceToText(this);
            String pasted = raw == null ? "" : raw.toString().trim();
            if (pasted.isEmpty()) {
                toast(AppLocale.tr("剪贴板中没有文本", "Clipboard has no text"));
                return;
            }
            code.setText(pasted);
            code.setError(null);
            code.setSelection(code.length());
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法读取剪贴板，请手动粘贴", "Unable to read clipboard; please paste manually"));
        }
    }

    private void submitActivation() {
        if (busy) {
            return;
        }
        String value = code.getText().trim();
        if (value.isEmpty()) {
            code.setError(AppLocale.tr("请粘贴或输入本机激活码", "Paste or enter an activation code"));
            code.focusInput();
            return;
        }
        code.setError(null);
        perform(
                () -> direct.activate(value),
                AppLocale.tr("激活成功，已开启免登录下载", "Activated and switched to sign-in-free downloads"),
                () -> {
                    code.setText("");
                    code.setError(null);
                    startPendingDownloads();
                },
                errorMessage -> {
                    code.setError(errorMessage);
                    code.focusInput();
                });
    }

    private void loadDeviceCode() {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        deviceCodeValue = null;
        deviceCodeError = null;
        deviceCodeLoading = true;
        renderDeviceCode();
        try {
            worker.execute(() -> {
                String value = null, error = null;
                try { value = direct.deviceCode(); }
                catch (Exception failure) {
                    error = failure instanceof IOException
                            ? failure.getMessage()
                            : AppLocale.tr("无法读取本机设备码", "Unable to read device code");
                }
                String resolved = value, failure = error;
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        return;
                    }
                    deviceCodeLoading = false;
                    deviceCodeValue = resolved;
                    deviceCodeError = resolved == null ? failure : null;
                    renderDeviceCode();
                });
            });
        } catch (RejectedExecutionException rejected) {
            deviceCodeLoading = false;
            deviceCodeError = AppLocale.tr("无法读取本机设备码", "Unable to read device code");
            renderDeviceCode();
        }
    }

    private void renderDeviceCode() {
        String display;
        int color;
        int retryVis;
        if (deviceCodeLoading) {
            display = AppLocale.tr("正在读取设备码…", "Reading device code…");
            color = getColor(R.color.mirage_muted);
            retryVis = View.GONE;
        } else if (deviceCodeValue != null && !deviceCodeValue.isEmpty()) {
            display = deviceCodeValue;
            color = getColor(R.color.mirage_text);
            retryVis = View.GONE;
        } else {
            display = deviceCodeError != null && !deviceCodeError.isEmpty()
                    ? deviceCodeError
                    : AppLocale.tr("无法读取本机设备码", "Unable to read device code");
            color = getColor(R.color.mirage_error);
            retryVis = View.VISIBLE;
        }
        if (device != null) {
            device.setText(display);
            device.setTextColor(color);
        }
        if (activeDevice != null) {
            activeDevice.setText(display);
            activeDevice.setTextColor(color);
        }
        if (retryDevice != null) {
            retryDevice.setVisibility(retryVis);
        }
        if (activeRetryDevice != null) {
            activeRetryDevice.setVisibility(retryVis);
        }
    }

    private void startPendingDownloads() {
        startWorkshopQueue(WorkshopTasks.Queue.DOWNLOAD);
    }

    @FunctionalInterface private interface Action { void run() throws Exception; }

    private void perform(Action action, String success, Runnable completed, Consumer<String> onError) {
        if (busy || worker.isShutdown()) {
            return;
        }
        busy = true;
        render(null, false);
        try {
            worker.execute(() -> {
                String failure = null;
                try { action.run(); }
                catch (Exception error) {
                    failure = error instanceof IOException
                            ? error.getMessage()
                            : AppLocale.tr("无法读取或保存激活信息", "Unable to read or save activation info");
                }
                String errorMessage = failure;
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        return;
                    }
                    busy = false;
                    if (errorMessage != null && onError != null) {
                        render(null, false);
                        onError.accept(errorMessage);
                    } else if (errorMessage != null) {
                        render(errorMessage, true);
                    } else {
                        render(success, false);
                        if (completed != null) {
                            completed.run();
                        }
                    }
                });
            });
        } catch (RejectedExecutionException ignored) {
            busy = false;
            render(null, false);
        }
    }

    private void render(String message, boolean isError) {
        boolean active = direct.activated();
        boolean hasStored = direct.hasStoredActivation();
        boolean directMode = direct.rawModeEnabled();
        boolean toggleEnabled = (active || directMode) && !busy;
        enabled.setChecked(directMode);
        enabled.setEnabled(toggleEnabled);
        enabled.setSummary(!active && !directMode
                ? AppLocale.tr("激活后可开启", "Available after activation")
                : AppLocale.tr(
                        "开启后可免登录下载公开壁纸；关闭后恢复 Steam 登录和订阅。",
                        "Download public wallpapers without signing in; "
                                + "turn off to restore Steam sign-in and subscriptions."));

        activationGroup.setVisibility(active ? View.GONE : View.VISIBLE);
        activatedInfoGroup.setVisibility(active ? View.VISIBLE : View.GONE);
        code.setEnabled(!busy);
        pasteCode.setEnabled(!busy);
        activate.setEnabled(!busy);
        copyDevice.setEnabled(!busy);
        activeCopyDevice.setEnabled(!busy);
        // Keep remove button visible even after expiry so users can clean up stranded expired credentials.
        remove.setVisibility(hasStored ? View.VISIBLE : View.GONE);
        remove.setEnabled(!busy);

        boolean customMessage = message != null && !message.isEmpty();
        String statusText = customMessage ? message
                : busy ? AppLocale.tr("正在处理…", "Processing…")
                : active ? AppLocale.tr("本机已激活", "Device activated")
                : hasStored ? AppLocale.tr("本机激活已过期", "Device activation expired")
                : AppLocale.tr("尚未激活", "Not activated");
        if (!customMessage && active && direct.expiresAt() > 0) {
            statusText += AppLocale.tr(" · 有效期至 ", " · Valid until ")
                    + DateFormat.getDateInstance(DateFormat.MEDIUM, AppLocale.currentLocale())
                            .format(new Date(direct.expiresAt() * 1000));
        }
        status.setText(statusText);
        if (customMessage) {
            status.setTextColor(getColor(isError ? R.color.mirage_error
                    : active ? R.color.mirage_success : R.color.mirage_accent));
        } else if (busy) {
            status.setTextColor(getColor(R.color.mirage_muted));
        } else if (active) {
            status.setTextColor(getColor(R.color.mirage_success));
        } else if (hasStored) {
            status.setTextColor(getColor(R.color.mirage_error));
        } else {
            status.setTextColor(getColor(R.color.mirage_muted));
        }
    }

    @Override protected void onDestroy() { worker.shutdownNow(); super.onDestroy(); }
}
