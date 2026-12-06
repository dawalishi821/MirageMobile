package cn.mirage.scene;

import android.app.Activity;
import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.widget.Toast;

/**
 * Queries live wallpaper support/status and launches Android's live wallpaper picker.
 */
public final class VideoWallpaperLauncher {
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
        try {
            activity.startActivity(direct);
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) {
            final Intent chooser = new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER);
            try {
                activity.startActivity(chooser);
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
    }
}
