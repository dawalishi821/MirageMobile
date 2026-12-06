package cn.mirage.mobilehelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Detects UHD and pixel-art scene profiles from tags, scene JSON, and TEX headers. */
final class SceneProfileDetector {
    static final long UHD_PIXEL_THRESHOLD = 2_075_520L;
    static final long PIXEL_ART_PIXEL_THRESHOLD = 307_200L;
    private static final int TEX_FLAG_NO_INTERPOLATION = 1;
    private static final int TEX_FLAG_IS_3D = 1 << 6;
    private static final int MAX_TEX_SAMPLES = 256;
    private static final int MAX_SCENE_JSON_BYTES = 4 * 1024 * 1024;
    private static final int TEX_HEADER_MIN_BYTES = 42;
    private static final int TEX_HEADER_MAX_BYTES = 48;

    record Hint(boolean pixelArt, boolean uhd, float contentAspect) {
        static final Hint NONE = new Hint(false, false, 0f);

        Hint(boolean pixelArt, boolean uhd) {
            this(pixelArt, uhd, 0f);
        }

        boolean detected() {
            return pixelArt || uhd;
        }
    }

    private static final class TexCounts {
        int total;
        int nearest;
        boolean uhd;
    }

    private SceneProfileDetector() {}

    static Hint detectFromTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return Hint.NONE;
        }
        boolean pixelArt = false;
        boolean uhd = false;
        float contentAspect = 0f;
        for (String tag : tags) {
            if (tag == null) {
                continue;
            }
            String trimmed = tag.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("pixel art".equalsIgnoreCase(trimmed)) {
                pixelArt = true;
                continue;
            }
            long[] dims = parseResolutionTag(trimmed);
            if (dims != null) {
                if (contentAspect <= 0f) {
                    contentAspect = (float) dims[0] / (float) dims[1];
                }
                if (!uhd) {
                    long pixels = dims[0] > Long.MAX_VALUE / dims[1] ? Long.MAX_VALUE : dims[0] * dims[1];
                    if (pixels > UHD_PIXEL_THRESHOLD) {
                        uhd = true;
                    }
                }
            }
        }
        return new Hint(pixelArt, uhd, contentAspect);
    }

    static Hint detectFromDirectory(File directory) {
        if (directory == null || !directory.isDirectory() || Files.isSymbolicLink(directory.toPath())) {
            return Hint.NONE;
        }
        try {
            boolean pixelArt = false;
            boolean uhd = false;
            float contentAspect = 0f;
            TexCounts counts = new TexCounts();
            Set<String> seenTex = new HashSet<>();
            Set<File> visited = new HashSet<>();
            JSONObject baseSceneJson = null;
            File current = directory;
            for (int depth = 0; current != null && depth < 8; depth++) {
                if (!current.isDirectory() || Files.isSymbolicLink(current.toPath())
                        || !visited.add(current.getCanonicalFile())) {
                    break;
                }
                File projectFile = new File(current, "project.json");
                if (!projectFile.isFile() || Files.isSymbolicLink(projectFile.toPath())
                        || projectFile.length() > 1024 * 1024) {
                    break;
                }
                JSONObject project = SceneJson.parseObject(Files.readAllBytes(projectFile.toPath()));
                Hint tagHint = detectFromTags(readTags(project.optJSONArray("tags")));
                if (tagHint.pixelArt()) {
                    pixelArt = true;
                }
                if (tagHint.uhd()) {
                    uhd = true;
                }
                if (contentAspect <= 0f && tagHint.contentAspect() > 0f) {
                    contentAspect = tagHint.contentAspect();
                }

                String entryFile = normalizeRelPath(project.optString("file", "scene.json"));
                String pkgRel = entryFile.toLowerCase(Locale.ROOT).endsWith(".pkg") ? entryFile : "scene.pkg";
                String sceneRel = entryFile.toLowerCase(Locale.ROOT).endsWith(".pkg") || entryFile.isEmpty()
                        ? "scene.json" : entryFile;

                // Loose files override scene.pkg (matching ScenePackage precedence).
                inspectLooseMaterials(current, counts, seenTex);
                JSONObject sceneJson = readLooseSceneJson(current, sceneRel);
                File pkgFile = resolveSafeFile(current, pkgRel);
                if (pkgFile != null && pkgFile.isFile()) {
                    try {
                        byte[] pkgSceneBytes = inspectPkg(pkgFile, sceneRel, counts, seenTex, sceneJson == null);
                        if (sceneJson == null && pkgSceneBytes != null) {
                            sceneJson = SceneJson.parseObject(pkgSceneBytes);
                        }
                    } catch (Exception ignored) {
                        // Ignored: best-effort operation.
                    }
                }
                if (sceneJson != null) {
                    baseSceneJson = sceneJson;
                }

                String depId = project.isNull("dependency") ? "" : project.optString("dependency").trim();
                if (depId.isEmpty() || "0".equals(depId)) {
                    break;
                }
                try { depId = Long.toUnsignedString(cn.mirage.steam.SteamCore.parseId(depId)); }
                catch (IllegalArgumentException invalid) { break; }
                File parent = current.getParentFile();
                if (parent == null) {
                    break;
                }
                current = new File(parent, depId);
            }

            if (baseSceneJson != null) {
                JSONObject general = baseSceneJson.optJSONObject("general");
                JSONObject ortho = general == null ? null : general.optJSONObject("orthogonalprojection");
                if (ortho != null) {
                    long w = ortho.optLong("width", 0L);
                    long h = ortho.optLong("height", 0L);
                    if (w > 0 && h > 0) {
                        contentAspect = (float) w / (float) h;
                        if (exceedsThreshold(w, h, UHD_PIXEL_THRESHOLD)) {
                            uhd = true;
                        }
                        if (belowThreshold(w, h, PIXEL_ART_PIXEL_THRESHOLD)) {
                            pixelArt = true;
                        }
                    }
                }
            }

            if (counts.uhd) {
                uhd = true;
            }
            if (counts.total > 0 && counts.nearest * 2 >= counts.total) {
                pixelArt = true;
            }

            return new Hint(pixelArt, uhd, contentAspect);
        } catch (Exception ignored) {
            return Hint.NONE;
        }
    }

    private static List<String> readTags(JSONArray array) {
        if (array == null || array.length() == 0) {
            return List.of();
        }
        List<String> out = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, "");
            if (!value.isEmpty()) {
                out.add(value);
            }
        }
        return out;
    }

    private static long[] parseResolutionTag(String tag) {
        String cleaned = stripPrefixIgnoreCase(tag, "ultrawide ");
        cleaned = stripPrefixIgnoreCase(cleaned, "dual ");
        cleaned = stripPrefixIgnoreCase(cleaned, "triple ");
        cleaned = stripPrefixIgnoreCase(cleaned, "portrait ");
        int sep = cleaned.indexOf(" x ");
        if (sep <= 0) {
            return null;
        }
        try {
            long w = Long.parseLong(cleaned.substring(0, sep).trim());
            long h = Long.parseLong(cleaned.substring(sep + 3).trim());
            if (w <= 0 || h <= 0) {
                return null;
            }
            return new long[]{w, h};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String stripPrefixIgnoreCase(String value, String prefix) {
        if (value.length() >= prefix.length()
                && value.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return value.substring(prefix.length());
        }
        return value;
    }

    private static boolean exceedsThreshold(long w, long h, long threshold) {
        return w > 0 && h > 0 && (w > threshold / h || w * h > threshold);
    }

    private static boolean belowThreshold(long w, long h, long threshold) {
        return w > 0 && h > 0 && w <= threshold && h <= threshold && (w <= threshold / h && w * h < threshold);
    }

    private static JSONObject readLooseSceneJson(File directory, String sceneRel) {
        File sceneFile = resolveSafeFile(directory, sceneRel);
        if (sceneFile == null || !sceneFile.isFile() || sceneFile.length() > MAX_SCENE_JSON_BYTES) {
            return null;
        }
        try {
            return SceneJson.parseObject(Files.readAllBytes(sceneFile.toPath()));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static byte[] inspectPkg(File pkgFile, String sceneRel, TexCounts counts,
                                     Set<String> seenTex, boolean wantSceneJson) {
        byte[] sceneBytes = null;
        long fileSize = pkgFile.length();
        try (RandomAccessFile input = new RandomAccessFile(pkgFile, "r")) {
            if (PackageIo.readWord(input) != 8) {
                return null;
            }
            String magic = PackageIo.readAscii(input, 8);
            if (!magic.matches("PKGV\\d{4}")) {
                return null;
            }
            long entryCount = PackageIo.readWord(input);
            if (entryCount < 1 || entryCount > 100_000) {
                return null;
            }

            long sceneOffset = -1L;
            long sceneSize = 0L;
            String sceneKey = sceneRel.toLowerCase(Locale.ROOT);
            List<String> texNames = new ArrayList<>();
            List<Long> texOffsets = new ArrayList<>();
            List<Long> texSizes = new ArrayList<>();

            for (long i = 0; i < entryCount; i++) {
                long nameLen = PackageIo.readWord(input);
                if (nameLen < 1 || nameLen > 1024) {
                    return null;
                }
                String name = normalizeRelPath(readUtf8(input, (int) nameLen));
                long offset = PackageIo.readWord(input);
                long size = PackageIo.readWord(input);
                if (input.getFilePointer() > 16 * 1024 * 1024) {
                    return null;
                }
                if (name.isEmpty()) {
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if (wantSceneJson && lower.equals(sceneKey)) {
                    sceneOffset = offset;
                    sceneSize = size;
                } else if (lower.startsWith("materials/") && lower.endsWith(".tex")
                        && size >= TEX_HEADER_MIN_BYTES && texNames.size() < MAX_TEX_SAMPLES) {
                    texNames.add(lower);
                    texOffsets.add(offset);
                    texSizes.add(size);
                }
            }

            long dataStart = input.getFilePointer();
            if (wantSceneJson && sceneOffset >= 0 && sceneSize > 0 && sceneSize <= MAX_SCENE_JSON_BYTES
                    && sceneOffset <= fileSize - dataStart && sceneSize <= fileSize - dataStart - sceneOffset) {
                input.seek(dataStart + sceneOffset);
                sceneBytes = new byte[(int) sceneSize];
                input.readFully(sceneBytes);
            }

            byte[] headerBuf = new byte[TEX_HEADER_MAX_BYTES];
            for (int i = 0; i < texNames.size() && counts.total < MAX_TEX_SAMPLES; i++) {
                long offset = texOffsets.get(i);
                long size = texSizes.get(i);
                if (offset > fileSize - dataStart || size > fileSize - dataStart - offset) {
                    continue;
                }
                int toRead = (int) Math.min(TEX_HEADER_MAX_BYTES, size);
                input.seek(dataStart + offset);
                input.readFully(headerBuf, 0, toRead);
                if (seenTex.add(texNames.get(i))) {
                    inspectTexHeader(headerBuf, toRead, counts);
                }
            }
        } catch (Exception ignored) {
            return sceneBytes;
        }
        return sceneBytes;
    }

    private static void inspectLooseMaterials(File directory, TexCounts counts, Set<String> seenTex) {
        if (counts.total >= MAX_TEX_SAMPLES) {
            return;
        }
        File materials = resolveSafeFile(directory, "materials");
        if (materials == null || !materials.isDirectory()) {
            return;
        }
        Path rootPath = directory.toPath();
        byte[] headerBuf = new byte[TEX_HEADER_MAX_BYTES];
        try (var stream = Files.walk(materials.toPath(), 8)) {
            for (var it = stream.iterator(); it.hasNext() && counts.total < MAX_TEX_SAMPLES;) {
                Path path = it.next();
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String rel = normalizeRelPath(rootPath.relativize(path).toString().replace(File.separatorChar, '/'));
                String lower = rel.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".tex") || !seenTex.add(lower)) {
                    continue;
                }
                File file = path.toFile();
                if (file.length() < TEX_HEADER_MIN_BYTES) {
                    continue;
                }
                try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                    int read = raf.read(headerBuf);
                    inspectTexHeader(headerBuf, read, counts);
                } catch (IOException ignored) {
                    // Ignored: optional read or probe failed; fallback applies.
                }
            }
        } catch (IOException | UncheckedIOException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
    }

    private static void inspectTexHeader(byte[] bytes, int length, TexCounts counts) {
        if (length < TEX_HEADER_MIN_BYTES) {
            return;
        }
        String texv = new String(bytes, 0, 8, StandardCharsets.US_ASCII);
        String texi = new String(bytes, 9, 8, StandardCharsets.US_ASCII);
        if (bytes[8] != 0 || bytes[17] != 0 || !texv.matches("TEXV000[1-5]") || !"TEXI0001".equals(texi)) {
            return;
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes, 18, length - 18).order(ByteOrder.LITTLE_ENDIAN);
        buf.getInt(); // format
        int flags = buf.getInt();
        long texWidth = Integer.toUnsignedLong(buf.getInt());
        long texHeight = Integer.toUnsignedLong(buf.getInt());
        long imageWidth = Integer.toUnsignedLong(buf.getInt());
        long imageHeight = Integer.toUnsignedLong(buf.getInt());
        if ((flags & TEX_FLAG_IS_3D) != 0 && buf.remaining() < 4) {
            return;
        }

        counts.total++;
        if ((flags & TEX_FLAG_NO_INTERPOLATION) != 0) {
            counts.nearest++;
        }
        long w = imageWidth > 0 ? imageWidth : texWidth;
        long h = imageHeight > 0 ? imageHeight : texHeight;
        if (exceedsThreshold(w, h, UHD_PIXEL_THRESHOLD)) {
            counts.uhd = true;
        }
    }

    private static File resolveSafeFile(File root, String rel) {
        try {
            return PackageIo.containedNoLinks(root, rel, "");
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String normalizeRelPath(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace('\\', '/').trim();
        while (s.startsWith("./")) {
            s = s.substring(2);
        }
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }

    private static String readUtf8(RandomAccessFile file, int length) throws IOException {
        byte[] buf = new byte[length];
        file.readFully(buf);
        return new String(buf, StandardCharsets.UTF_8);
    }
}
