package cn.mirage.steam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import in.dragonbra.javasteam.steam.cdn.Client;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration;
import in.dragonbra.javasteam.types.ChunkData;
import in.dragonbra.javasteam.types.DepotManifest;
import in.dragonbra.javasteam.util.SteamKitWebRequestException;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;
import okio.Okio;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class CdnRequestsTest {
    private static final byte[] CONTENT = {1, 2, 3, 4};
    private static final WorkshopDownload.Progress QUIET = (phase, done, total) -> {};

    private static ChunkData chunk() {
        return new ChunkData(new byte[20], 0, 0, CONTENT.length, CONTENT.length);
    }

    private static OkHttpClient.Builder offline() {
        return new OkHttpClient.Builder()
                .dns(host -> { throw new AssertionError("Unexpected network access"); })
                .eventListenerFactory(CdnRequests.listenerFactory())
                .addInterceptor(WorkshopCdn::limitStalledRequests);
    }

    private static Client client(OkHttpClient http) {
        return new Client(new SteamClient(SteamConfiguration.create(builder -> builder.withHttpClient(http))));
    }

    private static WorkshopCdn twoServers() {
        return new WorkshopCdn(List.of(
                new WorkshopCdn.Endpoint(Server.fromHostAndPort("one.invalid", 443), null),
                new WorkshopCdn.Endpoint(Server.fromHostAndPort("two.invalid", 443), null)));
    }

    private static Response response(okhttp3.Request request, InputStream input) {
        ResponseBody body = new ResponseBody() {
            private final BufferedSource source = Okio.buffer(Okio.source(input));

            @Override public okhttp3.MediaType contentType() { return null; }
            @Override public long contentLength() { return CONTENT.length; }
            @Override public BufferedSource source() { return source; }
        };
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build();
    }

    private static void hold(CountDownLatch waiting, CountDownLatch release) throws IOException {
        waiting.countDown();
        try {
            release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        throw new IOException("offline fixture");
    }

    @Test(timeout = 10_000)
    public void cancellationReachesHeadersAndBodyWithoutClosingSharedClient() throws Exception {
        var calls = new ConcurrentHashMap<String, Call>();
        var waiting = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var http = offline().addInterceptor(chain -> {
            String host = chain.request().url().host();
            calls.put(host, chain.call());
            if ("headers.invalid".equals(host)) {
                hold(waiting, release);
            }
            if ("body.invalid".equals(host)) {
                return response(chain.request(), new InputStream() {
                    @Override public int read() throws IOException {
                        hold(waiting, release);
                        return -1;
                    }
                });
            }
            return response(chain.request(), new ByteArrayInputStream(CONTENT));
        }).build();
        var workers = Executors.newFixedThreadPool(2);
        var stopped = new AtomicBoolean();
        try (var client = client(http); var second = new CdnRequests(client, QUIET)) {
            Future<DepotManifest> manifest;
            try (var first = new CdnRequests(client, QUIET)) {
                manifest = workers.submit(() -> first.manifest(
                        1, 2L, 3L, Server.fromHostAndPort("headers.invalid", 443), null, null, () -> false));
                var payload = workers.submit(() -> second.chunk(
                        1, chunk(), Server.fromHostAndPort("body.invalid", 443),
                        new byte[4], null, null, stopped::get));
                assertTrue(waiting.await(3, TimeUnit.SECONDS));
                stopped.set(true);
                assertThrows(ExecutionException.class, () -> payload.get(2, TimeUnit.SECONDS));
                assertTrue(calls.get("body.invalid").isCanceled());
                assertFalse(calls.get("headers.invalid").isCanceled());
            }
            assertTrue(calls.get("headers.invalid").isCanceled());
            release.countDown();
            assertThrows(ExecutionException.class, () -> manifest.get(2, TimeUnit.SECONDS));
            byte[] next = new byte[4];
            assertEquals(4, second.chunk(1, chunk(), Server.fromHostAndPort("ok.invalid", 443),
                    next, null, null, () -> false));
            assertArrayEquals(CONTENT, next);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void realBodyReadsRenewTheRequestDeadlineAcrossTwoMinutesOfSimulatedNetworkTime() {
        var clock = new AtomicLong();
        var updates = new AtomicInteger();
        var progress = new WorkshopDownload.Progress() {
            @Override public void update(String phase, long done, long total) {}
            @Override public void activity() { updates.incrementAndGet(); }
        };
        var http = offline().addInterceptor(chain -> response(chain.request(), new ByteArrayInputStream(CONTENT) {
            @Override public synchronized int read(byte[] bytes, int offset, int count) {
                int n = super.read(bytes, offset, Math.min(1, count));
                if (n > 0) {
                    clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
                }
                return n;
            }
        })).build();
        try (var client = client(http); var requests = new CdnRequests(client, progress, clock::get)) {
            byte[] destination = new byte[4];
            assertEquals(4, requests.chunk(1, chunk(), Server.fromHostAndPort("slow.invalid", 443),
                    destination, null, null, () -> false));
            assertArrayEquals(CONTENT, destination);
            assertEquals(TimeUnit.SECONDS.toNanos(120), clock.get());
            assertEquals(5, updates.get());
        }
    }

    @Test
    public void manifestFailureClosesBodyAndPreservesRetryHeaders() {
        var closed = new AtomicBoolean();
        var http = offline().addInterceptor(chain -> response(chain.request(), new ByteArrayInputStream(CONTENT) {
            @Override public void close() {
                closed.set(true);
            }
        }).newBuilder().header("Retry-After", "15").code(429).build()).build();
        try (var client = client(http); var requests = new CdnRequests(client, QUIET)) {
            var error = assertThrows(ExecutionException.class, () -> requests.manifest(
                    1, 2L, 3L, Server.fromHostAndPort("limited.invalid", 443), null, null, () -> false));
            assertTrue(closed.get());
            var failure = (SteamKitWebRequestException) error.getCause();
            assertEquals(429, failure.getStatusCode());
            assertEquals("15", failure.getHeaders().get("Retry-After"));
        }
    }

    @Test
    public void memoryFailureEscapesChunkAndManifestRetriesWithoutChangingNodes() {
        var calls = new AtomicInteger();
        var fatal = new OutOfMemoryError("synthetic allocation failure");
        var http = offline().addInterceptor(chain -> {
            calls.incrementAndGet();
            return response(chain.request(), new ByteArrayInputStream(CONTENT) {
                @Override public synchronized int read(byte[] input, int offset, int count) {
                    throw fatal;
                }
            });
        }).build();
        try (var client = client(http); var requests = new CdnRequests(client, QUIET)) {
            var routes = twoServers();
            var switches = new AtomicInteger();
            // Coroutine stack recovery can copy an exception while preserving its type and message.
            var chunkFailure = assertThrows(OutOfMemoryError.class, () ->
                    routes.fetchChunk(2, () -> false, switches::incrementAndGet,
                            endpoint -> requests.chunk(1, chunk(), endpoint.server(),
                                    new byte[4], null, null, () -> false), CONTENT.length, 2));
            assertEquals(fatal.getMessage(), chunkFailure.getMessage());
            assertEquals(1, calls.get());
            var manifestFailure = assertThrows(OutOfMemoryError.class, () ->
                    routes.fetch(2, () -> false, switches::incrementAndGet,
                            endpoint -> requests.manifest(1, 2L, 3L, endpoint.server(), null, null, () -> false)));
            assertEquals(fatal.getMessage(), manifestFailure.getMessage());
            assertEquals(2, calls.get());
            assertEquals(0, switches.get());
        }
        var failed = new CompletableFuture<Integer>();
        failed.completeExceptionally(new CompletionException(new ExecutionException(fatal)));
        assertSame(fatal, assertThrows(OutOfMemoryError.class, () -> WorkshopDownload.waitFor(failed, () -> false)));
    }

    @Test(timeout = 5_000)
    public void dispatcherShutdownIsNotAnEndpointFailure() {
        var calls = new AtomicInteger();
        var http = offline().addInterceptor(chain -> {
            calls.incrementAndGet();
            throw new IOException("Unexpected request after shutdown");
        }).build();
        Client client = client(http);
        try (var requests = new CdnRequests(client, QUIET)) {
            client.close();
            var attempts = new AtomicInteger();
            assertThrows(WorkshopCdn.TransportStoppedException.class,
                    () -> twoServers().fetchChunk(4, () -> false, () -> {}, endpoint -> {
                        attempts.incrementAndGet();
                        return requests.chunk(1, chunk(), endpoint.server(), new byte[4], null, null, () -> false);
                    }, CONTENT.length, 2));
            assertEquals(1, attempts.get());
            assertEquals(0, calls.get());
        }
    }

    @Test
    public void socketTimeoutCanStillFailOverToAnotherNode() throws Exception {
        var calls = new AtomicInteger();
        var http = offline().addInterceptor(chain -> {
            if (calls.incrementAndGet() == 1) {
                throw new SocketTimeoutException("slow endpoint");
            }
            return response(chain.request(), new ByteArrayInputStream(CONTENT));
        }).build();
        try (var client = client(http); var requests = new CdnRequests(client, QUIET)) {
            byte[] data = new byte[4];
            int size = twoServers().fetchChunk(2, () -> false, () -> {},
                    endpoint -> requests.chunk(1, chunk(), endpoint.server(), data, null, null, () -> false),
                    CONTENT.length, 2);
            assertEquals(2, calls.get());
            assertEquals(CONTENT.length, size);
            assertArrayEquals(CONTENT, data);
        }
    }

    @Test
    public void readsKeepLargeChunksAliveButPollingDoesNot() throws Exception {
        var clock = new AtomicLong();
        var updates = new AtomicInteger();
        var progress = new WorkshopDownload.Progress() {
            @Override public void update(String phase, long done, long total) {
                throw new AssertionError("Unverified bytes must not advance download percentage");
            }
            @Override public void activity() { updates.incrementAndGet(); }
        };
        var activity = new WorkshopDownload.NetworkActivity(progress, clock::get);
        for (int second = 1; second <= 120; second++) {
            clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
            assertFalse(activity.expired());
            activity.received();
            activity.received();
        }
        assertEquals(120, updates.get());
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(WorkshopDownload.REQUEST_IDLE_MS));
        var stalled = new CompletableFuture<Integer>();
        assertThrows(SocketTimeoutException.class, () -> WorkshopDownload.waitFor(stalled, () -> false, activity));
        assertTrue(stalled.isCancelled());
        assertEquals(120, updates.get());
    }
}
