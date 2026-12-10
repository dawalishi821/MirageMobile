package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.scene.ScenePreviewActivity;
import cn.mirage.scene.WallpaperBakeState;
import cn.mirage.steam.WorkshopItem;

import java.util.Locale;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

/**
 * Persistent right-hand full-feature detail inspector pane for wide tablets (>= 900dp):
 * preview + task progress, apply/download/send/live-preview, subscribe/Steam page,
 * creator link, tags, full description, and paginated/postable comments without leaving the grid.
 */
final class WorkshopInspectorPane {
    private static final Pattern BBCODE_TAG = Pattern.compile(
            "(?i)\\[/?(?:b|i|u|s|strike|spoiler|noparse|h[1-6]|url|img|code|quote|list|olist|\\*"
                    + "|table|tr|th|td|hr)(?:=[^\\]]*)?\\]");

    interface Callbacks {
        void onClose();
        void onDownload(WorkshopItem item);
        void onApplyLocal(WorkshopTasks.Downloaded local);
        void onSubscriptionChanged(String itemId, boolean subscribed);
        boolean isDownloaded(String itemId);
        @Nullable WorkshopTasks.Job activeTaskFor(String itemId);
        @Nullable WallpaperBakeState activeBakeState();
    }

    private final SimpleScreen screen;
    private final SteamRuntime runtime;
    private final WorkshopImages images;
    private final Callbacks callbacks;
    private final LinearLayout root;
    private final LinearLayout emptyState;
    private final ScrollView detailScroll;
    private final FrameLayout previewCard;
    private final ImageView previewImage;
    private final TextView titleView;
    private final TextView itemIdView;
    private final WallpaperTileViews.WrapFlowLayout pillsFlow;
    private final MiuixButton primaryButton;
    private final MiuixButton subscriptionButton;
    private final MiuixButton sendButton;
    private final LinearLayout localActionsRow;
    private final MiuixButton livePreviewButton;
    private final MiuixButton openDownloadsButton;
    private final AuthorSection authorSection;
    private final WorkshopRemoteDetailsController remoteDetails;

    private WorkshopTaskProgress progressOverlay;
    private WorkshopItem currentItem;
    private WorkshopTasks.Downloaded localItem;
    private MirageSceneEntry.Target localSceneTarget;
    private String lastPillsItemId;
    private boolean lastPillsDownloaded;
    private String loadedPreviewUrl = "";
    private String loadedAnimatedUrl = "";
    private boolean previewActive;
    private int localCheckGen;
    private Future<?> localCheckRequest;
    private MiuixDialog activeDialog;

    WorkshopInspectorPane(SimpleScreen screen, WorkshopImages images, Callbacks callbacks) {
        this.screen = screen;
        this.runtime = SteamRuntime.get(screen);
        this.images = images;
        this.callbacks = callbacks;

        WallpaperTileViews.InspectorShell shell = WallpaperTileViews.buildInspectorShell(
                screen,
                AppLocale.tr("壁纸预览", "Preview Inspector"),
                AppLocale.tr("收起预览栏", "Collapse preview inspector"),
                AppLocale.tr("点击壁纸查看详情", "Select a wallpaper to inspect"),
                AppLocale.tr(
                        "点选左侧壁纸，即可在此查看完整详情、订阅、下载、发送与评论。",
                        "Tap any wallpaper on the left to view full details, subscribe, "
                                + "download, send, and comment right here."),
                callbacks::onClose);
        root = shell.root();
        emptyState = shell.emptyState();

        detailScroll = new ScrollView(screen);
        detailScroll.setFillViewport(true);
        detailScroll.setVisibility(View.GONE);
        LinearLayout detailBody = new LinearLayout(screen);
        detailBody.setOrientation(LinearLayout.VERTICAL);
        detailBody.setPadding(screen.dp(14), screen.dp(14), screen.dp(14), screen.dp(24));
        detailScroll.addView(detailBody, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        shell.contentFrame().addView(detailScroll, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        previewCard = new FrameLayout(screen);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(screen.getColor(R.color.mirage_placeholder));
        cardBg.setCornerRadius(screen.dp(MirageSpace.RADIUS_TILE));
        cardBg.setStroke(screen.dp(1), screen.getColor(R.color.mirage_divider));
        previewCard.setBackground(cardBg);
        previewCard.setClipToOutline(true);

        previewImage = new ImageView(screen);
        previewImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        previewCard.addView(previewImage, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(screen.dp(236), screen.dp(236));
        previewLp.gravity = Gravity.CENTER_HORIZONTAL;
        detailBody.addView(previewCard, previewLp);

        titleView = new TextView(screen);
        titleView.setTextSize(MirageType.HEADLINE);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(screen.getColor(R.color.mirage_text));
        titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        titleView.setMaxLines(3);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        titleLp.topMargin = screen.dp(12);
        detailBody.addView(titleView, titleLp);

        itemIdView = new TextView(screen);
        itemIdView.setTextSize(MirageType.CAPTION);
        itemIdView.setTextColor(screen.getColor(R.color.mirage_muted));
        itemIdView.setGravity(Gravity.CENTER_HORIZONTAL);
        itemIdView.setVisibility(View.GONE);
        itemIdView.setOnClickListener(v -> {
            WorkshopItem item = currentItem;
            if (item != null && item.id != null && !item.id.isEmpty()) {
                screen.copyToClipboard(
                        "Wallpaper ID",
                        item.id,
                        AppLocale.trf("已复制壁纸 ID：%s", "Copied wallpaper ID: %s", item.id));
            }
        });
        LinearLayout.LayoutParams idLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        idLp.topMargin = screen.dp(4);
        detailBody.addView(itemIdView, idLp);

        pillsFlow = new WallpaperTileViews.WrapFlowLayout(screen, screen.dp(5), screen.dp(5), true);
        LinearLayout.LayoutParams pillsLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        pillsLp.topMargin = screen.dp(8);
        detailBody.addView(pillsFlow, pillsLp);

        primaryButton = new MiuixButton(screen, AppLocale.tr("下载壁纸", "Download Wallpaper"), v -> onPrimaryClicked());
        primaryButton.setPrimary(true);
        LinearLayout.LayoutParams primaryLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        primaryLp.topMargin = screen.dp(14);
        detailBody.addView(primaryButton, primaryLp);

        LinearLayout actionRow = new LinearLayout(screen);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionRowLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        actionRowLp.topMargin = screen.dp(6);
        detailBody.addView(actionRow, actionRowLp);

        subscriptionButton = new MiuixButton(
                screen, AppLocale.tr("订阅此作品", "Subscribe"), v -> onSubscriptionButtonClicked());
        subscriptionButton.setCompact(true);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
        subLp.setMarginEnd(screen.dp(4));
        actionRow.addView(subscriptionButton, subLp);

        MiuixButton steamButton = new MiuixButton(
                screen, AppLocale.tr("Steam 页面", "Steam Page"), v -> {
                    if (currentItem != null) {
                        screen.openSteamPage(currentItem.id);
                    }
                });
        steamButton.setCompact(true);
        LinearLayout.LayoutParams steamLp = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
        steamLp.setMarginStart(screen.dp(4));
        actionRow.addView(steamButton, steamLp);

        sendButton = new MiuixButton(screen, AppLocale.tr("发送壁纸", "Send Wallpaper"), v -> onSendClicked());
        sendButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        sendLp.topMargin = screen.dp(6);
        detailBody.addView(sendButton, sendLp);

        localActionsRow = new LinearLayout(screen);
        localActionsRow.setOrientation(LinearLayout.HORIZONTAL);
        localActionsRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams localRowLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        localRowLp.topMargin = screen.dp(6);
        detailBody.addView(localActionsRow, localRowLp);

        livePreviewButton = new MiuixButton(
                screen, AppLocale.tr("实时预览", "Live Preview"), v -> onLivePreviewClicked());
        livePreviewButton.setCompact(true);
        LinearLayout.LayoutParams liveLp = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
        liveLp.setMarginEnd(screen.dp(4));
        localActionsRow.addView(livePreviewButton, liveLp);

        openDownloadsButton = new MiuixButton(
                screen, AppLocale.tr("已下载管理", "Manage Local"), v -> openInDownloads());
        openDownloadsButton.setCompact(true);
        LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
        dlLp.setMarginStart(screen.dp(4));
        localActionsRow.addView(openDownloadsButton, dlLp);

        authorSection = new AuthorSection(screen, images, detailBody);

        WallpaperTileViews.WrapFlowLayout tagsFlow =
                new WallpaperTileViews.WrapFlowLayout(screen, screen.dp(5), screen.dp(5), false);
        tagsFlow.setVisibility(View.GONE);
        LinearLayout.LayoutParams tagsLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        tagsLp.topMargin = screen.dp(8);
        detailBody.addView(tagsFlow, tagsLp);

        remoteDetails = new WorkshopRemoteDetailsController(
                screen,
                detailBody,
                subscriptionButton,
                tagsFlow,
                false,
                new WorkshopRemoteDetailsController.Callbacks() {
                    @Override
                    public void onItemLoaded(WorkshopItem loaded) {
                        onFullDetailsLoaded(loaded);
                    }

                    @Override
                    public void onSubscriptionChanged(String itemId, boolean subscribed) {
                        callbacks.onSubscriptionChanged(itemId, subscribed);
                    }
                });
    }

    private void onSubscriptionButtonClicked() {
        remoteDetails.onSubscriptionClicked();
    }

    View rootView() {
        return root;
    }

    void showItem(@Nullable WorkshopItem item) {
        showItem(item, false);
    }

    void showItem(@Nullable WorkshopItem item, boolean animateContentSwap) {
        if (item == null) {
            clearSelection();
            return;
        }
        boolean changed = currentItem == null || !currentItem.id.equals(item.id);
        currentItem = item;
        emptyState.setVisibility(View.GONE);
        detailScroll.setVisibility(View.VISIBLE);
        if (changed && animateContentSwap) {
            MirageViewMotion.animateInspectorContentSwap(detailScroll);
        } else if (!animateContentSwap) {
            detailScroll.animate().cancel();
            MirageViewMotion.cancelTranslationSpring(detailScroll);
            detailScroll.setAlpha(1f);
            detailScroll.setTranslationY(0f);
        }
        if (changed) {
            dismissActiveDialog();
            localItem = null;
            localSceneTarget = null;
            lastPillsItemId = null;
            detailScroll.scrollTo(0, 0);
            images.discardTile(previewImage);
            images.resetRetry(previewImage);
            previewImage.setImageDrawable(null);
            loadedPreviewUrl = item.preview == null ? "" : item.preview;
            loadedAnimatedUrl = item.animatedPreview == null || item.animatedPreview.isEmpty()
                    ? loadedPreviewUrl : item.animatedPreview;
            images.loadPreview(screen, previewImage, loadedAnimatedUrl, loadedPreviewUrl, this::syncPreviewPlayback);
        }
        titleView.setText(item.title);
        itemIdView.setText(screen.getString(R.string.workshop_detail, item.id));
        itemIdView.setVisibility(View.VISIBLE);
        refreshActionState();
        if (changed) {
            authorSection.show(item.id, item.creatorSteamId);
            remoteDetails.load(item.id, item);
            refreshLocalState();
        }
    }

    void clearSelection() {
        dismissActiveDialog();
        cancelLocalCheck();
        currentItem = null;
        localItem = null;
        localSceneTarget = null;
        lastPillsItemId = null;
        lastPillsDownloaded = false;
        loadedPreviewUrl = "";
        loadedAnimatedUrl = "";
        images.discardTile(previewImage);
        previewImage.setImageDrawable(null);
        detachProgressOverlay();
        authorSection.reset();
        remoteDetails.reset();
        emptyState.setVisibility(View.VISIBLE);
        detailScroll.setVisibility(View.GONE);
    }

    void refreshActionState() {
        if (currentItem == null) {
            return;
        }
        boolean downloaded = localItem != null || callbacks.isDownloaded(currentItem.id);
        if (!currentItem.id.equals(lastPillsItemId) || downloaded != lastPillsDownloaded) {
            WallpaperTileViews.populateMetadataPills(
                    screen, pillsFlow, currentItem.type, currentItem.rating, currentItem.size, downloaded, 8, 3);
            lastPillsItemId = currentItem.id;
            lastPillsDownloaded = downloaded;
        }

        WorkshopTasks.Job dlJob = findActiveJob(WorkshopTasks.Queue.DOWNLOAD);
        final String primaryLabel;
        if (dlJob != null) {
            if (WorkshopService.running(dlJob)) {
                primaryLabel = dlJob.total > 0
                        ? AppLocale.trf("下载中 %d%%", "Downloading %d%%",
                                WorkshopTaskProgress.progressPercent(dlJob.completed, dlJob.total))
                        : AppLocale.tr("正在下载…", "Downloading…");
            } else if (dlJob.queued() && dlJob.matchesMode(screen.directMode())) {
                primaryLabel = AppLocale.tr("排队等待下载", "Queued for Download");
            } else {
                primaryLabel = AppLocale.tr("下载已暂停 · 查看任务", "Download Paused · View Task");
            }
        } else if (localItem != null) {
            primaryLabel = DownloadedWallpaperActions.canApplyAsWallpaper(screen, localItem)
                    ? AppLocale.tr("设为壁纸", "Set as Wallpaper")
                    : AppLocale.tr("在「已下载」中查看", "View in Downloads");
        } else if (downloaded) {
            primaryLabel = AppLocale.tr("在「已下载」中查看", "View in Downloads");
        } else {
            primaryLabel = AppLocale.tr("下载壁纸", "Download Wallpaper");
        }
        if (!primaryLabel.equals(primaryButton.getText())) {
            primaryButton.setText(primaryLabel);
        }

        WorkshopTasks.Job convJob = findActiveJob(WorkshopTasks.Queue.CONVERSION);
        if (convJob != null) {
            final String convLabel;
            if (WorkshopService.running(convJob)) {
                convLabel = convJob.total > 0
                        ? AppLocale.trf("正在转换 MPKG (%d%%)", "Converting MPKG (%d%%)",
                                WorkshopTaskProgress.progressPercent(convJob.completed, convJob.total))
                        : AppLocale.tr("正在转换 MPKG…", "Converting MPKG…");
            } else if (convJob.queued()) {
                convLabel = AppLocale.tr("排队等待转换 MPKG", "Queued for MPKG Conversion");
            } else {
                convLabel = AppLocale.tr("MPKG 转换已暂停 · 查看任务", "MPKG Conversion Paused · View Task");
            }
            if (!convLabel.equals(sendButton.getText())) {
                sendButton.setText(convLabel);
            }
            sendButton.setVisibility(View.VISIBLE);
        } else if (localItem != null && canSendLocal(localItem)) {
            String sendLabel = AppLocale.tr("发送壁纸", "Send Wallpaper");
            if (!sendLabel.equals(sendButton.getText())) {
                sendButton.setText(sendLabel);
            }
            sendButton.setVisibility(View.VISIBLE);
        } else {
            sendButton.setVisibility(View.GONE);
        }

        boolean showLivePreview = localSceneTarget != null;
        boolean showLocalRow = localItem != null || showLivePreview;
        localActionsRow.setVisibility(showLocalRow ? View.VISIBLE : View.GONE);
        livePreviewButton.setVisibility(showLivePreview ? View.VISIBLE : View.GONE);
        openDownloadsButton.setVisibility(localItem != null ? View.VISIBLE : View.GONE);

        updateTaskProgressOverlay();
    }

    void refreshLocalState() {
        if (currentItem == null || screen.isDestroyed()) {
            return;
        }
        cancelLocalCheck();
        final int token = ++localCheckGen;
        final String targetId = currentItem.id;
        final Context appCtx = screen.getApplicationContext();
        try {
            localCheckRequest = runtime.disk.submit(() -> {
                WorkshopTasks.Downloaded found = WorkshopTasks.find(appCtx, targetId);
                MirageSceneEntry.Target target = found != null ? MirageSceneEntry.resolve(appCtx, targetId) : null;
                screen.runOnUiThread(() -> {
                    if (screen.isDestroyed() || token != localCheckGen
                            || currentItem == null || !targetId.equals(currentItem.id)) {
                        return;
                    }
                    localItem = found;
                    localSceneTarget = target;
                    refreshActionState();
                });
            });
        } catch (RuntimeException ignored) {
            // Best-effort local probe; action state remains consistent.
        }
    }

    void onSteamStatusChanged() {
        remoteDetails.onSteamStatusChanged();
    }

    void onDownloadModeChanged() {
        remoteDetails.onDownloadModeChanged();
        refreshActionState();
    }

    void setPreviewActive(boolean active) {
        previewActive = active;
        if (active && currentItem != null) {
            if (images.needsPreview(previewImage)) {
                images.loadPreview(
                        screen, previewImage, loadedAnimatedUrl, loadedPreviewUrl,
                        this::syncPreviewPlayback);
            }
            authorSection.resumeAvatar();
        }
        syncPreviewPlayback();
    }

    private void syncPreviewPlayback() {
        WorkshopImages.setPlaying(previewImage, previewActive && currentItem != null);
    }

    void close() {
        dismissActiveDialog();
        cancelLocalCheck();
        detachProgressOverlay();
        images.discardTile(previewImage);
        authorSection.close();
        remoteDetails.close();
    }

    private void onFullDetailsLoaded(WorkshopItem loaded) {
        if (currentItem == null || !currentItem.id.equals(loaded.id)) {
            return;
        }
        currentItem = loaded;
        titleView.setText(loaded.title);
        lastPillsItemId = null;
        authorSection.show(loaded.id, loaded.creatorSteamId);
        String nextPreview = loaded.preview == null ? "" : loaded.preview;
        String nextAnimated = loaded.animatedPreview == null || loaded.animatedPreview.isEmpty()
                ? nextPreview : loaded.animatedPreview;
        boolean previewChanged = (!nextPreview.isEmpty() || !nextAnimated.isEmpty())
                && (!nextPreview.equals(loadedPreviewUrl) || !nextAnimated.equals(loadedAnimatedUrl));
        if (previewChanged) {
            loadedPreviewUrl = nextPreview;
            loadedAnimatedUrl = nextAnimated;
            images.resetRetry(previewImage);
            images.loadPreview(screen, previewImage, loadedAnimatedUrl, loadedPreviewUrl, this::syncPreviewPlayback);
        }
        refreshActionState();
    }

    private WorkshopTasks.Job findActiveJob(WorkshopTasks.Queue queue) {
        if (currentItem == null) {
            return null;
        }
        boolean direct = screen.directMode();
        WorkshopTasks.Job match = null;
        for (WorkshopTasks.Job task : WorkshopTasks.tasks(screen, queue)) {
            if (currentItem.id.equals(task.id) && WorkshopTaskProgress.shows(task)) {
                match = match == null ? task : WorkshopTasks.preferDisplayTask(match, task, direct);
            }
        }
        return match;
    }

    private void updateTaskProgressOverlay() {
        if (currentItem == null) {
            detachProgressOverlay();
            return;
        }
        WorkshopTasks.Job active = callbacks.activeTaskFor(currentItem.id);
        WallpaperBakeState bakeState = callbacks.activeBakeState();
        WallpaperBakeState bake = bakeState != null && WorkshopTaskProgress.showsBake(bakeState)
                && currentItem.id.equals(bakeState.getSourceId()) ? bakeState : null;
        boolean preferBake = bake != null && (active == null || !WorkshopService.running(active));
        if (active == null && !preferBake) {
            detachProgressOverlay();
            return;
        }
        if (progressOverlay == null) {
            progressOverlay = new WorkshopTaskProgress(screen);
        }
        if (progressOverlay.getParent() != previewCard) {
            if (progressOverlay.getParent() instanceof ViewGroup old) {
                old.removeView(progressOverlay);
            }
            previewCard.addView(progressOverlay, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        }
        if (preferBake) {
            progressOverlay.renderBake(bake);
        } else {
            progressOverlay.render(active);
        }
    }

    private void detachProgressOverlay() {
        if (progressOverlay != null) {
            progressOverlay.stopAnimation();
            if (progressOverlay.getParent() instanceof ViewGroup parent) {
                parent.removeView(progressOverlay);
            }
        }
    }

    private void cancelLocalCheck() {
        localCheckGen++;
        if (localCheckRequest != null) {
            localCheckRequest.cancel(false);
            localCheckRequest = null;
        }
    }

    private void dismissActiveDialog() {
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
    }

    private static boolean canSendLocal(WorkshopTasks.Downloaded local) {
        return local.readyToSend()
                || (local.directory != null
                        && (SyncProtocol.isSupportedWallpaperType(local.type)
                                || WallpaperFilters.canConvert(local.type)));
    }

    private void onPrimaryClicked() {
        if (currentItem == null) {
            return;
        }
        WorkshopTasks.Job dlJob = findActiveJob(WorkshopTasks.Queue.DOWNLOAD);
        if (dlJob != null) {
            screen.openWorkshopTask(dlJob);
            return;
        }
        if (localItem != null) {
            if (DownloadedWallpaperActions.canApplyAsWallpaper(screen, localItem)) {
                callbacks.onApplyLocal(localItem);
            } else {
                openInDownloads();
            }
            return;
        }
        if (callbacks.isDownloaded(currentItem.id)) {
            openInDownloads();
            return;
        }
        callbacks.onDownload(currentItem);
    }

    private void onSendClicked() {
        WorkshopTasks.Job convJob = findActiveJob(WorkshopTasks.Queue.CONVERSION);
        if (convJob != null) {
            screen.openWorkshopTask(convJob);
            return;
        }
        WorkshopTasks.Downloaded local = localItem;
        if (local == null || (activeDialog != null && activeDialog.isShowing())) {
            return;
        }
        DownloadedWallpaperActions.showSendPicker(
                screen,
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
            SceneExportDialog.showForItem(screen, local, AppLocale.tr("转换并发送", "Convert & Send"),
                    options -> enqueueLocalConversionForSend(local, options, targetDeviceId));
            return;
        }
        if ("web".equalsIgnoreCase(local.type)) {
            WallpaperBakeDialog.showForWebMpkg(
                    screen,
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
        screen.startWorkshopJob(job);
        if (job.queued()) {
            screen.toast(AppLocale.tr(
                    "正在转换 MPKG，完成后将自动发送",
                    "Converting to MPKG; will send automatically when ready"));
        }
    }

    private void onLivePreviewClicked() {
        MirageSceneEntry.Target target = localSceneTarget;
        if (target == null || currentItem == null) {
            return;
        }
        String previewTitle = currentItem.title != null ? currentItem.title : "";
        WebWallpaperTrust.confirmIfNeeded(
                screen,
                target.type(),
                currentItem.id,
                previewTitle,
                () -> ScenePreviewActivity.launch(
                        screen,
                        target.type(),
                        target.file().getAbsolutePath(),
                        target.offset(),
                        target.length(),
                        currentItem.id,
                        previewTitle));
    }

    private void openInDownloads() {
        if (currentItem == null) {
            return;
        }
        screen.startActivity(new Intent(screen, DownloadedWallpapersActivity.class)
                .putExtra(DownloadedWallpapersActivity.EXTRA_OPEN_WALLPAPER_ID, currentItem.id)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }

    static boolean isMetaTag(String tag) {
        String lower = tag.trim().toLowerCase(Locale.ROOT);
        return "scene".equals(lower) || "video".equals(lower) || "web".equals(lower)
                || "preset".equals(lower) || "everyone".equals(lower)
                || "questionable".equals(lower) || "mature".equals(lower);
    }

    static String stripBbCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String stripped = BBCODE_TAG.matcher(raw).replaceAll("");
        return stripped.replace("\r\n", "\n").replaceAll("\n{3,}", "\n\n").trim();
    }
}
