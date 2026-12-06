package cn.mirage.mobilehelper;

import android.media.MediaDataSource;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Ranges become readable only after validation and the corresponding disk write. */
final class StreamingVideo {
    final String key;
    private final File project;
    private final Map<File, Ranges> files = new HashMap<>();
    private File video;
    private boolean parsed, finished, failed, videoReady;
    private static final class Ranges {
        final long length;
        final TreeMap<Long, Long> ready = new TreeMap<>();
        Ranges(long length) { this.length = length; }
        void add(long start, long end) {
            var lower = ready.floorEntry(start);
            if (lower != null && lower.getValue() >= start) {
                start = lower.getKey();
                end = Math.max(lower.getValue(), end);
            }
            var next = ready.ceilingEntry(start);
            while (next != null && next.getKey() <= end) {
                end = Math.max(end, next.getValue());
                ready.remove(next.getKey());
                next = ready.ceilingEntry(start);
            }
            ready.put(start, end);
        }
    }
    StreamingVideo(String key, File stage) throws IOException {
        this.key = key;
        project = new File(stage.getCanonicalFile(), "project.json");
    }
    static boolean isVideoFile(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".m4v") || lower.endsWith(".mkv");
    }
    synchronized void verified(File rawFile, long length, long offset, int bytes) {
        if (finished || rawFile == null || bytes <= 0 || bytes > length || offset < 0 || offset > length - bytes) {
            return;
        }
        File file;
        try { file = rawFile.getCanonicalFile(); }
        catch (IOException error) { return; }
        if (parsed && !file.equals(video)) {
            return;
        }
        if (!file.equals(project) && !isVideoFile(file.getName())) {
            return;
        }
        var ranges = files.computeIfAbsent(file, f -> new Ranges(length));
        ranges.add(offset, offset + bytes);
        if (file.equals(project) && ranges.ready.getOrDefault(0L, 0L) == length) {
            parsed = true;
            try {
                if (length <= 1024 * 1024) {
                    var json = SceneJson.parseObject(Files.readAllBytes(file.toPath()));
                    String name = json.optString("file");
                    if ("video".equalsIgnoreCase(json.optString("type")) && isVideoFile(name)) {
                        video = cn.mirage.steam.WorkshopDownload.resolve(project.getParentFile(), name);
                    }
                }
            } catch (Exception ignored) { /* Other projects are still downloaded normally. */ }
            files.keySet().removeIf(f -> !f.equals(video));
            if (video != null) {
                var videoRanges = files.get(video);
                if (videoRanges != null && videoRanges.ready.containsKey(0L)) {
                    videoReady = video.isFile();
                }
            }
        } else if (video != null && file.equals(video) && ranges.ready.containsKey(0L)) {
            videoReady = video.isFile();
        }
        notifyAll();
    }
    synchronized boolean available() {
        var ranges = files.get(video);
        return !finished && videoReady && ranges != null && ranges.ready.containsKey(0L);
    }
    synchronized void finish(boolean success) {
        finished = true;
        failed = !success;
        videoReady = false;
        var ranges = files.get(video);
        if (success && ranges != null) {
            ranges.add(0, ranges.length);
        }
        notifyAll();
    }
    synchronized MediaDataSource open(java.util.function.Consumer<Boolean> buffering) throws IOException {
        if (!available() || video == null || !video.isFile()) {
            throw new IOException(AppLocale.tr("预览已结束", "Preview ended"));
        }
        var input = new RandomAccessFile(video, "r");
        var ranges = files.get(video);
        return new MediaDataSource() {
            private final Object ioLock = new Object();
            private final Object bufferingLock = new Object();
            private boolean closed;
            private int waiters;

            private void syncBuffering() {
                synchronized (bufferingLock) {
                    boolean waiting;
                    synchronized (StreamingVideo.this) {
                        waiting = waiters > 0 && !closed && !failed && !finished;
                    }
                    buffering.accept(waiting);
                }
            }

            @Override public long getSize() { return ranges.length; }
            @Override public int readAt(long position, byte[] target, int offset, int size) throws IOException {
                if (target == null || position < 0 || offset < 0 || size < 0
                        || offset > target.length || size > target.length - offset) {
                    throw new IOException(AppLocale.tr("无效的视频读取范围", "Invalid video read range"));
                }
                if (size == 0) {
                    return 0;
                }
                boolean waiting = false;
                try {
                    long availableEnd;
                    long waitDeadlineMs = 0L;
                    while (true) {
                        boolean becameWaiting = false;
                        synchronized (StreamingVideo.this) {
                            if (closed || failed) {
                                throw new IOException(AppLocale.tr("下载或预览已停止", "Download or preview stopped"));
                            }
                            if (position >= ranges.length) {
                                return -1;
                            }
                            var span = ranges.ready.floorEntry(position);
                            if (span != null && position < span.getValue()) {
                                availableEnd = span.getValue();
                                break;
                            }
                            if (finished) {
                                throw new IOException(AppLocale.tr("下载或预览已停止", "Download or preview stopped"));
                            }
                            if (!waiting) {
                                waiting = true;
                                waiters++;
                                becameWaiting = true;
                            }
                        }
                        if (becameWaiting) {
                            syncBuffering();
                        }
                        synchronized (StreamingVideo.this) {
                            if (closed || failed) {
                                throw new IOException(AppLocale.tr("下载或预览已停止", "Download or preview stopped"));
                            }
                            if (position >= ranges.length) {
                                return -1;
                            }
                            var span = ranges.ready.floorEntry(position);
                            if (span != null && position < span.getValue()) {
                                availableEnd = span.getValue();
                                break;
                            }
                            if (finished) {
                                throw new IOException(AppLocale.tr("下载或预览已停止", "Download or preview stopped"));
                            }
                            long nowMs = android.os.SystemClock.elapsedRealtime();
                            if (waitDeadlineMs == 0L) {
                                waitDeadlineMs = nowMs + 30_000L;
                            }
                            long remainingMs = waitDeadlineMs - nowMs;
                            if (remainingMs <= 0L) {
                                throw new IOException(AppLocale.tr("视频缓冲超时", "Video buffering timed out"));
                            }
                            try { StreamingVideo.this.wait(Math.min(15_000L, remainingMs)); }
                            catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IOException(e);
                            }
                        }
                    }
                    if (waiting) {
                        waiting = false;
                        synchronized (StreamingVideo.this) { waiters--; }
                        syncBuffering();
                    }
                    int count = (int) Math.min(size, availableEnd - position);
                    synchronized (ioLock) {
                        synchronized (StreamingVideo.this) {
                            if (closed) {
                                throw new IOException(AppLocale.tr("下载或预览已停止", "Download or preview stopped"));
                            }
                        }
                        input.seek(position);
                        input.readFully(target, offset, count);
                    }
                    return count;
                } finally {
                    if (waiting) {
                        synchronized (StreamingVideo.this) { waiters--; }
                        syncBuffering();
                    }
                }
            }
            @Override public void close() throws IOException {
                synchronized (StreamingVideo.this) {
                    closed = true;
                    StreamingVideo.this.notifyAll();
                }
                syncBuffering();
                synchronized (ioLock) {
                    input.close();
                }
            }
        };
    }
}
