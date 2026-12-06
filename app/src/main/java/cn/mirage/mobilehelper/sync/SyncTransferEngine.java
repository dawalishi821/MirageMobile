package cn.mirage.mobilehelper.sync;

import android.annotation.SuppressLint;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Bidirectional streaming directory transfer engine for Mirage Sync Protocol v2.
 * Supports SHA-256 verification, existing-file deduplication, and mid-file byte-offset resume.
 */
public final class SyncTransferEngine {
    public static final int DEFAULT_CONTROL_ACCEPT_TIMEOUT_MS = 60_000;
    public static final int DEFAULT_CONTROL_RESULT_TIMEOUT_MS = 120_000;
    public static final int DEFAULT_STREAM_IDLE_TIMEOUT_MS = 30_000;

    private static final int MAX_CONTROL_ACCEPT_TIMEOUT_MS = 15 * 60_000;
    private static final int MAX_CONTROL_RESULT_TIMEOUT_MS = 20 * 60_000;
    private static final long BYTES_PER_EXTRA_TIMEOUT_SEC = 32L * 1024L * 1024L;
    private static final int MAX_IDLE_PINGS = 64;
    private static final int BEST_EFFORT_WRITE_TIMEOUT_MS = 2_000;
    private static final int MAX_PONG_WRITE_TIMEOUT_MS = 5_000;

    private static final long MIN_FREE_SPACE_BUFFER_BYTES = 32L * 1024L * 1024L;
    private static final int STREAM_BUFFER_SIZE = SyncProtocol.DEFAULT_CHUNK_SIZE;
    private static final Object STAGING_LOCK = new Object();
    private static final Set<String> ACTIVE_TRANSFERS = ConcurrentHashMap.newKeySet();
    private static final ScheduledThreadPoolExecutor WRITE_WATCHDOG = createWriteWatchdog();

    record Timeouts(int acceptTimeoutMs, int resultTimeoutMs, int streamIdleTimeoutMs) {}

    static final Timeouts DEFAULT_TIMEOUTS = new Timeouts(
            DEFAULT_CONTROL_ACCEPT_TIMEOUT_MS,
            DEFAULT_CONTROL_RESULT_TIMEOUT_MS,
            DEFAULT_STREAM_IDLE_TIMEOUT_MS);

    private static ScheduledThreadPoolExecutor createWriteWatchdog() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "mirage-sync-write-watchdog");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private static String stagingRootKey(File stagingRoot) {
        try {
            return stagingRoot.getCanonicalPath();
        } catch (IOException ignored) {
            return stagingRoot.getAbsolutePath();
        }
    }

    public static String tryAcquireStagingLease(File stagingRoot, String transferIdOrStem) {
        if (stagingRoot == null || transferIdOrStem == null || transferIdOrStem.isEmpty()) {
            return null;
        }
        synchronized (STAGING_LOCK) {
            String key = stagingRootKey(stagingRoot) + "\0" + SyncProtocol.canonicalTransferId(transferIdOrStem);
            return ACTIVE_TRANSFERS.add(key) ? key : null;
        }
    }

    public static void releaseStagingLease(String key) {
        if (key != null) {
            synchronized (STAGING_LOCK) {
                ACTIVE_TRANSFERS.remove(key);
            }
        }
    }

    public static boolean hasActiveTransfers(File stagingRoot) {
        if (stagingRoot == null) {
            return false;
        }
        synchronized (STAGING_LOCK) {
            String prefix = stagingRootKey(stagingRoot) + "\0";
            for (String active : ACTIVE_TRANSFERS) {
                if (active.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
    }

    public static void deleteStagingRootIfEmptyAndIdle(File stagingRoot) {
        if (stagingRoot == null) {
            return;
        }
        synchronized (STAGING_LOCK) {
            if (hasActiveTransfers(stagingRoot)) {
                return;
            }
            if (!stagingRoot.isDirectory() || Files.isSymbolicLink(stagingRoot.toPath())) {
                return;
            }
            String[] children = stagingRoot.list();
            if (children != null && children.length == 0) {
                try {
                    Files.deleteIfExists(stagingRoot.toPath());
                } catch (IOException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }
    }

    private static String acquireTransferLease(File stagingRoot, String transferId) {
        return tryAcquireStagingLease(stagingRoot, transferId);
    }

    public static File stagingDirectory(File stagingRoot, String transferId) {
        if (stagingRoot == null || !SyncProtocol.isValidTransferId(transferId)) {
            throw new IllegalArgumentException("Invalid staging root or transferId");
        }
        return new File(stagingRoot, SyncProtocol.canonicalTransferId(transferId));
    }

    private static void releaseTransferLease(String key) {
        releaseStagingLease(key);
    }

    static int effectiveControlTimeoutMs(int baseMs, int maxMs, long totalBytes) {
        if (baseMs <= 0) {
            return baseMs;
        }
        long extraMs = (Math.max(0L, totalBytes) / BYTES_PER_EXTRA_TIMEOUT_SEC) * 1_000L;
        long effective = Math.max((long) baseMs, (long) baseMs + extraMs);
        int cap = Math.max(baseMs, maxMs);
        return (int) Math.min(cap, effective);
    }

    private SyncTransferEngine() {}

    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(long transferredBytes, long totalBytes, String currentPath);
    }

    public interface ReceiveDelegate {
        SyncProtocol.TransferAccept onOffer(
                SyncProtocol.PeerInfo sender, SyncProtocol.TransferOffer offer);

        default File existingDirectory(SyncProtocol.TransferOffer offer) {
            return null;
        }

        default void onReceiveSession(String transferId, SyncHandshake.SyncSession session) {}

        default BooleanSupplier cancelChecker(String transferId) {
            return () -> false;
        }

        default void onTransferAborted(String transferId, Exception error) {}

        String onCommit(
                SyncProtocol.PeerInfo sender,
                SyncProtocol.TransferOffer offer,
                File stagedDir) throws Exception;

        default String onCommit(
                SyncProtocol.PeerInfo sender,
                SyncProtocol.TransferOffer offer,
                File stagedDir,
                BooleanSupplier authorized,
                BooleanSupplier cancelled) throws Exception {
            if (authorized != null && !authorized.getAsBoolean()) {
                throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
            }
            checkCancelled(cancelled);
            return onCommit(sender, offer, stagedDir);
        }
    }

    public static final class SyncTransferException extends IOException {
        private final String errorCode;

        public SyncTransferException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode == null ? SyncProtocol.ERR_IO : errorCode;
        }

        public SyncTransferException(String errorCode, String message, Throwable cause) {
            super(message, cause);
            this.errorCode = errorCode == null ? SyncProtocol.ERR_IO : errorCode;
        }

        public String errorCode() { return errorCode; }
    }

    /**
     * Builds per-file resume / dedup plans from an existing wallpaper directory (for exact-hash
     * skips) and an existing partial transfer staging directory (for mid-file offset resume).
     */
    public static List<SyncProtocol.ResumePlan> planResume(
            SyncProtocol.TransferOffer offer,
            File stagingDir,
            File existingDir) {
        return planResume(offer, stagingDir, existingDir, null);
    }

    public static List<SyncProtocol.ResumePlan> planResume(
            SyncProtocol.TransferOffer offer,
            File stagingDir,
            File existingDir,
            BooleanSupplier cancelled) {
        List<SyncProtocol.ResumePlan> plans = new ArrayList<>(offer.files().size());
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        for (SyncProtocol.FileEntry entry : offer.files()) {
            if (isCancelled(cancelled)) {
                break;
            }
            if (existingDir != null && existingDir.isDirectory()
                    && !Files.isSymbolicLink(existingDir.toPath())) {
                try {
                    File existing = SyncManifestBuilder.resolveContainedNoLinks(existingDir, entry.path());
                    if (existing.isFile() && existing.length() == entry.size()
                            && entry.sha256().equals(sha256File(existing, buffer, null, cancelled))) {
                        plans.add(new SyncProtocol.ResumePlan(entry.index(), 0L, true));
                        continue;
                    }
                } catch (Exception ignored) {
                    if (isCancelled(cancelled)) {
                        break;
                    }
                }
            }
            if (isCancelled(cancelled)) {
                break;
            }
            if (stagingDir != null && stagingDir.isDirectory()
                    && !Files.isSymbolicLink(stagingDir.toPath())) {
                try {
                    File staged = SyncManifestBuilder.resolveContainedNoLinks(stagingDir, entry.path());
                    if (staged.isFile()) {
                        long len = staged.length();
                        if (len > 0L && len < entry.size()) {
                            plans.add(new SyncProtocol.ResumePlan(entry.index(), len, false));
                            continue;
                        }
                        if (len == entry.size()
                                && entry.sha256().equals(sha256File(staged, buffer, null, cancelled))) {
                            plans.add(new SyncProtocol.ResumePlan(entry.index(), len, false));
                            continue;
                        }
                    }
                } catch (Exception ignored) {
                    if (isCancelled(cancelled)) {
                        break;
                    }
                }
            }
        }
        return plans;
    }

    public static SyncProtocol.TransferResult sendDirectory(
            SyncHandshake.SyncSession session,
            File wallpaperDir,
            SyncProtocol.TransferOffer offer,
            BooleanSupplier cancelled,
            ProgressListener progress) throws IOException {
        return sendDirectory(session, wallpaperDir, offer, cancelled, progress, DEFAULT_TIMEOUTS);
    }

    static SyncProtocol.TransferResult sendDirectory(
            SyncHandshake.SyncSession session,
            File wallpaperDir,
            SyncProtocol.TransferOffer offer,
            BooleanSupplier cancelled,
            ProgressListener progress,
            Timeouts timeouts) throws IOException {
        if (session == null || wallpaperDir == null || offer == null) {
            throw new IllegalArgumentException("Send arguments must not be null");
        }
        Timeouts effectiveTimeouts = timeouts != null ? timeouts : DEFAULT_TIMEOUTS;
        SyncProtocol.validateOffer(offer);
        final byte[] encodedOffer;
        try {
            encodedOffer = SyncProtocol.encodeOffer(offer);
        } catch (IllegalArgumentException | JSONException error) {
            throw new SyncTransferException(SyncProtocol.ERR_INVALID_MANIFEST, error.getMessage(), error);
        }
        int negotiatedFrameLimit = Math.min(SyncProtocol.MAX_OFFER_FRAME, session.remotePeer().maxOfferFrame());
        int negotiatedPlaintextLimit = Math.max(0, negotiatedFrameLimit - SyncProtocol.GCM_TAG_BYTES);
        if (encodedOffer.length > negotiatedPlaintextLimit) {
            throw new SyncTransferException(
                    SyncProtocol.ERR_INVALID_MANIFEST,
                    "Transfer offer exceeds peer negotiated frame limit ("
                            + encodedOffer.length + " > " + negotiatedPlaintextLimit + " bytes)");
        }
        if (!wallpaperDir.isDirectory() || Files.isSymbolicLink(wallpaperDir.toPath())) {
            throw new SyncTransferException(SyncProtocol.ERR_IO, "Source wallpaper directory unavailable");
        }

        SyncTransport transport = session.transport();
        Socket socket = session.socket();
        int previousTimeout = 0;
        boolean hasPreviousTimeout = false;
        if (socket != null) {
            try {
                previousTimeout = socket.getSoTimeout();
                hasPreviousTimeout = true;
            } catch (IOException ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
        }

        int acceptTimeoutMs = effectiveControlTimeoutMs(
                effectiveTimeouts.acceptTimeoutMs(), MAX_CONTROL_ACCEPT_TIMEOUT_MS, offer.totalBytes());
        int resultTimeoutMs = effectiveControlTimeoutMs(
                effectiveTimeouts.resultTimeoutMs(), MAX_CONTROL_RESULT_TIMEOUT_MS, offer.totalBytes());
        int streamIdleTimeoutMs = effectiveTimeouts.streamIdleTimeoutMs();

        try {
            SyncProtocol.TransferAccept accept;
            try {
                checkCancelled(cancelled);
                WriteWatchdog offerWatchdog = WriteWatchdog.start(socket, streamIdleTimeoutMs);
                try {
                    transport.writeFrame(SyncProtocol.TYPE_TRANSFER_OFFER, encodedOffer);
                    offerWatchdog.markProgress();
                    if (!offerWatchdog.disarm()) {
                        throw new SocketTimeoutException("Timed out sending transfer offer");
                    }
                } catch (IOException writeErr) {
                    boolean timedOut = !offerWatchdog.disarm();
                    if (timedOut) {
                        throw new SocketTimeoutException("Timed out sending transfer offer");
                    }
                    if (isCancelled(cancelled)) {
                        throw new SyncTransferException(
                                SyncProtocol.ERR_CANCELLED, "Transfer cancelled", writeErr);
                    }
                    throw writeErr;
                } finally {
                    offerWatchdog.close();
                }
                accept = awaitAccept(socket, transport, offer.transferId(), acceptTimeoutMs, cancelled);
            } catch (IOException ioError) {
                if (!(ioError instanceof SyncTransferException) && isCancelled(cancelled)) {
                    throw new SyncTransferException(
                            SyncProtocol.ERR_CANCELLED, "Transfer cancelled", ioError);
                }
                throw ioError;
            }
            if (!accept.accepted()) {
                String code = accept.reason().isEmpty() ? SyncProtocol.ERR_USER_DECLINED : accept.reason();
                throw new SyncTransferException(code, "Peer rejected transfer: " + code);
            }

            Map<Integer, SyncProtocol.ResumePlan> resumeMap = indexResume(accept, offer);
            long completedBytes = 0L;
            for (SyncProtocol.FileEntry entry : offer.files()) {
                SyncProtocol.ResumePlan plan = resumeMap.get(entry.index());
                if (plan != null) {
                    completedBytes += plan.skip() ? entry.size() : plan.offset();
                }
            }
            if (progress != null) {
                progress.onProgress(completedBytes, offer.totalBytes(), "");
            }

            byte[] buffer = new byte[STREAM_BUFFER_SIZE];
            WriteWatchdog streamWatchdog = WriteWatchdog.start(socket, streamIdleTimeoutMs);
            try {
                for (SyncProtocol.FileEntry entry : offer.files()) {
                    checkCancelled(cancelled);
                    SyncProtocol.ResumePlan plan = resumeMap.get(entry.index());
                    if (plan != null && plan.skip()) {
                        continue;
                    }
                    long startOffset = plan == null ? 0L : plan.offset();
                    long remaining = entry.size() - startOffset;
                    File file = SyncManifestBuilder.resolveContainedNoLinks(wallpaperDir, entry.path());
                    if (!file.isFile() || file.length() != entry.size()) {
                        throw new SyncTransferException(
                                SyncProtocol.ERR_IO, "Source file changed during transfer: " + entry.path());
                    }

                    JSONObject header = new JSONObject()
                            .put("transferId", offer.transferId())
                            .put("index", entry.index())
                            .put("offset", startOffset)
                            .put("length", remaining);
                    transport.writeJson(SyncProtocol.TYPE_FILE_HEADER, header);
                    streamWatchdog.markProgress();

                    if (remaining > 0L) {
                        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                            raf.seek(startOffset);
                            long cursor = startOffset;
                            while (cursor < entry.size()) {
                                checkCancelled(cancelled);
                                int toRead = (int) Math.min(buffer.length, entry.size() - cursor);
                                int read = raf.read(buffer, 0, toRead);
                                if (read <= 0) {
                                    throw new SyncTransferException(
                                            SyncProtocol.ERR_IO, "Unexpected EOF reading " + entry.path());
                                }
                                transport.writeFileChunk(entry.index(), cursor, buffer, 0, read);
                                streamWatchdog.markProgress();
                                cursor += read;
                                completedBytes += read;
                                if (progress != null) {
                                    progress.onProgress(completedBytes, offer.totalBytes(), entry.path());
                                }
                            }
                        }
                    }
                }

                checkCancelled(cancelled);
                transport.writeJson(
                        SyncProtocol.TYPE_TRANSFER_COMMIT,
                        new JSONObject().put("transferId", offer.transferId()));
                streamWatchdog.markProgress();
                if (!streamWatchdog.disarm()) {
                    throw new SocketTimeoutException("Timed out sending transfer data");
                }
            } catch (SyncTransferException cancelOrError) {
                streamWatchdog.close();
                if (SyncProtocol.ERR_CANCELLED.equals(cancelOrError.errorCode())) {
                    sendCancelBestEffort(socket, transport, offer.transferId(), "Cancelled by sender");
                }
                throw cancelOrError;
            } catch (IOException ioError) {
                boolean timedOut = !streamWatchdog.disarm();
                if (timedOut) {
                    throw new SocketTimeoutException("Timed out sending transfer data");
                }
                if (isCancelled(cancelled)) {
                    sendCancelBestEffort(socket, transport, offer.transferId(), "Cancelled by sender");
                    throw new SyncTransferException(
                            SyncProtocol.ERR_CANCELLED, "Transfer cancelled", ioError);
                }
                throw ioError;
            } catch (JSONException error) {
                streamWatchdog.close();
                throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "JSON encoding failed", error);
            } finally {
                streamWatchdog.close();
            }

            SyncProtocol.TransferResult result;
            try {
                result = awaitResult(socket, transport, offer.transferId(), resultTimeoutMs, cancelled);
            } catch (IOException ioError) {
                if (!(ioError instanceof SyncTransferException) && isCancelled(cancelled)) {
                    throw new SyncTransferException(
                            SyncProtocol.ERR_CANCELLED, "Transfer cancelled", ioError);
                }
                throw ioError;
            }
            if (!result.ok()) {
                throw new SyncTransferException(
                        result.errorCode().isEmpty() ? SyncProtocol.ERR_IO : result.errorCode(),
                        result.message().isEmpty() ? "Transfer failed on peer" : result.message());
            }
            return result;
        } finally {
            if (socket != null && hasPreviousTimeout && !socket.isClosed()) {
                try {
                    socket.setSoTimeout(previousTimeout);
                } catch (IOException ignored) {
                    // Ignored: optional platform or media state transition failed.
                }
            }
        }
    }

    public static SyncProtocol.TransferResult receiveTransfer(
            SyncHandshake.SyncSession session,
            SyncProtocol.TransferOffer offer,
            File stagingRoot,
            ReceiveDelegate delegate,
            BooleanSupplier cancelled,
            ProgressListener progress) throws IOException {
        return receiveTransfer(
                session, offer, stagingRoot, delegate, () -> true, cancelled, progress, DEFAULT_TIMEOUTS);
    }

    public static SyncProtocol.TransferResult receiveTransfer(
            SyncHandshake.SyncSession session,
            SyncProtocol.TransferOffer offer,
            File stagingRoot,
            ReceiveDelegate delegate,
            BooleanSupplier authorized,
            BooleanSupplier cancelled,
            ProgressListener progress) throws IOException {
        return receiveTransfer(
                session, offer, stagingRoot, delegate, authorized, cancelled, progress, DEFAULT_TIMEOUTS);
    }

    static SyncProtocol.TransferResult receiveTransfer(
            SyncHandshake.SyncSession session,
            SyncProtocol.TransferOffer offer,
            File stagingRoot,
            ReceiveDelegate delegate,
            BooleanSupplier authorized,
            BooleanSupplier cancelled,
            ProgressListener progress,
            Timeouts timeouts) throws IOException {
        if (session == null || offer == null || stagingRoot == null || delegate == null) {
            throw new IllegalArgumentException("Receive arguments must not be null");
        }
        Timeouts effectiveTimeouts = timeouts != null ? timeouts : DEFAULT_TIMEOUTS;
        SyncTransport transport = session.transport();
        Socket socket = session.socket();
        String transferId = (offer.transferId() == null) ? "" : offer.transferId();

        try {
            SyncProtocol.validateOffer(offer);
        } catch (IllegalArgumentException invalid) {
            sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_INVALID_MANIFEST);
            throw new SyncTransferException(
                    SyncProtocol.ERR_INVALID_MANIFEST, invalid.getMessage(), invalid);
        }

        BooleanSupplier effectiveAuth = authorized != null ? authorized : () -> true;
        if (!effectiveAuth.getAsBoolean()) {
            sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_AUTH_FAILED);
            throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
        }

        String lease = acquireTransferLease(stagingRoot, transferId);
        if (lease == null) {
            sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_BUSY);
            throw new SyncTransferException(SyncProtocol.ERR_BUSY, "Transfer ID already active");
        }

        int previousTimeout = 0;
        boolean hasPreviousTimeout = false;
        if (socket != null) {
            try {
                previousTimeout = socket.getSoTimeout();
                hasPreviousTimeout = true;
            } catch (IOException ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
        }

        int streamIdleTimeoutMs = effectiveTimeouts.streamIdleTimeoutMs();
        try {
            if (socket != null && streamIdleTimeoutMs > 0) {
                socket.setSoTimeout(streamIdleTimeoutMs);
            }
            boolean rootReady;
            synchronized (STAGING_LOCK) {
                rootReady = !Files.isSymbolicLink(stagingRoot.toPath())
                        && (stagingRoot.isDirectory() || stagingRoot.mkdirs());
            }
            if (!rootReady) {
                sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_IO);
                throw new SyncTransferException(SyncProtocol.ERR_IO, "Unable to prepare staging root");
            }

            String canonicalTransferId = SyncProtocol.canonicalTransferId(transferId);
            File stagedDir = new File(stagingRoot, canonicalTransferId);
            File sidecarFile = new File(stagingRoot, canonicalTransferId + ".meta.json");
            if (Files.isSymbolicLink(stagedDir.toPath())) {
                sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_IO);
                throw new SyncTransferException(SyncProtocol.ERR_IO, "Staged transfer directory is a symlink");
            }
            String manifestFingerprint = SyncCrypto.manifestFingerprint(offer);
            String senderDeviceId = session.remotePeer().deviceId();
            if (stagedDir.exists()) {
                if (!matchesStageSidecar(sidecarFile, senderDeviceId, manifestFingerprint)) {
                    deleteStageAndSidecar(stagedDir, sidecarFile);
                }
            }

            SyncProtocol.TransferAccept accept = delegate.onOffer(session.remotePeer(), offer);
            if (accept == null || !accept.accepted()) {
                String reason = accept == null || accept.reason().isEmpty()
                        ? SyncProtocol.ERR_USER_DECLINED : accept.reason();
                if (!effectiveAuth.getAsBoolean()) {
                    reason = SyncProtocol.ERR_AUTH_FAILED;
                }
                if (SyncProtocol.ERR_AUTH_FAILED.equals(reason)
                        || SyncProtocol.ERR_CANCELLED.equals(reason)) {
                    deleteStageAndSidecar(stagedDir, sidecarFile);
                }
                sendRejectBestEffort(socket, transport, transferId, reason);
                throw new SyncTransferException(reason, "Transfer rejected: " + reason);
            }

            BooleanSupplier delegateCancel = delegate.cancelChecker(transferId);
            BooleanSupplier pureCancel = () -> isCancelled(cancelled) || isCancelled(delegateCancel);
            boolean didInvokeCommit = false;
            boolean commitSucceeded = false;

            try {
                if (!effectiveAuth.getAsBoolean()) {
                    deleteStageAndSidecar(stagedDir, sidecarFile);
                    sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_AUTH_FAILED);
                    throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
                }
                if (isCancelled(pureCancel)) {
                    deleteStageAndSidecar(stagedDir, sidecarFile);
                    sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_CANCELLED);
                    throw new SyncTransferException(SyncProtocol.ERR_CANCELLED, "Transfer cancelled");
                }

                delegate.onReceiveSession(transferId, session);
                Map<Integer, SyncProtocol.ResumePlan> resumeMap;
                try {
                    resumeMap = indexResume(accept, offer);
                } catch (SyncTransferException invalidPlan) {
                    sendRejectBestEffort(socket, transport, transferId, invalidPlan.errorCode());
                    throw invalidPlan;
                }

                long bytesNeeded = 0L;
                long bytesAlreadyPresent = 0L;
                for (SyncProtocol.FileEntry entry : offer.files()) {
                    SyncProtocol.ResumePlan plan = resumeMap.get(entry.index());
                    if (plan == null) {
                        bytesNeeded += entry.size();
                    } else if (plan.skip()) {
                        // Skipped files are copied from existingDir into stagedDir before commit,
                        // so they still consume disk space in stagingRoot.
                        bytesNeeded += entry.size();
                        bytesAlreadyPresent += entry.size();
                    } else {
                        bytesNeeded += (entry.size() - plan.offset());
                        bytesAlreadyPresent += plan.offset();
                    }
                }

                long usable = usableSpaceBytes(stagingRoot);
                if (usable > 0L && usable < bytesNeeded + MIN_FREE_SPACE_BUFFER_BYTES) {
                    sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_INSUFFICIENT_SPACE);
                    throw new SyncTransferException(
                            SyncProtocol.ERR_INSUFFICIENT_SPACE, "Insufficient storage space");
                }

                if (Files.isSymbolicLink(stagedDir.toPath())
                        || (!stagedDir.isDirectory() && !stagedDir.mkdirs())) {
                    sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_IO);
                    throw new SyncTransferException(
                            SyncProtocol.ERR_IO, "Unable to create transfer staging dir");
                }
                writeStageSidecarBestEffort(sidecarFile, senderDeviceId, manifestFingerprint);
                touchDirectoryQuietly(stagedDir);

                try {
                    File existingDir = delegate.existingDirectory(offer);
                    prepareSkippedFiles(offer, resumeMap, existingDir, stagedDir, effectiveAuth, pureCancel);
                } catch (SyncTransferException copyError) {
                    if (SyncProtocol.ERR_CANCELLED.equals(copyError.errorCode())
                            || SyncProtocol.ERR_AUTH_FAILED.equals(copyError.errorCode())) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                    }
                    sendRejectBestEffort(socket, transport, transferId, copyError.errorCode());
                    throw copyError;
                } catch (Exception copyError) {
                    if (!effectiveAuth.getAsBoolean()) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_AUTH_FAILED);
                        throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked", copyError);
                    }
                    if (isCancelled(pureCancel)) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_CANCELLED);
                        throw new SyncTransferException(SyncProtocol.ERR_CANCELLED, "Transfer cancelled", copyError);
                    }
                    sendRejectBestEffort(socket, transport, transferId, SyncProtocol.ERR_IO);
                    throw new SyncTransferException(SyncProtocol.ERR_IO,
                            "Failed to copy deduplicated files: " + copyError.getMessage(), copyError);
                }

                try {
                    checkAuthorizedOrCancelled(effectiveAuth, pureCancel);
                    writeJsonWithWatchdog(
                            socket,
                            transport,
                            SyncProtocol.TYPE_TRANSFER_ACCEPT,
                            accept.toJson(),
                            streamIdleTimeoutMs,
                            "Timed out sending TRANSFER_ACCEPT");
                } catch (SyncTransferException authOrCancel) {
                    deleteStageAndSidecar(stagedDir, sidecarFile);
                    sendRejectBestEffort(socket, transport, transferId, authOrCancel.errorCode());
                    throw authOrCancel;
                } catch (JSONException error) {
                    throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Failed to send accept", error);
                } catch (IOException ioError) {
                    if (!effectiveAuth.getAsBoolean()) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked", ioError);
                    }
                    if (isCancelled(pureCancel)) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        throw new SyncTransferException(SyncProtocol.ERR_CANCELLED, "Transfer cancelled", ioError);
                    }
                    throw ioError;
                }

                if (progress != null) {
                    progress.onProgress(bytesAlreadyPresent, offer.totalBytes(), "");
                }

                boolean[] completedFiles = new boolean[offer.files().size()];
                for (SyncProtocol.FileEntry entry : offer.files()) {
                    SyncProtocol.ResumePlan plan = resumeMap.get(entry.index());
                    if (plan != null && (plan.skip() || plan.offset() == entry.size())) {
                        completedFiles[entry.index()] = true;
                    }
                }

                int activeIndex = -1;
                long activeCursor = 0L;
                long activeExpectedEnd = 0L;
                RandomAccessFile activeRaf = null;
                long totalProgress = bytesAlreadyPresent;

                try {
                    long streamTimeoutNanos = streamIdleTimeoutMs > 0
                            ? TimeUnit.MILLISECONDS.toNanos(streamIdleTimeoutMs) : 0L;
                    long progressDeadlineNanos = streamTimeoutNanos > 0L
                            ? System.nanoTime() + streamTimeoutNanos : 0L;
                    int idlePings = 0;

                    while (true) {
                        checkAuthorizedOrCancelled(effectiveAuth, pureCancel);
                        applyDeadlineTimeout(socket, progressDeadlineNanos, "Timed out waiting for transfer data");
                        SyncTransport.Frame frame = transport.readFrame();
                        byte type = frame.type();
                        if (type == SyncProtocol.TYPE_PING) {
                            if (++idlePings > MAX_IDLE_PINGS) {
                                throw new SocketTimeoutException("Too many idle pings without transfer progress");
                            }
                            replyPong(socket, transport, frame.json(), streamIdleTimeoutMs);
                            continue;
                        }
                        idlePings = 0;
                        if (streamTimeoutNanos > 0L) {
                            progressDeadlineNanos = System.nanoTime() + streamTimeoutNanos;
                        }
                        if (type == SyncProtocol.TYPE_TRANSFER_CANCEL) {
                            closeQuietly(activeRaf);
                            activeRaf = null;
                            deleteStageAndSidecar(stagedDir, sidecarFile);
                            throw new SyncTransferException(
                                    SyncProtocol.ERR_CANCELLED, "Transfer cancelled by sender");
                        }
                        if (type == SyncProtocol.TYPE_FILE_HEADER) {
                            if (activeIndex != -1) {
                                throw new SyncTransferException(
                                        SyncProtocol.ERR_PROTOCOL,
                                        "Received FILE_HEADER before previous file finished");
                            }
                            JSONObject hdr = frame.json();
                            String hdrTransferId = SyncProtocol.optNonNullString(hdr, "transferId", "");
                            if (!matchesTransferId(canonicalTransferId, hdrTransferId)) {
                                throw new SyncTransferException(
                                        SyncProtocol.ERR_PROTOCOL, "Mismatched transferId");
                            }
                            int index = hdr.getInt("index");
                            long offset = hdr.getLong("offset");
                            long length = hdr.getLong("length");
                            if (index < 0 || index >= offer.files().size()) {
                                throw new SyncTransferException(
                                        SyncProtocol.ERR_PROTOCOL, "Invalid file index: " + index);
                            }
                            SyncProtocol.FileEntry entry = offer.files().get(index);
                            SyncProtocol.ResumePlan plan = resumeMap.get(index);
                            long expectedOffset = plan == null ? 0L : plan.offset();
                            if (plan != null && plan.skip()) {
                                throw new SyncTransferException(
                                        SyncProtocol.ERR_PROTOCOL, "Sender wrote skipped file");
                            }
                            if (offset != expectedOffset || length < 0L || offset + length != entry.size()) {
                                throw new SyncTransferException(
                                        SyncProtocol.ERR_PROTOCOL, "Invalid file offset/length");
                            }

                            File target = prepareTargetFileNoLinks(stagedDir, entry.path());
                            if (length == 0L) {
                                if (offset == 0L) {
                                    try (RandomAccessFile empty = new RandomAccessFile(target, "rw")) {
                                        empty.setLength(0L);
                                    }
                                } else if (!target.isFile() || target.length() != entry.size()) {
                                    throw new SyncTransferException(
                                            SyncProtocol.ERR_IO, "Staged file missing for offset");
                                }
                                completedFiles[index] = true;
                                touchDirectoryQuietly(stagedDir);
                                continue;
                            }

                            activeRaf = new RandomAccessFile(target, "rw");
                            if (offset == 0L) {
                                activeRaf.setLength(0L);
                            } else {
                                if (activeRaf.length() < offset) {
                                    throw new SyncTransferException(
                                            SyncProtocol.ERR_IO, "Staged file shorter than resume offset");
                                }
                                activeRaf.setLength(offset);
                                activeRaf.seek(offset);
                            }
                            activeIndex = index;
                            activeCursor = offset;
                            activeExpectedEnd = entry.size();
                            continue;
                        }
                        if (type == SyncProtocol.TYPE_FILE_CHUNK) {
                            if (activeIndex == -1 || activeRaf == null) {
                                throw new SyncTransferException(
                                        SyncProtocol.ERR_PROTOCOL, "FILE_CHUNK without active FILE_HEADER");
                            }
                            SyncTransport.FileChunk chunk = SyncTransport.parseFileChunk(frame.payload());
                            if (chunk.fileIndex() != activeIndex || chunk.offset() != activeCursor
                                    || activeCursor + chunk.data().length > activeExpectedEnd) {
                                throw new SyncTransferException(
                                        SyncProtocol.ERR_PROTOCOL, "Unexpected chunk index, offset, or bounds");
                            }
                            activeRaf.write(chunk.data());
                            activeCursor += chunk.data().length;
                            totalProgress += chunk.data().length;
                            if (progress != null) {
                                progress.onProgress(
                                        totalProgress,
                                        offer.totalBytes(),
                                        offer.files().get(activeIndex).path());
                            }
                            if (activeCursor == activeExpectedEnd) {
                                activeRaf.getFD().sync();
                                activeRaf.close();
                                activeRaf = null;
                                completedFiles[activeIndex] = true;
                                activeIndex = -1;
                                touchDirectoryQuietly(stagedDir);
                            }
                            continue;
                        }
                        if (type == SyncProtocol.TYPE_TRANSFER_COMMIT) {
                            if (activeIndex != -1) {
                                throw new SyncTransferException(
                                        SyncProtocol.ERR_PROTOCOL,
                                        "TRANSFER_COMMIT while file still streaming");
                            }
                            JSONObject commit = frame.json();
                            String commitTransferId = SyncProtocol.optNonNullString(commit, "transferId", "");
                            if (!matchesTransferId(canonicalTransferId, commitTransferId)) {
                                throw new SyncTransferException(
                                        SyncProtocol.ERR_PROTOCOL, "Mismatched commit transferId");
                            }
                            for (int i = 0; i < completedFiles.length; i++) {
                                if (!completedFiles[i]) {
                                    throw new SyncTransferException(
                                            SyncProtocol.ERR_PROTOCOL,
                                            "Missing file before commit: " + offer.files().get(i).path());
                                }
                            }
                            break;
                        }
                        throw new SyncTransferException(
                                SyncProtocol.ERR_PROTOCOL,
                                "Unexpected frame during transfer: 0x" + Integer.toHexString(type & 0xFF));
                    }

                    verifyStagedIntegrity(offer, stagedDir, effectiveAuth, pureCancel);
                    checkAuthorizedOrCancelled(effectiveAuth, pureCancel);
                    didInvokeCommit = true;
                    String savedId = delegate.onCommit(
                            session.remotePeer(), offer, stagedDir, effectiveAuth, pureCancel);
                    commitSucceeded = true;
                    deleteStageAndSidecar(stagedDir, sidecarFile);

                    SyncProtocol.TransferResult result = new SyncProtocol.TransferResult(
                            transferId, true, savedId, "", "");
                    writeJsonWithWatchdog(
                            socket,
                            transport,
                            SyncProtocol.TYPE_TRANSFER_RESULT,
                            result.toJson(),
                            streamIdleTimeoutMs,
                            "Timed out sending TRANSFER_RESULT");
                    return result;
                } catch (SyncTransferException error) {
                    closeQuietly(activeRaf);
                    if (commitSucceeded) {
                        throw error;
                    }
                    if (!effectiveAuth.getAsBoolean()
                            && !SyncProtocol.ERR_AUTH_FAILED.equals(error.errorCode())) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        sendResultErrorBestEffort(
                                socket, transport, transferId, SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
                        throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked", error);
                    }
                    if (SyncProtocol.ERR_CHECKSUM_MISMATCH.equals(error.errorCode())
                            || SyncProtocol.ERR_CANCELLED.equals(error.errorCode())
                            || SyncProtocol.ERR_AUTH_FAILED.equals(error.errorCode())
                            || SyncProtocol.ERR_INVALID_MANIFEST.equals(error.errorCode())) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                    } else {
                        touchDirectoryQuietly(stagedDir);
                    }
                    sendResultErrorBestEffort(socket, transport, transferId, error.errorCode(), error.getMessage());
                    throw error;
                } catch (JSONException error) {
                    closeQuietly(activeRaf);
                    if (commitSucceeded) {
                        throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Protocol JSON error", error);
                    }
                    sendResultErrorBestEffort(
                            socket, transport, transferId, SyncProtocol.ERR_PROTOCOL, error.getMessage());
                    throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Protocol JSON error", error);
                } catch (Exception error) {
                    closeQuietly(activeRaf);
                    if (commitSucceeded) {
                        if (error instanceof IOException io) {
                            throw io;
                        }
                        throw new SyncTransferException(SyncProtocol.ERR_IO, error.getMessage(), error);
                    }
                    if (!effectiveAuth.getAsBoolean()) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        sendResultErrorBestEffort(
                                socket, transport, transferId, SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
                        throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked", error);
                    }
                    if (isCancelled(pureCancel)) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        sendResultErrorBestEffort(
                                socket, transport, transferId, SyncProtocol.ERR_CANCELLED, "Transfer cancelled");
                        throw new SyncTransferException(
                                SyncProtocol.ERR_CANCELLED, "Transfer cancelled", error);
                    }
                    touchDirectoryQuietly(stagedDir);
                    sendResultErrorBestEffort(socket, transport, transferId, SyncProtocol.ERR_IO, error.getMessage());
                    if (error instanceof IOException io) {
                        throw io;
                    }
                    throw new SyncTransferException(SyncProtocol.ERR_IO, error.getMessage(), error);
                }
            } catch (IOException error) {
                if (!didInvokeCommit) {
                    IOException reported = error;
                    if (!(error instanceof SyncTransferException)) {
                        if (!effectiveAuth.getAsBoolean()) {
                            deleteStageAndSidecar(stagedDir, sidecarFile);
                            reported = new SyncTransferException(
                                    SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked", error);
                        } else if (isCancelled(pureCancel)) {
                            deleteStageAndSidecar(stagedDir, sidecarFile);
                            reported = new SyncTransferException(
                                    SyncProtocol.ERR_CANCELLED, "Transfer cancelled", error);
                        }
                    }
                    delegate.onTransferAborted(transferId, reported);
                    throw reported;
                }
                throw error;
            } catch (RuntimeException error) {
                if (!didInvokeCommit) {
                    Exception reported = error;
                    if (!effectiveAuth.getAsBoolean()) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        reported = new SyncTransferException(
                                SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked", error);
                    } else if (isCancelled(pureCancel)) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        reported = new SyncTransferException(
                                SyncProtocol.ERR_CANCELLED, "Transfer cancelled", error);
                    }
                    delegate.onTransferAborted(transferId, reported);
                }
                throw error;
            }
        } finally {
            if (socket != null && hasPreviousTimeout && !socket.isClosed()) {
                try {
                    socket.setSoTimeout(previousTimeout);
                } catch (IOException ignored) {
                    // Ignored: optional platform or media state transition failed.
                }
            }
            releaseTransferLease(lease);
        }
    }

    private static SyncProtocol.TransferAccept awaitAccept(
            Socket socket,
            SyncTransport transport,
            String transferId,
            int timeoutMs,
            BooleanSupplier cancelled) throws IOException {
        String canonicalTransferId = SyncProtocol.canonicalTransferId(transferId);
        long deadlineNanos = timeoutMs > 0
                ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs) : 0L;
        int idlePings = 0;
        while (true) {
            checkCancelled(cancelled);
            applyDeadlineTimeout(socket, deadlineNanos, "Timed out waiting for TRANSFER_ACCEPT");
            SyncTransport.Frame frame = transport.readFrame();
            if (frame.type() == SyncProtocol.TYPE_PING) {
                if (++idlePings > MAX_IDLE_PINGS) {
                    throw new SocketTimeoutException("Too many pings while waiting for TRANSFER_ACCEPT");
                }
                replyPong(socket, transport, frame.json(), timeoutMs);
                continue;
            }
            if (frame.type() == SyncProtocol.TYPE_TRANSFER_CANCEL) {
                throw new SyncTransferException(SyncProtocol.ERR_CANCELLED, "Cancelled by peer");
            }
            if (frame.type() != SyncProtocol.TYPE_TRANSFER_ACCEPT) {
                throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL,
                        "Expected TRANSFER_ACCEPT, got 0x" + Integer.toHexString(frame.type() & 0xFF));
            }
            try {
                SyncProtocol.TransferAccept accept = SyncProtocol.TransferAccept.fromJson(frame.json());
                if (!matchesTransferId(canonicalTransferId, accept.transferId())) {
                    throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Mismatched accept transferId");
                }
                return accept;
            } catch (JSONException error) {
                throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Malformed TRANSFER_ACCEPT", error);
            }
        }
    }

    private static SyncProtocol.TransferResult awaitResult(
            Socket socket,
            SyncTransport transport,
            String transferId,
            int timeoutMs,
            BooleanSupplier cancelled) throws IOException {
        String canonicalTransferId = SyncProtocol.canonicalTransferId(transferId);
        long deadlineNanos = timeoutMs > 0
                ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs) : 0L;
        int idlePings = 0;
        while (true) {
            checkCancelled(cancelled);
            applyDeadlineTimeout(socket, deadlineNanos, "Timed out waiting for TRANSFER_RESULT");
            SyncTransport.Frame frame = transport.readFrame();
            if (frame.type() == SyncProtocol.TYPE_PING) {
                if (++idlePings > MAX_IDLE_PINGS) {
                    throw new SocketTimeoutException("Too many pings while waiting for TRANSFER_RESULT");
                }
                replyPong(socket, transport, frame.json(), timeoutMs);
                continue;
            }
            if (frame.type() == SyncProtocol.TYPE_TRANSFER_CANCEL) {
                throw new SyncTransferException(SyncProtocol.ERR_CANCELLED, "Cancelled by peer");
            }
            if (frame.type() != SyncProtocol.TYPE_TRANSFER_RESULT) {
                throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL,
                        "Expected TRANSFER_RESULT, got 0x" + Integer.toHexString(frame.type() & 0xFF));
            }
            try {
                SyncProtocol.TransferResult result = SyncProtocol.TransferResult.fromJson(frame.json());
                if (!matchesTransferId(canonicalTransferId, result.transferId())) {
                    throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Mismatched result transferId");
                }
                return result;
            } catch (JSONException error) {
                throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Malformed TRANSFER_RESULT", error);
            }
        }
    }

    private static Map<Integer, SyncProtocol.ResumePlan> indexResume(
            SyncProtocol.TransferAccept accept, SyncProtocol.TransferOffer offer)
            throws SyncTransferException {
        Map<Integer, SyncProtocol.ResumePlan> map = new HashMap<>();
        if (accept.resume() == null) {
            return map;
        }
        for (SyncProtocol.ResumePlan plan : accept.resume()) {
            if (plan.index() < 0 || plan.index() >= offer.files().size()) {
                throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Resume index out of bounds");
            }
            SyncProtocol.FileEntry entry = offer.files().get(plan.index());
            if (plan.offset() < 0L || plan.offset() > entry.size()) {
                throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Resume offset out of bounds");
            }
            map.put(plan.index(), plan);
        }
        return map;
    }

    private static void prepareSkippedFiles(
            SyncProtocol.TransferOffer offer,
            Map<Integer, SyncProtocol.ResumePlan> resumeMap,
            File existingDir,
            File stagedDir,
            BooleanSupplier authorized,
            BooleanSupplier cancelled) throws Exception {
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        for (SyncProtocol.FileEntry entry : offer.files()) {
            checkAuthorizedOrCancelled(authorized, cancelled);
            SyncProtocol.ResumePlan plan = resumeMap.get(entry.index());
            if (plan == null || !plan.skip()) {
                continue;
            }
            if (existingDir == null || !existingDir.isDirectory()) {
                throw new IOException("No existing directory available for skipped file: " + entry.path());
            }
            File src = SyncManifestBuilder.resolveContainedNoLinks(existingDir, entry.path());
            File dst = prepareTargetFileNoLinks(stagedDir, entry.path());
            if (!src.isFile() || src.length() != entry.size()) {
                throw new IOException("Existing file unavailable for skip: " + entry.path());
            }
            try (InputStream in = Files.newInputStream(src.toPath());
                 OutputStream out = Files.newOutputStream(dst.toPath())) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    checkAuthorizedOrCancelled(authorized, cancelled);
                    if (n > 0) {
                        out.write(buffer, 0, n);
                    }
                }
            }
        }
    }

    private static void verifyStagedIntegrity(
            SyncProtocol.TransferOffer offer,
            File stagedDir,
            BooleanSupplier authorized,
            BooleanSupplier cancelled) throws Exception {
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        Set<String> expectedExact = new HashSet<>(offer.files().size() * 2);
        Set<String> expectedLower = new HashSet<>(offer.files().size() * 2);
        String projectJsonPath = "project.json";
        for (SyncProtocol.FileEntry entry : offer.files()) {
            checkAuthorizedOrCancelled(authorized, cancelled);
            expectedExact.add(entry.path());
            String lower = entry.path().toLowerCase(Locale.ROOT);
            expectedLower.add(lower);
            if ("project.json".equals(lower)) {
                projectJsonPath = entry.path();
            }
            File staged = SyncManifestBuilder.resolveContainedNoLinks(stagedDir, entry.path());
            if (!staged.isFile() || staged.length() != entry.size()) {
                throw new SyncTransferException(
                        SyncProtocol.ERR_CHECKSUM_MISMATCH,
                        "Staged file size mismatch for " + entry.path());
            }
            String actualHash = sha256File(staged, buffer, authorized, cancelled);
            if (!entry.sha256().equals(actualHash)) {
                throw new SyncTransferException(
                        SyncProtocol.ERR_CHECKSUM_MISMATCH,
                        "SHA-256 mismatch for " + entry.path());
            }
        }
        Path stagedRoot = stagedDir.toPath();
        Set<String> seenLower = new HashSet<>(offer.files().size() * 2);
        int[] visitedFiles = {0};
        Files.walkFileTree(stagedRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                checkAuthorizedOrCancelled(authorized, cancelled);
                if (Files.isSymbolicLink(dir)) {
                    throw new SyncTransferException(
                            SyncProtocol.ERR_INVALID_MANIFEST, "Symbolic link not allowed in staging");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                checkAuthorizedOrCancelled(authorized, cancelled);
                if (Files.isSymbolicLink(file)) {
                    throw new SyncTransferException(
                            SyncProtocol.ERR_INVALID_MANIFEST, "Symbolic link not allowed in staging");
                }
                if (!attrs.isRegularFile()) {
                    throw new SyncTransferException(
                            SyncProtocol.ERR_INVALID_MANIFEST, "Unsupported special file in staging");
                }
                String rel = stagedRoot.relativize(file).toString().replace(File.separatorChar, '/');
                String relLower = rel.toLowerCase(Locale.ROOT);
                if (!expectedExact.contains(rel)
                        || !expectedLower.contains(relLower)
                        || !seenLower.add(relLower)) {
                    throw new SyncTransferException(
                            SyncProtocol.ERR_INVALID_MANIFEST,
                            "Unexpected file in staging directory: " + rel);
                }
                visitedFiles[0]++;
                return FileVisitResult.CONTINUE;
            }
        });
        if (visitedFiles[0] != offer.files().size()) {
            throw new SyncTransferException(
                    SyncProtocol.ERR_INVALID_MANIFEST,
                    "Staged file count mismatch (" + visitedFiles[0] + " != " + offer.files().size() + ")");
        }
        File projectFile = SyncManifestBuilder.resolveContainedNoLinks(stagedDir, projectJsonPath);
        final JSONObject project;
        try {
            project = SyncManifestBuilder.parseProjectJson(Files.readAllBytes(projectFile.toPath()));
        } catch (JSONException error) {
            throw new SyncTransferException(SyncProtocol.ERR_INVALID_MANIFEST, "Invalid project.json", error);
        }
        if (SyncManifestBuilder.hasExternalDependency(project)) {
            throw new SyncTransferException(
                    SyncProtocol.ERR_INVALID_MANIFEST,
                    "Unmaterialized preset/dependent wallpaper cannot be transferred directly");
        }
        try {
            SyncManifestBuilder.validatePreviewPath(stagedDir, project);
        } catch (IOException invalidPreview) {
            throw new SyncTransferException(
                    SyncProtocol.ERR_INVALID_MANIFEST, invalidPreview.getMessage(), invalidPreview);
        }
    }

    private static File prepareTargetFileNoLinks(File stagedRoot, String relativePath)
            throws IOException {
        if (!SyncProtocol.isSafeRelativePath(relativePath)
                || Files.isSymbolicLink(stagedRoot.toPath())) {
            throw new IOException("Unsafe staged target path: " + relativePath);
        }
        String[] parts = relativePath.split("/");
        File current = stagedRoot;
        for (int i = 0; i < parts.length - 1; i++) {
            current = new File(current, parts[i]);
            if (Files.isSymbolicLink(current.toPath())) {
                throw new IOException("Symbolic link directory not allowed in staging");
            }
            if (!current.exists() && !current.mkdir()) {
                if (!current.isDirectory()) {
                    throw new IOException("Failed to create staging directory: " + current.getName());
                }
            } else if (!current.isDirectory()) {
                throw new IOException("File collides with directory in staging: " + parts[i]);
            }
        }
        File target = new File(current, parts[parts.length - 1]);
        if (Files.isSymbolicLink(target.toPath())) {
            throw new IOException("Symbolic link target not allowed in staging");
        }
        return target;
    }

    private static String sha256File(
            File file,
            byte[] buffer,
            BooleanSupplier authorized,
            BooleanSupplier cancelled) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file.toPath())) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                checkAuthorizedOrCancelled(authorized, cancelled);
                if (n > 0) {
                    md.update(buffer, 0, n);
                }
            }
        }
        return SyncCrypto.hexEncode(md.digest());
    }

    private static boolean matchesTransferId(String expectedCanonicalId, String candidate) {
        return candidate != null
                && !candidate.isEmpty()
                && expectedCanonicalId.equals(SyncProtocol.canonicalTransferId(candidate));
    }

    private static void applyDeadlineTimeout(Socket socket, long deadlineNanos, String timeoutMessage)
            throws IOException {
        if (deadlineNanos <= 0L) {
            return;
        }
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new SocketTimeoutException(timeoutMessage);
        }
        if (socket != null) {
            long remainingMs = Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L);
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, remainingMs));
        }
    }

    private static final class WriteWatchdog implements AutoCloseable {
        private static final int STATE_ARMED = 0;
        private static final int STATE_CLOSED = 1;
        private static final int STATE_TIMED_OUT = 2;

        private final AtomicLong lastProgressNanos = new AtomicLong(System.nanoTime());
        private final AtomicInteger state = new AtomicInteger(STATE_ARMED);
        private final ScheduledFuture<?> future;

        private WriteWatchdog(Socket socket, int timeoutMs) {
            if (socket == null || timeoutMs <= 0) {
                this.future = null;
                return;
            }
            long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            long intervalMs = Math.max(25L, Math.min(1_000L, timeoutMs / 4L));
            this.future = WRITE_WATCHDOG.scheduleWithFixedDelay(() -> {
                if (state.get() != STATE_ARMED) {
                    return;
                }
                if (System.nanoTime() - lastProgressNanos.get() >= timeoutNanos) {
                    if (state.compareAndSet(STATE_ARMED, STATE_TIMED_OUT)) {
                        try {
                            socket.close();
                        } catch (IOException ignored) {
                            // Ignored: best-effort cleanup.
                        }
                    }
                }
            }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        }

        static WriteWatchdog start(Socket socket, int timeoutMs) {
            return new WriteWatchdog(socket, timeoutMs);
        }

        void markProgress() {
            lastProgressNanos.set(System.nanoTime());
        }

        /**
         * Atomically disarms the watchdog. Returns {@code true} if disarmed cleanly before
         * timeout, or {@code false} if the watchdog already tripped and closed the socket.
         */
        boolean disarm() {
            boolean disarmedNow = state.compareAndSet(STATE_ARMED, STATE_CLOSED);
            if (future != null) {
                future.cancel(false);
            }
            return disarmedNow || state.get() == STATE_CLOSED;
        }

        @Override
        public void close() {
            disarm();
        }
    }

    // SyncTransferEngine is a pure-Java transport engine unit-tested on JVM without Android Context
    // or StorageManager; File#getUsableSpace() provides the portable preflight space check.
    @SuppressLint("UsableSpace")
    private static long usableSpaceBytes(File dir) {
        return dir.getUsableSpace();
    }

    private static void touchDirectoryQuietly(File dir) {
        if (dir != null && dir.isDirectory() && !Files.isSymbolicLink(dir.toPath())) {
            try {
                dir.setLastModified(System.currentTimeMillis());
            } catch (SecurityException ignored) {
                // Best-effort mtime touch; ignore if the filesystem rejects mtime updates.
            }
        }
    }

    private static void checkAuthorizedOrCancelled(BooleanSupplier authorized, BooleanSupplier cancelled)
            throws SyncTransferException {
        if (authorized != null && !authorized.getAsBoolean()) {
            throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
        }
        checkCancelled(cancelled);
    }

    static void writeJsonWithWatchdog(
            Socket socket,
            SyncTransport transport,
            byte type,
            JSONObject payload,
            int timeoutMs,
            String timeoutMessage) throws IOException {
        WriteWatchdog watchdog = WriteWatchdog.start(socket, timeoutMs);
        try {
            transport.writeJson(type, payload);
            watchdog.markProgress();
            if (!watchdog.disarm()) {
                throw new SocketTimeoutException(timeoutMessage);
            }
        } catch (IOException writeErr) {
            boolean timedOut = !watchdog.disarm();
            if (timedOut) {
                throw new SocketTimeoutException(timeoutMessage);
            }
            throw writeErr;
        } finally {
            watchdog.close();
        }
    }

    private static void replyPong(Socket socket, SyncTransport transport, JSONObject ping, int timeoutMs)
            throws SocketTimeoutException {
        try {
            long ts = ping != null ? ping.optLong("ts", System.currentTimeMillis()) : System.currentTimeMillis();
            int effectiveTimeout = timeoutMs > 0
                    ? Math.min(MAX_PONG_WRITE_TIMEOUT_MS, timeoutMs)
                    : MAX_PONG_WRITE_TIMEOUT_MS;
            writeJsonWithWatchdog(
                    socket,
                    transport,
                    SyncProtocol.TYPE_PONG,
                    new JSONObject().put("ts", ts),
                    effectiveTimeout,
                    "Timed out sending PONG");
        } catch (SocketTimeoutException timeout) {
            throw timeout;
        } catch (IOException | JSONException ignored) {
            // Ignored: best-effort operation.
        }
    }

    private static void sendRejectBestEffort(
            Socket socket, SyncTransport transport, String transferId, String reason) {
        try {
            SyncProtocol.TransferAccept reject = new SyncProtocol.TransferAccept(
                    transferId, false, reason, SyncProtocol.POLICY_REPLACE, List.of());
            writeJsonWithWatchdog(
                    socket,
                    transport,
                    SyncProtocol.TYPE_TRANSFER_ACCEPT,
                    reject.toJson(),
                    BEST_EFFORT_WRITE_TIMEOUT_MS,
                    "Timed out sending transfer reject");
        } catch (IOException | JSONException ignored) {
            // Ignored: best-effort persistence or notification.
        }
    }

    private static void sendCancelBestEffort(
            Socket socket, SyncTransport transport, String transferId, String reason) {
        try {
            writeJsonWithWatchdog(
                    socket,
                    transport,
                    SyncProtocol.TYPE_TRANSFER_CANCEL,
                    new JSONObject().put("transferId", transferId).put("reason", reason),
                    BEST_EFFORT_WRITE_TIMEOUT_MS,
                    "Timed out sending transfer cancel");
        } catch (IOException | JSONException ignored) {
            // Ignored: best-effort persistence or notification.
        }
    }

    private static void sendResultErrorBestEffort(
            Socket socket, SyncTransport transport, String transferId, String errorCode, String message) {
        try {
            SyncProtocol.TransferResult result = new SyncProtocol.TransferResult(
                    transferId, false, "", errorCode, message == null ? "" : message);
            writeJsonWithWatchdog(
                    socket,
                    transport,
                    SyncProtocol.TYPE_TRANSFER_RESULT,
                    result.toJson(),
                    BEST_EFFORT_WRITE_TIMEOUT_MS,
                    "Timed out sending transfer error result");
        } catch (IOException | JSONException ignored) {
            // Ignored: best-effort persistence or notification.
        }
    }

    private static boolean isCancelled(BooleanSupplier cancelled) {
        return (cancelled != null && cancelled.getAsBoolean())
                || Thread.currentThread().isInterrupted();
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws SyncTransferException {
        if (isCancelled(cancelled)) {
            throw new SyncTransferException(SyncProtocol.ERR_CANCELLED, "Transfer cancelled");
        }
    }

    private static void closeQuietly(RandomAccessFile raf) {
        if (raf != null) {
            try {
                raf.close();
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    private static boolean matchesStageSidecar(
            File sidecarFile, String senderDeviceId, String manifestFingerprint) {
        if (!sidecarFile.isFile() || Files.isSymbolicLink(sidecarFile.toPath())) {
            return false;
        }
        try {
            String raw = new String(Files.readAllBytes(sidecarFile.toPath()), StandardCharsets.UTF_8);
            JSONObject obj = new JSONObject(raw);
            return senderDeviceId.equals(obj.optString("senderDeviceId", ""))
                    && manifestFingerprint.equals(obj.optString("manifestFingerprint", ""));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void writeStageSidecarBestEffort(
            File sidecarFile, String senderDeviceId, String manifestFingerprint) {
        try {
            byte[] payload = new JSONObject()
                    .put("senderDeviceId", senderDeviceId)
                    .put("manifestFingerprint", manifestFingerprint)
                    .toString()
                    .getBytes(StandardCharsets.UTF_8);
            Files.write(sidecarFile.toPath(), payload);
        } catch (Exception ignored) {
            // Ignored: best-effort persistence or notification.
        }
    }

    private static void deleteStageAndSidecar(File stagedDir, File sidecarFile) {
        deleteTreeQuietly(stagedDir);
        if (sidecarFile != null) {
            try {
                Files.deleteIfExists(sidecarFile.toPath());
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    private static void deleteTreeQuietly(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (Files.isSymbolicLink(file.toPath())) {
            try {
                Files.deleteIfExists(file.toPath());
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteTreeQuietly(child);
            }
        }
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
            // Ignored: best-effort cleanup.
        }
    }
}
