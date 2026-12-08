package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public final class DualOrientationFramingTest {
    private static final float EPS = 1e-4f;

    @Test
    public void legacyJsonPreservesFramingInBothOrientations() throws Exception {
        final JSONObject legacy = new JSONObject()
                .put("fillMode", SceneConfig.FILL_ASPECT_FIT)
                .put("anchorZoom", 1.75)
                .put("anchorX", 0.25)
                .put("anchorY", 0.8);
        final VideoWallpaperState state = VideoWallpaperState.fromJson(legacy);

        assertFalse(state.hasPortraitFraming());
        assertFalse(state.hasLandscapeFraming());
        assertFalse(state.hasDualOrientationFraming());
        assertTrue(state.hasCustomAnchorViewport());

        final VideoWallpaperState.Framing port = state.framingForSurface(1080, 2400);
        final VideoWallpaperState.Framing land = state.framingForSurface(2400, 1080);
        assertEquals(SceneConfig.FILL_ASPECT_FIT, port.fillMode());
        assertEquals(1.75f, port.anchorZoom(), EPS);
        assertEquals(0.25f, port.anchorX(), EPS);
        assertEquals(0.8f, port.anchorY(), EPS);
        assertEquals(port, land);
    }

    @Test
    public void portraitOnlyFramingCentersLandscapeWithSameFillMode() {
        final VideoWallpaperState.Framing portrait =
                new VideoWallpaperState.Framing(SceneConfig.FILL_ASPECT_CROP, 1.6f, 0.2f, 0.7f);
        final VideoWallpaperState state = new VideoWallpaperState.Builder()
                .dualFraming(VideoWallpaperState.DualFraming.forSingleOrientation(false, portrait))
                .build();

        assertTrue(state.hasPortraitFraming());
        assertFalse(state.hasLandscapeFraming());
        assertFalse(state.hasDualOrientationFraming());

        final VideoWallpaperState.Framing activePort = state.framingForSurface(1440, 2560);
        assertEquals(portrait, activePort);

        final VideoWallpaperState.Framing activeLand = state.framingForSurface(2560, 1440);
        assertEquals(SceneConfig.FILL_ASPECT_CROP, activeLand.fillMode());
        assertEquals(VideoWallpaperState.DEFAULT_ANCHOR_ZOOM, activeLand.anchorZoom(), EPS);
        assertEquals(VideoWallpaperState.DEFAULT_ANCHOR_POS, activeLand.anchorX(), EPS);
        assertEquals(VideoWallpaperState.DEFAULT_ANCHOR_POS, activeLand.anchorY(), EPS);
    }

    @Test
    public void landscapeOnlyFramingCentersPortraitAndReportsCustomViewport() {
        final VideoWallpaperState.Framing landscape =
                new VideoWallpaperState.Framing(SceneConfig.FILL_ASPECT_FIT, 1.4f, 0.75f, 0.3f);
        final VideoWallpaperState state = new VideoWallpaperState.Builder()
                .dualFraming(VideoWallpaperState.DualFraming.forSingleOrientation(true, landscape))
                .build();

        assertFalse(state.hasPortraitFraming());
        assertTrue(state.hasLandscapeFraming());
        assertFalse(state.hasDualOrientationFraming());
        assertTrue(state.hasCustomAnchorViewport());

        final VideoWallpaperState.Framing activeLand = state.framingForSurface(2560, 1440);
        assertEquals(landscape, activeLand);

        final VideoWallpaperState.Framing unmeasured = state.framingForSurface(0, 0);
        assertEquals(landscape, unmeasured);

        final VideoWallpaperState.Framing activePort = state.framingForSurface(1440, 2560);
        assertEquals(SceneConfig.FILL_ASPECT_FIT, activePort.fillMode());
        assertEquals(VideoWallpaperState.DEFAULT_ANCHOR_ZOOM, activePort.anchorZoom(), EPS);
        assertEquals(VideoWallpaperState.DEFAULT_ANCHOR_POS, activePort.anchorX(), EPS);
        assertEquals(VideoWallpaperState.DEFAULT_ANCHOR_POS, activePort.anchorY(), EPS);
    }

    @Test
    public void dualOrientationRoundTripsJsonAndDetectsEffectiveConfigChanges() {
        final VideoWallpaperState.Framing portrait =
                new VideoWallpaperState.Framing(SceneConfig.FILL_ASPECT_CROP, 1.8f, 0.25f, 0.6f);
        final VideoWallpaperState.Framing landscape =
                new VideoWallpaperState.Framing(SceneConfig.FILL_ASPECT_FIT, 1.25f, 0.7f, 0.35f);
        final VideoWallpaperState original = new VideoWallpaperState.Builder()
                .wallpaperId("12345")
                .portraitFraming(portrait)
                .landscapeFraming(landscape)
                .build();

        assertTrue(original.hasDualOrientationFraming());
        assertEquals(portrait, original.framingForSurface(1440, 2560));
        assertEquals(landscape, original.framingForSurface(2560, 1440));

        final VideoWallpaperState restored = VideoWallpaperState.fromJson(original.toJson());
        assertTrue(original.hasSameEffectiveConfig(restored));
        assertEquals(original, restored);
        assertEquals(portrait, restored.framingForOrientation(false));
        assertEquals(landscape, restored.framingForOrientation(true));

        final VideoWallpaperState tweakedLandscape = restored.toBuilder()
                .landscapeFraming(new VideoWallpaperState.Framing(
                        SceneConfig.FILL_STRETCH, 1.25f, 0.7f, 0.35f))
                .build();
        assertFalse(restored.hasSameEffectiveConfig(tweakedLandscape));

        final VideoWallpaperState reset = tweakedLandscape.toBuilder()
                .resetAnchorViewport()
                .build();
        assertFalse(reset.hasPortraitFraming());
        assertFalse(reset.hasLandscapeFraming());
        assertFalse(reset.hasCustomAnchorViewport());
        assertEquals(SceneConfig.FILL_ASPECT_CROP, reset.framingForOrientation(false).fillMode());
        assertEquals(SceneConfig.FILL_ASPECT_CROP, reset.framingForOrientation(true).fillMode());
    }

    @Test
    public void framingClampsInvalidInputs() {
        final VideoWallpaperState.Framing clamped =
                new VideoWallpaperState.Framing(999, -5.0f, -2.0f, 3.0f);
        assertEquals(SceneConfig.DEFAULT_FILL_MODE, clamped.fillMode());
        assertEquals(PreviewViewportMath.MIN_ZOOM, clamped.anchorZoom(), EPS);
        assertEquals(0.0f, clamped.anchorX(), EPS);
        assertEquals(1.0f, clamped.anchorY(), EPS);

        final VideoWallpaperState.Framing nonFinite = new VideoWallpaperState.Framing(
                SceneConfig.FILL_ASPECT_FIT,
                Float.NaN,
                Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY);
        assertEquals(PreviewViewportMath.MIN_ZOOM, nonFinite.anchorZoom(), EPS);
        assertEquals(PreviewViewportMath.CENTER, nonFinite.anchorX(), EPS);
        assertEquals(PreviewViewportMath.CENTER, nonFinite.anchorY(), EPS);
    }

    @Test
    public void landscapeOnlyBuilderAndResetPreserveFillModeAndSquareSurfaceUsesPortrait() {
        final VideoWallpaperState.Framing landscape =
                new VideoWallpaperState.Framing(SceneConfig.FILL_ASPECT_FIT, 1.5f, 0.7f, 0.4f);
        final VideoWallpaperState landOnly = new VideoWallpaperState.Builder()
                .anchorViewport(1.9f, 0.1f, 0.9f)
                .landscapeFraming(landscape)
                .build();
        assertFalse(landOnly.hasPortraitFraming());
        assertTrue(landOnly.hasLandscapeFraming());
        assertTrue(landOnly.hasCustomAnchorViewport());
        // Square surface (w == h) resolves to portrait orientation, which is centered for landscape-only.
        final VideoWallpaperState.Framing square = landOnly.framingForSurface(1080, 1080);
        assertEquals(SceneConfig.FILL_ASPECT_FIT, square.fillMode());
        assertEquals(VideoWallpaperState.DEFAULT_ANCHOR_ZOOM, square.anchorZoom(), EPS);

        final VideoWallpaperState reset = landOnly.toBuilder().resetAnchorViewport().build();
        assertFalse(reset.hasPortraitFraming());
        assertFalse(reset.hasLandscapeFraming());
        assertFalse(reset.hasCustomAnchorViewport());
        assertEquals(SceneConfig.FILL_ASPECT_FIT, reset.getFillMode());
        assertEquals(SceneConfig.FILL_ASPECT_FIT, reset.framingForOrientation(true).fillMode());

        final VideoWallpaperState.DualFraming nullSafe =
                new VideoWallpaperState.DualFraming(null, false, null, false);
        assertEquals(VideoWallpaperState.Framing.DEFAULT, nullSafe.portrait());
        assertEquals(VideoWallpaperState.Framing.DEFAULT, nullSafe.landscape());
    }

    @Test
    public void legacyToBuilderFillModeChangePropagatesToLandscape() {
        final VideoWallpaperState legacy = new VideoWallpaperState.Builder()
                .fillMode(SceneConfig.FILL_ASPECT_CROP)
                .build();
        final VideoWallpaperState updated = legacy.toBuilder()
                .fillMode(SceneConfig.FILL_STRETCH)
                .build();
        assertEquals(SceneConfig.FILL_STRETCH, updated.framingForOrientation(false).fillMode());
        assertEquals(SceneConfig.FILL_STRETCH, updated.framingForOrientation(true).fillMode());

        final VideoWallpaperState viaDual = new VideoWallpaperState.Builder()
                .dualFraming(VideoWallpaperState.DualFraming.forSingleOrientation(
                        false,
                        new VideoWallpaperState.Framing(SceneConfig.FILL_ASPECT_CROP, 1.4f, 0.3f, 0.5f)))
                .fillMode(SceneConfig.FILL_STRETCH)
                .build();
        assertEquals(SceneConfig.FILL_STRETCH, viaDual.framingForOrientation(false).fillMode());
        assertEquals(SceneConfig.FILL_STRETCH, viaDual.framingForOrientation(true).fillMode());
        assertEquals(SceneConfig.FILL_STRETCH, viaDual.getLandscapeFraming().fillMode());
    }
}
