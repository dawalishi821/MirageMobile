package cn.mirage.scene;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

/**
 * Android {@link AudioManager} adapter applying {@link SceneAudioFocusPolicy} on the main thread.
 */
final class SceneAudioFocus {
    private static final String TAG                       = "MirageScene";
    private static final long   YIELD_RECHECK_DELAY_MS    = 400L;
    private static final long   LOSS_RECHECK_DELAY_MS     = 1500L;
    private static final long   TAIL_RECHECK_DELAY_MS     = 450L;
    private static final long   OWN_TEARDOWN_GRACE_MS     = 1200L;
    private static final long   OWN_UNMUTE_GRACE_MS       = 1800L;
    private static final long   EXTERNAL_TAKEOVER_CONFIRM_MS = 600L;
    private static final int    MAX_TAIL_RECHECKS         = 4;

    interface Listener {
        void onEffectiveAudioChanged(boolean muted, float volume);
    }

    interface ActiveMediaCounter {
        int activeMediaPlayerCount();
    }

    private final Context               appContext;
    private final AudioManager          audioManager;
    private final Handler               mainHandler = new Handler(Looper.getMainLooper());
    private final SceneAudioFocusPolicy policy;
    private final ActiveMediaCounter    activeMediaCounter;
    private final Listener              listener;
    private final boolean               respectExistingMusic;

    private final AudioManager.OnAudioFocusChangeListener focusChangeListener =
            focusChange -> mainHandler.post(() -> handleFocusChange(focusChange));
    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                mainHandler.post(SceneAudioFocus.this::handleBecomingNoisy);
            }
        }
    };
    private final Runnable recheckRunnable = this::recheckExternalPlayback;
    private final Runnable takeoverConfirmRunnable = this::confirmExternalTakeover;

    private AudioFocusRequest                  focusRequest;
    private AudioManager.AudioPlaybackCallback playbackCallback;
    private boolean                            playbackCallbackRegistered = false;
    private int                                tailRecheckCount           = 0;
    private boolean                            noisyReceiverRegistered    = false;
    private boolean                            userMuted                  = SceneConfig.DEFAULT_MUTED;
    private float                              userVolume                 = SceneConfig.DEFAULT_VOLUME;
    private boolean                            engineActive               = false;
    private boolean                            effectiveMuted             = true;
    private float                              effectiveVolume            = SceneConfig.DEFAULT_VOLUME;
    private long                               lastMutedTransitionMs      = 0L;
    private long                               lastUnmutedTransitionMs    = 0L;
    private boolean                            released                   = false;

    SceneAudioFocus(
            Context context,
            boolean respectExistingMusic,
            ActiveMediaCounter activeMediaCounter,
            Listener listener) {
        final Context rawAppCtx = context != null ? context.getApplicationContext() : null;
        this.appContext = rawAppCtx != null ? rawAppCtx : context;
        this.audioManager = this.appContext != null
                ? (AudioManager) this.appContext.getSystemService(Context.AUDIO_SERVICE)
                : null;
        this.respectExistingMusic = respectExistingMusic;
        this.policy = new SceneAudioFocusPolicy(respectExistingMusic);
        this.activeMediaCounter = activeMediaCounter;
        this.listener = listener;
    }

    void setExternalFocusManaged(boolean externalFocusManaged) {
        if (released) {
            return;
        }
        mainHandler.removeCallbacks(takeoverConfirmRunnable);
        final SceneAudioFocusPolicy.Decision decision =
                policy.setExternalFocusManaged(externalFocusManaged, userVolume);
        if (decision.abandonFocus) {
            abandonFocusInternal();
        }
        applyOutput(decision.effectiveMuted, decision.effectiveVolume, true);
        updatePlaybackMonitor();
    }

    void update(boolean muted, float volume, boolean active) {
        if (released) {
            return;
        }
        userMuted = muted;
        userVolume = SceneConfig.clampVolume(volume);
        engineActive = active;

        if (audioManager == null) {
            final boolean outMuted = userMuted || !engineActive;
            applyOutput(outMuted, userVolume, false);
            return;
        }

        final boolean wantAudio = !userMuted && engineActive;
        final boolean musicActive = wantAudio && respectExistingMusic && isOtherMusicActive();
        SceneAudioFocusPolicy.Decision decision =
                policy.evaluate(userMuted, userVolume, engineActive, musicActive);
        if (decision.abandonFocus) {
            abandonFocusInternal();
        }
        if (decision.requestFocus) {
            final int reqResult = requestFocusInternal();
            decision = policy.onFocusRequestResult(reqResult, userMuted, userVolume, engineActive);
            if (decision.abandonFocus) {
                abandonFocusInternal();
            }
        }
        applyOutput(decision.effectiveMuted, decision.effectiveVolume, true);
        scheduleRecheckIfNeeded();
    }

    boolean isEffectiveMuted() {
        return effectiveMuted;
    }

    float getEffectiveVolume() {
        return effectiveVolume;
    }

    void release() {
        released = true;
        userMuted = true;
        engineActive = false;
        mainHandler.removeCallbacksAndMessages(null);
        abandonFocusInternal();
        focusRequest = null;
        effectiveMuted = true;
        updateNoisyReceiverRegistration();
        updatePlaybackMonitor();
        playbackCallback = null;
    }

    private void handleBecomingNoisy() {
        if (released) {
            return;
        }
        mainHandler.removeCallbacks(takeoverConfirmRunnable);
        final SceneAudioFocusPolicy.Decision decision =
                policy.onBecomingNoisy(userMuted, userVolume, engineActive);
        if (decision.abandonFocus) {
            abandonFocusInternal();
        }
        applyOutput(decision.effectiveMuted, decision.effectiveVolume, true);
        updatePlaybackMonitor();
    }

    private void handleFocusChange(int focusChange) {
        if (released) {
            return;
        }
        mainHandler.removeCallbacks(takeoverConfirmRunnable);
        final SceneAudioFocusPolicy.Decision decision =
                policy.onFocusChange(focusChange, userMuted, userVolume, engineActive);
        if (decision.abandonFocus) {
            abandonFocusInternal();
        }
        applyOutput(decision.effectiveMuted, decision.effectiveVolume, true);
        scheduleRecheckIfNeeded();
    }

    private void handlePlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
        if (released) {
            updatePlaybackMonitor();
            return;
        }
        if (policy.shouldMonitorExternalTakeover(userMuted, engineActive)) {
            final int ownActive = activeMediaCounter != null
                    ? Math.max(0, activeMediaCounter.activeMediaPlayerCount())
                    : 0;
            final int activeMedia = configs != null
                    ? countMediaPlayersInConfigs(configs)
                    : countActiveMediaPlayers();
            if (activeMedia <= ownActive) {
                mainHandler.removeCallbacks(takeoverConfirmRunnable);
                return;
            }
            long delayMs = EXTERNAL_TAKEOVER_CONFIRM_MS;
            if (lastUnmutedTransitionMs > 0L && activeMedia <= Math.max(1, ownActive)) {
                final long sinceUnmute =
                        Math.max(0L, SystemClock.elapsedRealtime() - lastUnmutedTransitionMs);
                if (sinceUnmute < OWN_UNMUTE_GRACE_MS) {
                    delayMs = Math.max(delayMs, OWN_UNMUTE_GRACE_MS - sinceUnmute);
                }
            }
            mainHandler.removeCallbacks(takeoverConfirmRunnable);
            mainHandler.postDelayed(takeoverConfirmRunnable, delayMs);
            return;
        }
        if (!policy.shouldMonitorExternalPlayback(userMuted, engineActive)) {
            updatePlaybackMonitor();
            return;
        }
        tailRecheckCount = 0;
        mainHandler.removeCallbacks(recheckRunnable);
        mainHandler.postDelayed(recheckRunnable, currentRecheckDelayMs());
    }

    private void confirmExternalTakeover() {
        if (released || !policy.shouldMonitorExternalTakeover(userMuted, engineActive)) {
            return;
        }
        final int ownActive = activeMediaCounter != null
                ? Math.max(0, activeMediaCounter.activeMediaPlayerCount())
                : 0;
        final int activeMedia = countActiveMediaPlayers();
        final boolean systemMusic = audioManager != null && audioManager.isMusicActive();
        if (!shouldYieldExternalTakeover(activeMedia, ownActive, systemMusic)) {
            return;
        }
        final SceneAudioFocusPolicy.Decision decision =
                policy.onExternalPlaybackDetected(userMuted, userVolume, engineActive);
        if (decision.abandonFocus) {
            abandonFocusInternal();
        }
        applyOutput(decision.effectiveMuted, decision.effectiveVolume, true);
        scheduleRecheckIfNeeded();
    }

    private void recheckExternalPlayback() {
        if (released || !policy.shouldMonitorExternalPlayback(userMuted, engineActive)) {
            updatePlaybackMonitor();
            return;
        }
        final int ownActive = activeMediaCounter != null
                ? Math.max(0, activeMediaCounter.activeMediaPlayerCount())
                : 0;
        final int activeMedia = countActiveMediaPlayers();
        final boolean otherActive = isOtherMusicActive(activeMedia, ownActive);
        if (otherActive) {
            final boolean withinTeardownGrace =
                    lastMutedTransitionMs > 0L
                            && SystemClock.elapsedRealtime() - lastMutedTransitionMs < OWN_TEARDOWN_GRACE_MS
                            && activeMedia <= ownActive + 1;
            if ((activeMedia <= ownActive || withinTeardownGrace)
                    && tailRecheckCount < MAX_TAIL_RECHECKS) {
                tailRecheckCount++;
                mainHandler.postDelayed(recheckRunnable, TAIL_RECHECK_DELAY_MS);
            }
            return;
        }
        SceneAudioFocusPolicy.Decision decision =
                policy.onExternalPlaybackIdle(userMuted, userVolume, engineActive, false);
        if (decision.abandonFocus) {
            abandonFocusInternal();
        }
        if (decision.requestFocus) {
            final int reqResult = requestFocusInternal();
            decision = policy.onFocusRequestResult(reqResult, userMuted, userVolume, engineActive);
            if (decision.abandonFocus) {
                abandonFocusInternal();
            }
        }
        applyOutput(decision.effectiveMuted, decision.effectiveVolume, true);
        updatePlaybackMonitor();
    }

    private void scheduleRecheckIfNeeded() {
        updatePlaybackMonitor();
        if (released || !policy.shouldMonitorExternalPlayback(userMuted, engineActive)) {
            return;
        }
        tailRecheckCount = 0;
        mainHandler.removeCallbacks(recheckRunnable);
        mainHandler.postDelayed(recheckRunnable, currentRecheckDelayMs());
    }

    private long currentRecheckDelayMs() {
        return policy.getFocusState() == SceneAudioFocusPolicy.FocusState.LOST_PERMANENT
                ? LOSS_RECHECK_DELAY_MS
                : YIELD_RECHECK_DELAY_MS;
    }

    private void updatePlaybackMonitor() {
        final boolean needMonitor = !released
                && audioManager != null
                && (policy.shouldMonitorExternalPlayback(userMuted, engineActive)
                        || policy.shouldMonitorExternalTakeover(userMuted, engineActive));
        if (!needMonitor) {
            mainHandler.removeCallbacks(recheckRunnable);
            mainHandler.removeCallbacks(takeoverConfirmRunnable);
            tailRecheckCount = 0;
            if (playbackCallbackRegistered && audioManager != null && playbackCallback != null) {
                playbackCallbackRegistered = false;
                try {
                    audioManager.unregisterAudioPlaybackCallback(playbackCallback);
                } catch (RuntimeException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            return;
        }
        if (!policy.shouldMonitorExternalPlayback(userMuted, engineActive)) {
            mainHandler.removeCallbacks(recheckRunnable);
            tailRecheckCount = 0;
        }
        if (!policy.shouldMonitorExternalTakeover(userMuted, engineActive)) {
            mainHandler.removeCallbacks(takeoverConfirmRunnable);
        }
        if (playbackCallback == null) {
            playbackCallback = new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                    final List<AudioPlaybackConfiguration> snapshot =
                            configs != null ? new ArrayList<>(configs) : null;
                    if (Looper.myLooper() == mainHandler.getLooper()) {
                        handlePlaybackConfigChanged(snapshot);
                    } else {
                        mainHandler.post(() -> handlePlaybackConfigChanged(snapshot));
                    }
                }
            };
        }
        if (!playbackCallbackRegistered) {
            try {
                audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler);
                playbackCallbackRegistered = true;
            } catch (RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
        }
    }

    private int countActiveMediaPlayers() {
        if (audioManager == null) {
            return 0;
        }
        try {
            return countMediaPlayersInConfigs(audioManager.getActivePlaybackConfigurations());
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private static int countMediaPlayersInConfigs(List<AudioPlaybackConfiguration> configs) {
        if (configs == null || configs.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (AudioPlaybackConfiguration cfg : configs) {
            if (cfg == null) {
                continue;
            }
            final AudioAttributes attrs = cfg.getAudioAttributes();
            if (attrs == null) {
                continue;
            }
            final int usage = attrs.getUsage();
            if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME) {
                count++;
            }
        }
        return count;
    }

    private boolean isOtherMusicActive() {
        if (audioManager == null || policy.isHoldingFocus()) {
            return false;
        }
        final int ownActive = activeMediaCounter != null
                ? Math.max(0, activeMediaCounter.activeMediaPlayerCount())
                : 0;
        final int activeMedia = countActiveMediaPlayers();
        return isOtherMusicActive(activeMedia, ownActive);
    }

    private boolean isOtherMusicActive(int activeMedia, int ownActive) {
        if (audioManager == null || policy.isHoldingFocus()) {
            return false;
        }
        return detectOtherMusicActiveDuringRecovery(
                policy.isExternalFocusManaged(),
                activeMedia,
                ownActive,
                audioManager.isMusicActive());
    }

    static boolean shouldYieldExternalTakeover(
            int activeMedia, int ownActive, boolean systemMusicActive) {
        return activeMedia > ownActive && systemMusicActive;
    }

    static boolean detectOtherMusicActiveDuringRecovery(
            boolean externalFocusManaged,
            int activeMedia,
            int ownActive,
            boolean systemMusicActive) {
        if (externalFocusManaged && activeMedia <= Math.max(1, ownActive) && !systemMusicActive) {
            return false;
        }
        return detectOtherMusicActive(activeMedia, ownActive, systemMusicActive);
    }

    static boolean detectOtherMusicActive(int activeMedia, int ownActive, boolean systemMusicActive) {
        if (activeMedia > ownActive) {
            return true;
        }
        if (ownActive > 0 && activeMedia > 0) {
            return false;
        }
        return systemMusicActive;
    }

    private int requestFocusInternal() {
        if (audioManager == null) {
            return AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        }
        if (focusRequest == null) {
            final AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
                    .build();
        }
        try {
            return audioManager.requestAudioFocus(focusRequest);
        } catch (RuntimeException ignored) {
            return AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        }
    }

    private void abandonFocusInternal() {
        if (audioManager != null && focusRequest != null) {
            try {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }

    private void applyOutput(boolean muted, float volume, boolean notify) {
        final boolean changed = (muted != effectiveMuted)
                || Float.compare(volume, effectiveVolume) != 0;
        if (!effectiveMuted && muted) {
            lastMutedTransitionMs = SystemClock.elapsedRealtime();
        } else if (effectiveMuted && !muted) {
            lastUnmutedTransitionMs = SystemClock.elapsedRealtime();
        }
        effectiveMuted = muted;
        effectiveVolume = volume;
        if (changed) {
            Log.i(TAG, "audio effectiveMuted=" + muted + " vol=" + volume
                    + " state=" + policy.getFocusState());
        }
        updateNoisyReceiverRegistration();
        if (notify && changed && listener != null) {
            listener.onEffectiveAudioChanged(muted, volume);
        }
    }

    private void updateNoisyReceiverRegistration() {
        if (appContext == null) {
            return;
        }
        if (!released && !effectiveMuted) {
            if (!noisyReceiverRegistered) {
                final IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
                try {
                    ContextCompat.registerReceiver(
                            appContext, noisyReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
                    noisyReceiverRegistered = true;
                } catch (RuntimeException e) {
                    Log.w(TAG, "Failed to register ACTION_AUDIO_BECOMING_NOISY receiver: " + e.getMessage());
                    noisyReceiverRegistered = false;
                }
            }
        } else if (noisyReceiverRegistered) {
            noisyReceiverRegistered = false;
            try {
                appContext.unregisterReceiver(noisyReceiver);
            } catch (IllegalArgumentException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
    }
}
