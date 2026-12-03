package cn.mirage.scene;

import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Package-private file and stream I/O utilities for {@code :scene} persistence and asset unpacking.
 */
final class SceneIo {
    static final int IO_BUFFER_SIZE = 8192;
    static final long CROSS_PROCESS_LOCK_TIMEOUT_MS = 350L;
    private static final long LOCK_POLL_INTERVAL_MS = 15L;
    private static final long MAX_PRESIZE_BYTES = 4L * 1024L * 1024L;
    private static final int DEFAULT_MAX_READ_BYTES = 16 * 1024 * 1024;

    private SceneIo() {}

    static byte[] readAllBytes(InputStream in) throws IOException {
        return readAllBytes(in, IO_BUFFER_SIZE, DEFAULT_MAX_READ_BYTES);
    }

    static byte[] readAllBytes(InputStream in, int initialCapacity) throws IOException {
        return readAllBytes(in, initialCapacity, DEFAULT_MAX_READ_BYTES);
    }

    static byte[] readAllBytes(InputStream in, int initialCapacity, int maxBytes) throws IOException {
        final int limit = Math.max(0, maxBytes);
        final ByteArrayOutputStream out = new ByteArrayOutputStream(
                Math.min(limit > 0 ? limit : IO_BUFFER_SIZE, Math.max(IO_BUFFER_SIZE, initialCapacity)));
        final byte[] buf = new byte[IO_BUFFER_SIZE];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n == 0) {
                continue;
            }
            if (limit > 0 && n > limit - total) {
                throw new IOException("Input exceeds maximum allowed size (" + limit + " bytes)");
            }
            out.write(buf, 0, n);
            total += n;
        }
        return out.toByteArray();
    }

    static String readUtf8(File file) throws IOException {
        return readUtf8(file, DEFAULT_MAX_READ_BYTES);
    }

    static String readUtf8(File file, int maxBytes) throws IOException {
        final long len = file.length();
        if (maxBytes > 0 && len > maxBytes) {
            throw new IOException("File exceeds maximum allowed size (" + maxBytes + " bytes): " + file.getName());
        }
        final int cap = (len > 0L && len <= MAX_PRESIZE_BYTES) ? (int) len : IO_BUFFER_SIZE;
        try (FileInputStream in = new FileInputStream(file)) {
            return new String(readAllBytes(in, cap, maxBytes), StandardCharsets.UTF_8);
        }
    }

    static void writeUtf8Sync(File file, String content) throws IOException {
        final byte[] data = content.getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
            out.getFD().sync();
        }
    }

    static boolean writeAtomicUtf8(File file, String content, String logTag, String opName) {
        if (file == null || content == null) {
            return false;
        }
        final File abs = file.getAbsoluteFile();
        final File parent = abs.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            Log.w(logTag, opName + ": failed to create parent dir " + parent);
            return false;
        }
        final File tmp = new File(parent, abs.getName() + "." + UUID.randomUUID() + ".tmp");
        try {
            writeUtf8Sync(tmp, content);
            try {
                Files.move(
                        tmp.toPath(),
                        abs.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmp.toPath(), abs.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(logTag, opName + ": " + e.getMessage());
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
    }

    @FunctionalInterface
    interface LockedAction<T> {
        T run() throws IOException;
    }

    /**
     * Serializes an I/O action across both threads in this JVM (via {@code processMonitor}) and
     * sibling Android processes (via bounded POSIX {@link FileLock#tryLock} on {@code lockFile} so
     * a frozen sibling process cannot deadlock callers).
     */
    static <T> T withCrossProcessLock(
            File lockFile,
            Object processMonitor,
            LockedAction<T> action,
            T fallback,
            String logTag,
            String opName) {
        return withCrossProcessLock(
                lockFile,
                processMonitor,
                action,
                fallback,
                logTag,
                opName,
                CROSS_PROCESS_LOCK_TIMEOUT_MS);
    }

    static <T> T withCrossProcessLock(
            File lockFile,
            Object processMonitor,
            LockedAction<T> action,
            T fallback,
            String logTag,
            String opName,
            long timeoutMs) {
        synchronized (processMonitor) {
            if (lockFile == null) {
                try {
                    return action.run();
                } catch (IOException | RuntimeException e) {
                    Log.w(logTag, opName + ": " + e.getMessage());
                    return fallback;
                }
            }
            final File parent = lockFile.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                Log.w(logTag, opName + ": failed to create lock parent dir " + parent);
                return fallback;
            }
            final long deadlineNs =
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel channel = raf.getChannel()) {
                FileLock lock = null;
                try {
                    while (true) {
                        try {
                            lock = channel.tryLock();
                        } catch (OverlappingFileLockException ignored) {
                            lock = null;
                        }
                        if (lock != null) {
                            return action.run();
                        }
                        final long remainingNs = deadlineNs - System.nanoTime();
                        if (remainingNs <= 0L) {
                            Log.w(logTag, opName + ": cross-process lock timed out after " + timeoutMs + "ms");
                            return fallback;
                        }
                        try {
                            Thread.sleep(Math.min(
                                    LOCK_POLL_INTERVAL_MS,
                                    Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs))));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return fallback;
                        }
                    }
                } finally {
                    if (lock != null) {
                        try {
                            lock.release();
                        } catch (IOException ignored) {
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                Log.w(logTag, opName + ": " + e.getMessage());
                return fallback;
            }
        }
    }

    static File lockFileFor(File file) {
        final File parent = file.getParentFile();
        return parent != null
                ? new File(parent, file.getName() + ".lock")
                : new File(file.getPath() + ".lock");
    }

    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();

    static String toHexLower(byte[] bytes) {
        return toHexLower(bytes, 0, bytes.length);
    }

    static String toHexLower(byte[] bytes, int offset, int length) {
        final char[] chars = new char[length * 2];
        for (int i = 0; i < length; i++) {
            final int v = bytes[offset + i] & 0xff;
            chars[i * 2] = HEX_LOWER[v >>> 4];
            chars[i * 2 + 1] = HEX_LOWER[v & 0x0f];
        }
        return new String(chars);
    }

    static String shortSha256Hex(String input) {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return toHexLower(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            return Long.toHexString(input.hashCode() & 0xffffffffL);
        }
    }

    /**
     * Parses a Wallpaper Engine {@code project.json} payload, stripping UTF-8 BOMs and falling
     * back to C/C++ comment + trailing-comma sanitization for JsonCpp-authored files.
     */
    static JSONObject parseJsonCppObject(String rawText) throws JSONException {
        if (rawText == null) {
            throw new JSONException("Null JSON input");
        }
        final String stripped = !rawText.isEmpty() && rawText.charAt(0) == '\uFEFF'
                ? rawText.substring(1)
                : rawText;
        try {
            return new JSONObject(stripped);
        } catch (JSONException firstError) {
            return new JSONObject(sanitizeJsonCpp(stripped));
        }
    }

    static String sanitizeJsonCpp(String src) {
        if (src == null || src.isEmpty()) {
            return "";
        }
        int start = src.charAt(0) == '\uFEFF' ? 1 : 0;
        final int len = src.length();
        final StringBuilder noComments = new StringBuilder(len - start);
        boolean inStr = false;
        int i = start;
        while (i < len) {
            final char c = src.charAt(i);
            if (inStr) {
                noComments.append(c);
                if (c == '\\' && i + 1 < len) {
                    noComments.append(src.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    inStr = false;
                }
                i++;
            } else if (c == '"') {
                inStr = true;
                noComments.append(c);
                i++;
            } else if (c == '/' && i + 1 < len && src.charAt(i + 1) == '/') {
                i += 2;
                while (i < len && src.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < len && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(i + 2, len);
            } else {
                noComments.append(c);
                i++;
            }
        }
        final int noCommentLen = noComments.length();
        final StringBuilder out = new StringBuilder(noCommentLen);
        inStr = false;
        int j = 0;
        while (j < noCommentLen) {
            final char c = noComments.charAt(j);
            if (inStr) {
                out.append(c);
                if (c == '\\' && j + 1 < noCommentLen) {
                    out.append(noComments.charAt(j + 1));
                    j += 2;
                    continue;
                }
                if (c == '"') {
                    inStr = false;
                }
                j++;
            } else if (c == '"') {
                inStr = true;
                out.append(c);
                j++;
            } else if (c == ',') {
                int k = j + 1;
                while (k < noCommentLen && isJsonWs(noComments.charAt(k))) {
                    k++;
                }
                if (k < noCommentLen && (noComments.charAt(k) == '}' || noComments.charAt(k) == ']')) {
                    j++;
                    continue;
                }
                out.append(',');
                j++;
            } else {
                out.append(c);
                j++;
            }
        }
        return out.toString();
    }

    private static boolean isJsonWs(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\f';
    }

    static String optNonNullString(JSONObject obj, String key, String fallback) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return fallback;
        }
        final Object raw = obj.opt(key);
        if (raw == null || raw == JSONObject.NULL) {
            return fallback;
        }
        return String.valueOf(raw);
    }

    static void deleteRecursively(File root) {
        if (root == null) {
            return;
        }
        final ArrayDeque<File> stack = new ArrayDeque<>();
        final ArrayDeque<File> deleteOrder = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            final File cur = stack.pop();
            if (Files.isSymbolicLink(cur.toPath())) {
                //noinspection ResultOfMethodCallIgnored
                cur.delete();
                continue;
            }
            if (!cur.exists()) {
                continue;
            }
            deleteOrder.push(cur);
            if (cur.isDirectory()) {
                final File[] children = cur.listFiles();
                if (children != null) {
                    for (File child : children) {
                        stack.push(child);
                    }
                }
            }
        }
        while (!deleteOrder.isEmpty()) {
            //noinspection ResultOfMethodCallIgnored
            deleteOrder.pop().delete();
        }
    }
}
