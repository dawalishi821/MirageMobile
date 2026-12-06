package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityManager;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** Shared Steam onboarding and connection state for the three library tabs. */
final class SteamAccessView {
    private final SimpleScreen screen;
    private final SteamRuntime runtime;
    private final MirageApplication application;
    final LinearLayout status;
    // All three tabs share one display window for the same sign-in event.
    private static String lastNotice;
    private static int lastAttempt;
    private static long statusVisibleUntil;
    private boolean started;
    private final Runnable expire = this::updateNotice;
    final MiuixSteamWelcome welcome;
    private final TextView statusText;
    private final ProgressBar spinner;
    private final Runnable observer = this::render;

    SteamAccessView(SimpleScreen screen, boolean createWelcome) {
        this.screen = screen;
        runtime = SteamRuntime.get(screen);
        application = (MirageApplication) screen.getApplication();
        status = new LinearLayout(screen);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setPadding(screen.dp(14), screen.dp(2), screen.dp(12), screen.dp(2));
        status.setMinimumHeight(screen.dp(34));
        status.setBackground(screen.ripple(screen.getColor(R.color.mirage_info), 0, 0,
                androidx.core.graphics.ColorUtils.setAlphaComponent(screen.getColor(R.color.mirage_accent), 0x12)));
        status.setFocusable(true);
        status.setOnClickListener(view -> screen.openSteamLogin());
        spinner = new ProgressBar(screen, null, android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminateTintList(
                android.content.res.ColorStateList.valueOf(screen.getColor(R.color.mirage_accent)));
        status.addView(spinner, new LinearLayout.LayoutParams(screen.dp(16), screen.dp(16)));
        statusText = screen.text(status, "", MirageType.FOOTNOTE);
        statusText.setTextColor(screen.getColor(R.color.mirage_accent));
        statusText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusText.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        status.setVisibility(View.GONE);

        if (createWelcome) {
            welcome = new MiuixSteamWelcome(screen,
                    () -> openFromWelcome(screen::openSteamLogin),
                    () -> openFromWelcome(screen::openDirectWorkshop),
                    this::dismissWelcome);
            welcome.setVisibility(View.GONE);
        } else {
            welcome = null;
        }
    }

    private void dismissWelcome() {
        application.dismissSteamWelcome();
        if (welcome != null) {
            welcome.setVisibility(View.GONE);
        }
    }

    private void openFromWelcome(Runnable open) {
        dismissWelcome();
        open.run();
    }

    void start() {
        started = true;
        runtime.observe(observer);
        if (!screen.directMode()) {
            runtime.restoreSavedSession(screen);
        }
        render();
    }

    void stop() {
        started = false;
        if (welcome != null) {
            welcome.setVisibility(View.GONE);
        }
        status.removeCallbacks(expire);
        runtime.remove(observer);
    }

    void modeChanged() {
        if (started) {
            updateNotice();
        }
    }

    private void render() {
        if (!started) {
            return;
        }
        updateNotice();
        screen.onSteamStatusChanged();
    }

    private void updateNotice() {
        status.removeCallbacks(expire);
        boolean direct = screen.directMode();
        boolean busy = !direct && runtime.authenticating;
        boolean loggedIn = runtime.core.loggedIn();
        boolean saved = !direct && runtime.hasSavedLogin();
        boolean failed = !busy && !loggedIn && !runtime.authError.isEmpty();
        if (welcome != null) {
            boolean invite = !application.steamWelcomeDismissed() && !busy && !loggedIn
                    && (!saved || failed) && !screen.directWorkshopActivated();
            welcome.setVisibility(invite ? View.VISIBLE : View.GONE);
        }
        if (direct) {
            status.setVisibility(View.GONE);
            return;
        }
        String message = busy ? runtime.loginProgress()
                : loggedIn ? AppLocale.tr("Steam 已登录", "Signed in to Steam")
                : failed ? AppLocale.tr("Steam 登录未完成 · 点此查看", "Steam sign-in incomplete · Tap to view")
                : saved ? AppLocale.tr("Steam 登录待恢复 · 点此管理", "Steam sign-in saved · Tap to manage") : "";
        boolean showStatus = !message.isEmpty();

        if (busy) {
            lastNotice = null;
        } else if (showStatus) {
            int attempt = runtime.loginAttempt();
            long now = SystemClock.elapsedRealtime();
            if (!message.equals(lastNotice) || lastAttempt != attempt) {
                lastNotice = message;
                lastAttempt = attempt;
                var accessibility = screen.getSystemService(AccessibilityManager.class);
                int duration = accessibility != null
                        ? accessibility.getRecommendedTimeoutMillis(4000,
                                AccessibilityManager.FLAG_CONTENT_TEXT | AccessibilityManager.FLAG_CONTENT_CONTROLS)
                        : 4000;
                statusVisibleUntil = now + duration;
            }
            showStatus = statusVisibleUntil > now;
            if (showStatus) {
                status.postDelayed(expire, statusVisibleUntil - now);
            }
        }

        SimpleScreen.setTextIfChanged(statusText, message);
        spinner.setVisibility(busy ? View.VISIBLE : View.GONE);
        status.setVisibility(showStatus ? View.VISIBLE : View.GONE);
    }
}
