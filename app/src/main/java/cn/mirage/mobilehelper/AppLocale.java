package cn.mirage.mobilehelper;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;
import android.os.LocaleList;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.os.LocaleListCompat;

import java.util.Locale;

import cn.mirage.scene.SceneLocale;
import cn.mirage.steam.SteamLocale;

/** In-app language selection and synchronization across {@code app}, {@code scene-engine}, and {@code steam-core}. */
public final class AppLocale {
    private static final String PREFS = "display-settings";
    private static final String KEY_LANGUAGE = "language";
    private static volatile Locale forcedLocale = null;
    private static volatile String lastSyncedSceneTag = null;

    enum Language {
        SYSTEM(""),
        ZH("zh"),
        EN("en");

        final String tag;

        Language(String tag) {
            this.tag = tag;
        }

        String label() {
            return switch (this) {
                case SYSTEM -> tr("跟随系统", "Follow system");
                case ZH -> "简体中文";
                case EN -> "English";
            };
        }

        static Language fromTag(String tag) {
            final String normalized = SceneLocale.normalizeTag(tag);
            if ("zh".equals(normalized)) {
                return ZH;
            }
            if ("en".equals(normalized)) {
                return EN;
            }
            return SYSTEM;
        }
    }

    private AppLocale() {}

    public static void setForcedLocale(@Nullable Locale locale) {
        forcedLocale = locale;
    }

    @NonNull
    public static Locale currentLocale() {
        final Locale loc = forcedLocale;
        return loc != null ? loc : Locale.getDefault();
    }

    public static boolean isEnglish() {
        final Locale loc = currentLocale();
        return !"zh".equalsIgnoreCase(loc.getLanguage());
    }

    @NonNull
    public static String tr(@NonNull String zh, @NonNull String en) {
        return isEnglish() ? en : zh;
    }

    @NonNull
    public static String trf(@NonNull String zhFmt, @NonNull String enFmt, Object... args) {
        return isEnglish()
                ? String.format(Locale.US, enFmt, args)
                : String.format(Locale.SIMPLIFIED_CHINESE, zhFmt, args);
    }

    static Language current(Context context) {
        if (context == null) {
            return Language.SYSTEM;
        }
        final LocaleListCompat appLocales = AppCompatDelegate.getApplicationLocales();
        if (!appLocales.isEmpty()) {
            final Locale first = appLocales.get(0);
            if (first != null) {
                return Language.fromTag(first.toLanguageTag());
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            return Language.SYSTEM;
        }
        return Language.fromTag(preferences(context).getString(KEY_LANGUAGE, ""));
    }

    static void init(Context context) {
        if (context == null) {
            return;
        }
        if (!isMainProcess(context)) {
            SceneLocale.syncFromContext(context);
            final Locale sceneLoc = SceneLocale.currentLocale();
            forcedLocale = sceneLoc;
            SteamLocale.setForcedLocale(sceneLoc);
            return;
        }
        if (Build.VERSION.SDK_INT < 33 && AppCompatDelegate.getApplicationLocales().isEmpty()) {
            final String savedTag = SceneLocale.normalizeTag(
                    preferences(context).getString(KEY_LANGUAGE, ""));
            if (!savedTag.isEmpty()) {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(savedTag));
            }
        }
        syncFromContext(context);
    }

    static void syncFromContext(Context context) {
        if (context == null) {
            return;
        }
        if (!isMainProcess(context)) {
            SceneLocale.syncFromContext(context);
            final Locale sceneLoc = SceneLocale.currentLocale();
            forcedLocale = sceneLoc;
            SteamLocale.setForcedLocale(sceneLoc);
            return;
        }
        final LocaleListCompat appLocales = AppCompatDelegate.getApplicationLocales();
        final Locale effective;
        if (!appLocales.isEmpty() && appLocales.get(0) != null) {
            effective = appLocales.get(0);
            final String appTag = SceneLocale.normalizeTag(effective.toLanguageTag());
            if (!appTag.equals(lastSyncedSceneTag)) {
                if (!appTag.equals(SceneLocale.loadLanguageTag(context))) {
                    SceneLocale.saveLanguageTag(context, appTag);
                }
                lastSyncedSceneTag = appTag;
            }
            if (!appTag.equals(preferences(context).getString(KEY_LANGUAGE, ""))) {
                preferences(context).edit().putString(KEY_LANGUAGE, appTag).apply();
            }
        } else {
            if (Build.VERSION.SDK_INT >= 33) {
                if (!"".equals(lastSyncedSceneTag)) {
                    if (!SceneLocale.loadLanguageTag(context).isEmpty()) {
                        SceneLocale.saveLanguageTag(context, "");
                    }
                    lastSyncedSceneTag = "";
                }
                if (!preferences(context).getString(KEY_LANGUAGE, "").isEmpty()) {
                    preferences(context).edit().putString(KEY_LANGUAGE, "").apply();
                }
            } else {
                final String prefTag = SceneLocale.normalizeTag(
                        preferences(context).getString(KEY_LANGUAGE, ""));
                if (!prefTag.isEmpty()) {
                    final Locale prefLocale = Locale.forLanguageTag(prefTag);
                    propagate(prefLocale);
                    return;
                }
            }
            effective = contextLocale(context);
        }
        propagate(effective);
    }

    static void apply(Context context, Language language) {
        if (context == null || language == null) {
            return;
        }
        preferences(context).edit().putString(KEY_LANGUAGE, language.tag).apply();
        SceneLocale.saveLanguageTag(context, language.tag);
        lastSyncedSceneTag = language.tag;
        if (language.tag.isEmpty()) {
            propagate(null);
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList());
        } else {
            final Locale chosen = Locale.forLanguageTag(language.tag);
            propagate(chosen);
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language.tag));
        }
    }

    private static void propagate(Locale locale) {
        forcedLocale = locale;
        SceneLocale.setForcedLocale(locale);
        SteamLocale.setForcedLocale(locale);
    }

    private static Locale contextLocale(Context context) {
        final Configuration cfg = context.getResources() != null
                ? context.getResources().getConfiguration()
                : null;
        final LocaleList locales = cfg != null ? cfg.getLocales() : null;
        if (locales != null && !locales.isEmpty()) {
            return locales.get(0);
        }
        return null;
    }

    private static boolean isMainProcess(Context context) {
        final String process = Application.getProcessName();
        return process != null && process.equals(context.getPackageName());
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
