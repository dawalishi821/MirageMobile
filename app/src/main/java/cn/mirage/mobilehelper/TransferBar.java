package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.text.format.Formatter;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import cn.mirage.mobilehelper.protocol.Outbox;

@android.annotation.SuppressLint("ViewConstructor")
final class TransferBar extends LinearLayout {
    private final TextView status;
    private final ProgressBar progress;

    TransferBar(SimpleScreen screen) {
        super(screen);
        setOrientation(VERTICAL);
        setBackgroundColor(screen.getColor(R.color.mirage_info));
        setPadding(screen.dp(6), screen.dp(2), screen.dp(6), screen.dp(4));
        LinearLayout row = new LinearLayout(screen);
        row.setGravity(Gravity.CENTER_VERTICAL);
        addView(row);
        status = screen.text(row, "", 13);
        status.setMaxLines(3);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setLayoutParams(new LayoutParams(0, WRAP_CONTENT, 1));
        var manage = screen.button(row, AppLocale.tr("管理", "Manage"), view -> screen.openOfficialTransfer());
        manage.setAccessibilityLabel(AppLocale.tr("管理 MPKG 传输", "Manage MPKG transfers"));
        manage.setLayoutParams(new LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        progress = new ProgressBar(screen, null, android.R.attr.progressBarStyleHorizontal);
        addView(progress, new LayoutParams(MATCH_PARENT, screen.dp(6)));
        setVisibility(GONE);
    }

    void render(Outbox.Job job) {
        if (job == null || !job.active()) {
            setVisibility(GONE);
            return;
        }
        String detail = job.state == Outbox.State.SENDING && job.size > 0
                ? Formatter.formatFileSize(getContext(), job.sent) + " / " + Formatter.formatFileSize(getContext(), job.size)
                : job.message;
        String label = AppLocale.tr("MPKG 传输 · ", "MPKG Transfer · ") + job.title + "\n" + detail;
        SimpleScreen.setTextIfChanged(status, label);
        progress.setIndeterminate(job.state == Outbox.State.IMPORTING);
        progress.setProgress(job.size > 0 ? (int) Math.min(100, 100.0 * job.sent / job.size) : 0);
        setVisibility(VISIBLE);
    }
}
