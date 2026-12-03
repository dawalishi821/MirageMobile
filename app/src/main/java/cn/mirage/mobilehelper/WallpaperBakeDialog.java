package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.Context;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.WallpaperBakeConfig;

final class WallpaperBakeDialog {
    private static final AtomicBoolean LOADING = new AtomicBoolean();
    private static WeakReference<MiuixDialog> activeDialog = new WeakReference<>(null);

    private WallpaperBakeDialog() {
    }

    static void show(
            SimpleScreen screen,
            WorkshopTasks.Downloaded item,
            MirageSceneEntry.Target target,
            boolean defaultAutoApplyDesktop,
            BiConsumer<WallpaperBakeConfig, Boolean> confirmed) {
        if (screen == null || screen.isFinishing() || screen.isDestroyed()
                || item == null || target == null || target.file() == null) {
            return;
        }
        MiuixDialog existing = activeDialog.get();
        if (existing != null && existing.isShowing()) {
            return;
        }
        if (!LOADING.compareAndSet(false, true)) {
            return;
        }
        final Context appContext = screen.getApplicationContext();
        final WeakReference<SimpleScreen> screenRef = new WeakReference<>(screen);
        final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        boolean scheduled = false;
        try {
            SteamRuntime.get(appContext).disk.execute(() -> {
                float detectedAspect = 0f;
                try {
                    if (item.directory != null) {
                        detectedAspect = SceneProfileDetector.detectFromDirectory(item.directory).contentAspect();
                    }
                } catch (RuntimeException e) {
                    android.util.Log.w("MirageBake", "Failed to detect aspect ratio", e);
                }
                final BakeDialogPrefs.AlignmentSource alignSource = new BakeDialogPrefs.AlignmentSource(
                        item.id,
                        item,
                        "",
                        detectedAspect,
                        null,
                        target.type(),
                        target.file().getAbsolutePath());
                if (!mainHandler.post(() -> {
                    try {
                        SimpleScreen current = screenRef.get();
                        if (current == null || current.isFinishing() || current.isDestroyed()) {
                            return;
                        }
                        MiuixDialog shown = activeDialog.get();
                        if (shown != null && shown.isShowing()) {
                            return;
                        }
                        presentDialog(
                                current,
                                item,
                                target,
                                alignSource,
                                defaultAutoApplyDesktop,
                                confirmed);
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
            BiConsumer<WallpaperBakeConfig, Boolean> confirmed) {
        final boolean isScene = SceneConfig.TYPE_SCENE.equals(target.type());

        final LinearLayout content = new LinearLayout(screen);
        content.setOrientation(LinearLayout.VERTICAL);
        final BakeDialogPrefs.Controls controls = BakeDialogPrefs.populate(
                screen, content, true, alignSource);

        final MiuixToggle autoApplyToggle = new MiuixToggle(
                screen, AppLocale.tr("烘焙完成后设为桌面壁纸", "Set as live wallpaper when baked"), null);
        autoApplyToggle.setSummary(AppLocale.tr(
                "已启用本机视频壁纸时自动切换，否则准备就绪待启用",
                "Auto-switches if Mirage live wallpaper is active; otherwise stages it ready to enable"));
        autoApplyToggle.setChecked(defaultAutoApplyDesktop);
        content.addView(autoApplyToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        final ScrollView scroll = new ScrollView(screen);
        scroll.addView(content);

        final String hint = isScene
                ? AppLocale.tr(
                        "将场景壁纸离线渲染为低功耗 SDR MP4 视频壁纸，完成后会存入「已下载」。",
                        "Render the scene wallpaper offline into a low-power SDR MP4 video wallpaper, saved to Downloads.")
                : AppLocale.tr(
                        "将网页壁纸后台录制为低功耗 SDR MP4 视频壁纸，完成后会存入「已下载」。",
                        "Record the web wallpaper in the background into a low-power SDR MP4 video wallpaper, saved to Downloads.");

        final WeakReference<SimpleScreen> screenRef = new WeakReference<>(screen);
        final WeakReference<BakeDialogPrefs.Controls> controlsRef = new WeakReference<>(controls);
        final MiuixDialog[] dialogHolder = new MiuixDialog[1];
        MiuixDialog dialog = new MiuixDialog(screen)
                .title(AppLocale.tr("烘焙为视频壁纸", "Bake to Video Wallpaper"))
                .message(hint)
                .content(scroll)
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .submit(WorkshopService.running(WorkshopTasks.Queue.BAKE)
                        ? AppLocale.tr("加入烘焙队列", "Queue Bake")
                        : AppLocale.tr("开始烘焙", "Start Baking"), () -> {
                    SimpleScreen host = screenRef.get();
                    BakeDialogPrefs.Controls ctrls = controlsRef.get();
                    if (host == null || ctrls == null) {
                        if (dialogHolder[0] != null) dialogHolder[0].dismiss();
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
                    BakeDialogPrefs.save(host, sel);
                    if (sel.cropAlign()) {
                        BakeDialogPrefs.saveAlignment(host, item.id, sel.align());
                    }

                    final String jobId = "bake-" + java.util.UUID.randomUUID();
                    final boolean autoApplyDesktop = autoApplyToggle.getChecked();
                    final WallpaperBakeConfig config = new WallpaperBakeConfig(
                            target.type(),
                            target.file().getAbsolutePath(),
                            item.id,
                            item.title,
                            item.description,
                            item.rating,
                            item.directory != null ? item.directory.getAbsolutePath() : "",
                            sel.resolvedWidth(),
                            sel.resolvedHeight(),
                            sel.fps(),
                            sel.durationSec(),
                            sel.warmupSec(),
                            0,
                            sel.includeAudio(),
                            1.0f,
                            sel.fillMode(),
                            jobId,
                            "",
                            sel.positionX(),
                            sel.positionY());
                    if (confirmed != null) {
                        confirmed.accept(config, autoApplyDesktop);
                    }
                });
        dialogHolder[0] = dialog;
        activeDialog = new WeakReference<>(dialog);
        dialog.setOnDismissListener(d -> {
            controls.releasePreview();
            if (activeDialog.get() == dialog) {
                activeDialog = new WeakReference<>(null);
            }
        });
        dialog.show();
    }
}
