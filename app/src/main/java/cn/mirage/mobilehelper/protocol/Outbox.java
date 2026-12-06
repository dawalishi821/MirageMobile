package cn.mirage.mobilehelper.protocol;

import cn.mirage.mobilehelper.AppLocale;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** One durable, explicitly targeted transfer. Interrupted uploads require manual retry. */
public final class Outbox {
    public enum State { IMPORTING, WAITING, SENDING, SENT, FAILED, CANCELLED }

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

    public Outbox(File directory) throws Exception {
        this.directory = directory;
        synchronized (DISK_LOCK) {
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException(AppLocale.tr("无法创建传输缓存", "Failed to create transfer cache"));
            }
            File manifest = new File(directory, "job.json");
            if (manifest.isFile()) {
                try {
                    if (manifest.length() > 16 * 1024) {
                        throw new IOException(AppLocale.tr("传输记录损坏", "Corrupted transfer record"));
                    }
                    JSONObject json = new JSONObject(
                            new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8));
                    String id = json.getString("id");
                    UUID.fromString(id);
                    if (!id.matches("[A-Fa-f0-9-]{36}")) {
                        throw new IOException(AppLocale.tr("传输记录损坏", "Corrupted transfer record"));
                    }
                    current = new Job(id, json.getString("target"), json.getString("title"),
                            State.valueOf(json.getString("state")), json.getLong("size"), json.getLong("sent"),
                            json.getInt("version"), json.optString("message"),
                            json.optString("cleanupWallpaperId", ""));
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
            File[] files = directory.listFiles();
            if (files != null) {
                for (File file : files) {
                    String name = file.getName();
                    if (name.equals("job.tmp") || (name.startsWith("job.") && name.endsWith(".tmp"))) {
                        Files.deleteIfExists(file.toPath());
                        continue;
                    }
                    boolean ownPackage = name.matches("[A-Fa-f0-9-]{36}\\.(mpkg|part)");
                    boolean keepCurrent = current != null && current.state != State.SENT && file.equals(file(current));
                    if (ownPackage && !keepCurrent) {
                        Files.deleteIfExists(file.toPath());
                    }
                }
            }
        }
    }

    public synchronized Job job() { return current; }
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
            try {
                Files.deleteIfExists(file(previous).toPath());
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        return created;
    }

    @android.annotation.SuppressLint("UsableSpace")
    public void importFile(Job job, InputStream input) throws Exception {
        if (directory.getUsableSpace() < 16L * 1024 * 1024) {
            throw new IOException(AppLocale.tr("手机剩余存储空间不足", "Insufficient device storage space"));
        }
        File part = new File(directory, job.id + ".part");
        try {
            try (FileOutputStream output = new FileOutputStream(part)) {
                byte[] buffer = new byte[128 * 1024];
                long size = 0;
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    requireImporting(job.id);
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
            MobilePackage info = MobilePackage.inspect(part);
            boolean moved = false;
            synchronized (this) {
                requireImporting(job.id);
                try {
                    Files.move(
                            part.toPath(), file(job).toPath(), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException fallbackMove) {
                    Files.move(part.toPath(), file(job).toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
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
            save(finished);
            try {
                Files.deleteIfExists(file(finished).toPath());
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
            return true;
        }
        return false;
    }

    public synchronized void fail(String id, String message) throws Exception {
        if (current != null && current.id.equals(id) && current.active()) {
            save(current.change(State.FAILED, current.sent, message));
        }
    }

    public synchronized Job cancel() throws Exception {
        if (current != null && current.active()) {
            save(current.change(State.CANCELLED, current.sent, AppLocale.tr("任务已取消", "Task cancelled")));
        }
        return current;
    }

    public synchronized void retry() throws Exception {
        if (current == null || !current.retryable() || !file(current).isFile()) {
            throw new IOException(AppLocale.tr("请重新选择 MPKG 文件", "Please re-select the MPKG file"));
        }
        save(current.change(
                State.WAITING, 0,
                AppLocale.tr("等待目标设备连接，请打开官方 App", "Waiting for target device; open the official app")));
    }

    public synchronized void clear() throws Exception {
        if (current != null && current.active()) {
            throw new IOException(AppLocale.tr("请先取消任务", "Please cancel the task first"));
        }
        if (current != null) {
            Files.deleteIfExists(file(current).toPath());
        }
        Files.deleteIfExists(new File(directory, "job.json").toPath());
        current = null;
    }

    private void save(Job job) throws Exception {
        JSONObject json = new JSONObject().put("id", job.id).put("target", job.target).put("title", job.title)
                .put("state", job.state.name()).put("size", job.size).put("sent", job.sent)
                .put("version", job.version).put("message", job.message)
                .put("cleanupWallpaperId", job.cleanupWallpaperId);
        synchronized (DISK_LOCK) {
            File temp = new File(directory, "job." + UUID.randomUUID() + ".tmp");
            try {
                try (FileOutputStream output = new FileOutputStream(temp)) {
                    output.write(json.toString().getBytes(StandardCharsets.UTF_8));
                    output.getFD().sync();
                }
                File target = new File(directory, "job.json");
                try {
                    Files.move(temp.toPath(), target.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException fallback) {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                current = job;
            } catch (Exception error) {
                Files.deleteIfExists(temp.toPath());
                throw error;
            }
        }
    }
}
