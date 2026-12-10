package cn.mirage.scene;

/**
 * Pure playback, audio, FPS/LTPO voting, launcher parallax, and crash-recovery policy for
 * {@link MirageVideoWallpaperService} across {@code video}, {@code scene}, and {@code web}
 * backends.
 */
final class VideoWallpaperPlaybackPolicy {
    static final long[] RECOVERY_BACKOFF_MS = {1000L, 3000L, 8000L};
    static final long STABLE_PLAYBACK_RESET_MS = 15_000L;

    // Matches android.os.PowerManager.THERMAL_STATUS_* constants (API 29+) without Android runtime coupling.
    static final int THERMAL_NONE = 0;
    static final int THERMAL_LIGHT = 1;
    static final int THERMAL_MODERATE = 2;
    static final int THERMAL_SEVERE = 3;
    static final int THERMAL_CRITICAL = 4;

    static final int THERMAL_FLOOR_FPS = DevicePerformanceProfile.THERMAL_FLOOR_FPS;
    static final int LOW_BATTERY_THRESHOLD_PERCENT =
            DevicePerformanceProfile.LOW_BATTERY_THRESHOLD_PERCENT;

    static final class Inputs {
        final boolean hasVideo;
        final boolean visible;
        final boolean surfaceReady;
        final boolean screenInteractive;
        final boolean keyguardLocked;
        final boolean powerSaveMode;
        final boolean isPreview;
        final boolean pauseOnLockScreen;
        final boolean pauseInBatterySaver;
        final boolean userMuted;
        final int configuredMaxFps;
        final String wallpaperType;
        final float displayMaxHz;
        final int thermalStatus;
        final boolean lowEnd;
        final boolean batteryThermalHot;
        final boolean lowBattery;
        final boolean keepFrameRate;

        Inputs(
                boolean hasVideo,
                boolean visible,
                boolean surfaceReady,
                boolean screenInteractive,
                boolean keyguardLocked,
                boolean powerSaveMode,
                boolean isPreview,
                boolean pauseOnLockScreen,
                boolean pauseInBatterySaver,
                boolean userMuted,
                int configuredMaxFps) {
            this(
                    hasVideo,
                    visible,
                    surfaceReady,
                    screenInteractive,
                    keyguardLocked,
                    powerSaveMode,
                    isPreview,
                    pauseOnLockScreen,
                    pauseInBatterySaver,
                    userMuted,
                    configuredMaxFps,
                    SceneConfig.TYPE_VIDEO,
                    60.0f,
                    THERMAL_NONE);
        }

        Inputs(
                boolean hasVideo,
                boolean visible,
                boolean surfaceReady,
                boolean screenInteractive,
                boolean keyguardLocked,
                boolean powerSaveMode,
                boolean isPreview,
                boolean pauseOnLockScreen,
                boolean pauseInBatterySaver,
                boolean userMuted,
                int configuredMaxFps,
                String wallpaperType,
                float displayMaxHz) {
            this(
                    hasVideo,
                    visible,
                    surfaceReady,
                    screenInteractive,
                    keyguardLocked,
                    powerSaveMode,
                    isPreview,
                    pauseOnLockScreen,
                    pauseInBatterySaver,
                    userMuted,
                    configuredMaxFps,
                    wallpaperType,
                    displayMaxHz,
                    THERMAL_NONE);
        }

        Inputs(
                boolean hasVideo,
                boolean visible,
                boolean surfaceReady,
                boolean screenInteractive,
                boolean keyguardLocked,
                boolean powerSaveMode,
                boolean isPreview,
                boolean pauseOnLockScreen,
                boolean pauseInBatterySaver,
                boolean userMuted,
                int configuredMaxFps,
                String wallpaperType,
                float displayMaxHz,
                int thermalStatus) {
            this(
                    hasVideo,
                    visible,
                    surfaceReady,
                    screenInteractive,
                    keyguardLocked,
                    powerSaveMode,
                    isPreview,
                    pauseOnLockScreen,
                    pauseInBatterySaver,
                    userMuted,
                    configuredMaxFps,
                    wallpaperType,
                    displayMaxHz,
                    thermalStatus,
                    false);
        }

        Inputs(
                boolean hasVideo,
                boolean visible,
                boolean surfaceReady,
                boolean screenInteractive,
                boolean keyguardLocked,
                boolean powerSaveMode,
                boolean isPreview,
                boolean pauseOnLockScreen,
                boolean pauseInBatterySaver,
                boolean userMuted,
                int configuredMaxFps,
                String wallpaperType,
                float displayMaxHz,
                int thermalStatus,
                boolean lowEnd) {
            this(
                    hasVideo,
                    visible,
                    surfaceReady,
                    screenInteractive,
                    keyguardLocked,
                    powerSaveMode,
                    isPreview,
                    pauseOnLockScreen,
                    pauseInBatterySaver,
                    userMuted,
                    configuredMaxFps,
                    wallpaperType,
                    displayMaxHz,
                    thermalStatus,
                    lowEnd,
                    false,
                    false,
                    false);
        }

        Inputs(
                boolean hasVideo,
                boolean visible,
                boolean surfaceReady,
                boolean screenInteractive,
                boolean keyguardLocked,
                boolean powerSaveMode,
                boolean isPreview,
                boolean pauseOnLockScreen,
                boolean pauseInBatterySaver,
                boolean userMuted,
                int configuredMaxFps,
                String wallpaperType,
                float displayMaxHz,
                int thermalStatus,
                boolean lowEnd,
                boolean batteryThermalHot,
                boolean lowBattery,
                boolean keepFrameRate) {
            this.hasVideo = hasVideo;
            this.visible = visible;
            this.surfaceReady = surfaceReady;
            this.screenInteractive = screenInteractive;
            this.keyguardLocked = keyguardLocked;
            this.powerSaveMode = powerSaveMode;
            this.isPreview = isPreview;
            this.pauseOnLockScreen = pauseOnLockScreen;
            this.pauseInBatterySaver = pauseInBatterySaver;
            this.userMuted = userMuted;
            this.configuredMaxFps = configuredMaxFps;
            this.wallpaperType = (wallpaperType == null || wallpaperType.trim().isEmpty())
                    ? SceneConfig.TYPE_VIDEO
                    : SceneConfig.normalizeType(wallpaperType);
            this.displayMaxHz = displayMaxHz;
            this.thermalStatus = Math.max(THERMAL_NONE, thermalStatus);
            this.lowEnd = lowEnd;
            this.batteryThermalHot = batteryThermalHot;
            this.lowBattery = lowBattery;
            this.keepFrameRate = keepFrameRate;
        }
    }

    static final class Decision {
        final boolean shouldPlay;
        final boolean allowAudio;
        final int effectiveMaxFps;
        final int surfaceVoteFps;

        Decision(boolean shouldPlay, boolean allowAudio, int effectiveMaxFps, int surfaceVoteFps) {
            this.shouldPlay = shouldPlay;
            this.allowAudio = allowAudio;
            this.effectiveMaxFps = effectiveMaxFps;
            this.surfaceVoteFps = surfaceVoteFps;
        }
    }

    private VideoWallpaperPlaybackPolicy() {}

    static int resolveBackendFps(String wallpaperType, int configuredMaxFps, float displayMaxHz) {
        return resolveBackendFps(wallpaperType, configuredMaxFps, displayMaxHz, false);
    }

    static int resolveBackendFps(
            String wallpaperType, int configuredMaxFps, float displayMaxHz, boolean lowEnd) {
        return resolveBackendFps(wallpaperType, configuredMaxFps, displayMaxHz, lowEnd, false);
    }

    static int resolveBackendFps(
            String wallpaperType,
            int configuredMaxFps,
            float displayMaxHz,
            boolean lowCompute,
            boolean keepFrameRate) {
        final String normalizedType =
                (wallpaperType == null || wallpaperType.trim().isEmpty())
                        ? SceneConfig.TYPE_VIDEO
                        : SceneConfig.normalizeType(wallpaperType);
        if (SceneConfig.TYPE_VIDEO.equals(normalizedType)) {
            return VideoWallpaperState.normalizeMaxFps(configuredMaxFps);
        }
        if (configuredMaxFps > 0) {
            return SceneConfig.clampFps(configuredMaxFps);
        }
        final boolean capAutoToLowDefault = lowCompute && !keepFrameRate;
        final int defaultCap = capAutoToLowDefault
                ? DevicePerformanceProfile.LOW_END_DEFAULT_FPS
                : SceneConfig.DEFAULT_FPS;
        final int displayCap = (Float.isFinite(displayMaxHz) && displayMaxHz >= 30.0f)
                ? Math.round(displayMaxHz)
                : defaultCap;
        return SceneConfig.clampFps(
                capAutoToLowDefault ? Math.min(displayCap, defaultCap) : displayCap);
    }

    /**
     * Evaluates battery-temperature thermal state with hysteresis (in tenths of degrees Celsius)
     * as a vendor-independent fallback when OEM ThermalHAL keeps reporting {@code THERMAL_NONE}.
     */
    static boolean isBatteryThermalHot(
            boolean currentlyHot,
            int batteryTempTenthsC,
            boolean charging,
            boolean lowCompute) {
        if (batteryTempTenthsC <= 0) {
            return false;
        }
        final int baseTrigger = lowCompute
                ? DevicePerformanceProfile.LOW_COMPUTE_BATTERY_TEMP_TRIGGER_TENTHS_C
                : DevicePerformanceProfile.STANDARD_BATTERY_TEMP_TRIGGER_TENTHS_C;
        final int trigger = baseTrigger
                + (charging ? DevicePerformanceProfile.CHARGING_BATTERY_TEMP_OFFSET_TENTHS_C : 0);
        if (currentlyHot) {
            return batteryTempTenthsC
                    > trigger - DevicePerformanceProfile.BATTERY_TEMP_HYSTERESIS_TENTHS_C;
        }
        return batteryTempTenthsC >= trigger;
    }

    static boolean isLowBatteryCondition(int batteryPercent, boolean charging) {
        return !charging
                && batteryPercent >= 0
                && batteryPercent <= LOW_BATTERY_THRESHOLD_PERCENT;
    }

    static boolean shouldThrottleFps(
            int thermalStatus,
            boolean lowCompute,
            boolean batteryThermalHot,
            boolean lowBattery) {
        return thermalStatus >= THERMAL_MODERATE
                || (lowCompute && thermalStatus >= THERMAL_LIGHT)
                || batteryThermalHot
                || lowBattery;
    }

    static boolean shouldAllowParallaxRateBoost(
            boolean lowCompute,
            boolean powerSaveMode,
            int thermalStatus,
            boolean batteryThermalHot,
            boolean lowBattery,
            boolean keepFrameRate) {
        if (keepFrameRate) {
            return true;
        }
        if (lowCompute || powerSaveMode) {
            return false;
        }
        return !shouldThrottleFps(thermalStatus, false, batteryThermalHot, lowBattery);
    }

    static int applyThermalFpsCap(int baseFps, int thermalStatus) {
        return applyThermalFpsCap(baseFps, thermalStatus, false, false, false, false);
    }

    static int applyThermalFpsCap(int baseFps, int thermalStatus, boolean lowEnd) {
        return applyThermalFpsCap(baseFps, thermalStatus, lowEnd, false, false, false);
    }

    /**
     * Caps FPS above {@link #THERMAL_FLOOR_FPS} (30 fps) under thermal stress or low battery
     * while guaranteeing at least 30 fps even under extreme overheating or low battery, and
     * bypassing throttling entirely when {@code keepFrameRate} is enabled.
     */
    static int applyThermalFpsCap(
            int baseFps,
            int thermalStatus,
            boolean lowCompute,
            boolean batteryThermalHot,
            boolean lowBattery,
            boolean keepFrameRate) {
        if (keepFrameRate) {
            return baseFps;
        }
        if (!shouldThrottleFps(thermalStatus, lowCompute, batteryThermalHot, lowBattery)) {
            return baseFps;
        }
        if (baseFps <= 0) {
            return THERMAL_FLOOR_FPS;
        }
        return Math.min(baseFps, THERMAL_FLOOR_FPS);
    }

    static Decision evaluate(Inputs in) {
        final boolean baseReady =
                in.hasVideo && in.visible && in.surfaceReady && in.screenInteractive;
        final boolean blockedByLock =
                !in.isPreview && in.pauseOnLockScreen && in.keyguardLocked;
        final boolean blockedByPowerSave =
                !in.isPreview && in.pauseInBatterySaver && in.powerSaveMode;
        final boolean shouldPlay = baseReady && !blockedByLock && !blockedByPowerSave;
        final boolean allowAudio = shouldPlay && !in.userMuted && !in.keyguardLocked;
        final int baseFps = !shouldPlay
                ? 0
                : resolveBackendFps(
                        in.wallpaperType,
                        in.configuredMaxFps,
                        in.displayMaxHz,
                        in.lowEnd,
                        in.keepFrameRate);
        final int effectiveMaxFps = (!shouldPlay || in.isPreview)
                ? baseFps
                : applyThermalFpsCap(
                        baseFps,
                        in.thermalStatus,
                        in.lowEnd,
                        in.batteryThermalHot,
                        in.lowBattery,
                        in.keepFrameRate);
        final int voteTarget =
                (SceneConfig.TYPE_VIDEO.equals(in.wallpaperType) && effectiveMaxFps <= 0)
                        ? SceneConfig.DEFAULT_FPS
                        : effectiveMaxFps;
        final int surfaceVoteFps = SurfaceFrameRate.wallpaperVoteFps(!shouldPlay, voteTarget);
        return new Decision(shouldPlay, allowAudio, effectiveMaxFps, surfaceVoteFps);
    }

    static float computeParallaxX(
            boolean enabled, boolean isPreview, float xOffset, float xOffsetStep) {
        return computeParallaxX(enabled, isPreview, xOffset, xOffsetStep, false);
    }

    static float computeParallaxX(
            boolean enabled,
            boolean isPreview,
            float xOffset,
            float xOffsetStep,
            boolean scrollMovementObserved) {
        if (!enabled || isPreview || !Float.isFinite(xOffset)) {
            return 0.5f;
        }
        final boolean hasValidMultiPageStep =
                Float.isFinite(xOffsetStep) && xOffsetStep > 0.0f && xOffsetStep < 1.0f;
        if (!hasValidMultiPageStep && !scrollMovementObserved) {
            return 0.5f;
        }
        return Math.max(0.0f, Math.min(1.0f, xOffset));
    }

    static long nextRecoveryDelayMs(int consecutiveFailures) {
        if (consecutiveFailures < 0 || consecutiveFailures >= RECOVERY_BACKOFF_MS.length) {
            return -1L;
        }
        return RECOVERY_BACKOFF_MS[consecutiveFailures];
    }
}
