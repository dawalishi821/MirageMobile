package cn.mirage.scene;

import cn.mirage.common.MirageSsrfGuard;

import okhttp3.Dns;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.SocketFactory;

/**
 * Hostname, IPv4/IPv6 transition/reserved address, pre-connect DNS, and SocketFactory SSRF guard
 * for external HTTPS subresources fetched on behalf of WebView wallpapers.
 */
final class WebWallpaperSsrfGuard {
    private static final long DNS_TIMEOUT_MS = 3000L;
    private static final long DNS_FAILURE_CACHE_MS = 10_000L;
    private static final int DNS_MAX_THREADS = 8;
    private static final int DNS_MAX_PER_HOST = 2;
    private static final ExecutorService DNS_EXECUTOR = createDnsExecutor();
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> DNS_FAILURE_UNTIL_MS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, AtomicInteger> DNS_HOST_IN_FLIGHT =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static ExecutorService createDnsExecutor() {
        final AtomicInteger seq = new AtomicInteger(1);
        return new ThreadPoolExecutor(
                0,
                DNS_MAX_THREADS,
                60L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    final Thread t = new Thread(r, "MirageWebDns-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                });
    }

    private WebWallpaperSsrfGuard() {}

    static final Dns GUARDED_DNS = hostname -> {
        if (isBlockedExternalHost(hostname)) {
            throw new SecurityException("Blocked SSRF target host");
        }
        final String hostKey = hostname.trim().toLowerCase(Locale.ROOT);
        final long nowMs = System.currentTimeMillis();
        final Long failUntil = DNS_FAILURE_UNTIL_MS.get(hostKey);
        if (failUntil != null && failUntil > nowMs) {
            throw new UnknownHostException("DNS lookup recently timed out for " + hostname);
        }
        final AtomicInteger inFlight =
                DNS_HOST_IN_FLIGHT.computeIfAbsent(hostKey, k -> new AtomicInteger(0));
        if (inFlight.incrementAndGet() > DNS_MAX_PER_HOST) {
            inFlight.decrementAndGet();
            throw new UnknownHostException("Too many concurrent DNS lookups for " + hostname);
        }
        final Future<InetAddress[]> future;
        try {
            future = DNS_EXECUTOR.submit(() -> {
                try {
                    return InetAddress.getAllByName(hostname);
                } finally {
                    if (inFlight.decrementAndGet() <= 0) {
                        DNS_HOST_IN_FLIGHT.remove(hostKey, inFlight);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            if (inFlight.decrementAndGet() <= 0) {
                DNS_HOST_IN_FLIGHT.remove(hostKey, inFlight);
            }
            throw new UnknownHostException("DNS lookup pool exhausted for " + hostname);
        }
        final InetAddress[] addrs;
        try {
            addrs = future.get(DNS_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            DNS_FAILURE_UNTIL_MS.remove(hostKey);
        } catch (TimeoutException e) {
            DNS_FAILURE_UNTIL_MS.put(hostKey, System.currentTimeMillis() + DNS_FAILURE_CACHE_MS);
            if (DNS_FAILURE_UNTIL_MS.size() > 256) {
                final long cutoff = System.currentTimeMillis();
                DNS_FAILURE_UNTIL_MS.entrySet().removeIf(entry -> entry.getValue() <= cutoff);
            }
            future.cancel(true);
            throw new UnknownHostException("DNS lookup timed out for " + hostname);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new UnknownHostException("DNS lookup interrupted for " + hostname);
        } catch (ExecutionException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof UnknownHostException) {
                throw (UnknownHostException) cause;
            }
            final UnknownHostException wrapped = new UnknownHostException(hostname);
            if (cause != null) {
                wrapped.initCause(cause);
            }
            throw wrapped;
        }
        if (addrs == null || addrs.length == 0) {
            throw new UnknownHostException(hostname);
        }
        final List<InetAddress> safe = new ArrayList<>(addrs.length);
        for (InetAddress addr : addrs) {
            if (!isAllowedResolvedAddress(addr)) {
                throw new SecurityException("Blocked SSRF target address");
            }
            safe.add(addr);
        }
        return safe;
    };

    static SocketFactory socketFactory(int connectTimeoutMs) {
        return new GuardedSocketFactory(connectTimeoutMs);
    }

    static boolean isBlockedExternalHost(String host) {
        if (host == null || host.isEmpty()) {
            return true;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isEmpty()) {
            return true;
        }
        if (MirageSsrfGuard.isDisallowedDomainSuffix(h)
                || h.equals(WebWallpaperServer.VIRTUAL_HOST)
                || h.endsWith(WebWallpaperServer.VIRTUAL_HOST_SUFFIX)
                || "0.0.0.0".equals(h)
                || "::1".equals(h)
                || "::".equals(h)) {
            return true;
        }
        if (h.indexOf(':') >= 0) {
            return true;
        }
        final Long parsedIpv4 = MirageSsrfGuard.parseLenientIpv4(h);
        if (parsedIpv4 != null) {
            final long ip = parsedIpv4;
            if (ip < 0L || ip > 0xffff_ffffL) {
                return true;
            }
            final int a = (int) ((ip >>> 24) & 0xffL);
            final int b = (int) ((ip >>> 16) & 0xffL);
            final int c = (int) ((ip >>> 8) & 0xffL);
            return MirageSsrfGuard.isReservedIpv4Octets(a, b, c);
        }
        return false;
    }

    static boolean isPrivateOrReservedAddress(InetAddress addr) {
        return MirageSsrfGuard.isPrivateOrReservedAddress(addr);
    }

    static boolean isVpnFakeIpAddress(InetAddress addr) {
        return MirageSsrfGuard.isVpnFakeIpAddress(addr);
    }

    static boolean isAllowedResolvedAddress(InetAddress addr) {
        return addr != null && (!isPrivateOrReservedAddress(addr) || isVpnFakeIpAddress(addr));
    }

    private static final class GuardedSocketFactory extends SocketFactory {
        private final int connectTimeoutMs;

        GuardedSocketFactory(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        @Override
        public Socket createSocket() {
            return new GuardedSocket();
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            final List<InetAddress> addrs = GUARDED_DNS.lookup(host);
            return createSocket(addrs.get(0), port);
        }

        @Override
        public Socket createSocket(
                String host, int port, InetAddress localHost, int localPort) throws IOException {
            final List<InetAddress> addrs = GUARDED_DNS.lookup(host);
            return createSocket(addrs.get(0), port, localHost, localPort);
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            if (!isAllowedResolvedAddress(host)) {
                throw new SecurityException("Blocked SSRF target address");
            }
            final Socket s = new GuardedSocket();
            try {
                s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
                return s;
            } catch (IOException | RuntimeException e) {
                closeQuietly(s);
                throw e;
            }
        }

        @Override
        public Socket createSocket(
                InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            if (!isAllowedResolvedAddress(address)) {
                throw new SecurityException("Blocked SSRF target address");
            }
            final Socket s = new GuardedSocket();
            try {
                s.bind(new InetSocketAddress(localAddress, localPort));
                s.connect(new InetSocketAddress(address, port), connectTimeoutMs);
                return s;
            } catch (IOException | RuntimeException e) {
                closeQuietly(s);
                throw e;
            }
        }

        private static void closeQuietly(Socket socket) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Best-effort socket cleanup on failed connect.
            }
        }

        private static final class GuardedSocket extends Socket {
            GuardedSocket() {
                super(Proxy.NO_PROXY);
            }

            @Override
            public void connect(SocketAddress endpoint, int timeout) throws IOException {
                if (!(endpoint instanceof InetSocketAddress)) {
                    throw new SecurityException("Unsupported socket endpoint");
                }
                final InetSocketAddress isa = (InetSocketAddress) endpoint;
                final InetAddress addr = isa.getAddress();
                if (!isAllowedResolvedAddress(addr)) {
                    throw new SecurityException("Blocked SSRF connect target");
                }
                super.connect(endpoint, timeout);
            }
        }
    }
}
