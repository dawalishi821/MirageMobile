package cn.mirage.mobilehelper;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;

import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.steam.SteamCore;

/**
 * Validates and atomically ingests complete wallpaper directories ({@code video}, {@code scene},
 * or {@code web}) into {@link WorkshopTasks}'s {@code content/<workshopId>} or
 * {@code local/local-<uuid>/source} layout.
 */
final class WallpaperIngestor {
    static final long STALE_STAGE_MAX_AGE_MS = 24L * 60L * 60L * 1000L;
    private static final Object WORKSHOP_INGEST_LOCK = new Object();

    enum ConflictPolicy {
        REPLACE,
        KEEP_BOTH,
        SKIP_IF_EXISTS
    }

    record Request(
            String workshopId,
            String sourceKind,
            String rating,
            ConflictPolicy conflictPolicy) {

        static Request local(String rating) {
            return new Request("", SyncProtocol.SOURCE_LOCAL, rating, ConflictPolicy.KEEP_BOTH);
        }

        static Request workshop(String workshopId, String rating, ConflictPolicy conflictPolicy) {
            return new Request(workshopId, SyncProtocol.SOURCE_WORKSHOP, rating, conflictPolicy);
        }
    }

    record Result(
            String savedId,
            File sourceDirectory,
            String type,
            String title,
            boolean replaced,
            boolean skipped) {}

    private WallpaperIngestor() {}

    static Result ingestDirectory(
            Context context,
            File stagedDir,
            Request request,
            BooleanSupplier cancelled) throws Exception {
        if (context == null) {
            throw new IllegalArgumentException("Context must not be null");
        }
        File workshopRoot = WorkshopTasks.root(context);
        Request effective = request != null ? request : Request.local("Unknown");
        boolean reserveWorkshopId = isWorkshopPlacement(effective);
        final Result result;
        if (reserveWorkshopId) {
            String workshopId = effective.workshopId().trim();
            WorkshopTasks.reserveExclusive(workshopId, cancelled);
            try {
                result = ingestDirectory(workshopRoot, stagedDir, effective, cancelled);
            } finally {
                WorkshopTasks.releaseExclusive(Set.of(workshopId));
            }
        } else {
            result = ingestDirectory(workshopRoot, stagedDir, effective, cancelled);
        }
        if (!result.skipped() && effective.rating() != null && !effective.rating().isEmpty()) {
            WorkshopTasks.rememberRating(context, result.savedId(), effective.rating());
        }
        return result;
    }

    static Result ingestDirectory(
            File workshopRoot,
            File stagedDir,
            Request request,
            BooleanSupplier cancelled) throws Exception {
        if (workshopRoot == null || stagedDir == null) {
            throw new IllegalArgumentException("Workshop root and staged directory must not be null");
        }
        String linkErr = AppLocale.tr("拒绝操作符号链接目录", "Symbolic link directories are not allowed");
        if (!workshopRoot.exists() && !workshopRoot.mkdirs()) {
            throw new IOException(AppLocale.tr("无法创建壁纸存储目录", "Failed to create wallpaper root directory"));
        }
        PackageIo.ensureNoLinks(workshopRoot, linkErr);
        PackageIo.ensureNoLinks(stagedDir, linkErr);
        if (!stagedDir.isDirectory()) {
            throw new IOException(AppLocale.tr("壁纸源目录不存在", "Staged wallpaper directory does not exist"));
        }

        checkCancelled(cancelled);
        ValidatedWallpaper validated = validateWallpaperTree(stagedDir, cancelled);
        Request effective = request != null ? request : Request.local("Unknown");
        ConflictPolicy policy = effective.conflictPolicy() != null
                ? effective.conflictPolicy() : ConflictPolicy.REPLACE;

        checkCancelled(cancelled);
        if (isWorkshopPlacement(effective) && policy != ConflictPolicy.KEEP_BOTH) {
            String workshopId = effective.workshopId().trim();
            return placeWorkshop(workshopRoot, stagedDir, workshopId, policy, validated, linkErr);
        }
        return placeLocal(workshopRoot, stagedDir, validated, linkErr);
    }

    static void cleanupAbandonedStages(File stagingRoot, long nowMs) {
        if (stagingRoot == null || !stagingRoot.isDirectory()
                || Files.isSymbolicLink(stagingRoot.toPath())) {
            return;
        }
        File[] children = stagingRoot.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (Files.isSymbolicLink(child.toPath())) continue;
            long mod = child.lastModified();
            if (mod <= 0L || nowMs - mod > STALE_STAGE_MAX_AGE_MS) {
                PackageIo.deleteTreeQuietly(child);
            }
        }
    }

    private record ValidatedWallpaper(String type, String title) {}

    private static ValidatedWallpaper validateWallpaperTree(File stagedDir, BooleanSupplier cancelled)
            throws Exception {
        Path root = stagedDir.toPath();
        Set<String> lowerPaths = new HashSet<>();
        int[] fileCount = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                checkCancelled(cancelled);
                if (Files.isSymbolicLink(dir)) {
                    throw new IOException(AppLocale.tr("壁纸目录包含符号链接", "Wallpaper contains symbolic link directory"));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                checkCancelled(cancelled);
                if (Files.isSymbolicLink(file) || !attrs.isRegularFile()) {
                    throw new IOException(AppLocale.tr(
                            "壁纸包含不支持的文件或符号链接",
                            "Wallpaper contains symbolic links or unsupported files"));
                }
                String rel = root.relativize(file).toString().replace(File.separatorChar, '/');
                if (!SyncProtocol.isSafeRelativePath(rel)
                        || !lowerPaths.add(rel.toLowerCase(Locale.ROOT))) {
                    throw new IOException(AppLocale.tr(
                            "壁纸包含不安全或冲突的文件路径",
                            "Wallpaper contains unsafe or conflicting path"));
                }
                if (++fileCount[0] > SyncProtocol.MAX_FILES) {
                    throw new IOException(AppLocale.tr("壁纸文件数量超过上限", "Wallpaper exceeds file count limit"));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        if (fileCount[0] == 0) {
            throw new IOException(AppLocale.tr("壁纸目录为空", "Wallpaper directory is empty"));
        }
        for (String lower : lowerPaths) {
            int slash = lower.indexOf('/');
            while (slash >= 0) {
                if (lowerPaths.contains(lower.substring(0, slash))) {
                    throw new IOException(AppLocale.tr("壁纸文件与目录路径冲突", "Wallpaper file/directory path conflict"));
                }
                slash = lower.indexOf('/', slash + 1);
            }
        }

        File projectFile = PackageIo.containedNoLinks(
                stagedDir, "project.json",
                AppLocale.tr("project.json 路径不安全", "Unsafe project.json path"));
        if (!projectFile.isFile() || projectFile.length() < 1L
                || projectFile.length() > SyncProtocol.MAX_PROJECT_JSON_BYTES) {
            throw new IOException(AppLocale.tr("缺少有效的 project.json", "Missing or invalid project.json"));
        }
        JSONObject project = SceneJson.parseObject(Files.readAllBytes(projectFile.toPath()));
        String type = project.isNull("type")
                ? ""
                : project.optString("type", "").trim().toLowerCase(Locale.ROOT);
        if (!SyncProtocol.isSupportedWallpaperType(type)) {
            throw new IOException(AppLocale.tr("不支持的壁纸类型：", "Unsupported wallpaper type: ") + type);
        }
        String untitled = AppLocale.tr("未命名壁纸", "Untitled Wallpaper");
        String title = project.isNull("title") ? untitled : project.optString("title", untitled).trim();
        if (title.isEmpty()) title = untitled;

        boolean entryOk = switch (type) {
            case "video" -> {
                String entryRel = MirageSceneEntry.normalizeRelativePath(
                        project.isNull("file") ? null : project.optString("file", ""), "");
                if (entryRel.isEmpty()) yield false;
                String err = AppLocale.tr("视频入口文件路径不安全", "Unsafe video entry path");
                File exact = PackageIo.containedNoLinks(stagedDir, entryRel, err);
                yield exact.isFile()
                        || MirageSceneEntry.findCaseInsensitiveNoLinks(stagedDir, entryRel, err) != null;
            }
            case "scene" -> MirageSceneEntry.resolveSceneFile(stagedDir) != null;
            case "web" -> MirageSceneEntry.resolveWebFile(stagedDir) != null;
            default -> false;
        };
        if (!entryOk) {
            throw new IOException(AppLocale.tr("壁纸缺少有效入口文件", "Wallpaper is missing a valid entry file"));
        }
        return new ValidatedWallpaper(type, title);
    }

    private static Result placeWorkshop(
            File workshopRoot,
            File stagedDir,
            String workshopId,
            ConflictPolicy policy,
            ValidatedWallpaper validated,
            String linkErr) throws IOException {
        synchronized (WORKSHOP_INGEST_LOCK) {
            SteamCore.parseId(workshopId);
            File contentDir = new File(workshopRoot, "content");
            if (!contentDir.exists() && !contentDir.mkdirs()) {
                throw new IOException(AppLocale.tr("无法创建工坊内容目录", "Failed to create workshop content directory"));
            }
            PackageIo.ensureNoLinks(contentDir, linkErr);
            File destination = new File(contentDir, workshopId);
            PackageIo.ensureNoLinks(destination, linkErr);

            boolean existed = destination.exists();
            if (existed && policy == ConflictPolicy.SKIP_IF_EXISTS) {
                PackageIo.deleteTreeQuietly(stagedDir);
                return new Result(workshopId, destination, validated.type(), validated.title(), false, true);
            }

            if (existed) {
                File backup = new File(
                        contentDir,
                        workshopId + ".previous." + java.util.UUID.randomUUID());
                PackageIo.ensureNoLinks(backup, linkErr);
                if (backup.exists()) {
                    PackageIo.deleteTree(backup);
                }
                moveDirectory(destination.toPath(), backup.toPath());
                try {
                    moveDirectory(stagedDir.toPath(), destination.toPath());
                } catch (Exception moveError) {
                    try {
                        if (!destination.exists() && backup.exists()) {
                            moveDirectory(backup.toPath(), destination.toPath());
                        }
                    } catch (Exception rollbackError) {
                        moveError.addSuppressed(rollbackError);
                    }
                    throw moveError instanceof IOException io ? io : new IOException(moveError);
                }
                PackageIo.deleteTreeQuietly(backup);
            } else {
                moveDirectory(stagedDir.toPath(), destination.toPath());
            }

            removeStalePackageIfAny(workshopRoot, workshopId, linkErr);
            return new Result(workshopId, destination, validated.type(), validated.title(), existed, false);
        }
    }

    private static Result placeLocal(
            File workshopRoot,
            File stagedDir,
            ValidatedWallpaper validated,
            String linkErr) throws IOException {
        File localRoot = WorkshopTasks.localRoot(workshopRoot);
        if (!localRoot.exists() && !localRoot.mkdirs()) {
            throw new IOException(AppLocale.tr("无法创建本地壁纸目录", "Failed to create local wallpaper directory"));
        }
        PackageIo.ensureNoLinks(localRoot, linkErr);

        String id = WorkshopTasks.newLocalId();
        File wrapper = Files.createTempDirectory(localRoot.toPath(), ".ingest-").toFile();
        try {
            File sourceDest = new File(wrapper, WorkshopTasks.LOCAL_SOURCE);
            moveDirectory(stagedDir.toPath(), sourceDest.toPath());
            File finalFolder = new File(localRoot, id);
            PackageIo.ensureNoLinks(finalFolder, linkErr);
            moveDirectory(wrapper.toPath(), finalFolder.toPath());
            return new Result(
                    id,
                    new File(finalFolder, WorkshopTasks.LOCAL_SOURCE),
                    validated.type(),
                    validated.title(),
                    false,
                    false);
        } finally {
            if (wrapper.exists()) {
                PackageIo.deleteTreeQuietly(wrapper);
            }
        }
    }

    private static void removeStalePackageIfAny(File workshopRoot, String workshopId, String linkErr)
            throws IOException {
        File packagesDir = new File(workshopRoot, "packages");
        if (!packagesDir.exists()) return;
        PackageIo.ensureNoLinks(packagesDir, linkErr);
        File pkg = new File(packagesDir, workshopId + ".mpkg");
        PackageIo.ensureNoLinks(pkg, linkErr);
        if (pkg.isFile() && !pkg.delete()) {
            throw new IOException(AppLocale.tr("无法清理旧 MPKG 缓存", "Failed to remove stale MPKG cache"));
        }
    }

    private static boolean isWorkshopPlacement(Request request) {
        if (request == null || !SyncProtocol.SOURCE_WORKSHOP.equals(request.sourceKind())) {
            return false;
        }
        String raw = request.workshopId() == null ? "" : request.workshopId().trim();
        if (raw.isEmpty()) return false;
        try {
            SteamCore.parseId(raw);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static void moveDirectory(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            return;
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
        }
        try {
            Files.move(source, target);
        } catch (IOException crossDeviceOrOther) {
            copyDirectoryTree(source, target);
            PackageIo.deleteTree(source.toFile());
        }
    }

    private static void copyDirectoryTree(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                Path rel = source.relativize(dir);
                Path destDir = target.resolve(rel);
                Files.createDirectories(destDir);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                Path rel = source.relativize(file);
                Files.copy(file, target.resolve(rel), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
        if ((cancelled != null && cancelled.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
            throw new IOException(AppLocale.tr("已取消壁纸导入", "Wallpaper ingest cancelled"));
        }
    }
}
