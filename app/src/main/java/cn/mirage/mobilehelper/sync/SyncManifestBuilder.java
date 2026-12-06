package cn.mirage.mobilehelper.sync;

import cn.mirage.steam.JsonSanitizer;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Walks an original wallpaper directory ({@code video}, {@code scene}, or {@code web}),
 * verifies symlink/path safety and entry existence, computes SHA-256 digests, and produces a
 * validated {@link SyncProtocol.TransferOffer}.
 */
public final class SyncManifestBuilder {
    private static final int HASH_BUFFER_SIZE = 256 * 1024;

    private SyncManifestBuilder() {}

    public record Metadata(
            String transferId,
            String wallpaperId,
            String sourceKind,
            String contentRating,
            String description,
            boolean baked,
            String dependencyId,
            String titleOverride,
            JSONObject userProperties) {

        public static Metadata local(String wallpaperId) {
            return new Metadata(
                    UUID.randomUUID().toString(),
                    wallpaperId == null ? "" : wallpaperId,
                    SyncProtocol.SOURCE_LOCAL,
                    "Unknown", "", false, "", null, null);
        }

        public static Metadata workshop(String workshopId) {
            return new Metadata(
                    UUID.randomUUID().toString(),
                    workshopId == null ? "" : workshopId,
                    SyncProtocol.SOURCE_WORKSHOP,
                    "Unknown", "", false, "", null, null);
        }
    }

    @FunctionalInterface
    public interface Progress {
        void onProgress(long hashedBytes, long totalBytes, String currentPath);
    }

    public static SyncProtocol.TransferOffer build(
            File wallpaperDir,
            Metadata metadata,
            BooleanSupplier cancelled,
            Progress progress) throws Exception {
        if (wallpaperDir == null || !wallpaperDir.isDirectory()
                || Files.isSymbolicLink(wallpaperDir.toPath())) {
            throw new IOException("Invalid wallpaper directory");
        }
        File projectFile = new File(wallpaperDir, "project.json");
        if (!projectFile.isFile() || Files.isSymbolicLink(projectFile.toPath())
                || projectFile.length() < 1L
                || projectFile.length() > SyncProtocol.MAX_PROJECT_JSON_BYTES) {
            throw new IOException("Missing or invalid project.json");
        }

        JSONObject project = parseProjectJson(Files.readAllBytes(projectFile.toPath()));
        if (hasExternalDependency(project)) {
            throw new IOException("Unmaterialized preset/dependent wallpaper cannot be transferred directly");
        }
        String type = SyncProtocol.optNonNullString(project, "type", "").trim().toLowerCase(Locale.ROOT);
        if (!SyncProtocol.isSupportedWallpaperType(type)) {
            throw new IOException("Unsupported wallpaper type: " + type);
        }
        verifyEntryExists(wallpaperDir, project, type);

        Metadata effectiveMeta = metadata != null ? metadata : Metadata.local("");
        String transferId = (effectiveMeta.transferId() != null && !effectiveMeta.transferId().isEmpty())
                ? effectiveMeta.transferId()
                : UUID.randomUUID().toString();

        String title = (effectiveMeta.titleOverride() != null && !effectiveMeta.titleOverride().trim().isEmpty())
                ? effectiveMeta.titleOverride().trim()
                : SyncProtocol.optNonNullString(project, "title", "Untitled Wallpaper").trim();
        if (title.isEmpty()) {
            title = "Untitled Wallpaper";
        }

        String rating = (effectiveMeta.contentRating() != null && !"Unknown".equals(effectiveMeta.contentRating()))
                ? effectiveMeta.contentRating()
                : SyncProtocol.optNonNullString(project, "contentrating", "Unknown");
        String description = (effectiveMeta.description() != null && !effectiveMeta.description().isEmpty())
                ? effectiveMeta.description()
                : SyncProtocol.optNonNullString(project, "description", "");
        boolean baked = effectiveMeta.baked() || project.optBoolean("mirage_baked", false);
        String dependencyId = (effectiveMeta.dependencyId() != null && !effectiveMeta.dependencyId().isEmpty())
                ? effectiveMeta.dependencyId()
                : SyncProtocol.optNonNullString(project, "dependency", "").trim();

        Path rootPath = wallpaperDir.toPath();
        List<CollectedFile> collected = collectFiles(rootPath, cancelled);
        Collections.sort(collected, (a, b) -> a.relativePath.compareTo(b.relativePath));

        long totalBytes = 0L;
        for (CollectedFile item : collected) {
            if (SyncProtocol.MAX_TOTAL_BYTES - totalBytes < item.size) {
                throw new IOException("Wallpaper size exceeds 32 GiB protocol limit");
            }
            totalBytes += item.size;
        }

        List<SyncProtocol.FileEntry> entries = new ArrayList<>(collected.size());
        byte[] buffer = new byte[HASH_BUFFER_SIZE];
        long hashed = 0L;
        for (int i = 0; i < collected.size(); i++) {
            checkCancelled(cancelled);
            CollectedFile item = collected.get(i);
            String sha256 = sha256File(item.path, buffer, cancelled);
            hashed += item.size;
            if (progress != null) {
                progress.onProgress(hashed, totalBytes, item.relativePath);
            }
            entries.add(new SyncProtocol.FileEntry(i, item.relativePath, item.size, sha256));
        }

        SyncProtocol.TransferOffer offer = new SyncProtocol.TransferOffer(
                transferId,
                effectiveMeta.wallpaperId(),
                effectiveMeta.sourceKind(),
                title,
                type,
                rating,
                description,
                baked,
                dependencyId,
                totalBytes,
                Collections.unmodifiableList(entries),
                effectiveMeta.userProperties());
        SyncProtocol.validateOffer(offer);
        return offer;
    }

    public static JSONObject parseProjectJson(byte[] bytes) throws JSONException {
        int offset = (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) ? 3 : 0;
        String text = new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        try {
            return new JSONObject(text);
        } catch (JSONException ignored) {
            return new JSONObject(JsonSanitizer.sanitizeJsonCpp(text));
        }
    }

    public static boolean hasExternalDependency(JSONObject project) {
        if (project == null || !project.has("dependency") || project.isNull("dependency")) {
            return false;
        }
        Object raw = project.opt("dependency");
        if (raw instanceof Number num) {
            return num.longValue() != 0L;
        }
        String dep = String.valueOf(raw).trim();
        return !dep.isEmpty() && !"0".equals(dep);
    }

    public static String validatePreviewPath(File root, JSONObject project) throws IOException {
        if (project == null || !project.has("preview") || project.isNull("preview")) {
            return "";
        }
        Object rawPreview = project.opt("preview");
        if (!(rawPreview instanceof String preview)) {
            throw new IOException("Invalid preview field in project.json");
        }
        if (preview.indexOf('\0') >= 0 || hasControlOrSurrogate(preview)) {
            throw new IOException("Unsafe project.json preview entry: " + preview);
        }
        String trimmed = preview.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        String normalized = trimmed.replace('\\', '/');
        if (normalized.startsWith("/") || hasWindowsDrivePrefix(normalized)) {
            throw new IOException("Unsafe project.json preview entry: " + preview);
        }
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.isEmpty()
                || normalized.startsWith("/")
                || hasWindowsDrivePrefix(normalized)
                || !SyncProtocol.isSafeRelativePath(normalized)) {
            throw new IOException("Unsafe project.json preview entry: " + preview);
        }
        resolveContainedNoLinks(root, normalized);
        return normalized;
    }

    private static boolean hasWindowsDrivePrefix(String value) {
        if (value == null || value.length() < 2 || value.charAt(1) != ':') {
            return false;
        }
        char first = value.charAt(0);
        return (first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z');
    }

    private static void verifyEntryExists(File root, JSONObject project, String type) throws IOException {
        validatePreviewPath(root, project);
        String defaultEntry = "scene".equals(type) ? "scene.json" : "web".equals(type) ? "index.html" : "";
        String rel = SyncProtocol.optNonNullString(project, "file", defaultEntry).trim().replace('\\', '/');
        while (rel.startsWith("./")) {
            rel = rel.substring(2);
        }
        if (rel.isEmpty()) {
            rel = defaultEntry;
        }
        if (resolveExistingNoLinks(root, rel) != null) {
            return;
        }
        if ("scene".equals(type)) {
            int dot = rel.lastIndexOf('.');
            int slash = rel.lastIndexOf('/');
            String pkgRel = (dot > slash ? rel.substring(0, dot) : rel) + ".pkg";
            if (resolveExistingNoLinks(root, pkgRel) != null) {
                return;
            }
            if (!"scene.pkg".equalsIgnoreCase(pkgRel)
                    && resolveExistingNoLinks(root, "scene.pkg") != null) {
                return;
            }
        }
        throw new IOException("Wallpaper entry file missing: " + rel);
    }

    private static File resolveExistingNoLinks(File root, String relativePath) throws IOException {
        File exact = resolveContainedNoLinks(root, relativePath);
        if (exact.isFile()) {
            return exact;
        }
        String[] parts = relativePath.split("/");
        File current = root;
        for (int i = 0; i < parts.length; i++) {
            boolean last = (i == parts.length - 1);
            File next = new File(current, parts[i]);
            if (!next.exists()) {
                File[] children = current.listFiles();
                File matched = null;
                if (children != null) {
                    for (File child : children) {
                        if (child.getName().equalsIgnoreCase(parts[i])) {
                            matched = child;
                            break;
                        }
                    }
                }
                if (matched == null) {
                    return null;
                }
                next = matched;
            }
            if (Files.isSymbolicLink(next.toPath())) {
                throw new IOException("Symbolic link not allowed: " + relativePath);
            }
            if (last) {
                return next.isFile() ? next : null;
            }
            if (!next.isDirectory()) {
                return null;
            }
            current = next;
        }
        return null;
    }

    public static File resolveContainedNoLinks(File root, String relativePath) throws IOException {
        if (root == null || Files.isSymbolicLink(root.toPath()) || !SyncProtocol.isSafeRelativePath(relativePath)) {
            throw new IOException("Unsafe relative path: " + relativePath);
        }
        File current = root;
        for (String segment : relativePath.split("/")) {
            current = new File(current, segment);
            if (Files.isSymbolicLink(current.toPath())) {
                throw new IOException("Symbolic link not allowed: " + relativePath);
            }
        }
        File rootCanon = root.getCanonicalFile();
        File targetCanon = current.getCanonicalFile();
        if (!targetCanon.toPath().startsWith(rootCanon.toPath()) || targetCanon.equals(rootCanon)) {
            throw new IOException("Path escapes root directory: " + relativePath);
        }
        return current;
    }

    private record CollectedFile(String relativePath, Path path, long size) {}

    private static List<CollectedFile> collectFiles(Path root, BooleanSupplier cancelled)
            throws IOException {
        List<CollectedFile> list = new ArrayList<>();
        Set<String> lowerPaths = new HashSet<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                checkCancelled(cancelled);
                if (Files.isSymbolicLink(dir)) {
                    throw new IOException("Symbolic link directory not allowed: " + dir);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                checkCancelled(cancelled);
                if (Files.isSymbolicLink(file)) {
                    throw new IOException("Symbolic link file not allowed: " + file);
                }
                if (!attrs.isRegularFile()) {
                    throw new IOException("Unsupported special file in wallpaper directory: " + file);
                }
                String rel = root.relativize(file).toString().replace(File.separatorChar, '/');
                if (!SyncProtocol.isSafeRelativePath(rel)) {
                    throw new IOException("Unsafe file path: " + rel);
                }
                if (!lowerPaths.add(rel.toLowerCase(Locale.ROOT))) {
                    throw new IOException("Case-insensitive duplicate path: " + rel);
                }
                if (list.size() >= SyncProtocol.MAX_FILES) {
                    throw new IOException("Too many files in wallpaper directory (max "
                            + SyncProtocol.MAX_FILES + ")");
                }
                list.add(new CollectedFile(rel, file, attrs.size()));
                return FileVisitResult.CONTINUE;
            }
        });
        if (list.isEmpty()) {
            throw new IOException("Wallpaper directory contains no files");
        }
        return list;
    }

    private static String sha256File(Path path, byte[] buffer, BooleanSupplier cancelled)
            throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(path)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                checkCancelled(cancelled);
                if (n > 0) {
                    md.update(buffer, 0, n);
                }
            }
        }
        return SyncCrypto.hexEncode(md.digest());
    }

    private static boolean hasControlOrSurrogate(String value) {
        for (int i = 0; i < value.length();) {
            int cp = value.codePointAt(i);
            if (cp < 0x20 || cp == 0x7F || (cp <= 0xFFFF && Character.isSurrogate((char) cp))) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
        if ((cancelled != null && cancelled.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
            throw new IOException("Transfer preparation cancelled");
        }
    }
}
