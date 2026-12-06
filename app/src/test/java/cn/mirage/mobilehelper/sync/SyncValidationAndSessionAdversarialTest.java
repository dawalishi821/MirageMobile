package cn.mirage.mobilehelper.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class SyncValidationAndSessionAdversarialTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void transferIdValidationAndStagingDirectoryRejectTraversal() throws Exception {
        File stagingRoot = tmp.newFolder("staging");
        String upperUuid = "ABCDEF12-3456-7890-ABCD-EF1234567890";
        assertTrue(SyncProtocol.isValidTransferId(upperUuid));
        assertEquals(upperUuid.toLowerCase(Locale.ROOT), SyncProtocol.canonicalTransferId(upperUuid));
        assertEquals(
                new File(stagingRoot, upperUuid.toLowerCase(Locale.ROOT)),
                SyncTransferEngine.stagingDirectory(stagingRoot, upperUuid));

        // Short UUID must NOT collide with canonical zero-padded UUID.
        assertFalse(SyncProtocol.isValidTransferId("0-0-0-0-1"));
        assertNotEquals(
                "00000000-0000-0000-0000-000000000001",
                SyncProtocol.canonicalTransferId("0-0-0-0-1"));

        for (String bad : new String[]{null, "", "../escape", "foo/bar", "0-0-0-0-1"}) {
            assertThrows(
                    "Expected IllegalArgumentException for transferId=" + bad,
                    IllegalArgumentException.class,
                    () -> SyncTransferEngine.stagingDirectory(stagingRoot, bad));
        }
    }

    @Test
    public void manifestRejectsPreviewWhitespaceBypassAndExternalDependency() throws Exception {
        File root = tmp.newFolder("wp-preview");
        Files.write(
                new File(root, "video.mp4").toPath(),
                "fake-video".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(new File(root, "assets").toPath());
        Files.write(
                new File(root, "assets/preview.jpg").toPath(),
                "jpg".getBytes(StandardCharsets.UTF_8));

        String[] unsafePreviews = {
                " ../secret.png",
                " /etc/passwd",
                "\t../secret.png",
                "./",
                "././",
                ".",
                "./C:/Windows/win.ini",
                "C:\\Windows\\win.ini",
                "c:/secret.png",
                "..\\secret.png",
                "preview.jpg\u0000.png",
                "preview\n.jpg"
        };
        for (String badPreview : unsafePreviews) {
            JSONObject project = new JSONObject()
                    .put("type", "video")
                    .put("title", "Test")
                    .put("file", "video.mp4")
                    .put("preview", badPreview);
            assertThrows(
                    "Expected preview rejection for: [" + badPreview + "]",
                    IOException.class,
                    () -> SyncManifestBuilder.validatePreviewPath(root, project));
        }

        // Legitimate Windows nested backslash path is normalized and allowed.
        JSONObject winProject = new JSONObject()
                .put("type", "video")
                .put("title", "WinTest")
                .put("file", "video.mp4")
                .put("preview", "assets\\preview.jpg");
        assertEquals(
                "assets/preview.jpg", SyncManifestBuilder.validatePreviewPath(root, winProject));

        // External dependency detection: empty / "0" / 0 are NOT external dependencies.
        assertFalse(SyncManifestBuilder.hasExternalDependency(
                new JSONObject().put("dependency", "").put("preset", new JSONObject())));
        assertFalse(SyncManifestBuilder.hasExternalDependency(
                new JSONObject().put("dependency", "0").put("preset", new JSONObject())));
        assertFalse(SyncManifestBuilder.hasExternalDependency(
                new JSONObject().put("dependency", 0).put("preset", new JSONObject())));

        // Non-zero dependency IS rejected with OR without preset object.
        assertTrue(SyncManifestBuilder.hasExternalDependency(
                new JSONObject().put("dependency", "123456789")));
        assertTrue(SyncManifestBuilder.hasExternalDependency(
                new JSONObject().put("dependency", 123456789L)));
        assertTrue(SyncManifestBuilder.hasExternalDependency(
                new JSONObject().put("dependency", "123456789").put("preset", new JSONObject())));
    }

    @Test
    public void syncServerPassesExactSessionOnDisconnectForMultiConnectionPeer() throws Exception {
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

        List<SyncHandshake.SyncSession> disconnectedSessions = new CopyOnWriteArrayList<>();
        CountDownLatch firstDisconnect = new CountDownLatch(1);
        CountDownLatch secondDisconnect = new CountDownLatch(1);

        File stagingRoot = tmp.newFolder("server-staging");
        try (SyncServer server = new SyncServer(
                serverId,
                serverStore,
                new SyncTrustStore.PairingGate(),
                stagingRoot,
                SyncTestFixtures.simpleAcceptDelegate(),
                new SyncServer.Listener() {
                    @Override
                    public void onPeerDisconnected(SyncHandshake.SyncSession session) {
                        disconnectedSessions.add(session);
                        if (disconnectedSessions.size() == 1) {
                            firstDisconnect.countDown();
                        }
                        if (disconnectedSessions.size() == 2) {
                            secondDisconnect.countDown();
                        }
                    }
                })) {
            server.start(0, true);
            int port = server.port();

            SyncHandshake.ClientAuthConfig auth = SyncHandshake.ClientAuthConfig.trusted(
                    serverId.deviceId(), serverId.fingerprintHex());
            SyncHandshake.SyncSession c1 =
                    SyncClient.connect("127.0.0.1", port, clientId, auth, clientStore);
            try (SyncHandshake.SyncSession c2 =
                    SyncClient.connect("127.0.0.1", port, clientId, auth, clientStore)) {
                c1.close();
                c1 = null;
                assertTrue(
                        "First session should disconnect promptly",
                        firstDisconnect.await(5, TimeUnit.SECONDS));
                assertEquals(1, disconnectedSessions.size());
                // Second session must still be alive and responsive to PING.
                c2.transport().writeJson(SyncProtocol.TYPE_PING, new JSONObject().put("ts", 42L));
                SyncTransport.Frame pong = c2.transport().readFrame();
                assertEquals(SyncProtocol.TYPE_PONG, pong.type());
                assertEquals(42L, pong.json().getLong("ts"));
            } finally {
                if (c1 != null) {
                    c1.close();
                }
            }
            assertTrue(
                    "Second session should disconnect after close",
                    secondDisconnect.await(5, TimeUnit.SECONDS));
            assertEquals(2, disconnectedSessions.size());
            assertNotNull(disconnectedSessions.get(0));
            assertNotNull(disconnectedSessions.get(1));
            assertNotSame(
                    "Two distinct connections from the same peer must yield distinct SyncSession instances",
                    disconnectedSessions.get(0),
                    disconnectedSessions.get(1));
        }
    }
}
