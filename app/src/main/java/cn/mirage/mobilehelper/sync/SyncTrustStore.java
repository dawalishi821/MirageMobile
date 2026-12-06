package cn.mirage.mobilehelper.sync;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Trust store abstraction and pairing window / anti-brute-force gate for Mirage Sync v2.
 */
public final class SyncTrustStore {
    private SyncTrustStore() {}

    public record TrustedPeer(
            String deviceId,
            String deviceName,
            String platform,
            String fingerprintHex,
            long pairedAtMs,
            String lastHost,
            int lastPort,
            List<String> capabilities) {

        public TrustedPeer {
            deviceId = deviceId == null ? "" : deviceId;
            deviceName = SyncProtocol.sanitizeDisplay(deviceName, 64);
            platform = SyncProtocol.sanitizeDisplay(platform, 32).toLowerCase(Locale.ROOT);
            fingerprintHex = fingerprintHex == null ? "" : fingerprintHex.toLowerCase(Locale.ROOT);
            lastHost = lastHost == null ? "" : lastHost.trim();
            lastPort = (lastPort >= 1 && lastPort <= 65535) ? lastPort : 0;
            capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        }

        public TrustedPeer(
                String deviceId,
                String deviceName,
                String platform,
                String fingerprintHex,
                long pairedAtMs) {
            this(deviceId, deviceName, platform, fingerprintHex, pairedAtMs, "", 0, List.of());
        }
    }

    public record TrustedPeerEntry(TrustedPeer peer, long generation) {}

    public interface Store {
        TrustedPeer find(String deviceId);
        void save(TrustedPeer peer) throws Exception;
        void remove(String deviceId) throws Exception;
        List<TrustedPeer> list();

        default TrustedPeerEntry findWithGeneration(String deviceId) {
            TrustedPeer found = find(deviceId);
            return found != null ? new TrustedPeerEntry(found, 1L) : null;
        }

        default long saveTrustedPeer(TrustedPeer peer) throws Exception {
            save(peer);
            return 1L;
        }

        default boolean updateIfTrusted(
                TrustedPeer peer, String expectedFingerprintHex, long expectedGeneration) throws Exception {
            if (peer == null || !SyncProtocol.isValidDeviceId(peer.deviceId())) {
                throw new IllegalArgumentException("Invalid peer");
            }
            TrustedPeer existing = find(peer.deviceId());
            if (existing == null
                    || !SyncCrypto.constantTimeEquals(existing.fingerprintHex(), expectedFingerprintHex)
                    || !SyncCrypto.constantTimeEquals(existing.fingerprintHex(), peer.fingerprintHex())) {
                return false;
            }
            save(peer);
            return true;
        }

        default boolean isTrusted(String deviceId, String fingerprintHex, long generation) {
            TrustedPeer existing = find(deviceId);
            return existing != null && SyncCrypto.constantTimeEquals(existing.fingerprintHex(), fingerprintHex);
        }
    }

    public static final class InMemoryStore implements Store {
        private final Map<String, TrustedPeer> peers = new LinkedHashMap<>();
        private final Map<String, Long> generations = new HashMap<>();
        private long nextGeneration = 1L;

        @Override public synchronized TrustedPeer find(String deviceId) {
            return deviceId == null ? null : peers.get(deviceId);
        }

        @Override public synchronized TrustedPeerEntry findWithGeneration(String deviceId) {
            if (deviceId == null) {
                return null;
            }
            TrustedPeer peer = peers.get(deviceId);
            Long gen = generations.get(deviceId);
            return (peer != null && gen != null) ? new TrustedPeerEntry(peer, gen) : null;
        }

        @Override public synchronized void save(TrustedPeer peer) {
            saveTrustedPeer(peer);
        }

        @Override public synchronized long saveTrustedPeer(TrustedPeer peer) {
            if (peer == null || !SyncProtocol.isValidDeviceId(peer.deviceId())) {
                throw new IllegalArgumentException("Invalid peer");
            }
            long gen = Math.max(1L, nextGeneration++);
            if (nextGeneration <= 0L) {
                nextGeneration = 1L;
            }
            peers.put(peer.deviceId(), peer);
            generations.put(peer.deviceId(), gen);
            return gen;
        }

        @Override public synchronized boolean updateIfTrusted(
                TrustedPeer peer, String expectedFingerprintHex, long expectedGeneration) {
            if (peer == null || !SyncProtocol.isValidDeviceId(peer.deviceId())) {
                throw new IllegalArgumentException("Invalid peer");
            }
            TrustedPeer existing = peers.get(peer.deviceId());
            Long currentGen = generations.get(peer.deviceId());
            if (existing == null || currentGen == null || currentGen != expectedGeneration
                    || !SyncCrypto.constantTimeEquals(existing.fingerprintHex(), expectedFingerprintHex)
                    || !SyncCrypto.constantTimeEquals(existing.fingerprintHex(), peer.fingerprintHex())) {
                return false;
            }
            peers.put(peer.deviceId(), peer);
            return true;
        }

        @Override public synchronized boolean isTrusted(String deviceId, String fingerprintHex, long generation) {
            if (deviceId == null) {
                return false;
            }
            TrustedPeer existing = peers.get(deviceId);
            Long currentGen = generations.get(deviceId);
            if (existing == null || currentGen == null) {
                return false;
            }
            if (generation != 0L && currentGen != generation) {
                return false;
            }
            return SyncCrypto.constantTimeEquals(existing.fingerprintHex(), fingerprintHex);
        }

        @Override public synchronized void remove(String deviceId) {
            if (deviceId != null) {
                peers.remove(deviceId);
                generations.remove(deviceId);
                nextGeneration++;
                if (nextGeneration <= 0L) {
                    nextGeneration = 1L;
                }
            }
        }

        @Override public synchronized List<TrustedPeer> list() {
            return new ArrayList<>(peers.values());
        }
    }

    public enum VerifyStatus {
        OK,
        PIN_REQUIRED,
        FAILED,
        LOCKED_OUT
    }

    public record Spake2PinBeginResult(
            VerifyStatus status,
            String pin,
            long generation,
            long attemptId) {}

    /** Thread-safe single-use PIN / QR token gate with per-IP and global lockout protection. */
    public static final class PairingGate {
        private static final int BACKOFF_START_FAILURES = 3;
        private static final int LOCKOUT_FAILURES = 5;
        private static final int GLOBAL_FAILURE_LIMIT = 32;
        private static final int MAX_THROTTLES = 256;
        private static final int MAX_LOCKOUTS = 1024;
        private static final long LOCKOUT_NANOS = TimeUnit.MINUTES.toNanos(10);

        private static final class Throttle {
            int failures;
            long nextAllowedAt;
            long lockedUntil;
        }

        private static final class PendingSpake2Attempt {
            final long id;
            final String remoteIp;
            final long generation;
            final boolean triggeredIpLockout;
            final boolean triggeredGlobalLockout;
            final long globalWindowStart;

            PendingSpake2Attempt(
                    long id,
                    String remoteIp,
                    long generation,
                    boolean triggeredIpLockout,
                    boolean triggeredGlobalLockout,
                    long globalWindowStart) {
                this.id = id;
                this.remoteIp = remoteIp;
                this.generation = generation;
                this.triggeredIpLockout = triggeredIpLockout;
                this.triggeredGlobalLockout = triggeredGlobalLockout;
                this.globalWindowStart = globalWindowStart;
            }
        }

        private final Map<String, Throttle> throttles = new LinkedHashMap<>(32, 0.75f, true);
        private final Map<String, Throttle> activeLockouts = new HashMap<>();
        private final Map<Long, PendingSpake2Attempt> pendingSpake2Attempts = new HashMap<>();
        private long nextAttemptId = 1L;
        private long globalWindowStart;
        private int globalFailures;
        private long globalLockoutUntil;

        private String activePin = "";
        private long pinDeadlineNs;
        private int pinFailures;
        private long pinGeneration;

        private String activeQrToken = "";
        private long qrDeadlineNs;

        public synchronized String openPinWindow(long ttlMs) {
            long now = System.nanoTime();
            String next;
            do {
                next = SyncCrypto.randomPin6();
            } while (next.equals(activePin));
            activePin = next;
            pinDeadlineNs = now + TimeUnit.MILLISECONDS.toNanos(Math.max(1_000L, ttlMs));
            pinFailures = 0;
            pinGeneration++;
            pendingSpake2Attempts.clear();
            globalFailures = 0;
            globalWindowStart = 0L;
            globalLockoutUntil = 0L;
            return next;
        }

        public synchronized String openQrWindow(long ttlMs) {
            long now = System.nanoTime();
            activeQrToken = SyncCrypto.randomQrToken();
            qrDeadlineNs = now + TimeUnit.MILLISECONDS.toNanos(Math.max(1_000L, ttlMs));
            return activeQrToken;
        }

        public synchronized void closePairingWindows() {
            activePin = "";
            pinDeadlineNs = 0L;
            pinGeneration++;
            pendingSpake2Attempts.clear();
            activeQrToken = "";
            qrDeadlineNs = 0L;
        }

        public synchronized String activePin() {
            return isPinOpen() ? activePin : "";
        }

        public synchronized boolean isPinOpen() {
            return !activePin.isEmpty()
                    && pinDeadlineNs - System.nanoTime() > 0L
                    && pinFailures < LOCKOUT_FAILURES;
        }

        public synchronized boolean isQrOpen() {
            return !activeQrToken.isEmpty() && qrDeadlineNs - System.nanoTime() > 0L;
        }

        /**
         * Pre-charges an IP + PIN attempt before returning the active PIN so emitting a
         * password-dependent SPAKE2 {@code SERVER_HELLO} cannot bypass the 5-attempt budget via
         * disconnects or timeouts.
         */
        public Spake2PinBeginResult beginSpake2Pin(String remoteIp) {
            String ip = remoteIp == null ? "unknown" : remoteIp;
            long waitMs;
            synchronized (this) {
                long now = System.nanoTime();
                pruneLocked(now);
                if (isIpLockedOutLocked(ip, now)) {
                    return new Spake2PinBeginResult(VerifyStatus.LOCKED_OUT, "", 0L, 0L);
                }
                Throttle entry = throttles.get("ip:" + ip);
                long waitNs = (entry != null && entry.nextAllowedAt > now) ? (entry.nextAllowedAt - now) : 0L;
                waitMs = waitNs > 0L ? Math.min(500L, TimeUnit.NANOSECONDS.toMillis(waitNs) + 1L) : 0L;
            }
            if (waitMs > 0L) {
                sleepUninterruptibly(waitMs);
            }
            synchronized (this) {
                long now = System.nanoTime();
                pruneLocked(now);
                if (isIpLockedOutLocked(ip, now)) {
                    return new Spake2PinBeginResult(VerifyStatus.LOCKED_OUT, "", 0L, 0L);
                }
                if (!isPinAvailableForNewAttemptLocked(now)) {
                    return new Spake2PinBeginResult(VerifyStatus.PIN_REQUIRED, "", 0L, 0L);
                }

                pinFailures++;

                boolean hadGlobalLock = globalLockoutUntil > now;
                if (globalWindowStart == 0L || now - globalWindowStart >= LOCKOUT_NANOS) {
                    globalWindowStart = now;
                    globalFailures = 0;
                }
                globalFailures++;
                boolean triggeredGlobalLockout = false;
                if (globalFailures >= GLOBAL_FAILURE_LIMIT) {
                    globalLockoutUntil = now + LOCKOUT_NANOS;
                    triggeredGlobalLockout = !hadGlobalLock;
                }

                boolean triggeredIpLockout = chargeSingleThrottleLocked("ip:" + ip, now);
                triggeredGlobalLockout = triggeredGlobalLockout
                        || (!hadGlobalLock && globalLockoutUntil > now);

                long attemptId = Math.max(1L, nextAttemptId++);
                if (nextAttemptId <= 0L) {
                    nextAttemptId = 1L;
                }
                pendingSpake2Attempts.put(attemptId, new PendingSpake2Attempt(
                        attemptId,
                        ip,
                        pinGeneration,
                        triggeredIpLockout,
                        triggeredGlobalLockout,
                        globalWindowStart));
                return new Spake2PinBeginResult(VerifyStatus.OK, activePin, pinGeneration, attemptId);
            }
        }

        public synchronized VerifyStatus completeSpake2Pin(
                long attemptId,
                String remoteIp,
                String submittedId,
                long expectedGeneration,
                java.util.function.BooleanSupplier verifier) {
            PendingSpake2Attempt attempt = pendingSpake2Attempts.remove(attemptId);
            if (attempt == null) {
                return VerifyStatus.PIN_REQUIRED;
            }
            long now = System.nanoTime();
            pruneLocked(now);
            if (attempt.generation != pinGeneration
                    || expectedGeneration != pinGeneration
                    || activePin.isEmpty()
                    || pinDeadlineNs - now <= 0L) {
                finalizeExhaustedPinIfNeededLocked();
                return VerifyStatus.PIN_REQUIRED;
            }

            boolean ok = false;
            try {
                ok = verifier.getAsBoolean();
            } catch (Exception ignored) {
                ok = false;
            }
            if (ok) {
                activePin = "";
                pinDeadlineNs = 0L;
                pinFailures = 0;
                pinGeneration++;
                pendingSpake2Attempts.clear();

                if (globalWindowStart == attempt.globalWindowStart && globalFailures > 0) {
                    globalFailures--;
                }
                if (attempt.triggeredGlobalLockout && globalFailures < GLOBAL_FAILURE_LIMIT) {
                    globalLockoutUntil = 0L;
                }
                String ip = remoteIp == null ? "unknown" : remoteIp;
                String ipKey = "ip:" + ip;
                if (attempt.triggeredIpLockout || !activeLockouts.containsKey(ipKey)) {
                    activeLockouts.remove(ipKey);
                    throttles.remove(ipKey);
                }
                return VerifyStatus.OK;
            }

            finalizeExhaustedPinIfNeededLocked();
            return (attempt.triggeredIpLockout || attempt.triggeredGlobalLockout)
                    ? VerifyStatus.LOCKED_OUT : VerifyStatus.FAILED;
        }

        public synchronized void abandonSpake2Attempt(long attemptId) {
            if (pendingSpake2Attempts.remove(attemptId) != null) {
                finalizeExhaustedPinIfNeededLocked();
            }
        }

        private boolean isPinAvailableForNewAttemptLocked(long now) {
            return !activePin.isEmpty() && pinDeadlineNs - now > 0L && pinFailures < LOCKOUT_FAILURES;
        }

        private boolean isIpLockedOutLocked(String ip, long now) {
            if (globalLockoutUntil > now) {
                return true;
            }
            String key = "ip:" + ip;
            Throttle locked = activeLockouts.get(key);
            if (locked != null && locked.lockedUntil > now) {
                return true;
            }
            Throttle entry = throttles.get(key);
            return entry != null && entry.lockedUntil > now;
        }

        private void finalizeExhaustedPinIfNeededLocked() {
            if (pinFailures >= LOCKOUT_FAILURES && pendingSpake2Attempts.isEmpty() && !activePin.isEmpty()) {
                activePin = "";
                pinDeadlineNs = 0L;
                pinGeneration++;
            }
        }

        private boolean chargeSingleThrottleLocked(String key, long now) {
            Throttle entry = activeLockouts.get(key);
            if (entry == null) {
                entry = throttles.computeIfAbsent(key, ignored -> new Throttle());
            }
            if (entry.lockedUntil > 0L && entry.lockedUntil <= now) {
                entry.failures = 0;
                entry.lockedUntil = 0L;
                activeLockouts.remove(key);
            }
            entry.failures++;
            if (entry.failures >= LOCKOUT_FAILURES) {
                entry.lockedUntil = now + LOCKOUT_NANOS;
                throttles.remove(key);
                if (activeLockouts.size() < MAX_LOCKOUTS) {
                    activeLockouts.put(key, entry);
                } else {
                    globalLockoutUntil = now + LOCKOUT_NANOS;
                }
                return true;
            } else if (entry.failures >= BACKOFF_START_FAILURES) {
                int shift = Math.min(entry.failures - BACKOFF_START_FAILURES, 4);
                long delayMs = Math.min(500L, 50L << shift);
                entry.nextAllowedAt = now + TimeUnit.MILLISECONDS.toNanos(delayMs);
            }
            return false;
        }

        public synchronized boolean isIpLockedOut(String remoteIp) {
            long now = System.nanoTime();
            pruneLocked(now);
            if (globalLockoutUntil > now) {
                return true;
            }
            String key = "ip:" + (remoteIp == null ? "unknown" : remoteIp);
            Throttle locked = activeLockouts.get(key);
            if (locked != null && locked.lockedUntil > now) {
                return true;
            }
            Throttle entry = throttles.get(key);
            return entry != null && entry.lockedUntil > now;
        }

        public VerifyStatus verifyAndConsume(
                String remoteIp, String submittedId, String mode, SecretVerifier verifier) {
            long waitMs = 0L;
            synchronized (this) {
                long now = System.nanoTime();
                long waitNs = checkThrottleLocked(remoteIp, submittedId, now);
                if (waitNs == Long.MAX_VALUE) {
                    return VerifyStatus.LOCKED_OUT;
                }
                if (waitNs > 0L) {
                    waitMs = Math.min(10_000L, TimeUnit.NANOSECONDS.toMillis(waitNs) + 1L);
                }
            }
            if (waitMs > 0L) {
                sleepUninterruptibly(waitMs);
            }

            synchronized (this) {
                long now = System.nanoTime();
                if (checkThrottleLocked(remoteIp, submittedId, now) == Long.MAX_VALUE) {
                    return VerifyStatus.LOCKED_OUT;
                }
                if (SyncProtocol.AUTH_MODE_PIN.equals(mode)) {
                    if (!isPinOpen()) {
                        return VerifyStatus.PIN_REQUIRED;
                    }
                    boolean ok = safeVerify(verifier, activePin);
                    if (ok) {
                        activePin = "";
                        pinDeadlineNs = 0L;
                        pinFailures = 0;
                        clearThrottleLocked(remoteIp, submittedId);
                        return VerifyStatus.OK;
                    }
                    pinFailures++;
                    if (pinFailures >= LOCKOUT_FAILURES) {
                        activePin = "";
                        pinDeadlineNs = 0L;
                    }
                    boolean lockedOut = recordFailureLocked(remoteIp, submittedId, now);
                    return lockedOut ? VerifyStatus.LOCKED_OUT : VerifyStatus.FAILED;
                }
                if (SyncProtocol.AUTH_MODE_QR.equals(mode)) {
                    if (!isQrOpen()) {
                        return VerifyStatus.PIN_REQUIRED;
                    }
                    boolean ok = safeVerify(verifier, activeQrToken);
                    if (ok) {
                        activeQrToken = "";
                        qrDeadlineNs = 0L;
                        clearThrottleLocked(remoteIp, submittedId);
                        return VerifyStatus.OK;
                    }
                    boolean lockedOut = recordFailureLocked(remoteIp, submittedId, now);
                    return lockedOut ? VerifyStatus.LOCKED_OUT : VerifyStatus.FAILED;
                }
                boolean lockedOut = recordFailureLocked(remoteIp, submittedId, now);
                return lockedOut ? VerifyStatus.LOCKED_OUT : VerifyStatus.FAILED;
            }
        }

        public synchronized VerifyStatus recordTrustedAuthFailure(String remoteIp, String submittedId) {
            long now = System.nanoTime();
            boolean locked = recordFailureLocked(remoteIp, submittedId, now);
            return locked ? VerifyStatus.LOCKED_OUT : VerifyStatus.FAILED;
        }

        public synchronized void clearThrottle(String remoteIp, String submittedId) {
            clearThrottleLocked(remoteIp, submittedId);
        }

        private static boolean safeVerify(SecretVerifier verifier, String secret) {
            try {
                return verifier.verify(secret);
            } catch (Exception ignored) {
                return false;
            }
        }

        private long checkThrottleLocked(String remoteIp, String submittedId, long now) {
            pruneLocked(now);
            if (globalLockoutUntil > now) {
                return Long.MAX_VALUE;
            }
            long wait = 0L;
            String ip = remoteIp == null ? "unknown" : remoteIp;
            String id = submittedId == null ? "" : submittedId;
            for (String key : new String[]{"ip:" + ip, "pair:" + ip + "|" + id}) {
                Throttle locked = activeLockouts.get(key);
                if (locked != null && locked.lockedUntil > now) {
                    return Long.MAX_VALUE;
                }
                Throttle entry = throttles.get(key);
                if (entry == null) {
                    continue;
                }
                if (entry.lockedUntil > now) {
                    return Long.MAX_VALUE;
                }
                if (entry.nextAllowedAt > now) {
                    wait = Math.max(wait, entry.nextAllowedAt - now);
                }
            }
            return wait;
        }

        private boolean recordFailureLocked(String remoteIp, String submittedId, long now) {
            pruneLocked(now);
            boolean lockedOut = false;
            if (globalWindowStart == 0L || now - globalWindowStart >= LOCKOUT_NANOS) {
                globalWindowStart = now;
                globalFailures = 0;
            }
            globalFailures++;
            if (globalFailures >= GLOBAL_FAILURE_LIMIT) {
                globalLockoutUntil = now + LOCKOUT_NANOS;
                lockedOut = true;
            }
            String ip = remoteIp == null ? "unknown" : remoteIp;
            String id = submittedId == null ? "" : submittedId;
            for (String key : new String[]{"ip:" + ip, "pair:" + ip + "|" + id}) {
                Throttle entry = activeLockouts.get(key);
                if (entry == null) {
                    entry = throttles.computeIfAbsent(key, ignored -> new Throttle());
                }
                if (entry.lockedUntil > 0L && entry.lockedUntil <= now) {
                    entry.failures = 0;
                    entry.lockedUntil = 0L;
                    activeLockouts.remove(key);
                }
                entry.failures++;
                if (entry.failures >= LOCKOUT_FAILURES) {
                    entry.lockedUntil = now + LOCKOUT_NANOS;
                    throttles.remove(key);
                    if (activeLockouts.size() < MAX_LOCKOUTS) {
                        activeLockouts.put(key, entry);
                    } else {
                        globalLockoutUntil = now + LOCKOUT_NANOS;
                    }
                    lockedOut = true;
                } else if (entry.failures >= BACKOFF_START_FAILURES) {
                    int shift = Math.min(entry.failures - BACKOFF_START_FAILURES, 4);
                    long delayMs = Math.min(500L, 50L << shift);
                    entry.nextAllowedAt = now + TimeUnit.MILLISECONDS.toNanos(delayMs);
                }
            }
            return lockedOut;
        }

        private void clearThrottleLocked(String remoteIp, String submittedId) {
            String ip = remoteIp == null ? "unknown" : remoteIp;
            String id = submittedId == null ? "" : submittedId;
            Throttle pairEntry = throttles.remove("pair:" + ip + "|" + id);
            if (pairEntry == null || pairEntry.failures <= 0) {
                return;
            }
            String ipKey = "ip:" + ip;
            if (activeLockouts.containsKey(ipKey)) {
                return;
            }
            Throttle ipEntry = throttles.get(ipKey);
            if (ipEntry != null && ipEntry.lockedUntil == 0L) {
                ipEntry.failures -= pairEntry.failures;
                if (ipEntry.failures <= 0) {
                    throttles.remove(ipKey);
                }
            }
        }

        private void pruneLocked(long now) {
            Iterator<Map.Entry<String, Throttle>> lockIt = activeLockouts.entrySet().iterator();
            while (lockIt.hasNext()) {
                if (lockIt.next().getValue().lockedUntil <= now) {
                    lockIt.remove();
                }
            }
            if (throttles.size() < MAX_THROTTLES) {
                return;
            }
            Iterator<Map.Entry<String, Throttle>> it = throttles.entrySet().iterator();
            while (it.hasNext() && throttles.size() >= MAX_THROTTLES) {
                Throttle e = it.next().getValue();
                if ((e.lockedUntil == 0L || e.lockedUntil <= now) && e.nextAllowedAt <= now) {
                    it.remove();
                }
            }
            Iterator<Map.Entry<String, Throttle>> oldest = throttles.entrySet().iterator();
            while (oldest.hasNext() && throttles.size() >= MAX_THROTTLES) {
                Throttle e = oldest.next().getValue();
                if (e.lockedUntil <= now) {
                    oldest.remove();
                }
            }
        }

        private static void sleepUninterruptibly(long millis) {
            if (millis <= 0L) {
                return;
            }
            try {
                Thread.sleep(millis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @FunctionalInterface
    public interface SecretVerifier {
        boolean verify(String secret) throws Exception;
    }
}
