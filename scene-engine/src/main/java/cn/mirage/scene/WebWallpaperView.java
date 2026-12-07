package cn.mirage.scene;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Isolated {@link WebView} host for rendering Wallpaper Engine {@code web} wallpapers locally.
 */
final class WebWallpaperView extends FrameLayout {
    interface ErrorListener {
        void onWebError(String reason);
    }

    interface BakeStepListener {
        /**
         * Notifies the baker that JS finished virtual-clock step {@code token}.
         *
         * @return negative value to abort the JS pipeline, or the maximum step token JS may
         *     advance to without waiting for an explicit resume call
         */
        int onBakeStepDone(int token, boolean dirty);
    }

    interface BakeAudioListener {
        void onBakeAudioPcm(int ctxId, int sampleRate, String base64Pcm16);
    }

    private static final String TAG = "MirageScene";
    private static final String AUDIO_BRIDGE_NAME = "__mirageAudioHost";
    private static final float CENTER_POS = 0.5f;
    private static final float VIEWPORT_EPS = 0.0002f;
    private static final long POSITION_THROTTLE_MS = 8L;
    private static final long MOVE_TOUCH_THROTTLE_MS = 33L;
    private static final long SPECTRUM_THROTTLE_MS = 33L;
    private static final long STREAM_EVAL_STALE_MS = 500L;
    // Ref-count unpaused WebWallpaperView instances in-process (main thread only) so
    // WebView.pauseTimers() freezes Blink/V8 timers when every wallpaper WebView is hidden
    // without ever freezing a simultaneously visible wallpaper-picker preview WebView.
    private static int activeUnpausedWebViews = 0;

    private final Handler           positionHandler   = new Handler(Looper.getMainLooper());
    private WebView                 webView;
    private WebMessagePort          streamPort;
    private boolean                 streamPortReady   = false;
    private boolean                 timersActiveCounted = false;
    private volatile WebWallpaperServer server;
    private WebWallpaperView.ErrorListener errorListener;
    private volatile BakeStepListener    bakeStepListener;
    private volatile BakeAudioListener   bakeAudioListener;
    private Runnable                pageFinishedListener;
    private volatile Runnable       audioStateListener;
    private List<ScenePropertySpec> propertySpecs     = new ArrayList<>();
    private final Map<String, String> propertyOverrides = new LinkedHashMap<>();
    private String                  loadedEntryPath   = "";
    private volatile String         documentStartJs   = "";
    private String                  lastPushedPropsJson = "";
    private volatile boolean        pageLoaded        = false;
    private volatile boolean        shimReady         = false;
    private boolean                 paused            = false;
    private boolean                 bakeMode          = false;
    private boolean                 bakeAudio         = false;
    private boolean                 muted             = SceneConfig.DEFAULT_MUTED;
    private volatile boolean        audioActive       = false;
    private volatile int            audioListenerCount = 0;
    private volatile int            activeAudioStreamCount = 0;
    private float                   volume            = SceneConfig.DEFAULT_VOLUME;
    private int                     fps               = SceneConfig.DEFAULT_FPS;
    private int                     rafThrottleFps    = -1;
    private int                     fillMode          = SceneConfig.DEFAULT_FILL_MODE;
    private float                   renderScale       = SceneConfig.MAX_SCALE;
    private float                   zoom              = PreviewViewportMath.MIN_ZOOM;
    private volatile float          contentAspect     = 0.0f;
    private float                   posX              = CENTER_POS;
    private float                   posY              = CENTER_POS;
    private long                    lastPositionEvalMs = 0L;
    private long                    lastMoveDispatchMs = 0L;
    private long                    lastSpectrumDispatchMs = 0L;
    private boolean                 streamEvalInFlight = false;
    private long                    streamEvalSentMs = 0L;
    private long                    streamEvalToken = 0L;
    private boolean                 hasPendingPositionStream = false;
    private boolean                 hasPendingMoveStream = false;
    private float                   pendingMoveX      = CENTER_POS;
    private float                   pendingMoveY      = CENTER_POS;
    private boolean                 hasPendingSpectrumStream = false;
    private final float[]           pendingSpectrumLeft = new float[64];
    private final float[]           pendingSpectrumRight = new float[64];
    private final StringBuilder     spectrumScriptBuilder = new StringBuilder(768);
    private boolean                 streamDrainScheduled = false;
    private final Runnable          pendingStreamDrain = () -> {
        streamDrainScheduled = false;
        drainPendingStreamsOnMain();
    };
    private volatile boolean        released          = false;
    private final AtomicInteger     loadGeneration    = new AtomicInteger(0);

    WebWallpaperView(Context context) {
        super(context);
        WebWallpaperRuntime.ensureInitialized(context);
        setBackgroundColor(Color.BLACK);
        initWebView(context);
    }

    void setErrorListener(ErrorListener listener) {
        this.errorListener = listener;
    }

    void setAudioStateListener(Runnable listener) {
        this.audioStateListener = listener;
    }

    void setBakeMode(boolean bakeMode) {
        this.bakeMode = bakeMode;
    }

    void setBakeAudio(boolean bakeAudio) {
        this.bakeAudio = bakeAudio;
    }

    void setBakeStepListener(BakeStepListener listener) {
        this.bakeStepListener = listener;
    }

    void setBakeAudioListener(BakeAudioListener listener) {
        this.bakeAudioListener = listener;
    }

    boolean isRendererDead() {
        return released || webView == null;
    }

    boolean isAudioActive() {
        return !released && audioActive;
    }

    boolean hasAudioListener() {
        return !released && audioListenerCount > 0;
    }

    int getActiveAudioStreamCount() {
        if (released || paused || muted) {
            return 0;
        }
        return Math.max(activeAudioStreamCount, audioActive ? 1 : 0);
    }

    float getContentAspect() {
        return contentAspect;
    }

    boolean hasServedAudioAsset() {
        final WebWallpaperServer active = server;
        return active != null && active.hasServedAudioAsset();
    }

    private void onJsContentAspectChanged(float aspect) {
        if (released) {
            return;
        }
        final int gen = loadGeneration.get();
        final float sanitized = (Float.isFinite(aspect) && aspect >= 0.05f && aspect <= 20.0f)
                ? aspect
                : 0.0f;
        positionHandler.post(() -> {
            if (released || gen != loadGeneration.get()) {
                return;
            }
            this.contentAspect = sanitized;
        });
    }

    private void onJsAudioActiveChanged(boolean active) {
        if (released) {
            return;
        }
        final int gen = loadGeneration.get();
        positionHandler.post(() -> {
            if (released || gen != loadGeneration.get() || this.audioActive == active) {
                return;
            }
            this.audioActive = active;
            final Runnable cb = this.audioStateListener;
            if (cb != null) {
                cb.run();
            }
        });
    }

    private void onJsAudioListenerCountChanged(int count) {
        if (released) {
            return;
        }
        final int gen = loadGeneration.get();
        final int clean = Math.max(0, count);
        positionHandler.post(() -> {
            if (released || gen != loadGeneration.get()) {
                return;
            }
            final boolean hadListener = this.audioListenerCount > 0;
            this.audioListenerCount = clean;
            final boolean hasListener = clean > 0;
            if (hadListener != hasListener) {
                final Runnable cb = this.audioStateListener;
                if (cb != null) {
                    cb.run();
                }
            }
        });
    }

    private void onJsAudioStreamCountChanged(int count) {
        if (released) {
            return;
        }
        final int gen = loadGeneration.get();
        final int clean = Math.max(0, count);
        positionHandler.post(() -> {
            if (released || gen != loadGeneration.get()) {
                return;
            }
            final boolean nowActive = clean > 0;
            final boolean flipped = (this.audioActive != nowActive);
            this.activeAudioStreamCount = clean;
            if (flipped) {
                this.audioActive = nowActive;
                final Runnable cb = this.audioStateListener;
                if (cb != null) {
                    cb.run();
                }
            }
        });
    }

    private void onJsShimReady() {
        if (released) {
            return;
        }
        final int gen = loadGeneration.get();
        positionHandler.post(() -> {
            if (released || webView == null || gen != loadGeneration.get()) {
                return;
            }
            this.shimReady = true;
            final WebWallpaperServer active = server;
            if (active != null) {
                ensureStreamPort(webView, active.originUrl());
            }
            evalJsCritical("window.__mirageSetPaused&&window.__mirageSetPaused("
                    + (paused ? "true" : "false") + ")");
            pushAudioToJs();
            if (zoom > PreviewViewportMath.MIN_ZOOM + 0.001f
                    || Math.abs(posX - CENTER_POS) >= 0.001f
                    || Math.abs(posY - CENTER_POS) >= 0.001f) {
                flushPositionToJs();
            }
            drainPendingStreamsOnMain();
        });
    }

    private void onJsWebGlContextLost() {
        if (released) {
            return;
        }
        final int gen = loadGeneration.get();
        positionHandler.post(() -> {
            if (!released && gen == loadGeneration.get()) {
                notifyError(SceneLocale.tr("WebGL 上下文丢失", "WebGL context lost"));
            }
        });
    }

    private static final class AudioBridge {
        private final WeakReference<WebWallpaperView> owner;

        AudioBridge(WebWallpaperView owner) {
            this.owner = new WeakReference<>(owner);
        }

        @JavascriptInterface
        public void setAudioActive(boolean active) {
            final WebWallpaperView view = owner.get();
            if (view != null) {
                view.onJsAudioActiveChanged(active);
            }
        }

        @JavascriptInterface
        public void setAudioListenerCount(int count) {
            final WebWallpaperView view = owner.get();
            if (view != null) {
                view.onJsAudioListenerCountChanged(count);
            }
        }

        @JavascriptInterface
        public void setAudioStreamCount(int count) {
            final WebWallpaperView view = owner.get();
            if (view != null) {
                view.onJsAudioStreamCountChanged(count);
            }
        }

        @JavascriptInterface
        public void onShimReady() {
            final WebWallpaperView view = owner.get();
            if (view != null) {
                view.onJsShimReady();
            }
        }

        @JavascriptInterface
        public void onWebGlContextLost() {
            final WebWallpaperView view = owner.get();
            if (view != null) {
                view.onJsWebGlContextLost();
            }
        }

        @JavascriptInterface
        public void setContentAspect(float aspect) {
            final WebWallpaperView view = owner.get();
            if (view != null) {
                view.onJsContentAspectChanged(aspect);
            }
        }

        @JavascriptInterface
        public void onBakeStepDone(int token) {
            final WebWallpaperView view = owner.get();
            final BakeStepListener cb = view != null ? view.bakeStepListener : null;
            if (cb != null) {
                cb.onBakeStepDone(token, true);
            }
        }

        @JavascriptInterface
        public int onBakeStepResult(int token, boolean dirty) {
            final WebWallpaperView view = owner.get();
            final BakeStepListener cb = view != null ? view.bakeStepListener : null;
            if (cb != null) {
                return cb.onBakeStepDone(token, dirty);
            }
            return -1;
        }

        @JavascriptInterface
        public void onBakeAudioPcm(int ctxId, int sampleRate, String base64Pcm16) {
            final WebWallpaperView view = owner.get();
            final BakeAudioListener cb = view != null ? view.bakeAudioListener : null;
            if (cb != null) {
                cb.onBakeAudioPcm(ctxId, sampleRate, base64Pcm16);
            }
        }
    }

    void setPageFinishedListener(Runnable listener) {
        this.pageFinishedListener = listener;
        if (listener != null && pageLoaded && !released) {
            listener.run();
        }
    }

    void load(
            String entryFilePath,
            int fps,
            boolean muted,
            float volume,
            int fillMode,
            List<ScenePropertySpec> specs,
            Map<String, String> overrides) {
        load(entryFilePath, fps, muted, volume, fillMode, SceneConfig.MAX_SCALE, specs, overrides);
    }

    void load(
            String entryFilePath,
            int fps,
            boolean muted,
            float volume,
            int fillMode,
            float renderScale,
            List<ScenePropertySpec> specs,
            Map<String, String> overrides) {
        if (released || webView == null) {
            return;
        }
        this.fps = SceneConfig.clampFps(fps);
        this.muted = muted;
        this.volume = SceneConfig.clampVolume(volume);
        this.fillMode = SceneConfig.clampFillMode(fillMode);
        this.renderScale = WebWallpaperBridge.clampWebRenderScale(renderScale);
        this.propertySpecs = specs != null ? new ArrayList<>(specs) : new ArrayList<>();
        this.propertyOverrides.clear();
        if (overrides != null && !overrides.isEmpty()) {
            this.propertyOverrides.putAll(overrides);
        }

        if (entryFilePath == null || entryFilePath.isEmpty()) {
            notifyError(SceneLocale.tr("缺少网页入口文件", "Missing web entry"));
            return;
        }
        if (entryFilePath.equals(loadedEntryPath) && server != null) {
            documentStartJs = buildStartJs();
            pushAllStateToJs();
            return;
        }

        final File entryFile = new File(entryFilePath);
        final File entryParent = entryFile.getParentFile();
        if (!entryFile.isFile() || entryParent == null || !entryParent.isDirectory()) {
            Log.w(TAG, "Missing web entry: " + entryFilePath);
            notifyError(SceneLocale.tr("找不到网页入口文件", "Web entry file not found"));
            return;
        }
        final File rootDir = resolveWallpaperRoot(entryParent, entryFile);
        final String relEntry;
        try {
            final File canonicalRoot = rootDir.getCanonicalFile();
            final File canonicalEntry = entryFile.getCanonicalFile();
            relEntry = canonicalRoot.toPath().relativize(canonicalEntry.toPath())
                    .toString().replace('\\', '/');
        } catch (IOException e) {
            Log.w(TAG, "Failed to resolve web entry path", e);
            notifyError(SceneLocale.tr("网页入口路径无效", "Invalid web entry path"));
            return;
        }
        try {
            server = new WebWallpaperServer(rootDir, relEntry);
            closeStreamPort();
            loadGeneration.incrementAndGet();
            loadedEntryPath = entryFilePath;
            lastPushedPropsJson = "";
            pageLoaded = false;
            shimReady = false;
            audioActive = false;
            final boolean hadAudioListener = audioListenerCount > 0;
            audioListenerCount = 0;
            if (hadAudioListener && audioStateListener != null) {
                audioStateListener.run();
            }
            activeAudioStreamCount = 0;
            contentAspect = 0.0f;
            streamEvalInFlight = false;
            streamEvalToken++;
            hasPendingPositionStream = false;
            hasPendingMoveStream = false;
            hasPendingSpectrumStream = false;
            streamDrainScheduled = false;
            positionHandler.removeCallbacks(pendingStreamDrain);
            documentStartJs = buildStartJs();
            webView.stopLoading();
            webView.loadUrl(server.entryUrl());
        } catch (IOException e) {
            Log.e(TAG, "Failed to initialize WebWallpaperServer", e);
            notifyError(SceneLocale.tr("网页服务启动失败", "Failed to start web server"));
        }
    }

    private String buildStartJs() {
        final int effectiveRafFps = rafThrottleFps >= 0 ? rafThrottleFps : fps;
        return WebWallpaperBridge.buildDocumentStartScript(
                muted,
                volume,
                fps,
                fillMode,
                paused,
                renderScale,
                posX,
                posY,
                bakeMode,
                bakeAudio,
                effectiveRafFps);
    }

    static File resolveProjectFile(String entryFilePath) {
        if (entryFilePath == null || entryFilePath.isEmpty()) {
            return ScenePropertySpec.projectFileForPkg(entryFilePath);
        }
        final File entryFile = new File(entryFilePath);
        final File entryParent = entryFile.getParentFile();
        if (entryParent != null && entryParent.isDirectory()) {
            final File rootDir = resolveWallpaperRoot(entryParent, entryFile);
            final File candidate = new File(rootDir, "project.json");
            if (candidate.isFile()) {
                return candidate;
            }
        }
        return ScenePropertySpec.projectFileForPkg(entryFilePath);
    }

    /**
     * Walks up at most 3 levels to locate the wallpaper root containing {@code project.json}
     * when the HTML entry resides in a nested subdirectory (e.g. {@code dist/index.html}),
     * accepting an ancestor only when its {@code project.json} {@code file} entry points to
     * {@code entryFile} so a missing {@code project.json} cannot expose a shared parent directory.
     */
    private static File resolveWallpaperRoot(File entryParent, File entryFile) {
        final File canonicalEntry;
        try {
            canonicalEntry = entryFile.getCanonicalFile();
        } catch (IOException ignored) {
            return entryParent;
        }
        File cursor = entryParent;
        for (int depth = 0; depth < 3 && cursor != null && cursor.isDirectory(); depth++) {
            final File pj = new File(cursor, "project.json");
            if (pj.isFile()) {
                if (depth == 0) {
                    return cursor;
                }
                if (projectTargetsEntry(cursor, pj, canonicalEntry)) {
                    return cursor;
                }
                break;
            }
            cursor = cursor.getParentFile();
        }
        return entryParent;
    }

    private static boolean projectTargetsEntry(File rootDir, File projectFile, File canonicalEntry) {
        try {
            if (Files.isSymbolicLink(projectFile.toPath()) || projectFile.length() > 1024L * 1024L) {
                return false;
            }
            final JSONObject obj = new JSONObject(SceneIo.readUtf8(projectFile, 1024 * 1024));
            final String fileRel = SceneIo.optNonNullString(obj, "file", "").trim().replace('\\', '/');
            if (fileRel.isEmpty()) {
                return false;
            }
            final File resolved = new File(rootDir, fileRel).getCanonicalFile();
            return resolved.equals(canonicalEntry);
        } catch (IOException | JSONException ignored) {
            return false;
        }
    }

    void setPaused(boolean paused) {
        if (released || webView == null || this.paused == paused) {
            return;
        }
        this.paused = paused;
        documentStartJs = buildStartJs();
        try {
            webView.setRendererPriorityPolicy(
                    paused ? WebView.RENDERER_PRIORITY_BOUND : WebView.RENDERER_PRIORITY_IMPORTANT,
                    false);
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
        if (paused) {
            hasPendingPositionStream = false;
            hasPendingMoveStream = false;
            hasPendingSpectrumStream = false;
            streamEvalInFlight = false;
            streamEvalToken++;
            streamDrainScheduled = false;
            positionHandler.removeCallbacks(pendingStreamDrain);
            evalJsCritical("window.__mirageSetPaused&&window.__mirageSetPaused(true)");
            webView.onPause();
            markTimersPausedOnMain(webView);
        } else {
            markTimersActiveOnMain(webView);
            webView.onResume();
            evalJsCritical("window.__mirageSetPaused&&window.__mirageSetPaused(false)");
            pushAudioToJs();
            flushPositionToJs();
        }
    }

    void setFps(int fps) {
        final int clamped = SceneConfig.clampFps(fps);
        if (this.fps == clamped) {
            return;
        }
        this.fps = clamped;
        documentStartJs = buildStartJs();
        evalJsCritical(String.format(Locale.US, "window.__mirageSetFps&&window.__mirageSetFps(%d)", clamped));
        if (rafThrottleFps >= 0) {
            evalJsCritical(String.format(
                    Locale.US, "window.__mirageSetRafFps&&window.__mirageSetRafFps(%d)", rafThrottleFps));
        }
        pushGeneralPropertiesToJs();
    }

    void setRafThrottleFps(int capFps) {
        final int normalized = capFps <= 0 ? 0 : SceneConfig.clampFps(capFps);
        if (this.rafThrottleFps == normalized) {
            return;
        }
        this.rafThrottleFps = normalized;
        documentStartJs = buildStartJs();
        evalJsCritical(String.format(
                Locale.US, "window.__mirageSetRafFps&&window.__mirageSetRafFps(%d)", normalized));
    }

    void setMuted(boolean muted) {
        if (this.muted == muted) {
            return;
        }
        this.muted = muted;
        documentStartJs = buildStartJs();
        pushAudioToJs();
    }

    void setVolume(float volume) {
        final float clamped = SceneConfig.clampVolume(volume);
        if (Float.compare(this.volume, clamped) == 0) {
            return;
        }
        this.volume = clamped;
        documentStartJs = buildStartJs();
        pushAudioToJs();
    }

    void setFillMode(int fillMode) {
        final int clamped = SceneConfig.clampFillMode(fillMode);
        if (this.fillMode == clamped) {
            return;
        }
        this.fillMode = clamped;
        documentStartJs = buildStartJs();
        evalJsCritical(String.format(
                Locale.US, "window.__mirageSetFillMode&&window.__mirageSetFillMode(%d)", clamped));
    }

    void setRenderScale(float scale) {
        final float safe = WebWallpaperBridge.clampWebRenderScale(scale);
        if (Math.abs(this.renderScale - safe) < 0.001f) {
            return;
        }
        this.renderScale = safe;
        documentStartJs = buildStartJs();
        evalJsCritical(String.format(
                Locale.US,
                "window.__mirageSetRenderScale&&window.__mirageSetRenderScale(%.4f)",
                safe));
    }

    void pushAudioSpectrum(float[] left64, float[] right64) {
        if (released || paused || webView == null || (!pageLoaded && !shimReady)
                || audioListenerCount <= 0
                || left64 == null || right64 == null
                || left64.length < 64 || right64.length < 64) {
            return;
        }
        System.arraycopy(left64, 0, pendingSpectrumLeft, 0, 64);
        System.arraycopy(right64, 0, pendingSpectrumRight, 0, 64);
        hasPendingSpectrumStream = true;
        drainPendingStreamsOnMain();
    }

    private static void appendSpectrumHalf(StringBuilder sb, float[] bins) {
        for (int i = 0; i < 64; i++) {
            if (i > 0) {
                sb.append(',');
            }
            final float raw = bins[i];
            final float clamped = (Float.isNaN(raw) || Float.isInfinite(raw))
                    ? 0.0f
                    : Math.max(0.0f, Math.min(1.0f, raw));
            final int hundredths = Math.round(clamped * 100.0f);
            if (hundredths <= 0) {
                sb.append('0');
            } else if (hundredths >= 100) {
                sb.append('1');
            } else {
                sb.append("0.")
                        .append((char) ('0' + (hundredths / 10)))
                        .append((char) ('0' + (hundredths % 10)));
            }
        }
    }

    private static void appendFixed4(StringBuilder sb, float value) {
        final float clamped = PreviewViewportMath.clampUnit(value);
        final int tenThousandths = Math.round(clamped * 10000.0f);
        if (tenThousandths <= 0) {
            sb.append('0');
        } else if (tenThousandths >= 10000) {
            sb.append('1');
        } else {
            sb.append("0.")
                    .append((char) ('0' + (tenThousandths / 1000)))
                    .append((char) ('0' + ((tenThousandths / 100) % 10)))
                    .append((char) ('0' + ((tenThousandths / 10) % 10)))
                    .append((char) ('0' + (tenThousandths % 10)));
        }
    }

    private static void appendFixed4Zoom(StringBuilder sb, float value) {
        final float clamped = PreviewViewportMath.clampZoom(value);
        final int tenThousandths = Math.round(clamped * 10000.0f);
        sb.append(tenThousandths / 10000);
        final int frac = tenThousandths % 10000;
        if (frac != 0) {
            sb.append('.')
                    .append((char) ('0' + ((frac / 1000) % 10)))
                    .append((char) ('0' + ((frac / 100) % 10)))
                    .append((char) ('0' + ((frac / 10) % 10)))
                    .append((char) ('0' + (frac % 10)));
        }
    }

    void trimMemory(boolean aggressive) {
        if (!released && webView != null) {
            try {
                webView.clearCache(false);
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    void setPosition(float x01, float y01) {
        setViewport(this.zoom, x01, y01);
    }

    void setViewport(float zoom, float x01, float y01) {
        final float nz = PreviewViewportMath.clampZoom(zoom);
        final float nx = PreviewViewportMath.clampUnit(x01);
        final float ny = PreviewViewportMath.clampUnit(y01);
        final boolean zoomCenterSnap =
                (nz == PreviewViewportMath.MIN_ZOOM && this.zoom != PreviewViewportMath.MIN_ZOOM);
        final boolean posCenterSnap =
                (nx == CENTER_POS && this.posX != CENTER_POS)
                        || (ny == CENTER_POS && this.posY != CENTER_POS);
        if (!zoomCenterSnap
                && !posCenterSnap
                && Math.abs(nz - this.zoom) < VIEWPORT_EPS
                && Math.abs(nx - this.posX) < VIEWPORT_EPS
                && Math.abs(ny - this.posY) < VIEWPORT_EPS) {
            return;
        }
        this.zoom = nz;
        this.posX = nx;
        this.posY = ny;
        if (released || paused || (!pageLoaded && !shimReady)) {
            return;
        }
        hasPendingPositionStream = true;
        drainPendingStreamsOnMain();
    }

    private void flushPositionToJs() {
        if (released || paused || (!pageLoaded && !shimReady)) {
            return;
        }
        hasPendingPositionStream = false;
        lastPositionEvalMs = SystemClock.uptimeMillis();
        evalJsCritical(String.format(
                Locale.US,
                "window.__mirageSetViewport&&window.__mirageSetViewport(%.4f,%.4f,%.4f)",
                zoom,
                posX,
                posY));
    }

    private void drainPendingStreamsOnMain() {
        if (released || paused || webView == null || (!pageLoaded && !shimReady)) {
            hasPendingPositionStream = false;
            hasPendingMoveStream = false;
            hasPendingSpectrumStream = false;
            return;
        }
        final long now = SystemClock.uptimeMillis();
        if (streamEvalInFlight) {
            final long inFlightAge = now - streamEvalSentMs;
            if (inFlightAge < STREAM_EVAL_STALE_MS) {
                scheduleStreamDrain(Math.max(16L, STREAM_EVAL_STALE_MS - inFlightAge));
                return;
            }
            streamEvalInFlight = false;
            streamEvalToken++;
        }
        if (hasPendingSpectrumStream && audioListenerCount <= 0) {
            hasPendingSpectrumStream = false;
        }
        final boolean posDue = hasPendingPositionStream
                && (now - lastPositionEvalMs) >= POSITION_THROTTLE_MS;
        final boolean moveDue = hasPendingMoveStream
                && (now - lastMoveDispatchMs) >= MOVE_TOUCH_THROTTLE_MS;
        final boolean specDue = hasPendingSpectrumStream
                && (now - lastSpectrumDispatchMs) >= SPECTRUM_THROTTLE_MS;
        if (!posDue && !moveDue && !specDue) {
            long waitMs = Long.MAX_VALUE;
            if (hasPendingPositionStream) {
                waitMs = Math.min(waitMs, Math.max(1L, POSITION_THROTTLE_MS - (now - lastPositionEvalMs)));
            }
            if (hasPendingMoveStream) {
                waitMs = Math.min(waitMs, Math.max(1L, MOVE_TOUCH_THROTTLE_MS - (now - lastMoveDispatchMs)));
            }
            if (hasPendingSpectrumStream) {
                waitMs = Math.min(waitMs, Math.max(1L, SPECTRUM_THROTTLE_MS - (now - lastSpectrumDispatchMs)));
            }
            if (waitMs < Long.MAX_VALUE) {
                scheduleStreamDrain(waitMs);
            }
            return;
        }
        if (streamDrainScheduled) {
            positionHandler.removeCallbacks(pendingStreamDrain);
            streamDrainScheduled = false;
        }
        final WebMessagePort port = streamPort;
        if (port != null && streamPortReady) {
            final StringBuilder sb = spectrumScriptBuilder;
            sb.setLength(0);
            if (posDue) {
                hasPendingPositionStream = false;
                lastPositionEvalMs = now;
                sb.append("V:");
                appendFixed4Zoom(sb, zoom);
                sb.append(',');
                appendFixed4(sb, posX);
                sb.append(',');
                appendFixed4(sb, posY);
            }
            if (moveDue) {
                hasPendingMoveStream = false;
                lastMoveDispatchMs = now;
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append("M:");
                appendFixed4(sb, pendingMoveX);
                sb.append(',');
                appendFixed4(sb, pendingMoveY);
            }
            if (specDue) {
                hasPendingSpectrumStream = false;
                lastSpectrumDispatchMs = now;
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append("S:");
                appendSpectrumHalf(sb, pendingSpectrumLeft);
                sb.append(',');
                appendSpectrumHalf(sb, pendingSpectrumRight);
            }
            try {
                port.postMessage(new WebMessage(sb.toString()));
                return;
            } catch (RuntimeException ignored) {
                closeStreamPort();
            }
        }
        final StringBuilder sb = spectrumScriptBuilder;
        sb.setLength(0);
        if (posDue) {
            hasPendingPositionStream = false;
            lastPositionEvalMs = now;
            sb.append("window.__mirageSetViewport&&window.__mirageSetViewport(");
            appendFixed4Zoom(sb, zoom);
            sb.append(',');
            appendFixed4(sb, posX);
            sb.append(',');
            appendFixed4(sb, posY);
            sb.append(");");
        }
        if (moveDue) {
            hasPendingMoveStream = false;
            lastMoveDispatchMs = now;
            sb.append("window.__mirageDispatchNormalized&&window.__mirageDispatchNormalized(")
                    .append(MotionEvent.ACTION_MOVE)
                    .append(',');
            appendFixed4(sb, pendingMoveX);
            sb.append(',');
            appendFixed4(sb, pendingMoveY);
            sb.append(");");
        }
        if (specDue) {
            hasPendingSpectrumStream = false;
            lastSpectrumDispatchMs = now;
            sb.append("window.__miragePushAudioSpectrum&&window.__miragePushAudioSpectrum([");
            appendSpectrumHalf(sb, pendingSpectrumLeft);
            sb.append(',');
            appendSpectrumHalf(sb, pendingSpectrumRight);
            sb.append("]);");
        }
        streamEvalInFlight = true;
        streamEvalSentMs = now;
        final long sentToken = ++streamEvalToken;
        final WebView target = webView;
        try {
            target.evaluateJavascript(sb.toString(), ignored -> {
                if (released || streamEvalToken != sentToken) {
                    return;
                }
                streamEvalInFlight = false;
                if (!paused && (hasPendingPositionStream || hasPendingMoveStream || hasPendingSpectrumStream)) {
                    drainPendingStreamsOnMain();
                }
            });
        } catch (RuntimeException ignored) {
            streamEvalInFlight = false;
        }
    }

    private void scheduleStreamDrain(long delayMs) {
        if (streamDrainScheduled) {
            positionHandler.removeCallbacks(pendingStreamDrain);
        }
        streamDrainScheduled = true;
        positionHandler.postDelayed(pendingStreamDrain, Math.max(1L, delayMs));
    }

    void setUserProperty(ScenePropertySpec spec, String rawValue) {
        if (spec == null || !spec.isEditable()) {
            return;
        }
        lastPushedPropsJson = "";
        if (spec.getDefaultValue().equals(rawValue)) {
            propertyOverrides.remove(spec.getKey());
        } else {
            propertyOverrides.put(spec.getKey(), rawValue != null ? rawValue : "");
        }
        final JSONObject obj = WebWallpaperBridge.buildSinglePropertyJson(spec, rawValue);
        if (obj.length() > 0 && pageLoaded) {
            evalJs("window.__mirageApplyProps&&window.__mirageApplyProps(" + obj + ")");
        }
    }

    void setUserProperties(List<ScenePropertySpec> specs, Map<String, String> overrides) {
        this.propertySpecs = specs != null ? new ArrayList<>(specs) : new ArrayList<>();
        this.propertyOverrides.clear();
        if (overrides != null && !overrides.isEmpty()) {
            this.propertyOverrides.putAll(overrides);
        }
        if (pageLoaded) {
            pushUserPropertiesToJs();
        }
    }

    void dispatchNormalizedTouch(int action, float x01, float y01) {
        if (released || paused || webView == null || (!pageLoaded && !shimReady)) {
            return;
        }
        final float clampedX = PreviewViewportMath.clampUnit(x01);
        final float clampedY = PreviewViewportMath.clampUnit(y01);
        if (action == MotionEvent.ACTION_MOVE) {
            pendingMoveX = clampedX;
            pendingMoveY = clampedY;
            hasPendingMoveStream = true;
            drainPendingStreamsOnMain();
            return;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            hasPendingMoveStream = false;
        }
        evalJsCritical(String.format(
                Locale.US,
                "window.__mirageDispatchNormalized&&window.__mirageDispatchNormalized(%d,%.4f,%.4f)",
                action,
                clampedX,
                clampedY));
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev != null
                && !paused
                && (pageLoaded || shimReady)
                && !released
                && ev.getPointerCount() == 1
                && ev.getActionMasked() == MotionEvent.ACTION_MOVE
                && getWidth() > 0
                && getHeight() > 0) {
            dispatchNormalizedTouch(
                    MotionEvent.ACTION_MOVE,
                    TouchMapper.normalize(ev.getX(), getWidth()),
                    TouchMapper.normalize(ev.getY(), getHeight()));
        }
        return super.dispatchTouchEvent(ev);
    }

    private static final WebViewClient FAIL_CLOSED_CLIENT = new WebViewClient() {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            final Uri uri = request != null ? request.getUrl() : null;
            if (uri != null && "about".equalsIgnoreCase(uri.getScheme())) {
                return null;
            }
            return blockedInterceptionResponse();
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return true;
        }
    };

    private static WebResourceResponse blockedInterceptionResponse() {
        final Map<String, String> headers = new HashMap<>();
        headers.put("Content-Security-Policy", "default-src 'none'");
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Content-Length", "0");
        return new WebResourceResponse(
                "text/plain", "utf-8", 502, "Bad Gateway", headers, new ByteArrayInputStream(new byte[0]));
    }

    void release() {
        if (released) {
            return;
        }
        released = true;
        closeStreamPort();
        loadGeneration.incrementAndGet();
        audioActive = false;
        audioListenerCount = 0;
        activeAudioStreamCount = 0;
        contentAspect = 0.0f;
        shimReady = false;
        streamEvalInFlight = false;
        streamEvalToken++;
        hasPendingPositionStream = false;
        hasPendingMoveStream = false;
        hasPendingSpectrumStream = false;
        streamDrainScheduled = false;
        audioStateListener = null;
        bakeStepListener = null;
        bakeAudioListener = null;
        positionHandler.removeCallbacksAndMessages(null);
        pageLoaded = false;
        errorListener = null;
        pageFinishedListener = null;
        if (webView != null) {
            final WebView wv = webView;
            webView = null;
            try {
                wv.removeJavascriptInterface(AUDIO_BRIDGE_NAME);
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            wv.stopLoading();
            wv.onPause();
            markTimersPausedOnMain(wv);
            wv.setWebChromeClient(null);
            wv.setWebViewClient(FAIL_CLOSED_CLIENT);
            try {
                wv.clearHistory();
                wv.clearFormData();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            removeView(wv);
            wv.destroy();
        }
        server = null;
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void initWebView(Context context) {
        WebWallpaperRuntime.ensureServiceWorkerBlocked();
        webView = new WebView(context);
        try {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
        webView.setBackgroundColor(Color.BLACK);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setOverScrollMode(OVER_SCROLL_NEVER);
        markTimersActiveOnMain(webView);

        // Required for Wallpaper Engine web wallpapers (WebGL/Spine/Live2D scripts). Local content is
        // served strictly via WebWallpaperServer's contained virtual HTTPS origin without file:// access.
        final WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        disableLegacyWebSql(s);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        webView.addJavascriptInterface(new AudioBridge(this), AUDIO_BRIDGE_NAME);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                final WebWallpaperServer active = server;
                final Uri uri = request != null ? request.getUrl() : null;
                if (active == null || request == null) {
                    if (uri != null && "about".equalsIgnoreCase(uri.getScheme())) {
                        return null;
                    }
                    return blockedInterceptionResponse();
                }
                return active.intercept(request, documentStartJs);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                final WebWallpaperServer active = server;
                final Uri uri = request != null ? request.getUrl() : null;
                if (active == null
                        || uri == null
                        || !"https".equalsIgnoreCase(uri.getScheme())
                        || !active.isOwnHost(uri.getHost())) {
                    return true;
                }
                final String path = uri.getPath();
                if (path != null && "image/svg+xml".equals(WebWallpaperServer.mimeTypeForPath(path))) {
                    return true;
                }
                if ("/__mirage_local".equals(path)) {
                    final String qPath = uri.getQueryParameter("path");
                    if ("image/svg+xml".equals(WebWallpaperServer.mimeTypeForPath(qPath))) {
                        return true;
                    }
                }
                return false;
            }

            @Override
            public void onReceivedError(
                    WebView view, WebResourceRequest request, WebResourceError error) {
                if (!released && request != null && request.isForMainFrame()) {
                    final CharSequence desc = error != null ? error.getDescription() : null;
                    notifyError(SceneLocale.tr("网页加载错误: ", "Web page load error: ")
                            + (desc != null ? desc : "unknown"));
                }
            }

            @Override
            public void onReceivedHttpError(
                    WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
                if (!released && request != null && request.isForMainFrame() && errorResponse != null) {
                    final int code = errorResponse.getStatusCode();
                    if (code >= 400) {
                        notifyError(SceneLocale.tr("网页入口返回 HTTP ", "Web entry returned HTTP ") + code);
                    }
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                final WebWallpaperServer active = server;
                if (released || active == null || url == null || !url.startsWith(active.originUrl() + "/")) {
                    return;
                }
                // Drop any prior document's MessagePort so same-origin reloads/redirects
                // re-establish a fresh ACKed channel instead of posting to a dead port.
                closeStreamPort();
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                final WebWallpaperServer active = server;
                if (released || active == null || url == null || !url.startsWith(active.originUrl() + "/")) {
                    return;
                }
                shimReady = true;
                evalJsCritical("window.__mirageSetPaused&&window.__mirageSetPaused("
                        + (paused ? "true" : "false") + ")");
                pushAudioToJs();
                if (zoom > PreviewViewportMath.MIN_ZOOM + 0.001f
                        || Math.abs(posX - CENTER_POS) >= 0.001f
                        || Math.abs(posY - CENTER_POS) >= 0.001f) {
                    flushPositionToJs();
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                final WebWallpaperServer active = server;
                if (released || active == null || url == null || !url.startsWith(active.originUrl() + "/")) {
                    return;
                }
                pageLoaded = true;
                shimReady = true;
                ensureStreamPort(view, active.originUrl());
                pushAllStateToJs();
                final Runnable cb = pageFinishedListener;
                if (cb != null) {
                    cb.run();
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (released || view != webView) {
                    return true;
                }
                loadGeneration.incrementAndGet();
                Log.e(TAG, "WebView render process gone crashed=" + (detail != null && detail.didCrash()));
                final WebView dead = webView;
                closeStreamPort();
                markTimersPausedOnMain(dead);
                webView = null;
                server = null;
                loadedEntryPath = "";
                pageLoaded = false;
                shimReady = false;
                final boolean hadListener = audioListenerCount > 0;
                audioListenerCount = 0;
                activeAudioStreamCount = 0;
                contentAspect = 0.0f;
                streamEvalInFlight = false;
                streamEvalToken++;
                hasPendingPositionStream = false;
                hasPendingMoveStream = false;
                hasPendingSpectrumStream = false;
                streamDrainScheduled = false;
                positionHandler.removeCallbacksAndMessages(null);
                final boolean wasAudioActive = audioActive;
                audioActive = false;
                if (wasAudioActive || hadListener) {
                    final Runnable cb = audioStateListener;
                    if (cb != null) {
                        positionHandler.post(cb);
                    }
                }
                if (dead != null) {
                    try {
                        removeView(dead);
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                    try {
                        dead.destroy();
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
                notifyError(SceneLocale.tr("网页渲染进程已退出", "WebView renderer exited"));
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage msg) {
                if (msg != null && msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.w(TAG, "WebWallpaper console error: " + msg.message()
                            + " (" + msg.sourceId() + ":" + msg.lineNumber() + ")");
                }
                return true;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                result.cancel();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                result.cancel();
                return true;
            }

            @Override
            public boolean onJsPrompt(
                    WebView view, String url, String message, String def, JsPromptResult result) {
                result.cancel();
                return true;
            }
        });

        addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void markTimersActiveOnMain(WebView wv) {
        if (timersActiveCounted || wv == null) {
            return;
        }
        timersActiveCounted = true;
        final int prev = activeUnpausedWebViews++;
        if (prev == 0) {
            try {
                wv.resumeTimers();
            } catch (RuntimeException ignored) {
                // Ignored: optional platform state transition.
            }
        }
    }

    private void markTimersPausedOnMain(WebView wv) {
        if (!timersActiveCounted) {
            return;
        }
        timersActiveCounted = false;
        if (activeUnpausedWebViews > 0) {
            activeUnpausedWebViews--;
        }
        if (activeUnpausedWebViews == 0 && wv != null) {
            try {
                wv.pauseTimers();
            } catch (RuntimeException ignored) {
                // Ignored: optional platform state transition.
            }
        }
    }

    private void ensureStreamPort(WebView wv, String originUrl) {
        if (released || wv == null || streamPort != null || originUrl == null || originUrl.isEmpty()) {
            return;
        }
        try {
            final WebMessagePort[] channel = wv.createWebMessageChannel();
            if (channel == null || channel.length < 2 || channel[0] == null || channel[1] == null) {
                return;
            }
            final WebMessagePort localPort = channel[0];
            final int gen = loadGeneration.get();
            streamPort = localPort;
            streamPortReady = false;
            localPort.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                @Override
                public void onMessage(WebMessagePort port, WebMessage message) {
                    if (released || gen != loadGeneration.get() || streamPort != localPort) {
                        return;
                    }
                    final String data = message != null ? message.getData() : null;
                    if ("ok".equals(data)) {
                        streamPortReady = true;
                        drainPendingStreamsOnMain();
                    }
                }
            }, positionHandler);
            wv.postWebMessage(
                    new WebMessage("__mirage_port", new WebMessagePort[]{channel[1]}),
                    Uri.parse(originUrl));
        } catch (RuntimeException ignored) {
            closeStreamPort();
        }
    }

    private void closeStreamPort() {
        final WebMessagePort port = streamPort;
        streamPort = null;
        streamPortReady = false;
        if (port != null) {
            try {
                port.setWebMessageCallback(null);
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            try {
                port.close();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    // Explicitly disable legacy WebSQL on older WebView builds as defense-in-depth.
    @SuppressWarnings("deprecation")
    private static void disableLegacyWebSql(WebSettings settings) {
        settings.setDatabaseEnabled(false);
    }

    private void pushAllStateToJs() {
        pushGeneralPropertiesToJs();
        pushUserPropertiesToJs();
        evalJsCritical(String.format(Locale.US, "window.__mirageSetFps&&window.__mirageSetFps(%d)", fps));
        if (rafThrottleFps >= 0) {
            evalJsCritical(String.format(
                    Locale.US,
                    "window.__mirageSetRafFps&&window.__mirageSetRafFps(%d)",
                    rafThrottleFps));
        }
        evalJsCritical(String.format(
                Locale.US, "window.__mirageSetFillMode&&window.__mirageSetFillMode(%d)", fillMode));
        evalJsCritical(String.format(
                Locale.US,
                "window.__mirageSetRenderScale&&window.__mirageSetRenderScale(%.4f)",
                renderScale));
        flushPositionToJs();
        evalJsCritical("window.__mirageSetPaused&&window.__mirageSetPaused(" + (paused ? "true" : "false") + ")");
        pushAudioToJs();
    }

    private void pushUserPropertiesToJs() {
        if (released || webView == null || !pageLoaded) {
            return;
        }
        final JSONObject defaults = server != null ? server.getProjectDefaults() : null;
        final JSONObject obj = WebWallpaperBridge.buildUserPropertiesJson(
                defaults, propertySpecs, propertyOverrides);
        if (obj.length() > 0) {
            final String json = obj.toString();
            if (json.equals(lastPushedPropsJson)) {
                return;
            }
            lastPushedPropsJson = json;
            evalJs("window.__mirageApplyProps&&window.__mirageApplyProps(" + json + ")");
        }
    }

    private void pushGeneralPropertiesToJs() {
        try {
            final JSONObject g = new JSONObject().put("fps", fps);
            evalJsCritical("window.__mirageApplyGeneral&&window.__mirageApplyGeneral(" + g + ")");
        } catch (JSONException ignored) {
            // Ignored: malformed JSON field falls back to default.
        }
    }

    private void pushAudioToJs() {
        evalJsCritical(String.format(
                Locale.US,
                "window.__mirageSetAudio&&window.__mirageSetAudio(%s,%.4f)",
                muted ? "true" : "false",
                volume));
    }

    void evaluateBakeJs(String script, android.webkit.ValueCallback<String> callback) {
        if (released || webView == null || script == null) {
            if (callback != null) {
                callback.onReceiveValue(null);
            }
            return;
        }
        webView.evaluateJavascript(script, callback);
    }

    void triggerInvalidate() {
        if (released) {
            return;
        }
        invalidate();
        if (webView != null) {
            webView.invalidate();
        }
    }

    private void evalJs(String script) {
        if (!released && webView != null && pageLoaded) {
            webView.evaluateJavascript(script, null);
        }
    }

    private void evalJsCritical(String script) {
        if (!released && webView != null && (pageLoaded || shimReady)) {
            webView.evaluateJavascript(script, null);
        }
    }

    private void notifyError(String reason) {
        if (errorListener != null) {
            errorListener.onWebError(reason);
        }
    }
}
