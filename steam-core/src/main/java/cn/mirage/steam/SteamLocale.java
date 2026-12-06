package cn.mirage.steam;

import cn.mirage.common.MirageLocale;

import java.util.Locale;

/** Locale helper for user-facing strings inside {@code steam-core}. */
public final class SteamLocale {
    private SteamLocale() {}

    public static void setForcedLocale(Locale locale) {
        MirageLocale.setForcedLocale(locale);
    }

    public static Locale currentLocale() {
        return MirageLocale.currentLocale();
    }

    public static boolean isEnglish() {
        return MirageLocale.isEnglish();
    }

    public static String tr(String zh, String en) {
        return MirageLocale.tr(zh, en);
    }

    public static String trf(String zhFmt, String enFmt, Object... args) {
        return MirageLocale.trf(zhFmt, enFmt, args);
    }
}
