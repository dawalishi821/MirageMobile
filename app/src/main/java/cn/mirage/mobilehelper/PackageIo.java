package cn.mirage.mobilehelper;

import cn.mirage.mobilehelper.protocol.MobilePackage;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** Shared package binary I/O, path safety, and tree cleanup helpers. */
final class PackageIo {
    private PackageIo() {}

    static void writeWord(OutputStream output, long value) throws IOException {
        if (value < 0L || value > 0xffff_ffffL) {
            throw new IOException(AppLocale.tr("32 位无符号整数字段溢出：", "32-bit unsigned integer overflow: ") + value);
        }
        for (int shift = 0; shift < 32; shift += 8) {
            output.write((int) (value >>> shift) & 255);
        }
    }

    /** Writes a raw 32-bit little-endian integer or IEEE-754 bit pattern (including negative values). */
    static void writeInt32(OutputStream output, int value) throws IOException {
        for (int shift = 0; shift < 32; shift += 8) {
            output.write((value >>> shift) & 255);
        }
    }

    static long readWord(RandomAccessFile file) throws IOException {
        return MobilePackage.readWord(file);
    }

    static String readAscii(RandomAccessFile file, int length) throws IOException {
        byte[] bytes = new byte[length];
        file.readFully(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    static void copyRange(FileChannel in, long position, long size, FileChannel out,
                          ByteBuffer fallback, BooleanSupplier cancelled, String pauseMessage,
                          LongConsumer onChunk) throws IOException {
        long remaining = size;
        while (remaining > 0) {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw new IOException(pauseMessage);
            }
            long chunk = Math.min(remaining, 2L * 1024 * 1024);
            long moved = in.transferTo(position, chunk, out);
            if (moved <= 0) {
                fallback.clear();
                if (chunk < fallback.capacity()) {
                    fallback.limit((int) chunk);
                }
                int read = in.read(fallback, position);
                if (read <= 0) {
                    throw new IOException(AppLocale.tr("无法读取打包资源", "Failed to read package asset"));
                }
                fallback.flip();
                while (fallback.hasRemaining()) {
                    out.write(fallback);
                }
                moved = read;
            }
            position += moved;
            remaining -= moved;
            if (onChunk != null) {
                onChunk.accept(moved);
            }
        }
    }

    static File containedNoLinks(File root, String rel, String errorMessage) throws IOException {
        if (root == null || Files.isSymbolicLink(root.toPath()) || !MobilePackage.safeName(rel)) {
            throw new IOException(errorMessage);
        }
        File file = root;
        for (String component : rel.split("/")) {
            file = new File(file, component);
            if (Files.isSymbolicLink(file.toPath())) {
                throw new IOException(errorMessage);
            }
        }
        File rootCanon = root.getCanonicalFile();
        File fileCanon = file.getCanonicalFile();
        if (!fileCanon.toPath().startsWith(rootCanon.toPath()) || fileCanon.equals(rootCanon)) {
            throw new IOException(errorMessage);
        }
        return file;
    }

    static void ensureNoLinks(File file, String errorMessage) throws IOException {
        if (Files.isSymbolicLink(file.toPath())) {
            throw new IOException(errorMessage);
        }
    }

    static void deleteTree(File file) throws IOException {
        if (Files.isSymbolicLink(file.toPath())) {
            Files.deleteIfExists(file.toPath());
            return;
        }
        if (!file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteTree(child);
            }
        }
        Files.deleteIfExists(file.toPath());
    }

    static void deleteTreeQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            if (Files.isSymbolicLink(file.toPath())) {
                Files.deleteIfExists(file.toPath());
                return;
            }
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    try { deleteTreeQuietly(child); }
                    catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
            }
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
            // Ignored: best-effort cleanup.
        }
    }
}
