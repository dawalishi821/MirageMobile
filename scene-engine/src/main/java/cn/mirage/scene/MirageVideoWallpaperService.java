package cn.mirage.scene;

import android.app.KeyguardManager;
import android.app.WallpaperColors;
import android.app.WallpaperManager;
import android.content.BroadcastReceiver;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserManager;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Isolated Android {@link WallpaperService} running in {@code :wallpaper}
 * ({@code directBootAware=true}) supporting {@code video}, {@code scene} (Vulkan), and
 * {@code web} (WebView VirtualDisplay) live wallpapers with lazy native/WebView initialization,
 * Direct-Boot safety, and crash-loop protection.
 */
public final class MirageVideoWallpaperService extends WallpaperService {
    private static final String TAG = "MirageScene";
    private static final int TRIM_MEMORY_MODERATE_LEVEL = 60; // ComponentCallbacks2.TRIM_MEMORY_MODERATE
    private static final long SCENE_GUARD_CLEAN_PAUSE_MS = 3_000L;
    private static final long DRAG_TOUCH_THROTTLE_MS = 33L;
    private static final long PARALLAX_CURSOR_TOUCH_COOLDOWN_MS = 400L;
    private static final float PARALLAX_CURSOR_EPS = 1e-4f;
    private static final long COMMAND_TAP_DEDUP_MS = 150L;
    private static final long COMMAND_TAP_UP_DELAY_MS = 50L;
    private static final long PLAYLIST_TICK_MS = 5000L;
    private static final long SCENE_RESIZE_DEBOUNCE_MS = 100L;
    private static final long BATTERY_THERMAL_COOLDOWN_MS = 15_000L;

    private static final ExecutorService ASSET_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                final Thread t = new Thread(r, "MirageWallpaperAssets");
                t.setDaemon(true);
                return t;
            });

    private final Set<VideoEngine> activeEngines = new HashSet<>();
    private PowerManager powerManager;
    private KeyguardManager keyguardManager;
    private UserManager userManager;
    private DisplayManager displayManager;
    private boolean receiverRegistered = false;
    private boolean oemReceiverRegistered = false;
    private boolean thermalListenerRegistered = false;
    private boolean lastKnownOemSettingPowerSave = false;
    private volatile int currentThermalStatus = PowerManager.THERMAL_STATUS_NONE;
    private volatile boolean batteryThermalHot = false;
    private volatile boolean lowBatteryActive = false;
    private int lastBatteryTempTenthsC = -1;
    private boolean lastBatteryCharging = false;
    private final Handler serviceMainHandler = new Handler(Looper.getMainLooper());
    private final Runnable clearBatteryThermalHotRunnable = () -> {
        final boolean lowCompute = DevicePerformanceProfile.isLowCompute(MirageVideoWallpaperService.this);
        final boolean stillHot = VideoWallpaperPlaybackPolicy.isBatteryThermalHot(
                true, lastBatteryTempTenthsC, lastBatteryCharging, lowCompute);
        if (!stillHot && batteryThermalHot) {
            batteryThermalHot = false;
            notifyEnginesThermalOrBatteryChanged();
        }
    };
    private final PowerManager.OnThermalStatusChangedListener thermalStatusListener = status -> {
        final int clean = Math.max(PowerManager.THERMAL_STATUS_NONE, status);
        if (clean == currentThermalStatus) {
            return;
        }
        currentThermalStatus = clean;
        serviceMainHandler.post(this::notifyEnginesThermalOrBatteryChanged);
    };

    private void notifyEnginesThermalOrBatteryChanged() {
        for (VideoEngine engine : new ArrayList<>(activeEngines)) {
            engine.onThermalStatusChanged();
        }
    }

    private void updateBatteryTelemetry(Intent intent, boolean notifyEngines) {
        if (intent == null) {
            return;
        }
        final int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        final int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        final int percent = (level >= 0 && scale > 0)
                ? Math.max(0, Math.min(100, (level * 100) / scale))
                : -1;
        final int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        final int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        final boolean charging = plugged != 0
                || status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        final int tempTenthsC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);

        lastBatteryCharging = charging;
        lastBatteryTempTenthsC = tempTenthsC;
        final boolean lowCompute = DevicePerformanceProfile.isLowCompute(this);
        final boolean nextLowBattery =
                VideoWallpaperPlaybackPolicy.isLowBatteryCondition(percent, charging);
        final boolean instantHot = VideoWallpaperPlaybackPolicy.isBatteryThermalHot(
                batteryThermalHot, tempTenthsC, charging, lowCompute);

        boolean changed = (nextLowBattery != lowBatteryActive);
        lowBatteryActive = nextLowBattery;
        if (instantHot) {
            serviceMainHandler.removeCallbacks(clearBatteryThermalHotRunnable);
            if (!batteryThermalHot) {
                batteryThermalHot = true;
                changed = true;
            }
        } else if (batteryThermalHot) {
            serviceMainHandler.removeCallbacks(clearBatteryThermalHotRunnable);
            serviceMainHandler.postDelayed(
                    clearBatteryThermalHotRunnable, BATTERY_THERMAL_COOLDOWN_MS);
        }
        if (changed && notifyEngines) {
            notifyEnginesThermalOrBatteryChanged();
        }
    }

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent != null ? intent.getAction() : null;
            if (action == null) {
                return;
            }
            if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                updateBatteryTelemetry(intent, true);
                return;
            }
            if (Intent.ACTION_USER_UNLOCKED.equals(action)) {
                SceneLocale.syncFromContext(MirageVideoWallpaperService.this);
            }
            for (VideoEngine engine : new ArrayList<>(activeEngines)) {
                engine.onSystemBroadcast(action);
            }
        }
    };

    private final BroadcastReceiver oemPowerSaveReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent != null ? intent.getAction() : null;
            if (!OemPowerSaveDetector.isKnownOemPowerAction(action)) {
                return;
            }
            final boolean current =
                    OemPowerSaveDetector.isOemSettingPowerSaveActive(MirageVideoWallpaperService.this);
            if (current == lastKnownOemSettingPowerSave) {
                return;
            }
            lastKnownOemSettingPowerSave = current;
            for (VideoEngine engine : new ArrayList<>(activeEngines)) {
                engine.onOemPowerSaveBroadcast();
            }
        }
    };

    @Override
    protected void attachBaseContext(Context base) {
        final UserManager um = base != null ? base.getSystemService(UserManager.class) : null;
        super.attachBaseContext((base != null && (um == null || um.isUserUnlocked()))
                ? SceneLocale.wrapContext(base)
                : base);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        powerManager = getSystemService(PowerManager.class);
        keyguardManager = getSystemService(KeyguardManager.class);
        userManager = getSystemService(UserManager.class);
        if (userManager == null || userManager.isUserUnlocked()) {
            SceneLocale.syncFromContext(this);
        }
        displayManager = getSystemService(DisplayManager.class);
        if (powerManager != null) {
            try {
                currentThermalStatus = Math.max(
                        PowerManager.THERMAL_STATUS_NONE,
                        powerManager.getCurrentThermalStatus());
                powerManager.addThermalStatusListener(thermalStatusListener);
                thermalListenerRegistered = true;
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to register thermal status listener: " + e.getMessage());
            }
        }
        final IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(Intent.ACTION_USER_UNLOCKED);
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(VideoWallpaperState.ACTION_VIDEO_WALLPAPER_UPDATED);
        filter.addAction(DevicePerformanceProfile.ACTION_YIELD_HIDDEN_MEMORY);
        filter.addAction(WallpaperPlaylist.ACTION_PLAYLIST_UPDATED);
        filter.addAction(WallpaperPlaylist.ACTION_PLAYLIST_NEXT);
        try {
            final Intent stickyBattery = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            updateBatteryTelemetry(stickyBattery, false);
        } catch (RuntimeException ignored) {
            // Ignored: optional initial sticky battery telemetry read.
        }
        try {
            ContextCompat.registerReceiver(
                    this, systemReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
            receiverRegistered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to register wallpaper system receiver: " + e.getMessage());
        }
        if (OemPowerSaveDetector.isOemReceiverNeeded()) {
            lastKnownOemSettingPowerSave = OemPowerSaveDetector.isOemSettingPowerSaveActive(this);
            try {
                ContextCompat.registerReceiver(
                        this,
                        oemPowerSaveReceiver,
                        OemPowerSaveDetector.createOemIntentFilter(),
                        ContextCompat.RECEIVER_EXPORTED);
                oemReceiverRegistered = true;
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to register OEM power receiver: " + e.getMessage());
            }
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            final boolean aggressive = level >= TRIM_MEMORY_MODERATE_LEVEL
                    || DevicePerformanceProfile.isLowMemory(this);
            for (VideoEngine engine : new ArrayList<>(activeEngines)) {
                engine.onHiddenTrimMemory(aggressive);
            }
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            for (VideoEngine engine : new ArrayList<>(activeEngines)) {
                engine.onUiHiddenTrimMemory();
            }
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        for (VideoEngine engine : new ArrayList<>(activeEngines)) {
            engine.onHiddenTrimMemory(true);
        }
    }

    @Override
    public void onDestroy() {
        serviceMainHandler.removeCallbacks(clearBatteryThermalHotRunnable);
        if (receiverRegistered) {
            receiverRegistered = false;
            try {
                unregisterReceiver(systemReceiver);
            } catch (IllegalArgumentException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        if (oemReceiverRegistered) {
            oemReceiverRegistered = false;
            try {
                unregisterReceiver(oemPowerSaveReceiver);
            } catch (IllegalArgumentException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        if (thermalListenerRegistered && powerManager != null) {
            thermalListenerRegistered = false;
            try {
                powerManager.removeThermalStatusListener(thermalStatusListener);
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        serviceMainHandler.removeCallbacksAndMessages(null);
        activeEngines.clear();
        super.onDestroy();
    }

    @Override
    public Engine onCreateEngine() {
        return new VideoEngine();
    }

    private float resolveDisplayMaxRefreshRate() {
        return SurfaceFrameRate.resolveDisplayMaxRefreshRate(displayManager);
    }

    static int resolveSurfaceVoteFps(
            int steadyVoteFps, boolean parallaxAnimating, float activeDisplayHz) {
        if (!parallaxAnimating
                || !Float.isFinite(activeDisplayHz)
                || activeDisplayHz <= 60.5f) {
            return steadyVoteFps;
        }
        final int boostFps = SceneConfig.clampFps(Math.round(activeDisplayHz));
        return Math.max(steadyVoteFps, boostFps);
    }

    private float resolveActiveDisplayRefreshRate() {
        float hz = 60.0f;
        if (displayManager == null) {
            return hz;
        }
        try {
            final Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                final Display.Mode mode = display.getMode();
                if (mode != null
                        && Float.isFinite(mode.getRefreshRate())
                        && mode.getRefreshRate() >= 30.0f) {
                    hz = mode.getRefreshRate();
                } else if (Float.isFinite(display.getRefreshRate())
                        && display.getRefreshRate() >= 30.0f) {
                    hz = display.getRefreshRate();
                }
            }
        } catch (RuntimeException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
        return Math.max(60.0f, Math.min(hz, SceneConfig.MAX_FPS));
    }

    private static File resolveProjectFile(String sourcePath) {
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

    private static Map<String, String> mergeDefaultAndOverrideProperties(
            List<ScenePropertySpec> specs, Map<String, String> overrides) {
        final Map<String, String> merged = new LinkedHashMap<>();
        if (specs != null) {
            for (ScenePropertySpec spec : specs) {
                if (spec != null && spec.isEditable() && spec.getKey() != null && !spec.getKey().isEmpty()) {
                    merged.put(spec.getKey(), spec.getDefaultValue());
                }
            }
        }
        if (overrides != null) {
            for (Map.Entry<String, String> entry : overrides.entrySet()) {
                final String k = entry.getKey();
                if (k != null && !k.isEmpty()) {
                    merged.put(k, entry.getValue() != null ? entry.getValue() : "");
                }
            }
        }
        return merged;
    }

    private final class VideoEngine extends Engine {
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private final Runnable retryRunnable = this::performRecoveryRetry;
        private final Runnable stableResetRunnable = () -> {
            stableResetScheduled = false;
            consecutiveFailures = 0;
            clearSceneGuard();
        };
        private final Runnable playlistTickRunnable = this::onPlaylistTick;
        private final AtomicBoolean playlistAdvanceInFlight = new AtomicBoolean(false);

        private VideoWallpaperState state = new VideoWallpaperState();
        private long lastStateMtime = 0L;
        private WallpaperPlaylist playlist = new WallpaperPlaylist();
        private boolean pendingColorsChanged = false;
        private WallpaperBackend activeBackend;
        private VideoWallpaperRenderer videoRenderer;
        private SceneRendererHost<Surface> sceneHost;
        private WebWallpaperPresentation webPresentation;
        private SceneAudioFocus audioFocus;
        private WallpaperParallaxController parallaxController;
        private WallpaperAudioVisualizer audioVisualizer;
        private Surface currentSurface;
        private Surface lastVotedSurface;
        private int lastVotedFps = -1;
        private int surfaceWidth = 0;
        private int surfaceHeight = 0;
        private int desiredWidth = 0;
        private float lastWallpaperZoom = 0.0f;
        private boolean visible = false;
        private boolean screenOffFromBroadcast = false;
        private String appliedType = "";
        private String appliedSourcePath = "";
        private long appliedSourceOffset = -1L;
        private long appliedSourceLength = -1L;
        private float appliedRenderScale = -1.0f;
        private long appliedApplyEpoch = -1L;
        private Surface appliedSurface;
        private int appliedSurfaceWidth = 0;
        private int appliedSurfaceHeight = 0;
        private boolean surfaceAttachedToBackend = false;
        private boolean sceneResizePending = false;
        private int startGeneration = 0;
        private int activeSceneGeneration = -1;
        private String activePropKey = "";
        private long lastPropertyRevision = 0L;
        private static final long PARALLAX_BOOST_HOLD_MS = 350L;
        private static final long BOTTOM_HOME_RETURN_DELAY_MS = 220L;
        private static final long COLOR_NOTIFY_AFTER_FIRST_FRAME_DELAY_MS = 50L;
        private static final long COLOR_NOTIFY_FIRST_FRAME_TIMEOUT_MS = 1500L;
        private static final float SYSTEM_ZOOM_INTERRUPT_THRESHOLD = 0.04f;

        private boolean sceneGuardActive = false;
        private boolean sceneBlockedByGuard = false;
        private float blockedSceneScale = -1.0f;
        private String activeGuardKey = "";
        private long sceneStartedAtElapsedMs = 0L;
        private int consecutiveFailures = 0;
        private boolean stableResetScheduled = false;
        private boolean playlistTickScheduled = false;
        private long playlistNoOpRevision = -1L;
        private int playlistNoOpSlot = -1;
        private long playlistNoOpBackoffUntilMs = 0L;
        private volatile int sampleFillMode = SceneConfig.DEFAULT_FILL_MODE;
        private volatile float sampleAnchorZoom = VideoWallpaperState.DEFAULT_ANCHOR_ZOOM;
        private volatile float sampleAnchorX = VideoWallpaperState.DEFAULT_ANCHOR_POS;
        private volatile float sampleAnchorY = VideoWallpaperState.DEFAULT_ANCHOR_POS;
        private volatile float sampleSurfaceAspect = 0.0f;
        private volatile float sampleActiveDisplayHz = 60.0f;
        private int lastSteadySurfaceVoteFps = 0;
        private int lastSteadyEffectiveMaxFps = 0;
        private boolean parallaxRateBoostActive = false;
        private int parallaxBoostGen = 0;
        private int scheduledClearBoostGen = -1;
        private long lastMoveTouchMs = 0L;
        private long lastRawDownMs = 0L;
        private boolean touchPointerActive = false;
        private long lastTouchEndMs = 0L;
        private float lastParallaxTouchX = Float.NaN;
        private float lastParallaxTouchY = Float.NaN;
        private int lastParallaxFillMode = SceneConfig.DEFAULT_FILL_MODE;
        private float lastParallaxAnchorZoom = VideoWallpaperState.DEFAULT_ANCHOR_ZOOM;
        private float lastParallaxAnchorX = VideoWallpaperState.DEFAULT_ANCHOR_POS;
        private float lastParallaxAnchorY = VideoWallpaperState.DEFAULT_ANCHOR_POS;
        private float lastParallaxStrength = VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH;
        private float lastParallaxScrollStrength = VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH;
        private int lastParallaxHomeScrollPages = VideoWallpaperState.HOME_SCROLL_PAGES_AUTO;
        private int lastParallaxAnchorPage = VideoWallpaperState.DEFAULT_ANCHOR_PAGE;
        private final float[] scaledPanScratch = new float[2];
        private boolean destroyed = false;
        private boolean inSurfaceChanged = false;
        private Boolean desiredTouchEventsEnabled;
        private Boolean appliedTouchEventsEnabled;
        private final Runnable clearParallaxBoostRunnable = this::clearParallaxRateBoost;
        private final Runnable bottomHomeReturnRunnable = this::performBottomHomeReturn;
        private final Runnable sceneResizeRunnable = this::applyDeferredSceneResize;
        private final Runnable hiddenReleaseRunnable = this::performDelayedHiddenRelease;
        private final Runnable deferredColorNotifyRunnable = this::performDeferredColorNotify;
        private final Runnable fallbackColorNotifyRunnable = this::performFallbackColorNotify;
        private boolean pendingDeferredColorNotify = false;
        private boolean pendingHiddenSceneTrim = false;
        private final Runnable applyTouchEnabledRunnable = () -> {
            if (destroyed || desiredTouchEventsEnabled == null) {
                return;
            }
            final boolean target = desiredTouchEventsEnabled;
            if (appliedTouchEventsEnabled != null && appliedTouchEventsEnabled == target) {
                return;
            }
            appliedTouchEventsEnabled = target;
            setTouchEventsEnabled(target);
        };

        @Override
        public void onCreate(SurfaceHolder surfaceHolder) {
            super.onCreate(surfaceHolder);
            activeEngines.add(this);
            reloadStateFromDisk();
            playlist = WallpaperPlaylist.load(MirageVideoWallpaperService.this);
            updateTouchEnabled();
            audioFocus = new SceneAudioFocus(
                    MirageVideoWallpaperService.this,
                    true,
                    this::activeOwnAudioCount,
                    this::applyEffectiveAudio);
            parallaxController = new WallpaperParallaxController(
                    MirageVideoWallpaperService.this,
                    mainHandler,
                    this::applyParallaxToActiveBackend);
            parallaxController.setAnimationListener(new WallpaperParallaxController.AnimationListener() {
                @Override
                public void onParallaxAnimationStarted() {
                    VideoEngine.this.onParallaxAnimationStarted();
                }

                @Override
                public void onParallaxAnimationSettled() {
                    VideoEngine.this.onParallaxAnimationSettled();
                }
            });
            refreshSampleSnapshot();
            parallaxController.configure(
                    state.getParallaxMode(),
                    state.getParallaxStrength(),
                    state.getScrollParallaxStrength(),
                    state.getHomeScrollPages(),
                    state.getAnchorPage(),
                    isPreview());
            final VideoWallpaperState.Framing initFraming = activeFraming();
            lastParallaxFillMode = initFraming.fillMode();
            lastParallaxAnchorZoom = initFraming.anchorZoom();
            lastParallaxAnchorX = initFraming.anchorX();
            lastParallaxAnchorY = initFraming.anchorY();
            lastParallaxStrength = state.getParallaxStrength();
            lastParallaxScrollStrength = state.getScrollParallaxStrength();
            lastParallaxHomeScrollPages = state.getHomeScrollPages();
            lastParallaxAnchorPage = state.getAnchorPage();
            audioVisualizer = new WallpaperAudioVisualizer(
                    MirageVideoWallpaperService.this,
                    mainHandler,
                    (left64, right64) -> {
                        if (!destroyed && activeBackend != null) {
                            activeBackend.pushAudioSpectrum(left64, right64);
                        }
                    });
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            super.onSurfaceChanged(holder, format, width, height);
            inSurfaceChanged = true;
            try {
                final Surface nextSurface = holder != null ? holder.getSurface() : null;
                final int nextW = Math.max(0, width);
                final int nextH = Math.max(0, height);
                if (nextSurface != appliedSurface
                        || nextW != appliedSurfaceWidth
                        || nextH != appliedSurfaceHeight) {
                    surfaceAttachedToBackend = false;
                } else if (sceneResizePending
                        && appliedSurface != null
                        && sceneHost != null
                        && sceneHost.isRunning()) {
                    sceneResizePending = false;
                    mainHandler.removeCallbacks(sceneResizeRunnable);
                    surfaceAttachedToBackend = true;
                }
                currentSurface = nextSurface;
                surfaceWidth = nextW;
                surfaceHeight = nextH;
                if (desiredWidth > 0 && parallaxController != null) {
                    parallaxController.onDesiredSizeChanged(desiredWidth, surfaceWidth);
                }

                if (destroyed || !hasValidSurface()) {
                    startGeneration++;
                    sceneResizePending = false;
                    mainHandler.removeCallbacks(sceneResizeRunnable);
                    surfaceAttachedToBackend = false;
                    appliedSurface = null;
                    appliedSurfaceWidth = 0;
                    appliedSurfaceHeight = 0;
                    if (activeBackend != null) {
                        activeBackend.onSurfaceDestroyed();
                    }
                    clearSurfaceVote();
                    applyPolicy();
                    return;
                }

                refreshSampleSnapshot();
                final boolean stateChanged = syncStateIfDiskChanged();
                if (!state.hasValidSource() || requiresUnlockAndLocked()) {
                    releaseAllBackends();
                    applyPolicy();
                    return;
                }
                if (stateChanged) {
                    applyStateToEngine(false);
                    return;
                }

                mountOrUpdateBackend(false);
            } finally {
                inSurfaceChanged = false;
            }
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder holder) {
            startGeneration++;
            activeSceneGeneration = -1;
            surfaceAttachedToBackend = false;
            appliedSurface = null;
            appliedSurfaceWidth = 0;
            appliedSurfaceHeight = 0;
            parallaxRateBoostActive = false;
            lastSteadySurfaceVoteFps = 0;
            lastSteadyEffectiveMaxFps = 0;
            mainHandler.removeCallbacks(retryRunnable);
            mainHandler.removeCallbacks(clearParallaxBoostRunnable);
            mainHandler.removeCallbacks(bottomHomeReturnRunnable);
            sceneResizePending = false;
            mainHandler.removeCallbacks(sceneResizeRunnable);
            mainHandler.removeCallbacks(stableResetRunnable);
            mainHandler.removeCallbacks(playlistTickRunnable);
            mainHandler.removeCallbacks(applyTouchEnabledRunnable);
            cancelPendingColorNotify();
            pendingHiddenSceneTrim = false;
            touchPointerActive = false;
            stableResetScheduled = false;
            playlistTickScheduled = false;
            if (sceneGuardActive
                    && sceneHost != null
                    && sceneHost.isRunning()
                    && (SystemClock.elapsedRealtime() - sceneStartedAtElapsedMs)
                            >= SCENE_GUARD_CLEAN_PAUSE_MS) {
                clearSceneGuard();
            }
            if (parallaxController != null) {
                parallaxController.setActive(false);
            }
            if (audioVisualizer != null) {
                audioVisualizer.stop();
            }
            clearSurfaceVote();
            currentSurface = null;
            surfaceWidth = 0;
            surfaceHeight = 0;
            if (audioFocus != null) {
                audioFocus.update(true, state.getVolume(), false);
            }
            if (activeBackend != null) {
                activeBackend.onSurfaceDestroyed();
            }
            super.onSurfaceDestroyed(holder);
        }

        @Override
        public void onVisibilityChanged(boolean visible) {
            super.onVisibilityChanged(visible);
            this.visible = visible;
            if (destroyed) {
                return;
            }
            if (visible) {
                pendingHiddenSceneTrim = false;
                mainHandler.removeCallbacks(hiddenReleaseRunnable);
                if (powerManager == null || powerManager.isInteractive()) {
                    screenOffFromBroadcast = false;
                }
                if (!isPreview()) {
                    playlist = WallpaperPlaylist.load(MirageVideoWallpaperService.this);
                }
                final boolean stateChanged = syncStateIfDiskChanged();
                refreshSampleSnapshot();
                if (stateChanged) {
                    applyStateToEngine(false);
                    return;
                }
                if (state.hasValidSource() && !requiresUnlockAndLocked() && hasValidSurface()) {
                    if (activeBackend == null || !activeBackend.isRunning()) {
                        if (activeBackend != null) {
                            releaseAllBackends();
                        }
                        mountOrUpdateBackend(false);
                    } else if (!surfaceAttachedToBackend) {
                        mountOrUpdateBackend(false);
                    } else {
                        checkAndReloadPropertiesIfNeeded(false);
                        applyPolicy();
                    }
                } else {
                    applyPolicy();
                }
            } else {
                touchPointerActive = false;
                mainHandler.removeCallbacks(retryRunnable);
                mainHandler.removeCallbacks(bottomHomeReturnRunnable);
                if (parallaxController != null) {
                    parallaxController.onVisibilityHidden(SystemClock.uptimeMillis());
                }
                if (sceneGuardActive
                        && sceneHost != null
                        && sceneHost.isRunning()
                        && (SystemClock.elapsedRealtime() - sceneStartedAtElapsedMs)
                                >= SCENE_GUARD_CLEAN_PAUSE_MS) {
                    clearSceneGuard();
                }
                // Zero-latency home return: pause first so render/WebView loops stop before
                // running lightweight non-destructive scratch/staging trim.
                applyPolicy();
                if (activeBackend != null) {
                    activeBackend.trimMemory(false);
                    final String backendType = activeBackend.getType();
                    if (DevicePerformanceProfile.isLowMemory(MirageVideoWallpaperService.this)
                            && (SceneConfig.TYPE_SCENE.equals(backendType)
                                    || SceneConfig.TYPE_WEB.equals(backendType))) {
                        mainHandler.removeCallbacks(hiddenReleaseRunnable);
                        mainHandler.postDelayed(
                                hiddenReleaseRunnable,
                                DevicePerformanceProfile.LOW_END_HIDDEN_RELEASE_DELAY_MS);
                    }
                }
            }
        }

        @Override
        public void onDesiredSizeChanged(int desiredWidth, int desiredHeight) {
            super.onDesiredSizeChanged(desiredWidth, desiredHeight);
            this.desiredWidth = Math.max(0, desiredWidth);
            if (!destroyed && parallaxController != null) {
                parallaxController.onDesiredSizeChanged(this.desiredWidth, surfaceWidth);
                updateTouchEnabled();
            }
        }

        @Override
        public void onZoomChanged(float zoom) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                super.onZoomChanged(zoom);
            }
            final float prevZoom = lastWallpaperZoom;
            lastWallpaperZoom = Float.isFinite(zoom) ? zoom : 0.0f;
            if (lastWallpaperZoom > SYSTEM_ZOOM_INTERRUPT_THRESHOLD) {
                mainHandler.removeCallbacks(bottomHomeReturnRunnable);
            }
            if (!destroyed
                    && !isPreview()
                    && prevZoom <= SYSTEM_ZOOM_INTERRUPT_THRESHOLD
                    && lastWallpaperZoom > SYSTEM_ZOOM_INTERRUPT_THRESHOLD
                    && parallaxController != null) {
                parallaxController.onSystemUiInterrupt(SystemClock.uptimeMillis(), true);
            }
        }

        @Override
        public void onOffsetsChanged(
                float xOffset,
                float yOffset,
                float xOffsetStep,
                float yOffsetStep,
                int xPixelOffset,
                int yPixelOffset) {
            if (parallaxController != null) {
                parallaxController.onScrollOffsets(xOffset, xOffsetStep, xPixelOffset);
                if (parallaxController.isNativeMode()) {
                    mainHandler.removeCallbacks(bottomHomeReturnRunnable);
                    updateTouchEnabled();
                }
            }
        }

        @Override
        public void onTouchEvent(MotionEvent event) {
            super.onTouchEvent(event);
            if (destroyed || event == null || state == null) {
                return;
            }
            final int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                touchPointerActive = true;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                touchPointerActive = false;
                lastTouchEndMs = SystemClock.uptimeMillis();
                lastParallaxTouchX = Float.NaN;
                lastParallaxTouchY = Float.NaN;
            }
            if (parallaxController != null && surfaceWidth > 0) {
                final boolean committed = parallaxController.onTouchEvent(
                        action,
                        event.getX(),
                        event.getY(),
                        event.getPointerCount(),
                        event.getEventTime(),
                        surfaceWidth,
                        surfaceHeight);
                if (parallaxController.consumeBottomHomeGestureDetected()) {
                    mainHandler.removeCallbacks(bottomHomeReturnRunnable);
                    mainHandler.postDelayed(bottomHomeReturnRunnable, BOTTOM_HOME_RETURN_DELAY_MS);
                } else if (committed) {
                    mainHandler.removeCallbacks(bottomHomeReturnRunnable);
                }
            }
            if (!state.isTouchInteraction()
                    || activeBackend == null
                    || !activeBackend.supportsTouch()
                    || surfaceWidth <= 0
                    || surfaceHeight <= 0) {
                return;
            }
            if (action == MotionEvent.ACTION_DOWN) {
                lastRawDownMs = SystemClock.uptimeMillis();
            } else if (action == MotionEvent.ACTION_MOVE) {
                final long now = SystemClock.uptimeMillis();
                if (now - lastMoveTouchMs < DRAG_TOUCH_THROTTLE_MS) {
                    return;
                }
                lastMoveTouchMs = now;
            }
            final float x01 = TouchMapper.normalize(event.getX(), surfaceWidth);
            final float y01 = TouchMapper.normalize(event.getY(), surfaceHeight);
            activeBackend.dispatchTouch(action, x01, y01);
        }

        @Override
        public Bundle onCommand(
                String action, int x, int y, int z, Bundle extras, boolean resultRequested) {
            if (!destroyed
                    && WallpaperManager.COMMAND_TAP.equals(action)
                    && state != null
                    && state.isTouchInteraction()
                    && activeBackend != null
                    && activeBackend.supportsTouch()
                    && surfaceWidth > 0
                    && surfaceHeight > 0
                    && (SystemClock.uptimeMillis() - lastRawDownMs) > COMMAND_TAP_DEDUP_MS) {
                final float x01 = TouchMapper.normalize((float) x, surfaceWidth);
                final float y01 = TouchMapper.normalize((float) y, surfaceHeight);
                final WallpaperBackend target = activeBackend;
                target.dispatchTouch(MotionEvent.ACTION_DOWN, x01, y01);
                mainHandler.postDelayed(() -> {
                    if (!destroyed && activeBackend == target && target.supportsTouch()) {
                        target.dispatchTouch(MotionEvent.ACTION_UP, x01, y01);
                    }
                }, COMMAND_TAP_UP_DELAY_MS);
            }
            return super.onCommand(action, x, y, z, extras, resultRequested);
        }

        @Override
        public WallpaperColors onComputeColors() {
            return WallpaperColorPolicy.buildWallpaperColors(state, super.onComputeColors());
        }

        @Override
        public void onDestroy() {
            destroyed = true;
            touchPointerActive = false;
            parallaxRateBoostActive = false;
            lastSteadySurfaceVoteFps = 0;
            lastSteadyEffectiveMaxFps = 0;
            lastWallpaperZoom = 0.0f;
            startGeneration++;
            activeSceneGeneration = -1;
            desiredTouchEventsEnabled = null;
            appliedTouchEventsEnabled = null;
            mainHandler.removeCallbacksAndMessages(null);
            cancelPendingColorNotify();
            pendingHiddenSceneTrim = false;
            stableResetScheduled = false;
            playlistTickScheduled = false;
            clearSurfaceVote();
            currentSurface = null;
            surfaceWidth = 0;
            surfaceHeight = 0;
            if (parallaxController != null) {
                parallaxController.release();
                parallaxController = null;
            }
            if (audioVisualizer != null) {
                audioVisualizer.stop();
                audioVisualizer = null;
            }
            if (audioFocus != null) {
                audioFocus.release();
                audioFocus = null;
            }
            if (sceneGuardActive
                    && sceneHost != null
                    && sceneHost.isRunning()
                    && (SystemClock.elapsedRealtime() - sceneStartedAtElapsedMs)
                            >= SCENE_GUARD_CLEAN_PAUSE_MS) {
                clearSceneGuard();
            }
            releaseAllBackends();
            activeEngines.remove(this);
            super.onDestroy();
        }

        void onOemPowerSaveBroadcast() {
            if (!destroyed) {
                applyPolicy();
            }
        }

        void onThermalStatusChanged() {
            if (!destroyed) {
                applyPolicy();
            }
        }

        void onSystemBroadcast(String action) {
            if (destroyed) {
                return;
            }
            switch (action) {
                case Intent.ACTION_SCREEN_OFF -> {
                    screenOffFromBroadcast = true;
                    applyPolicy();
                }
                case Intent.ACTION_SCREEN_ON -> {
                    screenOffFromBroadcast = false;
                    recoverBackendIfVisibleAndDead();
                }
                case Intent.ACTION_USER_PRESENT -> {
                    if (powerManager == null || powerManager.isInteractive()) {
                        screenOffFromBroadcast = false;
                    }
                    recoverBackendIfVisibleAndDead();
                    if (!isPreview()
                            && isUserUnlocked()
                            && WallpaperPlaylist.shouldAdvanceOnUnlock(
                                    playlist, System.currentTimeMillis())) {
                        advancePlaylistAsync(true);
                    }
                }
                case PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    if (powerManager == null || powerManager.isInteractive()) {
                        screenOffFromBroadcast = false;
                    }
                    applyPolicy();
                }
                case Intent.ACTION_USER_UNLOCKED -> {
                    playlist = WallpaperPlaylist.load(MirageVideoWallpaperService.this);
                    if (state.hasValidSource()
                            && !requiresUnlockAndLocked()
                            && hasValidSurface()
                            && (activeBackend == null || !activeBackend.isRunning())) {
                        if (activeBackend != null) {
                            releaseAllBackends();
                        }
                        mountOrUpdateBackend(false);
                    } else {
                        applyPolicy();
                    }
                }
                case VideoWallpaperState.ACTION_VIDEO_WALLPAPER_UPDATED -> {
                    final boolean stateChanged = syncStateIfDiskChanged();
                    if (stateChanged) {
                        applyStateToEngine(true);
                    } else {
                        checkAndReloadPropertiesIfNeeded(true);
                    }
                }
                case WallpaperPlaylist.ACTION_PLAYLIST_UPDATED -> {
                    final long prevRev = playlist != null ? playlist.getRevision() : -1L;
                    playlist = WallpaperPlaylist.load(MirageVideoWallpaperService.this);
                    if (playlist.getRevision() != prevRev) {
                        playlistNoOpBackoffUntilMs = 0L;
                    }
                    if (!isPreview()
                            && isUserUnlocked()
                            && visible
                            && playlist.isEnabled()
                            && playlist.getMode() == WallpaperPlaylist.MODE_TIME_OF_DAY) {
                        final long nowMs = System.currentTimeMillis();
                        final int minuteOfDay = WallpaperPlaylist.currentMinuteOfDay();
                        final int slot = WallpaperPlaylist.resolveTimeOfDaySlot(
                                minuteOfDay, Math.max(1, playlist.getEntries().size()));
                        final boolean inNoOpBackoff = playlist.getRevision() == playlistNoOpRevision
                                && slot == playlistNoOpSlot
                                && nowMs < playlistNoOpBackoffUntilMs;
                        if (!inNoOpBackoff && WallpaperPlaylist.shouldAdvanceByTimer(
                                playlist,
                                state.getWallpaperId(),
                                nowMs,
                                minuteOfDay)) {
                            advancePlaylistAsync(false);
                        }
                    }
                    applyPolicy();
                }
                case WallpaperPlaylist.ACTION_PLAYLIST_NEXT -> {
                    if (!isPreview() && isUserUnlocked()) {
                        advancePlaylistAsync(true);
                    }
                }
                case DevicePerformanceProfile.ACTION_YIELD_HIDDEN_MEMORY -> {
                    if (!destroyed && !visible && activeBackend != null) {
                        mainHandler.removeCallbacks(hiddenReleaseRunnable);
                        onHiddenTrimMemory(true);
                    }
                }
                default -> {
                }
            }
        }

        void onUiHiddenTrimMemory() {
            if (destroyed || visible || activeBackend == null) {
                return;
            }
            activeBackend.trimMemory(false);
        }

        void onHiddenTrimMemory(boolean aggressive) {
            if (destroyed || visible || activeBackend == null) {
                return;
            }
            if (activeBackend.onHiddenTrimMemory(aggressive)) {
                clearSceneGuard();
                consecutiveFailures = 0;
                releaseAllBackends();
            }
        }

        private void performDelayedHiddenRelease() {
            if (destroyed || visible || activeBackend == null) {
                return;
            }
            onHiddenTrimMemory(true);
        }

        private void recoverBackendIfVisibleAndDead() {
            if (visible
                    && state.hasValidSource()
                    && !requiresUnlockAndLocked()
                    && hasValidSurface()
                    && (activeBackend == null || !activeBackend.isRunning())) {
                if (activeBackend != null) {
                    releaseAllBackends();
                }
                mountOrUpdateBackend(false);
                return;
            }
            applyPolicy();
        }

        private boolean isUserUnlocked() {
            return userManager == null || userManager.isUserUnlocked();
        }

        private boolean requiresUnlockAndLocked() {
            if (isUserUnlocked()) {
                return false;
            }
            final String type = state.getWallpaperType();
            if (SceneConfig.TYPE_SCENE.equals(type) || SceneConfig.TYPE_WEB.equals(type)) {
                return true;
            }
            return !VideoWallpaperState.isPathInDeviceProtectedStorage(
                    MirageVideoWallpaperService.this, state.getSourcePath());
        }

        private boolean hasValidSurface() {
            return currentSurface != null
                    && currentSurface.isValid()
                    && surfaceWidth > 0
                    && surfaceHeight > 0;
        }

        private void updateTouchEnabled() {
            final String type = state != null ? state.getWallpaperType() : SceneConfig.TYPE_VIDEO;
            final boolean needTouchForInteraction = state != null
                    && state.isTouchInteraction()
                    && (SceneConfig.TYPE_SCENE.equals(type) || SceneConfig.TYPE_WEB.equals(type));
            final boolean nativeOffsetsConfirmed =
                    parallaxController != null && parallaxController.isNativeMode();
            final boolean needTouchForScroll = state != null
                    && !isPreview()
                    && state.isScrollParallax()
                    && !nativeOffsetsConfirmed;
            final boolean touchOk = needTouchForInteraction || needTouchForScroll;
            desiredTouchEventsEnabled = touchOk;
            if (appliedTouchEventsEnabled != null && appliedTouchEventsEnabled == touchOk) {
                return;
            }
            if (inSurfaceChanged) {
                mainHandler.removeCallbacks(applyTouchEnabledRunnable);
                mainHandler.post(applyTouchEnabledRunnable);
                return;
            }
            appliedTouchEventsEnabled = touchOk;
            setTouchEventsEnabled(touchOk);
        }

        private int activeOwnAudioCount() {
            if (activeBackend == null || audioFocus == null) {
                return 0;
            }
            return activeBackend.activeAudioStreamCount(audioFocus.isEffectiveMuted());
        }

        private void reloadStateFromDisk() {
            lastStateMtime = VideoWallpaperState.stateLastModified(MirageVideoWallpaperService.this);
            state = VideoWallpaperState.load(MirageVideoWallpaperService.this);
        }

        private boolean syncStateIfDiskChanged() {
            final long diskMtime =
                    VideoWallpaperState.stateLastModified(MirageVideoWallpaperService.this);
            final VideoWallpaperState latest =
                    VideoWallpaperState.load(MirageVideoWallpaperService.this);
            final boolean colorsChanged = !latest.hasSameColors(state);
            if (colorsChanged) {
                pendingColorsChanged = true;
            }
            final boolean changed = diskMtime != lastStateMtime || !latest.hasSameEffectiveConfig(state);
            lastStateMtime = diskMtime;
            state = latest;
            return changed;
        }

        private void applyStateToEngine(boolean forceNotifyColors) {
            if (destroyed) {
                return;
            }
            final boolean colorsChanged = pendingColorsChanged;
            pendingColorsChanged = false;
            updateTouchEnabled();
            final boolean sourceChanged = !Objects.equals(appliedType, state.getWallpaperType())
                    || !Objects.equals(appliedSourcePath, state.getSourcePath())
                    || appliedSourceOffset != state.getVideoOffset()
                    || appliedSourceLength != state.getVideoLength();
            final boolean applyEpochChanged =
                    appliedApplyEpoch >= 0L && state.getApplyEpoch() != appliedApplyEpoch;
            final boolean forceReload = sourceChanged || applyEpochChanged;
            if (forceReload) {
                Log.i(TAG, "Wallpaper reload: type=" + state.getWallpaperType()
                        + " sourceChanged=" + sourceChanged
                        + " applyEpochChanged=" + applyEpochChanged
                        + " epoch=" + state.getApplyEpoch()
                        + " visible=" + visible);
                consecutiveFailures = 0;
                sceneBlockedByGuard = false;
                blockedSceneScale = -1.0f;
                mainHandler.removeCallbacks(retryRunnable);
                if (parallaxController != null) {
                    parallaxController.resetTouchScrollForSourceChange();
                }
            } else if (sceneBlockedByGuard
                    && SceneConfig.TYPE_SCENE.equals(state.getWallpaperType())
                    && hasValidSurface()) {
                final float nextScale = SceneConfig.resolveScale(
                        state.getRenderScale(),
                        surfaceWidth,
                        surfaceHeight,
                        DevicePerformanceProfile.isLowCompute(MirageVideoWallpaperService.this));
                if (Float.compare(nextScale, blockedSceneScale) != 0) {
                    consecutiveFailures = 0;
                    sceneBlockedByGuard = false;
                    blockedSceneScale = -1.0f;
                }
            }
            final boolean willMount = state.hasValidSource() && !requiresUnlockAndLocked();
            if (!willMount) {
                appliedType = "";
                appliedSourcePath = "";
                appliedSourceOffset = -1L;
                appliedSourceLength = -1L;
                appliedApplyEpoch = -1L;
                releaseAllBackends();
                if (audioFocus != null) {
                    audioFocus.update(true, state.getVolume(), false);
                }
            } else if (hasValidSurface()) {
                mountOrUpdateBackend(forceReload);
            }
            if (forceNotifyColors || forceReload || colorsChanged) {
                if (hasValidSurface()
                        && willMount
                        && forceReload
                        && SceneConfig.TYPE_SCENE.equals(state.getWallpaperType())) {
                    scheduleDeferredColorNotify();
                } else {
                    dispatchNotifyColorsChanged();
                }
            }
        }

        private void cancelPendingColorNotify() {
            mainHandler.removeCallbacks(deferredColorNotifyRunnable);
            mainHandler.removeCallbacks(fallbackColorNotifyRunnable);
            pendingDeferredColorNotify = false;
        }

        private void dispatchNotifyColorsChanged() {
            cancelPendingColorNotify();
            try {
                notifyColorsChanged();
            } catch (RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
        }

        private void scheduleDeferredColorNotify() {
            mainHandler.removeCallbacks(deferredColorNotifyRunnable);
            mainHandler.removeCallbacks(fallbackColorNotifyRunnable);
            pendingDeferredColorNotify = true;
            mainHandler.postDelayed(fallbackColorNotifyRunnable, COLOR_NOTIFY_FIRST_FRAME_TIMEOUT_MS);
        }

        private void performDeferredColorNotify() {
            if (destroyed || !pendingDeferredColorNotify) {
                return;
            }
            dispatchNotifyColorsChanged();
        }

        private void performFallbackColorNotify() {
            if (destroyed || !pendingDeferredColorNotify) {
                return;
            }
            Log.i(TAG, "Scene color notify first-frame timeout fallback");
            dispatchNotifyColorsChanged();
        }

        private void onSceneFirstFramePresented() {
            if (destroyed || activeSceneGeneration != startGeneration) {
                return;
            }
            Log.i(TAG, "Scene first frame presented");
            if (pendingHiddenSceneTrim) {
                pendingHiddenSceneTrim = false;
                if (!visible && sceneHost != null && sceneHost.isRunning()) {
                    sceneHost.trimMemory();
                }
            }
            if (pendingDeferredColorNotify) {
                mainHandler.removeCallbacks(fallbackColorNotifyRunnable);
                mainHandler.removeCallbacks(deferredColorNotifyRunnable);
                mainHandler.postDelayed(
                        deferredColorNotifyRunnable, COLOR_NOTIFY_AFTER_FIRST_FRAME_DELAY_MS);
            }
        }

        private void mountOrUpdateBackend(boolean forceReload) {
            if (destroyed || !hasValidSurface() || !state.hasValidSource() || requiresUnlockAndLocked()) {
                return;
            }
            updateTouchEnabled();
            final String type = state.getWallpaperType();
            final boolean effectiveSourceChanged = forceReload
                    || !Objects.equals(appliedType, type)
                    || !Objects.equals(appliedSourcePath, state.getSourcePath())
                    || appliedSourceOffset != state.getVideoOffset()
                    || appliedSourceLength != state.getVideoLength()
                    || (appliedApplyEpoch >= 0L && state.getApplyEpoch() != appliedApplyEpoch);
            stopOtherBackends(type);

            if (SceneConfig.TYPE_VIDEO.equals(type)) {
                mountOrUpdateVideo(effectiveSourceChanged);
            } else if (SceneConfig.TYPE_SCENE.equals(type)) {
                mountOrUpdateScene(effectiveSourceChanged);
            } else if (SceneConfig.TYPE_WEB.equals(type)) {
                mountOrUpdateWeb(effectiveSourceChanged);
            }
        }

        private VideoWallpaperState.Framing activeFraming() {
            return state != null
                    ? state.framingForSurface(surfaceWidth, surfaceHeight)
                    : VideoWallpaperState.Framing.DEFAULT;
        }

        private void refreshSampleSnapshot() {
            final float hz = resolveActiveDisplayRefreshRate();
            sampleActiveDisplayHz = hz;
            if (state != null) {
                final VideoWallpaperState.Framing framing = activeFraming();
                sampleFillMode = framing.fillMode();
                sampleAnchorZoom = framing.anchorZoom();
                sampleAnchorX = framing.anchorX();
                sampleAnchorY = framing.anchorY();
            }
            sampleSurfaceAspect = (surfaceWidth > 0 && surfaceHeight > 0)
                    ? ((float) surfaceWidth / (float) surfaceHeight)
                    : 0.0f;
            if (parallaxController != null) {
                parallaxController.setFallbackRefreshHz(hz);
            }
            if (videoRenderer != null) {
                videoRenderer.setAnimationTargetHz(hz);
            }
        }

        private void onParallaxAnimationStarted() {
            if (destroyed || !visible || !hasValidSurface() || activeBackend == null) {
                return;
            }
            parallaxBoostGen++;
            final float activeHz = resolveActiveDisplayRefreshRate();
            sampleActiveDisplayHz = activeHz;
            if (parallaxController != null) {
                parallaxController.setFallbackRefreshHz(activeHz);
            }
            if (videoRenderer != null) {
                videoRenderer.setAnimationTargetHz(activeHz);
            }
            mainHandler.removeCallbacks(clearParallaxBoostRunnable);
            final boolean allowBoost = isParallaxRateBoostAllowed();
            parallaxRateBoostActive = allowBoost;
            if (allowBoost) {
                applySurfaceVote(resolveSurfaceVoteFps(
                        lastSteadySurfaceVoteFps, true, activeHz));
                if (SceneConfig.TYPE_SCENE.equals(activeBackend.getType())
                        && activeHz > 60.5f
                        && lastSteadyEffectiveMaxFps > 0
                        && lastSteadyEffectiveMaxFps < Math.round(activeHz)) {
                    activeBackend.setFps(SceneConfig.clampFps(Math.round(activeHz)));
                }
            }
            if (videoRenderer != null
                    && SceneConfig.TYPE_VIDEO.equals(activeBackend.getType())) {
                videoRenderer.requestAnimationLoop();
            }
        }

        private void onParallaxAnimationSettled() {
            if (destroyed) {
                return;
            }
            if (parallaxController != null && parallaxController.isScrollAnimating()) {
                return;
            }
            scheduledClearBoostGen = parallaxBoostGen;
            mainHandler.removeCallbacks(clearParallaxBoostRunnable);
            mainHandler.postDelayed(clearParallaxBoostRunnable, PARALLAX_BOOST_HOLD_MS);
        }

        private void clearParallaxRateBoost() {
            if (parallaxBoostGen != scheduledClearBoostGen
                    || (parallaxController != null && parallaxController.isScrollAnimating())) {
                return;
            }
            parallaxRateBoostActive = false;
            if (!destroyed && hasValidSurface()) {
                applySurfaceVote(lastSteadySurfaceVoteFps);
            }
            if (!destroyed
                    && activeBackend != null
                    && SceneConfig.TYPE_SCENE.equals(activeBackend.getType())
                    && lastSteadyEffectiveMaxFps > 0) {
                activeBackend.setFps(lastSteadyEffectiveMaxFps);
            }
        }

        private void performBottomHomeReturn() {
            if (destroyed
                    || isPreview()
                    || !visible
                    || lastWallpaperZoom > SYSTEM_ZOOM_INTERRUPT_THRESHOLD
                    || state == null
                    || !state.isScrollParallax()
                    || parallaxController == null
                    || parallaxController.isNativeMode()) {
                return;
            }
            parallaxController.animateToHomePage();
        }

        private void mountOrUpdateVideo(boolean forceReload) {
            if (audioFocus != null) {
                audioFocus.setExternalFocusManaged(false);
            }
            refreshSampleSnapshot();
            if (forceReload && videoRenderer != null) {
                final VideoWallpaperRenderer old = videoRenderer;
                videoRenderer = null;
                if (activeBackend != null && SceneConfig.TYPE_VIDEO.equals(activeBackend.getType())) {
                    activeBackend = null;
                }
                surfaceAttachedToBackend = false;
                old.release();
            }
            final boolean needMount = (videoRenderer == null);
            if (needMount) {
                videoRenderer = new VideoWallpaperRenderer(false);
                videoRenderer.setErrorListener(this::onRendererError);
                videoRenderer.setAnimationTargetHz(sampleActiveDisplayHz);
                if (parallaxController != null) {
                    final WallpaperParallaxController ctrl = parallaxController;
                    final VideoWallpaperRenderer rendererRef = videoRenderer;
                    final WallpaperParallaxController.SampledState sampleState =
                            new WallpaperParallaxController.SampledState();
                    final float[] sampledPan = new float[2];
                    videoRenderer.setViewportSampler(new VideoWallpaperRenderer.ViewportSampler() {
                        @Override
                        public boolean sampleViewport(long nowNanos, float[] outZoomXY) {
                            final boolean more = ctrl.sampleFromExternalDriver(
                                    nowNanos, sampleActiveDisplayHz, sampleState);
                            final int fillMode = sampleFillMode;
                            final float contentAspect = rendererRef.getContentAspect();
                            final float surfaceAspect = sampleSurfaceAspect;
                            final boolean scrollObserved =
                                    !sampleState.isPreview && sampleState.scrollObserved;
                            final float zoom = WallpaperParallaxController.computeEffectiveZoom(
                                    sampleState.parallaxMode,
                                    sampleState.parallaxStrength,
                                    sampleState.scrollParallaxStrength,
                                    fillMode,
                                    contentAspect,
                                    surfaceAspect,
                                    scrollObserved,
                                    sampleAnchorZoom);
                            WallpaperParallaxController.computeScaledViewportPosition(
                                    sampleState.parallaxMode,
                                    sampleState.isPreview,
                                    sampleState.scrollX,
                                    sampleState.scrollStep,
                                    scrollObserved,
                                    sampleState.gyroX,
                                    sampleState.gyroY,
                                    sampleState.parallaxStrength,
                                    fillMode,
                                    contentAspect,
                                    surfaceAspect,
                                    zoom,
                                    sampleAnchorX,
                                    sampleAnchorY,
                                    sampleState.homeOffset,
                                    sampleState.scrollParallaxStrength,
                                    sampledPan);
                            outZoomXY[0] = zoom;
                            outZoomXY[1] = sampledPan[0];
                            outZoomXY[2] = sampledPan[1];
                            return more;
                        }

                        @Override
                        public void onAnimationSettled() {
                            VideoEngine.this.onParallaxAnimationSettled();
                        }
                    });
                }
            }
            if (parallaxController != null) {
                parallaxController.setExternalFrameDriver(true);
            }
            final VideoWallpaperRenderer currentRef = videoRenderer;
            activeBackend = WallpaperBackendAdapters.forVideo(
                    currentRef, () -> videoRenderer == currentRef);

            final VideoWallpaperPlaybackPolicy.Decision decision = evaluateDecision();
            if (audioFocus != null) {
                audioFocus.update(!decision.allowAudio, state.getVolume(), decision.shouldPlay);
            }
            final boolean effectiveMuted = audioFocus != null
                    ? audioFocus.isEffectiveMuted()
                    : !decision.allowAudio;
            final float effectiveVol = audioFocus != null
                    ? audioFocus.getEffectiveVolume()
                    : state.getVolume();

            syncParallaxConfig();
            videoRenderer.setSeamlessLoop(state.isSeamlessLoop());
            videoRenderer.setMaxFps(decision.effectiveMaxFps);
            videoRenderer.setPlaybackSpeed(state.getPlaybackSpeed());
            videoRenderer.setVisualEffects(
                    state.isFlipHorizontal(),
                    state.isPixelArtFilter(),
                    state.getBrightness(),
                    state.getContrast(),
                    state.getSaturation(),
                    state.getHueShift());
            videoRenderer.setPaused(!decision.shouldPlay);
            final VideoWallpaperState.Framing framing = activeFraming();
            videoRenderer.configure(
                    state.getVideoPath(),
                    state.getVideoOffset(),
                    state.getVideoLength(),
                    framing.fillMode(),
                    effectiveMuted,
                    effectiveVol);
            if (needMount || !surfaceAttachedToBackend) {
                videoRenderer.onSurfaceChanged(currentSurface, surfaceWidth, surfaceHeight);
                surfaceAttachedToBackend = true;
            }
            applyParallaxFromCurrent();
            recordAppliedSource(SceneConfig.TYPE_VIDEO, state.getRenderScale());
            applyPolicy();
        }

        private void mountOrUpdateScene(boolean sourceChanged) {
            sceneResizePending = false;
            mainHandler.removeCallbacks(sceneResizeRunnable);
            if (!SceneEngineSupport.isSupported(MirageVideoWallpaperService.this)) {
                Log.w(TAG, "Scene wallpaper requested on unsupported device/ABI");
                return;
            }
            if (sceneBlockedByGuard) {
                return;
            }
            if (parallaxController != null) {
                parallaxController.setExternalFrameDriver(false);
            }
            if (audioFocus != null) {
                audioFocus.setExternalFocusManaged(false);
            }
            final boolean lowCompute =
                    DevicePerformanceProfile.isLowCompute(MirageVideoWallpaperService.this);
            final float resolvedScale = SceneConfig.resolveScale(
                    state.getRenderScale(), surfaceWidth, surfaceHeight, lowCompute);
            if (sceneHost != null
                    && activeBackend != null
                    && SceneConfig.TYPE_SCENE.equals(activeBackend.getType())
                    && sceneHost.isRunning()
                    && !sourceChanged
                    && Float.compare(resolvedScale, appliedRenderScale) == 0) {
                final VideoWallpaperState.Framing framing = activeFraming();
                if (!surfaceAttachedToBackend) {
                    final boolean sameSurfaceResized = currentSurface == appliedSurface
                            && appliedSurface != null
                            && (surfaceWidth != appliedSurfaceWidth
                                    || surfaceHeight != appliedSurfaceHeight);
                    if (inSurfaceChanged && sameSurfaceResized) {
                        syncParallaxConfig();
                        sceneHost.setFillMode(framing.fillMode());
                        applyParallaxFromCurrent();
                        checkAndReloadPropertiesIfNeeded(false);
                        applyPolicy();
                        if (visible) {
                            sceneResizePending = true;
                            mainHandler.postDelayed(sceneResizeRunnable, SCENE_RESIZE_DEBOUNCE_MS);
                        }
                        return;
                    }
                    final int renderW = SceneConfig.scaledSize(surfaceWidth, resolvedScale);
                    final int renderH = SceneConfig.scaledSize(surfaceHeight, resolvedScale);
                    sceneHost.setFillMode(framing.fillMode());
                    sceneHost.onSurfaceChanged(currentSurface, renderW, renderH);
                    if (destroyed || sceneHost == null || !sceneHost.isRunning()) {
                        surfaceAttachedToBackend = false;
                        return;
                    }
                    surfaceAttachedToBackend = true;
                }
                syncRunningScene(framing, resolvedScale);
                return;
            }

            final int token = ++startGeneration;
            final Context appCtx = getApplicationContext() != null
                    ? getApplicationContext() : MirageVideoWallpaperService.this;
            final String sourcePath = state.getSourcePath();
            final String wallpaperId = state.getWallpaperId();
            final String propKey = ScenePropertyStore.sceneKey(wallpaperId, sourcePath);
            final String guardKey = SceneStartGuard.key(
                    SceneConfig.TYPE_SCENE, sourcePath, resolvedScale);
            final File guardFile = SceneStartGuard.file(appCtx);
            final int bootCount = SceneStartGuard.readBootCount(appCtx);
            final int myPid = Process.myPid();

            try {
                ASSET_EXECUTOR.execute(() -> {
                    final SceneStartGuard.Record prevGuard = SceneStartGuard.read(guardFile);
                    final long guardDelay = SceneStartGuard.startDelayMs(
                            prevGuard,
                            guardKey,
                            myPid,
                            SystemClock.elapsedRealtime(),
                            bootCount,
                            DevicePerformanceProfile.sceneGuardCrashWindowMs(appCtx));
                    if (guardDelay == SceneStartGuard.BLOCKED) {
                        Log.e(TAG, "Scene wallpaper crash-loop blocked: " + sourcePath);
                        mainHandler.post(() -> {
                            if (!destroyed && token == startGeneration) {
                                sceneBlockedByGuard = true;
                                blockedSceneScale = resolvedScale;
                                releaseAllBackends();
                            }
                        });
                        return;
                    }
                    final File assetsDir;
                    try {
                        assetsDir = SceneAssets.isReadyCached(appCtx)
                                ? SceneAssets.assetsDirectory(appCtx)
                                : SceneAssets.ensure(appCtx, null);
                    } catch (IOException e) {
                        Log.e(TAG, "Failed to prepare scene assets for live wallpaper", e);
                        mainHandler.post(() -> {
                            if (!destroyed && token == startGeneration) {
                                onRendererError("assets prepare failed");
                            }
                        });
                        return;
                    }
                    final File cacheDir = new File(appCtx.getCacheDir(), "scene-cache");
                    if (!cacheDir.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        cacheDir.mkdirs();
                    }
                    final File projectFile = resolveProjectFile(sourcePath);
                    final List<ScenePropertySpec> specs =
                            ScenePropertySpec.parseProjectFile(projectFile);
                    final Map<String, String> overrides =
                            ScenePropertyStore.load(appCtx, propKey);
                    final long propRev = ScenePropertyStore.revision(appCtx, propKey);
                    final Map<String, String> mergedProps =
                            mergeDefaultAndOverrideProperties(specs, overrides);

                    final long startedAt = SystemClock.elapsedRealtime();
                    final SceneStartGuard.Record nextGuard = SceneStartGuard.nextRecord(
                            prevGuard, guardKey, myPid, startedAt, bootCount);
                    SceneStartGuard.write(guardFile, nextGuard);

                    final Runnable mountAction = () -> {
                        if (destroyed
                                || token != startGeneration
                                || !hasValidSurface()
                                || !state.hasValidSource()
                                || requiresUnlockAndLocked()
                                || !SceneConfig.TYPE_SCENE.equals(state.getWallpaperType())) {
                            try {
                                ASSET_EXECUTOR.execute(() ->
                                        SceneStartGuard.clearIfMatches(guardFile, guardKey, startedAt));
                            } catch (RuntimeException ignored) {
                                // Ignored: optional platform or media state transition failed.
                            }
                            return;
                        }
                        configureSceneHostNow(
                                assetsDir, cacheDir, propKey, propRev, mergedProps,
                                guardKey, startedAt, sourceChanged, token);
                    };
                    if (guardDelay > 0L) {
                        mainHandler.postDelayed(mountAction, guardDelay);
                    } else {
                        mainHandler.post(mountAction);
                    }
                });
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to schedule scene wallpaper start: " + e.getMessage());
            }
        }

        private void applyDeferredSceneResize() {
            sceneResizePending = false;
            if (destroyed
                    || !visible
                    || !hasValidSurface()
                    || !state.hasValidSource()
                    || requiresUnlockAndLocked()
                    || !SceneConfig.TYPE_SCENE.equals(state.getWallpaperType())
                    || sceneHost == null
                    || !sceneHost.isRunning()
                    || activeBackend == null
                    || !SceneConfig.TYPE_SCENE.equals(activeBackend.getType())) {
                return;
            }
            final float resolvedScale = SceneConfig.resolveScale(
                    state.getRenderScale(),
                    surfaceWidth,
                    surfaceHeight,
                    DevicePerformanceProfile.isLowCompute(MirageVideoWallpaperService.this));
            if (Float.compare(resolvedScale, appliedRenderScale) != 0) {
                mountOrUpdateScene(false);
                return;
            }
            final VideoWallpaperState.Framing framing = activeFraming();
            if (!surfaceAttachedToBackend) {
                final int renderW = SceneConfig.scaledSize(surfaceWidth, resolvedScale);
                final int renderH = SceneConfig.scaledSize(surfaceHeight, resolvedScale);
                sceneHost.setFillMode(framing.fillMode());
                sceneHost.onSurfaceChanged(currentSurface, renderW, renderH);
                if (destroyed || sceneHost == null || !sceneHost.isRunning()) {
                    surfaceAttachedToBackend = false;
                    return;
                }
                surfaceAttachedToBackend = true;
            }
            syncRunningScene(framing, resolvedScale);
        }

        private void syncRunningScene(VideoWallpaperState.Framing framing, float resolvedScale) {
            syncParallaxConfig();
            sceneHost.setFillMode(framing.fillMode());
            applyParallaxFromCurrent();
            recordAppliedSource(SceneConfig.TYPE_SCENE, resolvedScale);
            checkAndReloadPropertiesIfNeeded(false);
            applyPolicy();
        }

        private void configureSceneHostNow(
                File assetsDir,
                File cacheDir,
                String propKey,
                long propRev,
                Map<String, String> mergedProps,
                String guardKey,
                long startedAt,
                boolean forceRestart,
                int sceneToken) {
            if (sceneHost == null) {
                sceneHost = new SceneRendererHost<>(
                        new SceneNativeBridge(MirageVideoWallpaperService.this));
                sceneHost.setErrorListener(new SceneRendererHost.ErrorListener() {
                    @Override
                    public void onStartFailed() {
                        clearSceneGuard();
                        onRendererError("scene start failed");
                    }

                    @Override
                    public void onRenderFailure(int vkResult) {
                        clearSceneGuard();
                        onRendererError("scene render failed (" + vkResult + ")");
                    }
                });
                sceneHost.setAudioDemandListener(needed -> {
                    if (!destroyed) {
                        applyPolicy();
                    }
                });
                sceneHost.setFirstFrameListener(this::onSceneFirstFramePresented);
            }
            activeBackend = WallpaperBackendAdapters.forScene(sceneHost);
            activePropKey = propKey;
            lastPropertyRevision = propRev;

            sceneGuardActive = true;
            activeGuardKey = guardKey;
            sceneStartedAtElapsedMs = startedAt;

            final VideoWallpaperPlaybackPolicy.Decision decision = evaluateDecision();
            if (audioFocus != null) {
                audioFocus.update(!decision.allowAudio, state.getVolume(), decision.shouldPlay);
            }
            final boolean effectiveMuted = audioFocus != null
                    ? audioFocus.isEffectiveMuted()
                    : !decision.allowAudio;
            final float effectiveVol = audioFocus != null
                    ? audioFocus.getEffectiveVolume()
                    : state.getVolume();

            final float resolvedScale = SceneConfig.resolveScale(
                    state.getRenderScale(),
                    surfaceWidth,
                    surfaceHeight,
                    DevicePerformanceProfile.isLowCompute(MirageVideoWallpaperService.this));
            final int renderW = SceneConfig.scaledSize(surfaceWidth, resolvedScale);
            final int renderH = SceneConfig.scaledSize(surfaceHeight, resolvedScale);
            final int cfgFps = resolveConfiguredBackendFps();
            final VideoWallpaperState.Framing framing = activeFraming();
            final SceneConfig cfg = new SceneConfig(
                    state.getSourcePath(),
                    assetsDir.getAbsolutePath(),
                    cacheDir.getAbsolutePath(),
                    cfgFps,
                    resolvedScale,
                    effectiveMuted,
                    effectiveVol,
                    framing.fillMode());

            lastParallaxTouchX = Float.NaN;
            lastParallaxTouchY = Float.NaN;
            syncParallaxConfig();
            final boolean allowWarmFirstFrame = forceRestart && !visible;
            activeSceneGeneration = sceneToken;
            pendingHiddenSceneTrim = allowWarmFirstFrame;
            sceneHost.setPaused(!decision.shouldPlay);
            sceneHost.setWarmFirstFrameWhenPaused(allowWarmFirstFrame);
            sceneHost.configure(cfg, currentSurface, renderW, renderH, mergedProps, forceRestart);
            sceneHost.setWarmFirstFrameWhenPaused(false);
            if (destroyed || sceneHost == null || !sceneHost.isRunning()) {
                activeSceneGeneration = -1;
                surfaceAttachedToBackend = false;
                pendingHiddenSceneTrim = false;
                return;
            }
            surfaceAttachedToBackend = true;
            applyParallaxFromCurrent();
            recordAppliedSource(SceneConfig.TYPE_SCENE, resolvedScale);
            applyPolicy();
            if (visible) {
                pendingHiddenSceneTrim = false;
            } else if (!allowWarmFirstFrame && activeBackend != null) {
                pendingHiddenSceneTrim = false;
                activeBackend.trimMemory(false);
            }
        }

        private void mountOrUpdateWeb(boolean sourceChanged) {
            if (!SceneEngineSupport.isWebSupported(MirageVideoWallpaperService.this)) {
                Log.w(TAG, "Web wallpaper requested without WebView support");
                return;
            }
            if (parallaxController != null) {
                parallaxController.setExternalFrameDriver(false);
            }
            if (audioFocus != null) {
                audioFocus.setExternalFocusManaged(true);
            }
            final float webScale = WebWallpaperPresentation.resolveWebRenderScale(
                    state.getRenderScale(),
                    surfaceWidth,
                    surfaceHeight,
                    DevicePerformanceProfile.isLowCompute(MirageVideoWallpaperService.this));

            if (webPresentation != null
                    && activeBackend != null
                    && SceneConfig.TYPE_WEB.equals(activeBackend.getType())
                    && webPresentation.isLive()
                    && !sourceChanged) {
                final VideoWallpaperPlaybackPolicy.Decision decision = evaluateDecision();
                if (audioFocus != null) {
                    audioFocus.update(!decision.allowAudio, state.getVolume(), decision.shouldPlay);
                }
                final boolean effectiveMuted = audioFocus != null
                        ? audioFocus.isEffectiveMuted()
                        : !decision.allowAudio;
                final float effectiveVol = audioFocus != null
                        ? audioFocus.getEffectiveVolume()
                        : state.getVolume();
                final int cfgFps = resolveConfiguredBackendFps();
                final VideoWallpaperState.Framing framing = activeFraming();
                syncParallaxConfig();
                webPresentation.setFillMode(framing.fillMode());
                webPresentation.setConfiguredFps(cfgFps);
                webPresentation.setMuted(effectiveMuted);
                webPresentation.setVolume(effectiveVol);
                webPresentation.setPaused(!decision.shouldPlay);
                webPresentation.onSurfaceChanged(
                        currentSurface, surfaceWidth, surfaceHeight, webScale);
                if (destroyed || webPresentation == null || !webPresentation.isLive()) {
                    surfaceAttachedToBackend = false;
                    return;
                }
                surfaceAttachedToBackend = true;
                applyParallaxFromCurrent();
                recordAppliedSource(SceneConfig.TYPE_WEB, webScale);
                checkAndReloadPropertiesIfNeeded(false);
                applyPolicy();
                return;
            }

            final int token = ++startGeneration;
            final Context appCtx = getApplicationContext() != null
                    ? getApplicationContext() : MirageVideoWallpaperService.this;
            final String sourcePath = state.getSourcePath();
            final String wallpaperId = state.getWallpaperId();
            final String propKey = ScenePropertyStore.sceneKey(wallpaperId, sourcePath);

            try {
                ASSET_EXECUTOR.execute(() -> {
                    final File projectFile = resolveProjectFile(sourcePath);
                    final List<ScenePropertySpec> specs =
                            ScenePropertySpec.parseProjectFile(projectFile);
                    final Map<String, String> overrides =
                            ScenePropertyStore.load(appCtx, propKey);
                    final long propRev = ScenePropertyStore.revision(appCtx, propKey);
                    mainHandler.post(() -> {
                        if (destroyed
                                || token != startGeneration
                                || !hasValidSurface()
                                || !state.hasValidSource()
                                || requiresUnlockAndLocked()
                                || !SceneConfig.TYPE_WEB.equals(state.getWallpaperType())) {
                            return;
                        }
                        configureWebPresentationNow(propKey, propRev, specs, overrides, webScale);
                    });
                });
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to schedule web wallpaper start: " + e.getMessage());
            }
        }

        private void configureWebPresentationNow(
                String propKey,
                long propRev,
                List<ScenePropertySpec> specs,
                Map<String, String> overrides,
                float webScale) {
            if (webPresentation != null && !webPresentation.isLive()) {
                webPresentation.release();
                webPresentation = null;
            }
            if (webPresentation == null) {
                webPresentation = new WebWallpaperPresentation(MirageVideoWallpaperService.this);
                webPresentation.setErrorListener(this::onRendererError);
                webPresentation.setAudioStateListener(this::applyPolicy);
            }
            final WebWallpaperPresentation currentRef = webPresentation;
            activeBackend = WallpaperBackendAdapters.forWeb(
                    currentRef, () -> webPresentation == currentRef);
            activePropKey = propKey;
            lastPropertyRevision = propRev;
            final List<ScenePropertySpec> webSpecs = specs != null ? specs : Collections.emptyList();

            final VideoWallpaperPlaybackPolicy.Decision decision = evaluateDecision();
            if (audioFocus != null) {
                audioFocus.update(!decision.allowAudio, state.getVolume(), decision.shouldPlay);
            }
            final boolean effectiveMuted = audioFocus != null
                    ? audioFocus.isEffectiveMuted()
                    : !decision.allowAudio;
            final float effectiveVol = audioFocus != null
                    ? audioFocus.getEffectiveVolume()
                    : state.getVolume();
            final int cfgFps = resolveConfiguredBackendFps();

            final VideoWallpaperState.Framing framing = activeFraming();
            syncParallaxConfig();
            webPresentation.setRenderScale(webScale);
            webPresentation.setPaused(!decision.shouldPlay);
            webPresentation.configure(
                    state.getSourcePath(),
                    cfgFps,
                    effectiveMuted,
                    effectiveVol,
                    framing.fillMode(),
                    webSpecs,
                    overrides);
            webPresentation.onSurfaceChanged(currentSurface, surfaceWidth, surfaceHeight, webScale);
            if (destroyed || webPresentation == null || !webPresentation.isLive()) {
                surfaceAttachedToBackend = false;
                return;
            }
            surfaceAttachedToBackend = true;
            applyParallaxFromCurrent();
            recordAppliedSource(SceneConfig.TYPE_WEB, webScale);
            applyPolicy();
        }

        private void checkAndReloadPropertiesIfNeeded(boolean force) {
            if (destroyed
                    || activeBackend == null
                    || activePropKey.isEmpty()
                    || requiresUnlockAndLocked()) {
                return;
            }
            final String type = state.getWallpaperType();
            if (!SceneConfig.TYPE_SCENE.equals(type) && !SceneConfig.TYPE_WEB.equals(type)) {
                return;
            }
            final long currentRev =
                    ScenePropertyStore.revision(MirageVideoWallpaperService.this, activePropKey);
            if (!force && currentRev == lastPropertyRevision) {
                return;
            }
            final int token = startGeneration;
            final String expectedPropKey = activePropKey;
            final String sourcePath = state.getSourcePath();
            final Context appCtx = getApplicationContext() != null
                    ? getApplicationContext() : MirageVideoWallpaperService.this;
            try {
                ASSET_EXECUTOR.execute(() -> {
                    final File projectFile = resolveProjectFile(sourcePath);
                    final List<ScenePropertySpec> specs =
                            ScenePropertySpec.parseProjectFile(projectFile);
                    final Map<String, String> overrides =
                            ScenePropertyStore.load(appCtx, expectedPropKey);
                    final long rev = ScenePropertyStore.revision(appCtx, expectedPropKey);
                    final Map<String, String> merged =
                            mergeDefaultAndOverrideProperties(specs, overrides);
                    mainHandler.post(() -> {
                        if (destroyed
                                || token != startGeneration
                                || !expectedPropKey.equals(activePropKey)
                                || activeBackend == null) {
                            return;
                        }
                        lastPropertyRevision = rev;
                        if (SceneConfig.TYPE_SCENE.equals(activeBackend.getType())
                                && sceneHost != null) {
                            sceneHost.setUserProperties(merged);
                        } else if (SceneConfig.TYPE_WEB.equals(activeBackend.getType())
                                && webPresentation != null) {
                            webPresentation.setUserProperties(specs, overrides);
                        }
                    });
                });
            } catch (RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
        }

        private void recordAppliedSource(String type, float scale) {
            appliedType = type;
            appliedSourcePath = state.getSourcePath();
            appliedSourceOffset = state.getVideoOffset();
            appliedSourceLength = state.getVideoLength();
            appliedRenderScale = scale;
            appliedApplyEpoch = state.getApplyEpoch();
            appliedSurface = currentSurface;
            appliedSurfaceWidth = surfaceWidth;
            appliedSurfaceHeight = surfaceHeight;
        }

        private int resolveConfiguredBackendFps() {
            final boolean lowCompute =
                    DevicePerformanceProfile.isLowCompute(MirageVideoWallpaperService.this);
            final int resolved = VideoWallpaperPlaybackPolicy.resolveBackendFps(
                    state.getWallpaperType(),
                    state.getMaxFps(),
                    resolveDisplayMaxRefreshRate(),
                    lowCompute,
                    state.isKeepFrameRate());
            return resolved > 0
                    ? resolved
                    : DevicePerformanceProfile.defaultLiveFps(MirageVideoWallpaperService.this);
        }

        private boolean isParallaxRateBoostAllowed() {
            if (state == null) {
                return false;
            }
            final boolean lowCompute =
                    DevicePerformanceProfile.isLowCompute(MirageVideoWallpaperService.this);
            final boolean powerSaveMode = OemPowerSaveDetector.isPowerSaveMode(
                    MirageVideoWallpaperService.this, powerManager);
            return VideoWallpaperPlaybackPolicy.shouldAllowParallaxRateBoost(
                    lowCompute,
                    powerSaveMode,
                    currentThermalStatus,
                    batteryThermalHot,
                    lowBatteryActive,
                    state.isKeepFrameRate());
        }

        private VideoWallpaperPlaybackPolicy.Decision evaluateDecision() {
            final boolean interactive =
                    (powerManager == null || powerManager.isInteractive())
                            && !screenOffFromBroadcast;
            final boolean keyguardLocked =
                    keyguardManager != null && keyguardManager.isKeyguardLocked();
            final boolean powerSaveMode = OemPowerSaveDetector.isPowerSaveMode(
                    MirageVideoWallpaperService.this, powerManager);
            final boolean lowCompute =
                    DevicePerformanceProfile.isLowCompute(MirageVideoWallpaperService.this);
            return VideoWallpaperPlaybackPolicy.evaluate(new VideoWallpaperPlaybackPolicy.Inputs(
                    state.hasValidSource() && !requiresUnlockAndLocked(),
                    visible,
                    hasValidSurface(),
                    interactive,
                    keyguardLocked,
                    powerSaveMode,
                    isPreview(),
                    state.isPauseOnLockScreen(),
                    state.isPauseInBatterySaver(),
                    state.isMuted(),
                    state.getMaxFps(),
                    state.getWallpaperType(),
                    resolveDisplayMaxRefreshRate(),
                    currentThermalStatus,
                    lowCompute,
                    batteryThermalHot,
                    lowBatteryActive,
                    state.isKeepFrameRate()));
        }

        private void syncParallaxConfig() {
            refreshSampleSnapshot();
            if (parallaxController != null && state != null) {
                final VideoWallpaperState.Framing framing = activeFraming();
                final int fill = framing.fillMode();
                final float anchorZoom = framing.anchorZoom();
                final float anchorX = framing.anchorX();
                final float anchorY = framing.anchorY();
                final float strength = state.getParallaxStrength();
                final float scrollStrength = state.getScrollParallaxStrength();
                final int homePages = state.getHomeScrollPages();
                final int anchorPage = state.getAnchorPage();
                final boolean fillOrStrengthOrPagesChanged =
                        (fill != lastParallaxFillMode)
                                || Float.compare(anchorZoom, lastParallaxAnchorZoom) != 0
                                || Float.compare(anchorX, lastParallaxAnchorX) != 0
                                || Float.compare(anchorY, lastParallaxAnchorY) != 0
                                || Float.compare(strength, lastParallaxStrength) != 0
                                || Float.compare(scrollStrength, lastParallaxScrollStrength) != 0
                                || (homePages != lastParallaxHomeScrollPages)
                                || (anchorPage != lastParallaxAnchorPage);
                lastParallaxFillMode = fill;
                lastParallaxAnchorZoom = anchorZoom;
                lastParallaxAnchorX = anchorX;
                lastParallaxAnchorY = anchorY;
                lastParallaxStrength = strength;
                lastParallaxScrollStrength = scrollStrength;
                lastParallaxHomeScrollPages = homePages;
                lastParallaxAnchorPage = anchorPage;
                parallaxController.configure(
                        state.getParallaxMode(),
                        strength,
                        scrollStrength,
                        homePages,
                        anchorPage,
                        isPreview());
                if (fillOrStrengthOrPagesChanged) {
                    parallaxController.forceDispatch();
                }
            }
        }

        private void applyParallaxFromCurrent() {
            if (parallaxController != null) {
                applyParallaxToActiveBackend(
                        parallaxController.currentPositionX(),
                        parallaxController.currentPositionY());
            }
        }

        private void applyParallaxToActiveBackend(float rawCursorX, float rawCursorY) {
            if (destroyed || activeBackend == null || state == null || parallaxController == null) {
                return;
            }
            final float surfaceAspect = (surfaceWidth > 0 && surfaceHeight > 0)
                    ? ((float) surfaceWidth / (float) surfaceHeight)
                    : 0.0f;
            final float contentAspect = activeBackend.getContentAspect();
            final boolean scrollObserved =
                    !isPreview() && parallaxController.isScrollMovementObserved();
            final VideoWallpaperState.Framing framing = activeFraming();
            final float zoom = WallpaperParallaxController.computeEffectiveZoom(
                    parallaxController.getParallaxMode(),
                    parallaxController.getParallaxStrength(),
                    parallaxController.getScrollParallaxStrength(),
                    framing.fillMode(),
                    contentAspect,
                    surfaceAspect,
                    scrollObserved,
                    framing.anchorZoom());
            WallpaperParallaxController.computeScaledViewportPosition(
                    parallaxController.getParallaxMode(),
                    isPreview(),
                    parallaxController.effectiveScrollX(),
                    parallaxController.currentScrollStep(),
                    scrollObserved,
                    parallaxController.currentGyroX(),
                    parallaxController.currentGyroY(),
                    parallaxController.getParallaxStrength(),
                    framing.fillMode(),
                    contentAspect,
                    surfaceAspect,
                    zoom,
                    framing.anchorX(),
                    framing.anchorY(),
                    parallaxController.currentHomeOffset(),
                    parallaxController.getScrollParallaxStrength(),
                    scaledPanScratch);
            activeBackend.setViewport(zoom, scaledPanScratch[0], scaledPanScratch[1]);

            if (SceneConfig.TYPE_SCENE.equals(activeBackend.getType())
                    && sceneHost != null
                    && sceneHost.isRunning()
                    && !touchPointerActive
                    && (SystemClock.uptimeMillis() - lastTouchEndMs) >= PARALLAX_CURSOR_TOUCH_COOLDOWN_MS) {
                final float cx = Math.max(0.0f, Math.min(1.0f, rawCursorX));
                final float cy = Math.max(0.0f, Math.min(1.0f, rawCursorY));
                if (Float.isNaN(lastParallaxTouchX)
                        || Math.abs(cx - lastParallaxTouchX) >= PARALLAX_CURSOR_EPS
                        || Math.abs(cy - lastParallaxTouchY) >= PARALLAX_CURSOR_EPS) {
                    lastParallaxTouchX = cx;
                    lastParallaxTouchY = cy;
                    sceneHost.touch(cx, cy, MotionEvent.ACTION_MOVE);
                }
            }
        }

        private void applyPolicy() {
            if (destroyed) {
                return;
            }
            final VideoWallpaperPlaybackPolicy.Decision decision = evaluateDecision();
            final boolean allowParallaxBoost = isParallaxRateBoostAllowed();
            if (!decision.shouldPlay || !allowParallaxBoost) {
                mainHandler.removeCallbacks(clearParallaxBoostRunnable);
                parallaxRateBoostActive = false;
            }
            if (audioFocus != null) {
                audioFocus.update(!decision.allowAudio, state.getVolume(), decision.shouldPlay);
            }
            if (activeBackend != null) {
                final boolean effectiveMuted = audioFocus != null
                        ? audioFocus.isEffectiveMuted()
                        : !decision.allowAudio;
                final float effectiveVol = audioFocus != null
                        ? audioFocus.getEffectiveVolume()
                        : state.getVolume();
                int targetBackendFps = decision.effectiveMaxFps;
                if (parallaxRateBoostActive
                        && allowParallaxBoost
                        && decision.shouldPlay
                        && SceneConfig.TYPE_SCENE.equals(activeBackend.getType())
                        && sampleActiveDisplayHz > 60.5f
                        && decision.effectiveMaxFps > 0
                        && decision.effectiveMaxFps < Math.round(sampleActiveDisplayHz)) {
                    targetBackendFps = SceneConfig.clampFps(Math.round(sampleActiveDisplayHz));
                }
                if (targetBackendFps > 0
                        || SceneConfig.TYPE_VIDEO.equals(activeBackend.getType())) {
                    activeBackend.setFps(targetBackendFps);
                }
                activeBackend.setMuted(effectiveMuted);
                activeBackend.setVolume(effectiveVol);
                activeBackend.setPaused(!decision.shouldPlay);
            }
            syncParallaxConfig();
            if (parallaxController != null) {
                parallaxController.setActive(decision.shouldPlay && activeBackend != null);
            }
            final boolean isInteractiveAudioTarget = activeBackend != null
                    && (SceneConfig.TYPE_SCENE.equals(activeBackend.getType())
                    || SceneConfig.TYPE_WEB.equals(activeBackend.getType()));
            final boolean wantAudioViz = decision.shouldPlay
                    && state.isAudioVisualizer()
                    && isInteractiveAudioTarget
                    && activeBackend.wantsAudioSpectrum();
            if (audioVisualizer != null) {
                if (wantAudioViz) {
                    final boolean started = audioVisualizer.start();
                    activeBackend.setAudioSpectrumEnabled(started);
                } else {
                    audioVisualizer.stop();
                    if (activeBackend != null) {
                        activeBackend.setAudioSpectrumEnabled(false);
                    }
                }
            }
            if (!decision.shouldPlay) {
                mainHandler.removeCallbacks(clearParallaxBoostRunnable);
                parallaxRateBoostActive = false;
            }
            lastSteadyEffectiveMaxFps = decision.effectiveMaxFps;
            lastSteadySurfaceVoteFps = decision.surfaceVoteFps;
            applySurfaceVote(resolveSurfaceVoteFps(
                    lastSteadySurfaceVoteFps,
                    parallaxRateBoostActive && decision.shouldPlay,
                    sampleActiveDisplayHz));
            if (decision.shouldPlay && (consecutiveFailures > 0 || sceneGuardActive)) {
                scheduleStableReset();
            } else if (!decision.shouldPlay) {
                cancelStableReset();
            }
            updatePlaylistTicker(decision.shouldPlay);
        }

        private void updatePlaylistTicker(boolean shouldPlay) {
            final boolean wantTicker = !destroyed
                    && !isPreview()
                    && visible
                    && shouldPlay
                    && isUserUnlocked()
                    && playlist != null
                    && playlist.isEnabled()
                    && playlist.getEntries().size() >= 2;
            if (wantTicker) {
                if (!playlistTickScheduled) {
                    playlistTickScheduled = true;
                    mainHandler.postDelayed(playlistTickRunnable, PLAYLIST_TICK_MS);
                }
            } else {
                cancelPlaylistTicker();
            }
        }

        private void cancelPlaylistTicker() {
            if (playlistTickScheduled) {
                playlistTickScheduled = false;
                mainHandler.removeCallbacks(playlistTickRunnable);
            }
        }

        private void onPlaylistTick() {
            playlistTickScheduled = false;
            if (destroyed || isPreview() || !visible || !isUserUnlocked()) {
                return;
            }
            final VideoWallpaperPlaybackPolicy.Decision decision = evaluateDecision();
            if (!decision.shouldPlay) {
                return;
            }
            final long nowMs = System.currentTimeMillis();
            final int minuteOfDay = WallpaperPlaylist.currentMinuteOfDay();
            final int slot = (playlist != null && playlist.getMode() == WallpaperPlaylist.MODE_TIME_OF_DAY)
                    ? WallpaperPlaylist.resolveTimeOfDaySlot(
                            minuteOfDay, Math.max(1, playlist.getEntries().size()))
                    : -1;
            final boolean inNoOpBackoff = playlist != null
                    && playlist.getRevision() == playlistNoOpRevision
                    && slot == playlistNoOpSlot
                    && nowMs < playlistNoOpBackoffUntilMs;
            if (!inNoOpBackoff && WallpaperPlaylist.shouldAdvanceByTimer(
                    playlist, state.getWallpaperId(), nowMs, minuteOfDay)) {
                advancePlaylistAsync(false);
            }
            updatePlaylistTicker(decision.shouldPlay);
        }

        private void advancePlaylistAsync(boolean forceNext) {
            if (destroyed || isPreview() || !isUserUnlocked()) {
                return;
            }
            if (!playlistAdvanceInFlight.compareAndSet(false, true)) {
                return;
            }
            final Context appCtx = getApplicationContext() != null
                    ? getApplicationContext() : MirageVideoWallpaperService.this;
            final String currentId = state != null ? state.getWallpaperId() : "";
            try {
                ASSET_EXECUTOR.execute(() -> {
                    try {
                        final WallpaperPlaylist.Entry applied =
                                WallpaperPlaylist.advanceAndApply(appCtx, currentId, forceNext);
                        final WallpaperPlaylist latest = WallpaperPlaylist.load(appCtx);
                        mainHandler.post(() -> {
                            if (!destroyed) {
                                playlist = latest;
                                if (applied == null && !forceNext) {
                                    final int min = WallpaperPlaylist.currentMinuteOfDay();
                                    playlistNoOpRevision = latest.getRevision();
                                    playlistNoOpSlot = latest.getMode() == WallpaperPlaylist.MODE_TIME_OF_DAY
                                            ? WallpaperPlaylist.resolveTimeOfDaySlot(
                                                    min, Math.max(1, latest.getEntries().size()))
                                            : -1;
                                    playlistNoOpBackoffUntilMs = System.currentTimeMillis() + 60_000L;
                                } else if (applied != null) {
                                    playlistNoOpRevision = -1L;
                                    playlistNoOpSlot = -1;
                                    playlistNoOpBackoffUntilMs = 0L;
                                }
                                updatePlaylistTicker(evaluateDecision().shouldPlay);
                            }
                        });
                    } finally {
                        playlistAdvanceInFlight.set(false);
                    }
                });
            } catch (RuntimeException e) {
                playlistAdvanceInFlight.set(false);
            }
        }

        private void applySurfaceVote(int voteFps) {
            if (currentSurface == null || !currentSurface.isValid()) {
                lastVotedSurface = null;
                lastVotedFps = -1;
                return;
            }
            if (currentSurface == lastVotedSurface && voteFps == lastVotedFps) {
                return;
            }
            SurfaceFrameRate.apply(currentSurface, voteFps);
            lastVotedSurface = currentSurface;
            lastVotedFps = voteFps;
        }

        private void clearSurfaceVote() {
            if (currentSurface != null && currentSurface.isValid()) {
                SurfaceFrameRate.apply(currentSurface, 0.0f);
            }
            lastVotedSurface = null;
            lastVotedFps = -1;
        }

        private void applyEffectiveAudio(boolean effectiveMuted, float effectiveVolume) {
            if (!destroyed && activeBackend != null) {
                activeBackend.setMuted(effectiveMuted);
                activeBackend.setVolume(effectiveVolume);
            }
        }

        private void onRendererError(String reason) {
            if (destroyed) {
                return;
            }
            Log.w(TAG, "MirageVideoWallpaperService backend error: " + reason);
            cancelStableReset();
            if (!visible || !hasValidSurface() || !state.hasValidSource() || requiresUnlockAndLocked()) {
                if (activeBackend != null && !activeBackend.isRunning()) {
                    clearSceneGuard();
                    releaseAllBackends();
                }
                return;
            }
            final long delayMs =
                    VideoWallpaperPlaybackPolicy.nextRecoveryDelayMs(consecutiveFailures);
            if (delayMs < 0L) {
                Log.e(TAG, "Wallpaper recovery exhausted after repeated failures");
                releaseAllBackends();
                return;
            }
            consecutiveFailures++;
            mainHandler.removeCallbacks(retryRunnable);
            mainHandler.postDelayed(retryRunnable, delayMs);
        }

        private void performRecoveryRetry() {
            if (destroyed || !visible || !hasValidSurface()) {
                return;
            }
            reloadStateFromDisk();
            if (!state.hasValidSource() || requiresUnlockAndLocked()) {
                releaseAllBackends();
                applyPolicy();
                return;
            }
            releaseAllBackends();
            mountOrUpdateBackend(true);
        }

        private void scheduleStableReset() {
            if (!stableResetScheduled) {
                stableResetScheduled = true;
                mainHandler.postDelayed(
                        stableResetRunnable, VideoWallpaperPlaybackPolicy.STABLE_PLAYBACK_RESET_MS);
            }
        }

        private void cancelStableReset() {
            if (stableResetScheduled) {
                stableResetScheduled = false;
                mainHandler.removeCallbacks(stableResetRunnable);
            }
        }

        private void clearSceneGuard() {
            if (!sceneGuardActive) {
                return;
            }
            sceneGuardActive = false;
            final String guardKey = activeGuardKey;
            final long startedAt = sceneStartedAtElapsedMs;
            activeGuardKey = "";
            final File guardFile = SceneStartGuard.file(MirageVideoWallpaperService.this);
            try {
                ASSET_EXECUTOR.execute(() -> SceneStartGuard.clearIfMatches(guardFile, guardKey, startedAt));
            } catch (RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
        }

        private void stopOtherBackends(String keepType) {
            if (!SceneConfig.TYPE_VIDEO.equals(keepType) && videoRenderer != null) {
                surfaceAttachedToBackend = false;
                final VideoWallpaperRenderer old = videoRenderer;
                videoRenderer = null;
                if (activeBackend != null && SceneConfig.TYPE_VIDEO.equals(activeBackend.getType())) {
                    activeBackend = null;
                }
                old.release();
            }
            if (!SceneConfig.TYPE_SCENE.equals(keepType) && sceneHost != null) {
                sceneResizePending = false;
                mainHandler.removeCallbacks(sceneResizeRunnable);
                clearSceneGuard();
                surfaceAttachedToBackend = false;
                final SceneRendererHost<Surface> old = sceneHost;
                sceneHost = null;
                if (activeBackend != null && SceneConfig.TYPE_SCENE.equals(activeBackend.getType())) {
                    activeBackend = null;
                }
                old.release();
            }
            if (!SceneConfig.TYPE_WEB.equals(keepType) && webPresentation != null) {
                surfaceAttachedToBackend = false;
                final WebWallpaperPresentation old = webPresentation;
                webPresentation = null;
                if (activeBackend != null && SceneConfig.TYPE_WEB.equals(activeBackend.getType())) {
                    activeBackend = null;
                }
                old.release();
            }
        }

        private void releaseAllBackends() {
            startGeneration++;
            activeSceneGeneration = -1;
            parallaxRateBoostActive = false;
            lastSteadySurfaceVoteFps = 0;
            lastSteadyEffectiveMaxFps = 0;
            mainHandler.removeCallbacks(clearParallaxBoostRunnable);
            mainHandler.removeCallbacks(bottomHomeReturnRunnable);
            sceneResizePending = false;
            mainHandler.removeCallbacks(sceneResizeRunnable);
            cancelPendingColorNotify();
            pendingHiddenSceneTrim = false;
            appliedApplyEpoch = -1L;
            surfaceAttachedToBackend = false;
            appliedSurface = null;
            appliedSurfaceWidth = 0;
            appliedSurfaceHeight = 0;
            lastParallaxTouchX = Float.NaN;
            lastParallaxTouchY = Float.NaN;
            activeBackend = null;
            activePropKey = "";
            lastPropertyRevision = 0L;
            if (parallaxController != null) {
                parallaxController.setExternalFrameDriver(false);
                parallaxController.setActive(false);
            }
            if (audioVisualizer != null) {
                audioVisualizer.stop();
            }
            cancelPlaylistTicker();
            clearSurfaceVote();
            if (videoRenderer != null) {
                final VideoWallpaperRenderer old = videoRenderer;
                videoRenderer = null;
                old.release();
            }
            if (sceneHost != null) {
                clearSceneGuard();
                final SceneRendererHost<Surface> old = sceneHost;
                sceneHost = null;
                old.release();
            }
            if (webPresentation != null) {
                final WebWallpaperPresentation old = webPresentation;
                webPresentation = null;
                old.release();
            }
        }
    }
}
