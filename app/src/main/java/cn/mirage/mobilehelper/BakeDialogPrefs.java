package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.ViewParent;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.ref.WeakReference;

import cn.mirage.scene.DevicePerformanceProfile;
import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.VideoBakeProbe;
import cn.mirage.scene.WallpaperBakeConfig;

/**
 * Shared presets, persistence, and form controls for video-baking dialogs
 * ({@link WallpaperBakeDialog} and the bake branch of {@link SceneExportDialog}).
 */
final class BakeDialogPrefs {
    static final String PREFS_NAME = "wallpaper-bake";
    static final String ALIGN_PREFS_NAME = "bake-align";
    private static final String LEGACY_SCENE_EXPORT_PREFS = "scene-export";
    private static final java.util.concurrent.ExecutorService PREVIEW_DECODE_EXECUTOR =
            MirageExecutors.fixedDaemonExecutor(2, "mirage-bake-preview");

    static final int[]    SHORT_EDGES      = {720, 1080};
    static final int      RES_NATIVE_INDEX = 2;
    static final int      RES_CUSTOM_INDEX = 3;
    static final int      DEFAULT_CUSTOM_WIDTH = 1920;
    static final int      DEFAULT_CUSTOM_HEIGHT = 1080;

    static final int      ORIENTATION_AUTO      = 0;
    static final int      ORIENTATION_LANDSCAPE = 1;
    static final int      ORIENTATION_PORTRAIT  = 2;

    record ResponsiveColumns(
            LinearLayout root, LinearLayout previewColumn, LinearLayout formColumn, boolean twoColumn) {}

    /**
     * Builds a two-column split container on wide dialogs (preview left 45%, form right 55%) or
     * a single vertical column on compact windows.
     */
    static ResponsiveColumns buildResponsiveColumns(SimpleScreen screen, boolean allowTwoColumn) {
        LinearLayout root = new LinearLayout(screen);
        if (allowTwoColumn && WindowLayout.usesWideDialog(screen)) {
            root.setOrientation(LinearLayout.HORIZONTAL);
            root.setGravity(Gravity.TOP);
            LinearLayout previewCol = new LinearLayout(screen);
            previewCol.setOrientation(LinearLayout.VERTICAL);
            root.addView(previewCol, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.45f));

            View divider = new View(screen);
            divider.setBackgroundColor(screen.getColor(R.color.mirage_divider));
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(screen.dp(1), MATCH_PARENT);
            divLp.setMargins(screen.dp(10), screen.dp(6), screen.dp(10), screen.dp(6));
            root.addView(divider, divLp);

            LinearLayout formCol = new LinearLayout(screen);
            formCol.setOrientation(LinearLayout.VERTICAL);
            root.addView(formCol, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.55f));
            return new ResponsiveColumns(root, previewCol, formCol, true);
        }
        root.setOrientation(LinearLayout.VERTICAL);
        return new ResponsiveColumns(root, root, root, false);
    }

    static String[] orientationLabels() {
        return new String[]{
                AppLocale.tr("跟随当前屏幕", "Follow Screen"),
                AppLocale.tr("横屏（宽屏）", "Landscape"),
                AppLocale.tr("竖屏", "Portrait"),
        };
    }

    static int normalizeOrientation(int mode) {
        if (mode == ORIENTATION_LANDSCAPE || mode == ORIENTATION_PORTRAIT) {
            return mode;
        }
        return ORIENTATION_AUTO;
    }

    static int[] applyOrientation(int screenW, int screenH, int orientationMode) {
        int w = Math.max(1, screenW);
        int h = Math.max(1, screenH);
        int mode = normalizeOrientation(orientationMode);
        if (mode == ORIENTATION_LANDSCAPE) {
            return w >= h ? new int[]{w, h} : new int[]{h, w};
        }
        if (mode == ORIENTATION_PORTRAIT) {
            return h >= w ? new int[]{w, h} : new int[]{h, w};
        }
        return new int[]{w, h};
    }

    static String[] resLabels(int nativeWidth, int nativeHeight) {
        return new String[]{
                AppLocale.tr("720p（低功耗）", "720p (Power Saver)"),
                AppLocale.tr("1080p（高清）", "1080p (HD)"),
                AppLocale.trf("本机分辨率（%d × %d）", "Native (%d × %d)", nativeWidth, nativeHeight),
                AppLocale.tr("自定义分辨率", "Custom Resolution"),
        };
    }

    static final int[]    FPS_VALUES      = {24, 30, 60};
    static final int[]    VIDEO_FPS_VALUES = {WallpaperBakeConfig.FPS_KEEP_SOURCE, 24, 30, 60};
    static final String[] FPS_LABELS      = {"24 fps", "30 fps", "60 fps"};
    static final int[]    DURATION_VALUES = {10, 15, 30, 60};
    static final int[]    VIDEO_DURATION_VALUES = {WallpaperBakeConfig.DURATION_FULL_SOURCE, 10, 15, 30, 60};
    static final int      DURATION_CUSTOM_INDEX = DURATION_VALUES.length;
    static final int      VIDEO_DURATION_CUSTOM_INDEX = VIDEO_DURATION_VALUES.length;

    static String[] videoFpsLabels(VideoBakeProbe.Info videoInfo) {
        int srcFps = videoInfo != null ? videoInfo.roundedSourceFps() : 0;
        String keepLabel = srcFps > 0
                ? AppLocale.trf("保持原帧率（%d fps）", "Original (%d fps)", srcFps)
                : AppLocale.tr("保持原帧率", "Original FPS");
        return new String[]{keepLabel, "24 fps", "30 fps", "60 fps"};
    }

    static String[] durationLabels() {
        return new String[]{
                AppLocale.tr("10 秒", "10s"),
                AppLocale.tr("15 秒", "15s"),
                AppLocale.tr("30 秒", "30s"),
                AppLocale.tr("60 秒", "60s"),
                AppLocale.tr("自定义时长", "Custom Duration"),
        };
    }

    static String[] videoDurationLabels(VideoBakeProbe.Info videoInfo) {
        String durText = videoInfo != null ? videoInfo.formatDurationShort() : "";
        String fullLabel = !durText.isEmpty()
                ? AppLocale.trf("完整视频（%s）", "Full video (%s)", durText)
                : AppLocale.tr("完整视频", "Full video");
        return new String[]{
                fullLabel,
                AppLocale.tr("10 秒", "10s"),
                AppLocale.tr("15 秒", "15s"),
                AppLocale.tr("30 秒", "30s"),
                AppLocale.tr("60 秒", "60s"),
                AppLocale.tr("自定义时长", "Custom Duration"),
        };
    }

    static final int[]    WARMUP_VALUES   = {0, 1, 2, 3};
    static final int      WARMUP_CUSTOM_INDEX = WARMUP_VALUES.length;

    static String[] warmupLabels() {
        return new String[]{
                AppLocale.tr("0 秒（无预热）", "0s (None)"),
                AppLocale.tr("1 秒", "1s"),
                AppLocale.tr("2 秒", "2s"),
                AppLocale.tr("3 秒", "3s"),
                AppLocale.tr("自定义预热", "Custom Warm-up"),
        };
    }

    static String[] codecLabels() {
        return new String[]{
                AppLocale.tr("H.264（兼容优先）", "H.264 (Compatibility)"),
                AppLocale.tr("H.265 / HEVC（省空间）", "H.265 / HEVC (Smaller file)"),
        };
    }

    private BakeDialogPrefs() {}

    record AlignmentSource(
            String wallpaperId,
            WorkshopTasks.Downloaded localItem,
            String remotePreviewUrl,
            float sourceAspect,
            Bitmap initialBitmap,
            String liveType,
            String liveSourcePath,
            long liveSourceOffset,
            long liveSourceLength,
            VideoBakeProbe.Info videoInfo) {
        AlignmentSource(
                String wallpaperId,
                WorkshopTasks.Downloaded localItem,
                String remotePreviewUrl,
                float sourceAspect,
                Bitmap initialBitmap) {
            this(wallpaperId, localItem, remotePreviewUrl, sourceAspect, initialBitmap, "", "", 0L, 0L, null);
        }

        AlignmentSource(
                String wallpaperId,
                WorkshopTasks.Downloaded localItem,
                String remotePreviewUrl,
                float sourceAspect,
                Bitmap initialBitmap,
                String liveType,
                String liveSourcePath) {
            this(wallpaperId, localItem, remotePreviewUrl, sourceAspect, initialBitmap,
                    liveType, liveSourcePath, 0L, 0L, null);
        }

        boolean hasLiveSource() {
            return liveType != null && !liveType.isEmpty()
                    && liveSourcePath != null && !liveSourcePath.isEmpty();
        }
    }

    record Selection(
            int shortEdge,
            int fps,
            int durationSec,
            int warmupSec,
            boolean includeAudio,
            float positionX,
            float positionY,
            float align,
            boolean cropAlign,
            boolean useNativeResolution,
            boolean useCustomResolution,
            int customWidth,
            int customHeight,
            int resolvedWidth,
            int resolvedHeight,
            boolean useCustomDuration,
            boolean useCustomWarmup,
            int outputOrientation,
            boolean useHevc) {
        Selection {
            if (useNativeResolution) {
                cropAlign = true;
                useCustomResolution = false;
            }
            outputOrientation = normalizeOrientation(outputOrientation);
        }

        Selection(
                int shortEdge,
                int fps,
                int durationSec,
                int warmupSec,
                boolean includeAudio,
                float positionX,
                float positionY,
                float align,
                boolean cropAlign,
                boolean useNativeResolution,
                boolean useCustomResolution,
                int customWidth,
                int customHeight,
                int resolvedWidth,
                int resolvedHeight,
                boolean useCustomDuration,
                boolean useCustomWarmup,
                int outputOrientation) {
            this(
                    shortEdge,
                    fps,
                    durationSec,
                    warmupSec,
                    includeAudio,
                    positionX,
                    positionY,
                    align,
                    cropAlign,
                    useNativeResolution,
                    useCustomResolution,
                    customWidth,
                    customHeight,
                    resolvedWidth,
                    resolvedHeight,
                    useCustomDuration,
                    useCustomWarmup,
                    outputOrientation,
                    false);
        }

        Selection(
                int shortEdge,
                int fps,
                int durationSec,
                int warmupSec,
                boolean includeAudio,
                float positionX,
                float positionY,
                float align,
                boolean cropAlign,
                boolean useNativeResolution,
                boolean useCustomResolution,
                int customWidth,
                int customHeight,
                int resolvedWidth,
                int resolvedHeight,
                boolean useCustomDuration,
                boolean useCustomWarmup) {
            this(
                    shortEdge,
                    fps,
                    durationSec,
                    warmupSec,
                    includeAudio,
                    positionX,
                    positionY,
                    align,
                    cropAlign,
                    useNativeResolution,
                    useCustomResolution,
                    customWidth,
                    customHeight,
                    resolvedWidth,
                    resolvedHeight,
                    useCustomDuration,
                    useCustomWarmup,
                    ORIENTATION_AUTO);
        }

        Selection(int shortEdge, int fps, int durationSec, int warmupSec, boolean includeAudio) {
            this(
                    shortEdge,
                    fps,
                    durationSec,
                    warmupSec,
                    includeAudio,
                    WallpaperBakeConfig.DEFAULT_POSITION,
                    WallpaperBakeConfig.DEFAULT_POSITION,
                    WallpaperBakeConfig.DEFAULT_POSITION,
                    false,
                    false,
                    false,
                    DEFAULT_CUSTOM_WIDTH,
                    DEFAULT_CUSTOM_HEIGHT,
                    1080,
                    1920,
                    indexOf(DURATION_VALUES, durationSec, -1) < 0,
                    indexOf(WARMUP_VALUES, warmupSec, -1) < 0,
                    ORIENTATION_AUTO);
        }

        Selection(
                int shortEdge,
                int fps,
                int durationSec,
                int warmupSec,
                boolean includeAudio,
                boolean cropAlign,
                boolean useNativeResolution,
                boolean useCustomResolution,
                int customWidth,
                int customHeight,
                boolean useCustomDuration,
                boolean useCustomWarmup) {
            this(
                    shortEdge,
                    fps,
                    durationSec,
                    warmupSec,
                    includeAudio,
                    cropAlign,
                    useNativeResolution,
                    useCustomResolution,
                    customWidth,
                    customHeight,
                    useCustomDuration,
                    useCustomWarmup,
                    ORIENTATION_AUTO);
        }

        Selection(
                int shortEdge,
                int fps,
                int durationSec,
                int warmupSec,
                boolean includeAudio,
                boolean cropAlign,
                boolean useNativeResolution,
                boolean useCustomResolution,
                int customWidth,
                int customHeight,
                boolean useCustomDuration,
                boolean useCustomWarmup,
                int outputOrientation) {
            this(
                    shortEdge,
                    fps,
                    durationSec,
                    warmupSec,
                    includeAudio,
                    cropAlign,
                    useNativeResolution,
                    useCustomResolution,
                    customWidth,
                    customHeight,
                    useCustomDuration,
                    useCustomWarmup,
                    outputOrientation,
                    false);
        }

        Selection(
                int shortEdge,
                int fps,
                int durationSec,
                int warmupSec,
                boolean includeAudio,
                boolean cropAlign,
                boolean useNativeResolution,
                boolean useCustomResolution,
                int customWidth,
                int customHeight,
                boolean useCustomDuration,
                boolean useCustomWarmup,
                int outputOrientation,
                boolean useHevc) {
            this(
                    shortEdge,
                    fps,
                    durationSec,
                    warmupSec,
                    includeAudio,
                    WallpaperBakeConfig.DEFAULT_POSITION,
                    WallpaperBakeConfig.DEFAULT_POSITION,
                    WallpaperBakeConfig.DEFAULT_POSITION,
                    cropAlign,
                    useNativeResolution,
                    useCustomResolution,
                    customWidth,
                    customHeight,
                    customWidth,
                    customHeight,
                    useCustomDuration,
                    useCustomWarmup,
                    outputOrientation,
                    useHevc);
        }

        boolean usesExplicitResolution() {
            return useNativeResolution || useCustomResolution;
        }

        boolean requiresExplicitOutputDimensions() {
            return usesExplicitResolution() || (cropAlign && outputOrientation != ORIENTATION_AUTO);
        }

        int fillMode() {
            return (useNativeResolution || cropAlign) ? SceneConfig.FILL_ASPECT_CROP : SceneConfig.FILL_ASPECT_FIT;
        }
    }

    static final class Controls {
        final MiuixBakeAlignment alignmentControl;
        final MiuixSelect resSelect;
        final MiuixSelect orientationSelect;
        final MiuixInput customWidthInput;
        final MiuixInput customHeightInput;
        final MiuixSelect fpsSelect;
        final MiuixSelect durationSelect;
        final MiuixInput customDurationInput;
        final MiuixSelect warmupSelect;
        final MiuixInput customWarmupInput;
        final MiuixSelect codecSelect;
        final MiuixToggle audioToggle;
        final int screenWidth;
        final int screenHeight;
        final boolean videoMode;
        final boolean audioAvailable;

        Controls(MiuixBakeAlignment alignmentControl, MiuixSelect resSelect,
                 MiuixSelect orientationSelect,
                 MiuixInput customWidthInput, MiuixInput customHeightInput,
                 MiuixSelect fpsSelect,
                 MiuixSelect durationSelect, MiuixInput customDurationInput,
                 MiuixSelect warmupSelect, MiuixInput customWarmupInput,
                 MiuixSelect codecSelect,
                 MiuixToggle audioToggle, int screenWidth, int screenHeight,
                 boolean videoMode, boolean audioAvailable) {
            this.alignmentControl = alignmentControl;
            this.resSelect = resSelect;
            this.orientationSelect = orientationSelect;
            this.customWidthInput = customWidthInput;
            this.customHeightInput = customHeightInput;
            this.fpsSelect = fpsSelect;
            this.durationSelect = durationSelect;
            this.customDurationInput = customDurationInput;
            this.warmupSelect = warmupSelect;
            this.customWarmupInput = customWarmupInput;
            this.codecSelect = codecSelect;
            this.audioToggle = audioToggle;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.videoMode = videoMode;
            this.audioAvailable = audioAvailable;
        }

        void setPreviewActive(boolean active) {
            if (alignmentControl != null) {
                alignmentControl.setPreviewActive(active);
            }
        }

        void releasePreview() {
            if (alignmentControl != null) {
                alignmentControl.releasePreview();
            }
        }

        boolean validateForSubmit() {
            MiuixInput firstInvalid = null;

            if (resSelect.getSelection() != RES_CUSTOM_INDEX) {
                if (customWidthInput != null) {
                    customWidthInput.setError(null);
                }
                if (customHeightInput != null) {
                    customHeightInput.setError(null);
                }
            } else {
                Integer parsedW = parsePositiveInt(customWidthInput != null ? customWidthInput.getText() : "");
                Integer parsedH = parsePositiveInt(customHeightInput != null ? customHeightInput.getText() : "");
                boolean wRangeOk = parsedW != null
                        && parsedW >= WallpaperBakeConfig.MIN_DIMENSION
                        && parsedW <= WallpaperBakeConfig.MAX_LONG_EDGE;
                boolean hRangeOk = parsedH != null
                        && parsedH >= WallpaperBakeConfig.MIN_DIMENSION
                        && parsedH <= WallpaperBakeConfig.MAX_LONG_EDGE;
                if (customWidthInput != null) {
                    customWidthInput.setError(wRangeOk ? null : AppLocale.tr("范围 256~3840", "Range 256–3840"));
                    if (!wRangeOk && firstInvalid == null) {
                        firstInvalid = customWidthInput;
                    }
                }
                if (customHeightInput != null) {
                    customHeightInput.setError(hRangeOk ? null : AppLocale.tr("范围 256~3840", "Range 256–3840"));
                    if (!hRangeOk && firstInvalid == null) {
                        firstInvalid = customHeightInput;
                    }
                }
                if (wRangeOk && hRangeOk && !WallpaperBakeConfig.isValidCustomResolution(parsedW, parsedH)
                        && customHeightInput != null) {
                    customHeightInput.setError(AppLocale.tr("短边需 ≤ 2160", "Short edge must be ≤ 2160"));
                    if (firstInvalid == null) {
                        firstInvalid = customHeightInput;
                    }
                }
            }

            int durCustomIdx = videoMode ? VIDEO_DURATION_CUSTOM_INDEX : DURATION_CUSTOM_INDEX;
            if (durationSelect.getSelection() != durCustomIdx) {
                if (customDurationInput != null) {
                    customDurationInput.setError(null);
                }
            } else if (customDurationInput != null) {
                Integer parsedDur = parsePositiveInt(customDurationInput.getText());
                boolean durOk = parsedDur != null && WallpaperBakeConfig.isValidCustomDuration(parsedDur);
                customDurationInput.setError(durOk ? null : AppLocale.trf(
                        "范围 %d~%d 秒",
                        "Range %d–%d s",
                        WallpaperBakeConfig.MIN_DURATION_SEC,
                        WallpaperBakeConfig.MAX_DURATION_SEC));
                if (!durOk && firstInvalid == null) {
                    firstInvalid = customDurationInput;
                }
            }

            if (videoMode || warmupSelect == null || warmupSelect.getSelection() != WARMUP_CUSTOM_INDEX) {
                if (customWarmupInput != null) {
                    customWarmupInput.setError(null);
                }
            } else if (customWarmupInput != null) {
                Integer parsedWarm = parseNonNegativeInt(customWarmupInput.getText());
                boolean warmOk = parsedWarm != null && WallpaperBakeConfig.isValidCustomWarmup(parsedWarm);
                customWarmupInput.setError(warmOk ? null : AppLocale.trf(
                        "范围 %d~%d 秒",
                        "Range %d–%d s",
                        WallpaperBakeConfig.MIN_WARMUP_SEC,
                        WallpaperBakeConfig.MAX_WARMUP_SEC));
                if (!warmOk && firstInvalid == null) {
                    firstInvalid = customWarmupInput;
                }
            }

            if (firstInvalid != null) {
                scrollIntoView(firstInvalid);
                firstInvalid.focusInput();
                return false;
            }
            return true;
        }

        Selection read(boolean allowAudio) {
            int resIdx = resSelect.getSelection();
            boolean useNativeRes = resIdx == RES_NATIVE_INDEX;
            boolean useCustomRes = resIdx == RES_CUSTOM_INDEX;
            boolean cropAlign = useNativeRes
                    || (alignmentControl != null && alignmentControl.getCropAlignEnabled());
            float posX = cropAlign && alignmentControl != null
                    ? alignmentControl.currentPositionX() : WallpaperBakeConfig.DEFAULT_POSITION;
            float posY = cropAlign && alignmentControl != null
                    ? alignmentControl.currentPositionY() : WallpaperBakeConfig.DEFAULT_POSITION;
            float align = alignmentControl != null
                    ? alignmentControl.getAlign() : WallpaperBakeConfig.DEFAULT_POSITION;
            float contentAspect = alignmentControl != null
                    ? alignmentControl.effectiveContentAspect() : BakeAlignmentMath.DEFAULT_SOURCE_ASPECT;
            int presetShortEdge = (!useNativeRes && !useCustomRes
                    && resIdx >= 0 && resIdx < SHORT_EDGES.length)
                    ? SHORT_EDGES[resIdx] : WallpaperBakeConfig.DEFAULT_SHORT_EDGE;
            Integer rawW = parsePositiveInt(customWidthInput != null ? customWidthInput.getText() : "");
            Integer rawH = parsePositiveInt(customHeightInput != null ? customHeightInput.getText() : "");
            int effCustomW = rawW != null ? rawW : DEFAULT_CUSTOM_WIDTH;
            int effCustomH = rawH != null ? rawH : DEFAULT_CUSTOM_HEIGHT;
            boolean validCustomPair = WallpaperBakeConfig.isValidCustomResolution(effCustomW, effCustomH);
            int savedCustomW = rawW != null && validCustomPair
                    ? WallpaperBakeConfig.resolveCustomResolution(effCustomW, effCustomH)[0]
                    : DEFAULT_CUSTOM_WIDTH;
            int savedCustomH = rawH != null && validCustomPair
                    ? WallpaperBakeConfig.resolveCustomResolution(effCustomW, effCustomH)[1]
                    : DEFAULT_CUSTOM_HEIGHT;
            int orientationMode = orientationSelect != null
                    ? normalizeOrientation(orientationSelect.getSelection())
                    : ORIENTATION_AUTO;
            int[] orientedScreen = applyOrientation(screenWidth, screenHeight, orientationMode);
            int[] resolvedDims = resolveSelectedDims(
                    resIdx, cropAlign, rawW, rawH, contentAspect, orientedScreen[0], orientedScreen[1]);
            int[] fpsChoices = videoMode ? VIDEO_FPS_VALUES : FPS_VALUES;
            int fpsIdx = fpsSelect.getSelection();
            int resolvedFps = (fpsIdx >= 0 && fpsIdx < fpsChoices.length)
                    ? fpsChoices[fpsIdx]
                    : (videoMode ? WallpaperBakeConfig.FPS_KEEP_SOURCE : WallpaperBakeConfig.DEFAULT_FPS);
            int durIdx = durationSelect.getSelection();
            int durCustomIdx = videoMode ? VIDEO_DURATION_CUSTOM_INDEX : DURATION_CUSTOM_INDEX;
            int resolvedDur = videoMode
                    ? resolveSelectedVideoDuration(
                            durIdx,
                            parsePositiveInt(customDurationInput != null ? customDurationInput.getText() : ""))
                    : resolveSelectedDuration(
                            durIdx,
                            parsePositiveInt(customDurationInput != null ? customDurationInput.getText() : ""));
            int warmIdx = (videoMode || warmupSelect == null) ? 0 : warmupSelect.getSelection();
            int resolvedWarm = videoMode
                    ? 0
                    : resolveSelectedWarmup(
                            warmIdx,
                            parseNonNegativeInt(customWarmupInput != null ? customWarmupInput.getText() : ""));
            boolean useHevc = codecSelect != null && codecSelect.getSelection() == 1;
            return new Selection(
                    presetShortEdge,
                    resolvedFps,
                    resolvedDur,
                    resolvedWarm,
                    allowAudio && audioAvailable && audioToggle.getChecked(),
                    posX,
                    posY,
                    align,
                    cropAlign,
                    useNativeRes,
                    useCustomRes,
                    savedCustomW,
                    savedCustomH,
                    resolvedDims[0],
                    resolvedDims[1],
                    durIdx == durCustomIdx,
                    !videoMode && warmIdx == WARMUP_CUSTOM_INDEX,
                    orientationMode,
                    useHevc);
        }

        void save(Context context, Selection selection) {
            if (videoMode) {
                saveVideo(context, selection, audioAvailable);
            } else {
                BakeDialogPrefs.save(context, selection);
            }
        }
    }

    static float loadAlignment(Context context, String wallpaperId) {
        if (context == null || wallpaperId == null || wallpaperId.isEmpty()) {
            return WallpaperBakeConfig.DEFAULT_POSITION;
        }
        SharedPreferences prefs = context.getSharedPreferences(ALIGN_PREFS_NAME, Context.MODE_PRIVATE);
        if (!prefs.contains(wallpaperId)) {
            return WallpaperBakeConfig.DEFAULT_POSITION;
        }
        return WallpaperBakeConfig.clampPosition(prefs.getFloat(wallpaperId, WallpaperBakeConfig.DEFAULT_POSITION));
    }

    static void saveAlignment(Context context, String wallpaperId, float align) {
        if (context == null || wallpaperId == null || wallpaperId.isEmpty()) {
            return;
        }
        float safe = WallpaperBakeConfig.clampPosition(align);
        SharedPreferences.Editor edit = context.getSharedPreferences(ALIGN_PREFS_NAME, Context.MODE_PRIVATE).edit();
        if (Math.abs(safe - WallpaperBakeConfig.DEFAULT_POSITION) < 0.005f) {
            edit.remove(wallpaperId);
        } else {
            edit.putFloat(wallpaperId, safe);
        }
        edit.apply();
    }

    static void clearAlignment(Context context, String wallpaperId) {
        if (context == null || wallpaperId == null || wallpaperId.isEmpty()) {
            return;
        }
        context.getSharedPreferences(ALIGN_PREFS_NAME, Context.MODE_PRIVATE).edit().remove(wallpaperId).apply();
    }

    static Selection load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int defaultShortEdge = DevicePerformanceProfile.defaultBakeShortEdge(context);
        if (!prefs.contains("shortEdge")) {
            SharedPreferences legacy = context.getSharedPreferences(LEGACY_SCENE_EXPORT_PREFS, Context.MODE_PRIVATE);
            if (legacy.contains("bakeShortEdge") || legacy.contains("bakeFps")
                    || legacy.contains("bakeDuration") || legacy.contains("bakeWarmup")
                    || legacy.contains("bakeAudio")) {
                Selection migrated = new Selection(
                        legacy.getInt("bakeShortEdge", defaultShortEdge),
                        legacy.getInt("bakeFps", WallpaperBakeConfig.DEFAULT_FPS),
                        legacy.getInt("bakeDuration", WallpaperBakeConfig.DEFAULT_DURATION_SEC),
                        legacy.getInt("bakeWarmup", WallpaperBakeConfig.DEFAULT_WARMUP_SEC),
                        legacy.getBoolean("bakeAudio", true));
                save(context, migrated);
                return migrated;
            }
        }
        int duration = WallpaperBakeConfig.clampDurationSeconds(
                prefs.getInt("duration", WallpaperBakeConfig.DEFAULT_DURATION_SEC));
        int warmup = WallpaperBakeConfig.clampWarmupSeconds(
                prefs.getInt("warmup", WallpaperBakeConfig.DEFAULT_WARMUP_SEC));
        boolean useCustomDuration = prefs.getBoolean("useCustomDuration", false)
                || indexOf(DURATION_VALUES, duration, -1) < 0;
        boolean useCustomWarmup = prefs.getBoolean("useCustomWarmup", false)
                || indexOf(WARMUP_VALUES, warmup, -1) < 0;
        boolean useNativeRes = prefs.getBoolean("useNativeRes", false);
        boolean useCustomRes = !useNativeRes && prefs.getBoolean("useCustomRes", false);
        return new Selection(
                prefs.getInt("shortEdge", defaultShortEdge),
                prefs.getInt("fps", WallpaperBakeConfig.DEFAULT_FPS),
                duration,
                warmup,
                prefs.getBoolean("includeAudio", true),
                prefs.getBoolean("cropAlign", false),
                useNativeRes,
                useCustomRes,
                sanitizeCustomDim(prefs.getInt("customWidth", DEFAULT_CUSTOM_WIDTH), DEFAULT_CUSTOM_WIDTH),
                sanitizeCustomDim(prefs.getInt("customHeight", DEFAULT_CUSTOM_HEIGHT), DEFAULT_CUSTOM_HEIGHT),
                useCustomDuration,
                useCustomWarmup,
                normalizeOrientation(prefs.getInt("outputOrientation", ORIENTATION_AUTO)),
                prefs.getBoolean("useHevc", false));
    }

    static void save(Context context, Selection selection) {
        SharedPreferences.Editor editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putInt("shortEdge", selection.shortEdge())
                .putInt("fps", selection.fps())
                .putInt("duration", selection.durationSec())
                .putInt("warmup", selection.warmupSec())
                .putBoolean("includeAudio", selection.includeAudio())
                .putBoolean("useNativeRes", selection.useNativeResolution())
                .putBoolean("useCustomRes", selection.useCustomResolution())
                .putInt("customWidth", selection.customWidth())
                .putInt("customHeight", selection.customHeight())
                .putBoolean("useCustomDuration", selection.useCustomDuration())
                .putBoolean("useCustomWarmup", selection.useCustomWarmup())
                .putInt("outputOrientation", selection.outputOrientation())
                .putBoolean("useHevc", selection.useHevc());
        if (!selection.useNativeResolution()) {
            editor.putBoolean("cropAlign", selection.cropAlign());
        }
        editor.apply();
    }

    static void saveVideo(Context context, Selection selection, boolean persistAudio) {
        SharedPreferences.Editor editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putInt("shortEdge", selection.shortEdge())
                .putInt("videoFps", selection.fps())
                .putInt("videoDuration", selection.durationSec())
                .putBoolean("videoUseCustomDuration", selection.useCustomDuration())
                .putBoolean("useNativeRes", selection.useNativeResolution())
                .putBoolean("useCustomRes", selection.useCustomResolution())
                .putInt("customWidth", selection.customWidth())
                .putInt("customHeight", selection.customHeight())
                .putInt("outputOrientation", selection.outputOrientation())
                .putBoolean("useHevc", selection.useHevc());
        if (persistAudio) {
            editor.putBoolean("includeAudio", selection.includeAudio());
        }
        if (!selection.useNativeResolution()) {
            editor.putBoolean("cropAlign", selection.cropAlign());
        }
        editor.apply();
    }

    static Controls populate(SimpleScreen screen, LinearLayout previewParent, LinearLayout parent,
                             boolean showAudio, AlignmentSource alignmentSource) {
        Selection saved = load(screen);
        SharedPreferences prefs = screen.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean isVideo = alignmentSource != null && SceneConfig.TYPE_VIDEO.equals(alignmentSource.liveType());
        VideoBakeProbe.Info videoInfo = alignmentSource != null ? alignmentSource.videoInfo() : null;
        int[] nativeScreen = resolveNativeScreenSize(screen);
        int screenW = nativeScreen[0];
        int screenH = nativeScreen[1];
        int initOrientation = saved.outputOrientation();
        int[] initOrientedScreen = applyOrientation(screenW, screenH, initOrientation);

        boolean initialNative = saved.useNativeResolution();
        int resIdx = initialNative
                ? RES_NATIVE_INDEX
                : saved.useCustomResolution()
                        ? RES_CUSTOM_INDEX
                        : indexOf(SHORT_EDGES, saved.shortEdge(), 1);
        boolean savedUnlockedCropAlign = prefs.getBoolean("cropAlign", false);
        boolean initialCropAlign = initialNative || saved.cropAlign();
        final boolean[] unlockedCropAlign = { savedUnlockedCropAlign };
        int savedVideoFps = prefs.getInt("videoFps", WallpaperBakeConfig.FPS_KEEP_SOURCE);
        int fpsIdx = isVideo
                ? indexOf(VIDEO_FPS_VALUES, savedVideoFps, 0)
                : indexOf(FPS_VALUES, saved.fps(), 1);
        int savedVideoDur = prefs.getInt("videoDuration", WallpaperBakeConfig.DURATION_FULL_SOURCE);
        boolean savedVideoCustomDur = prefs.getBoolean("videoUseCustomDuration", false)
                || (savedVideoDur > 0 && indexOf(VIDEO_DURATION_VALUES, savedVideoDur, -1) < 0);
        int durIdx = isVideo
                ? (savedVideoCustomDur
                        ? VIDEO_DURATION_CUSTOM_INDEX
                        : indexOf(VIDEO_DURATION_VALUES, savedVideoDur, 0))
                : (saved.useCustomDuration()
                        ? DURATION_CUSTOM_INDEX
                        : indexOf(DURATION_VALUES, saved.durationSec(), 1));
        int warmIdx = saved.useCustomWarmup()
                ? WARMUP_CUSTOM_INDEX
                : indexOf(WARMUP_VALUES, saved.warmupSec(), 2);

        float initialSourceAspect = alignmentSource != null && Float.isFinite(alignmentSource.sourceAspect())
                && alignmentSource.sourceAspect() >= 0.05f && alignmentSource.sourceAspect() <= 20f
                ? alignmentSource.sourceAspect()
                : BakeAlignmentMath.DEFAULT_SOURCE_ASPECT;
        int[] initDims = resolveSelectedDims(
                resIdx,
                initialCropAlign,
                saved.customWidth(),
                saved.customHeight(),
                initialSourceAspect,
                initOrientedScreen[0],
                initOrientedScreen[1]);

        MiuixBakeAlignment alignmentControl = null;
        if (alignmentSource != null) {
            alignmentControl = new MiuixBakeAlignment(screen);
            if (previewParent != parent) {
                alignmentControl.setPreviewMaxHeightDp(250);
            }
            alignmentControl.configure(
                    alignmentSource.sourceAspect(),
                    initDims[0],
                    initDims[1],
                    loadAlignment(screen, alignmentSource.wallpaperId()),
                    initialCropAlign);
            alignmentControl.setCropAlignLocked(initialNative);
            if (alignmentSource.hasLiveSource()) {
                alignmentControl.configureLiveSource(
                        alignmentSource.liveType(),
                        alignmentSource.liveSourcePath(),
                        alignmentSource.liveSourceOffset(),
                        alignmentSource.liveSourceLength(),
                        alignmentSource.wallpaperId());
            } else {
                Bitmap initBmp = alignmentSource.initialBitmap();
                if (initBmp != null && !initBmp.isRecycled()) {
                    alignmentControl.setPreviewBitmap(initBmp);
                } else if (alignmentSource.localItem() != null
                        || (alignmentSource.remotePreviewUrl() != null
                                && !alignmentSource.remotePreviewUrl().isEmpty())) {
                    Context appCtx = screen.getApplicationContext();
                    WeakReference<SimpleScreen> screenRef = new WeakReference<>(screen);
                    WeakReference<MiuixBakeAlignment> controlRef = new WeakReference<>(alignmentControl);
                    Handler mainHandler = new Handler(Looper.getMainLooper());
                    MirageExecutors.executeQuietly(PREVIEW_DECODE_EXECUTOR, () -> {
                        Bitmap decoded = WorkshopImages.decodeStaticPreview(
                                appCtx, alignmentSource.localItem(), alignmentSource.remotePreviewUrl(), 480);
                        if (decoded == null) {
                            return;
                        }
                        mainHandler.post(() -> {
                            SimpleScreen host = screenRef.get();
                            MiuixBakeAlignment target = controlRef.get();
                            if (host == null || target == null || host.isFinishing() || host.isDestroyed()) {
                                return;
                            }
                            if (!decoded.isRecycled()) {
                                target.setPreviewBitmap(decoded);
                            }
                        });
                    });
                }
            }
            previewParent.addView(alignmentControl, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        }

        if (isVideo && videoInfo != null && videoInfo.isValid()) {
            String summary = videoInfo.formatSummary();
            if (!summary.isEmpty()) {
                TextView metaView = new TextView(screen);
                metaView.setText(AppLocale.trf("原视频：%s", "Source: %s", summary));
                metaView.setTextSize(MirageType.CAPTION);
                metaView.setTextColor(screen.getColor(R.color.mirage_muted));
                metaView.setPadding(screen.dp(12), screen.dp(2), screen.dp(12), screen.dp(6));
                previewParent.addView(metaView, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            }
        }

        MiuixSelect resSelect = WallpaperFilters.selector(
                screen, parent, AppLocale.tr("分辨率", "Resolution"),
                resLabels(initOrientedScreen[0], initOrientedScreen[1]));
        resSelect.setSelection(resIdx);

        MiuixSelect orientationSelect = WallpaperFilters.selector(
                screen, parent, AppLocale.tr("输出方向", "Output Orientation"), orientationLabels());
        orientationSelect.setSelection(initOrientation);
        orientationSelect.setVisibility(
                (resIdx != RES_CUSTOM_INDEX && (resIdx == RES_NATIVE_INDEX || initialCropAlign))
                        ? View.VISIBLE : View.GONE);

        LinearLayout customResRow = new LinearLayout(screen);
        customResRow.setOrientation(LinearLayout.HORIZONTAL);
        customResRow.setGravity(Gravity.CENTER_VERTICAL);
        customResRow.setPadding(screen.dp(12), screen.dp(4), screen.dp(12), screen.dp(6));
        customResRow.setVisibility(resIdx == RES_CUSTOM_INDEX ? View.VISIBLE : View.GONE);

        MiuixInput customWidthInput = addLabeledNumberField(
                screen, customResRow, AppLocale.tr("宽 (px)", "Width (px)"),
                saved.customWidth(), 4, EditorInfo.IME_ACTION_NEXT);
        TextView sep = new TextView(screen);
        sep.setText("×");
        sep.setTextSize(MirageType.BODY);
        sep.setTextColor(screen.getColor(R.color.mirage_muted));
        sep.setGravity(Gravity.CENTER);
        sep.setPadding(screen.dp(8), screen.dp(16), screen.dp(8), 0);
        customResRow.addView(sep, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        MiuixInput customHeightInput = addLabeledNumberField(
                screen, customResRow, AppLocale.tr("高 (px)", "Height (px)"),
                saved.customHeight(), 4, EditorInfo.IME_ACTION_DONE);
        parent.addView(customResRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        final boolean hevcSupported = VideoBakeProbe.isHardwareHevcEncodeSupported();
        final boolean[] useHevcRef = { hevcSupported && saved.useHevc() };
        final MiuixBakeAlignment alignRef = alignmentControl;
        final Runnable refreshResolutionUi = () -> {
            int idx = resSelect.getSelection();
            boolean useNative = idx == RES_NATIVE_INDEX;
            boolean useCustom = idx == RES_CUSTOM_INDEX;
            boolean cropAlign = useNative || (alignRef != null && alignRef.getCropAlignEnabled());
            int orientationMode = normalizeOrientation(orientationSelect.getSelection());
            int[] oriented = applyOrientation(screenW, screenH, orientationMode);
            resSelect.setValues(resLabels(oriented[0], oriented[1]));
            orientationSelect.setVisibility(!useCustom && cropAlign ? View.VISIBLE : View.GONE);
            float aspect = alignRef != null
                    ? alignRef.effectiveContentAspect()
                    : BakeAlignmentMath.DEFAULT_SOURCE_ASPECT;
            Integer w = parsePositiveInt(customWidthInput.getText());
            Integer h = parsePositiveInt(customHeightInput.getText());
            int[] dims = resolveSelectedDims(idx, cropAlign, w, h, aspect, oriented[0], oriented[1]);
            int[] actualDims = VideoBakeProbe.resolveActualEncodeOutputSize(
                    dims[0], dims[1], WallpaperBakeConfig.DEFAULT_FPS, useHevcRef[0]);
            boolean clamped = actualDims[0] < dims[0] || actualDims[1] < dims[1];
            if (useNative) {
                if (clamped) {
                    resSelect.setSummary(AppLocale.trf(
                            "输出尺寸：%d × %d（硬件编码上限适配，原 %d × %d · 裁切对齐）",
                            "Output size: %d × %d (encoder limit, from %d × %d · Cropped)",
                            actualDims[0], actualDims[1], dims[0], dims[1]));
                } else {
                    resSelect.setSummary(AppLocale.trf(
                            "输出尺寸：%d × %d（本机点对点 · 裁切对齐）",
                            "Output size: %d × %d (Native · Cropped)",
                            dims[0], dims[1]));
                }
            } else if (useCustom) {
                boolean valid = w != null && h != null && WallpaperBakeConfig.isValidCustomResolution(w, h);
                if (valid) {
                    customWidthInput.setError(null);
                    customHeightInput.setError(null);
                    if (clamped) {
                        resSelect.setSummary(AppLocale.trf(
                                cropAlign
                                        ? "输出尺寸：%d × %d（硬件编码上限适配，原 %d × %d · 裁切对齐）"
                                        : "输出尺寸：%d × %d（硬件编码上限适配，原 %d × %d · 不裁切）",
                                cropAlign
                                        ? "Output size: %d × %d (encoder limit, from %d × %d · Cropped)"
                                        : "Output size: %d × %d (encoder limit, from %d × %d · Uncropped)",
                                actualDims[0], actualDims[1], dims[0], dims[1]));
                    } else {
                        resSelect.setSummary(AppLocale.trf(
                                cropAlign ? "输出尺寸：%d × %d（自定义 · 裁切对齐）" : "输出尺寸：%d × %d（自定义 · 不裁切）",
                                cropAlign ? "Output size: %d × %d (Custom · Cropped)"
                                : "Output size: %d × %d (Custom · Uncropped)",
                                dims[0], dims[1]));
                    }
                } else {
                    resSelect.setSummary(AppLocale.tr(
                            "请输入有效宽高（256~3840，短边 ≤ 2160）",
                            "Enter valid dimensions (256–3840, short edge ≤ 2160)"));
                }
            } else {
                if (clamped) {
                    resSelect.setSummary(AppLocale.trf(
                            cropAlign
                                    ? "输出尺寸：%d × %d（硬件编码上限适配，原 %d × %d · 裁切对齐）"
                                    : "输出尺寸：%d × %d（硬件编码上限适配，原 %d × %d · 原比例）",
                            cropAlign
                                    ? "Output size: %d × %d (encoder limit, from %d × %d · Cropped)"
                                    : "Output size: %d × %d (encoder limit, from %d × %d · Original ratio)",
                            actualDims[0], actualDims[1], dims[0], dims[1]));
                } else {
                    resSelect.setSummary(AppLocale.trf(
                            cropAlign ? "输出尺寸：%d × %d（裁切对齐）" : "输出尺寸：%d × %d（原比例不裁切）",
                            cropAlign ? "Output size: %d × %d (Cropped)" : "Output size: %d × %d (Original ratio)",
                            dims[0], dims[1]));
                }
            }
            if (alignRef != null) {
                alignRef.setOutputSize(actualDims[0], actualDims[1]);
            }
        };

        resSelect.setOnSelectionChanged(idx -> {
            boolean useNative = idx == RES_NATIVE_INDEX;
            boolean useCustom = idx == RES_CUSTOM_INDEX;
            customResRow.setVisibility(useCustom ? View.VISIBLE : View.GONE);
            if (alignRef != null) {
                if (useNative) {
                    alignRef.setCropAlignLocked(true);
                } else {
                    boolean wasLocked = alignRef.getCropAlignLocked();
                    alignRef.setCropAlignLocked(false);
                    if (wasLocked) {
                        alignRef.setCropAlignEnabled(unlockedCropAlign[0]);
                    }
                }
            }
            if (useCustom) {
                if (customWidthInput.getText().isEmpty() || customHeightInput.getText().isEmpty()) {
                    boolean cropAlign = alignRef != null && alignRef.getCropAlignEnabled();
                    float aspect = alignRef != null
                            ? alignRef.effectiveContentAspect()
                            : BakeAlignmentMath.DEFAULT_SOURCE_ASPECT;
                    int[] oriented = applyOrientation(screenW, screenH, orientationSelect.getSelection());
                    int[] seedDims = resolveSelectedDims(
                            1, cropAlign, null, null, aspect, oriented[0], oriented[1]);
                    customWidthInput.setText(String.valueOf(seedDims[0]));
                    customHeightInput.setText(String.valueOf(seedDims[1]));
                }
                scrollIntoView(customResRow);
            } else {
                customWidthInput.setError(null);
                customHeightInput.setError(null);
                customWidthInput.clearInputFocus();
                customHeightInput.clearInputFocus();
            }
            refreshResolutionUi.run();
        });
        orientationSelect.setOnSelectionChanged(ignored -> refreshResolutionUi.run());
        customWidthInput.setTextChanged(refreshResolutionUi);
        customHeightInput.setTextChanged(refreshResolutionUi);
        customHeightInput.setAction(customHeightInput::clearInputFocus);
        if (alignRef != null) {
            alignRef.setOnCropAlignChanged(checked -> {
                if (!alignRef.getCropAlignLocked()) {
                    unlockedCropAlign[0] = Boolean.TRUE.equals(checked);
                }
                refreshResolutionUi.run();
            });
            alignRef.setOnContentAspectChanged(ignored -> refreshResolutionUi.run());
        }
        refreshResolutionUi.run();

        MiuixSelect fpsSelect = WallpaperFilters.selector(
                screen,
                parent,
                AppLocale.tr("目标帧率", "Target frame rate"),
                isVideo ? videoFpsLabels(videoInfo) : FPS_LABELS);
        fpsSelect.setSelection(fpsIdx);
        if (isVideo) {
            final int srcFps = videoInfo != null ? videoInfo.roundedSourceFps() : 0;
            final Runnable refreshVideoFpsSummary = () -> {
                int selIdx = fpsSelect.getSelection();
                int chosen = (selIdx >= 0 && selIdx < VIDEO_FPS_VALUES.length)
                        ? VIDEO_FPS_VALUES[selIdx]
                        : WallpaperBakeConfig.FPS_KEEP_SOURCE;
                if (chosen == WallpaperBakeConfig.FPS_KEEP_SOURCE) {
                    fpsSelect.setSummary(AppLocale.tr(
                            "保持源视频帧率，不强行抽帧或插帧",
                            "Keep source frame rate without forced resampling"));
                } else if (srcFps > 0 && chosen > srcFps) {
                    fpsSelect.setSummary(AppLocale.trf(
                            "原视频为 %d fps，输出自动封顶为 %d fps（不升帧）",
                            "Source is %d fps; output capped at %d fps",
                            srcFps,
                            srcFps));
                } else {
                    fpsSelect.setSummary(null);
                }
            };
            fpsSelect.setOnSelectionChanged(ignored -> refreshVideoFpsSummary.run());
            refreshVideoFpsSummary.run();
        }

        int durCustomIdx = isVideo ? VIDEO_DURATION_CUSTOM_INDEX : DURATION_CUSTOM_INDEX;
        int initCustomDurValue = isVideo
                ? (savedVideoDur >= WallpaperBakeConfig.MIN_DURATION_SEC
                        ? savedVideoDur : WallpaperBakeConfig.DEFAULT_DURATION_SEC)
                : saved.durationSec();
        MiuixSelect durSelect = WallpaperFilters.selector(
                screen,
                parent,
                AppLocale.tr("视频时长", "Duration"),
                isVideo ? videoDurationLabels(videoInfo) : durationLabels());
        durSelect.setSelection(durIdx);
        MiuixInput customDurationInput = attachCustomSecondsRow(
                screen,
                parent,
                durSelect,
                durIdx,
                durCustomIdx,
                AppLocale.tr("视频时长 (秒)", "Duration (sec)"),
                initCustomDurValue,
                WallpaperBakeConfig.DEFAULT_DURATION_SEC,
                3,
                WallpaperBakeConfig.MIN_DURATION_SEC,
                WallpaperBakeConfig.MAX_DURATION_SEC,
                AppLocale.tr("自定义视频时长：", "Custom duration: "),
                AppLocale.tr(" 秒", " s"),
                AppLocale.trf("请输入有效时长（%d~%d 秒）", "Enter valid duration (%d–%d s)",
                        WallpaperBakeConfig.MIN_DURATION_SEC, WallpaperBakeConfig.MAX_DURATION_SEC),
                isVideo
                        ? AppLocale.tr("超出原视频总时长时自动按原时长结束", "Stops naturally at source video end")
                        : null);

        final MiuixSelect warmSelect;
        final MiuixInput customWarmupInput;
        if (isVideo) {
            warmSelect = null;
            customWarmupInput = null;
        } else {
            warmSelect = WallpaperFilters.selector(
                    screen, parent, AppLocale.tr("预热时长", "Warm-up"), warmupLabels());
            warmSelect.setSelection(warmIdx);
            customWarmupInput = attachCustomSecondsRow(
                    screen,
                    parent,
                    warmSelect,
                    warmIdx,
                    WARMUP_CUSTOM_INDEX,
                    AppLocale.tr("预热时长 (秒)", "Warm-up (sec)"),
                    saved.warmupSec(),
                    WallpaperBakeConfig.DEFAULT_WARMUP_SEC,
                    2,
                    WallpaperBakeConfig.MIN_WARMUP_SEC,
                    WallpaperBakeConfig.MAX_WARMUP_SEC,
                    AppLocale.tr("自定义预热：", "Custom warm-up: "),
                    AppLocale.tr(" 秒（跳过开场闪烁或粒子初始化）", " s (skip intro flicker or particle warm-up)"),
                    AppLocale.trf("请输入有效预热时长（%d~%d 秒）", "Enter valid warm-up (%d–%d s)",
                            WallpaperBakeConfig.MIN_WARMUP_SEC, WallpaperBakeConfig.MAX_WARMUP_SEC),
                    AppLocale.tr("跳过开场闪烁或粒子初始化阶段", "Skip initial intro flicker or particle warm-up"));
        }

        final MiuixSelect codecSelect;
        if (hevcSupported) {
            codecSelect = WallpaperFilters.selector(
                    screen, parent, AppLocale.tr("视频编码", "Video Codec"), codecLabels());
            codecSelect.setSelection(useHevcRef[0] ? 1 : 0);
            final Runnable refreshCodecSummary = () -> {
                boolean hevc = codecSelect.getSelection() == 1;
                useHevcRef[0] = hevc;
                codecSelect.setSummary(hevc
                        ? AppLocale.tr(
                                "同等画质体积约小 30%，使用硬件 HEVC 编码",
                                "About 30% smaller at similar quality via hardware HEVC")
                        : AppLocale.tr(
                                "通用性最好，几乎所有设备均支持硬件解码",
                                "Best compatibility across all devices"));
                refreshResolutionUi.run();
            };
            codecSelect.setOnSelectionChanged(ignored -> refreshCodecSummary.run());
            refreshCodecSummary.run();
        } else {
            codecSelect = null;
        }

        boolean audioAvailable = showAudio && (!isVideo || videoInfo == null || videoInfo.hasAudio);
        MiuixToggle audioToggle = new MiuixToggle(
                screen, AppLocale.tr("包含壁纸声音", "Include Wallpaper Audio"), null);
        audioToggle.setSummary(isVideo
                ? AppLocale.tr(
                        "AAC 音轨无损直通，其他格式自动转为 48kHz AAC",
                        "AAC passthrough; other codecs transcoded to 48kHz AAC")
                : AppLocale.tr("编码 48kHz 立体声 AAC 音轨", "Encode 48kHz stereo AAC audio track"));
        audioToggle.setChecked(saved.includeAudio());
        if (!audioAvailable) {
            audioToggle.setVisibility(View.GONE);
        }
        parent.addView(audioToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        return new Controls(alignmentControl, resSelect, orientationSelect, customWidthInput, customHeightInput,
                fpsSelect, durSelect, customDurationInput, warmSelect, customWarmupInput,
                codecSelect, audioToggle, screenW, screenH, isVideo, audioAvailable);
    }

    private static MiuixInput attachCustomSecondsRow(
            SimpleScreen screen,
            LinearLayout parent,
            MiuixSelect select,
            int initialIdx,
            int customIdx,
            String fieldLabel,
            int initialValue,
            int defaultValue,
            int maxLength,
            int minSec,
            int maxSec,
            String validPrefix,
            String validSuffix,
            String invalidSummary,
            String presetSummary) {
        LinearLayout customRow = new LinearLayout(screen);
        customRow.setOrientation(LinearLayout.HORIZONTAL);
        customRow.setGravity(Gravity.CENTER_VERTICAL);
        customRow.setPadding(screen.dp(12), screen.dp(4), screen.dp(12), screen.dp(6));
        customRow.setVisibility(initialIdx == customIdx ? View.VISIBLE : View.GONE);

        MiuixInput input = addLabeledNumberField(
                screen, customRow, fieldLabel, initialValue, maxLength, EditorInfo.IME_ACTION_DONE);
        parent.addView(customRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        final Runnable refreshUi = () -> {
            if (select.getSelection() == customIdx) {
                Integer parsed = minSec == 0
                        ? parseNonNegativeInt(input.getText())
                        : parsePositiveInt(input.getText());
                if (parsed != null && parsed >= minSec && parsed <= maxSec) {
                    input.setError(null);
                    select.setSummary(validPrefix + parsed + validSuffix);
                } else {
                    select.setSummary(invalidSummary);
                }
            } else {
                select.setSummary(presetSummary);
            }
        };

        select.setOnSelectionChanged(idx -> {
            boolean useCustom = idx == customIdx;
            customRow.setVisibility(useCustom ? View.VISIBLE : View.GONE);
            if (useCustom) {
                if (input.getText().trim().isEmpty()) {
                    input.setText(String.valueOf(defaultValue));
                }
                scrollIntoView(customRow);
            } else {
                input.setError(null);
                input.clearInputFocus();
            }
            refreshUi.run();
        });
        input.setTextChanged(refreshUi);
        input.setAction(input::clearInputFocus);
        refreshUi.run();
        return input;
    }

    private static void scrollIntoView(View target) {
        if (target == null) {
            return;
        }
        // Post twice so newly VISIBLE rows complete both Android View layout and Compose measurement.
        target.post(() -> target.post(() -> {
            if (!target.isAttachedToWindow() || target.getVisibility() != View.VISIBLE) {
                return;
            }
            ScrollView scroll = findAncestorScrollView(target);
            if (scroll == null) {
                Rect r = new Rect(0, 0, target.getWidth(), target.getHeight());
                target.requestRectangleOnScreen(r, false);
                return;
            }
            Rect rect = new Rect(0, 0, target.getWidth(), target.getHeight());
            try {
                scroll.offsetDescendantRectToMyCoords(target, rect);
            } catch (IllegalArgumentException ignored) {
                return;
            }
            if (rect.height() <= 0) {
                return;
            }
            int margin = Math.round(target.getResources().getDisplayMetrics().density * 8f);
            int visibleTop = scroll.getScrollY() + scroll.getPaddingTop();
            int visibleBottom = scroll.getScrollY() + scroll.getHeight() - scroll.getPaddingBottom();
            int desiredBottom = rect.bottom + margin;
            int desiredTop = Math.max(0, rect.top - margin);
            if (desiredBottom > visibleBottom) {
                scroll.smoothScrollBy(0, desiredBottom - visibleBottom);
            } else if (desiredTop < visibleTop) {
                scroll.smoothScrollBy(0, desiredTop - visibleTop);
            }
        }));
    }

    private static ScrollView findAncestorScrollView(View view) {
        ViewParent parent = view.getParent();
        while (parent instanceof View) {
            if (parent instanceof ScrollView sv) {
                return sv;
            }
            parent = parent.getParent();
        }
        return null;
    }

    private static MiuixInput addLabeledNumberField(
            SimpleScreen screen, LinearLayout row, String labelText, int initialValue, int maxLength, int imeAction) {
        LinearLayout col = new LinearLayout(screen);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(screen);
        label.setText(labelText);
        label.setTextSize(MirageType.CAPTION);
        label.setTextColor(screen.getColor(R.color.mirage_muted));
        label.setPadding(screen.dp(2), 0, 0, screen.dp(4));
        col.addView(label, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        MiuixInput input = new MiuixInput(screen, labelText, InputType.TYPE_CLASS_NUMBER);
        input.setMaxLength(maxLength);
        input.setImeOptions(imeAction);
        input.setSelectAllOnFocus(true);
        input.setText(String.valueOf(initialValue));
        col.addView(input, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        LinearLayout.LayoutParams colParams = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
        row.addView(col, colParams);
        return input;
    }

    static Integer parsePositiveInt(String text) {
        Integer parsed = parseNonNegativeInt(text);
        return parsed != null && parsed > 0 ? parsed : null;
    }

    static Integer parseNonNegativeInt(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            return parsed >= 0 ? parsed : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static int resolveSelectedDuration(int durIdx, Integer customSec) {
        if (durIdx == DURATION_CUSTOM_INDEX && customSec != null
                && WallpaperBakeConfig.isValidCustomDuration(customSec)) {
            return customSec;
        }
        if (durIdx >= 0 && durIdx < DURATION_VALUES.length) {
            return DURATION_VALUES[durIdx];
        }
        return WallpaperBakeConfig.DEFAULT_DURATION_SEC;
    }

    static int resolveSelectedVideoDuration(int durIdx, Integer customSec) {
        if (durIdx == VIDEO_DURATION_CUSTOM_INDEX && customSec != null
                && WallpaperBakeConfig.isValidCustomDuration(customSec)) {
            return customSec;
        }
        if (durIdx >= 0 && durIdx < VIDEO_DURATION_VALUES.length) {
            return VIDEO_DURATION_VALUES[durIdx];
        }
        return WallpaperBakeConfig.DURATION_FULL_SOURCE;
    }

    static int resolveSelectedWarmup(int warmIdx, Integer customSec) {
        if (warmIdx == WARMUP_CUSTOM_INDEX && customSec != null
                && WallpaperBakeConfig.isValidCustomWarmup(customSec)) {
            return customSec;
        }
        if (warmIdx >= 0 && warmIdx < WARMUP_VALUES.length) {
            return WARMUP_VALUES[warmIdx];
        }
        return WallpaperBakeConfig.DEFAULT_WARMUP_SEC;
    }

    private static int sanitizeCustomDim(int dim, int fallback) {
        return dim >= WallpaperBakeConfig.MIN_DIMENSION && dim <= WallpaperBakeConfig.MAX_LONG_EDGE
                ? dim : fallback;
    }

    static int[] resolveNativeScreenSize(Context context) {
        if (context == null) {
            return WallpaperBakeConfig.resolveNativeResolution(WallpaperBakeConfig.DEFAULT_SHORT_EDGE, 1920);
        }
        Display display = resolveContextDisplay(context);
        if (display != null) {
            try {
                Display.Mode mode = display.getMode();
                if (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0) {
                    int[] oriented = orientPhysicalModeSize(
                            mode.getPhysicalWidth(), mode.getPhysicalHeight(), display.getRotation());
                    return WallpaperBakeConfig.resolveNativeResolution(oriented[0], oriented[1]);
                }
            } catch (RuntimeException ignored) {
                // Ignored: optional display mode query failed; fallback applies.
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                WindowManager wm = context.getSystemService(WindowManager.class);
                if (wm != null) {
                    Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        return WallpaperBakeConfig.resolveNativeResolution(bounds.width(), bounds.height());
                    }
                }
            } catch (RuntimeException ignored) {
                // Ignored: optional WindowMetrics query failed; fallback applies.
            }
        }
        if (display != null) {
            try {
                DisplayMetrics realDm = new DisplayMetrics();
                getLegacyRealMetrics(display, realDm);
                if (realDm.widthPixels > 0 && realDm.heightPixels > 0) {
                    return WallpaperBakeConfig.resolveNativeResolution(realDm.widthPixels, realDm.heightPixels);
                }
            } catch (RuntimeException ignored) {
                // Ignored: optional real display metrics query failed; fallback applies.
            }
        }
        DisplayMetrics dm = context.getResources() != null
                ? context.getResources().getDisplayMetrics()
                : null;
        int w = dm != null && dm.widthPixels > 0 ? dm.widthPixels : WallpaperBakeConfig.DEFAULT_SHORT_EDGE;
        int h = dm != null && dm.heightPixels > 0 ? dm.heightPixels : 1920;
        return WallpaperBakeConfig.resolveNativeResolution(w, h);
    }

    static int[] orientPhysicalModeSize(int physicalW, int physicalH, int surfaceRotation) {
        if (surfaceRotation == Surface.ROTATION_90 || surfaceRotation == Surface.ROTATION_270) {
            return new int[]{physicalH, physicalW};
        }
        return new int[]{physicalW, physicalH};
    }

    private static Display resolveContextDisplay(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Display attached = context.getDisplay();
                if (attached != null) {
                    return attached;
                }
            } catch (RuntimeException ignored) {
                // Ignored: non-visual Context (e.g. Application or Service) has no attached Display.
            }
        }
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                return dm.getDisplay(Display.DEFAULT_DISPLAY);
            }
        } catch (RuntimeException ignored) {
            // Ignored: DisplayManager lookup unavailable; fallback applies.
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private static void getLegacyRealMetrics(Display display, DisplayMetrics outMetrics) {
        display.getRealMetrics(outMetrics);
    }

    static int[] resolveSelectedDims(
            int resIdx,
            boolean cropAlign,
            Integer customW,
            Integer customH,
            float contentAspect,
            int screenW,
            int screenH) {
        if (resIdx == RES_NATIVE_INDEX) {
            return WallpaperBakeConfig.resolveNativeResolution(screenW, screenH);
        }
        if (resIdx == RES_CUSTOM_INDEX && customW != null && customH != null
                && WallpaperBakeConfig.isValidCustomResolution(customW, customH)) {
            return WallpaperBakeConfig.resolveCustomResolution(customW, customH);
        }
        int shortEdge = resIdx >= 0 && resIdx < SHORT_EDGES.length
                ? SHORT_EDGES[resIdx]
                : WallpaperBakeConfig.DEFAULT_SHORT_EDGE;
        if (cropAlign) {
            return WallpaperBakeConfig.resolveResolutionForShortEdge(shortEdge, screenW, screenH);
        }
        return WallpaperBakeConfig.resolveResolutionForAspect(shortEdge, contentAspect, screenW, screenH);
    }

    static int indexOf(int[] values, int target, int fallbackIndex) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == target) {
                return i;
            }
        }
        return fallbackIndex;
    }
}
