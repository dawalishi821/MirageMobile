package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;

import java.lang.ref.WeakReference;
import java.util.Arrays;

import cn.mirage.mobilehelper.protocol.Outbox;
import cn.mirage.mobilehelper.protocol.PairingServer;
import cn.mirage.scene.VideoWallpaperLauncher;
import cn.mirage.scene.VideoWallpaperState;

/** Main application Settings screen organized by usage priority. */
public final class MainActivity extends SimpleScreen {
    private IdentityStore identityStore;
    private DirectWorkshop directWorkshop;
    private PairingService pairingService;
    private final Runnable steamObserver = this::refreshAccountAndTaskStatus;
    private final Runnable updateObserver = this::refreshSoftwareUpdateSection;
    private int videoWallpaperGen;

    private MiuixSettingRow steamRow, directRow, tasksRow, videoWallpaperRow;
    private MiuixSettingRow peerSyncRow, officialTransferRow, checkUpdateRow;
    private MiuixToggle workshopToggle, animatedListPreviewsToggle, autoUpdateToggle, betaUpdateToggle;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }
    @Override boolean observesPairing() { return true; }
    @Override boolean observesWorkshopJob() { return true; }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        header(AppLocale.tr("设置", "Settings"));
        styleSettingsPage();
        identityStore = new IdentityStore(this);
        directWorkshop = new DirectWorkshop(this);

        LinearLayout account = settingsGroup(AppLocale.tr("账号与下载", "Account & Downloads"));
        workshopToggle = new MiuixToggle(
                this,
                AppLocale.tr("创意工坊功能", "Steam Workshop"),
                this::onWorkshopToggleChanged);
        workshopToggle.setSummary(AppLocale.tr(
                "浏览、订阅与下载 Steam 创意工坊壁纸",
                "Browse, subscribe, and download Steam Workshop wallpapers"));
        account.addView(workshopToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        settingsDivider(account);
        steamRow = settingsRow(account, AppLocale.tr("Steam 登录与账号", "Steam Sign-In & Account"), this::openSteamLogin);
        directRow = settingsRow(
                account, AppLocale.tr("免登录工坊下载", "Sign-in-free Workshop Downloads"), this::openDirectWorkshop);
        tasksRow = settingsRow(
                account, AppLocale.tr("任务队列", "Task Queue"), () -> openWorkshopTask(null));

        LinearLayout devices = settingsGroup(AppLocale.tr("壁纸与设备", "Wallpaper & Devices"));
        videoWallpaperRow = settingsRow(devices, AppLocale.tr("桌面动态壁纸", "Live Wallpaper"),
                () -> startActivity(new Intent(this, VideoWallpaperSettingsActivity.class)));
        peerSyncRow = settingsRow(devices, AppLocale.tr("Mirage 设备互传", "Mirage Peer Sync"),
                () -> startActivity(new Intent(this, PeerSyncActivity.class)));
        officialTransferRow = settingsRow(
                devices,
                AppLocale.tr("发送到官方 App", "Send to Official App"),
                this::openOfficialTransfer);

        LinearLayout general = settingsGroup(AppLocale.tr("通用", "General"));
        var appearances = MirageApplication.Appearance.values();
        String[] labels = Arrays.stream(appearances).map(MirageApplication.Appearance::label).toArray(String[]::new);
        MiuixSelect appearance = WallpaperFilters.selector(this, general, AppLocale.tr("外观模式", "Appearance"), labels);
        appearance.setSelection(MirageApplication.Appearance.current(this).ordinal());
        appearance.setOnSelectionChanged(index -> appearances[index].select(this));
        var languages = AppLocale.Language.values();
        String[] languageLabels = Arrays.stream(languages).map(AppLocale.Language::label).toArray(String[]::new);
        MiuixSelect languageSelect = WallpaperFilters.selector(
                this, general, AppLocale.tr("语言", "Language"), languageLabels);
        languageSelect.setSelection(AppLocale.current(this).ordinal());
        languageSelect.setOnSelectionChanged(index -> {
            AppLocale.Language chosen = languages[index];
            if (chosen != AppLocale.current(this)) {
                AppLocale.apply(this, chosen);
            }
        });
        settingsDivider(general);
        animatedListPreviewsToggle = new MiuixToggle(
                this,
                AppLocale.tr("列表动态预览", "Animated List Previews"),
                enabled -> {
                    animatedListPreviewsToggle.setChecked(enabled);
                    MirageApplication.setAnimatedListPreviewsEnabled(this, enabled);
                });
        animatedListPreviewsToggle.setSummary(AppLocale.tr(
                "在创意工坊和已下载列表中自动播放动图与视频预览；关闭后列表显示静态封面，详情预览不受影响",
                "Auto-play animated and video previews in Workshop and Downloads lists; "
                        + "off shows static covers in lists while detail previews still animate"));
        animatedListPreviewsToggle.setChecked(MirageApplication.isAnimatedListPreviewsEnabled(this));
        general.addView(animatedListPreviewsToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        settingsDivider(general);
        settingsRow(
                general, AppLocale.tr("存储管理", "Storage Management"), () ->
                startActivity(new Intent(this, StorageManagementActivity.class)))
                .setSummary(AppLocale.tr("应用缓存、已下载壁纸与引擎资源", "App cache, downloaded wallpapers, and engine assets"));

        LinearLayout softwareUpdate = settingsGroup(AppLocale.tr("软件更新", "Software Update"));
        autoUpdateToggle = new MiuixToggle(this, AppLocale.tr("自动检查更新", "Automatic Update Checks"), enabled -> {
            autoUpdateToggle.setChecked(enabled);
            AppUpdater.get(this).setAutoCheckEnabled(enabled);
        });
        autoUpdateToggle.setSummary(AppLocale.tr(
                "打开应用时最多每 12 小时检查一次，有新版本时会先询问",
                "Checks at most every 12 hours when opening the app and asks before updating"));
        softwareUpdate.addView(autoUpdateToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        betaUpdateToggle = new MiuixToggle(this, AppLocale.tr("接收测试版更新", "Receive Beta Updates"), enabled -> {
            betaUpdateToggle.setChecked(enabled);
            AppUpdater.get(this).setReceiveBetaUpdates(enabled);
        });
        betaUpdateToggle.setSummary(AppLocale.tr(
                "提前体验测试版功能，但可能不够稳定",
                "Get beta builds early; they may be unstable"));
        softwareUpdate.addView(betaUpdateToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        settingsDivider(softwareUpdate);
        checkUpdateRow = settingsRow(softwareUpdate, AppLocale.tr("立即检查更新", "Check for Updates"),
                () -> AppUpdater.get(this).onUpdateRowClicked(this));

        LinearLayout about = settingsGroup(null);
        settingsRow(about, AppLocale.tr("关于", "About"), () -> startActivity(new Intent(this, AboutActivity.class)))
                .setRightText(appVersionName());

        refreshAccountAndTaskStatus();
        refreshVideoWallpaperStatus();
        refreshPeerSyncStatus();
        refreshOfficialTransferStatus();
        refreshSoftwareUpdateSection();
    }

    @Override protected void onStart() {
        super.onStart();
        SteamRuntime.get(this).observe(steamObserver);
        AppUpdater.get(this).observe(updateObserver);
        refreshSoftwareUpdateSection();
    }

    @Override protected void onStop() {
        AppUpdater.get(this).removeObserver(updateObserver);
        SteamRuntime.get(this).remove(steamObserver);
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        refreshAccountAndTaskStatus();
        refreshVideoWallpaperStatus();
        refreshPeerSyncStatus();
        refreshOfficialTransferStatus();
        refreshSoftwareUpdateSection();
        if (animatedListPreviewsToggle != null) {
            animatedListPreviewsToggle.setChecked(MirageApplication.isAnimatedListPreviewsEnabled(this));
        }
    }

    private void refreshVideoWallpaperStatus() {
        if (videoWallpaperRow == null || isDestroyed()) {
            return;
        }
        final int token = ++videoWallpaperGen;
        final android.content.Context appCtx = getApplicationContext();
        final WeakReference<MainActivity> selfRef = new WeakReference<>(this);
        try {
            SteamRuntime.get(appCtx).disk.execute(() -> {
                VideoWallpaperState state = VideoWallpaperState.load(appCtx);
                boolean hasSource = state.hasValidSource();
                boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx);
                MainActivity self = selfRef.get();
                if (self == null || self.isDestroyed()) {
                    return;
                }
                self.runOnUiThread(() -> {
                    MainActivity ui = selfRef.get();
                    if (ui == null || ui.isDestroyed() || token != ui.videoWallpaperGen
                            || ui.videoWallpaperRow == null) {
                        return;
                    }
                    String title = state.getTitle().isEmpty() ? state.getWallpaperId() : state.getTitle();
                    String summaryTitle = ui.getString(VideoWallpaperApplier.typeNameRes(state.getWallpaperType()))
                            + " · " + title;
                    if (active && hasSource) {
                        ui.videoWallpaperRow.setRightText(AppLocale.tr("运行中", "Active"));
                        ui.videoWallpaperRow.setSummary(summaryTitle);
                    } else if (active) {
                        ui.videoWallpaperRow.setRightText(AppLocale.tr("已启用", "Enabled"));
                        ui.videoWallpaperRow.setSummary(AppLocale.tr("尚未选择桌面壁纸", "No live wallpaper selected"));
                    } else if (hasSource) {
                        ui.videoWallpaperRow.setRightText(AppLocale.tr("已就绪", "Ready"));
                        ui.videoWallpaperRow.setSummary(summaryTitle + AppLocale.tr("（点击启用）", " (Tap to enable)"));
                    } else {
                        ui.videoWallpaperRow.setRightText(AppLocale.tr("未启用", "Off"));
                        ui.videoWallpaperRow.setSummary(
                                AppLocale.tr(
                                "将视频、场景或网页壁纸直接设为系统动态壁纸",
                                "Run Video, Scene, or Web wallpapers directly as live wallpaper"));
                    }
                });
            });
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
    }

    @Override void onDownloadModeChanged() {
        refreshAccountAndTaskStatus();
    }

    @Override void onWorkshopJobChanged(WorkshopTasks.Job job) {
        refreshTasksRow();
    }

    @Override void onPairingChanged(PairingService service) {
        this.pairingService = service;
        refreshPeerSyncStatus();
        refreshOfficialTransferStatus();
        refreshTasksRow();
    }

    private void onWorkshopToggleChanged(boolean enable) {
        if (!enable) {
            WorkshopConsent.setEnabled(this, false);
            WorkshopService.pauseActiveDownload();
            refreshAccountAndTaskStatus();
            return;
        }
        workshopToggle.setChecked(false);
        WorkshopConsent.showDialog(
                this,
                false,
                () -> {
                    if (!isDestroyed()) {
                        refreshAccountAndTaskStatus();
                    }
                },
                () -> {
                    if (!isDestroyed()) {
                        refreshAccountAndTaskStatus();
                    }
                });
    }

    private void refreshAccountAndTaskStatus() {
        if (steamRow == null) {
            return;
        }
        boolean workshopEnabled = WorkshopConsent.isEnabled(this);
        if (workshopToggle != null) {
            workshopToggle.setChecked(workshopEnabled);
        }
        if (!workshopEnabled) {
            steamRow.setVisibility(View.GONE);
            directRow.setVisibility(View.GONE);
            tasksRow.setTitle(AppLocale.tr("任务队列", "Task Queue"));
            refreshTasksRow();
            return;
        }
        steamRow.setVisibility(View.VISIBLE);
        tasksRow.setTitle(AppLocale.tr("任务队列", "Task Queue"));
        SteamRuntime steam = SteamRuntime.get(this);
        if (directMode()) {
            steamRow.setRightText(AppLocale.tr("免登录模式", "Sign-in-free"));
            steamRow.setSummary(AppLocale.tr("当前使用免登录工坊下载", "Using sign-in-free Workshop downloads"));
        } else if (steam.core.loggedIn()) {
            String acct = steam.core.account();
            steamRow.setRightText(acct.isEmpty() ? AppLocale.tr("已登录", "Signed in") : acct);
            steamRow.setSummary(AppLocale.tr("已连接 Steam", "Connected to Steam"));
        } else if (steam.authenticating) {
            steamRow.setRightText(AppLocale.tr("连接中…", "Connecting…"));
            steamRow.setSummary(steam.loginProgress());
        } else if (steam.hasSavedLogin()) {
            steamRow.setRightText(AppLocale.tr("已保存登录", "Saved sign-in"));
            steamRow.setSummary(AppLocale.tr("点击查看或管理账号", "Tap to view or manage account"));
        } else {
            steamRow.setRightText(AppLocale.tr("未登录", "Not signed in"));
            steamRow.setSummary(
                    AppLocale.tr("登录后可同步订阅与下载工坊壁纸", "Sign in to sync subscriptions and download Workshop items"));
        }

        boolean directConfigured = DirectWorkshop.available();
        boolean rawDirectEnabled = directWorkshop != null && directWorkshop.rawModeEnabled();
        if (!directConfigured && !rawDirectEnabled) {
            directRow.setVisibility(View.GONE);
        } else {
            directRow.setVisibility(View.VISIBLE);
            if (!directConfigured) {
                directRow.setRightText(AppLocale.tr("需切回 Steam", "Switch to Steam"));
                directRow.setSummary(AppLocale.tr(
                        "此版本未配置免登录下载，点击切回 Steam",
                        "Not configured in this build; tap to switch back to Steam"));
            } else if (directMode() && directWorkshopActivated()) {
                directRow.setRightText(AppLocale.tr("已开启", "On"));
                directRow.setSummary(null);
            } else if (directWorkshopActivated()) {
                directRow.setRightText(AppLocale.tr("已激活（未开启）", "Activated (Off)"));
                directRow.setSummary(null);
            } else {
                directRow.setRightText(AppLocale.tr("未激活", "Not activated"));
                directRow.setSummary(null);
            }
        }

        refreshTasksRow();
    }

    private void refreshTasksRow() {
        if (tasksRow == null) {
            return;
        }
        PeerSyncService peerSvc = PeerSyncService.activeInstance();
        PeerSyncService.TransferSnapshot peerSnap = peerSvc == null ? null : peerSvc.transferSnapshot();
        int peerQueued = peerSvc == null ? 0 : peerSvc.queuedTransferCount();
        int peerFailed = peerSvc == null ? 0 : peerSvc.failedTransferCount();
        Outbox.Job officialJob = pairingService == null ? null : pairingService.job();
        int officialQueued = pairingService == null ? 0 : pairingService.queuedTransferCount();
        int officialFailed = pairingService == null ? 0 : pairingService.failedTransferCount();

        WorkshopTasks.TaskSnapshot snap = WorkshopTasks.snapshot(this);
        WorkshopTasks.Job downloadJob = snap.downloadCurrent();
        WorkshopTasks.Job conversionJob = snap.conversionCurrent();
        WorkshopTasks.Job bakeJob = snap.bakeCurrent();
        WorkshopTasks.Job runningJob = activeJobByState("RUNNING", downloadJob, conversionJob, bakeJob);
        if (runningJob != null) {
            WorkshopTaskProgress.trackRunning(runningJob.progressKey(), WorkshopService.running(runningJob));
            tasksRow.setRightText(AppLocale.tr("进行中", "Running"));
            tasksRow.setSummary(runningJob.title);
            return;
        }
        if (peerSnap != null && peerSnap.active) {
            tasksRow.setRightText(peerQueued > 0
                    ? AppLocale.trf("传输中 +%d", "Transferring +%d", peerQueued)
                    : AppLocale.tr("传输中", "Transferring"));
            tasksRow.setSummary(peerSnap.title);
            return;
        }
        if (officialJob != null && officialJob.active()) {
            tasksRow.setRightText(officialQueued > 0
                    ? AppLocale.trf("传输中 +%d", "Transferring +%d", officialQueued)
                    : AppLocale.tr("传输中", "Transferring"));
            tasksRow.setSummary(officialJob.title);
            return;
        }
        WorkshopTasks.Job pausedJob = activeJobByState("PAUSED", downloadJob, conversionJob, bakeJob);
        if (pausedJob != null) {
            tasksRow.setRightText(AppLocale.tr("已暂停", "Paused"));
            tasksRow.setSummary(pausedJob.title);
            return;
        }
        int totalFailures = snap.totalFailures() + peerFailed + officialFailed;
        WorkshopTasks.Job failedJob = activeJobByState("FAILED", downloadJob, conversionJob, bakeJob);
        if (failedJob == null && snap.hasFailures()) {
            failedJob = !snap.bakeFailed().isEmpty() ? snap.bakeFailed().get(0)
                    : !snap.conversionFailed().isEmpty() ? snap.conversionFailed().get(0)
                    : snap.downloadFailed().get(0);
        }
        if (failedJob != null || totalFailures > 0) {
            int count = Math.max(1, totalFailures);
            tasksRow.setRightText(count > 1
                    ? AppLocale.trf("有失败任务 (%d)", "Failed (%d)", count)
                    : AppLocale.tr("有失败任务", "Failed"));
            tasksRow.setSummary(failedJob != null ? failedJob.title : null);
            return;
        }
        int queuedTotal = snap.totalQueued() + peerQueued + officialQueued;
        if (queuedTotal > 0) {
            tasksRow.setRightText(AppLocale.trf("排队中 %d 项", "%d queued", queuedTotal));
            tasksRow.setSummary(null);
        } else {
            tasksRow.setRightText(AppLocale.tr("无任务", "Idle"));
            tasksRow.setSummary(null);
        }
    }

    private static WorkshopTasks.Job activeJobByState(String category, WorkshopTasks.Job... jobs) {
        for (WorkshopTasks.Job job : jobs) {
            if (matchesCategory(job, category)) {
                return job;
            }
        }
        return null;
    }

    private static boolean matchesCategory(WorkshopTasks.Job job, String category) {
        if (job == null) {
            return false;
        }
        return switch (category) {
            case "RUNNING" -> job.running();
            case "PAUSED" -> job.paused();
            case "FAILED" -> job.failed();
            default -> false;
        };
    }

    private void refreshPeerSyncStatus() {
        if (peerSyncRow == null || isDestroyed()) {
            return;
        }
        PeerSyncService svc = PeerSyncService.activeInstance();
        int trustedCount = new SyncIdentityStore(this).list().size();
        if (svc != null && svc.isRunning()) {
            PeerSyncService.TransferSnapshot snap = svc.transferSnapshot();
            int queued = svc.queuedTransferCount();
            if (snap != null && snap.active) {
                String queueHint = queued > 0 ? AppLocale.trf(" · 排队 +%d", " · +%d queued", queued) : "";
                peerSyncRow.setSummary(AppLocale.trf(
                        snap.incoming ? "正在接收：%s" : "正在发送：%s",
                        snap.incoming ? "Receiving: %s" : "Sending: %s",
                        snap.title) + queueHint);
            } else {
                peerSyncRow.setSummary(AppLocale.trf("已信任 %d 台设备", "%d trusted device(s)", trustedCount));
            }
            peerSyncRow.setRightText(AppLocale.tr("运行中", "Running"));
        } else {
            peerSyncRow.setSummary(AppLocale.trf("已信任 %d 台设备", "%d trusted device(s)", trustedCount));
            peerSyncRow.setRightText("");
        }
    }

    private void refreshOfficialTransferStatus() {
        if (officialTransferRow == null || identityStore == null) {
            return;
        }
        Outbox.Job job = pairingService == null ? null : pairingService.job();
        int queued = pairingService == null ? 0 : pairingService.queuedTransferCount();
        if (job != null && job.active()) {
            String queueHint = queued > 0 ? AppLocale.trf(" · 排队 +%d", " · +%d queued", queued) : "";
            officialTransferRow.setSummary(AppLocale.trf("正在传输：%s", "Sending: %s", job.title) + queueHint);
            officialTransferRow.setRightText(job.state == Outbox.State.IMPORTING
                    ? AppLocale.tr("导入中", "Importing")
                    : (int) (job.sent * 100 / Math.max(1, job.size)) + "%");
            return;
        }
        PairingServer server = pairingService == null ? null : pairingService.server();
        boolean running = server != null && server.isRunning();
        boolean resumable = job != null && job.state == Outbox.State.WAITING && !running;
        if (job != null && (resumable || job.retryable())) {
            officialTransferRow.setSummary(AppLocale.trf("待继续传输：%s", "Pending transfer: %s", job.title));
            officialTransferRow.setRightText(AppLocale.tr("待处理", "Pending"));
            return;
        }
        if (pairingService != null && pairingService.hasConnectedDevice()) {
            officialTransferRow.setSummary(
                    AppLocale.tr("官方 App 已连接，可发送 MPKG 壁纸", "Official app connected and ready for MPKG transfer"));
            officialTransferRow.setRightText(AppLocale.tr("已连接", "Connected"));
            return;
        }
        if (running) {
            officialTransferRow.setSummary(pairingService.status());
            officialTransferRow.setRightText(AppLocale.tr("配对中", "Pairing"));
            return;
        }
        int pairedCount = pairingService != null
                ? pairingService.targets().size() : identityStore.targets().size();
        officialTransferRow.setSummary(
                AppLocale.tr(
                "通过 Wi-Fi 向官方 Wallpaper Engine 传输壁纸",
                "Transfer wallpapers via Wi-Fi to the official Wallpaper Engine app"));
        officialTransferRow.setRightText(pairedCount > 0
                ? AppLocale.trf("已配对 %d 台", "%d paired", pairedCount)
                : AppLocale.tr("未配对", "Not paired"));
    }

    private void refreshSoftwareUpdateSection() {
        if (isDestroyed() || isFinishing()) {
            return;
        }
        AppUpdater updater = AppUpdater.get(this);
        if (autoUpdateToggle != null) {
            autoUpdateToggle.setChecked(updater.isAutoCheckEnabled());
        }
        if (betaUpdateToggle != null) {
            betaUpdateToggle.setChecked(updater.isReceiveBetaUpdates());
            betaUpdateToggle.setEnabled(!updater.isBusy());
        }
        if (checkUpdateRow != null) {
            checkUpdateRow.setSummary(updater.statusText());
            checkUpdateRow.setRightText(updater.badgeText(null));
            checkUpdateRow.setEnabled(!updater.isChecking());
        }
    }

    private String appVersionName() {
        try {
            String versionName = AppUpdater.queryPackageInfo(this).versionName;
            return versionName == null ? "" : versionName;
        } catch (PackageManager.NameNotFoundException ignored) {
            return "";
        }
    }
}
