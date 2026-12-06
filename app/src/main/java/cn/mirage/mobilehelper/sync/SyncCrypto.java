package cn.mirage.mobilehelper.sync;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EllipticCurve;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Cryptographic primitives for Mirage Sync Protocol v2:
 * P-256 ECDH + ECDSA-SHA256 (DER), HKDF-SHA256, PBKDF2-HMAC-SHA256 pairing proofs,
 * and AES-256-GCM directional framing.
 */
public final class SyncCrypto {
    private static final String CURVE_NAME = "secp256r1";
    private static final int P256_COORD_BYTES = 32;
    private static final int X963_LENGTH = 65;
    private static final int GCM_NONCE_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int PAIRING_PBKDF2_ITERATIONS = 100_000;
    private static final long MAX_SEQUENCE_NUMBER = 1L << 62;
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ECParameterSpec P256_SPEC = initP256Spec();

    private SyncCrypto() {}

    public record SessionKeys(
            byte[] c2sKey,
            byte[] s2cKey,
            byte[] authBinding,
            String safetyCode) {}

    private static ECParameterSpec initP256Spec() {
        try {
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec(CURVE_NAME));
            return params.getParameterSpec(ECParameterSpec.class);
        } catch (GeneralSecurityException fatal) {
            throw new IllegalStateException("P-256 EC parameters unavailable", fatal);
        }
    }

    public static KeyPair generateP256KeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(CURVE_NAME), RANDOM);
        return generator.generateKeyPair();
    }

    public static KeyPair keyPairFromPkcs8AndX509(byte[] pkcs8Private, byte[] x509Public)
            throws GeneralSecurityException {
        KeyFactory kf = KeyFactory.getInstance("EC");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8Private));
        PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(x509Public));
        return new KeyPair(pub, priv);
    }

    public static byte[] encodeX963(PublicKey publicKey) throws GeneralSecurityException {
        if (!(publicKey instanceof ECPublicKey ecKey)) {
            throw new GeneralSecurityException("Expected EC public key");
        }
        ECPoint w = ecKey.getW();
        byte[] x = toFixedUnsigned(w.getAffineX(), P256_COORD_BYTES);
        byte[] y = toFixedUnsigned(w.getAffineY(), P256_COORD_BYTES);
        byte[] out = new byte[X963_LENGTH];
        out[0] = 0x04;
        System.arraycopy(x, 0, out, 1, P256_COORD_BYTES);
        System.arraycopy(y, 0, out, 1 + P256_COORD_BYTES, P256_COORD_BYTES);
        return out;
    }

    public static ECPublicKey decodeX963(byte[] encoded) throws GeneralSecurityException {
        if (encoded == null || encoded.length != X963_LENGTH || encoded[0] != 0x04) {
            throw new GeneralSecurityException("Invalid uncompressed X9.63 P-256 public key");
        }
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(encoded, 1, 1 + P256_COORD_BYTES));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(encoded, 1 + P256_COORD_BYTES, X963_LENGTH));
        EllipticCurve curve = P256_SPEC.getCurve();
        BigInteger p = ((ECFieldFp) curve.getField()).getP();
        if (x.signum() < 0 || x.compareTo(p) >= 0 || y.signum() < 0 || y.compareTo(p) >= 0) {
            throw new GeneralSecurityException("EC point coordinate out of field range");
        }
        BigInteger lhs = y.modPow(BigInteger.valueOf(2L), p);
        BigInteger rhs = x.pow(3)
                .add(curve.getA().multiply(x))
                .add(curve.getB())
                .mod(p);
        if (!lhs.equals(rhs)) {
            throw new GeneralSecurityException("EC point does not lie on P-256");
        }
        KeyFactory kf = KeyFactory.getInstance("EC");
        return (ECPublicKey) kf.generatePublic(new ECPublicKeySpec(new ECPoint(x, y), P256_SPEC));
    }

    public static String fingerprintHex(byte[] publicKeyX963) {
        return hexEncode(sha256(publicKeyX963));
    }

    public static String fingerprintHex(PublicKey publicKey) throws GeneralSecurityException {
        return fingerprintHex(encodeX963(publicKey));
    }

    public static byte[] ecdh(PrivateKey localPrivate, PublicKey remotePublic)
            throws GeneralSecurityException {
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(localPrivate);
        agreement.doPhase(remotePublic, true);
        return agreement.generateSecret();
    }

    public static byte[] signDer(PrivateKey privateKey, byte[] data) throws GeneralSecurityException {
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(privateKey, RANDOM);
        sig.update(data);
        return sig.sign();
    }

    public static boolean verifyDer(PublicKey publicKey, byte[] data, byte[] derSignature)
            throws GeneralSecurityException {
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initVerify(publicKey);
        sig.update(data);
        return sig.verify(derSignature);
    }

    public static byte[] sha256(byte[]... chunks) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] chunk : chunks) {
                if (chunk != null && chunk.length > 0) {
                    md.update(chunk);
                }
            }
            return md.digest();
        } catch (GeneralSecurityException fatal) {
            throw new IllegalStateException(fatal);
        }
    }

    public static byte[] hmacSha256(byte[] key, byte[]... chunks) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] chunk : chunks) {
            if (chunk != null && chunk.length > 0) {
                mac.update(chunk);
            }
        }
        return mac.doFinal();
    }

    public static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int outLength)
            throws GeneralSecurityException {
        if (outLength <= 0 || outLength > 255 * 32) {
            throw new IllegalArgumentException("Invalid HKDF output length: " + outLength);
        }
        byte[] effectiveSalt = (salt == null || salt.length == 0) ? new byte[32] : salt;
        byte[] prk = hmacSha256(effectiveSalt, ikm);
        byte[] okm = new byte[outLength];
        byte[] t = new byte[0];
        int offset = 0;
        int counter = 1;
        while (offset < outLength) {
            t = hmacSha256(prk, t, info, new byte[]{(byte) counter});
            int copy = Math.min(t.length, outLength - offset);
            System.arraycopy(t, 0, okm, offset, copy);
            offset += copy;
            counter++;
        }
        return okm;
    }

    public static SessionKeys deriveSessionKeys(
            byte[] sharedSecret,
            byte[] clientNonce,
            byte[] serverNonce,
            byte[] rawClientHello,
            byte[] rawServerHello) throws GeneralSecurityException {
        return deriveSessionKeys(sharedSecret, clientNonce, serverNonce, rawClientHello, rawServerHello, null);
    }

    public static SessionKeys deriveSessionKeys(
            byte[] sharedSecret,
            byte[] clientNonce,
            byte[] serverNonce,
            byte[] rawClientHello,
            byte[] rawServerHello,
            byte[] extraTranscript) throws GeneralSecurityException {
        byte[] salt = sha256(
                "MirageSync-v1-salt".getBytes(StandardCharsets.US_ASCII),
                clientNonce,
                serverNonce);
        byte[] helloTranscript = sha256(
                "MirageSync-v1-hello".getBytes(StandardCharsets.US_ASCII),
                rawClientHello,
                rawServerHello,
                extraTranscript);
        byte[] c2sKey = hkdfSha256(
                sharedSecret,
                salt,
                concat("mirage-sync-v1-c2s".getBytes(StandardCharsets.US_ASCII), helloTranscript),
                32);
        byte[] s2cKey = hkdfSha256(
                sharedSecret,
                salt,
                concat("mirage-sync-v1-s2c".getBytes(StandardCharsets.US_ASCII), helloTranscript),
                32);
        byte[] authBinding = hkdfSha256(
                sharedSecret,
                salt,
                concat("mirage-sync-v1-auth".getBytes(StandardCharsets.US_ASCII), helloTranscript),
                32);
        byte[] sasDigest = sha256("MirageSync-v1-sas".getBytes(StandardCharsets.US_ASCII), authBinding);
        long value = ByteBuffer.wrap(sasDigest, 0, 4).getInt() & 0xFFFF_FFFFL;
        String safetyCode = String.format(Locale.ROOT, "%06d", value % 1_000_000L);
        return new SessionKeys(c2sKey, s2cKey, authBinding, safetyCode);
    }

    public static byte[] clientIdentityMessage(byte[] authBinding, String deviceId) {
        return concat("MirageSync-v1-client-id".getBytes(StandardCharsets.US_ASCII),
                authBinding, deviceId.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] serverIdentityMessage(byte[] authBinding, String deviceId) {
        return concat("MirageSync-v1-server-id".getBytes(StandardCharsets.US_ASCII),
                authBinding, deviceId.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] derivePairingKey(String secret, byte[] authBinding)
            throws GeneralSecurityException {
        if (secret == null || secret.isEmpty()) {
            throw new GeneralSecurityException("Pairing secret cannot be empty");
        }
        SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        PBEKeySpec spec = new PBEKeySpec(
                secret.toCharArray(), authBinding, PAIRING_PBKDF2_ITERATIONS, 256);
        try {
            return factory.generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    public static byte[] computeClientPairingProof(
            byte[] pairingKey, byte[] authBinding, String clientFingerprintHex)
            throws GeneralSecurityException {
        return hmacSha256(pairingKey,
                "MirageSync-v1-pair-client".getBytes(StandardCharsets.US_ASCII),
                authBinding,
                clientFingerprintHex.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }

    public static byte[] computeServerPairingProof(
            byte[] pairingKey, byte[] authBinding, String serverFingerprintHex)
            throws GeneralSecurityException {
        return hmacSha256(pairingKey,
                "MirageSync-v1-pair-server".getBytes(StandardCharsets.US_ASCII),
                authBinding,
                serverFingerprintHex.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }

    public static String manifestFingerprint(SyncProtocol.TransferOffer offer) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            updateLenString(md, "MirageSync-v1-manifest-fp");
            updateLenString(md, offer.sourceKind());
            updateLenString(md, offer.wallpaperId());
            updateLenString(md, offer.type());
            updateLenString(md, offer.title());
            updateLenString(md, offer.contentRating());
            updateLenString(md, offer.description());
            md.update((byte) (offer.baked() ? 1 : 0));
            updateLenString(md, offer.dependencyId());
            updateBe64(md, offer.totalBytes());
            updateBe64(md, offer.files().size());
            for (SyncProtocol.FileEntry entry : offer.files()) {
                updateBe64(md, entry.index());
                updateLenString(md, entry.path());
                updateBe64(md, entry.size());
                updateLenString(md, entry.sha256() == null ? "" : entry.sha256().toLowerCase(Locale.ROOT));
            }
            return hexEncode(md.digest());
        } catch (GeneralSecurityException fatal) {
            throw new IllegalStateException(fatal);
        }
    }

    private static void updateLenString(MessageDigest md, String value) {
        byte[] utf8 = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        updateBe64(md, utf8.length);
        if (utf8.length > 0) {
            md.update(utf8);
        }
    }

    private static void updateBe64(MessageDigest md, long value) {
        ByteBuffer bb = ByteBuffer.allocate(8);
        bb.putLong(value);
        md.update(bb.array());
    }

    public static boolean constantTimeEquals(byte[] a, byte[] b) {
        return a != null && b != null && MessageDigest.isEqual(a, b);
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    public static String randomPin6() {
        return String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
    }

    public static String randomQrToken() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(18));
    }

    public static String hexEncode(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    public static boolean isHexSha256(String hex) {
        if (hex == null || hex.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = hex.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    public static byte[] concat(byte[]... chunks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] chunk : chunks) {
            if (chunk != null && chunk.length > 0) {
                out.write(chunk, 0, chunk.length);
            }
        }
        return out.toByteArray();
    }

    private static byte[] toFixedUnsigned(BigInteger value, int length)
            throws GeneralSecurityException {
        if (value.signum() < 0) {
            throw new GeneralSecurityException("Negative EC coordinate");
        }
        byte[] raw = value.toByteArray();
        int srcPos = (raw.length > 1 && raw[0] == 0) ? 1 : 0;
        int srcLen = raw.length - srcPos;
        if (srcLen > length) {
            throw new GeneralSecurityException("EC coordinate exceeds field size");
        }
        byte[] fixed = new byte[length];
        System.arraycopy(raw, srcPos, fixed, length - srcLen, srcLen);
        return fixed;
    }

    /** Stateful AES-256-GCM AEAD directional state with strict monotonic sequence nonces. */
    public static final class DirectionalCipher {
        private final SecretKeySpec sendKey;
        private final SecretKeySpec recvKey;
        private long sendSeq;
        private long recvSeq;

        public DirectionalCipher(byte[] sendKeyBytes, byte[] recvKeyBytes) {
            if (sendKeyBytes.length != 32 || recvKeyBytes.length != 32) {
                throw new IllegalArgumentException("AES-256 key must be 32 bytes");
            }
            this.sendKey = new SecretKeySpec(sendKeyBytes, "AES");
            this.recvKey = new SecretKeySpec(recvKeyBytes, "AES");
        }

        public byte[] encrypt(byte[] headerAad8, byte[] plaintext) throws GeneralSecurityException {
            if (sendSeq >= MAX_SEQUENCE_NUMBER) {
                throw new GeneralSecurityException("Send sequence limit reached; re-handshake required");
            }
            byte[] nonce = buildNonce(sendSeq);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, sendKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(headerAad8);
            byte[] out = cipher.doFinal(plaintext);
            sendSeq++;
            return out;
        }

        public byte[] decrypt(byte[] headerAad8, byte[] ciphertextWithTag)
                throws GeneralSecurityException {
            if (recvSeq >= MAX_SEQUENCE_NUMBER) {
                throw new GeneralSecurityException("Receive sequence limit reached; re-handshake required");
            }
            byte[] nonce = buildNonce(recvSeq);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, recvKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(headerAad8);
            byte[] out = cipher.doFinal(ciphertextWithTag);
            recvSeq++;
            return out;
        }

        private static byte[] buildNonce(long seq) {
            byte[] nonce = new byte[GCM_NONCE_BYTES];
            nonce[4] = (byte) (seq >>> 56);
            nonce[5] = (byte) (seq >>> 48);
            nonce[6] = (byte) (seq >>> 40);
            nonce[7] = (byte) (seq >>> 32);
            nonce[8] = (byte) (seq >>> 24);
            nonce[9] = (byte) (seq >>> 16);
            nonce[10] = (byte) (seq >>> 8);
            nonce[11] = (byte) seq;
            return nonce;
        }
    }
}
