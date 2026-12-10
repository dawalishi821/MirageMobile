package cn.mirage.scene;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.util.Map;

/**
 * {@link SurfaceView} host for a single {@link SceneConfig}-backed native wallpaper scene.
 */
final class SceneSurfaceView extends SurfaceView implements SurfaceHolder.Callback {
    private final SceneRendererHost<Surface> host;
    private int appliedFixedWidth = 0;
    private int appliedFixedHeight = 0;
    private Surface currentSurface = null;
    private Surface lastVotedSurface = null;
    private int targetFps = SceneConfig.DEFAULT_FPS;
    private int lastVotedFps = -1;
    private boolean paused = false;

    public SceneSurfaceView(Context context) {
        super(context);
        this.host = new SceneRendererHost<>(new SceneNativeBridge(context));
        init();
    }

    public SceneSurfaceView(Context context, AttributeSet attrs) {
        super(context, attrs);
        this.host = new SceneRendererHost<>(new SceneNativeBridge(context));
        init();
    }

    public SceneSurfaceView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        this.host = new SceneRendererHost<>(new SceneNativeBridge(context));
        init();
    }

    private void init() {
        getHolder().addCallback(this);
    }

    public void configure(SceneConfig newConfig) {
        if (newConfig != null) {
            targetFps = newConfig.getFps();
        }
        applySurfaceScale(getWidth(), getHeight(), newConfig);
        host.configure(newConfig);
        applySurfaceFrameRate();
    }

    public void setErrorListener(SceneRendererHost.ErrorListener listener) {
        host.setErrorListener(listener);
    }

    public void setPaused(boolean paused) {
        this.paused = paused;
        host.setPaused(paused);
        applySurfaceFrameRate();
    }

    public void setFps(int fps) {
        targetFps = SceneConfig.clampFps(fps);
        host.setFps(fps);
        applySurfaceFrameRate();
    }

    public void setMuted(boolean muted) {
        host.setMuted(muted);
    }

    public boolean isAudioOutputActive() {
        return host.isAudioOutputActive();
    }

    public void setVolume(float volume) {
        host.setVolume(volume);
    }

    public void setFillMode(int fillMode) {
        host.setFillMode(fillMode);
    }

    public void setPosition(float x, float y) {
        host.setPosition(x, y);
    }

    public void setViewport(float zoom, float x, float y) {
        host.setViewport(zoom, x, y);
    }

    public float getContentAspect() {
        return host.getContentAspect();
    }

    public boolean allowsVerticalCrop() {
        return host.allowsVerticalCrop();
    }

    public void touch(float x01, float y01, int action) {
        host.touch(x01, y01, action);
    }

    public void setUserProperty(String key, String rawValue) {
        host.setUserProperty(key, rawValue);
    }

    public void setUserProperties(Map<String, String> props) {
        host.setUserProperties(props);
    }

    public void setAudioSpectrumEnabled(boolean enabled) {
        host.setAudioSpectrumEnabled(enabled);
    }

    public void setAudioSpectrum(float[] left64, float[] right64) {
        host.setAudioSpectrum(left64, right64);
    }

    public void trimMemory() {
        host.trimMemory();
    }

    public void release() {
        getHolder().removeCallback(this);
        SurfaceFrameRate.apply(currentSurface, 0.0f);
        currentSurface = null;
        lastVotedSurface = null;
        lastVotedFps = -1;
        host.release();
    }

    private void applySurfaceFrameRate() {
        if (currentSurface == null || !currentSurface.isValid()) {
            lastVotedSurface = null;
            lastVotedFps = -1;
            return;
        }
        final int voteFps = SurfaceFrameRate.wallpaperVoteFps(paused, targetFps);
        if (currentSurface == lastVotedSurface && voteFps == lastVotedFps) {
            return;
        }
        SurfaceFrameRate.apply(currentSurface, voteFps);
        lastVotedSurface = currentSurface;
        lastVotedFps = voteFps;
    }

    private void applySurfaceScale(int viewWidth, int viewHeight, SceneConfig cfg) {
        if (cfg == null || viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        final float scale = SceneConfig.resolveScale(
                cfg.getRenderScale(),
                viewWidth,
                viewHeight,
                DevicePerformanceProfile.isLowCompute(getContext()));
        if (scale < SceneConfig.MAX_SCALE) {
            final int targetW = SceneConfig.scaledSize(viewWidth, scale);
            final int targetH = SceneConfig.scaledSize(viewHeight, scale);
            if (targetW != appliedFixedWidth || targetH != appliedFixedHeight) {
                appliedFixedWidth = targetW;
                appliedFixedHeight = targetH;
                getHolder().setFixedSize(targetW, targetH);
            }
        } else if (appliedFixedWidth != 0 || appliedFixedHeight != 0) {
            appliedFixedWidth = 0;
            appliedFixedHeight = 0;
            getHolder().setSizeFromLayout();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        applySurfaceScale(w, h, host.getConfig());
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {}

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        currentSurface = holder != null ? holder.getSurface() : null;
        host.onSurfaceChanged(currentSurface, width, height);
        applySurfaceFrameRate();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        SurfaceFrameRate.apply(currentSurface, 0.0f);
        currentSurface = null;
        lastVotedSurface = null;
        lastVotedFps = -1;
        host.onSurfaceDestroyed();
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (host.isRunning() && getWidth() > 0 && getHeight() > 0) {
            final float x01 = TouchMapper.normalize(event.getX(), getWidth());
            final float y01 = TouchMapper.normalize(event.getY(), getHeight());
            host.touch(x01, y01, event.getActionMasked());
        }
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            performClick();
        }
        return true;
    }
}
