package cn.mirage.mobilehelper.sync;

import org.json.JSONObject;
import org.junit.rules.TemporaryFolder;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class SyncTestFixtures {
    private SyncTestFixtures() {}

    static File createValidVideoWallpaper(TemporaryFolder tmp, String name, int videoBytes)
            throws Exception {
        File dir = tmp.newFolder(name);
        JSONObject project = new JSONObject()
                .put("title", name)
                .put("type", "video")
                .put("file", "video.mp4");
        Files.write(
                new File(dir, "project.json").toPath(),
                project.toString().getBytes(StandardCharsets.UTF_8));
        byte[] data = new byte[videoBytes];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        Files.write(new File(dir, "video.mp4").toPath(), data);
        return dir;
    }

    static SyncTransferEngine.ReceiveDelegate simpleAcceptDelegate() {
        return new SyncTransferEngine.ReceiveDelegate() {
            @Override
            public SyncProtocol.TransferAccept onOffer(
                    SyncProtocol.PeerInfo sender, SyncProtocol.TransferOffer offer) {
                return new SyncProtocol.TransferAccept(
                        offer.transferId(), true, "", SyncProtocol.POLICY_REPLACE, List.of());
            }

            @Override
            public String onCommit(
                    SyncProtocol.PeerInfo sender, SyncProtocol.TransferOffer offer, File stagedDir) {
                return "saved";
            }
        };
    }

    static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Test cleanup only.
        }
    }

    static final class ConnectedPair implements AutoCloseable {
        final SyncHandshake.SyncSession client;
        final SyncHandshake.SyncSession server;

        private ConnectedPair(SyncHandshake.SyncSession client, SyncHandshake.SyncSession server) {
            this.client = client;
            this.server = server;
        }

        static ConnectedPair create() throws Exception {
            return createWithBufferSizes(0);
        }

        static ConnectedPair createWithBufferSizes(int socketBufBytes) throws Exception {
            KeyPair serverKeys = SyncCrypto.generateP256KeyPair();
            KeyPair clientKeys = SyncCrypto.generateP256KeyPair();
            SyncHandshake.LocalIdentity serverId = new SyncHandshake.LocalIdentity(
                    "server-dev", "Server", "android", "1.0",
                    List.of(SyncProtocol.CAP_RAW_VIDEO, SyncProtocol.CAP_RESUME), serverKeys);
            SyncHandshake.LocalIdentity clientId = new SyncHandshake.LocalIdentity(
                    "client-dev", "Client", "macos", "1.0",
                    List.of(SyncProtocol.CAP_RAW_VIDEO, SyncProtocol.CAP_RESUME), clientKeys);

            SyncTrustStore.InMemoryStore serverStore = new SyncTrustStore.InMemoryStore();
            SyncTrustStore.InMemoryStore clientStore = new SyncTrustStore.InMemoryStore();
            serverStore.saveTrustedPeer(new SyncTrustStore.TrustedPeer(
                    clientId.deviceId(), clientId.deviceName(), clientId.platform(),
                    clientId.fingerprintHex(), System.currentTimeMillis()));
            clientStore.saveTrustedPeer(new SyncTrustStore.TrustedPeer(
                    serverId.deviceId(), serverId.deviceName(), serverId.platform(),
                    serverId.fingerprintHex(), System.currentTimeMillis()));

            try (ServerSocket listener =
                    new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
                if (socketBufBytes > 0) {
                    listener.setReceiveBufferSize(socketBufBytes);
                }
                int port = listener.getLocalPort();
                AtomicReference<SyncHandshake.SyncSession> serverRef = new AtomicReference<>();
                AtomicReference<Throwable> serverErr = new AtomicReference<>();
                Thread acceptThread = new Thread(() -> {
                    try {
                        Socket accepted = listener.accept();
                        accepted.setTcpNoDelay(true);
                        if (socketBufBytes > 0) {
                            accepted.setSendBufferSize(socketBufBytes);
                            accepted.setReceiveBufferSize(socketBufBytes);
                        }
                        serverRef.set(SyncHandshake.handshakeAsServer(
                                accepted, "127.0.0.1", serverId, serverStore,
                                new SyncTrustStore.PairingGate(), 5_000));
                    } catch (Throwable err) {
                        serverErr.set(err);
                    }
                });
                acceptThread.start();

                SyncHandshake.ClientAuthConfig auth = SyncHandshake.ClientAuthConfig.trusted(
                        serverId.deviceId(), serverId.fingerprintHex());
                final SyncHandshake.SyncSession clientSession;
                if (socketBufBytes > 0) {
                    Socket clientSocket = new Socket();
                    clientSocket.setTcpNoDelay(true);
                    clientSocket.setReceiveBufferSize(socketBufBytes);
                    clientSocket.setSendBufferSize(socketBufBytes);
                    clientSocket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
                    clientSession = SyncHandshake.handshakeAsClient(
                            clientSocket, clientId, auth, clientStore, 5_000, "127.0.0.1", port);
                } else {
                    clientSession = SyncClient.connect(
                            "127.0.0.1", port, clientId, auth, clientStore);
                }
                acceptThread.join(5_000);
                if (serverErr.get() != null) {
                    clientSession.close();
                    throw new RuntimeException(serverErr.get());
                }
                return new ConnectedPair(clientSession, serverRef.get());
            }
        }

        @Override
        public void close() {
            client.close();
            server.close();
        }
    }
}
