package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import cn.mirage.mobilehelper.WorkshopTasks.Queue;
import cn.mirage.scene.WallpaperBakeLauncher;
import cn.mirage.scene.WallpaperBakeState;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DownloadProgressActivity extends SimpleScreen {
    static final String EXTRA_FOCUS_BAKE = "focusBake";
    private record CancelEvent(long seq, WorkshopTasks.Job job, boolean removed, boolean failed) {}

    /** Preserves in-flight cancellation state and background cleanup across configuration changes. */
    public static final class ProgressModel extends ViewModel {
        final Set<String> cancellingKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
        final MutableLiveData<Long> eventSignal = new MutableLiveData<>();
        private final ArrayDeque<CancelEvent> pendingEvents = new ArrayDeque<>();
        private final ExecutorService cleanupWorker =
                MirageExecutors.singleDaemonExecutor("mirage-workshop-cleanup");
        private final AtomicBoolean clearingFailed = new AtomicBoolean();
        private long nextSeq = 0L;

        boolean clearAllFailed(Context appContext) {
            if (!clearingFailed.compareAndSet(false, true)) return false;
            try {
                cleanupWorker.execute(() -> {
                    boolean failed = false;
                    try {
                        WorkshopTasks.clearAllFailed(appContext);
                    } catch (RuntimeException error) {
                        failed = true;
                    } finally {
                        clearingFailed.set(false);
                    }
                    postEvent(null, false, failed);
                });
                return true;
            } catch (RuntimeException rejected) {
                clearingFailed.set(false);
                return false;
            }
        }

        boolean cancelStopped(Context appContext, WorkshopTasks.Job job) {
            String targetKey = job.progressKey();
            if (!cancellingKeys.add(targetKey)) return false;
            try {
                cleanupWorker.execute(() -> {
                    boolean removed = false;
                    boolean failed = false;
                    try {
                        removed = WorkshopTasks.cancelQueued(appContext, job.queue(), targetKey)
                                || WorkshopTasks.cancelStopped(appContext, job.queue(), targetKey);
                    } catch (RuntimeException error) {
                        failed = true;
                    } finally {
                        cancellingKeys.remove(targetKey);
                    }
                    postEvent(job, removed, failed);
                });
                return true;
            } catch (RuntimeException rejected) {
                cancellingKeys.remove(targetKey);
                return false;
            }
        }

        private void postEvent(WorkshopTasks.Job job, boolean removed, boolean failed) {
            long seq;
            synchronized (pendingEvents) {
                seq = ++nextSeq;
                pendingEvents.addLast(new CancelEvent(seq, job, removed, failed));
            }
            eventSignal.postValue(seq);
        }

        List<CancelEvent> drainEvents() {
            synchronized (pendingEvents) {
                if (pendingEvents.isEmpty()) return Collections.emptyList();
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
    private String key;
    private record QueueSlot(Queue queue, String key) {}
    private record QueueLabel(Queue queue, String key, String title) {}
    private List<QueueLabel> queueLabels;
    private List<QueueSlot> queueStructure;
    private String queueHeaderSignature = "";
    private boolean queueHasFailures;
    private final java.util.Map<QueueSlot, MiuixButton> queueButtons = new java.util.HashMap<>();
    private WorkshopTasks.Job selected;
    private LinearLayout bakeCard;
    private TextView bakeTitle, bakePhase, bakeFrames;
    private ProgressBar bakeProgress;
    private MiuixButton cancelBakeBtn;
    private WallpaperBakeState bakeState = new WallpaperBakeState();
    private boolean cancellingBake;
    private String cancellingBakeJobId = "";
    private LinearLayout detail, queue;
    private TextView title, phase, bytes, rate;
    private ProgressBar progress;
    private MiuixButton pause, skip, cancel, watch;
    private final Runnable refreshTask = this::renderTask;
    private final Runnable refreshRate = this::renderRate;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener taskChanged = (prefs, name) -> {
        if (WorkshopTasks.isTaskPreference(name)) {
            body.removeCallbacks(refreshTask);
            body.post(refreshTask);
        }
    };

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }
    @Override boolean observesBakeState() { return true; }

    @Override void onBakeStateChanged(WallpaperBakeState state) {
        bakeState = state != null ? state : new WallpaperBakeState();
        if (!WorkshopTaskProgress.showsBake(bakeState) || !bakeState.getJobId().equals(cancellingBakeJobId)) {
            cancellingBake = false;
            cancellingBakeJobId = "";
        }
        renderBakeTask();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        model = new ViewModelProvider(this).get(ProgressModel.class);
        key = state == null ? getIntent().getStringExtra("instance") : state.getString("instance");
        header(AppLocale.tr("任务队列", "Task Queue"));
        styleSettingsPage();
        bakeCard = settingsCard();
        bakeTitle = text(bakeCard, "", 20);
        bakeTitle.setMaxLines(2);
        bakeTitle.setEllipsize(TextUtils.TruncateAt.END);
        bakePhase = text(bakeCard, "", 15);
        bakeFrames = text(bakeCard, "", 14);
        bakeProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bakeProgress.setMax(100);
        bakeCard.addView(bakeProgress, new LinearLayout.LayoutParams(MATCH_PARENT, dp(10)));
        cancelBakeBtn = button(bakeCard, AppLocale.tr("取消烘焙", "Cancel Bake"), view -> cancelBakeTask());
        bakeCard.setVisibility(View.GONE);
        detail = settingsCard();
        title = text(detail, "", 20);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        phase = text(detail, "", 15);
        bytes = text(detail, "", 14);
        rate = text(detail, "", 14);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        detail.addView(progress, new LinearLayout.LayoutParams(MATCH_PARENT, dp(10)));
        LinearLayout actions = new LinearLayout(this);
        detail.addView(actions);
        pause = button(actions, AppLocale.tr("暂停", "Pause"), view -> togglePause());
        pause.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        skip = button(actions, AppLocale.tr("跳过", "Skip"), view -> skipTask());
        skip.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        skip.setVisibility(View.GONE);
        cancel = button(actions, AppLocale.tr("取消下载", "Cancel Download"), view -> cancelTask());
        cancel.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        watch = button(detail, AppLocale.tr("边下边看", "Stream Preview"), view -> {
            if (selected != null) startActivity(new android.content.Intent(this, WallpaperVideoActivity.class)
                    .putExtra("id", selected.id).putExtra("title", selected.title).putExtra("stream", selected.progressKey()));
        });
        queue = settingsCard();
        button(body, AppLocale.tr("关闭", "Close"), view -> finish());
        model.eventSignal.observe(this, seq -> {
            for (CancelEvent evt : model.drainEvents()) {
                if (evt.job() == null) {
                    renderTask();
                    if (evt.failed()) {
                        toast(AppLocale.tr("无法清空失败记录，请重试", "Unable to clear failed records; please retry"));
                    }
                } else if (evt.failed()) {
                    renderTask();
                    toast(AppLocale.tr("无法取消任务，请重试", "Unable to cancel task; please retry"));
                } else if (evt.removed()) {
                    onTaskCancelled(evt.job());
                } else {
                    renderTask();
                }
            }
        });
    }

    @Override protected void onStart() {
        super.onStart();
        WorkshopTasks.taskPreferences(this).registerOnSharedPreferenceChangeListener(taskChanged);
        renderTask();
        renderBakeTask();
        if (getIntent().getBooleanExtra(EXTRA_FOCUS_BAKE, false)) {
            scroll.post(() -> scroll.scrollTo(0, 0));
        }
    }

    @Override protected void onStop() {
        body.removeCallbacks(refreshTask);
        rate.removeCallbacks(refreshRate);
        WorkshopTasks.taskPreferences(this).unregisterOnSharedPreferenceChangeListener(taskChanged);
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("instance", key);
    }

    private void renderTask() {
        WorkshopTasks.TaskSnapshot snap = WorkshopTasks.snapshot(this);
        List<WorkshopTasks.Job> tasks = snap.allTasks();
        WorkshopTasks.Job fallbackSelection = null;
        if (key == null && getIntent().getBooleanExtra(EXTRA_FOCUS_BAKE, false)) {
            fallbackSelection = snap.bakeCurrent();
            if (fallbackSelection == null && !snap.bakeQueued().isEmpty()) {
                fallbackSelection = snap.bakeQueued().get(0);
            }
            if (fallbackSelection == null && !snap.bakeFailed().isEmpty()) {
                fallbackSelection = snap.bakeFailed().get(0);
            }
        }
        if (fallbackSelection == null && !tasks.isEmpty()) {
            fallbackSelection = tasks.get(0);
        }
        final WorkshopTasks.Job defaultSelection = fallbackSelection;
        selected = tasks.stream().filter(task -> task.progressKey().equals(key)).findFirst()
                .orElse(defaultSelection);
        key = selected == null ? null : selected.progressKey();
        detail.setVisibility(selected == null ? View.GONE : View.VISIBLE);
        if (selected != null) renderSelected(snap);
        else rate.removeCallbacks(refreshRate);

        renderBakeTask(snap);

        var labels = tasks.stream().map(task -> new QueueLabel(task.queue(), task.progressKey(),
                queueItemText(task))).toList();
        String headerSig = queueHeaderSignature(snap);
        boolean hasFailures = snap.hasFailures();
        if (labels.equals(queueLabels) && headerSig.equals(queueHeaderSignature) && hasFailures == queueHasFailures) return;
        queueLabels = labels;
        var structure = labels.stream().map(label -> new QueueSlot(label.queue(), label.key())).toList();
        if (structure.equals(queueStructure) && headerSig.equals(queueHeaderSignature) && hasFailures == queueHasFailures) {
            for (QueueLabel label : labels) {
                MiuixButton existing = queueButtons.get(new QueueSlot(label.queue(), label.key()));
                if (existing != null) existing.setText(label.title());
            }
            return;
        }
        queueStructure = structure;
        queueHeaderSignature = headerSig;
        queueHasFailures = hasFailures;
        queueButtons.clear();
        queue.removeAllViews();
        for (Queue lane : Queue.values()) {
            text(queue, laneHeader(lane, snap), 16);
            boolean empty = true;
            for (QueueLabel label : labels) {
                if (lane != label.queue()) continue;
                empty = false;
                MiuixButton itemButton = button(queue, label.title(), view -> {
                    key = label.key();
                    renderTask();
                    scroll.scrollTo(0, 0);
                });
                queueButtons.put(new QueueSlot(label.queue(), label.key()), itemButton);
            }
            if (empty) text(queue, AppLocale.tr("暂无任务", "No tasks"), 14);
        }
        if (hasFailures) {
            button(queue, AppLocale.tr("清空失败记录", "Clear Failed"), view ->
                    model.clearAllFailed(getApplicationContext()));
        }
    }

    private static String laneHeader(Queue lane, WorkshopTasks.TaskSnapshot snap) {
        String base = switch (lane) {
            case DOWNLOAD -> AppLocale.tr("下载队列", "Download Queue");
            case CONVERSION -> AppLocale.tr("转换队列", "Conversion Queue");
            case BAKE -> AppLocale.tr("烘焙队列", "Bake Queue");
        };
        int active = snap.current(lane) != null ? 1 : 0;
        int total = active + snap.queued(lane).size() + snap.failed(lane).size();
        return total > 0 ? base + " (" + total + ")" : base;
    }

    private static String queueHeaderSignature(WorkshopTasks.TaskSnapshot snap) {
        StringBuilder sb = new StringBuilder();
        for (Queue lane : Queue.values()) {
            sb.append(snap.current(lane) != null ? 1 : 0).append(',')
                    .append(snap.queued(lane).size()).append(',')
                    .append(snap.failed(lane).size()).append('|');
        }
        return sb.toString();
    }

    private String queueItemText(WorkshopTasks.Job task) {
        String prefix = task.failed() ? AppLocale.tr("[已跳过] ", "[Skipped] ") : "";
        if (task.bakeTask && WorkshopService.running(task)) {
            String stage = WorkshopTaskProgress.bakeStageLabel(task.bakeStage);
            String msg = task.message.isEmpty() ? stage : task.message;
            String pct = task.total > 0 ? " (" + WorkshopTaskProgress.progressPercent(task.completed, task.total) + "%)" : "";
            return prefix + task.title + " · " + msg + pct;
        }
        return prefix + task.title + " · " + taskMessage(task);
    }

    @Override void onDownloadModeChanged() { renderTask(); }

    private String taskMessage(WorkshopTasks.Job job) {
        if ((job.resumable() || job.queued()) && !job.matchesMode(directMode()))
            return job.directDownload
                    ? AppLocale.tr("免登录下载已暂停", "Sign-in-free Download paused")
                    : AppLocale.tr("Steam 账号下载已暂停", "Steam account download paused");
        return job.message;
    }

    private void renderSelected() {
        renderSelected(WorkshopTasks.snapshot(this));
    }

    private void renderSelected(WorkshopTasks.TaskSnapshot snap) {
        WorkshopTasks.Job job = selected;
        boolean active = WorkshopService.running(job);
        boolean queued = job.queued();
        boolean cleaning = model.cancellingKeys.contains(job.progressKey());
        boolean stopping = cleaning || (active && job.isStoppingTransition());
        title.setText(job.title);
        if (job.bakeTask) {
            String stage = queued ? AppLocale.tr("等待烘焙", "Queued for bake")
                    : job.paused() ? AppLocale.tr("烘焙已暂停", "Bake paused")
                    : job.failed() ? AppLocale.tr("烘焙失败", "Bake failed")
                    : active ? WorkshopTaskProgress.bakeStageLabel(job.bakeStage)
                    : AppLocale.tr("烘焙已中断", "Bake interrupted");
            String msg = taskMessage(job);
            phase.setText(cleaning ? WorkshopService.cancellingMessage()
                    : active ? (msg.isEmpty() ? stage : stage + " · " + msg)
                    : (msg.isEmpty() ? stage : msg));
            int pct = WorkshopTaskProgress.progressPercent(job.completed, job.total);
            if (job.total > 0) {
                bytes.setText(AppLocale.trf("%d / %d 帧 (%d%%)", "%d / %d frames (%d%%)", job.completed, job.total, pct));
                bytes.setVisibility(View.VISIBLE);
            } else {
                bytes.setVisibility(View.GONE);
            }
            progress.setIndeterminate(job.total == 0 && (active || cleaning));
            progress.setProgress(job.total > 0 ? pct : 0);
            if (active) {
                pause.setVisibility(View.GONE);
            } else {
                pause.setVisibility(job.resumable() || queued ? View.VISIBLE : View.GONE);
                pause.setText(job.failed()
                        ? AppLocale.tr("重试", "Retry")
                        : queued ? AppLocale.tr("优先烘焙", "Bake Next")
                        : AppLocale.tr("重新烘焙", "Re-bake"));
            }
            boolean canSkip = active && !snap.queued(job.queue()).isEmpty();
            skip.setVisibility(canSkip ? View.VISIBLE : View.GONE);
            skip.setEnabled(!stopping);
            pause.setEnabled(!stopping);
            cancel.setText(job.failed()
                    ? AppLocale.tr("移除记录", "Remove Entry")
                    : AppLocale.tr("取消烘焙", "Cancel Bake"));
            cancel.setVisibility(job.resumable() || queued ? View.VISIBLE : View.GONE);
            cancel.setEnabled(!stopping);
            renderRate();
            return;
        }
        phase.setText(cleaning ? WorkshopService.cancellingMessage()
                : !active && job.running() && job.matchesMode(directMode())
                ? AppLocale.tr("任务已中断，可以继续", "Task interrupted; ready to resume")
                : taskMessage(job));
        bytes.setText(job.total > 0 ? Formatter.formatFileSize(this, job.completed) + " / "
                + Formatter.formatFileSize(this, job.total) : Formatter.formatFileSize(this, job.completed));
        bytes.setVisibility(job.localConversion ? View.GONE : View.VISIBLE);
        progress.setIndeterminate(job.total == 0 && (active || cleaning));
        progress.setProgress(job.total > 0 ? (int) Math.min(100, 100.0 * job.completed / job.total) : 0);
        pause.setText(active ? AppLocale.tr("暂停", "Pause")
                : job.failed() ? AppLocale.tr("重试", "Retry")
                : !queued ? AppLocale.tr("继续", "Resume")
                : job.localConversion ? AppLocale.tr("开始转换", "Convert")
                : AppLocale.tr("开始下载", "Start Download"));
        pause.setVisibility(job.resumable() || queued ? View.VISIBLE : View.GONE);
        WorkshopTasks.Job current = snap.current(job.queue());
        boolean switching = current != null && WorkshopService.running(current)
                && current.isSwitchingTransition();
        pause.setEnabled(!stopping && (active || !job.matchesMode(directMode()) || job.failed()
                || (queued ? !switching : !WorkshopService.running(job.queue()))));
        boolean canSkip = active && !snap.queued(job.queue()).isEmpty();
        skip.setVisibility(canSkip ? View.VISIBLE : View.GONE);
        skip.setEnabled(!stopping);
        cancel.setText(job.failed()
                ? AppLocale.tr("移除记录", "Remove Entry")
                : job.localConversion ? AppLocale.tr("取消转换", "Cancel Conversion")
                : AppLocale.tr("取消下载", "Cancel Download"));
        cancel.setVisibility(job.resumable() || queued ? View.VISIBLE : View.GONE);
        cancel.setEnabled(!stopping);
        renderRate();
    }

    private void renderRate() {
        rate.removeCallbacks(refreshRate);
        WorkshopTasks.Job job = selected;
        if (job == null) return;
        var stream = WorkshopService.preview;
        watch.setVisibility(!job.bakeTask && !job.localConversion
                && stream != null && stream.key.equals(job.progressKey()) && stream.available() ? View.VISIBLE : View.GONE);
        long speed = WorkshopService.downloadSpeed(job);
        long remaining = Math.max(0, job.total - job.completed);
        String speedText = speed > 0 ? Formatter.formatFileSize(this, speed) + "/s" : "—";
        String eta = speed > 0 && job.total > 0 ? DateUtils.formatElapsedTime((remaining + speed - 1) / speed) : "—";
        rate.setText(getString(R.string.workshop_download_rate, speedText, eta));
        rate.setVisibility(job.localConversion || job.bakeTask ? View.GONE : View.VISIBLE);
        if (WorkshopService.running(job) && !job.localConversion && !job.bakeTask) rate.postDelayed(refreshRate, 1000);
    }

    private void skipTask() {
        WorkshopTasks.Job job = selected;
        if (job == null || !WorkshopService.running(job)) return;
        try {
            startService(WorkshopService.command(this, WorkshopService.SKIP, job));
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法跳过任务，请重试", "Unable to skip task; please retry"));
        }
    }

    private void togglePause() {
        WorkshopTasks.Job job = selected;
        if (job == null) return;
        if (WorkshopService.running(job)) {
            try {
                startService(WorkshopService.command(this, WorkshopService.PAUSE, job));
            } catch (RuntimeException error) {
                toast(AppLocale.tr("无法暂停任务，请重试", "Unable to pause task; please retry"));
            }
        } else if (job.failed()) retryWorkshopJob(job);
        else if (job.queued()) startQueuedWorkshopJob(job);
        else resumeWorkshopJob(job);
    }

    private void cancelTask() {
        WorkshopTasks.Job job = selected;
        if (job == null || model.cancellingKeys.contains(job.progressKey())) return;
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
            renderSelected();
        }
    }

    private void renderBakeTask() {
        renderBakeTask(WorkshopTasks.snapshot(this));
    }

    private void renderBakeTask(WorkshopTasks.TaskSnapshot snap) {
        if (bakeCard == null) return;
        WorkshopTasks.Job bakeCurrent = snap != null ? snap.bakeCurrent() : null;
        boolean coveredByQueue = bakeCurrent != null
                && (bakeCurrent.progressKey().equals(bakeState.getJobId())
                || (!bakeState.getSourceId().isEmpty() && bakeCurrent.id.equals(bakeState.getSourceId())));
        if (coveredByQueue || !WorkshopTaskProgress.showsBake(bakeState)) {
            bakeCard.setVisibility(View.GONE);
            return;
        }
        bakeCard.setVisibility(View.VISIBLE);
        bakeTitle.setText(bakeState.getTitle());
        String stage = WorkshopTaskProgress.bakeStageLabel(bakeState);
        String msg = bakeState.getMessage();
        bakePhase.setText(cancellingBake
                ? AppLocale.tr("正在取消烘焙…", "Cancelling bake…")
                : (msg.isEmpty() ? stage : stage + " · " + msg));
        boolean determinate = !cancellingBake && bakeState.getTotal() > 0;
        int pct = WorkshopTaskProgress.progressPercent(bakeState.getProgress(), bakeState.getTotal());
        if (determinate) {
            bakeFrames.setText(AppLocale.trf(
                    "%d / %d 帧 (%d%%)", "%d / %d frames (%d%%)",
                    bakeState.getProgress(), bakeState.getTotal(), pct));
            bakeFrames.setVisibility(View.VISIBLE);
        } else {
            bakeFrames.setVisibility(View.GONE);
        }
        bakeProgress.setIndeterminate(!determinate);
        if (determinate) bakeProgress.setProgress(pct);
        cancelBakeBtn.setEnabled(!cancellingBake);
    }

    private void cancelBakeTask() {
        if (cancellingBake || !WorkshopTaskProgress.showsBake(bakeState)) return;
        cancellingBake = true;
        cancellingBakeJobId = bakeState.getJobId();
        renderBakeTask();
        WorkshopService.cancelStandaloneBake(this);
        WallpaperBakeLauncher.cancelBake(this);
    }

    private void onTaskCancelled(WorkshopTasks.Job job) {
        if (job.progressKey().equals(key)) key = null;
        renderTask();
        var current = WorkshopTasks.read(this, job.queue());
        if (current == null || !current.blocksQueue() || !current.matchesMode(directMode())) startWorkshopQueue(job.queue());
    }
}
