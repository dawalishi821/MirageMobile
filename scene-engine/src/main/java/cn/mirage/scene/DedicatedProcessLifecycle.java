package cn.mirage.scene;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Coordinates safe, delayed self-termination for temporary isolated helper processes
 * ({@code :scene}, {@code :scene_preview}, {@code :scene_bake}) once all hosted components
 * have been destroyed and pending background I/O or native teardown has drained.
 *
 * <p>Strictly guarded by exact process-suffix matching so it can never terminate the main app
 * process or the persistent {@code :wallpaper} process.
 */
final class DedicatedProcessLifecycle {
    private static final String TAG = "MirageScene";
    static final long DEFAULT_IDLE_EXIT_DELAY_MS = 1_500L;
    static final long DEFAULT_DRAIN_TIMEOUT_MS = 4_000L;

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

    private final String expectedProcessSuffix;
    private final long idleExitDelayMs;
    private final long drainTimeoutMs;
    private final Scheduler scheduler;
    private final Supplier<String> processNameSupplier;
    private final ExitAction exitAction;
    private final Object lock = new Object();

    private int activeComponents = 0;
    private long idleGeneration = 0L;
    private Runnable pendingExitRunnable = null;

    static DedicatedProcessLifecycle forSuffix(String expectedProcessSuffix) {
        return new DedicatedProcessLifecycle(
                expectedProcessSuffix,
                DEFAULT_IDLE_EXIT_DELAY_MS,
                DEFAULT_DRAIN_TIMEOUT_MS,
                new MainLooperScheduler(),
                DedicatedProcessLifecycle::resolveCurrentProcessName,
                processName -> {
                    Log.i(TAG, "Exiting idle helper process " + processName);
                    Process.killProcess(Process.myPid());
                });
    }

    DedicatedProcessLifecycle(
            String expectedProcessSuffix,
            long idleExitDelayMs,
            long drainTimeoutMs,
            Scheduler scheduler,
            Supplier<String> processNameSupplier,
            ExitAction exitAction) {
        this.expectedProcessSuffix = expectedProcessSuffix != null ? expectedProcessSuffix : "";
        this.idleExitDelayMs = Math.max(0L, idleExitDelayMs);
        this.drainTimeoutMs = Math.max(1L, drainTimeoutMs);
        this.scheduler = scheduler;
        this.processNameSupplier = processNameSupplier;
        this.exitAction = exitAction;
    }

    static boolean isMatchingIsolatedProcess(String processName, String expectedSuffix) {
        if (processName == null
                || expectedSuffix == null
                || expectedSuffix.length() < 2
                || !expectedSuffix.startsWith(":")) {
            return false;
        }
        return processName.length() > expectedSuffix.length()
                && processName.endsWith(expectedSuffix);
    }

    private static String resolveCurrentProcessName() {
        try {
            return Application.getProcessName();
        } catch (Throwable ignored) {
            // Ignored: JVM unit tests without Android Application runtime return null.
            return null;
        }
    }

    void onComponentStarted() {
        final Runnable prev;
        synchronized (lock) {
            activeComponents++;
            idleGeneration++;
            prev = pendingExitRunnable;
            pendingExitRunnable = null;
        }
        if (prev != null && scheduler != null) {
            scheduler.removeCallbacks(prev);
        }
    }

    void onComponentDestroyed(ExecutorService... drainExecutors) {
        final Runnable prev;
        final Runnable scheduledRunnable;
        final long delayMs;
        synchronized (lock) {
            if (activeComponents > 0) {
                activeComponents--;
            }
            if (activeComponents > 0) {
                return;
            }
            final String procName = processNameSupplier != null ? processNameSupplier.get() : null;
            if (!isMatchingIsolatedProcess(procName, expectedProcessSuffix)) {
                return;
            }
            final long scheduledGen = ++idleGeneration;
            prev = pendingExitRunnable;
            final ExecutorService[] execs = compactNonNull(drainExecutors);
            scheduledRunnable = () -> onIdleTimeout(scheduledGen, procName, execs);
            pendingExitRunnable = scheduledRunnable;
            delayMs = idleExitDelayMs;
        }
        if (scheduler != null) {
            if (prev != null) {
                scheduler.removeCallbacks(prev);
            }
            scheduler.postDelayed(scheduledRunnable, delayMs);
        }
    }

    private void onIdleTimeout(long scheduledGen, String procName, ExecutorService[] execs) {
        synchronized (lock) {
            if (activeComponents != 0 || idleGeneration != scheduledGen) {
                return;
            }
            pendingExitRunnable = null;
        }
        if (execs.length == 0) {
            exitIfStillIdle(scheduledGen, procName);
            return;
        }
        final Thread drainThread = new Thread(() -> {
            drainExecutors(execs, scheduledGen);
            exitIfStillIdle(scheduledGen, procName);
        }, "MirageIdleExit");
        drainThread.setDaemon(true);
        drainThread.start();
    }

    private boolean isCancelled(long scheduledGen) {
        synchronized (lock) {
            return activeComponents != 0 || idleGeneration != scheduledGen;
        }
    }

    private void drainExecutors(ExecutorService[] execs, long scheduledGen) {
        final long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(drainTimeoutMs);
        for (ExecutorService exec : execs) {
            if (isCancelled(scheduledGen)) {
                return;
            }
            final long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
            if (remainingMs <= 0L) {
                return;
            }
            drainExecutor(exec, remainingMs);
        }
    }

    private void exitIfStillIdle(long scheduledGen, String procName) {
        if (isCancelled(scheduledGen)) {
            return;
        }
        if (exitAction != null) {
            exitAction.exitProcess(procName);
        }
    }

    private static ExecutorService[] compactNonNull(ExecutorService[] raw) {
        if (raw == null || raw.length == 0) {
            return new ExecutorService[0];
        }
        final List<ExecutorService> out = new ArrayList<>(raw.length);
        for (ExecutorService exec : raw) {
            if (exec != null) {
                out.add(exec);
            }
        }
        return out.toArray(new ExecutorService[0]);
    }

    private static void drainExecutor(ExecutorService exec, long timeoutMs) {
        if (exec == null || exec.isTerminated()) {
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
            } catch (ExecutionException | TimeoutException ignored) {
                // Ignored: best-effort flush before idle helper process exit.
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
}
