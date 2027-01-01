package cn.mirage.mobilehelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class WorkshopStagingCleanupTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    private static Path writeText(Path file, String text) throws IOException {
        return Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String readText(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static Path stage(Path root, boolean direct) throws IOException {
        Path folder = Files.createDirectories(root.resolve(direct ? "content/.direct-staging" : ".staging"));
        Files.createDirectory(folder.resolve("123"));
        Files.createFile(folder.resolve("123.chunks"));
        Files.createFile(folder.resolve("123.chunks.tmp"));
        return folder;
    }

    private static Path backup(Path root, boolean direct) {
        return root.resolve(direct ? "content/.direct-staging/123.previous" : "content/123.previous");
    }

    @Test
    public void cancellingRestoredDependencyKeepsPackageOtherChannelAndOnlyBackup() throws Exception {
        for (boolean direct : List.of(false, true)) {
            Path root = temp.newFolder().toPath();
            Path active = stage(root, direct);
            Path other = stage(root, !direct);
            Path original = Files.createDirectories(backup(root, direct)).resolve("project.json");
            writeText(original, "original");
            Path pkg = Files.createDirectories(root.resolve("packages")).resolve("123.mpkg");
            writeText(pkg, "package");
            var job = new WorkshopTasks.Job();
            job.id = "456";
            job.localConversion = true;
            job.state = "PAUSED";
            job.setDependencyStage("999", !direct);
            job.setDependencyStage("123", direct);
            var preferences = new TransferQueueAndFilterTest.InMemoryPrefs();
            WorkshopTasks.save(preferences, job);
            var restored = WorkshopTasks.read(preferences, WorkshopTasks.Queue.CONVERSION);
            assertEquals("123", restored.stagingItem());
            assertEquals(direct, restored.directStage());
            WorkshopTasks.discardStageFiles(root.toFile(), restored);
            assertEquals("package", readText(pkg));
            assertEquals("original", readText(original));
            for (String name : List.of("123", "123.chunks", "123.chunks.tmp")) {
                assertFalse(Files.exists(active.resolve(name)));
                assertTrue(Files.exists(other.resolve(name)));
            }
        }
    }

    @Test
    public void cleanupOnlyRemovesTheMatchingBackupAfterAReplacementIsInstalled() throws Exception {
        for (boolean direct : List.of(false, true)) {
            Path root = temp.newFolder().toPath();
            stage(root, direct);
            Path old = Files.createDirectories(backup(root, direct));
            Path unrelated = Files.createDirectories(backup(root, !direct));
            Path installed = Files.createDirectories(root.resolve("content/123"));
            var job = new WorkshopTasks.Job();
            job.id = "123";
            job.directDownload = direct;
            WorkshopTasks.discardStageFiles(root.toFile(), job);
            assertTrue(Files.exists(old));
            writeText(installed.resolve("project.json"), "new");
            WorkshopTasks.discardStageFiles(root.toFile(), job);
            assertFalse(Files.exists(old));
            assertTrue(Files.exists(unrelated));
            assertEquals("new", readText(installed.resolve("project.json")));
        }
    }

    @Test
    public void linkedLedgerIsRejectedBeforeDeletingStagedDataAndCanBeRetried() throws Exception {
        for (boolean direct : List.of(false, true)) {
            Path root = temp.newFolder().toPath();
            Path active = stage(root, direct);
            Path target = writeText(root.resolve("other"), "untouched");
            Path ledger = active.resolve("123.chunks");
            Files.delete(ledger);
            Files.createSymbolicLink(ledger, target);
            var job = new WorkshopTasks.Job();
            job.id = "123";
            job.directDownload = direct;
            assertThrows(IOException.class, () -> WorkshopTasks.discardStageFiles(root.toFile(), job));
            assertTrue(Files.isDirectory(active.resolve("123")));
            assertTrue(Files.isSymbolicLink(ledger));
            Files.delete(ledger);
            WorkshopTasks.discardStageFiles(root.toFile(), job);
            assertFalse(Files.exists(active.resolve("123")));
            assertEquals("untouched", readText(target));
        }
    }

    @Test
    public void deleteRemovesBothLedgersAndKeepsUnrelatedDownloads() throws Exception {
        Path root = temp.getRoot().toPath();
        var directories = List.of(root.resolve(".staging"), root.resolve("content/.direct-staging"));
        for (Path staging : directories) {
            Files.createDirectories(staging.resolve("123"));
            Files.createFile(staging.resolve("123.chunks"));
            Files.createFile(staging.resolve("123.chunks.tmp"));
            Files.createFile(staging.resolve("1234.chunks"));
        }
        Files.createDirectories(backup(root, false));
        Files.createDirectories(backup(root, true));
        Path pkg = Files.createDirectories(root.resolve("packages")).resolve("123.mpkg");
        Files.createFile(pkg);
        WorkshopTasks.delete(root.toFile(), "123");
        assertFalse(Files.exists(backup(root, false)));
        assertFalse(Files.exists(backup(root, true)));
        assertFalse(Files.exists(pkg));
        for (Path staging : directories) {
            assertFalse(Files.exists(staging.resolve("123")));
            assertFalse(Files.exists(staging.resolve("123.chunks")));
            assertFalse(Files.exists(staging.resolve("123.chunks.tmp")));
            assertTrue(Files.isRegularFile(staging.resolve("1234.chunks")));
        }
    }
}
