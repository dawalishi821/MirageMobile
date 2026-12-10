package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.core.graphics.ColorUtils;
import androidx.core.view.OneShotPreDrawListener;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import cn.mirage.scene.WallpaperBakeState;
import cn.mirage.steam.SteamCore;
import cn.mirage.steam.SteamLoginError;
import cn.mirage.steam.WorkshopItem;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

    private static final String FILTER_PREFS = "workshop-filters";
    private static final String[] CATEGORY_TAGS = {"", "Anime", "Nature", "Abstract", "Landscape", "Sci-Fi", "Cartoon",
            "Cyberpunk", "Fantasy", "Game", "Girl", "Animal", "Music", "Vehicle", "Technology", "Retro", "City",
            "Space", "Dark", "Pixel Art", "Minimalist", "Underwater", "Relaxing", "Medieval"};
    private SteamRuntime runtime;
    private DownloadedWallpaperActions.ApplyPreviewFlow applyPreview;
    private final WorkshopImages images = new WorkshopImages();
    private MiuixInput search;
    private MiuixButton clearSearch;
    private LinearLayout searchRow;
    private LinearLayout activeChipsContainer;
    private LinearLayout searchChipRow;
    private TextView searchChipText;
    private MiuixSelect sort;
    private MiuixMultiSelect type;
    private MiuixMultiSelect rating;
    private MiuixMultiSelect category;
    private int[] appliedTypes = {0};
    private int[] appliedRatings = {1};
    private int[] appliedCategories = {0};
    private int appliedSort = Sort.WEEK.ordinal();
    private TextView pageInfo;
    private LinearLayout authorResults;
    private Future<?> authorSearch;
    private int authorRequest;
    private String submittedSearch = "";
    private String gridTitle;
    private int savedGridPosition;
    private LinearLayout results;
    private LinearLayout loadErrorBlock;
    private TextView loadErrorText;
    private MiuixButton loadErrorRetry;
    private MiuixButton loadErrorSignIn;
    private int failedPage = 1;
    private MiuixDialog numericSearchDialog;
    private WallpaperGrid grid;
    private TextView gridEmpty;
    private final Map<String, WorkshopTaskProgress> progressById = new HashMap<>();
    private final Map<String, FrameLayout> tilesById = new HashMap<>();
    private final Map<String, TextView> downloadedBadgesById = new HashMap<>();
    private Set<String> downloadedIds = Collections.emptySet();
    private int downloadedScanGen;
    private String lastDownloadedJobKey = "";
    private WallpaperBakeState activeBakeState = new WallpaperBakeState();
    private MiuixPagination pageControls;
    private record PageKey(
            String account, String query, String type, String rating, String category, Sort sort, int page) {}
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
    private boolean animatedListPreviews = true;
    private boolean filterSidebarMode;
    private MiuixDensityToggle densityToggle;
    private WorkshopInspectorPane inspectorPane;
    private String selectedInspectorId;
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
    private MiuixButton signInPrompt;

    /**
     * In sign-in-free mode the Subscribed tab stays visible and offers the way back to Steam sign-in.
     * When signed out in Steam mode the Steam welcome card and status strip already provide it.
     */
    private void updateSignInPrompt() {
        if (signInPrompt == null) {
            return;
        }
        boolean show = waitingForSubscriptionLogin && directMode();
        signInPrompt.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    boolean shouldAbortCreateEarly() { return false; }

    String creatorId() { return null; }

    protected boolean hasLoadedPage() { return hasLoadedPage; }

    protected void onPageLoaded() {}

    protected void onInspectorSubscriptionChanged(String itemId, boolean subscribed) {}

    protected void reloadSubscribedPage() {
        if (results == null) {
            return;
        }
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
        if (WorkshopConsent.hasDecided(this) && !WorkshopConsent.isEnabled(this)) {
            redirectToLocalDownloads();
            return;
        }
        String author = creatorId();
        boolean authorPage = author != null;
        if (authorPage) {
            try { SteamCore.parseId(author); }
            catch (IllegalArgumentException invalid) { finish(); return; }
        }
        runtime = SteamRuntime.get(this);
        animatedListPreviews = MirageApplication.isAnimatedListPreviewsEnabled(this);
        applyPreview = new DownloadedWallpaperActions.ApplyPreviewFlow(this, runtime.disk, null);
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
        boolean wideLayout = WindowLayout.widthClass(this) != WindowLayout.WidthClass.COMPACT;
        filterSidebarMode = !authorPage && WindowLayout.usesFilterSidebar(this);
        if (!authorPage) {
            searchRow = new LinearLayout(this);
            searchRow.setOrientation(LinearLayout.VERTICAL);
            searchRow.setGravity(Gravity.CENTER_HORIZONTAL);
            searchRow.setPadding(dp(MirageSpace.S), dp(MirageSpace.XS), dp(MirageSpace.S), dp(MirageSpace.XS));
            searchRow.setBackgroundColor(getColor(R.color.mirage_panel));
            addAboveContent(searchRow);
            searchPanel(searchRow);
            ConstrainedLinearLayout searchInner = new ConstrainedLinearLayout(this);
            searchInner.setOrientation(LinearLayout.HORIZONTAL);
            searchInner.setGravity(Gravity.CENTER_VERTICAL);
            searchInner.setMaxWidthPx(dp(WindowLayout.FILTER_PANEL_MAX_WIDTH_DP));
            searchRow.addView(searchInner, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            search = input(searchInner, subscribedPage
                    ? AppLocale.tr("筛选本页已订阅作品", "Filter subscribed items on this page")
                    : AppLocale.tr("作品、作者昵称、Steam ID", "Title, creator name, or Steam ID"),
                    InputType.TYPE_CLASS_TEXT);
            search.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            search.setMaxLength(512);
            clearSearch = button(searchInner, "×", view -> {
                search.setText("");
                search.focusInput();
            });
            clearSearch.setCompact(true);
            clearSearch.setAccessibilityLabel(AppLocale.tr("清除搜索", "Clear search"));
            var clearParams = new LinearLayout.LayoutParams(dp(48), dp(48));
            clearParams.setMarginStart(dp(MirageSpace.XS));
            clearSearch.setLayoutParams(clearParams);
            clearSearch.setVisibility(View.GONE);
            MiuixButton submit = button(searchInner, AppLocale.tr("搜索", "Search"), view -> submitSearch());
            var submitParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
            submitParams.setMarginStart(dp(MirageSpace.XS));
            submit.setLayoutParams(submitParams);
            searchRow.setVisibility(View.GONE);
            search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            search.setAction(this::submitSearch);
            search.setTextChanged(this::updateClearSearchVisibility);

            type = new MiuixMultiSelect(this, AppLocale.tr("类型", "Type"), WallpaperFilters.typeLabels(), true);
            rating = new MiuixMultiSelect(this, AppLocale.tr("分级", "Rating"), WallpaperFilters.ratingLabels(), true);
            category = new MiuixMultiSelect(this, AppLocale.tr("题材", "Genre"), categoryLabels(), true);
            String[] sortLabels = Arrays.stream(Sort.values()).map(Sort::toString).toArray(String[]::new);

            if (filterSidebarMode) {
                ScrollView[] sidebarScroll = new ScrollView[1];
                LinearLayout sidebar = WallpaperTileViews.createFilterSidebarBody(
                        this, sidebarScroll, this::hideFilters, this::resetFilters);

                sidebar.addView(type, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                sidebar.addView(rating, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                sidebar.addView(category, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                sort = WallpaperFilters.selector(
                        this, sidebar, AppLocale.tr("排序", "Sort"), sortLabels);
                sort.setVisibility(subscribedPage ? View.GONE : View.VISIBLE);

                query = button(sidebar, AppLocale.tr("应用筛选", "Apply Filters"), view -> {
                    recordAppliedFiltersFromControls();
                    applyFilters();
                });
                query.setPrimary(true);
                LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
                applyLp.topMargin = dp(10);
                query.setLayoutParams(applyLp);

                View sidebarHost = setLeftWorkspaceSidebar(sidebarScroll[0], WindowLayout.FILTER_SIDEBAR_WIDTH_DP);
                filterPanel(sidebarHost);
            } else {
                ConstrainedLinearLayout filters = new ConstrainedLinearLayout(this);
                filters.setOrientation(LinearLayout.VERTICAL);
                filters.setMaxWidthPx(dp(WindowLayout.FILTER_PANEL_MAX_WIDTH_DP));
                filters.setPadding(dp(8), dp(4), dp(8), dp(8));
                GradientDrawable filterSurface = new GradientDrawable();
                filterSurface.setColor(getColor(R.color.mirage_surface));
                filterSurface.setCornerRadius(dp(12));
                filters.setBackground(filterSurface);
                filters.setElevation(dp(1));
                LinearLayout.LayoutParams filterParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
                filterParams.gravity = Gravity.CENTER_HORIZONTAL;
                filterParams.setMargins(dp(8), dp(8), dp(8), dp(8));
                body.addView(filters, filterParams);
                filterPanel(filters);
                if (wideLayout) {
                    LinearLayout row1 = new LinearLayout(this);
                    row1.setOrientation(LinearLayout.HORIZONTAL);
                    row1.addView(type, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
                    row1.addView(rating, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
                    filters.addView(row1, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                    LinearLayout row2 = new LinearLayout(this);
                    row2.setOrientation(LinearLayout.HORIZONTAL);
                    row2.addView(category, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
                    sort = new MiuixSelect(this, AppLocale.tr("排序", "Sort"), sortLabels);
                    sort.setVisibility(subscribedPage ? View.GONE : View.VISIBLE);
                    row2.addView(sort, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
                    filters.addView(row2, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                } else {
                    filters.addView(type, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                    filters.addView(rating, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                    filters.addView(category, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                    sort = WallpaperFilters.selector(
                            this,
                            filters,
                            AppLocale.tr("排序", "Sort"),
                            sortLabels);
                    sort.setVisibility(subscribedPage ? View.GONE : View.VISIBLE);
                }
                query = button(filters, AppLocale.tr("应用筛选", "Apply Filters"), view -> {
                    // Record applied state before hideFilters() invokes onFiltersHidden() so restore is a no-op.
                    recordAppliedFiltersFromControls();
                    hideFilters();
                    applyFilters();
                });
                query.setPrimary(true);
                filters.setVisibility(View.GONE);
            }

            activeChipsContainer = new LinearLayout(this);
            activeChipsContainer.setOrientation(LinearLayout.VERTICAL);
            activeChipsContainer.setPadding(dp(MirageSpace.S), dp(MirageSpace.XS), dp(MirageSpace.S), 0);
            activeChipsContainer.setVisibility(View.GONE);
            body.addView(activeChipsContainer, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            searchChipText = addRemovableChip(
                    activeChipsContainer,
                    this::showSearch,
                    this::clearSubmittedSearch,
                    AppLocale.tr("清除搜索", "Clear search"));
            searchChipRow = (LinearLayout) searchChipText.getParent();
            searchChipRow.setVisibility(View.GONE);

            authorResults = panel(body);
            authorResults.setBackgroundColor(getColor(R.color.mirage_panel));
            authorResults.setVisibility(View.GONE);

            loadPersistedFilters();
        }
        if (state != null) {
            savedGridPosition = state.getInt("gridScroll");
            page = state.getInt("page", 1);
            availablePages = Math.max(page, state.getInt("availablePages", 1));
            if (WindowLayout.usesInspectorPane(this)) {
                selectedInspectorId = state.getString("selectedInspectorId");
            }
            if (!authorPage) {
                search.setText(state.getString("search", ""));
                submittedSearch = state.getString("submittedSearch", state.getString("search", ""));
                searchRow.setVisibility(state.getBoolean("searchVisible") ? View.VISIBLE : View.GONE);
                updateBackCallbackEnabled();
                int[] types = state.getIntArray("types");
                if (types != null) {
                    appliedTypes = normalizeSelection(types, WallpaperFilters.TYPES.length);
                }
                int[] ratings = state.getIntArray("ratings");
                if (ratings != null) {
                    appliedRatings = normalizeSelection(ratings, WallpaperFilters.RATINGS.length);
                }
                int[] categories = state.getIntArray("categories");
                if (categories != null) {
                    appliedCategories = normalizeSelection(categories, CATEGORY_TAGS.length);
                }
                if (state.containsKey("sort")) {
                    appliedSort = normalizeSort(state.getInt("sort", defaultSort()));
                }
            }
        }
        if (!authorPage) {
            syncFilterControlsToApplied();
            updateClearSearchVisibility();
            updateActiveChips();
        }
        LinearLayout infoBar = new LinearLayout(this);
        infoBar.setOrientation(LinearLayout.HORIZONTAL);
        infoBar.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(infoBar, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        pageInfo = new TextView(this);
        pageInfo.setTextSize(MirageType.SUBHEAD);
        pageInfo.setTextColor(getColor(R.color.mirage_text));
        pageInfo.setPadding(dp(10), dp(6), dp(10), dp(6));
        pageInfo.setLineSpacing(dp(2), 1);
        infoBar.addView(pageInfo, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        if (wideLayout) {
            densityToggle = WallpaperTileViews.attachDensityToggle(this, infoBar, next -> {
                if (grid != null) {
                    grid.setDensity(next);
                    scheduleTilePreviews();
                }
            });
        }
        if (subscribedPage) {
            signInPrompt = button(body, AppLocale.tr("登录 Steam", "Sign in to Steam"), view -> openSteamLogin());
            stylePrimary(signInPrompt);
            signInPrompt.setVisibility(View.GONE);
        }
        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        body.addView(results);
        ConstrainedLinearLayout constrainedError = new ConstrainedLinearLayout(this);
        constrainedError.setMaxWidthPx(dp(WindowLayout.ERROR_CARD_MAX_WIDTH_DP));
        loadErrorBlock = constrainedError;
        loadErrorBlock.setOrientation(LinearLayout.VERTICAL);
        loadErrorBlock.setGravity(Gravity.CENTER_HORIZONTAL);
        loadErrorBlock.setPadding(dp(MirageSpace.L), dp(MirageSpace.L), dp(MirageSpace.L), dp(MirageSpace.L));
        loadErrorBlock.setBackground(ripple(
                getColor(R.color.mirage_surface),
                getColor(R.color.mirage_divider),
                MirageSpace.RADIUS_CARD,
                0));
        var errorParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        errorParams.gravity = Gravity.CENTER_HORIZONTAL;
        errorParams.setMargins(dp(MirageSpace.M), dp(MirageSpace.L), dp(MirageSpace.M), dp(MirageSpace.L));
        results.addView(loadErrorBlock, errorParams);
        loadErrorText = text(loadErrorBlock, "", MirageType.BODY);
        loadErrorText.setGravity(Gravity.CENTER);
        loadErrorText.setPadding(dp(MirageSpace.S), 0, dp(MirageSpace.S), dp(MirageSpace.M));
        LinearLayout errorActions = new LinearLayout(this);
        errorActions.setOrientation(LinearLayout.HORIZONTAL);
        errorActions.setGravity(Gravity.CENTER);
        loadErrorBlock.addView(errorActions, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        loadErrorSignIn = button(errorActions, AppLocale.tr("登录 Steam", "Sign in to Steam"), view -> openSteamLogin());
        var signInParams = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1);
        signInParams.setMargins(dp(MirageSpace.XS), dp(MirageSpace.XS), dp(MirageSpace.XS), 0);
        loadErrorSignIn.setLayoutParams(signInParams);
        loadErrorSignIn.setVisibility(View.GONE);
        loadErrorRetry = button(errorActions, AppLocale.tr("重试", "Retry"), view -> retryFailedLoad());
        stylePrimary(loadErrorRetry);
        var retryParams = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1);
        retryParams.setMargins(dp(MirageSpace.XS), dp(MirageSpace.XS), dp(MirageSpace.XS), 0);
        loadErrorRetry.setLayoutParams(retryParams);
        loadErrorBlock.setVisibility(View.GONE);
        gridEmpty = text(results, "", MirageType.BODY);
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
        if (WindowLayout.usesInspectorPane(this)) {
            inspectorPane = new WorkshopInspectorPane(this, images, new WorkshopInspectorPane.Callbacks() {
                @Override public void onClose() {
                    clearInspectorSelection();
                    setRightInspectorVisible(false);
                }
                @Override public void onDownload(WorkshopItem item) {
                    startWorkshopDownload(item);
                }
                @Override public void onApplyLocal(WorkshopTasks.Downloaded local) {
                    if (applyPreview != null) {
                        applyPreview.launch(local);
                    }
                }
                @Override public void onSubscriptionChanged(String itemId, boolean subscribed) {
                    onInspectorSubscriptionChanged(itemId, subscribed);
                }
                @Override public boolean isDownloaded(String itemId) {
                    return downloadedIds.contains(itemId);
                }
                @Override public WorkshopTasks.Job activeTaskFor(String itemId) {
                    return activeTaskForItem(itemId);
                }
                @Override public WallpaperBakeState activeBakeState() {
                    return activeBakeState;
                }
            });
            setRightWorkspaceInspector(inspectorPane.rootView(), WindowLayout.INSPECTOR_WIDTH_DP);
        }
        refreshDownloadedIds();
        if (WorkshopConsent.isEnabled(this)) {
            findAuthors();
            loadPage(page);
        } else {
            pageControls.setVisibility(View.GONE);
            if (pageInfo != null) {
                pageInfo.setVisibility(View.GONE);
            }
            if (!WorkshopConsent.hasDecided(this)) {
                promptWorkshopConsent();
            }
        }
    }

    private void redirectToLocalDownloads() {
        if (creatorId() == null) {
            startActivity(new Intent(this, DownloadedWallpapersActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        }
        finish();
    }

    private void promptWorkshopConsent() {
        WorkshopConsent.showDialog(
                this,
                true,
                () -> {
                    if (isDestroyed() || isFinishing()) {
                        return;
                    }
                    refreshWorkshopAccess();
                    if (pageInfo != null) {
                        pageInfo.setVisibility(View.VISIBLE);
                    }
                    updatePageControls();
                    findAuthors();
                    loadPage(page, true);
                },
                () -> {
                    if (isDestroyed() || isFinishing()) {
                        return;
                    }
                    redirectToLocalDownloads();
                });
    }

    private static String[] categoryLabels() {
        return new String[]{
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
        };
    }

    private TextView addRemovableChip(
            LinearLayout parent,
            Runnable onLabelClick,
            Runnable onRemoveClick,
            String removeLabel) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setMinimumHeight(dp(44));
        int accent = getColor(R.color.mirage_accent);
        GradientDrawable chipBg = new GradientDrawable();
        chipBg.setColor(getColor(R.color.mirage_info));
        chipBg.setCornerRadius(dp(MirageSpace.RADIUS_CARD));
        chipBg.setStroke(dp(1), getColor(R.color.mirage_divider));
        chip.setBackground(chipBg);
        var chipParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        chipParams.bottomMargin = dp(MirageSpace.XS);
        parent.addView(chip, chipParams);

        TextView label = new TextView(this);
        label.setTextSize(MirageType.FOOTNOTE);
        label.setTextColor(accent);
        label.setMaxLines(2);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(dp(MirageSpace.M), dp(MirageSpace.S), dp(MirageSpace.XS), dp(MirageSpace.S));
        label.setBackground(ripple(
                Color.TRANSPARENT, 0, MirageSpace.RADIUS_CARD, ColorUtils.setAlphaComponent(accent, 0x18)));
        label.setFocusable(true);
        label.setClickable(true);
        label.setOnClickListener(view -> onLabelClick.run());
        chip.addView(label, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f));

        TextView remove = new TextView(this);
        remove.setText("×");
        remove.setTextSize(MirageType.HEADLINE);
        remove.setTypeface(null, Typeface.BOLD);
        remove.setTextColor(accent);
        remove.setGravity(Gravity.CENTER);
        remove.setBackground(ripple(Color.TRANSPARENT, 0, 22, ColorUtils.setAlphaComponent(accent, 0x22)));
        remove.setContentDescription(removeLabel);
        remove.setTooltipText(removeLabel);
        remove.setFocusable(true);
        remove.setClickable(true);
        remove.setOnClickListener(view -> onRemoveClick.run());
        chip.addView(remove, new LinearLayout.LayoutParams(dp(44), dp(44)));
        return label;
    }

    private int[] defaultTypes() { return new int[]{0}; }
    private int[] defaultRatings() { return new int[]{subscribedPage ? 0 : 1}; }
    private int[] defaultCategories() { return new int[]{0}; }
    private int defaultSort() { return Sort.WEEK.ordinal(); }

    private static boolean isAllSelection(int[] selection) {
        return selection == null || selection.length == 0 || (selection.length == 1 && selection[0] == 0);
    }

    private static int[] normalizeSelection(int[] indices, int size) {
        if (indices == null || size <= 0) {
            return new int[]{0};
        }
        boolean[] seen = new boolean[size];
        int count = 0;
        for (int index : indices) {
            if (index == 0) {
                return new int[]{0};
            }
            if (index > 0 && index < size && !seen[index]) {
                seen[index] = true;
                count++;
            }
        }
        if (count == 0) {
            return new int[]{0};
        }
        int[] result = new int[count];
        int pos = 0;
        for (int i = 1; i < size; i++) {
            if (seen[i]) {
                result[pos++] = i;
            }
        }
        return result;
    }

    private static int normalizeSort(int ordinal) {
        Sort[] values = Sort.values();
        return ordinal >= 0 && ordinal < values.length ? ordinal : Sort.WEEK.ordinal();
    }

    private String filterPrefPrefix() {
        return subscribedPage ? "subscribed_" : "workshop_";
    }

    private void loadPersistedFilters() {
        SharedPreferences prefs = getSharedPreferences(FILTER_PREFS, MODE_PRIVATE);
        String prefix = filterPrefPrefix();
        appliedTypes = readPersistedTags(prefs, prefix + "types", WallpaperFilters.TYPES, defaultTypes());
        appliedRatings = readPersistedTags(prefs, prefix + "ratings", WallpaperFilters.RATINGS, defaultRatings());
        appliedCategories = readPersistedTags(prefs, prefix + "categories", CATEGORY_TAGS, defaultCategories());
        appliedSort = subscribedPage
                ? defaultSort()
                : readPersistedSort(prefs, prefix + "sort", defaultSort());
    }

    private void savePersistedFilters() {
        if (creatorId() != null) {
            return;
        }
        SharedPreferences.Editor editor = getSharedPreferences(FILTER_PREFS, MODE_PRIVATE).edit();
        String prefix = filterPrefPrefix();
        editor.putString(prefix + "types", encodeTags(appliedTypes, WallpaperFilters.TYPES));
        editor.putString(prefix + "ratings", encodeTags(appliedRatings, WallpaperFilters.RATINGS));
        editor.putString(prefix + "categories", encodeTags(appliedCategories, CATEGORY_TAGS));
        if (!subscribedPage) {
            editor.putString(prefix + "sort", Sort.values()[normalizeSort(appliedSort)].name());
        }
        editor.apply();
    }

    private static String encodeTags(int[] selection, String[] tags) {
        if (isAllSelection(selection)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int index : selection) {
            if (index > 0 && index < tags.length && !tags[index].isEmpty()) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(tags[index]);
            }
        }
        return sb.toString();
    }

    private static int[] readPersistedTags(SharedPreferences prefs, String key, String[] tags, int[] fallback) {
        if (!prefs.contains(key)) {
            return fallback.clone();
        }
        String raw = prefs.getString(key, "");
        if (raw == null || raw.isEmpty()) {
            return new int[]{0};
        }
        String[] parts = raw.split(",");
        int[] indices = new int[parts.length];
        int count = 0;
        for (String part : parts) {
            for (int i = 1; i < tags.length; i++) {
                if (tags[i].equals(part)) {
                    indices[count++] = i;
                    break;
                }
            }
        }
        return count == 0 ? fallback.clone() : normalizeSelection(Arrays.copyOf(indices, count), tags.length);
    }

    private static int readPersistedSort(SharedPreferences prefs, String key, int fallback) {
        String raw = prefs.getString(key, null);
        if (raw == null || raw.isEmpty()) {
            return fallback;
        }
        try {
            return Sort.valueOf(raw).ordinal();
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    private void recordAppliedFiltersFromControls() {
        if (type == null) {
            return;
        }
        appliedTypes = normalizeSelection(type.getSelection(), WallpaperFilters.TYPES.length);
        appliedRatings = normalizeSelection(rating.getSelection(), WallpaperFilters.RATINGS.length);
        appliedCategories = normalizeSelection(category.getSelection(), CATEGORY_TAGS.length);
        appliedSort = subscribedPage ? defaultSort() : normalizeSort(sort.getSelection());
        savePersistedFilters();
        updateActiveChips();
    }

    private void syncFilterControlsToApplied() {
        if (type == null) {
            return;
        }
        type.setSelection(appliedTypes);
        rating.setSelection(appliedRatings);
        category.setSelection(appliedCategories);
        sort.setSelection(appliedSort);
    }

    @Override void onFilterVisibilityChanged(boolean visible) {
        if (grid != null && filterSidebarMode) {
            grid.setReferenceWidthOffsetPx(visible ? leftWorkspaceSidebarWidthPx() : 0);
            grid.post(this::scheduleTilePreviews);
        }
    }

    @Override void onFiltersHidden() {
        syncFilterControlsToApplied();
    }

    private void resetFilters() {
        appliedTypes = defaultTypes();
        appliedRatings = defaultRatings();
        appliedCategories = defaultCategories();
        appliedSort = defaultSort();
        syncFilterControlsToApplied();
        savePersistedFilters();
        applyFilters();
    }

    private void updateActiveChips() {
        if (activeChipsContainer == null) {
            return;
        }
        boolean hasSearch = !submittedSearch.isEmpty();
        if (hasSearch) {
            String chipLabel = subscribedPage
                    ? AppLocale.trf("本页：“%s”", "This page: \"%s\"", submittedSearch)
                    : AppLocale.trf("“%s”", "\"%s\"", submittedSearch);
            searchChipText.setText(chipLabel);
            searchChipText.setContentDescription(AppLocale.trf(
                    "当前搜索：%s，点按可修改", "Current search: %s. Tap to edit", submittedSearch));
            searchChipRow.setVisibility(View.VISIBLE);
        } else {
            searchChipRow.setVisibility(View.GONE);
        }
        activeChipsContainer.setVisibility(hasSearch ? View.VISIBLE : View.GONE);
    }

    private void updateClearSearchVisibility() {
        if (clearSearch == null || search == null) {
            return;
        }
        clearSearch.setVisibility(search.getText().isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void showSearch() {
        if (searchRow.getVisibility() != View.VISIBLE) {
            search.setText(submittedSearch);
            search.setSelection(search.length());
        }
        updateClearSearchVisibility();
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
        setHeaderFilter(authorPage ? null : () -> {
            if (!filterSidebarMode) {
                scroll.scrollTo(0, 0);
            }
            toggleFilters();
        });
    }

    private void refreshPage() {
        if (loading) {
            return;
        }
        if (subscribedPage && !requireSteamMode()) {
            return;
        }
        if (subscribedPage && !runtime.core.loggedIn() && runtime.hasSavedLogin() && !runtime.authenticating) {
            runtime.restore(this);
        }
        savedGridPosition = scroll.getScrollY();
        findAuthors();
        int target = loadErrorBlock != null && loadErrorBlock.getVisibility() == View.VISIBLE ? failedPage : page;
        loadPage(target, true);
    }

    private void retryFailedLoad() {
        if (loading) {
            return;
        }
        if (subscribedPage && !directMode() && !runtime.core.loggedIn()
                && runtime.hasSavedLogin() && !runtime.authenticating) {
            runtime.restore(this);
        }
        findAuthors();
        loadPage(Math.max(1, failedPage), true);
    }

    private void submitSearch() {
        search.clearInputFocus();
        searchRow.setVisibility(View.GONE);
        updateBackCallbackEnabled();
        String value = search.getText().trim();
        if (!subscribedPage && !SteamCore.isPublicSteamId(value)) {
            String urlId = extractUrlId(value);
            if (urlId != null) {
                search.setText(submittedSearch);
                openDetails(urlId, null);
                return;
            }
            String numericId = extractNumericId(value);
            if (numericId != null) {
                showNumericSearchChoice(numericId);
                return;
            }
        }
        runSearchQuery(value);
    }

    private void showNumericSearchChoice(String numericId) {
        if (numericSearchDialog != null && numericSearchDialog.isShowing()) {
            numericSearchDialog.dismiss();
        }
        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.trf("搜索 “%s”", "Search \"%s\"", numericId))
                .items(new String[]{
                        AppLocale.trf("打开作品 #%s", "Open item #%s", numericId),
                        AppLocale.tr("按关键词搜索", "Search by keyword")
                }, index -> {
                    if (index == 0) {
                        search.setText(submittedSearch);
                        openDetails(numericId, null);
                    } else {
                        runSearchQuery(numericId);
                    }
                })
                .negative(AppLocale.tr("取消", "Cancel"), () -> search.setText(submittedSearch));
        dialog.setOnCancelListener(ignored -> search.setText(submittedSearch));
        dialog.setOnDismissListener(ignored -> {
            if (numericSearchDialog == dialog) {
                numericSearchDialog = null;
            }
        });
        numericSearchDialog = dialog;
        dialog.show();
    }

    private void runSearchQuery(String value) {
        if (loading && pending != null) {
            pending.cancel(true);
            pending = null;
            loading = false;
            request++;
        }
        submittedSearch = value;
        if (search != null) {
            search.setText(value);
        }
        page = 1;
        savedGridPosition = 0;
        updateActiveChips();
        findAuthors();
        loadPage(1);
    }

    private void clearSubmittedSearch() {
        if (search != null) {
            search.setText("");
        }
        if (submittedSearch.isEmpty()) {
            return;
        }
        runSearchQuery("");
    }

    private void applyFilters() {
        if (pending != null) {
            pending.cancel(true);
        }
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
        if (!WorkshopConsent.isEnabled(this)) {
            return;
        }
        if (authorSearch != null) {
            authorSearch.cancel(true);
        }
        int token = ++authorRequest;
        if (authorResults == null) {
            return;
        }
        String value = submittedSearch;
        authorResults.removeAllViews();
        clearAuthorAvatars();
        authorResults.setVisibility(View.GONE);
        if (subscribedPage || creatorId() != null || value.isEmpty()) {
            return;
        }
        List<SteamCore.Creator> cached = AuthorSection.matching(value);
        boolean byId = SteamCore.isPublicSteamId(value);
        boolean communityLogin = !directMode() && (runtime.core.loggedIn() || runtime.hasSavedLogin());
        if (byId) {
            showAuthors(cached.isEmpty() ? List.of(new SteamCore.Creator(value, value, "")) : cached, "");
        } else {
            showAuthors(cached, communityLogin || directMode()
                    ? ""
                    : AppLocale.tr("登录 Steam 可按昵称搜索更多作者", "Sign in to Steam to search more creators by name"));
            if (!communityLogin) {
                return;
            }
        }
        authorSearch = runtime.requests.submit(() -> {
            try {
                if (!byId && directMode()) {
                    return;
                }
                List<SteamCore.Creator> matches = byId ? List.of(runtime.core.creator(value))
                        : runtime.core.searchCreators(value);
                runOnUiThread(() -> {
                    if (isDestroyed() || token != authorRequest) {
                        return;
                    }
                    var merged = new LinkedHashMap<String, SteamCore.Creator>();
                    for (var profile : cached) {
                        merged.put(profile.id(), profile);
                    }
                    for (var profile : matches) {
                        AuthorSection.remember(profile);
                        merged.put(profile.id(), profile);
                    }
                    showAuthors(merged.values().stream().limit(6).collect(Collectors.toList()),
                            merged.isEmpty() ? AppLocale.tr("没有匹配的作者", "No matching creators") : "");
                });
            } catch (Exception unavailable) {
                if (!byId) {
                    runOnUiThread(() -> {
                        if (!isDestroyed() && token == authorRequest) {
                            showAuthors(
                                    cached,
                                    AppLocale.tr("Steam 作者搜索暂不可用", "Steam creator search is temporarily unavailable"));
                        }
                    });
                }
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
        if (!authors.isEmpty()) {
            text(authorResults, AppLocale.tr("作者", "Creators"), MirageType.FOOTNOTE)
                    .setTextColor(getColor(R.color.mirage_muted));
        }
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
            String displayName = author.id().equals(author.name())
                    ? AppLocale.tr("Steam 作者", "Steam Creator") : author.name();
            TextView name = text(labels, displayName, MirageType.BODY);
            name.setPadding(dp(10), dp(4), dp(10), 0);
            TextView id = text(labels, author.id(), MirageType.CAPTION);
            id.setTextColor(getColor(R.color.mirage_muted));
            id.setPadding(dp(10), 0, dp(10), dp(4));
            text(row, "›", 22).setLayoutParams(new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
            TypedValue feedback = new TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, feedback, true)) {
                row.setBackgroundResource(feedback.resourceId);
            }
            row.setOnClickListener(view -> AuthorSection.openWorks(this, author.id(), author.name()));
            row.setFocusable(true);
        }
        if (!status.isEmpty()) {
            text(authorResults, status, MirageType.FOOTNOTE);
        }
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
        for (ImageView avatar : authorAvatars.keySet()) {
            images.cancel(avatar);
        }
        authorAvatars.clear();
    }

    private void showGrid(List<WorkshopItem> items) {
        hideLoadError();
        for (ImageView image : tiles.keySet()) {
            images.discardTile(image);
        }
        tiles.clear();
        tilesById.clear();
        downloadedBadgesById.clear();
        grid.removeAllViews();
        boolean empty = items.isEmpty();
        grid.setVisibility(empty ? View.GONE : View.VISIBLE);
        gridEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) {
            gridEmpty.setText(creatorId() != null
                    ? AppLocale.tr("本页没有公开的壁纸作品。", "No public wallpapers on this page.")
                    : subscribedPage
                    ? AppLocale.tr("没有找到符合筛选的已订阅作品。", "No subscribed items match the filters.")
                    : AppLocale.tr("没有找到作品，请调整关键词或筛选。", "No wallpapers found; adjust your keywords or filters."));
        }
        WorkshopItem matchedInspector = null;
        for (WorkshopItem item : items) {
            renderTile(item);
            if (selectedInspectorId != null && selectedInspectorId.equals(item.id)) {
                matchedInspector = item;
            }
        }
        if (inspectorPane != null && selectedInspectorId != null) {
            if (matchedInspector != null) {
                inspectorPane.showItem(matchedInspector);
                inspectorPane.setPreviewActive(previewActive);
            } else {
                clearInspectorSelection();
            }
        }
        updateTaskProgress();
        previewMotion.schedule();
    }

    private void renderTile(WorkshopItem item) {
        FrameLayout tile = wallpaperTile(item.title);
        String sizeMeta = item.size > 0 ? formatSize(item.size) : "";
        WallpaperTileViews.bindTileMeta(
                this, tile, item.type, item.rating, sizeMeta, WallpaperTileViews.TileOrigin.NONE, false);
        tile.setFocusable(true);
        grid.addView(tile);
        tiles.put((ImageView) tile.getTag(), item);
        tilesById.put(item.id, tile);
        WallpaperTileViews.setTileSelected(this, tile, inspectorPane != null && item.id.equals(selectedInspectorId));
        syncDownloadedBadge(item.id, tile, item.title);
        tile.setOnClickListener(view -> onTileClicked(item));
    }

    private void onTileClicked(WorkshopItem item) {
        if (inspectorPane == null) {
            openDetails(item.id, item);
            return;
        }
        if (isRightInspectorVisible() && item.id.equals(selectedInspectorId)) {
            return;
        }
        selectInspectorItem(item);
    }

    private void selectInspectorItem(WorkshopItem item) {
        if (selectedInspectorId != null) {
            FrameLayout previous = tilesById.get(selectedInspectorId);
            if (previous != null) {
                WallpaperTileViews.setTileSelected(this, previous, false);
            }
        }
        selectedInspectorId = item.id;
        FrameLayout next = tilesById.get(item.id);
        if (next != null) {
            WallpaperTileViews.setTileSelected(this, next, true);
        }
        setRightInspectorVisible(true);
        inspectorPane.showItem(item);
        inspectorPane.setPreviewActive(previewActive);
    }

    private void clearInspectorSelection() {
        if (selectedInspectorId != null) {
            FrameLayout previous = tilesById.get(selectedInspectorId);
            if (previous != null) {
                WallpaperTileViews.setTileSelected(this, previous, false);
            }
            selectedInspectorId = null;
        }
        if (inspectorPane != null) {
            inspectorPane.clearSelection();
        }
    }

    private WorkshopTasks.Job activeTaskForItem(String itemId) {
        if (itemId == null || itemId.isEmpty()) {
            return null;
        }
        WorkshopTasks.TaskSnapshot snap = WorkshopTasks.snapshot(this);
        boolean direct = directMode();
        WorkshopTasks.Job best = null;
        for (WorkshopTasks.Job task : snap.allTasks()) {
            if (!itemId.equals(task.id) || !WorkshopTaskProgress.shows(task)) {
                continue;
            }
            best = best == null ? task : WorkshopTasks.preferDisplayTask(best, task, direct);
        }
        return best;
    }

    private TextView createDownloadedBadge() {
        return WallpaperTileViews.createCapsuleBadge(
                this, AppLocale.tr("已下载", "Downloaded"), getColor(R.color.mirage_badge_active));
    }

    private void syncDownloadedBadge(String id, FrameLayout tile, String title) {
        boolean downloaded = downloadedIds.contains(id);
        boolean showBadge = downloaded && !progressById.containsKey(id);
        TextView badge = downloadedBadgesById.get(id);
        if (showBadge) {
            if (badge == null) {
                badge = createDownloadedBadge();
                downloadedBadgesById.put(id, badge);
            }
            if (badge.getParent() != tile) {
                if (badge.getParent() instanceof FrameLayout old) {
                    old.removeView(badge);
                }
                var params = new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP | Gravity.END);
                params.topMargin = dp(MirageSpace.S);
                params.setMarginEnd(dp(MirageSpace.S));
                tile.addView(badge, params);
            }
            badge.setVisibility(View.VISIBLE);
        } else if (badge != null) {
            badge.setVisibility(View.GONE);
        }
        if (title != null) {
            tile.setContentDescription(downloaded
                    ? title + " · " + AppLocale.tr("已下载", "Downloaded")
                    : title);
        }
    }

    private void updateDownloadedBadges() {
        for (var entry : tilesById.entrySet()) {
            FrameLayout tile = entry.getValue();
            WorkshopItem item = tiles.get((ImageView) tile.getTag());
            syncDownloadedBadge(entry.getKey(), tile, item == null ? null : item.title);
        }
        if (inspectorPane != null) {
            inspectorPane.refreshActionState();
        }
    }

    private void refreshDownloadedIds() {
        if (isDestroyed() || runtime == null) {
            return;
        }
        final int token = ++downloadedScanGen;
        final Context appCtx = getApplicationContext();
        MirageExecutors.executeQuietly(runtime.disk, () -> {
            Set<String> scanned = scanDownloadedWorkshopIds(appCtx);
            runOnUiThread(() -> {
                if (isDestroyed() || token != downloadedScanGen) {
                    return;
                }
                if (!scanned.equals(downloadedIds)) {
                    downloadedIds = scanned;
                    updateDownloadedBadges();
                    if (inspectorPane != null) {
                        inspectorPane.refreshLocalState();
                    }
                }
            });
        });
    }

    private static Set<String> scanDownloadedWorkshopIds(Context context) {
        Set<String> ids = new HashSet<>();
        File root = WorkshopTasks.root(context);
        if (Files.isSymbolicLink(root.toPath())) {
            return ids;
        }
        File packages = new File(root, "packages");
        if (!Files.isSymbolicLink(packages.toPath())) {
            File[] files = packages.listFiles();
            if (files != null) {
                for (File file : files) {
                    String name = file.getName();
                    if (!name.endsWith(".mpkg") || !file.isFile()
                            || Files.isSymbolicLink(file.toPath()) || file.length() <= 0) {
                        continue;
                    }
                    String id = name.substring(0, name.length() - 5);
                    if (isValidWorkshopId(id)) {
                        ids.add(id);
                    }
                }
            }
        }
        File contents = new File(root, "content");
        if (!Files.isSymbolicLink(contents.toPath())) {
            File[] dirs = contents.listFiles();
            if (dirs != null) {
                for (File dir : dirs) {
                    String id = dir.getName();
                    if (!isValidWorkshopId(id) || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) {
                        continue;
                    }
                    File project = new File(dir, "project.json");
                    if (project.isFile() && !Files.isSymbolicLink(project.toPath()) && project.length() > 0) {
                        ids.add(id);
                    }
                }
            }
        }
        return ids;
    }

    private static boolean isValidWorkshopId(String id) {
        try {
            SteamCore.parseId(id);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String jobFingerprint(WorkshopTasks.Job job) {
        return job == null ? "NONE" : job.progressKey() + ":" + job.state;
    }

    private void openDetails(String id, WorkshopItem known) {
        Intent intent = new Intent(this, WorkshopWallpaperDetailsActivity.class)
                .putExtra("id", id)
                .putExtra("title", known == null ? AppLocale.tr("壁纸详情", "Wallpaper Details") : known.title);
        if (known != null) {
            intent.putExtra("preview", known.preview)
                    .putExtra("animatedPreview", known.animatedPreview);
        }
        BottomNavigation.Tab origin = bottomTab();
        if (origin != null) {
            intent.putExtra(BottomNavigation.ORIGIN_TAB, origin.name());
        }
        startActivity(intent);
    }

    @Override void onWorkshopJobChanged(WorkshopTasks.Job job) {
        WorkshopTasks.TaskSnapshot snap = WorkshopTasks.snapshot(this);
        String nextJobKey = jobFingerprint(snap.downloadCurrent()) + "|" + jobFingerprint(snap.conversionCurrent());
        if (!nextJobKey.equals(lastDownloadedJobKey)) {
            boolean first = lastDownloadedJobKey.isEmpty();
            lastDownloadedJobKey = nextJobKey;
            if (!first) {
                refreshDownloadedIds();
                if (inspectorPane != null) {
                    inspectorPane.refreshLocalState();
                }
            }
        }
        updateTaskProgress(snap);
    }

    @Override void onBakeStateChanged(WallpaperBakeState state) {
        activeBakeState = state != null ? state : new WallpaperBakeState();
        updateTaskProgress();
        if (inspectorPane != null) {
            inspectorPane.onDownloadModeChanged();
        }
    }

    private void updateTaskProgress() {
        updateTaskProgress(WorkshopTasks.snapshot(this));
    }

    private void updateTaskProgress(WorkshopTasks.TaskSnapshot snap) {
        var bestById = new LinkedHashMap<String, WorkshopTasks.Job>();
        boolean direct = directMode();
        for (WorkshopTasks.Job task : snap.allTasks()) {
            if (!WorkshopTaskProgress.shows(task) || !tilesById.containsKey(task.id)) {
                continue;
            }
            bestById.merge(
                    task.id, task, (existing, candidate) ->
                    WorkshopTasks.preferDisplayTask(existing, candidate, direct));
        }
        String bakeId = WorkshopTaskProgress.showsBake(activeBakeState)
                && tilesById.containsKey(activeBakeState.getSourceId())
                ? activeBakeState.getSourceId() : null;
        WorkshopTasks.Job jobOnBakeTile = bakeId == null ? null : bestById.get(bakeId);
        if (bakeId != null && jobOnBakeTile != null && WorkshopService.running(jobOnBakeTile)) {
            bakeId = null;
        }
        var keepIds = new HashSet<String>(bestById.keySet());
        if (bakeId != null) {
            keepIds.add(bakeId);
        }

        for (var entry : bestById.entrySet()) {
            if (entry.getKey().equals(bakeId)) {
                continue;
            }
            var overlay = attachProgressOverlay(entry.getKey(), tilesById.get(entry.getKey()));
            overlay.render(entry.getValue());
        }
        if (bakeId != null) {
            var overlay = attachProgressOverlay(bakeId, tilesById.get(bakeId));
            overlay.renderBake(activeBakeState);
        }
        progressById.entrySet().removeIf(entry -> {
            if (keepIds.contains(entry.getKey())) {
                return false;
            }
            entry.getValue().stopAnimation();
            if (entry.getValue().getParent() instanceof FrameLayout parent) {
                parent.removeView(entry.getValue());
            }
            return true;
        });
        updateDownloadedBadges();
    }

    private WorkshopTaskProgress attachProgressOverlay(String wallpaperId, FrameLayout target) {
        var overlay = progressById.computeIfAbsent(wallpaperId, ignored -> new WorkshopTaskProgress(this));
        if (overlay.getParent() != target) {
            if (overlay.getParent() instanceof FrameLayout old) {
                old.removeView(overlay);
            }
            overlay.setScaleX(1f);
            overlay.setScaleY(1f);
            overlay.setTranslationX(0f);
            overlay.setTranslationY(0f);
            target.addView(overlay, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        }
        return overlay;
    }

    private void scheduleTilePreviews() {
        if (previewMotion != null) {
            previewMotion.schedule();
        }
    }

    private void updateTilePreviews() {
        if (isDestroyed() || previewMotion == null) {
            return;
        }
        boolean playAnimations = previewActive && !previewMotion.scrolling();
        boolean authorVisible = previewActive && !loading
                && authorResults != null && authorResults.getVisibility() == View.VISIBLE;
        boolean gridVisible = previewActive && !loading && results != null && results.getVisibility() == View.VISIBLE
                && grid != null && grid.getVisibility() == View.VISIBLE;
        for (var avatar : authorAvatars.entrySet()) {
            ImageView image = avatar.getKey();
            if (!authorVisible || !image.getLocalVisibleRect(visibleTile)) {
                images.cancel(image);
            } else if (images.needsPreview(image)) {
                images.loadTile(this, image, avatar.getValue(), avatar.getValue(), false, null);
            }
        }
        for (var tile : tiles.entrySet()) {
            ImageView image = tile.getKey();
            boolean visible = gridVisible && image.getLocalVisibleRect(visibleTile) && visibleTile.height() >= dp(20);
            if (!visible) {
                images.discardTile(image);
                if (gridVisible && image.getDrawable() instanceof AnimatedImageDrawable) {
                    View card = (View) image.getParent();
                    int rowTop = results.getTop() + grid.getTop() + card.getTop() - scroll.getScrollY();
                    int margin = grid.rowStride();
                    if (rowTop < -2 * margin || rowTop >= scroll.getHeight() + margin) {
                        image.setImageDrawable(null);
                    }
                }
                continue;
            }
            if (images.needsPreview(image)) {
                WorkshopItem item = tile.getValue();
                images.loadTile(
                        this, image, item.animatedPreview, item.preview, animatedListPreviews,
                        this::scheduleTilePreviews);
            }
            boolean animated = image.getDrawable() instanceof AnimatedImageDrawable;
            boolean play = animatedListPreviews && playAnimations && animated
                    && visibleTile.height() >= image.getHeight() / 2;
            WorkshopImages.setPlaying(image, play);
        }
    }

    @Override void onSteamStatusChanged() {
        if (isFinishing() || runtime == null || directMode() || loading) {
            return;
        }
        if (inspectorPane != null) {
            inspectorPane.onSteamStatusChanged();
        }
        if (!subscribedPage) {
            if (loadErrorBlock != null && loadErrorBlock.getVisibility() == View.VISIBLE
                    && loadErrorSignIn != null && loadErrorSignIn.getVisibility() == View.VISIBLE
                    && runtime.core.loggedIn()) {
                loadPage(Math.max(1, failedPage), true);
            }
            return;
        }
        if (waitingForSubscriptionLogin) {
            if (runtime.core.loggedIn()) {
                loadPage(1);
            } else {
                pageInfo.setText(subscriptionLoginHint());
            }
            updateSignInPrompt();
        } else if (!Objects.equals(accountAtLastLoad, runtime.core.account())
                || (loadErrorBlock != null
                        && loadErrorBlock.getVisibility() == View.VISIBLE
                        && runtime.core.loggedIn())) {
            loadPage(1);
        }
    }

    @Override void onDownloadModeChanged() {
        if (isFinishing() || recentPages == null) {
            return;
        }
        recentPages.evictAll();
        if (results != null) {
            if (pending != null) {
                pending.cancel(true);
            }
            pending = null;
            request++;
            if (authorSearch != null) {
                authorSearch.cancel(true);
            }
            authorRequest++;
            loading = false;
            findAuthors();
            loadPage(page, true);
        }
        updateTaskProgress();
        if (inspectorPane != null) {
            inspectorPane.onDownloadModeChanged();
        }
    }

    private String subscriptionLoginHint() {
        if (directMode()) {
            return AppLocale.tr(
                    "当前为免登录下载模式。订阅来自你的 Steam 账号，登录后即可在这里查看。",
                    "You're using sign-in-free downloads. Subscriptions come from your Steam account, "
                            + "so sign in to see them here.");
        }
        if (runtime.authenticating) {
            return AppLocale.tr("正在连接 Steam，登录后同步订阅…", "Connecting to Steam to sync subscriptions…");
        }
        if (runtime.hasSavedLogin()) {
            return AppLocale.tr("请恢复 Steam 登录后查看订阅。", "Restore your Steam session to view subscribed items.");
        }
        return AppLocale.tr("登录 Steam 后即可查看订阅。", "Sign in to Steam to view subscribed items.");
    }

    @Override protected void onResume() {
        super.onResume();
        if (WorkshopConsent.hasDecided(this) && !WorkshopConsent.isEnabled(this)) {
            redirectToLocalDownloads();
            return;
        }
        if (!WorkshopConsent.hasDecided(this)) {
            promptWorkshopConsent();
            return;
        }
        previewActive = true;
        boolean nextAnimated = MirageApplication.isAnimatedListPreviewsEnabled(this);
        if (nextAnimated != animatedListPreviews) {
            animatedListPreviews = nextAnimated;
            for (ImageView tileImage : tiles.keySet()) {
                images.discardTile(tileImage);
                images.resetRetry(tileImage);
                tileImage.setImageDrawable(null);
            }
        }
        WallpaperGrid.Density currentDensity = WallpaperGrid.Density.load(this);
        if (densityToggle != null) {
            densityToggle.setSelectedIndex(currentDensity.ordinal());
        }
        if (grid != null) {
            grid.setDensity(currentDensity);
        }
        images.resume();
        refreshDownloadedIds();
        if (inspectorPane != null) {
            inspectorPane.setPreviewActive(true);
            inspectorPane.refreshLocalState();
            inspectorPane.refreshActionState();
        }
        if (!hasLoadedPage && !loading) {
            findAuthors();
            loadPage(page);
        }
        scheduleTilePreviews();
    }

    @Override protected void onPause() {
        previewActive = false;
        if (inspectorPane != null) {
            inspectorPane.setPreviewActive(false);
        }
        if (previewMotion != null) {
            previewMotion.reset();
        }
        images.pause();
        updateTilePreviews();
        super.onPause();
    }

    @Override protected void onDestroy() {
        request++;
        authorRequest++;
        downloadedScanGen++;
        if (inspectorPane != null) {
            inspectorPane.close();
            inspectorPane = null;
        }
        if (numericSearchDialog != null && numericSearchDialog.isShowing()) {
            numericSearchDialog.dismiss();
        }
        numericSearchDialog = null;
        if (previewMotion != null) {
            previewMotion.reset();
        }
        if (pending != null) {
            pending.cancel(true);
        }
        if (authorSearch != null) {
            authorSearch.cancel(true);
        }
        images.close();
        super.onDestroy();
    }

    private void hideLoadError() {
        if (loadErrorBlock != null) {
            loadErrorBlock.setVisibility(View.GONE);
        }
        if (pageInfo != null) {
            pageInfo.setVisibility(View.VISIBLE);
        }
    }

    private void loadPage(int requestedPage) { loadPage(requestedPage, false); }

    private void loadPage(int requestedPage, boolean refresh) {
        if (!WorkshopConsent.isEnabled(this)) {
            return;
        }
        if (loading || requestedPage < 1) {
            return;
        }
        final int targetPage = subscribedPage || creatorId() != null ? requestedPage
                : Math.min(requestedPage, SteamCore.WORKSHOP_QUERY_PAGE_LIMIT);
        hideLoadError();
        if (subscribedPage && (directMode() || !runtime.core.loggedIn())) {
            waitingForSubscriptionLogin = true;
            accountAtLastLoad = runtime.core.account();
            showPage(1, "", List.of(), 0, 1);
            gridEmpty.setVisibility(View.GONE);
            pageInfo.setText(subscriptionLoginHint());
            updateSignInPrompt();
            return;
        }
        waitingForSubscriptionLogin = false;
        updateSignInPrompt();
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
        String[] kinds = creatorId() != null ? new String[0] : Arrays.stream(appliedTypes)
                .filter(index -> index > 0 && index < WallpaperFilters.TYPES.length)
                .mapToObj(index -> WallpaperFilters.TYPES[index]).toArray(String[]::new);
        String[] ages = creatorId() != null ? new String[0] : Arrays.stream(appliedRatings)
                .filter(index -> index > 0 && index < WallpaperFilters.RATINGS.length)
                .mapToObj(index -> WallpaperFilters.RATINGS[index]).toArray(String[]::new);
        String[] tags = creatorId() != null ? new String[0] : Arrays.stream(appliedCategories)
                .filter(index -> index > 0 && index < CATEGORY_TAGS.length)
                .mapToObj(index -> CATEGORY_TAGS[index]).toArray(String[]::new);
        Sort order = creatorId() != null ? Sort.WEEK : Sort.values()[normalizeSort(appliedSort)];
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
                    if (isDestroyed() || token != request) {
                        return;
                    }
                    if (subscribedPage && !requestedAccount.isEmpty()
                            && !requestedAccount.equals(runtime.core.account())) {
                        loading = false;
                        loadPage(1);
                        return;
                    }
                    if (!subscribedPage && requestedAccount.equals(runtime.core.account())
                            && (targetPage == 1 || result.returnedCount > 0)) {
                        recentPages.put(key, new RecentPage(result, SystemClock.elapsedRealtime()));
                    }
                    acceptPage(targetPage, queryText, result);
                });
            } catch (Exception error) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                boolean signInProblem = isSignInFailure(error);
                failed(token, targetPage, failureMessage(signInProblem), signInProblem);
            }
        });
    }

    private boolean isSignInFailure(Throwable error) {
        if (subscribedPage && (directMode() || !runtime.core.loggedIn())) {
            return true;
        }
        if (!directMode() && runtime.authenticating) {
            return true;
        }
        String required = SteamCore.accountRequiredMessage();
        Throwable current = error;
        for (int depth = 0; current != null && depth < 12; depth++, current = current.getCause()) {
            if (current instanceof SteamLoginError || current instanceof SteamCore.CredentialStoreException) {
                return true;
            }
            String msg = current.getMessage();
            if (msg != null && (msg.equals(required) || msg.contains("AccessDenied") || msg.contains("Expired"))) {
                return true;
            }
        }
        return false;
    }

    private String failureMessage(boolean signInProblem) {
        if (subscribedPage) {
            return signInProblem
                    ? AppLocale.tr("读取已订阅作品失败，请检查 Steam 登录状态后重试。",
                            "Failed to load subscriptions. Check your Steam sign-in and retry.")
                    : AppLocale.tr("读取已订阅作品失败，请检查网络连接后重试。",
                            "Failed to load subscriptions. Check your connection and retry.");
        }
        if (creatorId() != null) {
            return signInProblem
                    ? AppLocale.tr("读取作者作品失败，请检查 Steam 登录状态后重试。",
                            "Failed to load creator items. Check your Steam sign-in and retry.")
                    : AppLocale.tr("读取作者作品失败，请检查 Steam 网络后重试。",
                            "Failed to load creator items. Check your connection to Steam and retry.");
        }
        return signInProblem
                ? AppLocale.tr("加载创意工坊失败，请检查 Steam 登录状态后重试。",
                        "Failed to load Workshop. Check your Steam sign-in and retry.")
                : AppLocale.tr("加载创意工坊失败，请检查 Steam 网络后重试。",
                        "Failed to load Workshop. Check your connection to Steam and retry.");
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
                if (!tiles.isEmpty()) {
                    grid.setVisibility(View.VISIBLE);
                }
                updatePageControls();
                pageInfo.setText(getString(R.string.workshop_page_unavailable, targetPage, page));
                scheduleTilePreviews();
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
        int totalQuantity = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, total));
        pageInfo.setText(subscribedPage && !queryText.isEmpty()
                ? getResources().getQuantityString(
                        R.plurals.subscribed_page_matches,
                        visibleItems.size(),
                        page,
                        visibleItems.size(),
                        total)
                : getResources().getQuantityString(
                        R.plurals.workshop_page, totalQuantity, page, total));
        if (subscribedPage && !queryText.isEmpty() && visibleItems.isEmpty()) {
            pageInfo.setText(getResources().getQuantityString(
                    R.plurals.subscribed_page_empty, totalQuantity, total));
        }
        if (!subscribedPage && creatorId() == null && total > (long) availablePages * SteamCore.WORKSHOP_PAGE_SIZE) {
            pageInfo.setText(getResources().getQuantityString(
                    R.plurals.workshop_page_capped, totalQuantity, page, total, availablePages));
        }
        showGrid(visibleItems);
        if (!subscribedPage && creatorId() == null && SteamCore.isPublicSteamId(queryText)) {
            pageInfo.setText(AppLocale.tr(
                    "这是 Steam ID 对应的作者，点击上方可查看作品。",
                    "This is the creator for this Steam ID. Tap above to view their wallpapers."));
            gridEmpty.setVisibility(View.GONE);
        }
        int token = request;
        int position = savedGridPosition;
        savedGridPosition = 0;
        OneShotPreDrawListener.add(scroll, () -> {
            if (token == request) {
                scroll.scrollTo(0, position);
            }
        });
    }

    private boolean shouldHidePagination() {
        if (waitingForSubscriptionLogin) {
            return true;
        }
        if (!subscribedPage && creatorId() == null && SteamCore.isPublicSteamId(submittedSearch)) {
            return true;
        }
        return loadErrorBlock != null && loadErrorBlock.getVisibility() == View.VISIBLE
                && (!hasLoadedPage || availablePages <= 1);
    }

    private void updatePageControls() {
        // Applying a new filter cancels the current request and starts a fresh search.
        if (query != null) {
            query.setEnabled(true);
        }
        pageInput.setEnabled(!loading);
        if (!loading) {
            pageInput.setError(null);
            pageInput.setText(getString(R.string.workshop_page_number, page));
        }
        pageControls.setPageRange(page, availablePages);
        pageControls.setAvailablePages(!loading && hasLoadedPage && page > 1, !loading && page < availablePages);
        pageControls.setVisibility(shouldHidePagination() ? View.GONE : View.VISIBLE);
    }

    private void submitPage() {
        int target;
        try { target = Integer.parseInt(pageInput.getText().trim()); }
        catch (NumberFormatException error) {
            pageInput.setError(AppLocale.tr("请输入有效页码", "Enter a valid page number"));
            return;
        }
        if (target < 1 || target > availablePages) {
            pageInput.setError(AppLocale.tr("页码超出范围", "Page number out of range"));
            return;
        }
        pageInput.clearInputFocus();
        loadPage(target);
    }

    private void failed(int token, int targetPage, String message, boolean signInProblem) {
        runOnUiThread(() -> {
            if (isDestroyed() || token != request) {
                return;
            }
            loading = false;
            failedPage = Math.max(1, targetPage);
            pageInfo.setVisibility(View.GONE);
            grid.setVisibility(View.GONE);
            gridEmpty.setVisibility(View.GONE);
            clearInspectorSelection();
            loadErrorText.setText(message);
            loadErrorSignIn.setVisibility(signInProblem ? View.VISIBLE : View.GONE);
            loadErrorBlock.setVisibility(View.VISIBLE);
            updatePageControls();
            updateTilePreviews();
        });
    }

    private String extractNumericId(String value) {
        try {
            if (value.matches("[0-9]{1,20}")) {
                SteamCore.parseId(value);
                return value;
            }
        } catch (IllegalArgumentException ignored) {
            // Input is not a valid 64-bit Steam workshop ID; treat as a search keyword.
        }
        return null;
    }

    private String extractUrlId(String value) {
        try {
            Uri uri = Uri.parse(value);
            if ("https".equalsIgnoreCase(uri.getScheme())
                    && "steamcommunity.com".equalsIgnoreCase(uri.getHost())) {
                String id = uri.getQueryParameter("id");
                SteamCore.parseId(id);
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // URL does not carry a valid workshop ID; fall back to normal keyword search.
        }
        return null;
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("gridScroll", scroll.getScrollY());
        state.putInt("page", page);
        state.putInt("availablePages", availablePages);
        state.putString("selectedInspectorId", selectedInspectorId);
        if (creatorId() != null || search == null) {
            return;
        }
        state.putString("search", search.getText());
        state.putString("submittedSearch", submittedSearch);
        state.putBoolean("searchVisible", searchRow.getVisibility() == View.VISIBLE);
        state.putIntArray("types", appliedTypes);
        state.putIntArray("ratings", appliedRatings);
        state.putIntArray("categories", appliedCategories);
        state.putInt("sort", appliedSort);
    }
}
