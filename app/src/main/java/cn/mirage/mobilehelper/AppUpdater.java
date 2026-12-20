package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.format.Formatter;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Checks MirageMobile updates from the static {@code update-feeds} branch on GitHub
 * (with automatic fallback to GitHub Releases API), downloads architecture-matched APKs,
 * verifies SHA-256 checksums, and hands verified packages to the Android system installer.
 */
public final class AppUpdater {
    static final String REPO = "dawalishi821/MirageMobile";
    static final String FEED_URL =
            "https://raw.githubusercontent.com/" + REPO + "/update-feeds/update.json";
    static final String RELEASES_API_URL =
            "https://api.github.com/repos/" + REPO + "/releases?per_page=15";
    static final String RELEASES_PAGE_URL =
            "https://github.com/" + REPO + "/releases";

    private static final String PREFS_NAME = "app-updater";
    private static final String KEY_AUTO_CHECK = "auto_check";
    private static final String KEY_RECEIVE_BETA = "receive_beta";
    private static final String KEY_LAST_CHECK_AT = "last_check_at";
    private static final String KEY_LAST_AUTO_CHECK_AT = "last_auto_check_at";
    private static final String KEY_IGNORED_KEY = "ignored_key";

    private static final long AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L;
    private static final long STALE_APK_MAX_AGE_MS = 3L * 24L * 60L * 60L * 1000L;
    private static final long MAX_DOWNLOAD_BYTES = 512L * 1024L * 1024L;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_METADATA_BYTES = 2 * 1024 * 1024;
    private static final int MAX_NOTES_CHARS = 6000;

    static final Pattern APK_NAME_PATTERN = Pattern.compile(
            "^Mirage-(\\d+)-([0-9a-fA-F]{7,40})-Android-(arm64-v8a|universal)\\.apk$");
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final Pattern SHA256_LINE_PATTERN = Pattern.compile("^([0-9a-fA-F]{64})\\s+\\*?(\\S+)$");
    private static final Pattern COMMIT_PATTERN = Pattern.compile("^[0-9a-fA-F]{7,40}$");
    private static final Set<String> ALLOWED_HOSTS = Set.of(
            "github.com",
            "api.github.com",
            "raw.githubusercontent.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com");

    public enum State {
        IDLE,
        CHECKING,
        UP_TO_DATE,
        NO_COMPATIBLE,
        AVAILABLE,
        DOWNLOADING,
        VERIFYING,
        READY_TO_INSTALL,
        FAILED
    }

    static final class Asset {
        final String abi;
        final String name;
        final String url;
        final long size;
        final String sha256;

        Asset(String abi, String name, String url, long size, String sha256) {
            this.abi = abi;
            this.name = name;
            this.url = url;
            this.size = Math.max(0L, size);
            this.sha256 = sha256 == null ? "" : sha256.toLowerCase(Locale.ROOT);
        }
    }

    static final class ReleaseEntry {
        final String tagName;
        final String title;
        final long versionCode;
        final String versionName;
        final String commit;
        final boolean prerelease;
        final String publishedAt;
        final String htmlUrl;
        final String notes;
        final String sha256SumsUrl;
        final Map<String, Asset> assets;

        ReleaseEntry(
                String tagName,
                String title,
                long versionCode,
                String versionName,
                String commit,
                boolean prerelease,
                String publishedAt,
                String htmlUrl,
                String notes,
                String sha256SumsUrl,
                Map<String, Asset> assets) {
            this.tagName = tagName == null ? "" : tagName;
            this.title = title == null ? "" : title;
            this.versionCode = versionCode;
            this.versionName = versionName == null ? "" : versionName;
            this.commit = commit == null ? "" : commit.toLowerCase(Locale.ROOT);
            this.prerelease = prerelease;
            this.publishedAt = publishedAt == null ? "" : publishedAt;
            this.htmlUrl = htmlUrl == null ? "" : htmlUrl;
            this.notes = notes == null ? "" : notes;
            this.sha256SumsUrl = sha256SumsUrl == null ? "" : sha256SumsUrl;
            this.assets = Collections.unmodifiableMap(new LinkedHashMap<>(assets));
        }

        String displayVersion() {
            String base = !versionName.isEmpty() ? versionName : tagName;
            if (base.isEmpty()) {
                base = "v" + versionCode;
            }
            return base + "(" + versionCode + ")";
        }

        String uniqueKey() {
            return versionCode + ":" + commit;
        }
    }

    static final class FeedData {
        final ReleaseEntry stable;
        final ReleaseEntry beta;

        FeedData(ReleaseEntry stable, ReleaseEntry beta) {
            this.stable = stable;
            this.beta = beta;
        }
    }

    private static volatile AppUpdater instance;

    public static AppUpdater get(Context context) {
        AppUpdater current = instance;
        if (current != null) {
            return current;
        }
        synchronized (AppUpdater.class) {
            if (instance == null) {
                instance = new AppUpdater(context.getApplicationContext());
            }
            return instance;
        }
    }

    private final Context appContext;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker =
            MirageExecutors.singleDaemonExecutor("mirage-app-updater");
    private final OkHttpClient http;
    private final CopyOnWriteArrayList<Runnable> observers = new CopyOnWriteArrayList<>();

    private volatile State state = State.IDLE;
    private volatile ReleaseEntry availableRelease;
    private volatile Asset availableAsset;
    private volatile File readyApkFile;
    private volatile File pendingInstallFile;
    private volatile long downloadedBytes;
    private volatile long totalBytes;
    private volatile int downloadPercent;
    private volatile String lastErrorMessage = "";
    private volatile long lastCheckTimestamp;
    private volatile boolean autoCheckedThisSession;
    private volatile Call activeDownloadCall;
    private volatile boolean downloadCanceled;

    private WeakReference<MiuixDialog> progressDialogRef;
    private WeakReference<TextView> progressLabelRef;
    private WeakReference<ProgressBar> progressBarRef;

    private AppUpdater(Context appContext) {
        this.appContext = appContext;
        this.prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.lastCheckTimestamp = prefs.getLong(KEY_LAST_CHECK_AT, 0L);
        this.http = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    public void observe(Runnable observer) {
        if (observer != null && !observers.contains(observer)) {
            observers.add(observer);
        }
    }

    public void removeObserver(Runnable observer) {
        if (observer != null) {
            observers.remove(observer);
        }
    }

    private void notifyObservers() {
        mainHandler.post(() -> {
            for (Runnable observer : observers) {
                observer.run();
            }
        });
    }

    public boolean isAutoCheckEnabled() {
        return prefs.getBoolean(KEY_AUTO_CHECK, true);
    }

    public void setAutoCheckEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_AUTO_CHECK, enabled).apply();
        if (state == State.IDLE) {
            notifyObservers();
        }
    }

    public boolean isReceiveBetaUpdates() {
        return prefs.getBoolean(KEY_RECEIVE_BETA, false);
    }

    public void setReceiveBetaUpdates(boolean enabled) {
        boolean prev = isReceiveBetaUpdates();
        prefs.edit().putBoolean(KEY_RECEIVE_BETA, enabled).apply();
        if (prev != enabled && !isBusy()) {
            availableRelease = null;
            availableAsset = null;
            readyApkFile = null;
            pendingInstallFile = null;
            lastErrorMessage = "";
            state = State.IDLE;
            autoCheckedThisSession = false;
            notifyObservers();
        }
    }

    public boolean isChecking() {
        return state == State.CHECKING;
    }

    public boolean isBusy() {
        State current = state;
        return current == State.CHECKING || current == State.DOWNLOADING || current == State.VERIFYING;
    }

    static boolean isBusyIfCreated() {
        AppUpdater current = instance;
        return current != null && current.isBusy();
    }

    public void onCacheCleared() {
        readyApkFile = null;
        if (state == State.READY_TO_INSTALL) {
            state = (availableRelease != null && availableAsset != null)
                    ? State.AVAILABLE
                    : State.IDLE;
            notifyObservers();
        }
    }

    public String badgeText(String fallbackVersion) {
        State current = state;
        if (current == State.AVAILABLE || current == State.READY_TO_INSTALL) {
            return AppLocale.tr("有更新", "Update");
        }
        if (current == State.DOWNLOADING) {
            return downloadPercent >= 0 ? (downloadPercent + "%") : AppLocale.tr("下载中", "Downloading");
        }
        if (current == State.CHECKING) {
            return AppLocale.tr("检查中", "Checking");
        }
        return fallbackVersion;
    }

    public String statusText() {
        ReleaseEntry rel = availableRelease;
        return switch (state) {
            case CHECKING -> AppLocale.tr("正在检查更新…", "Checking for updates…");
            case UP_TO_DATE -> lastCheckTimestamp > 0L
                    ? AppLocale.trf("已是最新版本 · %s", "Up to date · %s", formatTime(lastCheckTimestamp))
                    : AppLocale.tr("已是最新版本", "Up to date");
            case NO_COMPATIBLE -> AppLocale.tr("未找到适配当前设备的更新包", "No compatible update for this device");
            case AVAILABLE -> rel != null
                    ? AppLocale.trf("发现新版本 %s", "Update available: %s", rel.displayVersion())
                    : AppLocale.tr("发现新版本", "Update available");
            case DOWNLOADING -> {
                String ver = rel != null ? rel.displayVersion() : "";
                yield downloadPercent >= 0
                        ? AppLocale.trf("正在下载 %s（%d%%）…", "Downloading %s (%d%%)…", ver, downloadPercent)
                        : AppLocale.trf("正在下载 %s…", "Downloading %s…", ver);
            }
            case VERIFYING -> AppLocale.tr("正在校验安装包…", "Verifying package…");
            case READY_TO_INSTALL -> rel != null
                    ? AppLocale.trf("版本 %s 已就绪，点击安装", "Version %s ready to install", rel.displayVersion())
                    : AppLocale.tr("更新已就绪，点击安装", "Update ready to install");
            case FAILED -> lastErrorMessage != null && !lastErrorMessage.isEmpty()
                    ? lastErrorMessage
                    : AppLocale.tr("检查更新失败", "Update check failed");
            case IDLE -> {
                if (lastCheckTimestamp > 0L) {
                    yield AppLocale.trf("上次检查：%s", "Last checked: %s", formatTime(lastCheckTimestamp));
                }
                if (!isAutoCheckEnabled()) {
                    yield AppLocale.tr("自动检查更新已关闭", "Automatic update checks off");
                }
                yield AppLocale.tr("尚未检查更新", "Never checked");
            }
        };
    }

    public void cleanupStalePackagesAsync() {
        MirageExecutors.executeQuietly(worker, () -> {
            File dir = updatesDir();
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            long installedCode = installedVersionCode();
            long now = System.currentTimeMillis();
            File keepReady = readyApkFile;
            for (File f : files) {
                if (f.isDirectory()) {
                    continue;
                }
                String name = f.getName();
                if (name.endsWith(".tmp")) {
                    deleteQuietly(f);
                    continue;
                }
                if (keepReady != null && f.equals(keepReady)) {
                    continue;
                }
                long parsedCode = parseApkVersionCode(name);
                boolean obsolete = parsedCode > 0L && parsedCode <= installedCode;
                boolean expired = now - f.lastModified() > STALE_APK_MAX_AGE_MS;
                if (obsolete || expired) {
                    deleteQuietly(f);
                }
            }
        });
    }

    public void maybeAutoCheck(ComponentActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (!isAutoCheckEnabled() || autoCheckedThisSession || isBusy()) {
            return;
        }
        long now = System.currentTimeMillis();
        long lastAuto = prefs.getLong(KEY_LAST_AUTO_CHECK_AT, 0L);
        if (lastAuto > 0L && now - lastAuto < AUTO_CHECK_INTERVAL_MS) {
            autoCheckedThisSession = true;
            return;
        }
        autoCheckedThisSession = true;
        prefs.edit().putLong(KEY_LAST_AUTO_CHECK_AT, now).apply();
        startCheck(activity, false);
    }

    public void onUpdateRowClicked(ComponentActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        State current = state;
        if (current == State.CHECKING) {
            return;
        }
        if (current == State.DOWNLOADING || current == State.VERIFYING) {
            showDownloadProgressDialog(activity);
            return;
        }
        if (current == State.READY_TO_INSTALL && readyApkFile != null && readyApkFile.isFile()
                && availableRelease != null && availableAsset != null) {
            showUpdateDialog(activity, availableRelease, availableAsset, true);
            return;
        }
        startCheck(activity, true);
    }

    public void resumePendingInstallIfPermitted(ComponentActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        File pending = pendingInstallFile;
        if (pending == null || !pending.isFile()) {
            return;
        }
        if (activity.getPackageManager().canRequestPackageInstalls()) {
            pendingInstallFile = null;
            launchApkInstaller(activity, pending);
        }
    }

    private void startCheck(ComponentActivity activity, boolean manual) {
        final WeakReference<ComponentActivity> activityRef = new WeakReference<>(activity);
        final State previousState = state;
        final boolean receiveBeta = isReceiveBetaUpdates();
        if (manual || state == State.IDLE || state == State.UP_TO_DATE || state == State.FAILED) {
            state = State.CHECKING;
            lastErrorMessage = "";
            notifyObservers();
        }
        try {
            worker.execute(() -> {
                long installedCode = installedVersionCode();
                String installedCommit = BuildConfig.GIT_COMMIT_SHORT;
                String[] abis = Build.SUPPORTED_ABIS != null ? Build.SUPPORTED_ABIS : new String[0];
                try {
                    FeedData feed = fetchFeed();
                    long now = System.currentTimeMillis();
                    lastCheckTimestamp = now;
                    prefs.edit().putLong(KEY_LAST_CHECK_AT, now).apply();

                    ReleaseEntry target = selectTargetRelease(feed, receiveBeta, installedCode, installedCommit);
                    if (target == null) {
                        availableRelease = null;
                        availableAsset = null;
                        readyApkFile = null;
                        state = State.UP_TO_DATE;
                        notifyObservers();
                        if (manual) {
                            mainHandler.post(() -> showToast(activityRef.get(),
                                    AppLocale.tr("当前已是最新版本", "You're already on the latest version")));
                        }
                        return;
                    }

                    Asset asset = pickBestAsset(target, abis);
                    if (asset == null) {
                        availableRelease = target;
                        availableAsset = null;
                        readyApkFile = null;
                        state = State.NO_COMPATIBLE;
                        notifyObservers();
                        if (manual) {
                            mainHandler.post(() -> showToast(activityRef.get(),
                                    AppLocale.tr("未找到适配当前设备的安装包",
                                            "No compatible package for this device")));
                        }
                        return;
                    }

                    availableRelease = target;
                    availableAsset = asset;
                    File existing = verifiedCachedApk(asset);
                    if (existing != null) {
                        readyApkFile = existing;
                        state = State.READY_TO_INSTALL;
                    } else {
                        readyApkFile = null;
                        state = State.AVAILABLE;
                    }
                    notifyObservers();

                    String ignoredKey = prefs.getString(KEY_IGNORED_KEY, "");
                    if (!manual && target.uniqueKey().equals(ignoredKey)) {
                        return;
                    }
                    mainHandler.post(() -> {
                        ComponentActivity host = activityRef.get();
                        if (host != null && !host.isFinishing() && !host.isDestroyed()) {
                            showUpdateDialog(host, target, asset, manual);
                        }
                    });
                } catch (UpdateFetchException error) {
                    if (manual) {
                        lastErrorMessage = error.userMessage;
                        state = State.FAILED;
                        notifyObservers();
                        mainHandler.post(() -> showToast(activityRef.get(), error.userMessage));
                    } else {
                        state = previousState == State.CHECKING ? State.IDLE : previousState;
                        notifyObservers();
                    }
                } catch (Exception error) {
                    String msg = AppLocale.tr("检查更新失败，请稍后重试", "Failed to check for updates; please try again");
                    if (manual) {
                        lastErrorMessage = msg;
                        state = State.FAILED;
                        notifyObservers();
                        mainHandler.post(() -> showToast(activityRef.get(), msg));
                    } else {
                        state = previousState == State.CHECKING ? State.IDLE : previousState;
                        notifyObservers();
                    }
                }
            });
        } catch (RuntimeException ignored) {
            state = previousState;
            notifyObservers();
        }
    }

    private FeedData fetchFeed() throws UpdateFetchException {
        int feedHttpCode = -1;
        IOException feedIoError = null;
        try {
            Request req = new Request.Builder()
                    .url(FEED_URL)
                    .header("User-Agent", userAgent())
                    .header("Cache-Control", "no-cache")
                    .build();
            try (Response resp = executeTrustedWithRedirects(req, false)) {
                feedHttpCode = resp.code();
                if (resp.isSuccessful() && resp.body() != null
                        && isTrustedHttpsUrl(resp.request().url().toString())) {
                    String body = readBoundedUtf8(resp.body(), MAX_METADATA_BYTES);
                    return parseFeedJson(body);
                }
            }
        } catch (IOException error) {
            feedIoError = error;
        } catch (JSONException ignored) {
            // Fall through to GitHub Releases API fallback if static feed is malformed.
        }

        // Automatic fallback to GitHub Releases API when raw.githubusercontent.com is blocked/unreachable or 404.
        try {
            Request req = new Request.Builder()
                    .url(RELEASES_API_URL)
                    .header("User-Agent", userAgent())
                    .header("Accept", "application/vnd.github+json")
                    .header("Cache-Control", "no-cache")
                    .build();
            try (Response resp = executeTrustedWithRedirects(req, false)) {
                int apiCode = resp.code();
                if (resp.isSuccessful() && resp.body() != null
                        && isTrustedHttpsUrl(resp.request().url().toString())) {
                    return parseGitHubReleasesJson(readBoundedUtf8(resp.body(), MAX_METADATA_BYTES));
                }
                if (apiCode == 404 && feedHttpCode == 404) {
                    throw new UpdateFetchException(AppLocale.tr(
                            "无法访问更新源（仓库尚未公开或暂未发布）",
                            "Update feed unavailable (repository may be private or has no releases yet)"));
                }
                if (apiCode == 403 || apiCode == 429) {
                    throw new UpdateFetchException(AppLocale.tr(
                            "GitHub 访问频率受限，请稍后再试",
                            "GitHub rate limit reached; please try again later"));
                }
                throw new UpdateFetchException(AppLocale.trf(
                        "无法获取更新信息（HTTP %d）", "Unable to fetch update info (HTTP %d)", apiCode));
            }
        } catch (UpdateFetchException error) {
            throw error;
        } catch (IOException error) {
            throw new UpdateFetchException(AppLocale.tr(
                    "网络连接失败，无法连接 GitHub",
                    "Network error: unable to reach GitHub"), feedIoError != null ? feedIoError : error);
        } catch (JSONException error) {
            throw new UpdateFetchException(AppLocale.tr(
                    "更新数据格式解析失败",
                    "Failed to parse update metadata"), error);
        }
    }

    private void showUpdateDialog(
            ComponentActivity activity, ReleaseEntry release, Asset asset, boolean manual) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }

        boolean alreadyDownloaded = readyApkFile != null && readyApkFile.isFile()
                && readyApkFile.getName().equals(asset.name);

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = SimpleScreen.dp(activity, 4);
        content.setPadding(pad, 0, pad, pad);

        TextView meta = new TextView(activity);
        String sizePart = asset.size > 0L
                ? (" · " + Formatter.formatFileSize(activity, asset.size)) : "";
        String channelBadge = release.prerelease
                ? AppLocale.tr("测试版", "Beta")
                : AppLocale.tr("正式版", "Stable");
        meta.setText(AppLocale.trf(
                "%s · %s → %s\n安装包：%s%s",
                "%s · %s → %s\nPackage: %s%s",
                channelBadge,
                installedVersionDisplay(),
                release.displayVersion(),
                asset.abi,
                sizePart));
        meta.setTextSize(MirageType.FOOTNOTE);
        meta.setTextColor(activity.getColor(R.color.mirage_muted));
        meta.setPadding(SimpleScreen.dp(activity, 8), SimpleScreen.dp(activity, 4),
                SimpleScreen.dp(activity, 8), SimpleScreen.dp(activity, 8));
        content.addView(meta, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        TextView notesTitle = new TextView(activity);
        notesTitle.setText(AppLocale.tr("更新说明", "Release Notes"));
        notesTitle.setTextSize(MirageType.SUBHEAD);
        notesTitle.setTypeface(null, Typeface.BOLD);
        notesTitle.setTextColor(activity.getColor(R.color.mirage_text));
        notesTitle.setPadding(SimpleScreen.dp(activity, 8), SimpleScreen.dp(activity, 4),
                SimpleScreen.dp(activity, 8), SimpleScreen.dp(activity, 2));
        content.addView(notesTitle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        TextView notes = new TextView(activity);
        notes.setText(formatReleaseNotes(release.notes));
        notes.setTextSize(MirageType.FOOTNOTE);
        notes.setTextIsSelectable(true);
        notes.setTextColor(activity.getColor(R.color.mirage_text));
        notes.setLineSpacing(SimpleScreen.dp(activity, 2), 1f);
        notes.setPadding(SimpleScreen.dp(activity, 8), SimpleScreen.dp(activity, 4),
                SimpleScreen.dp(activity, 8), SimpleScreen.dp(activity, 8));
        content.addView(notes, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(content);

        String versionLabel = release.versionName.isEmpty() ? release.tagName : release.versionName;
        String title = release.prerelease
                ? AppLocale.trf("发现测试版更新 %s", "Beta Update %s", versionLabel)
                : AppLocale.trf("发现新版本 %s", "New Version %s", versionLabel);
        String positiveLabel = alreadyDownloaded
                ? AppLocale.tr("立即安装", "Install Now")
                : AppLocale.tr("下载并安装", "Download & Install");

        MiuixDialog dialog = new MiuixDialog(activity)
                .title(title)
                .content(scroll)
                .positive(positiveLabel, () -> {
                    if (alreadyDownloaded && readyApkFile != null && readyApkFile.isFile()) {
                        requestInstallOrPromptPermission(activity, readyApkFile);
                    } else {
                        startDownload(activity, release, asset);
                    }
                })
                .negative(AppLocale.tr("稍后", "Later"), null);

        if (manual) {
            dialog.neutral(AppLocale.tr("浏览器下载", "Browser"), () -> openInBrowser(activity, release, asset));
        } else {
            dialog.neutral(AppLocale.tr("忽略此版本", "Skip"), () -> {
                prefs.edit().putString(KEY_IGNORED_KEY, release.uniqueKey()).apply();
                showToast(activity, AppLocale.tr(
                        "已忽略此版本，可在设置中手动检查",
                        "Skipped this version; check manually in Settings anytime"));
            });
        }
        dialog.show();
    }

    private void startDownload(ComponentActivity activity, ReleaseEntry release, Asset asset) {
        if (state == State.DOWNLOADING || state == State.VERIFYING) {
            showDownloadProgressDialog(activity);
            return;
        }
        final WeakReference<ComponentActivity> activityRef = new WeakReference<>(activity);
        downloadCanceled = false;
        downloadedBytes = 0L;
        totalBytes = asset.size;
        downloadPercent = asset.size > 0L ? 0 : -1;
        state = State.DOWNLOADING;
        notifyObservers();
        showDownloadProgressDialog(activity);

        try {
            worker.execute(() -> {
                File dir = updatesDir();
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    failDownload(activityRef, release, asset,
                            AppLocale.tr("无法创建更新缓存目录", "Unable to create update cache directory"));
                    return;
                }
                if (!isSafeApkFileName(asset.name) || !isTrustedHttpsUrl(asset.url)) {
                    failDownload(activityRef, release, asset,
                            AppLocale.tr("更新包地址或文件名无效", "Invalid update package URL or filename"));
                    return;
                }

                File finalFile = new File(dir, asset.name);
                File tmpFile = new File(dir, asset.name + ".tmp");
                try {
                    if (downloadCanceled) {
                        resetCanceledDownload();
                        return;
                    }
                    String expectedSha = resolveExpectedSha256(release, asset);
                    if (downloadCanceled) {
                        resetCanceledDownload();
                        return;
                    }
                    if (!isValidSha256Hex(expectedSha)) {
                        failDownload(activityRef, release, asset, AppLocale.tr(
                                "缺少安装包校验信息，请改用浏览器下载",
                                "Missing package verification info; please download via browser"));
                        return;
                    }

                    // Reuse already downloaded and verified file if present.
                    if (!downloadCanceled && finalFile.isFile()
                            && expectedSha.equalsIgnoreCase(sha256File(finalFile))) {
                        if (downloadCanceled) {
                            resetCanceledDownload();
                            return;
                        }
                        readyApkFile = finalFile;
                        state = State.READY_TO_INSTALL;
                        notifyObservers();
                        mainHandler.post(() -> {
                            dismissProgressDialog();
                            if (downloadCanceled) {
                                return;
                            }
                            ComponentActivity host = activityRef.get();
                            if (host != null && !host.isFinishing() && !host.isDestroyed()) {
                                requestInstallOrPromptPermission(host, finalFile);
                            }
                        });
                        return;
                    }

                    deleteQuietly(tmpFile);
                    Request req = new Request.Builder()
                            .url(asset.url)
                            .header("User-Agent", userAgent())
                            .build();
                    String actualSha;
                    try (Response resp = executeTrustedWithRedirects(req, true)) {
                        if (downloadCanceled) {
                            resetCanceledDownload();
                            return;
                        }
                        if (!resp.isSuccessful() || resp.body() == null) {
                            throw new IOException("HTTP " + resp.code());
                        }
                        if (!isTrustedHttpsUrl(resp.request().url().toString())) {
                            throw new IOException("Untrusted redirect blocked");
                        }
                        ResponseBody body = resp.body();
                        long contentLength = body.contentLength();
                        if (contentLength > 0L) {
                            totalBytes = contentLength;
                        }
                        if (totalBytes > MAX_DOWNLOAD_BYTES) {
                            throw new IOException("Package exceeds maximum size limit");
                        }
                        MessageDigest md = MessageDigest.getInstance("SHA-256");
                        byte[] buf = new byte[32768];
                        long written = 0L;
                        long lastEmit = 0L;
                        try (InputStream in = body.byteStream();
                             FileOutputStream out = new FileOutputStream(tmpFile)) {
                            int n;
                            while ((n = in.read(buf)) >= 0) {
                                if (downloadCanceled) {
                                    throw new IOException("Canceled");
                                }
                                if (n == 0) {
                                    continue;
                                }
                                written += n;
                                if (written > MAX_DOWNLOAD_BYTES) {
                                    throw new IOException("Package exceeds maximum size limit");
                                }
                                md.update(buf, 0, n);
                                out.write(buf, 0, n);
                                long now = System.currentTimeMillis();
                                if (now - lastEmit >= 120L) {
                                    lastEmit = now;
                                    updateDownloadProgress(written, totalBytes);
                                }
                            }
                            out.flush();
                        }
                        updateDownloadProgress(written, totalBytes > 0L ? totalBytes : written);
                        state = State.VERIFYING;
                        notifyObservers();
                        mainHandler.post(this::refreshProgressDialogViews);
                        actualSha = toHex(md.digest());
                    } finally {
                        activeDownloadCall = null;
                    }

                    if (downloadCanceled) {
                        deleteQuietly(tmpFile);
                        resetCanceledDownload();
                        return;
                    }

                    if (!MessageDigest.isEqual(
                            expectedSha.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),
                            actualSha.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII))) {
                        deleteQuietly(tmpFile);
                        failDownload(activityRef, release, asset, AppLocale.tr(
                                "安装包校验失败，已取消安装",
                                "Package verification failed; installation aborted"));
                        return;
                    }

                    Files.move(tmpFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    readyApkFile = finalFile;
                    state = State.READY_TO_INSTALL;
                    notifyObservers();
                    mainHandler.post(() -> {
                        dismissProgressDialog();
                        ComponentActivity host = activityRef.get();
                        if (host != null && !host.isFinishing() && !host.isDestroyed()) {
                            requestInstallOrPromptPermission(host, finalFile);
                        }
                    });
                } catch (Exception error) {
                    deleteQuietly(tmpFile);
                    if (downloadCanceled) {
                        resetCanceledDownload();
                    } else {
                        Log.w("MirageUpdater", "App update download failed", error);
                        failDownload(activityRef, release, asset, AppLocale.tr(
                                "下载失败，请重试或改用浏览器下载",
                                "Download failed; retry or download via browser"));
                    }
                }
            });
        } catch (RuntimeException error) {
            Log.w("MirageUpdater", "Failed to schedule app update download", error);
            failDownload(activityRef, release, asset, AppLocale.tr("无法启动下载任务", "Unable to start download"));
        }
    }

    private void resetCanceledDownload() {
        state = State.AVAILABLE;
        notifyObservers();
        mainHandler.post(this::dismissProgressDialog);
    }

    private static void deleteQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
            // Best-effort temp/stale APK cleanup.
        }
    }

    private void updateDownloadProgress(long written, long total) {
        downloadedBytes = written;
        if (total > 0L) {
            totalBytes = total;
            downloadPercent = (int) Math.min(100L, (written * 100L) / total);
        } else {
            downloadPercent = -1;
        }
        notifyObservers();
        mainHandler.post(this::refreshProgressDialogViews);
    }

    private void showDownloadProgressDialog(ComponentActivity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        dismissProgressDialog();

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(SimpleScreen.dp(activity, 8), SimpleScreen.dp(activity, 8),
                SimpleScreen.dp(activity, 8), SimpleScreen.dp(activity, 8));

        TextView label = new TextView(activity);
        label.setTextSize(MirageType.SUBHEAD);
        label.setTextColor(activity.getColor(R.color.mirage_text));
        label.setPadding(0, 0, 0, SimpleScreen.dp(activity, 10));
        content.addView(label, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        content.addView(bar, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        ReleaseEntry rel = availableRelease;
        Asset asset = availableAsset;

        MiuixDialog dialog = new MiuixDialog(activity)
                .title(AppLocale.tr("正在下载更新", "Downloading Update"))
                .content(content)
                .negative(AppLocale.tr("取消", "Cancel"), this::cancelActiveDownload);
        if (rel != null && asset != null) {
            dialog.neutral(AppLocale.tr("浏览器下载", "Browser"), () -> {
                cancelActiveDownload();
                openInBrowser(activity, rel, asset);
            });
        }
        dialog.setCanceledOnTouchOutside(false);
        dialog.setCancelable(false);
        progressDialogRef = new WeakReference<>(dialog);
        progressLabelRef = new WeakReference<>(label);
        progressBarRef = new WeakReference<>(bar);
        refreshProgressDialogViews();
        dialog.show();
    }

    private void refreshProgressDialogViews() {
        TextView label = progressLabelRef != null ? progressLabelRef.get() : null;
        ProgressBar bar = progressBarRef != null ? progressBarRef.get() : null;
        if (label == null || bar == null) {
            return;
        }
        if (state == State.VERIFYING) {
            bar.setIndeterminate(true);
            label.setText(AppLocale.tr("正在校验安装包完整性…", "Verifying package integrity…"));
            return;
        }
        long done = downloadedBytes;
        long total = totalBytes;
        if (total > 0L) {
            bar.setIndeterminate(false);
            bar.setProgress(Math.max(0, Math.min(100, downloadPercent)));
            label.setText(AppLocale.trf(
                    "%s / %s · %d%%",
                    "%s / %s · %d%%",
                    Formatter.formatFileSize(appContext, done),
                    Formatter.formatFileSize(appContext, total),
                    Math.max(0, Math.min(100, downloadPercent))));
        } else {
            bar.setIndeterminate(true);
            label.setText(Formatter.formatFileSize(appContext, done));
        }
    }

    private void dismissProgressDialog() {
        MiuixDialog dialog = progressDialogRef != null ? progressDialogRef.get() : null;
        progressDialogRef = null;
        progressLabelRef = null;
        progressBarRef = null;
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
    }

    private void cancelActiveDownload() {
        downloadCanceled = true;
        Call call = activeDownloadCall;
        if (call != null) {
            call.cancel();
        }
    }

    private void failDownload(
            WeakReference<ComponentActivity> activityRef, ReleaseEntry release, Asset asset, String message) {
        lastErrorMessage = message;
        state = State.FAILED;
        notifyObservers();
        mainHandler.post(() -> {
            dismissProgressDialog();
            ComponentActivity host = activityRef.get();
            if (host == null || host.isFinishing() || host.isDestroyed()) {
                return;
            }
            new MiuixDialog(host)
                    .title(AppLocale.tr("更新下载失败", "Update Download Failed"))
                    .message(message)
                    .positive(AppLocale.tr("重试", "Retry"), () -> startDownload(host, release, asset))
                    .neutral(AppLocale.tr("浏览器下载", "Browser"), () -> openInBrowser(host, release, asset))
                    .negative(AppLocale.tr("关闭", "Close"), null)
                    .show();
        });
    }

    private void requestInstallOrPromptPermission(ComponentActivity activity, File apkFile) {
        if (activity.isFinishing() || activity.isDestroyed() || apkFile == null || !apkFile.isFile()) {
            return;
        }
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            pendingInstallFile = apkFile;
            ReleaseEntry rel = availableRelease;
            Asset asset = availableAsset;
            MiuixDialog dialog = new MiuixDialog(activity)
                    .title(AppLocale.tr("允许安装应用更新", "Allow App Updates"))
                    .message(AppLocale.tr(
                            "首次应用内安装更新需要授予「安装未知应用」权限。开启后返回 Mirage 将自动继续安装。",
                            "Allow 'Install unknown apps' to install updates directly. "
                                    + "Return to Mirage afterward to continue automatically."))
                    .positive(AppLocale.tr("去授权", "Open Settings"), () -> openUnknownSourcesSettings(activity))
                    .negative(AppLocale.tr("取消", "Cancel"), () -> pendingInstallFile = null);
            if (rel != null && asset != null) {
                dialog.neutral(AppLocale.tr("浏览器下载", "Browser"), () -> {
                    pendingInstallFile = null;
                    openInBrowser(activity, rel, asset);
                });
            }
            dialog.show();
            return;
        }
        pendingInstallFile = null;
        launchApkInstaller(activity, apkFile);
    }

    private void openUnknownSourcesSettings(ComponentActivity activity) {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
        } catch (ActivityNotFoundException ignored) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
            } catch (ActivityNotFoundException error) {
                showToast(activity, AppLocale.tr("无法打开系统安装权限设置", "Unable to open install permission settings"));
            }
        }
    }

    private void launchApkInstaller(ComponentActivity activity, File apkFile) {
        if (!matchesInstalledSigningCertificate(activity, apkFile)) {
            showToast(activity, AppLocale.tr(
                    "安装包签名校验失败，已阻止安装",
                    "APK signature does not match the installed app; install blocked"));
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(
                    activity, activity.getPackageName() + ".files", apkFile);
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception error) {
            showToast(activity, AppLocale.tr("无法启动系统安装程序", "Unable to open the package installer"));
        }
    }

    private static boolean matchesInstalledSigningCertificate(Context context, File apkFile) {
        try {
            PackageManager pm = context.getPackageManager();
            int flags = PackageManager.GET_SIGNING_CERTIFICATES;
            PackageInfo installed = pm.getPackageInfo(context.getPackageName(), flags);
            PackageInfo archive = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), flags);
            if (installed == null || archive == null) {
                return false;
            }
            Set<String> installedDigests = signerDigests(installed.signingInfo);
            Set<String> archiveDigests = signerDigests(archive.signingInfo);
            if (installedDigests.isEmpty() || archiveDigests.isEmpty()) {
                return false;
            }
            if (installed.signingInfo.hasMultipleSigners() || archive.signingInfo.hasMultipleSigners()) {
                return installedDigests.equals(archiveDigests);
            }
            for (String digest : archiveDigests) {
                if (installedDigests.contains(digest)) {
                    return true;
                }
            }
            return false;
        } catch (Exception error) {
            Log.w("MirageUpdater", "Failed to verify APK signing certificate", error);
            return false;
        }
    }

    private static Set<String> signerDigests(SigningInfo signingInfo) throws NoSuchAlgorithmException {
        Set<String> digests = new HashSet<>();
        if (signingInfo == null) {
            return digests;
        }
        Signature[] signers = signingInfo.hasMultipleSigners()
                ? signingInfo.getApkContentsSigners()
                : signingInfo.getSigningCertificateHistory();
        if (signers == null) {
            return digests;
        }
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        for (Signature sig : signers) {
            if (sig == null) {
                continue;
            }
            byte[] hash = sha256.digest(sig.toByteArray());
            sha256.reset();
            digests.add(toHex(hash));
        }
        return digests;
    }

    private Response executeTrustedWithRedirects(Request initialRequest, boolean trackActiveCall)
            throws IOException {
        Request current = initialRequest;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (!isTrustedHttpsUrl(current.url().toString())) {
                throw new IOException("Untrusted URL blocked");
            }
            Call call = http.newCall(current);
            if (trackActiveCall) {
                activeDownloadCall = call;
                if (downloadCanceled) {
                    call.cancel();
                    activeDownloadCall = null;
                    throw new IOException("Download canceled");
                }
            }
            Response response = call.execute();
            int code = response.code();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = response.header("Location");
                response.close();
                if (hop >= MAX_REDIRECTS || location == null || location.isEmpty()) {
                    throw new IOException("Invalid or excessive redirect");
                }
                HttpUrl nextUrl = current.url().resolve(location);
                if (nextUrl == null || !isTrustedHttpsUrl(nextUrl.toString())) {
                    throw new IOException("Untrusted redirect blocked");
                }
                current = new Request.Builder()
                        .url(nextUrl)
                        .header("User-Agent", userAgent())
                        .build();
                continue;
            }
            return response;
        }
        throw new IOException("Too many redirects");
    }

    private void openInBrowser(ComponentActivity activity, ReleaseEntry release, Asset asset) {
        String url = (asset != null && isTrustedHttpsUrl(asset.url))
                ? asset.url
                : (release != null && isTrustedHttpsUrl(release.htmlUrl) ? release.htmlUrl : RELEASES_PAGE_URL);
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException error) {
            showToast(activity, AppLocale.tr("手机上没有可打开链接的浏览器", "No browser app available to open the link"));
        }
    }

    private String resolveExpectedSha256(ReleaseEntry release, Asset asset) throws IOException {
        if (isValidSha256Hex(asset.sha256)) {
            return asset.sha256;
        }
        if (downloadCanceled || release.sha256SumsUrl == null || release.sha256SumsUrl.isEmpty()
                || !isTrustedHttpsUrl(release.sha256SumsUrl)) {
            return "";
        }
        Request req = new Request.Builder()
                .url(release.sha256SumsUrl)
                .header("User-Agent", userAgent())
                .header("Cache-Control", "no-cache")
                .build();
        try (Response resp = executeTrustedWithRedirects(req, true)) {
            if (!resp.isSuccessful() || resp.body() == null
                    || !isTrustedHttpsUrl(resp.request().url().toString())) {
                return "";
            }
            Map<String, String> sums = parseSha256Sums(readBoundedUtf8(resp.body(), MAX_METADATA_BYTES));
            String found = sums.get(asset.name);
            return found != null ? found : "";
        } finally {
            activeDownloadCall = null;
        }
    }

    static String readBoundedUtf8(ResponseBody body, int maxBytes) throws IOException {
        if (body == null) {
            return "";
        }
        long declared = body.contentLength();
        if (declared > maxBytes) {
            throw new IOException("Response body exceeds limit: " + declared);
        }
        try (InputStream in = body.byteStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) {
                    continue;
                }
                total += n;
                if (total > maxBytes) {
                    throw new IOException("Response body exceeds limit");
                }
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    static PackageInfo queryPackageInfo(Context context) throws PackageManager.NameNotFoundException {
        PackageManager pm = context.getPackageManager();
        if (Build.VERSION.SDK_INT >= 33) {
            return pm.getPackageInfo(context.getPackageName(), PackageManager.PackageInfoFlags.of(0));
        }
        // Fallback overload required for API 29-32 where PackageInfoFlags does not exist.
        @SuppressWarnings("deprecation")
        PackageInfo legacy = pm.getPackageInfo(context.getPackageName(), 0);
        return legacy;
    }

    private File verifiedCachedApk(Asset asset) {
        if (asset == null || !isSafeApkFileName(asset.name) || !isValidSha256Hex(asset.sha256)) {
            return null;
        }
        File candidate = new File(updatesDir(), asset.name);
        if (!candidate.isFile()) {
            return null;
        }
        try {
            return asset.sha256.equalsIgnoreCase(sha256File(candidate)) ? candidate : null;
        } catch (IOException | NoSuchAlgorithmException error) {
            return null;
        }
    }

    private File updatesDir() {
        return new File(appContext.getCacheDir(), "updates");
    }

    private long installedVersionCode() {
        try {
            return queryPackageInfo(appContext).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException ignored) {
            return 0L;
        }
    }

    private String installedVersionDisplay() {
        try {
            PackageInfo info = queryPackageInfo(appContext);
            String name = info.versionName != null ? info.versionName : "?";
            return name + "(" + info.getLongVersionCode() + ")";
        } catch (PackageManager.NameNotFoundException ignored) {
            return "?";
        }
    }

    private String userAgent() {
        return "MirageMobile/" + installedVersionDisplay();
    }

    private String formatTime(long epochMs) {
        Locale locale = AppLocale.isEnglish() ? Locale.ENGLISH : Locale.SIMPLIFIED_CHINESE;
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
                .format(new Date(epochMs));
    }

    private void showToast(ComponentActivity activity, String message) {
        if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
        }
    }

    private static String formatReleaseNotes(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return AppLocale.tr("此版本未附带更新说明。", "No release notes provided.");
        }
        String trimmed = raw.replace("\r\n", "\n").trim();
        if (trimmed.length() > MAX_NOTES_CHARS) {
            trimmed = trimmed.substring(0, MAX_NOTES_CHARS) + "\n…";
        }
        return trimmed;
    }

    private static String sha256File(File file) throws IOException, NoSuchAlgorithmException {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[32768];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    md.update(buf, 0, n);
                }
            }
        }
        return toHex(md.digest());
    }

    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();

    private static String toHex(byte[] digest) {
        char[] chars = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int v = digest[i] & 0xFF;
            chars[i * 2] = HEX_LOWER[v >>> 4];
            chars[i * 2 + 1] = HEX_LOWER[v & 0x0F];
        }
        return new String(chars);
    }

    // ---- Pure parsing / selection / validation helpers (package-private for local unit tests) ----

    static FeedData parseFeedJson(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        ReleaseEntry stable = parseFeedReleaseEntry(root.optJSONObject("stable"));
        ReleaseEntry beta = parseFeedReleaseEntry(root.optJSONObject("beta"));
        return new FeedData(stable, beta);
    }

    private static ReleaseEntry parseFeedReleaseEntry(JSONObject obj) {
        if (obj == null) {
            return null;
        }
        long versionCode = obj.optLong("versionCode", -1L);
        if (versionCode <= 0L) {
            return null;
        }
        JSONObject assetsObj = obj.optJSONObject("assets");
        if (assetsObj == null) {
            return null;
        }
        Map<String, Asset> assets = new LinkedHashMap<>();
        for (String abi : new String[]{"arm64-v8a", "universal"}) {
            JSONObject a = assetsObj.optJSONObject(abi);
            if (a == null) {
                continue;
            }
            String name = a.optString("name", "").trim();
            String url = a.optString("url", "").trim();
            long size = a.optLong("size", 0L);
            String sha = a.optString("sha256", "").trim();
            if (!isSafeApkFileName(name) || !isTrustedHttpsUrl(url)) {
                continue;
            }
            if (!sha.isEmpty() && !isValidSha256Hex(sha)) {
                sha = "";
            }
            assets.put(abi, new Asset(abi, name, url, size, sha));
        }
        if (assets.isEmpty()) {
            return null;
        }
        String tagName = obj.optString("tagName", "").trim();
        String title = obj.optString("title", "").trim();
        String versionName = obj.optString("versionName", tagName).trim();
        String commit = obj.optString("commit", "").trim();
        boolean prerelease = obj.optBoolean("prerelease", false);
        String publishedAt = obj.optString("publishedAt", "").trim();
        String htmlUrl = obj.optString("htmlUrl", "").trim();
        String notes = obj.optString("notes", "");
        return new ReleaseEntry(
                tagName, title, versionCode, versionName, commit, prerelease,
                publishedAt, htmlUrl, notes, "", assets);
    }

    static FeedData parseGitHubReleasesJson(String json) throws JSONException {
        JSONArray array = new JSONArray(json);
        List<ReleaseEntry> stableCandidates = new ArrayList<>();
        List<ReleaseEntry> betaCandidates = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject rel = array.optJSONObject(i);
            if (rel == null || rel.optBoolean("draft", false)) {
                continue;
            }
            ReleaseEntry entry = parseGitHubReleaseObject(rel);
            if (entry == null) {
                continue;
            }
            if (entry.prerelease) {
                betaCandidates.add(entry);
            } else {
                stableCandidates.add(entry);
            }
        }
        ReleaseEntry stable = pickNewestEntry(stableCandidates);
        ReleaseEntry beta = pickNewestEntry(betaCandidates);
        if (stable != null && beta != null && compareEntries(beta, stable) <= 0) {
            beta = null;
        }
        return new FeedData(stable, beta);
    }

    private static ReleaseEntry parseGitHubReleaseObject(JSONObject rel) {
        JSONArray rawAssets = rel.optJSONArray("assets");
        if (rawAssets == null || rawAssets.length() == 0) {
            return null;
        }
        Map<String, Asset> assets = new LinkedHashMap<>();
        long maxVersionCode = -1L;
        String commit = "";
        String shaSumsUrl = "";
        for (int i = 0; i < rawAssets.length(); i++) {
            JSONObject a = rawAssets.optJSONObject(i);
            if (a == null) {
                continue;
            }
            String name = a.optString("name", "").trim();
            String url = a.optString("browser_download_url", "").trim();
            if ("SHA256SUMS.txt".equals(name) && isTrustedHttpsUrl(url)) {
                shaSumsUrl = url;
                continue;
            }
            Matcher m = APK_NAME_PATTERN.matcher(name);
            if (!m.matches() || !isTrustedHttpsUrl(url)) {
                continue;
            }
            long vc;
            try {
                vc = Long.parseLong(m.group(1));
            } catch (NumberFormatException ignored) {
                continue;
            }
            String cm = m.group(2);
            String abi = m.group(3);
            if (vc > maxVersionCode) {
                maxVersionCode = vc;
            }
            if (commit.isEmpty() && cm != null) {
                commit = cm;
            }
            String sha = "";
            String digest = a.optString("digest", "").trim();
            if (digest.startsWith("sha256:")) {
                String hex = digest.substring("sha256:".length()).trim();
                if (isValidSha256Hex(hex)) {
                    sha = hex;
                }
            }
            assets.put(abi, new Asset(abi, name, url, a.optLong("size", 0L), sha));
        }
        if (assets.isEmpty() || maxVersionCode <= 0L) {
            return null;
        }
        String tag = rel.optString("tag_name", "").trim();
        String title = rel.optString("name", "").trim();
        boolean prerelease = rel.optBoolean("prerelease", false);
        String publishedAt = rel.optString("published_at", rel.optString("created_at", "")).trim();
        String htmlUrl = rel.optString("html_url", "").trim();
        String notes = rel.optString("body", "");
        return new ReleaseEntry(
                tag, title, maxVersionCode, tag, commit, prerelease,
                publishedAt, htmlUrl, notes, shaSumsUrl, assets);
    }

    static Map<String, String> parseSha256Sums(String text) {
        Map<String, String> map = new HashMap<>();
        if (text == null) {
            return map;
        }
        for (String line : text.split("\\r?\\n")) {
            Matcher m = SHA256_LINE_PATTERN.matcher(line.trim());
            if (m.matches()) {
                String hash = m.group(1).toLowerCase(Locale.ROOT);
                String path = m.group(2);
                int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
                String baseName = slash >= 0 ? path.substring(slash + 1) : path;
                if (!baseName.isEmpty()) {
                    map.put(baseName, hash);
                }
            }
        }
        return map;
    }

    static Asset pickBestAsset(ReleaseEntry entry, String[] supportedAbis) {
        if (entry == null || entry.assets.isEmpty()) {
            return null;
        }
        boolean supportsArm64 = false;
        if (supportedAbis != null) {
            for (String abi : supportedAbis) {
                if ("arm64-v8a".equals(abi)) {
                    supportsArm64 = true;
                    break;
                }
            }
        }
        if (supportsArm64 && entry.assets.containsKey("arm64-v8a")) {
            return entry.assets.get("arm64-v8a");
        }
        if (entry.assets.containsKey("universal")) {
            return entry.assets.get("universal");
        }
        return null;
    }

    static ReleaseEntry selectTargetRelease(
            FeedData feed, boolean receiveBeta, long installedVersionCode, String installedCommit) {
        if (feed == null) {
            return null;
        }
        ReleaseEntry candidate;
        if (!receiveBeta) {
            candidate = feed.stable;
        } else if (feed.stable == null) {
            candidate = feed.beta;
        } else if (feed.beta == null) {
            candidate = feed.stable;
        } else {
            candidate = compareEntries(feed.beta, feed.stable) > 0 ? feed.beta : feed.stable;
        }
        if (candidate == null) {
            return null;
        }
        if (candidate.versionCode > installedVersionCode) {
            return candidate;
        }
        if (receiveBeta
                && candidate.prerelease
                && candidate.versionCode == installedVersionCode
                && isValidCommit(installedCommit)
                && isValidCommit(candidate.commit)
                && !candidate.commit.equalsIgnoreCase(installedCommit)) {
            if (feed.stable != null
                    && feed.stable.commit.equalsIgnoreCase(installedCommit)
                    && feed.stable.publishedAt.compareTo(candidate.publishedAt) >= 0) {
                return null;
            }
            return candidate;
        }
        return null;
    }

    private static ReleaseEntry pickNewestEntry(List<ReleaseEntry> entries) {
        ReleaseEntry best = null;
        for (ReleaseEntry e : entries) {
            if (best == null || compareEntries(e, best) > 0) {
                best = e;
            }
        }
        return best;
    }

    private static int compareEntries(ReleaseEntry a, ReleaseEntry b) {
        int cmp = Long.compare(a.versionCode, b.versionCode);
        if (cmp != 0) {
            return cmp;
        }
        cmp = a.publishedAt.compareTo(b.publishedAt);
        if (cmp != 0) {
            return cmp;
        }
        // Prefer stable over prerelease on exact versionCode + timestamp tie.
        return Boolean.compare(b.prerelease, a.prerelease);
    }

    static boolean isSafeApkFileName(String name) {
        return name != null && APK_NAME_PATTERN.matcher(name).matches();
    }

    static boolean isTrustedHttpsUrl(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getUserInfo() != null) {
                return false;
            }
            int port = uri.getPort();
            if (port != -1 && port != 443) {
                return false;
            }
            String host = uri.getHost();
            if (host == null) {
                return false;
            }
            String lowerHost = host.toLowerCase(Locale.ROOT);
            if (!ALLOWED_HOSTS.contains(lowerHost)) {
                return false;
            }
            String path = uri.getRawPath();
            String safePath = path == null ? "" : path;
            if ("github.com".equals(lowerHost) || "raw.githubusercontent.com".equals(lowerHost)) {
                return safePath.startsWith("/" + REPO + "/");
            }
            if ("api.github.com".equals(lowerHost)) {
                return safePath.startsWith("/repos/" + REPO + "/");
            }
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean isValidSha256Hex(String value) {
        return value != null && SHA256_HEX_PATTERN.matcher(value).matches();
    }

    private static boolean isValidCommit(String value) {
        return value != null && COMMIT_PATTERN.matcher(value).matches();
    }

    private static long parseApkVersionCode(String fileName) {
        if (fileName == null) {
            return -1L;
        }
        Matcher m = APK_NAME_PATTERN.matcher(fileName);
        if (!m.matches()) {
            return -1L;
        }
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static final class UpdateFetchException extends Exception {
        final String userMessage;

        UpdateFetchException(String userMessage) {
            super(userMessage);
            this.userMessage = userMessage;
        }

        UpdateFetchException(String userMessage, Throwable cause) {
            super(userMessage, cause);
            this.userMessage = userMessage;
        }
    }
}
