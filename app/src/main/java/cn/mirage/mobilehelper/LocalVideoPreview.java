package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import android.content.res.AssetFileDescriptor;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.Gravity;
import android.view.TextureView;
import android.widget.FrameLayout;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** A muted, disposable video tile. The image behind it remains the fallback poster. */
final class LocalVideoPreview implements TextureView.SurfaceTextureListener {
    private static final ExecutorService OPENER =
            MirageExecutors.fixedDaemonExecutor(2, "video-preview-open");
    private static final ThreadPoolExecutor RELEASER = createReleaserPool();

    private static ThreadPoolExecutor createReleaserPool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                3, 3, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                MirageExecutors.daemonThreadFactory("video-preview-release"));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static void releaseAsync(MediaPlayer mp, Surface surface, SurfaceTexture texture) {
        if (mp == null && surface == null && texture == null) {
            return;
        }
        Runnable task = () -> {
            // Release MediaPlayer FIRST so the native producer disconnects cleanly before
            // the Surface/SurfaceTexture BufferQueue is abandoned.
            if (mp != null) {
                try {
                    mp.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (surface != null) {
                try {
                    surface.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (texture != null) {
                try {
                    texture.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        };
        try {
            RELEASER.execute(task);
        } catch (RejectedExecutionException rejected) {
            Thread fallback = new Thread(task, "video-preview-release-fallback");
            fallback.setDaemon(true);
            fallback.start();
        }
    }
    interface RenderingListener {
        void onRenderingChanged(boolean rendering);
    }

    private final FrameLayout tile;
    private final WorkshopTasks.Downloaded item;
    private final Uri uri;
    private final boolean crop;
    private final Runnable onUnavailable;
    private final RenderingListener renderingListener;
    private PendingOpen pendingOpen;
    private TextureView view;
    private MediaPlayer player;
    private boolean failed, prepared, playWhenReady, renderingReady, rendering;
    private int videoWidth, videoHeight;
    private boolean hasViewport;
    private int vpLeft, vpTop, vpRight, vpBottom;
    private PreviewTransform.VideoTransform lastAppliedTransform;
    private final android.view.View.OnLayoutChangeListener layoutListener =
            (v, l, t, r, b, ol, ot, or, ob) -> applyTransform();

    LocalVideoPreview(FrameLayout tile, WorkshopTasks.Downloaded item) {
        this(tile, item, true, null);
    }

    LocalVideoPreview(FrameLayout tile, WorkshopTasks.Downloaded item, boolean crop) {
        this(tile, item, crop, null);
    }

    LocalVideoPreview(FrameLayout tile, WorkshopTasks.Downloaded item, boolean crop,
                      RenderingListener renderingListener) {
        this.tile = tile;
        this.item = item;
        this.crop = crop;
        this.renderingListener = renderingListener;
        uri = null;
        onUnavailable = null;
    }

    LocalVideoPreview(FrameLayout tile, Uri uri, Runnable onUnavailable) {
        this(tile, uri, onUnavailable, null);
    }

    LocalVideoPreview(FrameLayout tile, Uri uri, Runnable onUnavailable,
                      RenderingListener renderingListener) {
        this.tile = tile;
        this.uri = uri;
        this.onUnavailable = onUnavailable;
        this.renderingListener = renderingListener;
        crop = false;
        item = null;
    }

    boolean available() {
        return !failed
                && (uri != null || item.videoFile != null || item.packageInfo != null
                && item.packageInfo.videoLength > 0);
    }

    void setViewport(int left, int top, int right, int bottom) {
        if (hasViewport && vpLeft == left && vpTop == top && vpRight == right && vpBottom == bottom) {
            return;
        }
        hasViewport = true;
        vpLeft = left;
        vpTop = top;
        vpRight = right;
        vpBottom = bottom;
        applyTransform();
    }

    void show() {
        if (!available() || playWhenReady) {
            return;
        }
        playWhenReady = true;
        if (view != null) {
            if (prepared && player != null) {
                try { player.start(); }
                catch (IllegalStateException error) { fail(); }
            }
            return;
        }
        renderingReady = false;
        lastAppliedTransform = null;
        setRendering(false);
        view = new TextureView(tile.getContext());
        if (!crop) {
            view.setOpaque(false);
        }
        view.setAlpha(0f);
        view.setClickable(false);
        view.setFocusable(false);
        view.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.addOnLayoutChangeListener(layoutListener);
        view.setSurfaceTextureListener(this);
        tile.addView(view, 1, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER));
    }

    void pause() {
        if (!playWhenReady) {
            return;
        }
        playWhenReady = false;
        if (prepared && player != null) {
            try { player.pause(); }
            catch (IllegalStateException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    void hide() {
        playWhenReady = false;
        renderingReady = false;
        lastAppliedTransform = null;
        setRendering(false);
        if (view != null) {
            TextureView old = view;
            view = null;
            old.removeOnLayoutChangeListener(layoutListener);
            // Removing the TextureView triggers onSurfaceTextureDestroyed synchronously if attached,
            // allowing releaseWithTexture(texture) to keep SurfaceTexture alive until mp.release() completes.
            tile.removeView(old);
        }
        releaseWithTexture(null);
    }

    private static final class PendingOpen {
        final CancellationSignal signal = new CancellationSignal();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final Object lock = new Object();
        boolean attaching;
        boolean releaseWhenDone;
        MediaPlayer player;
        Surface surface;
        SurfaceTexture deferredTexture;

        PendingOpen(Surface surface) { this.surface = surface; }

        boolean cancel(SurfaceTexture destroyedTexture) {
            cancelled.set(true);
            signal.cancel();
            MediaPlayer toRelease = null;
            Surface surfaceToRelease = null;
            SurfaceTexture textureToRelease = null;
            synchronized (lock) {
                if (attaching) {
                    releaseWhenDone = true;
                    if (destroyedTexture != null) {
                        deferredTexture = destroyedTexture;
                    }
                    return destroyedTexture != null;
                } else {
                    toRelease = player;
                    player = null;
                    surfaceToRelease = surface;
                    surface = null;
                    textureToRelease = destroyedTexture != null ? destroyedTexture : deferredTexture;
                    deferredTexture = null;
                }
            }
            releaseAsync(toRelease, surfaceToRelease, textureToRelease);
            return destroyedTexture != null;
        }
    }

    private boolean releaseWithTexture(SurfaceTexture destroyedTexture) {
        boolean ownsTexture = false;
        if (pendingOpen != null) {
            ownsTexture = pendingOpen.cancel(destroyedTexture);
            pendingOpen = null;
        }
        MediaPlayer old = player;
        player = null;
        prepared = false;
        if (old != null) {
            SurfaceTexture tex = ownsTexture ? null : destroyedTexture;
            if (tex != null) {
                ownsTexture = true;
            }
            releaseAsync(old, null, tex);
        }
        return ownsTexture;
    }

    void close() {
        hide();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        releaseWithTexture(null);
        if (view == null || !playWhenReady) {
            return;
        }
        final Uri targetUri = this.uri;
        if (targetUri != null) {
            final var resolver = tile.getContext().getApplicationContext().getContentResolver();
            // Capture only local variables so the static OPENER pool never retains LocalVideoPreview/Activity.
            openAsync(texture, (opening, signal) -> {
                try (AssetFileDescriptor opened = resolver.openAssetFileDescriptor(targetUri, "r", signal)) {
                    if (opened == null) {
                        throw new IOException("Unavailable");
                    }
                    if (opened.getDeclaredLength() < 0) {
                        opening.setDataSource(opened.getFileDescriptor());
                    } else {
                        opening.setDataSource(
                                opened.getFileDescriptor(), opened.getStartOffset(), opened.getDeclaredLength());
                    }
                }
            });
            return;
        }
        final File local = item.videoFile;
        final File pkgFile = item.packageFile;
        final var pkg = item.packageInfo;
        if (local == null && (pkg == null || pkg.videoLength == 0 || pkgFile == null)) {
            return;
        }
        openAsync(texture, (opening, signal) -> {
            final long localLen = local != null && local.isFile() ? local.length() : 0L;
            final boolean extracted = localLen > 0L;
            if (!extracted && (pkg == null || pkg.videoLength <= 0L || pkgFile == null)) {
                throw new IOException("Unavailable");
            }
            final File sourceFile = extracted ? local : pkgFile;
            final long offset = extracted ? 0L : pkg.videoOffset;
            final long length = extracted ? localLen : pkg.videoLength;
            try (FileInputStream source = new FileInputStream(sourceFile)) {
                opening.setDataSource(source.getFD(), offset, length);
            }
        });
    }

    private void openAsync(SurfaceTexture texture, DataSource source) {
        PendingOpen attempt = new PendingOpen(new Surface(texture));
        pendingOpen = attempt;
        WeakReference<LocalVideoPreview> ownerRef = new WeakReference<>(this);
        OPENER.execute(() -> {
            if (attempt.cancelled.get() || ownerRef.get() == null) {
                attempt.cancel(null);
                return;
            }
            MediaPlayer opening = new MediaPlayer();
            synchronized (attempt.lock) {
                if (attempt.cancelled.get() || attempt.releaseWhenDone) {
                    Surface surfaceToRelease = attempt.surface;
                    attempt.surface = null;
                    SurfaceTexture textureToRelease = attempt.deferredTexture;
                    attempt.deferredTexture = null;
                    releaseAsync(opening, surfaceToRelease, textureToRelease);
                    return;
                }
                attempt.player = opening;
                attempt.attaching = true;
            }
            boolean attached = false;
            try {
                source.attach(opening, attempt.signal);
                if (!attempt.cancelled.get() && attempt.surface != null) {
                    opening.setSurface(attempt.surface);
                    attached = true;
                }
            } catch (IOException | RuntimeException ignored) {
                attached = false;
            }
            boolean shouldRelease;
            Surface surfaceToRelease;
            SurfaceTexture textureToRelease;
            synchronized (attempt.lock) {
                attempt.attaching = false;
                surfaceToRelease = attempt.surface;
                attempt.surface = null;
                shouldRelease = !attached || attempt.cancelled.get() || attempt.releaseWhenDone
                        || ownerRef.get() == null;
                if (shouldRelease) {
                    attempt.player = null;
                    textureToRelease = attempt.deferredTexture;
                    attempt.deferredTexture = null;
                } else {
                    textureToRelease = null;
                }
            }
            if (shouldRelease) {
                try {
                    opening.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
                if (surfaceToRelease != null) {
                    try {
                        surfaceToRelease.release();
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
                if (textureToRelease != null) {
                    try {
                        textureToRelease.release();
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
                if (!attached && !attempt.cancelled.get()) {
                    MAIN.post(() -> {
                        LocalVideoPreview owner = ownerRef.get();
                        if (owner != null && owner.pendingOpen == attempt && !attempt.cancelled.get()) {
                            owner.pendingOpen = null;
                            owner.fail();
                        }
                    });
                }
                return;
            }
            if (surfaceToRelease != null) {
                try {
                    surfaceToRelease.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            MAIN.post(() -> {
                LocalVideoPreview owner = ownerRef.get();
                if (owner != null) {
                    owner.prepare(attempt, opening);
                } else {
                    attempt.cancel(null);
                }
            });
        });
    }

    private interface DataSource { void attach(MediaPlayer player, CancellationSignal signal) throws IOException; }

    private void prepare(PendingOpen attempt, MediaPlayer opening) {
        if (pendingOpen != attempt || attempt.cancelled.get()) {
            return;
        }
        synchronized (attempt.lock) {
            if (attempt.cancelled.get()) {
                return;
            }
            attempt.player = null;
        }
        pendingOpen = null;
        player = opening;
        try {
            opening.setOnPreparedListener(ready -> {
                if (player != ready) {
                    return;
                }
                ready.setVolume(0f, 0f);
                ready.setLooping(true);
                prepared = true;
                updateVideoSize(ready.getVideoWidth(), ready.getVideoHeight());
                if (playWhenReady) {
                    try { ready.start(); }
                    catch (IllegalStateException error) { fail(); }
                }
            });
            opening.setOnVideoSizeChangedListener((ready, w, h) -> {
                if (player == ready) {
                    updateVideoSize(w, h);
                }
            });
            opening.setOnInfoListener((ready, what, extra) -> {
                if (player == ready && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    onFrameRendered();
                    return true;
                }
                return false;
            });
            opening.setOnErrorListener((broken, what, extra) -> {
                if (player == broken) {
                    fail();
                }
                return true;
            });
            opening.prepareAsync();
        } catch (Exception error) {
            fail();
        }
    }

    private void fail() {
        failed = true;
        playWhenReady = false;
        renderingReady = false;
        lastAppliedTransform = null;
        setRendering(false);
        // Defer removal when attached so onSurfaceTextureDestroyed releases SurfaceTexture after mp.release().
        if (view != null && view.isAttachedToWindow()) {
            view.setAlpha(0f);
            view.post(this::hide);
        } else {
            hide();
        }
        if (onUnavailable != null) {
            onUnavailable.run();
        }
    }

    private void updateVideoSize(int w, int h) {
        if (w <= 0 || h <= 0) {
            return;
        }
        videoWidth = w;
        videoHeight = h;
        applyTransform();
    }

    private void onFrameRendered() {
        renderingReady = true;
        if (applyTransform() && view != null) {
            view.setAlpha(1f);
            setRendering(true);
        }
    }

    private void setRendering(boolean active) {
        if (rendering == active) {
            return;
        }
        rendering = active;
        if (renderingListener != null) {
            renderingListener.onRenderingChanged(active);
        }
    }

    private boolean applyTransform() {
        if (view == null || videoWidth <= 0 || videoHeight <= 0) {
            return false;
        }
        int viewW = view.getWidth();
        int viewH = view.getHeight();
        if (viewW <= 0 || viewH <= 0) {
            return false;
        }
        int left = hasViewport ? vpLeft - view.getLeft() : 0;
        int top = hasViewport ? vpTop - view.getTop() : 0;
        int right = hasViewport ? vpRight - view.getLeft() : viewW;
        int bottom = hasViewport ? vpBottom - view.getTop() : viewH;
        PreviewTransform.VideoTransform next = PreviewTransform.fitVideo(
                viewW, viewH, videoWidth, videoHeight, crop, left, top, right, bottom);
        if (next == null) {
            return false;
        }
        if (!next.equals(lastAppliedTransform)) {
            lastAppliedTransform = next;
            Matrix matrix = new Matrix();
            matrix.setScale(next.scaleX(), next.scaleY());
            matrix.postTranslate(next.tx(), next.ty());
            view.setTransform(matrix);
            view.invalidate();
        }
        if (renderingReady && !rendering) {
            view.setAlpha(1f);
            setRendering(true);
        }
        return true;
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        if (prepared && player != null) {
            try {
                updateVideoSize(player.getVideoWidth(), player.getVideoHeight());
            } catch (IllegalStateException ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
        }
        applyTransform();
    }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        renderingReady = false;
        lastAppliedTransform = null;
        setRendering(false);
        return !releaseWithTexture(texture);
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {
        if (prepared && playWhenReady && !renderingReady && videoWidth > 0 && videoHeight > 0) {
            onFrameRendered();
        }
    }
}
