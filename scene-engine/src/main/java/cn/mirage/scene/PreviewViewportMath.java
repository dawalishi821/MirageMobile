package cn.mirage.scene;

/**
 * Pure viewport math for live preview zoom and pan across {@code scene}, {@code video}, and
 * {@code web} wallpaper backends.
 */
final class PreviewViewportMath {
    static final float MIN_ZOOM = 1.0f;
    static final float MAX_ZOOM = 4.0f;
    static final float DOUBLE_TAP_ZOOM = 2.0f;
    static final float CENTER = 0.5f;
    static final float ZOOM_EPS = 0.005f;
    static final float POS_EPS = 0.005f;
    static final float FALLBACK_CROP_LANDSCAPE_SCALE = 2.35f;

    static final class State {
        static final State DEFAULT = new State(MIN_ZOOM, CENTER, CENTER);

        final float zoom;
        final float posX;
        final float posY;

        State(float zoom, float posX, float posY) {
            this.zoom = clampZoom(zoom);
            this.posX = clampUnit(posX);
            this.posY = clampUnit(posY);
        }

        boolean isDefault() {
            return zoom <= MIN_ZOOM + ZOOM_EPS
                    && Math.abs(posX - CENTER) < POS_EPS
                    && Math.abs(posY - CENTER) < POS_EPS;
        }
    }

    static final class Overflow {
        final float x;
        final float y;

        Overflow(float x, float y) {
            this.x = Math.max(0.0f, Float.isFinite(x) ? x : 0.0f);
            this.y = Math.max(0.0f, Float.isFinite(y) ? y : 0.0f);
        }

        boolean canPanX() {
            return x > 1e-4f;
        }

        boolean canPanY() {
            return y > 1e-4f;
        }
    }

    private PreviewViewportMath() {}

    static float clampZoom(float zoom) {
        if (!Float.isFinite(zoom)) {
            return MIN_ZOOM;
        }
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom));
    }

    static float clampUnit(float v) {
        if (!Float.isFinite(v)) {
            return CENTER;
        }
        return Math.max(0.0f, Math.min(1.0f, v));
    }

    static Overflow computeOverflow(
            float contentAspect,
            int viewWidth,
            int viewHeight,
            int fillMode,
            float zoom,
            boolean allowVerticalCrop) {
        final float safeZoom = clampZoom(zoom);
        final int mode = SceneConfig.clampFillMode(fillMode);
        if (viewWidth <= 0 || viewHeight <= 0) {
            final float fallback = Math.max(0.0f, safeZoom - 1.0f);
            return new Overflow(fallback, fallback);
        }
        final float viewAspect = (float) viewWidth / (float) viewHeight;
        final float baseScaleX;
        final float baseScaleY;
        if (!Float.isFinite(contentAspect) || contentAspect <= 0.0f) {
            if (mode == SceneConfig.FILL_ASPECT_CROP && viewAspect < 1.0f) {
                baseScaleX = FALLBACK_CROP_LANDSCAPE_SCALE;
                baseScaleY = 1.0f;
            } else {
                baseScaleX = 1.0f;
                baseScaleY = 1.0f;
            }
        } else if (mode == SceneConfig.FILL_STRETCH) {
            baseScaleX = 1.0f;
            baseScaleY = 1.0f;
        } else if (mode == SceneConfig.FILL_ASPECT_FIT) {
            if (!allowVerticalCrop) {
                baseScaleX = 1.0f;
                baseScaleY = 1.0f;
            } else if (contentAspect > viewAspect) {
                baseScaleX = 1.0f;
                baseScaleY = viewAspect / contentAspect;
            } else {
                baseScaleX = contentAspect / viewAspect;
                baseScaleY = 1.0f;
            }
        } else {
            baseScaleX = Math.max(1.0f, contentAspect / viewAspect);
            baseScaleY = allowVerticalCrop ? Math.max(1.0f, viewAspect / contentAspect) : 1.0f;
        }
        return new Overflow(
                Math.max(0.0f, baseScaleX * safeZoom - 1.0f),
                Math.max(0.0f, baseScaleY * safeZoom - 1.0f));
    }

    static State applyDrag(
            State current,
            float dxPx,
            float dyPx,
            float contentAspect,
            int viewWidth,
            int viewHeight,
            int fillMode,
            boolean allowVerticalCrop) {
        final State safe = current != null ? current : State.DEFAULT;
        if (viewWidth <= 0 || viewHeight <= 0) {
            return new State(safe.zoom, safe.posX, safe.posY);
        }
        final float safeDx = Float.isFinite(dxPx) ? dxPx : 0.0f;
        final float safeDy = Float.isFinite(dyPx) ? dyPx : 0.0f;
        final Overflow ov = computeOverflow(
                contentAspect, viewWidth, viewHeight, fillMode, safe.zoom, allowVerticalCrop);
        final float oldShiftX = (1.0f - 2.0f * safe.posX) * ov.x;
        final float oldShiftY = (1.0f - 2.0f * safe.posY) * ov.y;
        final float newShiftX = clampSym(oldShiftX + (2.0f * safeDx) / (float) viewWidth, ov.x);
        final float newShiftY = clampSym(oldShiftY + (2.0f * safeDy) / (float) viewHeight, ov.y);
        final float newPosX = shiftToPos(newShiftX, ov.x);
        final float newPosY = shiftToPos(newShiftY, ov.y);
        return new State(safe.zoom, newPosX, newPosY);
    }

    static State applyZoomAt(
            State current,
            float scaleFactor,
            float focusXPx,
            float focusYPx,
            float panDxPx,
            float panDyPx,
            float contentAspect,
            int viewWidth,
            int viewHeight,
            int fillMode,
            boolean allowVerticalCrop) {
        final State safe = current != null ? current : State.DEFAULT;
        final float oldZoom = clampZoom(safe.zoom);
        final float safeFactor = (Float.isFinite(scaleFactor) && scaleFactor > 0.0f) ? scaleFactor : 1.0f;
        final float newZoom = clampZoom(oldZoom * safeFactor);
        if (viewWidth <= 0 || viewHeight <= 0) {
            return new State(newZoom, safe.posX, safe.posY);
        }
        final float ratio = newZoom / oldZoom;
        final Overflow oldOv = computeOverflow(
                contentAspect, viewWidth, viewHeight, fillMode, oldZoom, allowVerticalCrop);
        final Overflow newOv = computeOverflow(
                contentAspect, viewWidth, viewHeight, fillMode, newZoom, allowVerticalCrop);
        final float fx = Float.isFinite(focusXPx)
                ? clampSym((2.0f * focusXPx) / (float) viewWidth - 1.0f, 1.0f) : 0.0f;
        final float fy = Float.isFinite(focusYPx)
                ? clampSym((2.0f * focusYPx) / (float) viewHeight - 1.0f, 1.0f) : 0.0f;
        final float safePanDx = Float.isFinite(panDxPx) ? panDxPx : 0.0f;
        final float safePanDy = Float.isFinite(panDyPx) ? panDyPx : 0.0f;
        final float oldShiftX = (1.0f - 2.0f * safe.posX) * oldOv.x;
        final float oldShiftY = (1.0f - 2.0f * safe.posY) * oldOv.y;
        final float newShiftX = clampSym(
                fx + (2.0f * safePanDx) / (float) viewWidth - ratio * (fx - oldShiftX), newOv.x);
        final float newShiftY = clampSym(
                fy + (2.0f * safePanDy) / (float) viewHeight - ratio * (fy - oldShiftY), newOv.y);
        return new State(newZoom, shiftToPos(newShiftX, newOv.x), shiftToPos(newShiftY, newOv.y));
    }

    static State toggleDoubleTapZoom(
            State current,
            float tapXPx,
            float tapYPx,
            float contentAspect,
            int viewWidth,
            int viewHeight,
            int fillMode,
            boolean allowVerticalCrop) {
        final State safe = current != null ? current : State.DEFAULT;
        final float oldZoom = clampZoom(safe.zoom);
        if (oldZoom > MIN_ZOOM + 0.05f) {
            return State.DEFAULT;
        }
        return applyZoomAt(
                safe,
                DOUBLE_TAP_ZOOM / oldZoom,
                tapXPx,
                tapYPx,
                0.0f,
                0.0f,
                contentAspect,
                viewWidth,
                viewHeight,
                fillMode,
                allowVerticalCrop);
    }

    static State reclampForViewportChange(
            State current,
            float contentAspect,
            int viewWidth,
            int viewHeight,
            int fillMode,
            boolean allowVerticalCrop) {
        final State safe = current != null ? current : State.DEFAULT;
        final Overflow ov = computeOverflow(
                contentAspect, viewWidth, viewHeight, fillMode, safe.zoom, allowVerticalCrop);
        final float nextX = ov.canPanX() ? safe.posX : CENTER;
        final float nextY = ov.canPanY() ? safe.posY : CENTER;
        return new State(safe.zoom, nextX, nextY);
    }

    private static float clampSym(float v, float bound) {
        if (!Float.isFinite(v) || bound <= 0.0f) {
            return 0.0f;
        }
        return Math.max(-bound, Math.min(bound, v));
    }

    private static float shiftToPos(float shift, float overflow) {
        if (overflow <= 1e-5f) {
            return CENTER;
        }
        return clampUnit(CENTER - shift / (2.0f * overflow));
    }
}
