package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import androidx.activity.ComponentActivity;
import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

import cn.mirage.scene.OriginOsBlurCompat;

/**
 * One-time launch prompt guiding OriginOS (vivo / iQOO) users to enable the desktop blur fix in
 * {@link VideoWallpaperAdvancedSettingsActivity} and re-apply Mirage as the system wallpaper.
 */
final class OriginOsBlurGuide {
    private static final String PREFS_NAME = "origin-os-blur-guide";
    private static final String KEY_LAUNCH_PROMPTED = "launch_prompted";
    private static final Object LOCK = new Object();
    private static final ActivityDialogSlot<MiuixDialog> DIALOG_SLOT = new ActivityDialogSlot<>();

    private OriginOsBlurGuide() {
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

    static boolean shouldPromptOnLaunch(
            boolean consentDecided,
            boolean isOriginOs,
            boolean alreadyEnabled,
            boolean alreadyPrompted) {
        return consentDecided && isOriginOs && !alreadyEnabled && !alreadyPrompted;
    }

    /**
     * Prompts the user once after first-launch consent completes on OriginOS devices if the desktop
     * blur fix is not yet enabled.
     */
    @MainThread
    @Nullable
    static MiuixDialog maybeShowOnLaunch(@Nullable ComponentActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        boolean enabled = OriginOsBlurCompat.hasWriteSecureSettingsPermission(activity)
                && OriginOsBlurCompat.isFixEnabled(activity);
        if (!shouldPromptOnLaunch(
                WorkshopConsent.hasDecided(activity),
                OriginOsBlurCompat.isOriginOsDevice(),
                enabled,
                hasPromptedOnLaunch(activity))) {
            return null;
        }
        MiuixDialog existing = DIALOG_SLOT.current(activity);
        if (existing != null) {
            return existing;
        }
        Context appContext = activity.getApplicationContext();
        String zhMessage = "在 OriginOS 上应用动态壁纸后，系统默认会关闭桌面通透效果，导致卡片、文件夹与图标"
                + "失去实时模糊和液态玻璃质感。按以下步骤开启即可恢复：\n\n"
                + "你可以在「动态壁纸设置 → 高级 → OriginOS 桌面质感修复」中通过 Shizuku 或 Root "
                + "一键开启修复（无需电脑）。\n\n"
                + "注意：在 OriginOS 上开启或关闭该开关后，可能需重新将 Mirage 设为系统壁纸一次才能生效。";
        String enMessage = "On OriginOS, applying a live wallpaper turns off desktop transparency "
                + "by default, causing desktop cards, folders, and icons to lose real-time blur "
                + "and liquid glass effects. Follow these steps to restore it:\n\n"
                + "Enable \"OriginOS Desktop Blur Fix\" in Live Wallpaper Settings → Advanced "
                + "via Shizuku or Root (no PC required).\n\n"
                + "Note: After toggling the fix on OriginOS, you may need to re-apply Mirage as "
                + "the system wallpaper once for changes to take effect.";
        MiuixDialog dialog = new MiuixDialog(activity)
                .title(AppLocale.tr("OriginOS 桌面质感修复", "OriginOS Desktop Blur Fix"))
                .message(AppLocale.tr(zhMessage, enMessage))
                .positive(AppLocale.tr("前往修改", "Go to Settings"), () -> {
                    markPromptedOnLaunch(appContext);
                    activity.startActivity(
                            new Intent(activity, VideoWallpaperAdvancedSettingsActivity.class));
                })
                .negative(AppLocale.tr("知道了", "Got It"), () -> markPromptedOnLaunch(appContext));
        DIALOG_SLOT.show(activity, dialog, () -> {
            if (!activity.isChangingConfigurations()) {
                markPromptedOnLaunch(appContext);
            }
        });
        return dialog;
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        return (app != null ? app : context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
