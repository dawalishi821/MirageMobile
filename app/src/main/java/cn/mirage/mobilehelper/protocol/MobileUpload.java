package cn.mirage.mobilehelper.protocol;

import cn.mirage.mobilehelper.AppLocale;
import cn.mirage.mobilehelper.MirageExecutors;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Mirage's beginUpload/transmissionStart/transmissionContinue sequence, streamed in 128 KiB chunks. */
public final class MobileUpload {
    public interface Progress { void update(long sent, long total); }

    private MobileUpload() {}

    static void send(Socket socket, byte[] key, byte[] iv, File file, String title,
                     BooleanSupplier cancelled, Progress progress) throws Exception {
        long total = file.length();
        if (!file.isFile() || total < 1 || total > 0xffff_ffffL) {
            throw new IOException(
                    AppLocale.tr("文件大小不符合 MPKG 传输要求", "File size does not meet MPKG transfer requirements"));
        }
        if (!file.getName().matches("[A-Za-z0-9._-]+\\.mpkg")) {
            throw new IOException(AppLocale.tr("无效的传输文件名", "Invalid transfer file name"));
        }
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        SecretKeySpec keySpec = new SecretKeySpec(key, "AES");
        IvParameterSpec ivSpec = new IvParameterSpec(iv);
        AtomicLong lastWrite = new AtomicLong(System.nanoTime());
        ScheduledExecutorService watchdog =
                MirageExecutors.singleDaemonScheduledExecutor("mirage-upload-timeout");
        watchdog.scheduleWithFixedDelay(() -> {
            // SO_TIMEOUT only bounds reads. Closing the socket also unblocks a stalled write.
            if (cancelled.getAsBoolean() || System.nanoTime() - lastWrite.get() > TimeUnit.SECONDS.toNanos(30)) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }, 200, 200, TimeUnit.MILLISECONDS);
        try (FileInputStream input = new FileInputStream(file)) {
            checkCancelled(cancelled);
            OutputStream out = socket.getOutputStream();
            JSONObject common = new JSONObject().put("title", title).put("file", file.getName()).put("size", total);
            command(out, common.put("command", "beginUpload"), cipher, keySpec, ivSpec);
            command(out, common.put("command", "transmissionStart"), cipher, keySpec, ivSpec);
            lastWrite.set(System.nanoTime());
            progress.update(0, total);
            byte[] buffer = new byte[128 * 1024];
            long sent = 0;
            while (sent < total) {
                checkCancelled(cancelled);
                int count = input.read(buffer, 0, (int) Math.min(buffer.length, total - sent));
                if (count < 0) {
                    throw new IOException(AppLocale.tr("传输源文件被截断", "Transfer source file was truncated"));
                }
                if (count == 0) {
                    continue;
                }
                command(out, new JSONObject().put("command", "transmissionContinue").put("size", count), cipher,
                        keySpec, ivSpec);
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec);
                PairingProtocol.writeFrame(out, cipher.doFinal(buffer, 0, count));
                out.flush();
                lastWrite.set(System.nanoTime());
                sent += count;
                progress.update(sent, total);
            }
            checkCancelled(cancelled);
        } catch (Exception error) {
            // A partial frame/upload must not be reused as a fresh command stream.
            try {
                socket.close();
            } catch (IOException ignored) {
                // Ignored: best-effort cleanup.
            }
            throw error;
        } finally {
            watchdog.shutdownNow();
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new IOException(AppLocale.tr("传输已取消", "Transfer cancelled"));
        }
    }

    private static void command(OutputStream out, JSONObject value, Cipher cipher,
                                SecretKeySpec keySpec, IvParameterSpec ivSpec) throws Exception {
        byte[] json = value.toString().getBytes(StandardCharsets.UTF_8);
        if (json.length > PairingProtocol.MAX_COMMAND - 16) {
            throw new IOException(AppLocale.tr("传输信息过长", "Transfer metadata is too long"));
        }
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec);
        PairingProtocol.writeFrame(out, cipher.doFinal(json));
        out.flush();
    }
}
