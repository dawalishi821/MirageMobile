package cn.mirage.mobilehelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.Surface;

import org.junit.Test;

public final class TabletLayoutTest {
    @Test
    public void windowLayoutClassifiesCompactMediumAndExpanded() {
        assertEquals(WindowLayout.WidthClass.COMPACT, WindowLayout.widthClass(360));
        assertEquals(WindowLayout.WidthClass.COMPACT, WindowLayout.widthClass(599));
        assertEquals(WindowLayout.WidthClass.MEDIUM, WindowLayout.widthClass(600));
        assertEquals(WindowLayout.WidthClass.MEDIUM, WindowLayout.widthClass(640));
        assertEquals(WindowLayout.WidthClass.MEDIUM, WindowLayout.widthClass(839));
        assertEquals(WindowLayout.WidthClass.EXPANDED, WindowLayout.widthClass(840));
        assertEquals(WindowLayout.WidthClass.EXPANDED, WindowLayout.widthClass(1138));
    }

    @Test
    public void navigationAdaptsAcrossCompactMediumLandscapeAndExpandedTablets() {
        // Phone portrait: bottom bar
        assertFalse(WindowLayout.usesTopCapsuleTabs(411, 915));
        assertFalse(WindowLayout.usesNavigationRail(411, 915));
        // Portrait tablet (e.g. 1440x2560 @ 360dpi = 640x1138dp): centered bottom bar for 3-col grid
        assertFalse(WindowLayout.usesTopCapsuleTabs(640, 1138));
        assertFalse(WindowLayout.usesNavigationRail(640, 1138));
        // Split-screen compact pane: bottom bar
        assertFalse(WindowLayout.usesTopCapsuleTabs(550, 640));
        assertFalse(WindowLayout.usesNavigationRail(550, 640));
        // Medium landscape window (600-839dp): left navigation rail
        assertFalse(WindowLayout.usesTopCapsuleTabs(720, 500));
        assertTrue(WindowLayout.usesNavigationRail(720, 500));
        // Expanded landscape tablet (e.g. 2560x1440 @ 360dpi = 1138x640dp): top capsule tabs
        assertTrue(WindowLayout.usesTopCapsuleTabs(1138, 640));
        assertFalse(WindowLayout.usesNavigationRail(1138, 640));
        // Wide square/tall tablet: top capsule tabs
        assertTrue(WindowLayout.usesTopCapsuleTabs(900, 1200));
        assertFalse(WindowLayout.usesNavigationRail(900, 1200));
        // Exact boundary checks & short-wide fallback to rail
        assertFalse(WindowLayout.usesTopCapsuleTabs(840, 359));
        assertTrue(WindowLayout.usesTopCapsuleTabs(840, 360));
        assertTrue(WindowLayout.usesSecondaryTabChrome(839, 600));
        assertFalse(WindowLayout.usesSecondaryTabChrome(840, 360));
        assertTrue(WindowLayout.usesNavigationRail(840, 350));
        assertFalse(WindowLayout.usesNavigationRail(600, 600));
        assertFalse(WindowLayout.isTabletDevice(null));
        assertEquals(0, WindowLayout.windowWidthDp(null));
        assertEquals(0, WindowLayout.windowHeightDp(null));
    }

    @Test
    public void workspaceSidebarsAndGridDensityAdaptAcrossBreakpoints() {
        assertFalse(WindowLayout.usesFilterSidebar(640, 1138));
        assertTrue(WindowLayout.usesFilterSidebar(840, 600));
        assertFalse(WindowLayout.usesFilterSidebar(840, 400));

        assertFalse(WindowLayout.usesInspectorPane(840, 600));
        assertTrue(WindowLayout.usesInspectorPane(900, 600));
        assertTrue(WindowLayout.usesInspectorPane(1138, 640));
        assertFalse(WindowLayout.usesInspectorPane(1138, 400));

        // Compact phone stays 2 columns regardless of density
        assertEquals(2, WallpaperGrid.computeColumns(395, 411, WallpaperGrid.Density.COMPACT));
        assertEquals(2, WallpaperGrid.computeColumns(395, 411, WallpaperGrid.Density.COMFORTABLE));
        assertEquals(2, WallpaperGrid.computeColumns(395, 411, WallpaperGrid.Density.LARGE));

        // Portrait medium tablet (640dp): 4 / 3 / 2 columns
        assertEquals(4, WallpaperGrid.computeColumns(624, 640, WallpaperGrid.Density.COMPACT));
        assertEquals(3, WallpaperGrid.computeColumns(624, 640, WallpaperGrid.Density.COMFORTABLE));
        assertEquals(2, WallpaperGrid.computeColumns(624, 640, WallpaperGrid.Density.LARGE));

        // Landscape tablet with inspector open (~786dp grid width): 5 / 4 / 3 columns
        assertEquals(5, WallpaperGrid.computeColumns(770, 786, WallpaperGrid.Density.COMPACT));
        assertEquals(4, WallpaperGrid.computeColumns(770, 786, WallpaperGrid.Density.COMFORTABLE));
        assertEquals(3, WallpaperGrid.computeColumns(770, 786, WallpaperGrid.Density.LARGE));

        // Landscape tablet full width (1138dp): 7 / 5 / 4 columns
        assertEquals(7, WallpaperGrid.computeColumns(1122, 1138, WallpaperGrid.Density.COMPACT));
        assertEquals(5, WallpaperGrid.computeColumns(1122, 1138, WallpaperGrid.Density.COMFORTABLE));
        assertEquals(4, WallpaperGrid.computeColumns(1122, 1138, WallpaperGrid.Density.LARGE));

        // Edge cases: ultra-narrow (<280dp), null density, sidebar-narrowed tablet, upper cap, out-of-range ordinal
        assertEquals(1, WallpaperGrid.computeColumns(240, 256, WallpaperGrid.Density.COMPACT));
        assertEquals(3, WallpaperGrid.computeColumns(576, 592, WallpaperGrid.Density.COMFORTABLE));
        assertEquals(3, WallpaperGrid.computeColumns(500, 516, WallpaperGrid.Density.COMPACT));
        assertEquals(3, WallpaperGrid.computeColumns(624, 640, null));
        assertEquals(7, WallpaperGrid.computeColumns(2400, 2416, WallpaperGrid.Density.COMPACT));
        assertEquals(WallpaperGrid.Density.COMFORTABLE, WallpaperGrid.Density.fromOrdinal(-1));
        assertEquals(WallpaperGrid.Density.COMFORTABLE, WallpaperGrid.Density.fromOrdinal(99));

        // BBCode stripping preserves non-BBCode brackets and strips Steam URLs with query parameters
        assertEquals("", WorkshopInspectorPane.stripBbCode(null));
        assertEquals("", WorkshopInspectorPane.stripBbCode("   "));
        assertEquals(
                "Hello world\n\nLine 2",
                WorkshopInspectorPane.stripBbCode(
                        "[b]Hello[/b] [url=https://steamcommunity.com/sharedfiles/filedetails/?id=123&t=1]"
                                + "world[/url]\r\n\n\nLine 2"));
        assertEquals(
                "[4K 60FPS] [Audio Responsive] Wallpaper",
                WorkshopInspectorPane.stripBbCode("[b][4K 60FPS][/b] [Audio Responsive] [i]Wallpaper[/i]"));
    }

    @Test
    public void twoPaneAndWideDialogRespectWidthAndHeightMinimums() {
        assertFalse(WindowLayout.usesCompactHeaderBanner(599));
        assertTrue(WindowLayout.usesCompactHeaderBanner(600));

        assertFalse(WindowLayout.usesTwoPaneDetails(640, 1138));
        assertFalse(WindowLayout.usesTwoPaneDetails(840, 439));
        assertTrue(WindowLayout.usesTwoPaneDetails(840, 440));
        assertFalse(WindowLayout.usesTwoPaneDetails(900, 400));
        assertTrue(WindowLayout.usesTwoPaneDetails(1138, 640));

        assertFalse(WindowLayout.usesInspectorPane(900, 439));
        assertTrue(WindowLayout.usesInspectorPane(900, 440));

        assertFalse(WindowLayout.usesWideDialog(719, 440));
        assertTrue(WindowLayout.usesWideDialog(720, 440));
        assertFalse(WindowLayout.usesWideDialog(640, 1138));
        assertFalse(WindowLayout.usesWideDialog(800, 380));
        assertTrue(WindowLayout.usesWideDialog(720, 480));
        assertTrue(WindowLayout.usesWideDialog(1138, 640));
    }

    @Test
    public void qrPreviewTransformCompensatesRotationForNaturalPortraitAndLandscapeSensors() {
        // Natural-portrait device (sensor=90, buffer=1920x1080 -> natural=1080x1920)
        QrScanActivity.PreviewTransformSpec rot0 = QrScanActivity.computePreviewTransform(
                1440, 2560, 1920, 1080, 90, Surface.ROTATION_0);
        assertEquals(0, rot0.rotationDegrees());
        assertEquals(1080f / 1440f, rot0.baseScaleX(), 1e-4f);
        assertEquals(1920f / 2560f, rot0.baseScaleY(), 1e-4f);
        assertEquals(1440f / 1080f, rot0.fillScale(), 1e-4f);

        QrScanActivity.PreviewTransformSpec rot90 = QrScanActivity.computePreviewTransform(
                2560, 1440, 1920, 1080, 90, Surface.ROTATION_90);
        assertEquals(-90, rot90.rotationDegrees());
        assertEquals(1080f / 2560f, rot90.baseScaleX(), 1e-4f);
        assertEquals(1920f / 1440f, rot90.baseScaleY(), 1e-4f);
        assertEquals(2560f / 1920f, rot90.fillScale(), 1e-4f);

        QrScanActivity.PreviewTransformSpec rot270 = QrScanActivity.computePreviewTransform(
                2560, 1440, 1920, 1080, 90, Surface.ROTATION_270);
        assertEquals(90, rot270.rotationDegrees());
        assertEquals(2560f / 1920f, rot270.fillScale(), 1e-4f);

        // Natural-landscape tablet (sensor=0, buffer=1920x1080 -> natural=1920x1080)
        QrScanActivity.PreviewTransformSpec tabletLand = QrScanActivity.computePreviewTransform(
                2560, 1600, 1920, 1080, 0, Surface.ROTATION_0);
        assertEquals(0, tabletLand.rotationDegrees());
        assertEquals(1600f / 1080f, tabletLand.fillScale(), 1e-4f);

        QrScanActivity.PreviewTransformSpec tabletPort = QrScanActivity.computePreviewTransform(
                1600, 2560, 1920, 1080, 0, Surface.ROTATION_90);
        assertEquals(-90, tabletPort.rotationDegrees());
        assertEquals(1600f / 1080f, tabletPort.fillScale(), 1e-4f);

        // 180-degree flip, sensorOrientation=270, and non-positive dimension guard
        QrScanActivity.PreviewTransformSpec rot180 = QrScanActivity.computePreviewTransform(
                1440, 2560, 1920, 1080, 90, Surface.ROTATION_180);
        assertEquals(180, rot180.rotationDegrees());
        QrScanActivity.PreviewTransformSpec sensor270 = QrScanActivity.computePreviewTransform(
                1440, 2560, 1920, 1080, 270, Surface.ROTATION_0);
        assertEquals(0, sensor270.rotationDegrees());
        QrScanActivity.PreviewTransformSpec zeroDims = QrScanActivity.computePreviewTransform(
                0, 0, 0, 0, 90, Surface.ROTATION_0);
        assertTrue(Float.isFinite(zeroDims.fillScale()) && zeroDims.fillScale() > 0f);
    }

    @Test
    public void wallpaperGridKeepsTileSizeWhenFilterSidebarExpands() {
        float[] scales = {2.0f, 2.25f, 3.0f};
        int[] unexpandedGridWidthDp = {590, 720, 793, 960, 1138};
        int sidebarWidthDp = WindowLayout.FILTER_SIDEBAR_WIDTH_DP + 1;
        for (float scale : scales) {
            int gapPx = Math.round(10f * scale);
            int insetPx = Math.round(8f * scale);
            int maxAvailPx = Math.round(1400f * scale);
            int sidebarPx = Math.round(sidebarWidthDp * scale);
            for (int baseWidthDp : unexpandedGridWidthDp) {
                int baseWidthPx = Math.round(baseWidthDp * scale);
                int expandedWidthPx = baseWidthPx - sidebarPx;
                for (WallpaperGrid.Density density : WallpaperGrid.Density.values()) {
                    WallpaperGrid.GridMetrics collapsed = WallpaperGrid.computeMetrics(
                            baseWidthPx, 0, gapPx, insetPx, maxAvailPx, scale, density);
                    WallpaperGrid.GridMetrics expanded = WallpaperGrid.computeMetrics(
                            expandedWidthPx, sidebarPx, gapPx, insetPx, maxAvailPx, scale, density);
                    assertEquals(
                            "Tile size must remain identical when filter sidebar expands",
                            collapsed.cellSide(),
                            expanded.cellSide());
                    assertTrue(expanded.columns() >= 1 && expanded.columns() <= collapsed.columns());
                    int usedWidth = expanded.columns() * expanded.cellSide()
                            + Math.max(0, expanded.columns() - 1) * gapPx;
                    int expandedAvailable = Math.min(expandedWidthPx - 2 * insetPx, maxAvailPx);
                    assertTrue("Expanded tiles must fit within available width", usedWidth <= expandedAvailable);
                }
            }
        }

        // Ultra-narrow edge case clamps cellSide to available width so a tile never overflows.
        WallpaperGrid.GridMetrics cramped = WallpaperGrid.computeMetrics(
                300, 500, 20, 16, 2800, 2.0f, WallpaperGrid.Density.LARGE);
        assertEquals(1, cramped.columns());
        assertTrue(cramped.cellSide() <= 300 - 32);
    }

    @Test
    public void previewMotion_capsLocalVideosSeparatelyFromAnimatedImages() {
        assertEquals(PreviewMotion.STANDARD_MAX_LOCAL_VIDEOS, PreviewMotion.maxConcurrentLocalVideos(false, false));
        assertEquals(PreviewMotion.STANDARD_MAX_LOCAL_VIDEOS - 1, PreviewMotion.maxConcurrentLocalVideos(false, true));
        assertEquals(PreviewMotion.LOW_END_MAX_LOCAL_VIDEOS, PreviewMotion.maxConcurrentLocalVideos(true, false));
        assertEquals(0, PreviewMotion.maxConcurrentLocalVideos(true, true));
        assertEquals(WorkshopImages.DETAIL_PREVIEW_MAX_BYTES, WorkshopImages.TILE_PREVIEW_MAX_BYTES);
        assertTrue(MirageApplication.isAnimatedListPreviewsEnabled(null));
    }

    @Test
    public void springPhysics_overshootsWhenBouncyAndSettlesMonotonicallyWhenCriticallyDamped() {
        float value = 0f;
        float velocity = 0f;
        float maxSeen = 0f;
        boolean settled = false;
        for (int frame = 0; frame < 180; frame++) {
            MirageViewMotion.SpringStep step = MirageViewMotion.stepSpring(
                    value, velocity, 1f,
                    MirageViewMotion.BOUNCY_DAMPING, MirageViewMotion.BOUNCY_STIFFNESS,
                    1f / 60f, 0.001f, 0.005f);
            value = step.value();
            velocity = step.velocity();
            maxSeen = Math.max(maxSeen, value);
            if (step.settled()) {
                settled = true;
                break;
            }
        }
        assertTrue("Bouncy spring should overshoot past target", maxSeen > 1.02f);
        assertTrue("Bouncy spring must settle cleanly", settled);
        assertEquals(1f, value, 1e-4f);

        // Critically damped spring approaches target without overshoot.
        value = 0f;
        velocity = 0f;
        settled = false;
        for (int frame = 0; frame < 180; frame++) {
            MirageViewMotion.SpringStep step = MirageViewMotion.stepSpring(
                    value, velocity, 300f,
                    1.0f, MirageViewMotion.SILKY_STIFFNESS,
                    1f / 60f, 0.5f, 3f);
            assertTrue("Critically damped spring must not overshoot", step.value() <= 300.01f);
            assertTrue("Critically damped spring must advance monotonically", step.value() >= value);
            value = step.value();
            velocity = step.velocity();
            if (step.settled()) {
                settled = true;
                break;
            }
        }
        assertTrue("Critically damped spring must settle cleanly", settled);
        assertEquals(300f, value, 1e-3f);
    }

    @Test
    public void wallpaperGridKeepsTileSizeAcrossAnimatedLeftAndRightSidebarFrames() {
        float scale = 2.25f;
        int fullWidthPx = Math.round(1138f * scale);
        int leftMaxPx = Math.round((WindowLayout.FILTER_SIDEBAR_WIDTH_DP + 1) * scale);
        int rightMaxPx = Math.round((WindowLayout.INSPECTOR_WIDTH_DP + 1) * scale);
        int gapPx = Math.round(10f * scale);
        int insetPx = Math.round(8f * scale);
        int maxAvailPx = Math.round(1440f * scale);
        for (WallpaperGrid.Density density : WallpaperGrid.Density.values()) {
            WallpaperGrid.GridMetrics baseline = WallpaperGrid.computeMetrics(
                    fullWidthPx, 0, gapPx, insetPx, maxAvailPx, scale, density);
            for (int pct = 0; pct <= 100; pct += 20) {
                int rightW = (rightMaxPx * pct) / 100;
                int leftW = (leftMaxPx * (100 - pct)) / 100;
                int totalSidebars = leftW + rightW;
                WallpaperGrid.GridMetrics frame = WallpaperGrid.computeMetrics(
                        fullWidthPx - totalSidebars, totalSidebars, gapPx, insetPx, maxAvailPx, scale, density);
                assertEquals(
                        "Tile size must remain constant on every sidebar slide frame",
                        baseline.cellSide(),
                        frame.cellSide());
            }
        }
    }

    @Test
    public void hitTestExactItemSlot_returnsItemIndexInsideBoundsAndMinusOneOutside() {
        // 3 columns, cellSide=100, gap=10 -> gridWidth=320, centered in width=360 (startX=20)
        // leadingCount=1 -> slot 0 is leading (-1), slot 1 is item 0, slot 2 is item 1, slot 3 is item 2
        assertEquals(-1, WallpaperGrid.hitTestExactItemSlot(5f, 50f, 360, 3, 100, 10, 1, 5, false));
        assertEquals(-1, WallpaperGrid.hitTestExactItemSlot(60f, 50f, 360, 3, 100, 10, 1, 5, false));
        assertEquals(0, WallpaperGrid.hitTestExactItemSlot(170f, 50f, 360, 3, 100, 10, 1, 5, false));
        assertEquals(1, WallpaperGrid.hitTestExactItemSlot(290f, 50f, 360, 3, 100, 10, 1, 5, false));
        assertEquals(2, WallpaperGrid.hitTestExactItemSlot(60f, 160f, 360, 3, 100, 10, 1, 5, false));
        assertEquals(-1, WallpaperGrid.hitTestExactItemSlot(290f, 400f, 360, 3, 100, 10, 1, 5, false));
        // RTL flips columns horizontally: right col (x=290) is slot 0 (leading), left col (x=60) is slot 2 (item 1).
        assertEquals(-1, WallpaperGrid.hitTestExactItemSlot(290f, 50f, 360, 3, 100, 10, 1, 5, true));
        assertEquals(1, WallpaperGrid.hitTestExactItemSlot(60f, 50f, 360, 3, 100, 10, 1, 5, true));
    }
}
