package cn.mirage.mobilehelper;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Helper for detecting MagicOS 10 dynamic-wallpaper transparency support and guiding users to enable
 * the built-in system "Dynamic wallpaper transparency" setting without Shizuku or Root.
 */
final class MagicOsBlurGuide {
    static final String KEY_DYNAMIC_TRANSPARENCY_SWITCH = "config_dynamic_transparency_switch";
    private static final String PREFS_NAME = "magic-os-blur-guide";
    private static final String KEY_LAUNCH_PROMPTED = "launch_prompted";
    private static final String HNEXT_PACKAGE = "androidhnext";
    private static final String RES_DYNAMIC_WALLPAPER_WINDOW_BLUR_TYPE =
            "config_dynamic_wallpaper_window_blur_type";
    private static final int WINDOW_BLUR_TYPE_DYNAMIC_TRANSPARENT = 2;
    private static final Object LOCK = new Object();
    private static final ActivityDialogSlot<MiuixDialog> DIALOG_SLOT = new ActivityDialogSlot<>();

    enum State {
        UNSUPPORTED,
        DISABLED,
        ENABLED
    }

    private MagicOsBlurGuide() {
    }

    static boolean isMagicOsDevice() {
        return isMagicOsDevice(Build.MANUFACTURER, Build.BRAND);
    }

    static boolean isMagicOsDevice(@Nullable String manufacturer, @Nullable String brand) {
        String mfg = manufacturer != null ? manufacturer.toLowerCase(Locale.ROOT) : "";
        String brd = brand != null ? brand.toLowerCase(Locale.ROOT) : "";
        return mfg.contains("honor") || brd.contains("honor");
    }

    static State resolveState(boolean isMagicOs, int windowBlurType, int dynamicSwitchValue) {
        if (!isMagicOs) {
            return State.UNSUPPORTED;
        }
        if (windowBlurType >= 0 && windowBlurType != WINDOW_BLUR_TYPE_DYNAMIC_TRANSPARENT) {
            return State.UNSUPPORTED;
        }
        if (dynamicSwitchValue == 1) {
            return State.ENABLED;
        }
        if (windowBlurType == WINDOW_BLUR_TYPE_DYNAMIC_TRANSPARENT || dynamicSwitchValue == 0) {
            return State.DISABLED;
        }
        return State.UNSUPPORTED;
    }

    static State resolveState(@Nullable Context context) {
        if (context == null || !isMagicOsDevice()) {
            return State.UNSUPPORTED;
        }
        return resolveState(true, readWindowBlurType(context), readDynamicTransparencySwitch(context));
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
            State state,
            boolean alreadyPrompted) {
        return consentDecided && state == State.DISABLED && !alreadyPrompted;
    }

    /**
     * Prompts the user once after first-launch consent completes if this MagicOS device supports
     * dynamic-wallpaper transparency but the system switch is currently off.
     */
    @MainThread
    @Nullable
    static MiuixDialog maybeShowOnLaunch(@Nullable ComponentActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        if (!shouldPromptOnLaunch(
                WorkshopConsent.hasDecided(activity),
                resolveState(activity),
                hasPromptedOnLaunch(activity))) {
            return null;
        }
        MiuixDialog existing = DIALOG_SLOT.current(activity);
        if (existing != null) {
            return existing;
        }
        Context appContext = activity.getApplicationContext();
        MiuixDialog dialog = createGuideDialog(activity, () -> markPromptedOnLaunch(appContext));
        DIALOG_SLOT.show(activity, dialog, () -> {
            if (!activity.isChangingConfigurations()) {
                markPromptedOnLaunch(appContext);
            }
        });
        return dialog;
    }

    // Private Honor framework package (`androidhnext`) has no compile-time R constants.
    @SuppressLint("DiscouragedApi")
    private static int readWindowBlurType(Context context) {
        try {
            Resources res = context.getResources();
            if (res == null) {
                return -1;
            }
            int id = res.getIdentifier(RES_DYNAMIC_WALLPAPER_WINDOW_BLUR_TYPE, "integer", HNEXT_PACKAGE);
            if (id == 0) {
                return -1;
            }
            return res.getInteger(id);
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    private static int readDynamicTransparencySwitch(Context context) {
        try {
            return Settings.System.getInt(context.getContentResolver(), KEY_DYNAMIC_TRANSPARENCY_SWITCH, -1);
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    static String rowTitle() {
        return AppLocale.tr("MagicOS 桌面通透与模糊", "MagicOS Desktop Blur & Glass");
    }

    static String rowRightText(State state) {
        return state == State.ENABLED
                ? AppLocale.tr("已开启", "Enabled")
                : AppLocale.tr("去开启", "How to Enable");
    }

    static String rowSummary(State state) {
        if (state == State.ENABLED) {
            return AppLocale.tr(
                    "已开启系统「动态壁纸通透」，使用动态壁纸时保持桌面实时模糊与液态玻璃质感"
                            + "（勿选翻页/方盒翻页特效）",
                    "System \"Dynamic wallpaper transparency\" is on; desktop live blur & glass "
                            + "stay active (avoid Page/Box transitions)");
        }
        return AppLocale.tr(
                "动态壁纸下桌面卡片或图标失去模糊/液态玻璃质感？点击查看系统「动态壁纸通透」开启指引",
                "Desktop cards or icons lost blur/glass with live wallpapers? Tap for steps to "
                        + "enable \"Dynamic wallpaper transparency\"");
    }

    static MiuixDialog createGuideDialog(ComponentActivity activity) {
        return createGuideDialog(activity, null);
    }

    private static MiuixDialog createGuideDialog(
            ComponentActivity activity,
            @Nullable Runnable onAction) {
        String zhMessage = "在 MagicOS 10 上应用动态壁纸后，系统默认会关闭桌面通透效果，导致卡片、文件夹与图标"
                + "失去实时模糊和液态玻璃质感。\n\n"
                + "无需电脑或 Root，按以下步骤开启即可恢复：\n"
                + "1. 在桌面双指捏合 →「桌面设置」→「更多设置」→「通透模式」（或打开系统「设置 → 桌面和个性化 "
                + "→ 桌面设置 → 通透模式」）。\n"
                + "2. 开启「动态壁纸通透」开关。\n\n"
                + "注意：桌面切换效果请勿使用「翻页」或「方盒」，否则系统会自动禁用动态壁纸下的实时模糊。";
        String enMessage = "On MagicOS 10, applying a live wallpaper turns off desktop transparency by "
                + "default, causing desktop cards, folders, and icons to lose real-time blur and "
                + "liquid glass effects.\n\n"
                + "No PC or Root is needed — enable the built-in setting:\n"
                + "1. Pinch on the home screen → Home settings → More settings → Transparency mode "
                + "(or open System Settings → Home screen & style → Home settings → Transparency mode).\n"
                + "2. Turn on \"Dynamic wallpaper transparency\".\n\n"
                + "Note: Avoid using \"Page\" or \"Box\" home screen transition effects, as the "
                + "system automatically disables real-time blur for live wallpapers under those modes.";
        return new MiuixDialog(activity)
                .title(rowTitle())
                .message(AppLocale.tr(zhMessage, enMessage))
                .positive(AppLocale.tr("打开系统设置", "Open Settings"), () -> {
                    if (onAction != null) {
                        onAction.run();
                    }
                    openSystemSettings(activity);
                })
                .negative(AppLocale.tr("知道了", "Got It"), onAction);
    }

    static void openSystemSettings(@Nullable Context context) {
        if (context == null) {
            return;
        }
        Intent intent = new Intent(Settings.ACTION_SETTINGS);
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        try {
            context.startActivity(intent);
        } catch (RuntimeException ignored) {
            Toast.makeText(
                    context,
                    AppLocale.tr(
                            "无法自动打开系统设置，请手动前往系统「设置 → 桌面和个性化 → 桌面设置 → 通透模式」开启",
                            "Unable to open System Settings; please open Home settings → "
                                    + "Transparency mode manually"),
                    Toast.LENGTH_LONG).show();
        }
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        return (app != null ? app : context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
