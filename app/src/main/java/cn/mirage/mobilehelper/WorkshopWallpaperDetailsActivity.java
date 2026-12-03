package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.InputType;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.util.Collections;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import cn.mirage.scene.ScenePreviewActivity;
import cn.mirage.scene.WallpaperBakeState;
import cn.mirage.steam.SteamCore;
import cn.mirage.steam.WorkshopItem;

public class WorkshopWallpaperDetailsActivity extends SimpleScreen {
    private static final int COMMENT_PAGE_SIZE = 12;
    private static final AtomicInteger subscriptionVersion = new AtomicInteger();

    static int subscriptionVersion() { return subscriptionVersion.get(); }

    /** Retains loaded wallpaper details, subscription state, and comment draft across configuration changes. */
    public static final class DetailsModel extends androidx.lifecycle.ViewModel {
        String itemId = "";
        WorkshopItem item;
        Boolean subscribed;
        boolean loggedIn;
        String account = "";
        String commentDraft = "";

        boolean matches(String id, boolean isLoggedIn, String currentAccount) {
            return item != null && itemId.equals(id) && loggedIn == isLoggedIn
                    && java.util.Objects.equals(account, currentAccount);
        }

        void clearCache() {
            item = null;
            subscribed = null;
        }
    }

    private DetailsModel model;
    private SteamRuntime runtime;
    private final WorkshopImages images = new WorkshopImages();
    private final Rect visibleTile = new Rect();
    private PreviewMotion previewMotion;
    private String id;
    private ImageView detailPreview;
    private FrameLayout previewFrame;
    private WorkshopTaskProgress progressOverlay;
    private WallpaperBakeState activeBakeState = new WallpaperBakeState();
    private MiuixButton detailSend;
    private AuthorSection detailAuthor;
    private Runnable resumeDetailPreview;
    private final Runnable steamChanged = this::onSteamStatusChanged;
    private Future<?> pending, commentRequest, sceneResolveRequest, postCommentRequest, subscribeRequest, sendCheckRequest;
    private MiuixDialog activeDialog;
    private int request, commentGeneration, detailSendGeneration;
    private boolean previewActive, downloadRequested, metadataFailed, subscriptionTouched, localPreviewFinished;
    private boolean loadedLoggedIn;
    private String loadedAccount = "";
    private String requestedPreview = "", requestedAnimated = "";
    private Boolean subscribed;
    private WorkshopItem item;

    @Override BottomNavigation.Tab navigationTab() { return null; }
    @Override boolean observesWorkshopJob() { return true; }
    @Override boolean observesBakeState() { return true; }

    @Override BottomNavigation.Tab bottomTab() {
        return BottomNavigation.originTab(getIntent(), BottomNavigation.Tab.WORKSHOP);
    }

    boolean isDownloadedDetail() { return false; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        runtime = SteamRuntime.get(this);
        model = new androidx.lifecycle.ViewModelProvider(this).get(DetailsModel.class);
        previewMotion = new PreviewMotion(scroll, this::updatePreview);
        id = getIntent().getStringExtra("id");
        try { SteamCore.parseId(id); }
        catch (IllegalArgumentException invalid) { finish(); return; }
        header(AppLocale.tr("壁纸详情", "Wallpaper Details"));
        setHeaderBack(true);
        loadDetails();
    }

    @Override protected void onStart() {
        super.onStart();
        runtime.observe(steamChanged);
        onSteamStatusChanged();
    }

    @Override protected void onStop() {
        runtime.remove(steamChanged);
        super.onStop();
    }

    @Override void onWorkshopJobChanged(WorkshopTasks.Job job) {
        updateTaskProgress();
        refreshDetailSend();
    }

    @Override void onBakeStateChanged(WallpaperBakeState state) {
        activeBakeState = state != null ? state : new WallpaperBakeState();
        updateTaskProgress();
    }

    @Override void onSteamStatusChanged() {
        if (isFinishing() || directMode()) return;
        boolean loggedIn = runtime.core.loggedIn();
        String currentAccount = loggedIn ? runtime.core.account() : "";
        boolean accountChanged = loggedIn != loadedLoggedIn || (loggedIn && !currentAccount.equals(loadedAccount));
        if (accountChanged || (metadataFailed && item == null && loggedIn)) {
            loadDetails();
        }
    }

    @Override void onDownloadModeChanged() {
        if (isFinishing()) return;
        if (model != null) model.clearCache();
        loadDetails();
    }

    @Override protected void onResume() {
        super.onResume();
        previewActive = true;
        images.resume();
        if (detailAuthor != null) detailAuthor.resumeAvatar();
        schedulePreview();
    }

    @Override protected void onPause() {
        previewActive = false;
        previewMotion.reset();
        images.pause();
        updatePreview();
        super.onPause();
    }

    @Override protected void onDestroy() {
        request++;
        commentGeneration++;
        detailSendGeneration++;
        previewMotion.reset();
        if (pending != null) pending.cancel(true);
        if (commentRequest != null) commentRequest.cancel(true);
        if (sceneResolveRequest != null) sceneResolveRequest.cancel(true);
        if (postCommentRequest != null) postCommentRequest.cancel(true);
        if (subscribeRequest != null) subscribeRequest.cancel(true);
        if (sendCheckRequest != null) sendCheckRequest.cancel(true);
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
        if (detailAuthor != null) detailAuthor.close();
        images.close();
        super.onDestroy();
    }

    private MiuixButton detailButton(LinearLayout row, String label, View.OnClickListener action) {
        MiuixButton button = button(row, label, action);
        var params = new LinearLayout.LayoutParams(0, MATCH_PARENT, 1);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        button.setLayoutParams(params);
        button.setCompact(true);
        return button;
    }

    private void refreshDetailSend() {
        if (detailSend == null || id == null || isDestroyed()) return;
        if (sendCheckRequest != null) sendCheckRequest.cancel(false);
        final int token = ++detailSendGeneration;
        final android.content.Context appCtx = getApplicationContext();
        final String targetId = id;
        try {
            sendCheckRequest = runtime.disk.submit(() -> {
                boolean ready = WorkshopTasks.packaged(appCtx, targetId).isFile();
                runOnUiThread(() -> {
                    if (isDestroyed() || token != detailSendGeneration || detailSend == null) return;
                    detailSend.setVisibility(ready ? View.VISIBLE : View.GONE);
                });
            });
        } catch (RuntimeException ignored) {}
    }

    private void updateTaskProgress() {
        if (previewFrame == null || id == null) return;
        boolean direct = directMode();
        WorkshopTasks.Job active = null;
        for (WorkshopTasks.Job task : WorkshopTasks.tasks(this)) {
            if (id.equals(task.id) && WorkshopTaskProgress.shows(task)) {
                active = active == null ? task : WorkshopTasks.preferDisplayTask(active, task, direct);
            }
        }
        WallpaperBakeState bake = WorkshopTaskProgress.showsBake(activeBakeState)
                && id.equals(activeBakeState.getSourceId()) ? activeBakeState : null;
        boolean preferBake = bake != null && (active == null || !WorkshopService.running(active));
        if (active == null && !preferBake) {
            if (progressOverlay != null) {
                progressOverlay.stopAnimation();
                if (progressOverlay.getParent() instanceof ViewGroup parent) {
                    parent.removeView(progressOverlay);
                }
            }
            return;
        }
        if (progressOverlay == null) progressOverlay = new WorkshopTaskProgress(this);
        if (progressOverlay.getParent() != previewFrame) {
            if (progressOverlay.getParent() instanceof ViewGroup old) old.removeView(progressOverlay);
            progressOverlay.setScaleX(1f);
            progressOverlay.setScaleY(1f);
            progressOverlay.setTranslationX(0f);
            progressOverlay.setTranslationY(0f);
            previewFrame.addView(progressOverlay, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        }
        if (preferBake) progressOverlay.renderBake(bake);
        else progressOverlay.render(active);
    }

    private void schedulePreview() {
        if (previewMotion != null) previewMotion.schedule();
    }

    private void updatePreview() {
        if (isDestroyed() || detailPreview == null) return;
        boolean visible = previewActive && detailPreview.getLocalVisibleRect(visibleTile);
        if (!visible) images.cancel(detailPreview);
        else if (resumeDetailPreview != null && images.needsPreview(detailPreview)) resumeDetailPreview.run();
        WorkshopImages.setPlaying(detailPreview, previewActive && !previewMotion.scrolling() && visible);
    }

    private void loadDetails() {
        if (pending != null) pending.cancel(true);
        if (commentRequest != null) commentRequest.cancel(true);
        if (sceneResolveRequest != null) sceneResolveRequest.cancel(true);
        if (detailAuthor != null) { detailAuthor.close(); detailAuthor = null; }
        if (detailPreview != null) {
            images.discardTile(detailPreview);
            WorkshopImages.setPlaying(detailPreview, false);
        }
        if (progressOverlay != null) progressOverlay.stopAnimation();
        progressOverlay = null;
        body.removeAllViews();
        int token = ++request;
        commentGeneration++;
        downloadRequested = false;
        metadataFailed = false;
        subscriptionTouched = false;
        localPreviewFinished = false;
        loadedLoggedIn = !directMode() && runtime.core.loggedIn();
        loadedAccount = loadedLoggedIn ? runtime.core.account() : "";
        requestedPreview = "";
        requestedAnimated = "";
        subscribed = null;
        item = null;
        boolean fromDownload = isDownloadedDetail();
        ImageView image = new ImageView(this);
        detailPreview = image;
        resumeDetailPreview = null;
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        previewFrame = wallpaperPreview(body, image);
        TextView previewStatus = new TextView(this);
        previewStatus.setGravity(Gravity.CENTER);
        previewStatus.setText(AppLocale.tr("正在加载预览…", "Loading preview…"));
        previewFrame.addView(previewStatus, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        updateTaskProgress();
        Runnable previewReady = () -> {
            if (isDestroyed()) return;
            if (token != request) { schedulePreview(); return; }
            if (image.getDrawable() == null) previewStatus.setText(AppLocale.tr("暂无可用预览", "No preview available"));
            else previewStatus.setVisibility(View.GONE);
            schedulePreview();
        };
        String cachedPreview = getIntent().getStringExtra("preview");
        String animatedPreview = getIntent().getStringExtra("animatedPreview");
        Runnable loadCachedPreview = cachedPreview == null || cachedPreview.isEmpty() ? null
                : () -> {
                    requestedPreview = cachedPreview;
                    requestedAnimated = animatedPreview == null || animatedPreview.isEmpty() ? cachedPreview : animatedPreview;
                    images.loadPreview(this, image, requestedAnimated, cachedPreview, previewReady);
                };
        if (fromDownload) {
            resumeDetailPreview = () -> images.loadDownloadedPreview(this, image, id, () -> {
                if (token == request) {
                    localPreviewFinished = true;
                    if (image.getDrawable() == null) {
                        WorkshopItem loaded = item;
                        if (hasOnlinePreview(loaded)) {
                            String nextPreview = loaded.preview == null ? "" : loaded.preview;
                            String nextAnimated = loaded.animatedPreview == null || loaded.animatedPreview.isEmpty()
                                    ? nextPreview : loaded.animatedPreview;
                            resumeDetailPreview = () -> {
                                requestedPreview = nextPreview;
                                requestedAnimated = nextAnimated;
                                images.loadPreview(this, image, loaded.animatedPreview, loaded.preview, previewReady);
                            };
                        } else {
                            resumeDetailPreview = loadCachedPreview;
                        }
                        if (resumeDetailPreview != null) {
                            images.resetRetry(image);
                            schedulePreview();
                            return;
                        }
                    }
                }
                previewReady.run();
            });
        } else if (loadCachedPreview != null) {
            resumeDetailPreview = loadCachedPreview;
        }
        schedulePreview();
        String title = getIntent().getStringExtra("title");
        String localMetadata = fromDownload ? getIntent().getStringExtra("metadata") : "";
        TextView name = text(body, title == null || title.isBlank()
                ? AppLocale.tr("壁纸详情", "Wallpaper Details") : title, 22);
        LinearLayout actionRow = new LinearLayout(this);
        body.addView(actionRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        detailButton(actionRow, AppLocale.tr("下载壁纸", "Download Wallpaper"), view -> {
            if (item != null) chooseDownload(item);
            else if (!runtime.core.loggedIn() && !directMode()) {
                toast(SteamCore.accountRequiredMessage());
                openSteamLogin();
            } else if (metadataFailed) {
                loadDetails();
            } else {
                downloadRequested = true;
                toast(AppLocale.tr("正在获取壁纸类型…", "Fetching wallpaper type…"));
            }
        });
        MiuixButton subscription = detailButton(actionRow, subscriptionLabel(), view -> {
            subscriptionTouched = true;
            setSubscribed((MiuixButton) view);
        });
        subscription.setVisibility(directMode() ? View.GONE : View.VISIBLE);
        detailButton(actionRow, AppLocale.tr("在 Steam 页面查看", "View on Steam"), view -> openSteamPage(id));
        TextView metadata = text(body, localMetadata == null ? "" : localMetadata, 14);
        AuthorSection author = new AuthorSection(this, images, body);
        detailAuthor = author;
        TextView description = text(body, "", 14);
        description.setVisibility(View.GONE);
        LinearLayout options = new LinearLayout(this);
        options.setOrientation(LinearLayout.VERTICAL);
        body.addView(options);
        text(options, AppLocale.tr("正在加载详情…", "Loading details…"), 14);
        File packageFile = WorkshopTasks.packaged(this, id);
        detailSend = button(body, AppLocale.tr("发送这张壁纸到官方 App", "Send to Official App"),
                view -> PackageSender.choose(this, packageFile));
        detailSend.setVisibility(View.GONE);
        refreshDetailSend();
        if (isDownloadedDetail()) {
            LinearLayout sceneRow = new LinearLayout(this);
            sceneRow.setOrientation(LinearLayout.HORIZONTAL);
            sceneRow.setVisibility(View.GONE);
            body.addView(sceneRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            final android.content.Context appCtx = getApplicationContext();
            sceneResolveRequest = runtime.disk.submit(() -> {
                MirageSceneEntry.Target target = MirageSceneEntry.resolve(appCtx, id);
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request || target == null) return;
                    String sourcePath = target.file().getAbsolutePath();
                    detailButton(sceneRow, AppLocale.tr("实时预览", "Live Preview"), view -> {
                        String currentTitle = item != null && item.title != null && !item.title.isEmpty()
                                ? item.title : name.getText().toString();
                        ScenePreviewActivity.launch(
                                this,
                                target.type(),
                                sourcePath,
                                target.offset(),
                                target.length(),
                                id,
                                currentTitle);
                    });
                    sceneRow.setVisibility(View.VISIBLE);
                });
            });
        }
        LinearLayout comments = detailCard(body);
        text(comments, AppLocale.tr("正在读取评论…", "Loading comments…"), 14);
        scroll.post(() -> { if (token == request) scroll.scrollTo(0, 0); });
        final java.util.function.Consumer<WorkshopItem> bindLoadedItem = loaded -> {
            item = loaded;
            name.setText(loaded.title);
            metadata.setText(detailMetadata(loaded));
            String nextPreview = loaded.preview == null ? "" : loaded.preview;
            String nextAnimated = loaded.animatedPreview == null || loaded.animatedPreview.isEmpty()
                    ? nextPreview : loaded.animatedPreview;
            boolean onlinePreviewChanged = !nextPreview.equals(requestedPreview) || !nextAnimated.equals(requestedAnimated);
            if ((!fromDownload && hasOnlinePreview(loaded) && (onlinePreviewChanged || resumeDetailPreview == null))
                    || (fromDownload && localPreviewFinished && image.getDrawable() == null && hasOnlinePreview(loaded)
                        && (onlinePreviewChanged || resumeDetailPreview == null))) {
                resumeDetailPreview = () -> {
                    requestedPreview = nextPreview;
                    requestedAnimated = nextAnimated;
                    images.loadPreview(this, image, loaded.animatedPreview, loaded.preview, previewReady);
                };
                images.resetRetry(image);
                if (previewActive && image.getDrawable() == null
                        && image.getLocalVisibleRect(visibleTile)) resumeDetailPreview.run();
            }
            schedulePreview();
            author.show(id, loaded.creatorSteamId);
            showDescription(description, loaded.description);
            options.removeAllViews();
            loadComments(loaded, token, comments, 0);
            if (downloadRequested && previewActive) chooseDownload(loaded);
        };
        if (model != null && model.matches(id, loadedLoggedIn, loadedAccount)) {
            subscribed = model.subscribed;
            subscription.setText(subscriptionLabel());
            bindLoadedItem.accept(model.item);
            return;
        }
        pending = runtime.requests.submit(() -> {
            try {
                WorkshopItem loaded = runtime.core.details(id);
                boolean checkSubscription = !directMode() && runtime.core.loggedIn();
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request) return;
                    if (model != null) {
                        model.itemId = id;
                        model.item = loaded;
                        model.loggedIn = loadedLoggedIn;
                        model.account = loadedAccount;
                    }
                    bindLoadedItem.accept(loaded);
                });
                if (checkSubscription) {
                    Boolean state;
                    try { state = runtime.core.subscriptionStates(Collections.singletonList(id)).get(id); }
                    catch (Exception ignored) { state = null; }
                    Boolean result = state;
                    runOnUiThread(() -> {
                        if (isDestroyed() || directMode() || token != request || subscriptionTouched) return;
                        if (result != null) {
                            subscribed = result;
                            if (model != null && id.equals(model.itemId)) model.subscribed = result;
                        }
                        subscription.setText(subscriptionLabel());
                    });
                }
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request) return;
                    metadataFailed = true;
                    options.removeAllViews();
                    author.show(id, "");
                    if (!fromDownload) previewReady.run();
                    comments.removeAllViews();
                    text(comments, AppLocale.tr("暂时无法读取评论", "Unable to load comments right now"), 14);
                    text(options, AppLocale.tr("无法加载作品详情", "Unable to load item details"), 14);
                    button(options, AppLocale.tr("重试", "Retry"), view -> {
                        if (model != null) model.clearCache();
                        loadDetails();
                    });
                });
            }
        });
    }

    private static boolean hasOnlinePreview(WorkshopItem item) {
        return item != null && (!item.animatedPreview.isEmpty() || !item.preview.isEmpty());
    }

    private String detailMetadata(WorkshopItem item) {
        return getString(R.string.workshop_detail, item.id) + "\n" + WallpaperFilters.label(item.type) + " · "
                + WallpaperFilters.ratingLabel(item.rating) + " · " + Formatter.formatFileSize(this, item.size);
    }

    private void showDescription(TextView view, String description) {
        view.setText(description.length() > 3000 ? description.substring(0, 3000) + "…" : description);
        view.setVisibility(description.isBlank() ? View.GONE : View.VISIBLE);
    }

    private void loadComments(WorkshopItem item, int token, LinearLayout section, int start) {
        if (commentRequest != null) commentRequest.cancel(true);
        int generation = ++commentGeneration;
        section.removeAllViews();
        text(section, AppLocale.tr("正在读取评论…", "Loading comments…"), 14);
        commentRequest = runtime.requests.submit(() -> {
            try {
                var result = runtime.core.comments(item.id, item.creatorSteamId, start, COMMENT_PAGE_SIZE);
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request || generation != commentGeneration) return;
                    section.removeAllViews();
                    LinearLayout titleRow = new LinearLayout(this);
                    titleRow.setGravity(Gravity.CENTER_VERTICAL);
                    section.addView(titleRow);
                    text(titleRow, getString(R.string.workshop_comment_count, result.total), 14)
                            .setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
                    MiuixButton refreshAgain = button(titleRow, AppLocale.tr("刷新", "Refresh"),
                            view -> loadComments(item, token, section, start));
                    refreshAgain.setLayoutParams(new LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)));
                    if (result.comments.isEmpty()) text(section, AppLocale.tr("暂无评论", "No comments yet"), 13);
                    for (var comment : result.comments) {
                        LinearLayout row = new LinearLayout(this);
                        row.setOrientation(LinearLayout.VERTICAL);
                        row.setPadding(0, dp(5), 0, dp(5));
                        String created = comment.timestamp > 0
                                ? DateFormat.format("yyyy-MM-dd", comment.timestamp * 1000).toString() : "";
                        String likesLabel = comment.upvotes <= 0 ? ""
                                : comment.upvotes == 1
                                ? AppLocale.tr(" · 1 赞", " · 1 like")
                                : AppLocale.trf(" · %d 赞", " · %d likes", comment.upvotes);
                        text(row, comment.authorName + (created.isEmpty() ? "" : " · " + created) + likesLabel, 12)
                                .setTextColor(getColor(R.color.mirage_muted));
                        text(row, comment.hidden ? AppLocale.tr("该评论已隐藏", "Comment hidden") : comment.text, 14);
                        section.addView(row);
                        View divider = new View(this);
                        divider.setBackgroundColor(getColor(R.color.mirage_divider));
                        section.addView(divider, new LinearLayout.LayoutParams(MATCH_PARENT, dp(1)));
                    }
                    boolean hasPrevious = result.start > 0;
                    boolean hasNext = result.nextStart() > result.start && result.nextStart() < result.total;
                    if (hasPrevious || hasNext) {
                        var navigation = new MiuixPagination(this,
                                () -> loadComments(item, token, section, result.previousStart(COMMENT_PAGE_SIZE)),
                                () -> loadComments(item, token, section, result.nextStart()));
                        int from = result.comments.isEmpty() ? 0 : result.start + 1;
                        int to = result.start + result.comments.size();
                        navigation.setSummary(from + "–" + to + " / " + result.total);
                        navigation.setAvailablePages(hasPrevious, hasNext);
                        section.addView(navigation, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                    }
                    if (!directMode()) {
                        if (runtime.core.loggedIn() || runtime.hasSavedLogin())
                            button(section, AppLocale.tr("发表评论", "Post Comment"),
                                    view -> composeComment(item, token, section));
                        else button(section, AppLocale.tr("登录 Steam 后发表评论", "Sign in to Steam to Comment"),
                                view -> openSteamLogin());
                    }
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request || generation != commentGeneration) return;
                    section.removeAllViews();
                    text(section, AppLocale.tr("评论加载失败", "Failed to load comments"), 13);
                    button(section, AppLocale.tr("重试", "Retry"), view -> loadComments(item, token, section, start));
                });
            }
        });
    }

    private void composeComment(WorkshopItem item, int token, LinearLayout section) {
        if (!requireSteamMode()) return;
        if (activeDialog != null && activeDialog.isShowing()) return;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        MiuixInput draft = input(form, AppLocale.tr("评论", "Comment"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        draft.setMaxLength(8000);
        if (model != null && !model.commentDraft.isEmpty()) {
            draft.setText(model.commentDraft);
        }
        draft.setTextChanged(() -> {
            if (model != null) model.commentDraft = draft.getText();
        });
        MiuixDialog dialog = new MiuixDialog(this)
                .title(AppLocale.tr("发表评论", "Post Comment"))
                .content(form)
                .negative(AppLocale.tr("关闭", "Close"), null);
        activeDialog = dialog;
        dialog.setOnDismissListener(d -> { if (activeDialog == dialog) activeDialog = null; });
        dialog.submit(AppLocale.tr("发布", "Post"), () -> {
            if (!requireSteamMode()) { dialog.dismiss(); return; }
            String value = draft.getText().trim();
            if (value.isEmpty()) { draft.setError(AppLocale.tr("请输入评论", "Please enter a comment")); return; }
            dialog.setPositiveEnabled(false);
            draft.setEnabled(false);
            dialog.setCancelable(false);
            dialog.setNegativeEnabled(false);
            if (postCommentRequest != null) postCommentRequest.cancel(true);
            postCommentRequest = runtime.requests.submit(() -> {
                try {
                    runtime.core.postComment(item.id, item.creatorSteamId, value);
                    runOnUiThread(() -> {
                        if (isDestroyed()) return;
                        if (model != null) model.commentDraft = "";
                        dialog.dismiss();
                        if (token == request) loadComments(item, token, section, 0);
                        toast(AppLocale.tr("评论已发布", "Comment posted"));
                    });
                } catch (Exception error) {
                    runOnUiThread(() -> {
                        if (isDestroyed() || !dialog.isShowing()) return;
                        dialog.setPositiveEnabled(true);
                        draft.setEnabled(true);
                        dialog.setCancelable(true);
                        dialog.setNegativeEnabled(true);
                        draft.setError(AppLocale.tr(
                                "Steam 未确认发布，请刷新评论后再试",
                                "Steam didn't confirm the post; refresh comments and try again"));
                    });
                }
            });
        }).show();
    }

    private String subscriptionLabel() {
        return Boolean.TRUE.equals(subscribed)
                ? AppLocale.tr("取消订阅", "Unsubscribe")
                : AppLocale.tr("订阅此作品", "Subscribe");
    }

    private void setSubscribed(MiuixButton button) {
        if (!requireSteamMode()) return;
        if (!runtime.core.loggedIn()) {
            toast(SteamCore.accountRequiredMessage());
            openSteamLogin();
            return;
        }
        boolean value = !Boolean.TRUE.equals(subscribed);
        final int token = request;
        button.setEnabled(false);
        if (subscribeRequest != null) subscribeRequest.cancel(true);
        subscribeRequest = runtime.requests.submit(() -> {
            try {
                runtime.core.setSubscribed(id, value);
                subscriptionVersion.incrementAndGet();
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request) return;
                    toast(value ? AppLocale.tr("已订阅", "Subscribed") : AppLocale.tr("已取消订阅", "Unsubscribed"));
                    subscribed = value;
                    if (model != null && id.equals(model.itemId)) model.subscribed = value;
                    button.setEnabled(true);
                    button.setText(subscriptionLabel());
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || token != request) return;
                    button.setEnabled(true);
                    toast(value
                            ? AppLocale.tr("订阅失败，请检查 Steam 登录状态", "Failed to subscribe; check your Steam sign-in")
                            : AppLocale.tr("取消订阅失败，请重试", "Failed to unsubscribe; please retry"));
                });
            }
        });
    }

    private void chooseDownload(WorkshopItem item) {
        WorkshopTasks.Job job = new WorkshopTasks.Job();
        job.id = item.id;
        job.title = item.title;
        job.preview = item.preview;
        job.rating = item.rating;
        if (!WallpaperFilters.canConvert(item.type)) {
            job.downloadOnly = true;
            startJob(job);
            return;
        }
        if (activeDialog != null && activeDialog.isShowing()) return;
        MiuixDialog dialog = new MiuixDialog(this).title(AppLocale.tr("下载方式", "Download Method"))
                .items(new String[]{
                        AppLocale.tr("仅下载", "Download only"),
                        AppLocale.tr("下载并转换为 MPKG", "Download and convert to MPKG")
                }, option -> {
                    job.downloadOnly = option == 0;
                    if (!job.downloadOnly && "scene".equalsIgnoreCase(item.type)) {
                        SceneProfileDetector.Hint hint = SceneProfileDetector.detectFromTags(item.tags);
                        android.graphics.Bitmap initialBitmap = null;
                        if (detailPreview != null
                                && detailPreview.getDrawable() instanceof android.graphics.drawable.BitmapDrawable bd
                                && bd.getBitmap() != null && !bd.getBitmap().isRecycled()) {
                            initialBitmap = bd.getBitmap();
                        }
                        BakeDialogPrefs.AlignmentSource alignSource = new BakeDialogPrefs.AlignmentSource(
                                item.id, null, item.preview, hint.contentAspect(), initialBitmap);
                        SceneExportDialog.show(this, AppLocale.tr("下载并转换", "Download & Convert"), hint, alignSource,
                                options -> { job.sceneOptions = options; startJob(job); });
                    } else startJob(job);
                }).negative(AppLocale.tr("取消", "Cancel"), null);
        activeDialog = dialog;
        dialog.setOnDismissListener(d -> { if (activeDialog == dialog) activeDialog = null; });
        dialog.show();
    }

    private void startJob(WorkshopTasks.Job job) {
        job.directDownload = directMode();
        if (job.directDownload && !new DirectWorkshop(this).enabled()) {
            toast(DirectWorkshop.available()
                    ? AppLocale.tr("请在设置中激活免登录下载", "Activate sign-in-free downloads in Settings")
                    : DirectWorkshop.unconfiguredMessage());
            openDirectWorkshop();
            return;
        }
        if (!job.localConversion && !job.directDownload && !runtime.core.loggedIn()) {
            toast(SteamCore.accountRequiredMessage());
            openSteamLogin();
            return;
        }
        AuthorSection.rememberDownload(this, job.id);
        startWorkshopJob(job);
    }
}
