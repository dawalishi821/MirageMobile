package cn.mirage.mobilehelper;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Shared AES-GCM AndroidKeyStore helper. Reads never create keys. */
final class KeyStoreCipher {
    record Encrypted(byte[] iv, byte[] ciphertext) {}

    private KeyStoreCipher() {}

    static synchronized Encrypted encrypt(String alias, byte[] plaintext, byte[] aad) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(alias, true));
        if (aad != null) {
            cipher.updateAAD(aad);
        }
        return new Encrypted(cipher.getIV(), cipher.doFinal(plaintext));
    }

    static synchronized byte[] decrypt(String alias, byte[] iv, byte[] ciphertext, byte[] aad) throws Exception {
        if (iv == null || iv.length != 12) {
            throw new IOException(AppLocale.tr("无效的加密初始化向量", "Invalid encryption IV"));
        }
        if (ciphertext == null || ciphertext.length < 16) {
            throw new IOException(AppLocale.tr("无效的密文数据", "Invalid ciphertext data"));
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(alias, false), new GCMParameterSpec(128, iv));
        if (aad != null) {
            cipher.updateAAD(aad);
        }
        return cipher.doFinal(ciphertext);
    }

    static synchronized boolean deleteKey(String alias) {
        try {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            if (store.containsAlias(alias)) {
                store.deleteEntry(alias);
            }
            return true;
        } catch (Exception e) {
            android.util.Log.w("KeyStoreCipher", "Failed to delete key alias: " + alias, e);
            return false;
        }
    }

    private static SecretKey key(String alias, boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(alias)) {
            // Never silently delete and regenerate an existing alias on transient KeyStore errors:
            // shared aliases (e.g. PIN_ALIAS) protect all paired devices.
            try {
                if (store.getKey(alias, null) instanceof SecretKey secret) {
                    return secret;
                }
            } catch (Exception unreadable) {
                throw new cn.mirage.steam.SteamCore.CredentialStoreException(AppLocale.tr(
                        "本机密钥暂时不可用，请重试或重新保存",
                        "Device local key is temporarily unavailable; please retry or save again"), unreadable);
            }
            throw new cn.mirage.steam.SteamCore.CredentialStoreException(AppLocale.tr(
                    "本机密钥类型异常，请重新保存或激活",
                    "Unexpected local key type; please save or activate again"));
        }
        if (!create) {
            throw new cn.mirage.steam.SteamCore.CredentialStoreException(AppLocale.tr(
                    "本机密钥不存在，请重新保存或激活",
                    "Device local key does not exist; please save or activate again"));
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(
                new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
