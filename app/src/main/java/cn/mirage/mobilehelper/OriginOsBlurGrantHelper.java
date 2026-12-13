//
//  OriginOsBlurGrantHelper.java
//  MirageMobile
//
//  Created by Mirage on 2026/12/13.
//

package cn.mirage.mobilehelper;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

import cn.mirage.scene.OriginOsBlurCompat;
import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

final class OriginOsBlurGrantHelper {
    private static final String TAG = "MirageOriginBlur";
    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/";
    static final int SHIZUKU_REQUEST_CODE = 0x4D52;

    enum GrantResult {
        ALREADY_GRANTED,
        GRANTED,
        SHIZUKU_PERMISSION_REQUESTED,
        SHIZUKU_NOT_RUNNING,
        SHIZUKU_NOT_INSTALLED,
        FAILED
    }

    private OriginOsBlurGrantHelper() {}

    static boolean isShizukuInstalled(Context context) {
        if (context == null) {
            return false;
        }
        try {
            context.getPackageManager().getPackageInfo(SHIZUKU_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            return false;
        }
    }

    static boolean isShizukuRunning() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean hasShizukuPermission() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static Intent createOpenShizukuIntent(Context context) {
        if (context == null) {
            return null;
        }
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(SHIZUKU_PACKAGE);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return launch;
        }
        return new Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_DOWNLOAD_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static GrantResult grantPermissionSync(Context context, boolean allowShizukuRequest) {
        if (context == null) {
            return GrantResult.FAILED;
        }
        if (OriginOsBlurCompat.hasWriteSecureSettingsPermission(context)) {
            return GrantResult.ALREADY_GRANTED;
        }
        final String pkg = context.getPackageName();
        final boolean shizukuRunning = isShizukuRunning();
        if (shizukuRunning) {
            if (!hasShizukuPermission()) {
                if (allowShizukuRequest) {
                    try {
                        Shizuku.requestPermission(SHIZUKU_REQUEST_CODE);
                        return GrantResult.SHIZUKU_PERMISSION_REQUESTED;
                    } catch (Throwable e) {
                        Log.w(TAG, "Shizuku requestPermission failed: " + e.getMessage());
                    }
                }
                return GrantResult.FAILED;
            }
            if (grantViaShizuku(pkg) && OriginOsBlurCompat.hasWriteSecureSettingsPermission(context)) {
                return GrantResult.GRANTED;
            }
        }
        if (grantViaRoot(pkg) && OriginOsBlurCompat.hasWriteSecureSettingsPermission(context)) {
            return GrantResult.GRANTED;
        }
        if (shizukuRunning) {
            return GrantResult.FAILED;
        }
        if (isShizukuInstalled(context)) {
            return GrantResult.SHIZUKU_NOT_RUNNING;
        }
        return GrantResult.SHIZUKU_NOT_INSTALLED;
    }

    private static boolean grantViaShizuku(String packageName) {
        if (runShizukuCommand(new String[]{
                "pm", "grant", packageName, Manifest.permission.WRITE_SECURE_SETTINGS
        })) {
            return true;
        }
        return runShizukuCommand(new String[]{
                "cmd", "package", "grant", packageName, Manifest.permission.WRITE_SECURE_SETTINGS
        });
    }

    private static boolean runShizukuCommand(String[] cmd) {
        ShizukuRemoteProcess process = null;
        try {
            final Method newProcess = Shizuku.class.getDeclaredMethod(
                    "newProcess", String[].class, String[].class, String.class);
            newProcess.setAccessible(true);
            process = (ShizukuRemoteProcess) newProcess.invoke(null, cmd, null, null);
            if (process == null) {
                return false;
            }
            if (!process.waitForTimeout(8L, TimeUnit.SECONDS)) {
                process.destroy();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Throwable e) {
            Log.w(TAG, "Shizuku grant failed: " + e.getMessage());
            return false;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    private static boolean grantViaRoot(String packageName) {
        Process process = null;
        try {
            process = new ProcessBuilder(
                    "su",
                    "-c",
                    "pm grant " + packageName + " " + Manifest.permission.WRITE_SECURE_SETTINGS)
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(8L, TimeUnit.SECONDS)) {
                process.destroy();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }
}
