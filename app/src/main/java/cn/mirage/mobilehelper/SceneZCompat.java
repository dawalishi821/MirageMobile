package cn.mirage.mobilehelper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ConcurrentHashMap;

/** Built-in Workshop shader compatibility replacements ported from pkg2mpkg (MIT). */
final class SceneZCompat {
    private static final long MAX_ID_2078835426 = Long.MAX_VALUE;
    private static final long MAX_ID_2084198056 = 2_638_335_396L;
    private static final String SHADER_RESOURCE_DIR = "/cn/mirage/mobilehelper/shaders/";
    private static final ConcurrentHashMap<String, byte[]> SHADER_CACHE = new ConcurrentHashMap<>();

    private SceneZCompat() {}

    static long parseUnsignedId(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return 0L;
        }
        if (value instanceof Integer i) {
            return i >= 0 ? i.longValue() : 0L;
        }
        if (value instanceof Long l) {
            return l >= 0L ? l : 0L;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseUnsignedLong(text);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    static boolean withinMaxProjectId(long workshopId, long maxProjectId) {
        return workshopId == 0L || Long.compareUnsigned(workshopId, maxProjectId) <= 0;
    }

    static byte[] lookup(String assetId, String ext, long workshopId) {
        if (assetId == null || ext == null) {
            return null;
        }
        if (!"frag".equals(ext) && !"vert".equals(ext)) {
            return null;
        }
        return switch (assetId) {
            case "2078835426" -> withinMaxProjectId(workshopId, MAX_ID_2078835426)
                    ? loadShader(assetId, ext)
                    : null;
            case "2084198056" -> withinMaxProjectId(workshopId, MAX_ID_2084198056)
                    ? loadShader(assetId, ext)
                    : null;
            default -> null;
        };
    }

    private static byte[] loadShader(String assetId, String ext) {
        String key = assetId + "." + ext;
        byte[] cached = SHADER_CACHE.computeIfAbsent(key, SceneZCompat::readShaderResource);
        return cached.clone();
    }

    private static byte[] readShaderResource(String filename) {
        String path = SHADER_RESOURCE_DIR + filename;
        try (InputStream in = SceneZCompat.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing shader resource: " + path);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load shader resource: " + path, e);
        }
    }
}
