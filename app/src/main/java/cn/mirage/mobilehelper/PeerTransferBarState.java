package cn.mirage.mobilehelper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import cn.mirage.mobilehelper.protocol.Outbox;
import cn.mirage.mobilehelper.sync.SyncProtocol;

import java.util.Locale;
import java.util.Objects;

/**
 * Pure presentation model for the floating transfer progress card (Mirage Peer Sync outbound &
 * inbound transfers, plus Official App MPKG transfers).
 */
public final class PeerTransferBarState {
    public enum Channel {
        PEER_SYNC,
        OFFICIAL_MPKG
    }

    public enum Status {
        PREPARING,
        SENDING,
        COMPLETED,
        FAILED
    }

    @NonNull final Channel channel;
    final boolean incoming;
    @NonNull final String transferId;
    @NonNull final String title;
    @NonNull final String peerName;
    @NonNull final Status status;
    final float progressFraction;
    final int percent;
    final long transferredBytes;
    final long totalBytes;
    @NonNull final String detailHint;
    @NonNull final String errorMessage;
    final boolean indeterminate;
    final int queuedCount;

    private record ProgressMetrics(float fraction, int percent, boolean indeterminate) {}

    private PeerTransferBarState(
            @NonNull Channel channel,
            boolean incoming,
            @NonNull String transferId,
            @NonNull String title,
            @NonNull String peerName,
            @NonNull Status status,
            float progressFraction,
            int percent,
            long transferredBytes,
            long totalBytes,
            @NonNull String detailHint,
            @NonNull String errorMessage,
            boolean indeterminate,
            int queuedCount) {
        this.channel = channel;
        this.incoming = incoming;
        this.transferId = transferId;
        this.title = title;
        this.peerName = peerName;
        this.status = status;
        this.progressFraction = progressFraction;
        this.percent = percent;
        this.transferredBytes = transferredBytes;
        this.totalBytes = totalBytes;
        this.detailHint = detailHint;
        this.errorMessage = errorMessage;
        this.indeterminate = indeterminate;
        this.queuedCount = Math.max(0, queuedCount);
    }

    @Nullable
    static PeerTransferBarState from(
            @Nullable PeerSyncService.TransferSnapshot snapshot,
            @Nullable String dismissedTransferId) {
        return from(snapshot, dismissedTransferId, 0);
    }

    @Nullable
    static PeerTransferBarState from(
            @Nullable PeerSyncService.TransferSnapshot snapshot,
            @Nullable String dismissedTransferId,
            int queuedCount) {
        if (snapshot == null) {
            return null;
        }
        String transferId = nonNull(snapshot.transferId);
        String errorMessage = nonNull(snapshot.errorMessage);
        String canonicalId = normalizeId(transferId);
        String canonicalDismissed = normalizeId(dismissedTransferId);
        if (!canonicalId.isEmpty() && canonicalId.equals(canonicalDismissed)) {
            return null;
        }

        final Status status;
        if (snapshot.active) {
            status = snapshot.preparing ? Status.PREPARING : Status.SENDING;
        } else if (snapshot.completed) {
            status = Status.COMPLETED;
        } else if (!errorMessage.isEmpty()) {
            status = Status.FAILED;
        } else {
            return null;
        }

        final long total = Math.max(0L, snapshot.totalBytes);
        final long transferred = clampTransferred(snapshot.transferredBytes, total);
        final ProgressMetrics metrics = computeProgress(status, transferred, total);

        return new PeerTransferBarState(
                Channel.PEER_SYNC,
                snapshot.incoming,
                transferId,
                nonNull(snapshot.title),
                nonNull(snapshot.peerName),
                status,
                metrics.fraction(),
                metrics.percent(),
                transferred,
                total,
                nonNull(snapshot.currentPath),
                errorMessage,
                metrics.indeterminate(),
                queuedCount);
    }

    @NonNull
    static String officialKey(@Nullable Outbox.Job job) {
        if (job == null || job.id == null || job.id.isEmpty()) {
            return "";
        }
        return "official:" + job.id + ":" + job.version;
    }

    @Nullable
    static PeerTransferBarState fromOfficialJob(
            @Nullable Outbox.Job job,
            @Nullable String targetName,
            @Nullable String sessionTransferId,
            @Nullable String dismissedKey) {
        return fromOfficialJob(job, targetName, sessionTransferId, dismissedKey, 0);
    }

    @Nullable
    static PeerTransferBarState fromOfficialJob(
            @Nullable Outbox.Job job,
            @Nullable String targetName,
            @Nullable String sessionTransferId,
            @Nullable String dismissedKey,
            int queuedCount) {
        if (job == null || job.state == Outbox.State.CANCELLED) {
            return null;
        }
        String key = officialKey(job);
        if (!key.isEmpty() && key.equals(dismissedKey)) {
            return null;
        }
        if (!job.active()) {
            if (sessionTransferId == null || sessionTransferId.isEmpty() || !sessionTransferId.equals(job.id)) {
                return null;
            }
        }

        final long total = Math.max(0L, job.size);
        final long sent = clampTransferred(job.sent, total);
        final String peer = (targetName != null && !targetName.trim().isEmpty())
                ? targetName.trim()
                : AppLocale.tr("官方 App", "Official App");
        final String message = job.message == null ? "" : job.message.trim();

        final Status status;
        String detailHint = "";
        String errorMessage = "";
        switch (job.state) {
            case IMPORTING -> {
                status = Status.PREPARING;
                detailHint = message.isEmpty()
                        ? AppLocale.tr("正在准备 MPKG…", "Preparing MPKG…") : message;
            }
            case WAITING -> {
                status = Status.PREPARING;
                detailHint = message.isEmpty()
                        ? AppLocale.tr("等待官方 App 接收…", "Waiting for official app…") : message;
            }
            case SENDING -> status = Status.SENDING;
            case SENT -> status = Status.COMPLETED;
            case FAILED -> {
                status = Status.FAILED;
                errorMessage = message;
            }
            default -> {
                return null;
            }
        }
        final ProgressMetrics metrics = computeProgress(status, sent, total);

        return new PeerTransferBarState(
                Channel.OFFICIAL_MPKG,
                false,
                key,
                nonNull(job.title),
                peer,
                status,
                metrics.fraction(),
                metrics.percent(),
                sent,
                total,
                detailHint,
                errorMessage,
                metrics.indeterminate(),
                queuedCount);
    }

    private static long clampTransferred(long transferred, long total) {
        long nonNegative = Math.max(0L, transferred);
        return total > 0L ? Math.min(total, nonNegative) : nonNegative;
    }

    private static ProgressMetrics computeProgress(Status status, long transferred, long total) {
        return switch (status) {
            case COMPLETED -> new ProgressMetrics(1f, 100, false);
            case PREPARING -> new ProgressMetrics(0f, 0, true);
            case SENDING -> total > 0L
                    ? new ProgressMetrics(fraction(transferred, total), percent(transferred, total), false)
                    : new ProgressMetrics(0f, 0, true);
            case FAILED -> total > 0L
                    ? new ProgressMetrics(fraction(transferred, total), percent(transferred, total), false)
                    : new ProgressMetrics(0f, 0, false);
        };
    }

    private static float fraction(long transferred, long total) {
        return Math.min(1f, Math.max(0f, (float) ((double) transferred / (double) total)));
    }

    private static int percent(long transferred, long total) {
        return (int) Math.min(100L, (transferred * 100L) / total);
    }

    @NonNull
    private static String nonNull(@Nullable String value) {
        return value != null ? value : "";
    }

    boolean isActive() {
        return status == Status.PREPARING || status == Status.SENDING;
    }

    static String formatBytes(long bytes) {
        long clamped = Math.max(0L, bytes);
        if (clamped < 1024L) {
            return clamped + " B";
        }
        if (clamped < 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f KB", clamped / 1024.0);
        }
        if (clamped < 1024L * 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", clamped / (1024.0 * 1024.0));
        }
        return String.format(Locale.ROOT, "%.2f GB", clamped / (1024.0 * 1024.0 * 1024.0));
    }

    private static String normalizeId(String id) {
        if (id == null) {
            return "";
        }
        String trimmed = id.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        return SyncProtocol.isValidTransferId(trimmed)
                ? SyncProtocol.canonicalTransferId(trimmed)
                : trimmed;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof PeerTransferBarState that)) {
            return false;
        }
        return channel == that.channel
                && incoming == that.incoming
                && Float.compare(that.progressFraction, progressFraction) == 0
                && percent == that.percent
                && transferredBytes == that.transferredBytes
                && totalBytes == that.totalBytes
                && indeterminate == that.indeterminate
                && queuedCount == that.queuedCount
                && Objects.equals(transferId, that.transferId)
                && Objects.equals(title, that.title)
                && Objects.equals(peerName, that.peerName)
                && status == that.status
                && Objects.equals(detailHint, that.detailHint)
                && Objects.equals(errorMessage, that.errorMessage);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                channel, incoming, transferId, title, peerName, status, progressFraction,
                percent, transferredBytes, totalBytes, detailHint, errorMessage, indeterminate, queuedCount);
    }
}
