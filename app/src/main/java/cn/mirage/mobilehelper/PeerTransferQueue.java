package cn.mirage.mobilehelper;

import androidx.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Pure FIFO outbound transfer queue for Mirage Peer Sync with deduplication,
 * prioritization, cancellation, per-peer pruning, and bounded failure history for retries.
 */
final class PeerTransferQueue {
    static final int MAX_FAILED_HISTORY = 20;

    enum EnqueueStatus {
        STARTED,
        QUEUED,
        DUPLICATE
    }

    record EnqueueOutcome(EnqueueStatus status, int queuePosition, String transferId) {}

    record OutboundRequest(
            String transferId,
            String wallpaperId,
            String title,
            long sizeBytes,
            String host,
            int port,
            String targetDeviceId,
            String peerName,
            List<String> targetCapabilities,
            @Nullable String pinIfUntrusted,
            @Nullable Consumer<String> onResult) {

        OutboundRequest {
            transferId = transferId == null || transferId.isEmpty() ? UUID.randomUUID().toString() : transferId;
            wallpaperId = wallpaperId == null ? "" : wallpaperId;
            title = title == null || title.isEmpty() ? wallpaperId : title;
            sizeBytes = Math.max(0L, sizeBytes);
            host = host == null ? "" : host;
            targetDeviceId = targetDeviceId == null ? "" : targetDeviceId;
            peerName = peerName == null || peerName.isEmpty() ? host : peerName;
            targetCapabilities = targetCapabilities == null
                    ? Collections.emptyList()
                    : List.copyOf(targetCapabilities);
        }

        String dedupeKey() {
            String target = !targetDeviceId.isEmpty() ? targetDeviceId : (host + ":" + port);
            return wallpaperId + "@" + target;
        }

        OutboundRequest withFreshTransferId() {
            return new OutboundRequest(
                    UUID.randomUUID().toString(),
                    wallpaperId,
                    title,
                    sizeBytes,
                    host,
                    port,
                    targetDeviceId,
                    peerName,
                    targetCapabilities,
                    pinIfUntrusted,
                    null);
        }
    }

    record FailedTransfer(OutboundRequest request, String errorMessage, long failedAtMs) {}

    @Nullable private OutboundRequest activeOutbound;
    private final ArrayDeque<OutboundRequest> queued = new ArrayDeque<>();
    private final ArrayDeque<FailedTransfer> failed = new ArrayDeque<>();

    EnqueueOutcome enqueue(OutboundRequest request, boolean busy) {
        String key = request.dedupeKey();
        if (hasActiveOrQueuedKey(key)) {
            return new EnqueueOutcome(EnqueueStatus.DUPLICATE, -1, request.transferId());
        }
        removeFailedByKey(key);
        if (!busy && activeOutbound == null) {
            activeOutbound = request;
            return new EnqueueOutcome(EnqueueStatus.STARTED, 0, request.transferId());
        }
        queued.addLast(request);
        return new EnqueueOutcome(EnqueueStatus.QUEUED, queued.size(), request.transferId());
    }

    @Nullable
    OutboundRequest pollNext() {
        if (activeOutbound != null || queued.isEmpty()) {
            return null;
        }
        activeOutbound = queued.pollFirst();
        return activeOutbound;
    }

    @Nullable
    OutboundRequest activeOutbound() {
        return activeOutbound;
    }

    void finishActive(String transferId, boolean succeeded, boolean cancelled, @Nullable String errorMessage) {
        OutboundRequest completed = activeOutbound;
        if (completed == null || !completed.transferId().equals(transferId)) {
            return;
        }
        activeOutbound = null;
        if (!succeeded && !cancelled) {
            String msg = errorMessage == null ? "" : errorMessage.trim();
            if (msg.isEmpty()) {
                msg = AppLocale.tr("传输失败", "Transfer failed");
            }
            removeFailedByKey(completed.dedupeKey());
            failed.addFirst(new FailedTransfer(completed, msg, System.currentTimeMillis()));
            while (failed.size() > MAX_FAILED_HISTORY) {
                failed.removeLast();
            }
        }
    }

    @Nullable
    OutboundRequest cancelQueued(String transferId) {
        if (transferId == null || transferId.isEmpty()) {
            return null;
        }
        Iterator<OutboundRequest> it = queued.iterator();
        while (it.hasNext()) {
            OutboundRequest req = it.next();
            if (transferId.equals(req.transferId())) {
                it.remove();
                return req;
            }
        }
        return null;
    }

    boolean prioritizeQueued(String transferId) {
        if (transferId == null || transferId.isEmpty() || queued.size() <= 1) {
            return false;
        }
        OutboundRequest found = cancelQueued(transferId);
        if (found == null) {
            return false;
        }
        queued.addFirst(found);
        return true;
    }

    boolean moveQueued(String fromTransferId, String toTransferId) {
        if (fromTransferId == null || toTransferId == null
                || fromTransferId.isEmpty() || toTransferId.isEmpty()
                || fromTransferId.equals(toTransferId) || queued.size() <= 1) {
            return false;
        }
        List<OutboundRequest> items = new ArrayList<>(queued);
        int fromIdx = -1;
        int toIdx = -1;
        for (int i = 0; i < items.size(); i++) {
            String id = items.get(i).transferId();
            if (fromTransferId.equals(id)) {
                fromIdx = i;
            }
            if (toTransferId.equals(id)) {
                toIdx = i;
            }
        }
        if (fromIdx < 0 || toIdx < 0 || fromIdx == toIdx) {
            return false;
        }
        OutboundRequest moved = items.remove(fromIdx);
        items.add(toIdx, moved);
        queued.clear();
        queued.addAll(items);
        return true;
    }

    @Nullable
    OutboundRequest popFailedForRetry(String transferId) {
        if (transferId == null || transferId.isEmpty()) {
            return null;
        }
        Iterator<FailedTransfer> it = failed.iterator();
        while (it.hasNext()) {
            FailedTransfer entry = it.next();
            if (transferId.equals(entry.request().transferId())) {
                it.remove();
                return entry.request().withFreshTransferId();
            }
        }
        return null;
    }

    boolean removeFailed(String transferId) {
        if (transferId == null || transferId.isEmpty()) {
            return false;
        }
        Iterator<FailedTransfer> it = failed.iterator();
        while (it.hasNext()) {
            if (transferId.equals(it.next().request().transferId())) {
                it.remove();
                return true;
            }
        }
        return false;
    }

    void clearFailed() {
        failed.clear();
    }

    List<OutboundRequest> clearQueued() {
        if (queued.isEmpty()) {
            return Collections.emptyList();
        }
        List<OutboundRequest> removed = new ArrayList<>(queued);
        queued.clear();
        return removed;
    }

    List<OutboundRequest> removeForPeer(String deviceId) {
        if (deviceId == null || deviceId.isEmpty()) {
            return Collections.emptyList();
        }
        List<OutboundRequest> removed = new ArrayList<>();
        Iterator<OutboundRequest> qIt = queued.iterator();
        while (qIt.hasNext()) {
            OutboundRequest req = qIt.next();
            if (deviceId.equals(req.targetDeviceId())) {
                qIt.remove();
                removed.add(req);
            }
        }
        failed.removeIf(entry -> deviceId.equals(entry.request().targetDeviceId()));
        return removed;
    }

    List<OutboundRequest> queuedSnapshot() {
        return queued.isEmpty() ? Collections.emptyList() : new ArrayList<>(queued);
    }

    List<FailedTransfer> failedSnapshot() {
        return failed.isEmpty() ? Collections.emptyList() : new ArrayList<>(failed);
    }

    int queuedCount() {
        return queued.size();
    }

    int failedCount() {
        return failed.size();
    }

    boolean containsWallpaperId(String wallpaperId) {
        if (wallpaperId == null || wallpaperId.isEmpty()) {
            return false;
        }
        if (activeOutbound != null && wallpaperId.equals(activeOutbound.wallpaperId())) {
            return true;
        }
        for (OutboundRequest req : queued) {
            if (wallpaperId.equals(req.wallpaperId())) {
                return true;
            }
        }
        return false;
    }

    private boolean hasActiveOrQueuedKey(String key) {
        if (activeOutbound != null && key.equals(activeOutbound.dedupeKey())) {
            return true;
        }
        for (OutboundRequest req : queued) {
            if (key.equals(req.dedupeKey())) {
                return true;
            }
        }
        return false;
    }

    private void removeFailedByKey(String key) {
        failed.removeIf(entry -> key.equals(entry.request().dedupeKey()));
    }
}
