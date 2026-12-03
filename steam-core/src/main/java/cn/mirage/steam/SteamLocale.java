package cn.mirage.steam;

import java.util.Locale;

/** Locale helper for user-facing strings inside {@code steam-core}. */
public final class SteamLocale {
    private static volatile Locale forcedLocale = null;

    private SteamLocale() {}

    public static void setForcedLocale(Locale locale) {
        forcedLocale = locale;
    }

    public static Locale currentLocale() {
        final Locale loc = forcedLocale;
        return loc != null ? loc : Locale.getDefault();
    }

    public static boolean isEnglish() {
        final Locale loc = currentLocale();
        return loc != null && !"zh".equalsIgnoreCase(loc.getLanguage());
    }

    public static String tr(String zh, String en) {
        return isEnglish() ? en : zh;
    }

    public static String trf(String zhFmt, String enFmt, Object... args) {
        return isEnglish()
                ? String.format(Locale.US, enFmt, args)
                : String.format(Locale.SIMPLIFIED_CHINESE, zhFmt, args);
    }
}
