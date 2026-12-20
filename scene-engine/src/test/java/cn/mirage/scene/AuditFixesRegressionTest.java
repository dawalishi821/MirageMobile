package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.media.AudioFormat;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.Test;

public class AuditFixesRegressionTest {
    @Test
    public void htmlSanitizerStripsIframeSrcdocInAllFormsAndTemplates() {
        String html = "<!DOCTYPE html><html><head></head><body>"
                + "<iframe srcdoc=\"<script>alert(1)</script>\" width=\"1\"></iframe>"
                + "<IFRAME id='x' SRCDOC='<p>bad</p>'></IFRAME>"
                + "<iframe srcdoc=evil></iframe>"
                + "<iframe srcdoc></iframe>"
                + "<template><iframe srcdoc=\"<script>alert(2)</script>\"></iframe></template>"
                + "<div data-srcdoc=\"keep\">ok</div>"
                + "</body></html>";
        String out = WebWallpaperHtmlSanitizer.injectIntoEntryHtml(html, "/*shim*/");
        String lower = out.toLowerCase(java.util.Locale.ROOT);
        assertFalse("srcdoc attribute must be stripped from iframe tags: " + out,
                lower.contains("<iframe srcdoc") || lower.contains(" srcdoc="));
        assertFalse("bare srcdoc attribute must be stripped: " + out,
                lower.contains("<iframe srcdoc>"));
        assertTrue("Non-frame data-srcdoc attribute must be preserved",
                out.contains("data-srcdoc=\"keep\""));
        assertTrue("Shim script must be injected", out.contains("<script>/*shim*/</script>"));
    }

    @Test
    public void decodePcmToShortsSupportsAllStandardFormatsAndRejectsUnknown() throws IOException {
        ByteBuffer b16 = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        b16.putShort((short) 12345).putShort((short) -12345).flip();
        short[] out = new short[4];
        assertEquals(2, VideoWallpaperBaker.decodePcmToShorts(
                b16, 4, AudioFormat.ENCODING_PCM_16BIT, out));
        assertEquals(12345, out[0]);
        assertEquals(-12345, out[1]);

        ByteBuffer b24 = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN);
        b24.put((byte) 0x00).put((byte) 0x00).put((byte) 0x40);
        b24.put((byte) 0x00).put((byte) 0x00).put((byte) 0xC0);
        b24.flip();
        assertEquals(2, VideoWallpaperBaker.decodePcmToShorts(
                b24, 6, AudioFormat.ENCODING_PCM_24BIT_PACKED, out));
        assertEquals(0x4000, out[0]);
        assertEquals(-0x4000, out[1]);

        ByteBuffer b32 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        b32.putInt(0x40000000).putInt(0xC0000000).flip();
        assertEquals(2, VideoWallpaperBaker.decodePcmToShorts(
                b32, 8, AudioFormat.ENCODING_PCM_32BIT, out));
        assertEquals(0x4000, out[0]);
        assertEquals(-0x4000, out[1]);

        ByteBuffer b8 = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN);
        b8.put((byte) 128).put((byte) 192).flip();
        assertEquals(2, VideoWallpaperBaker.decodePcmToShorts(
                b8, 2, AudioFormat.ENCODING_PCM_8BIT, out));
        assertEquals(0, out[0]);
        assertEquals(64 << 8, out[1]);

        try {
            VideoWallpaperBaker.decodePcmToShorts(b16, 4, 9999, out);
            fail("Expected IOException for unknown PCM encoding");
        } catch (IOException expected) {
            // Expected.
        }
    }

    @Test
    public void streamingResamplerProducesContinuousOutputAcrossChunks() {
        int srcRate = 44100;
        int totalInFrames = 2048;
        short[] full = new short[totalInFrames];
        for (int i = 0; i < totalInFrames; i++) {
            full[i] = (short) Math.round(12000.0 * Math.sin(2.0 * Math.PI * 440.0 * i / srcRate));
        }

        VideoWallpaperBaker.StreamingStereoResampler resampler =
                new VideoWallpaperBaker.StreamingStereoResampler();
        short[] scratch = new short[4096];
        int totalOutShorts = 0;
        int maxStepDelta = 0;
        short prevSample = 0;
        boolean hasPrev = false;

        int chunkSize = 512;
        for (int offset = 0; offset < totalInFrames; offset += chunkSize) {
            int count = Math.min(chunkSize, totalInFrames - offset);
            short[] chunk = new short[count];
            System.arraycopy(full, offset, chunk, 0, count);
            int written = resampler.resampleToStereo48k(chunk, count, srcRate, 1, scratch);
            assertTrue(written > 0);
            for (int i = 0; i < written; i += 2) {
                short sample = scratch[i];
                assertEquals("Mono mix must write identical L/R samples", sample, scratch[i + 1]);
                if (hasPrev) {
                    int delta = Math.abs(sample - prevSample);
                    if (delta > maxStepDelta) {
                        maxStepDelta = delta;
                    }
                }
                prevSample = sample;
                hasPrev = true;
            }
            totalOutShorts += written;
        }
        assertTrue("Expected ~48k output frames proportional to input", totalOutShorts > 4000);
        // 440 Hz sine at 48 kHz changes by at most ~692 per sample; boundary clicks would spike far higher.
        assertTrue("Unexpected discontinuity across chunk boundary: maxStepDelta=" + maxStepDelta,
                maxStepDelta < 1200);
    }

    @Test
    public void bakeWorkerLockFailsClosedWhenThreadIsInterrupted() throws Exception {
        File tmpLock = File.createTempFile("mirage-bake-lock-test", ".lock");
        tmpLock.deleteOnExit();
        Thread.currentThread().interrupt();
        try (WallpaperBakeState.WorkerLock lock = WallpaperBakeState.acquireWorkerLock(tmpLock)) {
            assertFalse("Interrupted lock acquisition must not report acquired", lock.isAcquired());
            assertTrue("Interrupted status must be preserved", Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            tmpLock.delete();
        }
    }
}
