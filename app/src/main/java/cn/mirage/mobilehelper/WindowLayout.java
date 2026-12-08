package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.res.Configuration;
import android.util.DisplayMetrics;

import androidx.annotation.Nullable;

/**
 * Window-size breakpoints and adaptive layout policy shared across screens and dialogs.
 * Decisions use the current window width/height in dp so split-screen, freeform windows,
 * foldables, and tablets all adapt consistently.
 */
final class WindowLayout {
    static final int MEDIUM_WIDTH_DP = 600;
    static final int EXPANDED_WIDTH_DP = 840;
    static final int TOP_TABS_MIN_HEIGHT_DP = 360;
    static final int INSPECTOR_MIN_WIDTH_DP = 900;
    static final int WIDE_DIALOG_MIN_WIDTH_DP = 720;
    static final int WIDE_DIALOG_MIN_HEIGHT_DP = 440;
    static final int TWO_PANE_MIN_HEIGHT_DP = 440;

    static final int SETTINGS_MAX_WIDTH_DP = 720;
    static final int FILTER_PANEL_MAX_WIDTH_DP = 760;
    static final int ERROR_CARD_MAX_WIDTH_DP = 560;
    static final int TWO_PANE_MAX_WIDTH_DP = 1240;
    static final int WIDE_DIALOG_MAX_WIDTH_DP = 820;
    static final int DEFAULT_DIALOG_MAX_WIDTH_DP = 480;
    static final int NAVIGATION_RAIL_WIDTH_DP = 84;
    static final int BOTTOM_NAV_MAX_WIDTH_DP = 520;
    static final int FILTER_SIDEBAR_WIDTH_DP = 248;
    static final int INSPECTOR_WIDTH_DP = 340;

    enum WidthClass {
        COMPACT,
        MEDIUM,
        EXPANDED
    }

    private WindowLayout() {}

    static WidthClass widthClass(int widthDp) {
        if (widthDp >= EXPANDED_WIDTH_DP) {
            return WidthClass.EXPANDED;
        }
        if (widthDp >= MEDIUM_WIDTH_DP) {
            return WidthClass.MEDIUM;
        }
        return WidthClass.COMPACT;
    }

    static WidthClass widthClass(@Nullable Context context) {
        return widthClass(windowWidthDp(context));
    }

    /**
     * Uses segmented capsule tabs inside the top app bar on expanded windows (≥840dp),
     * freeing both left-rail width and bottom-bar height for the multi-pane workspace.
     */
    static boolean usesTopCapsuleTabs(int widthDp, int heightDp) {
        return widthDp >= EXPANDED_WIDTH_DP && heightDp >= TOP_TABS_MIN_HEIGHT_DP;
    }

    static boolean usesTopCapsuleTabs(@Nullable Context context) {
        return usesTopCapsuleTabs(windowWidthDp(context), windowHeightDp(context));
    }

    /**
     * Secondary tab-origin screens (details, author catalog) keep the bottom bar or left rail on
     * compact/medium windows, but hide tab chrome on expanded windows (&ge; 840dp) so the two-pane
     * detail layout gets full width and users return via the header Back button.
     */
    static boolean usesSecondaryTabChrome(int widthDp, int heightDp) {
        return !usesTopCapsuleTabs(widthDp, heightDp);
    }

    static boolean usesSecondaryTabChrome(@Nullable Context context) {
        return usesSecondaryTabChrome(windowWidthDp(context), windowHeightDp(context));
    }

    /**
     * Uses a left Navigation Rail on landscape medium windows (600–839dp where vertical height
     * is scarce but top bar width is not yet wide enough for segmented capsule tabs).
     * Portrait medium tablets keep a centered bottom bar so 3-column grids preserve full width.
     */
    static boolean usesNavigationRail(int widthDp, int heightDp) {
        return !usesTopCapsuleTabs(widthDp, heightDp)
                && widthDp >= MEDIUM_WIDTH_DP
                && widthDp > heightDp;
    }

    static boolean usesNavigationRail(@Nullable Context context) {
        return usesNavigationRail(windowWidthDp(context), windowHeightDp(context));
    }

    /** Enables collapsible left filter sidebar alongside the grid on expanded windows. */
    static boolean usesFilterSidebar(int widthDp, int heightDp) {
        return widthDp >= EXPANDED_WIDTH_DP && heightDp >= TWO_PANE_MIN_HEIGHT_DP;
    }

    static boolean usesFilterSidebar(@Nullable Context context) {
        return usesFilterSidebar(windowWidthDp(context), windowHeightDp(context));
    }

    /** Enables persistent right detail/action inspector pane alongside the grid on wide tablets. */
    static boolean usesInspectorPane(int widthDp, int heightDp) {
        return widthDp >= INSPECTOR_MIN_WIDTH_DP && heightDp >= TWO_PANE_MIN_HEIGHT_DP;
    }

    static boolean usesInspectorPane(@Nullable Context context) {
        return usesInspectorPane(windowWidthDp(context), windowHeightDp(context));
    }

    /** Merges the standalone connection banner into a top-bar pill on tablet/wide windows. */
    static boolean usesCompactHeaderBanner(int widthDp) {
        return widthDp >= MEDIUM_WIDTH_DP;
    }

    static boolean usesCompactHeaderBanner(@Nullable Context context) {
        return usesCompactHeaderBanner(windowWidthDp(context));
    }

    /** Enables left-preview / right-details split layout on expanded screens. */
    static boolean usesTwoPaneDetails(int widthDp, int heightDp) {
        return widthDp >= EXPANDED_WIDTH_DP && heightDp >= TWO_PANE_MIN_HEIGHT_DP;
    }

    static boolean usesTwoPaneDetails(@Nullable Context context) {
        return usesTwoPaneDetails(windowWidthDp(context), windowHeightDp(context));
    }

    /** Enables two-column modal dialogs (downloaded action sheet, bake dialog) on wide windows. */
    static boolean usesWideDialog(int widthDp, int heightDp) {
        return widthDp >= WIDE_DIALOG_MIN_WIDTH_DP && heightDp >= WIDE_DIALOG_MIN_HEIGHT_DP;
    }

    static boolean usesWideDialog(@Nullable Context context) {
        return usesWideDialog(windowWidthDp(context), windowHeightDp(context));
    }

    /** Returns true when the physical/logical device has tablet-class smallest width. */
    static boolean isTabletDevice(@Nullable Context context) {
        if (context == null || context.getResources() == null) {
            return false;
        }
        Configuration cfg = context.getResources().getConfiguration();
        if (cfg != null && cfg.smallestScreenWidthDp > 0) {
            return cfg.smallestScreenWidthDp >= MEDIUM_WIDTH_DP;
        }
        return Math.min(windowWidthDp(context), windowHeightDp(context)) >= MEDIUM_WIDTH_DP;
    }

    static int windowWidthDp(@Nullable Context context) {
        if (context == null || context.getResources() == null) {
            return 0;
        }
        Configuration cfg = context.getResources().getConfiguration();
        if (cfg != null && cfg.screenWidthDp > 0) {
            return cfg.screenWidthDp;
        }
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        if (dm != null && dm.density > 0f && dm.widthPixels > 0) {
            return Math.round(dm.widthPixels / dm.density);
        }
        return 0;
    }

    static int windowHeightDp(@Nullable Context context) {
        if (context == null || context.getResources() == null) {
            return 0;
        }
        Configuration cfg = context.getResources().getConfiguration();
        if (cfg != null && cfg.screenHeightDp > 0) {
            return cfg.screenHeightDp;
        }
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        if (dm != null && dm.density > 0f && dm.heightPixels > 0) {
            return Math.round(dm.heightPixels / dm.density);
        }
        return 0;
    }
}
