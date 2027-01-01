package cn.mirage.mobilehelper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import cn.mirage.mobilehelper.protocol.Outbox;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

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

    @Test
    public void downloadedLibraryOrder_appliesMovesPrunesAndPlacesNewItemsFirst() {
        WorkshopTasks.Downloaded a = downloaded("a", "video", "Everyone");
        WorkshopTasks.Downloaded b = downloaded("b", "scene", "Everyone");
        WorkshopTasks.Downloaded c = downloaded("c", "web", "Everyone");
        WorkshopTasks.Downloaded d = downloaded("d", "video", "Mature");

        // Saved order rearranges existing items; newly arrived item "d" appears first.
        List<WorkshopTasks.Downloaded> ordered = DownloadedLibraryOrder.applyOrder(
                List.of(d, a, b, c), List.of("c", "a", "b"));
        assertEquals(List.of("d", "c", "a", "b"), DownloadedLibraryOrder.extractIds(ordered));

        // Forward and backward moveId work on full order even when dragging within a filtered subset.
        List<String> movedForward = DownloadedLibraryOrder.moveId(List.of("d", "c", "a", "b"), "d", "a");
        assertEquals(List.of("c", "a", "d", "b"), movedForward);
        List<String> movedBackward = DownloadedLibraryOrder.moveId(movedForward, "b", "c");
        assertEquals(List.of("b", "c", "a", "d"), movedBackward);

        // JSON parsing ignores corrupt payloads and deduplicates valid arrays.
        assertEquals(List.of(), DownloadedLibraryOrder.parseJson("not-json"));
        assertEquals(List.of("x", "y"), DownloadedLibraryOrder.parseJson("[\"x\",\"y\",\"x\",\"\"]"));

        // Prune removes deleted IDs while keeping custom order.
        assertEquals(List.of("b", "d"), DownloadedLibraryOrder.pruneMissing(movedBackward, List.of("d", "b")));
    }

    @Test
    public void wallpaperGridHitTest_mapsCoordinatesAcrossLtrRtlAndLeadingTiles() {
        // 4 columns, width=850, cellSide=200, gap=10 -> gridWidth=830, startX=10, stride=210.
        assertEquals(0, WallpaperGrid.hitTestItemSlot(50f, 50f, 850, 4, 200, 10, 0, 10, false));
        assertEquals(1, WallpaperGrid.hitTestItemSlot(250f, 50f, 850, 4, 200, 10, 0, 10, false));
        assertEquals(5, WallpaperGrid.hitTestItemSlot(250f, 260f, 850, 4, 200, 10, 0, 10, false));
        // With 2 leading download tiles, slot 2 maps to item 0 and slot 5 maps to item 3.
        assertEquals(0, WallpaperGrid.hitTestItemSlot(50f, 50f, 850, 4, 200, 10, 2, 10, false));
        assertEquals(0, WallpaperGrid.hitTestItemSlot(460f, 50f, 850, 4, 200, 10, 2, 10, false));
        assertEquals(3, WallpaperGrid.hitTestItemSlot(250f, 260f, 850, 4, 200, 10, 2, 10, false));
        // RTL reverses column index within each row.
        assertEquals(3, WallpaperGrid.hitTestItemSlot(50f, 50f, 850, 4, 200, 10, 0, 10, true));
        // Out-of-bounds drags clamp cleanly to the last item.
        assertEquals(9, WallpaperGrid.hitTestItemSlot(999f, 999f, 850, 4, 200, 10, 0, 10, false));
    }

    @Test
    public void queueReorder_worksAcrossPeerOfficialDownloadConversionAndBakeQueues() throws Exception {
        // 1. Peer transfer queue moveQueued (up and down + pollNext order).
        PeerTransferQueue peerQueue = new PeerTransferQueue();
        peerQueue.enqueue(req("p0", "w0", "dev"), false);
        PeerTransferQueue.OutboundRequest p1 = req("p1", "w1", "dev");
        PeerTransferQueue.OutboundRequest p2 = req("p2", "w2", "dev");
        PeerTransferQueue.OutboundRequest p3 = req("p3", "w3", "dev");
        peerQueue.enqueue(p1, true);
        peerQueue.enqueue(p2, true);
        peerQueue.enqueue(p3, true);
        assertTrue(peerQueue.moveQueued("p3", "p1"));
        assertEquals(List.of(p3, p1, p2), peerQueue.queuedSnapshot());
        assertTrue(peerQueue.moveQueued("p3", "p2"));
        assertEquals(List.of(p1, p2, p3), peerQueue.queuedSnapshot());
        assertFalse(peerQueue.moveQueued("p1", "p1"));
        assertFalse(peerQueue.moveQueued("missing", "p2"));

        // 2. Official Outbox reorderQueued persists across reload.
        File dir = tempFolder.newFolder("outbox-reorder-test");
        Outbox box = new Outbox(dir);
        Outbox.Job o0 = box.begin("dev-1", "Active", "");
        box.importFile(o0, new ByteArrayInputStream(minimalMpkgBytes("Active")));
        Outbox.Job o1 = box.enqueueFromStream(
                "dev-1", "One", "", new ByteArrayInputStream(minimalMpkgBytes("One")));
        Outbox.Job o2 = box.enqueueFromStream(
                "dev-1", "Two", "", new ByteArrayInputStream(minimalMpkgBytes("Two")));
        Outbox.Job o3 = box.enqueueFromStream(
                "dev-1", "Three", "", new ByteArrayInputStream(minimalMpkgBytes("Three")));
        assertTrue(box.reorderQueued(o3.id, o1.id));
        Outbox reloaded = new Outbox(dir);
        assertEquals(List.of(o3.id, o1.id, o2.id),
                reloaded.queuedJobs().stream().map(j -> j.id).toList());
        assertTrue(reloaded.reorderQueued(o3.id, o2.id));
        assertEquals(List.of(o1.id, o2.id, o3.id),
                reloaded.queuedJobs().stream().map(j -> j.id).toList());

        // 3. WorkshopTasks reorderQueued across DOWNLOAD, CONVERSION, and BAKE queues.
        SharedPreferences prefs = new InMemoryPrefs();
        for (WorkshopTasks.Queue lane : WorkshopTasks.Queue.values()) {
            WorkshopTasks.Job a = workshopJob("101", lane);
            WorkshopTasks.Job b = workshopJob("102", lane);
            WorkshopTasks.Job c = workshopJob("103", lane);
            assertTrue(WorkshopTasks.enqueue(prefs, false, a));
            assertTrue(WorkshopTasks.enqueue(prefs, false, b));
            assertTrue(WorkshopTasks.enqueue(prefs, false, c));
            assertTrue(WorkshopTasks.reorderQueued(prefs, lane, c.progressKey(), a.progressKey()));
            assertEquals(List.of("103", "101", "102"),
                    WorkshopTasks.queued(prefs, lane).stream().map(j -> j.id).toList());
            assertTrue(WorkshopTasks.reorderQueued(prefs, lane, c.progressKey(), b.progressKey()));
            assertEquals(List.of("101", "102", "103"),
                    WorkshopTasks.queued(prefs, lane).stream().map(j -> j.id).toList());
            assertFalse(WorkshopTasks.reorderQueued(prefs, lane, a.progressKey(), a.progressKey()));
        }
    }

    @Test
    public void batchSkipsItemsInstalledWhileWaitingForTheDiskWorker() throws Exception {
        InMemoryPrefs prefs = new InMemoryPrefs();
        File root = tempFolder.getRoot();
        var batch = List.of(downloadJob("100", false), downloadJob("101", false),
                downloadJob("102", false), downloadJob("103", false));
        var contents = Files.createDirectories(root.toPath().resolve("content/100"));
        byte[] project = "{}".getBytes(StandardCharsets.UTF_8);
        Files.write(contents.resolve("project.json"), project);
        var packages = Files.createDirectory(root.toPath().resolve("packages"));
        Files.write(packages.resolve("101.mpkg"), new byte[]{1});
        Files.createFile(packages.resolve("102.mpkg"));
        Files.createDirectories(root.toPath().resolve(".staging/103"));
        Files.write(root.toPath().resolve(".staging/103/project.json"), project);
        var result = WorkshopTasks.enqueueDownloads(prefs, root, false, batch);
        assertEquals(2, result.enqueued());
        assertEquals(List.of("102", "103"), WorkshopTasks.queued(prefs, WorkshopTasks.Queue.DOWNLOAD)
                .stream().map(job -> job.id).toList());
        assertEquals(1, prefs.commits);
    }

    @Test
    public void batchRechecksIfASelectedDownloadFinishesDuringTheFileProbe() throws Exception {
        InMemoryPrefs prefs = new InMemoryPrefs();
        File root = tempFolder.getRoot();
        File content = tempFolder.newFolder("content");
        File staged = tempFolder.newFolder("staged");
        Files.write(staged.toPath().resolve("project.json"), "{}".getBytes(StandardCharsets.UTF_8));
        var active = downloadJob("100", false);
        active.state = "DOWNLOADING";
        WorkshopTasks.save(prefs, active);
        var batch = new AbstractList<WorkshopTasks.Job>() {
            @Override public int size() { return 2; }
            @Override public WorkshopTasks.Job get(int index) {
                assertFalse(Thread.holdsLock(WorkshopTasks.class));
                if (index == 1 && active.running()) {
                    assertTrue(staged.renameTo(new File(content, "100")));
                    active.state = "RAW";
                    WorkshopTasks.save(prefs, active);
                }
                return downloadJob(Integer.toString(100 + index), false);
            }
        };
        var result = WorkshopTasks.enqueueDownloads(prefs, root, false, batch);
        assertEquals(1, result.enqueued());
        assertEquals("101", WorkshopTasks.queued(prefs, WorkshopTasks.Queue.DOWNLOAD).get(0).id);
    }

    @Test
    public void batchRestoresPendingAndFailedHistoryWhenCommitFailsAfterUpdatingMemory() {
        InMemoryPrefs prefs = new InMemoryPrefs();
        assertTrue(WorkshopTasks.enqueue(prefs, false, downloadJob("100", false)));
        var failed = downloadJob("101", false);
        failed.state = "FAILED";
        WorkshopTasks.save(prefs, failed);
        var before = prefs.getAll();
        var batch = List.of(downloadJob("101", false), downloadJob("102", false));
        prefs.failNextCommit = true;
        File root = tempFolder.getRoot();
        assertThrows(IllegalStateException.class, () -> WorkshopTasks.enqueueDownloads(prefs, root, false, batch));
        assertEquals(before, prefs.getAll());
        assertEquals(2, WorkshopTasks.enqueueDownloads(prefs, root, false, batch).enqueued());
        assertTrue(WorkshopTasks.failed(prefs, WorkshopTasks.Queue.DOWNLOAD).isEmpty());
    }

    @Test
    public void batchDownloadsReadAndCommitOnceForBothModes() {
        WorkshopTasks.Queue lane = WorkshopTasks.Queue.DOWNLOAD;
        for (boolean direct : new boolean[]{false, true}) {
            InMemoryPrefs prefs = new InMemoryPrefs();
            var batch = IntStream.range(100, 120)
                    .mapToObj(i -> downloadJob(Integer.toString(i), direct)).toList();
            var result = WorkshopTasks.enqueueDownloads(prefs, tempFolder.getRoot(), direct, batch);
            assertEquals(20, result.enqueued());
            assertEquals(!direct || DirectWorkshop.available(), result.canStart());
            assertEquals(1, prefs.commits);
            assertEquals(1, prefs.pendingReads);
            var queued = WorkshopTasks.queued(prefs, lane);
            assertEquals(batch.stream().map(j -> j.id).toList(), queued.stream().map(j -> j.id).toList());
            assertTrue(queued.stream().allMatch(job -> job.queued() && job.directDownload == direct
                    && job.downloadOnly && !job.instance.isEmpty()));
            assertEquals(20L, queued.stream().map(j -> j.instance).distinct().count());
            assertEquals(0, WorkshopTasks.enqueueDownloads(prefs, tempFolder.getRoot(), direct, batch).enqueued());
            assertEquals(1, prefs.commits);
        }
    }

    @Test
    public void batchDownloadsRespectPausedCurrentModeDuplicatesAndFailedHistory() {
        InMemoryPrefs prefs = new InMemoryPrefs();
        WorkshopTasks.Queue lane = WorkshopTasks.Queue.DOWNLOAD;
        var paused = downloadJob("100", false);
        paused.state = "PAUSED";
        WorkshopTasks.save(prefs, paused);
        assertTrue(WorkshopTasks.enqueue(prefs, false, downloadJob("101", false)));
        assertTrue(WorkshopTasks.enqueue(prefs, true, downloadJob("102", true)));
        for (String id : List.of("103", "104")) {
            var failed = downloadJob(id, false);
            failed.state = "FAILED";
            WorkshopTasks.save(prefs, failed);
        }
        int before = prefs.commits;
        var result = WorkshopTasks.enqueueDownloads(prefs, tempFolder.getRoot(), false, List.of(
                downloadJob("100", false), downloadJob("101", false),
                downloadJob("103", false), downloadJob("103", false),
                downloadJob("invalid", false), downloadJob("102", false),
                downloadJob("106", true), workshopJob("107", WorkshopTasks.Queue.CONVERSION)));
        assertEquals(2, result.enqueued());
        assertFalse(result.canStart());
        assertEquals(before + 1, prefs.commits);
        assertTrue(WorkshopTasks.read(prefs, lane).paused());
        assertEquals(List.of("101", "102", "103", "102"),
                WorkshopTasks.queued(prefs, lane).stream().map(j -> j.id).toList());
        assertEquals(List.of("104"), WorkshopTasks.failed(prefs, lane).stream().map(j -> j.id).toList());
    }

    @Test
    public void rejectedBatchRetriesAcrossRestartUntilAnActualClaimInTheSameMode() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            InMemoryPrefs prefs = new InMemoryPrefs();
            var batch = List.of(downloadJob("201", direct), downloadJob("202", direct));
            assertNull(WorkshopTasks.pendingBatchKey(prefs, direct));
            WorkshopTasks.enqueueDownloads(prefs, tempFolder.getRoot(), direct, batch);

            InMemoryPrefs restored = new InMemoryPrefs();
            restored.map.putAll(prefs.map);
            assertNull(WorkshopTasks.pendingBatchKey(restored, !direct));
            String key = WorkshopTasks.pendingBatchKey(restored, direct);
            assertEquals(batch.get(0).instance, key);
            assertEquals(key, WorkshopTasks.pendingBatchKey(restored, direct));
            var started = WorkshopTasks.claimQueued(restored, WorkshopTasks.Queue.DOWNLOAD,
                    key, direct, true);
            started.state = "RAW";
            WorkshopTasks.save(restored, started);
            assertNull(WorkshopTasks.pendingBatchKey(restored, direct));
        }
    }

    @Test
    public void rejectedBatchNeverReactivatesPausedCancelledOrReplacementJobs() throws Exception {
        InMemoryPrefs prefs = new InMemoryPrefs();
        var batch = List.of(downloadJob("301", false));
        WorkshopTasks.enqueueDownloads(prefs, tempFolder.getRoot(), false, batch);
        var paused = downloadJob("302", false);
        paused.state = "PAUSED";
        WorkshopTasks.save(prefs, paused);
        assertNull(WorkshopTasks.pendingBatchKey(prefs, false));
        String key = batch.get(0).instance;
        assertNull(WorkshopTasks.claimQueued(prefs, WorkshopTasks.Queue.DOWNLOAD, key, false, true));

        prefs.edit().remove(WorkshopTasks.Queue.DOWNLOAD.currentKey)
                .remove(WorkshopTasks.Queue.DOWNLOAD.pendingKey).apply();
        assertTrue(WorkshopTasks.enqueue(prefs, false, downloadJob("301", false)));
        assertNull(WorkshopTasks.claimQueued(prefs, WorkshopTasks.Queue.DOWNLOAD, key, false, true));
        assertNull(WorkshopTasks.pendingBatchKey(prefs, false));
    }

    @Test
    public void changingLoginOrModePausesOnlyTheDeferredBatch() throws Exception {
        InMemoryPrefs prefs = new InMemoryPrefs();
        assertTrue(WorkshopTasks.enqueue(prefs, false, downloadJob("401", false)));
        var batch = List.of(downloadJob("401", false), downloadJob("402", false));
        WorkshopTasks.enqueueDownloads(prefs, tempFolder.getRoot(), false, batch);
        WorkshopTasks.invalidateBatchStart(prefs);
        assertNull(WorkshopTasks.pendingBatchKey(prefs, false));
        var jobs = WorkshopTasks.queued(prefs, WorkshopTasks.Queue.DOWNLOAD);
        assertTrue(jobs.get(0).queued());
        assertTrue(jobs.get(1).paused());
        assertFalse(jobs.get(1).autoResumesOnSteam());
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        String key = jobs.get(1).instance;
        var prior = WorkshopTasks.claim(prefs, lane, null, false);
        assertEquals("401", prior.id);
        prior.state = "RAW";
        WorkshopTasks.save(prefs, prior);
        assertNull(WorkshopTasks.claim(prefs, lane, null, false));
        assertNull(WorkshopTasks.claimQueued(prefs, lane, key, false, true));
        assertNull(WorkshopTasks.claimQueued(prefs, lane, key, true));
        assertEquals(key, WorkshopTasks.claimQueued(prefs, lane, key, false).instance);
    }

    @Test
    public void failedBatchClaimRestoresPendingWorkAndPreservesQueueOrder() throws Exception {
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        InMemoryPrefs prefs = new InMemoryPrefs();
        var other = downloadJob("501", false);
        assertTrue(WorkshopTasks.enqueue(prefs, false, other));
        var submitted = WorkshopTasks.enqueueDownloads(
                prefs, tempFolder.getRoot(), false, List.of(downloadJob("502", false)));
        String key = submitted.startKey();
        assertNotNull(key);
        assertNull(WorkshopTasks.claimQueued(prefs, lane, other.instance, false, true));
        assertNull(WorkshopTasks.claimQueued(prefs, lane, key, true, true));
        var before = prefs.getAll();
        prefs.failNextCommit = true;
        assertNull(WorkshopTasks.claimQueued(prefs, lane, key, false, true));
        assertEquals(before, prefs.getAll());
        assertNull(WorkshopTasks.read(prefs, lane));
        assertEquals(key, WorkshopTasks.pendingBatchKey(prefs, false));
        var first = WorkshopTasks.claimQueued(prefs, lane, key, false, true);
        assertEquals(other.instance, first.instance);
        assertEquals(key, WorkshopTasks.queued(prefs, lane).get(0).instance);
        assertNull(WorkshopTasks.claimQueued(prefs, lane, key, false, true));
        first.state = "RAW";
        WorkshopTasks.save(prefs, first);
        assertEquals(key, WorkshopTasks.pendingBatchKey(prefs, false));
        assertEquals(key, WorkshopTasks.claimQueued(prefs, lane, key, false, true).instance);
        assertNull(WorkshopTasks.pendingBatchKey(prefs, false));
        assertNull(WorkshopTasks.claimQueued(prefs, lane, key, false, true));
    }

    private static final class QueueContext extends ContextWrapper {
        private final File home;
        private final InMemoryPrefs prefs = new InMemoryPrefs();
        private Runnable beforeFileAccess;

        QueueContext(File home) {
            super(null);
            this.home = home;
            prefs.map.put("separateQueues", true);
        }

        @Override public QueueContext getApplicationContext() { return this; }
        @Override public QueueContext createDeviceProtectedStorageContext() { return this; }
        @Override public boolean isDeviceProtectedStorage() { return true; }
        @Override public File getNoBackupFilesDir() { return home; }

        @Override public File getFilesDir() {
            if (beforeFileAccess != null) {
                Runnable check = beforeFileAccess;
                beforeFileAccess = null;
                check.run();
            }
            return home;
        }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }

    @Test
    public void failedQueueCancellationKeepsFilesAndMarkersUntilSuccessfulRetry() throws Exception {
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        for (boolean direct : List.of(true, false)) {
            var app = new QueueContext(tempFolder.newFolder());
            var item = downloadJob("601", direct);
            var root = WorkshopTasks.root(app);
            WorkshopTasks.enqueueDownloads(app.prefs, root, direct, List.of(item));
            var folder = root.toPath().resolve(direct ? "content/.direct-staging/601" : ".staging/601");
            var partial = Files.createFile(Files.createDirectories(folder).resolve("partial"));
            var before = app.prefs.getAll();
            app.prefs.failNextCommit = true;
            assertEquals(WorkshopTasks.CancelResult.WRITE_FAILED,
                    WorkshopTasks.cancelInactive(app, lane, item.instance));
            assertEquals(before, app.prefs.getAll());
            assertTrue(Files.exists(partial));
            assertEquals(item.instance, WorkshopTasks.pendingBatchKey(app.prefs, direct));
            assertTrue(WorkshopTasks.cancelQueued(app, lane, item.instance));
            assertFalse(Files.exists(partial));
            assertFalse(WorkshopTasks.hasDeferredBatch(app));

            var restored = new InMemoryPrefs();
            restored.map.putAll(app.prefs.map);
            assertNull(WorkshopTasks.pendingBatchKey(restored, direct));
            assertNull(WorkshopTasks.claimQueued(restored, lane, item.instance, direct, true));
            assertTrue(WorkshopTasks.queued(restored, lane).isEmpty());
        }
    }

    @Test
    public void activeCancellationChecksPersistenceAndInstanceBeforeDeletingStaging() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var active = downloadJob("603", direct);
            active.instance = "current";
            active.state = "DOWNLOADING";
            WorkshopTasks.save(app.prefs, active);
            var root = WorkshopTasks.root(app);
            var folder = root.toPath().resolve(direct ? "content/.direct-staging/603" : ".staging/603");
            var partial = Files.createFile(Files.createDirectories(folder).resolve("partial"));
            var cancelled = downloadJob("603", direct);
            cancelled.state = "CANCELLED";
            cancelled.instance = "previous";
            assertEquals(WorkshopTasks.CancelResult.NOT_FOUND,
                    WorkshopTasks.finishActiveCancellation(app, cancelled, true));
            assertTrue(Files.exists(partial));
            cancelled.instance = active.instance;
            app.prefs.failNextCommit = true;
            assertEquals(WorkshopTasks.CancelResult.WRITE_FAILED,
                    WorkshopTasks.finishActiveCancellation(app, cancelled, true));
            assertTrue(Files.exists(partial));
            assertEquals(active.instance, WorkshopTasks.read(app, active.queue()).instance);
            assertEquals(WorkshopTasks.CancelResult.REMOVED,
                    WorkshopTasks.finishActiveCancellation(app, cancelled, true));
            assertFalse(Files.exists(partial));
            assertNull(WorkshopTasks.read(app, active.queue()));
        }
    }

    @Test
    public void failedCancellationOfStoppedJobsPreservesCurrentOrFailedRecord() throws Exception {
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        for (String state : List.of("PAUSED", "FAILED")) {
            var app = new QueueContext(tempFolder.newFolder());
            var job = downloadJob("602", false);
            job.state = state;
            WorkshopTasks.save(app.prefs, job);
            var before = app.prefs.getAll();
            app.prefs.failNextCommit = true;
            assertFalse(WorkshopTasks.cancelStopped(app, lane, job.progressKey()));
            assertEquals(before, app.prefs.getAll());
            assertEquals(WorkshopTasks.CancelResult.REMOVED,
                    WorkshopTasks.cancelInactive(app, lane, job.progressKey()));
        }
    }

    @Test
    public void cancellingConversionKeepsOtherDownloadsUntilTheLastReferenceIsRemoved() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (boolean active : List.of(false, true)) {
                for (String state : List.of("PAUSED", "QUEUED", "FAILED")) {
                    var app = new QueueContext(tempFolder.newFolder());
                    var saved = downloadJob("610", direct);
                    saved.state = state;
                    if (saved.queued()) {
                        assertTrue(WorkshopTasks.enqueue(app.prefs, direct, saved));
                    } else {
                        WorkshopTasks.save(app.prefs, saved);
                    }
                    var dependency = workshopJob("611", WorkshopTasks.Queue.CONVERSION);
                    dependency.state = active ? "CONVERTING" : "PAUSED";
                    dependency.setDependencyStage(saved.id, direct);
                    WorkshopTasks.save(app.prefs, dependency);
                    var root = WorkshopTasks.root(app).toPath();
                    var stage = root.resolve(direct ? "content/.direct-staging/610" : ".staging/610");
                    var partial = Files.createFile(Files.createDirectories(stage).resolve("partial"));
                    var ledger = Files.createFile(stage.resolveSibling("610.chunks"));
                    if (active) {
                        dependency.state = "CANCELLED";
                        assertEquals(WorkshopTasks.CancelResult.REMOVED,
                                WorkshopTasks.finishActiveCancellation(app, dependency, true));
                    } else {
                        assertTrue(WorkshopTasks.cancelStopped(app, dependency.queue(), dependency.instance));
                    }
                    assertTrue(Files.exists(partial));
                    assertTrue(Files.exists(ledger));
                    assertEquals(WorkshopTasks.CancelResult.REMOVED,
                            WorkshopTasks.cancelInactive(app, saved.queue(), saved.progressKey()));
                    assertFalse(Files.exists(partial));
                    assertFalse(Files.exists(ledger));
                }
            }
        }
    }

    @Test
    public void cancellingAnInactiveDownloadLeavesItsRunningDependencyAlone() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var paused = downloadJob("612", direct);
            paused.state = "PAUSED";
            WorkshopTasks.save(app.prefs, paused);
            var worker = workshopJob("613", WorkshopTasks.Queue.CONVERSION);
            worker.state = "CONVERTING";
            worker.setDependencyStage(paused.id, direct);
            WorkshopTasks.save(app.prefs, worker);
            WorkshopTasks.reserveExclusive(paused.id, () -> false);
            try {
                assertTrue(WorkshopTasks.cancelStopped(app, paused.queue(), paused.progressKey()));
                assertEquals(worker.instance, WorkshopTasks.read(app, worker.queue()).instance);
            } finally {
                WorkshopTasks.releaseExclusive(Set.of(paused.id));
                WorkshopTasks.clearLiveProgressForTest();
            }
        }
    }

    @Test
    public void clearingFailureHistoryRequiresSuccessfulCommitBeforeAnyCleanup() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (boolean all : List.of(false, true)) {
                var app = new QueueContext(tempFolder.newFolder());
                var failed = downloadJob("614", direct);
                failed.state = "FAILED";
                WorkshopTasks.save(app.prefs, failed);
                var dependency = workshopJob("615", WorkshopTasks.Queue.CONVERSION);
                dependency.state = "FAILED";
                dependency.setDependencyStage(failed.id, !direct);
                WorkshopTasks.save(app.prefs, dependency);
                var root = WorkshopTasks.root(app).toPath();
                var steam = Files.createFile(Files.createDirectories(root.resolve(".staging/614")).resolve("part"));
                var other = Files.createDirectories(root.resolve("content/.direct-staging/614"));
                var guest = Files.createFile(other.resolve("part"));
                var before = app.prefs.getAll();
                var target = all ? null : failed.queue();
                app.prefs.failNextCommit = true;
                assertThrows(IllegalStateException.class, () -> WorkshopTasks.clearFailed(app, target));
                assertEquals(before, app.prefs.getAll());
                assertTrue(Files.exists(steam));
                assertTrue(Files.exists(guest));
                WorkshopTasks.clearFailed(app, target);
                assertTrue(WorkshopTasks.failed(app, failed.queue()).isEmpty());
                assertEquals(all, WorkshopTasks.failed(app, dependency.queue()).isEmpty());
                assertFalse(Files.exists(direct ? guest : steam));
                assertEquals(!all, Files.exists(direct ? steam : guest));
                assertTrue(WorkshopTasks.enqueue(app.prefs, direct, downloadJob(failed.id, direct)));
            }
        }
    }

    @Test
    public void clearingHistoryReservesAllUnsharedStagesBeforeTheFirstFileDeletion() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var root = WorkshopTasks.root(app);
            var staging = root.toPath().resolve(direct ? "content/.direct-staging" : ".staging");
            for (String id : List.of("620", "621", "622")) {
                var failed = downloadJob(id, direct);
                failed.state = "FAILED";
                WorkshopTasks.save(app.prefs, failed);
                Files.createFile(Files.createDirectories(staging.resolve(id)).resolve("part"));
            }
            var paused = workshopJob("623", WorkshopTasks.Queue.CONVERSION);
            paused.state = "PAUSED";
            paused.setDependencyStage("622", direct);
            WorkshopTasks.save(app.prefs, paused);
            var retry = List.of(downloadJob("620", direct), downloadJob("621", direct));
            app.beforeFileAccess = () -> {
                assertFalse(Thread.holdsLock(WorkshopTasks.class));
                assertEquals(0, WorkshopTasks.enqueueDownloads(app.prefs, root, direct, retry).enqueued());
            };
            WorkshopTasks.clearAllFailed(app);
            assertNull(app.beforeFileAccess);
            assertFalse(Files.exists(staging.resolve("620")));
            assertFalse(Files.exists(staging.resolve("621")));
            assertTrue(Files.exists(staging.resolve("622/part")));
            assertEquals(2, WorkshopTasks.enqueueDownloads(app.prefs, root, direct, retry).enqueued());
        }
    }

    @Test
    public void failedDownloadsAreIndependentAcrossModeChangesAndNewQueueEntries() throws Exception {
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        for (boolean direct : List.of(false, true)) {
            for (boolean batch : List.of(false, true)) {
                var app = new QueueContext(tempFolder.newFolder());
                for (boolean mode : List.of(direct, !direct)) {
                    var job = downloadJob("630", mode);
                    job.instance = mode ? "guest" : "steam";
                    job.state = "FAILED";
                    WorkshopTasks.save(app.prefs, job);
                }
                assertEquals(2, WorkshopTasks.failed(app, lane).size());
                var old = partialFile(app, !direct, "630");
                var next = downloadJob("630", direct);
                if (batch) {
                    var added = WorkshopTasks.enqueueDownloads(app.prefs, WorkshopTasks.root(app), direct,
                            List.of(next));
                    assertEquals(1, added.enqueued());
                } else {
                    assertTrue(WorkshopTasks.enqueue(app.prefs, direct, next));
                }
                var kept = WorkshopTasks.failed(app, lane);
                assertEquals(1, kept.size());
                assertEquals(!direct, kept.get(0).directDownload);
                assertTrue(WorkshopTasks.cancelQueued(app, lane, next.instance));
                assertTrue(Files.exists(old));
                WorkshopTasks.clearAllFailed(app);
                assertFalse(Files.exists(old));
            }
        }
    }

    private static Path partialFile(QueueContext app, boolean direct, String id) throws IOException {
        var root = WorkshopTasks.root(app).toPath();
        var path = root.resolve(direct ? "content/.direct-staging" : ".staging").resolve(id);
        return Files.createFile(Files.createDirectories(path).resolve("part"));
    }

    private static void failedDependency(QueueContext app, String item, boolean direct) {
        var conversion = workshopJob("635", WorkshopTasks.Queue.CONVERSION);
        conversion.state = "FAILED";
        conversion.setDependencyStage(item, direct);
        WorkshopTasks.save(app.prefs, conversion);
    }

    @Test(timeout = 10_000)
    public void otherModeCanStartAfterCleanupAndCanCancelWhileWaiting() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (boolean direct : List.of(false, true)) {
                var app = new QueueContext(tempFolder.newFolder());
                var job = downloadJob("631", direct);
                var old = partialFile(app, !direct, job.id);
                failedDependency(app, job.id, !direct);
                var cleaning = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                app.beforeFileAccess = () -> {
                    cleaning.countDown();
                    try {
                        assertTrue(release.await(4, TimeUnit.SECONDS));
                    } catch (InterruptedException error) {
                        throw new AssertionError(error);
                    }
                };
                try {
                    var cleanup = pool.submit(() -> WorkshopTasks.clearFailed(app, WorkshopTasks.Queue.CONVERSION));
                    assertTrue(cleaning.await(1, TimeUnit.SECONDS));
                    assertTrue(WorkshopTasks.enqueue(app.prefs, direct, job));
                    assertNotNull(WorkshopTasks.claimQueued(app.prefs, job.queue(), job.instance, direct));
                    assertThrows(IOException.class, () -> WorkshopTasks.reserveExclusive(job.id, () -> true));
                    var worker = pool.submit(() -> {
                        WorkshopTasks.reserveExclusive(job.id, () -> false);
                        try {
                            return !Files.exists(old);
                        } finally {
                            WorkshopTasks.releaseExclusive(Set.of(job.id));
                        }
                    });
                    assertThrows(TimeoutException.class, () -> worker.get(100, TimeUnit.MILLISECONDS));
                    release.countDown();
                    assertTrue(cleanup.get(1, TimeUnit.SECONDS));
                    assertTrue(worker.get(1, TimeUnit.SECONDS));
                } finally {
                    release.countDown();
                    WorkshopTasks.clearLiveProgressForTest();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void busyCleanupKeepsItsFailedRecordUntilTheItemIsReleased() throws Exception {
        for (boolean direct : List.of(true, false)) {
            var app = new QueueContext(tempFolder.newFolder());
            var active = downloadJob("632", direct);
            active.state = "DOWNLOADING";
            WorkshopTasks.save(app.prefs, active);
            var old = partialFile(app, !direct, active.id);
            failedDependency(app, active.id, !direct);
            var unrelated = downloadJob("633", direct);
            unrelated.state = "FAILED";
            WorkshopTasks.save(app.prefs, unrelated);
            var other = partialFile(app, direct, unrelated.id);
            WorkshopTasks.reserveExclusive(active.id, () -> false);
            try {
                assertFalse(WorkshopTasks.clearFailed(app, null));
                assertEquals(1, WorkshopTasks.failed(app, WorkshopTasks.Queue.CONVERSION).size());
                assertTrue(Files.exists(old));
                assertFalse(Files.exists(other));
            } finally {
                WorkshopTasks.releaseExclusive(Set.of(active.id));
                WorkshopTasks.clearLiveProgressForTest();
            }
            assertTrue(WorkshopTasks.clearFailed(app, null));
            assertFalse(Files.exists(old));
            assertTrue(WorkshopTasks.failed(app, WorkshopTasks.Queue.CONVERSION).isEmpty());
        }
    }

    @Test
    public void cleanupIoFailureLeavesANonAutomaticRetryForTheExactInstance() throws Exception {
        for (boolean direct : List.of(true, false)) {
            for (boolean bulk : List.of(true, false)) {
                var app = new QueueContext(tempFolder.newFolder());
                var job = downloadJob("634", direct);
                job.instance = "retry-cleanup";
                job.state = bulk ? "FAILED" : "PAUSED";
                WorkshopTasks.save(app.prefs, job);
                var part = partialFile(app, direct, job.id);
                var badLedger = part.getParent().resolveSibling("634.chunks");
                var unrelated = Files.createFile(WorkshopTasks.root(app).toPath().resolve("other"));
                Files.createSymbolicLink(badLedger, unrelated);
                if (bulk) {
                    assertThrows(IllegalStateException.class, () -> WorkshopTasks.clearFailed(app, job.queue()));
                } else {
                    assertThrows(IllegalStateException.class,
                            () -> WorkshopTasks.cancelInactive(app, job.queue(), job.instance));
                }
                WorkshopTasks.clearLiveProgressForTest();
                assertNull(WorkshopTasks.read(app, job.queue()));
                assertTrue(WorkshopTasks.queued(app, job.queue()).isEmpty());
                var record = WorkshopTasks.failed(app, job.queue()).get(0);
                assertEquals(job.instance, record.instance);
                assertEquals(direct, record.directStage());
                assertTrue(record.failed());
                assertTrue(record.cleanupPending);
                assertFalse(WorkshopTasks.retryFailed(app, record.queue(), record.instance));
                assertTrue(WorkshopTasks.queued(app, record.queue()).isEmpty());
                assertTrue(Files.exists(part));
                Files.delete(badLedger);
                assertEquals(WorkshopTasks.CancelResult.REMOVED,
                        WorkshopTasks.retryCleanup(app, record.queue(), record.instance));
                assertFalse(Files.exists(part));
                assertTrue(Files.exists(unrelated));
                assertTrue(WorkshopTasks.failed(app, job.queue()).isEmpty());
            }
        }
    }

    @Test
    public void restartRecoversInterruptedCleanupButKeepsNewReferencesAndOrdinaryFailures() throws Exception {
        for (boolean direct : List.of(true, false)) {
            for (boolean shared : List.of(true, false)) {
                var home = tempFolder.newFolder();
                var app = new QueueContext(home);
                var item = downloadJob("650", direct);
                item.instance = "interrupted";
                item.state = "PAUSED";
                WorkshopTasks.save(app.prefs, item);
                var file = partialFile(app, direct, item.id);
                app.beforeFileAccess = () -> { throw new AssertionError("simulated process exit"); };
                assertThrows(AssertionError.class,
                        () -> WorkshopTasks.cancelInactive(app, item.queue(), item.instance));
                var cold = new QueueContext(home);
                cold.prefs.map.putAll(app.prefs.map);
                WorkshopTasks.clearLiveProgressForTest();
                assertTrue(WorkshopTasks.failed(cold, item.queue()).get(0).cleanupPending);
                assertTrue(Files.exists(file));
                var other = downloadJob("651", direct);
                other.state = "FAILED";
                WorkshopTasks.save(cold.prefs, other);
                if (shared) {
                    var conversion = workshopJob("652", WorkshopTasks.Queue.CONVERSION);
                    conversion.state = "PAUSED";
                    conversion.setDependencyStage(item.id, direct);
                    WorkshopTasks.save(cold.prefs, conversion);
                }
                WorkshopTasks.recoverPendingStages(cold);
                WorkshopTasks.recoverPendingStages(cold);
                assertEquals(shared, Files.exists(file));
                var failed = WorkshopTasks.failed(cold, item.queue());
                assertEquals(1, failed.size());
                assertEquals(other.id, failed.get(0).id);
                assertFalse(failed.get(0).cleanupPending);
                assertTrue(WorkshopTasks.queued(cold, item.queue()).isEmpty());
            }
        }
    }

    @Test
    public void bulkCleanupSurvivesExitAndFinalCommitFailure() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (boolean crash : List.of(false, true)) {
                var app = new QueueContext(tempFolder.newFolder());
                failedDependency(app, "653", direct);
                var part = partialFile(app, direct, "653");
                app.beforeFileAccess = () -> {
                    if (crash) {
                        throw new AssertionError("simulated process exit");
                    }
                    app.prefs.failNextCommit = true;
                };
                if (crash) {
                    assertThrows(AssertionError.class, () -> WorkshopTasks.clearAllFailed(app));
                } else {
                    assertThrows(IllegalStateException.class, () -> WorkshopTasks.clearAllFailed(app));
                }
                assertEquals(crash, Files.exists(part));
                var lane = WorkshopTasks.Queue.CONVERSION;
                assertTrue(WorkshopTasks.failed(app, lane).get(0).cleanupPending);
                WorkshopTasks.recoverPendingStages(app);
                assertFalse(Files.exists(part));
                assertTrue(WorkshopTasks.failed(app, lane).isEmpty());
            }
        }
    }

    @Test
    public void removingFailedConversionCleansOnlyTheLastReferenceInItsMode() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (boolean shared : List.of(false, true)) {
                var app = new QueueContext(tempFolder.newFolder());
                var part = partialFile(app, direct, "658");
                var other = partialFile(app, !direct, "658");
                var item = downloadJob("658", direct);
                item.instance = "shared-download";
                item.state = "PAUSED";
                WorkshopTasks.save(app.prefs, item);
                failedDependency(app, item.id, direct);
                if (shared) {
                    var owner = workshopJob("659", WorkshopTasks.Queue.CONVERSION);
                    owner.setDependencyStage(item.id, direct);
                    owner.state = "FAILED";
                    WorkshopTasks.save(app.prefs, owner);
                }
                assertTrue(WorkshopTasks.cancelStopped(app, item.queue(), item.instance));
                assertTrue(Files.exists(part));
                WorkshopTasks.delete(app, "635");
                assertEquals(shared, Files.exists(part));
                if (shared) {
                    WorkshopTasks.delete(app, "659");
                }
                assertFalse(Files.exists(part));
                assertTrue(Files.exists(other));
                assertTrue(WorkshopTasks.tasks(app).isEmpty());
            }
        }
    }

    @Test
    public void packageOnlyDeletionPreservesFailedDownloadAndResumeFiles() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var item = downloadJob("662", direct);
            item.instance = "failed-download";
            item.state = "FAILED";
            WorkshopTasks.save(app.prefs, item);
            var part = partialFile(app, direct, item.id);
            var ledger = Files.createFile(part.getParent().resolveSibling(item.id + ".chunks"));
            var pkg = WorkshopTasks.conversionOutput(app, item.id).toPath();
            Files.createDirectories(pkg.getParent());
            Files.createFile(pkg);
            WorkshopTasks.deletePackage(app, item.id);
            WorkshopTasks.recoverPendingStages(app);
            assertFalse(Files.exists(pkg));
            assertTrue(Files.exists(part));
            assertTrue(Files.exists(ledger));
            assertTrue(WorkshopTasks.retryFailed(app, item.queue(), item.instance));
        }
    }

    @Test
    public void pausedConversionProtectsDependencyUntilCancelled() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var part = partialFile(app, direct, "663");
            var pkg = WorkshopTasks.conversionOutput(app, "663").toPath();
            Files.createDirectories(pkg.getParent());
            Files.createFile(pkg);
            var owner = workshopJob("664", WorkshopTasks.Queue.CONVERSION);
            owner.state = "PAUSED";
            owner.setDependencyStage("663", direct);
            WorkshopTasks.save(app.prefs, owner);
            assertTrue(WorkshopTasks.inUse(app, "663"));
            assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, "663"));
            assertTrue(Files.exists(pkg));
            assertTrue(Files.exists(part));
            assertTrue(WorkshopTasks.read(app, owner.queue()).paused());
            assertTrue(WorkshopTasks.cancelStopped(app, owner.queue(), owner.instance));
            WorkshopTasks.delete(app, "663");
            assertFalse(Files.exists(pkg));
            assertFalse(Files.exists(part));
        }
    }

    @Test
    public void dependencyCannotBeReclaimedDuringDeletion() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var part = partialFile(app, direct, "667");
            failedDependency(app, "667", direct);
            var lane = WorkshopTasks.Queue.CONVERSION;
            var failed = WorkshopTasks.failed(app, lane).get(0);
            app.beforeFileAccess = () -> {
                assertFalse(WorkshopTasks.retryFailed(app, lane, failed.progressKey()));
                var next = workshopJob("668", lane);
                next.setDependencyStage("667", direct);
                assertThrows(IllegalStateException.class, () -> WorkshopTasks.enqueue(app.prefs, direct, next));
            };
            WorkshopTasks.delete(app, "667");
            assertNull(app.beforeFileAccess);
            assertFalse(Files.exists(part));
            assertTrue(WorkshopTasks.retryFailed(app, lane, failed.progressKey()));
        }
    }

    @Test
    public void failedDeletionCommitLeavesSourceAndDependencyRetryable() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var part = partialFile(app, direct, "665");
            failedDependency(app, "665", direct);
            var source = WorkshopTasks.content(app, "635").toPath();
            var project = Files.createFile(Files.createDirectories(source).resolve("project.json"));
            app.prefs.failNextCommit = true;
            assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, "635"));
            WorkshopTasks.recoverPendingStages(app);
            assertTrue(Files.exists(project));
            assertTrue(Files.exists(part));
            assertFalse(WorkshopTasks.failed(app, WorkshopTasks.Queue.CONVERSION).get(0).cleanupPending);
            WorkshopTasks.delete(app, "635");
            assertFalse(Files.exists(project));
            assertFalse(Files.exists(part));
            assertTrue(WorkshopTasks.tasks(app).isEmpty());
        }
    }

    @Test
    public void interruptedConversionStillProtectsItsDependencyAfterRestart() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var home = tempFolder.newFolder();
            var app = new QueueContext(home);
            var part = partialFile(app, direct, "669");
            var job = workshopJob("670", WorkshopTasks.Queue.CONVERSION);
            job.state = "CONVERTING";
            job.setDependencyStage("669", direct);
            WorkshopTasks.save(app.prefs, job);
            var cold = new QueueContext(home);
            cold.prefs.map.putAll(app.prefs.map);
            WorkshopTasks.clearLiveProgressForTest();
            assertTrue(WorkshopTasks.inUse(cold, "669"));
            assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(cold, "669"));
            assertTrue(Files.exists(part));
            assertTrue(WorkshopTasks.read(cold, job.queue()).resumable());
            assertTrue(WorkshopTasks.cancelStopped(cold, job.queue(), job.instance));
            assertFalse(Files.exists(part));
        }
    }

    @Test
    public void rejectedDeletionKeepsFailedConversionAndPartialDownload() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var part = partialFile(app, direct, "671");
            failedDependency(app, "671", direct);
            var source = WorkshopTasks.content(app, "635").toPath();
            var project = Files.createFile(Files.createDirectories(source).resolve("project.json"));
            var packages = WorkshopTasks.root(app).toPath().resolve("packages");
            Files.createSymbolicLink(packages, tempFolder.newFolder().toPath());
            assertThrows(IOException.class, () -> WorkshopTasks.delete(app, "635"));
            WorkshopTasks.recoverPendingStages(app);
            assertTrue(Files.exists(project));
            assertTrue(Files.exists(part));
            var lane = WorkshopTasks.Queue.CONVERSION;
            var failed = WorkshopTasks.failed(app, lane).get(0);
            assertTrue(WorkshopTasks.retryFailed(app, lane, failed.progressKey()));
        }
    }

    @Test
    public void deletionFailureDistinguishesUntouchedAndPartiallyRemovedWallpaper() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (boolean withSource : List.of(false, true)) {
                var app = new QueueContext(tempFolder.newFolder());
                var part = partialFile(app, direct, "672");
                failedDependency(app, "672", direct);
                var source = WorkshopTasks.content(app, "635").toPath();
                if (withSource) {
                    Files.createDirectories(source);
                }
                // A nonempty directory at the package path makes the last deletion fail.
                var pkg = WorkshopTasks.conversionOutput(app, "635").toPath();
                Files.createFile(Files.createDirectories(pkg).resolve("keep"));
                assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, "635"));
                assertFalse(Files.exists(source));
                WorkshopTasks.recoverPendingStages(app);
                assertEquals(!withSource, Files.exists(part));
                assertEquals(withSource, WorkshopTasks.tasks(app).isEmpty());
            }
        }
    }

    @Test
    public void failedDeletionCommitAfterFileRemovalRecoversOnRestart() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var home = tempFolder.newFolder();
            var app = new QueueContext(home);
            var item = downloadJob("666", direct);
            item.state = "FAILED";
            item.instance = "interrupted-deletion";
            WorkshopTasks.save(app.prefs, item);
            var part = partialFile(app, direct, item.id);
            app.beforeFileAccess = () -> app.prefs.failNextWriteTo = item.queue().failedKey;
            assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, item.id));
            assertFalse(Files.exists(part));
            var cold = new QueueContext(home);
            cold.prefs.map.putAll(app.prefs.map);
            assertFalse(WorkshopTasks.failed(cold, item.queue()).get(0).cleanupPending);
            WorkshopTasks.recoverPendingStages(cold);
            assertTrue(WorkshopTasks.tasks(cold).isEmpty());
        }
    }

    @Test
    public void interruptedDeletionDoesNotRemoveRestartedDownload() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var item = downloadJob("673", direct);
            item.state = "FAILED";
            item.instance = "retry-before-recovery";
            WorkshopTasks.save(app.prefs, item);
            partialFile(app, direct, item.id);
            app.prefs.failNextWriteTo = item.queue().failedKey;
            assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, item.id));
            assertTrue(WorkshopTasks.retryFailed(app, item.queue(), item.instance));
            var active = WorkshopTasks.claimQueued(app.prefs, item.queue(), item.instance, direct);
            WorkshopTasks.recoverPendingStages(app);
            assertEquals(active.progressKey(), WorkshopTasks.read(app, item.queue()).progressKey());
            active.state = "FAILED";
            WorkshopTasks.save(app.prefs, active);
            awaitDeletionRecovery(app, item.id);
            assertEquals(active.executionId, WorkshopTasks.failed(app, item.queue()).get(0).executionId);
        }
    }

    @Test
    public void oldDeletionCannotConsumeAnotherFailedExecutionOfTheSameTask() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var home = tempFolder.newFolder();
            var app = new QueueContext(home);
            var item = downloadJob("675", direct);
            assertTrue(WorkshopTasks.enqueue(app.prefs, direct, item));
            var first = WorkshopTasks.claimQueued(app.prefs, item.queue(), item.instance, direct);
            first.state = "FAILED";
            WorkshopTasks.save(app.prefs, first);
            partialFile(app, direct, item.id);
            Files.createDirectories(WorkshopTasks.content(app, item.id).toPath());
            app.prefs.failNextWriteTo = item.queue().failedKey;
            assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, item.id));
            assertTrue(WorkshopTasks.retryFailed(app, item.queue(), item.instance));
            var second = WorkshopTasks.claimQueued(app.prefs, item.queue(), item.instance, direct);
            assertEquals(first.progressKey(), second.progressKey());
            assertNotEquals(first.executionId, second.executionId);
            var part = partialFile(app, direct, item.id);
            var ledger = Files.createFile(part.getParent().resolveSibling(item.id + ".chunks"));
            second.state = "FAILED";
            WorkshopTasks.save(app.prefs, second);

            var cold = new QueueContext(home);
            cold.prefs.map.putAll(app.prefs.map);
            WorkshopTasks.clearLiveProgressForTest();
            WorkshopTasks.recoverPendingStages(cold);
            WorkshopTasks.recoverPendingStages(cold);
            assertTrue(Files.exists(part));
            assertTrue(Files.exists(ledger));
            var failed = WorkshopTasks.failed(cold, item.queue()).get(0);
            assertEquals(second.executionId, failed.executionId);
            assertTrue(WorkshopTasks.retryFailed(cold, item.queue(), item.instance));
        }
    }

    @Test
    public void deletionRecoveryClearsOldMetadataButPreservesReinstalledWallpaper() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (String replacement : List.of("none", "source", "package")) {
                var home = tempFolder.newFolder();
                var app = new QueueContext(home);
                var item = downloadJob("676", direct);
                item.state = "FAILED";
                item.instance = "metadata";
                WorkshopTasks.save(app.prefs, item);
                var source = WorkshopTasks.content(app, item.id).toPath();
                Files.createDirectories(source);
                partialFile(app, direct, item.id);
                WebWallpaperTrust.trust(app, item.id);
                WebWallpaperTrust.trust(app, "677");
                app.prefs.edit().putString("676:name", "old").commit();
                app.prefs.failNextWriteTo = item.queue().failedKey;
                assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, item.id));
                assertFalse(Files.exists(source));
                if ("source".equals(replacement)) {
                    Files.createFile(Files.createDirectories(source).resolve("project.json"));
                } else if ("package".equals(replacement)) {
                    var pkg = WorkshopTasks.conversionOutput(app, item.id).toPath();
                    Files.createDirectories(pkg.getParent());
                    Files.createFile(pkg);
                }
                boolean reinstalled = !"none".equals(replacement);
                if (reinstalled) {
                    app.prefs.edit().putString("676:name", "new").commit();
                }
                var cold = new QueueContext(home);
                cold.prefs.map.putAll(app.prefs.map);
                WorkshopTasks.recoverPendingStages(cold);
                WorkshopTasks.recoverPendingStages(cold);
                assertEquals(reinstalled ? "new" : null, cold.prefs.getString("676:name", null));
                assertEquals(reinstalled, WebWallpaperTrust.isTrusted(cold, item.id));
                assertTrue(WebWallpaperTrust.isTrusted(cold, "677"));
                assertTrue(WorkshopTasks.tasks(cold).isEmpty());
            }
        }
    }

    private static void awaitDeletionRecovery(QueueContext app, String id) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            synchronized (WorkshopTasks.class) {
                if (!app.prefs.contains("pendingWallpaperDeletion:" + id)
                        && WorkshopTasks.tasks(app).stream()
                                .noneMatch(job -> job.cleanupPending && job.id.equals(id))) {
                    return;
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Deletion recovery did not finish for " + id);
    }

    private static Path interruptSourceDeletion(QueueContext app, boolean direct) throws Exception {
        var part = partialFile(app, direct, "678");
        failedDependency(app, "678", direct);
        var source = WorkshopTasks.content(app, "635").toPath();
        Files.createFile(Files.createDirectories(source).resolve("project.json"));
        app.prefs.edit().putString("635:name", "old").commit();
        app.prefs.failNextWriteTo = WorkshopTasks.Queue.CONVERSION.failedKey;
        assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, "635"));
        assertFalse(Files.exists(source));
        assertTrue(Files.exists(part));
        return part;
    }

    @Test(timeout = 15_000)
    public void deletionRecoveryResumesOnLastReleaseWithoutAnotherScan() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (boolean shared : List.of(false, true)) {
                var app = new QueueContext(tempFolder.newFolder());
                var part = interruptSourceDeletion(app, direct);
                if (shared) {
                    WorkshopTasks.reserveShared("635", () -> false);
                    WorkshopTasks.reserveShared("635", () -> false);
                } else {
                    WorkshopTasks.reserveExclusive("635", () -> false);
                }
                try {
                    WorkshopTasks.recoverPendingStages(app);
                    WorkshopTasks.recoverPendingStages(app);
                    if (shared) {
                        WorkshopTasks.releaseShared(Set.of("635"));
                    }
                    assertTrue(Files.exists(part));
                    assertTrue(app.prefs.contains("635:name"));
                } finally {
                    if (shared) {
                        WorkshopTasks.releaseShared(Set.of("635"));
                    } else {
                        WorkshopTasks.releaseExclusive(Set.of("635"));
                    }
                }
                awaitDeletionRecovery(app, "635");
                assertFalse(Files.exists(part));
                assertFalse(app.prefs.contains("635:name"));
                assertTrue(WorkshopTasks.tasks(app).isEmpty());
            }
        }
    }

    @Test
    public void samePathReinstallRetainsNewMetadataAndCleansOnlyOldDependency() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var home = tempFolder.newFolder();
            var app = new QueueContext(home);
            var part = interruptSourceDeletion(app, direct);
            var cold = new QueueContext(home);
            cold.prefs.map.putAll(app.prefs.map);
            var source = WorkshopTasks.content(cold, "635").toPath();
            var project = Files.createFile(Files.createDirectories(source).resolve("project.json"));
            var other = partialFile(cold, !direct, "678");
            cold.prefs.edit().putString("635:name", "new").commit();
            WebWallpaperTrust.trust(cold, "635");
            WorkshopTasks.recoverPendingStages(cold);
            WorkshopTasks.recoverPendingStages(cold);
            assertTrue(Files.exists(project));
            assertTrue(Files.exists(other));
            assertTrue(WebWallpaperTrust.isTrusted(cold, "635"));
            assertEquals("new", cold.prefs.getString("635:name", null));
            assertFalse(Files.exists(part));
            assertTrue(WorkshopTasks.tasks(cold).isEmpty());
        }
    }

    @Test
    public void failedPhaseWriteStillRecoversOldDependencyAfterReinstall() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var home = tempFolder.newFolder();
            var app = new QueueContext(home);
            var oldPart = partialFile(app, direct, "679");
            failedDependency(app, "679", direct);
            var source = WorkshopTasks.content(app, "635").toPath();
            Files.createFile(Files.createDirectories(source).resolve("project.json"));
            String key = "pendingWallpaperDeletion:635";
            app.prefs.failNextWriteTo = key;
            app.prefs.skipMatchingWrites = 1;
            assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, "635"));
            assertFalse(Files.exists(source));
            assertTrue(Files.exists(oldPart));
            assertFalse(app.prefs.getStringSet(key, Set.of()).contains("filesRemoved"));

            var cold = new QueueContext(home);
            cold.prefs.map.putAll(app.prefs.map);
            var replacement = Files.createFile(Files.createDirectories(source).resolve("project.json"));
            var other = partialFile(cold, !direct, "679");
            cold.prefs.edit().putString("635:name", "new").commit();
            WebWallpaperTrust.trust(cold, "635");
            WorkshopTasks.recoverPendingStages(cold);
            WorkshopTasks.recoverPendingStages(cold);
            assertFalse(Files.exists(oldPart));
            assertTrue(Files.exists(other));
            assertTrue(Files.exists(replacement));
            assertEquals("new", cold.prefs.getString("635:name", null));
            assertTrue(WebWallpaperTrust.isTrusted(cold, "635"));
            assertTrue(WorkshopTasks.tasks(cold).isEmpty());
            assertFalse(cold.prefs.contains(key));
            try (var files = Files.list(home.toPath())) {
                assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith("wallpaper-removed-")));
            }
        }
    }

    @Test
    public void failedFinalDeletionCommitLeavesRecoverableMarker() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var home = tempFolder.newFolder();
            var app = new QueueContext(home);
            var item = downloadJob("674", direct);
            item.state = "FAILED";
            item.instance = "final-cleanup";
            WorkshopTasks.save(app.prefs, item);
            var part = partialFile(app, direct, item.id);
            app.prefs.failNextWriteTo = item.queue().failedKey;
            app.prefs.skipMatchingWrites = 1;
            assertThrows(IllegalStateException.class, () -> WorkshopTasks.delete(app, item.id));
            assertFalse(Files.exists(part));
            var cold = new QueueContext(home);
            cold.prefs.map.putAll(app.prefs.map);
            assertTrue(WorkshopTasks.failed(cold, item.queue()).get(0).cleanupPending);
            WorkshopTasks.recoverPendingStages(cold);
            assertTrue(WorkshopTasks.tasks(cold).isEmpty());
        }
    }

    @Test
    public void fullDeletionClearsOwnMarkerButPackageDeletionKeepsIt() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var item = downloadJob("660", direct);
            item.instance = "pending-download";
            item.state = "PAUSED";
            WorkshopTasks.save(app.prefs, item);
            var part = partialFile(app, direct, item.id);
            app.beforeFileAccess = () -> { throw new AssertionError("simulated process exit"); };
            assertThrows(AssertionError.class, () -> WorkshopTasks.cancelInactive(app, item.queue(), item.instance));
            var pkg = WorkshopTasks.conversionOutput(app, item.id).toPath();
            Files.createDirectories(pkg.getParent());
            Files.createFile(pkg);
            WorkshopTasks.deletePackage(app, item.id);
            assertFalse(Files.exists(pkg));
            assertTrue(Files.exists(part));
            assertTrue(WorkshopTasks.failed(app, item.queue()).get(0).cleanupPending);
            WorkshopTasks.delete(app, item.id);
            assertFalse(Files.exists(part));
            assertTrue(WorkshopTasks.tasks(app).isEmpty());
        }
    }

    @Test
    public void removingSourcePersistsDependencyCleanupBeforeTouchingFiles() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var part = partialFile(app, direct, "661");
            failedDependency(app, "661", direct);
            WorkshopTasks.reserveExclusive("661", () -> false);
            try {
                WorkshopTasks.delete(app, "635");
                assertTrue(WorkshopTasks.failed(app, WorkshopTasks.Queue.CONVERSION).get(0).cleanupPending);
                assertTrue(Files.exists(part));
            } finally {
                WorkshopTasks.releaseExclusive(Set.of("661"));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!WorkshopTasks.tasks(app).isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(WorkshopTasks.tasks(app).isEmpty());
            assertFalse(Files.exists(part));
        }
    }

    @Test
    public void deletingConversionSourcePreservesPendingDependencyCleanup() throws Exception {
        var lane = WorkshopTasks.Queue.CONVERSION;
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            failedDependency(app, "655", direct);
            var part = partialFile(app, direct, "655");
            app.beforeFileAccess = () -> { throw new AssertionError("simulated process exit"); };
            assertThrows(AssertionError.class, () -> WorkshopTasks.clearAllFailed(app));
            WorkshopTasks.delete(app, "635");
            assertTrue(WorkshopTasks.failed(app, lane).get(0).cleanupPending);
            WorkshopTasks.recoverPendingStages(app);
            assertFalse(Files.exists(part));
            assertTrue(WorkshopTasks.failed(app, lane).isEmpty());
        }
    }

    @Test(timeout = 10_000)
    public void recoverySkipsBusyStageAndRetriesOnLastRelease() throws Exception {
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        for (boolean direct : List.of(false, true)) {
            for (boolean shared : List.of(false, true)) {
                var app = new QueueContext(tempFolder.newFolder());
                var busy = partialFile(app, direct, "656");
                var free = partialFile(app, direct, "657");
                for (String id : List.of("657", "656")) {
                    var marker = downloadJob(id, direct);
                    marker.instance = "cleanup-" + id;
                    marker.state = "FAILED";
                    marker.cleanupPending = true;
                    WorkshopTasks.save(app.prefs, marker);
                }
                if (shared) {
                    WorkshopTasks.reserveShared("656", () -> false);
                    WorkshopTasks.reserveShared("656", () -> false);
                } else {
                    WorkshopTasks.reserveExclusive("656", () -> false);
                }
                try {
                    WorkshopTasks.recoverPendingStages(app);
                    assertFalse(Files.exists(free));
                    assertEquals(1, WorkshopTasks.failed(app, lane).size());
                    if (shared) {
                        WorkshopTasks.releaseShared(Set.of("656"));
                    }
                    assertEquals(WorkshopTasks.CancelResult.BUSY,
                            WorkshopTasks.retryCleanup(app, lane, "cleanup-656"));
                    assertTrue(Files.exists(busy));
                } finally {
                    if (shared) {
                        WorkshopTasks.releaseShared(Set.of("656"));
                    } else {
                        WorkshopTasks.releaseExclusive(Set.of("656"));
                    }
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!WorkshopTasks.failed(app, lane).isEmpty() && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertTrue(WorkshopTasks.failed(app, lane).isEmpty());
                assertFalse(Files.exists(busy));
                assertEquals(WorkshopTasks.CancelResult.NOT_FOUND,
                        WorkshopTasks.retryCleanup(app, lane, "cleanup-656"));
            }
        }
    }

    @Test(timeout = 10_000)
    public void cancellingAWaitingDownloadDefersItsOwnCleanupUntilTheOtherModeReleases() throws Exception {
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var job = downloadJob("654", direct);
            var own = partialFile(app, direct, job.id);
            var other = partialFile(app, !direct, job.id);
            failedDependency(app, job.id, !direct);
            assertTrue(WorkshopTasks.enqueue(app.prefs, direct, job));
            var cleaning = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            app.beforeFileAccess = () -> {
                cleaning.countDown();
                try {
                    assertTrue(release.await(4, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    throw new AssertionError(error);
                }
            };
            var pool = Executors.newSingleThreadExecutor();
            try {
                var cleanup = pool.submit(() -> WorkshopTasks.clearFailed(app, WorkshopTasks.Queue.CONVERSION));
                assertTrue(cleaning.await(1, TimeUnit.SECONDS));
                var active = WorkshopTasks.claimQueued(app.prefs, job.queue(), job.instance, direct);
                active.state = "CANCELLED";
                assertEquals(WorkshopTasks.CancelResult.REMOVED,
                        WorkshopTasks.finishActiveCancellation(app, active, false));
                assertNull(WorkshopTasks.read(app, job.queue()));
                assertTrue(WorkshopTasks.failed(app, job.queue()).get(0).cleanupPending);
                assertTrue(Files.exists(own));
                release.countDown();
                assertTrue(cleanup.get(1, TimeUnit.SECONDS));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!WorkshopTasks.failed(app, job.queue()).isEmpty() && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertTrue(WorkshopTasks.failed(app, job.queue()).isEmpty());
                assertFalse(Files.exists(own));
                assertFalse(Files.exists(other));
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    @Test
    public void modeChangeAfterRestartRespectsInterruptedStopsInBothModes() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (var reason : List.of(WorkshopTasks.Transition.NONE, WorkshopTasks.Transition.PAUSING,
                    WorkshopTasks.Transition.CANCELLING)) {
                var app = new QueueContext(tempFolder.newFolder());
                var job = downloadJob("616", direct);
                job.state = "DOWNLOADING";
                job.transition = reason;
                WorkshopTasks.saveProgress(app, job);
                WorkshopTasks.clearLiveProgressForTest();
                WorkshopTasks.pauseInactiveDownloadForMode(app, !direct);
                var paused = WorkshopTasks.read(app, job.queue());
                assertTrue(paused.paused());
                assertEquals(WorkshopTasks.Transition.NONE, paused.transition);
                boolean shouldResume = !direct && reason == WorkshopTasks.Transition.NONE;
                assertEquals(shouldResume, WorkshopTasks.steamDownloadToResume(app) != null);
                assertNotNull(WorkshopTasks.claim(app.prefs, job.queue(), paused.progressKey(), direct));
                WorkshopTasks.clearLiveProgressForTest();
            }
        }
    }

    @Test
    public void manualStartRequeuesOnlyTasksDisplacedByPrioritySwitches() throws Exception {
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        for (boolean direct : List.of(false, true)) {
            for (boolean switching : List.of(false, true)) {
                var prefs = new InMemoryPrefs();
                var selected = downloadJob("701", direct);
                WorkshopTasks.enqueueDownloads(prefs, tempFolder.getRoot(), direct, List.of(selected));
                WorkshopTasks.invalidateBatchStart(prefs, direct);
                var previous = downloadJob("702", direct);
                previous.state = "PAUSED";
                if (switching) {
                    previous.transition = WorkshopTasks.Transition.SWITCHING;
                }
                WorkshopTasks.save(prefs, previous);
                var started = WorkshopTasks.claimQueued(prefs, lane, selected.instance, direct);
                assertEquals(selected.id, started.id);
                var waiting = WorkshopTasks.queued(prefs, lane).get(0);
                assertEquals(switching, waiting.queued());
                assertEquals(!switching, waiting.paused());
                assertEquals(WorkshopTasks.Transition.NONE, waiting.transition);
                started.state = "RAW";
                WorkshopTasks.save(prefs, started);
                var next = WorkshopTasks.claim(prefs, lane, null, direct);
                if (switching && (!direct || DirectWorkshop.available())) {
                    assertEquals(previous.id, next.id);
                } else {
                    assertNull(next);
                }
            }
        }
    }

    @Test
    public void interruptedUserStopDoesNotTurnIntoAnAutomaticResume() throws Exception {
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        for (var stop : List.of(WorkshopTasks.Transition.PAUSING, WorkshopTasks.Transition.CANCELLING)) {
            var prefs = new InMemoryPrefs();
            var selected = downloadJob("703", false);
            assertTrue(WorkshopTasks.enqueue(prefs, false, selected));
            var previous = downloadJob("704", false);
            previous.state = "DOWNLOADING";
            previous.transition = stop;
            WorkshopTasks.save(prefs, previous);
            var started = WorkshopTasks.claimQueued(prefs, lane, selected.instance, false);
            started.state = "RAW";
            WorkshopTasks.save(prefs, started);
            assertTrue(WorkshopTasks.queued(prefs, lane).get(0).paused());
            assertNull(WorkshopTasks.claim(prefs, lane, null, false));
        }
    }

    @Test
    public void mixedModesKeepIndependentRecoveryKeysAcrossCancellationClaimAndSignIn() throws Exception {
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        for (boolean direct : List.of(false, true)) {
            var app = new QueueContext(tempFolder.newFolder());
            var other = downloadJob("801", !direct);
            var first = downloadJob("802", direct);
            var second = downloadJob("803", direct);
            var root = WorkshopTasks.root(app);
            WorkshopTasks.enqueueDownloads(app.prefs, root, !direct, List.of(other));
            WorkshopTasks.enqueueDownloads(app.prefs, root, direct, List.of(first, second));
            assertEquals(first.instance, WorkshopTasks.pendingBatchKey(app.prefs, direct));
            assertEquals(other.instance, WorkshopTasks.pendingBatchKey(app.prefs, !direct));
            assertTrue(WorkshopTasks.cancelQueued(app, lane, first.instance));
            assertEquals(second.instance, WorkshopTasks.pendingBatchKey(app.prefs, direct));
            assertEquals(other.instance, WorkshopTasks.pendingBatchKey(app.prefs, !direct));

            var restored = new InMemoryPrefs();
            restored.map.putAll(app.prefs.map);
            WorkshopTasks.invalidateBatchStart(restored, direct);
            assertNull(WorkshopTasks.pendingBatchKey(restored, direct));
            assertEquals(other.instance, WorkshopTasks.pendingBatchKey(restored, !direct));

            var active = WorkshopTasks.claimQueued(app.prefs, lane, second.instance, direct, true);
            assertEquals(second.instance, active.instance);
            active.state = "RAW";
            WorkshopTasks.save(app.prefs, active);
            assertNull(WorkshopTasks.pendingBatchKey(app.prefs, direct));
            assertEquals(other.instance, WorkshopTasks.pendingBatchKey(app.prefs, !direct));
        }
    }

    private static WorkshopTasks.Job downloadJob(String id, boolean direct) {
        var job = workshopJob(id, WorkshopTasks.Queue.DOWNLOAD);
        job.instance = "";
        job.downloadOnly = true;
        job.directDownload = direct;
        return job;
    }

    private static WorkshopTasks.Job workshopJob(String id, WorkshopTasks.Queue lane) {
        WorkshopTasks.Job job = new WorkshopTasks.Job();
        job.id = id;
        job.title = "Wall " + id;
        job.instance = "inst-" + lane.name() + "-" + id;
        job.localConversion = lane == WorkshopTasks.Queue.CONVERSION;
        job.bakeTask = lane == WorkshopTasks.Queue.BAKE;
        return job;
    }

    static final class InMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> map = new HashMap<>();
        private int commits;
        private int pendingReads;
        private boolean failNextCommit;
        private String failNextWriteTo;
        private int skipMatchingWrites;

        @Override public Map<String, ?> getAll() { return new HashMap<>(map); }
        @Override public String getString(String key, String defValue) {
            if (WorkshopTasks.Queue.DOWNLOAD.pendingKey.equals(key)) {
                pendingReads++;
            }
            Object v = map.get(key);
            return v instanceof String s ? s : defValue;
        }
        @SuppressWarnings("unchecked")
        @Override public Set<String> getStringSet(String key, Set<String> defValues) {
            return (Set<String>) map.getOrDefault(key, defValues);
        }
        @Override public int getInt(String key, int defValue) {
            Object v = map.get(key);
            return v instanceof Integer i ? i : defValue;
        }
        @Override public long getLong(String key, long defValue) {
            Object v = map.get(key);
            return v instanceof Long l ? l : defValue;
        }
        @Override public float getFloat(String key, float defValue) {
            Object v = map.get(key);
            return v instanceof Float f ? f : defValue;
        }
        @Override public boolean getBoolean(String key, boolean defValue) {
            Object v = map.get(key);
            return v instanceof Boolean b ? b : defValue;
        }
        @Override public boolean contains(String key) { return map.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public Editor edit() {
            return new Editor() {
                private final Map<String, Object> staged = new HashMap<>();
                private boolean clear;

                @Override public Editor putString(String k, String v) { staged.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { staged.put(k, v); return this; }
                @Override public Editor putInt(String k, int v) { staged.put(k, v); return this; }
                @Override public Editor putLong(String k, long v) { staged.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { staged.put(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { staged.put(k, v); return this; }
                @Override public Editor remove(String k) { staged.put(k, null); return this; }
                @Override public Editor clear() { clear = true; staged.clear(); return this; }
                @Override public boolean commit() {
                    commits++;
                    if (clear) {
                        map.clear();
                    }
                    for (var entry : staged.entrySet()) {
                        if (entry.getValue() == null) {
                            map.remove(entry.getKey());
                        } else {
                            map.put(entry.getKey(), entry.getValue());
                        }
                    }
                    if (failNextWriteTo != null && staged.containsKey(failNextWriteTo)) {
                        if (skipMatchingWrites == 0) {
                            failNextWriteTo = null;
                            return false;
                        }
                        skipMatchingWrites--;
                    }
                    if (failNextCommit) {
                        failNextCommit = false;
                        return false;
                    }
                    return true;
                }
                @Override public void apply() { commit(); }
            };
        }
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
