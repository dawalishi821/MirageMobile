package cn.mirage.scene;

import android.content.Context;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.util.Locale;

/**
 * Persistent crash-loop guard for native scene rendering inside {@link MirageVideoWallpaperService}.
 * Stores its marker inside Device-Protected Storage so crashes or reboots do not block clean
 * recovery or depend on CE state.
 */
final class SceneStartGuard {
    private static final String TAG = "MirageScene";
    private static final String FILE_NAME = "start-guard.json";
    private static final Object IO_LOCK = new Object();

    static final long CRASH_WINDOW_MS = 12_000L;
    static final long ATTEMPT_WINDOW_MS = 10L * 60_000L;
    static final int MAX_UNSTABLE_STARTS = 3;
    static final long BLOCKED = -1L;

    record Record(String key, int pid, int attempts, long startedAtElapsed, int bootCount) {
        Record(String key, int pid, int attempts, long startedAtElapsed) {
            this(key, pid, attempts, startedAtElapsed, -1);
        }

        Record {
            key = key != null ? key : "";
            attempts = Math.max(1, attempts);
            startedAtElapsed = Math.max(0L, startedAtElapsed);
        }

        JSONObject toJson() {
            final JSONObject obj = new JSONObject();
            try {
                obj.put("key", key);
                obj.put("pid", pid);
                obj.put("attempts", attempts);
                obj.put("startedAtElapsed", startedAtElapsed);
                obj.put("bootCount", bootCount);
            } catch (JSONException ignored) {
                // Ignored: malformed JSON field falls back to default.
            }
            return obj;
        }

        static Record fromJson(JSONObject obj) {
            if (obj == null) {
                return null;
            }
            return new Record(
                    SceneIo.optNonNullString(obj, "key", ""),
                    obj.optInt("pid", 0),
                    obj.optInt("attempts", 1),
                    obj.optLong("startedAtElapsed", 0L),
                    obj.optInt("bootCount", -1));
        }
    }

    private SceneStartGuard() {}

    static String key(String wallpaperType, String sourcePath) {
        final String t = wallpaperType != null ? wallpaperType : "";
        final String p = sourcePath != null ? sourcePath : "";
        return t + "|" + p;
    }

    static String key(String wallpaperType, String sourcePath, float renderScale) {
        final String t = wallpaperType != null ? wallpaperType : "";
        final String p = sourcePath != null ? sourcePath : "";
        final float scale = (Float.isFinite(renderScale) && renderScale > 0.0f) ? renderScale : 1.0f;
        return String.format(Locale.ROOT, "%s|%s|%.3f", t, p, scale);
    }

    static int readBootCount(Context context) {
        if (context == null) {
            return -1;
        }
        try {
            return Settings.Global.getInt(
                    context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    static File file(Context context) {
        final File dir = VideoWallpaperState.storageDirectory(context);
        return dir != null ? new File(dir, FILE_NAME) : null;
    }

    static long startDelayMs(Record previous, String key, int myPid, long nowElapsed) {
        return startDelayMs(previous, key, myPid, nowElapsed, -1);
    }

    /**
     * Returns {@code 0} to start now, a positive delay in milliseconds to wait out the system crash
     * window first, or {@link #BLOCKED} when this scene keeps killing the process.
     */
    static long startDelayMs(
            Record previous, String key, int myPid, long nowElapsed, int bootCount) {
        return startDelayMs(previous, key, myPid, nowElapsed, bootCount, CRASH_WINDOW_MS);
    }

    static long startDelayMs(
            Record previous,
            String key,
            int myPid,
            long nowElapsed,
            int bootCount,
            long crashWindowMs) {
        if (previous == null || key == null || !key.equals(previous.key)) {
            return 0L;
        }
        if (previous.bootCount >= 0 && bootCount >= 0 && previous.bootCount != bootCount) {
            return 0L;
        }
        if (previous.pid == myPid) {
            return 0L;
        }
        final long since = nowElapsed - previous.startedAtElapsed;
        if (since < 0L || since > ATTEMPT_WINDOW_MS) {
            return 0L;
        }
        if (previous.attempts >= MAX_UNSTABLE_STARTS) {
            return BLOCKED;
        }
        final long effectiveWindow = Math.max(CRASH_WINDOW_MS, crashWindowMs);
        return since < effectiveWindow ? effectiveWindow - since : 0L;
    }

    static Record nextRecord(Record previous, String key, int myPid, long nowElapsed) {
        return nextRecord(previous, key, myPid, nowElapsed, -1);
    }

    static Record nextRecord(
            Record previous, String key, int myPid, long nowElapsed, int bootCount) {
        int attempts = 1;
        final boolean rebooted = previous != null
                && previous.bootCount >= 0
                && bootCount >= 0
                && previous.bootCount != bootCount;
        if (previous != null && !rebooted && key != null && key.equals(previous.key)) {
            final long since = nowElapsed - previous.startedAtElapsed;
            if (previous.pid == myPid) {
                attempts = Math.max(1, previous.attempts);
            } else if (since >= 0L && since <= ATTEMPT_WINDOW_MS) {
                attempts = previous.attempts + 1;
            }
        }
        return new Record(key, myPid, attempts, nowElapsed, bootCount);
    }

    static Record read(File file) {
        if (file == null || Files.isSymbolicLink(file.toPath()) || !file.isFile()) {
            return null;
        }
        return SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    if (Files.isSymbolicLink(file.toPath()) || !file.isFile()) {
                        return null;
                    }
                    try {
                        return Record.fromJson(new JSONObject(SceneIo.readUtf8(file)));
                    } catch (JSONException e) {
                        return null;
                    }
                },
                null,
                TAG,
                "Failed to read scene start guard");
    }

    static void write(File file, Record record) {
        if (file == null || record == null) {
            return;
        }
        SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    SceneIo.writeAtomicUtf8(
                            file, record.toJson().toString(), TAG, "Failed to write scene start guard");
                    return Boolean.TRUE;
                },
                Boolean.FALSE,
                TAG,
                "Failed to write scene start guard");
    }

    static void clear(File file) {
        if (file == null) {
            return;
        }
        SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    if (file.exists() && !file.delete()) {
                        Log.w(TAG, "Failed to clear scene start guard");
                    }
                    return Boolean.TRUE;
                },
                Boolean.FALSE,
                TAG,
                "Failed to clear scene start guard");
    }

    static void clearIfMatches(File file, String expectedKey, long expectedStartedAtElapsed) {
        if (file == null) {
            return;
        }
        SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    if (!file.isFile()) {
                        return Boolean.TRUE;
                    }
                    Record current = null;
                    try {
                        current = Record.fromJson(new JSONObject(SceneIo.readUtf8(file)));
                    } catch (JSONException ignored) {
                        // Ignored: malformed JSON field falls back to default.
                    }
                    if (current != null
                            && (!current.key.equals(expectedKey)
                            || current.startedAtElapsed != expectedStartedAtElapsed)) {
                        return Boolean.TRUE;
                    }
                    if (file.exists() && !file.delete()) {
                        Log.w(TAG, "Failed to clear scene start guard");
                    }
                    return Boolean.TRUE;
                },
                Boolean.FALSE,
                TAG,
                "Failed to clear scene start guard");
    }
}
