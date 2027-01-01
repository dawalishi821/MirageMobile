package cn.mirage.mobilehelper;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.format.DateUtils;
import android.text.format.Formatter;

import androidx.annotation.Nullable;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;

import cn.mirage.mobilehelper.WorkshopTasks.CancelResult;
import cn.mirage.mobilehelper.WorkshopTasks.Queue;
import cn.mirage.mobilehelper.protocol.Outbox;
import cn.mirage.scene.WallpaperBakeLauncher;
import cn.mirage.scene.WallpaperBakeState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/** Unified Miuix task queue screen for transfers, downloads, MPKG conversions, and video baking. */
public final class DownloadProgressActivity extends SimpleScreen {
    static final String EXTRA_FOCUS_BAKE = "focusBake";
    static final String EXTRA_FOCUS_TRANSFER = "focusTransfer";

    private static final String OFFICIAL_PACKAGE = "io.wallpaperengine.weclient";
    private static final long CONFIRM_CANCEL_MIN_DURATION_MS = 60_000L;
    private static final int CONFIRM_CANCEL_MIN_PERCENT = 10;

    private static final String ACTION_PAUSE = "pause";
    private static final String ACTION_RESUME = "resume";
    private static final String ACTION_START = "start";
    private static final String ACTION_SKIP = "skip";
    private static final String ACTION_WATCH = "watch";
    private static final String ACTION_CANCEL = "cancel";
    private static final String ACTION_RETRY = "retry";
    private static final String ACTION_REMOVE = "remove";
    private static final String ACTION_PRIORITIZE = "prioritize";
    private static final String ACTION_OPEN_OFFICIAL = "open_official";

    private record CancelEvent(long seq, WorkshopTasks.Job job, CancelResult result) {}

    /** Preserves in-flight cancellation state and background cleanup across configuration changes. */
    public static final class ProgressModel extends ViewModel {
        final Set<String> cancellingKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
        final MutableLiveData<Long> eventSignal = new MutableLiveData<>();
        private final ArrayDeque<CancelEvent> pendingEvents = new ArrayDeque<>();
        private final ExecutorService cleanupWorker =
                MirageExecutors.singleDaemonExecutor("mirage-workshop-cleanup");
        private final AtomicBoolean clearingFailed = new AtomicBoolean();
        private long nextSeq = 0L;

        boolean isClearingFailed() {
            return clearingFailed.get();
        }

        boolean clearFailed(Context appContext, @Nullable Queue targetQueue) {
            if (!clearingFailed.compareAndSet(false, true)) {
                return false;
            }
            try {
                MainProcessIdleExit.executeTracked(cleanupWorker, () -> {
                    boolean failed = false;
                    try {
                        failed = !WorkshopTasks.clearFailed(appContext, targetQueue);
                    } catch (RuntimeException error) {
                        android.util.Log.w("WorkshopTasks", "Failed to clear failed tasks", error);
                        failed = true;
                    } finally {
                        clearingFailed.set(false);
                    }
                    postEvent(null, failed ? CancelResult.WRITE_FAILED : CancelResult.REMOVED);
                });
                return true;
            } catch (RuntimeException rejected) {
                clearingFailed.set(false);
                return false;
            }
        }

        boolean cancelStopped(Context appContext, WorkshopTasks.Job job) {
            String targetKey = job.progressKey();
            if (!cancellingKeys.add(targetKey)) {
                return false;
            }
            try {
                MainProcessIdleExit.executeTracked(cleanupWorker, () -> {
                    CancelResult result;
                    try {
                        result = job.cleanupPending
                                ? WorkshopTasks.retryCleanup(appContext, job.queue(), targetKey)
                                : WorkshopTasks.cancelInactive(appContext, job.queue(), targetKey);
                    } catch (RuntimeException error) {
                        result = CancelResult.WRITE_FAILED;
                    } finally {
                        cancellingKeys.remove(targetKey);
                    }
                    postEvent(job, result);
                });
                return true;
            } catch (RuntimeException rejected) {
                cancellingKeys.remove(targetKey);
                return false;
            }
        }

        private void postEvent(WorkshopTasks.Job job, CancelResult result) {
            long seq;
            synchronized (pendingEvents) {
                seq = ++nextSeq;
                pendingEvents.addLast(new CancelEvent(seq, job, result));
            }
            eventSignal.postValue(seq);
        }

        List<CancelEvent> drainEvents() {
            synchronized (pendingEvents) {
                if (pendingEvents.isEmpty()) {
                    return Collections.emptyList();
                }
                List<CancelEvent> drained = new ArrayList<>(pendingEvents);
                pendingEvents.clear();
                return drained;
            }
        }

        @Override protected void onCleared() {
            cleanupWorker.shutdown();
        }
    }

    private ProgressModel model;
    private MiuixTaskQueueView queueView;
    private QueueTab selectedTab = QueueTab.ALL;
    @Nullable private String highlightKey;
    @Nullable private PairingService pairingService;
    private WallpaperBakeState bakeState = new WallpaperBakeState();
    private boolean cancellingBake;
    private String cancellingBakeJobId = "";

    private final Map<String, WorkshopTasks.Job> workshopByKey = new HashMap<>();
    private final Map<String, PeerSyncService.TransferSnapshot> peerActiveByKey = new HashMap<>();
    private final Map<String, String> peerQueuedIdByKey = new HashMap<>();
    private final Map<String, String> peerFailedIdByKey = new HashMap<>();
    private final Map<String, Outbox.Job> officialByKey = new HashMap<>();

    private final Runnable refreshAll = this::renderAll;
    private final Runnable periodicTick = this::renderAll;
    private final SharedPreferences.OnSharedPreferenceChangeListener taskChanged = (prefs, name) -> {
        if (WorkshopTasks.isTaskPreference(name) && queueView != null) {
            queueView.removeCallbacks(refreshAll);
            queueView.post(refreshAll);
        }
    };

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }
    @Override boolean showsPeerTransferBar() { return false; }
    @Override boolean observesPairing() { return true; }
    @Override boolean observesBakeState() { return true; }

    @Override void onPairingChanged(PairingService service) {
        pairingService = service;
        renderAll();
    }

    @Override void onDownloadModeChanged() {
        renderAll();
    }

    @Override void onBakeStateChanged(WallpaperBakeState state) {
        bakeState = state != null ? state : new WallpaperBakeState();
        if (!WorkshopTaskProgress.showsBake(bakeState) || !bakeState.getJobId().equals(cancellingBakeJobId)) {
            cancellingBake = false;
            cancellingBakeJobId = "";
        }
        renderAll();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        model = new ViewModelProvider(this).get(ProgressModel.class);
        if (state != null) {
            highlightKey = state.getString("instance");
            String savedTab = state.getString("selectedTab");
            if (savedTab != null) {
                try {
                    selectedTab = QueueTab.valueOf(savedTab);
                } catch (IllegalArgumentException ignored) {
                    selectedTab = QueueTab.ALL;
                }
            }
        } else {
            applyLaunchIntent(getIntent());
        }

        header(AppLocale.tr("任务队列", "Task Queue"));
        queueView = new MiuixTaskQueueView(
                this,
                tab -> {
                    selectedTab = tab;
                    renderAll();
                },
                this::handleItemAction,
                this::handleReorderQueued,
                this::handleClearFailed,
                this::handleClearQueuedTransfers);
        setCustomViewportContent(queueView);

        model.eventSignal.observe(this, seq -> {
            for (CancelEvent evt : model.drainEvents()) {
                if (evt.job() == null) {
                    renderAll();
                    if (evt.result() == CancelResult.WRITE_FAILED) {
                        toast(AppLocale.tr("无法清空失败记录，请重试", "Unable to clear failed records; please retry"));
                    }
                } else if (evt.result() == CancelResult.BUSY) {
                    renderAll();
                    toast(AppLocale.tr("暂存文件正在使用，释放后将自动清理",
                            "Temporary files are in use. Cleanup will resume automatically."));
                } else if (evt.result() == CancelResult.WRITE_FAILED) {
                    renderAll();
                    toast(evt.job().cleanupPending
                            ? AppLocale.tr("清理暂存文件失败，请重试", "Unable to clean up temporary files. Please retry.")
                            : AppLocale.tr("无法取消任务，请重试", "Unable to cancel task; please retry"));
                } else if (evt.result() == CancelResult.REMOVED) {
                    onTaskCancelled(evt.job());
                } else {
                    renderAll();
                }
            }
        });
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyLaunchIntent(intent);
        renderAll();
    }

    private void applyLaunchIntent(@Nullable Intent intent) {
        if (intent == null) {
            return;
        }
        highlightKey = intent.getStringExtra("instance");
        if (intent.getBooleanExtra(EXTRA_FOCUS_TRANSFER, false)) {
            selectedTab = QueueTab.TRANSFER;
        } else if (intent.getBooleanExtra(EXTRA_FOCUS_BAKE, false)) {
            selectedTab = QueueTab.BAKE;
        } else {
            selectedTab = QueueTab.ALL;
        }
    }

    @Override protected void onStart() {
        super.onStart();
        WorkshopTasks.taskPreferences(this).registerOnSharedPreferenceChangeListener(taskChanged);
        renderAll();
    }

    @Override protected void onStop() {
        if (queueView != null) {
            queueView.removeCallbacks(refreshAll);
            queueView.removeCallbacks(periodicTick);
        }
        WorkshopTasks.taskPreferences(this).unregisterOnSharedPreferenceChangeListener(taskChanged);
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("instance", highlightKey);
        state.putString("selectedTab", selectedTab.name());
    }

    private static final class RenderAccumulator {
        final List<QueueCardItem> active = new ArrayList<>();
        final List<QueueCardItem> queued = new ArrayList<>();
        final List<QueueCardItem> failed = new ArrayList<>();
        int transferCount;
        int downloadCount;
        int conversionCount;
        int bakeCount;
        boolean needsPeriodicTick;
    }

    private void renderAll() {
        if (queueView == null || isDestroyed()) {
            return;
        }
        queueView.removeCallbacks(periodicTick);

        WorkshopTasks.TaskSnapshot snap = WorkshopTasks.snapshot(this);
        for (WorkshopTasks.Job task : snap.allTasks()) {
            WorkshopTaskProgress.trackRunning(task.progressKey(), WorkshopService.running(task));
        }
        if (bakeState != null && !bakeState.getJobId().isEmpty()) {
            WorkshopTaskProgress.trackRunning(
                    "bake:" + bakeState.getJobId(), WorkshopTaskProgress.showsBake(bakeState));
        }

        workshopByKey.clear();
        peerActiveByKey.clear();
        peerQueuedIdByKey.clear();
        peerFailedIdByKey.clear();
        officialByKey.clear();

        RenderAccumulator acc = new RenderAccumulator();
        appendPeerSyncCards(acc);
        appendOfficialTransferCards(acc);
        appendStandaloneBakeCard(acc, snap);
        appendWorkshopCards(acc, snap);

        List<QueueCardItem> visibleActive = filterByTab(acc.active, selectedTab);
        List<QueueCardItem> visibleQueued = filterByTab(acc.queued, selectedTab);
        List<QueueCardItem> visibleFailed = filterByTab(acc.failed, selectedTab);

        int queuedTransferCount = 0;
        for (QueueCardItem item : visibleQueued) {
            if (item.getLane() == QueueLane.TRANSFER) {
                queuedTransferCount++;
            }
        }

        int allCount = acc.transferCount + acc.downloadCount + acc.conversionCount + acc.bakeCount;
        queueView.render(new QueueScreenState(
                selectedTab,
                allCount,
                acc.transferCount,
                acc.downloadCount,
                acc.conversionCount,
                acc.bakeCount,
                visibleActive,
                visibleQueued,
                visibleFailed,
                queuedTransferCount >= 2,
                !visibleFailed.isEmpty(),
                model.isClearingFailed()));

        if (acc.needsPeriodicTick) {
            queueView.postDelayed(periodicTick, 1000L);
        }
    }

    private void appendPeerSyncCards(RenderAccumulator acc) {
        PeerSyncService peerSvc = PeerSyncService.activeInstance();
        PeerSyncService.TransferQueueSnapshot peerQueue = peerSvc != null ? peerSvc.transferQueueSnapshot() : null;
        if (peerQueue == null) {
            return;
        }
        PeerSyncService.TransferSnapshot active = peerQueue.active();
        if (active != null && active.active) {
            acc.transferCount++;
            acc.needsPeriodicTick = true;
            String itemKey = "peer:active:" + active.transferId;
            peerActiveByKey.put(itemKey, active);
            acc.active.add(buildPeerActiveCard(
                    itemKey, active, peerQueue.activeSpeedBytesPerSec(), !peerQueue.queued().isEmpty()));
        }
        int pos = 1;
        for (PeerTransferQueue.OutboundRequest req : peerQueue.queued()) {
            acc.transferCount++;
            String itemKey = "peer:queued:" + req.transferId();
            peerQueuedIdByKey.put(itemKey, req.transferId());
            acc.queued.add(buildPeerQueuedCard(itemKey, req, pos++));
        }
        for (PeerTransferQueue.FailedTransfer failed : peerQueue.failed()) {
            acc.transferCount++;
            String itemKey = "peer:failed:" + failed.request().transferId();
            peerFailedIdByKey.put(itemKey, failed.request().transferId());
            acc.failed.add(buildPeerFailedCard(itemKey, failed));
        }
    }

    private void appendOfficialTransferCards(RenderAccumulator acc) {
        PairingService pairSvc = pairingService;
        if (pairSvc == null) {
            return;
        }
        Map<String, String> targetNames = pairSvc.targets();
        Outbox.Job currentOfficial = pairSvc.job();
        List<Outbox.Job> officialQueued = pairSvc.queuedJobs();
        List<Outbox.Job> officialFailed = pairSvc.failedJobs();
        if (currentOfficial != null && currentOfficial.active()) {
            acc.transferCount++;
            if (currentOfficial.state == Outbox.State.SENDING) {
                acc.needsPeriodicTick = true;
            }
            String itemKey = "official:active:" + currentOfficial.id;
            officialByKey.put(itemKey, currentOfficial);
            acc.active.add(buildOfficialActiveCard(
                    itemKey,
                    currentOfficial,
                    resolveTargetName(targetNames, currentOfficial.target),
                    pairSvc.activeTransferSpeedBytesPerSec(),
                    !officialQueued.isEmpty()));
        } else if (currentOfficial != null && currentOfficial.state == Outbox.State.FAILED) {
            acc.transferCount++;
            String itemKey = "official:failed:" + currentOfficial.id;
            officialByKey.put(itemKey, currentOfficial);
            acc.failed.add(buildOfficialFailedCard(
                    itemKey, currentOfficial, resolveTargetName(targetNames, currentOfficial.target)));
        }
        int pos = 1;
        for (Outbox.Job queued : officialQueued) {
            acc.transferCount++;
            String itemKey = "official:queued:" + queued.id;
            officialByKey.put(itemKey, queued);
            acc.queued.add(buildOfficialQueuedCard(
                    itemKey, queued, resolveTargetName(targetNames, queued.target), pos++));
        }
        for (Outbox.Job failed : officialFailed) {
            acc.transferCount++;
            String itemKey = "official:failed:" + failed.id;
            officialByKey.put(itemKey, failed);
            acc.failed.add(buildOfficialFailedCard(
                    itemKey, failed, resolveTargetName(targetNames, failed.target)));
        }
    }

    private void appendStandaloneBakeCard(RenderAccumulator acc, WorkshopTasks.TaskSnapshot snap) {
        WorkshopTasks.Job bakeCurrent = snap.bakeCurrent();
        boolean standaloneCovered = bakeCurrent != null
                && (bakeCurrent.progressKey().equals(bakeState.getJobId())
                        || (!bakeState.getSourceId().isEmpty() && bakeCurrent.id.equals(bakeState.getSourceId())));
        if (!standaloneCovered && WorkshopTaskProgress.showsBake(bakeState)) {
            acc.bakeCount++;
            acc.active.add(buildStandaloneBakeCard(bakeState));
        }
    }

    private void appendWorkshopCards(RenderAccumulator acc, WorkshopTasks.TaskSnapshot snap) {
        for (Queue lane : Queue.values()) {
            WorkshopTasks.Job current = snap.current(lane);
            List<WorkshopTasks.Job> queuedList = snap.queued(lane);
            List<WorkshopTasks.Job> failedList = snap.failed(lane);
            int laneTotal = (current != null ? 1 : 0) + queuedList.size() + failedList.size();
            switch (lane) {
                case DOWNLOAD -> acc.downloadCount += laneTotal;
                case CONVERSION -> acc.conversionCount += laneTotal;
                case BAKE -> acc.bakeCount += laneTotal;
            }

            if (current != null) {
                if (lane == Queue.DOWNLOAD && WorkshopService.running(current)) {
                    acc.needsPeriodicTick = true;
                }
                String itemKey = workshopKey(current);
                workshopByKey.put(itemKey, current);
                acc.active.add(buildWorkshopActiveCard(itemKey, current, !queuedList.isEmpty()));
            }
            int pos = 1;
            for (WorkshopTasks.Job queued : queuedList) {
                String itemKey = workshopKey(queued);
                workshopByKey.put(itemKey, queued);
                acc.queued.add(buildWorkshopQueuedCard(itemKey, queued, snap, pos++));
            }
            for (WorkshopTasks.Job failed : failedList) {
                String itemKey = workshopKey(failed);
                workshopByKey.put(itemKey, failed);
                acc.failed.add(buildWorkshopFailedCard(itemKey, failed));
            }
        }
    }

    private static List<QueueCardItem> filterByTab(List<QueueCardItem> source, QueueTab tab) {
        if (tab == QueueTab.ALL || source.isEmpty()) {
            return source;
        }
        QueueLane target = switch (tab) {
            case TRANSFER -> QueueLane.TRANSFER;
            case DOWNLOAD -> QueueLane.DOWNLOAD;
            case CONVERSION -> QueueLane.CONVERSION;
            case BAKE -> QueueLane.BAKE;
            default -> null;
        };
        List<QueueCardItem> filtered = new ArrayList<>(source.size());
        for (QueueCardItem item : source) {
            if (item.getLane() == target) {
                filtered.add(item);
            }
        }
        return filtered;
    }

    private QueueCardItem buildPeerActiveCard(
            String key,
            PeerSyncService.TransferSnapshot snap,
            long speedBytesPerSec,
            boolean hasQueued) {
        boolean indeterminate = snap.preparing || snap.totalBytes <= 0L;
        int pct = indeterminate ? 0 : WorkshopTaskProgress.progressPercent(snap.transferredBytes, snap.totalBytes);
        float fraction = indeterminate
                ? 0f
                : Math.min(1f, Math.max(0f, (float) snap.transferredBytes / snap.totalBytes));
        String peerPrefix = snap.peerName.isEmpty()
                ? ""
                : (snap.incoming
                        ? AppLocale.trf("来自 %s", "From %s", snap.peerName)
                        : AppLocale.trf("发往 %s", "To %s", snap.peerName));
        String stage = snap.preparing
                ? (snap.currentPath.isEmpty()
                        ? AppLocale.tr("正在准备传输…", "Preparing transfer…")
                        : snap.currentPath)
                : (snap.incoming
                        ? AppLocale.tr("正在接收原版壁纸", "Receiving original wallpaper")
                        : AppLocale.tr("正在发送原版壁纸", "Sending original wallpaper"));
        String subtitle = peerPrefix.isEmpty() ? stage : peerPrefix + " · " + stage;
        String metricsLeft = snap.totalBytes > 0L
                ? Formatter.formatFileSize(this, snap.transferredBytes) + " / "
                        + Formatter.formatFileSize(this, snap.totalBytes)
                : "";
        String metricsRight = formatSpeedAndEta(speedBytesPerSec, snap.totalBytes - snap.transferredBytes,
                snap.totalBytes > 0L && !snap.preparing);

        List<QueueAction> actions = new ArrayList<>(2);
        if (!snap.incoming && hasQueued) {
            actions.add(new QueueAction(ACTION_SKIP, AppLocale.tr("跳过", "Skip"), false, false, true));
        }
        actions.add(new QueueAction(
                ACTION_CANCEL,
                snap.incoming ? AppLocale.tr("取消接收", "Cancel Receive") : AppLocale.tr("取消传输", "Cancel Transfer"),
                false,
                true,
                true));

        return new QueueCardItem(
                key,
                QueueLane.TRANSFER,
                QueueItemStatus.ACTIVE,
                snap.incoming ? TransferDirection.INBOUND : TransferDirection.OUTBOUND,
                snap.title.isEmpty() ? AppLocale.tr("壁纸传输", "Wallpaper Transfer") : snap.title,
                AppLocale.tr("Mirage 互传", "Mirage Sync"),
                subtitle,
                fraction,
                indeterminate ? "" : pct + "%",
                indeterminate,
                metricsLeft,
                metricsRight,
                0,
                false,
                actions,
                "");
    }

    private QueueCardItem buildPeerQueuedCard(
            String key,
            PeerTransferQueue.OutboundRequest req,
            int position) {
        String sizeText = req.sizeBytes() > 0L ? " · " + Formatter.formatFileSize(this, req.sizeBytes()) : "";
        String subtitle = AppLocale.trf("发往 %s", "To %s", req.peerName()) + sizeText;
        List<QueueAction> actions = new ArrayList<>(2);
        if (position > 1) {
            actions.add(new QueueAction(ACTION_PRIORITIZE, AppLocale.tr("优先", "Next"), true, false, true));
        }
        actions.add(new QueueAction(ACTION_CANCEL, AppLocale.tr("移除", "Remove"), false, true, true));
        return new QueueCardItem(
                key,
                QueueLane.TRANSFER,
                QueueItemStatus.QUEUED,
                TransferDirection.OUTBOUND,
                req.title(),
                AppLocale.tr("Mirage 互传", "Mirage Sync"),
                subtitle,
                0f,
                "",
                false,
                "",
                "",
                position,
                false,
                actions,
                "peer");
    }

    private QueueCardItem buildPeerFailedCard(String key, PeerTransferQueue.FailedTransfer failed) {
        PeerTransferQueue.OutboundRequest req = failed.request();
        String reason = compactReason(failed.errorMessage());
        String peerHint = req.peerName().isEmpty() ? "" : AppLocale.trf("发往 %s · ", "To %s · ", req.peerName());
        List<QueueAction> actions = List.of(
                new QueueAction(ACTION_RETRY, AppLocale.tr("重试", "Retry"), true, false, true),
                new QueueAction(ACTION_REMOVE, AppLocale.tr("移除", "Remove"), false, true, true));
        return new QueueCardItem(
                key,
                QueueLane.TRANSFER,
                QueueItemStatus.FAILED,
                TransferDirection.OUTBOUND,
                req.title(),
                AppLocale.tr("Mirage 互传", "Mirage Sync"),
                peerHint + reason,
                0f,
                "",
                false,
                "",
                "",
                0,
                false,
                actions,
                "");
    }

    private QueueCardItem buildOfficialActiveCard(
            String key,
            Outbox.Job job,
            String targetName,
            long speedBytesPerSec,
            boolean hasQueued) {
        boolean sending = job.state == Outbox.State.SENDING;
        boolean indeterminate = !sending || job.size <= 0L;
        int pct = indeterminate ? 0 : WorkshopTaskProgress.progressPercent(job.sent, job.size);
        float fraction = indeterminate ? 0f : Math.min(1f, Math.max(0f, (float) job.sent / job.size));
        String stage = switch (job.state) {
            case IMPORTING -> AppLocale.tr("正在准备 MPKG…", "Preparing MPKG…");
            case WAITING -> AppLocale.tr("等待官方 App 接收…", "Waiting for official app…");
            case SENDING -> AppLocale.tr("正在发送到官方 App", "Sending to official app");
            default -> job.message == null ? "" : job.message;
        };
        String subtitle = AppLocale.trf("发往 %s", "To %s", targetName) + " · " + stage;
        String metricsLeft = job.size > 0L
                ? Formatter.formatFileSize(this, job.sent) + " / " + Formatter.formatFileSize(this, job.size)
                : "";
        String metricsRight = formatSpeedAndEta(speedBytesPerSec, job.size - job.sent, sending && job.size > 0L);

        List<QueueAction> actions = new ArrayList<>(3);
        if (job.state == Outbox.State.WAITING) {
            actions.add(new QueueAction(
                    ACTION_OPEN_OFFICIAL, AppLocale.tr("打开官方 App", "Open Official App"), true, false, true));
        }
        if (hasQueued) {
            actions.add(new QueueAction(ACTION_SKIP, AppLocale.tr("跳过", "Skip"), false, false, true));
        }
        actions.add(new QueueAction(ACTION_CANCEL, AppLocale.tr("取消传输", "Cancel Transfer"), false, true, true));

        return new QueueCardItem(
                key,
                QueueLane.TRANSFER,
                QueueItemStatus.ACTIVE,
                TransferDirection.OUTBOUND,
                job.title == null || job.title.isEmpty() ? AppLocale.tr("MPKG 壁纸", "MPKG Wallpaper") : job.title,
                AppLocale.tr("官方 App", "Official App"),
                subtitle,
                fraction,
                indeterminate ? "" : pct + "%",
                indeterminate,
                metricsLeft,
                metricsRight,
                0,
                false,
                actions,
                "");
    }

    private QueueCardItem buildOfficialQueuedCard(String key, Outbox.Job job, String targetName, int position) {
        String sizeText = job.size > 0L ? " · " + Formatter.formatFileSize(this, job.size) : "";
        String subtitle = AppLocale.trf("发往 %s", "To %s", targetName) + sizeText;
        List<QueueAction> actions = new ArrayList<>(2);
        if (position > 1) {
            actions.add(new QueueAction(ACTION_PRIORITIZE, AppLocale.tr("优先", "Next"), true, false, true));
        }
        actions.add(new QueueAction(ACTION_CANCEL, AppLocale.tr("移除", "Remove"), false, true, true));
        return new QueueCardItem(
                key,
                QueueLane.TRANSFER,
                QueueItemStatus.QUEUED,
                TransferDirection.OUTBOUND,
                job.title == null || job.title.isEmpty() ? AppLocale.tr("MPKG 壁纸", "MPKG Wallpaper") : job.title,
                AppLocale.tr("官方 App", "Official App"),
                subtitle,
                0f,
                "",
                false,
                "",
                "",
                position,
                false,
                actions,
                "official");
    }

    private QueueCardItem buildOfficialFailedCard(String key, Outbox.Job job, String targetName) {
        String reason = compactReason(job.message);
        List<QueueAction> actions = new ArrayList<>(2);
        if (job.retryable()) {
            actions.add(new QueueAction(ACTION_RETRY, AppLocale.tr("重试", "Retry"), true, false, true));
        }
        actions.add(new QueueAction(ACTION_REMOVE, AppLocale.tr("移除", "Remove"), false, true, true));
        return new QueueCardItem(
                key,
                QueueLane.TRANSFER,
                QueueItemStatus.FAILED,
                TransferDirection.OUTBOUND,
                job.title == null || job.title.isEmpty() ? AppLocale.tr("MPKG 壁纸", "MPKG Wallpaper") : job.title,
                AppLocale.tr("官方 App", "Official App"),
                AppLocale.trf("发往 %s · ", "To %s · ", targetName) + reason,
                0f,
                "",
                false,
                "",
                "",
                0,
                false,
                actions,
                "");
    }

    private QueueCardItem buildStandaloneBakeCard(WallpaperBakeState state) {
        boolean determinate = !cancellingBake && state.getTotal() > 0;
        int pct = determinate ? WorkshopTaskProgress.progressPercent(state.getProgress(), state.getTotal()) : 0;
        float fraction = determinate
                ? Math.min(1f, Math.max(0f, (float) state.getProgress() / state.getTotal()))
                : 0f;
        String stage = WorkshopTaskProgress.bakeStageLabel(state);
        String msg = state.getMessage();
        String subtitle = cancellingBake
                ? AppLocale.tr("正在取消烘焙…", "Cancelling bake…")
                : (msg.isEmpty() ? stage : stage + " · " + msg);
        String metricsLeft = determinate
                ? AppLocale.trf("%d / %d 帧", "%d / %d frames", state.getProgress(), state.getTotal())
                : "";
        List<QueueAction> actions = List.of(new QueueAction(
                ACTION_CANCEL, AppLocale.tr("取消烘焙", "Cancel Bake"), false, true, !cancellingBake));
        return new QueueCardItem(
                "bake:" + state.getJobId(),
                QueueLane.BAKE,
                QueueItemStatus.ACTIVE,
                TransferDirection.NONE,
                state.getTitle(),
                AppLocale.tr("视频烘焙", "Video Bake"),
                subtitle,
                fraction,
                determinate ? pct + "%" : "",
                !determinate,
                metricsLeft,
                "",
                0,
                false,
                actions,
                "");
    }

    private QueueCardItem buildWorkshopActiveCard(
            String itemKey,
            WorkshopTasks.Job job,
            boolean hasQueuedInLane) {
        boolean active = WorkshopService.running(job);
        boolean cleaning = model.cancellingKeys.contains(job.progressKey());
        boolean stopping = cleaning || (active && job.isStoppingTransition());
        boolean highlighted = highlightKey != null && highlightKey.equals(job.progressKey());

        QueueLane lane = toQueueLane(job.queue());
        QueueItemStatus status = active ? QueueItemStatus.ACTIVE : QueueItemStatus.PAUSED;
        String badge = workshopBadge(job);

        boolean indeterminate = job.total <= 0L && (active || cleaning);
        int pct = job.total > 0L ? WorkshopTaskProgress.progressPercent(job.completed, job.total) : 0;
        float fraction = job.total > 0L ? Math.min(1f, Math.max(0f, (float) job.completed / job.total)) : 0f;

        String subtitle;
        String metricsLeft = "";
        String metricsRight = "";
        List<QueueAction> actions = new ArrayList<>(4);

        if (job.bakeTask) {
            String stage = job.paused() ? AppLocale.tr("烘焙已暂停", "Bake paused")
                    : active ? WorkshopTaskProgress.bakeStageLabel(job.bakeStage)
                    : AppLocale.tr("烘焙已中断", "Bake interrupted");
            String msg = taskMessage(job);
            subtitle = cleaning ? WorkshopService.cancellingMessage()
                    : active ? (msg.isEmpty() ? stage : stage + " · " + msg)
                    : (msg.isEmpty() ? stage : msg);
            if (job.total > 0L) {
                metricsLeft = AppLocale.trf("%d / %d 帧", "%d / %d frames", job.completed, job.total);
            }
            if (!active) {
                actions.add(new QueueAction(
                        ACTION_RESUME, AppLocale.tr("重新烘焙", "Re-bake"), true, false, !stopping));
            }
            if (active && hasQueuedInLane) {
                actions.add(new QueueAction(ACTION_SKIP, AppLocale.tr("跳过", "Skip"), false, false, !stopping));
            }
            actions.add(new QueueAction(ACTION_CANCEL, AppLocale.tr("取消烘焙", "Cancel Bake"), false, true, !stopping));
        } else {
            subtitle = cleaning ? WorkshopService.cancellingMessage()
                    : !active && job.running() && job.matchesMode(directMode())
                            ? AppLocale.tr("任务已中断，可以继续", "Task interrupted; ready to resume")
                            : taskMessage(job);
            if (!job.localConversion) {
                metricsLeft = job.total > 0L
                        ? Formatter.formatFileSize(this, job.completed) + " / "
                                + Formatter.formatFileSize(this, job.total)
                        : Formatter.formatFileSize(this, job.completed);
                if (active) {
                    long speed = WorkshopService.downloadSpeed(job);
                    metricsRight = formatSpeedAndEta(speed, job.total - job.completed, job.total > 0L);
                }
            }
            if (active) {
                actions.add(new QueueAction(ACTION_PAUSE, AppLocale.tr("暂停", "Pause"), false, false, !stopping));
            } else {
                boolean resumeEnabled = !stopping && (!job.matchesMode(directMode())
                        || !WorkshopService.running(job.queue()));
                actions.add(new QueueAction(
                        ACTION_RESUME, AppLocale.tr("继续", "Resume"), true, false, resumeEnabled));
            }
            if (active && hasQueuedInLane) {
                actions.add(new QueueAction(ACTION_SKIP, AppLocale.tr("跳过", "Skip"), false, false, !stopping));
            }
            var stream = WorkshopService.currentPreview();
            if (!job.localConversion && stream != null
                    && stream.key.equals(job.progressKey()) && stream.available()) {
                actions.add(new QueueAction(ACTION_WATCH, AppLocale.tr("边下边看", "Preview"), false, false, true));
            }
            actions.add(new QueueAction(
                    ACTION_CANCEL,
                    job.localConversion
                            ? AppLocale.tr("取消转换", "Cancel")
                            : AppLocale.tr("取消下载", "Cancel"),
                    false,
                    true,
                    !stopping));
        }

        return new QueueCardItem(
                itemKey,
                lane,
                status,
                TransferDirection.NONE,
                job.title,
                badge,
                subtitle,
                fraction,
                job.total > 0L ? pct + "%" : "",
                indeterminate,
                metricsLeft,
                metricsRight,
                0,
                highlighted,
                actions,
                "");
    }

    private QueueCardItem buildWorkshopQueuedCard(
            String itemKey,
            WorkshopTasks.Job job,
            WorkshopTasks.TaskSnapshot snap,
            int position) {
        boolean cleaning = model.cancellingKeys.contains(job.progressKey());
        WorkshopTasks.Job current = snap.current(job.queue());
        boolean switching = current != null && WorkshopService.running(current) && current.isSwitchingTransition();
        boolean canStart = !cleaning && (!job.matchesMode(directMode()) || !switching);
        String startLabel = job.bakeTask ? AppLocale.tr("优先", "Next")
                : AppLocale.tr("开始", "Start");
        List<QueueAction> actions = List.of(
                new QueueAction(ACTION_START, startLabel, true, false, canStart),
                new QueueAction(ACTION_CANCEL, AppLocale.tr("取消", "Cancel"), false, true, !cleaning));
        String group = switch (job.queue()) {
            case DOWNLOAD -> "download";
            case CONVERSION -> "conversion";
            case BAKE -> "bake";
        };
        return new QueueCardItem(
                itemKey,
                toQueueLane(job.queue()),
                QueueItemStatus.QUEUED,
                TransferDirection.NONE,
                job.title,
                workshopBadge(job),
                cleaning ? WorkshopService.cancellingMessage() : taskMessage(job),
                0f,
                "",
                false,
                "",
                "",
                position,
                highlightKey != null && highlightKey.equals(job.progressKey()),
                actions,
                group);
    }

    private QueueCardItem buildWorkshopFailedCard(String itemKey, WorkshopTasks.Job job) {
        boolean cleaning = model.cancellingKeys.contains(job.progressKey());
        String reason = compactReason(job.message);
        String subtitle = reason.isEmpty() ? failedDefaultLabel(job) : reason;
        List<QueueAction> actions = job.cleanupPending
                ? List.of(new QueueAction(ACTION_REMOVE, AppLocale.tr("重试清理", "Retry cleanup"),
                        true, false, !cleaning))
                : List.of(
                        new QueueAction(ACTION_RETRY, AppLocale.tr("重试", "Retry"), true, false, !cleaning),
                        new QueueAction(ACTION_REMOVE, AppLocale.tr("移除", "Remove"), false, true, !cleaning));
        return new QueueCardItem(
                itemKey,
                toQueueLane(job.queue()),
                QueueItemStatus.FAILED,
                TransferDirection.NONE,
                job.title,
                workshopBadge(job),
                subtitle,
                0f,
                "",
                false,
                "",
                "",
                0,
                highlightKey != null && highlightKey.equals(job.progressKey()),
                actions,
                "");
    }

    private void handleReorderQueued(String fromKey, String toKey) {
        if (fromKey == null || toKey == null || fromKey.equals(toKey)) {
            return;
        }
        if (fromKey.startsWith("peer:queued:") && toKey.startsWith("peer:queued:")) {
            String fromId = peerQueuedIdByKey.get(fromKey);
            String toId = peerQueuedIdByKey.get(toKey);
            PeerSyncService svc = PeerSyncService.activeInstance();
            if (svc != null && fromId != null && toId != null) {
                svc.reorderQueuedTransfer(fromId, toId);
            }
            return;
        }
        if (fromKey.startsWith("official:queued:") && toKey.startsWith("official:queued:")) {
            Outbox.Job fromJob = officialByKey.get(fromKey);
            Outbox.Job toJob = officialByKey.get(toKey);
            if (pairingService != null && fromJob != null && toJob != null) {
                pairingService.reorderQueuedTransfer(fromJob.id, toJob.id);
            }
            return;
        }
        WorkshopTasks.Job fromJob = workshopByKey.get(fromKey);
        WorkshopTasks.Job toJob = workshopByKey.get(toKey);
        if (fromJob != null && toJob != null && fromJob.queue() == toJob.queue()) {
            WorkshopTasks.reorderQueued(this, fromJob.queue(), fromJob.progressKey(), toJob.progressKey());
            renderAll();
        }
    }

    private void handleItemAction(String itemKey, String actionId) {
        if (itemKey == null || actionId == null) {
            return;
        }
        if (itemKey.startsWith("bake:")) {
            if (ACTION_CANCEL.equals(actionId)) {
                cancelBakeTask();
            }
            return;
        }
        if (itemKey.startsWith("peer:active:")) {
            PeerSyncService.TransferSnapshot active = peerActiveByKey.get(itemKey);
            if (ACTION_SKIP.equals(actionId)) {
                PeerSyncService svc = PeerSyncService.activeInstance();
                if (svc != null) {
                    svc.cancelTransfer();
                }
            } else if (ACTION_CANCEL.equals(actionId)) {
                confirmOrCancelPeerActive(active);
            }
            return;
        }
        if (itemKey.startsWith("peer:queued:")) {
            String transferId = peerQueuedIdByKey.get(itemKey);
            PeerSyncService svc = PeerSyncService.activeInstance();
            if (svc == null || transferId == null) {
                return;
            }
            if (ACTION_PRIORITIZE.equals(actionId)) {
                svc.prioritizeQueuedTransfer(transferId);
            } else if (ACTION_CANCEL.equals(actionId)) {
                svc.cancelQueuedTransfer(transferId);
            }
            return;
        }
        if (itemKey.startsWith("peer:failed:")) {
            String transferId = peerFailedIdByKey.get(itemKey);
            PeerSyncService svc = PeerSyncService.activeInstance();
            if (svc == null || transferId == null) {
                return;
            }
            if (ACTION_RETRY.equals(actionId)) {
                svc.retryFailedTransfer(transferId);
            } else if (ACTION_REMOVE.equals(actionId)) {
                svc.removeFailedTransfer(transferId);
            }
            return;
        }
        if (itemKey.startsWith("official:")) {
            Outbox.Job job = officialByKey.get(itemKey);
            PairingService svc = pairingService;
            if (job == null || svc == null) {
                return;
            }
            if (ACTION_OPEN_OFFICIAL.equals(actionId)) {
                openOfficialApp();
            } else if (itemKey.startsWith("official:active:")) {
                if (ACTION_SKIP.equals(actionId)) {
                    svc.cancelTransfer();
                } else if (ACTION_CANCEL.equals(actionId)) {
                    confirmOrCancelOfficialActive(job);
                }
            } else if (itemKey.startsWith("official:queued:")) {
                if (ACTION_PRIORITIZE.equals(actionId)) {
                    svc.prioritizeQueuedTransfer(job.id);
                } else if (ACTION_CANCEL.equals(actionId)) {
                    svc.cancelQueuedTransfer(job.id);
                }
            } else if (itemKey.startsWith("official:failed:")) {
                if (ACTION_RETRY.equals(actionId)) {
                    svc.retryTransfer(job.id);
                } else if (ACTION_REMOVE.equals(actionId)) {
                    svc.removeFailedTransfer(job.id);
                }
            }
            return;
        }

        WorkshopTasks.Job job = workshopByKey.get(itemKey);
        if (job == null) {
            return;
        }
        if (job.cleanupPending) {
            if (ACTION_RETRY.equals(actionId) || ACTION_REMOVE.equals(actionId)) {
                if (model.cancelStopped(getApplicationContext(), job)) {
                    renderAll();
                }
            }
            return;
        }
        switch (actionId) {
            case ACTION_PAUSE -> pauseWorkshopJob(job);
            case ACTION_RESUME -> resumeWorkshopJob(job);
            case ACTION_START -> startQueuedWorkshopJob(job);
            case ACTION_SKIP -> skipWorkshopJob(job);
            case ACTION_RETRY -> retryWorkshopJob(job);
            case ACTION_WATCH -> startActivity(new Intent(this, WallpaperVideoActivity.class)
                    .putExtra("id", job.id).putExtra("title", job.title)
                    .putExtra("stream", job.progressKey()));
            case ACTION_CANCEL, ACTION_REMOVE -> cancelWorkshopTask(job);
            default -> {
                // Unknown action ignored safely.
            }
        }
    }

    private void handleClearFailed() {
        if (selectedTab == QueueTab.ALL || selectedTab == QueueTab.TRANSFER) {
            PeerSyncService peerSvc = PeerSyncService.activeInstance();
            if (peerSvc != null) {
                peerSvc.clearFailedTransfers();
            }
            if (pairingService != null) {
                pairingService.clearFailedTransfers();
            }
        }
        if (selectedTab != QueueTab.TRANSFER) {
            Queue targetQueue = switch (selectedTab) {
                case DOWNLOAD -> Queue.DOWNLOAD;
                case CONVERSION -> Queue.CONVERSION;
                case BAKE -> Queue.BAKE;
                default -> null;
            };
            model.clearFailed(getApplicationContext(), targetQueue);
        }
        renderAll();
    }

    private void handleClearQueuedTransfers() {
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("清空传输排队？", "Clear Transfer Queue?"))
                .message(AppLocale.tr(
                        "将移除所有等待中的传输任务，当前正在进行的传输不会中断。",
                        "All waiting transfers will be removed. Any active transfer will continue."))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .destructive(AppLocale.tr("清空排队", "Clear Queue"), () -> {
                    PeerSyncService peerSvc = PeerSyncService.activeInstance();
                    if (peerSvc != null) {
                        peerSvc.clearQueuedTransfers();
                    }
                    if (pairingService != null) {
                        for (Outbox.Job queued : pairingService.queuedJobs()) {
                            pairingService.cancelQueuedTransfer(queued.id);
                        }
                    }
                    renderAll();
                }));
    }

    private void confirmOrCancelPeerActive(@Nullable PeerSyncService.TransferSnapshot active) {
        PeerSyncService svc = PeerSyncService.activeInstance();
        if (svc == null || active == null) {
            return;
        }
        int pct = active.totalBytes > 0L
                ? WorkshopTaskProgress.progressPercent(active.transferredBytes, active.totalBytes)
                : 0;
        if (pct < CONFIRM_CANCEL_MIN_PERCENT) {
            svc.cancelTransfer();
            return;
        }
        showTrackedDialog(new MiuixDialog(this)
                .title(active.incoming
                        ? AppLocale.tr("取消接收？", "Cancel Receive?")
                        : AppLocale.tr("取消传输？", "Cancel Transfer?"))
                .message(AppLocale.trf(
                        "「%s」已完成 %d%%，确定要中断本次传输吗？",
                        "\"%s\" is %d%% complete. Interrupt this transfer?",
                        active.title,
                        pct))
                .negative(AppLocale.tr("继续传输", "Keep Transferring"), null)
                .destructive(
                        active.incoming ? AppLocale.tr("取消接收", "Cancel Receive")
                                : AppLocale.tr("取消传输", "Cancel Transfer"),
                        svc::cancelTransfer));
    }

    private void confirmOrCancelOfficialActive(Outbox.Job job) {
        PairingService svc = pairingService;
        if (svc == null) {
            return;
        }
        int pct = job.state == Outbox.State.SENDING && job.size > 0L
                ? WorkshopTaskProgress.progressPercent(job.sent, job.size)
                : 0;
        if (pct < CONFIRM_CANCEL_MIN_PERCENT) {
            svc.cancelTransfer();
            return;
        }
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("取消传输？", "Cancel Transfer?"))
                .message(AppLocale.trf(
                        "「%s」已发送 %d%%，确定要取消本次发送吗？",
                        "\"%s\" is %d%% sent. Cancel this transfer?",
                        job.title,
                        pct))
                .negative(AppLocale.tr("继续发送", "Keep Sending"), null)
                .destructive(AppLocale.tr("取消传输", "Cancel Transfer"), svc::cancelTransfer));
    }

    private void openOfficialApp() {
        Intent intent = getPackageManager().getLaunchIntentForPackage(OFFICIAL_PACKAGE);
        if (intent == null) {
            toast(AppLocale.tr("请先安装官方 Wallpaper Engine App", "Install the official Wallpaper Engine app first"));
            return;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException error) {
            toast(AppLocale.tr("无法打开官方 Wallpaper Engine App", "Unable to open official Wallpaper Engine app"));
        }
    }

    private void pauseWorkshopJob(WorkshopTasks.Job job) {
        if (!WorkshopService.running(job)) {
            return;
        }
        try {
            startService(WorkshopService.command(this, WorkshopService.PAUSE, job));
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法暂停任务，请重试", "Unable to pause task; please retry"));
        }
    }

    private void skipWorkshopJob(WorkshopTasks.Job job) {
        if (!WorkshopService.running(job)) {
            return;
        }
        try {
            startService(WorkshopService.command(this, WorkshopService.SKIP, job));
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法跳过任务，请重试", "Unable to skip task; please retry"));
        }
    }

    private void cancelWorkshopTask(WorkshopTasks.Job job) {
        if (model.cancellingKeys.contains(job.progressKey())) {
            return;
        }
        if (!hasMeaningfulProgress(job)) {
            executeCancelWorkshopTask(job);
            return;
        }
        int pct = WorkshopTaskProgress.progressPercent(job.completed, job.total);
        boolean byPercent = job.total > 0 && pct >= CONFIRM_CANCEL_MIN_PERCENT;
        String dialogTitle;
        String dialogMessage;
        String keepLabel;
        String cancelLabel;
        if (job.bakeTask) {
            dialogTitle = AppLocale.tr("取消烘焙？", "Cancel Bake?");
            dialogMessage = byPercent
                    ? AppLocale.trf(
                            "「%s」已烘焙 %d%%，取消后当前进度不会保存。",
                            "\"%s\" is %d%% baked. Cancelling will discard current progress.",
                            job.title, pct)
                    : AppLocale.trf(
                            "「%s」已烘焙超过 1 分钟，取消后当前进度不会保存。",
                            "\"%s\" has been baking for over a minute. Cancelling will discard current progress.",
                            job.title);
            keepLabel = AppLocale.tr("继续烘焙", "Keep Baking");
            cancelLabel = AppLocale.tr("取消烘焙", "Cancel Bake");
        } else if (job.localConversion) {
            dialogTitle = AppLocale.tr("取消转换？", "Cancel Conversion?");
            dialogMessage = byPercent
                    ? AppLocale.trf(
                            "「%s」已转换 %d%%，取消后当前进度不会保存。",
                            "\"%s\" is %d%% converted. Cancelling will discard current progress.",
                            job.title, pct)
                    : AppLocale.trf(
                            "「%s」已转换超过 1 分钟，取消后当前进度不会保存。",
                            "\"%s\" has been converting for over a minute. Cancelling will discard current progress.",
                            job.title);
            keepLabel = AppLocale.tr("继续转换", "Keep Converting");
            cancelLabel = AppLocale.tr("取消转换", "Cancel Conversion");
        } else {
            dialogTitle = AppLocale.tr("取消下载？", "Cancel Download?");
            dialogMessage = byPercent
                    ? AppLocale.trf(
                            "「%s」已下载 %d%%，取消后会删除已下载的临时文件。",
                            "\"%s\" is %d%% downloaded. Cancelling will delete downloaded temporary files.",
                            job.title, pct)
                    : AppLocale.trf(
                            "「%s」已下载超过 1 分钟，取消后会删除已下载的临时文件。",
                            "\"%s\" has been downloading for over a minute. "
                                    + "Cancelling will delete downloaded temporary files.",
                            job.title);
            keepLabel = WorkshopService.running(job)
                    ? AppLocale.tr("继续下载", "Keep Downloading")
                    : AppLocale.tr("保留进度", "Keep Progress");
            cancelLabel = AppLocale.tr("取消下载", "Cancel Download");
        }
        showTrackedDialog(new MiuixDialog(this)
                .title(dialogTitle)
                .message(dialogMessage)
                .negative(keepLabel, null)
                .destructive(cancelLabel, () -> executeCancelWorkshopTask(job)));
    }

    private void executeCancelWorkshopTask(WorkshopTasks.Job job) {
        if (job == null || model.cancellingKeys.contains(job.progressKey())) {
            return;
        }
        try {
            if (WorkshopService.running(job)) {
                startService(WorkshopService.command(this, WorkshopService.CANCEL, job));
                return;
            }
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法取消任务，请重试", "Unable to cancel task; please retry"));
            return;
        }
        if (model.cancelStopped(getApplicationContext(), job)) {
            renderAll();
        }
    }

    private void cancelBakeTask() {
        if (cancellingBake || !WorkshopTaskProgress.showsBake(bakeState)) {
            return;
        }
        if (!hasMeaningfulBakeProgress(bakeState)) {
            executeCancelBakeTask(bakeState.getJobId());
            return;
        }
        final String targetJobId = bakeState.getJobId();
        final String targetTitle = bakeState.getTitle();
        int pct = WorkshopTaskProgress.progressPercent(bakeState.getProgress(), bakeState.getTotal());
        boolean byPercent = bakeState.getTotal() > 0 && pct >= CONFIRM_CANCEL_MIN_PERCENT;
        String message = byPercent
                ? AppLocale.trf(
                        "「%s」已烘焙 %d%%，取消后当前进度不会保存。",
                        "\"%s\" is %d%% baked. Cancelling will discard current progress.",
                        targetTitle, pct)
                : AppLocale.trf(
                        "「%s」已烘焙超过 1 分钟，取消后当前进度不会保存。",
                        "\"%s\" has been baking for over a minute. Cancelling will discard current progress.",
                        targetTitle);
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("取消烘焙？", "Cancel Bake?"))
                .message(message)
                .negative(AppLocale.tr("继续烘焙", "Keep Baking"), null)
                .destructive(AppLocale.tr("取消烘焙", "Cancel Bake"), () -> executeCancelBakeTask(targetJobId)));
    }

    private void executeCancelBakeTask(String expectedJobId) {
        if (cancellingBake || !WorkshopTaskProgress.showsBake(bakeState)
                || !bakeState.getJobId().equals(expectedJobId)) {
            return;
        }
        cancellingBake = true;
        cancellingBakeJobId = bakeState.getJobId();
        renderAll();
        WorkshopService.cancelStandaloneBake(this);
        WallpaperBakeLauncher.cancelBake(this);
    }

    private void onTaskCancelled(WorkshopTasks.Job job) {
        if (job.progressKey().equals(highlightKey)) {
            highlightKey = null;
        }
        renderAll();
        if (job.cleanupPending) {
            return;
        }
        var current = WorkshopTasks.read(this, job.queue());
        if (current == null || !current.blocksQueue() || !current.matchesMode(directMode())) {
            startWorkshopQueue(job.queue());
        }
    }

    private String formatSpeedAndEta(long speedBytesPerSec, long remainingBytes, boolean canShowEta) {
        if (speedBytesPerSec <= 0L) {
            return "";
        }
        String speedText = Formatter.formatFileSize(this, speedBytesPerSec) + "/s";
        if (canShowEta && remainingBytes > 0L) {
            long secs = (remainingBytes + speedBytesPerSec - 1L) / speedBytesPerSec;
            return speedText + " · " + DateUtils.formatElapsedTime(secs);
        }
        return speedText;
    }

    private String taskMessage(WorkshopTasks.Job job) {
        if ((job.resumable() || job.queued()) && !job.matchesMode(directMode())) {
            return job.directDownload
                    ? AppLocale.tr("免登录下载已暂停", "Sign-in-free Download paused")
                    : AppLocale.tr("Steam 账号下载已暂停", "Steam account download paused");
        }
        return job.message;
    }

    private static String workshopKey(WorkshopTasks.Job job) {
        return "ws:" + job.queue().name() + ":" + job.progressKey();
    }

    private static QueueLane toQueueLane(Queue queue) {
        return switch (queue) {
            case DOWNLOAD -> QueueLane.DOWNLOAD;
            case CONVERSION -> QueueLane.CONVERSION;
            case BAKE -> QueueLane.BAKE;
        };
    }

    private static String workshopBadge(WorkshopTasks.Job job) {
        if (job.bakeTask) {
            return AppLocale.tr("视频烘焙", "Video Bake");
        }
        if (job.localConversion) {
            return AppLocale.tr("MPKG 转换", "MPKG Convert");
        }
        return job.directDownload
                ? AppLocale.tr("免登录下载", "Direct Download")
                : AppLocale.tr("Steam 下载", "Steam Download");
    }

    private static String failedDefaultLabel(WorkshopTasks.Job job) {
        return job.bakeTask ? AppLocale.tr("烘焙失败", "Bake failed")
                : job.localConversion ? AppLocale.tr("转换失败", "Conversion failed")
                : AppLocale.tr("下载失败", "Download failed");
    }

    private static String resolveTargetName(Map<String, String> targets, @Nullable String targetId) {
        if (targetId != null && targets != null) {
            String name = targets.get(targetId);
            if (name != null && !name.trim().isEmpty()) {
                return name.trim();
            }
        }
        return AppLocale.tr("官方 App", "Official App");
    }

    private static String compactReason(@Nullable String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return "";
        }
        int nl = text.indexOf('\n');
        if (nl >= 0) {
            text = text.substring(0, nl).trim();
        }
        return text.replace("，已自动跳过", "")
                .replace(", skipped automatically", "")
                .replace("; skipped automatically", "")
                .replace(" and was skipped automatically", "")
                .trim();
    }

    private static boolean hasMeaningfulProgress(WorkshopTasks.Job job) {
        if (job == null || job.failed() || job.queued()) {
            return false;
        }
        int pct = WorkshopTaskProgress.progressPercent(job.completed, job.total);
        if (job.total > 0 && pct >= CONFIRM_CANCEL_MIN_PERCENT) {
            return true;
        }
        if (job.bakeTask && WallpaperBakeState.STATE_FINALIZING.equals(job.bakeStage)) {
            return true;
        }
        long elapsed = Math.max(
                WorkshopService.runningElapsedMs(job),
                WorkshopTaskProgress.runningDurationMs(job.progressKey()));
        return WorkshopService.running(job) && elapsed >= CONFIRM_CANCEL_MIN_DURATION_MS;
    }

    private static boolean hasMeaningfulBakeProgress(WallpaperBakeState state) {
        if (!WorkshopTaskProgress.showsBake(state)) {
            return false;
        }
        int pct = WorkshopTaskProgress.progressPercent(state.getProgress(), state.getTotal());
        if (state.getTotal() > 0 && pct >= CONFIRM_CANCEL_MIN_PERCENT) {
            return true;
        }
        if (WallpaperBakeState.STATE_FINALIZING.equals(state.getState())) {
            return true;
        }
        return !state.getJobId().isEmpty()
                && WorkshopTaskProgress.runningDurationMs("bake:" + state.getJobId()) >= CONFIRM_CANCEL_MIN_DURATION_MS;
    }
}
