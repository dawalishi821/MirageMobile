package cn.mirage.scene;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Single-pass O(N) HTML scanner and document-start script/viewport injector for WebView wallpapers.
 * Tracks WHATWG rawtext/RCDATA/comment/attribute boundaries and nested {@code <template>} elements
 * so untrusted HTML cannot execute an early {@code <script>} or inline event handler before the
 * Mirage security shim, nor force Quirks Mode via pre-DOCTYPE injection.
 */
final class WebWallpaperHtmlSanitizer {
    private static final String VIEWPORT_META =
            "<meta name=\"viewport\" "
            + "content=\"width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no\">";
    private static final Pattern SCRIPT_CLOSE = Pattern.compile("</script", Pattern.CASE_INSENSITIVE);

    private WebWallpaperHtmlSanitizer() {}

    static String injectIntoEntryHtml(String html, String documentStartScript) {
        if (html == null) {
            html = "";
        }
        final boolean hasBom = html.startsWith("\uFEFF");
        final String body = hasBom ? html.substring(1) : html;
        final HtmlScan scan = scanHtmlLinear(body);

        final StringBuilder injected = new StringBuilder();
        if (!scan.hasViewportMeta) {
            injected.append(VIEWPORT_META);
        }
        if (documentStartScript != null && !documentStartScript.isEmpty()) {
            final String safeScript = SCRIPT_CLOSE.matcher(documentStartScript).replaceAll("<\\\\/script");
            injected.append("<script>").append(safeScript).append("</script>");
        }
        if (injected.length() == 0 && scan.removals.isEmpty()) {
            return html;
        }

        int insertAt = -1;
        if (injected.length() > 0) {
            insertAt = scan.headOpenEnd;
            if (insertAt < 0) {
                insertAt = scan.htmlOpenEnd;
            }
            if (insertAt < 0) {
                insertAt = Math.max(0, scan.doctypeEnd);
            }
            if (scan.firstExecStart >= 0 && scan.firstExecStart < insertAt) {
                insertAt = scan.firstExecStart;
            }
            if (scan.doctypeEnd >= 0 && insertAt < scan.doctypeEnd) {
                insertAt = scan.doctypeEnd;
            }
        }
        final StringBuilder out = new StringBuilder(body.length() + injected.length());
        int cursor = 0;
        boolean inserted = insertAt < 0;
        for (int i = 0; i < scan.removals.size(); i += 2) {
            final int remStart = scan.removals.get(i);
            final int remEnd = scan.removals.get(i + 1);
            if (!inserted && insertAt <= remStart) {
                out.append(body, cursor, insertAt).append(injected);
                cursor = insertAt;
                inserted = true;
            }
            if (remStart > cursor) {
                out.append(body, cursor, remStart);
            }
            if (!inserted && insertAt < remEnd) {
                out.append(injected);
                inserted = true;
            }
            cursor = Math.max(cursor, remEnd);
        }
        if (!inserted) {
            out.append(body, cursor, insertAt).append(injected);
            cursor = insertAt;
        }
        out.append(body, cursor, body.length());
        final String combined = out.toString();
        return hasBom ? ("\uFEFF" + combined) : combined;
    }

    private static final class HtmlScan {
        int doctypeEnd = -1;
        int headOpenEnd = -1;
        int htmlOpenEnd = -1;
        int firstExecStart = -1;
        boolean hasViewportMeta = false;
        final List<Integer> removals = new ArrayList<>();
    }

    private static final class ParsedTag {
        final int closeIdx;
        final boolean selfClosing;
        final boolean hasViewportMeta;
        final boolean hasEventAttr;
        final boolean hasHttpEquiv;

        ParsedTag(
                int closeIdx,
                boolean selfClosing,
                boolean hasViewportMeta,
                boolean hasEventAttr,
                boolean hasHttpEquiv) {
            this.closeIdx = closeIdx;
            this.selfClosing = selfClosing;
            this.hasViewportMeta = hasViewportMeta;
            this.hasEventAttr = hasEventAttr;
            this.hasHttpEquiv = hasHttpEquiv;
        }
    }

    private static boolean isRawHtmlElement(String tagName) {
        return "script".equals(tagName)
                || "style".equals(tagName)
                || "textarea".equals(tagName)
                || "title".equals(tagName)
                || "noscript".equals(tagName)
                || "xmp".equals(tagName)
                || "iframe".equals(tagName)
                || "noembed".equals(tagName)
                || "noframes".equals(tagName);
    }

    private static boolean isSafeHeadPreElement(String tagName) {
        return "html".equals(tagName)
                || "head".equals(tagName)
                || "meta".equals(tagName)
                || "title".equals(tagName)
                || "link".equals(tagName)
                || "base".equals(tagName)
                || "style".equals(tagName)
                || "noscript".equals(tagName)
                || "template".equals(tagName);
    }

    private static int skipHtmlComment(String html, int lt) {
        if (html.startsWith("<!-->", lt)) {
            return lt + 5;
        }
        if (html.startsWith("<!--->", lt)) {
            return lt + 6;
        }
        final int endNormal = html.indexOf("-->", lt + 4);
        final int endBang = html.indexOf("--!>", lt + 4);
        if (endNormal < 0 && endBang < 0) {
            return -1;
        }
        if (endBang >= 0 && (endNormal < 0 || endBang < endNormal)) {
            return endBang + 4;
        }
        return endNormal + 3;
    }

    private static HtmlScan scanHtmlLinear(String html) {
        final HtmlScan out = new HtmlScan();
        final int len = html.length();
        int i = 0;
        int foreignDepth = 0;
        boolean seenRootElement = false;
        while (i < len) {
            final int lt = html.indexOf('<', i);
            if (lt < 0 || lt + 1 >= len) {
                break;
            }
            if (html.startsWith("<!--", lt)) {
                final int nextIdx = skipHtmlComment(html, lt);
                if (nextIdx < 0) {
                    break;
                }
                i = nextIdx;
                continue;
            }
            if (!seenRootElement
                    && out.doctypeEnd < 0
                    && html.regionMatches(true, lt, "<!doctype", 0, 9)
                    && (lt + 9 == len || isHtmlSpace(html.charAt(lt + 9)) || html.charAt(lt + 9) == '>')) {
                final int gt = html.indexOf('>', lt + 9);
                if (gt < 0) {
                    break;
                }
                out.doctypeEnd = gt + 1;
                i = gt + 1;
                continue;
            }
            final char next = html.charAt(lt + 1);
            if (next == '/' && lt + 2 < len && isAsciiLetter(html.charAt(lt + 2))) {
                int closeNameEnd = lt + 2;
                while (closeNameEnd < len && isTagNameChar(html.charAt(closeNameEnd))) {
                    closeNameEnd++;
                }
                final String closeTag = html.substring(lt + 2, closeNameEnd).toLowerCase(Locale.ROOT);
                final ParsedTag parsedClose = parseTag(html, closeNameEnd, false, null);
                if (parsedClose == null) {
                    break;
                }
                if (foreignDepth > 0 && ("svg".equals(closeTag) || "math".equals(closeTag))) {
                    foreignDepth--;
                }
                i = parsedClose.closeIdx + 1;
                continue;
            }
            if (!isAsciiLetter(next)) {
                i = lt + 1;
                continue;
            }
            seenRootElement = true;
            int nameEnd = lt + 1;
            while (nameEnd < len && isTagNameChar(html.charAt(nameEnd))) {
                nameEnd++;
            }
            final String tagName = html.substring(lt + 1, nameEnd).toLowerCase(Locale.ROOT);
            final boolean isFrameTag = "iframe".equals(tagName) || "frame".equals(tagName);
            final ParsedTag tag = parseTag(
                    html, nameEnd, "meta".equals(tagName), isFrameTag ? out.removals : null);
            if (tag == null) {
                break;
            }
            if (out.firstExecStart < 0
                    && (tag.hasEventAttr
                    || tag.hasHttpEquiv
                    || "script".equals(tagName)
                    || !isSafeHeadPreElement(tagName))) {
                out.firstExecStart = lt;
            }
            if (foreignDepth == 0 && "template".equals(tagName)) {
                i = skipTemplateElement(html, tag.closeIdx + 1, out.removals);
                continue;
            }
            if ("svg".equals(tagName) || "math".equals(tagName)) {
                if (!tag.selfClosing) {
                    foreignDepth++;
                }
                i = tag.closeIdx + 1;
                continue;
            }
            if (foreignDepth > 0) {
                // Inside SVG/MathML, only <script> and <style> (when not self-closing) switch out of tree parsing.
                if (("script".equals(tagName) || "style".equals(tagName)) && !tag.selfClosing) {
                    final int closeStart = indexOfCloseTagIgnoreCase(html, tagName, tag.closeIdx + 1);
                    if (closeStart < 0) {
                        break;
                    }
                    final int closeEnd = html.indexOf('>', closeStart);
                    i = closeEnd >= 0 ? closeEnd + 1 : len;
                    continue;
                }
                i = tag.closeIdx + 1;
                continue;
            }
            if (isRawHtmlElement(tagName)) {
                final int closeStart = indexOfCloseTagIgnoreCase(html, tagName, tag.closeIdx + 1);
                if (closeStart < 0) {
                    break;
                }
                final int closeEnd = html.indexOf('>', closeStart);
                i = closeEnd >= 0 ? closeEnd + 1 : len;
                continue;
            }
            if (out.firstExecStart < 0) {
                if (out.headOpenEnd < 0 && "head".equals(tagName)) {
                    out.headOpenEnd = tag.closeIdx + 1;
                } else if (out.htmlOpenEnd < 0 && "html".equals(tagName)) {
                    out.htmlOpenEnd = tag.closeIdx + 1;
                }
            }
            if (!out.hasViewportMeta && tag.hasViewportMeta) {
                out.hasViewportMeta = true;
            }
            i = tag.closeIdx + 1;
        }
        return out;
    }

    private static int skipTemplateElement(String html, int from, List<Integer> removals) {
        final int len = html.length();
        int depth = 1;
        int foreignDepth = 0;
        int i = from;
        while (i < len && depth > 0) {
            final int lt = html.indexOf('<', i);
            if (lt < 0 || lt + 1 >= len) {
                return len;
            }
            if (html.startsWith("<!--", lt)) {
                final int nextIdx = skipHtmlComment(html, lt);
                if (nextIdx < 0) {
                    return len;
                }
                i = nextIdx;
                continue;
            }
            final char next = html.charAt(lt + 1);
            if (next == '/' && lt + 2 < len && isAsciiLetter(html.charAt(lt + 2))) {
                int closeNameEnd = lt + 2;
                while (closeNameEnd < len && isTagNameChar(html.charAt(closeNameEnd))) {
                    closeNameEnd++;
                }
                final String closeTag = html.substring(lt + 2, closeNameEnd).toLowerCase(Locale.ROOT);
                final ParsedTag closeParsed = parseTag(html, closeNameEnd, false, null);
                if (closeParsed == null) {
                    return len;
                }
                if (foreignDepth == 0 && "template".equals(closeTag)) {
                    depth--;
                } else if (foreignDepth > 0 && ("svg".equals(closeTag) || "math".equals(closeTag))) {
                    foreignDepth--;
                }
                i = closeParsed.closeIdx + 1;
                continue;
            }
            if (isAsciiLetter(next)) {
                int nameEnd = lt + 1;
                while (nameEnd < len && isTagNameChar(html.charAt(nameEnd))) {
                    nameEnd++;
                }
                final String tagName = html.substring(lt + 1, nameEnd).toLowerCase(Locale.ROOT);
                final boolean isFrameTag = "iframe".equals(tagName) || "frame".equals(tagName);
                final ParsedTag tag = parseTag(html, nameEnd, false, isFrameTag ? removals : null);
                if (tag == null) {
                    return len;
                }
                if (foreignDepth == 0 && "template".equals(tagName)) {
                    depth++;
                    i = tag.closeIdx + 1;
                    continue;
                }
                if ("svg".equals(tagName) || "math".equals(tagName)) {
                    if (!tag.selfClosing) {
                        foreignDepth++;
                    }
                    i = tag.closeIdx + 1;
                    continue;
                }
                if (foreignDepth > 0) {
                    if (("script".equals(tagName) || "style".equals(tagName)) && !tag.selfClosing) {
                        final int closeStart = indexOfCloseTagIgnoreCase(html, tagName, tag.closeIdx + 1);
                        if (closeStart < 0) {
                            return len;
                        }
                        final int closeEnd = html.indexOf('>', closeStart);
                        i = closeEnd >= 0 ? closeEnd + 1 : len;
                        continue;
                    }
                    i = tag.closeIdx + 1;
                    continue;
                }
                if (isRawHtmlElement(tagName)) {
                    final int closeStart = indexOfCloseTagIgnoreCase(html, tagName, tag.closeIdx + 1);
                    if (closeStart < 0) {
                        return len;
                    }
                    final int closeEnd = html.indexOf('>', closeStart);
                    i = closeEnd >= 0 ? closeEnd + 1 : len;
                    continue;
                }
                i = tag.closeIdx + 1;
                continue;
            }
            i = lt + 1;
        }
        return i;
    }

    /**
     * Parses HTML tag attributes using WHATWG attribute-state rules so quotes inside unquoted
     * attribute values (e.g. {@code <meta x=a">}) never swallow subsequent tags.
     */
    private static ParsedTag parseTag(
            String html, int from, boolean checkMetaAttrs, List<Integer> stripSrcdocRanges) {
        final int len = html.length();
        int i = from;
        boolean hasViewportMeta = false;
        boolean hasEventAttr = false;
        boolean hasHttpEquiv = false;
        boolean sawSlashBeforeGt = false;
        while (i < len) {
            final int wsStart = i;
            while (i < len && (isHtmlSpace(html.charAt(i)) || html.charAt(i) == '/')) {
                sawSlashBeforeGt = html.charAt(i) == '/';
                i++;
            }
            if (i >= len) {
                return null;
            }
            if (html.charAt(i) == '>') {
                return new ParsedTag(i, sawSlashBeforeGt, hasViewportMeta, hasEventAttr, hasHttpEquiv);
            }
            sawSlashBeforeGt = false;
            final int attrStart = i;
            while (i < len) {
                final char c = html.charAt(i);
                if (isHtmlSpace(c) || c == '=' || c == '>' || c == '/') {
                    break;
                }
                i++;
            }
            final String attrName = html.substring(attrStart, i).toLowerCase(Locale.ROOT);
            final boolean stripThisAttr = stripSrcdocRanges != null && "srcdoc".equals(attrName);
            if (attrName.length() > 2 && attrName.startsWith("on")) {
                hasEventAttr = true;
            }
            if (checkMetaAttrs && "http-equiv".equals(attrName)) {
                hasHttpEquiv = true;
            }
            while (i < len && isHtmlSpace(html.charAt(i))) {
                i++;
            }
            if (i < len && html.charAt(i) == '=') {
                i++;
                while (i < len && isHtmlSpace(html.charAt(i))) {
                    i++;
                }
                if (i >= len) {
                    if (stripThisAttr) {
                        stripSrcdocRanges.add(wsStart);
                        stripSrcdocRanges.add(len);
                    }
                    return null;
                }
                final char quoteOrChar = html.charAt(i);
                final String attrVal;
                if (quoteOrChar == '"' || quoteOrChar == '\'') {
                    final int valStart = i + 1;
                    final int valEnd = html.indexOf(quoteOrChar, valStart);
                    if (valEnd < 0) {
                        if (stripThisAttr) {
                            stripSrcdocRanges.add(wsStart);
                            stripSrcdocRanges.add(len);
                        }
                        return null;
                    }
                    attrVal = html.substring(valStart, valEnd);
                    i = valEnd + 1;
                    sawSlashBeforeGt = false;
                    if (stripThisAttr) {
                        stripSrcdocRanges.add(wsStart);
                        stripSrcdocRanges.add(i);
                    }
                } else if (quoteOrChar == '>') {
                    if (stripThisAttr) {
                        stripSrcdocRanges.add(wsStart);
                        stripSrcdocRanges.add(i);
                    }
                    return new ParsedTag(i, false, hasViewportMeta, hasEventAttr, hasHttpEquiv);
                } else {
                    final int valStart = i;
                    while (i < len && !isHtmlSpace(html.charAt(i)) && html.charAt(i) != '>') {
                        i++;
                    }
                    attrVal = html.substring(valStart, i);
                    if (stripThisAttr) {
                        stripSrcdocRanges.add(wsStart);
                        stripSrcdocRanges.add(i);
                    }
                    if (checkMetaAttrs && "name".equals(attrName)
                            && "viewport".equalsIgnoreCase(attrVal.trim())) {
                        hasViewportMeta = true;
                    }
                    if (i < len && html.charAt(i) == '>') {
                        return new ParsedTag(i, false, hasViewportMeta, hasEventAttr, hasHttpEquiv);
                    }
                    continue;
                }
                if (checkMetaAttrs && "name".equals(attrName)
                        && "viewport".equalsIgnoreCase(attrVal.trim())) {
                    hasViewportMeta = true;
                }
            } else if (stripThisAttr) {
                stripSrcdocRanges.add(wsStart);
                stripSrcdocRanges.add(i);
            }
        }
        return null;
    }

    private static int indexOfCloseTagIgnoreCase(String html, String tagName, int from) {
        final int len = html.length();
        final int tagLen = tagName.length();
        int i = from;
        while (i < len) {
            final int lt = html.indexOf('<', i);
            if (lt < 0 || lt + 2 + tagLen > len) {
                return -1;
            }
            if (html.charAt(lt + 1) == '/'
                    && html.regionMatches(true, lt + 2, tagName, 0, tagLen)) {
                final int after = lt + 2 + tagLen;
                if (after == len) {
                    return lt;
                }
                final char c = html.charAt(after);
                // WHATWG §13.2.5.16: rawtext end tags close ONLY on HTML whitespace, '/', or '>'.
                if (isHtmlSpace(c) || c == '/' || c == '>') {
                    return lt;
                }
            }
            i = lt + 1;
        }
        return -1;
    }

    private static boolean isHtmlSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f';
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isTagNameChar(char c) {
        return isAsciiLetter(c) || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == ':';
    }
}
