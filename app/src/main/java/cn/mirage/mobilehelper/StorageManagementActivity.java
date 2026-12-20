package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;

import cn.mirage.mobilehelper.sync.SyncTransferEngine;
import cn.mirage.scene.SceneAssets;
import cn.mirage.scene.SceneEngineSupport;
import cn.mirage.scene.VideoWallpaperState;

import java.io.File;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

public final class StorageManagementActivity extends SimpleScreen {
    public static final class StorageModel extends ViewModel {
        int wallpaperCount = 0;
        int bakedCount = 0;
        int mpkgCount = 0;
        long cacheBytes = -1L;
        long downloadBytes = 0L;
        long bakedBytes = 0L;
        long mpkgBytes = 0L;
        long sceneAssetsBytes = 0L;
        long videoWallpaperBytes = 0L;
        boolean showScene = false;
    }

    private final ExecutorService worker =
            MirageExecutors.singleDaemonExecutor("mirage-storage-worker");
    private StorageModel model;
    private LinearLayout sceneCard;
    private TextView cacheSize;
    private TextView downloadsSize;
    private TextView bakedSize;
    private TextView mpkgSize;
    private TextView sceneEngineSize;
    private TextView videoWallpaperSize;
    private MiuixButton clearCache;
    private MiuixButton manageDownloads;
    private MiuixButton clearSceneAssets;
    private boolean busy;
    private boolean sceneSupported;

    private boolean canOpenDialog() {
        return !isFinishing() && !isDestroyed() && !isTrackedDialogShowing();
    }

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        model = new ViewModelProvider(this).get(StorageModel.class);
        header(AppLocale.tr("存储管理", "Storage Management"));
        styleSettingsPage();

        LinearLayout cache = settingsGroup(AppLocale.tr("应用缓存", "App Cache"));
        cacheSize = text(cache, AppLocale.tr("正在计算…", "Calculating…"), MirageType.SUBHEAD);
        clearCache = button(cache, AppLocale.tr("清理缓存", "Clear Cache"), view -> {
            if (!canOpenDialog()) {
                return;
            }
            showTrackedDialog(new MiuixDialog(this)
                    .title(AppLocale.tr("清理应用缓存？", "Clear app cache?"))
                    .message(AppLocale.tr(
                            "清理应用临时文件。已下载壁纸和可继续的下载任务会保留。",
                            "Remove temporary files. Downloaded wallpapers and resumable tasks are preserved."))
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .positive(
                    AppLocale.tr("清理", "Clear"), () -> refresh(StorageManagementActivity::clearCacheForContext)));
        });

        LinearLayout downloaded = settingsGroup(AppLocale.tr("已下载", "Downloads"));
        downloadsSize = text(downloaded, AppLocale.tr("正在计算…", "Calculating…"), MirageType.SUBHEAD);
        bakedSize = text(downloaded, "", MirageType.FOOTNOTE);
        bakedSize.setTextColor(getColor(R.color.mirage_muted));
        bakedSize.setVisibility(View.GONE);
        mpkgSize = text(downloaded, "", MirageType.FOOTNOTE);
        mpkgSize.setTextColor(getColor(R.color.mirage_muted));
        mpkgSize.setVisibility(View.GONE);
        manageDownloads = button(
                downloaded,
                AppLocale.tr("管理已下载", "Manage Downloads"),
                view -> startActivity(new Intent(this, StorageDownloadsActivity.class)));

        sceneSupported = SceneEngineSupport.isAnyWallpaperSupported(this);
        sceneCard = settingsGroup(AppLocale.tr("渲染引擎基础资源", "Render Engine Base Assets"));
        sceneEngineSize = text(sceneCard, AppLocale.tr("正在计算…", "Calculating…"), MirageType.SUBHEAD);
        TextView engineNote = text(sceneCard, AppLocale.tr(
                "运行或预览场景壁纸时自动解压的内置资源。清理后不会影响已下载壁纸，下次需要时会自动重新解压。",
                "Built-in files extracted when running or previewing scene wallpapers. "
                        + "Safe to clear—they re-extract automatically when needed."),
                MirageType.FOOTNOTE);
        engineNote.setTextColor(getColor(R.color.mirage_muted));
        videoWallpaperSize = text(sceneCard, "", MirageType.FOOTNOTE);
        videoWallpaperSize.setTextColor(getColor(R.color.mirage_muted));
        videoWallpaperSize.setVisibility(View.GONE);
        clearSceneAssets = button(
                sceneCard,
                AppLocale.tr("清理已解压的引擎资源", "Clear Extracted Engine Assets"),
                view -> {
                    if (!canOpenDialog()) {
                        return;
                    }
                    showTrackedDialog(new MiuixDialog(this)
                            .title(AppLocale.tr("清理已解压的引擎资源？", "Clear extracted engine assets?"))
                            .message(AppLocale.trf(
                                    "将释放 %s 空间。不会影响已下载壁纸，下次预览、运行或烘焙场景壁纸时会自动重新解压。",
                                    "Frees %s. Downloaded wallpapers are unaffected; assets re-extract "
                                            + "automatically next time you preview, run, or bake a scene wallpaper.",
                                    formatSize(model.sceneAssetsBytes)))
                            .negative(AppLocale.tr("取消", "Cancel"), null)
                            .positive(AppLocale.tr("清理", "Clear"), () -> refresh(app -> SceneAssets.clear(app)
                                    ? AppLocale.tr("已清理引擎解压资源", "Extracted engine assets cleared")
                                    : AppLocale.tr("部分引擎资源无法清理", "Some engine assets could not be cleared"))));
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
                if (directory.exists()) {
                    cleared = false;
                }
                continue;
            }
            boolean isInternal = directory.equals(internalCache);
            AppUpdater updater = AppUpdater.get(app);
            for (File child : children) {
                // Keep compiled Vulkan pipeline cache intact for the live :scene wallpaper process.
                if (isInternal && "scene-cache".equals(child.getName())) {
                    continue;
                }
                if (isInternal && PeerSyncService.STAGING_DIR_NAME.equals(child.getName())) {
                    if (!PeerSyncService.isTransferInProgress()
                            && !SyncTransferEngine.hasActiveTransfers(child)) {
                        if (!WallpaperIngestor.clearInactiveStages(child)) {
                            cleared = false;
                        }
                    }
                    continue;
                }
                boolean isUpdatesDir = isInternal && "updates".equals(child.getName());
                if (isUpdatesDir && updater.isBusy()) {
                    continue;
                }
                try {
                    PackageIo.deleteTree(child);
                    if (isUpdatesDir) {
                        updater.onCacheCleared();
                    }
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
        AppUpdater updater = AppUpdater.get(app);
        for (File directory : cacheDirectories(app)) {
            if (!directory.isDirectory() || Files.isSymbolicLink(directory.toPath())) {
                continue;
            }
            File[] children = directory.listFiles();
            if (children == null) {
                continue;
            }
            boolean isInternal = directory.equals(internalCache);
            for (File child : children) {
                if (isInternal && "scene-cache".equals(child.getName())) {
                    continue;
                }
                if (isInternal && "updates".equals(child.getName()) && updater.isBusy()) {
                    continue;
                }
                if (isInternal && PeerSyncService.STAGING_DIR_NAME.equals(child.getName())
                        && (PeerSyncService.isTransferInProgress()
                                || SyncTransferEngine.hasActiveTransfers(child))) {
                    continue;
                }
                total += WorkshopTasks.treeSize(child);
            }
        }
        return total;
    }

    private static List<File> cacheDirectories(Context app) {
        var directories = new ArrayList<File>();
        directories.add(app.getCacheDir());
        for (File directory : app.getExternalCacheDirs()) {
            if (directory != null) {
                directories.add(directory);
            }
        }
        return directories;
    }

    @FunctionalInterface
    private interface Action {
        String run(Context app);
    }

    private void renderSummary() {
        cacheSize.setText(formatSize(model.cacheBytes));
        downloadsSize.setText(getResources().getQuantityString(
                R.plurals.storage_downloads_summary,
                model.wallpaperCount,
                model.wallpaperCount,
                formatSize(model.downloadBytes)));
        if (model.bakedCount > 0) {
            bakedSize.setText(AppLocale.trf(
                    "已烘焙壁纸：%d 项 · %s",
                    "Baked wallpapers: %d items · %s",
                    model.bakedCount,
                    formatSize(model.bakedBytes)));
            bakedSize.setVisibility(View.VISIBLE);
        } else {
            bakedSize.setVisibility(View.GONE);
        }
        if (model.mpkgCount > 0) {
            mpkgSize.setText(getResources().getQuantityString(
                    R.plurals.storage_mpkg_summary,
                    model.mpkgCount,
                    model.mpkgCount,
                    formatSize(model.mpkgBytes)));
            mpkgSize.setVisibility(View.VISIBLE);
        } else {
            mpkgSize.setVisibility(View.GONE);
        }
        clearCache.setEnabled(!busy && model.cacheBytes > 0);
        manageDownloads.setEnabled(!busy && model.wallpaperCount > 0);
        if (sceneCard != null && sceneEngineSize != null) {
            sceneCard.setVisibility(model.showScene ? View.VISIBLE : View.GONE);
            sceneEngineSize.setText(model.sceneAssetsBytes > 0L
                    ? formatSize(model.sceneAssetsBytes)
                    : AppLocale.tr("未占用空间（将在需要时自动解压）", "0 B (extracted automatically when needed)"));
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
        }
    }

    private void refresh(Action action) {
        if (busy || isDestroyed()) {
            return;
        }
        busy = true;
        clearCache.setEnabled(false);
        manageDownloads.setEnabled(false);
        if (clearSceneAssets != null) {
            clearSceneAssets.setEnabled(false);
        }
        final Context app = getApplicationContext();
        final boolean supported = sceneSupported;
        final WeakReference<StorageManagementActivity> weakSelf = new WeakReference<>(this);
        final Runnable task = () -> {
            String message = action == null ? null : action.run(app);
            long cacheBytes = clearableCacheSize(app);
            var items = WorkshopTasks.list(app);
            long downloadBytes = items.stream().mapToLong(item -> item.size).sum();
            int bakedCount = 0;
            long bakedBytes = 0L;
            int mpkgCount = 0;
            long mpkgBytes = 0L;
            for (WorkshopTasks.Downloaded item : items) {
                if (item.baked) {
                    bakedCount++;
                    bakedBytes += item.size;
                }
                if (item.readyToSend()) {
                    mpkgCount++;
                    mpkgBytes += item.packageSize;
                }
            }
            File assetsDir = SceneAssets.assetsDirectory(app);
            boolean assetsExist = assetsDir.exists();
            long sceneAssetsBytes = assetsExist ? WorkshopTasks.treeSize(assetsDir) : 0L;
            long videoWallpaperBytes = VideoWallpaperState.stagedMediaBytes(app);
            boolean showScene = supported || assetsExist || videoWallpaperBytes > 0L;
            final int finalWallpaperCount = items.size();
            final int finalBakedCount = bakedCount;
            final long finalBakedBytes = bakedBytes;
            final int finalMpkgCount = mpkgCount;
            final long finalMpkgBytes = mpkgBytes;
            StorageManagementActivity self = weakSelf.get();
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                StorageManagementActivity host = weakSelf.get();
                if (host == null || host.isDestroyed()) {
                    return;
                }
                host.busy = false;
                host.model.wallpaperCount = finalWallpaperCount;
                host.model.bakedCount = finalBakedCount;
                host.model.mpkgCount = finalMpkgCount;
                host.model.cacheBytes = cacheBytes;
                host.model.downloadBytes = downloadBytes;
                host.model.bakedBytes = finalBakedBytes;
                host.model.mpkgBytes = finalMpkgBytes;
                host.model.sceneAssetsBytes = sceneAssetsBytes;
                host.model.videoWallpaperBytes = videoWallpaperBytes;
                host.model.showScene = showScene;
                host.renderSummary();
                if (message != null) {
                    host.toast(message);
                }
            });
        };
        try {
            if (action != null) {
                MainProcessIdleExit.executeTracked(worker, task);
            } else {
                worker.execute(task);
            }
        } catch (RejectedExecutionException rejected) {
            busy = false;
            if (model.cacheBytes >= 0L) {
                renderSummary();
            }
        }
    }

    @Override
    protected void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }
}
