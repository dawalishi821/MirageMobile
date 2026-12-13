package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import cn.mirage.scene.WallpaperBakeState;
import cn.mirage.steam.WorkshopItem;

import java.util.function.Consumer;

abstract class SimpleScreen extends AppCompatActivity {
    private static final int REQUEST_POST_NOTIFICATIONS = 31;

    static final class ConstrainedLinearLayout extends LinearLayout {
        private int maxWidthPx;

        ConstrainedLinearLayout(Context context) {
            super(context);
        }

        void setMaxWidthPx(int maxWidthPx) {
            int clean = Math.max(0, maxWidthPx);
            if (this.maxWidthPx != clean) {
                this.maxWidthPx = clean;
                requestLayout();
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (maxWidthPx > 0) {
                int mode = MeasureSpec.getMode(widthMeasureSpec);
                int size = MeasureSpec.getSize(widthMeasureSpec);
                if (size > maxWidthPx && (mode == MeasureSpec.EXACTLY || mode == MeasureSpec.AT_MOST)) {
                    widthMeasureSpec = MeasureSpec.makeMeasureSpec(maxWidthPx, mode);
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    LinearLayout body;
    ScrollView scroll;
    private ConstrainedLinearLayout constrainedBody;
    private LinearLayout root;
    private LinearLayout contentHost;
    private LinearLayout workspaceRow;
    private MirageViewMotion.SlidingPaneContainer leftSidebarHost;
    private MirageViewMotion.SpringDriver leftSidebarSpring;
    private MirageViewMotion.SlidingPaneContainer rightInspectorHost;
    private MirageViewMotion.SpringDriver rightInspectorSpring;
    private boolean filterPanelOpen;
    private boolean searchPanelOpen;
    private boolean rightInspectorOpen;
    private boolean batchActionBarOpen;
    private int lastBatchPeerSpace = Integer.MIN_VALUE;
    private int lastFloatingPeerSpace = Integer.MIN_VALUE;
    private int pendingTabTransitionDir;
    private LinearLayout footer;
    private FrameLayout scrollViewport;
    private View customViewportContent;
    private View[] customBottomPaddingTargets;
    private MiuixHeader toolbar;
    private MiuixNavigation navigationView;
    private MiuixNavigationRail navigationRail;
    private boolean usesTopCapsuleTabs;
    private BottomNavigation.Tab topCapsuleSelectedTab;
    private MiuixConnectionBanner connectionBanner;
    private boolean inlineConnectionBanner;
    private MiuixPeerTransferBar peerTransferBar;
    private View floatingControlsView;
    private View batchActionBarView;
    private final Runnable deferredFloatingSpaceUpdate = this::updateFloatingControlsSpace;
    private boolean hidFloatingForBatch;
    private boolean imeVisible;
    private SteamAccessView steamAccess;
    private DirectWorkshop directWorkshop;
    private boolean lastDirectMode;
    private final SharedPreferences.OnSharedPreferenceChangeListener modeChanged =
            (prefs, key) -> refreshDownloadMode();
    private View filterPanel;
    private View searchPanel;
    private Consumer<SceneExportOptions> pendingExportDialogCallback;
    private MiuixDialog trackedDialog;
    private final OnBackPressedCallback backCallback = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            if (onCustomBackPressed()) {
                updateBackCallbackEnabled();
            } else if (isFilterPanelOpen()) {
                hideFilters();
            } else if (isSearchPanelOpen()) {
                hideSearchPanel();
            } else if (isRightInspectorVisible()) {
                onRequestCloseRightInspector();
            } else if (navigationTab() != null) {
                moveTaskToBack(true);
            } else {
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
                updateBackCallbackEnabled();
            }
        }
    };

    protected final boolean isTrackedDialogShowing() {
        return trackedDialog != null && trackedDialog.isShowing();
    }

    protected final void showTrackedDialog(MiuixDialog dialog) {
        if (trackedDialog != null && trackedDialog.isShowing()) {
            trackedDialog.dismiss();
        }
        trackedDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (trackedDialog == d) {
                trackedDialog = null;
            }
        });
        dialog.show();
    }

    protected final void dismissTrackedDialog() {
        if (trackedDialog != null) {
            trackedDialog.dismiss();
            trackedDialog = null;
        }
    }

    protected final String formatSize(long bytes) {
        return Formatter.formatFileSize(this, bytes);
    }

    void setPendingExportDialogCallback(@Nullable Consumer<SceneExportOptions> callback) {
        pendingExportDialogCallback = callback;
    }

    @Nullable
    Consumer<SceneExportOptions> takePendingExportDialogCallback() {
        Consumer<SceneExportOptions> cb = pendingExportDialogCallback;
        pendingExportDialogCallback = null;
        return cb;
    }

    void updateBackCallbackEnabled() {
        boolean needIntercept = navigationTab() != null
                || hasCustomBackHandler()
                || isFilterPanelOpen()
                || isSearchPanelOpen()
                || isRightInspectorVisible();
        backCallback.setEnabled(needIntercept);
    }

    /** Subclasses override to close & clear an open tablet right inspector on Back/Escape. */
    void onRequestCloseRightInspector() {
        setRightInspectorVisible(false);
    }

    /** Subclasses override to intercept Back/Escape (e.g., exiting multi-select mode). */
    boolean hasCustomBackHandler() { return false; }

    /** Return {@code true} if the subclass handled Back/Escape. */
    boolean onCustomBackPressed() { return false; }
    private PairingService pairingService;
    private boolean bound;
    private boolean bakeScreenStarted;
    private int bakeStateGen;
    private boolean bakeReceiverRegistered;
    private final BroadcastReceiver bakeStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (bakeScreenStarted && observesBakeState()) {
                refreshBakeState();
            }
        }
    };
    private final Runnable refreshWorkshopJob = this::renderWorkshopJob;
    private final SharedPreferences.OnSharedPreferenceChangeListener taskChanged = (prefs, key) -> {
        if (WorkshopTasks.isTaskPreference(key)) {
            root.removeCallbacks(refreshWorkshopJob);
            root.post(refreshWorkshopJob);
        }
    };
    private final Runnable pairingChanged = this::renderConnection;
    private final Runnable peerTransferChanged = this::renderPeerTransferBar;
    private final ServiceConnection pairingConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            pairingService = ((PairingService.LocalBinder) binder).service();
            pairingService.observe(pairingChanged);
            renderConnection();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            detachPairingObserver();
            renderConnection();
        }
    };

    private void detachPairingObserver() {
        if (pairingService != null) {
            pairingService.removeObserver(pairingChanged);
        }
        pairingService = null;
    }

    private void renderConnection() {
        if (connectionBanner != null || inlineConnectionBanner) {
            PeerSyncService peerSvc = PeerSyncService.activeInstance();
            final String statusText;
            final boolean isConnected;
            if (peerSvc != null && peerSvc.isRunning()) {
                statusText = peerSvc.bannerStatus();
                isConnected = peerSvc.hasOnlineTrustedPeer();
            } else if (PairingService.isActiveService() && pairingService != null) {
                statusText = pairingService.status();
                isConnected = pairingService.hasConnectedDevice();
            } else {
                statusText = AppLocale.tr("未连接", "Disconnected");
                isConnected = false;
            }
            if (connectionBanner != null) {
                connectionBanner.render(statusText, isConnected);
            } else if (inlineConnectionBanner && toolbar != null) {
                toolbar.renderConnection(
                        statusText,
                        isConnected,
                        navigationTab() == null ? null : this::openConnectionMode);
            }
        }
        renderPeerTransferBar();
        onPairingChanged(pairingService);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        pendingTabTransitionDir = consumeTabTransitionDirection(getIntent());
        AppLocale.syncFromContext(this);
        directWorkshop = new DirectWorkshop(this);
        lastDirectMode = directMode();
        applyEdgeToEdge();
        var insetsController = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        insetsController.setAppearanceLightStatusBars(false);
        insetsController.setAppearanceLightNavigationBars(getResources().getBoolean(R.bool.mirage_light_navigation));
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.mirage_bar));
        BottomNavigation.Tab tab = navigationTab();
        if (tab != null && Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0);
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);
        }
        toolbar = new MiuixHeader(
                this,
                tab != null,
                () -> getOnBackPressedDispatcher().onBackPressed(),
                this::openSettings);
        setHeaderBack(tab == null);
        root.addView(toolbar, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        BottomNavigation.Tab selectedTab = bottomTab();
        boolean expandedWindow = WindowLayout.usesTopCapsuleTabs(this);
        boolean secondaryTabChrome = WindowLayout.usesSecondaryTabChrome(this);
        usesTopCapsuleTabs = tab != null && expandedWindow;
        topCapsuleSelectedTab = usesTopCapsuleTabs ? tab : null;
        boolean useRail = selectedTab != null && secondaryTabChrome && WindowLayout.usesNavigationRail(this);
        inlineConnectionBanner = showsConnectionBanner() && WindowLayout.usesCompactHeaderBanner(this);
        if (showsConnectionBanner() && !inlineConnectionBanner) {
            connectionBanner = new MiuixConnectionBanner(this, tab == null ? null : this::openConnectionMode);
            root.addView(connectionBanner, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        }
        if (useRail) {
            LinearLayout contentRow = new LinearLayout(this);
            contentRow.setOrientation(LinearLayout.HORIZONTAL);
            contentRow.setBackgroundColor(getColor(R.color.mirage_page));
            navigationRail = new MiuixNavigationRail(this, selectedTab.ordinal(),
                    index -> BottomNavigation.navigate(this, BottomNavigation.Tab.values()[index], selectedTab));
            contentRow.addView(navigationRail, new LinearLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT));
            contentHost = new LinearLayout(this);
            contentHost.setOrientation(LinearLayout.VERTICAL);
            contentRow.addView(contentHost, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1));
            root.addView(contentRow, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        } else {
            contentHost = root;
        }
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(getColor(R.color.mirage_page));
        constrainedBody = new ConstrainedLinearLayout(this);
        body = constrainedBody;
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(2), dp(2), dp(2), dp(8));
        body.setClipChildren(false);
        body.setClipToPadding(false);
        FrameLayout.LayoutParams bodyLp = new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        bodyLp.gravity = Gravity.CENTER_HORIZONTAL;
        scroll.addView(body, bodyLp);
        scrollViewport = new FrameLayout(this);
        scrollViewport.setBackgroundColor(getColor(R.color.mirage_page));
        scrollViewport.addView(scroll, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        workspaceRow = new LinearLayout(this);
        workspaceRow.setOrientation(LinearLayout.HORIZONTAL);
        workspaceRow.setBackgroundColor(getColor(R.color.mirage_page));
        workspaceRow.setClipChildren(true);
        workspaceRow.addView(scrollViewport, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1f));
        contentHost.addView(workspaceRow, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        if (tab != null) {
            steamAccess = new SteamAccessView(this, showsSteamWelcome());
            addAboveContent(steamAccess.status);
            if (steamAccess.welcome != null) {
                // An inline first row, not an overlay: it must never cover filters, results, or the first tiles.
                body.addView(steamAccess.welcome, 0, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            }
        }
        if (showsPeerTransferBar()) {
            peerTransferBar = new MiuixPeerTransferBar(
                    this,
                    this::canOpenTransferScreen,
                    this::openTransferScreen,
                    this::handlePeerTransferBarClose);
            peerTransferBar.setOnHidden(this::updateFloatingControlsSpace);
            peerTransferBar.setVisibility(View.GONE);
            peerTransferBar.setElevation(dp(8));
            scrollViewport.addView(
                    peerTransferBar,
                    new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));
            peerTransferBar.addOnLayoutChangeListener(
                    (view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                        if ((bottom - top) != (oldBottom - oldTop)) {
                            scheduleFloatingControlsSpaceUpdate();
                        }
                    });
        }
        navigationView = (!useRail && secondaryTabChrome && selectedTab != null)
                ? new MiuixNavigation(this, selectedTab.ordinal(),
                        index -> BottomNavigation.navigate(this, BottomNavigation.Tab.values()[index], selectedTab))
                : null;
        footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setBackgroundColor(getColor(
                (useRail || !secondaryTabChrome) ? R.color.mirage_page : R.color.mirage_surface));
        if (navigationView != null) {
            footer.addView(navigationView, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        }
        updateNavigationVisibility();
        root.setFocusableInTouchMode(true);
        contentHost.addView(footer, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        setContentView(root);
        getOnBackPressedDispatcher().addCallback(this, backCallback);
        backCallback.setEnabled(tab != null);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            int keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            boolean keyboardOpen = keyboard > bars.bottom;
            root.setPadding(bars.left, bars.top, bars.right, 0);
            footer.setPadding(0, 0, 0, Math.max(bars.bottom, keyboard));
            if (navigationRail != null) {
                navigationRail.setBottomInsetPx(bars.bottom);
            }
            if (imeVisible != keyboardOpen) {
                imeVisible = keyboardOpen;
                renderPeerTransferBar();
            }
            updateNavigationVisibility();
            return insets;
        });
    }

    @SuppressWarnings("deprecation")
    private void applyEdgeToEdge() {
        // Apply the same edge-to-edge layout on API 29–34 as Android 15 enforces.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarContrastEnforced(false);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        pendingTabTransitionDir = consumeTabTransitionDirection(intent);
    }

    private static int consumeTabTransitionDirection(@Nullable Intent intent) {
        if (intent == null || !intent.hasExtra(BottomNavigation.EXTRA_TAB_TRANSITION_DIR)) {
            return 0;
        }
        int dir = intent.getIntExtra(BottomNavigation.EXTRA_TAB_TRANSITION_DIR, 0);
        intent.removeExtra(BottomNavigation.EXTRA_TAB_TRANSITION_DIR);
        return dir;
    }

    void showSearchPanel() {
        showSearchPanel(true);
    }

    void showSearchPanel(boolean animate) {
        if (searchPanel == null) {
            return;
        }
        searchPanelOpen = true;
        updateBackCallbackEnabled();
        if (animate) {
            MirageViewMotion.animateVerticalPanel(searchPanel, true, null);
        } else {
            searchPanel.setVisibility(View.VISIBLE);
            searchPanel.setAlpha(1f);
        }
    }

    boolean isSearchPanelOpen() {
        return searchPanel != null && searchPanelOpen;
    }

    void hideSearchPanel() {
        hideSearchPanel(true);
    }

    void hideSearchPanel(boolean animate) {
        if (searchPanel == null || (!searchPanelOpen && searchPanel.getVisibility() != View.VISIBLE)) {
            searchPanelOpen = false;
            updateBackCallbackEnabled();
            return;
        }
        searchPanelOpen = false;
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) {
            imm.hideSoftInputFromWindow(searchPanel.getWindowToken(), 0);
        }
        searchPanel.clearFocus();
        if (animate) {
            MirageViewMotion.animateVerticalPanel(searchPanel, false, null);
        } else {
            searchPanel.setVisibility(View.GONE);
            searchPanel.setAlpha(1f);
        }
        updateBackCallbackEnabled();
    }

    @Nullable BottomNavigation.Tab navigationTab() { return BottomNavigation.Tab.WORKSHOP; }
    @Nullable BottomNavigation.Tab bottomTab() { return navigationTab(); }
    boolean showsSteamWelcome() { return navigationTab() != null; }
    boolean showsConnectionBanner() { return true; }
    boolean showsPeerTransferBar() { return true; }
    boolean observesPairing() { return showsConnectionBanner(); }
    void onPairingChanged(PairingService service) {}
    void onSteamStatusChanged() {}
    void onDownloadModeChanged() {}
    boolean directMode() { return directWorkshop.modeEnabled(); }
    boolean directWorkshopActivated() { return DirectWorkshop.available() && directWorkshop.activated(); }
    boolean requireSteamMode() {
        if (!directMode()) {
            return true;
        }
        toast(cn.mirage.steam.SteamCore.accountRequiredMessage());
        return false;
    }
    private void refreshDownloadMode() {
        boolean direct = directMode();
        if (lastDirectMode == direct) {
            return;
        }
        lastDirectMode = direct;
        SteamRuntime.get(this).downloadModeChanged(this);
        if (steamAccess != null) {
            steamAccess.modeChanged();
        }
        onDownloadModeChanged();
    }
    void onWorkshopJobChanged(WorkshopTasks.Job job) {}
    boolean observesWorkshopJob() { return false; }
    void onBakeStateChanged(WallpaperBakeState state) {}
    boolean observesBakeState() { return false; }

    void refreshBakeState() {
        if (!observesBakeState() || isDestroyed()) {
            return;
        }
        final int token = ++bakeStateGen;
        final Context appCtx = getApplicationContext();
        final java.lang.ref.WeakReference<SimpleScreen> selfRef = new java.lang.ref.WeakReference<>(this);
        MirageExecutors.executeQuietly(SteamRuntime.get(appCtx).disk, () -> {
            WallpaperBakeState state = WallpaperBakeState.load(appCtx);
            SimpleScreen target = selfRef.get();
            if (target == null || target.isDestroyed()) {
                return;
            }
            target.runOnUiThread(() -> {
                SimpleScreen current = selfRef.get();
                if (current == null || !current.bakeScreenStarted || current.isDestroyed()
                        || token != current.bakeStateGen) {
                    return;
                }
                current.onBakeStateChanged(state);
            });
        });
    }

    void openBakeTask() {
        startActivity(new Intent(this, DownloadProgressActivity.class)
                .putExtra(DownloadProgressActivity.EXTRA_FOCUS_BAKE, true));
    }

    void openTransferQueue() {
        startActivity(new Intent(this, DownloadProgressActivity.class)
                .putExtra(DownloadProgressActivity.EXTRA_FOCUS_TRANSFER, true));
    }

    private void renderWorkshopJob() {
        onWorkshopJobChanged(WorkshopTasks.read(this));
    }

    void openSteamLogin() {
        if (!WorkshopConsent.isEnabled(this)) {
            return;
        }
        startActivity(new Intent(this, SteamLoginActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }
    void openSettings() { startActivity(new Intent(this, MainActivity.class)); }
    void openOfficialTransfer() {
        startActivity(new Intent(this, OfficialTransferActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }
    void openConnectionMode() {
        startActivity(new Intent(this, ConnectionModeActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }
    void openPeerSync() {
        startActivity(new Intent(this, PeerSyncActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }
    void openDirectWorkshop() {
        if (!WorkshopConsent.isEnabled(this)) {
            return;
        }
        startActivity(new Intent(this, DirectWorkshopActivity.class));
    }

    private void updateNavigationVisibility() {
        boolean enabled = WorkshopConsent.isEnabled(this);
        if (navigationView != null) {
            navigationView.setVisibility(!imeVisible && enabled ? View.VISIBLE : View.GONE);
        }
        if (navigationRail != null) {
            navigationRail.setVisibility(enabled ? View.VISIBLE : View.GONE);
        }
        if (usesTopCapsuleTabs && toolbar != null) {
            if (enabled && topCapsuleSelectedTab != null) {
                BottomNavigation.Tab selected = topCapsuleSelectedTab;
                toolbar.setTopTabs(
                        selected.ordinal(),
                        index -> BottomNavigation.navigate(this, BottomNavigation.Tab.values()[index], selected));
            } else {
                toolbar.setTopTabs(null, null);
            }
        }
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (onCustomBackPressed()) {
                updateBackCallbackEnabled();
                return true;
            }
            if (isFilterPanelOpen()) {
                hideFilters();
                return true;
            }
            if (isSearchPanelOpen()) {
                hideSearchPanel();
                return true;
            }
            if (isRightInspectorVisible()) {
                onRequestCloseRightInspector();
                return true;
            }
        }
        return super.onKeyUp(keyCode, event);
    }

    void refreshWorkshopAccess() {
        updateNavigationVisibility();
        if (steamAccess != null) {
            if (WorkshopConsent.isEnabled(this)) {
                steamAccess.start();
            } else {
                steamAccess.stop();
                steamAccess.status.setVisibility(View.GONE);
            }
        }
    }
    void startWorkshopJob(WorkshopTasks.Job job) {
        try {
            if (!WorkshopTasks.enqueue(this, job)) {
                toast(job.bakeTask
                        ? AppLocale.tr("该壁纸已在烘焙队列中", "This wallpaper is already in the bake queue")
                        : job.localConversion
                                ? AppLocale.tr("该壁纸已在转换队列中", "A conversion task is already queued for this wallpaper")
                                : AppLocale.tr("该壁纸已在下载队列中", "A download task is already queued for this wallpaper"));
                return;
            }
            WorkshopTasks.Job current = WorkshopTasks.read(this, job.queue());
            if (WorkshopService.running(job.queue())
                    || (current != null && current.blocksQueue() && current.matchesMode(directMode()))) {
                toast(job.bakeTask
                        ? AppLocale.tr("已加入烘焙队列", "Added to bake queue")
                        : job.localConversion
                                ? AppLocale.tr("已加入转换队列", "Added to conversion queue")
                                : AppLocale.tr("已加入下载队列", "Added to download queue"));
            } else {
                startWorkshopQueue(job.queue());
            }
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法启动任务，请在任务队列中重试", "Unable to start task; retry from the task queue"));
        }
    }
    void startWorkshopQueue(WorkshopTasks.Queue queue) {
        if (WorkshopService.running(queue) || !WorkshopTasks.hasStartableQueued(this, queue)) {
            return;
        }
        try {
            notifications();
            startForegroundService(new Intent(this, WorkshopService.class).setAction(WorkshopService.DOWNLOAD));
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法启动任务，请稍后重试", "Unable to start task; please try again later"));
        }
    }
    void resumeWorkshopJob(WorkshopTasks.Job job) {
        startSelectedWorkshopJob(job, WorkshopService.RESUME);
    }
    void retryWorkshopJob(WorkshopTasks.Job job) {
        if (!canStartWorkshopJob(job)) {
            return;
        }
        try {
            if (WorkshopTasks.retryFailed(this, job.queue(), job.progressKey())) {
                startWorkshopQueue(job.queue());
            }
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法重试任务，请稍后再试", "Unable to retry task; please try again later"));
        }
    }
    void startQueuedWorkshopJob(WorkshopTasks.Job job) {
        startSelectedWorkshopJob(job, WorkshopService.START_QUEUED);
    }
    private void startSelectedWorkshopJob(WorkshopTasks.Job job, String action) {
        if (!canStartWorkshopJob(job)) {
            return;
        }
        if (WorkshopService.RESUME.equals(action) && WorkshopService.running(job.queue())) {
            return;
        }
        try {
            notifications();
            startForegroundService(WorkshopService.command(this, action, job));
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法启动任务，请重试", "Unable to start task; please retry"));
        }
    }
    void startWorkshopDownload(@Nullable WorkshopItem target) {
        if (target == null) {
            return;
        }
        WorkshopTasks.Job job = new WorkshopTasks.Job();
        job.id = target.id;
        job.title = target.title;
        job.preview = target.preview;
        job.rating = target.rating;
        job.downloadOnly = true;
        job.directDownload = directMode();
        if (!canStartWorkshopJob(job)) {
            return;
        }
        AuthorSection.rememberDownload(this, job.id);
        startWorkshopJob(job);
    }

    private boolean canStartWorkshopJob(WorkshopTasks.Job job) {
        if (job.localConversion || job.bakeTask) {
            return true;
        }
        if (!WorkshopConsent.isEnabled(this)) {
            toast(AppLocale.tr(
                    "创意工坊功能已禁用，请先在设置中启用",
                    "Steam Workshop is disabled; enable it in Settings first"));
            return false;
        }
        if (job.directDownload) {
            if (directWorkshop.enabled()) {
                return true;
            }
            toast(DirectWorkshop.available()
                    ? AppLocale.tr("请先开启免登录下载", "Enable sign-in-free downloads first")
                    : DirectWorkshop.unconfiguredMessage());
            openDirectWorkshop();
            return false;
        }
        if (!requireSteamMode()) {
            return false;
        }
        var steam = SteamRuntime.get(this);
        if (steam.authenticating) {
            toast(AppLocale.tr("正在连接 Steam，请稍后继续", "Connecting to Steam; please try again shortly"));
            return false;
        }
        if (steam.core.loggedIn() || steam.hasSavedLogin()) {
            return true;
        }
        toast(cn.mirage.steam.SteamCore.accountRequiredMessage());
        openSteamLogin();
        return false;
    }
    void openWorkshopTask(WorkshopTasks.Job task) {
        Intent intent = new Intent(this, DownloadProgressActivity.class);
        if (task != null) {
            intent.putExtra("instance", task.progressKey());
        }
        startActivity(intent);
    }
    void openExternalUrl(String url, String unavailableMessage) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException error) {
            toast(unavailableMessage);
        }
    }
    void openSteamPage(String id) {
        openExternalUrl(
                "https://steamcommunity.com/sharedfiles/filedetails/?id=" + id,
                AppLocale.tr("手机上没有可打开 Steam 页面的应用", "No app available to open Steam pages"));
    }
    void header(String page) { toolbar.setTitle(page); }
    void setHeaderBack(boolean visible) { toolbar.setShowBack(visible); }
    void addAboveContent(View content) {
        contentHost.addView(
                content,
                contentHost.indexOfChild(workspaceRow),
                new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
    }

    @Nullable
    View setLeftWorkspaceSidebar(@Nullable View sidebar, int widthDp) {
        if (leftSidebarSpring != null) {
            leftSidebarSpring.cancel();
            leftSidebarSpring = null;
        }
        if (leftSidebarHost != null) {
            workspaceRow.removeView(leftSidebarHost);
            leftSidebarHost = null;
        }
        if (sidebar == null) {
            notifyWorkspaceSidebarsChanged();
            return null;
        }
        int sidebarPx = dp(widthDp);
        int dividerPx = dp(1);
        int fullWidthPx = sidebarPx + dividerPx;
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.HORIZONTAL);
        inner.setBackgroundColor(getColor(R.color.mirage_surface));
        inner.addView(sidebar, new LinearLayout.LayoutParams(sidebarPx, MATCH_PARENT));
        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.mirage_divider));
        inner.addView(divider, new LinearLayout.LayoutParams(dividerPx, MATCH_PARENT));

        leftSidebarHost = new MirageViewMotion.SlidingPaneContainer(
                this, MirageViewMotion.SlidingPaneContainer.Edge.START, fullWidthPx);
        leftSidebarHost.addView(inner, new ViewGroup.LayoutParams(fullWidthPx, MATCH_PARENT));
        leftSidebarHost.setVisibility(View.GONE);
        workspaceRow.addView(leftSidebarHost, 0, new LinearLayout.LayoutParams(0, MATCH_PARENT));
        leftSidebarSpring = new MirageViewMotion.SpringDriver(0f, 0.5f, 3f, width -> {
            if (leftSidebarHost != null) {
                leftSidebarHost.setAnimatedWidthPx(Math.round(width));
                notifyWorkspaceSidebarsChanged();
            }
        });
        return leftSidebarHost;
    }

    void setRightWorkspaceInspector(@Nullable View inspector, int widthDp) {
        if (rightInspectorSpring != null) {
            rightInspectorSpring.cancel();
            rightInspectorSpring = null;
        }
        if (rightInspectorHost != null) {
            workspaceRow.removeView(rightInspectorHost);
            rightInspectorHost = null;
        }
        rightInspectorOpen = false;
        if (inspector == null) {
            notifyWorkspaceSidebarsChanged();
            return;
        }
        int inspectorPx = dp(widthDp);
        int dividerPx = dp(1);
        int fullWidthPx = inspectorPx + dividerPx;
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.HORIZONTAL);
        inner.setBackgroundColor(getColor(R.color.mirage_surface));
        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.mirage_divider));
        inner.addView(divider, new LinearLayout.LayoutParams(dividerPx, MATCH_PARENT));
        inner.addView(inspector, new LinearLayout.LayoutParams(inspectorPx, MATCH_PARENT));

        rightInspectorHost = new MirageViewMotion.SlidingPaneContainer(
                this, MirageViewMotion.SlidingPaneContainer.Edge.END, fullWidthPx);
        rightInspectorHost.addView(inner, new ViewGroup.LayoutParams(fullWidthPx, MATCH_PARENT));
        rightInspectorHost.setVisibility(View.GONE);
        workspaceRow.addView(rightInspectorHost, new LinearLayout.LayoutParams(0, MATCH_PARENT));
        rightInspectorSpring = new MirageViewMotion.SpringDriver(0f, 0.5f, 3f, width -> {
            if (rightInspectorHost != null) {
                rightInspectorHost.setAnimatedWidthPx(Math.round(width));
                notifyWorkspaceSidebarsChanged();
            }
        });
        updateBackCallbackEnabled();
    }

    void setRightInspectorVisible(boolean visible) {
        setRightInspectorVisible(visible, true);
    }

    void setRightInspectorVisible(boolean visible, boolean animate) {
        if (rightInspectorHost == null || rightInspectorSpring == null) {
            rightInspectorOpen = false;
            updateBackCallbackEnabled();
            return;
        }
        rightInspectorOpen = visible;
        updateBackCallbackEnabled();
        boolean reduce = !animate || MirageViewMotion.isReduceMotion(this);
        if (visible) {
            if (rightInspectorHost.getVisibility() != View.VISIBLE) {
                rightInspectorHost.setVisibility(View.VISIBLE);
            }
            rightInspectorSpring.animateTo(
                    rightInspectorHost.fullWidthPx(),
                    MirageViewMotion.SILKY_DAMPING,
                    MirageViewMotion.SILKY_STIFFNESS,
                    reduce,
                    this::notifyWorkspaceSidebarsChanged);
        } else {
            rightInspectorSpring.animateTo(
                    0f,
                    MirageViewMotion.SILKY_DAMPING,
                    400f,
                    reduce,
                    () -> {
                        if (!rightInspectorOpen && rightInspectorHost != null) {
                            rightInspectorHost.setVisibility(View.GONE);
                        }
                        notifyWorkspaceSidebarsChanged();
                    });
        }
    }

    boolean isRightInspectorVisible() {
        return rightInspectorHost != null && rightInspectorOpen;
    }

    int currentWorkspaceSidebarsWidthPx() {
        int leftW = leftSidebarHost != null && leftSidebarHost.getVisibility() == View.VISIBLE
                ? leftSidebarHost.currentWidthPx() : 0;
        int rightW = rightInspectorHost != null && rightInspectorHost.getVisibility() == View.VISIBLE
                ? rightInspectorHost.currentWidthPx() : 0;
        return leftW + rightW;
    }

    boolean isWorkspaceSidebarAnimating() {
        return (leftSidebarSpring != null && leftSidebarSpring.isRunning())
                || (rightInspectorSpring != null && rightInspectorSpring.isRunning());
    }

    private void notifyWorkspaceSidebarsChanged() {
        onWorkspaceSidebarsWidthChanged(currentWorkspaceSidebarsWidthPx(), isWorkspaceSidebarAnimating());
    }

    /** Called every frame while left/right tablet sidebars slide and once more when settled. */
    void onWorkspaceSidebarsWidthChanged(int totalSidebarWidthPx, boolean animating) {}

    void setBodyMaxWidthDp(int maxWidthDp) {
        if (constrainedBody != null) {
            constrainedBody.setMaxWidthPx(maxWidthDp > 0 ? dp(maxWidthDp) : 0);
        }
    }

    /** Replaces the default scroll view inside scrollViewport while keeping floating overlays above it. */
    void setCustomViewportContent(@Nullable View content, @Nullable View... bottomPaddingTargets) {
        if (customViewportContent != null) {
            scrollViewport.removeView(customViewportContent);
            customViewportContent = null;
        }
        customBottomPaddingTargets = (bottomPaddingTargets != null && bottomPaddingTargets.length > 0)
                ? bottomPaddingTargets
                : null;
        if (content == null) {
            scroll.setVisibility(View.VISIBLE);
        } else {
            scroll.setVisibility(View.GONE);
            customViewportContent = content;
            scrollViewport.addView(content, 0, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        }
        updateFloatingControlsSpace();
    }
    void setHeaderSearch(Runnable action) {
        toolbar.setSearch(action == null ? null : () -> {
            hideFilters();
            action.run();
        });
    }
    void setHeaderFilter(Runnable action) {
        toolbar.setFilter(action == null ? null : () -> {
            hideSearchPanel();
            action.run();
        });
    }
    void setHeaderRefresh(Runnable action) { toolbar.setRefresh(action); }
    void searchPanel(View view) {
        searchPanel = view;
        searchPanelOpen = view != null && view.getVisibility() == View.VISIBLE;
        updateBackCallbackEnabled();
    }

    void filterPanel(View view) {
        filterPanel = view;
        filterPanelOpen = false;
        if (filterPanel != null) {
            filterPanel.setVisibility(View.GONE);
        }
        if (filterPanel == leftSidebarHost && leftSidebarSpring != null) {
            leftSidebarSpring.snapTo(0f);
        }
        updateBackCallbackEnabled();
    }

    boolean isFilterPanelOpen() {
        return filterPanel != null && filterPanelOpen;
    }

    void toggleFilters() {
        if (filterPanel == null) {
            return;
        }
        boolean open = !filterPanelOpen;
        setFilterPanelOpen(open, true);
        if (!open) {
            onFiltersHidden();
        }
    }

    private void setFilterPanelOpen(boolean open, boolean animate) {
        if (filterPanel == null) {
            return;
        }
        filterPanelOpen = open;
        updateBackCallbackEnabled();
        if (filterPanel == leftSidebarHost && leftSidebarHost != null && leftSidebarSpring != null) {
            boolean reduce = !animate || MirageViewMotion.isReduceMotion(this);
            if (open) {
                if (leftSidebarHost.getVisibility() != View.VISIBLE) {
                    leftSidebarHost.setVisibility(View.VISIBLE);
                }
                leftSidebarSpring.animateTo(
                        leftSidebarHost.fullWidthPx(),
                        MirageViewMotion.SILKY_DAMPING,
                        MirageViewMotion.SILKY_STIFFNESS,
                        reduce,
                        this::notifyWorkspaceSidebarsChanged);
            } else {
                leftSidebarSpring.animateTo(
                        0f,
                        MirageViewMotion.SILKY_DAMPING,
                        400f,
                        reduce,
                        () -> {
                            if (!filterPanelOpen && leftSidebarHost != null) {
                                leftSidebarHost.setVisibility(View.GONE);
                            }
                            notifyWorkspaceSidebarsChanged();
                        });
            }
        } else {
            if (animate) {
                MirageViewMotion.animateVerticalPanel(filterPanel, open, null);
            } else {
                filterPanel.setVisibility(open ? View.VISIBLE : View.GONE);
                filterPanel.setAlpha(1f);
            }
        }
    }

    /** Called whenever the filter panel closes without the caller applying it (back, header toggle, search). */
    void onFiltersHidden() {}

    void hideFilters() {
        if (filterPanel != null && filterPanelOpen) {
            setFilterPanelOpen(false, true);
            onFiltersHidden();
        }
    }
    void addFloatingControls(View controls) {
        addFloatingControls(controls, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));
    }

    void addFloatingControls(View controls, FrameLayout.LayoutParams placement) {
        floatingControlsView = controls;
        scrollViewport.addView(controls, placement);
        if (peerTransferBar != null) {
            peerTransferBar.bringToFront();
        }
        controls.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if ((bottom - top) != (oldBottom - oldTop)) {
                scheduleFloatingControlsSpaceUpdate();
            }
        });
    }

    boolean ensureWorkshopDownloadAuthorized() {
        WorkshopTasks.Job probe = new WorkshopTasks.Job();
        probe.downloadOnly = true;
        probe.directDownload = directMode();
        return canStartWorkshopJob(probe);
    }

    void addBatchActionBar(View bar) {
        batchActionBarView = bar;
        bar.setVisibility(View.GONE);
        bar.setElevation(dp(8));
        scrollViewport.addView(
                bar,
                new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));
        if (peerTransferBar != null) {
            peerTransferBar.bringToFront();
        }
        bar.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if ((bottom - top) != (oldBottom - oldTop)) {
                scheduleFloatingControlsSpaceUpdate();
            }
        });
    }

    void setBatchActionBarVisible(boolean visible) {
        batchActionBarOpen = visible;
        int peerSpace = floatingBottomSpace(peerTransferBar);
        if (batchActionBarView != null) {
            lastBatchPeerSpace = peerSpace;
            if (visible) {
                batchActionBarView.bringToFront();
                if (peerTransferBar != null) {
                    peerTransferBar.bringToFront();
                }
            }
            MirageViewMotion.animateFloatingBarVisibility(
                    batchActionBarView, visible, -peerSpace, this::updateFloatingControlsSpace);
        }
        if (visible) {
            if (floatingControlsView != null && floatingControlsView.getVisibility() == View.VISIBLE) {
                hidFloatingForBatch = true;
                floatingControlsView.setVisibility(View.GONE);
            }
        } else if (hidFloatingForBatch) {
            hidFloatingForBatch = false;
            if (floatingControlsView != null) {
                floatingControlsView.setVisibility(View.VISIBLE);
                floatingControlsView.setAlpha(0f);
                floatingControlsView.animate()
                        .alpha(1f)
                        .setDuration(MirageViewMotion.isReduceMotion(this) ? 0L : 170L)
                        .setInterpolator(MirageViewMotion.SILKY_EASE)
                        .start();
            }
        }
        updateFloatingControlsSpace();
    }

    private void scheduleFloatingControlsSpaceUpdate() {
        if (scrollViewport == null) {
            return;
        }
        if (scrollViewport.isInLayout()) {
            scrollViewport.removeCallbacks(deferredFloatingSpaceUpdate);
            scrollViewport.post(deferredFloatingSpaceUpdate);
        } else {
            updateFloatingControlsSpace();
        }
    }

    private void updateFloatingControlsSpace() {
        if (isDestroyed()) {
            return;
        }
        // Stack instead of overlap: batch bar or pagination/FAB sit directly above the peer transfer card.
        int peerSpace = floatingBottomSpace(peerTransferBar);
        boolean batchActive = batchActionBarView != null && batchActionBarOpen;
        View activeBottomOverlay = batchActive ? batchActionBarView : floatingControlsView;
        if (activeBottomOverlay != null && activeBottomOverlay.getVisibility() == View.VISIBLE) {
            int lastSpace = batchActive ? lastBatchPeerSpace : lastFloatingPeerSpace;
            if (lastSpace != peerSpace) {
                if (batchActive) {
                    lastBatchPeerSpace = peerSpace;
                } else {
                    lastFloatingPeerSpace = peerSpace;
                }
                float targetY = -peerSpace;
                if (lastSpace == Integer.MIN_VALUE) {
                    activeBottomOverlay.setTranslationY(targetY);
                } else {
                    MirageViewMotion.springTranslation(
                            activeBottomOverlay,
                            0f,
                            targetY,
                            MirageViewMotion.SNAPPY_DAMPING,
                            MirageViewMotion.SNAPPY_STIFFNESS,
                            null);
                }
            }
        }
        int bottom = peerSpace + floatingBottomSpace(activeBottomOverlay);
        boolean visible = bottom > 0;
        // Keep the last card reachable while allowing cards to scroll behind the controls.
        View[] targets = customBottomPaddingTargets != null
                ? customBottomPaddingTargets
                : new View[]{scroll};
        for (View padTarget : targets) {
            if (padTarget == null) {
                continue;
            }
            if (padTarget instanceof ViewGroup vg) {
                vg.setClipToPadding(!visible);
            }
            if (padTarget.getPaddingBottom() != bottom) {
                padTarget.setPadding(
                        padTarget.getPaddingLeft(), padTarget.getPaddingTop(), padTarget.getPaddingRight(), bottom);
            }
        }
    }

    private static int floatingBottomSpace(View controls) {
        if (controls == null || controls.getVisibility() != View.VISIBLE) {
            return 0;
        }
        var params = controls.getLayoutParams();
        int margin = params instanceof FrameLayout.LayoutParams flp ? flp.bottomMargin : 0;
        return controls.getHeight() + margin;
    }

    private boolean canOpenTransferScreen(PeerTransferBarState state) {
        return state != null && !(this instanceof DownloadProgressActivity);
    }

    private void openTransferScreen(PeerTransferBarState state) {
        if (state == null) {
            return;
        }
        openTransferQueue();
    }

    private PeerTransferBarState currentTransferBarState() {
        PeerSyncService peerSvc = PeerSyncService.activeInstance();
        PeerSyncService.TransferSnapshot snap = peerSvc == null ? null : peerSvc.transferSnapshot();
        int peerQueued = peerSvc == null ? 0 : peerSvc.queuedTransferCount();
        PeerTransferBarState peerState = PeerTransferBarState.from(
                snap, PeerSyncService.dismissedTransferId(), peerQueued);

        PairingService pairSvc = pairingService;
        PeerTransferBarState officialState = null;
        if (pairSvc != null) {
            cn.mirage.mobilehelper.protocol.Outbox.Job job = pairSvc.job();
            String targetName = job != null && job.target != null ? pairSvc.targets().get(job.target) : null;
            officialState = PeerTransferBarState.fromOfficialJob(
                    job, targetName, pairSvc.sessionTransferId(), PairingService.dismissedTransferKey(),
                    pairSvc.queuedTransferCount());
        }

        if (peerState != null && peerState.isActive()) {
            return peerState;
        }
        if (officialState != null && officialState.isActive()) {
            return officialState;
        }
        if (peerState != null) {
            return peerState;
        }
        return officialState;
    }

    private void renderPeerTransferBar() {
        if (peerTransferBar == null || isDestroyed()) {
            return;
        }
        if (imeVisible) {
            peerTransferBar.render(null);
            updateFloatingControlsSpace();
            return;
        }
        peerTransferBar.render(currentTransferBarState());
        updateFloatingControlsSpace();
    }

    private void handlePeerTransferBarClose(PeerTransferBarState state) {
        if (isDestroyed() || state == null) {
            return;
        }
        if (!state.isActive()) {
            dismissTransferState(state);
            renderPeerTransferBar();
            return;
        }
        String title = state.title.isEmpty() ? AppLocale.tr("壁纸", "Wallpaper") : state.title;
        String dialogTitle = state.incoming
                ? AppLocale.tr("正在接收壁纸", "Receiving Wallpaper")
                : AppLocale.tr("正在传输壁纸", "Wallpaper Transfer in Progress");
        String message;
        if (state.incoming) {
            message = state.peerName.isEmpty()
                    ? AppLocale.trf(
                            "正在接收“%s”。隐藏进度条后接收会在后台继续。",
                            "Receiving \"%s\". Hiding the bar keeps receiving in the background.",
                            title)
                    : AppLocale.trf(
                            "正在接收来自“%1$s”的“%2$s”。隐藏进度条后接收会在后台继续。",
                            "Receiving \"%2$s\" from \"%1$s\". Hiding the bar keeps receiving in the background.",
                            state.peerName,
                            title);
        } else {
            message = state.peerName.isEmpty()
                    ? AppLocale.trf(
                            "正在传输“%s”。隐藏进度条后传输会在后台继续。",
                            "Sending \"%s\". Hiding the bar keeps the transfer running in the background.",
                            title)
                    : AppLocale.trf(
                            "正在将“%s”传输至“%s”。隐藏进度条后传输会在后台继续。",
                            "Sending \"%s\" to \"%s\". Hiding the bar keeps the transfer running in the background.",
                            title,
                            state.peerName);
        }
        String queueNotice = state.queuedCount > 0
                ? AppLocale.trf("\n队列中还有 %d 项等待传输。", "\n%d more transfer(s) waiting in queue.", state.queuedCount)
                : "";
        String cancelLabel = state.queuedCount > 0
                ? AppLocale.tr("取消当前", "Cancel Current")
                : state.incoming
                        ? AppLocale.tr("取消接收", "Cancel Receive")
                        : AppLocale.tr("取消传输", "Cancel Transfer");
        MiuixDialog dialog = new MiuixDialog(this)
                .title(dialogTitle)
                .message(message + queueNotice)
                .positive(AppLocale.tr("隐藏进度条", "Hide Bar"), () -> {
                    dismissTransferState(state);
                    renderPeerTransferBar();
                })
                .negativeDestructive(cancelLabel, () -> {
                    if (state.queuedCount == 0) {
                        dismissTransferState(state);
                    }
                    cancelTransferState(state);
                    renderPeerTransferBar();
                });
        if (state.queuedCount > 0) {
            dialog.neutral(AppLocale.tr("全部取消", "Cancel All"), () -> {
                dismissTransferState(state);
                cancelAllTransferState(state);
                renderPeerTransferBar();
            });
        }
        dialog.show();
    }

    private void cancelAllTransferState(PeerTransferBarState state) {
        switch (state.channel) {
            case PEER_SYNC -> {
                PeerSyncService active = PeerSyncService.activeInstance();
                if (active != null) {
                    active.cancelAllTransfers();
                }
            }
            case OFFICIAL_MPKG -> {
                PairingService active = pairingService;
                if (active != null) {
                    active.cancelAllTransfers();
                }
            }
        }
    }

    private void dismissTransferState(PeerTransferBarState state) {
        switch (state.channel) {
            case PEER_SYNC -> PeerSyncService.dismissTransferBar(state.transferId);
            case OFFICIAL_MPKG -> PairingService.dismissTransferBar(state.transferId);
        }
    }

    private void cancelTransferState(PeerTransferBarState state) {
        switch (state.channel) {
            case PEER_SYNC -> {
                PeerSyncService active = PeerSyncService.activeInstance();
                if (active != null) {
                    active.cancelTransfer();
                }
            }
            case OFFICIAL_MPKG -> {
                PairingService active = pairingService;
                if (active != null) {
                    active.cancelTransfer();
                }
            }
        }
    }

    @Override protected void onStart() {
        super.onStart();
        bakeScreenStarted = true;
        directWorkshop.preferences().registerOnSharedPreferenceChangeListener(modeChanged);
        refreshDownloadMode();
        if (observesWorkshopJob()) {
            WorkshopTasks.taskPreferences(this).registerOnSharedPreferenceChangeListener(taskChanged);
            renderWorkshopJob();
        }
        if (observesBakeState()) {
            if (!bakeReceiverRegistered) {
                ContextCompat.registerReceiver(
                        this,
                        bakeStateReceiver,
                        new IntentFilter(WallpaperBakeState.ACTION_BAKE_STATE_CHANGED),
                        ContextCompat.RECEIVER_NOT_EXPORTED);
                bakeReceiverRegistered = true;
            }
            refreshBakeState();
        }
        if (observesPairing()) {
            PeerSyncService.observeGlobal(pairingChanged);
            renderConnection();
            bound = bindService(new Intent(this, PairingService.class), pairingConnection, BIND_AUTO_CREATE);
        }
        if (showsPeerTransferBar()) {
            PeerSyncService.observeGlobal(peerTransferChanged);
            renderPeerTransferBar();
        }
        refreshWorkshopAccess();
    }
    @Override protected void onResume() {
        super.onResume();
        if (pendingTabTransitionDir != 0) {
            int dir = pendingTabTransitionDir;
            pendingTabTransitionDir = 0;
            MirageViewMotion.animateTabEntrance(scrollViewport, dir);
        }
        if (observesBakeState()) {
            refreshBakeState();
        }
        AppUpdater.get(this).resumePendingInstallIfPermitted(this);
        if (navigationTab() != null) {
            AppUpdater.get(this).maybeAutoCheck(this);
            if (BatteryOptimizationGuide.maybeShowOnLaunch(this) == null
                    && MagicOsBlurGuide.maybeShowOnLaunch(this) == null) {
                OriginOsBlurGuide.maybeShowOnLaunch(this);
            }
        }
    }
    @Override protected void onStop() {
        bakeScreenStarted = false;
        directWorkshop.preferences().unregisterOnSharedPreferenceChangeListener(modeChanged);
        if (steamAccess != null) {
            steamAccess.stop();
        }
        if (observesWorkshopJob()) {
            WorkshopTasks.taskPreferences(this).unregisterOnSharedPreferenceChangeListener(taskChanged);
            root.removeCallbacks(refreshWorkshopJob);
        }
        if (bakeReceiverRegistered) {
            bakeReceiverRegistered = false;
            try { unregisterReceiver(bakeStateReceiver); }
            catch (IllegalArgumentException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        PeerSyncService.removeGlobalObserver(pairingChanged);
        PeerSyncService.removeGlobalObserver(peerTransferChanged);
        detachPairingObserver();
        if (bound) {
            unbindService(pairingConnection);
        }
        bound = false;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (leftSidebarSpring != null) {
            leftSidebarSpring.cancel();
        }
        if (rightInspectorSpring != null) {
            rightInspectorSpring.cancel();
        }
        if (scrollViewport != null) {
            scrollViewport.removeCallbacks(deferredFloatingSpaceUpdate);
        }
        MirageViewMotion.cancelViewSprings(workspaceRow);
        MirageViewMotion.cancelViewSprings(scrollViewport);
        MirageViewMotion.cancelViewSprings(batchActionBarView);
        MirageViewMotion.cancelViewSprings(floatingControlsView);
        MirageViewMotion.cancelViewSprings(filterPanel);
        MirageViewMotion.cancelViewSprings(searchPanel);
        bakeStateGen++;
        pendingExportDialogCallback = null;
        dismissTrackedDialog();
        super.onDestroy();
    }

    TextView text(LinearLayout parent, String value, float size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(getColor(R.color.mirage_text));
        view.setPadding(dp(10), dp(6), dp(10), dp(6));
        view.setLineSpacing(dp(2), 1);
        parent.addView(view, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        return view;
    }
    MiuixButton button(LinearLayout parent, String value, View.OnClickListener action) {
        MiuixButton view = new MiuixButton(this, value, action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.setMargins(dp(4), dp(4), dp(4), dp(2));
        parent.addView(view, params);
        return view;
    }

    void styleSettingsPage() {
        scroll.setBackgroundColor(getColor(R.color.mirage_settings));
        setBodyMaxWidthDp(WindowLayout.SETTINGS_MAX_WIDTH_DP);
        body.setPadding(
                dp(MirageSpace.PAGE_MARGIN),
                dp(MirageSpace.S),
                dp(MirageSpace.PAGE_MARGIN),
                dp(MirageSpace.XL));
    }

    LinearLayout settingsCard() {
        return styleSettingsCard(panel(body));
    }

    private LinearLayout styleSettingsCard(LinearLayout card) {
        card.setPadding(dp(10), dp(MirageSpace.S), dp(10), dp(MirageSpace.S));
        card.setBackground(ripple(getColor(R.color.mirage_surface), 0, MirageSpace.RADIUS_CARD, 0));
        ((LinearLayout.LayoutParams) card.getLayoutParams()).bottomMargin = dp(MirageSpace.S);
        return card;
    }

    /**
     * A grouped card with its section header above it, outside the card, as both Miuix and the HIG
     * grouped-list style do. Pass null for an untitled group. Hiding the card hides its header too.
     */
    LinearLayout settingsGroup(@Nullable String title) {
        final TextView header = title == null || title.isEmpty() ? null : sectionHeader(title);
        LinearLayout group = new LinearLayout(this) {
            @Override public void setVisibility(int visibility) {
                super.setVisibility(visibility);
                if (header != null) {
                    header.setVisibility(visibility);
                }
            }
        };
        return styleSettingsCard(addPanel(body, group));
    }

    private TextView sectionHeader(String title) {
        TextView label = text(body, title, MirageType.FOOTNOTE);
        label.setTextColor(getColor(R.color.mirage_muted));
        label.setTypeface(null, Typeface.BOLD);
        label.setPadding(dp(MirageSpace.L), dp(MirageSpace.M), dp(MirageSpace.L), dp(MirageSpace.XS));
        label.setAccessibilityHeading(true);
        return label;
    }

    static final String QQ_GROUP_ID = "2160040437";

    MiuixSettingRow settingsRow(LinearLayout parent, String title, Runnable open) {
        MiuixSettingRow row = new MiuixSettingRow(this, title, open);
        parent.addView(row, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        return row;
    }

    MiuixSettingRow addQqGroupRow(LinearLayout parent) {
        MiuixSettingRow row = settingsRow(parent, AppLocale.tr("QQ 交流群", "QQ Group"), () ->
                copyToClipboard(
                        AppLocale.tr("QQ 交流群", "QQ Group"),
                        QQ_GROUP_ID,
                        AppLocale.tr("已复制 QQ 交流群号：" + QQ_GROUP_ID, "QQ group ID copied: " + QQ_GROUP_ID)));
        row.setSummary(AppLocale.tr(
                "群号：" + QQ_GROUP_ID,
                "Group ID: " + QQ_GROUP_ID));
        row.setRightText(AppLocale.tr("复制", "Copy"));
        return row;
    }

    void copyToClipboard(String label, CharSequence value, String copiedMessage) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            toast(AppLocale.tr("系统剪贴板不可用", "Clipboard unavailable"));
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value));
        toast(copiedMessage);
    }

    View settingsDivider(LinearLayout parent) {
        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.mirage_divider));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, dp(1));
        params.setMargins(dp(12), dp(4), dp(12), dp(4));
        parent.addView(divider, params);
        return divider;
    }

    LinearLayout detailCard(LinearLayout parent) {
        LinearLayout card = panel(parent);
        card.setBackground(ripple(getColor(R.color.mirage_panel), 0, 20, 0));
        var params = (LinearLayout.LayoutParams) card.getLayoutParams();
        params.setMargins(dp(8), dp(4), dp(8), dp(4));
        return card;
    }

    void stylePrimary(MiuixButton button) { button.setPrimary(true); }

    android.graphics.drawable.Drawable ripple(int fill, int border, int radius, int pressed) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        if (border != 0) {
            background.setStroke(dp(1), border);
        }
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(pressed), background, null);
    }
    MiuixInput input(LinearLayout parent, String hint, int type) {
        MiuixInput view = new MiuixInput(this, hint, type);
        parent.addView(view, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        return view;
    }

    void notifications() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_POST_NOTIFICATIONS);
        }
    }

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    int dp(int value) { return dp(this, value); }

    static void setTextIfChanged(TextView view, CharSequence value) {
        if (!TextUtils.equals(view.getText(), value)) {
            view.setText(value);
        }
    }

    LinearLayout panel(LinearLayout parent) {
        return addPanel(parent, new LinearLayout(this));
    }

    private LinearLayout addPanel(LinearLayout parent, LinearLayout panel) {
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(6), dp(6), dp(6), dp(8));
        panel.setBackgroundColor(getColor(R.color.mirage_surface));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.topMargin = dp(4);
        parent.addView(panel, params);
        return panel;
    }

    FrameLayout wallpaperTile(String title) {
        return WallpaperTileViews.createTile(this, title);
    }

    static void setWallpaperTileTitle(FrameLayout tile, String title) {
        WallpaperTileViews.setTileTitle(tile, title);
    }
    WallpaperPreview wallpaperPreview(LinearLayout parent, ImageView image) {
        var frame = new WallpaperPreview(this, image);
        var params = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        params.gravity = Gravity.CENTER_HORIZONTAL;
        frame.setBackgroundColor(Color.TRANSPARENT);
        parent.addView(frame, params);
        return frame;
    }
    void toast(String value) { Toast.makeText(this, value, Toast.LENGTH_LONG).show(); }
}
