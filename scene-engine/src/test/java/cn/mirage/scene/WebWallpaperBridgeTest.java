package cn.mirage.scene;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class WebWallpaperBridgeTest {
    @Test
    public void buildDocumentStartScriptLoadsShimAndSubstitutesVirtualOrigin() {
        final String script = WebWallpaperBridge.buildDocumentStartScript(false, 0.8f, 60, 2);
        assertTrue(script.contains("(function(cfg){"));
        assertTrue(script.contains(WebWallpaperServer.VIRTUAL_ORIGIN));
        assertFalse(script.contains("__MIRAGE_VIRTUAL_ORIGIN__"));
        assertTrue(script.contains("onShimReady"));
    }
}
