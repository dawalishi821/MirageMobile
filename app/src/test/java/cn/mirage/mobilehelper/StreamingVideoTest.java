package cn.mirage.mobilehelper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cn.mirage.steam.WorkshopDownload;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class StreamingVideoTest {
    @Rule
    public final TemporaryFolder stage = new TemporaryFolder();

    private StreamingVideo stream;
    private File video;

    private WorkshopDownload.Progress prepare(String type) throws IOException {
        stream = new StreamingVideo("job", stage.getRoot());
        WorkshopDownload.Progress events = WorkshopService.downloadEvents(
                stream, null, (kind, phase, done, total) -> {}, () -> {});
        File project = stage.newFile("project.json");
        byte[] json = ("{\"type\":\"" + type + "\",\"file\":\"clip.mp4\"}").getBytes(StandardCharsets.UTF_8);
        Files.write(project.toPath(), json);
        video = stage.newFile("clip.mp4").getCanonicalFile();
        Files.write(video.toPath(), new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
        events.verified(video, 8, 0, 2);
        events.verified(project, json.length, 0, json.length);
        return events;
    }

    @Test
    public void previewAcceptsOnlyTheCompleteRootProjectRegardlessOfCaseInBothStagingLayouts() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            var root = Files.createDirectories(
                    stage.getRoot().toPath().resolve(direct ? "content/.direct-staging/42" : ".staging/42"));
            var media = Files.createDirectory(root.resolve("media"));
            var clip = Files.write(media.resolve("clip.mp4"), new byte[]{1, 2, 3, 4});
            byte[] scene = "{\"type\":\"scene\"}".getBytes(StandardCharsets.UTF_8);
            byte[] json = "{\"type\":\"video\",\"file\":\"media/clip.mp4\"}".getBytes(StandardCharsets.UTF_8);
            var nested = Files.write(media.resolve("PROJECT.JSON"), scene);
            var project = Files.write(root.resolve(direct ? "PROJECT.JSON" : "Project.Json"), json);
            var preview = new StreamingVideo("job", root.toFile());
            var events = WorkshopService.downloadEvents(preview, null, (kind, phase, done, total) -> {}, () -> {});
            events.verified(clip.toFile(), 4, 0, 2);
            events.verified(nested.toFile(), scene.length, 0, scene.length);
            int length = json.length;
            events.verified(project.toFile(), length, 1, length - 1);
            assertFalse(preview.available());
            events.verified(project.toFile(), length, 0, 1);
            assertTrue(preview.available());
            try (var reader = preview.openReader(buffering -> {}, () -> 0L)) {
                var bytes = new byte[4];
                assertEquals(2, reader.readAt(0, bytes, 0, 4));
                assertArrayEquals(new byte[]{1, 2, 0, 0}, bytes);
            }
        }
    }

    @Test
    public void previewNormalizesMetadataAndBindsOnlyToVerifiedMediaInEitherOrder() throws Exception {
        for (String layout : List.of(".staging/42", "content/.direct-staging/42")) {
            for (boolean projectFirst : List.of(false, true)) {
                for (String name : List.of("./media/clip.mp4", " media/clip.mp4 ", "Media/Clip.MP4",
                        " ././MeDiA/CLIP.mp4 ")) {
                    var root = Files.createDirectories(stage.newFolder().toPath().resolve(layout));
                    var preview = new StreamingVideo("test", root.toFile());
                    byte[] json = ("{\"type\":\"video\",\"file\":\"" + name + "\"}").getBytes(StandardCharsets.UTF_8);
                    var project = Files.write(root.resolve("Project.JSON"), json).toFile();
                    if (projectFirst) {
                        preview.verified(project, json.length, 0, json.length);
                    }
                    var other = Files.write(root.resolve("clip.mp4"), new byte[]{8, 8, 8, 8}).toFile();
                    preview.verified(other, 4, 0, 4);
                    assertFalse(preview.available());
                    var media = Files.createDirectory(root.resolve("media"));
                    var clip = Files.write(media.resolve("clip.mp4"), new byte[]{1, 2, 3, 4}).toFile();
                    preview.verified(clip, 4, 0, 2);
                    if (!projectFirst) {
                        preview.verified(project, json.length, 0, json.length);
                    }
                    assertTrue(preview.available());
                    try (var reader = preview.openReader(buffering -> {}, () -> 0L)) {
                        byte[] buf = new byte[4];
                        assertEquals(2, reader.readAt(0, buf, 0, 4));
                        assertArrayEquals(new byte[]{1, 2, 0, 0}, buf);
                    }
                }
            }
        }
    }

    @Test
    public void previewRejectsUnrelatedFilesAfterNormalizingTheProjectPath() throws Exception {
        var root = stage.newFolder().toPath();
        var clip = Files.write(root.resolve("clip.mp4"), new byte[]{1, 2}).toFile();
        for (String name : List.of("./../clip.mp4", "/clip.mp4", "./media/../clip.mp4", "other/clip.mp4")) {
            var preview = new StreamingVideo("test", root.toFile());
            byte[] json = ("{\"type\":\"video\",\"file\":\"" + name + "\"}").getBytes(StandardCharsets.UTF_8);
            var project = Files.write(root.resolve("project.json"), json).toFile();
            preview.verified(project, json.length, 0, json.length);
            preview.verified(clip, 2, 0, 2);
            assertFalse(preview.available());
        }
    }

    @Test
    public void seekOnlyPrioritizesMissingBytesAndWaitsForVerification() throws Exception {
        var events = prepare("video");
        var requests = new AtomicInteger();
        events.onRangeRequester((file, offset) -> {
            assertFalse(Thread.holdsLock(stream));
            assertEquals(video, file);
            assertEquals(5, offset);
            requests.incrementAndGet();
        });
        var waiting = new CountDownLatch(2);
        var pool = Executors.newFixedThreadPool(2);
        try (var reader = stream.openReader(buffering -> {
            if (buffering) {
                waiting.countDown();
            }
        }, () -> 100L)) {
            byte[] first = new byte[4];
            byte[] second = new byte[4];
            assertEquals(2, reader.readAt(0, first, 0, 4));
            assertEquals(-1, reader.readAt(8, first, 0, 1));
            assertEquals(0, requests.get());
            var a = pool.submit(() -> reader.readAt(5, first, 0, 4));
            var b = pool.submit(() -> reader.readAt(5, second, 0, 4));
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            assertEquals(1, requests.get());
            assertFalse(a.isDone());
            assertFalse(b.isDone());
            events.verified(video, 8, 4, 3);
            assertEquals(2, a.get(5, TimeUnit.SECONDS).intValue());
            assertEquals(2, b.get(5, TimeUnit.SECONDS).intValue());
            assertArrayEquals(new byte[]{6, 7, 0, 0}, first);
            assertArrayEquals(first, second);
            assertEquals(1, requests.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 5_000)
    public void resumedReaderCanRequestWhenQueueBecomesAvailable() throws Exception {
        var events = prepare("video");
        var requests = new AtomicInteger();
        try (var reader = stream.openReader(buffering -> {
            if (buffering) {
                events.onRangeRequester((file, offset) -> {
                    requests.incrementAndGet();
                    events.verified(file, 8, offset, 1);
                });
            }
        }, () -> 100L)) {
            byte[] data = new byte[1];
            assertEquals(1, reader.readAt(4, data, 0, 1));
            assertEquals(5, data[0]);
            assertEquals(1, requests.get());
        }
    }

    @Test(timeout = 5_000)
    public void missingReadRetriesItsHintWithoutExtendingTheDeadline() throws Exception {
        var events = prepare("video");
        var clock = new AtomicLong();
        var requests = new AtomicInteger();
        events.onRangeRequester((file, offset) -> {
            requests.incrementAndGet();
            clock.addAndGet(10_000L);
        });
        try (var reader = stream.openReader(buffering -> {}, clock::get)) {
            byte[] data = new byte[1];
            assertThrows(IOException.class, () -> reader.readAt(4, data, 0, 1));
            assertEquals(3, requests.get());
            assertEquals(30_000L, clock.get());
            assertEquals(0, data[0]);
        }
    }

    @Test(timeout = 5_000)
    public void detachedQueueAndCancellationCannotExposeUnverifiedBytes() throws Exception {
        var events = prepare("video");
        events.onRangeRequester((file, offset) -> { throw new AssertionError("detached queue"); });
        events.onRangeRequester(null);
        try (var reader = stream.openReader(buffering -> {
            if (buffering) {
                stream.finish(false);
            }
        }, () -> 100L)) {
            byte[] data = new byte[1];
            assertThrows(IOException.class, () -> reader.readAt(4, data, 0, 1));
            assertEquals(0, data[0]);
            assertFalse(stream.available());
        }
    }

    @Test
    public void nonVideoProjectSkipsSubsequentCanonicalLookups() throws Exception {
        var events = prepare("scene");
        events.verified(new File("other.mp4") {
            @Override public File getCanonicalFile() { throw new AssertionError("unneeded path lookup"); }
        }, 8, 0, 8);
        assertFalse(stream.available());
    }
}
