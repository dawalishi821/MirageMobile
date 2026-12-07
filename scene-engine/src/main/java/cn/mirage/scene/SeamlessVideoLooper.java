package cn.mirage.scene;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight hardware {@link MediaExtractor} + {@link MediaCodec} -> {@link Surface} decoder loop
 * that wraps back to sync frame 0 using monotonically increasing presentation timestamps without
 * flushing the codec, eliminating EOS loop hitches for muted looping video wallpapers.
 */
final class SeamlessVideoLooper {
    interface Listener {
        void onVideoSize(int displayWidth, int displayHeight, boolean hasAudioTrack);

        void onFallbackToMediaPlayer(String reason);
    }

    private static final String TAG = "MirageScene";
    private static final long DEQUEUE_TIMEOUT_US = 10_000L;
    private static final long PAUSED_WAIT_MS = 250L;
    private static final long STOP_JOIN_TIMEOUT_MS = 800L;
    private static final long STALL_TIMEOUT_MS = 2500L;
    private static final long MAX_CLOCK_DRIFT_NS = 500_000_000L;
    static final long REANCHOR_SENTINEL = Long.MIN_VALUE;
    private static final long MAX_SLEEP_CHUNK_MS = 20L;
    private static final long DEFAULT_FRAME_DURATION_US = 33_333L;

    private final String sourcePath;
    private final long sourceOffset;
    private final long sourceLength;
    private final Surface decoderSurface;
    private final Listener listener;

    private final Object controlLock = new Object();
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean fallbackNotified = new AtomicBoolean(false);
    private final AtomicBoolean reanchorRequested = new AtomicBoolean(false);

    private volatile boolean paused;
    private volatile float playbackSpeed = VideoWallpaperState.DEFAULT_PLAYBACK_SPEED;
    private volatile boolean firstFrameRendered = false;
    private Thread workerThread;

    SeamlessVideoLooper(
            String sourcePath,
            long sourceOffset,
            long sourceLength,
            Surface decoderSurface,
            boolean initiallyPaused,
            Listener listener) {
        this.sourcePath = sourcePath != null ? sourcePath : "";
        this.sourceOffset = Math.max(0L, sourceOffset);
        this.sourceLength = Math.max(0L, sourceLength);
        this.decoderSurface = decoderSurface;
        this.paused = initiallyPaused;
        this.listener = listener;
    }

    void start() {
        synchronized (controlLock) {
            if (stopped.get() || workerThread != null) {
                return;
            }
            workerThread = new Thread(this::runLoop, "MirageSeamlessVideo");
            workerThread.setDaemon(true);
            workerThread.start();
        }
    }

    void setPaused(boolean paused) {
        synchronized (controlLock) {
            if (this.paused == paused) {
                return;
            }
            this.paused = paused;
            controlLock.notifyAll();
        }
    }

    void setPlaybackSpeed(float speed) {
        final float clamped = VideoWallpaperState.clampPlaybackSpeed(speed);
        if (Float.compare(this.playbackSpeed, clamped) == 0) {
            return;
        }
        this.playbackSpeed = clamped;
        reanchorRequested.set(true);
        synchronized (controlLock) {
            controlLock.notifyAll();
        }
    }

    boolean stopAndRelease() {
        final Thread toJoin;
        synchronized (controlLock) {
            stopped.set(true);
            controlLock.notifyAll();
            toJoin = workerThread;
        }
        if (toJoin != null && toJoin != Thread.currentThread()) {
            toJoin.interrupt();
            try {
                toJoin.join(STOP_JOIN_TIMEOUT_MS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return !toJoin.isAlive();
        }
        return true;
    }

    static int[] resolveDisplayDimensions(
            int codedWidth,
            int codedHeight,
            int cropLeft,
            int cropRight,
            int cropTop,
            int cropBottom,
            int rotationDegrees) {
        int width = (cropLeft >= 0 && cropRight >= cropLeft
                && (codedWidth <= 0 || cropRight < codedWidth))
                ? (cropRight - cropLeft + 1)
                : codedWidth;
        int height = (cropTop >= 0 && cropBottom >= cropTop
                && (codedHeight <= 0 || cropBottom < codedHeight))
                ? (cropBottom - cropTop + 1)
                : codedHeight;
        if (width <= 0) {
            width = Math.max(0, codedWidth);
        }
        if (height <= 0) {
            height = Math.max(0, codedHeight);
        }
        final int normRot = ((rotationDegrees % 360) + 360) % 360;
        if (normRot == 90 || normRot == 270) {
            return new int[]{height, width};
        }
        return new int[]{width, height};
    }

    static long computeWrapBasePtsUs(
            long currentBasePtsUs, long lastSamplePtsUs, long frameDurationUs) {
        final long safeBase = Math.max(0L, currentBasePtsUs);
        final long safeSample = Math.max(0L, lastSamplePtsUs);
        final long safeStep = Math.max(1000L, frameDurationUs);
        return safeBase + safeSample + safeStep;
    }

    static long resolveFrameDurationUs(float frameRate) {
        if (!Float.isFinite(frameRate) || frameRate < 1.0f || frameRate > 240.0f) {
            return DEFAULT_FRAME_DURATION_US;
        }
        return Math.max(1000L, Math.round(1_000_000.0 / frameRate));
    }

    static int mapSampleFlagsToCodecFlags(int sampleFlags) {
        if ((sampleFlags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
            return -1;
        }
        return (sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                ? MediaCodec.BUFFER_FLAG_KEY_FRAME
                : 0;
    }

    static long computePacingWaitNs(
            long anchorWallNs, long anchorPtsUs, long framePtsUs, long nowNs) {
        return computePacingWaitNs(
                anchorWallNs,
                anchorPtsUs,
                framePtsUs,
                nowNs,
                VideoWallpaperState.DEFAULT_PLAYBACK_SPEED);
    }

    static long computePacingWaitNs(
            long anchorWallNs,
            long anchorPtsUs,
            long framePtsUs,
            long nowNs,
            float playbackSpeed) {
        if (anchorWallNs <= 0L) {
            return REANCHOR_SENTINEL;
        }
        final long elapsedPtsUs = framePtsUs - anchorPtsUs;
        if (elapsedPtsUs < 0L) {
            return REANCHOR_SENTINEL;
        }
        final float safeSpeed = VideoWallpaperState.clampPlaybackSpeed(playbackSpeed);
        final long scaledElapsedNs = Math.round(((double) elapsedPtsUs * 1000.0) / safeSpeed);
        final long targetWallNs = anchorWallNs + scaledElapsedNs;
        final long waitNs = targetWallNs - nowNs;
        if (waitNs > MAX_CLOCK_DRIFT_NS || waitNs < -MAX_CLOCK_DRIFT_NS) {
            return REANCHOR_SENTINEL;
        }
        return Math.max(0L, waitNs);
    }

    private void runLoop() {
        if (sourcePath.isEmpty() || decoderSurface == null || !decoderSurface.isValid()) {
            notifyFallback("invalid seamless source or surface");
            return;
        }

        MediaExtractor extractor = null;
        MediaCodec codec = null;
        try {
            extractor = new MediaExtractor();
            try (FileInputStream in = new FileInputStream(sourcePath)) {
                if (sourceLength > 0L) {
                    extractor.setDataSource(in.getFD(), sourceOffset, sourceLength);
                } else if (sourceOffset > 0L) {
                    final long remaining = in.getChannel().size() - sourceOffset;
                    if (remaining <= 0L) {
                        notifyFallback("video source offset out of range");
                        return;
                    }
                    extractor.setDataSource(in.getFD(), sourceOffset, remaining);
                } else {
                    extractor.setDataSource(in.getFD());
                }
            }

            int videoTrack = -1;
            boolean hasAudioTrack = false;
            MediaFormat videoFormat = null;
            final int trackCount = extractor.getTrackCount();
            for (int i = 0; i < trackCount; i++) {
                final MediaFormat fmt = extractor.getTrackFormat(i);
                final String mime = fmt != null ? fmt.getString(MediaFormat.KEY_MIME) : null;
                if (mime == null) {
                    continue;
                }
                if (videoTrack < 0 && mime.startsWith("video/")) {
                    videoTrack = i;
                    videoFormat = fmt;
                } else if (mime.startsWith("audio/")) {
                    hasAudioTrack = true;
                }
            }
            if (videoTrack < 0 || videoFormat == null) {
                notifyFallback("no video track");
                return;
            }
            final String mime = videoFormat.getString(MediaFormat.KEY_MIME);
            if (mime == null || mime.isEmpty()) {
                notifyFallback("missing video mime");
                return;
            }

            extractor.selectTrack(videoTrack);
            final int initialRotation = getFormatInt(videoFormat, MediaFormat.KEY_ROTATION, 0);
            final int initialW = getFormatInt(videoFormat, MediaFormat.KEY_WIDTH, 0);
            final int initialH = getFormatInt(videoFormat, MediaFormat.KEY_HEIGHT, 0);
            final long frameDurationUs =
                    resolveFrameDurationUs(getFormatFloat(videoFormat, MediaFormat.KEY_FRAME_RATE, 30.0f));
            notifyVideoSize(videoFormat, initialW, initialH, initialRotation, hasAudioTrack);

            codec = MediaCodec.createDecoderByType(mime);
            configureDecoderWithOptionalSdrToneMap(codec, mime, videoFormat, decoderSurface);
            codec.start();

            final MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
            long loopBasePtsUs = 0L;
            long maxSamplePtsUs = 0L;
            long inputFrames = 0L;
            long lastOutputMs = SystemClock.elapsedRealtime();
            long renderAnchorWallNs = 0L;
            long renderAnchorPtsUs = 0L;

            while (!stopped.get()) {
                if (paused && firstFrameRendered) {
                    waitWhilePaused();
                    renderAnchorWallNs = 0L;
                    lastOutputMs = SystemClock.elapsedRealtime();
                    continue;
                }

                final int inIdx = codec.dequeueInputBuffer(0L);
                if (inIdx >= 0) {
                    final ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                    if (inBuf == null) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0L, 0);
                    } else {
                        inBuf.clear();
                        int sampleSize = extractor.readSampleData(inBuf, 0);
                        if (sampleSize < 0) {
                            if (inputFrames == 0L) {
                                notifyFallback("empty video track");
                                return;
                            }
                            extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                            inBuf.clear();
                            sampleSize = extractor.readSampleData(inBuf, 0);
                            if (sampleSize < 0
                                    || (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) == 0) {
                                notifyFallback("non-sync loop start");
                                return;
                            }
                            loopBasePtsUs = computeWrapBasePtsUs(
                                    loopBasePtsUs, maxSamplePtsUs, frameDurationUs);
                            maxSamplePtsUs = 0L;
                        }
                        final int codecFlags = mapSampleFlagsToCodecFlags(extractor.getSampleFlags());
                        if (codecFlags < 0) {
                            notifyFallback("encrypted video stream");
                            return;
                        }
                        final long sampleTimeUs = Math.max(0L, extractor.getSampleTime());
                        maxSamplePtsUs = Math.max(maxSamplePtsUs, sampleTimeUs);
                        final long ptsUs = loopBasePtsUs + sampleTimeUs;
                        codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, codecFlags);
                        extractor.advance();
                        inputFrames++;
                    }
                }

                final int outIdx = codec.dequeueOutputBuffer(outInfo, DEQUEUE_TIMEOUT_US);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    final MediaFormat outFmt = codec.getOutputFormat();
                    final int rot = getFormatInt(outFmt, MediaFormat.KEY_ROTATION, initialRotation);
                    notifyVideoSize(outFmt, initialW, initialH, rot, hasAudioTrack);
                } else if (outIdx >= 0) {
                    if ((outInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        codec.releaseOutputBuffer(outIdx, false);
                    } else {
                        if (reanchorRequested.getAndSet(false)) {
                            renderAnchorWallNs = 0L;
                        }
                        if (!paused && firstFrameRendered) {
                            final long nowNs = SystemClock.elapsedRealtimeNanos();
                            final long waitNs = computePacingWaitNs(
                                    renderAnchorWallNs,
                                    renderAnchorPtsUs,
                                    outInfo.presentationTimeUs,
                                    nowNs,
                                    playbackSpeed);
                            if (waitNs == REANCHOR_SENTINEL) {
                                renderAnchorWallNs = nowNs;
                                renderAnchorPtsUs = outInfo.presentationTimeUs;
                            } else if (waitNs > 1_000_000L) {
                                sleepPacingNs(waitNs);
                            }
                        } else if (paused) {
                            renderAnchorWallNs = 0L;
                        }
                        final boolean shouldRender = !stopped.get() && (!paused || !firstFrameRendered);
                        codec.releaseOutputBuffer(outIdx, shouldRender);
                        if (shouldRender) {
                            firstFrameRendered = true;
                        }
                        lastOutputMs = SystemClock.elapsedRealtime();
                    }
                } else if ((!paused || !firstFrameRendered)
                        && inputFrames >= 5L
                        && (SystemClock.elapsedRealtime() - lastOutputMs) > STALL_TIMEOUT_MS) {
                    notifyFallback("seamless decoder stalled");
                    return;
                }
            }
        } catch (IOException | RuntimeException e) {
            if (!stopped.get()) {
                Log.w(TAG, "SeamlessVideoLooper fallback: " + e.getMessage());
                notifyFallback(e.getMessage() != null ? e.getMessage() : "seamless decoder failed");
            }
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
                try {
                    codec.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (extractor != null) {
                try {
                    extractor.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }
    }

    private void waitWhilePaused() {
        synchronized (controlLock) {
            while (paused && !stopped.get()) {
                try {
                    controlLock.wait(PAUSED_WAIT_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void sleepPacingNs(long totalWaitNs) {
        final long deadlineNs = SystemClock.elapsedRealtimeNanos() + totalWaitNs;
        synchronized (controlLock) {
            while (!stopped.get() && !paused && !reanchorRequested.get()) {
                final long remNs = deadlineNs - SystemClock.elapsedRealtimeNanos();
                if (remNs <= 500_000L) {
                    break;
                }
                final long chunkMs = Math.min(MAX_SLEEP_CHUNK_MS, Math.max(1L, remNs / 1_000_000L));
                try {
                    controlLock.wait(chunkMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void notifyVideoSize(
            MediaFormat fmt,
            int fallbackWidth,
            int fallbackHeight,
            int rotationDegrees,
            boolean hasAudioTrack) {
        final int codedW = getFormatInt(fmt, MediaFormat.KEY_WIDTH, fallbackWidth);
        final int codedH = getFormatInt(fmt, MediaFormat.KEY_HEIGHT, fallbackHeight);
        final int cropLeft = getFormatInt(fmt, "crop-left", -1);
        final int cropRight = getFormatInt(fmt, "crop-right", -1);
        final int cropTop = getFormatInt(fmt, "crop-top", -1);
        final int cropBottom = getFormatInt(fmt, "crop-bottom", -1);
        final int[] dims = resolveDisplayDimensions(
                codedW, codedH, cropLeft, cropRight, cropTop, cropBottom, rotationDegrees);
        if (dims[0] > 0 && dims[1] > 0 && listener != null && !stopped.get()) {
            listener.onVideoSize(dims[0], dims[1], hasAudioTrack);
        }
    }

    private void notifyFallback(String reason) {
        if (!stopped.get() && fallbackNotified.compareAndSet(false, true) && listener != null) {
            listener.onFallbackToMediaPlayer(reason);
        }
    }

    private static void configureDecoderWithOptionalSdrToneMap(
            MediaCodec codec, String mime, MediaFormat videoFormat, Surface surface) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            final int colorStd = getFormatInt(videoFormat, MediaFormat.KEY_COLOR_STANDARD, 0);
            final int colorTrans = getFormatInt(videoFormat, MediaFormat.KEY_COLOR_TRANSFER, 0);
            final int profile = getFormatInt(videoFormat, MediaFormat.KEY_PROFILE, 0);
            if (VideoBakeProbe.classifyToneMapMode(colorStd, colorTrans, mime, profile)
                    != VideoBakeProbe.TONE_MAP_NONE) {
                videoFormat.setInteger(
                        MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                try {
                    codec.configure(videoFormat, surface, null, 0);
                    return;
                } catch (RuntimeException ignored) {
                    try {
                        codec.reset();
                    } catch (RuntimeException ignoredReset) {
                        // Best-effort reset before standard configure fallback.
                    }
                    videoFormat.removeKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST);
                }
            }
        }
        codec.configure(videoFormat, surface, null, 0);
    }

    private static int getFormatInt(MediaFormat fmt, String key, int fallback) {
        if (fmt == null || key == null || !fmt.containsKey(key)) {
            return fallback;
        }
        try {
            return fmt.getInteger(key);
        } catch (RuntimeException e) {
            try {
                return Math.round(fmt.getFloat(key));
            } catch (RuntimeException ignored) {
                return fallback;
            }
        }
    }

    private static float getFormatFloat(MediaFormat fmt, String key, float fallback) {
        if (fmt == null || key == null || !fmt.containsKey(key)) {
            return fallback;
        }
        try {
            return fmt.getFloat(key);
        } catch (RuntimeException e) {
            try {
                return (float) fmt.getInteger(key);
            } catch (RuntimeException ignored) {
                return fallback;
            }
        }
    }
}
