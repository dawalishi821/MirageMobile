package cn.mirage.mobilehelper;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
    private static final String DIR_NAME = "mirage-peer-sync";
    private static final String IDENTITY_FILE = "identity.json";
    private static final String KEY_FILE = "identity-key.enc.json";
    private static final String TRUST_FILE = "trusted-peers.enc.json";
    private static final String KEYSTORE_ALIAS = "mirage.peer_sync.identity.v1";
    private static final byte[] KEY_AAD = "mirage-peer-sync-key-v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TRUST_AAD = "mirage-peer-sync-trust-v1".getBytes(StandardCharsets.UTF_8);

    private final Context appContext;
    private final File storeDir;
    private String cachedDeviceId;
    private KeyPair cachedKeyPair;
    private Map<String, SyncTrustStore.TrustedPeer> cachedPeers;
    private Map<String, Long> cachedGenerations;
    private long nextGeneration = 1L;

    SyncIdentityStore(Context context) {
        this.appContext = context.getApplicationContext();
        this.storeDir = new File(appContext.getFilesDir(), DIR_NAME);
    }

    synchronized String deviceId() {
        if (cachedDeviceId != null && SyncProtocol.isValidDeviceId(cachedDeviceId)) {
            return cachedDeviceId;
        }
        File file = new File(storeDir, IDENTITY_FILE);
        if (file.isFile()) {
            try {
                String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                JSONObject json = new JSONObject(raw);
                String loaded = SyncProtocol.optNonNullString(json, "deviceId", "").trim();
                if (SyncProtocol.isValidDeviceId(loaded)) {
                    cachedDeviceId = loaded;
                    return cachedDeviceId;
                }
            } catch (Exception ignored) {
                // Ignored: optional platform or media state transition failed.
            }
        }
        return rotateDeviceIdLocked();
    }

    private String rotateDeviceIdLocked() {
        String created = UUID.randomUUID().toString().toLowerCase(Locale.ROOT);
        File file = new File(storeDir, IDENTITY_FILE);
        try {
            JSONObject obj = new JSONObject().put("deviceId", created);
            writeBytesAtomic(file, obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // Ignored: optional platform or media state transition failed.
        }
        cachedDeviceId = created;
        return created;
    }

    synchronized KeyPair keyPair() throws Exception {
        if (cachedKeyPair != null) {
            return cachedKeyPair;
        }
        File file = new File(storeDir, KEY_FILE);
        boolean hadKeyFile = file.isFile();
        if (hadKeyFile) {
            try {
                byte[] plain = readEncryptedFile(file, KEY_AAD);
                JSONObject json = new JSONObject(new String(plain, StandardCharsets.UTF_8));
                byte[] pkcs8 = Base64.getDecoder().decode(json.getString("pkcs8"));
                byte[] x509 = Base64.getDecoder().decode(json.getString("x509"));
                cachedKeyPair = SyncCrypto.keyPairFromPkcs8AndX509(pkcs8, x509);
                return cachedKeyPair;
            } catch (Exception ignored) {
                // Regenerate below if the encrypted key file or KeyStore key became invalid.
            }
        }
        if (hadKeyFile) {
            rotateDeviceIdLocked();
        }
        KeyPair generated = SyncCrypto.generateP256KeyPair();
        JSONObject payload = new JSONObject()
                .put("pkcs8", Base64.getEncoder().encodeToString(generated.getPrivate().getEncoded()))
                .put("x509", Base64.getEncoder().encodeToString(generated.getPublic().getEncoded()));
        writeEncryptedFile(file, KEY_AAD, payload.toString().getBytes(StandardCharsets.UTF_8));
        cachedKeyPair = generated;
        return generated;
    }

    synchronized String fingerprintHex() throws Exception {
        byte[] x963 = SyncCrypto.encodeX963(keyPair().getPublic());
        return SyncCrypto.fingerprintHex(x963);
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
    public synchronized SyncTrustStore.TrustedPeer find(String deviceId) {
        if (deviceId == null || deviceId.isEmpty()) {
            return null;
        }
        return loadPeersLocked().get(deviceId);
    }

    @Override
    public synchronized SyncTrustStore.TrustedPeerEntry findWithGeneration(String deviceId) {
        if (deviceId == null || deviceId.isEmpty()) {
            return null;
        }
        SyncTrustStore.TrustedPeer peer = loadPeersLocked().get(deviceId);
        Long gen = cachedGenerations != null ? cachedGenerations.get(deviceId) : null;
        return (peer != null && gen != null) ? new SyncTrustStore.TrustedPeerEntry(peer, gen) : null;
    }

    @Override
    public synchronized void save(SyncTrustStore.TrustedPeer peer) throws Exception {
        saveTrustedPeer(peer);
    }

    @Override
    public synchronized long saveTrustedPeer(SyncTrustStore.TrustedPeer peer) throws Exception {
        if (peer == null || !SyncProtocol.isValidDeviceId(peer.deviceId())
                || !SyncCrypto.isHexSha256(peer.fingerprintHex())) {
            throw new IllegalArgumentException("Invalid trusted peer");
        }
        Map<String, SyncTrustStore.TrustedPeer> peers = loadPeersLocked();
        long gen = Math.max(1L, nextGeneration++);
        if (nextGeneration <= 0L) {
            nextGeneration = 1L;
        }
        peers.put(peer.deviceId(), peer);
        cachedGenerations.put(peer.deviceId(), gen);
        persistPeersLocked(peers);
        return gen;
    }

    @Override
    public synchronized boolean updateIfTrusted(
            SyncTrustStore.TrustedPeer peer,
            String expectedFingerprintHex,
            long expectedGeneration) throws Exception {
        if (peer == null || !SyncProtocol.isValidDeviceId(peer.deviceId())
                || !SyncCrypto.isHexSha256(peer.fingerprintHex())) {
            throw new IllegalArgumentException("Invalid trusted peer");
        }
        Map<String, SyncTrustStore.TrustedPeer> peers = loadPeersLocked();
        SyncTrustStore.TrustedPeer existing = peers.get(peer.deviceId());
        Long currentGen = cachedGenerations != null ? cachedGenerations.get(peer.deviceId()) : null;
        if (existing == null || currentGen == null || currentGen != expectedGeneration
                || !SyncCrypto.constantTimeEquals(existing.fingerprintHex(), expectedFingerprintHex)
                || !SyncCrypto.constantTimeEquals(existing.fingerprintHex(), peer.fingerprintHex())) {
            return false;
        }
        if (!existing.equals(peer)) {
            peers.put(peer.deviceId(), peer);
            persistPeersLocked(peers);
        }
        return true;
    }

    @Override
    public synchronized boolean isTrusted(String deviceId, String fingerprintHex, long generation) {
        if (deviceId == null || deviceId.isEmpty()) {
            return false;
        }
        SyncTrustStore.TrustedPeer existing = loadPeersLocked().get(deviceId);
        Long currentGen = cachedGenerations != null ? cachedGenerations.get(deviceId) : null;
        if (existing == null || currentGen == null) {
            return false;
        }
        if (generation != 0L && currentGen != generation) {
            return false;
        }
        return SyncCrypto.constantTimeEquals(existing.fingerprintHex(), fingerprintHex);
    }

    @Override
    public synchronized void remove(String deviceId) throws Exception {
        if (deviceId == null || deviceId.isEmpty()) {
            return;
        }
        Map<String, SyncTrustStore.TrustedPeer> peers = loadPeersLocked();
        boolean removed = peers.remove(deviceId) != null;
        if (cachedGenerations != null) {
            cachedGenerations.remove(deviceId);
        }
        nextGeneration++;
        if (nextGeneration <= 0L) {
            nextGeneration = 1L;
        }
        if (removed) {
            persistPeersLocked(peers);
        }
    }

    @Override
    public synchronized List<SyncTrustStore.TrustedPeer> list() {
        return new ArrayList<>(loadPeersLocked().values());
    }

    private Map<String, SyncTrustStore.TrustedPeer> loadPeersLocked() {
        if (cachedPeers != null) {
            return cachedPeers;
        }
        Map<String, SyncTrustStore.TrustedPeer> loaded = new LinkedHashMap<>();
        File file = new File(storeDir, TRUST_FILE);
        if (file.isFile()) {
            try {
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
            } catch (Exception ignored) {
                loaded.clear();
            }
        }
        cachedPeers = loaded;
        cachedGenerations = new LinkedHashMap<>();
        for (String id : loaded.keySet()) {
            cachedGenerations.put(id, nextGeneration++);
            if (nextGeneration <= 0L) {
                nextGeneration = 1L;
            }
        }
        return cachedPeers;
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
        KeyStoreCipher.Encrypted encrypted;
        try {
            encrypted = KeyStoreCipher.encrypt(KEYSTORE_ALIAS, plaintext, aad);
        } catch (Exception firstError) {
            KeyStoreCipher.deleteKey(KEYSTORE_ALIAS);
            encrypted = KeyStoreCipher.encrypt(KEYSTORE_ALIAS, plaintext, aad);
        }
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
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(bytes);
            out.flush();
            out.getFD().sync();
        }
        if (target.exists() && !target.delete()) {
            temp.delete();
            throw new IOException("Failed to replace " + target.getName());
        }
        if (!temp.renameTo(target)) {
            temp.delete();
            throw new IOException("Failed to commit " + target.getName());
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
