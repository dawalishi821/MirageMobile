package cn.mirage.mobilehelper;

import androidx.annotation.Nullable;
import cn.mirage.steam.DirectWorkshopDownload;
import java.util.List;

final class DirectWorkshopNative {
    private DirectWorkshopNative() {}

    static boolean isConfigured() {
        if (!BuildConfig.DIRECT_WORKSHOP_CONFIGURED) {
            return false;
        }
        try {
            SceneNativeLibrary.load();
            return nativeConfigured();
        } catch (LinkageError ignored) {
            return false;
        }
    }

    @Nullable
    static DirectWorkshopDownload.Configuration loadConfiguration() {
        if (!BuildConfig.DIRECT_WORKSHOP_CONFIGURED) {
            return null;
        }
        final String[] raw;
        try {
            SceneNativeLibrary.load();
            raw = nativeLoadConfig();
        } catch (LinkageError ignored) {
            return null;
        }
        if (raw == null || raw.length != 2 || raw[0] == null || raw[0].isEmpty()
                || raw[1] == null || raw[1].isEmpty()) {
            return null;
        }
        return new DirectWorkshopDownload.Configuration(raw[0], List.of(raw[1].split(",")));
    }

    private static native boolean nativeConfigured();
    private static native String[] nativeLoadConfig();
}
