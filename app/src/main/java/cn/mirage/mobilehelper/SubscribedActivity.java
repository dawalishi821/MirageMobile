package cn.mirage.mobilehelper;

public final class SubscribedActivity extends WorkshopActivity {
    private int lastSubscriptionVersion = WorkshopWallpaperDetailsActivity.subscriptionVersion();

    @Override BottomNavigation.Tab navigationTab() { return BottomNavigation.Tab.SUBSCRIBED; }

    @Override protected void onStart() {
        super.onStart();
        // In sign-in-free mode the tab stays reachable and explains why subscriptions are unavailable
        // (WorkshopActivity shows the sign-in prompt) instead of bouncing back to the Workshop tab.
        if (directMode()) {
            return;
        }
        int version = WorkshopWallpaperDetailsActivity.subscriptionVersion();
        if (hasLoadedPage() && version != lastSubscriptionVersion) {
            lastSubscriptionVersion = version;
            reloadSubscribedPage();
        }
    }

    @Override protected void onPageLoaded() {
        lastSubscriptionVersion = WorkshopWallpaperDetailsActivity.subscriptionVersion();
    }

    @Override protected void onInspectorSubscriptionChanged(String itemId, boolean subscribed) {
        lastSubscriptionVersion = WorkshopWallpaperDetailsActivity.subscriptionVersion();
    }
}
