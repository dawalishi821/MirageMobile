package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class DedicatedProcessLifecycleTest {
    private static final class FakeScheduler implements DedicatedProcessLifecycle.Scheduler {
        final List<Runnable> pending = new ArrayList<>();
        long lastDelayMs = -1L;

        @Override
        public void postDelayed(Runnable action, long delayMs) {
            pending.add(action);
            lastDelayMs = delayMs;
        }

        @Override
        public void removeCallbacks(Runnable action) {
            pending.remove(action);
        }

        void runNext() {
            if (!pending.isEmpty()) {
                final Runnable next = pending.remove(0);
                next.run();
            }
        }
    }

    @Test
    public void processSuffixMatchingRejectsMainAndWallpaperProcesses() {
        assertTrue(DedicatedProcessLifecycle.isMatchingIsolatedProcess(
                "cn.mirage.mobilehelper:scene", ":scene"));
        assertTrue(DedicatedProcessLifecycle.isMatchingIsolatedProcess(
                "cn.mirage.mobilehelper:scene_preview", ":scene_preview"));
        assertTrue(DedicatedProcessLifecycle.isMatchingIsolatedProcess(
                "cn.mirage.mobilehelper:scene_bake", ":scene_bake"));

        assertFalse(DedicatedProcessLifecycle.isMatchingIsolatedProcess(
                "cn.mirage.mobilehelper", ":scene"));
        assertFalse(DedicatedProcessLifecycle.isMatchingIsolatedProcess(
                "cn.mirage.mobilehelper:wallpaper", ":scene"));
        assertFalse(DedicatedProcessLifecycle.isMatchingIsolatedProcess(
                "cn.mirage.mobilehelper:scene_preview", ":scene"));
        assertFalse(DedicatedProcessLifecycle.isMatchingIsolatedProcess(
                "cn.mirage.mobilehelper:scene_bake", ":scene"));
        assertFalse(DedicatedProcessLifecycle.isMatchingIsolatedProcess(":scene", ":scene"));
        assertFalse(DedicatedProcessLifecycle.isMatchingIsolatedProcess(null, ":scene"));
        assertFalse(DedicatedProcessLifecycle.isMatchingIsolatedProcess(
                "cn.mirage.mobilehelper:scene", "scene"));
    }

    @Test
    public void neverSchedulesExitForNonMatchingProcess() {
        final FakeScheduler scheduler = new FakeScheduler();
        final AtomicInteger exits = new AtomicInteger();
        final DedicatedProcessLifecycle lifecycle = new DedicatedProcessLifecycle(
                ":scene",
                1_500L,
                1_000L,
                scheduler,
                () -> "cn.mirage.mobilehelper",
                proc -> exits.incrementAndGet());

        lifecycle.onComponentStarted();
        lifecycle.onComponentDestroyed();
        assertTrue(scheduler.pending.isEmpty());
        assertEquals(0, exits.get());
    }

    @Test
    public void waitsForAllComponentsAndCancelsOnReentry() {
        final FakeScheduler scheduler = new FakeScheduler();
        final AtomicInteger exits = new AtomicInteger();
        final DedicatedProcessLifecycle lifecycle = new DedicatedProcessLifecycle(
                ":scene",
                1_500L,
                1_000L,
                scheduler,
                () -> "cn.mirage.mobilehelper:scene",
                proc -> exits.incrementAndGet());

        lifecycle.onComponentStarted();
        lifecycle.onComponentStarted();
        lifecycle.onComponentDestroyed();
        assertTrue(scheduler.pending.isEmpty());

        lifecycle.onComponentDestroyed();
        assertEquals(1, scheduler.pending.size());
        assertEquals(1_500L, scheduler.lastDelayMs);

        // Quick re-entry cancels the pending exit cleanly.
        lifecycle.onComponentStarted();
        assertTrue(scheduler.pending.isEmpty());
        assertEquals(0, exits.get());

        // Destroying the re-entered component allows exit to run.
        lifecycle.onComponentDestroyed();
        assertEquals(1, scheduler.pending.size());
        scheduler.runNext();
        assertEquals(1, exits.get());
    }

    @Test
    public void drainsLiveAndShutdownExecutorsBeforeExit() throws Exception {
        final FakeScheduler scheduler = new FakeScheduler();
        final CountDownLatch exited = new CountDownLatch(1);
        final AtomicBoolean liveTaskFinished = new AtomicBoolean(false);
        final AtomicBoolean shutdownTaskFinished = new AtomicBoolean(false);
        final DedicatedProcessLifecycle lifecycle = new DedicatedProcessLifecycle(
                ":scene_bake",
                1_500L,
                2_000L,
                scheduler,
                () -> "cn.mirage.mobilehelper:scene_bake",
                proc -> {
                    assertTrue(liveTaskFinished.get());
                    assertTrue(shutdownTaskFinished.get());
                    exited.countDown();
                });

        final ExecutorService liveExec = Executors.newSingleThreadExecutor();
        final ExecutorService shutdownExec = Executors.newSingleThreadExecutor();
        try {
            lifecycle.onComponentStarted();
            liveExec.execute(() -> {
                try {
                    Thread.sleep(60L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                liveTaskFinished.set(true);
            });
            shutdownExec.execute(() -> {
                try {
                    Thread.sleep(60L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                shutdownTaskFinished.set(true);
            });
            shutdownExec.shutdown();

            lifecycle.onComponentDestroyed(liveExec, shutdownExec);
            assertEquals(1, scheduler.pending.size());
            scheduler.runNext();

            assertTrue(exited.await(3, TimeUnit.SECONDS));
            assertTrue(liveTaskFinished.get());
            assertTrue(shutdownTaskFinished.get());
        } finally {
            liveExec.shutdownNow();
            shutdownExec.shutdownNow();
        }
    }

    @Test
    public void cancelsExitIfComponentRestartsWhileDraining() throws Exception {
        final FakeScheduler scheduler = new FakeScheduler();
        final AtomicInteger exits = new AtomicInteger();
        final DedicatedProcessLifecycle lifecycle = new DedicatedProcessLifecycle(
                ":scene_preview",
                1_500L,
                2_000L,
                scheduler,
                () -> "cn.mirage.mobilehelper:scene_preview",
                proc -> exits.incrementAndGet());

        final ExecutorService exec = Executors.newSingleThreadExecutor();
        final CountDownLatch taskStarted = new CountDownLatch(1);
        final CountDownLatch releaseTask = new CountDownLatch(1);
        try {
            lifecycle.onComponentStarted();
            exec.execute(() -> {
                taskStarted.countDown();
                try {
                    releaseTask.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            exec.shutdown();
            assertTrue(taskStarted.await(2, TimeUnit.SECONDS));

            lifecycle.onComponentDestroyed(exec);
            scheduler.runNext();

            // Component restarts while drain thread is awaiting executor termination.
            lifecycle.onComponentStarted();
            releaseTask.countDown();
            assertTrue(exec.awaitTermination(2, TimeUnit.SECONDS));
            Thread.sleep(80L);
            assertEquals(0, exits.get());
        } finally {
            releaseTask.countDown();
            exec.shutdownNow();
        }
    }

    @Test
    public void drainSharesTotalDeadlineAcrossMultipleExecutors() throws Exception {
        final FakeScheduler scheduler = new FakeScheduler();
        final CountDownLatch exited = new CountDownLatch(1);
        final DedicatedProcessLifecycle lifecycle = new DedicatedProcessLifecycle(
                ":scene_bake",
                1_500L,
                300L,
                scheduler,
                () -> "cn.mirage.mobilehelper:scene_bake",
                proc -> exited.countDown());

        final ExecutorService execA = Executors.newSingleThreadExecutor();
        final ExecutorService execB = Executors.newSingleThreadExecutor();
        final CountDownLatch started = new CountDownLatch(2);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            lifecycle.onComponentStarted();
            final Runnable blocker = () -> {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            };
            execA.execute(blocker);
            execB.execute(blocker);
            assertTrue(started.await(2, TimeUnit.SECONDS));

            final long startNs = System.nanoTime();
            lifecycle.onComponentDestroyed(execA, execB);
            scheduler.runNext();

            assertTrue(exited.await(1_500, TimeUnit.MILLISECONDS));
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            assertTrue("Expected shared ~300ms deadline, got " + elapsedMs + "ms", elapsedMs < 540L);
        } finally {
            release.countDown();
            execA.shutdownNow();
            execB.shutdownNow();
        }
    }
}
