package cn.mirage.scene;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.zip.ZipFile;

/**
 * Checks whether the current process ABI, device GPU, and installed APK support running Mirage
 * scenes. Does not call {@code System.loadLibrary} so the UI process avoids loading
 * {@code libmirage_scene.so}.
 */
public final class SceneEngineSupport {
    private static final String ENGINE_LIB_NAME = "libmirage_scene.so";
    private static final String ENGINE_APK_PATH = "lib/arm64-v8a/" + ENGINE_LIB_NAME;
    private static final int    VULKAN_1_1      = 0x401000;

    private static volatile Boolean sSupported;

    private SceneEngineSupport() {}

    public static boolean isSupported(Context context) {
        if (context == null) {
            return false;
        }
        final Boolean cached = sSupported;
        if (cached != null) {
            return cached;
        }
        final boolean supported = computeSupport(context);
        sSupported = supported;
        return supported;
    }

    /** MediaPlayer + SurfaceTexture + GLES20 video wallpapers are supported on minSdk 29+. */
    public static boolean isVideoSupported() {
        return true;
    }

    public static boolean isWebSupported(Context context) {
        if (context == null) {
            return false;
        }
        final PackageManager pm = context.getPackageManager();
        return pm != null && pm.hasSystemFeature(PackageManager.FEATURE_WEBVIEW);
    }

    public static boolean isAnyWallpaperSupported(Context context) {
        return isVideoSupported() || isWebSupported(context) || isSupported(context);
    }

    private static boolean computeSupport(Context context) {
        final ApplicationInfo ai = context != null ? context.getApplicationInfo() : null;
        if (ai == null || !isRunningArm64Process(ai)) {
            return false;
        }
        final PackageManager pm = context.getPackageManager();
        if (pm == null || !pm.hasSystemFeature(
                PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_1_1)) {
            return false;
        }
        if (ai.nativeLibraryDir != null && new File(ai.nativeLibraryDir, ENGINE_LIB_NAME).isFile()) {
            return true;
        }
        for (String apkPath : SceneAssets.apkPaths(ai)) {
            try (ZipFile zf = new ZipFile(apkPath)) {
                if (zf.getEntry(ENGINE_APK_PATH) != null) {
                    return true;
                }
            } catch (IOException ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
        }
        return false;
    }

    /**
     * Verifies the ACTUAL running process ABI is arm64-v8a (not merely listed in
     * {@code Build.SUPPORTED_ABIS}), preventing false positives on x86_64 devices with ARM
     * binary translation running a universal APK whose primary ABI is x86_64.
     */
    static boolean isRunningArm64Process(ApplicationInfo ai) {
        return isRunningArm64Process(ai, Process.is64Bit(), System.getProperty("os.arch"));
    }

    static boolean isRunningArm64Process(ApplicationInfo ai, boolean is64Bit, String osArch) {
        if (!is64Bit) {
            return false;
        }
        final String nativeDir = ai != null ? ai.nativeLibraryDir : null;
        if (nativeDir != null && !nativeDir.isEmpty()) {
            final String lowerDir = nativeDir.toLowerCase(Locale.US);
            if (lowerDir.endsWith("/x86_64") || lowerDir.endsWith("/x86")
                    || lowerDir.endsWith("/arm") || lowerDir.endsWith("/armeabi-v7a")) {
                return false;
            }
            if (lowerDir.endsWith("/arm64") || lowerDir.endsWith("/arm64-v8a")) {
                return true;
            }
        }
        if (osArch != null && !osArch.isEmpty()) {
            final String lowerArch = osArch.toLowerCase(Locale.US);
            return lowerArch.contains("aarch64") || lowerArch.contains("arm64");
        }
        final String[] abis = Build.SUPPORTED_64_BIT_ABIS;
        return abis != null && abis.length > 0 && "arm64-v8a".equals(abis[0]);
    }
}
