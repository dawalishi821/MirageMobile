package cn.mirage.steam;

import cn.mirage.common.MirageSsrfGuard;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Request;

import java.io.IOException;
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
        if (lower.isEmpty() || MirageSsrfGuard.isDisallowedDomainSuffix(lower)) {
            return true;
        }
        // Reject raw IPv6 literals or bracketed addresses.
        if (lower.indexOf(':') >= 0 || lower.indexOf('[') >= 0 || lower.indexOf(']') >= 0) {
            return true;
        }
        // Reject obfuscated/shorthand/octal/hex numeric IPv4 literals
        // (e.g. 2130706433, 127.1, 0x7f.0.0.1, 0177.0.0.1).
        if (MirageSsrfGuard.isNumericLikeHost(lower)) {
            int[] octets = MirageSsrfGuard.parseStrictIpv4(lower);
            if (octets == null) {
                return true;
            }
            return MirageSsrfGuard.isReservedIpv4Octets(octets[0], octets[1], octets[2]);
        }
        return false;
    }

    /** Strict RFC private/reserved address classifier for direct IP inspection tests/callers. */
    static boolean isPrivateOrReservedAddress(InetAddress addr) {
        return MirageSsrfGuard.isPrivateOrReservedAddress(addr);
    }
}
