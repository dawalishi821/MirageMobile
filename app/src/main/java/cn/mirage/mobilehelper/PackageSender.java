package cn.mirage.mobilehelper;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import androidx.core.content.FileProvider;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

final class PackageSender {
    static void choose(SimpleScreen activity, File file) {
        chooseTarget(activity, new IdentityStore(activity).targets(),
                AppLocale.tr("壁纸已保存在手机。请先与官方 App 配对，再回来发送。", "Wallpaper saved on this device. Pair with the official app first, then return to send."),
                true,
                target -> send(activity, file, target));
    }

    static void chooseTarget(SimpleScreen activity, Map<String, String> targets, String emptyMessage,
                             boolean offerSettings, Consumer<String> onSelected) {
        if (targets.isEmpty()) {
            if (offerSettings) {
                new MiuixDialog(activity).message(emptyMessage)
                        .positive(AppLocale.tr("去配对", "Pair Now"), () -> openOfficialTransfer(activity))
                        .negative(AppLocale.tr("稍后", "Later"), null).show();
            } else {
                activity.toast(emptyMessage);
            }
            return;
        }
        List<String> ids = new ArrayList<>(targets.keySet());
        if (ids.size() == 1) {
            onSelected.accept(ids.get(0));
            return;
        }
        String[] labels = new String[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            labels[i] = targets.get(id) + " · " + id.substring(Math.max(0, id.length() - 6));
        }
        new MiuixDialog(activity).title(AppLocale.tr("选择接收设备", "Select Recipient Device")).items(labels,
                which -> onSelected.accept(ids.get(which))).negative(AppLocale.tr("取消", "Cancel"), null).show();
    }

    private static void send(SimpleScreen activity, File file, String target) {
        activity.notifications();
        final Uri uri;
        try {
            uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", file);
        } catch (IllegalArgumentException error) {
            android.widget.Toast.makeText(activity,
                    AppLocale.tr("无法分享该路径下的壁纸文件", "Cannot share wallpaper file at this path"),
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (queue(activity, uri, target)) {
            openOfficialTransfer(activity);
        }
    }

    static boolean queue(Activity activity, Uri uri, String target) {
        Intent queue = new Intent(activity, PairingService.class).setAction(PairingService.QUEUE).setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra("target", target);
        queue.setClipData(ClipData.newRawUri("MPKG", uri));
        try {
            activity.startForegroundService(queue);
            return true;
        } catch (RuntimeException error) {
            android.widget.Toast.makeText(activity,
                    AppLocale.tr("系统限制后台传输服务，请稍后重试", "Background transfer blocked by system; try again later"),
                    android.widget.Toast.LENGTH_SHORT).show();
            return false;
        }
    }

    private static void openOfficialTransfer(Activity activity) {
        activity.startActivity(new Intent(activity, OfficialTransferActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }
}
