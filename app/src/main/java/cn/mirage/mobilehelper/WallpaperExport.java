package cn.mirage.mobilehelper;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import cn.mirage.mobilehelper.protocol.MobilePackage;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class WallpaperExport {
    enum Format {
        ORIGINAL("导出原壁纸", "Export Original Wallpaper", ".zip", "application/zip"),
        MPKG("导出 MPKG", "Export MPKG", ".mpkg", "application/octet-stream");

        final String zhLabel, enLabel, extension, mimeType;

        Format(String zhLabel, String enLabel, String extension, String mimeType) {
            this.zhLabel = zhLabel;
            this.enLabel = enLabel;
            this.extension = extension;
            this.mimeType = mimeType;
        }

        String label() {
            return AppLocale.tr(zhLabel, enLabel);
        }

        String fileName(WorkshopTasks.Downloaded item) {
            return fileStem(item.title, item.id) + extension;
        }
    }

    private static String fileStem(String title, String id) {
        String rawTitle = title == null ? "" : title;
        String safeId = (id == null || id.trim().isEmpty()) ? "wallpaper" : id.trim();
        String safeTitle = rawTitle.replaceAll("[\\p{Cntrl}\\p{Cf}\\\\/:*?\"<>|]", "_").trim();
        int end = safeTitle.offsetByCodePoints(0, Math.min(48, safeTitle.codePointCount(0, safeTitle.length())));
        safeTitle = safeTitle.substring(0, end).replaceAll("^[. ]+|[. ]+$", "");
        return safeTitle.isEmpty() ? safeId : safeTitle + "-" + safeId;
    }

    static void writeDocument(Context context, String id, Uri destination, Format format) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        try {
            WorkshopTasks.reserveShared(id, () -> Thread.currentThread().isInterrupted());
            try {
                WorkshopTasks.Downloaded item = WorkshopTasks.find(context, id);
                if (item == null) {
                    throw new IOException(AppLocale.tr("本机壁纸文件已不存在", "Local wallpaper files no longer exist"));
                }
                if (format == Format.ORIGINAL) {
                    if (item.directory == null) {
                        throw new IOException(AppLocale.tr("原壁纸文件已不存在", "Original wallpaper files no longer exist"));
                    }
                    try (OutputStream output = openOutput(resolver, destination)) {
                        writeSourceZip(item.directory.toPath(), output);
                    }
                } else {
                    if (item.packageFile == null) {
                        throw new IOException(AppLocale.tr("本机 MPKG 文件已不存在", "Local MPKG file no longer exists"));
                    }
                    try (OutputStream output = openOutput(resolver, destination)) {
                        copyInterruptibly(item.packageFile.toPath(), output);
                    }
                }
            } finally {
                WorkshopTasks.releaseShared(Set.of(id));
            }
        } catch (Exception error) {
            // ACTION_CREATE_DOCUMENT creates a 0-byte document before writeDocument runs; remove it on any failure.
            try { DocumentsContract.deleteDocument(resolver, destination); }
            catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
            throw error;
        }
    }

    private static void copyInterruptibly(Path file, OutputStream output) throws IOException {
        byte[] buf = new byte[128 * 1024];
        try (var in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buf)) != -1) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException(AppLocale.tr("导出已取消", "Export cancelled"));
                }
                if (read > 0) {
                    output.write(buf, 0, read);
                }
            }
        }
    }

    static void writeSourceZip(Path root, OutputStream output) throws IOException {
        try (var zip = new ZipOutputStream(new BufferedOutputStream(output))) {
            zip.setLevel(Deflater.BEST_SPEED);
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    if (attributes.isRegularFile()) {
                        addFile(zip, file, "source/" + root.relativize(file));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private static boolean alreadyCompressed(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        return switch (name.substring(dot + 1).toLowerCase(Locale.ROOT)) {
            case "mp4", "m4v", "webm", "mkv", "jpg", "jpeg", "png", "webp", "gif",
                 "mp3", "ogg", "aac", "m4a", "zip", "mpkg" -> true;
            default -> false;
        };
    }

    private static void addFile(ZipOutputStream zip, Path file, String name) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException(AppLocale.tr("导出已取消", "Export cancelled"));
        }
        if (!MobilePackage.safeName(name)) {
            throw new IOException(AppLocale.tr("壁纸文件路径无效", "Invalid wallpaper file path"));
        }
        ZipEntry entry = new ZipEntry(name);
        if (alreadyCompressed(name)) {
            var crc = new java.util.zip.CRC32();
            long bytes = 0;
            byte[] buf = new byte[65536];
            try (var in = Files.newInputStream(file)) {
                for (int read; (read = in.read(buf)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException(AppLocale.tr("导出已取消", "Export cancelled"));
                    }
                    if (read > 0) { crc.update(buf, 0, read); bytes += read; }
                }
            }
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(bytes);
            entry.setCompressedSize(bytes);
            entry.setCrc(crc.getValue());
        }
        zip.putNextEntry(entry);
        copyInterruptibly(file, zip);
        zip.closeEntry();
    }

    static void saveVideo(Context context, String id) throws Exception {
        WorkshopTasks.reserveShared(id, () -> Thread.currentThread().isInterrupted());
        try {
            WorkshopTasks.Downloaded item = WorkshopTasks.find(context, id);
            WorkshopTasks.VideoSource video = item == null ? null : item.videoSource();
            if (video == null || video.length() <= 0) {
                throw new IOException(AppLocale.tr("找不到可导出的视频", "No exportable video found"));
            }
            try (var input = new FileInputStream(video.file())) {
                saveStreamVideoToGallery(
                        context,
                        input,
                        video.file(),
                        video.offset(),
                        video.length(),
                        video.name(),
                        video.title(),
                        id);
            }
        } finally {
            WorkshopTasks.releaseShared(Set.of(id));
        }
    }

    static void saveFileVideoToGallery(Context context, File videoFile, String title, String id) throws IOException {
        if (videoFile == null || !videoFile.isFile() || videoFile.length() <= 0L) {
            throw new IOException(AppLocale.tr("找不到可导出的视频", "No exportable video found"));
        }
        try (var input = new FileInputStream(videoFile)) {
            saveStreamVideoToGallery(
                    context,
                    input,
                    videoFile,
                    0L,
                    videoFile.length(),
                    videoFile.getName(),
                    title,
                    id);
        }
    }

    private static void saveStreamVideoToGallery(
            Context context,
            FileInputStream input,
            File sourceFile,
            long offset,
            long length,
            String rawName,
            String title,
            String id) throws IOException {
        String originalName = new File(rawName != null ? rawName : sourceFile.getName()).getName();
        int dot = originalName.lastIndexOf('.');
        String extension = dot < 0 ? "" : originalName.substring(dot + 1).toLowerCase(Locale.ROOT);
        MimeTypeMap types = MimeTypeMap.getSingleton();
        String mime = types.getMimeTypeFromExtension(extension);
        if (mime == null || !mime.startsWith("video/")) {
            try (var metadata = new MediaMetadataRetriever()) {
                metadata.setDataSource(input.getFD(), offset, length);
                mime = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
            }
            if (mime == null || !mime.startsWith("video/")) {
                throw new IOException(AppLocale.tr("无法识别视频格式", "Unrecognized video format"));
            }
            extension = types.getExtensionFromMimeType(mime);
            if (extension == null || extension.isEmpty()) {
                extension = fallbackVideoExtension(mime);
            }
        }
        String name = fileStem(title, id)
                + (extension == null || extension.isEmpty() ? "" : "." + extension);
        input.getChannel().position(offset);
        publishVideo(context.getContentResolver(), name, mime, input, length);
    }

    static String fallbackVideoExtension(String mime) {
        if (mime == null) {
            return "";
        }
        return switch (mime.toLowerCase(Locale.ROOT)) {
            case "video/mp4", "video/m4v", "video/x-m4v" -> "mp4";
            case "video/webm" -> "webm";
            case "video/x-matroska", "video/matroska" -> "mkv";
            case "video/quicktime" -> "mov";
            case "video/x-msvideo", "video/avi" -> "avi";
            case "video/mp2t" -> "ts";
            case "video/3gpp" -> "3gp";
            default -> "";
        };
    }

    private static void publishVideo(
            ContentResolver resolver, String name, String mime, FileInputStream input, long length)
            throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Video.Media.MIME_TYPE, mime);
        values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Mirage");
        values.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri destination = resolver.insert(
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (destination == null) {
            throw new IOException(AppLocale.tr("无法创建相册视频", "Failed to create Gallery video"));
        }
        try {
            try (OutputStream output = openOutput(resolver, destination)) {
                byte[] buffer = new byte[128 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException(AppLocale.tr("导出已取消", "Export cancelled"));
                    }
                    int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) {
                        throw new EOFException(AppLocale.tr("视频文件不完整", "Incomplete video file"));
                    }
                    output.write(buffer, 0, count);
                    remaining -= count;
                }
            }
            values.clear();
            values.put(MediaStore.Video.Media.IS_PENDING, 0);
            if (resolver.update(destination, values, null, null) != 1) {
                throw new IOException(AppLocale.tr("无法发布相册视频", "Failed to publish Gallery video"));
            }
        } catch (Exception error) {
            try { resolver.delete(destination, null, null); }
            catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
            throw error;
        }
    }

    private static OutputStream openOutput(ContentResolver resolver, Uri destination) throws IOException {
        OutputStream output = resolver.openOutputStream(destination);
        if (output == null) {
            throw new IOException(AppLocale.tr("无法打开导出位置", "Failed to open export destination"));
        }
        return output;
    }
}
