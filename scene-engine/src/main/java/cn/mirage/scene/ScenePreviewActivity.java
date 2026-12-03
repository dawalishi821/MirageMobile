package cn.mirage.scene;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.ScaleGestureDetector;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Fullscreen live preview activity for Wallpaper Engine {@code scene}, {@code video}, and
 * {@code web} wallpapers running in {@code :scene}.
 */
public final class ScenePreviewActivity extends Activity {
    public static final String EXTRA_APPLY_MODE = "applyMode";
    public static final String EXTRA_APPLY_LABEL = "applyLabel";
    public static final String EXTRA_ANCHOR_ZOOM = "anchorZoom";
    public static final String EXTRA_ANCHOR_X = "anchorX";
    public static final String EXTRA_ANCHOR_Y = "anchorY";
    public static final String EXTRA_HOME_SCROLL_PAGES = "homeScrollPages";
    public static final String EXTRA_ANCHOR_PAGE = "anchorPage";
    public static final String EXTRA_RESULT_WALLPAPER_ID = "resultWallpaperId";
    public static final String EXTRA_RESULT_WALLPAPER_TYPE = "resultWallpaperType";
    public static final String EXTRA_RESULT_FILL_MODE = "resultFillMode";
    public static final String EXTRA_RESULT_ANCHOR_ZOOM = "resultAnchorZoom";
    public static final String EXTRA_RESULT_ANCHOR_X = "resultAnchorX";
    public static final String EXTRA_RESULT_ANCHOR_Y = "resultAnchorY";
    public static final String EXTRA_RESULT_HOME_SCROLL_PAGES = "resultHomeScrollPages";
    public static final String EXTRA_RESULT_ANCHOR_PAGE = "resultAnchorPage";

    private static final String TAG = "MirageScene";
    private static final ExecutorService WORK_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                final Thread t = new Thread(r, "MiragePreviewWorker");
                t.setDaemon(true);
                return t;
            });

    private final Handler             mainHandler       = new Handler(Looper.getMainLooper());
    private final Map<String, String> propertyOverrides = new LinkedHashMap<>();

    private SceneSurfaceView        surfaceView;
    private SurfaceView             videoSurfaceView;
    private VideoWallpaperRenderer  videoRenderer;
    private WebWallpaperView        webView;
    private WallpaperBackend        activeBackend;
    private FrameLayout             rootLayout;
    private TextView                statusView;
    private LinearLayout            bottomContainer;
    private HorizontalScrollView    bottomBarScroll;
    private LinearLayout            bottomBar;
    private Button                  anchorPageBtn;
    private Button                  propsBtn;
    private Button                  muteBtn;
    private Button                  captureBtn;
    private Button                  applyBtn;
    private Button                  fillBtn;
    private Button                  viewportResetBtn;
    private TextView                framingHintView;
    private boolean                 framingHintDismissed = false;
    private AlertDialog             propertiesDialog;
    private AlertDialog             anchorPageDialog;
    private SceneAudioFocus         audioFocus;
    private ScaleGestureDetector    scaleGestureDetector;
    private GestureDetector         doubleTapDetector;
    private PreviewViewportMath.State viewportState       = PreviewViewportMath.State.DEFAULT;
    private boolean                 applyMode            = false;
    private String                  applyLabel           = "";
    private int                     homeScrollPages      = VideoWallpaperState.HOME_SCROLL_PAGES_AUTO;
    private int                     anchorPage           = VideoWallpaperState.DEFAULT_ANCHOR_PAGE;
    private boolean                 applyConfirmed       = false;
    private boolean                 capturingFrame       = false;
    private int                     captureGeneration    = 0;
    private Runnable                pendingHudRestore;
    private boolean                 touchStartedInHud    = false;
    private boolean                 touchInEdgeMargin    = false;
    private boolean                 scaling              = false;
    private boolean                 dragging             = false;
    private boolean                 gestureRejected      = false;
    private boolean                 gestureConsumedByPinch = false;
    private boolean                 doubleTapConsumed    = false;
    private boolean                 sentCancelToChild    = false;
    private boolean                 sendingSyntheticCancel = false;
    private float                   downX                = 0.0f;
    private float                   downY                = 0.0f;
    private float                   lastX                = 0.0f;
    private float                   lastY                = 0.0f;
    private float                   lastFocusX           = 0.0f;
    private float                   lastFocusY           = 0.0f;
    private float                   previewRenderScale   = SceneConfig.MAX_SCALE;
    private String                  wallpaperType        = SceneConfig.TYPE_SCENE;
    private String                  pkgPath;
    private long                    sourceOffset         = 0L;
    private long                    sourceLength         = 0L;
    private String                  sceneId;
    private String                  wallpaperTitle       = "";
    private String                  propertyKey;
    private List<ScenePropertySpec> propertySpecs        = Collections.emptyList();
    private boolean                 paused               = false;
    private boolean                 muted                = SceneConfig.DEFAULT_MUTED;
    private float                   volume               = SceneConfig.DEFAULT_VOLUME;
    private int                     fillMode             = SceneConfig.DEFAULT_FILL_MODE;
    private volatile boolean        destroyed            = false;
    private boolean                 initFailed           = false;
    private FrameLayout             pendingMountRoot;
    private File                    pendingMountAssetsDir;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(SceneLocale.wrapContext(newBase));
    }

    public static Intent createApplyIntent(
            Context context,
            String wallpaperType,
            String sourcePath,
            long sourceOffset,
            long sourceLength,
            String sceneId,
            String title,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY,
            int homeScrollPages,
            int anchorPage,
            String applyLabel) {
        final int cleanPages = VideoWallpaperState.clampHomeScrollPages(homeScrollPages);
        final int cleanAnchorPage =
                VideoWallpaperState.clampAnchorPageForCount(anchorPage, cleanPages);
        final Intent intent = new Intent(context, ScenePreviewActivity.class)
                .putExtra("type", SceneConfig.normalizeType(wallpaperType))
                .putExtra("pkg", sourcePath)
                .putExtra("offset", Math.max(0L, sourceOffset))
                .putExtra("length", Math.max(0L, sourceLength))
                .putExtra("sceneId", sceneId)
                .putExtra("title", title)
                .putExtra("fillMode", SceneConfig.clampFillMode(fillMode))
                .putExtra(EXTRA_APPLY_MODE, true)
                .putExtra(EXTRA_ANCHOR_ZOOM, PreviewViewportMath.clampZoom(anchorZoom))
                .putExtra(EXTRA_ANCHOR_X, PreviewViewportMath.clampUnit(anchorX))
                .putExtra(EXTRA_ANCHOR_Y, PreviewViewportMath.clampUnit(anchorY))
                .putExtra(EXTRA_HOME_SCROLL_PAGES, cleanPages)
                .putExtra(EXTRA_ANCHOR_PAGE, cleanAnchorPage);
        if (applyLabel != null && !applyLabel.isEmpty()) {
            intent.putExtra(EXTRA_APPLY_LABEL, applyLabel);
        }
        return intent;
    }

    public static void launch(
            Context context,
            String wallpaperType,
            String sourcePath,
            long sourceOffset,
            long sourceLength,
            String sceneId,
            String title) {
        final Intent intent = new Intent(context, ScenePreviewActivity.class)
                .putExtra("type", SceneConfig.normalizeType(wallpaperType))
                .putExtra("pkg", sourcePath)
                .putExtra("offset", Math.max(0L, sourceOffset))
                .putExtra("length", Math.max(0L, sourceLength))
                .putExtra("sceneId", sceneId)
                .putExtra("title", title);
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WebWallpaperRuntime.ensureInitialized(this);

        final Intent intent = getIntent();
        wallpaperType = (intent != null && intent.hasExtra("type"))
                ? SceneConfig.normalizeType(intent.getStringExtra("type"))
                : SceneConfig.TYPE_SCENE;
        pkgPath = nonNullExtra(intent, "pkg");
        sourceOffset = intent != null ? Math.max(0L, intent.getLongExtra("offset", 0L)) : 0L;
        sourceLength = intent != null ? Math.max(0L, intent.getLongExtra("length", 0L)) : 0L;
        sceneId = nonNullExtra(intent, "sceneId");
        wallpaperTitle = nonNullExtra(intent, "title");
        applyMode = intent != null && intent.getBooleanExtra(EXTRA_APPLY_MODE, false);
        applyLabel = nonNullExtra(intent, EXTRA_APPLY_LABEL);
        homeScrollPages = intent != null
                ? VideoWallpaperState.clampHomeScrollPages(
                        intent.getIntExtra(
                                EXTRA_HOME_SCROLL_PAGES,
                                VideoWallpaperState.HOME_SCROLL_PAGES_AUTO))
                : VideoWallpaperState.HOME_SCROLL_PAGES_AUTO;
        anchorPage = intent != null
                ? VideoWallpaperState.clampAnchorPageForCount(
                        intent.getIntExtra(
                                EXTRA_ANCHOR_PAGE, VideoWallpaperState.DEFAULT_ANCHOR_PAGE),
                        homeScrollPages)
                : VideoWallpaperState.DEFAULT_ANCHOR_PAGE;
        propertyKey = ScenePropertyStore.sceneKey(sceneId, pkgPath, sourceOffset, sourceLength);
        muted = intent != null && intent.hasExtra("muted")
                ? intent.getBooleanExtra("muted", SceneConfig.DEFAULT_MUTED)
                : SceneConfig.DEFAULT_MUTED;
        volume = SceneConfig.DEFAULT_VOLUME;
        previewRenderScale = resolveAutoScale();
        fillMode = intent != null && intent.hasExtra("fillMode")
                ? SceneConfig.clampFillMode(intent.getIntExtra("fillMode", SceneConfig.DEFAULT_FILL_MODE))
                : SceneConfig.DEFAULT_FILL_MODE;
        final float initZoom = intent != null
                ? intent.getFloatExtra(EXTRA_ANCHOR_ZOOM, PreviewViewportMath.MIN_ZOOM)
                : PreviewViewportMath.MIN_ZOOM;
        final float initX = intent != null
                ? intent.getFloatExtra(EXTRA_ANCHOR_X, PreviewViewportMath.CENTER)
                : PreviewViewportMath.CENTER;
        final float initY = intent != null
                ? intent.getFloatExtra(EXTRA_ANCHOR_Y, PreviewViewportMath.CENTER)
                : PreviewViewportMath.CENTER;
        viewportState = new PreviewViewportMath.State(initZoom, initX, initY);

        audioFocus = new SceneAudioFocus(
                this, false, this::activeOwnMediaCount, this::applyAudioToActiveBackend);
        audioFocus.setExternalFocusManaged(SceneConfig.TYPE_WEB.equals(wallpaperType));

        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        rootLayout = root;
        initViewportGestureDetectors();

        statusView = new TextView(this);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        statusView.setGravity(Gravity.CENTER);
        final int pad = dp(24);
        statusView.setPadding(pad, pad, pad, pad);
        root.addView(statusView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(buildViewportResetButton(), buildViewportResetButtonParams());
        root.addView(buildFillModeButton(), buildFillButtonParams());
        if (applyMode) {
            framingHintView = buildFramingHintView();
            root.addView(framingHintView, buildFramingHintParams());
        }
        updateViewportResetButton();
        bottomBar = buildBottomBar();
        bottomBarScroll = new HorizontalScrollView(this);
        bottomBarScroll.setFillViewport(true);
        bottomBarScroll.setHorizontalScrollBarEnabled(false);
        bottomBarScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        bottomBarScroll.setBackgroundColor(0xAA000000);
        bottomBarScroll.addView(bottomBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (applyMode) {
            bottomContainer = new LinearLayout(this);
            bottomContainer.setOrientation(LinearLayout.VERTICAL);
            anchorPageBtn = buildAnchorPageButton();
            bottomContainer.addView(anchorPageBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            bottomContainer.addView(bottomBarScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(bottomContainer, buildBottomBarParams());
        } else {
            root.addView(bottomBarScroll, buildBottomBarParams());
        }
        installWindowInsetsListener(root);
        root.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            final int oldW = oldRight - oldLeft;
            final int oldH = oldBottom - oldTop;
            if (oldW > 0 && oldH > 0
                    && ((right - left) != oldW || (bottom - top) != oldH)) {
                reclampViewportForCurrentLayout();
            }
        });

        setContentView(root);

        if (!SceneConfig.wallpaperSourceExists(wallpaperType, pkgPath, sourceOffset, sourceLength)) {
            initFailed = true;
            setApplyButtonEnabled(false);
            statusView.setText(R.string.mirage_scene_missing_pkg);
            return;
        }

        if (SceneConfig.TYPE_VIDEO.equals(wallpaperType)) {
            if (!SceneEngineSupport.isVideoSupported()) {
                initFailed = true;
                setApplyButtonEnabled(false);
                statusView.setText(R.string.mirage_scene_video_failed);
                return;
            }
            mountVideoSurface(root);
            return;
        }

        if (SceneConfig.TYPE_WEB.equals(wallpaperType)) {
            if (!SceneEngineSupport.isWebSupported(this)) {
                initFailed = true;
                setApplyButtonEnabled(false);
                statusView.setText(R.string.mirage_scene_web_failed);
                return;
            }
            mountWebView(root);
            loadPropertySpecsAsync();
            return;
        }

        if (!SceneEngineSupport.isSupported(this)) {
            initFailed = true;
            setApplyButtonEnabled(false);
            statusView.setText(R.string.mirage_scene_unsupported_scene);
            return;
        }
        if (SceneAssets.isReadyCached(this)) {
            mountSceneSurface(root, SceneAssets.assetsDirectory(this));
        } else {
            final Context appCtx = getApplicationContext();
            final WeakReference<ScenePreviewActivity> weakSelf = new WeakReference<>(this);
            final WeakReference<FrameLayout> weakRoot = new WeakReference<>(root);
            WORK_EXECUTOR.execute(() -> extractAssetsAndMount(appCtx, weakSelf, weakRoot));
        }
        loadPropertySpecsAsync();
    }

    private static File resolvePreviewProjectFile(String sourcePath) {
        if (sourcePath == null || sourcePath.isEmpty()) {
            return null;
        }
        File dir = new File(sourcePath).getParentFile();
        for (int depth = 0; depth < 3 && dir != null; depth++) {
            final File candidate = new File(dir, "project.json");
            if (candidate.isFile()) {
                return candidate;
            }
            dir = dir.getParentFile();
        }
        return ScenePropertySpec.projectFileForPkg(sourcePath);
    }

    private void loadPropertySpecsAsync() {
        final Context appCtx = getApplicationContext() != null
                ? getApplicationContext() : this;
        final String key = propertyKey;
        final String path = pkgPath;
        final WeakReference<ScenePreviewActivity> weakSelf = new WeakReference<>(this);
        WORK_EXECUTOR.execute(() -> {
            final Map<String, String> loadedOverrides = ScenePropertyStore.load(appCtx, key);
            final File projectFile = resolvePreviewProjectFile(path);
            final List<ScenePropertySpec> parsed = projectFile != null
                    ? ScenePropertySpec.parseProjectFile(projectFile)
                    : Collections.emptyList();
            final boolean editable = hasEditableProperty(parsed);
            if (!editable && loadedOverrides.isEmpty()) {
                return;
            }
            final ScenePreviewActivity host = weakSelf.get();
            if (host == null || host.destroyed) {
                return;
            }
            host.mainHandler.post(() -> {
                final ScenePreviewActivity self = weakSelf.get();
                if (self == null || self.destroyed) {
                    return;
                }
                if (!loadedOverrides.isEmpty()) {
                    final Map<String, String> merged = new LinkedHashMap<>(loadedOverrides);
                    merged.putAll(self.propertyOverrides);
                    self.propertyOverrides.clear();
                    self.propertyOverrides.putAll(merged);
                }
                if (editable) {
                    self.propertySpecs = parsed;
                }
                if (self.surfaceView != null && !self.propertyOverrides.isEmpty()) {
                    self.surfaceView.setUserProperties(self.propertyOverrides);
                }
                if (self.webView != null) {
                    self.webView.setUserProperties(self.propertySpecs, self.propertyOverrides);
                }
                if (editable && self.propsBtn != null) {
                    self.propsBtn.setVisibility(View.VISIBLE);
                }
            });
        });
    }

    private static void extractAssetsAndMount(
            Context appCtx,
            WeakReference<ScenePreviewActivity> weakSelf,
            WeakReference<FrameLayout> weakRoot) {
        final Handler main = new Handler(Looper.getMainLooper());
        try {
            if (SceneAssets.isReady(appCtx)) {
                final File readyDir = SceneAssets.assetsDirectory(appCtx);
                main.post(() -> {
                    final ScenePreviewActivity self = weakSelf.get();
                    final FrameLayout root = weakRoot.get();
                    if (self != null && root != null && !self.destroyed
                            && !self.applyConfirmed && !self.isFinishing()) {
                        if (self.paused) {
                            self.pendingMountRoot = root;
                            self.pendingMountAssetsDir = readyDir;
                        } else {
                            self.mountSceneSurface(root, readyDir);
                        }
                    }
                });
                return;
            }
            main.post(() -> {
                final ScenePreviewActivity self = weakSelf.get();
                if (self != null && !self.destroyed && self.statusView != null && self.surfaceView == null) {
                    self.statusView.setText(self.getString(R.string.mirage_scene_preparing_assets, 0));
                }
            });
            final File assetsDir = SceneAssets.ensure(
                    appCtx,
                    (done, total) -> {
                        final int pct = total > 0
                                ? (int) Math.min(100L, (done * 100L) / total)
                                : 0;
                        main.post(() -> {
                            final ScenePreviewActivity self = weakSelf.get();
                            if (self != null && !self.destroyed && self.statusView != null
                                    && self.statusView.getVisibility() == View.VISIBLE) {
                                self.statusView.setText(self.getString(
                                        R.string.mirage_scene_preparing_assets, pct));
                            }
                        });
                    });
            main.post(() -> {
                final ScenePreviewActivity self = weakSelf.get();
                final FrameLayout root = weakRoot.get();
                if (self != null && root != null && !self.destroyed
                        && !self.applyConfirmed && !self.isFinishing()) {
                    if (self.paused) {
                        self.pendingMountRoot = root;
                        self.pendingMountAssetsDir = assetsDir;
                    } else {
                        self.mountSceneSurface(root, assetsDir);
                    }
                }
            });
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "ScenePreviewActivity asset extraction failed", e);
            final String rawReason = e.getMessage();
            final String reason = (rawReason != null && !rawReason.isEmpty())
                    ? rawReason
                    : SceneLocale.tr("未知错误", "unknown");
            main.post(() -> {
                final ScenePreviewActivity self = weakSelf.get();
                if (self != null && !self.destroyed) {
                    self.initFailed = true;
                    self.showStatusError(self.getString(R.string.mirage_scene_assets_failed, reason));
                }
            });
        }
    }

    private void mountSceneSurface(FrameLayout root, File assetsDir) {
        if (destroyed || paused || applyConfirmed || isFinishing() || surfaceView != null) {
            return;
        }
        final File cacheDir = new File(getCacheDir(), "scene-cache");
        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }
        if (audioFocus != null) {
            audioFocus.update(muted, volume, !paused);
        }
        final float effectiveScale = resolveAutoScale();
        previewRenderScale = effectiveScale;
        final boolean effectiveMuted = audioFocus != null ? audioFocus.isEffectiveMuted() : muted;
        final float effectiveVolume = audioFocus != null ? audioFocus.getEffectiveVolume() : volume;
        final SceneConfig config = new SceneConfig(
                pkgPath,
                assetsDir.getAbsolutePath(),
                cacheDir.getAbsolutePath(),
                SceneConfig.DEFAULT_FPS,
                effectiveScale,
                effectiveMuted,
                effectiveVolume,
                fillMode);

        surfaceView = new SceneSurfaceView(this);
        surfaceView.setKeepScreenOn(true);
        surfaceView.setErrorListener(new SceneRendererHost.ErrorListener() {
            @Override
            public void onStartFailed() {
                mainHandler.post(() -> showStatusError(getString(R.string.mirage_scene_init_failed)));
            }

            @Override
            public void onRenderFailure(int vkResult) {
                mainHandler.post(() -> showStatusError(
                        getString(R.string.mirage_scene_render_failed, vkResult)));
            }
        });
        surfaceView.setUserProperties(propertyOverrides);
        surfaceView.configure(config);
        surfaceView.setPaused(paused);
        activeBackend = wrapSceneViewBackend(surfaceView);
        applyViewportToBackend();
        root.addView(surfaceView, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        statusView.setVisibility(View.GONE);
    }

    private void mountVideoSurface(FrameLayout root) {
        if (videoSurfaceView != null) {
            return;
        }
        if (audioFocus != null) {
            audioFocus.update(muted, volume, !paused);
        }
        final boolean effectiveMuted = audioFocus != null ? audioFocus.isEffectiveMuted() : muted;
        final float effectiveVolume = audioFocus != null ? audioFocus.getEffectiveVolume() : volume;

        videoRenderer = new VideoWallpaperRenderer();
        videoRenderer.setErrorListener(reason -> {
            Log.e(TAG, "VideoWallpaperRenderer error: " + reason);
            showStatusError(getString(R.string.mirage_scene_video_failed));
        });
        videoRenderer.setMaxFps(SceneConfig.DEFAULT_FPS);
        videoRenderer.configure(
                pkgPath, sourceOffset, sourceLength, fillMode, effectiveMuted, effectiveVolume);
        videoRenderer.setPaused(paused);
        activeBackend = wrapVideoBackend(videoRenderer);
        applyViewportToBackend();

        videoSurfaceView = new SurfaceView(this);
        videoSurfaceView.setKeepScreenOn(true);
        videoSurfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {}

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (videoRenderer != null) {
                    videoRenderer.onSurfaceChanged(holder.getSurface(), width, height);
                }
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                if (videoRenderer != null) {
                    videoRenderer.onSurfaceDestroyed();
                }
            }
        });
        root.addView(videoSurfaceView, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        statusView.setVisibility(View.GONE);
    }

    private void mountWebView(FrameLayout root) {
        if (webView != null) {
            return;
        }
        if (audioFocus != null) {
            audioFocus.update(muted, volume, !paused);
        }
        final boolean effectiveMuted = audioFocus != null ? audioFocus.isEffectiveMuted() : muted;
        final float effectiveVolume = audioFocus != null ? audioFocus.getEffectiveVolume() : volume;

        webView = new WebWallpaperView(this);
        webView.setKeepScreenOn(true);
        webView.setErrorListener(reason -> {
            Log.e(TAG, "WebWallpaperView error: " + reason);
            showStatusError(getString(R.string.mirage_scene_web_failed));
        });
        webView.setPaused(paused);
        webView.load(
                pkgPath,
                SceneConfig.DEFAULT_FPS,
                effectiveMuted,
                effectiveVolume,
                fillMode,
                previewRenderScale,
                propertySpecs,
                propertyOverrides);
        activeBackend = wrapWebViewBackend(webView);
        applyViewportToBackend();
        root.addView(webView, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        statusView.setVisibility(View.GONE);
    }

    private static WallpaperBackend wrapSceneViewBackend(SceneSurfaceView view) {
        return new WallpaperBackend() {
            @Override public String getType() { return SceneConfig.TYPE_SCENE; }
            @Override public boolean isRunning() { return true; }
            @Override public void setPaused(boolean paused) { view.setPaused(paused); }
            @Override public void setFps(int fps) { view.setFps(fps); }
            @Override public void setMuted(boolean muted) { view.setMuted(muted); }
            @Override public void setVolume(float volume) { view.setVolume(volume); }
            @Override public void setPosition(float panX, float panY) { view.setPosition(panX, panY); }
            @Override public void setViewport(float zoom, float panX, float panY) { view.setViewport(zoom, panX, panY); }
            @Override public float getContentAspect() { return view.getContentAspect(); }
            @Override public boolean allowsVerticalCrop() { return view.allowsVerticalCrop(); }
            @Override public void setFillMode(int fillMode) { view.setFillMode(fillMode); }
            @Override public boolean supportsTouch() { return true; }
            @Override public void dispatchTouch(int action, float x01, float y01) { view.touch(x01, y01, action); }
            @Override public void setAudioSpectrumEnabled(boolean enabled) { view.setAudioSpectrumEnabled(enabled); }
            @Override public void pushAudioSpectrum(float[] left64, float[] right64) { view.setAudioSpectrum(left64, right64); }
            @Override public void trimMemory(boolean aggressive) { view.trimMemory(); }
            @Override public boolean isEmittingAudio(boolean effectiveMuted) { return view.isAudioOutputActive(); }
            @Override public void onSurfaceDestroyed() {}
            @Override public boolean onHiddenTrimMemory(boolean aggressive) { return false; }
            @Override public void release() { view.release(); }
        };
    }

    private static WallpaperBackend wrapVideoBackend(VideoWallpaperRenderer renderer) {
        return new WallpaperBackend() {
            @Override public String getType() { return SceneConfig.TYPE_VIDEO; }
            @Override public boolean isRunning() { return true; }
            @Override public void setPaused(boolean paused) { renderer.setPaused(paused); }
            @Override public void setFps(int fps) { renderer.setMaxFps(fps); }
            @Override public void setMuted(boolean muted) { renderer.setMuted(muted); }
            @Override public void setVolume(float volume) { renderer.setVolume(volume); }
            @Override public void setPosition(float panX, float panY) { renderer.setPosition(panX, panY); }
            @Override public void setViewport(float zoom, float panX, float panY) { renderer.setViewport(zoom, panX, panY); }
            @Override public float getContentAspect() { return renderer.getContentAspect(); }
            @Override public void setFillMode(int fillMode) { renderer.setFillMode(fillMode); }
            @Override public boolean isEmittingAudio(boolean effectiveMuted) { return renderer.isEmittingAudioTrack(); }
            @Override public void onSurfaceDestroyed() { renderer.onSurfaceDestroyed(); }
            @Override public boolean onHiddenTrimMemory(boolean aggressive) { return false; }
            @Override public void release() { renderer.release(); }
        };
    }

    private static WallpaperBackend wrapWebViewBackend(WebWallpaperView view) {
        return new WallpaperBackend() {
            @Override public String getType() { return SceneConfig.TYPE_WEB; }
            @Override public boolean isRunning() { return true; }
            @Override public void setPaused(boolean paused) { view.setPaused(paused); }
            @Override public void setFps(int fps) { view.setFps(fps); }
            @Override public void setMuted(boolean muted) { view.setMuted(muted); }
            @Override public void setVolume(float volume) { view.setVolume(volume); }
            @Override public void setPosition(float panX, float panY) { view.setPosition(panX, panY); }
            @Override public void setViewport(float zoom, float panX, float panY) { view.setViewport(zoom, panX, panY); }
            @Override public float getContentAspect() { return view.getContentAspect(); }
            @Override public boolean fillsViewportWhenAspectUnknown() { return true; }
            @Override public void setFillMode(int fillMode) { view.setFillMode(fillMode); }
            @Override public boolean supportsTouch() { return true; }
            @Override public void dispatchTouch(int action, float x01, float y01) { view.dispatchNormalizedTouch(action, x01, y01); }
            @Override public void pushAudioSpectrum(float[] left64, float[] right64) { view.pushAudioSpectrum(left64, right64); }
            @Override public void trimMemory(boolean aggressive) { view.trimMemory(aggressive); }
            @Override public boolean isEmittingAudio(boolean effectiveMuted) { return !effectiveMuted && view.isAudioActive(); }
            @Override public void onSurfaceDestroyed() {}
            @Override public boolean onHiddenTrimMemory(boolean aggressive) { return false; }
            @Override public void release() { view.release(); }
        };
    }

    private float resolveAutoScale() {
        final DisplayMetrics dm = getResources().getDisplayMetrics();
        final int displayW = dm != null ? dm.widthPixels : 0;
        final int displayH = dm != null ? dm.heightPixels : 0;
        if (SceneConfig.TYPE_WEB.equals(wallpaperType)) {
            return WebWallpaperPresentation.resolveWebRenderScale(
                    SceneConfig.SCALE_AUTO, displayW, displayH);
        }
        return SceneConfig.resolveScale(SceneConfig.SCALE_AUTO, displayW, displayH);
    }

    private void showStatusError(String text) {
        if (!destroyed && statusView != null) {
            initFailed = true;
            statusView.setText(text);
            statusView.setVisibility(View.VISIBLE);
            setApplyButtonEnabled(false);
        }
    }

    private void setApplyButtonEnabled(boolean enabled) {
        if (applyBtn != null) {
            applyBtn.setEnabled(enabled);
            applyBtn.setAlpha(enabled ? 1.0f : 0.5f);
        }
        updateCaptureButtonEnabled();
    }

    private void updateCaptureButtonEnabled() {
        if (captureBtn != null) {
            final boolean enabled = !initFailed && !capturingFrame;
            captureBtn.setEnabled(enabled);
            captureBtn.setAlpha(enabled ? 1.0f : 0.5f);
        }
    }

    private int activeOwnMediaCount() {
        if (destroyed || paused || activeBackend == null) {
            return 0;
        }
        final boolean effMuted = audioFocus == null || audioFocus.isEffectiveMuted();
        return activeBackend.isEmittingAudio(effMuted) ? 1 : 0;
    }

    private void applyAudioToActiveBackend(boolean effectiveMuted, float effectiveVolume) {
        if (activeBackend != null) {
            activeBackend.setMuted(effectiveMuted);
            activeBackend.setVolume(effectiveVolume);
        }
    }

    private Button createPrimaryActionButton(String text) {
        final Button btn = new Button(this);
        styleCompactBarButton(btn);
        btn.setText(text);
        btn.setTextColor(Color.WHITE);
        btn.setBackgroundColor(0xFF2B6CB0);
        btn.setPadding(dp(12), dp(8), dp(12), dp(8));
        return btn;
    }

    private LinearLayout buildBottomBar() {
        final LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.TRANSPARENT);
        bar.setPadding(dp(10), dp(10), dp(10), dp(16));

        final Button backBtn = createBarButton(R.string.mirage_scene_btn_back);
        backBtn.setOnClickListener(v -> finish());
        bar.addView(backBtn, createCompactParams());

        propsBtn = createBarButton(R.string.mirage_scene_btn_props);
        propsBtn.setVisibility(View.GONE);
        propsBtn.setOnClickListener(v -> showPropertiesDialog());
        bar.addView(propsBtn, createCompactParams());

        muteBtn = new Button(this);
        styleCompactBarButton(muteBtn);
        updateMuteButtonText();
        muteBtn.setOnClickListener(v -> toggleMute());
        bar.addView(muteBtn, createCompactParams());

        final View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 0, 1.0f));

        captureBtn = createPrimaryActionButton(getString(R.string.mirage_scene_btn_capture_frame));
        captureBtn.setContentDescription(getString(R.string.mirage_scene_btn_capture_frame_desc));
        captureBtn.setOnClickListener(v -> captureCurrentFrame());
        final LinearLayout.LayoutParams captureLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (applyMode) {
            captureLp.rightMargin = dp(6);
        }
        bar.addView(captureBtn, captureLp);

        if (applyMode) {
            applyBtn = createPrimaryActionButton(!applyLabel.isEmpty()
                    ? applyLabel
                    : getString(R.string.mirage_scene_btn_apply));
            applyBtn.setOnClickListener(v -> confirmApply());
            final LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bar.addView(applyBtn, applyLp);
        }
        return bar;
    }

    private void captureCurrentFrame() {
        if (destroyed || isFinishing() || initFailed || capturingFrame) {
            return;
        }
        if (activeBackend == null || (statusView != null && statusView.getVisibility() == View.VISIBLE)) {
            Toast.makeText(this, R.string.mirage_scene_capture_not_ready, Toast.LENGTH_SHORT).show();
            return;
        }
        final int token = ++captureGeneration;
        capturingFrame = true;
        updateCaptureButtonEnabled();
        if (SceneConfig.TYPE_WEB.equals(wallpaperType)) {
            captureFromWindowWithoutHud(webView, true, token);
        } else {
            final SurfaceView target = SceneConfig.TYPE_VIDEO.equals(wallpaperType)
                    ? videoSurfaceView
                    : surfaceView;
            captureFromSurfaceView(target, token);
        }
    }

    private void captureFromSurfaceView(SurfaceView target, int token) {
        if (target == null
                || target.getWidth() <= 0
                || target.getHeight() <= 0
                || target.getHolder().getSurface() == null
                || !target.getHolder().getSurface().isValid()) {
            captureFromWindowWithoutHud(target, false, token);
            return;
        }
        final Bitmap bitmap = allocateCaptureBitmap(target.getWidth(), target.getHeight());
        if (bitmap == null) {
            finishCaptureWithFailure(token);
            return;
        }
        try {
            PixelCopy.request(target, bitmap, result -> {
                if (destroyed || isFinishing() || token != captureGeneration) {
                    bitmap.recycle();
                    return;
                }
                if (result == PixelCopy.SUCCESS) {
                    saveCapturedBitmapAsync(bitmap, token);
                } else {
                    Log.w(TAG, "SurfaceView PixelCopy failed: " + result);
                    bitmap.recycle();
                    captureFromWindowWithoutHud(target, false, token);
                }
            }, mainHandler);
        } catch (IllegalArgumentException | IllegalStateException e) {
            Log.w(TAG, "SurfaceView PixelCopy request rejected", e);
            bitmap.recycle();
            captureFromWindowWithoutHud(target, false, token);
        }
    }

    private void captureFromWindowWithoutHud(
            View targetView, boolean allowWebCanvasFallback, int token) {
        final Window window = getWindow();
        final View decorView = window != null ? window.getDecorView() : null;
        if (targetView == null
                || targetView.getWidth() <= 0
                || targetView.getHeight() <= 0
                || decorView == null
                || decorView.getWidth() <= 0
                || decorView.getHeight() <= 0) {
            finishCaptureWithFailure(token);
            return;
        }
        final int[] loc = new int[2];
        targetView.getLocationInWindow(loc);
        final Rect srcRect = new Rect(
                loc[0],
                loc[1],
                loc[0] + targetView.getWidth(),
                loc[1] + targetView.getHeight());
        if (!srcRect.intersect(0, 0, decorView.getWidth(), decorView.getHeight()) || srcRect.isEmpty()) {
            finishCaptureWithFailure(token);
            return;
        }

        restoreHudAfterCapture();
        final View[] hudViews = {
                bottomContainer, bottomBarScroll, fillBtn, viewportResetBtn, framingHintView, statusView
        };
        final boolean[] wasVisible = new boolean[hudViews.length];
        for (int i = 0; i < hudViews.length; i++) {
            final View v = hudViews[i];
            if (v != null && v.getVisibility() == View.VISIBLE) {
                wasVisible[i] = true;
                v.setVisibility(View.INVISIBLE);
            }
        }
        pendingHudRestore = () -> {
            for (int i = 0; i < hudViews.length; i++) {
                final View v = hudViews[i];
                if (wasVisible[i] && v != null && v.getVisibility() == View.INVISIBLE) {
                    v.setVisibility(View.VISIBLE);
                }
            }
            pendingHudRestore = null;
        };

        if (rootLayout == null) {
            restoreHudAfterCapture();
            finishCaptureWithFailure(token);
            return;
        }
        rootLayout.postOnAnimation(() -> {
            if (destroyed || isFinishing() || token != captureGeneration) {
                restoreHudAfterCapture();
                return;
            }
            rootLayout.postOnAnimation(() -> {
                if (destroyed || isFinishing() || token != captureGeneration) {
                    restoreHudAfterCapture();
                    return;
                }
                final Bitmap bitmap = allocateCaptureBitmap(srcRect.width(), srcRect.height());
                if (bitmap == null) {
                    restoreHudAfterCapture();
                    finishCaptureWithFailure(token);
                    return;
                }
                try {
                    PixelCopy.request(window, srcRect, bitmap, result -> {
                        if (destroyed || isFinishing() || token != captureGeneration) {
                            restoreHudAfterCapture();
                            bitmap.recycle();
                            return;
                        }
                        if (result == PixelCopy.SUCCESS) {
                            restoreHudAfterCapture();
                            saveCapturedBitmapAsync(bitmap, token);
                        } else {
                            Log.w(TAG, "Window PixelCopy failed: " + result);
                            bitmap.recycle();
                            tryWebCanvasFallbackOrFail(targetView, allowWebCanvasFallback, token);
                        }
                    }, mainHandler);
                } catch (IllegalArgumentException | IllegalStateException e) {
                    Log.w(TAG, "Window PixelCopy request rejected", e);
                    bitmap.recycle();
                    tryWebCanvasFallbackOrFail(targetView, allowWebCanvasFallback, token);
                }
            });
        });
    }

    private void tryWebCanvasFallbackOrFail(
            View targetView, boolean allowWebCanvasFallback, int token) {
        if (allowWebCanvasFallback
                && targetView == webView
                && webView != null
                && webView.getWidth() > 0
                && webView.getHeight() > 0) {
            final Bitmap fallbackBitmap = allocateCaptureBitmap(webView.getWidth(), webView.getHeight());
            if (fallbackBitmap != null) {
                try {
                    webView.draw(new Canvas(fallbackBitmap));
                    restoreHudAfterCapture();
                    saveCapturedBitmapAsync(fallbackBitmap, token);
                    return;
                } catch (RuntimeException e) {
                    Log.w(TAG, "WebView canvas fallback failed", e);
                    fallbackBitmap.recycle();
                }
            }
        }
        restoreHudAfterCapture();
        finishCaptureWithFailure(token);
    }

    private void restoreHudAfterCapture() {
        if (pendingHudRestore != null) {
            pendingHudRestore.run();
        }
    }

    private static Bitmap allocateCaptureBitmap(int width, int height) {
        if (width <= 0 || height <= 0) {
            return null;
        }
        try {
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError | IllegalArgumentException e) {
            Log.e(TAG, "Failed to allocate capture bitmap", e);
            return null;
        }
    }

    private void finishCaptureWithFailure(int token) {
        if (token == captureGeneration) {
            capturingFrame = false;
            updateCaptureButtonEnabled();
        }
        if (!destroyed && !isFinishing()) {
            Toast.makeText(this, R.string.mirage_scene_capture_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void saveCapturedBitmapAsync(Bitmap bitmap, int token) {
        final Context appCtx = getApplicationContext() != null ? getApplicationContext() : this;
        final String title = wallpaperTitle;
        final String id = sceneId;
        final String savedMsg = getString(R.string.mirage_scene_capture_saved);
        final String failedMsg = getString(R.string.mirage_scene_capture_failed);
        final WeakReference<ScenePreviewActivity> weakSelf = new WeakReference<>(this);
        WORK_EXECUTOR.execute(() -> {
            boolean saved = false;
            try {
                PreviewFrameSaver.savePngToGallery(appCtx, bitmap, title, id);
                saved = true;
            } catch (IOException e) {
                Log.e(TAG, "Failed to save preview frame to Gallery", e);
            } finally {
                bitmap.recycle();
            }
            final boolean ok = saved;
            mainHandler.post(() -> {
                final ScenePreviewActivity self = weakSelf.get();
                if (self != null && !self.destroyed && token == self.captureGeneration) {
                    self.capturingFrame = false;
                    self.updateCaptureButtonEnabled();
                }
                Toast.makeText(appCtx, ok ? savedMsg : failedMsg, Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void confirmApply() {
        if (destroyed || initFailed || applyConfirmed) {
            return;
        }
        applyConfirmed = true;
        final int resultFill = SceneConfig.clampFillMode(fillMode);
        final PreviewViewportMath.State resultViewport = viewportState != null
                ? viewportState
                : PreviewViewportMath.State.DEFAULT;
        releaseBackendNow();
        final Intent result = new Intent()
                .putExtra(EXTRA_RESULT_WALLPAPER_ID, sceneId)
                .putExtra(EXTRA_RESULT_WALLPAPER_TYPE, wallpaperType)
                .putExtra(EXTRA_RESULT_FILL_MODE, resultFill)
                .putExtra(EXTRA_RESULT_ANCHOR_ZOOM, resultViewport.zoom)
                .putExtra(EXTRA_RESULT_ANCHOR_X, resultViewport.posX)
                .putExtra(EXTRA_RESULT_ANCHOR_Y, resultViewport.posY)
                .putExtra(EXTRA_RESULT_HOME_SCROLL_PAGES, homeScrollPages)
                .putExtra(EXTRA_RESULT_ANCHOR_PAGE,
                        VideoWallpaperState.clampAnchorPageForCount(anchorPage, homeScrollPages));
        setResult(RESULT_OK, result);
        finish();
    }

    private Button createBarButton(int textRes) {
        final Button btn = new Button(this);
        btn.setText(textRes);
        styleCompactBarButton(btn);
        return btn;
    }

    private LinearLayout.LayoutParams createCompactParams() {
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        return lp;
    }

    private void toggleMute() {
        muted = !muted;
        updateMuteButtonText();
        if (audioFocus != null) {
            audioFocus.update(muted, volume, !paused);
            applyAudioToActiveBackend(audioFocus.isEffectiveMuted(), audioFocus.getEffectiveVolume());
        } else {
            applyAudioToActiveBackend(muted, volume);
        }
    }

    private void showPropertiesDialog() {
        if (!hasEditableProperty(propertySpecs) || isFinishing() || destroyed) {
            return;
        }
        if (propertiesDialog != null && propertiesDialog.isShowing()) {
            return;
        }
        propertiesDialog = ScenePropertiesDialog.show(
                this,
                propertySpecs,
                propertyOverrides,
                new ScenePropertiesDialog.Callbacks() {
                    @Override
                    public void onPropertyChanged(
                            ScenePropertySpec spec, String value, boolean persist) {
                        applyPropertyChange(spec, value, persist);
                    }

                    @Override
                    public void onResetAll() {
                        propertyOverrides.clear();
                        final Context appCtx = getApplicationContext() != null
                                ? getApplicationContext() : ScenePreviewActivity.this;
                        final String key = propertyKey;
                        WORK_EXECUTOR.execute(() -> ScenePropertyStore.clear(appCtx, key));
                        if (surfaceView != null) {
                            for (ScenePropertySpec spec : propertySpecs) {
                                if (spec.isEditable()) {
                                    surfaceView.setUserProperty(
                                            spec.getKey(), spec.getDefaultValue());
                                }
                            }
                        }
                        if (webView != null) {
                            webView.setUserProperties(propertySpecs, propertyOverrides);
                        }
                    }
                },
                () -> propertiesDialog = null);
    }

    private void applyPropertyChange(ScenePropertySpec spec, String value, boolean persist) {
        if (spec.getDefaultValue().equals(value)) {
            propertyOverrides.remove(spec.getKey());
        } else {
            propertyOverrides.put(spec.getKey(), value);
        }
        if (surfaceView != null) {
            surfaceView.setUserProperty(spec.getKey(), value);
        }
        if (webView != null) {
            webView.setUserProperty(spec, value);
        }
        if (persist) {
            final Context appCtx = getApplicationContext() != null ? getApplicationContext() : this;
            final String key = propertyKey;
            final Map<String, String> snapshot = new LinkedHashMap<>(propertyOverrides);
            WORK_EXECUTOR.execute(() -> ScenePropertyStore.save(appCtx, key, snapshot));
        }
    }

    private void styleCompactBarButton(Button btn) {
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btn.setAllCaps(false);
        btn.setPadding(dp(8), dp(8), dp(8), dp(8));
    }

    private Button buildFillModeButton() {
        fillBtn = new Button(this);
        fillBtn.setBackgroundColor(0xAA000000);
        fillBtn.setTextColor(Color.WHITE);
        fillBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        fillBtn.setMinWidth(0);
        fillBtn.setMinimumWidth(0);
        fillBtn.setSingleLine(true);
        fillBtn.setAllCaps(false);
        fillBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        updateFillButtonText();
        fillBtn.setOnClickListener(v -> {
            if (fillMode == SceneConfig.FILL_ASPECT_CROP) {
                fillMode = SceneConfig.FILL_ASPECT_FIT;
            } else if (fillMode == SceneConfig.FILL_ASPECT_FIT) {
                fillMode = SceneConfig.FILL_STRETCH;
            } else {
                fillMode = SceneConfig.FILL_ASPECT_CROP;
            }
            updateFillButtonText();
            viewportState = PreviewViewportMath.State.DEFAULT;
            if (activeBackend != null) {
                activeBackend.setFillMode(fillMode);
            }
            applyViewportToBackend();
            updateViewportResetButton();
        });
        return fillBtn;
    }

    private Button buildViewportResetButton() {
        viewportResetBtn = new Button(this);
        viewportResetBtn.setBackgroundColor(0xAA000000);
        viewportResetBtn.setTextColor(Color.WHITE);
        viewportResetBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        viewportResetBtn.setMinWidth(0);
        viewportResetBtn.setMinimumWidth(0);
        viewportResetBtn.setSingleLine(true);
        viewportResetBtn.setAllCaps(false);
        viewportResetBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        viewportResetBtn.setVisibility(View.GONE);
        viewportResetBtn.setOnClickListener(v -> resetViewport());
        return viewportResetBtn;
    }

    private Button buildAnchorPageButton() {
        final Button btn = new Button(this);
        btn.setBackgroundColor(0xCC121212);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setMinHeight(0);
        btn.setMinimumHeight(0);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setAllCaps(false);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(12), dp(8), dp(12), dp(8));
        btn.setOnClickListener(v -> showAnchorPagePicker());
        anchorPageBtn = btn;
        updateAnchorPageButton();
        return btn;
    }

    private void updateAnchorPageButton() {
        if (anchorPageBtn == null) {
            return;
        }
        final int effPages = VideoWallpaperState.effectiveHomeScrollPages(homeScrollPages);
        final int oneBased =
                VideoWallpaperState.clampAnchorPageForCount(anchorPage, homeScrollPages) + 1;
        if (homeScrollPages == VideoWallpaperState.HOME_SCROLL_PAGES_AUTO) {
            anchorPageBtn.setText(getString(
                    R.string.mirage_scene_anchor_page_btn_auto_fmt, oneBased, effPages));
        } else {
            anchorPageBtn.setText(getString(
                    R.string.mirage_scene_anchor_page_btn_fmt, oneBased, effPages));
        }
    }

    private void showAnchorPagePicker() {
        if (destroyed || isFinishing()) {
            return;
        }
        dismissAnchorPageDialog();
        final int currentIdx =
                VideoWallpaperState.clampAnchorPageForCount(anchorPage, homeScrollPages);
        final String[] labels = VideoWallpaperState.buildAnchorPageLabels(homeScrollPages);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.mirage_scene_anchor_page_dialog_title)
                .setSingleChoiceItems(labels, currentIdx, (dlg, which) -> {
                    anchorPage = VideoWallpaperState.clampAnchorPageForCount(which, homeScrollPages);
                    updateAnchorPageButton();
                    dlg.dismiss();
                })
                .setNeutralButton(R.string.mirage_scene_anchor_page_change_total, (dlg, which) -> {
                    dlg.dismiss();
                    showTotalPagesPicker();
                })
                .setNegativeButton(R.string.mirage_scene_btn_back, null)
                .create();
        dialog.setOnDismissListener(d -> {
            if (anchorPageDialog == d) {
                anchorPageDialog = null;
            }
        });
        anchorPageDialog = dialog;
        dialog.show();
    }

    private void showTotalPagesPicker() {
        if (destroyed || isFinishing()) {
            return;
        }
        dismissAnchorPageDialog();
        final int[] values = {
                VideoWallpaperState.HOME_SCROLL_PAGES_AUTO, 2, 3, 4, 5, 6, 7, 8, 9
        };
        final String[] labels = {
                SceneLocale.tr("自动（默认 3 页）", "Auto (default 3 pages)"),
                SceneLocale.tr("2 页", "2 pages"),
                SceneLocale.tr("3 页", "3 pages"),
                SceneLocale.tr("4 页", "4 pages"),
                SceneLocale.tr("5 页", "5 pages"),
                SceneLocale.tr("6 页", "6 pages"),
                SceneLocale.tr("7 页", "7 pages"),
                SceneLocale.tr("8 页", "8 pages"),
                SceneLocale.tr("9 页", "9 pages")
        };
        int checked = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == homeScrollPages) {
                checked = i;
                break;
            }
        }
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.mirage_scene_total_pages_dialog_title)
                .setSingleChoiceItems(labels, checked, (dlg, which) -> {
                    if (which >= 0 && which < values.length) {
                        homeScrollPages = VideoWallpaperState.clampHomeScrollPages(values[which]);
                        anchorPage = VideoWallpaperState.clampAnchorPageForCount(
                                anchorPage, homeScrollPages);
                        updateAnchorPageButton();
                    }
                    dlg.dismiss();
                    showAnchorPagePicker();
                })
                .setNegativeButton(R.string.mirage_scene_btn_back, null)
                .create();
        dialog.setOnDismissListener(d -> {
            if (anchorPageDialog == d) {
                anchorPageDialog = null;
            }
        });
        anchorPageDialog = dialog;
        dialog.show();
    }

    private void dismissAnchorPageDialog() {
        if (anchorPageDialog != null) {
            if (anchorPageDialog.isShowing()) {
                anchorPageDialog.dismiss();
            }
            anchorPageDialog = null;
        }
    }

    private TextView buildFramingHintView() {
        final TextView hint = new TextView(this);
        hint.setBackgroundColor(0x99000000);
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setText(R.string.mirage_scene_framing_hint);
        hint.setPadding(dp(12), dp(6), dp(12), dp(6));
        hint.setClickable(false);
        hint.setFocusable(false);
        return hint;
    }

    private FrameLayout.LayoutParams buildFramingHintParams() {
        final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.topMargin = dp(52);
        return lp;
    }

    private void dismissFramingHint() {
        if (framingHintDismissed || framingHintView == null) {
            return;
        }
        framingHintDismissed = true;
        final TextView target = framingHintView;
        target.animate()
                .alpha(0.0f)
                .setDuration(220L)
                .withEndAction(() -> target.setVisibility(View.GONE))
                .start();
    }

    private FrameLayout.LayoutParams buildViewportResetButtonParams() {
        final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.topMargin = dp(12);
        lp.leftMargin = dp(12);
        return lp;
    }

    private FrameLayout.LayoutParams buildFillButtonParams() {
        final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.topMargin = dp(12);
        lp.rightMargin = dp(12);
        return lp;
    }

    private FrameLayout.LayoutParams buildBottomBarParams() {
        final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        return lp;
    }

    private void installWindowInsetsListener(FrameLayout root) {
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            final int topInset;
            final int bottomInset;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                final android.graphics.Insets sys = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                final android.graphics.Insets statusIgnoring =
                        insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars());
                topInset = Math.max(sys.top, statusIgnoring.top);
                bottomInset = sys.bottom;
            } else {
                topInset = Math.max(getLegacyTopInset(insets), getLegacyDisplayCutoutTopInset(insets));
                bottomInset = getLegacyBottomInset(insets);
            }
            if (viewportResetBtn != null) {
                final FrameLayout.LayoutParams lp =
                        (FrameLayout.LayoutParams) viewportResetBtn.getLayoutParams();
                lp.topMargin = topInset + dp(12);
                viewportResetBtn.setLayoutParams(lp);
            }
            if (fillBtn != null) {
                final FrameLayout.LayoutParams lp =
                        (FrameLayout.LayoutParams) fillBtn.getLayoutParams();
                lp.topMargin = topInset + dp(12);
                fillBtn.setLayoutParams(lp);
            }
            if (framingHintView != null) {
                final FrameLayout.LayoutParams lp =
                        (FrameLayout.LayoutParams) framingHintView.getLayoutParams();
                lp.topMargin = topInset + dp(52);
                framingHintView.setLayoutParams(lp);
            }
            if (bottomBar != null) {
                bottomBar.setPadding(
                        dp(10), dp(10), dp(10), Math.max(dp(16), bottomInset + dp(10)));
            }
            return insets;
        });
    }

    private void updateFillButtonText() {
        if (fillBtn == null) {
            return;
        }
        if (fillMode == SceneConfig.FILL_ASPECT_FIT) {
            fillBtn.setText(R.string.mirage_scene_fill_fit);
        } else if (fillMode == SceneConfig.FILL_STRETCH) {
            fillBtn.setText(R.string.mirage_scene_fill_stretch);
        } else {
            fillBtn.setText(R.string.mirage_scene_fill_crop);
        }
    }

    private void updateMuteButtonText() {
        if (muteBtn != null) {
            muteBtn.setText(muted ? R.string.mirage_scene_audio_off : R.string.mirage_scene_audio_on);
        }
    }

    @SuppressWarnings("deprecation")
    private static int getLegacyTopInset(WindowInsets insets) {
        return insets.getSystemWindowInsetTop();
    }

    @SuppressWarnings("deprecation")
    private static int getLegacyDisplayCutoutTopInset(WindowInsets insets) {
        if (insets.getDisplayCutout() != null) {
            return insets.getDisplayCutout().getSafeInsetTop();
        }
        return 0;
    }

    @SuppressWarnings("deprecation")
    private static int getLegacyBottomInset(WindowInsets insets) {
        return insets.getSystemWindowInsetBottom();
    }

    private static String nonNullExtra(Intent intent, String key) {
        final String v = intent != null ? intent.getStringExtra(key) : null;
        return v != null ? v : "";
    }

    private static boolean hasEditableProperty(List<ScenePropertySpec> specs) {
        for (ScenePropertySpec spec : specs) {
            if (spec.isEditable()) {
                return true;
            }
        }
        return false;
    }

    private int dp(int value) {
        return ScenePropertiesDialog.dp(this, value);
    }

    private void initViewportGestureDetectors() {
        scaleGestureDetector = new ScaleGestureDetector(
                this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(ScaleGestureDetector detector) {
                        scaling = true;
                        gestureConsumedByPinch = true;
                        dragging = false;
                        lastFocusX = detector.getFocusX();
                        lastFocusY = detector.getFocusY();
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        final int viewW = rootLayout != null ? rootLayout.getWidth() : 0;
                        final int viewH = rootLayout != null ? rootLayout.getHeight() : 0;
                        if (activeBackend == null || viewW <= 0 || viewH <= 0) {
                            return false;
                        }
                        final float focusX = detector.getFocusX();
                        final float focusY = detector.getFocusY();
                        final float panDx = focusX - lastFocusX;
                        final float panDy = focusY - lastFocusY;
                        lastFocusX = focusX;
                        lastFocusY = focusY;
                        viewportState = PreviewViewportMath.applyZoomAt(
                                viewportState,
                                detector.getScaleFactor(),
                                focusX,
                                focusY,
                                panDx,
                                panDy,
                                effectiveContentAspect(viewW, viewH),
                                viewW,
                                viewH,
                                fillMode,
                                activeBackend.allowsVerticalCrop());
                        applyViewportToBackend();
                        updateViewportResetButton();
                        dismissFramingHint();
                        return true;
                    }

                    @Override
                    public void onScaleEnd(ScaleGestureDetector detector) {
                        scaling = false;
                    }
                });
        scaleGestureDetector.setQuickScaleEnabled(false);

        doubleTapDetector = new GestureDetector(
                this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        final int viewW = rootLayout != null ? rootLayout.getWidth() : 0;
                        final int viewH = rootLayout != null ? rootLayout.getHeight() : 0;
                        if (activeBackend == null || viewW <= 0 || viewH <= 0) {
                            return false;
                        }
                        sendSyntheticCancelToChildren(e);
                        viewportState = PreviewViewportMath.toggleDoubleTapZoom(
                                viewportState,
                                e.getX(),
                                e.getY(),
                                effectiveContentAspect(viewW, viewH),
                                viewW,
                                viewH,
                                fillMode,
                                activeBackend.allowsVerticalCrop());
                        applyViewportToBackend();
                        updateViewportResetButton();
                        dismissFramingHint();
                        doubleTapConsumed = true;
                        return true;
                    }
                });
    }

    private void resetViewport() {
        viewportState = PreviewViewportMath.State.DEFAULT;
        applyViewportToBackend();
        updateViewportResetButton();
    }

    private void applyViewportToBackend() {
        if (activeBackend != null) {
            activeBackend.setViewport(viewportState.zoom, viewportState.posX, viewportState.posY);
        }
    }

    private void updateViewportResetButton() {
        if (viewportResetBtn == null) {
            return;
        }
        if (viewportState.isDefault()) {
            if (viewportResetBtn.getVisibility() != View.GONE) {
                viewportResetBtn.setVisibility(View.GONE);
            }
            return;
        }
        final String targetText = viewportState.zoom > PreviewViewportMath.MIN_ZOOM + PreviewViewportMath.ZOOM_EPS
                ? getString(R.string.mirage_scene_viewport_zoom_reset, viewportState.zoom)
                : getString(R.string.mirage_scene_viewport_reset);
        if (!TextUtils.equals(viewportResetBtn.getText(), targetText)) {
            viewportResetBtn.setText(targetText);
        }
        if (viewportResetBtn.getVisibility() != View.VISIBLE) {
            viewportResetBtn.setVisibility(View.VISIBLE);
        }
    }

    private float effectiveContentAspect(int viewW, int viewH) {
        if (activeBackend == null) {
            return 0.0f;
        }
        final float aspect = activeBackend.getContentAspect();
        if (aspect > 0.0f) {
            return aspect;
        }
        if (activeBackend.fillsViewportWhenAspectUnknown() && viewW > 0 && viewH > 0) {
            return (float) viewW / (float) viewH;
        }
        return 0.0f;
    }

    private void reclampViewportForCurrentLayout() {
        if (rootLayout == null || activeBackend == null) {
            return;
        }
        final int w = rootLayout.getWidth();
        final int h = rootLayout.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        final float aspect = effectiveContentAspect(w, h);
        if (aspect <= 0.0f) {
            return;
        }
        final PreviewViewportMath.State clamped = PreviewViewportMath.reclampForViewportChange(
                viewportState,
                aspect,
                w,
                h,
                fillMode,
                activeBackend.allowsVerticalCrop());
        if (Float.compare(clamped.zoom, viewportState.zoom) != 0
                || Float.compare(clamped.posX, viewportState.posX) != 0
                || Float.compare(clamped.posY, viewportState.posY) != 0) {
            viewportState = clamped;
            applyViewportToBackend();
            updateViewportResetButton();
        }
    }

    private boolean isTouchInView(View view, MotionEvent ev) {
        if (view == null || view.getVisibility() != View.VISIBLE || ev == null) {
            return false;
        }
        final int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        final float rx = ev.getRawX();
        final float ry = ev.getRawY();
        return rx >= loc[0]
                && rx <= loc[0] + view.getWidth()
                && ry >= loc[1]
                && ry <= loc[1] + view.getHeight();
    }

    private void sendSyntheticCancelToChildren(MotionEvent source) {
        if (sentCancelToChild || source == null) {
            return;
        }
        sentCancelToChild = true;
        final MotionEvent cancelEv = MotionEvent.obtain(source);
        cancelEv.setAction(MotionEvent.ACTION_CANCEL);
        sendingSyntheticCancel = true;
        try {
            super.dispatchTouchEvent(cancelEv);
        } finally {
            sendingSyntheticCancel = false;
            cancelEv.recycle();
        }
    }

    private void clearGestureState() {
        touchStartedInHud = false;
        touchInEdgeMargin = false;
        scaling = false;
        dragging = false;
        gestureRejected = false;
        gestureConsumedByPinch = false;
        doubleTapConsumed = false;
        sentCancelToChild = false;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (sendingSyntheticCancel || ev == null) {
            return super.dispatchTouchEvent(ev);
        }
        if (destroyed
                || paused
                || activeBackend == null
                || (propertiesDialog != null && propertiesDialog.isShowing())
                || (anchorPageDialog != null && anchorPageDialog.isShowing())) {
            return super.dispatchTouchEvent(ev);
        }

        final int action = ev.getActionMasked();
        final int viewW = rootLayout != null ? rootLayout.getWidth() : 0;
        final int viewH = rootLayout != null ? rootLayout.getHeight() : 0;

        if (action == MotionEvent.ACTION_DOWN) {
            clearGestureState();
            touchStartedInHud = isTouchInView(bottomContainer, ev)
                    || isTouchInView(bottomBarScroll, ev)
                    || isTouchInView(bottomBar, ev)
                    || isTouchInView(fillBtn, ev)
                    || isTouchInView(viewportResetBtn, ev);
            final float edgeMargin = viewW > 0 ? Math.max(dp(16), viewW * 0.04f) : 0.0f;
            touchInEdgeMargin = viewW > 0
                    && (ev.getX() < edgeMargin || ev.getX() > viewW - edgeMargin);
            downX = ev.getX();
            downY = ev.getY();
            lastX = downX;
            lastY = downY;
        }

        if (!touchStartedInHud && viewW > 0 && viewH > 0) {
            final boolean wasScaling = scaling;
            if (scaleGestureDetector != null) {
                scaleGestureDetector.onTouchEvent(ev);
            }
            if (!wasScaling && scaling) {
                sendSyntheticCancelToChildren(ev);
            }
            if (!scaling && !gestureConsumedByPinch && !touchInEdgeMargin && doubleTapDetector != null) {
                doubleTapDetector.onTouchEvent(ev);
            }
            if (doubleTapConsumed && action == MotionEvent.ACTION_DOWN) {
                return true;
            }

            switch (action) {
                case MotionEvent.ACTION_POINTER_DOWN: {
                    if (dragging) {
                        dragging = false;
                    }
                    if (ev.getPointerCount() >= 2) {
                        sendSyntheticCancelToChildren(ev);
                    }
                    return true;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    if (scaling || gestureConsumedByPinch || dragging || sentCancelToChild) {
                        return true;
                    }
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (scaling || gestureConsumedByPinch || doubleTapConsumed || ev.getPointerCount() > 1) {
                        return true;
                    }
                    if (!touchInEdgeMargin && !gestureRejected) {
                        final float aspect = effectiveContentAspect(viewW, viewH);
                        final PreviewViewportMath.Overflow overflow = PreviewViewportMath.computeOverflow(
                                aspect,
                                viewW,
                                viewH,
                                fillMode,
                                viewportState.zoom,
                                activeBackend.allowsVerticalCrop());
                        if (!overflow.canPanX() && !overflow.canPanY()) {
                            break;
                        }
                        final float x = ev.getX();
                        final float y = ev.getY();
                        if (!dragging) {
                            final float slop = Math.max(
                                    dp(8),
                                    ViewConfiguration.get(this).getScaledTouchSlop());
                            final float dx = x - downX;
                            final float dy = y - downY;
                            final float absDx = Math.abs(dx);
                            final float absDy = Math.abs(dy);
                            final boolean zoomed = viewportState.zoom
                                    > PreviewViewportMath.MIN_ZOOM + PreviewViewportMath.ZOOM_EPS;
                            final boolean startDrag;
                            if (zoomed) {
                                startDrag = Math.hypot(dx, dy) > slop;
                            } else if (overflow.canPanX() && !overflow.canPanY()) {
                                if (absDy > slop && absDy >= absDx) {
                                    gestureRejected = true;
                                    break;
                                }
                                startDrag = absDx > slop && absDx > absDy * 1.2f;
                            } else if (overflow.canPanY() && !overflow.canPanX()) {
                                if (absDx > slop && absDx >= absDy) {
                                    gestureRejected = true;
                                    break;
                                }
                                startDrag = absDy > slop && absDy > absDx * 1.2f;
                            } else {
                                startDrag = Math.hypot(dx, dy) > slop;
                            }
                            if (startDrag) {
                                dragging = true;
                                sendSyntheticCancelToChildren(ev);
                                lastX = x;
                                lastY = y;
                                viewportState = PreviewViewportMath.applyDrag(
                                        viewportState,
                                        dx,
                                        dy,
                                        aspect,
                                        viewW,
                                        viewH,
                                        fillMode,
                                        activeBackend.allowsVerticalCrop());
                                applyViewportToBackend();
                                updateViewportResetButton();
                                dismissFramingHint();
                                return true;
                            }
                        } else {
                            final float stepDx = x - lastX;
                            final float stepDy = y - lastY;
                            lastX = x;
                            lastY = y;
                            viewportState = PreviewViewportMath.applyDrag(
                                    viewportState,
                                    stepDx,
                                    stepDy,
                                    aspect,
                                    viewW,
                                    viewH,
                                    fillMode,
                                    activeBackend.allowsVerticalCrop());
                            applyViewportToBackend();
                            updateViewportResetButton();
                            return true;
                        }
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    final boolean consume = dragging
                            || scaling
                            || gestureConsumedByPinch
                            || doubleTapConsumed
                            || sentCancelToChild;
                    clearGestureState();
                    if (consume) {
                        return true;
                    }
                    break;
                }
                default:
                    break;
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            clearGestureState();
        }

        return super.dispatchTouchEvent(ev);
    }

    @Override
    protected void onResume() {
        super.onResume();
        paused = false;
        if (initFailed || applyConfirmed || isFinishing()) {
            return;
        }
        if (surfaceView == null
                && pendingMountRoot != null
                && pendingMountAssetsDir != null) {
            final FrameLayout root = pendingMountRoot;
            final File dir = pendingMountAssetsDir;
            pendingMountRoot = null;
            pendingMountAssetsDir = null;
            mountSceneSurface(root, dir);
        }
        if (audioFocus != null) {
            audioFocus.update(muted, volume, true);
        }
        final boolean effectiveMuted = audioFocus != null ? audioFocus.isEffectiveMuted() : muted;
        final float effectiveVolume = audioFocus != null ? audioFocus.getEffectiveVolume() : volume;
        applyAudioToActiveBackend(effectiveMuted, effectiveVolume);
        if (activeBackend != null) {
            activeBackend.setFps(SceneConfig.DEFAULT_FPS);
            activeBackend.setFillMode(fillMode);
            applyViewportToBackend();
            activeBackend.setPaused(false);
        }
    }

    @Override
    protected void onPause() {
        paused = true;
        captureGeneration++;
        restoreHudAfterCapture();
        if (capturingFrame) {
            capturingFrame = false;
            updateCaptureButtonEnabled();
        }
        if (audioFocus != null) {
            audioFocus.update(muted, volume, false);
        }
        applyAudioToActiveBackend(true, volume);
        if (activeBackend != null) {
            activeBackend.setPaused(true);
        }
        super.onPause();
    }

    private void releaseBackendNow() {
        pendingMountRoot = null;
        pendingMountAssetsDir = null;
        if (audioFocus != null) {
            audioFocus.release();
            audioFocus = null;
        }
        if (activeBackend != null) {
            activeBackend.release();
            activeBackend = null;
        }
        surfaceView = null;
        videoRenderer = null;
        webView = null;
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        captureGeneration++;
        restoreHudAfterCapture();
        mainHandler.removeCallbacksAndMessages(null);
        if (propertiesDialog != null && propertiesDialog.isShowing()) {
            propertiesDialog.dismiss();
        }
        propertiesDialog = null;
        dismissAnchorPageDialog();
        releaseBackendNow();
        super.onDestroy();
    }
}
