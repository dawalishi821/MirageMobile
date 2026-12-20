package cn.mirage.scene;

import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Serves Wallpaper Engine {@code web} wallpaper assets to {@link android.webkit.WebView}
 * over a per-wallpaper isolated virtual HTTPS origin ({@code https://wp-<hash>.mirage.local/})
 * with strict path containment, HTTP {@code Range} support, CSP hardening, and early shim injection.
 */
final class WebWallpaperServer {
    static final String VIRTUAL_HOST        = "mirage.local";
    static final String VIRTUAL_HOST_SUFFIX = "." + VIRTUAL_HOST;
    static final String VIRTUAL_ORIGIN      = "https://" + VIRTUAL_HOST;

    private static final String ENTRY_CSP =
            "default-src 'self' https: data: blob: 'unsafe-inline' 'unsafe-eval'; "
                    + "connect-src 'self' https: data: blob:; "
                    + "frame-src 'none'; "
                    + "child-src 'none'; "
                    + "object-src 'none'; "
                    + "worker-src 'none'; "
                    + "base-uri 'self'; "
                    + "form-action 'none'";
    private static final String SVG_CSP =
            "sandbox; default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'";
    private static final long    MAX_ENTRY_HTML_BYTES = 8L * 1024L * 1024L;
    private static final int     LOCAL_STREAM_BUFFER_BYTES = 64 * 1024;
    // Local assets already reside on local flash; prevent Chromium from duplicating them
    // into WebView's HTTP disk and memory cache.
    private static final String  LOCAL_ASSET_CACHE_CONTROL = "no-store";
    private static final byte[]  EMPTY_BYTES = new byte[0];
    private static final Map<String, String> MIME_TYPES = new HashMap<>();

    static {
        MIME_TYPES.put("html", "text/html");
        MIME_TYPES.put("htm", "text/html");
        MIME_TYPES.put("js", "application/javascript");
        MIME_TYPES.put("mjs", "application/javascript");
        MIME_TYPES.put("css", "text/css");
        MIME_TYPES.put("json", "application/json");
        MIME_TYPES.put("wasm", "application/wasm");
        MIME_TYPES.put("png", "image/png");
        MIME_TYPES.put("jpg", "image/jpeg");
        MIME_TYPES.put("jpeg", "image/jpeg");
        MIME_TYPES.put("gif", "image/gif");
        MIME_TYPES.put("webp", "image/webp");
        MIME_TYPES.put("svg", "image/svg+xml");
        MIME_TYPES.put("ico", "image/x-icon");
        MIME_TYPES.put("mp4", "video/mp4");
        MIME_TYPES.put("m4v", "video/mp4");
        MIME_TYPES.put("webm", "video/webm");
        MIME_TYPES.put("ogv", "video/ogg");
        MIME_TYPES.put("mp3", "audio/mpeg");
        MIME_TYPES.put("ogg", "audio/ogg");
        MIME_TYPES.put("wav", "audio/wav");
        MIME_TYPES.put("flac", "audio/flac");
        MIME_TYPES.put("m4a", "audio/mp4");
        MIME_TYPES.put("aac", "audio/aac");
        MIME_TYPES.put("woff", "font/woff");
        MIME_TYPES.put("woff2", "font/woff2");
        MIME_TYPES.put("ttf", "font/ttf");
        MIME_TYPES.put("otf", "font/otf");
        MIME_TYPES.put("txt", "text/plain");
        MIME_TYPES.put("atlas", "text/plain");
        MIME_TYPES.put("moc", "application/octet-stream");
        MIME_TYPES.put("moc3", "application/octet-stream");
        MIME_TYPES.put("skel", "application/octet-stream");
        MIME_TYPES.put("bin", "application/octet-stream");
    }

    private final File   rootCanonical;
    private final String rootPrefix;
    private final File   entryCanonical;
    private final String entryRelPath;
    private final String originHost;
    private final String originUrl;
    private volatile JSONObject projectDefaults;
    private volatile boolean servedAudioAsset = false;

    WebWallpaperServer(File rootDir, String entryRelPath) throws IOException {
        if (rootDir == null || !rootDir.isDirectory()) {
            throw new IOException("Invalid web wallpaper root directory");
        }
        this.rootCanonical = rootDir.getCanonicalFile();
        final String path = rootCanonical.getPath();
        this.rootPrefix = path.endsWith(File.separator) ? path : path + File.separator;
        final String cleanEntry = (entryRelPath == null || entryRelPath.trim().isEmpty())
                ? "index.html" : entryRelPath.trim().replace('\\', '/');
        final File resolved = resolveLocalFile(cleanEntry);
        if (resolved == null) {
            throw new IOException("Web wallpaper entry file not found: " + cleanEntry);
        }
        this.entryCanonical = resolved.getCanonicalFile();
        this.entryRelPath = rootCanonical.toPath().relativize(entryCanonical.toPath())
                .toString().replace('\\', '/');
        this.originHost = "wp-" + shortHashHex(this.rootCanonical.getPath()) + VIRTUAL_HOST_SUFFIX;
        this.originUrl = "https://" + this.originHost;
    }

    private static String shortHashHex(String input) {
        return SceneIo.shortSha256Hex(input);
    }

    String originHost() {
        return originHost;
    }

    String originUrl() {
        return originUrl;
    }

    boolean isOwnHost(String host) {
        return host != null && originHost.equalsIgnoreCase(host.trim());
    }

    JSONObject loadProjectDefaults() {
        final JSONObject defaults = WebWallpaperBridge.buildProjectDefaultsJson(
                new File(rootCanonical, "project.json"));
        this.projectDefaults = defaults;
        return defaults;
    }

    JSONObject getProjectDefaults() {
        return projectDefaults;
    }

    boolean hasServedAudioAsset() {
        return servedAudioAsset;
    }

    String entryUrl() {
        final StringBuilder sb = new StringBuilder(originUrl);
        for (String seg : entryRelPath.split("/")) {
            if (!seg.isEmpty()) {
                sb.append('/').append(encodePathSegment(seg));
            }
        }
        return sb.toString();
    }

    private static String encodePathSegment(String seg) {
        try {
            return URLEncoder.encode(seg, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return seg;
        }
    }

    File resolveLocalFile(String rawRelPath) {
        if (rawRelPath == null || rawRelPath.isEmpty() || rawRelPath.indexOf('\0') >= 0) {
            return null;
        }
        String normalized = rawRelPath.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isEmpty()) {
            if (entryRelPath == null || entryRelPath.isEmpty()) {
                return null;
            }
            normalized = entryRelPath;
        }
        for (String part : normalized.split("/")) {
            if ("..".equals(part)) {
                return null;
            }
        }
        try {
            final File candidate = new File(rootCanonical, normalized).getCanonicalFile();
            if (!candidate.getPath().startsWith(rootPrefix) || !candidate.isFile()) {
                return null;
            }
            return candidate;
        } catch (IOException ignored) {
            return null;
        }
    }

    static String mimeTypeForPath(String path) {
        if (path == null) {
            return "application/octet-stream";
        }
        final int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        final int dot = path.lastIndexOf('.');
        if (dot <= slash || dot + 1 >= path.length()) {
            return "application/octet-stream";
        }
        final String ext = path.substring(dot + 1).toLowerCase(Locale.ROOT);
        final String mime = MIME_TYPES.get(ext);
        return mime != null ? mime : "application/octet-stream";
    }

    static long[] parseRangeHeader(String rangeHeader, long totalLength) {
        if (rangeHeader == null || totalLength <= 0L) {
            return null;
        }
        final String trimmed = rangeHeader.trim().toLowerCase(Locale.ROOT);
        if (!trimmed.startsWith("bytes=")) {
            return null;
        }
        String spec = trimmed.substring("bytes=".length());
        final int comma = spec.indexOf(',');
        if (comma >= 0) {
            spec = spec.substring(0, comma);
        }
        final int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        final String startPart = spec.substring(0, dash).trim();
        final String endPart = spec.substring(dash + 1).trim();
        try {
            final long start;
            final long end;
            if (startPart.isEmpty()) {
                final long suffix = Long.parseLong(endPart);
                if (suffix <= 0L) {
                    return null;
                }
                start = Math.max(0L, totalLength - suffix);
                end = totalLength - 1L;
            } else {
                start = Long.parseLong(startPart);
                end = endPart.isEmpty()
                        ? (totalLength - 1L)
                        : Math.min(totalLength - 1L, Long.parseLong(endPart));
            }
            if (start < 0L || start >= totalLength || end < start) {
                return null;
            }
            return new long[]{start, end};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static String injectIntoEntryHtml(String html, String documentStartScript) {
        return WebWallpaperHtmlSanitizer.injectIntoEntryHtml(html, documentStartScript);
    }

    static boolean isBlockedExternalHost(String host) {
        return WebWallpaperSsrfGuard.isBlockedExternalHost(host);
    }

    private static final int EXTERNAL_CONNECT_TIMEOUT_MS = 6000;
    private static final int EXTERNAL_READ_TIMEOUT_MS    = 8000;
    private static final long EXTERNAL_TOTAL_DEADLINE_MS = 10_000L;
    private static final int MAX_EXTERNAL_BODY_BYTES     = 16 * 1024 * 1024;
    private static final int MAX_EXTERNAL_REDIRECTS      = 3;
    private static final int MAX_EXTERNAL_CONCURRENCY    = 4;
    private static final long EXTERNAL_STREAM_IDLE_REAP_NS = TimeUnit.SECONDS.toNanos(25);
    private static final long EXTERNAL_HOP_MAX_TIMEOUT_MS =
            EXTERNAL_CONNECT_TIMEOUT_MS + EXTERNAL_READ_TIMEOUT_MS + 4000L;
    private static final java.util.regex.Pattern VALID_MIME_TYPE =
            java.util.regex.Pattern.compile("^[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+$");
    private static final Semaphore EXTERNAL_CONCURRENCY  = new Semaphore(MAX_EXTERNAL_CONCURRENCY);
    static final Set<BoundedResponseInputStream> ACTIVE_EXTERNAL_STREAMS =
            ConcurrentHashMap.newKeySet();
    private static final String[] FORWARDED_RESP_HEADERS = {
            "Access-Control-Allow-Origin",
            "Access-Control-Allow-Methods",
            "Access-Control-Allow-Headers",
            "Access-Control-Expose-Headers",
            "Access-Control-Max-Age",
            "Content-Range",
            "Accept-Ranges",
            "Cache-Control",
            "ETag",
            "Last-Modified",
            "Vary",
            "X-Frame-Options",
            "Content-Security-Policy"
    };

    private static final OkHttpClient EXTERNAL_HTTP_CLIENT = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(WebWallpaperSsrfGuard.GUARDED_DNS)
            .socketFactory(WebWallpaperSsrfGuard.socketFactory(EXTERNAL_CONNECT_TIMEOUT_MS))
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(EXTERNAL_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(EXTERNAL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(EXTERNAL_HOP_MAX_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build();

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static void reapStaleExternalStreams() {
        final long now = System.nanoTime();
        for (BoundedResponseInputStream stream : ACTIVE_EXTERNAL_STREAMS) {
            if (now - stream.lastReadNs > EXTERNAL_STREAM_IDLE_REAP_NS) {
                try {
                    stream.close();
                } catch (IOException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }
    }

    private WebResourceResponse fetchPublicHttpsResource(
            Uri uri, String method, Map<String, String> requestHeaders) {
        final String upperMethod = method != null ? method.trim().toUpperCase(Locale.ROOT) : "GET";
        if (!"GET".equals(upperMethod) && !"HEAD".equals(upperMethod) && !"OPTIONS".equals(upperMethod)) {
            return externalErrorResponse();
        }
        if (!EXTERNAL_CONCURRENCY.tryAcquire()) {
            reapStaleExternalStreams();
            if (!EXTERNAL_CONCURRENCY.tryAcquire()) {
                return externalErrorResponse();
            }
        }
        boolean releasePermitHere = true;
        Response response = null;
        BoundedResponseInputStream stream = null;
        try {
            final long deadlineNs =
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(EXTERNAL_TOTAL_DEADLINE_MS);
            HttpUrl currentUrl = HttpUrl.parse(uri.toString());
            if (currentUrl == null || !"https".equalsIgnoreCase(currentUrl.scheme())
                    || isBlockedExternalHost(currentUrl.host())) {
                return externalErrorResponse();
            }
            for (int hop = 0; hop <= MAX_EXTERNAL_REDIRECTS; hop++) {
                final long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    return externalErrorResponse();
                }
                final long hopTimeoutMs = Math.max(
                        1L, Math.min(EXTERNAL_HOP_MAX_TIMEOUT_MS, TimeUnit.NANOSECONDS.toMillis(remainingNs)));
                final Request.Builder reqBuilder = new Request.Builder().url(currentUrl);
                if ("HEAD".equals(upperMethod)) {
                    reqBuilder.head();
                } else if ("OPTIONS".equals(upperMethod)) {
                    reqBuilder.method("OPTIONS", null);
                } else {
                    reqBuilder.get();
                }
                if (requestHeaders != null) {
                    for (Map.Entry<String, String> entry : requestHeaders.entrySet()) {
                        final String k = entry.getKey();
                        final String v = entry.getValue();
                        if (k == null || v == null) {
                            continue;
                        }
                        if ("Accept".equalsIgnoreCase(k)
                                || "Range".equalsIgnoreCase(k)
                                || "Origin".equalsIgnoreCase(k)
                                || "Access-Control-Request-Method".equalsIgnoreCase(k)
                                || "Access-Control-Request-Headers".equalsIgnoreCase(k)) {
                            reqBuilder.header(k, v);
                        }
                    }
                }
                final OkHttpClient hopClient = EXTERNAL_HTTP_CLIENT.newBuilder()
                        .callTimeout(hopTimeoutMs, TimeUnit.MILLISECONDS)
                        .build();
                response = hopClient.newCall(reqBuilder.build()).execute();
                final int status = response.code();
                if (isRedirectStatus(status)) {
                    final String location = response.header("Location");
                    response.close();
                    response = null;
                    if (hop >= MAX_EXTERNAL_REDIRECTS || location == null || location.isEmpty()) {
                        return externalErrorResponse();
                    }
                    final HttpUrl nextUrl = currentUrl.resolve(location);
                    if (nextUrl == null
                            || !"https".equalsIgnoreCase(nextUrl.scheme())
                            || isOwnHost(nextUrl.host())
                            || isBlockedExternalHost(nextUrl.host())) {
                        return externalErrorResponse();
                    }
                    currentUrl = nextUrl;
                    continue;
                }
                final int safeStatus = sanitizeHttpStatus(status);
                final String safeReason = sanitizeReasonPhrase(safeStatus, response.message());
                final String contentType = response.header("Content-Type");
                String mimeType = "application/octet-stream";
                String encoding = null;
                if (contentType != null && !contentType.isEmpty()) {
                    final int semi = contentType.indexOf(';');
                    final String parsedMime = (semi >= 0 ? contentType.substring(0, semi) : contentType)
                            .trim()
                            .toLowerCase(Locale.ROOT);
                    if (VALID_MIME_TYPE.matcher(parsedMime).matches()) {
                        mimeType = parsedMime;
                    }
                    final int csIdx = contentType.toLowerCase(Locale.ROOT).indexOf("charset=");
                    if (csIdx >= 0) {
                        String cs = contentType.substring(csIdx + 8).trim();
                        final int end = cs.indexOf(';');
                        if (end >= 0) {
                            cs = cs.substring(0, end).trim();
                        }
                        if (cs.length() >= 2
                                && ((cs.startsWith("\"") && cs.endsWith("\""))
                                || (cs.startsWith("'") && cs.endsWith("'")))) {
                            cs = cs.substring(1, cs.length() - 1).trim();
                        }
                        if (!cs.isEmpty()) {
                            encoding = cs;
                        }
                    }
                }
                if (encoding == null && isTextMime(mimeType)) {
                    encoding = "utf-8";
                }
                if (mimeType.toLowerCase(Locale.ROOT).startsWith("audio/")) {
                    servedAudioAsset = true;
                }
                final Map<String, String> respHeaders = new HashMap<>();
                for (String name : FORWARDED_RESP_HEADERS) {
                    final String val = response.header(name);
                    if (val != null) {
                        respHeaders.put(name, val);
                    }
                }
                if ("image/svg+xml".equals(mimeType)) {
                    respHeaders.put("Content-Security-Policy", SVG_CSP);
                }
                respHeaders.put("X-Content-Type-Options", "nosniff");

                if ("HEAD".equals(upperMethod) || "OPTIONS".equals(upperMethod)
                        || safeStatus == 204) {
                    response.close();
                    response = null;
                    return new WebResourceResponse(
                            mimeType, encoding, safeStatus, safeReason, respHeaders,
                            new ByteArrayInputStream(EMPTY_BYTES));
                }
                final ResponseBody body = response.body();
                if (body == null) {
                    response.close();
                    response = null;
                    return new WebResourceResponse(
                            mimeType, encoding, safeStatus, safeReason, respHeaders,
                            new ByteArrayInputStream(EMPTY_BYTES));
                }
                final long declaredLen = body.contentLength();
                if (declaredLen > MAX_EXTERNAL_BODY_BYTES) {
                    response.close();
                    response = null;
                    return externalErrorResponse();
                }
                stream = new BoundedResponseInputStream(
                        response, body.byteStream(), MAX_EXTERNAL_BODY_BYTES, EXTERNAL_CONCURRENCY);
                // BoundedResponseInputStream now owns closing response and releasing the concurrency permit.
                response = null;
                releasePermitHere = false;
                final WebResourceResponse webResp = new WebResourceResponse(
                        mimeType, encoding, safeStatus, safeReason, respHeaders, stream);
                stream = null;
                return webResp;
            }
            return externalErrorResponse();
        } catch (IOException | RuntimeException ignored) {
            return externalErrorResponse();
        } finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (response != null) {
                response.close();
            }
            if (releasePermitHere) {
                EXTERNAL_CONCURRENCY.release();
            }
        }
    }

    static int sanitizeHttpStatus(int status) {
        if (status >= 200 && status <= 299) {
            return status;
        }
        if (status >= 400 && status <= 599) {
            return status;
        }
        return 502;
    }

    static String sanitizeReasonPhrase(int status, String raw) {
        if (raw != null && !raw.isEmpty()) {
            final StringBuilder clean = new StringBuilder(Math.min(raw.length(), 64));
            boolean allValid = true;
            for (int i = 0; i < raw.length() && clean.length() < 64; i++) {
                final char c = raw.charAt(i);
                if (c < 0x20 || c > 0x7E) {
                    allValid = false;
                    break;
                }
                clean.append(c);
            }
            if (allValid && clean.length() > 0) {
                return clean.toString().trim().isEmpty() ? defaultReason(status) : clean.toString().trim();
            }
        }
        return defaultReason(status);
    }

    private static String defaultReason(int status) {
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 413: return "Payload Too Large";
            case 416: return "Range Not Satisfiable";
            case 500: return "Internal Server Error";
            default: return "Bad Gateway";
        }
    }

    /**
     * Streams an OkHttp response body with a strict byte ceiling while releasing the response
     * and concurrency permit on close, eliminating large in-memory heap buffering.
     */
    static final class BoundedResponseInputStream extends InputStream {
        private final Response response;
        private final InputStream delegate;
        private final Semaphore permit;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private long remaining;
        private volatile long lastReadNs;

        BoundedResponseInputStream(Response response, InputStream delegate, long maxBytes, Semaphore permit) {
            this.response = response;
            this.delegate = delegate;
            this.remaining = maxBytes;
            this.permit = permit;
            this.lastReadNs = System.nanoTime();
            ACTIVE_EXTERNAL_STREAMS.add(this);
        }

        void touch() {
            if (!closed.get()) {
                lastReadNs = System.nanoTime();
            }
        }

        @Override
        public int read() throws IOException {
            touch();
            try {
                if (remaining <= 0L) {
                    final int extra = delegate.read();
                    close();
                    if (extra < 0) {
                        return -1;
                    }
                    throw new IOException("External resource exceeded limit");
                }
                final int b = delegate.read();
                if (b < 0) {
                    close();
                } else {
                    remaining--;
                }
                return b;
            } catch (IOException | RuntimeException e) {
                try {
                    close();
                } catch (IOException ignored) {
                    // Ignored: best-effort cleanup.
                }
                throw e;
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            touch();
            if (len <= 0) {
                return 0;
            }
            try {
                if (remaining <= 0L) {
                    final int extra = delegate.read();
                    close();
                    if (extra < 0) {
                        return -1;
                    }
                    throw new IOException("External resource exceeded limit");
                }
                final int toRead = (int) Math.min(len, remaining);
                final int n = delegate.read(b, off, toRead);
                if (n < 0) {
                    close();
                } else if (n > 0) {
                    remaining -= n;
                }
                return n;
            } catch (IOException | RuntimeException e) {
                try {
                    close();
                } catch (IOException ignored) {
                    // Ignored: best-effort cleanup.
                }
                throw e;
            }
        }

        @Override
        public void close() throws IOException {
            if (closed.compareAndSet(false, true)) {
                ACTIVE_EXTERNAL_STREAMS.remove(this);
                try {
                    if (delegate != null) {
                        delegate.close();
                    }
                } finally {
                    if (response != null) {
                        response.close();
                    }
                    if (permit != null) {
                        permit.release();
                    }
                }
            }
        }
    }

    static boolean isPrivateOrReservedAddress(InetAddress addr) {
        return WebWallpaperSsrfGuard.isPrivateOrReservedAddress(addr);
    }

    WebResourceResponse intercept(WebResourceRequest request, String documentStartScript) {
        if (request == null) {
            return null;
        }
        return intercept(
                request.getUrl(),
                request.getMethod(),
                request.isForMainFrame(),
                request.getRequestHeaders(),
                documentStartScript);
    }

    WebResourceResponse intercept(
            Uri uri,
            String method,
            boolean isForMainFrame,
            Map<String, String> requestHeaders,
            String documentStartScript) {
        if (uri == null) {
            return null;
        }
        final String scheme = uri.getScheme() != null
                ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if ("file".equals(scheme) || "content".equals(scheme)
                || "ws".equals(scheme) || "wss".equals(scheme)) {
            return externalErrorResponse();
        }
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }
        final String host = uri.getHost();
        if (!"https".equals(scheme)) {
            return externalErrorResponse();
        }
        if (!isOwnHost(host)) {
            if (isForMainFrame || isBlockedExternalHost(host)) {
                return externalErrorResponse();
            }
            // Fetch public HTTPS subresources via OkHttp with pre-connect DNS + Socket SSRF guards,
            // preventing DNS-rebinding TOCTOU, TCP port-scan oracles, SNI loss, and heap OOM.
            return fetchPublicHttpsResource(uri, method, requestHeaders);
        }

        final String upperMethod = method != null ? method.trim().toUpperCase(Locale.ROOT) : "GET";
        if ("OPTIONS".equals(upperMethod)) {
            final Map<String, String> headers = baseHeaders(0, false);
            headers.put("Access-Control-Allow-Headers", "Range, Content-Type");
            return new WebResourceResponse(
                    "text/plain", "utf-8", 204, "No Content", headers, new ByteArrayInputStream(EMPTY_BYTES));
        }
        final boolean headOnly = "HEAD".equals(upperMethod);

        final String path = uri.getPath() != null ? uri.getPath() : "/";
        final File target;
        if ("/__mirage_local".equals(path)) {
            final String qPath = uri.getQueryParameter("path");
            target = resolveArbitraryLocalFile(qPath);
        } else {
            target = resolveLocalFile(path);
        }
        if (target == null) {
            return statusResponse(404, "Not Found", "text/plain");
        }

        final String mime = mimeTypeForPath(target.getName());
        if (mime.startsWith("audio/")) {
            servedAudioAsset = true;
        }
        final String rangeHeader = findHeaderIgnoreCase(requestHeaders, "Range");
        // Always enforce CSP + Shim on EVERY same-origin HTML document (entry, secondary page, or iframe),
        // ignoring Range on HTML so no subframe, redirect, or ranged fetch can bypass sandbox hardening.
        if ("text/html".equals(mime) || target.equals(entryCanonical)) {
            if (target.equals(entryCanonical) && isForMainFrame) {
                loadProjectDefaults();
            }
            if (target.length() > MAX_ENTRY_HTML_BYTES) {
                return statusResponse(413, "Payload Too Large", "text/plain");
            }
            try {
                final String rawHtml = SceneIo.readUtf8(target, (int) MAX_ENTRY_HTML_BYTES);
                final String injected = injectIntoEntryHtml(rawHtml, documentStartScript);
                final byte[] bytes = injected.getBytes(StandardCharsets.UTF_8);
                final Map<String, String> headers = baseHeaders(bytes.length, false);
                headers.put("Content-Security-Policy", ENTRY_CSP);
                return new WebResourceResponse(
                        "text/html",
                        "utf-8",
                        200,
                        "OK",
                        headers,
                        new ByteArrayInputStream(headOnly ? EMPTY_BYTES : bytes));
            } catch (IOException e) {
                return statusResponse(500, "Internal Error", "text/plain");
            }
        }

        final String encoding = isTextMime(mime) ? "utf-8" : null;
        final long total = target.length();
        final long[] range = parseRangeHeader(rangeHeader, total);
        if (rangeHeader != null && !rangeHeader.trim().isEmpty() && range == null) {
            final Map<String, String> headers = baseHeaders(0, true);
            headers.put("Content-Range", "bytes */" + total);
            return new WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    416,
                    "Range Not Satisfiable",
                    headers,
                    new ByteArrayInputStream(EMPTY_BYTES));
        }
        try {
            if (range != null) {
                final long start = range[0];
                final long end = range[1];
                final long len = (end - start) + 1L;
                final Map<String, String> headers = baseHeaders(len, true, true);
                if ("image/svg+xml".equals(mime)) {
                    headers.put("Content-Security-Policy", SVG_CSP);
                }
                headers.put("Content-Range", "bytes " + start + "-" + end + "/" + total);
                return new WebResourceResponse(
                        mime,
                        encoding,
                        206,
                        "Partial Content",
                        headers,
                        headOnly ? new ByteArrayInputStream(EMPTY_BYTES)
                        : new BoundedFileInputStream(target, start, len));
            }
            final Map<String, String> headers = baseHeaders(total, true, true);
            if ("image/svg+xml".equals(mime)) {
                headers.put("Content-Security-Policy", SVG_CSP);
            }
            return new WebResourceResponse(
                    mime,
                    encoding,
                    200,
                    "OK",
                    headers,
                    headOnly
                            ? new ByteArrayInputStream(EMPTY_BYTES)
                            : new BufferedInputStream(new FileInputStream(target), LOCAL_STREAM_BUFFER_BYTES));
        } catch (IOException e) {
            return statusResponse(500, "Internal Error", "text/plain");
        }
    }

    private File resolveArbitraryLocalFile(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || rawPath.indexOf('\0') >= 0) {
            return null;
        }
        try {
            final File candidate = new File(rawPath).getCanonicalFile();
            if (candidate.getPath().startsWith(rootPrefix) && candidate.isFile()) {
                return candidate;
            }
        } catch (IOException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
        return resolveLocalFile(rawPath);
    }

    private static boolean isTextMime(String mime) {
        return mime.startsWith("text/")
                || "application/javascript".equals(mime)
                || "application/json".equals(mime)
                || "image/svg+xml".equals(mime);
    }

    private Map<String, String> baseHeaders(long contentLength, boolean acceptRanges) {
        return baseHeaders(contentLength, acceptRanges, false);
    }

    private Map<String, String> baseHeaders(
            long contentLength, boolean acceptRanges, boolean cacheable) {
        final Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", originUrl);
        headers.put("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS");
        headers.put("Cache-Control", cacheable ? LOCAL_ASSET_CACHE_CONTROL : "no-cache");
        headers.put("Content-Security-Policy", ENTRY_CSP);
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Content-Length", Long.toString(contentLength));
        if (acceptRanges) {
            headers.put("Accept-Ranges", "bytes");
        }
        return headers;
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String target) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(target)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private WebResourceResponse statusResponse(int code, String reason, String mime) {
        final Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", originUrl);
        headers.put("Content-Security-Policy", ENTRY_CSP);
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Content-Length", "0");
        return new WebResourceResponse(
                mime, "utf-8", code, reason, headers, new ByteArrayInputStream(EMPTY_BYTES));
    }

    /**
     * Uniform error response for blocked or unreachable external requests with no CORS header,
     * preventing status-code port-scanning oracles against loopback/LAN hosts.
     */
    private WebResourceResponse externalErrorResponse() {
        final Map<String, String> headers = new HashMap<>();
        headers.put("Content-Security-Policy", ENTRY_CSP);
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Content-Length", "0");
        return new WebResourceResponse(
                "text/plain", "utf-8", 502, "Bad Gateway", headers, new ByteArrayInputStream(EMPTY_BYTES));
    }

    static final class BoundedFileInputStream extends InputStream {
        private final InputStream     inner;
        private       long            remaining;

        BoundedFileInputStream(File file, long offset, long length) throws IOException {
            final FileInputStream fis = new FileInputStream(file);
            try {
                if (offset > 0L) {
                    fis.getChannel().position(offset);
                }
            } catch (IOException e) {
                fis.close();
                throw e;
            }
            this.inner = new BufferedInputStream(fis, LOCAL_STREAM_BUFFER_BYTES);
            this.remaining = Math.max(0L, length);
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0L) {
                return -1;
            }
            final int b = inner.read();
            if (b >= 0) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0L) {
                return -1;
            }
            final int maxRead = (int) Math.min(len, remaining);
            final int n = inner.read(b, off, maxRead);
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            inner.close();
        }
    }
}
