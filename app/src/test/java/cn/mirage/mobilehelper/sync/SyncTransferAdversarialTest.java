package cn.mirage.mobilehelper.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class SyncTransferAdversarialTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void controlTimeoutsScaleWithSizeAndRejectPingFloodBypass() throws Exception {
        assertEquals(60_000, SyncTransferEngine.effectiveControlTimeoutMs(60_000, 900_000, 1024));
        assertTrue(SyncTransferEngine.effectiveControlTimeoutMs(
                60_000, 900_000, 10L * 1024 * 1024 * 1024) > 300_000);
        assertEquals(900_000, SyncTransferEngine.effectiveControlTimeoutMs(
                60_000, 900_000, 32L * 1024 * 1024 * 1024));

        File sourceDir = SyncTestFixtures.createValidVideoWallpaper(tmp, "ping-src", 4096);
        SyncProtocol.TransferOffer offer = SyncManifestBuilder.build(
                sourceDir, SyncManifestBuilder.Metadata.local(""), null, null);

        // 1) Peer floods TYPE_PING instead of sending TRANSFER_ACCEPT -> must still time out.
        try (SyncTestFixtures.ConnectedPair pair = SyncTestFixtures.ConnectedPair.create()) {
            ExecutorService exec = Executors.newSingleThreadExecutor();
            AtomicReference<AssertionError> peerAssertionError = new AtomicReference<>();
            try {
                Future<?> peerTask = exec.submit(() -> {
                    try {
                        SyncTransport.Frame offerFrame = pair.server.transport().readFrame();
                        assertEquals(SyncProtocol.TYPE_TRANSFER_OFFER, offerFrame.type());
                        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                        while (System.nanoTime() < end && !pair.server.isClosed()) {
                            pair.server.transport().writeJson(
                                    SyncProtocol.TYPE_PING,
                                    new JSONObject().put("ts", System.currentTimeMillis()));
                            SyncTransport.Frame pong = pair.server.transport().readFrame();
                            assertEquals(SyncProtocol.TYPE_PONG, pong.type());
                            Thread.sleep(40);
                        }
                    } catch (AssertionError err) {
                        peerAssertionError.set(err);
                    } catch (Exception ignored) {
                        // Socket closed when timeout fires on the client side.
                    }
                });

                SyncTransferEngine.Timeouts shortTimeouts =
                        new SyncTransferEngine.Timeouts(250, 250, 250);
                assertThrows(
                        "Expected SocketTimeoutException when peer sends only PINGs before ACCEPT",
                        SocketTimeoutException.class,
                        () -> SyncTransferEngine.sendDirectory(
                                pair.client, sourceDir, offer, null, null, shortTimeouts));
                peerTask.cancel(true);
                assertNull(peerAssertionError.get());
            } finally {
                exec.shutdownNow();
            }
        }

        // 2) Sender sends TYPE_PING without file data after ACCEPT -> receiver must time out.
        File stagingRoot = tmp.newFolder("ping-recv-staging");
        try (SyncTestFixtures.ConnectedPair pair = SyncTestFixtures.ConnectedPair.create()) {
            ExecutorService exec = Executors.newSingleThreadExecutor();
            AtomicReference<AssertionError> senderAssertionError = new AtomicReference<>();
            try {
                Future<?> senderTask = exec.submit(() -> {
                    try {
                        SyncTransport.Frame acceptFrame = pair.client.transport().readFrame();
                        assertEquals(SyncProtocol.TYPE_TRANSFER_ACCEPT, acceptFrame.type());
                        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                        while (System.nanoTime() < end && !pair.client.isClosed()) {
                            pair.client.transport().writeJson(
                                    SyncProtocol.TYPE_PING,
                                    new JSONObject().put("ts", System.currentTimeMillis()));
                            SyncTransport.Frame pong = pair.client.transport().readFrame();
                            assertEquals(SyncProtocol.TYPE_PONG, pong.type());
                            Thread.sleep(40);
                        }
                    } catch (AssertionError err) {
                        senderAssertionError.set(err);
                    } catch (Exception ignored) {
                        // Socket closed when receiver times out.
                    }
                });

                SyncTransferEngine.Timeouts shortTimeouts =
                        new SyncTransferEngine.Timeouts(250, 250, 250);
                assertThrows(
                        "Expected SocketTimeoutException when sender sends only PINGs during stream",
                        SocketTimeoutException.class,
                        () -> SyncTransferEngine.receiveTransfer(
                                pair.server,
                                offer,
                                stagingRoot,
                                SyncTestFixtures.simpleAcceptDelegate(),
                                () -> true,
                                () -> false,
                                null,
                                shortTimeouts));
                senderTask.cancel(true);
                assertNull(senderAssertionError.get());
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    public void outboundWriteWatchdogBreaksBlockedTcpWrite() throws Exception {
        // Large enough to overflow loopback TCP send+recv buffers when receiver stops reading.
        File sourceDir =
                SyncTestFixtures.createValidVideoWallpaper(tmp, "stall-src", 16 * 1024 * 1024);
        SyncProtocol.TransferOffer offer = SyncManifestBuilder.build(
                sourceDir, SyncManifestBuilder.Metadata.local(""), null, null);

        try (SyncTestFixtures.ConnectedPair pair = SyncTestFixtures.ConnectedPair.create()) {
            pair.client.socket().setSendBufferSize(16 * 1024);
            pair.server.socket().setReceiveBufferSize(16 * 1024);

            CountDownLatch releasePeer = new CountDownLatch(1);
            ExecutorService exec = Executors.newSingleThreadExecutor();
            AtomicReference<AssertionError> peerAssertionError = new AtomicReference<>();
            try {
                exec.submit(() -> {
                    try {
                        SyncTransport.Frame offerFrame = pair.server.transport().readFrame();
                        assertEquals(SyncProtocol.TYPE_TRANSFER_OFFER, offerFrame.type());
                        SyncProtocol.TransferAccept accept = new SyncProtocol.TransferAccept(
                                offer.transferId(), true, "", SyncProtocol.POLICY_REPLACE, List.of());
                        pair.server.transport().writeJson(
                                SyncProtocol.TYPE_TRANSFER_ACCEPT, accept.toJson());
                        // Intentionally stop reading to stall sender OutputStream.write().
                        releasePeer.await(5, TimeUnit.SECONDS);
                    } catch (AssertionError err) {
                        peerAssertionError.set(err);
                    } catch (Exception ignored) {
                        // Expected when client watchdog tears down the socket.
                    }
                });

                long startNanos = System.nanoTime();
                SyncTransferEngine.Timeouts shortTimeouts =
                        new SyncTransferEngine.Timeouts(2_000, 2_000, 300);
                try {
                    assertThrows(
                            "Expected SocketTimeoutException from write watchdog",
                            SocketTimeoutException.class,
                            () -> SyncTransferEngine.sendDirectory(
                                    pair.client, sourceDir, offer, null, null, shortTimeouts));
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    assertTrue(
                            "Watchdog should trip promptly, took " + elapsedMs + "ms",
                            elapsedMs < 3_000);
                    assertNull(peerAssertionError.get());
                } finally {
                    releasePeer.countDown();
                }
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    public void poisonedStageWithExtraFileIsDeletedOnInvalidManifestAndRetrySucceeds()
            throws Exception {
        File sourceDir = SyncTestFixtures.createValidVideoWallpaper(tmp, "poison-src", 2048);
        String upperTransferId = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        SyncManifestBuilder.Metadata meta = new SyncManifestBuilder.Metadata(
                upperTransferId, "", SyncProtocol.SOURCE_LOCAL, "Unknown",
                "", false, "", "PoisonTest", null);
        SyncProtocol.TransferOffer offer = SyncManifestBuilder.build(sourceDir, meta, null, null);

        File stagingRoot = tmp.newFolder("poison-staging");
        File stagedDir = SyncTransferEngine.stagingDirectory(stagingRoot, upperTransferId);
        assertTrue(stagedDir.mkdirs());
        // Pre-populate matching sidecar + unexpected extra file to simulate poisoned stage.
        File sidecar = new File(
                stagingRoot, SyncProtocol.canonicalTransferId(upperTransferId) + ".meta.json");
        Files.write(sidecar.toPath(), new JSONObject()
                .put("senderDeviceId", "client-dev")
                .put("manifestFingerprint", SyncCrypto.manifestFingerprint(offer))
                .toString()
                .getBytes(StandardCharsets.UTF_8));
        Files.write(
                new File(stagedDir, "unexpected-extra.bin").toPath(),
                "junk".getBytes(StandardCharsets.UTF_8));

        // 1) Attempt 1 must fail with ERR_INVALID_MANIFEST AND wipe stagedDir + sidecar.
        try (SyncTestFixtures.ConnectedPair pair = SyncTestFixtures.ConnectedPair.create()) {
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<SyncProtocol.TransferResult> serverFuture = exec.submit(() -> {
                    SyncTransport.Frame offerFrame = pair.server.transport().readFrame();
                    assertEquals(SyncProtocol.TYPE_TRANSFER_OFFER, offerFrame.type());
                    SyncProtocol.TransferOffer receivedOffer =
                            SyncProtocol.TransferOffer.fromJson(offerFrame.json());
                    return SyncTransferEngine.receiveTransfer(
                            pair.server,
                            receivedOffer,
                            stagingRoot,
                            SyncTestFixtures.simpleAcceptDelegate(),
                            () -> true,
                            () -> false,
                            null);
                });
                SyncTransferEngine.SyncTransferException clientError = assertThrows(
                        "Expected transfer failure on poisoned stage",
                        SyncTransferEngine.SyncTransferException.class,
                        () -> SyncTransferEngine.sendDirectory(
                                pair.client, sourceDir, offer, null, null));
                assertEquals(SyncProtocol.ERR_INVALID_MANIFEST, clientError.errorCode());
                ExecutionException serverWrapper = assertThrows(
                        "Expected server exception",
                        ExecutionException.class,
                        () -> serverFuture.get(5, TimeUnit.SECONDS));
                assertTrue(
                        serverWrapper.getCause() instanceof SyncTransferEngine.SyncTransferException);
                assertEquals(
                        SyncProtocol.ERR_INVALID_MANIFEST,
                        ((SyncTransferEngine.SyncTransferException) serverWrapper.getCause())
                                .errorCode());
            } finally {
                exec.shutdownNow();
            }
        }
        assertFalse("Poisoned stagedDir must be deleted", stagedDir.exists());
        assertFalse("Poisoned sidecar must be deleted", sidecar.exists());

        // Attempt 2 with same uppercase transferId + lowercase accept/result must succeed cleanly.
        try (SyncTestFixtures.ConnectedPair pair = SyncTestFixtures.ConnectedPair.create()) {
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<SyncProtocol.TransferResult> serverFuture = exec.submit(() -> {
                    SyncTransport.Frame offerFrame = pair.server.transport().readFrame();
                    assertEquals(SyncProtocol.TYPE_TRANSFER_OFFER, offerFrame.type());
                    SyncProtocol.TransferOffer receivedOffer =
                            SyncProtocol.TransferOffer.fromJson(offerFrame.json());
                    return SyncTransferEngine.receiveTransfer(
                            pair.server,
                            receivedOffer,
                            stagingRoot,
                            new SyncTransferEngine.ReceiveDelegate() {
                                @Override
                                public SyncProtocol.TransferAccept onOffer(
                                        SyncProtocol.PeerInfo sender, SyncProtocol.TransferOffer o) {
                                    return new SyncProtocol.TransferAccept(
                                            SyncProtocol.canonicalTransferId(o.transferId()),
                                            true, "", SyncProtocol.POLICY_REPLACE, List.of());
                                }

                                @Override
                                public String onCommit(
                                        SyncProtocol.PeerInfo sender,
                                        SyncProtocol.TransferOffer o,
                                        File dir) {
                                    return "saved-ok";
                                }
                            },
                            () -> true,
                            () -> false,
                            null);
                });
                SyncProtocol.TransferResult clientRes =
                        SyncTransferEngine.sendDirectory(pair.client, sourceDir, offer, null, null);
                assertTrue(clientRes.ok());
                assertEquals("saved-ok", clientRes.savedId());
                assertTrue(serverFuture.get(5, TimeUnit.SECONDS).ok());
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    public void revocationDuringDedupReportsAuthFailedAndPostCommitSocketClosePreservesCommit()
            throws Exception {
        File sourceDir = SyncTestFixtures.createValidVideoWallpaper(tmp, "rev-src", 4096);
        SyncProtocol.TransferOffer offer = SyncManifestBuilder.build(
                sourceDir, SyncManifestBuilder.Metadata.local(""), null, null);
        File stagingRoot = tmp.newFolder("rev-staging");

        // 1) Revocation during prepareSkippedFiles reports ERR_AUTH_FAILED and cleans up stage.
        AtomicBoolean authorized = new AtomicBoolean(true);
        try (SyncTestFixtures.ConnectedPair pair = SyncTestFixtures.ConnectedPair.create()) {
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<?> senderTask = exec.submit(() -> {
                    try {
                        pair.client.transport().readFrame();
                    } catch (IOException ignored) {
                        // Peer disconnects when auth fails.
                    }
                });
                SyncTransferEngine.ReceiveDelegate delegate =
                        new SyncTransferEngine.ReceiveDelegate() {
                            @Override
                            public SyncProtocol.TransferAccept onOffer(
                                    SyncProtocol.PeerInfo sender, SyncProtocol.TransferOffer o) {
                                List<SyncProtocol.ResumePlan> plans =
                                        SyncTransferEngine.planResume(o, null, sourceDir);
                                return new SyncProtocol.TransferAccept(
                                        o.transferId(), true, "", SyncProtocol.POLICY_REPLACE, plans);
                            }

                            @Override
                            public File existingDirectory(SyncProtocol.TransferOffer o) {
                                authorized.set(false);
                                return sourceDir;
                            }

                            @Override
                            public String onCommit(
                                    SyncProtocol.PeerInfo s, SyncProtocol.TransferOffer o, File d) {
                                return "should-not-commit";
                            }
                        };
                SyncTransferEngine.SyncTransferException authError = assertThrows(
                        "Expected ERR_AUTH_FAILED",
                        SyncTransferEngine.SyncTransferException.class,
                        () -> SyncTransferEngine.receiveTransfer(
                                pair.server, offer, stagingRoot, delegate,
                                authorized::get, () -> false, null));
                assertEquals(SyncProtocol.ERR_AUTH_FAILED, authError.errorCode());
                assertFalse(
                        SyncTransferEngine.stagingDirectory(stagingRoot, offer.transferId()).exists());
                senderTask.cancel(true);
            } finally {
                exec.shutdownNow();
            }
        }

        // 2) Revocation closing socket AFTER onCommit must NOT rewrite error to ERR_AUTH_FAILED.
        AtomicBoolean authAfterCommit = new AtomicBoolean(true);
        try (SyncTestFixtures.ConnectedPair pair = SyncTestFixtures.ConnectedPair.create()) {
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<?> clientTask = exec.submit(() -> {
                    try {
                        SyncTransferEngine.sendDirectory(pair.client, sourceDir, offer, null, null);
                    } catch (IOException ignored) {
                        // Expected because server closes socket right after commit.
                    }
                });
                SyncTransferEngine.ReceiveDelegate delegate =
                        new SyncTransferEngine.ReceiveDelegate() {
                            @Override
                            public SyncProtocol.TransferAccept onOffer(
                                    SyncProtocol.PeerInfo sender, SyncProtocol.TransferOffer o) {
                                return new SyncProtocol.TransferAccept(
                                        o.transferId(), true, "", SyncProtocol.POLICY_REPLACE,
                                        List.of());
                            }

                            @Override
                            public String onCommit(
                                    SyncProtocol.PeerInfo s, SyncProtocol.TransferOffer o, File d) {
                                authAfterCommit.set(false);
                                pair.server.close();
                                return "committed-id";
                            }
                        };
                SyncTransport.Frame offerFrame = pair.server.transport().readFrame();
                assertEquals(SyncProtocol.TYPE_TRANSFER_OFFER, offerFrame.type());
                SyncProtocol.TransferOffer receivedOffer =
                        SyncProtocol.TransferOffer.fromJson(offerFrame.json());
                IOException ioError = assertThrows(
                        "Expected IOException writing result on closed socket",
                        IOException.class,
                        () -> SyncTransferEngine.receiveTransfer(
                                pair.server, receivedOffer, stagingRoot, delegate,
                                authAfterCommit::get, () -> false, null));
                assertFalse(
                        "Post-commit transport IOException must not be rewritten to ERR_AUTH_FAILED",
                        ioError instanceof SyncTransferEngine.SyncTransferException);
                clientTask.get(5, TimeUnit.SECONDS);
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    public void receiveTransferNotifiesAbortOnRuntimeExceptionAndReleasesLease() throws Exception {
        File wallpaperDir =
                SyncTestFixtures.createValidVideoWallpaper(tmp, "runtime-abort-video", 4 * 1024);
        File stagingRoot = tmp.newFolder("runtime-abort-staging");
        String transferId = UUID.randomUUID().toString();
        SyncProtocol.TransferOffer offer = SyncManifestBuilder.build(
                wallpaperDir,
                new SyncManifestBuilder.Metadata(
                        transferId, "", SyncProtocol.SOURCE_LOCAL, "Everyone",
                        "", false, "", "RuntimeAbort", null),
                () -> false,
                null);

        AtomicBoolean aborted = new AtomicBoolean(false);
        AtomicReference<Exception> abortedError = new AtomicReference<>();

        try (SyncTestFixtures.ConnectedPair pair = SyncTestFixtures.ConnectedPair.create()) {
            SyncTransferEngine.ReceiveDelegate delegate = new SyncTransferEngine.ReceiveDelegate() {
                @Override
                public SyncProtocol.TransferAccept onOffer(
                        SyncProtocol.PeerInfo sender, SyncProtocol.TransferOffer incoming) {
                    return new SyncProtocol.TransferAccept(
                            incoming.transferId(), true, "", SyncProtocol.POLICY_REPLACE, List.of());
                }

                @Override
                public void onReceiveSession(String tid, SyncHandshake.SyncSession session) {
                    throw new IllegalStateException("simulated delegate runtime failure");
                }

                @Override
                public void onTransferAborted(String tid, Exception error) {
                    aborted.set(true);
                    abortedError.set(error);
                }

                @Override
                public String onCommit(
                        SyncProtocol.PeerInfo sender,
                        SyncProtocol.TransferOffer incoming,
                        File stagedDir) {
                    return "never";
                }
            };

            IllegalStateException expected = assertThrows(
                    "Expected IllegalStateException to propagate",
                    IllegalStateException.class,
                    () -> SyncTransferEngine.receiveTransfer(
                            pair.server, offer, stagingRoot, delegate,
                            () -> true, () -> false, null));
            assertEquals("simulated delegate runtime failure", expected.getMessage());

            assertTrue("onTransferAborted must be invoked on RuntimeException after accept",
                    aborted.get());
            assertNotNull("onTransferAborted must receive wrapped exception", abortedError.get());
            assertFalse(
                    "Active transfer lease must be released on RuntimeException",
                    SyncTransferEngine.hasActiveTransfers(stagingRoot));
        }
    }

    @Test
    public void receiverWriteWatchdogBreaksBlockedTransferAcceptWrite() throws Exception {
        File stagingRoot = tmp.newFolder("watchdog-accept-staging");
        String transferId = UUID.randomUUID().toString();
        String zeroHash = "0".repeat(64);
        int fileCount = 9_500;
        List<SyncProtocol.FileEntry> entries = new ArrayList<>(fileCount);
        List<SyncProtocol.ResumePlan> plans = new ArrayList<>(fileCount);
        entries.add(new SyncProtocol.FileEntry(0, "project.json", 32L, zeroHash));
        plans.add(new SyncProtocol.ResumePlan(0, 0L, false));
        long totalBytes = 32L;
        for (int i = 1; i < fileCount; i++) {
            entries.add(new SyncProtocol.FileEntry(i, "f/file_" + i + ".bin", 1L, zeroHash));
            plans.add(new SyncProtocol.ResumePlan(i, 0L, false));
            totalBytes += 1L;
        }
        SyncProtocol.TransferOffer offer = new SyncProtocol.TransferOffer(
                transferId, "", SyncProtocol.SOURCE_LOCAL, "LargeAccept",
                "video", "Everyone", "", false, "", totalBytes, List.copyOf(entries), null);

        AtomicBoolean aborted = new AtomicBoolean(false);
        try (SyncTestFixtures.ConnectedPair pair =
                SyncTestFixtures.ConnectedPair.createWithBufferSizes(4096)) {
            SyncTransferEngine.ReceiveDelegate delegate = new SyncTransferEngine.ReceiveDelegate() {
                @Override
                public SyncProtocol.TransferAccept onOffer(
                        SyncProtocol.PeerInfo sender, SyncProtocol.TransferOffer incoming) {
                    return new SyncProtocol.TransferAccept(
                            incoming.transferId(), true, "", SyncProtocol.POLICY_REPLACE, plans);
                }

                @Override
                public void onTransferAborted(String tid, Exception error) {
                    aborted.set(true);
                }

                @Override
                public String onCommit(
                        SyncProtocol.PeerInfo sender,
                        SyncProtocol.TransferOffer incoming,
                        File stagedDir) {
                    return "never";
                }
            };

            long startedAtMs = System.currentTimeMillis();
            assertThrows(
                    "Expected SocketTimeoutException when peer stops reading TRANSFER_ACCEPT",
                    SocketTimeoutException.class,
                    () -> SyncTransferEngine.receiveTransfer(
                            pair.server,
                            offer,
                            stagingRoot,
                            delegate,
                            () -> true,
                            () -> false,
                            null,
                            new SyncTransferEngine.Timeouts(1_000, 1_000, 300)));
            long elapsedMs = System.currentTimeMillis() - startedAtMs;
            assertTrue(
                    "Watchdog should abort blocked TRANSFER_ACCEPT promptly, took " + elapsedMs + "ms",
                    elapsedMs < 3_500L);
            assertTrue(
                    "onTransferAborted must be invoked when TRANSFER_ACCEPT write times out",
                    aborted.get());
            assertFalse(
                    "Active transfer lease must be released after write watchdog timeout",
                    SyncTransferEngine.hasActiveTransfers(stagingRoot));
        }
    }

    @Test
    public void onOfferRevocationOverridesCancelAndCleansUpPreExistingStage() throws Exception {
        File sourceDir = SyncTestFixtures.createValidVideoWallpaper(tmp, "onoffer-rev-src", 4096);
        String transferId = UUID.randomUUID().toString();
        SyncProtocol.TransferOffer offer = SyncManifestBuilder.build(
                sourceDir,
                new SyncManifestBuilder.Metadata(
                        transferId, "", SyncProtocol.SOURCE_LOCAL, "Unknown",
                        "", false, "", "RevOffer", null),
                null,
                null);
        File stagingRoot = tmp.newFolder("onoffer-rev-staging");
        File stagedDir = SyncTransferEngine.stagingDirectory(stagingRoot, transferId);
        File sidecar = new File(
                stagingRoot, SyncProtocol.canonicalTransferId(transferId) + ".meta.json");
        assertTrue(stagedDir.mkdirs());
        Files.write(sidecar.toPath(), new JSONObject()
                .put("senderDeviceId", "client-dev")
                .put("manifestFingerprint", SyncCrypto.manifestFingerprint(offer))
                .toString()
                .getBytes(StandardCharsets.UTF_8));
        Files.write(
                new File(stagedDir, "partial.bin").toPath(),
                "partial".getBytes(StandardCharsets.UTF_8));

        AtomicBoolean authorized = new AtomicBoolean(true);
        try (SyncTestFixtures.ConnectedPair pair = SyncTestFixtures.ConnectedPair.create()) {
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<?> peerReader = exec.submit(() -> {
                    try {
                        pair.client.transport().readFrame();
                    } catch (IOException ignored) {
                        // Peer closes when transfer is rejected.
                    }
                });
                SyncTransferEngine.ReceiveDelegate delegate =
                        new SyncTransferEngine.ReceiveDelegate() {
                            @Override
                            public SyncProtocol.TransferAccept onOffer(
                                    SyncProtocol.PeerInfo sender,
                                    SyncProtocol.TransferOffer incoming) {
                                authorized.set(false);
                                return new SyncProtocol.TransferAccept(
                                        incoming.transferId(), false, SyncProtocol.ERR_CANCELLED,
                                        SyncProtocol.POLICY_REPLACE, List.of());
                            }

                            @Override
                            public String onCommit(
                                    SyncProtocol.PeerInfo s, SyncProtocol.TransferOffer o, File d) {
                                return "never";
                            }
                        };
                SyncTransferEngine.SyncTransferException authError = assertThrows(
                        "Expected ERR_AUTH_FAILED",
                        SyncTransferEngine.SyncTransferException.class,
                        () -> SyncTransferEngine.receiveTransfer(
                                pair.server, offer, stagingRoot, delegate,
                                authorized::get, () -> false, null));
                assertEquals(SyncProtocol.ERR_AUTH_FAILED, authError.errorCode());
                assertFalse("Stage directory must be cleaned up when onOffer rejects due to revocation",
                        stagedDir.exists());
                assertFalse("Sidecar must be cleaned up when onOffer rejects due to revocation",
                        sidecar.exists());
                peerReader.cancel(true);
            } finally {
                exec.shutdownNow();
            }
        }
    }
}
