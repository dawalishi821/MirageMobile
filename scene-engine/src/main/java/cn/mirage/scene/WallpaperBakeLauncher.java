package cn.mirage.scene;

import android.content.Context;
import android.content.Intent;

/**
 * Cancels background offline wallpaper baking in {@link WallpaperBakeService}.
 */
public final class WallpaperBakeLauncher {
    private WallpaperBakeLauncher() {
    }

    public static void cancelBake(Context context) {
        if (context == null) {
            return;
        }
        final Intent intent = new Intent(context, WallpaperBakeService.class);
        intent.setAction(WallpaperBakeService.ACTION_CANCEL);
        try {
            context.startService(intent);
        } catch (RuntimeException ignored) {
            // If Android disallows background startService, the service isn't running anyway.
        }
    }
}
