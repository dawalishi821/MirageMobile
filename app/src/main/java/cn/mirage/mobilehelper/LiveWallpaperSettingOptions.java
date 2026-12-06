package cn.mirage.mobilehelper;

import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.VideoWallpaperState;

import java.util.Locale;

/**
 * Shared option tables, localized labels, and parsing helpers for live wallpaper settings screens.
 */
final class LiveWallpaperSettingOptions {
    static final int[] FPS_VALUES = {60, 30, 0};
    static final float[] RENDER_SCALES = {SceneConfig.SCALE_AUTO, 1.0f, 0.75f, 0.50f};

    private LiveWallpaperSettingOptions() {}

    static String[] fpsLabels() {
        return new String[]{
                AppLocale.tr("60 FPS（推荐）", "60 FPS (Recommended)"),
                AppLocale.tr("30 FPS（省电）", "30 FPS (Power Saver)"),
                AppLocale.tr("不限（跟随屏幕/视频）", "Unlimited (Match Display/Video)"),
        };
    }

    static String[] renderScaleLabels() {
        return new String[]{
                AppLocale.tr("自动（推荐）", "Auto (Recommended)"),
                AppLocale.tr("原生 100%", "Native 100%"),
                AppLocale.tr("高清 75%", "High 75%"),
                AppLocale.tr("省电 50%", "Power Saver 50%"),
        };
    }

    static String notApplicableSummary(String currentTypeLabel) {
        return AppLocale.trf(
                "当前为%s壁纸，不生效",
                "Not applicable to %s wallpapers",
                AppLocale.isEnglish()
                        ? currentTypeLabel.toLowerCase(Locale.ROOT)
                        : currentTypeLabel);
    }

    static int parseCustomParallaxStrengthPercent(String raw) {
        if (raw == null) {
            return -1;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            if (parsed < VideoWallpaperState.MIN_PARALLAX_STRENGTH_PERCENT
                    || parsed > VideoWallpaperState.MAX_PARALLAX_STRENGTH_PERCENT) {
                return -1;
            }
            return parsed;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    static int indexOfInt(int[] values, int target, int fallbackIdx) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == target) {
                return i;
            }
        }
        return fallbackIdx;
    }

    static int indexOfRenderScale(float renderScale) {
        float normalized = VideoWallpaperState.normalizeRenderScale(renderScale);
        if (normalized <= 0.0f) {
            return 0;
        }
        return indexOfClosestFloatFrom(RENDER_SCALES, normalized, 1, 1);
    }

    static int indexOfClosestFloatFrom(
            float[] values, float target, int startIdx, int fallbackIdx) {
        if (!Float.isFinite(target)) {
            return fallbackIdx;
        }
        int bestIdx = fallbackIdx;
        float bestDiff = Float.MAX_VALUE;
        for (int i = startIdx; i < values.length; i++) {
            float diff = Math.abs(values[i] - target);
            if (diff < bestDiff) {
                bestDiff = diff;
                bestIdx = i;
            }
        }
        return bestIdx;
    }
}
