package cn.mirage.scene;

import android.app.WallpaperColors;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.StatFs;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Disk staging, atomic move, free-space validation, and Material You palette extraction helpers
 * extracted from {@link VideoWallpaperState}.
 */
final class VideoWallpaperMediaHelper {
    private static final String TAG = "MirageScene";
    private static final long MIN_FREE_HEADROOM_BYTES = 16L * 1024L * 1024L;
    private static final int COPY_BUFFER_BYTES = 128 * 1024;
    private static final int MAX_PALETTE_DIM = 160;

    private VideoWallpaperMediaHelper() {}

    static void checkAvailableSpace(File dir, long neededBytes) throws IOException {
        try {
            final StatFs stat = new StatFs(dir.getAbsolutePath());
            final long available = stat.getAvailableBytes();
            final long required = (Long.MAX_VALUE - neededBytes < MIN_FREE_HEADROOM_BYTES)
                    ? Long.MAX_VALUE
                    : neededBytes + MIN_FREE_HEADROOM_BYTES;
            if (available < required) {
                throw new IOException(SceneLocale.tr(
                        "存储空间不足，无法应用视频壁纸",
                        "Insufficient storage space to apply video wallpaper"));
            }
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "StatFs check skipped: " + e.getMessage());
        }
    }

    static void copyRangeSync(File sourceFile, long offset, long length, File destination)
            throws IOException {
        final byte[] buf = new byte[COPY_BUFFER_BYTES];
        try (FileInputStream in = new FileInputStream(sourceFile);
             FileOutputStream out = new FileOutputStream(destination)) {
            if (offset > 0L) {
                in.getChannel().position(offset);
            }
            long remaining = length;
            while (remaining > 0L) {
                final int toRead = (int) Math.min(buf.length, remaining);
                final int read = in.read(buf, 0, toRead);
                if (read < 0) {
                    throw new IOException(SceneLocale.tr(
                            "视频文件数据不完整", "Incomplete video file data"));
                }
                if (read > 0) {
                    out.write(buf, 0, read);
                    remaining -= read;
                }
            }
            out.flush();
            out.getFD().sync();
        }
    }

    static void moveAtomicOrReplace(File src, File dst) throws IOException {
        try {
            Files.move(
                    src.toPath(),
                    dst.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void deleteQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
            // Best-effort cleanup of stale staged files.
        }
    }

    static int[] extractPalette(File previewFile, File stagedVideo) {
        Bitmap bmp = decodeDownsampledBitmap(previewFile);
        if (bmp == null) {
            bmp = extractVideoFirstFrame(stagedVideo);
        }
        if (bmp == null) {
            return null;
        }
        try {
            final WallpaperColors wc = WallpaperColors.fromBitmap(bmp);
            final int primary = wc.getPrimaryColor().toArgb();
            final Color sec = wc.getSecondaryColor();
            final Color ter = wc.getTertiaryColor();
            final int secondary = sec != null ? sec.toArgb() : primary;
            final int tertiary = ter != null ? ter.toArgb() : secondary;
            final int hints = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? wc.getColorHints() : 0;
            return new int[]{primary, secondary, tertiary, hints};
        } catch (RuntimeException ignored) {
            return null;
        } finally {
            bmp.recycle();
        }
    }

    private static Bitmap decodeDownsampledBitmap(File previewFile) {
        if (previewFile == null
                || !previewFile.isFile()
                || Files.isSymbolicLink(previewFile.toPath())) {
            return null;
        }
        try {
            final BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(previewFile.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            int sample = 1;
            int w = bounds.outWidth;
            int h = bounds.outHeight;
            while (w > MAX_PALETTE_DIM || h > MAX_PALETTE_DIM) {
                sample *= 2;
                w /= 2;
                h /= 2;
            }
            final BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeFile(previewFile.getAbsolutePath(), opts);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static Bitmap extractVideoFirstFrame(File videoFile) {
        if (videoFile == null || Files.isSymbolicLink(videoFile.toPath()) || !videoFile.isFile()) {
            return null;
        }
        try (MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
            retriever.setDataSource(videoFile.getAbsolutePath());
            final Bitmap scaled = retriever.getScaledFrameAtTime(
                    0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MAX_PALETTE_DIM, MAX_PALETTE_DIM);
            return scaled != null ? scaled : retriever.getFrameAtTime(0L);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }
}
