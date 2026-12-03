package cn.mirage.scene;

import android.content.ContentResolver;
import android.content.Context;
import android.content.IntentFilter;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import java.util.Locale;
import java.util.function.IntSupplier;

/**
 * Detects Android power-saving mode across AOSP and Chinese OEM ROMs (MIUI/HyperOS and
 * Huawei/Honor EMUI/MagicOS), which may toggle proprietary power-save settings without updating
 * {@link PowerManager#isPowerSaveMode()}.
 */
final class OemPowerSaveDetector {
    static final String ACTION_HUAWEI_POWER_MODE_CHANGED =
            "huawei.intent.action.POWER_MODE_CHANGED_ACTION";
    static final String ACTION_MIUI_POWER_SAVE_MODE_CHANGED =
            "miui.intent.action.POWER_SAVE_MODE_CHANGED";
    static final String SETTING_HUAWEI_SMART_MODE = "SmartModeStatus";
    static final String SETTING_MIUI_POWER_SAVE = "POWER_SAVE_MODE_OPEN";

    static final int HUAWEI_SMART_MODE_POWER_SAVE = 4;
    static final int MIUI_POWER_SAVE_ENABLED = 1;

    private OemPowerSaveDetector() {}

    static boolean isPowerSaveMode(Context context, PowerManager powerManager) {
        final boolean systemPowerSave = powerManager != null && powerManager.isPowerSaveMode();
        final ContentResolver cr = context != null ? context.getContentResolver() : null;
        return isPowerSaveMode(
                Build.MANUFACTURER,
                Build.BRAND,
                systemPowerSave,
                () -> readSystemInt(cr, SETTING_HUAWEI_SMART_MODE),
                () -> readSystemInt(cr, SETTING_MIUI_POWER_SAVE));
    }

    static boolean isPowerSaveMode(
            String manufacturer,
            String brand,
            boolean systemPowerSave,
            IntSupplier huaweiSmartMode,
            IntSupplier miuiPowerSave) {
        if (systemPowerSave) {
            return true;
        }
        final String normMfg = manufacturer != null ? manufacturer.toLowerCase(Locale.ROOT) : "";
        final String normBrand = brand != null ? brand.toLowerCase(Locale.ROOT) : "";
        if (containsAny(normMfg, normBrand, "xiaomi", "redmi", "poco")) {
            return miuiPowerSave != null && miuiPowerSave.getAsInt() == MIUI_POWER_SAVE_ENABLED;
        }
        if (containsAny(normMfg, normBrand, "huawei", "honor")) {
            return huaweiSmartMode != null
                    && huaweiSmartMode.getAsInt() == HUAWEI_SMART_MODE_POWER_SAVE;
        }
        return false;
    }

    static boolean isOemReceiverNeeded() {
        return isOemReceiverNeeded(Build.MANUFACTURER, Build.BRAND);
    }

    static boolean isOemReceiverNeeded(String manufacturer, String brand) {
        return isXiaomiFamily(manufacturer, brand) || isHuaweiFamily(manufacturer, brand);
    }

    static boolean isKnownOemPowerAction(String action) {
        return ACTION_HUAWEI_POWER_MODE_CHANGED.equals(action)
                || ACTION_MIUI_POWER_SAVE_MODE_CHANGED.equals(action);
    }

    static boolean isOemSettingPowerSaveActive(Context context) {
        return isPowerSaveMode(context, null);
    }

    static IntentFilter createOemIntentFilter() {
        final IntentFilter filter = new IntentFilter();
        if (isXiaomiFamily(Build.MANUFACTURER, Build.BRAND)) {
            filter.addAction(ACTION_MIUI_POWER_SAVE_MODE_CHANGED);
        }
        if (isHuaweiFamily(Build.MANUFACTURER, Build.BRAND)) {
            filter.addAction(ACTION_HUAWEI_POWER_MODE_CHANGED);
        }
        return filter;
    }

    private static boolean isXiaomiFamily(String manufacturer, String brand) {
        final String normMfg = manufacturer != null ? manufacturer.toLowerCase(Locale.ROOT) : "";
        final String normBrand = brand != null ? brand.toLowerCase(Locale.ROOT) : "";
        return containsAny(normMfg, normBrand, "xiaomi", "redmi", "poco");
    }

    private static boolean isHuaweiFamily(String manufacturer, String brand) {
        final String normMfg = manufacturer != null ? manufacturer.toLowerCase(Locale.ROOT) : "";
        final String normBrand = brand != null ? brand.toLowerCase(Locale.ROOT) : "";
        return containsAny(normMfg, normBrand, "huawei", "honor");
    }

    private static boolean containsAny(String a, String b, String... tokens) {
        for (String token : tokens) {
            if (a.contains(token) || b.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static int readSystemInt(ContentResolver cr, String key) {
        if (cr == null) {
            return 0;
        }
        try {
            return Settings.System.getInt(cr, key, 0);
        } catch (RuntimeException ignored) {
            return 0;
        }
    }
}
