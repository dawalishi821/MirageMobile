package cn.mirage.steam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Locale;

import org.junit.Test;

public class SteamCoreUnitTest {
    @Test
    public void ssrfGuardRejectsLoopbackPrivateAndObfuscatedHosts() {
        assertTrue(SteamSsrfGuard.isDisallowedHost(null));
        assertTrue(SteamSsrfGuard.isDisallowedHost(""));
        assertTrue(SteamSsrfGuard.isDisallowedHost("localhost"));
        assertTrue(SteamSsrfGuard.isDisallowedHost("sub.localhost."));
        assertTrue(SteamSsrfGuard.isDisallowedHost("127.0.0.1"));
        assertTrue(SteamSsrfGuard.isDisallowedHost("10.0.0.1"));
        assertTrue(SteamSsrfGuard.isDisallowedHost("192.168.1.1"));
        assertTrue(SteamSsrfGuard.isDisallowedHost("169.254.169.254"));
        assertTrue(SteamSsrfGuard.isDisallowedHost("127.1"));
        assertTrue(SteamSsrfGuard.isDisallowedHost("2130706433"));
        assertTrue(SteamSsrfGuard.isDisallowedHost("[::1]"));
        assertTrue(SteamSsrfGuard.isDisallowedHost("::ffff:127.0.0.1"));
        assertFalse(SteamSsrfGuard.isDisallowedHost("api.steampowered.com"));
        assertFalse(SteamSsrfGuard.isDisallowedHost("steamcommunity.com"));
    }

    @Test
    public void workshopTagFilterHandlesKnownUnknownAndAll() {
        WorkshopTagFilter all = WorkshopTagFilter.types(new String[]{"Video", "all"});
        assertTrue(all.requiredTags().isEmpty());
        assertTrue(all.excludedTags().isEmpty());

        WorkshopTagFilter video = WorkshopTagFilter.types(new String[]{"video"});
        assertEquals(List.of("Video"), video.requiredTags());
        assertTrue(video.excludedTags().isEmpty());

        WorkshopTagFilter unknown = WorkshopTagFilter.types(new String[]{"unknown", "Video"});
        assertTrue(unknown.requiredTags().isEmpty());
        assertEquals(List.of("Scene", "Web", "Preset"), unknown.excludedTags());
    }

    @Test
    public void jsonSanitizerStripsCommentsAndTrailingCommas() {
        String raw = "{ /* block */ \"a\": \"http://example.com\", // line\n \"b\": [1, 2,], }";
        String sanitized = JsonSanitizer.sanitizeJsonCpp(raw);
        assertTrue(sanitized.contains("\"http://example.com\""));
        assertFalse(sanitized.contains("block"));
        assertFalse(sanitized.contains("// line"));
        assertFalse(sanitized.contains(",]"));
    }

    @Test
    public void directConfigurationValidatesHexKeyAndHttpsAndClearsKey() {
        String hex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        DirectWorkshopDownload.Configuration cfg = new DirectWorkshopDownload.Configuration(
                hex, List.of("https://cdn.example.com/"));
        byte[] copy = cfg.copyContentKey();
        assertEquals(32, copy.length);
        assertEquals(0x01, copy[0] & 0xFF);
        cfg.clear();
        for (byte b : cfg.copyContentKey()) {
            assertEquals(0, b);
        }

        try {
            new DirectWorkshopDownload.Configuration("not-hex", List.of("https://cdn.example.com/"));
            fail("Expected IllegalArgumentException for invalid hex key");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
        try {
            new DirectWorkshopDownload.Configuration(hex, List.of("http://insecure.example.com/"));
            fail("Expected IllegalArgumentException for HTTP provider");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    @Test
    public void steamLocaleSwitchesBetweenChineseAndEnglish() {
        Locale previous = SteamLocale.currentLocale();
        try {
            SteamLocale.setForcedLocale(Locale.ENGLISH);
            assertTrue(SteamLocale.isEnglish());
            assertEquals("Hello", SteamLocale.tr("你好", "Hello"));
            SteamLocale.setForcedLocale(Locale.SIMPLIFIED_CHINESE);
            assertFalse(SteamLocale.isEnglish());
            assertEquals("你好", SteamLocale.tr("你好", "Hello"));
        } finally {
            SteamLocale.setForcedLocale(previous);
        }
    }
}
