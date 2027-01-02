package cn.mirage.mobilehelper;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import cn.mirage.mobilehelper.protocol.MobilePackage;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/** Imports an exported source ZIP or a converted MPKG into the local wallpaper library. */
final class LocalWallpaperImport {
    private static final int MAX_ENTRIES = 100_000;
    private static final long MAX_BYTES = 4L * 1024L * 1024L * 1024L;
    private static final int BUFFER_SIZE = 256 * 1024;

    private LocalWallpaperImport() {}

    static WallpaperIngestor.Result importArchive(Context context, Uri uri) throws Exception {
        if (context == null || uri == null) {
            throw new IOException(AppLocale.tr("未选择要导入的文件", "No file selected to import"));
        }
        ContentResolver resolver = context.getContentResolver();
        if (resolver == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            throw new IOException(AppLocale.tr(
                    "无法读取所选文件，请重新选择", "Unable to read selected file; choose again"));
        }
        File cacheRoot = new File(context.getCacheDir(), "wallpaper-import");
        if (!cacheRoot.isDirectory() && !cacheRoot.mkdirs()) {
            throw new IOException(AppLocale.tr(
                    "无法创建导入缓存目录", "Unable to create import cache directory"));
        }
        File archive = File.createTempFile("archive-", ".tmp", cacheRoot);
        File stage = null;
        try {
            copyUri(resolver, uri, archive);
            stage = Files.createTempDirectory(cacheRoot.toPath(), "stage-").toFile();
            try {
                if (isMpkg(archive)) {
                    extractMpkg(archive, stage);
                } else {
                    extractZip(archive, stage);
                }
            } catch (ZipException error) {
                throw new IOException(AppLocale.tr(
                        "不是有效的 ZIP 或 MPKG 文件", "Not a valid ZIP or MPKG file"), error);
            }
            return WallpaperIngestor.ingestDirectory(
                    context, stage, WallpaperIngestor.Request.local("Unknown"), () -> false);
        } finally {
            PackageIo.deleteTreeQuietly(archive);
            if (stage != null) {
                PackageIo.deleteTreeQuietly(stage);
            }
        }
    }

    private static void copyUri(ContentResolver resolver, Uri uri, File destination) throws IOException {
        long total = 0L;
        try (InputStream input = resolver.openInputStream(uri)) {
            if (input == null) {
                throw new IOException(AppLocale.tr(
                        "无法读取所选文件，请重新选择", "Unable to read selected file; choose again"));
            }
            try (OutputStream output = new BufferedOutputStream(new FileOutputStream(destination))) {
                byte[] buffer = new byte[BUFFER_SIZE];
                for (int read; (read = input.read(buffer)) != -1; ) {
                    if (read == 0) {
                        continue;
                    }
                    total += read;
                    if (total > MAX_BYTES) {
                        throw new IOException(AppLocale.tr("导入文件过大", "Import file is too large"));
                    }
                    output.write(buffer, 0, read);
                }
            }
        }
    }

    private static boolean isMpkg(File archive) throws IOException {
        byte[] header = new byte[12];
        try (InputStream input = new FileInputStream(archive)) {
            int count = input.read(header);
            if (count < 12) {
                return false;
            }
            return "PKGM".equals(new String(header, 4, 4, StandardCharsets.US_ASCII));
        }
    }

    private static void extractZip(File archive, File stage) throws IOException {
        try (ZipFile zip = new ZipFile(archive)) {
            List<? extends ZipEntry> rawEntries = Collections.list(zip.entries());
            if (rawEntries.isEmpty() || rawEntries.size() > MAX_ENTRIES) {
                throw new IOException(AppLocale.tr(
                        "ZIP 内容为空或文件数量过多", "ZIP is empty or has too many entries"));
            }
            List<Entry> entries = new ArrayList<>(rawEntries.size());
            Set<String> projectPrefixes = new LinkedHashSet<>();
            for (ZipEntry raw : rawEntries) {
                String normalized = normalizeZipName(raw.getName());
                if (normalized == null || isJunk(normalized)) {
                    continue;
                }
                boolean directory = normalized.endsWith("/");
                String name = directory ? normalized.substring(0, normalized.length() - 1) : normalized;
                entries.add(new Entry(raw, name, directory));
                if (directory) {
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("project.json")) {
                    projectPrefixes.add("");
                } else if (lower.endsWith("/project.json")) {
                    projectPrefixes.add(name.substring(0, name.length() - "project.json".length()));
                }
            }
            if (projectPrefixes.isEmpty()) {
                throw new IOException(AppLocale.tr(
                        "ZIP 中没有 project.json，不是可导入的壁纸压缩包",
                        "No project.json found in this ZIP"));
            }
            if (projectPrefixes.size() > 1) {
                throw new IOException(AppLocale.tr(
                        "ZIP 中包含多个壁纸项目，无法确定导入哪一个",
                        "ZIP contains multiple wallpaper projects"));
            }
            String prefix = projectPrefixes.iterator().next();
            long total = 0L;
            for (Entry entry : entries) {
                if (entry.directory) {
                    continue;
                }
                if (!prefix.isEmpty() && !entry.name.startsWith(prefix)) {
                    continue;
                }
                String relative = prefix.isEmpty() ? entry.name : entry.name.substring(prefix.length());
                if (relative.isEmpty()) {
                    continue;
                }
                File target = PackageIo.containedNoLinks(
                        stage, relative, AppLocale.tr(
                                "ZIP 中是无效或不安全的路径", "ZIP contains an unsafe path"));
                ensureParent(target);
                try (InputStream input = zip.getInputStream(entry.raw);
                     OutputStream output = new BufferedOutputStream(new FileOutputStream(target))) {
                    byte[] buffer = new byte[BUFFER_SIZE];
                    for (int read; (read = input.read(buffer)) != -1; ) {
                        if (read == 0) {
                            continue;
                        }
                        total += read;
                        if (total > MAX_BYTES) {
                            throw new IOException(AppLocale.tr(
                                    "ZIP 解压内容过大", "Extracted ZIP content is too large"));
                        }
                        output.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    private static String normalizeZipName(String raw) throws IOException {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String name = raw.replace('\\', '/');
        while (name.startsWith("./")) {
            name = name.substring(2);
        }
        if (name.isEmpty() || name.equals(".")) {
            return null;
        }
        if (name.startsWith("/") || name.indexOf('\0') >= 0 || name.matches("^[A-Za-z]:.*")) {
            throw new IOException(AppLocale.tr("ZIP 中是无效或不安全的路径", "ZIP contains an unsafe path"));
        }
        boolean directory = name.endsWith("/");
        if (directory) {
            name = name.substring(0, name.length() - 1);
        }
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new IOException(AppLocale.tr(
                        "ZIP 中是无效或不安全的路径", "ZIP contains an unsafe path"));
            }
        }
        return directory ? name + "/" : name;
    }

    private static boolean isJunk(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals("__macosx") || lower.startsWith("__macosx/")) {
            return true;
        }
        int slash = lower.lastIndexOf('/');
        String base = slash >= 0 ? lower.substring(slash + 1) : lower;
        return base.equals(".ds_store") || base.equals("thumbs.db") || base.startsWith("._");
    }

    private static void extractMpkg(File archive, File stage) throws IOException {
        try {
            MobilePackage.inspect(archive);
        } catch (Exception error) {
            throw new IOException(error.getMessage() == null || error.getMessage().isBlank()
                    ? AppLocale.tr("不是有效的 MPKG 文件", "Not a valid MPKG file") : error.getMessage(), error);
        }
        try (RandomAccessFile input = new RandomAccessFile(archive, "r")) {
            if (MobilePackage.readWord(input) != 8L) {
                throw new IOException(AppLocale.tr("不是有效的 MPKG 文件", "Not a valid MPKG file"));
            }
            byte[] stamp = new byte[8];
            input.readFully(stamp);
            if (!new String(stamp, StandardCharsets.US_ASCII).matches("PKGM\\d{4}")) {
                throw new IOException(AppLocale.tr("不是有效的 MPKG 文件", "Not a valid MPKG file"));
            }
            long count = MobilePackage.readWord(input);
            if (count < 1 || count > MAX_ENTRIES) {
                throw new IOException(AppLocale.tr("MPKG 目录数量无效", "Invalid MPKG entry count"));
            }
            List<Entry> entries = new ArrayList<>((int) count);
            Set<String> names = new HashSet<>();
            for (int index = 0; index < count; index++) {
                long length = MobilePackage.readWord(input);
                if (length < 1 || length > 1024) {
                    throw new IOException(AppLocale.tr("MPKG 路径长度无效", "Invalid MPKG entry path length"));
                }
                byte[] pathBytes = new byte[(int) length];
                input.readFully(pathBytes);
                String name = new String(pathBytes, StandardCharsets.UTF_8);
                if (!MobilePackage.safeName(name) || !names.add(name.toLowerCase(Locale.ROOT))) {
                    throw new IOException(AppLocale.tr(
                            "MPKG 含有不安全或重复路径", "MPKG contains an unsafe or duplicate path"));
                }
                long offset = MobilePackage.readWord(input);
                long size = MobilePackage.readWord(input);
                entries.add(new Entry(name, offset, size));
            }
            long dataStart = input.getFilePointer();
            long fileSize = input.length();
            long total = 0L;
            for (Entry entry : entries) {
                if (entry.offset > fileSize - dataStart || entry.size > fileSize - dataStart - entry.offset) {
                    throw new IOException(AppLocale.tr("MPKG 文件不完整", "MPKG file is truncated"));
                }
                total += entry.size;
                if (total > MAX_BYTES) {
                    throw new IOException(AppLocale.tr(
                            "MPKG 解压内容过大", "Extracted MPKG content is too large"));
                }
                File target = PackageIo.containedNoLinks(
                        stage, entry.name, AppLocale.tr(
                                "MPKG 中是无效或不安全的路径", "MPKG contains an unsafe path"));
                ensureParent(target);
                input.seek(dataStart + entry.offset);
                try (OutputStream output = new BufferedOutputStream(new FileOutputStream(target))) {
                    byte[] buffer = new byte[BUFFER_SIZE];
                    long remaining = entry.size;
                    while (remaining > 0L) {
                        int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                        if (read < 0) {
                            throw new IOException(AppLocale.tr("MPKG 文件不完整", "MPKG file is truncated"));
                        }
                        output.write(buffer, 0, read);
                        remaining -= read;
                    }
                }
            }
        }
    }

    private static void ensureParent(File target) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(AppLocale.tr("无法创建导入目录", "Unable to create import directory"));
        }
    }

    private static final class Entry {
        final ZipEntry raw;
        final String name;
        final boolean directory;
        final long offset;
        final long size;

        Entry(ZipEntry raw, String name, boolean directory) {
            this.raw = raw;
            this.name = name;
            this.directory = directory;
            this.offset = 0L;
            this.size = 0L;
        }

        Entry(String name, long offset, long size) {
            this.raw = null;
            this.name = name;
            this.directory = false;
            this.offset = offset;
            this.size = size;
        }
    }
}
