package cn.mirage.mobilehelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import cn.mirage.scene.DevicePerformanceProfile;
import cn.mirage.scene.WallpaperBakeState;
import cn.mirage.steam.WorkshopDownload;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class WorkshopStallPolicyTest {
    @Test
    public void boundedNetworkRetriesHaveTimeToSwitchNodesButSilentWorkStillStalls() {
        var clock = new AtomicLong();
        var last = new AtomicLong();
        var events = WorkshopService.downloadEvents(null, null,
                (kind, phase, done, total) -> {}, () -> last.set(clock.get()));
        var lane = WorkshopTasks.Queue.DOWNLOAD;
        for (int attempt = 0; attempt < 4; attempt++) {
            events.activity();
            clock.addAndGet(WorkshopDownload.REQUEST_IDLE_MS);
            assertFalse(WorkshopService.isWorkerStalled(lane, "", clock.get() - last.get(), false));
            // Request failed. A real failover transition precedes any CDN cooldown.
            events.activity();
            clock.addAndGet(20_000L);
            assertFalse(WorkshopService.isWorkerStalled(lane, "", clock.get() - last.get(), false));
        }
        clock.set(last.get() + WorkshopService.DOWNLOAD_STALL_MS);
        assertTrue(WorkshopService.isWorkerStalled(lane, "", clock.get() - last.get(), false));
    }

    @Test
    public void dependencyBytesKeepConversionAliveWithoutInflatingExportProgress() {
        AtomicLong clock = new AtomicLong();
        AtomicLong lastActivity = new AtomicLong();
        WorkshopDownload.Progress events = WorkshopService.downloadEvents(null, "base scene",
                (kind, phase, done, total) -> {
                    assertEquals("base scene", phase);
                    assertEquals(0, done);
                    assertEquals(0, total);
                }, () -> lastActivity.set(clock.get()));
        for (int i = 1; i <= 120; i++) {
            clock.addAndGet(1_000);
            events.update(WorkshopDownload.Phase.DOWNLOADING, "download", i, 120);
            assertFalse(WorkshopService.isWorkerStalled(
                    WorkshopTasks.Queue.CONVERSION, "", clock.get() - lastActivity.get(), false));
        }
        clock.addAndGet(WorkshopService.CONVERSION_STALL_MS);
        events.update(WorkshopDownload.Phase.DOWNLOADING, "download", 119, 120);
        events.update(WorkshopDownload.Phase.DOWNLOADING, "download", 120, 120);
        assertTrue(WorkshopService.isWorkerStalled(
                WorkshopTasks.Queue.CONVERSION, "", clock.get() - lastActivity.get(), false));
    }

    @Test
    public void verificationActivityDoesNotPublishAdditionalDownloadBytes() {
        AtomicInteger activity = new AtomicInteger();
        AtomicInteger reports = new AtomicInteger();
        WorkshopDownload.Progress events = WorkshopService.downloadEvents(null, null,
                (kind, phase, done, total) -> {
                    reports.incrementAndGet();
                    assertEquals(WorkshopDownload.Phase.DOWNLOADING, kind);
                    assertEquals(12, done);
                    assertEquals(34, total);
                }, activity::incrementAndGet);
        events.update(WorkshopDownload.Phase.DOWNLOADING, "download", 12, 34);
        events.activity();
        assertEquals(1, activity.get());
        assertEquals(1, reports.get());
    }

    @Test
    public void bakePrepareStallRespectsExtendedLowEndWindow() {
        final long idle150s = 150_000L;
        assertTrue(WorkshopService.isWorkerStalled(
                WorkshopTasks.Queue.BAKE,
                WallpaperBakeState.STATE_PREPARING,
                idle150s,
                false));
        assertFalse(WorkshopService.isWorkerStalled(
                WorkshopTasks.Queue.BAKE,
                WallpaperBakeState.STATE_PREPARING,
                idle150s,
                false,
                DevicePerformanceProfile.LOW_END_BAKE_PREPARE_STALL_MS));
        assertTrue(WorkshopService.isWorkerStalled(
                WorkshopTasks.Queue.BAKE,
                WallpaperBakeState.STATE_PREPARING,
                DevicePerformanceProfile.LOW_END_BAKE_PREPARE_STALL_MS,
                false,
                DevicePerformanceProfile.LOW_END_BAKE_PREPARE_STALL_MS));
        // Active encoding stage keeps the standard 60s stall window.
        assertTrue(WorkshopService.isWorkerStalled(
                WorkshopTasks.Queue.BAKE,
                WallpaperBakeState.STATE_BAKING,
                WorkshopService.BAKE_STALL_MS,
                false,
                DevicePerformanceProfile.LOW_END_BAKE_PREPARE_STALL_MS));
    }
}
