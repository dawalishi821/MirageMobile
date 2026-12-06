package cn.mirage.scene;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Saves captured wallpaper preview frames as PNG images in the user's Gallery. */
final class PreviewFrameSaver {
    private static final int MAX_STEM_CODE_POINTS = 48;

    private PreviewFrameSaver() {}

    static void savePngToGallery(
            Context context, Bitmap bitmap, String title, String sceneId) throws IOException {
        if (context == null || bitmap == null || bitmap.isRecycled()) {
            throw new IOException("No valid bitmap available to save");
        }
        final ContentResolver resolver = context.getContentResolver();
        if (resolver == null) {
            throw new IOException("ContentResolver is unavailable");
        }
        final String timestamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        final String displayName = buildFileStem(title, sceneId) + "-" + timestamp + ".png";

        final ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Mirage");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);

        final Uri collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        final Uri destination = resolver.insert(collection, values);
        if (destination == null) {
            throw new IOException("Failed to create MediaStore image entry");
        }
        try {
            final OutputStream rawOut = resolver.openOutputStream(destination);
            if (rawOut == null) {
                throw new IOException("Failed to open output stream for MediaStore image");
            }
            try (BufferedOutputStream out = new BufferedOutputStream(rawOut)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw new IOException("Bitmap PNG compression failed");
                }
                out.flush();
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(destination, values, null, null) != 1) {
                throw new IOException("Failed to publish MediaStore image");
            }
        } catch (IOException | RuntimeException error) {
            try {
                resolver.delete(destination, null, null);
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
            if (error instanceof IOException ioError) {
                throw ioError;
            }
            throw new IOException("Failed to save image to Gallery", error);
        }
    }

    private static String buildFileStem(String title, String sceneId) {
        final String cleanTitle = sanitizeStem(title);
        if (!cleanTitle.isEmpty()) {
            return cleanTitle;
        }
        final String cleanId = sanitizeStem(sceneId);
        return cleanId.isEmpty() ? "wallpaper" : cleanId;
    }

    private static String sanitizeStem(String raw) {
        if (raw == null) {
            return "";
        }
        final String sanitized = raw.replaceAll("[\\p{Cntrl}\\p{Cf}\\\\/:*?\"<>|]", "_").trim();
        final int end = sanitized.offsetByCodePoints(
                0, Math.min(MAX_STEM_CODE_POINTS, sanitized.codePointCount(0, sanitized.length())));
        return sanitized.substring(0, end).replaceAll("^[. ]+|[. ]+$", "");
    }
}
