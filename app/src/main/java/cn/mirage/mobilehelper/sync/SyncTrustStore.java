package cn.mirage.mobilehelper.sync;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Trust store abstraction and pairing window / anti-brute-force gate for Mirage Sync v1.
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

    public interface Store {
        TrustedPeer find(String deviceId);
        void save(TrustedPeer peer) throws Exception;
        void remove(String deviceId) throws Exception;
        List<TrustedPeer> list();
    }

    public static final class InMemoryStore implements Store {
        private final Map<String, TrustedPeer> peers = new ConcurrentHashMap<>();

        @Override public TrustedPeer find(String deviceId) {
            return deviceId == null ? null : peers.get(deviceId);
        }

        @Override public void save(TrustedPeer peer) {
            if (peer == null || !SyncProtocol.isValidDeviceId(peer.deviceId())) {
                throw new IllegalArgumentException("Invalid peer");
            }
            peers.put(peer.deviceId(), peer);
        }

        @Override public void remove(String deviceId) {
            if (deviceId != null) peers.remove(deviceId);
        }

        @Override public List<TrustedPeer> list() {
            return new ArrayList<>(peers.values());
        }
    }

    public enum VerifyStatus {
        OK,
        PIN_REQUIRED,
        FAILED,
        LOCKED_OUT
    }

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

        private final Map<String, Throttle> throttles = new LinkedHashMap<>(32, 0.75f, true);
        private final Map<String, Throttle> activeLockouts = new HashMap<>();
        private long globalWindowStart;
        private int globalFailures;
        private long globalLockoutUntil;

        private String activePin = "";
        private long pinDeadlineNs;
        private int pinFailures;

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
            activeQrToken = "";
            qrDeadlineNs = 0L;
        }

        public synchronized String activePin() {
            return isPinOpen() ? activePin : "";
        }

        public synchronized boolean isPinOpen() {
            return !activePin.isEmpty() && pinDeadlineNs - System.nanoTime() > 0L;
        }

        public synchronized boolean isQrOpen() {
            return !activeQrToken.isEmpty() && qrDeadlineNs - System.nanoTime() > 0L;
        }

        public synchronized boolean isIpLockedOut(String remoteIp) {
            long now = System.nanoTime();
            pruneLocked(now);
            if (globalLockoutUntil > now) return true;
            String key = "ip:" + (remoteIp == null ? "unknown" : remoteIp);
            Throttle locked = activeLockouts.get(key);
            if (locked != null && locked.lockedUntil > now) return true;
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
            if (globalLockoutUntil > now) return Long.MAX_VALUE;
            long wait = 0L;
            String ip = remoteIp == null ? "unknown" : remoteIp;
            String id = submittedId == null ? "" : submittedId;
            for (String key : new String[]{"ip:" + ip, "pair:" + ip + "|" + id}) {
                Throttle locked = activeLockouts.get(key);
                if (locked != null && locked.lockedUntil > now) return Long.MAX_VALUE;
                Throttle entry = throttles.get(key);
                if (entry == null) continue;
                if (entry.lockedUntil > now) return Long.MAX_VALUE;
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
            if (pairEntry == null || pairEntry.failures <= 0) return;
            String ipKey = "ip:" + ip;
            if (activeLockouts.containsKey(ipKey)) return;
            Throttle ipEntry = throttles.get(ipKey);
            if (ipEntry != null && ipEntry.lockedUntil == 0L) {
                ipEntry.failures -= pairEntry.failures;
                if (ipEntry.failures <= 0) throttles.remove(ipKey);
            }
        }

        private void pruneLocked(long now) {
            Iterator<Map.Entry<String, Throttle>> lockIt = activeLockouts.entrySet().iterator();
            while (lockIt.hasNext()) {
                if (lockIt.next().getValue().lockedUntil <= now) {
                    lockIt.remove();
                }
            }
            if (throttles.size() < MAX_THROTTLES) return;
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
            if (millis <= 0L) return;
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
