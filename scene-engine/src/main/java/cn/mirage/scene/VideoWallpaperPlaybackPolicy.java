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

    static final int THERMAL_MODERATE_MAX_FPS = 30;
    static final int THERMAL_SEVERE_MAX_FPS = 20;
    static final int THERMAL_CRITICAL_MAX_FPS = 15;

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
        final int displayCap = (Float.isFinite(displayMaxHz) && displayMaxHz >= 30.0f)
                ? Math.round(displayMaxHz)
                : SceneConfig.DEFAULT_FPS;
        return SceneConfig.clampFps(displayCap);
    }

    static int applyThermalFpsCap(int baseFps, int thermalStatus) {
        final int thermalCap;
        if (thermalStatus >= THERMAL_CRITICAL) {
            thermalCap = THERMAL_CRITICAL_MAX_FPS;
        } else if (thermalStatus >= THERMAL_SEVERE) {
            thermalCap = THERMAL_SEVERE_MAX_FPS;
        } else if (thermalStatus >= THERMAL_MODERATE) {
            thermalCap = THERMAL_MODERATE_MAX_FPS;
        } else {
            return baseFps;
        }
        if (baseFps <= 0) {
            return thermalCap;
        }
        return Math.min(baseFps, thermalCap);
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
                : resolveBackendFps(in.wallpaperType, in.configuredMaxFps, in.displayMaxHz);
        final int effectiveMaxFps = (!shouldPlay || in.isPreview)
                ? baseFps
                : applyThermalFpsCap(baseFps, in.thermalStatus);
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
