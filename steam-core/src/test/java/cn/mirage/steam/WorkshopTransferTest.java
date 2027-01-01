package cn.mirage.steam;

import static cn.mirage.steam.WorkshopResumeTest.entry;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import in.dragonbra.javasteam.steam.cdn.Server;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class WorkshopTransferTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    private static final int MIB = 1024 * 1024;
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private static List<WorkshopCdn.Endpoint> nodes(int count) {
        var result = new ArrayList<WorkshopCdn.Endpoint>();
        for (int i = 0; i < count; i++) {
            result.add(new WorkshopCdn.Endpoint(new Server(), null));
        }
        return result;
    }

    @Test
    public void probesBeyondWorkerCountAndLearnsFromSuccessfulSlowRequests() throws Exception {
        var endpoints = nodes(5);
        var now = new AtomicLong();
        var routes = new WorkshopCdn(endpoints, now::get);
        int[] counts = new int[5];
        for (int n = 0; n < 120; n++) {
            routes.fetchChunk(4, () -> false, () -> {}, endpoint -> {
                int index = endpoints.indexOf(endpoint);
                counts[index]++;
                now.addAndGet((5L - index) * 1_000_000L);
                return 0;
            }, MIB, 3);
        }
        assertTrue(counts[0] > 0 && counts[0] < 10);
        assertTrue(counts[3] >= 25);
        assertTrue(counts[4] >= 75);
    }

    @Test
    public void respectsConnectionCooldownThenSamplesRecoveredServer() throws Exception {
        var endpoints = nodes(2);
        var now = new AtomicLong();
        var routes = new WorkshopCdn(endpoints, now::get);
        routes.coolDownConnections(Set.of(endpoints.get(0).server()));
        assertSame(endpoints.get(1), routes.fetchChunk(4, () -> false, () -> {}, e -> e, MIB, 3));
        now.set(12 * SECOND);
        assertSame(endpoints.get(0), routes.fetchChunk(4, () -> false, () -> {}, e -> e, MIB, 3));
    }

    @Test(timeout = 5_000)
    public void pendingFirstRequestDoesNotBlockAnotherNode() throws Exception {
        var endpoints = nodes(2);
        var routes = new WorkshopCdn(endpoints);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> routes.fetchChunk(4, () -> false, () -> {}, endpoint -> {
                started.countDown();
                finish.await();
                return endpoint;
            }, MIB, 2));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertSame(endpoints.get(1), routes.fetchChunk(4, () -> false, () -> {}, e -> e, MIB, 2));
            finish.countDown();
            assertSame(endpoints.get(0), first.get(2, TimeUnit.SECONDS));
        } finally {
            finish.countDown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 5_000)
    public void prioritizesMissingVideoRangeWithoutChangingBytesOrStarvingFifo()
            throws Exception {
        for (boolean direct : List.of(true, false)) {
            var root = temp.newFolder();
            var stage = new File(root, "stage");
            byte[][] chunks = new byte[16][1];
            byte[] expected = new byte[chunks.length];
            for (int i = 0; i < chunks.length; i++) {
                chunks[i][0] = expected[i] = (byte) (i + 1);
            }
            var video = entry("wall.mp4", chunks);
            var requested = new AtomicReference<WorkshopDownload.RangeRequester>();
            var order = new ArrayList<Long>();
            var observer = new WorkshopDownload.Progress() {
                @Override public void update(String phase, long completed, long total) {}

                @Override public void onRangeRequester(WorkshopDownload.RangeRequester requester) {
                    requested.set(requester);
                }

                @Override public void verified(File file, long length, long offset, int bytes) {
                    if (file.getName().equals("wall.mp4")) {
                        order.add(offset);
                        if (offset == 0) {
                            requested.get().request(file, 4);
                        } else if (offset == 5) {
                            // Two readers miss different ranges before a worker can pick either.
                            requested.get().request(file, 7);
                            requested.get().request(file, 7);
                            requested.get().request(file, 2);
                        }
                    }
                }
            };
            File out = WorkshopDownload.materialize(stage, new File(root, "done"), new File(root, "old"), root,
                    direct, List.of(entry("project.json", new byte[]{'{', '}'}), video), 1, () -> false, observer,
                    new WorkshopCdn(nodes(2)), (endpoint, chunk, bytes, stopped) -> {
                        if (bytes.length == 2) {
                            bytes[0] = '{';
                            bytes[1] = '}';
                        } else {
                            bytes[0] = expected[(int) chunk.getOffset()];
                        }
                        return bytes.length;
                    });
            assertNull(requested.get());
            assertEquals(List.of(0L, 4L, 5L, 15L, 7L, 2L, 14L), order.subList(0, 7));
            assertEquals(chunks.length, order.size());
            assertArrayEquals(expected, Files.readAllBytes(out.toPath().resolve("wall.mp4")));
        }
    }

    @Test(timeout = 5_000)
    public void reusesOnlyCompletedChunksAndNeverRecyclesFailedDestination() throws Exception {
        var root = temp.newFolder();
        byte[] part = {1, 2, 3};
        var payload = entry("file", part, part, part);
        var buffers = new ArrayList<byte[]>();
        WorkshopDownload.materialize(new File(root, "stage"), new File(root, "done"), new File(root, "old"), root,
                true, List.of(entry("project.json", new byte[]{'{', '}'}), payload), 1, () -> false,
                (phase, done, total) -> {}, new WorkshopCdn(nodes(2)), (endpoint, chunk, bytes, stopped) -> {
                    if (bytes.length == 2) {
                        bytes[0] = '{';
                        bytes[1] = '}';
                    } else {
                        buffers.add(bytes);
                        if (buffers.size() == 2) {
                            throw new IOException("Retry on another node");
                        }
                        System.arraycopy(part, 0, bytes, 0, part.length);
                    }
                    return bytes.length;
                });
        assertEquals(4, buffers.size());
        assertSame(buffers.get(0), buffers.get(1));
        assertNotSame(buffers.get(1), buffers.get(2));
        assertSame(buffers.get(2), buffers.get(3));
    }

    @Test(timeout = 10_000)
    public void writesCoverEveryRangeExactlyOnceInBothModes() throws Exception {
        for (boolean direct : List.of(false, true)) {
            File root = temp.newFolder();
            int size = 4096;
            byte[][] chunks = new byte[128][size];
            byte[] expected = new byte[chunks.length * size];
            for (int i = 0; i < chunks.length; i++) {
                Arrays.fill(chunks[i], (byte) (i + 1));
                System.arraycopy(chunks[i], 0, expected, i * size, size);
            }
            var offsets = ConcurrentHashMap.<Long>newKeySet();
            // MP4 tail priority forces non-sequential writes even when memory limits us to one worker.
            File out = WorkshopDownload.materialize(
                    new File(root, "stage"), new File(root, "done"), new File(root, "old"), root, direct,
                    List.of(entry("project.json", new byte[]{'{', '}'}), entry("data.mp4", chunks)),
                    6, () -> false, (phase, done, total) -> {}, new WorkshopCdn(nodes(4)),
                    (endpoint, chunk, bytes, cancelled) -> {
                        if (chunk.getUncompressedLength() == 2) {
                            bytes[0] = '{';
                            bytes[1] = '}';
                            return 2;
                        }
                        assertTrue(offsets.add(chunk.getOffset()));
                        System.arraycopy(expected, (int) chunk.getOffset(), bytes, 0, size);
                        return size;
                    });
            assertEquals(chunks.length, offsets.size());
            assertArrayEquals(expected, Files.readAllBytes(out.toPath().resolve("data.mp4")));
        }
    }

    @Test(timeout = 5_000)
    public void cancellingWakesParkedWorkersAndDetachesRangeListener() throws Exception {
        var root = temp.newFolder();
        byte[][] chunks = new byte[80][];
        Arrays.fill(chunks, new byte[]{42});
        var file = entry("data", chunks);
        var stopped = new AtomicBoolean();
        var listener = new AtomicReference<WorkshopDownload.RangeRequester>();
        var observer = new WorkshopDownload.Progress() {
            @Override public void update(String phase, long done, long total) {}
            @Override public void onRangeRequester(WorkshopDownload.RangeRequester requester) {
                listener.set(requester);
            }
        };
        var calls = new AtomicInteger();
        File destination = new File(root, "done");
        assertThrows(IOException.class, () -> WorkshopDownload.materialize(
                new File(root, "stage"), destination, new File(root, "old"), root, false,
                List.of(entry("project.json", new byte[]{'{', '}'}), file), 6, stopped::get, observer,
                new WorkshopCdn(nodes(4)), (endpoint, chunk, bytes, cancelled) -> {
                    if (calls.incrementAndGet() >= 5) {
                        stopped.set(true);
                    }
                    return bytes.length;
                }));
        assertTrue(stopped.get());
        assertFalse(destination.exists());
        assertNull(listener.get());
    }
}
