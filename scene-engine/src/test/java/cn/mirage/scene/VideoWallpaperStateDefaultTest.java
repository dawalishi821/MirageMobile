package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
}
