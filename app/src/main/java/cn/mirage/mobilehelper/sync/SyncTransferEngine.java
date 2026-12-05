package cn.mirage.mobilehelper.sync;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Bidirectional streaming directory transfer engine for Mirage Sync Protocol v2.
 * Supports SHA-256 verification, existing-file deduplication, and mid-file byte-offset resume.
 */
public final class SyncTransferEngine {
    private static final long MIN_FREE_SPACE_BUFFER_BYTES = 32L * 1024L * 1024L;
    private static final int STREAM_BUFFER_SIZE = SyncProtocol.DEFAULT_CHUNK_SIZE;
    private static final Set<String> ACTIVE_TRANSFERS = ConcurrentHashMap.newKeySet();

    private static String acquireTransferLease(File stagingRoot, String transferId) {
        String rootKey;
        try {
            rootKey = stagingRoot.getCanonicalPath();
        } catch (IOException ignored) {
            rootKey = stagingRoot.getAbsolutePath();
        }
        String key = rootKey + "\0" + transferId;
        return ACTIVE_TRANSFERS.add(key) ? key : null;
    }

    private static void releaseTransferLease(String key) {
        if (key != null) {
            ACTIVE_TRANSFERS.remove(key);
        }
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
        List<SyncProtocol.ResumePlan> plans = new ArrayList<>(offer.files().size());
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        for (SyncProtocol.FileEntry entry : offer.files()) {
            if (existingDir != null && existingDir.isDirectory()
                    && !Files.isSymbolicLink(existingDir.toPath())) {
                try {
                    File existing = SyncManifestBuilder.resolveContainedNoLinks(existingDir, entry.path());
                    if (existing.isFile() && existing.length() == entry.size()
                            && entry.sha256().equals(sha256File(existing, buffer))) {
                        plans.add(new SyncProtocol.ResumePlan(entry.index(), 0L, true));
                        continue;
                    }
                } catch (Exception ignored) {}
            }
            if (stagingDir != null && stagingDir.isDirectory()
                    && !Files.isSymbolicLink(stagingDir.toPath())) {
                try {
                    File staged = SyncManifestBuilder.resolveContainedNoLinks(stagingDir, entry.path());
                    if (staged.isFile()) {
                        long len = staged.length();
                        if (len > 0L && len <= entry.size()) {
                            plans.add(new SyncProtocol.ResumePlan(entry.index(), len, false));
                            continue;
                        }
                    }
                } catch (Exception ignored) {}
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
        if (session == null || wallpaperDir == null || offer == null) {
            throw new IllegalArgumentException("Send arguments must not be null");
        }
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
        checkCancelled(cancelled);
        transport.writeFrame(SyncProtocol.TYPE_TRANSFER_OFFER, encodedOffer);

        SyncProtocol.TransferAccept accept = awaitAccept(transport, offer.transferId(), cancelled);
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
        } catch (SyncTransferException cancelOrError) {
            if (SyncProtocol.ERR_CANCELLED.equals(cancelOrError.errorCode())) {
                sendCancelBestEffort(transport, offer.transferId(), "Cancelled by sender");
            }
            throw cancelOrError;
        } catch (IOException ioError) {
            if (isCancelled(cancelled)) {
                sendCancelBestEffort(transport, offer.transferId(), "Cancelled by sender");
                throw new SyncTransferException(
                        SyncProtocol.ERR_CANCELLED, "Transfer cancelled", ioError);
            }
            throw ioError;
        } catch (JSONException error) {
            throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "JSON encoding failed", error);
        }

        SyncProtocol.TransferResult result;
        try {
            result = awaitResult(transport, offer.transferId(), cancelled);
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
    }

    public static SyncProtocol.TransferResult receiveTransfer(
            SyncHandshake.SyncSession session,
            SyncProtocol.TransferOffer offer,
            File stagingRoot,
            ReceiveDelegate delegate,
            BooleanSupplier cancelled,
            ProgressListener progress) throws IOException {
        return receiveTransfer(session, offer, stagingRoot, delegate, () -> true, cancelled, progress);
    }

    public static SyncProtocol.TransferResult receiveTransfer(
            SyncHandshake.SyncSession session,
            SyncProtocol.TransferOffer offer,
            File stagingRoot,
            ReceiveDelegate delegate,
            BooleanSupplier authorized,
            BooleanSupplier cancelled,
            ProgressListener progress) throws IOException {
        if (session == null || offer == null || stagingRoot == null || delegate == null) {
            throw new IllegalArgumentException("Receive arguments must not be null");
        }
        SyncTransport transport = session.transport();
        String transferId = (offer.transferId() == null) ? "" : offer.transferId();

        try {
            SyncProtocol.validateOffer(offer);
        } catch (IllegalArgumentException invalid) {
            sendRejectBestEffort(transport, transferId, SyncProtocol.ERR_INVALID_MANIFEST);
            throw new SyncTransferException(
                    SyncProtocol.ERR_INVALID_MANIFEST, invalid.getMessage(), invalid);
        }

        BooleanSupplier effectiveAuth = authorized != null ? authorized : () -> true;
        if (!effectiveAuth.getAsBoolean()) {
            sendRejectBestEffort(transport, transferId, SyncProtocol.ERR_AUTH_FAILED);
            throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
        }

        String lease = acquireTransferLease(stagingRoot, transferId);
        if (lease == null) {
            sendRejectBestEffort(transport, transferId, SyncProtocol.ERR_BUSY);
            throw new SyncTransferException(SyncProtocol.ERR_BUSY, "Transfer ID already active");
        }

        try {
            if (Files.isSymbolicLink(stagingRoot.toPath())
                    || (!stagingRoot.isDirectory() && !stagingRoot.mkdirs())) {
                sendRejectBestEffort(transport, transferId, SyncProtocol.ERR_IO);
                throw new SyncTransferException(SyncProtocol.ERR_IO, "Unable to prepare staging root");
            }

            File stagedDir = new File(stagingRoot, transferId);
            File sidecarFile = new File(stagingRoot, transferId + ".meta.json");
            if (Files.isSymbolicLink(stagedDir.toPath())) {
                sendRejectBestEffort(transport, transferId, SyncProtocol.ERR_IO);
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
                sendRejectBestEffort(transport, transferId, reason);
                throw new SyncTransferException(reason, "Transfer rejected: " + reason);
            }

            BooleanSupplier delegateCancel = delegate.cancelChecker(transferId);
            BooleanSupplier effectiveCancel = () ->
                    isCancelled(cancelled) || isCancelled(delegateCancel) || !effectiveAuth.getAsBoolean();
            boolean didInvokeCommit = false;

            try {
                if (!effectiveAuth.getAsBoolean()) {
                    sendRejectBestEffort(transport, transferId, SyncProtocol.ERR_AUTH_FAILED);
                    throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
                }

                delegate.onReceiveSession(transferId, session);
                Map<Integer, SyncProtocol.ResumePlan> resumeMap;
                try {
                    resumeMap = indexResume(accept, offer);
                } catch (SyncTransferException invalidPlan) {
                    sendRejectBestEffort(transport, transferId, invalidPlan.errorCode());
                    throw invalidPlan;
                }

                long bytesNeeded = 0L;
                long bytesAlreadyPresent = 0L;
                for (SyncProtocol.FileEntry entry : offer.files()) {
                    SyncProtocol.ResumePlan plan = resumeMap.get(entry.index());
                    if (plan == null) {
                        bytesNeeded += entry.size();
                    } else if (plan.skip()) {
                        bytesAlreadyPresent += entry.size();
                    } else {
                        bytesNeeded += (entry.size() - plan.offset());
                        bytesAlreadyPresent += plan.offset();
                    }
                }

                long usable = stagingRoot.getUsableSpace();
                if (usable > 0L && usable < bytesNeeded + MIN_FREE_SPACE_BUFFER_BYTES) {
                    sendRejectBestEffort(transport, transferId, SyncProtocol.ERR_INSUFFICIENT_SPACE);
                    throw new SyncTransferException(
                            SyncProtocol.ERR_INSUFFICIENT_SPACE, "Insufficient storage space");
                }

                if (Files.isSymbolicLink(stagedDir.toPath())
                        || (!stagedDir.isDirectory() && !stagedDir.mkdirs())) {
                    sendRejectBestEffort(transport, transferId, SyncProtocol.ERR_IO);
                    throw new SyncTransferException(
                            SyncProtocol.ERR_IO, "Unable to create transfer staging dir");
                }
                writeStageSidecarBestEffort(sidecarFile, senderDeviceId, manifestFingerprint);

                try {
                    File existingDir = delegate.existingDirectory(offer);
                    prepareSkippedFiles(offer, resumeMap, existingDir, stagedDir, effectiveCancel);
                } catch (SyncTransferException copyCancelled) {
                    if (SyncProtocol.ERR_CANCELLED.equals(copyCancelled.errorCode())) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                    }
                    sendRejectBestEffort(transport, transferId, copyCancelled.errorCode());
                    throw copyCancelled;
                } catch (Exception copyError) {
                    sendRejectBestEffort(transport, transferId, SyncProtocol.ERR_IO);
                    throw new SyncTransferException(SyncProtocol.ERR_IO,
                            "Failed to copy deduplicated files: " + copyError.getMessage(), copyError);
                }

                try {
                    checkCancelled(effectiveCancel);
                    transport.writeJson(SyncProtocol.TYPE_TRANSFER_ACCEPT, accept.toJson());
                } catch (JSONException error) {
                    throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Failed to send accept", error);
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
                    while (true) {
                        if (!effectiveAuth.getAsBoolean()) {
                            throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
                        }
                        checkCancelled(effectiveCancel);
                        SyncTransport.Frame frame = transport.readFrame();
                        byte type = frame.type();
                        if (type == SyncProtocol.TYPE_PING) {
                            replyPong(transport, frame.json());
                            continue;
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
                            if (!transferId.equals(SyncProtocol.optNonNullString(hdr, "transferId", ""))) {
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
                            if (!transferId.equals(SyncProtocol.optNonNullString(commit, "transferId", ""))) {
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

                    verifyStagedIntegrity(offer, stagedDir, effectiveCancel);
                    if (!effectiveAuth.getAsBoolean()) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
                    }
                    didInvokeCommit = true;
                    String savedId = delegate.onCommit(session.remotePeer(), offer, stagedDir);
                    deleteStageAndSidecar(stagedDir, sidecarFile);

                    SyncProtocol.TransferResult result = new SyncProtocol.TransferResult(
                            transferId, true, savedId, "", "");
                    transport.writeJson(SyncProtocol.TYPE_TRANSFER_RESULT, result.toJson());
                    return result;
                } catch (SyncTransferException error) {
                    closeQuietly(activeRaf);
                    if (SyncProtocol.ERR_CHECKSUM_MISMATCH.equals(error.errorCode())
                            || SyncProtocol.ERR_CANCELLED.equals(error.errorCode())
                            || SyncProtocol.ERR_AUTH_FAILED.equals(error.errorCode())) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                    }
                    sendResultErrorBestEffort(transport, transferId, error.errorCode(), error.getMessage());
                    throw error;
                } catch (JSONException error) {
                    closeQuietly(activeRaf);
                    sendResultErrorBestEffort(
                            transport, transferId, SyncProtocol.ERR_PROTOCOL, error.getMessage());
                    throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Protocol JSON error", error);
                } catch (Exception error) {
                    closeQuietly(activeRaf);
                    if (!didInvokeCommit && !effectiveAuth.getAsBoolean()) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        sendResultErrorBestEffort(
                                transport, transferId, SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked");
                        throw new SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "Peer trust revoked", error);
                    }
                    if (!didInvokeCommit && isCancelled(effectiveCancel)) {
                        deleteStageAndSidecar(stagedDir, sidecarFile);
                        sendResultErrorBestEffort(
                                transport, transferId, SyncProtocol.ERR_CANCELLED, "Transfer cancelled");
                        throw new SyncTransferException(
                                SyncProtocol.ERR_CANCELLED, "Transfer cancelled", error);
                    }
                    sendResultErrorBestEffort(transport, transferId, SyncProtocol.ERR_IO, error.getMessage());
                    if (error instanceof IOException io) throw io;
                    throw new SyncTransferException(SyncProtocol.ERR_IO, error.getMessage(), error);
                }
            } catch (IOException error) {
                if (!didInvokeCommit) {
                    IOException reported = (isCancelled(effectiveCancel)
                            && !(error instanceof SyncTransferException))
                            ? new SyncTransferException(
                                    SyncProtocol.ERR_CANCELLED, "Transfer cancelled", error)
                            : error;
                    delegate.onTransferAborted(transferId, reported);
                    throw reported;
                }
                throw error;
            }
        } finally {
            releaseTransferLease(lease);
        }
    }

    private static SyncProtocol.TransferAccept awaitAccept(
            SyncTransport transport, String transferId, BooleanSupplier cancelled)
            throws IOException {
        while (true) {
            checkCancelled(cancelled);
            SyncTransport.Frame frame = transport.readFrame();
            if (frame.type() == SyncProtocol.TYPE_PING) {
                replyPong(transport, frame.json());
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
                if (!transferId.equals(accept.transferId())) {
                    throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Mismatched accept transferId");
                }
                return accept;
            } catch (JSONException error) {
                throw new SyncTransferException(SyncProtocol.ERR_PROTOCOL, "Malformed TRANSFER_ACCEPT", error);
            }
        }
    }

    private static SyncProtocol.TransferResult awaitResult(
            SyncTransport transport, String transferId, BooleanSupplier cancelled)
            throws IOException {
        while (true) {
            checkCancelled(cancelled);
            SyncTransport.Frame frame = transport.readFrame();
            if (frame.type() == SyncProtocol.TYPE_PING) {
                replyPong(transport, frame.json());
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
                if (!transferId.equals(result.transferId())) {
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
        if (accept.resume() == null) return map;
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
            BooleanSupplier cancelled) throws Exception {
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        for (SyncProtocol.FileEntry entry : offer.files()) {
            SyncProtocol.ResumePlan plan = resumeMap.get(entry.index());
            if (plan == null || !plan.skip()) continue;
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
                    checkCancelled(cancelled);
                    if (n > 0) out.write(buffer, 0, n);
                }
            }
        }
    }

    private static void verifyStagedIntegrity(
            SyncProtocol.TransferOffer offer, File stagedDir, BooleanSupplier cancelled)
            throws Exception {
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        for (SyncProtocol.FileEntry entry : offer.files()) {
            checkCancelled(cancelled);
            File staged = SyncManifestBuilder.resolveContainedNoLinks(stagedDir, entry.path());
            if (!staged.isFile() || staged.length() != entry.size()) {
                throw new SyncTransferException(
                        SyncProtocol.ERR_CHECKSUM_MISMATCH,
                        "Staged file size mismatch for " + entry.path());
            }
            String actualHash = sha256File(staged, buffer);
            if (!entry.sha256().equals(actualHash)) {
                throw new SyncTransferException(
                        SyncProtocol.ERR_CHECKSUM_MISMATCH,
                        "SHA-256 mismatch for " + entry.path());
            }
        }
        File projectFile = SyncManifestBuilder.resolveContainedNoLinks(stagedDir, "project.json");
        SyncManifestBuilder.parseProjectJson(Files.readAllBytes(projectFile.toPath()));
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

    private static String sha256File(File file, byte[] buffer) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file.toPath())) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (n > 0) md.update(buffer, 0, n);
            }
        }
        return SyncCrypto.hexEncode(md.digest());
    }

    private static void replyPong(SyncTransport transport, JSONObject ping) {
        try {
            long ts = ping != null ? ping.optLong("ts", System.currentTimeMillis()) : System.currentTimeMillis();
            transport.writeJson(SyncProtocol.TYPE_PONG, new JSONObject().put("ts", ts));
        } catch (IOException | JSONException ignored) {}
    }

    private static void sendRejectBestEffort(SyncTransport transport, String transferId, String reason) {
        try {
            SyncProtocol.TransferAccept reject = new SyncProtocol.TransferAccept(
                    transferId, false, reason, SyncProtocol.POLICY_REPLACE, List.of());
            transport.writeJson(SyncProtocol.TYPE_TRANSFER_ACCEPT, reject.toJson());
        } catch (IOException | JSONException ignored) {}
    }

    private static void sendCancelBestEffort(SyncTransport transport, String transferId, String reason) {
        try {
            transport.writeJson(SyncProtocol.TYPE_TRANSFER_CANCEL,
                    new JSONObject().put("transferId", transferId).put("reason", reason));
        } catch (IOException | JSONException ignored) {}
    }

    private static void sendResultErrorBestEffort(
            SyncTransport transport, String transferId, String errorCode, String message) {
        try {
            SyncProtocol.TransferResult result = new SyncProtocol.TransferResult(
                    transferId, false, "", errorCode, message == null ? "" : message);
            transport.writeJson(SyncProtocol.TYPE_TRANSFER_RESULT, result.toJson());
        } catch (IOException | JSONException ignored) {}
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
            try { raf.close(); } catch (IOException ignored) {}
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
        } catch (Exception ignored) {}
    }

    private static void deleteStageAndSidecar(File stagedDir, File sidecarFile) {
        deleteTreeQuietly(stagedDir);
        if (sidecarFile != null) {
            try { Files.deleteIfExists(sidecarFile.toPath()); } catch (IOException ignored) {}
        }
    }

    private static void deleteTreeQuietly(File file) {
        if (file == null || !file.exists()) return;
        if (Files.isSymbolicLink(file.toPath())) {
            try { Files.deleteIfExists(file.toPath()); } catch (IOException ignored) {}
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTreeQuietly(child);
        }
        try { Files.deleteIfExists(file.toPath()); } catch (IOException ignored) {}
    }
}
