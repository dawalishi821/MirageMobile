package cn.mirage.scene;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.Configuration;
import android.os.LocaleList;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Locale;

/**
 * Locale helper and cross-process language persistence for {@code scene-engine}
 * ({@code :scene} and {@code :scene_bake} run outside {@code AppCompatActivity}).
 */
public final class SceneLocale {
    private static final String TAG = "MirageScene";
    private static final String LOCALE_DIR = "scene-engine";
    private static final String LOCALE_FILE = "locale.txt";
    private static volatile Locale forcedLocale = null;

    private SceneLocale() {}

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

    public static String loadLanguageTag(Context context) {
        final File file = localeFile(context);
        if (file == null || !file.isFile() || Files.isSymbolicLink(file.toPath())) {
            return "";
        }
        try {
            return normalizeTag(SceneIo.readUtf8(file, 64));
        } catch (IOException ignored) {
            return "";
        }
    }

    public static void saveLanguageTag(Context context, String tag) {
        final String normalized = normalizeTag(tag);
        forcedLocale = normalized.isEmpty() ? null : Locale.forLanguageTag(normalized);
        final File file = localeFile(context);
        if (file == null) {
            return;
        }
        final File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            return;
        }
        SceneIo.writeAtomicUtf8(file, normalized, TAG, "save locale");
    }

    public static void syncFromContext(Context context) {
        syncFromContext(context, null);
    }

    public static void syncFromContext(Context context, Configuration overrideConfig) {
        if (context == null) {
            return;
        }
        final String saved = loadLanguageTag(context);
        if (!saved.isEmpty()) {
            forcedLocale = Locale.forLanguageTag(saved);
            return;
        }
        Configuration cfg = overrideConfig;
        if (cfg == null && context.getResources() != null) {
            cfg = context.getResources().getConfiguration();
        }
        final LocaleList locales = cfg != null ? cfg.getLocales() : null;
        if (locales != null && !locales.isEmpty()) {
            forcedLocale = locales.get(0);
        } else {
            forcedLocale = null;
        }
    }

    // The :app module sets bundle.language.enableSplit = false so all locales remain packaged.
    @SuppressLint("AppBundleLocaleChanges")
    public static Context wrapContext(Context base) {
        if (base == null) {
            return null;
        }
        final String tag = loadLanguageTag(base);
        if (tag.isEmpty()) {
            forcedLocale = null;
            syncFromContext(base);
            return base;
        }
        final Locale target = Locale.forLanguageTag(tag);
        forcedLocale = target;
        final Configuration config = new Configuration(base.getResources().getConfiguration());
        config.setLocales(new LocaleList(target));
        return base.createConfigurationContext(config);
    }

    private static File localeFile(Context context) {
        if (context == null) {
            return null;
        }
        try {
            final File filesDir = context.getFilesDir();
            if (filesDir == null) {
                return null;
            }
            return new File(new File(filesDir, LOCALE_DIR), LOCALE_FILE);
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
