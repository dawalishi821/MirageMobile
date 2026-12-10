package cn.mirage.scene;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.FloatBuffer;
import java.util.Locale;

public final class VideoWallpaperBakerTest {
    @Test
    public void wallpaperBakeConfigPreservesVideoSemanticsAndRoundTripsJson() throws Exception {
        final WallpaperBakeConfig videoCfg = WallpaperBakeConfig.builder()
                .wallpaperType(SceneConfig.TYPE_VIDEO)
                .sourcePath("/data/local/test.mpkg")
                .sourceRange(4096L, 123_456L)
                .sourceId("vid-1")
                .title("Test Video")
                .dimensions(1272, 2800)
                .fps(WallpaperBakeConfig.FPS_KEEP_SOURCE)
                .durationSeconds(WallpaperBakeConfig.DURATION_FULL_SOURCE)
                .warmupSeconds(5)
                .includeAudio(true)
                .fillMode(SceneConfig.FILL_ASPECT_CROP)
                .position(0.25f, 0.75f)
                .build();

        assertEquals(SceneConfig.TYPE_VIDEO, videoCfg.getWallpaperType());
        assertEquals(4096L, videoCfg.getSourceOffset());
        assertEquals(123_456L, videoCfg.getSourceLength());
        assertEquals(1272, videoCfg.getWidth());
        assertEquals(2800, videoCfg.getHeight());
        assertEquals(WallpaperBakeConfig.FPS_KEEP_SOURCE, videoCfg.getFps());
        assertEquals(WallpaperBakeConfig.DURATION_FULL_SOURCE, videoCfg.getDurationSeconds());
        assertEquals(0, videoCfg.getWarmupSeconds());

        final JSONObject json = videoCfg.toJson();
        final WallpaperBakeConfig restored = WallpaperBakeConfig.fromJson(json);
        assertNotNull(restored);
        assertEquals(SceneConfig.TYPE_VIDEO, restored.getWallpaperType());
        assertEquals(4096L, restored.getSourceOffset());
        assertEquals(123_456L, restored.getSourceLength());
        assertEquals(WallpaperBakeConfig.FPS_KEEP_SOURCE, restored.getFps());
        assertEquals(WallpaperBakeConfig.DURATION_FULL_SOURCE, restored.getDurationSeconds());
        assertEquals(0, restored.getWarmupSeconds());

        final WallpaperBakeConfig rebuilt = videoCfg.toBuilder().jobId("job-99").build();
        assertEquals(4096L, rebuilt.getSourceOffset());
        assertEquals(123_456L, rebuilt.getSourceLength());
        assertEquals("job-99", rebuilt.getJobId());

        final WallpaperBakeConfig sceneCfg = WallpaperBakeConfig.builder()
                .wallpaperType(SceneConfig.TYPE_SCENE)
                .sourcePath("/data/local/scene.pkg")
                .fps(0)
                .durationSeconds(0)
                .warmupSeconds(2)
                .build();
        assertEquals(WallpaperBakeConfig.MIN_FPS, sceneCfg.getFps());
        assertEquals(WallpaperBakeConfig.MIN_DURATION_SEC, sceneCfg.getDurationSeconds());
        assertEquals(2, sceneCfg.getWarmupSeconds());
        assertFalse(sceneCfg.isUseHevc());

        // HEVC encoding flag round-trips JSON / toBuilder and lowers default target bitrate cleanly.
        final WallpaperBakeConfig hevcCfg = WallpaperBakeConfig.builder()
                .wallpaperType(SceneConfig.TYPE_SCENE)
                .sourcePath("/data/local/scene.pkg")
                .dimensions(1080, 1920)
                .fps(30)
                .useHevc(true)
                .build();
        assertTrue(hevcCfg.isUseHevc());
        assertTrue(hevcCfg.getBitrateBps()
                < WallpaperBakeConfig.defaultBitrate(1080, 1920, 30, false));
        assertEquals(
                WallpaperBakeConfig.defaultBitrate(1080, 1920, 30, true),
                hevcCfg.getBitrateBps());
        final WallpaperBakeConfig restoredHevc = WallpaperBakeConfig.fromJson(hevcCfg.toJson());
        assertNotNull(restoredHevc);
        assertTrue(restoredHevc.isUseHevc());
        assertTrue(hevcCfg.toBuilder().jobId("job-hevc").build().isUseHevc());
    }

    @Test
    public void hdrClassificationHandlesSdrPqHlgAndDolbyVision() {
        assertEquals(
                VideoBakeProbe.TONE_MAP_NONE,
                VideoBakeProbe.classifyToneMapMode(
                        MediaFormat.COLOR_STANDARD_BT709,
                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
                        "video/avc",
                        0));
        assertEquals(
                "",
                VideoBakeProbe.classifyHdrLabel(
                        MediaFormat.COLOR_STANDARD_BT709,
                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
                        "video/avc",
                        0));

        assertEquals(
                VideoBakeProbe.TONE_MAP_PQ,
                VideoBakeProbe.classifyToneMapMode(
                        MediaFormat.COLOR_STANDARD_BT2020,
                        MediaFormat.COLOR_TRANSFER_ST2084,
                        "video/hevc",
                        0));
        assertEquals(
                "HDR10",
                VideoBakeProbe.classifyHdrLabel(
                        MediaFormat.COLOR_STANDARD_BT2020,
                        MediaFormat.COLOR_TRANSFER_ST2084,
                        "video/hevc",
                        0));

        assertEquals(
                VideoBakeProbe.TONE_MAP_HLG,
                VideoBakeProbe.classifyToneMapMode(
                        MediaFormat.COLOR_STANDARD_BT2020,
                        MediaFormat.COLOR_TRANSFER_HLG,
                        "video/hevc",
                        0));
        assertEquals(
                "HLG",
                VideoBakeProbe.classifyHdrLabel(
                        MediaFormat.COLOR_STANDARD_BT2020,
                        MediaFormat.COLOR_TRANSFER_HLG,
                        "video/hevc",
                        0));

        assertEquals(
                VideoBakeProbe.TONE_MAP_PQ,
                VideoBakeProbe.classifyToneMapMode(
                        MediaFormat.COLOR_STANDARD_BT2020,
                        0,
                        "video/hevc",
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10));

        assertTrue(VideoBakeProbe.isDolbyVisionProfile5(
                "video/dolby-vision", MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn));
        assertFalse(VideoBakeProbe.isDolbyVisionHdr10Compatible(
                "video/dolby-vision", MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn));
        assertTrue(VideoBakeProbe.isDolbyVisionHdr10Compatible(
                "video/dolby-vision", MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt));
        assertEquals(
                "Dolby Vision",
                VideoBakeProbe.classifyHdrLabel(
                        MediaFormat.COLOR_STANDARD_BT2020,
                        MediaFormat.COLOR_TRANSFER_ST2084,
                        "video/dolby-vision",
                        MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt));
    }

    @Test
    public void runtimeToneMapRespectsHardwareSdrConfirmationAndFallback() {
        assertEquals(
                VideoBakeProbe.TONE_MAP_NONE,
                VideoWallpaperBaker.resolveRuntimeToneMapMode(
                        VideoBakeProbe.TONE_MAP_NONE, false, MediaFormat.COLOR_TRANSFER_ST2084));
        assertEquals(
                VideoBakeProbe.TONE_MAP_NONE,
                VideoWallpaperBaker.resolveRuntimeToneMapMode(
                        VideoBakeProbe.TONE_MAP_PQ, true, MediaFormat.COLOR_TRANSFER_SDR_VIDEO));
        assertEquals(
                VideoBakeProbe.TONE_MAP_PQ,
                VideoWallpaperBaker.resolveRuntimeToneMapMode(
                        VideoBakeProbe.TONE_MAP_PQ, true, MediaFormat.COLOR_TRANSFER_ST2084));
        assertEquals(
                VideoBakeProbe.TONE_MAP_HLG,
                VideoWallpaperBaker.resolveRuntimeToneMapMode(
                        VideoBakeProbe.TONE_MAP_HLG, true, MediaFormat.COLOR_TRANSFER_HLG));
        assertEquals(
                VideoBakeProbe.TONE_MAP_PQ,
                VideoWallpaperBaker.resolveRuntimeToneMapMode(
                        VideoBakeProbe.TONE_MAP_PQ, false, 0));
        assertEquals(
                VideoBakeProbe.TONE_MAP_NONE,
                VideoWallpaperBaker.resolveRuntimeToneMapMode(
                        VideoBakeProbe.TONE_MAP_PQ, true, 0));
    }

    @Test
    public void effectiveFpsDurationAndAudioPassthroughRules() {
        assertEquals(60, VideoBakeProbe.resolveEffectiveFps(WallpaperBakeConfig.FPS_KEEP_SOURCE, 60.0f));
        assertEquals(24, VideoBakeProbe.resolveEffectiveFps(WallpaperBakeConfig.FPS_KEEP_SOURCE, 23.976f));
        assertEquals(60, VideoBakeProbe.resolveEffectiveFps(WallpaperBakeConfig.FPS_KEEP_SOURCE, 120.0f));
        assertEquals(30, VideoBakeProbe.resolveEffectiveFps(WallpaperBakeConfig.FPS_KEEP_SOURCE, 0f));

        assertEquals(24, VideoBakeProbe.resolveEffectiveFps(60, 24.0f));
        assertEquals(30, VideoBakeProbe.resolveEffectiveFps(30, 60.0f));
        assertEquals(30, VideoBakeProbe.resolveEffectiveFps(30, 0f));

        assertEquals(
                14_200_000L,
                VideoBakeProbe.resolveMaxDurationUs(WallpaperBakeConfig.DURATION_FULL_SOURCE, 14_200_000L));
        assertEquals(
                Long.MAX_VALUE,
                VideoBakeProbe.resolveMaxDurationUs(WallpaperBakeConfig.DURATION_FULL_SOURCE, 0L));
        assertEquals(8_000_000L, VideoBakeProbe.resolveMaxDurationUs(15, 8_000_000L));
        assertEquals(15_000_000L, VideoBakeProbe.resolveMaxDurationUs(15, 45_000_000L));

        assertTrue(VideoBakeProbe.canPassthroughAacAudio(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2));
        assertTrue(VideoBakeProbe.canPassthroughAacAudio(MediaFormat.MIMETYPE_AUDIO_AAC, 44_100, 1));
        assertFalse(VideoBakeProbe.canPassthroughAacAudio(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 6));
        assertFalse(VideoBakeProbe.canPassthroughAacAudio("audio/opus", 48_000, 2));
        assertFalse(VideoBakeProbe.canPassthroughAacAudio("audio/vorbis", 48_000, 2));
    }

    @Test
    public void frameDecimationAndAudioResamplerWorkAccurately() {
        final long step30 = 33_333L;
        assertTrue(VideoWallpaperBaker.shouldKeepFrame(0L, 0L, 0L, step30));
        assertFalse(VideoWallpaperBaker.shouldKeepFrame(1L, 16_666L, step30, step30));
        assertTrue(VideoWallpaperBaker.shouldKeepFrame(1L, 33_333L, step30, step30));

        final short[] mono48 = {1000, -2000, 3000};
        final short[] stereoFromMono = VideoWallpaperBaker.resampleToStereo48k(mono48, mono48.length, 48_000, 1);
        assertEquals(6, stereoFromMono.length);
        assertEquals(1000, stereoFromMono[0]);
        assertEquals(1000, stereoFromMono[1]);
        assertEquals(-2000, stereoFromMono[2]);
        assertEquals(-2000, stereoFromMono[3]);

        final short[] stereo24 = {0, 0, 1000, -1000, 2000, -2000};
        final short[] upsampled = VideoWallpaperBaker.resampleToStereo48k(stereo24, stereo24.length, 24_000, 2);
        assertEquals(12, upsampled.length);
        assertEquals(0, upsampled[0]);
        assertEquals(2000, upsampled[10]);
        assertEquals(-2000, upsampled[11]);

        final short[] sixCh = {10000, 10000, 10000, 0, 5000, 5000};
        final short[] downmixed = VideoWallpaperBaker.resampleToStereo48k(sixCh, sixCh.length, 48_000, 6);
        assertEquals(2, downmixed.length);
        assertEquals(downmixed[0], downmixed[1]);
        assertTrue(downmixed[0] > 10000);

        assertEquals(0, Mp4BakeEncoder.findHighestAvcHighLevel(null));
        assertEquals(0, Mp4BakeEncoder.findHighestHevcMainLevel(null));
    }

    @Test
    public void nonIntegerFpsDecimationHoldsExactCadenceAndAudioHelpersWork() {
        // 50 fps source -> 30 fps target over 1 second should retain exactly 30 frames.
        final long step30 = Math.round(1_000_000.0 / 30.0);
        long nextPts = 0L;
        int kept50To30 = 0;
        for (int i = 0; i < 50; i++) {
            final long pts = i * 20_000L;
            if (VideoWallpaperBaker.shouldKeepFrame(kept50To30, pts, nextPts, step30)) {
                kept50To30++;
                nextPts = VideoWallpaperBaker.advanceNextAcceptPtsUs(nextPts, pts, step30);
            }
        }
        assertEquals(30, kept50To30);

        // 60 fps source -> 24 fps target over 1 second should retain exactly 24 frames.
        final long step24 = Math.round(1_000_000.0 / 24.0);
        nextPts = 0L;
        int kept60To24 = 0;
        for (int i = 0; i < 60; i++) {
            final long pts = Math.round(i * (1_000_000.0 / 60.0));
            if (VideoWallpaperBaker.shouldKeepFrame(kept60To24, pts, nextPts, step24)) {
                kept60To24++;
                nextPts = VideoWallpaperBaker.advanceNextAcceptPtsUs(nextPts, pts, step24);
            }
        }
        assertEquals(24, kept60To24);

        // Audio anchor preserves close A/V offset and isolates mismatched epochs.
        assertEquals(100_000L, VideoWallpaperBaker.resolveAudioAnchorPtsUs(100_000L, 120_000L));
        assertEquals(90_000_000L, VideoWallpaperBaker.resolveAudioAnchorPtsUs(0L, 90_000_000L));

        // Float PCM conversion clamps cleanly without overflow or NaN corruption.
        final short[] out = new short[4];
        final int converted = VideoWallpaperBaker.convertFloatPcmToShorts(
                FloatBuffer.wrap(new float[]{0.0f, 1.0f, -1.5f, Float.NaN}), out, 4);
        assertEquals(4, converted);
        assertEquals(0, out[0]);
        assertEquals(32767, out[1]);
        assertEquals(-32767, out[2]);
        assertEquals(0, out[3]);

        // Decoder operating rate and software codec detection helpers.
        assertEquals(240, Mp4BakeEncoder.resolveDecoderOperatingRate(60, 480.0));
        assertEquals(120, Mp4BakeEncoder.resolveDecoderOperatingRate(30, 120.0));
        assertEquals(60, Mp4BakeEncoder.resolveDecoderOperatingRate(60, 60.0));
        assertEquals(120, Mp4BakeEncoder.resolveDecoderOperatingRate(30, Double.NaN));
        assertTrue(Mp4BakeEncoder.isSoftwareCodec("c2.android.hevc.decoder"));
        assertTrue(Mp4BakeEncoder.isSoftwareCodec("OMX.google.h264.decoder"));
        assertFalse(Mp4BakeEncoder.isSoftwareCodec("c2.qti.hevc.decoder"));

        // Zero-alloc resampleToStereo48kInto matches allocating variant.
        final short[] mono48 = {500, -500, 1500};
        final short[] scratch = new short[8];
        final int written = VideoWallpaperBaker.resampleToStereo48kInto(
                mono48, mono48.length, 48_000, 1, scratch);
        assertEquals(6, written);
        assertEquals(500, scratch[0]);
        assertEquals(500, scratch[1]);
        assertEquals(1500, scratch[4]);
        assertEquals(1500, scratch[5]);
    }

    @Test
    public void videoInfoFormatsLocalizedSummaryWithHdrNotice() {
        try {
            SceneLocale.setForcedLocale(Locale.SIMPLIFIED_CHINESE);
            final VideoBakeProbe.Info hdrInfo = new VideoBakeProbe.Info(
                    3840, 2160, 3840, 2160, 0, 14_200L, 60.0f, true,
                    "video/hevc", MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2,
                    MediaFormat.COLOR_STANDARD_BT2020, MediaFormat.COLOR_TRANSFER_ST2084, 0, 0,
                    VideoBakeProbe.TONE_MAP_PQ, "HDR10");
            assertEquals("3840 × 2160 · 60 fps · 14.2 秒 · HDR10（自动转 SDR）", hdrInfo.formatSummary());

            SceneLocale.setForcedLocale(Locale.ENGLISH);
            assertEquals("3840 × 2160 · 60 fps · 14.2s · HDR10 (auto SDR)", hdrInfo.formatSummary());
        } finally {
            SceneLocale.setForcedLocale(null);
        }
    }

    @Test
    public void canDirectRemuxValidatesCodecColorGeometryDurationAndAudio() {
        // Native portrait SDR H.264 with passthrough AAC and full duration -> eligible.
        assertTrue(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                true,
                VideoBakeProbe.TONE_MAP_NONE,
                MediaFormat.COLOR_STANDARD_BT709,
                90,
                1080,
                1920,
                1080,
                1920,
                false,
                WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L,
                Long.MAX_VALUE,
                true,
                true));
        // Stripping audio on eligible SDR H.264 -> eligible even without passthrough AAC.
        assertTrue(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                0,
                true,
                VideoBakeProbe.TONE_MAP_NONE,
                0,
                0,
                1080,
                1920,
                1080,
                1920,
                false,
                WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L,
                Long.MAX_VALUE,
                false,
                false));

        // SDR 8-bit HEVC Main profile is eligible for zero-reencode direct remux when HW decode works.
        assertTrue(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_HEVC,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
                true,
                VideoBakeProbe.TONE_MAP_NONE,
                MediaFormat.COLOR_STANDARD_BT709,
                0,
                1080,
                1920,
                1080,
                1920,
                false,
                WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L,
                Long.MAX_VALUE,
                false,
                false,
                true,
                false));
        assertTrue(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_HEVC,
                0,
                true,
                VideoBakeProbe.TONE_MAP_NONE,
                0,
                0,
                1080,
                1920,
                1080,
                1920,
                false,
                WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L,
                Long.MAX_VALUE,
                true,
                true,
                true,
                true));

        // Rejects HEVC without HW decode support, 10-bit HEVC Main10, VP9, and AVC when HEVC output
        // is explicitly requested.
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_HEVC,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
                true,
                VideoBakeProbe.TONE_MAP_NONE,
                MediaFormat.COLOR_STANDARD_BT709,
                0,
                1080,
                1920,
                1080,
                1920,
                false,
                WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L,
                Long.MAX_VALUE,
                false,
                false,
                false,
                false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_HEVC,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                true,
                VideoBakeProbe.TONE_MAP_NONE,
                0,
                0,
                1080,
                1920,
                1080,
                1920,
                false,
                WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L,
                Long.MAX_VALUE,
                false,
                false,
                true,
                false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                true,
                VideoBakeProbe.TONE_MAP_NONE,
                0,
                0,
                1080,
                1920,
                1080,
                1920,
                false,
                WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L,
                Long.MAX_VALUE,
                false,
                false,
                true,
                true));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                "video/x-vnd.on2.vp9", 0, true, VideoBakeProbe.TONE_MAP_NONE, 0, 0,
                1080, 1920, 1080, 1920, false, WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L, Long.MAX_VALUE, false, false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10,
                true, VideoBakeProbe.TONE_MAP_NONE, 0, 0,
                1080, 1920, 1080, 1920, false, WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L, Long.MAX_VALUE, false, false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC, 0, false, VideoBakeProbe.TONE_MAP_NONE, 0, 0,
                1080, 1920, 1080, 1920, false, WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L, Long.MAX_VALUE, false, false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC, 0, true, VideoBakeProbe.TONE_MAP_PQ, 0, 0,
                1080, 1920, 1080, 1920, false, WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L, Long.MAX_VALUE, false, false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC, 0, true, VideoBakeProbe.TONE_MAP_NONE,
                MediaFormat.COLOR_STANDARD_BT2020, 0,
                1080, 1920, 1080, 1920, false, WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L, Long.MAX_VALUE, false, false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC, 0, true, VideoBakeProbe.TONE_MAP_NONE, 0, 0,
                1920, 1080, 1080, 1920, false, WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L, Long.MAX_VALUE, false, false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC, 0, true, VideoBakeProbe.TONE_MAP_NONE, 0, 0,
                1080, 1920, 1080, 1920, true, WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L, Long.MAX_VALUE, false, false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC, 0, true, VideoBakeProbe.TONE_MAP_NONE, 0, 0,
                1080, 1920, 1080, 1920, false, 8,
                15_000_000L, 8_000_000L, false, false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC, 0, true, VideoBakeProbe.TONE_MAP_NONE, 0, 0,
                1080, 1920, 1080, 1920, false, WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L, Long.MAX_VALUE, true, false));
        assertFalse(VideoWallpaperBaker.canDirectRemux(
                MediaFormat.MIMETYPE_VIDEO_AVC, 0, true, VideoBakeProbe.TONE_MAP_NONE, 0, 45,
                1080, 1920, 1080, 1920, false, WallpaperBakeConfig.DURATION_FULL_SOURCE,
                15_000_000L, Long.MAX_VALUE, false, false));

        // Remux base PTS preserves near-zero offsets, leaves B-frame headroom on large epochs,
        // shares close A/V epochs, and isolates mismatched epochs.
        assertEquals(0L, VideoWallpaperBaker.resolveRemuxTrackBasePtsUs(Long.MIN_VALUE, 66_000L));
        assertEquals(0L, VideoWallpaperBaker.resolveRemuxTrackBasePtsUs(0L, 120_000L));
        final long rebasedVideo = VideoWallpaperBaker.resolveRemuxTrackBasePtsUs(Long.MIN_VALUE, 10_000_066L);
        assertEquals(9_800_066L, rebasedVideo);
        assertEquals(rebasedVideo, VideoWallpaperBaker.resolveRemuxTrackBasePtsUs(rebasedVideo, 10_000_000L));
        assertEquals(89_800_000L, VideoWallpaperBaker.resolveRemuxTrackBasePtsUs(0L, 90_000_000L));
        assertEquals(0L, VideoWallpaperBaker.resolveRemuxTrackBasePtsUs(89_800_000L, 33_000L));
    }
}
