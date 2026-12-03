package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Intent;
import android.graphics.Rect;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.view.OneShotPreDrawListener;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import cn.mirage.scene.WallpaperBakeState;
import cn.mirage.steam.SteamCore;
import cn.mirage.steam.WorkshopItem;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

public class WorkshopActivity extends SimpleScreen {
    private enum Sort {
        TOP("评分最高", "Top Rated", 0, 7),
        YEAR("最热门（今年）", "Most Popular (Year)", 3, 365),
        MONTH("最热门（本月）", "Most Popular (Month)", 3, 30),
        WEEK("最热门（本周）", "Most Popular (Week)", 3, 7),
        DAY("最热门（今日）", "Most Popular (Today)", 3, 1),
        UPDATED("最近更新", "Recently Updated", 21, 7),
        RELEASED("最近发行", "Recently Released", 1, 7),
        SUBSCRIPTIONS("最多订阅", "Most Subscribed", 9, 7);

        final String zhLabel, enLabel;
        final int code, days;
        Sort(String zhLabel, String enLabel, int code, int days) {
            this.zhLabel = zhLabel;
            this.enLabel = enLabel;
            this.code = code;
            this.days = days;
        }
        @Override public String toString() { return AppLocale.tr(zhLabel, enLabel); }
    }

    private static final String[] CATEGORY_TAGS = {"", "Anime", "Nature", "Abstract", "Landscape", "Sci-Fi", "Cartoon",
            "Cyberpunk", "Fantasy", "Game", "Girl", "Animal", "Music", "Vehicle", "Technology", "Retro", "City",
            "Space", "Dark", "Pixel Art", "Minimalist", "Underwater", "Relaxing", "Medieval"};
    private SteamRuntime runtime;
    private final WorkshopImages images = new WorkshopImages();
    private MiuixInput search;
    private LinearLayout searchRow;
    private MiuixSelect sort;
    private MiuixMultiSelect type;
    private MiuixMultiSelect rating;
    private MiuixMultiSelect category;
    private TextView pageInfo;
    private LinearLayout authorResults;
    private Future<?> authorSearch;
    private int authorRequest;
    private String submittedSearch = "";
    private String gridTitle;
    private int savedGridPosition;
    private LinearLayout results;
    private WallpaperGrid grid;
    private TextView gridEmpty;
    private final Map<String, WorkshopTaskProgress> progressById = new HashMap<>();
    private final Map<String, FrameLayout> tilesById = new HashMap<>();
    private WallpaperBakeState activeBakeState = new WallpaperBakeState();
    private MiuixPagination pageControls;
    private record PageKey(String account, String query, String type, String rating, String category, Sort sort, int page) {}
    private record RecentPage(SteamCore.Page result, long received) {}

    /** Retains recently fetched workshop pages across configuration changes. */
    public static final class WorkshopCacheModel extends ViewModel {
        final LruCache<PageKey, RecentPage> recentPages = new LruCache<>(6);
    }

    private LruCache<PageKey, RecentPage> recentPages;
    private PreviewMotion previewMotion;
    private final Map<ImageView, WorkshopItem> tiles = new LinkedHashMap<>();
    private final Map<ImageView, String> authorAvatars = new LinkedHashMap<>();
    private final Rect visibleTile = new Rect();
    private boolean previewActive;
    private MiuixButton query;

    @Override boolean observesWorkshopJob() { return true; }
    @Override boolean observesBakeState() { return true; }
    private MiuixInputController pageInput;
    private int page = 1;
    private int request;
    private int availablePages = 1;
    private boolean loading;
    private boolean hasLoadedPage;
    private Future<?> pending;
    private boolean subscribedPage;
    private String accountAtLastLoad;
    private boolean waitingForSubscriptionLogin;

    boolean shouldAbortCreateEarly() { return false; }

    String creatorId() { return null; }

    protected boolean hasLoadedPage() { return hasLoadedPage; }

    protected void onPageLoaded() {}

    protected void reloadSubscribedPage() {
        if (results == null) return;
        savedGridPosition = scroll.getScrollY();
        if (pending != null) {
            pending.cancel(true);
            pending = null;
        }
        request++;
        loading = false;
        loadPage(page, true);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (shouldAbortCreateEarly()) {
            finish();
            return;
        }
        String author = creatorId();
        boolean authorPage = author != null;
        if (authorPage) {
            try { SteamCore.parseId(author); }
            catch (IllegalArgumentException invalid) { finish(); return; }
        }
        runtime = SteamRuntime.get(this);
        recentPages = new ViewModelProvider(this).get(WorkshopCacheModel.class).recentPages;
        previewMotion = new PreviewMotion(scroll, this::updateTilePreviews);
        subscribedPage = navigationTab() == BottomNavigation.Tab.SUBSCRIBED;
        String authorName = getIntent().getStringExtra("name");
        gridTitle = authorPage
                ? (authorName == null || authorName.isBlank()
                        ? AppLocale.tr("作者作品", "Creator Items")
                        : AppLocale.trf("%s 的作品", "%s's Items", authorName))
                : subscribedPage
                ? AppLocale.tr("已订阅", "Subscribed")
                : AppLocale.tr("创意工坊", "Workshop");
        showGridHeader();
        if (!authorPage) {
            searchRow = new LinearLayout(this);
            searchRow.setGravity(Gravity.CENTER_VERTICAL);
            searchRow.setBackgroundColor(getColor(R.color.mirage_panel));
            addAboveContent(searchRow);
            searchPanel(searchRow);
            search = input(searchRow, subscribedPage
                    ? AppLocale.tr("筛选本页已订阅作品", "Filter subscribed items on this page")
                    : AppLocale.tr("作品、作者昵称、Steam ID", "Title, creator name, or Steam ID"),
                    InputType.TYPE_CLASS_TEXT);
            search.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            search.setMaxLength(512);
            MiuixButton submit = button(searchRow, AppLocale.tr("搜索", "Search"), view -> submitSearch());
            submit.setLayoutParams(new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
            searchRow.setVisibility(View.GONE);
            search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            search.setAction(this::submitSearch);
            LinearLayout filters = new LinearLayout(this);
            filters.setOrientation(LinearLayout.VERTICAL);
            filters.setPadding(dp(8), dp(4), dp(8), dp(8));
            GradientDrawable filterSurface = new GradientDrawable();
            filterSurface.setColor(getColor(R.color.mirage_surface));
            filterSurface.setCornerRadius(dp(12));
            filters.setBackground(filterSurface);
            filters.setElevation(dp(1));
            LinearLayout.LayoutParams filterParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            filterParams.setMargins(dp(8), dp(8), dp(8), dp(8));
            body.addView(filters, filterParams);
            filterPanel(filters);
            type = new MiuixMultiSelect(this, AppLocale.tr("类型", "Type"), WallpaperFilters.typeLabels(), true);
            filters.addView(type, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            type.setSelection(new int[]{0});
            rating = new MiuixMultiSelect(this, AppLocale.tr("分级", "Rating"), WallpaperFilters.ratingLabels(), true);
            filters.addView(rating, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            rating.setSelection(new int[]{subscribedPage ? 0 : 1});
            category = new MiuixMultiSelect(this, AppLocale.tr("题材", "Genre"), new String[]{
                    AppLocale.tr("全部题材", "All Genres"),
                    AppLocale.tr("动漫", "Anime"),
                    AppLocale.tr("自然", "Nature"),
                    AppLocale.tr("抽象", "Abstract"),
                    AppLocale.tr("风景", "Landscape"),
                    AppLocale.tr("科幻", "Sci-Fi"),
                    AppLocale.tr("卡通", "Cartoon"),
                    AppLocale.tr("赛博朋克", "Cyberpunk"),
                    AppLocale.tr("幻想", "Fantasy"),
                    AppLocale.tr("游戏", "Game"),
                    AppLocale.tr("女孩", "Girls"),
                    AppLocale.tr("动物", "Animal"),
                    AppLocale.tr("音乐", "Music"),
                    AppLocale.tr("交通工具", "Vehicle"),
                    AppLocale.tr("科技", "Technology"),
                    AppLocale.tr("复古", "Retro"),
                    AppLocale.tr("城市", "City"),
                    AppLocale.tr("太空", "Space"),
                    AppLocale.tr("暗黑", "Dark"),
                    AppLocale.tr("像素风", "Pixel Art"),
                    AppLocale.tr("极简", "Minimalist"),
                    AppLocale.tr("水下", "Underwater"),
                    AppLocale.tr("放松", "Relaxing"),
                    AppLocale.tr("中世纪", "Medieval")
            }, true);
            category.setSelection(new int[]{0});
            filters.addView(category, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            sort = WallpaperFilters.selector(
                    this,
                    filters,
                    AppLocale.tr("排序", "Sort"),
                    Arrays.stream(Sort.values()).map(Sort::toString).toArray(String[]::new));
            sort.setSelection(Sort.WEEK.ordinal());
            sort.setVisibility(subscribedPage ? View.GONE : View.VISIBLE);
            query = button(filters, AppLocale.tr("应用筛选", "Apply Filters"), view -> {
                filters.setVisibility(View.GONE);
                updateBackCallbackEnabled();
                applyFilters();
            });
            query.setPrimary(true);
            filters.setVisibility(View.GONE);
            authorResults = panel(body);
            authorResults.setBackgroundColor(getColor(R.color.mirage_panel));
            authorResults.setVisibility(View.GONE);
        }
        if (state != null) {
            savedGridPosition = state.getInt("gridScroll");
            page = state.getInt("page", 1);
            availablePages = Math.max(page, state.getInt("availablePages", 1));
            if (!authorPage) {
                search.setText(state.getString("search", ""));
                submittedSearch = state.getString("submittedSearch", state.getString("search", ""));
                searchRow.setVisibility(state.getBoolean("searchVisible") ? View.VISIBLE : View.GONE);
                updateBackCallbackEnabled();
                int[] types = state.getIntArray("types");
                type.setSelection(types == null ? new int[]{0} : types);
                int[] ratings = state.getIntArray("ratings");
                rating.setSelection(ratings == null ? new int[]{subscribedPage ? 0 : 1} : ratings);
                category.setSelection(state.getIntArray("categories") == null ? new int[]{0} : state.getIntArray("categories"));
                sort.setSelection(state.getInt("sort", Sort.WEEK.ordinal()));
            }
        }
        pageInfo = text(body, "", 14);
        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        body.addView(results);
        gridEmpty = text(results, "", 15);
        gridEmpty.setVisibility(View.GONE);
        grid = new WallpaperGrid(this);
        results.addView(grid, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        grid.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> scheduleTilePreviews());
        pageInput = new MiuixInputController(this, AppLocale.tr("页码", "Page"), InputType.TYPE_CLASS_NUMBER);
        pageInput.setSelectAllOnFocus(true);
        pageInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        pageInput.setAction(this::submitPage);
        pageControls = new MiuixPagination(this, () -> loadPage(page - 1), () -> loadPage(page + 1));
        pageControls.setPageInput(pageInput);
        pageControls.setOnPage(this::loadPage);
        updatePageControls();
        addFloatingControls(pageControls);
        findAuthors();
        loadPage(page);
    }

    private void showSearch() {
        searchRow.setVisibility(View.VISIBLE);
        updateBackCallbackEnabled();
        search.focusInput();
    }

    private void showGridHeader() {
        boolean authorPage = creatorId() != null;
        header(gridTitle);
        setHeaderBack(authorPage);
        setHeaderSearch(authorPage ? null : this::showSearch);
        setHeaderRefresh(authorPage ? null : this::refreshPage);
        setHeaderFilter(authorPage ? null : () -> { scroll.scrollTo(0, 0); toggleFilters(); });
    }

    private void refreshPage() {
        if (loading) return;
        if (subscribedPage && !requireSteamMode()) return;
        if (subscribedPage && !runtime.core.loggedIn() && runtime.hasSavedLogin() && !runtime.authenticating)
            runtime.restore(this);
        savedGridPosition = scroll.getScrollY();
        findAuthors();
        loadPage(page, true);
    }

    private void submitSearch() {
        search.clearInputFocus();
        searchRow.setVisibility(View.GONE);
        updateBackCallbackEnabled();
        String value = search.getText().trim();
        String work = subscribedPage || SteamCore.isPublicSteamId(value) ? null : extractId(value);
        if (work != null) {
            search.setText(submittedSearch);
            openDetails(work, null);
        } else {
            if (loading && pending != null) {
                pending.cancel(true);
                pending = null;
                loading = false;
                request++;
            }
            submittedSearch = value;
            page = 1;
            savedGridPosition = 0;
            findAuthors();
            loadPage(1);
        }
    }

    private void applyFilters() {
        if (pending != null) pending.cancel(true);
        pending = null;
        request++;
        loading = false;
        page = 1;
        savedGridPosition = 0;
        recentPages.evictAll();
        findAuthors();
        loadPage(1, true);
    }

    private void findAuthors() {
        if (authorSearch != null) authorSearch.cancel(true);
        int token = ++authorRequest;
        if (authorResults == null) return;
        String value = submittedSearch;
        authorResults.removeAllViews();
        clearAuthorAvatars();
        authorResults.setVisibility(View.GONE);
        if (subscribedPage || creatorId() != null || value.isEmpty()) return;
        List<SteamCore.Creator> cached = AuthorSection.matching(value);
        boolean byId = SteamCore.isPublicSteamId(value);
        boolean communityLogin = !directMode() && (runtime.core.loggedIn() || runtime.hasSavedLogin());
        if (byId) {
            showAuthors(cached.isEmpty() ? List.of(new SteamCore.Creator(value, value, "")) : cached, "");
        } else {
            showAuthors(cached, communityLogin || directMode()
                    ? ""
                    : AppLocale.tr("登录 Steam 可按昵称搜索更多作者", "Sign in to Steam to search more creators by name"));
            if (!communityLogin) return;
        }
        authorSearch = runtime.requests.submit(() -> {
            try {
                if (!byId && directMode()) return;
                List<SteamCore.Creator> matches = byId ? List.of(runtime.core.creator(value)) : runtime.core.searchCreators(value);
                runOnUiThread(() -> {
                    if (isDestroyed() || token != authorRequest) return;
                    var merged = new LinkedHashMap<String, SteamCore.Creator>();
                    for (var profile : cached) merged.put(profile.id(), profile);
                    for (var profile : matches) {
                        AuthorSection.remember(profile);
                        merged.put(profile.id(), profile);
                    }
                    showAuthors(merged.values().stream().limit(6).collect(Collectors.toList()),
                            merged.isEmpty() ? AppLocale.tr("没有匹配的作者", "No matching creators") : "");
                });
            } catch (Exception unavailable) {
                if (!byId) runOnUiThread(() -> {
                    if (!isDestroyed() && token == authorRequest) showAuthors(
                            cached, AppLocale.tr("Steam 作者搜索暂不可用", "Steam creator search is temporarily unavailable"));
                });
            }
        });
    }

    private void showAuthors(List<SteamCore.Creator> authors, String status) {
        int position = scroll.getScrollY();
        int oldHeight = authorResults.isShown() ? authorResults.getHeight() : 0;
        boolean anchorGrid = position > Math.max(authorResults.getBottom(), pageInfo.getTop());
        authorResults.removeAllViews();
        clearAuthorAvatars();
        authorResults.setVisibility(!authors.isEmpty() || !status.isEmpty() ? View.VISIBLE : View.GONE);
        if (!authors.isEmpty()) text(authorResults, AppLocale.tr("作者", "Creators"), 13).setTextColor(getColor(R.color.mirage_muted));
        for (var author : authors) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(54));
            authorResults.addView(row, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            if (!author.avatar().isEmpty()) {
                ImageView avatar = new ImageView(this);
                avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
                row.addView(avatar, new LinearLayout.LayoutParams(dp(36), dp(36)));
                authorAvatars.put(avatar, author.avatar());
            }
            LinearLayout labels = new LinearLayout(this);
            labels.setOrientation(LinearLayout.VERTICAL);
            row.addView(labels, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            TextView name = text(labels, author.id().equals(author.name()) ? AppLocale.tr("Steam 作者", "Steam Creator") : author.name(), 16);
            name.setPadding(dp(10), dp(4), dp(10), 0);
            TextView id = text(labels, author.id(), 12);
            id.setTextColor(getColor(R.color.mirage_muted));
            id.setPadding(dp(10), 0, dp(10), dp(4));
            text(row, "›", 22).setLayoutParams(new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
            TypedValue feedback = new TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, feedback, true))
                row.setBackgroundResource(feedback.resourceId);
            row.setOnClickListener(view -> AuthorSection.openWorks(this, author.id(), author.name()));
            row.setFocusable(true);
        }
        if (!status.isEmpty()) text(authorResults, status, 13);
        scheduleTilePreviews();
        if (anchorGrid) {
            int token = request;
            OneShotPreDrawListener.add(scroll, () -> {
                if (token == request) {
                    int newHeight = authorResults.isShown() ? authorResults.getHeight() : 0;
                    scroll.scrollTo(0, position + newHeight - oldHeight);
                }
            });
        }
    }

    private void clearAuthorAvatars() {
        for (ImageView avatar : authorAvatars.keySet()) images.cancel(avatar);
        authorAvatars.clear();
    }

    private void showGrid(List<WorkshopItem> items) {
        for (ImageView image : tiles.keySet()) images.discardTile(image);
        tiles.clear();
        tilesById.clear();
        grid.removeAllViews();
        boolean empty = items.isEmpty();
        gridEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) {
            gridEmpty.setText(creatorId() != null
                    ? AppLocale.tr("本页没有公开的壁纸作品。", "No public wallpapers on this page.")
                    : subscribedPage
                    ? AppLocale.tr("没有找到符合筛选的已订阅作品。", "No subscribed items match the filters.")
                    : AppLocale.tr("没有找到作品，请调整关键词或筛选。", "No wallpapers found; adjust your keywords or filters."));
        }
        for (WorkshopItem item : items) renderTile(item);
        updateTaskProgress();
        previewMotion.schedule();
    }

    private void renderTile(WorkshopItem item) {
        FrameLayout tile = wallpaperTile(item.title);
        grid.addView(tile);
        tiles.put((ImageView) tile.getTag(), item);
        tilesById.put(item.id, tile);
        tile.setOnClickListener(view -> openDetails(item.id, item));
    }

    private void openDetails(String id, WorkshopItem known) {
        Intent intent = new Intent(this, WorkshopWallpaperDetailsActivity.class)
                .putExtra("id", id)
                .putExtra("title", known == null ? AppLocale.tr("壁纸详情", "Wallpaper Details") : known.title);
        if (known != null) intent.putExtra("preview", known.preview)
                .putExtra("animatedPreview", known.animatedPreview);
        BottomNavigation.Tab origin = bottomTab();
        if (origin != null) intent.putExtra(BottomNavigation.ORIGIN_TAB, origin.name());
        startActivity(intent);
    }

    @Override void onWorkshopJobChanged(WorkshopTasks.Job job) {
        updateTaskProgress();
    }

    @Override void onBakeStateChanged(WallpaperBakeState state) {
        activeBakeState = state != null ? state : new WallpaperBakeState();
        updateTaskProgress();
    }

    private void updateTaskProgress() {
        var bestById = new LinkedHashMap<String, WorkshopTasks.Job>();
        boolean direct = directMode();
        for (WorkshopTasks.Job task : WorkshopTasks.tasks(this)) {
            if (!WorkshopTaskProgress.shows(task) || !tilesById.containsKey(task.id)) continue;
            bestById.merge(task.id, task, (existing, candidate) -> WorkshopTasks.preferDisplayTask(existing, candidate, direct));
        }
        String bakeId = WorkshopTaskProgress.showsBake(activeBakeState)
                && tilesById.containsKey(activeBakeState.getSourceId())
                ? activeBakeState.getSourceId() : null;
        WorkshopTasks.Job jobOnBakeTile = bakeId == null ? null : bestById.get(bakeId);
        if (bakeId != null && jobOnBakeTile != null && WorkshopService.running(jobOnBakeTile)) {
            bakeId = null;
        }
        var keepIds = new HashSet<String>(bestById.keySet());
        if (bakeId != null) keepIds.add(bakeId);

        for (var entry : bestById.entrySet()) {
            if (entry.getKey().equals(bakeId)) continue;
            var overlay = attachProgressOverlay(entry.getKey(), tilesById.get(entry.getKey()));
            overlay.render(entry.getValue());
        }
        if (bakeId != null) {
            var overlay = attachProgressOverlay(bakeId, tilesById.get(bakeId));
            overlay.renderBake(activeBakeState);
        }
        progressById.entrySet().removeIf(entry -> {
            if (keepIds.contains(entry.getKey())) return false;
            entry.getValue().stopAnimation();
            if (entry.getValue().getParent() instanceof FrameLayout parent) parent.removeView(entry.getValue());
            return true;
        });
    }

    private WorkshopTaskProgress attachProgressOverlay(String wallpaperId, FrameLayout target) {
        var overlay = progressById.computeIfAbsent(wallpaperId, ignored -> new WorkshopTaskProgress(this));
        if (overlay.getParent() != target) {
            if (overlay.getParent() instanceof FrameLayout old) old.removeView(overlay);
            overlay.setScaleX(1f);
            overlay.setScaleY(1f);
            overlay.setTranslationX(0f);
            overlay.setTranslationY(0f);
            target.addView(overlay, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        }
        return overlay;
    }

    private void scheduleTilePreviews() {
        if (previewMotion != null) previewMotion.schedule();
    }

    private void updateTilePreviews() {
        if (isDestroyed() || previewMotion == null) return;
        boolean playAnimations = previewActive && !previewMotion.scrolling();
        boolean gridVisible = previewActive && !loading && results != null && results.getVisibility() == View.VISIBLE;
        for (var avatar : authorAvatars.entrySet()) {
            ImageView image = avatar.getKey();
            if (!gridVisible || !image.getLocalVisibleRect(visibleTile)) images.cancel(image);
            else if (images.needsPreview(image))
                images.loadTile(this, image, avatar.getValue(), avatar.getValue(), null);
        }
        int remaining = PreviewMotion.ANIMATION_BUDGET;
        for (var tile : tiles.entrySet()) {
            ImageView image = tile.getKey();
            boolean visible = gridVisible && image.getLocalVisibleRect(visibleTile) && visibleTile.height() >= dp(20);
            if (!visible) {
                images.discardTile(image);
                if (gridVisible && image.getDrawable() instanceof AnimatedImageDrawable) {
                    View card = (View) image.getParent();
                    int rowTop = results.getTop() + grid.getTop() + card.getTop() - scroll.getScrollY();
                    int margin = grid.rowStride();
                    if (rowTop < -2 * margin || rowTop >= scroll.getHeight() + margin) image.setImageDrawable(null);
                }
                continue;
            }
            if (images.needsPreview(image)) {
                WorkshopItem item = tile.getValue();
                images.loadTile(this, image, item.animatedPreview, item.preview, this::scheduleTilePreviews);
            }
            boolean animated = image.getDrawable() instanceof AnimatedImageDrawable;
            boolean play = playAnimations && animated && remaining > 0 && visibleTile.height() >= image.getHeight() / 2;
            WorkshopImages.setPlaying(image, play);
            if (play) remaining--;
        }
    }

    @Override void onSteamStatusChanged() {
        if (isFinishing() || runtime == null || !subscribedPage || directMode() || loading) return;
        if (waitingForSubscriptionLogin) {
            if (runtime.core.loggedIn()) loadPage(1);
            else pageInfo.setText(subscriptionLoginHint());
        } else if (!Objects.equals(accountAtLastLoad, runtime.core.account())) {
            loadPage(1);
        }
    }

    @Override void onDownloadModeChanged() {
        if (isFinishing() || recentPages == null) return;
        recentPages.evictAll();
        if (results != null) {
            if (pending != null) pending.cancel(true);
            pending = null;
            request++;
            if (authorSearch != null) authorSearch.cancel(true);
            authorRequest++;
            loading = false;
            findAuthors();
            loadPage(page, true);
        }
        updateTaskProgress();
    }

    private String subscriptionLoginHint() {
        if (runtime.authenticating) return AppLocale.tr("正在连接 Steam，登录后同步订阅…", "Connecting to Steam to sync subscriptions…");
        if (runtime.hasSavedLogin()) return AppLocale.tr("请恢复 Steam 登录后查看订阅。", "Restore your Steam session to view subscribed items.");
        return AppLocale.tr("登录 Steam 后即可查看订阅。", "Sign in to Steam to view subscribed items.");
    }

    @Override protected void onResume() {
        super.onResume();
        previewActive = true;
        images.resume();
        scheduleTilePreviews();
    }

    @Override protected void onPause() {
        previewActive = false;
        if (previewMotion != null) previewMotion.reset();
        images.pause();
        updateTilePreviews();
        super.onPause();
    }

    @Override protected void onDestroy() {
        request++;
        authorRequest++;
        if (previewMotion != null) previewMotion.reset();
        if (pending != null) pending.cancel(true);
        if (authorSearch != null) authorSearch.cancel(true);
        images.close();
        super.onDestroy();
    }

    private void loadPage(int requestedPage) { loadPage(requestedPage, false); }

    private void loadPage(int requestedPage, boolean refresh) {
        if (loading || requestedPage < 1) return;
        final int targetPage = subscribedPage || creatorId() != null ? requestedPage
                : Math.min(requestedPage, SteamCore.WORKSHOP_QUERY_PAGE_LIMIT);
        if (subscribedPage && (directMode() || !runtime.core.loggedIn())) {
            waitingForSubscriptionLogin = true;
            accountAtLastLoad = runtime.core.account();
            showPage(1, "", List.of(), 0, 1);
            gridEmpty.setVisibility(View.GONE);
            pageInfo.setText(subscriptionLoginHint());
            return;
        }
        waitingForSubscriptionLogin = false;
        if (!subscribedPage && creatorId() == null && SteamCore.isPublicSteamId(submittedSearch)) {
            showPage(1, submittedSearch, List.of(), 0, 1);
            return;
        }
        accountAtLastLoad = runtime.core.account();
        String requestedAccount = accountAtLastLoad;
        int token = ++request;
        loading = true;
        updatePageControls();
        updateTilePreviews();
        pageInfo.setText(subscribedPage
                ? AppLocale.tr("正在读取已订阅作品…", "Loading subscribed items…")
                : creatorId() == null
                ? AppLocale.tr("正在查询创意工坊…", "Searching Workshop…")
                : AppLocale.tr("正在读取作者作品…", "Loading creator items…"));
        String[] kinds = type == null ? new String[0] : Arrays.stream(type.getSelection())
                .filter(index -> index > 0 && index < WallpaperFilters.TYPES.length)
                .mapToObj(index -> WallpaperFilters.TYPES[index]).toArray(String[]::new);
        String[] ages = rating == null ? new String[0] : Arrays.stream(rating.getSelection())
                .filter(index -> index > 0 && index < WallpaperFilters.RATINGS.length)
                .mapToObj(index -> WallpaperFilters.RATINGS[index]).toArray(String[]::new);
        String[] tags = category == null ? new String[0] : Arrays.stream(category.getSelection())
                .filter(index -> index > 0 && index < CATEGORY_TAGS.length)
                .mapToObj(index -> CATEGORY_TAGS[index]).toArray(String[]::new);
        Sort order = sort == null ? Sort.WEEK : Sort.values()[sort.getSelection()];
        String queryText = submittedSearch;
        String tagKey = String.join(",", tags);
        String ageKey = String.join(",", ages);
        String typeKey = String.join(",", kinds);
        PageKey key = new PageKey(requestedAccount, queryText, typeKey, ageKey, tagKey, order, targetPage);
        var cached = subscribedPage || refresh ? null : recentPages.get(key);
        if (cached != null && SystemClock.elapsedRealtime() - cached.received < 90_000) {
            acceptPage(targetPage, queryText, cached.result);
            return;
        }
        pending = runtime.requests.submit(() -> {
            try {
                var result = creatorId() != null ? runtime.core.creatorWorks(creatorId(), targetPage) : subscribedPage
                        ? runtime.core.subscriptions(targetPage, kinds, ages, tags)
                        : runtime.core.query(queryText, kinds, order.code, targetPage, ages, tags, order.days);
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request) return;
                    if (subscribedPage && !requestedAccount.isEmpty() && !requestedAccount.equals(runtime.core.account())) {
                        loading = false;
                        loadPage(1);
                        return;
                    }
                    if (!subscribedPage && requestedAccount.equals(runtime.core.account())
                            && (targetPage == 1 || result.returnedCount > 0))
                        recentPages.put(key, new RecentPage(result, SystemClock.elapsedRealtime()));
                    acceptPage(targetPage, queryText, result);
                });
            } catch (Exception error) {
                failed(token, subscribedPage
                        ? AppLocale.tr("读取订阅失败。请在设置中登录 Steam，或通过筛选菜单重试。", "Failed to load subscriptions. Sign in to Steam or retry.")
                        : AppLocale.tr("查询未完成，请检查 Steam 网络后重试。", "Search failed. Check your connection to Steam and retry."));
            }
        });
    }

    private void acceptPage(int targetPage, String queryText, SteamCore.Page result) {
        if (targetPage > 1 && result.returnedCount == 0) {
            loading = false;
            if (result.pageCount < 1) {
                showPage(1, queryText, List.of(), 0, 1);
            } else if (!hasLoadedPage || page > result.pageCount) {
                loadPage(Math.max(1, Math.min(result.pageCount, !hasLoadedPage ? 1 : targetPage - 1)));
            } else {
                availablePages = result.pageCount;
                updatePageControls();
                pageInfo.setText(getString(R.string.workshop_page_unavailable, targetPage, page));
            }
            return;
        }
        showPage(targetPage, queryText, result.items, result.total, result.pageCount);
    }

    private void showPage(int targetPage, String queryText, List<WorkshopItem> items, long total, int pageCount) {
        page = targetPage;
        availablePages = Math.max(page, pageCount);
        loading = false;
        hasLoadedPage = true;
        updatePageControls();
        accountAtLastLoad = runtime.core.account();
        onPageLoaded();
        List<WorkshopItem> visibleItems = items;
        if (subscribedPage && !queryText.isEmpty()) {
            String needle = queryText.toLowerCase(Locale.ROOT);
            visibleItems = items.stream().filter(item -> item.title.toLowerCase(Locale.ROOT).contains(needle)
                    || item.description.toLowerCase(Locale.ROOT).contains(needle)).collect(Collectors.toList());
        }
        pageInfo.setText(subscribedPage && !queryText.isEmpty()
                ? getString(R.string.subscribed_page_matches, page, visibleItems.size(), total)
                : getString(R.string.workshop_page, page, total));
        if (subscribedPage && !queryText.isEmpty() && visibleItems.isEmpty())
            pageInfo.setText(getString(R.string.subscribed_page_empty, total));
        if (!subscribedPage && creatorId() == null && total > (long) availablePages * SteamCore.WORKSHOP_PAGE_SIZE)
            pageInfo.setText(getString(R.string.workshop_page_capped, page, total, availablePages));
        showGrid(visibleItems);
        if (!subscribedPage && creatorId() == null && SteamCore.isPublicSteamId(queryText)) {
            pageInfo.setText("");
            gridEmpty.setVisibility(View.GONE);
        }
        int token = request;
        int position = savedGridPosition;
        savedGridPosition = 0;
        OneShotPreDrawListener.add(scroll, () -> {
            if (token == request) scroll.scrollTo(0, position);
        });
    }

    private void updatePageControls() {
        // Applying a new filter cancels the current request and starts a fresh search.
        if (query != null) query.setEnabled(true);
        pageInput.setEnabled(!loading);
        if (!loading) {
            pageInput.setError(null);
            pageInput.setText(getString(R.string.workshop_page_number, page));
        }
        pageControls.setPageRange(page, availablePages);
        pageControls.setAvailablePages(!loading && hasLoadedPage && page > 1, !loading && page < availablePages);
    }

    private void submitPage() {
        int target;
        try { target = Integer.parseInt(pageInput.getText().trim()); }
        catch (NumberFormatException error) { pageInput.setError(AppLocale.tr("请输入有效页码", "Enter a valid page number")); return; }
        if (target < 1 || target > availablePages) {
            pageInput.setError(AppLocale.tr("页码超出范围", "Page number out of range"));
            return;
        }
        pageInput.clearInputFocus();
        loadPage(target);
    }

    private void failed(int token, String message) {
        runOnUiThread(() -> {
            if (isDestroyed() || token != request) return;
            loading = false;
            updatePageControls();
            pageInfo.setText(message);
            scheduleTilePreviews();
        });
    }

    private String extractId(String value) {
        try {
            if (value.matches("[0-9]{1,20}")) {
                SteamCore.parseId(value);
                return value;
            }
            Uri uri = Uri.parse(value);
            if ("https".equals(uri.getScheme()) && "steamcommunity.com".equalsIgnoreCase(uri.getHost())) {
                String id = uri.getQueryParameter("id");
                SteamCore.parseId(id);
                return id;
            }
        } catch (Exception ignored) {}
        return null;
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("gridScroll", scroll.getScrollY());
        state.putInt("page", page);
        state.putInt("availablePages", availablePages);
        if (creatorId() != null || search == null) return;
        state.putString("search", search.getText());
        state.putString("submittedSearch", submittedSearch);
        state.putBoolean("searchVisible", searchRow.getVisibility() == View.VISIBLE);
        state.putIntArray("types", type.getSelection());
        state.putIntArray("ratings", rating.getSelection());
        state.putIntArray("categories", category.getSelection());
        state.putInt("sort", sort.getSelection());
    }
}
