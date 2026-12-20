package cn.mirage.scene;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.util.Locale;

/**
 * Runtime hardware tier classifier and tuning profile for low-end devices (e.g. Snapdragon 680 /
 * Adreno 610 / 4 GB RAM). Persists the detected Vulkan GPU renderer name in Direct-Boot-safe
 * storage so all processes ({@code :app}, {@code :wallpaper}, {@code :scene}, {@code :scene_bake},
 * {@code :scene_preview}) share a consistent classification from frame zero.
 */
public final class DevicePerformanceProfile {
    public enum Tier {
        LOW,
        STANDARD
    }

    /**
     * Orthogonal hardware capability profile separating compute/GPU limits from memory pressure.
     */
    public record Profile(boolean lowCompute, boolean lowMemory) {
        @NonNull
        public Tier overallTier() {
            return (lowCompute || lowMemory) ? Tier.LOW : Tier.STANDARD;
        }
    }

    public static final String ACTION_YIELD_HIDDEN_MEMORY =
            "cn.mirage.scene.ACTION_YIELD_HIDDEN_MEMORY";

    public static final long LOW_RAM_THRESHOLD_BYTES = 4_800_000_000L;
    public static final long LOW_END_SCENE_PIXEL_BUDGET = 900_000L;
    public static final float LOW_END_SCENE_MIN_SCALE = 0.50f;
    public static final long LOW_END_WEB_PIXEL_BUDGET = 800_000L;
    public static final float LOW_END_WEB_MIN_SCALE = 0.45f;

    public static final int LOW_END_DEFAULT_FPS = 30;
    public static final int THERMAL_FLOOR_FPS = 30;
    public static final int LOW_BATTERY_THRESHOLD_PERCENT = 20;
    public static final int STANDARD_BATTERY_TEMP_TRIGGER_TENTHS_C = 420;
    public static final int LOW_COMPUTE_BATTERY_TEMP_TRIGGER_TENTHS_C = 390;
    public static final int CHARGING_BATTERY_TEMP_OFFSET_TENTHS_C = 20;
    public static final int BATTERY_TEMP_HYSTERESIS_TENTHS_C = 20;
    public static final int LOW_END_BAKE_SHORT_EDGE = 720;
    public static final int STANDARD_BAKE_SHORT_EDGE = 1080;

    public static final long LOW_END_SCENE_READY_TIMEOUT_MS = 180_000L;
    public static final long STANDARD_SCENE_READY_TIMEOUT_MS = 90_000L;
    public static final long LOW_END_PREVIEW_READY_TIMEOUT_MS = 120_000L;
    public static final long STANDARD_PREVIEW_READY_TIMEOUT_MS = 60_000L;
    public static final long LOW_END_SCENE_GUARD_CRASH_WINDOW_MS = 25_000L;
    public static final long LOW_END_HIDDEN_RELEASE_DELAY_MS = 45_000L;

    public static final long LOW_END_MAIN_IDLE_TIMEOUT_MS = 15_000L;
    public static final long STANDARD_MAIN_IDLE_TIMEOUT_MS = 30_000L;
    public static final int LOW_END_IMAGE_CACHE_MAX_BYTES = 12 * 1024 * 1024;
    public static final int STANDARD_IMAGE_CACHE_MAX_BYTES = 24 * 1024 * 1024;
    public static final int LOW_END_CONVERSION_MAX_WORKERS = 2;

    public static final int LOW_END_SCENE_PREVIEW_MAX_DIM = 360;
    public static final int STANDARD_SCENE_PREVIEW_MAX_DIM = 640;
    public static final int LOW_END_SCENE_PREVIEW_FPS = 10;
    public static final int STANDARD_SCENE_PREVIEW_FPS = 15;

    public static final long LOW_END_BAKE_PREPARE_STALL_MS = 180_000L;
    public static final long STANDARD_BAKE_PREPARE_STALL_MS = 110_000L;

    private static final String TAG = "MirageScene";
    private static final String GPU_CACHE_FILE_NAME = "gpu-renderer.txt";
    private static final Object IO_LOCK = new Object();

    private static final String[] LOW_ADRENO_MODELS = {
        "610", "612", "504", "505", "506", "508", "509", "510", "512",
        "530", "540", "405", "418", "420", "430", "306", "308"
    };

    private static final String[] LOW_SOC_TOKENS = {
        "sm6225", "sm6115", "sm6125", "sm4250", "sdm660", "sdm636", "sdm632", "msm8953",
        "khaje", "bengal", "trinket",
        "mt6769", "mt6768", "mt6765", "mt6762", "mt6761",
        "ums9230", "ums512", "sp9863", "sc9863",
        "exynos850", "s5e3830"
    };

    private static volatile Profile cachedProfile = null;
    private static volatile String cachedGpuName = null;

    private DevicePerformanceProfile() {}

    /**
     * Pure orthogonal hardware classifier separating compute/GPU limits from low-memory guards.
     */
    @NonNull
    public static Profile classifyProfile(
            long totalRamBytes,
            boolean isLowRamDevice,
            @Nullable String socModel,
            @Nullable String board,
            @Nullable String hardware,
            @Nullable String gpuRenderer) {
        final boolean lowMemory =
                isLowRamDevice || (totalRamBytes > 0L && totalRamBytes <= LOW_RAM_THRESHOLD_BYTES);
        final boolean lowCompute =
                isLowRamDevice
                        || isLowEndGpu(gpuRenderer)
                        || isLowEndSoc(socModel, board, hardware);
        return new Profile(lowCompute, lowMemory);
    }

    /**
     * Pure hardware classifier for JVM tests and runtime tier resolution.
     */
    @NonNull
    public static Tier classify(
            long totalRamBytes,
            boolean isLowRamDevice,
            @Nullable String socModel,
            @Nullable String board,
            @Nullable String hardware,
            @Nullable String gpuRenderer) {
        return classifyProfile(
                totalRamBytes, isLowRamDevice, socModel, board, hardware, gpuRenderer).overallTier();
    }

    static boolean isLowEndGpu(@Nullable String gpuRenderer) {
        if (gpuRenderer == null || gpuRenderer.trim().isEmpty()) {
            return false;
        }
        final String lower = gpuRenderer.toLowerCase(Locale.ROOT);
        if (lower.contains("adreno")) {
            for (String model : LOW_ADRENO_MODELS) {
                if (containsTokenBoundary(lower, model)) {
                    return true;
                }
            }
        }
        if (lower.contains("mali-g31")
                || lower.contains("mali-g51")
                || lower.contains("mali-g52")
                || lower.contains("mali-g57 mc1")
                || lower.contains("mali-g57 mc2")
                || lower.contains("mali-t8")
                || lower.contains("mali-t7")) {
            return true;
        }
        return lower.contains("powervr")
                || lower.contains("img ge8")
                || lower.contains("img gm9")
                || lower.contains("img bxm");
    }

    static boolean isLowEndSoc(
            @Nullable String socModel, @Nullable String board, @Nullable String hardware) {
        return matchesLowSoc(socModel) || matchesLowSoc(board) || matchesLowSoc(hardware);
    }

    private static boolean matchesLowSoc(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return false;
        }
        final String lower = raw.toLowerCase(Locale.ROOT);
        for (String token : LOW_SOC_TOKENS) {
            if (lower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsTokenBoundary(String haystack, String token) {
        int pos = haystack.indexOf(token);
        while (pos >= 0) {
            final boolean leftOk = pos == 0 || !Character.isLetterOrDigit(haystack.charAt(pos - 1));
            final int end = pos + token.length();
            final boolean rightOk =
                    end >= haystack.length() || !Character.isLetterOrDigit(haystack.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            pos = haystack.indexOf(token, pos + token.length());
        }
        return false;
    }

    private static final Object PROFILE_LOCK = new Object();

    @NonNull
    public static Profile getProfile(@Nullable Context context) {
        synchronized (PROFILE_LOCK) {
            final Profile cached = cachedProfile;
            if (cached != null) {
                return cached;
            }
            long totalRamBytes = 0L;
            boolean lowRam = false;
            if (context != null) {
                try {
                    final ActivityManager am =
                            (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) {
                        lowRam = am.isLowRamDevice();
                        final ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                        am.getMemoryInfo(mi);
                        totalRamBytes = Math.max(0L, mi.totalMem);
                    }
                } catch (RuntimeException ignored) {
                    // Ignored: optional system memory probe failed.
                }
            }
            final String socModel = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? Build.SOC_MODEL : "";
            final String gpuName = cachedGpuName != null ? cachedGpuName : readPersistedGpuName(context);
            final Profile resolved = classifyProfile(
                    totalRamBytes, lowRam, socModel, Build.BOARD, Build.HARDWARE, gpuName);
            if (context != null) {
                cachedProfile = resolved;
            }
            return resolved;
        }
    }

    @NonNull
    public static Tier getTier(@Nullable Context context) {
        return getProfile(context).overallTier();
    }

    public static boolean isLowCompute(@Nullable Context context) {
        return getProfile(context).lowCompute();
    }

    public static boolean isLowMemory(@Nullable Context context) {
        return getProfile(context).lowMemory();
    }

    public static boolean isLowEnd(@Nullable Context context) {
        return getTier(context) == Tier.LOW;
    }

    /**
     * Persists a newly discovered Vulkan GPU renderer name and refreshes the cached profile when it
     * changes classification.
     */
    public static void recordGpuRenderer(@Nullable Context context, @Nullable String gpuName) {
        if (gpuName == null) {
            return;
        }
        final String clean = gpuName.trim();
        if (clean.isEmpty()) {
            return;
        }
        synchronized (PROFILE_LOCK) {
            if (clean.equals(cachedGpuName)) {
                return;
            }
            cachedGpuName = clean;
            if (isLowEndGpu(clean)) {
                final Profile existing = cachedProfile;
                if (existing != null && !existing.lowCompute()) {
                    cachedProfile = new Profile(true, existing.lowMemory());
                }
            }
        }
        if (context == null) {
            return;
        }
        final File file = gpuCacheFile(context);
        if (file == null) {
            return;
        }
        SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    SceneIo.writeAtomicUtf8(file, clean, TAG, "Failed to persist GPU renderer name");
                    return Boolean.TRUE;
                },
                Boolean.FALSE,
                TAG,
                "Failed to persist GPU renderer name");
    }

    /**
     * Synchronizes the native {@code SceneRenderer} low-end profile flag before initializing a
     * live Vulkan scene or interactive preview session.
     */
    public static void syncNativeProfile(@Nullable Context context) {
        if (!SceneNative.isAvailable()) {
            return;
        }
        try {
            SceneNative.nativeSetFullQualityBake(false);
            SceneNative.nativeSetLowEndProfile(
                    isLowCompute(context)
                            ? SceneNative.LOW_END_MODE_ON
                            : SceneNative.LOW_END_MODE_AUTO);
        } catch (UnsatisfiedLinkError | RuntimeException e) {
            Log.w(TAG, "Failed to sync native low-end profile: " + e.getMessage());
        }
    }

    /**
     * Synchronizes native flags for offline scene baking: always renders at full visual quality
     * (HDR/MSAA/full particles/full textures) and only retains low-memory safety valves (8 MiB
     * VMA/staging, sequential shader compile, 512 descriptor pool) on {@code <= 4.8 GB} RAM
     * devices. Devices with ample RAM (e.g. 8 GB Snapdragon 680) explicitly disable low-end limits.
     */
    public static void syncNativeProfileForBake(@Nullable Context context) {
        if (!SceneNative.isAvailable()) {
            return;
        }
        try {
            SceneNative.nativeSetFullQualityBake(true);
            SceneNative.nativeSetLowEndProfile(
                    isLowMemory(context)
                            ? SceneNative.LOW_END_MODE_ON
                            : SceneNative.LOW_END_MODE_OFF);
        } catch (UnsatisfiedLinkError | RuntimeException e) {
            Log.w(TAG, "Failed to sync native bake profile: " + e.getMessage());
        }
    }

    /**
     * Queries the last initialized Vulkan physical device name from native code and persists it so
     * future cold starts across all processes inherit GPU-based tiering immediately.
     */
    public static void captureNativeGpuRenderer(@Nullable Context context) {
        if (!SceneNative.isAvailable()) {
            return;
        }
        try {
            final String gpu = SceneNative.nativeGetLastGpuName();
            if (gpu != null && !gpu.isEmpty()) {
                recordGpuRenderer(context, gpu);
            }
        } catch (UnsatisfiedLinkError | RuntimeException ignored) {
            // Ignored: optional native telemetry read.
        }
    }

    /**
     * Sends a package-scoped broadcast instructing hidden {@code :wallpaper} engines on low-memory
     * devices to immediately release GPU/WebView memory before a foreground preview or bake session
     * allocates Vulkan RAM.
     */
    public static void requestHiddenWallpaperYield(@Nullable Context context) {
        if (context == null || !isLowMemory(context)) {
            return;
        }
        try {
            final Intent intent = new Intent(ACTION_YIELD_HIDDEN_MEMORY);
            intent.setPackage(context.getPackageName());
            context.sendBroadcast(intent);
        } catch (RuntimeException ignored) {
            // Ignored: best-effort cross-process memory yield.
        }
    }

    public static int defaultLiveFps(@Nullable Context context) {
        return isLowCompute(context) ? LOW_END_DEFAULT_FPS : SceneConfig.DEFAULT_FPS;
    }

    public static int defaultBakeShortEdge(@Nullable Context context) {
        return isLowCompute(context) ? LOW_END_BAKE_SHORT_EDGE : STANDARD_BAKE_SHORT_EDGE;
    }

    public static long sceneReadyTimeoutMs(@Nullable Context context) {
        return isLowCompute(context) ? LOW_END_SCENE_READY_TIMEOUT_MS : STANDARD_SCENE_READY_TIMEOUT_MS;
    }

    public static long previewReadyTimeoutMs(@Nullable Context context) {
        return isLowCompute(context)
                ? LOW_END_PREVIEW_READY_TIMEOUT_MS
                : STANDARD_PREVIEW_READY_TIMEOUT_MS;
    }

    public static long sceneGuardCrashWindowMs(@Nullable Context context) {
        return isLowCompute(context)
                ? LOW_END_SCENE_GUARD_CRASH_WINDOW_MS
                : SceneStartGuard.CRASH_WINDOW_MS;
    }

    public static long mainProcessIdleTimeoutMs(@Nullable Context context) {
        return isLowMemory(context) ? LOW_END_MAIN_IDLE_TIMEOUT_MS : STANDARD_MAIN_IDLE_TIMEOUT_MS;
    }

    public static int imageCacheMaxBytes(@Nullable Context context) {
        return isLowMemory(context) ? LOW_END_IMAGE_CACHE_MAX_BYTES : STANDARD_IMAGE_CACHE_MAX_BYTES;
    }

    public static int conversionMaxWorkers(@Nullable Context context, int standardCap) {
        final int safeStandard = Math.max(1, standardCap);
        return isLowCompute(context) ? Math.min(LOW_END_CONVERSION_MAX_WORKERS, safeStandard) : safeStandard;
    }

    public static int scenePreviewMaxDim(@Nullable Context context) {
        return isLowCompute(context) ? LOW_END_SCENE_PREVIEW_MAX_DIM : STANDARD_SCENE_PREVIEW_MAX_DIM;
    }

    public static int scenePreviewFps(@Nullable Context context) {
        return isLowCompute(context) ? LOW_END_SCENE_PREVIEW_FPS : STANDARD_SCENE_PREVIEW_FPS;
    }

    public static long bakePrepareStallMs(@Nullable Context context) {
        return isLowCompute(context) ? LOW_END_BAKE_PREPARE_STALL_MS : STANDARD_BAKE_PREPARE_STALL_MS;
    }

    private static File gpuCacheFile(@Nullable Context context) {
        if (context == null) {
            return null;
        }
        final File dir = VideoWallpaperState.storageDirectory(context);
        return dir != null ? new File(dir, GPU_CACHE_FILE_NAME) : null;
    }

    @Nullable
    private static String readPersistedGpuName(@Nullable Context context) {
        final String mem = cachedGpuName;
        if (mem != null) {
            return mem;
        }
        final File file = gpuCacheFile(context);
        if (file == null || !file.isFile()) {
            return null;
        }
        final String read = SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    if (!file.isFile()) {
                        return null;
                    }
                    final String raw = SceneIo.readUtf8(file);
                    return raw != null ? raw.trim() : null;
                },
                null,
                TAG,
                "Failed to read cached GPU renderer name");
        if (read != null && !read.isEmpty()) {
            cachedGpuName = read;
        }
        return read;
    }
}
