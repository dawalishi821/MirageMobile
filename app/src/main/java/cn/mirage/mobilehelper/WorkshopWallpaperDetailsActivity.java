package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.InputType;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.scene.ScenePreviewActivity;
import cn.mirage.scene.WallpaperBakeState;
import cn.mirage.steam.SteamCore;
import cn.mirage.steam.WorkshopItem;

import java.util.Collections;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

public class WorkshopWallpaperDetailsActivity extends SimpleScreen {
    private static final int COMMENT_PAGE_SIZE = 12;
    private static final AtomicInteger SUBSCRIPTION_VERSION = new AtomicInteger();

    static int subscriptionVersion() {
        return SUBSCRIPTION_VERSION.get();
    }

    static void bumpSubscriptionVersion() {
        SUBSCRIPTION_VERSION.incrementAndGet();
    }

    /** Retains loaded wallpaper details, subscription state, and comment draft across configuration changes. */
    public static final class DetailsModel extends androidx.lifecycle.ViewModel {
        String itemId = "";
        WorkshopItem item;
        Boolean subscribed;
        boolean loggedIn;
        String account = "";
        String commentDraft = "";

        boolean matches(String id, boolean isLoggedIn, String currentAccount) {
            return item != null && itemId.equals(id) && loggedIn == isLoggedIn
                    && java.util.Objects.equals(account, currentAccount);
        }

        void clearCache() {
            item = null;
            subscribed = null;
        }
    }

    private boolean twoPaneMode;
    private ScrollView leftPaneScroll;
    private ScrollView rightPaneScroll;
    private LinearLayout leftPaneBody;
    private LinearLayout rightPaneBody;
    private DetailsModel model;
    private SteamRuntime runtime;
    private DownloadedWallpaperActions.ApplyPreviewFlow applyPreview;
    private final WorkshopImages images = new WorkshopImages();
    private final Rect visibleTile = new Rect();
    private PreviewMotion previewMotion;
    private String id;
    private ImageView detailPreview;
    private FrameLayout previewFrame;
    private TextView titleView;
    private WorkshopTaskProgress progressOverlay;
    private WallpaperBakeState activeBakeState = new WallpaperBakeState();
    private MiuixButton primaryAction;
    private MiuixButton detailSend;
    private LinearLayout sceneRow;
    private AuthorSection detailAuthor;
    private Runnable resumeDetailPreview;
    private final Runnable steamChanged = this::onSteamStatusChanged;
    private Future<?> pending, commentRequest, postCommentRequest, subscribeRequest, localCheckRequest;
    private MiuixDialog activeDialog;
    private int request, commentGeneration, localCheckGeneration;
    private boolean previewActive, downloadRequested, metadataFailed, subscriptionTouched, localPreviewFinished;
    private boolean loadedLoggedIn, localStateLoaded;
    private String loadedAccount = "";
    private String requestedPreview = "", requestedAnimated = "";
    private String lastDetailTaskKey = "";
    private Boolean subscribed;
    private WorkshopItem item;
    private WorkshopTasks.Downloaded localItem;
    private MirageSceneEntry.Target localSceneTarget;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean observesWorkshopJob() { return true; }
    @Override boolean observesBakeState() { return true; }

    @Override BottomNavigation.Tab bottomTab() {
        return BottomNavigation.originTab(getIntent(), BottomNavigation.Tab.WORKSHOP);
    }

    boolean isDownloadedDetail() { return false; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!WorkshopConsent.isEnabled(this)) {
            finish();
            return;
        }
        runtime = SteamRuntime.get(this);
        applyPreview = new DownloadedWallpaperActions.ApplyPreviewFlow(this, runtime.disk, null);
        model = new androidx.lifecycle.ViewModelProvider(this).get(DetailsModel.class);
        twoPaneMode = WindowLayout.usesTwoPaneDetails(this);
        if (twoPaneMode) {
            setupTwoPaneLayout();
            previewMotion = new PreviewMotion(leftPaneScroll, this::updatePreview);
        } else {
            setBodyMaxWidthDp(WindowLayout.SETTINGS_MAX_WIDTH_DP);
            previewMotion = new PreviewMotion(scroll, this::updatePreview);
        }
        id = getIntent().getStringExtra("id");
        try { SteamCore.parseId(id); }
        catch (IllegalArgumentException invalid) { finish(); return; }
        header(AppLocale.tr("壁纸详情", "Wallpaper Details"));
        setHeaderBack(true);
        loadDetails();
    }

    private void setupTwoPaneLayout() {
        FrameLayout splitWrapper = new FrameLayout(this);
        splitWrapper.setBackgroundColor(getColor(R.color.mirage_page));

        ConstrainedLinearLayout splitRoot = new ConstrainedLinearLayout(this);
        splitRoot.setOrientation(LinearLayout.HORIZONTAL);
        splitRoot.setMaxWidthPx(dp(WindowLayout.TWO_PANE_MAX_WIDTH_DP));
        FrameLayout.LayoutParams splitLp = new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT);
        splitLp.gravity = Gravity.CENTER_HORIZONTAL;
        splitWrapper.addView(splitRoot, splitLp);

        leftPaneScroll = new ScrollView(this);
        leftPaneScroll.setFillViewport(true);
        leftPaneScroll.setBackgroundColor(getColor(R.color.mirage_page));
        leftPaneBody = new LinearLayout(this);
        leftPaneBody.setOrientation(LinearLayout.VERTICAL);
        leftPaneBody.setPadding(dp(MirageSpace.L), dp(MirageSpace.M), dp(MirageSpace.L), dp(MirageSpace.XL));
        leftPaneScroll.addView(leftPaneBody, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        splitRoot.addView(leftPaneScroll, new LinearLayout.LayoutParams(0, MATCH_PARENT, 0.42f));

        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.mirage_divider));
        splitRoot.addView(divider, new LinearLayout.LayoutParams(dp(1), MATCH_PARENT));

        rightPaneScroll = new ScrollView(this);
        rightPaneScroll.setFillViewport(true);
        rightPaneScroll.setBackgroundColor(getColor(R.color.mirage_page));
        rightPaneBody = new LinearLayout(this);
        rightPaneBody.setOrientation(LinearLayout.VERTICAL);
        rightPaneBody.setPadding(dp(MirageSpace.L), dp(MirageSpace.M), dp(MirageSpace.L), dp(MirageSpace.XL));
        rightPaneScroll.addView(rightPaneBody, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        splitRoot.addView(rightPaneScroll, new LinearLayout.LayoutParams(0, MATCH_PARENT, 0.58f));

        setCustomViewportContent(splitWrapper, leftPaneScroll, rightPaneScroll);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!WorkshopConsent.isEnabled(this)) {
            finish();
            return;
        }
        runtime.observe(steamChanged);
        onSteamStatusChanged();
    }

    @Override protected void onStop() {
        runtime.remove(steamChanged);
        super.onStop();
    }

    @Override void onWorkshopJobChanged(WorkshopTasks.Job job) {
        updateTaskProgress();
        updateActionStates();
        String key = taskStateKeyForCurrentItem();
        if (!key.equals(lastDetailTaskKey)) {
            lastDetailTaskKey = key;
            refreshLocalState();
        }
    }

    @Override void onBakeStateChanged(WallpaperBakeState state) {
        activeBakeState = state != null ? state : new WallpaperBakeState();
        updateTaskProgress();
    }

    @Override void onSteamStatusChanged() {
        if (isFinishing() || directMode()) {
            return;
        }
        boolean loggedIn = runtime.core.loggedIn();
        String currentAccount = loggedIn ? runtime.core.account() : "";
        boolean accountChanged = loggedIn != loadedLoggedIn || (loggedIn && !currentAccount.equals(loadedAccount));
        if (accountChanged || (metadataFailed && item == null && loggedIn)) {
            loadDetails();
        }
    }

    @Override void onDownloadModeChanged() {
        if (isFinishing()) {
            return;
        }
        if (model != null) {
            model.clearCache();
        }
        loadDetails();
    }

    @Override protected void onResume() {
        super.onResume();
        previewActive = true;
        images.resume();
        if (detailAuthor != null) {
            detailAuthor.resumeAvatar();
        }
        refreshLocalState();
        updateActionStates();
        schedulePreview();
    }

    @Override protected void onPause() {
        previewActive = false;
        previewMotion.reset();
        images.pause();
        updatePreview();
        super.onPause();
    }

    @Override protected void onDestroy() {
        request++;
        commentGeneration++;
        localCheckGeneration++;
        previewMotion.reset();
        if (pending != null) {
            pending.cancel(true);
        }
        if (commentRequest != null) {
            commentRequest.cancel(true);
        }
        if (postCommentRequest != null) {
            postCommentRequest.cancel(true);
        }
        if (subscribeRequest != null) {
            subscribeRequest.cancel(true);
        }
        if (localCheckRequest != null) {
            localCheckRequest.cancel(true);
        }
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
        if (detailAuthor != null) {
            detailAuthor.close();
        }
        images.close();
        super.onDestroy();
    }

    private MiuixButton detailButton(LinearLayout row, String label, View.OnClickListener action) {
        MiuixButton button = button(row, label, action);
        var params = new LinearLayout.LayoutParams(0, MATCH_PARENT, 1);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        button.setLayoutParams(params);
        button.setCompact(true);
        return button;
    }

    private String currentDisplayTitle() {
        if (item != null && item.title != null && !item.title.isEmpty()) {
            return item.title;
        }
        if (localItem != null && localItem.title != null && !localItem.title.isEmpty()) {
            return localItem.title;
        }
        if (titleView != null && titleView.getText() != null) {
            return titleView.getText().toString();
        }
        return "";
    }

    private WorkshopTasks.Job findActiveJob(WorkshopTasks.Queue queue) {
        if (id == null) {
            return null;
        }
        boolean direct = directMode();
        WorkshopTasks.Job match = null;
        for (WorkshopTasks.Job task : WorkshopTasks.tasks(this, queue)) {
            if (id.equals(task.id) && WorkshopTaskProgress.shows(task)) {
                match = match == null ? task : WorkshopTasks.preferDisplayTask(match, task, direct);
            }
        }
        return match;
    }

    private String taskStateKeyForCurrentItem() {
        WorkshopTasks.Job dl = findActiveJob(WorkshopTasks.Queue.DOWNLOAD);
        WorkshopTasks.Job conv = findActiveJob(WorkshopTasks.Queue.CONVERSION);
        return (dl == null ? "NONE" : dl.progressKey() + ":" + dl.state)
                + "|" + (conv == null ? "NONE" : conv.progressKey() + ":" + conv.state);
    }

    private void refreshLocalState() {
        if (id == null || primaryAction == null || isDestroyed()) {
            return;
        }
        if (localCheckRequest != null) {
            localCheckRequest.cancel(false);
        }
        final int token = ++localCheckGeneration;
        final int pageToken = request;
        final android.content.Context appCtx = getApplicationContext();
        final String targetId = id;
        try {
            localCheckRequest = runtime.disk.submit(() -> {
                WorkshopTasks.Downloaded found = WorkshopTasks.find(appCtx, targetId);
                MirageSceneEntry.Target sceneTarget = found != null ? MirageSceneEntry.resolve(appCtx, targetId) : null;
                runOnUiThread(() -> {
                    if (isDestroyed() || token != localCheckGeneration || pageToken != request) {
                        return;
                    }
                    localItem = found;
                    localSceneTarget = sceneTarget;
                    localStateLoaded = true;
                    updateActionStates();
                    if (sceneRow != null) {
                        sceneRow.setVisibility(localSceneTarget != null ? View.VISIBLE : View.GONE);
                    }
                });
            });
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
    }

    private void updateActionStates() {
        if (isDestroyed() || id == null) {
            return;
        }
        if (primaryAction != null) {
            WorkshopTasks.Job dlJob = findActiveJob(WorkshopTasks.Queue.DOWNLOAD);
            final String label;
            if (dlJob != null) {
                if (WorkshopService.running(dlJob)) {
                    label = dlJob.total > 0
                            ? AppLocale.trf("下载中 %d%%", "Downloading %d%%",
                                    WorkshopTaskProgress.progressPercent(dlJob.completed, dlJob.total))
                            : AppLocale.tr("正在下载…", "Downloading…");
                } else if (dlJob.queued() && dlJob.matchesMode(directMode())) {
                    label = AppLocale.tr("排队等待下载", "Queued for Download");
                } else {
                    label = AppLocale.tr("下载已暂停 · 查看任务", "Download Paused · View Task");
                }
            } else if (localItem != null) {
                label = DownloadedWallpaperActions.canApplyAsWallpaper(this, localItem)
                        ? AppLocale.tr("设为壁纸", "Set as Wallpaper")
                        : AppLocale.tr("在「已下载」中查看", "View in Downloads");
            } else if (isDownloadedDetail() && !localStateLoaded) {
                label = AppLocale.tr("设为壁纸", "Set as Wallpaper");
            } else {
                label = AppLocale.tr("下载壁纸", "Download Wallpaper");
            }
            if (!label.equals(primaryAction.getText())) {
                primaryAction.setText(label);
            }
        }
        if (detailSend != null) {
            WorkshopTasks.Job convJob = findActiveJob(WorkshopTasks.Queue.CONVERSION);
            if (convJob != null) {
                final String label;
                if (WorkshopService.running(convJob)) {
                    label = convJob.total > 0
                            ? AppLocale.trf("正在转换 MPKG (%d%%)", "Converting MPKG (%d%%)",
                                    WorkshopTaskProgress.progressPercent(convJob.completed, convJob.total))
                            : AppLocale.tr("正在转换 MPKG…", "Converting MPKG…");
                } else if (convJob.queued()) {
                    label = AppLocale.tr("排队等待转换 MPKG", "Queued for MPKG Conversion");
                } else {
                    label = AppLocale.tr("MPKG 转换已暂停 · 查看任务", "MPKG Conversion Paused · View Task");
                }
                if (!label.equals(detailSend.getText())) {
                    detailSend.setText(label);
                }
                detailSend.setVisibility(View.VISIBLE);
            } else if (localItem != null
                    && (localItem.readyToSend()
                            || (localItem.directory != null
                                    && (SyncProtocol.isSupportedWallpaperType(localItem.type)
                                            || WallpaperFilters.canConvert(localItem.type))))) {
                String label = AppLocale.tr("发送壁纸", "Send Wallpaper");
                if (!label.equals(detailSend.getText())) {
                    detailSend.setText(label);
                }
                detailSend.setVisibility(View.VISIBLE);
            } else {
                detailSend.setVisibility(View.GONE);
            }
        }
    }

    private void handlePrimaryAction() {
        WorkshopTasks.Job dlJob = findActiveJob(WorkshopTasks.Queue.DOWNLOAD);
        if (dlJob != null) {
            openWorkshopTask(dlJob);
            return;
        }
        if (localItem != null) {
            if (DownloadedWallpaperActions.canApplyAsWallpaper(this, localItem)) {
                applyPreview.launch(localItem);
            } else {
                openInDownloads(localItem.id);
            }
            return;
        }
        if (isDownloadedDetail() && !localStateLoaded) {
            applyPreview.launchAutoById(id, currentDisplayTitle());
            return;
        }
        if (item != null) {
            startDownload(item);
        } else if (!runtime.core.loggedIn() && !directMode()) {
            toast(SteamCore.accountRequiredMessage());
            openSteamLogin();
        } else if (metadataFailed) {
            loadDetails();
        } else {
            downloadRequested = true;
            toast(AppLocale.tr("正在获取壁纸信息…", "Fetching wallpaper info…"));
        }
    }

    private void handleDetailSendAction() {
        WorkshopTasks.Job convJob = findActiveJob(WorkshopTasks.Queue.CONVERSION);
        if (convJob != null) {
            openWorkshopTask(convJob);
            return;
        }
        WorkshopTasks.Downloaded local = localItem;
        if (local == null) {
            return;
        }
        if (activeDialog != null && activeDialog.isShowing()) {
            return;
        }
        DownloadedWallpaperActions.showSendPicker(
                this,
                local,
                null,
                this::promptConvertForOfficial,
                dialog -> {
                    activeDialog = dialog;
                    dialog.setOnDismissListener(d -> {
                        if (activeDialog == dialog) {
                            activeDialog = null;
                        }
                    });
                    dialog.show();
                });
    }

    private void promptConvertForOfficial(WorkshopTasks.Downloaded local, String targetDeviceId) {
        if (local.directory == null || !WallpaperFilters.canConvert(local.type)) {
            return;
        }
        if ("scene".equalsIgnoreCase(local.type)) {
            SceneExportDialog.showForItem(this, local, AppLocale.tr("转换并发送", "Convert & Send"),
                    options -> enqueueLocalConversionForSend(local, options, targetDeviceId));
            return;
        }
        if ("web".equalsIgnoreCase(local.type)) {
            WallpaperBakeDialog.showForWebMpkg(
                    this,
                    local,
                    AppLocale.tr("烘焙并发送到官方 App", "Bake & Send to Official App"),
                    AppLocale.tr(
                            "官方 Wallpaper Engine 不支持直接运行网页壁纸，将先离线烘焙为视频并打包为 MPKG 自动发送，发送完成后自动销毁临时文件。",
                            "The official Wallpaper Engine app does not run Web wallpapers directly. "
                                    + "This will bake it to video, pack as MPKG, send automatically, "
                                    + "and clean up temporary files afterwards."),
                    AppLocale.tr("烘焙并发送", "Bake & Send"),
                    options -> enqueueLocalConversionForSend(local, options, targetDeviceId));
            return;
        }
        enqueueLocalConversionForSend(local, SceneExportOptions.DEFAULT, targetDeviceId);
    }

    private void enqueueLocalConversionForSend(
            WorkshopTasks.Downloaded local, SceneExportOptions options, String targetDeviceId) {
        WorkshopTasks.Job job = new WorkshopTasks.Job();
        job.id = local.id;
        job.title = local.title;
        job.localConversion = true;
        job.officialSendTarget = targetDeviceId != null ? targetDeviceId : "";
        job.deleteMpkgAfterSend = true;
        job.sceneOptions = options != null ? options : SceneExportOptions.DEFAULT;
        startWorkshopJob(job);
        if (job.queued()) {
            toast(AppLocale.tr(
                    "正在转换 MPKG，完成后将自动发送",
                    "Converting to MPKG; will send automatically when ready"));
        }
    }

    private void openInDownloads(String wallpaperId) {
        startActivity(new Intent(this, DownloadedWallpapersActivity.class)
                .putExtra(DownloadedWallpapersActivity.EXTRA_OPEN_WALLPAPER_ID, wallpaperId)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void updateTaskProgress() {
        if (previewFrame == null || id == null) {
            return;
        }
        boolean direct = directMode();
        WorkshopTasks.Job active = null;
        for (WorkshopTasks.Job task : WorkshopTasks.tasks(this)) {
            if (id.equals(task.id) && WorkshopTaskProgress.shows(task)) {
                active = active == null ? task : WorkshopTasks.preferDisplayTask(active, task, direct);
            }
        }
        WallpaperBakeState bake = WorkshopTaskProgress.showsBake(activeBakeState)
                && id.equals(activeBakeState.getSourceId()) ? activeBakeState : null;
        boolean preferBake = bake != null && (active == null || !WorkshopService.running(active));
        if (active == null && !preferBake) {
            if (progressOverlay != null) {
                progressOverlay.stopAnimation();
                if (progressOverlay.getParent() instanceof ViewGroup parent) {
                    parent.removeView(progressOverlay);
                }
            }
            return;
        }
        if (progressOverlay == null) {
            progressOverlay = new WorkshopTaskProgress(this);
        }
        if (progressOverlay.getParent() != previewFrame) {
            if (progressOverlay.getParent() instanceof ViewGroup old) {
                old.removeView(progressOverlay);
            }
            progressOverlay.setScaleX(1f);
            progressOverlay.setScaleY(1f);
            progressOverlay.setTranslationX(0f);
            progressOverlay.setTranslationY(0f);
            previewFrame.addView(progressOverlay, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        }
        if (preferBake) {
            progressOverlay.renderBake(bake);
        } else {
            progressOverlay.render(active);
        }
    }

    private void schedulePreview() {
        if (previewMotion != null) {
            previewMotion.schedule();
        }
    }

    private void updatePreview() {
        if (isDestroyed() || detailPreview == null) {
            return;
        }
        boolean visible = previewActive && detailPreview.getLocalVisibleRect(visibleTile);
        if (!visible) {
            images.cancel(detailPreview);
        } else if (resumeDetailPreview != null && images.needsPreview(detailPreview)) {
            resumeDetailPreview.run();
        }
        WorkshopImages.setPlaying(detailPreview, previewActive && !previewMotion.scrolling() && visible);
    }

    private void loadDetails() {
        if (pending != null) {
            pending.cancel(true);
        }
        if (commentRequest != null) {
            commentRequest.cancel(true);
        }
        if (localCheckRequest != null) {
            localCheckRequest.cancel(false);
        }
        if (detailAuthor != null) { detailAuthor.close(); detailAuthor = null; }
        if (detailPreview != null) {
            images.discardTile(detailPreview);
            WorkshopImages.setPlaying(detailPreview, false);
        }
        if (progressOverlay != null) {
            progressOverlay.stopAnimation();
        }
        progressOverlay = null;
        primaryAction = null;
        detailSend = null;
        sceneRow = null;
        titleView = null;
        localItem = null;
        localSceneTarget = null;
        localStateLoaded = false;
        lastDetailTaskKey = taskStateKeyForCurrentItem();
        if (twoPaneMode) {
            leftPaneBody.removeAllViews();
            rightPaneBody.removeAllViews();
        } else {
            body.removeAllViews();
        }
        final LinearLayout actionHost = twoPaneMode ? leftPaneBody : body;
        final LinearLayout infoHost = twoPaneMode ? rightPaneBody : body;
        int token = ++request;
        commentGeneration++;
        downloadRequested = false;
        metadataFailed = false;
        subscriptionTouched = false;
        localPreviewFinished = false;
        loadedLoggedIn = !directMode() && runtime.core.loggedIn();
        loadedAccount = loadedLoggedIn ? runtime.core.account() : "";
        requestedPreview = "";
        requestedAnimated = "";
        subscribed = null;
        item = null;
        boolean fromDownload = isDownloadedDetail();
        ImageView image = new ImageView(this);
        detailPreview = image;
        resumeDetailPreview = null;
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        WallpaperPreview previewSlot = wallpaperPreview(actionHost, image);
        if (twoPaneMode) {
            previewSlot.setSquareHeightFraction(0.54f);
        }
        previewFrame = previewSlot;
        TextView previewStatus = new TextView(this);
        previewStatus.setGravity(Gravity.CENTER);
        previewStatus.setText(AppLocale.tr("正在加载预览…", "Loading preview…"));
        previewFrame.addView(previewStatus, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        updateTaskProgress();
        Runnable previewReady = () -> {
            if (isDestroyed()) {
                return;
            }
            if (token != request) { schedulePreview(); return; }
            if (image.getDrawable() == null) {
                previewStatus.setText(AppLocale.tr("暂无可用预览", "No preview available"));
            } else {
                previewStatus.setVisibility(View.GONE);
            }
            schedulePreview();
        };
        String cachedPreview = getIntent().getStringExtra("preview");
        String animatedPreview = getIntent().getStringExtra("animatedPreview");
        Runnable loadCachedPreview = cachedPreview == null || cachedPreview.isEmpty() ? null
                : () -> {
                    requestedPreview = cachedPreview;
                    requestedAnimated = animatedPreview == null
                            || animatedPreview.isEmpty() ? cachedPreview : animatedPreview;
                    images.loadPreview(this, image, requestedAnimated, cachedPreview, previewReady);
                };
        if (fromDownload) {
            resumeDetailPreview = () -> images.loadDownloadedPreview(this, image, id, () -> {
                if (token == request) {
                    localPreviewFinished = true;
                    if (image.getDrawable() == null) {
                        WorkshopItem loaded = item;
                        if (hasOnlinePreview(loaded)) {
                            String nextPreview = loaded.preview == null ? "" : loaded.preview;
                            String nextAnimated = loaded.animatedPreview == null || loaded.animatedPreview.isEmpty()
                                    ? nextPreview : loaded.animatedPreview;
                            resumeDetailPreview = () -> {
                                requestedPreview = nextPreview;
                                requestedAnimated = nextAnimated;
                                images.loadPreview(this, image, loaded.animatedPreview, loaded.preview, previewReady);
                            };
                        } else {
                            resumeDetailPreview = loadCachedPreview;
                        }
                        if (resumeDetailPreview != null) {
                            images.resetRetry(image);
                            schedulePreview();
                            return;
                        }
                    }
                }
                previewReady.run();
            });
        } else if (loadCachedPreview != null) {
            resumeDetailPreview = loadCachedPreview;
        }
        schedulePreview();
        String title = getIntent().getStringExtra("title");
        String localMetadata = fromDownload ? getIntent().getStringExtra("metadata") : "";
        TextView name = text(infoHost, title == null || title.isBlank()
                ? AppLocale.tr("壁纸详情", "Wallpaper Details") : title, MirageType.TITLE);
        titleView = name;
        primaryAction = button(actionHost, fromDownload
                ? AppLocale.tr("设为壁纸", "Set as Wallpaper")
                : AppLocale.tr("下载壁纸", "Download Wallpaper"),
                view -> handlePrimaryAction());
        stylePrimary(primaryAction);
        var primaryParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        primaryParams.setMargins(dp(MirageSpace.S), dp(twoPaneMode ? 12 : 6), dp(MirageSpace.S), dp(MirageSpace.XS));
        primaryAction.setLayoutParams(primaryParams);
        LinearLayout secondaryRow = new LinearLayout(this);
        secondaryRow.setPadding(dp(5), 0, dp(5), dp(2));
        actionHost.addView(secondaryRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        MiuixButton subscription = detailButton(secondaryRow, subscriptionLabel(), view -> {
            subscriptionTouched = true;
            setSubscribed((MiuixButton) view);
        });
        subscription.setVisibility(directMode() ? View.GONE : View.VISIBLE);
        detailButton(secondaryRow, AppLocale.tr("在 Steam 页面查看", "View on Steam"), view -> openSteamPage(id));
        String initialDetailMeta = getString(R.string.workshop_detail, id);
        if (localMetadata != null && !localMetadata.isBlank()) {
            initialDetailMeta = initialDetailMeta + " · " + localMetadata;
        }
        TextView metadata = text(infoHost, initialDetailMeta, MirageType.SUBHEAD);
        metadata.setTextColor(getColor(R.color.mirage_muted));
        metadata.setOnClickListener(v -> copyToClipboard(
                "Wallpaper ID",
                id,
                AppLocale.trf("已复制壁纸 ID：%s", "Copied wallpaper ID: %s", id)));
        LinearLayout metaPills = new LinearLayout(this);
        metaPills.setOrientation(LinearLayout.VERTICAL);
        metaPills.setPadding(dp(10), dp(2), dp(10), dp(4));
        metaPills.setVisibility(View.GONE);
        infoHost.addView(metaPills, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        AuthorSection author = new AuthorSection(this, images, infoHost);
        detailAuthor = author;
        TextView description = text(infoHost, "", MirageType.SUBHEAD);
        description.setVisibility(View.GONE);
        LinearLayout options = new LinearLayout(this);
        options.setOrientation(LinearLayout.VERTICAL);
        infoHost.addView(options);
        text(options, AppLocale.tr("正在加载详情…", "Loading details…"), MirageType.SUBHEAD);
        detailSend = button(actionHost, AppLocale.tr("发送壁纸", "Send Wallpaper"),
                view -> handleDetailSendAction());
        var sendParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        sendParams.setMargins(dp(MirageSpace.S), dp(MirageSpace.XS), dp(MirageSpace.S), dp(2));
        detailSend.setLayoutParams(sendParams);
        detailSend.setVisibility(View.GONE);
        sceneRow = new LinearLayout(this);
        sceneRow.setOrientation(LinearLayout.HORIZONTAL);
        sceneRow.setPadding(dp(5), 0, dp(5), dp(2));
        sceneRow.setVisibility(View.GONE);
        actionHost.addView(sceneRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        detailButton(sceneRow, AppLocale.tr("实时预览", "Live Preview"), view -> {
            MirageSceneEntry.Target target = localSceneTarget;
            if (target == null) {
                return;
            }
            String previewTitle = currentDisplayTitle();
            WebWallpaperTrust.confirmIfNeeded(
                    this,
                    target.type(),
                    id,
                    previewTitle,
                    () -> ScenePreviewActivity.launch(
                            this,
                            target.type(),
                            target.file().getAbsolutePath(),
                            target.offset(),
                            target.length(),
                            id,
                            previewTitle));
        });
        updateActionStates();
        refreshLocalState();
        LinearLayout comments = detailCard(infoHost);
        CommentSectionUi commentUi = new CommentSectionUi(comments);
        commentUi.showInitialLoading();
        if (twoPaneMode) {
            leftPaneScroll.post(() -> {
                if (token == request) {
                    leftPaneScroll.scrollTo(0, 0);
                }
            });
            rightPaneScroll.post(() -> {
                if (token == request) {
                    rightPaneScroll.scrollTo(0, 0);
                }
            });
        } else {
            scroll.post(() -> {
                if (token == request) {
                    scroll.scrollTo(0, 0);
                }
            });
        }
        final java.util.function.Consumer<WorkshopItem> bindLoadedItem = loaded -> {
            item = loaded;
            name.setText(loaded.title);
            metadata.setText(getString(R.string.workshop_detail, loaded.id));
            metadata.setTextColor(getColor(R.color.mirage_muted));
            renderDetailMetaPills(metaPills, loaded);
            String nextPreview = loaded.preview == null ? "" : loaded.preview;
            String nextAnimated = loaded.animatedPreview == null || loaded.animatedPreview.isEmpty()
                    ? nextPreview : loaded.animatedPreview;
            boolean onlinePreviewChanged = !nextPreview.equals(requestedPreview)
                    || !nextAnimated.equals(requestedAnimated);
            if ((!fromDownload && hasOnlinePreview(loaded) && (onlinePreviewChanged || resumeDetailPreview == null))
                    || (fromDownload && localPreviewFinished && image.getDrawable() == null && hasOnlinePreview(loaded)
                        && (onlinePreviewChanged || resumeDetailPreview == null))) {
                resumeDetailPreview = () -> {
                    requestedPreview = nextPreview;
                    requestedAnimated = nextAnimated;
                    images.loadPreview(this, image, loaded.animatedPreview, loaded.preview, previewReady);
                };
                images.resetRetry(image);
                if (previewActive && image.getDrawable() == null
                        && image.getLocalVisibleRect(visibleTile)) {
                    resumeDetailPreview.run();
                }
            }
            schedulePreview();
            author.show(id, loaded.creatorSteamId);
            showDescription(description, loaded.description);
            options.removeAllViews();
            loadComments(loaded, token, commentUi, 0, 0);
            if (downloadRequested && previewActive) {
                downloadRequested = false;
                if (localItem == null) {
                    startDownload(loaded);
                }
            }
        };
        if (model != null && model.matches(id, loadedLoggedIn, loadedAccount)) {
            subscribed = model.subscribed;
            subscription.setText(subscriptionLabel());
            bindLoadedItem.accept(model.item);
            return;
        }
        pending = runtime.requests.submit(() -> {
            try {
                WorkshopItem loaded = runtime.core.details(id);
                boolean checkSubscription = !directMode() && runtime.core.loggedIn();
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request) {
                        return;
                    }
                    if (model != null) {
                        model.itemId = id;
                        model.item = loaded;
                        model.loggedIn = loadedLoggedIn;
                        model.account = loadedAccount;
                    }
                    bindLoadedItem.accept(loaded);
                });
                if (checkSubscription) {
                    Boolean state;
                    try { state = runtime.core.subscriptionStates(Collections.singletonList(id)).get(id); }
                    catch (Exception ignored) { state = null; }
                    Boolean result = state;
                    runOnUiThread(() -> {
                        if (isDestroyed() || directMode() || token != request || subscriptionTouched) {
                            return;
                        }
                        if (result != null) {
                            subscribed = result;
                            if (model != null && id.equals(model.itemId)) {
                                model.subscribed = result;
                            }
                        }
                        subscription.setText(subscriptionLabel());
                    });
                }
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request) {
                        return;
                    }
                    metadataFailed = true;
                    options.removeAllViews();
                    author.show(id, "");
                    if (!fromDownload) {
                        previewReady.run();
                    }
                    commentUi.showUnavailable();
                    text(options, AppLocale.tr("无法加载作品详情", "Unable to load item details"), MirageType.SUBHEAD);
                    button(options, AppLocale.tr("重试", "Retry"), view -> {
                        if (model != null) {
                            model.clearCache();
                        }
                        loadDetails();
                    });
                });
            }
        });
    }

    private static boolean hasOnlinePreview(WorkshopItem item) {
        return item != null && (!item.animatedPreview.isEmpty() || !item.preview.isEmpty());
    }

    private void renderDetailMetaPills(LinearLayout container, WorkshopItem loaded) {
        container.removeAllViews();
        WallpaperTileViews.WrapFlowLayout primaryFlow =
                new WallpaperTileViews.WrapFlowLayout(this, dp(6), dp(6), false);
        WallpaperTileViews.populateMetadataPills(
                this, primaryFlow, loaded.type, loaded.rating, loaded.size, false, 9, 4);
        container.addView(primaryFlow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        WallpaperTileViews.WrapFlowLayout tagFlow =
                new WallpaperTileViews.WrapFlowLayout(this, dp(6), dp(6), false);
        int shown = WallpaperTileViews.populateTagPills(this, tagFlow, loaded.tags, 8, 9, 4);
        if (shown > 0) {
            LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            tagLp.topMargin = dp(6);
            container.addView(tagFlow, tagLp);
        }
        container.setVisibility(View.VISIBLE);
    }

    private void showDescription(TextView view, String description) {
        view.setText(description.length() > 3000 ? description.substring(0, 3000) + "…" : description);
        view.setVisibility(description.isBlank() ? View.GONE : View.VISIBLE);
    }

    private final class CommentSectionUi {
        final LinearLayout headerRow;
        final TextView countLabel;
        final LinearLayout list;
        final MiuixPagination pagination;
        final MiuixButton postButton;
        boolean hasLoaded;
        int currentStart;
        boolean currentHasNext;
        Runnable refreshAction = () -> {};
        Runnable prevAction = () -> {};
        Runnable nextAction = () -> {};
        Runnable postAction = () -> {};

        CommentSectionUi(LinearLayout card) {
            headerRow = new LinearLayout(WorkshopWallpaperDetailsActivity.this);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);
            headerRow.setVisibility(View.GONE);
            card.addView(headerRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            countLabel = text(headerRow, "", MirageType.SUBHEAD);
            countLabel.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            MiuixButton refreshAgain = button(
                    headerRow, AppLocale.tr("刷新", "Refresh"), view -> refreshAction.run());
            refreshAgain.setLayoutParams(new LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)));

            list = new LinearLayout(WorkshopWallpaperDetailsActivity.this);
            list.setOrientation(LinearLayout.VERTICAL);
            card.addView(list, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

            pagination = new MiuixPagination(
                    WorkshopWallpaperDetailsActivity.this,
                    () -> prevAction.run(),
                    () -> nextAction.run());
            pagination.setVisibility(View.GONE);
            card.addView(pagination, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

            postButton = button(card, AppLocale.tr("发表评论", "Post Comment"), view -> postAction.run());
            postButton.setVisibility(View.GONE);
        }

        void showInitialLoading() {
            hasLoaded = false;
            currentStart = 0;
            list.setMinimumHeight(0);
            list.removeAllViews();
            headerRow.setVisibility(View.GONE);
            pagination.setVisibility(View.GONE);
            postButton.setVisibility(View.GONE);
            text(list, AppLocale.tr("正在读取评论…", "Loading comments…"), MirageType.SUBHEAD);
        }

        void showUnavailable() {
            hasLoaded = false;
            list.setMinimumHeight(0);
            list.removeAllViews();
            headerRow.setVisibility(View.GONE);
            pagination.setVisibility(View.GONE);
            postButton.setVisibility(View.GONE);
            text(list, AppLocale.tr("暂时无法读取评论", "Unable to load comments right now"), MirageType.SUBHEAD);
        }
    }

    private void loadComments(WorkshopItem item, int token, CommentSectionUi section, int start, int direction) {
        if (commentRequest != null) {
            commentRequest.cancel(true);
        }
        int generation = ++commentGeneration;
        boolean inPlacePageFlip = section.hasLoaded;
        if (inPlacePageFlip) {
            // Keep comment list height stable while loading so the page ScrollView never jumps.
            section.list.setMinimumHeight(Math.max(section.list.getHeight(), section.list.getMinimumHeight()));
            section.list.animate().cancel();
            section.list.animate()
                    .alpha(0.35f)
                    .setDuration(MirageViewMotion.isReduceMotion(this) ? 0L : 120L)
                    .start();
            section.pagination.setAvailablePages(false, false);
        } else {
            section.showInitialLoading();
        }
        commentRequest = runtime.requests.submit(() -> {
            try {
                var result = runtime.core.comments(item.id, item.creatorSteamId, start, COMMENT_PAGE_SIZE);
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request || generation != commentGeneration) {
                        return;
                    }
                    section.hasLoaded = true;
                    section.currentStart = result.start;
                    section.countLabel.setText(getResources().getQuantityString(
                            R.plurals.workshop_comment_count, result.total, result.total));
                    section.refreshAction = () -> loadComments(item, token, section, result.start, 0);
                    section.headerRow.setVisibility(View.VISIBLE);

                    section.list.removeAllViews();
                    if (result.comments.isEmpty()) {
                        text(section.list, AppLocale.tr("暂无评论", "No comments yet"), MirageType.FOOTNOTE);
                    }
                    for (var comment : result.comments) {
                        LinearLayout row = new LinearLayout(this);
                        row.setOrientation(LinearLayout.VERTICAL);
                        row.setPadding(0, dp(5), 0, dp(5));
                        String created = comment.timestamp > 0
                                ? DateFormat.format("yyyy-MM-dd", comment.timestamp * 1000).toString() : "";
                        String likesLabel = comment.upvotes <= 0 ? ""
                                : comment.upvotes == 1
                                ? AppLocale.tr(" · 1 赞", " · 1 like")
                                : AppLocale.trf(" · %d 赞", " · %d likes", comment.upvotes);
                        String meta = comment.authorName
                                + (created.isEmpty() ? "" : " · " + created) + likesLabel;
                        text(row, meta, MirageType.CAPTION)
                                .setTextColor(getColor(R.color.mirage_muted));
                        String bodyText = comment.hidden
                                ? AppLocale.tr("该评论已隐藏", "Comment hidden") : comment.text;
                        text(row, bodyText, MirageType.SUBHEAD);
                        section.list.addView(row);
                        View divider = new View(this);
                        divider.setBackgroundColor(getColor(R.color.mirage_divider));
                        section.list.addView(divider, new LinearLayout.LayoutParams(MATCH_PARENT, dp(1)));
                    }
                    boolean hasPrevious = result.start > 0;
                    boolean hasNext = result.nextStart() > result.start && result.nextStart() < result.total;
                    section.currentHasNext = hasNext;
                    if (hasPrevious || hasNext) {
                        section.prevAction = () -> loadComments(
                                item, token, section, result.previousStart(COMMENT_PAGE_SIZE), -1);
                        section.nextAction = () -> loadComments(item, token, section, result.nextStart(), 1);
                        int from = result.comments.isEmpty() ? 0 : result.start + 1;
                        int to = result.start + result.comments.size();
                        section.pagination.setSummary(from + "–" + to + " / " + result.total);
                        section.pagination.setAvailablePages(hasPrevious, hasNext);
                        section.pagination.setVisibility(View.VISIBLE);
                    } else {
                        section.pagination.setVisibility(View.GONE);
                    }
                    if (!directMode()) {
                        if (runtime.core.loggedIn() || runtime.hasSavedLogin()) {
                            section.postButton.setText(AppLocale.tr("发表评论", "Post Comment"));
                            section.postAction = () -> composeComment(item, token, section);
                        } else {
                            section.postButton.setText(
                                    AppLocale.tr("登录 Steam 后发表评论", "Sign in to Steam to Comment"));
                            section.postAction = this::openSteamLogin;
                        }
                        section.postButton.setVisibility(View.VISIBLE);
                    } else {
                        section.postButton.setVisibility(View.GONE);
                    }
                    section.list.post(() -> section.list.setMinimumHeight(0));
                    if (inPlacePageFlip) {
                        MirageViewMotion.animatePageEntrance(section.list, direction);
                    } else {
                        section.list.animate().cancel();
                        section.list.setAlpha(1f);
                        section.list.setTranslationX(0f);
                        section.list.setTranslationY(0f);
                    }
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request || generation != commentGeneration) {
                        return;
                    }
                    section.list.setMinimumHeight(0);
                    section.list.animate().cancel();
                    section.list.setAlpha(1f);
                    section.list.removeAllViews();
                    text(section.list, AppLocale.tr("评论加载失败", "Failed to load comments"), MirageType.FOOTNOTE);
                    button(section.list, AppLocale.tr("重试", "Retry"),
                            view -> loadComments(item, token, section, start, 0));
                    if (inPlacePageFlip) {
                        section.pagination.setAvailablePages(section.currentStart > 0, section.currentHasNext);
                    }
                });
            }
        });
    }

    private void composeComment(WorkshopItem item, int token, CommentSectionUi section) {
        if (!requireSteamMode()) {
            return;
        }
        if (activeDialog != null && activeDialog.isShowing()) {
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        MiuixInput draft = input(
                form, AppLocale.tr("评论", "Comment"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        draft.setMaxLength(8000);
        if (model != null && !model.commentDraft.isEmpty()) {
            draft.setText(model.commentDraft);
        }
        draft.setTextChanged(() -> {
            if (model != null) {
                model.commentDraft = draft.getText();
            }
        });
        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.tr("发表评论", "Post Comment"))
                .content(form)
                .negative(AppLocale.tr("关闭", "Close"), null);
        activeDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) {
                activeDialog = null;
            }
        });
        dialog.submit(AppLocale.tr("发布", "Post"), () -> {
            if (!requireSteamMode()) { dialog.dismiss(); return; }
            String value = draft.getText().trim();
            if (value.isEmpty()) { draft.setError(AppLocale.tr("请输入评论", "Please enter a comment")); return; }
            dialog.setPositiveEnabled(false);
            draft.setEnabled(false);
            dialog.setCancelable(false);
            dialog.setNegativeEnabled(false);
            if (postCommentRequest != null) {
                postCommentRequest.cancel(true);
            }
            postCommentRequest = runtime.requests.submit(() -> {
                try {
                    runtime.core.postComment(item.id, item.creatorSteamId, value);
                    runOnUiThread(() -> {
                        if (isDestroyed()) {
                            return;
                        }
                        if (model != null) {
                            model.commentDraft = "";
                        }
                        dialog.dismiss();
                        if (token == request) {
                            loadComments(item, token, section, 0, 0);
                        }
                        toast(AppLocale.tr("评论已发布", "Comment posted"));
                    });
                } catch (Exception error) {
                    runOnUiThread(() -> {
                        if (isDestroyed() || !dialog.isShowing()) {
                            return;
                        }
                        dialog.setPositiveEnabled(true);
                        draft.setEnabled(true);
                        dialog.setCancelable(true);
                        dialog.setNegativeEnabled(true);
                        draft.setError(AppLocale.tr(
                                "Steam 未确认发布，请刷新评论后再试",
                                "Steam didn't confirm the post; refresh comments and try again"));
                    });
                }
            });
        }).show();
    }

    private String subscriptionLabel() {
        return Boolean.TRUE.equals(subscribed)
                ? AppLocale.tr("取消订阅", "Unsubscribe")
                : AppLocale.tr("订阅此作品", "Subscribe");
    }

    private void setSubscribed(MiuixButton button) {
        if (!requireSteamMode()) {
            return;
        }
        if (!runtime.core.loggedIn()) {
            toast(SteamCore.accountRequiredMessage());
            openSteamLogin();
            return;
        }
        boolean value = !Boolean.TRUE.equals(subscribed);
        final int token = request;
        button.setEnabled(false);
        if (subscribeRequest != null) {
            subscribeRequest.cancel(true);
        }
        subscribeRequest = runtime.requests.submit(() -> {
            try {
                runtime.core.setSubscribed(id, value);
                SUBSCRIPTION_VERSION.incrementAndGet();
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request) {
                        return;
                    }
                    toast(value ? AppLocale.tr("已订阅", "Subscribed") : AppLocale.tr("已取消订阅", "Unsubscribed"));
                    subscribed = value;
                    if (model != null && id.equals(model.itemId)) {
                        model.subscribed = value;
                    }
                    button.setEnabled(true);
                    button.setText(subscriptionLabel());
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request) {
                        return;
                    }
                    button.setEnabled(true);
                    toast(value
                            ? AppLocale.tr("订阅失败，请检查 Steam 登录状态", "Failed to subscribe; check your Steam sign-in")
                            : AppLocale.tr("取消订阅失败，请重试", "Failed to unsubscribe; please retry"));
                });
            }
        });
    }

    private void startDownload(WorkshopItem target) {
        downloadRequested = false;
        startWorkshopDownload(target);
    }
}
