package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;

import androidx.core.content.ContextCompat;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import java.util.function.UnaryOperator;

import cn.mirage.scene.OriginOsBlurCompat;
import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.ScenePropertyStore;
import cn.mirage.scene.VideoWallpaperLauncher;
import cn.mirage.scene.VideoWallpaperState;
import rikka.shizuku.Shizuku;

/**
 * Advanced live-wallpaper tuning screen separated from {@link VideoWallpaperSettingsActivity}:
 * individual FPS/render-scale controls, seamless loop, pixel-art nearest filtering, custom 1–1000
 * parallax strengths, full system color hint options, home touch interaction, and resetting all
 * scene/web wallpaper custom properties.
 */
public final class VideoWallpaperAdvancedSettingsActivity extends SimpleScreen {
    private static final String TAG = "MirageWallpaperAdv";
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

    private final ExecutorService worker =
            MirageExecutors.singleDaemonExecutor("mirage-video-wallpaper-advanced");

    private boolean stateReceiverRegistered = false;
    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refreshFromDisk();
        }
    };

    private MiuixSelect fpsSelect;
    private MiuixSelect renderScaleSelect;
    private MiuixToggle seamlessLoopToggle;
    private MiuixToggle pixelArtToggle;
    private MiuixSettingRow scrollParallaxRow;
    private MiuixSettingRow gyroParallaxRow;
    private MiuixSelect colorHintModeSelect;
    private MiuixToggle touchInteractionToggle;
    private MiuixToggle originOsBlurToggle;
    private MiuixSettingRow magicOsBlurRow;
    private MiuixSettingRow resetPropsRow;

    private boolean bindingControls = false;
    private boolean originOsGrantBusy = false;
    private boolean awaitingShizukuPermissionResult = false;
    private boolean shizukuListenerRegistered = false;
    private final Shizuku.OnRequestPermissionResultListener shizukuPermissionListener =
            (requestCode, grantResult) -> {
                if (requestCode != OriginOsBlurGrantHelper.SHIZUKU_REQUEST_CODE) {
                    return;
                }
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) {
                        return;
                    }
                    awaitingShizukuPermissionResult = false;
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        runOriginOsOneClickGrant(false);
                    } else {
                        originOsGrantBusy = false;
                        toast(AppLocale.tr("未授予 Shizuku 权限", "Shizuku permission denied"));
                        updateOriginOsBlurRow();
                    }
                });
            };
    private VideoWallpaperState latestState;
    private int latestPropsCount = 0;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }
    @Override boolean showsPeerTransferBar() { return false; }
    @Override boolean observesPairing() { return false; }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        header(AppLocale.tr("高级设置", "Advanced Settings"));
        styleSettingsPage();

        LinearLayout perfGroup = settingsGroup(AppLocale.tr("性能与渲染", "Performance & Rendering"));
        fpsSelect = WallpaperFilters.selector(
                this,
                perfGroup,
                AppLocale.tr("帧率上限", "Frame Rate Limit"),
                LiveWallpaperSettingOptions.fpsLabels());
        fpsSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= LiveWallpaperSettingOptions.FPS_VALUES.length) {
                return;
            }
            int fps = LiveWallpaperSettingOptions.FPS_VALUES[idx];
            persistUpdate(b -> b.maxFps(fps));
        });

        renderScaleSelect = WallpaperFilters.selector(
                this,
                perfGroup,
                AppLocale.tr("渲染清晰度", "Render Resolution"),
                LiveWallpaperSettingOptions.renderScaleLabels());
        renderScaleSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= LiveWallpaperSettingOptions.RENDER_SCALES.length) {
                return;
            }
            float scale = LiveWallpaperSettingOptions.RENDER_SCALES[idx];
            persistUpdate(b -> b.renderScale(scale));
        });

        seamlessLoopToggle = new MiuixToggle(this, AppLocale.tr("无缝循环播放", "Seamless Loop"), checked -> {
            if (bindingControls) {
                return;
            }
            seamlessLoopToggle.setChecked(checked);
            persistUpdate(b -> b.seamlessLoop(checked));
        });
        perfGroup.addView(seamlessLoopToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        pixelArtToggle = new MiuixToggle(
                this, AppLocale.tr("像素风锐化（最近邻采样）", "Pixel-Art Crisp Scaling (Nearest)"), checked -> {
            if (bindingControls) {
                return;
            }
            pixelArtToggle.setChecked(checked);
            persistUpdate(b -> b.pixelArtFilter(checked));
        });
        perfGroup.addView(pixelArtToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        LinearLayout parallaxGroup = settingsGroup(AppLocale.tr("自定义视差强度", "Custom Parallax Strength"));
        scrollParallaxRow = settingsRow(
                parallaxGroup,
                AppLocale.tr("桌面划屏视差强度", "Scroll Parallax Strength"),
                () -> showCustomParallaxStrengthDialog(
                        AppLocale.tr("自定义桌面划屏视差强度", "Custom Scroll Parallax Strength"),
                        latestState != null
                                ? latestState.getScrollParallaxStrength()
                                : VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                        pct -> persistUpdate(b -> b.scrollParallaxStrength(
                                VideoWallpaperState.parallaxStrengthFromPercent(pct)))));

        gyroParallaxRow = settingsRow(
                parallaxGroup,
                AppLocale.tr("体感视差强度", "Gyro Parallax Strength"),
                () -> showCustomParallaxStrengthDialog(
                        AppLocale.tr("自定义体感视差强度", "Custom Gyro Parallax Strength"),
                        latestState != null
                                ? latestState.getParallaxStrength()
                                : VideoWallpaperState.DEFAULT_PARALLAX_STRENGTH,
                        pct -> persistUpdate(b -> b.parallaxStrength(
                                VideoWallpaperState.parallaxStrengthFromPercent(pct)))));

        LinearLayout systemGroup = settingsGroup(AppLocale.tr("系统与交互", "System & Interaction"));
        colorHintModeSelect = WallpaperFilters.selector(
                this,
                systemGroup,
                AppLocale.tr("系统取色与文字提示", "System Colors & Text Hints"),
                colorHintLabels());
        colorHintModeSelect.setSummary(AppLocale.tr(
                "控制桌面图标文字亮暗及 Material You 取色提示",
                "Controls launcher label contrast and Material You color hints"));
        colorHintModeSelect.setOnSelectionChanged(idx -> {
            if (bindingControls || idx < 0 || idx >= COLOR_HINT_MODES.length) {
                return;
            }
            int mode = COLOR_HINT_MODES[idx];
            persistUpdate(b -> b.colorHintMode(mode));
        });

        touchInteractionToggle = new MiuixToggle(
                this, AppLocale.tr("桌面触控交互", "Home Touch Interaction"), checked -> {
            if (bindingControls) {
                return;
            }
            touchInteractionToggle.setChecked(checked);
            persistUpdate(b -> b.touchInteraction(checked));
        });
        systemGroup.addView(touchInteractionToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        if (OriginOsBlurCompat.isOriginOsDevice()) {
            originOsBlurToggle = new MiuixToggle(
                    this,
                    AppLocale.tr("OriginOS 桌面质感修复", "OriginOS Desktop Blur Fix"),
                    this::onOriginOsBlurToggleChanged);
            originOsBlurToggle.setActionLink(
                    AppLocale.tr("重新设为系统壁纸 →", "Re-apply as System Wallpaper →"),
                    this::openSystemWallpaperPicker);
            systemGroup.addView(originOsBlurToggle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            try {
                Shizuku.addRequestPermissionResultListener(shizukuPermissionListener);
                shizukuListenerRegistered = true;
            } catch (RuntimeException | LinkageError e) {
                Log.w(TAG, "Failed to add Shizuku permission listener", e);
            }
        }

        if (MagicOsBlurGuide.resolveState(this) != MagicOsBlurGuide.State.UNSUPPORTED) {
            magicOsBlurRow = settingsRow(
                    systemGroup,
                    MagicOsBlurGuide.rowTitle(),
                    this::showMagicOsBlurGuide);
            magicOsBlurRow.setActionLink(
                    AppLocale.tr("前往修改 →", "Go to Settings →"),
                    () -> MagicOsBlurGuide.openSystemSettings(this));
        }

        LinearLayout propsGroup = settingsGroup(AppLocale.tr("壁纸属性", "Wallpaper Properties"));
        resetPropsRow = settingsRow(
                propsGroup,
                AppLocale.tr("重置所有壁纸属性", "Reset All Wallpaper Properties"),
                this::confirmResetSceneProperties);
        resetPropsRow.setEnabled(false);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!stateReceiverRegistered) {
            IntentFilter filter = new IntentFilter(VideoWallpaperState.ACTION_VIDEO_WALLPAPER_UPDATED);
            try {
                ContextCompat.registerReceiver(
                        this, stateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
                stateReceiverRegistered = true;
            } catch (RuntimeException error) {
                Log.w(TAG, "Failed to register wallpaper state receiver", error);
            }
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (awaitingShizukuPermissionResult) {
            awaitingShizukuPermissionResult = false;
            originOsGrantBusy = false;
        }
        refreshFromDisk();
    }

    @Override protected void onStop() {
        if (stateReceiverRegistered) {
            stateReceiverRegistered = false;
            try {
                unregisterReceiver(stateReceiver);
            } catch (IllegalArgumentException ignored) {
                // Receiver was already unregistered.
            }
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (shizukuListenerRegistered) {
            shizukuListenerRegistered = false;
            try {
                Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener);
            } catch (RuntimeException | LinkageError e) {
                Log.w(TAG, "Failed to remove Shizuku permission listener", e);
            }
        }
        worker.shutdown();
        super.onDestroy();
    }

    private void refreshFromDisk() {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperAdvancedSettingsActivity> selfRef = new WeakReference<>(this);
        MirageExecutors.executeQuietly(worker, () -> {
            VideoWallpaperState state = VideoWallpaperState.load(appCtx);
            boolean hasSource = state.hasValidSource();
            int propsCount = ScenePropertyStore.count(ScenePropertyStore.storeDirectory(appCtx));
            VideoWallpaperAdvancedSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                VideoWallpaperAdvancedSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) {
                    return;
                }
                ui.renderState(state, hasSource, propsCount);
            });
        });
    }

    private void persistUpdate(UnaryOperator<VideoWallpaperState.Builder> updater) {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperAdvancedSettingsActivity> selfRef = new WeakReference<>(this);
        MainProcessIdleExit.executeTrackedQuietly(worker, () -> {
            VideoWallpaperState next = VideoWallpaperState.updateSettings(appCtx, updater);
            boolean hasSource = next.hasValidSource();
            int propsCount = ScenePropertyStore.count(ScenePropertyStore.storeDirectory(appCtx));
            VideoWallpaperAdvancedSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                VideoWallpaperAdvancedSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) {
                    return;
                }
                ui.renderState(next, hasSource, propsCount);
            });
        });
    }

    private void renderState(VideoWallpaperState state, boolean hasSource, int propsCount) {
        latestState = state;
        latestPropsCount = propsCount;

        boolean isVideo = SceneConfig.TYPE_VIDEO.equals(state.getWallpaperType());
        String typeLabel = getString(VideoWallpaperApplier.typeNameRes(state.getWallpaperType()));
        boolean videoOnlyAllowed = !hasSource || isVideo;
        boolean sceneWebOnlyAllowed = !hasSource || !isVideo;

        bindingControls = true;
        try {
            fpsSelect.setSelection(LiveWallpaperSettingOptions.indexOfInt(
                    LiveWallpaperSettingOptions.FPS_VALUES, state.getMaxFps(), 0));
            renderScaleSelect.setSelection(
                    LiveWallpaperSettingOptions.indexOfRenderScale(state.getRenderScale()));

            seamlessLoopToggle.setChecked(state.isSeamlessLoop());
            seamlessLoopToggle.setEnabled(videoOnlyAllowed);
            seamlessLoopToggle.setSummary(videoOnlyAllowed
                    ? AppLocale.tr(
                            "仅视频壁纸生效：静音时使用硬件解码无缝循环",
                            "Video wallpapers only: hardware-decoded seamless loop when muted")
                    : LiveWallpaperSettingOptions.notApplicableSummary(typeLabel));

            pixelArtToggle.setChecked(state.isPixelArtFilter());
            pixelArtToggle.setEnabled(videoOnlyAllowed);
            pixelArtToggle.setSummary(videoOnlyAllowed
                    ? AppLocale.tr(
                            "仅视频壁纸生效：保留像素风格清晰边缘，不做模糊插值",
                            "Video wallpapers only: keeps sharp pixel edges without linear blur")
                    : LiveWallpaperSettingOptions.notApplicableSummary(typeLabel));

            int scrollPct = VideoWallpaperState.parallaxStrengthToPercent(state.getScrollParallaxStrength());
            scrollParallaxRow.setRightText(scrollPct + "%");
            scrollParallaxRow.setEnabled(state.isScrollParallax());
            scrollParallaxRow.setSummary(state.isScrollParallax()
                    ? AppLocale.tr(
                            "支持自定义输入 1–1000（100% 为标准强度）",
                            "Custom value from 1 to 1000 (100% is standard)")
                    : AppLocale.tr("当前未启用划屏视差，不生效", "Scroll parallax is currently off"));

            int gyroPct = VideoWallpaperState.parallaxStrengthToPercent(state.getParallaxStrength());
            gyroParallaxRow.setRightText(gyroPct + "%");
            gyroParallaxRow.setEnabled(state.isGyroParallax());
            gyroParallaxRow.setSummary(state.isGyroParallax()
                    ? AppLocale.tr(
                            "支持自定义输入 1–1000（100% 为标准强度）",
                            "Custom value from 1 to 1000 (100% is standard)")
                    : AppLocale.tr("当前未启用陀螺仪视差，不生效", "Gyroscope parallax is currently off"));

            colorHintModeSelect.setSelection(LiveWallpaperSettingOptions.indexOfInt(
                    COLOR_HINT_MODES, state.getColorHintMode(), 0));

            touchInteractionToggle.setChecked(state.isTouchInteraction());
            touchInteractionToggle.setEnabled(sceneWebOnlyAllowed);
            touchInteractionToggle.setSummary(sceneWebOnlyAllowed
                    ? AppLocale.tr(
                            "仅场景与网页壁纸生效：将桌面点击与滑动传递给壁纸响应",
                            "Scene & web wallpapers only: forwards home screen taps and swipes to the wallpaper")
                    : LiveWallpaperSettingOptions.notApplicableSummary(typeLabel));

            updateOriginOsBlurRow();
            updateMagicOsBlurRow();

            resetPropsRow.setEnabled(propsCount > 0);
            resetPropsRow.setRightText(propsCount > 0
                    ? AppLocale.trf("%d 项", "%d", propsCount)
                    : null);
            resetPropsRow.setSummary(propsCount > 0
                    ? AppLocale.tr(
                            "将所有场景与网页壁纸的自定义属性恢复为默认值",
                            "Reset custom properties for all scene and web wallpapers to defaults")
                    : AppLocale.tr(
                            "暂无已自定义的场景或网页壁纸属性",
                            "No customized scene or web wallpaper properties"));
        } finally {
            bindingControls = false;
        }
    }

    private void updateOriginOsBlurRow() {
        if (originOsBlurToggle == null) {
            return;
        }
        boolean granted = OriginOsBlurCompat.hasWriteSecureSettingsPermission(this);
        boolean active = granted && OriginOsBlurCompat.isFixEnabled(this);
        boolean prevBinding = bindingControls;
        bindingControls = true;
        try {
            originOsBlurToggle.setEnabled(!originOsGrantBusy);
            originOsBlurToggle.setChecked(active);
            originOsBlurToggle.setSummary(originOsGrantBusy
                    ? AppLocale.tr("正在授权并启用…", "Authorizing and enabling...")
                    : (active
                            ? AppLocale.tr(
                                    "已开启，应用或切换壁纸时自动保持桌面实时模糊与液态玻璃质感"
                                            + "（OriginOS 7 需重设一次系统壁纸才生效）",
                                    "Enabled; keeps desktop blur & glass active "
                                            + "(re-apply system wallpaper once on OriginOS 7)")
                            : (granted
                                    ? AppLocale.tr(
                                            "已关闭，打开后需重新设为系统壁纸一次才生效",
                                            "Disabled; toggle on and re-apply system wallpaper "
                                                    + "once to take effect")
                                    : AppLocale.tr(
                                            "一键修复 OriginOS 桌面 Dock 质感变白问题（支持 Shizuku 或 Root，"
                                                    + "开启后需重设一次系统壁纸）",
                                            "One-tap fix for OriginOS dock blur "
                                                    + "(Shizuku or Root; re-apply system wallpaper "
                                                    + "after enabling)"))));
        } finally {
            bindingControls = prevBinding;
        }
    }

    private void onOriginOsBlurToggleChanged(boolean checked) {
        if (bindingControls || isFinishing() || isDestroyed() || originOsGrantBusy) {
            return;
        }
        if (!checked) {
            OriginOsBlurCompat.setFixEnabled(this, false);
            OriginOsBlurCompat.revertIfPermitted(this);
            toast(AppLocale.tr(
                    "已关闭 OriginOS 桌面质感修复，重新设为系统壁纸后生效",
                    "OriginOS blur fix disabled; re-apply as system wallpaper to take effect"));
            updateOriginOsBlurRow();
            return;
        }
        if (OriginOsBlurCompat.hasWriteSecureSettingsPermission(this)) {
            OriginOsBlurCompat.setFixEnabled(this, true);
            OriginOsBlurCompat.restoreIfPermitted(this);
            toast(AppLocale.tr(
                    "已开启 OriginOS 桌面质感修复，如未生效请重新设为系统壁纸一次",
                    "OriginOS blur fix enabled; re-apply as system wallpaper once if needed"));
            updateOriginOsBlurRow();
            return;
        }
        runOriginOsOneClickGrant(true);
    }

    private void runOriginOsOneClickGrant(boolean allowShizukuRequest) {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        originOsGrantBusy = true;
        updateOriginOsBlurRow();
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperAdvancedSettingsActivity> selfRef = new WeakReference<>(this);
        MirageExecutors.executeQuietly(worker, () -> {
            OriginOsBlurGrantHelper.GrantResult result =
                    OriginOsBlurGrantHelper.grantPermissionSync(appCtx, allowShizukuRequest);
            boolean restored = false;
            if (result == OriginOsBlurGrantHelper.GrantResult.GRANTED
                    || result == OriginOsBlurGrantHelper.GrantResult.ALREADY_GRANTED) {
                OriginOsBlurCompat.setFixEnabled(appCtx, true);
                restored = OriginOsBlurCompat.restoreIfPermitted(appCtx);
            }
            final boolean finalRestored = restored;
            VideoWallpaperAdvancedSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                VideoWallpaperAdvancedSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) {
                    return;
                }
                if (result == OriginOsBlurGrantHelper.GrantResult.SHIZUKU_PERMISSION_REQUESTED) {
                    ui.awaitingShizukuPermissionResult = true;
                    return;
                }
                ui.awaitingShizukuPermissionResult = false;
                ui.originOsGrantBusy = false;
                ui.updateOriginOsBlurRow();
                switch (result) {
                    case ALREADY_GRANTED:
                    case GRANTED:
                        ui.toast(finalRestored
                                ? AppLocale.tr(
                                        "已开启修复，如未生效请点下方蓝字重设系统壁纸",
                                        "Fix enabled; tap the blue link below to re-apply "
                                                + "system wallpaper if needed")
                                : AppLocale.tr(
                                        "已开启 OriginOS 桌面质感修复，请重新设为系统壁纸以生效",
                                        "OriginOS blur fix enabled; re-apply as system wallpaper "
                                                + "to take effect"));
                        break;
                    case SHIZUKU_NOT_RUNNING:
                        ui.showOpenShizukuDialog(true);
                        break;
                    case SHIZUKU_NOT_INSTALLED:
                        ui.showOpenShizukuDialog(false);
                        break;
                    default:
                        ui.toast(AppLocale.tr("一键授权失败，请重试", "One-tap grant failed, please try again"));
                        break;
                }
            });
        });
    }

    private void showOpenShizukuDialog(boolean shizukuInstalled) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        String message = shizukuInstalled
                ? AppLocale.tr(
                        "检测到手机已安装 Shizuku 但服务尚未启动。请先打开 Shizuku 通过无线调试启动服务，"
                                + "再返回点击「一键开启」（授权后永久生效，后续关闭 Shizuku 也不受影响）。",
                        "Shizuku is installed but not running. Open Shizuku to start it via Wireless Debugging, "
                                + "then return and tap Enable (persists across reboots even after closing Shizuku).")
                : AppLocale.tr(
                        "未检测到 Root 权限。请先在手机安装并通过无线调试启动 Shizuku，"
                                + "再返回点击「一键开启」（无需电脑，授权一次即可永久生效）。",
                        "Root not detected. Install and start Shizuku via Wireless Debugging on your phone, "
                                + "then return and tap Enable (no PC needed, one-time grant persists across reboots).");
        String actionLabel = shizukuInstalled
                ? AppLocale.tr("打开 Shizuku", "Open Shizuku")
                : AppLocale.tr("获取 Shizuku", "Get Shizuku");
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("OriginOS 桌面质感修复", "OriginOS Desktop Blur Fix"))
                .message(message)
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .submit(actionLabel, () -> {
                    Intent intent = OriginOsBlurGrantHelper.createOpenShizukuIntent(this);
                    if (intent == null) {
                        return;
                    }
                    try {
                        startActivity(intent);
                    } catch (ActivityNotFoundException ignored) {
                        toast(AppLocale.tr("无法打开目标应用或链接", "Unable to open Shizuku"));
                    }
                }));
    }

    private void openSystemWallpaperPicker() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (!VideoWallpaperLauncher.isLiveWallpaperSupported(this)) {
            toast(AppLocale.tr(
                    "当前设备不支持动态壁纸设置",
                    "Live wallpapers are not supported on this device"));
            return;
        }
        VideoWallpaperLauncher.openLiveWallpaperPicker(this);
    }

    private void updateMagicOsBlurRow() {
        if (magicOsBlurRow == null) {
            return;
        }
        MagicOsBlurGuide.State state = MagicOsBlurGuide.resolveState(this);
        if (state == MagicOsBlurGuide.State.UNSUPPORTED) {
            magicOsBlurRow.setVisibility(View.GONE);
            return;
        }
        magicOsBlurRow.setVisibility(View.VISIBLE);
        magicOsBlurRow.setRightText(MagicOsBlurGuide.rowRightText(state));
        magicOsBlurRow.setSummary(MagicOsBlurGuide.rowSummary(state));
    }

    private void showMagicOsBlurGuide() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        showTrackedDialog(MagicOsBlurGuide.createGuideDialog(this));
    }

    private void showCustomParallaxStrengthDialog(
            String dialogTitle,
            float currentStrength,
            IntConsumer onConfirmed) {
        if (isDestroyed() || isFinishing()) {
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        MiuixInput field = input(
                form,
                AppLocale.tr("输入强度数值（1–1000）", "Enter strength (1–1000)"),
                InputType.TYPE_CLASS_NUMBER);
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
        final AtomicBoolean committed = new AtomicBoolean(false);
        Runnable submitAction = () -> {
            if (committed.get()) {
                return;
            }
            int parsed = LiveWallpaperSettingOptions.parseCustomParallaxStrengthPercent(field.getText());
            if (parsed < 0) {
                field.setError(AppLocale.tr("请输入 1–1000 之间的整数", "Enter an integer between 1 and 1000"));
                return;
            }
            committed.set(true);
            field.clearInputFocus();
            dialog.dismiss();
            onConfirmed.accept(parsed);
        };
        field.setAction(submitAction);
        dialog.submit(AppLocale.tr("确定", "OK"), submitAction);
        showTrackedDialog(dialog);
        field.focusInput();
    }

    private void confirmResetSceneProperties() {
        if (isFinishing() || isDestroyed() || latestPropsCount <= 0) {
            return;
        }
        showTrackedDialog(new MiuixDialog(this)
                .title(AppLocale.tr("重置所有壁纸属性？", "Reset all wallpaper properties?"))
                .message(AppLocale.trf(
                        "将恢复 %d 项场景与网页壁纸的自定义属性为默认值，不会删除已下载的壁纸文件。",
                        "Resets custom properties for %d scene/web wallpapers back to defaults. "
                                + "Downloaded files are preserved.",
                        latestPropsCount))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .destructive(AppLocale.tr("重置", "Reset"), this::performResetSceneProperties));
    }

    private void performResetSceneProperties() {
        if (isDestroyed() || worker.isShutdown()) {
            return;
        }
        final Context appCtx = getApplicationContext();
        final WeakReference<VideoWallpaperAdvancedSettingsActivity> selfRef = new WeakReference<>(this);
        MainProcessIdleExit.executeTrackedQuietly(worker, () -> {
            boolean ok = ScenePropertyStore.clearAll(appCtx);
            VideoWallpaperState state = VideoWallpaperState.load(appCtx);
            boolean hasSource = state.hasValidSource();
            int propsCount = ScenePropertyStore.count(ScenePropertyStore.storeDirectory(appCtx));
            VideoWallpaperAdvancedSettingsActivity self = selfRef.get();
            if (self == null || self.isDestroyed()) {
                return;
            }
            self.runOnUiThread(() -> {
                VideoWallpaperAdvancedSettingsActivity ui = selfRef.get();
                if (ui == null || ui.isDestroyed()) {
                    return;
                }
                ui.renderState(state, hasSource, propsCount);
                ui.toast(ok
                        ? AppLocale.tr("已重置所有壁纸属性", "All wallpaper properties reset")
                        : AppLocale.tr("部分壁纸属性重置失败", "Some wallpaper properties failed to reset"));
            });
        });
    }
}
