package cn.mirage.mobilehelper.protocol;

import cn.mirage.mobilehelper.AppLocale;

import org.json.JSONObject;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import javax.crypto.Cipher;

/** Android-independent TCP pairing server. No official APK code is included. */
public final class PairingServer implements Closeable {
    private static final int MAX_HANDSHAKES = 6;
    private static final int MAX_HANDSHAKES_PER_IP = 2;
    private static final int HANDSHAKE_TIMEOUT_MS = 5_000;
    private static final long HANDSHAKE_TOTAL_TIMEOUT_MS = 20_000L;
    private static final int MAX_THROTTLE_ENTRIES = 256;
    private static final int MAX_LOCKOUT_ENTRIES = 1024;
    private static final int BACKOFF_START_FAILURES = 6;
    private static final int LOCKOUT_FAILURES = 12;
    private static final int DECRYPT_LOCKOUT_FAILURES = 3;
    private static final int GLOBAL_AUTH_FAILURE_LIMIT = 48;
    private static final long LOCKOUT_NANOS = TimeUnit.MINUTES.toNanos(10);
    private static final long MIN_FAILURE_DELAY_MS = 60L;

    private static final class AuthThrottle {
        int failures;
        long nextAllowedAt;
        long lockedUntil;
    }

    public interface PinStore {
        String get(String identifier);
        default String getOrThrow(String identifier) throws Exception { return get(identifier); }
        void save(String identifier, String pin) throws Exception;
        void remove(String identifier) throws Exception;
        default void remember(Device device) {}
    }

    public interface Listener {
        void event(String message);
    }

    public static final class Device {
        public final String identifier;
        public final String name;
        public final String address;
        public final String mpkgVersion;
        public final int width;
        public final int height;

        Device(String identifier, String address, JSONObject request) {
            this.identifier = identifier;
            this.address = address;
            String userName = sanitizeDisplay(optNonNullString(request, "deviceUserName", ""), 64);
            String modelName = sanitizeDisplay(optNonNullString(request, "name", ""), 64);
            this.name = !userName.isEmpty() ? userName : !modelName.isEmpty() ? modelName : "Android";
            String version = sanitizeDisplay(optNonNullString(request, "mpkgVersion", ""), 32);
            this.mpkgVersion = version.isEmpty() ? AppLocale.tr("未知", "Unknown") : version;
            this.width = request.optInt("displayWidth");
            this.height = request.optInt("displayHeight");
        }

        private static String optNonNullString(JSONObject object, String key, String fallback) {
            return object.has(key) && !object.isNull(key) ? object.optString(key, fallback) : fallback;
        }

        private static String sanitizeDisplay(String raw, int maxCodePoints) {
            if (raw == null || raw.isEmpty()) {
                return "";
            }
            StringBuilder clean = new StringBuilder(Math.min(raw.length(), maxCodePoints));
            int count = 0;
            boolean lastSpace = false;
            for (int i = 0; i < raw.length() && count < maxCodePoints;) {
                int cp = raw.codePointAt(i);
                i += Character.charCount(cp);
                if (cp < 0x20 || cp == 0x7F
                        || (cp >= 0x80 && cp <= 0x9F)
                        || (cp >= 0x202A && cp <= 0x202E)
                        || (cp >= 0x2066 && cp <= 0x2069)
                        || cp == 0x200E || cp == 0x200F
                        || (cp <= 0xFFFF && Character.isSurrogate((char) cp))) {
                    continue;
                }
                if (Character.isWhitespace(cp)) {
                    if (clean.length() > 0 && !lastSpace) {
                        clean.append(' ');
                        count++;
                        lastSpace = true;
                    }
                    continue;
                }
                clean.appendCodePoint(cp);
                count++;
                lastSpace = false;
            }
            return clean.toString().trim();
        }
    }

    private final KeyPair identity;
    private final PinStore pins;
    private final Listener listener;
    private final Object pinStoreLock = new Object();
    private final Set<Socket> sockets = new HashSet<>();
    private final AtomicInteger handshaking = new AtomicInteger();

    private static final class Session {
        final Socket socket;
        final byte[] key;
        final byte[] iv;
        final AtomicBoolean sending = new AtomicBoolean();
        Session(Socket socket, byte[] key, byte[] iv) {
            this.socket = socket;
            this.key = key;
            this.iv = iv;
        }
    }

    private final Map<String, Session> activeSockets = new HashMap<>();
    private final Map<String, Device> devices = new HashMap<>();
    private final Map<String, Integer> handshakesPerIp = new HashMap<>();
    private final Map<String, AuthThrottle> authThrottles = new LinkedHashMap<>(32, 0.75f, true);
    private final Map<String, AuthThrottle> activeLockouts = new HashMap<>();
    private long globalLockoutUntil;
    private long globalFailureWindowStart;
    private int globalAuthFailures;
    private final ThreadPoolExecutor clients = new ThreadPoolExecutor(0, 24, 30,
            TimeUnit.SECONDS, new SynchronousQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "mirage-pair-client");
                thread.setDaemon(true);
                return thread;
            });
    private ServerSocket server;
    private volatile boolean running;
    private volatile boolean loopbackOnly;
    private String pin = "";
    private long pairingDeadline;
    private int failedAttempts;
    private int authEpoch;

    public PairingServer(KeyPair identity, PinStore pins, Listener listener) {
        this.identity = identity;
        this.pins = pins;
        this.listener = listener;
    }

    public void start(int port) throws Exception {
        start(port, false);
    }

    public void start(int port, boolean loopbackOnly) throws Exception {
        synchronized (this) {
            if (running) {
                throw new IllegalStateException(AppLocale.tr("配对服务已启动", "Pairing server is already running"));
            }
            ServerSocket pending = new ServerSocket();
            try {
                pending.setReuseAddress(true);
                InetAddress bindAddr = InetAddress.getByName(loopbackOnly ? "127.0.0.1" : "0.0.0.0");
                pending.bind(new InetSocketAddress(bindAddr, port), 8);
            } catch (Exception error) {
                pending.close();
                throw error;
            }
            server = pending;
            this.loopbackOnly = loopbackOnly;
            running = true;
            updatePinStateLocked();
        }
        listener.event(AppLocale.tr("已开启新配对，PIN 有效期 10 分钟", "New pairing started; PIN valid for 10 minutes"));
        Thread acceptor = new Thread(this::acceptLoop, "mirage-pair-listener");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public boolean isLoopbackOnly() { return loopbackOnly; }

    public void rotatePin() {
        boolean rotated;
        synchronized (this) {
            rotated = running;
            if (rotated) {
                updatePinStateLocked();
                globalAuthFailures = 0;
                globalFailureWindowStart = 0L;
                globalLockoutUntil = 0L;
            }
        }
        if (rotated) {
            listener.event(AppLocale.tr("已开启新配对，PIN 有效期 10 分钟", "New pairing started; PIN valid for 10 minutes"));
        }
    }

    private void updatePinStateLocked() {
        String next;
        SecureRandom random = new SecureRandom();
        do {
            next = String.format(Locale.ROOT, "%04d", random.nextInt(10000));
        } while (next.equals(pin));
        pin = next;
        pairingDeadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
        failedAttempts = 0;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private boolean isIpLockedOutLocked(String remoteIp, long now) {
        pruneThrottlesLocked(now);
        if (globalLockoutUntil > now) {
            return true;
        }
        String ipKey = "ip:" + remoteIp;
        AuthThrottle locked = activeLockouts.get(ipKey);
        if (locked != null && locked.lockedUntil > now) {
            return true;
        }
        AuthThrottle entry = authThrottles.get(ipKey);
        return entry != null && entry.lockedUntil > now;
    }

    private long checkAuthThrottleLocked(String remoteIp, String submittedId, long now) {
        pruneThrottlesLocked(now);
        if (globalLockoutUntil > now) {
            return Long.MAX_VALUE;
        }
        long waitNanos = 0L;
        for (String key : new String[]{"ip:" + remoteIp, "pair:" + remoteIp + "|" + submittedId}) {
            AuthThrottle locked = activeLockouts.get(key);
            if (locked != null && locked.lockedUntil > now) {
                return Long.MAX_VALUE;
            }
            AuthThrottle entry = authThrottles.get(key);
            if (entry == null) {
                continue;
            }
            if (entry.lockedUntil > now) {
                return Long.MAX_VALUE;
            }
            if (entry.nextAllowedAt > now) {
                waitNanos = Math.max(waitNanos, entry.nextAllowedAt - now);
            }
        }
        return waitNanos;
    }

    private boolean recordAuthFailureLocked(
            String remoteIp, String submittedId, long now, boolean countForPairing, boolean decryptFailure) {
        pruneThrottlesLocked(now);
        boolean lockedOut = false;
        final int weight = decryptFailure ? (LOCKOUT_FAILURES / DECRYPT_LOCKOUT_FAILURES) : 1;

        // Global sliding-window cap protects stored 4-digit PINs against distributed/multi-IP brute-force.
        if (globalFailureWindowStart == 0L || now - globalFailureWindowStart >= LOCKOUT_NANOS) {
            globalFailureWindowStart = now;
            globalAuthFailures = 0;
        }
        globalAuthFailures += weight;
        if (globalAuthFailures >= GLOBAL_AUTH_FAILURE_LIMIT) {
            globalLockoutUntil = now + LOCKOUT_NANOS;
            lockedOut = true;
        }

        for (String key : new String[]{"ip:" + remoteIp, "pair:" + remoteIp + "|" + submittedId}) {
            AuthThrottle entry = activeLockouts.get(key);
            if (entry == null) {
                entry = authThrottles.computeIfAbsent(key, ignored -> new AuthThrottle());
            }
            if (entry.lockedUntil > 0L && entry.lockedUntil <= now) {
                entry.failures = 0;
                entry.lockedUntil = 0L;
                activeLockouts.remove(key);
            }
            entry.failures += weight;
            if (entry.failures >= LOCKOUT_FAILURES) {
                entry.lockedUntil = now + LOCKOUT_NANOS;
                authThrottles.remove(key);
                if (activeLockouts.size() < MAX_LOCKOUT_ENTRIES) {
                    activeLockouts.put(key, entry);
                } else {
                    // Fail CLOSED on lockout-table saturation: never silently drop lockouts!
                    globalLockoutUntil = now + LOCKOUT_NANOS;
                }
                lockedOut = true;
            } else if (entry.failures >= BACKOFF_START_FAILURES) {
                int shift = Math.min(entry.failures - BACKOFF_START_FAILURES, 4);
                long delayMs = Math.min(500L, 50L << shift);
                entry.nextAllowedAt = now + TimeUnit.MILLISECONDS.toNanos(delayMs);
            }
        }
        if (countForPairing && isPairingOpen()) {
            failedAttempts += weight;
            if (failedAttempts >= LOCKOUT_FAILURES) {
                pairingDeadline = 0;
            }
        }
        return lockedOut;
    }

    private void clearAuthThrottleLocked(String remoteIp, String submittedId) {
        // Clear this (remoteIp, submittedId) pair's throttle, and subtract ONLY failures
        // accumulated by this exact (remoteIp, submittedId) pair from the same remoteIp bucket.
        // Prevents both cross-ID erasure and cross-IP erasure, and never clears an active lockout.
        AuthThrottle pairEntry = authThrottles.remove("pair:" + remoteIp + "|" + submittedId);
        if (pairEntry == null || pairEntry.failures <= 0) {
            return;
        }
        String ipKey = "ip:" + remoteIp;
        if (activeLockouts.containsKey(ipKey)) {
            return;
        }
        AuthThrottle ipEntry = authThrottles.get(ipKey);
        if (ipEntry != null && ipEntry.lockedUntil == 0L) {
            ipEntry.failures -= pairEntry.failures;
            if (ipEntry.failures <= 0) {
                authThrottles.remove(ipKey);
            }
        }
    }

    private void pruneThrottlesLocked(long now) {
        Iterator<Map.Entry<String, AuthThrottle>> lockIt = activeLockouts.entrySet().iterator();
        while (lockIt.hasNext()) {
            if (lockIt.next().getValue().lockedUntil <= now) {
                lockIt.remove();
            }
        }
        if (authThrottles.size() < MAX_THROTTLE_ENTRIES) {
            return;
        }
        Iterator<Map.Entry<String, AuthThrottle>> it = authThrottles.entrySet().iterator();
        while (it.hasNext() && authThrottles.size() >= MAX_THROTTLE_ENTRIES) {
            AuthThrottle e = it.next().getValue();
            if ((e.lockedUntil == 0L || e.lockedUntil <= now) && e.nextAllowedAt <= now) {
                it.remove();
            }
        }
        Iterator<Map.Entry<String, AuthThrottle>> oldest = authThrottles.entrySet().iterator();
        while (oldest.hasNext() && authThrottles.size() >= MAX_THROTTLE_ENTRIES) {
            AuthThrottle e = oldest.next().getValue();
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

    public synchronized String pin() { return pin; }
    public synchronized boolean isPairingOpen() {
        return running && pairingDeadline - System.nanoTime() > 0;
    }
    public boolean isRunning() { return running; }
    public synchronized int port() { return server == null ? 0 : server.getLocalPort(); }
    public synchronized List<Device> devices() { return new ArrayList<>(devices.values()); }

    public synchronized boolean isConnected(String identifier) {
        return activeSockets.containsKey(identifier);
    }
    public synchronized boolean hasConnectedDevice() { return !activeSockets.isEmpty(); }

    public void forget(String identifier) throws Exception {
        Session session;
        synchronized (pinStoreLock) {
            String currentPin = pin();
            boolean usesCurrentPin;
            try {
                usesCurrentPin = currentPin.equals(pins.getOrThrow(identifier));
            } catch (Exception unreadable) {
                // Fail closed: close open pairing window if stored PIN could not be verified.
                usesCurrentPin = true;
            }
            pins.remove(identifier);
            synchronized (this) {
                authEpoch++;
                if (usesCurrentPin && currentPin.equals(pin)) {
                    pairingDeadline = 0;
                }
                session = activeSockets.remove(identifier);
                devices.remove(identifier);
            }
        }
        if (session != null) {
            closeSocket(session.socket);
        }
    }

    public void sendMPKG(String identifier, File file, String title, int packageVersion,
                         BooleanSupplier cancelled, MobileUpload.Progress progress) throws Exception {
        Session session;
        synchronized (this) {
            session = activeSockets.get(identifier);
            if (session == null) {
                throw new IOException(
                        AppLocale.tr("目标设备尚未连接，请打开官方 App", "Target device is not connected; open the official app"));
            }
            Device device = devices.get(identifier);
            if (!device.mpkgVersion.matches("PKGM\\d{4}")
                    || packageVersion > Integer.parseInt(device.mpkgVersion.substring(4))) {
                throw new IOException(AppLocale.tr(
                        "此 MPKG 版本高于目标官方 App 支持的版本，请更新官方 App",
                        "This MPKG version exceeds what the official app supports; please update it"));
            }
            if (!session.sending.compareAndSet(false, true)) {
                throw new IOException(AppLocale.tr("该设备已有传输任务", "This device already has an active transfer"));
            }
        }
        try {
            MobileUpload.send(session.socket, session.key, session.iv, file, title, cancelled, progress);
        } finally {
            session.sending.set(false);
        }
    }

    public void cancelTransfer(String identifier) {
        Session session;
        synchronized (this) {
            session = activeSockets.get(identifier);
            if (session == null || !session.sending.get()) {
                return;
            }
            activeSockets.remove(identifier);
            devices.remove(identifier);
        }
        closeSocket(session.socket);
    }

    private static boolean isLoopbackIp(String remoteIp) {
        return "127.0.0.1".equals(remoteIp) || "::1".equals(remoteIp) || "0:0:0:0:0:0:0:1".equals(remoteIp);
    }

    private void releaseHandshakeSlotLocked(String remoteIp) {
        if (remoteIp == null) {
            return;
        }
        Integer count = handshakesPerIp.get(remoteIp);
        if (count == null || count <= 1) {
            handshakesPerIp.remove(remoteIp);
        } else {
            handshakesPerIp.put(remoteIp, count - 1);
        }
    }

    private void acceptLoop() {
        while (running) {
            Socket socket = null;
            boolean countedHandshake = false;
            String acceptedIp = null;
            try {
                socket = server.accept();
                final String remoteIp = socket.getInetAddress() != null
                        ? socket.getInetAddress().getHostAddress() : "unknown";
                final boolean loopback = isLoopbackIp(remoteIp);
                synchronized (this) {
                    if (!running) {
                        closeSocket(socket);
                        return;
                    }
                    // Pre-RSA IP lockout & per-IP concurrency guard: reject locked or flooding peers
                    // BEFORE executing any hardware RSA-2048 decryptions. Reserve 1 slot for loopback.
                    if (isIpLockedOutLocked(remoteIp, System.nanoTime())) {
                        closeSocket(socket);
                        listener.event(AppLocale.tr("已拒绝被锁定来源的新连接", "Rejected connection from locked source"));
                        continue;
                    }
                    int ipCount = handshakesPerIp.getOrDefault(remoteIp, 0);
                    int maxGlobal = loopback ? MAX_HANDSHAKES : (MAX_HANDSHAKES - 1);
                    if (ipCount >= MAX_HANDSHAKES_PER_IP || handshaking.get() >= maxGlobal) {
                        closeSocket(socket);
                        listener.event(
                                AppLocale.tr("连接繁忙，已拒绝多余的未认证连接", "Busy; rejected extra unauthenticated connection"));
                        continue;
                    }
                    handshaking.incrementAndGet();
                    handshakesPerIp.put(remoteIp, ipCount + 1);
                    countedHandshake = true;
                    acceptedIp = remoteIp;
                    sockets.add(socket);
                }
                socket.setTcpNoDelay(true);
                socket.setKeepAlive(true);
                socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
                Socket accepted = socket;
                String peerIp = acceptedIp;
                clients.execute(() -> handle(accepted, peerIp));
            } catch (Exception error) {
                if (countedHandshake) {
                    handshaking.decrementAndGet();
                    synchronized (this) {
                        releaseHandshakeSlotLocked(acceptedIp);
                    }
                }
                if (socket != null) {
                    synchronized (this) { sockets.remove(socket); }
                    closeSocket(socket);
                }
                if (running) {
                    listener.event(error instanceof RejectedExecutionException
                            ? AppLocale.tr("连接池已满，已拒绝新连接", "Connection pool full; rejected new connection")
                            : AppLocale.tr("连接未接入：", "Connection failed: ") + error.getClass().getSimpleName());
                }
            }
        }
    }

    private static boolean validIdentifier(String value) {
        if (value.isEmpty() || value.length() > 128) {
            return false;
        }
        for (int i = 0; i < value.length();) {
            int cp = value.codePointAt(i);
            if (cp < 0x20 || cp == 0x7F || (cp <= 0xFFFF && Character.isSurrogate((char) cp))) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    private static void applyRemainingTimeout(Socket socket, long deadlineNs) throws IOException {
        long remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
        if (remainMs <= 0L) {
            throw new java.net.SocketTimeoutException(AppLocale.tr("握手超时", "Handshake timed out"));
        }
        socket.setSoTimeout((int) Math.min(HANDSHAKE_TIMEOUT_MS, remainMs));
    }

    private static void padFailureDelay(long attemptStartNs) {
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - attemptStartNs);
        long padMs = MIN_FAILURE_DELAY_MS - elapsedMs;
        if (padMs > 0L) {
            sleepUninterruptibly(padMs);
        }
    }

    private void handle(Socket socket, String remoteIp) {
        String identifier = null;
        boolean inHandshake = true;
        final long handshakeDeadlineNs = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(HANDSHAKE_TOTAL_TIMEOUT_MS);
        String submittedId = "";
        try {
            listener.event(AppLocale.tr("收到 TCP 连接：", "Incoming TCP connection: ") + remoteIp);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            final byte[] iv;
            final byte[] aesKey;
            final long keyExchangeStartNs = System.nanoTime();
            try {
                applyRemainingTimeout(socket, handshakeDeadlineNs);
                PairingProtocol.writePublicKey(out, (RSAPublicKey) identity.getPublic());
                applyRemainingTimeout(socket, handshakeDeadlineNs);
                byte[] idData = PairingProtocol.rsaDecrypt(
                        PairingProtocol.readFrame(in, PairingProtocol.MAX_COMMAND), identity.getPrivate());
                String candidateId = new String(idData, StandardCharsets.UTF_8);
                if (!validIdentifier(candidateId)) {
                    throw new IllegalArgumentException(AppLocale.tr("无效设备标识", "Invalid device identifier"));
                }
                submittedId = candidateId;
                applyRemainingTimeout(socket, handshakeDeadlineNs);
                iv = PairingProtocol.rsaDecrypt(
                        PairingProtocol.readFrame(in, PairingProtocol.MAX_COMMAND), identity.getPrivate());
                applyRemainingTimeout(socket, handshakeDeadlineNs);
                aesKey = PairingProtocol.rsaDecrypt(
                        PairingProtocol.readFrame(in, PairingProtocol.MAX_COMMAND), identity.getPrivate());
                if (iv.length != 16 || aesKey.length != 32) {
                    throw new IllegalArgumentException(AppLocale.tr("无效会话密钥长度", "Invalid session key length"));
                }
            } catch (Exception prePinError) {
                synchronized (this) {
                    recordAuthFailureLocked(remoteIp, submittedId, System.nanoTime(), false, true);
                }
                padFailureDelay(keyExchangeStartNs);
                throw prePinError;
            }
            listener.event(
                    AppLocale.tr("密钥交换完成，等待官方 App 提交 PIN", "Key exchange complete; waiting for PIN from official app"));

            boolean authenticated = false;
            for (int attempt = 0; running && attempt < 8; attempt++) {
                long waitNanos;
                synchronized (this) {
                    if (!running) {
                        return;
                    }
                    waitNanos = checkAuthThrottleLocked(remoteIp, submittedId, System.nanoTime());
                }
                if (waitNanos == Long.MAX_VALUE) {
                    sleepUninterruptibly(MIN_FAILURE_DELAY_MS);
                    listener.event(
                            AppLocale.tr("认证失败次数过多，已暂时锁定该来源", "Too many failed attempts; source temporarily locked"));
                    return;
                }
                if (waitNanos > 0L) {
                    sleepUninterruptibly(Math.min(10_000L, TimeUnit.NANOSECONDS.toMillis(waitNanos) + 1L));
                }
                final byte[] encrypted;
                try {
                    applyRemainingTimeout(socket, handshakeDeadlineNs);
                    encrypted = PairingProtocol.readFrame(in, PairingProtocol.MAX_COMMAND);
                } catch (java.net.SocketTimeoutException timeoutError) {
                    synchronized (this) {
                        recordAuthFailureLocked(remoteIp, submittedId, System.nanoTime(), false, true);
                    }
                    throw timeoutError;
                }
                final long attemptStartNs = System.nanoTime();
                final JSONObject request;
                try {
                    request = new JSONObject(new String(
                            PairingProtocol.aes(encrypted, aesKey, iv, Cipher.DECRYPT_MODE), StandardCharsets.UTF_8));
                } catch (Exception decryptOrJsonError) {
                    synchronized (this) {
                        recordAuthFailureLocked(remoteIp, submittedId, System.nanoTime(), false, true);
                    }
                    padFailureDelay(attemptStartNs);
                    throw decryptOrJsonError;
                }
                String status;
                Device device = null;
                boolean lockedOut = false;
                boolean closePairingWindow = false;
                int expectedEpoch;
                synchronized (pinStoreLock) {
                    String storedPin = null;
                    boolean pinLookupFailed = false;
                    try {
                        storedPin = pins.getOrThrow(submittedId);
                    } catch (Exception e) {
                        pinLookupFailed = true;
                    }
                    String submitted = request.has("pin") && !request.isNull("pin")
                            ? request.optString("pin", "") : "";
                    boolean savePin = false;
                    synchronized (this) {
                        if (!running) {
                            return;
                        }
                        expectedEpoch = authEpoch;
                        if (request.optInt("version", -1) != PairingProtocol.VERSION) {
                            status = "AuthFailedVersion";
                            lockedOut = recordAuthFailureLocked(
                                    remoteIp, submittedId, System.nanoTime(), false, false);
                        } else if (pinLookupFailed) {
                            status = "AuthFailed";
                        } else {
                            boolean currentPin = isPairingOpen() && constantTimeEquals(pin, submitted);
                            boolean knownPin = constantTimeEquals(storedPin, submitted);
                            if (currentPin || knownPin) {
                                status = "AuthOK";
                                savePin = !knownPin;
                                closePairingWindow = currentPin && !knownPin;
                                clearAuthThrottleLocked(remoteIp, submittedId);
                            } else {
                                status = "AuthFailed";
                                lockedOut = recordAuthFailureLocked(
                                        remoteIp, submittedId, System.nanoTime(), storedPin == null, false);
                            }
                        }
                    }
                    if ("AuthOK".equals(status)) {
                        device = new Device(submittedId, remoteIp, request);
                        // Persist PIN BEFORE closing the pairing window so a transient KeyStore write
                        // failure never burns the active PIN.
                        if (savePin) {
                            pins.save(submittedId, submitted);
                        }
                        pins.remember(device);
                        synchronized (this) {
                            if (!running || expectedEpoch != authEpoch) {
                                return;
                            }
                            if (closePairingWindow) {
                                pairingDeadline = 0;
                            }
                        }
                    }
                }
                if (!"AuthOK".equals(status)) {
                    padFailureDelay(attemptStartNs);
                }
                // Write and flush AuthOK BEFORE publishing activeSockets so upload threads can never
                // interleave beginUpload frames with the handshake reply on the same OutputStream.
                byte[] response = new JSONObject().put("status", status).toString().getBytes(StandardCharsets.UTF_8);
                PairingProtocol.writeFrame(out,
                        PairingProtocol.aes(response, aesKey, iv, Cipher.ENCRYPT_MODE));
                out.flush();
                if (!"AuthOK".equals(status)) {
                    listener.event(status.equals("AuthFailedVersion")
                            ? AppLocale.tr("协议版本不匹配，需要版本 4", "Protocol version mismatch; version 4 required")
                            : lockedOut
                                    ? AppLocale.tr(
                                    "PIN 多次错误，已暂时锁定该来源", "Too many wrong PINs; source temporarily locked")
                                    : AppLocale.tr(
                                    "PIN 未通过，请检查输入或重新生成 PIN", "Incorrect PIN; check input or generate a new PIN"));
                    if (lockedOut) {
                        return;
                    }
                    continue;
                }
                Session previous = null;
                synchronized (this) {
                    if (!running || expectedEpoch != authEpoch) {
                        return;
                    }
                    identifier = submittedId;
                    previous = activeSockets.put(identifier, new Session(socket, aesKey, iv));
                    devices.put(identifier, device);
                    releaseHandshakeSlotLocked(remoteIp);
                    inHandshake = false;
                    handshaking.decrementAndGet();
                }
                if (previous != null && previous.socket != socket) {
                    closeSocket(previous.socket);
                }
                listener.event(
                        AppLocale.tr("配对成功，官方 App 已连接（AuthOK）", "Pairing succeeded; official app connected (AuthOK)"));
                authenticated = true;
                break;
            }
            if (authenticated) {
                socket.setSoTimeout(0);
                byte[] buffer = new byte[4096];
                while (running && in.read(buffer) >= 0) {
                    // Mirage keeps the authenticated connection open for later uploads.
                }
            }
        } catch (Exception error) {
            if (running && !socket.isClosed()) {
                listener.event(AppLocale.tr("连接结束：", "Connection closed: ") + error.getClass().getSimpleName());
            }
        } finally {
            if (inHandshake) {
                handshaking.decrementAndGet();
            }
            boolean disconnected = false;
            synchronized (this) {
                if (inHandshake) {
                    releaseHandshakeSlotLocked(remoteIp);
                }
                sockets.remove(socket);
                Session active = activeSockets.get(identifier);
                if (active != null && active.socket == socket) {
                    activeSockets.remove(identifier);
                    devices.remove(identifier);
                    disconnected = true;
                }
            }
            closeSocket(socket);
            if (disconnected && running) {
                listener.event(AppLocale.tr(
                        "官方 App 已断开，已保存的设备可重新连接",
                        "Official app disconnected; saved devices can reconnect"));
            }
        }
    }

    @Override public void close() {
        ServerSocket closingServer;
        List<Socket> closingSockets;
        synchronized (this) {
            running = false;
            pairingDeadline = 0;
            closingServer = server;
            server = null;
            closingSockets = new ArrayList<>(sockets);
            sockets.clear();
            activeSockets.clear();
            devices.clear();
            handshakesPerIp.clear();
        }
        if (closingServer != null) {
            try {
                closingServer.close();
            } catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        for (Socket socket : closingSockets) {
            closeSocket(socket);
        }
        clients.shutdownNow();
    }

    private static void closeSocket(Socket socket) {
        try {
            socket.close();
        } catch (Exception ignored) {
            // Ignored: best-effort cleanup.
        }
    }
}
