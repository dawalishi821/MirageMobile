package cn.mirage.scene;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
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

import okhttp3.Dns;

/**
 * Hostname, IPv4/IPv6 transition/reserved address, pre-connect DNS, and SocketFactory SSRF guard
 * for external HTTPS subresources fetched on behalf of WebView wallpapers.
 */
final class WebWallpaperSsrfGuard {
    private static final long DNS_TIMEOUT_MS = 3000L;
    private static final int  DNS_MAX_THREADS = 8;
    private static final ExecutorService DNS_EXECUTOR = createDnsExecutor();

    private static ExecutorService createDnsExecutor() {
        final AtomicInteger seq = new AtomicInteger(1);
        final ThreadPoolExecutor pool = new ThreadPoolExecutor(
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
        return pool;
    }

    private WebWallpaperSsrfGuard() {}

    static final Dns GUARDED_DNS = hostname -> {
        if (isBlockedExternalHost(hostname)) {
            throw new SecurityException("Blocked SSRF target host");
        }
        final Future<InetAddress[]> future;
        try {
            future = DNS_EXECUTOR.submit(() -> InetAddress.getAllByName(hostname));
        } catch (RejectedExecutionException e) {
            throw new UnknownHostException("DNS lookup pool exhausted for " + hostname);
        }
        final InetAddress[] addrs;
        try {
            addrs = future.get(DNS_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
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
        if ("localhost".equals(h)
                || h.endsWith(".localhost")
                || h.endsWith(".local")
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
        final Long parsedIpv4 = parseLenientIpv4(h);
        if (parsedIpv4 != null) {
            final long ip = parsedIpv4;
            if (ip < 0L || ip > 0xffff_ffffL) {
                return true;
            }
            final int a = (int) ((ip >>> 24) & 0xffL);
            final int b = (int) ((ip >>> 16) & 0xffL);
            final int c = (int) ((ip >>> 8) & 0xffL);
            return a == 0
                    || a == 10
                    || a == 127
                    || (a == 169 && b == 254)
                    || (a == 172 && b >= 16 && b <= 31)
                    || (a == 192 && b == 168)
                    || (a == 100 && b >= 64 && b <= 127)
                    || (a == 192 && b == 0 && c == 0)
                    || (a == 198 && (b == 18 || b == 19))
                    || a >= 224;
        }
        return false;
    }

    static boolean isPrivateOrReservedAddress(InetAddress addr) {
        if (addr == null) {
            return true;
        }
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        final byte[] raw = addr.getAddress();
        if (raw == null) {
            return true;
        }
        if (addr instanceof Inet4Address || raw.length == 4) {
            return isReservedIpv4Bytes(raw, 0);
        }
        if (addr instanceof Inet6Address && raw.length == 16) {
            final int b0 = raw[0] & 0xff;
            final int b1 = raw[1] & 0xff;
            final int b2 = raw[2] & 0xff;
            final int b3 = raw[3] & 0xff;
            if ((b0 & 0xfe) == 0xfc) {
                return true;
            }
            if (b0 == 0x01 && b1 == 0x00 && b2 == 0x00 && b3 == 0x00
                    && raw[4] == 0 && raw[5] == 0 && raw[6] == 0 && raw[7] == 0) {
                return true;
            }
            if (b0 == 0x20 && b1 == 0x01) {
                if (b2 == 0x00 && (b3 == 0x00 || b3 == 0x02 || (b3 >= 0x10 && b3 <= 0x2f))) {
                    return true;
                }
                if (b2 == 0x0d && b3 == 0xb8) {
                    return true;
                }
            }
            if (b0 == 0x20 && b1 == 0x02) {
                return true;
            }
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xff && b3 == 0x9b
                    && raw[4] == 0x00 && raw[5] == 0x01) {
                return true;
            }
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xff && b3 == 0x9b
                    && raw[4] == 0 && raw[5] == 0 && raw[6] == 0 && raw[7] == 0
                    && raw[8] == 0 && raw[9] == 0 && raw[10] == 0 && raw[11] == 0) {
                return isReservedIpv4Bytes(raw, 12);
            }
            boolean zeros8 = true;
            for (int i = 0; i < 8; i++) {
                if (raw[i] != 0) {
                    zeros8 = false;
                    break;
                }
            }
            if (zeros8) {
                final boolean ipv4MappedOrCompat = raw[8] == 0 && raw[9] == 0
                        && ((raw[10] == (byte) 0xff && raw[11] == (byte) 0xff)
                            || (raw[10] == 0 && raw[11] == 0));
                final boolean ipv4Translated = raw[8] == (byte) 0xff && raw[9] == (byte) 0xff
                        && raw[10] == 0 && raw[11] == 0;
                if (ipv4MappedOrCompat || ipv4Translated) {
                    return isReservedIpv4Bytes(raw, 12);
                }
            }
        }
        return false;
    }

    static boolean isVpnFakeIpAddress(InetAddress addr) {
        if (!(addr instanceof Inet4Address)) {
            return false;
        }
        final byte[] raw = addr.getAddress();
        if (raw == null || raw.length != 4) {
            return false;
        }
        final int a = raw[0] & 0xff;
        final int b = raw[1] & 0xff;
        return a == 198 && (b == 18 || b == 19);
    }

    static boolean isAllowedResolvedAddress(InetAddress addr) {
        return addr != null && (!isPrivateOrReservedAddress(addr) || isVpnFakeIpAddress(addr));
    }

    private static Long parseLenientIpv4(String host) {
        final String[] parts = host.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) {
            return null;
        }
        final long[] nums = new long[parts.length];
        boolean hasMalformedNumeric = false;
        for (int i = 0; i < parts.length; i++) {
            final String p = parts[i];
            if (p.isEmpty()) {
                return null;
            }
            final Long v = parseIpv4Part(p);
            if (v == null) {
                return null;
            }
            if (v < 0L) {
                hasMalformedNumeric = true;
            } else {
                nums[i] = v;
            }
        }
        if (hasMalformedNumeric) {
            return -1L;
        }
        if (parts.length == 1) {
            return nums[0] <= 0xffff_ffffL ? nums[0] : -1L;
        }
        if (parts.length == 2) {
            if (nums[0] > 0xffL || nums[1] > 0xff_ffffL) return -1L;
            return (nums[0] << 24) | nums[1];
        }
        if (parts.length == 3) {
            if (nums[0] > 0xffL || nums[1] > 0xffL || nums[2] > 0xffffL) return -1L;
            return (nums[0] << 24) | (nums[1] << 16) | nums[2];
        }
        if (nums[0] > 0xffL || nums[1] > 0xffL || nums[2] > 0xffL || nums[3] > 0xffL) return -1L;
        return (nums[0] << 24) | (nums[1] << 16) | (nums[2] << 8) | nums[3];
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isAsciiHexDigit(char c) {
        return (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F');
    }

    private static Long parseIpv4Part(String part) {
        final int radix;
        final String digits;
        if (part.startsWith("0x") || part.startsWith("0X")) {
            digits = part.substring(2);
            if (digits.isEmpty()) return -1L;
            for (int i = 0; i < digits.length(); i++) {
                if (!isAsciiHexDigit(digits.charAt(i))) return null;
            }
            radix = 16;
        } else if (part.length() > 1 && part.startsWith("0")) {
            for (int i = 0; i < part.length(); i++) {
                if (!isAsciiDigit(part.charAt(i))) return null;
            }
            radix = 8;
            digits = part.substring(1);
        } else {
            for (int i = 0; i < part.length(); i++) {
                if (!isAsciiDigit(part.charAt(i))) return null;
            }
            radix = 10;
            digits = part;
        }
        try {
            return Long.parseLong(digits, radix);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static boolean isReservedIpv4Bytes(byte[] raw, int offset) {
        final int a = raw[offset] & 0xff;
        final int b = raw[offset + 1] & 0xff;
        final int c = raw[offset + 2] & 0xff;
        return a == 0
                || a == 10
                || a == 127
                || (a == 169 && b == 254)
                || (a == 172 && b >= 16 && b <= 31)
                || (a == 192 && b == 168)
                || (a == 100 && b >= 64 && b <= 127)
                || (a == 192 && b == 0 && c == 0)
                || (a == 198 && (b == 18 || b == 19))
                || a >= 224;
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
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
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
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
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
