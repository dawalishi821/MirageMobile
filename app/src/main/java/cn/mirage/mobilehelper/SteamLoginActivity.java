package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

public final class SteamLoginActivity extends SimpleScreen {

    private final ExecutorService qrRenderer =
            MirageExecutors.singleDaemonExecutor("mirage-steam-qr");
    private final Runnable observer = this::render;
    private SteamRuntime runtime;
    private LinearLayout form, credentials, statusCard, errorRow, challengeCard, codeActions;
    private MiuixInput username, password, code;
    private TextView status, error, scanHint, challenge, securityHint;
    private ProgressBar spinner;
    private ImageView qr;
    private MiuixButton passwordTab, scanTab, submit, restore, sendCode, useCode, cancel, logout, viewDownloads;
    private boolean scanMode;
    private boolean wasLoggingOut;
    private String requestedQr = "";
    private String failedQr = "";
    private Future<?> qrTask;
    private SteamRuntime.GuardCode displayedCode;
    private boolean requestCodeFocus, resumed;
    private DraftModel draftModel;
    private final Runnable connectCodeKeyboard = this::connectCodeKeyboard;

    private record RetainedDraft(String password, int cursor, String code, SteamRuntime.GuardCode challenge) {}

    public static final class DraftModel extends androidx.lifecycle.ViewModel {
        RetainedDraft draft;
        public DraftModel() {}
    }

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!WorkshopConsent.isEnabled(this)) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        runtime = SteamRuntime.get(this);
        header(AppLocale.tr("Steam 登录与账号", "Steam Sign-In & Account"));
        styleSettingsPage();
        scanMode = state != null && state.getBoolean("scanMode");

        statusCard = settingsCard();
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusCard.addView(statusRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(getColor(R.color.mirage_accent)));
        statusRow.addView(spinner, new LinearLayout.LayoutParams(dp(18), dp(18)));
        status = text(statusRow, "", MirageType.BODY);
        status.setTypeface(null, Typeface.BOLD);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        errorRow = new LinearLayout(this);
        errorRow.setGravity(Gravity.CENTER_VERTICAL);
        statusCard.addView(errorRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        error = text(errorRow, "", MirageType.FOOTNOTE);
        error.setTextColor(getColor(R.color.mirage_error));
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        error.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        viewDownloads = button(errorRow, AppLocale.tr("查看下载任务", "View Downloads"),
                view -> openWorkshopTask(null));
        var viewDlParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        viewDlParams.setMarginStart(dp(MirageSpace.S));
        viewDownloads.setLayoutParams(viewDlParams);
        viewDownloads.setVisibility(View.GONE);
        errorRow.setVisibility(View.GONE);
        logout = button(statusCard, AppLocale.tr("退出 Steam", "Sign Out of Steam"), view -> confirmLogout());

        addForm();
        addChallenge();
        addQqGroupRow(settingsCard());
        securityHint = text(
                body,
                AppLocale.tr("登录会话加密保存在本机。", "Sign-in session is encrypted on this device."),
                MirageType.CAPTION);
        securityHint.setTextColor(getColor(R.color.mirage_muted));

        if (state != null) {
            username.setText(state.getString("username", ""));
            if (!runtime.authenticating) {
                int scrollY = state.getInt("scroll");
                scroll.post(() -> {
                    if (!runtime.authenticating) {
                        scroll.scrollTo(0, scrollY);
                    }
                });
            }
        }
        draftModel = new androidx.lifecycle.ViewModelProvider(this).get(DraftModel.class);
        RetainedDraft draft = draftModel.draft;
        draftModel.draft = null;
        if (draft != null) {
            password.setText(draft.password());
            password.setSelection(Math.min(draft.cursor(), password.length()));
            if (draft.challenge() != null && draft.challenge() == runtime.code && draft.challenge().pending()) {
                displayedCode = draft.challenge();
                code.setHint(draft.challenge().hint());
                code.setText(draft.code());
                code.setSelection(code.length());
                requestCodeFocus = true;
            }
        }
        renderMode();
        render();
    }

    private void addForm() {
        form = settingsCard();
        text(form, AppLocale.tr("登录方式", "Sign-In Method"), MirageType.HEADLINE).setTypeface(null, Typeface.BOLD);
        LinearLayout modes = new LinearLayout(this);
        modes.setPadding(dp(4), dp(4), dp(4), dp(4));
        modes.setBackground(ripple(getColor(R.color.mirage_settings), 0, 10, 0));
        var modeParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        modeParams.setMargins(dp(5), dp(4), dp(5), dp(10));
        form.addView(modes, modeParams);
        passwordTab = button(modes, AppLocale.tr("账号密码", "Password"), view -> setMode(false));
        passwordTab.setLayoutParams(new LinearLayout.LayoutParams(0, dp(44), 1));
        scanTab = button(modes, AppLocale.tr("扫码登录", "QR Code"), view -> setMode(true));
        scanTab.setLayoutParams(new LinearLayout.LayoutParams(0, dp(44), 1));

        credentials = new LinearLayout(this);
        credentials.setOrientation(LinearLayout.VERTICAL);
        form.addView(credentials);
        text(credentials, AppLocale.tr("Steam 账号", "Steam Username"), MirageType.FOOTNOTE)
                .setTextColor(getColor(R.color.mirage_muted));
        username = field(credentials, AppLocale.tr("输入 Steam 账号", "Enter Steam username"), InputType.TYPE_CLASS_TEXT);
        username.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        username.setAction(() -> password.focusInput());

        text(credentials, AppLocale.tr("Steam 密码", "Steam Password"), MirageType.FOOTNOTE)
                .setTextColor(getColor(R.color.mirage_muted));
        password = field(credentials, AppLocale.tr("输入 Steam 密码", "Enter Steam password"),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setImeOptions(EditorInfo.IME_ACTION_DONE);
        password.setAction(this::submitLogin);

        scanHint = text(
                form,
                AppLocale.tr(
                        "用 Steam 手机令牌扫描二维码并确认。",
                        "Scan the QR code in the Steam Mobile app to confirm."),
                MirageType.SUBHEAD);
        scanHint.setTextColor(getColor(R.color.mirage_muted));
        submit = button(form, "", view -> submitLogin());
        stylePrimary(submit);
        restore = button(form, AppLocale.tr("恢复已保存的登录", "Restore Saved Session"), view -> {
            hideKeyboard();
            runtime.restoreFromAccountPage(this);
        });
    }

    private void addChallenge() {
        challengeCard = settingsCard();
        challenge = text(challengeCard, "", MirageType.SUBHEAD);
        challenge.setTextColor(getColor(R.color.mirage_muted));
        qr = new ImageView(this);
        qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qr.setContentDescription(AppLocale.tr("Steam 登录二维码", "Steam sign-in QR code"));
        qr.setVisibility(View.GONE);
        var qrParams = new LinearLayout.LayoutParams(dp(224), dp(224));
        qrParams.gravity = Gravity.CENTER_HORIZONTAL;
        qrParams.topMargin = dp(6);
        qrParams.bottomMargin = dp(6);
        challengeCard.addView(qr, qrParams);

        codeActions = new LinearLayout(this);
        codeActions.setGravity(Gravity.CENTER_VERTICAL);
        codeActions.setPadding(dp(5), 0, dp(5), 0);
        challengeCard.addView(codeActions, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        code = field(codeActions, AppLocale.tr("验证码", "Verification Code"), InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        code.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        code.setImeOptions(EditorInfo.IME_ACTION_DONE);
        code.setAction(this::sendCode);
        sendCode = button(codeActions, AppLocale.tr("提交", "Submit"), view -> sendCode());
        stylePrimary(sendCode);
        var sendParams = new LinearLayout.LayoutParams(dp(92), dp(48));
        sendParams.setMarginStart(dp(8));
        sendCode.setLayoutParams(sendParams);
        useCode = button(challengeCard, AppLocale.tr("改用验证码", "Use Verification Code Instead"), view -> {
            var choice = runtime.confirmation;
            if (choice != null) {
                choice.complete(false);
            }
            render();
        });
        cancel = button(challengeCard, AppLocale.tr("取消本次登录", "Cancel Sign-In"), view -> runtime.cancel());
    }

    private MiuixInput field(LinearLayout parent, String hint, int type) {
        MiuixInput field = input(parent, hint, type);
        var params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.setMargins(dp(5), 0, dp(5), dp(8));
        field.setLayoutParams(params);
        return field;
    }

    private void setMode(boolean scan) {
        if (scanMode == scan) {
            return;
        }
        if (scan) {
            hideKeyboard();
        }
        scanMode = scan;
        renderMode();
    }

    private void renderMode() {
        credentials.setVisibility(scanMode ? View.GONE : View.VISIBLE);
        scanHint.setVisibility(scanMode ? View.VISIBLE : View.GONE);
        passwordTab.setSegmentSelected(!scanMode);
        scanTab.setSegmentSelected(scanMode);
        submit.setText(
                scanMode ? AppLocale.tr("生成登录二维码", "Generate QR Code") : AppLocale.tr("登录 Steam", "Sign In to Steam"));
    }

    private void submitLogin() {
        if (scanMode) {
            hideKeyboard();
            runtime.login(this, "", "", true);
            return;
        }
        String account = username.getText().trim();
        if (account.isEmpty()) {
            username.setError(AppLocale.tr("请输入 Steam 账号", "Enter your Steam username"));
            username.focusInput();
            return;
        }
        if (password.length() == 0) {
            password.setError(AppLocale.tr("请输入 Steam 密码", "Enter your Steam password"));
            password.focusInput();
            return;
        }
        hideKeyboard();
        runtime.login(this, account, password.getText(), false);
        if (runtime.authenticating) {
            password.setText("");
        }
    }

    private void sendCode() {
        var pending = runtime.code;
        if (pending == null || !pending.pending() || !code.isShown() || pending != displayedCode) {
            return;
        }
        String value = code.getText().trim();
        if (value.isEmpty()) { code.setError(AppLocale.tr("请输入验证码", "Enter verification code")); return; }
        if (pending.answer().complete(value)) {
            requestCodeFocus = false;
            code.removeCallbacks(connectCodeKeyboard);
            hideKeyboard();
            code.clearInputFocus();
            runtime.changed();
            render();
        }
    }

    private void hideKeyboard() {
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) {
            imm.hideSoftInputFromWindow(scroll.getWindowToken(), 0);
        }
    }

    private void confirmLogout() {
        if (runtime.authenticating) {
            return;
        }
        if (WorkshopService.usingDownloadChannel()) {
            runtime.logout();
            return;
        }
        boolean connected = !directMode() && runtime.core.loggedIn();
        new MiuixDialog(this)
                .title(connected
                        ? AppLocale.tr("退出 Steam？", "Sign Out of Steam?")
                        : AppLocale.tr("清除已保存的登录？", "Clear Saved Session?"))
                .message(connected
                        ? AppLocale.tr(
                                "退出后将清除本机保存的登录状态，下次登录需要重新输入账号密码并通过 Steam Guard 验证。",
                                "Signing out removes your saved session on this device. "
                                        + "Signing in again will require your password and a Steam Guard code.")
                        : AppLocale.tr(
                                "清除后将移除本机保存的登录状态，下次登录需要重新输入账号密码并通过 Steam Guard 验证。",
                                "This removes your saved session on this device. "
                                        + "Signing in again will require your password and a Steam Guard code."))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .destructive(connected
                        ? AppLocale.tr("退出 Steam", "Sign Out")
                        : AppLocale.tr("清除登录", "Clear Session"),
                        () -> runtime.logout())
                .show();
    }

    @Override protected void onStart() {
        super.onStart();
        runtime.clearDownloadBlockIfIdle();
        runtime.observe(observer);
        render();
    }

    @Override void onDownloadModeChanged() { render(); }

    @Override protected void onPause() {
        resumed = false;
        if (displayedCode != null && displayedCode.pending() && code.isInputFocused()) {
            requestCodeFocus = true;
        }
        code.removeCallbacks(connectCodeKeyboard);
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        runtime.clearDownloadBlockIfIdle();
        focusCodeWhenReady();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) {
            focusCodeWhenReady();
        }
    }

    private void focusCodeWhenReady() {
        if (!resumed || !requestCodeFocus || !hasWindowFocus()) {
            return;
        }
        code.removeCallbacks(connectCodeKeyboard);
        // Wait for the prompt to be measured and laid out after switching forms.
        code.post(connectCodeKeyboard);
    }

    private void connectCodeKeyboard() {
        if (!resumed || !requestCodeFocus || !hasWindowFocus() || !code.isShown()
                || displayedCode == null || displayedCode != runtime.code || !displayedCode.pending()) {
            return;
        }
        if (code.isLayoutRequested() || code.getHeight() == 0) {
            androidx.core.view.OneShotPreDrawListener.add(code, this::focusCodeWhenReady);
            return;
        }
        requestCodeFocus = false;
        code.focusInput();
        code.requestRectangleOnScreen(new android.graphics.Rect(0, 0, code.getWidth(), code.getHeight()), false);
    }

    @Override protected void onStop() {
        runtime.remove(observer);
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("username", username.getText());
        state.putBoolean("scanMode", scanMode);
        state.putInt("scroll", scroll.getScrollY());
    }

    @Override protected void onDestroy() {
        if (qrTask != null) {
            qrTask.cancel(true);
        }
        qrRenderer.shutdownNow();
        if (draftModel != null) {
            draftModel.draft = isChangingConfigurations()
                    ? new RetainedDraft(password.getText(), Math.max(0, password.getSelectionEnd()),
                            code.getText(), displayedCode)
                    : null;
        }
        password.setText("");
        code.setText("");
        super.onDestroy();
    }

    private void render() {
        boolean guest = directMode();
        boolean busy = !guest && runtime.authenticating;
        boolean loggingOut = busy && runtime.loggingOut;
        if (loggingOut && !wasLoggingOut) {
            password.setText("");
            code.setText("");
            hideKeyboard();
        }
        wasLoggingOut = loggingOut;
        boolean connected = !guest && runtime.core.loggedIn();
        boolean saved = runtime.hasSavedLogin();
        String message = guest ? AppLocale.tr("免登录下载已开启", "Sign-in-free downloads enabled")
                : busy ? runtime.loginProgress()
                : connected ? runtime.core.state()
                : saved ? AppLocale.tr("Steam 登录待恢复", "Steam sign-in saved")
                : AppLocale.tr("Steam 账号未登录", "Not signed in to Steam");
        SimpleScreen.setTextIfChanged(status, message);
        status.setTextColor(connected && !busy ? getColor(R.color.mirage_success) : getColor(R.color.mirage_accent));
        var pendingCode = runtime.code;
        boolean needsCode = busy && pendingCode != null && pendingCode.pending();
        spinner.setVisibility(busy && !needsCode ? View.VISIBLE : View.GONE);
        SimpleScreen.setTextIfChanged(error, runtime.authError);
        boolean hasError = !runtime.authError.isEmpty();
        errorRow.setVisibility(hasError ? View.VISIBLE : View.GONE);
        viewDownloads.setVisibility(hasError && runtime.authBlockedByDownload ? View.VISIBLE : View.GONE);
        form.setVisibility(!busy && !connected ? View.VISIBLE : View.GONE);
        restore.setVisibility(saved ? View.VISIBLE : View.GONE);
        logout.setText(connected
                ? AppLocale.tr("退出 Steam", "Sign Out of Steam")
                : AppLocale.tr("清除已保存的登录", "Clear Saved Session"));
        logout.setVisibility(!guest && !busy && (connected || saved) ? View.VISIBLE : View.GONE);
        challengeCard.setVisibility(busy && !loggingOut ? View.VISIBLE : View.GONE);
        SimpleScreen.setTextIfChanged(securityHint, guest
                ? AppLocale.tr("登录时会切换到 Steam 下载模式。", "Signing in will switch back to Steam downloads.")
                : AppLocale.tr("登录会话加密保存在本机。", "Sign-in session is encrypted on this device."));
        securityHint.setVisibility(!busy ? View.VISIBLE : View.GONE);
        if (!busy || loggingOut) {
            if (displayedCode != null) {
                code.setText("");
                if (code.isInputFocused()) {
                    hideKeyboard();
                }
            }
            displayedCode = null;
            requestCodeFocus = false;
            renderQr("");
            return;
        }

        var pendingConfirmation = runtime.confirmation;
        boolean needsConfirmation = !needsCode && pendingConfirmation != null && !pendingConfirmation.isDone();
        if (needsCode && pendingCode != displayedCode) {
            code.setText("");
            code.setHint(pendingCode.hint());
            code.setError(null);
            requestCodeFocus = true;
        }
        displayedCode = pendingCode;
        // Detach the editor from the prompt while awaiting Steam so the IME never
        // stays on a disabled editor. Each challenge rebinds the input connection.
        codeActions.setVisibility(needsCode ? View.VISIBLE : View.GONE);
        useCode.setVisibility(needsConfirmation ? View.VISIBLE : View.GONE);
        String challengeUrl = needsCode || needsConfirmation ? "" : runtime.qr;
        String instruction;
        if (needsCode) {
            if (pendingCode.incorrect()) {
                instruction = AppLocale.tr("验证码未通过，请重新输入。", "Invalid code; please re-enter.");
            } else {
                instruction = pendingCode.email()
                        ? AppLocale.tr("输入 Steam 发到邮箱的验证码。", "Enter the verification code sent to your email.")
                        : AppLocale.tr("输入 Steam 手机令牌中的验证码。", "Enter the Steam Guard code from your authenticator.");
            }
        }
        else if (pendingCode != null) {
            instruction = AppLocale.tr("Steam 正在处理验证码…", "Submitting verification code…");
        } else if (needsConfirmation) {
            instruction = AppLocale.tr(
                    "在 Steam 手机令牌中批准此次登录，也可以改用验证码。",
                    "Approve this sign-in in Steam Mobile, or use a verification code instead.");
        } else if (!challengeUrl.isEmpty()) {
            instruction = challengeUrl.equals(failedQr)
                    ? AppLocale.tr("二维码暂不可用，请取消后重试。", "QR code unavailable; cancel and retry.")
                    : AppLocale.tr("在 Steam 手机令牌中扫码并确认。", "Scan and confirm in Steam Mobile.");
        } else {
            instruction = runtime.restoring ? AppLocale.tr("正在连接已保存的账号。", "Connecting to saved account.") : "";
        }
        SimpleScreen.setTextIfChanged(challenge, instruction);
        challenge.setVisibility(instruction.isEmpty() ? View.GONE : View.VISIBLE);
        renderQr(challengeUrl);
        focusCodeWhenReady();
    }

    private void renderQr(String url) {
        if (url.equals(requestedQr)) {
            return;
        }
        requestedQr = url;
        failedQr = "";
        if (qrTask != null) {
            qrTask.cancel(true);
        }
        qr.setImageDrawable(null);
        qr.setVisibility(View.GONE);
        if (url.isEmpty()) {
            return;
        }
        qrTask = qrRenderer.submit(() -> {
            Bitmap image = null;
            try {
                var matrix = new QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 448, 448);
                int width = matrix.getWidth(), height = matrix.getHeight();
                int[] pixels = new int[width * height];
                for (int y = 0; y < height; y++) {
                    if (Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    for (int x = 0; x < width; x++) {
                        pixels[y * width + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
                    }
                }
                image = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.RGB_565);
            } catch (Exception ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
            Bitmap result = image;
            runOnUiThread(() -> {
                if (isDestroyed() || !url.equals(requestedQr)) {
                    return;
                }
                if (result == null) {
                    failedQr = url;
                    render();
                } else {
                    qr.setImageBitmap(result);
                    qr.setVisibility(View.VISIBLE);
                }
            });
        });
    }
}
