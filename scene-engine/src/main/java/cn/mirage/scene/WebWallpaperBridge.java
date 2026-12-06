package cn.mirage.scene;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Generates the Wallpaper Engine JavaScript runtime shim and property JSON payloads for
 * WebView-hosted {@code web} wallpapers.
 */
final class WebWallpaperBridge {
    private static final int MAX_PROJECT_JSON_BYTES = 1024 * 1024;
    private static final String SHIM_RESOURCE_PATH = "/cn/mirage/scene/web_wallpaper_shim.js";
    private static final String VIRTUAL_ORIGIN_PLACEHOLDER = "__MIRAGE_VIRTUAL_ORIGIN__";

    private static final String SHIM_GUARD_KEY =
            "__mirage_g_" + UUID.randomUUID().toString().replace("-", "");

    private static final String SHIM_JS_BODY = loadShimJsBody();

    private WebWallpaperBridge() {}

    private static String loadShimJsBody() {
        try (InputStream in = WebWallpaperBridge.class.getResourceAsStream(SHIM_RESOURCE_PATH)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource: " + SHIM_RESOURCE_PATH);
            }
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            final String template = out.toString(StandardCharsets.UTF_8.name());
            return template.replace(VIRTUAL_ORIGIN_PLACEHOLDER, WebWallpaperServer.VIRTUAL_ORIGIN);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load " + SHIM_RESOURCE_PATH, e);
        }
    }

    static float clampWebRenderScale(float scale) {
        if (Float.isNaN(scale) || Float.isInfinite(scale)) {
            return SceneConfig.MAX_SCALE;
        }
        return Math.max(0.25f, Math.min(SceneConfig.MAX_SCALE, scale));
    }

    static String buildDocumentStartScript(
            boolean initialMuted, float initialVolume, int initialFps, int initialFillMode) {
        return buildDocumentStartScript(
                initialMuted, initialVolume, initialFps, initialFillMode, false, SceneConfig.MAX_SCALE);
    }

    static String buildDocumentStartScript(
            boolean initialMuted,
            float initialVolume,
            int initialFps,
            int initialFillMode,
            boolean initialPaused) {
        return buildDocumentStartScript(
                initialMuted, initialVolume, initialFps, initialFillMode, initialPaused, SceneConfig.MAX_SCALE);
    }

    static String buildDocumentStartScript(
            boolean initialMuted,
            float initialVolume,
            int initialFps,
            int initialFillMode,
            boolean initialPaused,
            float renderScale) {
        return buildDocumentStartScript(
                initialMuted,
                initialVolume,
                initialFps,
                initialFillMode,
                initialPaused,
                renderScale,
                WallpaperBakeConfig.DEFAULT_POSITION,
                WallpaperBakeConfig.DEFAULT_POSITION);
    }

    static String buildDocumentStartScript(
            boolean initialMuted,
            float initialVolume,
            int initialFps,
            int initialFillMode,
            boolean initialPaused,
            float renderScale,
            float initialPosX,
            float initialPosY) {
        return buildDocumentStartScript(
                initialMuted,
                initialVolume,
                initialFps,
                initialFillMode,
                initialPaused,
                renderScale,
                initialPosX,
                initialPosY,
                false);
    }

    static String buildDocumentStartScript(
            boolean initialMuted,
            float initialVolume,
            int initialFps,
            int initialFillMode,
            boolean initialPaused,
            float renderScale,
            float initialPosX,
            float initialPosY,
            boolean bakeMode) {
        return buildDocumentStartScript(
                initialMuted,
                initialVolume,
                initialFps,
                initialFillMode,
                initialPaused,
                renderScale,
                initialPosX,
                initialPosY,
                bakeMode,
                false);
    }

    static String buildDocumentStartScript(
            boolean initialMuted,
            float initialVolume,
            int initialFps,
            int initialFillMode,
            boolean initialPaused,
            float renderScale,
            float initialPosX,
            float initialPosY,
            boolean bakeMode,
            boolean bakeAudio) {
        return buildDocumentStartScript(
                initialMuted,
                initialVolume,
                initialFps,
                initialFillMode,
                initialPaused,
                renderScale,
                initialPosX,
                initialPosY,
                bakeMode,
                bakeAudio,
                initialFps);
    }

    static String buildDocumentStartScript(
            boolean initialMuted,
            float initialVolume,
            int initialFps,
            int initialFillMode,
            boolean initialPaused,
            float renderScale,
            float initialPosX,
            float initialPosY,
            boolean bakeMode,
            boolean bakeAudio,
            int rafThrottleFps) {
        final float vol = SceneConfig.clampVolume(initialVolume);
        final int fps = SceneConfig.clampFps(initialFps);
        final int rafFps = (rafThrottleFps == 0) ? 0 : SceneConfig.clampFps(rafThrottleFps);
        final int fill = SceneConfig.clampFillMode(initialFillMode);
        final float safeScale = clampWebRenderScale(renderScale);
        final float safePosX = WallpaperBakeConfig.clampPosition(initialPosX);
        final float safePosY = WallpaperBakeConfig.clampPosition(initialPosY);
        final boolean safeBakeAudio = bakeMode && bakeAudio;
        final String wrapper =
                "(function(cfg){\n"
                        + "  if(Object.prototype.hasOwnProperty.call(window,'%s'))return;\n"
                        + "  try{Object.defineProperty(window,'%s',"
                        + "{value:true,writable:false,configurable:false,enumerable:false});}"
                        + "catch(e){window['%s']=true;}\n"
                        + "%s})({muted:%s,volume:%.4f,fps:%d,fill:%d,paused:%s,"
                        + "renderScale:%.4f,posX:%.4f,posY:%.4f,"
                        + "bakeMode:%s,bakeAudio:%s,rafFps:%d});";
        return String.format(
                Locale.US,
                wrapper,
                SHIM_GUARD_KEY,
                SHIM_GUARD_KEY,
                SHIM_GUARD_KEY,
                SHIM_JS_BODY,
                initialMuted ? "true" : "false",
                vol,
                fps,
                fill,
                initialPaused ? "true" : "false",
                safeScale,
                safePosX,
                safePosY,
                bakeMode ? "true" : "false",
                safeBakeAudio ? "true" : "false",
                rafFps);
    }

    /**
     * Parses raw {@code general.properties} defaults from {@code project.json}, including
     * non-UI-editable types such as {@code file}, {@code directory}, {@code scenetexture},
     * and {@code hidden} properties so {@code web} wallpapers receive complete initial state.
     */
    static JSONObject buildProjectDefaultsJson(File projectFile) {
        if (projectFile == null || !projectFile.isFile()) {
            return new JSONObject();
        }
        try {
            if (Files.isSymbolicLink(projectFile.toPath())
                    || projectFile.length() > MAX_PROJECT_JSON_BYTES) {
                return new JSONObject();
            }
            return buildProjectDefaultsJson(
                    SceneIo.parseJsonCppObject(SceneIo.readUtf8(projectFile, MAX_PROJECT_JSON_BYTES)));
        } catch (IOException | JSONException ignored) {
            return new JSONObject();
        }
    }

    static JSONObject buildProjectDefaultsJson(JSONObject root) {
        final JSONObject out = new JSONObject();
        if (root == null) {
            return out;
        }
        final JSONObject general = root.optJSONObject("general");
        if (general == null) {
            return out;
        }
        final JSONObject properties = general.optJSONObject("properties");
        if (properties == null) {
            return out;
        }
        final Iterator<String> keys = properties.keys();
        while (keys.hasNext()) {
            final String key = keys.next();
            if (key == null || key.isEmpty()) {
                continue;
            }
            final JSONObject prop = properties.optJSONObject(key);
            if (prop == null) {
                continue;
            }
            final String rawType = prop.optString("type", "").toLowerCase(Locale.ROOT);
            if (ScenePropertySpec.TYPE_GROUP.equals(rawType) || "text".equals(rawType)) {
                continue;
            }
            final Object typedValue = typedProjectDefaultValue(rawType, prop);
            if (typedValue == null) {
                continue;
            }
            try {
                final JSONObject holder = new JSONObject();
                holder.put("value", typedValue);
                out.put(key, holder);
            } catch (JSONException ignored) {
                // Skip invalid JSON property entries while keeping remaining defaults.
            }
        }
        return out;
    }

    private static Object typedProjectDefaultValue(String rawType, JSONObject prop) {
        if (ScenePropertySpec.TYPE_BOOL.equals(rawType)) {
            return ScenePropertySpec.parseBool(prop.opt("value"), false);
        }
        if (ScenePropertySpec.TYPE_SLIDER.equals(rawType)) {
            final double min = prop.has("min") ? prop.optDouble("min", Double.NaN) : Double.NaN;
            final double max = prop.has("max") ? prop.optDouble("max", Double.NaN) : Double.NaN;
            final double fallback = Double.isFinite(min) ? min : 0.0;
            double num = ScenePropertySpec.parseDouble(prop.opt("value"), fallback);
            if (Double.isFinite(min)) {
                num = Math.max(min, num);
            }
            if (Double.isFinite(max) && (!Double.isFinite(min) || max >= min)) {
                num = Math.min(max, num);
            }
            final boolean integer = prop.optBoolean("integer", false)
                    || (prop.has("fraction") && !prop.optBoolean("fraction", true));
            return integer ? Math.round(num) : num;
        }
        if (ScenePropertySpec.TYPE_COMBO.equals(rawType)) {
            String fallback = "";
            final JSONArray options = prop.optJSONArray("options");
            if (options != null && options.length() > 0) {
                final JSONObject first = options.optJSONObject(0);
                if (first != null && first.has("value") && !JSONObject.NULL.equals(first.opt("value"))) {
                    fallback = String.valueOf(first.opt("value"));
                }
            }
            final Object rawObj = prop.opt("value");
            final String val = (rawObj != null && !JSONObject.NULL.equals(rawObj))
                    ? String.valueOf(rawObj) : "";
            return val.isEmpty() ? fallback : val;
        }
        if (ScenePropertySpec.TYPE_COLOR.equals(rawType)) {
            final Object rawObj = prop.opt("value");
            final String rawStr = (rawObj != null && !JSONObject.NULL.equals(rawObj))
                    ? String.valueOf(rawObj) : "1 1 1";
            final int[] rgb = ScenePropertySpec.parseColorRgb(rawStr);
            return ScenePropertySpec.formatColorRgb(rgb[0], rgb[1], rgb[2]);
        }
        if ("file".equals(rawType)
                || "directory".equals(rawType)
                || "scenetexture".equals(rawType)
                || ScenePropertySpec.TYPE_TEXT_INPUT.equals(rawType)) {
            final Object rawObj = prop.opt("value");
            return (rawObj != null && !JSONObject.NULL.equals(rawObj))
                    ? String.valueOf(rawObj) : "";
        }
        if (!prop.has("value")) {
            return null;
        }
        final Object rawObj = prop.opt("value");
        if (rawObj == null || JSONObject.NULL.equals(rawObj)) {
            return null;
        }
        if (rawObj instanceof Boolean || rawObj instanceof Number || rawObj instanceof String) {
            return rawObj;
        }
        return String.valueOf(rawObj);
    }

    static JSONObject buildUserPropertiesJson(
            List<ScenePropertySpec> specs, Map<String, String> overrides) {
        return buildUserPropertiesJson(null, specs, overrides);
    }

    static JSONObject buildUserPropertiesJson(
            JSONObject projectDefaults,
            List<ScenePropertySpec> specs,
            Map<String, String> overrides) {
        final JSONObject root = new JSONObject();
        if (projectDefaults != null) {
            final Iterator<String> keys = projectDefaults.keys();
            while (keys.hasNext()) {
                final String key = keys.next();
                if (key == null || key.isEmpty()) {
                    continue;
                }
                final JSONObject src = projectDefaults.optJSONObject(key);
                if (src != null && src.has("value")) {
                    try {
                        final JSONObject clone = new JSONObject();
                        clone.put("value", src.get("value"));
                        root.put(key, clone);
                    } catch (JSONException ignored) {
                        // Ignore uncloneable default property entries.
                    }
                }
            }
        }
        if (specs == null || specs.isEmpty()) {
            return root;
        }
        for (ScenePropertySpec spec : specs) {
            if (!spec.isEditable()) {
                continue;
            }
            final String raw = (overrides != null && overrides.containsKey(spec.getKey()))
                    ? overrides.get(spec.getKey())
                    : spec.getDefaultValue();
            putTypedProperty(root, spec, raw);
        }
        return root;
    }

    static JSONObject buildSinglePropertyJson(ScenePropertySpec spec, String rawValue) {
        final JSONObject root = new JSONObject();
        if (spec != null && spec.isEditable()) {
            putTypedProperty(root, spec, rawValue != null ? rawValue : spec.getDefaultValue());
        }
        return root;
    }

    private static void putTypedProperty(JSONObject root, ScenePropertySpec spec, String raw) {
        final Object typedValue = typedPropertyValue(spec, raw);
        try {
            final JSONObject holder = new JSONObject();
            holder.put("value", typedValue);
            root.put(spec.getKey(), holder);
        } catch (JSONException ignored) {
            // Skip malformed key/value pair rather than failing the whole payload.
        }
    }

    static Object typedPropertyValue(ScenePropertySpec spec, String raw) {
        final String type = spec.getType();
        if (ScenePropertySpec.TYPE_BOOL.equals(type)) {
            return ScenePropertySpec.parseBool(
                    raw, ScenePropertySpec.parseBool(spec.getDefaultValue(), false));
        }
        if (ScenePropertySpec.TYPE_SLIDER.equals(type)) {
            final double fallback =
                    ScenePropertySpec.parseDouble(spec.getDefaultValue(), spec.getMin());
            double num = ScenePropertySpec.parseDouble(raw, fallback);
            num = Math.max(spec.getMin(), Math.min(spec.getMax(), num));
            if (spec.isIntegerOnly()) {
                return Math.round(num);
            }
            return num;
        }
        if (ScenePropertySpec.TYPE_COLOR.equals(type)) {
            final int[] rgb = ScenePropertySpec.parseColorRgb(
                    raw != null ? raw : spec.getDefaultValue());
            return ScenePropertySpec.formatColorRgb(rgb[0], rgb[1], rgb[2]);
        }
        return raw != null ? raw : "";
    }
}
