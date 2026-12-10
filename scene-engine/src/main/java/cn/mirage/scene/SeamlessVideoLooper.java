package cn.mirage.scene;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight {@link MediaExtractor} + {@link MediaCodec} -> {@link Surface} decoder loop that
 * prefers hardware decoding and automatically falls back to software {@link MediaCodec} decoders
 * (e.g. for 4K sources on 1080p-capped VPUs where platform {@code MediaPlayer} drops video).
 * Wraps back to sync frame 0 using monotonically increasing presentation timestamps without
 * flushing the codec, eliminating EOS loop hitches for looping video wallpapers.
 */
public final class SeamlessVideoLooper {
    public interface Listener {
        void onVideoSize(int displayWidth, int displayHeight, boolean hasAudioTrack);

        void onFallbackToMediaPlayer(String reason);

        default void onFirstFrame() {}

        default void onLoopWrapped() {}
    }

    private static final String TAG = "MirageScene";
    private static final long DEQUEUE_TIMEOUT_US = 10_000L;
    private static final long STOP_JOIN_TIMEOUT_MS = 1_200L;
    private static final long STALL_TIMEOUT_MS = 2_500L;
    private static final long SW_STALL_TIMEOUT_MS = 10_000L;
    private static final long MAX_CLOCK_DRIFT_NS = 500_000_000L;
    static final long REANCHOR_SENTINEL = Long.MIN_VALUE;
    private static final long DEFAULT_FRAME_DURATION_US = 33_333L;
    private static final long FPS_CAP_JITTER_NUM = 88L;
    private static final long FPS_CAP_JITTER_DEN = 100L;

    private final String sourcePath;
    private final long sourceOffset;
    private final long sourceLength;
    private final Surface decoderSurface;
    private final Listener listener;

    private final Object controlLock = new Object();
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean fallbackNotified = new AtomicBoolean(false);
    private final AtomicBoolean reanchorRequested = new AtomicBoolean(false);
    private final AtomicBoolean operatingRateUpdateRequested = new AtomicBoolean(false);
    private final AtomicLong pendingSeekUs = new AtomicLong(-1L);

    private volatile boolean paused;
    private volatile boolean looping = true;
    private volatile float playbackSpeed = VideoWallpaperState.DEFAULT_PLAYBACK_SPEED;
    private volatile int maxFps = 0;
    private volatile boolean firstFrameRendered = false;
    private volatile boolean usingSoftwareDecoder = false;
    private Thread workerThread;

    public SeamlessVideoLooper(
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

    public void start() {
        synchronized (controlLock) {
            if (stopped.get() || workerThread != null) {
                return;
            }
            workerThread = new Thread(this::runLoop, "MirageSeamlessVideo");
            workerThread.setDaemon(true);
            workerThread.start();
        }
    }

    public void setPaused(boolean paused) {
        synchronized (controlLock) {
            if (this.paused == paused) {
                return;
            }
            this.paused = paused;
            controlLock.notifyAll();
        }
    }

    public void setLooping(boolean looping) {
        synchronized (controlLock) {
            if (this.looping == looping) {
                return;
            }
            this.looping = looping;
            controlLock.notifyAll();
        }
    }

    public void seekToMs(long positionMs) {
        final long targetUs = Math.max(0L, positionMs) * 1_000L;
        pendingSeekUs.set(targetUs);
        synchronized (controlLock) {
            controlLock.notifyAll();
        }
    }

    public void setPlaybackSpeed(float speed) {
        final float clamped = VideoWallpaperState.clampPlaybackSpeed(speed);
        if (Float.compare(this.playbackSpeed, clamped) == 0) {
            return;
        }
        this.playbackSpeed = clamped;
        reanchorRequested.set(true);
        operatingRateUpdateRequested.set(true);
        synchronized (controlLock) {
            controlLock.notifyAll();
        }
    }

    public void setMaxFps(int fps) {
        this.maxFps = fps > 0 ? SceneConfig.clampFps(fps) : 0;
    }

    public boolean isUsingSoftwareDecoder() {
        return usingSoftwareDecoder;
    }

    static boolean shouldSkipRenderForFpsCap(long nowNs, long lastRenderedNs, int capFps) {
        if (capFps <= 0 || lastRenderedNs <= 0L) {
            return false;
        }
        final long minIntervalNs = 1_000_000_000L / capFps;
        final long elapsedNs = nowNs - lastRenderedNs;
        return elapsedNs >= 0L && elapsedNs < (minIntervalNs * FPS_CAP_JITTER_NUM) / FPS_CAP_JITTER_DEN;
    }

    public boolean stopAndRelease() {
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
            final float sourceFps = getFormatFloat(videoFormat, MediaFormat.KEY_FRAME_RATE, 30.0f);
            final long frameDurationUs = resolveFrameDurationUs(sourceFps);
            notifyVideoSize(videoFormat, initialW, initialH, initialRotation, hasAudioTrack);

            final OpenedDecoder opened = openVideoDecoder(
                    mime, initialW, initialH, videoFormat, decoderSurface, sourceFps, playbackSpeed);
            if (opened == null) {
                notifyFallback("unable to configure video decoder for " + mime + " " + initialW + "x" + initialH);
                return;
            }
            codec = opened.codec;
            final boolean operatingRateAccepted = opened.operatingRateAccepted;
            final boolean softwareDecoder = opened.software;
            usingSoftwareDecoder = softwareDecoder;
            final long stallTimeoutMs = softwareDecoder ? SW_STALL_TIMEOUT_MS : STALL_TIMEOUT_MS;
            operatingRateUpdateRequested.set(false);
            if (softwareDecoder) {
                Log.i(TAG, "SeamlessVideoLooper using software decoder " + opened.codecName
                        + " for " + mime + " " + initialW + "x" + initialH);
            }

            final MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
            long loopBasePtsUs = 0L;
            long maxSamplePtsUs = 0L;
            long inputFrames = 0L;
            long lastOutputMs = SystemClock.elapsedRealtime();
            long renderAnchorWallNs = 0L;
            long renderAnchorPtsUs = 0L;
            long lastRenderedWallNs = 0L;
            boolean eosHold = false;
            boolean firstFrameCallbackSent = false;

            while (!stopped.get()) {
                final long seekTargetUs = pendingSeekUs.getAndSet(-1L);
                if (seekTargetUs >= 0L) {
                    extractor.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    codec.flush();
                    loopBasePtsUs = 0L;
                    maxSamplePtsUs = 0L;
                    inputFrames = 0L;
                    renderAnchorWallNs = 0L;
                    lastRenderedWallNs = 0L;
                    eosHold = false;
                    firstFrameRendered = false;
                    lastOutputMs = SystemClock.elapsedRealtime();
                }
                if (operatingRateAccepted && operatingRateUpdateRequested.getAndSet(false)) {
                    updateOperatingRateBestEffort(codec, sourceFps, playbackSpeed);
                }
                if ((paused && firstFrameRendered) || eosHold) {
                    waitWhilePausedOrEnded(eosHold);
                    renderAnchorWallNs = 0L;
                    lastRenderedWallNs = 0L;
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
                            if (!looping) {
                                eosHold = true;
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, 0);
                                continue;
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
                            if (listener != null && !stopped.get()) {
                                listener.onLoopWrapped();
                            }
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
                        boolean shouldRender = !stopped.get() && (!paused || !firstFrameRendered);
                        final int capFps = maxFps;
                        if (shouldRender && firstFrameRendered && capFps > 0) {
                            final long renderNowNs = SystemClock.elapsedRealtimeNanos();
                            if (shouldSkipRenderForFpsCap(renderNowNs, lastRenderedWallNs, capFps)) {
                                shouldRender = false;
                            } else {
                                lastRenderedWallNs = renderNowNs;
                            }
                        } else if (shouldRender) {
                            lastRenderedWallNs = SystemClock.elapsedRealtimeNanos();
                        }
                        codec.releaseOutputBuffer(outIdx, shouldRender);
                        if (shouldRender) {
                            firstFrameRendered = true;
                            if (!firstFrameCallbackSent) {
                                firstFrameCallbackSent = true;
                                if (listener != null && !stopped.get()) {
                                    listener.onFirstFrame();
                                }
                            }
                        }
                        lastOutputMs = SystemClock.elapsedRealtime();
                    }
                } else if ((!paused || !firstFrameRendered)
                        && inputFrames >= 5L
                        && (SystemClock.elapsedRealtime() - lastOutputMs) > stallTimeoutMs) {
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

    private void waitWhilePausedOrEnded(boolean eosHold) {
        synchronized (controlLock) {
            while (!stopped.get()
                    && pendingSeekUs.get() < 0L
                    && ((paused && firstFrameRendered) || (eosHold && !looping))) {
                try {
                    controlLock.wait();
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
                final long waitMs = remNs / 1_000_000L;
                final int waitSubNs = (int) (remNs % 1_000_000L);
                try {
                    controlLock.wait(waitMs, waitSubNs);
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

    static int resolveOperatingRate(float sourceFps, float playbackSpeed) {
        if (!Float.isFinite(sourceFps) || sourceFps < 1.0f || sourceFps > 240.0f) {
            return -1;
        }
        final float safeSpeed = VideoWallpaperState.clampPlaybackSpeed(playbackSpeed);
        return Math.max(15, Math.min(120, Math.round(sourceFps * safeSpeed)));
    }

    private static void updateOperatingRateBestEffort(
            MediaCodec codec, float sourceFps, float playbackSpeed) {
        final int opRate = resolveOperatingRate(sourceFps, playbackSpeed);
        if (codec == null || opRate <= 0) {
            return;
        }
        try {
            final Bundle params = new Bundle();
            params.putInt(MediaFormat.KEY_OPERATING_RATE, opRate);
            codec.setParameters(params);
        } catch (RuntimeException ignored) {
            // Ignored: optional codec operating-rate hint.
        }
    }

    private static final class OpenedDecoder {
        final MediaCodec codec;
        final String codecName;
        final boolean software;
        final boolean operatingRateAccepted;

        OpenedDecoder(
                MediaCodec codec,
                String codecName,
                boolean software,
                boolean operatingRateAccepted) {
            this.codec = codec;
            this.codecName = codecName;
            this.software = software;
            this.operatingRateAccepted = operatingRateAccepted;
        }
    }

    private static void clearOptionalFormatKeys(MediaFormat format) {
        if (format.containsKey(MediaFormat.KEY_OPERATING_RATE)) {
            format.removeKey(MediaFormat.KEY_OPERATING_RATE);
        }
        if (format.containsKey(MediaFormat.KEY_PRIORITY)) {
            format.removeKey(MediaFormat.KEY_PRIORITY);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && format.containsKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST)) {
            format.removeKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST);
        }
    }

    private static OpenedDecoder tryOpenSingleDecoder(
            MediaCodec codec,
            String mime,
            MediaFormat videoFormat,
            Surface surface,
            float sourceFps,
            float playbackSpeed) {
        final String codecName = codec.getName();
        final boolean software = Mp4BakeEncoder.isSoftwareCodec(codecName);
        clearOptionalFormatKeys(videoFormat);
        if (software) {
            try {
                codec.configure(videoFormat, surface, null, 0);
                codec.start();
                return new OpenedDecoder(codec, codecName, true, false);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        try {
            final boolean opRateOk = configureDecoderWithOptionalSdrToneMap(
                    codec, mime, videoFormat, surface, sourceFps, playbackSpeed);
            codec.start();
            return new OpenedDecoder(codec, codecName, false, opRateOk);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static OpenedDecoder openVideoDecoder(
            String mime,
            int codedW,
            int codedH,
            MediaFormat videoFormat,
            Surface surface,
            float sourceFps,
            float playbackSpeed) {
        final List<VideoWallpaperBaker.DecoderCandidate> candidates =
                VideoWallpaperBaker.findOrderedDecoderCandidates(mime, codedW, codedH);
        for (VideoWallpaperBaker.DecoderCandidate candidate : candidates) {
            MediaCodec codec = null;
            try {
                codec = MediaCodec.createByCodecName(candidate.name);
                final OpenedDecoder opened = tryOpenSingleDecoder(
                        codec, mime, videoFormat, surface, sourceFps, playbackSpeed);
                if (opened != null) {
                    return opened;
                }
            } catch (IOException | RuntimeException ignored) {
                // Continue to next hardware/software decoder candidate.
            }
            if (codec != null) {
                try {
                    codec.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
        }
        MediaCodec fallback = null;
        try {
            fallback = MediaCodec.createDecoderByType(mime);
            final OpenedDecoder opened = tryOpenSingleDecoder(
                    fallback, mime, videoFormat, surface, sourceFps, playbackSpeed);
            if (opened != null) {
                return opened;
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall through to null.
        }
        if (fallback != null) {
            try {
                fallback.release();
            } catch (RuntimeException ignored) {
                // Best-effort cleanup.
            }
        }
        return null;
    }

    private static boolean configureDecoderWithOptionalSdrToneMap(
            MediaCodec codec,
            String mime,
            MediaFormat videoFormat,
            Surface surface,
            float sourceFps,
            float playbackSpeed) {
        // Hint background/best-effort priority and exact operating rate so VPU does not
        // boost to max clock or starve foreground video apps. Fall back cleanly if rejected.
        videoFormat.setInteger(MediaFormat.KEY_PRIORITY, 1);
        final int opRate = resolveOperatingRate(sourceFps, playbackSpeed);
        final boolean hasOperatingRate = opRate > 0;
        if (hasOperatingRate) {
            videoFormat.setInteger(MediaFormat.KEY_OPERATING_RATE, opRate);
        }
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
                    return hasOperatingRate;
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
        try {
            codec.configure(videoFormat, surface, null, 0);
            return hasOperatingRate;
        } catch (RuntimeException e) {
            try {
                codec.reset();
            } catch (RuntimeException ignoredReset) {
                // Best-effort reset before stripping optional power hints.
            }
            videoFormat.removeKey(MediaFormat.KEY_OPERATING_RATE);
            videoFormat.removeKey(MediaFormat.KEY_PRIORITY);
            codec.configure(videoFormat, surface, null, 0);
            return false;
        }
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
