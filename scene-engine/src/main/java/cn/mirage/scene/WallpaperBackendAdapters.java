package cn.mirage.scene;

import android.view.Surface;

import java.util.function.BooleanSupplier;

/**
 * Factory for {@link WallpaperBackend} adapters wrapping the native Scene renderer,
 * OpenGL ES video renderer, and WebView presentation backends.
 */
final class WallpaperBackendAdapters {
    private WallpaperBackendAdapters() {}

    static WallpaperBackend forScene(SceneRendererHost<Surface> host) {
        return new WallpaperBackend() {
            @Override
            public String getType() {
                return SceneConfig.TYPE_SCENE;
            }

            @Override
            public boolean isRunning() {
                return host.isRunning();
            }

            @Override
            public void setPaused(boolean paused) {
                host.setPaused(paused);
            }

            @Override
            public void setFps(int fps) {
                host.setFps(fps);
            }

            @Override
            public void setMuted(boolean muted) {
                host.setMuted(muted);
            }

            @Override
            public void setVolume(float volume) {
                host.setVolume(volume);
            }

            @Override
            public void setPosition(float panX, float panY) {
                host.setPosition(panX, panY);
            }

            @Override
            public void setViewport(float zoom, float panX, float panY) {
                host.setViewport(zoom, panX, panY);
            }

            @Override
            public float getContentAspect() {
                return host.getContentAspect();
            }

            @Override
            public boolean allowsVerticalCrop() {
                return host.allowsVerticalCrop();
            }

            @Override
            public void setFillMode(int fillMode) {
                host.setFillMode(fillMode);
            }

            @Override
            public boolean supportsTouch() {
                return host.isRunning();
            }

            @Override
            public void dispatchTouch(int action, float x01, float y01) {
                if (host.isRunning()) {
                    host.touch(x01, y01, action);
                }
            }

            @Override
            public void setAudioSpectrumEnabled(boolean enabled) {
                host.setAudioSpectrumEnabled(enabled);
            }

            @Override
            public boolean wantsAudioSpectrum() {
                return host.usesAudioSpectrum();
            }

            @Override
            public void pushAudioSpectrum(float[] left64, float[] right64) {
                host.setAudioSpectrum(left64, right64);
            }

            @Override
            public void trimMemory(boolean aggressive) {
                host.trimMemory();
            }

            @Override
            public boolean isEmittingAudio(boolean effectiveMuted) {
                return host.isAudioOutputActive();
            }

            @Override
            public void onSurfaceDestroyed() {
                host.onSurfaceDestroyed();
            }

            @Override
            public boolean onHiddenTrimMemory(boolean aggressive) {
                // Keep Scene warm under normal backgrounding for zero-latency home return;
                // trim scratch/staging resources immediately and only tear down on severe
                // memory pressure (TRIM_MEMORY_MODERATE / COMPLETE / onLowMemory).
                host.trimMemory();
                if (aggressive) {
                    host.release();
                    return true;
                }
                return false;
            }

            @Override
            public void release() {
                host.release();
            }
        };
    }

    static WallpaperBackend forVideo(VideoWallpaperRenderer renderer, BooleanSupplier isCurrent) {
        return new WallpaperBackend() {
            @Override
            public String getType() {
                return SceneConfig.TYPE_VIDEO;
            }

            @Override
            public boolean isRunning() {
                return isCurrent.getAsBoolean() && renderer.isHealthy();
            }

            @Override
            public void setPaused(boolean paused) {
                renderer.setPaused(paused);
            }

            @Override
            public void setFps(int fps) {
                renderer.setMaxFps(fps);
            }

            @Override
            public void setMuted(boolean muted) {
                renderer.setMuted(muted);
            }

            @Override
            public void setVolume(float volume) {
                renderer.setVolume(volume);
            }

            @Override
            public void setPosition(float panX, float panY) {
                renderer.setPosition(panX, panY);
            }

            @Override
            public void setViewport(float zoom, float panX, float panY) {
                renderer.setViewport(zoom, panX, panY);
            }

            @Override
            public float getContentAspect() {
                return renderer.getContentAspect();
            }

            @Override
            public void setFillMode(int fillMode) {
                renderer.setFillMode(fillMode);
            }

            @Override
            public boolean isEmittingAudio(boolean effectiveMuted) {
                return renderer.isEmittingAudioTrack();
            }

            @Override
            public void onSurfaceDestroyed() {
                renderer.onSurfaceDestroyed();
            }

            @Override
            public boolean onHiddenTrimMemory(boolean aggressive) {
                // Preserve warm decoder/EGL during normal backgrounding for zero-latency return;
                // only reclaim decoder buffers under aggressive OS memory pressure.
                if (aggressive) {
                    renderer.trimMemoryWhenHidden();
                }
                return false;
            }

            @Override
            public void release() {
                renderer.release();
            }
        };
    }

    static WallpaperBackend forWeb(WebWallpaperPresentation presentation, BooleanSupplier isCurrent) {
        return new WallpaperBackend() {
            @Override
            public String getType() {
                return SceneConfig.TYPE_WEB;
            }

            @Override
            public boolean isRunning() {
                return isCurrent.getAsBoolean() && presentation.isLive();
            }

            @Override
            public void setPaused(boolean paused) {
                presentation.setPaused(paused);
            }

            @Override
            public void setFps(int fps) {
                presentation.setFps(fps);
            }

            @Override
            public void setMuted(boolean muted) {
                presentation.setMuted(muted);
            }

            @Override
            public void setVolume(float volume) {
                presentation.setVolume(volume);
            }

            @Override
            public void setPosition(float panX, float panY) {
                presentation.setPosition(panX, panY);
            }

            @Override
            public void setViewport(float zoom, float panX, float panY) {
                presentation.setViewport(zoom, panX, panY);
            }

            @Override
            public float getContentAspect() {
                return presentation.getContentAspect();
            }

            @Override
            public boolean fillsViewportWhenAspectUnknown() {
                return true;
            }

            @Override
            public void setFillMode(int fillMode) {
                presentation.setFillMode(fillMode);
            }

            @Override
            public boolean supportsTouch() {
                return isCurrent.getAsBoolean() && presentation.isLive();
            }

            @Override
            public void dispatchTouch(int action, float x01, float y01) {
                presentation.dispatchNormalizedTouch(action, x01, y01);
            }

            @Override
            public boolean wantsAudioSpectrum() {
                return presentation.hasAudioListener();
            }

            @Override
            public void pushAudioSpectrum(float[] left64, float[] right64) {
                presentation.pushAudioSpectrum(left64, right64);
            }

            @Override
            public void trimMemory(boolean aggressive) {
                presentation.trimMemory(aggressive);
            }

            @Override
            public boolean isEmittingAudio(boolean effectiveMuted) {
                return !effectiveMuted && presentation.isAudioActive();
            }

            @Override
            public int activeAudioStreamCount(boolean effectiveMuted) {
                return effectiveMuted ? 0 : presentation.getActiveAudioStreamCount();
            }

            @Override
            public void onSurfaceDestroyed() {
                presentation.onSurfaceDestroyed();
            }

            @Override
            public boolean onHiddenTrimMemory(boolean aggressive) {
                presentation.trimMemory(aggressive);
                if (aggressive) {
                    presentation.release();
                    return true;
                }
                return false;
            }

            @Override
            public void release() {
                presentation.release();
            }
        };
    }

    static WallpaperBackend forSceneView(SceneSurfaceView view) {
        return new WallpaperBackend() {
            @Override
            public String getType() {
                return SceneConfig.TYPE_SCENE;
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void setPaused(boolean paused) {
                view.setPaused(paused);
            }

            @Override
            public void setFps(int fps) {
                view.setFps(fps);
            }

            @Override
            public void setMuted(boolean muted) {
                view.setMuted(muted);
            }

            @Override
            public void setVolume(float volume) {
                view.setVolume(volume);
            }

            @Override
            public void setPosition(float panX, float panY) {
                view.setPosition(panX, panY);
            }

            @Override
            public void setViewport(float zoom, float panX, float panY) {
                view.setViewport(zoom, panX, panY);
            }

            @Override
            public float getContentAspect() {
                return view.getContentAspect();
            }

            @Override
            public boolean allowsVerticalCrop() {
                return view.allowsVerticalCrop();
            }

            @Override
            public void setFillMode(int fillMode) {
                view.setFillMode(fillMode);
            }

            @Override
            public boolean supportsTouch() {
                return true;
            }

            @Override
            public void dispatchTouch(int action, float x01, float y01) {
                view.touch(x01, y01, action);
            }

            @Override
            public void setAudioSpectrumEnabled(boolean enabled) {
                view.setAudioSpectrumEnabled(enabled);
            }

            @Override
            public void pushAudioSpectrum(float[] left64, float[] right64) {
                view.setAudioSpectrum(left64, right64);
            }

            @Override
            public void trimMemory(boolean aggressive) {
                view.trimMemory();
            }

            @Override
            public boolean isEmittingAudio(boolean effectiveMuted) {
                return view.isAudioOutputActive();
            }

            @Override
            public void onSurfaceDestroyed() {}

            @Override
            public boolean onHiddenTrimMemory(boolean aggressive) {
                return false;
            }

            @Override
            public void release() {
                view.release();
            }
        };
    }

    static WallpaperBackend forVideoPreview(VideoWallpaperRenderer renderer) {
        return new WallpaperBackend() {
            @Override
            public String getType() {
                return SceneConfig.TYPE_VIDEO;
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void setPaused(boolean paused) {
                renderer.setPaused(paused);
            }

            @Override
            public void setFps(int fps) {
                renderer.setMaxFps(fps);
            }

            @Override
            public void setMuted(boolean muted) {
                renderer.setMuted(muted);
            }

            @Override
            public void setVolume(float volume) {
                renderer.setVolume(volume);
            }

            @Override
            public void setPosition(float panX, float panY) {
                renderer.setPosition(panX, panY);
            }

            @Override
            public void setViewport(float zoom, float panX, float panY) {
                renderer.setViewport(zoom, panX, panY);
            }

            @Override
            public float getContentAspect() {
                return renderer.getContentAspect();
            }

            @Override
            public void setFillMode(int fillMode) {
                renderer.setFillMode(fillMode);
            }

            @Override
            public boolean isEmittingAudio(boolean effectiveMuted) {
                return renderer.isEmittingAudioTrack();
            }

            @Override
            public void onSurfaceDestroyed() {
                renderer.onSurfaceDestroyed();
            }

            @Override
            public boolean onHiddenTrimMemory(boolean aggressive) {
                return false;
            }

            @Override
            public void release() {
                renderer.release();
            }
        };
    }

    static WallpaperBackend forWebView(WebWallpaperView view) {
        return new WallpaperBackend() {
            @Override
            public String getType() {
                return SceneConfig.TYPE_WEB;
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void setPaused(boolean paused) {
                view.setPaused(paused);
            }

            @Override
            public void setFps(int fps) {
                view.setFps(fps);
            }

            @Override
            public void setMuted(boolean muted) {
                view.setMuted(muted);
            }

            @Override
            public void setVolume(float volume) {
                view.setVolume(volume);
            }

            @Override
            public void setPosition(float panX, float panY) {
                view.setPosition(panX, panY);
            }

            @Override
            public void setViewport(float zoom, float panX, float panY) {
                view.setViewport(zoom, panX, panY);
            }

            @Override
            public float getContentAspect() {
                return view.getContentAspect();
            }

            @Override
            public boolean fillsViewportWhenAspectUnknown() {
                return true;
            }

            @Override
            public void setFillMode(int fillMode) {
                view.setFillMode(fillMode);
            }

            @Override
            public boolean supportsTouch() {
                return true;
            }

            @Override
            public void dispatchTouch(int action, float x01, float y01) {
                view.dispatchNormalizedTouch(action, x01, y01);
            }

            @Override
            public boolean wantsAudioSpectrum() {
                return view.hasAudioListener();
            }

            @Override
            public void pushAudioSpectrum(float[] left64, float[] right64) {
                view.pushAudioSpectrum(left64, right64);
            }

            @Override
            public void trimMemory(boolean aggressive) {
                view.trimMemory(aggressive);
            }

            @Override
            public boolean isEmittingAudio(boolean effectiveMuted) {
                return !effectiveMuted && view.isAudioActive();
            }

            @Override
            public void onSurfaceDestroyed() {}

            @Override
            public boolean onHiddenTrimMemory(boolean aggressive) {
                return false;
            }

            @Override
            public void release() {
                view.release();
            }
        };
    }
}
