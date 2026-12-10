package cn.mirage.mobilehelper;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Intent;
import android.os.Build;

final class BottomNavigation {
    enum Tab { DOWNLOADS, WORKSHOP, SUBSCRIBED }
    static final String ORIGIN_TAB = "cn.mirage.mobilehelper.ORIGIN_TAB";
    static final String EXTRA_TAB_TRANSITION_DIR = "cn.mirage.mobilehelper.TAB_TRANSITION_DIR";

    private BottomNavigation() {}

    static Tab originTab(Intent intent, Tab fallback) {
        String origin = intent == null ? null : intent.getStringExtra(ORIGIN_TAB);
        if (origin != null) {
            for (Tab tab : Tab.values()) {
                if (tab.name().equals(origin)) {
                    return tab;
                }
            }
        }
        return fallback;
    }

    static void navigate(SimpleScreen activity, Tab tab, Tab selected) {
        if (tab == selected && activity.navigationTab() == tab) {
            if (activity.scroll != null) {
                activity.scroll.smoothScrollTo(0, 0);
            }
            return;
        }
        Class<? extends Activity> root = switch (tab) {
            case DOWNLOADS -> DownloadedWallpapersActivity.class;
            case WORKSHOP -> WorkshopActivity.class;
            case SUBSCRIBED -> SubscribedActivity.class;
        };
        int direction = selected == null ? 0 : Integer.compare(tab.ordinal(), selected.ordinal());
        Intent intent = new Intent(activity, root)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra(EXTRA_TAB_TRANSITION_DIR, direction);
        activity.startActivity(intent, ActivityOptions.makeCustomAnimation(activity, 0, 0).toBundle());
        if (Build.VERSION.SDK_INT < 34) {
            disableTransitionLegacy(activity);
        }
    }

    @SuppressWarnings("deprecation")
    private static void disableTransitionLegacy(Activity activity) {
        activity.overridePendingTransition(0, 0);
    }
}
