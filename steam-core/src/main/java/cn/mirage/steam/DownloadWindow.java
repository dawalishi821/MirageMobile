package cn.mirage.steam;

import java.util.concurrent.TimeUnit;

/** Per-download concurrency controller. Samples include retries, decoding and disk writes. */
final class DownloadWindow {
    private static final long MIB = 1024L * 1024;
    private static final long SAMPLE_NS = TimeUnit.SECONDS.toNanos(1);
    private static final long BACKOFF_NS = TimeUnit.SECONDS.toNanos(5);
    private final int maximum;
    private final long perWorker;
    private final long reserve;
    private volatile int limit;
    private long sampleStart;
    private long sampleBytes;
    private int samples;
    private double beforeIncrease;
    private long nextIncrease;

    DownloadWindow(int workers, int largestChunk, long maxHeap, long headroom, long now) {
        // Budget for the response body, compressed input and decoded output per worker.
        long chunkBytes = Math.max(2 * MIB, largestChunk);
        perWorker = chunkBytes * 3L;
        reserve = Math.min(24 * MIB, maxHeap / 6);
        int memoryLimit = (int) Math.min(6L, maxHeap / 4 / chunkBytes);
        maximum = Math.min(workers, Math.max(1, memoryLimit));
        int initial = maxHeap >= 192 * MIB ? 3 : 2;
        limit = Math.min(initial, heapLimit(headroom));
        sampleStart = now;
        nextIncrease = now;
    }

    int maximum() { return maximum; }
    int limit() { return limit; }

    private int heapLimit(long headroom) {
        return (int) Math.min(maximum, Math.max(1L, (headroom - reserve) / perWorker));
    }

    synchronized void backOff(long now) {
        // Undo any pending probe, including the first step from one worker to two.
        if (beforeIncrease > 0 || limit > 2) {
            limit--;
        }
        deferIncrease(now);
    }

    private void deferIncrease(long now) {
        beforeIncrease = 0;
        nextIncrease = now + BACKOFF_NS;
        reset(now);
    }

    /** Returns true when an extra worker can be woken. Only keep a step that improved goodput. */
    synchronized boolean completed(int bytes, long now, long headroom) {
        if (maximum <= 1) {
            return false;
        }
        int affordable = heapLimit(headroom);
        if (limit > affordable || headroom < reserve + perWorker) {
            limit = affordable;
            deferIncrease(now);
            return false;
        }
        sampleBytes += bytes;
        samples++;
        long duration = now - sampleStart;
        if (duration < SAMPLE_NS || samples < limit * 2) {
            return false;
        }
        double rate = (double) sampleBytes / duration;
        reset(now);
        if (beforeIncrease > 0 && rate < beforeIncrease * 1.05) {
            backOff(now);
            return false;
        }
        beforeIncrease = 0;
        if (limit < affordable && now - nextIncrease >= 0 && rate > 0) {
            beforeIncrease = rate;
            limit++;
            return true;
        }
        return false;
    }

    private void reset(long now) {
        sampleStart = now;
        samples = 0;
        sampleBytes = 0;
    }
}
