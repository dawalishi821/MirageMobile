package cn.mirage.mobilehelper;

import android.content.Context;
import android.widget.ScrollView;

import cn.mirage.scene.DevicePerformanceProfile;

final class PreviewMotion {
    static final int STANDARD_MAX_LOCAL_VIDEOS = 3;
    static final int LOW_END_MAX_LOCAL_VIDEOS = 1;
    private static final long SETTLE_DELAY_MS = 120;

    static int maxConcurrentLocalVideos(Context context, boolean inspectorVideoActive) {
        boolean lowTier = context != null && DevicePerformanceProfile.isLowEnd(context);
        return maxConcurrentLocalVideos(lowTier, inspectorVideoActive);
    }

    /**
     * Computes how many grid tiles may simultaneously run hardware-decoded {@link LocalVideoPreview}
     * players. Animated GIF/WebP tiles are decoupled from this limit and animate whenever visible.
     */
    static int maxConcurrentLocalVideos(boolean lowTier, boolean inspectorVideoActive) {
        int total = lowTier ? LOW_END_MAX_LOCAL_VIDEOS : STANDARD_MAX_LOCAL_VIDEOS;
        return Math.max(0, total - (inspectorVideoActive ? 1 : 0));
    }
    private final ScrollView scroll;
    private final Runnable update;
    private final Runnable frame = this::runFrame;
    private final Runnable settled = this::settle;
    private boolean scheduled;
    private boolean scrolling;

    PreviewMotion(ScrollView scroll, Runnable update) {
        this.scroll = scroll;
        this.update = update;
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            scrolling = true;
            scroll.removeCallbacks(settled);
            scroll.postDelayed(settled, SETTLE_DELAY_MS);
            schedule();
        });
        scroll.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> schedule());
    }

    boolean scrolling() { return scrolling; }

    void schedule() {
        if (scheduled) {
            return;
        }
        scheduled = true;
        scroll.postOnAnimation(frame);
    }

    void reset() {
        scroll.removeCallbacks(frame);
        scroll.removeCallbacks(settled);
        scheduled = false;
        scrolling = false;
    }

    private void runFrame() {
        scheduled = false;
        update.run();
    }

    private void settle() {
        scrolling = false;
        schedule();
    }
}
