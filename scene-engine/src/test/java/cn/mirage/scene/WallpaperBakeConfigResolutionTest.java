package cn.mirage.scene;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class WallpaperBakeConfigResolutionTest {
    @Test
    public void resolveNativeResolutionPreservesPhysicalPanelsWithinBounds() {
        assertArrayEquals(new int[]{1272, 2800}, WallpaperBakeConfig.resolveNativeResolution(1272, 2800));
        assertArrayEquals(new int[]{2800, 1272}, WallpaperBakeConfig.resolveNativeResolution(2800, 1272));
        assertArrayEquals(new int[]{1080, 2400}, WallpaperBakeConfig.resolveNativeResolution(1080, 2400));
        assertArrayEquals(new int[]{1440, 3200}, WallpaperBakeConfig.resolveNativeResolution(1440, 3200));
    }

    @Test
    public void resolveNativeResolutionAlignsOddAndScalesOversizedPanels() {
        final int[] odd = WallpaperBakeConfig.resolveNativeResolution(1081, 2399);
        assertEquals(0, odd[0] & 1);
        assertEquals(0, odd[1] & 1);
        assertArrayEquals(new int[]{1080, 2398}, odd);

        assertArrayEquals(new int[]{2160, 2880}, WallpaperBakeConfig.resolveNativeResolution(2400, 3200));
        assertArrayEquals(new int[]{1536, 3840}, WallpaperBakeConfig.resolveNativeResolution(1600, 4000));
        assertArrayEquals(new int[]{3840, 1536}, WallpaperBakeConfig.resolveNativeResolution(4000, 1600));

        assertArrayEquals(new int[]{1080, 1920}, WallpaperBakeConfig.resolveNativeResolution(0, 0));
        assertArrayEquals(new int[]{1080, 1920}, WallpaperBakeConfig.resolveNativeResolution(-100, 2800));
    }
}
