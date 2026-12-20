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
 * Ephemeral P-256 ECDH / SPAKE2-P256 + identity signature + PIN/QR mutual authentication
 * handshake for Mirage Sync Protocol v2.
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
        private final long trustGeneration;
        private final AtomicBoolean closed = new AtomicBoolean();

        SyncSession(
                Socket socket,
                SyncTransport transport,
                LocalIdentity localIdentity,
                SyncProtocol.PeerInfo remotePeer,
                String safetyCode,
                boolean initiatedByLocal) {
            this(socket, transport, localIdentity, remotePeer, safetyCode, initiatedByLocal, 0L);
        }

        SyncSession(
                Socket socket,
                SyncTransport transport,
                LocalIdentity localIdentity,
                SyncProtocol.PeerInfo remotePeer,
                String safetyCode,
                boolean initiatedByLocal,
                long trustGeneration) {
            this.socket = socket;
            this.transport = transport;
            this.localIdentity = localIdentity;
            this.remotePeer = remotePeer;
            this.safetyCode = safetyCode;
            this.initiatedByLocal = initiatedByLocal;
            this.trustGeneration = trustGeneration;
        }

        public Socket socket() { return socket; }
        public SyncTransport transport() { return transport; }
        public LocalIdentity localIdentity() { return localIdentity; }
        public SyncProtocol.PeerInfo remotePeer() { return remotePeer; }
        public String safetyCode() { return safetyCode; }
        public boolean initiatedByLocal() { return initiatedByLocal; }
        public long trustGeneration() { return trustGeneration; }
        public boolean isClosed() { return closed.get() || socket.isClosed(); }

        @Override public void close() {
            closed.set(true);
            try {
                socket.close();
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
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

            final SyncCrypto.SessionKeys keys;
            final byte[] qrPairingKey;

            if (SyncProtocol.AUTH_MODE_PIN.equals(auth.mode())) {
                if (auth.secret() == null || auth.secret().isEmpty()) {
                    throw new AuthException(SyncProtocol.AUTH_STATUS_FAILED, "PIN must not be empty");
                }
                SyncSpake2.Scalar w = SyncSpake2.derivePasswordScalar(auth.secret());
                SyncSpake2.Scalar x = SyncSpake2.randomNonZeroScalar();
                byte[] pA = SyncSpake2.makeClientShare(x, w);
                byte[] clientNonce = SyncCrypto.randomBytes(NONCE_BYTES);
                byte[] rawClientHello = new JSONObject()
                        .put("version", SyncProtocol.VERSION)
                        .put("kex", SyncProtocol.KEX_SPAKE2_P256)
                        .put("pakePub", b64Encode(pA))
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
                String helloStatus = SyncProtocol.optNonNullString(serverHello, "status", "");
                if (!helloStatus.isEmpty() && !SyncProtocol.AUTH_STATUS_OK.equals(helloStatus)) {
                    throw new AuthException(helloStatus, "SPAKE2 pairing rejected: " + helloStatus);
                }
                if (!SyncProtocol.KEX_SPAKE2_P256.equals(SyncProtocol.optNonNullString(serverHello, "kex", ""))) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_VERSION_MISMATCH,
                            "Server does not support SPAKE2-P256");
                }
                byte[] pB = b64Decode(SyncProtocol.optNonNullString(serverHello, "pakePub", ""));
                byte[] serverNonce = b64Decode(SyncProtocol.optNonNullString(serverHello, "serverNonce", ""));
                if (serverNonce.length != NONCE_BYTES) {
                    throw new IOException("Invalid server nonce length");
                }

                byte[] sharedK = SyncSpake2.computeClientSharedPoint(x, w, pB);
                byte[] aad = SyncCrypto.sha256(
                        "MirageSync-v1-hello".getBytes(StandardCharsets.US_ASCII),
                        rawClientHello,
                        serverHelloFrame.payload());
                SyncSpake2.Spake2Keys spakeKeys = SyncSpake2.deriveTranscriptAndKeys(
                        pA, pB, sharedK, w.bigEndianData(), aad);

                byte[] confirmPayload = new JSONObject()
                        .put("confirm", b64Encode(spakeKeys.cA()))
                        .toString()
                        .getBytes(StandardCharsets.UTF_8);
                transport.writePlainFrame(SyncProtocol.TYPE_CLIENT_PAKE_CONFIRM, confirmPayload);

                SyncTransport.Frame serverPakeFrame = transport.readPlainFrame(SyncProtocol.MAX_HANDSHAKE_FRAME);
                if (serverPakeFrame.type() != SyncProtocol.TYPE_SERVER_PAKE_CONFIRM) {
                    throw new IOException("Expected SERVER_PAKE_CONFIRM frame");
                }
                JSONObject serverPake = serverPakeFrame.json();
                String pakeStatus = SyncProtocol.optNonNullString(serverPake, "status", "");
                if (!SyncProtocol.AUTH_STATUS_OK.equals(pakeStatus)) {
                    throw new AuthException(pakeStatus, "SPAKE2 confirmation rejected: " + pakeStatus);
                }
                byte[] serverConfirm = b64Decode(SyncProtocol.optNonNullString(serverPake, "confirm", ""));
                if (!SyncCrypto.constantTimeEquals(serverConfirm, spakeKeys.cB())) {
                    throw new AuthException(SyncProtocol.AUTH_STATUS_FAILED, "Invalid server SPAKE2 confirmation");
                }

                keys = SyncCrypto.deriveSessionKeys(
                        spakeKeys.ke(),
                        clientNonce,
                        serverNonce,
                        rawClientHello,
                        serverHelloFrame.payload(),
                        SyncCrypto.concat(spakeKeys.cA(), spakeKeys.cB()));
                qrPairingKey = null;
            } else {
                KeyPair ephemeral = SyncCrypto.generateP256KeyPair();
                byte[] clientNonce = SyncCrypto.randomBytes(NONCE_BYTES);
                byte[] rawClientHello = new JSONObject()
                        .put("version", SyncProtocol.VERSION)
                        .put("kex", SyncProtocol.KEX_ECDH_P256)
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
                String serverKex = SyncProtocol.optNonNullString(serverHello, "kex", "");
                if (!serverKex.isEmpty() && !SyncProtocol.KEX_ECDH_P256.equals(serverKex)) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_VERSION_MISMATCH,
                            "Unexpected key exchange mode");
                }
                PublicKey serverEphemeral = SyncCrypto.decodeX963(
                        b64Decode(SyncProtocol.optNonNullString(serverHello, "ephemeralPub", "")));
                byte[] serverNonce = b64Decode(SyncProtocol.optNonNullString(serverHello, "serverNonce", ""));
                if (serverNonce.length != NONCE_BYTES) {
                    throw new IOException("Invalid server nonce length");
                }

                byte[] sharedSecret = SyncCrypto.ecdh(ephemeral.getPrivate(), serverEphemeral);
                keys = SyncCrypto.deriveSessionKeys(
                        sharedSecret, clientNonce, serverNonce, rawClientHello, serverHelloFrame.payload());
                if (SyncProtocol.AUTH_MODE_QR.equals(auth.mode())) {
                    qrPairingKey = SyncCrypto.derivePairingKey(auth.secret(), keys.authBinding());
                } else {
                    qrPairingKey = null;
                }
            }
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
                    .put("authMode", auth.mode())
                    .put("maxOfferFrame", SyncProtocol.MAX_OFFER_FRAME);

            if (SyncProtocol.AUTH_MODE_QR.equals(auth.mode())) {
                byte[] proof = SyncCrypto.computeClientPairingProof(
                        qrPairingKey, keys.authBinding(), localFp);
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

            final long sessionTrustGeneration;
            if (SyncProtocol.AUTH_MODE_TRUSTED.equals(auth.mode())) {
                SyncTrustStore.TrustedPeerEntry trustedEntry = trustStore.findWithGeneration(serverPeer.deviceId());
                if (trustedEntry == null) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "Server is not trusted");
                }
                SyncTrustStore.TrustedPeer trusted = trustedEntry.peer();
                if (!SyncCrypto.constantTimeEquals(
                        trusted.fingerprintHex(), serverPeer.fingerprintHex())) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_FAILED, "Untrusted peer identity key");
                }
                boolean updated = updateTrustedPeerMetadata(
                        trustStore, serverPeer, trusted, trustedEntry.generation(), remoteHost, remotePort, 0);
                if (!updated) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "Server trust revoked");
                }
                sessionTrustGeneration = trustedEntry.generation();
            } else if (SyncProtocol.AUTH_MODE_PIN.equals(auth.mode())) {
                sessionTrustGeneration = saveNewlyPairedPeer(trustStore, serverPeer, remoteHost, remotePort, 0);
            } else {
                String proofText = SyncProtocol.optNonNullString(serverAuth, "pairingProof", "");
                if (proofText.isEmpty()) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_FAILED, "Missing server pairing proof");
                }
                byte[] serverProof = b64Decode(proofText);
                byte[] expectedServerProof = SyncCrypto.computeServerPairingProof(
                        qrPairingKey, keys.authBinding(), serverPeer.fingerprintHex());
                if (!SyncCrypto.constantTimeEquals(serverProof, expectedServerProof)) {
                    throw new AuthException(
                            SyncProtocol.AUTH_STATUS_FAILED, "Invalid server pairing proof");
                }
                sessionTrustGeneration = saveNewlyPairedPeer(trustStore, serverPeer, remoteHost, remotePort, 0);
            }

            socket.setSoTimeout(0);
            return new SyncSession(
                    socket, transport, local, serverPeer, keys.safetyCode(), true, sessionTrustGeneration);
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
                rejectPlainServerHello(transport, SyncProtocol.AUTH_STATUS_VERSION_MISMATCH);
                throw new AuthException(
                        SyncProtocol.AUTH_STATUS_VERSION_MISMATCH,
                        "Protocol version mismatch");
            }
            String kexMode = SyncProtocol.optNonNullString(clientHello, "kex", SyncProtocol.KEX_ECDH_P256);
            final SyncCrypto.SessionKeys keys;
            if (SyncProtocol.KEX_SPAKE2_P256.equals(kexMode)) {
                keys = performServerSpake2(transport, clientHelloFrame, clientHello, remoteIp, gate);
            } else if (SyncProtocol.KEX_ECDH_P256.equals(kexMode)) {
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
                        .put("kex", SyncProtocol.KEX_ECDH_P256)
                        .put("ephemeralPub", b64Encode(SyncCrypto.encodeX963(serverEphemeral.getPublic())))
                        .put("serverNonce", b64Encode(serverNonce))
                        .toString()
                        .getBytes(StandardCharsets.UTF_8);
                transport.writePlainFrame(SyncProtocol.TYPE_SERVER_HELLO, rawServerHello);

                byte[] sharedSecret = SyncCrypto.ecdh(serverEphemeral.getPrivate(), clientEphemeral);
                keys = SyncCrypto.deriveSessionKeys(
                        sharedSecret, clientNonce, serverNonce, clientHelloFrame.payload(), rawServerHello);
            } else {
                throw new IOException("Unsupported key exchange mode: " + kexMode);
            }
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
                String submittedId = SyncProtocol.optNonNullString(clientAuth, "deviceId", "");
                SyncTrustStore.VerifyStatus failStatus =
                        gate.recordTrustedAuthFailure(remoteIp, submittedId);
                String wireStatus = failStatus == SyncTrustStore.VerifyStatus.LOCKED_OUT
                        ? SyncProtocol.AUTH_STATUS_LOCKED_OUT : SyncProtocol.AUTH_STATUS_FAILED;
                sendAuthRejection(transport, wireStatus, "Invalid peer identity signature");
                throw new AuthException(wireStatus, "Invalid peer identity signature");
            }

            String authMode = SyncProtocol.optNonNullString(clientAuth, "authMode", "");
            byte[] derivedQrPairingKey = null;
            SyncTrustStore.TrustedPeerEntry trustedEntryForUpdate = null;

            if (SyncProtocol.KEX_SPAKE2_P256.equals(kexMode)) {
                if (!SyncProtocol.AUTH_MODE_PIN.equals(authMode)) {
                    sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_FAILED, "SPAKE2 only permits PIN pairing");
                    throw new AuthException(SyncProtocol.AUTH_STATUS_FAILED, "SPAKE2 only permits PIN pairing");
                }
            } else if (SyncProtocol.AUTH_MODE_PIN.equals(authMode)) {
                sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_VERSION_MISMATCH, "PIN pairing requires SPAKE2");
                throw new AuthException(SyncProtocol.AUTH_STATUS_VERSION_MISMATCH, "PIN pairing requires SPAKE2");
            } else if (SyncProtocol.AUTH_MODE_TRUSTED.equals(authMode)) {
                if (gate.isIpLockedOut(remoteIp)) {
                    sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_LOCKED_OUT, "Source temporarily locked");
                    throw new AuthException(SyncProtocol.AUTH_STATUS_LOCKED_OUT, "Source temporarily locked");
                }
                SyncTrustStore.TrustedPeerEntry knownEntry = trustStore.findWithGeneration(clientPeer.deviceId());
                if (knownEntry == null) {
                    sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "Pairing required");
                    throw new AuthException(SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "Pairing required");
                }
                SyncTrustStore.TrustedPeer known = knownEntry.peer();
                if (!SyncCrypto.constantTimeEquals(known.fingerprintHex(), clientPeer.fingerprintHex())) {
                    SyncTrustStore.VerifyStatus failStatus =
                            gate.recordTrustedAuthFailure(remoteIp, clientPeer.deviceId());
                    String wireStatus = failStatus == SyncTrustStore.VerifyStatus.LOCKED_OUT
                            ? SyncProtocol.AUTH_STATUS_LOCKED_OUT : SyncProtocol.AUTH_STATUS_FAILED;
                    sendAuthRejection(transport, wireStatus, "Untrusted peer identity key");
                    throw new AuthException(wireStatus, "Untrusted peer identity key");
                }
                gate.clearThrottle(remoteIp, clientPeer.deviceId());
                trustedEntryForUpdate = knownEntry;
            } else if (SyncProtocol.AUTH_MODE_QR.equals(authMode)) {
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
                derivedQrPairingKey = keyHolder[0];
            } else {
                sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_FAILED, "Unsupported authMode");
                throw new AuthException(SyncProtocol.AUTH_STATUS_FAILED, "Unsupported authMode");
            }

            String candidateIp = (remoteIp == null || "unknown".equals(remoteIp)) ? "" : remoteIp;
            final long sessionTrustGeneration;
            if (trustedEntryForUpdate != null) {
                boolean updated = updateTrustedPeerMetadata(
                        trustStore,
                        clientPeer,
                        trustedEntryForUpdate.peer(),
                        trustedEntryForUpdate.generation(),
                        candidateIp,
                        0,
                        SyncProtocol.DEFAULT_PORT);
                if (!updated) {
                    sendAuthRejection(transport, SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "Trust revoked");
                    throw new AuthException(SyncProtocol.AUTH_STATUS_PIN_REQUIRED, "Trust revoked");
                }
                sessionTrustGeneration = trustedEntryForUpdate.generation();
            } else {
                sessionTrustGeneration = saveNewlyPairedPeer(
                        trustStore, clientPeer, candidateIp, 0, SyncProtocol.DEFAULT_PORT);
            }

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
                    .put("identitySig", b64Encode(serverSig))
                    .put("maxOfferFrame", SyncProtocol.MAX_OFFER_FRAME);
            if (derivedQrPairingKey != null) {
                byte[] serverProof = SyncCrypto.computeServerPairingProof(
                        derivedQrPairingKey, keys.authBinding(), localFp);
                serverAuth.put("pairingProof", b64Encode(serverProof));
            }
            transport.writeJson(SyncProtocol.TYPE_SERVER_AUTH, serverAuth);
            socket.setSoTimeout(0);
            return new SyncSession(
                    socket, transport, local, clientPeer, keys.safetyCode(), false, sessionTrustGeneration);
        } catch (AuthException error) {
            throw error;
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("Server handshake failed: " + error.getMessage(), error);
        }
    }

    private static SyncCrypto.SessionKeys performServerSpake2(
            SyncTransport transport,
            SyncTransport.Frame clientHelloFrame,
            JSONObject clientHello,
            String remoteIp,
            SyncTrustStore.PairingGate gate) throws Exception {
        byte[] pA = b64Decode(SyncProtocol.optNonNullString(clientHello, "pakePub", ""));
        byte[] clientNonce = b64Decode(SyncProtocol.optNonNullString(clientHello, "clientNonce", ""));
        if (clientNonce.length != NONCE_BYTES) {
            throw new IOException("Invalid client nonce length");
        }

        SyncTrustStore.Spake2PinBeginResult begin = gate.beginSpake2Pin(remoteIp);
        if (begin.status() != SyncTrustStore.VerifyStatus.OK) {
            String wireStatus = begin.status() == SyncTrustStore.VerifyStatus.LOCKED_OUT
                    ? SyncProtocol.AUTH_STATUS_LOCKED_OUT
                    : SyncProtocol.AUTH_STATUS_PIN_REQUIRED;
            rejectPlainServerHello(transport, wireStatus);
            throw new AuthException(wireStatus, "SPAKE2 pairing unavailable: " + wireStatus);
        }

        boolean attemptCompleted = false;
        try {
            SyncSpake2.Scalar w = SyncSpake2.derivePasswordScalar(begin.pin());
            SyncSpake2.Scalar y = SyncSpake2.randomNonZeroScalar();
            byte[] pB = SyncSpake2.makeServerShare(y, w);
            byte[] serverNonce = SyncCrypto.randomBytes(NONCE_BYTES);
            byte[] fallbackRandomK = SyncCrypto.randomBytes(65);
            SyncSpake2.ServerSharedPointResult serverK = SyncSpake2.computeServerSharedPointConstantTime(
                    y, w, pA, fallbackRandomK);

            byte[] rawServerHello = new JSONObject()
                    .put("version", SyncProtocol.VERSION)
                    .put("status", SyncProtocol.AUTH_STATUS_OK)
                    .put("kex", SyncProtocol.KEX_SPAKE2_P256)
                    .put("pakePub", b64Encode(pB))
                    .put("serverNonce", b64Encode(serverNonce))
                    .toString()
                    .getBytes(StandardCharsets.UTF_8);
            transport.writePlainFrame(SyncProtocol.TYPE_SERVER_HELLO, rawServerHello);

            byte[] aad = SyncCrypto.sha256(
                    "MirageSync-v1-hello".getBytes(StandardCharsets.US_ASCII),
                    clientHelloFrame.payload(),
                    rawServerHello);
            SyncSpake2.Spake2Keys spakeKeys = SyncSpake2.deriveTranscriptAndKeys(
                    pA, pB, serverK.sharedK(), w.bigEndianData(), aad);

            SyncTransport.Frame confirmFrame = transport.readPlainFrame(SyncProtocol.MAX_HANDSHAKE_FRAME);
            byte[] submittedConfirm = null;
            if (confirmFrame.type() == SyncProtocol.TYPE_CLIENT_PAKE_CONFIRM) {
                try {
                    String b64 = SyncProtocol.optNonNullString(confirmFrame.json(), "confirm", "");
                    if (!b64.isEmpty()) {
                        submittedConfirm = Base64.getDecoder().decode(b64);
                    }
                } catch (IllegalArgumentException ignored) {
                    submittedConfirm = null;
                }
            }
            final byte[] finalSubmittedConfirm = submittedConfirm;
            attemptCompleted = true;
            SyncTrustStore.VerifyStatus verifyStatus = gate.completeSpake2Pin(
                    begin.attemptId(),
                    remoteIp,
                    "spake2:" + (remoteIp == null ? "unknown" : remoteIp),
                    begin.generation(),
                    () -> finalSubmittedConfirm != null
                            && SyncCrypto.constantTimeEquals(finalSubmittedConfirm, spakeKeys.cA())
                            && !serverK.invalidShare());

            if (verifyStatus != SyncTrustStore.VerifyStatus.OK) {
                String wireStatus = switch (verifyStatus) {
                    case PIN_REQUIRED -> SyncProtocol.AUTH_STATUS_PIN_REQUIRED;
                    case LOCKED_OUT -> SyncProtocol.AUTH_STATUS_LOCKED_OUT;
                    default -> SyncProtocol.AUTH_STATUS_FAILED;
                };
                try {
                    byte[] rejectPayload = new JSONObject()
                            .put("status", wireStatus)
                            .toString()
                            .getBytes(StandardCharsets.UTF_8);
                    transport.writePlainFrame(SyncProtocol.TYPE_SERVER_PAKE_CONFIRM, rejectPayload);
                } catch (IOException | JSONException ignored) {
                    // Ignored: optional platform or media state transition failed.
                }
                throw new AuthException(wireStatus, "SPAKE2 pairing rejected: " + wireStatus);
            }

            byte[] okPayload = new JSONObject()
                    .put("status", SyncProtocol.AUTH_STATUS_OK)
                    .put("confirm", b64Encode(spakeKeys.cB()))
                    .toString()
                    .getBytes(StandardCharsets.UTF_8);
            transport.writePlainFrame(SyncProtocol.TYPE_SERVER_PAKE_CONFIRM, okPayload);

            return SyncCrypto.deriveSessionKeys(
                    spakeKeys.ke(),
                    clientNonce,
                    serverNonce,
                    clientHelloFrame.payload(),
                    rawServerHello,
                    SyncCrypto.concat(spakeKeys.cA(), spakeKeys.cB()));
        } finally {
            if (!attemptCompleted) {
                gate.abandonSpake2Attempt(begin.attemptId());
            }
        }
    }

    private static void rejectPlainServerHello(SyncTransport transport, String status) {
        try {
            byte[] payload = new JSONObject()
                    .put("version", SyncProtocol.VERSION)
                    .put("status", status)
                    .toString()
                    .getBytes(StandardCharsets.UTF_8);
            transport.writePlainFrame(SyncProtocol.TYPE_SERVER_HELLO, payload);
        } catch (IOException | JSONException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
    }

    private static long saveNewlyPairedPeer(
            SyncTrustStore.Store trustStore,
            SyncProtocol.PeerInfo peer,
            String host,
            int port,
            int defaultPortIfUnknown) throws Exception {
        SyncTrustStore.TrustedPeer existing = trustStore.find(peer.deviceId());
        SyncTrustStore.TrustedPeer merged = buildMergedTrustedPeer(
                peer, existing, host, port, defaultPortIfUnknown);
        return trustStore.saveTrustedPeer(merged);
    }

    private static boolean updateTrustedPeerMetadata(
            SyncTrustStore.Store trustStore,
            SyncProtocol.PeerInfo peer,
            SyncTrustStore.TrustedPeer existing,
            long expectedGeneration,
            String host,
            int port,
            int defaultPortIfUnknown) throws Exception {
        SyncTrustStore.TrustedPeer merged = buildMergedTrustedPeer(
                peer, existing, host, port, defaultPortIfUnknown);
        return trustStore.updateIfTrusted(merged, existing.fingerprintHex(), expectedGeneration);
    }

    private static SyncTrustStore.TrustedPeer buildMergedTrustedPeer(
            SyncProtocol.PeerInfo peer,
            SyncTrustStore.TrustedPeer existing,
            String host,
            int port,
            int defaultPortIfUnknown) {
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
        return new SyncTrustStore.TrustedPeer(
                peer.deviceId(),
                peer.deviceName(),
                peer.platform(),
                peer.fingerprintHex(),
                pairedAt,
                resolvedHost,
                resolvedPort,
                resolvedCaps);
    }

    private static void sendAuthRejection(SyncTransport transport, String status, String message) {
        try {
            transport.writeJson(SyncProtocol.TYPE_SERVER_AUTH, new JSONObject()
                    .put("status", status)
                    .put("message", message));
        } catch (IOException | JSONException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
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
        int rawMaxOffer = auth.optInt("maxOfferFrame", SyncProtocol.MAX_ENCRYPTED_FRAME);
        int maxOfferFrame = rawMaxOffer >= 4096
                ? Math.min(rawMaxOffer, SyncProtocol.MAX_OFFER_FRAME)
                : SyncProtocol.MAX_ENCRYPTED_FRAME;
        return new SyncProtocol.PeerInfo(
                deviceId,
                SyncProtocol.optNonNullString(auth, "deviceName", "Mirage"),
                SyncProtocol.optNonNullString(auth, "platform", ""),
                SyncProtocol.optNonNullString(auth, "appVersion", ""),
                SyncProtocol.parseCapabilities(auth.optJSONArray("capabilities")),
                fp,
                maxOfferFrame);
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
