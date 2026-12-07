package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.os.Bundle;
import android.text.format.Formatter;
import android.util.Log;
import android.widget.LinearLayout;

import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * Unified multi-select storage cleaner for downloaded wallpapers with filtering
 * (All / Baked / MPKG Only), size-descending sort, select-all, and a destructive
 * confirmation stating the total space to be freed.
 */
public final class StorageDownloadsActivity extends SimpleScreen {
    private enum Filter {
        ALL,
        BAKED,
        MPKG
    }

    public static final class DownloadsStorageModel extends ViewModel {
        List<WorkshopTasks.Downloaded> allItems = List.of();
        Filter filter = Filter.ALL;
        final Set<String> selectedIds = new HashSet<>();
        boolean loaded = false;
    }

    private final ExecutorService worker =
            MirageExecutors.singleDaemonExecutor("mirage-storage-downloads-worker");
    private static final String TAG = "MirageStorageDownloads";

    private DownloadsStorageModel model;
    private MiuixStorageDownloadsHeader headerView;
    private MiuixStorageDownloadsList listView;
    private MiuixStorageDeleteBar deleteBar;
    private boolean busy = false;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }
    @Override boolean showsPeerTransferBar() { return false; }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        model = new ViewModelProvider(this).get(DownloadsStorageModel.class);
        header(AppLocale.tr("管理已下载", "Manage Downloads"));
        styleSettingsPage();

        headerView = new MiuixStorageDownloadsHeader(
                this,
                this::onFilterChanged,
                this::onSelectAllToggled);
        addAboveContent(headerView);

        listView = new MiuixStorageDownloadsList(this, this::onItemToggled);
        body.addView(listView, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        deleteBar = new MiuixStorageDeleteBar(this, this::confirmDeleteSelected);
        addFloatingControls(deleteBar);

        renderUi();
    }

    @Override protected void onStart() {
        super.onStart();
        reload(null);
    }

    @Override
    protected void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }

    private void onFilterChanged(int index) {
        if (busy || index < 0 || index >= Filter.values().length) {
            return;
        }
        Filter next = Filter.values()[index];
        if (model.filter == next) {
            return;
        }
        model.filter = next;
        // Clear selection across filter switches so "MPKG only" and full deletion never mix.
        model.selectedIds.clear();
        renderUi();
    }

    private void onSelectAllToggled(boolean selectAll) {
        if (busy) {
            return;
        }
        model.selectedIds.clear();
        if (selectAll) {
            for (WorkshopTasks.Downloaded item : filteredSortedItems(model.filter)) {
                model.selectedIds.add(item.id);
            }
        }
        renderUi();
    }

    private void onItemToggled(String id) {
        if (busy || id == null || id.isEmpty()) {
            return;
        }
        if (!model.selectedIds.remove(id)) {
            model.selectedIds.add(id);
        }
        renderUi();
    }

    private List<WorkshopTasks.Downloaded> filteredSortedItems(Filter filter) {
        List<WorkshopTasks.Downloaded> out = new ArrayList<>();
        for (WorkshopTasks.Downloaded item : model.allItems) {
            boolean matches = switch (filter) {
                case ALL -> true;
                case BAKED -> item.baked;
                case MPKG -> item.readyToSend();
            };
            if (matches) {
                out.add(item);
            }
        }
        Comparator<WorkshopTasks.Downloaded> cmp = Comparator
                .comparingLong((WorkshopTasks.Downloaded item) -> itemBytesForFilter(item, filter))
                .reversed()
                .thenComparing(item -> item.title == null ? "" : item.title.toLowerCase(Locale.ROOT));
        out.sort(cmp);
        return out;
    }

    private static long itemBytesForFilter(WorkshopTasks.Downloaded item, Filter filter) {
        return filter == Filter.MPKG ? item.packageSize : item.size;
    }

    private String subtitleForItem(WorkshopTasks.Downloaded item, Filter filter) {
        StringBuilder sb = new StringBuilder();
        if (filter == Filter.MPKG) {
            sb.append(WallpaperFilters.label(item.type));
            if (item.local()) {
                sb.append(" · ").append(AppLocale.tr("本地导入", "Local"));
            }
            if (item.directory == null) {
                sb.append(" · ").append(AppLocale.tr("无原文件", "No original"));
            } else {
                sb.append(" · ").append(AppLocale.tr("保留原文件", "Keeps original"));
            }
            return sb.toString();
        }
        sb.append(WallpaperFilters.label(item.type));
        if (item.baked) {
            sb.append(" · ").append(AppLocale.tr("已烘焙", "Baked"));
        } else if (item.local()) {
            sb.append(" · ").append(AppLocale.tr("本地导入", "Local"));
        }
        if (item.readyToSend()) {
            sb.append(" · ").append(item.directory == null
                    ? AppLocale.tr("仅 MPKG", "MPKG only")
                    : AppLocale.tr("含 MPKG", "Includes MPKG"));
        }
        return sb.toString();
    }

    private void renderUi() {
        int allCount = model.allItems.size();
        int bakedCount = 0;
        int mpkgCount = 0;
        for (WorkshopTasks.Downloaded item : model.allItems) {
            if (item.baked) {
                bakedCount++;
            }
            if (item.readyToSend()) {
                mpkgCount++;
            }
        }

        List<String> filterLabels = List.of(
                AppLocale.trf("全部 (%d)", "All (%d)", allCount),
                AppLocale.trf("已烘焙 (%d)", "Baked (%d)", bakedCount),
                AppLocale.trf("仅 MPKG (%d)", "MPKG (%d)", mpkgCount));

        List<WorkshopTasks.Downloaded> visible = filteredSortedItems(model.filter);
        Set<String> visibleIds = new HashSet<>(visible.size());
        for (WorkshopTasks.Downloaded item : visible) {
            visibleIds.add(item.id);
        }
        model.selectedIds.retainAll(visibleIds);

        List<StorageRowItem> rows = new ArrayList<>(visible.size());
        long selectedBytes = 0L;
        for (WorkshopTasks.Downloaded item : visible) {
            long bytes = itemBytesForFilter(item, model.filter);
            if (model.selectedIds.contains(item.id)) {
                selectedBytes += bytes;
            }
            String title = (item.title == null || item.title.isEmpty()) ? item.id : item.title;
            rows.add(new StorageRowItem(
                    item.id,
                    title,
                    subtitleForItem(item, model.filter),
                    formatSize(bytes)));
        }

        int selectedCount = model.selectedIds.size();
        String selectedSizeLabel = formatSize(selectedBytes);
        headerView.render(
                model.filter.ordinal(),
                filterLabels,
                visible.size(),
                selectedCount,
                selectedSizeLabel,
                busy);

        String emptyText = switch (model.filter) {
            case ALL -> AppLocale.tr("暂无已下载壁纸", "No downloaded wallpapers");
            case BAKED -> AppLocale.tr("暂无已烘焙壁纸", "No baked wallpapers");
            case MPKG -> AppLocale.tr("暂无已转换的 MPKG 文件", "No converted MPKG packages");
        };
        listView.render(
                rows,
                new HashSet<>(model.selectedIds),
                emptyText,
                !model.loaded,
                busy);

        String deleteLabel;
        if (busy) {
            deleteLabel = AppLocale.tr("正在删除…", "Deleting…");
        } else if (selectedCount <= 0) {
            deleteLabel = AppLocale.tr("请选择要删除的项目", "Select items to delete");
        } else if (model.filter == Filter.MPKG) {
            deleteLabel = AppLocale.trf(
                    "删除所选 MPKG（%d 项 · 释放 %s）",
                    "Delete Selected MPKGs (%d · Free %s)",
                    selectedCount,
                    selectedSizeLabel);
        } else {
            deleteLabel = AppLocale.trf(
                    "删除所选（%d 项 · 释放 %s）",
                    "Delete Selected (%d · Free %s)",
                    selectedCount,
                    selectedSizeLabel);
        }
        deleteBar.render(deleteLabel, !busy && selectedCount > 0);
    }

    private void confirmDeleteSelected() {
        if (busy || isFinishing() || isDestroyed()) {
            return;
        }
        Filter currentFilter = model.filter;
        List<WorkshopTasks.Downloaded> visible = filteredSortedItems(currentFilter);
        List<WorkshopTasks.Downloaded> chosen = new ArrayList<>();
        long totalBytes = 0L;
        for (WorkshopTasks.Downloaded item : visible) {
            if (model.selectedIds.contains(item.id)) {
                chosen.add(item);
                totalBytes += itemBytesForFilter(item, currentFilter);
            }
        }
        if (chosen.isEmpty()) {
            return;
        }

        String freedText = formatSize(totalBytes);
        String title;
        String message;
        if (currentFilter == Filter.MPKG) {
            boolean allHaveOriginals = true;
            for (WorkshopTasks.Downloaded item : chosen) {
                if (item.directory == null) {
                    allHaveOriginals = false;
                    break;
                }
            }
            title = AppLocale.trf(
                    "删除选中的 %d 个 MPKG？",
                    "Delete %d selected MPKG packages?",
                    chosen.size());
            message = allHaveOriginals
                    ? AppLocale.trf(
                            "仅删除转换生成的 MPKG 文件，预计释放 %s。原始壁纸文件会保留。",
                            "Deletes only the converted MPKG files, freeing %s. "
                                    + "Original wallpaper files are preserved.",
                            freedText)
                    : AppLocale.trf(
                            "仅删除转换生成的 MPKG 文件，预计释放 %s。已有原文件的壁纸会保留原文件；没有原文件的项将被彻底移除。",
                            "Deletes only the converted MPKG files, freeing %s. "
                                    + "Originals are preserved where present; MPKG-only items will be removed.",
                            freedText);
        } else if (currentFilter == Filter.BAKED) {
            title = AppLocale.trf(
                    "删除选中的 %d 项烘焙壁纸？",
                    "Delete %d selected baked wallpapers?",
                    chosen.size());
            message = AppLocale.trf(
                    "将删除所选烘焙生成的视频壁纸及其转换包，预计释放 %s。原场景/网页壁纸会保留。",
                    "Deletes the selected baked video wallpapers and their packages, freeing %s. "
                            + "Original scene/web wallpapers are preserved.",
                    freedText);
        } else {
            title = AppLocale.trf(
                    "删除选中的 %d 项壁纸？",
                    "Delete %d selected wallpapers?",
                    chosen.size());
            message = AppLocale.trf(
                    "所选壁纸的原文件和 MPKG 转换包将从本机删除，预计释放 %s。",
                    "Original files and MPKG packages for the selected wallpapers will be deleted, freeing %s.",
                    freedText);
        }

        showTrackedDialog(new MiuixDialog(this)
                .title(title)
                .message(message)
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .destructive(AppLocale.tr("删除", "Delete"), () -> deleteSelected(chosen, currentFilter)));
    }

    @FunctionalInterface
    private interface Action {
        String run(Context app);
    }

    private void deleteSelected(List<WorkshopTasks.Downloaded> chosen, Filter filter) {
        reload(app -> {
            int removed = 0;
            long freedBytes = 0L;
            for (WorkshopTasks.Downloaded item : chosen) {
                try {
                    if (filter == Filter.MPKG) {
                        WorkshopTasks.deletePackage(app, item.id);
                    } else {
                        WorkshopTasks.delete(app, item.id);
                    }
                    removed++;
                    freedBytes += itemBytesForFilter(item, filter);
                } catch (Exception error) {
                    // Counted in skipped below so the summary reports partial deletions.
                    Log.w(TAG, "Failed to delete storage item " + item.id, error);
                }
            }
            int skipped = chosen.size() - removed;
            String freedLabel = Formatter.formatFileSize(app, freedBytes);
            if (skipped == 0) {
                return AppLocale.trf(
                        "已删除 %d 项，释放 %s",
                        "Deleted %d items, freed %s",
                        removed, freedLabel);
            }
            return AppLocale.trf(
                    "已删除 %d 项（释放 %s），%d 项未删除（正在使用或删除失败）",
                    "Deleted %d items (freed %s); %d failed or in use",
                    removed, freedLabel, skipped);
        });
    }

    private void reload(Action action) {
        if (busy || isDestroyed()) {
            return;
        }
        busy = true;
        renderUi();
        final Context app = getApplicationContext();
        final WeakReference<StorageDownloadsActivity> weakSelf = new WeakReference<>(this);
        final Runnable task = () -> {
            String message = action == null ? null : action.run(app);
            List<WorkshopTasks.Downloaded> items = WorkshopTasks.list(app);
            StorageDownloadsActivity self = weakSelf.get();
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                StorageDownloadsActivity host = weakSelf.get();
                if (host == null || host.isDestroyed()) {
                    return;
                }
                host.busy = false;
                host.model.allItems = items;
                host.model.loaded = true;
                if (action != null) {
                    host.model.selectedIds.clear();
                }
                host.renderUi();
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
            renderUi();
        }
    }
}
