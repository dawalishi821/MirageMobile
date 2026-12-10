package cn.mirage.scene;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Locale;

/**
 * Probes source video wallpaper metadata (rotation-corrected display dimensions, frame rate,
 * duration, audio track capabilities, and HDR transfer characteristics) for both bake dialogs and
 * {@link VideoWallpaperBaker}.
 */
public final class VideoBakeProbe {
    public static final int TONE_MAP_NONE = 0;
    public static final int TONE_MAP_PQ = 1;
    public static final int TONE_MAP_HLG = 2;

    private static final String MIME_DOLBY_VISION = "video/dolby-vision";
    private static final String MIME_HEVC = "video/hevc";
    private static final String MIME_VP9 = "video/x-vnd.on2.vp9";
    private static final String MIME_AV1 = "video/av01";
    private static volatile MediaCodecInfo[] cachedCodecInfos;
    private static volatile Boolean cachedHwHevcEncodeSupported;

    private VideoBakeProbe() {
    }

    public static final class Info {
        public final int width;
        public final int height;
        public final int codedWidth;
        public final int codedHeight;
        public final int rotationDegrees;
        public final long durationMs;
        public final float fps;
        public final boolean hasAudio;
        public final String videoMime;
        public final String audioMime;
        public final int audioSampleRate;
        public final int audioChannels;
        public final int colorStandard;
        public final int colorTransfer;
        public final int colorRange;
        public final int videoProfile;
        public final int toneMapMode;
        public final String hdrLabel;

        public Info(
                int width,
                int height,
                int codedWidth,
                int codedHeight,
                int rotationDegrees,
                long durationMs,
                float fps,
                boolean hasAudio,
                String videoMime,
                String audioMime,
                int audioSampleRate,
                int audioChannels,
                int colorStandard,
                int colorTransfer,
                int colorRange,
                int videoProfile,
                int toneMapMode,
                String hdrLabel) {
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
            this.codedWidth = Math.max(0, codedWidth);
            this.codedHeight = Math.max(0, codedHeight);
            this.rotationDegrees = ((rotationDegrees % 360) + 360) % 360;
            this.durationMs = Math.max(0L, durationMs);
            this.fps = Float.isFinite(fps) && fps > 0f ? fps : 0f;
            this.hasAudio = hasAudio;
            this.videoMime = videoMime != null ? videoMime : "";
            this.audioMime = audioMime != null ? audioMime : "";
            this.audioSampleRate = Math.max(0, audioSampleRate);
            this.audioChannels = Math.max(0, audioChannels);
            this.colorStandard = colorStandard;
            this.colorTransfer = colorTransfer;
            this.colorRange = colorRange;
            this.videoProfile = videoProfile;
            this.toneMapMode = toneMapMode;
            this.hdrLabel = hdrLabel != null ? hdrLabel : "";
        }

        public boolean isValid() {
            return width > 0 && height > 0;
        }

        public float aspectRatio() {
            return width > 0 && height > 0 ? (float) width / (float) height : 0f;
        }

        public boolean isHdr() {
            return toneMapMode != TONE_MAP_NONE || !hdrLabel.isEmpty();
        }

        public boolean isDolbyVision() {
            return MIME_DOLBY_VISION.equalsIgnoreCase(videoMime);
        }

        public int roundedSourceFps() {
            return fps >= 1.0f ? Math.round(fps) : 0;
        }

        public String formatDurationShort() {
            if (durationMs <= 0L) {
                return "";
            }
            if (durationMs < 60_000L) {
                final double sec = durationMs / 1000.0;
                if (Math.abs(sec - Math.rint(sec)) < 0.05) {
                    return SceneLocale.trf("%d 秒", "%ds", Math.round(sec));
                }
                return SceneLocale.trf(
                        String.format(Locale.US, "%.1f 秒", sec),
                        String.format(Locale.US, "%.1fs", sec));
            }
            final long totalSec = Math.round(durationMs / 1000.0);
            final long min = totalSec / 60L;
            final long sec = totalSec % 60L;
            return String.format(Locale.US, "%d:%02d", min, sec);
        }

        public String formatSummary() {
            if (!isValid()) {
                return "";
            }
            final StringBuilder sb = new StringBuilder();
            sb.append(width).append(" × ").append(height);
            final int srcFps = roundedSourceFps();
            if (srcFps > 0) {
                sb.append(" · ").append(srcFps).append(" fps");
            }
            final String dur = formatDurationShort();
            if (!dur.isEmpty()) {
                sb.append(" · ").append(dur);
            }
            if (!hdrLabel.isEmpty()) {
                sb.append(" · ").append(hdrLabel).append(SceneLocale.tr("（自动转 SDR）", " (auto SDR)"));
            }
            return sb.toString();
        }
    }

    public static Info probe(String sourcePath, long sourceOffset, long sourceLength) {
        if (sourcePath == null || sourcePath.trim().isEmpty()) {
            return null;
        }
        final File file = new File(sourcePath);
        if (!file.isFile() || file.length() <= 0L) {
            return null;
        }
        final long safeOffset = Math.max(0L, sourceOffset);
        final long safeLength = Math.max(0L, sourceLength);

        int codedW = 0;
        int codedH = 0;
        int cropLeft = -1;
        int cropRight = -1;
        int cropTop = -1;
        int cropBottom = -1;
        int rotation = 0;
        long durationMs = 0L;
        float fps = 0f;
        boolean hasAudio = false;
        String videoMime = "";
        String audioMime = "";
        int audioSampleRate = 0;
        int audioChannels = 0;
        int colorStandard = 0;
        int colorTransfer = 0;
        int colorRange = 0;
        int videoProfile = 0;

        MediaExtractor extractor = null;
        try {
            extractor = new MediaExtractor();
            setExtractorDataSource(extractor, file, safeOffset, safeLength);
            final int trackCount = extractor.getTrackCount();
            for (int i = 0; i < trackCount; i++) {
                final MediaFormat fmt = extractor.getTrackFormat(i);
                final String mime = fmt != null ? fmt.getString(MediaFormat.KEY_MIME) : null;
                if (mime == null) {
                    continue;
                }
                if (videoMime.isEmpty() && mime.startsWith("video/")) {
                    videoMime = mime;
                    codedW = getFormatInt(fmt, MediaFormat.KEY_WIDTH, 0);
                    codedH = getFormatInt(fmt, MediaFormat.KEY_HEIGHT, 0);
                    cropLeft = getFormatInt(fmt, "crop-left", -1);
                    cropRight = getFormatInt(fmt, "crop-right", -1);
                    cropTop = getFormatInt(fmt, "crop-top", -1);
                    cropBottom = getFormatInt(fmt, "crop-bottom", -1);
                    rotation = getFormatInt(fmt, MediaFormat.KEY_ROTATION, 0);
                    final long durUs = getFormatLong(fmt, MediaFormat.KEY_DURATION, 0L);
                    if (durUs > 0L) {
                        durationMs = durUs / 1000L;
                    }
                    fps = getFormatFloat(fmt, MediaFormat.KEY_FRAME_RATE, 0f);
                    colorStandard = getFormatInt(fmt, MediaFormat.KEY_COLOR_STANDARD, 0);
                    colorTransfer = getFormatInt(fmt, MediaFormat.KEY_COLOR_TRANSFER, 0);
                    colorRange = getFormatInt(fmt, MediaFormat.KEY_COLOR_RANGE, 0);
                    videoProfile = getFormatInt(fmt, MediaFormat.KEY_PROFILE, 0);
                } else if (!hasAudio && mime.startsWith("audio/")) {
                    hasAudio = true;
                    audioMime = mime;
                    audioSampleRate = getFormatInt(fmt, MediaFormat.KEY_SAMPLE_RATE, 0);
                    audioChannels = getFormatInt(fmt, MediaFormat.KEY_CHANNEL_COUNT, 0);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall back to MediaMetadataRetriever below if extractor could not read all fields.
        } finally {
            if (extractor != null) {
                try {
                    extractor.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
        }

        if (codedW <= 0 || codedH <= 0 || durationMs <= 0L || fps <= 0f || colorTransfer == 0) {
            try (MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
                setRetrieverDataSource(retriever, file, safeOffset, safeLength);
                if (codedW <= 0) {
                    codedW = parseIntSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                }
                if (codedH <= 0) {
                    codedH = parseIntSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                }
                if (rotation == 0) {
                    rotation = parseIntSafe(
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
                }
                if (durationMs <= 0L) {
                    durationMs = parseLongSafe(
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                }
                if (fps <= 0f) {
                    fps = parseFloatSafe(
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE));
                }
                if (fps <= 0f && durationMs > 0L) {
                    final long frames = parseLongSafe(
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT));
                    if (frames > 1L) {
                        final float estimated = (float) ((frames * 1000.0) / (double) durationMs);
                        if (Float.isFinite(estimated) && estimated >= 1.0f && estimated <= 240.0f) {
                            fps = estimated;
                        }
                    }
                }
                if (!hasAudio) {
                    hasAudio = "yes".equalsIgnoreCase(
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (colorTransfer == 0) {
                        colorTransfer = parseIntSafe(
                                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER));
                    }
                    if (colorStandard == 0) {
                        colorStandard = parseIntSafe(
                                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_STANDARD));
                    }
                    if (colorRange == 0) {
                        colorRange = parseIntSafe(
                                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_RANGE));
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Best-effort metadata supplement.
            }
        }

        final int[] displayDims = SeamlessVideoLooper.resolveDisplayDimensions(
                codedW, codedH, cropLeft, cropRight, cropTop, cropBottom, rotation);
        final int toneMapMode = classifyToneMapMode(colorStandard, colorTransfer, videoMime, videoProfile);
        final String hdrLabel = classifyHdrLabel(colorStandard, colorTransfer, videoMime, videoProfile);
        return new Info(
                displayDims[0],
                displayDims[1],
                codedW,
                codedH,
                rotation,
                durationMs,
                fps,
                hasAudio,
                videoMime,
                audioMime,
                audioSampleRate,
                audioChannels,
                colorStandard,
                colorTransfer,
                colorRange,
                videoProfile,
                toneMapMode,
                hdrLabel);
    }

    static void setExtractorDataSource(
            MediaExtractor extractor, File file, long offset, long length) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            if (length > 0L) {
                extractor.setDataSource(in.getFD(), offset, length);
            } else if (offset > 0L) {
                final long remaining = in.getChannel().size() - offset;
                if (remaining <= 0L) {
                    throw new IOException(SceneLocale.tr("视频数据偏移越界", "Video source offset out of range"));
                }
                extractor.setDataSource(in.getFD(), offset, remaining);
            } else {
                extractor.setDataSource(in.getFD());
            }
        }
    }

    static void setRetrieverDataSource(
            MediaMetadataRetriever retriever, File file, long offset, long length) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            if (length > 0L) {
                retriever.setDataSource(in.getFD(), offset, length);
            } else if (offset > 0L) {
                final long remaining = in.getChannel().size() - offset;
                if (remaining <= 0L) {
                    throw new IOException(SceneLocale.tr("视频数据偏移越界", "Video source offset out of range"));
                }
                retriever.setDataSource(in.getFD(), offset, remaining);
            } else {
                retriever.setDataSource(in.getFD());
            }
        }
    }

    /** Classifies the HDR transfer mode requiring SDR tone-mapping when hardware does not convert. */
    public static int classifyToneMapMode(
            int colorStandard, int colorTransfer, String videoMime, int profile) {
        if (colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
            return TONE_MAP_PQ;
        }
        if (colorTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
            return TONE_MAP_HLG;
        }
        if (MIME_DOLBY_VISION.equalsIgnoreCase(videoMime)) {
            return TONE_MAP_PQ;
        }
        if (colorStandard == MediaFormat.COLOR_STANDARD_BT2020) {
            if (isTenBitHdrProfile(videoMime, profile)) {
                return TONE_MAP_PQ;
            }
        }
        return TONE_MAP_NONE;
    }

    /** Returns a short user-facing HDR badge label, or an empty string for SDR sources. */
    public static String classifyHdrLabel(
            int colorStandard, int colorTransfer, String videoMime, int profile) {
        if (MIME_DOLBY_VISION.equalsIgnoreCase(videoMime)) {
            return "Dolby Vision";
        }
        if (colorTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
            return "HLG";
        }
        if (colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
            return "HDR10";
        }
        if (colorStandard == MediaFormat.COLOR_STANDARD_BT2020 && isTenBitHdrProfile(videoMime, profile)) {
            return "HDR";
        }
        return "";
    }

    public static boolean isDolbyVisionProfile5(String videoMime, int profile) {
        return MIME_DOLBY_VISION.equalsIgnoreCase(videoMime)
                && profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn;
    }

    public static boolean isDolbyVisionHdr10Compatible(String videoMime, int profile) {
        return MIME_DOLBY_VISION.equalsIgnoreCase(videoMime)
                && profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt;
    }

    private static boolean isTenBitHdrProfile(String videoMime, int profile) {
        if (videoMime == null || profile <= 0) {
            return false;
        }
        if (MIME_HEVC.equalsIgnoreCase(videoMime)) {
            return profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                    || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                    || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus;
        }
        if (MIME_VP9.equalsIgnoreCase(videoMime)) {
            return profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2
                    || profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR
                    || profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus;
        }
        if (MIME_AV1.equalsIgnoreCase(videoMime)) {
            return profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10
                    || profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10
                    || profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus;
        }
        return false;
    }

    /**
     * Resolves the effective output FPS for video baking: keeps source FPS when
     * {@link WallpaperBakeConfig#FPS_KEEP_SOURCE} is requested, and never upsamples above a known
     * source frame rate.
     */
    public static int resolveEffectiveFps(int requestedFps, float sourceFps) {
        final boolean hasSource = Float.isFinite(sourceFps) && sourceFps >= 1.0f && sourceFps <= 240.0f;
        final int roundedSource = hasSource ? Math.round(sourceFps) : 0;
        if (requestedFps <= WallpaperBakeConfig.FPS_KEEP_SOURCE) {
            return roundedSource > 0
                    ? WallpaperBakeConfig.clampFps(roundedSource)
                    : WallpaperBakeConfig.DEFAULT_FPS;
        }
        if (roundedSource > 0) {
            return WallpaperBakeConfig.clampFps(Math.min(requestedFps, roundedSource));
        }
        return WallpaperBakeConfig.clampFps(requestedFps);
    }

    /** Resolves maximum output duration in microseconds (capped naturally at source EOS). */
    public static long resolveMaxDurationUs(int requestedDurationSec, long sourceDurationUs) {
        if (requestedDurationSec <= WallpaperBakeConfig.DURATION_FULL_SOURCE) {
            return sourceDurationUs > 0L ? sourceDurationUs : Long.MAX_VALUE;
        }
        final long requestedUs = requestedDurationSec * 1_000_000L;
        if (sourceDurationUs > 0L) {
            return Math.min(requestedUs, sourceDurationUs);
        }
        return requestedUs;
    }

    /** Returns true when a source audio track can be remuxed directly into MP4 without re-encoding. */
    public static boolean canPassthroughAacAudio(String audioMime, int sampleRate, int channels) {
        return MediaFormat.MIMETYPE_AUDIO_AAC.equalsIgnoreCase(audioMime)
                && sampleRate >= 8_000
                && sampleRate <= 96_000
                && channels >= 1
                && channels <= 2;
    }

    /**
     * Returns true when a hardware (non-software) MediaCodec decoder on this device advertises
     * support for decoding {@code codedW x codedH} frames of {@code mime}.
     */
    public static boolean isHardwareDecodeSupported(String mime, int codedW, int codedH) {
        if (mime == null || mime.trim().isEmpty() || codedW <= 0 || codedH <= 0) {
            return true;
        }
        try {
            MediaCodecInfo[] infos = cachedCodecInfos;
            if (infos == null) {
                infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
                cachedCodecInfos = infos;
            }
            for (MediaCodecInfo info : infos) {
                if (info == null || info.isEncoder() || Mp4BakeEncoder.isSoftwareCodec(info.getName())) {
                    continue;
                }
                boolean matches = false;
                for (String type : info.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(type)) {
                        matches = true;
                        break;
                    }
                }
                if (!matches) {
                    continue;
                }
                try {
                    final MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
                    final MediaCodecInfo.VideoCapabilities vc =
                            caps != null ? caps.getVideoCapabilities() : null;
                    if (vc != null && vc.isSizeSupported(codedW, codedH)) {
                        return true;
                    }
                } catch (RuntimeException ignored) {
                    // Continue inspecting other decoders.
                }
            }
            return false;
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    /**
     * Fast header-only probe returning {@code true} when the video track in the given file/range
     * exceeds hardware decoder capabilities (e.g. 4K H.264/HEVC on 1080p-capped VPUs such as
     * Snapdragon 680) and therefore requires explicit software MediaCodec decoding because
     * platform {@code MediaPlayer} ({@code NuPlayer}) drops the video track.
     */
    public static boolean requiresSoftwareVideoDecode(
            String sourcePath, long sourceOffset, long sourceLength) {
        if (sourcePath == null || sourcePath.trim().isEmpty()) {
            return false;
        }
        final File file = new File(sourcePath);
        if (!file.isFile() || file.length() <= 0L) {
            return false;
        }
        MediaExtractor extractor = null;
        try {
            extractor = new MediaExtractor();
            setExtractorDataSource(
                    extractor, file, Math.max(0L, sourceOffset), Math.max(0L, sourceLength));
            final int count = extractor.getTrackCount();
            for (int i = 0; i < count; i++) {
                final MediaFormat fmt = extractor.getTrackFormat(i);
                final String mime = fmt != null ? fmt.getString(MediaFormat.KEY_MIME) : null;
                if (mime != null && mime.startsWith("video/")) {
                    final int w = getFormatInt(fmt, MediaFormat.KEY_WIDTH, 0);
                    final int h = getFormatInt(fmt, MediaFormat.KEY_HEIGHT, 0);
                    return w > 0 && h > 0 && !isHardwareDecodeSupported(mime, w, h);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall back to default hardware playback path if container probe fails.
        } finally {
            if (extractor != null) {
                try {
                    extractor.release();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
        }
        return false;
    }

    static int getFormatInt(MediaFormat fmt, String key, int fallback) {
        if (fmt == null || !fmt.containsKey(key)) {
            return fallback;
        }
        try {
            return fmt.getInteger(key);
        } catch (RuntimeException ignored) {
            try {
                return Math.round(fmt.getFloat(key));
            } catch (RuntimeException ignoredFloat) {
                return fallback;
            }
        }
    }

    static long getFormatLong(MediaFormat fmt, String key, long fallback) {
        if (fmt == null || !fmt.containsKey(key)) {
            return fallback;
        }
        try {
            return fmt.getLong(key);
        } catch (RuntimeException ignored) {
            try {
                return fmt.getInteger(key);
            } catch (RuntimeException ignoredInt) {
                return fallback;
            }
        }
    }

    static float getFormatFloat(MediaFormat fmt, String key, float fallback) {
        if (fmt == null || !fmt.containsKey(key)) {
            return fallback;
        }
        try {
            return fmt.getFloat(key);
        } catch (RuntimeException ignored) {
            try {
                return fmt.getInteger(key);
            } catch (RuntimeException ignoredInt) {
                return fallback;
            }
        }
    }

    /**
     * Returns true when this device exposes a hardware (non-software) {@code video/hevc} encoder
     * usable for offline wallpaper baking.
     */
    public static boolean isHardwareHevcEncodeSupported() {
        final Boolean cached = cachedHwHevcEncodeSupported;
        if (cached != null) {
            return cached;
        }
        boolean supported = false;
        try {
            MediaCodecInfo[] infos = cachedCodecInfos;
            if (infos == null) {
                infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
                cachedCodecInfos = infos;
            }
            for (MediaCodecInfo info : infos) {
                if (info == null || !info.isEncoder() || Mp4BakeEncoder.isSoftwareCodec(info.getName())) {
                    continue;
                }
                boolean matches = false;
                for (String type : info.getSupportedTypes()) {
                    if (MIME_HEVC.equalsIgnoreCase(type)) {
                        matches = true;
                        break;
                    }
                }
                if (!matches) {
                    continue;
                }
                try {
                    final MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME_HEVC);
                    if (caps != null && caps.getVideoCapabilities() != null) {
                        supported = true;
                        break;
                    }
                } catch (RuntimeException ignored) {
                    // Continue inspecting other encoders.
                }
            }
            cachedHwHevcEncodeSupported = supported;
        } catch (RuntimeException ignored) {
            // Platform MediaCodecList unavailable (e.g. JVM unit tests).
            return false;
        }
        return supported;
    }

    /**
     * Returns the upright output dimensions {@code [width, height]} that this device's H.264
     * encoder can actually produce for a requested bake resolution and frame rate (clamped down
     * when the hardware VPU cap is smaller than requested, e.g. 1200x1920 -> 1088x1740).
     */
    public static int[] resolveActualEncodeOutputSize(int requestedWidth, int requestedHeight, int fps) {
        return Mp4BakeEncoder.resolveActualOutputSize(requestedWidth, requestedHeight, fps, false);
    }

    /**
     * Returns the upright output dimensions {@code [width, height]} that this device's encoder
     * can actually produce for the requested codec ({@code useHevc ? HEVC : AVC}).
     */
    public static int[] resolveActualEncodeOutputSize(
            int requestedWidth, int requestedHeight, int fps, boolean useHevc) {
        return Mp4BakeEncoder.resolveActualOutputSize(requestedWidth, requestedHeight, fps, useHevc);
    }

    private static int parseIntSafe(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static long parseLongSafe(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static float parseFloatSafe(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return 0f;
        }
        try {
            final float value = Float.parseFloat(raw.trim());
            return Float.isFinite(value) ? value : 0f;
        } catch (NumberFormatException ignored) {
            return 0f;
        }
    }
}
