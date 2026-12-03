package cn.mirage.mobilehelper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Rewrites desktop Wallpaper Engine GLSL/HLSL-hybrid shaders into mobile GLSL ES form. */
final class SceneShader {
    private static final Pattern LEGACY_VERSION = Pattern.compile(
            "^([ \\t]*#[ \\t]*version[ \\t]+)120(?=[ \\t]*(?:$|//))");
    private static final Pattern UNIFORM_G_TEXTURE0 = Pattern.compile(
            "(?m)^[ \\t]*uniform[ \\t]+(?:(?:highp|mediump|lowp)[ \\t]+)?sampler2D[ \\t]+g_Texture0[ \\t]*;[ \\t]*\\n?");
    private static final Pattern INCLUDE_COMMON_BLUR = Pattern.compile(
            "(?m)^[ \\t]*#[ \\t]*include[ \\t]+\"common_blur\\.h\"[ \\t]*$");
    private static final Pattern RE_DEFINE_BLEND_OPACITY = Pattern.compile("#[ \\t]*define[ \\t]+BlendOpacity\\b");

    private static final Set<String> INT_TYPES = Set.of(
            "int", "uint", "ivec2", "ivec3", "ivec4", "uvec2", "uvec3", "uvec4");
    private static final Set<String> FLOAT_TYPES = Set.of(
            "float", "vec2", "vec3", "vec4", "mat2", "mat3", "mat4",
            "bool", "bvec2", "bvec3", "bvec4", "double", "dvec2", "dvec3", "dvec4");
    private static final Set<String> FLOAT_BUILTIN_CALLS = Set.of(
            "float", "vec2", "vec3", "vec4", "mat2", "mat3", "mat4", "CAST2", "CAST3", "CAST4",
            "sin", "cos", "tan", "asin", "acos", "atan", "pow", "exp", "log", "exp2", "log2",
            "sqrt", "inversesqrt", "abs", "sign", "floor", "trunc", "round", "ceil", "fract",
            "mod", "min", "max", "clamp", "mix", "step", "smoothstep", "length", "distance",
            "dot", "cross", "normalize", "faceforward", "reflect", "refract",
            "texture", "texture2D", "texSample2D", "texSample2DLod", "saturate");
    private static final Set<String> ARITH_OPS = Set.of("+", "-", "*", "/", "%");
    private static final Set<String> DECL_QUALIFIERS = Set.of(
            "const", "uniform", "attribute", "varying", "in", "out", "inout",
            "flat", "smooth", "noperspective", "highp", "mediump", "lowp", "centroid");
    private static final Set<String> INTERFACE_QUALIFIERS = Set.of(
            "uniform", "attribute", "varying", "in", "out");
    private static final Set<String> INT_ARG_CALLS = Set.of(
            "int", "uint", "ivec2", "ivec3", "ivec4", "uvec2", "uvec3", "uvec4",
            "texelFetch", "texelFetchOffset", "textureSize", "imageLoad", "imageStore",
            "bitfieldExtract", "bitfieldInsert", "bitCount", "findLSB", "findMSB");
    private static final Set<String> BITWISE_OR_SHIFT_OPS = Set.of(
            "<<", ">>", "<<=", ">>=", "&", "|", "^", "~", "&=", "|=", "^=", "%", "%=");
    private static final Set<String> ASSIGN_OPS = Set.of(
            "=", "+=", "-=", "*=", "/=", "%=", "<<=", ">>=", "&=", "|=", "^=");
    private static final Set<String> COMPARE_OPS = Set.of(
            "==", "!=", "<", "<=", ">", ">=");

    private enum Kind {
        WS, COMMENT, PREPROC, STRING, IDENT, INT_LIT, NUMBER, OP
    }

    private enum ParenKind {
        NORMAL, LOOP, COND, INT_CALL, LAYOUT
    }

    private static final class Token {
        final Kind kind;
        String text;

        Token(Kind kind, String text) {
            this.kind = kind;
            this.text = text;
        }
    }

    static byte[] rewrite(String path, byte[] bytes) {
        String original = new String(bytes, StandardCharsets.ISO_8859_1);
        String norm = path.replace('\\', '/');
        int slash = norm.lastIndexOf('/');
        String fileName = slash >= 0 ? norm.substring(slash + 1) : norm;
        int dot = fileName.lastIndexOf('.');
        String stem = (dot >= 0 ? fileName.substring(0, dot) : fileName).toLowerCase(Locale.ROOT);

        String s = original.replace("\r\n", "\n");

        // 1. Relocate `#include "common_blur.h"` sampler declaration and apply effect-specific fixes.
        s = patchEffect(stem, s);

        // 2. Comment-aware lexical rewrite: `float mod(` rename, `#version 120 -> 100`,
        //    consistent `sample -> _sample` renaming, `sampleCount` float loop fix, and
        //    context-aware bare integer literal promotion.
        if (!s.isEmpty()) {
            s = rewriteLexical(s);
        }

        // 3. Iterative `BlendOpacity(a, b, f, o)` -> `mix(a,f(a,b),o)` expansion (supports nesting).
        if (s.contains("BlendOpacity")) {
            s = expandBlendOpacityAll(s);
        }

        return s.replace("\n", "\r\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String patchEffect(String stem, String source) {
        String sampler = "uniform sampler2D g_Texture0;";
        if (INCLUDE_COMMON_BLUR.matcher(source).find()) {
            String stripped = UNIFORM_G_TEXTURE0.matcher(source).replaceAll("");
            Matcher m = INCLUDE_COMMON_BLUR.matcher(stripped);
            if (m.find()) {
                source = m.replaceFirst(Matcher.quoteReplacement(sampler + "\n" + m.group()));
            }
        }
        String resolution = "uniform vec4 g_Texture0Resolution;";
        String scale = "uniform float g_TextureReductionScale;";
        switch (stem) {
            case "foliagesway":
                if (source.contains("offset = saturate((offset - v_Bounds.x) * v_Bounds.y);")
                        && !source.contains("varying vec2 v_Bounds;")) {
                    return replaceFirstLiteral(source, "uniform sampler2D g_Texture1;",
                            "varying vec2 v_Bounds;\nuniform sampler2D g_Texture1;");
                }
                break;
            case "blend":
                return source.replace("step(0, uv) * step(uv, 1)", "step(CAST2(0.0), uv) * step(uv, CAST2(1.0))");
            case "shift_hue":
                return source.replace("albedo.rgb = mix(albedo, newAlbedo, mask)",
                        "albedo.rgb = mix(albedo.rgb, newAlbedo, mask)");
            case "xray":
                return patchXray(source);
            case "perspective":
                if (source.contains("mix(-1.0, 1.0") && source.contains(resolution)) {
                    source = source.replace("mix(-1.0, 1.0", "mix(-g_TextureReductionScale, g_TextureReductionScale");
                    return source.contains(scale) ? source
                            : replaceFirstLiteral(source, resolution, resolution + "\n" + scale);
                }
                break;
            case "skew":
                if (source.contains("vec2 textureScale = g_Texture0Resolution.zw;") && source.contains(resolution)) {
                    source = source.replace("vec2 textureScale = g_Texture0Resolution.zw;",
                            "vec2 textureScale = g_Texture0Resolution.zw * g_TextureReductionScale;");
                    return source.contains(scale) ? source
                            : replaceFirstLiteral(source, resolution, resolution + "\n" + scale);
                }
                break;
        }
        return source;
    }

    private static String patchXray(String source) {
        String varying = "varying float v_PointerScale;", state = "uniform vec4 g_PointerState;";
        String center = "unprojectedUVs += 0.5;";
        if (source.contains(varying)) {
            if (!source.contains(state)) {
                source = replaceFirstLiteral(source, varying, varying + "\n" + state);
            }
            if (source.contains(center) && !source.contains("g_PointerState.y")) {
                source = source.replace(center,
                        "unprojectedUVs *= CAST2(1.0 / max(0.00001, g_PointerState.y));\n" + center);
            }
        }
        String matrix = "uniform mat4 g_ModelViewProjectionMatrixInverse;";
        String projection = "g_ModelViewProjectionMatrixInverse).xyw";
        String effectMatrix = "uniform mat4 g_EffectTextureProjectionMatrixInverse;";
        String pointer = "v_PointerUV.xy *= 1.0 / g_Texture0Resolution.xy;";
        if (source.contains(matrix) && source.contains(projection) && source.contains(pointer)) {
            if (!source.contains(effectMatrix)) {
                source = replaceFirstLiteral(source, matrix, matrix + "\n" + effectMatrix);
            }
            source = source.replace(projection, "g_EffectTextureProjectionMatrixInverse).xyw")
                    .replace(pointer, "v_PointerUV.xy *= 0.5;");
        }
        return source;
    }

    private static String rewriteLexical(String source) {
        List<Token> tokens = tokenize(source);
        // Build index of code tokens (excluding WS, COMMENT, PREPROC) for clean lookahead/lookbehind.
        int[] codePositions = new int[tokens.size()];
        int codeCount = 0;
        for (int i = 0; i < tokens.size(); i++) {
            Kind k = tokens.get(i).kind;
            if (k == Kind.PREPROC) {
                Token tok = tokens.get(i);
                Matcher version = LEGACY_VERSION.matcher(tok.text);
                if (version.find()) {
                    tok.text = version.group(1) + "100" + tok.text.substring(version.end());
                }
            } else if (k != Kind.WS && k != Kind.COMMENT) {
                codePositions[codeCount++] = i;
            }
        }

        // Rename user-defined `float mod(` declarations and definitions -> `float _deprFn_0(`.
        for (int ci = 0; ci + 2 < codeCount; ci++) {
            Token t0 = tokens.get(codePositions[ci]);
            Token t1 = tokens.get(codePositions[ci + 1]);
            Token t2 = tokens.get(codePositions[ci + 2]);
            boolean prevIsDot = ci > 0 && ".".equals(tokens.get(codePositions[ci - 1]).text);
            if (!prevIsDot
                    && t0.kind == Kind.IDENT && "float".equals(t0.text)
                    && t1.kind == Kind.IDENT && "mod".equals(t1.text)
                    && t2.kind == Kind.OP && "(".equals(t2.text)) {
                t1.text = "_deprFn_0";
            }
        }

        Deque<ScopeFrame> varScopes = new ArrayDeque<>();
        varScopes.push(new ScopeFrame(0, false));
        ScopeFrame pendingFuncScope = null;
        ScopeFrame pendingLoopScope = null;
        int braceDepth = 0;

        Deque<Boolean> fnReturnsIntStack = new ArrayDeque<>();
        Deque<ParenKind> parenStack = new ArrayDeque<>();
        Deque<Boolean> loopIsIntStack = new ArrayDeque<>();
        int intCallParenDepth = 0;
        int layoutParenDepth = 0;
        int bracketDepth = 0;

        boolean atStmtStart = true;
        boolean inDeclPrefix = false;
        boolean inInterfaceDecl = false;
        boolean inIntDeclStmt = false;
        Boolean declVarIsInt = null;
        boolean inIntExprStmt = false;
        boolean afterCase = false;
        boolean pendingFnReturnsInt = false;
        boolean expectDeclVarName = false;
        int declStartParenDepth = 0;

        for (int ci = 0; ci < codeCount; ci++) {
            Token tok = tokens.get(codePositions[ci]);
            Token prev = ci > 0 ? tokens.get(codePositions[ci - 1]) : null;
            Token next = ci + 1 < codeCount ? tokens.get(codePositions[ci + 1]) : null;
            Token next2 = ci + 2 < codeCount ? tokens.get(codePositions[ci + 2]) : null;

            // Consistent `sample` -> `_sample` renaming across ALL code tokens (including uniforms/varyings).
            if (tok.kind == Kind.IDENT && "sample".equals(tok.text)) {
                tok.text = "_sample";
            }

            // If a `for (...)` header just closed and wasn't followed by `{`, mark the pending loop scope
            // as braceless so it stays active for the single statement body until its `;`.
            if (pendingLoopScope != null && !(tok.kind == Kind.OP && "{".equals(tok.text))) {
                pendingLoopScope.braceless = true;
                pendingLoopScope = null;
            }

            // Special Wallpaper Engine rule: `const int sampleCount` -> `const float sampleCount`.
            if (tok.kind == Kind.IDENT && "int".equals(tok.text)
                    && prev != null && prev.kind == Kind.IDENT && "const".equals(prev.text)
                    && next != null && next.kind == Kind.IDENT && "sampleCount".equals(next.text)) {
                tok.text = "float";
                inIntDeclStmt = false;
                declVarIsInt = null;
                inDeclPrefix = false;
                atStmtStart = false;
                continue;
            }

            // Special Wallpaper Engine rule: `for (int <x> = 0; i < sampleCount;` -> `for (float <x> = 0.0; ...)`
            if (tok.kind == Kind.IDENT && "for".equals(tok.text)
                    && next != null && next.kind == Kind.OP && "(".equals(next.text)) {
                patchForSampleCountLoop(tokens, codePositions, codeCount, ci);
            }

            // Track `{` / `}` scopes and function return types.
            if (tok.kind == Kind.OP && "{".equals(tok.text)) {
                braceDepth++;
                ScopeFrame frame = new ScopeFrame(braceDepth, false);
                if (pendingLoopScope != null) {
                    frame.vars.putAll(pendingLoopScope.vars);
                    // Remove the header frame we pushed at `for (` so `}` pops once cleanly.
                    if (varScopes.peek() == pendingLoopScope) {
                        varScopes.pop();
                    }
                    pendingLoopScope = null;
                }
                if (pendingFuncScope != null) {
                    frame.vars.putAll(pendingFuncScope.vars);
                    pendingFuncScope = null;
                }
                varScopes.push(frame);
                boolean fnRetInt = pendingFnReturnsInt
                        || (!fnReturnsIntStack.isEmpty() && fnReturnsIntStack.peek());
                fnReturnsIntStack.push(fnRetInt);
                pendingFnReturnsInt = false;
                atStmtStart = true;
                inDeclPrefix = false;
                inInterfaceDecl = false;
                inIntDeclStmt = false;
                declVarIsInt = null;
                inIntExprStmt = false;
                afterCase = false;
                expectDeclVarName = false;
                continue;
            }
            if (tok.kind == Kind.OP && "}".equals(tok.text)) {
                if (varScopes.size() > 1) {
                    varScopes.pop();
                }
                if (braceDepth > 0) {
                    braceDepth--;
                }
                popBracelessScopesAtDepth(varScopes, braceDepth);
                if (!fnReturnsIntStack.isEmpty()) fnReturnsIntStack.pop();
                atStmtStart = true;
                inDeclPrefix = false;
                inInterfaceDecl = false;
                inIntDeclStmt = false;
                declVarIsInt = null;
                inIntExprStmt = false;
                afterCase = false;
                expectDeclVarName = false;
                pendingFuncScope = null;
                continue;
            }
            if (tok.kind == Kind.OP && ";".equals(tok.text)) {
                if (loopIsIntStack.isEmpty()) {
                    atStmtStart = true;
                    inDeclPrefix = false;
                    inInterfaceDecl = false;
                    inIntDeclStmt = false;
                    declVarIsInt = null;
                    inIntExprStmt = false;
                    afterCase = false;
                    expectDeclVarName = false;
                    pendingFnReturnsInt = false;
                    pendingFuncScope = null;
                    popBracelessScopesAtDepth(varScopes, braceDepth);
                } else if (loopIsIntStack.size() == 1 && declVarIsInt != null) {
                    // End of `for (init; cond; step)` initializer clause before condition.
                    declVarIsInt = null;
                    expectDeclVarName = false;
                }
                continue;
            }
            if (tok.kind == Kind.OP && "[".equals(tok.text)) {
                bracketDepth++;
                continue;
            }
            if (tok.kind == Kind.OP && "]".equals(tok.text)) {
                if (bracketDepth > 0) bracketDepth--;
                continue;
            }

            // Track parentheses contexts: loop headers, integer builtins/constructors, layout(...).
            if (tok.kind == Kind.OP && "(".equals(tok.text)) {
                ParenKind pk = ParenKind.NORMAL;
                if (prev != null && prev.kind == Kind.IDENT) {
                    if ("for".equals(prev.text)) {
                        pk = ParenKind.LOOP;
                        ScopeFrame loopFrame = new ScopeFrame(braceDepth, false);
                        varScopes.push(loopFrame);
                        pendingLoopScope = loopFrame;
                        loopIsIntStack.push(detectForLoopIsInt(tokens, codePositions, codeCount, ci, varScopes));
                        inIntDeclStmt = false;
                        declVarIsInt = null;
                    } else if ("while".equals(prev.text)) {
                        pk = ParenKind.LOOP;
                        loopIsIntStack.push(false);
                    } else if ("if".equals(prev.text) || "switch".equals(prev.text)) {
                        pk = ParenKind.COND;
                    } else if ("layout".equals(prev.text)) {
                        pk = ParenKind.LAYOUT;
                        layoutParenDepth++;
                    } else if (INT_ARG_CALLS.contains(prev.text)) {
                        pk = ParenKind.INT_CALL;
                        intCallParenDepth++;
                    }
                }
                parenStack.push(pk);
                continue;
            }
            if (tok.kind == Kind.OP && ")".equals(tok.text)) {
                if (!parenStack.isEmpty()) {
                    ParenKind popped = parenStack.pop();
                    if (popped == ParenKind.LOOP && !loopIsIntStack.isEmpty()) {
                        loopIsIntStack.pop();
                        declVarIsInt = null;
                        expectDeclVarName = false;
                    } else if (popped == ParenKind.INT_CALL && intCallParenDepth > 0) intCallParenDepth--;
                    else if (popped == ParenKind.LAYOUT && layoutParenDepth > 0) layoutParenDepth--;
                    if ((popped == ParenKind.LOOP || popped == ParenKind.COND)
                            && parenStack.isEmpty() && bracketDepth == 0) {
                        atStmtStart = true;
                    }
                }
                continue;
            }

            if (parenStack.isEmpty() && bracketDepth == 0
                    && tok.kind == Kind.IDENT && "else".equals(tok.text)) {
                atStmtStart = true;
                continue;
            }

            // Track `return` in integer-returning functions (even inside single-line `if (c) return 0;`).
            if (parenStack.isEmpty() && bracketDepth == 0
                    && tok.kind == Kind.IDENT && "return".equals(tok.text)) {
                if (!fnReturnsIntStack.isEmpty() && fnReturnsIntStack.peek()) {
                    inIntExprStmt = true;
                }
                atStmtStart = false;
                inDeclPrefix = false;
                continue;
            }

            // Track `case <int>:` labels.
            if (tok.kind == Kind.IDENT && "case".equals(tok.text)) {
                afterCase = true;
                atStmtStart = false;
                continue;
            }
            if (afterCase && tok.kind == Kind.OP && ":".equals(tok.text)) {
                afterCase = false;
                atStmtStart = true;
                continue;
            }

            // Track parameter declarations inside function headers: `void foo(int a, float b)`
            if (parenStack.size() == 1 && parenStack.peek() == ParenKind.NORMAL
                    && tok.kind == Kind.IDENT
                    && (INT_TYPES.contains(tok.text) || FLOAT_TYPES.contains(tok.text))
                    && next != null && next.kind == Kind.IDENT
                    && (next2 == null || !"(".equals(next2.text))) {
                String paramName = "sample".equals(next.text) ? "_sample" : next.text;
                if (pendingFuncScope == null) {
                    pendingFuncScope = new ScopeFrame(braceDepth + 1, false);
                }
                pendingFuncScope.vars.put(paramName, INT_TYPES.contains(tok.text));
            }

            // Track `for (int i = 0; ...)` or `for (float t = 0.0; ...)` init variable declarations.
            if (parenStack.size() == 1 && parenStack.peek() == ParenKind.LOOP
                    && (prev != null && ("(".equals(prev.text) || "const".equals(prev.text)))
                    && tok.kind == Kind.IDENT
                    && (INT_TYPES.contains(tok.text) || FLOAT_TYPES.contains(tok.text))) {
                declVarIsInt = INT_TYPES.contains(tok.text);
                expectDeclVarName = true;
                declStartParenDepth = 1;
                continue;
            }

            // Statement-start analysis (outside parentheses/brackets).
            if (parenStack.isEmpty() && bracketDepth == 0 && (atStmtStart || inDeclPrefix)) {
                if (tok.kind == Kind.IDENT && "layout".equals(tok.text)) {
                    inDeclPrefix = true;
                    atStmtStart = false;
                    continue;
                }
                if (tok.kind == Kind.IDENT && DECL_QUALIFIERS.contains(tok.text)) {
                    if (INTERFACE_QUALIFIERS.contains(tok.text)) {
                        inInterfaceDecl = true;
                    }
                    inDeclPrefix = true;
                    atStmtStart = false;
                    continue;
                }
                if (tok.kind == Kind.IDENT && (INT_TYPES.contains(tok.text) || FLOAT_TYPES.contains(tok.text))) {
                    boolean typeIsInt = INT_TYPES.contains(tok.text);
                    inIntDeclStmt = typeIsInt;
                    declVarIsInt = typeIsInt;
                    inDeclPrefix = false;
                    atStmtStart = false;
                    expectDeclVarName = true;
                    declStartParenDepth = parenStack.size();
                    // Check for function definition/declaration: `int foo(` or `float foo(`
                    if (next != null && next.kind == Kind.IDENT
                            && next2 != null && next2.kind == Kind.OP && "(".equals(next2.text)) {
                        pendingFnReturnsInt = typeIsInt;
                        expectDeclVarName = false;
                        declVarIsInt = null;
                    }
                    continue;
                }
                if (atStmtStart && tok.kind == Kind.IDENT && isIntVar(varScopes, tok.text)
                        && next != null && next.kind == Kind.OP && ASSIGN_OPS.contains(next.text)) {
                    inIntExprStmt = true;
                    atStmtStart = false;
                    inDeclPrefix = false;
                    continue;
                }
                atStmtStart = false;
                inDeclPrefix = false;
            }

            // Record declared integer/float variable names in `int a, b = 0;` or `for (int i = 0; ...)`.
            if (declVarIsInt != null && parenStack.size() == declStartParenDepth && bracketDepth == 0) {
                if (expectDeclVarName && tok.kind == Kind.IDENT) {
                    varScopes.peek().vars.put(tok.text, declVarIsInt);
                    expectDeclVarName = false;
                } else if (tok.kind == Kind.OP && ",".equals(tok.text)) {
                    expectDeclVarName = true;
                }
            }

            // Promote bare decimal integer literals in float contexts only.
            if (tok.kind == Kind.INT_LIT) {
                boolean loopIsInt = !loopIsIntStack.isEmpty() && Boolean.TRUE.equals(loopIsIntStack.peek());
                boolean inIntCall = !parenStack.isEmpty() && parenStack.peek() == ParenKind.INT_CALL;
                boolean inIntOrBracketCtx = intCallParenDepth > 0 || bracketDepth > 0;
                boolean floatArith = inIntOrBracketCtx && hasFloatArithmeticNeighbor(
                        tokens, codePositions, codeCount, ci, varScopes, inIntCall);
                boolean keepInt = layoutParenDepth > 0
                        || afterCase
                        || inInterfaceDecl
                        || isBitwiseOrShiftNeighbor(prev, next)
                        || isComparedWithIntVar(tokens, codePositions, codeCount, ci, varScopes)
                        || isIntVarBinaryOperand(tokens, codePositions, codeCount, ci, varScopes)
                        || loopIsInt
                        || (!floatArith && (inIntCall || intCallParenDepth > 0 || bracketDepth > 0
                                || inIntDeclStmt || inIntExprStmt));
                if (!keepInt) {
                    tok.text = tok.text + ".0";
                }
            }
        }

        StringBuilder out = new StringBuilder(source.length() + 64);
        for (Token t : tokens) {
            out.append(t.text);
        }
        return out.toString();
    }

    private static final class ScopeFrame {
        final Map<String, Boolean> vars = new HashMap<>();
        final int ownerBraceDepth;
        boolean braceless;

        ScopeFrame(int ownerBraceDepth, boolean braceless) {
            this.ownerBraceDepth = ownerBraceDepth;
            this.braceless = braceless;
        }
    }

    private static void popBracelessScopesAtDepth(Deque<ScopeFrame> scopes, int braceDepth) {
        while (scopes.size() > 1 && scopes.peek().braceless && scopes.peek().ownerBraceDepth == braceDepth) {
            scopes.pop();
        }
    }

    private static Boolean lookupVarIsInt(Deque<ScopeFrame> scopes, String name) {
        for (ScopeFrame scope : scopes) {
            Boolean v = scope.vars.get(name);
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private static boolean isIntVar(Deque<ScopeFrame> scopes, String name) {
        return Boolean.TRUE.equals(lookupVarIsInt(scopes, name));
    }

    private static boolean isFloatVar(Deque<ScopeFrame> scopes, String name) {
        return Boolean.FALSE.equals(lookupVarIsInt(scopes, name));
    }

    private static boolean detectForLoopIsInt(
            List<Token> tokens, int[] codePositions, int codeCount, int lparenCi, Deque<ScopeFrame> scopes) {
        int paren = 1;
        int initTypeKnown = -1; // 1 = int, 0 = float, -1 = untyped
        boolean sawIntVar = false;
        for (int k = lparenCi + 1; k < codeCount && paren > 0; k++) {
            Token t = tokens.get(codePositions[k]);
            if (t.kind == Kind.OP && "(".equals(t.text)) {
                paren++;
                continue;
            }
            if (t.kind == Kind.OP && ")".equals(t.text)) {
                paren--;
                break;
            }
            if (initTypeKnown < 0 && t.kind == Kind.IDENT) {
                if (INT_TYPES.contains(t.text)) {
                    initTypeKnown = 1;
                    break;
                }
                if (FLOAT_TYPES.contains(t.text)) {
                    initTypeKnown = 0;
                    break;
                }
                if (!"const".equals(t.text)) {
                    initTypeKnown = 2; // untyped init expression
                }
            }
            if (t.kind == Kind.IDENT && isIntVar(scopes, t.text)) {
                sawIntVar = true;
            }
        }
        if (initTypeKnown == 1) {
            return true;
        }
        if (initTypeKnown == 0) {
            return false;
        }
        return sawIntVar;
    }

    private static boolean hasFloatArithmeticNeighbor(
            List<Token> tokens,
            int[] codePositions,
            int codeCount,
            int ci,
            Deque<ScopeFrame> scopes,
            boolean inIntCall) {
        Token prev = ci > 0 ? tokens.get(codePositions[ci - 1]) : null;
        Token next = ci + 1 < codeCount ? tokens.get(codePositions[ci + 1]) : null;
        if (prev != null && prev.kind == Kind.OP && ARITH_OPS.contains(prev.text)
                && isFloatOperandLeft(tokens, codePositions, ci - 2, scopes, inIntCall)) {
            return true;
        }
        return next != null && next.kind == Kind.OP && ARITH_OPS.contains(next.text)
                && isFloatOperandRight(tokens, codePositions, codeCount, ci + 2, scopes, inIntCall);
    }

    private static boolean isFloatOperandLeft(
            List<Token> tokens, int[] codePositions, int idx, Deque<ScopeFrame> scopes, boolean inIntCall) {
        if (idx < 0) return false;
        Token t = tokens.get(codePositions[idx]);
        if (t.kind == Kind.NUMBER) return true;
        if (t.kind == Kind.IDENT) {
            if (isFloatVar(scopes, t.text)) return true;
            if (idx >= 2 && ".".equals(tokens.get(codePositions[idx - 1]).text)) {
                Token base = tokens.get(codePositions[idx - 2]);
                if (base.kind == Kind.IDENT && (isFloatVar(scopes, base.text)
                        || (inIntCall && !isIntVar(scopes, base.text)))) {
                    return true;
                }
            }
            return false;
        }
        if (t.kind == Kind.OP && ")".equals(t.text)) {
            int match = findMatchingOpenParen(tokens, codePositions, idx);
            if (match > 0) {
                Token callee = tokens.get(codePositions[match - 1]);
                return callee.kind == Kind.IDENT && FLOAT_BUILTIN_CALLS.contains(callee.text);
            }
        }
        return false;
    }

    private static boolean isFloatOperandRight(
            List<Token> tokens, int[] codePositions, int codeCount, int idx, Deque<ScopeFrame> scopes, boolean inIntCall) {
        if (idx < codeCount && tokens.get(codePositions[idx]).kind == Kind.OP
                && ("-".equals(tokens.get(codePositions[idx]).text) || "+".equals(tokens.get(codePositions[idx]).text))) {
            idx++;
        }
        if (idx >= codeCount) return false;
        Token t = tokens.get(codePositions[idx]);
        if (t.kind == Kind.NUMBER) return true;
        if (t.kind == Kind.IDENT) {
            if (isFloatVar(scopes, t.text)) return true;
            if (idx + 2 < codeCount && ".".equals(tokens.get(codePositions[idx + 1]).text)) {
                if (isFloatVar(scopes, t.text) || (inIntCall && !isIntVar(scopes, t.text))) {
                    return true;
                }
            }
            return t.kind == Kind.IDENT && idx + 1 < codeCount
                    && "(".equals(tokens.get(codePositions[idx + 1]).text)
                    && FLOAT_BUILTIN_CALLS.contains(t.text);
        }
        return false;
    }

    private static int findMatchingOpenParen(List<Token> tokens, int[] codePositions, int closeIdx) {
        int depth = 0;
        for (int i = closeIdx; i >= 0; i--) {
            Token t = tokens.get(codePositions[i]);
            if (t.kind == Kind.OP && ")".equals(t.text)) depth++;
            else if (t.kind == Kind.OP && "(".equals(t.text)) {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static void patchForSampleCountLoop(
            List<Token> tokens, int[] codePositions, int codeCount, int forIdx) {
        // Match: for ( int <var> = 0 ; i < sampleCount ;
        if (forIdx + 10 >= codeCount) return;
        Token lparen = tokens.get(codePositions[forIdx + 1]);
        Token kwInt = tokens.get(codePositions[forIdx + 2]);
        Token varTok = tokens.get(codePositions[forIdx + 3]);
        Token eqTok = tokens.get(codePositions[forIdx + 4]);
        Token zeroTok = tokens.get(codePositions[forIdx + 5]);
        Token semi1 = tokens.get(codePositions[forIdx + 6]);
        Token cmpVar = tokens.get(codePositions[forIdx + 7]);
        Token ltTok = tokens.get(codePositions[forIdx + 8]);
        Token countTok = tokens.get(codePositions[forIdx + 9]);
        Token semi2 = tokens.get(codePositions[forIdx + 10]);
        if ("(".equals(lparen.text)
                && kwInt.kind == Kind.IDENT && "int".equals(kwInt.text)
                && varTok.kind == Kind.IDENT
                && "=".equals(eqTok.text)
                && zeroTok.kind == Kind.INT_LIT && "0".equals(zeroTok.text)
                && ";".equals(semi1.text)
                && cmpVar.kind == Kind.IDENT && (cmpVar.text.equals(varTok.text) || "i".equals(cmpVar.text))
                && "<".equals(ltTok.text)
                && countTok.kind == Kind.IDENT && "sampleCount".equals(countTok.text)
                && ";".equals(semi2.text)) {
            kwInt.text = "float";
            zeroTok.text = "0.0";
        }
    }

    private static boolean isBitwiseOrShiftNeighbor(Token prev, Token next) {
        if (prev != null && prev.kind == Kind.OP && BITWISE_OR_SHIFT_OPS.contains(prev.text)) {
            return true;
        }
        if (next != null && next.kind == Kind.OP && BITWISE_OR_SHIFT_OPS.contains(next.text)) {
            return true;
        }
        return false;
    }

    private static boolean isComparedWithIntVar(
            List<Token> tokens, int[] codePositions, int codeCount, int ci, Deque<ScopeFrame> scopes) {
        // Walk left within the contiguous integer-arithmetic expression to see if we sit on the RHS of a comparison
        // whose LHS is a pure integer-var expression (`n + 1 > 2` -> keeps `2`).
        int leftScan = ci - 1;
        while (leftScan >= 0) {
            Token t = tokens.get(codePositions[leftScan]);
            if (t.kind == Kind.OP && COMPARE_OPS.contains(t.text)) {
                if (exprChainHasIntVarLeft(tokens, codePositions, leftScan - 1, scopes)) {
                    return true;
                }
                break;
            }
            if (!isChainContinuationToken(t, scopes)) {
                break;
            }
            leftScan--;
        }
        // Walk right across arithmetic tokens to see if we sit on the LHS of a comparison with an int-var RHS
        // (`2 < n + 1` -> keeps `2`, or `1 + 2 < n`).
        int rightScan = ci + 1;
        while (rightScan < codeCount) {
            Token t = tokens.get(codePositions[rightScan]);
            if (t.kind == Kind.OP && COMPARE_OPS.contains(t.text)) {
                if (exprChainHasIntVarRight(tokens, codePositions, codeCount, rightScan + 1, scopes)) {
                    return true;
                }
                break;
            }
            if (!isChainContinuationToken(t, scopes)) {
                break;
            }
            rightScan++;
        }
        return false;
    }

    private static boolean exprChainHasIntVarLeft(
            List<Token> tokens, int[] codePositions, int startIdx, Deque<ScopeFrame> scopes) {
        boolean foundInt = false;
        int i = startIdx;
        while (i >= 0) {
            Token t = tokens.get(codePositions[i]);
            if (t.kind == Kind.IDENT && isIntVar(scopes, t.text)) {
                foundInt = true;
            } else if (t.kind == Kind.IDENT) {
                return false;
            } else if (!isChainContinuationToken(t, scopes)) {
                break;
            }
            i--;
        }
        return foundInt;
    }

    private static boolean exprChainHasIntVarRight(
            List<Token> tokens, int[] codePositions, int codeCount, int startIdx, Deque<ScopeFrame> scopes) {
        boolean foundInt = false;
        int i = startIdx;
        while (i < codeCount) {
            Token t = tokens.get(codePositions[i]);
            if (t.kind == Kind.IDENT && isIntVar(scopes, t.text)) {
                foundInt = true;
            } else if (t.kind == Kind.IDENT) {
                return false;
            } else if (!isChainContinuationToken(t, scopes)) {
                break;
            }
            i++;
        }
        return foundInt;
    }

    private static boolean isChainContinuationToken(Token t, Deque<ScopeFrame> scopes) {
        if (t.kind == Kind.INT_LIT) return true;
        if (t.kind == Kind.OP && ARITH_OPS.contains(t.text)) return true;
        return t.kind == Kind.IDENT && isIntVar(scopes, t.text);
    }

    private static boolean isIntVarBinaryOperand(
            List<Token> tokens, int[] codePositions, int codeCount, int ci, Deque<ScopeFrame> scopes) {
        Token prev = ci > 0 ? tokens.get(codePositions[ci - 1]) : null;
        Token next = ci + 1 < codeCount ? tokens.get(codePositions[ci + 1]) : null;
        if (prev != null && prev.kind == Kind.OP && ARITH_OPS.contains(prev.text)) {
            if (exprChainHasIntVarLeft(tokens, codePositions, ci - 2, scopes)) {
                return true;
            }
        }
        if (next != null && next.kind == Kind.OP && ARITH_OPS.contains(next.text)) {
            if (exprChainHasIntVarRight(tokens, codePositions, codeCount, ci + 2, scopes)) {
                return true;
            }
        }
        return false;
    }

    private static List<Token> tokenize(String s) {
        int n = s.length();
        List<Token> out = new ArrayList<>(Math.max(16, n / 4));
        int i = 0;
        boolean lineStart = true;
        while (i < n) {
            char c = s.charAt(i);
            // Whitespace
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
            // Line comment
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                int eol = s.indexOf('\n', i + 2);
                int end = eol < 0 ? n : eol;
                out.add(new Token(Kind.COMMENT, s.substring(i, end)));
                i = end;
                continue;
            }
            // Block comment
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int close = s.indexOf("*/", i + 2);
                int end = close < 0 ? n : close + 2;
                out.add(new Token(Kind.COMMENT, s.substring(i, end)));
                i = end;
                continue;
            }
            // Preprocessor directive at line start (supports trailing backslash line continuations)
            if (c == '#' && lineStart) {
                int start = i;
                while (i < n) {
                    int eol = s.indexOf('\n', i);
                    if (eol < 0) {
                        i = n;
                        break;
                    }
                    int beforeNl = eol - 1;
                    while (beforeNl >= start && s.charAt(beforeNl) == '\r') beforeNl--;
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
            // String literal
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
            // Identifier
            if (isIdentStart(c)) {
                int start = i++;
                while (i < n && isIdentPart(s.charAt(i))) i++;
                out.add(new Token(Kind.IDENT, s.substring(start, i)));
                continue;
            }
            // Number (hex, float with leading dot, scientific float, unsigned int, or bare decimal int)
            if (isAsciiDigit(c) || (c == '.' && i + 1 < n && isAsciiDigit(s.charAt(i + 1)))) {
                int start = i;
                boolean isBareInt = true;
                if (c == '0' && i + 1 < n && (s.charAt(i + 1) == 'x' || s.charAt(i + 1) == 'X')) {
                    isBareInt = false;
                    i += 2;
                    while (i < n && isHexDigit(s.charAt(i))) i++;
                    if (i < n && (s.charAt(i) == 'u' || s.charAt(i) == 'U')) i++;
                } else {
                    if (c == '.') {
                        isBareInt = false;
                        i++;
                    }
                    while (i < n && isAsciiDigit(s.charAt(i))) i++;
                    if (i < n && s.charAt(i) == '.') {
                        isBareInt = false;
                        i++;
                        while (i < n && isAsciiDigit(s.charAt(i))) i++;
                    }
                    if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                        int exp = i + 1;
                        if (exp < n && (s.charAt(exp) == '+' || s.charAt(exp) == '-')) exp++;
                        int digStart = exp;
                        while (exp < n && isAsciiDigit(s.charAt(exp))) exp++;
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
            // Multi-char operators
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

    private static boolean isAtLineStart(String input, int pos) {
        int i = pos - 1;
        while (i >= 0) {
            char c = input.charAt(i);
            if (c == '\n') return true;
            if (c != ' ' && c != '\t') return false;
            i--;
        }
        return true;
    }

    private static String expandBlendOpacityAll(String input) {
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
                        int expansionLen = 2 * a.length() + b.length() + f.length() + o.length() + 10;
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

    private static String replaceFirstLiteral(String s, String target, String replacement) {
        int index = s.indexOf(target);
        if (index < 0) return s;
        return s.substring(0, index) + replacement + s.substring(index + target.length());
    }

    private static boolean isAsciiDigit(char c) { return c >= '0' && c <= '9'; }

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
