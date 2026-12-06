package cn.mirage.common;

/**
 * Strips UTF-8 BOMs, C/C++ comments, and trailing commas from Wallpaper Engine JsonCpp files so
 * strict JSON parsers ({@code org.json} / Gson) can read them without altering string literals.
 */
public final class MirageJsonSanitizer {
    private MirageJsonSanitizer() {}

    public static String sanitizeJsonCpp(String src) {
        if (src == null || src.isEmpty()) {
            return "";
        }
        int start = src.charAt(0) == '\uFEFF' ? 1 : 0;
        final int len = src.length();
        final StringBuilder noComments = new StringBuilder(len - start);
        boolean inStr = false;
        int i = start;
        while (i < len) {
            final char c = src.charAt(i);
            if (inStr) {
                noComments.append(c);
                if (c == '\\' && i + 1 < len) {
                    noComments.append(src.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    inStr = false;
                }
                i++;
            } else if (c == '"') {
                inStr = true;
                noComments.append(c);
                i++;
            } else if (c == '/' && i + 1 < len && src.charAt(i + 1) == '/') {
                i += 2;
                while (i < len && src.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < len && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(i + 2, len);
            } else {
                noComments.append(c);
                i++;
            }
        }
        final int noCommentLen = noComments.length();
        final StringBuilder out = new StringBuilder(noCommentLen);
        inStr = false;
        int j = 0;
        while (j < noCommentLen) {
            final char c = noComments.charAt(j);
            if (inStr) {
                out.append(c);
                if (c == '\\' && j + 1 < noCommentLen) {
                    out.append(noComments.charAt(j + 1));
                    j += 2;
                    continue;
                }
                if (c == '"') {
                    inStr = false;
                }
                j++;
            } else if (c == '"') {
                inStr = true;
                out.append(c);
                j++;
            } else if (c == ',') {
                int k = j + 1;
                while (k < noCommentLen && isJsonWs(noComments.charAt(k))) {
                    k++;
                }
                if (k < noCommentLen
                        && (noComments.charAt(k) == '}' || noComments.charAt(k) == ']')) {
                    j++;
                    continue;
                }
                out.append(',');
                j++;
            } else {
                out.append(c);
                j++;
            }
        }
        return out.toString();
    }

    private static boolean isJsonWs(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\f';
    }
}
