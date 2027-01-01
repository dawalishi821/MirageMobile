package cn.mirage.mobilehelper;

import android.media.MediaDataSource;
import android.os.SystemClock;

import cn.mirage.steam.WorkshopDownload;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Ranges become readable only after validation and the corresponding disk write. */
final class StreamingVideo {
    private static final long REQUEST_DEDUP_MS = 250L;
    private static final long REQUEST_RETRY_MS = 2_000L;
    private static final long READ_TIMEOUT_MS = 30_000L;

    final String key;
    private final File stageRoot;
    private final Map<File, Ranges> files = new HashMap<>();
    private File video;
    private String pendingVideoPath;
    private boolean parsed, finished, failed, videoReady;
    private WorkshopDownload.RangeRequester rangeRequester;
    private long lastRequestedPosition = -1L, lastRequestedMs;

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
        stageRoot = stage.getCanonicalFile();
    }

    static boolean isVideoFile(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".m4v") || lower.endsWith(".mkv");
    }

    synchronized void verified(File rawFile, long length, long offset, int bytes) {
        if (finished || (parsed && video == null && pendingVideoPath == null) || rawFile == null
                || bytes <= 0 || bytes > length || offset < 0 || offset > length - bytes) {
            return;
        }
        File file;
        try {
            file = rawFile.getCanonicalFile();
        } catch (IOException error) {
            return;
        }
        if (!file.toPath().startsWith(stageRoot.toPath())) {
            return;
        }
        if (parsed && !file.equals(video)) {
            if (pendingVideoPath == null || !file.getPath().equalsIgnoreCase(pendingVideoPath)) {
                return;
            }
            video = file;
            pendingVideoPath = null;
        }
        // The downloader normalizes the root project's filename only after final verification.
        boolean project = "project.json".equalsIgnoreCase(file.getName()) && stageRoot.equals(file.getParentFile());
        if (!project && !isVideoFile(file.getName())) {
            return;
        }
        var ranges = files.computeIfAbsent(file, f -> new Ranges(length));
        ranges.add(offset, offset + bytes);
        if (project && ranges.ready.getOrDefault(0L, 0L) == length) {
            parsed = true;
            try {
                if (length <= 1024 * 1024) {
                    var json = SceneJson.parseObject(Files.readAllBytes(file.toPath()));
                    String name = MirageSceneEntry.normalizeRelativePath(json.optString("file"), "");
                    if ("video".equalsIgnoreCase(json.optString("type")) && isVideoFile(name)) {
                        File expected = WorkshopDownload.resolve(stageRoot, name);
                        PackageIo.containedNoLinks(stageRoot, name, "");
                        // The project may arrive before the first video chunk. Bind to an actual
                        // verified file, and keep its ranges separate from any other spelling.
                        video = files.containsKey(expected) ? expected : files.keySet().stream()
                                .filter(f -> f.getPath().equalsIgnoreCase(expected.getPath())).findFirst().orElse(null);
                        if (video == null) {
                            pendingVideoPath = expected.getPath();
                        }
                    }
                }
            } catch (Exception ignored) {
                // Other projects are still downloaded normally.
            }
            files.keySet().removeIf(f -> !f.equals(video));
            if (video != null) {
                var videoRanges = files.get(video);
                if (videoRanges != null && videoRanges.ready.containsKey(0L)) {
                    videoReady = video.isFile();
                }
            }
        } else if (!videoReady && file.equals(video) && ranges.ready.containsKey(0L)) {
            videoReady = video.isFile();
        }
        notifyAll();
    }

    synchronized boolean available() {
        var ranges = files.get(video);
        return !finished && videoReady && ranges != null && ranges.ready.containsKey(0L);
    }

    synchronized void setRangeRequester(WorkshopDownload.RangeRequester requester) {
        if (finished) {
            return;
        }
        rangeRequester = requester;
        lastRequestedPosition = -1L;
        // A resumed download can expose a verified header before the queue is built.
        if (requester != null) {
            notifyAll();
        }
    }

    synchronized void finish(boolean success) {
        finished = true;
        rangeRequester = null;
        failed = !success;
        videoReady = false;
        var ranges = files.get(video);
        if (success && ranges != null) {
            ranges.add(0, ranges.length);
        }
        notifyAll();
    }

    interface Reader extends Closeable {
        long getSize();
        int readAt(long position, byte[] target, int offset, int size) throws IOException;
    }

    MediaDataSource open(Consumer<Boolean> buffering) throws IOException {
        Reader reader = openReader(buffering, SystemClock::elapsedRealtime);
        return new MediaDataSource() {
            @Override public long getSize() { return reader.getSize(); }
            @Override public int readAt(long position, byte[] target, int offset, int size) throws IOException {
                return reader.readAt(position, target, offset, size);
            }
            @Override public void close() throws IOException { reader.close(); }
        };
    }

    synchronized Reader openReader(Consumer<Boolean> buffering, LongSupplier nowMs) throws IOException {
        if (!available() || video == null || !video.isFile()) {
            throw new IOException(AppLocale.tr("预览已结束", "Preview ended"));
        }
        File openedVideo = video;
        var input = new RandomAccessFile(openedVideo, "r");
        var ranges = files.get(openedVideo);
        return new Reader() {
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
                long nextRequestMs = 0L;
                try {
                    long availableEnd;
                    long waitDeadlineMs = 0L;
                    while (true) {
                        boolean becameWaiting = false;
                        WorkshopDownload.RangeRequester requester = null;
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
                            long now = nowMs.getAsLong();
                            if (!waiting) {
                                waiting = true;
                                waiters++;
                                becameWaiting = true;
                                waitDeadlineMs = now + READ_TIMEOUT_MS;
                            }
                            long remainingMs = waitDeadlineMs - now;
                            if (remainingMs <= 0L) {
                                throw new IOException(AppLocale.tr("视频缓冲超时", "Video buffering timed out"));
                            }
                            // An earlier hint can be evicted by concurrent seeks. Retry without
                            // extending the read deadline or busy-looping on unrelated chunks.
                            if (now >= nextRequestMs && rangeRequester != null) {
                                nextRequestMs = now + REQUEST_RETRY_MS;
                                if (position != lastRequestedPosition || now - lastRequestedMs >= REQUEST_DEDUP_MS) {
                                    requester = rangeRequester;
                                    lastRequestedPosition = position;
                                    lastRequestedMs = now;
                                }
                            }
                            if (!becameWaiting && requester == null) {
                                long timeoutMs = rangeRequester == null
                                        ? remainingMs : Math.min(nextRequestMs - now, remainingMs);
                                try {
                                    StreamingVideo.this.wait(timeoutMs);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IOException(e);
                                }
                                continue;
                            }
                        }
                        // Never call into the queue under the stream lock or treat a hint as verified data.
                        if (requester != null) {
                            requester.request(openedVideo, position);
                        }
                        if (becameWaiting) {
                            syncBuffering();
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
                            if (closed || failed) {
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
