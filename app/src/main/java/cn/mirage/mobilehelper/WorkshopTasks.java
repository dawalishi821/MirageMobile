package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.SharedPreferences;
import cn.mirage.mobilehelper.protocol.MobilePackage;
import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.ScenePropertyStore;
import cn.mirage.scene.VideoWallpaperState;
import cn.mirage.scene.WallpaperBakeConfig;
import cn.mirage.scene.WallpaperPlaylist;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

final class WorkshopTasks {
    static final String LOCAL_SOURCE = "source";
    static final String LOCAL_PACKAGE = "wallpaper.mpkg";
    private static final Pattern LOCAL_ID = Pattern.compile("local-[0-9a-f]{32}");
    private static final int MAX_FAILED_HISTORY = 30;
    private static final String DELETION_PREFIX = "pendingWallpaperDeletion:";
    private static final String ATTEMPT_PREFIX = "attempt:";
    private static final String FILES_REMOVED = "filesRemoved";
    private static final String DEFERRED_BATCH = "deferredDownloadBatch";

    enum Queue {
        DOWNLOAD("job", "queue", "failedDownloads"),
        CONVERSION("conversionJob", "conversionQueue", "failedConversions"),
        BAKE("bakeJob", "bakeQueue", "failedBakes");

        final String currentKey, pendingKey, failedKey;

        Queue(String currentKey, String pendingKey, String failedKey) {
            this.currentKey = currentKey;
            this.pendingKey = pendingKey;
            this.failedKey = failedKey;
        }
    }

    enum JobState {
        QUEUED,
        PAUSED,
        DOWNLOADING,
        CONVERTING,
        BAKING,
        RAW,
        READY,
        DONE,
        SUCCEEDED,
        FAILED,
        CANCELLED,
        UNKNOWN;

        static JobState fromWire(String raw) {
            if (raw == null || raw.isEmpty()) {
                return UNKNOWN;
            }
            return switch (raw) {
                case "QUEUED" -> QUEUED;
                case "PAUSED" -> PAUSED;
                case "DOWNLOADING" -> DOWNLOADING;
                case "CONVERTING" -> CONVERTING;
                case "BAKING" -> BAKING;
                case "RAW" -> RAW;
                case "READY" -> READY;
                case "DONE" -> DONE;
                case "SUCCEEDED" -> SUCCEEDED;
                case "FAILED" -> FAILED;
                case "CANCELLED" -> CANCELLED;
                default -> UNKNOWN;
            };
        }
    }

    enum Transition {
        NONE,
        SWITCHING,
        CANCELLING,
        PAUSING,
        SKIPPING,
        STALLED,
        WAITING_FOR_STEAM;

        boolean isStopping() {
            return switch (this) {
                case SWITCHING, CANCELLING, PAUSING, SKIPPING, STALLED -> true;
                default -> false;
            };
        }

        static Transition fromWire(String raw) {
            if (raw == null || raw.isEmpty()) {
                return NONE;
            }
            try {
                return Transition.valueOf(raw);
            } catch (IllegalArgumentException ignored) {
                return NONE;
            }
        }
    }

    static final class Job {
        String id = "";
        String title = "";
        String state = "";
        String message = "";
        String preview = "";
        String rating = "";
        String instance = "";
        String executionId = "";
        boolean downloadOnly;
        boolean localConversion;
        boolean directDownload;
        boolean bakeTask;
        boolean resumeOnSteamMode;
        boolean cleanupPending;
        String directStagingId = "";
        String steamStagingId = "";
        String bakeStage = "";
        String officialSendTarget = "";
        boolean deleteMpkgAfterSend;
        boolean exportVideoAfterBake;
        Transition transition = Transition.NONE;
        SceneExportOptions sceneOptions = SceneExportOptions.DEFAULT;
        WallpaperBakeConfig bakeConfig;
        long completed;
        long total;

        static Job forBake(WallpaperBakeConfig config, String previewPath) {
            if (config == null || !config.isValid()) {
                throw new IllegalArgumentException(AppLocale.tr("无效烘焙配置", "Invalid bake configuration"));
            }
            Job job = new Job();
            job.bakeTask = true;
            job.bakeConfig = config;
            job.id = !config.getSourceId().isEmpty() ? config.getSourceId() : config.getJobId();
            job.title = config.getTitle();
            job.rating = config.getRating();
            job.preview = previewPath != null ? previewPath : "";
            job.instance = !config.getJobId().isEmpty() ? config.getJobId() : "bake-" + UUID.randomUUID();
            markQueued(job);
            return job;
        }

        JobState stateEnum() {
            return JobState.fromWire(state);
        }

        boolean isStoppingTransition() {
            return transition != null && transition.isStopping();
        }

        boolean isCancellingTransition() {
            return transition == Transition.CANCELLING;
        }

        boolean isSwitchingTransition() {
            return transition == Transition.SWITCHING;
        }

        String stagingItem() {
            if (bakeTask || !localConversion) {
                return bakeTask ? "" : id;
            }
            return directStagingId.isEmpty() ? steamStagingId : directStagingId;
        }

        boolean directStage() {
            return localConversion ? !directStagingId.isEmpty() : directDownload;
        }

        void setDependencyStage(String item, boolean direct) {
            directStagingId = direct ? item : "";
            steamStagingId = direct ? "" : item;
        }

        Queue queue() {
            return bakeTask ? Queue.BAKE : localConversion ? Queue.CONVERSION : Queue.DOWNLOAD;
        }

        String progressKey() {
            return instance.isEmpty() ? "legacy:" + id : instance;
        }

        boolean queued() {
            return stateEnum() == JobState.QUEUED;
        }

        boolean canStartManually(String key, boolean direct) {
            return (queued() || (queue() == Queue.DOWNLOAD && paused()))
                    && matchesMode(direct) && progressKey().equals(key);
        }

        boolean paused() {
            return stateEnum() == JobState.PAUSED;
        }

        boolean running() {
            return switch (stateEnum()) {
                case DOWNLOADING, CONVERTING, BAKING -> true;
                default -> false;
            };
        }

        boolean failed() {
            return stateEnum() == JobState.FAILED;
        }

        boolean cancelled() {
            return stateEnum() == JobState.CANCELLED;
        }

        boolean completed() {
            JobState current = stateEnum();
            if (bakeTask) {
                return current == JobState.DONE || current == JobState.READY || current == JobState.SUCCEEDED;
            }
            return current == JobState.RAW || current == JobState.READY || current == JobState.DONE;
        }

        boolean blocksQueue() {
            return running() || paused();
        }

        boolean resumable() {
            return blocksQueue() || failed();
        }

        boolean matchesMode(boolean direct) {
            return bakeTask || localConversion || directDownload == direct;
        }

        boolean hasInterruptedStop() {
            return queue() == Queue.DOWNLOAD && isStoppingTransition() && !isSwitchingTransition();
        }

        boolean autoResumesOnSteam() {
            return paused() && queue() == Queue.DOWNLOAD && !directDownload
                    && resumeOnSteamMode && !hasInterruptedStop();
        }

        String unavailableInMode() {
            return directDownload
                    ? AppLocale.tr("请先开启免登录下载", "Enable sign-in-free downloads first")
                    : cn.mirage.steam.SteamCore.accountRequiredMessage();
        }
    }
    private static final Set<String> EXCLUSIVE_USE = new HashSet<>();
    private static final Map<String, Integer> SHARED_USE = new HashMap<>();
    private static final Set<String> DELETING = new HashSet<>();
    private static final Set<String> CLEANING_STAGES = new HashSet<>();
    private static final ConcurrentHashMap<Queue, Job> LIVE_PROGRESS = new ConcurrentHashMap<>();
    private static volatile long downloadCompletions;
    record VideoSource(File file, long offset, long length, String title, String name) {}

    static final class Downloaded {
        String id = "", title = "", type = "", rating = "Unknown";
        String description = "";
        File directory, packageFile, previewFile, videoFile;
        MobilePackage packageInfo;
        long size, packageSize, modified;
        boolean baked;
        boolean readyToSend() { return packageFile != null && packageFile.isFile(); }
        boolean local() { return isLocalId(id); }
        boolean hasVideo() { return videoFile != null || (packageInfo != null && packageInfo.videoLength > 0); }
        VideoSource videoSource() throws Exception {
            if (videoFile != null) {
                return new VideoSource(videoFile, 0, videoFile.length(), title, videoFile.getName());
            }
            if (!readyToSend()) {
                return null;
            }
            MobilePackage info = packageInfo == null ? MobilePackage.inspect(packageFile) : packageInfo;
            return info.videoLength > 0
                    ? new VideoSource(packageFile, info.videoOffset, info.videoLength, info.title, info.videoName)
                    : null;
        }
        boolean sameDisplayData(Downloaded previous) {
            return id.equals(previous.id) && title.equals(previous.title) && type.equals(previous.type)
                    && rating.equals(previous.rating) && size == previous.size
                    && packageSize == previous.packageSize && modified == previous.modified
                    && description.equals(previous.description)
                    && Objects.equals(previewFile, previous.previewFile)
                    && Objects.equals(packageFile, previous.packageFile)
                    && Objects.equals(videoFile, previous.videoFile)
                    && baked == previous.baked;
        }
    }
    private static JSONObject json(Job job) throws Exception {
        JSONObject obj = new JSONObject().put("id", job.id).put("title", job.title).put("state", job.state)
                .put("message", job.message).put("preview", job.preview).put("completed", job.completed)
                .put("total", job.total)
                .put("rating", job.rating).put("downloadOnly", job.downloadOnly)
                .put("localConversion", job.localConversion)
                .put("directDownload", job.directDownload).put("directStagingId", job.directStagingId)
                .put("resumeOnSteamMode", job.resumeOnSteamMode)
                .put("bakeTask", job.bakeTask)
                .put("bakeStage", job.bakeStage)
                .put("officialSendTarget", job.officialSendTarget != null ? job.officialSendTarget : "")
                .put("deleteMpkgAfterSend", job.deleteMpkgAfterSend)
                .put("exportVideoAfterBake", job.exportVideoAfterBake)
                .put("transition", (job.transition != null ? job.transition : Transition.NONE).name())
                .put("instance", job.progressKey()).put("sceneReduction", job.sceneOptions.reduction())
                .put("scenePixelArt", job.sceneOptions.pixelArt())
                .put("sceneBakeVideo", job.sceneOptions.bakeVideo())
                .put("sceneBakeShortEdge", job.sceneOptions.bakeShortEdge())
                .put("sceneBakeFps", job.sceneOptions.bakeFps())
                .put("sceneBakeDuration", job.sceneOptions.bakeDurationSeconds())
                .put("sceneBakeWarmup", job.sceneOptions.bakeWarmupSeconds())
                .put("sceneBakeAudio", job.sceneOptions.bakeIncludeAudio())
                .put("sceneBakePosX", (double) job.sceneOptions.bakePositionX())
                .put("sceneBakePosY", (double) job.sceneOptions.bakePositionY())
                .put("sceneBakeCropAlign", job.sceneOptions.bakeCropAlign())
                .put("sceneBakeCustomWidth", job.sceneOptions.bakeCustomWidth())
                .put("sceneBakeCustomHeight", job.sceneOptions.bakeCustomHeight())
                .put("sceneBakeUseHevc", job.sceneOptions.bakeUseHevc());
        if (!job.executionId.isEmpty()) {
            obj.put("executionId", job.executionId);
        }
        if (job.cleanupPending) {
            obj.put("cleanupPending", true);
        }
        if (!job.steamStagingId.isEmpty()) {
            obj.put("steamStagingId", job.steamStagingId);
        }
        if (job.bakeConfig != null) {
            obj.put("bakeConfig", job.bakeConfig.toJson());
        }
        return obj;
    }

    private static void validateTaskId(String id, boolean localConversion, boolean bakeTask) {
        if (bakeTask) {
            if (id == null || id.trim().isEmpty()) {
                throw new IllegalArgumentException(AppLocale.tr("无效烘焙任务 ID", "Invalid bake task ID"));
            }
            return;
        }
        if (localConversion && isLocalId(id)) {
            return;
        }
        cn.mirage.steam.SteamCore.parseId(id);
    }

    private static Job parse(JSONObject json) throws Exception {
        Job job = new Job(); job.id = json.getString("id");
        job.state = json.optString("state", "QUEUED");
        WallpaperBakeConfig bakeCfg = WallpaperBakeConfig.fromJson(json.optJSONObject("bakeConfig"));
        job.bakeTask = json.optBoolean("bakeTask") || "BAKING".equals(job.state) || bakeCfg != null;
        job.bakeStage = json.optString("bakeStage", "");
        job.officialSendTarget = json.optString("officialSendTarget", "");
        job.deleteMpkgAfterSend = json.optBoolean("deleteMpkgAfterSend", false);
        job.exportVideoAfterBake = json.optBoolean("exportVideoAfterBake", false);
        job.transition = Transition.fromWire(json.optString("transition", ""));
        job.bakeConfig = bakeCfg;
        job.localConversion = !job.bakeTask
                && (json.optBoolean("localConversion") || "CONVERTING".equals(job.state) || "READY".equals(job.state));
        validateTaskId(job.id, job.localConversion, job.bakeTask);
        job.title = json.optString("title", job.id);
        job.message = json.optString("message"); job.preview = json.optString("preview"); job.rating = json.optString(
                "rating");
        job.instance = json.optString("instance", "legacy:" + job.id);
        job.executionId = json.optString("executionId", "");
        job.downloadOnly = json.optBoolean("downloadOnly");
        job.directDownload = !job.localConversion && !job.bakeTask && json.optBoolean("directDownload");
        job.resumeOnSteamMode = json.optBoolean("resumeOnSteamMode");
        job.cleanupPending = job.failed() && json.optBoolean("cleanupPending");
        job.directStagingId = json.optString("directStagingId");
        job.steamStagingId = json.optString("steamStagingId");
        job.sceneOptions = new SceneExportOptions(
                json.optInt("sceneReduction", 4),
                json.optBoolean("scenePixelArt"),
                json.optBoolean("sceneBakeVideo", false),
                json.optInt("sceneBakeShortEdge", WallpaperBakeConfig.DEFAULT_SHORT_EDGE),
                json.optInt("sceneBakeFps", WallpaperBakeConfig.DEFAULT_FPS),
                json.optInt("sceneBakeDuration", WallpaperBakeConfig.DEFAULT_DURATION_SEC),
                json.optInt("sceneBakeWarmup", WallpaperBakeConfig.DEFAULT_WARMUP_SEC),
                json.optBoolean("sceneBakeAudio", true),
                (float) json.optDouble("sceneBakePosX", WallpaperBakeConfig.DEFAULT_POSITION),
                (float) json.optDouble("sceneBakePosY", WallpaperBakeConfig.DEFAULT_POSITION),
                json.optBoolean("sceneBakeCropAlign", true),
                json.optInt("sceneBakeCustomWidth", 0),
                json.optInt("sceneBakeCustomHeight", 0),
                json.optBoolean("sceneBakeUseHevc", false));
        job.completed = json.optLong("completed"); job.total = json.optLong("total"); return job;
    }

    static Job read(Context context) {
        return read(context, Queue.DOWNLOAD);
    }

    static synchronized Job read(Context context, Queue queue) {
        migrate(context);
        return read(taskPreferences(context), queue);
    }

    static synchronized Job read(SharedPreferences preferences, Queue queue) {
        return resolveCurrent(preferences, queue);
    }

    static synchronized void clearLiveProgressForTest() {
        LIVE_PROGRESS.clear();
    }

    private static Job copyJob(Job src) {
        Job copy = new Job();
        copy.id = src.id;
        copy.title = src.title;
        copy.state = src.state;
        copy.message = src.message;
        copy.preview = src.preview;
        copy.rating = src.rating;
        copy.instance = src.instance;
        copy.executionId = src.executionId;
        copy.downloadOnly = src.downloadOnly;
        copy.localConversion = src.localConversion;
        copy.directDownload = src.directDownload;
        copy.bakeTask = src.bakeTask;
        copy.resumeOnSteamMode = src.resumeOnSteamMode;
        copy.cleanupPending = src.cleanupPending;
        copy.directStagingId = src.directStagingId;
        copy.steamStagingId = src.steamStagingId;
        copy.bakeStage = src.bakeStage;
        copy.officialSendTarget = src.officialSendTarget != null ? src.officialSendTarget : "";
        copy.deleteMpkgAfterSend = src.deleteMpkgAfterSend;
        copy.exportVideoAfterBake = src.exportVideoAfterBake;
        copy.transition = src.transition != null ? src.transition : Transition.NONE;
        copy.sceneOptions = src.sceneOptions;
        copy.bakeConfig = src.bakeConfig;
        copy.completed = src.completed;
        copy.total = src.total;
        return copy;
    }

    private static Job readCurrent(SharedPreferences preferences, Queue queue) {
        try {
            String value = preferences.getString(queue.currentKey, "");
            return value.isEmpty() ? null : parse(new JSONObject(value));
        } catch (Exception ignored) { return null; }
    }

    /** Updates running progress under the class lock using non-blocking SharedPreferences apply(). */
    static synchronized void saveProgress(Context context, Job job) {
        saveProgress(taskPreferences(context), job);
    }

    static synchronized void saveProgress(SharedPreferences preferences, Job job) {
        if (job == null || !job.running()) {
            if (job != null) {
                save(preferences, job);
            }
            return;
        }
        Queue queue = job.queue();
        Job snapshot = copyJob(job);
        LIVE_PROGRESS.put(queue, snapshot);
        try {
            preferences.edit().putString(queue.currentKey, json(snapshot).toString()).apply();
        } catch (Exception ignored) {
            // Ignored: best-effort persistence or notification.
        }
    }

    static synchronized void save(Context context, Job job) {
        migrate(context);
        save(taskPreferences(context), job);
    }

    static synchronized void save(SharedPreferences preferences, Job job) {
        if (job == null) {
            return;
        }
        try {
            Queue queue = job.queue();
            if (job.completed() || job.cancelled()) {
                LIVE_PROGRESS.remove(queue);
                Job current = readCurrent(preferences, queue);
                if (current != null && current.progressKey().equals(job.progressKey())) {
                    if (queue == Queue.DOWNLOAD && job.completed()) {
                        downloadCompletions++;
                    }
                    commit(preferences.edit().remove(queue.currentKey));
                }
                resumeDeferredDeletions();
                return;
            }
            if (job.failed()) {
                LIVE_PROGRESS.remove(queue);
                List<Job> failures = readJobs(preferences, queue.failedKey);
                archiveFailureLocked(failures, job);
                var edit = writeJobs(preferences.edit(), queue.failedKey, failures);
                Job current = readCurrent(preferences, queue);
                if (current != null && current.progressKey().equals(job.progressKey())) {
                    edit.remove(queue.currentKey);
                }
                commit(edit);
                resumeDeferredDeletions();
                return;
            }
            if (job.running()) {
                LIVE_PROGRESS.put(queue, copyJob(job));
            } else {
                LIVE_PROGRESS.remove(queue);
            }
            commit(preferences.edit().putString(queue.currentKey, json(job).toString()));
        } catch (
                Exception error) {
                    throw new IllegalStateException(AppLocale.tr("无法保存任务状态", "Failed to save task status"), error);
                }
    }

    private static void archiveFailureLocked(List<Job> failures, Job failedJob) {
        if (failures.stream().anyMatch(item -> item.cleanupPending
                && item.progressKey().equals(failedJob.progressKey()) && item.matchesMode(failedJob.directDownload))) {
            return;
        }
        failures.removeIf(item -> !item.cleanupPending && item.matchesMode(failedJob.directDownload)
                && (item.progressKey().equals(failedJob.progressKey()) || item.id.equals(failedJob.id)));
        failures.add(0, copyJob(failedJob));
        int count = 0;
        for (var it = failures.iterator(); it.hasNext();) {
            if (!it.next().cleanupPending && ++count > MAX_FAILED_HISTORY) {
                it.remove();
            }
        }
    }

    static synchronized boolean enqueue(Context context, Job job) {
        migrate(context);
        boolean direct = (job.localConversion || job.bakeTask) ? new DirectWorkshop(context).modeEnabled()
                : job.directDownload;
        return enqueue(taskPreferences(context), direct, job);
    }

    static synchronized boolean enqueue(SharedPreferences preferences, boolean directMode, Job job) {
        validateTaskId(job.id, job.localConversion, job.bakeTask);
        if (deletionInProgressLocked(job)) {
            throw new IllegalStateException(AppLocale.tr("壁纸正在删除", "Wallpaper is being deleted"));
        }
        Queue lane = job.queue();
        boolean direct = (job.localConversion || job.bakeTask) ? directMode : job.directDownload;
        Job current = resolveCurrent(preferences, lane);
        List<Job> jobs = readJobs(preferences, lane.pendingKey);
        boolean duplicate = (current != null && current.id.equals(job.id)
                && (current.blocksQueue() || current.queued()) && current.matchesMode(direct))
                || jobs.stream().anyMatch(item -> item.id.equals(job.id)
                && (item.blocksQueue() || item.queued()) && item.matchesMode(direct));
        if (duplicate) {
            return false;
        }
        if (job.instance.isEmpty()) {
            job.instance = UUID.randomUUID().toString();
        }
        markQueued(job);
        jobs.add(job);
        var edit = writeQueue(preferences.edit(), lane, jobs);
        List<Job> failures = readJobs(preferences, lane.failedKey);
        if (failures.removeIf(item -> item.id.equals(job.id) && item.matchesMode(direct)
                && (!item.cleanupPending || !job.localConversion))) {
            writeJobs(edit, lane.failedKey, failures);
        }
        commit(edit);
        return true;
    }

    record DownloadBatch(int enqueued, String startKey) {
        boolean canStart() { return startKey != null; }
    }

    static boolean hasDeferredBatch(Context context) {
        return taskPreferences(context).contains(DEFERRED_BATCH);
    }

    static synchronized String pendingBatchKey(SharedPreferences prefs, boolean direct) {
        Set<String> keys = prefs.getStringSet(DEFERRED_BATCH, Set.of());
        if (keys.isEmpty()) {
            return null;
        }
        Job current = resolveCurrent(prefs, Queue.DOWNLOAD);
        List<Job> queued = readJobs(prefs, Queue.DOWNLOAD.pendingKey);
        boolean otherModePending = false;
        for (Job job : queued) {
            if (job.queued() && keys.contains(job.instance)) {
                if (job.matchesMode(direct)) {
                    return canAutoStart(current, queued, Queue.DOWNLOAD, direct) ? job.instance : null;
                }
                otherModePending = true;
            }
        }
        if (!otherModePending) {
            prefs.edit().remove(DEFERRED_BATCH).apply();
        }
        return null;
    }

    private static void writeDeferredKeys(SharedPreferences.Editor edit, Set<String> keys) {
        if (keys.isEmpty()) {
            edit.remove(DEFERRED_BATCH);
        } else {
            edit.putStringSet(DEFERRED_BATCH, keys);
        }
    }

    private static void clearDeferredMode(SharedPreferences.Editor edit, List<Job> jobs,
                                          Set<String> keys, boolean direct) {
        Set<String> remaining = new HashSet<>();
        for (Job job : jobs) {
            if (job.queued() && !job.matchesMode(direct) && keys.contains(job.instance)) {
                remaining.add(job.instance);
            }
        }
        writeDeferredKeys(edit, remaining);
    }

    /** A Steam account change leaves the sign-in-free queue alone. */
    static void invalidateBatchStart(SharedPreferences prefs) {
        invalidateBatchStart(prefs, false);
    }

    static synchronized void invalidateBatchStart(SharedPreferences prefs, boolean direct) {
        Set<String> keys = prefs.getStringSet(DEFERRED_BATCH, Set.of());
        if (keys.isEmpty()) {
            return;
        }
        List<Job> queued = readJobs(prefs, Queue.DOWNLOAD.pendingKey);
        boolean changed = false;
        for (Job job : queued) {
            if (job.queued() && job.matchesMode(direct) && keys.contains(job.instance)) {
                pauseBlocked(job);
                changed = true;
            }
        }
        if (!changed) {
            return;
        }
        var edit = writeQueue(prefs.edit(), Queue.DOWNLOAD, queued);
        clearDeferredMode(edit, queued, keys, direct);
        edit.apply();
    }

    static DownloadBatch enqueueDownloads(Context context, boolean direct, List<Job> batch) {
        synchronized (WorkshopTasks.class) {
            migrate(context);
        }
        return enqueueDownloads(taskPreferences(context), root(context), direct, batch);
    }

    static boolean isDownloadedFile(File file) {
        return file.isFile() && !Files.isSymbolicLink(file.toPath()) && file.length() > 0;
    }

    static boolean hasDownloadedProject(File dir) {
        return dir.isDirectory() && !Files.isSymbolicLink(dir.toPath())
                && isDownloadedFile(new File(dir, "project.json"));
    }

    static DownloadBatch enqueueDownloads(SharedPreferences preferences, File root, boolean direct, List<Job> batch) {
        File packages = new File(root, "packages");
        File content = new File(root, "content");
        // A download may finish while this batch waits on the disk executor. Only probe selected
        // items, outside the queue lock. Retry if a completed job left the queue during the probe.
        while (true) {
            long before = downloadCompletions;
            boolean safeRoot = !Files.isSymbolicLink(root.toPath());
            boolean checkPackages = safeRoot && !Files.isSymbolicLink(packages.toPath());
            boolean checkContent = safeRoot && !Files.isSymbolicLink(content.toPath());
            var missing = new LinkedHashMap<String, Job>();
            for (Job job : batch) {
                if (job.queue() != Queue.DOWNLOAD || !job.matchesMode(direct)) {
                    continue;
                }
                try {
                    validateTaskId(job.id, false, false);
                } catch (IllegalArgumentException invalid) {
                    continue;
                }
                if ((checkPackages && isDownloadedFile(new File(packages, job.id + ".mpkg")))
                        || (checkContent && hasDownloadedProject(new File(content, job.id)))) {
                    continue;
                }
                missing.putIfAbsent(job.id, job);
            }
            synchronized (WorkshopTasks.class) {
                if (before == downloadCompletions) {
                    return enqueueDownloadsLocked(preferences, direct, missing);
                }
            }
        }
    }

    /** One queue snapshot and one commit, preserving selection order within the selected download mode. */
    private static DownloadBatch enqueueDownloadsLocked(
            SharedPreferences preferences, boolean direct, Map<String, Job> selected) {
        selected.keySet().removeAll(DELETING);
        if (!CLEANING_STAGES.isEmpty()) {
            selected.values().removeIf(job -> CLEANING_STAGES.contains(stageKeyForJob(job)));
        }
        if (selected.isEmpty()) {
            return new DownloadBatch(0, null);
        }
        Queue lane = Queue.DOWNLOAD;
        Job current = resolveCurrent(preferences, lane);
        String oldPending = preferences.getString(lane.pendingKey, null);
        List<Job> pending = parseJobs(oldPending, lane.pendingKey);
        if (current != null && (current.blocksQueue() || current.queued()) && current.matchesMode(direct)) {
            selected.remove(current.id);
        }
        for (Job item : pending) {
            if ((item.blocksQueue() || item.queued()) && item.matchesMode(direct)) {
                selected.remove(item.id);
            }
        }
        if (selected.isEmpty()) {
            return new DownloadBatch(0, null);
        }
        for (Job job : selected.values()) {
            if (job.instance.isEmpty()) {
                job.instance = UUID.randomUUID().toString();
            }
            markQueued(job);
            pending.add(job);
        }
        var edit = writeQueue(preferences.edit(), lane, pending);
        boolean autoStart = canAutoStart(current, pending, lane, direct);
        Set<String> oldKeys = preferences.getStringSet(DEFERRED_BATCH, null);
        if (autoStart) {
            // Persist in the queue transaction. The process may leave the foreground before
            // the service has claimed a job. A cancelled and re-added item has a different ID.
            Set<String> keys = oldKeys == null ? new HashSet<>() : new HashSet<>(oldKeys);
            selected.values().forEach(job -> keys.add(job.instance));
            edit.putStringSet(DEFERRED_BATCH, keys);
        }
        String oldFailed = preferences.getString(lane.failedKey, null);
        List<Job> failures = parseJobs(oldFailed, lane.failedKey);
        boolean changedFailures = failures.removeIf(item -> item.matchesMode(direct) && selected.containsKey(item.id));
        if (changedFailures) {
            writeJobs(edit, lane.failedKey, failures);
        }
        if (!edit.commit()) {
            // SharedPreferences can publish in memory before reporting a failed disk write.
            var rollback = preferences.edit().putString(lane.pendingKey, oldPending);
            if (autoStart) {
                rollback.putStringSet(DEFERRED_BATCH, oldKeys);
            }
            if (changedFailures) {
                rollback.putString(lane.failedKey, oldFailed);
            }
            rollback.apply();
            throw new IllegalStateException(AppLocale.tr("无法保存下载队列", "Failed to save the download queue"));
        }
        String startKey = autoStart && (!direct || DirectWorkshop.available())
                ? selected.values().iterator().next().instance : null;
        return new DownloadBatch(selected.size(), startKey);
    }

    static synchronized void handOffToConversion(Context context, Job download) throws Exception {
        handOffToConversion(taskPreferences(context), download);
    }

    static synchronized void handOffToConversion(SharedPreferences preferences, Job download) throws Exception {
        List<Job> pending = readJobs(preferences, Queue.CONVERSION.pendingKey);
        Job currentConv = resolveCurrent(preferences, Queue.CONVERSION);
        boolean alreadyInConversion = (
                currentConv != null && currentConv.id.equals(download.id) && currentConv.blocksQueue())
                || pending.stream()
                .anyMatch(item -> item.id.equals(download.id) && (item.blocksQueue() || item.queued()));
        // Move the same task ID atomically so a restart cannot lose the conversion.
        LIVE_PROGRESS.remove(Queue.DOWNLOAD);
        downloadCompletions++;
        var edit = preferences.edit().remove(Queue.DOWNLOAD.currentKey);
        if (!alreadyInConversion) {
            Job conversion = parse(json(download));
            conversion.bakeTask = false;
            conversion.bakeStage = "";
            conversion.bakeConfig = null;
            conversion.localConversion = true;
            conversion.directDownload = false;
            conversion.directStagingId = "";
            conversion.steamStagingId = "";
            conversion.resumeOnSteamMode = false;
            conversion.completed = conversion.total = 0;
            markQueued(conversion);
            pending.add(conversion);
            writeQueue(edit, Queue.CONVERSION, pending);
            List<Job> failures = readJobs(preferences, Queue.CONVERSION.failedKey);
            if (failures.removeIf(item -> !item.cleanupPending && item.id.equals(download.id))) {
                writeJobs(edit, Queue.CONVERSION.failedKey, failures);
            }
        }
        commit(edit);
    }

    private static void markQueued(Job job) {
        job.state = "QUEUED";
        job.transition = Transition.NONE;
        job.message = job.bakeTask
                ? AppLocale.tr("等待烘焙", "Queued for bake")
                : job.localConversion
                ? AppLocale.tr("等待转换", "Queued for conversion")
                : AppLocale.tr("等待下载", "Queued for download");
    }

    static ArrayList<Job> queued(Context context) { return queued(context, Queue.DOWNLOAD); }

    static synchronized ArrayList<Job> queued(Context context, Queue queue) {
        migrate(context);
        return queued(taskPreferences(context), queue);
    }

    static synchronized ArrayList<Job> queued(SharedPreferences preferences, Queue queue) {
        return readJobs(preferences, queue.pendingKey);
    }

    static synchronized boolean hasStartableQueued(Context context, Queue queue) {
        boolean direct = new DirectWorkshop(context).modeEnabled();
        return nextQueued(read(context, queue), queued(context, queue), queue, direct) != null;
    }

    static synchronized boolean reorderQueued(Context context, Queue queue, String fromKey, String toKey) {
        migrate(context);
        return reorderQueued(taskPreferences(context), queue, fromKey, toKey);
    }

    static synchronized boolean reorderQueued(
            SharedPreferences preferences, Queue queue, String fromKey, String toKey) {
        if (queue == null || fromKey == null || toKey == null
                || fromKey.isEmpty() || toKey.isEmpty() || fromKey.equals(toKey)) {
            return false;
        }
        List<Job> jobs = readJobs(preferences, queue.pendingKey);
        if (jobs.size() <= 1) {
            return false;
        }
        int fromIdx = -1;
        int toIdx = -1;
        for (int i = 0; i < jobs.size(); i++) {
            String key = jobs.get(i).progressKey();
            if (fromKey.equals(key)) {
                fromIdx = i;
            }
            if (toKey.equals(key)) {
                toIdx = i;
            }
        }
        if (fromIdx < 0 || toIdx < 0 || fromIdx == toIdx) {
            return false;
        }
        Job moved = jobs.remove(fromIdx);
        jobs.add(toIdx, moved);
        commit(writeQueue(preferences.edit(), queue, jobs));
        return true;
    }

    static synchronized List<Job> failed(Context context, Queue queue) {
        migrate(context);
        return failed(taskPreferences(context), queue);
    }

    static synchronized List<Job> failed(SharedPreferences preferences, Queue queue) {
        return readJobs(preferences, queue.failedKey);
    }

    static void clearAllFailed(Context context) {
        clearFailed(context, null);
    }

    static boolean clearFailed(Context context, Queue targetQueue) {
        List<Job> toCleanup = new ArrayList<>();
        Set<String> reserved = new HashSet<>();
        Map<Queue, List<Job>> remaining = new HashMap<>();
        boolean complete = true;
        try {
            synchronized (WorkshopTasks.class) {
                migrate(context);
                SharedPreferences prefs = taskPreferences(context);
                TaskSnapshot tasks = snapshot(prefs);
                Set<Job> removed = new LinkedHashSet<>();
                for (Queue lane : Queue.values()) {
                    if (targetQueue == null || targetQueue == lane) {
                        removed.addAll(tasks.failed(lane));
                    }
                }
                Set<String> retained = tasks.retainedStages(removed);
                for (Job job : removed) {
                    if (job.bakeTask) {
                        toCleanup.add(job);
                        continue;
                    }
                    String id = job.stagingItem();
                    String key = stageKeyForJob(job);
                    if (id.isEmpty() || retained.contains(key)) {
                        continue;
                    }
                    // Both modes share the installed package. Keep a retryable record if an
                    // existing worker owns it, even when it uses the other staging directory.
                    if (anyReservedLocked(id) || DELETING.contains(id)) {
                        complete = false;
                        remaining.computeIfAbsent(job.queue(), ignored -> new ArrayList<>()).add(job);
                    } else if (reserved.add(key)) {
                        remaining.computeIfAbsent(job.queue(), ignored -> new ArrayList<>()).add(cleanupRecord(job));
                        toCleanup.add(job);
                    }
                }
                CLEANING_STAGES.addAll(reserved);
                clearFailed(prefs, targetQueue, remaining);
            }
            RuntimeException cleanupFailure = null;
            List<Job> cleaned = new ArrayList<>();
            for (Job job : toCleanup) {
                if (job.bakeTask) {
                    VideoWallpaperApplier.consumeAutoApplyAfterBake(context, job.progressKey());
                } else {
                    try {
                        discardStageInternal(context, job);
                        cleaned.add(job);
                    } catch (RuntimeException error) {
                        if (cleanupFailure == null) {
                            cleanupFailure = error;
                        } else {
                            cleanupFailure.addSuppressed(error);
                        }
                    }
                }
            }
            finishCleanup(taskPreferences(context), cleaned);
            if (cleanupFailure != null) {
                throw cleanupFailure;
            }
            return complete;
        } finally {
            releaseStageDeletes(reserved);
        }
    }

    static synchronized void clearAllFailed(SharedPreferences preferences) {
        clearFailed(preferences, null);
    }

    static synchronized void clearFailed(SharedPreferences preferences, Queue queue) {
        clearFailed(preferences, queue, Map.of());
    }

    private static void clearFailed(SharedPreferences preferences, Queue queue, Map<Queue, List<Job>> busy) {
        var edit = preferences.edit();
        var rollback = preferences.edit();
        for (Queue lane : Queue.values()) {
            if (queue == null || queue == lane) {
                rollback.putString(lane.failedKey, preferences.getString(lane.failedKey, null));
                if (busy.containsKey(lane)) {
                    writeJobs(edit, lane.failedKey, busy.get(lane));
                } else {
                    edit.remove(lane.failedKey);
                }
            }
        }
        boolean saved = false;
        try {
            saved = edit.commit();
            if (!saved) {
                throw new IllegalStateException(AppLocale.tr("无法清空失败记录", "Failed to clear failed tasks"));
            }
        } finally {
            if (!saved) {
                // SharedPreferences may publish the removal even when the disk write fails.
                rollback.apply();
            }
        }
    }

    private static ArrayList<Job> readJobs(SharedPreferences preferences, String key) {
        try {
            return parseJobs(preferences.getString(key, null), key);
        } catch (RuntimeException error) {
            android.util.Log.w("WorkshopTasks", "Failed to read jobs for key " + key, error);
            return new ArrayList<>();
        }
    }

    private static ArrayList<Job> parseJobs(String value, String key) {
        ArrayList<Job> result = new ArrayList<>();
        if (value == null) {
            return result;
        }
        try {
            JSONArray array = new JSONArray(value);
            for (int i = 0; i < array.length(); i++) {
                try { result.add(parse(array.getJSONObject(i))); }
                catch (Exception e) { android.util.Log.w("WorkshopTasks", "Failed to parse job entry", e); }
            }
        } catch (Exception e) {
            android.util.Log.w("WorkshopTasks", "Failed to read jobs for key " + key, e);
        }
        return result;
    }
    private static SharedPreferences.Editor writeQueue(SharedPreferences.Editor edit, Queue queue, List<Job> jobs) {
        return writeJobs(edit, queue.pendingKey, jobs);
    }

    private static SharedPreferences.Editor writeJobs(SharedPreferences.Editor edit, String key, List<Job> jobs) {
        try {
            JSONArray array = new JSONArray();
            for (Job job : jobs) {
                array.put(json(job));
            }
            return edit.putString(key, array.toString());
        } catch (
                Exception error) {
                    throw new IllegalStateException(AppLocale.tr("无法保存任务队列", "Failed to save task queue"), error);
                }
    }

    private static void commit(SharedPreferences.Editor edit) {
        edit.commit();
    }

    private static void migrate(Context context) {
        var preferences = taskPreferences(context);
        if (preferences.getBoolean("separateQueues", false)) {
            return;
        }
        var downloads = readJobs(preferences, Queue.DOWNLOAD.pendingKey);
        var conversions = readJobs(preferences, Queue.CONVERSION.pendingKey);
        conversions.addAll(downloads.stream().filter(job -> job.localConversion).toList());
        downloads.removeIf(job -> job.localConversion);
        var edit = preferences.edit().putBoolean("separateQueues", true);
        Job current = readCurrent(preferences, Queue.DOWNLOAD);
        if (current != null && current.localConversion) {
            edit.putString(Queue.CONVERSION.currentKey, preferences.getString(Queue.DOWNLOAD.currentKey, ""));
            edit.remove(Queue.DOWNLOAD.currentKey);
        }
        commit(writeQueue(writeQueue(edit, Queue.DOWNLOAD, downloads), Queue.CONVERSION, conversions));
    }

    // Claim and remove the queue head together so restarting cannot lose it.
    static synchronized Job claim(Context context, Queue queue, String resumeKey) throws Exception {
        migrate(context);
        return claim(taskPreferences(context), queue, resumeKey, new DirectWorkshop(context).modeEnabled());
    }

    static synchronized Job claim(SharedPreferences preferences, Queue queue, String resumeKey, boolean direct)
            throws Exception {
        Job current = resolveCurrent(preferences, queue);
        List<Job> jobs = readJobs(preferences, queue.pendingKey);
        Job next;
        if (resumeKey != null) {
            if (current != null && current.resumable() && current.matchesMode(direct)
                    && current.progressKey().equals(resumeKey)) {
                return activate(preferences, current, current, jobs);
            }
            next = jobs.stream()
                    .filter(job -> job.paused() && job.matchesMode(direct) && job.progressKey().equals(resumeKey))
                    .findFirst().orElse(null);
        } else {
            next = nextQueued(current, jobs, queue, direct);
        }
        if (next == null) {
            return null;
        }
        jobs.remove(next);
        if (current != null && current.blocksQueue()) {
            if (current.matchesMode(direct)) {
                pauseBlocked(current);
            } else {
                pauseForMode(current);
            }
            jobs.add(0, current);
        }
        return activate(preferences, current, next, jobs);
    }

    private static boolean canAutoStart(Job current, List<Job> jobs, Queue queue, boolean direct) {
        if (current != null && current.blocksQueue() && current.matchesMode(direct)) {
            return false;
        }
        return direct || queue != Queue.DOWNLOAD || jobs.stream().noneMatch(Job::autoResumesOnSteam);
    }

    private static Job nextQueued(Job current, List<Job> jobs, Queue queue, boolean direct) {
        if ((queue == Queue.DOWNLOAD && direct && !DirectWorkshop.available())
                || !canAutoStart(current, jobs, queue, direct)) {
            return null;
        }
        return jobs.stream().filter(job -> job.queued() && job.matchesMode(direct)).findFirst().orElse(null);
    }

    static synchronized Job claimQueued(Context context, Queue queue, String key) throws Exception {
        migrate(context);
        return claimQueued(taskPreferences(context), queue, key, new DirectWorkshop(context).modeEnabled());
    }

    static synchronized Job claimQueued(SharedPreferences preferences, Queue queue, String key, boolean direct)
            throws Exception {
        return claimQueued(preferences, queue, key, direct, false);
    }

    static synchronized Job claimBatch(Context context, String key, boolean expectedDirect) throws Exception {
        if (new DirectWorkshop(context).modeEnabled() != expectedDirect) {
            return null;
        }
        return claimQueued(taskPreferences(context), Queue.DOWNLOAD, key, expectedDirect, true);
    }

    static synchronized Job claimQueued(
            SharedPreferences preferences, Queue queue, String key, boolean direct, boolean batch) throws Exception {
        List<Job> jobs = readJobs(preferences, queue.pendingKey);
        Job next = jobs.stream().filter(job -> job.canStartManually(key, direct)).findFirst().orElse(null);
        if (next == null) {
            return null;
        }
        Job previous = resolveCurrent(preferences, queue);
        // The intent may have been delivered after cancellation, a manual pause or a mode change.
        if (batch) {
            if (queue != Queue.DOWNLOAD || !next.queued()
                    || !preferences.getStringSet(DEFERRED_BATCH, Set.of()).contains(key)
                    || !canAutoStart(previous, jobs, queue, direct)) {
                return null;
            }
            // A valid batch start wakes this lane. Only an explicit user action may jump the queue.
            next = jobs.stream().filter(job -> job.queued() && job.matchesMode(direct)).findFirst().orElseThrow();
        }
        jobs.remove(next);
        if (previous != null && previous.blocksQueue()) {
            if (previous.hasInterruptedStop()) {
                pauseBlocked(previous);
            } else if (!previous.matchesMode(direct)) {
                pauseForMode(previous);
            } else if (queue != Queue.DOWNLOAD || previous.running() || previous.isSwitchingTransition()) {
                // A task interrupted to honor a priority change may resume. A user pause must stick.
                previous.state = "QUEUED";
                previous.transition = Transition.NONE;
                previous.message = AppLocale.tr("等待继续", "Waiting to resume");
            }
            jobs.add(0, previous);
        }
        return activate(preferences, previous, next, jobs);
    }

    static void pauseForMode(Job job) {
        if (job.running() && job.queue() == Queue.DOWNLOAD && !job.directDownload && !job.hasInterruptedStop()) {
            job.resumeOnSteamMode = true;
        }
        pauseBlocked(job);
    }

    private static void pauseBlocked(Job job) {
        // A cold start can observe a running state with an unfinished user stop.
        if (job.hasInterruptedStop()) {
            job.resumeOnSteamMode = false;
            job.transition = Transition.NONE;
        }
        job.state = "PAUSED";
        job.message = job.bakeTask
                ? AppLocale.tr("烘焙已暂停", "Bake paused")
                : job.localConversion
                ? AppLocale.tr("转换已暂停，原始壁纸和暂存进度已保留", "Conversion paused; original files and staging progress kept")
                : AppLocale.tr("下载已暂停，暂存进度已保留", "Download paused; staging progress kept");
    }

    static synchronized void pauseInactiveDownloadForMode(Context context, boolean direct) {
        Job current = read(context, Queue.DOWNLOAD);
        if (current != null && current.running() && !current.matchesMode(direct) && !WorkshopService.running(current)) {
            pauseForMode(current);
            save(context, current);
        }
    }

    static synchronized Job steamDownloadToResume(Context context) {
        Job current = read(context, Queue.DOWNLOAD);
        if (current != null && !current.directDownload && current.blocksQueue()) {
            return current.autoResumesOnSteam() ? current : null;
        }
        return queued(context, Queue.DOWNLOAD).stream().filter(Job::autoResumesOnSteam).findFirst().orElse(null);
    }

    private static Job activate(SharedPreferences preferences, Job previous, Job next, List<Job> jobs)
            throws Exception {
        // The queue/UI key survives retries. A deletion must only match the execution it observed.
        next.executionId = UUID.randomUUID().toString();
        next.resumeOnSteamMode = false;
        next.transition = Transition.NONE;
        next.state = next.bakeTask ? "BAKING" : next.localConversion ? "CONVERTING" : "DOWNLOADING";
        next.message = next.bakeTask
                ? AppLocale.tr("正在准备烘焙…", "Preparing bake…")
                : next.localConversion
                ? AppLocale.tr("正在准备转换…", "Preparing conversion…")
                : AppLocale.tr("正在准备下载…", "Preparing download…");
        if (next.bakeTask) {
            next.bakeStage = cn.mirage.scene.WallpaperBakeState.STATE_PREPARING;
        }
        Queue queue = next.queue();
        var edit = preferences.edit().putString(queue.currentKey, json(next).toString());
        if (previous != null && previous != next && previous.failed()) {
            List<Job> failures = readJobs(preferences, queue.failedKey);
            archiveFailureLocked(failures, previous);
            writeJobs(edit, queue.failedKey, failures);
        }
        writeQueue(edit, queue, jobs);
        Set<String> keys = queue == Queue.DOWNLOAD ? preferences.getStringSet(DEFERRED_BATCH, Set.of()) : Set.of();
        if (!keys.isEmpty()) {
            if (keys.contains(next.instance)) {
                clearDeferredMode(edit, jobs, keys, next.directDownload);
            }
            // A failed commit may still publish its changes to readers in this process.
            String current = preferences.getString(queue.currentKey, null);
            String pending = preferences.getString(queue.pendingKey, null);
            String failed = preferences.getString(queue.failedKey, null);
            if (!edit.commit()) {
                preferences.edit().putString(queue.currentKey, current).putString(queue.pendingKey, pending)
                        .putString(queue.failedKey, failed).putStringSet(DEFERRED_BATCH, keys).apply();
                return null;
            }
        } else {
            commit(edit);
        }
        LIVE_PROGRESS.put(queue, copyJob(next));
        return next;
    }

    static synchronized boolean retryFailed(Context context, Queue queue, String key) {
        migrate(context);
        return retryFailed(taskPreferences(context), queue, key);
    }

    static synchronized boolean retryFailed(SharedPreferences preferences, Queue queue, String key) {
        List<Job> failures = readJobs(preferences, queue.failedKey);
        Job current = resolveCurrent(preferences, queue);
        boolean retryCurrent = current != null && current.failed() && current.progressKey().equals(key);
        Job retry = retryCurrent ? current : failures.stream().filter(job -> job.progressKey().equals(key)).findFirst()
                .orElse(null);
        if (retry == null || retry.cleanupPending) {
            return false;
        }
        if (deletionInProgressLocked(retry)) {
            return false;
        }
        List<Job> jobs = readJobs(preferences, queue.pendingKey);
        boolean duplicate = (!retryCurrent && current != null && !current.failed()
                && current.id.equals(retry.id) && current.matchesMode(retry.directDownload))
                || jobs.stream().anyMatch(item -> item.id.equals(retry.id)
                && (item.blocksQueue() || item.queued()) && item.matchesMode(retry.directDownload));
        if (duplicate) {
            if (!retryCurrent) {
                failures.remove(retry);
                commit(writeJobs(preferences.edit(), queue.failedKey, failures));
            }
            return false;
        }
        var edit = preferences.edit();
        if (retryCurrent) {
            edit.remove(queue.currentKey);
        } else {
            failures.remove(retry);
            writeJobs(edit, queue.failedKey, failures);
        }
        if (retry.bakeTask || retry.localConversion) {
            retry.completed = 0;
            retry.total = 0;
            retry.bakeStage = "";
        }
        markQueued(retry);
        jobs.add(retry);
        commit(writeQueue(edit, queue, jobs));
        return true;
    }
    enum CancelResult { NOT_FOUND, BUSY, WRITE_FAILED, REMOVED }
    private enum CancelTarget { QUEUED, STOPPED, EITHER, CLEANUP }

    static boolean cancelQueued(Context context, Queue queue, String key) {
        return cancelInactive(context, queue, key, CancelTarget.QUEUED) == CancelResult.REMOVED;
    }

    static boolean cancelStopped(Context context, Queue queue, String key) {
        return cancelInactive(context, queue, key, CancelTarget.STOPPED) == CancelResult.REMOVED;
    }

    static CancelResult cancelInactive(Context context, Queue queue, String key) {
        return cancelInactive(context, queue, key, CancelTarget.EITHER);
    }

    static CancelResult retryCleanup(Context context, Queue queue, String key) {
        return cancelInactive(context, queue, key, CancelTarget.CLEANUP);
    }

    private static CancelResult cancelInactive(Context context, Queue queue, String key, CancelTarget target) {
        Job selected = null;
        Set<String> reserved = new HashSet<>();
        try {
            synchronized (WorkshopTasks.class) {
                migrate(context);
                SharedPreferences prefs = taskPreferences(context);
                TaskSnapshot tasks = snapshot(prefs);
                String field = queue.pendingKey;
                List<Job> jobs = null;
                if (target != CancelTarget.STOPPED && target != CancelTarget.CLEANUP) {
                    jobs = tasks.queued(queue);
                    selected = jobs.stream().filter(job -> job.progressKey().equals(key)).findFirst().orElse(null);
                }
                if (selected == null && target != CancelTarget.QUEUED) {
                    Job current = tasks.current(queue);
                    if (target != CancelTarget.CLEANUP && current != null && current.progressKey().equals(key)) {
                        if (WorkshopService.running(current) || !current.resumable()) {
                            return CancelResult.NOT_FOUND;
                        }
                        field = queue.currentKey;
                        jobs = null;
                        selected = current;
                    } else {
                        field = queue.failedKey;
                        jobs = tasks.failed(queue);
                        selected = jobs.stream().filter(job -> job.progressKey().equals(key)).findFirst().orElse(null);
                    }
                }
                if (selected == null || (target == CancelTarget.CLEANUP && !selected.cleanupPending)) {
                    return CancelResult.NOT_FOUND;
                }
                boolean cleanup = reserveStageDeleteLocked(tasks, selected, selected, false, reserved);
                if (cleanup && reserved.isEmpty() && selected.cleanupPending) {
                    deferCleanupLocked(context, selected);
                    return CancelResult.BUSY;
                }
                if ((!cleanup || !selected.cleanupPending)
                        && !persistCancellationLocked(prefs, selected, field, jobs, cleanup)) {
                    return CancelResult.WRITE_FAILED;
                }
                if (cleanup && reserved.isEmpty()) {
                    deferCleanupLocked(context, selected);
                }
            }
            if (!reserved.isEmpty()) {
                discardStageInternal(context, selected);
                finishCleanup(taskPreferences(context), List.of(selected));
            }
            if (selected.bakeTask) {
                VideoWallpaperApplier.consumeAutoApplyAfterBake(context, selected.progressKey());
            }
            return CancelResult.REMOVED;
        } finally {
            releaseStageDeletes(reserved);
        }
    }

    /** Commit the queue and the exact instance's retry marker together before deleting any files. */
    private static boolean persistCancellationLocked(SharedPreferences prefs, Job selected, String field,
                                                      List<Job> jobs, boolean cleanup) {
        String previous = prefs.getString(field, null);
        String failedKey = selected.queue().failedKey;
        String oldFailures = cleanup ? prefs.getString(failedKey, null) : null;
        var edit = prefs.edit();
        if (jobs == null) {
            edit.remove(field);
        } else {
            jobs.remove(selected);
            writeJobs(edit, field, jobs);
        }
        // Persist the cleanup intent in the same transaction that removes the runnable job.
        if (cleanup) {
            List<Job> failures = field.equals(failedKey) ? jobs : readJobs(prefs, failedKey);
            failures.add(0, cleanupRecord(selected));
            writeJobs(edit, failedKey, failures);
        }
        Set<String> keys = selected.queue() == Queue.DOWNLOAD
                ? prefs.getStringSet(DEFERRED_BATCH, Set.of()) : Set.of();
        boolean marked = keys.contains(selected.instance);
        if (marked) {
            Set<String> remaining = new HashSet<>(keys);
            remaining.remove(selected.instance);
            writeDeferredKeys(edit, remaining);
        }
        boolean saved = false;
        try {
            saved = edit.commit();
        } finally {
            if (!saved) {
                // A failed disk write may have already changed the in-memory preferences.
                var rollback = prefs.edit().putString(field, previous);
                if (cleanup) {
                    rollback.putString(failedKey, oldFailures);
                }
                if (marked) {
                    rollback.putStringSet(DEFERRED_BATCH, keys);
                }
                rollback.apply();
            }
        }
        if (saved) {
            if (jobs == null) {
                LIVE_PROGRESS.remove(selected.queue());
            }
            resumeDeferredDeletions();
        }
        return saved;
    }
    private static String stageKeyForJob(Job job) {
        String id = job.stagingItem();
        return id.isEmpty() ? "" : (job.directStage() ? "direct:" : "steam:") + id;
    }

    private static boolean deletionInProgressLocked(Job job) {
        return DELETING.contains(job.id) || DELETING.contains(job.stagingItem())
                || CLEANING_STAGES.contains(stageKeyForJob(job));
    }

    private static boolean cleaningStageLocked(String id) {
        return !CLEANING_STAGES.isEmpty()
                && (CLEANING_STAGES.contains("direct:" + id) || CLEANING_STAGES.contains("steam:" + id));
    }

    private static boolean anyReservedLocked(String id) {
        return EXCLUSIVE_USE.contains(id) || SHARED_USE.containsKey(id) || cleaningStageLocked(id);
    }
    private static boolean reserveStageDeleteLocked(TaskSnapshot tasks, Job removed, Job job,
                                                  boolean ownsReservation, Set<String> reserved) {
        String id = job.stagingItem();
        if (id.isEmpty() || tasks.retainedStages(Set.of(removed)).contains(stageKeyForJob(job))) {
            return false;
        }
        cn.mirage.steam.SteamCore.parseId(id);
        if (!ownsReservation && (anyReservedLocked(id) || DELETING.contains(id))) {
            return true;
        }
        String key = stageKeyForJob(job);
        if (DELETING.contains(id) || !CLEANING_STAGES.add(key)) {
            throw new IllegalStateException(
                    AppLocale.tr("壁纸正在删除，请稍后重试", "Wallpaper is being deleted; try again later"));
        }
        reserved.add(key);
        return true;
    }

    private static synchronized void releaseStageDeletes(Set<String> reserved) {
        if (!reserved.isEmpty()) {
            CLEANING_STAGES.removeAll(reserved);
            for (String key : reserved) {
                resumeReleasedLocked(key.substring(key.indexOf(':') + 1));
            }
            WorkshopTasks.class.notifyAll();
        }
    }

    /** Called by the worker before it releases its download reservation. */
    static CancelResult finishActiveCancellation(Context context, Job job, boolean ownsReservation) {
        Set<String> reserved = new HashSet<>();
        try {
            synchronized (WorkshopTasks.class) {
                SharedPreferences prefs = taskPreferences(context);
                TaskSnapshot tasks = snapshot(prefs);
                Job current = tasks.current(job.queue());
                if (!job.cancelled() || current == null || !current.progressKey().equals(job.progressKey())) {
                    return CancelResult.NOT_FOUND;
                }
                boolean cleanup = reserveStageDeleteLocked(tasks, current, job, ownsReservation, reserved);
                if (!persistCancellationLocked(prefs, job, job.queue().currentKey, null, cleanup)) {
                    return CancelResult.WRITE_FAILED;
                }
                if (cleanup && reserved.isEmpty()) {
                    deferCleanupLocked(context, job);
                }
            }
            if (!reserved.isEmpty()) {
                discardStageInternal(context, job);
                finishCleanup(taskPreferences(context), List.of(job));
            }
            return CancelResult.REMOVED;
        } finally {
            releaseStageDeletes(reserved);
        }
    }

    private static void discardStageInternal(Context context, Job job) {
        try {
            discardStageFiles(root(context), job);
        } catch (Exception error) {
            String message = job.directStage()
                    ? AppLocale.tr("无法清理免登录下载暂存文件", "Failed to clear sign-in-free staging files")
                    : AppLocale.tr("无法清理下载暂存文件", "Failed to clear download staging files");
            throw new IllegalStateException(message, error);
        }
    }

    private static Job cleanupRecord(Job job) {
        Job pending = copyJob(job);
        pending.state = "FAILED";
        pending.cleanupPending = true;
        pending.transition = Transition.NONE;
        pending.resumeOnSteamMode = false;
        pending.message = AppLocale.tr("暂存文件待清理", "Staging files pending cleanup");
        return pending;
    }

    private static synchronized void finishCleanup(SharedPreferences prefs, List<Job> cleaned) {
        if (cleaned.isEmpty()) {
            return;
        }
        var edit = prefs.edit();
        var rollback = prefs.edit();
        for (Queue lane : List.of(Queue.DOWNLOAD, Queue.CONVERSION)) {
            Map<String, String> keys = new HashMap<>();
            for (Job job : cleaned) {
                if (job.queue() == lane) {
                    keys.put(job.progressKey(), stageKeyForJob(job));
                }
            }
            if (keys.isEmpty()) {
                continue;
            }
            List<Job> failures = readJobs(prefs, lane.failedKey);
            if (failures.removeIf(item -> item.cleanupPending
                    && stageKeyForJob(item).equals(keys.get(item.progressKey())))) {
                rollback.putString(lane.failedKey, prefs.getString(lane.failedKey, null));
                writeJobs(edit, lane.failedKey, failures);
            }
        }
        commitCleanup(edit, rollback);
    }

    private static void commitCleanup(SharedPreferences.Editor edit, SharedPreferences.Editor rollback) {
        boolean saved = false;
        try {
            saved = edit.commit();
            if (!saved) {
                throw new IllegalStateException(AppLocale.tr("无法保存清理结果", "Could not save cleanup result"));
            }
        } finally {
            if (!saved) {
                rollback.apply();
            }
        }
    }

    private static final java.util.concurrent.ExecutorService CLEANUP_WORKER =
            MirageExecutors.singleDaemonExecutor("mirage-stage-recovery");

    static void recoverCleanups(Context context) {
        MainProcessIdleExit.executeTrackedQuietly(CLEANUP_WORKER, () -> recoverPendingStages(context));
    }

    static void recoverPendingStages(Context context) {
        recoverWallpaperDeletions(context);
        for (Queue lane : List.of(Queue.DOWNLOAD, Queue.CONVERSION)) {
            for (Job job : failed(context, lane)) {
                if (job.cleanupPending) {
                    resumeCleanup(context, job.queue(), job.progressKey());
                }
            }
        }
    }

    private record CleanupRetry(Context app, Queue queue, String key) {}
    private static final Map<String, Set<CleanupRetry>> DEFERRED_CLEANUPS = new HashMap<>();

    // Register under the reservation lock so a release cannot race past the busy check.
    private static void deferCleanupLocked(Context context, Job job) {
        var retry = new CleanupRetry(context.getApplicationContext(), job.queue(), job.progressKey());
        DEFERRED_CLEANUPS.computeIfAbsent(job.stagingItem(), ignored -> new HashSet<>()).add(retry);
    }

    private static final Map<String, Context> DEFERRED_DELETIONS = new HashMap<>();
    private static final Runnable PEER_RELEASED = WorkshopTasks::resumeDeferredDeletions;

    static synchronized void resumeDeferredDeletions() {
        if (DEFERRED_DELETIONS.isEmpty()) {
            return;
        }
        for (String id : List.copyOf(DEFERRED_DELETIONS.keySet())) {
            resumeReleasedLocked(id);
        }
    }

    private static void forgetDeferredDeletionLocked(String id) {
        if (DEFERRED_DELETIONS.remove(id) != null && DEFERRED_DELETIONS.isEmpty()) {
            PeerSyncService.removeGlobalObserver(PEER_RELEASED);
        }
    }

    private static boolean waitingForPeerLocked(String id) {
        if (!PeerSyncService.isWallpaperQueuedOrActive(id)) {
            return false;
        }
        // The peer queue can be cleared between checking its lock and subscribing.
        PeerSyncService.observeGlobal(PEER_RELEASED);
        return PeerSyncService.isWallpaperQueuedOrActive(id);
    }

    private static void resumeReleasedLocked(String id) {
        if (anyReservedLocked(id) || DELETING.contains(id)) {
            return;
        }
        Context app = DEFERRED_DELETIONS.get(id);
        if (app != null && !waitingForPeerLocked(id)) {
            forgetDeferredDeletionLocked(id);
            MainProcessIdleExit.executeTrackedQuietly(CLEANUP_WORKER, () -> {
                for (Job job : recoverWallpaperDeletion(app, id)) {
                    resumeCleanup(app, job.queue(), job.progressKey());
                }
            });
        }
        if (!DEFERRED_CLEANUPS.containsKey(id)) {
            return;
        }
        var retries = DEFERRED_CLEANUPS.remove(id);
        MainProcessIdleExit.executeTrackedQuietly(CLEANUP_WORKER, () -> {
            for (var retry : retries) {
                resumeCleanup(retry.app(), retry.queue(), retry.key());
            }
        });
    }

    private static void resumeCleanup(Context context, Queue queue, String key) {
        try {
            retryCleanup(context, queue, key);
        } catch (RuntimeException error) {
            android.util.Log.w("WorkshopTasks", "Staging cleanup remains pending", error);
        }
    }

    /** The caller owns the item's reservation. A cancelled transfer never owns the installed package. */
    static void discardStageFiles(File base, Job job) throws java.io.IOException {
        String id = job.stagingItem();
        if (id.isEmpty()) {
            return;
        }
        cn.mirage.steam.SteamCore.parseId(id);
        File content = new File(base, "content");
        File staging = job.directStage() ? new File(content, ".direct-staging") : new File(base, ".staging");
        File stage = new File(staging, id);
        File installed = new File(content, id);
        File backup = new File(job.directStage() ? staging : content, id + ".previous");
        File ledger = new File(staging, id + ".chunks");
        File pending = new File(staging, id + ".chunks.tmp");
        String error = AppLocale.tr("拒绝操作链接文件或目录", "Symbolic links are not allowed");
        for (File path : List.of(base, content, staging, stage, installed, backup, ledger, pending)) {
            PackageIo.ensureNoLinks(path, error);
        }
        PackageIo.deleteTree(stage);
        deleteIfRegular(ledger);
        deleteIfRegular(pending);
        // A crash between the two installation moves can leave the previous version as the
        // only copy. The downloader restores it on the next attempt.
        if (hasDownloadedProject(installed)) {
            PackageIo.deleteTree(backup);
        }
    }

    record TaskSnapshot(
            Job downloadCurrent,
            List<Job> downloadQueued,
            List<Job> downloadFailed,
            Job conversionCurrent,
            List<Job> conversionQueued,
            List<Job> conversionFailed,
            Job bakeCurrent,
            List<Job> bakeQueued,
            List<Job> bakeFailed) {
        List<Job> allTasks() {
            List<Job> all = new ArrayList<>(downloadQueued.size() + conversionQueued.size() + bakeQueued.size()
                    + downloadFailed.size() + conversionFailed.size() + bakeFailed.size() + 3);
            if (downloadCurrent != null && !downloadCurrent.completed() && !downloadCurrent.cancelled()) {
                all.add(downloadCurrent);
            }
            all.addAll(downloadQueued);
            all.addAll(downloadFailed);
            if (conversionCurrent != null && !conversionCurrent.completed() && !conversionCurrent.cancelled()) {
                all.add(conversionCurrent);
            }
            all.addAll(conversionQueued);
            all.addAll(conversionFailed);
            if (bakeCurrent != null && !bakeCurrent.completed() && !bakeCurrent.cancelled()) {
                all.add(bakeCurrent);
            }
            all.addAll(bakeQueued);
            all.addAll(bakeFailed);
            return all;
        }

        /** Removed jobs come from this snapshot, so legacy keys shared across lanes stay independent. */
        Set<String> retainedStages(Set<Job> removed) {
            Set<String> keys = new HashSet<>();
            for (Job job : allTasks()) {
                if (!removed.contains(job) && !job.stagingItem().isEmpty()) {
                    keys.add(stageKeyForJob(job));
                }
            }
            return keys;
        }

        Job current(Queue queue) {
            return switch (queue) {
                case DOWNLOAD -> downloadCurrent;
                case CONVERSION -> conversionCurrent;
                case BAKE -> bakeCurrent;
            };
        }

        List<Job> queued(Queue queue) {
            return switch (queue) {
                case DOWNLOAD -> downloadQueued;
                case CONVERSION -> conversionQueued;
                case BAKE -> bakeQueued;
            };
        }

        List<Job> failed(Queue queue) {
            return switch (queue) {
                case DOWNLOAD -> downloadFailed;
                case CONVERSION -> conversionFailed;
                case BAKE -> bakeFailed;
            };
        }

        boolean hasActive() {
            return downloadCurrent != null || conversionCurrent != null || bakeCurrent != null;
        }

        boolean hasPending() {
            return !downloadQueued.isEmpty() || !conversionQueued.isEmpty() || !bakeQueued.isEmpty();
        }

        boolean hasFailures() {
            return !downloadFailed.isEmpty() || !conversionFailed.isEmpty() || !bakeFailed.isEmpty();
        }

        int totalQueued() {
            return downloadQueued.size() + conversionQueued.size() + bakeQueued.size();
        }

        int totalFailures() {
            return downloadFailed.size() + conversionFailed.size() + bakeFailed.size();
        }
    }

    private static Job resolveCurrent(SharedPreferences preferences, Queue queue) {
        Job current = readCurrent(preferences, queue);
        if (current != null && (current.completed() || current.cancelled())) {
            return null;
        }
        Job live = LIVE_PROGRESS.get(queue);
        if (live != null && current != null && current.running()
                && live.progressKey().equals(current.progressKey())) {
            return copyJob(live);
        }
        return current;
    }

    /** Single-pass snapshot of all three queues avoiding redundant SharedPreferences JSON parses per UI tick. */
    static synchronized TaskSnapshot snapshot(Context context) {
        migrate(context);
        return snapshot(taskPreferences(context));
    }

    static synchronized TaskSnapshot snapshot(SharedPreferences prefs) {
        return new TaskSnapshot(
                resolveCurrent(prefs, Queue.DOWNLOAD),
                readJobs(prefs, Queue.DOWNLOAD.pendingKey),
                readJobs(prefs, Queue.DOWNLOAD.failedKey),
                resolveCurrent(prefs, Queue.CONVERSION),
                readJobs(prefs, Queue.CONVERSION.pendingKey),
                readJobs(prefs, Queue.CONVERSION.failedKey),
                resolveCurrent(prefs, Queue.BAKE),
                readJobs(prefs, Queue.BAKE.pendingKey),
                readJobs(prefs, Queue.BAKE.failedKey));
    }

    static synchronized List<Job> tasks(Context context) {
        return snapshot(context).allTasks();
    }
    static synchronized List<Job> tasks(Context context, Queue queue) {
        migrate(context);
        SharedPreferences prefs = taskPreferences(context);
        List<Job> jobs = readJobs(prefs, queue.pendingKey);
        Job current = resolveCurrent(prefs, queue);
        if (current != null && !current.completed() && !current.cancelled()) {
            jobs.add(0, current);
        }
        jobs.addAll(readJobs(prefs, queue.failedKey));
        return jobs;
    }
    private static int displayRank(Job job) {
        if (WorkshopService.running(job)) {
            return 3;
        }
        if (job.queued() || job.paused() || job.running()) {
            return 2;
        }
        if (job.failed()) {
            return 1;
        }
        return 0;
    }
    static Job preferDisplayTask(Job existing, Job candidate, boolean directMode) {
        int candidateRank = displayRank(candidate);
        int existingRank = displayRank(existing);
        if (candidateRank != existingRank) {
            return candidateRank > existingRank ? candidate : existing;
        }
        return !existing.matchesMode(directMode) && candidate.matchesMode(directMode) ? candidate : existing;
    }
    static synchronized boolean inUse(Context context, String id) {
        return inUseLocked(context, id, true);
    }

    private static boolean inUseLocked(Context context, String id, boolean includeDependencies) {
        return anyReservedLocked(id)
                || PeerSyncService.isWallpaperQueuedOrActive(id)
                || hasUnfinishedTaskLocked(context, id, includeDependencies);
    }

    private static boolean hasUnfinishedTaskLocked(Context context, String id, boolean includeDependencies) {
        return tasks(context).stream().anyMatch(job ->
                (job.id.equals(id) || (includeDependencies && job.stagingItem().equals(id)))
                        && (job.queued() || job.blocksQueue() || WorkshopService.running(job)));
    }
    static synchronized void reserveExclusive(String id, java.util.function.BooleanSupplier cancelled)
            throws java.io.IOException, InterruptedException {
        while (anyReservedLocked(id)) {
            ScenePackage.check(cancelled);
            WorkshopTasks.class.wait(200);
        }
        ScenePackage.check(cancelled);
        if (DELETING.contains(id)) {
            throw new java.io.IOException(
                    AppLocale.tr("基础场景正在删除，请稍后重试", "Base scene is being deleted; try again later"));
        }
        EXCLUSIVE_USE.add(id);
    }
    static synchronized void releaseExclusive(Set<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        EXCLUSIVE_USE.removeAll(ids);
        ids.forEach(WorkshopTasks::resumeReleasedLocked);
        WorkshopTasks.class.notifyAll();
    }
    static synchronized void reserveShared(String id, java.util.function.BooleanSupplier cancelled)
            throws java.io.IOException, InterruptedException {
        while (EXCLUSIVE_USE.contains(id) || cleaningStageLocked(id)) {
            ScenePackage.check(cancelled);
            WorkshopTasks.class.wait(200);
        }
        ScenePackage.check(cancelled);
        if (DELETING.contains(id)) {
            throw new java.io.IOException(
                    AppLocale.tr("基础场景正在删除，请稍后重试", "Base scene is being deleted; try again later"));
        }
        SHARED_USE.merge(id, 1, Integer::sum);
    }
    static synchronized void releaseShared(Set<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        for (String id : ids) {
            Integer count = SHARED_USE.get(id);
            if (count == null || count <= 1) {
                SHARED_USE.remove(id);
                resumeReleasedLocked(id);
            } else {
                SHARED_USE.put(id, count - 1);
            }
        }
        WorkshopTasks.class.notifyAll();
    }
    static boolean isTaskPreference(String key) {
        if (key == null) {
            return true;
        }
        for (Queue lane : Queue.values()) {
            if (key.equals(lane.currentKey) || key.equals(lane.pendingKey) || key.equals(lane.failedKey)) {
                return true;
            }
        }
        return false;
    }
    static SharedPreferences taskPreferences(Context context) {
        return context.getSharedPreferences("workshop-task", Context.MODE_PRIVATE);
    }
    static File root(Context context) { return new File(context.getFilesDir(), "workshop"); }
    static File localRoot(File root) { return new File(root, "local"); }
    static boolean isLocalId(String id) { return id != null && LOCAL_ID.matcher(id).matches(); }
    static String newLocalId() { return "local-" + UUID.randomUUID().toString().replace("-", ""); }
    static File content(Context context, String id) {
        cn.mirage.steam.SteamCore.parseId(id);
        return new File(root(context), "content/" + id);
    }
    static File conversionSource(Context context, String id) throws java.io.IOException {
        String linkDirErr = AppLocale.tr("拒绝操作链接目录", "Symbolic link directories are not allowed");
        if (isLocalId(id)) {
            return localEntry(context, id, LOCAL_SOURCE, linkDirErr);
        }
        File directory = content(context, id);
        PackageIo.ensureNoLinks(directory.getParentFile(), linkDirErr);
        PackageIo.ensureNoLinks(directory, linkDirErr);
        return directory;
    }
    static File conversionOutput(Context context, String id) throws java.io.IOException {
        String linkFileErr = AppLocale.tr("拒绝操作链接文件", "Symbolic link files are not allowed");
        if (isLocalId(id)) {
            return localEntry(context, id, LOCAL_PACKAGE, linkFileErr);
        }
        File output = packaged(context, id);
        PackageIo.ensureNoLinks(output.getParentFile(), linkFileErr);
        PackageIo.ensureNoLinks(output, linkFileErr);
        return output;
    }
    private static File localEntry(Context context, String id, String child, String linkError)
            throws java.io.IOException {
        String linkDirErr = AppLocale.tr("拒绝操作链接目录", "Symbolic link directories are not allowed");
        File local = localRoot(root(context));
        File folder = new File(local, id);
        File target = new File(folder, child);
        PackageIo.ensureNoLinks(local, linkDirErr);
        PackageIo.ensureNoLinks(folder, linkDirErr);
        PackageIo.ensureNoLinks(target, linkError);
        return target;
    }
    static void rememberRating(Context context, String id, String rating) {
        String known = WallpaperFilters.rating(rating);
        if (!known.equals("Unknown")) {
            context.getSharedPreferences("workshop-ratings", Context.MODE_PRIVATE).edit().putString(id, known).apply();
        }
    }
    static File packaged(Context context, String id) {
        cn.mirage.steam.SteamCore.parseId(id);
        return new File(root(context), "packages/" + id + ".mpkg");
    }
    static List<Downloaded> list(Context context) {
        List<Downloaded> items = list(root(context));
        var ratings = context.getSharedPreferences("workshop-ratings", Context.MODE_PRIVATE);
        for (Downloaded item : items) {
            if (item.rating.equals("Unknown")) {
                item.rating = ratings.getString(item.id, "Unknown");
            }
        }
        return items;
    }
    static Downloaded find(Context context, String id) {
        if (isLocalId(id)) {
            Downloaded local = readLocal(localRoot(root(context)), id);
            if (local != null && local.rating.equals("Unknown")) {
                local.rating = context.getSharedPreferences("workshop-ratings", Context.MODE_PRIVATE)
                        .getString(id, "Unknown");
            }
            return local;
        }
        File directory = content(context, id);
        File file = packaged(context, id);
        boolean hasSource = directory.isDirectory() && !Files.isSymbolicLink(directory.toPath())
                && !Files.isSymbolicLink(directory.getParentFile().toPath());
        Project project = hasSource ? project(directory) : null;
        Downloaded result = new Downloaded();
        result.id = id;
        if (project != null) {
            result.title = project.title;
            result.type = project.type;
            result.description = project.description;
            result.baked = project.baked;
            addSource(result, directory, project);
        }
        if (file.isFile() && !Files.isSymbolicLink(file.toPath())
                && !Files.isSymbolicLink(file.getParentFile().toPath())) {
            result.packageFile = file;
            long pkgSize = file.length();
            result.packageSize = pkgSize;
            result.size = Long.MAX_VALUE - result.size < pkgSize ? Long.MAX_VALUE : result.size + pkgSize;
            result.modified = Math.max(result.modified, file.lastModified());
            try {
                MobilePackage info = MobilePackage.inspect(file);
                result.packageInfo = info;
                if (project == null) {
                    result.title = info.title;
                    result.type = info.type;
                    result.rating = WallpaperFilters.rating(info.rating);
                }
            } catch (Exception ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
        }
        if (project == null && result.packageFile == null) {
            return null;
        }
        if (result.rating.equals("Unknown")) {
            result.rating = context.getSharedPreferences("workshop-ratings", Context.MODE_PRIVATE)
                    .getString(id, "Unknown");
        }
        return result;
    }
    static List<Downloaded> list(File root) {
        File contents = new File(root, "content"), packages = new File(root, "packages");
        Map<String, Downloaded> items = new HashMap<>();
        File[] files = Files.isSymbolicLink(packages.toPath()) ? null : packages.listFiles();
        if (files != null) {
            for (File file : files) {
                if (!file.isFile() || Files.isSymbolicLink(file.toPath()) || !file.getName().endsWith(".mpkg")) {
                    continue;
                }
                String id = file.getName().substring(0, file.getName().length() - 5);
                try {
                    cn.mirage.steam.SteamCore.parseId(id);
                    var info = MobilePackage.inspect(file);
                    Downloaded item = new Downloaded(); item.id = id; item.title = info.title; item.type = info.type;
                    long pkgSize = file.length();
                    item.packageFile = file; item.packageSize = pkgSize; item.size = pkgSize; item.modified = file
                            .lastModified();
                    item.packageInfo = info;
                    item.rating = WallpaperFilters.rating(info.rating);
                    File directory = new File(contents, id);
                    if (!Files.isSymbolicLink(contents.toPath()) && directory.isDirectory()
                            && !Files.isSymbolicLink(directory.toPath())) {
                        Project project = project(directory);
                        if (project != null) {
                            addSource(item, directory, project);
                        }
                    }
                    items.put(id, item);
                } catch (Exception ignored) {
                    // Ignored: optional platform or media state transition failed.
                }
            }
        }
        File[] dirs = Files.isSymbolicLink(contents.toPath()) ? null : contents.listFiles();
        if (dirs != null) {
            for (File directory : dirs) {
                if (!directory.isDirectory() || Files.isSymbolicLink(directory.toPath())) {
                    continue;
                }
                String id = directory.getName();
                try { cn.mirage.steam.SteamCore.parseId(id); } catch (Exception ignored) { continue; }
                if (items.containsKey(id)) {
                    continue;
                }
                Project project = project(directory);
                if (project == null) {
                    continue;
                }
                Downloaded item = new Downloaded(); item.id = id; item.title = project.title; item.type = project.type;
                addSource(item, directory, project);
                items.put(id, item);
            }
        }
        List<Downloaded> result = new ArrayList<>(items.values());
        File local = localRoot(root);
        String[] localIds = Files.isSymbolicLink(local.toPath()) ? null : local.list();
        if (localIds != null) {
            for (String id : localIds) {
                if (!isLocalId(id)) {
                    continue;
                }
                Downloaded imported = readLocal(local, id);
                if (imported != null) {
                    result.add(imported);
                }
            }
        }
        result.sort(Comparator.comparingLong((Downloaded item) -> item.modified).reversed());
        return result;
    }

    private static boolean isSupportedLocalType(String type) {
        return "video".equals(type) || "scene".equals(type) || "web".equals(type);
    }

    private static boolean hasValidSceneEntry(File source) {
        try {
            return MirageSceneEntry.resolveSceneFile(source) != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean hasValidWebEntry(File source) {
        try {
            return MirageSceneEntry.resolveWebFile(source) != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static Downloaded readLocal(File root, String id) {
        File folder = new File(root, id);
        File source = new File(folder, LOCAL_SOURCE);
        if (Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(folder.toPath())
                || Files.isSymbolicLink(source.toPath())) {
            return null;
        }
        Project project = project(source);
        if (project == null || !isSupportedLocalType(project.type)) {
            return null;
        }
        Downloaded item = new Downloaded();
        item.id = id;
        item.title = project.title;
        item.type = project.type;
        item.description = project.description;
        item.baked = project.baked;
        File packaged = new File(folder, LOCAL_PACKAGE);
        if (packaged.isFile() && !Files.isSymbolicLink(packaged.toPath())) {
            long pkgSize = packaged.length();
            item.packageFile = packaged;
            item.packageSize = pkgSize;
            item.size = pkgSize;
            item.modified = packaged.lastModified();
        }
        addSource(item, source, project);
        if ("video".equals(project.type)) {
            if (item.videoFile == null && item.readyToSend()) {
                try { item.packageInfo = MobilePackage.inspect(packaged); }
                catch (Exception ignored) {
                    // Ignored: optional read or probe failed; fallback applies.
                }
            }
            return item.videoFile != null || item.readyToSend() ? item : null;
        }
        if ("scene".equals(project.type)) {
            return hasValidSceneEntry(source) || item.readyToSend() ? item : null;
        }
        return hasValidWebEntry(source) ? item : null;
    }
    private static void addSource(Downloaded item, File directory, Project project) {
        item.directory = directory;
        item.description = project.description;
        item.baked = project.baked;
        if (project.type != null && !project.type.isEmpty()) {
            item.type = project.type;
        }
        item.previewFile = resolvePreview(directory, project.preview);
        if ("video".equals(project.type)) {
            item.videoFile = resolvePreview(directory, project.entry);
        }
        if (!project.rating.equals("Unknown")) {
            item.rating = project.rating;
        }
        long sourceSize = treeSize(directory);
        item.size = Long.MAX_VALUE - item.size < sourceSize ? Long.MAX_VALUE : item.size + sourceSize;
        item.modified = Math.max(item.modified, directory.lastModified());
    }
    static void deletePackage(Context context, String id) throws Exception {
        synchronized (WorkshopTasks.class) {
            if (inUseLocked(context, id, false)) {
                throw new IllegalStateException(
                        AppLocale.tr("该壁纸正在使用，请先取消对应任务", "Wallpaper is in use; cancel its task first"));
            }
            if (!DELETING.add(id)) {
                throw new IllegalStateException(AppLocale.tr("壁纸正在删除", "Wallpaper is being deleted"));
            }
        }
        try {
            File pkg = conversionOutput(context, id);
            PackageIo.ensureNoLinks(pkg, AppLocale.tr("拒绝删除链接文件", "Refusing to delete symbolic link file"));
            if (pkg.exists() && !pkg.delete()) {
                throw new IllegalStateException(
                        AppLocale.tr("无法删除转换后的 MPKG 包", "Failed to delete converted MPKG package"));
            }
            if (find(context, id) == null) {
                cleanupRemovedWallpaperMetadata(context, id);
            }
        } finally {
            releaseDeletion(id);
        }
    }

    static void delete(Context context, String id) throws Exception {
        synchronized (WorkshopTasks.class) {
            if (inUse(context, id)) {
                throw new IllegalStateException(
                        AppLocale.tr("该壁纸正在使用，请先取消对应任务", "Wallpaper is in use; cancel its task first"));
            }
            if (!DELETING.add(id)) {
                throw new IllegalStateException(AppLocale.tr("壁纸正在删除", "Wallpaper is being deleted"));
            }
        }
        try {
            File base = root(context);
            Set<String> intent = prepareWallpaperDeletion(context, base, id);
            Set<String> deletedStages;
            try {
                deletedStages = delete(base, id);
            } catch (Exception error) {
                try {
                    reconcileDeletion(context, id, intent);
                } catch (RuntimeException failure) {
                    error.addSuppressed(failure);
                }
                throw error;
            }
            intent = recordFilesRemoved(context, id, intent);
            List<Job> pending = commitWallpaperDeletion(context, id, intent);
            cleanupRemovedWallpaperMetadata(context, id);
            finishDeletionIntent(context, id, intent);
            finishDeletedStages(context, deletedStages);
            for (Job job : pending) {
                if (!job.stagingItem().equals(id)) {
                    // Recheck other references and reservations before removing external dependencies.
                    resumeCleanup(context, job.queue(), job.progressKey());
                }
            }
        } finally {
            releaseDeletion(id);
        }
    }

    private static synchronized void releaseDeletion(String id) {
        DELETING.remove(id);
        resumeReleasedLocked(id);
        WorkshopTasks.class.notifyAll();
    }

    private static synchronized void finishDeletionIntent(Context context, String id, Set<String> intent) {
        SharedPreferences prefs = taskPreferences(context);
        String key = DELETION_PREFIX + id;
        commitCleanup(prefs.edit().remove(key), prefs.edit().putStringSet(key, intent));
    }

    private static void cleanupRemovedWallpaperMetadata(Context context, String id) {
        WallpaperPlaylist.removeEntry(context, id);
        final VideoWallpaperState activeDesktop = VideoWallpaperState.load(context);
        if (id.equals(activeDesktop.getWallpaperId())
                && (!SceneConfig.TYPE_VIDEO.equals(activeDesktop.getWallpaperType())
                    || !activeDesktop.hasValidSource())) {
            VideoWallpaperState.clearStagedMedia(context);
        }
        final String sceneKey = ScenePropertyStore.sceneKey(id, "");
        ScenePropertyStore.clear(context, sceneKey);
        BakeDialogPrefs.clearAlignment(context, id);
        WebWallpaperTrust.revoke(context, id);
        context.getSharedPreferences("workshop-ratings", Context.MODE_PRIVATE).edit().remove(id).apply();
        context.getSharedPreferences("workshop-authors", Context.MODE_PRIVATE)
                .edit()
                .remove(id)
                .remove(id + ":name")
                .remove(id + ":avatar")
                .apply();
    }

    private static synchronized void finishDeletedStages(Context context, Set<String> deletedStages) {
        if (deletedStages.isEmpty()) {
            return;
        }
        SharedPreferences prefs = taskPreferences(context);
        List<Job> cleaned = new ArrayList<>();
        for (Queue lane : List.of(Queue.DOWNLOAD, Queue.CONVERSION)) {
            for (Job job : failed(prefs, lane)) {
                if (job.cleanupPending && deletedStages.contains(stageKeyForJob(job))) {
                    cleaned.add(job);
                }
            }
        }
        finishCleanup(prefs, cleaned);
    }

    private static String deletionJobKey(Job job) {
        String key = job.queue().name() + ":" + job.state + ":" + stageKeyForJob(job) + ":" + job.progressKey();
        return job.executionId.isEmpty() ? key : key + ":" + job.executionId;
    }

    // Keep the original jobs retryable until a file has actually been removed. Record only
    // existing targets so that a missing source before deletion is not mistaken for progress.
    private static Set<String> prepareWallpaperDeletion(Context context, File base, String id)
            throws java.io.IOException {
        Set<String> intent = new HashSet<>();
        // Distinguish a new attempt from a delayed recovery of the same paths and jobs.
        intent.add(ATTEMPT_PREFIX + UUID.randomUUID());
        if (isLocalId(id)) {
            recordDeletionTarget(intent, new File(localRoot(base), id));
        } else {
            cn.mirage.steam.SteamCore.parseId(id);
            File content = new File(base, "content");
            File packages = new File(base, "packages");
            String error = AppLocale.tr("拒绝操作链接目录", "Symbolic link directories are not allowed");
            for (File parent : List.of(base, content, packages)) {
                PackageIo.ensureNoLinks(parent, error);
            }
            recordDeletionTarget(intent, new File(content, id));
            recordDeletionTarget(intent, new File(packages, id + ".mpkg"));
            for (File dir : List.of(new File(base, ".staging"), new File(content, ".direct-staging"))) {
                if (!Files.isSymbolicLink(dir.toPath())) {
                    recordDeletionTarget(intent, new File(dir, id));
                    recordDeletionTarget(intent, new File(dir, id + ".chunks"));
                    recordDeletionTarget(intent, new File(dir, id + ".chunks.tmp"));
                }
            }
        }
        synchronized (WorkshopTasks.class) {
            for (Job job : tasks(context)) {
                if (id.equals(job.id) && !job.cleanupPending) {
                    intent.add(deletionJobKey(job));
                }
            }
            SharedPreferences prefs = taskPreferences(context);
            String key = DELETION_PREFIX + id;
            commitCleanup(prefs.edit().putStringSet(key, intent),
                    prefs.edit().putStringSet(key, prefs.getStringSet(key, null)));
        }
        return intent;
    }

    private static void recordDeletionTarget(Set<String> intent, File file) throws java.io.IOException {
        PackageIo.ensureNoLinks(file, AppLocale.tr("拒绝操作链接文件", "Symbolic links are not allowed"));
        if (file.exists()) {
            intent.add("path:" + file.getAbsolutePath());
        }
    }

    // Commit this phase separately: a later queue write can fail and the same path can be reinstalled.
    private static Set<String> recordFilesRemoved(Context context, String id, Set<String> intent) {
        SharedPreferences prefs = taskPreferences(context);
        String key = DELETION_PREFIX + id;
        Set<String> removed = new HashSet<>(intent);
        removed.add(FILES_REMOVED);
        try {
            commitCleanup(prefs.edit().putStringSet(key, removed), prefs.edit().putStringSet(key, intent));
        } catch (RuntimeException failure) {
            // Deleting the files cannot be rolled back with SharedPreferences. Keep independent
            // evidence for this exact attempt, even if a replacement appears at the original path.
            try {
                File marker = deletionMarker(context, intent);
                if (marker != null) {
                    Files.createFile(marker.toPath());
                }
            } catch (java.io.IOException | RuntimeException markerFailure) {
                failure.addSuppressed(markerFailure);
            }
            throw failure;
        }
        return removed;
    }

    private static File deletionMarker(Context context, Set<String> intent) {
        for (String entry : intent) {
            if (entry.startsWith(ATTEMPT_PREFIX)) {
                UUID attempt = UUID.fromString(entry.substring(ATTEMPT_PREFIX.length()));
                return new File(context.getNoBackupFilesDir(), "wallpaper-removed-" + attempt);
            }
        }
        return null;
    }

    private static void recoverWallpaperDeletions(Context context) {
        for (String key : taskPreferences(context).getAll().keySet()) {
            if (key.startsWith(DELETION_PREFIX)) {
                recoverWallpaperDeletion(context, key.substring(DELETION_PREFIX.length()));
            }
        }
    }

    private static List<Job> recoverWallpaperDeletion(Context context, String id) {
        Set<String> intent;
        synchronized (WorkshopTasks.class) {
            intent = taskPreferences(context).getStringSet(DELETION_PREFIX + id, null);
            forgetDeferredDeletionLocked(id);
            if (intent == null) {
                return List.of();
            }
            // Register before releasing the lock so the last holder cannot miss this request.
            DEFERRED_DELETIONS.put(id, context.getApplicationContext());
            if (DELETING.contains(id) || anyReservedLocked(id)
                    || hasUnfinishedTaskLocked(context, id, true) || waitingForPeerLocked(id)) {
                return List.of();
            }
            forgetDeferredDeletionLocked(id);
            DELETING.add(id);
        }
        try {
            return reconcileDeletion(context, id, intent);
        } catch (RuntimeException error) {
            android.util.Log.w("WorkshopTasks", "Wallpaper deletion remains pending", error);
            return List.of();
        } finally {
            releaseDeletion(id);
        }
    }

    // Both callers hold the ID reservation. Keep the journal until metadata cleanup succeeds.
    private static List<Job> reconcileDeletion(Context context, String id, Set<String> intent) {
        File marker = intent.contains(FILES_REMOVED) ? null : deletionMarker(context, intent);
        boolean changed = intent.contains(FILES_REMOVED) || (marker != null && marker.isFile()) || intent.stream()
                .filter(entry -> entry.startsWith("path:"))
                .anyMatch(entry -> Files.notExists(new File(entry.substring(5)).toPath()));
        List<Job> pending = List.of();
        if (changed) {
            pending = commitWallpaperDeletion(context, id, intent);
            // A newer install may have replaced the source or package while the app was stopped.
            File base = root(context);
            boolean absent = isLocalId(id)
                    ? Files.notExists(new File(localRoot(base), id).toPath())
                    : Files.notExists(new File(base, "content/" + id).toPath())
                            && Files.notExists(new File(base, "packages/" + id + ".mpkg").toPath());
            if (absent) {
                cleanupRemovedWallpaperMetadata(context, id);
            }
        }
        finishDeletionIntent(context, id, intent);
        if (marker != null && marker.exists() && !marker.delete()) {
            android.util.Log.w("WorkshopTasks", "Failed to remove wallpaper deletion marker");
        }
        return pending;
    }

    private static synchronized List<Job> commitWallpaperDeletion(Context context, String id, Set<String> intent) {
        TaskSnapshot tasks = snapshot(context);
        SharedPreferences prefs = taskPreferences(context);
        var edit = prefs.edit();
        var rollback = prefs.edit();
        List<Job> pending = new ArrayList<>();
        List<Queue> cleared = new ArrayList<>();
        for (Queue lane : Queue.values()) {
            Job current = tasks.current(lane);
            List<Job> failures = tasks.failed(lane);
            List<Job> removed = new ArrayList<>();
            if (current != null && current.id.equals(id) && intent.contains(deletionJobKey(current))) {
                rollback.putString(lane.currentKey, prefs.getString(lane.currentKey, null));
                edit.remove(lane.currentKey);
                removed.add(current);
                cleared.add(lane);
            }
            for (var it = failures.iterator(); it.hasNext();) {
                Job job = it.next();
                if (!job.cleanupPending && job.id.equals(id) && intent.contains(deletionJobKey(job))) {
                    it.remove();
                    removed.add(job);
                }
            }
            if (removed.isEmpty()) {
                continue;
            }
            // A conversion may own a partial download under a different wallpaper ID.
            for (Job job : removed) {
                if (!job.stagingItem().isEmpty()) {
                    Job marker = cleanupRecord(job);
                    failures.add(marker);
                    pending.add(marker);
                }
            }
            rollback.putString(lane.failedKey, prefs.getString(lane.failedKey, null));
            writeJobs(edit, lane.failedKey, failures);
        }
        commitCleanup(edit, rollback);
        cleared.forEach(LIVE_PROGRESS::remove);
        return pending;
    }

    static boolean deleteConvertedPackage(Context context, String id) {
        if (context == null || id == null || id.trim().isEmpty()) {
            return false;
        }
        try {
            reserveExclusive(id, () -> Thread.currentThread().isInterrupted());
            try {
                Downloaded item = find(context, id);
                if (item == null || item.directory == null || !item.directory.isDirectory()) {
                    return false;
                }
                File pkg = conversionOutput(context, id);
                if (pkg.isFile() && !Files.isSymbolicLink(pkg.toPath())) {
                    return pkg.delete();
                }
                return false;
            } finally {
                releaseExclusive(Set.of(id));
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    static Set<String> delete(File root, String id) throws Exception {
        String linkDirErr = AppLocale.tr("拒绝操作链接目录", "Symbolic link directories are not allowed");
        if (isLocalId(id)) {
            File local = localRoot(root);
            PackageIo.ensureNoLinks(local, linkDirErr);
            PackageIo.deleteTree(new File(local, id));
            return Set.of();
        }
        cn.mirage.steam.SteamCore.parseId(id);
        File contents = new File(root, "content"), packages = new File(root, "packages");
        PackageIo.ensureNoLinks(root, linkDirErr);
        PackageIo.ensureNoLinks(contents, linkDirErr);
        PackageIo.ensureNoLinks(packages, linkDirErr);
        PackageIo.deleteTree(new File(contents, id));
        PackageIo.deleteTree(new File(contents, id + ".previous"));
        Set<String> deletedStages = new HashSet<>();
        File staging = new File(root, ".staging");
        if (!Files.isSymbolicLink(staging.toPath())) {
            PackageIo.deleteTree(new File(staging, id));
            deleteIfRegular(new File(staging, id + ".chunks"));
            deleteIfRegular(new File(staging, id + ".chunks.tmp"));
            deletedStages.add("steam:" + id);
        }
        File directStaging = new File(contents, ".direct-staging");
        if (!Files.isSymbolicLink(directStaging.toPath())) {
            PackageIo.deleteTree(new File(directStaging, id));
            PackageIo.deleteTree(new File(directStaging, id + ".previous"));
            deleteIfRegular(new File(directStaging, id + ".chunks"));
            deleteIfRegular(new File(directStaging, id + ".chunks.tmp"));
            deletedStages.add("direct:" + id);
        }
        File pkg = new File(packages, id + ".mpkg");
        PackageIo.ensureNoLinks(pkg, AppLocale.tr("拒绝删除链接文件", "Refusing to delete symbolic link file"));
        if (pkg.exists() && !pkg.delete()) {
            throw new IllegalStateException(AppLocale.tr("无法删除本地壁纸包", "Failed to delete local wallpaper package"));
        }
        return deletedStages;
    }
    private static final class Project {
        String title, type, preview, rating, entry, description;
        boolean baked;
    }
    private static Project project(File directory) {
        File source = new File(directory, "project.json");
        if (!source.isFile() || Files.isSymbolicLink(source.toPath()) || source.length() > 1024 * 1024) {
            return null;
        }
        try {
            String untitled = AppLocale.tr("未命名壁纸", "Untitled Wallpaper");
            JSONObject json = SceneJson.parseObject(Files.readAllBytes(source.toPath()));
            Project value = new Project(); value.title = json.optString("title", untitled).trim();
            value.type = json.optString("type", "unknown")
                    .toLowerCase(Locale.ROOT); value.preview = json.optString("preview", "");
            value.rating = WallpaperFilters.rating(json.optString("contentrating"));
            value.entry = json.optString("file");
            value.description = json.optString("description");
            value.baked = json.optBoolean("mirage_baked", false);
            if (value.title.isEmpty()) {
                value.title = untitled;
            }
            return value;
        } catch (Exception ignored) { return null; }
    }
    private static File resolvePreview(File directory, String path) {
        if (directory == null || path == null || path.isEmpty()) {
            return null;
        }
        String normalized = MirageSceneEntry.normalizeRelativePath(path, "");
        if (normalized.isEmpty()) {
            return null;
        }
        try {
            File candidate = cn.mirage.steam.WorkshopDownload.resolve(directory, normalized);
            PackageIo.containedNoLinks(directory, normalized, "");
            if (candidate.isFile()) {
                return candidate;
            }
            return MirageSceneEntry.findCaseInsensitiveNoLinks(directory, normalized, "");
        } catch (Exception ignored) { return null; }
    }
    static long treeSize(File file) {
        if (Files.isSymbolicLink(file.toPath())) {
            return 0;
        }
        if (file.isFile()) {
            return file.length();
        }
        long size = 0; File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                long childSize = treeSize(child);
                size = Long.MAX_VALUE - size < childSize ? Long.MAX_VALUE : size + childSize;
            }
        }
        return size;
    }
    private static void deleteIfRegular(File file) throws java.io.IOException {
        if (Files.isSymbolicLink(file.toPath())) {
            throw new java.io.IOException(AppLocale.tr("拒绝删除链接文件", "Refusing to delete symbolic link file"));
        }
        if (file.exists() && !file.delete()) {
            throw new java.io.IOException(
                    AppLocale.tr("无法删除临时校验文件：", "Failed to delete temporary checksum file: ") + file.getName());
        }
    }
    static void deleteTree(File file) throws Exception {
        try { PackageIo.deleteTree(file); }
        catch (java.io.IOException error) {
            throw new IllegalStateException(AppLocale.tr("无法删除本地壁纸数据", "Failed to delete local wallpaper data"), error);
        }
    }
}
