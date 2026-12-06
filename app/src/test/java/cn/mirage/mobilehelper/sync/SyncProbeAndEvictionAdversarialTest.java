package cn.mirage.mobilehelper.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyPair;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class SyncProbeAndEvictionAdversarialTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void probeTrustedPeerDistinguishesReachableRevokedStoppedAndImposter() throws Exception {
        KeyPair serverKeys = SyncCrypto.generateP256KeyPair();
        KeyPair clientKeys = SyncCrypto.generateP256KeyPair();
        KeyPair otherKeys = SyncCrypto.generateP256KeyPair();
        SyncHandshake.LocalIdentity serverId = new SyncHandshake.LocalIdentity(
                "probe-server", "Mac Studio", "macos", "2.0",
                List.of(SyncProtocol.CAP_RAW_VIDEO, SyncProtocol.CAP_RAW_SCENE, SyncProtocol.CAP_RESUME),
                serverKeys);
        SyncHandshake.LocalIdentity clientId = new SyncHandshake.LocalIdentity(
                "probe-client", "Pixel", "android", "2.0",
                List.of(SyncProtocol.CAP_RAW_VIDEO, SyncProtocol.CAP_RESUME),
                clientKeys);
        SyncHandshake.LocalIdentity otherId = new SyncHandshake.LocalIdentity(
                "other-server", "Other Mac", "macos", "2.0",
                List.of(SyncProtocol.CAP_RAW_VIDEO, SyncProtocol.CAP_RESUME),
                otherKeys);

        SyncTrustStore.InMemoryStore serverStore = new SyncTrustStore.InMemoryStore();
        SyncTrustStore.InMemoryStore clientStore = new SyncTrustStore.InMemoryStore();
        SyncTrustStore.PairingGate serverGate = new SyncTrustStore.PairingGate();
        File stagingRoot = tmp.newFolder("probe-server-staging");

        int serverPort;
        SyncTrustStore.TrustedPeer savedServer;
        try (SyncServer server = new SyncServer(
                serverId, serverStore, serverGate, stagingRoot,
                SyncTestFixtures.simpleAcceptDelegate(), null)) {
            server.start(0, true);
            serverPort = server.port();

            String pin = serverGate.openPinWindow(60_000L);
            try (SyncHandshake.SyncSession paired = SyncClient.connect(
                    "127.0.0.1",
                    serverPort,
                    clientId,
                    SyncHandshake.ClientAuthConfig.pin(pin),
                    clientStore)) {
                assertEquals(serverId.deviceId(), paired.remotePeer().deviceId());
            }

            savedServer = clientStore.find(serverId.deviceId());
            assertNotNull(savedServer);
            assertEquals("127.0.0.1", savedServer.lastHost());
            assertEquals(serverPort, savedServer.lastPort());

            // 1) Reachable trusted server returns REACHABLE with verified metadata.
            SyncClient.PeerProbeResult ok = SyncClient.probeTrustedPeer(
                    savedServer, clientId, clientStore, 1_500, 2_000, null);
            assertEquals(SyncClient.ProbeStatus.REACHABLE, ok.status());
            assertNotNull(ok.peer());
            assertEquals(serverId.deviceId(), ok.peer().deviceId());
            assertEquals("127.0.0.1", ok.peer().host());
            assertEquals(serverPort, ok.peer().port());

            // 2) Remote revocation returns AUTH_REJECTED with pin_required.
            serverStore.remove(clientId.deviceId());
            SyncClient.PeerProbeResult revoked = SyncClient.probeTrustedPeer(
                    savedServer, clientId, clientStore, 1_500, 2_000, null);
            assertEquals(SyncClient.ProbeStatus.AUTH_REJECTED, revoked.status());
            assertEquals(SyncProtocol.AUTH_STATUS_PIN_REQUIRED, revoked.authStatus());
        }

        // 3) Stopped server returns UNREACHABLE.
        SyncClient.PeerProbeResult down = SyncClient.probeTrustedPeer(
                savedServer, clientId, clientStore, 1_500, 2_000, null);
        assertEquals(SyncClient.ProbeStatus.UNREACHABLE, down.status());

        // 4) Different Mirage server on a recycled IP/port returns AUTH_REJECTED.
        SyncTrustStore.InMemoryStore otherStore = new SyncTrustStore.InMemoryStore();
        otherStore.saveTrustedPeer(new SyncTrustStore.TrustedPeer(
                clientId.deviceId(), clientId.deviceName(), clientId.platform(),
                clientId.fingerprintHex(), System.currentTimeMillis()));
        File otherStaging = tmp.newFolder("other-server-staging");
        try (SyncServer otherServer = new SyncServer(
                otherId, otherStore, new SyncTrustStore.PairingGate(), otherStaging,
                SyncTestFixtures.simpleAcceptDelegate(), null)) {
            otherServer.start(0, true);
            SyncTrustStore.TrustedPeer recycledEndpoint = new SyncTrustStore.TrustedPeer(
                    savedServer.deviceId(),
                    savedServer.deviceName(),
                    savedServer.platform(),
                    savedServer.fingerprintHex(),
                    savedServer.pairedAtMs(),
                    "127.0.0.1",
                    otherServer.port(),
                    savedServer.capabilities());
            SyncClient.PeerProbeResult imposter = SyncClient.probeTrustedPeer(
                    recycledEndpoint, clientId, clientStore, 1_500, 2_000, null);
            assertEquals(SyncClient.ProbeStatus.AUTH_REJECTED, imposter.status());
        }
    }

    @Test
    public void onlineTrustedPeersAppliesNsdPrecedenceDedupAndFiltering() {
        SyncTrustStore.TrustedPeer tNsd = new SyncTrustStore.TrustedPeer(
                "dev-nsd", "Mac A", "macos", "aa".repeat(32),
                1L, "10.0.0.99", 7895, List.of(SyncProtocol.CAP_RAW_VIDEO));
        SyncTrustStore.TrustedPeer tSavedB = new SyncTrustStore.TrustedPeer(
                "dev-b", "Studio", "macos", "bb".repeat(32),
                1L, "10.0.0.2", 7895, List.of(SyncProtocol.CAP_RAW_VIDEO));
        SyncTrustStore.TrustedPeer tSavedA = new SyncTrustStore.TrustedPeer(
                "dev-a", "studio", "macos", "cc".repeat(32),
                1L, "10.0.0.1", 7895, List.of(SyncProtocol.CAP_RAW_VIDEO));
        SyncTrustStore.TrustedPeer tStale = new SyncTrustStore.TrustedPeer(
                "dev-stale", "Old", "macos", "dd".repeat(32),
                1L, "10.0.0.50", 7895, List.of(SyncProtocol.CAP_RAW_VIDEO));

        List<SyncClient.VerifiedPeer> discovered = List.of(
                new SyncClient.VerifiedPeer("svc-1", "dev-nsd", "Mac A", "macos",
                        List.of(SyncProtocol.CAP_RAW_VIDEO), "10.0.0.10", 7895),
                new SyncClient.VerifiedPeer("svc-2", "dev-untrusted", "Stranger", "macos",
                        List.of(SyncProtocol.CAP_RAW_VIDEO), "10.0.0.11", 7895));
        List<SyncClient.VerifiedPeer> verifiedSaved = List.of(
                new SyncClient.VerifiedPeer("saved-dev-nsd", "dev-nsd", "Mac A", "macos",
                        List.of(SyncProtocol.CAP_RAW_VIDEO), "10.0.0.99", 7895),
                new SyncClient.VerifiedPeer("saved-dev-b", "dev-b", "Studio", "macos",
                        List.of(SyncProtocol.CAP_RAW_VIDEO), "10.0.0.2", 7895),
                new SyncClient.VerifiedPeer("saved-dev-a", "dev-a", "studio", "macos",
                        List.of(SyncProtocol.CAP_RAW_VIDEO), "10.0.0.1", 7895),
                new SyncClient.VerifiedPeer("saved-dev-stale", "dev-stale", "Old", "macos",
                        List.of(SyncProtocol.CAP_RAW_VIDEO), "10.0.0.51", 7895));

        List<SyncClient.VerifiedPeer> merged = SyncClient.onlineTrustedPeers(
                discovered, verifiedSaved, List.of(tNsd, tSavedB, tSavedA, tStale));
        assertEquals(3, merged.size());
        assertEquals("dev-nsd", merged.get(0).deviceId());
        assertEquals("10.0.0.10", merged.get(0).host());
        assertEquals("dev-a", merged.get(1).deviceId());
        assertEquals("dev-b", merged.get(2).deviceId());
    }

    @Test
    public void shouldEvictVerifiedPeerClassificationMatrix() {
        assertFalse(SyncClient.shouldEvictVerifiedPeer(
                new IOException("pre-connect disk io"), false, false));
        assertTrue(SyncClient.shouldEvictVerifiedPeer(
                new IOException("connection refused"), true, false));
        assertFalse(SyncClient.shouldEvictVerifiedPeer(
                new IOException("mid-stream reset"), true, true));
        assertFalse(SyncClient.shouldEvictVerifiedPeer(
                new SyncTransferEngine.SyncTransferException(SyncProtocol.ERR_CANCELLED, "cancel"),
                true, false));
        assertFalse(SyncClient.shouldEvictVerifiedPeer(
                new SyncTransferEngine.SyncTransferException(SyncProtocol.ERR_BUSY, "busy"),
                true, true));
        assertTrue(SyncClient.shouldEvictVerifiedPeer(
                new SyncTransferEngine.SyncTransferException(SyncProtocol.ERR_AUTH_FAILED, "revoked"),
                true, true));
        assertTrue(SyncClient.shouldEvictVerifiedPeer(
                new SyncTransferEngine.SyncTransferException(SyncProtocol.ERR_PIN_REQUIRED, "pin"),
                true, true));
        assertTrue(SyncClient.shouldEvictVerifiedPeer(
                new SyncHandshake.AuthException(SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "pin"),
                true, false));
    }

    @Test
    public void probeTrustedPeerCancelsBlockedHandshakeImmediatelyViaSocketHook() throws Exception {
        KeyPair clientKeys = SyncCrypto.generateP256KeyPair();
        SyncHandshake.LocalIdentity clientId = new SyncHandshake.LocalIdentity(
                "cancel-probe-client", "Pixel", "android", "2.0",
                List.of(SyncProtocol.CAP_RAW_VIDEO), clientKeys);
        SyncTrustStore.InMemoryStore clientStore = new SyncTrustStore.InMemoryStore();

        // Silent TCP server that accepts connections and never sends handshake bytes.
        try (ServerSocket silentServer =
                new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = silentServer.getLocalPort();
            AtomicReference<Socket> acceptedHolder = new AtomicReference<>();
            Thread acceptThread = new Thread(() -> {
                try {
                    acceptedHolder.set(silentServer.accept());
                } catch (IOException ignored) {
                    // Server closed on test exit.
                }
            });
            acceptThread.setDaemon(true);
            acceptThread.start();

            SyncTrustStore.TrustedPeer silentPeer = new SyncTrustStore.TrustedPeer(
                    "silent-server", "Silent", "macos", "11".repeat(32),
                    System.currentTimeMillis(), "127.0.0.1", port,
                    List.of(SyncProtocol.CAP_RAW_VIDEO));

            AtomicBoolean cancelled = new AtomicBoolean(false);
            AtomicReference<Socket> probeSocket = new AtomicReference<>();
            CountDownLatch socketCreated = new CountDownLatch(1);
            Thread canceller = new Thread(() -> {
                try {
                    if (socketCreated.await(2, TimeUnit.SECONDS)) {
                        Thread.sleep(100);
                        cancelled.set(true);
                        SyncTestFixtures.closeQuietly(probeSocket.get());
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            canceller.setDaemon(true);
            canceller.start();

            long startNanos = System.nanoTime();
            SyncClient.PeerProbeResult res = SyncClient.probeTrustedPeer(
                    silentPeer,
                    clientId,
                    clientStore,
                    5_000,
                    5_000,
                    cancelled::get,
                    sock -> {
                        probeSocket.set(sock);
                        socketCreated.countDown();
                    });
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertEquals(SyncClient.ProbeStatus.UNREACHABLE, res.status());
            assertTrue(
                    "Cancelled probe must abort promptly instead of waiting 5s, took " + elapsedMs + "ms",
                    elapsedMs < 2_000L);
            SyncTestFixtures.closeQuietly(acceptedHolder.get());
        }
    }
}
