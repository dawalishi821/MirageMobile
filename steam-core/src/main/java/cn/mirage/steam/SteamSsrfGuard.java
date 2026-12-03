package cn.mirage.steam;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Request;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Locale;

/**
 * Application-level HTTPS & target-host SSRF guard for Steam CM/API/CDN clients plus RFC address
 * classification helpers. Enforces target hostname validation in {@link #HOST_GUARD_INTERCEPTOR}
 * rather than hijacking {@link okhttp3.Dns} or {@link javax.net.SocketFactory}, so Fake-IP VPN
 * DNS resolvers ({@code 198.18.0.0/15}), transparent routers, and local/LAN HTTP or SOCKS proxies
 * remain usable while literal private/reserved target hosts are rejected upfront.
 */
final class SteamSsrfGuard {
    private SteamSsrfGuard() {}

    static final Interceptor HOST_GUARD_INTERCEPTOR = chain -> {
        final Request request = chain.request();
        final HttpUrl url = request.url();
        if (!url.isHttps()) {
            throw new IOException("Blocked non-HTTPS target scheme: " + url.scheme());
        }
        if (isDisallowedHost(url.host())) {
            throw new IOException("Blocked disallowed target host");
        }
        return chain.proceed(request);
    };

    static boolean isDisallowedHost(String host) {
        if (host == null) {
            return true;
        }
        String lower = host.trim().toLowerCase(Locale.ROOT);
        while (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        if (lower.isEmpty()) {
            return true;
        }
        if ("localhost".equals(lower)
                || lower.endsWith(".localhost")
                || lower.endsWith(".local")
                || lower.endsWith(".internal")
                || lower.endsWith(".home.arpa")) {
            return true;
        }
        // Reject raw IPv6 literals or bracketed addresses.
        if (lower.indexOf(':') >= 0 || lower.indexOf('[') >= 0 || lower.indexOf(']') >= 0) {
            return true;
        }
        // Reject obfuscated/shorthand/octal/hex numeric IPv4 literals (e.g. 2130706433, 127.1, 0x7f.0.0.1, 0177.0.0.1).
        if (isNumericLikeHost(lower)) {
            int[] octets = parseStrictIpv4(lower);
            if (octets == null) {
                return true;
            }
            return isDisallowedIpv4(octets[0], octets[1], octets[2]);
        }
        return false;
    }

    private static boolean isNumericLikeHost(String lower) {
        String[] labels = lower.split("\\.", -1);
        if (labels.length == 0 || labels.length > 4) {
            return false;
        }
        for (String label : labels) {
            if (label.isEmpty()) {
                return true;
            }
            boolean hex = label.startsWith("0x") && label.length() > 2 && label.substring(2).matches("[0-9a-f]+");
            boolean dec = label.matches("[0-9]+");
            if (!hex && !dec) {
                return false;
            }
        }
        return true;
    }

    private static int[] parseStrictIpv4(String lower) {
        String[] parts = lower.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || !part.matches("[0-9]+")) {
                return null;
            }
            // Reject octal ambiguity.
            if (part.length() > 1 && part.charAt(0) == '0') {
                return null;
            }
            int value = Integer.parseInt(part);
            if (value < 0 || value > 255) {
                return null;
            }
            out[i] = value;
        }
        return out;
    }

    private static boolean isDisallowedIpv4(int a, int b, int c) {
        if (a == 0 || a == 10 || a == 127) {
            return true; // Unspecified, RFC 1918, Loopback
        }
        if (a == 100 && b >= 64 && b <= 127) {
            return true; // CGNAT 100.64.0.0/10
        }
        if (a == 169 && b == 254) {
            return true; // Link-local 169.254.0.0/16
        }
        if (a == 172 && b >= 16 && b <= 31) {
            return true; // RFC 1918 172.16.0.0/12
        }
        if (a == 192 && b == 0 && (c == 0 || c == 2)) {
            return true; // IETF protocol / TEST-NET-1
        }
        if (a == 192 && b == 168) {
            return true; // RFC 1918 192.168.0.0/16
        }
        if (a == 198 && (b == 18 || b == 19)) {
            return true; // Benchmarking 198.18.0.0/15
        }
        if (a == 198 && b == 51 && c == 100) {
            return true; // TEST-NET-2
        }
        if (a == 203 && b == 0 && c == 113) {
            return true; // TEST-NET-3
        }
        return a >= 224; // Multicast, reserved, broadcast
    }

    /** Strict RFC private/reserved address classifier for direct IP inspection tests/callers. */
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

    private static boolean isReservedIpv4Bytes(byte[] raw, int offset) {
        return isDisallowedIpv4(
                raw[offset] & 0xff,
                raw[offset + 1] & 0xff,
                raw[offset + 2] & 0xff);
    }
}
