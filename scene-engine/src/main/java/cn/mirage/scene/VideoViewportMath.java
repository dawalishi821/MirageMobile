package cn.mirage.scene;

/**
 * Computes normalized OpenGL quad scale and translation for video wallpaper fill modes and parallax.
 */
final class VideoViewportMath {
    static final class Transform {
        final float scaleX;
        final float scaleY;
        final float offsetX;
        final float offsetY;

        Transform(float scaleX, float scaleY, float offsetX, float offsetY) {
            this.scaleX = scaleX;
            this.scaleY = scaleY;
            this.offsetX = offsetX;
            this.offsetY = offsetY;
        }
    }

    private VideoViewportMath() {}

    static Transform compute(
            int videoWidth,
            int videoHeight,
            int surfaceWidth,
            int surfaceHeight,
            int fillMode,
            float positionX,
            float positionY) {
        return compute(
                videoWidth,
                videoHeight,
                surfaceWidth,
                surfaceHeight,
                fillMode,
                positionX,
                positionY,
                PreviewViewportMath.MIN_ZOOM);
    }

    static Transform compute(
            int videoWidth,
            int videoHeight,
            int surfaceWidth,
            int surfaceHeight,
            int fillMode,
            float positionX,
            float positionY,
            float zoom) {
        final float[] out = new float[4];
        computeInto(
                videoWidth,
                videoHeight,
                surfaceWidth,
                surfaceHeight,
                fillMode,
                positionX,
                positionY,
                zoom,
                out);
        return new Transform(out[0], out[1], out[2], out[3]);
    }

    /**
     * Zero-allocation variant of {@link #compute} writing {@code [scaleX, scaleY, offsetX, offsetY]}
     * into {@code outScaleOffset4}.
     */
    static void computeInto(
            int videoWidth,
            int videoHeight,
            int surfaceWidth,
            int surfaceHeight,
            int fillMode,
            float positionX,
            float positionY,
            float zoom,
            float[] outScaleOffset4) {
        final float safeZoom = PreviewViewportMath.clampZoom(zoom);
        if (videoWidth <= 0 || videoHeight <= 0 || surfaceWidth <= 0 || surfaceHeight <= 0) {
            outScaleOffset4[0] = safeZoom;
            outScaleOffset4[1] = safeZoom;
            outScaleOffset4[2] = 0.0f;
            outScaleOffset4[3] = 0.0f;
            return;
        }
        final int mode = SceneConfig.clampFillMode(fillMode);
        final float baseScaleX;
        final float baseScaleY;
        if (mode == SceneConfig.FILL_STRETCH) {
            baseScaleX = 1.0f;
            baseScaleY = 1.0f;
        } else {
            final float videoAspect = (float) videoWidth / (float) videoHeight;
            final float surfaceAspect = (float) surfaceWidth / (float) surfaceHeight;
            if (mode == SceneConfig.FILL_ASPECT_FIT) {
                if (videoAspect > surfaceAspect) {
                    baseScaleX = 1.0f;
                    baseScaleY = surfaceAspect / videoAspect;
                } else {
                    baseScaleX = videoAspect / surfaceAspect;
                    baseScaleY = 1.0f;
                }
            } else {
                if (videoAspect > surfaceAspect) {
                    baseScaleX = videoAspect / surfaceAspect;
                    baseScaleY = 1.0f;
                } else {
                    baseScaleX = 1.0f;
                    baseScaleY = surfaceAspect / videoAspect;
                }
            }
        }
        final float scaleX = baseScaleX * safeZoom;
        final float scaleY = baseScaleY * safeZoom;
        final float overflowX = Math.max(0.0f, scaleX - 1.0f);
        final float overflowY = Math.max(0.0f, scaleY - 1.0f);
        final float px = PreviewViewportMath.clampUnit(positionX);
        final float py = PreviewViewportMath.clampUnit(positionY);
        final float offsetX = (0.5f - px) * 2.0f * overflowX;
        final float offsetY = (py - 0.5f) * 2.0f * overflowY;
        outScaleOffset4[0] = scaleX;
        outScaleOffset4[1] = scaleY;
        outScaleOffset4[2] = offsetX;
        outScaleOffset4[3] = offsetY;
    }
}
