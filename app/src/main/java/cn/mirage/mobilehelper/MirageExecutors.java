package cn.mirage.mobilehelper;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;

/** Shared daemon executor factories and shutdown-safe submission helpers for {@code :app}. */
public final class MirageExecutors {
    private MirageExecutors() {}

    public static ThreadFactory daemonThreadFactory(String threadName) {
        return runnable -> {
            Thread thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        };
    }

    public static ExecutorService singleDaemonExecutor(String threadName) {
        return Executors.newSingleThreadExecutor(daemonThreadFactory(threadName));
    }

    public static ScheduledExecutorService singleDaemonScheduledExecutor(String threadName) {
        return Executors.newSingleThreadScheduledExecutor(daemonThreadFactory(threadName));
    }

    public static ExecutorService fixedDaemonExecutor(int threads, String threadName) {
        return Executors.newFixedThreadPool(threads, daemonThreadFactory(threadName));
    }

    /** Submits {@code task}, ignoring {@link RejectedExecutionException} after executor teardown. */
    public static void executeQuietly(Executor executor, Runnable task) {
        try {
            executor.execute(task);
        } catch (RejectedExecutionException ignored) {
            // Ignored: executor is already shut down.
        }
    }
}
