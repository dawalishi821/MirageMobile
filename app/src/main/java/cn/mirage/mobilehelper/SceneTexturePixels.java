package cn.mirage.mobilehelper;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** Reads source pixels cleanly and emits RGBA rows or batches of ETC2 blocks. */
final class SceneTexturePixels implements AutoCloseable {
    private final Bitmap bitmap;
    private final byte[] pixels;
    private final int stride, sourceHeight, bytesPerPixel, nominalWidth, nominalHeight;
    private final BitmapRegionDecoder decoder;
    private final SceneBlockTexture.Rows blockRows;
    private Bitmap region;
    private int regionTop = -1;
    private int[] rowWindow;
    private int rowWindowTop = -1;
    private int rowWindowHeight;

    SceneTexturePixels(Bitmap bitmap) {
        this(bitmap, bitmap.getWidth(), bitmap.getHeight());
    }
    SceneTexturePixels(Bitmap bitmap, int nominalWidth, int nominalHeight) {
        this.bitmap = bitmap; pixels = null; stride = bitmap.getWidth(); sourceHeight = bitmap.getHeight();
        bytesPerPixel = 4; decoder = null; blockRows = null;
        this.nominalWidth = Math.max(1, nominalWidth);
        this.nominalHeight = Math.max(1, nominalHeight);
    }
    SceneTexturePixels(byte[] rgba, int stride) { this(rgba, stride, false); }
    SceneTexturePixels(byte[] pixels, int stride, boolean rgb) {
        bitmap = null; this.pixels = pixels; this.stride = stride; bytesPerPixel = rgb ? 3 : 4;
        sourceHeight = pixels.length / (stride * bytesPerPixel); decoder = null; blockRows = null;
        nominalWidth = stride; nominalHeight = sourceHeight;
    }
    SceneTexturePixels(SceneBlockTexture.Rows blocks, int width, int height) {
        bitmap = null; pixels = null; stride = width; sourceHeight = height;
        bytesPerPixel = 4; decoder = null; blockRows = blocks;
        nominalWidth = width; nominalHeight = height;
    }

    @SuppressWarnings("deprecation") // The byte-array overload with a shareable argument also runs on API 29.
    SceneTexturePixels(byte[] encoded, int width, int height) throws IOException {
        bitmap = null; pixels = null; stride = width; sourceHeight = height; bytesPerPixel = 4; blockRows = null;
        nominalWidth = width; nominalHeight = height;
        decoder = BitmapRegionDecoder.newInstance(encoded, 0, encoded.length, false);
        if (decoder == null || decoder.getWidth() != width || decoder.getHeight() != height) {
            if (decoder != null) {
                decoder.recycle();
            }
            throw new IOException(
                    AppLocale.tr("内嵌图片尺寸与 TEX 头不一致", "Embedded image dimensions do not match TEX header"));
        }
    }

    private void readRow(int[] row, int rowWidth, int y) throws IOException {
        if (bitmap != null || blockRows != null || decoder != null) {
            ensureWindow(y);
            System.arraycopy(rowWindow, (y - rowWindowTop) * stride, row, 0, rowWidth);
            return;
        }
        unpackRawRow(pixels, y * stride * bytesPerPixel, bytesPerPixel, row, 0, rowWidth);
    }

    private void ensureWindow(int y) throws IOException {
        if (rowWindow != null && y >= rowWindowTop && y < rowWindowTop + rowWindowHeight) {
            return;
        }
        if (bitmap != null) {
            int maxRows = Math.max(4, Math.min(64, (512 * 1024) / Math.max(1, stride)));
            int count = Math.min(maxRows, sourceHeight - y);
            int needed = count * stride;
            if (rowWindow == null || rowWindow.length < needed) {
                rowWindow = new int[needed];
            }
            rowWindowTop = y;
            rowWindowHeight = count;
            bitmap.getPixels(rowWindow, 0, stride, 0, y, stride, count);
            return;
        }
        if (blockRows != null) {
            int top = y & ~3;
            int maxRows = Math.max(4, Math.min(64, ((512 * 1024) / Math.max(1, stride)) & ~3));
            int count = Math.min(maxRows, sourceHeight - top);
            int needed = count * stride;
            if (rowWindow == null || rowWindow.length < needed) {
                rowWindow = new int[needed];
            }
            rowWindowTop = top;
            rowWindowHeight = count;
            if (blockRows.readArgbStrip(top, stride, count, rowWindow, 0, stride)) {
                return;
            }
            for (int r = 0; r < count; r += 4) {
                byte[] stripBytes = blockRows.read(top + r);
                int subRows = Math.min(4, count - r);
                int dst = r * stride;
                for (int sy = 0; sy < subRows; sy++) {
                    unpackRawRow(stripBytes, sy * stride * 4, 4, rowWindow, dst + sy * stride, stride);
                }
            }
            return;
        }
        if (region == null || y < regionTop || y >= regionTop + region.getHeight()) {
            if (region != null) { region.recycle(); region = null; }
            int regionHeight = Math.min(512, Math.max(1, 12 * 1024 * 1024 / Math.max(1, stride * 4)));
            regionTop = y;
            var options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            options.inPremultiplied = false;
            region = decoder.decodeRegion(new Rect(0, y, stride, Math.min(sourceHeight, y + regionHeight)), options);
            if (region == null || region.getWidth() < stride || region.getHeight() < 1) {
                if (region != null) { region.recycle(); region = null; }
                throw new IOException(AppLocale.tr("无法解码纹理分区", "Failed to decode texture region"));
            }
        }
        int maxRows = Math.max(4, Math.min(64, (512 * 1024) / Math.max(1, stride)));
        int available = region.getHeight() - (y - regionTop);
        if (available < 1) {
            throw new IOException(AppLocale.tr("无法解码纹理分区", "Failed to decode texture region"));
        }
        int count = Math.min(maxRows, available);
        int needed = count * stride;
        if (rowWindow == null || rowWindow.length < needed) {
            rowWindow = new int[needed];
        }
        rowWindowTop = y;
        rowWindowHeight = count;
        region.getPixels(rowWindow, 0, stride, 0, y - regionTop, stride, count);
    }

    private static void unpackRawRow(byte[] raw, int srcOffset, int bpp, int[] dest, int destOffset, int width) {
        if (bpp == 3) {
            for (int x = 0, o = srcOffset; x < width; x++, o += 3) {
                dest[destOffset + x] = 0xff000000
                        | (raw[o] & 255) << 16
                        | (raw[o + 1] & 255) << 8
                        | (raw[o + 2] & 255);
            }
        } else {
            for (int x = 0, o = srcOffset; x < width; x++, o += 4) {
                dest[destOffset + x] = (raw[o + 3] & 255) << 24
                        | (raw[o] & 255) << 16
                        | (raw[o + 1] & 255) << 8
                        | (raw[o + 2] & 255);
            }
        }
    }

    void write(OutputStream out, int sourceWidth, int sourceHeight, int width, int height,
               int paddedWidth, int paddedHeight, boolean raw, int workers, BooleanSupplier cancelled)
               throws IOException {
        if (!raw) {
            try { SceneNativeLibrary.load(); }
            catch (LinkageError error) {
                throw new IOException(AppLocale.tr("无法加载 ETC2 编码器", "Failed to load ETC2 encoder"), error);
            }
        }
        if (nominalWidth > 0 && (nominalWidth != stride || nominalHeight != this.sourceHeight)) {
            sourceWidth = Math.max(1, Math.min(stride, (int) Math.round((double) sourceWidth * stride / nominalWidth)));
            sourceHeight = Math.max(
                    1, Math.min(
                    this.sourceHeight, (int) Math.round((double) sourceHeight * this.sourceHeight / nominalHeight)));
        }
        boolean linear = sourceWidth != width || sourceHeight != height;
        int[] xFirst = linear ? new int[width] : null;
        int[] xSecond = linear ? new int[width] : null;
        int[] xW0 = linear ? new int[width] : null;
        int[] xW1 = linear ? new int[width] : null;
        if (linear) {
            fillSamples(sourceWidth, width, xFirst, xSecond, xW0, xW1);
        }

        int[] srcTop = linear ? new int[sourceWidth] : null;
        int[] srcBottom = linear ? new int[sourceWidth] : null;
        int cachedTopY = -1;
        int cachedBottomY = -1;

        int targetHeight = raw ? height : paddedHeight;
        int targetStride = raw ? width : paddedWidth;
        int batchHeight;
        if (raw) {
            int rawRows = Math.max(16, Math.min(128, (256 * 1024) / Math.max(1, width)));
            if (blockRows != null) {
                rawRows = Math.max(4, rawRows & ~3);
            }
            batchHeight = Math.min(height, rawRows);
        } else {
            int maxByRows = Math.max(32, Math.min(256, (1024 * 1024 / Math.max(1, paddedWidth)) & ~3));
            batchHeight = Math.min(paddedHeight, maxByRows);
        }

        int[] strip = new int[targetStride * batchHeight];
        byte[] encoded = new byte[raw ? width * 4 * batchHeight : paddedWidth * batchHeight];
        int[] rowView = null;

        for (int batchTop = 0; batchTop < targetHeight; batchTop += batchHeight) {
            ScenePackage.check(cancelled);
            int rows = Math.min(batchHeight, targetHeight - batchTop);
            int validRows = Math.max(0, Math.min(rows, height - batchTop));

            if (validRows > 0 && !linear && bitmap != null) {
                bitmap.getPixels(strip, 0, targetStride, 0, batchTop, width, validRows);
                if (targetStride > width) {
                    fillRightPadding(strip, targetStride, width, validRows);
                }
            } else if (validRows > 0 && !linear && blockRows != null
                    && blockRows.readArgbStrip(batchTop, width, validRows, strip, 0, targetStride)) {
                // Decoded directly into strip with C++ right-border padding.
            } else {
                for (int r = 0; r < validRows; r++) {
                    if ((r & 15) == 0) {
                        ScenePackage.check(cancelled);
                    }
                    int y = batchTop + r;
                    int dstOffset = r * targetStride;
                    if (linear) {
                        float point = (float) ((y + 0.5) * sourceHeight / height - 0.5);
                        int sy0 = Math.max(0, Math.min((int) Math.floor(point), sourceHeight - 1));
                        int sy1 = Math.min(sy0 + 1, sourceHeight - 1);
                        float fraction = Math.max(0f, point - sy0);
                        int yW0 = (int) Math.rint((1f - fraction) * 2048);
                        int yW1 = (int) Math.rint(fraction * 2048);
                        if (sy0 != cachedTopY) {
                            if (sy0 == cachedBottomY) {
                                int[] tmp = srcTop; srcTop = srcBottom; srcBottom = tmp;
                                cachedTopY = sy0; cachedBottomY = -1;
                            } else {
                                readRow(srcTop, sourceWidth, sy0);
                                cachedTopY = sy0;
                            }
                        }
                        if (sy1 != cachedBottomY) {
                            if (sy1 == cachedTopY) {
                                System.arraycopy(srcTop, 0, srcBottom, 0, sourceWidth);
                            } else {
                                readRow(srcBottom, sourceWidth, sy1);
                            }
                            cachedBottomY = sy1;
                        }
                        interpolateRow(srcTop, srcBottom, strip, dstOffset, width, xFirst, xSecond, xW0, xW1, yW0, yW1);
                    } else if (pixels != null) {
                        unpackRawRow(pixels, y * stride * bytesPerPixel, bytesPerPixel, strip, dstOffset, width);
                    } else {
                        if (rowView == null) {
                            rowView = new int[width];
                        }
                        readRow(rowView, width, y);
                        System.arraycopy(rowView, 0, strip, dstOffset, width);
                    }
                }
                if (validRows > 0 && targetStride > width) {
                    fillRightPadding(strip, targetStride, width, validRows);
                }
            }

            if (raw) {
                packRgba(strip, validRows * width, encoded);
                ScenePackage.check(cancelled);
                out.write(encoded, 0, validRows * width * 4);
            } else {
                if (validRows > 0 && validRows < rows) {
                    int lastValidOffset = (validRows - 1) * paddedWidth;
                    for (int r = validRows; r < rows; r++) {
                        System.arraycopy(strip, lastValidOffset, strip, r * paddedWidth, paddedWidth);
                    }
                }
                if (!encodeEtcRows(strip, paddedWidth, rows, workers, encoded)) {
                    throw new IOException(AppLocale.tr("无法编码 ETC2 纹理", "Failed to encode ETC2 texture"));
                }
                ScenePackage.check(cancelled);
                out.write(encoded, 0, paddedWidth * rows);
            }
        }
    }

    private static void fillRightPadding(int[] strip, int stride, int width, int validRows) {
        for (int r = 0; r < validRows; r++) {
            int offset = r * stride;
            Arrays.fill(strip, offset + width, offset + stride, strip[offset + width - 1] & 0x00ffffff);
        }
    }

    private static void packRgba(int[] argb, int count, byte[] out) {
        for (int i = 0, o = 0; i < count; i++, o += 4) {
            int c = argb[i];
            out[o] = (byte) (c >>> 16);
            out[o + 1] = (byte) (c >>> 8);
            out[o + 2] = (byte) c;
            out[o + 3] = (byte) (c >>> 24);
        }
    }

    private static void fillSamples(int source, int target, int[] xFirst, int[] xSecond, int[] xW0, int[] xW1) {
        for (int i = 0; i < target; i++) {
            float point = (float) ((i + 0.5) * source / target - 0.5);
            int first = Math.max(0, Math.min((int) Math.floor(point), source - 1));
            int second = Math.min(first + 1, source - 1);
            float fraction = Math.max(0f, point - first);
            xFirst[i] = first;
            xSecond[i] = second;
            xW0[i] = (int) Math.rint((1f - fraction) * 2048);
            xW1[i] = (int) Math.rint(fraction * 2048);
        }
    }

    private static void interpolateRow(int[] top, int[] bottom, int[] out, int outOffset, int width,
                                       int[] xFirst, int[] xSecond, int[] xW0, int[] xW1, int yW0, int yW1) {
        // OpenCV's 8-bit linear resize uses 11-bit coefficients and rounds after the vertical pass.
        for (int x = 0; x < width; x++) {
            int f = xFirst[x], s = xSecond[x], w0 = xW0[x], w1 = xW1[x];
            int t0 = top[f], t1 = top[s];
            int b0 = bottom[f], b1 = bottom[s];

            int aB = (t0 & 255) * w0 + (t1 & 255) * w1;
            int bB = (b0 & 255) * w0 + (b1 & 255) * w1;
            int cB = ((yW0 * (aB >> 4) >> 16) + (yW1 * (bB >> 4) >> 16) + 2) >> 2;

            int aG = ((t0 >>> 8) & 255) * w0 + ((t1 >>> 8) & 255) * w1;
            int bG = ((b0 >>> 8) & 255) * w0 + ((b1 >>> 8) & 255) * w1;
            int cG = ((yW0 * (aG >> 4) >> 16) + (yW1 * (bG >> 4) >> 16) + 2) >> 2;

            int aR = ((t0 >>> 16) & 255) * w0 + ((t1 >>> 16) & 255) * w1;
            int bR = ((b0 >>> 16) & 255) * w0 + ((b1 >>> 16) & 255) * w1;
            int cR = ((yW0 * (aR >> 4) >> 16) + (yW1 * (bR >> 4) >> 16) + 2) >> 2;

            int aA = (t0 >>> 24) * w0 + (t1 >>> 24) * w1;
            int bA = (b0 >>> 24) * w0 + (b1 >>> 24) * w1;
            int cA = ((yW0 * (aA >> 4) >> 16) + (yW1 * (bA >> 4) >> 16) + 2) >> 2;

            out[outOffset + x] = (cA << 24) | (cR << 16) | (cG << 8) | cB;
        }
    }

    @Override public synchronized void close() {
        if (bitmap != null && !bitmap.isRecycled()) {
            bitmap.recycle();
        }
        if (region != null && !region.isRecycled()) { region.recycle(); region = null; }
        if (decoder != null && !decoder.isRecycled()) {
            decoder.recycle();
        }
        rowWindow = null;
    }

    private static native boolean encodeEtcRows(int[] pixels, int width, int height, int workers, byte[] output);
}
