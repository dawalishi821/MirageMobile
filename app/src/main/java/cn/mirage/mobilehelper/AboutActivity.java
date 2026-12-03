package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Html;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;

public final class AboutActivity extends SimpleScreen {
    private static final String LICENSES_DIR = "licenses";
    private final ExecutorService assetWorker =
            MirageExecutors.singleDaemonExecutor("mirage-about-assets");

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean showsConnectionBanner() { return false; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        header(AppLocale.tr("关于", "About"));
        styleSettingsPage();

        LinearLayout app = settingsCard();
        text(app, getString(R.string.brand_name), 20).setTypeface(null, Typeface.BOLD);
        text(app, getString(R.string.about_version, installedVersion()), 15);
        updateRow = settingsRow(app, AppLocale.tr("检查更新", "Check for Updates"),
                () -> AppUpdater.get(this).onUpdateRowClicked(this));
        refreshUpdateRow();
        addLink(app, AppLocale.tr("项目主页 · GitHub ↗", "Project Repository · GitHub ↗"),
                "https://github.com/dawalishi821/MirageMobile");
        addQqGroupRow(app);

        LinearLayout author = settingsCard();
        text(author, AppLocale.tr("作者", "Author"), 14).setTypeface(null, Typeface.BOLD);
        addLink(author, "dawalishi821 · GitHub ↗", "https://github.com/dawalishi821/dawalishi821");

        LinearLayout credits = settingsCard();
        text(credits, AppLocale.tr("鸣谢", "Acknowledgements"), 14).setTypeface(null, Typeface.BOLD);
        addLink(credits, AppLocale.tr("Mirage Wallpaper · 项目主页 ↗", "Mirage Wallpaper · Repository ↗"),
                "https://github.com/laobamac/MirageWallpaper");
        addLink(credits, AppLocale.tr("laobamac · 项目作者 ↗", "laobamac · Upstream Author ↗"),
                "https://github.com/laobamac");

        LinearLayout legal = settingsCard();
        text(legal, AppLocale.tr("开源许可与第三方声明", "Open-Source Licenses & Notices"), 14)
                .setTypeface(null, Typeface.BOLD);
        text(legal, AppLocale.tr(
                "本应用以 GNU GPL v3.0 协议发布，包含 Mirage Wallpaper (GPLv3) 等第三方开源组件。",
                "Released under GNU GPL v3.0, including Mirage Wallpaper (GPLv3) and other open-source components."), 13)
                .setTextColor(getColor(R.color.mirage_muted));
        text(legal, AppLocale.tr(
                "本应用为独立开源工具，与 Valve、Steam 或 Wallpaper Engine 官方无隶属、授权或赞助关系。",
                "This app is an independent open-source utility and is not affiliated with, endorsed by, or sponsored by Valve, Steam, or Wallpaper Engine."), 13)
                .setTextColor(getColor(R.color.mirage_muted));
        settingsRow(legal, AppLocale.tr("第三方组件声明 (NOTICE)", "Third-Party Notices (NOTICE)"),
                () -> showAssetText(AppLocale.tr("第三方组件声明", "Third-Party Notices"), LICENSES_DIR + "/NOTICE.txt"));
        settingsRow(legal, AppLocale.tr("GNU GPL v3.0 许可证全文", "GNU GPL v3.0 Full Text"),
                () -> showAssetText("GNU GPL v3.0", LICENSES_DIR + "/MirageWallpaper-GPL-3.0.txt"));
        settingsRow(legal, AppLocale.tr("查看全部开源许可证", "View All Open-Source Licenses"), this::showLicensePicker);
    }

    private MiuixDialog activeDialog;
    private MiuixSettingRow updateRow;
    private final Runnable updateObserver = this::refreshUpdateRow;

    @Override protected void onStart() {
        super.onStart();
        AppUpdater.get(this).observe(updateObserver);
        refreshUpdateRow();
    }

    @Override protected void onStop() {
        AppUpdater.get(this).removeObserver(updateObserver);
        super.onStop();
    }

    private void refreshUpdateRow() {
        if (updateRow == null || isDestroyed() || isFinishing()) return;
        AppUpdater updater = AppUpdater.get(this);
        updateRow.setSummary(updater.statusText());
        updateRow.setRightText(updater.badgeText(null));
        updateRow.setEnabled(!updater.isChecking());
    }

    @Override protected void onDestroy() {
        assetWorker.shutdownNow();
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
        super.onDestroy();
    }

    private void showLicensePicker() {
        if (isDestroyed() || assetWorker.isShutdown() || (activeDialog != null && activeDialog.isShowing())) return;
        Context appContext = getApplicationContext();
        MirageExecutors.executeQuietly(assetWorker, () -> {
            String[] files;
            try {
                files = appContext.getAssets().list(LICENSES_DIR);
            } catch (IOException error) {
                runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) {
                        toast(AppLocale.tr("无法读取许可证目录", "Unable to read licenses directory"));
                    }
                });
                return;
            }
            if (files != null && files.length > 0) Arrays.sort(files);
            String[] sorted = files;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                if (sorted == null || sorted.length == 0) {
                    toast(AppLocale.tr("未找到内置许可证文件", "No bundled license files found"));
                    return;
                }
                if (activeDialog != null && activeDialog.isShowing()) activeDialog.dismiss();
                activeDialog = new MiuixDialog(this)
                        .title(AppLocale.tr("开源许可证", "Open-Source Licenses"))
                        .items(sorted, index -> showAssetText(sorted[index], LICENSES_DIR + "/" + sorted[index]))
                        .positive(AppLocale.tr("关闭", "Close"), null);
                activeDialog.show();
            });
        });
    }

    private void showAssetText(String title, String assetPath) {
        if (isDestroyed() || assetWorker.isShutdown()) return;
        Context appContext = getApplicationContext();
        MirageExecutors.executeQuietly(assetWorker, () -> {
            String content;
            try (InputStream in = appContext.getAssets().open(assetPath)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) out.write(buf, 0, n);
                }
                content = out.toString(StandardCharsets.UTF_8.name());
            } catch (IOException error) {
                runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) {
                        toast(AppLocale.tr("无法读取：", "Unable to read: ") + title);
                    }
                });
                return;
            }
            String textContent = content;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                if (activeDialog != null && activeDialog.isShowing()) activeDialog.dismiss();
                ScrollView scroll = new ScrollView(this);
                TextView body = new TextView(this);
                if (assetPath.endsWith(".html")) {
                    body.setText(Html.fromHtml(textContent, Html.FROM_HTML_MODE_LEGACY));
                } else {
                    body.setText(textContent);
                    body.setTypeface(Typeface.MONOSPACE);
                }
                body.setTextSize(12);
                body.setTextIsSelectable(true);
                body.setPadding(dp(16), dp(8), dp(16), dp(8));
                scroll.addView(body);
                activeDialog = new MiuixDialog(this).title(title).content(scroll)
                        .positive(AppLocale.tr("关闭", "Close"), null);
                activeDialog.show();
            });
        });
    }

    private void addLink(LinearLayout section, String label, String url) {
        button(section, label, view -> openExternalUrl(
                url, AppLocale.tr("手机上没有可打开 GitHub 的应用", "No app available to open GitHub")));
    }

    private String installedVersion() {
        try {
            var info = AppUpdater.queryPackageInfo(this);
            if (info.versionName != null) return info.versionName + "(" + info.getLongVersionCode() + ")";
        } catch (PackageManager.NameNotFoundException ignored) {}
        return getString(R.string.about_version_unknown);
    }
}
