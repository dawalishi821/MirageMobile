package cn.mirage.scene;

import android.content.Context;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Per-scene persistent storage for customized {@code user_properties} overrides.
 */
public final class ScenePropertyStore {
    private static final String  TAG              = "MirageScene";
    private static final String  PROPS_REL_DIR    = "scene-wallpaper/props";
    private static final Pattern UNSAFE_KEY_CHARS = Pattern.compile("[^a-zA-Z0-9_-]");

    private ScenePropertyStore() {}

    public static String sceneKey(String sceneId, String pkgPath) {
        return sceneKey(sceneId, pkgPath, 0L, 0L);
    }

    public static String sceneKey(String sceneId, String pkgPath, long sourceOffset, long sourceLength) {
        if (sceneId != null && !sceneId.trim().isEmpty()) {
            return UNSAFE_KEY_CHARS.matcher(sceneId.trim()).replaceAll("_");
        }
        final String p = pkgPath != null ? pkgPath : "";
        final String composite = (sourceOffset > 0L || sourceLength > 0L)
                ? (p + "|" + sourceOffset + "|" + sourceLength)
                : p;
        return "p_" + Integer.toHexString(composite.hashCode());
    }

    public static File storeDirectory(Context context) {
        if (context == null) {
            return null;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        final File filesDir = target.getFilesDir();
        return filesDir == null ? null : new File(filesDir, PROPS_REL_DIR);
    }

    public static File storeFile(Context context, String sceneKey) {
        return storeFile(storeDirectory(context), sceneKey);
    }

    static File storeFile(File dir, String sceneKey) {
        if (dir == null) {
            return null;
        }
        final String sanitized = (sceneKey == null || sceneKey.trim().isEmpty())
                ? "default"
                : UNSAFE_KEY_CHARS.matcher(sceneKey.trim()).replaceAll("_");
        final String clean = sanitized.isEmpty() ? "default" : sanitized;
        if (clean.length() > 100) {
            return new File(dir, clean.substring(0, 48) + "_" + shortHashHex(clean) + ".json");
        }
        return new File(dir, clean + ".json");
    }

    private static String shortHashHex(String input) {
        return SceneIo.shortSha256Hex(input);
    }

    public static int count(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return 0;
        }
        final File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        int total = 0;
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".json")) {
                total++;
            }
        }
        return total;
    }

    public static boolean clearAll(File dir) {
        if (dir == null || !dir.exists()) {
            return true;
        }
        deletePropertyFiles(dir);
        return count(dir) == 0;
    }

    private static int deletePropertyFiles(File dir) {
        if (dir == null || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) {
            return 0;
        }
        final File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        int deleted = 0;
        for (File f : files) {
            if (f == null || Files.isSymbolicLink(f.toPath()) || !f.isFile()) {
                continue;
            }
            final String name = f.getName();
            if ((name.endsWith(".json") || name.endsWith(".tmp")) && f.delete()) {
                deleted++;
            }
        }
        return deleted;
    }

    public static boolean clearAll(Context context) {
        if (context == null) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        final File dir = storeDirectory(target);
        final int deleted = deletePropertyFiles(dir);
        final boolean cleared = count(dir) == 0;
        if (deleted > 0) {
            VideoWallpaperState.notifyPropertiesUpdated(target);
        }
        return cleared;
    }

    public static Map<String, String> load(Context context, String sceneKey) {
        if (context == null) {
            return new LinkedHashMap<>();
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        return load(storeFile(target, sceneKey));
    }

    public static long revision(Context context, String sceneKey) {
        if (context == null) {
            return 0L;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        final File file = storeFile(target, sceneKey);
        return (file != null && file.isFile()) ? Math.max(0L, file.lastModified()) : 0L;
    }

    public static Map<String, String> load(File file) {
        if (file == null || !file.isFile() || Files.isSymbolicLink(file.toPath())) {
            return new LinkedHashMap<>();
        }
        try {
            final JSONObject obj = new JSONObject(SceneIo.readUtf8(file));
            final Map<String, String> map = new LinkedHashMap<>();
            final Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                final String k = keys.next();
                if (k != null && !k.isEmpty()) {
                    map.put(k, SceneIo.optNonNullString(obj, k, ""));
                }
            }
            return map;
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Failed to read scene properties: " + e.getMessage());
            return new LinkedHashMap<>();
        }
    }

    public static boolean save(Context context, String sceneKey, Map<String, String> values) {
        if (context == null) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        final boolean saved = save(storeFile(target, sceneKey), values);
        if (saved) {
            VideoWallpaperState.notifyPropertiesUpdated(target);
        }
        return saved;
    }

    public static boolean save(File file, Map<String, String> values) {
        if (file == null) {
            return false;
        }
        if (values == null || values.isEmpty()) {
            return clear(file);
        }
        final JSONObject obj = new JSONObject();
        try {
            for (Map.Entry<String, String> entry : values.entrySet()) {
                if (entry.getKey() != null && !entry.getKey().isEmpty()) {
                    obj.put(entry.getKey(), entry.getValue() != null ? entry.getValue() : "");
                }
            }
        } catch (JSONException e) {
            return false;
        }
        return SceneIo.writeAtomicUtf8(file, obj.toString(), TAG, "Failed to save scene properties");
    }

    public static boolean clear(Context context, String sceneKey) {
        if (context == null) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        final boolean cleared = clear(storeFile(target, sceneKey));
        if (cleared) {
            VideoWallpaperState.notifyPropertiesUpdated(target);
        }
        return cleared;
    }

    public static boolean clear(File file) {
        if (file == null || !file.exists()) {
            return true;
        }
        return file.delete();
    }
}
