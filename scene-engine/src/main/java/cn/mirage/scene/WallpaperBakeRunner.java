package cn.mirage.scene;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared execution engine for offline wallpaper baking, usable from both the isolated
 * {@code :scene_bake} {@link WallpaperBakeService} and an in-process foreground host service
 * when isolated process creation or FGS promotion is restricted by the OS/OEM.
 */
final class WallpaperBakeRunner {
    interface ProgressObserver {
        void onProgress(String state, int progress, int total, String message);
    }

    private static final String TAG = "MirageScene.Bake";
    private static final String STAGING_PREFIX = ".bake-stage-";
    private static final String LEGACY_STAGING_PREFIX = ".bake-";
    private static final String BACKUP_PREFIX = ".bake-restore-";
    private static final String RESTORE_TARGET_FILE = ".restore-target";
    private static final long MIN_FREE_BYTES = 32L * 1024L * 1024L;
    private static final long WAKELOCK_TIMEOUT_MS = 20L * 60L * 1000L;
    private static final long PROGRESS_STATE_INTERVAL_MS = 350L;
    private static final long STALE_BACKUP_MAX_AGE_MS = 60L * 60L * 1000L;
    private static final int MAX_JOB_ID_LEN = 64;

    private static final Object PUBLISH_LOCK = new Object();
    private static final Object DISK_IO_LOCK = new Object();
    private static final AtomicLong STATE_GENERATION = new AtomicLong(0L);
    private static final AtomicLong LAST_TERMINAL_GEN = new AtomicLong(0L);
    private static final AtomicReference<PendingStateWrite> PENDING_ASYNC_WRITE =
            new AtomicReference<>(null);
    private static final ExecutorService STATE_IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "MirageBakeStateIo");
        t.setDaemon(true);
        return t;
    });

    private static final class PendingStateWrite {
        final Context appContext;
        final WallpaperBakeState state;
        final long generation;

        PendingStateWrite(Context appContext, WallpaperBakeState state, long generation) {
            this.appContext = appContext;
            this.state = state;
            this.generation = generation;
        }
    }

    private WallpaperBakeRunner() {
    }

    public static String sanitizeJobId(String raw) {
        if (raw == null || raw.isEmpty()) {
            return UUID.randomUUID().toString();
        }
        final String cleaned = raw.replaceAll("[^a-zA-Z0-9_-]", "_");
        if (cleaned.isEmpty()) {
            return UUID.randomUUID().toString();
        }
        return cleaned.length() > MAX_JOB_ID_LEN ? cleaned.substring(0, MAX_JOB_ID_LEN) : cleaned;
    }

    @SuppressLint("UsableSpace")
    @SuppressWarnings("try") // WorkerLock is acquired strictly for the try-block lifetime.
    public static WallpaperBakeState run(
            Context context,
            String jobId,
            WallpaperBakeConfig config,
            AtomicBoolean cancelled,
            AtomicBoolean timedOut,
            ProgressObserver observer) {
        final AtomicBoolean cancelFlag = cancelled != null ? cancelled : new AtomicBoolean(false);
        final AtomicBoolean timeoutFlag = timedOut != null ? timedOut : new AtomicBoolean(false);
        final String cleanJobId = sanitizeJobId(jobId);

        try (WallpaperBakeState.WorkerLock workerLock =
                     WallpaperBakeState.acquireWorkerLock(context)) {
            if (!workerLock.isAcquired()) {
                if (cancelFlag.get()) {
                    return publishCancelled(context, cleanJobId, config, cancelFlag, timeoutFlag);
                }
                final String lockError = SceneLocale.tr(
                        "无法获取烘焙任务锁，请稍后重试",
                        "Failed to acquire bake worker lock; please retry");
                return publishStateInternal(
                        context,
                        cleanJobId,
                        WallpaperBakeState.STATE_FAILED,
                        config,
                        "",
                        lockError,
                        0,
                        0,
                        false,
                        cancelFlag,
                        timeoutFlag);
            }
            PowerManager.WakeLock wakeLock = null;
            File stageDir = null;
            try {
                if (cancelFlag.get()) {
                    return publishCancelled(context, cleanJobId, config, cancelFlag, timeoutFlag);
                }

                publishStateInternal(
                        context,
                        cleanJobId,
                        WallpaperBakeState.STATE_PREPARING,
                        config,
                        "",
                        SceneLocale.tr("正在初始化烘焙环境…", "Initializing bake environment…"),
                        0,
                        0,
                        false,
                        cancelFlag,
                        timeoutFlag);
                if (observer != null) {
                    observer.onProgress(
                            WallpaperBakeState.STATE_PREPARING,
                            0,
                            0,
                            SceneLocale.tr("正在初始化烘焙环境…", "Initializing bake environment…"));
                }

                final PowerManager pm = context.getSystemService(PowerManager.class);
                if (pm != null) {
                    try {
                        wakeLock = pm.newWakeLock(
                                PowerManager.PARTIAL_WAKE_LOCK, "Mirage:WallpaperBake");
                        wakeLock.setReferenceCounted(false);
                        wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
                    } catch (RuntimeException ignored) {
                        wakeLock = null;
                    }
                }

                final File workshopRoot = new File(context.getFilesDir(), "workshop");
                final boolean customOut = config.hasCustomOutputDir();
                final File stageParent;
                final File targetOutDir;
                final File localRoot;
                final File sourceDir;
                if (customOut) {
                    final File workshopCanonical = workshopRoot.getCanonicalFile();
                    targetOutDir = new File(config.getOutputDir()).getCanonicalFile();
                    final String prefix = workshopCanonical.getPath() + File.separator;
                    if (!targetOutDir.getPath().startsWith(prefix)) {
                        throw new IOException(SceneLocale.tr("非法的烘焙输出路径", "Invalid bake output path"));
                    }
                    final File parent = targetOutDir.getParentFile();
                    // Reject targeting top-level workshop containers directly (content, local, packages).
                    if (parent == null || parent.equals(workshopCanonical)) {
                        throw new IOException(SceneLocale.tr("非法的烘焙输出路径", "Invalid bake output path"));
                    }
                    if (!parent.exists() && !parent.mkdirs()) {
                        throw new IOException(SceneLocale.tr("无法创建烘焙输出目录", "Failed to create bake output directory"));
                    }
                    stageParent = parent;
                    localRoot = null;
                    cleanupAbandonedStaging(stageParent);
                    if (stageParent.getUsableSpace() < MIN_FREE_BYTES) {
                        throw new IOException(SceneLocale.tr(
                                "可用存储空间不足（至少需要 32 MB 可用空间）",
                                "Insufficient storage space (at least 32 MB required)"));
                    }
                    stageDir = new File(stageParent, STAGING_PREFIX + cleanJobId);
                    sourceDir = stageDir;
                } else {
                    localRoot = new File(workshopRoot, "local");
                    if (!localRoot.exists() && !localRoot.mkdirs()) {
                        throw new IOException(
                                SceneLocale.tr("无法创建本地壁纸目录", "Failed to create local wallpaper directory"));
                    }
                    stageParent = localRoot;
                    targetOutDir = null;
                    cleanupAbandonedStaging(localRoot);
                    if (localRoot.getUsableSpace() < MIN_FREE_BYTES) {
                        throw new IOException(SceneLocale.tr(
                                "可用存储空间不足（至少需要 32 MB 可用空间）",
                                "Insufficient storage space (at least 32 MB required)"));
                    }
                    stageDir = new File(localRoot, STAGING_PREFIX + cleanJobId);
                    sourceDir = new File(stageDir, "source");
                }
                if (!sourceDir.mkdirs()) {
                    throw new IOException(SceneLocale.tr("无法创建烘焙临时目录", "Failed to create temporary bake directory"));
                }
                final File videoOut = new File(sourceDir, "video.mp4");
                final File previewOut = new File(sourceDir, "preview.jpg");

                final long[] lastProgressEmitMs = {0L};
                final long[] lastStateDiskEmitMs = {0L};
                final SceneWallpaperBaker.ProgressCallback callback =
                        (state, prog, total, msg) -> {
                            if (cancelFlag.get() || timeoutFlag.get()) {
                                return;
                            }
                            final long now = SystemClock.elapsedRealtime();
                            final boolean force = prog >= total
                                    || WallpaperBakeState.STATE_FINALIZING.equals(state);
                            if (!force && now - lastProgressEmitMs[0] < 250L) {
                                return;
                            }
                            lastProgressEmitMs[0] = now;
                            if (observer != null) {
                                observer.onProgress(state, prog, total, msg);
                            }
                            // Coalesce intermediate fsync state-file writes asynchronously off the bake loop.
                            if (force || now - lastStateDiskEmitMs[0] >= PROGRESS_STATE_INTERVAL_MS) {
                                lastStateDiskEmitMs[0] = now;
                                publishStateInternal(
                                        context,
                                        cleanJobId,
                                        state,
                                        config,
                                        "",
                                        msg,
                                        prog,
                                        total,
                                        false,
                                        true,
                                        cancelFlag,
                                        timeoutFlag);
                            }
                        };

                final boolean completed;
                if (SceneConfig.TYPE_WEB.equals(config.getWallpaperType())) {
                    completed = WebWallpaperBaker.bake(
                            context, config, videoOut, previewOut, cancelFlag, callback);
                } else if (SceneConfig.TYPE_VIDEO.equals(config.getWallpaperType())) {
                    completed = VideoWallpaperBaker.bake(
                            context, config, videoOut, previewOut, cancelFlag, callback);
                } else {
                    completed = SceneWallpaperBaker.bake(
                            context, config, videoOut, previewOut, cancelFlag, callback);
                }

                if (!completed || cancelFlag.get()) {
                    if (timeoutFlag.get()) {
                        return timeoutState(cleanJobId, config);
                    }
                    return publishCancelled(context, cleanJobId, config, cancelFlag, timeoutFlag);
                }

                if (!videoOut.isFile() || videoOut.length() <= 0L) {
                    throw new IOException(SceneLocale.tr("烘焙输出视频为空", "Baked output video file is empty"));
                }
                ensurePreviewFile(videoOut, previewOut, config.getSourceDir());

                final JSONObject projectJson = new JSONObject()
                        .put("title", config.getTitle())
                        .put("description", config.getDescription())
                        .put("contentrating", config.getRating())
                        .put("type", "video")
                        .put("file", "video.mp4")
                        .put("preview", "preview.jpg")
                        .put("mirage_baked", true)
                        .put("mirage_bake_source_id", config.getSourceId())
                        .put("mirage_bake_source_type", config.getWallpaperType());
                SceneIo.writeUtf8Sync(
                        new File(sourceDir, "project.json"),
                        projectJson.toString());

                final String localId;
                final File finalDir;
                File backupDir = null;
                if (customOut) {
                    localId = "";
                    finalDir = targetOutDir;
                    if (finalDir.exists()) {
                        backupDir = new File(
                                finalDir.getParentFile(),
                                BACKUP_PREFIX + cleanJobId);
                        deleteRecursive(backupDir);
                        if (!finalDir.renameTo(backupDir)) {
                            throw new IOException(SceneLocale.tr(
                                    "无法备份原有烘焙目录，已保留原内容",
                                    "Failed to back up existing baked directory; original content kept"));
                        }
                        writeRestoreTargetMarker(backupDir, finalDir);
                    }
                } else {
                    localId = WallpaperBakeConfig.newBakedLocalId();
                    finalDir = new File(localRoot, localId);
                }
                if (!stageDir.renameTo(finalDir)) {
                    if (backupDir != null && backupDir.exists() && !finalDir.exists()) {
                        if (backupDir.renameTo(finalDir)) {
                            deleteRestoreTargetMarker(finalDir);
                        }
                    }
                    throw new IOException(customOut
                            ? SceneLocale.tr("无法保存烘焙输出目录", "Failed to save bake output directory")
                            : SceneLocale.tr("无法保存已烘焙壁纸到本机库", "Failed to save baked wallpaper to local library"));
                }
                if (backupDir != null && backupDir.exists()) {
                    deleteRecursive(backupDir);
                }
                stageDir = null;

                final WallpaperBakeState succeeded = publishStateInternal(
                        context,
                        cleanJobId,
                        WallpaperBakeState.STATE_SUCCEEDED,
                        config,
                        localId,
                        SceneLocale.trf("烘焙完成：%s", "Bake complete: %s", config.getTitle()),
                        100,
                        100,
                        false,
                        cancelFlag,
                        timeoutFlag);
                return succeeded != null
                        ? succeeded
                        : timeoutState(cleanJobId, config);
            } catch (Exception | OutOfMemoryError e) {
                Log.e(TAG, "Wallpaper bake failed", e);
                if (timeoutFlag.get()) {
                    return timeoutState(cleanJobId, config);
                }
                final String reason;
                if (cancelFlag.get()) {
                    reason = SceneLocale.tr("已取消壁纸烘焙", "Wallpaper bake cancelled");
                } else if (e instanceof OutOfMemoryError) {
                    reason = SceneLocale.tr(
                            "设备内存不足，请降低烘焙分辨率或帧率后重试",
                            "Out of memory; lower the bake resolution or FPS and retry");
                } else if (e.getMessage() != null && !e.getMessage().isEmpty()) {
                    reason = e.getMessage();
                } else {
                    reason = SceneLocale.tr("烘焙失败", "Bake failed");
                }
                final String terminalState = cancelFlag.get()
                        ? WallpaperBakeState.STATE_CANCELLED
                        : WallpaperBakeState.STATE_FAILED;
                final WallpaperBakeState failed = publishStateInternal(
                        context,
                        cleanJobId,
                        terminalState,
                        config,
                        "",
                        reason,
                        0,
                        0,
                        false,
                        cancelFlag,
                        timeoutFlag);
                return failed != null ? failed : new WallpaperBakeState(
                        cleanJobId,
                        terminalState,
                        config.getWallpaperType(),
                        config.getSourceId(),
                        config.getTitle(),
                        "",
                        reason,
                        0,
                        0,
                        System.currentTimeMillis(),
                        config.hasCustomOutputDir(),
                        0);
            } finally {
                if (stageDir != null) {
                    deleteRecursive(stageDir);
                }
                if (wakeLock != null && wakeLock.isHeld()) {
                    try {
                        wakeLock.release();
                    } catch (RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
            }
        }
    }

    static void publishTimeoutFailure(
            Context context,
            String jobId,
            WallpaperBakeConfig config,
            String message) {
        if (context == null || config == null || jobId == null || jobId.isEmpty()) {
            return;
        }
        publishStateInternal(
                context,
                jobId,
                WallpaperBakeState.STATE_FAILED,
                config,
                "",
                message,
                0,
                0,
                true,
                null,
                null);
    }

    static WallpaperBakeState publishFailureState(
            Context context,
            String jobId,
            WallpaperBakeConfig config,
            String message) {
        if (context == null || config == null) {
            return new WallpaperBakeState();
        }
        final String cleanJobId = sanitizeJobId(jobId);
        final WallpaperBakeState saved = publishStateInternal(
                context,
                cleanJobId,
                WallpaperBakeState.STATE_FAILED,
                config,
                "",
                message,
                0,
                0,
                false,
                null,
                null);
        return saved != null ? saved : new WallpaperBakeState(
                cleanJobId,
                WallpaperBakeState.STATE_FAILED,
                config.getWallpaperType(),
                config.getSourceId(),
                config.getTitle(),
                "",
                message,
                0,
                0,
                System.currentTimeMillis(),
                config.hasCustomOutputDir(),
                0);
    }

    private static WallpaperBakeState publishCancelled(
            Context context,
            String jobId,
            WallpaperBakeConfig config,
            AtomicBoolean cancelled,
            AtomicBoolean timedOut) {
        final WallpaperBakeState saved = publishStateInternal(
                context,
                jobId,
                WallpaperBakeState.STATE_CANCELLED,
                config,
                "",
                SceneLocale.tr("已取消壁纸烘焙", "Wallpaper bake cancelled"),
                0,
                0,
                false,
                cancelled,
                timedOut);
        return saved != null ? saved : new WallpaperBakeState(
                jobId,
                WallpaperBakeState.STATE_CANCELLED,
                config.getWallpaperType(),
                config.getSourceId(),
                config.getTitle(),
                "",
                SceneLocale.tr("已取消壁纸烘焙", "Wallpaper bake cancelled"),
                0,
                0,
                System.currentTimeMillis(),
                config.hasCustomOutputDir(),
                0);
    }

    private static WallpaperBakeState timeoutState(String jobId, WallpaperBakeConfig config) {
        return new WallpaperBakeState(
                jobId,
                WallpaperBakeState.STATE_FAILED,
                config.getWallpaperType(),
                config.getSourceId(),
                config.getTitle(),
                "",
                SceneLocale.tr(
                        "后台烘焙超时，已被系统终止，请重试",
                        "Background bake timed out and was stopped by the system; please retry"),
                0,
                0,
                System.currentTimeMillis(),
                config.hasCustomOutputDir(),
                0);
    }

    private static WallpaperBakeState publishStateInternal(
            Context context,
            String jobId,
            String state,
            WallpaperBakeConfig config,
            String outputLocalId,
            String message,
            int progress,
            int total,
            boolean fromTimeout,
            AtomicBoolean cancelled,
            AtomicBoolean timedOut) {
        return publishStateInternal(
                context,
                jobId,
                state,
                config,
                outputLocalId,
                message,
                progress,
                total,
                fromTimeout,
                false,
                cancelled,
                timedOut);
    }

    private static WallpaperBakeState publishStateInternal(
            Context context,
            String jobId,
            String state,
            WallpaperBakeConfig config,
            String outputLocalId,
            String message,
            int progress,
            int total,
            boolean fromTimeout,
            boolean asyncDisk,
            AtomicBoolean cancelled,
            AtomicBoolean timedOut) {
        final boolean terminal = WallpaperBakeState.STATE_SUCCEEDED.equals(state)
                || WallpaperBakeState.STATE_CANCELLED.equals(state)
                || WallpaperBakeState.STATE_FAILED.equals(state);
        if (asyncDisk && !terminal) {
            final WallpaperBakeState snapshot;
            synchronized (PUBLISH_LOCK) {
                if (!fromTimeout && timedOut != null && timedOut.get()) {
                    return null;
                }
                if (!fromTimeout && cancelled != null && cancelled.get()) {
                    return null;
                }
                snapshot = new WallpaperBakeState(
                        jobId,
                        state,
                        config.getWallpaperType(),
                        config.getSourceId(),
                        config.getTitle(),
                        outputLocalId,
                        message,
                        progress,
                        total,
                        System.currentTimeMillis(),
                        config.hasCustomOutputDir(),
                        Process.myPid());
                final long gen = STATE_GENERATION.incrementAndGet();
                final Context appCtx = context.getApplicationContext();
                PENDING_ASYNC_WRITE.set(new PendingStateWrite(
                        appCtx != null ? appCtx : context, snapshot, gen));
            }
            STATE_IO_EXECUTOR.execute(WallpaperBakeRunner::drainPendingAsyncStateWrite);
            return snapshot;
        }
        synchronized (DISK_IO_LOCK) {
            final WallpaperBakeState snapshot;
            synchronized (PUBLISH_LOCK) {
                if (!fromTimeout && timedOut != null && timedOut.get()) {
                    return null;
                }
                if (!fromTimeout && !terminal && cancelled != null && cancelled.get()) {
                    return null;
                }
                snapshot = new WallpaperBakeState(
                        jobId,
                        state,
                        config.getWallpaperType(),
                        config.getSourceId(),
                        config.getTitle(),
                        outputLocalId,
                        message,
                        progress,
                        total,
                        System.currentTimeMillis(),
                        config.hasCustomOutputDir(),
                        terminal ? 0 : Process.myPid());
                final long gen = STATE_GENERATION.incrementAndGet();
                if (terminal) {
                    LAST_TERMINAL_GEN.set(gen);
                }
                PENDING_ASYNC_WRITE.set(null);
            }
            snapshot.save(context);
            return snapshot;
        }
    }

    private static void drainPendingAsyncStateWrite() {
        synchronized (DISK_IO_LOCK) {
            final PendingStateWrite pending = PENDING_ASYNC_WRITE.getAndSet(null);
            if (pending == null || pending.generation <= LAST_TERMINAL_GEN.get()) {
                return;
            }
            pending.state.save(pending.appContext);
        }
    }

    private static void ensurePreviewFile(File videoOut, File previewOut, String sourceDirPath) {
        if (previewOut.isFile() && previewOut.length() > 0L) {
            return;
        }
        final MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(videoOut.getAbsolutePath());
            final Bitmap frame = retriever.getFrameAtTime(
                    0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame != null) {
                try (FileOutputStream fos = new FileOutputStream(previewOut)) {
                    frame.compress(Bitmap.CompressFormat.JPEG, 90, fos);
                } finally {
                    frame.recycle();
                }
                if (previewOut.isFile() && previewOut.length() > 0L) {
                    return;
                }
            }
        } catch (RuntimeException | IOException ignored) {
            // Ignored: best-effort cleanup.
        } finally {
            try {
                retriever.release();
            } catch (IOException | RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }

        if (sourceDirPath != null && !sourceDirPath.isEmpty()) {
            final File srcDir = new File(sourceDirPath);
            for (String candidate : new String[]{"preview.jpg", "preview.png", "preview.webp"}) {
                final File src = new File(srcDir, candidate);
                if (src.isFile() && src.length() > 0L) {
                    if (candidate.endsWith(".jpg")) {
                        if (copyFile(src, previewOut)) {
                            return;
                        }
                        continue;
                    }
                    final Bitmap decoded = decodeSampledBitmap(src, 1080);
                    if (decoded != null) {
                        boolean wroteOk = false;
                        try (FileOutputStream fos = new FileOutputStream(previewOut)) {
                            wroteOk = decoded.compress(Bitmap.CompressFormat.JPEG, 90, fos);
                        } catch (IOException ignored) {
                            wroteOk = false;
                        } finally {
                            decoded.recycle();
                        }
                        if (wroteOk && previewOut.isFile() && previewOut.length() > 0L) {
                            return;
                        }
                        //noinspection ResultOfMethodCallIgnored
                        previewOut.delete();
                    }
                }
            }
        }
    }

    private static Bitmap decodeSampledBitmap(File file, int maxEdge) {
        final BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        int sample = 1;
        final int longest = Math.max(bounds.outWidth, bounds.outHeight);
        while (longest / sample > maxEdge * 2) {
            sample *= 2;
        }
        final BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
    }

    private static boolean copyFile(File src, File dst) {
        final byte[] buf = new byte[16384];
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
            return dst.isFile() && dst.length() > 0L;
        } catch (IOException ignored) {
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            return false;
        }
    }

    static void cleanupAbandonedStaging(File localRoot) {
        cleanupAbandonedStaging(localRoot, System.currentTimeMillis());
    }

    static void cleanupAbandonedStaging(File localRoot, long nowMs) {
        final File[] children = localRoot.listFiles();
        if (children == null) {
            return;
        }
        final File canonicalParent;
        try {
            canonicalParent = localRoot.getCanonicalFile();
        } catch (IOException ignored) {
            return;
        }
        for (File child : children) {
            final String name = child.getName();
            if (name.startsWith(BACKUP_PREFIX)) {
                if (tryRestoreBackupDir(canonicalParent, child)) {
                    continue;
                }
                final long lastMod = child.lastModified();
                if (lastMod > 0L && nowMs - lastMod > STALE_BACKUP_MAX_AGE_MS) {
                    deleteRecursive(child);
                }
                continue;
            }
            if (name.startsWith(STAGING_PREFIX) || name.startsWith(LEGACY_STAGING_PREFIX)) {
                deleteRecursive(child);
            }
        }
    }

    private static void writeRestoreTargetMarker(File backupDir, File targetDir) {
        if (backupDir == null || targetDir == null) {
            return;
        }
        SceneIo.writeAtomicUtf8(
                new File(backupDir, RESTORE_TARGET_FILE),
                targetDir.getAbsolutePath(),
                TAG,
                "writeRestoreTarget");
    }

    private static void deleteRestoreTargetMarker(File restoredDir) {
        if (restoredDir == null) {
            return;
        }
        final File marker = new File(restoredDir, RESTORE_TARGET_FILE);
        if (marker.exists()) {
            //noinspection ResultOfMethodCallIgnored
            marker.delete();
        }
    }

    private static boolean tryRestoreBackupDir(File canonicalParent, File backupDir) {
        if (backupDir == null || !backupDir.isDirectory() || Files.isSymbolicLink(backupDir.toPath())) {
            return false;
        }
        final File marker = new File(backupDir, RESTORE_TARGET_FILE);
        if (!marker.isFile() || Files.isSymbolicLink(marker.toPath())) {
            return false;
        }
        try {
            final String targetPath = SceneIo.readUtf8(marker, 4096).trim();
            if (targetPath.isEmpty()) {
                return false;
            }
            final File target = new File(targetPath).getCanonicalFile();
            final File targetParent = target.getParentFile();
            if (targetParent == null || !targetParent.equals(canonicalParent)) {
                return false;
            }
            if (target.exists() || Files.isSymbolicLink(target.toPath())) {
                return false;
            }
            if (backupDir.renameTo(target)) {
                deleteRestoreTargetMarker(target);
                return true;
            }
        } catch (IOException | SecurityException ignored) {
            // Ignored: best-effort cleanup.
        }
        return false;
    }

    private static void deleteRecursive(File target) {
        SceneIo.deleteRecursively(target);
    }
}
