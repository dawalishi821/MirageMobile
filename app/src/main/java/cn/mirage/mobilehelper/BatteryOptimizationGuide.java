package cn.mirage.mobilehelper;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

/**
 * Shared helper for querying, opening, and onboarding Android battery-optimization exemption so
 * live wallpapers, background downloads, and LAN transfers are not killed by aggressive OEM power
 * managers.
 */
final class BatteryOptimizationGuide {
    private static final String PREFS_NAME = "battery-optimization-guide";
    private static final String KEY_LAUNCH_PROMPTED = "launch_prompted";
    private static final Object LOCK = new Object();
    private static final ActivityDialogSlot<MiuixDialog> DIALOG_SLOT = new ActivityDialogSlot<>();

    private BatteryOptimizationGuide() {
    }

    static boolean isIgnoringBatteryOptimizations(@Nullable Context context) {
        if (context == null) {
            return false;
        }
        try {
            PowerManager pm = context.getSystemService(PowerManager.class);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean hasPromptedOnLaunch(@Nullable Context context) {
        if (context == null) {
            return false;
        }
        synchronized (LOCK) {
            return prefs(context).getBoolean(KEY_LAUNCH_PROMPTED, false);
        }
    }

    static void markPromptedOnLaunch(@Nullable Context context) {
        if (context == null) {
            return;
        }
        synchronized (LOCK) {
            prefs(context).edit().putBoolean(KEY_LAUNCH_PROMPTED, true).apply();
        }
    }

    /** Pure decision helper for unit testing launch prompt eligibility. */
    static boolean shouldPromptOnLaunch(
            boolean consentDecided,
            boolean alreadyIgnoring,
            boolean alreadyPrompted) {
        return consentDecided && !alreadyIgnoring && !alreadyPrompted;
    }

    /**
     * Prompts the user once after first-launch consent completes if battery optimization is still
     * restricting background execution.
     */
    @MainThread
    @Nullable
    static MiuixDialog maybeShowOnLaunch(@Nullable ComponentActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        if (!shouldPromptOnLaunch(
                WorkshopConsent.hasDecided(activity),
                isIgnoringBatteryOptimizations(activity),
                hasPromptedOnLaunch(activity))) {
            return null;
        }
        MiuixDialog existing = DIALOG_SLOT.current(activity);
        if (existing != null) {
            return existing;
        }
        Context appContext = activity.getApplicationContext();
        MiuixDialog dialog = new MiuixDialog(activity)
                .title(AppLocale.tr("允许后台高耗电运行", "Allow Background Running"))
                .message(AppLocale.tr(
                        "为防止动态壁纸渲染、后台下载和局域网互传在切到后台或锁屏后被系统清理，建议允许 Mirage 忽略电池优化（后台高耗电 / 无限制）。\n\n"
                                + "小米、荣耀、OPPO、vivo、华为等机型若系统弹窗未完全放行，也可在系统电池设置中设为「无限制」或「允许后台高耗电」，后续随时可在「动态壁纸设置」中调整。",
                        "To keep live wallpapers, background downloads, and LAN transfers running reliably "
                                + "after switching apps or locking the screen, we recommend allowing Mirage to "
                                + "ignore battery optimizations (Unrestricted background usage).\n\n"
                                + "On Xiaomi, Honor, OPPO, vivo, or Huawei devices, you may also need to allow "
                                + "unrestricted background activity in system battery settings. You can change "
                                + "this anytime in Live Wallpaper Settings."))
                .positive(AppLocale.tr("去开启", "Enable Now"), () -> {
                    markPromptedOnLaunch(appContext);
                    openSettings(activity);
                })
                .negative(AppLocale.tr("暂不开启", "Not Now"), () -> markPromptedOnLaunch(appContext));
        DIALOG_SLOT.show(activity, dialog, () -> {
            if (!activity.isChangingConfigurations()) {
                markPromptedOnLaunch(appContext);
            }
        });
        return dialog;
    }

    /**
     * Explicit user-triggered request to exempt Mirage from background battery restrictions,
     * falling back through system settings screens if the one-tap system dialog is unavailable.
     */
    @SuppressLint("BatteryLife")
    static void openSettings(@Nullable Context context) {
        if (context == null) {
            return;
        }
        String packageName = context.getPackageName();
        if (!isIgnoringBatteryOptimizations(context)) {
            Intent oneTapIntent = prepareSettingsIntent(
                    context,
                    new Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.fromParts("package", packageName, null)));
            try {
                context.startActivity(oneTapIntent);
                return;
            } catch (RuntimeException ignored) {
                // Fall back to the system battery-optimization list below.
            }
        }
        Intent ignoreListIntent = prepareSettingsIntent(
                context,
                new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        try {
            context.startActivity(ignoreListIntent);
            showToast(context, AppLocale.tr(
                    "请在列表中找到 Mirage 并设为「无限制」或允许后台高耗电",
                    "Find Mirage in the list and set battery usage to \"Unrestricted\""));
            return;
        } catch (RuntimeException ignored) {
            // Fall back to app details settings below.
        }
        try {
            Intent detailsIntent = prepareSettingsIntent(
                    context,
                    new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null)));
            context.startActivity(detailsIntent);
            showToast(context, AppLocale.tr(
                    "请在「应用耗电管理 / 电池」中设为允许后台高耗电或无限制",
                    "Set battery usage to Unrestricted in App info > Battery"));
        } catch (RuntimeException ignored) {
            showToast(context, AppLocale.tr(
                    "无法打开系统电池设置，请手动在系统设置中允许 Mirage 后台高耗电运行",
                    "Unable to open battery settings; manually allow unrestricted background usage for Mirage"));
        }
    }

    private static Intent prepareSettingsIntent(Context context, Intent intent) {
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        return intent;
    }

    private static void showToast(Context context, String message) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        return (app != null ? app : context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
