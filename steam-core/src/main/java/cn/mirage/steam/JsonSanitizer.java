package cn.mirage.steam;

import cn.mirage.common.MirageJsonSanitizer;

/**
 * Strips C/C++ comments and trailing commas from Wallpaper Engine JsonCpp files so strict JSON
 * parsers ({@code org.json} / Gson) can read them without losing string contents.
 */
public final class JsonSanitizer {
    private JsonSanitizer() {}

    public static String sanitizeJsonCpp(String src) {
        return MirageJsonSanitizer.sanitizeJsonCpp(src);
    }
}
