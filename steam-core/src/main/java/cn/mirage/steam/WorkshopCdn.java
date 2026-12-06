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
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Manages Steam CDN endpoint selection, rate limiting, and failover during workshop downloads. */
final class WorkshopCdn {
    record Endpoint(Server server, String token) {}

    static final class UnavailableException extends IOException {
        UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @FunctionalInterface
    interface Request<T> {
        T run(Endpoint endpoint) throws Exception;
    }

    static final long MAX_CDN_CHUNK_BYTES = 24L * 1024L * 1024L;
    static final long MAX_CDN_MANIFEST_BYTES = 32L * 1024L * 1024L;
    private static final long MAX_COOLDOWN_WAIT = TimeUnit.SECONDS.toNanos(20);

    private final List<Node> nodes;

    private static final class Node {
        final Endpoint endpoint;
        int inFlight;
        int failures;
        long cooldownUntil;

        Node(Endpoint endpoint) {
            this.endpoint = endpoint;
            this.cooldownUntil = System.nanoTime();
        }
    }

    WorkshopCdn(List<Endpoint> endpoints) {
        if (endpoints.isEmpty()) {
            throw new IllegalArgumentException("No CDN endpoints");
        }
        this.nodes = endpoints.stream().map(Node::new).toList();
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
        Set<Node> tried = new HashSet<>();
        Set<Node> rejected = new HashSet<>();
        Exception last = null;
        Node previous = null;
        for (int attempt = 0; attempt < attempts; attempt++) {
            Node node = acquire(tried, rejected, stopped);
            if (node == null) {
                break;
            }
            tried.add(node);
            Exception failure = null;
            boolean succeeded = false;
            try {
                if (previous != null && previous != node) {
                    switching.run();
                }
                T result = request.run(node.endpoint);
                succeeded = true;
                return result;
            } catch (Exception error) {
                WorkshopDownload.check(stopped);
                if (error instanceof InterruptedException || error instanceof IllegalArgumentException) {
                    throw error;
                }
                failure = error;
                last = error;
            } finally {
                if (release(node, failure, succeeded)) {
                    rejected.add(node);
                }
            }
            previous = node;
        }
        throw new UnavailableException(
                tr("Steam 下载节点暂时不可用，请稍后继续", "Steam CDN nodes are temporarily unavailable, please try again later"),
                last);
    }

    private synchronized Node acquire(Set<Node> tried, Set<Node> rejected, BooleanSupplier stopped) throws Exception {
        long deadline = System.nanoTime() + MAX_COOLDOWN_WAIT;
        while (true) {
            WorkshopDownload.check(stopped);
            long now = System.nanoTime();
            long remaining = deadline - now;
            Node best = null;
            Node fallback = null;
            long wait = Long.MAX_VALUE;
            for (Node node : nodes) {
                if (rejected.contains(node)) {
                    continue;
                }
                long cooling = node.cooldownUntil - now;
                if (cooling > 0) {
                    wait = Math.min(wait, cooling);
                } else if (tried.contains(node)) {
                    if (fallback == null || node.inFlight < fallback.inFlight) {
                        fallback = node;
                    }
                } else if (best == null || node.inFlight < best.inFlight) {
                    best = node;
                }
            }
            if (best == null) {
                best = fallback;
            }
            if (best != null) {
                best.inFlight++;
                return best;
            }
            if (wait > remaining) {
                return null;
            }
            wait(Math.min(100L, TimeUnit.NANOSECONDS.toMillis(wait) + 1));
        }
    }

    private synchronized boolean release(Node node, Exception failure, boolean succeeded) {
        node.inFlight--;
        long now = System.nanoTime();
        if (succeeded) {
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
        Throwable cause = failure;
        while (cause.getCause() != null
                && (cause instanceof ExecutionException || cause instanceof CompletionException)) {
            cause = cause.getCause();
        }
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
