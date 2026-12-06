package cn.mirage.mobilehelper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

final class SceneBlockTexture {
    static final int FORMAT_BC3 = 4;
    static final int FORMAT_BC2 = 6;
    static final int FORMAT_BC1 = 7;
    static final int FORMAT_BC7 = 12;

    static boolean isDds(byte[] bytes) {
        return bytes.length >= 4 && bytes[0] == 'D' && bytes[1] == 'D' && bytes[2] == 'S' && bytes[3] == ' ';
    }

    static final class Rows {
        private final byte[] bytes;
        private final int offset;
        private final int format;
        private final int width;
        private final int height;
        private final int stride;
        private final boolean nativeAvailable;

        private Rows(byte[] bytes, int offset, int format, int width, int height, int stride, boolean nativeAvailable) {
            this.bytes = bytes;
            this.offset = offset;
            this.format = format;
            this.width = width;
            this.height = height;
            this.stride = stride;
            this.nativeAvailable = nativeAvailable;
        }

        byte[] read(int y) throws IOException {
            if (format != FORMAT_BC7) {
                int start = offset + (y / 4) * stride;
                return ScenePackage.decodeBc(format, width, Math.min(4, height - y),
                        Arrays.copyOfRange(bytes, start, start + stride), () -> false);
            }
            int rowCount = Math.min(4, height - y);
            int[] argb = new int[width * rowCount];
            if (!readArgbStrip(y, width, rowCount, argb, 0, width)) {
                throw new IOException(
                        AppLocale.tr("当前系统无法加载 BC7 纹理解码器", "Unable to load BC7 texture decoder on this device"));
            }
            byte[] pixels = new byte[argb.length * 4];
            for (int i = 0, o = 0; i < argb.length; i++, o += 4) {
                int c = argb[i];
                pixels[o] = (byte) (c >>> 16);
                pixels[o + 1] = (byte) (c >>> 8);
                pixels[o + 2] = (byte) c;
                pixels[o + 3] = (byte) (c >>> 24);
            }
            return pixels;
        }

        boolean readArgbStrip(int topY, int copyWidth, int rowCount, int[] dest, int destOffset, int destStride)
                throws IOException {
            if (!nativeAvailable || rowCount <= 0 || copyWidth <= 0 || copyWidth > width
                    || topY < 0 || (topY & 3) != 0 || topY + rowCount > height) {
                return false;
            }
            int done = 0;
            while (done < rowCount) {
                int chunk = Math.min(512, rowCount - done);
                int srcOff = offset + ((topY + done) / 4) * stride;
                if (!decodeBcStrip(format, bytes, srcOff, width, copyWidth, chunk,
                        dest, destOffset + done * destStride, destStride)) {
                    throw new IOException(AppLocale.tr("无法解码 BC 纹理块", "Failed to decode BC texture block"));
                }
                done += chunk;
            }
            return true;
        }
    }

    static Rows ddsRows(byte[] bytes, int width, int height) throws IOException {
        ByteBuffer dds = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.length < 128 || dds.getInt(4) != 124 || dds.getInt(76) != 32
                || dds.getInt(12) != height || dds.getInt(16) != width || (dds.getInt(112) & 0x200200) != 0) {
            throw new IOException(AppLocale.tr("内嵌 DDS 头无效", "Invalid embedded DDS header"));
        }
        int fourCC = dds.getInt(84);
        int offset = 128;
        int format = switch (fourCC) {
            case 0x31545844 -> FORMAT_BC1; // DXT1
            case 0x33545844 -> FORMAT_BC2; // DXT3
            case 0x35545844 -> FORMAT_BC3; // DXT5
            default -> -1;
        };
        if (fourCC == 0x30315844) { // DX10
            offset = 148;
            if (bytes.length < offset || dds.getInt(132) != 3 || (dds.getInt(136) & 4) != 0 || dds.getInt(140) != 1) {
                throw new IOException(AppLocale.tr("DDS 必须是单张二维纹理", "DDS must be a single 2D texture"));
            }
            int dxgi = dds.getInt(128);
            format = switch (dxgi) {
                case 71, 72 -> FORMAT_BC1;
                case 74, 75 -> FORMAT_BC2;
                case 77, 78 -> FORMAT_BC3;
                case 98, 99 -> FORMAT_BC7;
                default ->
                        throw new IOException(AppLocale.tr("不支持的 DDS DXGI 格式 ", "Unsupported DDS DXGI format ") + dxgi);
            };
        }
        if (format == -1) {
            throw new IOException(AppLocale.tr("不支持的 DDS 压缩格式", "Unsupported DDS compression format"));
        }
        return rows(bytes, offset, format, width, height, true);
    }

    static boolean isSupportedBcFormat(int format) {
        return format == FORMAT_BC3
                || format == FORMAT_BC2
                || format == FORMAT_BC1
                || format == FORMAT_BC7;
    }

    static Rows rows(byte[] bytes, int offset, int format, int width, int height, boolean allowTrailing)
            throws IOException {
        if (bytes == null || offset < 0 || offset > bytes.length
                || width < 1 || width > 16384 || height < 1 || height > 16384
                || !isSupportedBcFormat(format)) {
            throw new IOException(AppLocale.tr("BC 纹理参数无效", "Invalid BC texture parameters"));
        }
        int stride = ((width + 3) / 4) * (format == FORMAT_BC1 ? 8 : 16);
        long size = (long) stride * ((height + 3) / 4);
        long available = bytes.length - offset;
        if (size <= 0L || size > available || (!allowTrailing && size != available)) {
            throw new IOException(AppLocale.tr("BC 纹理块长度无效", "Invalid BC texture block size"));
        }
        boolean nativeOk = false;
        try {
            SceneNativeLibrary.load();
            nativeOk = true;
        } catch (LinkageError error) {
            if (format == FORMAT_BC7) {
                throw new IOException(
                        AppLocale.tr("当前系统无法加载 BC7 纹理解码器", "Unable to load BC7 texture decoder on this device"), error);
            }
        }
        return new Rows(bytes, offset, format, width, height, stride, nativeOk);
    }

    private static native boolean decodeBcStrip(int format, byte[] source, int sourceOffset, int sourceWidth,
                                                int copyWidth, int height, int[] output, int outputOffset,
                                                int outputStride);
}
