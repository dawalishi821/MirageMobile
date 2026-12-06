package cn.mirage.mobilehelper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.function.BooleanSupplier;

final class SceneLz4 {
    private SceneLz4() {}

    static final int MIN_MIP_SIZE = 16 * 1024;
    private static final int MAX_MIP_BYTES = 64 * 1024 * 1024;

    record CompressedMip(byte[] data, int length) {}

    static CompressedMip compressMip(byte[] raw, int length, BooleanSupplier cancelled) throws IOException {
        if (length < MIN_MIP_SIZE) {
            return null;
        }
        loadEncoder();
        ScenePackage.check(cancelled);
        byte[] encoded = new byte[length];
        int size = compressArray(raw, length, encoded);
        ScenePackage.check(cancelled);
        return worthKeeping(size, length) ? new CompressedMip(encoded, size) : null;
    }

    static int compressMip(ByteBuffer raw, ByteBuffer encoded, BooleanSupplier cancelled) throws IOException {
        if (raw == null || encoded == null || raw == encoded
                || !raw.isDirect() || !encoded.isDirect() || encoded.isReadOnly()) {
            return 0;
        }
        if (raw.position() != 0 || raw.limit() != raw.capacity()
                || encoded.position() != 0 || encoded.limit() != encoded.capacity()) {
            return 0;
        }
        loadEncoder();
        ScenePackage.check(cancelled);
        int size = compressBuffers(raw, encoded);
        ScenePackage.check(cancelled);
        return worthKeeping(size, raw.capacity()) ? size : 0;
    }

    static byte[] decompress(ByteBuffer source, int offset, int length, int expected) throws IOException {
        if (expected < 1 || expected > MAX_MIP_BYTES || length < 1 || offset < 0
                || offset > source.limit() || length > source.limit() - offset) {
            throw new IOException(AppLocale.tr("LZ4 纹理尺寸无效", "Invalid LZ4 texture size"));
        }
        if (source.isDirect()) {
            try {
                SceneNativeLibrary.load();
                byte[] out = new byte[expected];
                if (!decompressBuffer(source, offset, length, out)) {
                    throw new IOException(AppLocale.tr("LZ4 解码失败", "LZ4 decompression failed"));
                }
                return out;
            } catch (LinkageError unavailable) {
                // Fall back to the pure-Java decoder when the native library is unavailable.
            }
        } else if (source.hasArray()) {
            return decompress(source.array(), source.arrayOffset() + offset, length, expected);
        }
        byte[] slice = new byte[length];
        ByteBuffer dup = source.duplicate();
        dup.position(offset);
        dup.get(slice);
        return decompress(slice, 0, length, expected);
    }

    static byte[] decompress(byte[] source, int offset, int length, int expected) throws IOException {
        if (expected < 1 || expected > MAX_MIP_BYTES || length < 1 || offset < 0 || length > source.length - offset) {
            throw new IOException(AppLocale.tr("LZ4 纹理尺寸无效", "Invalid LZ4 texture size"));
        }
        try {
            SceneNativeLibrary.load();
            byte[] out = new byte[expected];
            if (!decompressArray(source, offset, length, out)) {
                throw new IOException(AppLocale.tr("LZ4 解码失败", "LZ4 decompression failed"));
            }
            return out;
        } catch (LinkageError unavailable) {
            return ScenePackage.lz4Decode(source, offset, length, expected);
        }
    }

    private static boolean worthKeeping(int compressed, int original) {
        return compressed > 0 && (float) compressed / original < 0.95f;
    }

    private static void loadEncoder() throws IOException {
        try { SceneNativeLibrary.load(); }
        catch (LinkageError error) {
            throw new IOException(AppLocale.tr("无法加载 LZ4 编码器", "Failed to load LZ4 encoder"), error);
        }
    }

    private static native int compressArray(byte[] input, int length, byte[] output);
    private static native int compressBuffers(ByteBuffer input, ByteBuffer output);
    private static native boolean decompressBuffer(ByteBuffer input, int offset, int length, byte[] output);
    private static native boolean decompressArray(byte[] input, int offset, int length, byte[] output);
}
