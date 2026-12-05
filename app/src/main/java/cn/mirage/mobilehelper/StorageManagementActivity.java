package cn.mirage.mobilehelper;

import android.content.Context;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import cn.mirage.scene.SceneAssets;
import cn.mirage.scene.SceneEngineSupport;
import cn.mirage.scene.ScenePropertyStore;
import cn.mirage.scene.VideoWallpaperState;
import java.io.File;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

public final class StorageManagementActivity extends SimpleScreen {
    public static final class StorageModel extends ViewModel {
        List<WorkshopTasks.Downloaded> wallpapers = List.of();
        List<WorkshopTasks.Downloaded> mpkgWallpapers = List.of();
        long cacheBytes = -1L;
        long downloadBytes = 0L;
        long mpkgBytes = 0L;
        long sceneAssetsBytes = 0L;
        long videoWallpaperBytes = 0L;
        int scenePropsCount = 0;
        boolean showScene = false;
    }

    private final ExecutorService worker =
            MirageExecutors.singleDaemonExecutor("mirage-storage-worker");
    private StorageModel model;
    private List<WorkshopTasks.Downloaded> wallpapers = List.of();
    private List<WorkshopTasks.Downloaded> mpkgWallpapers = List.of();
    private LinearLayout sceneCard;
    private TextView cacheSize, downloadsSize, mpkgSize, sceneEngineSize, videoWallpaperSize;
    private MiuixButton clearCache, selectDownloads, selectMpkgs, clearSceneAssets, clearSceneProps;
    private MiuixDialog activeDialog;
    private boolean busy;
    private boolean sceneSupported;

    private boolean canOpenDialog() {
        return !isFinishing() && !isDestroyed() && (activeDialog == null || !activeDialog.isShowing());
    }

    private void showTrackedDialog(MiuixDialog dialog) {
        if (activeDialog != null && activeDialog.isShowing()) {
            activeDialog.dismiss();
        }
        activeDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeDialog == d) {
                activeDialog = null;
            }
        });
        dialog.show();
    }

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        model = new ViewModelProvider(this).get(StorageModel.class);
        wallpapers = model.wallpapers;
        mpkgWallpapers = model.mpkgWallpapers;
        header(AppLocale.tr("存储管理", "Storage Management"));
        styleSettingsPage();

        var cache = settingsCard();
        text(cache, AppLocale.tr("应用缓存", "App Cache"), 18);
        cacheSize = text(cache, AppLocale.tr("正在计算…", "Calculating…"), 14);
        clearCache = button(cache, AppLocale.tr("清理缓存", "Clear Cache"), view -> {
            if (!canOpenDialog()) return;
            showTrackedDialog(new MiuixDialog(this)
                    .title(AppLocale.tr("清理应用缓存？", "Clear app cache?"))
                    .message(AppLocale.tr(
                            "清理应用临时文件。已下载壁纸和可继续的下载任务会保留。",
                            "Remove temporary files. Downloaded wallpapers and resumable tasks are preserved."))
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .positive(AppLocale.tr("清理", "Clear"), () -> refresh(StorageManagementActivity::clearCacheForContext)));
        });

        var downloaded = settingsCard();
        text(downloaded, AppLocale.tr("已下载", "Downloads"), 18);
        downloadsSize = text(downloaded, AppLocale.tr("正在计算…", "Calculating…"), 14);
        mpkgSize = text(downloaded, "", 13);
        mpkgSize.setTextColor(getColor(R.color.mirage_muted));
        mpkgSize.setVisibility(View.GONE);
        selectDownloads = button(downloaded, AppLocale.tr("选择要删除的壁纸", "Select Wallpapers to Delete"), view -> chooseDownloads());
        selectMpkgs = button(downloaded, AppLocale.tr("选择要删除的 MPKG", "Select MPKG Packages to Delete"), view -> chooseMpkgs());

        sceneSupported = SceneEngineSupport.isAnyWallpaperSupported(this);
        sceneCard = settingsCard();
        text(sceneCard, AppLocale.tr("Mirage 渲染引擎", "Mirage Render Engine"), 18);
        sceneEngineSize = text(sceneCard, AppLocale.tr("正在计算…", "Calculating…"), 14);
        videoWallpaperSize = text(sceneCard, "", 13);
        videoWallpaperSize.setTextColor(getColor(R.color.mirage_muted));
        videoWallpaperSize.setVisibility(View.GONE);
        clearSceneAssets = button(sceneCard, AppLocale.tr("清理引擎资源", "Clear Engine Assets"), view -> {
            if (!canOpenDialog()) return;
            showTrackedDialog(new MiuixDialog(this)
                    .title(AppLocale.tr("清理引擎资源？", "Clear engine assets?"))
                    .message(AppLocale.tr(
                            "清理后将释放引擎内置基础资源，下次预览或烘焙壁纸时会自动重新解压。",
                            "Frees built-in base assets. They will re-extract automatically next time you preview or bake."))
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .positive(AppLocale.tr("清理", "Clear"), () -> refresh(app -> SceneAssets.clear(app)
                            ? AppLocale.tr("引擎资源已清理", "Engine assets cleared")
                            : AppLocale.tr("部分引擎资源无法清理", "Some engine assets could not be cleared"))));
        });
        clearSceneProps = button(sceneCard, AppLocale.tr("重置所有壁纸属性", "Reset All Wallpaper Properties"), view -> {
            if (!canOpenDialog()) return;
            showTrackedDialog(new MiuixDialog(this)
                    .title(AppLocale.tr("重置所有壁纸属性？", "Reset all wallpaper properties?"))
                    .message(AppLocale.tr(
                            "将恢复所有场景与网页壁纸的自定义属性为默认值。",
                            "Resets custom properties for all scene and web wallpapers back to defaults."))
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .positive(AppLocale.tr("重置", "Reset"), () -> refresh(StorageManagementActivity::resetSceneProperties)));
        });
        if (!sceneSupported) {
            sceneCard.setVisibility(View.GONE);
        }
        if (model.cacheBytes >= 0L) {
            renderSummary();
        }
    }

    @Override protected void onStart() {
        super.onStart();
        refresh(null);
    }

    private void showMultiDeletePicker(
            String title,
            List<WorkshopTasks.Downloaded> items,
            String[] labels,
            Consumer<List<WorkshopTasks.Downloaded>> onChosen) {
        if (!canOpenDialog() || items == null || items.isEmpty()) return;
        var selected = new boolean[items.size()];
        int[] selectedCount = {0};
        var picker = new MiuixDialog(this).title(title);
        picker.setPositiveEnabled(false);
        picker.multiChoiceItems(labels, (index, checked) -> {
                    if (selected[index] != checked) selectedCount[0] += checked ? 1 : -1;
                    selected[index] = checked;
                    picker.setPositiveEnabled(selectedCount[0] > 0);
                })
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("删除所选", "Delete Selected"), () -> {
                    List<WorkshopTasks.Downloaded> chosen = new ArrayList<>();
                    for (int index = 0; index < items.size(); index++) {
                        if (selected[index]) chosen.add(items.get(index));
                    }
                    // Dismiss the multi-choice picker before opening the confirmation dialog so
                    // activeDialog/canOpenDialog does not block the chained delete confirmation.
                    if (activeDialog == picker) {
                        activeDialog = null;
                    }
                    picker.dismiss();
                    onChosen.accept(chosen);
                });
        showTrackedDialog(picker);
    }

    private void chooseDownloads() {
        var items = wallpapers;
        if (items == null || items.isEmpty()) return;
        String[] labels = items.stream().map(item -> item.title + "\n"
                + (item.local() ? AppLocale.tr("本地导入 · ", "Local Import · ") : "")
                + formatSize(item.size)).toArray(String[]::new);
        showMultiDeletePicker(
                AppLocale.tr("选择要删除的壁纸", "Select Wallpapers to Delete"),
                items,
                labels,
                this::confirmDelete);
    }

    private void chooseMpkgs() {
        var items = mpkgWallpapers;
        if (items == null || items.isEmpty()) return;
        String[] labels = items.stream().map(item -> item.title + "\n"
                + WallpaperFilters.label(item.type) + " · "
                + (item.local() ? AppLocale.tr("本地导入 · ", "Local Import · ") : "")
                + formatSize(item.packageSize)
                + (item.directory == null ? AppLocale.tr(" · 无原文件", " · No original") : ""))
                .toArray(String[]::new);
        showMultiDeletePicker(
                AppLocale.tr("选择要删除的 MPKG", "Select MPKG Packages to Delete"),
                items,
                labels,
                this::confirmDeleteMpkgs);
    }

    @FunctionalInterface
    private interface ItemDeletion {
        void delete(Context app, WorkshopTasks.Downloaded item) throws Exception;
    }

    private String deleteItems(Context app, List<WorkshopTasks.Downloaded> chosen, ItemDeletion action) {
        int removed = 0;
        for (var item : chosen) {
            try {
                action.delete(app, item);
                removed++;
            } catch (Exception ignored) {}
        }
        int skipped = chosen.size() - removed;
        return skipped == 0
                ? AppLocale.trf("已删除 %d 项", "Deleted %d items", removed)
                : AppLocale.trf(
                        "已删除 %d 项，%d 项未删除（正在使用或删除失败）",
                        "Deleted %d items; %d failed or in use",
                        removed, skipped);
    }

    private void confirmDelete(List<WorkshopTasks.Downloaded> chosen) {
        if (isFinishing() || isDestroyed() || chosen == null || chosen.isEmpty() || !canOpenDialog()) return;
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.trf("删除选中的 %d 项壁纸？", "Delete %d selected wallpapers?", chosen.size()))
                .message(AppLocale.tr(
                        "所选壁纸的原文件和 MPKG 转换包将从本机删除。",
                        "Original files and MPKG packages for the selected wallpapers will be deleted."))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("删除", "Delete"),
                        () -> refresh(app -> deleteItems(app, chosen, (ctx, item) -> WorkshopTasks.delete(ctx, item.id)))));
    }

    private void confirmDeleteMpkgs(List<WorkshopTasks.Downloaded> chosen) {
        if (isFinishing() || isDestroyed() || chosen == null || chosen.isEmpty() || !canOpenDialog()) return;
        boolean allHaveOriginals = chosen.stream().allMatch(item -> item.directory != null);
        String msg = allHaveOriginals
                ? AppLocale.tr(
                        "仅删除转换生成的 MPKG 文件，原始壁纸文件会保留。",
                        "Only the converted MPKG files will be deleted; original wallpaper files are preserved.")
                : AppLocale.tr(
                        "仅删除转换生成的 MPKG 文件，已有原文件的壁纸会保留原文件；没有原文件的项将被彻底移除。",
                        "Only converted MPKG files will be deleted; originals are preserved where present, while MPKG-only items will be removed.");
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.trf("删除选中的 %d 个 MPKG？", "Delete %d selected MPKG packages?", chosen.size()))
                .message(msg)
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("删除", "Delete"),
                        () -> refresh(app -> deleteItems(app, chosen, (ctx, item) -> WorkshopTasks.deletePackage(ctx, item.id)))));
    }

    private static String resetSceneProperties(Context app) {
        boolean propsOk = ScenePropertyStore.clearAll(app);
        return propsOk
                ? AppLocale.tr("已重置所有壁纸属性", "All wallpaper properties reset")
                : AppLocale.tr("部分壁纸属性重置失败", "Some wallpaper properties failed to reset");
    }

    private static String clearCacheForContext(Context app) {
        boolean cleared = true;
        File internalCache = app.getCacheDir();
        for (File directory : cacheDirectories(app)) {
            if (Files.isSymbolicLink(directory.toPath())) {
                cleared = false;
                continue;
            }
            var children = directory.listFiles();
            if (children == null) {
                if (directory.exists()) cleared = false;
                continue;
            }
            boolean isInternal = directory.equals(internalCache);
            AppUpdater updater = AppUpdater.get(app);
            for (File child : children) {
                // Keep compiled Vulkan pipeline cache intact for the live :scene wallpaper process.
                if (isInternal && "scene-cache".equals(child.getName())) continue;
                boolean isUpdatesDir = isInternal && "updates".equals(child.getName());
                if (isUpdatesDir && updater.isBusy()) continue;
                try {
                    PackageIo.deleteTree(child);
                    if (isUpdatesDir) updater.onCacheCleared();
                } catch (Exception ignored) {
                    cleared = false;
                }
            }
        }
        // Also sweep abandoned scene conversion staging directories left behind by cancelled/crashed exports.
        long now = System.currentTimeMillis();
        File workshopRoot = new File(app.getFilesDir(), "workshop");
        ScenePackage.cleanupAbandonedStages(new File(workshopRoot, "packages"), now);
        ScenePackage.cleanupAbandonedStages(new File(workshopRoot, "local"), now);
        WallpaperIngestor.cleanupAbandonedStages(new File(workshopRoot, ".sync-staging"), now);
        return cleared
                ? AppLocale.tr("缓存已清理", "Cache cleared")
                : AppLocale.tr("部分缓存无法清理", "Some cache files could not be cleared");
    }

    private static long clearableCacheSize(Context app) {
        long total = 0L;
        File internalCache = app.getCacheDir();
        for (File directory : cacheDirectories(app)) {
            if (!directory.isDirectory() || Files.isSymbolicLink(directory.toPath())) continue;
            File[] children = directory.listFiles();
            if (children == null) continue;
            boolean isInternal = directory.equals(internalCache);
            for (File child : children) {
                if (isInternal && "scene-cache".equals(child.getName())) continue;
                total += WorkshopTasks.treeSize(child);
            }
        }
        return total;
    }

    private static List<File> cacheDirectories(Context app) {
        var directories = new ArrayList<File>();
        directories.add(app.getCacheDir());
        for (File directory : app.getExternalCacheDirs()) {
            if (directory != null) directories.add(directory);
        }
        return directories;
    }

    private String formatSize(long bytes) { return Formatter.formatFileSize(this, bytes); }

    @FunctionalInterface private interface Action { String run(Context app); }

    private void renderSummary() {
        wallpapers = model.wallpapers;
        mpkgWallpapers = model.mpkgWallpapers;
        cacheSize.setText(formatSize(model.cacheBytes));
        downloadsSize.setText(getString(R.string.storage_downloads_summary,
                wallpapers.size(), formatSize(model.downloadBytes)));
        if (!mpkgWallpapers.isEmpty()) {
            mpkgSize.setText(getString(
                    R.string.storage_mpkg_summary,
                    mpkgWallpapers.size(),
                    formatSize(model.mpkgBytes)));
            mpkgSize.setVisibility(View.VISIBLE);
        } else {
            mpkgSize.setVisibility(View.GONE);
        }
        clearCache.setEnabled(!busy && model.cacheBytes > 0);
        selectDownloads.setEnabled(!busy && !wallpapers.isEmpty());
        selectMpkgs.setEnabled(!busy && !mpkgWallpapers.isEmpty());
        if (sceneCard != null && sceneEngineSize != null) {
            sceneCard.setVisibility(model.showScene ? View.VISIBLE : View.GONE);
            sceneEngineSize.setText(model.sceneAssetsBytes == 0L && model.scenePropsCount == 0
                    ? getString(R.string.storage_scene_engine_empty)
                    : getString(R.string.storage_scene_engine_summary,
                            formatSize(model.sceneAssetsBytes), model.scenePropsCount));
            if (videoWallpaperSize != null) {
                if (model.videoWallpaperBytes > 0L) {
                    videoWallpaperSize.setText(getString(
                            R.string.storage_video_wallpaper_copy,
                            formatSize(model.videoWallpaperBytes)));
                    videoWallpaperSize.setVisibility(View.VISIBLE);
                } else {
                    videoWallpaperSize.setVisibility(View.GONE);
                }
            }
            clearSceneAssets.setEnabled(!busy && model.sceneAssetsBytes > 0L);
            clearSceneProps.setEnabled(!busy && model.scenePropsCount > 0);
        }
    }

    private void refresh(Action action) {
        if (busy || isDestroyed()) return;
        busy = true;
        clearCache.setEnabled(false);
        selectDownloads.setEnabled(false);
        selectMpkgs.setEnabled(false);
        if (clearSceneAssets != null) clearSceneAssets.setEnabled(false);
        if (clearSceneProps != null) clearSceneProps.setEnabled(false);
        final Context app = getApplicationContext();
        final boolean supported = sceneSupported;
        final WeakReference<StorageManagementActivity> weakSelf = new WeakReference<>(this);
        try {
            worker.execute(() -> {
                String message = action == null ? null : action.run(app);
                long cacheBytes = clearableCacheSize(app);
                var items = WorkshopTasks.list(app);
                long downloadBytes = items.stream().mapToLong(item -> item.size).sum();
                var mpkgItems = items.stream().filter(WorkshopTasks.Downloaded::readyToSend).toList();
                long mpkgBytes = mpkgItems.stream().mapToLong(item -> item.packageSize).sum();
                File assetsDir = SceneAssets.assetsDirectory(app);
                boolean assetsExist = assetsDir.exists();
                long sceneAssetsBytes = assetsExist ? WorkshopTasks.treeSize(assetsDir) : 0L;
                long videoWallpaperBytes = VideoWallpaperState.stagedMediaBytes(app);
                int scenePropsCount = ScenePropertyStore.count(ScenePropertyStore.storeDirectory(app));
                boolean showScene = supported || assetsExist || scenePropsCount > 0 || videoWallpaperBytes > 0L;
                StorageManagementActivity self = weakSelf.get();
                if (self == null || self.isDestroyed()) return;
                self.runOnUiThread(() -> {
                    StorageManagementActivity host = weakSelf.get();
                    if (host == null || host.isDestroyed()) return;
                    host.busy = false;
                    host.model.wallpapers = items;
                    host.model.mpkgWallpapers = mpkgItems;
                    host.model.cacheBytes = cacheBytes;
                    host.model.downloadBytes = downloadBytes;
                    host.model.mpkgBytes = mpkgBytes;
                    host.model.sceneAssetsBytes = sceneAssetsBytes;
                    host.model.videoWallpaperBytes = videoWallpaperBytes;
                    host.model.scenePropsCount = scenePropsCount;
                    host.model.showScene = showScene;
                    host.renderSummary();
                    if (message != null) host.toast(message);
                });
            });
        } catch (RejectedExecutionException rejected) {
            busy = false;
            if (model.cacheBytes >= 0L) renderSummary();
        }
    }

    @Override protected void onDestroy() {
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
        worker.shutdown();
        super.onDestroy();
    }
}
