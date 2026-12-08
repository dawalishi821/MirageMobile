package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import cn.mirage.steam.WorkshopItem;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Persistent right-hand preview and quick-action inspector pane for wide tablets (>= 900dp),
 * allowing continuous grid browsing without full-screen navigation round trips.
 */
final class WorkshopInspectorPane {
    private static final Pattern BBCODE_TAG = Pattern.compile(
            "(?i)\\[/?(?:b|i|u|s|strike|spoiler|noparse|h[1-6]|url|img|code|quote|list|olist|\\*"
                    + "|table|tr|th|td|hr)(?:=[^\\]]*)?\\]");

    interface Callbacks {
        void onClose();
        void onOpenFullDetails(WorkshopItem item);
        void onDownload(WorkshopItem item);
        boolean isDownloaded(String itemId);
        @Nullable WorkshopTasks.Job activeTaskFor(String itemId);
    }

    private final SimpleScreen screen;
    private final WorkshopImages images;
    private final Callbacks callbacks;
    private final LinearLayout root;
    private final LinearLayout emptyState;
    private final ScrollView detailScroll;
    private final ImageView previewImage;
    private final TextView titleView;
    private final WallpaperTileViews.WrapFlowLayout pillsFlow;
    private final MiuixButton primaryButton;
    private final AuthorSection authorSection;
    private final WallpaperTileViews.WrapFlowLayout tagsFlow;
    private final TextView descriptionView;
    private WorkshopItem currentItem;
    private String lastPillsItemId;
    private boolean lastPillsDownloaded;
    private boolean previewActive;

    WorkshopInspectorPane(SimpleScreen screen, WorkshopImages images, Callbacks callbacks) {
        this.screen = screen;
        this.images = images;
        this.callbacks = callbacks;

        WallpaperTileViews.InspectorShell shell = WallpaperTileViews.buildInspectorShell(
                screen,
                AppLocale.tr("壁纸预览", "Preview Inspector"),
                AppLocale.tr("收起预览栏", "Collapse preview inspector"),
                AppLocale.tr("点击壁纸查看预览", "Select a wallpaper to inspect"),
                AppLocale.tr(
                        "点选左侧卡片即可在此查看详情并快速下载；再次点击同一张可展开完整详情与评论。",
                        "Tap any card on the left to inspect and download here; "
                                + "tap again for full details and comments."),
                callbacks::onClose);
        root = shell.root();
        emptyState = shell.emptyState();

        detailScroll = new ScrollView(screen);
        detailScroll.setFillViewport(true);
        detailScroll.setVisibility(View.GONE);
        LinearLayout detailBody = new LinearLayout(screen);
        detailBody.setOrientation(LinearLayout.VERTICAL);
        detailBody.setPadding(screen.dp(14), screen.dp(14), screen.dp(14), screen.dp(24));
        detailScroll.addView(detailBody, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        shell.contentFrame().addView(detailScroll, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        FrameLayout previewCard = new FrameLayout(screen);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(screen.getColor(R.color.mirage_placeholder));
        cardBg.setCornerRadius(screen.dp(14));
        cardBg.setStroke(screen.dp(1), screen.getColor(R.color.mirage_divider));
        previewCard.setBackground(cardBg);
        previewCard.setClipToOutline(true);
        previewCard.setOnClickListener(v -> {
            if (currentItem != null) {
                callbacks.onOpenFullDetails(currentItem);
            }
        });

        previewImage = new ImageView(screen);
        previewImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        previewCard.addView(previewImage, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(screen.dp(216), screen.dp(216));
        previewLp.gravity = Gravity.CENTER_HORIZONTAL;
        detailBody.addView(previewCard, previewLp);

        titleView = new TextView(screen);
        titleView.setTextSize(MirageType.HEADLINE);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(screen.getColor(R.color.mirage_text));
        titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        titleView.setMaxLines(3);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        titleLp.topMargin = screen.dp(12);
        detailBody.addView(titleView, titleLp);

        pillsFlow = new WallpaperTileViews.WrapFlowLayout(screen, screen.dp(5), screen.dp(5), true);
        LinearLayout.LayoutParams pillsLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        pillsLp.topMargin = screen.dp(8);
        detailBody.addView(pillsFlow, pillsLp);

        primaryButton = new MiuixButton(screen, AppLocale.tr("下载壁纸", "Download Wallpaper"), v -> onPrimaryClicked());
        primaryButton.setPrimary(true);
        LinearLayout.LayoutParams primaryLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        primaryLp.topMargin = screen.dp(14);
        detailBody.addView(primaryButton, primaryLp);

        LinearLayout actionRow = new LinearLayout(screen);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionRowLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        actionRowLp.topMargin = screen.dp(6);
        detailBody.addView(actionRow, actionRowLp);

        MiuixButton detailsButton = new MiuixButton(
                screen, AppLocale.tr("完整详情与评论", "Details & Comments"), v -> {
                    if (currentItem != null) {
                        callbacks.onOpenFullDetails(currentItem);
                    }
                });
        detailsButton.setCompact(true);
        LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
        detLp.setMarginEnd(screen.dp(4));
        actionRow.addView(detailsButton, detLp);

        MiuixButton steamButton = new MiuixButton(
                screen, AppLocale.tr("Steam 页面", "Steam Page"), v -> {
                    if (currentItem != null) {
                        screen.openSteamPage(currentItem.id);
                    }
                });
        steamButton.setCompact(true);
        LinearLayout.LayoutParams steamLp = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
        steamLp.setMarginStart(screen.dp(4));
        actionRow.addView(steamButton, steamLp);

        authorSection = new AuthorSection(screen, images, detailBody);

        tagsFlow = new WallpaperTileViews.WrapFlowLayout(screen, screen.dp(5), screen.dp(5), false);
        tagsFlow.setVisibility(View.GONE);
        LinearLayout.LayoutParams tagsLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        tagsLp.topMargin = screen.dp(8);
        detailBody.addView(tagsFlow, tagsLp);

        descriptionView = new TextView(screen);
        descriptionView.setTextSize(MirageType.FOOTNOTE);
        descriptionView.setTextColor(screen.getColor(R.color.mirage_muted));
        descriptionView.setLineSpacing(screen.dp(3), 1f);
        descriptionView.setMaxLines(6);
        descriptionView.setEllipsize(TextUtils.TruncateAt.END);
        descriptionView.setPadding(screen.dp(6), screen.dp(8), screen.dp(6), screen.dp(4));
        descriptionView.setVisibility(View.GONE);
        detailBody.addView(descriptionView, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
    }

    View rootView() {
        return root;
    }

    void showItem(@Nullable WorkshopItem item) {
        if (item == null) {
            clearSelection();
            return;
        }
        boolean changed = currentItem == null || !currentItem.id.equals(item.id);
        currentItem = item;
        emptyState.setVisibility(View.GONE);
        detailScroll.setVisibility(View.VISIBLE);
        if (changed) {
            detailScroll.scrollTo(0, 0);
            images.discardTile(previewImage);
            images.resetRetry(previewImage);
            previewImage.setImageDrawable(null);
            images.loadPreview(screen, previewImage, item.animatedPreview, item.preview, this::syncPreviewPlayback);
        }
        titleView.setText(item.title);
        refreshActionState();
        if (changed) {
            authorSection.show(item.id, item.creatorSteamId);
            int shown = WallpaperTileViews.populateTagPills(screen, tagsFlow, item.tags, 8, 8, 3);
            tagsFlow.setVisibility(shown > 0 ? View.VISIBLE : View.GONE);
            renderDescription(item.description);
        }
    }

    void clearSelection() {
        currentItem = null;
        lastPillsItemId = null;
        lastPillsDownloaded = false;
        images.discardTile(previewImage);
        previewImage.setImageDrawable(null);
        authorSection.reset();
        emptyState.setVisibility(View.VISIBLE);
        detailScroll.setVisibility(View.GONE);
    }

    void refreshActionState() {
        if (currentItem == null) {
            return;
        }
        boolean downloaded = callbacks.isDownloaded(currentItem.id);
        if (!currentItem.id.equals(lastPillsItemId) || downloaded != lastPillsDownloaded) {
            WallpaperTileViews.populateMetadataPills(
                    screen, pillsFlow, currentItem.type, currentItem.rating, currentItem.size, downloaded, 8, 3);
            lastPillsItemId = currentItem.id;
            lastPillsDownloaded = downloaded;
        }
        WorkshopTasks.Job activeTask = callbacks.activeTaskFor(currentItem.id);
        if (activeTask != null) {
            primaryButton.setText(AppLocale.tr("查看任务进度", "View Task Progress"));
        } else if (downloaded) {
            primaryButton.setText(AppLocale.tr("在已下载中打开", "Open in Downloads"));
        } else {
            primaryButton.setText(AppLocale.tr("下载壁纸", "Download Wallpaper"));
        }
    }

    void setPreviewActive(boolean active) {
        previewActive = active;
        if (active && currentItem != null) {
            if (images.needsPreview(previewImage)) {
                images.loadPreview(
                        screen, previewImage, currentItem.animatedPreview, currentItem.preview,
                        this::syncPreviewPlayback);
            }
            authorSection.resumeAvatar();
        }
        syncPreviewPlayback();
    }

    private void syncPreviewPlayback() {
        WorkshopImages.setPlaying(previewImage, previewActive && currentItem != null);
    }

    void close() {
        images.discardTile(previewImage);
        authorSection.close();
    }

    private void onPrimaryClicked() {
        if (currentItem == null) {
            return;
        }
        WorkshopTasks.Job activeTask = callbacks.activeTaskFor(currentItem.id);
        if (activeTask != null) {
            screen.openWorkshopTask(activeTask);
            return;
        }
        if (callbacks.isDownloaded(currentItem.id)) {
            screen.startActivity(new Intent(screen, DownloadedWallpapersActivity.class)
                    .putExtra(DownloadedWallpapersActivity.EXTRA_OPEN_WALLPAPER_ID, currentItem.id)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
            return;
        }
        callbacks.onDownload(currentItem);
    }

    static boolean isMetaTag(String tag) {
        String lower = tag.trim().toLowerCase(Locale.ROOT);
        return "scene".equals(lower) || "video".equals(lower) || "web".equals(lower)
                || "preset".equals(lower) || "everyone".equals(lower)
                || "questionable".equals(lower) || "mature".equals(lower);
    }

    private void renderDescription(String raw) {
        String cleaned = stripBbCode(raw);
        if (cleaned.isEmpty()) {
            descriptionView.setVisibility(View.GONE);
        } else {
            descriptionView.setText(cleaned);
            descriptionView.setVisibility(View.VISIBLE);
        }
    }

    static String stripBbCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String stripped = BBCODE_TAG.matcher(raw).replaceAll("");
        return stripped.replace("\r\n", "\n").replaceAll("\n{3,}", "\n\n").trim();
    }
}
