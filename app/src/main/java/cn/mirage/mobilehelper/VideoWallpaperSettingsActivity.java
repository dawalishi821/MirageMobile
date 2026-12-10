package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.WallpaperManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.format.Formatter;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.app.ActivityCompat;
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
 * Main configuration screen for Mirage's standalone {@code :wallpaper} live wallpaper service.
 * Keeps common controls focused on this page and delegates low-level rendering/system options to
 * {@link VideoWallpaperAdvancedSettingsActivity}. Also serves as the system live wallpaper
 * picker's {@code settingsActivity}.
 */
public final class VideoWallpaperSettingsActivity extends SimpleScreen {
    private static final String UI_PREFS_NAME = "video_wallpaper_settings_ui";
    private static final String KEY_ASKED_RECORD_AUDIO = "asked_record_audio";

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

    // Balanced (60 FPS + Auto), Power Saver (30 FPS + 50%), Max Quality (Unlimited + 100%).
    private static final int[] QUALITY_PRESET_FPS = {60, 30, 0};
    private static final float[] QUALITY_PRESET_SCALES = {SceneConfig.SCALE_AUTO, 0.50f, 1.0f};

    private static String[] qualityPresetLabels() {
        return new String[]{
                AppLocale.tr("均衡（推荐）", "Balanced (Recommended)"),
                AppLocale.tr("省电", "Power Saver"),
                AppLocale.tr("最高画质", "Max Quality"),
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
                AppLocale.tr("桌面划屏", "Home Scroll"),
                AppLocale.tr("陀螺仪体感", "Gyroscope Tilt"),
                AppLocale.tr("划屏 + 陀螺仪", "Scroll + Gyroscope"),
        };
    }

    private static final int[] PARALLAX_STRENGTH_PRESET_PERCENTS = {50, 100, 150, 200};

    private static String[] parallaxStrengthPresetLabels() {
        return new String[]{
                AppLocale.tr("柔和 50%", "Subtle 50%"),
                AppLocale.tr("标准 100%", "Standard 100%"),
                AppLocale.tr("强烈 150%", "Strong 150%"),
                AppLocale.tr("极强 200%", "Intense 200%"),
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

    private static final class VideoEffectsDialogControls {
        final MiuixSelect playbackSpeed;
        final MiuixToggle flipHorizontal;
        final MiuixSelect brightness;
        final MiuixSelect contrast;
        final MiuixSelect saturation;
        final MiuixSelect hueShift;
        final MiuixButton resetButton;

        VideoEffectsDialogControls(
                MiuixSelect playbackSpeed,
                MiuixToggle flipHorizontal,
                MiuixSelect brightness,
                MiuixSelect contrast,
                MiuixSelect saturation,
                MiuixSelect hueShift,
                MiuixButton resetButton) {
            this.playbackSpeed = playbackSpeed;
            this.flipHorizontal = flipHorizontal;
            this.brightness = brightness;
            this.contrast = contrast;
            this.saturation = saturation;
            this.hueShift = hueShift;
            this.resetButton = resetButton;
        }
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
    private MiuixButton removeCurrentButton;

    private MiuixSettingRow framingRow;
    private MiuixSelect parallaxModeSelect;
    private MiuixSettingRow scrollParallaxStrengthRow;
    private MiuixSettingRow gyroParallaxStrengthRow;
    private MiuixSettingRow videoEffectsRow;

    private MiuixSettingRow qualityPresetRow;
    private MiuixToggle keepFrameRateToggle;
    private MiuixToggle pauseOnLockToggle;
    private MiuixToggle pauseInBatterySaverToggle;
    private TextView batteryOptStatusText;
    private MiuixButton batteryOptButton;

    private MiuixToggle mutedToggle;
    private MiuixSelect volumeSelect;
    private MiuixToggle audioVisualizerToggle;

    private MiuixToggle playlistEnabledToggle;
    private LinearLayout playlistChildrenContainer;
    private LinearLayout playlistFewHintContainer;
    private TextView playlistFewHintText;
    private MiuixSelect playlistModeSelect;
    private MiuixSelect playlistIntervalSelect;
    private MiuixToggle playlistUnlockToggle;
    private MiuixSettingRow managePlaylistRow;
    private MiuixSettingRow playlistNextRow;

    private MiuixDialog activePlaylistDialog;
    private LinearLayout playlistDialogContainer;
    private MiuixDialog activeVideoEffectsDialog;
    private VideoEffectsDialogControls videoEffectsControls;

    private boolean bindingControls = false;
    private long latestStorageBytes = 0L;
    private boolean latestActive = false;
    private boolean latestHasSource = false;
    private VideoWallpaperState latestState;
    private WallpaperPlaylist latestPlaylist = new WallpaperPlaylist();

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }
    @Override boolean showsPeerTransferBar() { return false; }
    @Override boolean observesPairing() { return false; }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        header(getString(R.string.video_wallpaper_settings_title));
        styleSettingsPage();

        // 1. Current live wallpaper card
        LinearLayout currentGroup = settingsGroup(AppLocale.tr("当前桌面壁纸", "Current Live Wallpaper"));
        statusText = text(currentGroup, AppLocale.tr("正在检查壁纸状态…", "Checking wallpaper status…"), MirageType.SUBHEAD);
        currentTitleText = text(currentGroup, "", MirageType.FOOTNOTE);
        currentTitleText.setTextColor(getColor(R.color.mirage_muted));
        activateButton = button(currentGroup, getString(R.string.video_wallpaper_action_enable), view -> {
            if (!VideoWallpaperLauncher.isLiveWallpaperSupported(this)) {
                toast(AppLocale.tr("当前设备不支持动态壁纸", "Live wallpapers are not supported on this device"));
                return;
            }
            VideoWallpaperLauncher.openLiveWallpaperPicker(this);
        });
        stylePrimary(activateButton);

        TextView lockNote = text(currentGroup, AppLocale.tr(
                "部分国产系统会限制第三方动态壁纸接管锁屏，实际锁屏支持情况取决于系统实现。",
                "Some OEM ROMs restrict third-party live wallpapers on the lock screen; "
                        + "lock screen support depends on your system."),
                MirageType.CAPTION);
        lockNote.setTextColor(getColor(R.color.mirage_muted));

        button(currentGroup, AppLocale.tr("前往已下载壁纸", "Go to Downloaded Wallpapers"),
                view -> openDownloadedWallpapers());
        removeCurrentButton = button(
                currentGroup,
                AppLocale.tr("移除当前壁纸", "Remove Current Wallpaper"),
                view -> onRemoveCurrentWallpaperClicked());
        removeCurrentButton.setEnabled(false);

        // 2. Framing, parallax, and collapsed video visual adjustments
        LinearLayout displayGroup = settingsGroup(AppLocale.tr("画面与视差", "Display & Parallax"));
        framingRow = settingsRow(
                displayGroup,
                AppLocale.tr("调整画面位置", "Adjust Framing"),
                this::openFramingPreview);
        framingRow.setEnabled(false);

        parallaxModeSelect = WallpaperFilters.selector(
                this, displayGroup, AppLocale.tr("视差效果", "Parallax Effect"), parallaxModeLabels());
        parallaxModeSelect.setSummary(AppLocale.tr(
                "支持多屏划屏平移或陀螺仪体感跟随",
                "Multi-page home screen panning or gyroscope tilt"));
        parallaxModeSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= PARALLAX_MODES.length) {
                return;
            }
            int mode = PARALLAX_MODES[idx];
            persistUpdate(b -> b.parallaxMode(mode));
        });

        scrollParallaxStrengthRow = settingsRow(
                displayGroup,
                AppLocale.tr("划屏视差强度", "Scroll Parallax Strength"),
                () -> openParallaxStrengthPresetDialog(
                        AppLocale.tr("划屏视差强度", "Scroll Parallax Strength"),
                        latestState != null
                                ? latestState.getScrollParallaxStrength()
                                : VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                        pct -> persistUpdate(b -> b.scrollParallaxStrength(
                                VideoWallpaperState.parallaxStrengthFromPercent(pct)))));
        scrollParallaxStrengthRow.setVisibility(View.GONE);

        gyroParallaxStrengthRow = settingsRow(
                displayGroup,
                AppLocale.tr("体感视差强度", "Gyro Parallax Strength"),
                () -> openParallaxStrengthPresetDialog(
                        AppLocale.tr("体感视差强度", "Gyro Parallax Strength"),
                        latestState != null
                                ? latestState.getParallaxStrength()
                                : VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                        pct -> persistUpdate(b -> b.parallaxStrength(
                                VideoWallpaperState.parallaxStrengthFromPercent(pct)))));
        gyroParallaxStrengthRow.setVisibility(View.GONE);

        videoEffectsRow = settingsRow(
                displayGroup,
                AppLocale.tr("视频画面调节", "Video Visual Adjustments"),
                this::openVideoEffectsDialog);
        videoEffectsRow.setSummary(AppLocale.tr("默认", "Default"));

        // 3. Quality & battery
        LinearLayout powerGroup = settingsGroup(AppLocale.tr("画质与耗电", "Quality & Battery"));
        qualityPresetRow = settingsRow(
                powerGroup,
                AppLocale.tr("画质与耗电", "Quality & Battery"),
                this::openQualityPresetDialog);

        keepFrameRateToggle = new MiuixToggle(
                this, AppLocale.tr("始终保持帧率", "Always Keep Frame Rate"), checked -> {
            if (bindingControls) {
                return;
            }
            keepFrameRateToggle.setChecked(checked);
            persistUpdate(b -> b.keepFrameRate(checked));
        });
        keepFrameRateToggle.setSummary(AppLocale.tr(
                "高温或电量低于 20% 时不自动降至 30 帧，始终按设定帧率运行（可能增加发热与耗电）",
                "Hold your target frame rate instead of capping to 30 FPS when hot or below 20% "
                        + "battery (may increase heat and battery drain)"));
        powerGroup.addView(keepFrameRateToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        pauseOnLockToggle = new MiuixToggle(this, AppLocale.tr("锁屏时暂停播放", "Pause on Lock Screen"), checked -> {
            if (bindingControls) {
                return;
            }
            pauseOnLockToggle.setChecked(checked);
            persistUpdate(b -> b.pauseOnLockScreen(checked));
        });
        pauseOnLockToggle.setSummary(AppLocale.tr(
                "亮屏锁屏界面定格画面以节省电量",
                "Freezes playback while the lock screen is visible to save battery"));
        powerGroup.addView(pauseOnLockToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        pauseInBatterySaverToggle = new MiuixToggle(
                this, AppLocale.tr("省电模式自动暂停", "Pause in Battery Saver"), checked -> {
            if (bindingControls) {
                return;
            }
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
                MirageType.FOOTNOTE);
        batteryOptStatusText.setTextColor(getColor(R.color.mirage_muted));
        batteryOptButton = button(
                powerGroup,
                getString(R.string.video_wallpaper_battery_opt_btn_off),
                view -> openBatteryOptimizationSettings());

        // 4. Sound & audio visualizer
        LinearLayout soundGroup = settingsGroup(AppLocale.tr("声音", "Sound"));
        mutedToggle = new MiuixToggle(this, AppLocale.tr("静音播放", "Mute Audio"), checked -> {
            if (bindingControls) {
                return;
            }
            mutedToggle.setChecked(checked);
            volumeSelect.setVisibility(checked ? View.GONE : View.VISIBLE);
            persistUpdate(b -> b.muted(checked));
        });
        mutedToggle.setSummary(AppLocale.tr(
                "关闭后将自动避让音乐和视频应用，锁屏期间始终静音",
                "When unmuted, ducks/pauses for music & video apps and stays muted on lock screen"));
        soundGroup.addView(mutedToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        volumeSelect = WallpaperFilters.selector(this, soundGroup, AppLocale.tr("音量大小", "Volume"), VOLUME_LABELS);
        volumeSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= VOLUME_VALUES.length) {
                return;
            }
            float vol = VOLUME_VALUES[idx];
            persistUpdate(b -> b.volume(vol));
        });

        audioVisualizerToggle = new MiuixToggle(
                this, AppLocale.tr("音频律动（频谱可视化）", "Audio Visualizer (Spectrum)"), checked -> {
            if (bindingControls) {
                return;
            }
            if (checked) {
                onAudioVisualizerEnableRequested();
            } else {
                audioVisualizerToggle.setChecked(false);
                persistUpdate(b -> b.audioVisualizer(false));
            }
        });
        soundGroup.addView(audioVisualizerToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        // 5. Playlist (collapsible section)
        LinearLayout playlistGroup = settingsGroup(AppLocale.tr("播放列表", "Playlist"));
        playlistEnabledToggle = new MiuixToggle(
                this, AppLocale.tr("启用壁纸轮换", "Enable Wallpaper Playlist"), checked -> {
            if (bindingControls) {
                return;
            }
            playlistEnabledToggle.setChecked(checked);
            playlistChildrenContainer.setVisibility(checked ? View.VISIBLE : View.GONE);
            playlistFewHintContainer.setVisibility(
                    checked && latestPlaylist.getEntries().size() < 2 ? View.VISIBLE : View.GONE);
            persistPlaylistUpdate(b -> b.enabled(checked));
        });
        playlistGroup.addView(playlistEnabledToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        playlistChildrenContainer = new LinearLayout(this);
        playlistChildrenContainer.setOrientation(LinearLayout.VERTICAL);
        playlistChildrenContainer.setVisibility(View.GONE);
        playlistGroup.addView(playlistChildrenContainer, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        playlistFewHintContainer = detailCard(playlistChildrenContainer);
        playlistFewHintContainer.setVisibility(View.GONE);
        playlistFewHintText = text(playlistFewHintContainer, "", MirageType.FOOTNOTE);
        playlistFewHintText.setTextColor(getColor(R.color.mirage_muted));
        button(playlistFewHintContainer, AppLocale.tr("去已下载添加", "Add from Downloads"),
                view -> openDownloadedWallpapers());

        playlistModeSelect = WallpaperFilters.selector(
                this, playlistChildrenContainer, AppLocale.tr("轮换方式", "Rotation Order"), playlistModeLabels());
        playlistModeSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= PLAYLIST_MODES.length) {
                return;
            }
            int mode = PLAYLIST_MODES[idx];
            persistPlaylistUpdate(b -> b.mode(mode));
        });

        playlistIntervalSelect = WallpaperFilters.selector(
                this, playlistChildrenContainer, AppLocale.tr("自动切换间隔", "Switch Interval"), playlistIntervalLabels());
        playlistIntervalSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= PLAYLIST_INTERVAL_MINUTES.length) {
                return;
            }
            int minutes = PLAYLIST_INTERVAL_MINUTES[idx];
            persistPlaylistUpdate(b -> b.intervalMinutes(minutes));
        });

        playlistUnlockToggle = new MiuixToggle(
                this, AppLocale.tr("解锁屏幕时切换壁纸", "Switch on Screen Unlock"), checked -> {
            if (bindingControls) {
                return;
            }
            playlistUnlockToggle.setChecked(checked);
            persistPlaylistUpdate(b -> b.changeOnUnlock(checked));
        });
        playlistChildrenContainer.addView(
                playlistUnlockToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        managePlaylistRow = settingsRow(
                playlistChildrenContainer,
                AppLocale.tr("管理播放列表", "Manage Playlist"),
                this::openManagePlaylistDialog);
        managePlaylistRow.setRightText(AppLocale.tr("0 张", "0"));

        playlistNextRow = settingsRow(
                playlistChildrenContainer,
                AppLocale.tr("立即切换下一张", "Switch to Next Now"),
                this::switchPlaylistNextNow);
        playlistNextRow.setEnabled(false);

        // 6. Advanced settings entry
        LinearLayout advancedGroup = settingsGroup(null);
        MiuixSettingRow advancedRow = settingsRow(
                advancedGroup,
                AppLocale.tr("高级", "Advanced"),
                () -> startActivity(new Intent(this, VideoWallpaperAdvancedSettingsActivity.class)));
        advancedRow.setSummary(AppLocale.tr(
                "帧率、清晰度、无缝循环、自定义视差、系统取色、触控与重置",
                "FPS, resolution, seamless loop, custom parallax, system colors, touch & reset"));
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
                // Ignored: optional read or probe failed; fallback applies.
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
                // Ignored: best-effort cleanup.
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
        if (activeVideoEffectsDialog != null) {
            activeVideoEffectsDialog.dismiss();
            activeVideoEffectsDialog = null;
        }
        videoEffectsControls = null;
        worker.shutdown();
        super.onDestroy();
    }

    private SharedPreferences uiPrefs() {
        return getSharedPreferences(UI_PREFS_NAME, MODE_PRIVATE);
    }

    private void openDownloadedWallpapers() {
        startActivity(new Intent(this, DownloadedWallpapersActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }

    private void openFramingPreview() {
        if (latestState == null || !latestHasSource) {
            return;
        }
        VideoWallpaperState state = latestState;
        WebWallpaperTrust.confirmIfNeeded(
                this,
                state.getWallpaperType(),
                state.getWallpaperId(),
                state.getTitle(),
                () -> framingPreviewLauncher.launch(ScenePreviewActivity.createApplyIntent(
                        this,
                        state.getWallpaperType(),
                        state.getSourcePath(),
                        state.getVideoOffset(),
                        state.getVideoLength(),
                        state.getWallpaperId(),
                        state.getTitle(),
                        state.getDualFraming(),
                        state.getHomeScrollPages(),
                        state.getAnchorPage(),
                        getString(cn.mirage.scene.R.string.mirage_scene_btn_save_framing))));
    }

    private void openParallaxStrengthPresetDialog(
            String title, float currentStrength, IntConsumer onPercentSelected) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        int pct = VideoWallpaperState.parallaxStrengthToPercent(currentStrength);
        int presetIdx = indexOfInt(PARALLAX_STRENGTH_PRESET_PERCENTS, pct, -1);
        showTrackedDialog(new MiuixDialog(this)
                .title(title)
                .singleChoiceItems(parallaxStrengthPresetLabels(), presetIdx, idx -> {
                    if (idx >= 0 && idx < PARALLAX_STRENGTH_PRESET_PERCENTS.length) {
                        onPercentSelected.accept(PARALLAX_STRENGTH_PRESET_PERCENTS[idx]);
                    }
                })
                .negative(AppLocale.tr("取消", "Cancel"), null));
    }

    private void openQualityPresetDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        int currentPreset = latestState != null
                ? matchQualityPreset(latestState.getMaxFps(), latestState.getRenderScale())
                : 0;
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("画质与耗电", "Quality & Battery"))
                .singleChoiceItems(qualityPresetLabels(), currentPreset, idx -> {
                    if (idx >= 0 && idx < QUALITY_PRESET_FPS.length) {
                        int fps = QUALITY_PRESET_FPS[idx];
                        float scale = QUALITY_PRESET_SCALES[idx];
                        persistUpdate(b -> b.maxFps(fps).renderScale(scale));
                    }
                })
                .negative(AppLocale.tr("取消", "Cancel"), null));
    }

    private void openVideoEffectsDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (activeVideoEffectsDialog != null && activeVideoEffectsDialog.isShowing()) {
            return;
        }
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        MiuixSelect speedSelect = WallpaperFilters.selector(
                this, content, AppLocale.tr("播放倍速", "Playback Speed"), playbackSpeedLabels());
        speedSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= PLAYBACK_SPEED_VALUES.length) {
                return;
            }
            float speed = PLAYBACK_SPEED_VALUES[idx];
            persistUpdate(b -> b.playbackSpeed(speed));
        });

        final MiuixToggle[] flipRef = new MiuixToggle[1];
        MiuixToggle flipToggle = new MiuixToggle(
                this, AppLocale.tr("水平镜像翻转", "Mirror Horizontally"), checked -> {
            if (bindingControls) {
                return;
            }
            if (flipRef[0] != null) {
                flipRef[0].setChecked(checked);
            }
            persistUpdate(b -> b.flipHorizontal(checked));
        });
        flipRef[0] = flipToggle;
        content.addView(flipToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        MiuixSelect brightSelect = WallpaperFilters.selector(
                this, content, AppLocale.tr("亮度", "Brightness"), brightnessLabels());
        brightSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= BRIGHTNESS_VALUES.length) {
                return;
            }
            float val = BRIGHTNESS_VALUES[idx];
            persistUpdate(b -> b.brightness(val));
        });

        MiuixSelect contSelect = WallpaperFilters.selector(
                this, content, AppLocale.tr("对比度", "Contrast"), contrastLabels());
        contSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= CONTRAST_VALUES.length) {
                return;
            }
            float val = CONTRAST_VALUES[idx];
            persistUpdate(b -> b.contrast(val));
        });

        MiuixSelect satSelect = WallpaperFilters.selector(
                this, content, AppLocale.tr("饱和度", "Saturation"), saturationLabels());
        satSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= SATURATION_VALUES.length) {
                return;
            }
            float val = SATURATION_VALUES[idx];
            persistUpdate(b -> b.saturation(val));
        });

        MiuixSelect hueSelect = WallpaperFilters.selector(
                this, content, AppLocale.tr("色相偏移", "Hue Shift"), hueShiftLabels());
        hueSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= HUE_SHIFT_VALUES.length) {
                return;
            }
            float val = HUE_SHIFT_VALUES[idx];
            persistUpdate(b -> b.hueShift(val));
        });

        MiuixButton resetBtn = button(
                content,
                AppLocale.tr("恢复默认画面参数", "Reset Video Adjustments"),
                view -> persistUpdate(b -> b
                        .playbackSpeed(VideoWallpaperState.DEFAULT_PLAYBACK_SPEED)
                        .flipHorizontal(false)
                        .brightness(1.0f)
                        .contrast(1.0f)
                        .saturation(1.0f)
                        .hueShift(0.0f)));

        videoEffectsControls = new VideoEffectsDialogControls(
                speedSelect, flipToggle, brightSelect, contSelect, satSelect, hueSelect, resetBtn);
        if (latestState != null) {
            bindVideoEffectsDialogControls(latestState);
        }

        ScrollView containerScroll = new ScrollView(this);
        containerScroll.addView(content);
        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.tr("视频画面调节", "Video Visual Adjustments"))
                .content(containerScroll)
                .positive(AppLocale.tr("完成", "Done"), null);
        activeVideoEffectsDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeVideoEffectsDialog == d) {
                activeVideoEffectsDialog = null;
                videoEffectsControls = null;
            }
        });
        dialog.show();
    }

    private void bindVideoEffectsDialogControls(VideoWallpaperState state) {
        VideoEffectsDialogControls ctrls = videoEffectsControls;
        if (ctrls == null || state == null) {
            return;
        }
        boolean prevBinding = bindingControls;
        bindingControls = true;
        try {
            ctrls.playbackSpeed.setSelection(
                    indexOfClosestFloat(PLAYBACK_SPEED_VALUES, state.getPlaybackSpeed(), 2));
            ctrls.flipHorizontal.setChecked(state.isFlipHorizontal());
            ctrls.brightness.setSelection(
                    indexOfClosestFloat(BRIGHTNESS_VALUES, state.getBrightness(), 2));
            ctrls.contrast.setSelection(
                    indexOfClosestFloat(CONTRAST_VALUES, state.getContrast(), 1));
            ctrls.saturation.setSelection(
                    indexOfClosestFloat(SATURATION_VALUES, state.getSaturation(), 2));
            ctrls.hueShift.setSelection(
                    indexOfClosestFloat(HUE_SHIFT_VALUES, state.getHueShift(), 0));
            ctrls.resetButton.setEnabled(countCustomVideoAdjustments(state) > 0);
        } finally {
            bindingControls = prevBinding;
        }
    }

    private void onAudioVisualizerEnableRequested() {
        if (WallpaperAudioVisualizer.hasAudioPermission(this)) {
            uiPrefs().edit().putBoolean(KEY_ASKED_RECORD_AUDIO, false).apply();
            audioVisualizerToggle.setChecked(true);
            persistUpdate(b -> b.audioVisualizer(true));
            return;
        }
        audioVisualizerToggle.setChecked(false);
        boolean askedBefore = uiPrefs().getBoolean(KEY_ASKED_RECORD_AUDIO, false);
        boolean canShowRationale = ActivityCompat.shouldShowRequestPermissionRationale(
                this, Manifest.permission.RECORD_AUDIO);
        if (askedBefore && !canShowRationale) {
            showAudioPermissionSettingsDialog();
            return;
        }
        // Single-button pre-alert ("Continue") before Android's system RECORD_AUDIO prompt.
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("音频律动权限说明", "Audio Spectrum Access"))
                .message(AppLocale.tr(
                        "Android 将读取系统音频频谱归类在「录音」权限下，接下来系统弹窗会提示请求录音权限。Mirage 仅在本地读取正在播放的音频频谱以驱动壁纸律动，不会录音，也不会上传任何数据。",
                        "Android groups audio spectrum reading under the \"Record audio\" permission, "
                                + "so the next system dialog will ask for recording permission. "
                                + "Mirage only reads the playing audio spectrum locally for reactive visuals"
                                + "—it never records audio or uploads anything."))
                .positive(AppLocale.tr("继续", "Continue"), () -> {
                    uiPrefs().edit().putBoolean(KEY_ASKED_RECORD_AUDIO, true).apply();
                    recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
                }));
    }

    private void showAudioPermissionSettingsDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("需要音频权限", "Audio Permission Required"))
                .message(AppLocale.tr(
                        "「录音」权限已被系统拒绝。请在应用设置中允许麦克风 / 录音权限后再开启音频律动（Mirage 仅读取播放频谱，不会录音或上传）。",
                        "Audio permission was permanently denied. Allow Microphone / Record Audio in "
                                + "App Settings to enable Audio Visualizer (Mirage only reads the playing "
                                + "spectrum and never records or uploads)."))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("前往设置", "Open Settings"), this::openAppDetailsSettings));
    }

    private void openAppDetailsSettings() {
        try {
            startActivity(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (RuntimeException ignored) {
            toast(AppLocale.tr(
                    "无法打开系统应用设置，请手动在系统设置中授予权限",
                    "Unable to open App Settings; please grant the permission in system settings"));
        }
    }

    private void onAudioPermissionResult(Boolean granted) {
        if (Boolean.TRUE.equals(granted)) {
            uiPrefs().edit().putBoolean(KEY_ASKED_RECORD_AUDIO, false).apply();
            persistUpdate(b -> b.audioVisualizer(true));
        } else {
            if (audioVisualizerToggle != null) {
                audioVisualizerToggle.setChecked(false);
            }
            persistUpdate(b -> b.audioVisualizer(false));
            boolean permanentlyDenied = !ActivityCompat.shouldShowRequestPermissionRationale(
                    this, Manifest.permission.RECORD_AUDIO);
            if (permanentlyDenied) {
                showAudioPermissionSettingsDialog();
            } else {
                toast(AppLocale.tr("未授予音频权限，无法启用音频律动", "Audio permission denied; cannot enable visualizer"));
            }
        }
    }

    private void onFramingPreviewResult(androidx.activity.result.ActivityResult result) {
        if (result == null || result.getResultCode() != RESULT_OK || result.getData() == null) {
            return;
        }
        Intent data = result.getData();
        VideoWallpaperState.DualFraming dualFraming =
                ScenePreviewActivity.extractResultDualFraming(data);
        int anchorPage = data.getIntExtra(ScenePreviewActivity.EXTRA_RESULT_ANCHOR_PAGE, -1);
        int homeScrollPages = data.getIntExtra(ScenePreviewActivity.EXTRA_RESULT_HOME_SCROLL_PAGES, -1);
        persistUpdate(b -> {
            b.dualFraming(dualFraming);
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

    private boolean isIgnoringBatteryOptimizations() {
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    // Explicit user action in Live Wallpaper settings to exempt background Scene/Web engines from OEM kills.
    @SuppressLint("BatteryLife")
    private void openBatteryOptimizationSettings() {
        if (!isIgnoringBatteryOptimizations()) {
            Intent oneTapIntent = new Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.fromParts("package", getPackageName(), null));
            try {
                startActivity(oneTapIntent);
                return;
            } catch (RuntimeException ignored) {
                // Fall back to the system battery-optimization list below.
            }
        }
        Intent ignoreListIntent = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        try {
            startActivity(ignoreListIntent);
            toast(AppLocale.tr(
                    "请在列表中找到 Mirage 并设为「无限制」或关闭电池优化",
                    "Find Mirage in the list and set battery usage to \"Unrestricted\""));
            return;
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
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
        if (isIgnoringBatteryOptimizations()) {
            batteryOptStatusText.setText(R.string.video_wallpaper_battery_opt_status_on);
            batteryOptButton.setText(getString(R.string.video_wallpaper_battery_opt_btn_on));
        } else {
            batteryOptStatusText.setText(R.string.video_wallpaper_battery_opt_status_off);
            batteryOptButton.setText(AppLocale.tr("一键关闭电池优化", "Disable Battery Optimization"));
        }
    }

    private void switchPlaylistNextNow() {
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
    }

    private void refreshFromDisk() {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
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
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                VideoWallpaperSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) {
                    return;
                }
                ui.renderState(state, playlist, hasSource, active, supported, bytes);
                ui.rebuildPlaylistDialogContent();
            });
        });
    }

    private void persistUpdate(UnaryOperator<VideoWallpaperState.Builder> updater) {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperSettingsActivity> selfRef = new WeakReference<>(this);
        MainProcessIdleExit.executeTrackedQuietly(worker, () -> {
            VideoWallpaperState next = VideoWallpaperState.updateSettings(appCtx, updater);
            WallpaperPlaylist playlist = WallpaperPlaylist.load(appCtx);
            boolean hasSource = next.hasValidSource();
            boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx);
            boolean supported = VideoWallpaperLauncher.isLiveWallpaperSupported(appCtx);
            long bytes = VideoWallpaperState.stagedMediaBytes(appCtx);
            VideoWallpaperSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                VideoWallpaperSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) {
                    return;
                }
                ui.renderState(next, playlist, hasSource, active, supported, bytes);
            });
        });
    }

    private void persistPlaylistUpdate(UnaryOperator<WallpaperPlaylist.Builder> updater) {
        persistPlaylistOp(ctx -> WallpaperPlaylist.update(ctx, updater));
    }

    private void persistPlaylistOp(Function<Context, WallpaperPlaylist> op) {
        if (isDestroyed() || worker.isShutdown() || op == null) {
            return;
        }
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperSettingsActivity> selfRef = new WeakReference<>(this);
        MainProcessIdleExit.executeTrackedQuietly(worker, () -> {
            WallpaperPlaylist nextPlaylist = op.apply(appCtx);
            VideoWallpaperState state = VideoWallpaperState.load(appCtx);
            boolean hasSource = state.hasValidSource();
            boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx);
            boolean supported = VideoWallpaperLauncher.isLiveWallpaperSupported(appCtx);
            long bytes = VideoWallpaperState.stagedMediaBytes(appCtx);
            VideoWallpaperSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                VideoWallpaperSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) {
                    return;
                }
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
                .negative(AppLocale.tr("关闭", "Close"), null)
                .positive(AppLocale.tr("去已下载添加", "Add from Downloads"), this::openDownloadedWallpapers);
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
                            "播放列表为空，点击下方「去已下载添加」打开任意壁纸将其加入轮换。",
                            "Playlist is empty. Tap \"Add from Downloads\" below and open any wallpaper to add it."),
                    MirageType.FOOTNOTE);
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
            text(card, (i + 1) + ". " + typeLabel + " · " + title, MirageType.SUBHEAD);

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

    private void confirmClearPlaylist() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("清空轮换播放列表？", "Clear playlist?"))
                .message(AppLocale.tr(
                        "将从轮换播放列表中移除全部壁纸，不会删除本机已下载文件。",
                        "Removes all wallpapers from the playlist without deleting downloaded files."))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .destructive(AppLocale.tr("清空", "Clear"), () -> persistPlaylistOp(WallpaperPlaylist::clearEntries)));
    }

    private void onRemoveCurrentWallpaperClicked() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (latestActive) {
            showTrackedDialog(new MiuixDialog(this)
                    .title(AppLocale.tr("Mirage 动态壁纸运行中", "Mirage Live Wallpaper Active"))
                    .message(AppLocale.tr(
                            "当前系统正在使用 Mirage 动态壁纸，无法直接移除。请先在系统壁纸选择器中切换为其他壁纸，再回来移除。",
                            "Mirage is currently running as your system live wallpaper. "
                                    + "Switch to another wallpaper in the system wallpaper chooser first, "
                                    + "then return to remove it."))
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .positive(AppLocale.tr("打开系统壁纸选择器", "Open Wallpaper Chooser"),
                            this::openSystemWallpaperChooser));
            return;
        }
        String message = latestStorageBytes > 0L
                ? AppLocale.trf(
                        "将移除当前壁纸并释放 %s 动态壁纸缓存，不会删除「已下载」中的原始文件，其他设置也会保留。",
                        "Removes the current wallpaper and frees %s of live wallpaper cache. "
                                + "Original files in Downloads and your other settings are kept.",
                        Formatter.formatFileSize(this, latestStorageBytes))
                : AppLocale.tr(
                        "将移除当前壁纸选择，不会删除「已下载」中的原始文件，其他设置也会保留。",
                        "Removes the current wallpaper selection. "
                                + "Original files in Downloads and your other settings are kept.");
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("移除当前壁纸？", "Remove current wallpaper?"))
                .message(message)
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .destructive(AppLocale.tr("移除", "Remove"), this::performClearStaged));
    }

    private void openSystemWallpaperChooser() {
        try {
            startActivity(new Intent(Intent.ACTION_SET_WALLPAPER));
            return;
        } catch (RuntimeException ignored) {
            // Fall back to the live-wallpaper chooser intent below.
        }
        try {
            startActivity(new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER));
        } catch (RuntimeException ignored) {
            toast(AppLocale.tr(
                    "无法打开系统壁纸选择器，请在系统设置中切换壁纸",
                    "Unable to open the system wallpaper chooser; switch wallpaper in system settings"));
        }
    }

    private void performClearStaged() {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperSettingsActivity> selfRef = new WeakReference<>(this);
        MainProcessIdleExit.executeTrackedQuietly(worker, () -> {
            boolean cleared = VideoWallpaperState.clearStagedMedia(appCtx);
            VideoWallpaperState next = VideoWallpaperState.load(appCtx);
            WallpaperPlaylist playlist = WallpaperPlaylist.load(appCtx);
            boolean hasSource = next.hasValidSource();
            boolean active = VideoWallpaperLauncher.isMirageVideoWallpaperActive(appCtx);
            boolean supported = VideoWallpaperLauncher.isLiveWallpaperSupported(appCtx);
            long bytes = VideoWallpaperState.stagedMediaBytes(appCtx);
            VideoWallpaperSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                VideoWallpaperSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) {
                    return;
                }
                ui.renderState(next, playlist, hasSource, active, supported, bytes);
                ui.toast(cleared
                        ? AppLocale.tr("已移除当前壁纸", "Removed current wallpaper")
                        : AppLocale.tr("移除当前壁纸失败", "Failed to remove current wallpaper"));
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

        boolean isVideo = SceneConfig.TYPE_VIDEO.equals(state.getWallpaperType());
        String typeLabel = getString(VideoWallpaperApplier.typeNameRes(state.getWallpaperType()));
        boolean videoOnlyAllowed = !hasSource || isVideo;
        boolean sceneWebOnlyAllowed = !hasSource || !isVideo;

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
            if (isVideo && storageBytes > 0L) {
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

        refreshBatteryOptimizationStatus();

        activateButton.setText(getString(active
                ? R.string.video_wallpaper_action_reselect
                : R.string.video_wallpaper_action_enable));

        removeCurrentButton.setText(storageBytes > 0L
                ? AppLocale.trf(
                        "移除当前壁纸（释放 %s）",
                        "Remove Current Wallpaper (Free %s)",
                        Formatter.formatFileSize(this, storageBytes))
                : AppLocale.tr("移除当前壁纸", "Remove Current Wallpaper"));
        removeCurrentButton.setEnabled(storageBytes > 0L || state.hasConfiguredSource());

        // Framing row summary (fill mode + dual orientation + page)
        framingRow.setEnabled(hasSource);
        if (hasSource) {
            boolean isLandscapeUi = WindowLayout.windowWidthDp(this) > WindowLayout.windowHeightDp(this);
            VideoWallpaperState.Framing activeFraming = state.framingForOrientation(isLandscapeUi);
            String fillLabel = fillLabelFor(activeFraming.fillMode());
            String orientationSummary;
            if (state.hasDualOrientationFraming()) {
                int portFill = state.getPortraitFraming().fillMode();
                int landFill = state.getLandscapeFraming().fillMode();
                if (portFill != landFill) {
                    orientationSummary = AppLocale.trf(
                            "横屏：%s · 竖屏：%s",
                            "Land: %s · Port: %s",
                            fillLabelFor(landFill),
                            fillLabelFor(portFill));
                } else {
                    orientationSummary = AppLocale.trf(
                            "%s · 横/竖屏已分别设置",
                            "%s · Portrait & Landscape set",
                            fillLabel);
                }
            } else if (state.hasCustomAnchorViewport()) {
                orientationSummary = AppLocale.trf(
                        "%s · 已自定义画面位置",
                        "%s · Custom framing",
                        fillLabel);
            } else {
                orientationSummary = fillLabel;
            }
            if (state.isScrollParallax()) {
                int effPages = VideoWallpaperState.effectiveHomeScrollPages(state.getHomeScrollPages());
                int page = VideoWallpaperState.clampAnchorPageForCount(
                        state.getAnchorPage(), state.getHomeScrollPages()) + 1;
                if (state.getHomeScrollPages() == VideoWallpaperState.HOME_SCROLL_PAGES_AUTO) {
                    framingRow.setSummary(AppLocale.trf(
                            "%s · 第 %d/%d 页（自动）",
                            "%s · Page %d/%d (Auto)",
                            orientationSummary, page, effPages));
                } else {
                    framingRow.setSummary(AppLocale.trf(
                            "%s · 第 %d/%d 页",
                            "%s · Page %d/%d",
                            orientationSummary, page, effPages));
                }
            } else {
                framingRow.setSummary(orientationSummary);
            }
        } else {
            framingRow.setSummary(AppLocale.tr(
                    "请先选择壁纸后再调整画面位置",
                    "Select a wallpaper first to adjust framing"));
        }

        // Video visual adjustments row (collapsed + type gated)
        videoEffectsRow.setEnabled(videoOnlyAllowed);
        if (videoOnlyAllowed) {
            int customCount = countCustomVideoAdjustments(state);
            videoEffectsRow.setSummary(customCount == 0
                    ? AppLocale.tr("默认", "Default")
                    : AppLocale.trf("已自定义 %d 项", "%d customized", customCount));
        } else {
            videoEffectsRow.setSummary(notApplicableSummary(typeLabel));
        }
        bindVideoEffectsDialogControls(state);

        // Quality & battery preset row
        int qualityPreset = matchQualityPreset(state.getMaxFps(), state.getRenderScale());
        if (qualityPreset >= 0) {
            String[] labels = qualityPresetLabels();
            qualityPresetRow.setRightText(labels[qualityPreset]);
            qualityPresetRow.setSummary(qualityPresetSummary(qualityPreset));
        } else {
            qualityPresetRow.setRightText(AppLocale.tr("自定义", "Custom"));
            qualityPresetRow.setSummary(AppLocale.trf(
                    "%s · %s（可在「高级」中单独调节）",
                    "%s · %s (Adjust individually in Advanced)",
                    shortFpsLabel(state.getMaxFps()),
                    shortRenderScaleLabel(state.getRenderScale())));
        }

        // Playlist state & gating
        int playlistCount = latestPlaylist.getEntries().size();
        boolean playlistEnabled = latestPlaylist.isEnabled();
        playlistChildrenContainer.setVisibility(playlistEnabled ? View.VISIBLE : View.GONE);
        if (!playlistEnabled) {
            playlistEnabledToggle.setSummary(playlistCount == 0
                    ? AppLocale.tr("关闭 · 尚未添加壁纸", "Off · No wallpapers added")
                    : AppLocale.trf("关闭 · 已加入 %d 张壁纸", "Off · %d wallpaper(s) in list", playlistCount));
        } else if (playlistCount < 2) {
            playlistEnabledToggle.setSummary(AppLocale.trf(
                    "已开启 · 还需至少 %d 张壁纸才能自动轮换",
                    "On · Add %d more wallpaper(s) to rotate",
                    2 - playlistCount));
        } else {
            playlistEnabledToggle.setSummary(AppLocale.trf(
                    "已加入 %d 张壁纸",
                    "%d wallpapers in playlist",
                    playlistCount));
        }

        if (playlistCount < 2) {
            playlistFewHintText.setText(playlistCount == 0
                    ? AppLocale.tr(
                            "播放列表至少需要 2 张壁纸才能自动轮换，请前往「已下载」添加壁纸。",
                            "Add at least 2 wallpapers to rotate automatically. Open Downloads to add wallpapers.")
                    : AppLocale.tr(
                            "当前仅有 1 张壁纸，再添加 1 张即可开始自动轮换。",
                            "Only 1 wallpaper in playlist. Add at least 1 more to start rotating."));
        }
        playlistFewHintContainer.setVisibility(
                playlistEnabled && playlistCount < 2 ? View.VISIBLE : View.GONE);

        managePlaylistRow.setRightText(AppLocale.trf("%d 张", "%d", playlistCount));

        boolean canSwitchNext = playlistCount >= 2 && active;
        playlistNextRow.setEnabled(canSwitchNext);
        if (playlistCount < 2) {
            playlistNextRow.setSummary(AppLocale.tr(
                    "播放列表至少需要 2 张壁纸",
                    "Requires at least 2 wallpapers in playlist"));
        } else if (!active) {
            playlistNextRow.setSummary(AppLocale.tr(
                    "需先启用 Mirage 动态壁纸为系统壁纸",
                    "Enable Mirage as your system live wallpaper first"));
        } else {
            playlistNextRow.setSummary(null);
        }

        bindingControls = true;
        try {
            parallaxModeSelect.setSelection(indexOfInt(PARALLAX_MODES, state.getParallaxMode(), 0));
            bindParallaxStrengthRow(
                    scrollParallaxStrengthRow, state.isScrollParallax(), state.getScrollParallaxStrength());
            bindParallaxStrengthRow(
                    gyroParallaxStrengthRow, state.isGyroParallax(), state.getParallaxStrength());

            mutedToggle.setChecked(state.isMuted());
            volumeSelect.setSelection(indexOfClosestFloat(VOLUME_VALUES, state.getVolume(), 1));
            volumeSelect.setVisibility(state.isMuted() ? View.GONE : View.VISIBLE);

            audioVisualizerToggle.setChecked(state.isAudioVisualizer());
            audioVisualizerToggle.setEnabled(sceneWebOnlyAllowed);
            audioVisualizerToggle.setSummary(sceneWebOnlyAllowed
                    ? AppLocale.tr(
                            "仅场景与网页壁纸生效：读取正在播放的音频频谱驱动律动，不录音不上传",
                            "Scene & web only: reads playing audio spectrum for reactive visuals; "
                                    + "never records or uploads")
                    : notApplicableSummary(typeLabel));

            playlistEnabledToggle.setChecked(playlistEnabled);
            int playlistMode = latestPlaylist.getMode();
            playlistModeSelect.setSelection(indexOfInt(PLAYLIST_MODES, playlistMode, 1));
            playlistIntervalSelect.setSelection(
                    indexOfInt(PLAYLIST_INTERVAL_MINUTES, latestPlaylist.getIntervalMinutes(), 2));
            boolean isTimeOfDay = playlistMode == WallpaperPlaylist.MODE_TIME_OF_DAY;
            playlistIntervalSelect.setEnabled(!isTimeOfDay);
            playlistIntervalSelect.setSummary(isTimeOfDay
                    ? AppLocale.tr("按时段自动切换时无需设置固定间隔", "Interval is not used in Time of Day mode")
                    : null);
            playlistUnlockToggle.setChecked(latestPlaylist.isChangeOnUnlock());
            playlistUnlockToggle.setEnabled(!isTimeOfDay);
            playlistUnlockToggle.setSummary(isTimeOfDay
                    ? AppLocale.tr("按时段自动切换时不生效", "Not applicable in Time of Day mode")
                    : null);

            keepFrameRateToggle.setChecked(state.isKeepFrameRate());
            pauseOnLockToggle.setChecked(state.isPauseOnLockScreen());
            pauseInBatterySaverToggle.setChecked(state.isPauseInBatterySaver());
        } finally {
            bindingControls = false;
        }
    }

    private static void bindParallaxStrengthRow(
            MiuixSettingRow row, boolean visible, float strength) {
        row.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) {
            return;
        }
        int pct = VideoWallpaperState.parallaxStrengthToPercent(strength);
        int presetIdx = indexOfInt(PARALLAX_STRENGTH_PRESET_PERCENTS, pct, -1);
        if (presetIdx >= 0) {
            row.setRightText(parallaxStrengthPresetLabels()[presetIdx]);
            row.setSummary(null);
        } else {
            row.setRightText(AppLocale.trf("自定义 %d%%", "Custom %d%%", pct));
            row.setSummary(AppLocale.tr(
                    "自定义数值可在「高级」中调整",
                    "Fine-tune custom value in Advanced"));
        }
    }

    private static int countCustomVideoAdjustments(VideoWallpaperState state) {
        if (state == null) {
            return 0;
        }
        int count = 0;
        if (Math.abs(state.getPlaybackSpeed() - VideoWallpaperState.DEFAULT_PLAYBACK_SPEED) > 1e-3f) {
            count++;
        }
        if (state.isFlipHorizontal()) {
            count++;
        }
        if (Math.abs(state.getBrightness() - 1.0f) > 1e-3f) {
            count++;
        }
        if (Math.abs(state.getContrast() - 1.0f) > 1e-3f) {
            count++;
        }
        if (Math.abs(state.getSaturation() - 1.0f) > 1e-3f) {
            count++;
        }
        if (Math.abs(state.getHueShift()) > 1e-3f) {
            count++;
        }
        return count;
    }

    private static String fillLabelFor(int fillMode) {
        String[] labels = fillLabels();
        return labels[indexOfInt(FILL_MODES, fillMode, 0)];
    }

    private static int matchQualityPreset(int maxFps, float renderScale) {
        int fps = VideoWallpaperState.normalizeMaxFps(maxFps);
        float scale = VideoWallpaperState.normalizeRenderScale(renderScale);
        for (int i = 0; i < QUALITY_PRESET_FPS.length; i++) {
            boolean fpsMatch = fps == QUALITY_PRESET_FPS[i];
            boolean scaleMatch = QUALITY_PRESET_SCALES[i] <= 0.0f
                    ? scale <= 0.0f
                    : Math.abs(scale - QUALITY_PRESET_SCALES[i]) < 0.01f;
            if (fpsMatch && scaleMatch) {
                return i;
            }
        }
        return -1;
    }

    private static String qualityPresetSummary(int presetIdx) {
        return switch (presetIdx) {
            case 0 -> AppLocale.tr("60 FPS · 自动清晰度", "60 FPS · Auto resolution");
            case 1 -> AppLocale.tr("30 FPS · 50% 清晰度", "30 FPS · 50% resolution");
            case 2 -> AppLocale.tr("不限帧率 · 原生 100% 清晰度", "Unlimited FPS · Native 100%");
            default -> "";
        };
    }

    private static String shortFpsLabel(int maxFps) {
        int fps = VideoWallpaperState.normalizeMaxFps(maxFps);
        return fps <= 0 ? AppLocale.tr("不限帧率", "Unlimited FPS") : (fps + " FPS");
    }

    private static String shortRenderScaleLabel(float renderScale) {
        float normalized = VideoWallpaperState.normalizeRenderScale(renderScale);
        if (normalized <= 0.0f) {
            return AppLocale.tr("自动清晰度", "Auto resolution");
        }
        int pct = Math.round(normalized * 100.0f);
        return AppLocale.trf("%d%% 清晰度", "%d%% resolution", pct);
    }

    private static String notApplicableSummary(String currentTypeLabel) {
        return LiveWallpaperSettingOptions.notApplicableSummary(currentTypeLabel);
    }

    private static int indexOfInt(int[] values, int target, int fallbackIdx) {
        return LiveWallpaperSettingOptions.indexOfInt(values, target, fallbackIdx);
    }

    private static int indexOfClosestFloat(float[] values, float target, int fallbackIdx) {
        return LiveWallpaperSettingOptions.indexOfClosestFloatFrom(values, target, 0, fallbackIdx);
    }
}
