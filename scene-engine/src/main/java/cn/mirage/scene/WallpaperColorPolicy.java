package cn.mirage.scene;

import android.app.WallpaperColors;
import android.graphics.Color;
import android.os.Build;

/**
 * Resolves Material You {@link WallpaperColors} output and dark/light system UI hint overrides
 * from {@link VideoWallpaperState}.
 */
final class WallpaperColorPolicy {
    static final int HINT_SUPPORTS_DARK_TEXT = 1;
    static final int HINT_SUPPORTS_DARK_THEME = 2;
    static final int COLOR_BLACK = 0xFF000000;
    static final int COLOR_WHITE = 0xFFFFFFFF;

    static final class Spec {
        enum Mode {
            DISABLED,
            FALLBACK,
            COLORS
        }

        final Mode mode;
        final int primary;
        final int secondary;
        final int tertiary;
        final int hints;
        final boolean useHintsApi;

        private Spec(
                Mode mode,
                int primary,
                int secondary,
                int tertiary,
                int hints,
                boolean useHintsApi) {
            this.mode = mode;
            this.primary = primary;
            this.secondary = secondary;
            this.tertiary = tertiary;
            this.hints = hints;
            this.useHintsApi = useHintsApi;
        }

        static Spec disabled() {
            return new Spec(Mode.DISABLED, 0, 0, 0, 0, false);
        }

        static Spec fallback() {
            return new Spec(Mode.FALLBACK, 0, 0, 0, 0, false);
        }

        static Spec colors(
                int primary, int secondary, int tertiary, int hints, boolean useHintsApi) {
            return new Spec(Mode.COLORS, primary, secondary, tertiary, hints, useHintsApi);
        }
    }

    private WallpaperColorPolicy() {}

    static Spec resolve(
            int colorHintMode,
            boolean hasColors,
            int primary,
            int secondary,
            int tertiary,
            int extractedHints,
            int sdkInt) {
        final int mode = VideoWallpaperState.clampColorHintMode(colorHintMode);
        if (mode == VideoWallpaperState.COLOR_MODE_DISABLED) {
            return Spec.disabled();
        }
        final boolean canUseHintsApi = sdkInt >= Build.VERSION_CODES.S;
        if (mode == VideoWallpaperState.COLOR_MODE_AUTO) {
            if (!hasColors) {
                return Spec.fallback();
            }
            final int safeHints =
                    extractedHints & (HINT_SUPPORTS_DARK_TEXT | HINT_SUPPORTS_DARK_THEME);
            return Spec.colors(primary, secondary, tertiary, safeHints, canUseHintsApi);
        }
        final int fallbackColor = (mode == VideoWallpaperState.COLOR_MODE_DARK_TEXT)
                ? COLOR_WHITE
                : COLOR_BLACK;
        if (!canUseHintsApi) {
            return Spec.colors(fallbackColor, fallbackColor, fallbackColor, 0, false);
        }
        final int outPrimary = hasColors ? primary : fallbackColor;
        final int outSecondary = hasColors ? secondary : fallbackColor;
        final int outTertiary = hasColors ? tertiary : fallbackColor;
        final int outHints;
        if (mode == VideoWallpaperState.COLOR_MODE_DARK_TEXT) {
            outHints = HINT_SUPPORTS_DARK_TEXT;
        } else if (mode == VideoWallpaperState.COLOR_MODE_DARK_THEME) {
            outHints = HINT_SUPPORTS_DARK_THEME;
        } else {
            outHints = 0;
        }
        return Spec.colors(outPrimary, outSecondary, outTertiary, outHints, true);
    }

    static WallpaperColors buildWallpaperColors(
            VideoWallpaperState state, WallpaperColors fallback) {
        if (state == null) {
            return fallback;
        }
        final Spec spec = resolve(
                state.getColorHintMode(),
                state.hasColors(),
                state.getColorPrimary(),
                state.getColorSecondary(),
                state.getColorTertiary(),
                state.getColorHints(),
                Build.VERSION.SDK_INT);
        if (spec.mode == Spec.Mode.DISABLED) {
            return null;
        }
        if (spec.mode == Spec.Mode.FALLBACK) {
            return fallback;
        }
        if (spec.useHintsApi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new WallpaperColors(
                    Color.valueOf(spec.primary),
                    Color.valueOf(spec.secondary),
                    Color.valueOf(spec.tertiary),
                    spec.hints);
        }
        return new WallpaperColors(
                Color.valueOf(spec.primary),
                Color.valueOf(spec.secondary),
                Color.valueOf(spec.tertiary));
    }
}
