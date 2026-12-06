package cn.mirage.mobilehelper;

import cn.mirage.scene.WallpaperBakeConfig;

/**
 * Computes crop preview box geometry and normalized pan coordinates ({@code positionX, positionY})
 * for aligning wide/tall wallpapers into the target offline bake video aspect ratio.
 */
final class BakeAlignmentMath {
    enum Axis { NONE, HORIZONTAL, VERTICAL }

    record Geometry(
            float previewAspect,
            Axis axis,
            float cropWidthFrac,
            float cropHeightFrac,
            float cropLeftFrac,
            float cropTopFrac,
            float positionX,
            float positionY) {}

    static final float ASPECT_EPS = 0.02f;
    static final float DEFAULT_SOURCE_ASPECT = 16f / 9f;
    static final float MIN_PREVIEW_ASPECT = 0.45f;
    static final float MAX_PREVIEW_ASPECT = 2.6f;
    static final float MIN_CROP_FRAC = 0.12f;
    static final float MAX_CROP_FRAC = 0.95f;

    private BakeAlignmentMath() {}

    static Geometry compute(
            float sourceAspect,
            float bitmapAspect,
            int outputWidth,
            int outputHeight,
            float align) {
        float safeAlign = WallpaperBakeConfig.clampPosition(align);
        float targetAspect = (outputWidth > 0 && outputHeight > 0)
                ? ((float) outputWidth / (float) outputHeight)
                : (9f / 16f);
        boolean validSource = Float.isFinite(sourceAspect) && sourceAspect > 0.05f && sourceAspect < 20f;
        boolean validBmp = Float.isFinite(bitmapAspect) && bitmapAspect > 0.05f && bitmapAspect < 20f;
        float effectiveSource = validSource
                ? sourceAspect
                : (validBmp ? bitmapAspect : DEFAULT_SOURCE_ASPECT);
        float previewAspect = clamp(
                validBmp ? bitmapAspect : effectiveSource,
                MIN_PREVIEW_ASPECT,
                MAX_PREVIEW_ASPECT);

        if (effectiveSource > targetAspect * (1f + ASPECT_EPS)) {
            float basisAspect = (previewAspect > targetAspect * (1f + ASPECT_EPS))
                    ? previewAspect
                    : effectiveSource;
            float cropW = clamp(targetAspect / basisAspect, MIN_CROP_FRAC, MAX_CROP_FRAC);
            float cropLeft = safeAlign * (1f - cropW);
            return new Geometry(
                    previewAspect,
                    Axis.HORIZONTAL,
                    cropW,
                    1f,
                    cropLeft,
                    0f,
                    safeAlign,
                    WallpaperBakeConfig.DEFAULT_POSITION);
        }

        if (targetAspect > effectiveSource * (1f + ASPECT_EPS)) {
            float basisAspect = (targetAspect > previewAspect * (1f + ASPECT_EPS))
                    ? previewAspect
                    : effectiveSource;
            float cropH = clamp(basisAspect / targetAspect, MIN_CROP_FRAC, MAX_CROP_FRAC);
            float cropTop = safeAlign * (1f - cropH);
            return new Geometry(
                    previewAspect,
                    Axis.VERTICAL,
                    1f,
                    cropH,
                    0f,
                    cropTop,
                    WallpaperBakeConfig.DEFAULT_POSITION,
                    safeAlign);
        }

        return new Geometry(
                previewAspect,
                Axis.NONE,
                1f,
                1f,
                0f,
                0f,
                WallpaperBakeConfig.DEFAULT_POSITION,
                WallpaperBakeConfig.DEFAULT_POSITION);
    }

    private static float clamp(float value, float min, float max) {
        if (!Float.isFinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }
}
