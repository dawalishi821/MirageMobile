package cn.mirage.mobilehelper.sync;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Outbound TCP connector and saved-peer reachability probe for Mirage Sync Protocol v2. */
public final class SyncClient {
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    public static final int DEFAULT_HANDSHAKE_TIMEOUT_MS = 15_000;
    public static final int DEFAULT_PROBE_CONNECT_TIMEOUT_MS = 1_500;
    public static final int DEFAULT_PROBE_HANDSHAKE_TIMEOUT_MS = 2_000;

    public enum ProbeStatus {
        REACHABLE,
        UNREACHABLE,
        AUTH_REJECTED
    }

    public record VerifiedPeer(
            String serviceName,
            String deviceId,
            String name,
            String platform,
            List<String> capabilities,
            String host,
            int port) {
        public VerifiedPeer {
            serviceName = serviceName == null ? "" : serviceName;
            deviceId = deviceId == null ? "" : deviceId;
            name = name == null ? "" : name;
            platform = platform == null ? "" : platform.toLowerCase(Locale.ROOT);
            capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
            host = host == null ? "" : host.trim();
            port = (port >= 1 && port <= 65535) ? port : 0;
        }
    }

    public record PeerProbeResult(ProbeStatus status, VerifiedPeer peer, String authStatus) {
        public PeerProbeResult {
            status = status == null ? ProbeStatus.UNREACHABLE : status;
            authStatus = authStatus == null ? "" : authStatus;
        }

        public static PeerProbeResult reachable(VerifiedPeer peer) {
            return new PeerProbeResult(ProbeStatus.REACHABLE, peer, "");
        }

        public static PeerProbeResult unreachable() {
            return new PeerProbeResult(ProbeStatus.UNREACHABLE, null, "");
        }

        public static PeerProbeResult authRejected(String authStatus) {
            return new PeerProbeResult(ProbeStatus.AUTH_REJECTED, null, authStatus);
        }
    }

    private SyncClient() {}

    public static PeerProbeResult probeTrustedPeer(
            SyncTrustStore.TrustedPeer peer,
            SyncHandshake.LocalIdentity local,
            SyncTrustStore.Store trustStore) {
        return probeTrustedPeer(
                peer,
                local,
                trustStore,
                DEFAULT_PROBE_CONNECT_TIMEOUT_MS,
                DEFAULT_PROBE_HANDSHAKE_TIMEOUT_MS,
                null);
    }

    public static PeerProbeResult probeTrustedPeer(
            SyncTrustStore.TrustedPeer peer,
            SyncHandshake.LocalIdentity local,
            SyncTrustStore.Store trustStore,
            int connectTimeoutMs,
            int handshakeTimeoutMs,
            BooleanSupplier cancelled) {
        return probeTrustedPeer(
                peer, local, trustStore, connectTimeoutMs, handshakeTimeoutMs, cancelled, null);
    }

    public static PeerProbeResult probeTrustedPeer(
            SyncTrustStore.TrustedPeer peer,
            SyncHandshake.LocalIdentity local,
            SyncTrustStore.Store trustStore,
            int connectTimeoutMs,
            int handshakeTimeoutMs,
            BooleanSupplier cancelled,
            Consumer<Socket> onSocketCreated) {
        if (peer == null || local == null || trustStore == null) {
            return PeerProbeResult.unreachable();
        }
        if ((cancelled != null && cancelled.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
            return PeerProbeResult.unreachable();
        }
        String host = peer.lastHost() == null ? "" : peer.lastHost().trim();
        int port = peer.lastPort();
        if (host.isEmpty() || port < 1 || port > 65535 || peer.deviceId().isEmpty()) {
            return PeerProbeResult.unreachable();
        }
        try (SyncHandshake.SyncSession session = connect(
                host,
                port,
                local,
                SyncHandshake.ClientAuthConfig.trusted(peer.deviceId(), peer.fingerprintHex()),
                trustStore,
                connectTimeoutMs,
                handshakeTimeoutMs,
                cancelled,
                onSocketCreated)) {
            if ((cancelled != null && cancelled.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
                return PeerProbeResult.unreachable();
            }
            SyncProtocol.PeerInfo remote = session.remotePeer();
            List<String> caps = remote.capabilities().isEmpty() ? peer.capabilities() : remote.capabilities();
            return PeerProbeResult.reachable(new VerifiedPeer(
                    "saved-" + remote.deviceId(),
                    remote.deviceId(),
                    remote.deviceName(),
                    remote.platform(),
                    caps,
                    host,
                    port));
        } catch (SyncHandshake.AuthException authError) {
            return PeerProbeResult.authRejected(authError.status());
        } catch (IOException | RuntimeException error) {
            return PeerProbeResult.unreachable();
        }
    }

    public static List<VerifiedPeer> onlineTrustedPeers(
            List<VerifiedPeer> discovered,
            List<VerifiedPeer> verifiedSaved,
            List<SyncTrustStore.TrustedPeer> trusted) {
        if (trusted == null || trusted.isEmpty()) {
            return List.of();
        }
        Map<String, SyncTrustStore.TrustedPeer> trustedById = new HashMap<>(trusted.size() * 2);
        for (SyncTrustStore.TrustedPeer tp : trusted) {
            if (tp != null && !tp.deviceId().isEmpty()) {
                trustedById.putIfAbsent(tp.deviceId(), tp);
            }
        }
        Set<String> seen = new HashSet<>();
        List<VerifiedPeer> result = new ArrayList<>();

        // 1. Live mDNS/NSD-discovered trusted peers take priority.
        if (discovered != null) {
            for (VerifiedPeer peer : discovered) {
                if (peer == null || peer.deviceId().isEmpty() || peer.host().isEmpty() || peer.port() <= 0) {
                    continue;
                }
                if (trustedById.containsKey(peer.deviceId()) && seen.add(peer.deviceId())) {
                    result.add(peer);
                }
            }
        }

        // 2. Live-verified saved-endpoint trusted peers (e.g. manually paired without mDNS).
        if (verifiedSaved != null && !verifiedSaved.isEmpty()) {
            List<VerifiedPeer> sortedVerified = new ArrayList<>(verifiedSaved.size());
            for (VerifiedPeer peer : verifiedSaved) {
                if (peer != null && !peer.deviceId().isEmpty()) {
                    sortedVerified.add(peer);
                }
            }
            sortedVerified.sort(Comparator.comparing(
                    (VerifiedPeer p) -> p.name().toLowerCase(Locale.ROOT))
                    .thenComparing(VerifiedPeer::deviceId));
            for (VerifiedPeer peer : sortedVerified) {
                SyncTrustStore.TrustedPeer trustedRecord = trustedById.get(peer.deviceId());
                if (trustedRecord == null
                        || trustedRecord.lastHost().isEmpty()
                        || trustedRecord.lastPort() <= 0
                        || !peer.host().equals(trustedRecord.lastHost())
                        || peer.port() != trustedRecord.lastPort()
                        || !seen.add(peer.deviceId())) {
                    continue;
                }
                List<String> caps = trustedRecord.capabilities().isEmpty()
                        ? peer.capabilities() : trustedRecord.capabilities();
                result.add(new VerifiedPeer(
                        "saved-" + trustedRecord.deviceId(),
                        trustedRecord.deviceId(),
                        trustedRecord.deviceName(),
                        trustedRecord.platform(),
                        caps,
                        trustedRecord.lastHost(),
                        trustedRecord.lastPort()));
            }
        }
        return List.copyOf(result);
    }

    public static boolean shouldEvictVerifiedPeer(
            Throwable error, boolean didStartConnect, boolean connectedToPeer) {
        if (error == null) {
            return false;
        }
        if (error instanceof SyncTransferEngine.SyncTransferException ste) {
            if (SyncProtocol.ERR_CANCELLED.equals(ste.errorCode())) {
                return false;
            }
            if (SyncProtocol.ERR_AUTH_FAILED.equals(ste.errorCode())
                    || SyncProtocol.ERR_PIN_REQUIRED.equals(ste.errorCode())) {
                return true;
            }
        }
        if (error instanceof SyncHandshake.AuthException) {
            return true;
        }
        if (!didStartConnect || connectedToPeer) {
            return false;
        }
        return error instanceof IOException;
    }

    public static SyncHandshake.SyncSession connect(
            String host,
            int port,
            SyncHandshake.LocalIdentity local,
            SyncHandshake.ClientAuthConfig auth,
            SyncTrustStore.Store trustStore) throws IOException {
        return connect(
                host,
                port,
                local,
                auth,
                trustStore,
                DEFAULT_CONNECT_TIMEOUT_MS,
                DEFAULT_HANDSHAKE_TIMEOUT_MS);
    }

    public static SyncHandshake.SyncSession connect(
            String host,
            int port,
            SyncHandshake.LocalIdentity local,
            SyncHandshake.ClientAuthConfig auth,
            SyncTrustStore.Store trustStore,
            int connectTimeoutMs,
            int handshakeTimeoutMs) throws IOException {
        return connect(
                host, port, local, auth, trustStore,
                connectTimeoutMs, handshakeTimeoutMs, null, null);
    }

    public static SyncHandshake.SyncSession connect(
            String host,
            int port,
            SyncHandshake.LocalIdentity local,
            SyncHandshake.ClientAuthConfig auth,
            SyncTrustStore.Store trustStore,
            int connectTimeoutMs,
            int handshakeTimeoutMs,
            BooleanSupplier cancelled,
            Consumer<Socket> onSocketCreated) throws IOException {
        if (host == null || host.trim().isEmpty() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid host or port");
        }
        if ((cancelled != null && cancelled.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
            throw new IOException("Connection cancelled");
        }
        String trimmedHost = host.trim();
        Socket socket = new Socket();
        try {
            if (onSocketCreated != null) {
                onSocketCreated.accept(socket);
            }
            if ((cancelled != null && cancelled.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
                throw new IOException("Connection cancelled");
            }
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(trimmedHost, port), connectTimeoutMs);
            if ((cancelled != null && cancelled.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
                throw new IOException("Connection cancelled");
            }
            return SyncHandshake.handshakeAsClient(
                    socket, local, auth, trustStore, handshakeTimeoutMs, trimmedHost, port);
        } catch (IOException | RuntimeException error) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
            throw error;
        }
    }
}
