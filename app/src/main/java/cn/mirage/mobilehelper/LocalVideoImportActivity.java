package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LocalVideoImportActivity extends SimpleScreen {
    static final String EXTRA_PHOTO_PICKER = "fromPhotoPicker";
    private ImportModel model;
    private MiuixInput name, description;
    private MiuixSelect rating;
    private LocalVideoPreview livePreview;
    private FrameLayout previewFrame;
    private ImageView previewPoster;
    private ImageView coverThumbnail;
    private ImageButton previewToggle;
    private final Rect visiblePreview = new Rect();
    private boolean resumed, previewPaused, importing, finishAfterCancel;
    private boolean prefillName;
    private long coverTime = LocalVideoWallpaper.AUTOMATIC_COVER;
    private MiuixDialog coverDialog;
    private MiuixDialog cancelDialog;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Uri video = getIntent().getData();
        if (video == null || !ContentResolver.SCHEME_CONTENT.equals(video.getScheme())) {
            toast(AppLocale.tr("无法读取所选视频，请重新选择", "Unable to read selected video; please choose again"));
            finish();
            return;
        }
        header(AppLocale.tr("创建视频壁纸", "Create Video Wallpaper"));
        styleSettingsPage();

        var source = settingsCard();
        var sourceLabel = text(source, AppLocale.tr("所选视频", "Selected Video"), MirageType.FOOTNOTE);
        sourceLabel.setTextColor(getColor(R.color.mirage_muted));
        var file = fieldLabel(source, AppLocale.tr("正在读取文件名…", "Reading file name…"));
        file.setMaxLines(2);
        file.setEllipsize(TextUtils.TruncateAt.END);
        var duration = text(source, "", MirageType.FOOTNOTE);
        duration.setTextColor(getColor(R.color.mirage_muted));
        duration.setVisibility(View.GONE);
        previewPaused = state != null && state.getBoolean("previewPaused");
        addLivePreview(source, video);
        getOnBackPressedDispatcher().addCallback(this, backCallback);

        var form = settingsCard();
        var instruction = text(
                form,
                AppLocale.tr("填写名称即可生成壁纸。", "Enter a name to create your wallpaper."),
                MirageType.FOOTNOTE);
        instruction.setTextColor(getColor(R.color.mirage_muted));
        fieldLabel(form, AppLocale.tr("壁纸名称（必填）", "Wallpaper Name (Required)"));
        name = input(form, AppLocale.tr("壁纸名称（必填）", "Wallpaper Name (Required)"), InputType.TYPE_CLASS_TEXT);
        name.setPlaceholder(AppLocale.tr("例如：雨夜街景", "e.g. Rainy Night Street"));
        name.setMaxLength(160);
        name.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        fieldLabel(form, AppLocale.tr("简介（可选）", "Description (Optional)"));
        description = input(form, AppLocale.tr("壁纸简介（可选）", "Description (Optional)"),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        description.setPlaceholder(AppLocale.tr("简单介绍这段视频", "Briefly describe this video"));
        description.setMaxLength(2000);
        name.setAction(() -> {
            if (requiredName() != null) {
                description.focusInput();
            }
        });

        var options = settingsCard();
        var cover = addCoverRow(options);
        String[] allRatings = WallpaperFilters.ratingLabels();
        String[] labels = Arrays.copyOfRange(allRatings, 1, allRatings.length);
        rating = WallpaperFilters.selector(
                this, options, AppLocale.tr("内容分级（可选）", "Content Rating (Optional)"), labels);
        rating.setSelection(labels.length - 1);
        prefillName = state == null || state.getBoolean("prefillName");
        if (state != null) {
            name.setText(state.getString("name", ""));
            description.setText(state.getString("description", ""));
            rating.setSelection(state.getInt("rating", labels.length - 1));
            coverTime = state.getLong("coverTime", LocalVideoWallpaper.AUTOMATIC_COVER);
            finishAfterCancel = state.getBoolean("finishAfterCancel", false);
        }

        model = new ViewModelProvider(this).get(ImportModel.class);
        Context context = getApplicationContext();
        renderCover(cover, model.coverAt(coverTime));
        cover.row().setOnClickListener(view -> {
            if (coverDialog != null && coverDialog.isShowing()) {
                return;
            }
            name.clearInputFocus();
            description.clearInputFocus();
            coverDialog = VideoCoverPicker.show(this, video, coverTime, choice -> {
                coverTime = choice.time();
                VideoCoverPicker.Choice old = model.coverChoice;
                model.coverChoice = choice;
                if (old != null && old.frame() != null && old.frame() != choice.frame()
                        && !old.frame().isRecycled()) {
                    old.frame().recycle();
                }
                renderCover(cover, model.coverAt(coverTime));
            });
        });
        var status = text(body, "", MirageType.SUBHEAD);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        var importProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        var progressParams = new LinearLayout.LayoutParams(MATCH_PARENT, dp(10));
        progressParams.setMargins(dp(10), 0, dp(10), dp(6));
        importProgress.setVisibility(View.GONE);
        body.addView(importProgress, progressParams);
        var submit = button(body, AppLocale.tr("生成视频壁纸", "Create Video Wallpaper"), view -> {
            String title = requiredName();
            if (title == null) {
                return;
            }
            name.clearInputFocus();
            description.clearInputFocus();
            finishAfterCancel = false;
            model.generate(context, video, title, description.getText().trim(),
                    WallpaperFilters.RATINGS[rating.getSelection() + 1], coverTime);
        });
        stylePrimary(submit);
        var cancelImport = button(body, AppLocale.tr("取消导入", "Cancel Import"), view -> model.cancel());
        cancelImport.setVisibility(View.GONE);
        boolean fromPhotoPicker = getIntent().getBooleanExtra(EXTRA_PHOTO_PICKER, false)
                && !DocumentsContract.isDocumentUri(this, video);
        model.filename.observe(this, filename -> {
            int dot = filename.lastIndexOf('.');
            String suggestedName = (dot > 0 ? filename.substring(0, dot) : dot == 0 ? "" : filename).trim();
            boolean unnamed = suggestedName.isBlank() || (fromPhotoPicker && suggestedName.matches("[0-9]+"));
            file.setText(unnamed
                    ? fromPhotoPicker
                            ? AppLocale.tr("相册视频", "Gallery Video")
                            : AppLocale.tr("本机视频", "Local Video")
                    : filename);
            if (prefillName && !unnamed && name.getText().isEmpty() && !name.isInputFocused()) {
                name.setText(suggestedName);
            }
            prefillName = false;
        });
        model.videoPreview.observe(this, preview -> {
            if (preview.durationMs() > 0) {
                duration.setText(
                        getString(R.string.import_video_duration, VideoCoverPicker.formatTime(preview.durationMs())));
                duration.setVisibility(View.VISIBLE);
            }
            previewPoster.setImageBitmap(preview.automaticCover());
            renderCover(cover, model.coverAt(coverTime));
        });
        model.status.observe(this, result -> {
            if (result.success()) {
                toast(AppLocale.tr("视频壁纸已生成", "Video wallpaper created"));
                finish();
                return;
            }
            if (result.cancelled() && finishAfterCancel) {
                toast(AppLocale.tr("已取消导入", "Import cancelled"));
                finish();
                return;
            }
            importing = result.running();
            backCallback.setEnabled(importing);
            updateLivePreview();
            name.setEnabled(!result.running());
            description.setEnabled(!result.running());
            rating.setEnabled(!result.running());
            cover.row().setEnabled(!result.running());
            cover.row().setAlpha(result.running() ? 0.5f : 1f);
            submit.setEnabled(!result.running());
            cancelImport.setVisibility(result.running() ? View.VISIBLE : View.GONE);
            cancelImport.setEnabled(!result.cancelling());
            importProgress.setVisibility(result.running() ? View.VISIBLE : View.GONE);
            boolean determinate = result.running() && !result.cancelling() && result.total() > 0;
            importProgress.setIndeterminate(result.running() && !determinate);
            int percent = determinate
                    ? (int) Math.max(0, Math.min(100, 100.0 * result.completed() / result.total())) : 0;
            if (determinate) {
                importProgress.setProgress(percent);
            }
            status.setTextColor(getColor(result.running() || result.cancelled()
                    ? R.color.mirage_muted : R.color.mirage_error));
            status.setVisibility(result.message().isEmpty() ? View.GONE : View.VISIBLE);
            status.setText(determinate ? result.message() + " " + percent + "%" : result.message());
        });
        model.loadVideo(context, video, coverTime);
    }

    private void addLivePreview(LinearLayout source, Uri video) {
        previewFrame = new FrameLayout(this);
        previewFrame.setBackground(ripple(Color.BLACK, 0, 14, 0));
        previewFrame.setClipToOutline(true);
        var frameParams = new LinearLayout.LayoutParams(MATCH_PARENT, dp(156));
        frameParams.setMargins(0, dp(4), 0, dp(4));
        source.addView(previewFrame, frameParams);
        previewPoster = new ImageView(this);
        previewPoster.setScaleType(ImageView.ScaleType.FIT_CENTER);
        previewPoster.setContentDescription(AppLocale.tr("视频预览", "Video preview"));
        previewFrame.addView(previewPoster, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        previewToggle = new ImageButton(this);
        previewToggle.setBackground(ripple(0xb3000000, 0, 24, 0x33ffffff));
        previewToggle.setScaleType(ImageView.ScaleType.CENTER);
        previewToggle.setPadding(0, 0, 0, 0);
        var toggleParams = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM | Gravity.END);
        toggleParams.setMarginEnd(dp(8));
        toggleParams.bottomMargin = dp(8);
        previewFrame.addView(previewToggle, toggleParams);
        livePreview = new LocalVideoPreview(previewFrame, video, () -> previewToggle.setVisibility(View.GONE));
        previewToggle.setOnClickListener(view -> {
            previewPaused = !previewPaused;
            renderPreviewToggle();
            updateLivePreview();
        });
        renderPreviewToggle();
        previewFrame.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> updateLivePreview());
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> updateLivePreview());
    }

    private void renderPreviewToggle() {
        previewToggle.setImageResource(previewPaused ? R.drawable.ic_player_play : R.drawable.ic_player_pause);
        String label = previewPaused
                ? AppLocale.tr("播放预览", "Play preview")
                : AppLocale.tr("暂停预览", "Pause preview");
        previewToggle.setContentDescription(label);
        previewToggle.setTooltipText(label);
    }

    private void updateLivePreview() {
        if (livePreview == null) {
            return;
        }
        boolean visible = resumed && hasWindowFocus() && !importing && previewFrame.getLocalVisibleRect(visiblePreview)
                && visiblePreview.height() >= dp(48);
        if (!visible) {
            livePreview.hide();
        } else if (previewPaused) {
            livePreview.pause();
        } else {
            livePreview.show();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        updateLivePreview();
    }

    @Override protected void onPause() {
        resumed = false;
        updateLivePreview();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        updateLivePreview();
    }

    private final androidx.activity.OnBackPressedCallback backCallback = new androidx.activity.OnBackPressedCallback(
            false) {
        @Override public void handleOnBackPressed() { confirmCancelImport(); }
    };

    private void confirmCancelImport() {
        if (cancelDialog != null && cancelDialog.isShowing()) {
            return;
        }
        MiuixDialog dialog = new MiuixDialog(this).title(AppLocale.tr("正在导入视频", "Importing Video"))
                .message(AppLocale.tr("导入尚未完成，确定要取消并返回吗？", "Import is still in progress. Cancel and go back?"))
                .negative(AppLocale.tr("继续导入", "Continue Importing"), null)
                .positive(AppLocale.tr("取消导入", "Cancel Import"), () -> {
                    finishAfterCancel = true;
                    model.cancel();
                });
        cancelDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (cancelDialog == dialog) {
                cancelDialog = null;
            }
        });
        dialog.show();
    }

    @Override protected void onDestroy() {
        if (coverDialog != null) {
            coverDialog.dismiss();
            coverDialog = null;
        }
        if (cancelDialog != null) {
            cancelDialog.dismiss();
            cancelDialog = null;
        }
        if (coverThumbnail != null) {
            coverThumbnail.setImageDrawable(null);
            coverThumbnail = null;
        }
        if (previewPoster != null) {
            previewPoster.setImageDrawable(null);
            previewPoster = null;
        }
        if (livePreview != null) {
            livePreview.close();
            livePreview = null;
        }
        super.onDestroy();
    }

    private String requiredName() {
        String title = name.getText().trim();
        if (!title.isBlank()) {
            return title;
        }
        name.setError(AppLocale.tr("请输入壁纸名称", "Enter a wallpaper name"));
        name.focusInput();
        return null;
    }

    private TextView fieldLabel(LinearLayout parent, String label) {
        var view = text(parent, label, MirageType.BODY);
        view.setTypeface(null, Typeface.BOLD);
        return view;
    }

    private record CoverRow(LinearLayout row, ImageView thumbnail, TextView value, TextView action) {}

    private CoverRow addCoverRow(LinearLayout parent) {
        var row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(60));
        row.setPadding(dp(10), dp(6), dp(10), dp(6));
        int pressed = androidx.core.graphics.ColorUtils.setAlphaComponent(getColor(R.color.mirage_accent), 0x12);
        row.setBackground(ripple(getColor(R.color.mirage_panel), 0, 14, pressed));
        parent.addView(row, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        var thumbnail = new ImageView(this);
        coverThumbnail = thumbnail;
        thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
        thumbnail.setBackground(ripple(getColor(R.color.mirage_placeholder), 0, 8, 0));
        thumbnail.setClipToOutline(true);
        var thumbnailParams = new LinearLayout.LayoutParams(dp(72), dp(48));
        thumbnailParams.setMarginEnd(dp(10));
        row.addView(thumbnail, thumbnailParams);
        var details = new LinearLayout(this);
        details.setOrientation(LinearLayout.VERTICAL);
        row.addView(details, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        var label = fieldLabel(details, AppLocale.tr("封面（可选）", "Cover (Optional)"));
        label.setPadding(0, 0, 0, 0);
        var value = text(details, "", MirageType.FOOTNOTE);
        value.setPadding(0, dp(2), 0, 0);
        value.setTextColor(getColor(R.color.mirage_muted));
        var action = text(row, "", MirageType.SUBHEAD);
        action.setLayoutParams(new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        action.setTextColor(getColor(R.color.mirage_accent));
        return new CoverRow(row, thumbnail, value, action);
    }

    private void renderCover(CoverRow cover, Bitmap thumbnail) {
        boolean automatic = coverTime == LocalVideoWallpaper.AUTOMATIC_COVER;
        String value = automatic
                ? AppLocale.tr("默认使用第一帧", "First frame (default)")
                : VideoCoverPicker.formatTime(coverTime);
        cover.value().setText(value);
        cover.action().setText(automatic ? AppLocale.tr("选帧", "Pick Frame") : AppLocale.tr("更换", "Change"));
        cover.row().setContentDescription(AppLocale.tr("选择视频封面 · ", "Choose video cover · ") + value);
        cover.thumbnail().setImageBitmap(thumbnail);
        cover.thumbnail().setVisibility(thumbnail == null ? View.GONE : View.VISIBLE);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (name == null) {
            return;
        }
        state.putString("name", name.getText());
        state.putString("description", description.getText());
        state.putInt("rating", rating.getSelection());
        state.putBoolean("prefillName", prefillName);
        state.putBoolean("previewPaused", previewPaused);
        state.putLong("coverTime", coverTime);
        state.putBoolean("finishAfterCancel", finishAfterCancel);
    }

    private record ImportStatus(boolean running, boolean cancelling, boolean success, boolean cancelled,
                                String message, long completed, long total) {}
    private record VideoPreview(long durationMs, Bitmap automaticCover, VideoCoverPicker.Choice restoredCover) {}

    public static final class ImportModel extends ViewModel {
        private final ExecutorService worker =
                MirageExecutors.singleDaemonExecutor("mirage-video-import");
        private final ExecutorService inspector =
                MirageExecutors.singleDaemonExecutor("mirage-video-inspect");
        private final Handler main = new Handler(Looper.getMainLooper());
        private final MutableLiveData<String> filename = new MutableLiveData<>();
        private final MutableLiveData<VideoPreview> videoPreview = new MutableLiveData<>();
        private final MutableLiveData<ImportStatus> status =
                new MutableLiveData<>(new ImportStatus(false, false, false, false, "", 0, 0));
        private VideoCoverPicker.Choice coverChoice;
        private boolean loadingVideo;
        private volatile AtomicBoolean currentCancel;

        void loadVideo(Context context, Uri video, long coverTime) {
            if (loadingVideo) {
                return;
            }
            loadingVideo = true;
            inspector.execute(() -> {
                filename.postValue(LocalVideoWallpaper.displayName(context.getContentResolver(), video));
                try (var metadata = new MediaMetadataRetriever()) {
                    metadata.setDataSource(context, video);
                    long duration = LocalVideoWallpaper.durationMs(metadata);
                    Bitmap automaticCover = readThumbnail(metadata, LocalVideoWallpaper.AUTOMATIC_COVER);
                    VideoCoverPicker.Choice restored = coverTime == LocalVideoWallpaper.AUTOMATIC_COVER ? null
                            : new VideoCoverPicker.Choice(coverTime, readThumbnail(metadata, coverTime));
                    videoPreview.postValue(new VideoPreview(duration, automaticCover, restored));
                } catch (IOException | RuntimeException error) {
                    Log.d("MirageVideoImport", "Video preview unavailable", error);
                }
            });
        }

        private Bitmap coverAt(long time) {
            var preview = videoPreview.getValue();
            if (time == LocalVideoWallpaper.AUTOMATIC_COVER) {
                return preview == null ? null : preview.automaticCover();
            }
            if (coverChoice != null && coverChoice.time() == time) {
                return coverChoice.frame();
            }
            var restored = preview == null ? null : preview.restoredCover();
            return restored != null && restored.time() == time ? restored.frame() : null;
        }

        private static Bitmap readThumbnail(MediaMetadataRetriever metadata, long time) {
            try { return LocalVideoWallpaper.frameAt(metadata, time, 288); }
            catch (RuntimeException ignored) { return null; }
        }

        void cancel() {
            AtomicBoolean cancel = currentCancel;
            ImportStatus current = status.getValue();
            if (cancel == null || current == null || !current.running() || current.cancelling()) {
                return;
            }
            cancel.set(true);
            status.setValue(new ImportStatus(true, true, false, false,
                    AppLocale.tr("正在取消导入…", "Cancelling import…"),
                    current.completed(), current.total()));
        }

        void generate(Context context, Uri video, String title, String description, String rating, long coverTime) {
            if (status.getValue().running()) {
                return;
            }
            AtomicBoolean cancel = new AtomicBoolean();
            currentCancel = cancel;
            status.setValue(new ImportStatus(true, false, false, false,
                    AppLocale.tr("正在准备导入…", "Preparing import…"), 0, 0));
            long[] lastPost = {0};
            String[] lastPhase = {""};
            try {
                MainProcessIdleExit.executeTracked(worker, () -> {
                    try {
                        LocalVideoWallpaper.importVideo(context, video, title, description, rating, coverTime,
                                cancel::get,
                                (phase, completed, total) -> {
                                    if (cancel.get()) {
                                        return;
                                    }
                                    long now = SystemClock.elapsedRealtime();
                                    if (!phase.equals(lastPhase[0]) || now - lastPost[0] >= 100
                                            || (total > 0 && completed >= total)) {
                                        lastPhase[0] = phase;
                                        lastPost[0] = now;
                                        main.post(() -> {
                                            if (!cancel.get() && currentCancel == cancel) {
                                                status.setValue(new ImportStatus(true, false, false, false,
                                                        phase, completed, total));
                                            }
                                        });
                                    }
                                });
                        main.post(() -> {
                            if (currentCancel == cancel) {
                                currentCancel = null;
                            }
                            status.setValue(new ImportStatus(false, false, true, false, "", 0, 0));
                        });
                    } catch (LocalVideoWallpaper.ImportCancelled cancelled) {
                        main.post(() -> {
                            if (currentCancel == cancel) {
                                currentCancel = null;
                            }
                            status.setValue(new ImportStatus(false, false, false, true,
                                    AppLocale.tr("已取消导入", "Import cancelled"), 0, 0));
                        });
                    } catch (Exception error) {
                        Log.w("MirageVideoImport", "Could not import the video wallpaper", error);
                        String message = error instanceof LocalVideoWallpaper.ImportError
                                ? error.getMessage()
                                : AppLocale.tr(
                                        "导入失败，请检查视频文件和剩余存储空间",
                                        "Import failed; check the video file and available storage");
                        main.post(() -> {
                            if (currentCancel == cancel) {
                                currentCancel = null;
                            }
                            status.setValue(new ImportStatus(false, false, false, false, message, 0, 0));
                        });
                    }
                });
            } catch (RejectedExecutionException rejected) {
                if (currentCancel == cancel) {
                    currentCancel = null;
                }
                status.setValue(new ImportStatus(false, false, false, false, "", 0, 0));
            }
        }

        @Override protected void onCleared() {
            AtomicBoolean cancel = currentCancel;
            if (cancel != null) {
                cancel.set(true);
            }
            main.removeCallbacksAndMessages(null);
            VideoPreview vp = videoPreview.getValue();
            if (vp != null) {
                if (vp.automaticCover() != null && !vp.automaticCover().isRecycled()) {
                    vp.automaticCover().recycle();
                }
                if (vp.restoredCover() != null && vp.restoredCover().frame() != null
                        && !vp.restoredCover().frame().isRecycled()) {
                    vp.restoredCover().frame().recycle();
                }
            }
            if (coverChoice != null && coverChoice.frame() != null && !coverChoice.frame().isRecycled()) {
                coverChoice.frame().recycle();
            }
            coverChoice = null;
            inspector.shutdownNow();
            MainProcessIdleExit.shutdownNowTracked(worker);
        }
    }
}
