package cn.mirage.mobilehelper;

import android.widget.ScrollView;

final class PreviewMotion {
    static final int ANIMATION_BUDGET = 4;
    private static final long SETTLE_DELAY_MS = 120;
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
