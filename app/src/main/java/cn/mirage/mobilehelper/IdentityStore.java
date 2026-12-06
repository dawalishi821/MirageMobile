package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.util.Locale;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.Map;

import cn.mirage.mobilehelper.protocol.PairingServer;

final class IdentityStore implements PairingServer.PinStore {
    private static final String ALIAS = "mirage-pairing-rsa-v1";
    private static final String PIN_ALIAS = "mirage-pairing-pin-v1";
    private static final String ENC_PREFIX = "enc:v1:";
    // Separate RSA key-generation lock from lightweight prefs/PIN lock so UI reads of targets()
    // never stall behind 2048-bit hardware KeyStore keypair generation.
    private static final Object KEYPAIR_LOCK = new Object();
    private static final Object IDENTITY_LOCK = new Object();
    private final SharedPreferences preferences;

    IdentityStore(Context context) {
        preferences = context.getSharedPreferences("pairing-identity", Context.MODE_PRIVATE);
    }

    String guid() {
        synchronized (IDENTITY_LOCK) {
            String saved = preferences.getString("guid", null);
            if (saved != null) {
                return saved;
            }
            String created = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
            if (!preferences.edit().putString("guid", created).commit()) {
                throw new IllegalStateException(AppLocale.tr("无法保存设备身份", "Failed to save device identity"));
            }
            return created;
        }
    }

    KeyPair keyPair() throws Exception {
        synchronized (KEYPAIR_LOCK) {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            if (store.containsAlias(ALIAS)) {
                var cert = store.getCertificate(ALIAS);
                var priv = store.getKey(ALIAS, null);
                if (cert != null && priv instanceof PrivateKey privateKey) {
                    return new KeyPair(cert.getPublicKey(), privateKey);
                }
                throw new java.io.IOException(AppLocale.tr(
                        "设备配对密钥不可用，请重启应用后重试",
                        "Device pairing key is unavailable; restart the app and retry"));
            }
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA,
                    "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_SHA1)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                    .build());
            return generator.generateKeyPair();
        }
    }

    private static byte[] pinAad(String identifier) {
        return ("device:" + identifier).getBytes(StandardCharsets.UTF_8);
    }

    @Override public String get(String identifier) {
        try {
            return getOrThrow(identifier);
        } catch (Exception e) {
            android.util.Log.w("IdentityStore", "Failed to read stored PIN", e);
            return null;
        }
    }

    @Override public String getOrThrow(String identifier) throws Exception {
        final String raw;
        synchronized (IDENTITY_LOCK) {
            raw = preferences.getString("device:" + identifier, null);
        }
        if (raw == null) {
            return null;
        }
        if (!raw.startsWith(ENC_PREFIX)) {
            // Migrate legacy plaintext PIN to KeyStore-backed encryption outside IDENTITY_LOCK for TEE IPC.
            saveIfStillPlaintext(identifier, raw);
            return raw;
        }
        String body = raw.substring(ENC_PREFIX.length());
        int split = body.indexOf(':');
        if (split <= 0 || split >= body.length() - 1) {
            throw new IllegalStateException("Invalid encrypted PIN format");
        }
        byte[] iv = Base64.decode(body.substring(0, split), Base64.NO_WRAP);
        byte[] ciphertext = Base64.decode(body.substring(split + 1), Base64.NO_WRAP);
        byte[] plain = KeyStoreCipher.decrypt(PIN_ALIAS, iv, ciphertext, pinAad(identifier));
        return new String(plain, StandardCharsets.UTF_8);
    }

    private void saveIfStillPlaintext(String identifier, String expectedPlain) throws Exception {
        KeyStoreCipher.Encrypted encrypted = KeyStoreCipher.encrypt(
                PIN_ALIAS, expectedPlain.getBytes(StandardCharsets.UTF_8), pinAad(identifier));
        String encoded = ENC_PREFIX
                + Base64.encodeToString(encrypted.iv(), Base64.NO_WRAP)
                + ":"
                + Base64.encodeToString(encrypted.ciphertext(), Base64.NO_WRAP);
        synchronized (IDENTITY_LOCK) {
            String current = preferences.getString("device:" + identifier, null);
            if (expectedPlain.equals(current)) {
                if (!preferences.edit().putString("device:" + identifier, encoded).commit()) {
                    throw new IllegalStateException(AppLocale.tr("无法保存配对记录", "Failed to save pairing record"));
                }
            }
        }
    }

    @Override public void save(String identifier, String pin) throws Exception {
        KeyStoreCipher.Encrypted encrypted = KeyStoreCipher.encrypt(
                PIN_ALIAS, pin.getBytes(StandardCharsets.UTF_8), pinAad(identifier));
        String encoded = ENC_PREFIX
                + Base64.encodeToString(encrypted.iv(), Base64.NO_WRAP)
                + ":"
                + Base64.encodeToString(encrypted.ciphertext(), Base64.NO_WRAP);
        synchronized (IDENTITY_LOCK) {
            if (!preferences.edit().putString("device:" + identifier, encoded).commit()) {
                throw new IllegalStateException(AppLocale.tr("无法保存配对记录", "Failed to save pairing record"));
            }
        }
    }

    Map<String, String> targets() {
        synchronized (IDENTITY_LOCK) {
            Map<String, String> result = new LinkedHashMap<>();
            for (String key : preferences.getAll().keySet()) {
                if (key.startsWith("device:")) {
                    String id = key.substring(7);
                    result.put(
                            id, preferences.getString(
                            "label:" + id, "Android · " + id.substring(Math.max(0, id.length() - 6))));
                }
            }
            return result;
        }
    }

    @Override public void remove(String identifier) {
        synchronized (IDENTITY_LOCK) {
            if (!preferences.edit().remove("device:" + identifier).remove("label:" + identifier).commit()) {
                throw new IllegalStateException(AppLocale.tr("无法移除配对记录", "Failed to remove pairing record"));
            }
        }
    }

    @Override public void remember(PairingServer.Device device) {
        synchronized (IDENTITY_LOCK) {
            if (!device.name.equals(preferences.getString("label:" + device.identifier, ""))) {
                preferences.edit().putString("label:" + device.identifier, device.name).apply();
            }
        }
    }
}
