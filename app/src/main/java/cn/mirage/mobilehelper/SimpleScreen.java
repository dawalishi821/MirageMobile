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
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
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

class SimpleScreen extends AppCompatActivity {
    LinearLayout body;
    ScrollView scroll;
    private LinearLayout root, footer;
    private FrameLayout scrollViewport;
    private MiuixHeader toolbar;
    private MiuixNavigation navigationBar;
    private MiuixConnectionBanner connectionBanner;
    private TransferBar transferBar;
    private SteamAccessView steamAccess;
    private DirectWorkshop directWorkshop;
    private boolean lastDirectMode;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener modeChanged = (prefs, key) -> refreshDownloadMode();
    private View filterPanel, searchPanel;
    private Object pendingDialogCallback;
    private final OnBackPressedCallback backCallback = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() {
            if (filterPanel != null && filterPanel.getVisibility() == View.VISIBLE) hideFilters();
            else if (searchPanel != null && searchPanel.getVisibility() == View.VISIBLE) hideSearchPanel();
            else if (navigationTab() != null) moveTaskToBack(true);
            else {
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
                updateBackCallbackEnabled();
            }
        }
    };

    void setPendingDialogCallback(Object callback) {
        pendingDialogCallback = callback;
    }

    Object takePendingDialogCallback() {
        Object cb = pendingDialogCallback;
        pendingDialogCallback = null;
        return cb;
    }

    void updateBackCallbackEnabled() {
        boolean needIntercept = navigationTab() != null
                || (filterPanel != null && filterPanel.getVisibility() == View.VISIBLE)
                || (searchPanel != null && searchPanel.getVisibility() == View.VISIBLE);
        backCallback.setEnabled(needIntercept);
    }
    private PairingService pairingService;
    private boolean bound;
    private boolean bakeScreenStarted;
    private int bakeStateGen;
    private boolean bakeReceiverRegistered;
    private final BroadcastReceiver bakeStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (bakeScreenStarted && observesBakeState()) refreshBakeState();
        }
    };
    private final Runnable refreshWorkshopJob = this::renderWorkshopJob;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener taskChanged = (prefs, key) -> {
        if (WorkshopTasks.isTaskPreference(key)) {
            root.removeCallbacks(refreshWorkshopJob);
            root.post(refreshWorkshopJob);
        }
    };
    private final Runnable pairingChanged = this::renderConnection;
    private final ServiceConnection pairingConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            pairingService = ((PairingService.LocalBinder) binder).service();
            pairingService.observe(pairingChanged);
            renderConnection();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            PeerSyncService.removeGlobalObserver(pairingChanged);
        detachPairingObserver();
            renderConnection();
        }
    };

    private void detachPairingObserver() {
        if (pairingService != null) pairingService.removeObserver(pairingChanged);
        pairingService = null;
    }

    private void renderConnection() {
        if (connectionBanner != null) {
            PeerSyncService peerSvc = PeerSyncService.activeInstance();
            if (peerSvc != null && peerSvc.isRunning()) {
                connectionBanner.render(peerSvc.bannerStatus(), peerSvc.hasOnlineTrustedPeer());
            } else if (PairingService.isActiveService() && pairingService != null) {
                connectionBanner.render(pairingService.status(), pairingService.hasConnectedDevice());
            } else {
                connectionBanner.render(AppLocale.tr("未连接", "Disconnected"), false);
            }
        }
        if (transferBar != null) transferBar.render(pairingService == null ? null : pairingService.job());
        onPairingChanged(pairingService);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        AppLocale.syncFromContext(this);
        directWorkshop = new DirectWorkshop(this);
        lastDirectMode = directMode();
        applyEdgeToEdge();
        var insetsController = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        insetsController.setAppearanceLightStatusBars(false);
        insetsController.setAppearanceLightNavigationBars(getResources().getBoolean(R.bool.mirage_light_navigation));
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.mirage_header));
        BottomNavigation.Tab tab = navigationTab();
        if (tab != null && Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0);
        }
        toolbar = new MiuixHeader(this, tab != null, () -> getOnBackPressedDispatcher().onBackPressed(), this::openSettings);
        setHeaderBack(tab == null);
        root.addView(toolbar, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        if (showsConnectionBanner()) {
            connectionBanner = new MiuixConnectionBanner(this, tab == null ? null : this::openConnectionMode);
            root.addView(connectionBanner, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        }
        scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.setBackgroundColor(getColor(R.color.mirage_page));
        body = new LinearLayout(this); body.setOrientation(LinearLayout.VERTICAL); body.setPadding(dp(2), dp(2), dp(2), dp(8));
        scroll.addView(body);
        scrollViewport = new FrameLayout(this);
        scrollViewport.addView(scroll, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        root.addView(scrollViewport, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        if (tab != null) {
            steamAccess = new SteamAccessView(this, showsSteamWelcome());
            addAboveContent(steamAccess.status);
            if (steamAccess.welcome != null) {
                scrollViewport.addView(steamAccess.welcome, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP));
            }
        }
        BottomNavigation.Tab selectedTab = bottomTab();
        MiuixNavigation navigation = selectedTab != null ? new MiuixNavigation(this, selectedTab.ordinal(),
                index -> BottomNavigation.navigate(this, BottomNavigation.Tab.values()[index], selectedTab)) : null;
        if (navigation != null) navigation.setDirectMode(lastDirectMode);
        footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setBackgroundColor(getColor(R.color.mirage_surface));
        LinearLayout footerControls = new LinearLayout(this);
        footerControls.setOrientation(LinearLayout.VERTICAL);
        footer.addView(footerControls, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        if (navigation != null) {
            navigationBar = navigation;
            transferBar = new TransferBar(this);
            footerControls.addView(transferBar, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            footer.addView(navigation, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        }
        root.setFocusableInTouchMode(true);
        root.addView(footer, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        setContentView(root);
        getOnBackPressedDispatcher().addCallback(this, backCallback);
        backCallback.setEnabled(tab != null);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            int keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            root.setPadding(bars.left, bars.top, bars.right, 0);
            footer.setPadding(0, 0, 0, Math.max(bars.bottom, keyboard));
            footerControls.setVisibility(keyboard > bars.bottom ? View.GONE : View.VISIBLE);
            if (navigation != null) navigation.setVisibility(keyboard > bars.bottom ? View.GONE : View.VISIBLE);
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

    private void hideSearchPanel() {
        if (searchPanel == null || searchPanel.getVisibility() != View.VISIBLE) return;
        android.view.inputmethod.InputMethodManager imm =
                getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(searchPanel.getWindowToken(), 0);
        searchPanel.clearFocus();
        searchPanel.setVisibility(View.GONE);
        updateBackCallbackEnabled();
    }

    @Nullable BottomNavigation.Tab navigationTab() { return BottomNavigation.Tab.WORKSHOP; }
    @Nullable BottomNavigation.Tab bottomTab() { return navigationTab(); }
    boolean showsSteamWelcome() { return navigationTab() != null; }
    boolean showsConnectionBanner() { return true; }
    boolean observesPairing() { return showsConnectionBanner(); }
    void onPairingChanged(PairingService service) {}
    void onSteamStatusChanged() {}
    void onDownloadModeChanged() {}
    boolean directMode() { return directWorkshop.modeEnabled(); }
    boolean directWorkshopActivated() { return DirectWorkshop.available() && directWorkshop.activated(); }
    boolean requireSteamMode() {
        if (!directMode()) return true;
        toast(cn.mirage.steam.SteamCore.accountRequiredMessage());
        return false;
    }
    private void refreshDownloadMode() {
        boolean direct = directMode();
        if (lastDirectMode == direct) return;
        lastDirectMode = direct;
        SteamRuntime.get(this).downloadModeChanged(this);
        if (navigationBar != null) navigationBar.setDirectMode(direct);
        if (steamAccess != null) steamAccess.modeChanged();
        onDownloadModeChanged();
    }
    void onWorkshopJobChanged(WorkshopTasks.Job job) {}
    boolean observesWorkshopJob() { return false; }
    void onBakeStateChanged(WallpaperBakeState state) {}
    boolean observesBakeState() { return false; }

    void refreshBakeState() {
        if (!observesBakeState() || isDestroyed()) return;
        final int token = ++bakeStateGen;
        final Context appCtx = getApplicationContext();
        final java.lang.ref.WeakReference<SimpleScreen> selfRef = new java.lang.ref.WeakReference<>(this);
        MirageExecutors.executeQuietly(SteamRuntime.get(appCtx).disk, () -> {
            WallpaperBakeState state = WallpaperBakeState.load(appCtx);
            SimpleScreen target = selfRef.get();
            if (target == null || target.isDestroyed()) return;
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

    private void renderWorkshopJob() {
        onWorkshopJobChanged(WorkshopTasks.read(this));
    }
    void openSteamLogin() {
        startActivity(new Intent(this, SteamLoginActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }
    void openSettings() { startActivity(new Intent(this, MainActivity.class)); }
    void openOfficialTransfer() {
        startActivity(new Intent(this, OfficialTransferActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }
    void openConnectionMode() {
        startActivity(new Intent(this, ConnectionModeActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }
    void openDirectWorkshop() { startActivity(new Intent(this, DirectWorkshopActivity.class)); }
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
            if (WorkshopService.running(job.queue()) || current != null && current.blocksQueue() && current.matchesMode(directMode())) {
                toast(job.bakeTask
                        ? AppLocale.tr("已加入烘焙队列", "Added to bake queue")
                        : job.localConversion
                                ? AppLocale.tr("已加入转换队列", "Added to conversion queue")
                                : AppLocale.tr("已加入下载队列", "Added to download queue"));
            } else startWorkshopQueue(job.queue());
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法启动任务，请在任务队列中重试", "Unable to start task; retry from the task queue"));
        }
    }
    void startWorkshopQueue(WorkshopTasks.Queue queue) {
        if (WorkshopService.running(queue) || !WorkshopTasks.hasStartableQueued(this, queue)) return;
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
        if (!canStartWorkshopJob(job)) return;
        try {
            if (WorkshopTasks.retryFailed(this, job.queue(), job.progressKey())) startWorkshopQueue(job.queue());
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法重试任务，请稍后再试", "Unable to retry task; please try again later"));
        }
    }
    void startQueuedWorkshopJob(WorkshopTasks.Job job) {
        startSelectedWorkshopJob(job, WorkshopService.START_QUEUED);
    }
    private void startSelectedWorkshopJob(WorkshopTasks.Job job, String action) {
        if (!canStartWorkshopJob(job)) return;
        if (WorkshopService.RESUME.equals(action) && WorkshopService.running(job.queue())) return;
        try {
            notifications();
            startForegroundService(WorkshopService.command(this, action, job));
        } catch (RuntimeException error) {
            toast(AppLocale.tr("无法启动任务，请重试", "Unable to start task; please retry"));
        }
    }
    private boolean canStartWorkshopJob(WorkshopTasks.Job job) {
        if (job.localConversion || job.bakeTask) return true;
        if (job.directDownload) {
            if (directWorkshop.enabled()) return true;
            toast(DirectWorkshop.available()
                    ? AppLocale.tr("请先开启免登录下载", "Enable sign-in-free downloads first")
                    : DirectWorkshop.unconfiguredMessage());
            openDirectWorkshop();
            return false;
        }
        if (!requireSteamMode()) return false;
        var steam = SteamRuntime.get(this);
        if (steam.authenticating) {
            toast(AppLocale.tr("正在连接 Steam，请稍后继续", "Connecting to Steam; please try again shortly"));
            return false;
        }
        if (steam.core.loggedIn() || steam.hasSavedLogin()) return true;
        toast(cn.mirage.steam.SteamCore.accountRequiredMessage());
        openSteamLogin();
        return false;
    }
    void openWorkshopTask(WorkshopTasks.Job task) {
        Intent intent = new Intent(this, DownloadProgressActivity.class);
        if (task != null) intent.putExtra("instance", task.progressKey());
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
        root.addView(content, root.indexOfChild(scrollViewport), new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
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
        updateBackCallbackEnabled();
    }

    void filterPanel(View view) {
        filterPanel = view;
        if (filterPanel != null) {
            filterPanel.setVisibility(View.GONE);
        }
        updateBackCallbackEnabled();
    }
    void toggleFilters() {
        if (filterPanel != null) {
            filterPanel.setVisibility(filterPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            updateBackCallbackEnabled();
        }
    }
    void hideFilters() {
        if (filterPanel != null) {
            filterPanel.setVisibility(View.GONE);
            updateBackCallbackEnabled();
        }
    }
    void addFloatingControls(View controls) {
        addFloatingControls(controls, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));
    }

    void addFloatingControls(View controls, FrameLayout.LayoutParams placement) {
        scrollViewport.addView(controls, placement);
        controls.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                reserveFloatingControlsSpace(view));
    }

    private void reserveFloatingControlsSpace(View controls) {
        boolean visible = controls.getVisibility() == View.VISIBLE;
        // Keep the last card reachable while allowing cards to scroll behind the controls.
        scroll.setClipToPadding(!visible);
        var placement = (FrameLayout.LayoutParams) controls.getLayoutParams();
        int bottom = visible ? controls.getHeight() + placement.bottomMargin : 0;
        if (scroll.getPaddingBottom() != bottom) {
            scroll.setPadding(scroll.getPaddingLeft(), scroll.getPaddingTop(), scroll.getPaddingRight(), bottom);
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
        if (steamAccess != null) steamAccess.start();
    }
    @Override protected void onResume() {
        super.onResume();
        if (observesBakeState()) refreshBakeState();
        AppUpdater.get(this).resumePendingInstallIfPermitted(this);
        if (navigationTab() != null) {
            AppUpdater.get(this).maybeAutoCheck(this);
        }
    }
    @Override protected void onStop() {
        bakeScreenStarted = false;
        directWorkshop.preferences().unregisterOnSharedPreferenceChangeListener(modeChanged);
        if (steamAccess != null) steamAccess.stop();
        if (observesWorkshopJob()) {
            WorkshopTasks.taskPreferences(this).unregisterOnSharedPreferenceChangeListener(taskChanged);
            root.removeCallbacks(refreshWorkshopJob);
        }
        if (bakeReceiverRegistered) {
            bakeReceiverRegistered = false;
            try { unregisterReceiver(bakeStateReceiver); }
            catch (IllegalArgumentException ignored) {}
        }
        PeerSyncService.removeGlobalObserver(pairingChanged);
        detachPairingObserver();
        if (bound) unbindService(pairingConnection);
        bound = false;
        super.onStop();
    }

    @Override protected void onDestroy() {
        bakeStateGen++;
        pendingDialogCallback = null;
        super.onDestroy();
    }

    TextView text(LinearLayout parent, String value, int size) {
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
        body.setPadding(dp(14), dp(10), dp(14), dp(20));
    }

    LinearLayout settingsCard() {
        LinearLayout card = panel(body);
        card.setPadding(dp(10), dp(8), dp(10), dp(8));
        card.setBackground(ripple(getColor(R.color.mirage_surface), 0, 20, 0));
        ((LinearLayout.LayoutParams) card.getLayoutParams()).bottomMargin = dp(8);
        return card;
    }

    LinearLayout settingsGroup(String title) {
        LinearLayout group = settingsCard();
        TextView label = text(group, title, 13);
        label.setTextColor(getColor(R.color.mirage_muted));
        label.setTypeface(null, android.graphics.Typeface.BOLD);
        return group;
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
        if (border != 0) background.setStroke(dp(1), border);
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(pressed), background, null);
    }
    MiuixInput input(LinearLayout parent, String hint, int type) {
        MiuixInput view = new MiuixInput(this, hint, type);
        parent.addView(view, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        return view;
    }

    void notifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 31);
    }

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    int dp(int value) { return dp(this, value); }

    static void setTextIfChanged(TextView view, CharSequence value) {
        if (!android.text.TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    LinearLayout panel(LinearLayout parent) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(6), dp(6), dp(6), dp(8));
        panel.setBackgroundColor(getColor(R.color.mirage_surface));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.topMargin = dp(4);
        parent.addView(panel, params);
        return panel;
    }

    FrameLayout wallpaperTile(String title) {
        FrameLayout tile = new FrameLayout(this);
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(R.color.mirage_placeholder));
        background.setCornerRadius(dp(14));
        tile.setBackground(background);
        tile.setClipToOutline(true);
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        tile.addView(image, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        GradientDrawable scrim = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.TRANSPARENT, 0xBB000000});
        View shade = new View(this);
        shade.setBackground(scrim);
        tile.addView(shade, new FrameLayout.LayoutParams(MATCH_PARENT, dp(76), Gravity.BOTTOM));
        TextView caption = new TextView(this);
        caption.setText(title);
        caption.setTextColor(Color.WHITE);
        caption.setTextSize(14);
        caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        caption.setMaxLines(3);
        caption.setGravity(Gravity.BOTTOM);
        caption.setPadding(dp(9), dp(20), dp(9), dp(9));
        tile.addView(caption, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        tile.setTag(image);
        tile.setTag(R.id.tag_tile_caption, caption);
        return tile;
    }
    static void setWallpaperTileTitle(FrameLayout tile, String title) {
        Object tagged = tile.getTag(R.id.tag_tile_caption);
        if (tagged instanceof TextView caption) {
            setTextIfChanged(caption, title);
        } else if (tile.getChildCount() >= 3 && tile.getChildAt(2) instanceof TextView caption) {
            setTextIfChanged(caption, title);
        }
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
