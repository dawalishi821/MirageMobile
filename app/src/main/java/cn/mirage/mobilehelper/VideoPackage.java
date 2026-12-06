package cn.mirage.mobilehelper;

import org.json.JSONObject;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import cn.mirage.mobilehelper.protocol.MobilePackage;

/** Streaming PKGM0014 writer ported from Mirage MobileMPKGExporter / MobilePackageArchive. */
final class VideoPackage {
    static final class ExportException extends IOException {
        ExportException(String message) {
            super(message);
        }
    }

    interface Progress {
        void update(String phase, long completed, long total);
    }

    static File export(File directory, File output, BooleanSupplier cancelled) throws Exception {
        return export(directory, output, cancelled, (phase, completed, total) -> {});
    }

    // Portable writer uses available bytes and leaves other applications' caches untouched.
    @android.annotation.SuppressLint("UsableSpace")
    static File export(File directory, File output, BooleanSupplier cancelled, Progress progress) throws Exception {
        Progress events = progress == null ? (phase, completed, total) -> {} : progress;
        PackageIo.ensureNoLinks(directory, AppLocale.tr("拒绝操作链接目录", "Symbolic link directories are not allowed"));
        File project = new File(directory, "project.json");
        PackageIo.ensureNoLinks(project, AppLocale.tr("拒绝读取链接文件", "Symbolic link files are not allowed"));
        if (project.length() > 1024 * 1024) {
            throw new ExportException(AppLocale.tr("project.json 过大", "project.json is too large"));
        }
        JSONObject source = SceneJson.parseObject(Files.readAllBytes(project.toPath()));
        if (!"video".equalsIgnoreCase(source.optString("type"))) {
            throw new ExportException(AppLocale.tr("该项目不是视频壁纸", "Item is not a video wallpaper"));
        }
        String videoName = source.getString("file").replace('\\', '/');
        String previewName = source.isNull("preview") ? "" : source.optString("preview", "").trim().replace('\\', '/');
        if (previewName.isEmpty()) {
            for (String candidate : new String[]{"preview.jpg", "preview.png", "preview.webp", "preview.gif"}) {
                File f = new File(directory, candidate);
                if (f.isFile() && f.length() > 0L) {
                    previewName = candidate;
                    break;
                }
            }
        }
        if (!MobilePackage.safeName(videoName) || !MobilePackage.safeName(previewName)
                || "project.json".equalsIgnoreCase(videoName)
                || "project.json".equalsIgnoreCase(previewName)
                || videoName.equalsIgnoreCase(previewName)) {
            throw new ExportException(AppLocale.tr("视频或预览路径无效", "Invalid video or preview path"));
        }
        if (videoName.getBytes(StandardCharsets.UTF_8).length > 1024
                || previewName.getBytes(StandardCharsets.UTF_8).length > 1024) {
            throw new ExportException(AppLocale.tr("视频或预览路径过长", "Video or preview path is too long"));
        }
        File video = PackageIo.containedNoLinks(
                directory, videoName, AppLocale.tr("视频路径不安全或含链接", "Video path is unsafe or contains a symlink"));
        File preview = PackageIo.containedNoLinks(
                directory, previewName, AppLocale.tr("预览路径不安全或含链接", "Preview path is unsafe or contains a symlink"));
        if (!preview.isFile() || preview.length() <= 0L) {
            for (String candidate : new String[]{"preview.jpg", "preview.png", "preview.webp", "preview.gif"}) {
                if (candidate.equalsIgnoreCase(videoName)) {
                    continue;
                }
                File f = PackageIo.containedNoLinks(
                        directory, candidate,
                        AppLocale.tr("预览路径不安全或含链接", "Preview path is unsafe or contains a symlink"));
                if (f.isFile() && f.length() > 0L) {
                    previewName = candidate;
                    preview = f;
                    break;
                }
            }
        }
        if (!video.isFile() || video.length() <= 0L || !preview.isFile() || preview.length() <= 0L) {
            throw new ExportException(AppLocale.tr("视频或预览文件缺失或为空", "Video or preview file is missing or empty"));
        }
        JSONObject meta = new JSONObject()
                .put("title", source.optString("title", AppLocale.tr("视频壁纸", "Video Wallpaper")))
                .put("type", "video").put("file", videoName).put("preview", previewName)
                .put("contentrating", source.opt("contentrating")).put("description", source.opt("description"));
        if (!source.isNull("workshopid")) {
            meta.put("workshopid", source.opt("workshopid"));
        }
        if (!source.isNull("tags")) {
            meta.put("tags", source.opt("tags"));
        }
        if (source.has("mirage_baked")) {
            meta.put("mirage_baked", source.optBoolean("mirage_baked", false));
        }
        byte[] json = meta.toString().getBytes(StandardCharsets.UTF_8);
        String[] names = {videoName, previewName, "project.json"};
        long[] sizes = {video.length(), preview.length(), json.length};
        long size = 16;
        for (int index = 0; index < 3; index++) {
            size += 12 + names[index].getBytes(StandardCharsets.UTF_8).length + sizes[index];
        }
        if (size > 0xffff_ffffL) {
            throw new ExportException(
                    AppLocale.tr("移动端 MPKG 超过 4 GB 格式限制", "Mobile MPKG exceeds the 4 GB format limit"));
        }
        long totalBytes = sizes[0] + sizes[1] + sizes[2];
        long[] written = {0};
        long[] lastReport = {0};
        events.update(AppLocale.tr("正在创建视频 MPKG…", "Creating video MPKG…"), 0, totalBytes);
        File parent = output.getAbsoluteFile().getParentFile();
        parent.mkdirs();
        if (parent.getUsableSpace() < size + 1024 * 1024) {
            throw new ExportException(AppLocale.tr("剩余空间不足以创建 MPKG", "Insufficient free space to create MPKG"));
        }
        File temporary = new File(parent, "." + output.getName() + "." + UUID.randomUUID() + ".tmp");
        PackageIo.ensureNoLinks(temporary, AppLocale.tr("拒绝写入链接文件", "Refusing to write symbolic link file"));
        try {
            try (FileOutputStream fileOut = new FileOutputStream(temporary)) {
                BufferedOutputStream header = new BufferedOutputStream(fileOut, 8192);
                PackageIo.writeWord(header, 8);
                header.write("PKGM0014".getBytes(StandardCharsets.US_ASCII));
                PackageIo.writeWord(header, 3);
                long offset = 0;
                for (int index = 0; index < 3; index++) {
                    byte[] name = names[index].getBytes(StandardCharsets.UTF_8);
                    PackageIo.writeWord(header, name.length);
                    header.write(name);
                    PackageIo.writeWord(header, offset);
                    PackageIo.writeWord(header, sizes[index]);
                    offset += sizes[index];
                }
                header.flush();
                FileChannel outChannel = fileOut.getChannel();
                ByteBuffer fallback = ByteBuffer.allocate(128 * 1024);
                File[] assets = {video, preview};
                for (int assetIndex = 0; assetIndex < assets.length; assetIndex++) {
                    File asset = assets[assetIndex];
                    long expectedSize = sizes[assetIndex];
                    try (FileChannel inChannel = FileChannel.open(asset.toPath(), StandardOpenOption.READ)) {
                        PackageIo.copyRange(inChannel, 0, expectedSize, outChannel, fallback, cancelled,
                                AppLocale.tr("转换已暂停", "Conversion paused"), chunk -> {
                            written[0] += chunk;
                            long now = System.nanoTime();
                            if (now - lastReport[0] >= 150_000_000L || written[0] >= sizes[0] + sizes[1]) {
                                lastReport[0] = now;
                                events.update(
                                        AppLocale.tr("正在创建视频 MPKG…", "Creating video MPKG…"), written[0], totalBytes);
                            }
                        });
                    }
                }
                fileOut.write(json);
                fileOut.getFD().sync();
                written[0] += json.length;
                events.update(AppLocale.tr("正在校验 MPKG…", "Verifying MPKG…"), written[0], totalBytes);
            }
            MobilePackage.inspect(temporary);
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw new IOException(AppLocale.tr("转换已暂停", "Conversion paused"));
            }
            try {
                Files.move(
                        temporary.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException fallbackMove) {
                Files.move(temporary.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return output;
        } finally { Files.deleteIfExists(temporary.toPath()); }
    }
}
