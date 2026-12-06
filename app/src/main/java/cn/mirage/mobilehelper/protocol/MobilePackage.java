package cn.mirage.mobilehelper.protocol;

import cn.mirage.mobilehelper.AppLocale;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Structural validation only; rendering compatibility is decided by the official app. */
public final class MobilePackage {
    public final int version;
    public final String title;
    public final String type;
    public final String rating;
    public final long size;
    public final String videoName;
    public final long videoOffset, videoLength;
    public final long previewOffset, previewLength;

    private MobilePackage(int version, String title, String type, String rating, long size, String videoName,
                          long videoOffset, long videoLength, long previewOffset, long previewLength) {
        this.version = version;
        this.title = title;
        this.type = type;
        this.rating = rating;
        this.size = size;
        this.videoName = videoName;
        this.videoOffset = videoOffset;
        this.videoLength = videoLength;
        this.previewOffset = previewOffset;
        this.previewLength = previewLength;
    }

    public static MobilePackage inspect(File file) throws Exception {
        long size = file.length();
        if (size < 20 || size > 0xffff_ffffL) {
            throw new IOException(AppLocale.tr("MPKG 文件大小无效", "Invalid MPKG file size"));
        }
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            if (readWord(input) != 8) {
                throw new IOException(
                        AppLocale.tr(
                        "不是有效的 MPKG 文件，请勿直接重命名 PKG", "Not a valid MPKG file; do not simply rename a PKG file"));
            }
            String stamp = text(input, 8);
            if (!stamp.matches("PKGM\\d{4}")) {
                throw new IOException(AppLocale.tr("不是有效的 MPKG 文件", "Not a valid MPKG file"));
            }
            int version = Integer.parseInt(stamp.substring(4));
            if (version < 1) {
                throw new IOException(AppLocale.tr("MPKG 版本无效", "Invalid MPKG version"));
            }
            long count = readWord(input);
            if (count < 1 || count > 100_000) {
                throw new IOException(AppLocale.tr("MPKG 目录数量无效", "Invalid MPKG directory entry count"));
            }
            Set<String> names = new HashSet<>();
            List<long[]> ranges = new ArrayList<>();
            var entries = new HashMap<String, long[]>();
            long projectOffset = -1;
            long projectSize = 0;
            for (int index = 0; index < count; index++) {
                long length = readWord(input);
                if (length < 1 || length > 1024) {
                    throw new IOException(AppLocale.tr("MPKG 路径长度无效", "Invalid MPKG entry path length"));
                }
                String name = text(input, (int) length);
                if (!safeName(name) || !names.add(name.toLowerCase(Locale.ROOT))) {
                    throw new IOException(AppLocale.tr("MPKG 含有不安全或重复路径", "MPKG contains unsafe or duplicate path"));
                }
                long offset = readWord(input);
                long entrySize = readWord(input);
                long[] range = {offset, entrySize};
                ranges.add(range);
                entries.put(name.toLowerCase(Locale.ROOT), range);
                if (name.equalsIgnoreCase("project.json")) { projectOffset = offset; projectSize = entrySize; }
                if (input.getFilePointer() > 16 * 1024 * 1024) {
                    throw new IOException(AppLocale.tr("MPKG 目录过大", "MPKG directory is too large"));
                }
            }
            for (String name : names) {
                int slash = name.indexOf('/');
                while (slash >= 0) {
                    if (names.contains(name.substring(0, slash))) {
                        throw new IOException(AppLocale.tr("MPKG 文件与目录路径冲突", "MPKG file and directory path conflict"));
                    }
                    slash = name.indexOf('/', slash + 1);
                }
            }
            long dataStart = input.getFilePointer();
            ranges.sort(Comparator.comparingLong(range -> range[0]));
            long previousEnd = 0;
            for (long[] range : ranges) {
                if (range[0] + range[1] > size - dataStart || (range[1] > 0 && range[0] < previousEnd)) {
                    throw new IOException(
                            AppLocale.tr(
                            "MPKG 数据越界、重叠或文件已截断", "MPKG data is out of bounds, overlapping, or truncated"));
                }
                if (range[1] > 0) {
                    previousEnd = range[0] + range[1];
                }
            }
            if (projectOffset < 0 || projectSize < 1 || projectSize > 1024 * 1024) {
                throw new IOException(AppLocale.tr("MPKG 缺少有效的 project.json", "MPKG is missing a valid project.json"));
            }
            input.seek(dataStart + projectOffset);
            String projectText = text(input, (int) projectSize);
            if (projectText.startsWith("\uFEFF")) {
                projectText = projectText.substring(1);
            }
            JSONObject project = new JSONObject(projectText);
            String type = safeOptString(project, "type", "");
            if (!type.equalsIgnoreCase("video") && !type.equalsIgnoreCase("scene")) {
                throw new IOException(
                        AppLocale.tr("当前支持视频和场景 MPKG", "Only Video and Scene MPKG files are currently supported"));
            }
            String entry = safeOptString(project, "file", "");
            String preview = safeOptString(project, "preview", "");
            if (!safeName(entry) || !names.contains(entry.toLowerCase(Locale.ROOT))
                    || !safeName(preview) || !names.contains(preview.toLowerCase(Locale.ROOT))) {
                throw new IOException(
                        AppLocale.tr("MPKG 缺少壁纸入口或预览文件", "MPKG is missing wallpaper entry or preview file"));
            }
            String title = safeOptString(project, "title", AppLocale.tr("未命名壁纸", "Untitled Wallpaper")).trim();
            if (title.isEmpty()) {
                title = AppLocale.tr("未命名壁纸", "Untitled Wallpaper");
            }
            if (title.codePointCount(0, title.length()) > 160) {
                title = title.substring(0, title.offsetByCodePoints(0, 160));
            }
            long[] asset = entries.get(entry.toLowerCase(Locale.ROOT));
            long[] poster = entries.get(preview.toLowerCase(Locale.ROOT));
            boolean video = type.equalsIgnoreCase("video");
            return new MobilePackage(
                    version, title, type.toLowerCase(Locale.ROOT), safeOptString(project, "contentrating", ""),
                    size, video ? entry : "", video ? dataStart + asset[0] : 0, video ? asset[1] : 0,
                    dataStart + poster[0], poster[1]);
        }
    }

    private static String safeOptString(JSONObject obj, String key, String fallback) {
        return obj.isNull(key) ? fallback : obj.optString(key, fallback);
    }

    public static long readWord(RandomAccessFile input) throws IOException {
        return Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()));
    }

    private static String text(RandomAccessFile input, int length) throws IOException {
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    public static boolean safeName(String name) {
        if (name == null || name.isEmpty() || name.indexOf('\0') >= 0 || name.contains("\\") || name.startsWith("/")) {
            return false;
        }
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                return false;
            }
        }
        return true;
    }
}
