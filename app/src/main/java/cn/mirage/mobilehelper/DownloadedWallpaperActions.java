package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.BitmapDrawable;
import android.text.format.Formatter;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;

import cn.mirage.scene.SceneConfig;
import cn.mirage.scene.ScenePreviewActivity;
import cn.mirage.scene.WallpaperBakeConfig;
import cn.mirage.scene.WallpaperPlaylist;

/**
 * Cohesive dialog/action coordinator extracted from {@link DownloadedWallpapersActivity}
 * to keep library grid lifecycle separate from item preview, export, import, and delete dialogs.
 */
final class DownloadedWallpaperActions {
    interface Host {
        boolean isExportBusy();
        String activeDesktopWallpaperId();
        void onRequestApplyDesktopWallpaper(WorkshopTasks.Downloaded item);
        void onRequestApplyLiveSceneOrWeb(WorkshopTasks.Downloaded item);
        void onRequestLivePreview(WorkshopTasks.Downloaded item, MirageSceneEntry.Target target);
        void onRequestSaveVideo(WorkshopTasks.Downloaded item);
        void onRequestConvert(WorkshopTasks.Downloaded item, boolean exportAfterConversion);
        void onRequestExportDestination(WorkshopTasks.Downloaded item, WallpaperExport.Format format);
        void onRequestDelete(WorkshopTasks.Downloaded item);
        void onRequestAlbumVideo();
        void onRequestVideoFile();
        void onBakeStarted();
        void onPreviewOpened(MiuixDialog dialog, ImageView poster, WorkshopTasks.Downloaded item,
                             AuthorSection author, WallpaperPreview previewFrame);
        void onPreviewDismissed(MiuixDialog dialog, ImageView poster, AuthorSection author,
                                WallpaperPreview previewFrame);
        void onSchedulePreviews();
    }

    private final DownloadedWallpapersActivity activity;
    private final WorkshopImages images;
    private final Host host;
    private MiuixDialog activeSecondaryDialog;

    DownloadedWallpaperActions(DownloadedWallpapersActivity activity, WorkshopImages images, Host host) {
        this.activity = activity;
        this.images = images;
        this.host = host;
    }

    void dismissSecondary() {
        if (activeSecondaryDialog != null) {
            activeSecondaryDialog.dismiss();
            activeSecondaryDialog = null;
        }
    }

    private void showTrackedSecondary(MiuixDialog dialog) {
        if (activeSecondaryDialog != null && activeSecondaryDialog.isShowing()) return;
        activeSecondaryDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeSecondaryDialog == dialog) activeSecondaryDialog = null;
        });
        dialog.show();
    }

    void showItemActions(WorkshopTasks.Downloaded item, ImageView tileImage, MiuixDialog currentPreview) {
        if (currentPreview != null) return;
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(activity.dp(12), 0, activity.dp(12), activity.dp(8));
        String ratingLabel = WallpaperFilters.ratingLabel(item.rating);
        ImageView poster = new ImageView(activity);
        poster.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (tileImage != null && tileImage.getDrawable() instanceof BitmapDrawable bmpDrawable
                && bmpDrawable.getBitmap() != null && !bmpDrawable.getBitmap().isRecycled()) {
            poster.setImageBitmap(bmpDrawable.getBitmap());
        }
        WallpaperPreview previewFrame = activity.wallpaperPreview(content, poster);
        String metadata = WallpaperFilters.label(item.type) + " · " + ratingLabel + " · "
                + Formatter.formatFileSize(activity, item.size);
        String activeId = host.activeDesktopWallpaperId();
        boolean isActiveDesktop = item.id != null && !item.id.isEmpty() && item.id.equals(activeId);
        String activePrefix = isActiveDesktop ? AppLocale.tr("当前桌面壁纸 · ", "Active Wallpaper · ") : "";
        String labelPrefix = item.baked
                ? AppLocale.tr("已烘焙 · ", "Baked · ")
                : item.local() ? AppLocale.tr("本地导入 · ", "Local Import · ") : "";
        activity.text(content, activePrefix + labelPrefix + metadata, 13);
        if (item.local() && !item.description.isEmpty()) activity.text(content, item.description, 14);
        AuthorSection author = item.local() ? null : new AuthorSection(activity, images, content);
        final MiuixDialog[] dialogRef = new MiuixDialog[1];
        Runnable dismissSelf = () -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
        };
        if (item.hasVideo()) {
            String applyLabel = (SceneConfig.TYPE_SCENE.equals(item.type)
                    || SceneConfig.TYPE_WEB.equals(item.type))
                    ? AppLocale.tr("设为桌面壁纸（视频版）", "Set as Wallpaper (Video)")
                    : AppLocale.tr("设为桌面壁纸", "Set as Wallpaper");
            MiuixButton applyDesktop = activity.button(content, applyLabel, view -> {
                dismissSelf.run();
                host.onRequestApplyDesktopWallpaper(item);
            });
            activity.stylePrimary(applyDesktop);
        }
        if (item.hasVideo() || (item.readyToSend() && "video".equals(item.type))) {
            View.OnClickListener playVideo = view -> {
                dismissSelf.run();
                activity.startActivity(new Intent(activity, WallpaperVideoActivity.class)
                        .putExtra("id", item.id).putExtra("title", item.title));
            };
            if (item.local() && item.hasVideo()) {
                previewFrame.setVideo(item);
                previewFrame.setContentDescription(AppLocale.tr("视频预览，打开播放器", "Video preview; open player"));
                previewFrame.setOnClickListener(playVideo);
            }
            activity.button(content, AppLocale.tr("播放视频", "Play Video"), playVideo);
        }
        LinearLayout sceneRow = new LinearLayout(activity);
        sceneRow.setOrientation(LinearLayout.VERTICAL);
        sceneRow.setVisibility(View.GONE);
        content.addView(sceneRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        if (MirageSceneEntry.isCandidateType(activity, item.type) && !activity.isDestroyed()) {
            final String itemId = item.id;
            final String itemTitle = item.title;
            final String itemDesc = item.description;
            final String itemRating = item.rating;
            final java.io.File itemDir = item.directory;
            final java.io.File itemPreviewFile = item.previewFile;
            final java.io.File itemPackageFile = item.packageFile;
            final boolean showBakeApply = !item.hasVideo();
            final Context appCtx = activity.getApplicationContext();
            final WeakReference<DownloadedWallpapersActivity> activityRef = new WeakReference<>(activity);
            final WeakReference<ImageView> posterRef = new WeakReference<>(poster);
            final WeakReference<LinearLayout> rowRef = new WeakReference<>(sceneRow);
            final WeakReference<MiuixDialog[]> dialogHolderRef = new WeakReference<>(dialogRef);
            final WeakReference<Host> hostRef = new WeakReference<>(host);
            MirageExecutors.executeQuietly(SteamRuntime.get(appCtx).disk, () -> {
                MirageSceneEntry.Target target = MirageSceneEntry.resolve(appCtx, itemId);
                if (target == null) return;
                DownloadedWallpapersActivity act = activityRef.get();
                if (act == null || act.isDestroyed() || act.isFinishing()) return;
                act.runOnUiThread(() -> {
                    MiuixDialog[] holder = dialogHolderRef.get();
                    LinearLayout row = rowRef.get();
                    if (act.isDestroyed() || act.isFinishing()
                            || holder == null || holder[0] == null || !holder[0].isShowing()
                            || row == null) {
                        return;
                    }
                    row.removeAllViews();
                    if (SceneConfig.TYPE_SCENE.equals(target.type())
                            || SceneConfig.TYPE_WEB.equals(target.type())) {
                        String liveLabel = SceneConfig.TYPE_WEB.equals(target.type())
                                ? AppLocale.tr("设为桌面壁纸（实时网页）", "Set as Wallpaper (Live Web)")
                                : AppLocale.tr("设为桌面壁纸（实时场景）", "Set as Wallpaper (Live Scene)");
                        MiuixButton applyLiveBtn = act.button(row, liveLabel, view -> {
                            if (holder[0] != null) holder[0].dismiss();
                            Host h = hostRef.get();
                            if (h != null) {
                                WorkshopTasks.Downloaded applyItem = new WorkshopTasks.Downloaded();
                                applyItem.id = itemId;
                                applyItem.title = itemTitle;
                                h.onRequestApplyLiveSceneOrWeb(applyItem);
                            }
                        });
                        if (showBakeApply) {
                            act.stylePrimary(applyLiveBtn);
                        }
                    }
                    act.button(row, AppLocale.tr("实时预览", "Live Preview"), view -> {
                        if (holder[0] != null) holder[0].dismiss();
                        Host h = hostRef.get();
                        if (h != null) {
                            WorkshopTasks.Downloaded previewItem = new WorkshopTasks.Downloaded();
                            previewItem.id = itemId;
                            previewItem.title = itemTitle;
                            h.onRequestLivePreview(previewItem, target);
                        } else {
                            ScenePreviewActivity.launch(
                                    act,
                                    target.type(),
                                    target.file().getAbsolutePath(),
                                    target.offset(),
                                    target.length(),
                                    itemId,
                                    itemTitle);
                        }
                    });
                    if (SceneConfig.TYPE_SCENE.equals(target.type())
                            || SceneConfig.TYPE_WEB.equals(target.type())) {
                        if (showBakeApply) {
                            act.button(row, AppLocale.tr("烘焙并设为桌面壁纸", "Bake & Set as Wallpaper"), view ->
                                    openBakeDialog(
                                            act, itemId, itemTitle, itemDesc, itemRating,
                                            itemDir, itemPreviewFile, itemPackageFile,
                                            target, holder, activityRef, hostRef, true));
                        }
                        act.button(row, AppLocale.tr("烘焙为视频", "Bake to Video"), view ->
                                openBakeDialog(
                                        act, itemId, itemTitle, itemDesc, itemRating,
                                        itemDir, itemPreviewFile, itemPackageFile,
                                        target, holder, activityRef, hostRef, false));
                    }
                    row.setVisibility(View.VISIBLE);
                });
            });
        }
        activity.button(content, AppLocale.tr("导出壁纸", "Export Wallpaper"), view -> showExportOptions(item));
        if (item.hasVideo()) {
            activity.button(content, AppLocale.tr("保存视频到相册", "Save Video to Gallery"), view -> host.onRequestSaveVideo(item));
        }
        if ((item.hasVideo() || MirageSceneEntry.isCandidateType(activity, item.type))
                && item.id != null && !item.id.isEmpty()) {
            final String playlistItemId = item.id;
            final Context appCtx = activity.getApplicationContext();
            final WeakReference<DownloadedWallpapersActivity> actRef = new WeakReference<>(activity);
            final WeakReference<MiuixDialog[]> dlgRef = new WeakReference<>(dialogRef);
            final AtomicReference<WeakReference<MiuixButton>> playlistBtnRef = new AtomicReference<>();
            final Runnable syncPlaylistBtn = () ->
                    MirageExecutors.executeQuietly(SteamRuntime.get(appCtx).disk, () -> {
                        final boolean inPlaylist = WallpaperPlaylist.contains(appCtx, playlistItemId);
                        final DownloadedWallpapersActivity act = actRef.get();
                        if (act == null || act.isDestroyed() || act.isFinishing()) return;
                        act.runOnUiThread(() -> {
                            final MiuixDialog[] dHolder = dlgRef.get();
                            final WeakReference<MiuixButton> btnRef = playlistBtnRef.get();
                            final MiuixButton btn = btnRef != null ? btnRef.get() : null;
                            if (act.isDestroyed() || act.isFinishing()
                                    || dHolder == null || dHolder[0] == null || !dHolder[0].isShowing()
                                    || btn == null) {
                                return;
                            }
                            btn.setText(inPlaylist
                                    ? AppLocale.tr("移出轮换播放列表", "Remove from Playlist")
                                    : AppLocale.tr("加入轮换播放列表", "Add to Playlist"));
                            btn.setEnabled(true);
                        });
                    });
            MiuixButton playlistBtn = activity.button(content, AppLocale.tr("加入轮换播放列表", "Add to Playlist"), view -> {
                WeakReference<MiuixButton> btnRef = playlistBtnRef.get();
                MiuixButton btn = btnRef != null ? btnRef.get() : null;
                if (btn != null) {
                    btn.setEnabled(false);
                }
                VideoWallpaperApplier.togglePlaylistFromActivity(
                        activity, playlistItemId, syncPlaylistBtn);
            });
            playlistBtn.setEnabled(false);
            playlistBtnRef.set(new WeakReference<>(playlistBtn));
            if (!activity.isDestroyed()) {
                syncPlaylistBtn.run();
            }
        }
        if (item.directory != null && cn.mirage.mobilehelper.sync.SyncProtocol.isSupportedWallpaperType(item.type)) {
            activity.button(content, AppLocale.tr("发送到 Mirage 设备（原版）", "Send to Mirage Device (Original)"), view -> {
                dismissSelf.run();
                android.content.Intent intent = new android.content.Intent(activity, PeerSyncActivity.class);
                intent.putExtra(PeerSyncActivity.EXTRA_SEND_WALLPAPER_ID, item.id);
                activity.startActivity(intent);
            });
        }
        if (item.readyToSend()) {
            activity.button(content, AppLocale.tr("发送到官方 App", "Send to Official App"), view -> {
                dismissSelf.run();
                PackageSender.choose(activity, item.packageFile);
            });
        }
        if (item.directory != null && WallpaperFilters.canConvert(item.type)) {
            activity.button(content, item.readyToSend()
                            ? AppLocale.tr("重新转换 MPKG", "Re-convert MPKG")
                            : AppLocale.tr("转换为 MPKG", "Convert to MPKG"),
                    view -> host.onRequestConvert(item, false));
        }
        if (!item.local()) {
            activity.button(content, AppLocale.tr("查看壁纸详情", "View Wallpaper Details"), view -> activity.startActivity(
                    new Intent(activity, DownloadedWallpaperDetailsActivity.class)
                            .putExtra("id", item.id).putExtra("title", item.title).putExtra("metadata", metadata)));
            activity.button(content, AppLocale.tr("查看 Steam 页面", "View on Steam"), view -> activity.openSteamPage(item.id));
        }
        activity.button(content, AppLocale.tr("删除本机文件", "Delete Local Files"), view -> {
            dismissSelf.run();
            confirmDelete(item);
        });
        ScrollView container = new ScrollView(activity);
        container.addView(content);
        container.setOnScrollChangeListener((view, x, y, oldX, oldY) -> host.onSchedulePreviews());
        MiuixDialog dialog = new MiuixDialog(activity).title(item.title).content(container)
                .negative(AppLocale.tr("关闭", "Close"), null);
        dialogRef[0] = dialog;
        host.onPreviewOpened(dialog, poster, item, author, previewFrame);
        dialog.setOnDismissListener(closed -> host.onPreviewDismissed(dialog, poster, author, previewFrame));
        dialog.show();
        images.loadLocal(activity, poster, item, 960, host::onSchedulePreviews);
        if (author != null) author.showForDownload(item.id);
    }

    private static void openBakeDialog(
            DownloadedWallpapersActivity act,
            String itemId,
            String itemTitle,
            String itemDesc,
            String itemRating,
            java.io.File itemDir,
            java.io.File itemPreviewFile,
            java.io.File itemPackageFile,
            MirageSceneEntry.Target target,
            MiuixDialog[] holder,
            WeakReference<DownloadedWallpapersActivity> activityRef,
            WeakReference<Host> hostRef,
            boolean defaultAutoApplyDesktop) {
        if (holder[0] != null) holder[0].dismiss();
        WorkshopTasks.Downloaded bakeItem = new WorkshopTasks.Downloaded();
        bakeItem.id = itemId;
        bakeItem.title = itemTitle;
        bakeItem.description = itemDesc;
        bakeItem.rating = itemRating;
        bakeItem.directory = itemDir;
        bakeItem.previewFile = itemPreviewFile;
        bakeItem.packageFile = itemPackageFile;
        WallpaperBakeDialog.show(
                act, bakeItem, target, defaultAutoApplyDesktop, (cfg, autoApplyDesktop) -> {
                    DownloadedWallpapersActivity hostAct = activityRef.get();
                    if (hostAct == null || hostAct.isDestroyed() || hostAct.isFinishing()) return;
                    WorkshopService.EnqueueResult result = WorkshopService.enqueueBake(hostAct, cfg);
                    if (result == WorkshopService.EnqueueResult.STARTED
                            || result == WorkshopService.EnqueueResult.QUEUED) {
                        if (Boolean.TRUE.equals(autoApplyDesktop)) {
                            VideoWallpaperApplier.markAutoApplyAfterBake(hostAct, cfg.getJobId());
                        }
                        Toast.makeText(
                                hostAct,
                                result == WorkshopService.EnqueueResult.QUEUED
                                        ? AppLocale.trf("已加入烘焙队列：%s", "Added to bake queue: %s", itemTitle)
                                        : AppLocale.trf("已开始后台烘焙：%s", "Background bake started: %s", itemTitle),
                                Toast.LENGTH_SHORT).show();
                        Host h = hostRef.get();
                        if (h != null) h.onBakeStarted();
                    } else if (result == WorkshopService.EnqueueResult.DUPLICATE) {
                        Toast.makeText(
                                hostAct,
                                AppLocale.tr("该壁纸已在烘焙队列中", "Already in the bake queue"),
                                Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(
                                hostAct,
                                AppLocale.tr("无法启动壁纸烘焙，请回到前台后重试", "Unable to start bake; return to foreground and retry"),
                                Toast.LENGTH_SHORT).show();
                    }
                });
    }

    void showVideoImportSources() {
        showTrackedSecondary(new MiuixDialog(activity).title(AppLocale.tr("导入视频", "Import video"))
                .items(new String[]{
                        AppLocale.tr("从相册选择", "Choose from Gallery"),
                        AppLocale.tr("从文件选择", "Choose from Files")
                }, index -> {
                    if (index == 0) host.onRequestAlbumVideo();
                    else host.onRequestVideoFile();
                }).negative(AppLocale.tr("取消", "Cancel"), null));
    }

    void showExportOptions(WorkshopTasks.Downloaded item) {
        if (host.isExportBusy()) return;
        var formats = new ArrayList<WallpaperExport.Format>(2);
        if (item.directory != null) formats.add(WallpaperExport.Format.ORIGINAL);
        if (item.readyToSend() || (item.directory != null && WallpaperFilters.canConvert(item.type))) {
            formats.add(WallpaperExport.Format.MPKG);
        }
        if (formats.isEmpty()) {
            activity.toast(AppLocale.tr("本机没有可导出的壁纸文件", "No exportable wallpaper files found on this device"));
            return;
        }
        String[] labels = formats.stream().map(WallpaperExport.Format::label).toArray(String[]::new);
        showTrackedSecondary(new MiuixDialog(activity).title(AppLocale.tr("导出壁纸", "Export Wallpaper"))
                .items(labels, index -> {
                    var format = formats.get(index);
                    if (format == WallpaperExport.Format.MPKG && !item.readyToSend()) {
                        host.onRequestConvert(item, true);
                    } else {
                        host.onRequestExportDestination(item, format);
                    }
                })
                .negative(AppLocale.tr("取消", "Cancel"), null));
    }

    void confirmDelete(WorkshopTasks.Downloaded item) {
        if (WorkshopTasks.inUse(activity, item.id)) {
            activity.toast(AppLocale.tr("该壁纸正在使用，请先取消对应任务", "Wallpaper is in use; cancel its task first"));
            return;
        }
        showTrackedSecondary(new MiuixDialog(activity).title(AppLocale.tr("删除本机壁纸？", "Delete local wallpaper?"))
                .message(AppLocale.trf(
                        "“%s”及其转换包将从本机删除。",
                        "“%s” and its converted package will be deleted from this device.",
                        item.title))
                .negative(AppLocale.tr("取消", "Cancel"), null)
                .positive(AppLocale.tr("删除", "Delete"), () -> {
                    if (!activity.isDestroyed()) host.onRequestDelete(item);
                }));
    }
}
