package cn.mirage.mobilehelper;

public final class DownloadedWallpaperDetailsActivity extends WorkshopWallpaperDetailsActivity {
    @Override BottomNavigation.Tab bottomTab() {
        return BottomNavigation.originTab(getIntent(), BottomNavigation.Tab.DOWNLOADS);
    }

    @Override boolean isDownloadedDetail() { return true; }
}
