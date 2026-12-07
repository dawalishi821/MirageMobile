package cn.mirage.scene;

/**
 * Common playback, audio, motion, touch, and lifecycle contract shared across the
 * {@code scene}, {@code video}, and {@code web} wallpaper backends.
 */
interface WallpaperBackend {
    String getType();

    boolean isRunning();

    void setPaused(boolean paused);

    void setFps(int fps);

    void setMuted(boolean muted);

    void setVolume(float volume);

    void setPosition(float panX, float panY);

    default void setViewport(float zoom, float panX, float panY) {
        setPosition(panX, panY);
    }

    default float getContentAspect() {
        return 0.0f;
    }

    default boolean allowsVerticalCrop() {
        return true;
    }

    default boolean fillsViewportWhenAspectUnknown() {
        return false;
    }

    default void setFillMode(int fillMode) {
    }

    default boolean supportsTouch() {
        return false;
    }

    default void dispatchTouch(int action, float x01, float y01) {
    }

    default void setAudioSpectrumEnabled(boolean enabled) {
    }

    default boolean wantsAudioSpectrum() {
        return true;
    }

    default void pushAudioSpectrum(float[] left64, float[] right64) {
    }

    default void trimMemory(boolean aggressive) {
    }

    /**
     * Returns whether this backend is currently emitting audible audio to Android's mixer,
     * used to keep {@link SceneAudioFocus} from ducking or yielding to its own playback.
     */
    boolean isEmittingAudio(boolean effectiveMuted);

    default int activeAudioStreamCount(boolean effectiveMuted) {
        return isEmittingAudio(effectiveMuted) ? 1 : 0;
    }

    void onSurfaceDestroyed();

    /**
     * Releases memory while the engine is hidden under system memory pressure.
     *
     * @param aggressive {@code true} under {@code TRIM_MEMORY_MODERATE}/{@code COMPLETE}
     *                   pressure where even heavyweight WebView renderers should be torn down.
     * @return {@code true} if the backend was fully released and should be discarded.
     */
    boolean onHiddenTrimMemory(boolean aggressive);

    void release();
}
