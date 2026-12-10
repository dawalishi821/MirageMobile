package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.graphics.Typeface;
import android.text.InputType;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import cn.mirage.steam.SteamCore;
import cn.mirage.steam.WorkshopItem;

import java.util.Collections;
import java.util.concurrent.Future;

/**
 * Reusable controller that loads and renders full Steam Workshop metadata, subscription actions,
 * tags, full description, and paginated/postable comments inside tablet inspector panes.
 */
final class WorkshopRemoteDetailsController {
    private static final int COMMENT_PAGE_SIZE = 12;
    private static final int MAX_DESCRIPTION_LENGTH = 3000;

    interface Callbacks {
        void onItemLoaded(WorkshopItem item);
        void onSubscriptionChanged(String itemId, boolean subscribed);
    }

    private final SimpleScreen screen;
    private final SteamRuntime runtime;
    private final Callbacks callbacks;

    @Nullable private final MiuixButton subscriptionButton;
    @Nullable private final WallpaperTileViews.WrapFlowLayout tagsFlow;
    private final TextView descriptionView;
    private final LinearLayout statusBox;
    private final LinearLayout commentsCard;

    private String currentId = "";
    private WorkshopItem loadedItem;
    private Boolean subscribed;
    private boolean subscriptionTouched;
    private boolean metadataFailed;
    private boolean loadedLoggedIn;
    private String loadedAccount = "";
    private String commentDraft = "";
    private int requestGen;
    private int commentGen;
    private Future<?> detailsRequest;
    private Future<?> commentRequest;
    private Future<?> postCommentRequest;
    private Future<?> subscribeRequest;
    private MiuixDialog activeDialog;

    WorkshopRemoteDetailsController(
            SimpleScreen screen,
            LinearLayout parent,
            @Nullable MiuixButton externalSubscriptionButton,
            @Nullable WallpaperTileViews.WrapFlowLayout externalTagsFlow,
            boolean includeActionRow,
            @Nullable Callbacks callbacks) {
        this.screen = screen;
        this.runtime = SteamRuntime.get(screen);
        this.callbacks = callbacks;

        if (externalSubscriptionButton != null) {
            this.subscriptionButton = externalSubscriptionButton;
        } else if (includeActionRow) {
            LinearLayout actionRow = new LinearLayout(screen);
            actionRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            rowLp.topMargin = screen.dp(MirageSpace.S);
            parent.addView(actionRow, rowLp);

            MiuixButton subBtn = new MiuixButton(screen, subscriptionLabel(), v -> onSubscriptionClicked());
            subBtn.setCompact(true);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
            subLp.setMarginEnd(screen.dp(4));
            actionRow.addView(subBtn, subLp);
            this.subscriptionButton = subBtn;

            MiuixButton steamBtn = new MiuixButton(
                    screen,
                    AppLocale.tr("在 Steam 页面查看", "View on Steam"),
                    v -> {
                        if (!currentId.isEmpty()) {
                            screen.openSteamPage(currentId);
                        }
                    });
            steamBtn.setCompact(true);
            LinearLayout.LayoutParams steamLp = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
            steamLp.setMarginStart(screen.dp(4));
            actionRow.addView(steamBtn, steamLp);
        } else {
            this.subscriptionButton = null;
        }

        if (externalTagsFlow != null) {
            this.tagsFlow = externalTagsFlow;
        } else {
            WallpaperTileViews.WrapFlowLayout tags =
                    new WallpaperTileViews.WrapFlowLayout(screen, screen.dp(5), screen.dp(5), false);
            tags.setVisibility(View.GONE);
            LinearLayout.LayoutParams tagsLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            tagsLp.topMargin = screen.dp(MirageSpace.S);
            parent.addView(tags, tagsLp);
            this.tagsFlow = tags;
        }

        descriptionView = new TextView(screen);
        descriptionView.setTextSize(MirageType.FOOTNOTE);
        descriptionView.setTextColor(screen.getColor(R.color.mirage_text));
        descriptionView.setLineSpacing(screen.dp(3), 1f);
        descriptionView.setPadding(screen.dp(4), screen.dp(8), screen.dp(4), screen.dp(6));
        descriptionView.setTextIsSelectable(true);
        descriptionView.setVisibility(View.GONE);
        parent.addView(descriptionView, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        statusBox = new LinearLayout(screen);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        statusBox.setVisibility(View.GONE);
        parent.addView(statusBox, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        commentsCard = screen.detailCard(parent);
        LinearLayout.LayoutParams cardLp = (LinearLayout.LayoutParams) commentsCard.getLayoutParams();
        cardLp.setMargins(0, screen.dp(MirageSpace.S), 0, screen.dp(MirageSpace.S));
        commentsCard.setLayoutParams(cardLp);
        commentsCard.setVisibility(View.GONE);

        updateSubscriptionButtonState();
    }

    void load(String itemId, @Nullable WorkshopItem initialHint) {
        if (itemId == null || itemId.isEmpty()) {
            reset();
            return;
        }
        try {
            SteamCore.parseId(itemId);
        } catch (IllegalArgumentException invalid) {
            reset();
            return;
        }
        cancelRequests();
        dismissActiveDialog();
        currentId = itemId;
        loadedItem = null;
        subscribed = null;
        subscriptionTouched = false;
        metadataFailed = false;
        commentDraft = "";
        loadedLoggedIn = !screen.directMode() && runtime.core.loggedIn();
        loadedAccount = loadedLoggedIn ? runtime.core.account() : "";
        final int token = ++requestGen;
        commentGen++;

        updateSubscriptionButtonState();
        if (initialHint != null) {
            bindTags(initialHint);
            renderDescription(initialHint.description);
        } else {
            if (tagsFlow != null) {
                tagsFlow.removeAllViews();
                tagsFlow.setVisibility(View.GONE);
            }
            descriptionView.setVisibility(View.GONE);
        }

        statusBox.removeAllViews();
        screen.text(statusBox, AppLocale.tr("正在加载详情…", "Loading details…"), MirageType.FOOTNOTE)
                .setTextColor(screen.getColor(R.color.mirage_muted));
        statusBox.setVisibility(View.VISIBLE);

        commentsCard.removeAllViews();
        screen.text(commentsCard, AppLocale.tr("正在读取评论…", "Loading comments…"), MirageType.FOOTNOTE)
                .setTextColor(screen.getColor(R.color.mirage_muted));
        commentsCard.setVisibility(View.VISIBLE);

        detailsRequest = runtime.requests.submit(() -> {
            try {
                WorkshopItem loaded = runtime.core.details(itemId);
                boolean checkSubscription = !screen.directMode() && runtime.core.loggedIn();
                screen.runOnUiThread(() -> {
                    if (screen.isDestroyed() || token != requestGen) {
                        return;
                    }
                    loadedItem = loaded;
                    statusBox.removeAllViews();
                    statusBox.setVisibility(View.GONE);
                    bindTags(loaded);
                    renderDescription(loaded.description);
                    if (callbacks != null) {
                        callbacks.onItemLoaded(loaded);
                    }
                    loadComments(loaded, token, 0);
                });
                if (checkSubscription) {
                    Boolean state;
                    try {
                        state = runtime.core.subscriptionStates(Collections.singletonList(itemId)).get(itemId);
                    } catch (Exception ignored) {
                        // Optional subscription probe; user can still toggle manually.
                        state = null;
                    }
                    final Boolean result = state;
                    screen.runOnUiThread(() -> {
                        if (screen.isDestroyed() || screen.directMode()
                                || token != requestGen || subscriptionTouched) {
                            return;
                        }
                        if (result != null) {
                            subscribed = result;
                        }
                        updateSubscriptionButtonState();
                    });
                }
            } catch (Exception error) {
                screen.runOnUiThread(() -> {
                    if (screen.isDestroyed() || token != requestGen) {
                        return;
                    }
                    metadataFailed = true;
                    statusBox.removeAllViews();
                    screen.text(statusBox, AppLocale.tr("无法加载作品详情", "Unable to load item details"),
                            MirageType.FOOTNOTE).setTextColor(screen.getColor(R.color.mirage_muted));
                    MiuixButton retry = screen.button(statusBox, AppLocale.tr("重试", "Retry"),
                            v -> load(itemId, initialHint));
                    retry.setCompact(true);
                    statusBox.setVisibility(View.VISIBLE);

                    commentsCard.removeAllViews();
                    screen.text(commentsCard, AppLocale.tr("暂时无法读取评论", "Unable to load comments right now"),
                            MirageType.FOOTNOTE).setTextColor(screen.getColor(R.color.mirage_muted));
                });
            }
        });
    }

    void onSteamStatusChanged() {
        if (currentId.isEmpty() || screen.isDestroyed() || screen.directMode()) {
            return;
        }
        boolean loggedIn = runtime.core.loggedIn();
        String currentAccount = loggedIn ? runtime.core.account() : "";
        boolean accountChanged = loggedIn != loadedLoggedIn
                || (loggedIn && !currentAccount.equals(loadedAccount));
        if (accountChanged || (metadataFailed && loadedItem == null && loggedIn)) {
            load(currentId, loadedItem);
        }
    }

    void onDownloadModeChanged() {
        if (currentId.isEmpty() || screen.isDestroyed()) {
            return;
        }
        updateSubscriptionButtonState();
        load(currentId, loadedItem);
    }

    void reset() {
        cancelRequests();
        dismissActiveDialog();
        requestGen++;
        commentGen++;
        currentId = "";
        loadedItem = null;
        subscribed = null;
        subscriptionTouched = false;
        metadataFailed = false;
        commentDraft = "";
        if (tagsFlow != null) {
            tagsFlow.removeAllViews();
            tagsFlow.setVisibility(View.GONE);
        }
        descriptionView.setVisibility(View.GONE);
        statusBox.removeAllViews();
        statusBox.setVisibility(View.GONE);
        commentsCard.removeAllViews();
        commentsCard.setVisibility(View.GONE);
        updateSubscriptionButtonState();
    }

    void close() {
        reset();
    }

    private void cancelRequests() {
        if (detailsRequest != null) {
            detailsRequest.cancel(true);
            detailsRequest = null;
        }
        if (commentRequest != null) {
            commentRequest.cancel(true);
            commentRequest = null;
        }
        if (postCommentRequest != null) {
            postCommentRequest.cancel(true);
            postCommentRequest = null;
        }
        if (subscribeRequest != null) {
            subscribeRequest.cancel(true);
            subscribeRequest = null;
        }
    }

    private void dismissActiveDialog() {
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
    }

    private void bindTags(WorkshopItem item) {
        if (tagsFlow == null) {
            return;
        }
        int shown = WallpaperTileViews.populateTagPills(screen, tagsFlow, item.tags, 12, 8, 3);
        tagsFlow.setVisibility(shown > 0 ? View.VISIBLE : View.GONE);
    }

    private void renderDescription(@Nullable String raw) {
        String cleaned = WorkshopInspectorPane.stripBbCode(raw);
        if (cleaned.isEmpty()) {
            descriptionView.setVisibility(View.GONE);
            return;
        }
        if (cleaned.length() > MAX_DESCRIPTION_LENGTH) {
            cleaned = cleaned.substring(0, MAX_DESCRIPTION_LENGTH) + "…";
        }
        descriptionView.setText(cleaned);
        descriptionView.setVisibility(View.VISIBLE);
    }

    private String subscriptionLabel() {
        return Boolean.TRUE.equals(subscribed)
                ? AppLocale.tr("取消订阅", "Unsubscribe")
                : AppLocale.tr("订阅此作品", "Subscribe");
    }

    private void updateSubscriptionButtonState() {
        if (subscriptionButton == null) {
            return;
        }
        subscriptionButton.setVisibility(screen.directMode() ? View.GONE : View.VISIBLE);
        subscriptionButton.setText(subscriptionLabel());
    }

    void onSubscriptionClicked() {
        if (currentId.isEmpty() || !screen.requireSteamMode()) {
            return;
        }
        if (!runtime.core.loggedIn()) {
            screen.toast(SteamCore.accountRequiredMessage());
            screen.openSteamLogin();
            return;
        }
        subscriptionTouched = true;
        final String targetId = currentId;
        final boolean targetValue = !Boolean.TRUE.equals(subscribed);
        final int token = requestGen;
        if (subscriptionButton != null) {
            subscriptionButton.setEnabled(false);
        }
        if (subscribeRequest != null) {
            subscribeRequest.cancel(true);
        }
        subscribeRequest = runtime.requests.submit(() -> {
            try {
                runtime.core.setSubscribed(targetId, targetValue);
                WorkshopWallpaperDetailsActivity.bumpSubscriptionVersion();
                screen.runOnUiThread(() -> {
                    if (screen.isDestroyed() || token != requestGen) {
                        return;
                    }
                    subscribed = targetValue;
                    if (subscriptionButton != null) {
                        subscriptionButton.setEnabled(true);
                        subscriptionButton.setText(subscriptionLabel());
                    }
                    screen.toast(targetValue
                            ? AppLocale.tr("已订阅", "Subscribed")
                            : AppLocale.tr("已取消订阅", "Unsubscribed"));
                    if (callbacks != null) {
                        callbacks.onSubscriptionChanged(targetId, targetValue);
                    }
                });
            } catch (Exception error) {
                screen.runOnUiThread(() -> {
                    if (screen.isDestroyed() || token != requestGen) {
                        return;
                    }
                    if (subscriptionButton != null) {
                        subscriptionButton.setEnabled(true);
                    }
                    screen.toast(targetValue
                            ? AppLocale.tr("订阅失败，请检查 Steam 登录状态", "Failed to subscribe; check your Steam sign-in")
                            : AppLocale.tr("取消订阅失败，请重试", "Failed to unsubscribe; please retry"));
                });
            }
        });
    }

    private void loadComments(WorkshopItem item, int token, int start) {
        if (commentRequest != null) {
            commentRequest.cancel(true);
        }
        final int generation = ++commentGen;
        commentsCard.removeAllViews();
        screen.text(commentsCard, AppLocale.tr("正在读取评论…", "Loading comments…"), MirageType.FOOTNOTE)
                .setTextColor(screen.getColor(R.color.mirage_muted));
        commentsCard.setVisibility(View.VISIBLE);
        commentRequest = runtime.requests.submit(() -> {
            try {
                var result = runtime.core.comments(item.id, item.creatorSteamId, start, COMMENT_PAGE_SIZE);
                screen.runOnUiThread(() -> {
                    if (screen.isDestroyed() || token != requestGen || generation != commentGen) {
                        return;
                    }
                    commentsCard.removeAllViews();
                    LinearLayout titleRow = new LinearLayout(screen);
                    titleRow.setGravity(Gravity.CENTER_VERTICAL);
                    commentsCard.addView(titleRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                    TextView countLabel = screen.text(
                            titleRow,
                            screen.getResources().getQuantityString(
                                    R.plurals.workshop_comment_count, result.total, result.total),
                            MirageType.SUBHEAD);
                    countLabel.setTypeface(null, Typeface.BOLD);
                    countLabel.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
                    MiuixButton refreshBtn = screen.button(titleRow, AppLocale.tr("刷新", "Refresh"),
                            v -> loadComments(item, token, start));
                    refreshBtn.setCompact(true);
                    refreshBtn.setLayoutParams(new LinearLayout.LayoutParams(WRAP_CONTENT, screen.dp(40)));

                    if (result.comments.isEmpty()) {
                        TextView empty = screen.text(
                                commentsCard, AppLocale.tr("暂无评论", "No comments yet"), MirageType.FOOTNOTE);
                        empty.setTextColor(screen.getColor(R.color.mirage_muted));
                    }
                    for (var comment : result.comments) {
                        LinearLayout row = new LinearLayout(screen);
                        row.setOrientation(LinearLayout.VERTICAL);
                        row.setPadding(0, screen.dp(5), 0, screen.dp(5));
                        String created = comment.timestamp > 0
                                ? DateFormat.format("yyyy-MM-dd", comment.timestamp * 1000).toString() : "";
                        String likesLabel = comment.upvotes <= 0 ? ""
                                : comment.upvotes == 1
                                        ? AppLocale.tr(" · 1 赞", " · 1 like")
                                        : AppLocale.trf(" · %d 赞", " · %d likes", comment.upvotes);
                        String meta = comment.authorName
                                + (created.isEmpty() ? "" : " · " + created) + likesLabel;
                        TextView metaView = screen.text(row, meta, MirageType.CAPTION);
                        metaView.setTextColor(screen.getColor(R.color.mirage_muted));
                        metaView.setPadding(screen.dp(6), screen.dp(2), screen.dp(6), screen.dp(2));
                        String bodyText = comment.hidden
                                ? AppLocale.tr("该评论已隐藏", "Comment hidden") : comment.text;
                        TextView bodyView = screen.text(row, bodyText, MirageType.FOOTNOTE);
                        bodyView.setPadding(screen.dp(6), screen.dp(2), screen.dp(6), screen.dp(4));
                        commentsCard.addView(row, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                        View divider = new View(screen);
                        divider.setBackgroundColor(screen.getColor(R.color.mirage_divider));
                        commentsCard.addView(divider, new LinearLayout.LayoutParams(MATCH_PARENT, screen.dp(1)));
                    }
                    boolean hasPrevious = result.start > 0;
                    boolean hasNext = result.nextStart() > result.start && result.nextStart() < result.total;
                    if (hasPrevious || hasNext) {
                        var navigation = new MiuixPagination(
                                screen,
                                () -> loadComments(item, token, result.previousStart(COMMENT_PAGE_SIZE)),
                                () -> loadComments(item, token, result.nextStart()));
                        int from = result.comments.isEmpty() ? 0 : result.start + 1;
                        int to = result.start + result.comments.size();
                        navigation.setSummary(from + "–" + to + " / " + result.total);
                        navigation.setAvailablePages(hasPrevious, hasNext);
                        commentsCard.addView(navigation, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
                    }
                    if (!screen.directMode()) {
                        if (runtime.core.loggedIn() || runtime.hasSavedLogin()) {
                            MiuixButton postBtn = screen.button(
                                    commentsCard,
                                    AppLocale.tr("发表评论", "Post Comment"),
                                    v -> composeComment(item, token));
                            postBtn.setCompact(true);
                        } else {
                            MiuixButton loginBtn = screen.button(
                                    commentsCard,
                                    AppLocale.tr("登录 Steam 后发表评论", "Sign in to Steam to Comment"),
                                    v -> screen.openSteamLogin());
                            loginBtn.setCompact(true);
                        }
                    }
                });
            } catch (Exception error) {
                screen.runOnUiThread(() -> {
                    if (screen.isDestroyed() || token != requestGen || generation != commentGen) {
                        return;
                    }
                    commentsCard.removeAllViews();
                    screen.text(commentsCard, AppLocale.tr("评论加载失败", "Failed to load comments"), MirageType.FOOTNOTE)
                            .setTextColor(screen.getColor(R.color.mirage_muted));
                    MiuixButton retry = screen.button(
                            commentsCard, AppLocale.tr("重试", "Retry"), v -> loadComments(item, token, start));
                    retry.setCompact(true);
                });
            }
        });
    }

    private void composeComment(WorkshopItem item, int token) {
        if (!screen.requireSteamMode()) {
            return;
        }
        if (activeDialog != null && activeDialog.isShowing()) {
            return;
        }
        LinearLayout form = new LinearLayout(screen);
        form.setOrientation(LinearLayout.VERTICAL);
        MiuixInput draft = screen.input(
                form, AppLocale.tr("评论", "Comment"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        draft.setMaxLength(8000);
        if (!commentDraft.isEmpty()) {
            draft.setText(commentDraft);
        }
        draft.setTextChanged(() -> commentDraft = draft.getText());
        MiuixDialog dialog = new MiuixDialog(screen)
                .title(AppLocale.tr("发表评论", "Post Comment"))
                .content(form)
                .negative(AppLocale.tr("关闭", "Close"), null);
        activeDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) {
                activeDialog = null;
            }
        });
        dialog.submit(AppLocale.tr("发布", "Post"), () -> {
            if (!screen.requireSteamMode()) {
                dialog.dismiss();
                return;
            }
            String value = draft.getText().trim();
            if (value.isEmpty()) {
                draft.setError(AppLocale.tr("请输入评论", "Please enter a comment"));
                return;
            }
            dialog.setPositiveEnabled(false);
            draft.setEnabled(false);
            dialog.setCancelable(false);
            dialog.setNegativeEnabled(false);
            if (postCommentRequest != null) {
                postCommentRequest.cancel(true);
            }
            postCommentRequest = runtime.requests.submit(() -> {
                try {
                    runtime.core.postComment(item.id, item.creatorSteamId, value);
                    screen.runOnUiThread(() -> {
                        if (screen.isDestroyed()) {
                            return;
                        }
                        commentDraft = "";
                        dialog.dismiss();
                        if (token == requestGen) {
                            loadComments(item, token, 0);
                        }
                        screen.toast(AppLocale.tr("评论已发布", "Comment posted"));
                    });
                } catch (Exception error) {
                    screen.runOnUiThread(() -> {
                        if (screen.isDestroyed() || !dialog.isShowing()) {
                            return;
                        }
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
}
