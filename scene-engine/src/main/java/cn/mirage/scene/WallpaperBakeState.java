package cn.mirage.scene;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Cross-process status snapshot for offline wallpaper baking ({@code :scene_bake} -> {@code :app}).
 */
public final class WallpaperBakeState {
    private static final String TAG = "MirageScene";
    private static final Object STATE_IO_LOCK = new Object();
    private static final String STATUS_REL_PATH = "scene-wallpaper/bake-status.json";
    private static final String WORKER_LOCK_REL_PATH = "scene-wallpaper/bake-worker.lock";
    private static final long WORKER_START_GRACE_MS = 5_000L;
    private static final AtomicBoolean IN_PROCESS_WORKER_ACTIVE = new AtomicBoolean(false);
    private static final ReentrantLock IN_PROCESS_WORKER_LOCK = new ReentrantLock();
    public static final String ACTION_BAKE_STATE_CHANGED =
            "cn.mirage.scene.ACTION_BAKE_STATE_CHANGED";
    /** Maximum silence window before an in-progress bake state without a live worker is treated as stale. */
    static final long STALE_TIMEOUT_MS = 120_000L;

    public static final String STATE_IDLE = "IDLE";
    public static final String STATE_PREPARING = "PREPARING";
    public static final String STATE_WARMUP = "WARMUP";
    public static final String STATE_BAKING = "BAKING";
    public static final String STATE_FINALIZING = "FINALIZING";
    public static final String STATE_SUCCEEDED = "SUCCEEDED";
    public static final String STATE_CANCELLED = "CANCELLED";
    public static final String STATE_FAILED = "FAILED";

    private final String jobId;
    private final String state;
    private final String wallpaperType;
    private final String sourceId;
    private final String title;
    private final String outputLocalId;
    private final String message;
    private final int progress;
    private final int total;
    private final long updatedAt;
    private final boolean mpkgBake;
    private final int workerPid;

    public WallpaperBakeState() {
        this("", STATE_IDLE, SceneConfig.TYPE_SCENE, "", "", "", "", 0, 0, 0L, false, 0);
    }

    public WallpaperBakeState(
            String jobId,
            String state,
            String wallpaperType,
            String sourceId,
            String title,
            String outputLocalId,
            String message,
            int progress,
            int total,
            long updatedAt) {
        this(
                jobId,
                state,
                wallpaperType,
                sourceId,
                title,
                outputLocalId,
                message,
                progress,
                total,
                updatedAt,
                false,
                0);
    }

    public WallpaperBakeState(
            String jobId,
            String state,
            String wallpaperType,
            String sourceId,
            String title,
            String outputLocalId,
            String message,
            int progress,
            int total,
            long updatedAt,
            boolean mpkgBake) {
        this(
                jobId,
                state,
                wallpaperType,
                sourceId,
                title,
                outputLocalId,
                message,
                progress,
                total,
                updatedAt,
                mpkgBake,
                0);
    }

    public WallpaperBakeState(
            String jobId,
            String state,
            String wallpaperType,
            String sourceId,
            String title,
            String outputLocalId,
            String message,
            int progress,
            int total,
            long updatedAt,
            boolean mpkgBake,
            int workerPid) {
        this.jobId = jobId != null ? jobId : "";
        this.state = state != null && !state.isEmpty() ? state : STATE_IDLE;
        this.wallpaperType = SceneConfig.normalizeType(wallpaperType);
        this.sourceId = sourceId != null ? sourceId : "";
        this.title = title != null ? title : "";
        this.outputLocalId = outputLocalId != null ? outputLocalId : "";
        this.message = message != null ? message : "";
        this.total = Math.max(0, total);
        this.progress = Math.max(0, this.total > 0 ? Math.min(this.total, progress) : progress);
        this.updatedAt = Math.max(0L, updatedAt);
        this.mpkgBake = mpkgBake;
        this.workerPid = Math.max(0, workerPid);
    }

    @NonNull
    public String getJobId() {
        return jobId;
    }

    @NonNull
    public String getState() {
        return state;
    }

    @NonNull
    public String getWallpaperType() {
        return wallpaperType;
    }

    @NonNull
    public String getSourceId() {
        return sourceId;
    }

    @NonNull
    public String getTitle() {
        return title;
    }

    @NonNull
    public String getOutputLocalId() {
        return outputLocalId;
    }

    @NonNull
    public String getMessage() {
        return message;
    }

    public int getProgress() {
        return progress;
    }

    public int getTotal() {
        return total;
    }

    public long getUpdatedAt() {
        return updatedAt;
    }

    public boolean isMpkgBake() {
        return mpkgBake;
    }

    public int getWorkerPid() {
        return workerPid;
    }

    public boolean isRunning() {
        return STATE_PREPARING.equals(state)
                || STATE_WARMUP.equals(state)
                || STATE_BAKING.equals(state)
                || STATE_FINALIZING.equals(state);
    }

    public boolean isStale(long nowMs) {
        if (!isRunning()) {
            return false;
        }
        if (updatedAt <= 0L) {
            return true;
        }
        return (nowMs - updatedAt) > STALE_TIMEOUT_MS;
    }

    public boolean isTerminal() {
        return STATE_SUCCEEDED.equals(state)
                || STATE_CANCELLED.equals(state)
                || STATE_FAILED.equals(state);
    }

    @NonNull
    public WallpaperBakeState asInterruptedFailure(@Nullable String reason) {
        return new WallpaperBakeState(
                jobId,
                STATE_FAILED,
                wallpaperType,
                sourceId,
                title,
                "",
                reason != null && !reason.isEmpty()
                        ? reason
                        : SceneLocale.tr(
                                "上次烘焙进程异常中断，已自动重置",
                                "Previous bake process was interrupted and reset automatically"),
                0,
                0,
                System.currentTimeMillis(),
                mpkgBake,
                0);
    }

    private static final String KEY_JOB_ID = "jobId";
    private static final String KEY_STATE = "state";
    private static final String KEY_TYPE = "type";
    private static final String KEY_SOURCE_ID = "sourceId";
    private static final String KEY_TITLE = "title";
    private static final String KEY_OUTPUT_LOCAL_ID = "outputLocalId";
    private static final String KEY_MESSAGE = "message";
    private static final String KEY_PROGRESS = "progress";
    private static final String KEY_TOTAL = "total";
    private static final String KEY_UPDATED_AT = "updatedAt";
    private static final String KEY_MPKG_BAKE = "mpkgBake";
    private static final String KEY_WORKER_PID = "workerPid";

    public JSONObject toJson() {
        final JSONObject obj = new JSONObject();
        try {
            obj.put(KEY_JOB_ID, jobId);
            obj.put(KEY_STATE, state);
            obj.put(KEY_TYPE, wallpaperType);
            obj.put(KEY_SOURCE_ID, sourceId);
            obj.put(KEY_TITLE, title);
            obj.put(KEY_OUTPUT_LOCAL_ID, outputLocalId);
            obj.put(KEY_MESSAGE, message);
            obj.put(KEY_PROGRESS, progress);
            obj.put(KEY_TOTAL, total);
            obj.put(KEY_UPDATED_AT, updatedAt);
            obj.put(KEY_MPKG_BAKE, mpkgBake);
            obj.put(KEY_WORKER_PID, workerPid);
        } catch (JSONException ignored) {
            // Ignored: malformed JSON field falls back to default.
        }
        return obj;
    }

    public static WallpaperBakeState fromJson(JSONObject json) {
        if (json == null) {
            return new WallpaperBakeState();
        }
        return new WallpaperBakeState(
                SceneIo.optNonNullString(json, KEY_JOB_ID, ""),
                SceneIo.optNonNullString(json, KEY_STATE, STATE_IDLE),
                SceneIo.optNonNullString(json, KEY_TYPE, SceneConfig.TYPE_SCENE),
                SceneIo.optNonNullString(json, KEY_SOURCE_ID, ""),
                SceneIo.optNonNullString(json, KEY_TITLE, ""),
                SceneIo.optNonNullString(json, KEY_OUTPUT_LOCAL_ID, ""),
                SceneIo.optNonNullString(json, KEY_MESSAGE, ""),
                json.optInt(KEY_PROGRESS, 0),
                json.optInt(KEY_TOTAL, 0),
                json.optLong(KEY_UPDATED_AT, 0L),
                json.optBoolean(KEY_MPKG_BAKE, false),
                json.optInt(KEY_WORKER_PID, 0));
    }

    public static File statusFile(Context context) {
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        return new File(target.getFilesDir(), STATUS_REL_PATH);
    }

    public static File workerLockFile(Context context) {
        if (context == null) {
            return null;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        return new File(target.getFilesDir(), WORKER_LOCK_REL_PATH);
    }

    /**
     * Kernel-backed file lock held for the lifetime of an active bake worker so sibling processes
     * can reliably detect live workers even when {@link ActivityManager#getRunningAppProcesses()}
     * omits isolated services on Android 14+/OEM builds.
     */
    public static final class WorkerLock implements AutoCloseable {
        private final RandomAccessFile raf;
        private final FileChannel channel;
        private final FileLock lock;
        private final boolean markedInProcess;
        private final boolean holdsInProcessLock;
        private final boolean acquired;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private WorkerLock(
                RandomAccessFile raf,
                FileChannel channel,
                FileLock lock,
                boolean markedInProcess,
                boolean holdsInProcessLock,
                boolean acquired) {
            this.raf = raf;
            this.channel = channel;
            this.lock = lock;
            this.markedInProcess = markedInProcess;
            this.holdsInProcessLock = holdsInProcessLock;
            this.acquired = acquired;
        }

        public boolean isAcquired() {
            return acquired;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (markedInProcess) {
                IN_PROCESS_WORKER_ACTIVE.set(false);
            }
            if (lock != null) {
                try {
                    lock.release();
                } catch (IOException | RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException | RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException | RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (holdsInProcessLock && IN_PROCESS_WORKER_LOCK.isHeldByCurrentThread()) {
                IN_PROCESS_WORKER_LOCK.unlock();
            }
        }
    }

    public static WorkerLock acquireWorkerLock(Context context) {
        return acquireWorkerLock(workerLockFile(context));
    }

    static WorkerLock acquireWorkerLock(File lockFile) {
        try {
            IN_PROCESS_WORKER_LOCK.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new WorkerLock(null, null, null, false, false, false);
        }
        if (lockFile == null) {
            IN_PROCESS_WORKER_ACTIVE.set(true);
            return new WorkerLock(null, null, null, true, true, true);
        }
        final File abs = lockFile.getAbsoluteFile();
        final File parent = abs.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        RandomAccessFile raf = null;
        FileChannel channel = null;
        try {
            raf = new RandomAccessFile(abs, "rw");
            channel = raf.getChannel();
            FileLock lock = null;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    lock = channel.tryLock();
                } catch (OverlappingFileLockException ignored) {
                    lock = null;
                }
                if (lock != null) {
                    break;
                }
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (lock != null) {
                IN_PROCESS_WORKER_ACTIVE.set(true);
                return new WorkerLock(raf, channel, lock, true, true, true);
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Failed to acquire bake worker lock: " + e.getMessage());
        }
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException | RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        if (raf != null) {
            try {
                raf.close();
            } catch (IOException | RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        return new WorkerLock(null, null, null, false, true, false);
    }

    public static boolean isWorkerLockHeld(Context context) {
        return isWorkerLockHeld(workerLockFile(context));
    }

    static boolean isWorkerLockHeld(File lockFile) {
        if (IN_PROCESS_WORKER_ACTIVE.get() || IN_PROCESS_WORKER_LOCK.isLocked()) {
            return true;
        }
        if (lockFile == null || !lockFile.isFile()) {
            return false;
        }
        try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
             FileChannel channel = raf.getChannel()) {
            FileLock probe = null;
            try {
                probe = channel.tryLock();
                if (probe == null) {
                    return true;
                }
                return false;
            } catch (OverlappingFileLockException e) {
                return true;
            } finally {
                if (probe != null) {
                    try {
                        probe.release();
                    } catch (IOException | RuntimeException ignored) {
                        // Ignored: best-effort cleanup.
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    public static WallpaperBakeState load(Context context) {
        if (context == null) {
            return new WallpaperBakeState();
        }
        final File file = statusFile(context);
        final WallpaperBakeState loaded = load(file);
        if (loaded.isRunning() && isWorkerDefinitelyDead(context, loaded)) {
            final WallpaperBakeState recovered = recoverStaleIfUnchanged(
                    file,
                    loaded,
                    current -> isWorkerDefinitelyDead(context, current));
            if (recovered != null && STATE_FAILED.equals(recovered.state)
                    && loaded.jobId.equals(recovered.jobId)
                    && !STATE_FAILED.equals(loaded.state)) {
                Log.w(TAG, "Recovered stale bake state for dead :scene_bake worker pid="
                        + loaded.workerPid + " jobId=" + loaded.jobId);
                final Context appCtx = context.getApplicationContext();
                final Context target = appCtx != null ? appCtx : context;
                final Intent intent = new Intent(ACTION_BAKE_STATE_CHANGED);
                intent.setPackage(target.getPackageName());
                target.sendBroadcast(intent);
            }
            return recovered != null ? recovered : loaded;
        }
        return loaded;
    }

    static WallpaperBakeState recoverStaleIfUnchanged(
            File file,
            WallpaperBakeState expected,
            java.util.function.Predicate<WallpaperBakeState> stillDeadCheck) {
        if (file == null || expected == null) {
            return expected;
        }
        final File lockFile = SceneIo.lockFileFor(file);
        return SceneIo.withCrossProcessLock(
                lockFile,
                STATE_IO_LOCK,
                () -> {
                    final WallpaperBakeState current = load(file);
                    if (!current.isRunning()
                            || !current.jobId.equals(expected.jobId)
                            || current.workerPid != expected.workerPid
                            || current.updatedAt != expected.updatedAt
                            || !current.state.equals(expected.state)
                            || (stillDeadCheck != null && !stillDeadCheck.test(current))) {
                        return current;
                    }
                    final WallpaperBakeState recovered =
                            current.asInterruptedFailure(SceneLocale.tr(
                                    "上次烘焙进程异常中断，已自动重置",
                                    "Previous bake process was interrupted and reset automatically"));
                    SceneIo.writeAtomicUtf8(file, recovered.toJson().toString(), TAG, "recoverBakeState");
                    return recovered;
                },
                load(file),
                TAG,
                "recoverBakeState");
    }

    private static boolean isWorkerDefinitelyDead(Context context, WallpaperBakeState state) {
        final long now = System.currentTimeMillis();
        if (state.workerPid > 0 && state.workerPid == Process.myPid()) {
            return state.isStale(now);
        }
        if (isWorkerLockHeld(context)) {
            return state.isStale(now);
        }
        if (state.updatedAt > 0L
                && (now - state.updatedAt) >= 0L
                && (now - state.updatedAt) < WORKER_START_GRACE_MS) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        final ActivityManager am = (ActivityManager) target.getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) {
            try {
                final List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
                if (procs != null) {
                    final String bakeProcName = target.getPackageName() + ":scene_bake";
                    for (ActivityManager.RunningAppProcessInfo p : procs) {
                        if (p == null) {
                            continue;
                        }
                        if (state.workerPid > 0) {
                            if (p.pid == state.workerPid && bakeProcName.equals(p.processName)) {
                                return state.isStale(now);
                            }
                        } else if (bakeProcName.equals(p.processName)) {
                            return state.isStale(now);
                        }
                    }
                    return true;
                }
            } catch (RuntimeException ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
        }
        return state.isStale(now);
    }

    public static WallpaperBakeState load(File file) {
        if (file == null || !file.isFile()) {
            return new WallpaperBakeState();
        }
        try {
            return fromJson(new JSONObject(SceneIo.readUtf8(file)));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Failed to read bake state: " + e.getMessage());
            return new WallpaperBakeState();
        }
    }

    public boolean save(Context context) {
        if (context == null) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        final boolean saved = save(statusFile(target));
        if (saved) {
            final Intent intent = new Intent(ACTION_BAKE_STATE_CHANGED);
            intent.setPackage(target.getPackageName());
            target.sendBroadcast(intent);
        }
        return saved;
    }

    public boolean save(File file) {
        if (file == null) {
            return false;
        }
        final File lockFile = SceneIo.lockFileFor(file);
        return SceneIo.withCrossProcessLock(
                lockFile,
                STATE_IO_LOCK,
                () -> SceneIo.writeAtomicUtf8(file, toJson().toString(), TAG, "saveBakeState"),
                false,
                TAG,
                "saveBakeState");
    }
}
