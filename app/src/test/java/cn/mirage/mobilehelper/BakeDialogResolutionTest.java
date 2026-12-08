package cn.mirage.mobilehelper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.Surface;

import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.VideoBakeProbe;
import cn.mirage.scene.WallpaperBakeConfig;

import org.junit.Test;

import java.util.Locale;

public final class BakeDialogResolutionTest {
    @Test
    public void orientPhysicalModeSizeSwapsOnlyQuarterTurns() {
        assertArrayEquals(
                new int[]{1272, 2800},
                BakeDialogPrefs.orientPhysicalModeSize(1272, 2800, Surface.ROTATION_0));
        assertArrayEquals(
                new int[]{2800, 1272},
                BakeDialogPrefs.orientPhysicalModeSize(1272, 2800, Surface.ROTATION_90));
        assertArrayEquals(
                new int[]{1272, 2800},
                BakeDialogPrefs.orientPhysicalModeSize(1272, 2800, Surface.ROTATION_180));
        assertArrayEquals(
                new int[]{2800, 1272},
                BakeDialogPrefs.orientPhysicalModeSize(1272, 2800, Surface.ROTATION_270));
    }

    @Test
    public void resolveSelectedDimsSupportsNativePresetAndCustom() {
        assertArrayEquals(
                new int[]{1272, 2800},
                BakeDialogPrefs.resolveSelectedDims(
                        BakeDialogPrefs.RES_NATIVE_INDEX, true, null, null, 16f / 9f, 1272, 2800));
        assertArrayEquals(
                new int[]{1272, 2800},
                BakeDialogPrefs.resolveSelectedDims(
                        BakeDialogPrefs.RES_NATIVE_INDEX, false, null, null, 16f / 9f, 1272, 2800));
        assertArrayEquals(
                new int[]{1080, 2400},
                BakeDialogPrefs.resolveSelectedDims(
                        BakeDialogPrefs.RES_NATIVE_INDEX, true, null, null, 16f / 9f, 1080, 2400));

        assertArrayEquals(
                new int[]{1080, 2376},
                BakeDialogPrefs.resolveSelectedDims(1, true, null, null, 16f / 9f, 1272, 2800));
        assertArrayEquals(
                new int[]{1920, 1080},
                BakeDialogPrefs.resolveSelectedDims(1, false, null, null, 16f / 9f, 1272, 2800));
        assertArrayEquals(
                new int[]{1600, 2560},
                BakeDialogPrefs.resolveSelectedDims(
                        BakeDialogPrefs.RES_CUSTOM_INDEX, true, 1600, 2560, 16f / 9f, 1272, 2800));
    }

    @Test
    public void resLabelsAlwaysIncludesNativeOptionWithDimensions() {
        try {
            AppLocale.setForcedLocale(Locale.SIMPLIFIED_CHINESE);
            String[] honorLabels = BakeDialogPrefs.resLabels(1272, 2800);
            assertEquals(4, honorLabels.length);
            assertEquals("本机分辨率（1272 × 2800）", honorLabels[BakeDialogPrefs.RES_NATIVE_INDEX]);

            String[] fhdLabels = BakeDialogPrefs.resLabels(1080, 2400);
            assertEquals(4, fhdLabels.length);
            assertEquals("本机分辨率（1080 × 2400）", fhdLabels[BakeDialogPrefs.RES_NATIVE_INDEX]);

            AppLocale.setForcedLocale(Locale.ENGLISH);
            String[] enLabels = BakeDialogPrefs.resLabels(1272, 2800);
            assertEquals("Native (1272 × 2800)", enLabels[BakeDialogPrefs.RES_NATIVE_INDEX]);
        } finally {
            AppLocale.setForcedLocale(null);
        }
    }

    @Test
    public void selectionNativeForcesCropAlignAndExplicitResolution() {
        BakeDialogPrefs.Selection nativeSel = new BakeDialogPrefs.Selection(
                1080, 30, 15, 2, true,
                false, true, true,
                1920, 1080, false, false);
        assertTrue(nativeSel.useNativeResolution());
        assertFalse(nativeSel.useCustomResolution());
        assertTrue(nativeSel.cropAlign());
        assertTrue(nativeSel.usesExplicitResolution());
        assertEquals(SceneConfig.FILL_ASPECT_CROP, nativeSel.fillMode());

        BakeDialogPrefs.Selection canonicalNative = new BakeDialogPrefs.Selection(
                1080, 30, 15, 2, true,
                0.5f, 0.5f, 0.5f,
                false, true, true,
                1920, 1080, 1272, 2800,
                false, false);
        assertTrue(canonicalNative.cropAlign());
        assertFalse(canonicalNative.useCustomResolution());
        assertTrue(canonicalNative.usesExplicitResolution());

        BakeDialogPrefs.Selection presetUncropped = new BakeDialogPrefs.Selection(
                1080, 30, 15, 2, true,
                false, false, false,
                1920, 1080, false, false);
        assertFalse(presetUncropped.usesExplicitResolution());
        assertEquals(SceneConfig.FILL_ASPECT_FIT, presetUncropped.fillMode());

        BakeDialogPrefs.Selection customSel = new BakeDialogPrefs.Selection(
                1080, 30, 15, 2, true,
                false, false, true,
                1600, 2560, false, false);
        assertTrue(customSel.usesExplicitResolution());
        assertEquals(SceneConfig.FILL_ASPECT_FIT, customSel.fillMode());
    }

    @Test
    public void sceneExportOptionsPreservesExplicitNativeDimensions() {
        SceneExportOptions opts = new SceneExportOptions(
                4, false, true,
                WallpaperBakeConfig.DEFAULT_SHORT_EDGE, 30, 15, 2, true,
                0.5f, 0.5f, true, 1272, 2800);
        assertTrue(opts.hasBakeCustomResolution());
        assertEquals(SceneConfig.FILL_ASPECT_CROP, opts.bakeFillMode());
        assertArrayEquals(new int[]{1272, 2800}, opts.resolveBakeDimensions(1080, 1920, 16f / 9f));
    }

    @Test
    public void videoDialogLabelsAndDurationResolutionSupportSourceDefaults() {
        VideoBakeProbe.Info info = new VideoBakeProbe.Info(
                3840, 2160, 3840, 2160, 0, 14_200L, 60.0f, true,
                "video/hevc", "audio/mp4a-latm", 48_000, 2,
                0, 0, 0, 0, VideoBakeProbe.TONE_MAP_NONE, "");
        try {
            AppLocale.setForcedLocale(Locale.SIMPLIFIED_CHINESE);
            String[] fpsLabels = BakeDialogPrefs.videoFpsLabels(info);
            assertEquals(4, fpsLabels.length);
            assertEquals("保持原帧率（60 fps）", fpsLabels[0]);

            String[] durLabels = BakeDialogPrefs.videoDurationLabels(info);
            assertEquals(6, durLabels.length);
            assertEquals("完整视频（14.2 秒）", durLabels[0]);
        } finally {
            AppLocale.setForcedLocale(null);
        }

        assertEquals(
                WallpaperBakeConfig.DURATION_FULL_SOURCE,
                BakeDialogPrefs.resolveSelectedVideoDuration(0, null));
        assertEquals(15, BakeDialogPrefs.resolveSelectedVideoDuration(2, null));
        assertEquals(
                25,
                BakeDialogPrefs.resolveSelectedVideoDuration(BakeDialogPrefs.VIDEO_DURATION_CUSTOM_INDEX, 25));
    }

    @Test
    public void outputOrientationOrientsScreenDimensionsAndTriggersExplicitResolutionWhenCropped() {
        assertArrayEquals(
                new int[]{2560, 1440},
                BakeDialogPrefs.applyOrientation(2560, 1440, BakeDialogPrefs.ORIENTATION_AUTO));
        assertArrayEquals(
                new int[]{2560, 1440},
                BakeDialogPrefs.applyOrientation(1440, 2560, BakeDialogPrefs.ORIENTATION_LANDSCAPE));
        assertArrayEquals(
                new int[]{1440, 2560},
                BakeDialogPrefs.applyOrientation(2560, 1440, BakeDialogPrefs.ORIENTATION_PORTRAIT));
        assertArrayEquals(
                new int[]{1440, 2560},
                BakeDialogPrefs.applyOrientation(1440, 2560, 99));

        BakeDialogPrefs.Selection portraitCropped = new BakeDialogPrefs.Selection(
                1080, 30, 15, 2, true,
                true, false, false,
                1920, 1080, false, false,
                BakeDialogPrefs.ORIENTATION_PORTRAIT);
        assertEquals(BakeDialogPrefs.ORIENTATION_PORTRAIT, portraitCropped.outputOrientation());
        assertFalse(portraitCropped.usesExplicitResolution());
        assertTrue(portraitCropped.requiresExplicitOutputDimensions());

        BakeDialogPrefs.Selection uncropped = new BakeDialogPrefs.Selection(
                1080, 30, 15, 2, true,
                false, false, false,
                1920, 1080, false, false,
                BakeDialogPrefs.ORIENTATION_PORTRAIT);
        assertFalse(uncropped.requiresExplicitOutputDimensions());

        BakeDialogPrefs.Selection landscapeCropped = new BakeDialogPrefs.Selection(
                1080, 30, 15, 2, true,
                true, false, false,
                1920, 1080, false, false,
                BakeDialogPrefs.ORIENTATION_LANDSCAPE);
        assertTrue(landscapeCropped.requiresExplicitOutputDimensions());

        BakeDialogPrefs.Selection nativeAuto = new BakeDialogPrefs.Selection(
                1080, 30, 15, 2, true,
                true, true, false,
                1920, 1080, false, false,
                BakeDialogPrefs.ORIENTATION_AUTO);
        assertTrue(nativeAuto.requiresExplicitOutputDimensions());

        BakeDialogPrefs.Selection customAuto = new BakeDialogPrefs.Selection(
                1080, 30, 15, 2, true,
                false, false, true,
                1600, 2560, false, false,
                BakeDialogPrefs.ORIENTATION_AUTO);
        assertTrue(customAuto.requiresExplicitOutputDimensions());

        assertArrayEquals(
                new int[]{1, 1},
                BakeDialogPrefs.applyOrientation(0, -5, BakeDialogPrefs.ORIENTATION_LANDSCAPE));
    }
}
