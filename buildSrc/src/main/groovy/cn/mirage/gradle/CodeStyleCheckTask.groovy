package cn.mirage.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.regex.Pattern

/**
 * Zero-dependency repository code style check enforcing whitespace, permissions,
 * line lengths, import hygiene, Compose token discipline, and Java control-flow rules.
 */
abstract class CodeStyleCheckTask extends DefaultTask {
    private static final Set<String> SKIP_DIRS = Set.of(
        '.git', '.gradle', '.idea', 'build', 'third_party', 'lz4'
    )
    private static final Set<String> SKIP_REL_PATHS = Set.of(
        'app/src/main/cpp/bcdec.h', 'gradlew', 'gradlew.bat'
    )
    private static final Set<String> TEXT_EXTS = Set.of(
        '.java', '.kt', '.c', '.cc', '.cpp', '.h', '.hpp', '.xml',
        '.gradle', '.groovy', '.yml', '.yaml', '.toml', '.sh', '.py',
        '.js', '.vert', '.frag', '.mk'
    )
    private static final Pattern JAVA_WILDCARD = Pattern.compile('^\\s*import\\s+.*\\*\\s*;\\s*$')
    private static final Pattern KT_WILDCARD = Pattern.compile('^\\s*import\\s+.*\\*\\s*$')
    private static final Pattern IMPORT_STATIC = Pattern.compile('^\\s*import\\s+static\\s+')
    private static final Pattern IMPORT_REGULAR = Pattern.compile('^\\s*import\\s+(?!static\\s+)')
    private static final Pattern LOWER_STATIC_FINAL = Pattern.compile(
        '\\bstatic\\s+final\\s+[A-Za-z0-9_<>, ?\\[\\].]+\\s+([a-z][A-Za-z0-9_]*)\\s*[=;]'
    )
    private static final int JAVA_MAX_COL = 120
    private static final int KT_MAX_COL = 120
    private static final int CPP_MAX_COL = 100

    @Internal
    File repoDir

    @TaskAction
    void check() {
        Path root = repoDir.toPath().toAbsolutePath().normalize()
        List<String> violations = []
        int[] checkedCount = [0] as int[]
        scanDirectory(root, root, violations, checkedCount)
        if (!violations.isEmpty()) {
            StringBuilder sb = new StringBuilder()
            sb.append("Code style check failed with ${violations.size()} violation(s) ")
                .append("across ${checkedCount[0]} file(s):\n")
            int shown = Math.min(violations.size(), 50)
            for (int i = 0; i < shown; i++) {
                sb.append('  - ').append(violations[i]).append('\n')
            }
            if (violations.size() > shown) {
                sb.append("  ... and ${violations.size() - shown} more.\n")
            }
            throw new GradleException(sb.toString())
        }
        logger.lifecycle("Code style check passed (${checkedCount[0]} files checked, 0 violations).")
    }

    private void scanDirectory(Path root, Path dir, List<String> violations, int[] checkedCount) {
        File[] children = dir.toFile().listFiles()
        if (children == null) {
            return
        }
        Arrays.sort(children, Comparator.comparing { File f -> f.name })
        for (File child : children) {
            Path childPath = child.toPath()
            String rel = root.relativize(childPath).toString().replace('\\', '/')
            if (child.isDirectory()) {
                if (SKIP_DIRS.contains(child.name) || rel == 'app/src/main/assets/licenses') {
                    continue
                }
                scanDirectory(root, childPath, violations, checkedCount)
            } else if (child.isFile()) {
                if (SKIP_REL_PATHS.contains(rel) || rel.startsWith('app/src/main/assets/licenses/')) {
                    continue
                }
                checkFile(childPath, rel, violations, checkedCount)
            }
        }
    }

    private void checkFile(Path path, String rel, List<String> violations, int[] checkedCount) {
        checkPermissions(path, rel, violations)
        String ext = extensionOf(path.fileName.toString())
        if (!TEXT_EXTS.contains(ext)) {
            return
        }
        checkedCount[0]++
        byte[] raw = Files.readAllBytes(path)
        String text = new String(raw, StandardCharsets.UTF_8)
        if (text.contains('\r\n')) {
            violations.add("${rel}: CRLF line ending found (use LF)")
        }
        String[] lines = text.split('\n', -1)
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i].endsWith('\r') ? lines[i].substring(0, lines[i].length() - 1) : lines[i]
            int lineNo = i + 1
            if (ln.indexOf('\t') >= 0) {
                violations.add("${rel}:${lineNo}: TAB character found")
            }
            if (ln.length() > 0 && Character.isWhitespace(ln.charAt(ln.length() - 1))) {
                violations.add("${rel}:${lineNo}: trailing whitespace")
            }
        }
        if (ext == '.java') {
            checkJava(rel, text, lines, violations)
        } else if (ext == '.kt') {
            checkKotlin(rel, lines, violations)
        } else if (ext in ['.c', '.cc', '.cpp', '.h', '.hpp']) {
            checkCpp(rel, lines, violations)
        } else if (ext == '.xml' && rel.contains('/src/main/')) {
            checkXml(rel, lines, violations)
        } else if (ext == '.groovy') {
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].length() > JAVA_MAX_COL) {
                    violations.add("${rel}:${i + 1}: Groovy line exceeds ${JAVA_MAX_COL} chars (${lines[i].length()})")
                }
            }
        }
    }

    private static void checkPermissions(Path path, String rel, List<String> violations) {
        if (rel.endsWith('.sh')) {
            return
        }
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(path)
            if (perms.contains(PosixFilePermission.OWNER_EXECUTE)
                || perms.contains(PosixFilePermission.GROUP_EXECUTE)
                || perms.contains(PosixFilePermission.OTHERS_EXECUTE)) {
                violations.add("${rel}: unexpected executable permission on non-script file")
            }
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem (e.g., Windows): skip executable bit check.
        }
    }

    private static void checkJava(String rel, String text, String[] lines, List<String> violations) {
        boolean seenRegularImport = false
        boolean inMain = rel.contains('/src/main/')
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i]
            int lineNo = i + 1
            String trimmed = ln.trim()
            if (JAVA_WILDCARD.matcher(ln).matches()) {
                violations.add("${rel}:${lineNo}: wildcard import forbidden")
            }
            if (IMPORT_STATIC.matcher(ln).find()) {
                if (seenRegularImport) {
                    violations.add("${rel}:${lineNo}: import static must appear before regular imports")
                }
            } else if (IMPORT_REGULAR.matcher(ln).find()) {
                seenRegularImport = true
            }
            if (!trimmed.startsWith('import ') && !trimmed.startsWith('package ') && ln.length() > JAVA_MAX_COL) {
                violations.add("${rel}:${lineNo}: Java line exceeds ${JAVA_MAX_COL} chars (${ln.length()})")
            }
            if (!trimmed.startsWith('//') && !trimmed.startsWith('*')) {
                def m = LOWER_STATIC_FINAL.matcher(ln)
                if (m.find() && m.group(1) != 'serialVersionUID') {
                    violations.add("${rel}:${lineNo}: static final constant '${m.group(1)}' must be UPPER_SNAKE_CASE")
                }
            }
            if (inMain) {
                String code = stripLineComment(ln)
                if (code.contains('System.out.')
                    || code.contains('System.err.')
                    || code.contains('.printStackTrace(')) {
                    violations.add("${rel}:${lineNo}: use Android Log instead of stdout/printStackTrace")
                }
            }
        }
        checkJavaTokens(rel, text, violations)
    }

    private static void checkKotlin(String rel, String[] lines, List<String> violations) {
        boolean inMain = rel.contains('/src/main/')
        boolean isColorTokens = rel.endsWith('MirageColors.kt')
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i]
            int lineNo = i + 1
            String trimmed = ln.trim()
            if (KT_WILDCARD.matcher(ln).matches()) {
                violations.add("${rel}:${lineNo}: wildcard import forbidden")
            }
            if (!trimmed.startsWith('import ') && !trimmed.startsWith('package ') && ln.length() > KT_MAX_COL) {
                violations.add("${rel}:${lineNo}: Kotlin line exceeds ${KT_MAX_COL} chars (${ln.length()})")
            }
            String code = stripStringLiterals(stripLineComment(ln))
            if (code.contains('!!')) {
                violations.add("${rel}:${lineNo}: non-null assertion (!!) forbidden in Kotlin")
            }
            if (!isColorTokens && code.contains('Color(0x')) {
                violations.add("${rel}:${lineNo}: hardcoded Color(0x...) must use MirageColors semantic tokens")
            }
            if (inMain && (code.contains('println(') || code.contains('.printStackTrace('))) {
                violations.add("${rel}:${lineNo}: use Android Log instead of println/printStackTrace")
            }
        }
    }

    private static void checkCpp(String rel, String[] lines, List<String> violations) {
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].length() > CPP_MAX_COL) {
                violations.add("${rel}:${i + 1}: C/C++ line exceeds ${CPP_MAX_COL} chars (${lines[i].length()})")
            }
        }
    }

    private static void checkXml(String rel, String[] lines, List<String> violations) {
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i]
            int indent = 0
            while (indent < ln.length() && ln.charAt(indent) == (' ' as char)) {
                indent++
            }
            String rest = ln.substring(indent)
            if (rest.startsWith('<') && !rest.startsWith('<!--') && (indent % 4) != 0) {
                violations.add("${rel}:${i + 1}: XML element indentation must be a multiple of 4 spaces")
            }
        }
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.')
        return dot >= 0 ? name.substring(dot) : ''
    }

    private static String stripLineComment(String line) {
        boolean inStr = false
        boolean inChr = false
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i)
            if (inStr) {
                if (c == ('\\' as char)) {
                    i++
                } else if (c == ('"' as char)) {
                    inStr = false
                }
            } else if (inChr) {
                if (c == ('\\' as char)) {
                    i++
                } else if (c == ("'" as char)) {
                    inChr = false
                }
            } else if (c == ('"' as char)) {
                inStr = true
            } else if (c == ("'" as char)) {
                inChr = true
            } else if (c == ('/' as char) && i + 1 < line.length() && line.charAt(i + 1) == ('/' as char)) {
                return line.substring(0, i)
            }
        }
        return line
    }

    private static String stripStringLiterals(String line) {
        StringBuilder out = new StringBuilder(line.length())
        boolean inStr = false
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i)
            if (inStr) {
                if (c == ('\\' as char)) {
                    i++
                } else if (c == ('"' as char)) {
                    inStr = false
                    out.append('"')
                }
            } else if (c == ('"' as char)) {
                inStr = true
                out.append('"')
            } else {
                out.append(c)
            }
        }
        return out.toString()
    }

    private static final class Token {
        final String kind
        final String text
        final int start

        Token(String kind, String text, int start) {
            this.kind = kind
            this.text = text
            this.start = start
        }
    }

    private static List<Token> lexJava(String src) {
        List<Token> tokens = []
        int i = 0
        int n = src.length()
        while (i < n) {
            char c = src.charAt(i)
            if (c == (' ' as char) || c == ('\t' as char) || c == ('\r' as char) || c == ('\n' as char)) {
                int j = i + 1
                while (j < n && (src.charAt(j) == (' ' as char) || src.charAt(j) == ('\t' as char)
                    || src.charAt(j) == ('\r' as char) || src.charAt(j) == ('\n' as char))) {
                    j++
                }
                tokens.add(new Token('WS', src.substring(i, j), i))
                i = j
            } else if (c == ('/' as char) && i + 1 < n && src.charAt(i + 1) == ('/' as char)) {
                int j = src.indexOf('\n', i)
                if (j < 0) {
                    j = n
                }
                tokens.add(new Token('COMMENT', src.substring(i, j), i))
                i = j
            } else if (c == ('/' as char) && i + 1 < n && src.charAt(i + 1) == ('*' as char)) {
                int j = src.indexOf('*/', i + 2)
                j = j < 0 ? n : j + 2
                tokens.add(new Token('COMMENT', src.substring(i, j), i))
                i = j
            } else if (src.startsWith('"""', i)) {
                int j = i + 3
                while (j < n) {
                    if (src.charAt(j) == ('\\' as char)) {
                        j += 2
                    } else if (src.startsWith('"""', j)) {
                        j += 3
                        break
                    } else {
                        j++
                    }
                }
                tokens.add(new Token('STR', src.substring(i, Math.min(j, n)), i))
                i = j
            } else if (c == ('"' as char) || c == ("'" as char)) {
                int j = i + 1
                while (j < n) {
                    if (src.charAt(j) == ('\\' as char)) {
                        j += 2
                    } else if (src.charAt(j) == c) {
                        j++
                        break
                    } else {
                        j++
                    }
                }
                tokens.add(new Token('STR', src.substring(i, Math.min(j, n)), i))
                i = j
            } else if (Character.isJavaIdentifierStart(c)) {
                int j = i + 1
                while (j < n && Character.isJavaIdentifierPart(src.charAt(j))) {
                    j++
                }
                tokens.add(new Token('IDENT', src.substring(i, j), i))
                i = j
            } else if (Character.isDigit(c)) {
                int j = i + 1
                while (j < n && (Character.isLetterOrDigit(src.charAt(j))
                    || src.charAt(j) == ('.' as char) || src.charAt(j) == ('_' as char))) {
                    j++
                }
                tokens.add(new Token('NUM', src.substring(i, j), i))
                i = j
            } else {
                tokens.add(new Token('SYM', String.valueOf(c), i))
                i++
            }
        }
        return tokens
    }

    private static int matchPair(List<int[]> sig, List<Token> tokens, int startIdx, String openCh, String closeCh) {
        int depth = 0
        for (int k = startIdx; k < sig.size(); k++) {
            String v = tokens[sig[k][0]].text
            if (v == openCh) {
                depth++
            } else if (v == closeCh) {
                depth--
                if (depth == 0) {
                    return k
                }
            }
        }
        return -1
    }

    private static int lineNumberAt(String src, int offset) {
        int line = 1
        for (int i = 0; i < offset && i < src.length(); i++) {
            if (src.charAt(i) == ('\n' as char)) {
                line++
            }
        }
        return line
    }

    private static void checkJavaTokens(String rel, String src, List<String> violations) {
        List<Token> tokens = lexJava(src)
        List<int[]> sig = []
        for (int i = 0; i < tokens.size(); i++) {
            String k = tokens[i].kind
            if (k != 'WS' && k != 'COMMENT') {
                sig.add([i] as int[])
            }
        }

        // Track 'while' tokens belonging to 'do { ... } while (...);'
        Set<Integer> doWhileIndices = new HashSet<>()
        for (int si = 0; si < sig.size(); si++) {
            Token tok = tokens[sig[si][0]]
            if (tok.kind == 'IDENT' && tok.text == 'do' && si + 1 < sig.size()) {
                if (si > 0 && (tokens[sig[si - 1][0]].text == '.' || tokens[sig[si - 1][0]].text == '::')) {
                    continue
                }
                if (tokens[sig[si + 1][0]].text == '{') {
                    int endBrace = matchPair(sig, tokens, si + 1, '{', '}')
                    if (endBrace >= 0 && endBrace + 1 < sig.size()
                        && tokens[sig[endBrace + 1][0]].text == 'while') {
                        doWhileIndices.add(endBrace + 1)
                    }
                }
            }
        }

        for (int si = 0; si < sig.size(); si++) {
            Token tok = tokens[sig[si][0]]
            if (tok.kind != 'IDENT') {
                continue
            }
            if (si > 0 && (tokens[sig[si - 1][0]].text == '.' || tokens[sig[si - 1][0]].text == '::')) {
                continue
            }
            String kw = tok.text
            if (kw == 'catch' && si + 1 < sig.size() && tokens[sig[si + 1][0]].text == '(') {
                int rp = matchPair(sig, tokens, si + 1, '(', ')')
                if (rp >= 0 && rp + 1 < sig.size() && tokens[sig[rp + 1][0]].text == '{') {
                    int rb = matchPair(sig, tokens, rp + 1, '{', '}')
                    if (rb == rp + 2) {
                        int lbTok = sig[rp + 1][0]
                        int rbTok = sig[rb][0]
                        boolean hasComment = false
                        for (int t = lbTok + 1; t < rbTok; t++) {
                            if (tokens[t].kind == 'COMMENT') {
                                hasComment = true
                                break
                            }
                        }
                        if (!hasComment) {
                            violations.add("${rel}:${lineNumberAt(src, tok.start)}: bare empty catch block")
                        }
                    }
                }
            } else if ((kw == 'if' || kw == 'for' || kw == 'while')
                && !(kw == 'while' && doWhileIndices.contains(si))
                && si + 1 < sig.size() && tokens[sig[si + 1][0]].text == '(') {
                int rp = matchPair(sig, tokens, si + 1, '(', ')')
                if (rp >= 0 && rp + 1 < sig.size() && tokens[sig[rp + 1][0]].text != '{') {
                    violations.add("${rel}:${lineNumberAt(src, tok.start)}: unbraced '${kw}' statement")
                }
            } else if (kw == 'else' && si + 1 < sig.size()) {
                Token nxt = tokens[sig[si + 1][0]]
                if (nxt.text != '{' && !(nxt.kind == 'IDENT' && nxt.text == 'if')) {
                    violations.add("${rel}:${lineNumberAt(src, tok.start)}: unbraced 'else' statement")
                }
            }
        }
    }
}
