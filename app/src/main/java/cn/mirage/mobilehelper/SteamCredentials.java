package cn.mirage.mobilehelper;

import android.content.Context;
import android.util.AtomicFile;
import android.util.Base64;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import cn.mirage.steam.SteamCore;

/** Tokens only; passwords never enter persistent storage. */
final class SteamCredentials implements SteamCore.CredentialStore {
    private static final String ALIAS = "mirage-steam-session-v1";
    private static final byte[] AAD = ALIAS.getBytes(StandardCharsets.UTF_8);
    private final AtomicFile file;

    SteamCredentials(Context context) { this(new File(context.getNoBackupFilesDir(), "steam-session.json")); }
    SteamCredentials(File path) { file = new AtomicFile(path); }

    synchronized boolean exists() {
        File base = file.getBaseFile();
        return base.isFile() || new File(base.getPath() + ".bak").isFile();
    }

    @Override public synchronized SteamCore.Credentials load() throws Exception {
        if (!exists()) {
            return null;
        }
        final byte[] raw;
        try (var input = file.openRead(); var out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int total = 0;
            for (int read; (read = input.read(buffer)) >= 0;) {
                total += read;
                if (total > 32768) {
                    throw new IllegalStateException(AppLocale.tr(
                            "Steam 登录记录损坏，请退出登录后重试",
                            "Corrupted Steam sign-in record; sign out and try again"));
                }
                out.write(buffer, 0, read);
            }
            raw = out.toByteArray();
        } catch (FileNotFoundException missing) {
            return null;
        }
        JSONObject outer = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        byte[] iv = Base64.decode(outer.getString("iv"), Base64.NO_WRAP);
        byte[] ciphertext = Base64.decode(outer.getString("data"), Base64.NO_WRAP);
        byte[] decrypted = KeyStoreCipher.decrypt(ALIAS, iv, ciphertext, AAD);
        try {
            JSONObject json = new JSONObject(new String(decrypted, StandardCharsets.UTF_8));
            return new SteamCore.Credentials(
                    json.getString("account"), json.getString("refresh"), json.optString("guard", null));
        } finally {
            java.util.Arrays.fill(decrypted, (byte) 0);
        }
    }

    @Override public synchronized void save(SteamCore.Credentials credentials) throws Exception {
        byte[] data = new JSONObject().put("account", credentials.account).put("refresh", credentials.refreshToken)
                .put("guard", credentials.guardData).toString().getBytes(StandardCharsets.UTF_8);
        final KeyStoreCipher.Encrypted encrypted;
        try {
            encrypted = KeyStoreCipher.encrypt(ALIAS, data, AAD);
        } finally {
            java.util.Arrays.fill(data, (byte) 0);
        }
        JSONObject json = new JSONObject()
                .put("iv", Base64.encodeToString(encrypted.iv(), Base64.NO_WRAP))
                .put("data", Base64.encodeToString(encrypted.ciphertext(), Base64.NO_WRAP));
        var output = file.startWrite();
        try { output.write(json.toString().getBytes(StandardCharsets.UTF_8)); file.finishWrite(output); }
        catch (Exception error) { file.failWrite(output); throw error; }
    }

    @Override public synchronized void clear() {
        file.delete();
        KeyStoreCipher.deleteKey(ALIAS);
    }
}
