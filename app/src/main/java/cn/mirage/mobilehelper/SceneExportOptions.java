package cn.mirage.mobilehelper;

import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.WallpaperBakeConfig;

record SceneExportOptions(
        int reduction,
        boolean pixelArt,
        boolean bakeVideo,
        int bakeShortEdge,
        int bakeFps,
        int bakeDurationSeconds,
        int bakeWarmupSeconds,
        boolean bakeIncludeAudio,
        float bakePositionX,
        float bakePositionY,
        boolean bakeCropAlign,
        int bakeCustomWidth,
        int bakeCustomHeight,
        boolean bakeUseHevc) {
    static final SceneExportOptions DEFAULT = new SceneExportOptions(4, false);

    SceneExportOptions(int reduction, boolean pixelArt) {
        this(
                reduction,
                pixelArt,
                false,
                WallpaperBakeConfig.DEFAULT_SHORT_EDGE,
                WallpaperBakeConfig.DEFAULT_FPS,
                WallpaperBakeConfig.DEFAULT_DURATION_SEC,
                WallpaperBakeConfig.DEFAULT_WARMUP_SEC,
                true,
                WallpaperBakeConfig.DEFAULT_POSITION,
                WallpaperBakeConfig.DEFAULT_POSITION,
                true,
                0,
                0,
                false);
    }

    SceneExportOptions(
            int reduction,
            boolean pixelArt,
            boolean bakeVideo,
            int bakeShortEdge,
            int bakeFps,
            int bakeDurationSeconds,
            int bakeWarmupSeconds,
            boolean bakeIncludeAudio) {
        this(
                reduction,
                pixelArt,
                bakeVideo,
                bakeShortEdge,
                bakeFps,
                bakeDurationSeconds,
                bakeWarmupSeconds,
                bakeIncludeAudio,
                WallpaperBakeConfig.DEFAULT_POSITION,
                WallpaperBakeConfig.DEFAULT_POSITION,
                true,
                0,
                0,
                false);
    }

    SceneExportOptions(
            int reduction,
            boolean pixelArt,
            boolean bakeVideo,
            int bakeShortEdge,
            int bakeFps,
            int bakeDurationSeconds,
            int bakeWarmupSeconds,
            boolean bakeIncludeAudio,
            float bakePositionX,
            float bakePositionY) {
        this(
                reduction,
                pixelArt,
                bakeVideo,
                bakeShortEdge,
                bakeFps,
                bakeDurationSeconds,
                bakeWarmupSeconds,
                bakeIncludeAudio,
                bakePositionX,
                bakePositionY,
                true,
                0,
                0,
                false);
    }

    SceneExportOptions(
            int reduction,
            boolean pixelArt,
            boolean bakeVideo,
            int bakeShortEdge,
            int bakeFps,
            int bakeDurationSeconds,
            int bakeWarmupSeconds,
            boolean bakeIncludeAudio,
            float bakePositionX,
            float bakePositionY,
            boolean bakeCropAlign,
            int bakeCustomWidth,
            int bakeCustomHeight) {
        this(
                reduction,
                pixelArt,
                bakeVideo,
                bakeShortEdge,
                bakeFps,
                bakeDurationSeconds,
                bakeWarmupSeconds,
                bakeIncludeAudio,
                bakePositionX,
                bakePositionY,
                bakeCropAlign,
                bakeCustomWidth,
                bakeCustomHeight,
                false);
    }

    SceneExportOptions {
        if (reduction != 1 && reduction != 2 && reduction != 4) {
            reduction = 4;
        }
        if (bakeShortEdge != 720 && bakeShortEdge != 1080) {
            bakeShortEdge = WallpaperBakeConfig.DEFAULT_SHORT_EDGE;
        }
        if (bakeFps != 24 && bakeFps != 30 && bakeFps != 60) {
            bakeFps = WallpaperBakeConfig.DEFAULT_FPS;
        }
        bakeDurationSeconds = WallpaperBakeConfig.clampDurationSeconds(bakeDurationSeconds);
        bakeWarmupSeconds = WallpaperBakeConfig.clampWarmupSeconds(bakeWarmupSeconds);
        bakePositionX = WallpaperBakeConfig.clampPosition(bakePositionX);
        bakePositionY = WallpaperBakeConfig.clampPosition(bakePositionY);
        if (bakeCustomWidth > 0 && bakeCustomHeight > 0) {
            int[] normalized = WallpaperBakeConfig.resolveCustomResolution(bakeCustomWidth, bakeCustomHeight);
            bakeCustomWidth = normalized[0];
            bakeCustomHeight = normalized[1];
        } else {
            bakeCustomWidth = 0;
            bakeCustomHeight = 0;
        }
    }

    boolean hasBakeCustomResolution() {
        return bakeCustomWidth > 0 && bakeCustomHeight > 0;
    }

    int bakeFillMode() {
        return bakeCropAlign ? SceneConfig.FILL_ASPECT_CROP : SceneConfig.FILL_ASPECT_FIT;
    }

    int[] resolveBakeDimensions(int screenW, int screenH, float contentAspect) {
        if (hasBakeCustomResolution()) {
            return new int[]{bakeCustomWidth, bakeCustomHeight};
        }
        if (bakeCropAlign) {
            return WallpaperBakeConfig.resolveResolutionForShortEdge(bakeShortEdge, screenW, screenH);
        }
        float effectiveAspect = (Float.isFinite(contentAspect) && contentAspect >= 0.05f && contentAspect <= 20f)
                ? contentAspect
                : BakeAlignmentMath.DEFAULT_SOURCE_ASPECT;
        return WallpaperBakeConfig.resolveResolutionForAspect(bakeShortEdge, effectiveAspect, screenW, screenH);
    }

    int factor(int width, int height) { return Math.min(width, height) > 128 ? reduction : 1; }
}
