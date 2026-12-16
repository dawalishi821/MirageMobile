package cn.mirage.scene;

import android.content.Context;
import android.content.Intent;
import android.util.Log;
import androidx.annotation.NonNull;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * Direct-Boot-safe persistent configuration and staged video descriptor shared between the
 * main app process and the isolated {@code :wallpaper} {@link MirageVideoWallpaperService}.
 */
public final class VideoWallpaperState {
    public static final String ACTION_VIDEO_WALLPAPER_UPDATED =
            "cn.mirage.scene.ACTION_VIDEO_WALLPAPER_UPDATED";

    public static final int DEFAULT_MAX_FPS = 60;
    public static final float DEFAULT_VOLUME = 0.5f;

    public static final int COLOR_MODE_AUTO = 0;
    public static final int COLOR_MODE_DISABLED = 1;
    public static final int COLOR_MODE_DARK_TEXT = 2;
    public static final int COLOR_MODE_DARK_THEME = 3;
    public static final int COLOR_MODE_LIGHT_TEXT = 4;

    public static final int PARALLAX_OFF = 0;
    public static final int PARALLAX_SCROLL = 1;
    public static final int PARALLAX_GYRO = 2;
    public static final int PARALLAX_BOTH = 3;
    public static final int DEFAULT_PARALLAX_MODE = PARALLAX_OFF;

    public static final int MIN_PARALLAX_STRENGTH_PERCENT = 1;
    public static final int MAX_PARALLAX_STRENGTH_PERCENT = 1000;
    public static final int DEFAULT_PARALLAX_STRENGTH_PERCENT = 100;
    public static final float DEFAULT_PARALLAX_STRENGTH = 1.0f;
    public static final float MIN_PARALLAX_STRENGTH = 0.01f;
    public static final float MAX_PARALLAX_STRENGTH = 10.0f;

    public static final int HOME_SCROLL_PAGES_AUTO = 0;
    public static final int MIN_HOME_SCROLL_PAGES = 2;
    public static final int MAX_HOME_SCROLL_PAGES = 9;
    public static final int DEFAULT_ANCHOR_PAGE = 0;
    public static final int DEFAULT_AUTO_HOME_SCROLL_PAGES = 3;

    public static final float DEFAULT_ANCHOR_ZOOM = PreviewViewportMath.MIN_ZOOM;
    public static final float DEFAULT_ANCHOR_POS = PreviewViewportMath.CENTER;

    /**
     * Immutable framing parameters (fill mode + normalized zoom/anchor center) for one display
     * orientation.
     */
    public record Framing(int fillMode, float anchorZoom, float anchorX, float anchorY) {
        public static final Framing DEFAULT = new Framing(
                SceneConfig.DEFAULT_FILL_MODE,
                DEFAULT_ANCHOR_ZOOM,
                DEFAULT_ANCHOR_POS,
                DEFAULT_ANCHOR_POS);

        public Framing {
            fillMode = SceneConfig.clampFillMode(fillMode);
            anchorZoom = PreviewViewportMath.clampZoom(anchorZoom);
            anchorX = PreviewViewportMath.clampUnit(anchorX);
            anchorY = PreviewViewportMath.clampUnit(anchorY);
        }

        public boolean hasCustomAnchorViewport() {
            return anchorZoom > PreviewViewportMath.MIN_ZOOM + PreviewViewportMath.ZOOM_EPS
                    || Math.abs(anchorX - PreviewViewportMath.CENTER) >= PreviewViewportMath.POS_EPS
                    || Math.abs(anchorY - PreviewViewportMath.CENTER) >= PreviewViewportMath.POS_EPS;
        }

        public Framing centered() {
            return new Framing(fillMode, DEFAULT_ANCHOR_ZOOM, DEFAULT_ANCHOR_POS, DEFAULT_ANCHOR_POS);
        }
    }

    /**
     * Independent portrait and landscape framing slots. When only one orientation has been
     * explicitly framed, the opposite orientation falls back to a centered view sharing the same
     * fill mode so rotating a tablet does not apply off-center crop coordinates from the other
     * aspect ratio. Legacy configurations (neither flag set) preserve their single framing in both
     * orientations for backward compatibility.
     */
    public record DualFraming(
            Framing portrait,
            boolean hasPortrait,
            Framing landscape,
            boolean hasLandscape) {
        public static final DualFraming DEFAULT =
                new DualFraming(Framing.DEFAULT, false, Framing.DEFAULT, false);

        public DualFraming {
            portrait = portrait != null ? portrait : Framing.DEFAULT;
            landscape = landscape != null ? landscape : portrait.centered();
        }

        public static DualFraming legacySingle(
                int fillMode, float anchorZoom, float anchorX, float anchorY) {
            final Framing f = new Framing(fillMode, anchorZoom, anchorX, anchorY);
            return new DualFraming(f, false, f.centered(), false);
        }

        public static DualFraming forSingleOrientation(boolean isLandscape, Framing framing) {
            final Framing clean = framing != null ? framing : Framing.DEFAULT;
            return isLandscape
                    ? new DualFraming(clean.centered(), false, clean, true)
                    : new DualFraming(clean, true, clean.centered(), false);
        }

        public Framing forOrientation(boolean isLandscape) {
            if (isLandscape) {
                if (hasLandscape) {
                    return landscape;
                }
                return hasPortrait ? portrait.centered() : portrait;
            }
            if (hasPortrait) {
                return portrait;
            }
            return hasLandscape ? landscape.centered() : portrait;
        }
    }

    public static final float DEFAULT_PLAYBACK_SPEED = 1.0f;
    public static final float MIN_PLAYBACK_SPEED = 0.25f;
    public static final float MAX_PLAYBACK_SPEED = 2.0f;

    public static final float MIN_BRIGHTNESS = 0.2f;
    public static final float MAX_BRIGHTNESS = 2.0f;
    public static final float MIN_CONTRAST = 0.2f;
    public static final float MAX_CONTRAST = 2.0f;
    public static final float MIN_SATURATION = 0.0f;
    public static final float MAX_SATURATION = 2.0f;
    public static final float MIN_HUE_SHIFT = -0.5f;
    public static final float MAX_HUE_SHIFT = 0.5f;

    private static final String TAG = "MirageScene";
    private static final String DIR_NAME = "video-wallpaper";
    private static final String STATE_FILE_NAME = "state.json";
    private static final String MEDIA_PREFIX = "active_";
    private static final String MEDIA_SUFFIX = ".mp4";
    private static final Object IO_LOCK = new Object();
    private static final Set<String> ACTIVE_STAGING_FILES = ConcurrentHashMap.newKeySet();
    static final long STAGING_GRACE_WINDOW_MS = 5L * 60_000L;

    private final long revision;
    private final long applyEpoch;
    private final String wallpaperType;
    private final String wallpaperId;
    private final String title;
    private final String videoPath;
    private final long videoOffset;
    private final long videoLength;
    private final int fillMode;
    private final float anchorZoom;
    private final float anchorX;
    private final float anchorY;
    private final boolean hasPortraitFraming;
    private final boolean hasLandscapeFraming;
    private final int landscapeFillMode;
    private final float landscapeAnchorZoom;
    private final float landscapeAnchorX;
    private final float landscapeAnchorY;
    private final int anchorPage;
    private final boolean muted;
    private final float volume;
    private final int maxFps;
    private final float renderScale;
    private final int parallaxMode;
    private final float parallaxStrength;
    private final float scrollParallaxStrength;
    private final int homeScrollPages;
    private final boolean touchInteraction;
    private final boolean pauseOnLockScreen;
    private final boolean pauseInBatterySaver;
    private final boolean keepFrameRate;
    private final boolean seamlessLoop;
    private final boolean audioVisualizer;
    private final float playbackSpeed;
    private final boolean flipHorizontal;
    private final boolean pixelArtFilter;
    private final float brightness;
    private final float contrast;
    private final float saturation;
    private final float hueShift;
    private final boolean hasColors;
    private final int colorPrimary;
    private final int colorSecondary;
    private final int colorTertiary;
    private final int colorHints;
    private final int colorHintMode;
    private final long updatedAt;

    public VideoWallpaperState() {
        this(new Builder());
    }

    private VideoWallpaperState(Builder b) {
        this.revision = Math.max(0L, b.revision);
        this.applyEpoch = Math.max(0L, b.applyEpoch);
        this.wallpaperType = normalizeWallpaperType(b.wallpaperType);
        this.wallpaperId = b.wallpaperId != null ? b.wallpaperId : "";
        this.title = b.title != null ? b.title : "";
        this.videoPath = b.videoPath != null ? b.videoPath : "";
        this.videoOffset = Math.max(0L, b.videoOffset);
        this.videoLength = Math.max(0L, b.videoLength);
        this.fillMode = SceneConfig.clampFillMode(b.fillMode);
        this.anchorZoom = PreviewViewportMath.clampZoom(b.anchorZoom);
        this.anchorX = PreviewViewportMath.clampUnit(b.anchorX);
        this.anchorY = PreviewViewportMath.clampUnit(b.anchorY);
        this.hasPortraitFraming = b.hasPortraitFraming;
        this.hasLandscapeFraming = b.hasLandscapeFraming;
        this.landscapeFillMode = SceneConfig.clampFillMode(
                b.landscapeFillModeSet ? b.landscapeFillMode : b.fillMode);
        this.landscapeAnchorZoom = PreviewViewportMath.clampZoom(b.landscapeAnchorZoom);
        this.landscapeAnchorX = PreviewViewportMath.clampUnit(b.landscapeAnchorX);
        this.landscapeAnchorY = PreviewViewportMath.clampUnit(b.landscapeAnchorY);
        this.anchorPage = clampAnchorPage(b.anchorPage);
        this.muted = b.muted;
        this.volume = SceneConfig.clampVolume(b.volume);
        this.maxFps = normalizeMaxFps(b.maxFps);
        this.renderScale = normalizeRenderScale(b.renderScale);
        this.parallaxMode = clampParallaxMode(b.parallaxMode);
        this.parallaxStrength = clampParallaxStrength(b.parallaxStrength);
        this.scrollParallaxStrength = clampParallaxStrength(b.scrollParallaxStrength);
        this.homeScrollPages = clampHomeScrollPages(b.homeScrollPages);
        this.touchInteraction = b.touchInteraction;
        this.pauseOnLockScreen = b.pauseOnLockScreen;
        this.pauseInBatterySaver = b.pauseInBatterySaver;
        this.keepFrameRate = b.keepFrameRate;
        this.seamlessLoop = b.seamlessLoop;
        this.audioVisualizer = b.audioVisualizer;
        this.playbackSpeed = clampPlaybackSpeed(b.playbackSpeed);
        this.flipHorizontal = b.flipHorizontal;
        this.pixelArtFilter = b.pixelArtFilter;
        this.brightness = clampBrightness(b.brightness);
        this.contrast = clampContrast(b.contrast);
        this.saturation = clampSaturation(b.saturation);
        this.hueShift = clampHueShift(b.hueShift);
        this.hasColors = b.hasColors;
        this.colorPrimary = b.colorPrimary;
        this.colorSecondary = b.colorSecondary;
        this.colorTertiary = b.colorTertiary;
        this.colorHints = b.colorHints;
        this.colorHintMode = clampColorHintMode(b.colorHintMode);
        this.updatedAt = Math.max(0L, b.updatedAt);
    }

    public static final class Builder {
        private long revision = 0L;
        private long applyEpoch = 0L;
        private String wallpaperType = SceneConfig.TYPE_VIDEO;
        private String wallpaperId = "";
        private String title = "";
        private String videoPath = "";
        private long videoOffset = 0L;
        private long videoLength = 0L;
        private int fillMode = SceneConfig.DEFAULT_FILL_MODE;
        private float anchorZoom = PreviewViewportMath.MIN_ZOOM;
        private float anchorX = PreviewViewportMath.CENTER;
        private float anchorY = PreviewViewportMath.CENTER;
        private boolean hasPortraitFraming = false;
        private boolean hasLandscapeFraming = false;
        private boolean landscapeFillModeSet = false;
        private int landscapeFillMode = SceneConfig.DEFAULT_FILL_MODE;
        private float landscapeAnchorZoom = PreviewViewportMath.MIN_ZOOM;
        private float landscapeAnchorX = PreviewViewportMath.CENTER;
        private float landscapeAnchorY = PreviewViewportMath.CENTER;
        private int anchorPage = DEFAULT_ANCHOR_PAGE;
        private boolean muted = SceneConfig.DEFAULT_MUTED;
        private float volume = DEFAULT_VOLUME;
        private int maxFps = DEFAULT_MAX_FPS;
        private float renderScale = SceneConfig.SCALE_AUTO;
        private int parallaxMode = DEFAULT_PARALLAX_MODE;
        private float parallaxStrength = DEFAULT_PARALLAX_STRENGTH;
        private float scrollParallaxStrength = DEFAULT_PARALLAX_STRENGTH;
        private int homeScrollPages = HOME_SCROLL_PAGES_AUTO;
        private boolean touchInteraction = true;
        private boolean pauseOnLockScreen = false;
        private boolean pauseInBatterySaver = true;
        private boolean keepFrameRate = false;
        private boolean seamlessLoop = true;
        private boolean audioVisualizer = false;
        private float playbackSpeed = DEFAULT_PLAYBACK_SPEED;
        private boolean flipHorizontal = false;
        private boolean pixelArtFilter = false;
        private float brightness = 1.0f;
        private float contrast = 1.0f;
        private float saturation = 1.0f;
        private float hueShift = 0.0f;
        private boolean hasColors = false;
        private int colorPrimary = 0;
        private int colorSecondary = 0;
        private int colorTertiary = 0;
        private int colorHints = 0;
        private int colorHintMode = COLOR_MODE_AUTO;
        private long updatedAt = 0L;

        public Builder() {}

        private Builder(VideoWallpaperState src) {
            this.revision = src.revision;
            this.applyEpoch = src.applyEpoch;
            this.wallpaperType = src.wallpaperType;
            this.wallpaperId = src.wallpaperId;
            this.title = src.title;
            this.videoPath = src.videoPath;
            this.videoOffset = src.videoOffset;
            this.videoLength = src.videoLength;
            this.fillMode = src.fillMode;
            this.anchorZoom = src.anchorZoom;
            this.anchorX = src.anchorX;
            this.anchorY = src.anchorY;
            this.hasPortraitFraming = src.hasPortraitFraming;
            this.hasLandscapeFraming = src.hasLandscapeFraming;
            this.landscapeFillModeSet = src.hasLandscapeFraming;
            this.landscapeFillMode = src.landscapeFillMode;
            this.landscapeAnchorZoom = src.landscapeAnchorZoom;
            this.landscapeAnchorX = src.landscapeAnchorX;
            this.landscapeAnchorY = src.landscapeAnchorY;
            this.anchorPage = src.anchorPage;
            this.muted = src.muted;
            this.volume = src.volume;
            this.maxFps = src.maxFps;
            this.renderScale = src.renderScale;
            this.parallaxMode = src.parallaxMode;
            this.parallaxStrength = src.parallaxStrength;
            this.scrollParallaxStrength = src.scrollParallaxStrength;
            this.homeScrollPages = src.homeScrollPages;
            this.touchInteraction = src.touchInteraction;
            this.pauseOnLockScreen = src.pauseOnLockScreen;
            this.pauseInBatterySaver = src.pauseInBatterySaver;
            this.keepFrameRate = src.keepFrameRate;
            this.seamlessLoop = src.seamlessLoop;
            this.audioVisualizer = src.audioVisualizer;
            this.playbackSpeed = src.playbackSpeed;
            this.flipHorizontal = src.flipHorizontal;
            this.pixelArtFilter = src.pixelArtFilter;
            this.brightness = src.brightness;
            this.contrast = src.contrast;
            this.saturation = src.saturation;
            this.hueShift = src.hueShift;
            this.hasColors = src.hasColors;
            this.colorPrimary = src.colorPrimary;
            this.colorSecondary = src.colorSecondary;
            this.colorTertiary = src.colorTertiary;
            this.colorHints = src.colorHints;
            this.colorHintMode = src.colorHintMode;
            this.updatedAt = src.updatedAt;
        }

        public Builder revision(long revision) {
            this.revision = revision;
            return this;
        }

        public Builder applyEpoch(long applyEpoch) {
            this.applyEpoch = applyEpoch;
            return this;
        }

        public Builder wallpaperType(String wallpaperType) {
            this.wallpaperType = wallpaperType;
            return this;
        }

        public Builder wallpaperId(String wallpaperId) {
            this.wallpaperId = wallpaperId;
            return this;
        }

        public Builder title(String title) {
            this.title = title;
            return this;
        }

        public Builder videoSource(String videoPath, long videoOffset, long videoLength) {
            this.videoPath = videoPath;
            this.videoOffset = videoOffset;
            this.videoLength = videoLength;
            return this;
        }

        public Builder fillMode(int fillMode) {
            this.fillMode = fillMode;
            return this;
        }

        public Builder anchorZoom(float anchorZoom) {
            this.anchorZoom = anchorZoom;
            return this;
        }

        public Builder anchorX(float anchorX) {
            this.anchorX = anchorX;
            return this;
        }

        public Builder anchorY(float anchorY) {
            this.anchorY = anchorY;
            return this;
        }

        public Builder anchorViewport(float anchorZoom, float anchorX, float anchorY) {
            this.anchorZoom = anchorZoom;
            this.anchorX = anchorX;
            this.anchorY = anchorY;
            return this;
        }

        public Builder anchorPage(int anchorPage) {
            this.anchorPage = anchorPage;
            return this;
        }

        public Builder anchorViewport(
                float anchorZoom, float anchorX, float anchorY, int anchorPage) {
            this.anchorZoom = anchorZoom;
            this.anchorX = anchorX;
            this.anchorY = anchorY;
            this.anchorPage = anchorPage;
            return this;
        }

        public Builder resetAnchorViewport() {
            if (!this.hasPortraitFraming && this.hasLandscapeFraming) {
                this.fillMode = this.landscapeFillMode;
            }
            this.anchorZoom = PreviewViewportMath.MIN_ZOOM;
            this.anchorX = PreviewViewportMath.CENTER;
            this.anchorY = PreviewViewportMath.CENTER;
            this.hasPortraitFraming = false;
            this.hasLandscapeFraming = false;
            this.landscapeFillModeSet = false;
            this.landscapeFillMode = this.fillMode;
            this.landscapeAnchorZoom = PreviewViewportMath.MIN_ZOOM;
            this.landscapeAnchorX = PreviewViewportMath.CENTER;
            this.landscapeAnchorY = PreviewViewportMath.CENTER;
            return this;
        }

        public Builder portraitFraming(Framing framing) {
            final Framing clean = framing != null ? framing : Framing.DEFAULT;
            this.fillMode = clean.fillMode();
            this.anchorZoom = clean.anchorZoom();
            this.anchorX = clean.anchorX();
            this.anchorY = clean.anchorY();
            this.hasPortraitFraming = true;
            return this;
        }

        public Builder landscapeFraming(Framing framing) {
            final Framing clean = framing != null ? framing : Framing.DEFAULT;
            this.landscapeFillModeSet = true;
            this.landscapeFillMode = clean.fillMode();
            this.landscapeAnchorZoom = clean.anchorZoom();
            this.landscapeAnchorX = clean.anchorX();
            this.landscapeAnchorY = clean.anchorY();
            this.hasLandscapeFraming = true;
            return this;
        }

        public Builder dualFraming(DualFraming dual) {
            final DualFraming clean = dual != null ? dual : DualFraming.DEFAULT;
            final Framing p = clean.portrait();
            final Framing l = clean.landscape();
            this.fillMode = p.fillMode();
            this.anchorZoom = p.anchorZoom();
            this.anchorX = p.anchorX();
            this.anchorY = p.anchorY();
            this.hasPortraitFraming = clean.hasPortrait();
            this.hasLandscapeFraming = clean.hasLandscape();
            this.landscapeFillModeSet = clean.hasLandscape();
            this.landscapeFillMode = l.fillMode();
            this.landscapeAnchorZoom = l.anchorZoom();
            this.landscapeAnchorX = l.anchorX();
            this.landscapeAnchorY = l.anchorY();
            return this;
        }

        public Builder muted(boolean muted) {
            this.muted = muted;
            return this;
        }

        public Builder volume(float volume) {
            this.volume = volume;
            return this;
        }

        public Builder maxFps(int maxFps) {
            this.maxFps = maxFps;
            return this;
        }

        public Builder renderScale(float renderScale) {
            this.renderScale = renderScale;
            return this;
        }

        public Builder scrollParallax(boolean scrollParallax) {
            this.parallaxMode = scrollParallax ? PARALLAX_SCROLL : PARALLAX_OFF;
            return this;
        }

        public Builder parallaxMode(int parallaxMode) {
            this.parallaxMode = parallaxMode;
            return this;
        }

        public Builder parallaxStrength(float parallaxStrength) {
            this.parallaxStrength = parallaxStrength;
            return this;
        }

        public Builder scrollParallaxStrength(float scrollParallaxStrength) {
            this.scrollParallaxStrength = scrollParallaxStrength;
            return this;
        }

        public Builder homeScrollPages(int homeScrollPages) {
            this.homeScrollPages = homeScrollPages;
            return this;
        }

        public int getHomeScrollPages() {
            return homeScrollPages;
        }

        public int getAnchorPage() {
            return anchorPage;
        }

        public Builder touchInteraction(boolean touchInteraction) {
            this.touchInteraction = touchInteraction;
            return this;
        }

        public Builder pauseOnLockScreen(boolean pauseOnLockScreen) {
            this.pauseOnLockScreen = pauseOnLockScreen;
            return this;
        }

        public Builder pauseInBatterySaver(boolean pauseInBatterySaver) {
            this.pauseInBatterySaver = pauseInBatterySaver;
            return this;
        }

        public Builder keepFrameRate(boolean keepFrameRate) {
            this.keepFrameRate = keepFrameRate;
            return this;
        }

        public Builder seamlessLoop(boolean seamlessLoop) {
            this.seamlessLoop = seamlessLoop;
            return this;
        }

        public Builder audioVisualizer(boolean audioVisualizer) {
            this.audioVisualizer = audioVisualizer;
            return this;
        }

        public Builder playbackSpeed(float playbackSpeed) {
            this.playbackSpeed = playbackSpeed;
            return this;
        }

        public Builder flipHorizontal(boolean flipHorizontal) {
            this.flipHorizontal = flipHorizontal;
            return this;
        }

        public Builder pixelArtFilter(boolean pixelArtFilter) {
            this.pixelArtFilter = pixelArtFilter;
            return this;
        }

        public Builder brightness(float brightness) {
            this.brightness = brightness;
            return this;
        }

        public Builder contrast(float contrast) {
            this.contrast = contrast;
            return this;
        }

        public Builder saturation(float saturation) {
            this.saturation = saturation;
            return this;
        }

        public Builder hueShift(float hueShift) {
            this.hueShift = hueShift;
            return this;
        }

        public Builder resetVideoEffects() {
            this.playbackSpeed = DEFAULT_PLAYBACK_SPEED;
            this.flipHorizontal = false;
            this.pixelArtFilter = false;
            this.brightness = 1.0f;
            this.contrast = 1.0f;
            this.saturation = 1.0f;
            this.hueShift = 0.0f;
            return this;
        }

        public Builder colors(int primary, int secondary, int tertiary) {
            return colors(primary, secondary, tertiary, 0);
        }

        public Builder colors(int primary, int secondary, int tertiary, int hints) {
            this.hasColors = true;
            this.colorPrimary = primary;
            this.colorSecondary = secondary;
            this.colorTertiary = tertiary;
            this.colorHints = hints;
            return this;
        }

        public Builder clearColors() {
            this.hasColors = false;
            this.colorPrimary = 0;
            this.colorSecondary = 0;
            this.colorTertiary = 0;
            this.colorHints = 0;
            return this;
        }

        public Builder colorHintMode(int colorHintMode) {
            this.colorHintMode = colorHintMode;
            return this;
        }

        public Builder updatedAt(long updatedAt) {
            this.updatedAt = updatedAt;
            return this;
        }

        public VideoWallpaperState build() {
            return new VideoWallpaperState(this);
        }
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public static int normalizeMaxFps(int fps) {
        return fps <= 0 ? 0 : SceneConfig.clampFps(fps);
    }

    public static float normalizeRenderScale(float scale) {
        if (Float.isNaN(scale) || Float.isInfinite(scale) || scale <= 0.0f) {
            return SceneConfig.SCALE_AUTO;
        }
        return SceneConfig.clampScale(scale);
    }

    public static int clampColorHintMode(int mode) {
        return (mode >= COLOR_MODE_AUTO && mode <= COLOR_MODE_LIGHT_TEXT)
                ? mode
                : COLOR_MODE_AUTO;
    }

    public static int clampParallaxMode(int mode) {
        return (mode >= PARALLAX_OFF && mode <= PARALLAX_BOTH)
                ? mode
                : DEFAULT_PARALLAX_MODE;
    }

    private static float clampFiniteRange(float value, float min, float max, float fallback) {
        if (!Float.isFinite(value)) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    public static float clampParallaxStrength(float strength) {
        return clampFiniteRange(
                strength, MIN_PARALLAX_STRENGTH, MAX_PARALLAX_STRENGTH, DEFAULT_PARALLAX_STRENGTH);
    }

    public static int clampParallaxStrengthPercent(int percent) {
        return Math.max(
                MIN_PARALLAX_STRENGTH_PERCENT,
                Math.min(MAX_PARALLAX_STRENGTH_PERCENT, percent));
    }

    public static int parallaxStrengthToPercent(float strength) {
        return clampParallaxStrengthPercent(Math.round(clampParallaxStrength(strength) * 100.0f));
    }

    public static float parallaxStrengthFromPercent(int percent) {
        return clampParallaxStrengthPercent(percent) / 100.0f;
    }

    public static int clampHomeScrollPages(int pages) {
        if (pages <= 0) {
            return HOME_SCROLL_PAGES_AUTO;
        }
        return Math.max(MIN_HOME_SCROLL_PAGES, Math.min(MAX_HOME_SCROLL_PAGES, pages));
    }

    public static int clampAnchorPage(int page) {
        return Math.max(0, Math.min(MAX_HOME_SCROLL_PAGES - 1, page));
    }

    public static int effectiveHomeScrollPages(int homeScrollPages) {
        return homeScrollPages >= MIN_HOME_SCROLL_PAGES
                ? clampHomeScrollPages(homeScrollPages)
                : DEFAULT_AUTO_HOME_SCROLL_PAGES;
    }

    public static int clampAnchorPageForCount(int anchorPage, int homeScrollPages) {
        return Math.max(
                0,
                Math.min(effectiveHomeScrollPages(homeScrollPages) - 1, clampAnchorPage(anchorPage)));
    }

    public static String[] buildAnchorPageLabels(int homeScrollPages) {
        final int effPages = effectiveHomeScrollPages(homeScrollPages);
        final String[] labels = new String[effPages];
        for (int i = 0; i < effPages; i++) {
            final int oneBased = i + 1;
            if (i == 0) {
                labels[i] = SceneLocale.tr("第 1 页（最左页）", "Page 1 (Leftmost)");
            } else if (i == effPages - 1) {
                labels[i] = SceneLocale.trf("第 %d 页（最右页）", "Page %d (Rightmost)", oneBased);
            } else if ((effPages % 2 == 1) && (i == effPages / 2)) {
                labels[i] = SceneLocale.trf("第 %d 页（中间页）", "Page %d (Center)", oneBased);
            } else {
                labels[i] = SceneLocale.trf("第 %d 页", "Page %d", oneBased);
            }
        }
        return labels;
    }

    public static float clampPlaybackSpeed(float speed) {
        return clampFiniteRange(
                speed, MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED, DEFAULT_PLAYBACK_SPEED);
    }

    public static float clampBrightness(float brightness) {
        return clampFiniteRange(brightness, MIN_BRIGHTNESS, MAX_BRIGHTNESS, 1.0f);
    }

    public static float clampContrast(float contrast) {
        return clampFiniteRange(contrast, MIN_CONTRAST, MAX_CONTRAST, 1.0f);
    }

    public static float clampSaturation(float saturation) {
        return clampFiniteRange(saturation, MIN_SATURATION, MAX_SATURATION, 1.0f);
    }

    public static float clampHueShift(float hueShift) {
        return clampFiniteRange(hueShift, MIN_HUE_SHIFT, MAX_HUE_SHIFT, 0.0f);
    }

    public static boolean isColorCorrectionDefault(
            float brightness, float contrast, float saturation, float hueShift) {
        return Math.abs(brightness - 1.0f) <= 1e-3f
                && Math.abs(contrast - 1.0f) <= 1e-3f
                && Math.abs(saturation - 1.0f) <= 1e-3f
                && Math.abs(hueShift) <= 1e-3f;
    }

    private static String normalizeWallpaperType(String wallpaperType) {
        if (wallpaperType == null || wallpaperType.trim().isEmpty()) {
            return SceneConfig.TYPE_VIDEO;
        }
        return SceneConfig.normalizeType(wallpaperType);
    }

    public long getRevision() {
        return revision;
    }

    public long getApplyEpoch() {
        return applyEpoch;
    }

    @NonNull
    public String getWallpaperType() {
        return wallpaperType;
    }

    @NonNull
    public String getWallpaperId() {
        return wallpaperId;
    }

    @NonNull
    public String getTitle() {
        return title;
    }

    @NonNull
    public String getSourcePath() {
        return videoPath;
    }

    @NonNull
    public String getVideoPath() {
        return videoPath;
    }

    public long getVideoOffset() {
        return videoOffset;
    }

    public long getVideoLength() {
        return videoLength;
    }

    public int getFillMode() {
        return fillMode;
    }

    public float getAnchorZoom() {
        return anchorZoom;
    }

    public float getAnchorX() {
        return anchorX;
    }

    public float getAnchorY() {
        return anchorY;
    }

    public int getAnchorPage() {
        return anchorPage;
    }

    public boolean hasPortraitFraming() {
        return hasPortraitFraming;
    }

    public boolean hasLandscapeFraming() {
        return hasLandscapeFraming;
    }

    public boolean hasDualOrientationFraming() {
        return hasPortraitFraming && hasLandscapeFraming;
    }

    @NonNull
    public Framing getPortraitFraming() {
        return new Framing(fillMode, anchorZoom, anchorX, anchorY);
    }

    @NonNull
    public Framing getLandscapeFraming() {
        return new Framing(
                landscapeFillMode, landscapeAnchorZoom, landscapeAnchorX, landscapeAnchorY);
    }

    @NonNull
    public DualFraming getDualFraming() {
        return new DualFraming(
                getPortraitFraming(),
                hasPortraitFraming,
                getLandscapeFraming(),
                hasLandscapeFraming);
    }

    @NonNull
    public Framing framingForOrientation(boolean isLandscape) {
        return getDualFraming().forOrientation(isLandscape);
    }

    @NonNull
    public Framing framingForSurface(int surfaceWidth, int surfaceHeight) {
        if (surfaceWidth > 0 && surfaceHeight > 0) {
            return framingForOrientation(surfaceWidth > surfaceHeight);
        }
        return hasLandscapeFraming && !hasPortraitFraming
                ? getLandscapeFraming()
                : getPortraitFraming();
    }

    public boolean hasCustomAnchorViewport() {
        return framingForOrientation(false).hasCustomAnchorViewport()
                || framingForOrientation(true).hasCustomAnchorViewport();
    }

    public boolean isMuted() {
        return muted;
    }

    public float getVolume() {
        return volume;
    }

    public int getMaxFps() {
        return maxFps;
    }

    public float getRenderScale() {
        return renderScale;
    }

    public boolean isScrollParallax() {
        return parallaxMode == PARALLAX_SCROLL || parallaxMode == PARALLAX_BOTH;
    }

    public boolean isGyroParallax() {
        return parallaxMode == PARALLAX_GYRO || parallaxMode == PARALLAX_BOTH;
    }

    public int getParallaxMode() {
        return parallaxMode;
    }

    public float getParallaxStrength() {
        return parallaxStrength;
    }

    public float getScrollParallaxStrength() {
        return scrollParallaxStrength;
    }

    public int getHomeScrollPages() {
        return homeScrollPages;
    }

    public boolean isTouchInteraction() {
        return touchInteraction;
    }

    public boolean isPauseOnLockScreen() {
        return pauseOnLockScreen;
    }

    public boolean isPauseInBatterySaver() {
        return pauseInBatterySaver;
    }

    public boolean isKeepFrameRate() {
        return keepFrameRate;
    }

    public boolean isSeamlessLoop() {
        return seamlessLoop;
    }

    public boolean isAudioVisualizer() {
        return audioVisualizer;
    }

    public float getPlaybackSpeed() {
        return playbackSpeed;
    }

    public boolean isFlipHorizontal() {
        return flipHorizontal;
    }

    public boolean isPixelArtFilter() {
        return pixelArtFilter;
    }

    public float getBrightness() {
        return brightness;
    }

    public float getContrast() {
        return contrast;
    }

    public float getSaturation() {
        return saturation;
    }

    public float getHueShift() {
        return hueShift;
    }

    public boolean hasCustomVideoEffects() {
        return !isColorCorrectionDefault(brightness, contrast, saturation, hueShift)
                || flipHorizontal
                || pixelArtFilter
                || Math.abs(playbackSpeed - DEFAULT_PLAYBACK_SPEED) > 1e-3f;
    }

    public boolean hasColors() {
        return hasColors;
    }

    public int getColorPrimary() {
        return colorPrimary;
    }

    public int getColorSecondary() {
        return colorSecondary;
    }

    public int getColorTertiary() {
        return colorTertiary;
    }

    public int getColorHints() {
        return colorHints;
    }

    public int getColorHintMode() {
        return colorHintMode;
    }

    public long getUpdatedAt() {
        return updatedAt;
    }

    public boolean hasConfiguredSource() {
        return !videoPath.isEmpty();
    }

    public boolean hasValidSource() {
        return SceneConfig.wallpaperSourceExists(
                wallpaperType, videoPath, videoOffset, videoLength);
    }

    public boolean hasValidVideo() {
        return hasValidSource();
    }

    private static final String KEY_REVISION = "revision";
    private static final String KEY_APPLY_EPOCH = "applyEpoch";
    private static final String KEY_WALLPAPER_TYPE = "wallpaperType";
    private static final String KEY_WALLPAPER_ID = "wallpaperId";
    private static final String KEY_TITLE = "title";
    private static final String KEY_VIDEO_PATH = "videoPath";
    private static final String KEY_VIDEO_OFFSET = "videoOffset";
    private static final String KEY_VIDEO_LENGTH = "videoLength";
    private static final String KEY_FILL_MODE = "fillMode";
    private static final String KEY_ANCHOR_ZOOM = "anchorZoom";
    private static final String KEY_ANCHOR_X = "anchorX";
    private static final String KEY_ANCHOR_Y = "anchorY";
    private static final String KEY_HAS_PORTRAIT_FRAMING = "hasPortraitFraming";
    private static final String KEY_HAS_LANDSCAPE_FRAMING = "hasLandscapeFraming";
    private static final String KEY_LANDSCAPE_FILL_MODE = "landscapeFillMode";
    private static final String KEY_LANDSCAPE_ANCHOR_ZOOM = "landscapeAnchorZoom";
    private static final String KEY_LANDSCAPE_ANCHOR_X = "landscapeAnchorX";
    private static final String KEY_LANDSCAPE_ANCHOR_Y = "landscapeAnchorY";
    private static final String KEY_ANCHOR_PAGE = "anchorPage";
    private static final String KEY_MUTED = "muted";
    private static final String KEY_VOLUME = "volume";
    private static final String KEY_MAX_FPS = "maxFps";
    private static final String KEY_RENDER_SCALE = "renderScale";
    private static final String KEY_SCROLL_PARALLAX = "scrollParallax";
    private static final String KEY_PARALLAX_MODE = "parallaxMode";
    private static final String KEY_PARALLAX_STRENGTH = "parallaxStrength";
    private static final String KEY_SCROLL_PARALLAX_STRENGTH = "scrollParallaxStrength";
    private static final String KEY_HOME_SCROLL_PAGES = "homeScrollPages";
    private static final String KEY_TOUCH_INTERACTION = "touchInteraction";
    private static final String KEY_PAUSE_ON_LOCK_SCREEN = "pauseOnLockScreen";
    private static final String KEY_PAUSE_IN_BATTERY_SAVER = "pauseInBatterySaver";
    private static final String KEY_KEEP_FRAME_RATE = "keepFrameRate";
    private static final String KEY_SEAMLESS_LOOP = "seamlessLoop";
    private static final String KEY_AUDIO_VISUALIZER = "audioVisualizer";
    private static final String KEY_PLAYBACK_SPEED = "playbackSpeed";
    private static final String KEY_FLIP_HORIZONTAL = "flipHorizontal";
    private static final String KEY_PIXEL_ART_FILTER = "pixelArtFilter";
    private static final String KEY_BRIGHTNESS = "brightness";
    private static final String KEY_CONTRAST = "contrast";
    private static final String KEY_SATURATION = "saturation";
    private static final String KEY_HUE_SHIFT = "hueShift";
    private static final String KEY_HAS_COLORS = "hasColors";
    private static final String KEY_COLOR_PRIMARY = "colorPrimary";
    private static final String KEY_COLOR_SECONDARY = "colorSecondary";
    private static final String KEY_COLOR_TERTIARY = "colorTertiary";
    private static final String KEY_COLOR_HINTS = "colorHints";
    private static final String KEY_COLOR_HINT_MODE = "colorHintMode";
    private static final String KEY_UPDATED_AT = "updatedAt";

    public JSONObject toJson() {
        final JSONObject obj = new JSONObject();
        try {
            obj.put(KEY_REVISION, revision);
            obj.put(KEY_APPLY_EPOCH, applyEpoch);
            obj.put(KEY_WALLPAPER_TYPE, wallpaperType);
            obj.put(KEY_WALLPAPER_ID, wallpaperId);
            obj.put(KEY_TITLE, title);
            obj.put(KEY_VIDEO_PATH, videoPath);
            obj.put(KEY_VIDEO_OFFSET, videoOffset);
            obj.put(KEY_VIDEO_LENGTH, videoLength);
            obj.put(KEY_FILL_MODE, fillMode);
            obj.put(KEY_ANCHOR_ZOOM, (double) anchorZoom);
            obj.put(KEY_ANCHOR_X, (double) anchorX);
            obj.put(KEY_ANCHOR_Y, (double) anchorY);
            obj.put(KEY_HAS_PORTRAIT_FRAMING, hasPortraitFraming);
            obj.put(KEY_HAS_LANDSCAPE_FRAMING, hasLandscapeFraming);
            obj.put(KEY_LANDSCAPE_FILL_MODE, landscapeFillMode);
            obj.put(KEY_LANDSCAPE_ANCHOR_ZOOM, (double) landscapeAnchorZoom);
            obj.put(KEY_LANDSCAPE_ANCHOR_X, (double) landscapeAnchorX);
            obj.put(KEY_LANDSCAPE_ANCHOR_Y, (double) landscapeAnchorY);
            obj.put(KEY_ANCHOR_PAGE, anchorPage);
            obj.put(KEY_MUTED, muted);
            obj.put(KEY_VOLUME, (double) volume);
            obj.put(KEY_MAX_FPS, maxFps);
            obj.put(KEY_RENDER_SCALE, (double) renderScale);
            obj.put(KEY_SCROLL_PARALLAX, isScrollParallax());
            obj.put(KEY_PARALLAX_MODE, parallaxMode);
            obj.put(KEY_PARALLAX_STRENGTH, (double) parallaxStrength);
            obj.put(KEY_SCROLL_PARALLAX_STRENGTH, (double) scrollParallaxStrength);
            obj.put(KEY_HOME_SCROLL_PAGES, homeScrollPages);
            obj.put(KEY_TOUCH_INTERACTION, touchInteraction);
            obj.put(KEY_PAUSE_ON_LOCK_SCREEN, pauseOnLockScreen);
            obj.put(KEY_PAUSE_IN_BATTERY_SAVER, pauseInBatterySaver);
            obj.put(KEY_KEEP_FRAME_RATE, keepFrameRate);
            obj.put(KEY_SEAMLESS_LOOP, seamlessLoop);
            obj.put(KEY_AUDIO_VISUALIZER, audioVisualizer);
            obj.put(KEY_PLAYBACK_SPEED, (double) playbackSpeed);
            obj.put(KEY_FLIP_HORIZONTAL, flipHorizontal);
            obj.put(KEY_PIXEL_ART_FILTER, pixelArtFilter);
            obj.put(KEY_BRIGHTNESS, (double) brightness);
            obj.put(KEY_CONTRAST, (double) contrast);
            obj.put(KEY_SATURATION, (double) saturation);
            obj.put(KEY_HUE_SHIFT, (double) hueShift);
            obj.put(KEY_HAS_COLORS, hasColors);
            obj.put(KEY_COLOR_PRIMARY, colorPrimary);
            obj.put(KEY_COLOR_SECONDARY, colorSecondary);
            obj.put(KEY_COLOR_TERTIARY, colorTertiary);
            obj.put(KEY_COLOR_HINTS, colorHints);
            obj.put(KEY_COLOR_HINT_MODE, colorHintMode);
            obj.put(KEY_UPDATED_AT, updatedAt);
        } catch (JSONException ignored) {
            // Ignored: malformed JSON field falls back to default.
        }
        return obj;
    }

    public static VideoWallpaperState fromJson(JSONObject json) {
        if (json == null) {
            return new VideoWallpaperState();
        }
        final int parallaxMode = json.has(KEY_PARALLAX_MODE)
                ? json.optInt(KEY_PARALLAX_MODE, DEFAULT_PARALLAX_MODE)
                : (json.optBoolean(KEY_SCROLL_PARALLAX, false) ? PARALLAX_SCROLL : PARALLAX_OFF);
        final int parsedFillMode = json.optInt(KEY_FILL_MODE, SceneConfig.DEFAULT_FILL_MODE);
        final Framing parsedPortrait = new Framing(
                parsedFillMode,
                (float) json.optDouble(KEY_ANCHOR_ZOOM, PreviewViewportMath.MIN_ZOOM),
                (float) json.optDouble(KEY_ANCHOR_X, PreviewViewportMath.CENTER),
                (float) json.optDouble(KEY_ANCHOR_Y, PreviewViewportMath.CENTER));
        final boolean parsedHasPortrait = json.optBoolean(KEY_HAS_PORTRAIT_FRAMING, false);
        final boolean parsedHasLandscape = json.optBoolean(KEY_HAS_LANDSCAPE_FRAMING, false);
        final Framing parsedLandscape = new Framing(
                json.optInt(KEY_LANDSCAPE_FILL_MODE, parsedFillMode),
                (float) json.optDouble(KEY_LANDSCAPE_ANCHOR_ZOOM, PreviewViewportMath.MIN_ZOOM),
                (float) json.optDouble(KEY_LANDSCAPE_ANCHOR_X, PreviewViewportMath.CENTER),
                (float) json.optDouble(KEY_LANDSCAPE_ANCHOR_Y, PreviewViewportMath.CENTER));
        final Builder b = new Builder()
                .revision(json.optLong(KEY_REVISION, 0L))
                .applyEpoch(json.optLong(KEY_APPLY_EPOCH, 0L))
                .wallpaperType(SceneIo.optNonNullString(json, KEY_WALLPAPER_TYPE, SceneConfig.TYPE_VIDEO))
                .wallpaperId(SceneIo.optNonNullString(json, KEY_WALLPAPER_ID, ""))
                .title(SceneIo.optNonNullString(json, KEY_TITLE, ""))
                .videoSource(
                        SceneIo.optNonNullString(json, KEY_VIDEO_PATH, ""),
                        json.optLong(KEY_VIDEO_OFFSET, 0L),
                        json.optLong(KEY_VIDEO_LENGTH, 0L))
                .dualFraming(new DualFraming(
                        parsedPortrait, parsedHasPortrait, parsedLandscape, parsedHasLandscape))
                .anchorPage(json.optInt(KEY_ANCHOR_PAGE, DEFAULT_ANCHOR_PAGE))
                .muted(json.optBoolean(KEY_MUTED, SceneConfig.DEFAULT_MUTED))
                .volume((float) json.optDouble(KEY_VOLUME, DEFAULT_VOLUME))
                .maxFps(json.optInt(KEY_MAX_FPS, DEFAULT_MAX_FPS))
                .renderScale((float) json.optDouble(KEY_RENDER_SCALE, SceneConfig.SCALE_AUTO))
                .parallaxMode(parallaxMode)
                .parallaxStrength((float) json.optDouble(KEY_PARALLAX_STRENGTH, DEFAULT_PARALLAX_STRENGTH))
                .scrollParallaxStrength((float) json.optDouble(KEY_SCROLL_PARALLAX_STRENGTH, DEFAULT_PARALLAX_STRENGTH))
                .homeScrollPages(json.optInt(KEY_HOME_SCROLL_PAGES, HOME_SCROLL_PAGES_AUTO))
                .touchInteraction(json.optBoolean(KEY_TOUCH_INTERACTION, true))
                .pauseOnLockScreen(json.optBoolean(KEY_PAUSE_ON_LOCK_SCREEN, false))
                .pauseInBatterySaver(json.optBoolean(KEY_PAUSE_IN_BATTERY_SAVER, true))
                .keepFrameRate(json.optBoolean(KEY_KEEP_FRAME_RATE, false))
                .seamlessLoop(json.optBoolean(KEY_SEAMLESS_LOOP, true))
                .audioVisualizer(json.optBoolean(KEY_AUDIO_VISUALIZER, false))
                .playbackSpeed((float) json.optDouble(KEY_PLAYBACK_SPEED, DEFAULT_PLAYBACK_SPEED))
                .flipHorizontal(json.optBoolean(KEY_FLIP_HORIZONTAL, false))
                .pixelArtFilter(json.optBoolean(KEY_PIXEL_ART_FILTER, false))
                .brightness((float) json.optDouble(KEY_BRIGHTNESS, 1.0))
                .contrast((float) json.optDouble(KEY_CONTRAST, 1.0))
                .saturation((float) json.optDouble(KEY_SATURATION, 1.0))
                .hueShift((float) json.optDouble(KEY_HUE_SHIFT, 0.0))
                .colorHintMode(json.optInt(KEY_COLOR_HINT_MODE, COLOR_MODE_AUTO))
                .updatedAt(json.optLong(KEY_UPDATED_AT, 0L));
        if (json.optBoolean(KEY_HAS_COLORS, false)) {
            final int p = json.optInt(KEY_COLOR_PRIMARY, 0);
            final int s = json.optInt(KEY_COLOR_SECONDARY, p);
            b.colors(
                    p,
                    s,
                    json.optInt(KEY_COLOR_TERTIARY, s),
                    json.optInt(KEY_COLOR_HINTS, 0));
        }
        return b.build();
    }

    public boolean hasSameColors(VideoWallpaperState other) {
        return other != null
                && hasColors == other.hasColors
                && colorPrimary == other.colorPrimary
                && colorSecondary == other.colorSecondary
                && colorTertiary == other.colorTertiary
                && colorHints == other.colorHints
                && colorHintMode == other.colorHintMode;
    }

    public boolean hasSameEffectiveConfig(VideoWallpaperState other) {
        return other != null
                && revision == other.revision
                && applyEpoch == other.applyEpoch
                && Objects.equals(wallpaperType, other.wallpaperType)
                && Objects.equals(wallpaperId, other.wallpaperId)
                && Objects.equals(videoPath, other.videoPath)
                && videoOffset == other.videoOffset
                && videoLength == other.videoLength
                && fillMode == other.fillMode
                && Float.compare(anchorZoom, other.anchorZoom) == 0
                && Float.compare(anchorX, other.anchorX) == 0
                && Float.compare(anchorY, other.anchorY) == 0
                && hasPortraitFraming == other.hasPortraitFraming
                && hasLandscapeFraming == other.hasLandscapeFraming
                && landscapeFillMode == other.landscapeFillMode
                && Float.compare(landscapeAnchorZoom, other.landscapeAnchorZoom) == 0
                && Float.compare(landscapeAnchorX, other.landscapeAnchorX) == 0
                && Float.compare(landscapeAnchorY, other.landscapeAnchorY) == 0
                && anchorPage == other.anchorPage
                && muted == other.muted
                && Float.compare(volume, other.volume) == 0
                && maxFps == other.maxFps
                && Float.compare(renderScale, other.renderScale) == 0
                && parallaxMode == other.parallaxMode
                && Float.compare(parallaxStrength, other.parallaxStrength) == 0
                && Float.compare(scrollParallaxStrength, other.scrollParallaxStrength) == 0
                && homeScrollPages == other.homeScrollPages
                && touchInteraction == other.touchInteraction
                && pauseOnLockScreen == other.pauseOnLockScreen
                && pauseInBatterySaver == other.pauseInBatterySaver
                && keepFrameRate == other.keepFrameRate
                && seamlessLoop == other.seamlessLoop
                && audioVisualizer == other.audioVisualizer
                && Float.compare(playbackSpeed, other.playbackSpeed) == 0
                && flipHorizontal == other.flipHorizontal
                && pixelArtFilter == other.pixelArtFilter
                && Float.compare(brightness, other.brightness) == 0
                && Float.compare(contrast, other.contrast) == 0
                && Float.compare(saturation, other.saturation) == 0
                && Float.compare(hueShift, other.hueShift) == 0
                && hasSameColors(other);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof VideoWallpaperState other)) {
            return false;
        }
        return hasSameEffectiveConfig(other)
                && Objects.equals(title, other.title)
                && updatedAt == other.updatedAt;
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                revision,
                applyEpoch,
                wallpaperType,
                wallpaperId,
                title,
                videoPath,
                videoOffset,
                videoLength,
                fillMode,
                anchorZoom,
                anchorX,
                anchorY,
                hasPortraitFraming,
                hasLandscapeFraming,
                landscapeFillMode,
                landscapeAnchorZoom,
                landscapeAnchorX,
                landscapeAnchorY,
                anchorPage,
                muted,
                volume,
                maxFps,
                renderScale,
                parallaxMode,
                parallaxStrength,
                scrollParallaxStrength,
                homeScrollPages,
                touchInteraction,
                pauseOnLockScreen,
                pauseInBatterySaver,
                keepFrameRate,
                seamlessLoop,
                audioVisualizer,
                playbackSpeed,
                flipHorizontal,
                pixelArtFilter,
                brightness,
                contrast,
                saturation,
                hueShift,
                hasColors,
                colorPrimary,
                colorSecondary,
                colorTertiary,
                colorHints,
                colorHintMode,
                updatedAt);
    }

    public static Context deviceProtectedContext(Context context) {
        if (context == null) {
            return null;
        }
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        if (target.isDeviceProtectedStorage()) {
            return target;
        }
        final Context dp = target.createDeviceProtectedStorageContext();
        return dp != null ? dp : target;
    }

    public static File storageDirectory(Context context) {
        final Context dp = deviceProtectedContext(context);
        if (dp == null) {
            return null;
        }
        final File filesDir = dp.getFilesDir();
        return filesDir == null ? null : new File(filesDir, DIR_NAME);
    }

    public static boolean isPathInDeviceProtectedStorage(Context context, String path) {
        if (context == null || path == null || path.isEmpty()) {
            return false;
        }
        final File dir = storageDirectory(context);
        return isPathWithinDirectory(dir, new File(path));
    }

    static boolean isPathWithinDirectory(File dir, File target) {
        if (dir == null || target == null) {
            return false;
        }
        try {
            if (Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(target.toPath())) {
                return false;
            }
            final Path base = resolveNoFollowCanonical(dir.toPath());
            final Path candidate = resolveNoFollowCanonical(target.toPath());
            return base != null && candidate != null && candidate.startsWith(base);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static Path resolveNoFollowCanonical(Path path) throws IOException {
        final Path abs = path.toAbsolutePath().normalize();
        if (Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) {
            return Files.isSymbolicLink(abs) ? null : abs.toRealPath();
        }
        Path probe = abs;
        while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
            probe = probe.getParent();
        }
        if (probe == null || Files.isSymbolicLink(probe)) {
            return null;
        }
        final Path suffix = probe.relativize(abs);
        return probe.toRealPath().resolve(suffix).normalize();
    }

    public static File stateFile(Context context) {
        final File dir = storageDirectory(context);
        return dir == null ? null : new File(dir, STATE_FILE_NAME);
    }

    public static long stateLastModified(Context context) {
        final File file = stateFile(context);
        return (file != null && file.isFile()) ? file.lastModified() : 0L;
    }

    public static long storageBytes(Context context) {
        return directoryRegularFileBytes(storageDirectory(context));
    }

    public static long stagedMediaBytes(Context context) {
        return directoryStagedMediaBytes(storageDirectory(context));
    }

    static long directoryRegularFileBytes(File dir) {
        return directoryBytes(dir, false);
    }

    static long directoryStagedMediaBytes(File dir) {
        return directoryBytes(dir, true);
    }

    private static long directoryBytes(File dir, boolean stagedOnly) {
        if (dir == null || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) {
            return 0L;
        }
        final File[] children = dir.listFiles();
        if (children == null) {
            return 0L;
        }
        long total = 0L;
        for (File child : children) {
            if (child == null || Files.isSymbolicLink(child.toPath()) || !child.isFile()) {
                continue;
            }
            if (stagedOnly && !child.getName().startsWith(MEDIA_PREFIX)) {
                continue;
            }
            final long len = child.length();
            total = (Long.MAX_VALUE - total < len) ? Long.MAX_VALUE : total + len;
        }
        return total;
    }

    private static VideoWallpaperState defaultState(Context context) {
        if (context != null && DevicePerformanceProfile.isLowCompute(context)) {
            return new Builder().maxFps(DevicePerformanceProfile.LOW_END_DEFAULT_FPS).build();
        }
        return new VideoWallpaperState();
    }

    public static VideoWallpaperState load(Context context) {
        if (context == null) {
            return new VideoWallpaperState();
        }
        return load(stateFile(context), context);
    }

    static VideoWallpaperState load(File file) {
        return load(file, null);
    }

    private static VideoWallpaperState load(File file, Context context) {
        if (file == null || !file.isFile() || Files.isSymbolicLink(file.toPath())) {
            return defaultState(context);
        }
        try {
            return fromJson(new JSONObject(SceneIo.readUtf8(file)));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Failed to read video wallpaper state: " + e.getMessage());
            return defaultState(context);
        }
    }

    public boolean save(Context context) {
        if (context == null) {
            return false;
        }
        final boolean saved = save(stateFile(context));
        if (saved) {
            notifyStateUpdated(context);
        }
        return saved;
    }

    boolean save(File file) {
        if (file == null) {
            return false;
        }
        return SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> SceneIo.writeAtomicUtf8(file, toJson().toString(), TAG, "saveVideoWallpaperState"),
                false,
                TAG,
                "saveVideoWallpaperState");
    }

    public static VideoWallpaperState updateSettings(
            Context context, UnaryOperator<Builder> updater) {
        if (context == null || updater == null) {
            return new VideoWallpaperState();
        }
        final File file = stateFile(context);
        if (file == null) {
            return new VideoWallpaperState();
        }
        final boolean[] wrote = {false};
        final VideoWallpaperState updated = SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    final VideoWallpaperState current = load(file, context);
                    final Builder builder = updater.apply(current.toBuilder());
                    if (builder == null) {
                        return current;
                    }
                    final VideoWallpaperState next = builder
                            .revision(current.revision + 1L)
                            .updatedAt(System.currentTimeMillis())
                            .build();
                    if (SceneIo.writeAtomicUtf8(
                            file, next.toJson().toString(), TAG, "updateVideoWallpaperSettings")) {
                        wrote[0] = true;
                        return next;
                    }
                    return current;
                },
                null,
                TAG,
                "updateVideoWallpaperSettings");
        if (wrote[0]) {
            notifyStateUpdated(context);
            return updated;
        }
        return updated != null ? updated : load(file, context);
    }

    public static VideoWallpaperState stageVideoAndSave(
            Context context,
            String wallpaperId,
            String title,
            File sourceFile,
            long offset,
            long length,
            File previewFile) throws IOException {
        return stageVideoAndSaveInternal(
                context,
                wallpaperId,
                title,
                sourceFile,
                offset,
                length,
                previewFile,
                null,
                -1,
                -1);
    }

    public static VideoWallpaperState stageVideoAndSave(
            Context context,
            String wallpaperId,
            String title,
            File sourceFile,
            long offset,
            long length,
            File previewFile,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY) throws IOException {
        return stageVideoAndSave(
                context,
                wallpaperId,
                title,
                sourceFile,
                offset,
                length,
                previewFile,
                fillMode,
                anchorZoom,
                anchorX,
                anchorY,
                -1,
                -1);
    }

    public static VideoWallpaperState stageVideoAndSave(
            Context context,
            String wallpaperId,
            String title,
            File sourceFile,
            long offset,
            long length,
            File previewFile,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY,
            int anchorPage,
            int homeScrollPages) throws IOException {
        return stageVideoAndSave(
                context,
                wallpaperId,
                title,
                sourceFile,
                offset,
                length,
                previewFile,
                DualFraming.legacySingle(fillMode, anchorZoom, anchorX, anchorY),
                anchorPage,
                homeScrollPages);
    }

    public static VideoWallpaperState stageVideoAndSave(
            Context context,
            String wallpaperId,
            String title,
            File sourceFile,
            long offset,
            long length,
            File previewFile,
            DualFraming dualFraming,
            int anchorPage,
            int homeScrollPages) throws IOException {
        return stageVideoAndSaveInternal(
                context,
                wallpaperId,
                title,
                sourceFile,
                offset,
                length,
                previewFile,
                dualFraming != null ? dualFraming : DualFraming.DEFAULT,
                anchorPage,
                homeScrollPages);
    }

    private static VideoWallpaperState stageVideoAndSaveInternal(
            Context context,
            String wallpaperId,
            String title,
            File sourceFile,
            long offset,
            long length,
            File previewFile,
            DualFraming explicitFraming,
            int anchorPage,
            int homeScrollPages) throws IOException {
        if (context == null) {
            throw new IOException(SceneLocale.tr("应用上下文不可用", "Application context unavailable"));
        }
        if (sourceFile == null
                || !sourceFile.isFile()
                || Files.isSymbolicLink(sourceFile.toPath())) {
            throw new IOException(SceneLocale.tr("找不到视频壁纸源文件", "Video wallpaper source file not found"));
        }
        final long fileLength = sourceFile.length();
        final long safeOffset = Math.max(0L, offset);
        final long copyLength = length > 0L ? length : (fileLength - safeOffset);
        if (safeOffset > fileLength || copyLength <= 0L || copyLength > fileLength - safeOffset) {
            throw new IOException(SceneLocale.tr("视频源数据范围无效", "Invalid video source byte range"));
        }

        final File dir = storageDirectory(context);
        if (dir == null) {
            throw new IOException(SceneLocale.tr("无法访问设备加密存储目录", "Unable to access device-encrypted storage"));
        }
        if (Files.isSymbolicLink(dir.toPath())) {
            throw new IOException(SceneLocale.tr("壁纸存储目录不可用", "Wallpaper storage directory is unavailable"));
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException(SceneLocale.tr("无法创建壁纸存储目录", "Failed to create wallpaper storage directory"));
        }

        VideoWallpaperMediaHelper.checkAvailableSpace(dir, copyLength);

        final String token = System.currentTimeMillis()
                + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        final String stagedName = MEDIA_PREFIX + token + MEDIA_SUFFIX;
        final String tmpName = stagedName + ".tmp";
        final File tmpFile = new File(dir, tmpName);
        final File stagedFile = new File(dir, stagedName);

        ACTIVE_STAGING_FILES.add(tmpName);
        ACTIVE_STAGING_FILES.add(stagedName);
        final VideoWallpaperState committed;
        try {
            boolean moved = false;
            try {
                VideoWallpaperMediaHelper.copyRangeSync(sourceFile, safeOffset, copyLength, tmpFile);
                VideoWallpaperMediaHelper.moveAtomicOrReplace(tmpFile, stagedFile);
                moved = true;
            } finally {
                if (!moved) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                    //noinspection ResultOfMethodCallIgnored
                    stagedFile.delete();
                }
            }

            final int[] palette = extractPalette(previewFile, stagedFile);
            final File stateFile = new File(dir, STATE_FILE_NAME);
            final String safeId = wallpaperId != null ? wallpaperId : "";
            final String[] prevStagedName = {null};
            committed = SceneIo.withCrossProcessLock(
                    SceneIo.lockFileFor(stateFile),
                    IO_LOCK,
                    () -> {
                        if (!stagedFile.isFile() || stagedFile.length() != copyLength) {
                            return null;
                        }
                        final VideoWallpaperState current = load(stateFile, context);
                        if (current.videoPath != null && !current.videoPath.isEmpty()) {
                            final File prevFile = new File(current.videoPath);
                            if (isPathWithinDirectory(dir, prevFile)) {
                                prevStagedName[0] = prevFile.getName();
                            }
                        }
                        final Builder b = current.toBuilder()
                                .revision(current.revision + 1L)
                                .applyEpoch(current.applyEpoch + 1L)
                                .wallpaperType(SceneConfig.TYPE_VIDEO)
                                .wallpaperId(safeId)
                                .title(title != null ? title : "")
                                .videoSource(stagedFile.getAbsolutePath(), 0L, copyLength)
                                .updatedAt(System.currentTimeMillis());
                        applyAnchorForStaging(
                                b,
                                current,
                                SceneConfig.TYPE_VIDEO,
                                safeId,
                                explicitFraming,
                                anchorPage,
                                homeScrollPages);
                        applyExtractedPalette(b, palette);
                        final VideoWallpaperState next = b.build();
                        if (!SceneIo.writeAtomicUtf8(
                                stateFile, next.toJson().toString(), TAG, "stageVideoWallpaper")) {
                            return null;
                        }
                        return next;
                    },
                    null,
                    TAG,
                    "stageVideoWallpaper");
            if (committed != null) {
                pruneStaleMediaFiles(dir, stagedName, prevStagedName[0], STAGING_GRACE_WINDOW_MS);
            }
        } finally {
            ACTIVE_STAGING_FILES.remove(tmpName);
            ACTIVE_STAGING_FILES.remove(stagedName);
        }

        if (committed == null) {
            //noinspection ResultOfMethodCallIgnored
            stagedFile.delete();
            throw new IOException(SceneLocale.tr("保存视频壁纸配置失败", "Failed to save video wallpaper settings"));
        }
        notifyStateUpdated(context);
        return committed;
    }

    public static VideoWallpaperState saveSceneOrWeb(
            Context context,
            String wallpaperType,
            String wallpaperId,
            String title,
            File entryFile,
            File previewFile) throws IOException {
        return saveSceneOrWebInternal(
                context,
                wallpaperType,
                wallpaperId,
                title,
                entryFile,
                previewFile,
                null,
                -1,
                -1);
    }

    public static VideoWallpaperState saveSceneOrWeb(
            Context context,
            String wallpaperType,
            String wallpaperId,
            String title,
            File entryFile,
            File previewFile,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY) throws IOException {
        return saveSceneOrWeb(
                context,
                wallpaperType,
                wallpaperId,
                title,
                entryFile,
                previewFile,
                fillMode,
                anchorZoom,
                anchorX,
                anchorY,
                -1,
                -1);
    }

    public static VideoWallpaperState saveSceneOrWeb(
            Context context,
            String wallpaperType,
            String wallpaperId,
            String title,
            File entryFile,
            File previewFile,
            int fillMode,
            float anchorZoom,
            float anchorX,
            float anchorY,
            int anchorPage,
            int homeScrollPages) throws IOException {
        return saveSceneOrWeb(
                context,
                wallpaperType,
                wallpaperId,
                title,
                entryFile,
                previewFile,
                DualFraming.legacySingle(fillMode, anchorZoom, anchorX, anchorY),
                anchorPage,
                homeScrollPages);
    }

    public static VideoWallpaperState saveSceneOrWeb(
            Context context,
            String wallpaperType,
            String wallpaperId,
            String title,
            File entryFile,
            File previewFile,
            DualFraming dualFraming,
            int anchorPage,
            int homeScrollPages) throws IOException {
        return saveSceneOrWebInternal(
                context,
                wallpaperType,
                wallpaperId,
                title,
                entryFile,
                previewFile,
                dualFraming != null ? dualFraming : DualFraming.DEFAULT,
                anchorPage,
                homeScrollPages);
    }

    private static VideoWallpaperState saveSceneOrWebInternal(
            Context context,
            String wallpaperType,
            String wallpaperId,
            String title,
            File entryFile,
            File previewFile,
            DualFraming explicitFraming,
            int anchorPage,
            int homeScrollPages) throws IOException {
        if (context == null) {
            throw new IOException(SceneLocale.tr("应用上下文不可用", "Application context unavailable"));
        }
        final String normalizedType = normalizeWallpaperType(wallpaperType);
        if (!SceneConfig.TYPE_SCENE.equals(normalizedType)
                && !SceneConfig.TYPE_WEB.equals(normalizedType)) {
            throw new IOException(SceneLocale.tr("不支持的桌面壁纸类型", "Unsupported live wallpaper type"));
        }
        if (entryFile == null
                || Files.isSymbolicLink(entryFile.toPath())
                || !SceneConfig.wallpaperSourceExists(
                        normalizedType, entryFile.getAbsolutePath(), 0L, 0L)) {
            throw new IOException(SceneLocale.tr("找不到有效的壁纸入口文件", "Valid wallpaper entry file not found"));
        }
        final File dir = storageDirectory(context);
        if (dir == null || Files.isSymbolicLink(dir.toPath())) {
            throw new IOException(SceneLocale.tr("无法访问壁纸配置目录", "Unable to access wallpaper config directory"));
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException(SceneLocale.tr("无法创建壁纸配置目录", "Failed to create wallpaper config directory"));
        }
        final int[] palette = extractPalette(previewFile, null);
        final File stateFile = new File(dir, STATE_FILE_NAME);
        final String safeId = wallpaperId != null ? wallpaperId : "";
        final VideoWallpaperState committed = SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(stateFile),
                IO_LOCK,
                () -> {
                    final VideoWallpaperState current = load(stateFile, context);
                    final Builder b = current.toBuilder()
                            .revision(current.revision + 1L)
                            .applyEpoch(current.applyEpoch + 1L)
                            .wallpaperType(normalizedType)
                            .wallpaperId(safeId)
                            .title(title != null ? title : "")
                            .videoSource(entryFile.getAbsolutePath(), 0L, 0L)
                            .updatedAt(System.currentTimeMillis());
                    applyAnchorForStaging(
                            b,
                            current,
                            normalizedType,
                            safeId,
                            explicitFraming,
                            anchorPage,
                            homeScrollPages);
                    applyExtractedPalette(b, palette);
                    final VideoWallpaperState next = b.build();
                    if (!SceneIo.writeAtomicUtf8(
                            stateFile, next.toJson().toString(), TAG, "saveSceneOrWebWallpaper")) {
                        return null;
                    }
                    pruneStaleMediaFiles(dir, null);
                    return next;
                },
                null,
                TAG,
                "saveSceneOrWebWallpaper");
        if (committed == null) {
            throw new IOException(SceneLocale.tr("保存桌面壁纸配置失败", "Failed to save live wallpaper settings"));
        }
        notifyStateUpdated(context);
        return committed;
    }

    private static void applyAnchorForStaging(
            Builder builder,
            VideoWallpaperState current,
            String nextType,
            String nextId,
            DualFraming explicitFraming,
            int anchorPage,
            int homeScrollPages) {
        if (explicitFraming != null) {
            builder.dualFraming(explicitFraming);
            if (homeScrollPages >= 0) {
                builder.homeScrollPages(homeScrollPages);
            }
            if (anchorPage >= 0) {
                builder.anchorPage(anchorPage);
            }
        } else if (!current.wallpaperId.equals(nextId) || !current.wallpaperType.equals(nextType)) {
            builder.resetAnchorViewport();
        }
    }

    public static VideoWallpaperState applyPlaylistEntry(
            Context context, WallpaperPlaylist.Entry entry) {
        return applyPlaylistEntryInternal(context, entry, null);
    }

    static boolean applyPlaylistEntryCommitted(
            Context context, WallpaperPlaylist.Entry entry) {
        final boolean[] outCommitted = {false};
        applyPlaylistEntryInternal(context, entry, outCommitted);
        return outCommitted[0];
    }

    private static VideoWallpaperState applyPlaylistEntryInternal(
            Context context, WallpaperPlaylist.Entry entry, boolean[] outCommitted) {
        if (context == null || entry == null || !entry.isSourceValid()) {
            return load(context);
        }
        final File file = stateFile(context);
        if (file == null) {
            return new VideoWallpaperState();
        }
        final File dir = file.getParentFile();
        final boolean[] wrote = {false};
        final String[] keepHolder = {null};
        final String[] prevStagedHolder = {null};
        final VideoWallpaperState committed = SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    final VideoWallpaperState current = load(file, context);
                    if (current.videoPath != null && !current.videoPath.isEmpty()) {
                        final File prevFile = new File(current.videoPath);
                        if (isPathWithinDirectory(dir, prevFile)) {
                            prevStagedHolder[0] = prevFile.getName();
                        }
                    }
                    final Builder b = current.toBuilder()
                            .revision(current.revision + 1L)
                            .applyEpoch(current.applyEpoch + 1L)
                            .wallpaperType(entry.getWallpaperType())
                            .wallpaperId(entry.getWallpaperId())
                            .title(entry.getTitle())
                            .videoSource(
                                    entry.getSourcePath(),
                                    entry.getSourceOffset(),
                                    entry.getSourceLength())
                            .resetAnchorViewport()
                            .updatedAt(System.currentTimeMillis());
                    if (entry.hasColors()) {
                        b.colors(
                                entry.getColorPrimary(),
                                entry.getColorSecondary(),
                                entry.getColorTertiary(),
                                entry.getColorHints());
                    } else {
                        b.clearColors();
                    }
                    final VideoWallpaperState next = b.build();
                    if (SceneIo.writeAtomicUtf8(
                            file, next.toJson().toString(), TAG, "applyPlaylistEntry")) {
                        final File entryFile = new File(entry.getSourcePath());
                        keepHolder[0] = isPathWithinDirectory(dir, entryFile)
                                ? entryFile.getName() : null;
                        wrote[0] = true;
                        return next;
                    }
                    return current;
                },
                null,
                TAG,
                "applyPlaylistEntry");
        if (outCommitted != null) {
            outCommitted[0] = wrote[0];
        }
        if (wrote[0]) {
            pruneStaleMediaFiles(dir, keepHolder[0], prevStagedHolder[0], STAGING_GRACE_WINDOW_MS);
            notifyStateUpdated(context);
            return committed;
        }
        return committed != null ? committed : load(file, context);
    }

    public static void notifyPropertiesUpdated(Context context) {
        if (context != null) {
            notifyStateUpdated(context);
        }
    }

    public static boolean clearStagedMedia(Context context) {
        if (context == null) {
            return false;
        }
        final File dir = storageDirectory(context);
        final File file = stateFile(context);
        if (dir == null || file == null) {
            return false;
        }
        final String[] prevStagedHolder = {null};
        final Boolean cleared = SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    final VideoWallpaperState current = load(file, context);
                    if (current.videoPath != null && !current.videoPath.isEmpty()) {
                        final File prevFile = new File(current.videoPath);
                        if (isPathWithinDirectory(dir, prevFile)) {
                            prevStagedHolder[0] = prevFile.getName();
                        }
                    }
                    final VideoWallpaperState next = current.toBuilder()
                            .revision(current.revision + 1L)
                            .applyEpoch(current.applyEpoch + 1L)
                            .wallpaperType(SceneConfig.TYPE_VIDEO)
                            .wallpaperId("")
                            .title("")
                            .videoSource("", 0L, 0L)
                            .resetAnchorViewport()
                            .clearColors()
                            .updatedAt(System.currentTimeMillis())
                            .build();
                    return SceneIo.writeAtomicUtf8(
                            file, next.toJson().toString(), TAG, "clearVideoWallpaper");
                },
                Boolean.FALSE,
                TAG,
                "clearVideoWallpaper");
        if (Boolean.TRUE.equals(cleared)) {
            pruneStaleMediaFiles(dir, null, prevStagedHolder[0], STAGING_GRACE_WINDOW_MS);
            notifyStateUpdated(context);
            return true;
        }
        return false;
    }

    static void pruneStaleMediaFiles(File dir, String keepFileName) {
        pruneStaleMediaFiles(dir, keepFileName, null, 0L);
    }

    static void pruneStaleMediaFiles(
            File dir, String keepFileName, String supersededFileName, long graceWindowMs) {
        if (dir == null || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) {
            return;
        }
        final File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        final long nowMs = System.currentTimeMillis();
        for (File child : children) {
            if (child == null || Files.isSymbolicLink(child.toPath()) || !child.isFile()) {
                continue;
            }
            final String name = child.getName();
            if (!name.startsWith(MEDIA_PREFIX) || ACTIVE_STAGING_FILES.contains(name)) {
                continue;
            }
            final boolean isStagedMedia =
                    name.endsWith(MEDIA_SUFFIX) && !name.equals(keepFileName);
            final boolean isStaleTmp = name.endsWith(".tmp");
            if (!isStagedMedia && !isStaleTmp) {
                continue;
            }
            final boolean isSuperseded = supersededFileName != null
                    && name.equals(supersededFileName)
                    && !name.equals(keepFileName);
            if (!isSuperseded
                    && graceWindowMs > 0L
                    && Math.abs(nowMs - child.lastModified()) < graceWindowMs) {
                continue;
            }
            VideoWallpaperMediaHelper.deleteQuietly(child);
        }
    }

    private static void applyExtractedPalette(Builder builder, int[] palette) {
        if (palette != null && palette.length >= 3) {
            final int hints = palette.length >= 4 ? palette[3] : 0;
            builder.colors(palette[0], palette[1], palette[2], hints);
        } else {
            builder.clearColors();
        }
    }

    public static int[] extractPalette(File previewFile, File stagedVideo) {
        return VideoWallpaperMediaHelper.extractPalette(previewFile, stagedVideo);
    }

    private static void notifyStateUpdated(Context context) {
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        try {
            final Intent intent = new Intent(ACTION_VIDEO_WALLPAPER_UPDATED);
            intent.setPackage(target.getPackageName());
            target.sendBroadcast(intent);
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
    }
}
