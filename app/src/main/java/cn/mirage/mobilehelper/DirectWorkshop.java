package cn.mirage.mobilehelper;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.util.Base64;
import cn.mirage.steam.DirectActivation;
import cn.mirage.steam.DirectWorkshopDownload;
import cn.mirage.steam.SteamCore;
import cn.mirage.steam.WorkshopDownload;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-process Direct Workshop activation and download facade. Runs directly inside the main
 * process instead of a redundant same-UID ContentProvider process, avoiding Binder pool blocking
 * and unordered oneway ResultReceiver callbacks.
 */
final class DirectWorkshop {
    private static final String KEY_ALIAS = "mirage-direct-workshop-v1";

    static String unconfiguredMessage() {
        return AppLocale.tr("此版本未配置免登录下载", "Sign-in-free downloads are not configured in this build");
    }
    private static final byte[] KEY_AAD = "mirage-direct-activation-v1".getBytes(StandardCharsets.UTF_8);
    private static final Object STATE_LOCK = new Object();
    private static final Object CRYPTO_LOCK = new Object();
    private static final ConcurrentHashMap<String, Download> DOWNLOADS = new ConcurrentHashMap<>();
    private static DirectWorkshopDownload.Configuration cachedConfiguration;
    private static long stateEpoch = 0L;

    private final Context context;
    private final SharedPreferences settings;

    DirectWorkshop(Context context) {
        this.context = context.getApplicationContext();
        settings = this.context.getSharedPreferences("direct-workshop", Context.MODE_PRIVATE);
    }

    static boolean available() { return BuildConfig.DIRECT_WORKSHOP_CONFIGURED; }

    static int activeDownloadCount() { return DOWNLOADS.size(); }

    private static synchronized DirectWorkshopDownload.Configuration requireConfiguration()
            throws DirectActivation.Failure {
        if (cachedConfiguration == null) {
            cachedConfiguration = DirectWorkshopNative.loadConfiguration();
        }
        if (cachedConfiguration == null) {
            throw new DirectActivation.Failure("DIRECT_NOT_CONFIGURED");
        }
        return cachedConfiguration;
    }

    private static synchronized void clearCachedConfiguration() {
        cachedConfiguration = null;
    }

    SharedPreferences preferences() { return settings; }
    boolean hasStoredActivation() { synchronized (STATE_LOCK) { return settings.contains("code"); } }
    boolean rawModeEnabled() { synchronized (STATE_LOCK) { return settings.getBoolean("enabled", false); } }
    boolean modeEnabled() { return enabled(); }
    boolean enabled() { synchronized (STATE_LOCK) { return available() && rawModeEnabled() && activated(); } }
    boolean activated() {
        synchronized (STATE_LOCK) {
            return settings.contains("code") && (expiresAt() == 0 || expiresAt() > System.currentTimeMillis() / 1000);
        }
    }
    long expiresAt() { synchronized (STATE_LOCK) { return settings.getLong("expiresAt", 0); } }

    void setEnabled(boolean value) throws IOException {
        synchronized (STATE_LOCK) {
            if (value && !available()) {
                throw new IOException(unconfiguredMessage());
            }
            if (value && !activated()) {
                throw new IOException(AppLocale.tr("请先激活免登录下载", "Please activate sign-in-free downloads first"));
            }
            if (!settings.edit().putBoolean("enabled", value).commit()) {
                throw new IOException(AppLocale.tr("无法保存免登录设置", "Failed to save sign-in-free settings"));
            }
        }
        SteamRuntime.get(context).downloadModeChanged(context);
        if (!value) {
            DOWNLOADS.values().forEach(Download::cancel);
        }
    }

    void removeActivation() throws IOException {
        synchronized (STATE_LOCK) {
            stateEpoch++;
            if (!settings.edit().clear().commit()) {
                throw new IOException(AppLocale.tr("无法移除激活信息", "Failed to remove activation info"));
            }
        }
        DOWNLOADS.values().forEach(Download::cancel);
        clearCachedConfiguration();
        synchronized (CRYPTO_LOCK) {
            KeyStoreCipher.deleteKey(KEY_ALIAS);
        }
        SteamRuntime.get(context).downloadModeChanged(context);
    }

    // DirectActivation device-code derivation requires the app-scoped Settings.Secure.ANDROID_ID.
    @SuppressLint("HardwareIds")
    private String androidId() {
        return Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
    }

    String deviceCode() throws Exception {
        if (!available() || !DirectWorkshopNative.isConfigured()) {
            throw new IOException(unconfiguredMessage());
        }
        try {
            return DirectActivation.deviceCode(androidId());
        } catch (DirectActivation.Failure failure) {
            throw new IOException(message(failure.getMessage()), failure);
        }
    }

    void activate(String input) throws Exception {
        if (!available() || !DirectWorkshopNative.isConfigured()) {
            throw new IOException(unconfiguredMessage());
        }
        String code = input == null ? "" : input.trim();
        if (code.isEmpty() || code.getBytes(StandardCharsets.UTF_8).length > 2048) {
            throw new IOException(AppLocale.tr("请输入有效的本机激活码", "Please enter a valid activation code for this device"));
        }
        final long expiresAt;
        try {
            String device = DirectActivation.deviceCode(androidId());
            expiresAt = DirectActivation.verify(code, device, System.currentTimeMillis() / 1000);
        } catch (DirectActivation.Failure failure) {
            throw new IOException(message(failure.getMessage()), failure);
        }
        final long expectedEpoch;
        synchronized (STATE_LOCK) {
            expectedEpoch = stateEpoch;
        }
        // Perform KeyStore AES-GCM encryption outside STATE_LOCK so UI queries never block on TEE IPC.
        final KeyStoreCipher.Encrypted encrypted;
        synchronized (CRYPTO_LOCK) {
            encrypted = KeyStoreCipher.encrypt(
                    KEY_ALIAS, code.getBytes(StandardCharsets.UTF_8), KEY_AAD);
        }
        synchronized (STATE_LOCK) {
            if (stateEpoch != expectedEpoch) {
                throw new IOException(AppLocale.tr("激活状态已变更，请重试", "Activation state changed; please retry"));
            }
            if (!settings.edit().putString("code", Base64.encodeToString(encrypted.ciphertext(), Base64.NO_WRAP))
                    .putString("iv", Base64.encodeToString(encrypted.iv(), Base64.NO_WRAP))
                    .putBoolean("aad", true)
                    .putLong("expiresAt", expiresAt)
                    .putBoolean("enabled", true).commit()) {
                throw new IOException(AppLocale.tr("无法保存激活信息", "Failed to save activation info"));
            }
        }
        SteamRuntime.get(context).downloadModeChanged(context);
    }

    private String readCode() throws Exception {
        final String ivStr;
        final String codeStr;
        final boolean hasAad;
        synchronized (STATE_LOCK) {
            if (!available() || !DirectWorkshopNative.isConfigured()) {
                throw new IOException(unconfiguredMessage());
            }
            if (!enabled()) {
                throw new IOException(AppLocale.tr(
                        "请在设置中激活并开启免登录下载",
                        "Please activate and enable sign-in-free downloads in Settings"));
            }
            ivStr = settings.getString("iv", "");
            codeStr = settings.getString("code", "");
            hasAad = settings.getBoolean("aad", false);
        }
        byte[] iv = Base64.decode(ivStr, Base64.NO_WRAP);
        byte[] bytes = Base64.decode(codeStr, Base64.NO_WRAP);
        synchronized (CRYPTO_LOCK) {
            return new String(
                    KeyStoreCipher.decrypt(KEY_ALIAS, iv, bytes, hasAad ? KEY_AAD : null), StandardCharsets.UTF_8);
        }
    }

    private static String requestId() { return UUID.randomUUID().toString(); }

    Download newDownload() { return new Download(); }

    static File stagingDirectory(Context context, String item) {
        SteamCore.parseId(item);
        return new File(WorkshopTasks.root(context), "content/.direct-staging/" + item);
    }

    final class Download {
        private final String id = requestId();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private volatile DirectWorkshopDownload activeRequest;

        void cancel() {
            if (!cancelled.compareAndSet(false, true)) {
                return;
            }
            DirectWorkshopDownload req = activeRequest;
            if (req != null) {
                req.cancel();
            }
        }

        File run(String item, WorkshopDownload.Progress progress) throws Exception {
            SteamCore.parseId(item);
            DOWNLOADS.put(id, this);
            try {
                if (cancelled.get()) {
                    throw new IOException(AppLocale.tr("下载已取消", "Download cancelled"));
                }
                String code = readCode();
                String device;
                DirectWorkshopDownload.Configuration config;
                try {
                    device = DirectActivation.deviceCode(androidId());
                    config = requireConfiguration();
                } catch (DirectActivation.Failure failure) {
                    throw new IOException(message(failure.getMessage()), failure);
                }
                File contentRoot = new File(context.getFilesDir(), "workshop/content");
                try (var request = new DirectWorkshopDownload(config)) {
                    activeRequest = request;
                    if (cancelled.get()) {
                        request.cancel();
                        throw new IOException(AppLocale.tr("下载已取消", "Download cancelled"));
                    }
                    try {
                        request.download(code, device, item, contentRoot, progress);
                    } catch (DirectActivation.Failure failure) {
                        throw new IOException(message(failure.getMessage()), failure);
                    }
                } finally {
                    activeRequest = null;
                }
                // download() returns only after the staging directory has been committed.
                // A late cancellation must not turn an installed wallpaper into a failed job.
                File directory = WorkshopTasks.content(context, item);
                var project = new File(directory, "project.json");
                if (Files.isSymbolicLink(directory.toPath()) || Files.isSymbolicLink(project.toPath())
                        || !project.isFile()) {
                    throw new IOException(AppLocale.tr(
                            "下载的壁纸缺少配置文件",
                            "Downloaded wallpaper is missing its configuration file"));
                }
                return directory;
            } finally {
                DOWNLOADS.remove(id, this);
            }
        }
    }

    private static String message(String code) {
        if (code == null) {
            return AppLocale.tr(
                    "免登录下载失败，请检查作品和网络状态", "Sign-in-free download failed; check the item and your connection");
        }
        return switch (code) {
            case "ACTIVATION_INVALID" -> AppLocale.tr("激活码无效", "Invalid activation code");
            case "ACTIVATION_EXPIRED" -> AppLocale.tr("激活码已过期", "Activation code expired");
            case "ACTIVATION_DEVICE_MISMATCH" ->
                    AppLocale.tr("此激活码不适用于本机", "This activation code does not match this device");
            case "DEVICE_UNAVAILABLE" -> AppLocale.tr("无法读取本机设备码", "Unable to read device code");
            case "DIRECT_NOT_CONFIGURED" -> unconfiguredMessage();
            case "DOWNLOAD_CANCELLED" -> AppLocale.tr("下载已取消", "Download cancelled");
            case "WRONG_APP" ->
                    AppLocale.tr("该作品不是 Wallpaper Engine 壁纸", "This item is not a Wallpaper Engine wallpaper");
            case "WORKSHOP_DETAILS_UNAVAILABLE", "CONTENT_MANIFEST_MISSING", "EMPTY_MANIFEST" ->
                    AppLocale.tr("该作品没有可下载的公开内容", "This item has no publicly downloadable content");
            case "DIRECT_UPSTREAM_UNAVAILABLE", "MANIFEST_DOWNLOAD_FAILED" ->
                    AppLocale.tr("下载服务暂时不可用，请稍后重试", "Download service is temporarily unavailable; please retry later");
            case "CDN_UNAVAILABLE" -> AppLocale.tr(
                    "下载线路暂时不可用，请稍后重试",
                    "Download servers are temporarily unavailable; please retry later");
            case "INSUFFICIENT_SPACE" -> AppLocale.tr("手机剩余存储空间不足", "Insufficient device storage space");
            case "UNSAFE_PATH", "VALIDATION_FAILED", "PROJECT_JSON_MISSING", "INVALID_CONTENT_SIZE" ->
                    AppLocale.tr("壁纸文件校验失败", "Wallpaper file validation failed");
            default ->
                    AppLocale.tr(
                    "免登录下载失败，请检查作品和网络状态", "Sign-in-free download failed; check the item and your connection");
        };
    }
}
