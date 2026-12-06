package cn.mirage.scene;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java fail-open compiler and evaluator for Wallpaper Engine property {@code condition} expressions.
 */
final class ScenePropertyCondition {
    private ScenePropertyCondition() {}

    /**
     * Compiled AST representation of a condition expression for allocation-free repeated evaluation.
     */
    public static final class Compiled {
        private static final Compiled ALWAYS_TRUE =
                new Compiled(null, Collections.emptySet());

        private final Node        root;
        private final Set<String> referencedKeys;

        private Compiled(Node root, Set<String> referencedKeys) {
            this.root = root;
            this.referencedKeys = referencedKeys;
        }

        /** Evaluates the compiled condition against {@code values}; fails open to {@code true}. */
        public boolean evaluate(Map<String, String> values) {
            return root == null || root.eval(values).isTruthy();
        }

        /** Returns {@code true} when the condition trivially or fail-openly matches all states. */
        public boolean isAlwaysTrue() {
            return root == null;
        }

        /** Returns the unmodifiable set of property keys read when evaluating this condition. */
        public Set<String> getReferencedKeys() {
            return referencedKeys;
        }
    }

    /**
     * Compiles a Wallpaper Engine {@code condition} expression once for repeated evaluations.
     * Blank inputs and syntax errors fail open and return an always-true {@link Compiled} instance.
     */
    public static Compiled compile(String condition) {
        if (condition == null) {
            return Compiled.ALWAYS_TRUE;
        }
        final String trimmed = condition.trim();
        if (trimmed.isEmpty() || trimmed.length() > 4096) {
            return Compiled.ALWAYS_TRUE;
        }
        try {
            final List<Token> tokens = tokenize(trimmed);
            if (tokens.isEmpty()) {
                return Compiled.ALWAYS_TRUE;
            }
            final Parser parser = new Parser(tokens);
            final Node root = parser.parseOr();
            if (parser.hasMore()) {
                return Compiled.ALWAYS_TRUE;
            }
            return new Compiled(root, Collections.unmodifiableSet(parser.referencedKeys));
        } catch (ParseException ignored) {
            return Compiled.ALWAYS_TRUE;
        }
    }

    /**
     * Evaluates a Wallpaper Engine {@code condition} expression against effective property values.
     * Any syntax error or unsupported construct fails open and returns {@code true}.
     */
    public static boolean evaluate(String condition, Map<String, String> values) {
        return compile(condition).evaluate(values);
    }

    private enum TokenType {
        IDENT,
        NUMBER,
        STRING,
        OR_OR,
        AND_AND,
        EQ,
        NEQ,
        STRICT_EQ,
        STRICT_NEQ,
        LT,
        LE,
        GT,
        GE,
        BANG,
        PLUS,
        MINUS,
        LPAREN,
        RPAREN,
        LBRACKET,
        RBRACKET,
        COMMA,
        DOT
    }

    private static final class Token {
        final TokenType type;
        final String    text;

        Token(TokenType type, String text) {
            this.type = type;
            this.text = text;
        }
    }

    private static final class ParseException extends RuntimeException {
        ParseException(String msg) {
            super(msg);
        }
    }

    private static final class Val {
        static final Val TRUE         = new Val("true", false, true, true, true, 1.0, false, false);
        static final Val FALSE        = new Val("false", false, true, false, true, 0.0, false, false);
        static final Val EMPTY_STRING = new Val("", false, false, false, false, 0.0, true, false);
        static final Val NULL         = new Val("", true, false, false, false, 0.0, false, false);

        final String  str;
        final boolean isNull;
        final boolean isBool;
        final boolean boolVal;
        final boolean isNum;
        final double  numVal;
        final boolean isStringLiteral;
        final boolean isNumLiteral;

        private Val(
                String str,
                boolean isNull,
                boolean isBool,
                boolean boolVal,
                boolean isNum,
                double numVal,
                boolean isStringLiteral,
                boolean isNumLiteral) {
            this.str = str;
            this.isNull = isNull;
            this.isBool = isBool;
            this.boolVal = boolVal;
            this.isNum = isNum;
            this.numVal = numVal;
            this.isStringLiteral = isStringLiteral;
            this.isNumLiteral = isNumLiteral;
        }

        static Val ofBool(boolean b) {
            return b ? TRUE : FALSE;
        }

        static Val ofNumber(double d) {
            if (!Double.isFinite(d)) {
                return new Val("0", false, false, false, true, 0.0, false, true);
            }
            return new Val(Double.toString(d), false, false, false, true, d, false, true);
        }

        static Val ofString(String s) {
            if (s == null || s.isEmpty()) {
                return EMPTY_STRING;
            }
            return new Val(s, false, false, false, false, 0.0, true, false);
        }

        private static boolean isLeadingZeroIntegerString(String s) {
            final int start = (s.startsWith("-") || s.startsWith("+")) ? 1 : 0;
            return s.length() - start > 1
                    && s.charAt(start) == '0'
                    && s.charAt(start + 1) >= '0'
                    && s.charAt(start + 1) <= '9';
        }

        static Val fromProperty(String raw) {
            if (raw == null) {
                return NULL;
            }
            final String s = raw.trim();
            if ("true".equalsIgnoreCase(s)) {
                return TRUE;
            }
            if ("false".equalsIgnoreCase(s)) {
                return FALSE;
            }
            if (!s.isEmpty() && !isLeadingZeroIntegerString(s)) {
                try {
                    final double d = Double.parseDouble(s);
                    if (Double.isFinite(d)) {
                        return new Val(s, false, false, false, true, d, false, false);
                    }
                } catch (NumberFormatException ignored) {
                    // Ignored: invalid numeric input falls back to default.
                }
            }
            return s.isEmpty() ? EMPTY_STRING : new Val(s, false, false, false, false, 0.0, false, false);
        }

        boolean isTruthy() {
            if (isNull) {
                return false;
            }
            if (isBool) {
                return boolVal;
            }
            if (isNum) {
                return numVal != 0.0;
            }
            final String t = str.trim();
            return !t.isEmpty() && !"false".equalsIgnoreCase(t) && !"0".equals(t);
        }
    }

    private interface Node {
        Val eval(Map<String, String> values);
    }

    private static final class LiteralNode implements Node {
        private final Val value;

        LiteralNode(Val value) {
            this.value = value;
        }

        @Override
        public Val eval(Map<String, String> values) {
            return value;
        }
    }

    private static final class PropRefNode implements Node {
        private final String key;

        PropRefNode(String key) {
            this.key = key;
        }

        @Override
        public Val eval(Map<String, String> values) {
            return Val.fromProperty(values != null ? values.get(key) : null);
        }
    }

    private static final class NotNode implements Node {
        private final Node inner;

        NotNode(Node inner) {
            this.inner = inner;
        }

        @Override
        public Val eval(Map<String, String> values) {
            return Val.ofBool(!inner.eval(values).isTruthy());
        }
    }

    private static final class OrNode implements Node {
        private final Node left;
        private final Node right;

        OrNode(Node left, Node right) {
            this.left = left;
            this.right = right;
        }

        @Override
        public Val eval(Map<String, String> values) {
            final Val lv = left.eval(values);
            return lv.isTruthy() ? lv : right.eval(values);
        }
    }

    private static final class AndNode implements Node {
        private final Node left;
        private final Node right;

        AndNode(Node left, Node right) {
            this.left = left;
            this.right = right;
        }

        @Override
        public Val eval(Map<String, String> values) {
            final Val lv = left.eval(values);
            return lv.isTruthy() ? right.eval(values) : lv;
        }
    }

    private static final class UnaryPlusNode implements Node {
        private final Node inner;

        UnaryPlusNode(Node inner) {
            this.inner = inner;
        }

        @Override
        public Val eval(Map<String, String> values) {
            final Double n = tryNumeric(inner.eval(values));
            return Val.ofNumber(n != null ? n : 0.0);
        }
    }

    private static final class UnaryMinusNode implements Node {
        private final Node inner;

        UnaryMinusNode(Node inner) {
            this.inner = inner;
        }

        @Override
        public Val eval(Map<String, String> values) {
            final Double n = tryNumeric(inner.eval(values));
            return Val.ofNumber(n != null ? -n : 0.0);
        }
    }

    private static final class EqNode implements Node {
        private final boolean strict;
        private final boolean negate;
        private final Node    left;
        private final Node    right;

        EqNode(boolean strict, boolean negate, Node left, Node right) {
            this.strict = strict;
            this.negate = negate;
            this.left = left;
            this.right = right;
        }

        @Override
        public Val eval(Map<String, String> values) {
            final Val lv = left.eval(values);
            final Val rv = right.eval(values);
            final boolean eq = strict ? strictEqualsVal(lv, rv) : equalsVal(lv, rv);
            return Val.ofBool(negate != eq);
        }
    }

    private static final class RelNode implements Node {
        private final TokenType op;
        private final Node      left;
        private final Node      right;

        RelNode(TokenType op, Node left, Node right) {
            this.op = op;
            this.left = left;
            this.right = right;
        }

        @Override
        public Val eval(Map<String, String> values) {
            final Val l = left.eval(values);
            final Val r = right.eval(values);
            final Double ln = tryNumeric(l);
            final Double rn = tryNumeric(r);
            if (ln == null || rn == null) {
                return Val.FALSE;
            }
            switch (op) {
                case LT: return Val.ofBool(ln < rn);
                case LE: return Val.ofBool(ln <= rn);
                case GT: return Val.ofBool(ln > rn);
                case GE: return Val.ofBool(ln >= rn);
                default: return Val.FALSE;
            }
        }
    }

    private static final class ArrayIncludesNode implements Node {
        private final List<Node> items;
        private final Node       needle;

        ArrayIncludesNode(List<Node> items, Node needle) {
            this.items = items;
            this.needle = needle;
        }

        @Override
        public Val eval(Map<String, String> values) {
            final Val target = needle.eval(values);
            for (Node item : items) {
                if (strictEqualsVal(item.eval(values), target)) {
                    return Val.TRUE;
                }
            }
            return Val.FALSE;
        }
    }

    private static boolean equalsVal(Val a, Val b) {
        if (a.isNull || b.isNull) {
            return a.isNull && b.isNull;
        }
        if (a.isNum && b.isNum) {
            return Math.abs(a.numVal - b.numVal) < 1e-6;
        }
        if ((a.isStringLiteral && b.isStringLiteral)
                || (!a.isNum && !a.isBool && !b.isNum && !b.isBool)) {
            return a.str.equals(b.str);
        }
        final Double aNum = tryNumeric(a);
        final Double bNum = tryNumeric(b);
        if (aNum != null && bNum != null) {
            return Math.abs(aNum - bNum) < 1e-6;
        }
        return a.str.trim().equals(b.str.trim());
    }

    private static boolean strictEqualsVal(Val a, Val b) {
        if (a.isNull || b.isNull) {
            return a.isNull && b.isNull;
        }
        if (a.isBool || b.isBool) {
            return a.isBool && b.isBool && a.boolVal == b.boolVal;
        }
        if (a.isStringLiteral || b.isStringLiteral) {
            if (a.isStringLiteral && b.isStringLiteral) {
                return a.str.equals(b.str);
            }
            // Literal string compared to numeric literal (e.g. '1' === 1) is strictly false.
            final Val other = a.isStringLiteral ? b : a;
            if (other.isNumLiteral) {
                return false;
            }
            return a.str.equals(b.str);
        }
        if (a.isNum && b.isNum) {
            return Math.abs(a.numVal - b.numVal) < 1e-6;
        }
        return a.str.equals(b.str);
    }

    private static Double tryNumeric(Val v) {
        if (v.isNull) {
            return null;
        }
        if (v.isNum) {
            return v.numVal;
        }
        final String s = v.str.trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            final double d = Double.parseDouble(s);
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean isNumberStart(String s, int i) {
        final char c = s.charAt(i);
        if (c >= '0' && c <= '9') {
            return true;
        }
        if (c == '.' && i + 1 < s.length()) {
            final char next = s.charAt(i + 1);
            return next >= '0' && next <= '9';
        }
        return false;
    }

    private static List<Token> tokenize(String s) {
        final List<Token> out = new ArrayList<>();
        final int n = s.length();
        int i = 0;
        while (i < n) {
            final char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (i + 1 < n) {
                final char next = s.charAt(i + 1);
                if (c == '|' && next == '|') {
                    out.add(new Token(TokenType.OR_OR, "||"));
                    i += 2;
                    continue;
                }
                if (c == '&' && next == '&') {
                    out.add(new Token(TokenType.AND_AND, "&&"));
                    i += 2;
                    continue;
                }
                if (c == '=' && next == '=') {
                    if (i + 2 < n && s.charAt(i + 2) == '=') {
                        out.add(new Token(TokenType.STRICT_EQ, "==="));
                        i += 3;
                    } else {
                        out.add(new Token(TokenType.EQ, "=="));
                        i += 2;
                    }
                    continue;
                }
                if (c == '!' && next == '=') {
                    if (i + 2 < n && s.charAt(i + 2) == '=') {
                        out.add(new Token(TokenType.STRICT_NEQ, "!=="));
                        i += 3;
                    } else {
                        out.add(new Token(TokenType.NEQ, "!="));
                        i += 2;
                    }
                    continue;
                }
                if (c == '<' && next == '=') {
                    out.add(new Token(TokenType.LE, "<="));
                    i += 2;
                    continue;
                }
                if (c == '>' && next == '=') {
                    out.add(new Token(TokenType.GE, ">="));
                    i += 2;
                    continue;
                }
            }
            if (isNumberStart(s, i)) {
                final int start = i;
                boolean seenDot = false;
                while (i < n) {
                    final char nc = s.charAt(i);
                    if (nc >= '0' && nc <= '9') {
                        i++;
                    } else if (nc == '.' && !seenDot) {
                        seenDot = true;
                        i++;
                    } else {
                        break;
                    }
                }
                if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                    int expPos = i + 1;
                    if (expPos < n && (s.charAt(expPos) == '+' || s.charAt(expPos) == '-')) {
                        expPos++;
                    }
                    final int digitStart = expPos;
                    while (expPos < n && s.charAt(expPos) >= '0' && s.charAt(expPos) <= '9') {
                        expPos++;
                    }
                    if (expPos > digitStart) {
                        i = expPos;
                    }
                }
                out.add(new Token(TokenType.NUMBER, s.substring(start, i)));
                continue;
            }
            switch (c) {
                case '<': out.add(new Token(TokenType.LT, "<")); i++; continue;
                case '>': out.add(new Token(TokenType.GT, ">")); i++; continue;
                case '!': out.add(new Token(TokenType.BANG, "!")); i++; continue;
                case '+': out.add(new Token(TokenType.PLUS, "+")); i++; continue;
                case '-': out.add(new Token(TokenType.MINUS, "-")); i++; continue;
                case '(': out.add(new Token(TokenType.LPAREN, "(")); i++; continue;
                case ')': out.add(new Token(TokenType.RPAREN, ")")); i++; continue;
                case '[': out.add(new Token(TokenType.LBRACKET, "[")); i++; continue;
                case ']': out.add(new Token(TokenType.RBRACKET, "]")); i++; continue;
                case ',': out.add(new Token(TokenType.COMMA, ",")); i++; continue;
                case '.': out.add(new Token(TokenType.DOT, ".")); i++; continue;
                default: break;
            }
            if (c == '\'' || c == '"') {
                final char quote = c;
                i++;
                final StringBuilder sb = new StringBuilder();
                boolean closed = false;
                while (i < n) {
                    final char sc = s.charAt(i++);
                    if (sc == '\\' && i < n) {
                        final char esc = s.charAt(i++);
                        switch (esc) {
                            case 'n': sb.append('\n'); break;
                            case 'r': sb.append('\r'); break;
                            case 't': sb.append('\t'); break;
                            default: sb.append(esc); break;
                        }
                    } else if (sc == quote) {
                        closed = true;
                        break;
                    } else {
                        sb.append(sc);
                    }
                }
                if (!closed) {
                    throw new ParseException("unterminated string");
                }
                out.add(new Token(TokenType.STRING, sb.toString()));
                continue;
            }
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == '$') {
                final int start = i;
                i++;
                while (i < n) {
                    final char ic = s.charAt(i);
                    if ((ic >= 'a' && ic <= 'z') || (ic >= 'A' && ic <= 'Z')
                            || (ic >= '0' && ic <= '9') || ic == '_' || ic == '$') {
                        i++;
                    } else {
                        break;
                    }
                }
                out.add(new Token(TokenType.IDENT, s.substring(start, i)));
                continue;
            }
            throw new ParseException("unexpected character: " + c);
        }
        return out;
    }

    private static final class Parser {
        private static final int MAX_DEPTH = 64;
        private static final int MAX_NODES = 256;
        private final List<Token> tokens;
        final         Set<String> referencedKeys = new LinkedHashSet<>();
        private       int         pos            = 0;
        private       int         depth          = 0;
        private       int         nodeCount      = 0;

        Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        private <T extends Node> T countNode(T node) {
            if (++nodeCount > MAX_NODES) {
                throw new ParseException("expression complexity limit exceeded");
            }
            return node;
        }

        private void enterRecursion() {
            if (++depth > MAX_DEPTH) {
                throw new ParseException("expression nesting limit exceeded");
            }
        }

        private void exitRecursion() {
            depth--;
        }

        boolean hasMore() {
            return pos < tokens.size();
        }

        private Token peek() {
            return pos < tokens.size() ? tokens.get(pos) : null;
        }

        private boolean match(TokenType type) {
            final Token t = peek();
            if (t != null && t.type == type) {
                pos++;
                return true;
            }
            return false;
        }

        private Token expect(TokenType type) {
            final Token t = peek();
            if (t == null || t.type != type) {
                throw new ParseException("expected " + type);
            }
            pos++;
            return t;
        }

        Node parseOr() {
            Node left = parseAnd();
            while (match(TokenType.OR_OR)) {
                left = countNode(new OrNode(left, parseAnd()));
            }
            return left;
        }

        private Node parseAnd() {
            Node left = parseEquality();
            while (match(TokenType.AND_AND)) {
                left = countNode(new AndNode(left, parseEquality()));
            }
            return left;
        }

        private Node parseEquality() {
            Node left = parseRelational();
            while (true) {
                if (match(TokenType.STRICT_EQ)) {
                    left = countNode(new EqNode(true, false, left, parseRelational()));
                } else if (match(TokenType.STRICT_NEQ)) {
                    left = countNode(new EqNode(true, true, left, parseRelational()));
                } else if (match(TokenType.EQ)) {
                    left = countNode(new EqNode(false, false, left, parseRelational()));
                } else if (match(TokenType.NEQ)) {
                    left = countNode(new EqNode(false, true, left, parseRelational()));
                } else {
                    return left;
                }
            }
        }

        private Node parseRelational() {
            Node left = parseUnary();
            while (true) {
                final Token t = peek();
                if (t == null) {
                    return left;
                }
                if (t.type != TokenType.LT && t.type != TokenType.LE
                        && t.type != TokenType.GT && t.type != TokenType.GE) {
                    return left;
                }
                pos++;
                left = countNode(new RelNode(t.type, left, parseUnary()));
            }
        }

        private Node parseUnary() {
            if (match(TokenType.BANG)) {
                enterRecursion();
                try {
                    return countNode(new NotNode(parseUnary()));
                } finally {
                    exitRecursion();
                }
            }
            if (match(TokenType.PLUS)) {
                enterRecursion();
                try {
                    return countNode(new UnaryPlusNode(parseUnary()));
                } finally {
                    exitRecursion();
                }
            }
            if (match(TokenType.MINUS)) {
                enterRecursion();
                try {
                    return countNode(new UnaryMinusNode(parseUnary()));
                } finally {
                    exitRecursion();
                }
            }
            return parsePrimary();
        }

        private Node parsePrimary() {
            final Token t = peek();
            if (t == null) {
                throw new ParseException("unexpected eof");
            }
            if (match(TokenType.LPAREN)) {
                enterRecursion();
                try {
                    final Node v = parseOr();
                    expect(TokenType.RPAREN);
                    return v;
                } finally {
                    exitRecursion();
                }
            }
            if (match(TokenType.LBRACKET)) {
                enterRecursion();
                try {
                    final List<Node> items = new ArrayList<>();
                    while (peek() != null && peek().type != TokenType.RBRACKET) {
                        items.add(parseOr());
                        if (!match(TokenType.COMMA)) {
                            break;
                        }
                    }
                    expect(TokenType.RBRACKET);
                    expect(TokenType.DOT);
                    final Token method = expect(TokenType.IDENT);
                    if (!"includes".equals(method.text)) {
                        throw new ParseException("unsupported array method: " + method.text);
                    }
                    expect(TokenType.LPAREN);
                    final Node needle = parseOr();
                    expect(TokenType.RPAREN);
                    return countNode(new ArrayIncludesNode(items, needle));
                } finally {
                    exitRecursion();
                }
            }
            if (match(TokenType.NUMBER)) {
                try {
                    return countNode(new LiteralNode(Val.ofNumber(Double.parseDouble(t.text))));
                } catch (NumberFormatException e) {
                    throw new ParseException("invalid number: " + t.text);
                }
            }
            if (match(TokenType.STRING)) {
                return countNode(new LiteralNode(Val.ofString(t.text)));
            }
            if (match(TokenType.IDENT)) {
                final String lower = t.text.toLowerCase(Locale.US);
                if (!hasDotNext()) {
                    if ("true".equals(lower)) {
                        return countNode(new LiteralNode(Val.TRUE));
                    }
                    if ("false".equals(lower)) {
                        return countNode(new LiteralNode(Val.FALSE));
                    }
                    if ("null".equals(lower) || "undefined".equals(lower)) {
                        return countNode(new LiteralNode(Val.NULL));
                    }
                }
                if (match(TokenType.DOT)) {
                    final Token member = expect(TokenType.IDENT);
                    if (!"value".equals(member.text) || hasDotNext()) {
                        throw new ParseException("unsupported member access: ." + member.text);
                    }
                }
                referencedKeys.add(t.text);
                return countNode(new PropRefNode(t.text));
            }
            throw new ParseException("unexpected token: " + t.text);
        }

        private boolean hasDotNext() {
            final Token next = peek();
            return next != null && next.type == TokenType.DOT;
        }
    }
}
