package cn.mirage.common;

import java.util.Locale;

/**
 * Process-wide locale selection shared across {@code app}, {@code scene-engine}, and
 * {@code steam-core} so all modules resolve user-facing language consistently.
 */
public final class MirageLocale {
    private static volatile Locale forcedLocale = null;

    private MirageLocale() {}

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

    public static String normalizeTag(String raw) {
        if (raw == null) {
            return "";
        }
        final String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("zh")) {
            return "zh";
        }
        if (lower.startsWith("en")) {
            return "en";
        }
        return "";
    }
}
