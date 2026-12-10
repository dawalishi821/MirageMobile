package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.activity.ComponentActivity;
import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

import cn.mirage.scene.SceneConfig;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Tracks explicitly trusted Web wallpapers and gates preview, desktop-apply, and bake flows behind
 * a 5-second security confirmation dialog when a Web wallpaper has not been trusted yet.
 */
final class WebWallpaperTrust {
    private static final String PREFS_NAME = "web-wallpaper-trust";
    private static final String KEY_TRUSTED_IDS = "trusted_ids";
    private static final Object LOCK = new Object();
    private static final ActivityDialogSlot<MiuixWebTrustDialog> DIALOG_SLOT =
            new ActivityDialogSlot<>();

    private WebWallpaperTrust() {
    }

    static boolean isTrusted(@Nullable Context context, @Nullable String wallpaperId) {
        String id = normalizeId(wallpaperId);
        if (context == null || id.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            Set<String> ids = prefs(context).getStringSet(KEY_TRUSTED_IDS, null);
            return ids != null && ids.contains(id);
        }
    }

    static void trust(@Nullable Context context, @Nullable String wallpaperId) {
        String id = normalizeId(wallpaperId);
        if (context == null || id.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            SharedPreferences sp = prefs(context);
            Set<String> existing = sp.getStringSet(KEY_TRUSTED_IDS, null);
            Set<String> updated = existing != null ? new HashSet<>(existing) : new HashSet<>();
            if (updated.add(id)) {
                sp.edit().putStringSet(KEY_TRUSTED_IDS, updated).apply();
            }
        }
    }

    static void revoke(@Nullable Context context, @Nullable String wallpaperId) {
        String id = normalizeId(wallpaperId);
        if (context == null || id.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            SharedPreferences sp = prefs(context);
            Set<String> existing = sp.getStringSet(KEY_TRUSTED_IDS, null);
            if (existing == null || !existing.contains(id)) {
                return;
            }
            Set<String> updated = new HashSet<>(existing);
            updated.remove(id);
            sp.edit().putStringSet(KEY_TRUSTED_IDS, updated).apply();
        }
    }

    @MainThread
    static void confirmIfNeeded(
            @Nullable ComponentActivity activity,
            @Nullable String wallpaperType,
            @Nullable String wallpaperId,
            @Nullable String title,
            @Nullable Runnable onContinue) {
        if (onContinue == null || activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (!SceneConfig.TYPE_WEB.equalsIgnoreCase(wallpaperType == null ? "" : wallpaperType.trim())) {
            onContinue.run();
            return;
        }
        if (isTrusted(activity, wallpaperId)) {
            onContinue.run();
            return;
        }
        if (DIALOG_SLOT.isShowing(activity)) {
            return;
        }
        MiuixWebTrustDialog dialog = new MiuixWebTrustDialog(
                activity,
                title,
                () -> {
                    trust(activity.getApplicationContext(), wallpaperId);
                    onContinue.run();
                },
                onContinue);
        DIALOG_SLOT.show(activity, dialog, null);
    }

    @MainThread
    static void confirmBatchIfNeeded(
            @Nullable ComponentActivity activity,
            @Nullable List<WorkshopTasks.Downloaded> items,
            @Nullable Runnable onContinue) {
        if (onContinue == null || activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (items == null || items.isEmpty()) {
            onContinue.run();
            return;
        }
        List<WorkshopTasks.Downloaded> untrusted = new ArrayList<>();
        for (WorkshopTasks.Downloaded item : items) {
            if (item == null || item.id == null || item.id.isEmpty()) {
                continue;
            }
            String type = item.type == null ? "" : item.type.trim();
            if (SceneConfig.TYPE_WEB.equalsIgnoreCase(type) && !isTrusted(activity, item.id)) {
                untrusted.add(item);
            }
        }
        if (untrusted.isEmpty()) {
            onContinue.run();
            return;
        }
        if (untrusted.size() == 1) {
            WorkshopTasks.Downloaded only = untrusted.get(0);
            confirmIfNeeded(activity, only.type, only.id, only.title, onContinue);
            return;
        }
        if (DIALOG_SLOT.isShowing(activity)) {
            return;
        }
        String firstTitle = untrusted.get(0).title != null ? untrusted.get(0).title : untrusted.get(0).id;
        String label = AppLocale.trf(
                "「%s」等 %d 个网页壁纸",
                "\"%s\" and %d more web wallpapers",
                firstTitle,
                untrusted.size() - 1);
        MiuixWebTrustDialog dialog = new MiuixWebTrustDialog(
                activity,
                label,
                () -> {
                    Context appCtx = activity.getApplicationContext();
                    for (WorkshopTasks.Downloaded item : untrusted) {
                        trust(appCtx, item.id);
                    }
                    onContinue.run();
                },
                onContinue);
        DIALOG_SLOT.show(activity, dialog, null);
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        return (app != null ? app : context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static String normalizeId(String wallpaperId) {
        return wallpaperId == null ? "" : wallpaperId.trim();
    }
}
