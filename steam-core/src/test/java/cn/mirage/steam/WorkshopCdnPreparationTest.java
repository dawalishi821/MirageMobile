package cn.mirage.steam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.util.SteamKitWebRequestException;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class WorkshopCdnPreparationTest {
    private static Server server(int index) {
        Server server = Server.fromHostAndPort("cdn" + index + ".example.com", 443);
        server.setType$javasteam("CDN");
        server.setWeightedLoad$javasteam(index);
        return server;
    }

    @Test(timeout = 5_000)
    public void fatalAuthorizationFailureStopsRefillsAndKeepsOriginalError() {
        var fatal = new OutOfMemoryError("synthetic failure");
        var calls = new AtomicInteger();
        var servers = List.of(server(0), server(1), server(2), server(3), server(4));
        try (var preparation = new WorkshopCdnPreparation(servers, host -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new CompletionException(new ExecutionException(fatal)));
        }, () -> false)) {
            preparation.start();
            assertSame(fatal, assertThrows(OutOfMemoryError.class, preparation::awaitRoutes));
            assertEquals(1, calls.get());
        }
    }

    @Test(timeout = 5_000)
    public void fatalAuthorizationWakesWaiterEvenWhenOtherRequestsArePending() throws Exception {
        var fatal = new LinkageError("synthetic failure");
        var pool = Executors.newSingleThreadExecutor();
        var pending = new ArrayList<CompletableFuture<String>>();
        var servers = List.of(server(0), server(1), server(2), server(3), server(4));
        try (var preparation = new WorkshopCdnPreparation(servers, host -> {
            var future = new CompletableFuture<String>();
            pending.add(future);
            return future;
        }, () -> false)) {
            preparation.start();
            var result = pool.submit(preparation::awaitRoutes);
            assertThrows(TimeoutException.class, () -> result.get(100, TimeUnit.MILLISECONDS));
            pending.get(0).completeExceptionally(fatal);
            var error = assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS));
            assertSame(fatal, error.getCause());
            pending.get(1).completeExceptionally(new IOException("late response"));
            assertEquals(4, pending.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 5_000)
    public void fatalLateAuthorizationWakesWorkersWaitingForAnotherHost() throws Exception {
        var fatal = new OutOfMemoryError("synthetic failure");
        var late = new CompletableFuture<String>();
        var rejected = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try (var preparation = new WorkshopCdnPreparation(List.of(server(0), server(1)),
                host -> host.startsWith("cdn0") ? CompletableFuture.completedFuture("first") : late,
                () -> false)) {
            preparation.start();
            var routes = preparation.awaitRoutes();
            var result = pool.submit(() -> routes.fetchChunk(4, () -> false, () -> {}, endpoint -> {
                var error = new SteamKitWebRequestException("rejected");
                error.setStatusCode(403);
                rejected.countDown();
                throw error;
            }, 1024, 3));
            assertTrue(rejected.await(1, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> result.get(100, TimeUnit.MILLISECONDS));
            late.completeExceptionally(fatal);
            var error = assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS));
            assertSame(fatal, error.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 5_000)
    public void sessionLossStopsAuthorizationAndDoesNotSpendRemainingAttempts() throws Exception {
        var disconnected = new AtomicBoolean();
        var pending = new CompletableFuture<String>();
        try (var preparation = new WorkshopCdnPreparation(List.of(server(0)),
                host -> pending, () -> false, disconnected::get)) {
            preparation.start();
            disconnected.set(true);
            assertThrows(WorkshopCdn.TransportStoppedException.class, preparation::awaitRoutes);
        }

        disconnected.set(false);
        var attempts = new AtomicInteger();
        try (var preparation = new WorkshopCdnPreparation(List.of(server(0), server(1)),
                host -> CompletableFuture.completedFuture(null), () -> false, disconnected::get)) {
            preparation.start();
            var routes = preparation.awaitRoutes();
            assertThrows(WorkshopCdn.TransportStoppedException.class, () ->
                    routes.fetchChunk(4, () -> false, () -> {}, endpoint -> {
                        attempts.incrementAndGet();
                        disconnected.set(true);
                        throw new IOException("Session disconnected while waiting for the body");
                    }, 1024, 2));
            assertThrows(WorkshopCdn.TransportStoppedException.class, () ->
                    routes.fetch(4, () -> false, () -> {}, endpoint -> attempts.incrementAndGet()));
            assertEquals(1, attempts.get());
        }
    }

    @Test(timeout = 5_000)
    public void rejectedChunkWaitsForAnOutstandingAuthorization() throws Exception {
        var late = new CompletableFuture<String>();
        var rejected = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        var attempts = new AtomicInteger();
        try (var preparation = new WorkshopCdnPreparation(List.of(server(0), server(1)),
                host -> host.startsWith("cdn0") ? CompletableFuture.completedFuture("first") : late,
                () -> false)) {
            preparation.start();
            var routes = preparation.awaitRoutes();
            var result = pool.submit(() -> routes.fetchChunk(4, () -> false, () -> {}, endpoint -> {
                attempts.incrementAndGet();
                if ("first".equals(endpoint.token())) {
                    var error = new SteamKitWebRequestException("rejected");
                    error.setStatusCode(403);
                    rejected.countDown();
                    throw error;
                }
                return endpoint.token();
            }, 1024, 3));
            assertTrue(rejected.await(1, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> result.get(100, TimeUnit.MILLISECONDS));
            late.complete("backup");
            assertEquals("backup", result.get(1, TimeUnit.SECONDS));
            assertEquals(2, attempts.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 5_000)
    public void lateManifestHostKeepsItsAttemptAfterFirstHostsCooldownExpires() throws Exception {
        var first = new WorkshopCdn.Endpoint(server(0), null);
        var late = new WorkshopCdn.Endpoint(server(1), null);
        var now = new AtomicLong();
        var routes = new WorkshopCdn(List.of(first), now::get);
        routes.setEndpointsPending(true);
        var attempts = new ArrayList<WorkshopCdn.Endpoint>();
        var started = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var result = pool.submit(() -> routes.fetch(2, () -> false, () -> {}, endpoint -> {
                attempts.add(endpoint);
                if (endpoint == first) {
                    started.countDown();
                    throw new IOException("Temporarily unavailable");
                }
                return endpoint;
            }));
            assertTrue(started.await(1, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> result.get(100, TimeUnit.MILLISECONDS));
            now.set(TimeUnit.SECONDS.toNanos(6));
            routes.addEndpoint(late);
            routes.setEndpointsPending(false);
            assertEquals(late, result.get(1, TimeUnit.SECONDS));
            assertEquals(List.of(first, late), attempts);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 5_000)
    public void firstReadyHostStartsManifestAndLateHostCanRescueIt() throws Exception {
        var requests = new LinkedHashMap<String, CompletableFuture<String>>();
        var servers = List.of(server(5), server(4), server(3), server(2), server(1), server(0));
        try (var preparation = new WorkshopCdnPreparation(servers,
                host -> requests.computeIfAbsent(host, unused -> new CompletableFuture<>()), () -> false)) {
            preparation.start();
            assertEquals(4, requests.size());
            assertFalse(requests.containsKey("cdn4.example.com"));
            requests.get("cdn0.example.com").completeExceptionally(new IOException());
            assertEquals(5, requests.size());
            requests.get("cdn3.example.com").complete("first");
            var tried = new ArrayList<String>();
            var switches = new AtomicInteger();
            String result = preparation.fetchManifest(switches::incrementAndGet, endpoint -> {
                tried.add(endpoint.server().getHost());
                if (tried.size() == 1) {
                    assertEquals("first", endpoint.token());
                    requests.get("cdn1.example.com").complete("late");
                    throw new IOException("First server unavailable");
                }
                return endpoint.token();
            });
            assertEquals("late", result);
            assertEquals(List.of("cdn3.example.com", "cdn1.example.com"), tried);
            assertEquals(1, switches.get());
            assertFalse(requests.get("cdn2.example.com").isDone());
            assertFalse(requests.containsKey("cdn5.example.com"));
        }
    }

    @Test(timeout = 5_000)
    public void ignoresIneligibleAndDuplicateHostsAndAllowsPublicCdn() throws Exception {
        Server proxy = server(0);
        proxy.setUseAsProxy$javasteam(true);
        Server restricted = server(1);
        restricted.setAllowedAppIds$javasteam(new int[]{1});
        Server badHost = server(2);
        badHost.setVHost$javasteam("localhost");
        Server wrongType = server(3);
        wrongType.setType$javasteam("Other");
        Server valid = server(4);
        valid.setVHost$javasteam("edge.example.com");
        Server duplicate = server(5);
        duplicate.setVHost$javasteam("EDGE.example.com");
        var requested = new ArrayList<String>();
        var servers = List.of(proxy, restricted, badHost, wrongType, valid, duplicate);
        try (var preparation = new WorkshopCdnPreparation(servers, host -> {
            requested.add(host);
            return CompletableFuture.completedFuture(null);
        }, () -> false)) {
            preparation.start();
            assertEquals(List.of("cdn4.example.com"), requested);
            WorkshopCdn.Endpoint endpoint = preparation.fetchManifest(() -> {}, selected -> selected);
            assertNull(endpoint.token());
            assertEquals("edge.example.com", endpoint.server().getHost());
        }
    }

    @Test(timeout = 5_000)
    public void failedAuthorizationCanFallBackToAnotherServerForTheSameVirtualHost() throws Exception {
        Server first = server(0);
        Server alternate = server(1);
        first.setVHost$javasteam("edge.example.com");
        alternate.setVHost$javasteam("EDGE.example.com");
        var requests = new ArrayList<String>();
        var pending = new CompletableFuture<String>();
        try (var preparation = new WorkshopCdnPreparation(List.of(first, alternate), host -> {
            requests.add(host);
            return requests.size() == 1 ? pending : CompletableFuture.completedFuture("fallback");
        }, () -> false)) {
            preparation.start();
            assertEquals(List.of("cdn0.example.com"), requests);
            pending.completeExceptionally(new IOException());
            assertEquals(List.of("cdn0.example.com", "cdn1.example.com"), requests);
            assertEquals("fallback", preparation.fetchManifest(() -> {}, WorkshopCdn.Endpoint::token));
        }
    }

    @Test(timeout = 5_000)
    public void cancellationSuppressesFurtherRequestsAndUnblocksWaiter() throws Exception {
        var cancelled = new AtomicBoolean();
        Thread caller = Thread.currentThread();
        var waiting = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        var requests = new ArrayList<CompletableFuture<String>>();
        var servers = List.of(server(0), server(1), server(2), server(3), server(4));
        try (var preparation = new WorkshopCdnPreparation(servers, host -> {
            var request = new CompletableFuture<String>();
            requests.add(request);
            return request;
        }, () -> {
            if (Thread.currentThread() != caller) {
                waiting.countDown();
            }
            return cancelled.get();
        })) {
            preparation.start();
            var result = pool.submit(preparation::awaitRoutes);
            assertTrue(waiting.await(1, TimeUnit.SECONDS));
            cancelled.set(true);
            requests.get(0).cancel(true);
            var error = assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof IOException);
            assertEquals(4, requests.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 5_000)
    public void allFailedAuthorizationsDoNotProducePublicEndpoints() {
        try (var preparation = new WorkshopCdnPreparation(List.of(server(0), server(1)), host -> {
            if ("cdn0.example.com".equals(host)) {
                throw new IllegalStateException();
            }
            var request = new CompletableFuture<String>();
            request.completeExceptionally(new IOException());
            return request;
        }, () -> false)) {
            preparation.start();
            assertThrows(IOException.class, preparation::awaitRoutes);
        }
    }

    @Test
    public void onlyTheItemReplyCanProvideActivationTime() throws Exception {
        var detail = new DirectWorkshopDownload.ApiReply("", 0L);
        var directory = new DirectWorkshopDownload.ApiReply("", 500L);
        assertTrue(directory.serverEpochSeconds() > 0L);
        assertThrows(DirectActivation.Failure.class, () -> detail.activationTime(250L, 100L));
        assertEquals(100L, detail.activationTime(0L, 100L));
        var dated = new DirectWorkshopDownload.ApiReply("", 200L);
        assertEquals(200L, dated.activationTime(250L, 100L));
        assertEquals(300L, dated.activationTime(250L, 300L));
    }
}
