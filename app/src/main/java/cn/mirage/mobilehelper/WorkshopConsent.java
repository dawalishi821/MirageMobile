package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.activity.ComponentActivity;
import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

/**
 * Manages the user's opt-in consent for Steam Workshop features (Workshop browsing, Subscriptions,
 * Steam sign-in, and sign-in-free Workshop downloads). Until the user explicitly accepts, all
 * Workshop network calls and entry points remain disabled while local wallpaper and peer/official
 * transfer features work normally.
 */
final class WorkshopConsent {
    private static final String PREFS_NAME = "workshop-consent";
    private static final String KEY_DECIDED = "decided";
    private static final String KEY_ENABLED = "enabled";
    private static final Object LOCK = new Object();
    private static final ActivityDialogSlot<MiuixDialog> DIALOG_SLOT = new ActivityDialogSlot<>();

    private WorkshopConsent() {
    }

    static boolean hasDecided(@Nullable Context context) {
        if (context == null) {
            return false;
        }
        synchronized (LOCK) {
            return prefs(context).getBoolean(KEY_DECIDED, false);
        }
    }

    static boolean isEnabled(@Nullable Context context) {
        if (context == null) {
            return false;
        }
        synchronized (LOCK) {
            SharedPreferences sp = prefs(context);
            return sp.getBoolean(KEY_DECIDED, false) && sp.getBoolean(KEY_ENABLED, false);
        }
    }

    static void setEnabled(@Nullable Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        synchronized (LOCK) {
            prefs(context)
                    .edit()
                    .putBoolean(KEY_DECIDED, true)
                    .putBoolean(KEY_ENABLED, enabled)
                    .apply();
        }
    }

    @MainThread
    @Nullable
    static MiuixDialog showDialog(
            @Nullable ComponentActivity activity,
            boolean firstLaunch,
            @Nullable Runnable onAgree,
            @Nullable Runnable onDecline) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        MiuixDialog existing = DIALOG_SLOT.current(activity);
        if (existing != null) {
            return existing;
        }
        MiuixDialog dialog = new MiuixDialog(activity)
                .title(AppLocale.tr("创意工坊功能使用提示", "Steam Workshop Notice"))
                .message(AppLocale.tr(
                        "创意工坊功能会联网获取 Steam 社区的第三方壁纸资源，并可能涉及 Steam 账号登录与订阅同步。"
                                + "所有工坊作品版权归原作者所有，Mirage 仅提供客户端工具，不托管也不对第三方内容负责。\n\n"
                                + "不同意将禁用工坊浏览、订阅、Steam 登录及免登录工坊下载；"
                                + "其他本地壁纸与设备互传功能不受影响。",
                        "Steam Workshop connects online to browse third-party wallpapers from the Steam "
                                + "community and may involve Steam sign-in and subscription sync. All Workshop "
                                + "items remain the copyright of their original creators; Mirage is a client "
                                + "tool only and does not host or assume responsibility for third-party content.\n\n"
                                + "Declining disables Workshop browsing, Subscriptions, Steam sign-in, and "
                                + "sign-in-free Workshop downloads. Local wallpapers, live wallpapers, and "
                                + "device transfer continue to work normally."))
                .positive(AppLocale.tr("同意并启用", "Agree & Enable"), () -> {
                    setEnabled(activity.getApplicationContext(), true);
                    if (onAgree != null) {
                        onAgree.run();
                    }
                })
                .negative(
                        firstLaunch
                                ? AppLocale.tr("不同意，仅用本地功能", "Decline, Local Only")
                                : AppLocale.tr("取消", "Cancel"),
                        () -> {
                            if (firstLaunch) {
                                setEnabled(activity.getApplicationContext(), false);
                            }
                            if (onDecline != null) {
                                onDecline.run();
                            }
                        });
        if (firstLaunch) {
            dialog.setCancelable(false);
            dialog.setCanceledOnTouchOutside(false);
        }
        DIALOG_SLOT.show(activity, dialog, null);
        return dialog;
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        return (app != null ? app : context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
