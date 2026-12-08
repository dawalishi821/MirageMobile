package cn.mirage.scene;

import android.app.Activity;
import android.app.Application;
import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Queries live wallpaper support/status and launches Android's live wallpaper picker.
 */
public final class VideoWallpaperLauncher {
    private static final long SILENT_REJECT_THRESHOLD_MS = 450L;
    private static final long FALLBACK_OBSERVER_TIMEOUT_MS = 2_000L;
    private static final AtomicReference<Runnable> ACTIVE_FALLBACK_CANCEL = new AtomicReference<>();

    private VideoWallpaperLauncher() {}

    public static ComponentName serviceComponent(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("Context must not be null");
        }
        final Context app = context.getApplicationContext();
        final Context target = app != null ? app : context;
        return new ComponentName(target, MirageVideoWallpaperService.class);
    }

    public static boolean isLiveWallpaperSupported(Context context) {
        if (context == null) {
            return false;
        }
        final PackageManager pm = context.getPackageManager();
        if (pm == null || !pm.hasSystemFeature(PackageManager.FEATURE_LIVE_WALLPAPER)) {
            return false;
        }
        try {
            final WallpaperManager wm = WallpaperManager.getInstance(context);
            return wm != null && wm.isWallpaperSupported() && wm.isSetWallpaperAllowed();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static boolean isMirageVideoWallpaperActive(Context context) {
        if (context == null) {
            return false;
        }
        try {
            final WallpaperManager wm = WallpaperManager.getInstance(context);
            if (wm == null) {
                return false;
            }
            final WallpaperInfo info = wm.getWallpaperInfo();
            return info != null && serviceComponent(context).equals(info.getComponent());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static boolean openLiveWallpaperPicker(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        final Intent direct = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                .putExtra(
                        WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                        serviceComponent(activity));
        Runnable cancelWatcher = null;
        boolean started = false;
        try {
            cancelWatcher = watchForSilentDirectPickerRejection(activity);
            activity.startActivity(direct);
            started = true;
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) {
            if (cancelWatcher != null) {
                cancelWatcher.run();
                cancelWatcher = null;
            }
            return openLiveWallpaperChooser(activity, false);
        } finally {
            if (!started && cancelWatcher != null) {
                cancelWatcher.run();
            }
        }
    }

    private static boolean openLiveWallpaperChooser(Activity activity, boolean showHint) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        final Intent chooser = new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER);
        try {
            activity.startActivity(chooser);
            if (showHint) {
                Toast.makeText(
                        activity,
                        SceneLocale.tr(
                                "请在列表中选择「Mirage 动态壁纸」",
                                "Select \"Mirage Live Wallpaper\" from the list"),
                        Toast.LENGTH_SHORT).show();
            }
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(
                    activity,
                    SceneLocale.tr(
                            "当前系统未提供动态壁纸选择器",
                            "System live wallpaper picker is unavailable on this device"),
                    Toast.LENGTH_LONG).show();
            return false;
        }
    }

    /**
     * Some OEM ROMs (e.g., Xiaomi HyperOS / Android 17) accept {@code ACTION_CHANGE_LIVE_WALLPAPER}
     * without throwing, then immediately finish {@code LiveWallpaperChange} in {@code onCreate}
     * with "No permission to change wall paper". Detecting an immediate bounce-back to the caller
     * within {@link #SILENT_REJECT_THRESHOLD_MS} lets us fall back seamlessly to
     * {@code ACTION_LIVE_WALLPAPER_CHOOSER}.
     */
    private static Runnable watchForSilentDirectPickerRejection(Activity activity) {
        final Application app = activity.getApplication();
        if (app == null) {
            return () -> {};
        }
        final long launchedAtMs = SystemClock.elapsedRealtime();
        final WeakReference<Activity> activityRef = new WeakReference<>(activity);
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final AtomicBoolean done = new AtomicBoolean(false);
        final AtomicBoolean sawPause = new AtomicBoolean(false);
        final Application.ActivityLifecycleCallbacks[] holder =
                new Application.ActivityLifecycleCallbacks[1];
        final Runnable[] cancelRef = new Runnable[1];
        final Runnable cleanup = () -> {
            if (done.compareAndSet(false, true)) {
                ACTIVE_FALLBACK_CANCEL.compareAndSet(cancelRef[0], null);
                if (holder[0] != null) {
                    app.unregisterActivityLifecycleCallbacks(holder[0]);
                }
            }
        };
        cancelRef[0] = () -> {
            mainHandler.removeCallbacks(cleanup);
            cleanup.run();
        };
        holder[0] = new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(@NonNull Activity a, @Nullable Bundle b) {}

            @Override
            public void onActivityStarted(@NonNull Activity a) {}

            @Override
            public void onActivityResumed(@NonNull Activity a) {
                if (a != activityRef.get() || !sawPause.get()) {
                    return;
                }
                final long elapsed = SystemClock.elapsedRealtime() - launchedAtMs;
                mainHandler.removeCallbacks(cleanup);
                cleanup.run();
                if (elapsed <= SILENT_REJECT_THRESHOLD_MS
                        && !a.isFinishing()
                        && !a.isDestroyed()) {
                    mainHandler.post(() -> openLiveWallpaperChooser(a, true));
                }
            }

            @Override
            public void onActivityPaused(@NonNull Activity a) {
                if (a == activityRef.get()) {
                    sawPause.set(true);
                }
            }

            @Override
            public void onActivityStopped(@NonNull Activity a) {}

            @Override
            public void onActivitySaveInstanceState(@NonNull Activity a, @NonNull Bundle out) {}

            @Override
            public void onActivityDestroyed(@NonNull Activity a) {
                if (a == activityRef.get()) {
                    mainHandler.removeCallbacks(cleanup);
                    cleanup.run();
                }
            }
        };
        app.registerActivityLifecycleCallbacks(holder[0]);
        final Runnable previous = ACTIVE_FALLBACK_CANCEL.getAndSet(cancelRef[0]);
        if (previous != null) {
            previous.run();
        }
        mainHandler.postDelayed(cleanup, FALLBACK_OBSERVER_TIMEOUT_MS);
        return cancelRef[0];
    }
}
