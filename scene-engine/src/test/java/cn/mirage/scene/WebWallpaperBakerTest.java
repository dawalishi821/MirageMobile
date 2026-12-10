package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class WebWallpaperBakerTest {
    @Test
    public void canSustainRealtimeAvChecksRefreshRateAndMeasuredFps() {
        assertTrue(WebWallpaperBaker.canSustainRealtimeAv(30, 60.0f, 30.0));
        assertTrue(WebWallpaperBaker.canSustainRealtimeAv(30, 60.0f, 27.0));
        assertTrue(WebWallpaperBaker.canSustainRealtimeAv(60, 60.0f, 58.0));
        assertTrue(WebWallpaperBaker.canSustainRealtimeAv(60, 120.0f, 95.0));

        // Drops below 90% of target FPS -> must fall back to stepped CFR.
        assertFalse(WebWallpaperBaker.canSustainRealtimeAv(30, 60.0f, 26.5));
        assertFalse(WebWallpaperBaker.canSustainRealtimeAv(60, 60.0f, 45.0));
        // Target FPS exceeds VirtualDisplay refresh rate -> must fall back to stepped CFR.
        assertFalse(WebWallpaperBaker.canSustainRealtimeAv(60, 30.0f, 60.0));
        // Invalid inputs.
        assertFalse(WebWallpaperBaker.canSustainRealtimeAv(0, 60.0f, 60.0));
        assertFalse(WebWallpaperBaker.canSustainRealtimeAv(30, 60.0f, Double.NaN));
        assertFalse(WebWallpaperBaker.canSustainRealtimeAv(30, 60.0f, 0.0));
        // Invalid/zero vdHz defaults to 60 Hz floor.
        assertTrue(WebWallpaperBaker.canSustainRealtimeAv(30, 0.0f, 30.0));
    }

    @Test
    public void computePipelineTexUpdatesPreservesFifoAndDrainsOnlySurplus() {
        assertEquals(0, WebWallpaperBaker.computePipelineTexUpdates(5L, 5L, 1));
        assertEquals(0, WebWallpaperBaker.computePipelineTexUpdates(4L, 5L, 1));
        // 1 frame available, 1 dirty pending -> consume exactly 1.
        assertEquals(1, WebWallpaperBaker.computePipelineTexUpdates(6L, 5L, 1));
        // 2 frames available, 2 dirty pending (pipelined) -> consume ONLY 1 (keep #2 for next step).
        assertEquals(1, WebWallpaperBaker.computePipelineTexUpdates(7L, 5L, 2));
        // 3 frames available, 2 dirty pending -> 1 surplus stale buffer + 1 current = 2 updates.
        assertEquals(2, WebWallpaperBaker.computePipelineTexUpdates(8L, 5L, 2));
        // Large surplus is capped cleanly.
        assertEquals(9, WebWallpaperBaker.computePipelineTexUpdates(50L, 5L, 1));
    }

    @Test
    public void shimContainsPipelinedSteppingAndAudioProbeHelpers() {
        final String script = WebWallpaperBridge.buildDocumentStartScript(
                false, 0.8f, 60, 2, false, 1.0f, 0.5f, 0.5f, true, true, 0);
        assertTrue(script.contains("__mirageBakeAudioProbeState"));
        assertTrue(script.contains("__mirageBakeStartPipeline"));
        assertTrue(script.contains("__mirageBakeResume"));
        assertTrue(script.contains("__mirageBakeStopPipeline"));
        assertTrue(script.contains("__mirageBakeWarmupBatch"));
        assertTrue(script.contains("__bakeAudioThrottleFps"));
        assertTrue(script.contains("onBakeStepResult"));
    }

    @Test
    public void lowComputeTuningWidensStepTimeoutsAndDropsPass1ThrottleFps() {
        assertEquals(4_000L, WebWallpaperBaker.resolveStepJsTimeoutMs(false));
        assertEquals(8_000L, WebWallpaperBaker.resolveStepJsTimeoutMs(true));
        assertEquals(1_200L, WebWallpaperBaker.resolveStepFrameTimeoutMs(false));
        assertEquals(3_000L, WebWallpaperBaker.resolveStepFrameTimeoutMs(true));
        assertEquals(4, WebWallpaperBaker.resolveAudioThrottleFps(false));
        assertEquals(1, WebWallpaperBaker.resolveAudioThrottleFps(true));
    }

    @Test
    public void webAudioCaptureBufferReusesScratchAcrossVariableReads() throws Exception {
        final File tmp = Files.createTempFile("mirage-audio-test-", ".pcm").toFile();
        final WebAudioCaptureBuffer buf = new WebAudioCaptureBuffer(tmp, 48_000L);
        try {
            buf.resetAndArm(0L);
            final byte[] pcmBytes = new byte[1024 * 4];
            for (int i = 0; i < 1024; i++) {
                final short sample = (short) (1000 + i);
                final int off = i * 4;
                pcmBytes[off] = (byte) (sample & 0xff);
                pcmBytes[off + 1] = (byte) ((sample >> 8) & 0xff);
                pcmBytes[off + 2] = (byte) (sample & 0xff);
                pcmBytes[off + 3] = (byte) ((sample >> 8) & 0xff);
            }
            final String b64 = Base64.getEncoder().encodeToString(pcmBytes);
            buf.onBase64Pcm16(1, 48_000, b64, 21_000_000L);
            assertTrue(buf.hasNonSilentAudio());
            assertEquals(1024L, buf.getTotalFramesWritten());

            final short[] small = new short[160 * 2];
            buf.readFrames(0L, small, 160);
            assertEquals(1000, small[0]);
            assertEquals(1159, small[159 * 2]);

            final short[] large = new short[512 * 2];
            buf.readFrames(160L, large, 512);
            assertEquals(1160, large[0]);
            assertEquals(1671, large[511 * 2]);
        } finally {
            buf.closeAndDelete();
            assertFalse(tmp.exists());
        }
    }

    @Test
    public void webAudioCaptureBufferResamplesAndMixesAcrossReusedScratch() throws Exception {
        final File tmp = Files.createTempFile("mirage-audio-mix-test-", ".pcm").toFile();
        final WebAudioCaptureBuffer buf = new WebAudioCaptureBuffer(tmp, 96_000L);
        try {
            buf.resetAndArm(0L);
            // Context 1 at 44.1 kHz (triggers resampleScratch) with constant amplitude 1000.
            final byte[] pcm44k = new byte[441 * 4];
            for (int i = 0; i < 441; i++) {
                final int off = i * 4;
                pcm44k[off] = (byte) (1000 & 0xff);
                pcm44k[off + 1] = (byte) ((1000 >> 8) & 0xff);
                pcm44k[off + 2] = (byte) (1000 & 0xff);
                pcm44k[off + 3] = (byte) ((1000 >> 8) & 0xff);
            }
            final String b64a = Base64.getEncoder().encodeToString(pcm44k);
            buf.onBase64Pcm16(1, 44_100, b64a, 10_000_000L);
            final long afterFirst = buf.getTotalFramesWritten();
            assertTrue("Expected resampled frames > 450, got " + afterFirst, afterFirst > 450L);

            // Context 2 at 48 kHz overlapping frame 0 (triggers mixScratch) with amplitude 500.
            final byte[] pcm48k = new byte[256 * 4];
            for (int i = 0; i < 256; i++) {
                final int off = i * 4;
                pcm48k[off] = (byte) (500 & 0xff);
                pcm48k[off + 1] = (byte) ((500 >> 8) & 0xff);
                pcm48k[off + 2] = (byte) (500 & 0xff);
                pcm48k[off + 3] = (byte) ((500 >> 8) & 0xff);
            }
            buf.onBase64Pcm16(2, 48_000, Base64.getEncoder().encodeToString(pcm48k), 5_333_333L);

            final short[] mixed = new short[64 * 2];
            buf.readFrames(0L, mixed, 64);
            assertEquals(1500, mixed[0]);
            assertEquals(1500, mixed[1]);
        } finally {
            buf.closeAndDelete();
            assertFalse(tmp.exists());
        }
    }

    @Test
    public void resolvePipelineMaxInFlightDirtyAdaptsToRefreshRate() {
        assertEquals(2, WebWallpaperBaker.resolvePipelineMaxInFlightDirty(60.0f));
        assertEquals(2, WebWallpaperBaker.resolvePipelineMaxInFlightDirty(0.0f));
        assertEquals(2, WebWallpaperBaker.resolvePipelineMaxInFlightDirty(Float.NaN));
        assertEquals(3, WebWallpaperBaker.resolvePipelineMaxInFlightDirty(90.0f));
        assertEquals(3, WebWallpaperBaker.resolvePipelineMaxInFlightDirty(120.0f));
    }

    @Test
    public void nextWarmupBatchSizeGrowsWhenFastAndShrinksWhenSlow() {
        assertEquals(14, WebWallpaperBaker.nextWarmupBatchSize(7, 15L));
        assertEquals(28, WebWallpaperBaker.nextWarmupBatchSize(14, 30L));
        assertEquals(30, WebWallpaperBaker.nextWarmupBatchSize(28, 20L));
        assertEquals(15, WebWallpaperBaker.nextWarmupBatchSize(30, 250L));
        assertEquals(15, WebWallpaperBaker.nextWarmupBatchSize(15, 100L));
        assertEquals(2, WebWallpaperBaker.nextWarmupBatchSize(2, 350L));
    }

    @Test
    public void shouldFlushSteppedAudioStartsMuxerImmediatelyThenBatches() {
        // Before muxer starts, flush immediately even for a single frame chunk.
        assertTrue(WebWallpaperBaker.shouldFlushSteppedAudio(0L, 800L, false, false));
        // After muxer starts, wait until batch threshold (4096 frames) unless lastFrame.
        assertFalse(WebWallpaperBaker.shouldFlushSteppedAudio(800L, 1600L, true, false));
        assertTrue(WebWallpaperBaker.shouldFlushSteppedAudio(800L, 4896L, true, false));
        assertTrue(WebWallpaperBaker.shouldFlushSteppedAudio(800L, 1200L, true, true));
        assertFalse(WebWallpaperBaker.shouldFlushSteppedAudio(1200L, 1200L, true, true));
    }

    @Test
    public void stepPipelineGrantsFullCreditWindowAndResumesWithoutStall() {
        final WebWallpaperBaker.StepPipeline pipeline = new WebWallpaperBaker.StepPipeline();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicReference<String> errorRef = new AtomicReference<>(null);
        pipeline.resetForPipeline(10, 3);

        // 1 dirty in flight -> 2 dirty credit remaining -> allow up to token 3.
        assertEquals(3, pipeline.onJsStepDone(1, true, cancelled, errorRef));
        // 2 dirty in flight -> 1 dirty credit remaining -> allow up to token 3.
        assertEquals(3, pipeline.onJsStepDone(2, true, cancelled, errorRef));
        // 3 dirty in flight -> hits limit -> paused at token 3.
        assertEquals(3, pipeline.onJsStepDone(3, true, cancelled, errorRef));

        // Consuming token 1 frees 1 dirty slot -> resumes up to token 4.
        assertEquals(4, pipeline.markConsumedAndCheckResume(true));
        // Consuming token 2 while JS already resumed -> no duplicate resume needed.
        assertEquals(-1, pipeline.markConsumedAndCheckResume(true));
        // Now only 1 dirty in flight (token 3) -> token 4 (dirty) leaves 1 credit -> allows 5.
        assertEquals(5, pipeline.onJsStepDone(4, true, cancelled, errorRef));
    }
}
