package cn.mirage.mobilehelper;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.util.Locale;

import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.SceneEngineSupport;

/**
 * Resolves launchable local {@code scene}, {@code video}, and {@code web} wallpaper sources
 * under app-private storage.
 */
final class MirageSceneEntry {
    record Target(@NonNull String type, @NonNull File file, long offset, long length) {}

    private MirageSceneEntry() {}

    static boolean isCandidateType(@Nullable Context context, @Nullable String rawType) {
        if (context == null || rawType == null) {
            return false;
        }
        final String clean = rawType.trim().toLowerCase(Locale.ROOT);
        if (SceneConfig.TYPE_SCENE.equals(clean)) {
            return SceneEngineSupport.isSupported(context);
        }
        if (SceneConfig.TYPE_VIDEO.equals(clean)) {
            return SceneEngineSupport.isVideoSupported();
        }
        if (SceneConfig.TYPE_WEB.equals(clean)) {
            return SceneEngineSupport.isWebSupported(context);
        }
        return false;
    }

    @Nullable
    static Target resolve(@Nullable Context context, @Nullable String id) {
        if (context == null || id == null || id.isEmpty()) {
            return null;
        }
        try {
            WorkshopTasks.Downloaded item = WorkshopTasks.find(context, id);
            if (item == null || item.type == null) {
                return null;
            }
            final String cleanType = item.type.trim().toLowerCase(Locale.ROOT);
            if (SceneConfig.TYPE_VIDEO.equals(cleanType)) {
                if (!SceneEngineSupport.isVideoSupported()) {
                    return null;
                }
                WorkshopTasks.VideoSource source = item.videoSource();
                if (source == null || source.file() == null || !source.file().isFile()) {
                    return null;
                }
                return new Target(
                        SceneConfig.TYPE_VIDEO,
                        source.file(),
                        Math.max(0L, source.offset()),
                        Math.max(0L, source.length()));
            }
            if (SceneConfig.TYPE_WEB.equals(cleanType)) {
                if (!SceneEngineSupport.isWebSupported(context)) {
                    return null;
                }
                return resolveWebTarget(item.directory);
            }
            if (SceneConfig.TYPE_SCENE.equals(cleanType)) {
                if (!SceneEngineSupport.isSupported(context)) {
                    return null;
                }
                File scene = resolveSceneFile(item.directory);
                return scene != null
                        ? new Target(SceneConfig.TYPE_SCENE, scene, 0L, 0L)
                        : null;
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    @Nullable
    static File resolveSceneFile(@Nullable File dir) throws Exception {
        if (dir == null || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) {
            return null;
        }
        File projectFile = PackageIo.containedNoLinks(
                dir, "project.json",
                AppLocale.tr("场景项目路径不安全或含链接", "Scene project path is unsafe or contains links"));
        if (!projectFile.isFile() || projectFile.length() > 1024L * 1024L) {
            return null;
        }
        JSONObject project = SceneJson.parseObject(Files.readAllBytes(projectFile.toPath()));
        String entryRel = normalizeRelativePath(
                project.isNull("file") ? null : project.optString("file", "scene.json"),
                "scene.json");
        String entryErr = AppLocale.tr(
                "场景入口文件路径不安全或含链接", "Scene entry file path is unsafe or contains links");
        File resolved = PackageIo.containedNoLinks(dir, entryRel, entryErr);
        if (resolved.isFile()) {
            return resolved;
        }
        File ciResolved = findCaseInsensitiveNoLinks(dir, entryRel, entryErr);
        if (ciResolved != null) {
            return ciResolved;
        }
        String pkgErr = AppLocale.tr(
                "场景包路径不安全或含链接", "Scene package path is unsafe or contains links");
        int dot = entryRel.lastIndexOf('.');
        int slash = entryRel.lastIndexOf('/');
        String pkgRel = (dot > slash ? entryRel.substring(0, dot) : entryRel) + ".pkg";
        File pkgFile = PackageIo.containedNoLinks(dir, pkgRel, pkgErr);
        if (pkgFile.isFile() || findCaseInsensitiveNoLinks(dir, pkgRel, pkgErr) != null) {
            return resolved;
        }
        if (!"scene.pkg".equalsIgnoreCase(pkgRel)) {
            File fallbackPkg = PackageIo.containedNoLinks(dir, "scene.pkg", pkgErr);
            if (fallbackPkg.isFile() || findCaseInsensitiveNoLinks(dir, "scene.pkg", pkgErr) != null) {
                return resolved;
            }
        }
        return null;
    }

    @Nullable
    static File resolveWebFile(@Nullable File dir) throws Exception {
        if (dir == null || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) {
            return null;
        }
        File projectFile = PackageIo.containedNoLinks(
                dir, "project.json",
                AppLocale.tr("网页项目路径不安全或含链接", "Web project path is unsafe or contains links"));
        if (!projectFile.isFile() || projectFile.length() > 1024L * 1024L) {
            return null;
        }
        JSONObject project = SceneJson.parseObject(Files.readAllBytes(projectFile.toPath()));
        String entryRel = normalizeRelativePath(
                project.isNull("file") ? null : project.optString("file", "index.html"),
                "index.html");
        String entryErr = AppLocale.tr(
                "网页入口文件路径不安全或含链接", "Web entry file path is unsafe or contains links");
        File entryFile = PackageIo.containedNoLinks(dir, entryRel, entryErr);
        if (entryFile.isFile()) {
            return entryFile;
        }
        return findCaseInsensitiveNoLinks(dir, entryRel, entryErr);
    }

    static String normalizeRelativePath(@Nullable String raw, @NonNull String fallback) {
        if (raw == null) {
            return fallback;
        }
        String normalized = raw.trim().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized.isEmpty() ? fallback : normalized;
    }

    @Nullable
    static File findCaseInsensitiveNoLinks(
            @NonNull File dir, @NonNull String relPath, @NonNull String linkError) throws Exception {
        PackageIo.containedNoLinks(dir, relPath, linkError);
        String[] parts = relPath.split("/");
        File current = dir;
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty() || ".".equals(parts[i]) || "..".equals(parts[i])) {
                return null;
            }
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
                throw new java.io.IOException(linkError);
            }
            if (i == parts.length - 1) {
                return next.isFile() ? next : null;
            }
            if (!next.isDirectory()) {
                return null;
            }
            current = next;
        }
        return null;
    }

    private static Target resolveWebTarget(File dir) throws Exception {
        File entryFile = resolveWebFile(dir);
        return entryFile != null
                ? new Target(SceneConfig.TYPE_WEB, entryFile, 0L, 0L)
                : null;
    }
}
