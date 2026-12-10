package cn.mirage.mobilehelper;

import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import cn.mirage.scene.DevicePerformanceProfile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Coordinates safe delayed self-termination for the main UI process ({@code cn.mirage.mobilehelper})
 * once all activities have left the foreground and no background services, user operations, or
 * active temporary helper processes ({@code :scene}, {@code :scene_preview}, {@code :scene_bake})
 * require it.
 *
 * <p>Strictly guarded to match only the exact main application package process so it can never
 * terminate {@code :wallpaper} or any isolated helper process.
 */
final class MainProcessIdleExit {
    private static final String TAG = "MirageLifecycle";
    static final long DRAIN_TIMEOUT_MS = 3_000L;

    private static final String SUFFIX_SCENE = ":scene";
    private static final String SUFFIX_SCENE_PREVIEW = ":scene_preview";
    private static final String SUFFIX_SCENE_BAKE = ":scene_bake";

    private static final AtomicInteger ACTIVE_BACKGROUND_WORK = new AtomicInteger();

    interface Scheduler {
        void postDelayed(Runnable action, long delayMs);

        void removeCallbacks(Runnable action);
    }

    interface ExitAction {
        void exitProcess(String processName);
    }

    private static final class MainLooperScheduler implements Scheduler {
        private volatile Handler handler;

        private synchronized Handler resolveHandler() {
            Handler existing = handler;
            if (existing != null) {
                return existing;
            }
            final Looper mainLooper = Looper.getMainLooper();
            if (mainLooper == null) {
                return null;
            }
            existing = new Handler(mainLooper);
            handler = existing;
            return existing;
        }

        @Override
        public void postDelayed(Runnable action, long delayMs) {
            final Handler h = resolveHandler();
            if (h != null) {
                h.postDelayed(action, Math.max(0L, delayMs));
            }
        }

        @Override
        public void removeCallbacks(Runnable action) {
            final Handler h = handler;
            if (h != null) {
                h.removeCallbacks(action);
            }
        }
    }

    private final String expectedPackageName;
    private final long idleTimeoutMs;
    private final long drainTimeoutMs;
    private final Scheduler scheduler;
    private final Supplier<String> processNameSupplier;
    private final BooleanSupplier busyProbe;
    private final Supplier<List<ExecutorService>> executorsToDrainSupplier;
    private final ExitAction exitAction;
    private final Object lock = new Object();

    private boolean inBackground;
    private long idleGeneration;
    private Runnable pendingCheckRunnable;

    static void beginBackgroundWork() {
        ACTIVE_BACKGROUND_WORK.incrementAndGet();
    }

    static void endBackgroundWork() {
        ACTIVE_BACKGROUND_WORK.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }

    static boolean hasActiveBackgroundWork() {
        return ACTIVE_BACKGROUND_WORK.get() > 0;
    }

    private static final class TrackedRunnable implements Runnable {
        private final Runnable delegate;
        private final AtomicBoolean released = new AtomicBoolean();

        TrackedRunnable(Runnable delegate) {
            this.delegate = delegate;
        }

        @Override
        public void run() {
            try {
                delegate.run();
            } finally {
                releaseLease();
            }
        }

        void releaseLease() {
            if (released.compareAndSet(false, true)) {
                endBackgroundWork();
            }
        }
    }

    /**
     * Submits {@code task} to {@code executor} while holding a background-work lease from
     * submission until task completion (or immediate release if submission is rejected).
     */
    static void executeTracked(ExecutorService executor, Runnable task) {
        if (executor == null || task == null) {
            return;
        }
        final TrackedRunnable tracked = new TrackedRunnable(task);
        beginBackgroundWork();
        try {
            executor.execute(tracked);
        } catch (RuntimeException rejected) {
            tracked.releaseLease();
            throw rejected;
        }
    }

    /**
     * Shuts down {@code executor} immediately and releases background-work leases for any
     * tracked tasks evicted from the queue before they could start running.
     */
    static List<Runnable> shutdownNowTracked(ExecutorService executor) {
        if (executor == null) {
            return Collections.emptyList();
        }
        final List<Runnable> dropped = executor.shutdownNow();
        for (Runnable runnable : dropped) {
            if (runnable instanceof TrackedRunnable tracked) {
                tracked.releaseLease();
            }
        }
        return dropped;
    }

    /**
     * Same as {@link #executeTracked(ExecutorService, Runnable)}, ignoring rejection after
     * shutdown just like {@link MirageExecutors#executeQuietly(ExecutorService, Runnable)}.
     */
    static void executeTrackedQuietly(ExecutorService executor, Runnable task) {
        if (executor == null || task == null || executor.isShutdown()) {
            return;
        }
        try {
            executeTracked(executor, task);
        } catch (RejectedExecutionException ignored) {
            // Ignored: executor already shut down; task is no longer needed.
        }
    }

    static MainProcessIdleExit forApplication(Context context) {
        final Context appContext = context.getApplicationContext();
        final String packageName = appContext.getPackageName();
        return new MainProcessIdleExit(
                packageName,
                DevicePerformanceProfile.mainProcessIdleTimeoutMs(appContext),
                DRAIN_TIMEOUT_MS,
                new MainLooperScheduler(),
                MainProcessIdleExit::resolveCurrentProcessName,
                () -> isAnyMainProcessWorkActive(appContext, packageName),
                () -> {
                    ExecutorService disk = SteamRuntime.diskExecutorIfCreated();
                    return disk != null ? Collections.singletonList(disk) : Collections.emptyList();
                },
                processName -> {
                    Log.i(TAG, "Exiting idle main process " + processName);
                    Process.killProcess(Process.myPid());
                });
    }

    MainProcessIdleExit(
            String expectedPackageName,
            long idleTimeoutMs,
            long drainTimeoutMs,
            Scheduler scheduler,
            Supplier<String> processNameSupplier,
            BooleanSupplier busyProbe,
            Supplier<List<ExecutorService>> executorsToDrainSupplier,
            ExitAction exitAction) {
        this.expectedPackageName = expectedPackageName != null ? expectedPackageName : "";
        this.idleTimeoutMs = Math.max(0L, idleTimeoutMs);
        this.drainTimeoutMs = Math.max(1L, drainTimeoutMs);
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.processNameSupplier = Objects.requireNonNull(processNameSupplier, "processNameSupplier");
        this.busyProbe = Objects.requireNonNull(busyProbe, "busyProbe");
        this.executorsToDrainSupplier =
                Objects.requireNonNull(executorsToDrainSupplier, "executorsToDrainSupplier");
        this.exitAction = Objects.requireNonNull(exitAction, "exitAction");
    }

    static boolean isMainProcessName(String processName, String packageName) {
        return processName != null
                && packageName != null
                && !packageName.isEmpty()
                && processName.equals(packageName);
    }

    /**
     * Returns whether a running process entry should block main-process idle termination.
     *
     * <p>{@code :wallpaper} never blocks main-process termination so the live wallpaper remains
     * completely independent while the main UI process frees its RAM.
     */
    static boolean isBlockingProcess(String processName, String packageName, int importance) {
        if (processName == null || packageName == null || packageName.isEmpty()) {
            return false;
        }
        if (processName.equals(packageName)) {
            return importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE;
        }
        if (processName.equals(packageName + SUFFIX_SCENE)) {
            return importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE;
        }
        if (processName.equals(packageName + SUFFIX_SCENE_PREVIEW)
                || processName.equals(packageName + SUFFIX_SCENE_BAKE)) {
            return importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE;
        }
        return false;
    }

    private static boolean isAnyMainProcessWorkActive(Context appContext, String packageName) {
        if (hasActiveBackgroundWork()
                || WorkshopService.isActiveService()
                || PairingService.isActiveService()
                || PeerSyncService.isActiveService()
                || AppUpdater.isBusyIfCreated()
                || SteamRuntime.isBusyIfCreated()) {
            return true;
        }
        return hasBlockingAppProcess(appContext, packageName);
    }

    private static boolean hasBlockingAppProcess(Context appContext, String packageName) {
        try {
            final ActivityManager am = appContext.getSystemService(ActivityManager.class);
            if (am == null) {
                return false;
            }
            final List<ActivityManager.RunningAppProcessInfo> processes = am.getRunningAppProcesses();
            if (processes == null) {
                return false;
            }
            for (ActivityManager.RunningAppProcessInfo info : processes) {
                if (info != null && isBlockingProcess(info.processName, packageName, info.importance)) {
                    return true;
                }
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "Failed to inspect running app processes", error);
        }
        return false;
    }

    /**
     * Arms the initial idle timer when the main process cold-starts without an activity (for
     * example, started solely by a service or broadcast). Normal activity launch immediately
     * cancels this timer in {@link #onForegroundEntered()}.
     */
    void onProcessCreated() {
        onBackgroundEntered();
    }

    void onForegroundEntered() {
        synchronized (lock) {
            inBackground = false;
            idleGeneration++;
            cancelPendingCheckLocked();
        }
    }

    void onBackgroundEntered() {
        if (!isMainProcessName(processNameSupplier.get(), expectedPackageName)) {
            return;
        }
        synchronized (lock) {
            inBackground = true;
            scheduleIdleCheckLocked(++idleGeneration);
        }
    }

    private void scheduleIdleCheckLocked(long scheduledGeneration) {
        cancelPendingCheckLocked();
        final Runnable check = () -> handleIdleCheck(scheduledGeneration);
        pendingCheckRunnable = check;
        scheduler.postDelayed(check, idleTimeoutMs);
    }

    private void cancelPendingCheckLocked() {
        if (pendingCheckRunnable != null) {
            scheduler.removeCallbacks(pendingCheckRunnable);
            pendingCheckRunnable = null;
        }
    }

    private boolean isCancelled(long expectedGeneration) {
        synchronized (lock) {
            return !inBackground || idleGeneration != expectedGeneration;
        }
    }

    private void rescheduleIfStillIdle(long expectedGeneration) {
        synchronized (lock) {
            if (!inBackground || idleGeneration != expectedGeneration) {
                return;
            }
            scheduleIdleCheckLocked(++idleGeneration);
        }
    }

    private void handleIdleCheck(long scheduledGeneration) {
        synchronized (lock) {
            if (!inBackground || idleGeneration != scheduledGeneration) {
                return;
            }
            pendingCheckRunnable = null;
        }
        final String currentProcess = processNameSupplier.get();
        if (!isMainProcessName(currentProcess, expectedPackageName)) {
            return;
        }
        if (busyProbe.getAsBoolean()) {
            rescheduleIfStillIdle(scheduledGeneration);
            return;
        }
        final List<ExecutorService> drainTargets = collectDrainTargets(executorsToDrainSupplier.get());
        if (drainTargets.isEmpty()) {
            if (isCancelled(scheduledGeneration)) {
                return;
            }
            exitAction.exitProcess(currentProcess);
            return;
        }
        final Thread drainer = new Thread(() -> {
            drainExecutors(drainTargets, scheduledGeneration);
            if (isCancelled(scheduledGeneration)) {
                return;
            }
            if (busyProbe.getAsBoolean()) {
                rescheduleIfStillIdle(scheduledGeneration);
                return;
            }
            final String verifiedProcess = processNameSupplier.get();
            if (isCancelled(scheduledGeneration)
                    || !isMainProcessName(verifiedProcess, expectedPackageName)) {
                return;
            }
            exitAction.exitProcess(verifiedProcess);
        }, "MirageMainIdleExit");
        drainer.setDaemon(true);
        drainer.start();
    }

    private static List<ExecutorService> collectDrainTargets(List<ExecutorService> raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        final List<ExecutorService> result = new ArrayList<>(raw.size());
        for (ExecutorService exec : raw) {
            if (exec != null) {
                result.add(exec);
            }
        }
        return result;
    }

    private void drainExecutors(List<ExecutorService> executors, long scheduledGeneration) {
        final long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(drainTimeoutMs);
        for (ExecutorService exec : executors) {
            if (isCancelled(scheduledGeneration)) {
                return;
            }
            final long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
            if (remainingMs <= 0L) {
                return;
            }
            drainSingleExecutor(exec, remainingMs);
        }
    }

    private static void drainSingleExecutor(ExecutorService exec, long timeoutMs) {
        if (exec.isTerminated()) {
            return;
        }
        try {
            if (exec.isShutdown()) {
                exec.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS);
                return;
            }
            final Future<?> barrier = exec.submit(() -> {
                // Barrier task: waits for all previously queued FIFO tasks to finish.
            });
            try {
                barrier.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                barrier.cancel(false);
                Thread.currentThread().interrupt();
            } catch (TimeoutException | ExecutionException ignored) {
                // Ignored: proceed with idle exit once drain timeout elapses or barrier fails.
                barrier.cancel(false);
            }
        } catch (RejectedExecutionException ignored) {
            try {
                exec.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String resolveCurrentProcessName() {
        try {
            return Application.getProcessName();
        } catch (Throwable ignored) {
            // Ignored: JVM unit tests without Android Application runtime return null.
            return null;
        }
    }
}
