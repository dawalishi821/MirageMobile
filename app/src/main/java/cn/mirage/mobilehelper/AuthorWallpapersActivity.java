package cn.mirage.mobilehelper;

public final class AuthorWallpapersActivity extends WorkshopActivity {
    @Override boolean shouldAbortCreateEarly() {
        String creator = creatorId();
        return creator == null || creator.trim().isEmpty();
    }
    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override BottomNavigation.Tab bottomTab() {
        return BottomNavigation.originTab(getIntent(), BottomNavigation.Tab.WORKSHOP);
    }
    @Override String creatorId() { return getIntent() == null ? null : getIntent().getStringExtra("creator"); }
}
