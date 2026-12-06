package cn.mirage.gradle

import org.gradle.api.GradleException

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Strips the arm64-only {@code assets/mirage_scene_assets.zip} payload from non-arm64 ABI split
 * APKs, then re-aligns (16 KB) and re-signs with {@code apksigner}.
 */
final class ApkSceneAssetStripper {
    private static final String SCENE_ASSETS_ENTRY = 'assets/mirage_scene_assets.zip'

    private ApkSceneAssetStripper() {}

    static void stripAlignAndSign(
            File apkFile,
            File sdkDir,
            String buildToolsVersion,
            File storeFile,
            String storePassword,
            String keyAlias,
            String keyPassword) {
        if (apkFile == null || !apkFile.isFile()) {
            return
        }
        boolean hasSceneAssets = false
        new ZipFile(apkFile).withCloseable { ZipFile zf ->
            hasSceneAssets = zf.getEntry(SCENE_ASSETS_ENTRY) != null
        }
        if (!hasSceneAssets) {
            return
        }
        File buildToolsDir = new File(sdkDir, "build-tools/${buildToolsVersion}")
        boolean isWin = System.getProperty('os.name').toLowerCase(Locale.ROOT).contains('win')
        File zipalignBin = new File(buildToolsDir, isWin ? 'zipalign.exe' : 'zipalign')
        File apksignerBin = new File(buildToolsDir, isWin ? 'apksigner.bat' : 'apksigner')
        if (!zipalignBin.isFile()) {
            throw new GradleException("zipalign not found at ${zipalignBin}")
        }

        File strippedApk = new File(apkFile.parentFile, apkFile.name + '.stripped.tmp')
        File alignedApk = new File(apkFile.parentFile, apkFile.name + '.aligned.tmp')
        File signedApk = new File(apkFile.parentFile, apkFile.name + '.signed.tmp')
        File idsigFile = new File(apkFile.parentFile, apkFile.name + '.idsig')
        File signedIdsigFile = new File(signedApk.parentFile, signedApk.name + '.idsig')
        try {
            copyStrippedZip(apkFile, strippedApk)
            runZipalign(zipalignBin, apkFile.name, strippedApk, alignedApk)
            if (storeFile != null && storeFile.isFile()) {
                if (!apksignerBin.isFile()) {
                    throw new GradleException("apksigner not found at ${apksignerBin}")
                }
                runApksigner(
                        apksignerBin,
                        apkFile.name,
                        storeFile,
                        storePassword,
                        keyAlias,
                        keyPassword,
                        alignedApk,
                        signedApk)
                Files.move(signedApk.toPath(), apkFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(alignedApk.toPath(), apkFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            strippedApk.delete()
            alignedApk.delete()
            signedApk.delete()
            idsigFile.delete()
            signedIdsigFile.delete()
        }
    }

    private static void copyStrippedZip(File sourceApk, File targetApk) {
        new ZipFile(sourceApk).withCloseable { ZipFile zf ->
            new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(targetApk))).withCloseable { zos ->
                byte[] buf = new byte[65536]
                zf.entries().each { ZipEntry entry ->
                    String name = entry.name
                    if (shouldDropEntry(name)) {
                        return
                    }
                    ZipEntry outEntry = new ZipEntry(name)
                    outEntry.time = entry.time
                    outEntry.method = entry.method
                    if (entry.method == ZipEntry.STORED) {
                        outEntry.size = entry.size
                        outEntry.compressedSize = entry.compressedSize
                        outEntry.crc = entry.crc
                    }
                    zos.putNextEntry(outEntry)
                    if (!entry.isDirectory()) {
                        zf.getInputStream(entry).withCloseable { InputStream ins ->
                            int n
                            while ((n = ins.read(buf)) != -1) {
                                if (n > 0) {
                                    zos.write(buf, 0, n)
                                }
                            }
                        }
                    }
                    zos.closeEntry()
                }
            }
        }
    }

    private static boolean shouldDropEntry(String name) {
        return name == SCENE_ASSETS_ENTRY
                || name == 'META-INF/MANIFEST.MF'
                || (name.startsWith('META-INF/')
                    && (name.endsWith('.SF')
                        || name.endsWith('.RSA')
                        || name.endsWith('.EC')
                        || name.endsWith('.DSA')))
    }

    private static void runZipalign(File zipalignBin, String apkName, File input, File output) {
        Process alignProc = new ProcessBuilder(
                zipalignBin.absolutePath, '-P', '16', '-f', '4',
                input.absolutePath, output.absolutePath)
                .redirectErrorStream(true).start()
        String alignOut = alignProc.inputStream.getText('UTF-8')
        if (alignProc.waitFor() != 0) {
            throw new GradleException("zipalign failed for ${apkName}:\n${alignOut}")
        }
    }

    private static void runApksigner(
            File apksignerBin,
            String apkName,
            File storeFile,
            String storePassword,
            String keyAlias,
            String keyPassword,
            File alignedApk,
            File signedApk) {
        List<String> signCmd = [
                apksignerBin.absolutePath, 'sign',
                '--v1-signing-enabled', 'false',
                '--v4-signing-enabled', 'false',
                '--ks', storeFile.absolutePath,
                '--ks-pass', 'env:MIRAGE_KS_PASS',
                '--ks-key-alias', keyAlias.toString(),
                '--key-pass', 'env:MIRAGE_KEY_PASS',
                '--out', signedApk.absolutePath,
                alignedApk.absolutePath
        ]
        ProcessBuilder signPb = new ProcessBuilder(signCmd).redirectErrorStream(true)
        Map<String, String> signEnv = signPb.environment()
        signEnv.put('MIRAGE_KS_PASS', storePassword ?: '')
        signEnv.put('MIRAGE_KEY_PASS', keyPassword ?: '')
        Process signProc = signPb.start()
        String signOut = signProc.inputStream.getText('UTF-8')
        if (signProc.waitFor() != 0) {
            throw new GradleException("apksigner failed for ${apkName}:\n${signOut}")
        }
    }
}
