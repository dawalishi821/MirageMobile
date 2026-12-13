package cn.mirage.mobilehelper;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.Log;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

import cn.mirage.scene.OriginOsBlurCompat;
import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

/**
 * Helper for granting {@link Manifest.permission#WRITE_SECURE_SETTINGS} on OriginOS devices via
 * Shizuku or Root without requiring a PC connection.
 */
final class OriginOsBlurGrantHelper {
    private static final String TAG = "MirageOriginBlur";
    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/";
    private static final long COMMAND_TIMEOUT_SECONDS = 8L;
    static final int SHIZUKU_REQUEST_CODE = 0x4D52;

    enum GrantResult {
        ALREADY_GRANTED,
        GRANTED,
        SHIZUKU_PERMISSION_REQUESTED,
        SHIZUKU_NOT_RUNNING,
        SHIZUKU_NOT_INSTALLED,
        FAILED
    }

    private OriginOsBlurGrantHelper() {
    }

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
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    static boolean hasShizukuPermission() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException | LinkageError ignored) {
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
                    } catch (RuntimeException | LinkageError e) {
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
            closeQuietly(process.getOutputStream());
            drainStreamAsync(process.getInputStream());
            drainStreamAsync(process.getErrorStream());
            if (!process.waitForTimeout(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Exception | LinkageError e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            Log.w(TAG, "Shizuku grant failed: " + e.getMessage());
            return false;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    private static boolean grantViaRoot(String packageName) {
        if (runRootCommand("pm grant " + packageName + " " + Manifest.permission.WRITE_SECURE_SETTINGS)) {
            return true;
        }
        return runRootCommand(
                "cmd package grant " + packageName + " " + Manifest.permission.WRITE_SECURE_SETTINGS);
    }

    private static boolean runRootCommand(String command) {
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            closeQuietly(process.getOutputStream());
            drainStreamAsync(process.getInputStream());
            if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    private static void drainStreamAsync(InputStream stream) {
        if (stream == null) {
            return;
        }
        Thread drainer = new Thread(() -> {
            byte[] buffer = new byte[1024];
            try {
                while (stream.read(buffer) != -1) {
                    // Discard process output to avoid blocking on a full pipe buffer.
                }
            } catch (IOException | RuntimeException ignored) {
                // Best-effort pipe drain.
            } finally {
                closeQuietly(stream);
            }
        }, "mirage-grant-drain");
        drainer.setDaemon(true);
        drainer.start();
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException | RuntimeException ignored) {
            // Best-effort close.
        }
    }
}
