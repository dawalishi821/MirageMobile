package cn.mirage.steam;

import static cn.mirage.steam.SteamLocale.tr;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import in.dragonbra.javasteam.enums.EDepotFileFlag;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.cdn.Client;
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

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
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

/** Port of Mirage's manifest/CDN/chunk workflow. Steam itself enforces content access. */
public final class WorkshopDownload {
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

    public interface Progress {
        void update(String phase, long completed, long total);

        default void update(Phase kind, String phase, long completed, long total) {
            update(phase, completed, total);
        }

        default void verified(File file, long length, long offset, int bytes) {}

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
    private static final int CHUNK_ATTEMPTS = 4;
    private static final long HIGH_PARALLELISM_HEAP_BYTES = 192L * 1024 * 1024;
    private static final long TAIL_INDEX_BYTES = 4L * 1024 * 1024;
    private static final int MAX_TAIL_INDEX_CHUNKS = 8;
    private static final long MAX_DYNAMIC_TAIL_BYTES = 32L * 1024 * 1024;
    private static final long MAX_PROJECT_JSON_BYTES = 1024L * 1024L;
    private static final String CHUNK_LEDGER_NAME = ".mirage-verified-chunks";

    static int defaultParallelism() {
        return Runtime.getRuntime().maxMemory() >= HIGH_PARALLELISM_HEAP_BYTES ? 3 : 2;
    }
    private final SteamCore steam;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile Thread activeThread;
    public WorkshopDownload(SteamCore steam) { this.steam = steam; }
    public void cancel() {
        cancelled.set(true);
        Thread t = activeThread;
        if (t != null) {
            t.interrupt();
        }
    }

    public File download(String id, File root, Progress progress) throws Exception {
        activeThread = Thread.currentThread();
        SteamCore.parseId(id);
        check(cancelled::get);
        progress.update(Phase.CONNECTING, tr("正在连接 Steam…", "Connecting to Steam…"), 0, 0);
        SteamCore.Connection connection = steam.downloadConnection();
        int parallelism = defaultParallelism();
        try {
            check(cancelled::get);
            long knownManifest = connection.recentManifest(id);
            long manifestId = knownManifest;
            if (manifestId == 0) {
                manifestId = steam.detailRecord(connection, id).getHcontentFile();
            }
            if (manifestId == 0) {
                throw new IOException(tr("该作品没有可下载的内容清单", "This item has no downloadable content manifest"));
            }
            SteamApps apps = connection.client.getHandler(SteamApps.class);
            var tokens = waitFor(apps.picsGetAccessTokens(SteamCore.APP_ID, null).toFuture(), cancelled::get);
            long token = tokens.getAppTokens().getOrDefault(SteamCore.APP_ID, 0L);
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
            var key = waitFor(apps.getDepotDecryptionKey(depot, SteamCore.APP_ID).toFuture(), cancelled::get);
            if (key.getResult() != EResult.OK) {
                throw new IOException(
                        tr("Steam 未授权内容访问，请确认账号拥有 Wallpaper Engine：",
                        "Steam denied content access, confirm this account owns Wallpaper Engine: ") + key.getResult());
            }
            CoroutineScope scope = CoroutineScopeKt.CoroutineScope(
                    SupervisorKt.SupervisorJob(null).plus(Dispatchers.getIO()));
            try {
                SteamContent content = connection.client.getHandler(SteamContent.class);
                long requestCode = waitFor(FutureKt.asCompletableFuture(content.getManifestRequestCode(
                        depot, SteamCore.APP_ID, manifestId, "public", null, scope)), cancelled::get);
                if (requestCode == 0 && knownManifest != 0) {
                    manifestId = steam.detailRecord(connection, id).getHcontentFile();
                    requestCode = waitFor(FutureKt.asCompletableFuture(content.getManifestRequestCode(
                            depot, SteamCore.APP_ID, manifestId, "public", null, scope)), cancelled::get);
                }
                if (requestCode == 0) {
                    throw new IOException(tr("Steam 未授权该作品清单", "Steam denied access to this item manifest"));
                }
                List<Server> candidates = new ArrayList<>(waitFor(
                        FutureKt.asCompletableFuture(content.getServersForSteamPipe(null, 30, scope)),
                        cancelled::get));
                candidates.sort(Comparator.comparingDouble(Server::getWeightedLoad));
                List<WorkshopCdn.Endpoint> endpoints = new ArrayList<>();
                Set<String> hosts = new HashSet<>();
                for (Server server : candidates) {
                    if (server.getUseAsProxy()) {
                        continue;
                    }
                    if (!"CDN".equals(server.getType()) && !"SteamCache".equals(server.getType())) {
                        continue;
                    }
                    if (server.getAllowedAppIds().length > 0
                            && Arrays.stream(server.getAllowedAppIds()).noneMatch(app -> app == SteamCore.APP_ID)) {
                        continue;
                    }
                    String host = server.getVHost() == null
                            || server.getVHost().isEmpty() ? server.getHost() : server.getVHost();
                    if (host == null || !host.matches("[A-Za-z0-9.-]+") || isDisallowedHost(host)
                            || hosts.contains(host.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    try {
                        var cdnToken = waitFor(FutureKt.asCompletableFuture(content.getCDNAuthToken(
                                SteamCore.APP_ID, depot, server.getHost(), scope)), cancelled::get);
                        // Like Mirage, allow public CDN hosts that do not require a CDN token.
                        endpoints.add(new WorkshopCdn.Endpoint(Server.fromHostAndPort(host, 443),
                                cdnToken.getResult() == EResult.OK ? cdnToken.getToken() : null));
                        hosts.add(host.toLowerCase(Locale.ROOT));
                        if (endpoints.size() >= 4) {
                            break;
                        }
                    } catch (Exception error) { check(cancelled::get); }
                }
                if (endpoints.isEmpty()) {
                    throw new IOException(
                            tr("Steam 未返回可用的 HTTPS 内容服务器", "Steam returned no usable HTTPS content servers"));
                }
                WorkshopCdn routes = new WorkshopCdn(endpoints);
                Client cdn = connection.cdn();
                byte[] depotKey = key.getDepotKey();
                int depotId = depot;
                try {
                    progress.update(Phase.READING_MANIFEST, readingManifestMessage(), 0, 0);
                    DepotManifest manifest;
                    long activeManifestId = manifestId;
                    try {
                        manifest = fetchManifest(
                                cdn, routes, endpoints.size(), depot, manifestId, requestCode, depotKey, progress);
                    } catch (Exception error) {
                        check(cancelled::get);
                        if (manifestId != knownManifest || knownManifest == 0) {
                            throw error;
                        }
                        long fresh = steam.detailRecord(connection, id).getHcontentFile();
                        if (fresh == 0 || fresh == manifestId) {
                            throw error;
                        }
                        long freshCode = waitFor(FutureKt.asCompletableFuture(content.getManifestRequestCode(
                                depot, SteamCore.APP_ID, fresh, "public", null, scope)), cancelled::get);
                        if (freshCode == 0) {
                            throw error;
                        }
                        activeManifestId = fresh;
                        manifest = fetchManifest(
                                cdn, routes, endpoints.size(), depot, fresh, freshCode, depotKey, progress);
                    }
                    if (manifest.getDepotID() != depotId
                            || manifest.getManifestGID() != activeManifestId
                            || manifest.getFilenamesEncrypted()) {
                        throw new IOException(tr("下载清单校验失败", "Download manifest validation failed"));
                    }
                    File stage = new File(root, ".staging/" + id);
                    File destination = new File(root, "content/" + id);
                    File backup = new File(root, "content/" + id + ".previous");
                    return materialize(stage, destination, backup, root, false, manifest.getFiles(), parallelism,
                            cancelled::get, progress, routes,
                            (endpoint, chunk, buffer, stopped) -> waitFor(cdn.downloadDepotChunkFuture(depotId, chunk,
                                    endpoint.server(), buffer, depotKey, null, endpoint.token()), stopped));
                } finally {
                    if (depotKey != null) {
                        java.util.Arrays.fill(depotKey, (byte) 0);
                    }
                }
            } finally {
                CoroutineScopeKt.cancel(scope, null);
            }
        } catch (Exception error) {
            check(cancelled::get);
            throw error;
        } finally {
            activeThread = null;
        }
    }

    private DepotManifest fetchManifest(Client cdn, WorkshopCdn routes, int attempts, int depotId, long manifest,
                                        long code, byte[] key, Progress progress) throws Exception {
        return routes.fetch(
                attempts,
                cancelled::get,
                () -> progress.update(Phase.SWITCHING_CDN, switchingCdnMessage(), 0, 0),
                endpoint -> waitFor(
                        cdn.downloadManifestFuture(
                        depotId, manifest, code, endpoint.server(), key, null, endpoint.token()),
                        cancelled::get));
    }

    @FunctionalInterface
    interface ChunkLoader {
        int load(WorkshopCdn.Endpoint endpoint, ChunkData chunk, byte[] buffer, BooleanSupplier stopped)
                throws Exception;
    }

    static File materialize(File stage, File destination, File backup, File linkRoot, boolean directMode,
                            List<FileData> manifestFiles, int parallelism, BooleanSupplier cancelled,
                            Progress progress, WorkshopCdn routes, ChunkLoader loader) throws Exception {
        AtomicInteger workerSeq = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(parallelism, task -> {
            Thread thread = new Thread(task, "mirage-workshop-dl-" + workerSeq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        BooleanSupplier stopped = () -> cancelled.getAsBoolean() || failure.get() != null;
        final Object ledgerLock = new Object();
        BufferedWriter ledgerWriter = null;
        try {
            ensureNoLinks(linkRoot, stage, directMode);
            ensureNoLinks(linkRoot, destination, directMode);
            ensureNoLinks(linkRoot, backup, directMode);
            if (manifestFiles.isEmpty() || manifestFiles.size() > 100_000) {
                throw failure(directMode, "EMPTY_MANIFEST", tr("壁纸内容清单无效", "Invalid wallpaper content manifest"));
            }
            List<FileData> files = new ArrayList<>();
            Set<String> names = new HashSet<>();
            Set<String> exactNames = new HashSet<>();
            Set<String> parentDirs = new HashSet<>();
            long total = 0;
            int totalChunks = 0;
            for (FileData file : manifestFiles) {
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
                resolveChecked(stage, normalizedPath, directMode);
                String lowerPath = normalizedPath.toLowerCase(Locale.ROOT);
                if (!names.add(lowerPath)) {
                    throw failure(
                            directMode, "UNSAFE_PATH", tr("壁纸清单含有重复路径", "Wallpaper manifest contains duplicate paths"));
                }
                exactNames.add(normalizedPath);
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
                            || Math.max(
                            chunk.getUncompressedLength(), chunk.getCompressedLength()) > 16 * 1024 * 1024) {
                        throw failure(
                                directMode, "INVALID_CONTENT_SIZE", tr("下载清单块范围无效", "Invalid manifest chunk range"));
                    }
                    try { offset = Math.addExact(offset, chunk.getUncompressedLength()); }
                    catch (ArithmeticException overflow) {
                        throw failure(
                            directMode, "INVALID_CONTENT_SIZE", tr("下载清单文件范围无效", "Invalid manifest file range"));
                    }
                }
                if (offset != file.getTotalSize()) {
                    throw failure(directMode, "INVALID_CONTENT_SIZE", tr("下载清单文件范围无效", "Invalid manifest file range"));
                }
                try { total = Math.addExact(total, file.getTotalSize()); }
                catch (ArithmeticException overflow) {
                    throw failure(directMode, "INVALID_CONTENT_SIZE", tr("文件长度无效", "Invalid file length"));
                }
                files.add(file);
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

            // Store the verified-chunk ledger outside stage (under stage's parent within linkRoot) so
            // a Workshop item containing ".mirage-verified-chunks" can never collide with metadata.
            File stageParent = stage.getParentFile();
            Path normLinkRoot = linkRoot.toPath().toAbsolutePath().normalize();
            File siblingLedger = stageParent != null ? new File(stageParent, stage.getName() + ".chunks") : null;
            File ledgerFile = siblingLedger != null
                    && siblingLedger.toPath().toAbsolutePath().normalize().startsWith(normLinkRoot)
                    ? siblingLedger
                    : new File(stage, CHUNK_LEDGER_NAME);
            ensureNoLinks(linkRoot, ledgerFile, directMode);
            boolean hasLedger = ledgerFile.isFile() && !Files.isSymbolicLink(ledgerFile.toPath());
            Map<String, Set<Long>> recordedChunks = hasLedger ? readChunkLedger(ledgerFile) : new HashMap<>();

            ArrayDeque<Work> queue = new ArrayDeque<>();
            List<String> newlyVerifiedLedger = new ArrayList<>();
            AtomicLong complete = new AtomicLong();
            byte[] verifyBuffer = new byte[128 * 1024];
            files.sort(Comparator.comparingInt(file -> filePriority(file.getFileName())));
            for (FileData file : files) {
                check(cancelled, directMode);
                String normName = validateRelativePath(file.getFileName());
                String lowerName = normName.toLowerCase(Locale.ROOT);
                File target = resolveChecked(stage, normName, directMode);
                if (!target.getParentFile().isDirectory() && !target.getParentFile().mkdirs()) {
                    throw failure(
                            directMode, "DIRECT_DOWNLOAD_FAILED",
                            tr("无法创建壁纸子目录", "Unable to create wallpaper subdirectory"));
                }
                boolean copiedFromDestination = false;
                if (!target.exists()) {
                    File existing = resolveChecked(destination, normName, directMode);
                    if (existing.isFile() && existing.length() == file.getTotalSize()) {
                        Files.copy(existing.toPath(), target.toPath());
                        copiedFromDestination = true;
                    }
                }
                boolean mp4 = isMp4Container(normName);
                long dynamicTailStart = -1L;
                Set<Long> fileRecorded = recordedChunks.get(lowerName);
                try (RandomAccessFile handle = new RandomAccessFile(target, "rw")) {
                    long reusableBytes = Math.min(handle.length(), file.getTotalSize());
                    handle.setLength(file.getTotalSize());
                    List<ChunkData> ordered = orderChunksForDownload(normName, file.getChunks());
                    for (ChunkData chunk : ordered) {
                        check(cancelled, directMode);
                        boolean allowVerify;
                        if (copiedFromDestination) {
                            allowVerify = true;
                        } else if (hasLedger) {
                            allowVerify = fileRecorded != null && fileRecorded.contains(chunk.getOffset());
                        } else {
                            // Legacy stage without ledger: never trust unverified all-zero Adler32=0 sparse holes.
                            allowVerify = directMode || chunk.getChecksum() != 0;
                        }
                        if (allowVerify
                                && chunk.getOffset() + chunk.getUncompressedLength() <= reusableBytes
                                && validChunk(handle, chunk, verifyBuffer, cancelled, directMode)) {
                            complete.addAndGet(chunk.getUncompressedLength());
                            if (copiedFromDestination || fileRecorded == null
                                    || !fileRecorded.contains(chunk.getOffset())) {
                                newlyVerifiedLedger.add(lowerName + "\t" + chunk.getOffset() + "\n");
                            }
                            progress.verified(
                                    target, file.getTotalSize(), chunk.getOffset(), chunk.getUncompressedLength());
                            if (mp4 && chunk.getOffset() == 0 && dynamicTailStart < 0 && reusableBytes > 0) {
                                int headLen = (int) Math.min(4096L, reusableBytes);
                                byte[] headBuf = new byte[headLen];
                                handle.seek(0L);
                                handle.readFully(headBuf, 0, headLen);
                                dynamicTailStart = findTrailingMp4IndexOffset(headBuf, headLen, file.getTotalSize());
                            }
                        } else {
                            queue.addLast(new Work(target, lowerName, chunk, file.getTotalSize(), mp4));
                        }
                    }
                }
                if (dynamicTailStart > 0L) {
                    promoteQueuedRange(queue, target, dynamicTailStart);
                }
            }
            long remainingAfterVerify = Math.max(0L, total - complete.get());
            if (stage.getUsableSpace() - 16L * 1024 * 1024 < remainingAfterVerify) {
                throw failure(directMode, "INSUFFICIENT_SPACE", tr("手机剩余存储空间不足", "Not enough free storage space"));
            }

            ledgerWriter = Files.newBufferedWriter(
                    ledgerFile.toPath(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
            if (!newlyVerifiedLedger.isEmpty()) {
                synchronized (ledgerLock) {
                    for (String entry : newlyVerifiedLedger) {
                        ledgerWriter.write(entry);
                    }
                    ledgerWriter.flush();
                }
                newlyVerifiedLedger.clear();
            }
            final BufferedWriter activeLedger = ledgerWriter;

            long all = total;
            progress.update(Phase.DOWNLOADING, downloadingMessage(), complete.get(), all);
            List<Future<?>> workers = new ArrayList<>();
            int workerCount;
            synchronized (queue) {
                workerCount = Math.min(parallelism, queue.size());
            }
            for (int worker = 0; worker < workerCount; worker++) {
                workers.add(pool.submit(() -> {
                    File lastFile = null;
                    FileChannel lastChannel = null;
                    try {
                        while (true) {
                            Work item;
                            synchronized (queue) {
                                item = queue.pollFirst();
                            }
                            if (item == null) {
                                break;
                            }
                            byte[] buffer = routes.fetch(CHUNK_ATTEMPTS, stopped,
                                    () -> progress.update(
                                    Phase.SWITCHING_CDN, switchingCdnMessage(), complete.get(), all),
                                    endpoint -> loadChunk(endpoint, item.chunk, loader, stopped, directMode));
                            check(stopped, directMode);
                            int count = item.chunk.getUncompressedLength();
                            if (!item.file.equals(lastFile)) {
                                if (lastChannel != null) {
                                    lastChannel.close();
                                    lastChannel = null;
                                }
                                lastChannel = FileChannel.open(
                                        item.file.toPath(),
                                        StandardOpenOption.READ,
                                        StandardOpenOption.WRITE);
                                lastFile = item.file;
                            }
                            ByteBuffer bb = ByteBuffer.wrap(buffer, 0, count);
                            long writePos = item.chunk.getOffset();
                            while (bb.hasRemaining()) {
                                int written = lastChannel.write(bb, writePos);
                                writePos += written;
                            }
                            synchronized (ledgerLock) {
                                activeLedger.write(item.lowerPath);
                                activeLedger.write('\t');
                                activeLedger.write(Long.toString(item.chunk.getOffset()));
                                activeLedger.write('\n');
                                activeLedger.flush();
                            }
                            if (item.mp4 && item.chunk.getOffset() == 0 && count > 0) {
                                long tailStart = findTrailingMp4IndexOffset(buffer, count, item.length);
                                if (tailStart > 0L) {
                                    promoteQueuedRange(queue, item.file, tailStart);
                                }
                            }
                            progress.verified(item.file, item.length, item.chunk.getOffset(), count);
                            progress.update(Phase.DOWNLOADING, downloadingMessage(), complete.addAndGet(count), all);
                        }
                    } catch (Throwable error) {
                        failure.compareAndSet(null, error);
                    } finally {
                        if (lastChannel != null) {
                            try {
                                lastChannel.close();
                            } catch (IOException ignored) {
                                // Ignored: best-effort cleanup.
                            }
                        }
                    }
                }));
            }
            for (Future<?> worker : workers) {
                worker.get();
            }
            if (failure.get() != null) {
                Throwable err = failure.get();
                if (err instanceof Error fatal) {
                    throw fatal;
                }
                throw translateFailure((Exception) err, cancelled, directMode);
            }
            synchronized (ledgerLock) {
                if (ledgerWriter != null) {
                    ledgerWriter.close();
                    ledgerWriter = null;
                }
            }
            Files.deleteIfExists(ledgerFile.toPath());

            progress.update(Phase.VERIFYING, tr("正在校验完整文件…", "Verifying downloaded files…"), all, all);
            String actualProjectEntry = null;
            for (FileData file : files) {
                check(cancelled, directMode);
                String normName = validateRelativePath(file.getFileName());
                if ("project.json".equalsIgnoreCase(normName)) {
                    actualProjectEntry = normName;
                }
                File staged = resolveChecked(stage, normName, directMode);
                if (!validFile(staged, file, cancelled, directMode)) {
                    Files.deleteIfExists(staged.toPath());
                    throw failure(
                            directMode, "VALIDATION_FAILED",
                            tr("完整文件校验失败，请重新下载：", "File verification failed, please re-download: ")
                            + file.getFileName());
                }
            }
            if (actualProjectEntry == null) {
                throw failure(
                        directMode, "PROJECT_JSON_MISSING",
                        tr("下载作品缺少有效的 project.json", "Downloaded item is missing a valid project.json"));
            }
            File project = resolveChecked(stage, actualProjectEntry, directMode);
            if (!project.isFile() || project.length() > MAX_PROJECT_JSON_BYTES || !isValidProjectJson(project)) {
                throw failure(
                        directMode, "PROJECT_JSON_MISSING",
                        tr("下载作品缺少有效的 project.json", "Downloaded item is missing a valid project.json"));
            }
            if (!"project.json".equals(actualProjectEntry)) {
                Path stageCanon = stage.getCanonicalFile().toPath();
                Path canonicalPath = stageCanon.resolve("project.json");
                Path tmpRename = stageCanon.resolve(".project.json." + UUID.randomUUID() + ".tmp");
                // Two-step rename ensures directory entry case changes on case-insensitive filesystems too.
                moveDirectory(project.toPath(), tmpRename);
                moveDirectory(tmpRename, canonicalPath);
                exactNames.remove(actualProjectEntry);
                exactNames.add("project.json");
            }
            prune(stage, stage, exactNames, directMode);
            check(cancelled, directMode);
            destination.getParentFile().mkdirs();
            if (backup.exists() || Files.isSymbolicLink(backup.toPath())) {
                deleteTree(backup);
            }
            if (destination.exists()) {
                moveDirectory(destination.toPath(), backup.toPath());
            }
            try { moveDirectory(stage.toPath(), destination.toPath()); }
            catch (Exception error) {
                if (!destination.exists() && backup.exists()) {
                    moveDirectory(backup.toPath(), destination.toPath());
                }
                throw error;
            }
            if (backup.exists() || Files.isSymbolicLink(backup.toPath())) {
                deleteTree(backup);
            }
            return destination;
        } catch (Exception error) {
            Exception recorded = translateFailure(error, cancelled, directMode);
            failure.compareAndSet(null, recorded);
            check(cancelled, directMode);
            throw recorded;
        } finally {
            pool.shutdownNow();
            // Wait up to 30s for in-flight writes to settle before closing the ledger writer.
            boolean interrupted = Thread.interrupted();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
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
            synchronized (ledgerLock) {
                if (ledgerWriter != null) {
                    try {
                        ledgerWriter.close();
                    } catch (IOException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                    ledgerWriter = null;
                }
            }
        }
    }

    private static void moveDirectory(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Map<String, Set<Long>> readChunkLedger(File ledgerFile) {
        Map<String, Set<Long>> map = new HashMap<>();
        try {
            if (ledgerFile.length() > 16L * 1024 * 1024) {
                return map;
            }
            List<String> lines = Files.readAllLines(ledgerFile.toPath(), StandardCharsets.UTF_8);
            for (String line : lines) {
                int tab = line.lastIndexOf('\t');
                if (tab <= 0 || tab >= line.length() - 1) {
                    continue;
                }
                try {
                    long offset = Long.parseLong(line.substring(tab + 1));
                    map.computeIfAbsent(line.substring(0, tab), ignored -> new HashSet<>()).add(offset);
                } catch (NumberFormatException ignored) {
                    // Ignored: invalid numeric input falls back to default.
                }
            }
        } catch (IOException ignored) {
            // Ignored: invalid input falls back to default.
        }
        return map;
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

    private static byte[] loadChunk(WorkshopCdn.Endpoint endpoint, ChunkData chunk, ChunkLoader loader,
                                    BooleanSupplier stopped, boolean directMode) throws Exception {
        byte[] buffer = new byte[Math.max(chunk.getCompressedLength(), chunk.getUncompressedLength())];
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

    private static final class Work {
        final File file; final String lowerPath; final ChunkData chunk;
        final long length; final boolean mp4;
        Work(File file, String lowerPath, ChunkData chunk, long length, boolean mp4) {
            this.file = file;
            this.lowerPath = lowerPath;
            this.chunk = chunk;
            this.length = length;
            this.mp4 = mp4;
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
        int remaining = chunk.getUncompressedLength();
        if (remaining == 0) {
            return !directMode || isAllZero(chunk.getChunkID())
                    || Arrays.equals(MessageDigest.getInstance("SHA-1").digest(), chunk.getChunkID());
        }
        if (file.length() < chunk.getOffset() + remaining) {
            return false;
        }
        file.seek(chunk.getOffset());
        if (directMode) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            while (remaining > 0) {
                check(cancelled, true);
                int count = Math.min(remaining, buffer.length);
                file.readFully(buffer, 0, count);
                digest.update(buffer, 0, count);
                remaining -= count;
            }
            return MessageDigest.isEqual(digest.digest(), chunk.getChunkID());
        }
        int a = 0, b = 0;
        while (remaining > 0) {
            check(cancelled, false);
            int count = Math.min(remaining, buffer.length);
            file.readFully(buffer, 0, count);
            for (int i = 0; i < count; i++) {
                a += buffer[i] & 255;
                if (a >= 65521) {
                    a -= 65521;
                }
                b += a;
                if (b >= 65521) {
                    b -= 65521;
                }
            }
            remaining -= count;
        }
        return ((b << 16) | a) == chunk.getChecksum();
    }

    static boolean validFile(File file, FileData expected, BooleanSupplier cancelled, boolean directMode)
            throws Exception {
        if (!file.isFile() || file.length() != expected.getTotalSize()) {
            return false;
        }
        byte[] expectedHash = expected.getFileHash();
        if (expected.getTotalSize() == 0 && (expectedHash.length == 0 || isAllZero(expectedHash))) {
            return true;
        }
        return Arrays.equals(sha1(file, cancelled, directMode), expectedHash);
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
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        try (var input = Files.newInputStream(file.toPath())) {
            byte[] buffer = new byte[128 * 1024]; int count;
            while ((count = input.read(buffer)) >= 0) {
                check(cancelled, directMode);
                if (count > 0) {
                    digest.update(buffer, 0, count);
                }
            }
        }
        return digest.digest();
    }

    static <T> T waitFor(CompletableFuture<T> future, BooleanSupplier cancelled) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        try {
            while (deadline - System.nanoTime() > 0) {
                check(cancelled);
                try {
                    return future.get(200, TimeUnit.MILLISECONDS);
                } catch (TimeoutException ignored) {
                    // Ignored: optional read or probe failed; fallback applies.
                }
            }
            throw new IOException(tr("Steam 内容请求超时", "Steam content request timed out"));
        } finally {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    static void check(BooleanSupplier cancelled) throws IOException {
        check(cancelled, false);
    }

    private static void prune(File root, File dir, Set<String> exactNames, boolean directMode) throws IOException {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (Files.isSymbolicLink(file.toPath())) {
                throw failure(directMode, "UNSAFE_PATH", tr("缓存中发现符号链接", "Symbolic link detected in cache"));
            }
            if (file.isDirectory()) {
                prune(root, file, exactNames, directMode);
                String[] remaining = file.list();
                if (remaining != null && remaining.length == 0) {
                    Files.deleteIfExists(file.toPath());
                }
            } else {
                String rel = root.toPath().relativize(file.toPath()).toString().replace('\\', '/');
                if (!exactNames.contains(rel)) {
                    Files.deleteIfExists(file.toPath());
                }
            }
        }
    }

    static boolean isDisallowedHost(String host) {
        return SteamSsrfGuard.isDisallowedHost(host);
    }

    private static void deleteTree(File file) throws IOException {
        if (Files.isSymbolicLink(file.toPath())) {
            Files.delete(file.toPath());
            return;
        }
        if (!file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteTree(child);
            }
        }
        Files.deleteIfExists(file.toPath());
    }
}
