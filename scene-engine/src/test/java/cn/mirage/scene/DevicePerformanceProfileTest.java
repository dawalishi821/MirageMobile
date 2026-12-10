package cn.mirage.scene;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public final class DevicePerformanceProfileTest {
    @Test
    public void classifiesSnapdragon680AndLowEndHardwareAsLowTier() {
        final long sixGb = 6_000_000_000L;
        final long fourGb = 4_000_000_000L;
        final long eightGb = 8_000_000_000L;

        // Snapdragon 680 by SoC / board / GPU renderer.
        assertEquals(
                DevicePerformanceProfile.Tier.LOW,
                DevicePerformanceProfile.classify(sixGb, false, "SM6225", "khaje", "qcom", null));
        assertEquals(
                DevicePerformanceProfile.Tier.LOW,
                DevicePerformanceProfile.classify(sixGb, false, "", "bengal", "qcom", null));
        assertEquals(
                DevicePerformanceProfile.Tier.LOW,
                DevicePerformanceProfile.classify(sixGb, false, "", "", "", "Adreno (TM) 610"));

        // Other entry-level GPUs.
        assertEquals(
                DevicePerformanceProfile.Tier.LOW,
                DevicePerformanceProfile.classify(sixGb, false, "", "", "", "Mali-G52 MC2"));
        assertEquals(
                DevicePerformanceProfile.Tier.LOW,
                DevicePerformanceProfile.classify(sixGb, false, "", "", "", "Mali-G57 MC2"));
        assertEquals(
                DevicePerformanceProfile.Tier.LOW,
                DevicePerformanceProfile.classify(sixGb, false, "", "", "", "PowerVR Rogue GE8320"));

        // Low RAM threshold and ActivityManager.isLowRamDevice().
        assertEquals(
                DevicePerformanceProfile.Tier.LOW,
                DevicePerformanceProfile.classify(fourGb, false, "SM8650", "", "", "Adreno (TM) 750"));
        assertEquals(
                DevicePerformanceProfile.Tier.LOW,
                DevicePerformanceProfile.classify(eightGb, true, "SM8650", "", "", "Adreno (TM) 750"));

        // Standard / flagship devices and token-boundary safety ("6100" must not match "610").
        assertEquals(
                DevicePerformanceProfile.Tier.STANDARD,
                DevicePerformanceProfile.classify(eightGb, false, "SM8650", "pineapple", "qcom", "Adreno (TM) 750"));
        assertEquals(
                DevicePerformanceProfile.Tier.STANDARD,
                DevicePerformanceProfile.classify(eightGb, false, "", "", "", "Adreno (TM) 6100"));
        // Orthogonal compute vs memory tier separation (e.g. 8 GB Redmi Pad SE vs 4 GB phone).
        final DevicePerformanceProfile.Profile padSe8Gb =
                DevicePerformanceProfile.classifyProfile(
                        eightGb, false, "SM6225", "bengal", "qcom", "Adreno (TM) 610");
        assertTrue(padSe8Gb.lowCompute());
        assertFalse(padSe8Gb.lowMemory());

        final DevicePerformanceProfile.Profile phone6804Gb =
                DevicePerformanceProfile.classifyProfile(
                        fourGb, false, "SM6225", "khaje", "qcom", "Adreno (TM) 610");
        assertTrue(phone6804Gb.lowCompute());
        assertTrue(phone6804Gb.lowMemory());

        final DevicePerformanceProfile.Profile lowRamFlagshipGpu =
                DevicePerformanceProfile.classifyProfile(
                        fourGb, false, "SM8650", "", "", "Adreno (TM) 750");
        assertFalse(lowRamFlagshipGpu.lowCompute());
        assertTrue(lowRamFlagshipGpu.lowMemory());
    }

    @Test
    public void lowEndAutoScalesStayWithinPixelBudgetsAndPreserveUserOverride() {
        final float stdScene1080x2400 = SceneConfig.resolveScale(0.0f, 1080, 2400, false);
        final float lowScene1080x2400 = SceneConfig.resolveScale(0.0f, 1080, 2400, true);
        assertTrue(lowScene1080x2400 < stdScene1080x2400);
        assertEquals(0.59f, lowScene1080x2400, 0.02f);

        // High-res display clamps at low-end floor (0.50f) rather than collapsing.
        assertEquals(
                DevicePerformanceProfile.LOW_END_SCENE_MIN_SCALE,
                SceneConfig.resolveScale(0.0f, 1440, 3200, true),
                0.001f);

        // Explicit user override is never silently overridden.
        assertEquals(0.85f, SceneConfig.resolveScale(0.85f, 1080, 2400, true), 0.001f);

        // Web wallpaper low-end budget (0.8 MP, floor 0.45f).
        final float stdWeb1080x2400 =
                WebWallpaperPresentation.resolveWebRenderScale(0.0f, 1080, 2400, false);
        final float lowWeb1080x2400 =
                WebWallpaperPresentation.resolveWebRenderScale(0.0f, 1080, 2400, true);
        assertTrue(lowWeb1080x2400 < stdWeb1080x2400);
        assertEquals(0.55f, lowWeb1080x2400, 0.02f);
        assertEquals(
                DevicePerformanceProfile.LOW_END_WEB_MIN_SCALE,
                WebWallpaperPresentation.resolveWebRenderScale(0.0f, 1440, 3200, true),
                0.001f);
        assertEquals(
                0.80f,
                WebWallpaperPresentation.resolveWebRenderScale(0.80f, 1080, 2400, true),
                0.001f);
    }

    @Test
    public void lowEndPlaybackPolicyMaintainsThirtyFpsFloorAndHonorsKeepFrameRate() {
        // Auto FPS (0) on 90Hz display caps to 30fps on low-compute, holds 90fps when keepFrameRate=true.
        assertEquals(
                30,
                VideoWallpaperPlaybackPolicy.resolveBackendFps(SceneConfig.TYPE_SCENE, 0, 90.0f, true));
        assertEquals(
                90,
                VideoWallpaperPlaybackPolicy.resolveBackendFps(
                        SceneConfig.TYPE_SCENE, 0, 90.0f, true, true));
        assertEquals(
                90,
                VideoWallpaperPlaybackPolicy.resolveBackendFps(SceneConfig.TYPE_SCENE, 0, 90.0f, false));

        // Even under CRITICAL overheating or low battery, FPS never drops below 30fps floor.
        assertEquals(
                30,
                VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                        60, VideoWallpaperPlaybackPolicy.THERMAL_LIGHT, true));
        assertEquals(
                30,
                VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                        30, VideoWallpaperPlaybackPolicy.THERMAL_CRITICAL, true, true, true, false));
        assertEquals(
                30,
                VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                        60, VideoWallpaperPlaybackPolicy.THERMAL_NONE, false, false, true, false));
        assertEquals(
                60,
                VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                        60, VideoWallpaperPlaybackPolicy.THERMAL_LIGHT, false));

        // keepFrameRate=true bypasses all thermal and low-battery throttling.
        assertEquals(
                60,
                VideoWallpaperPlaybackPolicy.applyThermalFpsCap(
                        60, VideoWallpaperPlaybackPolicy.THERMAL_CRITICAL, true, true, true, true));

        // Low-battery threshold is <= 20% when not charging.
        assertTrue(VideoWallpaperPlaybackPolicy.isLowBatteryCondition(20, false));
        assertTrue(VideoWallpaperPlaybackPolicy.isLowBatteryCondition(5, false));
        assertFalse(VideoWallpaperPlaybackPolicy.isLowBatteryCondition(21, false));
        assertFalse(VideoWallpaperPlaybackPolicy.isLowBatteryCondition(10, true));

        // Battery temperature fallback with 2C hysteresis and +2C charging offset.
        assertFalse(VideoWallpaperPlaybackPolicy.isBatteryThermalHot(false, 389, false, true));
        assertTrue(VideoWallpaperPlaybackPolicy.isBatteryThermalHot(false, 390, false, true));
        assertTrue(VideoWallpaperPlaybackPolicy.isBatteryThermalHot(true, 371, false, true));
        assertFalse(VideoWallpaperPlaybackPolicy.isBatteryThermalHot(true, 370, false, true));
        assertFalse(VideoWallpaperPlaybackPolicy.isBatteryThermalHot(false, 405, true, true));
        assertTrue(VideoWallpaperPlaybackPolicy.isBatteryThermalHot(false, 410, true, true));
        assertTrue(VideoWallpaperPlaybackPolicy.isBatteryThermalHot(false, 420, false, false));

        // Parallax rate boost is blocked on low-compute / thermal / low-battery unless keepFrameRate=true.
        assertFalse(VideoWallpaperPlaybackPolicy.shouldAllowParallaxRateBoost(
                true, false, VideoWallpaperPlaybackPolicy.THERMAL_NONE, false, false, false));
        assertFalse(VideoWallpaperPlaybackPolicy.shouldAllowParallaxRateBoost(
                false, false, VideoWallpaperPlaybackPolicy.THERMAL_MODERATE, false, false, false));
        assertFalse(VideoWallpaperPlaybackPolicy.shouldAllowParallaxRateBoost(
                false, false, VideoWallpaperPlaybackPolicy.THERMAL_NONE, false, true, false));
        assertTrue(VideoWallpaperPlaybackPolicy.shouldAllowParallaxRateBoost(
                true, false, VideoWallpaperPlaybackPolicy.THERMAL_CRITICAL, true, true, true));

        // Full policy evaluation under extreme heat + low battery: holds 30fps by default, 60fps if keepFrameRate.
        final VideoWallpaperPlaybackPolicy.Decision throttled =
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
                        90.0f,
                        VideoWallpaperPlaybackPolicy.THERMAL_CRITICAL,
                        true,
                        true,
                        true,
                        false));
        assertTrue(throttled.shouldPlay);
        assertEquals(30, throttled.effectiveMaxFps);

        final VideoWallpaperPlaybackPolicy.Decision keepFps =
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
                        90.0f,
                        VideoWallpaperPlaybackPolicy.THERMAL_CRITICAL,
                        true,
                        true,
                        true,
                        true));
        assertTrue(keepFps.shouldPlay);
        assertEquals(60, keepFps.effectiveMaxFps);

        // State JSON persistence for keepFrameRate.
        final VideoWallpaperState saved =
                new VideoWallpaperState.Builder().keepFrameRate(true).build();
        assertTrue(VideoWallpaperState.fromJson(saved.toJson()).isKeepFrameRate());
        assertFalse(new VideoWallpaperState().isKeepFrameRate());
    }

    @Test
    public void sceneStartGuardHonorsExtendedLowEndCrashWindow() {
        final SceneStartGuard.Record prev =
                new SceneStartGuard.Record("scene|/a.mpkg", 1001, 1, 10_000L, 5);
        // 15 seconds later: standard 12s window allows immediate start; low-end 25s window waits 10s.
        assertEquals(
                0L,
                SceneStartGuard.startDelayMs(
                        prev, "scene|/a.mpkg", 1002, 25_000L, 5, SceneStartGuard.CRASH_WINDOW_MS));
        assertEquals(
                10_000L,
                SceneStartGuard.startDelayMs(
                        prev,
                        "scene|/a.mpkg",
                        1002,
                        25_000L,
                        5,
                        DevicePerformanceProfile.LOW_END_SCENE_GUARD_CRASH_WINDOW_MS));
    }

    @Test
    public void decoderCandidatesPreferSupportedHwThenSupportedSwThenFallbacks() {
        final List<VideoWallpaperBaker.DecoderCandidate> input = Arrays.asList(
                new VideoWallpaperBaker.DecoderCandidate("c2.qti.avc.decoder", false, false),
                new VideoWallpaperBaker.DecoderCandidate("c2.android.avc.decoder", true, true),
                new VideoWallpaperBaker.DecoderCandidate("c2.android.avc.slow", true, false),
                new VideoWallpaperBaker.DecoderCandidate("c2.vendor.avc.4k", false, true));

        final List<VideoWallpaperBaker.DecoderCandidate> ordered =
                VideoWallpaperBaker.orderDecoderCandidates(input);
        assertEquals(4, ordered.size());
        assertEquals("c2.vendor.avc.4k", ordered.get(0).name);
        assertEquals("c2.android.avc.decoder", ordered.get(1).name);
        assertEquals("c2.qti.avc.decoder", ordered.get(2).name);
        assertEquals("c2.android.avc.slow", ordered.get(3).name);
    }

    @Test
    public void bakeLogicalRenderSizeMatchesClampedAndRotatedEncoderGeometry() {
        // 1080x2400 portrait clamped to 1920x864 rotated 90 degrees on 1080p VPU -> 864x1920 upright.
        final Mp4BakeEncoder.EncodeGeometry clampedRotated =
                new Mp4BakeEncoder.EncodeGeometry("c2.qti.avc.encoder", 1920, 864, true);
        assertArrayEquals(
                new int[]{864, 1920},
                Mp4BakeEncoder.resolveLogicalRenderSize(1080, 2400, clampedRotated));

        // Unclamped geometry preserves requested size.
        final Mp4BakeEncoder.EncodeGeometry unscaled =
                new Mp4BakeEncoder.EncodeGeometry("c2.qti.avc.encoder", 1080, 1920, false);
        assertArrayEquals(
                new int[]{1080, 1920},
                Mp4BakeEncoder.resolveLogicalRenderSize(1080, 1920, unscaled));

        // Larger encoder geometry never upscales logical render target.
        final Mp4BakeEncoder.EncodeGeometry larger =
                new Mp4BakeEncoder.EncodeGeometry("c2.qti.avc.encoder", 1920, 1080, false);
        assertArrayEquals(
                new int[]{1280, 720},
                Mp4BakeEncoder.resolveLogicalRenderSize(1280, 720, larger));

        // 1200x1920 on an area-capped rotatable 1920x1920 codec (max 1920x1088 = 8160 MBs) shrinks
        // cleanly instead of failing with null.
        final Mp4BakeEncoder.EncodeGeometry areaClamped = Mp4BakeEncoder.negotiateGeometryForCodec(
                "c2.qti.avc.encoder",
                1200,
                1920,
                2,
                2,
                128,
                1920,
                128,
                1920,
                (w, h) -> Math.max(w, h) <= 1920
                        && Math.min(w, h) <= 1088
                        && ((long) ((w + 15) / 16) * ((h + 15) / 16)) <= 8160L);
        assertTrue(areaClamped != null);
        assertTrue(Math.min(areaClamped.encodeWidth, areaClamped.encodeHeight) <= 1088);
        assertTrue(Math.max(areaClamped.encodeWidth, areaClamped.encodeHeight) <= 1920);
        assertTrue(Math.min(areaClamped.encodeWidth, areaClamped.encodeHeight) >= 1080);

        // 1200x1920 on a strict landscape 1920x1088 codec prefers rotated 1740x1088 over 680x1088.
        final Mp4BakeEncoder.EncodeGeometry strictLandscape = Mp4BakeEncoder.negotiateGeometryForCodec(
                "c2.qti.avc.encoder",
                1200,
                1920,
                2,
                2,
                128,
                1920,
                128,
                1088,
                (w, h) -> w <= 1920 && h <= 1088);
        assertTrue(strictLandscape != null);
        assertTrue(strictLandscape.rotate90);
        assertEquals(1740, strictLandscape.encodeWidth);
        assertEquals(1088, strictLandscape.encodeHeight);
    }

    @Test
    public void bakePreviewRenderSizeRespectsLowEndLongEdgeCap() {
        final int[] lowDims = WallpaperBakePreviewView.computePreviewRenderSize(
                1080, 2400, DevicePerformanceProfile.LOW_END_SCENE_PREVIEW_MAX_DIM);
        assertTrue(Math.max(lowDims[0], lowDims[1]) <= DevicePerformanceProfile.LOW_END_SCENE_PREVIEW_MAX_DIM);
        assertEquals(0, lowDims[0] % 2);
        assertEquals(0, lowDims[1] % 2);
        assertEquals(360, lowDims[1]);
        assertEquals(162, lowDims[0]);
    }
}
