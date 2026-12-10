package cn.mirage.mobilehelper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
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
import java.util.List;
import java.util.UUID;

public final class TransferQueueAndFilterTest {
    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void peerTransferQueue_enforcesFifoDedupPrioritizeCancelRetryAndPrune() {
        PeerTransferQueue queue = new PeerTransferQueue();

        PeerTransferQueue.OutboundRequest r1 = req("id-1", "wp-1", "dev-a");
        PeerTransferQueue.OutboundRequest r2 = req("id-2", "wp-2", "dev-a");
        PeerTransferQueue.OutboundRequest r3 = req("id-3", "wp-3", "dev-b");
        PeerTransferQueue.OutboundRequest dupActive = req("id-dup-1", "wp-1", "dev-a");
        PeerTransferQueue.OutboundRequest dupQueued = req("id-dup-2", "wp-2", "dev-a");

        // First request starts immediately when idle.
        PeerTransferQueue.EnqueueOutcome o1 = queue.enqueue(r1, false);
        assertEquals(PeerTransferQueue.EnqueueStatus.STARTED, o1.status());
        assertEquals(0, o1.queuePosition());
        assertEquals(r1, queue.activeOutbound());

        // Subsequent requests enqueue in FIFO order; duplicates are rejected.
        assertEquals(PeerTransferQueue.EnqueueStatus.DUPLICATE, queue.enqueue(dupActive, true).status());
        PeerTransferQueue.EnqueueOutcome o2 = queue.enqueue(r2, true);
        assertEquals(PeerTransferQueue.EnqueueStatus.QUEUED, o2.status());
        assertEquals(1, o2.queuePosition());
        assertEquals(PeerTransferQueue.EnqueueStatus.DUPLICATE, queue.enqueue(dupQueued, true).status());
        PeerTransferQueue.EnqueueOutcome o3 = queue.enqueue(r3, true);
        assertEquals(PeerTransferQueue.EnqueueStatus.QUEUED, o3.status());
        assertEquals(2, o3.queuePosition());

        // Prioritize moves r3 ahead of r2.
        assertTrue(queue.prioritizeQueued("id-3"));
        assertEquals(List.of(r3, r2), queue.queuedSnapshot());
        assertFalse(queue.prioritizeQueued("id-missing"));

        // Failure archives active transfer and promotes next queued item via pollNext.
        queue.finishActive("id-1", false, false, "Connection reset");
        assertNull(queue.activeOutbound());
        assertEquals(1, queue.failedCount());
        assertEquals("Connection reset", queue.failedSnapshot().get(0).errorMessage());

        PeerTransferQueue.OutboundRequest promoted = queue.pollNext();
        assertEquals(r3, promoted);
        assertEquals(1, queue.queuedCount());

        // Retry pops failed transfer with a fresh transferId and queues it behind active transfer.
        PeerTransferQueue.OutboundRequest retryReq = queue.popFailedForRetry("id-1");
        assertNotNull(retryReq);
        assertNotEquals("id-1", retryReq.transferId());
        assertEquals("wp-1", retryReq.wallpaperId());
        assertEquals(0, queue.failedCount());
        assertEquals(PeerTransferQueue.EnqueueStatus.QUEUED, queue.enqueue(retryReq, true).status());

        // Cancel a single queued transfer.
        assertEquals(r2, queue.cancelQueued("id-2"));
        assertEquals(1, queue.queuedCount());

        // Successful finish does not archive into failed history.
        queue.finishActive("id-3", true, false, "");
        assertEquals(0, queue.failedCount());

        // Remove for peer prunes queued and failed entries for that device only.
        PeerTransferQueue.OutboundRequest otherPeer = req("id-4", "wp-4", "dev-c");
        queue.enqueue(otherPeer, true);
        List<PeerTransferQueue.OutboundRequest> pruned = queue.removeForPeer("dev-a");
        assertEquals(1, pruned.size());
        assertEquals("wp-1", pruned.get(0).wallpaperId());
        assertEquals(1, queue.queuedCount());
        assertEquals("dev-c", queue.queuedSnapshot().get(0).targetDeviceId());

        // Clear queued returns removed list and empties queue.
        assertEquals(1, queue.clearQueued().size());
        assertEquals(0, queue.queuedCount());
    }

    @Test
    public void peerTransferQueue_capsFailedHistoryAndSkipsCancelled() {
        PeerTransferQueue queue = new PeerTransferQueue();
        PeerTransferQueue.OutboundRequest cancelled = req("c-1", "wp-c", "dev-a");
        queue.enqueue(cancelled, false);
        queue.finishActive("c-1", false, true, "Cancelled");
        assertEquals(0, queue.failedCount());

        for (int i = 0; i < PeerTransferQueue.MAX_FAILED_HISTORY + 5; i++) {
            String tid = "t-" + i;
            PeerTransferQueue.OutboundRequest r = req(tid, "wp-" + i, "dev-a");
            assertEquals(PeerTransferQueue.EnqueueStatus.STARTED, queue.enqueue(r, false).status());
            queue.finishActive(tid, false, false, "Err " + i);
        }
        assertEquals(PeerTransferQueue.MAX_FAILED_HISTORY, queue.failedCount());
        assertEquals("wp-" + (PeerTransferQueue.MAX_FAILED_HISTORY + 4),
                queue.failedSnapshot().get(0).request().wallpaperId());
        assertTrue(queue.removeFailed(queue.failedSnapshot().get(0).request().transferId()));
        assertEquals(PeerTransferQueue.MAX_FAILED_HISTORY - 1, queue.failedCount());
        queue.clearFailed();
        assertEquals(0, queue.failedCount());
    }

    @Test
    public void officialOutbox_queuesPromotesReordersRetriesAndPersistsAcrossReload() throws Exception {
        File dir = tempFolder.newFolder("outbox-queue-test");
        Outbox box = new Outbox(dir);

        // Start active transfer #1.
        Outbox.Job j1 = box.begin("dev-1", "One", "");
        box.importFile(j1, new ByteArrayInputStream(minimalMpkgBytes("One")));
        assertEquals(Outbox.State.WAITING, box.job().state);

        // Enqueue #2 and #3 while #1 is active.
        Outbox.Job j2 = box.enqueueFromStream(
                "dev-1", "Two", "", new ByteArrayInputStream(minimalMpkgBytes("Two")));
        Outbox.Job j3 = box.enqueueFromStream(
                "dev-2", "Three", "", new ByteArrayInputStream(minimalMpkgBytes("Three")));
        assertEquals(2, box.queuedCount());
        assertTrue(box.file(j2).isFile());
        assertTrue(box.file(j3).isFile());

        // Prioritize #3 ahead of #2 and verify persistence across reload.
        assertTrue(box.prioritizeQueued(j3.id));
        Outbox reloaded = new Outbox(dir);
        assertEquals(j1.id, reloaded.job().id);
        assertEquals(2, reloaded.queuedCount());
        assertEquals(j3.id, reloaded.queuedJobs().get(0).id);
        assertEquals(j2.id, reloaded.queuedJobs().get(1).id);
        assertTrue(reloaded.file(j2).isFile());
        assertTrue(reloaded.file(j3).isFile());

        // Sending #1 deletes #1's file and promotes #3 to WAITING.
        Outbox.Job claimed1 = reloaded.claim();
        assertNotNull(claimed1);
        assertTrue(reloaded.sent(claimed1.id));
        assertFalse(reloaded.file(j1).exists());
        assertEquals(j3.id, reloaded.job().id);
        assertEquals(Outbox.State.WAITING, reloaded.job().state);
        assertEquals(1, reloaded.queuedCount());

        // Failing #3 archives #3 into failedJobs (keeping its .mpkg) and promotes #2 to WAITING.
        Outbox.Job claimed3 = reloaded.claim();
        assertNotNull(claimed3);
        assertTrue(reloaded.fail(claimed3.id, "Socket closed"));
        assertEquals(j2.id, reloaded.job().id);
        assertEquals(Outbox.State.WAITING, reloaded.job().state);
        assertEquals(0, reloaded.queuedCount());
        assertEquals(1, reloaded.failedJobs().size());
        assertEquals(j3.id, reloaded.failedJobs().get(0).id);
        assertTrue(reloaded.file(j3).isFile());

        // Retrying #3 while #2 is active puts #3 back into pendingQueue.
        Outbox.Job retried3 = reloaded.retryJob(j3.id);
        assertNotNull(retried3);
        assertEquals(1, reloaded.queuedCount());
        assertEquals(0, reloaded.failedJobs().size());

        // Cancelling #2 promotes #3 to current.
        Outbox.Job cancelled2 = reloaded.cancel();
        assertNotNull(cancelled2);
        assertEquals(j2.id, cancelled2.id);
        assertEquals(j3.id, reloaded.job().id);
        assertEquals(0, reloaded.queuedCount());

        // Enqueue another for dev-2 and purgeForTarget cleans both active and queued for dev-2.
        Outbox.Job j4 = reloaded.enqueueFromStream(
                "dev-2", "Four", "", new ByteArrayInputStream(minimalMpkgBytes("Four")));
        assertEquals(1, reloaded.queuedCount());
        Outbox.Job purged = reloaded.purgeForTarget("dev-2");
        assertNotNull(purged);
        assertEquals(j3.id, purged.id);
        assertEquals(0, reloaded.queuedCount());
        assertFalse(reloaded.file(j4).exists());

        // Test cancelAll clears queued items and cancels active item.
        Outbox.Job j5 = reloaded.enqueueFromStream(
                "dev-1", "Five", "", new ByteArrayInputStream(minimalMpkgBytes("Five")));
        Outbox.Job j6 = reloaded.enqueueFromStream(
                "dev-1", "Six", "", new ByteArrayInputStream(minimalMpkgBytes("Six")));
        assertEquals(j5.id, reloaded.job().id);
        assertEquals(1, reloaded.queuedCount());
        reloaded.cancelAll();
        assertEquals(0, reloaded.queuedCount());
        assertFalse(reloaded.job().active());
        assertFalse(reloaded.file(j6).exists());
    }

    @Test
    public void transferBarState_tracksQueuedCountForPeerAndOfficialChannels() throws Exception {
        String id = UUID.randomUUID().toString();
        PeerSyncService.TransferSnapshot active = new PeerSyncService.TransferSnapshot(
                true, false, false, id, "Wall", "Tablet",
                50L, 100L, "v.mp4", false, "", "");
        PeerTransferBarState s0 = PeerTransferBarState.from(active, "", 0);
        PeerTransferBarState s3 = PeerTransferBarState.from(active, "", 3);
        PeerTransferBarState sNeg = PeerTransferBarState.from(active, "", -5);
        assertNotNull(s0);
        assertNotNull(s3);
        assertNotNull(sNeg);
        assertEquals(0, s0.queuedCount);
        assertEquals(3, s3.queuedCount);
        assertEquals(0, sNeg.queuedCount);
        assertNotEquals(s0, s3);

        File dir = tempFolder.newFolder("outbox-bar-test");
        Outbox box = new Outbox(dir);
        Outbox.Job j1 = box.begin("dev-1", "Official");
        box.importFile(j1, new ByteArrayInputStream(minimalMpkgBytes("Official")));
        PeerTransferBarState officialState = PeerTransferBarState.fromOfficialJob(
                box.job(), "Official App", box.job().id, "", 2);
        assertNotNull(officialState);
        assertEquals(2, officialState.queuedCount);
    }

    @Test
    public void wallpaperFilters_supportsMultiSelectTypesAndRatingsIncludingUnknown() {
        assertTrue(WallpaperFilters.isAllSelection(null));
        assertTrue(WallpaperFilters.isAllSelection(new int[0]));
        assertTrue(WallpaperFilters.isAllSelection(new int[]{0}));
        assertFalse(WallpaperFilters.isAllSelection(new int[]{1, 2}));

        assertArrayEquals(new int[]{0}, WallpaperFilters.normalizeSelection(null, 6));
        assertArrayEquals(new int[]{0}, WallpaperFilters.normalizeSelection(new int[]{0, 2}, 6));
        assertArrayEquals(new int[]{1, 3}, WallpaperFilters.normalizeSelection(new int[]{3, 1, 1, 99, -1}, 6));
        assertArrayEquals(new int[]{0}, WallpaperFilters.normalizeSelection(new int[]{99, -1}, 6));

        WorkshopTasks.Downloaded videoE = downloaded("1", "video", "Everyone");
        WorkshopTasks.Downloaded sceneM = downloaded("2", "scene", "Mature");
        WorkshopTasks.Downloaded webQ = downloaded("3", "web", "Questionable");
        WorkshopTasks.Downloaded customU = downloaded("4", "application", "");

        // Multi-type: Video (1) + Scene (2), All ratings (0).
        int[] videoAndScene = {1, 2};
        assertTrue(WallpaperFilters.matches(videoE, videoAndScene, new int[]{0}));
        assertTrue(WallpaperFilters.matches(sceneM, videoAndScene, new int[]{0}));
        assertFalse(WallpaperFilters.matches(webQ, videoAndScene, new int[]{0}));
        assertFalse(WallpaperFilters.matches(customU, videoAndScene, new int[]{0}));

        // Multi-type + Multi-rating: Video (1) + Other (5) AND Everyone (1) + Unrated (4).
        int[] videoAndOther = {1, 5};
        int[] everyoneAndUnrated = {1, 4};
        assertTrue(WallpaperFilters.matches(videoE, videoAndOther, everyoneAndUnrated));
        assertTrue(WallpaperFilters.matches(customU, videoAndOther, everyoneAndUnrated));
        assertFalse(WallpaperFilters.matches(sceneM, videoAndOther, everyoneAndUnrated));
        assertFalse(WallpaperFilters.matches(webQ, videoAndOther, everyoneAndUnrated));

        String[] labels = {"All", "Video", "Scene", "Web", "Preset", "Other"};
        assertEquals("", WallpaperFilters.formatSelectionSummary(new int[]{0}, labels));
        assertEquals("Video", WallpaperFilters.formatSelectionSummary(new int[]{1}, labels));
        String expectedPair = AppLocale.isEnglish() ? "Video / Scene" : "Video、Scene";
        assertEquals(expectedPair, WallpaperFilters.formatSelectionSummary(new int[]{1, 2}, labels));
    }

    private static PeerTransferQueue.OutboundRequest req(String tid, String wid, String devId) {
        return new PeerTransferQueue.OutboundRequest(
                tid, wid, "Title " + wid, 1024L,
                "192.168.1.10", 17420, devId, "Peer " + devId,
                List.of("video", "scene"), null, null);
    }

    private static WorkshopTasks.Downloaded downloaded(String id, String type, String rating) {
        WorkshopTasks.Downloaded item = new WorkshopTasks.Downloaded();
        item.id = id;
        item.title = "Title " + id;
        item.type = type;
        item.rating = rating;
        item.size = 1024L;
        return item;
    }

    private static byte[] minimalMpkgBytes(String title) throws Exception {
        byte[] project = ("{\"title\":\"" + title + "\",\"type\":\"video\",\"file\":\"v.mp4\",\"preview\":\"p.jpg\"}")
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
        out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array());
    }
}
