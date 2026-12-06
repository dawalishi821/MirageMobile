package cn.mirage.mobilehelper;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import cn.mirage.mobilehelper.sync.SyncManifestBuilder;
import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.mobilehelper.sync.SyncTransferEngine;
import cn.mirage.steam.SteamCore;

/**
 * Validates and atomically ingests complete wallpaper directories ({@code video}, {@code scene},
 * or {@code web}) into {@link WorkshopTasks}'s {@code content/<workshopId>} or
 * {@code local/local-<uuid>/source} layout.
 */
final class WallpaperIngestor {
    static final long STALE_STAGE_MAX_AGE_MS = 24L * 60L * 60L * 1000L;
    private static final Object INGEST_LOCK = new Object();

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

    static void synchronizeRevocationBoundary() {
        synchronized (INGEST_LOCK) {}
    }

    static Result ingestDirectory(
            Context context,
            File stagedDir,
            Request request,
            BooleanSupplier cancelled) throws Exception {
        return ingestDirectory(context, stagedDir, request, () -> true, cancelled);
    }

    static Result ingestDirectory(
            Context context,
            File stagedDir,
            Request request,
            BooleanSupplier authorized,
            BooleanSupplier cancelled) throws Exception {
        return ingestDirectory(context, stagedDir, request, authorized, cancelled, null);
    }

    static Result ingestDirectory(
            Context context,
            File stagedDir,
            Request request,
            BooleanSupplier authorized,
            BooleanSupplier cancelled,
            Consumer<Result> onCommittedUnderLock) throws Exception {
        if (context == null) {
            throw new IllegalArgumentException("Context must not be null");
        }
        checkCommitAllowed(authorized, cancelled);
        File workshopRoot = WorkshopTasks.root(context);
        Request effective = request != null ? request : Request.local("Unknown");
        Consumer<Result> commitHook = result -> {
            if (!result.skipped() && effective.rating() != null && !effective.rating().isEmpty()) {
                WorkshopTasks.rememberRating(context, result.savedId(), effective.rating());
            }
            if (onCommittedUnderLock != null) {
                onCommittedUnderLock.accept(result);
            }
        };
        ConflictPolicy effectivePolicy = effective.conflictPolicy() != null
                ? effective.conflictPolicy() : ConflictPolicy.REPLACE;
        boolean reserveWorkshopId = isWorkshopPlacement(effective)
                && effectivePolicy != ConflictPolicy.KEEP_BOTH;
        final Result result;
        if (reserveWorkshopId) {
            String workshopId = effective.workshopId().trim();
            try {
                WorkshopTasks.reserveExclusive(
                        workshopId,
                        () -> (cancelled != null && cancelled.getAsBoolean())
                                || (authorized != null && !authorized.getAsBoolean()));
            } catch (Exception reserveError) {
                checkCommitAllowed(authorized, cancelled);
                throw reserveError;
            }
            try {
                result = ingestDirectory(workshopRoot, stagedDir, effective, authorized, cancelled, commitHook);
            } finally {
                WorkshopTasks.releaseExclusive(Set.of(workshopId));
            }
        } else {
            result = ingestDirectory(workshopRoot, stagedDir, effective, authorized, cancelled, commitHook);
        }
        return result;
    }

    static Result ingestDirectory(
            File workshopRoot,
            File stagedDir,
            Request request,
            BooleanSupplier cancelled) throws Exception {
        return ingestDirectory(workshopRoot, stagedDir, request, () -> true, cancelled, null);
    }

    static Result ingestDirectory(
            File workshopRoot,
            File stagedDir,
            Request request,
            BooleanSupplier authorized,
            BooleanSupplier cancelled) throws Exception {
        return ingestDirectory(workshopRoot, stagedDir, request, authorized, cancelled, null);
    }

    static Result ingestDirectory(
            File workshopRoot,
            File stagedDir,
            Request request,
            BooleanSupplier authorized,
            BooleanSupplier cancelled,
            Consumer<Result> onCommittedUnderLock) throws Exception {
        if (workshopRoot == null || stagedDir == null) {
            throw new IllegalArgumentException("Workshop root and staged directory must not be null");
        }
        checkCommitAllowed(authorized, cancelled);
        String linkErr = AppLocale.tr("拒绝操作符号链接目录", "Symbolic link directories are not allowed");
        if (!workshopRoot.exists() && !workshopRoot.mkdirs()) {
            throw new IOException(AppLocale.tr("无法创建壁纸存储目录", "Failed to create wallpaper root directory"));
        }
        PackageIo.ensureNoLinks(workshopRoot, linkErr);
        PackageIo.ensureNoLinks(stagedDir, linkErr);
        if (!stagedDir.isDirectory()) {
            throw new IOException(AppLocale.tr("壁纸源目录不存在", "Staged wallpaper directory does not exist"));
        }

        checkCommitAllowed(authorized, cancelled);
        ValidatedWallpaper validated = validateWallpaperTree(stagedDir, authorized, cancelled);
        Request effective = request != null ? request : Request.local("Unknown");
        ConflictPolicy policy = effective.conflictPolicy() != null
                ? effective.conflictPolicy() : ConflictPolicy.REPLACE;

        checkCommitAllowed(authorized, cancelled);
        if (isWorkshopPlacement(effective) && policy != ConflictPolicy.KEEP_BOTH) {
            String workshopId = effective.workshopId().trim();
            return placeWorkshop(
                    workshopRoot, stagedDir, workshopId, policy, validated, linkErr,
                    authorized, cancelled, onCommittedUnderLock);
        }
        return placeLocal(
                workshopRoot, stagedDir, validated, linkErr,
                authorized, cancelled, onCommittedUnderLock);
    }

    static void cleanupAbandonedStages(File stagingRoot, long nowMs) {
        if (stagingRoot == null || !stagingRoot.isDirectory()
                || Files.isSymbolicLink(stagingRoot.toPath())) {
            return;
        }
        File[] children = stagingRoot.listFiles();
        if (children == null) {
            return;
        }
        Set<String> stems = collectStageStems(children);
        for (String stem : stems) {
            String lease = SyncTransferEngine.tryAcquireStagingLease(stagingRoot, stem);
            if (lease == null) {
                continue;
            }
            try {
                File stageEntry = new File(stagingRoot, stem);
                File sidecar = new File(stagingRoot, stem + ".meta.json");
                boolean entrySymlink = Files.isSymbolicLink(stageEntry.toPath());
                boolean sidecarSymlink = Files.isSymbolicLink(sidecar.toPath());
                if (!stageEntry.exists() && !entrySymlink) {
                    if (sidecar.exists() && !sidecarSymlink) {
                        PackageIo.deleteTreeQuietly(sidecar);
                    }
                    continue;
                }
                if (entrySymlink) {
                    continue;
                }
                long latestMod = latestStageActivityMs(stageEntry, sidecarSymlink ? null : sidecar);
                if (latestMod <= 0L || nowMs - latestMod > STALE_STAGE_MAX_AGE_MS) {
                    PackageIo.deleteTreeQuietly(stageEntry);
                    if (sidecar.exists() && !sidecarSymlink) {
                        PackageIo.deleteTreeQuietly(sidecar);
                    }
                }
            } finally {
                SyncTransferEngine.releaseStagingLease(lease);
            }
        }
    }

    static boolean clearInactiveStages(File stagingRoot) {
        if (stagingRoot == null || !stagingRoot.isDirectory()
                || Files.isSymbolicLink(stagingRoot.toPath())) {
            return true;
        }
        File[] children = stagingRoot.listFiles();
        if (children == null) {
            return !stagingRoot.exists();
        }
        boolean cleared = true;
        Set<String> stems = collectStageStems(children);
        for (String stem : stems) {
            String lease = SyncTransferEngine.tryAcquireStagingLease(stagingRoot, stem);
            if (lease == null) {
                continue;
            }
            try {
                File stageEntry = new File(stagingRoot, stem);
                File sidecar = new File(stagingRoot, stem + ".meta.json");
                try {
                    if (stageEntry.exists() || Files.isSymbolicLink(stageEntry.toPath())) {
                        PackageIo.deleteTree(stageEntry);
                    }
                } catch (Exception ignored) {
                    cleared = false;
                }
                try {
                    if (sidecar.exists() || Files.isSymbolicLink(sidecar.toPath())) {
                        PackageIo.deleteTree(sidecar);
                    }
                } catch (Exception ignored) {
                    cleared = false;
                }
            } finally {
                SyncTransferEngine.releaseStagingLease(lease);
            }
        }
        SyncTransferEngine.deleteStagingRootIfEmptyAndIdle(stagingRoot);
        return cleared;
    }

    private static Set<String> collectStageStems(File[] children) {
        Set<String> stems = new LinkedHashSet<>();
        for (File child : children) {
            String name = child.getName();
            if (name.endsWith(".meta.json") && name.length() > ".meta.json".length()) {
                stems.add(name.substring(0, name.length() - ".meta.json".length()));
            } else {
                stems.add(name);
            }
        }
        return stems;
    }

    private static long latestStageActivityMs(File stageEntry, File sidecar) {
        long[] latest = {Math.max(0L, stageEntry.lastModified())};
        if (sidecar != null && sidecar.exists() && !Files.isSymbolicLink(sidecar.toPath())) {
            latest[0] = Math.max(latest[0], sidecar.lastModified());
        }
        if (stageEntry.isDirectory() && !Files.isSymbolicLink(stageEntry.toPath())) {
            try {
                Files.walkFileTree(stageEntry.toPath(), new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (Files.isSymbolicLink(dir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (attrs != null && attrs.lastModifiedTime() != null) {
                            latest[0] = Math.max(latest[0], attrs.lastModifiedTime().toMillis());
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (!Files.isSymbolicLink(file) && attrs != null && attrs.lastModifiedTime() != null) {
                            latest[0] = Math.max(latest[0], attrs.lastModifiedTime().toMillis());
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException ignored) {
                try {
                    long mod = Files.getLastModifiedTime(stageEntry.toPath(), LinkOption.NOFOLLOW_LINKS).toMillis();
                    latest[0] = Math.max(latest[0], mod);
                } catch (IOException ignoredAgain) {
                    // Ignored: optional read or probe failed; fallback applies.
                }
            }
        }
        return latest[0];
    }

    private record ValidatedWallpaper(String type, String title) {}

    private static ValidatedWallpaper validateWallpaperTree(
            File stagedDir, BooleanSupplier authorized, BooleanSupplier cancelled)
            throws Exception {
        Path root = stagedDir.toPath();
        Set<String> lowerPaths = new HashSet<>();
        int[] fileCount = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                checkCommitAllowed(authorized, cancelled);
                if (Files.isSymbolicLink(dir)) {
                    throw invalidManifest(AppLocale.tr("壁纸目录包含符号链接", "Wallpaper contains symbolic link directory"));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                checkCommitAllowed(authorized, cancelled);
                if (Files.isSymbolicLink(file) || !attrs.isRegularFile()) {
                    throw invalidManifest(AppLocale.tr(
                            "壁纸包含不支持的文件或符号链接",
                            "Wallpaper contains symbolic links or unsupported files"));
                }
                String rel = root.relativize(file).toString().replace(File.separatorChar, '/');
                if (!SyncProtocol.isSafeRelativePath(rel)
                        || !lowerPaths.add(rel.toLowerCase(Locale.ROOT))) {
                    throw invalidManifest(AppLocale.tr(
                            "壁纸包含不安全或冲突的文件路径",
                            "Wallpaper contains unsafe or conflicting path"));
                }
                if (++fileCount[0] > SyncProtocol.MAX_FILES) {
                    throw invalidManifest(AppLocale.tr("壁纸文件数量超过上限", "Wallpaper exceeds file count limit"));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        checkCommitAllowed(authorized, cancelled);
        if (fileCount[0] == 0) {
            throw invalidManifest(AppLocale.tr("壁纸目录为空", "Wallpaper directory is empty"));
        }
        for (String lower : lowerPaths) {
            int slash = lower.indexOf('/');
            while (slash >= 0) {
                if (lowerPaths.contains(lower.substring(0, slash))) {
                    throw invalidManifest(AppLocale.tr("壁纸文件与目录路径冲突", "Wallpaper file/directory path conflict"));
                }
                slash = lower.indexOf('/', slash + 1);
            }
        }

        File projectFile = PackageIo.containedNoLinks(
                stagedDir, "project.json",
                AppLocale.tr("project.json 路径不安全", "Unsafe project.json path"));
        if (!projectFile.isFile() || projectFile.length() < 1L
                || projectFile.length() > SyncProtocol.MAX_PROJECT_JSON_BYTES) {
            throw invalidManifest(AppLocale.tr("缺少有效的 project.json", "Missing or invalid project.json"));
        }
        final JSONObject project;
        try {
            project = SceneJson.parseObject(Files.readAllBytes(projectFile.toPath()));
        } catch (org.json.JSONException jsonError) {
            throw new SyncTransferEngine.SyncTransferException(
                    SyncProtocol.ERR_INVALID_MANIFEST,
                    AppLocale.tr("project.json 解析失败", "Invalid project.json"),
                    jsonError);
        }
        if (SyncManifestBuilder.hasExternalDependency(project)) {
            throw invalidManifest(AppLocale.tr(
                    "不支持直接导入未物化的依赖/预设壁纸",
                    "Unmaterialized preset or dependent wallpaper cannot be imported directly"));
        }
        String type = project.isNull("type")
                ? ""
                : project.optString("type", "").trim().toLowerCase(Locale.ROOT);
        if (!SyncProtocol.isSupportedWallpaperType(type)) {
            throw invalidManifest(AppLocale.tr("不支持的壁纸类型：", "Unsupported wallpaper type: ") + type);
        }
        String untitled = AppLocale.tr("未命名壁纸", "Untitled Wallpaper");
        String title = project.isNull("title") ? untitled : project.optString("title", untitled).trim();
        if (title.isEmpty()) {
            title = untitled;
        }

        try {
            String normalizedPreview = SyncManifestBuilder.validatePreviewPath(stagedDir, project);
            if (!normalizedPreview.isEmpty()) {
                PackageIo.containedNoLinks(
                        stagedDir,
                        normalizedPreview,
                        AppLocale.tr("project.json 预览路径不安全", "Unsafe project.json preview entry"));
            }
        } catch (IOException previewError) {
            throw new SyncTransferEngine.SyncTransferException(
                    SyncProtocol.ERR_INVALID_MANIFEST,
                    AppLocale.tr("project.json 预览路径无效或不安全", "Invalid or unsafe preview field in project.json"),
                    previewError);
        }

        boolean entryOk = switch (type) {
            case "video" -> {
                String entryRel = MirageSceneEntry.normalizeRelativePath(
                        project.isNull("file") ? null : project.optString("file", ""), "");
                if (entryRel.isEmpty()) {
                    yield false;
                }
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
            throw invalidManifest(AppLocale.tr("壁纸缺少有效入口文件", "Wallpaper is missing a valid entry file"));
        }
        return new ValidatedWallpaper(type, title);
    }

    private static Result placeWorkshop(
            File workshopRoot,
            File stagedDir,
            String workshopId,
            ConflictPolicy policy,
            ValidatedWallpaper validated,
            String linkErr,
            BooleanSupplier authorized,
            BooleanSupplier cancelled,
            Consumer<Result> onCommittedUnderLock) throws IOException {
        synchronized (INGEST_LOCK) {
            checkCommitAllowed(authorized, cancelled);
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
                Result skipped = new Result(workshopId, destination, validated.type(), validated.title(), false, true);
                if (onCommittedUnderLock != null) {
                    onCommittedUnderLock.accept(skipped);
                }
                return skipped;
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
                        if (backup.exists()) {
                            if (destination.exists()) {
                                PackageIo.deleteTreeQuietly(destination);
                            }
                            if (!destination.exists()) {
                                moveDirectory(backup.toPath(), destination.toPath());
                            }
                        }
                    } catch (Exception rollbackError) {
                        moveError.addSuppressed(rollbackError);
                    }
                    throw moveError instanceof IOException io ? io : new IOException(moveError);
                }
                PackageIo.deleteTreeQuietly(backup);
            } else {
                try {
                    moveDirectory(stagedDir.toPath(), destination.toPath());
                } catch (Exception moveError) {
                    if (destination.exists()) {
                        PackageIo.deleteTreeQuietly(destination);
                    }
                    throw moveError instanceof IOException io ? io : new IOException(moveError);
                }
            }

            removeStalePackageIfAny(workshopRoot, workshopId, linkErr);
            Result result = new Result(workshopId, destination, validated.type(), validated.title(), existed, false);
            if (onCommittedUnderLock != null) {
                onCommittedUnderLock.accept(result);
            }
            return result;
        }
    }

    private static Result placeLocal(
            File workshopRoot,
            File stagedDir,
            ValidatedWallpaper validated,
            String linkErr,
            BooleanSupplier authorized,
            BooleanSupplier cancelled,
            Consumer<Result> onCommittedUnderLock) throws IOException {
        synchronized (INGEST_LOCK) {
            checkCommitAllowed(authorized, cancelled);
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
                Result result = new Result(
                        id,
                        new File(finalFolder, WorkshopTasks.LOCAL_SOURCE),
                        validated.type(),
                        validated.title(),
                        false,
                        false);
                if (onCommittedUnderLock != null) {
                    onCommittedUnderLock.accept(result);
                }
                return result;
            } finally {
                if (wrapper.exists()) {
                    PackageIo.deleteTreeQuietly(wrapper);
                }
            }
        }
    }

    private static void removeStalePackageIfAny(File workshopRoot, String workshopId, String linkErr)
            throws IOException {
        File packagesDir = new File(workshopRoot, "packages");
        if (!packagesDir.exists()) {
            return;
        }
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
        if (raw.isEmpty()) {
            return false;
        }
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
            // Ignored: optional read or probe failed; fallback applies.
        }
        try {
            Files.move(source, target);
        } catch (IOException crossDeviceOrOther) {
            boolean copied = false;
            try {
                copyDirectoryTree(source, target);
                copied = true;
            } catch (IOException | RuntimeException copyError) {
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    PackageIo.deleteTreeQuietly(target.toFile());
                }
                throw copyError;
            }
            if (copied) {
                PackageIo.deleteTreeQuietly(source.toFile());
            }
        }
    }

    private static void copyDirectoryTree(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                if (Files.isSymbolicLink(dir)) {
                    throw new IOException(AppLocale.tr("拒绝操作符号链接目录", "Symbolic link directories are not allowed"));
                }
                Path rel = source.relativize(dir);
                Path destDir = target.resolve(rel);
                Files.createDirectories(destDir);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                if (Files.isSymbolicLink(file) || !attrs.isRegularFile()) {
                    throw new IOException(AppLocale.tr(
                            "壁纸包含不支持的文件或符号链接",
                            "Wallpaper contains symbolic links or unsupported files"));
                }
                Path rel = source.relativize(file);
                Files.copy(
                        file,
                        target.resolve(rel),
                        StandardCopyOption.REPLACE_EXISTING,
                        LinkOption.NOFOLLOW_LINKS);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static SyncTransferEngine.SyncTransferException invalidManifest(String message) {
        return new SyncTransferEngine.SyncTransferException(SyncProtocol.ERR_INVALID_MANIFEST, message);
    }

    private static void checkCommitAllowed(BooleanSupplier authorized, BooleanSupplier cancelled)
            throws IOException {
        if (authorized != null && !authorized.getAsBoolean()) {
            throw new SyncTransferEngine.SyncTransferException(
                    SyncProtocol.ERR_AUTH_FAILED,
                    AppLocale.tr("该设备已从信任列表中移除", "Peer trust revoked"));
        }
        if ((cancelled != null && cancelled.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
            throw new SyncTransferEngine.SyncTransferException(
                    SyncProtocol.ERR_CANCELLED,
                    AppLocale.tr("已取消壁纸导入", "Wallpaper ingest cancelled"));
        }
    }
}
