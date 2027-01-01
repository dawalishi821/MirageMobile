package cn.mirage.steam;

import static cn.mirage.steam.SteamLocale.tr;

import in.dragonbra.javasteam.steam.cdn.Server;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** One download's CDN authorizations. Late results join the same router as the first usable endpoint. */
final class WorkshopCdnPreparation implements AutoCloseable {
    private static final int MAX_ENDPOINTS = 4;

    private record Candidate(String host, String authHost) {}

    private final List<Candidate> candidates = new ArrayList<>();
    private final Set<String> hosts = new HashSet<>();
    private final Function<String, CompletableFuture<String>> authorize;
    private final BooleanSupplier cancelled;
    private final BooleanSupplier disconnected;
    private WorkshopCdn routes;
    private int pending;
    private int ready;
    private boolean closed;
    private volatile Error fatalFailure;

    WorkshopCdnPreparation(List<Server> candidates, Function<String, CompletableFuture<String>> authorize,
                           BooleanSupplier cancelled) {
        this(candidates, authorize, cancelled, () -> false);
    }

    WorkshopCdnPreparation(List<Server> candidates, Function<String, CompletableFuture<String>> authorize,
                           BooleanSupplier cancelled, BooleanSupplier disconnected) {
        this.authorize = authorize;
        this.cancelled = cancelled;
        this.disconnected = disconnected;
        var ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator.comparingDouble(Server::getWeightedLoad));
        for (Server server : ordered) {
            if (server.getUseAsProxy()
                    || !("CDN".equals(server.getType()) || "SteamCache".equals(server.getType()))
                    || (server.getAllowedAppIds().length > 0
                        && Arrays.stream(server.getAllowedAppIds()).noneMatch(app -> app == SteamCore.APP_ID))) {
                continue;
            }
            String host = server.getVHost() == null || server.getVHost().isEmpty()
                    ? server.getHost() : server.getVHost();
            if (host != null && host.matches("[A-Za-z0-9.-]+") && !WorkshopDownload.isDisallowedHost(host)) {
                this.candidates.add(new Candidate(host.toLowerCase(Locale.ROOT), server.getHost()));
            }
        }
    }

    boolean cancelled() {
        Error fatal = fatalFailure;
        if (fatal != null) {
            throw fatal;
        }
        return cancelled.getAsBoolean();
    }

    boolean stopped() {
        return cancelled() || disconnected.getAsBoolean();
    }

    synchronized void start() {
        while (!closed && fatalFailure == null && !stopped() && pending + ready < MAX_ENDPOINTS) {
            // A virtual host may have several authorization hosts. Keep alternates for failed RPCs.
            Candidate next = candidates.stream().filter(c -> !hosts.contains(c.host())).findFirst().orElse(null);
            if (next == null) {
                return;
            }
            candidates.remove(next);
            CompletableFuture<WorkshopCdn.Endpoint> request;
            try {
                request = authorize.apply(next.authHost())
                        .thenApply(token -> new WorkshopCdn.Endpoint(Server.fromHostAndPort(next.host(), 443), token));
            } catch (RuntimeException unavailable) {
                if (WorkshopCdn.unwrap(unavailable) instanceof Error fatal) {
                    fail(fatal);
                    return;
                }
                continue;
            }
            hosts.add(next.host());
            pending++;
            request.whenComplete((endpoint, error) -> complete(next.host(), endpoint, error));
        }
    }

    // Throwing out of whenComplete would only fail its discarded dependent future. Wake the
    // caller and any workers already using a router while later authorizations were pending.
    private void fail(Error fatal) {
        fatalFailure = fatal;
        if (routes != null) {
            routes.failAuthorization(fatal);
        }
        notifyAll();
    }

    private synchronized void complete(String host, WorkshopCdn.Endpoint endpoint, Throwable error) {
        pending--;
        if (closed || fatalFailure != null || stopped()) {
            notifyAll();
            return;
        }
        try {
            if (error != null && WorkshopCdn.unwrap(error) instanceof Error fatal) {
                fail(fatal);
                return;
            }
            if (endpoint == null) {
                hosts.remove(host);
                start(); // Replace a failed RPC without exceeding the concurrency limit.
            } else {
                if (routes == null) {
                    routes = new WorkshopCdn(List.of(endpoint), System::nanoTime, disconnected, this::close);
                } else {
                    routes.addEndpoint(endpoint);
                }
                ready++;
            }
        } catch (Error fatal) {
            fail(fatal);
            return;
        }
        if (routes != null && pending == 0) {
            routes.setEndpointsPending(false);
        }
        notifyAll();
    }

    synchronized WorkshopCdn awaitRoutes() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WorkshopDownload.REQUEST_IDLE_MS);
        while (routes == null && pending > 0 && !closed && deadline - System.nanoTime() > 0) {
            WorkshopDownload.check(this::cancelled);
            if (disconnected.getAsBoolean()) {
                throw new WorkshopCdn.TransportStoppedException(null);
            }
            wait(200L);
        }
        WorkshopDownload.check(this::cancelled);
        if (disconnected.getAsBoolean()) {
            throw new WorkshopCdn.TransportStoppedException(null);
        }
        if (routes == null || closed) {
            throw new IOException(
                    tr("Steam 未返回可用的 HTTPS 内容服务器", "Steam returned no usable HTTPS content servers"));
        }
        routes.setEndpointsPending(pending > 0);
        return routes;
    }

    <T> T fetchManifest(Runnable switching, WorkshopCdn.Request<T> request) throws Exception {
        return awaitRoutes().fetch(MAX_ENDPOINTS, cancelled, switching, request);
    }

    @Override
    public synchronized void close() {
        // The owning coroutine scope cancels outstanding RPCs. Suppress refills as it shuts down.
        closed = true;
        if (routes != null) {
            routes.setEndpointsPending(false);
        }
        notifyAll();
    }
}
