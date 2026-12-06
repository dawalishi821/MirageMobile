package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import cn.mirage.scene.WallpaperBakeState;
import java.util.concurrent.ConcurrentHashMap;

@android.annotation.SuppressLint("ViewConstructor")
final class WorkshopTaskProgress extends FrameLayout {
    private static final ConcurrentHashMap<String, Long> RUNNING_SINCE = new ConcurrentHashMap<>();
    private final SimpleScreen screen;
    private final int accent;
    private final TextView heading, percent, summary;
    private final Ring ring;
    private final TextView actionChip;
    private WorkshopTasks.Job job;
    private WallpaperBakeState bakeState;

    static void trackRunning(String key, boolean running) {
        if (key == null || key.isEmpty()) {
            return;
        }
        if (running) {
            RUNNING_SINCE.putIfAbsent(key, SystemClock.elapsedRealtime());
        } else {
            RUNNING_SINCE.remove(key);
        }
    }

    static long runningDurationMs(String key) {
        if (key == null || key.isEmpty()) {
            return 0L;
        }
        Long since = RUNNING_SINCE.get(key);
        return since == null ? 0L : Math.max(0L, SystemClock.elapsedRealtime() - since);
    }

    WorkshopTaskProgress(SimpleScreen screen) {
        super(screen);
        this.screen = screen;
        accent = screen.getColor(R.color.mirage_brand);
        setBackgroundColor(0xd0222428);
        setForeground(screen.ripple(Color.TRANSPARENT, 0, MirageSpace.RADIUS_TILE, 0x33ffffff));
        ring = new Ring();
        addView(ring, new LayoutParams(MATCH_PARENT, MATCH_PARENT));
        LinearLayout center = new LinearLayout(screen);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(screen.dp(MirageSpace.L), 0, screen.dp(MirageSpace.L), 0);
        addView(center, new LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER));
        heading = label(AppLocale.tr("下载", "Download"), MirageType.BODY);
        percent = label("", MirageType.LARGE_TITLE);
        percent.setTypeface(null, android.graphics.Typeface.BOLD);
        summary = label("", MirageType.FOOTNOTE);
        center.addView(heading, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        center.addView(percent, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        center.addView(summary, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        actionChip = label(AppLocale.tr("查看任务", "View Task"), MirageType.CAPTION);
        actionChip.setTypeface(null, android.graphics.Typeface.BOLD);
        actionChip.setBackground(screen.ripple(accent, 0, 14, 0x33ffffff));
        actionChip.setPadding(screen.dp(10), screen.dp(4), screen.dp(10), screen.dp(4));
        actionChip.setMinHeight(screen.dp(28));
        var chipParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        chipParams.topMargin = screen.dp(6);
        center.addView(actionChip, chipParams);
        OnClickListener openTask = view -> openTask();
        setOnClickListener(openTask);
        actionChip.setOnClickListener(openTask);
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    private void openTask() {
        if (job != null) {
            screen.openWorkshopTask(job);
        } else if (bakeState != null) {
            screen.openBakeTask();
        }
    }

    private TextView label(String value, float textSize) {
        TextView label = new TextView(screen);
        label.setText(value); label.setTextSize(textSize); label.setTextColor(Color.WHITE); label.setGravity(
                Gravity.CENTER);
        label.setSingleLine(true); label.setEllipsize(TextUtils.TruncateAt.END);
        return label;
    }

    static boolean shows(WorkshopTasks.Job job) {
        return job != null
                && (job.queued() || job.blocksQueue())
                && ((!job.localConversion && !job.bakeTask) || !job.isCancellingTransition());
    }

    static boolean showsBake(WallpaperBakeState state) {
        return state != null && !state.isMpkgBake() && state.isRunning()
                && !state.getSourceId().isEmpty();
    }

    static int progressPercent(long completed, long total) {
        return total > 0 ? (int) Math.max(0, Math.min(100, (completed * 100.0) / total)) : 0;
    }

    static String bakeStageLabel(WallpaperBakeState state) {
        return state == null ? AppLocale.tr("视频烘焙", "Video Bake") : bakeStageLabel(state.getState());
    }

    static String bakeStageLabel(String state) {
        if (state == null) {
            return AppLocale.tr("视频烘焙", "Video Bake");
        }
        return switch (state) {
            case WallpaperBakeState.STATE_PREPARING -> AppLocale.tr("准备烘焙", "Preparing Bake");
            case WallpaperBakeState.STATE_WARMUP -> AppLocale.tr("预热画面", "Warming Up");
            case WallpaperBakeState.STATE_FINALIZING -> AppLocale.tr("封装视频", "Muxing Video");
            default -> AppLocale.tr("视频烘焙", "Video Bake");
        };
    }

    static String bakeDetailLabel(WallpaperBakeState state) {
        if (state == null) {
            return "";
        }
        if (state.getTotal() > 0 && (WallpaperBakeState.STATE_WARMUP.equals(state.getState())
                || WallpaperBakeState.STATE_BAKING.equals(state.getState()))) {
            return AppLocale.trf("%d / %d 帧", "%d / %d frames", state.getProgress(), state.getTotal());
        }
        return state.getMessage();
    }

    void render(WorkshopTasks.Job next) {
        boolean active = WorkshopService.running(next);
        trackRunning(next.progressKey(), active);
        boolean modePaused = !active && (next.queued() || next.paused() || next.running())
                && !next.matchesMode(screen.directMode());
        boolean queued = next.queued() && !modePaused;
        String actionLabel = next.bakeTask
                ? AppLocale.tr("查看烘焙任务", "View bake task")
                : next.localConversion
                ? AppLocale.tr("查看转换任务", "View conversion task")
                : AppLocale.tr("查看下载任务", "View download task");
        if (bakeState != null || job == null || job.queue() != next.queue()) {
            actionChip.setContentDescription(actionLabel);
            actionChip.setTooltipText(actionLabel);
        }
        bakeState = null;
        job = next;
        int value = progressPercent(next.completed, next.total);
        if (next.bakeTask) {
            String stage = switch (next.state) {
                case "QUEUED" -> AppLocale.tr("排队等待烘焙", "Queued for bake");
                case "PAUSED" -> AppLocale.tr("烘焙已暂停", "Bake paused");
                case "FAILED" -> AppLocale.tr("烘焙失败", "Bake failed");
                default -> active ? bakeStageLabel(next.bakeStage) : AppLocale.tr("烘焙已中断", "Bake interrupted");
            };
            String detail;
            if (queued) {
                detail = "";
            } else if (next.total > 0 && (WallpaperBakeState.STATE_WARMUP.equals(next.bakeStage)
                    || WallpaperBakeState.STATE_BAKING.equals(next.bakeStage))) {
                detail = AppLocale.trf("%d / %d 帧", "%d / %d frames", next.completed, next.total);
            } else {
                detail = next.message;
            }
            SimpleScreen.setTextIfChanged(heading, stage);
            SimpleScreen.setTextIfChanged(percent, next.total > 0 ? value + "%" : "");
            percent.setVisibility(next.total > 0 ? VISIBLE : GONE);
            summary.setVisibility(detail.isEmpty() ? GONE : VISIBLE);
            SimpleScreen.setTextIfChanged(summary, detail);
            ring.setProgress(value / 100f, active && next.total == 0);
            setContentDescription(next.title + " · " + stage + (next.total > 0 ? " · " + value + "%" : "")
                    + (detail.isEmpty() ? "" : " · " + detail) + " · " + actionLabel);
            return;
        }
        String channel = next.localConversion
                ? AppLocale.tr("MPKG 转换", "MPKG Conversion")
                : next.directDownload
                ? AppLocale.tr("免登录下载", "Sign-in-free Download")
                : AppLocale.tr("Steam 下载", "Steam Download");
        String pausedStage = next.localConversion
                ? AppLocale.tr("MPKG 转换已暂停", "MPKG Conversion paused")
                : next.directDownload
                ? AppLocale.tr("免登录下载已暂停", "Sign-in-free Download paused")
                : AppLocale.tr("Steam 下载已暂停", "Steam Download paused");
        String failedStage = next.localConversion
                ? AppLocale.tr("MPKG 转换失败", "MPKG Conversion failed")
                : next.directDownload
                ? AppLocale.tr("免登录下载失败", "Sign-in-free Download failed")
                : AppLocale.tr("Steam 下载失败", "Steam Download failed");
        String interruptedStage = next.localConversion
                ? AppLocale.tr("MPKG 转换已中断", "MPKG Conversion interrupted")
                : next.directDownload
                ? AppLocale.tr("免登录下载已中断", "Sign-in-free Download interrupted")
                : AppLocale.tr("Steam 下载已中断", "Steam Download interrupted");
        String stage = modePaused ? pausedStage : switch (next.state) {
            case "QUEUED" -> next.localConversion
                    ? AppLocale.tr("排队等待转换", "Queued for conversion")
                    : AppLocale.tr("排队等待下载", "Queued for download");
            case "PAUSED" -> pausedStage;
            case "FAILED" -> failedStage;
            default -> next.isSwitchingTransition() && active
                    ? next.message : active ? channel : interruptedStage;
        };
        SimpleScreen.setTextIfChanged(heading, stage);
        SimpleScreen.setTextIfChanged(percent, next.total > 0 ? value + "%" : "");
        percent.setVisibility(next.total > 0 ? VISIBLE : GONE);
        String detail = next.localConversion ? (queued ? "" : next.message)
                : (queued && next.completed == 0 ? "" : Formatter.formatFileSize(screen, next.completed));
        summary.setVisibility(detail.isEmpty() ? GONE : VISIBLE);
        SimpleScreen.setTextIfChanged(summary, detail);
        ring.setProgress(value / 100f, next.localConversion && active && next.total == 0);
        setContentDescription(next.title + " · " + stage + (next.total > 0 ? " · " + value + "%" : "")
                + (detail.isEmpty() ? "" : " · " + detail) + " · " + actionLabel);
    }

    void renderBake(WallpaperBakeState next) {
        if (next == null) {
            return;
        }
        trackRunning("bake:" + next.getJobId(), showsBake(next));
        String actionLabel = AppLocale.tr("查看烘焙任务", "View bake task");
        if (bakeState == null) {
            actionChip.setContentDescription(actionLabel);
            actionChip.setTooltipText(actionLabel);
        }
        job = null;
        bakeState = next;
        String stage = bakeStageLabel(next);
        boolean determinate = next.getTotal() > 0;
        int value = progressPercent(next.getProgress(), next.getTotal());
        String detail = bakeDetailLabel(next);
        SimpleScreen.setTextIfChanged(heading, stage);
        SimpleScreen.setTextIfChanged(percent, determinate ? value + "%" : "");
        percent.setVisibility(determinate ? VISIBLE : GONE);
        summary.setVisibility(detail.isEmpty() ? GONE : VISIBLE);
        SimpleScreen.setTextIfChanged(summary, detail);
        ring.setProgress(determinate ? value / 100f : 0f, !determinate);
        setContentDescription(next.getTitle() + " · " + stage + (determinate ? " · " + value + "%" : "")
                + (detail.isEmpty() ? "" : " · " + detail) + " · " + actionLabel);
    }

    void stopAnimation() {
        job = null;
        bakeState = null;
        ring.setProgress(0f, false);
    }

    private final class Ring extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private float fraction;
        private boolean indeterminate;

        Ring() {
            super(screen);
            paint.setStrokeWidth(screen.dp(8));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setProgress(float fraction, boolean indeterminate) {
            if (this.fraction == fraction && this.indeterminate == indeterminate) {
                return;
            }
            this.fraction = fraction;
            this.indeterminate = indeterminate;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float radius = Math.min(getWidth(), getHeight()) / 2f - screen.dp(9);
            if (radius <= 0) {
                return;
            }
            float x = getWidth() / 2f, y = getHeight() / 2f;
            paint.setColor(0xff9da1a8);
            canvas.drawCircle(x, y, radius, paint);
            if (indeterminate || fraction > 0) {
                bounds.set(x - radius, y - radius, x + radius, y + radius);
                paint.setColor(accent);
                float start = indeterminate ? SystemClock.uptimeMillis() % 1200L * 0.3f - 90 : -90;
                canvas.drawArc(bounds, start, indeterminate ? 90 : fraction * 360, false, paint);
            }
            if (indeterminate) {
                postInvalidateOnAnimation();
            }
        }
    }
}
