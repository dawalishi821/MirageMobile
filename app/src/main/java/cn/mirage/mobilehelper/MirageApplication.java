package cn.mirage.mobilehelper;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatDelegate;

import cn.mirage.scene.WebWallpaperRuntime;

public final class MirageApplication extends Application {
    private boolean steamWelcomeDismissed;
    private int startedActivities;

    private final ActivityLifecycleCallbacks visibilityObserver = new ActivityLifecycleCallbacks() {
        @Override public void onActivityStarted(Activity activity) {
            startedActivities++;
        }

        @Override public void onActivityStopped(Activity activity) {
            startedActivities--;
            // A new screen starts before the previous one stops. Only the last stopped
            // activity ends this visit; a configuration recreation is still the same visit.
            if (startedActivities == 0 && !activity.isChangingConfigurations()) {
                steamWelcomeDismissed = false;
            }
        }

        @Override public void onActivityCreated(Activity activity, Bundle state) {}
        @Override public void onActivityResumed(Activity activity) {}
        @Override public void onActivityPaused(Activity activity) {}
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
        @Override public void onActivityDestroyed(Activity activity) {}
    };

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
    boolean steamWelcomeDismissed() { return steamWelcomeDismissed; }
    void dismissSteamWelcome() { steamWelcomeDismissed = true; }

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
                case LIGHT -> AppLocale.tr("白天", "Light");
                case DARK -> AppLocale.tr("黑夜", "Dark");
            };
        }

        static Appearance current(Context context) {
            String name = preferences(context).getString("appearance", SYSTEM.name());
            for (Appearance mode : values()) if (mode.name().equals(name)) return mode;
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
