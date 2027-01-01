package cn.mirage.mobilehelper;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import cn.mirage.steam.SteamCore;
import cn.mirage.steam.SteamLoginError;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

final class SteamRuntime {
    private enum ManualLoginPrep {
        ABORT,
        READY,
        SWITCH_FROM_DIRECT
    }

    private static volatile SteamRuntime instance;
    static synchronized SteamRuntime get(Context context) {
        if (instance == null) {
            instance = new SteamRuntime(context.getApplicationContext());
        }
        return instance;
    }

    static boolean isBusyIfCreated() {
        SteamRuntime current = instance;
        return current != null && (current.authenticating || current.restoring || current.loggingOut);
    }

    static ExecutorService diskExecutorIfCreated() {
        SteamRuntime current = instance;
        return current != null ? current.disk : null;
    }

    final SteamCore core;
    private final Context appContext;
    private final DirectWorkshop direct;
    private final SteamCredentials credentials;
    final ExecutorService requests = MirageExecutors.fixedDaemonExecutor(2, "mirage-steam-net");
    final ExecutorService disk = MirageExecutors.singleDaemonExecutor("mirage-local-disk");
    private final ExecutorService auth = MirageExecutors.singleDaemonExecutor("mirage-steam-auth");
    private volatile Future<?> authTask;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Runnable> observers = new CopyOnWriteArraySet<>();
    private final AtomicInteger generation = new AtomicInteger();
    record GuardCode(String kind, String hint, boolean incorrect, CompletableFuture<String> answer) {
        boolean email() { return "email".equals(kind); }
        boolean pending() { return !answer.isDone(); }
    }
    volatile String qr = "", authError = "";
    volatile boolean authBlockedByDownload;
    volatile GuardCode code;
    volatile CompletableFuture<Boolean> confirmation;
    volatile boolean authenticating;
    volatile boolean restoring;
    volatile boolean loggingOut;
    private volatile long lastAutomaticRestore = -1;
    private boolean guestMode;
    private volatile boolean restoreAfterModeChange;
    private boolean switchingForManualLogin;

    private SteamRuntime(Context context) {
        appContext = context;
        direct = new DirectWorkshop(context);
        credentials = new SteamCredentials(context);
        core = new SteamCore(credentials, ignored -> changed());
        guestMode = direct.enabled();
        core.setGuestOnly(guestMode);
    }
    void observe(Runnable observer) { observers.add(observer); }
    void remove(Runnable observer) { observers.remove(observer); }
    void changed() {
        main.post(() -> {
            for (Runnable observer : observers) {
                observer.run();
            }
        });
    }

    int loginAttempt() { return generation.get(); }
    boolean hasSavedLogin() { return credentials.exists(); }

    synchronized void downloadModeChanged(Context context) {
        boolean guest = direct.enabled();
        if (guest == guestMode) {
            return;
        }
        WorkshopTasks.invalidateBatchStart(WorkshopTasks.taskPreferences(appContext), guestMode);
        guestMode = guest;
        core.setGuestOnly(guest);
        boolean manualLogin = switchingForManualLogin && !guest;
        Context app = context.getApplicationContext();
        main.post(() -> {
            if (direct.enabled() != guest) {
                return;
            }
            if (!manualLogin) {
                cancelPendingAuth();
            }
            lastAutomaticRestore = -1;
            restoreAfterModeChange = !guest && !manualLogin;
            try { WorkshopTasks.pauseInactiveDownloadForMode(app, guest); }
            catch (RuntimeException error) { Log.e("MirageWorkshop", "Could not save a paused download", error); }
            WorkshopService.downloadModeChanged();
            restoreAfterDownloadModeChange(app);
        });
    }

    void restoreAfterDownloadModeChange(Context context) {
        if (restoreAfterModeChange && !WorkshopService.usingDownloadChannel()) {
            restoreAfterModeChange = false;
            restoreSavedSession(context);
        } else {
            scheduleSteamDownloads(context);
        }
    }

    synchronized void restoreSavedSession(Context context) {
        long now = SystemClock.elapsedRealtime();
        if (core.loggedIn()) {
            scheduleSteamDownloads(context);
            return;
        }
        if (direct.enabled() || authenticating || !hasSavedLogin()
                || (lastAutomaticRestore >= 0 && now - lastAutomaticRestore < 30_000)
                || WorkshopService.usingDownloadChannel()) {
            return;
        }
        lastAutomaticRestore = now;
        restore(context);
    }

    private void scheduleSteamDownloads(Context context) {
        if (!authenticating && core.loggedIn()) {
            WorkshopService.scheduleSteamDownloads(context);
        }
    }

    String loginProgress() {
        if (loggingOut) {
            return AppLocale.tr("正在退出 Steam…", "Signing out of Steam…");
        }
        if (restoring) {
            return AppLocale.tr("正在恢复 Steam 登录…", "Restoring Steam session…");
        }
        var pendingCode = code;
        var pendingConfirmation = confirmation;
        if (pendingCode != null && pendingCode.pending()) {
            return pendingCode.email()
                    ? AppLocale.tr("等待 Steam 邮箱验证码…", "Waiting for Steam email code…")
                    : AppLocale.tr("等待 Steam Guard 验证码…", "Waiting for Steam Guard code…");
        }
        String state = core.state();
        if (pendingCode != null && core.isVerifyingOrWaitingResult()) {
            return AppLocale.tr("正在提交 Steam 验证码…", "Submitting Steam verification code…");
        }
        if (pendingConfirmation != null && !pendingConfirmation.isDone()) {
            return AppLocale.tr("等待 Steam 手机令牌确认…", "Waiting for Steam mobile confirmation…");
        }
        if (!qr.isEmpty()) {
            return AppLocale.tr("等待 Steam 扫码确认…", "Waiting for QR code confirmation…");
        }
        return core.isInProgress() ? state : AppLocale.tr("正在连接 Steam…", "Connecting to Steam…");
    }

    // Worker callbacks can arrive after a cancellation or a second login. Publish on the UI
    // thread so comparing the attempt and replacing its prompt is one operation.
    private void publish(int request, Runnable update) {
        main.post(() -> {
            if (request == generation.get()) {
                update.run();
                changed();
            }
        });
    }

    synchronized void login(Context context, String username, String password, boolean useQr) {
        final ManualLoginPrep prep = prepareManualLogin();
        if (prep == ManualLoginPrep.ABORT) {
            return;
        }
        final boolean switchDirect = prep == ManualLoginPrep.SWITCH_FROM_DIRECT;
        authenticating = true;
        restoring = false;
        authBlockedByDownload = false;
        authError = "";
        qr = "";
        int request = generation.incrementAndGet();
        changed();
        Context app = context.getApplicationContext();
        try {
            authTask = auth.submit(() -> {
                try {
                    if (request != generation.get()) {
                        return;
                    }
                    // Manual login can replace the account. Restoring a saved session should
                    // instead preserve queued foreground retries across process restarts.
                    WorkshopTasks.invalidateBatchStart(WorkshopTasks.taskPreferences(appContext));
                    if (switchDirect && !disableDirectModeOnWorker()) {
                        return;
                    }
                    if (request != generation.get()) {
                        return;
                    }
                    SteamCore.AuthUi ui = new SteamCore.AuthUi() {
                        @Override public CompletableFuture<String> code(String kind, String hint, boolean incorrect) {
                            CompletableFuture<String> pending = new CompletableFuture<>();
                            main.post(() -> {
                                if (request == generation.get()) {
                                    code = new GuardCode(kind, hint, incorrect, pending);
                                    changed();
                                } else {
                                    pending.cancel(false);
                                }
                            });
                            return pending;
                        }
                        @Override public CompletableFuture<Boolean> confirm() {
                            CompletableFuture<Boolean> pending = new CompletableFuture<>();
                            main.post(() -> {
                                if (request == generation.get()) {
                                    confirmation = pending;
                                    changed();
                                } else {
                                    pending.cancel(false);
                                }
                            });
                            return pending;
                        }
                        @Override public void qr(String url) { publish(request, () -> qr = url); }
                    };
                    if (useQr) {
                        core.loginQr(ui);
                    } else {
                        core.loginPassword(username.trim(), password, ui);
                    }
                } catch (Exception error) {
                    publish(request, () -> {
                        authBlockedByDownload = false;
                        authError = SteamLoginError.describe(error);
                    });
                } finally {
                    publish(request, () -> {
                        authenticating = false;
                        qr = "";
                        code = null;
                        confirmation = null;
                        scheduleSteamDownloads(app);
                    });
                }
            });
        } catch (RuntimeException submitError) {
            authenticating = false;
            authBlockedByDownload = false;
            authError = SteamLoginError.describe(submitError);
            changed();
            throw submitError;
        }
    }
    synchronized void restore(Context context) {
        if (authenticating || !canChangeLogin()) {
            return;
        }
        authenticating = true;
        startRestore(context, false);
    }
    synchronized void restoreFromAccountPage(Context context) {
        final ManualLoginPrep prep = prepareManualLogin();
        if (prep != ManualLoginPrep.ABORT) {
            startRestore(context, prep == ManualLoginPrep.SWITCH_FROM_DIRECT);
        }
    }
    private void startRestore(Context context, boolean switchFromDirect) {
        authenticating = true;
        restoring = true;
        authBlockedByDownload = false;
        authError = "";
        int request = generation.incrementAndGet();
        changed();
        Context app = context.getApplicationContext();
        try {
            authTask = auth.submit(() -> {
                try {
                    if (request != generation.get()) {
                        return;
                    }
                    if (switchFromDirect && !disableDirectModeOnWorker()) {
                        return;
                    }
                    if (request != generation.get()) {
                        return;
                    }
                    core.restoreLogin();
                } catch (Exception error) {
                    publish(request, () -> {
                        authBlockedByDownload = false;
                        authError = SteamLoginError.describe(error);
                    });
                } finally {
                    publish(request, () -> {
                        restoring = false;
                        authenticating = false;
                        scheduleSteamDownloads(app);
                    });
                }
            });
        } catch (RuntimeException submitError) {
            restoring = false;
            authenticating = false;
            authBlockedByDownload = false;
            authError = SteamLoginError.describe(submitError);
            changed();
            throw submitError;
        }
    }

    /** Checks preconditions on the caller thread without performing disk I/O. */
    private synchronized ManualLoginPrep prepareManualLogin() {
        if (authenticating) {
            return ManualLoginPrep.ABORT;
        }
        if (WorkshopService.usingDownloadChannel()) {
            authBlockedByDownload = true;
            authError = AppLocale.tr("请先暂停下载，再切换 Steam 登录", "Pause active downloads before switching Steam sign-in");
            changed();
            return ManualLoginPrep.ABORT;
        }
        authenticating = true;
        return direct.enabled() ? ManualLoginPrep.SWITCH_FROM_DIRECT : ManualLoginPrep.READY;
    }

    private boolean disableDirectModeOnWorker() {
        synchronized (this) {
            if (!direct.enabled()) {
                return true;
            }
            switchingForManualLogin = true;
        }
        try {
            direct.setEnabled(false);
            return true;
        } catch (java.io.IOException error) {
            int req = generation.get();
            publish(req, () -> {
                authBlockedByDownload = false;
                authError = error.getMessage();
            });
            return false;
        } finally {
            synchronized (this) {
                switchingForManualLogin = false;
            }
        }
    }
    private boolean canChangeLogin() {
        if (direct.enabled()) {
            authBlockedByDownload = false;
            authError = SteamCore.accountRequiredMessage();
            changed();
            return false;
        }
        if (!WorkshopService.usingDownloadChannel()) {
            return true;
        }
        authBlockedByDownload = true;
        authError = AppLocale.tr("请先暂停下载，再切换 Steam 登录", "Pause active downloads before switching Steam sign-in");
        changed();
        return false;
    }

    synchronized void clearDownloadBlockIfIdle() {
        if (authBlockedByDownload && !WorkshopService.usingDownloadChannel()) {
            authBlockedByDownload = false;
            authError = "";
            changed();
        }
    }
    synchronized void cancel() {
        core.cancelLogin();
        cancelPendingAuth();
    }
    private synchronized void cancelPendingAuth() {
        generation.incrementAndGet();
        if (authTask != null) {
            authTask.cancel(true);
        }
        var pending = code;
        var approval = confirmation;
        if (pending != null) {
            pending.answer().cancel(true);
        }
        if (approval != null) {
            approval.cancel(true);
        }
        restoring = false;
        authenticating = false;
        loggingOut = false;
        authBlockedByDownload = false;
        authError = "";
        qr = "";
        code = null;
        confirmation = null;
        changed();
    }
    synchronized void logout() {
        if (authenticating || !canChangeLogin()) {
            return;
        }
        cancel();
        authenticating = true;
        loggingOut = true;
        authBlockedByDownload = false;
        authError = "";
        int request = generation.incrementAndGet();
        changed();
        authTask = auth.submit(() -> {
            try {
                if (request != generation.get()) {
                    return;
                }
                WorkshopTasks.invalidateBatchStart(WorkshopTasks.taskPreferences(appContext));
                core.logout();
            } catch (Exception error) {
                publish(request, () -> {
                    authBlockedByDownload = false;
                    authError = AppLocale.tr("无法清除登录记录，请重试", "Failed to clear sign-in record; please retry");
                });
            } finally {
                publish(request, () -> { loggingOut = false; authenticating = false; });
            }
        });
    }
}
