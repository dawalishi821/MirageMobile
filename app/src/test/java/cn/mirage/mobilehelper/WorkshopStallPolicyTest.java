package cn.mirage.mobilehelper;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import cn.mirage.scene.DevicePerformanceProfile;
import cn.mirage.scene.WallpaperBakeState;

import org.junit.Test;

public final class WorkshopStallPolicyTest {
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
