package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Base64;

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
        assertTrue(script.contains("onBakeStepResult"));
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
}
