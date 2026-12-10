package cn.mirage.scene;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Deterministic offline Vulkan baker for Wallpaper Engine {@code scene} wallpapers.
 *
 * <p>Uses a zero-copy Vulkan-to-AHardwareBuffer-to-EGL/MediaCodec 2-thread producer/consumer
 * pipeline whenever supported by the device, with automatic fallback to a 2-slot pipelined CPU
 * readback path.
 */
final class SceneWallpaperBaker {
    interface ProgressCallback {
        void onProgress(String state, int progress, int total, String message);
    }

    private static final String TAG = "MirageScene.Bake";
    private static final int SAMPLE_RATE = 48_000;
    private static final int AUDIO_BATCH_FRAMES = 4_096;
    private static final int AUDIO_BATCH_SHORTS = AUDIO_BATCH_FRAMES * 2;
    private static final int BAKE_ERR_CANCELLED = -5;
    private static final int AHB_PRESENT_ERROR = -2;
    private static final long QUEUE_POLL_MS = 50L;
    private static final long PREVIEW_JOIN_TIMEOUT_MS = 5_000L;

    private static final class AhbSlotToken {
        final int slot;
        int releaseFenceFd;

        AhbSlotToken(int slot, int releaseFenceFd) {
            this.slot = slot;
            this.releaseFenceFd = releaseFenceFd;
        }
    }

    private static final class AhbFramePacket {
        final boolean poison;
        final boolean finishEncoder;
        final int frameIndex;
        final long ptsNs;
        final AhbSlotToken token;
        int vkSyncFd;
        final int audioFrames;
        final int validAudioShorts;
        final short[] audioPcm;

        AhbFramePacket(
                boolean poison,
                boolean finishEncoder,
                int frameIndex,
                long ptsNs,
                AhbSlotToken token,
                int vkSyncFd,
                int audioFrames,
                int validAudioShorts,
                short[] audioPcm) {
            this.poison = poison;
            this.finishEncoder = finishEncoder;
            this.frameIndex = frameIndex;
            this.ptsNs = ptsNs;
            this.token = token;
            this.vkSyncFd = vkSyncFd;
            this.audioFrames = audioFrames;
            this.validAudioShorts = validAudioShorts;
            this.audioPcm = audioPcm;
        }

        static AhbFramePacket poison(boolean finishEncoder) {
            return new AhbFramePacket(true, finishEncoder, -1, 0L, null, -1, 0, 0, null);
        }
    }

    private static final class CpuFrameSlot {
        final ByteBuffer rgbaBuf;
        final short[] audioPcm;

        CpuFrameSlot(ByteBuffer rgbaBuf, short[] audioPcm) {
            this.rgbaBuf = rgbaBuf;
            this.audioPcm = audioPcm;
        }
    }

    private static final class CpuFramePacket {
        final boolean poison;
        final boolean finishEncoder;
        final int frameIndex;
        final long ptsUs;
        final CpuFrameSlot slot;
        final int audioFrames;
        final int validAudioShorts;

        CpuFramePacket(
                boolean poison,
                boolean finishEncoder,
                int frameIndex,
                long ptsUs,
                CpuFrameSlot slot,
                int audioFrames,
                int validAudioShorts) {
            this.poison = poison;
            this.finishEncoder = finishEncoder;
            this.frameIndex = frameIndex;
            this.ptsUs = ptsUs;
            this.slot = slot;
            this.audioFrames = audioFrames;
            this.validAudioShorts = validAudioShorts;
        }

        static CpuFramePacket poison(boolean finishEncoder) {
            return new CpuFramePacket(true, finishEncoder, -1, 0L, null, 0, 0);
        }
    }

    private SceneWallpaperBaker() {
    }

    /**
     * Returns warmup batch size as an exact multiple of {@code fps} (~1 second of simulation per
     * native batch) so progress stays responsive without sample-rounding drift across chunks.
     */
    static int computeWarmupChunkSize(int fps) {
        return Math.max(1, fps);
    }

    /** Computes deterministic 48kHz audio frame count for frame {@code globalFrameIndex}. */
    static int computeAudioFrameCount(int globalFrameIndex, int fps) {
        final int safeFps = Math.max(1, fps);
        final long prevSample = Math.round(globalFrameIndex * (double) SAMPLE_RATE / (double) safeFps);
        final long nextSample = Math.round((globalFrameIndex + 1) * (double) SAMPLE_RATE / (double) safeFps);
        return Math.max(0, (int) (nextSample - prevSample));
    }

    /** Computes effective bake FPS for telemetry logs. */
    static double computeEffectiveFps(int bakeFrames, long bakeMs) {
        if (bakeFrames <= 0 || bakeMs <= 0L) {
            return 0.0;
        }
        return (bakeFrames * 1000.0) / (double) bakeMs;
    }

    static boolean bake(
            Context context,
            WallpaperBakeConfig config,
            File videoOut,
            File previewOut,
            AtomicBoolean cancelled,
            ProgressCallback callback)
            throws IOException {
        if (!SceneNative.isAvailable()) {
            throw new IOException(SceneLocale.tr(
                    "当前设备不支持原生场景渲染引擎",
                    "This device does not support the native scene engine"));
        }
        final long totalStartMs = SystemClock.elapsedRealtime();
        final Context appCtx = context.getApplicationContext();
        final Context baseCtx = appCtx != null ? appCtx : context;
        final File assetsDir = SceneAssets.ensure(
                baseCtx,
                (done, total) -> {
                    if (callback != null && !cancelled.get()) {
                        final int pct = total > 0
                                ? (int) Math.min(100L, (done * 100L) / total)
                                : 0;
                        callback.onProgress(
                                WallpaperBakeState.STATE_PREPARING,
                                pct,
                                100,
                                SceneLocale.tr("正在准备渲染引擎资源…", "Preparing render engine assets…"));
                    }
                });
        if (cancelled.get()) {
            return false;
        }

        // Share SPIR-V / VkPipelineCache with live wallpaper & preview while isolating script storage.
        final File cacheDir = new File(baseCtx.getCacheDir(), "scene-cache");
        if (!cacheDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheDir.mkdirs();
        }
        final File scriptStorageDir = new File(
                new File(baseCtx.getCacheDir(), "scene-bake-cache"), "script-storage");
        if (!scriptStorageDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            scriptStorageDir.mkdirs();
        }

        final Map<String, String> overrides = ScenePropertyStore.load(
                context, ScenePropertyStore.sceneKey(config.getSourceId(), config.getSourcePath()));
        final String[] propKeys = new String[overrides.size()];
        final String[] propVals = new String[overrides.size()];
        int idx = 0;
        for (Map.Entry<String, String> entry : overrides.entrySet()) {
            propKeys[idx] = entry.getKey() != null ? entry.getKey() : "";
            propVals[idx] = entry.getValue() != null ? entry.getValue() : "";
            idx++;
        }

        final int fps = config.getFps();
        final boolean includeAudio = config.isIncludeAudio();
        final Mp4BakeEncoder.EncodeGeometry preGeometry =
                Mp4BakeEncoder.selectVideoEncoderGeometry(
                        config.getWidth(), config.getHeight(), fps, config.isUseHevc());
        final int[] renderDims = Mp4BakeEncoder.resolveLogicalRenderSize(
                config.getWidth(), config.getHeight(), preGeometry);
        final int width = renderDims[0];
        final int height = renderDims[1];
        if (width != config.getWidth() || height != config.getHeight()) {
            Log.i(TAG, "Scene bake matched encoder geometry: requested="
                    + config.getWidth() + "x" + config.getHeight()
                    + " -> render=" + width + "x" + height
                    + " (encoder=" + preGeometry.encodeWidth + "x" + preGeometry.encodeHeight
                    + ", rot90=" + preGeometry.rotate90 + ")");
        }

        DevicePerformanceProfile.syncNativeProfileForBake(baseCtx);
        final long handle = SceneNative.nativeBakeOpenEx(
                config.getSourcePath(),
                assetsDir.getAbsolutePath(),
                cacheDir.getAbsolutePath(),
                scriptStorageDir.getAbsolutePath(),
                width,
                height,
                fps,
                !includeAudio,
                config.getVolume(),
                config.getFillMode(),
                propKeys,
                propVals,
                config.getPositionX(),
                config.getPositionY(),
                true);
        if (handle == 0L) {
            throw new IOException(SceneLocale.tr(
                    "无法初始化离线场景烘焙会话",
                    "Failed to initialize offline scene bake session"));
        }

        Mp4BakeEncoder encoder = null;
        final AtomicReference<Mp4BakeEncoder> asyncEncoderRef = new AtomicReference<>(null);
        final AtomicReference<Throwable> encoderInitError = new AtomicReference<>(null);
        final AtomicReference<Thread> previewThreadRef = new AtomicReference<>(null);
        final int prevPriority = Process.getThreadPriority(Process.myTid());
        // Overlap MediaCodec/MediaMuxer cold start with Vulkan shader compilation & scene loading.
        final Thread encoderInitThread = new Thread(() -> {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
            } catch (RuntimeException ignored) {
                // Best-effort thread priority boost.
            }
            Mp4BakeEncoder enc = null;
            try {
                enc = new Mp4BakeEncoder(
                        videoOut,
                        width,
                        height,
                        fps,
                        config.getBitrateBps(),
                        includeAudio,
                        config.isUseHevc());
                enc.startWithoutEgl();
                asyncEncoderRef.set(enc);
                enc = null;
            } catch (Throwable t) {
                encoderInitError.set(t);
            } finally {
                if (enc != null) {
                    enc.release();
                }
            }
        }, "MirageBakeEncoderInit");
        encoderInitThread.start();
        try {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
            } catch (RuntimeException ignored) {
                // Best-effort thread priority boost.
            }
            if (callback != null) {
                callback.onProgress(
                        WallpaperBakeState.STATE_PREPARING,
                        0,
                        0,
                        SceneLocale.tr("正在加载场景并编译着色器…", "Loading scene and compiling shaders…"));
            }
            final long readyDeadlineMs = SystemClock.elapsedRealtime()
                    + DevicePerformanceProfile.sceneReadyTimeoutMs(baseCtx);
            while (!SceneNative.nativeBakeWaitReady(handle, 200)) {
                if (cancelled.get()) {
                    SceneNative.nativeBakeCancel(handle);
                    return false;
                }
                if (SceneNative.nativeBakeHasFailed(handle)) {
                    throw new IOException(SceneLocale.tr(
                            "离线场景渲染初始化失败",
                            "Offline scene renderer failed to initialize"));
                }
                if (SystemClock.elapsedRealtime() >= readyDeadlineMs) {
                    throw new IOException(SceneLocale.tr(
                            "场景加载超时，请重试",
                            "Scene loading timed out; please retry"));
                }
            }
            DevicePerformanceProfile.captureNativeGpuRenderer(baseCtx);
            if (cancelled.get()) {
                SceneNative.nativeBakeCancel(handle);
                return false;
            }

            joinUninterruptibly(encoderInitThread);
            if (cancelled.get()) {
                SceneNative.nativeBakeCancel(handle);
                return false;
            }
            rethrowIfNeeded(cancelled, encoderInitError.get(), null);
            encoder = asyncEncoderRef.getAndSet(null);
            if (encoder == null) {
                throw new IOException(SceneLocale.tr(
                        "初始化 MP4 编码器失败", "Failed to initialize MP4 encoder"));
            }

            final boolean effectiveAudio = includeAudio && SceneNative.nativeBakeHasAudio(handle);
            if (includeAudio && !effectiveAudio) {
                encoder.disableAudioTrack();
            }
            final int ahbSlots = SceneNative.nativeBakeAhbSlotCount(handle);
            final long prepareMs = SystemClock.elapsedRealtime() - totalStartMs;

            final double stepSec = 1.0 / (double) fps;
            final int warmupFrames = config.getWarmupSeconds() * fps;
            final int bakeFrames = config.getDurationSeconds() * fps;
            final int totalFrames = Math.max(1, warmupFrames + bakeFrames);
            final int previewFrame = Math.min(Math.max(0, bakeFrames / 2), Math.max(0, fps));
            final int reportInterval = Math.max(1, fps / 4);

            final long warmupStartMs = SystemClock.elapsedRealtime();
            if (warmupFrames > 0) {
                if (!runBatchedWarmup(
                        handle, warmupFrames, totalFrames, fps, stepSec, effectiveAudio, cancelled, callback)) {
                    return false;
                }
            }
            final long warmupMs = SystemClock.elapsedRealtime() - warmupStartMs;

            final long bakeStartMs = SystemClock.elapsedRealtime();
            final AtomicLong finalizeMsRef = new AtomicLong(0L);
            String mode = "cpu-pipelined";
            boolean usedAhb = false;
            if (ahbSlots >= 2) {
                usedAhb = runAhbPipelinedBake(
                        handle,
                        encoder,
                        ahbSlots,
                        width,
                        height,
                        fps,
                        stepSec,
                        warmupFrames,
                        bakeFrames,
                        totalFrames,
                        previewFrame,
                        reportInterval,
                        effectiveAudio,
                        previewOut,
                        cancelled,
                        callback,
                        previewThreadRef,
                        finalizeMsRef);
                if (usedAhb) {
                    mode = "ahb-zero-copy";
                }
            }
            if (!usedAhb) {
                runCpuPipelinedBake(
                        handle,
                        encoder,
                        width,
                        height,
                        fps,
                        stepSec,
                        warmupFrames,
                        bakeFrames,
                        totalFrames,
                        previewFrame,
                        reportInterval,
                        effectiveAudio,
                        previewOut,
                        cancelled,
                        callback,
                        previewThreadRef,
                        finalizeMsRef);
            }

            joinPreviewThread(previewThreadRef.get());
            final long endMs = SystemClock.elapsedRealtime();
            final long finalizeMs = finalizeMsRef.get();
            final long bakeOnlyMs = Math.max(0L, (endMs - bakeStartMs) - finalizeMs);
            final long totalMs = endMs - totalStartMs;
            if (!cancelled.get()) {
                Log.i(TAG, String.format(
                        Locale.US,
                        "Scene bake done: mode=%s codec=%s res=%dx%d fps=%d frames=%d audio=%b "
                                + "prepare=%dms warmup=%dms bake=%dms finalize=%dms total=%dms "
                                + "effFps=%.1f",
                        mode,
                        encoder.getActiveVideoMime(),
                        width,
                        height,
                        fps,
                        bakeFrames,
                        effectiveAudio,
                        prepareMs,
                        warmupMs,
                        bakeOnlyMs,
                        finalizeMs,
                        totalMs,
                        computeEffectiveFps(bakeFrames, bakeOnlyMs)));
            }
            return !cancelled.get();
        } finally {
            joinPreviewThread(previewThreadRef.get());
            joinUninterruptibly(encoderInitThread);
            if (cancelled.get()) {
                SceneNative.nativeBakeCancel(handle);
            }
            if (encoder != null) {
                encoder.release();
            }
            final Mp4BakeEncoder pendingEncoder = asyncEncoderRef.getAndSet(null);
            if (pendingEncoder != null && pendingEncoder != encoder) {
                pendingEncoder.release();
            }
            SceneNative.nativeBakeClose(handle);
            try {
                Process.setThreadPriority(prevPriority);
            } catch (RuntimeException ignored) {
                // Best-effort restore of worker thread priority.
            }
        }
    }

    private static boolean runBatchedWarmup(
            long handle,
            int warmupFrames,
            int totalFrames,
            int fps,
            double stepSec,
            boolean effectiveAudio,
            AtomicBoolean cancelled,
            ProgressCallback callback)
            throws IOException {
        final int chunkSize = computeWarmupChunkSize(fps);
        int done = 0;
        while (done < warmupFrames) {
            if (cancelled.get()) {
                SceneNative.nativeBakeCancel(handle);
                return false;
            }
            final int batch = Math.min(chunkSize, warmupFrames - done);
            final int rc = SceneNative.nativeBakeWarmup(
                    handle, batch, done * stepSec, stepSec, effectiveAudio, fps);
            if (cancelled.get() || rc == BAKE_ERR_CANCELLED) {
                return false;
            }
            if (rc < 0) {
                throw new IOException(SceneLocale.trf(
                        "场景预热渲染失败 (code=%d)", "Scene warmup render failed (code=%d)", rc));
            }
            done += batch;
            if (callback != null) {
                callback.onProgress(
                        WallpaperBakeState.STATE_WARMUP,
                        done,
                        totalFrames,
                        SceneLocale.trf(
                                "正在预热场景 (%d/%d)", "Warming up scene (%d/%d)", done, warmupFrames));
            }
        }
        return !cancelled.get();
    }

    private static boolean runAhbPipelinedBake(
            long handle,
            Mp4BakeEncoder encoder,
            int ahbSlots,
            int width,
            int height,
            int fps,
            double stepSec,
            int warmupFrames,
            int bakeFrames,
            int totalFrames,
            int previewFrame,
            int reportInterval,
            boolean effectiveAudio,
            File previewOut,
            AtomicBoolean cancelled,
            ProgressCallback callback,
            AtomicReference<Thread> previewThreadRef,
            AtomicLong finalizeMsRef)
            throws IOException {
        final int maxAudioFrames = (SAMPLE_RATE / Math.max(1, fps)) + 8;
        final ArrayBlockingQueue<AhbSlotToken> freeQueue = new ArrayBlockingQueue<>(ahbSlots);
        for (int i = 0; i < ahbSlots; i++) {
            freeQueue.add(new AhbSlotToken(i, -1));
        }
        final ArrayBlockingQueue<short[]> audioPool =
                effectiveAudio ? new ArrayBlockingQueue<>(ahbSlots + 2) : null;
        if (audioPool != null) {
            for (int i = 0; i < ahbSlots + 2; i++) {
                audioPool.add(new short[maxAudioFrames * 2]);
            }
        }
        final ArrayBlockingQueue<AhbFramePacket> readyQueue = new ArrayBlockingQueue<>(ahbSlots + 1);
        final CountDownLatch attachLatch = new CountDownLatch(1);
        final AtomicBoolean attachOk = new AtomicBoolean(false);
        final AtomicReference<Throwable> consumerError = new AtomicReference<>(null);
        final int[] previewDimsTarget = Mp4BakeEncoder.computePreviewSize(width, height);

        final Thread encodeThread = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
            boolean ok = false;
            try {
                ok = SceneNative.nativeBakeAttachAhbEncoder(
                        handle,
                        encoder.getInputSurface(),
                        encoder.getEncodeWidth(),
                        encoder.getEncodeHeight(),
                        encoder.isRotate90());
                attachOk.set(ok);
            } catch (Throwable t) {
                consumerError.compareAndSet(null, t);
            } finally {
                attachLatch.countDown();
            }
            if (!ok) {
                return;
            }
            try {
                final short[] audioBatchBuf = effectiveAudio
                        ? new short[AUDIO_BATCH_SHORTS + maxAudioFrames * 2]
                        : null;
                int audioBatchShorts = 0;
                while (true) {
                    final AhbFramePacket pkt = readyQueue.take();
                    if (pkt.poison) {
                        if (pkt.finishEncoder && !cancelled.get() && consumerError.get() == null) {
                            if (effectiveAudio && audioBatchBuf != null && audioBatchShorts > 0) {
                                encoder.feedAudioPcm16(audioBatchBuf, audioBatchShorts);
                                audioBatchShorts = 0;
                            }
                            finishEncoderWithProgress(encoder, totalFrames, callback, finalizeMsRef);
                        }
                        break;
                    }
                    if (cancelled.get() || consumerError.get() != null) {
                        closeAhbPacketSyncFd(pkt);
                        returnAhbSlot(freeQueue, pkt.token, -1);
                        returnAudioBuffer(audioPool, pkt.audioPcm);
                        continue;
                    }

                    ByteBuffer previewBuf = null;
                    int[] outPrevDims = null;
                    if (pkt.frameIndex == previewFrame && previewOut != null) {
                        try {
                            final int prevBytes = previewDimsTarget[0] * previewDimsTarget[1] * 4;
                            previewBuf = ByteBuffer.allocateDirect(prevBytes);
                            outPrevDims = new int[2];
                        } catch (OutOfMemoryError ignored) {
                            previewBuf = null;
                            outPrevDims = null;
                        }
                    }

                    final int syncFdIn = pkt.vkSyncFd;
                    pkt.vkSyncFd = -1;
                    final int nextReleaseFd = SceneNative.nativeBakePresentAhbFrame(
                            handle,
                            pkt.token.slot,
                            syncFdIn,
                            pkt.ptsNs,
                            previewBuf,
                            outPrevDims);
                    if (nextReleaseFd == AHB_PRESENT_ERROR) {
                        returnAhbSlot(freeQueue, pkt.token, -1);
                        returnAudioBuffer(audioPool, pkt.audioPcm);
                        consumerError.compareAndSet(null, new IOException(SceneLocale.tr(
                                "零拷贝视频帧提交失败 (EGL/AHB)",
                                "Zero-copy video frame submission failed (EGL/AHB)")));
                        continue;
                    }

                    // Return AHB slot immediately with release fence so Vulkan overlaps with codec drain.
                    returnAhbSlot(freeQueue, pkt.token, nextReleaseFd);

                    if (previewBuf != null && outPrevDims[0] > 0 && outPrevDims[1] > 0) {
                        spawnPreviewSave(
                                previewThreadRef, previewBuf, outPrevDims[0], outPrevDims[1], previewOut);
                    }

                    boolean flushAudioNow = false;
                    try {
                        encoder.drainOnce();
                        if (effectiveAudio
                                && audioBatchBuf != null
                                && pkt.audioFrames > 0
                                && pkt.audioPcm != null) {
                            final int expectedShorts = pkt.audioFrames * 2;
                            if (audioBatchShorts + expectedShorts > audioBatchBuf.length
                                    && audioBatchShorts > 0) {
                                encoder.feedAudioPcm16(audioBatchBuf, audioBatchShorts);
                                audioBatchShorts = 0;
                            }
                            audioBatchShorts = appendAudioChunk(
                                    audioBatchBuf,
                                    audioBatchShorts,
                                    pkt.audioPcm,
                                    pkt.audioFrames,
                                    pkt.validAudioShorts);
                            flushAudioNow = !encoder.isMuxerStarted()
                                    || audioBatchShorts >= AUDIO_BATCH_SHORTS;
                        }
                    } finally {
                        returnAudioBuffer(audioPool, pkt.audioPcm);
                    }
                    if (flushAudioNow && audioBatchBuf != null && audioBatchShorts > 0) {
                        encoder.feedAudioPcm16(audioBatchBuf, audioBatchShorts);
                        audioBatchShorts = 0;
                    }

                    emitBakingProgress(
                            callback,
                            cancelled,
                            pkt.frameIndex,
                            warmupFrames,
                            bakeFrames,
                            totalFrames,
                            reportInterval,
                            effectiveAudio);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                consumerError.compareAndSet(null, t);
            } finally {
                SceneNative.nativeBakeDetachAhbEncoder(handle);
            }
        }, "MirageBakeEncodeAhb");

        encodeThread.start();
        awaitLatchUninterruptibly(attachLatch);
        if (!attachOk.get()) {
            joinUninterruptibly(encodeThread);
            return false;
        }

        boolean completedNormally = false;
        Throwable producerError = null;
        final int[] syncFdOut = new int[1];
        try {
            for (int f = 0; f < bakeFrames; f++) {
                final AhbSlotToken token = pollFreeAhbToken(freeQueue, cancelled, consumerError);
                if (token == null) {
                    break;
                }
                if (cancelled.get() || consumerError.get() != null) {
                    closeTokenReleaseFd(token);
                    break;
                }
                final int audioFrames = effectiveAudio
                        ? computeAudioFrameCount(warmupFrames + f, fps)
                        : 0;
                final short[] audioPcm = (effectiveAudio && audioFrames > 0)
                        ? obtainAudioBuffer(audioPool, maxAudioFrames * 2)
                        : null;
                final double timeSec = (warmupFrames + f) * stepSec;
                final int releaseFdIn = token.releaseFenceFd;
                token.releaseFenceFd = -1;
                syncFdOut[0] = -1;

                final int rc = SceneNative.nativeBakeRenderAhbFrame(
                        handle, timeSec, stepSec, audioFrames, token.slot, releaseFdIn, audioPcm, syncFdOut);
                if (rc < 0) {
                    closeFdIfValid(syncFdOut[0]);
                    returnAudioBuffer(audioPool, audioPcm);
                    if (cancelled.get() || rc == BAKE_ERR_CANCELLED) {
                        break;
                    }
                    throw new IOException(SceneLocale.trf(
                            "场景离线渲染失败 (code=%d)", "Offline scene render failed (code=%d)", rc));
                }

                final long ptsNs = ((long) f * 1_000_000_000L) / (long) fps;
                final AhbFramePacket pkt = new AhbFramePacket(
                        false, false, f, ptsNs, token, syncFdOut[0], audioFrames, rc, audioPcm);
                if (!offerAhbPacket(readyQueue, pkt, cancelled, consumerError)) {
                    closeAhbPacketSyncFd(pkt);
                    returnAudioBuffer(audioPool, audioPcm);
                    break;
                }
            }
            if (!cancelled.get() && consumerError.get() == null) {
                completedNormally = true;
            }
        } catch (Throwable t) {
            producerError = t;
        } finally {
            enqueueAhbPoison(readyQueue, completedNormally && producerError == null);
            joinUninterruptibly(encodeThread);
            drainRemainingAhbQueues(readyQueue, freeQueue);
            SceneNative.nativeBakeFlush(handle);
        }

        rethrowIfNeeded(cancelled, producerError, consumerError.get());
        return true;
    }

    private static void runCpuPipelinedBake(
            long handle,
            Mp4BakeEncoder encoder,
            int width,
            int height,
            int fps,
            double stepSec,
            int warmupFrames,
            int bakeFrames,
            int totalFrames,
            int previewFrame,
            int reportInterval,
            boolean effectiveAudio,
            File previewOut,
            AtomicBoolean cancelled,
            ProgressCallback callback,
            AtomicReference<Thread> previewThreadRef,
            AtomicLong finalizeMsRef)
            throws IOException {
        final long rgbaBytesLong = (long) width * (long) height * 4L;
        if (rgbaBytesLong <= 0L || rgbaBytesLong > Integer.MAX_VALUE) {
            throw new IOException(SceneLocale.tr(
                    "烘焙帧缓冲尺寸超出限制", "Bake frame buffer size exceeds limit"));
        }
        final int rgbaBytes = (int) rgbaBytesLong;
        final int maxAudioFrames = (SAMPLE_RATE / Math.max(1, fps)) + 8;

        final ArrayBlockingQueue<CpuFrameSlot> freeQueue = new ArrayBlockingQueue<>(2);
        freeQueue.add(new CpuFrameSlot(
                ByteBuffer.allocateDirect(rgbaBytes),
                effectiveAudio ? new short[maxAudioFrames * 2] : null));
        try {
            freeQueue.add(new CpuFrameSlot(
                    ByteBuffer.allocateDirect(rgbaBytes),
                    effectiveAudio ? new short[maxAudioFrames * 2] : null));
        } catch (OutOfMemoryError ignored) {
            // Fall back cleanly to single-buffer mode if memory is tight (e.g. 4K on low-RAM device).
        }
        final ArrayBlockingQueue<CpuFramePacket> readyQueue = new ArrayBlockingQueue<>(3);
        final AtomicReference<Throwable> consumerError = new AtomicReference<>(null);

        final Thread encodeThread = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
            try {
                encoder.initEglOnCurrentThread();
                final short[] audioBatchBuf = effectiveAudio
                        ? new short[AUDIO_BATCH_SHORTS + maxAudioFrames * 2]
                        : null;
                int audioBatchShorts = 0;
                while (true) {
                    final CpuFramePacket pkt = readyQueue.take();
                    if (pkt.poison) {
                        if (pkt.finishEncoder && !cancelled.get() && consumerError.get() == null) {
                            if (effectiveAudio && audioBatchBuf != null && audioBatchShorts > 0) {
                                encoder.feedAudioPcm16(audioBatchBuf, audioBatchShorts);
                                audioBatchShorts = 0;
                            }
                            finishEncoderWithProgress(encoder, totalFrames, callback, finalizeMsRef);
                        }
                        break;
                    }
                    if (cancelled.get() || consumerError.get() != null) {
                        freeQueue.put(pkt.slot);
                        continue;
                    }
                    if (pkt.frameIndex == previewFrame && previewOut != null) {
                        saveCpuPreviewAsyncOrSync(
                                previewThreadRef, pkt.slot.rgbaBuf, width, height, previewOut);
                    }
                    encoder.drawRgbaFrame(pkt.slot.rgbaBuf, pkt.ptsUs);
                    boolean flushAudioNow = false;
                    if (effectiveAudio
                            && audioBatchBuf != null
                            && pkt.audioFrames > 0
                            && pkt.slot.audioPcm != null) {
                        final int expectedShorts = pkt.audioFrames * 2;
                        if (audioBatchShorts + expectedShorts > audioBatchBuf.length
                                && audioBatchShorts > 0) {
                            encoder.feedAudioPcm16(audioBatchBuf, audioBatchShorts);
                            audioBatchShorts = 0;
                        }
                        audioBatchShorts = appendAudioChunk(
                                audioBatchBuf,
                                audioBatchShorts,
                                pkt.slot.audioPcm,
                                pkt.audioFrames,
                                pkt.validAudioShorts);
                        flushAudioNow = !encoder.isMuxerStarted()
                                || audioBatchShorts >= AUDIO_BATCH_SHORTS;
                    }
                    freeQueue.put(pkt.slot);
                    if (flushAudioNow && audioBatchBuf != null && audioBatchShorts > 0) {
                        encoder.feedAudioPcm16(audioBatchBuf, audioBatchShorts);
                        audioBatchShorts = 0;
                    }
                    emitBakingProgress(
                            callback,
                            cancelled,
                            pkt.frameIndex,
                            warmupFrames,
                            bakeFrames,
                            totalFrames,
                            reportInterval,
                            effectiveAudio);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                consumerError.compareAndSet(null, t);
            } finally {
                encoder.releaseEglOnCurrentThread();
            }
        }, "MirageBakeEncodeCpu");

        encodeThread.start();
        boolean completedNormally = false;
        Throwable producerError = null;
        try {
            for (int f = 0; f < bakeFrames; f++) {
                final CpuFrameSlot slot = pollFreeCpuSlot(freeQueue, cancelled, consumerError);
                if (slot == null) {
                    break;
                }
                final int audioFrames = effectiveAudio
                        ? computeAudioFrameCount(warmupFrames + f, fps)
                        : 0;
                final double timeSec = (warmupFrames + f) * stepSec;
                slot.rgbaBuf.clear();
                final int rc = SceneNative.nativeBakeRenderFrame(
                        handle, timeSec, stepSec, audioFrames, slot.rgbaBuf, slot.audioPcm);
                if (rc < 0) {
                    if (cancelled.get() || rc == BAKE_ERR_CANCELLED) {
                        break;
                    }
                    throw new IOException(SceneLocale.trf(
                            "场景离线渲染失败 (code=%d)", "Offline scene render failed (code=%d)", rc));
                }
                final long ptsUs = ((long) f * 1_000_000L) / (long) fps;
                final CpuFramePacket pkt = new CpuFramePacket(
                        false, false, f, ptsUs, slot, audioFrames, rc);
                if (!offerCpuPacket(readyQueue, pkt, cancelled, consumerError)) {
                    break;
                }
            }
            if (!cancelled.get() && consumerError.get() == null) {
                completedNormally = true;
            }
        } catch (Throwable t) {
            producerError = t;
        } finally {
            enqueueCpuPoison(readyQueue, completedNormally && producerError == null);
            joinUninterruptibly(encodeThread);
            SceneNative.nativeBakeFlush(handle);
        }

        rethrowIfNeeded(cancelled, producerError, consumerError.get());
    }

    private static void finishEncoderWithProgress(
            Mp4BakeEncoder encoder,
            int totalFrames,
            ProgressCallback callback,
            AtomicLong finalizeMsRef)
            throws IOException {
        if (callback != null) {
            callback.onProgress(
                    WallpaperBakeState.STATE_FINALIZING,
                    totalFrames,
                    totalFrames,
                    SceneLocale.tr("正在封装 MP4 视频文件…", "Muxing MP4 video…"));
        }
        final long startMs = SystemClock.elapsedRealtime();
        encoder.finish();
        finalizeMsRef.set(SystemClock.elapsedRealtime() - startMs);
    }

    static int appendAudioChunk(
            short[] dst, int dstOffset, short[] src, int audioFrames, int validShortsRaw) {
        if (dst == null || src == null || audioFrames <= 0) {
            return dstOffset;
        }
        final int expectedShorts = audioFrames * 2;
        if (dstOffset < 0 || dstOffset + expectedShorts > dst.length) {
            throw new IllegalArgumentException(
                    "Audio batch destination overflow: offset=" + dstOffset
                            + " need=" + expectedShorts + " len=" + dst.length);
        }
        final int validShorts = Math.min(
                Math.max(0, validShortsRaw), Math.min(expectedShorts, src.length));
        if (validShorts > 0) {
            System.arraycopy(src, 0, dst, dstOffset, validShorts);
        }
        if (validShorts < expectedShorts) {
            Arrays.fill(dst, dstOffset + validShorts, dstOffset + expectedShorts, (short) 0);
        }
        return dstOffset + expectedShorts;
    }

    private static void emitBakingProgress(
            ProgressCallback callback,
            AtomicBoolean cancelled,
            int frameIndex,
            int warmupFrames,
            int bakeFrames,
            int totalFrames,
            int reportInterval,
            boolean effectiveAudio) {
        if (callback == null || cancelled.get()) {
            return;
        }
        if (frameIndex == 0 || (frameIndex + 1) % reportInterval == 0 || frameIndex + 1 == bakeFrames) {
            callback.onProgress(
                    WallpaperBakeState.STATE_BAKING,
                    warmupFrames + frameIndex + 1,
                    totalFrames,
                    effectiveAudio
                            ? SceneLocale.trf(
                                    "正在烘焙画面与音频 (%d/%d)",
                                    "Baking video and audio (%d/%d)",
                                    frameIndex + 1,
                                    bakeFrames)
                            : SceneLocale.trf(
                                    "正在烘焙画面 (%d/%d)",
                                    "Baking video (%d/%d)",
                                    frameIndex + 1,
                                    bakeFrames));
        }
    }

    private static void saveCpuPreviewAsyncOrSync(
            AtomicReference<Thread> previewThreadRef,
            ByteBuffer rgbaBuf,
            int width,
            int height,
            File previewOut) {
        try {
            final int bytes = width * height * 4;
            final ByteBuffer copy = ByteBuffer.allocateDirect(bytes);
            final ByteBuffer dup = rgbaBuf.duplicate();
            dup.position(0);
            dup.limit(bytes);
            copy.put(dup);
            copy.flip();
            spawnPreviewSave(previewThreadRef, copy, width, height, previewOut);
        } catch (OutOfMemoryError ignored) {
            Mp4BakeEncoder.saveRgbaTopDownJpeg(rgbaBuf, width, height, previewOut);
        }
    }

    private static void spawnPreviewSave(
            AtomicReference<Thread> previewThreadRef,
            ByteBuffer rgbaTopDown,
            int width,
            int height,
            File previewOut) {
        final Thread t = new Thread(
                () -> Mp4BakeEncoder.saveRgbaTopDownJpeg(rgbaTopDown, width, height, previewOut),
                "MirageBakePreview");
        t.setDaemon(true);
        previewThreadRef.set(t);
        t.start();
    }

    private static void joinPreviewThread(Thread previewThread) {
        if (previewThread == null) {
            return;
        }
        try {
            previewThread.join(PREVIEW_JOIN_TIMEOUT_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static AhbSlotToken pollFreeAhbToken(
            ArrayBlockingQueue<AhbSlotToken> freeQueue,
            AtomicBoolean cancelled,
            AtomicReference<Throwable> consumerError) {
        while (!cancelled.get() && consumerError.get() == null) {
            try {
                final AhbSlotToken tok = freeQueue.poll(QUEUE_POLL_MS, TimeUnit.MILLISECONDS);
                if (tok != null) {
                    return tok;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static boolean offerAhbPacket(
            ArrayBlockingQueue<AhbFramePacket> readyQueue,
            AhbFramePacket pkt,
            AtomicBoolean cancelled,
            AtomicReference<Throwable> consumerError) {
        while (!cancelled.get() && consumerError.get() == null) {
            try {
                if (readyQueue.offer(pkt, QUEUE_POLL_MS, TimeUnit.MILLISECONDS)) {
                    return true;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static void enqueueAhbPoison(
            ArrayBlockingQueue<AhbFramePacket> readyQueue, boolean finishEncoder) {
        final AhbFramePacket poison = AhbFramePacket.poison(finishEncoder);
        if (readyQueue.offer(poison)) {
            return;
        }
        while (true) {
            final AhbFramePacket dropped = readyQueue.poll();
            if (dropped != null) {
                closeAhbPacketSyncFd(dropped);
                if (dropped.token != null) {
                    closeTokenReleaseFd(dropped.token);
                }
            }
            if (readyQueue.offer(poison)) {
                return;
            }
        }
    }

    private static void drainRemainingAhbQueues(
            ArrayBlockingQueue<AhbFramePacket> readyQueue,
            ArrayBlockingQueue<AhbSlotToken> freeQueue) {
        AhbFramePacket pkt;
        while ((pkt = readyQueue.poll()) != null) {
            closeAhbPacketSyncFd(pkt);
            if (pkt.token != null) {
                closeTokenReleaseFd(pkt.token);
            }
        }
        AhbSlotToken tok;
        while ((tok = freeQueue.poll()) != null) {
            closeTokenReleaseFd(tok);
        }
    }

    private static void returnAhbSlot(
            ArrayBlockingQueue<AhbSlotToken> freeQueue, AhbSlotToken token, int releaseFenceFd) {
        if (token == null) {
            closeFdIfValid(releaseFenceFd);
            return;
        }
        token.releaseFenceFd = releaseFenceFd;
        if (!freeQueue.offer(token)) {
            closeTokenReleaseFd(token);
        }
    }

    private static short[] obtainAudioBuffer(ArrayBlockingQueue<short[]> pool, int size) {
        if (pool != null) {
            final short[] buf = pool.poll();
            if (buf != null && buf.length >= size) {
                return buf;
            }
        }
        return new short[size];
    }

    private static void returnAudioBuffer(ArrayBlockingQueue<short[]> pool, short[] buf) {
        if (pool != null && buf != null) {
            pool.offer(buf);
        }
    }

    private static void closeAhbPacketSyncFd(AhbFramePacket pkt) {
        if (pkt != null && pkt.vkSyncFd >= 0) {
            SceneNative.nativeBakeCloseFd(pkt.vkSyncFd);
            pkt.vkSyncFd = -1;
        }
    }

    private static void closeTokenReleaseFd(AhbSlotToken token) {
        if (token != null && token.releaseFenceFd >= 0) {
            SceneNative.nativeBakeCloseFd(token.releaseFenceFd);
            token.releaseFenceFd = -1;
        }
    }

    private static void closeFdIfValid(int fd) {
        if (fd >= 0) {
            SceneNative.nativeBakeCloseFd(fd);
        }
    }

    private static CpuFrameSlot pollFreeCpuSlot(
            ArrayBlockingQueue<CpuFrameSlot> freeQueue,
            AtomicBoolean cancelled,
            AtomicReference<Throwable> consumerError) {
        while (!cancelled.get() && consumerError.get() == null) {
            try {
                final CpuFrameSlot slot = freeQueue.poll(QUEUE_POLL_MS, TimeUnit.MILLISECONDS);
                if (slot != null) {
                    return slot;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static boolean offerCpuPacket(
            ArrayBlockingQueue<CpuFramePacket> readyQueue,
            CpuFramePacket pkt,
            AtomicBoolean cancelled,
            AtomicReference<Throwable> consumerError) {
        while (!cancelled.get() && consumerError.get() == null) {
            try {
                if (readyQueue.offer(pkt, QUEUE_POLL_MS, TimeUnit.MILLISECONDS)) {
                    return true;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static void enqueueCpuPoison(
            ArrayBlockingQueue<CpuFramePacket> readyQueue, boolean finishEncoder) {
        final CpuFramePacket poison = CpuFramePacket.poison(finishEncoder);
        if (readyQueue.offer(poison)) {
            return;
        }
        while (true) {
            readyQueue.poll();
            if (readyQueue.offer(poison)) {
                return;
            }
        }
    }

    private static void awaitLatchUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException ie) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinUninterruptibly(Thread thread) {
        boolean interrupted = false;
        while (thread.isAlive()) {
            try {
                thread.join();
            } catch (InterruptedException ie) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void rethrowIfNeeded(
            AtomicBoolean cancelled, Throwable producerError, Throwable consumerError)
            throws IOException {
        if (cancelled.get()) {
            return;
        }
        final Throwable err = producerError != null ? producerError : consumerError;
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
}
