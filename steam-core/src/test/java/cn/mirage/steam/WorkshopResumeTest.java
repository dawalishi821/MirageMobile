package cn.mirage.steam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;

import in.dragonbra.javasteam.enums.EDepotFileFlag;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.types.ChunkData;
import in.dragonbra.javasteam.types.FileData;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public final class WorkshopResumeTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    private static final byte[] PROJECT = {'{', '}'};
    private static final WorkshopDownload.Progress QUIET = (phase, done, total) -> {};
    private static final WorkshopDownload.ChunkLoader NO_FETCH = (endpoint, chunk, buffer, stopped) -> {
        throw new AssertionError("Unexpected download at " + chunk.getOffset());
    };

    static FileData entry(String name, byte[]... parts) throws Exception {
        FileData file = new FileData();
        file.setFileName(name);
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        for (byte[] part : parts) {
            digest.update(part);
            int a = 0, b = 0;
            for (byte v : part) {
                a = (a + (v & 255)) % 65521;
                b = (b + a) % 65521;
            }
            byte[] hash = MessageDigest.getInstance("SHA-1").digest(part);
            file.getChunks().add(new ChunkData(hash, (b << 16) | a, file.getTotalSize(), part.length, part.length));
            file.setTotalSize(file.getTotalSize() + part.length);
        }
        file.setFileHash(digest.digest());
        return file;
    }

    private static File run(File stage, boolean direct, FileData data, BooleanSupplier cancelled,
                            WorkshopDownload.Progress progress, WorkshopDownload.ChunkLoader loader) throws Exception {
        return run(stage, direct, data, cancelled, progress, loader, new File(stage.getParentFile(), "backup"));
    }

    private static File run(File stage, boolean direct, FileData data, BooleanSupplier cancelled,
                            WorkshopDownload.Progress progress, WorkshopDownload.ChunkLoader loader, File backup)
            throws Exception {
        File root = stage.getParentFile();
        return WorkshopDownload.materialize(stage, new File(root, "installed"), backup,
                root, direct, List.of(entry("project.json", PROJECT), data), 1, cancelled, progress,
                new WorkshopCdn(List.of(new WorkshopCdn.Endpoint(null, null))), loader);
    }

    @Test
    public void updatedManifestRepairsOnlyConflictsAndKeepsVerifiedChunks() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (boolean wasDirectory : List.of(false, true)) {
                Path root = temp.newFolder().toPath();
                Path stage = Files.createDirectory(root.resolve("stage"));
                Files.write(stage.resolve("project.json"), PROJECT);
                Files.writeString(root.resolve("stage.chunks"), "project.json\t0\n");
                Files.writeString(stage.resolve("other"), "prune after validation");
                Path data = stage.resolve("data");
                Files.writeString(wasDirectory ? Files.createDirectory(data).resolve("file") : data, "old");
                String path = wasDirectory ? "data" : "data/file";
                var installed = run(stage.toFile(), direct, entry(path, new byte[]{42}), () -> false, QUIET,
                        (node, chunk, out, stopped) -> {
                            assertEquals(1, chunk.getUncompressedLength());
                            assertTrue(Files.isRegularFile(stage.resolve("other")));
                            out[0] = 42;
                            return 1;
                        });
                assertArrayEquals(new byte[]{42}, Files.readAllBytes(installed.toPath().resolve(path)));
                assertFalse(Files.exists(installed.toPath().resolve("other")));
            }
        }
    }

    @Test
    public void conflictingDirectoryStillRejectsSymbolicLinks() throws Exception {
        Path root = temp.newFolder().toPath();
        Path stage = Files.createDirectory(root.resolve("stage"));
        Files.write(stage.resolve("project.json"), PROJECT);
        Path original = Files.writeString(root.resolve("unrelated"), "keep");
        Path link = Files.createSymbolicLink(Files.createDirectory(stage.resolve("data")).resolve("child"), original);
        assertThrows(IOException.class, () ->
                run(stage.toFile(), false, entry("data", new byte[]{42}), () -> false, QUIET, NO_FETCH));
        assertTrue(Files.isSymbolicLink(link));
        assertEquals("keep", Files.readString(original));
    }

    @Test
    public void unreadablePreviousFileAllowsBothCompleteStageAndRedownload() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (boolean staged : List.of(false, true)) {
                Path root = temp.newFolder().toPath();
                Path old = Files.createDirectory(root.resolve("installed")).resolve("data");
                Files.write(old, new byte[]{19});
                Path stage = Files.createDirectory(root.resolve("stage"));
                Files.write(stage.resolve("project.json"), PROJECT);
                if (staged) {
                    Files.write(stage.resolve("data"), new byte[]{42});
                }
                old.toFile().setReadable(false, false);
                try {
                    assumeFalse("The process can still read the old file", Files.isReadable(old));
                    AtomicInteger calls = new AtomicInteger();
                    run(stage.toFile(), direct, entry("data", new byte[]{42}), () -> false, QUIET,
                            (node, chunk, out, stopped) -> {
                                calls.incrementAndGet();
                                out[0] = 42;
                                return 1;
                            });
                    assertEquals(staged ? 0 : 1, calls.get());
                    assertArrayEquals(new byte[]{42}, Files.readAllBytes(old));
                } finally {
                    if (Files.exists(old)) {
                        old.toFile().setReadable(true);
                    }
                }
            }
        }
    }

    @Test
    public void cancellationDuringBackupCleanupKeepsTheOldInstallAndResumeLedger() throws Exception {
        for (boolean direct : List.of(false, true)) {
            Path root = temp.newFolder().toPath();
            Path stage = Files.createDirectory(root.resolve("stage"));
            Files.write(stage.resolve("project.json"), PROJECT);
            Files.write(stage.resolve("data"), new byte[]{42});
            Path original = Files.writeString(Files.createDirectory(root.resolve("installed")).resolve("data"), "old");
            var cancelled = new AtomicBoolean();
            File backup = new File(root.toFile(), "backup") {
                @Override public File[] listFiles() {
                    cancelled.set(true);
                    return super.listFiles();
                }
            };
            Files.writeString(Files.createDirectory(backup.toPath()).resolve("child"), "stale");
            var data = entry("data", new byte[]{42});
            assertThrows(IOException.class, () ->
                    run(stage.toFile(), direct, data, cancelled::get, QUIET, NO_FETCH, backup));
            assertTrue(cancelled.get());
            assertEquals("old", Files.readString(original));
            assertTrue(Files.isRegularFile(root.resolve("stage.chunks")));
            run(stage.toFile(), direct, data, () -> false, QUIET, NO_FETCH);
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(original));
        }
    }

    @Test
    public void pauseBetweenMovesRestoresOldInstallButPauseAfterCommitKeepsNewInstall() throws Exception {
        for (boolean direct : List.of(false, true)) {
            Path root = temp.newFolder().toPath();
            Path stage = Files.createDirectory(root.resolve("stage"));
            Files.write(stage.resolve("project.json"), PROJECT);
            Files.write(stage.resolve("data"), new byte[]{42});
            Path installed = Files.createDirectory(root.resolve("installed"));
            Files.writeString(installed.resolve("data"), "old");
            var data = entry("data", new byte[]{42});
            BooleanSupplier betweenMoves = () -> !Files.exists(installed) && Files.isDirectory(root.resolve("backup"));
            assertThrows(IOException.class, () -> run(stage.toFile(), direct, data, betweenMoves, QUIET, NO_FETCH));
            assertEquals("old", Files.readString(installed.resolve("data")));
            assertTrue(Files.isRegularFile(root.resolve("stage.chunks")));

            BooleanSupplier afterCommit = () -> !Files.exists(stage);
            var result = run(stage.toFile(), direct, data, afterCommit, QUIET, NO_FETCH);
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(result.toPath().resolve("data")));
            assertFalse(Files.exists(root.resolve("stage.chunks")));
        }
    }

    @Test
    public void cleanupFailureAfterSwapCannotUndoASuccessfulInstall() throws Exception {
        for (boolean direct : List.of(false, true)) {
            Path root = temp.newFolder().toPath();
            Path stage = Files.createDirectory(root.resolve("stage"));
            Files.write(stage.resolve("project.json"), PROJECT);
            Files.write(stage.resolve("data"), new byte[]{42});
            Files.writeString(Files.createDirectory(root.resolve("installed")).resolve("data"), "old");
            File backup = new File(root.toFile(), "backup") {
                @Override public File[] listFiles() { return null; }
            };
            var installed = run(stage.toFile(), direct, entry("data", new byte[]{42}), () -> false,
                    QUIET, NO_FETCH, backup);
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(installed.toPath().resolve("data")));
            assertEquals("old", Files.readString(backup.toPath().resolve("data")));
            assertFalse(Files.exists(root.resolve("stage.chunks")));
        }
    }

    @Test
    public void invalidLedgerIsRebuiltAndSurvivesCancellationBeforeFinalVerification() throws Exception {
        for (boolean direct : List.of(false, true)) {
            for (String invalid : List.of("oversize", "utf8", "truncated", "long-line", "interrupted")) {
                File root = temp.newFolder();
                Path stage = Files.createDirectory(root.toPath().resolve("stage"));
                Path ledger = root.toPath().resolve("stage.chunks");
                byte[] data = {4, 5, 6};
                Files.write(stage.resolve("project.json"), PROJECT);
                Files.write(stage.resolve("data.bin"), data);
                switch (invalid) {
                    case "oversize" -> {
                        try (RandomAccessFile file = new RandomAccessFile(ledger.toFile(), "rw")) {
                            file.setLength(16 * 1024 * 1024 + 1);
                        }
                    }
                    case "utf8" -> Files.write(ledger, new byte[]{(byte) 0xff});
                    case "truncated" -> Files.writeString(ledger, "data.bin\t");
                    case "long-line" -> Files.writeString(ledger, "x".repeat(8193) + "\t0\n");
                    case "interrupted" -> {
                        Files.writeString(ledger, "project.json\t0\n");
                        Files.writeString(root.toPath().resolve("stage.chunks.tmp"), "data.bin\t");
                    }
                }
                AtomicBoolean cancelled = new AtomicBoolean();
                var stop = WorkshopDownload.Progress.of((kind, phase, done, total) -> {
                    if (kind == WorkshopDownload.Phase.VERIFYING) {
                        cancelled.set(true);
                    }
                });
                FileData file = entry("data.bin", data);
                assertThrows(IOException.class,
                        () -> run(stage.toFile(), direct, file, cancelled::get, stop, NO_FETCH));
                assertTrue(cancelled.get());
                assertEquals("project.json\t0\ndata.bin\t0\n", Files.readString(ledger));
                File installed = run(stage.toFile(), direct, file, () -> false, QUIET, NO_FETCH);
                assertArrayEquals(data, Files.readAllBytes(installed.toPath().resolve("data.bin")));
                assertFalse(Files.exists(ledger));
            }
        }
    }

    @Test
    public void missingLedgerDoesNotAuthorizeSteamSparseZeroChunk() throws Exception {
        File root = temp.newFolder();
        Path stage = Files.createDirectory(root.toPath().resolve("stage"));
        Files.write(stage.resolve("project.json"), PROJECT);
        byte[] zeros = new byte[16];
        Files.write(stage.resolve("data.bin"), zeros);
        Files.writeString(root.toPath().resolve("stage.chunks"), "bad\n");
        AtomicInteger calls = new AtomicInteger();
        run(stage.toFile(), false, entry("data.bin", zeros), () -> false, QUIET, (endpoint, chunk, out, stopped) -> {
            calls.incrementAndGet();
            assertEquals(zeros.length, chunk.getUncompressedLength());
            return zeros.length;
        });
        assertEquals(1, calls.get());
    }

    @Test
    public void onlyCopiesVerifiedOldChunksAndReportsLocalActivity() throws Exception {
        for (boolean direct : List.of(false, true)) {
            File root = temp.newFolder();
            Path installed = Files.createDirectory(root.toPath().resolve("installed"));
            Files.write(installed.resolve("project.json"), PROJECT);
            byte[] first = new byte[300_001];
            Arrays.fill(first, (byte) 0x35);
            byte[] changed = {9, 8, 7};
            byte[] old = Arrays.copyOf(first, first.length + changed.length);
            Arrays.fill(old, first.length, old.length, (byte) 1);
            Files.write(installed.resolve("data.bin"), old);
            File stage = new File(root, "stage");
            AtomicInteger calls = new AtomicInteger();
            AtomicInteger ticks = new AtomicInteger();
            var progress = new WorkshopDownload.Progress() {
                @Override public void update(String phase, long done, long total) {}
                @Override public void activity() { ticks.incrementAndGet(); }
            };
            run(stage, direct, entry("data.bin", first, changed), () -> false, progress,
                    (endpoint, chunk, out, stopped) -> {
                        calls.incrementAndGet();
                        assertEquals(first.length, chunk.getOffset());
                        byte[] staged = Files.readAllBytes(stage.toPath().resolve("data.bin"));
                        assertArrayEquals(Arrays.copyOf(first, old.length), staged);
                        assertArrayEquals(old, Files.readAllBytes(installed.resolve("data.bin")));
                        System.arraycopy(changed, 0, out, 0, changed.length);
                        return changed.length;
                    });
            assertEquals(1, calls.get());
            assertTrue(ticks.get() > 0);
            System.arraycopy(changed, 0, old, first.length, changed.length);
            assertArrayEquals(old, Files.readAllBytes(installed.resolve("data.bin")));
        }
    }

    @Test
    public void shrinkingStagedFilesReclaimsRealSpaceBeforeCheckingNewFiles() throws Exception {
        for (boolean direct : List.of(false, true)) {
            checkStagedShrink(direct, false);
            checkStagedShrink(direct, true);
        }
    }

    private void checkStagedShrink(boolean direct, boolean sparse) throws Exception {
        File root = temp.newFolder();
        Path installed = Files.createDirectory(root.toPath().resolve("installed"));
        Path old = Files.writeString(installed.resolve("data"), "old install");
        Path stagePath = Files.createDirectory(root.toPath().resolve("stage"));
        Files.write(stagePath.resolve("project.json"), PROJECT);
        File tail = stagePath.resolve("data").toFile();
        int originalSize = 1024 * 1024;
        try (RandomAccessFile file = new RandomAccessFile(tail, "rw")) {
            if (sparse) {
                file.setLength(originalSize);
            } else {
                file.write(new byte[originalSize]);
            }
            file.seek(0);
            file.write(42);
        }
        // Bound capacity independently of the test machine. Only allocated blocks can be reclaimed.
        var checks = new AtomicInteger();
        File stage = new File(root, "stage") {
            @Override public long getUsableSpace() {
                checks.incrementAndGet();
                long reclaimed = sparse ? 0L : originalSize - tail.length();
                return 16L * 1024 * 1024 + 128 * 1024 + reclaimed;
            }
        };
        byte[] extra = new byte[900 * 1024];
        Arrays.fill(extra, (byte) 7);
        var manifest = List.of(entry("project.json", PROJECT), entry("new", extra), entry("data", new byte[]{42}));
        var calls = new AtomicInteger();
        Callable<File> install = () -> WorkshopDownload.materialize(
                stage, installed.toFile(), new File(root, "backup"), root, direct, manifest, 1, () -> false, QUIET,
                new WorkshopCdn(List.of(new WorkshopCdn.Endpoint(null, null))), (node, chunk, out, stopped) -> {
                    calls.incrementAndGet();
                    assertEquals(1L, tail.length());
                    assertEquals("old install", Files.readString(old));
                    assertEquals(extra.length, chunk.getUncompressedLength());
                    System.arraycopy(extra, 0, out, 0, extra.length);
                    return extra.length;
                });
        if (sparse) {
            assertThrows(IOException.class, install::call);
            assertEquals(1, checks.get());
            assertEquals(0, calls.get());
            assertFalse(Files.exists(stagePath.resolve("new")));
            assertEquals("old install", Files.readString(old));
        } else {
            install.call();
            assertEquals(2, checks.get());
            assertEquals(1, calls.get());
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(old));
            assertArrayEquals(extra, Files.readAllBytes(installed.resolve("new")));
        }
    }

    @Test
    public void invalidManifestCannotTrimExistingStagingFiles() throws Exception {
        for (boolean direct : List.of(false, true)) {
            File root = temp.newFolder();
            Path stage = Files.createDirectory(root.toPath().resolve("stage"));
            Path original = Files.writeString(stage.resolve("data"), "unchanged");
            var manifest = List.of(entry("project.json", PROJECT),
                    entry("data", new byte[]{42}), entry("data", new byte[]{21}));
            assertThrows(IOException.class, () -> WorkshopDownload.materialize(
                    stage.toFile(), new File(root, "installed"), new File(root, "backup"), root,
                    direct, manifest, 1, () -> false, QUIET,
                    new WorkshopCdn(List.of(new WorkshopCdn.Endpoint(null, null))), NO_FETCH));
            assertEquals("unchanged", Files.readString(original));
        }
    }

    @Test
    public void verifiedFilesSurviveCaseOnlyChangesToTheManifestOnResume() throws Exception {
        byte[] payload = {5};
        for (boolean direct : List.of(false, true)) {
            Path stage = temp.newFolder().toPath();
            Files.write(stage.resolve("Project.JSON"), PROJECT);
            Files.write(Files.createDirectory(stage.resolve("Media")).resolve("Data"), payload);
            File output = run(stage.toFile(), direct, entry("media/data", payload), () -> false, QUIET,
                    (endpoint, chunk, buffer, stop) -> {
                        byte[] bytes = chunk.getUncompressedLength() == PROJECT.length ? PROJECT : payload;
                        System.arraycopy(bytes, 0, buffer, 0, bytes.length);
                        return bytes.length;
                    });
            assertTrue(Arrays.asList(output.list()).contains("project.json"));
            assertArrayEquals(PROJECT, Files.readAllBytes(output.toPath().resolve("project.json")));
            assertArrayEquals(payload, Files.readAllBytes(output.toPath().resolve("media/data")));
        }
    }

    @Test
    public void incompletePruneCannotReplaceTheExistingInstallation() throws Exception {
        for (boolean direct : List.of(false, true)) {
            Path root = temp.newFolder().toPath();
            File stage = new File(root.toFile(), "stage") {
                @Override public File[] listFiles() { return null; }
            };
            Files.createDirectory(stage.toPath());
            Files.write(stage.toPath().resolve("project.json"), PROJECT);
            Files.write(stage.toPath().resolve("data"), new byte[]{5});
            Path old = Files.writeString(Files.createDirectory(root.resolve("installed")).resolve("old"), "keep");
            assertThrows(IOException.class, () ->
                    run(stage, direct, entry("data", new byte[]{5}), () -> false, QUIET, NO_FETCH));
            assertEquals("keep", Files.readString(old));
        }
    }

    @Test
    public void lateFatalAuthorizationDuringLocalReuseOrVerificationStopsBeforeSwap() throws Exception {
        for (var phase : List.of(WorkshopDownload.Phase.DOWNLOADING, WorkshopDownload.Phase.VERIFYING)) {
            Path root = temp.newFolder().toPath();
            Path stage = Files.createDirectory(root.resolve("stage"));
            Path old = Files.writeString(Files.createDirectory(root.resolve("installed")).resolve("old"), "keep");
            Files.write(stage.resolve("project.json"), PROJECT);
            Server first = Server.fromHostAndPort("ready.invalid", 443);
            Server next = Server.fromHostAndPort("later.invalid", 443);
            first.setType$javasteam("CDN");
            next.setType$javasteam("CDN");
            var late = new CompletableFuture<String>();
            var fatal = new OutOfMemoryError("synthetic");
            try (var prep = new WorkshopCdnPreparation(List.of(first, next),
                    host -> host.startsWith("ready") ? CompletableFuture.completedFuture("ready") : late,
                    () -> false)) {
                prep.start();
                var routes = prep.awaitRoutes();
                var progress = WorkshopDownload.Progress.of((kind, message, done, total) -> {
                    if (kind == phase) {
                        assertEquals(total, done);
                        late.completeExceptionally(fatal);
                    }
                });
                assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> WorkshopDownload.materialize(
                        stage.toFile(), root.resolve("installed").toFile(), root.resolve("backup").toFile(),
                        root.toFile(), false, List.of(entry("project.json", PROJECT)), 1, () -> false,
                        progress, routes, NO_FETCH)));
                assertEquals("keep", Files.readString(old));
                assertTrue(Files.isRegularFile(stage.resolve("project.json")));
                assertFalse(Files.exists(root.resolve("backup")));
            }
        }
    }

    @Test
    public void invalidProjectMetadataCannotAlterStagingOrRestoreBackup() throws Exception {
        FileData data = entry("data", new byte[]{42});
        FileData replacement = entry("old", new byte[]{17});
        FileData directory = entry("project.json");
        directory.getFlags().add(EDepotFileFlag.Directory);
        var manifests = List.of(
                List.of(data, replacement),
                List.of(data, replacement, entry("nested/project.json", PROJECT)),
                List.of(data, replacement, directory),
                List.of(data, replacement, entry("project.json")),
                List.of(data, replacement, entry("Project.JSON", new byte[1024 * 1024 + 1])));
        for (boolean direct : List.of(false, true)) {
            for (var manifest : manifests) {
                Path root = temp.newFolder().toPath();
                Path stage = Files.createDirectory(root.resolve("stage"));
                Path original = Files.writeString(stage.resolve("data"), "keep this tail");
                Path child = Files.writeString(Files.createDirectory(stage.resolve("old")).resolve("child"), "keep");
                Path backup = Files.createDirectory(root.resolve("backup"));
                Path ledger = Files.writeString(root.resolve("stage.chunks"), "unchanged");
                IOException error = assertThrows(IOException.class, () -> WorkshopDownload.materialize(
                        stage.toFile(), root.resolve("installed").toFile(), backup.toFile(), root.toFile(),
                        direct, manifest, 1, () -> false, QUIET,
                        new WorkshopCdn(List.of(new WorkshopCdn.Endpoint(null, null))), NO_FETCH));
                assertTrue(error.getMessage().contains(direct ? "PROJECT_JSON_MISSING" : "project.json"));
                assertEquals("keep this tail", Files.readString(original));
                assertEquals("keep", Files.readString(child));
                assertEquals("unchanged", Files.readString(ledger));
                assertTrue(Files.isDirectory(backup));
                assertFalse(Files.exists(root.resolve("installed")));
                assertFalse(Files.exists(root.resolve("stage.chunks.tmp")));
            }
        }
    }

    @Test
    public void mixedCaseProjectAcceptsTheSizeLimitButStillRequiresAJsonObject() throws Exception {
        byte[] valid = Arrays.copyOf(PROJECT, 1024 * 1024);
        Arrays.fill(valid, PROJECT.length, valid.length, (byte) ' ');
        for (boolean direct : List.of(false, true)) {
            for (byte[] bytes : List.of(valid, new byte[]{'[', ']'})) {
                Path root = temp.newFolder().toPath();
                Path stage = Files.createDirectory(root.resolve("stage"));
                Files.write(stage.resolve("Project.JSON"), bytes);
                var manifest = List.of(entry("Project.JSON", bytes));
                Callable<File> install = () -> WorkshopDownload.materialize(
                        stage.toFile(), root.resolve("installed").toFile(), root.resolve("backup").toFile(),
                        root.toFile(), direct, manifest, 1, () -> false, QUIET,
                        new WorkshopCdn(List.of(new WorkshopCdn.Endpoint(null, null))), NO_FETCH);
                if (bytes == valid) {
                    assertArrayEquals(valid, Files.readAllBytes(install.call().toPath().resolve("project.json")));
                } else {
                    assertThrows(IOException.class, install::call);
                    assertFalse(Files.exists(root.resolve("installed")));
                }
            }
        }
    }

    @Test
    public void tightSpaceAllowsOneCopyOfEachRangeAndReservesSpaceForMissingBytes() throws Exception {
        for (boolean direct : List.of(false, true)) {
            File root = temp.newFolder();
            Path installed = Files.createDirectory(root.toPath().resolve("installed"));
            Path stagePath = Files.createDirectory(root.toPath().resolve("stage"));
            Files.write(stagePath.resolve("project.json"), PROJECT);
            int half = 256 * 1024;
            byte[] old = new byte[half * 2];
            Arrays.fill(old, (byte) 1);
            String name = ".mirage-verified-chunks.tmp";
            Files.write(installed.resolve(name), old);
            byte[] replacement = new byte[half];
            Arrays.fill(replacement, (byte) 2);
            FileData data = entry(name, Arrays.copyOf(old, half), replacement);

            // Simulate one file's worth of free space plus the safety margin. The two
            // non-zero ranges in the old file cost space only if actually written to stage.
            AtomicInteger spaceChecks = new AtomicInteger();
            File stage = new File(root, "stage") {
                @Override public long getUsableSpace() {
                    spaceChecks.incrementAndGet();
                    long available = 16L * 1024 * 1024 + old.length;
                    Path file = stagePath.resolve(name);
                    if (Files.exists(file)) {
                        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
                            assertEquals(1, in.read());
                            available -= half;
                            in.seek(half);
                            if (in.read() != 0) {
                                available -= half;
                            }
                        } catch (IOException e) {
                            throw new AssertionError(e);
                        }
                    }
                    return available;
                }
            };
            AtomicInteger downloaded = new AtomicInteger();
            run(stage, direct, data, () -> false, QUIET, (endpoint, chunk, out, stopped) -> {
                assertEquals(half, chunk.getOffset());
                System.arraycopy(replacement, 0, out, 0, half);
                downloaded.addAndGet(half);
                return half;
            });
            assertEquals(2, spaceChecks.get());
            assertEquals(half, downloaded.get());
            System.arraycopy(replacement, 0, old, half, half);
            assertArrayEquals(old, Files.readAllBytes(installed.resolve(name)));
        }
    }

    @Test
    public void cancellingMidCopyPreservesSourceAndNextAttemptRepairsPartialChunk() throws Exception {
        File root = temp.newFolder();
        Path installed = Files.createDirectory(root.toPath().resolve("installed"));
        Files.write(installed.resolve("project.json"), PROJECT);
        byte[] bytes = new byte[400_000];
        Arrays.fill(bytes, (byte) 0x55);
        Files.write(installed.resolve("data.bin"), bytes);
        File stage = new File(root, "stage");
        File staged = new File(stage, "data.bin");
        FileData data = entry("data.bin", bytes);
        BooleanSupplier stopWhenWriting = () -> {
            if (!staged.exists()) {
                return false;
            }
            try (RandomAccessFile in = new RandomAccessFile(staged, "r")) {
                return in.read() == 0x55;
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        };
        assertThrows(IOException.class, () -> run(stage, true, data, stopWhenWriting, QUIET, NO_FETCH));
        byte[] partial = Files.readAllBytes(staged.toPath());
        assertEquals(0x55, partial[0]);
        assertEquals(0, partial[partial.length - 1]);
        assertArrayEquals(bytes, Files.readAllBytes(installed.resolve("data.bin")));
        run(stage, true, data, () -> false, QUIET, NO_FETCH);
        assertArrayEquals(bytes, Files.readAllBytes(installed.resolve("data.bin")));
    }

    @Test
    public void finalVerificationStillRejectsContentWithValidChunkChecksums() throws Exception {
        File root = temp.newFolder();
        Path installed = Files.createDirectory(root.toPath().resolve("installed"));
        Files.write(installed.resolve("project.json"), PROJECT);
        byte[] bytes = {6, 5, 4};
        Files.write(installed.resolve("data.bin"), bytes);
        FileData data = entry("data.bin", bytes);
        data.getFileHash()[0] ^= 1;
        assertThrows(IOException.class, () ->
                run(new File(root, "stage"), true, data, () -> false, QUIET, NO_FETCH));
        assertArrayEquals(bytes, Files.readAllBytes(installed.resolve("data.bin")));
        assertFalse(Files.exists(root.toPath().resolve("stage/data.bin")));
    }
}
