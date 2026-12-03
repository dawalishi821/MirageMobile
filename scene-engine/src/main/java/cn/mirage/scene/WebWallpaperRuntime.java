package cn.mirage.scene;

import android.app.Application;
import android.content.Context;
import android.util.Log;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import java.io.ByteArrayInputStream;
import java.util.Collections;
import java.util.regex.Pattern;

/**
 * Ensures multi-process {@link WebView} isolation when running inside the {@code :scene} process
 * and blocks untrusted Service Worker interception across web wallpapers.
 */
public final class WebWallpaperRuntime {
    private static final String  TAG          = "MirageScene";
    private static final Pattern UNSAFE_CHARS = Pattern.compile("[^a-zA-Z0-9_-]");
    private static       boolean sInitialized = false;
    private static       boolean sSwConfigured = false;

    private WebWallpaperRuntime() {}

    /**
     * Configures an isolated WebView data directory suffix in secondary processes before any
     * {@link WebView} instance is constructed.
     */
    public static synchronized void ensureInitialized(Context context) {
        if (!sInitialized) {
            sInitialized = true;
            final String processName = Application.getProcessName();
            if (processName != null) {
                final int colon = processName.indexOf(':');
                if (colon >= 0 && colon + 1 < processName.length()) {
                    final String suffix = UNSAFE_CHARS.matcher(processName.substring(colon + 1))
                            .replaceAll("_");
                    if (!suffix.isEmpty()) {
                        try {
                            WebView.setDataDirectorySuffix(suffix);
                        } catch (IllegalStateException e) {
                            Log.w(TAG, "WebView suffix already initialized: " + e.getMessage());
                        }
                    }
                }
            }
        }
    }

    /**
     * Lazily installs the ServiceWorker 403 block right before the first {@link WebView} is
     * constructed, avoiding eager Chromium initialization during {@code Application.onCreate()}.
     */
    static synchronized void ensureServiceWorkerBlocked() {
        if (sSwConfigured) {
            return;
        }
        try {
            final ServiceWorkerController sw = ServiceWorkerController.getInstance();
            sw.setServiceWorkerClient(new ServiceWorkerClient() {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                    return new WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            403,
                            "Forbidden",
                            Collections.singletonMap("Content-Length", "0"),
                            new ByteArrayInputStream(new byte[0]));
                }
            });
            sSwConfigured = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to install ServiceWorker block: " + e.getMessage());
        }
    }
}
