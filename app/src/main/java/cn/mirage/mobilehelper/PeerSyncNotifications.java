package cn.mirage.mobilehelper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/**
 * Notification channel setup and foreground status notification builder for {@link PeerSyncService}.
 */
final class PeerSyncNotifications {
    static final String CHANNEL_ID = "peer_sync";
    // Notification ID allocation: PairingService=1, WorkshopService=2 (completion=2000..2899),
    // PeerSyncService=3, WallpaperBakeService=29041.
    static final int NOTIFICATION_ID = 3;

    private PeerSyncNotifications() {}

    static void ensureChannel(Context context) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID,
                    AppLocale.tr("Mirage 设备互传", "Mirage Peer Sync"),
                    NotificationManager.IMPORTANCE_LOW));
        }
    }

    static Notification build(
            Context context,
            PeerSyncService.TransferSnapshot snap,
            boolean running,
            int listenPort) {
        return build(context, snap, 0, running, listenPort);
    }

    static Notification build(
            Context context,
            PeerSyncService.TransferSnapshot snap,
            int queuedCount,
            boolean running,
            int listenPort) {
        Intent open = (snap != null && snap.active) || queuedCount > 0
                ? new Intent(context, DownloadProgressActivity.class)
                        .putExtra(DownloadProgressActivity.EXTRA_FOCUS_TRANSFER, true)
                : new Intent(context, PeerSyncActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pending = PendingIntent.getActivity(
                context,
                200,
                open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String content;
        if (snap != null && snap.active) {
            int pct = snap.totalBytes > 0
                    ? (int) Math.min(100L, (snap.transferredBytes * 100L) / snap.totalBytes)
                    : 0;
            String queueSuffix = queuedCount > 0
                    ? AppLocale.trf(" · 排队 +%d", " · +%d queued", queuedCount)
                    : "";
            content = (snap.incoming
                    ? AppLocale.tr("正在接收 ", "Receiving ")
                    : AppLocale.tr("正在发送 ", "Sending "))
                    + snap.title + " (" + pct + "%)" + queueSuffix;
        } else if (queuedCount > 0) {
            content = AppLocale.trf("传输队列中还有 %d 项任务", "%d transfer(s) queued", queuedCount);
        } else if (running) {
            content = AppLocale.trf("正在监听局域网端口 %d", "Listening on LAN port %d", listenPort);
        } else {
            content = AppLocale.tr("互传服务待机中", "Peer Sync idle");
        }

        return new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_pairing)
                .setContentTitle(AppLocale.tr("Mirage 设备互传", "Mirage Peer Sync"))
                .setContentText(content)
                .setContentIntent(pending)
                .setOngoing(running)
                .setOnlyAlertOnce(true)
                .build();
    }
}
