package cn.mirage.mobilehelper.sync;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * Framed binary/AEAD transport for Mirage Sync Protocol v1.
 * Reads and writes are independently serialized so control pings and transfers never corrupt frames.
 */
public final class SyncTransport {
    public record Frame(byte type, int flags, byte[] payload) {
        public JSONObject json() throws IOException {
            try {
                return new JSONObject(new String(payload, StandardCharsets.UTF_8));
            } catch (JSONException error) {
                throw new IOException("Malformed JSON payload for frame type 0x"
                        + Integer.toHexString(type & 0xFF), error);
            }
        }
    }

    public record FileChunk(int fileIndex, long offset, byte[] data) {}

    private final InputStream in;
    private final OutputStream out;
    private final Object readLock = new Object();
    private final Object writeLock = new Object();
    private volatile SyncCrypto.DirectionalCipher cipher;

    public SyncTransport(InputStream in, OutputStream out) {
        this.in = in;
        this.out = out;
    }

    public void exchangeMagic() throws IOException {
        writeMagic();
        readAndVerifyMagic();
    }

    public void writeMagic() throws IOException {
        synchronized (writeLock) {
            out.write(SyncProtocol.MAGIC_BYTES);
            out.flush();
        }
    }

    public void readAndVerifyMagic() throws IOException {
        synchronized (readLock) {
            byte[] magic = readExact(in, SyncProtocol.MAGIC_BYTES.length);
            if (!Arrays.equals(SyncProtocol.MAGIC_BYTES, magic)) {
                throw new IOException("Invalid Mirage Sync protocol preamble");
            }
        }
    }

    public void enableEncryption(byte[] sendKey, byte[] recvKey) {
        synchronized (writeLock) {
            synchronized (readLock) {
                if (this.cipher != null) {
                    throw new IllegalStateException("Transport encryption already enabled");
                }
                this.cipher = new SyncCrypto.DirectionalCipher(sendKey, recvKey);
            }
        }
    }

    public void writePlainFrame(byte type, byte[] payload) throws IOException {
        if (payload == null || payload.length < 1 || payload.length > SyncProtocol.MAX_HANDSHAKE_FRAME) {
            throw new IOException("Invalid plaintext frame size");
        }
        synchronized (writeLock) {
            if (cipher != null) {
                throw new IllegalStateException("Cannot send plaintext frame after encryption enabled");
            }
            byte[] header = buildHeader(payload.length, type, 0);
            out.write(header);
            out.write(payload);
            out.flush();
        }
    }

    public Frame readPlainFrame(int maxBody) throws IOException {
        synchronized (readLock) {
            if (cipher != null) {
                throw new IllegalStateException("Cannot read plaintext frame after encryption enabled");
            }
            byte[] header = readExact(in, SyncProtocol.FRAME_HEADER_BYTES);
            long len = parseBodyLength(header);
            if (len < 1 || len > maxBody) {
                throw new IOException("Handshake frame length out of bounds: " + len);
            }
            byte type = header[4];
            int flags = parseFlags(header);
            byte[] body = readExact(in, (int) len);
            return new Frame(type, flags, body);
        }
    }

    public void writeJson(byte type, JSONObject json) throws IOException {
        writeFrame(type, json.toString().getBytes(StandardCharsets.UTF_8));
    }

    public void writeFrame(byte type, byte[] plaintext) throws IOException {
        if (plaintext == null) {
            plaintext = new byte[0];
        }
        int maxFrame = SyncProtocol.maxEncryptedFrameSize(type);
        int bodyLen = plaintext.length + SyncProtocol.GCM_TAG_BYTES;
        if (bodyLen < SyncProtocol.GCM_TAG_BYTES || bodyLen > maxFrame) {
            throw new IOException("Encrypted frame exceeds maximum size: " + bodyLen + " > " + maxFrame);
        }
        synchronized (writeLock) {
            SyncCrypto.DirectionalCipher active = this.cipher;
            if (active == null) {
                throw new IllegalStateException("Transport encryption not enabled");
            }
            byte[] header = buildHeader(bodyLen, type, 0);
            final byte[] encrypted;
            try {
                encrypted = active.encrypt(header, plaintext);
            } catch (GeneralSecurityException error) {
                throw new IOException("Frame encryption failed", error);
            }
            out.write(header);
            out.write(encrypted);
            out.flush();
        }
    }

    public void writeFileChunk(int fileIndex, long offset, byte[] buffer, int off, int len)
            throws IOException {
        if (len < 1 || len > SyncProtocol.MAX_CHUNK_SIZE) {
            throw new IOException("Invalid chunk length: " + len);
        }
        byte[] payload = new byte[SyncProtocol.FILE_CHUNK_PREFIX_BYTES + len];
        ByteBuffer bb = ByteBuffer.wrap(payload);
        bb.putInt(fileIndex);
        bb.putLong(offset);
        System.arraycopy(buffer, off, payload, SyncProtocol.FILE_CHUNK_PREFIX_BYTES, len);
        writeFrame(SyncProtocol.TYPE_FILE_CHUNK, payload);
    }

    public static FileChunk parseFileChunk(byte[] payload) throws IOException {
        if (payload == null || payload.length <= SyncProtocol.FILE_CHUNK_PREFIX_BYTES) {
            throw new IOException("Malformed FILE_CHUNK payload");
        }
        ByteBuffer bb = ByteBuffer.wrap(payload, 0, SyncProtocol.FILE_CHUNK_PREFIX_BYTES);
        int fileIndex = bb.getInt();
        long offset = bb.getLong();
        byte[] data = Arrays.copyOfRange(payload, SyncProtocol.FILE_CHUNK_PREFIX_BYTES, payload.length);
        return new FileChunk(fileIndex, offset, data);
    }

    public Frame readFrame() throws IOException {
        synchronized (readLock) {
            SyncCrypto.DirectionalCipher active = this.cipher;
            if (active == null) {
                throw new IllegalStateException("Transport encryption not enabled");
            }
            byte[] header = readExact(in, SyncProtocol.FRAME_HEADER_BYTES);
            long len = parseBodyLength(header);
            byte type = header[4];
            int maxFrame = SyncProtocol.maxEncryptedFrameSize(type);
            if (len < SyncProtocol.GCM_TAG_BYTES || len > maxFrame) {
                throw new IOException("Encrypted frame length out of bounds: " + len);
            }
            int flags = parseFlags(header);
            byte[] body = readExact(in, (int) len);
            final byte[] plaintext;
            try {
                plaintext = active.decrypt(header, body);
            } catch (GeneralSecurityException error) {
                throw new IOException("Frame authentication/decryption failed", error);
            }
            return new Frame(type, flags, plaintext);
        }
    }

    public Frame readFrameExpecting(byte expectedType) throws IOException {
        Frame frame = readFrame();
        if (frame.type() != expectedType) {
            if (frame.type() == SyncProtocol.TYPE_ERROR) {
                JSONObject err = frame.json();
                throw new IOException("Peer error [" + SyncProtocol.optNonNullString(err, "code", "")
                        + "]: " + SyncProtocol.optNonNullString(err, "message", ""));
            }
            throw new IOException("Unexpected frame 0x" + Integer.toHexString(frame.type() & 0xFF)
                    + ", expected 0x" + Integer.toHexString(expectedType & 0xFF));
        }
        return frame;
    }

    private static byte[] buildHeader(int bodyLength, byte type, int flags) {
        return new byte[]{
                (byte) (bodyLength >>> 24),
                (byte) (bodyLength >>> 16),
                (byte) (bodyLength >>> 8),
                (byte) bodyLength,
                type,
                (byte) ((flags >>> 16) & 0xFF),
                (byte) ((flags >>> 8) & 0xFF),
                (byte) (flags & 0xFF)
        };
    }

    private static long parseBodyLength(byte[] header) {
        return ((header[0] & 0xFFL) << 24)
                | ((header[1] & 0xFFL) << 16)
                | ((header[2] & 0xFFL) << 8)
                | (header[3] & 0xFFL);
    }

    private static int parseFlags(byte[] header) {
        return ((header[5] & 0xFF) << 16)
                | ((header[6] & 0xFF) << 8)
                | (header[7] & 0xFF);
    }

    private static byte[] readExact(InputStream in, int count) throws IOException {
        byte[] buf = new byte[count];
        int offset = 0;
        while (offset < count) {
            int n = in.read(buf, offset, count - offset);
            if (n < 0) {
                throw new EOFException("Connection closed");
            }
            if (n > 0) {
                offset += n;
            }
        }
        return buf;
    }
}
