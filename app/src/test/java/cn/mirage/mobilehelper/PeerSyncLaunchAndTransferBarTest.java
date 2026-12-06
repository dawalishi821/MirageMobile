package cn.mirage.mobilehelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import cn.mirage.mobilehelper.protocol.Outbox;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

public final class PeerSyncLaunchAndTransferBarTest {
    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void autoStartDecision_startsServiceOnFreshLaunch() {
        assertEquals(
                PeerSyncService.AutoStartAction.START_SERVICE,
                PeerSyncService.decideAutoStartAction(false, false, false, false));
    }

    @Test
    public void autoStartDecision_refreshesWhenAlreadyRunning() {
        assertEquals(
                PeerSyncService.AutoStartAction.REFRESH_EXISTING,
                PeerSyncService.decideAutoStartAction(true, false, false, false));
    }

    @Test
    public void autoStartDecision_skipsWhenOfficialPairingActiveOrTransferring() {
        assertEquals(
                PeerSyncService.AutoStartAction.NONE,
                PeerSyncService.decideAutoStartAction(false, true, false, false));
        assertEquals(
                PeerSyncService.AutoStartAction.NONE,
                PeerSyncService.decideAutoStartAction(false, false, true, false));
        assertEquals(
                PeerSyncService.AutoStartAction.NONE,
                PeerSyncService.decideAutoStartAction(true, true, false, false));
    }

    @Test
    public void autoStartDecision_skipsWhenAutoStartDisabled() {
        assertEquals(
                PeerSyncService.AutoStartAction.NONE,
                PeerSyncService.decideAutoStartAction(false, false, false, false, false));
        // If already running manually, refreshing LAN discovery is still allowed.
        assertEquals(
                PeerSyncService.AutoStartAction.REFRESH_EXISTING,
                PeerSyncService.decideAutoStartAction(false, true, false, false, false));
    }

    @Test
    public void autoStartDecision_respectsExplicitUserStopInSession() {
        assertEquals(
                PeerSyncService.AutoStartAction.NONE,
                PeerSyncService.decideAutoStartAction(false, false, false, true));
        // If user later restarted the service manually, refresh still works even if flag were stale.
        assertEquals(
                PeerSyncService.AutoStartAction.REFRESH_EXISTING,
                PeerSyncService.decideAutoStartAction(true, false, false, true));
    }

    @Test
    public void transferBarState_mapsInboundReceivingCompletedAndFailed() {
        String id = UUID.randomUUID().toString();
        PeerSyncService.TransferSnapshot receivingActive = new PeerSyncService.TransferSnapshot(
                true, true, false, id, "Wallpaper", "MacBook Pro",
                512L, 1024L, "scene.pkg", false, "", "");
        PeerSyncService.TransferSnapshot receivingCompleted = new PeerSyncService.TransferSnapshot(
                false, true, false, id, "Wallpaper", "MacBook Pro",
                1024L, 1024L, "", true, "12345", "");
        PeerSyncService.TransferSnapshot receivingFailed = new PeerSyncService.TransferSnapshot(
                false, true, false, id, "Wallpaper", "MacBook Pro",
                256L, 1024L, "", false, "", "Network error");

        assertNull(PeerTransferBarState.from(null, ""));
        PeerTransferBarState activeState = PeerTransferBarState.from(receivingActive, "");
        assertNotNull(activeState);
        assertTrue(activeState.incoming);
        assertEquals(PeerTransferBarState.Status.SENDING, activeState.status);
        assertEquals(50, activeState.percent);

        PeerTransferBarState doneState = PeerTransferBarState.from(receivingCompleted, "");
        assertNotNull(doneState);
        assertTrue(doneState.incoming);
        assertEquals(PeerTransferBarState.Status.COMPLETED, doneState.status);
        assertEquals(100, doneState.percent);

        PeerTransferBarState failedState = PeerTransferBarState.from(receivingFailed, "");
        assertNotNull(failedState);
        assertTrue(failedState.incoming);
        assertEquals(PeerTransferBarState.Status.FAILED, failedState.status);
        assertEquals("Network error", failedState.errorMessage);
        assertNull(PeerTransferBarState.from(receivingCompleted, id));
    }

    @Test
    public void transferBarState_mapsOutboundPreparingSendingCompletedAndFailed() {
        String id = UUID.randomUUID().toString();

        PeerSyncService.TransferSnapshot preparingSnap = new PeerSyncService.TransferSnapshot(
                true, false, true, id, "Remielle Dan", "HUAWEI Nova 11 SE",
                0L, 10_000L, "Hashing files...", false, "", "");
        PeerTransferBarState preparing = PeerTransferBarState.from(preparingSnap, "");
        assertNotNull(preparing);
        assertEquals(PeerTransferBarState.Status.PREPARING, preparing.status);
        assertTrue(preparing.indeterminate);
        assertTrue(preparing.isActive());
        assertEquals(0f, preparing.progressFraction, 0.0001f);
        assertEquals("Remielle Dan", preparing.title);
        assertEquals("HUAWEI Nova 11 SE", preparing.peerName);

        PeerSyncService.TransferSnapshot sendingSnap = new PeerSyncService.TransferSnapshot(
                true, false, false, id, "Remielle Dan", "HUAWEI Nova 11 SE",
                25_000L, 100_000L, "video.mp4", false, "", "");
        PeerTransferBarState sending = PeerTransferBarState.from(sendingSnap, "");
        assertNotNull(sending);
        assertEquals(PeerTransferBarState.Status.SENDING, sending.status);
        assertFalse(sending.indeterminate);
        assertTrue(sending.isActive());
        assertEquals(0.25f, sending.progressFraction, 0.0001f);
        assertEquals(25, sending.percent);

        PeerSyncService.TransferSnapshot completedSnap = new PeerSyncService.TransferSnapshot(
                false, false, false, id, "Remielle Dan", "HUAWEI Nova 11 SE",
                80_000L, 100_000L, "", true, "saved-1", "");
        PeerTransferBarState completed = PeerTransferBarState.from(completedSnap, "");
        assertNotNull(completed);
        assertEquals(PeerTransferBarState.Status.COMPLETED, completed.status);
        assertFalse(completed.indeterminate);
        assertFalse(completed.isActive());
        assertEquals(1.0f, completed.progressFraction, 0.0001f);
        assertEquals(100, completed.percent);

        PeerSyncService.TransferSnapshot failedSnap = new PeerSyncService.TransferSnapshot(
                false, false, false, id, "Remielle Dan", "HUAWEI Nova 11 SE",
                40_000L, 100_000L, "", false, "", "Peer offline");
        PeerTransferBarState failed = PeerTransferBarState.from(failedSnap, "");
        assertNotNull(failed);
        assertEquals(PeerTransferBarState.Status.FAILED, failed.status);
        assertFalse(failed.indeterminate);
        assertFalse(failed.isActive());
        assertEquals(0.4f, failed.progressFraction, 0.0001f);
        assertEquals("Peer offline", failed.errorMessage);
    }

    @Test
    public void transferBarState_respectsDismissalByCanonicalTransferIdAndResetsForNextTransfer() {
        String id1 = "A1B2C3D4-E5F6-4789-ABCD-EF0123456789";
        String id2 = UUID.randomUUID().toString();

        PeerSyncService.TransferSnapshot completed1 = new PeerSyncService.TransferSnapshot(
                false, false, false, id1, "Wall A", "Mac",
                100L, 100L, "", true, "1", "");
        assertNull(PeerTransferBarState.from(completed1, id1.toLowerCase(Locale.ROOT)));

        PeerSyncService.TransferSnapshot sending2 = new PeerSyncService.TransferSnapshot(
                true, false, false, id2, "Wall B", "Mac",
                10L, 100L, "a.mp4", false, "", "");
        PeerTransferBarState state2 = PeerTransferBarState.from(sending2, id1.toLowerCase(Locale.ROOT));
        assertNotNull(state2);
        assertEquals(id2, state2.transferId);
        assertEquals(10, state2.percent);
    }

    @Test
    public void transferBarState_clampsOverflowAndHandlesZeroTotalBytes() {
        String id = UUID.randomUUID().toString();
        PeerSyncService.TransferSnapshot overflow = new PeerSyncService.TransferSnapshot(
                true, false, false, id, "Wall", "Mac",
                200L, 100L, "a.mp4", false, "", "");
        PeerTransferBarState overflowState = PeerTransferBarState.from(overflow, "");
        assertNotNull(overflowState);
        assertEquals(1.0f, overflowState.progressFraction, 0.0001f);
        assertEquals(100, overflowState.percent);

        PeerSyncService.TransferSnapshot zeroTotal = new PeerSyncService.TransferSnapshot(
                true, false, false, id, "Wall", "Mac",
                0L, 0L, "", false, "", "");
        PeerTransferBarState zeroState = PeerTransferBarState.from(zeroTotal, "");
        assertNotNull(zeroState);
        assertTrue(zeroState.indeterminate);

        assertEquals("0 B", PeerTransferBarState.formatBytes(-5L));
        assertEquals("512 B", PeerTransferBarState.formatBytes(512L));
        assertEquals("1.5 KB", PeerTransferBarState.formatBytes(1536L));
        assertEquals("2.0 MB", PeerTransferBarState.formatBytes(2L * 1024L * 1024L));
    }

    @Test
    public void officialJobState_mapsActiveCompletedFailedAndDismissal() throws Exception {
        File dir = tempFolder.newFolder("mirage-outbox-test");
        Outbox box = new Outbox(dir);
        Outbox.Job importing = box.begin("target-1", "Remielle Dan");
        PeerTransferBarState importState = PeerTransferBarState.fromOfficialJob(
                importing, "Wallpaper Engine", importing.id, "");
        assertNotNull(importState);
        assertEquals(PeerTransferBarState.Channel.OFFICIAL_MPKG, importState.channel);
        assertEquals(PeerTransferBarState.Status.PREPARING, importState.status);
        assertTrue(importState.indeterminate);
        assertEquals("Wallpaper Engine", importState.peerName);

        byte[] mpkg = minimalMpkgBytes();
        box.importFile(importing, new ByteArrayInputStream(mpkg));
        Outbox.Job waiting = box.job();
        PeerTransferBarState waitState = PeerTransferBarState.fromOfficialJob(
                waiting, "Wallpaper Engine", waiting.id, "");
        assertNotNull(waitState);
        assertEquals(PeerTransferBarState.Status.PREPARING, waitState.status);

        Outbox.Job claimed = box.claim();
        long half = claimed.size / 2L;
        box.progress(claimed.id, half);
        Outbox.Job sending = box.job();
        PeerTransferBarState sendState = PeerTransferBarState.fromOfficialJob(
                sending, "Wallpaper Engine", sending.id, "");
        assertNotNull(sendState);
        assertEquals(PeerTransferBarState.Status.SENDING, sendState.status);
        assertEquals((int) ((half * 100L) / claimed.size), sendState.percent);
        assertFalse(sendState.indeterminate);

        box.sent(claimed.id);
        Outbox.Job sent = box.job();
        // Stale session (empty sessionTransferId) does not pop up an old completed card.
        assertNull(PeerTransferBarState.fromOfficialJob(sent, "Wallpaper Engine", "", ""));
        // Active session shows green completed state at 100%, and respects dismissal.
        PeerTransferBarState sentState = PeerTransferBarState.fromOfficialJob(
                sent, "Wallpaper Engine", sent.id, "");
        assertNotNull(sentState);
        assertEquals(PeerTransferBarState.Status.COMPLETED, sentState.status);
        assertEquals(100, sentState.percent);
        assertEquals(1.0f, sentState.progressFraction, 0.0001f);
        assertNull(PeerTransferBarState.fromOfficialJob(
                sent, "Wallpaper Engine", sent.id, PeerTransferBarState.officialKey(sent)));
    }

    @Test
    public void officialOutbox_persistsCleanupWallpaperIdAcrossLifecycleAndDeletesOutboxFileOnSent() throws Exception {
        File dir = tempFolder.newFolder("mirage-outbox-cleanup-test");
        Outbox box = new Outbox(dir);
        Outbox.Job importing = box.begin("dev-1", "Sample.mpkg", "123456789");
        assertEquals("123456789", importing.cleanupWallpaperId);

        box.importFile(importing, new ByteArrayInputStream(minimalMpkgBytes()));
        assertEquals("123456789", box.job().cleanupWallpaperId);
        assertTrue(box.file(box.job()).isFile());

        Outbox reloaded = new Outbox(dir);
        assertNotNull(reloaded.job());
        assertEquals("123456789", reloaded.job().cleanupWallpaperId);

        Outbox.Job claimed = reloaded.claim();
        assertNotNull(claimed);
        assertEquals("123456789", claimed.cleanupWallpaperId);
        assertTrue(reloaded.sent(claimed.id));
        assertEquals("123456789", reloaded.job().cleanupWallpaperId);
        assertFalse(reloaded.file(claimed).exists());
    }

    private static byte[] minimalMpkgBytes() throws Exception {
        byte[] project = "{\"title\":\"Remielle Dan\",\"type\":\"video\",\"file\":\"v.mp4\",\"preview\":\"p.jpg\"}"
                .getBytes(StandardCharsets.UTF_8);
        byte[] video = new byte[64];
        byte[] preview = new byte[16];
        byte[][] names = {
                "project.json".getBytes(StandardCharsets.UTF_8),
                "v.mp4".getBytes(StandardCharsets.UTF_8),
                "p.jpg".getBytes(StandardCharsets.UTF_8),
        };
        byte[][] payloads = {project, video, preview};
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeLeInt(out, 8);
        out.write("PKGM0001".getBytes(StandardCharsets.US_ASCII));
        writeLeInt(out, names.length);
        int offset = 0;
        for (int i = 0; i < names.length; i++) {
            writeLeInt(out, names[i].length);
            out.write(names[i]);
            writeLeInt(out, offset);
            writeLeInt(out, payloads[i].length);
            offset += payloads[i].length;
        }
        for (byte[] p : payloads) {
            out.write(p);
        }
        return out.toByteArray();
    }

    private static void writeLeInt(ByteArrayOutputStream out, int value) {
        byte[] buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
        out.write(buf, 0, 4);
    }
}
