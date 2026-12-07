package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class SceneBakeOptimizationTest {
    @Test
    public void resolveOfflineOperatingRateCapsAndGuardsInvalidValues() {
        assertEquals(0, Mp4BakeEncoder.resolveOfflineOperatingRate(30, Double.NaN));
        assertEquals(0, Mp4BakeEncoder.resolveOfflineOperatingRate(30, Double.POSITIVE_INFINITY));
        assertEquals(0, Mp4BakeEncoder.resolveOfflineOperatingRate(30, -10.0));
        assertEquals(0, Mp4BakeEncoder.resolveOfflineOperatingRate(30, 30.0));
        assertEquals(0, Mp4BakeEncoder.resolveOfflineOperatingRate(30, 30.9));
        assertEquals(0, Mp4BakeEncoder.resolveOfflineOperatingRate(0, 120.0));
        assertEquals(120, Mp4BakeEncoder.resolveOfflineOperatingRate(30, 120.4));
        assertEquals(240, Mp4BakeEncoder.resolveOfflineOperatingRate(60, 480.0));
        assertEquals(240, Mp4BakeEncoder.resolveOfflineOperatingRate(30, 240.0));
    }

    @Test
    public void computePreviewSizePreservesEvenBoundsWithinMaxEdge() {
        final int[] small = Mp4BakeEncoder.computePreviewSize(540, 960);
        assertEquals(540, small[0]);
        assertEquals(960, small[1]);

        final int[] portraitFhd = Mp4BakeEncoder.computePreviewSize(1080, 1920);
        assertTrue(portraitFhd[0] <= 1080 && portraitFhd[1] <= 1080);
        assertEquals(0, portraitFhd[0] & 1);
        assertEquals(0, portraitFhd[1] & 1);
        assertEquals(1080, portraitFhd[1]);

        final int[] landscape4k = Mp4BakeEncoder.computePreviewSize(3840, 2160);
        assertEquals(1080, landscape4k[0]);
        assertEquals(608, landscape4k[1]);
        assertEquals(0, landscape4k[0] & 1);
        assertEquals(0, landscape4k[1] & 1);
    }

    @Test
    public void negotiateGeometryPrefersUnscaledDirectOrRotatedPortrait() {
        final Mp4BakeEncoder.EncodeGeometry direct = Mp4BakeEncoder.negotiateGeometryForCodec(
                "c2.qti.avc.encoder", 1080, 1920, 2, 2, 64, 3840, 64, 2160, (w, h) -> true);
        assertNotNull(direct);
        assertFalse(direct.rotate90);
        assertEquals(1080, direct.encodeWidth);
        assertEquals(1920, direct.encodeHeight);
        assertEquals(0, Mp4BakeEncoder.classifyGeometryTier(false, direct, 1080, 1920));

        final Mp4BakeEncoder.EncodeGeometry rotated = Mp4BakeEncoder.negotiateGeometryForCodec(
                "c2.qti.avc.encoder", 2160, 3840, 2, 2, 64, 3840, 64, 2160, (w, h) -> true);
        assertNotNull(rotated);
        assertTrue(rotated.rotate90);
        assertEquals(3840, rotated.encodeWidth);
        assertEquals(2160, rotated.encodeHeight);
        assertEquals(1, Mp4BakeEncoder.classifyGeometryTier(false, rotated, 2160, 3840));
    }

    @Test
    public void clampEncoderBitrateRespectsValidBounds() {
        assertEquals(12_000_000, Mp4BakeEncoder.clampEncoderBitrate(12_000_000, 100_000, 50_000_000));
        assertEquals(100_000, Mp4BakeEncoder.clampEncoderBitrate(50_000, 100_000, 50_000_000));
        assertEquals(50_000_000, Mp4BakeEncoder.clampEncoderBitrate(99_000_000, 100_000, 50_000_000));
        assertEquals(8_000_000, Mp4BakeEncoder.clampEncoderBitrate(8_000_000, 100, 0));
    }

    @Test
    public void audioFrameAccumulationMatchesExactSampleRateAcrossAllFps() {
        final int[] testFps = {15, 24, 25, 29, 30, 35, 60, 120};
        for (int fps : testFps) {
            final int chunk = SceneWallpaperBaker.computeWarmupChunkSize(fps);
            assertEquals(fps, chunk);
            int sum = 0;
            for (int f = 0; f < fps; f++) {
                sum += SceneWallpaperBaker.computeAudioFrameCount(f, fps);
            }
            assertEquals("1s exact sample sum for fps=" + fps, 48_000, sum);
        }
    }

    @Test
    public void computeEffectiveFpsHandlesEdgeCases() {
        assertEquals(0.0, SceneWallpaperBaker.computeEffectiveFps(0, 1000L), 0.0001);
        assertEquals(0.0, SceneWallpaperBaker.computeEffectiveFps(300, 0L), 0.0001);
        assertEquals(0.0, SceneWallpaperBaker.computeEffectiveFps(300, -5L), 0.0001);
        assertEquals(150.0, SceneWallpaperBaker.computeEffectiveFps(300, 2000L), 0.0001);
    }

    @Test
    public void appendAudioChunkConcatenatesAndZeroPadsPartialFrames() {
        final short[] batch = new short[16];
        for (int i = 0; i < batch.length; i++) {
            batch[i] = 99;
        }
        final short[] chunk1 = {10, 20, 30, 40};
        final int after1 = SceneWallpaperBaker.appendAudioChunk(batch, 0, chunk1, 2, 4);
        assertEquals(4, after1);
        assertEquals(10, batch[0]);
        assertEquals(20, batch[1]);
        assertEquals(30, batch[2]);
        assertEquals(40, batch[3]);

        // Second chunk has 3 stereo frames (6 shorts) expected, but only 2 valid shorts -> tail zero-padded.
        final short[] chunk2 = {50, 60, 77, 88, 99, 100};
        final int after2 = SceneWallpaperBaker.appendAudioChunk(batch, after1, chunk2, 3, 2);
        assertEquals(10, after2);
        assertEquals(50, batch[4]);
        assertEquals(60, batch[5]);
        assertEquals(0, batch[6]);
        assertEquals(0, batch[7]);
        assertEquals(0, batch[8]);
        assertEquals(0, batch[9]);
    }
}
