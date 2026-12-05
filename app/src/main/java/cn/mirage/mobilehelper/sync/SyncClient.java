package cn.mirage.mobilehelper.sync;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/** Outbound TCP connector for Mirage Sync Protocol v1. */
public final class SyncClient {
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    public static final int DEFAULT_HANDSHAKE_TIMEOUT_MS = 15_000;

    private SyncClient() {}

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
        if (host == null || host.trim().isEmpty() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid host or port");
        }
        String trimmedHost = host.trim();
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(trimmedHost, port), connectTimeoutMs);
            return SyncHandshake.handshakeAsClient(
                    socket, local, auth, trustStore, handshakeTimeoutMs, trimmedHost, port);
        } catch (IOException | RuntimeException error) {
            try { socket.close(); } catch (IOException ignored) {}
            throw error;
        }
    }
}
