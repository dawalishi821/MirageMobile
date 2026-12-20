package cn.mirage.mobilehelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** Writes reduced scene descriptions with the desktop exporter's JSON formatting. */
final class SceneJson {
    private static final String NEWLINE = "\r\n";
    private static final int LINE_WIDTH = 74;
    private static final MathContext REAL_PRECISION = new MathContext(8, RoundingMode.HALF_EVEN);
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    static JSONObject parseObject(byte[] bytes) throws JSONException {
        boolean hasBom = hasUtf8Bom(bytes);
        String text = hasBom
                ? new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8)
                : new String(bytes, StandardCharsets.UTF_8);
        return parseObject(text);
    }

    static JSONObject parseObject(String raw) throws JSONException {
        String text = raw.startsWith("\uFEFF") ? raw.substring(1) : raw;
        enforceNestingDepthLimit(text, MAX_WRITE_DEPTH);
        try {
            return new JSONObject(text);
        } catch (JSONException ignored) {
            String sanitized = cn.mirage.steam.JsonSanitizer.sanitizeJsonCpp(text);
            enforceNestingDepthLimit(sanitized, MAX_WRITE_DEPTH);
            return new JSONObject(sanitized);
        }
    }

    private static void enforceNestingDepthLimit(String text, int maxDepth) throws JSONException {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '{' || c == '[') {
                depth++;
                if (depth > maxDepth) {
                    throw new JSONException(AppLocale.tr("JSON 嵌套层级过深", "JSON nesting too deep"));
                }
            } else if (c == '}' || c == ']') {
                depth = Math.max(0, depth - 1);
            }
        }
    }

    private static final int MAX_WRITE_DEPTH = 128;

    static boolean isStrictJson(byte[] bytes) {
        if (hasUtf8Bom(bytes)) {
            return false;
        }
        final String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ignored) {
            return false;
        }
        if (text.startsWith("\uFEFF")) {
            return false;
        }
        return StrictJsonValidator.isValidObject(text);
    }

    private static final class StrictJsonValidator {
        private final String s;
        private int pos;
        private int depth;

        private StrictJsonValidator(String s) {
            this.s = s;
        }

        static boolean isValidObject(String s) {
            StrictJsonValidator v = new StrictJsonValidator(s);
            v.skipWs();
            if (!v.parseObject()) {
                return false;
            }
            v.skipWs();
            return v.pos == s.length();
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private boolean parseValue() {
            skipWs();
            if (pos >= s.length()) {
                return false;
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> matchLiteral("true");
                case 'f' -> matchLiteral("false");
                case 'n' -> matchLiteral("null");
                default -> (c == '-' || (c >= '0' && c <= '9')) && parseNumber();
            };
        }

        private boolean parseObject() {
            if (pos >= s.length() || s.charAt(pos) != '{') {
                return false;
            }
            if (++depth > MAX_WRITE_DEPTH) {
                return false;
            }
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                depth--;
                return true;
            }
            while (true) {
                skipWs();
                if (!parseString()) {
                    return false;
                }
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    return false;
                }
                pos++;
                if (!parseValue()) {
                    return false;
                }
                skipWs();
                if (pos >= s.length()) {
                    return false;
                }
                char c = s.charAt(pos++);
                if (c == '}') {
                    depth--;
                    return true;
                }
                if (c != ',') {
                    return false;
                }
            }
        }

        private boolean parseArray() {
            if (pos >= s.length() || s.charAt(pos) != '[') {
                return false;
            }
            if (++depth > MAX_WRITE_DEPTH) {
                return false;
            }
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                depth--;
                return true;
            }
            while (true) {
                if (!parseValue()) {
                    return false;
                }
                skipWs();
                if (pos >= s.length()) {
                    return false;
                }
                char c = s.charAt(pos++);
                if (c == ']') {
                    depth--;
                    return true;
                }
                if (c != ',') {
                    return false;
                }
            }
        }

        private boolean parseString() {
            if (pos >= s.length() || s.charAt(pos) != '"') {
                return false;
            }
            pos++;
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return true;
                }
                if (c < 0x20) {
                    return false;
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        return false;
                    }
                    char esc = s.charAt(pos++);
                    if (esc == '"' || esc == '\\' || esc == '/' || esc == 'b'
                            || esc == 'f' || esc == 'n' || esc == 'r' || esc == 't') {
                        continue;
                    }
                    if (esc == 'u') {
                        if (pos + 4 > s.length()) {
                            return false;
                        }
                        for (int i = 0; i < 4; i++) {
                            char h = s.charAt(pos++);
                            boolean hex = (h >= '0' && h <= '9')
                                    || (h >= 'a' && h <= 'f')
                                    || (h >= 'A' && h <= 'F');
                            if (!hex) {
                                return false;
                            }
                        }
                        continue;
                    }
                    return false;
                }
            }
            return false;
        }

        private boolean parseNumber() {
            if (s.charAt(pos) == '-') {
                pos++;
                if (pos >= s.length()) {
                    return false;
                }
            }
            char first = s.charAt(pos);
            if (first == '0') {
                pos++;
            } else if (first >= '1' && first <= '9') {
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            } else {
                return false;
            }
            if (pos < s.length() && s.charAt(pos) == '.') {
                pos++;
                int start = pos;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == start) {
                    return false;
                }
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                int start = pos;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == start) {
                    return false;
                }
            }
            return true;
        }

        private boolean matchLiteral(String literal) {
            if (s.startsWith(literal, pos)) {
                pos += literal.length();
                return true;
            }
            return false;
        }
    }

    private static boolean hasUtf8Bom(byte[] bytes) {
        return bytes.length >= 3
                && (bytes[0] & 0xff) == 0xef
                && (bytes[1] & 0xff) == 0xbb
                && (bytes[2] & 0xff) == 0xbf;
    }

    static byte[] encode(JSONObject object) throws JSONException {
        var output = new StringBuilder();
        write(output, object, 0, false);
        return output.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void write(StringBuilder out, Object value, int depth, boolean member) throws JSONException {
        if (depth > MAX_WRITE_DEPTH) {
            throw new JSONException(AppLocale.tr("JSON 嵌套层级过深", "JSON nesting too deep"));
        }
        if (value instanceof JSONObject object) {
            if (object.length() == 0) { out.append("{}"); return; }
            var keys = new ArrayList<String>(object.length());
            object.keys().forEachRemaining(keys::add);
            keys.sort(SceneJson::compareKeys);
            open(out, '{', depth, member);
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                indent(out, depth + 1);
                String key = keys.get(i);
                quote(out, key);
                out.append(" : ");
                write(out, object.get(key), depth + 1, true);
            }
            indent(out, depth);
            out.append('}');
        } else if (value instanceof JSONArray array) {
            if (array.length() == 0) { out.append("[]"); return; }
            String inline = inlineArray(array);
            if (inline != null) { out.append(inline); return; }
            open(out, '[', depth, member);
            for (int i = 0; i < array.length(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                indent(out, depth + 1);
                write(out, array.get(i), depth + 1, false);
            }
            indent(out, depth);
            out.append(']');
        } else if (value instanceof Number number) {
            out.append(numberText(number));
        } else if (value instanceof String string) {
            quote(out, string);
        } else {
            out.append(value);
        }
    }

    private static String inlineArray(JSONArray array) throws JSONException {
        if (array.length() * 3 >= LINE_WIDTH) {
            return null;
        }
        var buf = new StringBuilder("[ ");
        for (int i = 0; i < array.length(); i++) {
            Object value = array.get(i);
            if (value instanceof JSONObject object && object.length() > 0
                    || value instanceof JSONArray child && child.length() > 0
                    || value instanceof String text && text.length() >= LINE_WIDTH) {
                return null;
            }
            if (i > 0) {
                buf.append(", ");
            }
            write(buf, value, 0, false);
            if (buf.length() + 2 >= LINE_WIDTH) {
                return null;
            }
        }
        String inline = buf.append(" ]").toString();
        return inline.getBytes(StandardCharsets.UTF_8).length < LINE_WIDTH ? inline : null;
    }

    private static String numberText(Number number) {
        if (!(number instanceof Double || number instanceof Float || number instanceof BigDecimal)) {
            return number.toString();
        }
        double value = number.doubleValue();
        if (!Double.isFinite(value)) {
            return "null";
        }
        if (value == 0) {
            return Double.doubleToRawLongBits(value) < 0 ? "-0.0" : "0.0";
        }
        BigDecimal rounded = new BigDecimal(value, REAL_PRECISION).stripTrailingZeros();
        int exponent = rounded.precision() - rounded.scale() - 1;
        if (exponent < -4 || exponent >= 8) {
            int magnitude = Math.abs(exponent);
            return rounded.movePointLeft(exponent).toPlainString() + (exponent < 0 ? "e-" : "e+")
                    + (magnitude < 10 ? "0" : "") + magnitude;
        }
        String plain = rounded.toPlainString();
        return rounded.scale() <= 0 ? plain + ".0" : plain;
    }

    private static int compareKeys(String a, String b) {
        int i = 0;
        while (i < a.length() && i < b.length()) {
            int x = a.codePointAt(i), y = b.codePointAt(i);
            if (x != y) {
                return Integer.compare(x, y);
            }
            i += Character.charCount(x);
        }
        return Integer.compare(a.length(), b.length());
    }

    private static void open(StringBuilder out, char marker, int depth, boolean member) {
        if (member) {
            indent(out, depth);
        }
        out.append(marker);
    }

    private static void indent(StringBuilder out, int depth) {
        out.append(NEWLINE);
        for (int i = 0; i < depth; i++) {
            out.append('\t');
        }
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"', '\\' -> out.append('\\').append(c);
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 32) {
                        out.append("\\u00").append(HEX[c >>> 4]).append(HEX[c & 15]);
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
