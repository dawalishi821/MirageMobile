package cn.mirage.mobilehelper.protocol;

import cn.mirage.mobilehelper.AppLocale;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

/** Wire format ported from Mirage MobilePairingService.swift, protocol version 4. */
public final class PairingProtocol {
    public static final int VERSION = 4;
    public static final int TCP_PORT = 7889;
    public static final int DISCOVERY_PORT = 7884;
    public static final String MULTICAST = "239.100.0.1";
    public static final int MAX_COMMAND = 4096;

    private PairingProtocol() {}

    public static byte[] discovery(int port, String guid) {
        return String.format(Locale.ROOT, "WallpaperEngine/Ping:%05d:Mirage Mobile:%d:%s",
                port, VERSION, guid).getBytes(StandardCharsets.UTF_8);
    }

    public static void writePublicKey(OutputStream out, RSAPublicKey key) throws IOException {
        writeFrame(out, unsigned(key.getPublicExponent()));
        writeFrame(out, unsigned(key.getModulus()));
        out.flush();
    }

    private static byte[] unsigned(BigInteger integer) {
        byte[] bytes = integer.toByteArray();
        return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }

    public static byte[] rsaDecrypt(byte[] bytes, PrivateKey key) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding");
        cipher.init(Cipher.DECRYPT_MODE, key,
                new OAEPParameterSpec("SHA-1", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT));
        return cipher.doFinal(bytes);
    }

    public static byte[] aes(byte[] bytes, byte[] key, byte[] iv, int mode)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(bytes);
    }

    public static byte[] readFrame(InputStream in, int maximum) throws IOException {
        byte[] header = readExact(in, 4);
        long length = (header[0] & 255L) | ((header[1] & 255L) << 8)
                | ((header[2] & 255L) << 16) | ((header[3] & 255L) << 24);
        if (length == 0 || length > maximum) {
            throw new IOException(AppLocale.tr("无效的协议帧长度", "Invalid protocol frame length"));
        }
        return readExact(in, (int) length);
    }

    public static void writeFrame(OutputStream out, byte[] bytes) throws IOException {
        int length = bytes.length;
        out.write(new byte[]{(byte) length, (byte) (length >>> 8),
                (byte) (length >>> 16), (byte) (length >>> 24)});
        out.write(bytes);
    }

    public static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] bytes = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = in.read(bytes, offset, length - offset);
            if (count < 0) {
                throw new EOFException(AppLocale.tr("连接已关闭", "Connection closed"));
            }
            if (count > 0) {
                offset += count;
            }
        }
        return bytes;
    }
}
