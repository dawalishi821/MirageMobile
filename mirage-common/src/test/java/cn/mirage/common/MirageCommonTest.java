package cn.mirage.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.net.InetAddress;
import java.util.Locale;

public final class MirageCommonTest {
    @After
    public void tearDown() {
        MirageLocale.setForcedLocale(null);
    }

    @Test
    public void sanitizeJsonCppStripsBomCommentsAndTrailingCommas() {
        final String raw = "\uFEFF{\n"
                + "  // line comment\n"
                + "  \"url\": \"https://example.com/*keep*/\",\n"
                + "  /* block comment */\n"
                + "  \"items\": [1, 2,],\n"
                + "}\n";
        final String clean = MirageJsonSanitizer.sanitizeJsonCpp(raw);
        assertTrue(clean.contains("\"url\": \"https://example.com/*keep*/\""));
        assertTrue(clean.contains("[1, 2]"));
        assertFalse(clean.contains("line comment"));
        assertFalse(clean.contains("block comment"));
    }

    @Test
    public void ssrfGuardBlocksPrivateAndTestNetAddresses() throws Exception {
        assertTrue(MirageSsrfGuard.isDisallowedDomainSuffix("localhost"));
        assertTrue(MirageSsrfGuard.isDisallowedDomainSuffix("foo.internal"));
        assertTrue(MirageSsrfGuard.isDisallowedDomainSuffix("router.home.arpa"));
        assertFalse(MirageSsrfGuard.isDisallowedDomainSuffix("steamcommunity.com"));

        assertTrue(MirageSsrfGuard.isPrivateOrReservedAddress(InetAddress.getByName("127.0.0.1")));
        assertTrue(MirageSsrfGuard.isPrivateOrReservedAddress(InetAddress.getByName("192.0.2.1")));
        assertTrue(MirageSsrfGuard.isPrivateOrReservedAddress(InetAddress.getByName("198.51.100.1")));
        assertTrue(MirageSsrfGuard.isPrivateOrReservedAddress(InetAddress.getByName("203.0.113.1")));
        assertTrue(MirageSsrfGuard.isPrivateOrReservedAddress(InetAddress.getByName("198.18.0.1")));
        assertTrue(MirageSsrfGuard.isVpnFakeIpAddress(InetAddress.getByName("198.18.0.1")));
        assertFalse(MirageSsrfGuard.isPrivateOrReservedAddress(InetAddress.getByName("1.1.1.1")));
        assertTrue(MirageSsrfGuard.isPrivateOrReservedAddress(InetAddress.getByName("::ffff:127.0.0.1")));
    }

    @Test
    public void localeSwitchesCleanlyAcrossForcedLocales() {
        MirageLocale.setForcedLocale(Locale.SIMPLIFIED_CHINESE);
        assertFalse(MirageLocale.isEnglish());
        assertEquals("中文", MirageLocale.tr("中文", "English"));

        MirageLocale.setForcedLocale(Locale.US);
        assertTrue(MirageLocale.isEnglish());
        assertEquals("English", MirageLocale.tr("中文", "English"));
        assertEquals("zh", MirageLocale.normalizeTag("zh-CN"));
        assertEquals("en", MirageLocale.normalizeTag("en_US"));
        assertEquals("", MirageLocale.normalizeTag("fr-FR"));
    }
}
