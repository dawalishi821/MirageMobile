package cn.mirage.mobilehelper;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatDelegate;

import cn.mirage.scene.DevicePerformanceProfile;
import cn.mirage.scene.WebWallpaperRuntime;

public final class MirageApplication extends Application {
    private boolean steamWelcomeDismissed;
    private volatile int startedActivities;
    private boolean pendingForegroundActions = true;
    private MainProcessIdleExit mainProcessIdleExit;

    private final ActivityLifecycleCallbacks visibilityObserver = new ActivityLifecycleCallbacks() {
        @Override public void onActivityStarted(Activity activity) {
            startedActivities++;
            if (mainProcessIdleExit != null) {
                mainProcessIdleExit.onForegroundEntered();
            }
        }

        @Override public void onActivityStopped(Activity activity) {
            startedActivities = Math.max(0, startedActivities - 1);
            // A new screen starts before the previous one stops. Only the last stopped
            // activity ends this visit; a configuration recreation is still the same visit.
            if (startedActivities == 0 && !activity.isChangingConfigurations()) {
                pendingForegroundActions = true;
                if (mainProcessIdleExit != null) {
                    mainProcessIdleExit.onBackgroundEntered();
                }
            }
        }

        @Override public void onActivityCreated(Activity activity, Bundle state) {}

        @Override public void onActivityResumed(Activity activity) {
            if (!pendingForegroundActions) {
                return;
            }
            if (activity instanceof VideoWallpaperSettingsActivity
                    || activity instanceof VideoWallpaperAdvancedSettingsActivity) {
                // Launched from Android's live wallpaper picker; keep pending if the user later opens the main app.
                return;
            }
            pendingForegroundActions = false;
            retryBatchDownloads();
            if (isAutoPeerSyncEntryActivity(activity)) {
                PeerSyncService.ensureAutoDiscoveryStarted(activity);
            }
        }

        @Override public void onActivityPaused(Activity activity) {}
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
        @Override public void onActivityDestroyed(Activity activity) {}
    };

    private static boolean isAutoPeerSyncEntryActivity(Activity activity) {
        return activity instanceof SimpleScreen
                && !(activity instanceof OfficialTransferActivity)
                && !(activity instanceof VideoWallpaperSettingsActivity)
                && !(activity instanceof VideoWallpaperAdvancedSettingsActivity)
                && !(activity instanceof ConnectionModeActivity);
    }

    @Override public void onCreate() {
        super.onCreate();
        if (isWallpaperProcess(Application.getProcessName())) {
            // :wallpaper runs with directBootAware=true and must never touch CE storage,
            // WebView data directories, Compose UI, or Steam initialization.
            return;
        }
        AppLocale.init(this);
        // Must run before any WebView exists in this process (isolates :scene / :scene_preview / :scene_bake data).
        WebWallpaperRuntime.ensureInitialized(this);
        if (!isMainProcess()) {
            // :scene (preview), :scene_preview (offscreen bake preview), and :scene_bake host no AppCompat UI. Skipping
            // the UI bootstrap keeps process restarts fast and lean.
            return;
        }
        DevicePerformanceProfile.getTier(this);
        WorkshopImages.configureForDevice(this);
        mainProcessIdleExit = MainProcessIdleExit.forApplication(this);
        mainProcessIdleExit.onProcessCreated();
        WorkshopTasks.recoverCleanups(this);
        registerActivityLifecycleCallbacks(visibilityObserver);
        AppCompatDelegate.setDefaultNightMode(Appearance.current(this).nightMode);
        AppUpdater.get(this).cleanupStalePackagesAsync();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!isWallpaperProcess(Application.getProcessName())) {
            AppLocale.syncFromContext(this);
        }
    }

    static boolean isWallpaperProcess(String processName) {
        return processName != null && (":wallpaper".equals(processName) || processName.endsWith(":wallpaper"));
    }

    private boolean isMainProcess() {
        String process = Application.getProcessName();
        return process != null && process.equals(getPackageName());
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_UI_HIDDEN && isMainProcess()) {
            WorkshopImages.trimMemory();
        }
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        if (isMainProcess()) {
            WorkshopImages.trimMemory();
        }
    }

    boolean foreground() { return startedActivities > 0; }

    // This observer only runs in the main process. The original WorkshopActivity need not survive.
    void retryBatchDownloads() {
        if (!foreground() || !WorkshopConsent.isEnabled(this) || !WorkshopTasks.hasDeferredBatch(this)) {
            return;
        }
        SteamRuntime steam = SteamRuntime.get(this);
        MainProcessIdleExit.executeTrackedQuietly(steam.disk, () -> {
            if (!foreground() || !WorkshopConsent.isEnabled(this)
                    || WorkshopService.running(WorkshopTasks.Queue.DOWNLOAD)) {
                return;
            }
            boolean direct = new DirectWorkshop(this).modeEnabled();
            if (!direct && (steam.authenticating || steam.loggingOut
                    || (!steam.core.loggedIn() && !steam.hasSavedLogin()))) {
                // Session restoration already schedules Steam downloads on success.
                return;
            }
            String key = WorkshopTasks.pendingBatchKey(WorkshopTasks.taskPreferences(this), direct);
            if (key != null && foreground()) {
                WorkshopService.startBatch(this, key, direct);
            }
        });
    }

    /** "Later" on the Steam welcome card is remembered across launches; Settings keeps the sign-in entry. */
    boolean steamWelcomeDismissed() {
        return steamWelcomeDismissed
                || getSharedPreferences("display-settings", MODE_PRIVATE).getBoolean("steam_welcome_dismissed", false);
    }
    void dismissSteamWelcome() {
        steamWelcomeDismissed = true;
        getSharedPreferences("display-settings", MODE_PRIVATE)
                .edit()
                .putBoolean("steam_welcome_dismissed", true)
                .apply();
    }

    private static final String DISPLAY_SETTINGS_PREFS = "display-settings";
    private static final String KEY_ANIMATED_LIST_PREVIEWS = "animated_list_previews";

    static boolean isAnimatedListPreviewsEnabled(Context context) {
        if (context == null) {
            return true;
        }
        return context.getSharedPreferences(DISPLAY_SETTINGS_PREFS, MODE_PRIVATE)
                .getBoolean(KEY_ANIMATED_LIST_PREVIEWS, true);
    }

    static void setAnimatedListPreviewsEnabled(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        context.getSharedPreferences(DISPLAY_SETTINGS_PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ANIMATED_LIST_PREVIEWS, enabled)
                .apply();
    }

    enum Appearance {
        SYSTEM(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
        LIGHT(AppCompatDelegate.MODE_NIGHT_NO),
        DARK(AppCompatDelegate.MODE_NIGHT_YES);

        final int nightMode;

        Appearance(int nightMode) {
            this.nightMode = nightMode;
        }

        String label() {
            return switch (this) {
                case SYSTEM -> AppLocale.tr("跟随系统", "Follow system");
                case LIGHT -> AppLocale.tr("浅色", "Light");
                case DARK -> AppLocale.tr("深色", "Dark");
            };
        }

        static Appearance current(Context context) {
            String name = preferences(context).getString("appearance", SYSTEM.name());
            for (Appearance mode : values()) {
                if (mode.name().equals(name)) {
                    return mode;
                }
            }
            return SYSTEM;
        }

        void select(Context context) {
            preferences(context).edit().putString("appearance", name()).apply();
            AppCompatDelegate.setDefaultNightMode(nightMode);
        }

        private static SharedPreferences preferences(Context context) {
            return context.getSharedPreferences("display-settings", Context.MODE_PRIVATE);
        }
    }
}
