package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import cn.mirage.scene.SeamlessVideoLooper;
import cn.mirage.scene.VideoBakeProbe;
import cn.mirage.scene.VideoWallpaperLauncher;
import cn.mirage.steam.SteamCore;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class WallpaperVideoActivity extends AppCompatActivity
        implements SurfaceHolder.Callback, VideoPlayerHost {
    private static final float[] SPEEDS = {0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f};
    private static final long CONTROLS_AUTO_HIDE_MS = 3_000L;
    private static final ExecutorService MEDIA_IO =
            MirageExecutors.fixedDaemonExecutor(2, "wallpaper-video-io");
    private static final ThreadPoolExecutor MEDIA_RELEASER = createReleaserPool();

    private static ThreadPoolExecutor createReleaserPool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                3, 3, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(64),
                MirageExecutors.daemonThreadFactory("wallpaper-video-release"),
                (task, executor) -> {
                    Thread fallback = new Thread(task, "wallpaper-video-release-overflow");
                    fallback.setDaemon(true);
                    fallback.start();
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static final class OpenAttempt {
        final MediaPlayer player;
        MediaDataSource streamSource;
        String swVideoPath;
        long swVideoOffset;
        long swVideoLength;
        boolean attaching;
        boolean cancelled;
        boolean released;
        boolean sourceClosed;

        OpenAttempt(MediaPlayer player) {
            this.player = player;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object openLock = new Object();
    private final DownloadedWallpaperActions.ApplyPreviewFlow applyPreview =
            new DownloadedWallpaperActions.ApplyPreviewFlow(this, MEDIA_IO, null);
    private AccessibilityManager accessibilityManager;
    private boolean touchExplorationListenerRegistered;
    private final AccessibilityManager.TouchExplorationStateChangeListener touchExplorationListener = enabled -> {
        if (enabled) {
            cancelAutoHide();
            setControlsVisible(true);
        } else {
            scheduleAutoHide();
        }
    };
    private MediaPlayer player;
    private SeamlessVideoLooper swVideoLooper;
    private OpenAttempt activeAttempt;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private SurfaceView surface;
    private FrameLayout viewport;
    private LinearLayout root;
    private MiuixVideoControls controls;
    private MiuixVideoStatus status;
    private MiuixVideoHeader header;
    private MiuixDialog speedDialog;
    private volatile boolean started;
    private boolean prepared, scrubbing, seeking, ended, muted, loop, landscape;
    private boolean canSetAsWallpaper, speedDialogOpen;
    private boolean playWhenReady = true;
    private int position, duration, videoWidth, videoHeight;
    private float rate = 1f;
    private String id;
    private String currentTitle = "";
    private boolean safeIsPlaying() {
        MediaPlayer mp = player;
        if (!prepared || mp == null) {
            return false;
        }
        try { return mp.isPlaying(); }
        catch (IllegalStateException ignored) { return false; }
    }

    private int safeCurrentPosition() {
        MediaPlayer mp = player;
        if (!prepared || mp == null) {
            return position;
        }
        try { return mp.getCurrentPosition(); }
        catch (IllegalStateException ignored) { return position; }
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!started || !prepared || !playWhenReady || !controls.isShown()) {
                return;
            }
            if (!scrubbing && !seeking && !ended) {
                updateTime(safeCurrentPosition());
            }
            main.postDelayed(this, 200);
        }
    };
    private final Runnable seekTimeout = () -> {
        if (seeking && player != null && started) {
            seeking = false;
            if (!scrubbing) {
                updateTime(safeCurrentPosition());
            }
        }
    };
    private final Runnable autoHideControls = () -> {
        if (shouldAutoHideControls()) {
            setControlsVisible(false);
        }
    };

    private boolean isTouchExplorationEnabled() {
        return accessibilityManager != null && accessibilityManager.isTouchExplorationEnabled();
    }

    private boolean shouldAutoHideControls() {
        return started
                && prepared
                && safeIsPlaying()
                && !scrubbing
                && !speedDialogOpen
                && !isTouchExplorationEnabled()
                && controls != null
                && controls.getVisibility() == View.VISIBLE;
    }

    private void cancelAutoHide() {
        main.removeCallbacks(autoHideControls);
    }

    private void scheduleAutoHide() {
        cancelAutoHide();
        if (shouldAutoHideControls()) {
            main.postDelayed(autoHideControls, CONTROLS_AUTO_HIDE_MS);
        }
    }

    private void setControlsVisible(boolean visible) {
        if (controls == null) {
            return;
        }
        controls.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (header != null) {
            header.setVisibility(!landscape || visible ? View.VISIBLE : View.GONE);
        }
        if (visible) {
            if (prepared && !seeking) {
                updateTime(safeCurrentPosition());
            }
            scheduleAutoHide();
        } else {
            cancelAutoHide();
        }
        refreshTicker();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        id = getIntent().getStringExtra("id");
        if (!WorkshopTasks.isLocalId(id)) {
            try { SteamCore.parseId(id); }
            catch (IllegalArgumentException error) { finish(); return; }
        }
        if (state != null) {
            position = state.getInt("position");
            playWhenReady = state.getBoolean("playing");
            muted = state.getBoolean("muted");
            loop = state.getBoolean("loop");
            landscape = state.getBoolean("landscape");
            rate = state.getFloat("rate", 1f);
        }
        audio = getSystemService(AudioManager.class);
        accessibilityManager = getSystemService(AccessibilityManager.class);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build();
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(
                        change -> {
                            if (change < 0 && safeIsPlaying()) {
                                pauseVideo();
                            }
                        },
                        main)
                .build();
        applyEdgeToEdge();
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        String title = getIntent().getStringExtra("title");
        currentTitle = title == null ? AppLocale.tr("视频壁纸", "Video Wallpaper") : title;
        header = new MiuixVideoHeader(this, this, currentTitle);
        root.addView(header, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        viewport = new FrameLayout(this);
        viewport.setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(this);
        viewport.addView(surface, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER));
        viewport.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitVideo(r - l, b - t));
        surface.getHolder().addCallback(this);
        status = new MiuixVideoStatus(this);
        viewport.addView(status, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER));
        viewport.setOnClickListener(view -> {
            if (!prepared) {
                return;
            }
            setControlsVisible(controls.getVisibility() != View.VISIBLE);
        });
        root.addView(viewport, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        controls = new MiuixVideoControls(this, this);
        viewport.addView(controls, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));
        updateButtons();
        setContentView(root);
        getOnBackPressedDispatcher().addCallback(this, backCallback);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.displayCutout()
                    | (landscape ? 0 : WindowInsetsCompat.Type.systemBars()));
            view.setPadding(bars.left, 0, bars.right, bars.bottom);
            header.setPadding(0, bars.top, 0, 0);
            return insets;
        });
        updateFullscreen();
    }

    @Override
    public void setFullscreen(boolean fullscreen) {
        if (landscape == fullscreen) {
            return;
        }
        landscape = fullscreen;
        updateFullscreen();
        if (fullscreen) {
            if (!WindowLayout.isTabletDevice(this)) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            }
        } else if (getRequestedOrientation() != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        }
    }

    private void updateFullscreen() {
        header.setFullscreen(landscape);
        ViewGroup headerParent = landscape ? viewport : root;
        if (header.getParent() != headerParent) {
            if (header.getParent() instanceof ViewGroup previous) {
                previous.removeView(header);
            }
            if (landscape) {
                viewport.addView(
                        header, new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP | Gravity.START));
            } else {
                root.addView(header, 0, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            }
        }
        root.setBackgroundColor(Color.BLACK);
        header.setBackgroundColor(landscape ? Color.TRANSPARENT : getColor(R.color.mirage_bar));
        header.setVisibility(!landscape || controls == null || controls.getVisibility() == View.VISIBLE
                ? View.VISIBLE : View.GONE);
        backCallback.setEnabled(landscape);
        updateButtons();
        scheduleAutoHide();
        applySystemBars();
        ViewCompat.requestApplyInsets(getWindow().getDecorView());
    }

    @SuppressWarnings("deprecation")
    private void applyEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarContrastEnforced(false);
    }

    @SuppressWarnings("deprecation")
    private void applySystemBars() {
        View decor = getWindow().getDecorView();
        var controller = new WindowInsetsControllerCompat(getWindow(), decor);
        controller.setAppearanceLightStatusBars(false);
        controller.setAppearanceLightNavigationBars(false);
        if (Build.VERSION.SDK_INT < 30) {
            if (landscape) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            }
            decor.setSystemUiVisibility(landscape ? View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    : View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            return;
        }
        controller.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        if (landscape) {
            controller.hide(WindowInsetsCompat.Type.systemBars());
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars());
        }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && landscape) {
            getWindow().getDecorView().post(() -> {
                if (landscape && hasWindowFocus()) {
                    applySystemBars();
                }
            });
        }
    }

    private final OnBackPressedCallback backCallback = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() { setFullscreen(false); }
    };

    @Override protected void onStart() {
        super.onStart();
        started = true;
        if (accessibilityManager != null && !touchExplorationListenerRegistered) {
            accessibilityManager.addTouchExplorationStateChangeListener(touchExplorationListener);
            touchExplorationListenerRegistered = true;
        }
        if (surface != null && surface.getHolder().getSurface().isValid()) {
            prepare();
        }
    }

    @Override protected void onStop() {
        started = false;
        if (accessibilityManager != null && touchExplorationListenerRegistered) {
            accessibilityManager.removeTouchExplorationStateChangeListener(touchExplorationListener);
            touchExplorationListenerRegistered = false;
        }
        cancelAutoHide();
        if (speedDialog != null) {
            speedDialog.dismiss();
            speedDialog = null;
            speedDialogOpen = false;
        }
        main.removeCallbacks(ticker);
        rememberPosition();
        release();
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        rememberPosition();
        state.putInt("position", position);
        state.putBoolean("playing", playWhenReady);
        state.putBoolean("muted", muted);
        state.putBoolean("loop", loop);
        state.putBoolean("landscape", landscape);
        state.putFloat("rate", rate);
        super.onSaveInstanceState(state);
    }

    private void rememberPosition() {
        if (prepared) {
            if (!seeking && !ended) {
                position = safeCurrentPosition();
            }
            playWhenReady = safeIsPlaying();
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (started) {
            prepare();
        }
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder) { rememberPosition(); release(true); }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    private void prepare() {
        if (swVideoLooper != null) {
            swVideoLooper.setPaused(true);
        }
        if (player != null) {
            return;
        }
        status.setMessage(AppLocale.tr("正在打开视频…", "Opening video…"));
        status.setVisibility(View.VISIBLE);
        status.setLoading(true);
        MediaPlayer opening = new MediaPlayer();
        player = opening;
        opening.setDisplay(surface.getHolder());
        opening.setAudioAttributes(focus.getAudioAttributes());
        opening.setOnVideoSizeChangedListener((mp, width, height) -> {
            if (player != mp || (swVideoLooper != null && (width <= 0 || height <= 0))) {
                return;
            }
            videoWidth = width;
            videoHeight = height;
            fitVideo(viewport.getWidth(), viewport.getHeight());
        });
        opening.setOnPreparedListener(mp -> {
            if (player != mp) {
                return;
            }
            prepared = true;
            duration = Math.max(0, mp.getDuration());
            if (duration == 0) {
                position = 0;
            }
            updateTime(position);
            status.setVisibility(View.GONE);
            status.setLoading(false);
            mp.setLooping(loop);
            if (duration > 0 && position > 0) {
                seekTo(position);
            }
            if (playWhenReady) {
                playVideo();
            } else {
                updateButtons();
            }
        });
        opening.setOnSeekCompleteListener(mp -> {
            if (player == mp) {
                main.removeCallbacks(seekTimeout);
                seeking = false;
                if (!scrubbing) {
                    updateTime(position);
                }
            }
        });
        opening.setOnCompletionListener(mp -> {
            if (player != mp) {
                return;
            }
            if (swVideoLooper != null) {
                swVideoLooper.setPaused(true);
            }
            playWhenReady = false;
            ended = true;
            position = duration;
            updateTime(position);
            if (audio != null && focus != null) {
                audio.abandonAudioFocusRequest(focus);
            }
            updateButtons();
            setControlsVisible(true);
        });
        opening.setOnErrorListener((mp, what, extra) -> {
            if (player == mp) {
                showError();
            }
            return true;
        });
        var stream = WorkshopService.currentPreview();
        String streamKey = getIntent().getStringExtra("stream");
        boolean useStream = stream != null && stream.key.equals(streamKey) && stream.available();
        OpenAttempt attempt = new OpenAttempt(opening);
        synchronized (openLock) {
            if (player != opening || !started) {
                attempt.cancelled = true;
                attempt.released = true;
                releasePlayerAsync(opening, null);
                return;
            }
            activeAttempt = attempt;
        }
        // Open and bind the media source off the UI thread with per-attempt state under openLock
        // so rapid surface recreation or release() cannot race with setDataSource() or kill a newer player.
        final Context appContext = getApplicationContext();
        final String targetId = id;
        final WeakReference<WallpaperVideoActivity> selfRef = new WeakReference<>(this);
        if (useStream) {
            canSetAsWallpaper = false;
            updateButtons();
            status.setMessage(AppLocale.tr("正在缓冲视频…", "Buffering video…"));
            final StreamingVideo candidateStream = stream;
            MEDIA_IO.execute(
                    () -> attachStreamingOrLocalSource(selfRef, appContext, targetId, candidateStream, attempt));
        } else {
            MEDIA_IO.execute(() -> attachLocalSource(selfRef, appContext, targetId, attempt));
        }
    }

    private static void attachStreamingOrLocalSource(
            WeakReference<WallpaperVideoActivity> selfRef,
            Context appContext,
            String targetId,
            StreamingVideo stream,
            OpenAttempt attempt) {
        WallpaperVideoActivity act = selfRef.get();
        if (act == null) {
            return;
        }
        synchronized (act.openLock) {
            if (attempt.cancelled || act.activeAttempt != attempt || act.player != attempt.player || !act.started) {
                return;
            }
        }
        MediaDataSource source;
        try {
            source = stream.open(waiting -> {
                WallpaperVideoActivity host = selfRef.get();
                if (host == null) {
                    return;
                }
                host.main.post(() -> {
                    WallpaperVideoActivity h = selfRef.get();
                    if (h == null || h.player != attempt.player || !h.prepared || !h.started) {
                        return;
                    }
                    h.status.setMessage(AppLocale.tr("正在缓冲视频…", "Buffering video…"));
                    h.status.setVisibility(waiting ? View.VISIBLE : View.GONE);
                    h.status.setLoading(waiting);
                });
            });
        } catch (IOException ignored) {
            // The download may have just finished and been installed; fall back to local file off UI thread.
            attachLocalSource(selfRef, appContext, targetId, attempt);
            return;
        }
        act = selfRef.get();
        if (act == null) {
            releasePlayerAsync(attempt.player, source);
            return;
        }
        synchronized (act.openLock) {
            if (attempt.cancelled || act.activeAttempt != attempt || act.player != attempt.player || !act.started) {
                releasePlayerAsync(null, source);
                return;
            }
            attempt.streamSource = source;
            attempt.attaching = true;
        }
        boolean attached = false;
        try {
            attempt.player.setDataSource(source);
            attached = true;
        } catch (Exception ignored) {
            attached = false;
        }
        finishAttach(selfRef, attempt, attached);
    }

    private static void attachLocalSource(
            WeakReference<WallpaperVideoActivity> selfRef,
            Context appContext,
            String targetId,
            OpenAttempt attempt) {
        WorkshopTasks.VideoSource source;
        try {
            WorkshopTasks.Downloaded item = WorkshopTasks.find(appContext, targetId);
            source = item == null ? null : item.videoSource();
        } catch (Exception error) {
            source = null;
        }
        WallpaperVideoActivity act = selfRef.get();
        if (act == null) {
            return;
        }
        synchronized (act.openLock) {
            if (attempt.cancelled || act.activeAttempt != attempt || act.player != attempt.player || !act.started) {
                return;
            }
            if (source == null) {
                act.main.post(() -> {
                    WallpaperVideoActivity h = selfRef.get();
                    if (h != null && h.player == attempt.player && h.started) {
                        h.showError();
                    }
                });
                return;
            }
            attempt.attaching = true;
        }
        final String titleText = source.title();
        act.main.post(() -> {
            WallpaperVideoActivity h = selfRef.get();
            if (h != null && h.player == attempt.player && h.started) {
                h.currentTitle = titleText;
                h.header.setTitle(titleText);
                h.canSetAsWallpaper = VideoWallpaperLauncher.isLiveWallpaperSupported(h);
                h.updateButtons();
            }
        });
        final String filePath = source.file().getAbsolutePath();
        final boolean needSwVideo = VideoBakeProbe.requiresSoftwareVideoDecode(
                filePath, source.offset(), source.length());
        boolean attached = false;
        try (FileInputStream input = new FileInputStream(source.file())) {
            if (needSwVideo) {
                attempt.swVideoPath = filePath;
                attempt.swVideoOffset = source.offset();
                attempt.swVideoLength = source.length();
                attempt.player.setDisplay(null);
            }
            attempt.player.setDataSource(input.getFD(), source.offset(), source.length());
            attached = true;
        } catch (Exception ignored) {
            attached = false;
        }
        finishAttach(selfRef, attempt, attached);
    }

    private static void finishAttach(
            WeakReference<WallpaperVideoActivity> selfRef, OpenAttempt attempt, boolean attached) {
        MediaPlayer toRelease = null;
        MediaDataSource sourceToClose = null;
        WallpaperVideoActivity act = selfRef.get();
        boolean aborted;
        if (act == null) {
            aborted = true;
            synchronized (attempt) {
                if (!attempt.released) {
                    attempt.released = true;
                    toRelease = attempt.player;
                }
                if (attempt.streamSource != null && !attempt.sourceClosed) {
                    attempt.sourceClosed = true;
                    sourceToClose = attempt.streamSource;
                }
            }
        } else {
            synchronized (act.openLock) {
                attempt.attaching = false;
                aborted = attempt.cancelled || act.activeAttempt != attempt || act.player != attempt.player;
                if (aborted) {
                    if (!attempt.released) {
                        attempt.released = true;
                        toRelease = attempt.player;
                    }
                    if (attempt.streamSource != null && !attempt.sourceClosed) {
                        attempt.sourceClosed = true;
                        sourceToClose = attempt.streamSource;
                    }
                }
            }
        }
        if (aborted) {
            releasePlayerAsync(toRelease, sourceToClose);
            return;
        }
        boolean readyToPrepare = attached;
        act.main.post(() -> {
            WallpaperVideoActivity h = selfRef.get();
            if (h == null || h.player != attempt.player || !h.started) {
                return;
            }
            if (!readyToPrepare) { h.showError(); return; }
            if (attempt.swVideoPath != null) {
                h.startSoftwareVideoLooper(
                        attempt.swVideoPath, attempt.swVideoOffset, attempt.swVideoLength);
            }
            try { attempt.player.prepareAsync(); } catch (IllegalStateException error) { h.showError(); }
        });
    }

    private void startSoftwareVideoLooper(String path, long offset, long length) {
        stopSoftwareVideoLooper(false);
        if (surface == null || surface.getHolder() == null || surface.getHolder().getSurface() == null
                || !surface.getHolder().getSurface().isValid()) {
            return;
        }
        final SeamlessVideoLooper[] holder = new SeamlessVideoLooper[1];
        final SeamlessVideoLooper looper = new SeamlessVideoLooper(
                path,
                offset,
                length,
                surface.getHolder().getSurface(),
                true,
                new SeamlessVideoLooper.Listener() {
                    @Override
                    public void onVideoSize(int vw, int vh, boolean hasAudioTrack) {
                        main.post(() -> {
                            if (swVideoLooper != holder[0] || !started) {
                                return;
                            }
                            if (vw > 0 && vh > 0) {
                                videoWidth = vw;
                                videoHeight = vh;
                                fitVideo(viewport.getWidth(), viewport.getHeight());
                            }
                        });
                    }

                    @Override
                    public void onFallbackToMediaPlayer(String reason) {
                        main.post(() -> {
                            if (swVideoLooper == holder[0] && started) {
                                showError();
                            }
                        });
                    }
                });
        holder[0] = looper;
        swVideoLooper = looper;
        looper.setLooping(loop);
        looper.setPlaybackSpeed(rate);
        if (position > 0) {
            looper.seekToMs(position);
        }
        looper.start();
    }

    private void stopSoftwareVideoLooper(boolean sync) {
        final SeamlessVideoLooper old = swVideoLooper;
        swVideoLooper = null;
        if (old == null) {
            return;
        }
        if (sync) {
            old.stopAndRelease();
        } else {
            MEDIA_RELEASER.execute(old::stopAndRelease);
        }
    }

    private static void releasePlayerAsync(MediaPlayer mp, MediaDataSource source) {
        if (mp == null && source == null) {
            return;
        }
        MEDIA_RELEASER.execute(() -> {
            if (source != null) {
                try {
                    source.close();
                } catch (IOException | RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (mp != null) {
                try {
                    mp.release();
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        });
    }

    private void fitVideo(int width, int height) {
        if (videoWidth <= 0 || videoHeight <= 0 || width <= 0 || height <= 0) {
            return;
        }
        double scale = Math.min((double) width / videoWidth, (double) height / videoHeight);
        int w = (int) Math.round(videoWidth * scale);
        int h = (int) Math.round(videoHeight * scale);
        if (surface.getLayoutParams().width != w || surface.getLayoutParams().height != h) {
            surface.setLayoutParams(new FrameLayout.LayoutParams(w, h, Gravity.CENTER));
        }
    }

    private void playVideo() {
        if (!prepared || player == null) {
            return;
        }
        if (!muted && audio != null && audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            muted = true;
        }
        try {
            player.setVolume(muted ? 0 : 1, muted ? 0 : 1);
            if (duration > 0
                    && (ended || (seeking ? position : safeCurrentPosition()) >= duration || position >= duration)) {
                seekTo(0);
            }
            player.start();
            applyRate();
            if (swVideoLooper != null) {
                swVideoLooper.setLooping(loop);
                swVideoLooper.setPlaybackSpeed(rate);
                swVideoLooper.setPaused(false);
            }
            playWhenReady = true;
        } catch (IllegalStateException error) {
            showError();
            return;
        }
        updateButtons();
        scheduleAutoHide();
    }

    private void pauseVideo() {
        if (swVideoLooper != null) {
            swVideoLooper.setPaused(true);
        }
        if (player != null) {
            try {
                player.pause();
            } catch (IllegalStateException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        playWhenReady = false;
        if (audio != null) {
            audio.abandonAudioFocusRequest(focus);
        }
        cancelAutoHide();
        updateButtons();
    }

    private void applyRate() {
        if (swVideoLooper != null) {
            swVideoLooper.setPlaybackSpeed(rate);
        }
        try { player.setPlaybackParams(player.getPlaybackParams().setSpeed(rate).setPitch(1f)); }
        catch (IllegalArgumentException | IllegalStateException error) {
            try { rate = player.getPlaybackParams().getSpeed(); }
            catch (IllegalArgumentException | IllegalStateException ignored) { rate = 1f; }
            Toast.makeText(
                    this,
                    AppLocale.tr("当前解码器不支持此倍速", "Playback speed is unsupported by this decoder"),
                    Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void chooseSpeed() {
        if (speedDialog != null && speedDialog.isShowing()) {
            return;
        }
        String[] speeds = new String[SPEEDS.length];
        int selected = 0;
        for (int i = 0; i < SPEEDS.length; i++) {
            speeds[i] = speedLabel(SPEEDS[i]);
            if (rate == SPEEDS[i]) {
                selected = i;
            }
        }
        cancelAutoHide();
        speedDialogOpen = true;
        var dialog = new MiuixDialog(this).title(AppLocale.tr("播放倍速", "Playback Speed"));
        dialog.setDark(true);
        speedDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (speedDialog == dialog) {
                speedDialog = null;
                speedDialogOpen = false;
                scheduleAutoHide();
            }
        });
        dialog.singleChoiceItems(speeds, selected, index -> {
            rate = SPEEDS[index];
            if (safeIsPlaying()) {
                applyRate();
            }
            updateButtons();
        }).negative(AppLocale.tr("取消", "Cancel"), null).show();
    }

    @Override
    public void togglePlayback() {
        if (!prepared) {
            return;
        }
        if (safeIsPlaying()) {
            pauseVideo();
        } else {
            playVideo();
        }
    }

    @Override
    public void toggleMute() {
        muted = !muted;
        updateVolume();
        scheduleAutoHide();
    }

    @Override
    public void toggleLoop() {
        if (!prepared || player == null) {
            return;
        }
        loop = !loop;
        if (swVideoLooper != null) {
            swVideoLooper.setLooping(loop);
        }
        try {
            player.setLooping(loop);
        } catch (IllegalStateException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
        updateButtons();
        scheduleAutoHide();
    }

    @Override
    public void setAsWallpaper() {
        cancelAutoHide();
        if (!canSetAsWallpaper || id == null || id.isEmpty()) {
            return;
        }
        if (safeIsPlaying()) {
            pauseVideo();
        }
        applyPreview.launchById(id, currentTitle, true);
    }

    @Override
    public void startScrub() {
        scrubbing = prepared && duration > 0;
        if (scrubbing) {
            cancelAutoHide();
        }
    }

    @Override
    public void previewScrub(float fraction) {
        if (scrubbing) {
            updateTime(Math.round(fraction * duration));
        }
    }

    @Override
    public void finishScrub(float fraction) {
        scrubbing = false;
        seekTo(Math.round(fraction * duration));
        scheduleAutoHide();
    }

    @Override
    public void cancelScrub() {
        scrubbing = false;
        if (prepared) {
            updateTime(seeking || ended ? position : safeCurrentPosition());
        }
        scheduleAutoHide();
    }

    private String speedLabel(float value) {
        return getString(
                R.string.video_playback_rate, value == (int) value ? Integer.toString((int) value)
                : Float.toString(value));
    }

    @Override
    public void jump(int amount) {
        if (prepared && duration > 0) {
            seekTo((seeking ? position : safeCurrentPosition()) + amount);
            scheduleAutoHide();
        }
    }

    private void refreshTicker() {
        main.removeCallbacks(ticker);
        if (started && prepared && playWhenReady && controls.isShown()) {
            main.post(ticker);
        }
    }

    private void updateVolume() {
        if (prepared && player != null) {
            if (muted) {
                if (audio != null) {
                    audio.abandonAudioFocusRequest(focus);
                }
            } else if (safeIsPlaying() && audio != null
                    && audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                muted = true;
            }
            try {
                player.setVolume(muted ? 0 : 1, muted ? 0 : 1);
            } catch (IllegalStateException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
        }
        updateButtons();
    }

    private void seekTo(int target) {
        if (!prepared || player == null || duration <= 0) {
            return;
        }
        main.removeCallbacks(seekTimeout);
        position = Math.max(0, Math.min(duration, target));
        ended = false;
        seeking = true;
        int displayFrame = position == duration ? Math.max(0, duration - 100) : position;
        if (swVideoLooper != null) {
            swVideoLooper.seekToMs(displayFrame);
        }
        try {
            player.seekTo(displayFrame, MediaPlayer.SEEK_CLOSEST);
            main.postDelayed(seekTimeout, 1500L);
        } catch (IllegalStateException ignored) {
            seeking = false;
        }
        updateTime(position);
    }

    private void updateTime(int at) {
        String value = getString(R.string.video_playback_time, DateUtils.formatElapsedTime(at / 1000),
                DateUtils.formatElapsedTime(duration / 1000));
        controls.timeline(duration > 0 ? (float) at / duration : 0, value);
    }

    private void updateButtons() {
        if (controls == null) {
            return;
        }
        controls.render(prepared, safeIsPlaying(), speedLabel(rate), muted, loop,
                landscape, prepared && duration > 0, canSetAsWallpaper);
        refreshTicker();
    }

    private void showError() {
        release();
        setControlsVisible(true);
        status.setLoading(false);
        status.setMessage(AppLocale.tr(
                "无法播放这个视频，文件可能缺失或设备不支持其编码。",
                "Cannot play this video. The file may be missing or its codec unsupported."));
        status.setVisibility(View.VISIBLE);
    }

    private void release() {
        release(false);
    }

    private void release(boolean syncStopVideo) {
        stopSoftwareVideoLooper(syncStopVideo);
        MediaDataSource sourceToClose = null;
        MediaPlayer toRelease = null;
        synchronized (openLock) {
            OpenAttempt old = activeAttempt;
            activeAttempt = null;
            MediaPlayer oldPlayer = player;
            player = null;
            if (old != null) {
                old.cancelled = true;
                if (old.streamSource != null && !old.sourceClosed) {
                    old.sourceClosed = true;
                    sourceToClose = old.streamSource;
                }
                if (!old.attaching && !old.released) {
                    old.released = true;
                    toRelease = old.player;
                }
            } else if (oldPlayer != null) {
                toRelease = oldPlayer;
            }
        }
        cancelAutoHide();
        main.removeCallbacks(seekTimeout);
        main.removeCallbacks(ticker);
        releasePlayerAsync(toRelease, sourceToClose);
        prepared = false;
        scrubbing = false;
        seeking = false;
        ended = false;
        if (audio != null && focus != null) {
            audio.abandonAudioFocusRequest(focus);
        }
        updateButtons();
    }

}
