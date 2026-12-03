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
        String entryRel = project.isNull("file")
                ? "scene.json"
                : project.optString("file", "scene.json").trim().replace('\\', '/');
        if (entryRel.isEmpty()) {
            entryRel = "scene.json";
        }
        File resolved = PackageIo.containedNoLinks(
                dir, entryRel, AppLocale.tr("场景入口文件路径不安全或含链接", "Scene entry file path is unsafe or contains links"));
        if (resolved.isFile()) {
            return resolved;
        }
        int dot = entryRel.lastIndexOf('.');
        int slash = Math.max(entryRel.lastIndexOf('/'), entryRel.lastIndexOf('\\'));
        String pkgRel = (dot > slash ? entryRel.substring(0, dot) : entryRel) + ".pkg";
        File pkgFile = PackageIo.containedNoLinks(
                dir, pkgRel, AppLocale.tr("场景包路径不安全或含链接", "Scene package path is unsafe or contains links"));
        return pkgFile.isFile() ? resolved : null;
    }

    private static Target resolveWebTarget(File dir) throws Exception {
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
        String entryRel = project.isNull("file")
                ? "index.html"
                : project.optString("file", "index.html").trim().replace('\\', '/');
        if (entryRel.isEmpty()) {
            entryRel = "index.html";
        }
        File entryFile = PackageIo.containedNoLinks(
                dir, entryRel, AppLocale.tr("网页入口文件路径不安全或含链接", "Web entry file path is unsafe or contains links"));
        return entryFile.isFile()
                ? new Target(SceneConfig.TYPE_WEB, entryFile, 0L, 0L)
                : null;
    }
}
