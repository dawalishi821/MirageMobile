package cn.mirage.mobilehelper;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lexer and {@code BlendOpacity} macro expander supporting {@link SceneShader}.
 */
final class SceneShaderLexer {
    private static final Pattern RE_DEFINE_BLEND_OPACITY =
            Pattern.compile("#[ \\t]*define[ \\t]+BlendOpacity\\b");

    enum Kind {
        WS, COMMENT, PREPROC, STRING, IDENT, INT_LIT, NUMBER, OP
    }

    static final class Token {
        final Kind kind;
        String text;

        Token(Kind kind, String text) {
            this.kind = kind;
            this.text = text;
        }
    }

    private SceneShaderLexer() {}

    static List<Token> tokenize(String s) {
        int n = s.length();
        List<Token> out = new ArrayList<>(Math.max(16, n / 4));
        int i = 0;
        boolean lineStart = true;
        while (i < n) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\f' || c == '\n') {
                int start = i;
                while (i < n) {
                    char w = s.charAt(i);
                    if (w == '\n') {
                        lineStart = true;
                        i++;
                    } else if (w == ' ' || w == '\t' || w == '\r' || w == '\f') {
                        i++;
                    } else {
                        break;
                    }
                }
                out.add(new Token(Kind.WS, s.substring(start, i)));
                continue;
            }
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                int eol = s.indexOf('\n', i + 2);
                int end = eol < 0 ? n : eol;
                out.add(new Token(Kind.COMMENT, s.substring(i, end)));
                i = end;
                continue;
            }
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int close = s.indexOf("*/", i + 2);
                int end = close < 0 ? n : close + 2;
                out.add(new Token(Kind.COMMENT, s.substring(i, end)));
                i = end;
                continue;
            }
            if (c == '#' && lineStart) {
                int start = i;
                while (i < n) {
                    int eol = s.indexOf('\n', i);
                    if (eol < 0) {
                        i = n;
                        break;
                    }
                    int beforeNl = eol - 1;
                    while (beforeNl >= start && s.charAt(beforeNl) == '\r') {
                        beforeNl--;
                    }
                    if (beforeNl >= start && s.charAt(beforeNl) == '\\') {
                        i = eol + 1;
                    } else {
                        i = eol;
                        break;
                    }
                }
                out.add(new Token(Kind.PREPROC, s.substring(start, i)));
                lineStart = false;
                continue;
            }
            lineStart = false;
            if (c == '"') {
                int start = i++;
                while (i < n) {
                    char sc = s.charAt(i++);
                    if (sc == '\\' && i < n) {
                        i++;
                    } else if (sc == '"' || sc == '\n') {
                        break;
                    }
                }
                out.add(new Token(Kind.STRING, s.substring(start, i)));
                continue;
            }
            if (isIdentStart(c)) {
                int start = i++;
                while (i < n && isIdentPart(s.charAt(i))) {
                    i++;
                }
                out.add(new Token(Kind.IDENT, s.substring(start, i)));
                continue;
            }
            if (isAsciiDigit(c) || (c == '.' && i + 1 < n && isAsciiDigit(s.charAt(i + 1)))) {
                int start = i;
                boolean isBareInt = true;
                if (c == '0' && i + 1 < n && (s.charAt(i + 1) == 'x' || s.charAt(i + 1) == 'X')) {
                    isBareInt = false;
                    i += 2;
                    while (i < n && isHexDigit(s.charAt(i))) {
                        i++;
                    }
                    if (i < n && (s.charAt(i) == 'u' || s.charAt(i) == 'U')) {
                        i++;
                    }
                } else {
                    if (c == '.') {
                        isBareInt = false;
                        i++;
                    }
                    while (i < n && isAsciiDigit(s.charAt(i))) {
                        i++;
                    }
                    if (i < n && s.charAt(i) == '.') {
                        isBareInt = false;
                        i++;
                        while (i < n && isAsciiDigit(s.charAt(i))) {
                            i++;
                        }
                    }
                    if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                        int exp = i + 1;
                        if (exp < n && (s.charAt(exp) == '+' || s.charAt(exp) == '-')) {
                            exp++;
                        }
                        int digStart = exp;
                        while (exp < n && isAsciiDigit(s.charAt(exp))) {
                            exp++;
                        }
                        if (exp > digStart) {
                            isBareInt = false;
                            i = exp;
                        }
                    }
                    if (i < n && (s.charAt(i) == 'f' || s.charAt(i) == 'F'
                            || s.charAt(i) == 'u' || s.charAt(i) == 'U')) {
                        isBareInt = false;
                        i++;
                    }
                }
                out.add(new Token(isBareInt ? Kind.INT_LIT : Kind.NUMBER, s.substring(start, i)));
                continue;
            }
            if (i + 2 < n) {
                String tri = s.substring(i, i + 3);
                if ("<<=".equals(tri) || ">>=".equals(tri)) {
                    out.add(new Token(Kind.OP, tri));
                    i += 3;
                    continue;
                }
            }
            if (i + 1 < n) {
                String di = s.substring(i, i + 2);
                if ("<<".equals(di) || ">>".equals(di) || "<=".equals(di) || ">=".equals(di)
                        || "==".equals(di) || "!=".equals(di) || "&&".equals(di) || "||".equals(di)
                        || "+=".equals(di) || "-=".equals(di) || "*=".equals(di) || "/=".equals(di)
                        || "%=".equals(di) || "&=".equals(di) || "|=".equals(di) || "^=".equals(di)
                        || "++".equals(di) || "--".equals(di)) {
                    out.add(new Token(Kind.OP, di));
                    i += 2;
                    continue;
                }
            }
            out.add(new Token(Kind.OP, String.valueOf(c)));
            i++;
        }
        return out;
    }

    static String expandBlendOpacityAll(String input) {
        int[] budget = {4 * 1024 * 1024};
        String current = input;
        for (int pass = 0; pass < 8; pass++) {
            String next = expandBlendOpacityOnce(current, budget);
            if (next.equals(current)) {
                break;
            }
            current = next;
        }
        return current;
    }

    private static String expandBlendOpacityOnce(String input, int[] expansionBudget) {
        final String needle = "BlendOpacity";
        int len = input.length();
        StringBuilder out = new StringBuilder(len);
        Matcher defineMatcher = RE_DEFINE_BLEND_OPACITY.matcher(input);
        int pos = 0;
        boolean ignoreNext = false;

        while (pos < len) {
            char ch = input.charAt(pos);
            if (ch == '/' && pos + 1 < len && input.charAt(pos + 1) == '/') {
                int eol = input.indexOf('\n', pos + 2);
                int end = eol < 0 ? len : eol;
                out.append(input, pos, end);
                pos = end;
                continue;
            }
            if (ch == '/' && pos + 1 < len && input.charAt(pos + 1) == '*') {
                int close = input.indexOf("*/", pos + 2);
                int end = close < 0 ? len : close + 2;
                out.append(input, pos, end);
                pos = end;
                continue;
            }
            if (ch == '#' && isAtLineStart(input, pos)) {
                defineMatcher.region(pos, len);
                if (defineMatcher.lookingAt()) {
                    ignoreNext = true;
                }
            }
            if (input.startsWith(needle, pos)) {
                if (ignoreNext) {
                    ignoreNext = false;
                    out.append('B');
                    pos++;
                    continue;
                }
                boolean prevOk = pos == 0 || !isIdentPart(input.charAt(pos - 1));
                int openParen = pos + needle.length();
                while (openParen < len && isAsciiWhitespace(input.charAt(openParen))) {
                    openParen++;
                }
                if (prevOk && openParen < len && input.charAt(openParen) == '(') {
                    List<String> args = new ArrayList<>(4);
                    int closeParen = parseMacroArgs(input, openParen, args);
                    if (closeParen >= 0 && args.size() == 4) {
                        String a = args.get(0).trim();
                        String b = args.get(1).trim();
                        String f = args.get(2).trim();
                        String o = args.get(3).trim();
                        int expansionLen =
                                2 * a.length() + b.length() + f.length() + o.length() + 10;
                        if (expansionLen <= expansionBudget[0]) {
                            expansionBudget[0] -= expansionLen;
                            out.append("mix(").append(a).append(',').append(f)
                                    .append('(').append(a).append(',').append(b)
                                    .append("),").append(o).append(')');
                            pos = closeParen + 1;
                            continue;
                        }
                    }
                }
            }
            out.append(ch);
            pos++;
        }
        return out.toString();
    }

    private static int parseMacroArgs(String s, int openParen, List<String> args) {
        int depth = 0;
        int argStart = openParen + 1;
        int len = s.length();
        for (int i = openParen; i < len; i++) {
            char c = s.charAt(i);
            if (c == '/' && i + 1 < len && s.charAt(i + 1) == '/') {
                int eol = s.indexOf('\n', i + 2);
                i = eol < 0 ? len - 1 : eol;
                continue;
            }
            if (c == '/' && i + 1 < len && s.charAt(i + 1) == '*') {
                int close = s.indexOf("*/", i + 2);
                i = close < 0 ? len - 1 : close + 1;
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    args.add(s.substring(argStart, i));
                    return i;
                }
            } else if (c == ',' && depth == 1) {
                args.add(s.substring(argStart, i));
                argStart = i + 1;
            }
        }
        return -1;
    }

    private static boolean isAtLineStart(String input, int pos) {
        int i = pos - 1;
        while (i >= 0) {
            char c = input.charAt(i);
            if (c == '\n') {
                return true;
            }
            if (c != ' ' && c != '\t') {
                return false;
            }
            i--;
        }
        return true;
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || isAsciiDigit(c);
    }

    private static boolean isAsciiWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0B;
    }
}
