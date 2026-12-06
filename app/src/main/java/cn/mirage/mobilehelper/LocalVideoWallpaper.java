package cn.mirage.mobilehelper;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.util.Log;
import android.webkit.MimeTypeMap;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class LocalVideoWallpaper {
    static final long AUTOMATIC_COVER = -1;
    private static final String STAGING_PREFIX = ".import-";
    private static final long MAX_PACKAGE_SIZE = 0xffff_ffffL;
    private static final Object CLEANUP_LOCK = new Object();
    private static final java.util.Set<String> ACTIVE_STAGES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    interface Progress {
        void update(String phase, long completed, long total);
    }

    static final class ImportCancelled extends IOException {
        ImportCancelled() { super(AppLocale.tr("已取消导入", "Import cancelled")); }
    }

    static final class ImportError extends IOException {
        ImportError(String message) { super(message); }
        ImportError(String message, Throwable cause) { super(message, cause); }
    }

    static String displayName(ContentResolver resolver, Uri video) {
        try (var cursor = resolver.query(video, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getString(0);
            }
        } catch (RuntimeException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
        return "";
    }

    private static long querySize(ContentResolver resolver, Uri uri) {
        try (var cursor = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                long size = cursor.getLong(0);
                if (size >= 0) {
                    return size;
                }
            }
        } catch (RuntimeException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
        try (AssetFileDescriptor afd = resolver.openAssetFileDescriptor(uri, "r")) {
            if (afd != null && afd.getLength() >= 0) {
                return afd.getLength();
            }
        } catch (IOException | RuntimeException ignored) {
            // Ignored: optional read or probe failed; fallback applies.
        }
        return -1;
    }

    private static String safeMimeType(ContentResolver resolver, Uri uri) {
        try { return resolver.getType(uri); }
        catch (RuntimeException ignored) { return null; }
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws ImportCancelled {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new ImportCancelled();
        }
    }

    // Leaves other applications' caches untouched; Android storage grants free-space check via usablespace.
    @android.annotation.SuppressLint("UsableSpace")
    static void importVideo(Context context, Uri uri, String title, String description, String rating,
                            long coverTimeMs, BooleanSupplier cancelled, Progress progress) throws Exception {
        BooleanSupplier stop = cancelled == null ? () -> false : cancelled;
        Progress events = progress == null ? (phase, completed, total) -> {} : progress;
        checkCancelled(stop);

        var resolver = context.getContentResolver();
        long declaredSize = querySize(resolver, uri);
        if (declaredSize == 0) {
            throw new ImportError(AppLocale.tr("所选视频文件为空", "Selected video file is empty"));
        }
        if (declaredSize >= MAX_PACKAGE_SIZE) {
            throw new ImportError(AppLocale.tr("视频超过 MPKG 的 4 GB 大小限制", "Video exceeds MPKG's 4 GB size limit"));
        }

        var local = WorkshopTasks.localRoot(WorkshopTasks.root(context)).toPath();
        if (Files.isSymbolicLink(local)) {
            throw new IOException(AppLocale.tr("本地壁纸目录无效", "Invalid local wallpaper directory"));
        }
        Files.createDirectories(local);
        synchronized (CLEANUP_LOCK) {
            File[] abandoned = local.toFile().listFiles((dir, name) -> name.startsWith(STAGING_PREFIX));
            if (abandoned != null) {
                for (File folder : abandoned) {
                    if (!ACTIVE_STAGES.contains(folder.getName())) {
                        cleanStage(folder);
                    }
                }
            }
        }
        if (declaredSize > 0 && local.toFile().getUsableSpace() < declaredSize * 2 + 4L * 1024 * 1024) {
            throw new ImportError(AppLocale.tr(
                    "剩余存储空间不足（导入约需视频体积 2 倍空间）",
                    "Insufficient storage space (import needs ~2x video size)"));
        }

        Path stage = Files.createTempDirectory(local, STAGING_PREFIX);
        String stageName = stage.getFileName().toString();
        ACTIVE_STAGES.add(stageName);
        try {
            Path source = Files.createDirectory(stage.resolve(WorkshopTasks.LOCAL_SOURCE));
            Path incoming = stage.resolve("video-input");
            long copiedSize = copyVideo(resolver, uri, incoming, declaredSize, stop, events);
            checkCancelled(stop);
            events.update(AppLocale.tr("正在生成封面…", "Generating cover…"),
                    declaredSize > 0 ? copiedSize : 0, declaredSize > 0 ? copiedSize * 2 : 0);
            String filename = displayName(resolver, uri);
            String uriMime = safeMimeType(resolver, uri);
            String extension = createPreview(incoming, source.resolve("preview.jpg"), filename, uriMime, coverTimeMs);
            checkCancelled(stop);
            String videoName = "video." + extension;
            Files.move(incoming, source.resolve(videoName));

            var project = new JSONObject().put("title", title).put("description", description)
                    .put("contentrating", rating).put("type", "video")
                    .put("file", videoName).put("preview", "preview.jpg");
            Files.write(source.resolve("project.json"), project.toString().getBytes(StandardCharsets.UTF_8));
            try {
                VideoPackage.export(source.toFile(), stage.resolve(WorkshopTasks.LOCAL_PACKAGE).toFile(), stop,
                        (phase, completed, total) -> events.update(
                                AppLocale.tr("正在生成 MPKG…", "Building MPKG…"),
                                copiedSize + completed, copiedSize + Math.max(total, copiedSize)));
            } catch (IOException error) {
                if (stop.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    throw new ImportCancelled();
                }
                if (error instanceof VideoPackage.ExportException) {
                    throw new ImportError(error.getMessage(), error);
                }
                throw error;
            }
            checkCancelled(stop);
            String id = "local-" + UUID.randomUUID().toString().replace("-", "");
            try {
                Files.move(stage, local.resolve(id), StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException fallbackMove) {
                Files.move(stage, local.resolve(id));
            }
        } finally {
            ACTIVE_STAGES.remove(stageName);
            cleanStage(stage.toFile());
        }
    }

    private static long copyVideo(ContentResolver resolver, Uri uri, Path target, long declaredSize,
                                  BooleanSupplier cancelled, Progress events) throws IOException {
        try (var input = resolver.openInputStream(uri)) {
            if (input == null) {
                throw new ImportError(AppLocale.tr("无法打开所选视频", "Unable to open selected video"));
            }
            try (var output = Files.newOutputStream(target)) {
                byte[] buffer = new byte[128 * 1024];
                long size = 0;
                long total = declaredSize > 0 ? declaredSize * 2 : 0;
                long lastReport = 0;
                events.update(AppLocale.tr("正在复制视频…", "Copying video…"), 0, total);
                int count;
                while ((count = input.read(buffer)) != -1) {
                    checkCancelled(cancelled);
                    size += count;
                    if (size >= MAX_PACKAGE_SIZE) {
                        throw new ImportError(
                                AppLocale.tr("视频超过 MPKG 的 4 GB 大小限制", "Video exceeds MPKG's 4 GB size limit"));
                    }
                    output.write(buffer, 0, count);
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastReport >= 100) {
                        lastReport = now;
                        events.update(AppLocale.tr("正在复制视频…", "Copying video…"),
                                declaredSize > 0 ? Math.min(size, declaredSize) : 0, total);
                    }
                }
                if (size == 0) {
                    throw new ImportError(AppLocale.tr("所选视频文件为空", "Selected video file is empty"));
                }
                events.update(AppLocale.tr("正在复制视频…", "Copying video…"),
                        declaredSize > 0 ? Math.min(size, declaredSize) : 0, total);
                return size;
            }
        } catch (SecurityException error) {
            throw new ImportError(
                    AppLocale.tr("视频访问权限已失效，请重新选择视频", "Video permission expired; please re-select the video"), error);
        }
    }

    static Bitmap frameAt(MediaMetadataRetriever metadata, long timeMs, int edge) {
        return frameAt(metadata, timeMs, edge, true);
    }

    static Bitmap frameAt(MediaMetadataRetriever metadata, long timeMs, int edge, boolean exact) {
        long timeUs = Math.max(0, timeMs) * 1_000;
        Bitmap frame = metadata.getScaledFrameAtTime(timeUs,
                exact ? MediaMetadataRetriever.OPTION_CLOSEST : MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                edge, edge);
        if (frame == null && exact) {
            frame = metadata.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, edge, edge);
        }
        if (frame == null && timeMs == AUTOMATIC_COVER) {
            return metadata.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_NEXT_SYNC, edge, edge);
        }
        return frame;
    }

    static long durationMs(MediaMetadataRetriever metadata) {
        String value = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
        try { return value == null ? 0 : Math.max(0, Long.parseLong(value)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static String createPreview(Path video, Path preview, String filename, String uriMime,
                                        long coverTimeMs) throws IOException {
        try (var metadata = new MediaMetadataRetriever()) {
            metadata.setDataSource(video.toString());
            if (!"yes".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))) {
                throw new ImportError(AppLocale.tr("所选文件没有可读取的视频画面", "Selected file contains no readable video track"));
            }
            Bitmap frame = frameAt(metadata, coverTimeMs, 960, true);
            if (frame == null) {
                throw new ImportError(coverTimeMs == AUTOMATIC_COVER
                        ? AppLocale.tr("无法解码所选视频", "Failed to decode selected video")
                        : AppLocale.tr(
                        "无法读取所选封面，请另选一帧或使用自动封面",
                        "Failed to read selected cover frame; choose another or use automatic cover"));
            }
            try (var output = Files.newOutputStream(preview)) {
                if (!frame.compress(Bitmap.CompressFormat.JPEG, 88, output)) {
                    throw new IOException(AppLocale.tr("无法写入视频封面", "Failed to write video cover"));
                }
            } finally {
                frame.recycle();
            }

            String mime = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
            MimeTypeMap types = MimeTypeMap.getSingleton();
            int dot = filename.lastIndexOf('.');
            String original = dot >= 0 ? filename.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
            String originalMime = types.getMimeTypeFromExtension(original);
            boolean validOriginal = original.matches("[a-z0-9]{1,10}")
                    && originalMime != null && originalMime.startsWith("video/");
            if (validOriginal && (mime == null || !mime.startsWith("video/") || mime.equals(originalMime))) {
                return original;
            }
            String extension = extensionFromMime(types, mime);
            if (extension != null) {
                return extension;
            }
            extension = extensionFromMime(types, uriMime);
            if (extension != null) {
                return extension;
            }
            if (validOriginal) {
                return original;
            }
            throw new ImportError(AppLocale.tr("无法识别视频格式", "Unrecognized video format"));
        } catch (ImportError error) {
            throw error;
        } catch (RuntimeException error) {
            throw new ImportError(AppLocale.tr("无法读取所选视频", "Failed to read selected video"), error);
        }
    }

    private static String extensionFromMime(MimeTypeMap types, String mime) {
        if (mime == null) {
            return null;
        }
        String normalized = mime.toLowerCase(Locale.ROOT);
        if (!normalized.startsWith("video/")) {
            return null;
        }
        String extension = types.getExtensionFromMimeType(normalized);
        if (extension == null) {
            extension = switch (normalized) {
                case "video/mp4" -> "mp4";
                case "video/webm" -> "webm";
                case "video/x-matroska" -> "mkv";
                case "video/quicktime" -> "mov";
                case "video/3gpp" -> "3gp";
                case "video/mp2ts" -> "ts";
                default -> null;
            };
        }
        return extension != null && extension.matches("[a-z0-9]{1,10}") ? extension : null;
    }

    private static void cleanStage(File stage) {
        try { WorkshopTasks.deleteTree(stage); }
        catch (Exception error) { Log.w("MirageVideoImport", "Could not remove incomplete import", error); }
    }
}
