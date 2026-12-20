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
        boolean downloadOnly;
        boolean localConversion;
        boolean directDownload;
        boolean bakeTask;
        boolean resumeOnSteamMode;
        String directStagingId = "";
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
            return bakeTask ? "" : (directStagingId.isEmpty() && !localConversion ? id : directStagingId);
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

        boolean autoResumesOnSteam() {
            return paused() && !localConversion && !bakeTask && !directDownload && resumeOnSteamMode;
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
    private static final ConcurrentHashMap<Queue, Job> LIVE_PROGRESS = new ConcurrentHashMap<>();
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
        job.instance = json.optString("instance", "legacy:" + job.id); job.downloadOnly = json.optBoolean(
                "downloadOnly");
        job.directDownload = !job.localConversion && !job.bakeTask && json.optBoolean("directDownload");
        job.resumeOnSteamMode = json.optBoolean("resumeOnSteamMode");
        job.directStagingId = json.optString("directStagingId");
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
        copy.downloadOnly = src.downloadOnly;
        copy.localConversion = src.localConversion;
        copy.directDownload = src.directDownload;
        copy.bakeTask = src.bakeTask;
        copy.resumeOnSteamMode = src.resumeOnSteamMode;
        copy.directStagingId = src.directStagingId;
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
                    commit(preferences.edit().remove(queue.currentKey));
                }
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
        failures.removeIf(item -> item.progressKey().equals(failedJob.progressKey()) || item.id.equals(failedJob.id));
        failures.add(0, copyJob(failedJob));
        while (failures.size() > MAX_FAILED_HISTORY) {
            failures.remove(failures.size() - 1);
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
        if (DELETING.contains(job.id)) {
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
        if (failures.removeIf(item -> item.id.equals(job.id))) {
            writeJobs(edit, lane.failedKey, failures);
        }
        commit(edit);
        return true;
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
        var edit = preferences.edit().remove(Queue.DOWNLOAD.currentKey);
        if (!alreadyInConversion) {
            Job conversion = parse(json(download));
            conversion.bakeTask = false;
            conversion.bakeStage = "";
            conversion.bakeConfig = null;
            conversion.localConversion = true;
            conversion.directDownload = false;
            conversion.directStagingId = "";
            conversion.resumeOnSteamMode = false;
            conversion.completed = conversion.total = 0;
            markQueued(conversion);
            pending.add(conversion);
            writeQueue(edit, Queue.CONVERSION, pending);
            List<Job> failures = readJobs(preferences, Queue.CONVERSION.failedKey);
            if (failures.removeIf(item -> item.id.equals(download.id))) {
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

    static void clearFailed(Context context, Queue targetQueue) {
        final List<Job> toCleanup = new ArrayList<>();
        synchronized (WorkshopTasks.class) {
            migrate(context);
            SharedPreferences preferences = taskPreferences(context);
            Set<String> referencedStageIds = new HashSet<>();
            for (Queue lane : Queue.values()) {
                Job current = resolveCurrent(preferences, lane);
                if (current != null) {
                    String stageId = stageIdForJob(current);
                    if (!stageId.isEmpty()) {
                        referencedStageIds.add(stageId);
                    }
                }
                for (Job pending : readJobs(preferences, lane.pendingKey)) {
                    String stageId = stageIdForJob(pending);
                    if (!stageId.isEmpty()) {
                        referencedStageIds.add(stageId);
                    }
                }
                if (targetQueue != null && lane != targetQueue) {
                    for (Job keptFailed : readJobs(preferences, lane.failedKey)) {
                        String stageId = stageIdForJob(keptFailed);
                        if (!stageId.isEmpty()) {
                            referencedStageIds.add(stageId);
                        }
                    }
                }
            }
            for (Queue lane : Queue.values()) {
                if (targetQueue != null && lane != targetQueue) {
                    continue;
                }
                for (Job failedJob : readJobs(preferences, lane.failedKey)) {
                    if (failedJob.bakeTask) {
                        toCleanup.add(failedJob);
                    } else {
                        String stageId = stageIdForJob(failedJob);
                        if (!stageId.isEmpty() && !referencedStageIds.contains(stageId)) {
                            toCleanup.add(failedJob);
                            referencedStageIds.add(stageId);
                        }
                    }
                }
            }
            if (targetQueue == null) {
                clearAllFailed(preferences);
            } else {
                clearFailed(preferences, targetQueue);
            }
        }
        for (Job job : toCleanup) {
            if (job.bakeTask) {
                VideoWallpaperApplier.consumeAutoApplyAfterBake(context, job.progressKey());
            } else {
                try {
                    discardStageInternal(context, job, false, null);
                } catch (RuntimeException e) {
                    android.util.Log.w("WorkshopTasks", "Failed to clear staging files for " + job.id, e);
                }
            }
        }
    }

    static synchronized void clearAllFailed(SharedPreferences preferences) {
        var edit = preferences.edit();
        for (Queue lane : Queue.values()) {
            edit.remove(lane.failedKey);
        }
        commit(edit);
    }

    static synchronized void clearFailed(SharedPreferences preferences, Queue queue) {
        if (queue == null) {
            clearAllFailed(preferences);
            return;
        }
        var edit = preferences.edit();
        edit.remove(queue.failedKey);
        commit(edit);
    }

    private static ArrayList<Job> readJobs(SharedPreferences preferences, String key) {
        ArrayList<Job> result = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(preferences.getString(key, "[]"));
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

    private static Job nextQueued(Job current, List<Job> jobs, Queue queue, boolean direct) {
        if (queue == Queue.DOWNLOAD && direct && !DirectWorkshop.available()) {
            return null;
        }
        if (current != null && current.blocksQueue() && current.matchesMode(direct)) {
            return null;
        }
        if (!direct && queue == Queue.DOWNLOAD && jobs.stream().anyMatch(Job::autoResumesOnSteam)) {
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
        List<Job> jobs = readJobs(preferences, queue.pendingKey);
        Job next = jobs.stream().filter(job -> job.queued() && job.matchesMode(direct) && job.progressKey().equals(key))
                .findFirst().orElse(null);
        if (next == null) {
            return null;
        }
        jobs.remove(next);
        Job previous = resolveCurrent(preferences, queue);
        if (previous != null && previous.blocksQueue()) {
            if (previous.matchesMode(direct)) {
                previous.state = "QUEUED";
                previous.message = AppLocale.tr("等待继续", "Waiting to resume");
            } else {
                pauseForMode(previous);
            }
            jobs.add(0, previous);
        }
        return activate(preferences, previous, next, jobs);
    }

    static void pauseForMode(Job job) {
        if (job.running() && !job.localConversion && !job.bakeTask && !job.directDownload) {
            job.resumeOnSteamMode = true;
        }
        pauseBlocked(job);
    }

    private static void pauseBlocked(Job job) {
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
        next.resumeOnSteamMode = false;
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
        LIVE_PROGRESS.put(queue, copyJob(next));
        commit(writeQueue(edit, queue, jobs));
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
        if (retry == null) {
            return false;
        }
        if (DELETING.contains(retry.id)) {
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
    static boolean cancelQueued(Context context, Queue queue, String key) {
        final Job selected;
        final String deletingId;
        synchronized (WorkshopTasks.class) {
            List<Job> jobs = queued(context, queue);
            selected = jobs.stream().filter(job -> job.progressKey().equals(key)).findFirst().orElse(null);
            if (selected == null) {
                return false;
            }
            deletingId = reserveStageDeleteLocked(selected);
            try {
                jobs.remove(selected);
                commit(writeQueue(taskPreferences(context).edit(), queue, jobs));
            } catch (RuntimeException error) {
                if (deletingId != null) {
                    DELETING.remove(deletingId);
                    WorkshopTasks.class.notifyAll();
                }
                throw error;
            }
        }
        discardStageInternal(context, selected, false, deletingId);
        if (selected.bakeTask) {
            VideoWallpaperApplier.consumeAutoApplyAfterBake(context, selected.progressKey());
        }
        return true;
    }
    static boolean cancelStopped(Context context, Queue queue, String key) {
        final Job toDiscard;
        final String deletingId;
        synchronized (WorkshopTasks.class) {
            Job current = read(context, queue);
            if (current != null && current.progressKey().equals(key)) {
                if (WorkshopService.running(current) || !current.resumable()) {
                    return false;
                }
                deletingId = reserveStageDeleteLocked(current);
                try {
                    current.state = "CANCELLED";
                    current.message = AppLocale.tr("任务已取消", "Task cancelled");
                    save(context, current);
                } catch (RuntimeException error) {
                    if (deletingId != null) {
                        DELETING.remove(deletingId);
                        WorkshopTasks.class.notifyAll();
                    }
                    throw error;
                }
                toDiscard = current;
            } else {
                List<Job> failures = failed(context, queue);
                Job selected = failures.stream().filter(job -> job.progressKey().equals(key)).findFirst().orElse(null);
                if (selected == null) {
                    return false;
                }
                deletingId = reserveStageDeleteLocked(selected);
                try {
                    failures.remove(selected);
                    commit(writeJobs(taskPreferences(context).edit(), queue.failedKey, failures));
                } catch (RuntimeException error) {
                    if (deletingId != null) {
                        DELETING.remove(deletingId);
                        WorkshopTasks.class.notifyAll();
                    }
                    throw error;
                }
                toDiscard = selected;
            }
        }
        discardStageInternal(context, toDiscard, false, deletingId);
        if (toDiscard.bakeTask) {
            VideoWallpaperApplier.consumeAutoApplyAfterBake(context, toDiscard.progressKey());
        }
        return true;
    }
    private static String stageIdForJob(Job job) {
        if (job.bakeTask) {
            return "";
        }
        boolean directStage = job.directDownload || !job.directStagingId.isEmpty();
        return directStage ? job.stagingItem() : !job.localConversion ? job.id : "";
    }
    private static boolean anyReservedLocked(String id) {
        Integer shared = SHARED_USE.get(id);
        return EXCLUSIVE_USE.contains(id) || (shared != null && shared > 0);
    }
    private static String reserveStageDeleteLocked(Job job) {
        String id = stageIdForJob(job);
        if (id.isEmpty()) {
            return null;
        }
        cn.mirage.steam.SteamCore.parseId(id);
        if (anyReservedLocked(id)) {
            throw new IllegalStateException(AppLocale.tr("壁纸暂存文件仍在使用", "Wallpaper staging files are still in use"));
        }
        if (!DELETING.add(id)) {
            throw new IllegalStateException(
                    AppLocale.tr("壁纸正在删除，请稍后重试", "Wallpaper is being deleted; try again later"));
        }
        return id;
    }
    static void discardStage(Context context, Job job, boolean ownsReservation) {
        discardStageInternal(context, job, ownsReservation, null);
    }
    private static void discardStageInternal(
            Context context, Job job, boolean ownsReservation, String alreadyReservedDeleteId) {
        if (job.bakeTask) {
            return;
        }
        boolean directStage = job.directDownload || !job.directStagingId.isEmpty();
        String id = stageIdForJob(job);
        if (id.isEmpty()) {
            return;
        }
        cn.mirage.steam.SteamCore.parseId(id);
        boolean markedDeleting = alreadyReservedDeleteId != null;
        if (!markedDeleting) {
            synchronized (WorkshopTasks.class) {
                if (!ownsReservation && anyReservedLocked(id)) {
                    throw new IllegalStateException(
                            AppLocale.tr("壁纸暂存文件仍在使用", "Wallpaper staging files are still in use"));
                }
                if (!ownsReservation) {
                    if (!DELETING.add(id)) {
                        throw new IllegalStateException(
                                AppLocale.tr("壁纸正在删除，请稍后重试", "Wallpaper is being deleted; try again later"));
                    }
                    markedDeleting = true;
                }
            }
        }
        try {
            File base = root(context);
            File content = new File(base, "content");
            String linkDirErr = AppLocale.tr("拒绝操作链接目录", "Symbolic link directories are not allowed");
            PackageIo.ensureNoLinks(base, linkDirErr);
            PackageIo.ensureNoLinks(content, linkDirErr);
            if (directStage) {
                File staging = new File(content, ".direct-staging");
                PackageIo.ensureNoLinks(staging, linkDirErr);
                PackageIo.deleteTree(new File(staging, id));
                PackageIo.deleteTree(new File(staging, id + ".previous"));
            } else {
                File staging = new File(base, ".staging");
                PackageIo.ensureNoLinks(staging, linkDirErr);
                PackageIo.deleteTree(new File(staging, id));
                deleteIfRegular(new File(staging, id + ".chunks"));
                deleteIfRegular(new File(staging, id + ".chunks.tmp"));
                PackageIo.deleteTree(new File(content, id + ".previous"));
            }
        } catch (Exception error) {
            throw new IllegalStateException(directStage
                    ? AppLocale.tr("无法清理免登录下载暂存文件", "Failed to clear sign-in-free staging files")
                    : AppLocale.tr("无法清理下载暂存文件", "Failed to clear download staging files"), error);
        } finally {
            if (markedDeleting) {
                synchronized (WorkshopTasks.class) {
                    DELETING.remove(id);
                    WorkshopTasks.class.notifyAll();
                }
            }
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
        return anyReservedLocked(id)
                || PeerSyncService.isWallpaperQueuedOrActive(id)
                || tasks(context).stream().anyMatch(job -> job.id.equals(id)
                && (job.queued() || WorkshopService.running(job) || "PAUSED".equals(job.state)));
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
        WorkshopTasks.class.notifyAll();
    }
    static synchronized void reserveShared(String id, java.util.function.BooleanSupplier cancelled)
            throws java.io.IOException, InterruptedException {
        while (EXCLUSIVE_USE.contains(id)) {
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
            if (inUse(context, id)) {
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
            synchronized (WorkshopTasks.class) {
                DELETING.remove(id);
                WorkshopTasks.class.notifyAll();
            }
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
            delete(root(context), id);
            cleanupRemovedWallpaperMetadata(context, id);
        } finally {
            synchronized (WorkshopTasks.class) {
                DELETING.remove(id);
                WorkshopTasks.class.notifyAll();
            }
        }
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
        synchronized (WorkshopTasks.class) {
            var edit = taskPreferences(context).edit();
            for (Queue queue : Queue.values()) {
                Job job = read(context, queue);
                if (job != null && job.id.equals(id)) {
                    LIVE_PROGRESS.remove(queue);
                    edit.remove(queue.currentKey);
                }
                List<Job> failures = failed(context, queue);
                if (failures.removeIf(failedJob -> failedJob.id.equals(id))) {
                    writeJobs(edit, queue.failedKey, failures);
                }
            }
            commit(edit);
        }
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

    static void delete(File root, String id) throws Exception {
        String linkDirErr = AppLocale.tr("拒绝操作链接目录", "Symbolic link directories are not allowed");
        if (isLocalId(id)) {
            File local = localRoot(root);
            PackageIo.ensureNoLinks(local, linkDirErr);
            PackageIo.deleteTree(new File(local, id));
            return;
        }
        cn.mirage.steam.SteamCore.parseId(id);
        File contents = new File(root, "content"), packages = new File(root, "packages");
        PackageIo.ensureNoLinks(root, linkDirErr);
        PackageIo.ensureNoLinks(contents, linkDirErr);
        PackageIo.ensureNoLinks(packages, linkDirErr);
        PackageIo.deleteTree(new File(contents, id));
        PackageIo.deleteTree(new File(contents, id + ".previous"));
        File staging = new File(root, ".staging");
        if (!Files.isSymbolicLink(staging.toPath())) {
            PackageIo.deleteTree(new File(staging, id));
            deleteIfRegular(new File(staging, id + ".chunks"));
            deleteIfRegular(new File(staging, id + ".chunks.tmp"));
        }
        File directStaging = new File(contents, ".direct-staging");
        if (!Files.isSymbolicLink(directStaging.toPath())) {
            PackageIo.deleteTree(new File(directStaging, id));
            PackageIo.deleteTree(new File(directStaging, id + ".previous"));
        }
        File pkg = new File(packages, id + ".mpkg");
        PackageIo.ensureNoLinks(pkg, AppLocale.tr("拒绝删除链接文件", "Refusing to delete symbolic link file"));
        if (pkg.exists() && !pkg.delete()) {
            throw new IllegalStateException(AppLocale.tr("无法删除本地壁纸包", "Failed to delete local wallpaper package"));
        }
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
