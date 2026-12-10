package cn.mirage.scene;

import android.content.Intent;
import android.os.Bundle;
import androidx.annotation.NonNull;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;
import java.util.UUID;

/**
 * Immutable configuration and deterministic parameter helpers for offline wallpaper baking
 * ({@code scene}, {@code web}, or {@code video} wallpaper into a low-power SDR MP4 video wallpaper).
 */
public final class WallpaperBakeConfig {
    public static final int MIN_DIMENSION = 256;
    public static final int MAX_WIDTH = 2160;
    public static final int MAX_HEIGHT = 3840;
    public static final int MAX_LONG_EDGE = 3840;
    public static final int MAX_SHORT_EDGE = 2160;
    public static final int MIN_FPS = 15;
    public static final int MAX_FPS = 60;
    public static final int FPS_KEEP_SOURCE = 0;
    public static final int MIN_DURATION_SEC = 3;
    public static final int MAX_DURATION_SEC = 300;
    public static final int DURATION_FULL_SOURCE = 0;
    public static final int MIN_WARMUP_SEC = 0;
    public static final int MAX_WARMUP_SEC = 60;

    public static final int DEFAULT_SHORT_EDGE = 1080;
    public static final int DEFAULT_FPS = 30;
    public static final int DEFAULT_DURATION_SEC = 15;
    public static final int DEFAULT_WARMUP_SEC = 2;
    public static final float DEFAULT_POSITION = 0.5f;

    static final String EXTRA_TYPE = "bake_type";
    static final String EXTRA_SOURCE_PATH = "bake_source_path";
    static final String EXTRA_SOURCE_OFFSET = "bake_source_offset";
    static final String EXTRA_SOURCE_LENGTH = "bake_source_length";
    static final String EXTRA_SOURCE_ID = "bake_source_id";
    static final String EXTRA_TITLE = "bake_title";
    static final String EXTRA_DESCRIPTION = "bake_description";
    static final String EXTRA_RATING = "bake_rating";
    static final String EXTRA_SOURCE_DIR = "bake_source_dir";
    static final String EXTRA_WIDTH = "bake_width";
    static final String EXTRA_HEIGHT = "bake_height";
    static final String EXTRA_FPS = "bake_fps";
    static final String EXTRA_DURATION_SEC = "bake_duration_sec";
    static final String EXTRA_WARMUP_SEC = "bake_warmup_sec";
    static final String EXTRA_BITRATE_BPS = "bake_bitrate_bps";
    static final String EXTRA_INCLUDE_AUDIO = "bake_include_audio";
    static final String EXTRA_VOLUME = "bake_volume";
    static final String EXTRA_FILL_MODE = "bake_fill_mode";
    static final String EXTRA_JOB_ID = "bake_job_id";
    static final String EXTRA_OUTPUT_DIR = "bake_output_dir";
    static final String EXTRA_POSITION_X = "bake_position_x";
    static final String EXTRA_POSITION_Y = "bake_position_y";
    static final String EXTRA_USE_HEVC = "bake_use_hevc";

    private final String wallpaperType;
    private final String sourcePath;
    private final long sourceOffset;
    private final long sourceLength;
    private final String sourceId;
    private final String title;
    private final String description;
    private final String rating;
    private final String sourceDir;
    private final int width;
    private final int height;
    private final int fps;
    private final int durationSeconds;
    private final int warmupSeconds;
    private final int bitrateBps;
    private final boolean includeAudio;
    private final float volume;
    private final int fillMode;
    private final String jobId;
    private final String outputDir;
    private final float positionX;
    private final float positionY;
    private final boolean useHevc;

    public WallpaperBakeConfig(
            String wallpaperType,
            String sourcePath,
            String sourceId,
            String title,
            String description,
            String sourceDir,
            int width,
            int height,
            int fps,
            int durationSeconds,
            int warmupSeconds,
            int bitrateBps,
            boolean includeAudio,
            float volume,
            int fillMode) {
        this(
                wallpaperType,
                sourcePath,
                sourceId,
                title,
                description,
                "Everyone",
                sourceDir,
                width,
                height,
                fps,
                durationSeconds,
                warmupSeconds,
                bitrateBps,
                includeAudio,
                volume,
                fillMode);
    }

    public WallpaperBakeConfig(
            String wallpaperType,
            String sourcePath,
            String sourceId,
            String title,
            String description,
            String rating,
            String sourceDir,
            int width,
            int height,
            int fps,
            int durationSeconds,
            int warmupSeconds,
            int bitrateBps,
            boolean includeAudio,
            float volume,
            int fillMode) {
        this(
                wallpaperType,
                sourcePath,
                sourceId,
                title,
                description,
                rating,
                sourceDir,
                width,
                height,
                fps,
                durationSeconds,
                warmupSeconds,
                bitrateBps,
                includeAudio,
                volume,
                fillMode,
                "",
                "");
    }

    public WallpaperBakeConfig(
            String wallpaperType,
            String sourcePath,
            String sourceId,
            String title,
            String description,
            String rating,
            String sourceDir,
            int width,
            int height,
            int fps,
            int durationSeconds,
            int warmupSeconds,
            int bitrateBps,
            boolean includeAudio,
            float volume,
            int fillMode,
            String jobId,
            String outputDir) {
        this(
                wallpaperType,
                sourcePath,
                sourceId,
                title,
                description,
                rating,
                sourceDir,
                width,
                height,
                fps,
                durationSeconds,
                warmupSeconds,
                bitrateBps,
                includeAudio,
                volume,
                fillMode,
                jobId,
                outputDir,
                DEFAULT_POSITION,
                DEFAULT_POSITION);
    }

    public WallpaperBakeConfig(
            String wallpaperType,
            String sourcePath,
            String sourceId,
            String title,
            String description,
            String rating,
            String sourceDir,
            int width,
            int height,
            int fps,
            int durationSeconds,
            int warmupSeconds,
            int bitrateBps,
            boolean includeAudio,
            float volume,
            int fillMode,
            String jobId,
            String outputDir,
            float positionX,
            float positionY) {
        this(
                wallpaperType,
                sourcePath,
                0L,
                0L,
                sourceId,
                title,
                description,
                rating,
                sourceDir,
                width,
                height,
                fps,
                durationSeconds,
                warmupSeconds,
                bitrateBps,
                includeAudio,
                volume,
                fillMode,
                jobId,
                outputDir,
                positionX,
                positionY);
    }

    public WallpaperBakeConfig(
            String wallpaperType,
            String sourcePath,
            long sourceOffset,
            long sourceLength,
            String sourceId,
            String title,
            String description,
            String rating,
            String sourceDir,
            int width,
            int height,
            int fps,
            int durationSeconds,
            int warmupSeconds,
            int bitrateBps,
            boolean includeAudio,
            float volume,
            int fillMode,
            String jobId,
            String outputDir,
            float positionX,
            float positionY) {
        this(
                wallpaperType,
                sourcePath,
                sourceOffset,
                sourceLength,
                sourceId,
                title,
                description,
                rating,
                sourceDir,
                width,
                height,
                fps,
                durationSeconds,
                warmupSeconds,
                bitrateBps,
                includeAudio,
                volume,
                fillMode,
                jobId,
                outputDir,
                positionX,
                positionY,
                false);
    }

    public WallpaperBakeConfig(
            String wallpaperType,
            String sourcePath,
            long sourceOffset,
            long sourceLength,
            String sourceId,
            String title,
            String description,
            String rating,
            String sourceDir,
            int width,
            int height,
            int fps,
            int durationSeconds,
            int warmupSeconds,
            int bitrateBps,
            boolean includeAudio,
            float volume,
            int fillMode,
            String jobId,
            String outputDir,
            float positionX,
            float positionY,
            boolean useHevc) {
        final String normalizedType = SceneConfig.normalizeType(wallpaperType);
        if (SceneConfig.TYPE_WEB.equals(normalizedType)) {
            this.wallpaperType = SceneConfig.TYPE_WEB;
        } else if (SceneConfig.TYPE_VIDEO.equals(normalizedType)) {
            this.wallpaperType = SceneConfig.TYPE_VIDEO;
        } else {
            this.wallpaperType = SceneConfig.TYPE_SCENE;
        }
        final boolean isVideo = SceneConfig.TYPE_VIDEO.equals(this.wallpaperType);
        this.sourcePath = sourcePath != null ? sourcePath : "";
        this.sourceOffset = Math.max(0L, sourceOffset);
        this.sourceLength = Math.max(0L, sourceLength);
        this.sourceId = sourceId != null ? sourceId : "";
        this.title = title != null && !title.trim().isEmpty()
                ? title.trim()
                : SceneLocale.tr("已烘焙壁纸", "Baked wallpaper");
        this.description = description != null ? description : "";
        this.rating = rating != null && !rating.trim().isEmpty() ? rating.trim() : "Everyone";
        this.sourceDir = sourceDir != null ? sourceDir : "";
        final boolean landscape = width > height;
        this.width = makeEvenDimension(width, MIN_DIMENSION, landscape ? MAX_LONG_EDGE : MAX_SHORT_EDGE);
        this.height = makeEvenDimension(height, MIN_DIMENSION, landscape ? MAX_SHORT_EDGE : MAX_LONG_EDGE);
        this.fps = (isVideo && fps <= 0) ? FPS_KEEP_SOURCE : clampFps(fps);
        this.durationSeconds = (isVideo && durationSeconds <= 0)
                ? DURATION_FULL_SOURCE
                : clampDurationSeconds(durationSeconds);
        this.warmupSeconds = isVideo ? 0 : clampWarmupSeconds(warmupSeconds);
        this.useHevc = useHevc;
        this.bitrateBps = bitrateBps > 0
                ? clampBitrate(bitrateBps)
                : defaultBitrate(this.width, this.height, this.fps > 0 ? this.fps : DEFAULT_FPS, useHevc);
        this.includeAudio = includeAudio;
        this.volume = SceneConfig.clampVolume(volume);
        this.fillMode = SceneConfig.clampFillMode(fillMode);
        this.jobId = jobId != null ? jobId.trim() : "";
        this.outputDir = outputDir != null ? outputDir.trim() : "";
        this.positionX = clampPosition(positionX);
        this.positionY = clampPosition(positionY);
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder()
                .wallpaperType(wallpaperType)
                .sourcePath(sourcePath)
                .sourceRange(sourceOffset, sourceLength)
                .sourceId(sourceId)
                .title(title)
                .description(description)
                .rating(rating)
                .sourceDir(sourceDir)
                .dimensions(width, height)
                .fps(fps)
                .durationSeconds(durationSeconds)
                .warmupSeconds(warmupSeconds)
                .bitrateBps(bitrateBps)
                .includeAudio(includeAudio)
                .volume(volume)
                .fillMode(fillMode)
                .jobId(jobId)
                .outputDir(outputDir)
                .position(positionX, positionY)
                .useHevc(useHevc);
    }

    public static final class Builder {
        private String wallpaperType = SceneConfig.TYPE_SCENE;
        private String sourcePath = "";
        private long sourceOffset = 0L;
        private long sourceLength = 0L;
        private String sourceId = "";
        private String title = "";
        private String description = "";
        private String rating = "Everyone";
        private String sourceDir = "";
        private int width = DEFAULT_SHORT_EDGE;
        private int height = 1920;
        private int fps = DEFAULT_FPS;
        private int durationSeconds = DEFAULT_DURATION_SEC;
        private int warmupSeconds = DEFAULT_WARMUP_SEC;
        private int bitrateBps = 0;
        private boolean includeAudio = true;
        private float volume = SceneConfig.DEFAULT_VOLUME;
        private int fillMode = SceneConfig.DEFAULT_FILL_MODE;
        private String jobId = "";
        private String outputDir = "";
        private float positionX = DEFAULT_POSITION;
        private float positionY = DEFAULT_POSITION;
        private boolean useHevc = false;

        public Builder wallpaperType(String wallpaperType) {
            this.wallpaperType = wallpaperType;
            return this;
        }

        public Builder sourcePath(String sourcePath) {
            this.sourcePath = sourcePath;
            return this;
        }

        public Builder sourceRange(long sourceOffset, long sourceLength) {
            this.sourceOffset = sourceOffset;
            this.sourceLength = sourceLength;
            return this;
        }

        public Builder sourceId(String sourceId) {
            this.sourceId = sourceId;
            return this;
        }

        public Builder title(String title) {
            this.title = title;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder rating(String rating) {
            this.rating = rating;
            return this;
        }

        public Builder sourceDir(String sourceDir) {
            this.sourceDir = sourceDir;
            return this;
        }

        public Builder dimensions(int width, int height) {
            this.width = width;
            this.height = height;
            return this;
        }

        public Builder fps(int fps) {
            this.fps = fps;
            return this;
        }

        public Builder durationSeconds(int durationSeconds) {
            this.durationSeconds = durationSeconds;
            return this;
        }

        public Builder warmupSeconds(int warmupSeconds) {
            this.warmupSeconds = warmupSeconds;
            return this;
        }

        public Builder bitrateBps(int bitrateBps) {
            this.bitrateBps = bitrateBps;
            return this;
        }

        public Builder includeAudio(boolean includeAudio) {
            this.includeAudio = includeAudio;
            return this;
        }

        public Builder volume(float volume) {
            this.volume = volume;
            return this;
        }

        public Builder fillMode(int fillMode) {
            this.fillMode = fillMode;
            return this;
        }

        public Builder jobId(String jobId) {
            this.jobId = jobId;
            return this;
        }

        public Builder outputDir(String outputDir) {
            this.outputDir = outputDir;
            return this;
        }

        public Builder position(float positionX, float positionY) {
            this.positionX = positionX;
            this.positionY = positionY;
            return this;
        }

        public Builder useHevc(boolean useHevc) {
            this.useHevc = useHevc;
            return this;
        }

        @NonNull
        public WallpaperBakeConfig build() {
            return new WallpaperBakeConfig(
                    wallpaperType,
                    sourcePath,
                    sourceOffset,
                    sourceLength,
                    sourceId,
                    title,
                    description,
                    rating,
                    sourceDir,
                    width,
                    height,
                    fps,
                    durationSeconds,
                    warmupSeconds,
                    bitrateBps,
                    includeAudio,
                    volume,
                    fillMode,
                    jobId,
                    outputDir,
                    positionX,
                    positionY,
                    useHevc);
        }
    }

    public static float clampPosition(float value) {
        if (!Float.isFinite(value)) {
            return DEFAULT_POSITION;
        }
        return Math.max(0.0f, Math.min(1.0f, value));
    }

    public static int makeEvenDimension(int dim, int min, int max) {
        final int evenMin = (Math.max(2, min) + 1) & ~1;
        final int evenMax = Math.max(evenMin, max & ~1);
        final int clamped = Math.max(evenMin, Math.min(evenMax, dim));
        return Math.max(evenMin, clamped & ~1);
    }

    public static int clampFps(int fps) {
        return Math.max(MIN_FPS, Math.min(MAX_FPS, fps));
    }

    public static int clampDurationSeconds(int seconds) {
        return Math.max(MIN_DURATION_SEC, Math.min(MAX_DURATION_SEC, seconds));
    }

    public static int clampWarmupSeconds(int seconds) {
        return Math.max(MIN_WARMUP_SEC, Math.min(MAX_WARMUP_SEC, seconds));
    }

    /** Returns true when user-supplied video duration (in seconds) is within supported bounds. */
    public static boolean isValidCustomDuration(int seconds) {
        return seconds >= MIN_DURATION_SEC && seconds <= MAX_DURATION_SEC;
    }

    /** Returns true when user-supplied warmup duration (in seconds) is within supported bounds. */
    public static boolean isValidCustomWarmup(int seconds) {
        return seconds >= MIN_WARMUP_SEC && seconds <= MAX_WARMUP_SEC;
    }

    public static int clampBitrate(int bps) {
        return Math.max(1_000_000, Math.min(30_000_000, bps));
    }

    public static int defaultBitrate(int width, int height, int fps) {
        return defaultBitrate(width, height, fps, false);
    }

    /**
     * Computes default target bitrate for {@code width x height @ fps}. HEVC uses ~0.68x of the
     * H.264 target bitrate to deliver equivalent or higher visual fidelity at ~30% smaller size.
     */
    public static int defaultBitrate(int width, int height, int fps, boolean useHevc) {
        final boolean landscape = width > height;
        final long w = makeEvenDimension(width, MIN_DIMENSION, landscape ? MAX_LONG_EDGE : MAX_SHORT_EDGE);
        final long h = makeEvenDimension(height, MIN_DIMENSION, landscape ? MAX_SHORT_EDGE : MAX_LONG_EDGE);
        final long f = clampFps(fps);
        final double bpp = useHevc ? 0.15 : 0.22;
        final long minBps = useHevc ? 1_500_000L : 2_000_000L;
        final long maxBps = useHevc ? 18_000_000L : 24_000_000L;
        final long raw = Math.round((double) w * (double) h * (double) f * bpp);
        return (int) Math.max(minBps, Math.min(maxBps, raw));
    }

    /**
     * Resolves an even {@code [width, height]} matching the device display aspect ratio
     * scaled to {@code shortEdgePx}.
     */
    public static int[] resolveResolutionForShortEdge(int shortEdgePx, int screenW, int screenH) {
        final int targetShort = makeEvenDimension(shortEdgePx, MIN_DIMENSION, MAX_SHORT_EDGE);
        if (screenW <= 0 || screenH <= 0) {
            final int fallbackLong = makeEvenDimension(
                    Math.round(targetShort * 16f / 9f), MIN_DIMENSION, MAX_LONG_EDGE);
            return new int[]{targetShort, fallbackLong};
        }
        final int srcShort = Math.min(screenW, screenH);
        final int srcLong = Math.max(screenW, screenH);
        final int[] scaled = resolveScaledEdges(targetShort, (double) srcLong / (double) srcShort);
        return screenW <= screenH
                ? new int[]{scaled[0], scaled[1]}
                : new int[]{scaled[1], scaled[0]};
    }

    /**
     * Resolves an even {@code [width, height]} matching the wallpaper's native aspect ratio
     * ({@code width / height}) for full-frame uncropped baking.
     */
    public static int[] resolveResolutionForAspect(
            int shortEdgePx, float contentAspect, int fallbackScreenW, int fallbackScreenH) {
        if (!Float.isFinite(contentAspect) || contentAspect < 0.05f || contentAspect > 20.0f) {
            return resolveResolutionForShortEdge(shortEdgePx, fallbackScreenW, fallbackScreenH);
        }
        final int targetShort = makeEvenDimension(shortEdgePx, MIN_DIMENSION, MAX_SHORT_EDGE);
        final boolean landscape = contentAspect >= 1.0f;
        final double longOverShort = landscape ? (double) contentAspect : (1.0 / (double) contentAspect);
        final int[] scaled = resolveScaledEdges(targetShort, longOverShort);
        return landscape
                ? new int[]{scaled[1], scaled[0]}
                : new int[]{scaled[0], scaled[1]};
    }

    /** Returns true when user-supplied custom bake dimensions are within supported bounds. */
    public static boolean isValidCustomResolution(int width, int height) {
        return width >= MIN_DIMENSION
                && height >= MIN_DIMENSION
                && Math.min(width, height) <= MAX_SHORT_EDGE
                && Math.max(width, height) <= MAX_LONG_EDGE;
    }

    /** Normalizes custom bake dimensions to even values within supported hardware bounds. */
    public static int[] resolveCustomResolution(int width, int height) {
        final boolean landscape = width > height;
        final int w = makeEvenDimension(width, MIN_DIMENSION, landscape ? MAX_LONG_EDGE : MAX_SHORT_EDGE);
        final int h = makeEvenDimension(height, MIN_DIMENSION, landscape ? MAX_SHORT_EDGE : MAX_LONG_EDGE);
        return new int[]{w, h};
    }

    /**
     * Resolves an even {@code [width, height]} matching the device's native physical resolution,
     * preserving exact pixels within hardware bounds and scaling proportionally if either edge
     * exceeds the encoder ceiling.
     */
    public static int[] resolveNativeResolution(int screenW, int screenH) {
        if (screenW <= 0 || screenH <= 0) {
            return new int[]{
                    makeEvenDimension(DEFAULT_SHORT_EDGE, MIN_DIMENSION, MAX_SHORT_EDGE),
                    makeEvenDimension(1920, MIN_DIMENSION, MAX_LONG_EDGE)
            };
        }
        final boolean landscape = screenW > screenH;
        final int srcShort = Math.min(screenW, screenH);
        final int srcLong = Math.max(screenW, screenH);
        if (srcShort <= MAX_SHORT_EDGE && srcLong <= MAX_LONG_EDGE) {
            final int shortEven = makeEvenDimension(srcShort, MIN_DIMENSION, MAX_SHORT_EDGE);
            final int longEven = makeEvenDimension(srcLong, MIN_DIMENSION, MAX_LONG_EDGE);
            return landscape ? new int[]{longEven, shortEven} : new int[]{shortEven, longEven};
        }
        final double scale = Math.min(
                (double) MAX_SHORT_EDGE / (double) srcShort,
                (double) MAX_LONG_EDGE / (double) srcLong);
        final int shortEven = makeEvenDimension(
                (int) Math.round(srcShort * scale), MIN_DIMENSION, MAX_SHORT_EDGE);
        final int longEven = makeEvenDimension(
                (int) Math.round(srcLong * scale), MIN_DIMENSION, MAX_LONG_EDGE);
        return landscape ? new int[]{longEven, shortEven} : new int[]{shortEven, longEven};
    }

    private static int[] resolveScaledEdges(int targetShort, double longOverShort) {
        int scaledShort = targetShort;
        final long rawLong = Math.round(scaledShort * longOverShort);
        int scaledLong;
        if (rawLong > MAX_LONG_EDGE) {
            scaledLong = MAX_LONG_EDGE;
            scaledShort = (int) Math.min(MAX_SHORT_EDGE, Math.round(scaledLong / longOverShort));
        } else {
            scaledLong = (int) Math.max(MIN_DIMENSION, rawLong);
        }
        scaledShort = makeEvenDimension(scaledShort, MIN_DIMENSION, MAX_SHORT_EDGE);
        scaledLong = makeEvenDimension(scaledLong, MIN_DIMENSION, MAX_LONG_EDGE);
        return new int[]{scaledShort, scaledLong};
    }

    /** Generates a local library folder ID matching Mirage's {@code local-[0-9a-f]{32}} layout. */
    public static String newBakedLocalId() {
        final String hex = UUID.randomUUID().toString().replace("-", "").toLowerCase(Locale.ROOT);
        return "local-" + hex;
    }

    /** Returns a copy of this configuration with {@code newJobId}. */
    public WallpaperBakeConfig withJobId(String newJobId) {
        return withJobIdAndOutputDir(newJobId, outputDir);
    }

    /** Returns a copy of this configuration with {@code newJobId} and {@code newOutputDir}. */
    public WallpaperBakeConfig withJobIdAndOutputDir(String newJobId, String newOutputDir) {
        final String cleanJob = newJobId != null ? newJobId.trim() : "";
        final String cleanOut = newOutputDir != null ? newOutputDir.trim() : "";
        if (cleanJob.equals(jobId) && cleanOut.equals(outputDir)) {
            return this;
        }
        return toBuilder()
                .jobId(cleanJob)
                .outputDir(cleanOut)
                .build();
    }

    public String getWallpaperType() {
        return wallpaperType;
    }

    public String getSourcePath() {
        return sourcePath;
    }

    public long getSourceOffset() {
        return sourceOffset;
    }

    public long getSourceLength() {
        return sourceLength;
    }

    public String getSourceId() {
        return sourceId;
    }

    public String getTitle() {
        return title;
    }

    public String getDescription() {
        return description;
    }

    public String getRating() {
        return rating;
    }

    public String getSourceDir() {
        return sourceDir;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getFps() {
        return fps;
    }

    public int getDurationSeconds() {
        return durationSeconds;
    }

    public int getWarmupSeconds() {
        return warmupSeconds;
    }

    public int getBitrateBps() {
        return bitrateBps;
    }

    public boolean isIncludeAudio() {
        return includeAudio;
    }

    public float getVolume() {
        return volume;
    }

    public int getFillMode() {
        return fillMode;
    }

    public String getJobId() {
        return jobId;
    }

    public String getOutputDir() {
        return outputDir;
    }

    public float getPositionX() {
        return positionX;
    }

    public float getPositionY() {
        return positionY;
    }

    public boolean isUseHevc() {
        return useHevc;
    }

    public boolean hasCustomOutputDir() {
        return !outputDir.isEmpty();
    }

    public boolean isValid() {
        return !sourcePath.isEmpty();
    }

    public void putExtras(Intent intent) {
        if (intent == null) {
            return;
        }
        intent.putExtras(toBundle());
    }

    public Bundle toBundle() {
        final Bundle bundle = new Bundle();
        bundle.putString(EXTRA_TYPE, wallpaperType);
        bundle.putString(EXTRA_SOURCE_PATH, sourcePath);
        bundle.putLong(EXTRA_SOURCE_OFFSET, sourceOffset);
        bundle.putLong(EXTRA_SOURCE_LENGTH, sourceLength);
        bundle.putString(EXTRA_SOURCE_ID, sourceId);
        bundle.putString(EXTRA_TITLE, title);
        bundle.putString(EXTRA_DESCRIPTION, description);
        bundle.putString(EXTRA_RATING, rating);
        bundle.putString(EXTRA_SOURCE_DIR, sourceDir);
        bundle.putInt(EXTRA_WIDTH, width);
        bundle.putInt(EXTRA_HEIGHT, height);
        bundle.putInt(EXTRA_FPS, fps);
        bundle.putInt(EXTRA_DURATION_SEC, durationSeconds);
        bundle.putInt(EXTRA_WARMUP_SEC, warmupSeconds);
        bundle.putInt(EXTRA_BITRATE_BPS, bitrateBps);
        bundle.putBoolean(EXTRA_INCLUDE_AUDIO, includeAudio);
        bundle.putFloat(EXTRA_VOLUME, volume);
        bundle.putInt(EXTRA_FILL_MODE, fillMode);
        bundle.putString(EXTRA_JOB_ID, jobId);
        bundle.putString(EXTRA_OUTPUT_DIR, outputDir);
        bundle.putFloat(EXTRA_POSITION_X, positionX);
        bundle.putFloat(EXTRA_POSITION_Y, positionY);
        bundle.putBoolean(EXTRA_USE_HEVC, useHevc);
        return bundle;
    }

    public static WallpaperBakeConfig fromIntent(Intent intent) {
        if (intent == null) {
            return null;
        }
        return fromBundle(intent.getExtras());
    }

    public static WallpaperBakeConfig fromBundle(Bundle bundle) {
        if (bundle == null) {
            return null;
        }
        final String path = bundle.getString(EXTRA_SOURCE_PATH);
        if (path == null || path.isEmpty()) {
            return null;
        }
        return new WallpaperBakeConfig(
                bundle.getString(EXTRA_TYPE),
                path,
                bundle.getLong(EXTRA_SOURCE_OFFSET, 0L),
                bundle.getLong(EXTRA_SOURCE_LENGTH, 0L),
                bundle.getString(EXTRA_SOURCE_ID),
                bundle.getString(EXTRA_TITLE),
                bundle.getString(EXTRA_DESCRIPTION),
                bundle.getString(EXTRA_RATING),
                bundle.getString(EXTRA_SOURCE_DIR),
                bundle.getInt(EXTRA_WIDTH, DEFAULT_SHORT_EDGE),
                bundle.getInt(EXTRA_HEIGHT, 1920),
                bundle.getInt(EXTRA_FPS, DEFAULT_FPS),
                bundle.getInt(EXTRA_DURATION_SEC, DEFAULT_DURATION_SEC),
                bundle.getInt(EXTRA_WARMUP_SEC, DEFAULT_WARMUP_SEC),
                bundle.getInt(EXTRA_BITRATE_BPS, 0),
                bundle.getBoolean(EXTRA_INCLUDE_AUDIO, true),
                bundle.getFloat(EXTRA_VOLUME, SceneConfig.DEFAULT_VOLUME),
                bundle.getInt(EXTRA_FILL_MODE, SceneConfig.DEFAULT_FILL_MODE),
                bundle.getString(EXTRA_JOB_ID),
                bundle.getString(EXTRA_OUTPUT_DIR),
                bundle.getFloat(EXTRA_POSITION_X, DEFAULT_POSITION),
                bundle.getFloat(EXTRA_POSITION_Y, DEFAULT_POSITION),
                bundle.getBoolean(EXTRA_USE_HEVC, false));
    }

    public JSONObject toJson() throws JSONException {
        final JSONObject json = new JSONObject();
        json.put(EXTRA_TYPE, wallpaperType);
        json.put(EXTRA_SOURCE_PATH, sourcePath);
        if (sourceOffset > 0L) {
            json.put(EXTRA_SOURCE_OFFSET, sourceOffset);
        }
        if (sourceLength > 0L) {
            json.put(EXTRA_SOURCE_LENGTH, sourceLength);
        }
        json.put(EXTRA_SOURCE_ID, sourceId);
        json.put(EXTRA_TITLE, title);
        json.put(EXTRA_DESCRIPTION, description);
        json.put(EXTRA_RATING, rating);
        json.put(EXTRA_SOURCE_DIR, sourceDir);
        json.put(EXTRA_WIDTH, width);
        json.put(EXTRA_HEIGHT, height);
        json.put(EXTRA_FPS, fps);
        json.put(EXTRA_DURATION_SEC, durationSeconds);
        json.put(EXTRA_WARMUP_SEC, warmupSeconds);
        json.put(EXTRA_BITRATE_BPS, bitrateBps);
        json.put(EXTRA_INCLUDE_AUDIO, includeAudio);
        json.put(EXTRA_VOLUME, (double) volume);
        json.put(EXTRA_FILL_MODE, fillMode);
        json.put(EXTRA_JOB_ID, jobId);
        json.put(EXTRA_OUTPUT_DIR, outputDir);
        json.put(EXTRA_POSITION_X, (double) positionX);
        json.put(EXTRA_POSITION_Y, (double) positionY);
        json.put(EXTRA_USE_HEVC, useHevc);
        return json;
    }

    public static WallpaperBakeConfig fromJson(JSONObject json) {
        if (json == null) {
            return null;
        }
        final String path = json.optString(EXTRA_SOURCE_PATH, "");
        if (path.isEmpty()) {
            return null;
        }
        return new WallpaperBakeConfig(
                json.optString(EXTRA_TYPE, SceneConfig.TYPE_SCENE),
                path,
                json.optLong(EXTRA_SOURCE_OFFSET, 0L),
                json.optLong(EXTRA_SOURCE_LENGTH, 0L),
                json.optString(EXTRA_SOURCE_ID, ""),
                json.optString(EXTRA_TITLE, ""),
                json.optString(EXTRA_DESCRIPTION, ""),
                json.optString(EXTRA_RATING, "Everyone"),
                json.optString(EXTRA_SOURCE_DIR, ""),
                json.optInt(EXTRA_WIDTH, DEFAULT_SHORT_EDGE),
                json.optInt(EXTRA_HEIGHT, 1920),
                json.optInt(EXTRA_FPS, DEFAULT_FPS),
                json.optInt(EXTRA_DURATION_SEC, DEFAULT_DURATION_SEC),
                json.optInt(EXTRA_WARMUP_SEC, DEFAULT_WARMUP_SEC),
                json.optInt(EXTRA_BITRATE_BPS, 0),
                json.optBoolean(EXTRA_INCLUDE_AUDIO, true),
                (float) json.optDouble(EXTRA_VOLUME, SceneConfig.DEFAULT_VOLUME),
                json.optInt(EXTRA_FILL_MODE, SceneConfig.DEFAULT_FILL_MODE),
                json.optString(EXTRA_JOB_ID, ""),
                json.optString(EXTRA_OUTPUT_DIR, ""),
                (float) json.optDouble(EXTRA_POSITION_X, DEFAULT_POSITION),
                (float) json.optDouble(EXTRA_POSITION_Y, DEFAULT_POSITION),
                json.optBoolean(EXTRA_USE_HEVC, false));
    }
}
