package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.VideoBakeProbe;
import cn.mirage.scene.WallpaperBakeConfig;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

final class WallpaperBakeDialog {
    private static final String TAG = "MirageBake";
    private static final AtomicBoolean LOADING = new AtomicBoolean();
    private static final ActivityDialogSlot<MiuixDialog> DIALOG_SLOT = new ActivityDialogSlot<>();

    private WallpaperBakeDialog() {
    }

    static void show(
            SimpleScreen screen,
            WorkshopTasks.Downloaded item,
            MirageSceneEntry.Target target,
            boolean defaultAutoApplyDesktop,
            BiConsumer<WallpaperBakeConfig, Boolean> confirmed) {
        showInternal(screen, item, target, defaultAutoApplyDesktop, false, null, null, null, confirmed, null);
    }

    static void showForExport(
            SimpleScreen screen,
            WorkshopTasks.Downloaded item,
            MirageSceneEntry.Target target,
            Consumer<WallpaperBakeConfig> confirmed) {
        showInternal(screen, item, target, false, true, null, null, null, (cfg, autoApply) -> {
            if (confirmed != null) {
                confirmed.accept(cfg);
            }
        }, null);
    }

    static void showForWebMpkg(
            SimpleScreen screen,
            WorkshopTasks.Downloaded item,
            String title,
            String hint,
            String submitLabel,
            Consumer<SceneExportOptions> confirmed) {
        if (screen == null || screen.isFinishing() || screen.isDestroyed() || item == null) {
            return;
        }
        WebWallpaperTrust.confirmIfNeeded(screen, SceneConfig.TYPE_WEB, item.id, item.title, () ->
                loadAndPresent(
                        screen,
                        appContext -> MirageSceneEntry.resolve(appContext, item.id),
                        (current, target) -> {
                            if (target == null
                                    || target.file() == null
                                    || !SceneConfig.TYPE_WEB.equals(target.type())) {
                                current.toast(AppLocale.tr(
                                        "找不到可烘焙的网页壁纸入口文件",
                                        "No bakeable web wallpaper entry file found"));
                                return;
                            }
                            BakeDialogPrefs.AlignmentSource alignSource =
                                    new BakeDialogPrefs.AlignmentSource(
                                            item.id,
                                            item,
                                            "",
                                            0f,
                                            null,
                                            target.type(),
                                            target.file().getAbsolutePath());
                            presentDialog(
                                    current,
                                    item,
                                    target,
                                    alignSource,
                                    false,
                                    false,
                                    title,
                                    hint,
                                    submitLabel,
                                    null,
                                    confirmed);
                        }));
    }

    private static void showInternal(
            SimpleScreen screen,
            WorkshopTasks.Downloaded item,
            MirageSceneEntry.Target target,
            boolean defaultAutoApplyDesktop,
            boolean exportOnly,
            String customTitle,
            String customHint,
            String customSubmitLabel,
            BiConsumer<WallpaperBakeConfig, Boolean> confirmed,
            Consumer<SceneExportOptions> confirmedOptions) {
        if (screen == null
                || screen.isFinishing()
                || screen.isDestroyed()
                || item == null
                || target == null
                || target.file() == null) {
            return;
        }
        loadAndPresent(
                screen,
                appContext -> {
                    float detectedAspect = 0f;
                    VideoBakeProbe.Info videoInfo = null;
                    try {
                        if (SceneConfig.TYPE_VIDEO.equals(target.type())) {
                            videoInfo = VideoBakeProbe.probe(
                                    target.file().getAbsolutePath(),
                                    target.offset(),
                                    target.length());
                            if (videoInfo != null && videoInfo.isValid()) {
                                detectedAspect = videoInfo.aspectRatio();
                            }
                        } else if (item.directory != null) {
                            detectedAspect = SceneProfileDetector
                                    .detectFromDirectory(item.directory)
                                    .contentAspect();
                        }
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Failed to detect aspect ratio", e);
                    }
                    return new BakeDialogPrefs.AlignmentSource(
                            item.id,
                            item,
                            "",
                            detectedAspect,
                            null,
                            target.type(),
                            target.file().getAbsolutePath(),
                            target.offset(),
                            target.length(),
                            videoInfo);
                },
                (current, alignSource) -> presentDialog(
                        current,
                        item,
                        target,
                        alignSource,
                        defaultAutoApplyDesktop,
                        exportOnly,
                        customTitle,
                        customHint,
                        customSubmitLabel,
                        confirmed,
                        confirmedOptions));
    }

    private static <T> void loadAndPresent(
            SimpleScreen screen,
            Function<Context, T> backgroundLoader,
            BiConsumer<SimpleScreen, T> uiPresenter) {
        if (DIALOG_SLOT.isShowing(screen) || !LOADING.compareAndSet(false, true)) {
            return;
        }
        final Context appContext = screen.getApplicationContext();
        final WeakReference<SimpleScreen> screenRef = new WeakReference<>(screen);
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        boolean scheduled = false;
        try {
            SteamRuntime.get(appContext).disk.execute(() -> {
                final T loaded = backgroundLoader.apply(appContext);
                if (!mainHandler.post(() -> {
                    try {
                        SimpleScreen current = screenRef.get();
                        if (current == null
                                || current.isFinishing()
                                || current.isDestroyed()
                                || DIALOG_SLOT.isShowing(current)) {
                            return;
                        }
                        uiPresenter.accept(current, loaded);
                    } finally {
                        LOADING.set(false);
                    }
                })) {
                    LOADING.set(false);
                }
            });
            scheduled = true;
        } finally {
            if (!scheduled) {
                LOADING.set(false);
            }
        }
    }

    private static void presentDialog(
            SimpleScreen screen,
            WorkshopTasks.Downloaded item,
            MirageSceneEntry.Target target,
            BakeDialogPrefs.AlignmentSource alignSource,
            boolean defaultAutoApplyDesktop,
            boolean exportOnly,
            String customTitle,
            String customHint,
            String customSubmitLabel,
            BiConsumer<WallpaperBakeConfig, Boolean> confirmed,
            Consumer<SceneExportOptions> confirmedOptions) {
        final boolean isScene = SceneConfig.TYPE_SCENE.equals(target.type());
        final boolean isVideo = SceneConfig.TYPE_VIDEO.equals(target.type());
        final boolean forMpkg = confirmedOptions != null;

        final BakeDialogPrefs.ResponsiveColumns columns =
                BakeDialogPrefs.buildResponsiveColumns(screen, true);
        final LinearLayout rootContent = columns.root();
        final LinearLayout formCol = columns.formColumn();
        final BakeDialogPrefs.Controls controls = BakeDialogPrefs.populate(
                screen, columns.previewColumn(), formCol, true, alignSource);

        final MiuixToggle autoApplyToggle;
        if (exportOnly || forMpkg) {
            autoApplyToggle = null;
        } else {
            autoApplyToggle = new MiuixToggle(
                    screen, AppLocale.tr("烘焙完成后设为桌面壁纸", "Set as live wallpaper when baked"), null);
            autoApplyToggle.setSummary(AppLocale.tr(
                    "已启用本机视频壁纸时自动切换，否则准备就绪待启用",
                    "Auto-switches if Mirage live wallpaper is active; otherwise stages it ready to enable"));
            autoApplyToggle.setChecked(defaultAutoApplyDesktop);
            formCol.addView(autoApplyToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        }

        final ScrollView scroll = new ScrollView(screen);
        scroll.addView(rootContent);

        final String title = customTitle != null && !customTitle.isEmpty()
                ? customTitle
                : exportOnly
                        ? (isVideo
                                ? AppLocale.tr("裁切转码并导出视频", "Crop/Transcode & Export")
                                : AppLocale.tr("烘焙后导出视频", "Bake & Export Video"))
                        : (isVideo
                                ? AppLocale.tr("视频裁切与烘焙优化", "Bake & Optimize Video")
                                : AppLocale.tr("烘焙为视频壁纸", "Bake to Video Wallpaper"));
        final String hint;
        if (customHint != null && !customHint.isEmpty()) {
            hint = customHint;
        } else if (exportOnly) {
            hint = isVideo
                    ? AppLocale.tr(
                            "离线裁切/转码为标准 SDR MP4 视频并直接保存到相册，导出完成后自动清理临时文件。",
                            "Crop or transcode offline into a standard SDR MP4 and save to Gallery. "
                                    + "Temporary files are deleted automatically after export.")
                    : AppLocale.tr(
                            "离线烘焙为 SDR MP4 视频并直接保存到相册，导出完成后自动删除本次烘焙产生的临时文件，不会保留在「已下载」中。",
                            "Bake offline to an SDR MP4 video and save directly to Gallery. "
                                    + "Temporary bake files are deleted automatically after export.");
        } else if (isVideo) {
            hint = AppLocale.tr(
                    "将视频离线裁切、调整分辨率或转为高兼容 SDR MP4 副本并存入「已下载」（保留原文件不变）。",
                    "Crop, resize, or transcode this video offline into a compatible SDR MP4 copy "
                            + "in Downloads (original file is kept).");
        } else {
            hint = isScene
                    ? AppLocale.tr(
                            "将场景壁纸离线渲染为低功耗 SDR MP4 视频壁纸，完成后会存入「已下载」。",
                            "Render the scene wallpaper offline into a low-power SDR MP4 video wallpaper, "
                                    + "saved to Downloads.")
                    : AppLocale.tr(
                            "将网页壁纸后台录制为低功耗 SDR MP4 视频壁纸，完成后会存入「已下载」。",
                            "Record the web wallpaper in the background into a low-power SDR MP4 video wallpaper, "
                                    + "saved to Downloads.");
        }
        final String submitLabel;
        if (customSubmitLabel != null && !customSubmitLabel.isEmpty()) {
            submitLabel = customSubmitLabel;
        } else if (WorkshopService.running(WorkshopTasks.Queue.BAKE)) {
            submitLabel = AppLocale.tr("加入烘焙队列", "Queue Bake");
        } else if (exportOnly) {
            submitLabel = AppLocale.tr("开始烘焙并导出", "Bake & Export");
        } else {
            submitLabel = AppLocale.tr("开始烘焙", "Start Baking");
        }

        final WeakReference<SimpleScreen> screenRef = new WeakReference<>(screen);
        final WeakReference<BakeDialogPrefs.Controls> controlsRef = new WeakReference<>(controls);
        final MiuixDialog[] dialogHolder = new MiuixDialog[1];
        MiuixDialog dialog = new MiuixDialog(screen)
                .maxWidthDp(columns.twoColumn()
                        ? WindowLayout.WIDE_DIALOG_MAX_WIDTH_DP
                        : WindowLayout.DEFAULT_DIALOG_MAX_WIDTH_DP)
                .title(title)
                .message(hint)
                .content(scroll)
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .submit(submitLabel, () -> {
                    SimpleScreen host = screenRef.get();
                    BakeDialogPrefs.Controls ctrls = controlsRef.get();
                    if (host == null || ctrls == null) {
                        if (dialogHolder[0] != null) {
                            dialogHolder[0].dismiss();
                        }
                        return;
                    }
                    if (!ctrls.validateForSubmit()) {
                        return;
                    }
                    BakeDialogPrefs.Selection sel = ctrls.read(true);
                    ctrls.releasePreview();
                    if (dialogHolder[0] != null) {
                        dialogHolder[0].dismiss();
                    }
                    ctrls.save(host, sel);
                    if (sel.cropAlign()) {
                        BakeDialogPrefs.saveAlignment(host, item.id, sel.align());
                    }

                    if (forMpkg) {
                        SceneExportOptions options = new SceneExportOptions(
                                4,
                                false,
                                true,
                                sel.shortEdge(),
                                sel.fps(),
                                sel.durationSec(),
                                sel.warmupSec(),
                                sel.includeAudio(),
                                sel.positionX(),
                                sel.positionY(),
                                sel.cropAlign(),
                                sel.requiresExplicitOutputDimensions() ? sel.resolvedWidth() : 0,
                                sel.requiresExplicitOutputDimensions() ? sel.resolvedHeight() : 0,
                                sel.useHevc());
                        confirmedOptions.accept(options);
                        return;
                    }

                    final String jobId = "bake-" + java.util.UUID.randomUUID();
                    final boolean autoApplyDesktop = autoApplyToggle != null && autoApplyToggle.getChecked();
                    final String outputDir = exportOnly
                            ? new File(new File(WorkshopTasks.root(host), ".bake-export"), jobId).getAbsolutePath()
                            : "";
                    final WallpaperBakeConfig config = WallpaperBakeConfig.builder()
                            .wallpaperType(target.type())
                            .sourcePath(target.file().getAbsolutePath())
                            .sourceRange(target.offset(), target.length())
                            .sourceId(item.id)
                            .title(item.title)
                            .description(item.description)
                            .rating(item.rating)
                            .sourceDir(item.directory != null ? item.directory.getAbsolutePath() : "")
                            .dimensions(sel.resolvedWidth(), sel.resolvedHeight())
                            .fps(sel.fps())
                            .durationSeconds(sel.durationSec())
                            .warmupSeconds(sel.warmupSec())
                            .bitrateBps(0)
                            .includeAudio(sel.includeAudio())
                            .volume(1.0f)
                            .fillMode(sel.fillMode())
                            .jobId(jobId)
                            .outputDir(outputDir)
                            .position(sel.positionX(), sel.positionY())
                            .useHevc(sel.useHevc())
                            .build();
                    if (confirmed != null) {
                        confirmed.accept(config, autoApplyDesktop);
                    }
                });
        dialogHolder[0] = dialog;
        DIALOG_SLOT.show(screen, dialog, controls::releasePreview);
    }
}
