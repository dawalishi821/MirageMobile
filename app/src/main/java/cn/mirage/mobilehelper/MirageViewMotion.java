package cn.mirage.mobilehelper;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.provider.Settings;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;

import androidx.annotation.Nullable;

import java.util.function.Consumer;

/**
 * Unified View-layer physics spring & motion helpers matching {@link MirageMotion}.
 *
 * Uses an exact closed-form damped harmonic oscillator so springs stay numerically stable across
 * 60/90/120 Hz refresh rates and preserve instantaneous velocity when interrupted mid-flight.
 */
final class MirageViewMotion {
    static final float BOUNCY_DAMPING = 0.65f;
    static final float BOUNCY_STIFFNESS = 460f;

    static final float SNAPPY_DAMPING = 0.78f;
    static final float SNAPPY_STIFFNESS = 500f;

    static final float SILKY_DAMPING = 0.96f;
    static final float SILKY_STIFFNESS = 340f;

    static final PathInterpolator SILKY_EASE = new PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f);
    private static final PathInterpolator EXIT_EASE = new PathInterpolator(0.4f, 0.0f, 1.0f, 1.0f);

    private static final float MAX_STEP_SECONDS = 1f / 20f;
    private static final float POSITION_EPSILON = 0.001f;
    private static final float VELOCITY_EPSILON = 0.005f;

    private MirageViewMotion() {}

    static boolean isReduceMotion(@Nullable Context context) {
        if (context == null) {
            return false;
        }
        return Settings.Global.getFloat(
                context.getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f) == 0f;
    }

    /**
     * Pure closed-form step of a 1D damped spring pulling {@code value} toward {@code target}.
     * Stable for any positive {@code dtSeconds}, dampingRatio &gt; 0, and stiffness &gt; 0.
     */
    record SpringStep(float value, float velocity, boolean settled) {}

    static SpringStep stepSpring(
            float value,
            float velocity,
            float target,
            float dampingRatio,
            float stiffness,
            float dtSeconds,
            float positionTolerance,
            float velocityTolerance) {
        float dt = Math.max(0f, Math.min(dtSeconds, MAX_STEP_SECONDS));
        float x0 = value - target;
        if (Math.abs(x0) <= positionTolerance && Math.abs(velocity) <= velocityTolerance) {
            return new SpringStep(target, 0f, true);
        }
        if (dt <= 0f) {
            return new SpringStep(value, velocity, false);
        }

        double omega0 = Math.sqrt(Math.max(1.0, stiffness));
        double zeta = Math.max(0.05, dampingRatio);
        double x;
        double v;
        if (zeta < 0.9999) {
            // Underdamped harmonic oscillator: smooth Q-bouncy overshoot.
            double decay = Math.exp(-zeta * omega0 * dt);
            double omegaD = omega0 * Math.sqrt(1.0 - zeta * zeta);
            double c1 = x0;
            double c2 = (velocity + zeta * omega0 * x0) / omegaD;
            double cos = Math.cos(omegaD * dt);
            double sin = Math.sin(omegaD * dt);
            x = decay * (c1 * cos + c2 * sin);
            v = decay * ((-zeta * omega0 * c1 + omegaD * c2) * cos
                    + (-zeta * omega0 * c2 - omegaD * c1) * sin);
        } else if (zeta <= 1.0001) {
            // Critically damped oscillator: fastest silky arrival with zero overshoot.
            double decay = Math.exp(-omega0 * dt);
            double c1 = x0;
            double c2 = velocity + omega0 * x0;
            x = decay * (c1 + c2 * dt);
            v = decay * (c2 - omega0 * (c1 + c2 * dt));
        } else {
            // Overdamped oscillator.
            double root = Math.sqrt(zeta * zeta - 1.0);
            double r1 = -omega0 * (zeta - root);
            double r2 = -omega0 * (zeta + root);
            double c2 = (velocity - r1 * x0) / (r2 - r1);
            double c1 = x0 - c2;
            double e1 = Math.exp(r1 * dt);
            double e2 = Math.exp(r2 * dt);
            x = c1 * e1 + c2 * e2;
            v = c1 * r1 * e1 + c2 * r2 * e2;
        }

        float nextValue = (float) (target + x);
        float nextVelocity = (float) v;
        if (Math.abs(nextValue - target) <= positionTolerance
                && Math.abs(nextVelocity) <= velocityTolerance) {
            return new SpringStep(target, 0f, true);
        }
        return new SpringStep(nextValue, nextVelocity, false);
    }

    /**
     * Frame-driven 1D physics spring controller backed by {@link Choreographer}.
     * Re-targeting while active preserves current value and velocity for seamless reversal.
     */
    static final class SpringDriver {
        private final Consumer<Float> onUpdate;
        @Nullable private Runnable onEnd;
        private final float positionTolerance;
        private final float velocityTolerance;

        private float value;
        private float velocity;
        private float target;
        private float dampingRatio = SILKY_DAMPING;
        private float stiffness = SILKY_STIFFNESS;
        private boolean running;
        private long lastFrameNanos;

        private final Choreographer.FrameCallback frameCallback = this::onFrame;

        SpringDriver(
                float initialValue,
                float positionTolerance,
                float velocityTolerance,
                Consumer<Float> onUpdate) {
            this.value = initialValue;
            this.target = initialValue;
            this.positionTolerance = Math.max(1e-5f, positionTolerance);
            this.velocityTolerance = Math.max(1e-4f, velocityTolerance);
            this.onUpdate = onUpdate;
        }

        boolean isRunning() {
            return running;
        }

        void snapTo(float newValue) {
            cancel();
            value = newValue;
            target = newValue;
            velocity = 0f;
            onUpdate.accept(value);
        }

        void animateTo(
                float newTarget,
                float damping,
                float stiff,
                boolean reduceMotion,
                @Nullable Runnable endAction) {
            this.target = newTarget;
            this.dampingRatio = damping;
            this.stiffness = stiff;
            this.onEnd = endAction;
            if (reduceMotion
                    || (Math.abs(value - newTarget) <= positionTolerance
                    && Math.abs(velocity) <= velocityTolerance)) {
                cancel();
                value = newTarget;
                velocity = 0f;
                onUpdate.accept(value);
                if (endAction != null) {
                    endAction.run();
                }
                return;
            }
            if (!running) {
                running = true;
                lastFrameNanos = 0L;
                Choreographer.getInstance().postFrameCallback(frameCallback);
            }
        }

        void cancel() {
            if (running) {
                running = false;
                Choreographer.getInstance().removeFrameCallback(frameCallback);
            }
            onEnd = null;
        }

        private void onFrame(long frameTimeNanos) {
            if (!running) {
                return;
            }
            float dt = lastFrameNanos == 0L
                    ? 1f / 60f
                    : Math.max(0.001f, (frameTimeNanos - lastFrameNanos) / 1_000_000_000f);
            lastFrameNanos = frameTimeNanos;
            SpringStep step = stepSpring(
                    value, velocity, target, dampingRatio, stiffness, dt,
                    positionTolerance, velocityTolerance);
            value = step.value();
            velocity = step.velocity();
            onUpdate.accept(value);
            if (!running) {
                return;
            }
            if (step.settled()) {
                running = false;
                Runnable end = onEnd;
                onEnd = null;
                if (end != null) {
                    end.run();
                }
            } else {
                Choreographer.getInstance().postFrameCallback(frameCallback);
            }
        }
    }

    /**
     * Drives both X and Y translation springs together on one Choreographer callback,
     * preserving momentum across rapid grid reorders or mid-flight reversals.
     */
    private static final class TranslationSpring {
        private final View view;
        private float x;
        private float vx;
        private float targetX;
        private float y;
        private float vy;
        private float targetY;
        private float damping = SNAPPY_DAMPING;
        private float stiffness = SNAPPY_STIFFNESS;
        private boolean running;
        private long lastFrameNanos;
        @Nullable private Runnable onEnd;
        private final Choreographer.FrameCallback callback = this::onFrame;

        TranslationSpring(View view) {
            this.view = view;
        }

        void animateTo(
                float toX,
                float toY,
                float damp,
                float stiff,
                boolean reduceMotion,
                @Nullable Runnable endAction) {
            this.x = view.getTranslationX();
            this.y = view.getTranslationY();
            this.targetX = toX;
            this.targetY = toY;
            this.damping = damp;
            this.stiffness = stiff;
            this.onEnd = endAction;
            if (reduceMotion
                    || (Math.abs(x - toX) <= 0.35f && Math.abs(vx) <= 2f
                    && Math.abs(y - toY) <= 0.35f && Math.abs(vy) <= 2f)) {
                cancel();
                view.setTranslationX(toX);
                view.setTranslationY(toY);
                if (endAction != null) {
                    endAction.run();
                }
                return;
            }
            if (!running) {
                running = true;
                lastFrameNanos = 0L;
                Choreographer.getInstance().postFrameCallback(callback);
            }
        }

        void cancel() {
            if (running) {
                running = false;
                Choreographer.getInstance().removeFrameCallback(callback);
            }
            vx = 0f;
            vy = 0f;
            onEnd = null;
        }

        private void onFrame(long frameTimeNanos) {
            if (!running) {
                return;
            }
            if (!view.isAttachedToWindow()) {
                cancel();
                view.setTranslationX(targetX);
                view.setTranslationY(targetY);
                return;
            }
            float dt = lastFrameNanos == 0L
                    ? 1f / 60f
                    : Math.max(0.001f, (frameTimeNanos - lastFrameNanos) / 1_000_000_000f);
            lastFrameNanos = frameTimeNanos;
            SpringStep sx = stepSpring(x, vx, targetX, damping, stiffness, dt, 0.35f, 2f);
            SpringStep sy = stepSpring(y, vy, targetY, damping, stiffness, dt, 0.35f, 2f);
            x = sx.value();
            vx = sx.velocity();
            y = sy.value();
            vy = sy.velocity();
            view.setTranslationX(x);
            view.setTranslationY(y);
            if (sx.settled() && sy.settled()) {
                running = false;
                Runnable end = onEnd;
                onEnd = null;
                if (end != null) {
                    end.run();
                }
            } else {
                Choreographer.getInstance().postFrameCallback(callback);
            }
        }
    }

    static void springScale(
            View view,
            float targetScale,
            float damping,
            float stiffness,
            @Nullable Runnable onEnd) {
        SpringDriver driver = getOrCreateScaleDriver(view);
        driver.value = view.getScaleX();
        driver.animateTo(targetScale, damping, stiffness, isReduceMotion(view.getContext()), onEnd);
    }

    static void cancelScaleSpring(@Nullable View view) {
        if (view == null) {
            return;
        }
        Object tag = view.getTag(R.id.tag_motion_scale);
        if (tag instanceof SpringDriver driver) {
            driver.cancel();
        }
    }

    static void springTranslation(
            View view,
            float targetX,
            float targetY,
            float damping,
            float stiffness,
            @Nullable Runnable onEnd) {
        TranslationSpring driver = getOrCreateTranslationDriver(view);
        driver.animateTo(targetX, targetY, damping, stiffness, isReduceMotion(view.getContext()), onEnd);
    }

    static void cancelTranslationSpring(@Nullable View view) {
        if (view == null) {
            return;
        }
        Object tag = view.getTag(R.id.tag_motion_translate);
        if (tag instanceof TranslationSpring driver) {
            driver.cancel();
        }
    }

    static void cancelVerticalPanel(@Nullable View panel) {
        if (panel == null) {
            return;
        }
        Object existing = panel.getTag(R.id.tag_motion_vertical_panel);
        if (existing instanceof ValueAnimator animator) {
            animator.cancel();
            panel.setTag(R.id.tag_motion_vertical_panel, null);
        }
        panel.animate().cancel();
    }

    static void cancelViewSprings(@Nullable View view) {
        cancelScaleSpring(view);
        cancelTranslationSpring(view);
        cancelVerticalPanel(view);
    }

    private static SpringDriver getOrCreateScaleDriver(View view) {
        Object tag = view.getTag(R.id.tag_motion_scale);
        if (tag instanceof SpringDriver existing) {
            return existing;
        }
        final SpringDriver[] ref = new SpringDriver[1];
        SpringDriver created = new SpringDriver(
                view.getScaleX(),
                POSITION_EPSILON,
                VELOCITY_EPSILON,
                scale -> {
                    if (!view.isAttachedToWindow()) {
                        SpringDriver driver = ref[0];
                        if (driver != null) {
                            driver.cancel();
                            view.setScaleX(driver.target);
                            view.setScaleY(driver.target);
                        }
                        return;
                    }
                    view.setScaleX(scale);
                    view.setScaleY(scale);
                });
        ref[0] = created;
        view.setTag(R.id.tag_motion_scale, created);
        return created;
    }

    private static TranslationSpring getOrCreateTranslationDriver(View view) {
        Object tag = view.getTag(R.id.tag_motion_translate);
        if (tag instanceof TranslationSpring existing) {
            return existing;
        }
        TranslationSpring created = new TranslationSpring(view);
        view.setTag(R.id.tag_motion_translate, created);
        return created;
    }

    /**
     * Attaches a non-consuming Q-bouncy press scale to a clickable tile/card.
     * Skips animating when {@code R.id.tag_tile_dragging} is {@code Boolean.TRUE}.
     */
    @SuppressLint("ClickableViewAccessibility")
    static void attachPressBounce(View view, float pressedScale) {
        if (Boolean.TRUE.equals(view.getTag(R.id.tag_tile_press_bounce))) {
            return;
        }
        view.setTag(R.id.tag_tile_press_bounce, Boolean.TRUE);
        view.setOnTouchListener((v, event) -> {
            if (Boolean.TRUE.equals(v.getTag(R.id.tag_tile_dragging))) {
                return false;
            }
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                springScale(v, pressedScale, SNAPPY_DAMPING, 620f, null);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                springScale(v, 1f, BOUNCY_DAMPING, BOUNCY_STIFFNESS, null);
            }
            return false;
        });
    }

    /**
     * Directional silky entrance for the workspace content viewport when switching top-level tabs.
     * Avoids zero-alpha fade so the activity background never flashes; keeps an opaque page backdrop
     * behind the sliding viewport and animates translation + subtle alpha polish.
     */
    static void animateTabEntrance(@Nullable View content, int direction) {
        if (content == null || direction == 0 || isReduceMotion(content.getContext())) {
            return;
        }
        boolean rtl = content.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        int sign = (direction > 0 ? 1 : -1) * (rtl ? -1 : 1);
        float offsetPx = SimpleScreen.dp(content.getContext(), 22) * sign;
        content.animate().cancel();
        cancelTranslationSpring(content);
        content.setAlpha(0.90f);
        content.setTranslationX(offsetPx);
        content.animate()
                .alpha(1f)
                .setDuration(170L)
                .setInterpolator(SILKY_EASE)
                .start();
        springTranslation(content, 0f, 0f, SILKY_DAMPING, 460f, null);
    }

    /**
     * Gentle in-place reveal when real page tiles replace the dark loading placeholders
     * after the directional page flip has already completed on tap.
     */
    static void animatePageContentReveal(@Nullable View grid) {
        if (grid == null) {
            return;
        }
        grid.animate().cancel();
        cancelTranslationSpring(grid);
        grid.setTranslationX(0f);
        grid.setTranslationY(0f);
        if (isReduceMotion(grid.getContext())) {
            grid.setAlpha(1f);
            return;
        }
        grid.setAlpha(0.28f);
        grid.animate()
                .alpha(1f)
                .setDuration(170L)
                .setInterpolator(SILKY_EASE)
                .start();
    }

    /**
     * Directional page transition when a Workshop/Subscribed page finishes loading.
     * {@code direction > 0}: next page (slides in from right); {@code < 0}: prev page (from left);
     * {@code 0}: filter/search refresh (gentle upward fade-in).
     */
    static void animatePageEntrance(@Nullable View grid, int direction) {
        if (grid == null) {
            return;
        }
        grid.animate().cancel();
        cancelTranslationSpring(grid);
        if (isReduceMotion(grid.getContext())) {
            grid.setAlpha(1f);
            grid.setTranslationX(0f);
            grid.setTranslationY(0f);
            return;
        }
        boolean rtl = grid.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        grid.setAlpha(0f);
        if (direction == 0) {
            grid.setTranslationX(0f);
            grid.setTranslationY(SimpleScreen.dp(grid.getContext(), 12));
        } else {
            int sign = (direction > 0 ? 1 : -1) * (rtl ? -1 : 1);
            grid.setTranslationX(SimpleScreen.dp(grid.getContext(), 34) * sign);
            grid.setTranslationY(0f);
        }
        grid.animate()
                .alpha(1f)
                .setDuration(200L)
                .setInterpolator(SILKY_EASE)
                .start();
        springTranslation(grid, 0f, 0f, SNAPPY_DAMPING, 420f, null);
    }

    /** Subtle silky cross-fade + upward glide when switching wallpapers inside an open inspector. */
    static void animateInspectorContentSwap(@Nullable View content) {
        if (content == null) {
            return;
        }
        content.animate().cancel();
        cancelTranslationSpring(content);
        if (isReduceMotion(content.getContext())) {
            content.setAlpha(1f);
            content.setTranslationY(0f);
            return;
        }
        content.setAlpha(0f);
        content.setTranslationY(SimpleScreen.dp(content.getContext(), 10));
        content.animate()
                .alpha(1f)
                .setDuration(190L)
                .setInterpolator(SILKY_EASE)
                .start();
        springTranslation(content, 0f, 0f, SILKY_DAMPING, 440f, null);
    }

    /** Bouncy bottom slide + scale for floating batch action bars. */
    static void animateFloatingBarVisibility(
            View bar,
            boolean visible,
            float restingTranslationY,
            @Nullable Runnable onEnd) {
        bar.animate().cancel();
        cancelViewSprings(bar);
        boolean reduce = isReduceMotion(bar.getContext());
        if (reduce) {
            bar.setVisibility(visible ? View.VISIBLE : View.GONE);
            bar.setAlpha(1f);
            bar.setScaleX(1f);
            bar.setScaleY(1f);
            bar.setTranslationY(visible ? restingTranslationY : 0f);
            if (onEnd != null) {
                onEnd.run();
            }
            return;
        }
        float travel = SimpleScreen.dp(bar.getContext(), 44);
        if (visible) {
            if (bar.getVisibility() != View.VISIBLE) {
                bar.setVisibility(View.VISIBLE);
                bar.setAlpha(0f);
                bar.setScaleX(0.94f);
                bar.setScaleY(0.94f);
                bar.setTranslationY(restingTranslationY + travel);
            }
            bar.animate()
                    .alpha(1f)
                    .setDuration(170L)
                    .setInterpolator(SILKY_EASE)
                    .start();
            springScale(bar, 1f, BOUNCY_DAMPING, BOUNCY_STIFFNESS, null);
            springTranslation(bar, 0f, restingTranslationY, BOUNCY_DAMPING, BOUNCY_STIFFNESS, onEnd);
        } else {
            if (bar.getVisibility() != View.VISIBLE) {
                if (onEnd != null) {
                    onEnd.run();
                }
                return;
            }
            bar.animate()
                    .alpha(0f)
                    .scaleX(0.95f)
                    .scaleY(0.95f)
                    .translationY(restingTranslationY + travel)
                    .setDuration(160L)
                    .setInterpolator(EXIT_EASE)
                    .withEndAction(() -> {
                        bar.setVisibility(View.GONE);
                        bar.setAlpha(1f);
                        bar.setScaleX(1f);
                        bar.setScaleY(1f);
                        bar.setTranslationY(restingTranslationY);
                        if (onEnd != null) {
                            onEnd.run();
                        }
                    })
                    .start();
        }
    }

    /** Smoothly expands/collapses a vertical inline panel (phone filter / search bar). */
    static void animateVerticalPanel(View panel, boolean expand, @Nullable Runnable onEnd) {
        cancelVerticalPanel(panel);
        ViewGroup.LayoutParams lp = panel.getLayoutParams();
        if (lp == null || isReduceMotion(panel.getContext())) {
            if (lp != null) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                panel.setLayoutParams(lp);
            }
            panel.setAlpha(1f);
            panel.setTranslationY(0f);
            panel.setVisibility(expand ? View.VISIBLE : View.GONE);
            if (onEnd != null) {
                onEnd.run();
            }
            return;
        }

        int startH;
        int endH;
        if (expand) {
            int widthHint = panel.getWidth();
            if (widthHint <= 0 && panel.getParent() instanceof View parent) {
                widthHint = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight();
            }
            if (widthHint <= 0) {
                widthHint = panel.getResources().getDisplayMetrics().widthPixels;
            }
            panel.setVisibility(View.VISIBLE);
            int widthSpec = View.MeasureSpec.makeMeasureSpec(Math.max(1, widthHint), View.MeasureSpec.EXACTLY);
            int heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
            panel.measure(widthSpec, heightSpec);
            endH = Math.max(1, panel.getMeasuredHeight());
            startH = Math.max(0, panel.getHeight());
            if (startH >= endH && panel.getAlpha() >= 0.99f) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                panel.setLayoutParams(lp);
                if (onEnd != null) {
                    onEnd.run();
                }
                return;
            }
            lp.height = startH;
            panel.setLayoutParams(lp);
            panel.setAlpha(startH > 0 ? panel.getAlpha() : 0f);
        } else {
            if (panel.getVisibility() != View.VISIBLE) {
                if (onEnd != null) {
                    onEnd.run();
                }
                return;
            }
            startH = panel.getHeight();
            endH = 0;
            if (startH <= 0) {
                panel.setVisibility(View.GONE);
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                panel.setLayoutParams(lp);
                panel.setAlpha(1f);
                if (onEnd != null) {
                    onEnd.run();
                }
                return;
            }
        }

        ValueAnimator animator = ValueAnimator.ofInt(startH, endH);
        animator.setDuration(expand ? 240L : 200L);
        animator.setInterpolator(SILKY_EASE);
        animator.addUpdateListener(anim -> {
            lp.height = (Integer) anim.getAnimatedValue();
            panel.setLayoutParams(lp);
            float frac = anim.getAnimatedFraction();
            panel.setAlpha(expand ? Math.min(1f, frac * 1.35f) : Math.max(0f, 1f - frac * 1.25f));
        });
        animator.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override public void onAnimationCancel(Animator animation) {
                cancelled = true;
            }

            @Override public void onAnimationEnd(Animator animation) {
                if (panel.getTag(R.id.tag_motion_vertical_panel) == animator) {
                    panel.setTag(R.id.tag_motion_vertical_panel, null);
                }
                if (!cancelled) {
                    if (!expand) {
                        panel.setVisibility(View.GONE);
                    }
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    panel.setLayoutParams(lp);
                    panel.setAlpha(1f);
                    if (onEnd != null) {
                        onEnd.run();
                    }
                }
            }
        });
        panel.setTag(R.id.tag_motion_vertical_panel, animator);
        animator.start();
    }

    /**
     * Fixed-content-width clipping container for tablet left/right sliding sidebars.
     *
     * Measures its inner panel at the constant full {@code fullWidthPx} so text and controls never
     * reflow or squish while the outer container smoothly animates between {@code 0} and
     * {@code fullWidthPx}. Slides cleanly from the start edge (left sidebar) or end edge (right
     * preview inspector) in both LTR and RTL.
     */
    @SuppressLint("ViewConstructor")
    static final class SlidingPaneContainer extends ViewGroup {
        enum Edge {
            START,
            END
        }

        private final Edge edge;
        private final int fullWidthPx;
        private int currentWidthPx;

        SlidingPaneContainer(Context context, Edge edge, int fullWidthPx) {
            super(context);
            this.edge = edge;
            this.fullWidthPx = Math.max(1, fullWidthPx);
            this.currentWidthPx = 0;
            setClipChildren(true);
            setClipToPadding(true);
        }

        int fullWidthPx() {
            return fullWidthPx;
        }

        int currentWidthPx() {
            return currentWidthPx;
        }

        void setAnimatedWidthPx(int widthPx) {
            int clamped = Math.max(0, Math.min(fullWidthPx, widthPx));
            if (currentWidthPx == clamped) {
                return;
            }
            currentWidthPx = clamped;
            float progress = (float) clamped / fullWidthPx;
            if (getChildCount() > 0) {
                getChildAt(0).setAlpha(0.25f + 0.75f * progress);
            }
            ViewGroup.LayoutParams lp = getLayoutParams();
            if (lp != null && lp.width != clamped) {
                lp.width = clamped;
                setLayoutParams(lp);
            } else {
                requestLayout();
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int h = MeasureSpec.getSize(heightMeasureSpec);
            int childWSpec = MeasureSpec.makeMeasureSpec(fullWidthPx, MeasureSpec.EXACTLY);
            int childHSpec = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) {
                getChildAt(i).measure(childWSpec, childHSpec);
            }
            setMeasuredDimension(currentWidthPx, h);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int w = r - l;
            int h = b - t;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            boolean alignInnerEndToOuterEnd = (edge == Edge.START) != rtl;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                int left = alignInnerEndToOuterEnd ? (w - fullWidthPx) : 0;
                child.layout(left, 0, left + fullWidthPx, h);
            }
        }
    }
}
