package cn.mirage.mobilehelper.protocol;

import android.annotation.SuppressLint;

import cn.mirage.mobilehelper.AppLocale;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Durable, explicitly targeted MPKG transfer queue. Interrupted uploads require manual retry. */
public final class Outbox {
    public enum State { IMPORTING, WAITING, SENDING, SENT, FAILED, CANCELLED }

    private static final int MAX_FAILED_HISTORY = 20;
    private static final String FILE_CURRENT = "job.json";
    private static final String FILE_QUEUE = "queue.json";
    private static final String FILE_FAILED = "failed.json";

    public static final class Job {
        public final String id, target, title, message, cleanupWallpaperId;
        public final State state;
        public final long size, sent;
        public final int version;

        Job(
                String id,
                String target,
                String title,
                State state,
                long size,
                long sent,
                int version,
                String message,
                String cleanupWallpaperId) {
            this.id = id;
            this.target = target;
            this.title = title;
            this.state = state;
            this.size = size;
            this.sent = sent;
            this.version = version;
            this.message = message;
            this.cleanupWallpaperId = cleanupWallpaperId == null ? "" : cleanupWallpaperId;
        }

        public boolean active() { return state == State.IMPORTING || state == State.WAITING || state == State.SENDING; }
        public boolean retryable() { return (state == State.FAILED || state == State.CANCELLED) && version > 0; }
        Job change(State state, long sent, String message) {
            return new Job(id, target, title, state, size, sent, version, message, cleanupWallpaperId);
        }
    }

    private static final Object DISK_LOCK = new Object();
    private final File directory;
    private Job current;
    private final List<Job> pendingQueue = new ArrayList<>();
    private final List<Job> failedJobs = new ArrayList<>();

    public Outbox(File directory) throws Exception {
        this.directory = directory;
        synchronized (DISK_LOCK) {
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException(AppLocale.tr("无法创建传输缓存", "Failed to create transfer cache"));
            }
            File manifest = new File(directory, FILE_CURRENT);
            if (manifest.isFile()) {
                try {
                    if (manifest.length() > 16 * 1024) {
                        throw new IOException(AppLocale.tr("传输记录损坏", "Corrupted transfer record"));
                    }
                    JSONObject json = new JSONObject(
                            new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8));
                    current = parseJob(json);
                    if (current.state == State.SENDING || current.state == State.IMPORTING) {
                        save(current.change(State.FAILED, current.sent, AppLocale.tr(
                                "上次任务被中断，请先检查官方壁纸库，再重试或重新选择文件",
                                "Previous task was interrupted. Check the official app library, then retry or "
                                + "re-select the file")));
                    }
                } catch (Exception corrupt) {
                    current = null;
                    Files.deleteIfExists(manifest.toPath());
                    Files.deleteIfExists(new File(directory, "job.tmp").toPath());
                }
            }
            loadJobListLocked(FILE_QUEUE, pendingQueue, State.WAITING);
            loadJobListLocked(FILE_FAILED, failedJobs, State.FAILED);

            Set<String> keptFiles = new HashSet<>();
            if (current != null && current.state != State.SENT) {
                keptFiles.add(file(current).getName());
            }
            for (Job queued : pendingQueue) {
                keptFiles.add(file(queued).getName());
            }
            for (Job failed : failedJobs) {
                keptFiles.add(file(failed).getName());
            }
            File[] files = directory.listFiles();
            if (files != null) {
                for (File file : files) {
                    String name = file.getName();
                    if (name.equals("job.tmp")
                            || ((name.startsWith("job.") || name.startsWith("queue.") || name.startsWith("failed."))
                                    && name.endsWith(".tmp"))) {
                        Files.deleteIfExists(file.toPath());
                        continue;
                    }
                    boolean ownPackage = name.matches("[A-Fa-f0-9-]{36}\\.(mpkg|part)");
                    if (ownPackage && !keptFiles.contains(name)) {
                        Files.deleteIfExists(file.toPath());
                    }
                }
            }
        }
    }

    private static Job parseJob(JSONObject json) throws Exception {
        String id = json.getString("id");
        UUID.fromString(id);
        if (!id.matches("[A-Fa-f0-9-]{36}")) {
            throw new IOException(AppLocale.tr("传输记录损坏", "Corrupted transfer record"));
        }
        return new Job(id, json.getString("target"), json.getString("title"),
                State.valueOf(json.getString("state")), json.getLong("size"), json.getLong("sent"),
                json.getInt("version"), json.optString("message"),
                json.optString("cleanupWallpaperId", ""));
    }

    private static JSONObject toJson(Job job) throws Exception {
        return new JSONObject().put("id", job.id).put("target", job.target).put("title", job.title)
                .put("state", job.state.name()).put("size", job.size).put("sent", job.sent)
                .put("version", job.version).put("message", job.message)
                .put("cleanupWallpaperId", job.cleanupWallpaperId);
    }

    private void loadJobListLocked(String fileName, List<Job> dest, State expectedState) {
        File listFile = new File(directory, fileName);
        if (!listFile.isFile()) {
            return;
        }
        try {
            if (listFile.length() > 128 * 1024) {
                Files.deleteIfExists(listFile.toPath());
                return;
            }
            JSONArray array = new JSONArray(
                    new String(Files.readAllBytes(listFile.toPath()), StandardCharsets.UTF_8));
            for (int i = 0; i < array.length(); i++) {
                try {
                    Job parsed = parseJob(array.getJSONObject(i));
                    if (parsed.state == expectedState && file(parsed).isFile()) {
                        dest.add(parsed);
                    }
                } catch (Exception ignored) {
                    // Skip malformed entry while keeping valid queued transfers.
                }
            }
        } catch (Exception corrupt) {
            try {
                Files.deleteIfExists(listFile.toPath());
            } catch (IOException ignored) {
                // Best-effort cleanup of unreadable list file.
            }
        }
    }

    public synchronized Job job() { return current; }

    public synchronized List<Job> queuedJobs() {
        return pendingQueue.isEmpty() ? Collections.emptyList() : new ArrayList<>(pendingQueue);
    }

    public synchronized List<Job> failedJobs() {
        return failedJobs.isEmpty() ? Collections.emptyList() : new ArrayList<>(failedJobs);
    }

    public synchronized int queuedCount() { return pendingQueue.size(); }

    public synchronized int failedCount() {
        int extra = (current != null && current.state == State.FAILED) ? 1 : 0;
        return failedJobs.size() + extra;
    }

    public synchronized boolean hasActiveOrQueued() {
        return (current != null && current.active()) || !pendingQueue.isEmpty();
    }

    public File file(Job job) { return new File(directory, job.id + ".mpkg"); }

    public synchronized Job begin(String target, String title) throws Exception {
        return begin(target, title, "");
    }

    public synchronized Job begin(String target, String title, String cleanupWallpaperId) throws Exception {
        if (target == null || target.isEmpty()) {
            throw new IOException(AppLocale.tr("请先选择已配对的目标设备", "Please select a paired target device first"));
        }
        if (current != null && current.active()) {
            throw new IOException(
                    AppLocale.tr("已有传输任务，请先完成或取消", "A transfer is already in progress; finish or cancel it first"));
        }
        Job previous = current;
        String cleanId = cleanupWallpaperId == null ? "" : cleanupWallpaperId.trim();
        Job created = new Job(UUID.randomUUID().toString(), target, title, State.IMPORTING, 0, 0, 0,
                AppLocale.tr("正在复制并检查 MPKG…", "Copying and checking MPKG…"), cleanId);
        save(created);
        if (previous != null) {
            if (previous.state == State.FAILED && previous.version > 0 && file(previous).isFile()) {
                archiveFailedLocked(previous);
                saveListLocked(FILE_FAILED, failedJobs);
            } else {
                deleteQuietly(file(previous));
            }
        }
        return created;
    }

    @SuppressLint("UsableSpace")
    public void importFile(Job job, InputStream input) throws Exception {
        if (directory.getUsableSpace() < 16L * 1024 * 1024) {
            throw new IOException(AppLocale.tr("手机剩余存储空间不足", "Insufficient device storage space"));
        }
        File part = new File(directory, job.id + ".part");
        try {
            copyStreamToPart(part, input, () -> requireImporting(job.id));
            MobilePackage info = MobilePackage.inspect(part);
            boolean moved = false;
            synchronized (this) {
                requireImporting(job.id);
                movePartToPackage(part, file(job));
                moved = true;
                try {
                    save(new Job(job.id, job.target, info.title, State.WAITING, info.size, 0, info.version,
                            AppLocale.tr("等待目标设备连接，请打开官方 App", "Waiting for target device; open the official app"),
                            job.cleanupWallpaperId));
                } catch (Exception saveError) {
                    if (moved) {
                        Files.deleteIfExists(file(job).toPath());
                    }
                    throw saveError;
                }
            }
        } catch (Exception error) {
            Files.deleteIfExists(part.toPath());
            fail(job.id, error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
            throw error;
        } finally {
            Files.deleteIfExists(part.toPath());
        }
    }

    /**
     * Imports an MPKG stream into the queue without interrupting an active transfer.
     * If no transfer is active when import finishes, the imported job becomes current immediately.
     */
    @SuppressLint("UsableSpace")
    public Job enqueueFromStream(
            String target, String fallbackTitle, String cleanupWallpaperId, InputStream input) throws Exception {
        if (target == null || target.isEmpty()) {
            throw new IOException(AppLocale.tr("请先选择已配对的目标设备", "Please select a paired target device first"));
        }
        if (directory.getUsableSpace() < 16L * 1024 * 1024) {
            throw new IOException(AppLocale.tr("手机剩余存储空间不足", "Insufficient device storage space"));
        }
        String id = UUID.randomUUID().toString();
        String cleanId = cleanupWallpaperId == null ? "" : cleanupWallpaperId.trim();
        File part = new File(directory, id + ".part");
        File targetFile = new File(directory, id + ".mpkg");
        try {
            copyStreamToPart(part, input, () -> {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException(AppLocale.tr("文件导入已取消", "File import cancelled"));
                }
            });
            MobilePackage info = MobilePackage.inspect(part);
            String resolvedTitle = info.title != null && !info.title.isEmpty() ? info.title : fallbackTitle;
            Job ready = new Job(id, target, resolvedTitle, State.WAITING, info.size, 0, info.version,
                    AppLocale.tr("等待目标设备连接，请打开官方 App", "Waiting for target device; open the official app"),
                    cleanId);
            boolean moved = false;
            synchronized (this) {
                movePartToPackage(part, targetFile);
                moved = true;
                try {
                    if (current == null || !current.active()) {
                        Job previous = current;
                        save(ready);
                        if (previous != null && previous.state != State.FAILED) {
                            deleteQuietly(file(previous));
                        } else if (previous != null && previous.state == State.FAILED) {
                            archiveFailedLocked(previous);
                            saveListLocked(FILE_FAILED, failedJobs);
                        }
                    } else {
                        pendingQueue.add(ready);
                        saveListLocked(FILE_QUEUE, pendingQueue);
                    }
                } catch (Exception saveError) {
                    if (moved) {
                        Files.deleteIfExists(targetFile.toPath());
                    }
                    throw saveError;
                }
            }
            return ready;
        } finally {
            Files.deleteIfExists(part.toPath());
        }
    }

    private interface CopyGuard {
        void check() throws IOException;
    }

    private static void copyStreamToPart(File part, InputStream input, CopyGuard guard) throws IOException {
        try (FileOutputStream output = new FileOutputStream(part)) {
            byte[] buffer = new byte[128 * 1024];
            long size = 0;
            int count;
            while ((count = input.read(buffer)) >= 0) {
                guard.check();
                if (count == 0) {
                    continue;
                }
                size += count;
                if (size > 0xffff_ffffL) {
                    throw new IOException(
                            AppLocale.tr("MPKG 文件超过 4 GB 格式限制", "MPKG file exceeds the 4 GB format limit"));
                }
                output.write(buffer, 0, count);
            }
            output.getFD().sync();
        }
    }

    private static void movePartToPackage(File part, File dest) throws IOException {
        try {
            Files.move(
                    part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException fallbackMove) {
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private synchronized void requireImporting(String id) throws IOException {
        if (Thread.currentThread().isInterrupted() || current == null || !current.id.equals(id)
                || current.state != State.IMPORTING) {
            throw new IOException(AppLocale.tr("文件导入已取消", "File import cancelled"));
        }
    }

    public synchronized Job claim() throws Exception {
        if (current == null || current.state != State.WAITING) {
            return null;
        }
        save(current.change(State.SENDING, 0, AppLocale.tr("正在发送到官方 App…", "Sending to official app…")));
        return current;
    }

    public synchronized boolean cancelled(String id) {
        return current == null || !current.id.equals(id) || current.state != State.SENDING;
    }

    public synchronized void progress(String id, long sent) {
        if (current != null && current.id.equals(id) && current.state == State.SENDING) {
            current = current.change(State.SENDING, sent, AppLocale.tr("正在发送到官方 App…", "Sending to official app…"));
        }
    }

    public synchronized boolean sent(String id) throws Exception {
        if (current != null && current.id.equals(id) && current.state == State.SENDING) {
            Job finished = current.change(State.SENT, current.size,
                    AppLocale.tr(
                    "发送完成，请在官方 App 中确认导入和播放", "Transfer complete; confirm import and playback in the official app"));
            deleteQuietly(file(finished));
            if (!pendingQueue.isEmpty()) {
                Job next = pendingQueue.remove(0);
                save(next);
                saveListLocked(FILE_QUEUE, pendingQueue);
            } else {
                save(finished);
            }
            return true;
        }
        return false;
    }

    public synchronized boolean fail(String id, String message) throws Exception {
        if (current != null && current.id.equals(id) && current.active()) {
            Job failedJob = current.change(State.FAILED, current.sent, message);
            if (!pendingQueue.isEmpty()) {
                if (failedJob.version > 0 && file(failedJob).isFile()) {
                    archiveFailedLocked(failedJob);
                    saveListLocked(FILE_FAILED, failedJobs);
                } else {
                    deleteQuietly(file(failedJob));
                }
                Job next = pendingQueue.remove(0);
                save(next);
                saveListLocked(FILE_QUEUE, pendingQueue);
            } else {
                save(failedJob);
            }
            return true;
        }
        return false;
    }

    public synchronized Job cancel() throws Exception {
        if (current != null && current.active()) {
            Job cancelled = current.change(State.CANCELLED, current.sent, AppLocale.tr("任务已取消", "Task cancelled"));
            if (!pendingQueue.isEmpty()) {
                deleteQuietly(file(cancelled));
                Job next = pendingQueue.remove(0);
                save(next);
                saveListLocked(FILE_QUEUE, pendingQueue);
                return cancelled;
            }
            save(cancelled);
        }
        return current;
    }

    public synchronized Job cancelAll() throws Exception {
        for (Job queued : pendingQueue) {
            deleteQuietly(file(queued));
        }
        pendingQueue.clear();
        saveListLocked(FILE_QUEUE, pendingQueue);
        return cancel();
    }

    public synchronized boolean cancelQueued(String id) throws Exception {
        if (id == null || id.isEmpty()) {
            return false;
        }
        Iterator<Job> it = pendingQueue.iterator();
        while (it.hasNext()) {
            Job job = it.next();
            if (id.equals(job.id)) {
                it.remove();
                deleteQuietly(file(job));
                saveListLocked(FILE_QUEUE, pendingQueue);
                return true;
            }
        }
        return false;
    }

    public synchronized boolean prioritizeQueued(String id) throws Exception {
        if (id == null || id.isEmpty() || pendingQueue.size() <= 1) {
            return false;
        }
        int idx = -1;
        for (int i = 0; i < pendingQueue.size(); i++) {
            if (id.equals(pendingQueue.get(i).id)) {
                idx = i;
                break;
            }
        }
        if (idx <= 0) {
            return false;
        }
        Job chosen = pendingQueue.remove(idx);
        pendingQueue.add(0, chosen);
        saveListLocked(FILE_QUEUE, pendingQueue);
        return true;
    }

    public synchronized boolean reorderQueued(String fromId, String toId) throws Exception {
        if (fromId == null || toId == null || fromId.isEmpty() || toId.isEmpty()
                || fromId.equals(toId) || pendingQueue.size() <= 1) {
            return false;
        }
        int fromIdx = -1;
        int toIdx = -1;
        for (int i = 0; i < pendingQueue.size(); i++) {
            String jobId = pendingQueue.get(i).id;
            if (fromId.equals(jobId)) {
                fromIdx = i;
            }
            if (toId.equals(jobId)) {
                toIdx = i;
            }
        }
        if (fromIdx < 0 || toIdx < 0 || fromIdx == toIdx) {
            return false;
        }
        Job moved = pendingQueue.remove(fromIdx);
        pendingQueue.add(toIdx, moved);
        saveListLocked(FILE_QUEUE, pendingQueue);
        return true;
    }

    public synchronized void retry() throws Exception {
        if (current == null || !current.retryable() || !file(current).isFile()) {
            throw new IOException(AppLocale.tr("请重新选择 MPKG 文件", "Please re-select the MPKG file"));
        }
        save(current.change(
                State.WAITING, 0,
                AppLocale.tr("等待目标设备连接，请打开官方 App", "Waiting for target device; open the official app")));
    }

    public synchronized Job retryJob(String id) throws Exception {
        if (id == null || id.isEmpty()) {
            return null;
        }
        if (current != null && id.equals(current.id) && current.retryable()) {
            retry();
            return current;
        }
        Job match = null;
        Iterator<Job> it = failedJobs.iterator();
        while (it.hasNext()) {
            Job candidate = it.next();
            if (id.equals(candidate.id)) {
                it.remove();
                match = candidate;
                break;
            }
        }
        if (match == null) {
            return null;
        }
        saveListLocked(FILE_FAILED, failedJobs);
        if (!match.retryable() || !file(match).isFile()) {
            deleteQuietly(file(match));
            throw new IOException(AppLocale.tr("请重新选择 MPKG 文件", "Please re-select the MPKG file"));
        }
        Job requeued = match.change(
                State.WAITING, 0,
                AppLocale.tr("等待目标设备连接，请打开官方 App", "Waiting for target device; open the official app"));
        if (current == null || !current.active()) {
            Job previous = current;
            save(requeued);
            if (previous != null && previous.state != State.FAILED) {
                deleteQuietly(file(previous));
            } else if (previous != null && previous.state == State.FAILED) {
                archiveFailedLocked(previous);
                saveListLocked(FILE_FAILED, failedJobs);
            }
        } else {
            pendingQueue.add(requeued);
            saveListLocked(FILE_QUEUE, pendingQueue);
        }
        return requeued;
    }

    public synchronized boolean removeFailed(String id) throws Exception {
        if (id == null || id.isEmpty()) {
            return false;
        }
        if (current != null && id.equals(current.id) && !current.active()) {
            deleteQuietly(file(current));
            Files.deleteIfExists(new File(directory, FILE_CURRENT).toPath());
            current = null;
            return true;
        }
        Iterator<Job> it = failedJobs.iterator();
        while (it.hasNext()) {
            Job candidate = it.next();
            if (id.equals(candidate.id)) {
                it.remove();
                deleteQuietly(file(candidate));
                saveListLocked(FILE_FAILED, failedJobs);
                return true;
            }
        }
        return false;
    }

    public synchronized void clearFailed() throws Exception {
        for (Job failed : failedJobs) {
            deleteQuietly(file(failed));
        }
        failedJobs.clear();
        saveListLocked(FILE_FAILED, failedJobs);
        if (current != null && (current.state == State.FAILED || current.state == State.CANCELLED)) {
            deleteQuietly(file(current));
            Files.deleteIfExists(new File(directory, FILE_CURRENT).toPath());
            current = null;
        }
    }

    public synchronized Job purgeForTarget(String target) throws Exception {
        if (target == null || target.isEmpty()) {
            return null;
        }
        boolean queueChanged = false;
        Iterator<Job> qIt = pendingQueue.iterator();
        while (qIt.hasNext()) {
            Job queued = qIt.next();
            if (target.equals(queued.target)) {
                qIt.remove();
                deleteQuietly(file(queued));
                queueChanged = true;
            }
        }
        if (queueChanged) {
            saveListLocked(FILE_QUEUE, pendingQueue);
        }
        boolean failedChanged = false;
        Iterator<Job> fIt = failedJobs.iterator();
        while (fIt.hasNext()) {
            Job failed = fIt.next();
            if (target.equals(failed.target)) {
                fIt.remove();
                deleteQuietly(file(failed));
                failedChanged = true;
            }
        }
        if (failedChanged) {
            saveListLocked(FILE_FAILED, failedJobs);
        }
        if (current != null && target.equals(current.target)) {
            if (current.active()) {
                return cancel();
            }
            deleteQuietly(file(current));
            Files.deleteIfExists(new File(directory, FILE_CURRENT).toPath());
            current = null;
        }
        return null;
    }

    public synchronized void clear() throws Exception {
        if (hasActiveOrQueued()) {
            throw new IOException(AppLocale.tr("请先取消任务", "Please cancel the task first"));
        }
        for (Job failed : failedJobs) {
            deleteQuietly(file(failed));
        }
        failedJobs.clear();
        saveListLocked(FILE_FAILED, failedJobs);
        if (current != null) {
            deleteQuietly(file(current));
        }
        Files.deleteIfExists(new File(directory, FILE_CURRENT).toPath());
        Files.deleteIfExists(new File(directory, FILE_QUEUE).toPath());
        current = null;
    }

    private void archiveFailedLocked(Job failedJob) {
        failedJobs.removeIf(item -> item.id.equals(failedJob.id));
        failedJobs.add(0, failedJob);
        while (failedJobs.size() > MAX_FAILED_HISTORY) {
            Job evicted = failedJobs.remove(failedJobs.size() - 1);
            deleteQuietly(file(evicted));
        }
    }

    private static void deleteQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
            // Best-effort cleanup of stale MPKG package file.
        }
    }

    private void save(Job job) throws Exception {
        JSONObject json = toJson(job);
        synchronized (DISK_LOCK) {
            writeAtomicLocked(FILE_CURRENT, "job.", json.toString());
            current = job;
        }
    }

    private void saveListLocked(String fileName, List<Job> jobs) throws Exception {
        JSONArray array = new JSONArray();
        for (Job job : jobs) {
            array.put(toJson(job));
        }
        synchronized (DISK_LOCK) {
            if (jobs.isEmpty()) {
                Files.deleteIfExists(new File(directory, fileName).toPath());
            } else {
                String prefix = fileName.replace(".json", ".");
                writeAtomicLocked(fileName, prefix, array.toString());
            }
        }
    }

    private void writeAtomicLocked(String fileName, String tempPrefix, String payload) throws Exception {
        File temp = new File(directory, tempPrefix + UUID.randomUUID() + ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(temp)) {
                output.write(payload.getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            File target = new File(directory, fileName);
            try {
                Files.move(temp.toPath(), target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception error) {
            Files.deleteIfExists(temp.toPath());
            throw error;
        }
    }
}
