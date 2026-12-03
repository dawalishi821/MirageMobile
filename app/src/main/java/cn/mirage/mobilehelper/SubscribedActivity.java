package cn.mirage.mobilehelper;

public final class SubscribedActivity extends WorkshopActivity {
    private int lastSubscriptionVersion = WorkshopWallpaperDetailsActivity.subscriptionVersion();

    @Override BottomNavigation.Tab navigationTab() { return BottomNavigation.Tab.SUBSCRIBED; }

    @Override protected void onStart() {
        super.onStart();
        if (directMode()) {
            returnToWorkshop();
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

    @Override void onDownloadModeChanged() {
        if (directMode()) returnToWorkshop();
        else super.onDownloadModeChanged();
    }

    private void returnToWorkshop() {
        if (isFinishing()) return;
        BottomNavigation.navigate(this, BottomNavigation.Tab.WORKSHOP, navigationTab());
        finish();
    }
}
