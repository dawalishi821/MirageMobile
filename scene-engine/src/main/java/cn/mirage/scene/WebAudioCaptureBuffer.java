package cn.mirage.scene;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Disk-backed 48 kHz stereo PCM16 capture buffer and multi-context resampler/mixer for offline
 * {@code web} wallpaper audio baking.
 */
final class WebAudioCaptureBuffer {
    static final int TARGET_SAMPLE_RATE = 48_000;
    static final int CHANNELS = 2;
    static final int BYTES_PER_FRAME = CHANNELS * 2;
    private static final int MAX_BASE64_LEN = 512 * 1024;
    private static final int MAX_CONTEXTS = 16;
    private static final long DRIFT_REANCHOR_FRAMES = TARGET_SAMPLE_RATE / 4;
    private static final long MULTI_CTX_MIX_LAG_FRAMES = 4_096L;
    private static final int ZERO_CHUNK_BYTES = 8_192;
    private static final byte[] ZERO_CHUNK = new byte[ZERO_CHUNK_BYTES];

    private static final class ContextStream {
        long nextWriteFrame = -1L;
        int lastSrcRate = 0;
        boolean hasPrev = false;
        short prevL = 0;
        short prevR = 0;
        double fracPos = 0.0;
    }

    private final Object lock = new Object();
    private final File backingFile;
    private final RandomAccessFile raf;
    private final long maxFrames;
    private final Map<Integer, ContextStream> streams = new HashMap<>();

    private volatile boolean armed = false;
    private volatile boolean closed = false;
    private long armTimeNs = 0L;
    private long totalFramesWritten = 0L;
    private volatile boolean nonSilentSeen = false;
    private byte[] readScratch = new byte[0];
    private short[] decodeScratch = new short[0];
    private short[] resampleScratch = new short[0];
    private byte[] writeScratch = new byte[0];
    private byte[] mixScratch = new byte[0];

    WebAudioCaptureBuffer(File backingFile, long maxFrames) throws IOException {
        if (backingFile == null) {
            throw new IOException(SceneLocale.tr("音频缓存文件为空", "Audio backing file is null"));
        }
        final File parent = backingFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException(SceneLocale.tr("创建音频缓存目录失败", "Failed to create audio backing directory"));
        }
        this.backingFile = backingFile;
        this.maxFrames = Math.max(0L, maxFrames);
        final RandomAccessFile opened = new RandomAccessFile(backingFile, "rw");
        try {
            opened.setLength(0L);
        } catch (IOException | RuntimeException e) {
            try {
                opened.close();
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
            throw e;
        }
        this.raf = opened;
    }

    void resetAndArm(long nowNs) throws IOException {
        synchronized (lock) {
            if (closed) {
                return;
            }
            raf.setLength(0L);
            totalFramesWritten = 0L;
            nonSilentSeen = false;
            streams.clear();
            armTimeNs = nowNs;
            armed = true;
        }
    }

    void disarm() {
        synchronized (lock) {
            armed = false;
        }
    }

    void onBase64Pcm16(int ctxId, int sampleRate, String base64Pcm16, long nowNs) {
        if (!armed
                || closed
                || base64Pcm16 == null
                || base64Pcm16.isEmpty()
                || base64Pcm16.length() > MAX_BASE64_LEN
                || sampleRate < 8_000
                || sampleRate > 192_000) {
            return;
        }
        final byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64Pcm16);
        } catch (IllegalArgumentException ignored) {
            return;
        }
        final int inFrames = raw.length / BYTES_PER_FRAME;
        if (inFrames <= 0) {
            return;
        }
        final int inShortCount = inFrames * CHANNELS;

        synchronized (lock) {
            if (!armed || closed || maxFrames <= 0L) {
                return;
            }
            if (decodeScratch.length < inShortCount) {
                decodeScratch = new short[inShortCount];
            }
            final short[] inShorts = decodeScratch;
            for (int i = 0, b = 0; i < inShortCount; i++, b += 2) {
                final int lo = raw[b] & 0xff;
                final int hi = raw[b + 1];
                inShorts[i] = (short) ((hi << 8) | lo);
            }
            ContextStream stream = streams.get(ctxId);
            if (stream == null) {
                if (streams.size() >= MAX_CONTEXTS) {
                    return;
                }
                stream = new ContextStream();
                streams.put(ctxId, stream);
            }
            if (stream.lastSrcRate != sampleRate) {
                stream.hasPrev = false;
                stream.fracPos = 0.0;
                stream.lastSrcRate = sampleRate;
            }

            final short[] outShorts;
            final int outFrames;
            if (sampleRate == TARGET_SAMPLE_RATE) {
                outShorts = inShorts;
                outFrames = inFrames;
            } else {
                outFrames = resampleToTargetLocked(stream, inShorts, inFrames, sampleRate);
                if (outFrames <= 0) {
                    return;
                }
                outShorts = resampleScratch;
            }

            final long wallEndFrame = Math.max(
                    0L,
                    Math.round((nowNs - armTimeNs) * (double) TARGET_SAMPLE_RATE / 1_000_000_000.0));
            final long wallStartFrame = Math.max(0L, wallEndFrame - outFrames);
            if (stream.nextWriteFrame < 0L) {
                if (streams.size() == 1
                        && totalFramesWritten == 0L
                        && wallStartFrame <= DRIFT_REANCHOR_FRAMES) {
                    stream.nextWriteFrame = 0L;
                } else {
                    stream.nextWriteFrame = wallStartFrame;
                }
            } else if (wallStartFrame - stream.nextWriteFrame > DRIFT_REANCHOR_FRAMES) {
                stream.nextWriteFrame = wallStartFrame;
            }

            final long startFrame = stream.nextWriteFrame;
            if (startFrame >= maxFrames) {
                return;
            }
            final int writableFrames = (int) Math.min(outFrames, maxFrames - startFrame);
            if (writableFrames <= 0) {
                return;
            }

            try {
                writeOrMixFramesLocked(startFrame, outShorts, writableFrames);
            } catch (IOException ignored) {
                return;
            }

            if (!nonSilentSeen) {
                final int checkLimit = writableFrames * CHANNELS;
                for (int i = 0; i < checkLimit; i++) {
                    if (outShorts[i] != 0) {
                        nonSilentSeen = true;
                        break;
                    }
                }
            }

            stream.nextWriteFrame = startFrame + writableFrames;
            totalFramesWritten = Math.max(totalFramesWritten, startFrame + writableFrames);
        }
    }

    int readFrames(long startFrame, short[] dst, int frameCount) throws IOException {
        if (dst == null || frameCount <= 0) {
            return 0;
        }
        final int neededShorts = frameCount * CHANNELS;
        if (dst.length < neededShorts) {
            throw new IllegalArgumentException("dst too small: " + dst.length + " < " + neededShorts);
        }
        synchronized (lock) {
            if (closed || startFrame >= totalFramesWritten) {
                Arrays.fill(dst, 0, neededShorts, (short) 0);
                return frameCount;
            }
            final long clampedStart = Math.max(0L, startFrame);
            final int readable = (int) Math.min(frameCount, totalFramesWritten - clampedStart);
            if (readable > 0) {
                final int byteCount = readable * BYTES_PER_FRAME;
                if (readScratch.length < byteCount) {
                    readScratch = new byte[byteCount];
                }
                final byte[] buf = readScratch;
                raf.seek(clampedStart * BYTES_PER_FRAME);
                raf.readFully(buf, 0, byteCount);
                final int validShorts = readable * CHANNELS;
                for (int i = 0, b = 0; i < validShorts; i++, b += 2) {
                    final int lo = buf[b] & 0xff;
                    final int hi = buf[b + 1];
                    dst[i] = (short) ((hi << 8) | lo);
                }
                if (validShorts < neededShorts) {
                    Arrays.fill(dst, validShorts, neededShorts, (short) 0);
                }
            } else {
                Arrays.fill(dst, 0, neededShorts, (short) 0);
            }
            return frameCount;
        }
    }

    long getSafeDrainableFrames() {
        synchronized (lock) {
            if (streams.size() > 1) {
                return Math.max(0L, totalFramesWritten - MULTI_CTX_MIX_LAG_FRAMES);
            }
            return totalFramesWritten;
        }
    }

    long getTotalFramesWritten() {
        synchronized (lock) {
            return totalFramesWritten;
        }
    }

    boolean hasNonSilentAudio() {
        return nonSilentSeen;
    }

    void closeAndDelete() {
        synchronized (lock) {
            armed = false;
            closed = true;
            try {
                raf.close();
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
            if (backingFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                backingFile.delete();
            }
        }
    }

    private int resampleToTargetLocked(
            ContextStream stream, short[] inShorts, int inFrames, int srcRate) {
        final double step = (double) srcRate / (double) TARGET_SAMPLE_RATE;
        final int estimated = (int) Math.ceil((inFrames + 2.0) / step) + 4;
        final int neededShorts = estimated * CHANNELS;
        if (resampleScratch.length < neededShorts) {
            resampleScratch = new short[neededShorts];
        }
        final short[] tmp = resampleScratch;
        int outCount = 0;
        double pos = stream.hasPrev ? stream.fracPos : 0.0;
        if (stream.hasPrev && pos < -1.0) {
            pos = -1.0;
        }
        while (pos < inFrames - 1e-9) {
            final short l;
            final short r;
            if (pos < 0.0) {
                if (!stream.hasPrev) {
                    pos += step;
                    continue;
                }
                final double t = pos + 1.0;
                l = clampPcm16(stream.prevL + (inShorts[0] - stream.prevL) * t);
                r = clampPcm16(stream.prevR + (inShorts[1] - stream.prevR) * t);
            } else {
                final int i0 = (int) pos;
                final int i1 = i0 + 1;
                if (i1 >= inFrames) {
                    break;
                }
                final double t = pos - i0;
                final int b0 = i0 * CHANNELS;
                final int b1 = i1 * CHANNELS;
                l = clampPcm16(inShorts[b0] + (inShorts[b1] - inShorts[b0]) * t);
                r = clampPcm16(inShorts[b0 + 1] + (inShorts[b1 + 1] - inShorts[b0 + 1]) * t);
            }
            final int outBase = outCount * CHANNELS;
            tmp[outBase] = l;
            tmp[outBase + 1] = r;
            outCount++;
            pos += step;
        }
        final int lastBase = (inFrames - 1) * CHANNELS;
        stream.prevL = inShorts[lastBase];
        stream.prevR = inShorts[lastBase + 1];
        stream.hasPrev = true;
        stream.fracPos = pos - inFrames;
        return outCount;
    }

    private void writeOrMixFramesLocked(long startFrame, short[] src, int frameCount)
            throws IOException {
        if (startFrame > totalFramesWritten) {
            zeroFillGapLocked(totalFramesWritten, startFrame);
            writeRawFramesLocked(startFrame, src, 0, frameCount);
            return;
        }
        if (startFrame == totalFramesWritten) {
            writeRawFramesLocked(startFrame, src, 0, frameCount);
            return;
        }
        final int overlapFrames = (int) Math.min(frameCount, totalFramesWritten - startFrame);
        if (overlapFrames > 0) {
            final int overlapBytes = overlapFrames * BYTES_PER_FRAME;
            if (mixScratch.length < overlapBytes) {
                mixScratch = new byte[overlapBytes];
            }
            final byte[] mixBuf = mixScratch;
            raf.seek(startFrame * BYTES_PER_FRAME);
            raf.readFully(mixBuf, 0, overlapBytes);
            final int overlapShorts = overlapFrames * CHANNELS;
            for (int i = 0, b = 0; i < overlapShorts; i++, b += 2) {
                final int lo = mixBuf[b] & 0xff;
                final int hi = mixBuf[b + 1];
                final int existing = (short) ((hi << 8) | lo);
                final int summed = Math.max(-32768, Math.min(32767, existing + src[i]));
                mixBuf[b] = (byte) (summed & 0xff);
                mixBuf[b + 1] = (byte) ((summed >> 8) & 0xff);
            }
            raf.seek(startFrame * BYTES_PER_FRAME);
            raf.write(mixBuf, 0, overlapBytes);
        }
        final int tailFrames = frameCount - overlapFrames;
        if (tailFrames > 0) {
            writeRawFramesLocked(startFrame + overlapFrames, src, overlapFrames, tailFrames);
        }
    }

    private void zeroFillGapLocked(long fromFrame, long toFrame) throws IOException {
        long remainingBytes = (toFrame - fromFrame) * BYTES_PER_FRAME;
        if (remainingBytes <= 0L) {
            return;
        }
        raf.seek(fromFrame * BYTES_PER_FRAME);
        while (remainingBytes > 0L) {
            final int n = (int) Math.min(ZERO_CHUNK.length, remainingBytes);
            raf.write(ZERO_CHUNK, 0, n);
            remainingBytes -= n;
        }
    }

    private void writeRawFramesLocked(long startFrame, short[] src, int srcFrameOffset, int frameCount)
            throws IOException {
        final int byteCount = frameCount * BYTES_PER_FRAME;
        if (writeScratch.length < byteCount) {
            writeScratch = new byte[byteCount];
        }
        final byte[] out = writeScratch;
        final int shortOffset = srcFrameOffset * CHANNELS;
        final int totalShorts = frameCount * CHANNELS;
        for (int i = 0, b = 0; i < totalShorts; i++, b += 2) {
            final short v = src[shortOffset + i];
            out[b] = (byte) (v & 0xff);
            out[b + 1] = (byte) ((v >> 8) & 0xff);
        }
        raf.seek(startFrame * BYTES_PER_FRAME);
        raf.write(out, 0, byteCount);
    }

    private static short clampPcm16(double sample) {
        final long rounded = Math.round(sample);
        if (rounded >= 32767L) {
            return 32767;
        }
        if (rounded <= -32768L) {
            return -32768;
        }
        return (short) rounded;
    }
}
