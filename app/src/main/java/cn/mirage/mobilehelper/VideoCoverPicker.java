package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

final class VideoCoverPicker {
    record Choice(long time, Bitmap frame) {}

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService decoder =
            MirageExecutors.singleDaemonExecutor("mirage-cover-decoder");
    private final Runnable decode = this::requestFrame;
    private final MiuixDialog dialog;
    private final ImageView preview;
    private final SeekBar timeline;
    private final TextView time, status;
    private MediaMetadataRetriever metadata;
    private Bitmap displayedFrame;
    private boolean confirmedFrameDelivered;
    private long duration;
    private int selected, displayed = -1;
    private boolean decoding, closed, tracking, wantExact = true, displayedExact;

    static MiuixDialog show(SimpleScreen screen, Uri video, long coverTime, Consumer<Choice> confirmed) {
        if (screen.isFinishing() || screen.isDestroyed()) {
            return null;
        }
        VideoCoverPicker picker = new VideoCoverPicker(screen, video, coverTime, confirmed);
        return picker.dialog.isShowing() ? picker.dialog : null;
    }

    private VideoCoverPicker(SimpleScreen screen, Uri video, long coverTime, Consumer<Choice> confirmed) {
        var content = new LinearLayout(screen);
        content.setOrientation(LinearLayout.VERTICAL);
        preview = new ImageView(screen);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setContentDescription(AppLocale.tr("封面预览", "Cover preview"));
        preview.setBackgroundColor(screen.getColor(R.color.mirage_placeholder));
        content.addView(preview, new LinearLayout.LayoutParams(MATCH_PARENT, screen.dp(200)));
        time = screen.text(content, "", MirageType.SUBHEAD);
        time.setGravity(Gravity.CENTER);
        time.setVisibility(View.GONE);
        timeline = new SeekBar(screen);
        timeline.setContentDescription(AppLocale.tr("封面时间", "Cover timestamp"));
        var blue = ColorStateList.valueOf(screen.getColor(R.color.mirage_accent));
        timeline.setProgressTintList(blue);
        timeline.setThumbTintList(blue);
        timeline.setProgressBackgroundTintList(ColorStateList.valueOf(screen.getColor(R.color.mirage_muted)));
        timeline.setVisibility(View.GONE);
        content.addView(timeline, new LinearLayout.LayoutParams(MATCH_PARENT, screen.dp(44)));
        status = screen.text(content, AppLocale.tr("正在读取视频…", "Reading video…"), MirageType.SUBHEAD);
        var scroll = new ScrollView(screen);
        scroll.addView(content);

        dialog = new MiuixDialog(screen).title(AppLocale.tr("选择视频封面", "Choose Video Cover")).content(scroll)
                .neutral(AppLocale.tr("用第一帧", "Use First Frame"),
                        () -> confirmed.accept(new Choice(LocalVideoWallpaper.AUTOMATIC_COVER, null)))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("使用此帧", "Use This Frame"), () -> {
                    confirmedFrameDelivered = true;
                    confirmed.accept(new Choice(displayed, displayedFrame));
                });
        dialog.setPositiveEnabled(false);
        dialog.setOnDismissListener(ignored -> close());
        dialog.show();
        if (!dialog.isShowing()) {
            close();
            return;
        }

        Context context = screen.getApplicationContext();
        WeakReference<VideoCoverPicker> pickerRef = new WeakReference<>(this);
        decoder.execute(() -> openStatic(pickerRef, main, context, video, coverTime));
    }

    static String formatTime(long milliseconds) {
        return String.format(
                Locale.ROOT, "%s.%03d", DateUtils.formatElapsedTime(milliseconds / 1_000), milliseconds % 1_000);
    }

    private static void openStatic(
            WeakReference<VideoCoverPicker> pickerRef, Handler main, Context context, Uri video, long coverTime) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, video);
            long milliseconds = LocalVideoWallpaper.durationMs(retriever);
            if (milliseconds < 1) {
                throw new IOException(AppLocale.tr("视频时长无效", "Invalid video duration"));
            }
            VideoCoverPicker picker = pickerRef.get();
            if (picker == null || picker.closed) {
                safeCloseRetriever(retriever);
                return;
            }
            main.post(() -> {
                VideoCoverPicker p = pickerRef.get();
                if (p == null || p.closed) {
                    safeCloseRetriever(retriever);
                    return;
                }
                p.metadata = retriever;
                p.showTimeline(milliseconds, coverTime);
            });
        } catch (Exception error) {
            safeCloseRetriever(retriever);
            Log.w("MirageVideoCover", "Could not open video for cover selection", error);
            main.post(() -> {
                VideoCoverPicker p = pickerRef.get();
                if (p != null && !p.closed) {
                    p.status.setText(AppLocale.tr(
                            "无法预览此视频，可以使用默认封面",
                            "Cannot preview this video; you can use the default cover"));
                }
            });
        }
    }

    private static void safeCloseRetriever(MediaMetadataRetriever r) {
        if (r == null) {
            return;
        }
        try { r.close(); }
        catch (IOException | RuntimeException error) {
            Log.w("MirageVideoCover", "Could not close the video preview", error);
        }
    }

    private void showTimeline(long milliseconds, long coverTime) {
        if (closed) {
            return;
        }
        duration = milliseconds;
        timeline.setMax((int) Math.min(Integer.MAX_VALUE, duration - 1));
        timeline.setProgress((int) Math.max(0, Math.min(coverTime, timeline.getMax())));
        timeline.setVisibility(View.VISIBLE);
        time.setVisibility(View.VISIBLE);
        timeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                selectTime(progress, !tracking);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { tracking = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                tracking = false;
                selectTime(bar.getProgress(), true);
                main.removeCallbacks(decode);
                requestFrame();
            }
        });
        selectTime(timeline.getProgress(), true);
    }

    private void selectTime(int milliseconds, boolean exact) {
        selected = milliseconds;
        wantExact = exact;
        time.setText(
                time.getContext().getString(R.string.video_playback_time, formatTime(selected), formatTime(duration)));
        if (displayed == selected && displayedFrame != null && (!wantExact || displayedExact)) {
            status.setVisibility(View.GONE);
            dialog.setPositiveEnabled(true);
        } else {
            dialog.setPositiveEnabled(false);
        }
        main.removeCallbacks(decode);
        main.postDelayed(decode, 80);
    }

    private void requestFrame() {
        if (closed || decoding || metadata == null || (displayed == selected && (!wantExact || displayedExact))) {
            return;
        }
        decoding = true;
        int target = selected;
        boolean exact = wantExact;
        MediaMetadataRetriever retriever = metadata;
        WeakReference<VideoCoverPicker> pickerRef = new WeakReference<>(this);
        Handler mainHandler = main;
        decoder.execute(() -> {
            Bitmap frame;
            try { frame = LocalVideoWallpaper.frameAt(retriever, target, 600, exact); }
            catch (RuntimeException ignored) { frame = null; }
            Bitmap result = frame;
            mainHandler.post(() -> {
                VideoCoverPicker p = pickerRef.get();
                if (p != null) {
                    p.renderFrame(target, exact, result);
                } else if (result != null && !result.isRecycled()) {
                    result.recycle();
                }
            });
        });
    }

    private void renderFrame(int target, boolean exact, Bitmap frame) {
        decoding = false;
        if (closed || selected != target || (wantExact && !exact)) {
            if (frame != null) {
                frame.recycle();
            }
            if (!closed) {
                requestFrame();
            }
            return;
        }
        if (frame == null) {
            status.setText(AppLocale.tr("这一帧无法预览，请移动进度条", "Cannot preview this frame; drag the slider"));
            status.setVisibility(View.VISIBLE);
            dialog.setPositiveEnabled(false);
            return;
        }
        Bitmap previous = displayedFrame;
        displayed = target;
        displayedExact = exact;
        displayedFrame = frame;
        preview.setImageBitmap(frame);
        if (previous != null && previous != frame && !previous.isRecycled()) {
            previous.recycle();
        }
        status.setVisibility(View.GONE);
        dialog.setPositiveEnabled(true);
    }

    private void close() {
        if (closed) {
            return;
        }
        closed = true;
        main.removeCallbacks(decode);
        preview.setImageDrawable(null);
        if (!confirmedFrameDelivered && displayedFrame != null && !displayedFrame.isRecycled()) {
            displayedFrame.recycle();
        }
        displayedFrame = null;
        final MediaMetadataRetriever retriever = metadata;
        metadata = null;
        decoder.execute(() -> safeCloseRetriever(retriever));
        decoder.shutdown();
    }
}
