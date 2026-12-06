package cn.mirage.common;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * Shared RFC private/reserved IPv4/IPv6 classification and hostname parsing helpers for SSRF
 * protection across {@code steam-core} and {@code scene-engine}.
 */
public final class MirageSsrfGuard {
    private MirageSsrfGuard() {}

    public static boolean isDisallowedDomainSuffix(String lowerHost) {
        if (lowerHost == null || lowerHost.isEmpty()) {
            return true;
        }
        return "localhost".equals(lowerHost)
                || lowerHost.endsWith(".localhost")
                || lowerHost.endsWith(".local")
                || lowerHost.endsWith(".internal")
                || lowerHost.endsWith(".home.arpa");
    }

    public static boolean isReservedIpv4Octets(int a, int b, int c) {
        return a == 0
                || a == 10
                || a == 127
                || (a == 100 && b >= 64 && b <= 127)
                || (a == 169 && b == 254)
                || (a == 172 && b >= 16 && b <= 31)
                || (a == 192 && b == 0 && (c == 0 || c == 2))
                || (a == 192 && b == 168)
                || (a == 198 && (b == 18 || b == 19))
                || (a == 198 && b == 51 && c == 100)
                || (a == 203 && b == 0 && c == 113)
                || a >= 224;
    }

    public static boolean isReservedIpv4Bytes(byte[] raw, int offset) {
        return isReservedIpv4Octets(
                raw[offset] & 0xff,
                raw[offset + 1] & 0xff,
                raw[offset + 2] & 0xff);
    }

    public static boolean isPrivateOrReservedAddress(InetAddress addr) {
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

    public static boolean isVpnFakeIpAddress(InetAddress addr) {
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

    public static boolean isNumericLikeHost(String lower) {
        final String[] labels = lower.split("\\.", -1);
        if (labels.length == 0 || labels.length > 4) {
            return false;
        }
        for (String label : labels) {
            if (label.isEmpty()) {
                return true;
            }
            final boolean hex = label.startsWith("0x")
                    && label.length() > 2
                    && label.substring(2).matches("[0-9a-f]+");
            final boolean dec = label.matches("[0-9]+");
            if (!hex && !dec) {
                return false;
            }
        }
        return true;
    }

    public static int[] parseStrictIpv4(String lower) {
        final String[] parts = lower.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        final int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            final String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || !part.matches("[0-9]+")) {
                return null;
            }
            // Reject octal ambiguity.
            if (part.length() > 1 && part.charAt(0) == '0') {
                return null;
            }
            final int value = Integer.parseInt(part);
            if (value < 0 || value > 255) {
                return null;
            }
            out[i] = value;
        }
        return out;
    }

    public static Long parseLenientIpv4(String host) {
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
            if (nums[0] > 0xffL || nums[1] > 0xff_ffffL) {
                return -1L;
            }
            return (nums[0] << 24) | nums[1];
        }
        if (parts.length == 3) {
            if (nums[0] > 0xffL || nums[1] > 0xffL || nums[2] > 0xffffL) {
                return -1L;
            }
            return (nums[0] << 24) | (nums[1] << 16) | nums[2];
        }
        if (nums[0] > 0xffL || nums[1] > 0xffL || nums[2] > 0xffL || nums[3] > 0xffL) {
            return -1L;
        }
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
            if (digits.isEmpty()) {
                return -1L;
            }
            for (int i = 0; i < digits.length(); i++) {
                if (!isAsciiHexDigit(digits.charAt(i))) {
                    return null;
                }
            }
            radix = 16;
        } else if (part.length() > 1 && part.startsWith("0")) {
            for (int i = 0; i < part.length(); i++) {
                if (!isAsciiDigit(part.charAt(i))) {
                    return null;
                }
            }
            radix = 8;
            digits = part.substring(1);
        } else {
            for (int i = 0; i < part.length(); i++) {
                if (!isAsciiDigit(part.charAt(i))) {
                    return null;
                }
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
}
