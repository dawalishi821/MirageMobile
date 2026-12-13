package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * Unit tests for {@link OriginOsBlurCompat} device matching and {@code wallpaper_apply_info}
 * JSON rewriting rules.
 */
public final class OriginOsBlurCompatTest {
    private static final String APP_PACKAGE = "cn.mirage.mobilehelper";

    @Test
    public void isOriginOsDeviceMatchesVivoAndIqooOnly() {
        assertTrue(OriginOsBlurCompat.isOriginOsDevice("vivo", "vivo"));
        assertTrue(OriginOsBlurCompat.isOriginOsDevice("VIVO", "iQOO"));
        assertTrue(OriginOsBlurCompat.isOriginOsDevice("unknown", "iqoo"));
        assertFalse(OriginOsBlurCompat.isOriginOsDevice("HONOR", "HONOR"));
        assertFalse(OriginOsBlurCompat.isOriginOsDevice("Xiaomi", "Redmi"));
        assertFalse(OriginOsBlurCompat.isOriginOsDevice(null, null));
    }

    @Test
    public void rewriteApplyInfoRewritesThirdPartyLiveWallpaperByPackage() throws Exception {
        String input = "{\"packageName\":\"cn.mirage.mobilehelper\",\"service\":\"other\","
                + "\"type\":2,\"subType\":6,\"extra\":\"keep\"}";
        String updated = OriginOsBlurCompat.rewriteApplyInfoIfNeeded(input, APP_PACKAGE);
        assertNotNull(updated);

        JSONObject parsed = new JSONObject(updated);
        assertEquals(0, parsed.getInt("subType"));
        assertEquals("keep", parsed.getString("extra"));
    }

    @Test
    public void rewriteApplyInfoRewritesByMirageServiceName() throws Exception {
        String input = "{\"packageName\":\"\",\"service\":\""
                + MirageVideoWallpaperService.class.getName()
                + "\",\"type\":2,\"subType\":6}";
        String updated = OriginOsBlurCompat.rewriteApplyInfoIfNeeded(input, APP_PACKAGE);
        assertNotNull(updated);

        JSONObject parsed = new JSONObject(updated);
        assertEquals(0, parsed.getInt("subType"));
    }

    @Test
    public void rewriteApplyInfoIgnoresOtherAppsAlreadyRestoredStaticAndMalformedJson() {
        String otherApp = "{\"packageName\":\"com.example.other\",\"service\":\"com.example.Svc\","
                + "\"type\":2,\"subType\":6}";
        assertNull(OriginOsBlurCompat.rewriteApplyInfoIfNeeded(otherApp, APP_PACKAGE));

        String alreadyRestored = "{\"packageName\":\"cn.mirage.mobilehelper\","
                + "\"type\":2,\"subType\":0}";
        assertNull(OriginOsBlurCompat.rewriteApplyInfoIfNeeded(alreadyRestored, APP_PACKAGE));

        String staticWallpaper = "{\"packageName\":\"cn.mirage.mobilehelper\","
                + "\"type\":1,\"subType\":6}";
        assertNull(OriginOsBlurCompat.rewriteApplyInfoIfNeeded(staticWallpaper, APP_PACKAGE));

        assertNull(OriginOsBlurCompat.rewriteApplyInfoIfNeeded(null, APP_PACKAGE));
        assertNull(OriginOsBlurCompat.rewriteApplyInfoIfNeeded("", APP_PACKAGE));
        assertNull(OriginOsBlurCompat.rewriteApplyInfoIfNeeded("{bad json", APP_PACKAGE));
        assertNull(OriginOsBlurCompat.rewriteApplyInfoIfNeeded(alreadyRestored, null));
        assertNull(OriginOsBlurCompat.rewriteApplyInfoIfNeeded(alreadyRestored, ""));
    }
}
