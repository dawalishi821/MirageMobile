package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.text.format.Formatter;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.UnaryOperator;

import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.ScenePreviewActivity;
import cn.mirage.scene.VideoWallpaperLauncher;
import cn.mirage.scene.VideoWallpaperState;
import cn.mirage.scene.WallpaperAudioVisualizer;
import cn.mirage.scene.WallpaperPlaylist;

/**
 * Dedicated configuration screen for Mirage's standalone {@code :wallpaper} live wallpaper
 * service (fill mode, FPS cap, render scale, touch interaction, seamless loop, parallax,
 * video visual tuning, Material You color hints, audio visualizer, playlist, and battery saver
 * options). Also serves as the system live wallpaper picker's {@code settingsActivity}.
 */
public final class VideoWallpaperSettingsActivity extends SimpleScreen {
    private static final int[] FILL_MODES = {
            SceneConfig.FILL_ASPECT_CROP,
            SceneConfig.FILL_ASPECT_FIT,
            SceneConfig.FILL_STRETCH
    };

    private static String[] fillLabels() {
        return new String[]{
                AppLocale.tr("裁剪铺满", "Fill Screen (Crop)"),
                AppLocale.tr("完整适应", "Fit Inside"),
                AppLocale.tr("拉伸填充", "Stretch"),
        };
    }

    private static final int[] FPS_VALUES = {60, 30, 0};

    private static String[] fpsLabels() {
        return new String[]{
                AppLocale.tr("60 FPS（推荐）", "60 FPS (Recommended)"),
                AppLocale.tr("30 FPS（省电）", "30 FPS (Power Saver)"),
                AppLocale.tr("不限（跟随屏幕/视频）", "Unlimited (Match Display/Video)"),
        };
    }

    private static final float[] RENDER_SCALES = {SceneConfig.SCALE_AUTO, 1.0f, 0.75f, 0.50f};

    private static String[] renderScaleLabels() {
        return new String[]{
                AppLocale.tr("自动（推荐）", "Auto (Recommended)"),
                AppLocale.tr("原生 100%", "Native 100%"),
                AppLocale.tr("高清 75%", "High 75%"),
                AppLocale.tr("省电 50%", "Power Saver 50%"),
        };
    }

    private static final int[] PARALLAX_MODES = {
            VideoWallpaperState.PARALLAX_OFF,
            VideoWallpaperState.PARALLAX_SCROLL,
            VideoWallpaperState.PARALLAX_GYRO,
            VideoWallpaperState.PARALLAX_BOTH
    };

    private static String[] parallaxModeLabels() {
        return new String[]{
                AppLocale.tr("关闭", "Off"),
                AppLocale.tr("桌面划屏（推荐）", "Home Scroll (Recommended)"),
                AppLocale.tr("陀螺仪体感", "Gyroscope Tilt"),
                AppLocale.tr("划屏 + 陀螺仪", "Scroll + Gyroscope"),
        };
    }

    private static final int[] PARALLAX_STRENGTH_PRESET_PERCENTS = {50, 100, 150, 200};
    private static final int PARALLAX_STRENGTH_CUSTOM_INDEX = PARALLAX_STRENGTH_PRESET_PERCENTS.length;

    private static String[] parallaxStrengthPresetLabels() {
        return new String[]{
                AppLocale.tr("柔和 50%", "Subtle 50%"),
                AppLocale.tr("标准 100%", "Standard 100%"),
                AppLocale.tr("强烈 150%", "Strong 150%"),
                AppLocale.tr("极强 200%", "Intense 200%"),
        };
    }

    private static final int[] HOME_SCROLL_PAGES_VALUES = {
            VideoWallpaperState.HOME_SCROLL_PAGES_AUTO, 2, 3, 4, 5, 6, 7, 8, 9
    };

    private static String[] homeScrollPagesLabels() {
        return new String[]{
                AppLocale.tr("自动（推荐）", "Auto (Recommended)"),
                AppLocale.tr("2 页", "2 pages"),
                AppLocale.tr("3 页", "3 pages"),
                AppLocale.tr("4 页", "4 pages"),
                AppLocale.tr("5 页", "5 pages"),
                AppLocale.tr("6 页", "6 pages"),
                AppLocale.tr("7 页", "7 pages"),
                AppLocale.tr("8 页", "8 pages"),
                AppLocale.tr("9 页", "9 pages"),
        };
    }

    private static final int[] COLOR_HINT_MODES = {
            VideoWallpaperState.COLOR_MODE_AUTO,
            VideoWallpaperState.COLOR_MODE_DISABLED,
            VideoWallpaperState.COLOR_MODE_DARK_TEXT,
            VideoWallpaperState.COLOR_MODE_DARK_THEME,
            VideoWallpaperState.COLOR_MODE_LIGHT_TEXT
    };

    private static String[] colorHintLabels() {
        return new String[]{
                AppLocale.tr("自动取色（推荐）", "Auto (Recommended)"),
                AppLocale.tr("关闭系统取色", "Disable System Colors"),
                AppLocale.tr("强制深色桌面文字", "Force Dark Launcher Text"),
                AppLocale.tr("偏好深色系统主题", "Prefer Dark System Theme"),
                AppLocale.tr("强制浅色桌面文字", "Force Light Launcher Text"),
        };
    }

    private static final float[] PLAYBACK_SPEED_VALUES = {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f};

    private static String[] playbackSpeedLabels() {
        return new String[]{
                "0.5×", "0.75×",
                AppLocale.tr("1.0×（正常）", "1.0× (Normal)"),
                "1.25×", "1.5×", "2.0×",
        };
    }

    private static final float[] BRIGHTNESS_VALUES = {0.6f, 0.8f, 1.0f, 1.2f, 1.4f};

    private static String[] brightnessLabels() {
        return new String[]{
                AppLocale.tr("暗 60%", "Dim 60%"),
                AppLocale.tr("较暗 80%", "Darker 80%"),
                AppLocale.tr("正常 100%", "Normal 100%"),
                AppLocale.tr("较亮 120%", "Brighter 120%"),
                AppLocale.tr("亮 140%", "Bright 140%"),
        };
    }

    private static final float[] CONTRAST_VALUES = {0.8f, 1.0f, 1.2f, 1.4f};

    private static String[] contrastLabels() {
        return new String[]{
                AppLocale.tr("柔和 80%", "Soft 80%"),
                AppLocale.tr("正常 100%", "Normal 100%"),
                AppLocale.tr("增强 120%", "Boosted 120%"),
                AppLocale.tr("高对比 140%", "High 140%"),
        };
    }

    private static final float[] SATURATION_VALUES = {0.0f, 0.6f, 1.0f, 1.3f, 1.6f};

    private static String[] saturationLabels() {
        return new String[]{
                AppLocale.tr("黑白 0%", "Monochrome 0%"),
                AppLocale.tr("淡雅 60%", "Muted 60%"),
                AppLocale.tr("正常 100%", "Normal 100%"),
                AppLocale.tr("鲜艳 130%", "Vivid 130%"),
                AppLocale.tr("浓郁 160%", "Rich 160%"),
        };
    }

    private static final float[] HUE_SHIFT_VALUES = {
            0.0f, -60.0f / 360.0f, -30.0f / 360.0f,
            30.0f / 360.0f, 60.0f / 360.0f, 120.0f / 360.0f, 0.5f
    };

    private static String[] hueShiftLabels() {
        return new String[]{
                AppLocale.tr("原始 0°", "Original 0°"),
                "-60°", "-30°", "+30°", "+60°", "+120°",
                AppLocale.tr("反色 180°", "Inverted 180°"),
        };
    }

    private static final float[] VOLUME_VALUES = {0.25f, 0.50f, 0.75f, 1.00f};
    private static final String[] VOLUME_LABELS = {"25%", "50%", "75%", "100%"};

    private static final int[] PLAYLIST_MODES = {
            WallpaperPlaylist.MODE_SEQUENTIAL,
            WallpaperPlaylist.MODE_RANDOM,
            WallpaperPlaylist.MODE_TIME_OF_DAY
    };

    private static String[] playlistModeLabels() {
        return new String[]{
                AppLocale.tr("按顺序轮换", "Sequential"),
                AppLocale.tr("随机不重复（推荐）", "Shuffle (Recommended)"),
                AppLocale.tr("按时段自动切换", "By Time of Day"),
        };
    }

    private static final int[] PLAYLIST_INTERVAL_MINUTES = {5, 15, 30, 60, 180, 360, 1440};

    private static String[] playlistIntervalLabels() {
        return new String[]{
                AppLocale.tr("5 分钟", "5 min"),
                AppLocale.tr("15 分钟", "15 min"),
                AppLocale.tr("30 分钟", "30 min"),
                AppLocale.tr("1 小时", "1 hr"),
                AppLocale.tr("3 小时", "3 hr"),
                AppLocale.tr("6 小时", "6 hr"),
                AppLocale.tr("24 小时", "24 hr"),
        };
    }

    private final ExecutorService worker =
            MirageExecutors.singleDaemonExecutor("mirage-video-wallpaper-settings");

    private final ActivityResultLauncher<String> recordAudioPermissionLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.RequestPermission(),
                    this::onAudioPermissionResult);
    private final ActivityResultLauncher<Intent> framingPreviewLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    this::onFramingPreviewResult);

    private boolean stateReceiverRegistered = false;
    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refreshFromDisk();
        }
    };

    private TextView statusText;
    private TextView currentTitleText;
    private MiuixButton activateButton;
    private MiuixButton adjustPropsButton;

    private MiuixSelect fillSelect;
    private MiuixSelect fpsSelect;
    private MiuixSelect renderScaleSelect;
    private MiuixToggle seamlessLoopToggle;
    private MiuixSelect parallaxModeSelect;
    private MiuixSelect homeScrollPagesSelect;
    private MiuixSelect anchorPageSelect;
    private MiuixSelect scrollParallaxStrengthSelect;
    private MiuixSelect parallaxStrengthSelect;
    private MiuixSelect colorHintModeSelect;
    private MiuixToggle touchInteractionToggle;

    private MiuixSelect playbackSpeedSelect;
    private MiuixToggle flipHorizontalToggle;
    private MiuixToggle pixelArtToggle;
    private MiuixSelect brightnessSelect;
    private MiuixSelect contrastSelect;
    private MiuixSelect saturationSelect;
    private MiuixSelect hueShiftSelect;
    private MiuixButton resetVideoEffectsButton;

    private MiuixToggle audioVisualizerToggle;
    private MiuixToggle playlistEnabledToggle;
    private MiuixSelect playlistModeSelect;
    private MiuixSelect playlistIntervalSelect;
    private MiuixToggle playlistUnlockToggle;
    private MiuixButton managePlaylistButton;
    private MiuixButton playlistNextButton;

    private MiuixToggle mutedToggle;
    private MiuixSelect volumeSelect;
    private MiuixToggle pauseOnLockToggle;
    private MiuixToggle pauseInBatterySaverToggle;
    private TextView batteryOptStatusText;
    private MiuixButton batteryOptButton;
    private MiuixButton clearStagedButton;

    private MiuixDialog activePlaylistDialog;
    private LinearLayout playlistDialogContainer;
    private MiuixDialog activeStrengthDialog;
    private MiuixDialog activeDialog;

    private boolean bindingControls = false;
    private long latestStorageBytes = 0L;
    private boolean latestActive = false;
    private boolean latestHasSource = false;
    private VideoWallpaperState latestState;
    private WallpaperPlaylist latestPlaylist = new WallpaperPlaylist();

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }
    @Override boolean observesPairing() { return false; }

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        header(getString(R.string.video_wallpaper_settings_title));
        styleSettingsPage();

        LinearLayout currentGroup = settingsGroup(AppLocale.tr("当前桌面壁纸", "Current Live Wallpaper"));
        statusText = text(currentGroup, AppLocale.tr("正在检查壁纸状态…", "Checking wallpaper status…"), 14);
        currentTitleText = text(currentGroup, "", 13);
        currentTitleText.setTextColor(getColor(R.color.mirage_muted));
        activateButton = button(currentGroup, getString(R.string.video_wallpaper_action_enable), view -> {
            if (!VideoWallpaperLauncher.isLiveWallpaperSupported(this)) {
                toast(AppLocale.tr("当前设备不支持动态壁纸", "Live wallpapers are not supported on this device"));
                return;
            }
            VideoWallpaperLauncher.openLiveWallpaperPicker(this);
        });
        stylePrimary(activateButton);
        adjustPropsButton = button(currentGroup, AppLocale.tr("预览并调整画面位置与参数", "Preview & Adjust Framing & Properties"), view -> {
            if (latestState == null || !latestHasSource) return;
            framingPreviewLauncher.launch(ScenePreviewActivity.createApplyIntent(
                    this,
                    latestState.getWallpaperType(),
                    latestState.getSourcePath(),
                    latestState.getVideoOffset(),
                    latestState.getVideoLength(),
                    latestState.getWallpaperId(),
                    latestState.getTitle(),
                    latestState.getFillMode(),
                    latestState.getAnchorZoom(),
                    latestState.getAnchorX(),
                    latestState.getAnchorY(),
                    latestState.getHomeScrollPages(),
                    latestState.getAnchorPage(),
                    getString(cn.mirage.scene.R.string.mirage_scene_btn_save_framing)));
        });
        adjustPropsButton.setVisibility(View.GONE);
        button(currentGroup, AppLocale.tr("前往已下载壁纸", "Go to Downloaded Wallpapers"), view -> startActivity(
                new Intent(this, DownloadedWallpapersActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)));

        LinearLayout visualGroup = settingsGroup(AppLocale.tr("画面与流畅度", "Display & Smoothness"));
        fillSelect = WallpaperFilters.selector(this, visualGroup, AppLocale.tr("画面填充模式", "Fill Mode"), fillLabels());
        fillSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= FILL_MODES.length) return;
            int mode = FILL_MODES[idx];
            persistUpdate(b -> b.fillMode(mode));
        });
        fpsSelect = WallpaperFilters.selector(this, visualGroup, AppLocale.tr("帧率上限", "Frame Rate Limit"), fpsLabels());
        fpsSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= FPS_VALUES.length) return;
            int fps = FPS_VALUES[idx];
            persistUpdate(b -> b.maxFps(fps));
        });
        renderScaleSelect = WallpaperFilters.selector(
                this, visualGroup, AppLocale.tr("渲染清晰度", "Render Resolution"), renderScaleLabels());
        renderScaleSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= RENDER_SCALES.length) return;
            float scale = RENDER_SCALES[idx];
            persistUpdate(b -> b.renderScale(scale));
        });
        seamlessLoopToggle = new MiuixToggle(this, AppLocale.tr("无缝循环播放", "Seamless Loop"), checked -> {
            if (bindingControls) return;
            seamlessLoopToggle.setChecked(checked);
            persistUpdate(b -> b.seamlessLoop(checked));
        });
        seamlessLoopToggle.setSummary(AppLocale.tr(
                "仅视频壁纸生效：静音时使用硬件解码无缝循环",
                "Video wallpapers only: hardware-decoded seamless loop when muted"));
        visualGroup.addView(seamlessLoopToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        parallaxModeSelect = WallpaperFilters.selector(
                this, visualGroup, AppLocale.tr("桌面视差模式", "Parallax Mode"), parallaxModeLabels());
        parallaxModeSelect.setSummary(AppLocale.tr(
                "支持多屏划屏平移或陀螺仪体感跟随",
                "Supports multi-page launcher panning or gyroscope tilt following"));
        parallaxModeSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= PARALLAX_MODES.length) return;
            int mode = PARALLAX_MODES[idx];
            persistUpdate(b -> b.parallaxMode(mode));
        });

        homeScrollPagesSelect = WallpaperFilters.selector(
                this, visualGroup, AppLocale.tr("桌面页数", "Home Screen Pages"), homeScrollPagesLabels());
        homeScrollPagesSelect.setSummary(AppLocale.tr(
                "自动读取桌面步长，读取不到时默认 3 页；可按实际页数手动对齐避免越界",
                "Reads launcher step count automatically (default 3 if unavailable); set manually to match your home screens"));
        homeScrollPagesSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= HOME_SCROLL_PAGES_VALUES.length) return;
            int pages = HOME_SCROLL_PAGES_VALUES[idx];
            persistUpdate(b -> {
                int clampedPage = VideoWallpaperState.clampAnchorPageForCount(
                        b.getAnchorPage(), pages);
                return b.homeScrollPages(pages).anchorPage(clampedPage);
            });
        });

        anchorPageSelect = WallpaperFilters.selector(
                this,
                visualGroup,
                AppLocale.tr("偏移对应页面", "Anchor Page"),
                VideoWallpaperState.buildAnchorPageLabels(VideoWallpaperState.HOME_SCROLL_PAGES_AUTO));
        anchorPageSelect.setSummary(AppLocale.tr(
                "指定在预览中调好的画面位置属于桌面第几页",
                "Choose which home screen page corresponds to your framed anchor position"));
        anchorPageSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0) return;
            persistUpdate(b -> b.anchorPage(
                    VideoWallpaperState.clampAnchorPageForCount(idx, b.getHomeScrollPages())));
        });

        scrollParallaxStrengthSelect = WallpaperFilters.selector(
                this,
                visualGroup,
                AppLocale.tr("桌面滑屏视差强度", "Scroll Parallax Strength"),
                buildParallaxStrengthLabels(VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH));
        scrollParallaxStrengthSelect.setSummary(AppLocale.tr(
                "控制切换桌面页面时的背景平移幅度，支持自定义输入 1–1000",
                "Controls background pan range across home screens; supports custom values 1–1000"));
        scrollParallaxStrengthSelect.setOnSelectionChanged(idx -> handleParallaxStrengthSelection(
                idx,
                scrollParallaxStrengthSelect,
                AppLocale.tr("自定义桌面滑屏视差强度", "Custom Scroll Parallax Strength"),
                latestState != null
                        ? latestState.getScrollParallaxStrength()
                        : VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                pct -> persistUpdate(b -> b.scrollParallaxStrength(
                        VideoWallpaperState.parallaxStrengthFromPercent(pct)))));

        parallaxStrengthSelect = WallpaperFilters.selector(
                this,
                visualGroup,
                AppLocale.tr("体感视差强度", "Gyro Parallax Strength"),
                buildParallaxStrengthLabels(VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH));
        parallaxStrengthSelect.setSummary(AppLocale.tr(
                "控制陀螺仪体感跟随的灵敏度与位移幅度，支持自定义输入 1–1000",
                "Controls gyroscope sensitivity and displacement; supports custom values 1–1000"));
        parallaxStrengthSelect.setOnSelectionChanged(idx -> handleParallaxStrengthSelection(
                idx,
                parallaxStrengthSelect,
                AppLocale.tr("自定义体感视差强度", "Custom Gyro Parallax Strength"),
                latestState != null
                        ? latestState.getParallaxStrength()
                        : VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                pct -> persistUpdate(b -> b.parallaxStrength(
                        VideoWallpaperState.parallaxStrengthFromPercent(pct)))));

        colorHintModeSelect = WallpaperFilters.selector(
                this, visualGroup, AppLocale.tr("系统取色与文字提示", "System Colors & Text Hints"), colorHintLabels());
        colorHintModeSelect.setSummary(AppLocale.tr(
                "控制桌面图标文字亮暗及 Material You 取色提示",
                "Controls launcher label contrast and Material You color hints"));
        colorHintModeSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= COLOR_HINT_MODES.length) return;
            int mode = COLOR_HINT_MODES[idx];
            persistUpdate(b -> b.colorHintMode(mode));
        });

        touchInteractionToggle = new MiuixToggle(this, AppLocale.tr("桌面触控交互", "Home Touch Interaction"), checked -> {
            if (bindingControls) return;
            touchInteractionToggle.setChecked(checked);
            persistUpdate(b -> b.touchInteraction(checked));
        });
        touchInteractionToggle.setSummary(AppLocale.tr(
                "仅场景与网页壁纸生效：将桌面点击与滑动传递给壁纸响应",
                "Scene & web wallpapers only: forwards home screen taps and swipes to the wallpaper"));
        visualGroup.addView(touchInteractionToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        LinearLayout videoEffectsGroup = settingsGroup(AppLocale.tr("视频画面调节", "Video Visual Adjustments"));
        text(videoEffectsGroup, AppLocale.tr(
                "以下调节仅对视频桌面壁纸实时生效",
                "Applied in real time for video live wallpapers only"), 12)
                .setTextColor(getColor(R.color.mirage_muted));
        playbackSpeedSelect = WallpaperFilters.selector(
                this, videoEffectsGroup, AppLocale.tr("播放倍速", "Playback Speed"), playbackSpeedLabels());
        playbackSpeedSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= PLAYBACK_SPEED_VALUES.length) return;
            float speed = PLAYBACK_SPEED_VALUES[idx];
            persistUpdate(b -> b.playbackSpeed(speed));
        });

        flipHorizontalToggle = new MiuixToggle(this, AppLocale.tr("水平镜像翻转", "Mirror Horizontally"), checked -> {
            if (bindingControls) return;
            flipHorizontalToggle.setChecked(checked);
            persistUpdate(b -> b.flipHorizontal(checked));
        });
        videoEffectsGroup.addView(flipHorizontalToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        pixelArtToggle = new MiuixToggle(
                this, AppLocale.tr("像素风锐化（最近邻采样）", "Pixel-Art Crisp Scaling (Nearest)"), checked -> {
            if (bindingControls) return;
            pixelArtToggle.setChecked(checked);
            persistUpdate(b -> b.pixelArtFilter(checked));
        });
        videoEffectsGroup.addView(pixelArtToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        brightnessSelect = WallpaperFilters.selector(
                this, videoEffectsGroup, AppLocale.tr("亮度", "Brightness"), brightnessLabels());
        brightnessSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= BRIGHTNESS_VALUES.length) return;
            float val = BRIGHTNESS_VALUES[idx];
            persistUpdate(b -> b.brightness(val));
        });

        contrastSelect = WallpaperFilters.selector(
                this, videoEffectsGroup, AppLocale.tr("对比度", "Contrast"), contrastLabels());
        contrastSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= CONTRAST_VALUES.length) return;
            float val = CONTRAST_VALUES[idx];
            persistUpdate(b -> b.contrast(val));
        });

        saturationSelect = WallpaperFilters.selector(
                this, videoEffectsGroup, AppLocale.tr("饱和度", "Saturation"), saturationLabels());
        saturationSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= SATURATION_VALUES.length) return;
            float val = SATURATION_VALUES[idx];
            persistUpdate(b -> b.saturation(val));
        });

        hueShiftSelect = WallpaperFilters.selector(
                this, videoEffectsGroup, AppLocale.tr("色相偏移", "Hue Shift"), hueShiftLabels());
        hueShiftSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= HUE_SHIFT_VALUES.length) return;
            float val = HUE_SHIFT_VALUES[idx];
            persistUpdate(b -> b.hueShift(val));
        });

        resetVideoEffectsButton = button(videoEffectsGroup, AppLocale.tr("恢复默认画面参数", "Reset Video Adjustments"), view ->
                persistUpdate(VideoWallpaperState.Builder::resetVideoEffects));
        resetVideoEffectsButton.setEnabled(false);

        LinearLayout interactivePlaylistGroup = settingsGroup(
                AppLocale.tr("音频律动与播放列表", "Audio Visualizer & Playlist"));
        audioVisualizerToggle = new MiuixToggle(
                this, AppLocale.tr("音频律动（频谱可视化）", "Audio Visualizer (Spectrum)"), checked -> {
            if (bindingControls) return;
            if (checked) {
                if (WallpaperAudioVisualizer.hasAudioPermission(this)) {
                    audioVisualizerToggle.setChecked(true);
                    persistUpdate(b -> b.audioVisualizer(true));
                } else {
                    audioVisualizerToggle.setChecked(false);
                    recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
                }
            } else {
                audioVisualizerToggle.setChecked(false);
                persistUpdate(b -> b.audioVisualizer(false));
            }
        });
        audioVisualizerToggle.setSummary(AppLocale.tr(
                "仅场景与网页壁纸生效：读取系统播放音频频谱驱动律动（不会录音，仅桌面可见时运行）",
                "Scene & web wallpapers only: drives reactive visuals from output audio spectrum (no microphone recording; only active when desktop is visible)"));
        interactivePlaylistGroup.addView(
                audioVisualizerToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        playlistEnabledToggle = new MiuixToggle(
                this, AppLocale.tr("启用壁纸轮换播放列表", "Enable Wallpaper Playlist"), checked -> {
            if (bindingControls) return;
            playlistEnabledToggle.setChecked(checked);
            persistPlaylistUpdate(b -> b.enabled(checked));
        });
        playlistEnabledToggle.setSummary(AppLocale.tr(
                "至少加入 2 张已下载壁纸后按规则自动轮换",
                "Automatically rotates after adding at least 2 downloaded wallpapers"));
        interactivePlaylistGroup.addView(
                playlistEnabledToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        playlistModeSelect = WallpaperFilters.selector(
                this, interactivePlaylistGroup, AppLocale.tr("轮换方式", "Rotation Order"), playlistModeLabels());
        playlistModeSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= PLAYLIST_MODES.length) return;
            int mode = PLAYLIST_MODES[idx];
            persistPlaylistUpdate(b -> b.mode(mode));
        });

        playlistIntervalSelect = WallpaperFilters.selector(
                this, interactivePlaylistGroup, AppLocale.tr("自动切换间隔", "Switch Interval"), playlistIntervalLabels());
        playlistIntervalSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= PLAYLIST_INTERVAL_MINUTES.length) return;
            int minutes = PLAYLIST_INTERVAL_MINUTES[idx];
            persistPlaylistUpdate(b -> b.intervalMinutes(minutes));
        });

        playlistUnlockToggle = new MiuixToggle(
                this, AppLocale.tr("解锁屏幕时切换壁纸", "Switch on Screen Unlock"), checked -> {
            if (bindingControls) return;
            playlistUnlockToggle.setChecked(checked);
            persistPlaylistUpdate(b -> b.changeOnUnlock(checked));
        });
        interactivePlaylistGroup.addView(
                playlistUnlockToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        managePlaylistButton = button(
                interactivePlaylistGroup,
                AppLocale.tr("管理播放列表（0 张）", "Manage Playlist (0)"),
                view -> openManagePlaylistDialog());
        playlistNextButton = button(interactivePlaylistGroup, AppLocale.tr("立即切换下一张", "Switch to Next Now"), view -> {
            if (latestPlaylist.getEntries().size() < 2) {
                toast(AppLocale.tr("播放列表至少需要 2 张壁纸", "Playlist needs at least 2 wallpapers"));
                return;
            }
            if (!latestActive) {
                toast(AppLocale.tr("请先启用 Mirage 动态壁纸", "Enable Mirage live wallpaper first"));
                return;
            }
            WallpaperPlaylist.requestSwitchNext(this);
            Toast.makeText(
                    this,
                    AppLocale.tr("已请求切换到下一张壁纸", "Requested switch to next wallpaper"),
                    Toast.LENGTH_SHORT).show();
        });
        playlistNextButton.setEnabled(false);

        LinearLayout powerGroup = settingsGroup(AppLocale.tr("声音与省电", "Sound & Battery"));
        mutedToggle = new MiuixToggle(this, AppLocale.tr("静音播放", "Mute Audio"), checked -> {
            if (bindingControls) return;
            mutedToggle.setChecked(checked);
            volumeSelect.setEnabled(!checked);
            persistUpdate(b -> b.muted(checked));
        });
        mutedToggle.setSummary(AppLocale.tr(
                "关闭后将自动避让音乐和视频应用，锁屏期间始终静音",
                "When unmuted, ducks/pauses for music & video apps and stays muted on lock screen"));
        powerGroup.addView(mutedToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        volumeSelect = WallpaperFilters.selector(this, powerGroup, AppLocale.tr("音量大小", "Volume"), VOLUME_LABELS);
        volumeSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= VOLUME_VALUES.length) return;
            float vol = VOLUME_VALUES[idx];
            persistUpdate(b -> b.volume(vol));
        });

        pauseOnLockToggle = new MiuixToggle(this, AppLocale.tr("锁屏时暂停播放", "Pause on Lock Screen"), checked -> {
            if (bindingControls) return;
            pauseOnLockToggle.setChecked(checked);
            persistUpdate(b -> b.pauseOnLockScreen(checked));
        });
        pauseOnLockToggle.setSummary(AppLocale.tr(
                "亮屏锁屏界面定格画面以节省电量",
                "Freezes playback while the lock screen is visible to save battery"));
        powerGroup.addView(pauseOnLockToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        pauseInBatterySaverToggle = new MiuixToggle(
                this, AppLocale.tr("省电模式自动暂停", "Pause in Battery Saver"), checked -> {
            if (bindingControls) return;
            pauseInBatterySaverToggle.setChecked(checked);
            persistUpdate(b -> b.pauseInBatterySaver(checked));
        });
        pauseInBatterySaverToggle.setSummary(AppLocale.tr(
                "系统或小米/华为/荣耀省电模式开启时自动冻结解码",
                "Automatically pauses decoding when system or Xiaomi/Huawei/Honor power saver is on"));
        powerGroup.addView(pauseInBatterySaverToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        batteryOptStatusText = text(
                powerGroup,
                getString(R.string.video_wallpaper_battery_opt_hint),
                13);
        batteryOptStatusText.setTextColor(getColor(R.color.mirage_muted));
        batteryOptButton = button(
                powerGroup,
                getString(R.string.video_wallpaper_battery_opt_btn_off),
                view -> openBatteryOptimizationSettings());

        LinearLayout lockGroup = settingsGroup(AppLocale.tr("锁屏说明与缓存", "Lock Screen & Cache"));
        text(lockGroup, AppLocale.tr(
                "部分国产系统会限制第三方动态壁纸接管锁屏，实际锁屏支持情况取决于系统实现。",
                "Some OEM ROMs restrict third-party live wallpapers on the lock screen; lock screen support depends on your system."), 13)
                .setTextColor(getColor(R.color.mirage_muted));
        clearStagedButton = button(lockGroup, AppLocale.tr("清除当前壁纸配置与缓存", "Clear Current Wallpaper Config & Cache"), view -> confirmClearStaged());
        clearStagedButton.setEnabled(false);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!stateReceiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(VideoWallpaperState.ACTION_VIDEO_WALLPAPER_UPDATED);
            filter.addAction(WallpaperPlaylist.ACTION_PLAYLIST_UPDATED);
            try {
                ContextCompat.registerReceiver(
                        this, stateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
                stateReceiverRegistered = true;
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override protected void onResume() {
        super.onResume();
        refreshBatteryOptimizationStatus();
        refreshFromDisk();
    }

    @Override protected void onStop() {
        if (stateReceiverRegistered) {
            stateReceiverRegistered = false;
            try {
                unregisterReceiver(stateReceiver);
            } catch (IllegalArgumentException ignored) {
            }
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (activePlaylistDialog != null) {
            activePlaylistDialog.dismiss();
            activePlaylistDialog = null;
        }
        playlistDialogContainer = null;
        if (activeStrengthDialog != null) {
            activeStrengthDialog.dismiss();
            activeStrengthDialog = null;
        }
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
        worker.shutdown();
        super.onDestroy();
    }

    private void onAudioPermissionResult(Boolean granted) {
        if (Boolean.TRUE.equals(granted)) {
            persistUpdate(b -> b.audioVisualizer(true));
        } else {
            if (audioVisualizerToggle != null) {
                audioVisualizerToggle.setChecked(false);
            }
            persistUpdate(b -> b.audioVisualizer(false));
            toast(AppLocale.tr("未授予音频权限，无法启用频谱律动", "Audio permission denied; cannot enable visualizer"));
        }
    }

    private void onFramingPreviewResult(androidx.activity.result.ActivityResult result) {
        if (result == null || result.getResultCode() != RESULT_OK || result.getData() == null) {
            return;
        }
        Intent data = result.getData();
        int fillMode = data.getIntExtra(
                ScenePreviewActivity.EXTRA_RESULT_FILL_MODE, SceneConfig.DEFAULT_FILL_MODE);
        float zoom = data.getFloatExtra(
                ScenePreviewActivity.EXTRA_RESULT_ANCHOR_ZOOM, VideoWallpaperState.DEFAULT_ANCHOR_ZOOM);
        float anchorX = data.getFloatExtra(
                ScenePreviewActivity.EXTRA_RESULT_ANCHOR_X, VideoWallpaperState.DEFAULT_ANCHOR_POS);
        float anchorY = data.getFloatExtra(
                ScenePreviewActivity.EXTRA_RESULT_ANCHOR_Y, VideoWallpaperState.DEFAULT_ANCHOR_POS);
        int anchorPage = data.getIntExtra(ScenePreviewActivity.EXTRA_RESULT_ANCHOR_PAGE, -1);
        int homeScrollPages = data.getIntExtra(ScenePreviewActivity.EXTRA_RESULT_HOME_SCROLL_PAGES, -1);
        persistUpdate(b -> {
            b.fillMode(fillMode).anchorViewport(zoom, anchorX, anchorY);
            if (homeScrollPages >= 0) {
                b.homeScrollPages(homeScrollPages);
            }
            int targetAnchorPage = anchorPage >= 0 ? anchorPage : b.getAnchorPage();
            return b.anchorPage(VideoWallpaperState.clampAnchorPageForCount(
                    targetAnchorPage, b.getHomeScrollPages()));
        });
        Toast.makeText(
                this,
                AppLocale.tr("已更新桌面壁纸位置", "Updated wallpaper framing position"),
                Toast.LENGTH_SHORT).show();
    }

    private void openBatteryOptimizationSettings() {
        Intent ignoreIntent = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        try {
            startActivity(ignoreIntent);
            toast(AppLocale.tr(
                    "请在列表中找到 Mirage 并设为「无限制」或关闭电池优化",
                    "Find Mirage in the list and set battery usage to \"Unrestricted\""));
            return;
        } catch (RuntimeException ignored) {
        }
        try {
            startActivity(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
            toast(AppLocale.tr(
                    "请在「应用耗电管理 / 电池」中设为允许后台运行",
                    "Set battery usage to allow background running in App info > Battery"));
        } catch (RuntimeException ignored) {
            toast(AppLocale.tr(
                    "无法打开系统电池设置，请手动在系统设置中关闭 Mirage 的电池优化",
                    "Unable to open battery settings; manually disable battery optimization for Mirage"));
        }
    }

    private void refreshBatteryOptimizationStatus() {
        if (batteryOptStatusText == null || batteryOptButton == null) {
            return;
        }
        boolean ignoring = false;
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null) {
                ignoring = pm.isIgnoringBatteryOptimizations(getPackageName());
            }
        } catch (RuntimeException ignored) {
        }
        if (ignoring) {
            batteryOptStatusText.setText(R.string.video_wallpaper_battery_opt_status_on);
            batteryOptButton.setText(getString(R.string.video_wallpaper_battery_opt_btn_on));
        } else {
            batteryOptStatusText.setText(R.string.video_wallpaper_battery_opt_status_off);
            batteryOptButton.setText(getString(R.string.video_wallpaper_battery_opt_btn_off));
        }
    }

    private void refreshFromDisk() {
        if (isDestroyed() || worker.isShutdown()) return;
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperSettingsActivity> selfRef = new WeakReference<>(this);
        MirageExecutors.executeQuietly(worker, () -> {
            VideoWallpaperState state = VideoWallpaperState.load(appCtx);
            WallpaperPlaylist playlist = WallpaperPlaylist.load(appCtx);
            boolean hasSource = state.hasValidSource();
            boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx);
            boolean supported = VideoWallpaperLauncher.isLiveWallpaperSupported(appCtx);
            long bytes = VideoWallpaperState.stagedMediaBytes(appCtx);
            VideoWallpaperSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) return;
            self.runOnUiThread(() -> {
                VideoWallpaperSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) return;
                ui.renderState(state, playlist, hasSource, active, supported, bytes);
                ui.rebuildPlaylistDialogContent();
            });
        });
    }

    private void persistUpdate(UnaryOperator<VideoWallpaperState.Builder> updater) {
        if (isDestroyed() || worker.isShutdown()) return;
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperSettingsActivity> selfRef = new WeakReference<>(this);
        MirageExecutors.executeQuietly(worker, () -> {
            VideoWallpaperState next = VideoWallpaperState.updateSettings(appCtx, updater);
            WallpaperPlaylist playlist = WallpaperPlaylist.load(appCtx);
            boolean hasSource = next.hasValidSource();
            boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx);
            boolean supported = VideoWallpaperLauncher.isLiveWallpaperSupported(appCtx);
            long bytes = VideoWallpaperState.stagedMediaBytes(appCtx);
            VideoWallpaperSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) return;
            self.runOnUiThread(() -> {
                VideoWallpaperSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) return;
                ui.renderState(next, playlist, hasSource, active, supported, bytes);
            });
        });
    }

    private void persistPlaylistUpdate(UnaryOperator<WallpaperPlaylist.Builder> updater) {
        persistPlaylistOp(ctx -> WallpaperPlaylist.update(ctx, updater));
    }

    private void persistPlaylistOp(Function<Context, WallpaperPlaylist> op) {
        if (isDestroyed() || worker.isShutdown() || op == null) return;
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperSettingsActivity> selfRef = new WeakReference<>(this);
        MirageExecutors.executeQuietly(worker, () -> {
            WallpaperPlaylist nextPlaylist = op.apply(appCtx);
            VideoWallpaperState state = VideoWallpaperState.load(appCtx);
            boolean hasSource = state.hasValidSource();
            boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx);
            boolean supported = VideoWallpaperLauncher.isLiveWallpaperSupported(appCtx);
            long bytes = VideoWallpaperState.stagedMediaBytes(appCtx);
            VideoWallpaperSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) return;
            self.runOnUiThread(() -> {
                VideoWallpaperSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) return;
                ui.renderState(state, nextPlaylist, hasSource, active, supported, bytes);
                ui.rebuildPlaylistDialogContent();
            });
        });
    }

    private void openManagePlaylistDialog() {
        if (activePlaylistDialog != null && activePlaylistDialog.isShowing()) {
            return;
        }
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(10), dp(4), dp(10), dp(8));
        playlistDialogContainer = container;
        rebuildPlaylistDialogContent();

        ScrollView containerScroll = new ScrollView(this);
        containerScroll.addView(container);
        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.tr("管理轮换播放列表", "Manage Playlist"))
                .content(containerScroll)
                .negative(AppLocale.tr("关闭", "Close"), null);
        activePlaylistDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activePlaylistDialog == d) {
                activePlaylistDialog = null;
                playlistDialogContainer = null;
            }
        });
        dialog.show();
    }

    private void rebuildPlaylistDialogContent() {
        if (playlistDialogContainer == null || isDestroyed() || isFinishing()) {
            return;
        }
        LinearLayout container = playlistDialogContainer;
        container.removeAllViews();
        List<WallpaperPlaylist.Entry> entries = latestPlaylist.getEntries();
        if (entries.isEmpty()) {
            TextView empty = text(
                    container,
                    AppLocale.tr(
                            "播放列表为空，可在「已下载」中打开任意壁纸将其加入轮换播放列表。",
                            "Playlist is empty. Open any wallpaper in Downloads to add it."),
                    13);
            empty.setTextColor(getColor(R.color.mirage_muted));
            return;
        }
        int count = entries.size();
        for (int i = 0; i < count; i++) {
            final int index = i;
            final WallpaperPlaylist.Entry entry = entries.get(i);
            LinearLayout card = detailCard(container);
            String title = entry.getTitle().isEmpty() ? entry.getWallpaperId() : entry.getTitle();
            String typeLabel = getString(VideoWallpaperApplier.typeNameRes(entry.getWallpaperType()));
            text(card, (i + 1) + ". " + typeLabel + " · " + title, 14);

            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            card.addView(btnRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

            MiuixButton upBtn = new MiuixButton(this, AppLocale.tr("上移", "Move Up"), v ->
                    persistPlaylistOp(ctx -> WallpaperPlaylist.moveEntry(ctx, index, index - 1)));
            upBtn.setCompact(true);
            upBtn.setEnabled(i > 0);
            btnRow.addView(upBtn, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.0f));

            MiuixButton downBtn = new MiuixButton(this, AppLocale.tr("下移", "Move Down"), v ->
                    persistPlaylistOp(ctx -> WallpaperPlaylist.moveEntry(ctx, index, index + 1)));
            downBtn.setCompact(true);
            downBtn.setEnabled(i + 1 < count);
            btnRow.addView(downBtn, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.0f));

            MiuixButton removeBtn = new MiuixButton(this, AppLocale.tr("移除", "Remove"), v ->
                    persistPlaylistOp(ctx ->
                            WallpaperPlaylist.removeEntry(ctx, entry.getWallpaperId())));
            removeBtn.setCompact(true);
            btnRow.addView(removeBtn, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.0f));
        }
        button(container, AppLocale.tr("清空播放列表", "Clear Playlist"), view -> confirmClearPlaylist());
    }

    private void showConfirmDialog(MiuixDialog dialog) {
        activeDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeDialog == d) {
                activeDialog = null;
            }
        });
        dialog.show();
    }

    private void confirmClearPlaylist() {
        if (isFinishing() || isDestroyed() || (activeDialog != null && activeDialog.isShowing())) return;
        showConfirmDialog(new MiuixDialog(this)
                .title(AppLocale.tr("清空轮换播放列表？", "Clear playlist?"))
                .message(AppLocale.tr(
                        "将从轮换播放列表中移除全部壁纸，不会删除本机已下载文件。",
                        "Removes all wallpapers from the playlist without deleting downloaded files."))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("清空", "Clear"), () -> persistPlaylistOp(WallpaperPlaylist::clearEntries)));
    }

    private void confirmClearStaged() {
        if (isFinishing() || isDestroyed() || (activeDialog != null && activeDialog.isShowing())) return;
        if (latestActive) {
            toast(AppLocale.tr(
                    "Mirage 动态壁纸正在运行中，请先切换为其他系统壁纸后再清除",
                    "Mirage live wallpaper is currently active; switch to another wallpaper before clearing"));
            return;
        }
        String message = latestStorageBytes > 0L
                ? AppLocale.trf(
                        "将清除当前桌面壁纸配置并删除已准备的运行副本（%s），不会删除「已下载」中的原始壁纸文件。",
                        "Clears the current live wallpaper settings and staged runtime copy (%s); original files in Downloads are preserved.",
                        Formatter.formatFileSize(this, latestStorageBytes))
                : AppLocale.tr(
                        "将清除当前桌面壁纸配置，不会删除「已下载」中的原始壁纸文件。",
                        "Clears the current live wallpaper settings; original files in Downloads are preserved.");
        showConfirmDialog(new MiuixDialog(this)
                .title(AppLocale.tr("清除当前壁纸配置与缓存？", "Clear current wallpaper config & cache?"))
                .message(message)
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("清除", "Clear"), this::performClearStaged));
    }

    private void performClearStaged() {
        if (isDestroyed() || worker.isShutdown()) return;
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperSettingsActivity> selfRef = new WeakReference<>(this);
        MirageExecutors.executeQuietly(worker, () -> {
            boolean cleared = VideoWallpaperState.clearStagedMedia(appCtx);
            VideoWallpaperState next = VideoWallpaperState.load(appCtx);
            WallpaperPlaylist playlist = WallpaperPlaylist.load(appCtx);
            boolean hasSource = next.hasValidSource();
            boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx);
            boolean supported = VideoWallpaperLauncher.isLiveWallpaperSupported(appCtx);
            long bytes = VideoWallpaperState.stagedMediaBytes(appCtx);
            VideoWallpaperSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) return;
            self.runOnUiThread(() -> {
                VideoWallpaperSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) return;
                ui.renderState(next, playlist, hasSource, active, supported, bytes);
                ui.toast(cleared
                        ? AppLocale.tr("已清除当前壁纸配置与缓存", "Cleared current wallpaper config & cache")
                        : AppLocale.tr("清除壁纸配置失败", "Failed to clear wallpaper config"));
            });
        });
    }

    private void renderState(
            VideoWallpaperState state,
            WallpaperPlaylist playlist,
            boolean hasSource,
            boolean active,
            boolean supported,
            long storageBytes) {
        latestActive = active;
        latestHasSource = hasSource;
        latestStorageBytes = storageBytes;
        latestState = state;
        latestPlaylist = playlist != null ? playlist : new WallpaperPlaylist();

        String typeLabel = getString(VideoWallpaperApplier.typeNameRes(state.getWallpaperType()));
        if (!supported) {
            statusText.setText(R.string.video_wallpaper_status_unsupported);
        } else if (active && hasSource) {
            statusText.setText(getString(R.string.video_wallpaper_status_running_typed, typeLabel));
        } else if (active) {
            statusText.setText(R.string.video_wallpaper_status_enabled_empty);
        } else if (hasSource) {
            statusText.setText(R.string.video_wallpaper_status_ready);
        } else {
            statusText.setText(R.string.video_wallpaper_status_unset);
        }

        String title = state.getTitle();
        if (hasSource) {
            String displayTitle = title.isEmpty() ? state.getWallpaperId() : title;
            if (SceneConfig.TYPE_VIDEO.equals(state.getWallpaperType()) && storageBytes > 0L) {
                currentTitleText.setText(getString(
                        R.string.video_wallpaper_current_selected_video,
                        displayTitle,
                        Formatter.formatFileSize(this, storageBytes)));
            } else {
                currentTitleText.setText(getString(
                        R.string.video_wallpaper_current_selected_non_video,
                        typeLabel,
                        displayTitle));
            }
        } else {
            currentTitleText.setText(R.string.video_wallpaper_current_empty);
        }

        adjustPropsButton.setVisibility(hasSource ? View.VISIBLE : View.GONE);
        refreshBatteryOptimizationStatus();

        activateButton.setText(getString(active
                ? R.string.video_wallpaper_action_reselect
                : R.string.video_wallpaper_action_enable));
        clearStagedButton.setEnabled(!active && (storageBytes > 0L || state.hasConfiguredSource()));

        int playlistCount = latestPlaylist.getEntries().size();
        managePlaylistButton.setText(AppLocale.trf("管理播放列表（%d 张）", "Manage Playlist (%d)", playlistCount));
        playlistNextButton.setEnabled(playlistCount >= 2 && active);

        bindingControls = true;
        try {
            fillSelect.setSelection(indexOfInt(FILL_MODES, state.getFillMode(), 0));
            fpsSelect.setSelection(indexOfInt(FPS_VALUES, state.getMaxFps(), 0));
            renderScaleSelect.setSelection(indexOfRenderScale(state.getRenderScale()));
            seamlessLoopToggle.setChecked(state.isSeamlessLoop());

            parallaxModeSelect.setSelection(indexOfInt(PARALLAX_MODES, state.getParallaxMode(), 1));
            homeScrollPagesSelect.setSelection(
                    indexOfInt(HOME_SCROLL_PAGES_VALUES, state.getHomeScrollPages(), 0));
            homeScrollPagesSelect.setEnabled(state.isScrollParallax());
            anchorPageSelect.setValues(
                    VideoWallpaperState.buildAnchorPageLabels(state.getHomeScrollPages()));
            anchorPageSelect.setSelection(VideoWallpaperState.clampAnchorPageForCount(
                    state.getAnchorPage(), state.getHomeScrollPages()));
            anchorPageSelect.setEnabled(state.isScrollParallax());
            bindParallaxStrengthSelect(
                    scrollParallaxStrengthSelect, state.getScrollParallaxStrength());
            scrollParallaxStrengthSelect.setEnabled(state.isScrollParallax());
            bindParallaxStrengthSelect(
                    parallaxStrengthSelect, state.getParallaxStrength());
            parallaxStrengthSelect.setEnabled(state.isGyroParallax());

            colorHintModeSelect.setSelection(
                    indexOfInt(COLOR_HINT_MODES, state.getColorHintMode(), 0));
            touchInteractionToggle.setChecked(state.isTouchInteraction());

            playbackSpeedSelect.setSelection(
                    indexOfClosestFloat(PLAYBACK_SPEED_VALUES, state.getPlaybackSpeed(), 2));
            flipHorizontalToggle.setChecked(state.isFlipHorizontal());
            pixelArtToggle.setChecked(state.isPixelArtFilter());
            brightnessSelect.setSelection(
                    indexOfClosestFloat(BRIGHTNESS_VALUES, state.getBrightness(), 2));
            contrastSelect.setSelection(
                    indexOfClosestFloat(CONTRAST_VALUES, state.getContrast(), 1));
            saturationSelect.setSelection(
                    indexOfClosestFloat(SATURATION_VALUES, state.getSaturation(), 2));
            hueShiftSelect.setSelection(
                    indexOfClosestFloat(HUE_SHIFT_VALUES, state.getHueShift(), 0));
            resetVideoEffectsButton.setEnabled(state.hasCustomVideoEffects());

            audioVisualizerToggle.setChecked(state.isAudioVisualizer());
            playlistEnabledToggle.setChecked(latestPlaylist.isEnabled());
            playlistModeSelect.setSelection(
                    indexOfInt(PLAYLIST_MODES, latestPlaylist.getMode(), 1));
            playlistIntervalSelect.setSelection(
                    indexOfInt(PLAYLIST_INTERVAL_MINUTES, latestPlaylist.getIntervalMinutes(), 2));
            playlistIntervalSelect.setEnabled(
                    latestPlaylist.getMode() != WallpaperPlaylist.MODE_TIME_OF_DAY);
            playlistUnlockToggle.setChecked(latestPlaylist.isChangeOnUnlock());

            mutedToggle.setChecked(state.isMuted());
            volumeSelect.setSelection(indexOfClosestFloat(VOLUME_VALUES, state.getVolume(), 1));
            volumeSelect.setEnabled(!state.isMuted());
            pauseOnLockToggle.setChecked(state.isPauseOnLockScreen());
            pauseInBatterySaverToggle.setChecked(state.isPauseInBatterySaver());
        } finally {
            bindingControls = false;
        }
    }

    static int parseCustomParallaxStrengthPercent(String raw) {
        if (raw == null) {
            return -1;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            if (parsed < VideoWallpaperState.MIN_PARALLAX_STRENGTH_PERCENT
                    || parsed > VideoWallpaperState.MAX_PARALLAX_STRENGTH_PERCENT) {
                return -1;
            }
            return parsed;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private void handleParallaxStrengthSelection(
            int idx,
            MiuixSelect targetSelect,
            String dialogTitle,
            float currentStrength,
            IntConsumer onPercentConfirmed) {
        if (bindingControls || idx < 0) {
            return;
        }
        if (idx < PARALLAX_STRENGTH_PRESET_PERCENTS.length) {
            onPercentConfirmed.accept(PARALLAX_STRENGTH_PRESET_PERCENTS[idx]);
            return;
        }
        if (idx == PARALLAX_STRENGTH_CUSTOM_INDEX) {
            showCustomParallaxStrengthDialog(
                    dialogTitle, targetSelect, currentStrength, onPercentConfirmed);
        }
    }

    private void showCustomParallaxStrengthDialog(
            String dialogTitle,
            MiuixSelect targetSelect,
            float currentStrength,
            IntConsumer onConfirmed) {
        if (isDestroyed() || isFinishing()) {
            return;
        }
        if (activeStrengthDialog != null && activeStrengthDialog.isShowing()) {
            activeStrengthDialog.dismiss();
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        MiuixInput field = input(form, AppLocale.tr("输入强度数值（1–1000）", "Enter strength (1–1000)"), InputType.TYPE_CLASS_NUMBER);
        field.setMaxLength(4);
        field.setSelectAllOnFocus(true);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        field.setText(String.valueOf(VideoWallpaperState.parallaxStrengthToPercent(currentStrength)));

        MiuixDialog dialog = new MiuixDialog(this)
                .title(dialogTitle)
                .message(AppLocale.tr(
                        "请输入 1–1000 的整数（100 为标准强度，数值越大视差位移越明显）。",
                        "Enter an integer from 1 to 1000 (100 is standard; higher values increase parallax movement)."))
                .content(form)
                .negative(AppLocale.tr("取消", "Cancel"), null);
        activeStrengthDialog = dialog;
        final boolean[] committed = {false};
        Runnable submitAction = () -> {
            if (committed[0]) return;
            int parsed = parseCustomParallaxStrengthPercent(field.getText());
            if (parsed < 0) {
                field.setError(AppLocale.tr("请输入 1–1000 之间的整数", "Enter an integer between 1 and 1000"));
                return;
            }
            committed[0] = true;
            field.clearInputFocus();
            dialog.dismiss();
            onConfirmed.accept(parsed);
        };
        field.setAction(submitAction);
        dialog.submit(AppLocale.tr("确定", "OK"), submitAction);
        dialog.setOnDismissListener(d -> {
            if (activeStrengthDialog == d) {
                activeStrengthDialog = null;
            }
            if (!committed[0] && !isDestroyed()) {
                bindingControls = true;
                try {
                    bindParallaxStrengthSelect(targetSelect, currentStrength);
                } finally {
                    bindingControls = false;
                }
            }
        });
        dialog.show();
        field.focusInput();
    }

    private static String[] buildParallaxStrengthLabels(float strength) {
        int pct = VideoWallpaperState.parallaxStrengthToPercent(strength);
        boolean isPreset = indexOfInt(PARALLAX_STRENGTH_PRESET_PERCENTS, pct, -1) >= 0;
        String[] presetLabels = parallaxStrengthPresetLabels();
        String[] labels = new String[presetLabels.length + 1];
        System.arraycopy(
                presetLabels, 0, labels, 0, presetLabels.length);
        labels[PARALLAX_STRENGTH_CUSTOM_INDEX] =
                isPreset
                        ? AppLocale.tr("自定义（1–1000）", "Custom (1–1000)")
                        : AppLocale.trf("自定义（当前 %d%%）", "Custom (%d%%)", pct);
        return labels;
    }

    private static void bindParallaxStrengthSelect(MiuixSelect select, float strength) {
        if (select == null) {
            return;
        }
        int pct = VideoWallpaperState.parallaxStrengthToPercent(strength);
        select.setValues(buildParallaxStrengthLabels(strength));
        int presetIdx = indexOfInt(PARALLAX_STRENGTH_PRESET_PERCENTS, pct, -1);
        if (presetIdx >= 0) {
            select.setSelection(presetIdx);
            select.setRightTextOverride(null);
        } else {
            select.setSelection(PARALLAX_STRENGTH_CUSTOM_INDEX);
            select.setRightTextOverride(AppLocale.trf("自定义 %d%%", "Custom %d%%", pct));
        }
    }

    private static int indexOfInt(int[] values, int target, int fallbackIdx) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == target) {
                return i;
            }
        }
        return fallbackIdx;
    }

    private static int indexOfRenderScale(float renderScale) {
        float normalized = VideoWallpaperState.normalizeRenderScale(renderScale);
        if (normalized <= 0.0f) return 0;
        return indexOfClosestFloatFrom(RENDER_SCALES, normalized, 1, 1);
    }

    private static int indexOfClosestFloat(float[] values, float target, int fallbackIdx) {
        return indexOfClosestFloatFrom(values, target, 0, fallbackIdx);
    }

    private static int indexOfClosestFloatFrom(
            float[] values, float target, int startIdx, int fallbackIdx) {
        if (!Float.isFinite(target)) {
            return fallbackIdx;
        }
        int bestIdx = fallbackIdx;
        float bestDiff = Float.MAX_VALUE;
        for (int i = startIdx; i < values.length; i++) {
            float diff = Math.abs(values[i] - target);
            if (diff < bestDiff) {
                bestDiff = diff;
                bestIdx = i;
            }
        }
        return bestIdx;
    }
}
