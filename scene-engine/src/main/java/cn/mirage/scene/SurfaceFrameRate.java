package cn.mirage.scene;

import android.os.Build;
import android.view.Surface;

/**
 * Hints Android's SurfaceFlinger/LTPO display scheduler with the wallpaper's active target frame
 * rate so high-refresh panels keep 60/90/120 Hz instead of dropping idle surfaces to 30 Hz, and
 * releases the vote ({@code 0f}) when paused.
 */
final class SurfaceFrameRate {
    private SurfaceFrameRate() {}

    /**
     * Computes the explicit SurfaceFlinger refresh-rate vote for a wallpaper or preview surface.
     * Votes {@code 0} (clear) when paused or targeting &lt;= 60 fps so a background wallpaper never
     * pulls a 90/120/185 Hz launcher down to 60 Hz; votes the target rate only when requesting
     * high refresh (&gt; 60 fps) so LTPO/OEM schedulers lift the panel to 90/120+ Hz.
     */
    static int wallpaperVoteFps(boolean paused, int steadyTargetFps) {
        if (paused || steadyTargetFps <= 60) {
            return 0;
        }
        return Math.min(steadyTargetFps, SceneConfig.MAX_FPS);
    }

    static void apply(Surface surface, float frameRate) {
        if (surface == null || !surface.isValid()) {
            return;
        }
        final float rate = (Float.isFinite(frameRate) && frameRate > 0.0f)
                ? Math.min(frameRate, SceneConfig.MAX_FPS)
                : 0.0f;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                        rate,
                        Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                        Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                surface.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
    }
}
