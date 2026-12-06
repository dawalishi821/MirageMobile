package cn.mirage.scene;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pure-Java parser and descriptor model for Wallpaper Engine {@code project.json} user properties.
 */
final class ScenePropertySpec {
    static final String TYPE_BOOL = "bool";
    static final String TYPE_SLIDER = "slider";
    static final String TYPE_COMBO = "combo";
    static final String TYPE_COLOR = "color";
    static final String TYPE_TEXT_INPUT = "textinput";
    static final String TYPE_GROUP = "group";

    private static final int MAX_PROJECT_JSON_BYTES = 1024 * 1024;
    private static final Pattern UI_KEY_PATTERN = Pattern.compile("^ui_[a-z0-9_]+$");
    private static final Pattern HTML_BR_PATTERN = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<[^>]*>");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    private static final String[] UI_PREFIXES = {
            "ui_browse_properties_",
            "ui_editor_properties_",
            "ui_editor_effect_",
            "ui_editor_preset_",
            "ui_editor_layer_",
            "ui_editor_",
            "ui_settings_",
            "ui_"
    };

    private static final Map<String, String> BUILTIN_ZH = new HashMap<>();
    private static final Map<String, String> BUILTIN_EN = new HashMap<>();

    static {
        registerBuiltin("ui_browse_properties_scheme_color", "主题配色", "Scheme color");
        registerBuiltin("ui_browse_properties_playback_rate", "播放速度", "Playback rate");
        registerBuiltin("ui_browse_properties_alignment", "对齐方式", "Alignment");
        registerBuiltin("ui_browse_properties_alignment_center", "居中", "Center");
        registerBuiltin("ui_browse_properties_alignment_cover", "覆盖", "Cover");
        registerBuiltin("ui_browse_properties_alignment_stretch", "拉伸", "Stretch");
        registerBuiltin("ui_browse_properties_alignment_position", "位置", "Position");
        registerBuiltin("ui_browse_properties_audio_recording", "音频监听", "Audio recording");
        registerBuiltin("ui_browse_properties_volume", "音量", "Volume");
        registerBuiltin("ui_editor_properties_size", "大小", "Size");
        registerBuiltin("ui_editor_properties_default", "默认", "Default");
        registerBuiltin("ui_editor_properties_brightness", "亮度", "Brightness");
        registerBuiltin("ui_editor_properties_position", "位置", "Position");
        registerBuiltin("ui_editor_properties_left", "左", "Left");
        registerBuiltin("ui_editor_properties_right", "右", "Right");
        registerBuiltin("ui_editor_properties_color", "颜色", "Color");
        registerBuiltin("ui_editor_properties_opacity", "不透明度", "Opacity");
        registerBuiltin("ui_editor_properties_scale", "比例", "Scale");
        registerBuiltin("ui_editor_properties_speed", "速度", "Speed");
        registerBuiltin("ui_editor_properties_alpha", "透明度", "Alpha");
        registerBuiltin("ui_editor_properties_visible", "可见", "Visible");
        registerBuiltin("ui_editor_properties_alert_tip", "提示", "Tip");
        registerBuiltin("ui_editor_effect_local_contrast_title", "局部对比", "Local Contrast");
        registerBuiltin("ui_editor_layer_solid", "纯色", "Solid");
        registerBuiltin("ui_editor_preset_stars_title", "星星", "Stars");
        registerBuiltin("ui_editor_script_snippets", "代码段", "Snippets");
        registerBuiltin("ui_settings_enable_media_integration_support", "媒体集成支持", "Media integration support");
    }

    private static void registerBuiltin(String key, String zh, String en) {
        BUILTIN_ZH.put(key, zh);
        BUILTIN_EN.put(key, en);
    }

    static final class Option {
        final String label;
        final String value;

        Option(String label, String value) {
            this.label = label != null ? label : "";
            this.value = value != null ? value : "";
        }
    }

    private final String key;
    private final String type;
    private final String label;
    private final String defaultValue;
    private final int order;
    private final double min;
    private final double max;
    private final double step;
    private final boolean integerOnly;
    private final List<Option> options;
    private final String condition;

    ScenePropertySpec(
            String key,
            String type,
            String label,
            String defaultValue,
            int order,
            double min,
            double max,
            double step,
            boolean integerOnly,
            List<Option> options) {
        this(key, type, label, defaultValue, order, min, max, step, integerOnly, options, "");
    }

    ScenePropertySpec(
            String key,
            String type,
            String label,
            String defaultValue,
            int order,
            double min,
            double max,
            double step,
            boolean integerOnly,
            List<Option> options,
            String condition) {
        this.key = key;
        this.type = type;
        this.label = label;
        this.defaultValue = defaultValue;
        this.order = order;
        this.min = min;
        this.max = max;
        this.step = step;
        this.integerOnly = integerOnly;
        this.options = options != null
                ? Collections.unmodifiableList(new ArrayList<>(options))
                : Collections.emptyList();
        this.condition = condition != null ? condition : "";
    }

    String getKey() {
        return key;
    }

    String getType() {
        return type;
    }

    String getLabel() {
        return label;
    }

    String getDefaultValue() {
        return defaultValue;
    }

    int getOrder() {
        return order;
    }

    double getMin() {
        return min;
    }

    double getMax() {
        return max;
    }

    double getStep() {
        return step;
    }

    boolean isIntegerOnly() {
        return integerOnly;
    }

    List<Option> getOptions() {
        return options;
    }

    String getCondition() {
        return condition;
    }

    boolean isEditable() {
        return !TYPE_GROUP.equals(type);
    }

    static File projectFileForPkg(String pkgPath) {
        if (pkgPath == null || pkgPath.isEmpty()) {
            return null;
        }
        final File pkg = new File(pkgPath);
        final File parent = pkg.getParentFile();
        if (parent == null) {
            return null;
        }
        return new File(parent, "project.json");
    }

    static List<ScenePropertySpec> parseProjectFile(File projectFile) {
        return parseProjectFile(projectFile, SceneLocale.currentLocale());
    }

    static List<ScenePropertySpec> parseProjectFile(File projectFile, Locale locale) {
        if (projectFile == null
                || !projectFile.isFile()
                || Files.isSymbolicLink(projectFile.toPath())
                || projectFile.length() > MAX_PROJECT_JSON_BYTES) {
            return Collections.emptyList();
        }
        try {
            return parseProjectJson(
                    SceneIo.parseJsonCppObject(SceneIo.readUtf8(projectFile, MAX_PROJECT_JSON_BYTES)),
                    locale);
        } catch (IOException | JSONException ignored) {
            return Collections.emptyList();
        }
    }

    static List<ScenePropertySpec> parseProjectJson(JSONObject root) {
        return parseProjectJson(root, SceneLocale.currentLocale());
    }

    static List<ScenePropertySpec> parseProjectJson(JSONObject root, Locale locale) {
        if (root == null) {
            return Collections.emptyList();
        }
        final JSONObject general = root.optJSONObject("general");
        if (general == null) {
            return Collections.emptyList();
        }
        final JSONObject properties = general.optJSONObject("properties");
        if (properties == null) {
            return Collections.emptyList();
        }
        final JSONObject localization = general.optJSONObject("localization");
        final Locale effectiveLocale = locale != null ? locale : SceneLocale.currentLocale();
        final List<JSONObject> langMaps = resolveLocalizationMaps(localization, effectiveLocale);

        final List<ScenePropertySpec> specs = new ArrayList<>();
        final Iterator<String> keys = properties.keys();
        while (keys.hasNext()) {
            final String key = keys.next();
            if (key == null || key.isEmpty()) {
                continue;
            }
            final JSONObject prop = properties.optJSONObject(key);
            if (prop == null || prop.optBoolean("hidden", false)) {
                continue;
            }
            final String rawType = SceneIo.optNonNullString(prop, "type", "").toLowerCase(Locale.US);
            if (!TYPE_BOOL.equals(rawType)
                    && !TYPE_SLIDER.equals(rawType)
                    && !TYPE_COMBO.equals(rawType)
                    && !TYPE_COLOR.equals(rawType)
                    && !TYPE_TEXT_INPUT.equals(rawType)
                    && !TYPE_GROUP.equals(rawType)) {
                continue;
            }
            final int order = prop.has("order")
                    ? prop.optInt("order", Integer.MAX_VALUE)
                    : prop.optInt("index", Integer.MAX_VALUE);
            final String rawText = SceneIo.optNonNullString(prop, "text", "");
            final String condition = SceneIo.optNonNullString(prop, "condition", "").trim();

            if (TYPE_GROUP.equals(rawType)) {
                final String groupLabel =
                        resolveLabelWithMaps(rawText, "", langMaps, effectiveLocale);
                if (groupLabel.isEmpty()) {
                    continue;
                }
                specs.add(new ScenePropertySpec(
                        key, TYPE_GROUP, groupLabel, "",
                        order, 0.0, 0.0, 1.0, false, null, condition));
                continue;
            }

            final String label = resolveLabelWithMaps(rawText, key, langMaps, effectiveLocale);
            if (TYPE_BOOL.equals(rawType)) {
                final boolean defBool = parseBool(prop.opt("value"), false);
                specs.add(new ScenePropertySpec(
                        key, TYPE_BOOL, label, defBool ? "true" : "false",
                        order, 0.0, 1.0, 1.0, true, null, condition));
            } else if (TYPE_SLIDER.equals(rawType)) {
                double min = prop.optDouble("min", 0.0);
                double max = prop.optDouble("max", 1.0);
                if (!Double.isFinite(min)) {
                    min = 0.0;
                }
                if (!Double.isFinite(max) || max <= min) {
                    max = min + 1.0;
                }
                final boolean integer = prop.optBoolean("integer", false)
                        || (prop.has("fraction") && !prop.optBoolean("fraction", true));
                double step = prop.optDouble("step", integer ? 1.0 : Math.max(0.001, (max - min) / 100.0));
                if (!Double.isFinite(step) || step <= 0.0) {
                    step = integer ? 1.0 : Math.max(0.001, (max - min) / 100.0);
                }
                double defVal = parseDouble(prop.opt("value"), min);
                defVal = Math.max(min, Math.min(max, defVal));
                specs.add(new ScenePropertySpec(
                        key, TYPE_SLIDER, label, formatSliderValue(defVal, integer),
                        order, min, max, step, integer, null, condition));
            } else if (TYPE_COMBO.equals(rawType)) {
                final List<Option> options = parseOptions(
                        prop.optJSONArray("options"), langMaps, effectiveLocale);
                if (options.isEmpty()) {
                    continue;
                }
                String defVal = valueToString(prop.opt("value"), options.get(0).value);
                if (defVal.isEmpty()) {
                    defVal = options.get(0).value;
                }
                specs.add(new ScenePropertySpec(
                        key, TYPE_COMBO, label, defVal,
                        order, 0.0, options.size() - 1, 1.0, true, options, condition));
            } else if (TYPE_TEXT_INPUT.equals(rawType)) {
                final String defVal = valueToString(prop.opt("value"), "");
                specs.add(new ScenePropertySpec(
                        key, TYPE_TEXT_INPUT, label, defVal,
                        order, 0.0, 0.0, 1.0, false, null, condition));
            } else {
                final int[] rgb = parseColorRgb(valueToString(prop.opt("value"), "1 1 1"));
                specs.add(new ScenePropertySpec(
                        key, TYPE_COLOR, label, formatColorRgb(rgb[0], rgb[1], rgb[2]),
                        order, 0.0, 1.0, 0.01, false, null, condition));
            }
        }

        specs.sort(Comparator.comparingInt(ScenePropertySpec::getOrder)
                .thenComparing(ScenePropertySpec::getKey));
        return Collections.unmodifiableList(specs);
    }

    static String formatSliderValue(double val, boolean integerOnly) {
        if (!Double.isFinite(val)) {
            return integerOnly ? "0" : "0.0";
        }
        if (integerOnly) {
            return Long.toString(Math.round(val));
        }
        return BigDecimal.valueOf(val)
                .setScale(4, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString();
    }

    static boolean parseBool(Object raw, boolean fallback) {
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        if (raw instanceof Number) {
            return ((Number) raw).doubleValue() != 0.0;
        }
        if (raw instanceof String) {
            final String s = ((String) raw).trim().toLowerCase(Locale.US);
            if ("true".equals(s) || "1".equals(s)) {
                return true;
            }
            if ("false".equals(s) || "0".equals(s)) {
                return false;
            }
        }
        return fallback;
    }

    static double parseDouble(Object raw, double fallback) {
        if (raw instanceof Number) {
            final double v = ((Number) raw).doubleValue();
            return Double.isFinite(v) ? v : fallback;
        }
        if (raw instanceof String) {
            try {
                final double v = Double.parseDouble(((String) raw).trim());
                return Double.isFinite(v) ? v : fallback;
            } catch (NumberFormatException ignored) {
                // Ignored: invalid numeric input falls back to default.
            }
        }
        return fallback;
    }

    static int[] parseColorRgb(String raw) {
        final int[] out = {255, 255, 255};
        if (raw == null || raw.trim().isEmpty()) {
            return out;
        }
        final String[] parts = WHITESPACE_PATTERN.split(raw.trim());
        final double[] parsed = {1.0, 1.0, 1.0};
        final boolean[] present = {false, false, false};
        boolean anyAboveOne = false;
        boolean allWithin255 = true;
        for (int i = 0; i < 3 && i < parts.length; i++) {
            try {
                final double c = Double.parseDouble(parts[i]);
                if (Double.isFinite(c)) {
                    parsed[i] = c;
                    present[i] = true;
                    if (c > 1.0) {
                        anyAboveOne = true;
                    }
                    if (c > 255.0) {
                        allWithin255 = false;
                    }
                }
            } catch (NumberFormatException ignored) {
                // Ignored: invalid numeric input falls back to default.
            }
        }
        final boolean scale255 = anyAboveOne && allWithin255;
        for (int i = 0; i < 3; i++) {
            if (!present[i]) {
                continue;
            }
            double c = scale255 ? (parsed[i] / 255.0) : parsed[i];
            c = Math.max(0.0, Math.min(1.0, c));
            out[i] = (int) Math.round(c * 255.0);
        }
        return out;
    }

    static String formatColorRgb(int r255, int g255, int b255) {
        final int r = Math.max(0, Math.min(255, r255));
        final int g = Math.max(0, Math.min(255, g255));
        final int b = Math.max(0, Math.min(255, b255));
        return String.format(Locale.US, "%.4f %.4f %.4f", r / 255.0, g / 255.0, b / 255.0);
    }

    static String resolveLabel(
            String rawText, String fallbackKey, JSONObject localization, Locale locale) {
        final Locale effectiveLocale = locale != null ? locale : Locale.getDefault();
        return resolveLabelWithMaps(
                rawText,
                fallbackKey,
                resolveLocalizationMaps(localization, effectiveLocale),
                effectiveLocale);
    }

    private static String resolveLabelWithMaps(
            String rawText, String fallbackKey, List<JSONObject> langMaps, Locale locale) {
        if (rawText == null || rawText.trim().isEmpty()) {
            return fallbackKey;
        }
        final String trimmed = rawText.trim();
        String localized = lookupLocalization(langMaps, trimmed);
        if (localized == null) {
            final boolean isZh = locale != null && "zh".equalsIgnoreCase(locale.getLanguage());
            localized = (isZh ? BUILTIN_ZH : BUILTIN_EN).get(trimmed);
        }
        if (localized == null && UI_KEY_PATTERN.matcher(trimmed).matches()) {
            localized = prettifyUiKey(trimmed);
        }
        return stripHtmlLabel(localized != null ? localized : trimmed, fallbackKey);
    }

    private static List<JSONObject> resolveLocalizationMaps(JSONObject localization, Locale locale) {
        if (localization == null) {
            return Collections.emptyList();
        }
        final List<String> candidates = new ArrayList<>();
        if (locale != null && "zh".equalsIgnoreCase(locale.getLanguage())) {
            final String country = locale.getCountry().toLowerCase(Locale.US);
            final String script = locale.getScript().toLowerCase(Locale.US);
            final boolean traditional = "hant".equals(script)
                    || "tw".equals(country) || "hk".equals(country) || "mo".equals(country);
            if (traditional) {
                candidates.add("zh-cht");
                candidates.add("zh-tw");
                candidates.add("zh-hk");
                candidates.add("zh-chs");
                candidates.add("zh-cn");
            } else {
                candidates.add("zh-chs");
                candidates.add("zh-cn");
                candidates.add("zh-cht");
            }
            candidates.add("zh");
            candidates.add("en-us");
            candidates.add("en");
        } else if (locale != null && !locale.getLanguage().isEmpty()) {
            final String lang = locale.getLanguage().toLowerCase(Locale.US);
            final String country = locale.getCountry().toLowerCase(Locale.US);
            if (!country.isEmpty()) {
                candidates.add(lang + "-" + country);
            }
            candidates.add(lang);
            candidates.add("en-us");
            candidates.add("en");
        } else {
            candidates.add("en-us");
            candidates.add("en");
        }
        final List<JSONObject> maps = new ArrayList<>(candidates.size());
        for (String langKey : candidates) {
            final JSONObject langMap = findLangObject(localization, langKey);
            if (langMap != null && !maps.contains(langMap)) {
                maps.add(langMap);
            }
        }
        return maps;
    }

    private static String lookupLocalization(List<JSONObject> langMaps, String key) {
        if (langMaps == null || langMaps.isEmpty() || key.isEmpty()) {
            return null;
        }
        for (JSONObject langMap : langMaps) {
            if (langMap.has(key) && !langMap.isNull(key)) {
                final String val = SceneIo.optNonNullString(langMap, key, "");
                if (!val.trim().isEmpty()) {
                    return val;
                }
            }
        }
        return null;
    }

    private static JSONObject findLangObject(JSONObject localization, String expectedKey) {
        final JSONObject exact = localization.optJSONObject(expectedKey);
        if (exact != null) {
            return exact;
        }
        final String normalizedExpected = expectedKey.replace('_', '-').toLowerCase(Locale.US);
        final Iterator<String> keys = localization.keys();
        while (keys.hasNext()) {
            final String k = keys.next();
            if (k != null && k.replace('_', '-').toLowerCase(Locale.US).equals(normalizedExpected)) {
                return localization.optJSONObject(k);
            }
        }
        return null;
    }

    private static String prettifyUiKey(String key) {
        String s = key;
        for (String prefix : UI_PREFIXES) {
            if (s.startsWith(prefix)) {
                s = s.substring(prefix.length());
                break;
            }
        }
        if (s.endsWith("_title") && s.length() > "_title".length()) {
            s = s.substring(0, s.length() - "_title".length());
        }
        final String[] parts = WHITESPACE_PATTERN.split(s.replace('_', ' ').trim());
        if (parts.length == 0) {
            return key;
        }
        final StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(Character.toUpperCase(part.charAt(0)));
            if (part.length() > 1) {
                sb.append(part.substring(1));
            }
        }
        return sb.length() > 0 ? sb.toString() : key;
    }

    static String stripHtmlLabel(String text, String fallbackKey) {
        if (text == null || text.isEmpty()) {
            return fallbackKey;
        }
        String clean = HTML_BR_PATTERN.matcher(text).replaceAll(" ");
        clean = HTML_TAG_PATTERN.matcher(clean).replaceAll(" ");
        clean = clean.replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&amp;", "&");
        clean = WHITESPACE_PATTERN.matcher(clean).replaceAll(" ").trim();
        return clean.isEmpty() ? fallbackKey : clean;
    }

    private static List<Option> parseOptions(
            JSONArray array, List<JSONObject> langMaps, Locale locale) {
        if (array == null || array.length() == 0) {
            return Collections.emptyList();
        }
        final List<Option> out = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            final JSONObject obj = array.optJSONObject(i);
            if (obj == null) {
                continue;
            }
            final String val = valueToString(obj.opt("value"), "");
            final String textFallback = SceneIo.optNonNullString(obj, "text", val);
            final String rawLabel = SceneIo.optNonNullString(obj, "label", textFallback);
            final String lbl = resolveLabelWithMaps(rawLabel, val, langMaps, locale);
            out.add(new Option(lbl, val));
        }
        return out;
    }

    private static String valueToString(Object raw, String fallback) {
        if (raw == null || JSONObject.NULL.equals(raw)) {
            return fallback;
        }
        return String.valueOf(raw);
    }
}
