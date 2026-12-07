package cn.mirage.mobilehelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.ActivityManager;

import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class MainProcessIdleExitTest {
    private static final String PKG = "cn.mirage.mobilehelper";

    private static final class FakeScheduler implements MainProcessIdleExit.Scheduler {
        private final Object lock = new Object();
        private Runnable scheduled;
        private long lastDelayMs = -1L;
        private CountDownLatch scheduleLatch;

        @Override
        public void postDelayed(Runnable action, long delayMs) {
            CountDownLatch latch;
            synchronized (lock) {
                scheduled = action;
                lastDelayMs = delayMs;
                latch = scheduleLatch;
                scheduleLatch = null;
            }
            if (latch != null) {
                latch.countDown();
            }
        }

        @Override
        public void removeCallbacks(Runnable action) {
            synchronized (lock) {
                if (scheduled == action) {
                    scheduled = null;
                }
            }
        }

        Runnable peek() {
            synchronized (lock) {
                return scheduled;
            }
        }

        long lastDelayMs() {
            synchronized (lock) {
                return lastDelayMs;
            }
        }

        CountDownLatch expectNextSchedule() {
            synchronized (lock) {
                scheduleLatch = new CountDownLatch(1);
                return scheduleLatch;
            }
        }

        void fire() {
            final Runnable next;
            synchronized (lock) {
                next = scheduled;
                scheduled = null;
            }
            if (next != null) {
                next.run();
            }
        }
    }

    @Test
    public void isMainProcessName_onlyMatchesExactPackageName() {
        assertTrue(MainProcessIdleExit.isMainProcessName(PKG, PKG));

        assertFalse(MainProcessIdleExit.isMainProcessName(PKG + ":wallpaper", PKG));
        assertFalse(MainProcessIdleExit.isMainProcessName(PKG + ":scene", PKG));
        assertFalse(MainProcessIdleExit.isMainProcessName(PKG + ":scene_preview", PKG));
        assertFalse(MainProcessIdleExit.isMainProcessName(PKG + ":scene_bake", PKG));
        assertFalse(MainProcessIdleExit.isMainProcessName(PKG + ".other", PKG));
        assertFalse(MainProcessIdleExit.isMainProcessName(null, PKG));
        assertFalse(MainProcessIdleExit.isMainProcessName("", PKG));
        assertFalse(MainProcessIdleExit.isMainProcessName(PKG, null));
        assertFalse(MainProcessIdleExit.isMainProcessName(PKG, ""));
    }

    @Test
    public void isBlockingProcess_guardsMainAndActiveHelpersButNeverWallpaper() {
        assertTrue(MainProcessIdleExit.isBlockingProcess(
                PKG, PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND));
        assertTrue(MainProcessIdleExit.isBlockingProcess(
                PKG, PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE));
        assertTrue(MainProcessIdleExit.isBlockingProcess(
                PKG, PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE));
        assertTrue(MainProcessIdleExit.isBlockingProcess(
                PKG, PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE));
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG, PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_TOP_SLEEPING));
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG, PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED));

        assertTrue(MainProcessIdleExit.isBlockingProcess(
                PKG + ":scene", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND));
        assertTrue(MainProcessIdleExit.isBlockingProcess(
                PKG + ":scene", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE));
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG + ":scene", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE));
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG + ":scene", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED));

        assertTrue(MainProcessIdleExit.isBlockingProcess(
                PKG + ":scene_preview", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE));
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG + ":scene_preview", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED));

        assertTrue(MainProcessIdleExit.isBlockingProcess(
                PKG + ":scene_bake", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE));
        assertTrue(MainProcessIdleExit.isBlockingProcess(
                PKG + ":scene_bake", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE));
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG + ":scene_bake", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED));

        // :wallpaper must NEVER block main-process idle exit regardless of its importance.
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG + ":wallpaper", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND));
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG + ":wallpaper", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE));
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG + ":wallpaper", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE));
        assertFalse(MainProcessIdleExit.isBlockingProcess(
                PKG + ":wallpaper", PKG, ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE));
    }

    @Test
    public void nonMainProcess_neverSchedulesOrExits() {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicInteger exits = new AtomicInteger();
        MainProcessIdleExit controller = new MainProcessIdleExit(
                PKG,
                30_000L,
                2_000L,
                scheduler,
                () -> PKG + ":wallpaper",
                () -> false,
                Collections::emptyList,
                ignored -> exits.incrementAndGet());

        controller.onProcessCreated();
        controller.onBackgroundEntered();

        assertNull(scheduler.peek());
        assertEquals(0, exits.get());
    }

    @Test
    public void backgroundIdle_exitsAfterTimeout_andForegroundCancels() {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicReference<String> exitedProcess = new AtomicReference<>();
        AtomicInteger exits = new AtomicInteger();
        MainProcessIdleExit controller = new MainProcessIdleExit(
                PKG,
                30_000L,
                2_000L,
                scheduler,
                () -> PKG,
                () -> false,
                Collections::emptyList,
                name -> {
                    exitedProcess.set(name);
                    exits.incrementAndGet();
                });

        controller.onProcessCreated();
        assertNotNull(scheduler.peek());
        assertEquals(30_000L, scheduler.lastDelayMs());

        controller.onForegroundEntered();
        assertNull(scheduler.peek());

        controller.onBackgroundEntered();
        assertNotNull(scheduler.peek());

        // Returning to foreground cancels pending exit.
        controller.onForegroundEntered();
        assertNull(scheduler.peek());
        assertEquals(0, exits.get());

        // Leaving foreground again and staying idle triggers exit.
        controller.onBackgroundEntered();
        scheduler.fire();
        assertEquals(1, exits.get());
        assertEquals(PKG, exitedProcess.get());
    }

    @Test
    public void busyWork_defersAndReschedulesUntilIdle() {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicBoolean busy = new AtomicBoolean(true);
        AtomicInteger exits = new AtomicInteger();
        MainProcessIdleExit controller = new MainProcessIdleExit(
                PKG,
                30_000L,
                2_000L,
                scheduler,
                () -> PKG,
                busy::get,
                Collections::emptyList,
                ignored -> exits.incrementAndGet());

        controller.onBackgroundEntered();
        scheduler.fire();
        assertEquals(0, exits.get());
        assertNotNull("Busy check must reschedule idle probe", scheduler.peek());

        // Still busy on second check.
        scheduler.fire();
        assertEquals(0, exits.get());
        assertNotNull(scheduler.peek());

        // Work completes; next check exits cleanly.
        busy.set(false);
        scheduler.fire();
        assertEquals(1, exits.get());
        assertNull(scheduler.peek());
    }

    @Test
    public void drainsExecutorsBeforeExit() throws Exception {
        FakeScheduler scheduler = new FakeScheduler();
        ExecutorService disk = Executors.newSingleThreadExecutor();
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        AtomicBoolean taskCompleted = new AtomicBoolean(false);
        try {
            MainProcessIdleExit controller = new MainProcessIdleExit(
                    PKG,
                    30_000L,
                    3_000L,
                    scheduler,
                    () -> PKG,
                    () -> false,
                    () -> List.of(disk),
                    ignored -> exited.countDown());

            disk.execute(() -> {
                taskStarted.countDown();
                try {
                    allowFinish.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                taskCompleted.set(true);
            });
            assertTrue(taskStarted.await(2, TimeUnit.SECONDS));

            controller.onBackgroundEntered();
            scheduler.fire();

            assertFalse("Must wait for disk barrier before exiting", exited.await(120, TimeUnit.MILLISECONDS));
            allowFinish.countDown();
            assertTrue("Must exit once disk barrier finishes", exited.await(2, TimeUnit.SECONDS));
            assertTrue(taskCompleted.get());
        } finally {
            allowFinish.countDown();
            disk.shutdownNow();
        }
    }

    @Test
    public void cancelsExitIfForegroundedDuringDrain() throws Exception {
        FakeScheduler scheduler = new FakeScheduler();
        ExecutorService disk = Executors.newSingleThreadExecutor();
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        try {
            MainProcessIdleExit controller = new MainProcessIdleExit(
                    PKG,
                    30_000L,
                    3_000L,
                    scheduler,
                    () -> PKG,
                    () -> false,
                    () -> List.of(disk),
                    ignored -> exited.countDown());

            disk.execute(() -> {
                taskStarted.countDown();
                try {
                    allowFinish.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(taskStarted.await(2, TimeUnit.SECONDS));

            controller.onBackgroundEntered();
            scheduler.fire();
            controller.onForegroundEntered();
            allowFinish.countDown();

            assertFalse("Re-entering foreground mid-drain must cancel exit",
                    exited.await(250, TimeUnit.MILLISECONDS));
        } finally {
            allowFinish.countDown();
            disk.shutdownNow();
        }
    }

    @Test
    public void reschedulesIfWorkStartsDuringDrain() throws Exception {
        FakeScheduler scheduler = new FakeScheduler();
        ExecutorService disk = Executors.newSingleThreadExecutor();
        AtomicBoolean busy = new AtomicBoolean(false);
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        try {
            MainProcessIdleExit controller = new MainProcessIdleExit(
                    PKG,
                    30_000L,
                    3_000L,
                    scheduler,
                    () -> PKG,
                    busy::get,
                    () -> List.of(disk),
                    ignored -> exited.countDown());

            disk.execute(() -> {
                taskStarted.countDown();
                try {
                    allowFinish.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(taskStarted.await(2, TimeUnit.SECONDS));

            controller.onBackgroundEntered();
            CountDownLatch rescheduled = scheduler.expectNextSchedule();
            scheduler.fire();

            busy.set(true);
            allowFinish.countDown();

            assertTrue("Must reschedule idle check when work starts during drain",
                    rescheduled.await(2, TimeUnit.SECONDS));
            assertEquals(1, exited.getCount());
            assertNotNull(scheduler.peek());
        } finally {
            allowFinish.countDown();
            disk.shutdownNow();
        }
    }

    @Test
    public void executeTracked_tracksLeaseAcrossSuccessFailureAndRejection() throws Exception {
        assertFalse(MainProcessIdleExit.hasActiveBackgroundWork());
        ExecutorService exec = Executors.newSingleThreadExecutor();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        try {
            MainProcessIdleExit.executeTracked(exec, () -> {
                running.countDown();
                try {
                    release.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    finished.countDown();
                }
            });
            assertTrue(running.await(2, TimeUnit.SECONDS));
            assertTrue(MainProcessIdleExit.hasActiveBackgroundWork());
            release.countDown();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            // Wait for wrapper's finally block via FIFO barrier.
            exec.submit(() -> {
                // Barrier.
            }).get(2, TimeUnit.SECONDS);
            assertFalse(MainProcessIdleExit.hasActiveBackgroundWork());

            // Throwing inside tracked task still releases the lease.
            CountDownLatch threw = new CountDownLatch(1);
            MainProcessIdleExit.executeTracked(exec, () -> {
                threw.countDown();
                throw new IllegalStateException("expected test error");
            });
            assertTrue(threw.await(2, TimeUnit.SECONDS));
            exec.submit(() -> {
                // Barrier.
            }).get(2, TimeUnit.SECONDS);
            assertFalse(MainProcessIdleExit.hasActiveBackgroundWork());

            // Rejection after shutdown immediately releases the lease.
            exec.shutdown();
            assertTrue(exec.awaitTermination(2, TimeUnit.SECONDS));
            try {
                MainProcessIdleExit.executeTracked(exec, () -> {
                    // Never executed.
                });
                fail("Expected RejectedExecutionException");
            } catch (RejectedExecutionException expected) {
                // Expected.
            }
            assertFalse(MainProcessIdleExit.hasActiveBackgroundWork());

            // executeTrackedQuietly absorbs rejection and keeps count balanced.
            MainProcessIdleExit.executeTrackedQuietly(exec, () -> {
                // Never executed.
            });
            assertFalse(MainProcessIdleExit.hasActiveBackgroundWork());
        } finally {
            release.countDown();
            exec.shutdownNow();
        }
    }

    @Test
    public void shutdownNowTracked_releasesQueuedWorkLeases() throws Exception {
        assertFalse(MainProcessIdleExit.hasActiveBackgroundWork());
        ExecutorService exec = Executors.newSingleThreadExecutor();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean queuedRan = new AtomicBoolean(false);
        try {
            MainProcessIdleExit.executeTracked(exec, () -> {
                running.countDown();
                try {
                    release.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(running.await(2, TimeUnit.SECONDS));

            // Queue a second tracked task that will be evicted without running on shutdownNow.
            MainProcessIdleExit.executeTracked(exec, () -> queuedRan.set(true));
            assertTrue(MainProcessIdleExit.hasActiveBackgroundWork());

            List<Runnable> dropped = MainProcessIdleExit.shutdownNowTracked(exec);
            release.countDown();
            assertEquals(1, dropped.size());
            assertTrue(exec.awaitTermination(2, TimeUnit.SECONDS));
            assertFalse(queuedRan.get());
            assertFalse(MainProcessIdleExit.hasActiveBackgroundWork());
        } finally {
            release.countDown();
            MainProcessIdleExit.shutdownNowTracked(exec);
        }
    }
}
