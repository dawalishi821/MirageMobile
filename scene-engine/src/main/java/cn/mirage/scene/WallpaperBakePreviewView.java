package cn.mirage.scene;

import android.app.Presentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.system.ErrnoException;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight, touch-transparent live wallpaper preview view for embedding real {@code scene} or
 * {@code web} wallpaper rendering inside alignment/export dialogs.
 *
 * <p>{@code scene} wallpapers render offscreen inside the isolated {@code :scene_preview} process via
 * {@link ScenePreviewService} and stream double-buffered {@link SharedMemory} frames into an
 * {@link ImageView}, keeping Vulkan allocation, shader compilation, and native teardown off the
 * main UI thread and process.
 */
public final class WallpaperBakePreviewView extends FrameLayout {
    public interface PreviewListener {
        void onFirstFrame();

        void onContentAspect(float aspect);

        void onPreviewError(String reason);
    }

    private static final String TAG = "MirageScene";
    private static final int MAX_PREVIEW_LONG_EDGE = 640;
    private static final int MIN_PREVIEW_DIM = 64;
    private static final int PREVIEW_FPS = ScenePreviewService.PREVIEW_FPS;
    private static final float WEB_RENDER_SCALE = 0.5f;
    private static final long BIND_TIMEOUT_MS = 8_000L;

    private static final ExecutorService PREP_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "MirageBakePreviewPrep");
        t.setDaemon(true);
        return t;
    });

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Handler replyHandler = new Handler(Looper.getMainLooper(), this::handleServiceMessage);
    private final Messenger replyMessenger = new Messenger(replyHandler);

    private PreviewListener listener;
    private boolean released = false;
    private boolean paused = false;
    private boolean firstFrameRendered = false;
    private int loadGeneration = 0;
    private int activeSessionId = 0;
    private String currentType = "";
    private String currentSourcePath = "";
    private long currentSourceOffset = 0L;
    private long currentSourceLength = 0L;
    private String currentSourceId = "";
    private float lastReportedAspect = 0.0f;

    // Isolated :scene_preview offscreen streaming state for scene wallpapers
    private ImageView sceneImageView;
    private Bitmap frameBitmap;
    private int renderW = 0;
    private int renderH = 0;
    private boolean sceneStarted = false;
    private boolean aspectAdjustedOnce = false;
    private boolean pendingAspectRestart = false;
    private SharedMemory activeSharedMem;
    private ByteBuffer activeReadBuf;
    private Messenger serviceMessenger;
    private boolean serviceBound = false;
    private boolean serviceConnecting = false;
    private PendingStart pendingStart;

    // WebView preview state
    private TextureView webTextureView;
    private Surface webSurface;
    private VirtualDisplay webVirtualDisplay;
    private Presentation webPresentation;
    private int webVirtualW = 0;
    private int webVirtualH = 0;
    private int webPendingGen = 0;
    private String webPendingPath = "";
    private List<ScenePropertySpec> webPendingSpecs;
    private Map<String, String> webPendingOverrides;
    private WebWallpaperView webView;

    // Video preview state
    private TextureView videoTextureView;
    private Surface videoSurface;
    private MediaPlayer videoPlayer;
    private SeamlessVideoLooper videoSwLooper;
    private boolean videoPrepared = false;

    private final Runnable webAspectProbeTask = this::reportWebAspectIfValid;
    private final Runnable deferredSceneStart = this::startSceneSessionIfReady;
    private final Runnable bindTimeoutTask = () -> {
        if (!released && serviceConnecting && serviceMessenger == null) {
            tearDownSceneView();
            notifyError(SceneLocale.tr("场景实时预览服务响应超时", "Live scene preview service timed out"));
        }
    };

    private static final class PendingStart {
        final int sessionId;
        final String sourcePath;
        final String sourceId;
        final int width;
        final int height;
        final SharedMemory sharedMemory;

        PendingStart(
                int sessionId,
                String sourcePath,
                String sourceId,
                int width,
                int height,
                SharedMemory sharedMemory) {
            this.sessionId = sessionId;
            this.sourcePath = sourcePath;
            this.sourceId = sourceId;
            this.width = width;
            this.height = height;
            this.sharedMemory = sharedMemory;
        }
    }

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            mainHandler.removeCallbacks(bindTimeoutTask);
            serviceConnecting = false;
            if (released || !serviceBound) {
                unbindPreviewService();
                return;
            }
            serviceMessenger = new Messenger(service);
            final PendingStart start = pendingStart;
            pendingStart = null;
            if (start != null && start.sessionId == activeSessionId) {
                sendStartPreview(start);
            } else if (start != null) {
                closeSharedMemory(start.sharedMemory);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mainHandler.removeCallbacks(bindTimeoutTask);
            serviceMessenger = null;
            serviceConnecting = false;
            if (!released && SceneConfig.TYPE_SCENE.equals(currentType) && sceneStarted) {
                tearDownSceneView();
                notifyError(SceneLocale.tr("场景实时预览连接中断", "Live scene preview connection lost"));
            }
        }

        @Override
        public void onBindingDied(ComponentName name) {
            mainHandler.removeCallbacks(bindTimeoutTask);
            serviceMessenger = null;
            serviceConnecting = false;
            if (!released && SceneConfig.TYPE_SCENE.equals(currentType) && sceneStarted) {
                tearDownSceneView();
                notifyError(SceneLocale.tr("场景实时预览进程已退出", "Live scene preview process exited"));
            }
        }

        @Override
        public void onNullBinding(ComponentName name) {
            mainHandler.removeCallbacks(bindTimeoutTask);
            serviceMessenger = null;
            serviceConnecting = false;
            if (!released && SceneConfig.TYPE_SCENE.equals(currentType)) {
                tearDownSceneView();
                notifyError(SceneLocale.tr("无法连接场景实时预览服务", "Unable to connect live scene preview service"));
            }
        }
    };

    public WallpaperBakePreviewView(Context context) {
        super(context);
        setClickable(false);
        setFocusable(false);
        setFocusableInTouchMode(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    }

    static int[] computeWebPreviewVirtualSize(int viewW, int viewH) {
        if (viewW <= 0 || viewH <= 0) {
            return new int[]{1920, 1080};
        }
        final float aspect = (float) viewW / (float) viewH;
        final int w;
        final int h;
        if (aspect >= 1.0f) {
            w = Math.min(1920, Math.max(256, Math.round(1080.0f * aspect))) & ~1;
            h = Math.max(256, Math.round(w / aspect)) & ~1;
        } else {
            h = Math.min(1920, Math.max(256, Math.round(1080.0f / aspect))) & ~1;
            w = Math.max(256, Math.round(h * aspect)) & ~1;
        }
        return new int[]{Math.max(256, w), Math.max(256, h)};
    }

    static int[] computePreviewRenderSize(int viewW, int viewH) {
        return computePreviewRenderSize(viewW, viewH, MAX_PREVIEW_LONG_EDGE);
    }

    static int[] computePreviewRenderSize(int viewW, int viewH, int maxLongEdge) {
        if (viewW <= 0 || viewH <= 0) {
            return new int[]{MIN_PREVIEW_DIM, MIN_PREVIEW_DIM};
        }
        final int effectiveMax = Math.max(MIN_PREVIEW_DIM, Math.min(MAX_PREVIEW_LONG_EDGE, maxLongEdge));
        final int longest = Math.max(viewW, viewH);
        final double scale = longest > effectiveMax
                ? (double) effectiveMax / (double) longest
                : 1.0;
        int rw = (int) Math.round(viewW * scale) & ~1;
        int rh = (int) Math.round(viewH * scale) & ~1;
        if (rw < MIN_PREVIEW_DIM) {
            rw = MIN_PREVIEW_DIM;
        }
        if (rh < MIN_PREVIEW_DIM) {
            rh = MIN_PREVIEW_DIM;
        }
        return new int[]{rw, rh};
    }

    public void setPreviewListener(PreviewListener listener) {
        this.listener = listener;
        if (listener != null && firstFrameRendered && !released) {
            listener.onFirstFrame();
            if (lastReportedAspect > 0.0f) {
                listener.onContentAspect(lastReportedAspect);
            }
        }
    }

    public void load(String type, String sourcePath, String sourceId) {
        load(type, sourcePath, 0L, 0L, sourceId);
    }

    public void load(String type, String sourcePath, long sourceOffset, long sourceLength, String sourceId) {
        if (released) {
            return;
        }
        final String normType = SceneConfig.normalizeType(type);
        final String cleanPath = sourcePath != null ? sourcePath.trim() : "";
        final long safeOffset = Math.max(0L, sourceOffset);
        final long safeLength = Math.max(0L, sourceLength);
        final String cleanId = sourceId != null ? sourceId.trim() : "";
        if (cleanPath.isEmpty()) {
            notifyError(SceneLocale.tr("壁纸路径为空", "Wallpaper path is empty"));
            return;
        }
        if (normType.equals(currentType)
                && cleanPath.equals(currentSourcePath)
                && safeOffset == currentSourceOffset
                && safeLength == currentSourceLength
                && cleanId.equals(currentSourceId)) {
            return;
        }
        final int gen = ++loadGeneration;
        mainHandler.removeCallbacksAndMessages(null);
        firstFrameRendered = false;
        lastReportedAspect = 0.0f;
        currentType = normType;
        currentSourcePath = cleanPath;
        currentSourceOffset = safeOffset;
        currentSourceLength = safeLength;
        currentSourceId = cleanId;

        if (!SceneConfig.wallpaperSourceExists(normType, cleanPath, safeOffset, safeLength)) {
            notifyError(SceneLocale.tr("未找到可用的壁纸文件", "No usable wallpaper file found"));
            return;
        }
        if (SceneConfig.TYPE_WEB.equals(normType)) {
            tearDownSceneView();
            tearDownVideoView();
            loadWeb(gen, cleanPath, cleanId);
        } else if (SceneConfig.TYPE_SCENE.equals(normType)) {
            tearDownWebView();
            tearDownVideoView();
            loadScene(cleanPath);
        } else if (SceneConfig.TYPE_VIDEO.equals(normType)) {
            tearDownSceneView();
            tearDownWebView();
            loadVideo(gen, cleanPath, safeOffset, safeLength);
        } else {
            notifyError(SceneLocale.tr("不支持该壁纸类型的实时预览", "Live preview is not supported for this wallpaper type"));
        }
    }

    public void setPaused(boolean paused) {
        if (this.paused == paused || released) {
            return;
        }
        this.paused = paused;
        if (serviceMessenger != null && activeSessionId > 0) {
            try {
                serviceMessenger.send(Message.obtain(
                        null,
                        ScenePreviewService.MSG_SET_PAUSED,
                        activeSessionId,
                        paused ? 1 : 0));
            } catch (RemoteException ignored) {
                // Ignored: remote peer or IPC endpoint disconnected.
            }
        }
        if (webView != null) {
            webView.setPaused(paused);
        }
        if (videoSwLooper != null) {
            videoSwLooper.setPaused(paused);
        }
        if (videoPlayer != null && videoPrepared) {
            try {
                if (paused) {
                    if (videoPlayer.isPlaying()) {
                        videoPlayer.pause();
                    }
                } else if (!videoPlayer.isPlaying()) {
                    videoPlayer.start();
                }
            } catch (IllegalStateException ignored) {
                // Ignored: player transitioning state.
            }
        }
    }

    public void release() {
        if (released) {
            return;
        }
        released = true;
        loadGeneration++;
        mainHandler.removeCallbacksAndMessages(null);
        replyHandler.removeCallbacksAndMessages(null);
        listener = null;
        tearDownSceneView();
        tearDownWebView();
        tearDownVideoView();
        removeAllViews();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        return false;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        return false;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (released || !SceneConfig.TYPE_SCENE.equals(currentType) || w <= 0 || h <= 0) {
            return;
        }
        if (!sceneStarted) {
            scheduleDeferredSceneStart();
            return;
        }
        if (pendingAspectRestart) {
            pendingAspectRestart = false;
            final int[] dims = computePreviewRenderSize(
                    w, h, DevicePerformanceProfile.scenePreviewMaxDim(getContext()));
            if (Math.abs(dims[0] - renderW) >= 4 || Math.abs(dims[1] - renderH) >= 4) {
                startSceneSessionWithSize(dims[0], dims[1]);
            }
        }
    }

    private void loadScene(String sourcePath) {
        final Context ctx = getContext();
        if (!SceneEngineSupport.isSupported(ctx)) {
            notifyError(SceneLocale.tr("当前设备不支持原生场景引擎", "Native scene engine is not supported on this device"));
            return;
        }
        stopRemoteSceneSession();
        sceneStarted = false;
        aspectAdjustedOnce = false;
        pendingAspectRestart = false;
        if (sceneImageView == null) {
            sceneImageView = new ImageView(ctx);
            sceneImageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            sceneImageView.setClickable(false);
            sceneImageView.setFocusable(false);
            addView(sceneImageView, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            sceneImageView.setImageDrawable(null);
        }
        if (!sourcePath.isEmpty() && getWidth() > 0 && getHeight() > 0) {
            scheduleDeferredSceneStart();
        }
    }

    private void scheduleDeferredSceneStart() {
        mainHandler.removeCallbacks(deferredSceneStart);
        mainHandler.post(deferredSceneStart);
    }

    private void startSceneSessionIfReady() {
        if (released || !SceneConfig.TYPE_SCENE.equals(currentType)
                || currentSourcePath.isEmpty() || sceneStarted) {
            return;
        }
        final int w = getWidth();
        final int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        final int[] dims = computePreviewRenderSize(
                w, h, DevicePerformanceProfile.scenePreviewMaxDim(getContext()));
        startSceneSessionWithSize(dims[0], dims[1]);
    }

    private void startSceneSessionWithSize(int targetW, int targetH) {
        if (released || currentSourcePath.isEmpty()) {
            return;
        }
        stopRemoteSceneSession();
        if (pendingStart != null) {
            closeSharedMemory(pendingStart.sharedMemory);
            pendingStart = null;
        }
        if (sceneImageView != null) {
            sceneImageView.setImageDrawable(null);
        }
        releaseSharedMemoryBuffers();
        renderW = targetW;
        renderH = targetH;
        final int sessionId = ++activeSessionId;

        final long totalBytes = (long) targetW * (long) targetH * 4L * ScenePreviewService.SLOT_COUNT;
        SharedMemory shm = null;
        final ByteBuffer roBuf;
        try {
            shm = SharedMemory.create("mirage_align_preview", (int) totalBytes);
            roBuf = shm.mapReadOnly();
        } catch (ErrnoException | RuntimeException e) {
            closeSharedMemory(shm);
            Log.w(TAG, "SharedMemory allocation failed for scene alignment preview", e);
            notifyError(SceneLocale.tr("预览共享内存创建失败", "Failed to create shared memory for preview"));
            return;
        }
        sceneStarted = true;
        activeSharedMem = shm;
        activeReadBuf = roBuf;

        final PendingStart req = new PendingStart(
                sessionId, currentSourcePath, currentSourceId, targetW, targetH, shm);
        if (serviceMessenger != null) {
            sendStartPreview(req);
            return;
        }

        pendingStart = req;
        if (!serviceConnecting) {
            final Context appCtx = appContext();
            final Intent intent = new Intent(appCtx, ScenePreviewService.class);
            try {
                serviceConnecting = true;
                serviceBound = appCtx.bindService(
                        intent,
                        serviceConnection,
                        Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
                if (serviceBound) {
                    mainHandler.removeCallbacks(bindTimeoutTask);
                    mainHandler.postDelayed(bindTimeoutTask, BIND_TIMEOUT_MS);
                } else {
                    serviceConnecting = false;
                    pendingStart = null;
                    tearDownSceneView();
                    notifyError(SceneLocale.tr("无法启动场景实时预览服务", "Failed to start live scene preview service"));
                }
            } catch (RuntimeException e) {
                serviceConnecting = false;
                serviceBound = false;
                pendingStart = null;
                tearDownSceneView();
                notifyError(SceneLocale.tr("无法连接场景实时预览服务", "Unable to connect live scene preview service"));
            }
        } else {
            mainHandler.removeCallbacks(bindTimeoutTask);
            mainHandler.postDelayed(bindTimeoutTask, BIND_TIMEOUT_MS);
        }
    }

    private void sendStartPreview(PendingStart req) {
        final Messenger remote = serviceMessenger;
        if (released || remote == null || req.sessionId != activeSessionId) {
            return;
        }
        final Message msg = Message.obtain(null, ScenePreviewService.MSG_START_PREVIEW, req.sessionId, 0);
        msg.replyTo = replyMessenger;
        final Bundle b = new Bundle();
        b.putString(ScenePreviewService.KEY_SOURCE_PATH, req.sourcePath);
        b.putString(ScenePreviewService.KEY_SOURCE_ID, req.sourceId);
        b.putInt(ScenePreviewService.KEY_WIDTH, req.width);
        b.putInt(ScenePreviewService.KEY_HEIGHT, req.height);
        b.putParcelable(ScenePreviewService.KEY_SHARED_MEMORY, req.sharedMemory);
        msg.setData(b);
        try {
            remote.send(msg);
            if (paused) {
                remote.send(Message.obtain(null, ScenePreviewService.MSG_SET_PAUSED, req.sessionId, 1));
            }
        } catch (RemoteException e) {
            Log.w(TAG, "Failed to send MSG_START_PREVIEW", e);
            tearDownSceneView();
            notifyError(SceneLocale.tr("场景实时预览通信失败", "Live scene preview communication failed"));
        }
    }

    private boolean handleServiceMessage(Message msg) {
        if (released || msg.arg1 != activeSessionId) {
            return true;
        }
        if (msg.what == ScenePreviewService.MSG_FRAME_READY) {
            final Bundle b = msg.getData();
            final int slot = msg.arg2;
            final int w = b != null ? b.getInt(ScenePreviewService.KEY_WIDTH, 0) : 0;
            final int h = b != null ? b.getInt(ScenePreviewService.KEY_HEIGHT, 0) : 0;
            final float aspect = b != null ? b.getFloat(ScenePreviewService.KEY_ASPECT, 0.0f) : 0.0f;
            onRemoteFrameReady(msg.arg1, slot, w, h, aspect);
            return true;
        }
        if (msg.what == ScenePreviewService.MSG_PREVIEW_ERROR) {
            final Bundle b = msg.getData();
            final String reason = b != null ? b.getString(ScenePreviewService.KEY_REASON, "") : "";
            tearDownSceneView();
            notifyError(reason);
            return true;
        }
        return false;
    }

    private void onRemoteFrameReady(int sessionId, int slot, int w, int h, float aspect) {
        if (released || sessionId != activeSessionId || sceneImageView == null) {
            return;
        }
        final ByteBuffer buf = activeReadBuf;
        if (buf == null || w != renderW || h != renderH
                || slot < 0 || slot >= ScenePreviewService.SLOT_COUNT) {
            return;
        }
        final int frameBytes = w * h * 4;
        if (frameBitmap == null || frameBitmap.isRecycled()
                || frameBitmap.getWidth() != w || frameBitmap.getHeight() != h) {
            sceneImageView.setImageDrawable(null);
            if (frameBitmap != null && !frameBitmap.isRecycled()) {
                frameBitmap.recycle();
            }
            frameBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888, false);
        }

        final ByteBuffer slice = buf.duplicate();
        final int offset = slot * frameBytes;
        slice.position(offset);
        slice.limit(offset + frameBytes);
        frameBitmap.copyPixelsFromBuffer(slice);

        sceneImageView.setImageBitmap(frameBitmap);
        sceneImageView.invalidate();

        if (serviceMessenger != null) {
            try {
                serviceMessenger.send(Message.obtain(
                        null, ScenePreviewService.MSG_FRAME_ACK, sessionId, slot));
            } catch (RemoteException ignored) {
                // Ignored: remote peer or IPC endpoint disconnected.
            }
        }

        if (!firstFrameRendered) {
            firstFrameRendered = true;
            final PreviewListener cb = listener;
            if (cb != null) {
                cb.onFirstFrame();
            }
        }
        if (aspect > 0.0f) {
            publishValidAspect(aspect);
            if (!aspectAdjustedOnce
                    && renderH > 0
                    && Math.abs(aspect - ((float) renderW / (float) renderH)) > 0.15f) {
                aspectAdjustedOnce = true;
                pendingAspectRestart = true;
            }
        }
    }

    private void loadWeb(int gen, String sourcePath, String sourceId) {
        final Context ctx = getContext();
        if (!SceneEngineSupport.isWebSupported(ctx)) {
            notifyError(SceneLocale.tr("当前设备不支持 WebView", "WebView is not supported on this device"));
            return;
        }
        webPendingGen = gen;
        webPendingPath = "";
        webPendingSpecs = null;
        webPendingOverrides = null;

        final DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm != null) {
            ensureWebTextureView(ctx);
        } else {
            ensureFallbackDirectWebView(ctx);
        }

        final Context appCtx = appContext();
        try {
            PREP_EXECUTOR.execute(() -> {
                final List<ScenePropertySpec> specs = ScenePropertySpec.parseProjectFile(
                        WebWallpaperView.resolveProjectFile(sourcePath));
                final Map<String, String> overrides = ScenePropertyStore.load(
                        appCtx, ScenePropertyStore.sceneKey(sourceId, sourcePath));
                mainHandler.post(() -> {
                    if (released || gen != loadGeneration) {
                        return;
                    }
                    webPendingGen = gen;
                    webPendingPath = sourcePath;
                    webPendingSpecs = specs;
                    webPendingOverrides = overrides;
                    loadPreparedWebIntoActiveView();
                });
            });
        } catch (RuntimeException e) {
            notifyError(SceneLocale.tr("网页实时预览调度失败", "Failed to schedule live web preview"));
        }
    }

    private void ensureWebTextureView(Context ctx) {
        if (webTextureView != null) {
            return;
        }
        if (webView != null && webVirtualDisplay == null) {
            webView.release();
            removeView(webView);
            webView = null;
        }
        webTextureView = new TextureView(ctx);
        webTextureView.setClickable(false);
        webTextureView.setFocusable(false);
        webTextureView.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        webTextureView.setOpaque(true);
        webTextureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                if (released || !SceneConfig.TYPE_WEB.equals(currentType) || st == null) {
                    return;
                }
                createVirtualWebHost(st, w, h);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                if (released || webVirtualDisplay == null || st == null || w <= 0 || h <= 0) {
                    return;
                }
                final int[] next = computeWebPreviewVirtualSize(w, h);
                if (Math.abs(next[0] - webVirtualW) >= 8 || Math.abs(next[1] - webVirtualH) >= 8) {
                    webVirtualW = next[0];
                    webVirtualH = next[1];
                    st.setDefaultBufferSize(next[0], next[1]);
                    try {
                        webVirtualDisplay.resize(next[0], next[1], DisplayMetrics.DENSITY_MEDIUM);
                    } catch (RuntimeException ignored) {
                        // Ignored: optional platform or media state transition failed.
                    }
                }
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                releaseVirtualWebHost();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
        addView(webTextureView, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void createVirtualWebHost(SurfaceTexture st, int viewW, int viewH) {
        releaseVirtualWebHost();
        final Context ctx = getContext();
        final DisplayManager dm = ctx != null
                ? (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE)
                : null;
        if (dm == null) {
            fallbackFromTextureToDirectWebView();
            return;
        }
        final int[] dims = computeWebPreviewVirtualSize(viewW, viewH);
        st.setDefaultBufferSize(dims[0], dims[1]);
        try {
            webSurface = new Surface(st);
            final VirtualDisplay vd = dm.createVirtualDisplay(
                    "MirageWebPreview",
                    dims[0],
                    dims[1],
                    DisplayMetrics.DENSITY_MEDIUM,
                    webSurface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
            if (vd == null || vd.getDisplay() == null) {
                if (vd != null) {
                    try {
                        vd.setSurface(null);
                    } catch (RuntimeException ignored) {
                        // Ignored: optional platform or media state transition failed.
                    }
                    try {
                        vd.release();
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
                fallbackFromTextureToDirectWebView();
                return;
            }
            webVirtualDisplay = vd;
            webVirtualW = dims[0];
            webVirtualH = dims[1];

            final Context displayCtx = ctx.createDisplayContext(vd.getDisplay());
            final Presentation pres = new Presentation(
                    displayCtx != null ? displayCtx : ctx,
                    vd.getDisplay(),
                    android.R.style.Theme_Black_NoTitleBar_Fullscreen);
            final Window win = pres.getWindow();
            if (win != null) {
                win.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            }
            webPresentation = pres;

            final WebWallpaperView wv = new WebWallpaperView(pres.getContext());
            wv.setClickable(false);
            wv.setFocusable(false);
            webView = wv;
            pres.setContentView(wv);
            pres.show();
            loadPreparedWebIntoActiveView();
        } catch (RuntimeException e) {
            Log.w(TAG, "Web preview VirtualDisplay unavailable, falling back to direct WebView", e);
            fallbackFromTextureToDirectWebView();
        }
    }

    private void fallbackFromTextureToDirectWebView() {
        releaseVirtualWebHost();
        if (webTextureView != null) {
            webTextureView.setSurfaceTextureListener(null);
            removeView(webTextureView);
            webTextureView = null;
        }
        if (!released && SceneConfig.TYPE_WEB.equals(currentType) && getContext() != null) {
            ensureFallbackDirectWebView(getContext());
            loadPreparedWebIntoActiveView();
        }
    }

    private void ensureFallbackDirectWebView(Context ctx) {
        if (webView != null) {
            return;
        }
        webView = new WebWallpaperView(ctx);
        webView.setClickable(false);
        webView.setFocusable(false);
        addView(webView, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void loadPreparedWebIntoActiveView() {
        if (released || webView == null || webPendingGen != loadGeneration || webPendingPath.isEmpty()) {
            return;
        }
        final int gen = webPendingGen;
        webView.setErrorListener(reason -> mainHandler.post(() -> {
            if (!released && gen == loadGeneration) {
                notifyError(reason != null
                        ? reason
                        : SceneLocale.tr("网页实时预览加载失败", "Failed to load live web preview"));
            }
        }));
        webView.setPageFinishedListener(() -> mainHandler.post(() -> {
            if (released || gen != loadGeneration || webView == null) {
                return;
            }
            if (!firstFrameRendered) {
                firstFrameRendered = true;
                final PreviewListener cb = listener;
                if (cb != null) {
                    cb.onFirstFrame();
                }
            }
            webView.triggerInvalidate();
            reportWebAspectIfValid();
            mainHandler.removeCallbacks(webAspectProbeTask);
            mainHandler.postDelayed(webAspectProbeTask, 300L);
            mainHandler.postDelayed(webAspectProbeTask, 900L);
        }));
        webView.setPaused(paused);
        final float renderScale = webVirtualDisplay != null ? SceneConfig.MAX_SCALE : WEB_RENDER_SCALE;
        webView.load(
                webPendingPath,
                PREVIEW_FPS,
                true,
                0.0f,
                SceneConfig.FILL_ASPECT_FIT,
                renderScale,
                webPendingSpecs,
                webPendingOverrides);
    }

    private void reportWebAspectIfValid() {
        if (released || webView == null) {
            return;
        }
        publishValidAspect(webView.getContentAspect());
    }

    private void publishValidAspect(float aspect) {
        if (!Float.isFinite(aspect) || aspect < 0.05f || aspect > 20.0f) {
            return;
        }
        if (Math.abs(aspect - lastReportedAspect) <= 0.02f) {
            return;
        }
        lastReportedAspect = aspect;
        final PreviewListener cb = listener;
        if (cb != null) {
            cb.onContentAspect(aspect);
        }
    }

    private void notifyError(String reason) {
        final PreviewListener cb = listener;
        if (cb != null && !released) {
            cb.onPreviewError(reason != null && !reason.isEmpty()
                    ? reason
                    : SceneLocale.tr("实时预览不可用", "Live preview unavailable"));
        }
    }

    private void stopRemoteSceneSession() {
        final int sessionId = activeSessionId;
        activeSessionId++;
        if (serviceMessenger != null && sessionId > 0) {
            try {
                serviceMessenger.send(Message.obtain(
                        null, ScenePreviewService.MSG_STOP_PREVIEW, sessionId, 0));
            } catch (RemoteException ignored) {
                // Ignored: remote peer or IPC endpoint disconnected.
            }
        }
    }

    private void tearDownSceneView() {
        mainHandler.removeCallbacks(deferredSceneStart);
        mainHandler.removeCallbacks(bindTimeoutTask);
        sceneStarted = false;
        pendingAspectRestart = false;
        stopRemoteSceneSession();
        if (pendingStart != null) {
            closeSharedMemory(pendingStart.sharedMemory);
            pendingStart = null;
        }
        unbindPreviewService();
        if (sceneImageView != null) {
            sceneImageView.setImageDrawable(null);
            removeView(sceneImageView);
            sceneImageView = null;
        }
        if (frameBitmap != null) {
            if (!frameBitmap.isRecycled()) {
                frameBitmap.recycle();
            }
            frameBitmap = null;
        }
        releaseSharedMemoryBuffers();
        renderW = 0;
        renderH = 0;
    }

    private void unbindPreviewService() {
        serviceConnecting = false;
        serviceMessenger = null;
        if (serviceBound) {
            serviceBound = false;
            try {
                appContext().unbindService(serviceConnection);
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    private void releaseSharedMemoryBuffers() {
        if (activeReadBuf != null) {
            try {
                SharedMemory.unmap(activeReadBuf);
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            activeReadBuf = null;
        }
        if (activeSharedMem != null) {
            closeSharedMemory(activeSharedMem);
            activeSharedMem = null;
        }
    }

    private static void closeSharedMemory(SharedMemory shm) {
        if (shm != null) {
            try {
                shm.close();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    private void releaseVirtualWebHost() {
        final boolean directChild = webView != null && webView.getParent() == this;
        if (webView != null) {
            webView.release();
            if (directChild) {
                removeView(webView);
            }
            webView = null;
        }
        if (webPresentation != null) {
            try {
                webPresentation.dismiss();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            webPresentation = null;
        }
        if (webVirtualDisplay != null) {
            try {
                webVirtualDisplay.setSurface(null);
            } catch (RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
            try {
                webVirtualDisplay.release();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            webVirtualDisplay = null;
        }
        if (webSurface != null) {
            try {
                webSurface.release();
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            webSurface = null;
        }
        webVirtualW = 0;
        webVirtualH = 0;
    }

    private void tearDownWebView() {
        webPendingGen = 0;
        webPendingPath = "";
        webPendingSpecs = null;
        webPendingOverrides = null;
        releaseVirtualWebHost();
        if (webTextureView != null) {
            webTextureView.setSurfaceTextureListener(null);
            removeView(webTextureView);
            webTextureView = null;
        }
    }

    private void loadVideo(int gen, String sourcePath, long offset, long length) {
        tearDownVideoView();
        final TextureView tv = new TextureView(getContext());
        tv.setClickable(false);
        tv.setFocusable(false);
        tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                if (released || gen != loadGeneration || tv != videoTextureView) {
                    return;
                }
                startVideoPlayer(gen, surface, sourcePath, offset, length);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                // Container already matches video aspect ratio.
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                if (tv == videoTextureView) {
                    releaseVideoPlayerOnly();
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {
                if (!released && gen == loadGeneration && !firstFrameRendered) {
                    firstFrameRendered = true;
                    if (listener != null) {
                        listener.onFirstFrame();
                    }
                }
            }
        });
        videoTextureView = tv;
        addView(tv, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (tv.isAvailable() && tv.getSurfaceTexture() != null) {
            startVideoPlayer(gen, tv.getSurfaceTexture(), sourcePath, offset, length);
        }
    }

    private void startVideoPlayer(
            int gen, SurfaceTexture surfaceTexture, String sourcePath, long offset, long length) {
        releaseVideoPlayerOnly();
        if (released || gen != loadGeneration) {
            return;
        }
        final Surface surface = new Surface(surfaceTexture);
        videoSurface = surface;
        if (VideoBakeProbe.requiresSoftwareVideoDecode(sourcePath, offset, length)) {
            final SeamlessVideoLooper[] holder = new SeamlessVideoLooper[1];
            final SeamlessVideoLooper looper = new SeamlessVideoLooper(
                    sourcePath,
                    offset,
                    length,
                    surface,
                    paused,
                    new SeamlessVideoLooper.Listener() {
                        @Override
                        public void onVideoSize(int vw, int vh, boolean hasAudioTrack) {
                            mainHandler.post(() -> {
                                if (released || gen != loadGeneration || videoSwLooper != holder[0]) {
                                    return;
                                }
                                if (vw > 0 && vh > 0) {
                                    final float aspect = (float) vw / (float) vh;
                                    if (Float.isFinite(aspect) && aspect >= 0.05f && aspect <= 20.0f) {
                                        lastReportedAspect = aspect;
                                        if (listener != null) {
                                            listener.onContentAspect(aspect);
                                        }
                                    }
                                }
                            });
                        }

                        @Override
                        public void onFirstFrame() {
                            mainHandler.post(() -> {
                                if (!released && gen == loadGeneration
                                        && videoSwLooper == holder[0] && !firstFrameRendered) {
                                    firstFrameRendered = true;
                                    if (listener != null) {
                                        listener.onFirstFrame();
                                    }
                                }
                            });
                        }

                        @Override
                        public void onFallbackToMediaPlayer(String reason) {
                            mainHandler.post(() -> {
                                if (!released && gen == loadGeneration && videoSwLooper == holder[0]) {
                                    Log.w(TAG, "Software video preview failed: " + reason);
                                    tearDownVideoView();
                                    notifyError(SceneLocale.tr(
                                            "无法加载视频实时预览", "Unable to load live video preview"));
                                }
                            });
                        }
                    });
            holder[0] = looper;
            videoSwLooper = looper;
            looper.setMaxFps(DevicePerformanceProfile.scenePreviewFps(getContext()));
            looper.start();
            return;
        }
        final MediaPlayer mp = new MediaPlayer();
        videoPlayer = mp;
        videoPrepared = false;
        try {
            try (FileInputStream in = new FileInputStream(sourcePath)) {
                if (length > 0L) {
                    mp.setDataSource(in.getFD(), offset, length);
                } else if (offset > 0L) {
                    final long remaining = in.getChannel().size() - offset;
                    if (remaining <= 0L) {
                        throw new IOException("Video source offset out of range");
                    }
                    mp.setDataSource(in.getFD(), offset, remaining);
                } else {
                    mp.setDataSource(in.getFD());
                }
            }
            mp.setSurface(surface);
            mp.setVolume(0f, 0f);
            mp.setLooping(true);
            mp.setOnVideoSizeChangedListener((player, vw, vh) -> {
                if (released || gen != loadGeneration || player != videoPlayer) {
                    return;
                }
                if (vw > 0 && vh > 0) {
                    final float aspect = (float) vw / (float) vh;
                    if (Float.isFinite(aspect) && aspect >= 0.05f && aspect <= 20.0f) {
                        lastReportedAspect = aspect;
                        if (listener != null) {
                            listener.onContentAspect(aspect);
                        }
                    }
                }
            });
            mp.setOnInfoListener((player, what, extra) -> {
                if (!released && gen == loadGeneration && player == videoPlayer
                        && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START
                        && !firstFrameRendered) {
                    firstFrameRendered = true;
                    if (listener != null) {
                        listener.onFirstFrame();
                    }
                }
                return false;
            });
            mp.setOnPreparedListener(player -> {
                if (released || gen != loadGeneration || player != videoPlayer) {
                    return;
                }
                videoPrepared = true;
                if (!paused) {
                    try {
                        player.start();
                    } catch (IllegalStateException ignored) {
                        // Ignored: player released concurrently.
                    }
                }
            });
            mp.setOnErrorListener((player, what, extra) -> {
                if (!released && gen == loadGeneration && player == videoPlayer) {
                    Log.w(TAG, "Video preview player error (" + what + ", " + extra + ")");
                    tearDownVideoView();
                    notifyError(SceneLocale.tr("无法加载视频实时预览", "Unable to load live video preview"));
                }
                return true;
            });
            mp.prepareAsync();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Failed to start video preview: " + e.getMessage());
            tearDownVideoView();
            notifyError(SceneLocale.tr("无法加载视频实时预览", "Unable to load live video preview"));
        }
    }

    private void releaseVideoPlayerOnly() {
        videoPrepared = false;
        final MediaPlayer oldPlayer = videoPlayer;
        final SeamlessVideoLooper oldLooper = videoSwLooper;
        final Surface oldSurface = videoSurface;
        videoPlayer = null;
        videoSwLooper = null;
        videoSurface = null;
        if (oldPlayer != null) {
            try {
                oldPlayer.setOnPreparedListener(null);
                oldPlayer.setOnErrorListener(null);
                oldPlayer.setOnInfoListener(null);
                oldPlayer.setOnVideoSizeChangedListener(null);
            } catch (RuntimeException ignored) {
                // Best-effort listener clear on UI thread.
            }
        }
        if (oldPlayer != null || oldLooper != null || oldSurface != null) {
            PREP_EXECUTOR.execute(() -> {
                boolean surfaceSafe = true;
                if (oldLooper != null) {
                    surfaceSafe = oldLooper.stopAndRelease();
                }
                if (oldPlayer != null) {
                    try {
                        oldPlayer.setSurface(null);
                    } catch (RuntimeException ignored) {
                        // Best-effort cleanup.
                    }
                    try {
                        oldPlayer.release();
                    } catch (RuntimeException ignored) {
                        // Best-effort cleanup.
                    }
                }
                if (surfaceSafe && oldSurface != null) {
                    try {
                        oldSurface.release();
                    } catch (RuntimeException ignored) {
                        // Best-effort cleanup.
                    }
                }
            });
        }
    }

    private void tearDownVideoView() {
        releaseVideoPlayerOnly();
        if (videoTextureView != null) {
            videoTextureView.setSurfaceTextureListener(null);
            removeView(videoTextureView);
            videoTextureView = null;
        }
    }

    private Context appContext() {
        final Context ctx = getContext();
        final Context app = ctx != null ? ctx.getApplicationContext() : null;
        return app != null ? app : ctx;
    }
}
