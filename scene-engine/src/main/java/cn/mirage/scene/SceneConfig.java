package cn.mirage.scene;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.File;
import java.util.Locale;

/**
 * Immutable runtime configuration for a scene rendered by {@link SceneSurfaceView}.
 */
public final class SceneConfig {
    public static final String TYPE_SCENE = "scene";
    public static final String TYPE_VIDEO = "video";
    public static final String TYPE_WEB = "web";
    public static final int DEFAULT_FPS = 60;
    public static final int MIN_FPS = 5;
    public static final int MAX_FPS = 240;
    public static final float MIN_SCALE = 0.25f;
    public static final float MAX_SCALE = 1.0f;
    public static final float SCALE_AUTO = 0.0f;
    public static final long HIGH_DPI_PIXEL_THRESHOLD = 2_600_000L;
    public static final float MIN_VOLUME = 0.0f;
    public static final float MAX_VOLUME = 1.0f;
    public static final boolean DEFAULT_MUTED = true;
    public static final float DEFAULT_VOLUME = 1.0f;
    public static final int FILL_STRETCH = 0;
    public static final int FILL_ASPECT_FIT = 1;
    public static final int FILL_ASPECT_CROP = 2;
    public static final int DEFAULT_FILL_MODE = FILL_ASPECT_CROP;

    private final String pkgPath;
    private final String assetsDir;
    private final String cacheDir;
    private final int fps;
    private final float renderScale;
    private final boolean muted;
    private final float volume;
    private final int fillMode;

    public SceneConfig(String pkgPath, String assetsDir, String cacheDir, int fps) {
        this(pkgPath, assetsDir, cacheDir, fps, MAX_SCALE, DEFAULT_MUTED, DEFAULT_VOLUME, DEFAULT_FILL_MODE);
    }

    public SceneConfig(
            String pkgPath, String assetsDir, String cacheDir, int fps, float renderScale) {
        this(pkgPath, assetsDir, cacheDir, fps, renderScale, DEFAULT_MUTED, DEFAULT_VOLUME, DEFAULT_FILL_MODE);
    }

    public SceneConfig(
            String pkgPath,
            String assetsDir,
            String cacheDir,
            int fps,
            float renderScale,
            boolean muted,
            float volume) {
        this(pkgPath, assetsDir, cacheDir, fps, renderScale, muted, volume, DEFAULT_FILL_MODE);
    }

    public SceneConfig(
            String pkgPath,
            String assetsDir,
            String cacheDir,
            int fps,
            float renderScale,
            boolean muted,
            float volume,
            int fillMode) {
        this.pkgPath = pkgPath != null ? pkgPath : "";
        this.assetsDir = assetsDir != null ? assetsDir : "";
        this.cacheDir = cacheDir != null ? cacheDir : "";
        this.fps = clampFps(fps);
        this.renderScale = (!Float.isNaN(renderScale) && !Float.isInfinite(renderScale)
                && renderScale == SCALE_AUTO) ? SCALE_AUTO : clampScale(renderScale);
        this.muted = muted;
        this.volume = clampVolume(volume);
        this.fillMode = clampFillMode(fillMode);
    }

    public static int clampFps(int fps) {
        return Math.max(MIN_FPS, Math.min(MAX_FPS, fps));
    }

    public static float clampScale(float scale) {
        if (Float.isNaN(scale) || Float.isInfinite(scale)) {
            return MAX_SCALE;
        }
        return Math.max(MIN_SCALE, Math.min(MAX_SCALE, scale));
    }

    public static float resolveScale(float scale, int width, int height) {
        return resolveScale(scale, width, height, false);
    }

    public static float resolveScale(float scale, int width, int height, boolean lowEnd) {
        if (Float.isNaN(scale) || Float.isInfinite(scale)) {
            return MAX_SCALE;
        }
        if (scale <= 0.0f) {
            if (lowEnd) {
                if (width <= 0 || height <= 0) {
                    return 0.60f;
                }
                final long pixels = (long) width * (long) height;
                if (pixels <= DevicePerformanceProfile.LOW_END_SCENE_PIXEL_BUDGET) {
                    return MAX_SCALE;
                }
                final float raw = (float) Math.sqrt(
                        (double) DevicePerformanceProfile.LOW_END_SCENE_PIXEL_BUDGET / (double) pixels);
                final float rounded = Math.round(raw * 100.0f) / 100.0f;
                return Math.max(
                        DevicePerformanceProfile.LOW_END_SCENE_MIN_SCALE,
                        Math.min(MAX_SCALE, rounded));
            }
            if (width > 0 && height > 0 && ((long) width * (long) height) > HIGH_DPI_PIXEL_THRESHOLD) {
                return 0.75f;
            }
            return MAX_SCALE;
        }
        return clampScale(scale);
    }

    public static float clampVolume(float volume) {
        if (Float.isNaN(volume) || Float.isInfinite(volume)) {
            return DEFAULT_VOLUME;
        }
        return Math.max(MIN_VOLUME, Math.min(MAX_VOLUME, volume));
    }

    public static int clampFillMode(int fillMode) {
        if (fillMode >= FILL_STRETCH && fillMode <= FILL_ASPECT_CROP) {
            return fillMode;
        }
        return DEFAULT_FILL_MODE;
    }

    public static int scaledSize(int px, float scale) {
        return Math.max(1, Math.round(px * clampScale(scale)));
    }

    @NonNull
    public String getPkgPath() {
        return pkgPath;
    }

    @NonNull
    public String getAssetsDir() {
        return assetsDir;
    }

    @NonNull
    public String getCacheDir() {
        return cacheDir;
    }

    public int getFps() {
        return fps;
    }

    public float getRenderScale() {
        return renderScale;
    }

    public boolean isMuted() {
        return muted;
    }

    public float getVolume() {
        return volume;
    }

    public int getFillMode() {
        return fillMode;
    }

    public boolean isValid() {
        return !pkgPath.isEmpty() && !assetsDir.isEmpty() && !cacheDir.isEmpty();
    }

    /**
     * Normalizes a wallpaper type string to one of {@link #TYPE_SCENE}, {@link #TYPE_VIDEO}, or
     * {@link #TYPE_WEB}, defaulting to {@link #TYPE_SCENE}.
     */
    @NonNull
    public static String normalizeType(@Nullable String type) {
        if (type == null) {
            return TYPE_SCENE;
        }
        final String clean = type.trim().toLowerCase(Locale.ROOT);
        if (TYPE_VIDEO.equals(clean)) {
            return TYPE_VIDEO;
        }
        if (TYPE_WEB.equals(clean)) {
            return TYPE_WEB;
        }
        return TYPE_SCENE;
    }

    /**
     * Checks whether a wallpaper source ({@code scene}, {@code video}, or {@code web}) exists on disk.
     */
    public static boolean wallpaperSourceExists(
            @Nullable String wallpaperType, @Nullable String path, long offset, long length) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        final String normalized = normalizeType(wallpaperType);
        if (TYPE_SCENE.equals(normalized)) {
            return sceneFileExists(path);
        }
        final File file = new File(path);
        if (!file.isFile()) {
            return false;
        }
        if (TYPE_VIDEO.equals(normalized)) {
            if (offset < 0L || length < 0L) {
                return false;
            }
            final long fileLen = file.length();
            if (length > 0L) {
                return offset <= fileLen && length <= fileLen - offset;
            }
            if (offset > 0L) {
                return offset < fileLen;
            }
        }
        return true;
    }

    /**
     * Checks whether {@code path} or its engine {@code .pkg} sibling exists on disk.
     * The native runtime normalizes {@code scene.json} to {@code scene.pkg} and falls back to loose files.
     */
    public static boolean sceneFileExists(@Nullable String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        final File file = new File(path);
        if (file.isFile()) {
            return true;
        }
        final int dot = path.lastIndexOf('.');
        final int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        if (dot > slash) {
            return new File(path.substring(0, dot) + ".pkg").isFile();
        }
        return false;
    }
}
