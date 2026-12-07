package cn.mirage.scene;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;

/**
 * Coordinates home-screen scroll parallax (animated whole-page flips for OEM touch-mirror
 * launchers and smoothed native {@code onOffsetsChanged}), optional gyroscope motion parallax,
 * and custom user framing anchors across {@code video}, {@code scene}, and {@code web} backends.
 */
final class WallpaperParallaxController implements SensorEventListener {
    interface PositionListener {
        void onPosition(float panX, float panY);
    }

    interface AnimationListener {
        void onParallaxAnimationStarted();

        void onParallaxAnimationSettled();
    }

    static final class SampledState {
        int parallaxMode;
        float parallaxStrength;
        float scrollParallaxStrength;
        boolean isPreview;
        float scrollX;
        float scrollStep;
        float homeOffset;
        boolean scrollObserved;
        float gyroX;
        float gyroY;
        boolean animating;
    }

    static final float GYRO_DEADZONE_RAD_S = 0.015f;
    static final float GYRO_GAIN = 0.55f;
    static final float RECENTER_TAU_SEC = 1.6f;
    static final float SMOOTH_TAU_SEC = 0.07f;
    static final float MAX_GYRO_OFFSET = 0.5f;
    static final float RESIDUAL_SNAP_EPS = 1e-4f;
    static final float MIN_DT_SEC = 0.001f;
    static final float MAX_DT_SEC = 0.1f;
    static final float DISPATCH_EPS = 0.0001f;
    private static final int GYRO_SAMPLING_PERIOD_US = 20_000;
    private static final float MAX_PARALLAX_ZOOM = 1.40f;
    private static final float MAX_SCROLL_OVERSCAN_ZOOM = 1.50f;

    /**
     * Pure page-stepped scroll animator:
     * <ul>
     *   <li>On OEM launchers that mirror desktop touches while holding {@code xOffset} constant,
     *       horizontal swipes trigger discrete whole-page transitions interpolated with a silky
     *       cubic ease-out curve instead of binding position 1:1 to finger distance.</li>
     *   <li>When real launcher {@code onOffsetsChanged} telemetry arrives, transitions are
     *       smoothed seamlessly for both continuous 60Hz feeds and discrete page snaps.</li>
     * </ul>
     */
    static final class PageScrollAnimator {
        static final int DEFAULT_VIRTUAL_PAGES = 3;
        static final int MIN_VIRTUAL_PAGES = 2;
        static final int MAX_VIRTUAL_PAGES = 9;
        static final float PAGE_FLIP_DURATION_SEC = 0.30f;
        static final float NATIVE_JUMP_DURATION_SEC = 0.26f;
        static final float NATIVE_SMOOTH_TAU_SEC = 0.035f;
        static final float NATIVE_JUMP_THRESHOLD = 0.12f;
        static final float SETTLE_EPS = 0.0001f;
        static final float EDGE_GUARD_FRACTION = 0.04f;
        static final float BOTTOM_GUARD_FRACTION = 0.06f;
        static final float SLOP_WIDTH_FRACTION = 0.015f;
        static final float HORIZONTAL_LOCK_RATIO = 1.2f;
        static final float SWIPE_TRIGGER_DISTANCE_FRACTION = 0.08f;
        static final float FLING_MIN_DISTANCE_FRACTION = 0.04f;
        static final float FLING_VELOCITY_WIDTHS_PER_SEC = 0.65f;
        static final float EARLY_COMMIT_DISTANCE_FRACTION = 0.14f;
        static final float FAST_EARLY_COMMIT_DISTANCE_FRACTION = 0.065f;
        static final long MAX_VELOCITY_STALE_MS = 120L;
        static final long LONG_PRESS_REJECT_MS = 380L;
        static final long ROLLBACK_WINDOW_MS = 400L;
        static final long BOTTOM_HOME_MAX_DURATION_MS = 320L;
        static final float BOTTOM_HOME_MIN_UPWARD_FRACTION = 0.05f;

        private int configuredPageCount = VideoWallpaperState.HOME_SCROLL_PAGES_AUTO;
        private int configuredAnchorPage = VideoWallpaperState.DEFAULT_ANCHOR_PAGE;
        private int launcherPageCount = 0;
        private int pageCount = DEFAULT_VIRTUAL_PAGES;
        private int homePage = 0;
        private int targetPage = 0;
        private float positionX = 0.0f;
        private float targetX = 0.0f;
        private float animStartX = 0.0f;
        private float animElapsedSec = 0.0f;
        private float animDurationSec = 0.0f;
        private boolean easeCurveActive = false;

        private boolean nativeMode = false;
        private float rawNativeOffset = 0.5f;
        private float nativeStep = 0.0f;
        private int rawNativePixelOffset = 0;
        private boolean hasNativeSample = false;
        private float firstNativeOffset = 0.5f;
        private int firstNativePixelOffset = 0;
        private int desiredWidth = 0;
        private int surfaceExtentWidth = 0;
        private boolean hasMoved = false;

        private int preGesturePage = 0;
        private float preGesturePositionX = 0.0f;
        private int lastCommitDir = 0;
        private long lastCommitTimeMs = 0L;

        private boolean tracking = false;
        private boolean horizontalLocked = false;
        private boolean gestureRejected = false;
        private boolean gestureCommitted = false;
        private float downX = 0.0f;
        private float downY = 0.0f;
        private long downTimeMs = 0L;
        private float lastX = 0.0f;
        private long lastEventTimeMs = 0L;
        private float velocityPxPerSec = 0.0f;

        private boolean bottomSwipeTracking = false;
        private float bottomDownX = 0.0f;
        private float bottomDownY = 0.0f;
        private float bottomLastX = 0.0f;
        private float bottomLastY = 0.0f;
        private long bottomDownTimeMs = 0L;
        private boolean bottomHomeGestureDetected = false;

        float pageStep() {
            return 1.0f / (pageCount - 1);
        }

        int getPageCount() {
            return pageCount;
        }

        int getHomePage() {
            return homePage;
        }

        int getAnchorPage() {
            return Math.max(0, Math.min(pageCount - 1, configuredAnchorPage));
        }

        float homeOffset() {
            return clampRange(homePage * pageStep(), 0.0f, 1.0f);
        }

        float getAnchorReferenceOffset() {
            return clampRange(getAnchorPage() * pageStep(), 0.0f, 1.0f);
        }

        int getTargetPage() {
            return targetPage;
        }

        float getPositionX() {
            return positionX;
        }

        float getTargetX() {
            return targetX;
        }

        float getNativeStep() {
            return nativeStep;
        }

        boolean isNativeMode() {
            return nativeMode;
        }

        boolean isScrollObserved() {
            return nativeMode || hasMoved;
        }

        boolean isAnimating() {
            return Math.abs(targetX - positionX) > SETTLE_EPS;
        }

        void resetToHome() {
            targetPage = homePage;
            final float h = homeOffset();
            positionX = h;
            targetX = h;
            animStartX = h;
            animElapsedSec = 0.0f;
            animDurationSec = 0.0f;
            easeCurveActive = false;
            if (!nativeMode) {
                hasMoved = false;
            }
            preGesturePage = homePage;
            preGesturePositionX = h;
            lastCommitDir = 0;
            lastCommitTimeMs = 0L;
            bottomHomeGestureDetected = false;
            clearTouchTracking();
        }

        void resetForSourceChange() {
            if (nativeMode) {
                return;
            }
            resetToHome();
        }

        int inferredPageCount(int desiredW, int surfaceW) {
            if (!hasNativeSample) {
                return 0;
            }
            if (nativeStep >= 0.05f && nativeStep < 0.999f) {
                final int pages = Math.round(1.0f / nativeStep) + 1;
                return Math.max(MIN_VIRTUAL_PAGES, Math.min(MAX_VIRTUAL_PAGES, pages));
            }
            if (nativeStep >= 0.999f
                    && nativeStep <= 1.001f
                    && desiredW > 0
                    && surfaceW > 0
                    && desiredW > surfaceW) {
                return 2;
            }
            return 0;
        }

        boolean setConfiguredPageCount(int pages) {
            configuredPageCount = VideoWallpaperState.clampHomeScrollPages(pages);
            final int nextCount = configuredPageCount > 0
                    ? configuredPageCount
                    : (launcherPageCount >= MIN_VIRTUAL_PAGES
                            ? launcherPageCount
                            : DEFAULT_VIRTUAL_PAGES);
            return applyEffectivePageCount(nextCount);
        }

        boolean setConfiguredAnchorPage(int anchorPage) {
            final int clean = VideoWallpaperState.clampAnchorPage(anchorPage);
            final int nextHome = Math.max(0, Math.min(pageCount - 1, clean));
            final boolean homeChanged = (homePage != nextHome);
            final boolean changed = (configuredAnchorPage != clean) || homeChanged;
            configuredAnchorPage = clean;
            homePage = nextHome;
            if (!nativeMode && (!hasMoved || homeChanged)) {
                final float h = homeOffset();
                targetPage = homePage;
                preGesturePage = homePage;
                positionX = h;
                targetX = h;
                animStartX = h;
                preGesturePositionX = h;
                lastCommitDir = 0;
                lastCommitTimeMs = 0L;
                easeCurveActive = false;
            }
            return changed;
        }

        boolean adoptLauncherGeometry(int inferredPages) {
            if (inferredPages < MIN_VIRTUAL_PAGES || inferredPages > MAX_VIRTUAL_PAGES) {
                return false;
            }
            launcherPageCount = inferredPages;
            if (configuredPageCount > 0) {
                return false;
            }
            boolean changed = applyEffectivePageCount(inferredPages);
            final int desiredHome = Math.max(0, Math.min(pageCount - 1, configuredAnchorPage));
            if (homePage != desiredHome) {
                homePage = desiredHome;
                changed = true;
            }
            if (!nativeMode && !hasMoved) {
                final float snapped = homeOffset();
                if (targetPage != homePage || Math.abs(positionX - snapped) > SETTLE_EPS) {
                    changed = true;
                }
                targetPage = homePage;
                preGesturePage = homePage;
                positionX = snapped;
                targetX = snapped;
                animStartX = snapped;
                preGesturePositionX = snapped;
                lastCommitDir = 0;
                lastCommitTimeMs = 0L;
                easeCurveActive = false;
            }
            return changed;
        }

        boolean applyEffectivePageCount(int nextCount) {
            final int clamped = Math.max(MIN_VIRTUAL_PAGES, Math.min(MAX_VIRTUAL_PAGES, nextCount));
            if (clamped == pageCount) {
                return false;
            }
            final int prevPage = targetPage;
            final int prevMax = pageCount - 1;
            pageCount = clamped;
            homePage = Math.max(0, Math.min(pageCount - 1, configuredAnchorPage));
            if (nativeMode) {
                targetPage = Math.max(
                        0, Math.min(pageCount - 1, Math.round(clampRange(targetX, 0.0f, 1.0f) / pageStep())));
            } else {
                final int newPage = hasMoved
                        ? Math.max(0, Math.min(pageCount - 1, Math.round((float) prevPage * (pageCount - 1) / prevMax)))
                        : homePage;
                targetPage = newPage;
                preGesturePage = newPage;
                final float snapped = clampRange(newPage * pageStep(), 0.0f, 1.0f);
                positionX = snapped;
                targetX = snapped;
                animStartX = snapped;
                preGesturePositionX = snapped;
                lastCommitDir = 0;
                lastCommitTimeMs = 0L;
                easeCurveActive = false;
            }
            return true;
        }

        boolean onDesiredSizeChanged(int desiredW, int surfaceW) {
            this.desiredWidth = Math.max(0, desiredW);
            this.surfaceExtentWidth = Math.max(0, surfaceW);
            if (!nativeMode
                    && desiredWidth > 0
                    && surfaceExtentWidth > 0
                    && desiredWidth <= surfaceExtentWidth
                    && (nativeStep <= 0.0f || nativeStep >= 1.0f)
                    && (rawNativeOffset <= 0.001f || rawNativeOffset >= 0.999f)
                    && rawNativePixelOffset == 0) {
                firstNativeOffset = rawNativeOffset;
                firstNativePixelOffset = rawNativePixelOffset;
            }
            final int inferred = inferredPageCount(desiredWidth, surfaceExtentWidth);
            return inferred >= MIN_VIRTUAL_PAGES
                    && adoptLauncherGeometry(inferred);
        }

        boolean onNativeOffset(float xOffset, float xOffsetStep) {
            return onNativeOffset(xOffset, xOffsetStep, 0);
        }

        boolean onNativeOffset(float xOffset, float xOffsetStep, int xPixelOffset) {
            final float cleanStep = Float.isFinite(xOffsetStep) ? xOffsetStep : 0.0f;
            this.nativeStep = cleanStep;
            this.rawNativePixelOffset = xPixelOffset;
            if (!Float.isFinite(xOffset)) {
                return false;
            }
            final float cleanOffset = clampRange(xOffset, 0.0f, 1.0f);
            this.rawNativeOffset = cleanOffset;
            if (!hasNativeSample) {
                hasNativeSample = true;
                firstNativeOffset = cleanOffset;
                firstNativePixelOffset = xPixelOffset;
            }
            final int inferred = inferredPageCount(desiredWidth, surfaceExtentWidth);
            final boolean geometryUpdated = inferred >= MIN_VIRTUAL_PAGES
                    && adoptLauncherGeometry(inferred);

            final boolean movementNow = Math.abs(cleanOffset - firstNativeOffset) > 0.005f
                    || xPixelOffset != firstNativePixelOffset;
            if (!nativeMode && !movementNow) {
                return geometryUpdated;
            }

            final boolean enteringNative = !nativeMode;
            nativeMode = true;
            hasMoved = true;
            lastCommitDir = 0;
            lastCommitTimeMs = 0L;
            clearTouchTracking();

            if (enteringNative
                    && !isAnimating()
                    && Math.abs(positionX - homeOffset()) <= SETTLE_EPS) {
                positionX = firstNativeOffset;
                animStartX = firstNativeOffset;
                targetX = firstNativeOffset;
                easeCurveActive = false;
            }

            final float prevTarget = targetX;
            targetPage = Math.max(0, Math.min(pageCount - 1, Math.round(cleanOffset / pageStep())));
            targetX = cleanOffset;

            final float deltaFromPrevTarget = Math.abs(cleanOffset - prevTarget);
            final float deltaFromCurrentPos = Math.abs(cleanOffset - positionX);
            if (deltaFromPrevTarget > NATIVE_JUMP_THRESHOLD
                    && deltaFromCurrentPos > NATIVE_JUMP_THRESHOLD) {
                startEaseAnimation(cleanOffset, NATIVE_JUMP_DURATION_SEC);
            } else if (easeCurveActive && deltaFromPrevTarget > 0.001f
                    && deltaFromPrevTarget <= NATIVE_JUMP_THRESHOLD) {
                // Continuous launcher stream (e.g. finger dragging at 60Hz): follow smoothly.
                easeCurveActive = false;
            }
            return true;
        }

        boolean onTouchEvent(
                int actionMasked,
                float xPx,
                float yPx,
                int pointerCount,
                long eventTimeMs,
                int surfaceWidth,
                int surfaceHeight) {
            if (nativeMode || !Float.isFinite(xPx) || !Float.isFinite(yPx) || surfaceWidth <= 0) {
                return false;
            }
            switch (actionMasked) {
                case MotionEvent.ACTION_DOWN -> {
                    clearTouchTracking();
                    if (surfaceHeight > 0) {
                        final float bottomMargin =
                                Math.max(48.0f, surfaceHeight * BOTTOM_GUARD_FRACTION);
                        if (yPx > surfaceHeight - bottomMargin) {
                            gestureRejected = true;
                            bottomSwipeTracking = true;
                            bottomDownX = xPx;
                            bottomDownY = yPx;
                            bottomLastX = xPx;
                            bottomLastY = yPx;
                            bottomDownTimeMs = eventTimeMs;
                            return false;
                        }
                    }
                    final float edgeMargin = Math.max(16.0f, surfaceWidth * EDGE_GUARD_FRACTION);
                    if (xPx < edgeMargin || xPx > surfaceWidth - edgeMargin) {
                        gestureRejected = true;
                        return false;
                    }
                    tracking = true;
                    downX = xPx;
                    downY = yPx;
                    lastX = xPx;
                    downTimeMs = eventTimeMs;
                    lastEventTimeMs = eventTimeMs;
                    velocityPxPerSec = 0.0f;
                    return false;
                }
                case MotionEvent.ACTION_POINTER_DOWN -> {
                    clearTouchTracking();
                    gestureRejected = true;
                    return false;
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (bottomSwipeTracking) {
                        bottomLastX = xPx;
                        bottomLastY = yPx;
                        return false;
                    }
                    if (!tracking || gestureRejected) {
                        return false;
                    }
                    if (pointerCount > 1) {
                        clearTouchTracking();
                        gestureRejected = true;
                        return false;
                    }
                    final float totalDx = xPx - downX;
                    if (!horizontalLocked) {
                        final float slopPx = Math.max(12.0f, surfaceWidth * SLOP_WIDTH_FRACTION);
                        final float absDx = Math.abs(totalDx);
                        final float absDy = Math.abs(yPx - downY);
                        if (absDy > slopPx && absDy >= absDx) {
                            clearTouchTracking();
                            gestureRejected = true;
                            return false;
                        }
                        if (absDx <= slopPx || absDx <= absDy * HORIZONTAL_LOCK_RATIO) {
                            return false;
                        }
                        if (eventTimeMs > downTimeMs
                                && (eventTimeMs - downTimeMs) > LONG_PRESS_REJECT_MS) {
                            clearTouchTracking();
                            gestureRejected = true;
                            return false;
                        }
                        // Already at first page pushing right, or at last page pushing left:
                        // suppress out-of-bounds swipe without locking or committing.
                        if ((targetPage <= 0 && totalDx > 0.0f)
                                || (targetPage >= pageCount - 1 && totalDx < 0.0f)) {
                            lastX = xPx;
                            lastEventTimeMs = eventTimeMs;
                            return false;
                        }
                        horizontalLocked = true;
                        final long clampedDtMs = Math.max(
                                4L, Math.min(MAX_VELOCITY_STALE_MS, eventTimeMs - lastEventTimeMs));
                        velocityPxPerSec = (xPx - lastX) / (clampedDtMs / 1000.0f);
                    } else if (eventTimeMs > lastEventTimeMs) {
                        final long clampedDtMs = Math.max(
                                4L, Math.min(MAX_VELOCITY_STALE_MS, eventTimeMs - lastEventTimeMs));
                        final float instVel = (xPx - lastX) / (clampedDtMs / 1000.0f);
                        velocityPxPerSec = 0.45f * velocityPxPerSec + 0.55f * instVel;
                    }
                    lastX = xPx;
                    lastEventTimeMs = eventTimeMs;

                    // Trigger whole-page smooth transition once swipe clearly commits (never bound
                    // 1:1 to finger distance).
                    final float absTotalDx = Math.abs(totalDx);
                    final int dragDir = totalDx < 0.0f ? 1 : -1;
                    final boolean fastFlickCommit =
                            absTotalDx >= surfaceWidth * FAST_EARLY_COMMIT_DISTANCE_FRACTION
                                    && Math.abs(velocityPxPerSec)
                                            >= surfaceWidth * FLING_VELOCITY_WIDTHS_PER_SEC
                                    && (velocityPxPerSec < 0.0f ? 1 : -1) == dragDir;
                    if (!gestureCommitted
                            && (absTotalDx >= surfaceWidth * EARLY_COMMIT_DISTANCE_FRACTION
                                    || fastFlickCommit)) {
                        gestureCommitted = true;
                        return commitPageStep(dragDir, eventTimeMs);
                    }
                    return false;
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (bottomSwipeTracking) {
                        if (surfaceHeight > 0) {
                            final float endX = actionMasked == MotionEvent.ACTION_CANCEL
                                    ? bottomLastX : xPx;
                            final float endY = actionMasked == MotionEvent.ACTION_CANCEL
                                    ? bottomLastY : yPx;
                            final float upDy = bottomDownY - endY;
                            final float absDx = Math.abs(endX - bottomDownX);
                            final long dur = eventTimeMs - bottomDownTimeMs;
                            final float minUp = Math.max(
                                    48.0f, surfaceHeight * BOTTOM_HOME_MIN_UPWARD_FRACTION);
                            if (upDy >= minUp
                                    && upDy > absDx * 1.5f
                                    && dur >= 0L
                                    && dur <= BOTTOM_HOME_MAX_DURATION_MS) {
                                bottomHomeGestureDetected = true;
                            }
                        }
                        clearTouchTracking();
                        return false;
                    }
                    boolean started = false;
                    if (tracking && horizontalLocked && !gestureCommitted) {
                        // Use lastX on ACTION_CANCEL because OEM launchers often report (0, 0).
                        final float endX =
                                (actionMasked == MotionEvent.ACTION_CANCEL) ? lastX : xPx;
                        final float totalDx = endX - downX;
                        final float absDx = Math.abs(totalDx);
                        final boolean fresh = eventTimeMs >= lastEventTimeMs
                                && (eventTimeMs - lastEventTimeMs) <= MAX_VELOCITY_STALE_MS;
                        final boolean fling = fresh
                                && absDx >= surfaceWidth * FLING_MIN_DISTANCE_FRACTION
                                && Math.abs(velocityPxPerSec)
                                        >= surfaceWidth * FLING_VELOCITY_WIDTHS_PER_SEC;
                        final boolean triggered =
                                absDx >= surfaceWidth * SWIPE_TRIGGER_DISTANCE_FRACTION;
                        final int dragDir = totalDx < 0.0f ? 1 : -1;
                        if (fling) {
                            final int flingDir = velocityPxPerSec < 0.0f ? 1 : -1;
                            if (flingDir == dragDir) {
                                started = commitPageStep(flingDir, eventTimeMs);
                            }
                        } else if (triggered) {
                            started = commitPageStep(dragDir, eventTimeMs);
                        }
                    }
                    clearTouchTracking();
                    return started;
                }
                default -> {
                    return false;
                }
            }
        }

        boolean consumeBottomHomeGestureDetected() {
            final boolean detected = bottomHomeGestureDetected;
            bottomHomeGestureDetected = false;
            return detected;
        }

        boolean animateToHomePage() {
            if (nativeMode) {
                return false;
            }
            final float homeX = homeOffset();
            if (targetPage == homePage && Math.abs(positionX - homeX) <= SETTLE_EPS && !isAnimating()) {
                return false;
            }
            preGesturePage = targetPage;
            preGesturePositionX = positionX;
            targetPage = homePage;
            lastCommitDir = 0;
            lastCommitTimeMs = 0L;
            hasMoved = true;
            startEaseAnimation(homeX, PAGE_FLIP_DURATION_SEC);
            return isAnimating();
        }

        boolean rollbackRecentCommit(long nowUptimeMs) {
            return rollbackRecentCommit(nowUptimeMs, true);
        }

        boolean rollbackRecentCommit(long nowUptimeMs, boolean calibrateLeftEdgeOnRightSwipe) {
            if (nativeMode) {
                return false;
            }
            if (tracking && horizontalLocked && !gestureCommitted) {
                final int dragDir = (lastX - downX) < 0.0f ? 1 : -1;
                clearTouchTracking();
                if (calibrateLeftEdgeOnRightSwipe && dragDir < 0) {
                    calibrateCurrentAsFirstPage();
                    return true;
                }
                return false;
            }
            if (lastCommitDir == 0 || lastCommitTimeMs <= 0L) {
                return false;
            }
            final long ageMs = nowUptimeMs - lastCommitTimeMs;
            if (ageMs < 0L || ageMs > ROLLBACK_WINDOW_MS) {
                return false;
            }
            final int dir = lastCommitDir;
            lastCommitDir = 0;
            lastCommitTimeMs = 0L;
            targetPage = preGesturePage;
            final boolean moved = Math.abs(positionX - preGesturePositionX) > SETTLE_EPS
                    || Math.abs(targetX - preGesturePositionX) > SETTLE_EPS;
            positionX = preGesturePositionX;
            targetX = preGesturePositionX;
            animStartX = preGesturePositionX;
            easeCurveActive = false;
            if (calibrateLeftEdgeOnRightSwipe && dir < 0) {
                calibrateCurrentAsFirstPage();
                return true;
            }
            return moved;
        }

        private void calibrateCurrentAsFirstPage() {
            targetPage = 0;
            preGesturePage = 0;
            positionX = 0.0f;
            targetX = 0.0f;
            animStartX = 0.0f;
            preGesturePositionX = 0.0f;
            easeCurveActive = false;
            hasMoved = true;
        }

        boolean step(float dtSec) {
            if (!isAnimating()) {
                positionX = targetX;
                easeCurveActive = false;
                return false;
            }
            if (!Float.isFinite(dtSec) || dtSec <= 0.0f) {
                return true;
            }
            final float dt = Math.min(MAX_DT_SEC, dtSec);
            if (easeCurveActive && animDurationSec > 0.0f) {
                animElapsedSec += dt;
                final float u = Math.max(0.0f, Math.min(1.0f, animElapsedSec / animDurationSec));
                final float inv = 1.0f - u;
                final float eased = 1.0f - inv * inv * inv;
                positionX = clampRange(animStartX + (targetX - animStartX) * eased, 0.0f, 1.0f);
                if (u >= 1.0f || Math.abs(targetX - positionX) <= SETTLE_EPS) {
                    positionX = targetX;
                    easeCurveActive = false;
                    return false;
                }
                return true;
            }
            final float diff = targetX - positionX;
            final float alpha = 1.0f - (float) Math.exp(-dt / NATIVE_SMOOTH_TAU_SEC);
            positionX = clampRange(positionX + diff * alpha, 0.0f, 1.0f);
            if (Math.abs(targetX - positionX) <= SETTLE_EPS) {
                positionX = targetX;
                return false;
            }
            return true;
        }

        private boolean commitPageStep(int dir, long eventTimeMs) {
            final int prevPage = targetPage;
            final int nextPage = Math.max(0, Math.min(pageCount - 1, prevPage + dir));
            if (nextPage == prevPage) {
                return false;
            }
            preGesturePage = prevPage;
            preGesturePositionX = clampRange(prevPage * pageStep(), 0.0f, 1.0f);
            targetPage = nextPage;
            hasMoved = true;
            lastCommitDir = dir;
            lastCommitTimeMs = eventTimeMs;
            startEaseAnimation(clampRange(nextPage * pageStep(), 0.0f, 1.0f), PAGE_FLIP_DURATION_SEC);
            return isAnimating();
        }

        private void startEaseAnimation(float nextTargetX, float durationSec) {
            animStartX = positionX;
            targetX = clampRange(nextTargetX, 0.0f, 1.0f);
            animElapsedSec = 0.0f;
            animDurationSec = Math.max(0.05f, durationSec);
            easeCurveActive = Math.abs(targetX - animStartX) > SETTLE_EPS;
            if (!easeCurveActive) {
                positionX = targetX;
            }
        }

        private void clearTouchTracking() {
            tracking = false;
            horizontalLocked = false;
            gestureRejected = false;
            gestureCommitted = false;
            bottomSwipeTracking = false;
            velocityPxPerSec = 0.0f;
        }
    }

    static final class GyroState {
        float targetX;
        float targetY;
        float smoothedX;
        float smoothedY;
        private final float[] remapped = new float[2];

        void reset() {
            targetX = 0.0f;
            targetY = 0.0f;
            smoothedX = 0.0f;
            smoothedY = 0.0f;
        }

        void step(
                float rawWx,
                float rawWy,
                float dtSec,
                int surfaceRotation,
                float strength) {
            float wx = Float.isFinite(rawWx) ? rawWx : 0.0f;
            float wy = Float.isFinite(rawWy) ? rawWy : 0.0f;
            if (Math.abs(wx) < GYRO_DEADZONE_RAD_S) {
                wx = 0.0f;
            }
            if (Math.abs(wy) < GYRO_DEADZONE_RAD_S) {
                wy = 0.0f;
            }
            final float dt = Float.isFinite(dtSec)
                    ? Math.max(MIN_DT_SEC, Math.min(MAX_DT_SEC, dtSec))
                    : MIN_DT_SEC;
            final float safeStrength = VideoWallpaperState.clampParallaxStrength(strength);

            remapGyroForRotation(wx, wy, surfaceRotation, remapped);

            targetX = clampRange(
                    targetX + remapped[0] * GYRO_GAIN * safeStrength * dt,
                    -MAX_GYRO_OFFSET,
                    MAX_GYRO_OFFSET);
            targetY = clampRange(
                    targetY + remapped[1] * GYRO_GAIN * safeStrength * dt,
                    -MAX_GYRO_OFFSET,
                    MAX_GYRO_OFFSET);

            final float decay = (float) Math.exp(-dt / RECENTER_TAU_SEC);
            targetX *= decay;
            targetY *= decay;
            if (Math.abs(targetX) < RESIDUAL_SNAP_EPS) {
                targetX = 0.0f;
            }
            if (Math.abs(targetY) < RESIDUAL_SNAP_EPS) {
                targetY = 0.0f;
            }

            final float alpha = 1.0f - (float) Math.exp(-dt / SMOOTH_TAU_SEC);
            smoothedX += (targetX - smoothedX) * alpha;
            smoothedY += (targetY - smoothedY) * alpha;
            if (targetX == 0.0f && Math.abs(smoothedX) < RESIDUAL_SNAP_EPS) {
                smoothedX = 0.0f;
            }
            if (targetY == 0.0f && Math.abs(smoothedY) < RESIDUAL_SNAP_EPS) {
                smoothedY = 0.0f;
            }
        }
    }

    private final SensorManager sensorManager;
    private final DisplayManager displayManager;
    private final Handler mainHandler;
    private final PositionListener listener;
    private final Object animLock = new Object();
    private final Object sensorOpLock = new Object();
    private final GyroState gyroState = new GyroState();
    private final PageScrollAnimator scrollAnimator = new PageScrollAnimator();
    private final float[] combinedOut = new float[2];

    private Choreographer choreographer;
    private boolean scrollAnimScheduled = false;
    private boolean useHandlerScrollTicker = false;
    private boolean animNotifiedActive = false;
    private int choreoThrottleStreak = 0;
    private long lastScrollFrameNs = 0L;
    private long externalLastFrameNs = 0L;
    private volatile float fallbackRefreshHz = 60.0f;
    private boolean externalFrameDriver = false;
    private AnimationListener animationListener;

    private int parallaxMode = VideoWallpaperState.DEFAULT_PARALLAX_MODE;
    private float parallaxStrength = VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH;
    private float scrollParallaxStrength = VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH;
    private int homeScrollPages = VideoWallpaperState.HOME_SCROLL_PAGES_AUTO;
    private int anchorPage = VideoWallpaperState.DEFAULT_ANCHOR_PAGE;
    private boolean isPreview = false;
    private boolean active = false;
    private long lastTimestampNs = 0L;
    private float lastDispatchedX = 0.5f;
    private float lastDispatchedY = 0.5f;
    private float lastDispatchedScrollX = Float.NaN;
    private float lastDispatchedGyroX = Float.NaN;
    private float lastDispatchedGyroY = Float.NaN;
    private float lastDispatchedHomeOffset = Float.NaN;
    private float lastDispatchedScrollStrength = Float.NaN;
    private boolean lastDispatchedScrollObserved = false;
    private boolean registered = false;
    private boolean displayListenerRegistered = false;
    private volatile int cachedSurfaceRotation = Surface.ROTATION_0;
    private volatile boolean released = false;
    private final Choreographer.FrameCallback scrollFrameCallback = this::onScrollAnimationFrame;
    private final Runnable scrollTimerRunnable = this::onScrollTimerTick;
    private final DisplayManager.DisplayListener displayListener =
            new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        refreshCachedSurfaceRotation();
                    }
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        refreshCachedSurfaceRotation();
                    }
                }
            };

    static boolean isChoreographerThrottled(long deltaNs, float targetHz) {
        final float safeHz = Float.isFinite(targetHz) ? targetHz : 60.0f;
        if (safeHz < 55.0f || deltaNs <= 0L) {
            return false;
        }
        final long expectedNs = Math.round(1_000_000_000.0 / Math.min(safeHz, SceneConfig.MAX_FPS));
        return deltaNs > Math.max(12_000_000L, (expectedNs * 29L) / 20L);
    }

    static long computeScrollStepDelayMs(long frameWorkNs, float targetHz) {
        final float safeHz = (Float.isFinite(targetHz) && targetHz >= 30.0f)
                ? Math.min(targetHz, SceneConfig.MAX_FPS)
                : 60.0f;
        final long periodNs = Math.round(1_000_000_000.0 / safeHz);
        final long remainingNs = periodNs - Math.max(0L, frameWorkNs);
        if (remainingNs <= 1_500_000L) {
            return 1L;
        }
        return Math.max(1L, Math.min(16L, remainingNs / 1_000_000L));
    }

    static float computeFrameDtSec(long lastFrameNs, long frameTimeNanos, float fallbackHz) {
        if (lastFrameNs > 0L && frameTimeNanos > lastFrameNs) {
            return clampRange(
                    (frameTimeNanos - lastFrameNs) / 1_000_000_000.0f,
                    MIN_DT_SEC,
                    MAX_DT_SEC);
        }
        final float safeHz = (Float.isFinite(fallbackHz) && fallbackHz >= 30.0f)
                ? Math.min(fallbackHz, SceneConfig.MAX_FPS)
                : 60.0f;
        return clampRange(1.0f / safeHz, MIN_DT_SEC, MAX_DT_SEC);
    }

    private void onScrollAnimationFrame(long frameTimeNanos) {
        stepScrollAnimationFrame(frameTimeNanos, true);
    }

    private void onScrollTimerTick() {
        stepScrollAnimationFrame(System.nanoTime(), false);
    }

    void stepScrollAnimationFrame(long frameTimeNanos, boolean fromChoreographer) {
        scrollAnimScheduled = false;
        final long tickStartNs = System.nanoTime();
        final boolean more;
        final boolean switchToExternal;
        final AnimationListener animCb;
        synchronized (animLock) {
            if (released || !active) {
                lastScrollFrameNs = 0L;
                return;
            }
            if (externalFrameDriver) {
                lastScrollFrameNs = 0L;
                switchToExternal = scrollAnimator.isAnimating();
                animCb = switchToExternal ? animationListener : null;
                if (switchToExternal && animCb != null) {
                    animNotifiedActive = true;
                }
                more = false;
            } else {
                switchToExternal = false;
                if (fromChoreographer
                        && lastScrollFrameNs > 0L
                        && frameTimeNanos > lastScrollFrameNs) {
                    if (isChoreographerThrottled(
                            frameTimeNanos - lastScrollFrameNs, fallbackRefreshHz)) {
                        choreoThrottleStreak++;
                        if (choreoThrottleStreak >= 2) {
                            useHandlerScrollTicker = true;
                        }
                    } else {
                        choreoThrottleStreak = 0;
                    }
                }
                final float dtSec =
                        computeFrameDtSec(lastScrollFrameNs, frameTimeNanos, fallbackRefreshHz);
                lastScrollFrameNs = frameTimeNanos;
                more = scrollAnimator.step(dtSec);
                if (!more) {
                    animNotifiedActive = false;
                    animCb = animationListener;
                } else {
                    animCb = null;
                }
            }
        }
        if (switchToExternal) {
            if (animCb != null) {
                animCb.onParallaxAnimationStarted();
            }
            return;
        }
        dispatchPosition(!more);
        if (more) {
            scheduleScrollAnimation(false, Math.max(0L, System.nanoTime() - tickStartNs));
        } else {
            lastScrollFrameNs = 0L;
            if (animCb != null) {
                animCb.onParallaxAnimationSettled();
            }
        }
    }

    WallpaperParallaxController(
            Context context, Handler mainHandler, PositionListener listener) {
        this.sensorManager = context != null
                ? context.getSystemService(SensorManager.class) : null;
        this.displayManager = context != null
                ? context.getSystemService(DisplayManager.class) : null;
        this.mainHandler = mainHandler;
        this.listener = listener;
        refreshCachedSurfaceRotation();
        if (this.displayManager != null) {
            try {
                this.displayManager.registerDisplayListener(displayListener, mainHandler);
                this.displayListenerRegistered = true;
            } catch (RuntimeException ignored) {
                this.displayListenerRegistered = false;
            }
        }
    }

    static void remapGyroForRotation(
            float rawWx, float rawWy, int surfaceRotation, float[] outXY) {
        final float wx = Float.isFinite(rawWx) ? rawWx : 0.0f;
        final float wy = Float.isFinite(rawWy) ? rawWy : 0.0f;
        switch (surfaceRotation) {
            case Surface.ROTATION_90 -> {
                outXY[0] = wx;
                outXY[1] = wy;
            }
            case Surface.ROTATION_180 -> {
                outXY[0] = -wy;
                outXY[1] = wx;
            }
            case Surface.ROTATION_270 -> {
                outXY[0] = -wx;
                outXY[1] = -wy;
            }
            default -> {
                outXY[0] = wy;
                outXY[1] = -wx;
            }
        }
    }

    static void combinePosition(
            int parallaxMode,
            boolean isPreview,
            float scrollX,
            float scrollStep,
            float gyroX,
            float gyroY,
            float[] outXY) {
        combinePosition(
                parallaxMode,
                isPreview,
                scrollX,
                scrollStep,
                false,
                gyroX,
                gyroY,
                outXY);
    }

    static void combinePosition(
            int parallaxMode,
            boolean isPreview,
            float scrollX,
            float scrollStep,
            boolean scrollMovementObserved,
            float gyroX,
            float gyroY,
            float[] outXY) {
        combinePosition(
                parallaxMode,
                isPreview,
                scrollX,
                scrollStep,
                scrollMovementObserved,
                VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                gyroX,
                gyroY,
                outXY);
    }

    static void combinePosition(
            int parallaxMode,
            boolean isPreview,
            float scrollX,
            float scrollStep,
            boolean scrollMovementObserved,
            float scrollStrength,
            float gyroX,
            float gyroY,
            float[] outXY) {
        final int mode = VideoWallpaperState.clampParallaxMode(parallaxMode);
        if (mode == VideoWallpaperState.PARALLAX_OFF) {
            outXY[0] = 0.5f;
            outXY[1] = 0.5f;
            return;
        }
        final float cleanScrollStrength = VideoWallpaperState.clampParallaxStrength(scrollStrength);
        final float gx = Float.isFinite(gyroX) ? gyroX : 0.0f;
        final float gy = Float.isFinite(gyroY) ? gyroY : 0.0f;
        if (mode == VideoWallpaperState.PARALLAX_SCROLL) {
            final float rawScroll = VideoWallpaperPlaybackPolicy.computeParallaxX(
                    true, isPreview, scrollX, scrollStep, scrollMovementObserved);
            outXY[0] = clampRange(0.5f + (rawScroll - 0.5f) * cleanScrollStrength, 0.0f, 1.0f);
            outXY[1] = 0.5f;
            return;
        }
        if (mode == VideoWallpaperState.PARALLAX_GYRO) {
            outXY[0] = clampRange(0.5f + gx, 0.0f, 1.0f);
            outXY[1] = clampRange(0.5f + gy, 0.0f, 1.0f);
            return;
        }
        final float baseScroll = isPreview
                ? 0.5f
                : VideoWallpaperPlaybackPolicy.computeParallaxX(
                        true, false, scrollX, scrollStep, scrollMovementObserved);
        final float scaledScroll = clampRange(
                0.5f + (baseScroll - 0.5f) * cleanScrollStrength, 0.0f, 1.0f);
        outXY[0] = clampRange(scaledScroll + gx, 0.0f, 1.0f);
        outXY[1] = clampRange(0.5f + gy, 0.0f, 1.0f);
    }

    static float computeParallaxZoom(
            int parallaxMode,
            float parallaxStrength,
            int fillMode,
            float contentAspect,
            float surfaceAspect,
            boolean scrollMotionObserved) {
        return computeParallaxZoom(
                parallaxMode,
                parallaxStrength,
                VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                fillMode,
                contentAspect,
                surfaceAspect,
                scrollMotionObserved);
    }

    static float computeParallaxZoom(
            int parallaxMode,
            float parallaxStrength,
            float scrollParallaxStrength,
            int fillMode,
            float contentAspect,
            float surfaceAspect,
            boolean scrollMotionObserved) {
        final int mode = VideoWallpaperState.clampParallaxMode(parallaxMode);
        final float gyroStrength = VideoWallpaperState.clampParallaxStrength(parallaxStrength);
        final float scrollStrength = VideoWallpaperState.clampParallaxStrength(scrollParallaxStrength);
        final int cleanFill = SceneConfig.clampFillMode(fillMode);
        if (mode == VideoWallpaperState.PARALLAX_OFF
                || cleanFill == SceneConfig.FILL_ASPECT_FIT) {
            return PreviewViewportMath.MIN_ZOOM;
        }
        final boolean wideNaturalOverflow = cleanFill == SceneConfig.FILL_ASPECT_CROP
                && Float.isFinite(contentAspect)
                && Float.isFinite(surfaceAspect)
                && contentAspect > 0.05f
                && surfaceAspect > 0.05f
                && contentAspect > surfaceAspect * 1.10f;
        final float gyroZoom = (mode == VideoWallpaperState.PARALLAX_GYRO
                || mode == VideoWallpaperState.PARALLAX_BOTH)
                ? Math.min(MAX_PARALLAX_ZOOM, 1.0f + 0.10f * gyroStrength)
                : PreviewViewportMath.MIN_ZOOM;
        final float scrollZoom = ((mode == VideoWallpaperState.PARALLAX_SCROLL
                || mode == VideoWallpaperState.PARALLAX_BOTH)
                && scrollMotionObserved
                && !wideNaturalOverflow)
                ? Math.min(MAX_SCROLL_OVERSCAN_ZOOM, 1.0f + 0.14f * scrollStrength)
                : PreviewViewportMath.MIN_ZOOM;
        return Math.max(gyroZoom, scrollZoom);
    }

    static float computeEffectiveZoom(
            int parallaxMode,
            float parallaxStrength,
            int fillMode,
            float contentAspect,
            float surfaceAspect,
            boolean scrollMotionObserved,
            float anchorZoom) {
        return computeEffectiveZoom(
                parallaxMode,
                parallaxStrength,
                VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                fillMode,
                contentAspect,
                surfaceAspect,
                scrollMotionObserved,
                anchorZoom);
    }

    static float computeEffectiveZoom(
            int parallaxMode,
            float parallaxStrength,
            float scrollParallaxStrength,
            int fillMode,
            float contentAspect,
            float surfaceAspect,
            boolean scrollMotionObserved,
            float anchorZoom) {
        final float baseZoom = PreviewViewportMath.clampZoom(anchorZoom);
        final int mode = VideoWallpaperState.clampParallaxMode(parallaxMode);
        if (mode == VideoWallpaperState.PARALLAX_OFF) {
            return baseZoom;
        }
        final float parallaxZoom = computeParallaxZoom(
                mode,
                parallaxStrength,
                scrollParallaxStrength,
                fillMode,
                contentAspect,
                surfaceAspect,
                scrollMotionObserved);
        return PreviewViewportMath.clampZoom(Math.max(baseZoom, parallaxZoom));
    }

    static float applyScrollAroundAnchor(float scroll01, float anchorX) {
        return applyScrollAroundAnchor(
                scroll01, anchorX, 0.5f, VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH);
    }

    static float applyScrollAroundAnchor(float scroll01, float anchorX, float homeOffset01) {
        return applyScrollAroundAnchor(
                scroll01, anchorX, homeOffset01, VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH);
    }

    static float applyScrollAroundAnchor(
            float scroll01, float anchorX, float homeOffset01, float scrollStrength) {
        final float cleanScroll = clampRange(scroll01, 0.0f, 1.0f);
        final float cleanAnchor = clampRange(anchorX, 0.0f, 1.0f);
        final float cleanHome = clampRange(homeOffset01, 0.0f, 1.0f);
        final float cleanStrength = VideoWallpaperState.clampParallaxStrength(scrollStrength);
        final float delta = cleanScroll - cleanHome;
        if (Math.abs(delta) <= 1e-5f) {
            return cleanAnchor;
        }
        if (delta > 0.0f) {
            final float denom = 1.0f - cleanHome;
            if (denom <= 1e-4f) {
                return cleanAnchor;
            }
            final float t = delta / denom;
            final float rightSpan = Math.min(denom, 1.0f - cleanAnchor);
            return clampRange(cleanAnchor + t * rightSpan * cleanStrength, 0.0f, 1.0f);
        }
        final float denom = cleanHome;
        if (denom <= 1e-4f) {
            return cleanAnchor;
        }
        final float t = (-delta) / denom;
        final float leftSpan = Math.min(denom, cleanAnchor);
        return clampRange(cleanAnchor - t * leftSpan * cleanStrength, 0.0f, 1.0f);
    }

    static void computeScaledViewportPosition(
            int parallaxMode,
            boolean isPreview,
            float scrollX,
            float scrollStep,
            boolean scrollMovementObserved,
            float gyroX,
            float gyroY,
            float strength,
            int fillMode,
            float contentAspect,
            float surfaceAspect,
            float zoom,
            float[] outPanXY) {
        computeScaledViewportPosition(
                parallaxMode,
                isPreview,
                scrollX,
                scrollStep,
                scrollMovementObserved,
                gyroX,
                gyroY,
                strength,
                fillMode,
                contentAspect,
                surfaceAspect,
                zoom,
                0.5f,
                0.5f,
                0.5f,
                VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                outPanXY);
    }

    static void computeScaledViewportPosition(
            int parallaxMode,
            boolean isPreview,
            float scrollX,
            float scrollStep,
            boolean scrollMovementObserved,
            float gyroX,
            float gyroY,
            float strength,
            int fillMode,
            float contentAspect,
            float surfaceAspect,
            float zoom,
            float anchorX,
            float anchorY,
            float[] outPanXY) {
        computeScaledViewportPosition(
                parallaxMode,
                isPreview,
                scrollX,
                scrollStep,
                scrollMovementObserved,
                gyroX,
                gyroY,
                strength,
                fillMode,
                contentAspect,
                surfaceAspect,
                zoom,
                anchorX,
                anchorY,
                0.5f,
                VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                outPanXY);
    }

    static void computeScaledViewportPosition(
            int parallaxMode,
            boolean isPreview,
            float scrollX,
            float scrollStep,
            boolean scrollMovementObserved,
            float gyroX,
            float gyroY,
            float strength,
            int fillMode,
            float contentAspect,
            float surfaceAspect,
            float zoom,
            float anchorX,
            float anchorY,
            float homeOffset,
            float[] outPanXY) {
        computeScaledViewportPosition(
                parallaxMode,
                isPreview,
                scrollX,
                scrollStep,
                scrollMovementObserved,
                gyroX,
                gyroY,
                strength,
                fillMode,
                contentAspect,
                surfaceAspect,
                zoom,
                anchorX,
                anchorY,
                homeOffset,
                VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                outPanXY);
    }

    static void computeScaledViewportPosition(
            int parallaxMode,
            boolean isPreview,
            float scrollX,
            float scrollStep,
            boolean scrollMovementObserved,
            float gyroX,
            float gyroY,
            float strength,
            int fillMode,
            float contentAspect,
            float surfaceAspect,
            float zoom,
            float anchorX,
            float anchorY,
            float homeOffset,
            float scrollStrength,
            float[] outPanXY) {
        final float cleanAnchorX = PreviewViewportMath.clampUnit(anchorX);
        final float cleanAnchorY = PreviewViewportMath.clampUnit(anchorY);
        final float cleanHome = clampRange(homeOffset, 0.0f, 1.0f);
        final int mode = VideoWallpaperState.clampParallaxMode(parallaxMode);
        if (mode == VideoWallpaperState.PARALLAX_OFF) {
            outPanXY[0] = cleanAnchorX;
            outPanXY[1] = cleanAnchorY;
            return;
        }
        final float safeZoom = PreviewViewportMath.clampZoom(zoom);
        final int cleanFill = SceneConfig.clampFillMode(fillMode);
        final boolean usesGyroMode = mode == VideoWallpaperState.PARALLAX_GYRO
                || mode == VideoWallpaperState.PARALLAX_BOTH;
        final boolean usesScrollMode = mode == VideoWallpaperState.PARALLAX_SCROLL
                || mode == VideoWallpaperState.PARALLAX_BOTH;
        final float rawScroll;
        if (!usesScrollMode || isPreview || !Float.isFinite(scrollX)) {
            rawScroll = cleanHome;
        } else {
            final boolean hasValidMultiPageStep =
                    Float.isFinite(scrollStep) && scrollStep > 0.0f && scrollStep < 1.0f;
            rawScroll = (scrollMovementObserved || hasValidMultiPageStep)
                    ? clampRange(scrollX, 0.0f, 1.0f)
                    : cleanHome;
        }
        final float baseX = usesScrollMode
                ? applyScrollAroundAnchor(rawScroll, cleanAnchorX, cleanHome, scrollStrength)
                : cleanAnchorX;
        if (!usesGyroMode) {
            outPanXY[0] = baseX;
            outPanXY[1] = cleanAnchorY;
            return;
        }
        float baseScaleX = 1.0f;
        float baseScaleY = 1.0f;
        if (cleanFill == SceneConfig.FILL_ASPECT_CROP
                && Float.isFinite(contentAspect)
                && Float.isFinite(surfaceAspect)
                && contentAspect > 0.05f
                && surfaceAspect > 0.05f) {
            if (contentAspect > surfaceAspect) {
                baseScaleX = contentAspect / surfaceAspect;
            } else {
                baseScaleY = surfaceAspect / contentAspect;
            }
        }
        final float overflowX = Math.max(0.0f, baseScaleX * safeZoom - 1.0f);
        final float overflowY = Math.max(0.0f, baseScaleY * safeZoom - 1.0f);
        final float safeStrength = VideoWallpaperState.clampParallaxStrength(strength);
        final float targetOverflow = 0.10f * safeStrength;
        final float gyroScaleX = overflowX > targetOverflow ? (targetOverflow / overflowX) : 1.0f;
        final float gyroScaleY = overflowY > targetOverflow ? (targetOverflow / overflowY) : 1.0f;
        final float gx = Float.isFinite(gyroX) ? gyroX : 0.0f;
        final float gy = Float.isFinite(gyroY) ? gyroY : 0.0f;
        outPanXY[0] = clampRange(baseX + gx * gyroScaleX, 0.0f, 1.0f);
        outPanXY[1] = clampRange(cleanAnchorY + gy * gyroScaleY, 0.0f, 1.0f);
    }

    void setAnimationListener(AnimationListener listener) {
        synchronized (animLock) {
            this.animationListener = listener;
        }
    }

    void setFallbackRefreshHz(float hz) {
        this.fallbackRefreshHz = (Float.isFinite(hz) && hz >= 60.0f)
                ? Math.min(hz, SceneConfig.MAX_FPS)
                : 60.0f;
    }

    void setExternalFrameDriver(boolean external) {
        final boolean shouldScheduleMain;
        final AnimationListener notifyStart;
        synchronized (animLock) {
            if (this.externalFrameDriver == external) {
                return;
            }
            this.externalFrameDriver = external;
            this.externalLastFrameNs = 0L;
            final boolean animating = !released && active && scrollAnimator.isAnimating();
            shouldScheduleMain = !external && animating;
            notifyStart = (external && animating) ? animationListener : null;
            if (notifyStart != null) {
                animNotifiedActive = true;
            }
        }
        if (external) {
            cancelScrollAnimation(false);
            if (notifyStart != null) {
                notifyStart.onParallaxAnimationStarted();
            }
        } else if (shouldScheduleMain) {
            scheduleScrollAnimation(true);
        }
    }

    boolean isScrollAnimating() {
        synchronized (animLock) {
            return !released && scrollAnimator.isAnimating();
        }
    }

    boolean isNativeMode() {
        synchronized (animLock) {
            return !released && scrollAnimator.isNativeMode();
        }
    }

    boolean sampleFromExternalDriver(long nowNanos, float fallbackHz, SampledState out) {
        synchronized (animLock) {
            if (released || !active) {
                externalLastFrameNs = 0L;
                fillSampleLocked(out, false);
                return false;
            }
            final float dtSec = computeFrameDtSec(externalLastFrameNs, nowNanos, fallbackHz);
            externalLastFrameNs = nowNanos;
            final boolean more = scrollAnimator.step(dtSec);
            if (!more) {
                externalLastFrameNs = 0L;
                animNotifiedActive = false;
            }
            fillSampleLocked(out, more);
            return more;
        }
    }

    private void fillSampleLocked(SampledState out, boolean animating) {
        if (out == null) {
            return;
        }
        out.parallaxMode = parallaxMode;
        out.parallaxStrength = parallaxStrength;
        out.scrollParallaxStrength = scrollParallaxStrength;
        out.isPreview = isPreview;
        out.scrollX = scrollAnimator.getPositionX();
        out.scrollStep = scrollAnimator.getNativeStep();
        out.homeOffset = scrollAnimator.getAnchorReferenceOffset();
        out.scrollObserved = scrollAnimator.isScrollObserved();
        out.gyroX = gyroState.smoothedX;
        out.gyroY = gyroState.smoothedY;
        out.animating = animating;
    }

    void configure(int parallaxMode, float parallaxStrength, boolean isPreview) {
        configure(
                parallaxMode,
                parallaxStrength,
                VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                VideoWallpaperState.HOME_SCROLL_PAGES_AUTO,
                VideoWallpaperState.DEFAULT_ANCHOR_PAGE,
                isPreview);
    }

    void configure(
            int parallaxMode,
            float parallaxStrength,
            int homeScrollPages,
            boolean isPreview) {
        configure(
                parallaxMode,
                parallaxStrength,
                VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                homeScrollPages,
                VideoWallpaperState.DEFAULT_ANCHOR_PAGE,
                isPreview);
    }

    void configure(
            int parallaxMode,
            float parallaxStrength,
            int homeScrollPages,
            int anchorPage,
            boolean isPreview) {
        configure(
                parallaxMode,
                parallaxStrength,
                VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                homeScrollPages,
                anchorPage,
                isPreview);
    }

    void configure(
            int parallaxMode,
            float parallaxStrength,
            float scrollParallaxStrength,
            int homeScrollPages,
            int anchorPage,
            boolean isPreview) {
        final boolean force;
        final boolean shouldCancelScroll;
        synchronized (animLock) {
            if (released) {
                return;
            }
            final int cleanMode = VideoWallpaperState.clampParallaxMode(parallaxMode);
            final float cleanStrength = VideoWallpaperState.clampParallaxStrength(parallaxStrength);
            final float cleanScrollStrength =
                    VideoWallpaperState.clampParallaxStrength(scrollParallaxStrength);
            final int cleanPages = VideoWallpaperState.clampHomeScrollPages(homeScrollPages);
            final int cleanAnchorPage = VideoWallpaperState.clampAnchorPage(anchorPage);
            final boolean modeChanged = (this.parallaxMode != cleanMode) || (this.isPreview != isPreview);
            final boolean strengthChanged = Float.compare(this.parallaxStrength, cleanStrength) != 0;
            final boolean scrollStrengthChanged =
                    Float.compare(this.scrollParallaxStrength, cleanScrollStrength) != 0;
            final boolean pagesConfigChanged = (this.homeScrollPages != cleanPages);
            final boolean anchorConfigChanged = (this.anchorPage != cleanAnchorPage);
            final boolean effectivePagesChanged = scrollAnimator.setConfiguredPageCount(cleanPages);
            final boolean effectiveAnchorChanged = scrollAnimator.setConfiguredAnchorPage(cleanAnchorPage);
            force = modeChanged
                    || strengthChanged
                    || scrollStrengthChanged
                    || pagesConfigChanged
                    || anchorConfigChanged
                    || effectivePagesChanged
                    || effectiveAnchorChanged;
            this.parallaxMode = cleanMode;
            this.parallaxStrength = cleanStrength;
            this.scrollParallaxStrength = cleanScrollStrength;
            this.homeScrollPages = cleanPages;
            this.anchorPage = cleanAnchorPage;
            this.isPreview = isPreview;
            if (!usesGyro()) {
                gyroState.reset();
                lastTimestampNs = 0L;
            }
            shouldCancelScroll = !usesScroll();
            if (shouldCancelScroll) {
                externalLastFrameNs = 0L;
                scrollAnimator.resetToHome();
            }
        }
        if (shouldCancelScroll) {
            cancelScrollAnimation();
        }
        updateSensorRegistration();
        dispatchPosition(force);
    }

    void onDesiredSizeChanged(int desiredWidth, int surfaceWidth) {
        final boolean changed;
        synchronized (animLock) {
            if (released) {
                return;
            }
            changed = scrollAnimator.onDesiredSizeChanged(desiredWidth, surfaceWidth);
        }
        if (changed) {
            dispatchPosition(true);
        }
    }

    void resetTouchScrollForSourceChange() {
        synchronized (animLock) {
            if (released) {
                return;
            }
            externalLastFrameNs = 0L;
            scrollAnimator.resetForSourceChange();
        }
        cancelScrollAnimation();
    }

    void setActive(boolean active) {
        final boolean wasSame;
        final boolean startAnim;
        synchronized (animLock) {
            if (released) {
                return;
            }
            wasSame = (this.active == active);
            if (!wasSame) {
                this.active = active;
                if (!active) {
                    lastTimestampNs = 0L;
                    externalLastFrameNs = 0L;
                }
            }
            startAnim = !wasSame && active && usesScroll() && scrollAnimator.isAnimating();
        }
        if (wasSame) {
            return;
        }
        if (!active) {
            cancelScrollAnimation();
        } else if (startAnim) {
            startScrollAnimation();
        }
        updateSensorRegistration();
    }

    void onVisibilityHidden(long nowUptimeMs) {
        onSystemUiInterrupt(nowUptimeMs, true);
    }

    void onSystemUiInterrupt(long nowUptimeMs, boolean calibrateLeftEdgeOnRightSwipe) {
        final boolean rolledBack;
        synchronized (animLock) {
            if (released) {
                return;
            }
            externalLastFrameNs = 0L;
            rolledBack = scrollAnimator.rollbackRecentCommit(
                    nowUptimeMs, calibrateLeftEdgeOnRightSwipe);
        }
        cancelScrollAnimation();
        if (rolledBack) {
            dispatchPosition(true);
        }
    }

    void onScrollOffsets(float xOffset, float xOffsetStep) {
        onScrollOffsets(xOffset, xOffsetStep, 0);
    }

    void onScrollOffsets(float xOffset, float xOffsetStep, int xPixelOffset) {
        final boolean updated;
        final boolean animating;
        final boolean isActive;
        synchronized (animLock) {
            if (released) {
                return;
            }
            updated = scrollAnimator.onNativeOffset(xOffset, xOffsetStep, xPixelOffset);
            animating = scrollAnimator.isAnimating();
            isActive = active;
        }
        if (animating && isActive) {
            startScrollAnimation();
        } else if (updated) {
            dispatchPosition(true);
        }
    }

    boolean onTouchEvent(
            int action,
            float x,
            float y,
            int pointerCount,
            long eventTimeMs,
            int surfaceWidth,
            int surfaceHeight) {
        final boolean committed;
        final boolean animating;
        final boolean isActive;
        synchronized (animLock) {
            if (released || isPreview || !usesScroll() || surfaceWidth <= 0) {
                return false;
            }
            committed = scrollAnimator.onTouchEvent(
                    action, x, y, pointerCount, eventTimeMs, surfaceWidth, surfaceHeight);
            animating = committed && scrollAnimator.isAnimating();
            isActive = active;
        }
        if (committed) {
            if (isActive && animating) {
                startScrollAnimation();
            } else {
                dispatchPosition(true);
            }
        }
        return committed;
    }

    boolean consumeBottomHomeGestureDetected() {
        synchronized (animLock) {
            return !released && scrollAnimator.consumeBottomHomeGestureDetected();
        }
    }

    boolean animateToHomePage() {
        final boolean animating;
        final boolean isActive;
        synchronized (animLock) {
            if (released || isPreview || !usesScroll()) {
                return false;
            }
            animating = scrollAnimator.animateToHomePage();
            isActive = active;
        }
        if (animating) {
            if (isActive) {
                startScrollAnimation();
            } else {
                dispatchPosition(true);
            }
        }
        return animating;
    }

    int getParallaxMode() {
        synchronized (animLock) {
            return parallaxMode;
        }
    }

    float getParallaxStrength() {
        synchronized (animLock) {
            return parallaxStrength;
        }
    }

    float getScrollParallaxStrength() {
        synchronized (animLock) {
            return scrollParallaxStrength;
        }
    }

    float effectiveScrollX() {
        synchronized (animLock) {
            return scrollAnimator.getPositionX();
        }
    }

    float currentHomeOffset() {
        synchronized (animLock) {
            return scrollAnimator.getAnchorReferenceOffset();
        }
    }

    float currentScrollStep() {
        synchronized (animLock) {
            return scrollAnimator.getNativeStep();
        }
    }

    boolean isScrollMovementObserved() {
        synchronized (animLock) {
            return scrollAnimator.isScrollObserved();
        }
    }

    float currentGyroX() {
        synchronized (animLock) {
            return gyroState.smoothedX;
        }
    }

    float currentGyroY() {
        synchronized (animLock) {
            return gyroState.smoothedY;
        }
    }

    void forceDispatch() {
        final boolean isReleased;
        synchronized (animLock) {
            isReleased = released;
        }
        if (!isReleased) {
            dispatchPosition(true);
        }
    }

    float currentPositionX() {
        synchronized (animLock) {
            combinePosition(
                    parallaxMode,
                    isPreview,
                    scrollAnimator.getPositionX(),
                    scrollAnimator.getNativeStep(),
                    scrollAnimator.isScrollObserved(),
                    scrollParallaxStrength,
                    gyroState.smoothedX,
                    gyroState.smoothedY,
                    combinedOut);
            return combinedOut[0];
        }
    }

    float currentPositionY() {
        synchronized (animLock) {
            combinePosition(
                    parallaxMode,
                    isPreview,
                    scrollAnimator.getPositionX(),
                    scrollAnimator.getNativeStep(),
                    scrollAnimator.isScrollObserved(),
                    scrollParallaxStrength,
                    gyroState.smoothedX,
                    gyroState.smoothedY,
                    combinedOut);
            return combinedOut[1];
        }
    }

    void release() {
        synchronized (animLock) {
            released = true;
            active = false;
            useHandlerScrollTicker = false;
            choreoThrottleStreak = 0;
            externalLastFrameNs = 0L;
            scrollAnimator.resetToHome();
            gyroState.reset();
            lastTimestampNs = 0L;
        }
        cancelScrollAnimation();
        unregisterSensor();
        if (displayManager != null && displayListenerRegistered) {
            displayListenerRegistered = false;
            try {
                displayManager.unregisterDisplayListener(displayListener);
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (released || event == null || event.sensor == null
                || event.values == null || event.values.length < 2) {
            return;
        }
        final int type = event.sensor.getType();
        if (type != Sensor.TYPE_GYROSCOPE && type != Sensor.TYPE_GYROSCOPE_UNCALIBRATED) {
            return;
        }
        final int rotation = cachedSurfaceRotation;
        final float rawWx = event.values[0];
        final float rawWy = event.values[1];
        final float driftX = (type == Sensor.TYPE_GYROSCOPE_UNCALIBRATED && event.values.length >= 5
                && Float.isFinite(event.values[3]))
                ? event.values[3] : 0.0f;
        final float driftY = (type == Sensor.TYPE_GYROSCOPE_UNCALIBRATED && event.values.length >= 5
                && Float.isFinite(event.values[4]))
                ? event.values[4] : 0.0f;
        final float wx = Float.isFinite(rawWx) ? (rawWx - driftX) : 0.0f;
        final float wy = Float.isFinite(rawWy) ? (rawWy - driftY) : 0.0f;
        synchronized (animLock) {
            if (released || !registered) {
                return;
            }
            final long ts = event.timestamp;
            if (lastTimestampNs <= 0L || ts <= lastTimestampNs) {
                lastTimestampNs = ts;
                return;
            }
            final float dtSec = (ts - lastTimestampNs) / 1_000_000_000.0f;
            lastTimestampNs = ts;
            gyroState.step(wx, wy, dtSec, rotation, parallaxStrength);
        }
        dispatchPosition(false);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    private Choreographer resolveChoreographer() {
        if (choreographer != null) {
            return choreographer;
        }
        if (Looper.myLooper() == null) {
            return null;
        }
        try {
            choreographer = Choreographer.getInstance();
        } catch (RuntimeException ignored) {
            choreographer = null;
        }
        return choreographer;
    }

    private void startScrollAnimation() {
        final boolean shouldRun;
        final boolean useExternal;
        final AnimationListener startCb;
        synchronized (animLock) {
            shouldRun = !released && active && scrollAnimator.isAnimating();
            useExternal = externalFrameDriver;
            startCb = shouldRun ? animationListener : null;
            if (startCb != null) {
                animNotifiedActive = true;
            }
        }
        if (!shouldRun) {
            return;
        }
        if (startCb != null) {
            startCb.onParallaxAnimationStarted();
        }
        if (!useExternal) {
            scheduleScrollAnimation(true);
        }
    }

    private void scheduleScrollAnimation(boolean resetClock) {
        scheduleScrollAnimation(resetClock, 0L);
    }

    private void scheduleScrollAnimation(boolean resetClock, long lastFrameWorkNs) {
        final boolean canAnimate;
        final boolean useHandler;
        synchronized (animLock) {
            canAnimate = !released && active && !externalFrameDriver && scrollAnimator.isAnimating();
            useHandler = useHandlerScrollTicker;
        }
        if (!canAnimate) {
            cancelScrollAnimation();
            return;
        }
        if (scrollAnimScheduled) {
            return;
        }
        final Choreographer c = (!useHandler) ? resolveChoreographer() : null;
        if (c != null) {
            scrollAnimScheduled = true;
            if (resetClock) {
                lastScrollFrameNs = 0L;
            }
            c.postFrameCallback(scrollFrameCallback);
            return;
        }
        if (mainHandler != null) {
            scrollAnimScheduled = true;
            if (resetClock) {
                lastScrollFrameNs = 0L;
            }
            final long delayMs = resetClock
                    ? 0L
                    : computeScrollStepDelayMs(lastFrameWorkNs, fallbackRefreshHz);
            mainHandler.removeCallbacks(scrollTimerRunnable);
            final boolean posted = delayMs > 0L
                    ? mainHandler.postDelayed(scrollTimerRunnable, delayMs)
                    : mainHandler.post(scrollTimerRunnable);
            if (!posted) {
                scrollAnimScheduled = false;
            }
        }
    }

    private void cancelScrollAnimation() {
        cancelScrollAnimation(true);
    }

    private void cancelScrollAnimation(boolean notifySettled) {
        if (mainHandler != null) {
            mainHandler.removeCallbacks(scrollTimerRunnable);
        }
        if (scrollAnimScheduled) {
            scrollAnimScheduled = false;
            lastScrollFrameNs = 0L;
            final Choreographer c = resolveChoreographer();
            if (c != null) {
                c.removeFrameCallback(scrollFrameCallback);
            }
        } else {
            lastScrollFrameNs = 0L;
        }
        if (!notifySettled) {
            return;
        }
        final AnimationListener settledCb;
        synchronized (animLock) {
            if (!animNotifiedActive) {
                settledCb = null;
            } else {
                animNotifiedActive = false;
                settledCb = animationListener;
            }
        }
        if (settledCb != null) {
            settledCb.onParallaxAnimationSettled();
        }
    }

    private boolean usesGyro() {
        return parallaxMode == VideoWallpaperState.PARALLAX_GYRO
                || parallaxMode == VideoWallpaperState.PARALLAX_BOTH;
    }

    private boolean usesScroll() {
        return !isPreview
                && (parallaxMode == VideoWallpaperState.PARALLAX_SCROLL
                || parallaxMode == VideoWallpaperState.PARALLAX_BOTH);
    }

    private void updateSensorRegistration() {
        final boolean wantRegistered;
        final boolean isRegistered;
        synchronized (animLock) {
            wantRegistered = !released && active && usesGyro();
            isRegistered = registered;
        }
        if (wantRegistered == isRegistered) {
            return;
        }
        if (wantRegistered) {
            registerSensor();
        } else {
            unregisterSensor();
        }
    }

    private void registerSensor() {
        if (sensorManager == null) {
            return;
        }
        synchronized (sensorOpLock) {
            synchronized (animLock) {
                if (registered || released || !active || !usesGyro()) {
                    return;
                }
            }
            Sensor gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            if (gyro == null) {
                gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED);
            }
            if (gyro == null) {
                return;
            }
            refreshCachedSurfaceRotation();
            boolean ok = false;
            try {
                ok = mainHandler != null
                        ? sensorManager.registerListener(this, gyro, GYRO_SAMPLING_PERIOD_US, mainHandler)
                        : sensorManager.registerListener(this, gyro, GYRO_SAMPLING_PERIOD_US);
            } catch (RuntimeException e) {
                try {
                    ok = mainHandler != null
                            ? sensorManager.registerListener(
                                    this, gyro, SensorManager.SENSOR_DELAY_UI, mainHandler)
                            : sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_UI);
                } catch (RuntimeException ignored) {
                    ok = false;
                }
            }
            final boolean keepRegistered;
            synchronized (animLock) {
                keepRegistered = ok && !released && active && usesGyro();
                registered = keepRegistered;
                lastTimestampNs = 0L;
            }
            if (ok && !keepRegistered) {
                try {
                    sensorManager.unregisterListener(this);
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }
    }

    private void unregisterSensor() {
        if (sensorManager == null) {
            return;
        }
        synchronized (sensorOpLock) {
            final boolean wasRegistered;
            synchronized (animLock) {
                wasRegistered = registered;
                registered = false;
                lastTimestampNs = 0L;
            }
            if (wasRegistered) {
                try {
                    sensorManager.unregisterListener(this);
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }
    }

    private void refreshCachedSurfaceRotation() {
        cachedSurfaceRotation = currentSurfaceRotation();
    }

    private int currentSurfaceRotation() {
        if (displayManager == null) {
            return Surface.ROTATION_0;
        }
        try {
            final Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
            return display != null ? display.getRotation() : Surface.ROTATION_0;
        } catch (RuntimeException ignored) {
            return Surface.ROTATION_0;
        }
    }

    private void dispatchPosition(boolean force) {
        final float x;
        final float y;
        final boolean notify;
        synchronized (animLock) {
            if (released) {
                return;
            }
            final float curScrollX = scrollAnimator.getPositionX();
            final float curScrollStep = scrollAnimator.getNativeStep();
            final boolean curScrollObserved = scrollAnimator.isScrollObserved();
            final float curHomeOffset = scrollAnimator.getAnchorReferenceOffset();
            final float curGyroX = gyroState.smoothedX;
            final float curGyroY = gyroState.smoothedY;
            combinePosition(
                    parallaxMode,
                    isPreview,
                    curScrollX,
                    curScrollStep,
                    curScrollObserved,
                    scrollParallaxStrength,
                    curGyroX,
                    curGyroY,
                    combinedOut);
            x = combinedOut[0];
            y = combinedOut[1];
            final boolean settledAtZero = usesGyro()
                    && curGyroX == 0.0f
                    && curGyroY == 0.0f
                    && (Float.compare(x, lastDispatchedX) != 0
                    || Float.compare(y, lastDispatchedY) != 0);
            final boolean inputsChanged = Float.isNaN(lastDispatchedScrollX)
                    || Math.abs(curScrollX - lastDispatchedScrollX) >= DISPATCH_EPS
                    || Math.abs(curGyroX - lastDispatchedGyroX) >= DISPATCH_EPS
                    || Math.abs(curGyroY - lastDispatchedGyroY) >= DISPATCH_EPS
                    || Math.abs(curHomeOffset - lastDispatchedHomeOffset) >= DISPATCH_EPS
                    || Float.compare(scrollParallaxStrength, lastDispatchedScrollStrength) != 0
                    || curScrollObserved != lastDispatchedScrollObserved;
            notify = force
                    || settledAtZero
                    || scrollAnimator.isAnimating()
                    || inputsChanged
                    || Math.abs(x - lastDispatchedX) >= DISPATCH_EPS
                    || Math.abs(y - lastDispatchedY) >= DISPATCH_EPS;
            if (notify) {
                lastDispatchedX = x;
                lastDispatchedY = y;
                lastDispatchedScrollX = curScrollX;
                lastDispatchedGyroX = curGyroX;
                lastDispatchedGyroY = curGyroY;
                lastDispatchedHomeOffset = curHomeOffset;
                lastDispatchedScrollStrength = scrollParallaxStrength;
                lastDispatchedScrollObserved = curScrollObserved;
            }
        }
        if (notify && listener != null) {
            listener.onPosition(x, y);
        }
    }

    private static float clampRange(float v, float min, float max) {
        if (!Float.isFinite(v)) {
            return 0.5f * (min + max);
        }
        return Math.max(min, Math.min(max, v));
    }
}
