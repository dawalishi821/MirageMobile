package cn.mirage.scene;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Extracts and version-checks bundled Wallpaper Engine base assets under {@code files/scene-assets}.
 */
public final class SceneAssets {
    private static final String TAG                = "MirageScene";
    private static final Object PROCESS_LOCK       = new Object();
    private static final String ASSET_ZIP_NAME     = "mirage_scene_assets.zip";
    private static final String PAYLOAD_NAME       = "libmirage_scene_assets.so";
    private static final String APK_ENTRY_PATH     = "lib/arm64-v8a/" + PAYLOAD_NAME;
    private static final String VERSION_ENTRY      = "SCENE_ASSETS_VERSION";
    private static final String ASSETS_DIR_NAME    = "scene-assets";
    private static final String TMP_DIR_NAME       = "scene-assets.tmp";
    private static final String BAK_DIR_NAME       = "scene-assets.bak";
    private static final String LOCK_FILE_NAME     = "scene-assets.lock";
    private static final String VERSION_FILE       = ".version";
    private static final int    STREAM_BUFFER_SIZE = 65536;
    private static final int    MAX_EXTRACT_ENTRIES = 20_000;
    private static final long   MAX_EXTRACT_BYTES   = 512L * 1024L * 1024L;
    private static final char[] HEX_CHARS          = "0123456789abcdef".toCharArray();

    private static volatile String sCachedEmbeddedVersion;
    private static volatile String sVerifiedReadyPath;

    public interface Progress {
        void onProgress(long extractedBytes, long totalBytes);
    }

    static final class VersionMeta {
        final String rawText;
        final String sha256;
        final int    files;
        final long   bytes;

        VersionMeta(String rawText, String sha256, int files, long bytes) {
            this.rawText = rawText;
            this.sha256 = sha256;
            this.files = files;
            this.bytes = bytes;
        }

        boolean isValid() {
            return files > 0 && bytes > 0L && sha256 != null && !sha256.isEmpty();
        }
    }

    private SceneAssets() {}

    static void resetCacheForTest() {
        synchronized (PROCESS_LOCK) {
            sCachedEmbeddedVersion = null;
            sVerifiedReadyPath = null;
        }
    }

    public static File assetsDirectory(Context context) {
        return new File(context.getFilesDir(), ASSETS_DIR_NAME);
    }

    /**
     * Cheap main-thread-safe readiness probe: returns {@code true} only when a previous
     * {@link #isReady(Context)} or {@link #ensure(Context, Progress)} in this process already
     * verified the extracted assets. Never opens the APK payload.
     */
    public static boolean isReadyCached(Context context) {
        if (context == null) {
            return false;
        }
        final File targetDir = assetsDirectory(context);
        final String verified = sVerifiedReadyPath;
        return verified != null
                && targetDir.getPath().equals(verified)
                && new File(targetDir, VERSION_FILE).isFile();
    }

    public static boolean isReady(Context context) {
        if (context == null) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        final File filesDir = target.getFilesDir();
        if (filesDir == null) {
            return false;
        }
        final File lockFile = new File(filesDir, LOCK_FILE_NAME);
        return Boolean.TRUE.equals(SceneIo.withCrossProcessLock(
                lockFile,
                PROCESS_LOCK,
                () -> {
                    final File targetDir = new File(filesDir, ASSETS_DIR_NAME);
                    final File versionFile = new File(targetDir, VERSION_FILE);
                    if (targetDir.getPath().equals(sVerifiedReadyPath) && versionFile.isFile()) {
                        return Boolean.TRUE;
                    }
                    if (!targetDir.isDirectory() || !versionFile.isFile()) {
                        sVerifiedReadyPath = null;
                        return Boolean.FALSE;
                    }
                    final String installed = SceneIo.readUtf8(versionFile);
                    final String embedded = readEmbeddedVersion(target);
                    final boolean ready = embedded != null && installed.equals(embedded);
                    sVerifiedReadyPath = ready ? targetDir.getPath() : null;
                    return ready;
                },
                Boolean.FALSE,
                TAG,
                "SceneAssets.isReady"));
    }

    /**
     * Ensures {@code files/scene-assets} matches the bundled asset payload, extracting if needed.
     * Blocking I/O: never invoke on the main thread.
     */
    @SuppressWarnings("try") // FileLock is acquired strictly for the try-block lifetime.
    public static File ensure(Context context, Progress progress) throws IOException {
        final File filesDir = context.getFilesDir();
        if (filesDir != null && !filesDir.exists()) {
            filesDir.mkdirs();
        }
        final File lockFile = new File(filesDir, LOCK_FILE_NAME);
        synchronized (PROCESS_LOCK) {
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel channel = raf.getChannel();
                 FileLock ignored = channel.lock()) {
                final File targetDir = new File(filesDir, ASSETS_DIR_NAME);
                final File versionFile = new File(targetDir, VERSION_FILE);
                final String embedded = readEmbeddedVersion(context);
                if (embedded != null && targetDir.isDirectory() && versionFile.isFile()) {
                    try {
                        if (SceneIo.readUtf8(versionFile).equals(embedded)) {
                            final VersionMeta meta = parseVersion(embedded);
                            sVerifiedReadyPath = targetDir.getPath();
                            if (progress != null) {
                                progress.onProgress(meta.bytes, meta.bytes);
                            }
                            Log.i(TAG, "scene assets ready (cached)");
                            return targetDir;
                        }
                    } catch (IOException ignoredRead) {
                        // Ignored: optional platform or media state transition failed.
                    }
                }
                try (ZipStreamHolder holder = openPayloadZipStream(context)) {
                    if (holder == null) {
                        throw new IOException(SceneLocale.tr(
                                "未找到引擎基础资源包（仅 arm64 构建包含该资源）",
                                "Base engine asset pack not found (included only in arm64 builds)"));
                    }
                    return ensureLocked(filesDir, holder.zipIn, progress);
                }
            }
        }
    }

    public static boolean clear(Context context) {
        if (context == null) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        return clearInDir(target.getFilesDir());
    }

    @SuppressWarnings("try") // FileLock is acquired strictly for the try-block lifetime.
    static boolean clearInDir(File filesDir) {
        synchronized (PROCESS_LOCK) {
            sVerifiedReadyPath = null;
            if (filesDir == null || !filesDir.exists()) {
                return true;
            }
            final File lockFile = new File(filesDir, LOCK_FILE_NAME);
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel channel = raf.getChannel();
                 FileLock ignored = channel.lock()) {
                SceneIo.deleteRecursively(new File(filesDir, ASSETS_DIR_NAME));
                SceneIo.deleteRecursively(new File(filesDir, TMP_DIR_NAME));
                SceneIo.deleteRecursively(new File(filesDir, BAK_DIR_NAME));
                return !new File(filesDir, ASSETS_DIR_NAME).exists();
            } catch (IOException e) {
                Log.w(TAG, "Failed to clear scene assets: " + e.getMessage());
                return false;
            }
        }
    }

    static File extractFromZipForTest(File filesDir, ZipInputStream zipIn, Progress progress)
            throws IOException {
        synchronized (PROCESS_LOCK) {
            return ensureLocked(filesDir, zipIn, progress);
        }
    }

    private static File ensureLocked(File filesDir, ZipInputStream zipIn, Progress progress)
            throws IOException {
        final long t0 = SystemClock.elapsedRealtime();
        final File targetDir = new File(filesDir, ASSETS_DIR_NAME);
        final File versionFile = new File(targetDir, VERSION_FILE);
        final File tmpDir = new File(filesDir, TMP_DIR_NAME);
        final File bakDir = new File(filesDir, BAK_DIR_NAME);

        // Clean any interrupted previous swap backup.
        if (bakDir.exists() && !targetDir.exists()) {
            bakDir.renameTo(targetDir);
        }
        SceneIo.deleteRecursively(bakDir);

        sVerifiedReadyPath = null;
        SceneIo.deleteRecursively(tmpDir);
        if (!tmpDir.mkdirs() && !tmpDir.isDirectory()) {
            throw new IOException(SceneLocale.tr(
                    "无法创建临时资源目录: ", "Failed to create temporary assets directory: ") + tmpDir);
        }

        boolean installedOk = false;
        try {
            final File tmpCanonical = tmpDir.getCanonicalFile();
            final String rootPrefix = canonicalPrefix(tmpCanonical);
            final Set<File> createdDirs = new HashSet<>();
            final Set<String> seenEntries = new HashSet<>();
            final List<String> extractedRelPaths = new ArrayList<>();
            MessageDigest streamingMd = newSha256();
            boolean streamSorted = true;
            String prevRel = null;

            VersionMeta meta = null;
            int extractedFiles = 0;
            long doneBytes = 0L;
            long lastReported = 0L;
            final byte[] buf = new byte[STREAM_BUFFER_SIZE];

            ZipEntry entry;
            while ((entry = zipIn.getNextEntry()) != null) {
                try {
                    final String name = entry.getName();
                    if (entry.isDirectory() || name == null) {
                        continue;
                    }
                    if (VERSION_ENTRY.equals(name)) {
                        if (!seenEntries.add(VERSION_ENTRY)) {
                            throw new IOException(SceneLocale.tr(
                                    "引擎资源包包含重复版本清单",
                                    "Engine asset pack contains duplicate version manifest"));
                        }
                        final byte[] bytes = SceneIo.readAllBytes(zipIn);
                        meta = parseVersion(new String(bytes, StandardCharsets.UTF_8));
                        if (!meta.isValid()) {
                            throw new IOException(SceneLocale.tr(
                                    "引擎资源版本清单格式无效",
                                    "Invalid engine asset version manifest format"));
                        }
                        sCachedEmbeddedVersion = meta.rawText;
                        // Fast-path skip if manifest appears early and installed directory already matches.
                        if (extractedFiles == 0 && targetDir.isDirectory() && versionFile.isFile()) {
                            try {
                                if (SceneIo.readUtf8(versionFile).equals(meta.rawText)) {
                                    sVerifiedReadyPath = targetDir.getPath();
                                    if (progress != null) {
                                        progress.onProgress(meta.bytes, meta.bytes);
                                    }
                                    return targetDir;
                                }
                            } catch (IOException ignoredRead) {
                                // Ignored: optional read or probe failed; fallback applies.
                            }
                        }
                        continue;
                    }
                    if (!name.startsWith("assets/")) {
                        continue;
                    }
                    final String rel = name.substring("assets/".length());
                    if (rel.isEmpty()) {
                        continue;
                    }
                    if (!seenEntries.add(rel)) {
                        throw new IOException(SceneLocale.tr(
                                "引擎资源包包含重复条目: ",
                                "Engine asset pack contains duplicate entry: ") + rel);
                    }
                    if (extractedFiles >= MAX_EXTRACT_ENTRIES) {
                        throw new IOException(SceneLocale.tr(
                                "引擎资源包条目数量超出限制",
                                "Engine asset pack entry count exceeds limit"));
                    }
                    final File outFile = resolveEntry(tmpCanonical, rootPrefix, rel);
                    final File parent = outFile.getParentFile();
                    if (parent != null && !createdDirs.contains(parent)) {
                        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
                            throw new IOException(SceneLocale.tr(
                                    "无法创建资源子目录: ",
                                    "Failed to create asset subdirectory: ") + parent);
                        }
                        createdDirs.add(parent);
                    }
                    if (streamSorted) {
                        if (prevRel != null && rel.compareTo(prevRel) <= 0) {
                            streamSorted = false;
                            streamingMd = null;
                        } else {
                            prevRel = rel;
                            if (streamingMd != null) {
                                streamingMd.update(rel.getBytes(StandardCharsets.UTF_8));
                                streamingMd.update((byte) 0);
                            }
                        }
                    }
                    try (FileOutputStream out = new FileOutputStream(outFile)) {
                        int n;
                        while ((n = zipIn.read(buf)) != -1) {
                            if (n == 0) {
                                continue;
                            }
                            if (n > MAX_EXTRACT_BYTES - doneBytes) {
                                throw new IOException(SceneLocale.tr(
                                        "引擎资源解压大小超出限制",
                                        "Extracted engine asset size exceeds limit"));
                            }
                            out.write(buf, 0, n);
                            if (streamingMd != null) {
                                streamingMd.update(buf, 0, n);
                            }
                            doneBytes += n;
                            if (progress != null && doneBytes - lastReported >= 262144L) {
                                lastReported = doneBytes;
                                progress.onProgress(doneBytes, meta != null ? meta.bytes : 0L);
                            }
                        }
                    }
                    extractedRelPaths.add(rel);
                    extractedFiles++;
                } finally {
                    zipIn.closeEntry();
                }
            }

            if (meta == null) {
                throw new IOException(SceneLocale.tr(
                        "引擎资源包缺少版本清单",
                        "Engine asset pack is missing version manifest"));
            }
            if (meta.files <= 0 || meta.bytes <= 0L || meta.sha256.isEmpty()) {
                throw new IOException(SceneLocale.tr(
                        "引擎资源版本清单格式无效",
                        "Invalid engine asset version manifest format"));
            }
            if (extractedFiles <= 0) {
                throw new IOException(SceneLocale.tr(
                        "引擎资源包为空", "Engine asset pack is empty"));
            }
            if (extractedFiles != meta.files) {
                throw new IOException(SceneLocale.trf(
                        "引擎资源文件数量校验失败: expected=%d actual=%d",
                        "Engine asset file count verification failed: expected=%d actual=%d",
                        meta.files,
                        extractedFiles));
            }
            if (doneBytes != meta.bytes) {
                throw new IOException(SceneLocale.trf(
                        "引擎资源字节数校验失败: expected=%d actual=%d",
                        "Engine asset byte size verification failed: expected=%d actual=%d",
                        meta.bytes,
                        doneBytes));
            }
            final String actualSha = streamingMd != null
                    ? toHex(streamingMd.digest())
                    : computeDirectorySha256(tmpCanonical, extractedRelPaths, buf);
            if (actualSha.isEmpty() || !meta.sha256.equalsIgnoreCase(actualSha)) {
                throw new IOException(SceneLocale.tr(
                        "引擎资源完整性校验失败 (SHA-256 mismatch)",
                        "Engine asset integrity verification failed (SHA-256 mismatch)"));
            }

            // Write .version INSIDE tmpDir BEFORE swapping so targetDir is never visible without it.
            SceneIo.writeUtf8Sync(new File(tmpDir, VERSION_FILE), meta.rawText);

            final boolean hadExisting = targetDir.exists();
            if (hadExisting && !targetDir.renameTo(bakDir)) {
                throw new IOException(SceneLocale.tr(
                        "无法备份旧版引擎资源目录",
                        "Failed to back up previous engine assets directory"));
            }
            if (!tmpDir.renameTo(targetDir)) {
                if (hadExisting && bakDir.exists()) {
                    bakDir.renameTo(targetDir);
                }
                throw new IOException(SceneLocale.tr(
                        "安装引擎资源目录失败",
                        "Failed to install engine assets directory"));
            }
            installedOk = true;
            if (bakDir.exists()) {
                SceneIo.deleteRecursively(bakDir);
            }
            sVerifiedReadyPath = targetDir.getPath();

            if (progress != null) {
                progress.onProgress(meta.bytes, meta.bytes);
            }
            final long elapsed = SystemClock.elapsedRealtime() - t0;
            Log.i(TAG, "scene assets extracted " + extractedFiles + " files in " + elapsed + " ms");
            return targetDir;
        } finally {
            if (!installedOk && tmpDir.exists()) {
                SceneIo.deleteRecursively(tmpDir);
            }
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    private static String computeDirectorySha256(
            File rootCanonical, List<String> relPaths, byte[] buf) throws IOException {
        final MessageDigest md = newSha256();
        if (md == null) {
            return "";
        }
        final List<String> sorted = new ArrayList<>(relPaths);
        Collections.sort(sorted);
        for (String rel : sorted) {
            md.update(rel.getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            try (FileInputStream in = new FileInputStream(new File(rootCanonical, rel))) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (n > 0) {
                        md.update(buf, 0, n);
                    }
                }
            }
        }
        return toHex(md.digest());
    }

    private static String toHex(byte[] digest) {
        return SceneIo.toHexLower(digest);
    }

    private static VersionMeta readFirstVersionMeta(ZipInputStream zipIn) throws IOException {
        ZipEntry entry;
        while ((entry = zipIn.getNextEntry()) != null) {
            try {
                if (VERSION_ENTRY.equals(entry.getName())) {
                    final byte[] bytes = SceneIo.readAllBytes(zipIn);
                    return parseVersion(new String(bytes, StandardCharsets.UTF_8));
                }
            } finally {
                zipIn.closeEntry();
            }
        }
        return null;
    }

    private static String readEmbeddedVersion(Context context) throws IOException {
        final String cached = sCachedEmbeddedVersion;
        if (cached != null) {
            return cached;
        }
        try (ZipStreamHolder holder = openPayloadZipStream(context)) {
            if (holder == null) {
                return null;
            }
            final VersionMeta meta = readFirstVersionMeta(holder.zipIn);
            if (meta != null && meta.isValid()) {
                sCachedEmbeddedVersion = meta.rawText;
                return meta.rawText;
            }
            return null;
        }
    }

    static VersionMeta parseVersion(String text) {
        if (text == null) {
            return new VersionMeta("", "", 0, 0L);
        }
        String sha = "";
        int files = 0;
        long bytes = 0L;
        for (String line : text.split("\n")) {
            final String trimmed = line.trim();
            if (trimmed.startsWith("sha256=")) {
                sha = trimmed.substring("sha256=".length());
            } else if (trimmed.startsWith("files=")) {
                try {
                    files = Integer.parseInt(trimmed.substring("files=".length()));
                } catch (NumberFormatException ignored) {
                    // Ignored: invalid numeric input falls back to default.
                }
            } else if (trimmed.startsWith("bytes=")) {
                try {
                    bytes = Long.parseLong(trimmed.substring("bytes=".length()));
                } catch (NumberFormatException ignored) {
                    // Ignored: invalid numeric input falls back to default.
                }
            }
        }
        return new VersionMeta(text, sha, files, bytes);
    }

    static File resolveEntry(File root, String name) throws IOException {
        final File rootCanonical = root.getCanonicalFile();
        return resolveEntry(rootCanonical, canonicalPrefix(rootCanonical), name);
    }

    static File resolveEntry(File rootCanonical, String rootPrefix, String name)
            throws IOException {
        if (name == null || name.isEmpty() || name.startsWith("/") || name.startsWith("\\")
                || name.indexOf('\0') >= 0) {
            Log.w(TAG, "Unsafe asset entry path rejected: " + name);
            throw new IOException(SceneLocale.tr("资源包路径不安全", "Unsafe asset entry path"));
        }
        final String normalized = name.replace('\\', '/');
        for (String part : normalized.split("/")) {
            if ("..".equals(part)) {
                Log.w(TAG, "Zip-slip asset entry rejected: " + name);
                throw new IOException(SceneLocale.tr("检测到越界资源路径", "Zip-slip asset entry rejected"));
            }
        }
        final File target = new File(rootCanonical, normalized).getCanonicalFile();
        if (!target.getPath().startsWith(rootPrefix)) {
            Log.w(TAG, "Escaping asset entry rejected: " + name);
            throw new IOException(SceneLocale.tr("资源路径超出目标目录", "Escaping asset entry rejected"));
        }
        return target;
    }

    private static String canonicalPrefix(File rootCanonical) {
        final String path = rootCanonical.getPath();
        return path.endsWith(File.separator) ? path : path + File.separator;
    }

    private static ZipStreamHolder openPayloadZipStream(Context context) throws IOException {
        if (context == null) {
            return null;
        }
        try {
            final InputStream assetIn = context.getAssets().open(ASSET_ZIP_NAME);
            return new ZipStreamHolder(
                    null, new ZipInputStream(new BufferedInputStream(assetIn, STREAM_BUFFER_SIZE)));
        } catch (IOException | RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
        final ApplicationInfo ai = context.getApplicationInfo();
        if (ai == null) {
            return null;
        }
        if (ai.nativeLibraryDir != null) {
            final File direct = new File(ai.nativeLibraryDir, PAYLOAD_NAME);
            if (direct.isFile()) {
                InputStream raw = null;
                try {
                    raw = new BufferedInputStream(
                            new FileInputStream(direct), STREAM_BUFFER_SIZE);
                    return new ZipStreamHolder(null, new ZipInputStream(raw));
                } catch (Throwable t) {
                    if (raw != null) {
                        try {
                            raw.close();
                        } catch (IOException ignored) {
                            // Ignored: best-effort cleanup.
                        }
                    }
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                }
            }
        }
        for (String apkPath : apkPaths(ai)) {
            ZipFile zf = null;
            try {
                zf = new ZipFile(apkPath);
                final ZipEntry entry = zf.getEntry(APK_ENTRY_PATH);
                if (entry != null) {
                    final InputStream raw = new BufferedInputStream(
                            zf.getInputStream(entry), STREAM_BUFFER_SIZE);
                    return new ZipStreamHolder(zf, new ZipInputStream(raw));
                }
                zf.close();
            } catch (Throwable t) {
                if (zf != null) {
                    try {
                        zf.close();
                    } catch (IOException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
            }
        }
        return null;
    }

    static List<String> apkPaths(ApplicationInfo ai) {
        final List<String> paths = new ArrayList<>();
        if (ai.sourceDir != null && !ai.sourceDir.isEmpty()) {
            paths.add(ai.sourceDir);
        }
        if (ai.splitSourceDirs != null) {
            for (String split : ai.splitSourceDirs) {
                if (split != null && !split.isEmpty()) {
                    paths.add(split);
                }
            }
        }
        return paths;
    }

    private static final class ZipStreamHolder implements AutoCloseable {
        final ZipFile        zipFile;
        final ZipInputStream zipIn;

        ZipStreamHolder(ZipFile zipFile, ZipInputStream zipIn) {
            this.zipFile = zipFile;
            this.zipIn = zipIn;
        }

        @Override
        public void close() throws IOException {
            IOException first = null;
            try {
                zipIn.close();
            } catch (IOException e) {
                first = e;
            }
            if (zipFile != null) {
                try {
                    zipFile.close();
                } catch (IOException e) {
                    if (first == null) {
                        first = e;
                    }
                }
            }
            if (first != null) {
                throw first;
            }
        }
    }
}
