package cn.mirage.mobilehelper.sync;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ephemeral P-256 ECDH + identity signature + PIN/QR mutual authentication handshake
 * for Mirage Sync Protocol v1.
 */
public final class SyncHandshake {
    private static final int NONCE_BYTES = 32;

    private SyncHandshake() {}

    public record LocalIdentity(
            String deviceId,
            String deviceName,
            String platform,
            String appVersion,
            List<String> capabilities,
            KeyPair keyPair) {

        public byte[] publicKeyX963() throws GeneralSecurityException {
            return SyncCrypto.encodeX963(keyPair.getPublic());
        }

        public String fingerprintHex() throws GeneralSecurityException {
            return SyncCrypto.fingerprintHex(publicKeyX963());
        }
    }

    public static final class ClientAuthConfig {
        private final String mode;
        private final String secret;
        private final String expectedServerDeviceId;
        private final String expectedServerFingerprint;

        private ClientAuthConfig(
                String mode,
                String secret,
                String expectedServerDeviceId,
                String expectedServerFingerprint) {
            this.mode = mode;
            this.secret = secret;
            this.expectedServerDeviceId = expectedServerDeviceId;
            this.expectedServerFingerprint = expectedServerFingerprint == null
                    ? null : expectedServerFingerprint.toLowerCase(Locale.ROOT);
        }

        public static ClientAuthConfig trusted(
                String expectedServerDeviceId, String expectedServerFingerprint) {
            return new ClientAuthConfig(
                    SyncProtocol.AUTH_MODE_TRUSTED, null,
                    expectedServerDeviceId, expectedServerFingerprint);
        }

        public static ClientAuthConfig pin(String pin) {
            if (pin == null || pin.isEmpty()) {
                throw new IllegalArgumentException("PIN must not be empty");
            }
            return new ClientAuthConfig(SyncProtocol.AUTH_MODE_PIN, pin, null, null);
        }

        public static ClientAuthConfig qr(String token, String expectedServerFingerprint) {
            if (token == null || token.isEmpty() || !SyncCrypto.isHexSha256(
                    expectedServerFingerprint == null ? "" : expectedServerFingerprint.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("QR auth requires token and valid server fingerprint");
            }
            return new ClientAuthConfig(
                    SyncProtocol.AUTH_MODE_QR, token, null, expectedServerFingerprint);
        }

        public String mode() { return mode; }
        public String secret() { return secret; }
        public String expectedServerDeviceId() { return expectedServerDeviceId; }
        public String expectedServerFingerprint() { return expectedServerFingerprint; }
    }

    public static final class AuthException extends IOException {
        private final String status;

        public AuthException(String status, String message) {
            super(message);
            this.status = status == null ? SyncProtocol.AUTH_STATUS_FAILED : status;
        }

        public String status() { return status; }
    }

    public static final class SyncSession implements Closeable {
        private final Socket socket;
        private final SyncTransport transport;
        private final LocalIdentity localIdentity;
        private final SyncProtocol.PeerInfo remotePeer;
        private final String safetyCode;
        private final boolean initiatedByLocal;
        private final AtomicBoolean closed = new AtomicBoolean();

        SyncSession(
                Socket socket,
                SyncTransport transport,
                LocalIdentity localIdentity,
                SyncProtocol.PeerInfo remotePeer,
                String safetyCode,
                boolean initiatedByLocal) {
            this.socket = socket;
            this.transport = transport;
            this.localIdentity = localIdentity;
            this.remotePeer = remotePeer;
            this.safetyCode = safetyCode;
            this.initiatedByLocal = initiatedByLocal;
        }

        public Socket socket() { return socket; }
        public SyncTransport transport() { return transport; }
        public LocalIdentity localIdentity() { return localIdentity; }
        public SyncProtocol.PeerInfo remotePeer() { return remotePeer; }
        public String safetyCode() { return safetyCode; }
        public boolean initiatedByLocal() { return initiatedByLocal; }
        public boolean isClosed() { return closed.get() || socket.isClosed(); }

        @Override public void close() {
            closed.set(true);
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    public static SyncSession handshakeAsClient(
            Socket socket,
            LocalIdentity local,
            ClientAuthConfig auth,
            SyncTrustStore.Store trustStore,
            int timeoutMs) throws IOException {
        return handshakeAsClient(socket, local, auth, trustStore, timeoutMs, "", 0);
    }

    public static SyncSession handshakeAsClient(
            Socket socket,
            LocalIdentity local,
            ClientAuthConfig auth,
            SyncTrustStore.Store trustStore,
            int timeoutMs,
            String remoteHost,
            int remotePort) throws IOException {
        if (socket == null || local == null || auth == null || trustStore == null) {
            throw new IllegalArgumentException("Handshake arguments must not be null");
        }
        try {
            socket.setSoTimeout(timeoutMs);
            SyncTransport transport = new SyncTransport(socket.getInputStream(), socket.getOutputStream());
            transport.exchangeMagic();

            KeyPair ephemeral = SyncCrypto.generateP256KeyPair();
            byte[] clientNonce = SyncCrypto.randomBytes(NONCE_BYTES);
            byte[] rawClientHello = new JSONObject()
                    .put("version", SyncProtocol.VERSION)
                    .put("ephemeralPub", b64Encode(SyncCrypto.encodeX963(ephemeral.getPublic())))
                    .put("clientNonce", b64Encode(clientNonce))
                    .toString()
                    .getBytes(StandardCharsets.UTF_8);
            transport.writePlainFrame(SyncProtocol.TYPE_CLIENT_HELLO, rawClientHello);

            SyncTransport.Frame serverHelloFrame = transport.readPlainFrame(SyncProtocol.MAX_HANDSHAKE_FRAME);
            if (serverHelloFrame.type() != SyncProtocol.TYPE_SERVER_HELLO) {
                throw new IOException("Expected SERVER_HELLO frame");
            }
            JSONObject serverHello = serverHelloFrame.json();
            if (serverHello.optInt("version", -1) != SyncProtocol.VERSION) {
                throw new AuthException(
                        SyncProtocol.AUTH_STATUS_VERSION_MISMATCH,
                        "Protocol version mismatch");
            }
            PublicKey serverEphemeral = SyncCrypto.decodeX963(
                    b64Decode(SyncProtocol.optNonNullString(serverHello, "ephemeralPub", "")));
            byte[] serverNonce = b64Decode(SyncProtocol.optNonNullString(serverHello, "serverNonce", ""));
            if (serverNonce.length != NONCE_BYTES) {
                throw new IOException("Invalid server nonce length");
            }

            byte[] sharedSecret = SyncCrypto.ecdh(ephemeral.getPrivate(), serverEphemeral);
            SyncCrypto.SessionKeys keys = SyncCrypto.deriveSessionKeys(
                    sharedSecret, clientNonce, serverNonce, rawClientHello, serverHelloFrame.payload());
            transport.enableEncryption(keys.c2sKey(), keys.s2cKey());

            byte[] localPubX963 = local.publicKeyX963();
            String localFp = SyncCrypto.fingerprintHex(localPubX963);
            byte[] clientSig = SyncCrypto.signDer(
                    local.keyPair().getPrivate(),
                    SyncCrypto.clientIdentityMessage(keys.authBinding(), local.deviceId()));

            JSONObject clientAuth = new JSONObject()
                    .put("deviceId", local.deviceId())
                    .put("deviceName", local.deviceName())
                    .put("platform", local.platform())
                    .put("appVersion", local.appVersion())
                    .put("capabilities", new JSONArray(local.capabilities()))
                    .put("identityPub", b64Encode(localPubX963))
                    .put("identitySig", b64Encode(clientSig))
                    .put("authMode", auth.mode());

            byte[] pairingKey = null;
            if (!SyncProtocol.AUTH_MODE_TRUSTED.equals(auth.mode())) {
                pairingKey = SyncCrypto.derivePairingKey(auth.secret(), keys.authBinding());
                byte[] proof = SyncCrypto.computeClientPairingProof(
                        pairingKey, keys.authBinding(), localFp);
                clientAuth.put("pairingProof", b64Encode(proof));
            }
            transport.writeJson(SyncProtocol.TYPE_CLIENT_AUTH, clientAuth);

            SyncTransport.Frame serverAuthFrame = transport.readFrameExpecting(SyncProtocol.TYPE_SERVER_AUTH);
            JSONObject serverAuth = serverAuthFrame.json();
            String status = SyncProtocol.optNonNullString(serverAuth, "status", "");
            if (!SyncProtocol.AUTH_STATUS_OK.equals(status)) {
                throw new AuthException(status,
                        SyncProtocol.optNonNullString(serverAuth, "message", "Authentication rejected: " + status));
            }

            SyncProtocol.PeerInfo serverPeer = parseAndVerifyPeer(
                    serverAuth,
                    SyncCrypto.serverIdentityMessage(keys.authBinding(),
                            SyncProtocol.optNonNullString(serverAuth, "deviceId", "")));

            if (auth.expectedServerDeviceId() != null && !auth.expectedServerDeviceId().isEmpty()
                    && !auth.expectedServerDeviceId().equals(serverPeer.deviceId())) {
                throw new AuthException(SyncProtocol.AUTH_STATUS_FAILED, "Server device ID mismatch");
            }
            if (auth.expectedServerFingerprint() != null && !auth.expectedServerFingerprint().isEmpty()
                    && !SyncCrypto.constantTimeEquals(auth.expectedServerFingerprint(), serverPeer.fingerprintHex())) {
                throw new AuthException(SyncProtocol.AUTH_STATUS_FAILED, "Server fingerprint mismatch");
            }

            if (SyncProtocol.AUTH_MODE_TRUSTED.equals(auth.mode())) {
                SyncTrustStore.TrustedPeer trusted = trustStore.find(serverPeer.deviceId());
                if (trusted == null) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "Server is not trusted");
                }
                if (!SyncCrypto.constantTimeEquals(
                        trusted.fingerprintHex(), serverPeer.fingerprintHex())) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_FAILED, "Untrusted peer identity key");
                }
                saveTrustedPeer(trustStore, serverPeer, remoteHost, remotePort, 0);
            } else {
                String proofText = SyncProtocol.optNonNullString(serverAuth, "pairingProof", "");
                if (proofText.isEmpty()) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_FAILED, "Missing server pairing proof");
                }
                byte[] serverProof = b64Decode(proofText);
                byte[] expectedServerProof = SyncCrypto.computeServerPairingProof(
                        pairingKey, keys.authBinding(), serverPeer.fingerprintHex());
                if (!SyncCrypto.constantTimeEquals(serverProof, expectedServerProof)) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_FAILED, "Invalid server pairing proof");
                }
                saveTrustedPeer(trustStore, serverPeer, remoteHost, remotePort, 0);
            }

            socket.setSoTimeout(0);
            return new SyncSession(socket, transport, local, serverPeer, keys.safetyCode(), true);
        } catch (AuthException error) {
            throw error;
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("Client handshake failed: " + error.getMessage(), error);
        }
    }

    public static SyncSession handshakeAsServer(
            Socket socket,
            String remoteIp,
            LocalIdentity local,
            SyncTrustStore.Store trustStore,
            SyncTrustStore.PairingGate gate,
            int timeoutMs) throws IOException {
        if (socket == null || local == null || trustStore == null || gate == null) {
            throw new IllegalArgumentException("Handshake arguments must not be null");
        }
        try {
            socket.setSoTimeout(timeoutMs);
            if (gate.isIpLockedOut(remoteIp)) {
                throw new AuthException(SyncProtocol.AUTH_STATUS_LOCKED_OUT, "Source temporarily locked");
            }
            SyncTransport transport = new SyncTransport(socket.getInputStream(), socket.getOutputStream());
            transport.exchangeMagic();

            SyncTransport.Frame clientHelloFrame = transport.readPlainFrame(SyncProtocol.MAX_HANDSHAKE_FRAME);
            if (clientHelloFrame.type() != SyncProtocol.TYPE_CLIENT_HELLO) {
                throw new IOException("Expected CLIENT_HELLO frame");
            }
            JSONObject clientHello = clientHelloFrame.json();
            if (clientHello.optInt("version", -1) != SyncProtocol.VERSION) {
                throw new AuthException(
                        SyncProtocol.AUTH_STATUS_VERSION_MISMATCH,
                        "Protocol version mismatch");
            }
            PublicKey clientEphemeral = SyncCrypto.decodeX963(
                    b64Decode(SyncProtocol.optNonNullString(clientHello, "ephemeralPub", "")));
            byte[] clientNonce = b64Decode(SyncProtocol.optNonNullString(clientHello, "clientNonce", ""));
            if (clientNonce.length != NONCE_BYTES) {
                throw new IOException("Invalid client nonce length");
            }

            KeyPair serverEphemeral = SyncCrypto.generateP256KeyPair();
            byte[] serverNonce = SyncCrypto.randomBytes(NONCE_BYTES);
            byte[] rawServerHello = new JSONObject()
                    .put("version", SyncProtocol.VERSION)
                    .put("ephemeralPub", b64Encode(SyncCrypto.encodeX963(serverEphemeral.getPublic())))
                    .put("serverNonce", b64Encode(serverNonce))
                    .toString()
                    .getBytes(StandardCharsets.UTF_8);
            transport.writePlainFrame(SyncProtocol.TYPE_SERVER_HELLO, rawServerHello);

            byte[] sharedSecret = SyncCrypto.ecdh(serverEphemeral.getPrivate(), clientEphemeral);
            SyncCrypto.SessionKeys keys = SyncCrypto.deriveSessionKeys(
                    sharedSecret, clientNonce, serverNonce, clientHelloFrame.payload(), rawServerHello);
            transport.enableEncryption(keys.s2cKey(), keys.c2sKey());

            SyncTransport.Frame clientAuthFrame = transport.readFrameExpecting(SyncProtocol.TYPE_CLIENT_AUTH);
            JSONObject clientAuth = clientAuthFrame.json();
            final SyncProtocol.PeerInfo clientPeer;
            try {
                clientPeer = parseAndVerifyPeer(
                        clientAuth,
                        SyncCrypto.clientIdentityMessage(keys.authBinding(),
                                SyncProtocol.optNonNullString(clientAuth, "deviceId", "")));
            } catch (Exception invalidIdentity) {
                sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_FAILED, "Invalid peer identity signature");
                throw new AuthException(SyncProtocol.AUTH_STATUS_FAILED, "Invalid peer identity signature");
            }

            String authMode = SyncProtocol.optNonNullString(clientAuth, "authMode", "");
            byte[] derivedPairingKey = null;

            if (SyncProtocol.AUTH_MODE_TRUSTED.equals(authMode)) {
                if (gate.isIpLockedOut(remoteIp)) {
                    sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_LOCKED_OUT, "Source temporarily locked");
                    throw new AuthException(SyncProtocol.AUTH_STATUS_LOCKED_OUT, "Source temporarily locked");
                }
                SyncTrustStore.TrustedPeer known = trustStore.find(clientPeer.deviceId());
                if (known == null) {
                    sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "Pairing required");
                    throw new AuthException(SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "Pairing required");
                }
                if (!SyncCrypto.constantTimeEquals(known.fingerprintHex(), clientPeer.fingerprintHex())) {
                    SyncTrustStore.VerifyStatus failStatus =
                            gate.recordTrustedAuthFailure(remoteIp, clientPeer.deviceId());
                    String wireStatus = failStatus == SyncTrustStore.VerifyStatus.LOCKED_OUT
                            ? SyncProtocol.AUTH_STATUS_LOCKED_OUT : SyncProtocol.AUTH_STATUS_FAILED;
                    sendAuthRejection(transport, wireStatus, "Untrusted peer identity key");
                    throw new AuthException(wireStatus, "Untrusted peer identity key");
                }
                gate.clearThrottle(remoteIp, clientPeer.deviceId());
            } else if (SyncProtocol.AUTH_MODE_PIN.equals(authMode)
                    || SyncProtocol.AUTH_MODE_QR.equals(authMode)) {
                final byte[] submittedProof;
                try {
                    submittedProof = b64Decode(SyncProtocol.optNonNullString(clientAuth, "pairingProof", ""));
                } catch (IllegalArgumentException badProof) {
                    sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_FAILED, "Malformed pairing proof");
                    throw new AuthException(SyncProtocol.AUTH_STATUS_FAILED, "Malformed pairing proof");
                }
                final byte[][] keyHolder = new byte[1][];
                SyncTrustStore.VerifyStatus status = gate.verifyAndConsume(
                        remoteIp, clientPeer.deviceId(), authMode, secret -> {
                            byte[] candidateKey = SyncCrypto.derivePairingKey(secret, keys.authBinding());
                            byte[] expectedProof = SyncCrypto.computeClientPairingProof(
                                    candidateKey, keys.authBinding(), clientPeer.fingerprintHex());
                            if (!SyncCrypto.constantTimeEquals(expectedProof, submittedProof)) {
                                return false;
                            }
                            keyHolder[0] = candidateKey;
                            return true;
                        });
                if (status != SyncTrustStore.VerifyStatus.OK) {
                    String wireStatus = switch (status) {
                        case PIN_REQUIRED -> SyncProtocol.AUTH_STATUS_PIN_REQUIRED;
                        case LOCKED_OUT -> SyncProtocol.AUTH_STATUS_LOCKED_OUT;
                        default -> SyncProtocol.AUTH_STATUS_FAILED;
                    };
                    sendAuthRejection(transport, wireStatus, "Pairing rejected: " + wireStatus);
                    throw new AuthException(wireStatus, "Pairing rejected: " + wireStatus);
                }
                derivedPairingKey = keyHolder[0];
            } else {
                sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_FAILED, "Unsupported authMode");
                throw new AuthException(SyncProtocol.AUTH_STATUS_FAILED, "Unsupported authMode");
            }

            String candidateIp = (remoteIp == null || "unknown".equals(remoteIp)) ? "" : remoteIp;
            saveTrustedPeer(
                    trustStore, clientPeer, candidateIp, 0, SyncProtocol.DEFAULT_PORT);

            byte[] localPubX963 = local.publicKeyX963();
            String localFp = SyncCrypto.fingerprintHex(localPubX963);
            byte[] serverSig = SyncCrypto.signDer(
                    local.keyPair().getPrivate(),
                    SyncCrypto.serverIdentityMessage(keys.authBinding(), local.deviceId()));

            JSONObject serverAuth = new JSONObject()
                    .put("status", SyncProtocol.AUTH_STATUS_OK)
                    .put("deviceId", local.deviceId())
                    .put("deviceName", local.deviceName())
                    .put("platform", local.platform())
                    .put("appVersion", local.appVersion())
                    .put("capabilities", new JSONArray(local.capabilities()))
                    .put("identityPub", b64Encode(localPubX963))
                    .put("identitySig", b64Encode(serverSig));
            if (derivedPairingKey != null) {
                byte[] serverProof = SyncCrypto.computeServerPairingProof(
                        derivedPairingKey, keys.authBinding(), localFp);
                serverAuth.put("pairingProof", b64Encode(serverProof));
            }
            transport.writeJson(SyncProtocol.TYPE_SERVER_AUTH, serverAuth);
            socket.setSoTimeout(0);
            return new SyncSession(socket, transport, local, clientPeer, keys.safetyCode(), false);
        } catch (AuthException error) {
            throw error;
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("Server handshake failed: " + error.getMessage(), error);
        }
    }

    private static void saveTrustedPeer(
            SyncTrustStore.Store trustStore,
            SyncProtocol.PeerInfo peer,
            String host,
            int port,
            int defaultPortIfUnknown) throws Exception {
        SyncTrustStore.TrustedPeer existing = trustStore.find(peer.deviceId());
        String trimmedHost = host == null ? "" : host.trim();
        String resolvedHost;
        if (!trimmedHost.isEmpty()) {
            String prevHost = existing != null ? existing.lastHost() : "";
            if ("127.0.0.1".equals(trimmedHost)
                    && !prevHost.isEmpty()
                    && !"127.0.0.1".equals(prevHost)) {
                resolvedHost = prevHost;
            } else {
                resolvedHost = trimmedHost;
            }
        } else {
            resolvedHost = existing != null ? existing.lastHost() : "";
        }

        int resolvedPort;
        if (port >= 1 && port <= 65535) {
            resolvedPort = port;
        } else if (existing != null && existing.lastPort() > 0) {
            resolvedPort = existing.lastPort();
        } else if (!resolvedHost.isEmpty() && defaultPortIfUnknown > 0) {
            resolvedPort = defaultPortIfUnknown;
        } else {
            resolvedPort = 0;
        }

        List<String> resolvedCaps = !peer.capabilities().isEmpty()
                ? peer.capabilities()
                : (existing != null ? existing.capabilities() : List.of());
        long pairedAt = existing != null ? existing.pairedAtMs() : System.currentTimeMillis();
        trustStore.save(new SyncTrustStore.TrustedPeer(
                peer.deviceId(),
                peer.deviceName(),
                peer.platform(),
                peer.fingerprintHex(),
                pairedAt,
                resolvedHost,
                resolvedPort,
                resolvedCaps));
    }

    private static void sendAuthRejection(SyncTransport transport, String status, String message) {
        try {
            transport.writeJson(SyncProtocol.TYPE_SERVER_AUTH, new JSONObject()
                    .put("status", status)
                    .put("message", message));
        } catch (IOException | JSONException ignored) {}
    }

    private static SyncProtocol.PeerInfo parseAndVerifyPeer(JSONObject auth, byte[] signedMessage)
            throws GeneralSecurityException, IOException {
        String deviceId = SyncProtocol.optNonNullString(auth, "deviceId", "");
        if (!SyncProtocol.isValidDeviceId(deviceId)) {
            throw new IOException("Invalid peer deviceId");
        }
        byte[] pubX963 = b64Decode(SyncProtocol.optNonNullString(auth, "identityPub", ""));
        byte[] sig = b64Decode(SyncProtocol.optNonNullString(auth, "identitySig", ""));
        PublicKey pub = SyncCrypto.decodeX963(pubX963);
        if (!SyncCrypto.verifyDer(pub, signedMessage, sig)) {
            throw new GeneralSecurityException("Peer identity signature verification failed");
        }
        String fp = SyncCrypto.fingerprintHex(pubX963);
        return new SyncProtocol.PeerInfo(
                deviceId,
                SyncProtocol.optNonNullString(auth, "deviceName", "Mirage"),
                SyncProtocol.optNonNullString(auth, "platform", ""),
                SyncProtocol.optNonNullString(auth, "appVersion", ""),
                SyncProtocol.parseCapabilities(auth.optJSONArray("capabilities")),
                fp);
    }

    private static String b64Encode(byte[] data) {
        return Base64.getEncoder().encodeToString(data);
    }

    private static byte[] b64Decode(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("Empty base64 field");
        }
        return Base64.getDecoder().decode(text);
    }
}
