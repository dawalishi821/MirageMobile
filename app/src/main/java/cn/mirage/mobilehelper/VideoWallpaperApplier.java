package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.Toast;

import org.json.JSONArray;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import cn.mirage.scene.SceneAssets;
import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.SceneEngineSupport;
import cn.mirage.scene.VideoWallpaperLauncher;
import cn.mirage.scene.VideoWallpaperState;
import cn.mirage.scene.WallpaperPlaylist;

/**
 * Coordinates staging {@code video}, {@code scene}, and {@code web} wallpapers for the standalone
 * {@link cn.mirage.scene.MirageVideoWallpaperService}, hot-swapping or opening the system picker,
 * and tracking bake-then-apply jobs.
 */
final class VideoWallpaperApplier {
    enum ApplyOutcome {
        HOT_SWAPPED,
        STAGED_NEEDS_ENABLE,
        FAILED
    }

    record ApplyResult(ApplyOutcome outcome, String title, String errorMessage) {}

    static final int MAX_PENDING_AUTO_APPLY = 20;
    private static final String PREFS_NAME = "video-wallpaper-prefs";
    private static final String KEY_PENDING_AUTO_APPLY = "pending_auto_apply_jobs";
    private static final Object AUTO_APPLY_LOCK = new Object();

    private static final ExecutorService WORKER =
            MirageExecutors.singleDaemonExecutor("mirage-video-wallpaper-apply");

    private VideoWallpaperApplier() {}

    static ApplyResult stageSync(Context context, String itemId) {
        return stageSyncInternal(
                context,
                itemId,
                false,
                SceneConfig.DEFAULT_FILL_MODE,
                VideoWallpaperState.DEFAULT_ANCHOR_ZOOM,
                VideoWallpaperState.DEFAULT_ANCHOR_POS,
                VideoWallpaperState.DEFAULT_ANCHOR_POS,
                -1,
                -1);
    }

    static ApplyResult stageSync(
            Context context,
            String itemId,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY,
            int anchorPage,
            int homeScrollPages) {
        return stageSyncInternal(
                context,
                itemId,
                true,
                fillMode,
                anchorZoom,
                anchorX,
                anchorY,
                anchorPage,
                homeScrollPages);
    }

    private static ApplyResult stageSyncInternal(
            Context context,
            String itemId,
            boolean hasExplicitFraming,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY,
            int anchorPage,
            int homeScrollPages) {
        if (context == null || itemId == null || itemId.isEmpty()) {
            return new ApplyResult(ApplyOutcome.FAILED, "", AppLocale.tr("壁纸参数无效", "Invalid wallpaper parameters"));
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        try {
            WorkshopTasks.reserveShared(itemId, () -> Thread.currentThread().isInterrupted());
            try {
                WorkshopTasks.Downloaded item = WorkshopTasks.find(target, itemId);
                if (item == null) {
                    return new ApplyResult(
                            ApplyOutcome.FAILED, "", AppLocale.tr("找不到本机壁纸文件", "Local wallpaper files not found"));
                }
                WorkshopTasks.VideoSource source = item.videoSource();
                if (source == null || source.file() == null || !source.file().isFile() || source.length() <= 0L) {
                    return new ApplyResult(
                            ApplyOutcome.FAILED, item.title,
                            AppLocale.tr("该壁纸没有可用的视频文件", "No usable video file found for this wallpaper"));
                }
                VideoWallpaperState staged = hasExplicitFraming
                        ? VideoWallpaperState.stageVideoAndSave(
                                target,
                                item.id,
                                item.title,
                                source.file(),
                                source.offset(),
                                source.length(),
                                item.previewFile,
                                fillMode,
                                anchorZoom,
                                anchorX,
                                anchorY,
                                anchorPage,
                                homeScrollPages)
                        : VideoWallpaperState.stageVideoAndSave(
                                target,
                                item.id,
                                item.title,
                                source.file(),
                                source.offset(),
                                source.length(),
                                item.previewFile);
                boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(target);
                return new ApplyResult(
                        active ? ApplyOutcome.HOT_SWAPPED : ApplyOutcome.STAGED_NEEDS_ENABLE,
                        staged.getTitle(),
                        "");
            } finally {
                WorkshopTasks.releaseShared(Set.of(itemId));
            }
        } catch (Exception e) {
            String msg = e.getMessage();
            return new ApplyResult(
                    ApplyOutcome.FAILED,
                    "",
                    msg != null && !msg.isEmpty() ? msg : AppLocale.tr("应用视频壁纸失败", "Failed to apply video wallpaper"));
        }
    }

    private static ApplyResult stageSceneOrWebSyncInternal(
            Context context,
            String itemId,
            MirageSceneEntry.Target resolvedTarget,
            boolean hasExplicitFraming,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY,
            int anchorPage,
            int homeScrollPages,
            Runnable onPreparingSceneAssets) {
        if (context == null || itemId == null || itemId.isEmpty()) {
            return new ApplyResult(ApplyOutcome.FAILED, "", AppLocale.tr("壁纸参数无效", "Invalid wallpaper parameters"));
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        try {
            WorkshopTasks.reserveShared(itemId, () -> Thread.currentThread().isInterrupted());
            try {
                WorkshopTasks.Downloaded item = WorkshopTasks.find(target, itemId);
                if (item == null) {
                    return new ApplyResult(
                            ApplyOutcome.FAILED, "", AppLocale.tr("找不到本机壁纸文件", "Local wallpaper files not found"));
                }
                MirageSceneEntry.Target resolved = resolvedTarget != null
                        ? resolvedTarget
                        : MirageSceneEntry.resolve(target, itemId);
                if (resolved == null
                        || resolved.file() == null
                        || !SceneConfig.wallpaperSourceExists(
                                resolved.type(), resolved.file().getAbsolutePath(), 0L, 0L)) {
                    return new ApplyResult(
                            ApplyOutcome.FAILED, item.title,
                            AppLocale.tr("找不到有效的壁纸入口文件", "Valid wallpaper entry file not found"));
                }
                if (SceneConfig.TYPE_SCENE.equals(resolved.type())) {
                    if (!SceneEngineSupport.isSupported(target)) {
                        return new ApplyResult(
                                ApplyOutcome.FAILED,
                                item.title,
                                AppLocale.tr(
                                        "当前设备或安装包不支持实时场景壁纸，可尝试烘焙为视频",
                                        "Live scene wallpaper is not supported on this device/build; try baking to "
                                        + "video"));
                    }
                    if (!SceneAssets.isReady(target)) {
                        if (onPreparingSceneAssets != null) {
                            onPreparingSceneAssets.run();
                        }
                        SceneAssets.ensure(target, null);
                    }
                } else if (SceneConfig.TYPE_WEB.equals(resolved.type())) {
                    if (!SceneEngineSupport.isWebSupported(target)) {
                        return new ApplyResult(
                                ApplyOutcome.FAILED,
                                item.title,
                                AppLocale.tr(
                                        "当前设备 WebView 不可用，无法运行网页壁纸",
                                        "WebView is unavailable on this device; cannot run web wallpaper"));
                    }
                } else {
                    return new ApplyResult(
                            ApplyOutcome.FAILED, item.title, AppLocale.tr("不支持的壁纸类型", "Unsupported wallpaper type"));
                }
                VideoWallpaperState saved = hasExplicitFraming
                        ? VideoWallpaperState.saveSceneOrWeb(
                                target,
                                resolved.type(),
                                item.id,
                                item.title,
                                resolved.file(),
                                item.previewFile,
                                fillMode,
                                anchorZoom,
                                anchorX,
                                anchorY,
                                anchorPage,
                                homeScrollPages)
                        : VideoWallpaperState.saveSceneOrWeb(
                                target,
                                resolved.type(),
                                item.id,
                                item.title,
                                resolved.file(),
                                item.previewFile);
                boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(target);
                return new ApplyResult(
                        active ? ApplyOutcome.HOT_SWAPPED : ApplyOutcome.STAGED_NEEDS_ENABLE,
                        saved.getTitle(),
                        "");
            } finally {
                WorkshopTasks.releaseShared(Set.of(itemId));
            }
        } catch (Exception e) {
            String msg = e.getMessage();
            return new ApplyResult(
                    ApplyOutcome.FAILED,
                    "",
                    msg != null && !msg.isEmpty() ? msg : AppLocale.tr("应用桌面壁纸失败", "Failed to apply live wallpaper"));
        }
    }

    static void applyFromActivity(
            SimpleScreen activity,
            String itemId,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY,
            int anchorPage,
            int homeScrollPages,
            Runnable onApplied) {
        runApplyAsync(activity, itemId, onApplied, (appCtx, actRef) ->
                stageSync(appCtx, itemId, fillMode, anchorZoom, anchorX, anchorY, anchorPage, homeScrollPages));
    }

    static void applySceneOrWebFromActivity(
            SimpleScreen activity,
            String itemId,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY,
            int anchorPage,
            int homeScrollPages,
            Runnable onApplied) {
        runApplyAsync(activity, itemId, onApplied, (appCtx, actRef) ->
                stageSceneOrWebSyncInternal(
                        appCtx,
                        itemId,
                        null,
                        true,
                        fillMode,
                        anchorZoom,
                        anchorX,
                        anchorY,
                        anchorPage,
                        homeScrollPages,
                        () -> showPreparingToast(actRef)));
    }

    static void refreshIfActiveWallpaper(Context context, String itemId) {
        if (context == null || itemId == null || itemId.isEmpty()) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        MainProcessIdleExit.executeTrackedQuietly(WORKER, () -> {
            VideoWallpaperState current = VideoWallpaperState.load(target);
            if (!itemId.equals(current.getWallpaperId())) {
                return;
            }
            MirageSceneEntry.Target resolved = MirageSceneEntry.resolve(target, itemId);
            if (resolved != null
                    && (SceneConfig.TYPE_SCENE.equals(resolved.type())
                            || SceneConfig.TYPE_WEB.equals(resolved.type()))) {
                stageSceneOrWebSyncInternal(
                        target,
                        itemId,
                        resolved,
                        true,
                        current.getFillMode(),
                        current.getAnchorZoom(),
                        current.getAnchorX(),
                        current.getAnchorY(),
                        current.getAnchorPage(),
                        current.getHomeScrollPages(),
                        null);
            } else {
                stageSync(
                        target,
                        itemId,
                        current.getFillMode(),
                        current.getAnchorZoom(),
                        current.getAnchorX(),
                        current.getAnchorY(),
                        current.getAnchorPage(),
                        current.getHomeScrollPages());
            }
        });
    }

    private static void showPreparingToast(WeakReference<SimpleScreen> actRef) {
        SimpleScreen host = actRef.get();
        if (host != null && !host.isFinishing() && !host.isDestroyed()) {
            host.runOnUiThread(() -> {
                SimpleScreen ui = actRef.get();
                if (ui != null && !ui.isFinishing() && !ui.isDestroyed()) {
                    Toast.makeText(
                            ui, AppLocale.tr("正在准备桌面壁纸资源…", "Preparing live wallpaper assets…"), Toast.LENGTH_SHORT)
                            .show();
                }
            });
        }
    }

    static WallpaperPlaylist.Entry buildPlaylistEntrySync(Context context, String itemId) {
        if (context == null || itemId == null || itemId.isEmpty()) {
            return null;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        try {
            WorkshopTasks.reserveShared(itemId, () -> Thread.currentThread().isInterrupted());
            try {
                WorkshopTasks.Downloaded item = WorkshopTasks.find(target, itemId);
                if (item == null) {
                    return null;
                }
                MirageSceneEntry.Target resolved = MirageSceneEntry.resolve(target, itemId);
                if (resolved == null && item.hasVideo()) {
                    WorkshopTasks.VideoSource source = item.videoSource();
                    if (source != null
                            && source.file() != null
                            && source.file().isFile()
                            && source.length() > 0L) {
                        resolved = new MirageSceneEntry.Target(
                                SceneConfig.TYPE_VIDEO,
                                source.file(),
                                Math.max(0L, source.offset()),
                                Math.max(0L, source.length()));
                    }
                }
                if (resolved == null || resolved.file() == null) {
                    return null;
                }
                String type = SceneConfig.normalizeType(resolved.type());
                if (!SceneConfig.wallpaperSourceExists(
                        type,
                        resolved.file().getAbsolutePath(),
                        resolved.offset(),
                        resolved.length())) {
                    return null;
                }
                if (SceneConfig.TYPE_SCENE.equals(type)) {
                    if (!SceneEngineSupport.isSupported(target)) {
                        return null;
                    }
                    if (!SceneAssets.isReady(target)) {
                        SceneAssets.ensure(target, null);
                    }
                } else if (SceneConfig.TYPE_WEB.equals(type)) {
                    if (!SceneEngineSupport.isWebSupported(target)) {
                        return null;
                    }
                } else if (!SceneEngineSupport.isVideoSupported()) {
                    return null;
                }
                java.io.File videoForPalette =
                        (SceneConfig.TYPE_VIDEO.equals(type) && resolved.offset() == 0L)
                                ? resolved.file()
                                : null;
                int[] palette = VideoWallpaperState.extractPalette(
                        item.previewFile, videoForPalette);
                boolean hasColors = palette != null && palette.length >= 3;
                int primary = hasColors ? palette[0] : 0;
                int secondary = hasColors ? palette[1] : 0;
                int tertiary = hasColors ? palette[2] : 0;
                int hints = (palette != null && palette.length >= 4) ? palette[3] : 0;
                return new WallpaperPlaylist.Entry(
                        item.id,
                        item.title,
                        type,
                        resolved.file().getAbsolutePath(),
                        resolved.offset(),
                        resolved.length(),
                        hasColors,
                        primary,
                        secondary,
                        tertiary,
                        hints);
            } finally {
                WorkshopTasks.releaseShared(Set.of(itemId));
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    static void togglePlaylistFromActivity(
            SimpleScreen activity, String itemId, Runnable onChanged) {
        if (activity == null
                || activity.isFinishing()
                || activity.isDestroyed()
                || itemId == null
                || itemId.isEmpty()) {
            return;
        }
        final Context appCtx = activity.getApplicationContext();
        final WeakReference<SimpleScreen> actRef = new WeakReference<>(activity);
        try {
            MainProcessIdleExit.executeTracked(WORKER, () -> {
                final String message;
                if (WallpaperPlaylist.contains(appCtx, itemId)) {
                    WallpaperPlaylist.removeEntry(appCtx, itemId);
                    message = AppLocale.tr("已移出轮换播放列表", "Removed from playlist");
                } else {
                    WallpaperPlaylist.Entry entry = buildPlaylistEntrySync(appCtx, itemId);
                    if (entry != null) {
                        WallpaperPlaylist.addOrReplaceEntry(appCtx, entry);
                        message = AppLocale.trf("已加入轮换播放列表：%s", "Added to playlist: %s", entry.getTitle());
                    } else {
                        message = null;
                    }
                }
                final SimpleScreen host = actRef.get();
                if (host == null || host.isFinishing() || host.isDestroyed()) {
                    return;
                }
                host.runOnUiThread(() -> {
                    final SimpleScreen ui = actRef.get();
                    if (ui == null || ui.isFinishing() || ui.isDestroyed()) {
                        return;
                    }
                    if (message != null) {
                        Toast.makeText(ui, message, Toast.LENGTH_SHORT).show();
                    } else {
                        ui.toast(AppLocale.tr(
                                "无法添加到轮换播放列表，请检查壁纸文件是否完整",
                                "Failed to add to playlist; check that wallpaper files are complete"));
                    }
                    if (onChanged != null) {
                        onChanged.run();
                    }
                });
            });
        } catch (RuntimeException ignored) {
            activity.toast(AppLocale.tr("无法操作轮换播放列表，请稍后重试", "Unable to update playlist; please retry later"));
            if (onChanged != null) {
                onChanged.run();
            }
        }
    }

    @FunctionalInterface
    private interface StageTask {
        ApplyResult run(Context appCtx, WeakReference<SimpleScreen> actRef);
    }

    private static void runApplyAsync(
            SimpleScreen activity, String itemId, Runnable onApplied, StageTask task) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || itemId == null || itemId.isEmpty()) {
            return;
        }
        if (!VideoWallpaperLauncher.isLiveWallpaperSupported(activity)) {
            activity.toast(AppLocale.tr("当前设备不支持动态壁纸", "Live wallpapers are not supported on this device"));
            return;
        }
        final Context appCtx = activity.getApplicationContext();
        final WeakReference<SimpleScreen> actRef = new WeakReference<>(activity);
        try {
            MainProcessIdleExit.executeTracked(WORKER, () -> {
                final ApplyResult result = task.run(appCtx, actRef);
                final SimpleScreen host = actRef.get();
                if (host == null || host.isFinishing() || host.isDestroyed()) {
                    return;
                }
                host.runOnUiThread(() -> {
                    final SimpleScreen ui = actRef.get();
                    if (ui == null || ui.isFinishing() || ui.isDestroyed()) {
                        return;
                    }
                    switch (result.outcome()) {
                        case HOT_SWAPPED -> {
                            Toast.makeText(
                                    ui,
                                    AppLocale.trf("已切换桌面动态壁纸：%s", "Live wallpaper updated: %s", result.title()),
                                    Toast.LENGTH_SHORT).show();
                            if (onApplied != null) {
                                onApplied.run();
                            }
                        }
                        case STAGED_NEEDS_ENABLE -> {
                            if (onApplied != null) {
                                onApplied.run();
                            }
                            VideoWallpaperLauncher.openLiveWallpaperPicker(ui);
                        }
                        case FAILED -> ui.toast(result.errorMessage());
                    }
                });
            });
        } catch (RuntimeException ignored) {
            activity.toast(AppLocale.tr("无法应用桌面壁纸，请稍后重试", "Failed to apply live wallpaper; please retry later"));
        }
    }

    static void markAutoApplyAfterBake(Context context, String jobId) {
        if (context == null || jobId == null || jobId.trim().isEmpty()) {
            return;
        }
        synchronized (AUTO_APPLY_LOCK) {
            SharedPreferences prefs = preferences(context);
            List<String> updated = addPendingJobId(decodeJobIds(prefs.getString(KEY_PENDING_AUTO_APPLY, "[]")), jobId);
            prefs.edit().putString(KEY_PENDING_AUTO_APPLY, encodeJobIds(updated)).apply();
        }
    }

    static boolean consumeAutoApplyAfterBake(Context context, String jobId) {
        if (context == null || jobId == null || jobId.trim().isEmpty()) {
            return false;
        }
        synchronized (AUTO_APPLY_LOCK) {
            SharedPreferences prefs = preferences(context);
            List<String> list = decodeJobIds(prefs.getString(KEY_PENDING_AUTO_APPLY, "[]"));
            boolean removed = removePendingJobId(list, jobId);
            if (removed) {
                prefs.edit().putString(KEY_PENDING_AUTO_APPLY, encodeJobIds(list)).apply();
            }
            return removed;
        }
    }

    static List<String> addPendingJobId(List<String> existing, String jobId) {
        List<String> next = existing != null ? new ArrayList<>(existing) : new ArrayList<>();
        if (jobId == null) {
            return next;
        }
        String clean = jobId.trim();
        if (clean.isEmpty()) {
            return next;
        }
        next.remove(clean);
        next.add(clean);
        while (next.size() > MAX_PENDING_AUTO_APPLY) {
            next.remove(0);
        }
        return next;
    }

    static boolean removePendingJobId(List<String> list, String jobId) {
        if (list == null || jobId == null) {
            return false;
        }
        String clean = jobId.trim();
        if (clean.isEmpty()) {
            return false;
        }
        return list.remove(clean);
    }

    static List<String> decodeJobIds(String rawJson) {
        List<String> ids = new ArrayList<>();
        if (rawJson == null || rawJson.isEmpty()) {
            return ids;
        }
        try {
            JSONArray array = new JSONArray(rawJson);
            for (int i = 0; i < array.length(); i++) {
                String val = array.optString(i, "").trim();
                if (!val.isEmpty()) {
                    ids.add(val);
                }
            }
        } catch (Exception ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
        return ids;
    }

    static String encodeJobIds(List<String> ids) {
        JSONArray array = new JSONArray();
        if (ids != null) {
            for (String id : ids) {
                if (id != null && !id.trim().isEmpty()) {
                    array.put(id.trim());
                }
            }
        }
        return array.toString();
    }

    static int typeNameRes(String wallpaperType) {
        if (SceneConfig.TYPE_SCENE.equals(wallpaperType)) {
            return R.string.video_wallpaper_type_scene;
        }
        if (SceneConfig.TYPE_WEB.equals(wallpaperType)) {
            return R.string.video_wallpaper_type_web;
        }
        return R.string.video_wallpaper_type_video;
    }

    private static SharedPreferences preferences(Context context) {
        Context appCtx = context.getApplicationContext();
        return (appCtx != null ? appCtx : context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
