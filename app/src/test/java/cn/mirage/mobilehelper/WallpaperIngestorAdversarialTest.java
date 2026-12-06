package cn.mirage.mobilehelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.mobilehelper.sync.SyncTransferEngine;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

public final class WallpaperIngestorAdversarialTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void cleanupAbandonedStagesRespectsActiveLeaseAndNestedFileMtime() throws Exception {
        File stagingRoot = tmp.newFolder("stages");
        long now = System.currentTimeMillis();
        long oldMs = now - WallpaperIngestor.STALE_STAGE_MAX_AGE_MS - 60_000L;

        // 1) Active transfer stage with old dir mtime MUST NOT be deleted.
        String activeId = UUID.randomUUID().toString();
        File activeDir = new File(stagingRoot, activeId);
        File activeSidecar = new File(stagingRoot, activeId + ".meta.json");
        assertTrue(activeDir.mkdirs());
        Files.write(activeSidecar.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        assertTrue(activeDir.setLastModified(oldMs));
        assertTrue(activeSidecar.setLastModified(oldMs));

        // 2) Stage whose top-level dir is old (>24h), but a nested file was just updated MUST NOT be deleted.
        String nestedFreshId = UUID.randomUUID().toString();
        File nestedDir = new File(stagingRoot, nestedFreshId);
        File nestedSub = new File(nestedDir, "assets");
        File nestedFile = new File(nestedSub, "video.mp4");
        File nestedSidecar = new File(stagingRoot, nestedFreshId + ".meta.json");
        assertTrue(nestedSub.mkdirs());
        Files.write(nestedFile.toPath(), "fresh".getBytes(StandardCharsets.UTF_8));
        Files.write(nestedSidecar.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        assertTrue(nestedFile.setLastModified(now - 1_000L));
        assertTrue(nestedSidecar.setLastModified(oldMs));
        assertTrue(nestedSub.setLastModified(oldMs));
        assertTrue(nestedDir.setLastModified(oldMs));

        // 3) Truly abandoned stage (>24h everywhere) MUST be deleted along with sidecar.
        String staleId = UUID.randomUUID().toString();
        File staleDir = new File(stagingRoot, staleId);
        File staleFile = new File(staleDir, "partial.bin");
        File staleSidecar = new File(stagingRoot, staleId + ".meta.json");
        assertTrue(staleDir.mkdirs());
        Files.write(staleFile.toPath(), "old".getBytes(StandardCharsets.UTF_8));
        Files.write(staleSidecar.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        assertTrue(staleFile.setLastModified(oldMs));
        assertTrue(staleDir.setLastModified(oldMs));
        assertTrue(staleSidecar.setLastModified(oldMs));

        // 4) Orphan sidecar without stage dir MUST be deleted.
        String orphanId = UUID.randomUUID().toString();
        File orphanSidecar = new File(stagingRoot, orphanId + ".meta.json");
        Files.write(orphanSidecar.toPath(), "{}".getBytes(StandardCharsets.UTF_8));

        String lease = SyncTransferEngine.tryAcquireStagingLease(stagingRoot, activeId);
        try {
            WallpaperIngestor.cleanupAbandonedStages(stagingRoot, now);
            assertTrue("Active leased stage must survive cleanup", activeDir.exists());
            assertTrue("Active leased sidecar must survive cleanup", activeSidecar.exists());
            assertTrue("Nested-fresh stage must survive cleanup", nestedDir.exists());
            assertTrue("Nested-fresh sidecar must survive cleanup", nestedSidecar.exists());
            assertFalse("Stale stage must be removed", staleDir.exists());
            assertFalse("Stale sidecar must be removed", staleSidecar.exists());
            assertFalse("Orphan sidecar must be removed", orphanSidecar.exists());

            // clearInactiveStages must delete inactive stages while preserving active leased stage & root.
            assertTrue(WallpaperIngestor.clearInactiveStages(stagingRoot));
            assertTrue("Active stage must survive cache clear", activeDir.exists());
            assertTrue("Active sidecar must survive cache clear", activeSidecar.exists());
            assertFalse("Inactive stage must be cleared by cache clear", nestedDir.exists());
            assertFalse("Inactive sidecar must be cleared by cache clear", nestedSidecar.exists());
        } finally {
            SyncTransferEngine.releaseStagingLease(lease);
        }

        // Once lease is released, clearInactiveStages clears remaining stage and empty root.
        assertTrue(WallpaperIngestor.clearInactiveStages(stagingRoot));
        assertFalse(activeDir.exists());
        assertFalse(stagingRoot.exists());
    }

    @Test
    public void ingestRejectsPreviewBypassAndExternalDependencyWithInvalidManifest() throws Exception {
        File workshopRoot = tmp.newFolder("workshop");

        // 1) Leading-space traversal preview bypass is rejected with ERR_INVALID_MANIFEST.
        File badPreviewStage = tmp.newFolder("bad-preview");
        Files.write(new File(badPreviewStage, "video.mp4").toPath(), "vid".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(badPreviewStage, "project.json").toPath(),
                new JSONObject()
                        .put("type", "video")
                        .put("title", "BadPreview")
                        .put("file", "video.mp4")
                        .put("preview", " ../escape.png")
                        .toString()
                        .getBytes(StandardCharsets.UTF_8));
        SyncTransferEngine.SyncTransferException badPreviewError = assertThrows(
                SyncTransferEngine.SyncTransferException.class,
                () -> WallpaperIngestor.ingestDirectory(
                        workshopRoot,
                        badPreviewStage,
                        WallpaperIngestor.Request.local("Unknown"),
                        () -> true,
                        () -> false));
        assertEquals(SyncProtocol.ERR_INVALID_MANIFEST, badPreviewError.errorCode());

        // 2) External dependency without preset is also rejected symmetrically on ingest.
        File depStage = tmp.newFolder("dep-stage");
        Files.write(new File(depStage, "video.mp4").toPath(), "vid".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(depStage, "project.json").toPath(),
                new JSONObject()
                        .put("type", "video")
                        .put("title", "Dependent")
                        .put("file", "video.mp4")
                        .put("dependency", "987654321")
                        .toString()
                        .getBytes(StandardCharsets.UTF_8));
        SyncTransferEngine.SyncTransferException depError = assertThrows(
                SyncTransferEngine.SyncTransferException.class,
                () -> WallpaperIngestor.ingestDirectory(
                        workshopRoot,
                        depStage,
                        WallpaperIngestor.Request.local("Unknown"),
                        () -> true,
                        () -> false));
        assertEquals(SyncProtocol.ERR_INVALID_MANIFEST, depError.errorCode());

        // 3) Valid Windows backslash preview + dependency="0" succeeds.
        File okStage = tmp.newFolder("ok-stage");
        Files.write(new File(okStage, "video.mp4").toPath(), "vid".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(new File(okStage, "img").toPath());
        Files.write(new File(okStage, "img/preview.jpg").toPath(), "jpg".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(okStage, "project.json").toPath(),
                new JSONObject()
                        .put("type", "video")
                        .put("title", "ValidWin")
                        .put("file", "video.mp4")
                        .put("preview", "img\\preview.jpg")
                        .put("dependency", "0")
                        .toString()
                        .getBytes(StandardCharsets.UTF_8));
        WallpaperIngestor.Result res = WallpaperIngestor.ingestDirectory(
                workshopRoot, okStage, WallpaperIngestor.Request.local("Unknown"), () -> true, () -> false);
        assertEquals("video", res.type());
        assertEquals("ValidWin", res.title());
        assertTrue(res.sourceDirectory().isDirectory());
    }

    @Test
    public void ingestWorkshopFallsBackToLocalForInvalidWorkshopIds() throws Exception {
        File workshopRoot = tmp.newFolder("workshop-invalid-ids");
        String[] invalidIds = new String[]{"0", "999999999999999999999"};
        for (int i = 0; i < invalidIds.length; i++) {
            String badId = invalidIds[i];
            File staged = tmp.newFolder("bad-workshop-" + i);
            Files.write(new File(staged, "video.mp4").toPath(), "vid".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(staged, "project.json").toPath(),
                    new JSONObject()
                            .put("type", "video")
                            .put("title", "InvalidWorkshop_" + i)
                            .put("file", "video.mp4")
                            .toString()
                            .getBytes(StandardCharsets.UTF_8));

            WallpaperIngestor.Result res = WallpaperIngestor.ingestDirectory(
                    workshopRoot,
                    staged,
                    WallpaperIngestor.Request.workshop(badId, "Everyone", WallpaperIngestor.ConflictPolicy.REPLACE),
                    () -> true,
                    () -> false);
            assertTrue("Invalid workshop ID should fall back to local ID, got: " + res.savedId(),
                    res.savedId().startsWith("local-"));
            assertTrue(res.sourceDirectory().isDirectory());
            assertFalse(new File(new File(workshopRoot, "content"), badId).exists());
        }
    }

    @Test
    public void ingestWorkshopKeepBothPlacesLocalAndPreservesExistingWorkshopItem() throws Exception {
        File workshopRoot = tmp.newFolder("workshop-keep-both");
        File existingWorkshopDir = new File(workshopRoot, "content/123456789");
        assertTrue(existingWorkshopDir.mkdirs());
        Files.write(new File(existingWorkshopDir, "marker.txt").toPath(),
                "original".getBytes(StandardCharsets.UTF_8));

        File staged = tmp.newFolder("keep-both-stage");
        Files.write(new File(staged, "video.mp4").toPath(), "vid".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(staged, "project.json").toPath(),
                new JSONObject()
                        .put("type", "video")
                        .put("title", "KeepBothVideo")
                        .put("file", "video.mp4")
                        .toString()
                        .getBytes(StandardCharsets.UTF_8));

        WallpaperIngestor.Result res = WallpaperIngestor.ingestDirectory(
                workshopRoot,
                staged,
                WallpaperIngestor.Request.workshop("123456789", "Everyone", WallpaperIngestor.ConflictPolicy.KEEP_BOTH),
                () -> true,
                () -> false);
        assertTrue("KEEP_BOTH must store under local-*", res.savedId().startsWith("local-"));
        assertTrue(res.sourceDirectory().isDirectory());
        assertEquals(
                "original",
                new String(
                        Files.readAllBytes(new File(existingWorkshopDir, "marker.txt").toPath()),
                        StandardCharsets.UTF_8));
    }
}
