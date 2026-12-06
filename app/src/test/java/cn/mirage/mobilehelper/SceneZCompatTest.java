package cn.mirage.mobilehelper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

public final class SceneZCompatTest {
    @Test
    public void lookupLoadsAllBundledShadersAndReturnsDefensiveCopies() {
        byte[] frag1 = SceneZCompat.lookup("2078835426", "frag", 1L);
        byte[] vert1 = SceneZCompat.lookup("2078835426", "vert", 1L);
        byte[] frag2 = SceneZCompat.lookup("2084198056", "frag", 1L);
        byte[] vert2 = SceneZCompat.lookup("2084198056", "vert", 1L);

        assertNotNull(frag1);
        assertNotNull(vert1);
        assertNotNull(frag2);
        assertNotNull(vert2);
        assertTrue(new String(frag1, StandardCharsets.UTF_8).contains("gl_FragColor"));
        assertTrue(new String(vert1, StandardCharsets.UTF_8).contains("gl_Position"));
        assertTrue(new String(frag2, StandardCharsets.UTF_8).contains("g_AudioSpectrum16Left"));
        assertTrue(new String(vert2, StandardCharsets.UTF_8).contains("v_TexCoord"));

        byte[] copy = SceneZCompat.lookup("2078835426", "frag", 1L);
        assertNotNull(copy);
        copy[0] ^= (byte) 0xFF;
        byte[] secondRead = SceneZCompat.lookup("2078835426", "frag", 1L);
        assertArrayEquals(frag1, secondRead);

        assertNull(SceneZCompat.lookup("2084198056", "frag", 3_000_000_000L));
        assertNull(SceneZCompat.lookup("unknown", "frag", 1L));
    }
}
