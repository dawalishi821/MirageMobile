package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.format.Formatter;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import cn.mirage.mobilehelper.protocol.Outbox;
import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.ScenePreviewActivity;
import cn.mirage.scene.VideoWallpaperLauncher;
import cn.mirage.scene.VideoWallpaperState;
import cn.mirage.scene.WallpaperBakeConfig;
import cn.mirage.scene.WallpaperBakeState;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DownloadedWallpapersActivity extends SimpleScreen {
    static final String EXTRA_OPEN_WALLPAPER_ID = "open_wallpaper_id";
    static final String EXTRA_APPLY_WALLPAPER_ID = "apply_wallpaper_id";
    static final String EXTRA_NOTIFICATION_ID = "notification_id";
    private static final String PREFS_MPKG_EXPORT = "mpkg-export-pending";
    private static final long MPKG_EXPORT_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final String BATCH_ACTION_CONVERT = "batch_convert";
    private static final String BATCH_ACTION_SEND = "batch_send";
    private static final String BATCH_ACTION_BAKE = "batch_bake";

    private record MpkgExportRequest(String id, String taskKey) {
        boolean isPending(WorkshopTasks.Job task) {
            return task != null && taskKey.equals(task.progressKey()) && (task.queued() || task.blocksQueue());
        }
    }

    private interface ExportAction {
        void write(Context context) throws Exception;
    }

    private record LibraryEvent(
            long seq, String toastMessage, boolean refreshLibrary, boolean checkMpkgExport) {}

    /**
     * Retains long-running export and delete operations across configuration changes so device
     * rotation never cancels multi-gigabyte ZIP/MPKG exports or leaves deletions half-finished.
     */
    public static final class LibraryModel extends ViewModel {
        private final ExecutorService exportWorker =
                MirageExecutors.singleDaemonExecutor("mirage-library-export");
        private final ExecutorService deleteWorker =
                MirageExecutors.singleDaemonExecutor("mirage-library-delete");
        private final AtomicBoolean exportRunning = new AtomicBoolean();
        private final ArrayDeque<LibraryEvent> pendingEvents = new ArrayDeque<>();
        final MutableLiveData<Long> eventSignal = new MutableLiveData<>(0L);
        private long nextSeq = 0L;

        boolean isExporting() {
            return exportRunning.get();
        }

        boolean startExport(Context appContext, String success, String failure, ExportAction action) {
            if (!exportRunning.compareAndSet(false, true)) {
                return false;
            }
            try {
                MainProcessIdleExit.executeTracked(exportWorker, () -> {
                    String message = success;
                    try {
                        action.write(appContext);
                    } catch (Exception error) {
                        Log.w("MirageWallpaperExport", "Wallpaper export failed", error);
                        message = failure;
                    } finally {
                        exportRunning.set(false);
                    }
                    postEvent(message, false, true);
                });
                return true;
            } catch (RuntimeException rejected) {
                exportRunning.set(false);
                return false;
            }
        }

        void deleteWallpaper(Context appContext, String itemId) {
            MainProcessIdleExit.executeTrackedQuietly(deleteWorker, () -> {
                try {
                    WorkshopTasks.delete(appContext, itemId);
                    postEvent(null, true, false);
                } catch (Exception error) {
                    String message = WorkshopTasks.inUse(appContext, itemId)
                            ? AppLocale.tr("该壁纸正在使用，请先取消对应任务", "Wallpaper is in use; cancel its task first")
                            : AppLocale.tr("删除失败，请稍后重试", "Deletion failed; try again later");
                    postEvent(message, false, false);
                }
            });
        }

        private synchronized void postEvent(
                String toastMessage, boolean refreshLibrary, boolean checkMpkgExport) {
            long seq = ++nextSeq;
            pendingEvents.addLast(new LibraryEvent(seq, toastMessage, refreshLibrary, checkMpkgExport));
            eventSignal.postValue(seq);
        }

        synchronized List<LibraryEvent> drainEvents() {
            if (pendingEvents.isEmpty()) {
                return Collections.emptyList();
            }
            List<LibraryEvent> drained = new ArrayList<>(pendingEvents);
            pendingEvents.clear();
            return drained;
        }

        @Override protected void onCleared() {
            exportWorker.shutdown();
            deleteWorker.shutdown();
        }
    }

    private final ExecutorService worker =
            MirageExecutors.singleDaemonExecutor("mirage-library-scan");
    private final ExecutorService wallpaperImportWorker =
            MirageExecutors.singleDaemonExecutor("mirage-wallpaper-import");
    private final AtomicBoolean wallpaperImporting = new AtomicBoolean();
    private final ActivityResultLauncher<String> createZip = registerForActivityResult(
            new ActivityResultContracts.CreateDocument(WallpaperExport.Format.ORIGINAL.mimeType),
            destination -> onExportDestination(destination, WallpaperExport.Format.ORIGINAL));
    private final ActivityResultLauncher<String> createMpkg = registerForActivityResult(
            new ActivityResultContracts.CreateDocument(WallpaperExport.Format.MPKG.mimeType),
            destination -> onExportDestination(destination, WallpaperExport.Format.MPKG));
    private final ActivityResultLauncher<String[]> pickVideoFile = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), video -> openVideoImport(video, false));
    private final ActivityResultLauncher<String[]> pickWallpaperArchive = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), archive -> openWallpaperArchiveImport(archive));
    private final ActivityResultLauncher<PickVisualMediaRequest> pickAlbumVideo = registerForActivityResult(
            new ActivityResultContracts.PickVisualMedia(), video -> openVideoImport(video, true));
    private final ActivityResultLauncher<Intent> pickLegacyAlbumVideo = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    openVideoImport(result.getData().getData(), true);
                }
            });
    private final DownloadedWallpaperActions.ApplyPreviewFlow applyPreview =
            new DownloadedWallpaperActions.ApplyPreviewFlow(this, worker, this::refreshActiveWallpaperId);
    private LibraryModel model;
    private long lastHandledEventSeq;
    private String pendingExportId;
    private MpkgExportRequest mpkgExportRequest;
    private boolean mpkgExportPromptBeforeSave;
    private String pendingOpenWallpaperId;
    private String pendingApplyWallpaperId;
    private int scanRequestVersion, completedScanVersion, pendingDeepLinkVersion;
    private final WorkshopImages images = new WorkshopImages();
    private LinearLayout rows;
    private WallpaperGrid grid;
    private TextView gridEmpty;
    private LinkedHashMap<String, WorkshopTasks.Job> activeJobsById = new LinkedHashMap<>();
    private LinkedHashMap<String, DownloadTile> downloadTiles = new LinkedHashMap<>();
    private List<DownloadTile> downloadTileList = Collections.emptyList();
    private List<WorkshopTasks.Downloaded> visibleItems = Collections.emptyList();
    private MiuixButton taskQueue;
    private Runnable taskQueueClickAction = () -> openWorkshopTask(null);
    private TextView summary;
    private MiuixInput search;
    private LinearLayout searchRow;
    private final Runnable searchChanged = this::applySearch;
    private PreviewMotion previewMotion;
    private final Rect visibleTile = new Rect();
    private ImageView dialogPoster;
    private WorkshopTasks.Downloaded dialogItem;
    private AuthorSection dialogAuthor;
    private WallpaperPreview dialogPreviewFrame;
    private boolean resumed;
    private boolean animatedListPreviews = true;
    private boolean filterSidebarMode;
    private boolean multiSelectMode;
    private final LinkedHashSet<String> multiSelectedIds = new LinkedHashSet<>();
    private final LinkedHashSet<String> dragSelectBaselineIds = new LinkedHashSet<>();
    private boolean dragSelectTargetChecked = true;
    private MiuixBatchActionBar batchActionBar;
    private List<WorkshopTasks.Downloaded> preDragLibrarySnapshot;
    private List<WorkshopTasks.Downloaded> preDragVisibleSnapshot;
    private MiuixDensityToggle densityToggle;
    private LinearLayout inspectorEmpty;
    private FrameLayout inspectorSlot;
    private String selectedInspectorId;
    private WorkshopTasks.Downloaded inspectedItem;
    private String pendingRestoreInspectorId;
    private MiuixMultiSelect typeFilter, ratingFilter;
    private int[] selectedTypes = {0};
    private int[] selectedRatings = {0};
    private List<WorkshopTasks.Downloaded> library = Collections.emptyList();
    private MiuixDialog preview;
    private WallpaperBakeState diskBakeState = new WallpaperBakeState();
    private String lastHandledBakeTerminalKey = "";
    private String lastJobStateKey = "";
    private DownloadedWallpaperActions actions;
    private PairingService pairingServiceRef;
    private String activeDesktopWallpaperId = "";
    private boolean loaded;
    private boolean started, scanning, refreshAgain;
    private int watcherGeneration;
    private final List<android.os.FileObserver> observers = new ArrayList<>();
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable rescan = this::refresh;

    private record LeadingEntry(String key, String wallpaperId, String title,
                                WorkshopTasks.Job job, WallpaperBakeState bake) {
        static LeadingEntry forJob(WorkshopTasks.Job job) {
            return new LeadingEntry(job.progressKey(), job.id, job.title, job, null);
        }
        static LeadingEntry forBake(WallpaperBakeState bake) {
            return new LeadingEntry("bake:" + bake.getJobId() + ":" + bake.getSourceId(),
                    bake.getSourceId(), bake.getTitle(), null, bake);
        }
    }

    private final WallpaperGrid.VirtualAdapter gridAdapter = new WallpaperGrid.VirtualAdapter() {
        @Override public int getLeadingCount() { return downloadTileList.size(); }
        @Override public View getLeadingView(int index) { return downloadTileList.get(index).frame; }
        @Override public int getItemCount() { return visibleItems.size(); }

        @Override public View createItemView() {
            FrameLayout tile = wallpaperTile("");
            TileHolder holder = new TileHolder(tile);
            tile.setTag(R.id.tag_tile_holder, holder);
            return tile;
        }

        @Override public void bindItemView(int itemIndex, View view) {
            FrameLayout tile = (FrameLayout) view;
            TileHolder holder = (TileHolder) tile.getTag(R.id.tag_tile_holder);
            WorkshopTasks.Downloaded item = visibleItems.get(itemIndex);
            images.resetRetry(holder.image);
            holder.bind(tile, item);
            holder.bindOverlay(activeJobsById.get(item.id), bakeForId(item.id));
        }

        @Override public void recycleItemView(int itemIndex, View view) {
            TileHolder holder = (TileHolder) view.getTag(R.id.tag_tile_holder);
            if (holder == null) {
                return;
            }
            holder.recycle(images);
            view.setOnClickListener(null);
            view.setOnLongClickListener(null);
            if (view instanceof FrameLayout tile) {
                WallpaperTileViews.setTileMultiSelectState(DownloadedWallpapersActivity.this, tile, false, false);
            }
        }
    };

    private final WallpaperGrid.DragReorderCallbacks dragReorderCallbacks =
            new WallpaperGrid.DragReorderCallbacks() {
                @Override public void onDragStarted(int itemIndex) {
                    preDragLibrarySnapshot = new ArrayList<>(library);
                    preDragVisibleSnapshot = new ArrayList<>(visibleItems);
                    exitMultiSelect();
                    updatePreviews();
                }

                @Override public void onDragMoved(int fromIndex, int toIndex) {
                    if (fromIndex < 0 || toIndex < 0
                            || fromIndex >= visibleItems.size() || toIndex >= visibleItems.size()
                            || fromIndex == toIndex) {
                        return;
                    }
                    WorkshopTasks.Downloaded moved = visibleItems.get(fromIndex);
                    WorkshopTasks.Downloaded target = visibleItems.get(toIndex);
                    List<WorkshopTasks.Downloaded> nextVisible = new ArrayList<>(visibleItems);
                    nextVisible.remove(fromIndex);
                    nextVisible.add(toIndex, moved);
                    visibleItems = nextVisible;
                    List<String> updatedOrder = DownloadedLibraryOrder.moveId(
                            DownloadedLibraryOrder.extractIds(library), moved.id, target.id);
                    library = DownloadedLibraryOrder.applyOrder(library, updatedOrder);
                }

                @Override public void onDragFinished(int startIndex, int finalIndex, boolean cancelled) {
                    if (cancelled && preDragLibrarySnapshot != null && preDragVisibleSnapshot != null) {
                        library = preDragLibrarySnapshot;
                        visibleItems = preDragVisibleSnapshot;
                        grid.notifyVirtualDataChanged();
                    } else if (startIndex != finalIndex) {
                        DownloadedLibraryOrder.save(
                                DownloadedWallpapersActivity.this,
                                DownloadedLibraryOrder.extractIds(library));
                    }
                    preDragLibrarySnapshot = null;
                    preDragVisibleSnapshot = null;
                    schedulePreviews();
                    if (refreshAgain) {
                        refresh();
                    }
                }

                @Override public void onDragAutoScroll() {
                    updatePreviews();
                }
            };

    private final class TileHolder {
        final FrameLayout frame;
        final ImageView image;
        LocalVideoPreview video;
        WorkshopTaskProgress progressOverlay;
        WorkshopTasks.Downloaded item;

        TileHolder(FrameLayout frame) {
            this.frame = frame;
            this.image = (ImageView) frame.getTag();
        }

        boolean hasOverlay() {
            return progressOverlay != null && progressOverlay.getParent() == frame;
        }

        void bind(FrameLayout tile, WorkshopTasks.Downloaded item) {
            if (video != null) {
                video.hide();
                video = null;
            }
            this.item = item;
            setWallpaperTileTitle(tile, item.title);
            String originDesc = bindDownloadedTileMeta(tile, item);
            if (multiSelectMode) {
                WallpaperTileViews.setTileMultiSelectState(
                        DownloadedWallpapersActivity.this, tile, true,
                        item.id != null && multiSelectedIds.contains(item.id));
            } else {
                WallpaperTileViews.setTileMultiSelectState(DownloadedWallpapersActivity.this, tile, false, false);
                WallpaperTileViews.setTileSelected(
                        DownloadedWallpapersActivity.this,
                        tile,
                        inspectorSlot != null && item.id != null && item.id.equals(selectedInspectorId));
            }
            tile.setContentDescription(originDesc != null ? originDesc + " · " + item.title : item.title);
            tile.setFocusable(true);
            video = new LocalVideoPreview(tile, item);
        }

        boolean bindOverlay(WorkshopTasks.Job job, WallpaperBakeState bake) {
            boolean hadOverlay = hasOverlay();
            WorkshopTasks.Job effectiveJob = null;
            WallpaperBakeState effectiveBake = null;
            if (job != null && WorkshopService.running(job)) {
                effectiveJob = job;
            } else if (WorkshopTaskProgress.showsBake(bake)) {
                effectiveBake = bake;
            } else if (job != null) {
                effectiveJob = job;
            }

            if (effectiveJob == null && effectiveBake == null) {
                if (progressOverlay != null) {
                    progressOverlay.stopAnimation();
                    if (progressOverlay.getParent() instanceof FrameLayout parent) {
                        parent.removeView(progressOverlay);
                    }
                }
                final WorkshopTasks.Downloaded boundItem = item;
                if (boundItem != null) {
                    frame.setOnClickListener(v -> onTileClicked(boundItem, image));
                    frame.setOnLongClickListener(v -> onTileLongPressed(boundItem, frame));
                }
                return hadOverlay;
            }

            frame.setOnLongClickListener(null);

            if (video != null) {
                video.hide();
            }
            WorkshopImages.setPlaying(image, false);
            if (progressOverlay == null) {
                progressOverlay = new WorkshopTaskProgress(DownloadedWallpapersActivity.this);
            }
            if (progressOverlay.getParent() != frame) {
                if (progressOverlay.getParent() instanceof FrameLayout old) {
                    old.removeView(progressOverlay);
                }
                frame.addView(progressOverlay, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
            }
            if (effectiveJob != null) {
                progressOverlay.render(effectiveJob);
            } else {
                progressOverlay.renderBake(effectiveBake);
            }

            final WorkshopTasks.Job clickedJob = effectiveJob;
            final WorkshopTasks.Downloaded clickedItem = item;
            frame.setOnClickListener(v -> {
                if (clickedItem != null && !WorkshopTasks.isLocalId(clickedItem.id)) {
                    String metadata = WallpaperFilters.label(clickedItem.type) + " · "
                            + WallpaperFilters.ratingLabel(clickedItem.rating) + " · "
                            + Formatter.formatFileSize(DownloadedWallpapersActivity.this, clickedItem.size);
                    startActivity(new Intent(DownloadedWallpapersActivity.this,
                            DownloadedWallpaperDetailsActivity.class)
                            .putExtra("id", clickedItem.id)
                            .putExtra("title", clickedItem.title)
                            .putExtra("metadata", metadata));
                } else if (clickedJob != null) {
                    openWorkshopTask(clickedJob);
                } else {
                    openBakeTask();
                }
            });
            return false;
        }

        void recycle(WorkshopImages images) {
            if (video != null) {
                video.hide();
                video = null;
            }
            if (progressOverlay != null) {
                progressOverlay.stopAnimation();
                if (progressOverlay.getParent() instanceof FrameLayout parent) {
                    parent.removeView(progressOverlay);
                }
            }
            images.discardTile(image);
            images.resetRetry(image);
            image.setImageDrawable(null);
            WallpaperTileViews.resetTileHover(frame);
            WallpaperTileViews.setTileSelected(DownloadedWallpapersActivity.this, frame, false);
            item = null;
        }
    }

    private void scheduleRefresh() {
        if (!started) {
            return;
        }
        main.removeCallbacks(rescan);
        main.postDelayed(rescan, 180);
    }

    @Override BottomNavigation.Tab navigationTab() { return BottomNavigation.Tab.DOWNLOADS; }
    @Override boolean showsSteamWelcome() { return false; }
    @Override boolean observesWorkshopJob() { return true; }
    @Override boolean observesBakeState() { return true; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state); header(AppLocale.tr("已下载", "Downloads"));
        animatedListPreviews = MirageApplication.isAnimatedListPreviewsEnabled(this);
        model = new ViewModelProvider(this).get(LibraryModel.class);
        actions = new DownloadedWallpaperActions(this, images, new DownloadedWallpaperActions.Host() {
            @Override public boolean isExportBusy() { return model.isExporting() || pendingExportId != null; }
            @Override public String activeDesktopWallpaperId() { return activeDesktopWallpaperId; }
            @Override public void onRequestApplyDesktopWallpaper(WorkshopTasks.Downloaded item) {
                applyPreview.launch(item, true);
            }
            @Override public void onRequestApplyLiveSceneOrWeb(WorkshopTasks.Downloaded item) {
                applyPreview.launch(item, false);
            }
            @Override public void onRequestLivePreview(
                    WorkshopTasks.Downloaded item, MirageSceneEntry.Target target) {
                if (item == null || target == null || target.file() == null) {
                    return;
                }
                if (!VideoWallpaperLauncher.isLiveWallpaperSupported(DownloadedWallpapersActivity.this)) {
                    WebWallpaperTrust.confirmIfNeeded(
                            DownloadedWallpapersActivity.this,
                            target.type(),
                            item.id,
                            item.title,
                            () -> ScenePreviewActivity.launch(
                                    DownloadedWallpapersActivity.this,
                                    target.type(),
                                    target.file().getAbsolutePath(),
                                    target.offset(),
                                    target.length(),
                                    item.id,
                                    item.title));
                    return;
                }
                applyPreview.launchWithTarget(item, target);
            }
            @Override public void onRequestSaveVideo(WorkshopTasks.Downloaded item) {
                runExport(
                        AppLocale.tr("正在保存视频…", "Saving video…"),
                        AppLocale.tr("已保存到相册", "Saved to Gallery"),
                        AppLocale.tr("保存视频失败，请稍后重试", "Failed to save video; please retry later"),
                        context -> WallpaperExport.saveVideo(context, item.id));
            }
            @Override public void onRequestConvert(WorkshopTasks.Downloaded item, boolean exportAfterConversion) {
                convert(item, exportAfterConversion);
            }
            @Override public void onRequestConvertAndSend(WorkshopTasks.Downloaded item, String targetDeviceId) {
                convertForOfficialSend(item, targetDeviceId);
            }
            @Override
            public void onRequestExportDestination(WorkshopTasks.Downloaded item, WallpaperExport.Format format) {
                chooseExportDestination(item, format);
            }
            @Override public void onRequestDelete(WorkshopTasks.Downloaded item) {
                if (mpkgExportRequest != null && mpkgExportRequest.id().equals(item.id)) {
                    setMpkgExportRequest(null, false);
                }
                model.deleteWallpaper(getApplicationContext(), item.id);
            }
            @Override public void onRequestAlbumVideo() { chooseAlbumVideo(); }
            @Override public void onRequestVideoFile() { chooseVideoFile(); }
            @Override public void onRequestWallpaperArchive() { chooseWallpaperArchive(); }
            @Override public void onBakeStarted() {
                onWorkshopJobChanged(null);
            }
            @Override public void onPreviewOpened(MiuixDialog dialog, ImageView poster, WorkshopTasks.Downloaded item,
                                                  AuthorSection author, WallpaperPreview previewFrame) {
                preview = dialog;
                dialogPoster = poster;
                dialogItem = item;
                dialogAuthor = author;
                dialogPreviewFrame = previewFrame;
                updatePreviews();
            }
            @Override public void onPreviewDismissed(MiuixDialog dialog, ImageView poster, AuthorSection author,
                                                     WallpaperPreview previewFrame) {
                if (author != null) {
                    author.close();
                }
                dialogAuthor = null;
                if (previewFrame != null) {
                    previewFrame.setVideoActive(false);
                }
                dialogPreviewFrame = null;
                WorkshopImages.setPlaying(poster, false);
                images.discardTile(poster);
                poster.setImageDrawable(null);
                dialogPoster = null;
                dialogItem = null;
                if (preview == dialog) {
                    preview = null;
                }
                if (isDestroyed()) {
                    return;
                }
                schedulePreviews();
                if (mpkgExportRequest != null) {
                    scheduleRefresh();
                }
            }
            @Override public void onSchedulePreviews() { schedulePreviews(); }
        });
        if (state != null) {
            pendingExportId = state.getString("pendingExportId");
            lastHandledEventSeq = state.getLong("lastHandledEventSeq", 0L);
            pendingRestoreInspectorId = state.getString("selectedInspectorId");
            String exportId = state.getString("mpkgExportId");
            String taskKey = state.getString("mpkgExportTask");
            if (exportId != null && taskKey != null) {
                mpkgExportRequest = new MpkgExportRequest(exportId, taskKey);
                mpkgExportPromptBeforeSave = state.getBoolean("mpkgExportPrompt", false);
            }
        } else {
            restorePersistedMpkgExportRequest();
            handleLaunchIntent(getIntent());
        }
        model.eventSignal.observe(this, ignoredSeq -> {
            for (LibraryEvent evt : model.drainEvents()) {
                if (evt.seq() <= lastHandledEventSeq) {
                    continue;
                }
                lastHandledEventSeq = evt.seq();
                if (evt.toastMessage() != null && !evt.toastMessage().isEmpty()) {
                    toast(evt.toastMessage());
                }
                if (evt.refreshLibrary()) {
                    refresh();
                    refreshActiveWallpaperId();
                }
                if (evt.checkMpkgExport() && mpkgExportRequest != null) {
                    scheduleRefresh();
                }
            }
        });
        boolean wideLayout = WindowLayout.widthClass(this) != WindowLayout.WidthClass.COMPACT;
        filterSidebarMode = WindowLayout.usesFilterSidebar(this);
        searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.VERTICAL);
        searchRow.setGravity(Gravity.CENTER_HORIZONTAL);
        searchRow.setPadding(dp(8), 0, dp(8), dp(4));
        searchRow.setBackgroundColor(getColor(R.color.mirage_panel));
        body.addView(searchRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        searchPanel(searchRow);
        ConstrainedLinearLayout searchInner = new ConstrainedLinearLayout(this);
        searchInner.setOrientation(LinearLayout.HORIZONTAL);
        searchInner.setGravity(Gravity.CENTER_VERTICAL);
        searchInner.setMaxWidthPx(dp(WindowLayout.FILTER_PANEL_MAX_WIDTH_DP));
        searchRow.addView(searchInner, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        search = input(
                searchInner, AppLocale.tr("搜索本机标题或 ID", "Search local titles or IDs"),
                InputType.TYPE_CLASS_TEXT);
        search.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setAction(search::clearInputFocus);
        var clearSearch = button(searchInner, "×", view -> search.setText(""));
        clearSearch.setCompact(true);
        clearSearch.setAccessibilityLabel(AppLocale.tr("清除搜索", "Clear search"));
        clearSearch.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        MiuixButton collapseSearch = button(searchInner, AppLocale.tr("收起", "Collapse"), view -> {
            search.clearInputFocus();
            hideSearchPanel(true);
        });
        collapseSearch.setCompact(true);
        collapseSearch.setAccessibilityLabel(AppLocale.tr("收起搜索栏", "Collapse search bar"));
        LinearLayout.LayoutParams collapseLp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        collapseLp.setMarginStart(dp(MirageSpace.XS));
        collapseSearch.setLayoutParams(collapseLp);
        if (state != null) {
            search.setText(state.getString("search", ""));
        }
        if (state != null && state.getBoolean("searchVisible")) {
            showSearchPanel(false);
        } else {
            hideSearchPanel(false);
        }
        search.setTextChanged(() -> {
            search.removeCallbacks(searchChanged);
            search.postDelayed(searchChanged, 130);
        });
        setHeaderSearch(() -> {
            if (isSearchPanelOpen()) {
                search.clearInputFocus();
                hideSearchPanel(true);
                return;
            }
            scroll.scrollTo(0, 0);
            showSearchPanel(true);
            search.focusInput();
        });

        final View activeFilterPanel;
        typeFilter = new MiuixMultiSelect(this, AppLocale.tr("类型", "Type"), WallpaperFilters.typeLabels(), true);
        ratingFilter = new MiuixMultiSelect(this, AppLocale.tr("分级", "Rating"), WallpaperFilters.ratingLabels(), true);
        if (filterSidebarMode) {
            ScrollView[] sidebarScroll = new ScrollView[1];
            LinearLayout sidebar = WallpaperTileViews.createFilterSidebarBody(
                    this,
                    sidebarScroll,
                    this::hideFilters,
                    () -> {
                        selectedTypes = new int[]{0};
                        selectedRatings = new int[]{0};
                        typeFilter.setSelection(selectedTypes);
                        ratingFilter.setSelection(selectedRatings);
                        render();
                    });

            sidebar.addView(typeFilter, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            sidebar.addView(ratingFilter, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            typeFilter.setOnSelectionChanged(sel -> {
                selectedTypes = WallpaperFilters.normalizeSelection(sel, WallpaperFilters.TYPES.length);
                render();
            });
            ratingFilter.setOnSelectionChanged(sel -> {
                selectedRatings = WallpaperFilters.normalizeSelection(sel, WallpaperFilters.RATINGS.length);
                render();
            });
            activeFilterPanel = setLeftWorkspaceSidebar(sidebarScroll[0], WindowLayout.FILTER_SIDEBAR_WIDTH_DP);
        } else {
            ConstrainedLinearLayout filters = new ConstrainedLinearLayout(this);
            filters.setOrientation(LinearLayout.VERTICAL);
            filters.setMaxWidthPx(dp(WindowLayout.FILTER_PANEL_MAX_WIDTH_DP));
            filters.setPadding(dp(8), dp(6), dp(8), dp(8));
            filters.setBackground(ripple(getColor(R.color.mirage_surface), 0, 12, 0));
            filters.setElevation(dp(1));
            var filterLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            filterLp.gravity = Gravity.CENTER_HORIZONTAL;
            filterLp.setMargins(dp(8), dp(6), dp(8), dp(6));
            body.addView(filters, filterLp);
            if (wideLayout) {
                LinearLayout filterRow = new LinearLayout(this);
                filterRow.setOrientation(LinearLayout.HORIZONTAL);
                filterRow.addView(typeFilter, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
                filterRow.addView(ratingFilter, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
                filters.addView(filterRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            } else {
                filters.addView(typeFilter, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                filters.addView(ratingFilter, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            }
            MiuixButton applyFilterBtn = button(filters, AppLocale.tr("应用筛选", "Apply Filters"), view -> {
                selectedTypes = WallpaperFilters.normalizeSelection(
                        typeFilter.getSelection(), WallpaperFilters.TYPES.length);
                selectedRatings = WallpaperFilters.normalizeSelection(
                        ratingFilter.getSelection(), WallpaperFilters.RATINGS.length);
                hideFilters();
                render();
            });
            applyFilterBtn.setPrimary(true);
            activeFilterPanel = filters;
        }
        if (state != null) {
            int[] savedTypes = state.getIntArray("types");
            if (savedTypes != null) {
                selectedTypes = WallpaperFilters.normalizeSelection(savedTypes, WallpaperFilters.TYPES.length);
            } else if (state.containsKey("type")) {
                selectedTypes = WallpaperFilters.normalizeSelection(
                        new int[]{state.getInt("type")}, WallpaperFilters.TYPES.length);
            }
            int[] savedRatings = state.getIntArray("ratings");
            if (savedRatings != null) {
                selectedRatings = WallpaperFilters.normalizeSelection(savedRatings, WallpaperFilters.RATINGS.length);
            } else if (state.containsKey("rating")) {
                selectedRatings = WallpaperFilters.normalizeSelection(
                        new int[]{state.getInt("rating")}, WallpaperFilters.RATINGS.length);
            }
        }
        typeFilter.setSelection(selectedTypes);
        ratingFilter.setSelection(selectedRatings);
        filterPanel(activeFilterPanel);
        setHeaderFilter(() -> {
            if (activeFilterPanel != null && activeFilterPanel.getVisibility() != View.VISIBLE) {
                typeFilter.setSelection(selectedTypes);
                ratingFilter.setSelection(selectedRatings);
            }
            if (!filterSidebarMode) {
                scroll.scrollTo(0, 0);
            }
            toggleFilters();
        });
        var addVideo = new ImageButton(this);
        addVideo.setImageResource(R.drawable.ic_add_video);
        addVideo.setBackground(ripple(getColor(R.color.mirage_brand), 0, 28, 0x33ffffff));
        addVideo.setPadding(0, 0, 0, 0);
        addVideo.setScaleType(ImageView.ScaleType.CENTER);
        addVideo.setElevation(dp(4));
        addVideo.setContentDescription(AppLocale.tr("导入视频或壁纸", "Import Video or Wallpaper"));
        addVideo.setTooltipText(AppLocale.tr("导入视频或壁纸", "Import Video or Wallpaper"));
        addVideo.setOnClickListener(view -> showVideoImportSources());
        var placement = new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM | Gravity.END);
        placement.setMarginEnd(dp(16));
        placement.bottomMargin = dp(16);
        addFloatingControls(addVideo, placement);
        batchActionBar = new MiuixBatchActionBar(
                this,
                this::exitMultiSelect,
                this::toggleSelectAllDownloaded,
                this::handleBatchAction);
        addBatchActionBar(batchActionBar);
        taskQueue = button(body, AppLocale.tr("任务队列", "Task Queue"), view -> taskQueueClickAction.run());
        taskQueue.setVisibility(View.GONE);
        LinearLayout summaryBar = new LinearLayout(this);
        summaryBar.setOrientation(LinearLayout.HORIZONTAL);
        summaryBar.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(summaryBar, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        summary = new TextView(this);
        summary.setText(AppLocale.tr("正在读取…", "Loading…"));
        summary.setTextSize(MirageType.FOOTNOTE);
        summary.setTextColor(getColor(R.color.mirage_muted));
        summary.setPadding(dp(10), dp(6), dp(10), dp(6));
        summaryBar.addView(summary, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        if (wideLayout) {
            densityToggle = WallpaperTileViews.attachDensityToggle(this, summaryBar, next -> {
                if (grid != null) {
                    grid.setDensity(next);
                    schedulePreviews();
                }
            });
        }
        rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setClipChildren(false);
        rows.setClipToPadding(false);
        body.addView(rows);
        gridEmpty = text(rows, "", MirageType.BODY);
        gridEmpty.setGravity(Gravity.CENTER);
        gridEmpty.setVisibility(View.GONE);
        grid = new WallpaperGrid(this);
        grid.setVirtualAdapter(gridAdapter);
        grid.setDragReorderHost(scroll, dragReorderCallbacks);
        grid.setDragSelectHost(scroll, new WallpaperGrid.DragSelectCallbacks() {
            @Override public void onDragSelectStarted(int anchorIndex, boolean toggleAnchor) {
                beginDownloadedDragSelect(anchorIndex, toggleAnchor);
            }

            @Override public void onDragSelectRangeChanged(int anchorIndex, int currentIndex) {
                applyDownloadedDragSelectRange(anchorIndex, currentIndex);
            }

            @Override public void onDragSelectFinished() {
                dragSelectBaselineIds.clear();
            }

            @Override public void onDragSelectAutoScroll() {
                updatePreviews();
            }
        });
        rows.addView(grid, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        if (WindowLayout.usesInspectorPane(this)) {
            setupDownloadedInspector();
        }
        previewMotion = new PreviewMotion(scroll, this::updatePreviews);
        grid.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (!isWorkspaceSidebarAnimating()) {
                schedulePreviews();
            }
        });
    }

    @Override void onWorkspaceSidebarsWidthChanged(int totalSidebarWidthPx, boolean animating) {
        if (grid != null) {
            grid.setAnimateColumnRelayout(animating);
            grid.setReferenceWidthOffsetPx(totalSidebarWidthPx);
            if (!animating) {
                grid.post(this::schedulePreviews);
            }
        }
    }

    @Override void onRequestCloseRightInspector() {
        clearInspector(true);
    }

    @Override void onFiltersHidden() {
        if (typeFilter != null) {
            typeFilter.setSelection(selectedTypes);
        }
        if (ratingFilter != null) {
            ratingFilter.setSelection(selectedRatings);
        }
    }

    @Override void onPairingChanged(PairingService service) {
        pairingServiceRef = service;
        syncProgressTiles(null);
    }

    @Override void onDownloadModeChanged() {
        onWorkshopJobChanged(WorkshopTasks.read(this));
        if (actions != null) {
            actions.onInspectorDownloadModeChanged();
        }
    }

    @Override void onSteamStatusChanged() {
        if (actions != null) {
            actions.onInspectorSteamStatusChanged();
        }
    }

    private static boolean triggersLibraryRefresh(WorkshopTasks.Job job) {
        return job == null || "READY".equals(job.state) || "RAW".equals(job.state)
                || "DONE".equals(job.state) || "FAILED".equals(job.state) || "PAUSED".equals(job.state);
    }

    private static String jobFingerprint(WorkshopTasks.Job job) {
        return job == null ? "NONE" : job.progressKey() + ":" + job.state;
    }

    @Override void onWorkshopJobChanged(WorkshopTasks.Job ignored) {
        WorkshopTasks.TaskSnapshot snap = WorkshopTasks.snapshot(this);
        var download = snap.downloadCurrent();
        var conversion = snap.conversionCurrent();
        var bake = snap.bakeCurrent();
        String nextJobStateKey = jobFingerprint(download) + "|" + jobFingerprint(conversion) + "|" + jobFingerprint(
                bake);
        if (!nextJobStateKey.equals(lastJobStateKey)) {
            boolean first = lastJobStateKey.isEmpty();
            lastJobStateKey = nextJobStateKey;
            if (!first && (triggersLibraryRefresh(download)
                    || triggersLibraryRefresh(conversion) || triggersLibraryRefresh(bake))) {
                scheduleRefresh();
            }
        }
        var request = mpkgExportRequest;
        if (request != null && !request.isPending(conversion)
                && snap.conversionQueued().stream().noneMatch(request::isPending)) {
            scheduleRefresh();
        }
        boolean direct = directMode();
        var jobs = new LinkedHashMap<String, WorkshopTasks.Job>();
        for (var task : snap.allTasks()) {
            if (!WorkshopTaskProgress.shows(task)) {
                continue;
            }
            jobs.merge(
                    task.id, task, (existing, candidate) ->
                    WorkshopTasks.preferDisplayTask(existing, candidate, direct));
        }
        activeJobsById = jobs;
        syncProgressTiles(snap);
    }

    @Override void onBakeStateChanged(WallpaperBakeState state) {
        diskBakeState = state != null ? state : new WallpaperBakeState();
        WorkshopTasks.TaskSnapshot snap = WorkshopTasks.snapshot(this);
        if (!diskBakeState.isMpkgBake() && diskBakeState.isTerminal() && !diskBakeState.getJobId().isEmpty()) {
            String terminalKey = diskBakeState.getJobId() + ":" + diskBakeState.getState();
            boolean recent = Math.abs(System.currentTimeMillis() - diskBakeState.getUpdatedAt()) < 60_000L;
            if (!terminalKey.equals(lastHandledBakeTerminalKey)) {
                lastHandledBakeTerminalKey = terminalKey;
                boolean coveredByQueue = isBakeCoveredByQueue(snap, diskBakeState);
                if (!coveredByQueue && recent && !diskBakeState.getMessage().isEmpty()) {
                    Toast.makeText(this, diskBakeState.getMessage(), Toast.LENGTH_SHORT).show();
                }
                if (WallpaperBakeState.STATE_SUCCEEDED.equals(diskBakeState.getState())) {
                    scheduleRefresh();
                }
            }
        }
        syncProgressTiles(snap);
    }

    private static boolean isBakeCoveredByQueue(WorkshopTasks.TaskSnapshot snap, WallpaperBakeState bake) {
        if (snap == null || bake == null) {
            return false;
        }
        WorkshopTasks.Job bakeCur = snap.bakeCurrent();
        if (bakeCur != null && (bakeCur.progressKey().equals(bake.getJobId())
                || (!bake.getSourceId().isEmpty() && bakeCur.id.equals(bake.getSourceId())))) {
            return true;
        }
        return !bake.getSourceId().isEmpty() && snap.bakeQueued().stream()
                .anyMatch(j -> j.id.equals(bake.getSourceId()) || j.progressKey().equals(bake.getJobId()));
    }

    private WallpaperBakeState effectiveStandaloneBake() {
        return effectiveStandaloneBake(null);
    }

    private WallpaperBakeState effectiveStandaloneBake(WorkshopTasks.TaskSnapshot snap) {
        if (!WorkshopTaskProgress.showsBake(diskBakeState)) {
            return null;
        }
        if (snap != null && isBakeCoveredByQueue(snap, diskBakeState)) {
            return null;
        }
        WorkshopTasks.Job activeForId = activeJobsById.get(diskBakeState.getSourceId());
        if (activeForId != null && activeForId.bakeTask) {
            return null;
        }
        return diskBakeState;
    }

    private WallpaperBakeState bakeForId(String id) {
        if (id == null) {
            return null;
        }
        WallpaperBakeState bake = effectiveStandaloneBake();
        return bake != null && id.equals(bake.getSourceId()) ? bake : null;
    }

    private void syncProgressTiles(WorkshopTasks.TaskSnapshot providedSnap) {
        if (isDestroyed() || taskQueue == null) {
            return;
        }
        WorkshopTasks.TaskSnapshot snap = providedSnap != null ? providedSnap : WorkshopTasks.snapshot(this);
        WallpaperBakeState standaloneBake = effectiveStandaloneBake(snap);
        int dlCount = (snap.downloadCurrent() != null ? 1 : 0) + snap.downloadQueued().size();
        int convCount = (snap.conversionCurrent() != null ? 1 : 0) + snap.conversionQueued().size();
        int bakeCount = (snap.bakeCurrent() != null ? 1 : 0) + snap.bakeQueued().size();
        PeerSyncService peerSvc = PeerSyncService.activeInstance();
        PeerSyncService.TransferSnapshot peerSnap = peerSvc == null ? null : peerSvc.transferSnapshot();
        int peerActive = (peerSnap != null && peerSnap.active) ? 1 : 0;
        int peerQueued = peerSvc == null ? 0 : peerSvc.queuedTransferCount();
        int peerFailed = peerSvc == null ? 0 : peerSvc.failedTransferCount();
        PairingService pairSvc = pairingServiceRef;
        Outbox.Job officialJob = pairSvc == null ? null : pairSvc.job();
        int officialActive = (officialJob != null && officialJob.active()) ? 1 : 0;
        int officialQueued = pairSvc == null ? 0 : pairSvc.queuedTransferCount();
        int officialFailed = pairSvc == null ? 0 : pairSvc.failedTransferCount();
        int transferCount = peerActive + peerQueued + officialActive + officialQueued;
        int transferFailures = peerFailed + officialFailed;
        int totalFailures = snap.totalFailures() + transferFailures;
        boolean pending = snap.hasPending() || peerQueued > 0 || officialQueued > 0;
        boolean active = snap.hasActive() || peerActive > 0 || officialActive > 0;
        boolean hasFailures = totalFailures > 0;
        taskQueue.setVisibility(active || pending || hasFailures || standaloneBake != null ? View.VISIBLE : View.GONE);
        List<String> parts = new ArrayList<>(5);
        if (transferCount > 0) {
            parts.add(AppLocale.trf("传输 %d", "Transfer %d", transferCount));
        }
        if (dlCount > 0) {
            parts.add(AppLocale.trf("下载 %d", "Download %d", dlCount));
        }
        if (convCount > 0) {
            parts.add(AppLocale.trf("转换 %d", "Convert %d", convCount));
        }
        if (bakeCount > 0 || standaloneBake != null) {
            parts.add(AppLocale.trf("烘焙 %d", "Bake %d", Math.max(bakeCount, standaloneBake != null ? 1 : 0)));
        }
        if (hasFailures) {
            parts.add(AppLocale.trf("失败 %d", "Failed %d", totalFailures));
        }
        String label = parts.isEmpty()
                ? AppLocale.tr("任务队列", "Task Queue")
                : AppLocale.tr("任务队列 · ", "Tasks · ") + String.join(" · ", parts);
        if (!label.contentEquals(taskQueue.getText())) {
            taskQueue.setText(label);
        }
        final boolean focusTransfer = (transferCount > 0 || transferFailures > 0)
                && dlCount == 0 && convCount == 0 && bakeCount == 0
                && !snap.hasFailures() && standaloneBake == null;
        final boolean focusBake = standaloneBake != null && !active && !pending && !hasFailures;
        taskQueueClickAction = () -> {
            if (focusTransfer) {
                openTransferQueue();
            } else if (focusBake) {
                openBakeTask();
            } else {
                openWorkshopTask(null);
            }
        };

        Set<String> visibleIds = new HashSet<>(visibleItems.size() * 2);
        for (var item : visibleItems) {
            visibleIds.add(item.id);
        }
        LinkedHashMap<String, LeadingEntry> desired = computeDesiredLeadingEntries(visibleIds, standaloneBake);
        if (!reconcileLeadingTiles(desired)) {
            for (var entry : desired.values()) {
                DownloadTile tile = downloadTiles.get(entry.wallpaperId());
                if (tile != null) {
                    tile.bind(entry);
                }
            }
            updateBoundTileOverlays();
            return;
        }
        render(true);
        updateBoundTileOverlays();
    }

    private LinkedHashMap<String, LeadingEntry> computeDesiredLeadingEntries(
            Set<String> visibleIds, WallpaperBakeState standaloneBake) {
        LinkedHashMap<String, LeadingEntry> desired = new LinkedHashMap<>();
        for (var task : activeJobsById.values()) {
            if (!visibleIds.contains(task.id)) {
                desired.put(task.id, LeadingEntry.forJob(task));
            }
        }
        if (standaloneBake != null) {
            String bakeId = standaloneBake.getSourceId();
            if (!visibleIds.contains(bakeId)) {
                LeadingEntry existing = desired.get(bakeId);
                if (existing == null || existing.job() == null || !WorkshopService.running(existing.job())) {
                    desired.put(bakeId, LeadingEntry.forBake(standaloneBake));
                }
            }
        }
        return desired;
    }

    private boolean reconcileLeadingTiles(LinkedHashMap<String, LeadingEntry> desired) {
        if (desired.size() == downloadTiles.size()) {
            var current = downloadTiles.values().iterator();
            if (desired.values().stream().allMatch(entry -> current.next().key.equals(entry.key()))) {
                return false;
            }
        }
        var next = new LinkedHashMap<String, DownloadTile>();
        for (var entry : desired.values()) {
            var tile = downloadTiles.get(entry.wallpaperId());
            if (tile == null || !tile.key.equals(entry.key())) {
                tile = new DownloadTile(entry);
            } else {
                tile.bind(entry);
            }
            next.put(entry.wallpaperId(), tile);
        }
        for (var tile : downloadTiles.values()) {
            if (next.get(tile.wallpaperId()) != tile) {
                tile.progress.stopAnimation();
                images.discardTile(tile.image);
            }
        }
        downloadTiles = next;
        downloadTileList = new ArrayList<>(next.values());
        attachLibraryRefsToLeadingTiles();
        return true;
    }

    private void attachLibraryRefsToLeadingTiles() {
        for (var tile : downloadTiles.values()) {
            tile.local = null;
        }
        if (downloadTiles.isEmpty()) {
            return;
        }
        for (var item : library) {
            var tile = downloadTiles.get(item.id);
            if (tile != null) {
                tile.local = item;
            }
        }
    }

    private void updateBoundTileOverlays() {
        if (grid == null) {
            return;
        }
        WallpaperBakeState standaloneBake = effectiveStandaloneBake();
        boolean[] unveiled = {false};
        grid.forEachBoundItem((itemIndex, view) -> {
            if (itemIndex < 0 || itemIndex >= visibleItems.size()) {
                return;
            }
            TileHolder holder = (TileHolder) view.getTag(R.id.tag_tile_holder);
            if (holder == null) {
                return;
            }
            WorkshopTasks.Downloaded item = visibleItems.get(itemIndex);
            WallpaperBakeState bake = standaloneBake != null && item.id.equals(standaloneBake.getSourceId())
                    ? standaloneBake : null;
            if (holder.bindOverlay(activeJobsById.get(item.id), bake)) {
                unveiled[0] = true;
            }
        });
        if (unveiled[0]) {
            schedulePreviews();
        }
    }

    private void updateDownloadCover(DownloadTile tile, boolean gridVisible) {
        ImageView image = tile.image;
        if (!gridVisible || !image.getLocalVisibleRect(visibleTile) || visibleTile.height() < dp(20)) {
            images.discardTile(image);
            if (gridVisible) {
                image.setImageDrawable(null);
            }
            return;
        }
        if (!images.needsPreview(image)) {
            return;
        }
        String previewUrl = tile.previewUrl();
        if (tile.local != null && (tile.local.previewFile != null || tile.local.packageFile != null)) {
            images.loadLocal(this, image, tile.local, 384, false, null);
        } else if (!previewUrl.isEmpty()) {
            images.loadTile(this, image, previewUrl, previewUrl, false, null);
        }
    }

    private final class DownloadTile {
        final FrameLayout frame;
        final ImageView image;
        final WorkshopTaskProgress progress = new WorkshopTaskProgress(DownloadedWallpapersActivity.this);
        String key;
        WorkshopTasks.Job job;
        WallpaperBakeState bake;
        WorkshopTasks.Downloaded local;

        DownloadTile(LeadingEntry entry) {
            frame = wallpaperTile(entry.title());
            image = (ImageView) frame.getTag();
            frame.addView(progress, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
            bind(entry);
            frame.setOnClickListener(view -> {
                if (this.job != null) {
                    if (WorkshopTasks.isLocalId(this.job.id)) {
                        openWorkshopTask(this.job);
                        return;
                    }
                    startActivity(new Intent(DownloadedWallpapersActivity.this,
                            DownloadedWallpaperDetailsActivity.class).putExtra("id", this.job.id)
                            .putExtra("title", this.job.title).putExtra("preview", this.job.preview));
                } else if (this.bake != null) {
                    String srcId = this.bake.getSourceId();
                    if (srcId.isEmpty() || WorkshopTasks.isLocalId(srcId)) {
                        openBakeTask();
                        return;
                    }
                    startActivity(new Intent(DownloadedWallpapersActivity.this,
                            DownloadedWallpaperDetailsActivity.class).putExtra("id", srcId)
                            .putExtra("title", this.bake.getTitle()));
                }
            });
        }

        void bind(LeadingEntry entry) {
            this.key = entry.key();
            this.job = entry.job();
            this.bake = entry.bake();
            setWallpaperTileTitle(frame, entry.title());
            frame.setContentDescription(entry.title());
            if (entry.job() != null) {
                progress.render(entry.job());
            } else if (entry.bake() != null) {
                progress.renderBake(entry.bake());
            }
        }

        String wallpaperId() {
            return job != null ? job.id : (bake != null ? bake.getSourceId() : "");
        }

        String previewUrl() {
            return job != null ? job.preview : "";
        }
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        startWatchersAsync();
        refresh();
    }

    @Override protected void onStop() {
        started = false;
        watcherGeneration++;
        for (var observer : observers) {
            observer.stopWatching();
        }
        observers.clear();
        main.removeCallbacks(rescan);
        super.onStop();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
        if (started) {
            refresh();
        }
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        int notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0);
        if (notifId > 0) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.cancel(notifId);
            }
            intent.removeExtra(EXTRA_NOTIFICATION_ID);
        }
        String applyId = intent.getStringExtra(EXTRA_APPLY_WALLPAPER_ID);
        String openId = intent.getStringExtra(EXTRA_OPEN_WALLPAPER_ID);
        intent.removeExtra(EXTRA_APPLY_WALLPAPER_ID);
        intent.removeExtra(EXTRA_OPEN_WALLPAPER_ID);
        if (applyId != null && !applyId.isEmpty()) {
            pendingApplyWallpaperId = applyId;
            pendingOpenWallpaperId = null;
            pendingDeepLinkVersion = ++scanRequestVersion;
        } else if (openId != null && !openId.isEmpty()) {
            pendingOpenWallpaperId = openId;
            pendingApplyWallpaperId = null;
            pendingDeepLinkVersion = ++scanRequestVersion;
        }
    }

    private void consumePendingDeepLink() {
        if (!resumed || isDestroyed() || isFinishing()) {
            return;
        }
        if (pendingApplyWallpaperId == null && pendingOpenWallpaperId == null) {
            return;
        }
        if (!loaded || completedScanVersion < pendingDeepLinkVersion) {
            return;
        }
        String targetId = pendingApplyWallpaperId != null ? pendingApplyWallpaperId : pendingOpenWallpaperId;
        boolean wantsApply = pendingApplyWallpaperId != null;
        pendingApplyWallpaperId = null;
        pendingOpenWallpaperId = null;
        WorkshopTasks.Downloaded match = findDownloadedById(targetId);
        if (match == null) {
            toast(AppLocale.tr("找不到该本机壁纸，可能已被删除", "Wallpaper not found on this device; it may have been deleted"));
            return;
        }
        dismissPreview();
        if (wantsApply && DownloadedWallpaperActions.canApplyAsWallpaper(this, match)) {
            applyPreview.launch(match);
        } else {
            showActions(match, null);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        boolean nextAnimated = MirageApplication.isAnimatedListPreviewsEnabled(this);
        if (nextAnimated != animatedListPreviews) {
            animatedListPreviews = nextAnimated;
            if (grid != null) {
                grid.forEachBoundItem((index, view) -> {
                    TileHolder holder = (TileHolder) view.getTag(R.id.tag_tile_holder);
                    if (holder == null) {
                        return;
                    }
                    if (holder.video != null) {
                        holder.video.hide();
                    }
                    images.discardTile(holder.image);
                    images.resetRetry(holder.image);
                    holder.image.setImageDrawable(null);
                });
            }
        }
        WallpaperGrid.Density currentDensity = WallpaperGrid.Density.load(this);
        if (densityToggle != null) {
            densityToggle.setSelectedIndex(currentDensity.ordinal());
        }
        if (grid != null) {
            grid.setDensity(currentDensity);
        }
        refreshActiveWallpaperId();
        images.resume();
        if (dialogAuthor != null) {
            dialogAuthor.resumeAvatar();
        }
        if (dialogPoster != null && dialogItem != null && images.needsPreview(dialogPoster)) {
            images.loadLocal(this, dialogPoster, dialogItem, 960, this::schedulePreviews);
        }
        schedulePreviews();
        consumePendingDeepLink();
        if (mpkgExportRequest != null) {
            scheduleRefresh();
        }
    }

    private void refreshActiveWallpaperId() {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        final Context appCtx = getApplicationContext();
        MirageExecutors.executeQuietly(worker, () -> {
            VideoWallpaperState st = VideoWallpaperState.load(appCtx);
            String activeId = (st.hasValidSource()
                    && VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx))
                    ? st.getWallpaperId() : "";
            runOnUiThread(() -> {
                if (isDestroyed()) {
                    return;
                }
                String prevActiveId = activeDesktopWallpaperId;
                if (activeId.equals(prevActiveId)) {
                    return;
                }
                activeDesktopWallpaperId = activeId;
                rebindBoundTileMeta();
                if (inspectorSlot != null && selectedInspectorId != null
                        && (selectedInspectorId.equals(prevActiveId) || selectedInspectorId.equals(activeId))) {
                    WorkshopTasks.Downloaded current = findDownloadedById(selectedInspectorId);
                    if (current != null) {
                        showActions(current, null);
                    }
                }
            });
        });
    }

    @Override boolean hasCustomBackHandler() {
        return multiSelectMode;
    }

    @Override boolean onCustomBackPressed() {
        if (multiSelectMode) {
            exitMultiSelect();
            return true;
        }
        return false;
    }

    @Override protected void onPause() {
        resumed = false;
        if (grid != null) {
            grid.cancelActiveDrag();
        }
        previewMotion.reset();
        images.pause();
        updatePreviews();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (actions != null) {
            actions.dismissSecondary();
        }
        dismissPreview();
        search.removeCallbacks(searchChanged);
        previewMotion.reset();
        grid.clearVirtualPool();
        worker.shutdownNow();
        wallpaperImportWorker.shutdownNow();
        images.close();
        super.onDestroy();
    }

    private void startWatchersAsync() {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        int token = ++watcherGeneration;
        Context appContext = getApplicationContext();
        MirageExecutors.executeQuietly(worker, () -> {
            String[] folders = {"content", "packages", "local"};
            List<File> dirs = new ArrayList<>(folders.length);
            File root = WorkshopTasks.root(appContext);
            for (String folder : folders) {
                File directory = new File(root, folder);
                if (!Files.isSymbolicLink(directory.toPath())
                        && (directory.isDirectory() || directory.mkdirs())) {
                    dirs.add(directory);
                }
            }
            runOnUiThread(() -> {
                if (!started || isDestroyed() || token != watcherGeneration) {
                    return;
                }
                for (File directory : dirs) {
                    var observer = new android.os.FileObserver(directory,
                            android.os.FileObserver.CREATE | android.os.FileObserver.DELETE
                                    | android.os.FileObserver.MOVED_FROM | android.os.FileObserver.MOVED_TO
                                    | android.os.FileObserver.CLOSE_WRITE) {
                        @Override public void onEvent(int event, String path) {
                            if (path != null && (WorkshopTasks.isLocalId(path)
                                    || path.matches("[0-9]{1,20}(\\.mpkg)?"))) {
                                main.post(DownloadedWallpapersActivity.this::scheduleRefresh);
                            }
                        }
                    };
                    observers.add(observer);
                    observer.startWatching();
                }
            });
        });
    }

    private void refresh() {
        if (!started) {
            return;
        }
        if (scanning) { refreshAgain = true; return; }
        scanning = true;
        refreshAgain = false;
        if (!loaded) {
            summary.setText(AppLocale.tr("正在读取本机文件…", "Scanning local library…"));
        }
        var request = mpkgExportRequest;
        if (isDestroyed() || worker.isShutdown()) {
            scanning = false;
            return;
        }
        final Context appCtx = getApplicationContext();
        final int scanVersion = scanRequestVersion;
        try {
            worker.execute(() -> {
                // Check task state before scanning so the package list includes any completed conversion.
                boolean conversionFinished = request != null
                        && WorkshopTasks.tasks(appCtx, WorkshopTasks.Queue.CONVERSION)
                        .stream().noneMatch(request::isPending);
                List<WorkshopTasks.Downloaded> scanned = WorkshopTasks.list(appCtx);
                List<WorkshopTasks.Downloaded> items = DownloadedLibraryOrder.applyOrder(
                        scanned, DownloadedLibraryOrder.load(appCtx));
                runOnUiThread(() -> {
                    scanning = false;
                    if (!started || isDestroyed()) {
                        return;
                    }
                    if (grid != null && grid.isDragging()) {
                        refreshAgain = true;
                        return;
                    }
                    boolean unchanged = loaded && sameLibrary(items);
                    library = items;
                    loaded = true;
                    if (scanVersion > completedScanVersion) {
                        completedScanVersion = scanVersion;
                    }
                    if (!unchanged) {
                        render();
                    }
                    consumePendingDeepLink();
                    if (conversionFinished && request == mpkgExportRequest) {
                        finishMpkgExport(items, request);
                    }
                    if (refreshAgain) {
                        refresh();
                    }
                });
            });
        } catch (RuntimeException rejected) {
            scanning = false;
        }
    }

    private boolean sameLibrary(List<WorkshopTasks.Downloaded> items) {
        if (items.size() != library.size()) {
            return false;
        }
        for (int i = 0; i < items.size(); i++) {
            if (!items.get(i).sameDisplayData(library.get(i))) {
                return false;
            }
        }
        return true;
    }

    private void render() { render(false); }

    private void render(boolean gridChanged) {
        if (grid != null && grid.isDragging()) {
            return;
        }
        String keyword = search.getText().trim().toLowerCase(Locale.ROOT);
        List<WorkshopTasks.Downloaded> visible = new ArrayList<>();
        Set<String> visibleIds = new HashSet<>();
        int localCount = 0;
        long total = 0;
        for (var item : library) {
            if (!WallpaperFilters.matches(item, selectedTypes, selectedRatings)) {
                continue;
            }
            if (!keyword.isEmpty() && !item.title.toLowerCase(Locale.ROOT).contains(keyword)
                    && !item.id.contains(keyword)) {
                continue;
            }
            localCount++;
            visible.add(item);
            visibleIds.add(item.id);
            total = Long.MAX_VALUE - total < item.size ? Long.MAX_VALUE : total + item.size;
        }
        String typeSummary = WallpaperFilters.formatSelectionSummary(selectedTypes, WallpaperFilters.typeLabels());
        String ratingSummary = WallpaperFilters.formatSelectionSummary(
                selectedRatings, WallpaperFilters.ratingLabels());
        String filterLabel = (typeSummary.isEmpty() ? "" : " · " + typeSummary)
                + (ratingSummary.isEmpty() ? "" : " · " + ratingSummary);
        summary.setText(getResources().getQuantityString(
                R.plurals.downloaded_summary,
                localCount,
                localCount,
                Formatter.formatFileSize(this, total),
                filterLabel));
        boolean leadingChanged = !gridChanged && reconcileLeadingTiles(
                computeDesiredLeadingEntries(visibleIds, effectiveStandaloneBake()));
        if (!leadingChanged) {
            attachLibraryRefsToLeadingTiles();
        }
        reconcileInspectorState();
        boolean itemsChanged = !matchesVisibleItems(visible);
        if (!gridChanged && !leadingChanged && !itemsChanged) {
            updateBoundTileOverlays();
            if (!downloadTiles.isEmpty()) {
                schedulePreviews();
            }
            return;
        }
        visibleItems = visible;
        if (multiSelectMode) {
            multiSelectedIds.retainAll(visibleIds);
            if (multiSelectedIds.isEmpty()) {
                exitMultiSelect();
            } else {
                syncMultiSelectState();
            }
        }
        boolean empty = downloadTiles.isEmpty() && visible.isEmpty();
        gridEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) {
            gridEmpty.setText(library.isEmpty()
                    ? AppLocale.tr("这里还没有本机壁纸", "No downloaded or imported wallpapers yet")
                    : AppLocale.tr("没有匹配的本机壁纸", "No matching local wallpapers"));
        }
        grid.notifyVirtualDataChanged();
        schedulePreviews();
    }

    private boolean matchesVisibleItems(List<WorkshopTasks.Downloaded> visible) {
        if (visibleItems.size() != visible.size()) {
            return false;
        }
        for (int i = 0; i < visibleItems.size(); i++) {
            WorkshopTasks.Downloaded item = visibleItems.get(i);
            if (item != visible.get(i) && !item.sameDisplayData(visible.get(i))) {
                return false;
            }
        }
        return true;
    }

    private void schedulePreviews() {
        previewMotion.schedule();
    }

    private void applySearch() {
        scroll.scrollTo(0, 0);
        if (loaded) {
            render();
        }
    }

    private void updatePreviews() {
        boolean gridVisible = resumed && preview == null;
        for (var tile : downloadTiles.values()) {
            updateDownloadCover(tile, gridVisible);
        }
        int start = 0, end = 0;
        if (grid.getWidth() > 0 && !visibleItems.isEmpty()) {
            int top = scroll.getScrollY() - rows.getTop() - grid.getTop();
            int rowHeight = grid.rowStride();
            int columns = grid.columns();
            if (rowHeight > 0 && columns > 0) {
                int leadingTiles = downloadTileList.size();
                int viewportHeight = Math.max(scroll.getHeight(), rowHeight * 3);
                int first = columns * (Math.max(0, top - rowHeight) / rowHeight) - leadingTiles;
                int last = columns * (
                        (Math.max(0, top + viewportHeight) + 2 * rowHeight - 1) / rowHeight) - leadingTiles;
                start = Math.min(visibleItems.size(), Math.max(0, first));
                end = Math.max(start, Math.min(visibleItems.size(), last));
            }
        }
        // Keep only tiles in [start, end) attached & bound in the virtualized grid.
        grid.updateVisibleWindow(start, end);
        boolean previewShown = preview != null
                || (dialogPoster != null && inspectorSlot != null && isRightInspectorVisible());
        boolean inspectorVideoActive = resumed && previewShown
                && dialogPreviewFrame != null && dialogPreviewFrame.hasVideo();
        if (!gridVisible) {
            for (int i = start; i < end; i++) {
                View tileView = grid.getBoundItemView(i);
                TileHolder holder = tileView == null ? null : (TileHolder) tileView.getTag(R.id.tag_tile_holder);
                if (holder == null) {
                    continue;
                }
                if (holder.video != null) {
                    holder.video.hide();
                }
                images.discardTile(holder.image);
            }
        } else {
            boolean settled = !previewMotion.scrolling() && !grid.isDragging();
            int remainingVideos = animatedListPreviews
                    ? PreviewMotion.maxConcurrentLocalVideos(this, inspectorVideoActive)
                    : 0;
            for (int i = start; i < end; i++) {
                View tileView = grid.getBoundItemView(i);
                TileHolder holder = tileView == null ? null : (TileHolder) tileView.getTag(R.id.tag_tile_holder);
                if (holder == null || holder.item == null) {
                    continue;
                }
                boolean hasOverlay = holder.hasOverlay();
                boolean visible = holder.image.getLocalVisibleRect(visibleTile) && visibleTile.height() >= dp(20);
                if (visible && images.needsPreview(holder.image)) {
                    images.loadLocal(
                            this, holder.image, holder.item, 384, animatedListPreviews, this::schedulePreviews);
                }
                if (!visible) {
                    images.cancel(holder.image);
                }
                boolean animated = holder.image
                        .getDrawable() instanceof android.graphics.drawable.AnimatedImageDrawable;
                boolean playable = animatedListPreviews && !hasOverlay && visible && settled
                        && visibleTile.height() >= holder.image.getHeight() / 2;
                boolean video = playable && remainingVideos > 0 && !animated && holder.video != null
                        && holder.video.available();
                if (video) {
                    holder.video.show();
                    remainingVideos--;
                } else if (animatedListPreviews && !hasOverlay && visible && !settled && holder.video != null) {
                    holder.video.pause();
                } else if (holder.video != null) {
                    holder.video.hide();
                }
                boolean play = playable && animated;
                WorkshopImages.setPlaying(holder.image, play);
            }
        }
        WorkshopImages.setPlaying(dialogPoster, resumed && previewShown
                && dialogPoster != null && dialogPoster.getLocalVisibleRect(visibleTile));
        if (dialogPreviewFrame != null) {
            dialogPreviewFrame.setVideoActive(resumed && previewShown);
        }
    }

    private void reconcileInspectorState() {
        if (selectedInspectorId != null) {
            WorkshopTasks.Downloaded match = findDownloadedById(selectedInspectorId);
            if (match == null) {
                clearInspector(true);
            } else if (inspectorSlot != null
                    && (inspectedItem == null || !inspectedItem.sameDisplayData(match))) {
                showActions(match, null, false);
            }
        } else if (pendingRestoreInspectorId != null && inspectorSlot != null) {
            WorkshopTasks.Downloaded match = findDownloadedById(pendingRestoreInspectorId);
            if (match != null) {
                pendingRestoreInspectorId = null;
                showActions(match, null, false);
            } else if (loaded) {
                pendingRestoreInspectorId = null;
            }
        }
    }

    private void setupDownloadedInspector() {
        WallpaperTileViews.InspectorShell shell = WallpaperTileViews.buildInspectorShell(
                this,
                AppLocale.tr("壁纸详情与操作", "Wallpaper Actions"),
                AppLocale.tr("收起操作栏", "Collapse actions pane"),
                AppLocale.tr("选择一张壁纸", "Select a wallpaper"),
                AppLocale.tr(
                        "点选左侧已下载壁纸，即可在此预览、设为桌面壁纸、烘焙或互传。",
                        "Tap any downloaded wallpaper to preview, apply, bake, or transfer right here."),
                () -> clearInspector(true));
        inspectorEmpty = shell.emptyState();
        inspectorSlot = new FrameLayout(this);
        inspectorSlot.setVisibility(View.GONE);
        shell.contentFrame().addView(inspectorSlot, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        setRightWorkspaceInspector(shell.root(), WindowLayout.INSPECTOR_WIDTH_DP);
    }

    private void releaseInlineInspectorResources() {
        if (preview != null) {
            return;
        }
        if (actions != null) {
            actions.releaseInspectorDetails();
        }
        if (dialogAuthor != null) {
            dialogAuthor.close();
            dialogAuthor = null;
        }
        if (dialogPreviewFrame != null) {
            dialogPreviewFrame.setVideoActive(false);
            dialogPreviewFrame = null;
        }
        if (dialogPoster != null) {
            WorkshopImages.setPlaying(dialogPoster, false);
            images.discardTile(dialogPoster);
            dialogPoster.setImageDrawable(null);
            dialogPoster = null;
        }
        dialogItem = null;
    }

    private void syncInspectorTileSelection() {
        if (grid == null) {
            return;
        }
        grid.forEachBoundItem((index, view) -> {
            if (view instanceof FrameLayout tile && tile.getTag(R.id.tag_tile_holder) instanceof TileHolder holder) {
                boolean selected = inspectorSlot != null && holder.item != null && holder.item.id != null
                        && holder.item.id.equals(selectedInspectorId);
                WallpaperTileViews.setTileSelected(this, tile, selected);
            }
        });
    }

    @Nullable
    private WorkshopTasks.Downloaded findDownloadedById(@Nullable String targetId) {
        if (targetId == null || targetId.isEmpty()) {
            return null;
        }
        for (WorkshopTasks.Downloaded item : library) {
            if (targetId.equals(item.id)) {
                return item;
            }
        }
        return null;
    }

    @Nullable
    private String bindDownloadedTileMeta(FrameLayout tile, WorkshopTasks.Downloaded item) {
        WallpaperTileViews.TileOrigin origin = item.baked
                ? WallpaperTileViews.TileOrigin.BAKED
                : item.local() ? WallpaperTileViews.TileOrigin.LOCAL : WallpaperTileViews.TileOrigin.NONE;
        String sizeMeta = item.size > 0 ? formatSize(item.size) : "";
        boolean activeDesktop = item.id != null && !item.id.isEmpty()
                && item.id.equals(activeDesktopWallpaperId);
        WallpaperTileViews.bindTileMeta(this, tile, item.type, item.rating, sizeMeta, origin, activeDesktop);
        if (origin == WallpaperTileViews.TileOrigin.BAKED) {
            return AppLocale.tr("已烘焙", "Baked");
        }
        if (origin == WallpaperTileViews.TileOrigin.LOCAL) {
            return AppLocale.tr("本地", "Local");
        }
        return null;
    }

    private void rebindBoundTileMeta() {
        if (grid == null) {
            return;
        }
        grid.forEachBoundItem((index, view) -> {
            if (view instanceof FrameLayout tile && tile.getTag(R.id.tag_tile_holder) instanceof TileHolder holder
                    && holder.item != null) {
                bindDownloadedTileMeta(tile, holder.item);
            }
        });
    }

    private void clearInspector(boolean hidePane) {
        releaseInlineInspectorResources();
        selectedInspectorId = null;
        inspectedItem = null;
        syncInspectorTileSelection();
        if (inspectorSlot != null) {
            inspectorSlot.removeAllViews();
            inspectorSlot.setVisibility(View.GONE);
        }
        if (inspectorEmpty != null) {
            inspectorEmpty.setVisibility(View.VISIBLE);
        }
        if (hidePane) {
            setRightInspectorVisible(false);
        }
        schedulePreviews();
    }

    private void showActions(WorkshopTasks.Downloaded item, ImageView tileImage) {
        showActions(item, tileImage, true);
    }

    private void showActions(WorkshopTasks.Downloaded item, ImageView tileImage, boolean animate) {
        if (actions == null) {
            return;
        }
        if (inspectorSlot != null) {
            boolean wasOpen = isRightInspectorVisible();
            boolean switched = inspectedItem == null || !item.id.equals(inspectedItem.id);
            releaseInlineInspectorResources();
            selectedInspectorId = item.id;
            inspectedItem = item;
            syncInspectorTileSelection();
            if (inspectorEmpty != null) {
                inspectorEmpty.setVisibility(View.GONE);
            }
            inspectorSlot.setVisibility(View.VISIBLE);
            setRightInspectorVisible(true, animate);
            actions.showItemActionsInInspector(item, tileImage, inspectorSlot);
            if (animate && wasOpen && switched) {
                MirageViewMotion.animateInspectorContentSwap(inspectorSlot);
            } else {
                inspectorSlot.animate().cancel();
                MirageViewMotion.cancelTranslationSpring(inspectorSlot);
                inspectorSlot.setAlpha(1f);
                inspectorSlot.setTranslationY(0f);
            }
            return;
        }
        actions.showItemActions(item, tileImage, preview);
    }

    private void onTileClicked(WorkshopTasks.Downloaded item, ImageView tileImage) {
        if (multiSelectMode) {
            toggleTileSelection(item.id);
            return;
        }
        showActions(item, tileImage);
    }

    private boolean onTileLongPressed(WorkshopTasks.Downloaded item, FrameLayout tileView) {
        if (item == null || item.id == null || grid == null || grid.isDragging() || grid.isDragSelecting()) {
            return false;
        }
        tileView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        int idx = indexOfVisibleItem(item.id);
        if (!multiSelectMode) {
            enterMultiSelect(item.id);
            if (idx >= 0) {
                grid.armDragForItem(idx);
            }
        } else {
            if (!multiSelectedIds.remove(item.id)) {
                multiSelectedIds.add(item.id);
            }
            syncMultiSelectState();
            if (idx >= 0) {
                grid.armDragSelectForItem(idx);
            }
        }
        return true;
    }

    private boolean isDownloadedItemSelectable(@Nullable WorkshopTasks.Downloaded item) {
        return item != null
                && item.id != null
                && !activeJobsById.containsKey(item.id)
                && bakeForId(item.id) == null;
    }

    private void beginDownloadedDragSelect(int anchorIndex, boolean toggleAnchor) {
        if (!multiSelectMode || anchorIndex < 0 || anchorIndex >= visibleItems.size()) {
            return;
        }
        WorkshopTasks.Downloaded anchor = visibleItems.get(anchorIndex);
        dragSelectBaselineIds.clear();
        dragSelectBaselineIds.addAll(multiSelectedIds);
        if (toggleAnchor) {
            dragSelectTargetChecked = !isDownloadedItemSelectable(anchor)
                    || !multiSelectedIds.contains(anchor.id);
            applyDownloadedDragSelectRange(anchorIndex, anchorIndex);
        } else {
            dragSelectTargetChecked = isDownloadedItemSelectable(anchor)
                    && multiSelectedIds.contains(anchor.id);
        }
    }

    private void applyDownloadedDragSelectRange(int anchorIndex, int currentIndex) {
        if (!multiSelectMode || visibleItems.isEmpty()) {
            return;
        }
        int lo = Math.max(0, Math.min(anchorIndex, currentIndex));
        int hi = Math.min(visibleItems.size() - 1, Math.max(anchorIndex, currentIndex));
        multiSelectedIds.clear();
        multiSelectedIds.addAll(dragSelectBaselineIds);
        for (int i = lo; i <= hi; i++) {
            WorkshopTasks.Downloaded item = visibleItems.get(i);
            if (!isDownloadedItemSelectable(item)) {
                continue;
            }
            if (dragSelectTargetChecked) {
                multiSelectedIds.add(item.id);
            } else {
                multiSelectedIds.remove(item.id);
            }
        }
        syncMultiSelectState();
    }

    private int indexOfVisibleItem(@Nullable String id) {
        if (id == null || id.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < visibleItems.size(); i++) {
            if (id.equals(visibleItems.get(i).id)) {
                return i;
            }
        }
        return -1;
    }

    private void enterMultiSelect(String initialItemId) {
        multiSelectMode = true;
        multiSelectedIds.clear();
        if (initialItemId != null && !initialItemId.isEmpty()) {
            multiSelectedIds.add(initialItemId);
        }
        if (grid != null) {
            grid.setMultiSelectGestureActive(true);
        }
        setBatchActionBarVisible(true);
        updateBackCallbackEnabled();
        syncMultiSelectState();
    }

    private void exitMultiSelect() {
        if (!multiSelectMode) {
            return;
        }
        multiSelectMode = false;
        multiSelectedIds.clear();
        dragSelectBaselineIds.clear();
        if (grid != null) {
            grid.setMultiSelectGestureActive(false);
        }
        setBatchActionBarVisible(false);
        updateBackCallbackEnabled();
        syncMultiSelectState();
    }

    private void toggleTileSelection(String itemId) {
        if (itemId == null) {
            return;
        }
        if (!multiSelectedIds.remove(itemId)) {
            multiSelectedIds.add(itemId);
        }
        if (multiSelectedIds.isEmpty()) {
            exitMultiSelect();
            return;
        }
        syncMultiSelectState();
    }

    private void toggleSelectAllDownloaded() {
        if (!multiSelectMode || visibleItems.isEmpty()) {
            return;
        }
        int selectableCount = 0;
        for (WorkshopTasks.Downloaded item : visibleItems) {
            if (!activeJobsById.containsKey(item.id) && bakeForId(item.id) == null) {
                selectableCount++;
            }
        }
        if (selectableCount > 0 && multiSelectedIds.size() >= selectableCount) {
            multiSelectedIds.clear();
        } else {
            multiSelectedIds.clear();
            for (WorkshopTasks.Downloaded item : visibleItems) {
                if (!activeJobsById.containsKey(item.id) && bakeForId(item.id) == null) {
                    multiSelectedIds.add(item.id);
                }
            }
        }
        syncMultiSelectState();
    }

    private List<WorkshopTasks.Downloaded> collectSelectedVisibleItems() {
        List<WorkshopTasks.Downloaded> selected = new ArrayList<>(multiSelectedIds.size());
        for (WorkshopTasks.Downloaded item : visibleItems) {
            if (multiSelectedIds.contains(item.id)) {
                selected.add(item);
            }
        }
        return selected;
    }

    private void syncMultiSelectState() {
        if (grid != null) {
            grid.forEachBoundItem((index, view) -> {
                if (!(view instanceof FrameLayout tile)
                        || !(tile.getTag(R.id.tag_tile_holder) instanceof TileHolder holder)
                        || holder.item == null) {
                    return;
                }
                if (multiSelectMode) {
                    WallpaperTileViews.setTileMultiSelectState(
                            this, tile, true, multiSelectedIds.contains(holder.item.id));
                } else {
                    WallpaperTileViews.setTileMultiSelectState(this, tile, false, false);
                    WallpaperTileViews.setTileSelected(
                            this, tile,
                            inspectorSlot != null && holder.item.id != null
                                    && holder.item.id.equals(selectedInspectorId));
                }
            });
        }
        if (multiSelectMode && batchActionBar != null) {
            List<WorkshopTasks.Downloaded> selected = collectSelectedVisibleItems();
            int selectedCount = selected.size();
            int selectableTotal = 0;
            for (WorkshopTasks.Downloaded item : visibleItems) {
                if (!activeJobsById.containsKey(item.id) && bakeForId(item.id) == null) {
                    selectableTotal++;
                }
            }
            int convertCount = 0;
            int sendCount = 0;
            int bakeCount = 0;
            for (WorkshopTasks.Downloaded item : selected) {
                if (DownloadedWallpaperActions.canBatchConvert(item)) {
                    convertCount++;
                }
                if (DownloadedWallpaperActions.canBatchSend(item)) {
                    sendCount++;
                }
                if (DownloadedWallpaperActions.canBatchBake(this, item)) {
                    bakeCount++;
                }
            }
            String hint = AppLocale.tr(
                    "横滑或长按拖动批量连选；退出多选后长按拖动排序",
                    "Swipe or hold-drag to multi-select; long-press drag outside selection to reorder");
            List<BatchActionItem> barActions = List.of(
                    new BatchActionItem(
                            BATCH_ACTION_CONVERT,
                            convertCount > 0
                                    ? AppLocale.trf("转换 (%d)", "Convert (%d)", convertCount)
                                    : AppLocale.tr("转换", "Convert"),
                            false,
                            convertCount > 0),
                    new BatchActionItem(
                            BATCH_ACTION_SEND,
                            sendCount > 0
                                    ? AppLocale.trf("发送 (%d)", "Send (%d)", sendCount)
                                    : AppLocale.tr("发送", "Send"),
                            true,
                            sendCount > 0),
                    new BatchActionItem(
                            BATCH_ACTION_BAKE,
                            bakeCount > 0
                                    ? AppLocale.trf("烘焙 (%d)", "Bake (%d)", bakeCount)
                                    : AppLocale.tr("烘焙", "Bake"),
                            false,
                            bakeCount > 0));
            batchActionBar.render(new BatchActionBarState(
                    selectedCount,
                    selectableTotal > 0 && selectedCount >= selectableTotal,
                    hint,
                    barActions));
        }
    }

    private void handleBatchAction(String actionId) {
        List<WorkshopTasks.Downloaded> selected = collectSelectedVisibleItems();
        if (selected.isEmpty()) {
            return;
        }
        switch (actionId) {
            case BATCH_ACTION_CONVERT -> executeBatchConvert(selected);
            case BATCH_ACTION_SEND -> executeBatchSend(selected);
            case BATCH_ACTION_BAKE -> executeBatchBake(selected);
            default -> {
                // Unknown batch action ignored safely.
            }
        }
    }

    private void executeBatchConvert(List<WorkshopTasks.Downloaded> selected) {
        List<WorkshopTasks.Downloaded> eligible = new ArrayList<>(selected.size());
        for (WorkshopTasks.Downloaded item : selected) {
            if (DownloadedWallpaperActions.canBatchConvert(item)) {
                eligible.add(item);
            }
        }
        int skippedUnsupported = selected.size() - eligible.size();
        if (eligible.isEmpty()) {
            toast(AppLocale.tr("所选壁纸不支持转换为 MPKG", "Selected wallpapers cannot be converted to MPKG"));
            return;
        }
        promptAndEnqueueBatchConversion(eligible, skippedUnsupported, null);
    }

    private void executeBatchSend(List<WorkshopTasks.Downloaded> selected) {
        if (actions == null) {
            return;
        }
        actions.showBatchSendPicker(
                selected,
                this::executeBatchConvertForOfficialSend,
                this::exitMultiSelect);
    }

    private void executeBatchConvertForOfficialSend(
            List<WorkshopTasks.Downloaded> items, String targetDeviceId) {
        if (items == null || items.isEmpty()) {
            return;
        }
        promptAndEnqueueBatchConversion(items, 0, targetDeviceId);
    }

    private void promptAndEnqueueBatchConversion(
            List<WorkshopTasks.Downloaded> items,
            int skippedUnsupported,
            @Nullable String targetDeviceId) {
        boolean hasScene = false;
        boolean hasWeb = false;
        for (WorkshopTasks.Downloaded item : items) {
            if (SceneConfig.TYPE_SCENE.equalsIgnoreCase(item.type)) {
                hasScene = true;
            } else if (SceneConfig.TYPE_WEB.equalsIgnoreCase(item.type)) {
                hasWeb = true;
            }
        }
        final boolean forOfficialSend = targetDeviceId != null && !targetDeviceId.isEmpty();
        final boolean needSceneOptions = hasScene;
        final boolean needWebOptions = hasWeb;
        Runnable proceed = () -> {
            if (needSceneOptions) {
                String sceneAction = forOfficialSend
                        ? AppLocale.trf("转换并发送 (%d 项)", "Convert & Send (%d)", items.size())
                        : AppLocale.trf("批量转换 (%d 项)", "Batch Convert (%d)", items.size());
                SceneExportDialog.show(
                        this,
                        sceneAction,
                        SceneProfileDetector.Hint.NONE,
                        options -> enqueueBatchConversionJobs(items, skippedUnsupported, options, targetDeviceId));
            } else if (needWebOptions) {
                String webTitle = forOfficialSend
                        ? AppLocale.trf("烘焙并发送到官方 App (%d 项)", "Bake & Send (%d)", items.size())
                        : AppLocale.trf("批量转换网页壁纸 (%d 项)", "Batch Convert Web (%d)", items.size());
                String webHint = forOfficialSend
                        ? AppLocale.tr(
                                "官方 App 不支持直接运行网页壁纸，将按统一参数离线烘焙并打包 MPKG 后自动发送。",
                                "Web wallpapers will be baked with unified settings, packed as MPKG, "
                                        + "and sent automatically.")
                        : AppLocale.tr(
                                "将使用统一参数离线烘焙网页壁纸并打包为 MPKG。",
                                "Unified settings will bake web wallpapers and package them as MPKG.");
                String webSubmit = forOfficialSend
                        ? AppLocale.trf("烘焙并发送 (%d)", "Bake & Send (%d)", items.size())
                        : AppLocale.trf("加入转换队列 (%d)", "Queue Convert (%d)", items.size());
                WallpaperBakeDialog.showForBatchWebMpkg(
                        this,
                        webTitle,
                        webHint,
                        webSubmit,
                        options -> enqueueBatchConversionJobs(items, skippedUnsupported, options, targetDeviceId));
            } else {
                enqueueBatchConversionJobs(items, skippedUnsupported, SceneExportOptions.DEFAULT, targetDeviceId);
            }
        };
        if (needWebOptions) {
            WebWallpaperTrust.confirmBatchIfNeeded(this, items, proceed);
        } else {
            proceed.run();
        }
    }

    private void enqueueBatchConversionJobs(
            List<WorkshopTasks.Downloaded> items,
            int skippedUnsupported,
            SceneExportOptions chosenOptions,
            @Nullable String officialTargetDeviceId) {
        SceneExportOptions sceneOpts = chosenOptions != null ? chosenOptions : SceneExportOptions.DEFAULT;
        SceneExportOptions webFallbackOpts = sceneOpts.bakeVideo()
                ? sceneOpts
                : WallpaperBakeDialog.toMpkgExportOptions(BakeDialogPrefs.load(this));
        boolean forOfficialSend = officialTargetDeviceId != null && !officialTargetDeviceId.isEmpty();
        int added = 0;
        int skippedQueued = 0;
        for (WorkshopTasks.Downloaded item : items) {
            WorkshopTasks.Job job = new WorkshopTasks.Job();
            job.id = item.id;
            job.title = item.title;
            job.localConversion = true;
            if (forOfficialSend) {
                job.officialSendTarget = officialTargetDeviceId;
                job.deleteMpkgAfterSend = true;
            }
            if (SceneConfig.TYPE_SCENE.equalsIgnoreCase(item.type)) {
                job.sceneOptions = sceneOpts;
            } else if (SceneConfig.TYPE_WEB.equalsIgnoreCase(item.type)) {
                job.sceneOptions = webFallbackOpts;
            }
            try {
                if (WorkshopTasks.enqueue(this, job)) {
                    added++;
                } else {
                    skippedQueued++;
                }
            } catch (RuntimeException error) {
                skippedQueued++;
            }
        }
        if (added > 0) {
            startWorkshopQueue(WorkshopTasks.Queue.CONVERSION);
            scheduleRefresh();
        }
        exitMultiSelect();
        int totalSkipped = skippedUnsupported + skippedQueued;
        if (forOfficialSend) {
            if (added > 0 && totalSkipped > 0) {
                toast(AppLocale.trf(
                        "已将 %d 项加入转换发送队列（跳过 %d 项）",
                        "Queued %d to convert & send (%d skipped)",
                        added, totalSkipped));
            } else if (added > 0) {
                toast(AppLocale.trf(
                        "已将 %d 项加入转换队列，完成后将自动发送",
                        "Queued %d to convert; will send automatically when ready",
                        added));
            } else {
                toast(AppLocale.tr("所选壁纸已在转换队列中", "Selected wallpapers are already in the conversion queue"));
            }
            return;
        }
        if (added > 0 && totalSkipped > 0) {
            toast(AppLocale.trf(
                    "已加入转换队列 %d 项（跳过 %d 项不支持或已在队列）",
                    "Added %d to conversion queue (%d skipped)",
                    added, totalSkipped));
        } else if (added > 0) {
            toast(AppLocale.trf("已加入转换队列 %d 项", "Added %d to conversion queue", added));
        } else {
            toast(AppLocale.tr("所选壁纸已在转换队列中", "Selected wallpapers are already in the conversion queue"));
        }
    }

    private void executeBatchBake(List<WorkshopTasks.Downloaded> selected) {
        List<WorkshopTasks.Downloaded> eligible = new ArrayList<>(selected.size());
        boolean hasWeb = false;
        for (WorkshopTasks.Downloaded item : selected) {
            if (DownloadedWallpaperActions.canBatchBake(this, item)) {
                eligible.add(item);
                if (SceneConfig.TYPE_WEB.equalsIgnoreCase(item.type)) {
                    hasWeb = true;
                }
            }
        }
        int skippedUnsupported = selected.size() - eligible.size();
        if (eligible.isEmpty()) {
            toast(AppLocale.tr("所选壁纸不支持烘焙", "Selected wallpapers do not support baking"));
            return;
        }
        Runnable openDialog = () -> WallpaperBakeDialog.showForBatch(
                this,
                eligible.size(),
                selection -> enqueueBatchBakeSelection(eligible, skippedUnsupported, selection));
        if (hasWeb) {
            WebWallpaperTrust.confirmBatchIfNeeded(this, eligible, openDialog);
        } else {
            openDialog.run();
        }
    }

    private void enqueueBatchBakeSelection(
            List<WorkshopTasks.Downloaded> items,
            int skippedUnsupported,
            BakeDialogPrefs.Selection selection) {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        exitMultiSelect();
        final Context appCtx = getApplicationContext();
        MirageExecutors.executeQuietly(worker, () -> {
            List<WallpaperBakeConfig> configs = new ArrayList<>(items.size());
            int unresolved = 0;
            for (WorkshopTasks.Downloaded item : items) {
                MirageSceneEntry.Target target = MirageSceneEntry.resolve(appCtx, item.id);
                if (target == null || target.file() == null) {
                    unresolved++;
                    continue;
                }
                configs.add(WallpaperBakeDialog.buildConfigFromSelection(item, target, selection));
            }
            final int unresolvedCount = unresolved;
            runOnUiThread(() -> {
                if (isDestroyed()) {
                    return;
                }
                int added = 0;
                int duplicateOrFailed = 0;
                for (WallpaperBakeConfig cfg : configs) {
                    WorkshopService.EnqueueResult res = WorkshopService.enqueueBake(this, cfg, false);
                    if (res == WorkshopService.EnqueueResult.STARTED
                            || res == WorkshopService.EnqueueResult.QUEUED) {
                        added++;
                    } else {
                        duplicateOrFailed++;
                    }
                }
                if (added > 0) {
                    onWorkshopJobChanged(null);
                }
                int totalSkipped = skippedUnsupported + unresolvedCount + duplicateOrFailed;
                if (added > 0 && totalSkipped > 0) {
                    toast(AppLocale.trf(
                            "已加入烘焙队列 %d 项（跳过 %d 项不支持或已在队列）",
                            "Added %d to bake queue (%d skipped)",
                            added, totalSkipped));
                } else if (added > 0) {
                    toast(AppLocale.trf("已加入烘焙队列 %d 项", "Added %d to bake queue", added));
                } else {
                    toast(AppLocale.tr("所选壁纸已在烘焙队列中或无法烘焙", "Selected wallpapers are already queued or unbakeable"));
                }
            });
        });
    }

    private void dismissPreview() {
        if (preview != null) {
            preview.dismiss();
        } else if (inspectorSlot != null) {
            clearInspector(true);
        }
    }

    private void showVideoImportSources() {
        if (actions != null) {
            actions.showVideoImportSources();
        }
    }

    private void chooseAlbumVideo() {
        try {
            if (!ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)) {
                try {
                    pickLegacyAlbumVideo.launch(new Intent(Intent.ACTION_PICK).setType("video/*"));
                    return;
                } catch (ActivityNotFoundException ignored) {
                    // AndroidX can fall back to the system file picker when no gallery is installed.
                }
            }
            pickAlbumVideo.launch(new PickVisualMediaRequest.Builder()
                    .setMediaType(ActivityResultContracts.PickVisualMedia.VideoOnly.INSTANCE)
                    .setDefaultTab(ActivityResultContracts.PickVisualMedia.DefaultTab.AlbumsTab.INSTANCE)
                    .build());
        } catch (ActivityNotFoundException error) {
            toast(AppLocale.tr("无法打开系统相册", "Unable to open system gallery"));
        }
    }

    private void chooseVideoFile() {
        try { pickVideoFile.launch(new String[]{"video/*"}); }
        catch (ActivityNotFoundException error) {
            toast(AppLocale.tr("无法打开系统文件选择器", "Unable to open system file picker"));
        }
    }

    private void chooseWallpaperArchive() {
        try {
            pickWallpaperArchive.launch(new String[]{
                    "application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*"
            });
        } catch (ActivityNotFoundException error) {
            toast(AppLocale.tr("无法打开系统文件选择器", "Unable to open system file picker"));
        }
    }

    private void openWallpaperArchiveImport(Uri archive) {
        if (archive == null) {
            return;
        }
        if (!android.content.ContentResolver.SCHEME_CONTENT.equals(archive.getScheme())) {
            toast(AppLocale.tr(
                    "无法读取所选文件，请重新选择", "Unable to read selected file; choose again"));
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(archive, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
            // Ignored: the provider may only grant a temporary read permission.
        }
        if (!wallpaperImporting.compareAndSet(false, true)) {
            toast(AppLocale.tr("正在导入壁纸，请稍候", "Importing a wallpaper; please wait"));
            return;
        }
        final Context appCtx = getApplicationContext();
        toast(AppLocale.tr("正在导入壁纸…", "Importing wallpaper…"));
        MirageExecutors.executeQuietly(wallpaperImportWorker, () -> {
            String message = AppLocale.tr("导入失败", "Import failed");
            boolean succeeded = false;
            try {
                WallpaperIngestor.Result result = LocalWallpaperImport.importArchive(appCtx, archive);
                message = AppLocale.trf("已导入壁纸：%s", "Imported wallpaper: %s", result.title());
                succeeded = true;
            } catch (Exception error) {
                Log.w("MirageLocalImport", "Wallpaper import failed", error);
                String detail = error.getMessage();
                if (detail != null && !detail.isBlank()) {
                    message = AppLocale.trf("导入失败：%s", "Import failed: %s", detail);
                }
            } finally {
                wallpaperImporting.set(false);
            }
            final boolean imported = succeeded;
            final String resultMessage = message;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) {
                    return;
                }
                toast(resultMessage);
                if (imported) {
                    scheduleRefresh();
                }
            });
        });
    }

    private void openVideoImport(Uri video, boolean fromPhotoPicker) {
        if (video == null) {
            return;
        }
        if (!android.content.ContentResolver.SCHEME_CONTENT.equals(video.getScheme())) {
            toast(AppLocale.tr("无法读取所选视频，请重新选择", "Unable to read selected video; please choose again"));
            return;
        }
        startActivity(new Intent(this, LocalVideoImportActivity.class).setData(video)
                .putExtra(LocalVideoImportActivity.EXTRA_PHOTO_PICKER, fromPhotoPicker)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    private void setMpkgExportRequest(MpkgExportRequest request, boolean promptBeforeSave) {
        mpkgExportRequest = request;
        mpkgExportPromptBeforeSave = request != null && promptBeforeSave;
        SharedPreferences prefs = getSharedPreferences(PREFS_MPKG_EXPORT, MODE_PRIVATE);
        if (request == null) {
            prefs.edit().clear().apply();
        } else {
            prefs.edit()
                    .putString("id", request.id())
                    .putString("taskKey", request.taskKey())
                    .putLong("createdAt", System.currentTimeMillis())
                    .apply();
        }
    }

    private void restorePersistedMpkgExportRequest() {
        SharedPreferences prefs = getSharedPreferences(PREFS_MPKG_EXPORT, MODE_PRIVATE);
        String exportId = prefs.getString("id", null);
        String taskKey = prefs.getString("taskKey", null);
        long createdAt = prefs.getLong("createdAt", 0L);
        if (exportId == null || exportId.isEmpty() || taskKey == null || taskKey.isEmpty()) {
            return;
        }
        if (createdAt <= 0L || Math.abs(System.currentTimeMillis() - createdAt) > MPKG_EXPORT_TTL_MS) {
            prefs.edit().clear().apply();
            return;
        }
        mpkgExportRequest = new MpkgExportRequest(exportId, taskKey);
        // Prompt cleanly rather than unexpectedly jumping into the system file picker after a cold restart.
        mpkgExportPromptBeforeSave = true;
    }

    private void finishMpkgExport(List<WorkshopTasks.Downloaded> items, MpkgExportRequest request) {
        if (!resumed || preview != null || model.isExporting() || pendingExportId != null) {
            mpkgExportPromptBeforeSave = true;
            return;
        }
        boolean promptBeforeSave = mpkgExportPromptBeforeSave;
        setMpkgExportRequest(null, false);
        for (var item : items) {
            if (request.id().equals(item.id) && item.readyToSend()) {
                if (promptBeforeSave && actions != null) {
                    actions.showDeferredMpkgExportPrompt(
                            item, () -> chooseExportDestination(item, WallpaperExport.Format.MPKG));
                } else {
                    chooseExportDestination(item, WallpaperExport.Format.MPKG);
                }
                return;
            }
        }
        toast(AppLocale.tr("未生成 MPKG，无法导出", "MPKG was not generated; export skipped"));
    }

    private void chooseExportDestination(WorkshopTasks.Downloaded item, WallpaperExport.Format format) {
        if (format == WallpaperExport.Format.MPKG && mpkgExportRequest != null
                && mpkgExportRequest.id().equals(item.id)) {
            setMpkgExportRequest(null, false);
        }
        pendingExportId = item.id;
        ActivityResultLauncher<String> launcher = format == WallpaperExport.Format.ORIGINAL ? createZip : createMpkg;
        try {
            launcher.launch(format.fileName(item));
        } catch (ActivityNotFoundException error) {
            pendingExportId = null;
            toast(AppLocale.tr("无法打开系统文件选择器", "Unable to open system file picker"));
        }
    }

    private void onExportDestination(Uri destination, WallpaperExport.Format format) {
        String id = pendingExportId;
        pendingExportId = null;
        String success = format == WallpaperExport.Format.ORIGINAL
                ? AppLocale.tr("原壁纸 ZIP 已导出", "Original wallpaper ZIP exported")
                : AppLocale.tr("MPKG 已导出", "MPKG exported");
        String progress = format == WallpaperExport.Format.ORIGINAL
                ? AppLocale.tr("正在导出原壁纸…", "Exporting original wallpaper…")
                : AppLocale.tr("正在导出 MPKG…", "Exporting MPKG…");
        if (destination != null && id != null) {
            runExport(
                    progress, success,
                    AppLocale.tr("导出壁纸失败，请检查保存位置和剩余空间", "Export failed; check the destination and free storage"),
                    context -> WallpaperExport.writeDocument(context, id, destination, format));
        } else if (mpkgExportRequest != null) {
            scheduleRefresh();
        }
    }

    private void runExport(String progress, String success, String failure, ExportAction action) {
        if (model.isExporting() || pendingExportId != null || isDestroyed()) {
            return;
        }
        if (model.startExport(getApplicationContext(), success, failure, action)) {
            toast(progress);
        }
    }

    private void convertForOfficialSend(WorkshopTasks.Downloaded item, String targetDeviceId) {
        WorkshopTasks.Job job = new WorkshopTasks.Job();
        job.id = item.id;
        job.title = item.title;
        job.localConversion = true;
        job.officialSendTarget = targetDeviceId != null ? targetDeviceId : "";
        job.deleteMpkgAfterSend = true;
        if ("scene".equals(item.type)) {
            SceneExportDialog.showForItem(
                    this,
                    item,
                    AppLocale.tr("转换并发送", "Convert & Send"),
                    options -> {
                        job.sceneOptions = options;
                        startConversionForOfficialSend(job);
                    });
        } else if ("web".equals(item.type)) {
            WallpaperBakeDialog.showForWebMpkg(
                    this,
                    item,
                    AppLocale.tr("烘焙并发送到官方 App", "Bake & Send to Official App"),
                    AppLocale.tr(
                            "官方 Wallpaper Engine 不支持直接运行网页壁纸，将先离线烘焙为视频并打包为 MPKG 自动发送，发送完成后自动销毁临时文件。",
                            "The official Wallpaper Engine app does not run Web wallpapers directly. "
                                    + "This will bake it to video, pack as MPKG, send automatically, "
                                    + "and clean up temporary files afterwards."),
                    AppLocale.tr("烘焙并发送", "Bake & Send"),
                    options -> {
                        job.sceneOptions = options;
                        startConversionForOfficialSend(job);
                    });
        } else {
            startConversionForOfficialSend(job);
        }
    }

    private void startConversionForOfficialSend(WorkshopTasks.Job job) {
        dismissPreview();
        startWorkshopJob(job);
        if (job.queued()) {
            toast(AppLocale.tr(
                    "正在转换 MPKG，完成后将自动发送",
                    "Converting to MPKG; will send automatically when ready"));
            scheduleRefresh();
        }
    }

    private void convert(WorkshopTasks.Downloaded item, boolean exportAfterConversion) {
        if (exportAfterConversion && mpkgExportRequest != null) {
            toast(AppLocale.tr("已有壁纸正在转换并等待导出", "A wallpaper conversion queued for export is already running"));
            return;
        }
        if (!exportAfterConversion && !"web".equals(item.type)) {
            dismissPreview();
        }
        WorkshopTasks.Job job = new WorkshopTasks.Job();
        job.id = item.id;
        job.title = item.title;
        job.localConversion = true;
        if ("scene".equals(item.type)) {
            String action = exportAfterConversion
                    ? AppLocale.tr("转换并导出", "Convert & Export")
                    : item.readyToSend() ? AppLocale.tr("重新转换", "Re-convert") : AppLocale.tr("开始转换", "Convert");
            SceneExportDialog.showForItem(this, item, action, options -> {
                job.sceneOptions = options;
                startConversionJob(item, job, exportAfterConversion);
            });
        } else if ("web".equals(item.type)) {
            String action = exportAfterConversion
                    ? AppLocale.tr("烘焙并导出", "Bake & Export")
                    : item.readyToSend()
                            ? AppLocale.tr("重新烘焙转换", "Re-bake MPKG")
                            : AppLocale.tr("烘焙为 MPKG", "Bake to MPKG");
            WallpaperBakeDialog.showForWebMpkg(
                    this,
                    item,
                    AppLocale.tr("烘焙网页壁纸为 MPKG", "Bake Web Wallpaper to MPKG"),
                    AppLocale.tr(
                            "将网页壁纸离线烘焙为视频并打包为 MPKG 文件。",
                            "Bake the web wallpaper offline to video and package it as an MPKG file."),
                    action,
                    options -> {
                        dismissPreview();
                        job.sceneOptions = options;
                        startConversionJob(item, job, exportAfterConversion);
                    });
        } else {
            startConversionJob(item, job, exportAfterConversion);
        }
    }

    private void startConversionJob(
            WorkshopTasks.Downloaded item, WorkshopTasks.Job job, boolean exportAfterConversion) {
        if (exportAfterConversion) {
            dismissPreview();
        }
        startWorkshopJob(job);
        if (exportAfterConversion && job.queued()) {
            setMpkgExportRequest(new MpkgExportRequest(item.id, job.progressKey()), false);
            toast(AppLocale.tr(
                    "转换完成后可选择 MPKG 保存位置", "You can choose where to save the MPKG after conversion finishes"));
            scheduleRefresh();
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putIntArray("types", selectedTypes);
        state.putIntArray("ratings", selectedRatings);
        state.putString("search", search.getText());
        state.putBoolean("searchVisible", isSearchPanelOpen());
        state.putString("pendingExportId", pendingExportId);
        state.putString("selectedInspectorId", selectedInspectorId);
        state.putLong("lastHandledEventSeq", lastHandledEventSeq);
        if (mpkgExportRequest != null) {
            state.putString("mpkgExportId", mpkgExportRequest.id());
            state.putString("mpkgExportTask", mpkgExportRequest.taskKey());
            state.putBoolean("mpkgExportPrompt", mpkgExportPromptBeforeSave);
        }
    }
}
