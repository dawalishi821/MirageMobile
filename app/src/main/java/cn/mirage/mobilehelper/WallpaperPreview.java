package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ScrollView;

/** Keeps the complete image centered in the visible part of a fixed-size preview slot. */
@android.annotation.SuppressLint("ViewConstructor")
final class WallpaperPreview extends FrameLayout {
    private static final int MAX_SIDE_DP = 440;
    private final ImageView image;
    private final Rect visible = new Rect();
    private final Rect scrollBounds = new Rect();
    private final Matrix transform = new Matrix();
    private final ViewTreeObserver.OnPreDrawListener updatePreview = this::updateTransforms;
    private ScrollView scrollViewport;
    private LocalVideoPreview video;
    private boolean videoActive;
    private boolean desiredVideoShown;
    private boolean videoSyncPosted;
    private final Runnable syncVideoVisibility = () -> {
        videoSyncPosted = false;
        if (video == null) {
            return;
        }
        if (desiredVideoShown && isAttachedToWindow() && videoActive && hasWindowFocus()) {
            video.show();
        } else {
            video.hide();
        }
    };
    private PreviewTransform geometry;
    private int sourceWidth, sourceHeight, viewportWidth, viewportHeight;
    private int heroMaxHeightDp;
    private float heroHeightFraction = 0.30f;
    private float heroAspectFactor = 0.66f;
    private float squareHeightFraction = 0.50f;

    WallpaperPreview(Context context, ImageView image) {
        super(context);
        this.image = image;
        addView(image, new LayoutParams(MATCH_PARENT, MATCH_PARENT));
    }

    void setHeroMaxHeightDp(int maxHeightDp) {
        if (heroMaxHeightDp != maxHeightDp) {
            heroMaxHeightDp = Math.max(0, maxHeightDp);
            requestLayout();
        }
    }

    void setHeroSizing(int maxHeightDp, float heightFraction, float aspectFactor) {
        int cleanMax = Math.max(0, maxHeightDp);
        float cleanHeightFrac = Math.max(0.20f, Math.min(0.75f, heightFraction));
        float cleanAspect = Math.max(0.45f, Math.min(1.0f, aspectFactor));
        if (heroMaxHeightDp != cleanMax
                || Float.compare(heroHeightFraction, cleanHeightFrac) != 0
                || Float.compare(heroAspectFactor, cleanAspect) != 0) {
            heroMaxHeightDp = cleanMax;
            heroHeightFraction = cleanHeightFrac;
            heroAspectFactor = cleanAspect;
            requestLayout();
        }
    }

    void setSquareHeightFraction(float fraction) {
        float clean = Math.max(0.35f, Math.min(0.70f, fraction));
        if (Float.compare(squareHeightFraction, clean) != 0) {
            squareHeightFraction = clean;
            requestLayout();
        }
    }

    private void hideVideoImmediately() {
        removeCallbacks(syncVideoVisibility);
        videoSyncPosted = false;
        desiredVideoShown = false;
        if (video != null) {
            video.hide();
        }
        image.setVisibility(VISIBLE);
    }

    void setVideo(WorkshopTasks.Downloaded item) {
        hideVideoImmediately();
        video = new LocalVideoPreview(this, item, false, rendering ->
                image.setVisibility(rendering ? INVISIBLE : VISIBLE));
        if (videoActive) {
            postInvalidateOnAnimation();
        }
    }

    boolean hasVideo() {
        return video != null && video.available();
    }

    void setVideoActive(boolean active) {
        if (video == null || videoActive == active) {
            return;
        }
        videoActive = active;
        if (active) {
            postInvalidateOnAnimation();
        } else {
            hideVideoImmediately();
        }
    }

    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (video == null) {
            return;
        }
        if (hasWindowFocus && videoActive) {
            postInvalidateOnAnimation();
        } else {
            hideVideoImmediately();
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        for (ViewParent parent = getParent(); parent != null; parent = parent.getParent()) {
            if (parent instanceof ScrollView scroll) {
                scrollViewport = scroll;
                break;
            }
        }
        getViewTreeObserver().addOnPreDrawListener(updatePreview);
    }

    @Override protected void onDetachedFromWindow() {
        hideVideoImmediately();
        if (getViewTreeObserver().isAlive()) {
            getViewTreeObserver().removeOnPreDrawListener(updatePreview);
        }
        scrollViewport = null;
        super.onDetachedFromWindow();
    }

    private boolean getVisibleBounds() {
        if (!isShown() || !getLocalVisibleRect(visible)) {
            return false;
        }
        if (scrollViewport == null) {
            return true;
        }
        // The Compose dialog can clip the hosted ScrollView beyond what getLocalVisibleRect reports.
        scrollViewport.getDrawingRect(scrollBounds);
        if (scrollViewport.getClipToPadding()) {
            scrollBounds.left += scrollViewport.getPaddingLeft();
            scrollBounds.top += scrollViewport.getPaddingTop();
            scrollBounds.right -= scrollViewport.getPaddingRight();
            scrollBounds.bottom -= scrollViewport.getPaddingBottom();
        }
        scrollViewport.offsetRectIntoDescendantCoords(this, scrollBounds);
        return visible.intersect(scrollBounds);
    }

    private boolean updateTransforms() {
        boolean shown = getVisibleBounds();
        if (video != null) {
            boolean wantVideo = shown && videoActive && hasWindowFocus()
                    && visible.height() >= SimpleScreen.dp(getContext(), 48);
            if (wantVideo != desiredVideoShown) {
                desiredVideoShown = wantVideo;
                if (!videoSyncPosted) {
                    videoSyncPosted = true;
                    // Never add/remove child views synchronously inside OnPreDrawListener.
                    post(syncVideoVisibility);
                }
            }
        }
        if (!shown) {
            return true;
        }
        int imageLeft = image.getLeft() + image.getPaddingLeft();
        int imageTop = image.getTop() + image.getPaddingTop();
        int left = Math.max(visible.left, imageLeft);
        int top = Math.max(visible.top, imageTop);
        int right = Math.min(visible.right, image.getRight() - image.getPaddingRight());
        int bottom = Math.min(visible.bottom, image.getBottom() - image.getPaddingBottom());
        if (right <= left || bottom <= top) {
            return true;
        }
        if (video != null) {
            video.setViewport(left, top, right, bottom);
        }

        float overlaySide = Math.min(right - left, bottom - top);
        var drawable = image.getDrawable();
        if (drawable != null && drawable.getIntrinsicWidth() > 0 && drawable.getIntrinsicHeight() > 0) {
            if (geometry == null || sourceWidth != drawable.getIntrinsicWidth()
                    || sourceHeight != drawable.getIntrinsicHeight() || viewportWidth != right - left
                    || viewportHeight != bottom - top) {
                sourceWidth = drawable.getIntrinsicWidth();
                sourceHeight = drawable.getIntrinsicHeight();
                viewportWidth = right - left;
                viewportHeight = bottom - top;
                geometry = PreviewTransform.fit(sourceWidth, sourceHeight, viewportWidth, viewportHeight);
            }
            transform.setScale(geometry.scale(), geometry.scale());
            transform.postTranslate(left - imageLeft + geometry.x(), top - imageTop + geometry.y());
            // Do not mutate layout or invalidate an unchanged image on every rendered frame.
            if (image.getScaleType() != ImageView.ScaleType.MATRIX) {
                image.setScaleType(ImageView.ScaleType.MATRIX);
            }
            if (!transform.equals(image.getImageMatrix())) {
                image.setImageMatrix(transform);
            }
            overlaySide = Math.min(sourceWidth, sourceHeight) * geometry.scale();
        }
        if (getChildAt(getChildCount() - 1) instanceof WorkshopTaskProgress progress && progress.getWidth() > 0) {
            // Scale the whole overlay about the center of the fitted artwork.
            float scale = overlaySide / progress.getWidth();
            progress.setScaleX(scale);
            progress.setScaleY(scale);
            progress.setTranslationX((left + right) / 2f - progress.getLeft() - progress.getWidth() / 2f);
            progress.setTranslationY((top + bottom) / 2f - progress.getTop() - progress.getHeight() / 2f);
        }
        return true;
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int screenHeight = getResources().getConfiguration().screenHeightDp;
        if (heroMaxHeightDp > 0) {
            int width = MeasureSpec.getSize(widthSpec);
            int capDp = screenHeight > 0
                    ? Math.min(heroMaxHeightDp, Math.max(168, (int) (screenHeight * heroHeightFraction)))
                    : heroMaxHeightDp;
            int maxHeightPx = SimpleScreen.dp(getContext(), capDp);
            int height = width > 0
                    ? Math.min(maxHeightPx, Math.round(width * heroAspectFactor))
                    : maxHeightPx;
            super.onMeasure(
                    MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(Math.max(1, height), MeasureSpec.EXACTLY));
            return;
        }
        int maxSide = SimpleScreen.dp(
                getContext(),
                screenHeight > 0
                        ? Math.min(MAX_SIDE_DP, Math.round(screenHeight * squareHeightFraction))
                        : MAX_SIDE_DP);
        int side = Math.min(maxSide, MeasureSpec.getSize(widthSpec));
        int square = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY);
        // Changing the slot's height while scrolling would change the scroll range and cause jumps.
        super.onMeasure(square, square);
    }
}
