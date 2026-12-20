package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.SceneEngineSupport;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

final class SceneExportDialog {
    private static final int[] FACTORS = {4, 2, 1};

    private static String[] factorLabels() {
        return new String[]{
                AppLocale.tr("均衡 · 纹理宽高 ¼", "Balanced · ¼ texture scale"),
                AppLocale.tr("高质量 · 纹理宽高 ½", "High quality · ½ texture scale"),
                AppLocale.tr("最高质量 · 原始纹理", "Best quality · Original textures"),
        };
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService DETECTOR_EXECUTOR =
            MirageExecutors.singleDaemonExecutor("mirage-scene-detect");
    private static final AtomicInteger DETECT_REQUEST = new AtomicInteger();
    private static final ActivityDialogSlot<MiuixDialog> DIALOG_SLOT = new ActivityDialogSlot<>();

    static void showForItem(SimpleScreen screen, WorkshopTasks.Downloaded item, String action,
                            Consumer<SceneExportOptions> confirmed) {
        File directory = item != null ? item.directory : null;
        detectAndShow(screen, item, directory, action, confirmed);
    }

    private static void detectAndShow(SimpleScreen screen, WorkshopTasks.Downloaded item, File directory,
                                      String action, Consumer<SceneExportOptions> confirmed) {
        int token = DETECT_REQUEST.incrementAndGet();
        if (directory == null && item == null) {
            show(screen, action, SceneProfileDetector.Hint.NONE, confirmed);
            return;
        }
        // Keep the callback owned by the Activity (cleared in onDestroy) so DETECTOR_EXECUTOR
        // only holds a WeakReference<SimpleScreen> and never pins a destroyed Activity.
        screen.setPendingExportDialogCallback(confirmed);
        final Context appCtx = screen.getApplicationContext();
        WeakReference<SimpleScreen> screenRef = new WeakReference<>(screen);
        DETECTOR_EXECUTOR.execute(() -> {
            SceneProfileDetector.Hint hint = directory != null
                    ? SceneProfileDetector.detectFromDirectory(directory)
                    : SceneProfileDetector.Hint.NONE;
            File liveSceneFile = null;
            if (item != null && directory != null && SceneEngineSupport.isSupported(appCtx)) {
                try {
                    liveSceneFile = MirageSceneEntry.resolveSceneFile(directory);
                } catch (Exception ignored) {
                    // Ignored: optional read or probe failed; fallback applies.
                }
            }
            Bitmap previewBmp = (item != null && liveSceneFile == null)
                    ? WorkshopImages.decodeStaticPreview(appCtx, item, "", 480)
                    : null;
            final File resolvedLiveScene = liveSceneFile;
            MAIN.post(() -> {
                SimpleScreen target = screenRef.get();
                if (target != null && token == DETECT_REQUEST.get()
                        && !target.isFinishing() && !target.isDestroyed()) {
                    Consumer<SceneExportOptions> cb = target.takePendingExportDialogCallback();
                    if (cb != null) {
                        BakeDialogPrefs.AlignmentSource alignSource = null;
                        if (item != null) {
                            if (resolvedLiveScene != null) {
                                alignSource = new BakeDialogPrefs.AlignmentSource(
                                        item.id,
                                        item,
                                        "",
                                        hint.contentAspect(),
                                        null,
                                        SceneConfig.TYPE_SCENE,
                                        resolvedLiveScene.getAbsolutePath());
                            } else {
                                alignSource = new BakeDialogPrefs.AlignmentSource(
                                        item.id, item, "", hint.contentAspect(), previewBmp);
                            }
                        }
                        show(target, action, hint, alignSource, cb);
                    }
                }
            });
        });
    }

    static void show(SimpleScreen screen, String action, SceneProfileDetector.Hint hint,
                     Consumer<SceneExportOptions> confirmed) {
        show(screen, action, hint, null, confirmed);
    }

    static void show(SimpleScreen screen, String action, SceneProfileDetector.Hint hint,
                     BakeDialogPrefs.AlignmentSource alignmentSource,
                     Consumer<SceneExportOptions> confirmed) {
        SceneProfileDetector.Hint resolvedHint = hint == null ? SceneProfileDetector.Hint.NONE : hint;
        var prefs = screen.getSharedPreferences("scene-export", Context.MODE_PRIVATE);
        var previous = new SceneExportOptions(prefs.getInt("reduction", 4), prefs.getBoolean("pixelArt", false));
        int suggestedReduction = previous.reduction();
        boolean suggestedPixelArt = previous.pixelArt();
        String notice = null;
        if (resolvedHint.uhd() && resolvedHint.pixelArt()) {
            suggestedPixelArt = true;
            if (suggestedReduction == 1) {
                suggestedReduction = 2;
            }
            notice = AppLocale.tr(
                    "检测到超高清像素画场景，建议开启像素艺术优化并使用 ½ 或 ¼ 纹理",
                    "Detected UHD pixel-art scene; pixel-art optimization with ½ or ¼ textures is recommended");
        } else if (resolvedHint.pixelArt()) {
            suggestedPixelArt = true;
            suggestedReduction = 1;
            notice = AppLocale.tr(
                    "检测到像素画场景，建议开启像素艺术优化并使用原始纹理",
                    "Detected pixel-art scene; pixel-art optimization with original textures is recommended");
        } else if (resolvedHint.uhd()) {
            if (suggestedReduction == 1) {
                suggestedReduction = 2;
            }
            notice = AppLocale.tr(
                    "检测到超高清场景，建议使用 ½ 或 ¼ 纹理以减少显存占用",
                    "Detected UHD scene; ½ or ¼ textures are recommended to reduce memory usage");
        }

        final boolean canBake = SceneEngineSupport.isSupported(screen);
        final boolean initialBakeVideo = canBake && prefs.getBoolean("bakeVideo", false);

        final LinearLayout content = new LinearLayout(screen);
        content.setOrientation(LinearLayout.VERTICAL);

        final MiuixSelect modeSelect;
        if (canBake) {
            modeSelect = WallpaperFilters.selector(screen, content,
                    AppLocale.tr("导出方式", "Export Mode"),
                    new String[]{
                            AppLocale.tr("场景转换（保留交互与动态）", "Scene conversion (keep interactivity & animation)"),
                            AppLocale.tr(
                            "烘焙为视频 MPKG（离屏渲染，低功耗高兼容）",
                            "Bake to video MPKG (offscreen render, low power & wide support)")
                    });
            modeSelect.setSelection(initialBakeVideo ? 1 : 0);
            modeSelect.setSummary(initialBakeVideo
                    ? AppLocale.tr(
                            "离屏渲染场景后封装为视频 MPKG；依赖预设请选「场景转换」",
                            "Render the scene offscreen and package as video MPKG; choose \"Scene conversion\" for "
                            + "preset options")
                    : AppLocale.tr(
                            "保留实时渲染与触控交互，按纹理档位转换场景资源",
                            "Keep real-time rendering and touch interaction while converting scene assets at the "
                            + "selected texture quality"));
        } else {
            modeSelect = null;
        }

        final LinearLayout scenePanel = new LinearLayout(screen);
        scenePanel.setOrientation(LinearLayout.VERTICAL);
        final MiuixSelect qualitySelect = WallpaperFilters.selector(
                screen, scenePanel, AppLocale.tr("纹理质量", "Texture Quality"), factorLabels());
        int initialQualityIdx = suggestedReduction == 1 ? 2 : suggestedReduction == 2 ? 1 : 0;
        qualitySelect.setSelection(initialQualityIdx);
        if (notice != null) {
            qualitySelect.setSummary(notice);
        }
        final MiuixToggle pixelArt = new MiuixToggle(
                screen, AppLocale.tr("像素艺术优化", "Pixel-Art Optimization"), null);
        pixelArt.setChecked(suggestedPixelArt);
        scenePanel.addView(pixelArt, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        content.addView(scenePanel, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        final BakeDialogPrefs.ResponsiveColumns bakeColumns =
                BakeDialogPrefs.buildResponsiveColumns(screen, alignmentSource != null);
        final LinearLayout bakePanel = bakeColumns.root();
        final BakeDialogPrefs.Controls bakeControls = BakeDialogPrefs.populate(
                screen, bakeColumns.previewColumn(), bakeColumns.formColumn(), true, alignmentSource);
        bakeControls.setPreviewActive(initialBakeVideo);
        content.addView(bakePanel, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        scenePanel.setVisibility(initialBakeVideo ? View.GONE : View.VISIBLE);
        bakePanel.setVisibility(initialBakeVideo ? View.VISIBLE : View.GONE);

        final MiuixDialog[] dialogHolder = new MiuixDialog[1];
        if (modeSelect != null) {
            modeSelect.setOnSelectionChanged(idx -> {
                boolean bake = idx == 1;
                scenePanel.setVisibility(bake ? View.GONE : View.VISIBLE);
                bakePanel.setVisibility(bake ? View.VISIBLE : View.GONE);
                bakeControls.setPreviewActive(bake);
                if (dialogHolder[0] != null) {
                    dialogHolder[0].maxWidthDp(bakeColumns.twoColumn() && bake
                            ? WindowLayout.WIDE_DIALOG_MAX_WIDTH_DP
                            : WindowLayout.DEFAULT_DIALOG_MAX_WIDTH_DP);
                }
                modeSelect.setSummary(bake
                        ? AppLocale.tr(
                                "离屏渲染场景后封装为视频 MPKG；依赖预设请选「场景转换」",
                                "Render the scene offscreen and package as video MPKG; choose \"Scene conversion\" for "
                                + "preset options")
                        : AppLocale.tr(
                                "保留实时渲染与触控交互，按纹理档位转换场景资源",
                                "Keep real-time rendering and touch interaction while converting scene assets at the "
                                + "selected texture quality"));
            });
        }

        final ScrollView scroll = new ScrollView(screen);
        scroll.addView(content);

        final int expectedSuggestedReduction = suggestedReduction;
        MiuixDialog dialog = new MiuixDialog(screen)
                .maxWidthDp(bakeColumns.twoColumn() && initialBakeVideo
                        ? WindowLayout.WIDE_DIALOG_MAX_WIDTH_DP
                        : WindowLayout.DEFAULT_DIALOG_MAX_WIDTH_DP)
                .title(AppLocale.tr("场景导出配置", "Scene Export Settings"))
                .content(scroll)
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .submit(action, () -> {
                    boolean bake = modeSelect != null && modeSelect.getSelection() == 1;
                    if (bake && !bakeControls.validateForSubmit()) {
                        return;
                    }
                    int factor = FACTORS[qualitySelect.getSelection()];
                    BakeDialogPrefs.Selection bakeSelection = bakeControls.read(true);
                    bakeControls.releasePreview();
                    if (dialogHolder[0] != null) {
                        dialogHolder[0].dismiss();
                    }

                    var selected = new SceneExportOptions(
                            factor, pixelArt.getChecked(), bake,
                            bakeSelection.shortEdge(), bakeSelection.fps(),
                            bakeSelection.durationSec(), bakeSelection.warmupSec(),
                            bakeSelection.includeAudio(),
                            bakeSelection.positionX(), bakeSelection.positionY(),
                            bakeSelection.cropAlign(),
                            bakeSelection.requiresExplicitOutputDimensions() ? bakeSelection.resolvedWidth() : 0,
                            bakeSelection.requiresExplicitOutputDimensions() ? bakeSelection.resolvedHeight() : 0,
                            bakeSelection.useHevc());
                    var edit = prefs.edit();
                    if (bake) {
                        edit.putBoolean("bakeVideo", true);
                        BakeDialogPrefs.save(screen, bakeSelection);
                        if (bakeSelection.cropAlign() && alignmentSource != null) {
                            BakeDialogPrefs.saveAlignment(
                                    screen, alignmentSource.wallpaperId(), bakeSelection.align());
                        }
                    } else {
                        if (canBake) {
                            edit.putBoolean("bakeVideo", false);
                        }
                        if (!resolvedHint.detected() || factor != expectedSuggestedReduction) {
                            edit.putInt("reduction", factor);
                        }
                        if (!resolvedHint.pixelArt()) {
                            edit.putBoolean("pixelArt", selected.pixelArt());
                        }
                    }
                    edit.apply();
                    confirmed.accept(selected);
                });
        dialogHolder[0] = dialog;
        DIALOG_SLOT.show(screen, dialog, bakeControls::releasePreview);
    }
}
