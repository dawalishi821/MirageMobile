package cn.mirage.steam;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

/** Compatible with the original MD1/P-256 activation format. No issuing key is shipped. */
public final class DirectActivation {
    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();
    private static final String PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEYPOiIYlPO8sceEB4AU7E2OBN4swT"
            + "w+gXXDGmlnop8WIqYJrLs/GmubNQYGm9CohYBk/iJ2+wm0kEKetlWukbZQ==";
    private static final String TOKEN_VERSION_PREFIX = "MD1";
    private static final int MAX_CODE_LENGTH = 2048;
    private static final int PAYLOAD_BYTES = 65;
    private static final byte PAYLOAD_FORMAT_VERSION = 1;
    private static final int DEVICE_HASH_OFFSET = 1;
    private static final int DEVICE_HASH_END = 33;
    private static final int ISSUED_AT_OFFSET = 33;
    private static final int EXPIRY_AT_OFFSET = 41;
    private static final int SIGNATURE_BYTES = 64;
    private static final long MAX_FUTURE_ISSUED_SKEW_SEC = 300L;

    private DirectActivation() {}

    public static final class Failure extends IOException {
        public Failure(String code) {
            super(code);
        }
    }

    private static final class VerificationKey {
        private static final PublicKey VALUE = load();

        private static PublicKey load() {
            try {
                return KeyFactory.getInstance("EC").generatePublic(
                        new X509EncodedKeySpec(Base64.getDecoder().decode(PUBLIC_KEY)));
            } catch (GeneralSecurityException error) {
                return null;
            }
        }
    }

    public static String deviceCode(String androidId) throws Failure {
        if (androidId == null || androidId.trim().isEmpty()) {
            throw new Failure("DEVICE_UNAVAILABLE");
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(
                    ("cn.mirage.directworkshopcall:" + androidId).getBytes(StandardCharsets.UTF_8));
            return formatHexUpper(hash);
        } catch (GeneralSecurityException error) {
            throw new Failure("DEVICE_UNAVAILABLE");
        }
    }

    public static long verify(String code, String device, long now) throws Failure {
        PublicKey key = VerificationKey.VALUE;
        if (key == null) {
            throw new Failure("ACTIVATION_INVALID");
        }
        try {
            if (code == null || code.length() > MAX_CODE_LENGTH) {
                throw new Failure("ACTIVATION_INVALID");
            }
            String[] parts = code.trim().split("\\.", -1);
            if (parts.length != 3 || !TOKEN_VERSION_PREFIX.equals(parts[0])) {
                throw new Failure("ACTIVATION_INVALID");
            }
            byte[] payload = decode(parts[1]);
            byte[] signature = decode(parts[2]);
            if (payload.length != PAYLOAD_BYTES
                    || payload[0] != PAYLOAD_FORMAT_VERSION
                    || signature.length != SIGNATURE_BYTES) {
                throw new Failure("ACTIVATION_INVALID");
            }
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            verifier.update(payload);
            if (!verifier.verify(derSignature(signature))) {
                throw new Failure("ACTIVATION_INVALID");
            }
            if (device == null || !device.matches("[a-fA-F0-9]{64}")) {
                throw new Failure("ACTIVATION_DEVICE_MISMATCH");
            }
            byte[] deviceBytes = parseHexBytes(device);
            if (!MessageDigest.isEqual(Arrays.copyOfRange(payload, DEVICE_HASH_OFFSET, DEVICE_HASH_END), deviceBytes)) {
                throw new Failure("ACTIVATION_DEVICE_MISMATCH");
            }
            long issued = ByteBuffer.wrap(payload, ISSUED_AT_OFFSET, Long.BYTES).getLong();
            long expiry = ByteBuffer.wrap(payload, EXPIRY_AT_OFFSET, Long.BYTES).getLong();
            if (issued < 0 || expiry < 0 || (issued > now && issued - now > MAX_FUTURE_ISSUED_SKEW_SEC)) {
                throw new Failure("ACTIVATION_INVALID");
            }
            if (expiry != 0 && expiry <= now) {
                throw new Failure("ACTIVATION_EXPIRED");
            }
            return expiry;
        } catch (Failure failure) {
            throw failure;
        } catch (Exception error) {
            throw new Failure("ACTIVATION_INVALID");
        }
    }

    static String formatHexUpper(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            chars[i * 2] = HEX_UPPER[v >>> 4];
            chars[i * 2 + 1] = HEX_UPPER[v & 0x0f];
        }
        return new String(chars);
    }

    static byte[] parseHexBytes(String hex) {
        int len = hex.length();
        if ((len & 1) != 0) {
            throw new IllegalArgumentException("Odd-length hex string");
        }
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex digit");
            }
            out[i / 2] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static byte[] decode(String part) {
        return Base64.getDecoder().decode(part.replace('-', '+').replace('_', '/'));
    }

    // .NET uses fixed-width IEEE P1363 r||s; Android ECDSA expects ASN.1 DER.
    private static byte[] derSignature(byte[] raw) {
        byte[] r = new BigInteger(1, Arrays.copyOfRange(raw, 0, 32)).toByteArray();
        byte[] s = new BigInteger(1, Arrays.copyOfRange(raw, 32, 64)).toByteArray();
        return ByteBuffer.allocate(6 + r.length + s.length)
                .put((byte) 0x30)
                .put((byte) (4 + r.length + s.length))
                .put((byte) 2)
                .put((byte) r.length)
                .put(r)
                .put((byte) 2)
                .put((byte) s.length)
                .put(s)
                .array();
    }
}
