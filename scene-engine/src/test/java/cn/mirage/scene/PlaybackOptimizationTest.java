package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class PlaybackOptimizationTest {
    @Test
    public void thermalFpsCapMaintainsThirtyFpsFloorForLiveWallpaper() {
        assertEquals(60, VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                60, VideoWallpaperPlaybackPolicy.THERMAL_NONE));
        assertEquals(60, VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                60, VideoWallpaperPlaybackPolicy.THERMAL_LIGHT));
        assertEquals(30, VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                60, VideoWallpaperPlaybackPolicy.THERMAL_MODERATE));
        assertEquals(30, VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                60, VideoWallpaperPlaybackPolicy.THERMAL_SEVERE));
        assertEquals(30, VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                60, VideoWallpaperPlaybackPolicy.THERMAL_CRITICAL));
        // Never raises a lower user-configured FPS cap.
        assertEquals(24, VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                24, VideoWallpaperPlaybackPolicy.THERMAL_MODERATE));
        // Uncapped video (0) gets capped to 30fps floor under moderate+ thermal stress.
        assertEquals(30, VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                0, VideoWallpaperPlaybackPolicy.THERMAL_MODERATE));
    }

    @Test
    public void thermalThrottleAppliesToLiveWallpaperButNotPreview() {
        final VideoWallpaperPlaybackPolicy.Decision liveModerate =
                VideoWallpaperPlaybackPolicy.evaluate(new VideoWallpaperPlaybackPolicy.Inputs(
                        true,
                        true,
                        true,
                        true,
                        false,
                        false,
                        false,
                        false,
                        false,
                        true,
                        60,
                        SceneConfig.TYPE_SCENE,
                        120.0f,
                        VideoWallpaperPlaybackPolicy.THERMAL_MODERATE));
        assertTrue(liveModerate.shouldPlay);
        assertEquals(30, liveModerate.effectiveMaxFps);

        final VideoWallpaperPlaybackPolicy.Decision previewModerate =
                VideoWallpaperPlaybackPolicy.evaluate(new VideoWallpaperPlaybackPolicy.Inputs(
                        true,
                        true,
                        true,
                        true,
                        false,
                        false,
                        true,
                        false,
                        false,
                        true,
                        60,
                        SceneConfig.TYPE_SCENE,
                        120.0f,
                        VideoWallpaperPlaybackPolicy.THERMAL_MODERATE));
        assertTrue(previewModerate.shouldPlay);
        assertEquals(60, previewModerate.effectiveMaxFps);
    }

    @Test
    public void seamlessVideoLooperDropsFramesInsideFpsCapInterval() {
        final long t0 = 1_000_000_000L;
        assertFalse(SeamlessVideoLooper.shouldSkipRenderForFpsCap(t0, 0L, 30));
        assertFalse(SeamlessVideoLooper.shouldSkipRenderForFpsCap(t0 + 16_000_000L, t0, 0));
        // 16.6ms after t0 is inside 30fps interval (~33.3ms * 0.88 = 29.3ms) -> skip.
        assertTrue(SeamlessVideoLooper.shouldSkipRenderForFpsCap(t0 + 16_666_667L, t0, 30));
        // 33.3ms after t0 -> present.
        assertFalse(SeamlessVideoLooper.shouldSkipRenderForFpsCap(t0 + 33_333_333L, t0, 30));
    }

    @Test
    public void audioVisualizerAllZeroDetectionWorks() {
        final float[] zeros = new float[WallpaperAudioVisualizer.BANDS];
        assertTrue(WallpaperAudioVisualizer.isAllZero(zeros));
        zeros[12] = 0.05f;
        assertFalse(WallpaperAudioVisualizer.isAllZero(zeros));
    }

    @Test
    public void audioVisualizerFftLutProducesFiniteNormalizedBands() {
        final byte[] fft = new byte[512];
        for (int i = 0; i < fft.length; i++) {
            fft[i] = (byte) ((i % 2 == 0) ? 40 : -20);
        }
        final float[] out = new float[WallpaperAudioVisualizer.BANDS];
        final float[] smooth = new float[WallpaperAudioVisualizer.BANDS];
        WallpaperAudioVisualizer.convertFftTo64Bands(fft, out, smooth);
        assertFalse(WallpaperAudioVisualizer.isAllZero(out));
        for (float v : out) {
            assertTrue(Float.isFinite(v) && v >= 0.0f && v <= 1.0f);
        }
    }

    @Test
    public void webVirtualDisplayMetricsMatchFullSurfaceBoundsToAvoidBlastCornerCrop() {
        final int[] full = WebWallpaperPresentation.resolveVirtualDisplayMetrics(1440, 3200, 560);
        assertEquals(1440, full[0]);
        assertEquals(3200, full[1]);
        assertEquals(560, full[2]);

        final int[] landscape = WebWallpaperPresentation.resolveVirtualDisplayMetrics(3200, 2136, 440);
        assertEquals(3200, landscape[0]);
        assertEquals(2136, landscape[1]);
        assertEquals(440, landscape[2]);
    }

    @Test
    public void seamlessVideoLooperOperatingRateScalesWithSpeed() {
        assertEquals(30, SeamlessVideoLooper.resolveOperatingRate(30.0f, 1.0f));
        assertEquals(60, SeamlessVideoLooper.resolveOperatingRate(30.0f, 2.0f));
        assertEquals(15, SeamlessVideoLooper.resolveOperatingRate(24.0f, 0.5f));
        assertEquals(120, SeamlessVideoLooper.resolveOperatingRate(60.0f, 3.0f));
        assertEquals(-1, SeamlessVideoLooper.resolveOperatingRate(0.0f, 1.0f));
        assertEquals(-1, SeamlessVideoLooper.resolveOperatingRate(Float.NaN, 1.0f));
    }

    @Test
    public void webVirtualDisplayRecreatesOnlyWhenConfiguredRefreshRateIncreases() {
        assertTrue(WebWallpaperPresentation.shouldRecreateForHigherRefreshRate(60.0f, 30.0f));
        assertFalse(WebWallpaperPresentation.shouldRecreateForHigherRefreshRate(30.0f, 60.0f));
        assertFalse(WebWallpaperPresentation.shouldRecreateForHigherRefreshRate(60.0f, 60.0f));
        assertFalse(WebWallpaperPresentation.shouldRecreateForHigherRefreshRate(60.0f, 0.0f));
    }

    @Test
    public void webVirtualDisplayResizesInPlaceOnTabletRotationWithoutRecreate() {
        assertTrue(WebWallpaperPresentation.canResizeInPlace(
                true, false, 1536, 864, 216, 864, 1536, 216));
        assertFalse(WebWallpaperPresentation.canResizeInPlace(
                true, false, 1536, 864, 216, 1536, 864, 216));
        assertFalse(WebWallpaperPresentation.canResizeInPlace(
                true, true, 1536, 864, 216, 864, 1536, 216));
        assertFalse(WebWallpaperPresentation.canResizeInPlace(
                false, false, 1536, 864, 216, 864, 1536, 216));
        assertFalse(WebWallpaperPresentation.canResizeInPlace(
                true, false, 1536, 864, 216, 0, 1536, 216));
    }

    @Test
    public void webShimIncludesWebMessagePortAndWebGlEfficiencyHooks() {
        final String script = WebWallpaperBridge.buildDocumentStartScript(false, 1.0f, 30, 2);
        assertTrue(script.contains("__mirage_port"));
        assertTrue(script.contains("port.postMessage('ok')"));
        assertTrue(script.contains("addEventListener('loadstart'"));
        assertTrue(script.contains("low-power"));
        assertTrue(script.contains("getAnimations"));
        assertFalse(script.contains("new MutationObserver(function(recs){for(var i=0"));
    }
}
