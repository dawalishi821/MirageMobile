package cn.mirage.scene;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;

import androidx.core.content.ContextCompat;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/**
 * Restores OriginOS desktop blur and liquid glass effects when using third-party live wallpapers by
 * clearing the third-party {@code subType} flag in {@code Settings.Secure.wallpaper_apply_info}
 * when {@link Manifest.permission#WRITE_SECURE_SETTINGS} has been granted.
 */
public final class OriginOsBlurCompat {
    private static final String TAG = "MirageScene";
    private static final String KEY_WALLPAPER_APPLY_INFO = "wallpaper_apply_info";
    private static final String FIELD_PACKAGE_NAME = "packageName";
    private static final String FIELD_SERVICE = "service";
    private static final String FIELD_TYPE = "type";
    private static final String FIELD_SUB_TYPE = "subType";
    private static final int TYPE_LIVE_WALLPAPER = 2;
    private static final int SUB_TYPE_THIRD_PARTY = 6;
    private static final int SUB_TYPE_RESTORED = 0;
    private static final String DIR_NAME = "video-wallpaper";
    private static final String DISABLED_MARKER = "originos_blur_disabled";

    private OriginOsBlurCompat() {}

    public static boolean isOriginOsDevice() {
        return isOriginOsDevice(Build.MANUFACTURER, Build.BRAND);
    }

    static boolean isOriginOsDevice(String manufacturer, String brand) {
        final String mfg = manufacturer != null
                ? manufacturer.toLowerCase(Locale.ROOT)
                : "";
        final String brd = brand != null
                ? brand.toLowerCase(Locale.ROOT)
                : "";
        return mfg.contains("vivo")
                || mfg.contains("iqoo")
                || brd.contains("vivo")
                || brd.contains("iqoo");
    }

    public static boolean hasWriteSecureSettingsPermission(Context context) {
        if (context == null) {
            return false;
        }
        return ContextCompat.checkSelfPermission(
                context, Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean isFixEnabled(Context context) {
        final File marker = disabledMarkerFile(context);
        return marker == null || !marker.exists();
    }

    public static void setFixEnabled(Context context, boolean enabled) {
        final File marker = disabledMarkerFile(context);
        if (marker == null) {
            return;
        }
        if (enabled) {
            if (marker.exists() && !marker.delete()) {
                Log.w(TAG, "Failed to delete OriginOS blur disabled marker");
            }
            return;
        }
        final File parent = marker.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            Log.w(TAG, "Failed to create OriginOS blur marker directory");
            return;
        }
        if (!marker.exists()) {
            try {
                if (!marker.createNewFile()) {
                    Log.w(TAG, "OriginOS blur disabled marker already existed");
                }
            } catch (IOException e) {
                Log.w(TAG, "Failed to create OriginOS blur disabled marker: " + e.getMessage());
            }
        }
    }

    public static boolean restoreIfPermitted(Context context) {
        if (!isFixEnabled(context)) {
            return false;
        }
        return updateSubTypeIfPermitted(context, SUB_TYPE_THIRD_PARTY, SUB_TYPE_RESTORED);
    }

    public static boolean revertIfPermitted(Context context) {
        return updateSubTypeIfPermitted(context, SUB_TYPE_RESTORED, SUB_TYPE_THIRD_PARTY);
    }

    private static boolean updateSubTypeIfPermitted(Context context, int fromSubType, int toSubType) {
        if (context == null || !isOriginOsDevice() || !hasWriteSecureSettingsPermission(context)) {
            return false;
        }
        final ContentResolver cr = context.getContentResolver();
        if (cr == null) {
            return false;
        }
        final String raw;
        try {
            raw = Settings.Secure.getString(cr, KEY_WALLPAPER_APPLY_INFO);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to read wallpaper_apply_info: " + e.getMessage());
            return false;
        }
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        final String updated = rewriteApplyInfoSubType(
                raw, context.getPackageName(), fromSubType, toSubType);
        if (updated == null) {
            return false;
        }
        try {
            return Settings.Secure.putString(cr, KEY_WALLPAPER_APPLY_INFO, updated);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to update wallpaper_apply_info: " + e.getMessage());
            return false;
        }
    }

    static String rewriteApplyInfoIfNeeded(String rawJson, String expectedPackageName) {
        return rewriteApplyInfoSubType(
                rawJson, expectedPackageName, SUB_TYPE_THIRD_PARTY, SUB_TYPE_RESTORED);
    }

    static String rewriteApplyInfoSubType(
            String rawJson, String expectedPackageName, int fromSubType, int toSubType) {
        if (rawJson == null || rawJson.isEmpty()
                || expectedPackageName == null || expectedPackageName.isEmpty()) {
            return null;
        }
        try {
            final JSONObject obj = new JSONObject(rawJson);
            final String pkg = obj.optString(FIELD_PACKAGE_NAME, "");
            final String svc = obj.optString(FIELD_SERVICE, "");
            if (!expectedPackageName.equals(pkg)
                    && !MirageVideoWallpaperService.class.getName().equals(svc)) {
                return null;
            }
            if (obj.optInt(FIELD_TYPE, -1) != TYPE_LIVE_WALLPAPER
                    || obj.optInt(FIELD_SUB_TYPE, -1) != fromSubType) {
                return null;
            }
            obj.put(FIELD_SUB_TYPE, toSubType);
            return obj.toString();
        } catch (JSONException ignored) {
            return null;
        }
    }

    private static File disabledMarkerFile(Context context) {
        if (context == null) {
            return null;
        }
        Context storageCtx = context.createDeviceProtectedStorageContext();
        if (storageCtx == null) {
            storageCtx = context;
        }
        final File filesDir = storageCtx.getFilesDir();
        if (filesDir == null) {
            return null;
        }
        return new File(new File(filesDir, DIR_NAME), DISABLED_MARKER);
    }

    public static ContentObserver registerObserver(Context context, Handler handler) {
        if (context == null || !isOriginOsDevice()) {
            return null;
        }
        final ContentResolver cr = context.getContentResolver();
        if (cr == null) {
            return null;
        }
        final Uri uri = Settings.Secure.getUriFor(KEY_WALLPAPER_APPLY_INFO);
        if (uri == null) {
            return null;
        }
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        final ContentObserver observer = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                if (selfChange) {
                    return;
                }
                restoreIfPermitted(appCtx);
            }
        };
        try {
            cr.registerContentObserver(uri, false, observer);
            return observer;
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to register wallpaper_apply_info observer: " + e.getMessage());
            return null;
        }
    }

    public static void unregisterObserver(Context context, ContentObserver observer) {
        if (context == null || observer == null) {
            return;
        }
        final ContentResolver cr = context.getContentResolver();
        if (cr == null) {
            return;
        }
        try {
            cr.unregisterContentObserver(observer);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to unregister wallpaper_apply_info observer: " + e.getMessage());
        }
    }
}
