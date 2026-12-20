package cn.mirage.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

@DisableCachingByDefault(because = 'Inputs contain build-time secret Direct Workshop configuration.')
abstract class DirectWorkshopHeaderTask extends DefaultTask {
    @Input
    abstract Property<Boolean> getConfigured()

    @Input
    abstract Property<String> getFingerprint()

    @Input
    abstract Property<String> getContentKey()

    @Input
    abstract Property<String> getManifestProviders()

    @OutputFile
    abstract RegularFileProperty getOutputHeader()

    @TaskAction
    void generate() {
        File header = outputHeader.get().asFile
        header.parentFile.mkdirs()
        String generated = configured.get()
                ? renderConfiguredHeader(contentKey.get(), manifestProviders.get())
                : "#pragma once\n#define MIRAGE_DIRECT_CONFIGURED 0\n"
        String prev = header.isFile() ? header.getText('UTF-8') : null
        if (prev != generated) {
            header.setText(generated, 'UTF-8')
        }
    }

    static String computeFingerprint(boolean configured, String contentKey, String providers) {
        MessageDigest md = MessageDigest.getInstance('SHA-256')
        md.update(('v1|' + configured + '|' + contentKey + '|' + providers)
                .getBytes(StandardCharsets.UTF_8))
        return HexFormat.of().formatHex(md.digest())
    }

    private static String renderConfiguredHeader(String directContentKey, String directManifestProviders) {
        byte[] rawKey = HexFormat.of().parseHex(directContentKey)
        byte[] rawProviders = directManifestProviders.getBytes(StandardCharsets.UTF_8)

        byte[] seedDigest = sha256(('mirage-dw-seed-v1|' + directContentKey + '|' + directManifestProviders)
                .getBytes(StandardCharsets.UTF_8))
        String seedHex = HexFormat.of().formatHex(seedDigest)
        byte[] maskDigest = sha256(('mirage-dw-mask-v1|' + seedHex)
                .getBytes(StandardCharsets.UTF_8))

        long[] seedVals = new long[4]
        long[] maskVals = new long[4]
        ByteBuffer seedBuf = ByteBuffer.wrap(seedDigest)
        ByteBuffer maskBuf = ByteBuffer.wrap(maskDigest)
        for (int i = 0; i < 4; i++) {
            seedVals[i] = seedBuf.getLong()
            maskVals[i] = maskBuf.getLong()
        }

        long[] keyState = new long[]{seedVals[0] ^ seedVals[1] ^ 0x4B4559315F5631L}
        int[] encKey = new int[rawKey.length]
        for (int i = 0; i < rawKey.length; i++) {
            int ks = (int) (nextSplitMix64(keyState) & 0xFFL)
            int b = rawKey[i] & 0xFF
            int rot = ((b << 3) | (b >>> 5)) & 0xFF
            encKey[i] = ((rot + (i * 37 + 11)) & 0xFF) ^ ks
        }

        long[] provState = new long[]{seedVals[2] ^ seedVals[3] ^ 0x505256325F5631L}
        int[] encProviders = new int[rawProviders.length]
        for (int i = 0; i < rawProviders.length; i++) {
            int ks = (int) (nextSplitMix64(provState) & 0xFFL)
            int b = rawProviders[i] & 0xFF
            int rot = ((b << 5) | (b >>> 3)) & 0xFF
            encProviders[i] = ((rot + (i * 53 + 29)) & 0xFF) ^ ks
        }

        StringBuilder out = new StringBuilder()
        out.append('#pragma once\n')
        out.append('#include <cstddef>\n')
        out.append('#include <cstdint>\n')
        out.append('#define MIRAGE_DIRECT_CONFIGURED 1\n\n')
        out.append('static const uint64_t kSeedA[4] = {\n')
        for (int i = 0; i < 4; i++) {
            out.append(String.format(Locale.ROOT, '    0x%016xULL,\n', maskVals[i]))
        }
        out.append('};\n')
        out.append('static const uint64_t kSeedB[4] = {\n')
        for (int i = 0; i < 4; i++) {
            out.append(String.format(Locale.ROOT, '    0x%016xULL,\n', seedVals[i] ^ maskVals[i]))
        }
        out.append('};\n')
        out.append("static constexpr size_t kKeyLen = ${encKey.length};\n")
        out.append("static const uint8_t kKeyEnc[${encKey.length}] = {${formatBytes(encKey)}\n};\n")
        out.append("static constexpr size_t kProvidersLen = ${encProviders.length};\n")
        out.append("static const uint8_t kProvidersEnc[${encProviders.length}] = {")
        out.append(formatBytes(encProviders))
        out.append('\n};\n')
        return out.toString()
    }

    private static byte[] sha256(byte[] data) {
        return MessageDigest.getInstance('SHA-256').digest(data)
    }

    private static long nextSplitMix64(long[] st) {
        long gamma = Long.parseUnsignedLong('9E3779B97F4A7C15', 16)
        long mul1 = Long.parseUnsignedLong('BF58476D1CE4E5B9', 16)
        long mul2 = Long.parseUnsignedLong('94D049BB133111EB', 16)
        long s = st[0] + gamma
        st[0] = s
        long z = s
        z = (z ^ (z >>> 30)) * mul1
        z = (z ^ (z >>> 27)) * mul2
        return z ^ (z >>> 31)
    }

    private static String formatBytes(int[] arr) {
        StringBuilder sb = new StringBuilder()
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) {
                sb.append(',')
            }
            sb.append(i % 12 == 0 ? '\n    ' : ' ')
            sb.append(String.format(Locale.ROOT, '0x%02x', arr[i] & 0xFF))
        }
        return sb.toString()
    }
}
