package cn.mirage.scene;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * High-throughput hardware zero-copy offline video wallpaper baker: decodes a source video
 * (including embedded {@code .mpkg} byte ranges) via a hardware {@link MediaCodec} decoder boosted
 * with {@code KEY_OPERATING_RATE}, overlaps input feeding / encoder draining / batched audio
 * pumping with asynchronous {@link SurfaceTexture} delivery, applies {@link VideoViewportMath}
 * framing and two-tier HDR-to-SDR tone-mapping, and encodes a standard BT.709 SDR H.264/HEVC + AAC MP4.
 */
final class VideoWallpaperBaker {
    private static final String TAG = "MirageScene.VideoBake";
    private static final String MIME_HEVC = "video/hevc";
    private static final int OUTPUT_AUDIO_SAMPLE_RATE = 48_000;
    private static final int OUTPUT_AUDIO_CHANNELS = 2;
    private static final long IDLE_DEQUEUE_TIMEOUT_US = 1_500L;
    private static final long FEEDER_DEQUEUE_TIMEOUT_US = 5_000L;
    private static final long FEEDER_JOIN_TIMEOUT_MS = 3_000L;
    private static final long AUDIO_DRAIN_TIMEOUT_US = 5_000L;
    private static final long FRAME_WAIT_TIMEOUT_MS = 2_500L;
    private static final long SW_FRAME_WAIT_TIMEOUT_MS = 6_000L;
    private static final long STALL_TIMEOUT_MS = 20_000L;
    private static final long SW_STALL_TIMEOUT_MS = 45_000L;
    private static final long AUDIO_LEAD_US = 600_000L;
    private static final long AUDIO_REFILL_TRIGGER_US = 250_000L;
    private static final int PASSTHROUGH_MIN_BUF = 64 * 1024;
    private static final int PASSTHROUGH_MAX_BUF = 1024 * 1024;
    private static final int REMUX_INIT_BUF = 512 * 1024;
    private static final int REMUX_MAX_BUF = 4 * 1024 * 1024;
    private static final long REMUX_REBASE_THRESHOLD_US = 500_000L;
    private static final long REMUX_BFRAME_HEADROOM_US = 200_000L;

    private enum RemuxOutcome {
        SUCCESS,
        CANCELLED,
        FALLBACK
    }

    private static final class EncryptedStreamException extends IOException {
        EncryptedStreamException(String message) {
            super(message);
        }
    }

    private VideoWallpaperBaker() {
    }

    static boolean bake(
            Context context,
            WallpaperBakeConfig config,
            File videoOut,
            File previewOut,
            AtomicBoolean cancelled,
            SceneWallpaperBaker.ProgressCallback callback) throws IOException {
        if (config == null || !config.isValid()) {
            throw new IOException(SceneLocale.tr("无效的视频烘焙配置", "Invalid video bake configuration"));
        }
        final File sourceFile = new File(config.getSourcePath());
        if (!sourceFile.isFile() || sourceFile.length() <= 0L) {
            throw new IOException(SceneLocale.tr("找不到源视频文件", "Source video file not found"));
        }
        if (cancelled.get()) {
            return false;
        }

        final long wallStartMs = SystemClock.elapsedRealtime();
        final int prevThreadPriority = Process.getThreadPriority(Process.myTid());
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
        } catch (RuntimeException ignored) {
            // Best-effort thread priority boost.
        }

        if (callback != null) {
            callback.onProgress(
                    WallpaperBakeState.STATE_PREPARING,
                    0,
                    100,
                    SceneLocale.tr("正在分析视频参数…", "Analyzing source video…"));
        }

        MediaExtractor videoExtractor = null;
        MediaExtractor audioExtractor = null;
        MediaCodec videoDecoder = null;
        Thread feederThread = null;
        final AtomicBoolean stopFeeding = new AtomicBoolean(false);
        SurfaceTexture surfaceTexture = null;
        Surface decoderSurface = null;
        HandlerThread stThread = null;
        Mp4BakeEncoder encoder = null;
        AudioPump audioPump = null;

        try {
            videoExtractor = new MediaExtractor();
            VideoBakeProbe.setExtractorDataSource(
                    videoExtractor, sourceFile, config.getSourceOffset(), config.getSourceLength());

            int videoTrackIdx = -1;
            MediaFormat videoFormat = null;
            int audioTrackIdx = -1;
            MediaFormat audioFormat = null;
            final int trackCount = videoExtractor.getTrackCount();
            for (int i = 0; i < trackCount; i++) {
                final MediaFormat fmt = videoExtractor.getTrackFormat(i);
                final String mime = fmt != null ? fmt.getString(MediaFormat.KEY_MIME) : null;
                if (mime == null) {
                    continue;
                }
                if (videoTrackIdx < 0 && mime.startsWith("video/")) {
                    videoTrackIdx = i;
                    videoFormat = fmt;
                } else if (audioTrackIdx < 0 && mime.startsWith("audio/")) {
                    audioTrackIdx = i;
                    audioFormat = fmt;
                }
            }
            if (videoTrackIdx < 0 || videoFormat == null) {
                throw new IOException(SceneLocale.tr("源文件中未找到视频轨道", "No video track found in source file"));
            }
            final String videoMime = videoFormat.getString(MediaFormat.KEY_MIME);
            if (videoMime == null || videoMime.isEmpty()) {
                throw new IOException(SceneLocale.tr("无法识别源视频编码格式", "Unable to detect source video codec"));
            }

            videoExtractor.selectTrack(videoTrackIdx);

            int rotation = VideoBakeProbe.getFormatInt(videoFormat, MediaFormat.KEY_ROTATION, 0);
            int initCodedW = VideoBakeProbe.getFormatInt(videoFormat, MediaFormat.KEY_WIDTH, 0);
            int initCodedH = VideoBakeProbe.getFormatInt(videoFormat, MediaFormat.KEY_HEIGHT, 0);
            float trackFps = VideoBakeProbe.getFormatFloat(videoFormat, MediaFormat.KEY_FRAME_RATE, 0f);
            long trackDurUs = VideoBakeProbe.getFormatLong(videoFormat, MediaFormat.KEY_DURATION, 0L);
            int colorStandard = VideoBakeProbe.getFormatInt(videoFormat, MediaFormat.KEY_COLOR_STANDARD, 0);
            int colorTransfer = VideoBakeProbe.getFormatInt(videoFormat, MediaFormat.KEY_COLOR_TRANSFER, 0);
            int videoProfile = VideoBakeProbe.getFormatInt(videoFormat, MediaFormat.KEY_PROFILE, 0);

            // Avoid re-opening container via MediaMetadataRetriever when extractor already gave all metadata.
            VideoBakeProbe.Info fallbackProbe = null;
            if (initCodedW <= 0 || initCodedH <= 0 || trackDurUs <= 0L || trackFps <= 0f
                    || (colorTransfer == 0 && colorStandard == 0)) {
                fallbackProbe = VideoBakeProbe.probe(
                        config.getSourcePath(), config.getSourceOffset(), config.getSourceLength());
                if (fallbackProbe != null) {
                    if (initCodedW <= 0) {
                        initCodedW = fallbackProbe.codedWidth;
                    }
                    if (initCodedH <= 0) {
                        initCodedH = fallbackProbe.codedHeight;
                    }
                    if (rotation == 0) {
                        rotation = fallbackProbe.rotationDegrees;
                    }
                    if (trackFps <= 0f) {
                        trackFps = fallbackProbe.fps;
                    }
                    if (trackDurUs <= 0L && fallbackProbe.durationMs > 0L) {
                        trackDurUs = fallbackProbe.durationMs * 1000L;
                    }
                    if (colorStandard == 0) {
                        colorStandard = fallbackProbe.colorStandard;
                    }
                    if (colorTransfer == 0) {
                        colorTransfer = fallbackProbe.colorTransfer;
                    }
                    if (videoProfile == 0) {
                        videoProfile = fallbackProbe.videoProfile;
                    }
                }
            }

            int[] displayDims = SeamlessVideoLooper.resolveDisplayDimensions(
                    initCodedW,
                    initCodedH,
                    VideoBakeProbe.getFormatInt(videoFormat, "crop-left", -1),
                    VideoBakeProbe.getFormatInt(videoFormat, "crop-right", -1),
                    VideoBakeProbe.getFormatInt(videoFormat, "crop-top", -1),
                    VideoBakeProbe.getFormatInt(videoFormat, "crop-bottom", -1),
                    rotation);
            if ((displayDims[0] <= 0 || displayDims[1] <= 0)
                    && fallbackProbe != null && fallbackProbe.isValid()) {
                displayDims = new int[]{fallbackProbe.width, fallbackProbe.height};
            }

            final int effectiveFps = VideoBakeProbe.resolveEffectiveFps(config.getFps(), trackFps);
            final int targetBitrate = config.getFps() == WallpaperBakeConfig.FPS_KEEP_SOURCE
                    ? WallpaperBakeConfig.defaultBitrate(
                            config.getWidth(), config.getHeight(), effectiveFps, config.isUseHevc())
                    : config.getBitrateBps();
            final long sourceDurationUs = trackDurUs;
            final long maxDurationUs = VideoBakeProbe.resolveMaxDurationUs(
                    config.getDurationSeconds(), sourceDurationUs);

            final int initialToneMap = VideoBakeProbe.classifyToneMapMode(
                    colorStandard, colorTransfer, videoMime, videoProfile);

            final boolean decimateFps = config.getFps() > WallpaperBakeConfig.FPS_KEEP_SOURCE
                    && trackFps > (effectiveFps + 1.5f);
            final long previewTargetPtsUs = (sourceDurationUs > 0L && maxDurationUs < Long.MAX_VALUE)
                    ? Math.min(500_000L, Math.max(0L, maxDurationUs / 3L))
                    : 500_000L;

            final boolean wantAudio = config.isIncludeAudio() && audioTrackIdx >= 0 && audioFormat != null;
            MediaFormat passthroughAudioFmt = null;
            if (wantAudio) {
                final String audioMime = audioFormat.getString(MediaFormat.KEY_MIME);
                final int audioRate = VideoBakeProbe.getFormatInt(audioFormat, MediaFormat.KEY_SAMPLE_RATE, 0);
                final int audioCh = VideoBakeProbe.getFormatInt(audioFormat, MediaFormat.KEY_CHANNEL_COUNT, 0);
                if (VideoBakeProbe.canPassthroughAacAudio(audioMime, audioRate, audioCh)
                        && audioFormat.containsKey("csd-0")) {
                    passthroughAudioFmt = audioFormat;
                }
            }

            // Fast zero-reencode remux path when source is already compatible SDR H.264 or
            // hardware-decodable SDR HEVC with identical dimensions, full duration, original FPS,
            // and compatible (or stripped) audio.
            final boolean hwDecodeOk = VideoBakeProbe.isHardwareDecodeSupported(
                    videoMime, initCodedW, initCodedH);
            if (canDirectRemux(
                    videoMime,
                    videoProfile,
                    videoFormat.containsKey("csd-0"),
                    initialToneMap,
                    colorStandard,
                    rotation,
                    displayDims[0],
                    displayDims[1],
                    config.getWidth(),
                    config.getHeight(),
                    decimateFps,
                    config.getDurationSeconds(),
                    sourceDurationUs,
                    maxDurationUs,
                    wantAudio,
                    passthroughAudioFmt != null,
                    hwDecodeOk,
                    config.isUseHevc())) {
                final RemuxOutcome remuxRes = tryDirectRemux(
                        sourceFile,
                        config.getSourceOffset(),
                        config.getSourceLength(),
                        videoTrackIdx,
                        videoFormat,
                        wantAudio ? audioTrackIdx : -1,
                        passthroughAudioFmt,
                        rotation,
                        sourceDurationUs,
                        previewTargetPtsUs,
                        videoOut,
                        previewOut,
                        wallStartMs,
                        cancelled,
                        callback);
                if (remuxRes == RemuxOutcome.SUCCESS) {
                    return true;
                }
                if (remuxRes == RemuxOutcome.CANCELLED) {
                    return false;
                }
            }

            encoder = new Mp4BakeEncoder(
                    videoOut,
                    config.getWidth(),
                    config.getHeight(),
                    effectiveFps,
                    targetBitrate,
                    wantAudio,
                    passthroughAudioFmt,
                    config.isUseHevc());
            encoder.start();

            if (wantAudio && encoder.isAudioEnabled()) {
                audioExtractor = new MediaExtractor();
                VideoBakeProbe.setExtractorDataSource(
                        audioExtractor, sourceFile, config.getSourceOffset(), config.getSourceLength());
                audioExtractor.selectTrack(audioTrackIdx);
                audioPump = new AudioPump(
                        audioExtractor,
                        audioFormat,
                        encoder,
                        maxDurationUs);
                if (!audioPump.isUsable()) {
                    audioPump.close();
                    audioPump = null;
                    encoder.disableAudioTrack();
                }
            }

            final int oesTexId = encoder.prepareExternalOesTexture();
            stThread = new HandlerThread("MirageVideoBakeST", Process.THREAD_PRIORITY_URGENT_DISPLAY);
            stThread.start();
            final Handler stHandler = new Handler(stThread.getLooper());

            final Object frameSync = new Object();
            final boolean[] frameAvailable = {false};
            surfaceTexture = new SurfaceTexture(oesTexId);
            surfaceTexture.setOnFrameAvailableListener(st -> {
                synchronized (frameSync) {
                    frameAvailable[0] = true;
                    frameSync.notifyAll();
                }
            }, stHandler);
            decoderSurface = new Surface(surfaceTexture);

            final DecoderSetup setup = createAndConfigureVideoDecoder(
                    videoMime,
                    videoProfile,
                    initCodedW,
                    initCodedH,
                    effectiveFps,
                    videoFormat,
                    decoderSurface,
                    initialToneMap);
            videoDecoder = setup.codec;
            final boolean requestedHwSdr = setup.requestedHwSdr;
            final long frameWaitTimeoutMs =
                    setup.software ? SW_FRAME_WAIT_TIMEOUT_MS : FRAME_WAIT_TIMEOUT_MS;
            final long stallTimeoutMs = setup.software ? SW_STALL_TIMEOUT_MS : STALL_TIMEOUT_MS;
            int activeToneMap = resolveRuntimeToneMapMode(initialToneMap, requestedHwSdr, 0);

            final float[] transform4 = new float[4];
            VideoViewportMath.computeInto(
                    displayDims[0],
                    displayDims[1],
                    encoder.getWidth(),
                    encoder.getHeight(),
                    config.getFillMode(),
                    config.getPositionX(),
                    config.getPositionY(),
                    PreviewViewportMath.MIN_ZOOM,
                    transform4);

            final long minFrameStepUs = decimateFps ? Math.round(1_000_000.0 / effectiveFps) : 0L;

            final int totalProgressUnits = (maxDurationUs > 0L && maxDurationUs < Long.MAX_VALUE)
                    ? Math.max(1, (int) Math.min(Integer.MAX_VALUE, (maxDurationUs + 99_999L) / 100_000L))
                    : 100;

            final MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
            final AtomicLong firstVideoPtsRef = new AtomicLong(Long.MIN_VALUE);
            final AtomicReference<Throwable> feederError = new AtomicReference<>(null);
            final MediaCodec decoderForFeeder = videoDecoder;
            final MediaExtractor extractorForFeeder = videoExtractor;
            feederThread = new Thread(
                    () -> runDecoderInputFeeder(
                            decoderForFeeder,
                            extractorForFeeder,
                            firstVideoPtsRef,
                            maxDurationUs,
                            stopFeeding,
                            cancelled,
                            feederError),
                    "MirageVideoDecIn");
            feederThread.setDaemon(true);
            feederThread.start();

            boolean decoderEos = false;
            long firstVideoPtsUs = Long.MIN_VALUE;
            long lastEncodedRelPtsUs = 0L;
            long nextAcceptPtsUs = 0L;
            long encodedFrames = 0L;
            boolean previewSaved = false;
            long lastActivityMs = SystemClock.elapsedRealtime();
            long waitFrameNs = 0L;
            long glDrawNs = 0L;
            long audioNs = 0L;

            Log.i(TAG, "VideoWallpaperBaker start: src=" + displayDims[0] + "x" + displayDims[1]
                    + " (" + videoMime + ", dec=" + setup.codecName
                    + ", sw=" + setup.software
                    + ", decOpRate=" + setup.operatingRate + ", fps=" + trackFps + ") -> dst="
                    + encoder.getWidth() + "x" + encoder.getHeight()
                    + " @" + effectiveFps + "fps, maxDurUs=" + maxDurationUs
                    + ", toneMap=" + initialToneMap + " (hwReq=" + requestedHwSdr + ")"
                    + ", audio=" + (audioPump != null
                    ? (encoder.isAudioPassthrough() ? "passthrough" : "transcode") : "off"));

            while (!decoderEos) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    return false;
                }
                rethrowFeederError(feederError.get());
                if (SystemClock.elapsedRealtime() - lastActivityMs > stallTimeoutMs) {
                    throw new IOException(SceneLocale.tr(
                            "视频解码超时，请重试或换用其他壁纸",
                            "Video decoding timed out; please retry"));
                }

                final int outIdx = videoDecoder.dequeueOutputBuffer(decInfo, IDLE_DEQUEUE_TIMEOUT_US);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    final MediaFormat outFmt = videoDecoder.getOutputFormat();
                    final int outW = VideoBakeProbe.getFormatInt(outFmt, MediaFormat.KEY_WIDTH, displayDims[0]);
                    final int outH = VideoBakeProbe.getFormatInt(outFmt, MediaFormat.KEY_HEIGHT, displayDims[1]);
                    final int[] resolved = SeamlessVideoLooper.resolveDisplayDimensions(
                            outW,
                            outH,
                            VideoBakeProbe.getFormatInt(outFmt, "crop-left", -1),
                            VideoBakeProbe.getFormatInt(outFmt, "crop-right", -1),
                            VideoBakeProbe.getFormatInt(outFmt, "crop-top", -1),
                            VideoBakeProbe.getFormatInt(outFmt, "crop-bottom", -1),
                            rotation);
                    if (resolved[0] > 0 && resolved[1] > 0) {
                        displayDims = resolved;
                        VideoViewportMath.computeInto(
                                displayDims[0],
                                displayDims[1],
                                encoder.getWidth(),
                                encoder.getHeight(),
                                config.getFillMode(),
                                config.getPositionX(),
                                config.getPositionY(),
                                PreviewViewportMath.MIN_ZOOM,
                                transform4);
                    }
                    final int outTransfer = VideoBakeProbe.getFormatInt(
                            outFmt, MediaFormat.KEY_COLOR_TRANSFER, 0);
                    activeToneMap = resolveRuntimeToneMapMode(
                            initialToneMap, requestedHwSdr, outTransfer);
                    lastActivityMs = SystemClock.elapsedRealtime();
                    continue;
                }
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    encoder.drainOnce();
                    continue;
                }
                if (outIdx < 0) {
                    continue;
                }

                final boolean isEos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                final boolean hasData = decInfo.size > 0;
                boolean reachedLimit = false;
                if (hasData) {
                    if (firstVideoPtsUs == Long.MIN_VALUE) {
                        firstVideoPtsUs = decInfo.presentationTimeUs;
                        firstVideoPtsRef.set(firstVideoPtsUs);
                    }
                    final long relPtsUs = Math.max(0L, decInfo.presentationTimeUs - firstVideoPtsUs);
                    if (encodedFrames > 0L && maxDurationUs < Long.MAX_VALUE && relPtsUs > maxDurationUs) {
                        reachedLimit = true;
                        videoDecoder.releaseOutputBuffer(outIdx, false);
                    } else {
                        final boolean keep = shouldKeepFrame(
                                encodedFrames, relPtsUs, nextAcceptPtsUs, minFrameStepUs);
                        if (!keep) {
                            videoDecoder.releaseOutputBuffer(outIdx, false);
                            lastActivityMs = SystemClock.elapsedRealtime();
                        } else {
                            synchronized (frameSync) {
                                frameAvailable[0] = false;
                            }
                            videoDecoder.releaseOutputBuffer(outIdx, true);

                            // Overlap batched audio pumping while hardware delivers the decoded
                            // frame into SurfaceTexture (decoder input and video muxing run on
                            // their own dedicated threads).
                            encoder.drainOnce();
                            if (audioPump != null
                                    && audioPump.shouldPump(relPtsUs, encoder)) {
                                final long tAudio0 = System.nanoTime();
                                audioPump.pumpUpTo(firstVideoPtsUs, relPtsUs + AUDIO_LEAD_US, cancelled);
                                audioNs += System.nanoTime() - tAudio0;
                            }

                            final long tWait0 = System.nanoTime();
                            if (!awaitFrameAvailable(
                                    frameSync, frameAvailable, cancelled, frameWaitTimeoutMs)) {
                                if (cancelled.get()) {
                                    return false;
                                }
                                throw new IOException(SceneLocale.tr(
                                        "等待解码视频帧超时",
                                        "Timed out waiting for decoded video frame"));
                            }
                            waitFrameNs += System.nanoTime() - tWait0;

                            final long tGl0 = System.nanoTime();
                            if (!encoder.ensureExternalContext()) {
                                throw new IOException(SceneLocale.tr(
                                        "绑定视频渲染上下文失败",
                                        "Failed to bind video EGL context"));
                            }
                            surfaceTexture.updateTexImage();
                            final File previewTarget = (!previewSaved && relPtsUs >= previewTargetPtsUs)
                                    ? previewOut
                                    : null;
                            encoder.drawExternalVideoFrame(
                                    surfaceTexture,
                                    relPtsUs,
                                    transform4[0],
                                    transform4[1],
                                    transform4[2],
                                    transform4[3],
                                    activeToneMap,
                                    previewTarget);
                            glDrawNs += System.nanoTime() - tGl0;
                            if (previewTarget != null && encoder.isPreviewSavedOrPending()) {
                                previewSaved = true;
                            }
                            encodedFrames++;
                            lastEncodedRelPtsUs = relPtsUs;
                            if (minFrameStepUs > 0L) {
                                nextAcceptPtsUs = advanceNextAcceptPtsUs(
                                        nextAcceptPtsUs, relPtsUs, minFrameStepUs);
                            }
                            lastActivityMs = SystemClock.elapsedRealtime();

                            if (callback != null) {
                                final int prog = (maxDurationUs > 0L && maxDurationUs < Long.MAX_VALUE)
                                        ? Math.min(totalProgressUnits, (int) (relPtsUs / 100_000L))
                                        : (int) Math.min(99L, encodedFrames);
                                final int pct = Math.min(99, (prog * 100) / Math.max(1, totalProgressUnits));
                                callback.onProgress(
                                        WallpaperBakeState.STATE_BAKING,
                                        prog,
                                        totalProgressUnits,
                                        SceneLocale.trf("正在烘焙视频… %d%%", "Baking video… %d%%", pct));
                            }
                        }
                    }
                } else {
                    videoDecoder.releaseOutputBuffer(outIdx, false);
                }

                if (isEos || reachedLimit) {
                    decoderEos = true;
                }
            }
            stopFeeding.set(true);
            joinFeederThread(feederThread);
            feederThread = null;
            rethrowFeederError(feederError.get());

            if (cancelled.get()) {
                return false;
            }
            if (encodedFrames <= 0L) {
                throw new IOException(SceneLocale.tr(
                        "未能从源视频解码到有效画面",
                        "No valid video frames decoded from source"));
            }

            if (audioPump != null) {
                final long tAudio0 = System.nanoTime();
                final long finalAudioLimitUs = lastEncodedRelPtsUs > 0L
                        ? lastEncodedRelPtsUs + 100_000L
                        : maxDurationUs;
                audioPump.finishUpTo(firstVideoPtsUs, finalAudioLimitUs, cancelled);
                audioNs += System.nanoTime() - tAudio0;
            }

            if (callback != null) {
                callback.onProgress(
                        WallpaperBakeState.STATE_FINALIZING,
                        totalProgressUnits,
                        totalProgressUnits,
                        SceneLocale.tr("正在封装 MP4 视频…", "Finalizing MP4 video…"));
            }
            encoder.finish();
            if (!previewSaved && previewOut != null && !cancelled.get()) {
                extractPreviewFromMp4(videoOut, 0L, previewOut);
            }
            final long wallMs = Math.max(1L, SystemClock.elapsedRealtime() - wallStartMs);
            final double effFps = (encodedFrames * 1000.0) / wallMs;
            final double speedX = lastEncodedRelPtsUs > 0L
                    ? (lastEncodedRelPtsUs / 1000.0) / wallMs
                    : 0.0;
            Log.i(TAG, String.format(
                    Locale.US,
                    "VideoWallpaperBaker finished: frames=%d durMs=%d wallMs=%d (%.2fx, %.1f fps) "
                            + "waitFrameMs=%d glDrawMs=%d audioMs=%d toneMap=%d",
                    encodedFrames,
                    lastEncodedRelPtsUs / 1000L,
                    wallMs,
                    speedX,
                    effFps,
                    waitFrameNs / 1_000_000L,
                    glDrawNs / 1_000_000L,
                    audioNs / 1_000_000L,
                    activeToneMap));
            return true;
        } finally {
            stopFeeding.set(true);
            joinFeederThread(feederThread);
            try {
                Process.setThreadPriority(prevThreadPriority);
            } catch (RuntimeException ignored) {
                // Best-effort priority restore.
            }
            if (audioPump != null) {
                audioPump.close();
            }
            if (audioExtractor != null) {
                try {
                    audioExtractor.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
            if (videoDecoder != null) {
                try {
                    videoDecoder.stop();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
                try {
                    videoDecoder.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
            if (decoderSurface != null) {
                decoderSurface.release();
            }
            if (surfaceTexture != null) {
                surfaceTexture.setOnFrameAvailableListener(null);
                surfaceTexture.release();
            }
            if (stThread != null) {
                stThread.quitSafely();
                try {
                    stThread.join(1000L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            if (videoExtractor != null) {
                try {
                    videoExtractor.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
            if (encoder != null) {
                encoder.release();
            }
        }
    }

    /**
     * Resolves a track's remux timestamp base: shares the sibling track's base when both tracks
     * live within 5 seconds of the same epoch (preserving exact A/V sync), isolates mismatched
     * epochs independently, and leaves 200ms headroom when rebasing large non-zero epochs so
     * immediately following B-frames never clamp to zero.
     */
    static long resolveRemuxTrackBasePtsUs(long otherTrackBasePtsUs, long firstTrackRawPtsUs) {
        final long safeRaw = Math.max(0L, firstTrackRawPtsUs);
        if (otherTrackBasePtsUs != Long.MIN_VALUE
                && Math.abs(safeRaw - otherTrackBasePtsUs) <= 5_000_000L) {
            return otherTrackBasePtsUs;
        }
        return safeRaw > REMUX_REBASE_THRESHOLD_US
                ? Math.max(0L, safeRaw - REMUX_BFRAME_HEADROOM_US)
                : 0L;
    }

    /** Returns false for 10-bit / 4:2:2 / 4:4:4 H.264 profiles that should be transcoded to 8-bit SDR. */
    static boolean isRemuxSafeAvcProfile(int videoProfile) {
        if (videoProfile <= 0) {
            return true;
        }
        return videoProfile != MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
                && videoProfile != MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422
                && videoProfile != MediaCodecInfo.CodecProfileLevel.AVCProfileHigh444;
    }

    /** Returns true for 8-bit SDR HEVC profiles safe to remux directly (rejects Main10/HDR10). */
    static boolean isRemuxSafeHevcProfile(int videoProfile) {
        if (videoProfile <= 0) {
            return true;
        }
        return videoProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                || videoProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMainStill;
    }

    /**
     * Returns true when a source video can be losslessly fast-remuxed directly into the target MP4
     * without hardware decode, OpenGL framing/tone-mapping, or re-encoding.
     */
    static boolean canDirectRemux(
            String videoMime,
            int videoProfile,
            boolean hasVideoCsd,
            int initialToneMap,
            int colorStandard,
            int rotationDegrees,
            int srcDisplayW,
            int srcDisplayH,
            int dstW,
            int dstH,
            boolean decimateFps,
            int configDurationSec,
            long sourceDurationUs,
            long maxDurationUs,
            boolean wantAudio,
            boolean hasPassthroughAudio) {
        return canDirectRemux(
                videoMime,
                videoProfile,
                hasVideoCsd,
                initialToneMap,
                colorStandard,
                rotationDegrees,
                srcDisplayW,
                srcDisplayH,
                dstW,
                dstH,
                decimateFps,
                configDurationSec,
                sourceDurationUs,
                maxDurationUs,
                wantAudio,
                hasPassthroughAudio,
                true,
                false);
    }

    /**
     * Returns true when a source video (SDR H.264 or hardware-decodable 8-bit SDR HEVC) can be
     * losslessly fast-remuxed directly into the target MP4 without re-encoding.
     */
    static boolean canDirectRemux(
            String videoMime,
            int videoProfile,
            boolean hasVideoCsd,
            int initialToneMap,
            int colorStandard,
            int rotationDegrees,
            int srcDisplayW,
            int srcDisplayH,
            int dstW,
            int dstH,
            boolean decimateFps,
            int configDurationSec,
            long sourceDurationUs,
            long maxDurationUs,
            boolean wantAudio,
            boolean hasPassthroughAudio,
            boolean hardwareDecodeSupported,
            boolean preferHevc) {
        final boolean isAvc = MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(videoMime);
        final boolean isHevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(videoMime);
        if (!isAvc && !isHevc) {
            return false;
        }
        if (!hasVideoCsd) {
            return false;
        }
        if (isAvc) {
            if (preferHevc || !isRemuxSafeAvcProfile(videoProfile)) {
                return false;
            }
        } else {
            if (!hardwareDecodeSupported || !isRemuxSafeHevcProfile(videoProfile)) {
                return false;
            }
        }
        if (initialToneMap != VideoBakeProbe.TONE_MAP_NONE
                || colorStandard == MediaFormat.COLOR_STANDARD_BT2020) {
            return false;
        }
        final int normRot = ((rotationDegrees % 360) + 360) % 360;
        if (normRot != 0 && normRot != 90 && normRot != 180 && normRot != 270) {
            return false;
        }
        if (srcDisplayW <= 0 || srcDisplayH <= 0 || srcDisplayW != dstW || srcDisplayH != dstH) {
            return false;
        }
        if (decimateFps) {
            return false;
        }
        final boolean fullDuration = configDurationSec == WallpaperBakeConfig.DURATION_FULL_SOURCE
                || (sourceDurationUs > 0L && maxDurationUs >= sourceDurationUs - 250_000L);
        if (!fullDuration) {
            return false;
        }
        return !wantAudio || hasPassthroughAudio;
    }

    private static RemuxOutcome tryDirectRemux(
            File sourceFile,
            long sourceOffset,
            long sourceLength,
            int videoTrackIdx,
            MediaFormat videoFormat,
            int audioTrackIdx,
            MediaFormat passthroughAudioFmt,
            int rotationDegrees,
            long sourceDurationUs,
            long previewTargetPtsUs,
            File videoOut,
            File previewOut,
            long wallStartMs,
            AtomicBoolean cancelled,
            SceneWallpaperBaker.ProgressCallback callback) throws IOException {
        MediaExtractor extractor = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        boolean completed = false;
        try {
            extractor = new MediaExtractor();
            VideoBakeProbe.setExtractorDataSource(extractor, sourceFile, sourceOffset, sourceLength);
            extractor.selectTrack(videoTrackIdx);
            final boolean includeAudio = audioTrackIdx >= 0 && passthroughAudioFmt != null;
            if (includeAudio) {
                extractor.selectTrack(audioTrackIdx);
            }

            final File parent = videoOut.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            muxer = new MediaMuxer(
                    videoOut.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            final int normRot = ((rotationDegrees % 360) + 360) % 360;
            if (normRot != 0) {
                muxer.setOrientationHint(normRot);
            }
            final int muxVideoTrack = muxer.addTrack(videoFormat);
            final int muxAudioTrack = includeAudio ? muxer.addTrack(passthroughAudioFmt) : -1;
            muxer.start();
            muxerStarted = true;

            ByteBuffer buf = ByteBuffer.allocateDirect(REMUX_INIT_BUF);
            final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long videoBasePtsUs = Long.MIN_VALUE;
            long audioBasePtsUs = Long.MIN_VALUE;
            long lastAudioPtsUs = Long.MIN_VALUE;
            long maxVideoPtsUs = 0L;
            long videoSamples = 0L;
            long audioSamples = 0L;
            long lastProgressMs = 0L;
            final int totalUnits = sourceDurationUs > 0L
                    ? Math.max(1, (int) Math.min(Integer.MAX_VALUE, (sourceDurationUs + 99_999L) / 100_000L))
                    : 100;

            while (true) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    return RemuxOutcome.CANCELLED;
                }
                final int trackIdx = extractor.getSampleTrackIndex();
                if (trackIdx < 0) {
                    break;
                }
                final boolean isVideo = (trackIdx == videoTrackIdx);
                final boolean isAudio = (includeAudio && trackIdx == audioTrackIdx);
                if (!isVideo && !isAudio) {
                    extractor.advance();
                    continue;
                }
                final long sizeHint = extractor.getSampleSize();
                if (sizeHint > REMUX_MAX_BUF) {
                    Log.w(TAG, "Fast remux sample exceeds buffer cap (" + sizeHint + "); falling back");
                    return RemuxOutcome.FALLBACK;
                }
                if (sizeHint > buf.capacity()) {
                    final int nextCap = (int) Math.min(REMUX_MAX_BUF, Math.max(sizeHint, buf.capacity() * 2L));
                    buf = ByteBuffer.allocateDirect(nextCap);
                }
                buf.clear();
                final int sampleSize = extractor.readSampleData(buf, 0);
                if (sampleSize < 0) {
                    break;
                }
                final int codecFlags = SeamlessVideoLooper.mapSampleFlagsToCodecFlags(
                        extractor.getSampleFlags());
                if (codecFlags < 0) {
                    throw new EncryptedStreamException(SceneLocale.tr(
                            "不支持加密的视频流",
                            "Encrypted video streams are not supported"));
                }
                final long rawPtsUs = Math.max(0L, extractor.getSampleTime());
                final long trackBasePtsUs;
                if (isVideo) {
                    if (videoBasePtsUs == Long.MIN_VALUE) {
                        videoBasePtsUs = resolveRemuxTrackBasePtsUs(audioBasePtsUs, rawPtsUs);
                    }
                    trackBasePtsUs = videoBasePtsUs;
                } else {
                    if (audioBasePtsUs == Long.MIN_VALUE) {
                        audioBasePtsUs = resolveRemuxTrackBasePtsUs(videoBasePtsUs, rawPtsUs);
                    }
                    trackBasePtsUs = audioBasePtsUs;
                }
                long ptsUs = Math.max(0L, rawPtsUs - trackBasePtsUs);
                if (isAudio) {
                    if (lastAudioPtsUs != Long.MIN_VALUE && ptsUs <= lastAudioPtsUs) {
                        ptsUs = lastAudioPtsUs + 1L;
                    }
                    lastAudioPtsUs = ptsUs;
                } else if (ptsUs > maxVideoPtsUs) {
                    maxVideoPtsUs = ptsUs;
                }

                buf.position(0);
                buf.limit(sampleSize);
                info.set(0, sampleSize, ptsUs, codecFlags);
                muxer.writeSampleData(isVideo ? muxVideoTrack : muxAudioTrack, buf, info);
                if (isVideo) {
                    videoSamples++;
                } else {
                    audioSamples++;
                }
                extractor.advance();

                if (callback != null && isVideo) {
                    final long nowMs = SystemClock.elapsedRealtime();
                    if (nowMs - lastProgressMs >= 150L) {
                        lastProgressMs = nowMs;
                        final int prog = sourceDurationUs > 0L
                                ? Math.min(totalUnits, (int) (maxVideoPtsUs / 100_000L))
                                : (int) Math.min(99L, videoSamples);
                        final int pct = Math.min(99, (prog * 100) / Math.max(1, totalUnits));
                        callback.onProgress(
                                WallpaperBakeState.STATE_BAKING,
                                prog,
                                totalUnits,
                                SceneLocale.trf("正在快速封装视频… %d%%", "Fast-remuxing video… %d%%", pct));
                    }
                }
            }

            if (videoSamples <= 0L) {
                return RemuxOutcome.FALLBACK;
            }
            if (callback != null) {
                callback.onProgress(
                        WallpaperBakeState.STATE_FINALIZING,
                        totalUnits,
                        totalUnits,
                        SceneLocale.tr("正在封装 MP4 视频…", "Finalizing MP4 video…"));
            }
            muxer.stop();
            muxerStarted = false;
            muxer.release();
            muxer = null;

            if (previewOut != null && !cancelled.get()) {
                extractPreviewFromMp4(videoOut, previewTargetPtsUs, previewOut);
            }
            final long wallMs = Math.max(1L, SystemClock.elapsedRealtime() - wallStartMs);
            final double speedX = maxVideoPtsUs > 0L ? (maxVideoPtsUs / 1000.0) / wallMs : 0.0;
            Log.i(TAG, String.format(
                    Locale.US,
                    "VideoWallpaperBaker fast-remux finished: mime=%s videoSamples=%d audioSamples=%d "
                            + "durMs=%d wallMs=%d (%.1fx)",
                    videoFormat.getString(MediaFormat.KEY_MIME),
                    videoSamples,
                    audioSamples,
                    maxVideoPtsUs / 1000L,
                    wallMs,
                    speedX));
            completed = true;
            return RemuxOutcome.SUCCESS;
        } catch (EncryptedStreamException e) {
            throw e;
        } catch (IOException e) {
            Log.w(TAG, "Fast remux failed (" + e.getMessage() + "); falling back to transcode");
            return RemuxOutcome.FALLBACK;
        } catch (RuntimeException e) {
            Log.w(TAG, "Fast remux failed (" + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + "); falling back to transcode");
            return RemuxOutcome.FALLBACK;
        } finally {
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop();
                    } catch (RuntimeException ignored) {
                        // Best-effort cleanup.
                    }
                }
                try {
                    muxer.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
            if (extractor != null) {
                try {
                    extractor.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
            if (!completed && videoOut != null && videoOut.exists()) {
                //noinspection ResultOfMethodCallIgnored
                videoOut.delete();
            }
        }
    }

    private static void extractPreviewFromMp4(File mp4File, long targetPtsUs, File previewOut) {
        if (mp4File == null || previewOut == null || !mp4File.isFile()) {
            return;
        }
        final MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        Bitmap raw = null;
        Bitmap scaled = null;
        boolean written = false;
        try {
            mmr.setDataSource(mp4File.getAbsolutePath());
            raw = mmr.getFrameAtTime(targetPtsUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (raw == null) {
                raw = mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (raw == null) {
                return;
            }
            final int[] dims = Mp4BakeEncoder.computePreviewSize(raw.getWidth(), raw.getHeight());
            final Bitmap toSave;
            if (dims[0] > 0 && dims[1] > 0
                    && (dims[0] != raw.getWidth() || dims[1] != raw.getHeight())) {
                scaled = Bitmap.createScaledBitmap(raw, dims[0], dims[1], true);
                toSave = scaled;
            } else {
                toSave = raw;
            }
            try (FileOutputStream fos = new FileOutputStream(previewOut)) {
                written = toSave.compress(Bitmap.CompressFormat.JPEG, 90, fos);
            }
        } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
            written = false;
        } finally {
            if (scaled != null && scaled != raw && !scaled.isRecycled()) {
                scaled.recycle();
            }
            if (raw != null && !raw.isRecycled()) {
                raw.recycle();
            }
            try {
                mmr.release();
            } catch (IOException | RuntimeException ignored) {
                // Best-effort cleanup.
            }
            if (!written && previewOut.exists()) {
                //noinspection ResultOfMethodCallIgnored
                previewOut.delete();
            }
        }
    }

    private static void runDecoderInputFeeder(
            MediaCodec videoDecoder,
            MediaExtractor videoExtractor,
            AtomicLong firstVideoPtsRef,
            long maxDurationUs,
            AtomicBoolean stopFeeding,
            AtomicBoolean cancelled,
            AtomicReference<Throwable> feederError) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
        } catch (RuntimeException ignored) {
            // Best-effort thread priority boost.
        }
        boolean pendingDecoderEos = false;
        try {
            while (!stopFeeding.get() && !cancelled.get() && !Thread.currentThread().isInterrupted()) {
                final int inIdx = videoDecoder.dequeueInputBuffer(FEEDER_DEQUEUE_TIMEOUT_US);
                if (inIdx < 0) {
                    continue;
                }
                if (pendingDecoderEos) {
                    videoDecoder.queueInputBuffer(
                            inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    return;
                }
                final ByteBuffer inBuf = videoDecoder.getInputBuffer(inIdx);
                if (inBuf == null) {
                    videoDecoder.queueInputBuffer(inIdx, 0, 0, 0L, 0);
                    continue;
                }
                inBuf.clear();
                final int sampleSize = videoExtractor.readSampleData(inBuf, 0);
                if (sampleSize < 0) {
                    videoDecoder.queueInputBuffer(
                            inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    return;
                }
                final long samplePtsUs = videoExtractor.getSampleTime();
                final int codecFlags = SeamlessVideoLooper.mapSampleFlagsToCodecFlags(
                        videoExtractor.getSampleFlags());
                if (codecFlags < 0) {
                    throw new EncryptedStreamException(SceneLocale.tr(
                            "不支持加密的视频流",
                            "Encrypted video streams are not supported"));
                }
                videoDecoder.queueInputBuffer(inIdx, 0, sampleSize, samplePtsUs, codecFlags);
                videoExtractor.advance();
                final long firstPts = firstVideoPtsRef.get();
                if (firstPts != Long.MIN_VALUE
                        && maxDurationUs < Long.MAX_VALUE
                        && (samplePtsUs - firstPts) > (maxDurationUs + 1_000_000L)) {
                    pendingDecoderEos = true;
                }
            }
        } catch (Throwable t) {
            if (!stopFeeding.get() && !cancelled.get()) {
                feederError.compareAndSet(null, t);
            }
        }
    }

    private static void rethrowFeederError(Throwable err) throws IOException {
        if (err == null) {
            return;
        }
        if (err instanceof IOException) {
            throw (IOException) err;
        }
        if (err instanceof Error) {
            throw (Error) err;
        }
        if (err instanceof RuntimeException) {
            throw (RuntimeException) err;
        }
        throw new IOException(err.getMessage(), err);
    }

    private static void joinFeederThread(Thread feederThread) {
        if (feederThread == null) {
            return;
        }
        boolean interrupted = false;
        try {
            feederThread.join(FEEDER_JOIN_TIMEOUT_MS);
            if (feederThread.isAlive()) {
                feederThread.interrupt();
                feederThread.join(500L);
            }
        } catch (InterruptedException ignored) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static final class DecoderCandidate {
        final String name;
        final boolean software;
        final boolean sizeSupported;

        DecoderCandidate(String name, boolean software, boolean sizeSupported) {
            this.name = name;
            this.software = software;
            this.sizeSupported = sizeSupported;
        }
    }

    private static final class DecoderSetup {
        final MediaCodec codec;
        final String codecName;
        final boolean requestedHwSdr;
        final int operatingRate;
        final boolean software;

        DecoderSetup(
                MediaCodec codec,
                String codecName,
                boolean requestedHwSdr,
                int operatingRate,
                boolean software) {
            this.codec = codec;
            this.codecName = codecName;
            this.requestedHwSdr = requestedHwSdr;
            this.operatingRate = operatingRate;
            this.software = software;
        }
    }

    /**
     * Orders candidate decoders so hardware codecs that support the source dimensions run first,
     * followed by software codecs that support those dimensions (critical on 1080p-capped VPUs such
     * as Snapdragon 680 decoding 4K/2K sources), then remaining hardware/software fallbacks.
     */
    static List<DecoderCandidate> orderDecoderCandidates(List<DecoderCandidate> raw) {
        final List<DecoderCandidate> ordered = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return ordered;
        }
        final List<DecoderCandidate> hwSupported = new ArrayList<>();
        final List<DecoderCandidate> swSupported = new ArrayList<>();
        final List<DecoderCandidate> hwFallback = new ArrayList<>();
        final List<DecoderCandidate> swFallback = new ArrayList<>();
        for (DecoderCandidate c : raw) {
            if (c == null || c.name == null || c.name.isEmpty()) {
                continue;
            }
            if (!c.software && c.sizeSupported) {
                hwSupported.add(c);
            } else if (c.software && c.sizeSupported) {
                swSupported.add(c);
            } else if (!c.software) {
                hwFallback.add(c);
            } else {
                swFallback.add(c);
            }
        }
        ordered.addAll(hwSupported);
        ordered.addAll(swSupported);
        ordered.addAll(hwFallback);
        ordered.addAll(swFallback);
        return ordered;
    }

    static List<DecoderCandidate> findOrderedDecoderCandidates(
            String mime, int codedW, int codedH) {
        final List<DecoderCandidate> raw = new ArrayList<>();
        try {
            final MediaCodecInfo[] infos =
                    new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for (MediaCodecInfo info : infos) {
                if (info == null || info.isEncoder()) {
                    continue;
                }
                boolean matches = false;
                for (String type : info.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(type)) {
                        matches = true;
                        break;
                    }
                }
                if (!matches) {
                    continue;
                }
                final boolean sw = Mp4BakeEncoder.isSoftwareCodec(info.getName());
                boolean sizeSupported = codedW <= 0 || codedH <= 0;
                if (!sizeSupported) {
                    try {
                        final MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
                        final MediaCodecInfo.VideoCapabilities vc =
                                caps != null ? caps.getVideoCapabilities() : null;
                        sizeSupported = vc != null && vc.isSizeSupported(codedW, codedH);
                    } catch (RuntimeException ignored) {
                        sizeSupported = false;
                    }
                }
                raw.add(new DecoderCandidate(info.getName(), sw, sizeSupported));
            }
        } catch (RuntimeException ignored) {
            // Fall back to default platform decoder lookup below.
        }
        return orderDecoderCandidates(raw);
    }

    private static void clearOptionalDecoderKeys(MediaFormat format) {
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

    private static DecoderSetup tryConfigureSingleDecoder(
            MediaCodec codec,
            String activeMime,
            int codedW,
            int codedH,
            int targetFps,
            MediaFormat sourceFormat,
            Surface decoderSurface,
            int initialToneMap) {
        clearOptionalDecoderKeys(sourceFormat);
        final String codecName = codec.getName();
        final boolean software = Mp4BakeEncoder.isSoftwareCodec(codecName);
        if (software) {
            if (tryConfigureDecoder(codec, sourceFormat, decoderSurface)) {
                return new DecoderSetup(codec, codecName, false, 0, true);
            }
            return null;
        }

        final int opRate = queryDecoderOperatingRate(codec, activeMime, codedW, codedH, targetFps);
        final boolean wantHwSdr = initialToneMap != VideoBakeProbe.TONE_MAP_NONE
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;

        if (wantHwSdr && opRate > 0) {
            sourceFormat.setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            sourceFormat.setInteger(MediaFormat.KEY_OPERATING_RATE, opRate);
            sourceFormat.setInteger(MediaFormat.KEY_PRIORITY, 0);
            if (tryConfigureDecoder(codec, sourceFormat, decoderSurface)) {
                return new DecoderSetup(codec, codecName, true, opRate, false);
            }
            sourceFormat.removeKey(MediaFormat.KEY_OPERATING_RATE);
            sourceFormat.removeKey(MediaFormat.KEY_PRIORITY);
            if (tryConfigureDecoder(codec, sourceFormat, decoderSurface)) {
                return new DecoderSetup(codec, codecName, true, 0, false);
            }
            sourceFormat.removeKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST);
        } else if (wantHwSdr) {
            sourceFormat.setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            if (tryConfigureDecoder(codec, sourceFormat, decoderSurface)) {
                return new DecoderSetup(codec, codecName, true, 0, false);
            }
            sourceFormat.removeKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST);
        }

        if (opRate > 0) {
            sourceFormat.setInteger(MediaFormat.KEY_OPERATING_RATE, opRate);
            sourceFormat.setInteger(MediaFormat.KEY_PRIORITY, 0);
            if (tryConfigureDecoder(codec, sourceFormat, decoderSurface)) {
                return new DecoderSetup(codec, codecName, false, opRate, false);
            }
            sourceFormat.removeKey(MediaFormat.KEY_OPERATING_RATE);
            sourceFormat.removeKey(MediaFormat.KEY_PRIORITY);
        }

        if (tryConfigureDecoder(codec, sourceFormat, decoderSurface)) {
            return new DecoderSetup(codec, codecName, false, 0, false);
        }
        return null;
    }

    private static DecoderSetup tryConfigureDecodersForMime(
            String mime,
            int codedW,
            int codedH,
            int targetFps,
            MediaFormat sourceFormat,
            Surface decoderSurface,
            int initialToneMap,
            AtomicReference<Throwable> lastErr) {
        final List<DecoderCandidate> candidates = findOrderedDecoderCandidates(mime, codedW, codedH);
        for (DecoderCandidate candidate : candidates) {
            MediaCodec codec = null;
            try {
                codec = MediaCodec.createByCodecName(candidate.name);
                final DecoderSetup setup = tryConfigureSingleDecoder(
                        codec,
                        mime,
                        codedW,
                        codedH,
                        targetFps,
                        sourceFormat,
                        decoderSurface,
                        initialToneMap);
                if (setup != null) {
                    if (setup.software) {
                        Log.i(TAG, "Falling back to software decoder " + setup.codecName
                                + " for " + mime + " " + codedW + "x" + codedH);
                    }
                    return setup;
                }
            } catch (IOException | RuntimeException e) {
                lastErr.set(e);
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
            final DecoderSetup setup = tryConfigureSingleDecoder(
                    fallback,
                    mime,
                    codedW,
                    codedH,
                    targetFps,
                    sourceFormat,
                    decoderSurface,
                    initialToneMap);
            if (setup != null) {
                return setup;
            }
        } catch (IOException | RuntimeException e) {
            lastErr.set(e);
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

    private static int queryDecoderOperatingRate(
            MediaCodec codec, String mime, int codedW, int codedH, int targetFps) {
        try {
            final MediaCodecInfo.CodecCapabilities caps =
                    codec.getCodecInfo().getCapabilitiesForType(mime);
            final MediaCodecInfo.VideoCapabilities vc =
                    caps != null ? caps.getVideoCapabilities() : null;
            if (vc != null && codedW > 0 && codedH > 0 && vc.isSizeSupported(codedW, codedH)) {
                final Range<Double> rates = vc.getSupportedFrameRatesFor(codedW, codedH);
                return Mp4BakeEncoder.resolveDecoderOperatingRate(targetFps, rates);
            }
        } catch (RuntimeException ignored) {
            // Fall back to default offline decoder boost rate.
        }
        return Mp4BakeEncoder.resolveDecoderOperatingRate(targetFps, Double.NaN);
    }

    private static boolean tryConfigureDecoder(
            MediaCodec codec, MediaFormat format, Surface surface) {
        try {
            codec.configure(format, surface, null, 0);
            codec.start();
            return true;
        } catch (RuntimeException ignored) {
            try {
                codec.reset();
            } catch (RuntimeException ignoredReset) {
                // Best-effort reset before trying fallback configuration.
            }
            return false;
        }
    }

    private static DecoderSetup createAndConfigureVideoDecoder(
            String videoMime,
            int videoProfile,
            int codedW,
            int codedH,
            int targetFps,
            MediaFormat sourceFormat,
            Surface decoderSurface,
            int initialToneMap) throws IOException {
        final AtomicReference<Throwable> lastErr = new AtomicReference<>(null);
        final DecoderSetup primary = tryConfigureDecodersForMime(
                videoMime,
                codedW,
                codedH,
                targetFps,
                sourceFormat,
                decoderSurface,
                initialToneMap,
                lastErr);
        if (primary != null) {
            return primary;
        }

        if (VideoBakeProbe.isDolbyVisionProfile5(videoMime, videoProfile)) {
            throw new IOException(SceneLocale.tr(
                    "当前设备不支持杜比视界 Profile 5 解码，无法烘焙该视频",
                    "Dolby Vision Profile 5 decoding is unsupported on this device"), lastErr.get());
        }
        if (VideoBakeProbe.isDolbyVisionHdr10Compatible(videoMime, videoProfile)) {
            sourceFormat.setString(MediaFormat.KEY_MIME, MIME_HEVC);
            // Strip Dolby Vision profile/level enums so the HEVC fallback decoder reads SPS/VPS.
            if (sourceFormat.containsKey(MediaFormat.KEY_PROFILE)) {
                sourceFormat.removeKey(MediaFormat.KEY_PROFILE);
            }
            if (sourceFormat.containsKey(MediaFormat.KEY_LEVEL)) {
                sourceFormat.removeKey(MediaFormat.KEY_LEVEL);
            }
            final DecoderSetup hevcFallback = tryConfigureDecodersForMime(
                    MIME_HEVC,
                    codedW,
                    codedH,
                    targetFps,
                    sourceFormat,
                    decoderSurface,
                    initialToneMap,
                    lastErr);
            if (hevcFallback != null) {
                return hevcFallback;
            }
            throw new IOException(SceneLocale.tr(
                    "当前设备不支持该视频编码格式",
                    "Unsupported source video codec on this device"), lastErr.get());
        }
        if (codedW > 0 && codedH > 0
                && !VideoBakeProbe.isHardwareDecodeSupported(videoMime, codedW, codedH)) {
            throw new IOException(SceneLocale.trf(
                    "源视频分辨率（%d × %d）超出当前设备解码器上限，请先降低视频分辨率后再导入",
                    "Source video resolution (%d × %d) exceeds this device's decoder limit; "
                            + "please downscale the video before importing",
                    codedW,
                    codedH), lastErr.get());
        }
        throw new IOException(SceneLocale.trf(
                "当前设备不支持解码 %s 视频",
                "Unsupported source video codec: %s",
                videoMime), lastErr.get());
    }

    private static boolean awaitFrameAvailable(
            Object lock, boolean[] available, AtomicBoolean cancelled, long timeoutMs) {
        final long deadlineMs = SystemClock.uptimeMillis() + Math.max(500L, timeoutMs);
        synchronized (lock) {
            while (!available[0]) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    return false;
                }
                final long remaining = deadlineMs - SystemClock.uptimeMillis();
                if (remaining <= 0L) {
                    return false;
                }
                try {
                    lock.wait(Math.min(remaining, 50L));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            available[0] = false;
            return true;
        }
    }

    /**
     * Resolves the runtime GLES tone-mapping mode after inspecting the decoder's output format.
     */
    static int resolveRuntimeToneMapMode(
            int initialToneMapMode, boolean requestedHwSdr, int outputColorTransfer) {
        if (initialToneMapMode == VideoBakeProbe.TONE_MAP_NONE) {
            return VideoBakeProbe.TONE_MAP_NONE;
        }
        if (outputColorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO) {
            return VideoBakeProbe.TONE_MAP_NONE;
        }
        if (outputColorTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
            return VideoBakeProbe.TONE_MAP_PQ;
        }
        if (outputColorTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
            return VideoBakeProbe.TONE_MAP_HLG;
        }
        return requestedHwSdr ? VideoBakeProbe.TONE_MAP_NONE : initialToneMapMode;
    }

    static boolean shouldKeepFrame(
            long encodedFrames, long relPtsUs, long nextAcceptPtsUs, long minFrameStepUs) {
        if (encodedFrames == 0L || minFrameStepUs <= 0L) {
            return true;
        }
        return relPtsUs >= nextAcceptPtsUs - (minFrameStepUs / 4L);
    }

    /**
     * Advances the ideal cadence grid without drifting on non-integer ratios (e.g. 60 -> 24 fps
     * or 50 -> 30 fps), while re-anchoring if the source has a multi-frame timestamp gap.
     */
    static long advanceNextAcceptPtsUs(long nextAcceptPtsUs, long relPtsUs, long minFrameStepUs) {
        if (minFrameStepUs <= 0L) {
            return 0L;
        }
        final long next = nextAcceptPtsUs + minFrameStepUs;
        if (relPtsUs >= next) {
            return relPtsUs + minFrameStepUs;
        }
        return next;
    }

    /**
     * Computes audio relative PTS anchored to the video timeline when both tracks share a nearby
     * epoch (preserving MP4 edit-list / priming offsets), or falls back to audio's own origin if
     * the container tracks have unrelated epochs.
     */
    static long resolveAudioAnchorPtsUs(long videoBasePtsUs, long firstAudioPtsUs) {
        if (videoBasePtsUs == Long.MIN_VALUE) {
            return firstAudioPtsUs;
        }
        if (Math.abs(firstAudioPtsUs - videoBasePtsUs) <= 5_000_000L) {
            return videoBasePtsUs;
        }
        return firstAudioPtsUs;
    }

    static int convertFloatPcmToShorts(FloatBuffer src, short[] dst, int sampleCount) {
        if (src == null || dst == null || sampleCount <= 0) {
            return 0;
        }
        final int n = Math.min(sampleCount, Math.min(src.remaining(), dst.length));
        for (int i = 0; i < n; i++) {
            final float f = src.get();
            final float clamped = Float.isFinite(f) ? Math.max(-1.0f, Math.min(1.0f, f)) : 0.0f;
            dst[i] = clampShort(Math.round(clamped * 32767.0f));
        }
        return n;
    }

    /**
     * Converts interleaved PCM16 audio of arbitrary sample rate and channel count into interleaved
     * 48 kHz stereo PCM16 shorts suitable for {@link Mp4BakeEncoder#feedAudioPcm16(short[], int)}.
     */
    static short[] resampleToStereo48k(
            short[] src, int srcShortCount, int srcSampleRate, int srcChannels) {
        final int outShorts = computeStereo48kShortCount(srcShortCount, srcSampleRate, srcChannels);
        if (outShorts <= 0) {
            return new short[0];
        }
        final short[] out = new short[outShorts];
        resampleToStereo48kInto(src, srcShortCount, srcSampleRate, srcChannels, out);
        return out;
    }

    static int computeStereo48kShortCount(int srcShortCount, int srcSampleRate, int srcChannels) {
        if (srcShortCount <= 0 || srcSampleRate <= 0 || srcChannels <= 0) {
            return 0;
        }
        final int inFrames = srcShortCount / srcChannels;
        if (inFrames <= 0) {
            return 0;
        }
        final int outFrames = (srcSampleRate == OUTPUT_AUDIO_SAMPLE_RATE)
                ? inFrames
                : Math.max(1, (int) Math.round(
                        ((double) inFrames * OUTPUT_AUDIO_SAMPLE_RATE) / (double) srcSampleRate));
        return outFrames * OUTPUT_AUDIO_CHANNELS;
    }

    static int pcmShortCapacityFor(int byteSize, int pcmEncoding) throws IOException {
        if (byteSize <= 0) {
            return 0;
        }
        return switch (pcmEncoding) {
            case AudioFormat.ENCODING_PCM_8BIT -> byteSize;
            case AudioFormat.ENCODING_PCM_16BIT -> byteSize / 2;
            case AudioFormat.ENCODING_PCM_24BIT_PACKED -> byteSize / 3;
            case AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> byteSize / 4;
            default -> throw new IOException("Unsupported PCM encoding: " + pcmEncoding);
        };
    }

    static int decodePcmToShorts(ByteBuffer slice, int byteSize, int pcmEncoding, short[] out)
            throws IOException {
        final int count = pcmShortCapacityFor(byteSize, pcmEncoding);
        if (count <= 0) {
            return 0;
        }
        switch (pcmEncoding) {
            case AudioFormat.ENCODING_PCM_FLOAT:
                return convertFloatPcmToShorts(slice.asFloatBuffer(), out, count);
            case AudioFormat.ENCODING_PCM_16BIT:
                slice.asShortBuffer().get(out, 0, count);
                return count;
            case AudioFormat.ENCODING_PCM_24BIT_PACKED:
                for (int i = 0; i < count; i++) {
                    final int pos = i * 3;
                    final int b0 = slice.get(pos) & 0xFF;
                    final int b1 = slice.get(pos + 1) & 0xFF;
                    final int b2 = slice.get(pos + 2);
                    final int sample24 = (b2 << 16) | (b1 << 8) | b0;
                    out[i] = clampShort(sample24 >> 8);
                }
                return count;
            case AudioFormat.ENCODING_PCM_32BIT:
                for (int i = 0; i < count; i++) {
                    final int sample32 = slice.getInt(i * 4);
                    out[i] = clampShort(sample32 >> 16);
                }
                return count;
            case AudioFormat.ENCODING_PCM_8BIT:
                for (int i = 0; i < count; i++) {
                    final int unsigned = slice.get(i) & 0xFF;
                    out[i] = clampShort((unsigned - 128) << 8);
                }
                return count;
            default:
                throw new IOException("Unsupported PCM encoding: " + pcmEncoding);
        }
    }

    static final class StreamingStereoResampler {
        private boolean hasPrev = false;
        private short prevL = 0;
        private short prevR = 0;
        private double phase = 0.0;
        private final short[] frameA = new short[2];
        private final short[] frameB = new short[2];

        void reset() {
            hasPrev = false;
            prevL = 0;
            prevR = 0;
            phase = 0.0;
        }

        int maxOutputShorts(int srcShortCount, int srcSampleRate, int srcChannels) {
            if (srcShortCount <= 0 || srcSampleRate <= 0 || srcChannels <= 0) {
                return 0;
            }
            final int inFrames = srcShortCount / srcChannels;
            if (inFrames <= 0) {
                return 0;
            }
            if (srcSampleRate == OUTPUT_AUDIO_SAMPLE_RATE) {
                return inFrames * OUTPUT_AUDIO_CHANNELS;
            }
            final double step = (double) srcSampleRate / (double) OUTPUT_AUDIO_SAMPLE_RATE;
            final double span = inFrames + (hasPrev ? 1.0 : 0.0) - phase;
            final int est = span <= 0.0 ? 0 : ((int) Math.ceil(span / step)) + 2;
            return Math.max(0, est) * OUTPUT_AUDIO_CHANNELS;
        }

        int resampleToStereo48k(
                short[] src, int srcShortCount, int srcSampleRate, int srcChannels, short[] out) {
            if (src == null || out == null || srcShortCount <= 0
                    || srcSampleRate <= 0 || srcChannels <= 0) {
                return 0;
            }
            final int inFrames = srcShortCount / srcChannels;
            if (inFrames <= 0) {
                return 0;
            }
            if (srcSampleRate == OUTPUT_AUDIO_SAMPLE_RATE) {
                final int outShorts = inFrames * OUTPUT_AUDIO_CHANNELS;
                if (out.length < outShorts) {
                    return 0;
                }
                for (int f = 0; f < inFrames; f++) {
                    mixFrameToStereo(src, f * srcChannels, srcChannels, out, f * 2);
                }
                mixFrameToStereo(src, (inFrames - 1) * srcChannels, srcChannels, frameA, 0);
                prevL = frameA[0];
                prevR = frameA[1];
                hasPrev = true;
                phase = 0.0;
                return outShorts;
            }
            final double step = (double) srcSampleRate / (double) OUTPUT_AUDIO_SAMPLE_RATE;
            final int totalFrames = hasPrev ? (inFrames + 1) : inFrames;
            final double lastValid = totalFrames - 1.0;
            int outFrame = 0;
            double pos = phase;
            while (pos < lastValid && (outFrame + 1) * 2 <= out.length) {
                final int i0 = (int) Math.floor(pos);
                final int i1 = i0 + 1;
                final double frac = pos - i0;
                readVirtualFrame(src, srcChannels, i0, frameA);
                readVirtualFrame(src, srcChannels, i1, frameB);
                out[outFrame * 2] = clampShort(Math.round(frameA[0] + (frameB[0] - frameA[0]) * frac));
                out[outFrame * 2 + 1] = clampShort(Math.round(frameA[1] + (frameB[1] - frameA[1]) * frac));
                outFrame++;
                pos += step;
            }
            mixFrameToStereo(src, (inFrames - 1) * srcChannels, srcChannels, frameA, 0);
            prevL = frameA[0];
            prevR = frameA[1];
            hasPrev = true;
            phase = Math.max(0.0, pos - lastValid);
            return outFrame * OUTPUT_AUDIO_CHANNELS;
        }

        private void readVirtualFrame(short[] src, int channels, int idx, short[] dst) {
            if (hasPrev) {
                if (idx == 0) {
                    dst[0] = prevL;
                    dst[1] = prevR;
                    return;
                }
                mixFrameToStereo(src, (idx - 1) * channels, channels, dst, 0);
            } else {
                mixFrameToStereo(src, idx * channels, channels, dst, 0);
            }
        }
    }

    static int resampleToStereo48kInto(
            short[] src, int srcShortCount, int srcSampleRate, int srcChannels, short[] out) {
        if (src == null || out == null) {
            return 0;
        }
        final int outShorts = computeStereo48kShortCount(srcShortCount, srcSampleRate, srcChannels);
        if (outShorts <= 0 || out.length < outShorts) {
            return 0;
        }
        final int inFrames = srcShortCount / srcChannels;
        final int outFrames = outShorts / OUTPUT_AUDIO_CHANNELS;
        if (srcSampleRate == OUTPUT_AUDIO_SAMPLE_RATE) {
            for (int f = 0; f < inFrames; f++) {
                mixFrameToStereo(src, f * srcChannels, srcChannels, out, f * 2);
            }
            return outShorts;
        }
        final double ratio = (double) (inFrames - 1) / (double) Math.max(1, outFrames - 1);
        final short[] frameA = new short[2];
        final short[] frameB = new short[2];
        for (int f = 0; f < outFrames; f++) {
            final double pos = (outFrames == 1) ? 0.0 : f * ratio;
            final int i0 = Math.min(inFrames - 1, (int) Math.floor(pos));
            final int i1 = Math.min(inFrames - 1, i0 + 1);
            final double frac = pos - i0;
            mixFrameToStereo(src, i0 * srcChannels, srcChannels, frameA, 0);
            if (i0 == i1) {
                out[f * 2] = frameA[0];
                out[f * 2 + 1] = frameA[1];
            } else {
                mixFrameToStereo(src, i1 * srcChannels, srcChannels, frameB, 0);
                out[f * 2] = clampShort(Math.round(frameA[0] + (frameB[0] - frameA[0]) * frac));
                out[f * 2 + 1] = clampShort(Math.round(frameA[1] + (frameB[1] - frameA[1]) * frac));
            }
        }
        return outShorts;
    }

    private static void mixFrameToStereo(
            short[] src, int base, int channels, short[] dst, int dstOffset) {
        if (channels == 1) {
            final short v = src[base];
            dst[dstOffset] = v;
            dst[dstOffset + 1] = v;
            return;
        }
        if (channels == 2) {
            dst[dstOffset] = src[base];
            dst[dstOffset + 1] = src[base + 1];
            return;
        }
        // Standard ITU-R downmix for 3+ channels (FL, FR, C, [LFE], SL, SR, ...).
        double left = src[base];
        double right = src[base + 1];
        final double center = src[base + 2] * 0.7071;
        left += center;
        right += center;
        if (channels >= 6) {
            left += src[base + 4] * 0.5;
            right += src[base + 5] * 0.5;
        }
        dst[dstOffset] = clampShort(Math.round(left * 0.7071));
        dst[dstOffset + 1] = clampShort(Math.round(right * 0.7071));
    }

    private static short clampShort(long v) {
        if (v > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (v < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        return (short) v;
    }

    /**
     * Handles either direct AAC sample passthrough or decoded PCM16/Float transcoding into
     * {@link Mp4BakeEncoder} batched alongside the video pipeline.
     */
    private static final class AudioPump implements AutoCloseable {
        private final MediaExtractor extractor;
        private final Mp4BakeEncoder encoder;
        private final boolean passthrough;
        private final long maxDurationUs;
        private final MediaCodec decoder;
        private ByteBuffer passthroughBuf;
        private final MediaCodec.BufferInfo bufInfo = new MediaCodec.BufferInfo();
        private boolean usable;
        private boolean extractorEos = false;
        private boolean decoderEos = false;
        private long audioAnchorPtsUs = Long.MIN_VALUE;
        private long lastAudioRelPtsUs = Long.MIN_VALUE;
        private int inSampleRate;
        private int inChannels;
        private int inPcmEncoding = AudioFormat.ENCODING_PCM_16BIT;
        private short[] pcmScratch = new short[0];
        private short[] resampleScratch = new short[0];
        private final StreamingStereoResampler resampler = new StreamingStereoResampler();

        AudioPump(
                MediaExtractor extractor,
                MediaFormat trackFormat,
                Mp4BakeEncoder encoder,
                long maxDurationUs) {
            this.extractor = extractor;
            this.encoder = encoder;
            this.passthrough = encoder.isAudioPassthrough();
            this.maxDurationUs = maxDurationUs;
            this.inSampleRate = VideoBakeProbe.getFormatInt(
                    trackFormat, MediaFormat.KEY_SAMPLE_RATE, OUTPUT_AUDIO_SAMPLE_RATE);
            this.inChannels = VideoBakeProbe.getFormatInt(
                    trackFormat, MediaFormat.KEY_CHANNEL_COUNT, OUTPUT_AUDIO_CHANNELS);

            if (passthrough) {
                this.decoder = null;
                final int hinted = VideoBakeProbe.getFormatInt(
                        trackFormat, MediaFormat.KEY_MAX_INPUT_SIZE, PASSTHROUGH_MIN_BUF);
                final int cap = Math.max(PASSTHROUGH_MIN_BUF, Math.min(PASSTHROUGH_MAX_BUF, hinted));
                this.passthroughBuf = ByteBuffer.allocateDirect(cap);
                this.usable = true;
            } else {
                this.passthroughBuf = null;
                MediaCodec created = null;
                try {
                    final String mime = trackFormat.getString(MediaFormat.KEY_MIME);
                    if (mime != null && !mime.isEmpty()) {
                        created = MediaCodec.createDecoderByType(mime);
                        created.configure(trackFormat, null, null, 0);
                        created.start();
                    }
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "Audio decoder setup failed; continuing without audio: " + e.getMessage());
                    if (created != null) {
                        try {
                            created.release();
                        } catch (RuntimeException ignored) {
                            // Best-effort cleanup.
                        }
                        created = null;
                    }
                }
                this.decoder = created;
                this.usable = (created != null);
            }
        }

        boolean isUsable() {
            return usable;
        }

        boolean shouldPump(long videoRelPtsUs, Mp4BakeEncoder enc) {
            if (!usable || decoderEos) {
                return false;
            }
            if (passthrough && !enc.isMuxerStarted()) {
                return false;
            }
            return lastAudioRelPtsUs == Long.MIN_VALUE
                    || (videoRelPtsUs + AUDIO_REFILL_TRIGGER_US) >= lastAudioRelPtsUs;
        }

        void pumpUpTo(long videoBasePtsUs, long targetRelPtsUs, AtomicBoolean cancelled)
                throws IOException {
            if (!usable || decoderEos) {
                return;
            }
            final long limitUs = Math.min(targetRelPtsUs, maxDurationUs);
            if (passthrough) {
                pumpPassthrough(videoBasePtsUs, limitUs, false, cancelled);
            } else {
                pumpTranscode(videoBasePtsUs, limitUs, false, cancelled);
            }
        }

        void finishUpTo(long videoBasePtsUs, long finalRelPtsUs, AtomicBoolean cancelled)
                throws IOException {
            if (!usable) {
                return;
            }
            final long limitUs = Math.min(finalRelPtsUs, maxDurationUs);
            if (passthrough) {
                pumpPassthrough(videoBasePtsUs, limitUs, true, cancelled);
                encoder.finishPassthroughAudio();
            } else {
                pumpTranscode(videoBasePtsUs, limitUs, true, cancelled);
            }
        }

        private void ensurePassthroughCapacity(long sampleSizeHint) {
            if (sampleSizeHint <= passthroughBuf.capacity()) {
                return;
            }
            final int needed = (int) Math.min(PASSTHROUGH_MAX_BUF, Math.max(sampleSizeHint, PASSTHROUGH_MIN_BUF));
            if (needed > passthroughBuf.capacity()) {
                passthroughBuf = ByteBuffer.allocateDirect(needed);
            }
        }

        private void pumpPassthrough(
                long videoBasePtsUs, long limitUs, boolean drainToLimit, AtomicBoolean cancelled)
                throws IOException {
            int guard = 0;
            while (!extractorEos && !cancelled.get()) {
                if (!drainToLimit && lastAudioRelPtsUs >= limitUs) {
                    return;
                }
                if (!drainToLimit && ++guard > 128) {
                    return;
                }
                final long sampleSizeHint = extractor.getSampleSize();
                if (sampleSizeHint > PASSTHROUGH_MAX_BUF) {
                    extractorEos = true;
                    decoderEos = true;
                    return;
                }
                if (sampleSizeHint > 0L) {
                    ensurePassthroughCapacity(sampleSizeHint);
                }
                passthroughBuf.clear();
                final int size = extractor.readSampleData(passthroughBuf, 0);
                if (size < 0) {
                    extractorEos = true;
                    decoderEos = true;
                    return;
                }
                final long samplePtsUs = extractor.getSampleTime();
                if (audioAnchorPtsUs == Long.MIN_VALUE) {
                    audioAnchorPtsUs = resolveAudioAnchorPtsUs(videoBasePtsUs, samplePtsUs);
                }
                if (samplePtsUs < audioAnchorPtsUs) {
                    extractor.advance();
                    continue;
                }
                final long relPtsUs = samplePtsUs - audioAnchorPtsUs;
                if (relPtsUs > maxDurationUs || (drainToLimit && relPtsUs > limitUs)) {
                    extractorEos = true;
                    decoderEos = true;
                    return;
                }
                final int codecFlags = SeamlessVideoLooper.mapSampleFlagsToCodecFlags(
                        extractor.getSampleFlags());
                if (codecFlags < 0) {
                    extractorEos = true;
                    decoderEos = true;
                    return;
                }
                bufInfo.set(0, size, relPtsUs, codecFlags);
                encoder.writePassthroughAudioSample(passthroughBuf, bufInfo);
                lastAudioRelPtsUs = relPtsUs;
                extractor.advance();
            }
        }

        private void pumpTranscode(
                long videoBasePtsUs, long limitUs, boolean drainToEos, AtomicBoolean cancelled)
                throws IOException {
            final long deadlineNs = drainToEos ? System.nanoTime() + 8_000_000_000L : 0L;
            int guard = 0;
            while (!decoderEos && !cancelled.get()) {
                if (drainToEos && System.nanoTime() >= deadlineNs) {
                    decoderEos = true;
                    return;
                }
                if (!drainToEos && (lastAudioRelPtsUs >= limitUs || ++guard > 48)) {
                    return;
                }

                if (!extractorEos) {
                    final int inIdx = decoder.dequeueInputBuffer(drainToEos ? AUDIO_DRAIN_TIMEOUT_US : 0L);
                    if (inIdx >= 0) {
                        final ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                        if (inBuf == null) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, 0);
                        } else {
                            inBuf.clear();
                            final int size = extractor.readSampleData(inBuf, 0);
                            if (size < 0) {
                                decoder.queueInputBuffer(
                                        inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                extractorEos = true;
                            } else {
                                final long samplePtsUs = extractor.getSampleTime();
                                if (audioAnchorPtsUs == Long.MIN_VALUE) {
                                    audioAnchorPtsUs = resolveAudioAnchorPtsUs(videoBasePtsUs, samplePtsUs);
                                }
                                final long relPtsUs = samplePtsUs - audioAnchorPtsUs;
                                if (relPtsUs > maxDurationUs || (drainToEos && relPtsUs > limitUs)) {
                                    decoder.queueInputBuffer(
                                            inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    extractorEos = true;
                                } else {
                                    decoder.queueInputBuffer(inIdx, 0, size, samplePtsUs, 0);
                                    extractor.advance();
                                }
                            }
                        }
                    }
                }

                final int outIdx = decoder.dequeueOutputBuffer(
                        bufInfo, drainToEos ? AUDIO_DRAIN_TIMEOUT_US : 0L);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    final MediaFormat outFmt = decoder.getOutputFormat();
                    final int nextRate = VideoBakeProbe.getFormatInt(
                            outFmt, MediaFormat.KEY_SAMPLE_RATE, inSampleRate);
                    final int nextChannels = VideoBakeProbe.getFormatInt(
                            outFmt, MediaFormat.KEY_CHANNEL_COUNT, inChannels);
                    if (nextRate != inSampleRate || nextChannels != inChannels) {
                        resampler.reset();
                    }
                    inSampleRate = nextRate;
                    inChannels = nextChannels;
                    inPcmEncoding = VideoBakeProbe.getFormatInt(
                            outFmt, MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
                    continue;
                }
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!drainToEos) {
                        return;
                    }
                    continue;
                }
                if (outIdx < 0) {
                    continue;
                }

                final boolean isEos = (bufInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                try {
                    if (bufInfo.size > 0) {
                        final ByteBuffer outBuf = decoder.getOutputBuffer(outIdx);
                        if (outBuf != null) {
                            final long relPtsUs = audioAnchorPtsUs == Long.MIN_VALUE
                                    ? 0L
                                    : bufInfo.presentationTimeUs - audioAnchorPtsUs;
                            if (relPtsUs >= 0L && relPtsUs <= maxDurationUs
                                    && (!drainToEos || relPtsUs <= limitUs)) {
                                outBuf.position(bufInfo.offset);
                                outBuf.limit(bufInfo.offset + bufInfo.size);
                                final ByteBuffer slice = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN);
                                final int neededShorts = pcmShortCapacityFor(bufInfo.size, inPcmEncoding);
                                if (pcmScratch.length < neededShorts) {
                                    pcmScratch = new short[neededShorts];
                                }
                                final int shortCount = decodePcmToShorts(
                                        slice, bufInfo.size, inPcmEncoding, pcmScratch);
                                final int maxOutShorts =
                                        resampler.maxOutputShorts(shortCount, inSampleRate, inChannels);
                                if (maxOutShorts > 0) {
                                    if (resampleScratch.length < maxOutShorts) {
                                        resampleScratch = new short[maxOutShorts];
                                    }
                                    final int written = resampler.resampleToStereo48k(
                                            pcmScratch, shortCount, inSampleRate, inChannels, resampleScratch);
                                    if (written > 0) {
                                        encoder.feedAudioPcm16(resampleScratch, written);
                                    }
                                }
                                lastAudioRelPtsUs = relPtsUs;
                            }
                        }
                    }
                } finally {
                    decoder.releaseOutputBuffer(outIdx, false);
                }
                if (isEos) {
                    decoderEos = true;
                    return;
                }
            }
        }

        @Override
        public void close() {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
                try {
                    decoder.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
        }
    }
}
