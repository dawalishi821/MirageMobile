package cn.mirage.steam;

import static cn.mirage.steam.SteamLocale.tr;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import in.dragonbra.javasteam.enums.EDepotFileFlag;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest;
import in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps;
import in.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent;
import in.dragonbra.javasteam.types.ChunkData;
import in.dragonbra.javasteam.types.DepotManifest;
import in.dragonbra.javasteam.types.FileData;
import kotlinx.coroutines.CoroutineScope;
import kotlinx.coroutines.CoroutineScopeKt;
import kotlinx.coroutines.Dispatchers;
import kotlinx.coroutines.SupervisorKt;
import kotlinx.coroutines.future.FutureKt;
import okhttp3.Call;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Port of Mirage's manifest/CDN/chunk workflow. Steam itself enforces content access. */
public final class WorkshopDownload {
    private static final int CHUNK_ATTEMPTS = 4;
    // Allow the network layer to switch nodes before the service's 45s stalled-worker deadline.
    public static final long REQUEST_IDLE_MS = 40_000L;
    private static final long HIGH_PARALLELISM_HEAP_BYTES = 192L * 1024 * 1024;
    private static final long TAIL_INDEX_BYTES = 4L * 1024 * 1024;
    private static final int MAX_TAIL_INDEX_CHUNKS = 8;
    private static final long MAX_DYNAMIC_TAIL_BYTES = 32L * 1024 * 1024;
    private static final long MAX_PROJECT_JSON_BYTES = 1024L * 1024L;
    private static final int VERIFY_BUFFER_BYTES = 128 * 1024;
    private static final long MAX_LEDGER_BYTES = 16L * 1024 * 1024;

    private final SteamCore steam;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile Thread activeThread;
    private volatile Call activeDirectory;
    private volatile CdnRequests activeRequests;

    public WorkshopDownload(SteamCore steam) {
        this.steam = steam;
    }

    public enum Phase {
        CONNECTING,
        READING_MANIFEST,
        DOWNLOADING,
        SWITCHING_CDN,
        VERIFYING
    }

    @FunctionalInterface
    public interface PhaseConsumer {
        void accept(Phase kind, String phase, long completed, long total);
    }

    @FunctionalInterface
    public interface RangeRequester {
        void request(File file, long offset);
    }

    public interface Progress {
        void update(String phase, long completed, long total);

        default void update(Phase kind, String phase, long completed, long total) {
            update(phase, completed, total);
        }

        default void verified(File file, long length, long offset, int bytes) {}

        /** Real work completed outside a UI progress update, including local verification. */
        default void activity() {}

        /** Installed during transfer only. A null requester detaches the previous queue. */
        default void onRangeRequester(RangeRequester requester) {}

        static Progress of(PhaseConsumer consumer) {
            return new Progress() {
                @Override
                public void update(String phase, long completed, long total) {
                    consumer.accept(null, phase, completed, total);
                }

                @Override
                public void update(Phase kind, String phase, long completed, long total) {
                    consumer.accept(kind, phase, completed, total);
                }
            };
        }
    }

    static String readingManifestMessage() {
        return tr("正在读取内容清单…", "Reading content manifest…");
    }

    public static String downloadingMessage() {
        return tr("正在下载…", "Downloading…");
    }

    public static String switchingCdnMessage() {
        return tr("正在切换下载节点…", "Switching download server…");
    }

    static int defaultParallelism() {
        return Runtime.getRuntime().maxMemory() >= HIGH_PARALLELISM_HEAP_BYTES ? 6 : 3;
    }

    public void cancel() {
        cancelled.set(true);
        Call directory = activeDirectory;
        if (directory != null) {
            directory.cancel();
        }
        CdnRequests requests = activeRequests;
        if (requests != null) {
            requests.close();
        }
        Thread t = activeThread;
        if (t != null) {
            t.interrupt();
        }
    }

    private void trackDirectory(Call call) {
        // The Steam client is shared. Cancel only the directory lookup initiated by this download,
        // including cancellation between the initial check and registration of the call.
        activeDirectory = call;
        if (call != null && cancelled.get()) {
            call.cancel();
        }
    }

    public File download(String id, File root, Progress progress) throws Exception {
        activeThread = Thread.currentThread();
        CoroutineScope scope = CoroutineScopeKt.CoroutineScope(
                SupervisorKt.SupervisorJob(null).plus(Dispatchers.getIO()));
        try {
            SteamCore.parseId(id);
            check(cancelled::get);
            progress.update(Phase.CONNECTING, tr("正在连接 Steam…", "Connecting to Steam…"), 0, 0);
            SteamCore.Connection connection = steam.downloadConnection(
                    progress::activity, this::trackDirectory, cancelled::get);
            check(cancelled::get);
            progress.activity();
            SteamContent content = connection.client.getHandler(SteamContent.class);
            SteamApps apps = connection.client.getHandler(SteamApps.class);
            // Directory, PICS access and item details are independent on the existing Steam connection.
            var directory = FutureKt.asCompletableFuture(content.getServersForSteamPipe(null, 30, scope));
            var access = apps.picsGetAccessTokens(SteamCore.APP_ID, null).toFuture();
            long knownManifest = connection.recentManifest(id);
            long manifestId = knownManifest;
            long token;
            try {
                if (manifestId == 0) {
                    manifestId = steam.detailRecord(connection, id).getHcontentFile();
                    progress.activity();
                }
                if (manifestId == 0) {
                    throw new IOException(
                            tr("该作品没有可下载的内容清单", "This item has no downloadable content manifest"));
                }
                token = waitFor(access, cancelled::get).getAppTokens().getOrDefault(SteamCore.APP_ID, 0L);
                progress.activity();
            } finally {
                if (!access.isDone()) {
                    access.cancel(true);
                }
            }
            int depot = workshopDepot(apps, token);
            progress.activity();
            // Both requests require the depot ID. No content is fetched until both are authorized.
            var manifestCode = FutureKt.asCompletableFuture(content.getManifestRequestCode(
                    depot, SteamCore.APP_ID, manifestId, "public", null, scope));
            var key = waitFor(apps.getDepotDecryptionKey(depot, SteamCore.APP_ID).toFuture(), cancelled::get);
            if (key.getResult() != EResult.OK) {
                throw new IOException(
                        tr("Steam 未授权内容访问，请确认账号拥有 Wallpaper Engine：",
                        "Steam denied content access, confirm this account owns Wallpaper Engine: ") + key.getResult());
            }
            byte[] depotKey = key.getDepotKey();
            try {
                progress.activity();
                List<Server> candidates = waitFor(directory, cancelled::get);
                progress.activity();
                try (var preparation = new WorkshopCdnPreparation(candidates,
                        host -> FutureKt.asCompletableFuture(
                                content.getCDNAuthToken(SteamCore.APP_ID, depot, host, scope))
                                // Public Steam CDN hosts may not require a token.
                                .thenApply(auth -> auth.getResult() == EResult.OK ? auth.getToken() : null),
                        cancelled::get, () -> connection.closed)) {
                    preparation.start();
                    long requestCode = waitFor(manifestCode, preparation::cancelled);
                    if (requestCode == 0 && knownManifest != 0) {
                        progress.activity();
                        manifestId = steam.detailRecord(connection, id).getHcontentFile();
                        progress.activity();
                        requestCode = waitFor(FutureKt.asCompletableFuture(content.getManifestRequestCode(
                                depot, SteamCore.APP_ID, manifestId, "public", null, scope)), preparation::cancelled);
                    }
                    if (requestCode == 0) {
                        throw new IOException(
                                tr("Steam 未授权该作品清单", "Steam denied access to this item manifest"));
                    }
                    progress.activity();
                    WorkshopCdn routes = preparation.awaitRoutes();
                    check(cancelled::get);
                    CdnRequests cdn = new CdnRequests(connection.cdn(), progress);
                    activeRequests = cdn;
                    progress.update(Phase.READING_MANIFEST, readingManifestMessage(), 0, 0);
                    DepotManifest manifest;
                    long activeManifestId = manifestId;
                    try {
                        manifest = fetchManifest(
                                cdn, preparation, depot, manifestId, requestCode, depotKey, progress);
                    } catch (Exception error) {
                        check(cancelled::get);
                        if (connection.closed || error instanceof WorkshopCdn.TransportStoppedException
                                || manifestId != knownManifest || knownManifest == 0) {
                            throw error;
                        }
                        long fresh = steam.detailRecord(connection, id).getHcontentFile();
                        if (fresh == 0 || fresh == manifestId) {
                            throw error;
                        }
                        progress.activity();
                        long freshCode = waitFor(FutureKt.asCompletableFuture(content.getManifestRequestCode(
                                depot, SteamCore.APP_ID, fresh, "public", null, scope)), preparation::cancelled);
                        if (freshCode == 0) {
                            throw error;
                        }
                        progress.activity();
                        activeManifestId = fresh;
                        manifest = fetchManifest(
                                cdn, preparation, depot, fresh, freshCode, depotKey, progress);
                    }
                    if (manifest.getDepotID() != depot
                            || manifest.getManifestGID() != activeManifestId
                            || manifest.getFilenamesEncrypted()) {
                        throw new IOException(tr("下载清单校验失败", "Download manifest validation failed"));
                    }
                    progress.activity();
                    File stage = new File(root, ".staging/" + id);
                    File destination = new File(root, "content/" + id);
                    File backup = new File(root, "content/" + id + ".previous");
                    return materialize(stage, destination, backup, root, false, manifest.getFiles(),
                            defaultParallelism(), cancelled::get, progress, routes,
                            (endpoint, chunk, buffer, stopped) -> cdn.chunk(depot, chunk, endpoint.server(),
                                    buffer, depotKey, endpoint.token(),
                                    () -> stopped.getAsBoolean() || preparation.stopped()));
                }
            } finally {
                CdnRequests requests = activeRequests;
                activeRequests = null;
                if (requests != null) {
                    requests.close();
                }
                if (depotKey != null) {
                    Arrays.fill(depotKey, (byte) 0);
                }
            }
        } catch (Exception error) {
            check(cancelled::get);
            throw error;
        } finally {
            activeThread = null;
            CoroutineScopeKt.cancel(scope, null);
        }
    }

    private int workshopDepot(SteamApps apps, long token) throws Exception {
        var infos = waitFor(
                apps.picsGetProductInfo(new PICSRequest(SteamCore.APP_ID, token), null, false).toFuture(),
                cancelled::get);
        int depot = 0;
        for (var info : infos.getResults()) {
            var app = info.getApps().get(SteamCore.APP_ID);
            if (app != null) {
                depot = app.getKeyValues().get("depots").get("workshopdepot").asInteger(0);
            }
        }
        if (depot == 0) {
            throw new IOException(
                    tr("无法读取 Wallpaper Engine 创意工坊 depot", "Unable to read Wallpaper Engine Workshop depot"));
        }
        return depot;
    }

    private DepotManifest fetchManifest(CdnRequests cdn, WorkshopCdnPreparation preparation,
                                        int depotId, long manifest, long code, byte[] key, Progress progress)
            throws Exception {
        return preparation.fetchManifest(
                () -> progress.update(Phase.SWITCHING_CDN, switchingCdnMessage(), 0, 0),
                endpoint -> cdn.manifest(depotId, manifest, code, endpoint.server(), key,
                        endpoint.token(), preparation::stopped));
    }

    @FunctionalInterface
    interface ChunkLoader {
        int load(WorkshopCdn.Endpoint endpoint, ChunkData chunk, byte[] buffer, BooleanSupplier stopped)
                throws Exception;
    }

    static File materialize(File stage, File destination, File backup, File linkRoot, boolean directMode,
                            List<FileData> manifestFiles, int parallelism, BooleanSupplier cancelled,
                            Progress progress, WorkshopCdn routes, ChunkLoader loader) throws Exception {
        try {
            ensureNoLinks(linkRoot, stage, directMode);
            Path stagePath = stage.toPath().toAbsolutePath().normalize();
            if (stagePath.equals(linkRoot.toPath().toAbsolutePath().normalize())) {
                throw failure(directMode, "UNSAFE_PATH", tr("下载暂存目录无效", "Invalid download staging directory"));
            }
            ensureNoLinks(linkRoot, destination, directMode);
            ensureNoLinks(linkRoot, backup, directMode);
            if (manifestFiles.isEmpty() || manifestFiles.size() > 100_000) {
                throw failure(directMode, "EMPTY_MANIFEST", tr("壁纸内容清单无效", "Invalid wallpaper content manifest"));
            }
            List<FileData> files = new ArrayList<>();
            LocalActivity activity = new LocalActivity(progress);
            boolean resuming = stage.isDirectory();
            File stageRoot = resuming ? stage.getCanonicalFile() : null;
            Set<File> conflicts = new HashSet<>();
            List<FileData> oversized = new ArrayList<>();
            long minimumGrowth = 0L;
            Set<String> names = new HashSet<>();
            Set<String> parentDirs = new HashSet<>();
            String actualProjectEntry = null;
            long total = 0;
            int totalChunks = 0;
            for (FileData file : manifestFiles) {
                check(cancelled, directMode);
                if (file.getFlags().contains(EDepotFileFlag.Symlink)
                        || (file.getLinkTarget() != null && !file.getLinkTarget().isEmpty())) {
                    throw failure(
                            directMode, "UNSAFE_PATH",
                            tr("壁纸清单含有不支持的符号链接", "Wallpaper manifest contains an unsupported symlink"));
                }
                if (file.getFlags().contains(EDepotFileFlag.Directory)) {
                    continue;
                }
                String normalizedPath = validateRelativePath(file.getFileName());
                File target = resolveChecked(stage, normalizedPath, directMode);
                String lowerPath = normalizedPath.toLowerCase(Locale.ROOT);
                if (!names.add(lowerPath)) {
                    throw failure(
                            directMode, "UNSAFE_PATH", tr("壁纸清单含有重复路径", "Wallpaper manifest contains duplicate paths"));
                }
                int slash = lowerPath.indexOf('/');
                while (slash > 0) {
                    parentDirs.add(lowerPath.substring(0, slash));
                    slash = lowerPath.indexOf('/', slash + 1);
                }
                if (file.getTotalSize() < 0 || file.getTotalSize() > 100L * 1024 * 1024 * 1024
                        || (file.getFileHash().length != 20
                        && !(file.getTotalSize() == 0 && file.getFileHash().length == 0))) {
                    throw failure(directMode, "INVALID_CONTENT_SIZE", tr("文件长度无效", "Invalid file length"));
                }
                long offset = 0;
                List<ChunkData> chunks = new ArrayList<>(file.getChunks());
                if (chunks.size() > 65_536 || totalChunks > 500_000 - chunks.size()) {
                    throw failure(
                            directMode, "INVALID_CONTENT_SIZE",
                            tr("下载清单块数量超出限制", "Manifest chunk count exceeds limit"));
                }
                totalChunks += chunks.size();
                chunks.sort(Comparator.comparingLong(ChunkData::getOffset));
                for (ChunkData chunk : chunks) {
                    if (chunk.getOffset() != offset || chunk.getUncompressedLength() < 0
                            || chunk.getCompressedLength() < 0
                            || (directMode && chunk.getChunkID().length != 20)
                            || chunkCapacity(chunk) > 16 * 1024 * 1024) {
                        throw failure(
                                directMode, "INVALID_CONTENT_SIZE", tr("下载清单块范围无效", "Invalid manifest chunk range"));
                    }
                    try {
                        offset = Math.addExact(offset, chunk.getUncompressedLength());
                    } catch (ArithmeticException overflow) {
                        throw failure(
                                directMode, "INVALID_CONTENT_SIZE", tr("下载清单文件范围无效", "Invalid manifest file range"));
                    }
                }
                if (offset != file.getTotalSize()) {
                    throw failure(directMode, "INVALID_CONTENT_SIZE", tr("下载清单文件范围无效", "Invalid manifest file range"));
                }
                if ("project.json".equalsIgnoreCase(normalizedPath)
                        && file.getTotalSize() > 0 && file.getTotalSize() <= MAX_PROJECT_JSON_BYTES) {
                    actualProjectEntry = normalizedPath;
                }
                try {
                    total = Math.addExact(total, file.getTotalSize());
                } catch (ArithmeticException overflow) {
                    throw failure(directMode, "INVALID_CONTENT_SIZE", tr("文件长度无效", "Invalid file length"));
                }
                long staged = resuming ? stagedLength(stageRoot, target, conflicts) : 0L;
                if (staged > file.getTotalSize()) {
                    oversized.add(file);
                } else {
                    minimumGrowth += file.getTotalSize() - staged;
                }
                files.add(file);
                activity.tick();
            }
            for (String filePath : names) {
                if (parentDirs.contains(filePath)) {
                    throw failure(
                            directMode, "UNSAFE_PATH",
                            tr("壁纸清单存在文件与目录路径冲突", "Wallpaper manifest has a file/directory path conflict"));
                }
            }
            if (files.isEmpty()) {
                throw failure(directMode, "EMPTY_MANIFEST", tr("壁纸内容清单为空", "Wallpaper content manifest is empty"));
            }
            // Reject unusable manifests before touching either the previous install or resumable files.
            if (actualProjectEntry == null) {
                throw invalidProject(directMode);
            }
            if (!destination.exists() && backup.isDirectory()) {
                moveDirectory(backup.toPath(), destination.toPath());
            }
            if (!linkRoot.isDirectory() && !linkRoot.mkdirs()) {
                throw failure(
                        directMode, "DIRECT_DOWNLOAD_FAILED", tr("无法创建下载目录", "Unable to create download directory"));
            }
            if (!stage.isDirectory() && !stage.mkdirs()) {
                throw failure(
                        directMode, "DIRECT_DOWNLOAD_FAILED", tr("无法创建下载目录", "Unable to create download directory"));
            }

            // A changed manifest can swap a file and a directory. Only remove staging paths
            // that block the new layout, after checking the entire manifest for conflicts.
            for (File conflict : conflicts) {
                check(cancelled, directMode);
                ensureNoLinks(stageRoot, conflict, directMode);
                if (conflict.isDirectory()) {
                    prune(stageRoot, conflict, Set.of(), directMode, cancelled, activity);
                }
                check(cancelled, directMode);
                Files.deleteIfExists(conflict.toPath());
                activity.tick();
            }

            // Both the ledger and its pending replacement must be outside the manifest tree.
            File ledgerFile = stagePath.resolveSibling(stagePath.getFileName() + ".chunks").toFile();
            ensureNoLinks(linkRoot, ledgerFile, directMode);
            File pendingLedger = new File(ledgerFile.getParentFile(), ledgerFile.getName() + ".tmp");
            ensureNoLinks(linkRoot, pendingLedger, directMode);

            // Trim obsolete staging tails only after validating the whole manifest. Sparse tails
            // may free no blocks, so measure actual free space before any copies or downloads.
            for (FileData file : oversized) {
                check(cancelled, directMode);
                File target = resolveChecked(stage, file.getFileName(), directMode);
                try (FileChannel channel = FileChannel.open(
                        target.toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    channel.truncate(file.getTotalSize());
                }
                activity.tick();
            }
            checkSpace(stage, minimumGrowth, directMode);
            Map<String, Set<Long>> recordedChunks = resuming && ledgerFile.isFile() && !pendingLedger.exists()
                    ? readChunkLedger(ledgerFile, names, totalChunks, cancelled, directMode, activity) : null;

            ArrayDeque<Work> queue = new ArrayDeque<>();
            long reused;
            byte[] verifyBuffer = new byte[VERIFY_BUFFER_BYTES];
            files.sort(Comparator.comparingInt(file -> filePriority(file.getFileName())));
            // Never overwrite the last complete ledger during a scan. A leftover temporary
            // file signals an interrupted rebuild, so the next attempt rechecks staged data.
            try (BufferedWriter rebuilt = Files.newBufferedWriter(pendingLedger.toPath(), StandardCharsets.UTF_8)) {
                reused = reuseChunks(stage, destination, files, recordedChunks, queue, rebuilt,
                        verifyBuffer, cancelled, directMode, progress, activity);
            }
            check(cancelled, directMode);
            moveDirectory(pendingLedger.toPath(), ledgerFile.toPath());
            checkSpace(stage, total - reused, directMode);
            progress.update(Phase.DOWNLOADING, downloadingMessage(), reused, total);
            if (!queue.isEmpty()) {
                var transfer = new ChunkTransfer(directMode, cancelled, progress, routes, loader,
                        new AtomicLong(reused), total);
                transfer.run(queue, parallelism, ledgerFile);
            }
            check(cancelled, directMode);
            routes.checkAuthorization();
            progress.update(Phase.VERIFYING, tr("正在校验完整文件…", "Verifying downloaded files…"), total, total);
            Path stageCanon = stage.getCanonicalFile().toPath();
            Set<String> verifiedNames = new HashSet<>();
            for (FileData file : files) {
                check(cancelled, directMode);
                File staged = resolveChecked(stage, file.getFileName(), directMode);
                if (!validFile(staged, file, cancelled, directMode, verifyBuffer, activity)) {
                    Files.deleteIfExists(staged.toPath());
                    throw failure(
                            directMode, "VALIDATION_FAILED",
                            tr("完整文件校验失败，请重新下载：", "File verification failed, please re-download: ")
                            + file.getFileName());
                }
                // A resumed file may keep an older spelling on a case-insensitive volume.
                verifiedNames.add(stageCanon.relativize(staged.toPath()).toString().replace('\\', '/'));
                activity.tick();
            }
            File project = resolveChecked(stage, actualProjectEntry, directMode);
            if (!project.isFile() || project.length() > MAX_PROJECT_JSON_BYTES || !isValidProjectJson(project)) {
                throw invalidProject(directMode);
            }
            if (!"project.json".equals(project.getName())) {
                Path canonicalPath = stageCanon.resolve("project.json");
                Path tmpRename = stageCanon.resolve(".project.json." + UUID.randomUUID() + ".tmp");
                // Two-step rename ensures directory entry case changes on case-insensitive filesystems too.
                moveDirectory(project.toPath(), tmpRename);
                moveDirectory(tmpRename, canonicalPath);
                verifiedNames.remove(project.getName());
                verifiedNames.add("project.json");
            }
            int retained = prune(stage, stage, verifiedNames, directMode, cancelled, activity);
            if (retained != files.size()) {
                throw failure(directMode, "VALIDATION_FAILED",
                        tr("清理后下载文件不完整，请重新下载", "Downloaded files are incomplete after cleanup"));
            }
            // A late authorization can fail even if every chunk came from disk. Check before
            // moving the previous installation, never in the middle of the directory swap.
            routes.finishAuthorization();
            install(stage, destination, backup, ledgerFile, directMode, cancelled, activity);
            return destination;
        } catch (Exception error) {
            check(cancelled, directMode);
            throw translateFailure(error, cancelled, directMode);
        }
    }

    private static IOException invalidProject(boolean directMode) {
        return failure(directMode, "PROJECT_JSON_MISSING",
                tr("下载作品缺少有效的 project.json", "Downloaded item is missing a valid project.json"));
    }

    private static long stagedLength(File root, File target, Set<File> conflicts) {
        if (target.isFile()) {
            return target.length();
        }
        if (target.isDirectory()) {
            conflicts.add(target);
        } else {
            for (File dir = target.getParentFile(); dir != null && !dir.equals(root) && !dir.isDirectory();
                 dir = dir.getParentFile()) {
                if (dir.isFile()) {
                    conflicts.add(dir);
                    break;
                }
            }
        }
        return 0L;
    }

    private static void install(File stage, File destination, File backup, File ledger, boolean directMode,
                                BooleanSupplier cancelled, LocalActivity activity) throws IOException {
        check(cancelled, directMode);
        destination.getParentFile().mkdirs();
        deleteTree(backup, cancelled, directMode, activity);
        check(cancelled, directMode);
        if (destination.exists()) {
            moveDirectory(destination.toPath(), backup.toPath());
        }
        try {
            check(cancelled, directMode);
            moveDirectory(stage.toPath(), destination.toPath());
        } catch (IOException | RuntimeException error) {
            if (!destination.exists() && backup.exists()) {
                moveDirectory(backup.toPath(), destination.toPath());
            }
            throw error;
        }
        // The new directory is now installed. Neither a late pause nor a cleanup failure
        // can roll back the swap. A subsequent download can replace either leftover.
        try {
            Files.deleteIfExists(ledger.toPath());
        } catch (IOException | SecurityException ignored) {
            // A ledger without its staging directory is ignored on the next attempt.
        }
        try {
            deleteTree(backup, cancelled, directMode, activity);
        } catch (IOException | SecurityException ignored) {
            // Keep any remaining backup for the next installation's cleanup.
        }
    }

    /** Own the workers, progress listener and ledger for the network part of one download. */
    private record ChunkTransfer(boolean directMode, BooleanSupplier cancelled, Progress progress,
                                 WorkshopCdn routes, ChunkLoader loader, AtomicLong complete, long total) {
        void run(ArrayDeque<Work> queue, int parallelism, File ledgerFile) throws Exception {
            int largest = 0;
            for (Work item : queue) {
                largest = Math.max(largest, chunkCapacity(item.chunk));
            }
            Runtime runtime = Runtime.getRuntime();
            DownloadWindow window = new DownloadWindow(Math.min(parallelism, queue.size()),
                    largest, runtime.maxMemory(), heapHeadroom(runtime), System.nanoTime());
            ChunkQueue pending = new ChunkQueue(queue, window);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicInteger workerSeq = new AtomicInteger();
            List<Future<?>> workers = new ArrayList<>();
            try (BufferedWriter ledger = Files.newBufferedWriter(
                    ledgerFile.toPath(), StandardCharsets.UTF_8, StandardOpenOption.APPEND)) {
                ExecutorService pool = Executors.newFixedThreadPool(window.maximum(), task -> {
                    Thread thread = new Thread(task, "mirage-workshop-dl-" + workerSeq.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
                try {
                    BooleanSupplier stopped = () -> cancelled.getAsBoolean() || failure.get() != null
                            || pool.isShutdown();
                    progress.onRangeRequester(pending::request);
                    for (int worker = 0; worker < window.maximum(); worker++) {
                        int index = worker;
                        workers.add(pool.submit(() -> {
                            try {
                                transfer(index, pending, stopped, ledger);
                            } catch (Throwable error) {
                                failure.compareAndSet(null, error);
                                pending.wakeWorkers();
                            }
                        }));
                    }
                    for (Future<?> worker : workers) {
                        worker.get();
                    }
                    check(cancelled, directMode);
                    Throwable error = failure.get();
                    if (error instanceof Error fatal) {
                        throw fatal;
                    }
                    if (error instanceof Exception exception) {
                        throw exception;
                    }
                    if (error != null) {
                        throw new IOException(error);
                    }
                } finally {
                    stopWorkers(pool);
                    progress.onRangeRequester(null);
                }
            }
        }

        private void transfer(int worker, ChunkQueue pending, BooleanSupplier stopped, BufferedWriter ledger)
                throws Exception {
            ChunkBuffer spare = new ChunkBuffer();
            File lastFile = null;
            FileChannel channel = null;
            try {
                Work item;
                while ((item = pending.take(worker, stopped)) != null) {
                    byte[] buffer = fetch(item, pending.window, stopped, spare);
                    check(stopped, directMode);
                    if (!item.file.equals(lastFile)) {
                        if (channel != null) {
                            channel.close();
                        }
                        channel = FileChannel.open(item.file.toPath(), StandardOpenOption.WRITE);
                        lastFile = item.file;
                    }
                    int count = item.chunk.getUncompressedLength();
                    long offset = item.chunk.getOffset();
                    ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, count);
                    while (bytes.hasRemaining()) {
                        check(stopped, directMode);
                        int written = channel.write(bytes, offset + bytes.position());
                        if (written <= 0) {
                            throw new IOException(tr("写入壁纸文件失败", "Failed to write wallpaper file"));
                        }
                    }
                    synchronized (ledger) {
                        recordChunk(ledger, item.lowerPath, offset);
                        ledger.flush();
                    }
                    if (item.mp4 && offset == 0 && count > 0) {
                        long tailStart = findTrailingMp4IndexOffset(buffer, count, item.length);
                        if (tailStart > 0L) {
                            promoteQueuedRange(pending.queue, item.file, tailStart);
                        }
                    }
                    progress.verified(item.file, item.length, offset, count);
                    progress.update(Phase.DOWNLOADING, downloadingMessage(), complete.addAndGet(count), total);
                    if (pending.window.completed(count, System.nanoTime(), heapHeadroom(Runtime.getRuntime()))) {
                        pending.wakeWorkers();
                    }
                    if (worker < pending.window.limit()) {
                        spare.recycle(buffer);
                    }
                }
            } finally {
                if (channel != null) {
                    channel.close();
                }
            }
        }

        private byte[] fetch(Work item, DownloadWindow window, BooleanSupplier stopped, ChunkBuffer spare)
                throws Exception {
            return routes.fetchChunk(CHUNK_ATTEMPTS, stopped,
                    () -> progress.update(Phase.SWITCHING_CDN, switchingCdnMessage(), complete.get(), total),
                    endpoint -> {
                        try {
                            return loadChunk(endpoint, item.chunk, loader, stopped, directMode, spare);
                        } catch (Exception error) {
                            window.backOff(System.nanoTime());
                            throw error;
                        }
                    }, item.chunk.getCompressedLength(), window.limit());
        }
    }

    private static void recordChunk(BufferedWriter ledger, String lowerPath, long offset) throws IOException {
        ledger.write(lowerPath);
        ledger.write('\t');
        ledger.write(Long.toString(offset));
        ledger.write('\n');
    }

    private static void stopWorkers(ExecutorService pool) {
        pool.shutdownNow();
        // Let in-flight writes settle before closing the ledger, even during cancellation.
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (deadline - System.nanoTime() > 0) {
            try {
                if (pool.awaitTermination(1, TimeUnit.SECONDS)) {
                    break;
                }
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void moveDirectory(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Only called by the thread that scans local files. No timer runs while I/O is blocked. */
    private static final class LocalActivity {
        private final Progress progress;
        private long last = System.nanoTime() - TimeUnit.SECONDS.toNanos(1);

        LocalActivity(Progress progress) {
            this.progress = progress;
        }

        void tick() {
            long now = System.nanoTime();
            if (now - last >= TimeUnit.SECONDS.toNanos(1)) {
                last = now;
                progress.activity();
            }
        }
    }

    private static void checkSpace(File stage, long required, boolean directMode) throws IOException {
        if (stage.getUsableSpace() - 16L * 1024 * 1024 < required) {
            throw failure(directMode, "INSUFFICIENT_SPACE", tr("手机剩余存储空间不足", "Not enough free storage space"));
        }
    }

    /** Null means that a full recheck is needed. An empty, valid ledger means no recorded chunks. */
    private static Map<String, Set<Long>> readChunkLedger(File ledgerFile, Set<String> names, int totalChunks,
            BooleanSupplier cancelled, boolean directMode, LocalActivity activity) throws IOException {
        if (ledgerFile.length() > MAX_LEDGER_BYTES) {
            return null;
        }
        Map<String, Set<Long>> map = new HashMap<>();
        try (var reader = Files.newBufferedReader(ledgerFile.toPath(), StandardCharsets.UTF_8)) {
            // Bound the line as well as the whole file. A corrupt ledger may have no newlines.
            char[] block = new char[8192];
            StringBuilder line = new StringBuilder();
            int entries = 0;
            long chars = 0;
            int count;
            while ((count = reader.read(block)) != -1) {
                check(cancelled, directMode);
                chars += count;
                if (chars > MAX_LEDGER_BYTES) {
                    return null;
                }
                activity.tick();
                for (int i = 0; i < count; i++) {
                    if (block[i] != '\n') {
                        if (line.length() >= 4096) {
                            return null;
                        }
                        line.append(block[i]);
                        continue;
                    }
                    int tab = line.lastIndexOf("\t");
                    if (++entries > totalChunks || tab <= 0 || tab == line.length() - 1) {
                        return null;
                    }
                    String name = line.substring(0, tab);
                    long offset = Long.parseLong(line.substring(tab + 1));
                    if (offset < 0) {
                        return null;
                    }
                    if (names.contains(name)) {
                        map.computeIfAbsent(name, ignored -> new HashSet<>(1)).add(offset);
                    }
                    line.setLength(0);
                }
            }
            return line.length() == 0 ? map : null;
        } catch (IOException | NumberFormatException invalid) {
            check(cancelled, directMode);
            return null;
        }
    }

    private static long reuseChunks(File stage, File destination, List<FileData> files,
            Map<String, Set<Long>> recordedChunks, ArrayDeque<Work> queue, BufferedWriter rebuilt,
            byte[] verifyBuffer, BooleanSupplier cancelled, boolean directMode, Progress progress,
            LocalActivity activity) throws Exception {
        boolean hasDestination = destination.isDirectory();
        byte[] copyBuffer = verifyBuffer;
        long complete = 0;
        for (FileData file : files) {
            check(cancelled, directMode);
            String normName = validateRelativePath(file.getFileName());
            String lowerName = normName.toLowerCase(Locale.ROOT);
            File target = resolveChecked(stage, normName, directMode);
            if (!target.getParentFile().isDirectory() && !target.getParentFile().mkdirs()) {
                throw failure(directMode, "DIRECT_DOWNLOAD_FAILED",
                        tr("无法创建壁纸子目录", "Unable to create wallpaper subdirectory"));
            }
            File existing = hasDestination ? resolveChecked(destination, normName, directMode) : null;
            boolean reuseOld = existing != null && existing.isFile() && existing.length() == file.getTotalSize();
            boolean mp4 = isMp4Container(normName);
            long dynamicTailStart = -1L;
            Set<Long> recorded = recordedChunks == null ? null : recordedChunks.remove(lowerName);
            RandomAccessFile old = null;
            try (RandomAccessFile handle = new RandomAccessFile(target, "rw")) {
                long reusableBytes = Math.min(handle.length(), file.getTotalSize());
                handle.setLength(file.getTotalSize());
                activity.tick();
                for (ChunkData chunk : orderChunksForDownload(normName, file.getChunks())) {
                    check(cancelled, directMode);
                    long offset = chunk.getOffset();
                    int size = chunk.getUncompressedLength();
                    // Without a ledger, a sparse hole could pass a zero Adler checksum.
                    boolean allowVerify = recordedChunks == null ? directMode || chunk.getChecksum() != 0
                            : recorded != null && recorded.contains(offset);
                    boolean valid = allowVerify && offset + size <= reusableBytes
                            && validChunk(handle, chunk, verifyBuffer, cancelled, directMode, activity);
                    if (!valid && reuseOld) {
                        // A previous install is an optional source. Only open it for a missing
                        // range. Path validation and all writes to the staging file remain fatal.
                        try {
                            if (old == null) {
                                old = new RandomAccessFile(existing, "r");
                            }
                            if (copyBuffer.length < size) {
                                copyBuffer = new byte[Integer.highestOneBit(size - 1) << 1];
                            }
                            valid = validChunk(old, chunk, copyBuffer, cancelled, directMode, activity);
                        } catch (IOException | SecurityException unavailable) {
                            check(cancelled, directMode);
                            reuseOld = false;
                        }
                        if (valid) {
                            handle.seek(offset);
                            for (int pos = 0; pos < size; pos += VERIFY_BUFFER_BYTES) {
                                check(cancelled, directMode);
                                handle.write(copyBuffer, pos, Math.min(VERIFY_BUFFER_BYTES, size - pos));
                                activity.tick();
                            }
                        }
                    }
                    if (!valid) {
                        queue.addLast(new Work(target, lowerName, chunk, file.getTotalSize(), mp4));
                        continue;
                    }
                    complete += size;
                    recordChunk(rebuilt, lowerName, offset);
                    progress.verified(target, file.getTotalSize(), offset, size);
                    if (mp4 && offset == 0 && dynamicTailStart < 0 && size > 0) {
                        int headLen = Math.min(4096, size);
                        handle.seek(0L);
                        handle.readFully(verifyBuffer, 0, headLen);
                        dynamicTailStart = findTrailingMp4IndexOffset(verifyBuffer, headLen, file.getTotalSize());
                    }
                }
            } finally {
                if (old != null) {
                    try {
                        old.close();
                    } catch (IOException ignored) {
                        // Closing the read-only source cannot invalidate a verified copy.
                    }
                }
            }
            if (dynamicTailStart > 0L) {
                promoteQueuedRange(queue, target, dynamicTailStart);
            }
        }
        return complete;
    }

    private static Exception translateFailure(Exception error, BooleanSupplier cancelled, boolean directMode) {
        if (!directMode) {
            return error;
        }
        if (error instanceof DirectActivation.Failure) {
            return error;
        }
        if (error instanceof IOException io && io.getCause() instanceof DirectActivation.Failure cause) {
            return cause;
        }
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            return new DirectActivation.Failure("DOWNLOAD_CANCELLED");
        }
        if (error instanceof WorkshopCdn.UnavailableException) {
            var wrapped = new DirectActivation.Failure("CDN_UNAVAILABLE");
            wrapped.initCause(error);
            return wrapped;
        }
        return error;
    }

    private static boolean isValidProjectJson(File project) throws IOException {
        byte[] bytes = Files.readAllBytes(project.toPath());
        int offset = bytes.length >= 3 && (bytes[0] & 0xff) == 0xef
                && (bytes[1] & 0xff) == 0xbb && (bytes[2] & 0xff) == 0xbf ? 3 : 0;
        String text = new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        try {
            return JsonParser.parseString(text).isJsonObject();
        } catch (JsonParseException ignored) {
            try {
                return JsonParser.parseString(JsonSanitizer.sanitizeJsonCpp(text)).isJsonObject();
            } catch (JsonParseException invalid) {
                return false;
            }
        }
    }

    private static IOException failure(boolean directMode, String code, String message) {
        return directMode ? new DirectActivation.Failure(code) : new IOException(message);
    }

    private static void check(BooleanSupplier cancelled, boolean directMode) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw failure(directMode, "DOWNLOAD_CANCELLED", tr("下载已暂停", "Download paused"));
        }
    }

    private static long heapHeadroom(Runtime runtime) {
        return runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory();
    }

    private static int chunkCapacity(ChunkData chunk) {
        return Math.max(chunk.getCompressedLength(), chunk.getUncompressedLength());
    }

    /** Private to one worker. A failed or cancelled async request may still own its destination. */
    private static final class ChunkBuffer {
        private byte[] saved;

        byte[] take(int bytes) {
            byte[] previous = saved;
            saved = null;
            return previous != null && previous.length == bytes ? previous : new byte[bytes];
        }

        void recycle(byte[] completed) {
            if (completed.length <= 2 * 1024 * 1024) {
                saved = completed;
            }
        }
    }

    private static byte[] loadChunk(WorkshopCdn.Endpoint endpoint, ChunkData chunk, ChunkLoader loader,
                                    BooleanSupplier stopped, boolean directMode, ChunkBuffer spare) throws Exception {
        byte[] buffer = spare.take(chunkCapacity(chunk));
        int count = loader.load(endpoint, chunk, buffer, stopped);
        if (count != chunk.getUncompressedLength()) {
            throw failure(directMode, "VALIDATION_FAILED", tr("内容块解码长度不符", "Decoded chunk length mismatch"));
        }
        if (directMode && !(count == 0 && isAllZero(chunk.getChunkID()))) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(buffer, 0, count);
            if (!MessageDigest.isEqual(digest.digest(), chunk.getChunkID())) {
                throw new DirectActivation.Failure("VALIDATION_FAILED");
            }
        }
        return buffer;
    }

    private record Work(File file, String lowerPath, ChunkData chunk, long length, boolean mp4) {}

    private record WantedRange(File file, long offset) {}

    private static final class ChunkQueue {
        private static final int MAX_REQUESTS = 8;
        private final ArrayDeque<Work> queue;
        private final DownloadWindow window;
        private final ArrayDeque<WantedRange> requests = new ArrayDeque<>();
        private WantedRange lookahead;
        private int consecutiveSeeks;

        ChunkQueue(ArrayDeque<Work> queue, DownloadWindow window) {
            this.queue = queue;
            this.window = window;
        }

        void request(File file, long offset) {
            // The player can have multiple reads outstanding. Never block it on a full queue scan.
            WantedRange range = new WantedRange(file, offset);
            synchronized (requests) {
                if (requests.contains(range)) {
                    return;
                }
                if (requests.size() == MAX_REQUESTS) {
                    requests.removeFirst();
                }
                requests.addLast(range);
            }
        }

        private WantedRange nextRange() {
            WantedRange predicted = lookahead;
            lookahead = null;
            if (consecutiveSeeks >= 2) {
                return null;
            }
            synchronized (requests) {
                return requests.isEmpty() ? predicted : requests.removeFirst();
            }
        }

        void wakeWorkers() {
            synchronized (queue) {
                queue.notifyAll();
            }
        }

        Work take(int worker, BooleanSupplier stopped) throws InterruptedException {
            synchronized (queue) {
                while (!queue.isEmpty() && !stopped.getAsBoolean() && worker >= window.limit()) {
                    queue.wait();
                }
                if (stopped.getAsBoolean() || queue.isEmpty()) {
                    queue.notifyAll();
                    return null;
                }
                Work next = poll();
                if (queue.isEmpty()) {
                    queue.notifyAll();
                }
                return next;
            }
        }

        private Work poll() {
            // Actual reads take priority over lookahead. Return to FIFO after two promotions.
            WantedRange hint = nextRange();
            if (hint != null) {
                Iterator<Work> it = queue.iterator();
                while (it.hasNext()) {
                    Work item = it.next();
                    long start = item.chunk.getOffset();
                    long end = start + item.chunk.getUncompressedLength();
                    if (start <= hint.offset() && hint.offset() < end && item.file.equals(hint.file())) {
                        it.remove();
                        consecutiveSeeks++;
                        if (consecutiveSeeks == 1 && end < item.length) {
                            lookahead = new WantedRange(item.file, end);
                        }
                        return item;
                    }
                }
            }
            consecutiveSeeks = 0;
            return queue.removeFirst();
        }
    }

    static boolean isStreamableVideo(String fileName) {
        if (fileName == null) {
            return false;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4") || lower.endsWith(".m4v")
                || lower.endsWith(".webm") || lower.endsWith(".mkv");
    }

    static boolean isMp4Container(String fileName) {
        if (fileName == null) {
            return false;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4") || lower.endsWith(".m4v");
    }

    static int filePriority(String fileName) {
        if ("project.json".equalsIgnoreCase(fileName)) {
            return 0;
        }
        return isStreamableVideo(fileName) ? 1 : 2;
    }

    static List<ChunkData> orderChunksForDownload(String fileName, List<ChunkData> chunks) {
        List<ChunkData> ordered = new ArrayList<>(chunks);
        ordered.sort(Comparator.comparingLong(ChunkData::getOffset));
        // MP4/WebM/MKV containers often store moov/Cues atoms at the end spanning multiple chunks.
        if (isStreamableVideo(fileName) && ordered.size() > 2) {
            List<ChunkData> tail = new ArrayList<>();
            long tailBytes = 0L;
            while (ordered.size() > 1 && tail.size() < MAX_TAIL_INDEX_CHUNKS && tailBytes < TAIL_INDEX_BYTES) {
                ChunkData chunk = ordered.remove(ordered.size() - 1);
                tail.add(chunk);
                tailBytes += chunk.getUncompressedLength();
            }
            ordered.addAll(1, tail);
        }
        return ordered;
    }

    static long findTrailingMp4IndexOffset(byte[] head, int length, long fileSize) {
        if (head == null || length < 8 || fileSize <= 0L) {
            return -1L;
        }
        int limit = Math.min(length, head.length);
        long pos = 0L;
        while (pos + 8L <= limit) {
            int p = (int) pos;
            for (int i = 4; i < 8; i++) {
                int c = head[p + i] & 0xff;
                if (c < 32 || c > 126) {
                    return -1L;
                }
            }
            boolean isMoov = head[p + 4] == 'm' && head[p + 5] == 'o'
                    && head[p + 6] == 'o' && head[p + 7] == 'v';
            if (isMoov) {
                return -1L;
            }
            long boxSize = readUint32(head, p);
            int headerSize = 8;
            if (boxSize == 1L) {
                if (p + 16 > limit) {
                    return -1L;
                }
                boxSize = readInt64(head, p + 8);
                headerSize = 16;
            } else if (boxSize == 0L) {
                boxSize = fileSize - pos;
            }
            if (boxSize < headerSize) {
                return -1L;
            }
            boolean isMdat = head[p + 4] == 'm' && head[p + 5] == 'd'
                    && head[p + 6] == 'a' && head[p + 7] == 't';
            if (isMdat) {
                if (pos > fileSize - boxSize) {
                    return -1L;
                }
                long mdatEnd = pos + boxSize;
                return (mdatEnd < fileSize && (fileSize - mdatEnd) <= MAX_DYNAMIC_TAIL_BYTES) ? mdatEnd : -1L;
            }
            if (boxSize > limit - pos) {
                return -1L;
            }
            pos += boxSize;
        }
        return -1L;
    }

    private static void promoteQueuedRange(ArrayDeque<Work> queue, File file, long tailStart) {
        if (tailStart <= 0L) {
            return;
        }
        synchronized (queue) {
            if (queue.isEmpty()) {
                return;
            }
            List<Work> promoted = new ArrayList<>();
            Iterator<Work> it = queue.iterator();
            while (it.hasNext()) {
                Work w = it.next();
                if (file.equals(w.file)
                        && w.chunk.getOffset() + w.chunk.getUncompressedLength() > tailStart) {
                    promoted.add(w);
                    it.remove();
                }
            }
            if (promoted.isEmpty()) {
                return;
            }
            promoted.sort(Comparator.comparingLong(w -> w.chunk.getOffset()));
            for (int i = promoted.size() - 1; i >= 0; i--) {
                queue.addFirst(promoted.get(i));
            }
        }
    }

    private static long readUint32(byte[] data, int offset) {
        return ((data[offset] & 0xffL) << 24)
                | ((data[offset + 1] & 0xffL) << 16)
                | ((data[offset + 2] & 0xffL) << 8)
                | (data[offset + 3] & 0xffL);
    }

    private static long readInt64(byte[] data, int offset) {
        return ((data[offset] & 0xffL) << 56)
                | ((data[offset + 1] & 0xffL) << 48)
                | ((data[offset + 2] & 0xffL) << 40)
                | ((data[offset + 3] & 0xffL) << 32)
                | ((data[offset + 4] & 0xffL) << 24)
                | ((data[offset + 5] & 0xffL) << 16)
                | ((data[offset + 6] & 0xffL) << 8)
                | (data[offset + 7] & 0xffL);
    }

    private static String validateRelativePath(String relative) throws IOException {
        if (relative == null || relative.isEmpty() || relative.length() > 1024) {
            throw new IOException(tr("清单路径无效", "Invalid manifest path"));
        }
        for (int i = 0; i < relative.length(); i++) {
            char ch = relative.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new IOException(tr("清单路径包含非法控制字符", "Manifest path contains invalid control characters"));
            }
        }
        String name = relative.replace('\\', '/');
        if (name.startsWith("/") || name.contains(":")) {
            throw new IOException(tr("清单包含绝对路径", "Manifest contains an absolute path"));
        }
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new IOException(tr("清单路径不安全", "Unsafe manifest path"));
            }
        }
        return name;
    }

    public static File resolve(File root, String relative) throws IOException {
        String name = validateRelativePath(relative);
        File file = new File(root, name).getCanonicalFile();
        if (!file.toPath().startsWith(root.getCanonicalFile().toPath()) || file.equals(root.getCanonicalFile())) {
            throw new IOException(tr("清单路径越界", "Manifest path escapes target directory"));
        }
        return file;
    }

    private static File resolveChecked(File root, String relative, boolean directMode) throws IOException {
        try {
            String name = validateRelativePath(relative);
            // Check intra-root symlinks before canonicalization so ancestor symlinks (/data/data -> /data/user/0)
            // don't cause false path-traversal failures while intra-stage symlinks still fail cleanly.
            ensureNoLinks(root, new File(root, name), directMode);
            return resolve(root, name);
        } catch (DirectActivation.Failure failure) {
            throw failure;
        } catch (IOException error) {
            throw directMode ? new DirectActivation.Failure("UNSAFE_PATH") : error;
        }
    }

    private static void ensureNoLinks(File root, File candidate, boolean directMode) throws IOException {
        var base = root.toPath().toAbsolutePath().normalize();
        var path = candidate.toPath().toAbsolutePath().normalize();
        if (!path.startsWith(base)) {
            throw failure(directMode, "UNSAFE_PATH", tr("清单路径越界", "Manifest path escapes target directory"));
        }
        while (path != null && path.startsWith(base)) {
            if (Files.isSymbolicLink(path)) {
                throw failure(directMode, "UNSAFE_PATH", tr("缓存中发现符号链接", "Symbolic link detected in cache"));
            }
            path = path.getParent();
        }
    }

    static boolean validChunk(RandomAccessFile file, ChunkData chunk, byte[] buffer,
                              BooleanSupplier cancelled, boolean directMode) throws Exception {
        return validChunk(file, chunk, buffer, cancelled, directMode, null);
    }

    /** If the entire chunk fits, retain its contents so a valid source can be copied without a reread. */
    private static boolean validChunk(RandomAccessFile file, ChunkData chunk, byte[] buffer,
            BooleanSupplier cancelled, boolean directMode, LocalActivity activity) throws Exception {
        int remaining = chunk.getUncompressedLength();
        if (remaining == 0) {
            return !directMode || isAllZero(chunk.getChunkID())
                    || Arrays.equals(MessageDigest.getInstance("SHA-1").digest(), chunk.getChunkID());
        }
        if (buffer.length == 0 || file.length() < chunk.getOffset() + remaining) {
            return false;
        }
        file.seek(chunk.getOffset());
        MessageDigest digest = directMode ? MessageDigest.getInstance("SHA-1") : null;
        boolean retain = remaining <= buffer.length;
        int step = Math.min(VERIFY_BUFFER_BYTES, buffer.length);
        int a = 0, b = 0;
        while (remaining > 0) {
            check(cancelled, directMode);
            int count = Math.min(remaining, step);
            int pos = retain ? chunk.getUncompressedLength() - remaining : 0;
            file.readFully(buffer, pos, count);
            if (digest != null) {
                digest.update(buffer, pos, count);
            } else {
                for (int i = pos; i < pos + count; i++) {
                    a += buffer[i] & 255;
                    if (a >= 65521) {
                        a -= 65521;
                    }
                    b += a;
                    if (b >= 65521) {
                        b -= 65521;
                    }
                }
            }
            remaining -= count;
            if (activity != null) {
                activity.tick();
            }
        }
        return digest != null ? MessageDigest.isEqual(digest.digest(), chunk.getChunkID())
                : ((b << 16) | a) == chunk.getChecksum();
    }

    static boolean validFile(File file, FileData expected, BooleanSupplier cancelled, boolean directMode)
            throws Exception {
        return validFile(file, expected, cancelled, directMode, new byte[VERIFY_BUFFER_BYTES], null);
    }

    private static boolean validFile(File file, FileData expected, BooleanSupplier cancelled, boolean directMode,
            byte[] buffer, LocalActivity activity) throws Exception {
        if (!file.isFile() || file.length() != expected.getTotalSize()) {
            return false;
        }
        byte[] expectedHash = expected.getFileHash();
        if (expected.getTotalSize() == 0 && (expectedHash.length == 0 || isAllZero(expectedHash))) {
            return true;
        }
        return Arrays.equals(sha1(file, cancelled, directMode, buffer, activity), expectedHash);
    }

    private static boolean isAllZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    static byte[] sha1(File file, BooleanSupplier cancelled, boolean directMode) throws Exception {
        return sha1(file, cancelled, directMode, new byte[VERIFY_BUFFER_BYTES], null);
    }

    private static byte[] sha1(File file, BooleanSupplier cancelled, boolean directMode,
            byte[] buffer, LocalActivity activity) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        try (var input = Files.newInputStream(file.toPath())) {
            int count;
            while ((count = input.read(buffer)) >= 0) {
                check(cancelled, directMode);
                if (count > 0) {
                    digest.update(buffer, 0, count);
                    if (activity != null) {
                        activity.tick();
                    }
                }
            }
        }
        return digest.digest();
    }

    /** A per-request inactivity deadline. Reads renew it, timer polls never do. */
    static final class NetworkActivity {
        private final Progress progress;
        private final LongSupplier clock;
        private volatile long lastRead;
        private long lastReport;

        NetworkActivity(Progress progress, LongSupplier clock) {
            this.progress = progress;
            this.clock = clock;
            lastRead = lastReport = clock.getAsLong();
        }

        void received() {
            long now = clock.getAsLong();
            lastRead = now;
            if (now - lastReport >= TimeUnit.SECONDS.toNanos(1)) {
                lastReport = now;
                progress.activity();
            }
        }

        boolean expired() {
            return clock.getAsLong() - lastRead >= TimeUnit.MILLISECONDS.toNanos(REQUEST_IDLE_MS);
        }
    }

    static <T> T waitFor(CompletableFuture<T> future, BooleanSupplier cancelled) throws Exception {
        return waitFor(future, cancelled, null);
    }

    static <T> T waitFor(CompletableFuture<T> future, BooleanSupplier cancelled, NetworkActivity activity)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_IDLE_MS);
        try {
            while (activity != null ? !activity.expired() : deadline - System.nanoTime() > 0) {
                check(cancelled);
                try {
                    return future.get(200, TimeUnit.MILLISECONDS);
                } catch (ExecutionException error) {
                    // The coroutine Future wraps local failures as well as network failures.
                    // In particular, never retry a JVM error as a failure of the current CDN.
                    if (WorkshopCdn.unwrap(error) instanceof Error fatal) {
                        throw fatal;
                    }
                    throw error;
                } catch (TimeoutException ignored) {
                    // Poll for cancellation even when the transport is stalled.
                }
            }
            throw new SocketTimeoutException(tr("Steam 内容请求超时", "Steam content request timed out"));
        } finally {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    static void check(BooleanSupplier cancelled) throws IOException {
        check(cancelled, false);
    }

    private static int prune(File root, File dir, Set<String> exactNames, boolean directMode,
                             BooleanSupplier cancelled, LocalActivity activity) throws IOException {
        File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        int retained = 0;
        for (File file : files) {
            check(cancelled, directMode);
            if (Files.isSymbolicLink(file.toPath())) {
                throw failure(directMode, "UNSAFE_PATH", tr("缓存中发现符号链接", "Symbolic link detected in cache"));
            }
            if (file.isDirectory()) {
                retained += prune(root, file, exactNames, directMode, cancelled, activity);
                String[] remaining = file.list();
                if (remaining != null && remaining.length == 0) {
                    Files.deleteIfExists(file.toPath());
                }
            } else {
                String rel = root.toPath().relativize(file.toPath()).toString().replace('\\', '/');
                if (exactNames.contains(rel)) {
                    retained++;
                } else {
                    Files.deleteIfExists(file.toPath());
                }
            }
            activity.tick();
        }
        return retained;
    }

    static boolean isDisallowedHost(String host) {
        return SteamSsrfGuard.isDisallowedHost(host);
    }

    private static void deleteTree(File file, BooleanSupplier cancelled, boolean directMode, LocalActivity activity)
            throws IOException {
        check(cancelled, directMode);
        if (Files.isSymbolicLink(file.toPath())) {
            Files.delete(file.toPath());
            return;
        }
        if (!file.exists()) {
            return;
        }
        File[] children = file.isDirectory() ? file.listFiles() : null;
        if (children != null) {
            for (File child : children) {
                deleteTree(child, cancelled, directMode, activity);
            }
        }
        check(cancelled, directMode);
        Files.deleteIfExists(file.toPath());
        activity.tick();
    }
}
