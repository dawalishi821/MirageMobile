package cn.mirage.scene;

/**
 * Pure state machine governing Android audio-focus etiquette for scene preview and wallpaper playback.
 */
final class SceneAudioFocusPolicy {
    static final int AUDIOFOCUS_GAIN                    = 1;
    static final int AUDIOFOCUS_LOSS                    = -1;
    static final int AUDIOFOCUS_LOSS_TRANSIENT          = -2;
    static final int AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK = -3;

    static final int AUDIOFOCUS_REQUEST_FAILED  = 0;
    static final int AUDIOFOCUS_REQUEST_GRANTED = 1;
    static final int AUDIOFOCUS_REQUEST_DELAYED = 2;

    static final float DUCK_VOLUME_FACTOR          = 0.25f;
    static final int   MAX_PERMANENT_LOSS_RECOVERIES = 2;

    enum FocusState {
        NONE,
        GAINED,
        DUCKED,
        LOST_TRANSIENT,
        LOST_PERMANENT,
        YIELDED_TO_EXISTING_MUSIC
    }

    static final class Decision {
        final boolean requestFocus;
        final boolean abandonFocus;
        final boolean effectiveMuted;
        final float   effectiveVolume;

        Decision(boolean requestFocus, boolean abandonFocus, boolean effectiveMuted, float effectiveVolume) {
            this.requestFocus = requestFocus;
            this.abandonFocus = abandonFocus;
            this.effectiveMuted = effectiveMuted;
            this.effectiveVolume = effectiveVolume;
        }
    }

    private final boolean respectExistingMusic;
    private FocusState    focusState              = FocusState.NONE;
    private boolean       holdingFocus            = false;
    private boolean       externalFocusManaged    = false;
    private boolean       mutedByNoisy            = false;
    private int           permanentLossRecoveries = 0;

    SceneAudioFocusPolicy(boolean respectExistingMusic) {
        this.respectExistingMusic = respectExistingMusic;
    }

    FocusState getFocusState() {
        return focusState;
    }

    boolean isHoldingFocus() {
        return holdingFocus;
    }

    boolean isExternalFocusManaged() {
        return externalFocusManaged;
    }

    void resetLossState() {
        if (focusState == FocusState.LOST_PERMANENT) {
            focusState = FocusState.NONE;
            mutedByNoisy = false;
            permanentLossRecoveries = 0;
        }
    }

    boolean shouldMonitorExternalPlayback(boolean userMuted, boolean engineActive) {
        if (userMuted || !engineActive) {
            return false;
        }
        return focusState == FocusState.YIELDED_TO_EXISTING_MUSIC
                || (focusState == FocusState.LOST_PERMANENT
                        && !mutedByNoisy
                        && permanentLossRecoveries < MAX_PERMANENT_LOSS_RECOVERIES);
    }

    /**
     * When audio focus is managed externally (WebView), the policy does not hold a native
     * AudioFocusRequest and therefore does not receive {@code AUDIOFOCUS_LOSS} callbacks.
     * Monitor playback configurations while {@link FocusState#GAINED} so starting another
     * media app still yields the web wallpaper.
     */
    boolean shouldMonitorExternalTakeover(boolean userMuted, boolean engineActive) {
        return respectExistingMusic
                && externalFocusManaged
                && !userMuted
                && engineActive
                && focusState == FocusState.GAINED;
    }

    Decision onExternalPlaybackDetected(boolean userMuted, float userVolume, boolean engineActive) {
        final float cleanVol = SceneConfig.clampVolume(userVolume);
        if (userMuted || !engineActive) {
            return evaluate(userMuted, userVolume, engineActive, true);
        }
        if (shouldMonitorExternalTakeover(userMuted, engineActive)) {
            final boolean needAbandon = holdingFocus;
            holdingFocus = false;
            focusState = FocusState.YIELDED_TO_EXISTING_MUSIC;
            return new Decision(false, needAbandon, true, cleanVol);
        }
        return currentAudio(cleanVol);
    }

    Decision setExternalFocusManaged(boolean managed, float userVolume) {
        final float cleanVol = SceneConfig.clampVolume(userVolume);
        if (this.externalFocusManaged == managed) {
            return currentAudio(cleanVol);
        }
        this.externalFocusManaged = managed;
        final boolean needAbandon = holdingFocus;
        holdingFocus = false;
        focusState = FocusState.NONE;
        mutedByNoisy = false;
        permanentLossRecoveries = 0;
        return new Decision(false, needAbandon, true, cleanVol);
    }

    Decision evaluate(
            boolean userMuted, float userVolume, boolean engineActive, boolean existingMusicActive) {
        final float cleanVol = SceneConfig.clampVolume(userVolume);
        if (userMuted || !engineActive) {
            final boolean needAbandon = holdingFocus;
            holdingFocus = false;
            if (userMuted) {
                focusState = FocusState.NONE;
                mutedByNoisy = false;
                permanentLossRecoveries = 0;
            } else if (!mutedByNoisy) {
                focusState = FocusState.NONE;
                permanentLossRecoveries = 0;
            }
            return new Decision(false, needAbandon, true, cleanVol);
        }

        if (respectExistingMusic
                && existingMusicActive
                && (focusState == FocusState.NONE
                        || focusState == FocusState.YIELDED_TO_EXISTING_MUSIC)) {
            final boolean needAbandon = holdingFocus;
            holdingFocus = false;
            focusState = FocusState.YIELDED_TO_EXISTING_MUSIC;
            return new Decision(false, needAbandon, true, cleanVol);
        }

        if (focusState == FocusState.NONE || focusState == FocusState.YIELDED_TO_EXISTING_MUSIC) {
            if (externalFocusManaged) {
                focusState = FocusState.GAINED;
                mutedByNoisy = false;
                return new Decision(false, false, false, cleanVol);
            }
            return new Decision(true, false, true, cleanVol);
        }
        return currentAudio(cleanVol);
    }

    Decision onExternalPlaybackIdle(
            boolean userMuted, float userVolume, boolean engineActive, boolean existingMusicActive) {
        final float cleanVol = SceneConfig.clampVolume(userVolume);
        if (userMuted || !engineActive) {
            return evaluate(userMuted, userVolume, engineActive, existingMusicActive);
        }
        if (existingMusicActive) {
            return currentAudio(cleanVol);
        }
        if (focusState == FocusState.YIELDED_TO_EXISTING_MUSIC) {
            if (externalFocusManaged) {
                focusState = FocusState.GAINED;
                mutedByNoisy = false;
                return new Decision(false, false, false, cleanVol);
            }
            return new Decision(true, false, true, cleanVol);
        }
        if (focusState == FocusState.LOST_PERMANENT
                && !mutedByNoisy
                && permanentLossRecoveries < MAX_PERMANENT_LOSS_RECOVERIES) {
            permanentLossRecoveries++;
            if (externalFocusManaged) {
                focusState = FocusState.GAINED;
                return new Decision(false, false, false, cleanVol);
            }
            return new Decision(true, false, true, cleanVol);
        }
        return currentAudio(cleanVol);
    }

    Decision onFocusRequestResult(int result, boolean userMuted, float userVolume, boolean engineActive) {
        final float cleanVol = SceneConfig.clampVolume(userVolume);
        if (userMuted || !engineActive) {
            final boolean needAbandon = result == AUDIOFOCUS_REQUEST_GRANTED
                    || result == AUDIOFOCUS_REQUEST_DELAYED
                    || holdingFocus;
            holdingFocus = false;
            focusState = FocusState.NONE;
            mutedByNoisy = false;
            permanentLossRecoveries = 0;
            return new Decision(false, needAbandon, true, cleanVol);
        }
        if (result == AUDIOFOCUS_REQUEST_GRANTED) {
            holdingFocus = true;
            focusState = FocusState.GAINED;
            mutedByNoisy = false;
            return new Decision(false, false, false, cleanVol);
        }
        if (result == AUDIOFOCUS_REQUEST_DELAYED) {
            holdingFocus = true;
            focusState = FocusState.LOST_TRANSIENT;
            return new Decision(false, false, true, cleanVol);
        }
        holdingFocus = false;
        focusState = FocusState.LOST_PERMANENT;
        return new Decision(false, false, true, cleanVol);
    }

    Decision onFocusChange(
            int focusChange, boolean userMuted, float userVolume, boolean engineActive) {
        final float cleanVol = SceneConfig.clampVolume(userVolume);
        if (userMuted || !engineActive) {
            final boolean needAbandon = holdingFocus;
            holdingFocus = false;
            if (userMuted) {
                focusState = FocusState.NONE;
                mutedByNoisy = false;
                permanentLossRecoveries = 0;
            } else if (!mutedByNoisy) {
                focusState = FocusState.NONE;
                permanentLossRecoveries = 0;
            }
            return new Decision(false, needAbandon, true, cleanVol);
        }
        switch (focusChange) {
        case AUDIOFOCUS_GAIN:
            holdingFocus = true;
            focusState = FocusState.GAINED;
            mutedByNoisy = false;
            return new Decision(false, false, false, cleanVol);
        case AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
            focusState = FocusState.DUCKED;
            return new Decision(false, false, false, SceneConfig.clampVolume(cleanVol * DUCK_VOLUME_FACTOR));
        case AUDIOFOCUS_LOSS_TRANSIENT:
            focusState = FocusState.LOST_TRANSIENT;
            return new Decision(false, false, true, cleanVol);
        case AUDIOFOCUS_LOSS:
        default:
            final boolean needAbandon = holdingFocus;
            holdingFocus = false;
            focusState = FocusState.LOST_PERMANENT;
            return new Decision(false, needAbandon, true, cleanVol);
        }
    }

    Decision onBecomingNoisy(boolean userMuted, float userVolume, boolean engineActive) {
        final float cleanVol = SceneConfig.clampVolume(userVolume);
        final boolean needAbandon = holdingFocus;
        holdingFocus = false;
        if (userMuted || !engineActive) {
            mutedByNoisy = false;
            permanentLossRecoveries = 0;
            focusState = FocusState.NONE;
        } else {
            mutedByNoisy = true;
            focusState = FocusState.LOST_PERMANENT;
        }
        return new Decision(false, needAbandon, true, cleanVol);
    }

    private Decision currentAudio(float cleanVol) {
        switch (focusState) {
        case GAINED:
            return new Decision(false, false, false, cleanVol);
        case DUCKED:
            return new Decision(
                    false, false, false, SceneConfig.clampVolume(cleanVol * DUCK_VOLUME_FACTOR));
        case LOST_TRANSIENT:
        case LOST_PERMANENT:
        case YIELDED_TO_EXISTING_MUSIC:
        case NONE:
        default:
            return new Decision(false, false, true, cleanVol);
        }
    }
}
