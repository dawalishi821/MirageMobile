package cn.mirage.mobilehelper.sync;

import org.json.JSONObject;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Android-independent TCP listener and incoming transfer dispatcher for Mirage Sync Protocol v2.
 */
public final class SyncServer implements Closeable {
    private static final int MAX_HANDSHAKES = 8;
    private static final int MAX_HANDSHAKES_PER_IP = 3;
    private static final int MAX_SESSIONS_PER_IP = 4;
    private static final int HANDSHAKE_TIMEOUT_MS = 15_000;
    private static final int SESSION_IDLE_TIMEOUT_MS = 180_000;

    public interface Listener {
        default void onPeerConnected(SyncProtocol.PeerInfo peer, String safetyCode) {}
        default void onPeerDisconnected(String deviceId) {}
        default void onPeerDisconnected(SyncHandshake.SyncSession session) {
            if (session != null) {
                onPeerDisconnected(session.remotePeer().deviceId());
            }
        }
        default void onTransferProgress(
                String transferId, long receivedBytes, long totalBytes, String currentPath) {}
        default void onEvent(String message) {}
    }

    private final SyncHandshake.LocalIdentity identity;
    private final SyncTrustStore.Store trustStore;
    private final SyncTrustStore.PairingGate pairingGate;
    private final File stagingRoot;
    private final SyncTransferEngine.ReceiveDelegate receiveDelegate;
    private final Listener listener;

    private final Set<Socket> sockets = new HashSet<>();
    private final Map<Socket, SyncHandshake.SyncSession> activeSessions = new HashMap<>();
    private final Map<String, Integer> handshakesPerIp = new HashMap<>();
    private final Map<String, Integer> activeSessionsPerIp = new HashMap<>();
    private final AtomicInteger handshaking = new AtomicInteger();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            0, 24, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(), runnable -> {
        Thread thread = new Thread(runnable, "mirage-sync-peer");
        thread.setDaemon(true);
        return thread;
    });

    private ServerSocket serverSocket;
    private volatile boolean running;

    public SyncServer(
            SyncHandshake.LocalIdentity identity,
            SyncTrustStore.Store trustStore,
            SyncTrustStore.PairingGate pairingGate,
            File stagingRoot,
            SyncTransferEngine.ReceiveDelegate receiveDelegate,
            Listener listener) {
        this.identity = identity;
        this.trustStore = trustStore;
        this.pairingGate = pairingGate;
        this.stagingRoot = stagingRoot;
        this.receiveDelegate = receiveDelegate;
        this.listener = listener != null ? listener : new Listener() {};
    }

    public void start(int port, boolean loopbackOnly) throws IOException {
        synchronized (this) {
            if (running) {
                throw new IllegalStateException("Sync server already running");
            }
            ServerSocket pending = new ServerSocket();
            try {
                pending.setReuseAddress(true);
                InetAddress bindAddr = InetAddress.getByName(loopbackOnly ? "127.0.0.1" : "0.0.0.0");
                pending.bind(new InetSocketAddress(bindAddr, port), 16);
            } catch (Exception error) {
                try {
                    pending.close();
                } catch (IOException ignored) {
                    // Ignored: best-effort cleanup.
                }
                throw error instanceof IOException io ? io : new IOException(error);
            }
            this.serverSocket = pending;
            this.running = true;
        }
        Thread acceptor = new Thread(this::acceptLoop, "mirage-sync-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public synchronized int port() {
        return serverSocket == null ? 0 : serverSocket.getLocalPort();
    }

    public boolean isRunning() { return running; }

    public SyncTrustStore.PairingGate pairingGate() { return pairingGate; }

    public boolean isSessionStillTrusted(SyncHandshake.SyncSession session) {
        if (session == null) {
            return false;
        }
        SyncProtocol.PeerInfo peer = session.remotePeer();
        return trustStore.isTrusted(peer.deviceId(), peer.fingerprintHex(), session.trustGeneration());
    }

    public void disconnectPeer(String deviceId) {
        if (deviceId == null || deviceId.isEmpty()) {
            return;
        }
        List<SyncHandshake.SyncSession> matching = new ArrayList<>();
        synchronized (this) {
            List<Socket> keys = new ArrayList<>();
            for (Map.Entry<Socket, SyncHandshake.SyncSession> entry : activeSessions.entrySet()) {
                if (deviceId.equals(entry.getValue().remotePeer().deviceId())) {
                    matching.add(entry.getValue());
                    keys.add(entry.getKey());
                }
            }
            for (Socket key : keys) {
                activeSessions.remove(key);
                sockets.remove(key);
            }
        }
        for (SyncHandshake.SyncSession session : matching) {
            session.close();
        }
    }

    private void acceptLoop() {
        while (running) {
            Socket socket = null;
            boolean counted = false;
            String remoteIp = null;
            try {
                socket = serverSocket.accept();
                remoteIp = socket.getInetAddress() != null
                        ? socket.getInetAddress().getHostAddress() : "unknown";
                synchronized (this) {
                    if (!running) {
                        closeQuietly(socket);
                        return;
                    }
                    if (pairingGate.isIpLockedOut(remoteIp)) {
                        closeQuietly(socket);
                        listener.onEvent("Rejected locked-out peer: " + remoteIp);
                        continue;
                    }
                    int ipCount = handshakesPerIp.getOrDefault(remoteIp, 0);
                    int sessionCount = activeSessionsPerIp.getOrDefault(remoteIp, 0);
                    if (ipCount >= MAX_HANDSHAKES_PER_IP
                            || sessionCount >= MAX_SESSIONS_PER_IP
                            || handshaking.get() >= MAX_HANDSHAKES) {
                        closeQuietly(socket);
                        listener.onEvent("Busy; rejected excess handshake from " + remoteIp);
                        continue;
                    }
                    handshaking.incrementAndGet();
                    handshakesPerIp.put(remoteIp, ipCount + 1);
                    counted = true;
                    sockets.add(socket);
                }
                socket.setTcpNoDelay(true);
                socket.setKeepAlive(true);
                final Socket accepted = socket;
                final String peerIp = remoteIp;
                workers.execute(() -> handleConnection(accepted, peerIp));
            } catch (Exception error) {
                if (counted) {
                    handshaking.decrementAndGet();
                    synchronized (this) {
                        releaseHandshakeSlotLocked(remoteIp);
                    }
                }
                if (socket != null) {
                    synchronized (this) { sockets.remove(socket); }
                    closeQuietly(socket);
                }
                if (running) {
                    listener.onEvent(error instanceof RejectedExecutionException
                            ? "Sync connection pool exhausted"
                            : "Accept error: " + error.getMessage());
                }
            }
        }
    }

    private void handleConnection(Socket socket, String remoteIp) {
        boolean inHandshake = true;
        boolean sessionCounted = false;
        SyncHandshake.SyncSession connectedSession = null;
        try (socket) {
            SyncHandshake.SyncSession session = SyncHandshake.handshakeAsServer(
                    socket, remoteIp, identity, trustStore, pairingGate, HANDSHAKE_TIMEOUT_MS);
            boolean acceptedSession = false;
            synchronized (this) {
                inHandshake = false;
                handshaking.decrementAndGet();
                releaseHandshakeSlotLocked(remoteIp);
                int curSessions = activeSessionsPerIp.getOrDefault(remoteIp, 0);
                if (running && curSessions < MAX_SESSIONS_PER_IP) {
                    activeSessions.put(socket, session);
                    activeSessionsPerIp.put(remoteIp, curSessions + 1);
                    sessionCounted = true;
                    acceptedSession = true;
                }
            }
            if (!acceptedSession || !isSessionStillTrusted(session)) {
                session.close();
                return;
            }
            connectedSession = session;
            listener.onPeerConnected(session.remotePeer(), session.safetyCode());

            SyncTransport transport = session.transport();
            socket.setSoTimeout(SESSION_IDLE_TIMEOUT_MS);
            while (running && !socket.isClosed() && isSessionStillTrusted(session)) {
                socket.setSoTimeout(SESSION_IDLE_TIMEOUT_MS);
                SyncTransport.Frame frame = transport.readFrame();
                if (frame.type() == SyncProtocol.TYPE_PING) {
                    JSONObject ping = frame.json();
                    SyncTransferEngine.writeJsonWithWatchdog(
                            socket,
                            transport,
                            SyncProtocol.TYPE_PONG,
                            new JSONObject().put("ts", ping.optLong("ts", System.currentTimeMillis())),
                            5_000,
                            "Timed out sending PONG");
                    continue;
                }
                if (frame.type() == SyncProtocol.TYPE_TRANSFER_OFFER) {
                    SyncProtocol.TransferOffer offer = SyncProtocol.TransferOffer.fromJson(frame.json());
                    if (!isSessionStillTrusted(session)) {
                        SyncProtocol.TransferAccept reject = new SyncProtocol.TransferAccept(
                                offer.transferId(), false, SyncProtocol.ERR_AUTH_FAILED,
                                SyncProtocol.POLICY_REPLACE, List.of());
                        try {
                            SyncTransferEngine.writeJsonWithWatchdog(
                                    socket,
                                    transport,
                                    SyncProtocol.TYPE_TRANSFER_ACCEPT,
                                    reject.toJson(),
                                    2_000,
                                    "Timed out sending auth reject");
                        } catch (Exception ignored) {
                            // Ignored: best-effort persistence or notification.
                        }
                        return;
                    }
                    AtomicBoolean cancelled = new AtomicBoolean();
                    SyncTransferEngine.receiveTransfer(
                            session,
                            offer,
                            stagingRoot,
                            receiveDelegate,
                            () -> running && !socket.isClosed() && isSessionStillTrusted(session),
                            () -> !running || cancelled.get(),
                            (received, total, path) ->
                                    listener.onTransferProgress(offer.transferId(), received, total, path));
                    continue;
                }
                SyncTransferEngine.writeJsonWithWatchdog(
                        socket,
                        transport,
                        SyncProtocol.TYPE_ERROR,
                        new JSONObject()
                                .put("code", SyncProtocol.ERR_PROTOCOL)
                                .put("message", "Unexpected frame 0x" + Integer.toHexString(frame.type() & 0xFF)),
                        2_000,
                        "Timed out sending protocol error");
            }
        } catch (Exception error) {
            if (running) {
                listener.onEvent("Sync peer session ended (" + remoteIp + "): " + error.getMessage());
            }
        } finally {
            synchronized (this) {
                if (inHandshake) {
                    handshaking.decrementAndGet();
                    releaseHandshakeSlotLocked(remoteIp);
                }
                if (sessionCounted) {
                    Integer count = activeSessionsPerIp.get(remoteIp);
                    if (count == null || count <= 1) {
                        activeSessionsPerIp.remove(remoteIp);
                    } else {
                        activeSessionsPerIp.put(remoteIp, count - 1);
                    }
                }
                activeSessions.remove(socket);
                sockets.remove(socket);
            }
            if (connectedSession != null) {
                listener.onPeerDisconnected(connectedSession);
            }
        }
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

    @Override public void close() {
        ServerSocket closingServer;
        List<Socket> closingSockets;
        synchronized (this) {
            running = false;
            closingServer = serverSocket;
            serverSocket = null;
            closingSockets = new ArrayList<>(sockets);
            activeSessions.clear();
            sockets.clear();
            handshakesPerIp.clear();
        }
        if (closingServer != null) {
            try {
                closingServer.close();
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        for (Socket s : closingSockets) {
            closeQuietly(s);
        }
        workers.shutdownNow();
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }
}
