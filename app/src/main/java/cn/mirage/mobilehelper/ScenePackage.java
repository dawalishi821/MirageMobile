package cn.mirage.mobilehelper;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import cn.mirage.mobilehelper.protocol.MobilePackage;
import cn.mirage.scene.DevicePerformanceProfile;
import cn.mirage.steam.SteamCore;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/** Converts desktop scenes and textures to Android MPKG packages. */
final class ScenePackage {
    private static final int MAX_MIP_BYTES = 64 * 1024 * 1024;
    private static final int MAX_SPRITE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_TEXTURE_DIM = 16384;
    private static final long STALE_STAGE_MAX_AGE_MS = 60L * 60L * 1000L;
    private static final String STAGE_PREFIX = ".mirage-scene-stage-";
    private static final int FLAG_RAW_MOBILE = 1 << 3;
    private static final int FLAG_STREAMING = 1 << 5;
    private static final int FLAG_IS_3D = 1 << 6;

    private record ProjectSource(JSONObject json, byte[] bytes, boolean strictJson) {}

    private record SourceEntry(String name, long offset, long size) {}

    private record OutputEntry(String name, File file, long offset, long size) {
        OutputEntry(String name, File file) {
            this(name, file, 0, file.length());
        }

        byte[] read(int limit) throws IOException {
            if (size > limit) {
                throw new IOException(AppLocale.tr("场景资源过大：", "Scene asset is too large: ") + name);
            }
            byte[] bytes = new byte[(int) size];
            try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                input.seek(offset);
                input.readFully(bytes);
            }
            return bytes;
        }
    }

    private record PackageInfo(String version, List<SourceEntry> entries, long dataStart) {}

    static final class Mip {
        final int width;
        final int height;
        final int length;
        final int rawSize;
        final long offset;
        final boolean compressed;

        Mip(int width, int height, boolean compressed, int rawSize, long offset, int length) {
            this.width = width;
            this.height = height;
            this.compressed = compressed;
            this.rawSize = rawSize;
            this.offset = offset;
            this.length = length;
        }
    }

    static final class Texture {
        int format;
        int flags;
        int width;
        int height;
        int mapWidth;
        int mapHeight;
        int depth = 1;
        int reserved;
        int originalMipCount;
        int imageType = -1;
        boolean video;
        final List<List<Mip>> slots = new ArrayList<>();
        long spriteOffset = -1L;
        int spriteLength = 0;
        byte[] sprite;
    }

    interface Dependency { File load(String id) throws Exception; }
    interface Progress { void update(String phase, int completed, int total); }

    @SuppressLint("UsableSpace")
    static File export(
            File directory, File output, SceneExportOptions options, BooleanSupplier cancelled, Dependency dependency,
            Progress progress) throws Exception {
        check(cancelled);
        SceneExportOptions resolvedOptions = options == null ? SceneExportOptions.DEFAULT : options;
        Progress resolvedProgress = progress == null ? (phase, completed, totalCount) -> {} : progress;
        List<File> roots = new ArrayList<>();
        List<ProjectSource> projects = new ArrayList<>();
        Set<File> visited = new HashSet<>();
        File current = directory;
        while (true) {
            check(cancelled);
            if (Files.isSymbolicLink(current.toPath()) || roots.size() >= 8
                    || !visited.add(current.getCanonicalFile())) {
                throw new IOException(
                        AppLocale.tr("场景预设依赖循环或层数过多", "Scene preset dependency cycle or depth limit exceeded"));
            }
            ProjectSource input = readProject(current);
            JSONObject project = input.json;
            roots.add(current); projects.add(input);
            String id = project.isNull("dependency") ? "" : project.optString("dependency").trim();
            if (id.isEmpty() || id.equals("0")) {
                break;
            }
            try { id = Long.toUnsignedString(SteamCore.parseId(id)); }
            catch (IllegalArgumentException error) {
                throw new IOException(AppLocale.tr("场景预设的基础作品 ID 无效", "Invalid base item ID in scene preset"));
            }
            current = dependency.load(id);
        }
        var entries = new LinkedHashMap<String, OutputEntry>();
        String version = "PKGM0014";
        for (int i = roots.size() - 1; i >= 0; i--) {
            File root = roots.get(i);
            String entry = projects.get(i).json.optString("file", "");
            File archive = new File(root, "scene.pkg");
            if (entry.toLowerCase(Locale.ROOT).endsWith(".pkg")) {
                if (!MobilePackage.safeName(entry)) {
                    throw new IOException(AppLocale.tr("场景资源路径不安全：", "Unsafe scene asset path: ") + entry);
                }
                archive = PackageIo.containedNoLinks(
                        root, entry, AppLocale.tr("场景资源路径不安全或含链接：", "Unsafe or symlinked scene asset path: ") + entry);
            }
            var layer = new LinkedHashMap<String, OutputEntry>();
            if (Files.isRegularFile(archive.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                PackageInfo info = readPackage(archive);
                String layerVersion = mobileVersion(info.version);
                if (layerVersion.compareTo(version) > 0) {
                    version = layerVersion;
                }
                for (SourceEntry item : info.entries) {
                    layer.put(
                            lower(item.name),
                            new OutputEntry(item.name, archive, info.dataStart + item.offset, item.size));
                }
            }
            collectLoose(root, archive, layer, cancelled);
            entries.putAll(layer);
            if (entries.size() > 100_000) {
                throw new IOException(AppLocale.tr("场景文件数量过多", "Too many scene files"));
            }
        }
        entries.keySet()
                .removeIf(
                name -> name.startsWith("shaders/blobssm") && name.endsWith(".dxs") || name.endsWith(".tex-json"));
        ProjectSource baseProject = projects.get(projects.size() - 1);
        JSONObject project = baseProject.json;
        String sceneName = project.optString("file", "scene.json");
        if (lower(sceneName).endsWith(".pkg")) {
            sceneName = "scene.json";
        }
        OutputEntry scene = entries.get(lower(sceneName));
        if (scene == null && entries.containsKey("scene.json")) {
            scene = entries.get("scene.json");
        }
        if (scene == null || !lower(scene.name).endsWith(".json")) {
            throw new IOException(AppLocale.tr("找不到场景入口：", "Scene entry not found: ") + sceneName);
        }
        JSONObject sceneJson;
        try { sceneJson = SceneJson.parseObject(scene.read(16 * 1024 * 1024)); }
        catch (org.json.JSONException error) {
            throw new IOException(AppLocale.tr("场景入口 JSON 无效：", "Invalid scene entry JSON: ") + scene.name, error);
        }
        long workshopId = SceneZCompat.parseUnsignedId(project.opt("workshopid"));
        if (workshopId == 0L) {
            workshopId = SceneZCompat.parseUnsignedId(roots.get(roots.size() - 1).getName());
        }
        for (int i = projects.size() - 2; i >= 0; i--) {
            applyPreset(project, projects.get(i).json);
        }
        if (workshopId == 0L) {
            workshopId = SceneZCompat.parseUnsignedId(project.opt("workshopid"));
        }
        String preview = "";
        for (ProjectSource candidate : projects) {
            String name = candidate.json.optString("preview");
            if (MobilePackage.safeName(name) && entries.containsKey(lower(name))
                    && !lower(name).equals("project.json")) {
                preview = entries.get(lower(name)).name;
                break;
            }
        }
        if (preview.isEmpty()) {
            for (String name : List.of("preview.jpg", "preview.png", "preview.gif", "preview.webp")) {
                if (entries.containsKey(name)) { preview = entries.get(name).name; break; }
            }
        }
        boolean reuseProject = projects.size() == 1 && baseProject.strictJson && !project.has("dependency")
                && !project.has("preset")
                && scene.name.equals(project.opt("file")) && preview.equals(project.opt("preview"))
                && !preview.isEmpty();
        project.remove("dependency"); project.remove("preset");
        project.put("file", scene.name);

        Path parent = output.getAbsoluteFile().getParentFile().toPath();
        Files.createDirectories(parent);
        cleanupAbandonedStages(parent.toFile(), System.currentTimeMillis());
        long estimatedInputBytes = 0L;
        for (OutputEntry oe : entries.values()) {
            estimatedInputBytes += Math.max(0L, oe.size);
        }
        long minRequiredSpace = Math.min(256L * 1024 * 1024, estimatedInputBytes) + 32L * 1024 * 1024;
        if (parent.toFile().getUsableSpace() < minRequiredSpace) {
            throw new IOException(
                    AppLocale.tr("剩余存储空间不足，无法转换场景壁纸", "Insufficient storage space to convert scene wallpaper"));
        }
        File stage = Files.createTempDirectory(parent, STAGE_PREFIX).toFile();
        AtomicBoolean stageSafeToDelete = new AtomicBoolean(true);
        try {
            JSONObject general = sceneJson.optJSONObject("general");
            if (resolvedOptions.reduction() != 1) {
                if (general == null) {
                    general = new JSONObject();
                    sceneJson.put("general", general);
                }
                general.put("texturereduction", resolvedOptions.reduction());
            }
            if (resolvedOptions.reduction() != 1 || general != null && general.has("texturereduction")) {
                if (resolvedOptions.reduction() == 1) {
                    general.remove("texturereduction");
                }
                File convertedScene = new File(stage, "scene");
                Files.write(convertedScene.toPath(), SceneJson.encode(sceneJson));
                entries.put(lower(scene.name), new OutputEntry(scene.name, convertedScene));
            }
            if (preview.isEmpty()) {
                preview = "mirage-preview.png";
                while (entries.containsKey(preview)) {
                    preview = "_" + preview;
                }
                File placeholder = new File(stage, "preview");
                String placeholderPng = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk"
                        + "+A8AAQUBAScY42YAAAAASUVORK5CYII=";
                Files.write(placeholder.toPath(), Base64.getDecoder().decode(placeholderPng));
                entries.put(preview, new OutputEntry(preview, placeholder));
            }
            project.put("preview", preview);
            File metadata = new File(stage, "metadata");
            Files.write(metadata.toPath(), reuseProject ? baseProject.bytes : SceneJson.encode(project));
            entries.put("project.json", new OutputEntry("project.json", metadata));
            List<OutputEntry> sourceEntries = new ArrayList<>(entries.values());
            OutputEntry[] convertedEntries = new OutputEntry[sourceEntries.size()];
            List<Integer> texIndices = new ArrayList<>();
            int total = sourceEntries.size() + 1;
            var processed = new AtomicInteger(0);
            Object progressLock = new Object();
            int cpu = Math.max(1, Runtime.getRuntime().availableProcessors());

            for (int i = 0; i < sourceEntries.size(); i++) {
                check(cancelled);
                OutputEntry entry = sourceEntries.get(i);
                String ext = extension(lower(entry.name));
                if (ext.equals("tex")) {
                    convertedEntries[i] = entry;
                    texIndices.add(i);
                } else if (ext.equals("vert") || ext.equals("frag")
                        || (ext.equals("geom") || ext.equals("h")) && lower(entry.name).startsWith("shaders/")) {
                    File target = new File(stage, "asset-" + i);
                    Files.write(
                            target.toPath(), SceneShader.rewrite(entry.name, shaderSource(entry, entries, workshopId)));
                    convertedEntries[i] = new OutputEntry(entry.name, target);
                    resolvedProgress.update(
                            AppLocale.tr("正在转换场景资源…", "Converting scene assets…"), processed.incrementAndGet(), total);
                } else {
                    convertedEntries[i] = entry;
                    resolvedProgress.update(
                            AppLocale.tr("正在转换场景资源…", "Converting scene assets…"), processed.incrementAndGet(), total);
                }
            }

            if (!texIndices.isEmpty()) {
                convertTextures(sourceEntries, convertedEntries, texIndices, stage, resolvedOptions, cpu,
                        total, processed, progressLock, resolvedProgress, cancelled, stageSafeToDelete);
            }

            List<OutputEntry> result = Arrays.asList(convertedEntries);
            long outputDataBytes = 0L;
            for (OutputEntry oe : result) {
                outputDataBytes += Math.max(0L, oe.size);
            }
            if (parent.toFile().getUsableSpace() < outputDataBytes + 4L * 1024 * 1024) {
                throw new IOException(
                        AppLocale.tr(
                        "剩余存储空间不足以写入手机壁纸包", "Insufficient storage space to write mobile wallpaper package"));
            }
            File temporary = new File(stage, "package");
            check(cancelled);
            resolvedProgress.update(
                    AppLocale.tr("正在写入手机壁纸包…", "Writing mobile wallpaper package…"), processed.get(), total);
            write(result, version, temporary, cancelled);
            MobilePackage.inspect(temporary);
            check(cancelled);
            try {
                Files.move(
                        temporary.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException fallbackMove) {
                Files.move(temporary.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            resolvedProgress.update(AppLocale.tr("已完成场景转换", "Scene conversion complete"), total, total);
            return output;
        } finally {
            if (stageSafeToDelete.get()) {
                PackageIo.deleteTreeQuietly(stage);
            }
        }
    }

    static void cleanupAbandonedStages(File parentDir, long nowMs) {
        if (parentDir == null || !parentDir.isDirectory()) {
            return;
        }
        File[] children = parentDir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.getName().startsWith(STAGE_PREFIX)) {
                long mod = child.lastModified();
                if (mod <= 0L || nowMs - mod > STALE_STAGE_MAX_AGE_MS) {
                    PackageIo.deleteTreeQuietly(child);
                }
            }
        }
    }

    private static void convertTextures(List<OutputEntry> sourceEntries, OutputEntry[] convertedEntries,
                                        List<Integer> texIndices, File stage, SceneExportOptions options, int cpu,
                                        int total, AtomicInteger processed, Object progressLock,
                                        Progress progress, BooleanSupplier cancelled,
                                        AtomicBoolean stageSafeToDelete) throws Exception {
        texIndices.sort((a, b) -> Long.compare(sourceEntries.get(b).size, sourceEntries.get(a).size));
        int workerCap = DevicePerformanceProfile.conversionMaxWorkers(null, 6);
        int maxWorkers = Math.min(Math.min(workerCap, cpu), texIndices.size());
        int totalPermitsMb = (int) Math.max(
                32L, Math.min(512L, (Runtime.getRuntime().maxMemory() / 2) / (1024 * 1024)));
        if (maxWorkers <= 1) {
            int index = texIndices.get(0);
            OutputEntry converted = convertTexture(sourceEntries.get(index), new File(stage, "asset-" + index),
                    options, totalPermitsMb, null, cpu, 1, null, cancelled);
            convertedEntries[index] = converted;
            progress.update(AppLocale.tr("正在转换场景资源…", "Converting scene assets…"), processed.incrementAndGet(), total);
            return;
        }
        var memoryPermits = new Semaphore(totalPermitsMb);
        var nextTask = new AtomicInteger(0);
        var activeWorkers = new AtomicInteger(maxWorkers);
        var aborted = new AtomicBoolean(false);
        var firstError = new AtomicReference<Throwable>();
        BooleanSupplier workerCancelled = () -> aborted.get() || cancelled.getAsBoolean();
        var workerSeq = new AtomicInteger(0);
        ExecutorService pool = Executors.newFixedThreadPool(maxWorkers, runnable -> {
            Thread thread = new Thread(runnable, "mirage-scene-worker-" + workerSeq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        try {
            for (int w = 0; w < maxWorkers; w++) {
                pool.execute(() -> {
                    try {
                        while (true) {
                            check(workerCancelled);
                            int taskPos = nextTask.getAndIncrement();
                            if (taskPos >= texIndices.size()) {
                                break;
                            }
                            int entryIndex = texIndices.get(taskPos);
                            OutputEntry entry = sourceEntries.get(entryIndex);
                            OutputEntry converted = convertTexture(entry, new File(stage, "asset-" + entryIndex),
                                    options, totalPermitsMb, memoryPermits, cpu, maxWorkers, activeWorkers,
                                    workerCancelled);
                            convertedEntries[entryIndex] = converted;
                            int done = processed.incrementAndGet();
                            synchronized (progressLock) {
                                progress.update(AppLocale.tr("正在转换场景资源…", "Converting scene assets…"), done, total);
                            }
                        }
                    } catch (Throwable error) {
                        firstError.compareAndSet(null, error);
                        aborted.set(true);
                    } finally {
                        activeWorkers.decrementAndGet();
                    }
                });
            }
        } finally {
            pool.shutdown();
            boolean cancelledDuringWait = false;
            long abortDeadlineNs = 0L;
            while (true) {
                try {
                    if (pool.awaitTermination(50, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                    if (workerCancelled.getAsBoolean()) {
                        aborted.set(true);
                        pool.shutdownNow();
                        if (abortDeadlineNs == 0L) {
                            abortDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                        } else if (System.nanoTime() >= abortDeadlineNs) {
                            stageSafeToDelete.set(false);
                            break;
                        }
                    }
                } catch (InterruptedException interrupted) {
                    aborted.set(true);
                    pool.shutdownNow();
                    cancelledDuringWait = true;
                    if (abortDeadlineNs == 0L) {
                        abortDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    } else if (System.nanoTime() >= abortDeadlineNs) {
                        stageSafeToDelete.set(false);
                        break;
                    }
                }
            }
            if (cancelledDuringWait) {
                Thread.currentThread().interrupt();
            }
        }
        Throwable error = firstError.get();
        if (error != null) {
            if (error instanceof Exception ex) {
                throw ex;
            }
            if (error instanceof Error err) {
                throw err;
            }
            throw new IOException(error);
        }
    }

    private static byte[] shaderSource(OutputEntry shader, Map<String, OutputEntry> entries, long workshopId)
            throws IOException {
        String name = lower(shader.name);
        String[] parts = name.split("/");
        String ext = extension(name);
        if ((parts.length == 5 || parts.length == 4) && parts[0].equals("shaders") && parts[1].equals("workshop")
                && (ext.equals("vert") || ext.equals("frag"))) {
            String assetId = parts[2];
            for (String prefix : List.of("assets/zcompat/scene/shaders/", "zcompat/scene/shaders/")) {
                String directory = prefix + assetId + "/";
                OutputEntry config = entries.get(directory + "config.json");
                if (config == null || config.size > 64 * 1024) {
                    continue;
                }
                try {
                    var settings = SceneJson.parseObject(config.read(64 * 1024));
                    long maxProjectId = SceneZCompat.parseUnsignedId(settings.opt("maximumprojectid"));
                    if (maxProjectId != 0L && !SceneZCompat.withinMaxProjectId(workshopId, maxProjectId)) {
                        continue;
                    }
                    Object value = settings.opt(ext);
                    if (value instanceof String path && MobilePackage.safeName(path)) {
                        OutputEntry replacement = entries.get(directory + lower(path));
                        if (replacement != null && replacement.size <= 4 * 1024 * 1024) {
                            return replacement.read(4 * 1024 * 1024);
                        }
                    }
                } catch (JSONException invalid) {
                    // Incomplete compatibility assets can fall back to built-in rules or the project shader.
                }
            }
            byte[] builtin = SceneZCompat.lookup(assetId, ext, workshopId);
            if (builtin != null) {
                return builtin;
            }
        }
        return shader.read(4 * 1024 * 1024);
    }

    private static ProjectSource readProject(File root) throws Exception {
        File file = PackageIo.containedNoLinks(
                root, "project.json", AppLocale.tr("场景项目路径不安全或含链接", "Unsafe or symlinked scene project path"));
        if (!file.isFile() || file.length() > 1024 * 1024) {
            throw new IOException(AppLocale.tr("场景项目文件无效", "Invalid scene project file"));
        }
        byte[] bytes = Files.readAllBytes(file.toPath());
        JSONObject project = SceneJson.parseObject(bytes);
        if (!"scene".equalsIgnoreCase(project.optString("type"))) {
            throw new IOException(AppLocale.tr("基础作品不是场景壁纸", "Base item is not a scene wallpaper"));
        }
        return new ProjectSource(project, bytes, SceneJson.isStrictJson(bytes));
    }

    private static void applyPreset(JSONObject base, JSONObject preset) throws Exception {
        JSONObject overrides = preset.optJSONObject("preset");
        if (overrides != null) {
            JSONObject general = base.optJSONObject("general");
            if (general == null) { general = new JSONObject(); base.put("general", general); }
            JSONObject properties = general.optJSONObject("properties");
            if (properties == null) { properties = new JSONObject(); general.put("properties", properties); }
            for (Iterator<String> it = overrides.keys(); it.hasNext();) {
                String key = it.next(); Object value = overrides.get(key);
                if (value == JSONObject.NULL) {
                    continue;
                }
                JSONObject property = properties.optJSONObject(key);
                if (property == null) {
                    property = new JSONObject()
                            .put("type", value instanceof Boolean ? "bool" : value instanceof Number ? "slider"
                            : "textinput");
                    properties.put(key, property);
                }
                property.put("value", value);
            }
        }
        for (String key : List.of(
                "title", "author", "approved", "contentrating", "description", "tags", "visibility", "workshopid",
                "workshopurl")) {
            if (!preset.isNull(key)) {
                base.put(key, preset.get(key));
            }
        }
    }

    private static void collectLoose(
            File root, File archive, Map<String, OutputEntry> entries, BooleanSupplier cancelled) throws IOException {
        Set<String> loose = new HashSet<>();
        try (var paths = Files.walk(root.toPath(), 32)) {
            for (var it = paths.iterator(); it.hasNext();) {
                check(cancelled);
                Path path = it.next();
                if (path.equals(root.toPath())) {
                    continue;
                }
                String name = root.toPath().relativize(path).toString().replace(File.separatorChar, '/');
                String key = lower(name);
                if (key.equals("project.json") || path.toFile().equals(archive) || key.equals("scene.pkg")
                        || key.endsWith(".mpkg") || isEditorJunk(key)
                        || Arrays.stream(name.split("/")).anyMatch(part -> part.startsWith("."))) {
                    continue;
                }
                if (Files.isSymbolicLink(path)) {
                    throw new IOException(AppLocale.tr("场景资源不能使用链接：", "Scene asset cannot be a symlink: ") + name);
                }
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (!MobilePackage.safeName(name) || !loose.add(key)) {
                    throw new IOException(AppLocale.tr("场景文件路径冲突：", "Conflicting scene file path: ") + name);
                }
                entries.put(key, new OutputEntry(name, path.toFile()));
                if (entries.size() > 100_000) {
                    throw new IOException(AppLocale.tr("场景文件数量过多", "Too many scene files"));
                }
            }
        } catch (UncheckedIOException error) {
            throw error.getCause() != null ? error.getCause() : new IOException(error);
        }
    }

    private static boolean isEditorJunk(String key) {
        return key.endsWith(".tex-json") || key.endsWith(".dxs")
                || key.startsWith("shaders/blobssm")
                || key.endsWith(".psd") || key.endsWith(".xcf")
                || key.endsWith(".blend") || key.endsWith(".fbx")
                || key.endsWith(".3ds") || key.endsWith(".dae")
                || key.endsWith(".obj");
    }

    private static String lower(String name) { return name.toLowerCase(Locale.ROOT); }

    private static PackageInfo readPackage(File file) throws Exception {
        long fileSize = file.length();
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            if (PackageIo.readWord(input) != 8) {
                throw new IOException(AppLocale.tr("scene.pkg 头无效", "Invalid scene.pkg header"));
            }
            String version = PackageIo.readAscii(input, 8);
            if (!version.matches("PKGV[0-9]{4}")) {
                throw new IOException(AppLocale.tr("暂不支持此 scene.pkg 版本", "Unsupported scene.pkg version"));
            }
            long count = PackageIo.readWord(input);
            if (count < 1 || count > 100_000) {
                throw new IOException(AppLocale.tr("scene.pkg 目录无效", "Invalid scene.pkg directory"));
            }
            List<SourceEntry> entries = new ArrayList<>((int) count);
            Set<String> names = new HashSet<>();
            for (int i = 0; i < count; i++) {
                long nameLength = PackageIo.readWord(input);
                if (nameLength < 1 || nameLength > 1024) {
                    throw new IOException(AppLocale.tr("scene.pkg 路径无效", "Invalid path in scene.pkg"));
                }
                byte[] raw = new byte[(int) nameLength]; input.readFully(raw);
                String name = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString()
                        .replace('\\', '/');
                if (!MobilePackage.safeName(name) || !names.add(name.toLowerCase(Locale.ROOT))) {
                    throw new IOException(
                            AppLocale.tr("scene.pkg 含不安全或重复路径", "scene.pkg contains unsafe or duplicate path"));
                }
                entries.add(new SourceEntry(name, PackageIo.readWord(input), PackageIo.readWord(input)));
                if (input.getFilePointer() > 16 * 1024 * 1024) {
                    throw new IOException(AppLocale.tr("scene.pkg 目录过大", "scene.pkg directory is too large"));
                }
            }
            long start = input.getFilePointer();
            List<long[]> ranges = new ArrayList<>();
            for (SourceEntry entry : entries) {
                if (entry.offset > fileSize - start || entry.size > fileSize - start - entry.offset) {
                    throw new IOException(AppLocale.tr("scene.pkg 文件范围越界", "scene.pkg entry range out of bounds"));
                }
                if (entry.size > 0) {
                    ranges.add(new long[]{entry.offset, entry.offset + entry.size});
                }
            }
            ranges.sort(Comparator.comparingLong(range -> range[0]));
            for (int i = 1; i < ranges.size(); i++) {
                if (ranges.get(i)[0] < ranges.get(i - 1)[1]) {
                    throw new IOException(AppLocale.tr("scene.pkg 文件范围重叠", "scene.pkg entry ranges overlap"));
                }
            }
            return new PackageInfo(version, entries, start);
        }
    }

    private static String mobileVersion(String source) throws IOException {
        int version = Integer.parseInt(source.substring(4));
        int mobile = switch (version) {
            case 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 -> 14;
            case 17 -> 15;
            case 18 -> 16;
            case 19 -> 17;
            case 20 -> 18;
            case 21, 22, 23 -> 19;
            case 24 -> 20;
            default -> throw new IOException(
                    AppLocale.tr("暂不支持 scene.pkg 版本 ", "Unsupported scene.pkg version: ") + source);
        };
        return String.format(Locale.ROOT, "PKGM%04d", mobile);
    }

    private static void requireRemaining(RandomAccessFile file, long end, int needed) throws IOException {
        if (needed > end - file.getFilePointer()) {
            throw new IOException(AppLocale.tr("TEX 头部截断", "Truncated TEX header"));
        }
    }

    private static boolean isLargeStreamingTexture(OutputEntry entry, BooleanSupplier cancelled) throws IOException {
        if (entry.size < 48) {
            return false;
        }
        long end = entry.offset + entry.size;
        try (RandomAccessFile file = new RandomAccessFile(entry.file, "r")) {
            file.seek(entry.offset);
            requireRemaining(file, end, 42);
            if (!PackageIo.readAscii(file, 9).matches("TEXV000[1-5]\\u0000")
                    || !PackageIo.readAscii(file, 9).equals("TEXI0001\0")) {
                return false;
            }
            int format = (int) PackageIo.readWord(file), flags = (int) PackageIo.readWord(file);
            long texWidth = PackageIo.readWord(file), texHeight = PackageIo.readWord(file);
            if (texWidth < 1 || texHeight < 1) {
                throw new IOException(AppLocale.tr("TEX 头尺寸无效", "Invalid TEX header dimensions"));
            }
            boolean is3d = (flags & FLAG_IS_3D) != 0;
            int remainingHeader = is3d ? 16 : 12;
            requireRemaining(file, end, remainingHeader + 13);
            if (file.skipBytes(remainingHeader) != remainingHeader) {
                return false;
            }
            String stamp = PackageIo.readAscii(file, 9);
            if (!stamp.matches("TEXB000[1-4]\u0000")) {
                return false;
            }
            int version = stamp.charAt(7) - '0';
            long count = PackageIo.readWord(file);
            int imageType = -1;
            if (version >= 3) {
                requireRemaining(file, end, 4);
                imageType = (int) PackageIo.readWord(file);
            }
            long videoFlag = 0;
            if (version == 4) {
                requireRemaining(file, end, 4);
                videoFlag = PackageIo.readWord(file);
            }
            boolean video = version == 4 && (imageType == 35 || imageType == -1 && videoFlag == 1);
            if (!video && (flags & FLAG_STREAMING) == 0 && !is3d && !(imageType < 0 && isPassthroughFormat(format))) {
                return false;
            }
            if (count < 1 || count > 4096) {
                throw new IOException(AppLocale.tr("TEX 槽位无效", "Invalid TEX slot count"));
            }
            for (long slot = 0; slot < count; slot++) {
                check(cancelled);
                requireRemaining(file, end, 4);
                long levels = PackageIo.readWord(file);
                if (levels < 1 || levels > 64) {
                    throw new IOException(AppLocale.tr("TEX mip 无效", "Invalid TEX mip count"));
                }
                for (int level = 0; level < levels; level++) {
                    if (video) {
                        requireRemaining(file, end, 9);
                        if (PackageIo.readWord(file) != 1 || PackageIo.readWord(file) != 2) {
                            throw new IOException(AppLocale.tr("视频纹理头无效", "Invalid video texture header"));
                        }
                        int condLen = 0;
                        while (true) {
                            requireRemaining(file, end, 1);
                            if (file.readUnsignedByte() == 0) {
                                break;
                            }
                            if (++condLen >= 65536) {
                                throw new IOException(AppLocale.tr("视频纹理条件过大", "Video texture condition is too large"));
                            }
                        }
                        requireRemaining(file, end, 4);
                        if (PackageIo.readWord(file) != 1) {
                            throw new IOException(AppLocale.tr("视频纹理头无效", "Invalid video texture header"));
                        }
                    }
                    requireRemaining(file, end, is3d ? 12 : 8);
                    long width = PackageIo.readWord(file), height = PackageIo.readWord(file);
                    if (width < 1 || height < 1 || width > 16384 || height > 16384) {
                        throw new IOException(AppLocale.tr("TEX 尺寸无效", "Invalid TEX dimensions"));
                    }
                    if (is3d) {
                        long mipDepth = PackageIo.readWord(file);
                        if (mipDepth < 1 || mipDepth > 4096) {
                            throw new IOException(AppLocale.tr("TEX mip 深度无效", "Invalid TEX mip depth"));
                        }
                    }
                    if (version >= 2) {
                        requireRemaining(file, end, 8);
                        PackageIo.readWord(file);
                        PackageIo.readWord(file);
                    }
                    requireRemaining(file, end, 4);
                    long length = PackageIo.readWord(file), offset = file.getFilePointer();
                    if (length < 1 || length > end - offset) {
                        throw new IOException(AppLocale.tr("TEX 数据长度无效", "Invalid TEX data length"));
                    }
                    file.seek(offset + length);
                }
            }
            if (file.getFilePointer() < end && ((flags & 4) == 0 || end - file.getFilePointer() < 13
                    || !PackageIo.readAscii(file, 9).matches("TEXS[0-9]{4}\u0000"))) {
                throw new IOException(AppLocale.tr("TEX 附加数据无效", "Invalid trailing TEX data"));
            }
            return true;
        }
    }

    private static boolean isPassthroughFormat(int format) {
        return format == 2 || format == 3 || format == 5 || format == 8 || format == 9 || format == 10 || format == 11;
    }

    private static boolean passthrough(Texture t) {
        return t.video || (t.flags & FLAG_STREAMING) != 0 || (t.flags & FLAG_IS_3D) != 0 || t.depth > 1
                || (t.imageType < 0 && isPassthroughFormat(t.format));
    }

    private static boolean shouldConvertProfile(Texture t, String name, SceneExportOptions options) {
        return !passthrough(t) && (t.format != 1 || t.imageType >= 0 || options.pixelArt() || forceEtc2(name));
    }

    private static int estimateWorkingMb(Texture t, String name, SceneExportOptions options, int maxPermitsMb) {
        int mapWidth = t.mapWidth > 0 ? t.mapWidth : t.width;
        int mapHeight = t.mapHeight > 0 ? t.mapHeight : t.height;
        boolean rgba = (t.format == 0 || t.format == 1) && (options.pixelArt() || !forceEtc2(name));
        long maxBytes = 0L;
        for (List<Mip> slot : t.slots) {
            if (slot == null || slot.isEmpty()) {
                continue;
            }
            Selection sel = selectMip(slot, mapWidth, mapHeight, options);
            Mip mip = sel.mip;
            long bytes = (long) mip.length + (mip.compressed ? (long) mip.rawSize : 0L);
            if (t.imageType >= 0) {
                long rgbaBytes = (long) mip.width * mip.height * 4L;
                bytes += Math.max(12L * 1024 * 1024, Math.min(64L * 1024 * 1024, rgbaBytes));
            }
            int outW = rgba ? sel.width : padded(sel.width);
            int outH = rgba ? sel.height : padded(sel.height);
            long rawOutBytes = (long) outW * outH * (rgba ? 4L : 1L);
            // Account for in-memory buffer + LZ4 compress buffer (writeLargeMip up to 24 MiB x2 = 48 MiB).
            long outBytes = rawOutBytes <= 8L * 1024 * 1024
                    ? rawOutBytes * 2L
                    : Math.min(48L * 1024 * 1024, rawOutBytes * 2L);
            bytes += outBytes + Math.min(MAX_SPRITE_BYTES, Math.max(0, t.spriteLength));
            if (bytes > maxBytes) {
                maxBytes = bytes;
            }
        }
        return (int) Math.max(1L, Math.min(maxPermitsMb, (maxBytes + 1024L * 1024L - 1L) / (1024L * 1024L)));
    }

    private static void acquireMemoryPermits(Semaphore memoryPermits, int permits, BooleanSupplier cancelled)
            throws IOException {
        boolean acquired = false;
        while (!acquired) {
            check(cancelled);
            try {
                acquired = memoryPermits.tryAcquire(permits, 50, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(AppLocale.tr("场景转换已暂停", "Scene conversion paused"), interrupted);
            }
        }
    }

    private static OutputEntry convertTexture(OutputEntry entry, File target, SceneExportOptions options,
                                              int totalPermitsMb, Semaphore memoryPermits,
                                              int cpu, int maxWorkers, AtomicInteger activeWorkers,
                                              BooleanSupplier cancelled) throws IOException {
        try {
            if (entry.size > 96L * 1024 * 1024 && isLargeStreamingTexture(entry, cancelled)) {
                return entry;
            }
            // Read TEX headers and mip payloads via streaming RandomAccessFile instead of
            // FileChannel.map() to prevent SIGBUS on truncated/evicted storage and 32-bit VA exhaustion.
            try (var file = new RandomAccessFile(entry.file, "r")) {
                Texture texture = parseTextureHeader(file, entry.offset, entry.size, entry.name, cancelled);
                if (!shouldConvertProfile(texture, entry.name, options)) {
                    return entry;
                }
                int needMb = 0;
                if (memoryPermits != null) {
                    needMb = estimateWorkingMb(texture, entry.name, options, totalPermitsMb);
                    acquireMemoryPermits(memoryPermits, needMb, cancelled);
                }
                try {
                    int workers = (memoryPermits == null || activeWorkers.get() <= 1 || needMb >= totalPermitsMb / 2)
                            ? Math.min(8, cpu) : Math.max(1, cpu / maxWorkers);
                    writeProfileTexture(file, entry.offset, entry.name, target, texture, options, workers, cancelled);
                    return new OutputEntry(entry.name, target);
                } finally {
                    if (memoryPermits != null) {
                        memoryPermits.release(needMb);
                    }
                }
            }
        } catch (IOException | IllegalArgumentException | java.nio.BufferUnderflowException error) {
            throw new IOException(AppLocale.trf(
                    "纹理 %s：%s",
                    "Texture %s: %s",
                    entry.name,
                    error.getMessage() == null ? AppLocale.tr("TEX 数据截断", "Truncated TEX data") : error.getMessage()),
                    error);
        }
    }

    private static final class RawByteArrayOutputStream extends ByteArrayOutputStream {
        RawByteArrayOutputStream(int size) { super(size); }
        byte[] buffer() { return buf; }
    }

    private record Selection(
            Mip mip, int cropWidth, int cropHeight, int contentWidth, int contentHeight, int width, int height,
            int factor) {}

    private static Selection selectMip(List<Mip> slot, int mapWidth, int mapHeight, SceneExportOptions options) {
        Mip base = slot.get(0);
        int contentWidth = Math.min(mapWidth, base.width);
        int contentHeight = Math.min(mapHeight, base.height);
        int factor = options.factor(contentWidth, contentHeight);
        int outputWidth = Math.max(1, contentWidth / factor), outputHeight = Math.max(1, contentHeight / factor);
        Mip chosen = base;
        int cropWidth = contentWidth, cropHeight = contentHeight;
        long inputLimit = Runtime.getRuntime().maxMemory() / 3;
        if (!fitsProfileInput(base, inputLimit)) {
            for (Mip mip : slot) {
                int w = Math.max(1, (int) ((long) contentWidth * mip.width / base.width));
                int h = Math.max(1, (int) ((long) contentHeight * mip.height / base.height));
                if (fitsProfileInput(mip, inputLimit) && w >= outputWidth && h >= outputHeight && w <= cropWidth
                        && h <= cropHeight) {
                    chosen = mip; cropWidth = w; cropHeight = h;
                }
            }
        }
        return new Selection(
                chosen, cropWidth, cropHeight, contentWidth, contentHeight, outputWidth, outputHeight, factor);
    }

    private static boolean fitsProfileInput(Mip mip, long inputLimit) {
        long limit = Math.min(MAX_MIP_BYTES, inputLimit);
        return mip.length <= limit && (!mip.compressed || mip.rawSize <= limit);
    }

    private static boolean forceEtc2(String name) {
        int slash = name.lastIndexOf('/');
        if (slash < 0) {
            return false;
        }
        String directory = lower(name.substring(0, slash));
        return directory.equals("materials") || directory.equals("materials/masks");
    }

    private static void writeProfileTexture(RandomAccessFile source, long entryOffset, String name, File target,
                                            Texture t, SceneExportOptions options,
                                            int workers, BooleanSupplier cancelled) throws IOException {
        boolean sprite = t.spriteLength > 0;
        boolean rgba = (t.format == 0 || t.format == 1) && (options.pixelArt() || !forceEtc2(name));
        int mapWidth = t.mapWidth > 0 ? t.mapWidth : t.width, mapHeight = t.mapHeight > 0 ? t.mapHeight : t.height;
        List<Selection> slots = new ArrayList<>();
        for (var slot : t.slots) {
            slots.add(selectMip(slot, mapWidth, mapHeight, options));
        }
        Selection first = slots.get(0);
        int width = rgba ? first.width : padded(first.width), height = rgba ? first.height : padded(first.height);
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 65536)) {
            stamp(out, "TEXV0005"); stamp(out, "TEXI0001"); PackageIo.writeWord(out, rgba ? 0 : 5);
            PackageIo.writeInt32(out, (t.flags & ~0x40000000) | (t.originalMipCount == 1 ? FLAG_RAW_MOBILE : 0));
            if (sprite) {
                PackageIo.writeWord(out, Math.min(t.width, mapWidth)); PackageIo.writeWord(
                        out, Math.min(t.height, mapHeight));
            } else if (rgba) {
                PackageIo.writeWord(out, first.contentWidth); PackageIo.writeWord(out, first.contentHeight);
            } else {
                PackageIo.writeWord(
                        out, (int) Math.min(Integer.MAX_VALUE, (long) width * first.contentWidth / first.width));
                PackageIo.writeWord(
                        out, (int) Math.min(Integer.MAX_VALUE, (long) height * first.contentHeight / first.height));
            }
            PackageIo.writeWord(out, mapWidth); PackageIo.writeWord(out, mapHeight); PackageIo.writeInt32(
                    out, t.reserved);
            stamp(out, "TEXB0004"); PackageIo.writeWord(out, slots.size()); PackageIo.writeInt32(
                    out, -1); PackageIo.writeWord(out, 0);
            for (Selection selection : slots) {
                check(cancelled);
                Mip mip = selection.mip;
                long memLimit = Runtime.getRuntime().maxMemory() / 3;
                if (mip.length > memLimit || (mip.compressed && mip.rawSize > memLimit)) {
                    throw new IOException(
                            AppLocale.tr(
                            "纹理数据超过设备内存，请选择较低的导出档位",
                            "Texture data exceeds device memory; choose a lower export quality preset"));
                }
                byte[] rawSlice = new byte[mip.length];
                source.seek(entryOffset + mip.offset);
                source.readFully(rawSlice);
                byte[] payload;
                if (mip.compressed) {
                    payload = SceneLz4.decompress(rawSlice, 0, mip.length, mip.rawSize);
                    rawSlice = null;
                } else {
                    payload = rawSlice;
                }
                int w = rgba ? selection.width : padded(selection.width), h = rgba ? selection.height
                        : padded(selection.height);
                int size = Math.toIntExact((long) w * h * (rgba ? 4 : 1));
                SceneTexturePixels opened = openPixels(t, mip, payload, cancelled);
                payload = null;
                try (SceneTexturePixels pixels = opened) {
                    if (size <= 8 * 1024 * 1024) {
                        var buffer = new RawByteArrayOutputStream(size);
                        pixels.write(
                                buffer, selection.cropWidth, selection.cropHeight, selection.width, selection.height,
                                w, h, rgba, workers, cancelled);
                        SceneLz4.CompressedMip compressed = size >= SceneLz4.MIN_MIP_SIZE
                                ? SceneLz4.compressMip(buffer.buffer(), buffer.size(), cancelled) : null;
                        mipHeader(out, w, h, size, compressed == null ? size : compressed.length(), compressed != null);
                        if (compressed == null) {
                            buffer.writeTo(out);
                        } else {
                            out.write(compressed.data(), 0, compressed.length());
                        }
                    } else {
                        writeLargeMip(
                                out, target.getParentFile().toPath(), pixels, selection, w, h, size, rgba, workers,
                                cancelled);
                    }
                }
            }
            if (sprite) {
                if (t.sprite == null) {
                    byte[] spriteBytes = new byte[t.spriteLength];
                    source.seek(entryOffset + t.spriteOffset);
                    source.readFully(spriteBytes);
                    t.sprite = spriteBytes;
                }
                int[] slotFactors = new int[slots.size()];
                for (int i = 0; i < slots.size(); i++) {
                    slotFactors[i] = slots.get(i).factor();
                }
                writeSprite(out, t, slotFactors, true, cancelled);
            }
        }
    }

    @SuppressLint("UsableSpace")
    private static void writeLargeMip(OutputStream out, Path stage, SceneTexturePixels pixels, Selection selection,
                                      int width, int height, int size, boolean rgba, int workers,
                                      BooleanSupplier cancelled) throws IOException {
        long requiredBytes = Math.max(0L, size) + 32L * 1024L * 1024L;
        if (stage.toFile().getUsableSpace() < requiredBytes) {
            throw new IOException(AppLocale.tr(
                    "剩余存储空间不足，无法导出大尺寸纹理",
                    "Insufficient storage space to export large texture"));
        }
        Path raw = Files.createTempFile(stage, "mip-", ".raw");
        try {
            try (OutputStream pixelsOut = new BufferedOutputStream(Files.newOutputStream(raw), 65536)) {
                pixels.write(pixelsOut, selection.cropWidth, selection.cropHeight, selection.width, selection.height,
                        width, height, rgba, workers, cancelled);
            }
            pixels.close();
            // Avoid FileChannel.map() (SIGBUS under disk pressure & 32-bit VA exhaustion).
            // Compress in-memory only when safely within heap budget; otherwise stream raw directly.
            SceneLz4.CompressedMip compressed = null;
            if (size <= 24 * 1024 * 1024 && Runtime.getRuntime().maxMemory() >= 192L * 1024 * 1024) {
                try {
                    byte[] rawBytes = Files.readAllBytes(raw);
                    if (rawBytes.length == size) {
                        compressed = SceneLz4.compressMip(rawBytes, size, cancelled);
                    }
                } catch (OutOfMemoryError ignored) {
                    compressed = null;
                }
            }
            if (compressed != null) {
                mipHeader(out, width, height, size, compressed.length(), true);
                out.write(compressed.data(), 0, compressed.length());
                return;
            }
            mipHeader(out, width, height, size, size, false);
            try (InputStream payload = Files.newInputStream(raw)) {
                byte[] buffer = new byte[65536];
                long remaining = size;
                while (remaining > 0L) {
                    check(cancelled);
                    int toRead = (int) Math.min(buffer.length, remaining);
                    int read = payload.read(buffer, 0, toRead);
                    if (read < 0) {
                        throw new IOException(AppLocale.tr("临时纹理文件读取不完整", "Incomplete temporary texture file read"));
                    }
                    out.write(buffer, 0, read);
                    remaining -= read;
                }
            }
        } finally {
            Files.deleteIfExists(raw);
        }
    }

    private static boolean hasEmbeddedImageSignature(byte[] data) {
        if (data == null || data.length < 4) {
            return false;
        }
        // JPEG (FF D8 FF)
        if ((data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xd8 && (data[2] & 0xff) == 0xff) {
            return true;
        }
        // PNG (89 50 4E 47 0D 0A 1A 0A)
        if (data.length >= 8 && (data[0] & 0xff) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G'
                && data[4] == 0x0d && data[5] == 0x0a && data[6] == 0x1a && data[7] == 0x0a) {
            return true;
        }
        // WebP (RIFF....WEBP)
        if (data.length >= 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return true;
        }
        // GIF87a / GIF89a
        if (data.length >= 6 && data[0] == 'G' && data[1] == 'I' && data[2] == 'F' && data[3] == '8'
                && (data[4] == '7' || data[4] == '9') && data[5] == 'a') {
            return true;
        }
        return false;
    }

    private static boolean isRegionDecodable(byte[] data) {
        if (data == null || data.length < 4) {
            return false;
        }
        // Android BitmapRegionDecoder supports JPEG, PNG, and WebP only (not GIF or BMP).
        if ((data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xd8 && (data[2] & 0xff) == 0xff) {
            return true;
        }
        if (data.length >= 8 && (data[0] & 0xff) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G'
                && data[4] == 0x0d && data[5] == 0x0a && data[6] == 0x1a && data[7] == 0x0a) {
            return true;
        }
        return data.length >= 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P';
    }

    static SceneTexturePixels openPixels(Texture texture, Mip mip, byte[] data, BooleanSupplier cancelled)
            throws IOException {
        long bytes = (long) mip.width * mip.height * 4;
        // Native uncompressed RGBA8888 (imageType < 0, format == 0, exact byte length) must NOT be
        // sniffed as JPEG/DDS; otherwise raw pixels starting with RGB(255,216,255) or "DDS " fail!
        boolean exactRawRgba = texture.imageType < 0 && texture.format == 0 && (long) data.length == bytes;
        if (exactRawRgba) {
            return new SceneTexturePixels(data, mip.width);
        }
        boolean dds = SceneBlockTexture.isDds(data);
        boolean embedded = !dds && (texture.imageType >= 0
                || texture.format == 0 && (data.length != bytes || hasEmbeddedImageSignature(data)));
        if (dds) {
            return new SceneTexturePixels(
                    SceneBlockTexture.ddsRows(data, mip.width, mip.height), mip.width, mip.height);
        }
        boolean large = bytes > 16L * 1024 * 1024 || bytes + data.length > Runtime.getRuntime().maxMemory() / 2;
        if (embedded && large && isRegionDecodable(data)) {
            return new SceneTexturePixels(data, mip.width, mip.height);
        }
        if (embedded) {
            return new SceneTexturePixels(decodeBitmap(data, mip.width, mip.height, large), mip.width, mip.height);
        }
        if (texture.format == 0) {
            return new SceneTexturePixels(data, mip.width);
        }
        if (texture.format == 1 && (long) data.length == (long) mip.width * mip.height * 3) {
            return new SceneTexturePixels(data, mip.width, true);
        }
        if (SceneBlockTexture.isSupportedBcFormat(texture.format)) {
            return new SceneTexturePixels(
                    SceneBlockTexture.rows(data, 0, texture.format, mip.width, mip.height, false), mip.width,
                    mip.height);
        }
        throw new IOException(AppLocale.tr("不支持的纹理格式 ", "Unsupported texture format ") + texture.format);
    }

    private static int padded(int size) { return (size + 3) & ~3; }

    private static void mipHeader(OutputStream out, int w, int h, int size, int payload, boolean compressed)
            throws IOException {
        PackageIo.writeWord(out, 1); PackageIo.writeWord(out, w); PackageIo.writeWord(out, h); PackageIo.writeWord(
                out, compressed ? 1 : 0);
        PackageIo.writeWord(out, size); PackageIo.writeWord(out, payload);
    }

    private static void writeSprite(OutputStream out, Texture texture, int[] slotFactors,
                                    boolean groupByImage, BooleanSupplier cancelled) throws IOException {
        ByteBuffer input = ByteBuffer.wrap(texture.sprite).order(ByteOrder.LITTLE_ENDIAN);
        String version = readStamp(input, "TEXS");
        if (!version.matches("TEXS000[123]")) {
            throw new IOException(AppLocale.tr("不支持的精灵图集版本 ", "Unsupported sprite sheet version ") + version);
        }
        int frames = input.getInt();
        int width = texture.mapWidth > 0 ? texture.mapWidth : texture.width;
        int height = texture.mapHeight > 0 ? texture.mapHeight : texture.height;
        if (version.equals("TEXS0003")) { width = input.getInt(); height = input.getInt(); }
        if (frames < 1 || width < 1 || height < 1 || (long) frames * 32 != input.remaining()) {
            throw new IOException(AppLocale.tr("精灵图集数据无效", "Invalid sprite sheet data"));
        }
        stamp(out, "TEXS0003"); PackageIo.writeWord(out, frames); PackageIo.writeWord(out, width); PackageIo.writeWord(
                out, height);
        int[] order = groupByImage
                && texture.slots.size() > 1 ? spriteOrder(input, frames, texture.slots.size(), cancelled) : null;
        for (int i = 0; i < frames; i++) {
            if ((i & 255) == 0) {
                check(cancelled);
            }
            if (order != null) {
                input.position(order[i]);
            }
            int slot = input.getInt();
            if (slot < 0 || slot >= texture.slots.size()) {
                throw new IOException(AppLocale.tr("精灵帧引用了不存在的纹理", "Sprite frame references missing texture"));
            }
            int factor = slotFactors != null && slot < slotFactors.length ? slotFactors[slot] : 1;
            PackageIo.writeWord(out, slot); PackageIo.writeInt32(out, input.getInt());
            for (int j = 0; j < 6; j++) {
                int value = input.getInt();
                float coordinate = version.equals("TEXS0001") ? (float) value : Float.intBitsToFloat(value);
                if (factor > 1) {
                    coordinate /= factor;
                }
                PackageIo.writeInt32(out, Float.floatToRawIntBits(coordinate));
            }
        }
    }

    private static int[] spriteOrder(ByteBuffer frames, int count, int slots, BooleanSupplier cancelled)
            throws IOException {
        int start = frames.position();
        int[] positions = new int[slots + 1];
        for (int i = 0; i < count; i++) {
            if ((i & 255) == 0) {
                check(cancelled);
            }
            int slot = frames.getInt(start + i * 32);
            if (slot < 0 || slot >= slots) {
                throw new IOException(AppLocale.tr("精灵帧引用了不存在的纹理", "Sprite frame references missing texture"));
            }
            positions[slot + 1]++;
        }
        for (int i = 1; i < slots; i++) {
            positions[i] += positions[i - 1];
        }
        int[] order = new int[count];
        for (int i = 0; i < count; i++) {
            if ((i & 255) == 0) {
                check(cancelled);
            }
            int offset = start + i * 32;
            order[positions[frames.getInt(offset)]++] = offset;
        }
        return order;
    }

    private static Bitmap decodeBitmap(byte[] source, int width, int height, boolean large) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(source, 0, source.length, options);
        if (options.outWidth != width || options.outHeight != height) {
            throw new IOException(
                    AppLocale.tr("内嵌图片尺寸与 TEX 头不一致", "Embedded image dimensions do not match TEX header"));
        }
        int sampleSize = 1;
        long budget = Math.min(24L * 1024 * 1024, Math.max(4L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 4));
        if (large) {
            while (((long) Math.max(1, width / sampleSize) * Math.max(1, height / sampleSize) * 4L) > budget
                    && sampleSize < 64) {
                sampleSize <<= 1;
            }
        }
        options.inJustDecodeBounds = false;
        options.inSampleSize = sampleSize;
        options.inPremultiplied = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeByteArray(source, 0, source.length, options);
        if (bitmap == null) {
            throw new IOException(AppLocale.tr("无法读取 RGBA 场景纹理", "Failed to decode RGBA scene texture"));
        }
        if (bitmap.getWidth() < 1 || bitmap.getHeight() < 1
                || (sampleSize == 1 && (bitmap.getWidth() != width || bitmap.getHeight() != height))) {
            bitmap.recycle(); throw new IOException(
                    AppLocale.tr("场景纹理尺寸与 TEX 头不一致", "Scene texture dimensions do not match TEX header"));
        }
        return bitmap;
    }

    static Texture parseTextureHeader(RandomAccessFile file, long entryOffset, long entrySize,
                                      String label, BooleanSupplier cancelled) throws IOException {
        if (entrySize < 48 || entryOffset < 0 || entryOffset > file.length() - entrySize) {
            throw new IOException(AppLocale.tr("TEX 头部截断：", "Truncated TEX header: ") + label);
        }
        long end = entryOffset + entrySize;
        file.seek(entryOffset);
        requireRemaining(file, end, 42);
        String texv = readStampRaf(file, end, "TEXV");
        String texi = readStampRaf(file, end, "TEXI");
        if (!texv.matches("TEXV000[1-5]") || !texi.equals("TEXI0001")) {
            throw new IOException(AppLocale.tr("不是有效 TEX：", "Not a valid TEX: ") + label);
        }
        Texture t = new Texture();
        t.format = readInt32Raf(file, end);
        t.flags = readInt32Raf(file, end);
        t.width = readInt32Raf(file, end);
        t.height = readInt32Raf(file, end);
        t.mapWidth = readInt32Raf(file, end);
        t.mapHeight = readInt32Raf(file, end);
        if (t.width < 1 || t.height < 1 || t.width > MAX_TEXTURE_DIM || t.height > MAX_TEXTURE_DIM
                || t.mapWidth < 0 || t.mapHeight < 0 || t.mapWidth > MAX_TEXTURE_DIM || t.mapHeight > MAX_TEXTURE_DIM) {
            throw new IOException(AppLocale.tr("TEX 头尺寸无效：", "Invalid TEX header dimensions: ") + label);
        }
        boolean is3d = (t.flags & FLAG_IS_3D) != 0;
        if (is3d) {
            t.depth = readInt32Raf(file, end);
            if (t.depth < 1 || t.depth > 4096) {
                throw new IOException(AppLocale.tr("TEX 3D 深度无效：", "Invalid TEX 3D depth: ") + label);
            }
        }
        t.reserved = readInt32Raf(file, end);
        String texb = readStampRaf(file, end, "TEXB");
        if (!texb.matches("TEXB000[1-4]")) {
            throw new IOException(AppLocale.tr("不支持 TEX 数据版本：", "Unsupported TEX data version: ") + label);
        }
        int texbVersion = texb.charAt(7) - '0';
        int count = readInt32Raf(file, end);
        if (count < 1 || count > 4096) {
            throw new IOException(AppLocale.tr("TEX 槽位无效：", "Invalid TEX slot count: ") + label);
        }
        if (texbVersion >= 3) {
            t.imageType = readInt32Raf(file, end);
        }
        if (texbVersion >= 4) {
            int isVideo = readInt32Raf(file, end);
            t.video = t.imageType == 35 || t.imageType == -1 && isVideo == 1;
        }
        for (int slot = 0; slot < count; slot++) {
            check(cancelled);
            int mipCount = readInt32Raf(file, end);
            if (mipCount < 1 || mipCount > 64) {
                throw new IOException(AppLocale.tr("TEX mip 无效：", "Invalid TEX mip count: ") + label);
            }
            if (slot == 0) {
                t.originalMipCount = mipCount;
            }
            List<Mip> mips = new ArrayList<>(mipCount);
            for (int mipIndex = 0; mipIndex < mipCount; mipIndex++) {
                if (t.video) {
                    if (readInt32Raf(file, end) != 1 || readInt32Raf(file, end) != 2) {
                        throw new IOException(AppLocale.tr("视频纹理头无效", "Invalid video texture header"));
                    }
                    int condLen = 0;
                    while (true) {
                        requireRemaining(file, end, 1);
                        if (file.readUnsignedByte() == 0) {
                            break;
                        }
                        if (++condLen > 64 * 1024) {
                            throw new IOException(AppLocale.tr("视频纹理条件过大", "Video texture condition is too large"));
                        }
                    }
                    if (readInt32Raf(file, end) != 1) {
                        throw new IOException(AppLocale.tr("视频纹理头无效", "Invalid video texture header"));
                    }
                }
                int w = readInt32Raf(file, end);
                int h = readInt32Raf(file, end);
                if (w < 1 || h < 1 || w > MAX_TEXTURE_DIM || h > MAX_TEXTURE_DIM) {
                    throw new IOException(AppLocale.tr("TEX 尺寸无效：", "Invalid TEX dimensions: ") + label);
                }
                if (is3d) {
                    int mipDepth = readInt32Raf(file, end);
                    if (mipDepth < 1 || mipDepth > 4096) {
                        throw new IOException(AppLocale.tr("TEX mip 深度无效：", "Invalid TEX mip depth: ") + label);
                    }
                }
                boolean compressed = texbVersion >= 2 && readInt32Raf(file, end) != 0;
                int rawSize = texbVersion >= 2 ? readInt32Raf(file, end) : 0;
                long lengthUnsigned = Integer.toUnsignedLong(readInt32Raf(file, end));
                long payloadPos = file.getFilePointer();
                if (rawSize < 0 || lengthUnsigned < 1 || lengthUnsigned > end - payloadPos
                        || lengthUnsigned > Integer.MAX_VALUE) {
                    throw new IOException(AppLocale.tr("TEX 数据长度无效：", "Invalid TEX data length: ") + label);
                }
                mips.add(new Mip(w, h, compressed, rawSize, payloadPos - entryOffset, (int) lengthUnsigned));
                file.seek(payloadPos + lengthUnsigned);
            }
            t.slots.add(mips);
        }
        long trailingPos = file.getFilePointer();
        long trailingLen = end - trailingPos;
        if (trailingLen > 0) {
            // Validate sprite flag, size cap, and TEXS magic BEFORE allocating any heap buffer.
            if ((t.flags & (1 << 2)) == 0 || trailingLen < 13 || trailingLen > MAX_SPRITE_BYTES) {
                throw new IOException(AppLocale.tr("TEX 附加数据无效：", "Invalid trailing TEX data: ") + label);
            }
            String spriteStamp = readStampRaf(file, end, "TEXS");
            if (!spriteStamp.matches("TEXS000[123]")) {
                throw new IOException(AppLocale.tr("TEX 附加数据无效：", "Invalid trailing TEX data: ") + label);
            }
            t.spriteOffset = trailingPos - entryOffset;
            t.spriteLength = (int) trailingLen;
        }
        return t;
    }

    private static int readInt32Raf(RandomAccessFile file, long end) throws IOException {
        requireRemaining(file, end, 4);
        return (int) PackageIo.readWord(file);
    }

    private static String readStampRaf(RandomAccessFile file, long end, String prefix) throws IOException {
        requireRemaining(file, end, 9);
        byte[] b = new byte[9];
        file.readFully(b);
        String stamp = new String(b, 0, 8, StandardCharsets.US_ASCII);
        if (!stamp.startsWith(prefix) || b[8] != 0) {
            throw new IOException(AppLocale.tr("TEX 标记无效", "Invalid TEX marker"));
        }
        return stamp;
    }

    static byte[] decodeBc(int format, int width, int height, byte[] data, BooleanSupplier cancelled)
            throws IOException {
        int blockBytes = format == SceneBlockTexture.FORMAT_BC1 ? 8 : 16;
        int blocksX = (width + 3) / 4;
        int blocksY = (height + 3) / 4;
        if ((long) blocksX * blocksY * blockBytes != data.length) {
            throw new IOException(AppLocale.tr("BC 纹理块长度无效", "Invalid BC texture block size"));
        }
        byte[] output = new byte[Math.multiplyExact(Math.multiplyExact(width, height), 4)];
        int offset = 0;
        int[][] palette = new int[4][4];
        int[] alpha = new int[16];
        int[] alphaTable = new int[8];
        for (int by = 0; by < blocksY; by++) {
            check(cancelled);
            for (int bx = 0; bx < blocksX; bx++) {
                int colorOffset;
                if (format == SceneBlockTexture.FORMAT_BC2) {
                    for (int i = 0; i < 16; i++) {
                        int nibble = ((data[offset + i / 2] & 255) >>> ((i & 1) * 4)) & 15;
                        alpha[i] = nibble * 17;
                    }
                    colorOffset = offset + 8;
                } else if (format == SceneBlockTexture.FORMAT_BC3) {
                    decodeBc3Alpha(data, offset, alphaTable, alpha);
                    colorOffset = offset + 8;
                } else {
                    colorOffset = offset;
                }
                int c0 = u16(data, colorOffset);
                int c1 = u16(data, colorOffset + 2);
                colorPalette(c0, c1, format != SceneBlockTexture.FORMAT_BC1, palette);
                long selectors = Integer.toUnsignedLong(i32(data, colorOffset + 4));
                for (int i = 0; i < 16; i++) {
                    int x = bx * 4 + i % 4;
                    int y = by * 4 + i / 4;
                    if (x >= width || y >= height) {
                        continue;
                    }
                    int[] color = palette[(int) ((selectors >>> (i * 2)) & 3)];
                    int pixel = (y * width + x) * 4;
                    output[pixel] = (byte) color[0];
                    output[pixel + 1] = (byte) color[1];
                    output[pixel + 2] = (byte) color[2];
                    output[pixel + 3] = (byte) (format == SceneBlockTexture.FORMAT_BC1 ? color[3] : alpha[i]);
                }
                offset += blockBytes;
            }
        }
        return output;
    }

    private static void decodeBc3Alpha(byte[] data, int offset, int[] table, int[] result) {
        int a0 = data[offset] & 255;
        int a1 = data[offset + 1] & 255;
        table[0] = a0;
        table[1] = a1;
        if (a0 > a1) {
            for (int i = 1; i <= 6; i++) {
                table[i + 1] = ((7 - i) * a0 + i * a1 + 3) / 7;
            }
        } else {
            for (int i = 1; i <= 4; i++) {
                table[i + 1] = ((5 - i) * a0 + i * a1 + 2) / 5;
            }
            table[6] = 0;
            table[7] = 255;
        }
        long bits = 0;
        for (int i = 0; i < 6; i++) {
            bits |= (long) (data[offset + 2 + i] & 255) << (8 * i);
        }
        for (int i = 0; i < 16; i++) {
            result[i] = table[(int) ((bits >>> (3 * i)) & 7)];
        }
    }

    private static void colorPalette(int c0, int c1, boolean forceFour, int[][] p) {
        rgb565(c0, p[0]);
        rgb565(c1, p[1]);
        if (c0 > c1 || forceFour) {
            for (int c = 0; c < 3; c++) {
                p[2][c] = (2 * p[0][c] + p[1][c]) / 3;
                p[3][c] = (p[0][c] + 2 * p[1][c]) / 3;
            }
            p[2][3] = 255;
            p[3][3] = 255;
        } else {
            for (int c = 0; c < 3; c++) {
                p[2][c] = (p[0][c] + p[1][c]) / 2;
                p[3][c] = 0;
            }
            p[2][3] = 255;
            p[3][3] = 0;
        }
    }

    private static void rgb565(int value, int[] out) {
        int red = (value >>> 11) & 31;
        int green = (value >>> 5) & 63;
        int blue = value & 31;
        out[0] = red << 3 | red >>> 2;
        out[1] = green << 2 | green >>> 4;
        out[2] = blue << 3 | blue >>> 2;
        out[3] = 255;
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 255) | ((b[o + 1] & 255) << 8);
    }

    private static int i32(byte[] b, int o) {
        return (b[o] & 255)
                | ((b[o + 1] & 255) << 8)
                | ((b[o + 2] & 255) << 16)
                | (b[o + 3] << 24);
    }

    static byte[] lz4Decode(byte[] source, int offset, int length, int expected) throws IOException {
        if (expected < 1 || expected > MAX_MIP_BYTES || offset < 0 || length < 1
                || offset > source.length || length > source.length - offset) {
            throw new IOException(AppLocale.tr("LZ4 纹理尺寸无效", "Invalid LZ4 texture size"));
        }
        int end = offset + length;
        byte[] out = new byte[expected]; int ip = offset, op = 0;
        while (ip < end) {
            int token = source[ip++] & 255, literals = token >>> 4;
            if (literals == 15) {
                int v;
                do {
                    if (ip >= end) {
                        throw new IOException(AppLocale.tr("LZ4 数据截断", "Truncated LZ4 data"));
                    }
                    v = source[ip++] & 255;
                    if (literals > out.length - op - v) {
                        throw new IOException(AppLocale.tr("LZ4 数据越界", "LZ4 data out of bounds"));
                    }
                    literals += v;
                } while (v == 255);
            }
            if (literals > end - ip || literals > out.length - op) {
                throw new IOException(AppLocale.tr("LZ4 数据越界", "LZ4 data out of bounds"));
            }
            System.arraycopy(source, ip, out, op, literals); ip += literals; op += literals;
            if (ip == end) {
                break;
            }
            if (ip + 2 > end) {
                throw new IOException(AppLocale.tr("LZ4 匹配偏移截断", "Truncated LZ4 match offset"));
            }
            int distance = (source[ip] & 255) | ((source[ip + 1] & 255) << 8); ip += 2;
            if (distance < 1 || distance > op) {
                throw new IOException(AppLocale.tr("LZ4 匹配偏移无效", "Invalid LZ4 match offset"));
            }
            int match = token & 15;
            if (match == 15) {
                int v;
                do {
                    if (ip >= end) {
                        throw new IOException(AppLocale.tr("LZ4 匹配长度截断", "Truncated LZ4 match length"));
                    }
                    v = source[ip++] & 255;
                    if (match > out.length - op - 4 - v) {
                        throw new IOException(AppLocale.tr("LZ4 解码越界", "LZ4 decode out of bounds"));
                    }
                    match += v;
                } while (v == 255);
            }
            if (match > out.length - op - 4) {
                throw new IOException(AppLocale.tr("LZ4 解码越界", "LZ4 decode out of bounds"));
            }
            match += 4;
            for (int copied = 0; copied < match;) {
                int chunk = Math.min(match - copied, distance + copied);
                System.arraycopy(out, op - distance, out, op + copied, chunk);
                copied += chunk;
            }
            op += match;
        }
        if (op != expected) {
            throw new IOException(AppLocale.tr("LZ4 解码长度不匹配", "LZ4 decoded length mismatch"));
        }
        return out;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1);
    }
    private static void write(List<OutputEntry> entries, String version, File output, BooleanSupplier cancelled)
            throws Exception {
        Set<String> names = new HashSet<>(); long offset = 0;
        List<byte[]> encoded = new ArrayList<>(); List<Long> sizes = new ArrayList<>();
        long headerSize = 16;
        for (OutputEntry entry : entries) {
            if (!MobilePackage.safeName(entry.name) || !names.add(entry.name.toLowerCase(Locale.ROOT))) {
                throw new IOException(AppLocale.tr("MPKG 路径冲突", "MPKG path conflict"));
            }
            byte[] name = entry.name.getBytes(StandardCharsets.UTF_8);
            if (name.length > 1024) {
                throw new IOException(AppLocale.tr("MPKG 路径过长", "MPKG path is too long"));
            }
            headerSize += 12L + name.length;
            long size = entry.size;
            if (size > 0xffff_ffffL || offset + size > 0xffff_ffffL) {
                throw new IOException(AppLocale.tr("场景 MPKG 超过 4 GB 限制", "Scene MPKG exceeds the 4 GB limit"));
            }
            encoded.add(name); sizes.add(size); offset += size;
        }
        for (String name : names) {
            int slash = name.indexOf('/');
            while (slash >= 0) {
                if (names.contains(name.substring(0, slash))) {
                    throw new IOException(
                            AppLocale.tr("MPKG 文件与目录路径冲突", "MPKG file and directory path conflict"));
                }
                slash = name.indexOf('/', slash + 1);
            }
        }
        if (entries.size() > 100_000 || headerSize > 16 * 1024 * 1024) {
            throw new IOException(AppLocale.tr("场景 MPKG 目录过大", "Scene MPKG directory is too large"));
        }
        if (headerSize + offset > 0xffff_ffffL) {
            throw new IOException(AppLocale.tr("场景 MPKG 超过 4 GB 限制", "Scene MPKG exceeds the 4 GB limit"));
        }
        try (FileOutputStream file = new FileOutputStream(output)) {
            OutputStream out = new BufferedOutputStream(file, 128 * 1024);
            PackageIo.writeWord(out, 8); out.write(version.getBytes(StandardCharsets.US_ASCII)); PackageIo.writeWord(
                    out, entries.size());
            long current = 0;
            for (int i = 0; i < entries.size(); i++) {
                PackageIo.writeWord(out, encoded.get(i).length); out.write(encoded.get(i));
                PackageIo.writeWord(out, current); PackageIo.writeWord(out, sizes.get(i)); current += sizes.get(i);
            }
            out.flush();
            FileChannel outChannel = file.getChannel();
            FileChannel inChannel = null;
            File opened = null;
            ByteBuffer fallback = ByteBuffer.allocate(128 * 1024);
            try {
                for (OutputEntry entry : entries) {
                    check(cancelled);
                    if (entry.size == 0) {
                        continue;
                    }
                    if (!entry.file.equals(opened)) {
                        if (inChannel != null) {
                            inChannel.close();
                        }
                        inChannel = FileChannel.open(entry.file.toPath(), StandardOpenOption.READ);
                        opened = entry.file;
                    }
                    PackageIo.copyRange(inChannel, entry.offset, entry.size, outChannel, fallback, cancelled,
                            AppLocale.tr("场景转换已暂停", "Scene conversion paused"), null);
                }
            } finally {
                if (inChannel != null) {
                    inChannel.close();
                }
            }
            file.getFD().sync();
        }
    }
    private static String readStamp(ByteBuffer buffer, String prefix) throws IOException {
        if (buffer.remaining() < 9) {
            throw new IOException(AppLocale.tr("TEX 头截断", "Truncated TEX header"));
        }
        byte[] b = new byte[9];
        buffer.get(b);
        String stamp = new String(b, 0, 8, StandardCharsets.US_ASCII);
        if (!stamp.startsWith(prefix) || b[8] != 0) {
            throw new IOException(AppLocale.tr("TEX 标记无效", "Invalid TEX marker"));
        }
        return stamp;
    }

    private static void stamp(OutputStream out, String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.US_ASCII));
        out.write(0);
    }

    static void check(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new IOException(AppLocale.tr("场景转换已暂停", "Scene conversion paused"));
        }
    }
}
