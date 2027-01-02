package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.text.format.Formatter;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import cn.mirage.mobilehelper.protocol.PairingServer;
import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.SceneEngineSupport;
import cn.mirage.scene.ScenePreviewActivity;
import cn.mirage.scene.VideoWallpaperLauncher;
import cn.mirage.scene.VideoWallpaperState;
import cn.mirage.scene.WallpaperBakeConfig;
import cn.mirage.scene.WallpaperPlaylist;

/**
 * Cohesive dialog/action coordinator extracted from {@link DownloadedWallpapersActivity}
 * to keep library grid lifecycle separate from item action bottom sheet, export, import, and delete dialogs.
 */
final class DownloadedWallpaperActions {
    interface Host {
        boolean isExportBusy();
        String activeDesktopWallpaperId();
        void onRequestApplyDesktopWallpaper(WorkshopTasks.Downloaded item);
        void onRequestApplyLiveSceneOrWeb(WorkshopTasks.Downloaded item);
        void onRequestLivePreview(WorkshopTasks.Downloaded item, MirageSceneEntry.Target target);
        void onRequestSaveVideo(WorkshopTasks.Downloaded item);
        void onRequestConvert(WorkshopTasks.Downloaded item, boolean exportAfterConversion);
        void onRequestConvertAndSend(WorkshopTasks.Downloaded item, String targetDeviceId);
        void onRequestExportDestination(WorkshopTasks.Downloaded item, WallpaperExport.Format format);
        void onRequestDelete(WorkshopTasks.Downloaded item);
        void onRequestAlbumVideo();
        void onRequestVideoFile();
        void onRequestWallpaperArchive();
        void onBakeStarted();
        void onPreviewOpened(MiuixDialog dialog, ImageView poster, WorkshopTasks.Downloaded item,
                             AuthorSection author, WallpaperPreview previewFrame);
        void onPreviewDismissed(MiuixDialog dialog, ImageView poster, AuthorSection author,
                                WallpaperPreview previewFrame);
        void onSchedulePreviews();
    }

    private final DownloadedWallpapersActivity activity;
    private final WorkshopImages images;
    private final Host host;
    private MiuixDialog activeSecondaryDialog;
    private WorkshopRemoteDetailsController inspectorRemoteDetails;
    private int deleteCheckGeneration;

    static boolean canApplyAsWallpaper(Context context, WorkshopTasks.Downloaded item) {
        if (context == null || item == null) {
            return false;
        }
        String cleanType = item.type == null ? "" : item.type.trim().toLowerCase(Locale.ROOT);
        boolean isSceneOrWeb = SceneConfig.TYPE_SCENE.equals(cleanType)
                || SceneConfig.TYPE_WEB.equals(cleanType);
        if (isSceneOrWeb) {
            return MirageSceneEntry.isCandidateType(context, cleanType);
        }
        return item.hasVideo();
    }

    static boolean preferVideoApply(WorkshopTasks.Downloaded item) {
        if (item == null) {
            return false;
        }
        String cleanType = item.type == null ? "" : item.type.trim().toLowerCase(Locale.ROOT);
        boolean isSceneOrWeb = SceneConfig.TYPE_SCENE.equals(cleanType)
                || SceneConfig.TYPE_WEB.equals(cleanType);
        return !isSceneOrWeb && item.hasVideo();
    }

    /**
     * Shared launcher and result handler for the framing-preview -> apply live wallpaper flow,
     * used across Downloads, Wallpaper Details, and the Video Player.
     */
    static final class ApplyPreviewFlow {
        private final AppCompatActivity activity;
        private final ExecutorService worker;
        private final Runnable onApplied;
        private final ActivityResultLauncher<Intent> launcher;

        ApplyPreviewFlow(AppCompatActivity activity, ExecutorService worker, Runnable onApplied) {
            this.activity = activity;
            this.worker = worker;
            this.onApplied = onApplied;
            this.launcher = activity.registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    this::onPreviewResult);
        }

        void launch(WorkshopTasks.Downloaded item) {
            if (item == null || item.id == null || item.id.isEmpty()) {
                return;
            }
            launchInternal(item.id, item.title != null ? item.title : "", preferVideoApply(item));
        }

        void launch(WorkshopTasks.Downloaded item, boolean preferVideo) {
            if (item == null || item.id == null || item.id.isEmpty()) {
                return;
            }
            launchInternal(item.id, item.title != null ? item.title : "", preferVideo);
        }

        void launchById(String itemId, String fallbackTitle, boolean preferVideo) {
            launchInternal(itemId, fallbackTitle != null ? fallbackTitle : "", preferVideo);
        }

        void launchAutoById(String itemId, String fallbackTitle) {
            launchInternal(itemId, fallbackTitle != null ? fallbackTitle : "", null);
        }

        void launchWithTarget(WorkshopTasks.Downloaded item, MirageSceneEntry.Target target) {
            if (item == null || item.id == null || item.id.isEmpty()
                    || target == null || target.file() == null
                    || activity.isDestroyed() || activity.isFinishing() || worker.isShutdown()) {
                return;
            }
            final String itemId = item.id;
            final String title = item.title != null ? item.title : "";
            final Context appCtx = activity.getApplicationContext();
            final WeakReference<AppCompatActivity> actRef = new WeakReference<>(activity);
            try {
                worker.execute(() -> {
                    final VideoWallpaperState current = VideoWallpaperState.load(appCtx);
                    AppCompatActivity hostAct = actRef.get();
                    if (hostAct == null || hostAct.isDestroyed() || hostAct.isFinishing()) {
                        return;
                    }
                    hostAct.runOnUiThread(() -> {
                        if (activity.isDestroyed() || activity.isFinishing()) {
                            return;
                        }
                        openFramingPreview(
                                itemId,
                                title,
                                target.type(),
                                target.file(),
                                target.offset(),
                                target.length(),
                                current);
                    });
                });
            } catch (RuntimeException ignored) {
                WebWallpaperTrust.confirmIfNeeded(
                        activity,
                        target.type(),
                        itemId,
                        title,
                        () -> ScenePreviewActivity.launch(
                                activity,
                                target.type(),
                                target.file().getAbsolutePath(),
                                target.offset(),
                                target.length(),
                                itemId,
                                title));
            }
        }

        private void launchInternal(String itemId, String fallbackTitle, Boolean preferVideoOverride) {
            if (itemId == null || itemId.isEmpty() || activity.isDestroyed() || activity.isFinishing()) {
                return;
            }
            if (!VideoWallpaperLauncher.isLiveWallpaperSupported(activity)) {
                showMessage(AppLocale.tr("当前设备不支持动态壁纸", "Live wallpapers are not supported on this device"));
                return;
            }
            if (worker.isShutdown()) {
                return;
            }
            final Context appCtx = activity.getApplicationContext();
            final WeakReference<AppCompatActivity> actRef = new WeakReference<>(activity);
            try {
                worker.execute(() -> {
                    final String targetType;
                    final File targetFile;
                    final long offset;
                    final long length;
                    final String resolvedTitle;
                    final String errorMsg;

                    WorkshopTasks.Downloaded found = WorkshopTasks.find(appCtx, itemId);
                    boolean preferVideo = preferVideoOverride != null
                            ? preferVideoOverride
                            : preferVideoApply(found);

                    if (preferVideo) {
                        if (found == null) {
                            targetType = null;
                            targetFile = null;
                            offset = 0L;
                            length = 0L;
                            resolvedTitle = fallbackTitle;
                            errorMsg = AppLocale.tr("找不到本机壁纸文件", "Local wallpaper files not found");
                        } else {
                            resolvedTitle = found.title != null ? found.title : fallbackTitle;
                            WorkshopTasks.VideoSource source = null;
                            String videoErr = null;
                            try {
                                source = found.videoSource();
                            } catch (Exception e) {
                                videoErr = e.getMessage() != null && !e.getMessage().isEmpty()
                                        ? e.getMessage()
                                        : AppLocale.tr("无法读取视频壁纸源文件", "Unable to read video wallpaper source file");
                            }
                            if (videoErr != null) {
                                targetType = null;
                                targetFile = null;
                                offset = 0L;
                                length = 0L;
                                errorMsg = videoErr;
                            } else if (source == null || source.file() == null
                                    || !source.file().isFile() || source.length() <= 0L) {
                                targetType = null;
                                targetFile = null;
                                offset = 0L;
                                length = 0L;
                                errorMsg = AppLocale.tr(
                                        "该壁纸没有可用的视频文件",
                                        "No usable video file found for this wallpaper");
                            } else {
                                targetType = SceneConfig.TYPE_VIDEO;
                                targetFile = source.file();
                                offset = Math.max(0L, source.offset());
                                length = Math.max(0L, source.length());
                                errorMsg = null;
                            }
                        }
                    } else {
                        resolvedTitle = found != null && found.title != null ? found.title : fallbackTitle;
                        MirageSceneEntry.Target resolved = MirageSceneEntry.resolve(appCtx, itemId);
                        if (resolved == null || resolved.file() == null
                                || !SceneConfig.wallpaperSourceExists(
                                        resolved.type(), resolved.file().getAbsolutePath(), 0L, 0L)) {
                            targetType = null;
                            targetFile = null;
                            offset = 0L;
                            length = 0L;
                            errorMsg = AppLocale.tr("找不到有效的壁纸入口文件", "Valid wallpaper entry file not found");
                        } else if (SceneConfig.TYPE_SCENE.equals(resolved.type())
                                && !SceneEngineSupport.isSupported(appCtx)) {
                            targetType = null;
                            targetFile = null;
                            offset = 0L;
                            length = 0L;
                            errorMsg = AppLocale.tr(
                                    "当前设备或安装包不支持实时场景壁纸，可尝试烘焙为视频",
                                    "Live scene wallpaper is not supported on this device/build; try baking to video");
                        } else if (SceneConfig.TYPE_WEB.equals(resolved.type())
                                && !SceneEngineSupport.isWebSupported(appCtx)) {
                            targetType = null;
                            targetFile = null;
                            offset = 0L;
                            length = 0L;
                            errorMsg = AppLocale.tr(
                                    "当前设备 WebView 不可用，无法运行网页壁纸",
                                    "WebView is unavailable on this device; cannot run web wallpaper");
                        } else if (!SceneConfig.TYPE_SCENE.equals(resolved.type())
                                && !SceneConfig.TYPE_WEB.equals(resolved.type())) {
                            targetType = null;
                            targetFile = null;
                            offset = 0L;
                            length = 0L;
                            errorMsg = AppLocale.tr("不支持的壁纸类型", "Unsupported wallpaper type");
                        } else {
                            targetType = resolved.type();
                            targetFile = resolved.file();
                            offset = resolved.offset();
                            length = resolved.length();
                            errorMsg = null;
                        }
                    }

                    final VideoWallpaperState current = VideoWallpaperState.load(appCtx);
                    AppCompatActivity hostAct = actRef.get();
                    if (hostAct == null || hostAct.isDestroyed() || hostAct.isFinishing()) {
                        return;
                    }
                    hostAct.runOnUiThread(() -> {
                        if (activity.isDestroyed() || activity.isFinishing()) {
                            return;
                        }
                        if (errorMsg != null || targetFile == null || targetType == null) {
                            showMessage(errorMsg != null
                                    ? errorMsg
                                    : AppLocale.tr("无法打开壁纸预览", "Unable to open wallpaper preview"));
                            return;
                        }
                        openFramingPreview(
                                itemId, resolvedTitle, targetType, targetFile, offset, length, current);
                    });
                });
            } catch (RuntimeException ignored) {
                showMessage(AppLocale.tr("无法打开实时预览，请稍后重试", "Failed to open live preview; retry later"));
            }
        }

        private void openFramingPreview(
                String itemId,
                String title,
                String targetType,
                File targetFile,
                long offset,
                long length,
                VideoWallpaperState current) {
            final int initFill = current != null ? current.getFillMode() : SceneConfig.DEFAULT_FILL_MODE;
            final boolean sameItem = current != null
                    && itemId.equals(current.getWallpaperId())
                    && targetType.equals(current.getWallpaperType());
            final VideoWallpaperState.DualFraming initDualFraming = sameItem
                    ? current.getDualFraming()
                    : VideoWallpaperState.DualFraming.legacySingle(
                            initFill,
                            VideoWallpaperState.DEFAULT_ANCHOR_ZOOM,
                            VideoWallpaperState.DEFAULT_ANCHOR_POS,
                            VideoWallpaperState.DEFAULT_ANCHOR_POS);
            final int initPages = current != null
                    ? current.getHomeScrollPages()
                    : VideoWallpaperState.HOME_SCROLL_PAGES_AUTO;
            final int initAnchorPage = current != null
                    ? current.getAnchorPage()
                    : VideoWallpaperState.DEFAULT_ANCHOR_PAGE;
            WebWallpaperTrust.confirmIfNeeded(
                    activity,
                    targetType,
                    itemId,
                    title,
                    () -> launcher.launch(ScenePreviewActivity.createApplyIntent(
                            activity,
                            targetType,
                            targetFile.getAbsolutePath(),
                            offset,
                            length,
                            itemId,
                            title,
                            initDualFraming,
                            initPages,
                            initAnchorPage,
                            null)));
        }

        private void onPreviewResult(ActivityResult result) {
            if (result == null || result.getResultCode() != AppCompatActivity.RESULT_OK || result.getData() == null) {
                return;
            }
            Intent data = result.getData();
            String itemId = data.getStringExtra(ScenePreviewActivity.EXTRA_RESULT_WALLPAPER_ID);
            String type = SceneConfig.normalizeType(
                    data.getStringExtra(ScenePreviewActivity.EXTRA_RESULT_WALLPAPER_TYPE));
            if (itemId == null || itemId.isEmpty()) {
                return;
            }
            final VideoWallpaperState.DualFraming dualFraming =
                    ScenePreviewActivity.extractResultDualFraming(data);
            int anchorPage = data.getIntExtra(ScenePreviewActivity.EXTRA_RESULT_ANCHOR_PAGE, -1);
            int homeScrollPages = data.getIntExtra(ScenePreviewActivity.EXTRA_RESULT_HOME_SCROLL_PAGES, -1);
            if (activity instanceof SimpleScreen screen) {
                if (SceneConfig.TYPE_VIDEO.equals(type)) {
                    VideoWallpaperApplier.applyFromActivity(
                            screen,
                            itemId,
                            dualFraming,
                            anchorPage,
                            homeScrollPages,
                            onApplied);
                } else {
                    VideoWallpaperApplier.applySceneOrWebFromActivity(
                            screen,
                            itemId,
                            dualFraming,
                            anchorPage,
                            homeScrollPages,
                            onApplied);
                }
                return;
            }
            if (!SceneConfig.TYPE_VIDEO.equals(type) || worker.isShutdown()) {
                return;
            }
            if (!VideoWallpaperLauncher.isLiveWallpaperSupported(activity)) {
                showMessage(AppLocale.tr("当前设备不支持动态壁纸", "Live wallpapers are not supported on this device"));
                return;
            }
            final Context appCtx = activity.getApplicationContext();
            final WeakReference<AppCompatActivity> actRef = new WeakReference<>(activity);
            try {
                worker.execute(() -> {
                    VideoWallpaperApplier.ApplyResult applyResult = VideoWallpaperApplier.stageSync(
                            appCtx, itemId, dualFraming, anchorPage, homeScrollPages);
                    AppCompatActivity hostAct = actRef.get();
                    if (hostAct == null || hostAct.isDestroyed() || hostAct.isFinishing()) {
                        return;
                    }
                    hostAct.runOnUiThread(() -> {
                        if (activity.isDestroyed() || activity.isFinishing()) {
                            return;
                        }
                        switch (applyResult.outcome()) {
                            case HOT_SWAPPED -> {
                                Toast.makeText(
                                        activity,
                                        AppLocale.trf(
                                                "已切换桌面动态壁纸：%s",
                                                "Live wallpaper updated: %s",
                                                applyResult.title()),
                                        Toast.LENGTH_SHORT).show();
                                if (onApplied != null) {
                                    onApplied.run();
                                }
                            }
                            case STAGED_NEEDS_ENABLE -> {
                                if (onApplied != null) {
                                    onApplied.run();
                                }
                                VideoWallpaperLauncher.openLiveWallpaperPicker(activity);
                            }
                            case FAILED -> showMessage(applyResult.errorMessage());
                        }
                    });
                });
            } catch (RuntimeException ignored) {
                showMessage(AppLocale.tr("无法应用桌面壁纸，请稍后重试", "Failed to apply live wallpaper; please retry later"));
            }
        }

        private void showMessage(String message) {
            if (activity instanceof SimpleScreen screen) {
                screen.toast(message);
            } else {
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
            }
        }
    }

    DownloadedWallpaperActions(DownloadedWallpapersActivity activity, WorkshopImages images, Host host) {
        this.activity = activity;
        this.images = images;
        this.host = host;
    }

    void dismissSecondary() {
        deleteCheckGeneration++;
        releaseInspectorDetails();
        if (activeSecondaryDialog != null) {
            activeSecondaryDialog.dismiss();
            activeSecondaryDialog = null;
        }
    }

    void releaseInspectorDetails() {
        if (inspectorRemoteDetails != null) {
            inspectorRemoteDetails.close();
            inspectorRemoteDetails = null;
        }
    }

    void onInspectorDownloadModeChanged() {
        if (inspectorRemoteDetails != null) {
            inspectorRemoteDetails.onDownloadModeChanged();
        }
    }

    void onInspectorSteamStatusChanged() {
        if (inspectorRemoteDetails != null) {
            inspectorRemoteDetails.onSteamStatusChanged();
        }
    }

    void showDeferredMpkgExportPrompt(WorkshopTasks.Downloaded item, Runnable onChooseDestination) {
        if (item == null || activity.isDestroyed() || activity.isFinishing()) {
            return;
        }
        showTrackedSecondary(new MiuixDialog(activity)
                .title(AppLocale.tr("MPKG 已准备好导出", "MPKG Ready to Export"))
                .message(AppLocale.trf(
                        "“%s”已转换为 MPKG，请选择保存位置。",
                        "\"%s\" has finished converting to MPKG. Choose where to save it.",
                        item.title))
                .negative(AppLocale.tr("稍后", "Later"), null)
                .positive(AppLocale.tr("选择保存位置", "Choose Save Location"), onChooseDestination));
    }

    private void showTrackedSecondary(MiuixDialog dialog) {
        if (activeSecondaryDialog != null && activeSecondaryDialog.isShowing()) {
            return;
        }
        activeSecondaryDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeSecondaryDialog == dialog) {
                activeSecondaryDialog = null;
            }
        });
        dialog.show();
    }

    void showItemActions(WorkshopTasks.Downloaded item, ImageView tileImage, MiuixDialog currentPreview) {
        if (currentPreview != null) {
            return;
        }
        presentItemActions(item, tileImage, null);
    }

    void showItemActionsInInspector(
            WorkshopTasks.Downloaded item,
            ImageView tileImage,
            FrameLayout inspectorSlot) {
        if (item == null || inspectorSlot == null) {
            return;
        }
        presentItemActions(item, tileImage, inspectorSlot);
    }

    private void presentItemActions(
            WorkshopTasks.Downloaded item,
            @Nullable ImageView tileImage,
            @Nullable FrameLayout inspectorSlot) {
        final boolean inInspector = inspectorSlot != null;

        ImageView poster = new ImageView(activity);
        poster.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (tileImage != null && tileImage.getDrawable() instanceof BitmapDrawable bmpDrawable
                && bmpDrawable.getBitmap() != null && !bmpDrawable.getBitmap().isRecycled()) {
            poster.setImageBitmap(bmpDrawable.getBitmap());
        }
        boolean wideDialog = !inInspector && WindowLayout.usesWideDialog(activity);
        WallpaperPreview previewFrame = new WallpaperPreview(activity, poster);
        previewFrame.setBackgroundColor(Color.TRANSPARENT);
        if (wideDialog) {
            previewFrame.setHeroSizing(340, 0.56f, 0.85f);
        } else {
            previewFrame.setHeroMaxHeightDp(236);
        }

        String ratingLabel = WallpaperFilters.ratingLabel(item.rating);
        String typeLabel = WallpaperFilters.label(item.type);
        String sizeText = Formatter.formatFileSize(activity, item.size);
        String ratingAndSize = ratingLabel + " · " + sizeText;
        String metadata = typeLabel + " · " + ratingAndSize;

        String activeId = host.activeDesktopWallpaperId();
        boolean isActiveDesktop = item.id != null && !item.id.isEmpty() && item.id.equals(activeId);
        String originBadge = item.baked
                ? AppLocale.tr("已烘焙", "Baked")
                : item.local() ? AppLocale.tr("本地导入", "Local") : null;

        boolean workshopEnabled = WorkshopConsent.isEnabled(activity);
        AuthorSection author = (item.local() || !workshopEnabled)
                ? null : AuthorSection.inlineHeader(activity, images);

        final MiuixDialog[] dialogRef = new MiuixDialog[1];
        Runnable dismissSelf = () -> {
            if (dialogRef[0] != null) {
                dialogRef[0].dismiss();
            }
        };

        final String cleanType = item.type == null ? "" : item.type.trim().toLowerCase(Locale.ROOT);
        final boolean isSceneOrWeb = SceneConfig.TYPE_SCENE.equals(cleanType)
                || SceneConfig.TYPE_WEB.equals(cleanType);
        final boolean canLiveSceneOrWeb = isSceneOrWeb
                && MirageSceneEntry.isCandidateType(activity, cleanType);
        final boolean isVideoApply = !isSceneOrWeb && item.hasVideo();
        final boolean canBakeVideo = (isVideoApply
                || (item.readyToSend() && SceneConfig.TYPE_VIDEO.equals(cleanType)))
                && SceneEngineSupport.isVideoSupported();
        final boolean canBake = canLiveSceneOrWeb || canBakeVideo;
        final boolean canApplyDesktop = isVideoApply || canLiveSceneOrWeb;
        final boolean canPlayVideo = item.hasVideo()
                || (item.readyToSend() && SceneConfig.TYPE_VIDEO.equals(cleanType));
        final boolean canPlaylist = (item.hasVideo() || canLiveSceneOrWeb)
                && item.id != null && !item.id.isEmpty();
        final boolean canPeerSync = item.directory != null
                && SyncProtocol.isSupportedWallpaperType(item.type);
        final boolean canOfficialSend = item.readyToSend();
        final boolean canConvertMpkg = item.directory != null
                && WallpaperFilters.canConvert(item.type);
        final boolean canSend = canPeerSync || canOfficialSend || canConvertMpkg;
        final boolean canExport = item.hasVideo() || item.directory != null || item.readyToSend();

        final Context appCtx = activity.getApplicationContext();
        final WeakReference<DownloadedWallpapersActivity> activityRef = new WeakReference<>(activity);
        final WeakReference<MiuixDialog[]> dialogHolderRef = new WeakReference<>(dialogRef);
        final WeakReference<Host> hostRef = new WeakReference<>(host);

        final AtomicReference<MirageSceneEntry.Target> cachedSceneTarget = new AtomicReference<>();
        final AtomicBoolean sceneTargetResolved = new AtomicBoolean(false);
        if (canBake && !activity.isDestroyed()) {
            final String itemId = item.id;
            MirageExecutors.executeQuietly(SteamRuntime.get(appCtx).disk, () -> {
                MirageSceneEntry.Target resolved = MirageSceneEntry.resolve(appCtx, itemId);
                cachedSceneTarget.set(resolved);
                sceneTargetResolved.set(true);
            });
        }

        final Consumer<Consumer<MirageSceneEntry.Target>> withSceneTarget = onReady -> {
            if (sceneTargetResolved.get()) {
                onReady.accept(cachedSceneTarget.get());
                return;
            }
            MirageExecutors.executeQuietly(SteamRuntime.get(appCtx).disk, () -> {
                MirageSceneEntry.Target resolved = MirageSceneEntry.resolve(appCtx, item.id);
                cachedSceneTarget.set(resolved);
                sceneTargetResolved.set(true);
                DownloadedWallpapersActivity act = activityRef.get();
                if (act == null || act.isDestroyed() || act.isFinishing()) {
                    return;
                }
                act.runOnUiThread(() -> {
                    if (act.isDestroyed() || act.isFinishing()) {
                        return;
                    }
                    onReady.accept(resolved);
                });
            });
        };

        final Runnable launchVideoPlayer = () -> {
            dismissSelf.run();
            activity.startActivity(new Intent(activity, WallpaperVideoActivity.class)
                    .putExtra("id", item.id).putExtra("title", item.title));
        };

        final Runnable launchVideoWallpaperPreview = () -> {
            if (isVideoApply && VideoWallpaperLauncher.isLiveWallpaperSupported(activity)) {
                dismissSelf.run();
                host.onRequestApplyDesktopWallpaper(item);
                return;
            }
            dismissSelf.run();
            MirageExecutors.executeQuietly(SteamRuntime.get(appCtx).disk, () -> {
                WorkshopTasks.VideoSource source = null;
                try {
                    source = item.videoSource();
                } catch (Exception ignored) {
                    // Handled below as unavailable video source.
                }
                final WorkshopTasks.VideoSource resolvedSource = source;
                final DownloadedWallpapersActivity act = activityRef.get();
                if (act == null || act.isDestroyed() || act.isFinishing()) {
                    return;
                }
                act.runOnUiThread(() -> {
                    if (act.isDestroyed() || act.isFinishing()) {
                        return;
                    }
                    if (resolvedSource == null || resolvedSource.file() == null
                            || !resolvedSource.file().isFile() || resolvedSource.length() <= 0L) {
                        act.toast(AppLocale.tr(
                                "该壁纸没有可用的视频文件",
                                "No usable video file found for this wallpaper"));
                        return;
                    }
                    ScenePreviewActivity.launch(
                            act,
                            SceneConfig.TYPE_VIDEO,
                            resolvedSource.file().getAbsolutePath(),
                            resolvedSource.offset(),
                            resolvedSource.length(),
                            item.id,
                            item.title);
                });
            });
        };

        final Runnable launchLivePreview = () -> withSceneTarget.accept(target -> {
            if (target == null) {
                activity.toast(AppLocale.tr("找不到有效的壁纸入口文件", "Valid wallpaper entry file not found"));
                return;
            }
            dismissSelf.run();
            Host h = hostRef.get();
            if (h != null) {
                h.onRequestLivePreview(item, target);
            } else {
                WebWallpaperTrust.confirmIfNeeded(
                        activity,
                        target.type(),
                        item.id,
                        item.title,
                        () -> ScenePreviewActivity.launch(
                                activity,
                                target.type(),
                                target.file().getAbsolutePath(),
                                target.offset(),
                                target.length(),
                                item.id,
                                item.title));
            }
        });

        final BiConsumer<Boolean, Boolean> launchBake =
                (autoApplyDesktop, exportOnly) -> withSceneTarget.accept(target -> {
            if (target == null) {
                activity.toast(AppLocale.tr(
                        "找不到可烘焙的壁纸入口文件",
                        "No bakeable wallpaper entry file found"));
                return;
            }
            DownloadedWallpapersActivity act = activityRef.get();
            if (act == null || act.isDestroyed() || act.isFinishing()) {
                return;
            }
            WebWallpaperTrust.confirmIfNeeded(
                    act,
                    target.type(),
                    item.id,
                    item.title,
                    () -> openBakeDialog(
                            act, item, target, dialogRef, activityRef, hostRef, autoApplyDesktop, exportOnly));
        });

        final Runnable onApply = !canApplyDesktop ? null : () -> {
            dismissSelf.run();
            if (isVideoApply) {
                host.onRequestApplyDesktopWallpaper(item);
            } else {
                host.onRequestApplyLiveSceneOrWeb(item);
            }
        };

        final String previewLabel = (canPlayVideo || canLiveSceneOrWeb)
                ? AppLocale.tr("预览", "Preview") : null;
        final Runnable onPreview = canPlayVideo
                ? launchVideoWallpaperPreview
                : canLiveSceneOrWeb ? launchLivePreview : null;
        final String heroPreviewLabel = canPlayVideo
                ? AppLocale.tr("播放", "Play")
                : canLiveSceneOrWeb ? AppLocale.tr("预览", "Preview") : null;
        final Runnable onHeroClick = canPlayVideo
                ? launchVideoPlayer
                : canLiveSceneOrWeb ? launchLivePreview : null;

        final AtomicReference<WeakReference<MiuixDownloadedActionBar>> sheetRef = new AtomicReference<>();
        final AtomicReference<WeakReference<ScrollView>> containerRef = new AtomicReference<>();
        final WeakReference<FrameLayout> inspectorSlotRef =
                inInspector ? new WeakReference<>(inspectorSlot) : null;
        final Runnable syncPlaylistState = !canPlaylist ? null : () ->
                MirageExecutors.executeQuietly(SteamRuntime.get(appCtx).disk, () -> {
                    final boolean inPlaylist = WallpaperPlaylist.contains(appCtx, item.id);
                    final DownloadedWallpapersActivity act = activityRef.get();
                    if (act == null || act.isDestroyed() || act.isFinishing()) {
                        return;
                    }
                    act.runOnUiThread(() -> {
                        final MiuixDialog[] dHolder = dialogHolderRef.get();
                        final WeakReference<MiuixDownloadedActionBar> barRef = sheetRef.get();
                        final MiuixDownloadedActionBar bar = barRef != null ? barRef.get() : null;
                        final boolean alive;
                        if (inInspector) {
                            WeakReference<ScrollView> cRef = containerRef.get();
                            ScrollView c = cRef != null ? cRef.get() : null;
                            FrameLayout slot = inspectorSlotRef != null ? inspectorSlotRef.get() : null;
                            alive = c != null && slot != null && c.getParent() == slot;
                        } else {
                            alive = dHolder != null && dHolder[0] != null && dHolder[0].isShowing();
                        }
                        if (act.isDestroyed() || act.isFinishing() || !alive || bar == null) {
                            return;
                        }
                        bar.setPlaylistState(inPlaylist, true);
                    });
                });

        final Runnable onTogglePlaylist = !canPlaylist ? null : () -> {
            WeakReference<MiuixDownloadedActionBar> barRef = sheetRef.get();
            MiuixDownloadedActionBar bar = barRef != null ? barRef.get() : null;
            if (bar != null) {
                bar.setPlaylistBusy();
            }
            VideoWallpaperApplier.togglePlaylistFromActivity(activity, item.id, syncPlaylistState);
        };

        final Runnable onSend = !canSend ? null : () -> showSendOptions(item, dismissSelf);
        final Runnable onBakeAndExport = (canBake && (item.directory != null || item.readyToSend()))
                ? () -> launchBake.accept(false, true)
                : null;
        final Runnable onExport = !canExport ? null : () -> showExportOptions(item, onBakeAndExport);
        final Runnable onBakeToVideo = !canBake ? null : () -> launchBake.accept(false, false);
        final Runnable onDetails = (inInspector || item.local() || !workshopEnabled) ? null : () -> {
            dismissSelf.run();
            activity.startActivity(
                    new Intent(activity, DownloadedWallpaperDetailsActivity.class)
                            .putExtra("id", item.id).putExtra("title", item.title).putExtra("metadata", metadata));
        };
        final Runnable onDelete = () -> {
            dismissSelf.run();
            confirmDelete(item);
        };

        if (item.local() && item.hasVideo()) {
            previewFrame.setVideo(item);
        }

        final String wallpaperId = (item.id != null && !item.id.isEmpty() && !item.local())
                ? item.id : null;
        final Runnable onCopyWallpaperId = wallpaperId == null ? null : () -> activity.copyToClipboard(
                "Wallpaper ID",
                wallpaperId,
                AppLocale.trf("已复制壁纸 ID：%s", "Copied wallpaper ID: %s", wallpaperId));

        MiuixDownloadedActionBar sheetContent = new MiuixDownloadedActionBar.Builder(
                activity, previewFrame, onDelete)
                .title(item.title)
                .wallpaperId(wallpaperId)
                .onCopyWallpaperId(onCopyWallpaperId)
                .authorView(author != null ? author.rootView() : null)
                .localDescription(item.local() ? item.description : null)
                .activeDesktop(isActiveDesktop)
                .originBadge(originBadge)
                .typeLabel(typeLabel)
                .ratingAndSize(ratingAndSize)
                .previewLabel(previewLabel)
                .heroPreviewLabel(heroPreviewLabel)
                .onApply(onApply)
                .onPreview(onPreview)
                .onHeroClick(onHeroClick)
                .onTogglePlaylist(onTogglePlaylist)
                .onSend(onSend)
                .onExport(onExport)
                .onBakeToVideo(onBakeToVideo)
                .bakeVideoSource(canBakeVideo && !canLiveSceneOrWeb)
                .onDetails(onDetails)
                .build();
        sheetRef.set(new WeakReference<>(sheetContent));

        ScrollView container = new ScrollView(activity);
        container.setOverScrollMode(ScrollView.OVER_SCROLL_IF_CONTENT_SCROLLS);
        if (inInspector && !item.local() && workshopEnabled) {
            releaseInspectorDetails();
            LinearLayout inspectorContent = new LinearLayout(activity);
            inspectorContent.setOrientation(LinearLayout.VERTICAL);
            inspectorContent.addView(sheetContent, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            View divider = new View(activity);
            divider.setBackgroundColor(activity.getColor(R.color.mirage_divider));
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(MATCH_PARENT, activity.dp(1));
            divLp.topMargin = activity.dp(MirageSpace.M);
            divLp.bottomMargin = activity.dp(MirageSpace.XS);
            inspectorContent.addView(divider, divLp);
            inspectorRemoteDetails = new WorkshopRemoteDetailsController(
                    activity, inspectorContent, null, null, true, null);
            container.addView(inspectorContent, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        } else {
            container.addView(sheetContent);
        }
        container.setOnScrollChangeListener((view, x, y, oldX, oldY) -> host.onSchedulePreviews());
        containerRef.set(new WeakReference<>(container));

        if (inInspector) {
            container.setPadding(activity.dp(12), activity.dp(8), activity.dp(12), activity.dp(20));
            inspectorSlot.removeAllViews();
            inspectorSlot.addView(container, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
            host.onPreviewOpened(null, poster, item, author, previewFrame);
            if (inspectorRemoteDetails != null) {
                inspectorRemoteDetails.load(item.id, null);
            }
        } else {
            MiuixDialog dialog = new MiuixDialog(activity)
                    .maxWidthDp(wideDialog
                            ? WindowLayout.WIDE_DIALOG_MAX_WIDTH_DP
                            : WindowLayout.DEFAULT_DIALOG_MAX_WIDTH_DP)
                    .content(container)
                    .negative(AppLocale.tr("关闭", "Close"), null);
            dialogRef[0] = dialog;
            host.onPreviewOpened(dialog, poster, item, author, previewFrame);
            dialog.setOnDismissListener(closed -> host.onPreviewDismissed(dialog, poster, author, previewFrame));
            dialog.show();
        }
        if (syncPlaylistState != null && !activity.isDestroyed()) {
            syncPlaylistState.run();
        }
        images.loadLocal(activity, poster, item, 960, host::onSchedulePreviews);
        if (author != null) {
            author.showForDownload(item.id);
        }
    }

    private void showSendOptions(WorkshopTasks.Downloaded item, Runnable dismissMain) {
        showSendPicker(
                activity,
                item,
                dismissMain,
                host::onRequestConvertAndSend,
                this::showTrackedSecondary);
    }

    static void showSendPicker(
            SimpleScreen activity,
            WorkshopTasks.Downloaded item,
            Runnable dismissParent,
            BiConsumer<WorkshopTasks.Downloaded, String> onRequestConvertForSend,
            Consumer<MiuixDialog> showDialog) {
        List<MiuixSendMenu.Section> sections = new ArrayList<>(2);
        final MiuixDialog[] sendDialogRef = new MiuixDialog[1];
        Runnable dismissSendDialog = () -> {
            if (sendDialogRef[0] != null) {
                sendDialogRef[0].dismiss();
            }
        };

        if (item.directory != null && SyncProtocol.isSupportedWallpaperType(item.type)) {
            PeerSyncService peerSvc = PeerSyncService.activeInstance();
            List<SyncNsdDiscovery.DiscoveredPeer> onlinePeers = (peerSvc != null && peerSvc.isRunning())
                    ? new ArrayList<>(peerSvc.onlineTrustedPeers()) : List.of();
            if (!onlinePeers.isEmpty()) {
                onlinePeers.sort(Comparator.comparing(
                        p -> p.name() != null && !p.name().isEmpty() ? p.name() : p.deviceId(),
                        String.CASE_INSENSITIVE_ORDER));
                List<MiuixSendMenu.Target> targets = new ArrayList<>(onlinePeers.size());
                for (SyncNsdDiscovery.DiscoveredPeer peer : onlinePeers) {
                    String name = peer.name() != null && !peer.name().isEmpty()
                            ? peer.name() : peer.deviceId();
                    boolean desktop = !"android".equalsIgnoreCase(peer.platform())
                            && !"ios".equalsIgnoreCase(peer.platform());
                    targets.add(new MiuixSendMenu.Target(
                            AppLocale.trf("发送至 %s", "Send to %s", name),
                            null,
                            desktop,
                            () -> {
                                dismissSendDialog.run();
                                if (dismissParent != null) {
                                    dismissParent.run();
                                }
                                sendViaPeerSync(activity, item, peer);
                            }));
                }
                sections.add(new MiuixSendMenu.Section(
                        AppLocale.tr("Mirage 互传 (原版壁纸)", "Mirage Peer Sync (Original)"),
                        targets));
            }
        }

        boolean canOfficial = item.readyToSend()
                || (item.directory != null && WallpaperFilters.canConvert(item.type));
        if (canOfficial) {
            PairingService pairingSvc = PairingService.activeInstance();
            List<PairingServer.Device> connected = pairingSvc != null
                    ? new ArrayList<>(pairingSvc.connectedDevices()) : List.of();
            if (!connected.isEmpty()) {
                connected.sort(Comparator.comparing(
                        d -> d.name != null ? d.name : "",
                        String.CASE_INSENSITIVE_ORDER));
                List<MiuixSendMenu.Target> targets = new ArrayList<>(connected.size());
                String convertHint = item.readyToSend()
                        ? null
                        : SceneConfig.TYPE_WEB.equalsIgnoreCase(item.type)
                                ? AppLocale.tr("将烘焙为视频 MPKG 并发送", "Bake to video MPKG & send")
                                : AppLocale.tr("自动转换 MPKG 并发送", "Auto-convert to MPKG & send");
                for (PairingServer.Device device : connected) {
                    String name = device.name != null && !device.name.isEmpty()
                            ? device.name : AppLocale.tr("官方 App", "Official App");
                    targets.add(new MiuixSendMenu.Target(
                            AppLocale.trf("发送至 %s", "Send to %s", name),
                            convertHint,
                            false,
                            () -> {
                                dismissSendDialog.run();
                                if (item.readyToSend()) {
                                    if (dismissParent != null) {
                                        dismissParent.run();
                                    }
                                    PackageSender.sendDirectly(
                                            activity,
                                            item.packageFile,
                                            device.identifier,
                                            item.directory != null ? item.id : null);
                                } else if (onRequestConvertForSend != null) {
                                    onRequestConvertForSend.accept(item, device.identifier);
                                }
                            }));
                }
                sections.add(new MiuixSendMenu.Section(
                        AppLocale.tr("官方 Wallpaper Engine (MPKG)", "Official Wallpaper Engine (MPKG)"),
                        targets));
            }
        }

        if (sections.isEmpty()) {
            showDialog.accept(new MiuixDialog(activity)
                    .title(AppLocale.tr("发送壁纸", "Send Wallpaper"))
                    .message(AppLocale.tr(
                            "暂无在线的已配对设备。请先在设备互传设置中配对并保持对方在线。",
                            "No online paired devices right now. Pair and connect a device in settings first."))
                    .positive(AppLocale.tr("Mirage 互传", "Mirage Sync"), () -> {
                        if (dismissParent != null) {
                            dismissParent.run();
                        }
                        activity.openPeerSync();
                    })
                    .neutral(AppLocale.tr("官方 App", "Official App"), () -> {
                        if (dismissParent != null) {
                            dismissParent.run();
                        }
                        activity.openOfficialTransfer();
                    })
                    .negative(AppLocale.tr("取消", "Cancel"), null));
            return;
        }

        MiuixSendMenu menu = new MiuixSendMenu(activity, sections);
        MiuixDialog dialog = new MiuixDialog(activity)
                .content(menu)
                .negative(AppLocale.tr("取消", "Cancel"), null);
        sendDialogRef[0] = dialog;
        showDialog.accept(dialog);
    }

    static boolean canBatchConvert(WorkshopTasks.Downloaded item) {
        return item != null && item.directory != null && WallpaperFilters.canConvert(item.type);
    }

    static boolean canBatchSend(WorkshopTasks.Downloaded item) {
        if (item == null) {
            return false;
        }
        return item.readyToSend()
                || (item.directory != null
                        && (SyncProtocol.isSupportedWallpaperType(item.type)
                                || WallpaperFilters.canConvert(item.type)));
    }

    static boolean canBatchBake(Context context, WorkshopTasks.Downloaded item) {
        if (context == null || item == null) {
            return false;
        }
        String cleanType = item.type == null ? "" : item.type.trim().toLowerCase(Locale.ROOT);
        boolean isSceneOrWeb = SceneConfig.TYPE_SCENE.equals(cleanType)
                || SceneConfig.TYPE_WEB.equals(cleanType);
        if (isSceneOrWeb) {
            return MirageSceneEntry.isCandidateType(context, cleanType);
        }
        boolean hasVideo = item.hasVideo() || (item.readyToSend() && SceneConfig.TYPE_VIDEO.equals(cleanType));
        return hasVideo && SceneEngineSupport.isVideoSupported();
    }

    void showBatchSendPicker(
            List<WorkshopTasks.Downloaded> selectedItems,
            BiConsumer<List<WorkshopTasks.Downloaded>, String> onOfficialBatchConvertAndSend,
            Runnable onDispatched) {
        if (selectedItems == null || selectedItems.isEmpty()) {
            return;
        }
        List<WorkshopTasks.Downloaded> peerItems = new ArrayList<>();
        List<WorkshopTasks.Downloaded> officialReady = new ArrayList<>();
        List<WorkshopTasks.Downloaded> officialNeedConvert = new ArrayList<>();
        for (WorkshopTasks.Downloaded item : selectedItems) {
            if (item == null) {
                continue;
            }
            if (item.directory != null && SyncProtocol.isSupportedWallpaperType(item.type)) {
                peerItems.add(item);
            }
            if (item.readyToSend()) {
                officialReady.add(item);
            } else if (item.directory != null && WallpaperFilters.canConvert(item.type)) {
                officialNeedConvert.add(item);
            }
        }
        int totalCount = selectedItems.size();
        List<MiuixSendMenu.Section> sections = new ArrayList<>(2);
        final MiuixDialog[] sendDialogRef = new MiuixDialog[1];
        Runnable dismissSendDialog = () -> {
            if (sendDialogRef[0] != null) {
                sendDialogRef[0].dismiss();
            }
        };

        if (!peerItems.isEmpty()) {
            PeerSyncService peerSvc = PeerSyncService.activeInstance();
            List<SyncNsdDiscovery.DiscoveredPeer> onlinePeers = (peerSvc != null && peerSvc.isRunning())
                    ? new ArrayList<>(peerSvc.onlineTrustedPeers()) : List.of();
            if (!onlinePeers.isEmpty()) {
                onlinePeers.sort(Comparator.comparing(
                        p -> p.name() != null && !p.name().isEmpty() ? p.name() : p.deviceId(),
                        String.CASE_INSENSITIVE_ORDER));
                int peerSkipped = totalCount - peerItems.size();
                String peerHint = peerSkipped > 0
                        ? AppLocale.trf(
                                "将排队发送 %d 项（跳过 %d 项不支持）",
                                "Queue %d item(s) (%d unsupported skipped)",
                                peerItems.size(), peerSkipped)
                        : AppLocale.trf("将排队发送 %d 项壁纸", "Queue %d wallpaper(s)", peerItems.size());
                List<MiuixSendMenu.Target> targets = new ArrayList<>(onlinePeers.size());
                for (SyncNsdDiscovery.DiscoveredPeer peer : onlinePeers) {
                    String name = peer.name() != null && !peer.name().isEmpty()
                            ? peer.name() : peer.deviceId();
                    boolean desktop = !"android".equalsIgnoreCase(peer.platform())
                            && !"ios".equalsIgnoreCase(peer.platform());
                    targets.add(new MiuixSendMenu.Target(
                            AppLocale.trf("发送至 %s", "Send to %s", name),
                            peerHint,
                            desktop,
                            () -> {
                                dismissSendDialog.run();
                                if (onDispatched != null) {
                                    onDispatched.run();
                                }
                                sendBatchViaPeerSync(activity, peerItems, peerSkipped, peer);
                            }));
                }
                sections.add(new MiuixSendMenu.Section(
                        AppLocale.tr("Mirage 互传 (原版壁纸)", "Mirage Peer Sync (Original)"),
                        targets));
            }
        }

        if (!officialReady.isEmpty() || !officialNeedConvert.isEmpty()) {
            PairingService pairingSvc = PairingService.activeInstance();
            List<PairingServer.Device> connected = pairingSvc != null
                    ? new ArrayList<>(pairingSvc.connectedDevices()) : List.of();
            if (!connected.isEmpty()) {
                connected.sort(Comparator.comparing(
                        d -> d.name != null ? d.name : "",
                        String.CASE_INSENSITIVE_ORDER));
                int officialSkipped = totalCount - officialReady.size() - officialNeedConvert.size();
                String officialHint = formatBatchOfficialHint(
                        officialReady.size(), officialNeedConvert.size(), officialSkipped);
                List<MiuixSendMenu.Target> targets = new ArrayList<>(connected.size());
                for (PairingServer.Device device : connected) {
                    String name = device.name != null && !device.name.isEmpty()
                            ? device.name : AppLocale.tr("官方 App", "Official App");
                    targets.add(new MiuixSendMenu.Target(
                            AppLocale.trf("发送至 %s", "Send to %s", name),
                            officialHint,
                            false,
                            () -> {
                                dismissSendDialog.run();
                                PackageSender.confirmSwitchToOfficial(activity, () -> {
                                    if (onDispatched != null) {
                                        onDispatched.run();
                                    }
                                    int sentDirectly = 0;
                                    int directFailed = 0;
                                    if (!officialReady.isEmpty()) {
                                        activity.notifications();
                                        for (WorkshopTasks.Downloaded ready : officialReady) {
                                            boolean ok = PackageSender.queueFileQuietly(
                                                    activity,
                                                    ready.packageFile,
                                                    device.identifier,
                                                    ready.directory != null ? ready.id : null);
                                            if (ok) {
                                                sentDirectly++;
                                            } else {
                                                directFailed++;
                                            }
                                        }
                                    }
                                    if (!officialNeedConvert.isEmpty() && onOfficialBatchConvertAndSend != null) {
                                        if (sentDirectly > 0) {
                                            Toast.makeText(
                                                    activity,
                                                    AppLocale.trf(
                                                            "已将 %d 项直接加入传输队列，剩余 %d 项待转换",
                                                            "Queued %d transfer(s); %d more need conversion",
                                                            sentDirectly, officialNeedConvert.size()),
                                                    Toast.LENGTH_SHORT).show();
                                        }
                                        onOfficialBatchConvertAndSend.accept(officialNeedConvert, device.identifier);
                                    } else {
                                        int skippedTotal = officialSkipped + directFailed;
                                        if (sentDirectly > 0 && skippedTotal > 0) {
                                            activity.toast(AppLocale.trf(
                                                    "已加入传输队列 %d 项（跳过 %d 项）",
                                                    "Added %d to transfer queue (%d skipped)",
                                                    sentDirectly, skippedTotal));
                                        } else if (sentDirectly > 0) {
                                            activity.toast(AppLocale.trf(
                                                    "已加入传输队列 %d 项",
                                                    "Added %d to transfer queue",
                                                    sentDirectly));
                                        } else {
                                            activity.toast(AppLocale.tr(
                                                    "无法将所选壁纸加入传输队列",
                                                    "Unable to queue selected wallpapers for transfer"));
                                        }
                                    }
                                });
                            }));
                }
                sections.add(new MiuixSendMenu.Section(
                        AppLocale.tr("官方 Wallpaper Engine (MPKG)", "Official Wallpaper Engine (MPKG)"),
                        targets));
            }
        }

        if (sections.isEmpty()) {
            showTrackedSecondary(new MiuixDialog(activity)
                    .title(AppLocale.tr("批量发送壁纸", "Batch Send Wallpapers"))
                    .message(AppLocale.tr(
                            "暂无在线的已配对设备。请先在设备互传设置中配对并保持对方在线。",
                            "No online paired devices right now. Pair and connect a device in settings first."))
                    .positive(AppLocale.tr("Mirage 互传", "Mirage Sync"), () -> {
                        if (onDispatched != null) {
                            onDispatched.run();
                        }
                        activity.openPeerSync();
                    })
                    .neutral(AppLocale.tr("官方 App", "Official App"), () -> {
                        if (onDispatched != null) {
                            onDispatched.run();
                        }
                        activity.openOfficialTransfer();
                    })
                    .negative(AppLocale.tr("取消", "Cancel"), null));
            return;
        }

        MiuixSendMenu menu = new MiuixSendMenu(activity, sections);
        MiuixDialog dialog = new MiuixDialog(activity)
                .content(menu)
                .negative(AppLocale.tr("取消", "Cancel"), null);
        sendDialogRef[0] = dialog;
        showTrackedSecondary(dialog);
    }

    private static String formatBatchOfficialHint(int readyCount, int convertCount, int skippedCount) {
        List<String> parts = new ArrayList<>(3);
        if (readyCount > 0) {
            parts.add(AppLocale.trf("直接发送 %d 项", "Send %d directly", readyCount));
        }
        if (convertCount > 0) {
            parts.add(AppLocale.trf("自动转换并发送 %d 项", "Auto-convert & send %d", convertCount));
        }
        if (skippedCount > 0) {
            parts.add(AppLocale.trf("跳过 %d 项", "Skip %d", skippedCount));
        }
        return String.join(" · ", parts);
    }

    private static void sendBatchViaPeerSync(
            SimpleScreen activity,
            List<WorkshopTasks.Downloaded> items,
            int preSkipped,
            SyncNsdDiscovery.DiscoveredPeer peer) {
        PeerSyncService peerSvc = PeerSyncService.activeInstance();
        if (peerSvc == null || !peerSvc.isRunning()) {
            activity.toast(AppLocale.tr("Mirage 互传服务未运行", "Mirage Peer Sync is not running"));
            return;
        }
        activity.notifications();
        int[] stats = {0, preSkipped};
        enqueuePeerBatchNext(activity, peerSvc, items, 0, peer, stats);
    }

    private static void enqueuePeerBatchNext(
            SimpleScreen activity,
            PeerSyncService peerSvc,
            List<WorkshopTasks.Downloaded> items,
            int index,
            SyncNsdDiscovery.DiscoveredPeer peer,
            int[] stats) {
        if (index >= items.size()) {
            if (!activity.isDestroyed()) {
                int added = stats[0];
                int skipped = stats[1];
                if (added > 0 && skipped > 0) {
                    activity.toast(AppLocale.trf(
                            "已加入传输队列 %d 项（跳过 %d 项不支持或已在队列）",
                            "Added %d to transfer queue (%d skipped)",
                            added, skipped));
                } else if (added > 0) {
                    activity.toast(AppLocale.trf("已加入传输队列 %d 项", "Added %d to transfer queue", added));
                } else {
                    activity.toast(AppLocale.tr(
                            "所选壁纸不支持发送或已在传输队列中",
                            "Selected wallpapers are unsupported or already queued"));
                }
            }
            return;
        }
        WorkshopTasks.Downloaded current = items.get(index);
        peerSvc.enqueueWallpaper(
                current.id,
                peer,
                null,
                feedback -> {
                    if (feedback != null
                            && (feedback.status() == PeerTransferQueue.EnqueueStatus.STARTED
                                    || feedback.status() == PeerTransferQueue.EnqueueStatus.QUEUED)) {
                        stats[0]++;
                    } else {
                        stats[1]++;
                    }
                    enqueuePeerBatchNext(activity, peerSvc, items, index + 1, peer, stats);
                },
                null);
    }

    private static void sendViaPeerSync(
            SimpleScreen activity, WorkshopTasks.Downloaded item, SyncNsdDiscovery.DiscoveredPeer peer) {
        PeerSyncService peerSvc = PeerSyncService.activeInstance();
        if (peerSvc == null || !peerSvc.isRunning()) {
            activity.toast(AppLocale.tr("Mirage 互传服务未运行", "Mirage Peer Sync is not running"));
            return;
        }
        activity.notifications();
        final boolean[] handledByEnqueue = {false};
        peerSvc.enqueueWallpaper(
                item.id,
                peer,
                null,
                feedback -> {
                    if (activity.isDestroyed() || feedback == null) {
                        return;
                    }
                    if (feedback.status() == PeerTransferQueue.EnqueueStatus.QUEUED) {
                        Toast.makeText(
                                activity,
                                AppLocale.trf(
                                        "已加入传输队列（前面还有 %d 项）",
                                        "Added to transfer queue (%d ahead)",
                                        feedback.queuePosition()),
                                Toast.LENGTH_SHORT).show();
                    } else if (feedback.status() == PeerTransferQueue.EnqueueStatus.DUPLICATE
                            || (feedback.status() == null
                                    && feedback.errorMessage() != null
                                    && !feedback.errorMessage().isEmpty())) {
                        handledByEnqueue[0] = true;
                        activity.toast(feedback.errorMessage());
                    }
                },
                err -> {
                    if (!handledByEnqueue[0] && err != null && !err.isEmpty() && !activity.isDestroyed()) {
                        activity.toast(err);
                    }
                });
    }

    private static void openBakeDialog(
            DownloadedWallpapersActivity act,
            WorkshopTasks.Downloaded item,
            MirageSceneEntry.Target target,
            MiuixDialog[] holder,
            WeakReference<DownloadedWallpapersActivity> activityRef,
            WeakReference<Host> hostRef,
            boolean defaultAutoApplyDesktop,
            boolean exportOnly) {
        if (holder[0] != null) {
            holder[0].dismiss();
        }
        String itemTitle = item.title;
        BiConsumer<WallpaperBakeConfig, Boolean> enqueue = (cfg, autoApplyDesktop) -> {
            DownloadedWallpapersActivity hostAct = activityRef.get();
            if (hostAct == null || hostAct.isDestroyed() || hostAct.isFinishing()) {
                return;
            }
            WorkshopService.EnqueueResult result = WorkshopService.enqueueBake(hostAct, cfg, exportOnly);
            if (result == WorkshopService.EnqueueResult.STARTED
                    || result == WorkshopService.EnqueueResult.QUEUED) {
                if (!exportOnly && Boolean.TRUE.equals(autoApplyDesktop)) {
                    VideoWallpaperApplier.markAutoApplyAfterBake(hostAct, cfg.getJobId());
                }
                final String startedMsg;
                if (exportOnly) {
                    startedMsg = result == WorkshopService.EnqueueResult.QUEUED
                            ? AppLocale.trf(
                                    "已加入烘焙队列，完成后自动导出视频：%s",
                                    "Queued bake; will export video when done: %s",
                                    itemTitle)
                            : AppLocale.trf(
                                    "正在烘焙，完成后将自动导出视频并清理临时产物：%s",
                                    "Baking; will export video and clean up temp files: %s",
                                    itemTitle);
                } else {
                    startedMsg = result == WorkshopService.EnqueueResult.QUEUED
                            ? AppLocale.trf("已加入烘焙队列：%s", "Added to bake queue: %s", itemTitle)
                            : AppLocale.trf("已开始后台烘焙：%s", "Background bake started: %s", itemTitle);
                }
                Toast.makeText(hostAct, startedMsg, Toast.LENGTH_SHORT).show();
                Host h = hostRef.get();
                if (h != null) {
                    h.onBakeStarted();
                }
            } else if (result == WorkshopService.EnqueueResult.DUPLICATE) {
                Toast.makeText(
                        hostAct,
                        AppLocale.tr("该壁纸已在烘焙队列中", "Already in the bake queue"),
                        Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(
                        hostAct,
                        AppLocale.tr("无法启动壁纸烘焙，请回到前台后重试", "Unable to start bake; return to foreground and retry"),
                        Toast.LENGTH_SHORT).show();
            }
        };
        if (exportOnly) {
            WallpaperBakeDialog.showForExport(act, item, target, cfg -> enqueue.accept(cfg, false));
        } else {
            WallpaperBakeDialog.show(act, item, target, defaultAutoApplyDesktop, enqueue);
        }
    }

    void showVideoImportSources() {
        showTrackedSecondary(new MiuixDialog(activity).title(AppLocale.tr("导入", "Import"))
                .items(new String[]{
                        AppLocale.tr("从相册选择", "Choose from Gallery"),
                        AppLocale.tr("从文件选择视频", "Choose Video from Files"),
                        AppLocale.tr("导入壁纸 ZIP / MPKG", "Import Wallpaper ZIP / MPKG")
                }, index -> {
                    if (index == 0) {
                        host.onRequestAlbumVideo();
                    } else if (index == 1) {
                        host.onRequestVideoFile();
                    } else {
                        host.onRequestWallpaperArchive();
                    }
                }).negative(AppLocale.tr("取消", "Cancel"), null));
    }

    void showExportOptions(WorkshopTasks.Downloaded item, Runnable onBakeAndExport) {
        if (host.isExportBusy()) {
            return;
        }
        List<String> labels = new ArrayList<>(4);
        List<Runnable> callbacks = new ArrayList<>(4);

        if (item.hasVideo()) {
            labels.add(AppLocale.tr("保存视频到相册", "Save Video to Gallery"));
            callbacks.add(() -> host.onRequestSaveVideo(item));
        }
        if (item.directory != null) {
            labels.add(WallpaperExport.Format.ORIGINAL.label());
            callbacks.add(() -> host.onRequestExportDestination(item, WallpaperExport.Format.ORIGINAL));
        }
        if (item.readyToSend() || (item.directory != null && WallpaperFilters.canConvert(item.type))) {
            labels.add(WallpaperExport.Format.MPKG.label());
            callbacks.add(() -> {
                if (!item.readyToSend()) {
                    host.onRequestConvert(item, true);
                } else {
                    host.onRequestExportDestination(item, WallpaperExport.Format.MPKG);
                }
            });
        }
        if (onBakeAndExport != null) {
            labels.add(item.hasVideo()
                    ? AppLocale.tr("裁切转码后导出视频", "Crop/Transcode & Export")
                    : AppLocale.tr("烘焙后导出视频", "Bake & Export Video"));
            callbacks.add(onBakeAndExport);
        }
        if (item.readyToSend() && item.directory != null && WallpaperFilters.canConvert(item.type)) {
            labels.add(AppLocale.tr("重新转换 MPKG", "Re-convert MPKG"));
            callbacks.add(() -> host.onRequestConvert(item, false));
        }

        if (callbacks.isEmpty()) {
            activity.toast(AppLocale.tr("本机没有可导出的壁纸文件", "No exportable wallpaper files found on this device"));
            return;
        }
        if (callbacks.size() == 1) {
            callbacks.get(0).run();
            return;
        }
        showTrackedSecondary(new MiuixDialog(activity)
                .title(AppLocale.tr("导出与保存", "Export & Save"))
                .items(labels.toArray(new String[0]), index -> callbacks.get(index).run())
                .negative(AppLocale.tr("取消", "Cancel"), null));
    }

    void confirmDelete(WorkshopTasks.Downloaded item) {
        if (WorkshopTasks.inUse(activity, item.id)) {
            activity.toast(AppLocale.tr("该壁纸正在使用，请先取消对应任务", "Wallpaper is in use; cancel its task first"));
            return;
        }
        if (activeSecondaryDialog != null && activeSecondaryDialog.isShowing()) {
            return;
        }
        final Context appCtx = activity.getApplicationContext();
        final WeakReference<DownloadedWallpapersActivity> actRef = new WeakReference<>(activity);
        final int token = ++deleteCheckGeneration;
        MirageExecutors.executeQuietly(SteamRuntime.get(appCtx).disk, () -> {
            VideoWallpaperState st = VideoWallpaperState.load(appCtx);
            boolean activeOnDesktop = item.id != null && !item.id.isEmpty()
                    && item.id.equals(st.getWallpaperId())
                    && st.hasValidSource()
                    && VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx);
            boolean activeIsVideo = activeOnDesktop && SceneConfig.TYPE_VIDEO.equals(st.getWallpaperType());
            DownloadedWallpapersActivity act = actRef.get();
            if (act == null || act.isDestroyed() || act.isFinishing()) {
                return;
            }
            act.runOnUiThread(() -> {
                if (act.isDestroyed() || act.isFinishing() || token != deleteCheckGeneration) {
                    return;
                }
                if (WorkshopTasks.inUse(act, item.id)) {
                    act.toast(AppLocale.tr("该壁纸正在使用，请先取消对应任务", "Wallpaper is in use; cancel its task first"));
                    return;
                }
                final String message;
                if (activeOnDesktop && !activeIsVideo) {
                    message = AppLocale.trf(
                            "“%s”正用作当前桌面动态壁纸。删除后将清除本机文件，桌面会变为空白，需要重新设置其他壁纸。",
                            "\"%s\" is currently your active live wallpaper. Deleting it removes local files "
                                    + "and leaves your home screen blank until you set another wallpaper.",
                            item.title);
                } else if (activeOnDesktop) {
                    message = AppLocale.trf(
                            "“%s”正用作当前桌面动态壁纸。删除会清除本机文件与转换包，桌面仍会继续播放已缓存的副本，直到你切换其他壁纸。",
                            "\"%s\" is currently your active live wallpaper. Local files and packages will be "
                                    + "deleted, while the cached copy keeps playing on your home screen until you "
                                    + "switch wallpapers.",
                            item.title);
                } else {
                    message = AppLocale.trf(
                            "“%s”及其转换包将从本机删除，此操作无法撤销。",
                            "\"%s\" and its converted package will be deleted from this device. This cannot be undone.",
                            item.title);
                }
                showTrackedSecondary(new MiuixDialog(act)
                        .title(AppLocale.tr("删除本机壁纸？", "Delete local wallpaper?"))
                        .message(message)
                        .negative(AppLocale.tr("取消", "Cancel"), null)
                        .destructive(AppLocale.tr("删除", "Delete"), () -> {
                            if (!act.isDestroyed()) {
                                host.onRequestDelete(item);
                            }
                        }));
            });
        });
    }
}
