package cn.mirage.mobilehelper.sync;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * RFC 9382 {@code SPAKE2-P256-SHA256-HKDF-HMAC} password-authenticated key exchange.
 * Uses constant-time 256-bit Montgomery field arithmetic (8x32-bit limbs in {@code long[8]}),
 * complete projective P-256 addition (Bosma-Lenstra / RCB), and branchless point-at-infinity
 * handling without external or Android-only dependencies.
 */
public final class SyncSpake2 {
    private static final int PBKDF2_ITERATIONS = 100_000;
    private static final byte[] PASSWORD_SALT =
            "MirageSync-v1-spake2-p256-w".getBytes(StandardCharsets.US_ASCII);
    public static final byte[] CLIENT_ROLE_ID =
            "MirageSync-v1-client".getBytes(StandardCharsets.US_ASCII);
    public static final byte[] SERVER_ROLE_ID =
            "MirageSync-v1-server".getBytes(StandardCharsets.US_ASCII);

    private static final SecureRandom RANDOM = new SecureRandom();

    private SyncSpake2() {}

    public record Spake2Keys(
            byte[] ke,
            byte[] ka,
            byte[] kcA,
            byte[] kcB,
            byte[] cA,
            byte[] cB) {}

    public record ServerSharedPointResult(
            byte[] sharedK,
            boolean invalidShare) {}

    public static final class Scalar {
        private final U256 v;

        private Scalar(U256 v) {
            this.v = v;
        }

        public boolean isZero() {
            return v.isZero();
        }

        public byte[] bigEndianData() {
            return v.toBigEndian32();
        }

        public static Scalar fromBigEndian32(byte[] data) {
            if (data == null || data.length != 32) {
                return null;
            }
            U256 raw = U256.fromBigEndian32(data);
            if (!raw.lessThan(P256.N)) {
                return null;
            }
            return new Scalar(raw);
        }
    }

    public static Scalar derivePasswordScalar(String pin) throws GeneralSecurityException {
        if (pin == null || pin.isEmpty()) {
            throw new GeneralSecurityException("Pairing secret cannot be empty");
        }
        SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        PBEKeySpec spec = new PBEKeySpec(
                pin.toCharArray(), PASSWORD_SALT, PBKDF2_ITERATIONS, 48 * 8);
        final byte[] derived;
        try {
            derived = factory.generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
        Scalar scalar = reduceScalarModN(derived);
        if (scalar.isZero()) {
            throw new GeneralSecurityException("Derived zero SPAKE2 password scalar");
        }
        return scalar;
    }

    public static Scalar reduceScalarModN(byte[] bytes) {
        U256 acc = U256.ZERO;
        for (byte b : bytes) {
            int ub = b & 0xFF;
            for (int shift = 7; shift >= 0; shift--) {
                long bit = (ub >>> shift) & 1L;
                long[] shifted = new long[8];
                shifted[0] = ((acc.l[0] << 1) | bit) & 0xFFFF_FFFFL;
                for (int i = 1; i < 8; i++) {
                    shifted[i] = ((acc.l[i] << 1) | (acc.l[i - 1] >>> 31)) & 0xFFFF_FFFFL;
                }
                long carry = acc.l[7] >>> 31;
                U256 doubled = new U256(shifted);
                U256.SubResult sub = doubled.subBorrow(P256.N);
                long needSub = (carry | (sub.borrow ^ 1L)) & 1L;
                acc = U256.select(doubled, sub.value, needSub);
            }
        }
        return new Scalar(acc);
    }

    public static Scalar randomNonZeroScalar() {
        byte[] buf = new byte[48];
        while (true) {
            RANDOM.nextBytes(buf);
            Scalar candidate = reduceScalarModN(buf);
            if (!candidate.isZero()) {
                return candidate;
            }
        }
    }

    public static byte[] makeClientShare(Scalar x, Scalar w) {
        ProjectivePoint xG = scalarMul(x, P256.G_PROJ);
        ProjectivePoint wM = scalarMul(w, P256.M_PROJ);
        ProjectivePoint pA = addComplete(xG, wM);
        EncodedPoint enc = encodeAffineUncompressedConstantTime(pA);
        return enc.isInfinity == 0L ? enc.encoded : new byte[65];
    }

    public static byte[] makeServerShare(Scalar y, Scalar w) {
        ProjectivePoint yG = scalarMul(y, P256.G_PROJ);
        ProjectivePoint wN = scalarMul(w, P256.N_PROJ);
        ProjectivePoint pB = addComplete(yG, wN);
        EncodedPoint enc = encodeAffineUncompressedConstantTime(pB);
        return enc.isInfinity == 0L ? enc.encoded : new byte[65];
    }

    public static byte[] computeClientSharedPoint(Scalar x, Scalar w, byte[] peerShareB)
            throws GeneralSecurityException {
        ProjectivePoint pB = decodeAffinePoint(peerShareB);
        ProjectivePoint wN = scalarMul(w, P256.N_PROJ);
        ProjectivePoint unblinded = addComplete(pB, negate(wN));
        ProjectivePoint kProj = scalarMul(x, unblinded);
        EncodedPoint enc = encodeAffineUncompressedConstantTime(kProj);
        if (enc.isInfinity != 0L) {
            throw new GeneralSecurityException("Invalid SPAKE2 shared element");
        }
        return enc.encoded;
    }

    /**
     * Validates {@code peerShareA} and computes {@code K = y * (pA - w * M)} in constant time.
     * Returns {@code null} if {@code pA == w * M} after executing identical field inversion and
     * affine encoding.
     */
    public static byte[] computeServerSharedPoint(Scalar y, Scalar w, byte[] peerShareA)
            throws GeneralSecurityException {
        ProjectivePoint pA = decodeAffinePoint(peerShareA);
        ProjectivePoint wM = scalarMul(w, P256.M_PROJ);
        ProjectivePoint unblinded = addComplete(pA, negate(wM));
        ProjectivePoint kProj = scalarMul(y, unblinded);
        EncodedPoint enc = encodeAffineUncompressedConstantTime(kProj);
        return enc.isInfinity == 0L ? enc.encoded : null;
    }

    /**
     * Validates {@code peerShareA} and computes {@code K = y * (pA - w * M)} without branching
     * on point-at-infinity. Always runs full modular inversion, affine encoding, and branchless
     * byte selection against {@code fallbackRandomK}.
     */
    public static ServerSharedPointResult computeServerSharedPointConstantTime(
            Scalar y, Scalar w, byte[] peerShareA, byte[] fallbackRandomK)
            throws GeneralSecurityException {
        if (fallbackRandomK == null || fallbackRandomK.length != 65) {
            throw new GeneralSecurityException("Invalid SPAKE2 fallback element length");
        }
        ProjectivePoint pA = decodeAffinePoint(peerShareA);
        ProjectivePoint wM = scalarMul(w, P256.M_PROJ);
        ProjectivePoint unblinded = addComplete(pA, negate(wM));
        ProjectivePoint kProj = scalarMul(y, unblinded);
        EncodedPoint enc = encodeAffineUncompressedConstantTime(kProj);
        int mask = -(int) (enc.isInfinity & 1L);
        byte[] selected = new byte[65];
        for (int i = 0; i < 65; i++) {
            int a = enc.encoded[i] & 0xFF;
            int b = fallbackRandomK[i] & 0xFF;
            selected[i] = (byte) (a ^ (mask & (a ^ b)));
        }
        return new ServerSharedPointResult(selected, enc.isInfinity != 0L);
    }

    public static Spake2Keys deriveTranscriptAndKeys(
            byte[] pA, byte[] pB, byte[] sharedK, byte[] wBytes, byte[] aad)
            throws GeneralSecurityException {
        return deriveTranscriptAndKeys(CLIENT_ROLE_ID, SERVER_ROLE_ID, pA, pB, sharedK, wBytes, aad);
    }

    public static Spake2Keys deriveTranscriptAndKeys(
            byte[] clientId,
            byte[] serverId,
            byte[] pA,
            byte[] pB,
            byte[] sharedK,
            byte[] wBytes,
            byte[] aad) throws GeneralSecurityException {
        byte[] tt = concatLengthPrefixed(clientId, serverId, pA, pB, sharedK, wBytes);
        byte[] digest = SyncCrypto.sha256(tt);
        byte[] ke = Arrays.copyOfRange(digest, 0, 16);
        byte[] ka = Arrays.copyOfRange(digest, 16, 32);

        byte[] prefix = "ConfirmationKeys".getBytes(StandardCharsets.US_ASCII);
        byte[] info = (aad != null && aad.length > 0) ? SyncCrypto.concat(prefix, aad) : prefix;
        byte[] okm = SyncCrypto.hkdfSha256(ka, new byte[0], info, 64);
        byte[] kcA = Arrays.copyOfRange(okm, 0, 32);
        byte[] kcB = Arrays.copyOfRange(okm, 32, 64);

        byte[] cA = SyncCrypto.hmacSha256(kcA, tt);
        byte[] cB = SyncCrypto.hmacSha256(kcB, tt);
        return new Spake2Keys(ke, ka, kcA, kcB, cA, cB);
    }

    public static byte[] scalarMulGenerator(Scalar scalar) {
        EncodedPoint enc = encodeAffineUncompressedConstantTime(scalarMul(scalar, P256.G_PROJ));
        return enc.isInfinity == 0L ? enc.encoded : null;
    }

    public static byte[] scalarMulPoint(Scalar scalar, byte[] pointX963)
            throws GeneralSecurityException {
        ProjectivePoint proj = decodeAffinePoint(pointX963);
        EncodedPoint enc = encodeAffineUncompressedConstantTime(scalarMul(scalar, proj));
        return enc.isInfinity == 0L ? enc.encoded : null;
    }

    private static byte[] concatLengthPrefixed(byte[]... fields) {
        int total = 0;
        for (byte[] f : fields) {
            total += 8 + (f == null ? 0 : f.length);
        }
        ByteBuffer bb = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        for (byte[] f : fields) {
            int len = f == null ? 0 : f.length;
            bb.putLong(len & 0xFFFF_FFFFL);
            if (len > 0) {
                bb.put(f);
            }
        }
        return bb.array();
    }

    private static ProjectivePoint decodeAffinePoint(byte[] x963) throws GeneralSecurityException {
        if (x963 == null || x963.length != 65 || x963[0] != 0x04) {
            throw new GeneralSecurityException("Invalid X9.63 P-256 point");
        }
        U256 xRaw = U256.fromBigEndian32(Arrays.copyOfRange(x963, 1, 33));
        U256 yRaw = U256.fromBigEndian32(Arrays.copyOfRange(x963, 33, 65));
        if (!xRaw.lessThan(P256.P) || !yRaw.lessThan(P256.P)) {
            throw new GeneralSecurityException("P-256 coordinate out of field bounds");
        }
        U256 xMont = toMont(xRaw);
        U256 yMont = toMont(yRaw);
        U256 y2 = montSqr(yMont);
        U256 x2 = montSqr(xMont);
        U256 x3 = montMul(x2, xMont);
        U256 threeX = fpAdd(fpAdd(xMont, xMont), xMont);
        U256 rhs = fpAdd(fpSub(x3, threeX), P256.B_MONT);
        if (!y2.equalsValue(rhs)) {
            throw new GeneralSecurityException("Point is not on P-256 curve");
        }
        return new ProjectivePoint(xMont, yMont, P256.ONE_MONT);
    }

    private record EncodedPoint(byte[] encoded, long isInfinity) {}

    private static EncodedPoint encodeAffineUncompressedConstantTime(ProjectivePoint pt) {
        long isInf = pt.z.isZeroBit();
        U256 safeZ = U256.select(pt.z, P256.ONE_MONT, isInf);
        U256 zInv = fpInv(safeZ);
        U256 xAff = fromMont(montMul(pt.x, zInv));
        U256 yAff = fromMont(montMul(pt.y, zInv));
        byte[] xBytes = xAff.toBigEndian32();
        byte[] yBytes = yAff.toBigEndian32();
        byte[] out = new byte[65];
        out[0] = 0x04;
        System.arraycopy(xBytes, 0, out, 1, 32);
        System.arraycopy(yBytes, 0, out, 33, 32);
        return new EncodedPoint(out, isInf);
    }

    private static ProjectivePoint negate(ProjectivePoint pt) {
        return new ProjectivePoint(pt.x, fpNeg(pt.y), pt.z);
    }

    private static ProjectivePoint scalarMul(Scalar scalar, ProjectivePoint point) {
        ProjectivePoint[] pair = new ProjectivePoint[]{ProjectivePoint.INFINITY, point};
        for (int bitIdx = 255; bitIdx >= 0; bitIdx--) {
            long bit = scalar.v.bit(bitIdx);
            condSwapPair(pair, bit);
            pair[1] = addComplete(pair[0], pair[1]);
            pair[0] = addComplete(pair[0], pair[0]);
            condSwapPair(pair, bit);
        }
        return pair[0];
    }

    private static void condSwapPair(ProjectivePoint[] pair, long condition) {
        U256.SwapPair sx = U256.condSwap(pair[0].x, pair[1].x, condition);
        U256.SwapPair sy = U256.condSwap(pair[0].y, pair[1].y, condition);
        U256.SwapPair sz = U256.condSwap(pair[0].z, pair[1].z, condition);
        pair[0] = new ProjectivePoint(sx.a, sy.a, sz.a);
        pair[1] = new ProjectivePoint(sx.b, sy.b, sz.b);
    }

    private static ProjectivePoint addComplete(ProjectivePoint p, ProjectivePoint q) {
        U256 x1 = p.x, y1 = p.y, z1 = p.z;
        U256 x2 = q.x, y2 = q.y, z2 = q.z;

        U256 t0 = montMul(x1, x2);
        U256 t1 = montMul(y1, y2);
        U256 t2 = montMul(z1, z2);

        U256 t3 = fpSub(montMul(fpAdd(x1, y1), fpAdd(x2, y2)), fpAdd(t0, t1));
        U256 t4 = fpSub(montMul(fpAdd(y1, z1), fpAdd(y2, z2)), fpAdd(t1, t2));
        U256 xz = fpSub(montMul(fpAdd(x1, z1), fpAdd(x2, z2)), fpAdd(t0, t2));

        U256 xz3 = fpAdd(fpAdd(xz, xz), xz);
        U256 b3t2 = montMul(P256.B3_MONT, t2);
        U256 u = fpSub(xz3, b3t2);
        U256 aTerm = fpAdd(t1, u);
        U256 bTerm = fpSub(t1, u);

        U256 t2_3 = fpAdd(fpAdd(t2, t2), t2);
        U256 t0Plus3t2 = fpAdd(t0, t2_3);
        U256 threeTerm = fpAdd(fpAdd(t0Plus3t2, t0Plus3t2), t0Plus3t2);
        U256 cTerm = fpSub(montMul(P256.B3_MONT, xz), threeTerm);

        U256 t0SubT2 = fpSub(t0, t2);
        U256 dTerm = fpAdd(fpAdd(t0SubT2, t0SubT2), t0SubT2);

        U256 x3 = fpSub(montMul(t3, aTerm), montMul(t4, cTerm));
        U256 y3 = fpAdd(montMul(dTerm, cTerm), montMul(aTerm, bTerm));
        U256 z3 = fpAdd(montMul(t4, bTerm), montMul(t3, dTerm));
        return new ProjectivePoint(x3, y3, z3);
    }

    private static U256 fpAdd(U256 a, U256 b) {
        U256.AddResult sum = a.addCarry(b);
        U256.SubResult sub = sum.value.subBorrow(P256.P);
        long needSub = (sum.carry | (sub.borrow ^ 1L)) & 1L;
        return U256.select(sum.value, sub.value, needSub);
    }

    private static U256 fpSub(U256 a, U256 b) {
        U256.SubResult sub = a.subBorrow(b);
        U256.AddResult restored = sub.value.addCarry(P256.P);
        return U256.select(sub.value, restored.value, sub.borrow);
    }

    private static U256 fpNeg(U256 a) {
        return fpSub(U256.ZERO, a);
    }

    private static U256 toMont(U256 a) {
        return montMul(a, P256.R2);
    }

    private static U256 fromMont(U256 a) {
        return montMul(a, U256.ONE);
    }

    private static U256 montSqr(U256 a) {
        return montMul(a, a);
    }

    private static U256 fpInv(U256 a) {
        U256 result = P256.ONE_MONT;
        U256 exp = P256.P_MINUS_2;
        for (int bitIdx = 255; bitIdx >= 0; bitIdx--) {
            result = montSqr(result);
            if (exp.bit(bitIdx) == 1L) {
                result = montMul(result, a);
            }
        }
        return result;
    }

    /** CIOS Montgomery multiplication over 8x32-bit unsigned limbs ({@code -p0^-1 mod 2^32 == 1}). */
    private static U256 montMul(U256 a, U256 b) {
        long[] t = new long[10];
        long[] p = P256.P.l;
        long[] al = a.l;
        for (int i = 0; i < 8; i++) {
            long bi = b.l[i];
            long c = 0L;
            for (int j = 0; j < 8; j++) {
                long prod = al[j] * bi + t[j] + c;
                t[j] = prod & 0xFFFF_FFFFL;
                c = prod >>> 32;
            }
            long s8 = t[8] + c;
            t[8] = s8 & 0xFFFF_FFFFL;
            t[9] = s8 >>> 32;

            long m = t[0];
            c = (m * p[0] + t[0]) >>> 32;
            for (int j = 1; j < 8; j++) {
                long prod = m * p[j] + t[j] + c;
                t[j - 1] = prod & 0xFFFF_FFFFL;
                c = prod >>> 32;
            }
            long r8 = t[8] + c;
            t[7] = r8 & 0xFFFF_FFFFL;
            t[8] = t[9] + (r8 >>> 32);
            t[9] = 0L;
        }
        U256 raw = new U256(Arrays.copyOf(t, 8));
        U256.SubResult sub = raw.subBorrow(P256.P);
        long needSub = (t[8] | (sub.borrow ^ 1L)) & 1L;
        return U256.select(raw, sub.value, needSub);
    }

    private static final class ProjectivePoint {
        static final ProjectivePoint INFINITY = new ProjectivePoint(U256.ZERO, P256.ONE_MONT, U256.ZERO);

        final U256 x;
        final U256 y;
        final U256 z;

        ProjectivePoint(U256 x, U256 y, U256 z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private static final class U256 {
        static final U256 ZERO = new U256(new long[8]);
        static final U256 ONE = new U256(new long[]{1L, 0L, 0L, 0L, 0L, 0L, 0L, 0L});

        final long[] l;

        record AddResult(U256 value, long carry) {}
        record SubResult(U256 value, long borrow) {}
        record SwapPair(U256 a, U256 b) {}

        U256(long[] limbs) {
            this.l = limbs;
        }

        static U256 from64(long w0, long w1, long w2, long w3) {
            return new U256(new long[]{
                    w0 & 0xFFFF_FFFFL, (w0 >>> 32) & 0xFFFF_FFFFL,
                    w1 & 0xFFFF_FFFFL, (w1 >>> 32) & 0xFFFF_FFFFL,
                    w2 & 0xFFFF_FFFFL, (w2 >>> 32) & 0xFFFF_FFFFL,
                    w3 & 0xFFFF_FFFFL, (w3 >>> 32) & 0xFFFF_FFFFL
            });
        }

        static U256 fromBigEndian32(byte[] data) {
            long[] out = new long[8];
            for (int limb = 7; limb >= 0; limb--) {
                int off = (7 - limb) * 4;
                out[limb] = ((data[off] & 0xFFL) << 24)
                        | ((data[off + 1] & 0xFFL) << 16)
                        | ((data[off + 2] & 0xFFL) << 8)
                        | (data[off + 3] & 0xFFL);
            }
            return new U256(out);
        }

        byte[] toBigEndian32() {
            byte[] out = new byte[32];
            for (int limb = 7; limb >= 0; limb--) {
                int off = (7 - limb) * 4;
                long v = l[limb];
                out[off] = (byte) ((v >>> 24) & 0xFF);
                out[off + 1] = (byte) ((v >>> 16) & 0xFF);
                out[off + 2] = (byte) ((v >>> 8) & 0xFF);
                out[off + 3] = (byte) (v & 0xFF);
            }
            return out;
        }

        boolean isZero() {
            long or = 0L;
            for (int i = 0; i < 8; i++) {
                or |= l[i];
            }
            return or == 0L;
        }

        long isZeroBit() {
            long or = 0L;
            for (int i = 0; i < 8; i++) {
                or |= l[i];
            }
            long nonZero = (or | (0L - or)) >>> 63;
            return nonZero ^ 1L;
        }

        long bit(int index) {
            return (l[index >>> 5] >>> (index & 31)) & 1L;
        }

        AddResult addCarry(U256 other) {
            long[] out = new long[8];
            long c = 0L;
            for (int i = 0; i < 8; i++) {
                long s = l[i] + other.l[i] + c;
                out[i] = s & 0xFFFF_FFFFL;
                c = s >>> 32;
            }
            return new AddResult(new U256(out), c);
        }

        SubResult subBorrow(U256 other) {
            long[] out = new long[8];
            long b = 0L;
            for (int i = 0; i < 8; i++) {
                long d = l[i] - other.l[i] - b;
                out[i] = d & 0xFFFF_FFFFL;
                b = (d >>> 63) & 1L;
            }
            return new SubResult(new U256(out), b);
        }

        boolean lessThan(U256 other) {
            return subBorrow(other).borrow == 1L;
        }

        boolean equalsValue(U256 other) {
            long diff = 0L;
            for (int i = 0; i < 8; i++) {
                diff |= (l[i] ^ other.l[i]);
            }
            return diff == 0L;
        }

        static U256 select(U256 ifZero, U256 ifOne, long condition) {
            long mask = 0L - (condition & 1L);
            long[] out = new long[8];
            for (int i = 0; i < 8; i++) {
                out[i] = ifZero.l[i] ^ (mask & (ifZero.l[i] ^ ifOne.l[i]));
            }
            return new U256(out);
        }

        static SwapPair condSwap(U256 a, U256 b, long condition) {
            long mask = 0L - (condition & 1L);
            long[] na = new long[8];
            long[] nb = new long[8];
            for (int i = 0; i < 8; i++) {
                long d = mask & (a.l[i] ^ b.l[i]);
                na[i] = a.l[i] ^ d;
                nb[i] = b.l[i] ^ d;
            }
            return new SwapPair(new U256(na), new U256(nb));
        }
    }

    private static final class P256 {
        static final U256 P = U256.from64(
                0xFFFFFFFFFFFFFFFFL, 0x00000000FFFFFFFFL, 0x0000000000000000L, 0xFFFFFFFF00000001L);
        static final U256 P_MINUS_2 = U256.from64(
                0xFFFFFFFFFFFFFFFDL, 0x00000000FFFFFFFFL, 0x0000000000000000L, 0xFFFFFFFF00000001L);
        static final U256 N = U256.from64(
                0xF3B9CAC2FC632551L, 0xBCE6FAADA7179E84L, 0xFFFFFFFFFFFFFFFFL, 0xFFFFFFFF00000000L);
        static final U256 ONE_MONT = U256.from64(
                0x0000000000000001L, 0xFFFFFFFF00000000L, 0xFFFFFFFFFFFFFFFFL, 0x00000000FFFFFFFEL);
        static final U256 R2 = U256.from64(
                0x0000000000000003L, 0xFFFFFFFBFFFFFFFFL, 0xFFFFFFFFFFFFFFFEL, 0x00000004FFFFFFFDL);
        static final U256 B_MONT = U256.from64(
                0xD89CDF6229C4BDDFL, 0xACF005CD78843090L, 0xE5A220ABF7212ED6L, 0xDC30061D04874834L);
        static final U256 B3_MONT = U256.from64(
                0x89D69E267D4E399FL, 0x06D01166698C91B2L, 0xB0E66203E5638C84L, 0x949012590D95D89CL);

        static final ProjectivePoint G_PROJ = new ProjectivePoint(
                toMont(U256.from64(
                        0xF4A13945D898C296L, 0x77037D812DEB33A0L, 0xF8BCE6E563A440F2L, 0x6B17D1F2E12C4247L)),
                toMont(U256.from64(
                        0xCBB6406837BF51F5L, 0x2BCE33576B315ECEL, 0x8EE7EB4A7C0F9E16L, 0x4FE342E2FE1A7F9BL)),
                ONE_MONT);

        static final ProjectivePoint M_PROJ = new ProjectivePoint(
                toMont(U256.from64(
                        0xAFD497333D8FA12FL, 0x3B64E16EF3DCAB95L, 0xBA9DD7242579F299L, 0x886E2F97ACE46E55L)),
                toMont(U256.from64(
                        0xCA547D55A12E2D20L, 0x5C7BE09419C785E0L, 0x4E0B0E65FF02AC8EL, 0x5FF355163E43CE22L)),
                ONE_MONT);

        static final ProjectivePoint N_PROJ = new ProjectivePoint(
                toMont(U256.from64(
                        0x4B4F98BAA1292B49L, 0x19C629D7014D49A2L, 0xB04D997F38C37707L, 0xD8BBD6C639C62937L)),
                toMont(U256.from64(
                        0x64490B1E656EDBE7L, 0x4D9BD36034808CD5L, 0x08A636337F5168C6L, 0x07D60AA6BFADE450L)),
                ONE_MONT);
    }
}
