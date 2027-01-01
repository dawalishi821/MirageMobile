package cn.mirage.steam;

import static cn.mirage.steam.SteamLocale.tr;

import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.util.SteamKitWebRequestException;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Manages Steam CDN endpoint selection, rate limiting, and failover during workshop downloads. */
final class WorkshopCdn {
    record Endpoint(Server server, String token) {}

    static final class UnavailableException extends IOException {
        UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** A closed client cannot be repaired by trying another server on the same dispatcher. */
    static final class TransportStoppedException extends IOException {
        TransportStoppedException(Throwable cause) {
            super(tr("下载连接已中断，请重试", "Download connection interrupted. Please retry."), cause);
        }
    }

    @FunctionalInterface
    interface Request<T> {
        T run(Endpoint endpoint) throws Exception;
    }

    static final long MAX_CDN_CHUNK_BYTES = 24L * 1024L * 1024L;
    static final long MAX_CDN_MANIFEST_BYTES = 32L * 1024L * 1024L;
    private static final long MAX_COOLDOWN_WAIT = TimeUnit.SECONDS.toNanos(20);
    private static final long REPROBE_NS = TimeUnit.SECONDS.toNanos(10);

    private final List<Node> nodes = new ArrayList<>();
    private final LongSupplier clock;
    private final BooleanSupplier disconnected;
    private final Runnable closePreparation;
    private boolean endpointsPending;
    private volatile Error authorizationFailure;
    private long requests;

    private static final class Node {
        final Endpoint endpoint;
        int inFlight;
        int failures;
        long cooldownUntil;
        long lastUse;
        long sampledAt;
        double averageNs;
        double nsPerByte;

        Node(Endpoint endpoint, long now) {
            this.endpoint = endpoint;
            this.cooldownUntil = now;
        }

        void sample(int bytes, long elapsedNs, long now) {
            sampledAt = now;
            double weight = averageNs == 0 ? 1.0 : 0.25;
            averageNs += (elapsedNs - averageNs) * weight;
            // Tiny metadata responses are useful for latency, not bandwidth estimation.
            if (bytes >= 64 * 1024) {
                double rate = (double) elapsedNs / bytes;
                nsPerByte += (rate - nsPerByte) * (nsPerByte == 0 ? 1.0 : weight);
            }
        }

        double cost(int bytes) {
            // Probe idle new nodes first. Do not pile requests onto an unmeasured connection.
            if (averageNs == 0) {
                return inFlight == 0 ? 0 : Double.MAX_VALUE;
            }
            double predictedNs = bytes < 64 * 1024 || nsPerByte == 0
                    ? averageNs : averageNs * 0.25 + nsPerByte * bytes * 0.75;
            return predictedNs * (1 + inFlight);
        }
    }

    WorkshopCdn(List<Endpoint> endpoints) {
        this(endpoints, System::nanoTime);
    }

    WorkshopCdn(List<Endpoint> endpoints, LongSupplier clock) {
        this(endpoints, clock, () -> false);
    }

    WorkshopCdn(List<Endpoint> endpoints, LongSupplier clock, BooleanSupplier disconnected) {
        this(endpoints, clock, disconnected, () -> {});
    }

    WorkshopCdn(List<Endpoint> endpoints, LongSupplier clock, BooleanSupplier disconnected,
                Runnable closePreparation) {
        if (endpoints.isEmpty()) {
            throw new IllegalArgumentException("No CDN endpoints");
        }
        this.clock = clock;
        this.disconnected = disconnected;
        this.closePreparation = closePreparation;
        endpoints.forEach(this::addEndpoint);
    }

    synchronized void addEndpoint(Endpoint endpoint) {
        nodes.add(new Node(endpoint, clock.getAsLong()));
        notifyAll();
    }

    synchronized void setEndpointsPending(boolean pending) {
        endpointsPending = pending;
        notifyAll();
    }

    synchronized void failAuthorization(Error fatal) {
        authorizationFailure = fatal;
        notifyAll();
    }

    void checkAuthorization() {
        Error fatal = authorizationFailure;
        if (fatal != null) {
            throw fatal;
        }
    }

    void finishAuthorization() {
        // Closing serializes with the last authorization callback. Do not hold the router lock here.
        closePreparation.run();
        checkAuthorization();
    }

    synchronized void coolDownConnections(Set<Server> failed) {
        long until = clock.getAsLong() + REPROBE_NS;
        for (Node node : nodes) {
            if (failed.contains(node.endpoint.server())) {
                node.cooldownUntil = until;
            }
        }
    }

    static Response limitStalledRequests(Interceptor.Chain chain) throws IOException {
        var path = chain.request().url().pathSegments();
        long maxBytes = -1L;
        if (path.size() >= 4 && "depot".equals(path.get(0))) {
            if ("chunk".equals(path.get(2))) {
                maxBytes = MAX_CDN_CHUNK_BYTES;
                chain = chain.withConnectTimeout(8, TimeUnit.SECONDS).withReadTimeout(10, TimeUnit.SECONDS);
            } else if ("manifest".equals(path.get(2))) {
                maxBytes = MAX_CDN_MANIFEST_BYTES;
                chain = chain.withConnectTimeout(8, TimeUnit.SECONDS).withReadTimeout(10, TimeUnit.SECONDS);
            }
        }
        Response response = chain.proceed(chain.request());
        if (maxBytes <= 0L || response.body() == null) {
            return response;
        }
        if (!response.isSuccessful()) {
            // JavaSteam may throw on manifest status before entering its response close block.
            // Retain status and Retry-After for failover, but release the unread error body.
            response.close();
            return response.newBuilder().body(ResponseBody.EMPTY).build();
        }
        ResponseBody body = response.body();
        long declared = body.contentLength();
        if (declared > maxBytes) {
            response.close();
            throw new IOException(tr("Steam CDN 响应超过大小上限", "Steam CDN response exceeded size limit"));
        }
        return response.newBuilder().body(boundedBody(body, maxBytes)).build();
    }

    private static ResponseBody boundedBody(ResponseBody delegate, long maxBytes) {
        BufferedSource boundedSource = Okio.buffer(new ForwardingSource(delegate.source()) {
            long totalRead = 0L;

            @Override
            public long read(Buffer sink, long byteCount) throws IOException {
                long read = super.read(sink, byteCount);
                if (read > 0L) {
                    if (read > maxBytes - totalRead) {
                        throw new IOException(tr("Steam CDN 响应超过大小上限", "Steam CDN response exceeded size limit"));
                    }
                    totalRead += read;
                    CdnRequests.onBytesRead();
                }
                return read;
            }
        });
        return new ResponseBody() {
            @Override
            public MediaType contentType() {
                return delegate.contentType();
            }

            @Override
            public long contentLength() {
                return delegate.contentLength();
            }

            @Override
            public BufferedSource source() {
                return boundedSource;
            }
        };
    }

    <T> T fetch(int attempts, BooleanSupplier stopped, Runnable switching, Request<T> request) throws Exception {
        return fetch(attempts, stopped, switching, request, 0, 0);
    }

    <T> T fetchChunk(int attempts, BooleanSupplier stopped, Runnable switching, Request<T> request,
                     int bytes, int parallelism) throws Exception {
        return fetch(attempts, stopped, switching, request, Math.max(1, bytes), Math.max(4, parallelism + 1));
    }

    private <T> T fetch(int attempts, BooleanSupplier stopped, Runnable switching, Request<T> request,
                        int bytes, int probeCount) throws Exception {
        Set<Node> tried = new HashSet<>();
        Set<Node> rejected = new HashSet<>();
        Exception last = null;
        Node previous = null;
        for (int attempt = 0; attempt < attempts; attempt++) {
            Node node = acquire(tried, rejected, stopped, bytes, probeCount);
            if (node == null) {
                break;
            }
            tried.add(node);
            Exception failure = null;
            boolean succeeded = false;
            long started = 0L;
            try {
                if (previous != null && previous != node) {
                    switching.run();
                }
                started = clock.getAsLong();
                T result = request.run(node.endpoint);
                checkAuthorization();
                succeeded = true;
                return result;
            } catch (Exception error) {
                checkAuthorization();
                WorkshopDownload.check(stopped);
                if (disconnected.getAsBoolean()) {
                    throw new TransportStoppedException(error);
                }
                checkTransportFailure(error);
                if (error instanceof InterruptedException || error instanceof IllegalArgumentException) {
                    throw error;
                }
                failure = error;
                last = error;
            } finally {
                if (release(node, failure, succeeded, started, bytes)) {
                    rejected.add(node);
                }
            }
            previous = node;
        }
        throw new UnavailableException(
                tr("Steam 下载节点暂时不可用，请稍后继续", "Steam CDN nodes are temporarily unavailable, please try again later"),
                last);
    }

    private synchronized Node acquire(Set<Node> tried, Set<Node> rejected, BooleanSupplier stopped,
                                      int bytes, int probeCount) throws Exception {
        long deadline = clock.getAsLong() + MAX_COOLDOWN_WAIT;
        while (true) {
            checkAuthorization();
            WorkshopDownload.check(stopped);
            if (disconnected.getAsBoolean()) {
                throw new TransportStoppedException(null);
            }
            long now = clock.getAsLong();
            long remaining = deadline - now;
            Node best = null;
            Node fallback = null;
            Node probe = null;
            int eligible = 0;
            long wait = Long.MAX_VALUE;
            for (Node node : nodes) {
                // Authorizations can complete during a manifest request. Try each server only once
                // for that manifest, even if a previous server's cooldown has already expired.
                if (rejected.contains(node) || (bytes == 0 && tried.contains(node))) {
                    continue;
                }
                long cooling = node.cooldownUntil - now;
                if (cooling > 0) {
                    wait = Math.min(wait, cooling);
                } else if (tried.contains(node)) {
                    if (fallback == null || node.inFlight < fallback.inFlight) {
                        fallback = node;
                    }
                } else if (bytes == 0) {
                    if (best == null || node.inFlight < best.inFlight) {
                        best = node;
                    }
                } else {
                    // Limit cold connections on long server lists. Occasionally revisit a slow
                    // or untested alternative, even if the current nodes never actually fail.
                    if (node.inFlight == 0 && (node.averageNs == 0 || now - node.sampledAt >= REPROBE_NS)
                            && (probe == null || node.lastUse < probe.lastUse)) {
                        probe = node;
                    }
                    if ((++eligible <= probeCount || node.averageNs > 0)
                            && (best == null || node.cost(bytes) < best.cost(bytes))) {
                        best = node;
                    }
                }
            }
            if (probe != null && (requests + 1) % 32 == 0) {
                best = probe;
            }
            if (best == null) {
                best = fallback;
            }
            if (best != null) {
                best.inFlight++;
                if (bytes > 0) {
                    best.lastUse = ++requests;
                }
                return best;
            }
            // A rejected first chunk may have no eligible node until another authorization arrives.
            // Only wait when a node can still appear or finish cooling within this request's budget.
            if (remaining <= 0 || (!endpointsPending && wait > remaining)) {
                return null;
            }
            wait(Math.min(100L, TimeUnit.NANOSECONDS.toMillis(Math.min(wait, remaining)) + 1));
        }
    }

    private synchronized boolean release(Node node, Exception failure, boolean succeeded,
                                         long started, int bytes) {
        node.inFlight--;
        long now = clock.getAsLong();
        if (succeeded) {
            if (bytes > 0) {
                node.sample(bytes, Math.max(1L, now - started), now);
            }
            // An older in-flight success must not clear a cooldown another worker just set.
            if (node.cooldownUntil - now <= 0) {
                node.failures = 0;
            }
            notifyAll();
            return false;
        }
        if (failure == null) {
            return false;
        }
        Throwable cause = unwrap(failure);
        long retryAfter = 0;
        if (cause instanceof SteamKitWebRequestException response) {
            int status = response.getStatusCode();
            if (status != 0 && status != 408 && status != 429 && status < 500) {
                // Cool down the rejecting node briefly so concurrent workers also rotate off it.
                long rejectCooldown = TimeUnit.SECONDS.toNanos(15);
                node.cooldownUntil = now + Math.max(node.cooldownUntil - now, rejectCooldown);
                notifyAll();
                return true;
            }
            if ((status == 429 || status == 503) && response.getHeaders() != null) {
                retryAfter = retryAfterSeconds(response.getHeaders().get("Retry-After"));
            }
        }

        node.failures = Math.min(node.failures + 1, 3);
        long cooldown = TimeUnit.SECONDS.toNanos(Math.max(retryAfter, 5L << (node.failures - 1)));
        node.cooldownUntil = now + Math.max(node.cooldownUntil - now, cooldown);
        notifyAll();
        return false;
    }

    static Throwable unwrap(Throwable cause) {
        while (cause.getCause() != null
                && (cause instanceof ExecutionException || cause instanceof CompletionException)) {
            cause = cause.getCause();
        }
        return cause;
    }

    static void checkTransportFailure(Exception error) throws TransportStoppedException {
        Throwable cause = unwrap(error);
        if (cause instanceof TransportStoppedException stopped) {
            throw stopped;
        }
        // OkHttp may expose a shut-down executor as an InterruptedIOException without a cause.
        // Socket timeouts are transient and must still participate in normal failover.
        if (cause instanceof RejectedExecutionException || cause instanceof CancellationException
                || (cause instanceof InterruptedIOException && !(cause instanceof SocketTimeoutException))) {
            throw new TransportStoppedException(cause);
        }
    }

    private static long retryAfterSeconds(String value) {
        if (value == null) {
            return 0;
        }
        try {
            return Math.min(86_400L, Long.parseLong(value));
        } catch (NumberFormatException ignored) {
            try {
                long until = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond();
                return Math.min(86_400L, until - System.currentTimeMillis() / 1000L + 1);
            } catch (DateTimeParseException invalid) {
                return 0;
            }
        }
    }
}
