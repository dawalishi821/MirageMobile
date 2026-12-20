package cn.mirage.mobilehelper;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import cn.mirage.mobilehelper.sync.SyncCrypto;
import cn.mirage.mobilehelper.sync.SyncHandshake;
import cn.mirage.mobilehelper.sync.SyncProtocol;
import cn.mirage.mobilehelper.sync.SyncTrustStore;
import cn.mirage.scene.SceneEngineSupport;

/**
 * Hardware-backed Android identity keypair & trusted peer store for Mirage Sync Protocol v2.
 * Encrypts both the local P-256 private key and the trusted peer table using {@link KeyStoreCipher}.
 */
final class SyncIdentityStore implements SyncTrustStore.Store {
    private static final String TAG = "SyncIdentityStore";
    private static final String DIR_NAME = "mirage-peer-sync";
    private static final String IDENTITY_FILE = "identity.json";
    private static final String KEY_FILE = "identity-key.enc.json";
    private static final String TRUST_FILE = "trusted-peers.enc.json";
    private static final String KEYSTORE_ALIAS = "mirage.peer_sync.identity.v1";
    private static final byte[] KEY_AAD = "mirage-peer-sync-key-v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TRUST_AAD = "mirage-peer-sync-trust-v1".getBytes(StandardCharsets.UTF_8);
    private static final Map<String, SharedState> SHARED_BY_DIR = new LinkedHashMap<>();

    private static final class SharedState {
        String cachedDeviceId;
        KeyPair cachedKeyPair;
        Map<String, SyncTrustStore.TrustedPeer> cachedPeers;
        Map<String, Long> cachedGenerations;
        long nextGeneration = 1L;
    }

    private final Context appContext;
    private final File storeDir;
    private final SharedState state;

    SyncIdentityStore(Context context) {
        this.appContext = context.getApplicationContext();
        this.storeDir = new File(appContext.getFilesDir(), DIR_NAME);
        String key;
        try {
            key = storeDir.getCanonicalPath();
        } catch (IOException ignored) {
            key = storeDir.getAbsolutePath();
        }
        synchronized (SHARED_BY_DIR) {
            state = SHARED_BY_DIR.computeIfAbsent(key, k -> new SharedState());
        }
    }

    String deviceId() {
        synchronized (state) {
            if (state.cachedDeviceId != null && SyncProtocol.isValidDeviceId(state.cachedDeviceId)) {
                return state.cachedDeviceId;
            }
            File file = new File(storeDir, IDENTITY_FILE);
            if (file.isFile()) {
                try {
                    String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                    JSONObject json = new JSONObject(raw);
                    String loaded = SyncProtocol.optNonNullString(json, "deviceId", "").trim();
                    if (SyncProtocol.isValidDeviceId(loaded)) {
                        state.cachedDeviceId = loaded;
                        return state.cachedDeviceId;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to read device identity file", e);
                }
            }
            return rotateDeviceIdLocked();
        }
    }

    private String rotateDeviceIdLocked() {
        String created = UUID.randomUUID().toString().toLowerCase(Locale.ROOT);
        File file = new File(storeDir, IDENTITY_FILE);
        try {
            JSONObject obj = new JSONObject().put("deviceId", created);
            writeBytesAtomic(file, obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "Failed to persist rotated device identity", e);
        }
        state.cachedDeviceId = created;
        return created;
    }

    KeyPair keyPair() throws Exception {
        synchronized (state) {
            if (state.cachedKeyPair != null) {
                return state.cachedKeyPair;
            }
            File file = new File(storeDir, KEY_FILE);
            if (file.isFile()) {
                byte[] plain = readEncryptedFile(file, KEY_AAD);
                JSONObject json = new JSONObject(new String(plain, StandardCharsets.UTF_8));
                byte[] pkcs8 = Base64.getDecoder().decode(json.getString("pkcs8"));
                byte[] x509 = Base64.getDecoder().decode(json.getString("x509"));
                state.cachedKeyPair = SyncCrypto.keyPairFromPkcs8AndX509(pkcs8, x509);
                return state.cachedKeyPair;
            }
            KeyPair generated = SyncCrypto.generateP256KeyPair();
            JSONObject payload = new JSONObject()
                    .put("pkcs8", Base64.getEncoder().encodeToString(generated.getPrivate().getEncoded()))
                    .put("x509", Base64.getEncoder().encodeToString(generated.getPublic().getEncoded()));
            writeEncryptedFile(file, KEY_AAD, payload.toString().getBytes(StandardCharsets.UTF_8));
            state.cachedKeyPair = generated;
            return generated;
        }
    }

    String fingerprintHex() throws Exception {
        synchronized (state) {
            byte[] x963 = SyncCrypto.encodeX963(keyPair().getPublic());
            return SyncCrypto.fingerprintHex(x963);
        }
    }

    String shortFingerprint() {
        try {
            String fp = fingerprintHex();
            return fp.substring(0, Math.min(12, fp.length())).toUpperCase(Locale.ROOT);
        } catch (Exception error) {
            return "";
        }
    }

    SyncHandshake.LocalIdentity localIdentity() throws Exception {
        return new SyncHandshake.LocalIdentity(
                deviceId(),
                deviceDisplayName(),
                "android",
                appVersionName(),
                supportedCapabilities(),
                keyPair());
    }

    List<String> supportedCapabilities() {
        List<String> caps = new ArrayList<>(4);
        if (SceneEngineSupport.isVideoSupported()) {
            caps.add(SyncProtocol.CAP_RAW_VIDEO);
        }
        if (SceneEngineSupport.isSupported(appContext)) {
            caps.add(SyncProtocol.CAP_RAW_SCENE);
        }
        if (SceneEngineSupport.isWebSupported(appContext)) {
            caps.add(SyncProtocol.CAP_RAW_WEB);
        }
        caps.add(SyncProtocol.CAP_RESUME);
        return List.copyOf(caps);
    }

    @Override
    public SyncTrustStore.TrustedPeer find(String deviceId) {
        if (deviceId == null || deviceId.isEmpty()) {
            return null;
        }
        synchronized (state) {
            return loadPeersBestEffortLocked().get(deviceId);
        }
    }

    @Override
    public SyncTrustStore.TrustedPeerEntry findWithGeneration(String deviceId) {
        if (deviceId == null || deviceId.isEmpty()) {
            return null;
        }
        synchronized (state) {
            SyncTrustStore.TrustedPeer peer = loadPeersBestEffortLocked().get(deviceId);
            Long gen = state.cachedGenerations != null
                    ? state.cachedGenerations.get(deviceId) : null;
            return (peer != null && gen != null) ? new SyncTrustStore.TrustedPeerEntry(peer, gen) : null;
        }
    }

    @Override
    public void save(SyncTrustStore.TrustedPeer peer) throws Exception {
        saveTrustedPeer(peer);
    }

    @Override
    public long saveTrustedPeer(SyncTrustStore.TrustedPeer peer) throws Exception {
        if (peer == null || !SyncProtocol.isValidDeviceId(peer.deviceId())
                || !SyncCrypto.isHexSha256(peer.fingerprintHex())) {
            throw new IllegalArgumentException("Invalid trusted peer");
        }
        synchronized (state) {
            Map<String, SyncTrustStore.TrustedPeer> current = loadPeersOrThrowLocked();
            Map<String, SyncTrustStore.TrustedPeer> updated = new LinkedHashMap<>(current);
            Map<String, Long> updatedGens = new LinkedHashMap<>(state.cachedGenerations);
            long gen = Math.max(1L, state.nextGeneration);
            long nextGen = gen + 1L;
            if (nextGen <= 0L) {
                nextGen = 1L;
            }
            updated.put(peer.deviceId(), peer);
            updatedGens.put(peer.deviceId(), gen);
            persistPeersLocked(updated);
            state.cachedPeers = updated;
            state.cachedGenerations = updatedGens;
            state.nextGeneration = nextGen;
            return gen;
        }
    }

    @Override
    public boolean updateIfTrusted(
            SyncTrustStore.TrustedPeer peer,
            String expectedFingerprintHex,
            long expectedGeneration) throws Exception {
        if (peer == null || !SyncProtocol.isValidDeviceId(peer.deviceId())
                || !SyncCrypto.isHexSha256(peer.fingerprintHex())) {
            throw new IllegalArgumentException("Invalid trusted peer");
        }
        synchronized (state) {
            Map<String, SyncTrustStore.TrustedPeer> current = loadPeersOrThrowLocked();
            SyncTrustStore.TrustedPeer existing = current.get(peer.deviceId());
            Long currentGen = state.cachedGenerations != null
                    ? state.cachedGenerations.get(peer.deviceId()) : null;
            if (existing == null || currentGen == null || currentGen != expectedGeneration
                    || !SyncCrypto.constantTimeEquals(existing.fingerprintHex(), expectedFingerprintHex)
                    || !SyncCrypto.constantTimeEquals(existing.fingerprintHex(), peer.fingerprintHex())) {
                return false;
            }
            if (!existing.equals(peer)) {
                Map<String, SyncTrustStore.TrustedPeer> updated = new LinkedHashMap<>(current);
                updated.put(peer.deviceId(), peer);
                persistPeersLocked(updated);
                state.cachedPeers = updated;
            }
            return true;
        }
    }

    @Override
    public boolean isTrusted(String deviceId, String fingerprintHex, long generation) {
        if (deviceId == null || deviceId.isEmpty()) {
            return false;
        }
        synchronized (state) {
            Map<String, SyncTrustStore.TrustedPeer> peers = loadPeersBestEffortLocked();
            SyncTrustStore.TrustedPeer existing = peers.get(deviceId);
            Long currentGen = state.cachedGenerations != null
                    ? state.cachedGenerations.get(deviceId) : null;
            if (existing == null || currentGen == null) {
                return false;
            }
            if (generation != 0L && currentGen != generation) {
                return false;
            }
            return SyncCrypto.constantTimeEquals(existing.fingerprintHex(), fingerprintHex);
        }
    }

    @Override
    public void remove(String deviceId) throws Exception {
        if (deviceId == null || deviceId.isEmpty()) {
            return;
        }
        synchronized (state) {
            Map<String, SyncTrustStore.TrustedPeer> current = loadPeersOrThrowLocked();
            Map<String, SyncTrustStore.TrustedPeer> updated = new LinkedHashMap<>(current);
            Map<String, Long> updatedGens = new LinkedHashMap<>(state.cachedGenerations);
            boolean removed = updated.remove(deviceId) != null;
            updatedGens.remove(deviceId);
            long nextGen = state.nextGeneration + 1L;
            if (nextGen <= 0L) {
                nextGen = 1L;
            }
            if (removed) {
                persistPeersLocked(updated);
            }
            state.cachedPeers = updated;
            state.cachedGenerations = updatedGens;
            state.nextGeneration = nextGen;
        }
    }

    @Override
    public List<SyncTrustStore.TrustedPeer> list() {
        synchronized (state) {
            return new ArrayList<>(loadPeersBestEffortLocked().values());
        }
    }

    private Map<String, SyncTrustStore.TrustedPeer> loadPeersBestEffortLocked() {
        try {
            return loadPeersOrThrowLocked();
        } catch (Exception e) {
            Log.w(TAG, "Failed to read trusted peers store; failing closed", e);
            return Map.of();
        }
    }

    private Map<String, SyncTrustStore.TrustedPeer> loadPeersOrThrowLocked() throws Exception {
        if (state.cachedPeers != null) {
            return state.cachedPeers;
        }
        Map<String, SyncTrustStore.TrustedPeer> loaded = new LinkedHashMap<>();
        File file = new File(storeDir, TRUST_FILE);
        if (file.isFile()) {
            byte[] plain = readEncryptedFile(file, TRUST_AAD);
            JSONArray array = new JSONArray(new String(plain, StandardCharsets.UTF_8));
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj == null) {
                    continue;
                }
                String id = SyncProtocol.optNonNullString(obj, "deviceId", "").trim();
                String fp = SyncProtocol.optNonNullString(obj, "fingerprintHex", "")
                        .trim().toLowerCase(Locale.ROOT);
                if (!SyncProtocol.isValidDeviceId(id) || !SyncCrypto.isHexSha256(fp)) {
                    continue;
                }
                loaded.put(id, new SyncTrustStore.TrustedPeer(
                        id,
                        SyncProtocol.optNonNullString(obj, "deviceName", "Mirage"),
                        SyncProtocol.optNonNullString(obj, "platform", ""),
                        fp,
                        obj.optLong("pairedAtMs", System.currentTimeMillis()),
                        SyncProtocol.optNonNullString(obj, "lastHost", ""),
                        obj.optInt("lastPort", 0),
                        SyncProtocol.parseCapabilities(obj.optJSONArray("capabilities"))));
            }
        }
        Map<String, Long> gens = new LinkedHashMap<>();
        long nextGen = state.nextGeneration;
        for (String id : loaded.keySet()) {
            gens.put(id, nextGen++);
            if (nextGen <= 0L) {
                nextGen = 1L;
            }
        }
        state.cachedPeers = loaded;
        state.cachedGenerations = gens;
        state.nextGeneration = nextGen;
        return state.cachedPeers;
    }

    private void persistPeersLocked(Map<String, SyncTrustStore.TrustedPeer> peers) throws Exception {
        JSONArray array = new JSONArray();
        for (SyncTrustStore.TrustedPeer peer : peers.values()) {
            array.put(new JSONObject()
                    .put("deviceId", peer.deviceId())
                    .put("deviceName", peer.deviceName())
                    .put("platform", peer.platform())
                    .put("fingerprintHex", peer.fingerprintHex())
                    .put("pairedAtMs", peer.pairedAtMs())
                    .put("lastHost", peer.lastHost())
                    .put("lastPort", peer.lastPort())
                    .put("capabilities", new JSONArray(peer.capabilities())));
        }
        writeEncryptedFile(
                new File(storeDir, TRUST_FILE),
                TRUST_AAD,
                array.toString().getBytes(StandardCharsets.UTF_8));
    }

    private byte[] readEncryptedFile(File file, byte[] aad) throws Exception {
        String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        JSONObject wrapper = new JSONObject(raw);
        byte[] iv = Base64.getDecoder().decode(wrapper.getString("iv"));
        byte[] ciphertext = Base64.getDecoder().decode(wrapper.getString("ct"));
        return KeyStoreCipher.decrypt(KEYSTORE_ALIAS, iv, ciphertext, aad);
    }

    private void writeEncryptedFile(File file, byte[] aad, byte[] plaintext) throws Exception {
        KeyStoreCipher.Encrypted encrypted = KeyStoreCipher.encrypt(KEYSTORE_ALIAS, plaintext, aad);
        JSONObject wrapper = new JSONObject()
                .put("iv", Base64.getEncoder().encodeToString(encrypted.iv()))
                .put("ct", Base64.getEncoder().encodeToString(encrypted.ciphertext()));
        writeBytesAtomic(file, wrapper.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesAtomic(File target, byte[] bytes) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Failed to create store directory: " + parent);
        }
        File temp = new File(parent, target.getName() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            try {
                Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            if (temp.exists()) {
                temp.delete();
            }
        }
    }

    private String deviceDisplayName() {
        ContentResolver cr = appContext.getContentResolver();
        String raw = null;
        if (cr != null) {
            try {
                raw = Settings.Global.getString(cr, "device_name");
            } catch (Exception ignored) {
                // Ignored: optional platform or media state transition failed.
            }
            if (raw == null || raw.trim().isEmpty()) {
                try {
                    raw = Settings.Secure.getString(cr, "bluetooth_name");
                } catch (Exception ignored) {
                    // Ignored: optional platform or media state transition failed.
                }
            }
        }
        if (raw == null || raw.trim().isEmpty()) {
            raw = Build.MODEL;
        }
        String sanitized = SyncProtocol.sanitizeDisplay(raw, 64);
        return sanitized.isEmpty() ? "Android" : sanitized;
    }

    private String appVersionName() {
        try {
            PackageInfo info = AppUpdater.queryPackageInfo(appContext);
            if (info != null && info.versionName != null && !info.versionName.trim().isEmpty()) {
                return SyncProtocol.sanitizeDisplay(info.versionName.trim(), 32);
            }
        } catch (Exception ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
        return "dev";
    }
}
