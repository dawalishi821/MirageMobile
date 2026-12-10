package cn.mirage.mobilehelper;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;
import androidx.core.content.FileProvider;
import cn.mirage.mobilehelper.protocol.PairingServer;
import java.io.File;

final class PackageSender {
    static void confirmSwitchToOfficial(SimpleScreen activity, Runnable onProceed) {
        if (PeerSyncService.isTransferInProgress()) {
            new MiuixDialog(activity)
                    .title(AppLocale.tr("切换到官方 App 传输？", "Switch to Official App Transfer?"))
                    .message(AppLocale.tr(
                            "Mirage 设备互传正在传输壁纸。切换会中断当前互传并启动官方 App 传输。",
                            "Mirage Peer Sync is currently transferring a wallpaper. "
                                    + "Switching will interrupt it and start official app transfer."))
                    .destructive(AppLocale.tr("中断并切换", "Interrupt & Switch"), () -> {
                        PeerSyncService.stopIfRunning();
                        onProceed.run();
                    })
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .show();
            return;
        }
        if (PeerSyncService.isActiveService()) {
            new MiuixDialog(activity)
                    .title(AppLocale.tr("切换到官方 App 传输？", "Switch to Official App Transfer?"))
                    .message(AppLocale.tr(
                            "Mirage 设备互传正在运行。发送 MPKG 到官方 App 会停止 Mirage 互传服务。",
                            "Mirage Peer Sync is running. "
                                    + "Sending MPKG to the official app will stop Mirage Peer Sync."))
                    .positive(AppLocale.tr("切换并发送", "Switch & Send"), () -> {
                        PeerSyncService.stopIfRunning();
                        onProceed.run();
                    })
                    .negative(AppLocale.tr("取消", "Cancel"), null)
                    .show();
            return;
        }
        onProceed.run();
    }

    static void sendDirectly(
            SimpleScreen activity, File file, String target, String deleteMpkgWallpaperId) {
        confirmSwitchToOfficial(activity, () -> performSend(activity, file, target, deleteMpkgWallpaperId));
    }

    static boolean queueFileQuietly(
            SimpleScreen activity, File file, String target, String deleteMpkgWallpaperId) {
        final Uri uri;
        try {
            uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", file);
        } catch (IllegalArgumentException error) {
            return false;
        }
        return queue(activity, uri, target, deleteMpkgWallpaperId, false);
    }

    static boolean queueForAutoSend(
            Context context, File file, String target, String deleteMpkgWallpaperId) {
        if (context == null || file == null || !file.isFile() || target == null || target.isEmpty()) {
            return false;
        }
        if (PeerSyncService.isActiveService() || PeerSyncService.isTransferInProgress()) {
            return false;
        }
        PairingService pairing = PairingService.activeInstance();
        PairingServer server = pairing != null ? pairing.server() : null;
        if (server == null || !server.isConnected(target)) {
            return false;
        }
        final Uri uri;
        try {
            uri = FileProvider.getUriForFile(context, context.getPackageName() + ".files", file);
        } catch (IllegalArgumentException error) {
            return false;
        }
        return queue(context, uri, target, deleteMpkgWallpaperId, false);
    }

    private static void performSend(
            SimpleScreen activity, File file, String target, String deleteMpkgWallpaperId) {
        activity.notifications();
        final Uri uri;
        try {
            uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", file);
        } catch (IllegalArgumentException error) {
            Toast.makeText(activity,
                    AppLocale.tr("无法分享该路径下的壁纸文件", "Cannot share wallpaper file at this path"),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        boolean alreadyBusy = PairingService.isTransferInProgress();
        if (queue(activity, uri, target, deleteMpkgWallpaperId, true) && alreadyBusy) {
            Toast.makeText(activity,
                    AppLocale.tr("已加入传输队列", "Added to transfer queue"),
                    Toast.LENGTH_SHORT).show();
        }
    }

    static boolean queue(
            Context context, Uri uri, String target, String deleteMpkgWallpaperId, boolean showErrorToast) {
        Intent queue = new Intent(context, PairingService.class)
                .setAction(PairingService.QUEUE)
                .setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra("target", target);
        if (deleteMpkgWallpaperId != null && !deleteMpkgWallpaperId.isEmpty()) {
            queue.putExtra(PairingService.EXTRA_DELETE_MPKG_ID, deleteMpkgWallpaperId);
        }
        queue.setClipData(ClipData.newRawUri("MPKG", uri));
        try {
            context.startForegroundService(queue);
            return true;
        } catch (RuntimeException error) {
            if (showErrorToast) {
                Toast.makeText(context,
                        AppLocale.tr(
                                "系统限制后台传输服务，请稍后重试",
                                "Background transfer blocked by system; try again later"),
                        Toast.LENGTH_SHORT).show();
            }
            return false;
        }
    }
}
