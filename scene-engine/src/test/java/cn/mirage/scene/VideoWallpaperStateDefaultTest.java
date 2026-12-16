package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public final class VideoWallpaperStateDefaultTest {
    @Test
    public void defaultStateDisablesParallax() {
        final VideoWallpaperState state = new VideoWallpaperState();
        assertEquals(VideoWallpaperState.PARALLAX_OFF, state.getParallaxMode());
        assertFalse(state.isScrollParallax());
        assertFalse(state.isGyroParallax());
    }

    @Test
    public void clampParallaxModeFallsBackToOff() {
        assertEquals(VideoWallpaperState.PARALLAX_OFF, VideoWallpaperState.clampParallaxMode(-1));
        assertEquals(VideoWallpaperState.PARALLAX_OFF, VideoWallpaperState.clampParallaxMode(99));
        assertEquals(VideoWallpaperState.PARALLAX_SCROLL,
                VideoWallpaperState.clampParallaxMode(VideoWallpaperState.PARALLAX_SCROLL));
        assertEquals(VideoWallpaperState.PARALLAX_GYRO,
                VideoWallpaperState.clampParallaxMode(VideoWallpaperState.PARALLAX_GYRO));
        assertEquals(VideoWallpaperState.PARALLAX_BOTH,
                VideoWallpaperState.clampParallaxMode(VideoWallpaperState.PARALLAX_BOTH));
    }

    @Test
    public void fromJsonDefaultsToOffAndPreservesSavedModes() throws Exception {
        final VideoWallpaperState empty = VideoWallpaperState.fromJson(new JSONObject());
        assertEquals(VideoWallpaperState.PARALLAX_OFF, empty.getParallaxMode());

        final VideoWallpaperState legacyEnabled =
                VideoWallpaperState.fromJson(new JSONObject("{\"scrollParallax\":true}"));
        assertEquals(VideoWallpaperState.PARALLAX_SCROLL, legacyEnabled.getParallaxMode());
        assertTrue(legacyEnabled.isScrollParallax());

        final VideoWallpaperState legacyDisabled =
                VideoWallpaperState.fromJson(new JSONObject("{\"scrollParallax\":false}"));
        assertEquals(VideoWallpaperState.PARALLAX_OFF, legacyDisabled.getParallaxMode());

        final VideoWallpaperState explicitGyro =
                VideoWallpaperState.fromJson(new JSONObject("{\"parallaxMode\":2}"));
        assertEquals(VideoWallpaperState.PARALLAX_GYRO, explicitGyro.getParallaxMode());
        assertTrue(explicitGyro.isGyroParallax());

        final VideoWallpaperState nullMode =
                VideoWallpaperState.fromJson(new JSONObject("{\"parallaxMode\":null}"));
        assertEquals(VideoWallpaperState.PARALLAX_OFF, nullMode.getParallaxMode());
    }

    @Test
    public void applyEpochDefaultsToZeroAndRoundTripsThroughJsonAndBuilder() throws Exception {
        final VideoWallpaperState def = new VideoWallpaperState();
        assertEquals(0L, def.getApplyEpoch());

        final VideoWallpaperState emptyJson = VideoWallpaperState.fromJson(new JSONObject());
        assertEquals(0L, emptyJson.getApplyEpoch());

        final VideoWallpaperState built = new VideoWallpaperState.Builder()
                .applyEpoch(7L)
                .maxFps(60)
                .build();
        assertEquals(7L, built.getApplyEpoch());

        final JSONObject serialized = built.toJson();
        assertEquals(7L, serialized.getLong("applyEpoch"));
        final VideoWallpaperState parsed = VideoWallpaperState.fromJson(serialized);
        assertEquals(7L, parsed.getApplyEpoch());

        final VideoWallpaperState preserved = parsed.toBuilder().maxFps(30).build();
        assertEquals(7L, preserved.getApplyEpoch());
        final VideoWallpaperState reparsed = VideoWallpaperState.fromJson(serialized);
        assertTrue(parsed.hasSameEffectiveConfig(reparsed));
        assertEquals(parsed, reparsed);
        assertEquals(parsed.hashCode(), reparsed.hashCode());

        final VideoWallpaperState nextEpoch = parsed.toBuilder().applyEpoch(8L).build();
        assertFalse(parsed.hasSameEffectiveConfig(nextEpoch));
        assertNotEquals(parsed, nextEpoch);
    }
}
