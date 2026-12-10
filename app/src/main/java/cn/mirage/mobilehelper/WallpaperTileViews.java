package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Shared wallpaper tile, badge, metadata/tag pill, inspector shell, filter sidebar,
 * density toggle, and wrapping flow layout helpers used across browse and library screens.
 */
final class WallpaperTileViews {
    private static final int COLOR_TILE_SCRIM_MID = 0x85000000;
    private static final int COLOR_TILE_SCRIM_END = 0xD6000000;
    private static final int COLOR_TILE_META_TEXT = 0xDCFFFFFF;
    private static final int COLOR_TILE_ORIGIN_LOCAL = 0xBA181A20;
    private static final int COLOR_TILE_MULTI_UNCHECKED_BG = 0x6B000000;
    private static final int COLOR_TILE_MULTI_UNCHECKED_STROKE = 0xE6FFFFFF;
    private static final int COLOR_TILE_MULTI_SELECTED_TINT = 0x261F6AE5;

    enum TileOrigin {
        NONE,
        BAKED,
        LOCAL
    }

    record InspectorShell(LinearLayout root, FrameLayout contentFrame, LinearLayout emptyState) {}

    private WallpaperTileViews() {}

    static InspectorShell buildInspectorShell(
            SimpleScreen screen,
            String headerTitle,
            String closeDesc,
            String emptyTitleText,
            String emptyHintText,
            Runnable onClose) {
        LinearLayout root = new LinearLayout(screen);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(screen.getColor(R.color.mirage_surface));

        LinearLayout header = new LinearLayout(screen);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(screen.dp(14), screen.dp(8), screen.dp(8), screen.dp(8));

        TextView headerLabel = new TextView(screen);
        headerLabel.setText(headerTitle);
        headerLabel.setTextSize(MirageType.SUBHEAD);
        headerLabel.setTypeface(null, Typeface.BOLD);
        headerLabel.setTextColor(screen.getColor(R.color.mirage_text));
        header.addView(headerLabel, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

        MiuixButton closeBtn = new MiuixButton(screen, "×", v -> onClose.run());
        closeBtn.setCompact(true);
        closeBtn.setAccessibilityLabel(closeDesc);
        header.addView(closeBtn, new LinearLayout.LayoutParams(screen.dp(40), screen.dp(40)));
        root.addView(header, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        View divider = new View(screen);
        divider.setBackgroundColor(screen.getColor(R.color.mirage_divider));
        root.addView(divider, new LinearLayout.LayoutParams(MATCH_PARENT, screen.dp(1)));

        FrameLayout contentFrame = new FrameLayout(screen);
        root.addView(contentFrame, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f));

        LinearLayout emptyState = new LinearLayout(screen);
        emptyState.setOrientation(LinearLayout.VERTICAL);
        emptyState.setGravity(Gravity.CENTER);
        emptyState.setPadding(screen.dp(24), screen.dp(32), screen.dp(24), screen.dp(32));

        TextView emptyTitle = new TextView(screen);
        emptyTitle.setText(emptyTitleText);
        emptyTitle.setTextSize(MirageType.HEADLINE);
        emptyTitle.setTypeface(null, Typeface.BOLD);
        emptyTitle.setTextColor(screen.getColor(R.color.mirage_text));
        emptyTitle.setGravity(Gravity.CENTER);
        emptyState.addView(emptyTitle, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        TextView emptyHint = new TextView(screen);
        emptyHint.setText(emptyHintText);
        emptyHint.setTextSize(MirageType.FOOTNOTE);
        emptyHint.setTextColor(screen.getColor(R.color.mirage_muted));
        emptyHint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        hintLp.topMargin = screen.dp(8);
        emptyState.addView(emptyHint, hintLp);
        contentFrame.addView(emptyState, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        return new InspectorShell(root, contentFrame, emptyState);
    }

    static LinearLayout createFilterSidebarBody(
            SimpleScreen screen,
            ScrollView[] scrollOut,
            Runnable onClose,
            Runnable onReset) {
        ScrollView sidebarScroll = new ScrollView(screen);
        sidebarScroll.setFillViewport(true);
        sidebarScroll.setBackgroundColor(screen.getColor(R.color.mirage_surface));
        LinearLayout sidebar = new LinearLayout(screen);
        sidebar.setOrientation(LinearLayout.VERTICAL);
        sidebar.setPadding(screen.dp(12), screen.dp(12), screen.dp(12), screen.dp(16));
        sidebarScroll.addView(sidebar, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        LinearLayout header = new LinearLayout(screen);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(screen);
        title.setText(AppLocale.tr("筛选条件", "Filters"));
        title.setTextSize(MirageType.HEADLINE);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(screen.getColor(R.color.mirage_text));
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        MiuixButton closeBtn = screen.button(header, "×", view -> onClose.run());
        closeBtn.setCompact(true);
        closeBtn.setAccessibilityLabel(AppLocale.tr("关闭筛选栏", "Close filters"));
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(screen.dp(40), screen.dp(40)));
        sidebar.addView(header, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        MiuixButton resetBtn = screen.button(sidebar, AppLocale.tr("重置筛选", "Reset Filters"), view -> onReset.run());
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        resetLp.topMargin = screen.dp(8);
        resetLp.bottomMargin = screen.dp(8);
        resetBtn.setLayoutParams(resetLp);

        scrollOut[0] = sidebarScroll;
        return sidebar;
    }

    static MiuixDensityToggle attachDensityToggle(
            SimpleScreen screen,
            LinearLayout bar,
            Consumer<WallpaperGrid.Density> onChanged) {
        MiuixDensityToggle toggle = new MiuixDensityToggle(
                screen,
                WallpaperGrid.Density.load(screen).ordinal(),
                index -> {
                    WallpaperGrid.Density next = WallpaperGrid.Density.fromOrdinal(index);
                    next.save(screen);
                    onChanged.accept(next);
                });
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        toggleLp.setMarginEnd(screen.dp(10));
        bar.addView(toggle, toggleLp);
        return toggle;
    }

    static FrameLayout createTile(SimpleScreen screen, String title) {
        FrameLayout tile = new FrameLayout(screen);
        GradientDrawable background = new GradientDrawable();
        background.setColor(screen.getColor(R.color.mirage_placeholder));
        background.setCornerRadius(screen.dp(MirageSpace.RADIUS_TILE));
        tile.setBackground(background);
        tile.setClipToOutline(true);

        ImageView image = new ImageView(screen);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        tile.addView(image, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        GradientDrawable scrim = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.TRANSPARENT, COLOR_TILE_SCRIM_MID, COLOR_TILE_SCRIM_END});
        View shade = new View(screen);
        shade.setBackground(scrim);
        tile.addView(shade, new FrameLayout.LayoutParams(MATCH_PARENT, screen.dp(88), Gravity.BOTTOM));

        LinearLayout captionBox = new LinearLayout(screen);
        captionBox.setOrientation(LinearLayout.VERTICAL);
        captionBox.setGravity(Gravity.BOTTOM);
        captionBox.setPadding(screen.dp(9), screen.dp(14), screen.dp(9), screen.dp(8));

        TextView caption = new TextView(screen);
        caption.setText(title);
        caption.setTextColor(Color.WHITE);
        caption.setTextSize(MirageType.SUBHEAD);
        caption.setTypeface(null, Typeface.BOLD);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        caption.setMaxLines(2);
        captionBox.addView(caption, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        LinearLayout metaRow = new LinearLayout(screen);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams metaRowLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        metaRowLp.topMargin = screen.dp(3);
        metaRow.setVisibility(View.GONE);

        TextView metaText = new TextView(screen);
        metaText.setTextColor(COLOR_TILE_META_TEXT);
        metaText.setTextSize(MirageType.CAPTION);
        metaText.setSingleLine(true);
        metaText.setEllipsize(TextUtils.TruncateAt.END);
        metaRow.addView(metaText, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

        TextView typeBadge = createCapsuleBadge(screen, "", screen.getColor(R.color.mirage_kind_other));
        typeBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams typeBadgeLp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        typeBadgeLp.setMarginStart(screen.dp(6));
        metaRow.addView(typeBadge, typeBadgeLp);

        captionBox.addView(metaRow, metaRowLp);
        tile.addView(captionBox, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));

        LinearLayout topBadges = new LinearLayout(screen);
        topBadges.setOrientation(LinearLayout.VERTICAL);
        topBadges.setVisibility(View.GONE);
        topBadges.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        FrameLayout.LayoutParams topBadgesLp =
                new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP | Gravity.START);
        topBadgesLp.topMargin = screen.dp(7);
        topBadgesLp.setMarginStart(screen.dp(7));
        tile.addView(topBadges, topBadgesLp);

        View selectionRing = new View(screen);
        selectionRing.setVisibility(View.GONE);
        selectionRing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(selectionRing, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        TextView checkBadge = new TextView(screen);
        checkBadge.setGravity(Gravity.CENTER);
        checkBadge.setTextColor(Color.WHITE);
        checkBadge.setTextSize(MirageType.CAPTION);
        checkBadge.setTypeface(null, Typeface.BOLD);
        checkBadge.setVisibility(View.GONE);
        checkBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams checkLp = new FrameLayout.LayoutParams(
                screen.dp(24), screen.dp(24), Gravity.TOP | Gravity.END);
        checkLp.topMargin = screen.dp(MirageSpace.S);
        checkLp.setMarginEnd(screen.dp(MirageSpace.S));
        tile.addView(checkBadge, checkLp);

        MirageViewMotion.attachPressBounce(tile, 0.96f);
        tile.setOnHoverListener((view, event) -> {
            if (Boolean.TRUE.equals(view.getTag(R.id.tag_tile_dragging))) {
                return false;
            }
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_HOVER_ENTER) {
                MirageViewMotion.springScale(view, 1.025f, MirageViewMotion.SNAPPY_DAMPING, 540f, null);
                view.setElevation(screen.dp(4));
            } else if (action == MotionEvent.ACTION_HOVER_EXIT) {
                MirageViewMotion.springScale(
                        view, 1f, MirageViewMotion.BOUNCY_DAMPING, MirageViewMotion.BOUNCY_STIFFNESS, null);
                view.setElevation(0f);
            }
            return false;
        });
        tile.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {}

            @Override
            public void onViewDetachedFromWindow(View v) {
                resetTileHover(v);
            }
        });

        tile.setTag(image);
        tile.setTag(R.id.tag_tile_caption, caption);
        tile.setTag(R.id.tag_tile_meta_row, metaRow);
        tile.setTag(R.id.tag_tile_meta_text, metaText);
        tile.setTag(R.id.tag_tile_type_badge, typeBadge);
        tile.setTag(R.id.tag_tile_top_badges, topBadges);
        tile.setTag(R.id.tag_tile_selection_ring, selectionRing);
        tile.setTag(R.id.tag_tile_check_badge, checkBadge);
        return tile;
    }

    static int kindColor(SimpleScreen screen, @Nullable String type) {
        if (type == null) {
            return screen.getColor(R.color.mirage_kind_other);
        }
        return switch (type.trim().toLowerCase(Locale.ROOT)) {
            case "scene" -> screen.getColor(R.color.mirage_kind_scene);
            case "video" -> screen.getColor(R.color.mirage_kind_video);
            case "web" -> screen.getColor(R.color.mirage_kind_web);
            case "preset" -> screen.getColor(R.color.mirage_kind_preset);
            default -> screen.getColor(R.color.mirage_kind_other);
        };
    }

    static TextView createCapsuleBadge(SimpleScreen screen, String text, int bgColor) {
        TextView badge = new TextView(screen);
        badge.setText(text);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(10.5f);
        badge.setTypeface(null, Typeface.BOLD);
        badge.setSingleLine(true);
        badge.setPadding(screen.dp(7), screen.dp(2), screen.dp(7), screen.dp(2));
        badge.setBackground(capsuleDrawable(screen, bgColor));
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return badge;
    }

    static TextView createMetaPill(
            SimpleScreen screen,
            String text,
            int bgColor,
            int fgColor,
            float textSizeSp,
            int hPadDp,
            int vPadDp) {
        TextView pill = new TextView(screen);
        pill.setText(text);
        pill.setTextSize(textSizeSp);
        pill.setTypeface(null, Typeface.BOLD);
        pill.setTextColor(fgColor);
        pill.setSingleLine(true);
        pill.setEllipsize(TextUtils.TruncateAt.END);
        pill.setPadding(screen.dp(hPadDp), screen.dp(vPadDp), screen.dp(hPadDp), screen.dp(vPadDp));
        pill.setBackground(capsuleDrawable(screen, bgColor));
        return pill;
    }

    static void populateMetadataPills(
            SimpleScreen screen,
            WrapFlowLayout target,
            @Nullable String rawType,
            @Nullable String rawRating,
            long sizeBytes,
            boolean downloaded,
            int hPadDp,
            int vPadDp) {
        target.removeAllViews();
        String type = rawType == null ? "" : rawType.trim().toLowerCase(Locale.ROOT);
        if (!type.isEmpty() && !"unknown".equals(type)) {
            target.addView(createMetaPill(
                    screen, WallpaperFilters.label(type), kindColor(screen, type),
                    Color.WHITE, MirageType.CAPTION, hPadDp, vPadDp));
        }
        String rating = WallpaperFilters.rating(rawRating);
        if ("Mature".equals(rating)) {
            target.addView(createMetaPill(
                    screen, WallpaperFilters.ratingLabel(rating),
                    screen.getColor(R.color.mirage_badge_mature),
                    Color.WHITE, MirageType.CAPTION, hPadDp, vPadDp));
        } else if ("Questionable".equals(rating)) {
            target.addView(createMetaPill(
                    screen, WallpaperFilters.ratingLabel(rating),
                    screen.getColor(R.color.mirage_badge_questionable),
                    Color.WHITE, MirageType.CAPTION, hPadDp, vPadDp));
        } else {
            target.addView(createMetaPill(
                    screen, WallpaperFilters.ratingLabel(rating),
                    screen.getColor(R.color.mirage_panel),
                    screen.getColor(R.color.mirage_muted),
                    MirageType.CAPTION, hPadDp, vPadDp));
        }
        if (sizeBytes > 0L) {
            target.addView(createMetaPill(
                    screen, screen.formatSize(sizeBytes),
                    screen.getColor(R.color.mirage_panel),
                    screen.getColor(R.color.mirage_muted),
                    MirageType.CAPTION, hPadDp, vPadDp));
        }
        if (downloaded) {
            target.addView(createMetaPill(
                    screen, AppLocale.tr("已下载", "Downloaded"),
                    screen.getColor(R.color.mirage_badge_active),
                    Color.WHITE, MirageType.CAPTION, hPadDp, vPadDp));
        }
    }

    static int populateTagPills(
            SimpleScreen screen,
            WrapFlowLayout target,
            @Nullable List<String> tags,
            int maxCount,
            int hPadDp,
            int vPadDp) {
        target.removeAllViews();
        if (tags == null || tags.isEmpty()) {
            return 0;
        }
        int shown = 0;
        int panelColor = screen.getColor(R.color.mirage_panel);
        int mutedColor = screen.getColor(R.color.mirage_muted);
        for (String tag : tags) {
            if (tag == null || tag.isBlank() || WorkshopInspectorPane.isMetaTag(tag)) {
                continue;
            }
            if (shown >= maxCount) {
                break;
            }
            target.addView(createMetaPill(
                    screen, tag.trim(), panelColor, mutedColor, MirageType.CAPTION, hPadDp, vPadDp));
            shown++;
        }
        return shown;
    }

    static void bindTileMeta(
            SimpleScreen screen,
            @Nullable FrameLayout tile,
            @Nullable String type,
            @Nullable String rating,
            @Nullable String metaInfo,
            TileOrigin origin,
            boolean activeDesktop) {
        if (tile == null) {
            return;
        }
        Object metaRowObj = tile.getTag(R.id.tag_tile_meta_row);
        Object metaTextObj = tile.getTag(R.id.tag_tile_meta_text);
        Object typeBadgeObj = tile.getTag(R.id.tag_tile_type_badge);
        Object topBadgesObj = tile.getTag(R.id.tag_tile_top_badges);

        String cleanMeta = metaInfo == null ? "" : metaInfo.trim();
        String cleanType = type == null ? "" : type.trim().toLowerCase(Locale.ROOT);
        boolean showType = !cleanType.isEmpty() && !"unknown".equals(cleanType);

        if (metaTextObj instanceof TextView metaView) {
            SimpleScreen.setTextIfChanged(metaView, cleanMeta);
            metaView.setVisibility(cleanMeta.isEmpty() ? (showType ? View.INVISIBLE : View.GONE) : View.VISIBLE);
        }
        if (typeBadgeObj instanceof TextView badgeView) {
            if (showType) {
                SimpleScreen.setTextIfChanged(badgeView, WallpaperFilters.label(cleanType));
                int kindColor = kindColor(screen, cleanType);
                if (badgeView.getBackground() instanceof GradientDrawable gd) {
                    gd.setColor(kindColor);
                } else {
                    badgeView.setBackground(capsuleDrawable(screen, kindColor));
                }
                badgeView.setVisibility(View.VISIBLE);
            } else {
                badgeView.setVisibility(View.GONE);
            }
        }
        if (metaRowObj instanceof View rowView) {
            rowView.setVisibility((!cleanMeta.isEmpty() || showType) ? View.VISIBLE : View.GONE);
        }

        if (topBadgesObj instanceof LinearLayout topBadges) {
            topBadges.removeAllViews();
            if (activeDesktop) {
                addCornerBadge(
                        screen,
                        topBadges,
                        AppLocale.tr("使用中", "Active"),
                        screen.getColor(R.color.mirage_badge_active));
            }
            if (origin == TileOrigin.BAKED) {
                addCornerBadge(
                        screen,
                        topBadges,
                        AppLocale.tr("已烘焙", "Baked"),
                        screen.getColor(R.color.mirage_badge_baked));
            } else if (origin == TileOrigin.LOCAL) {
                addCornerBadge(
                        screen,
                        topBadges,
                        AppLocale.tr("本地", "Local"),
                        COLOR_TILE_ORIGIN_LOCAL);
            }
            String normalizedRating = WallpaperFilters.rating(rating);
            if ("Mature".equals(normalizedRating)) {
                addCornerBadge(
                        screen,
                        topBadges,
                        AppLocale.tr("18+", "18+"),
                        screen.getColor(R.color.mirage_badge_mature));
            } else if ("Questionable".equals(normalizedRating)) {
                addCornerBadge(
                        screen,
                        topBadges,
                        AppLocale.tr("可疑", "PG-13"),
                        screen.getColor(R.color.mirage_badge_questionable));
            }
            topBadges.setVisibility(topBadges.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        }
    }

    static void setTileSelected(SimpleScreen screen, @Nullable FrameLayout tile, boolean selected) {
        if (tile == null) {
            return;
        }
        Object ringObj = tile.getTag(R.id.tag_tile_selection_ring);
        if (!(ringObj instanceof View ring)) {
            return;
        }
        if (selected) {
            boolean wasVisible = ring.getVisibility() == View.VISIBLE;
            if (!wasVisible || !Boolean.FALSE.equals(ring.getTag())) {
                GradientDrawable stroke = new GradientDrawable();
                stroke.setColor(Color.TRANSPARENT);
                stroke.setCornerRadius(screen.dp(MirageSpace.RADIUS_TILE));
                stroke.setStroke(screen.dp(3), screen.getColor(R.color.mirage_brand));
                ring.setBackground(stroke);
                ring.setTag(Boolean.FALSE);
                ring.setVisibility(View.VISIBLE);
                if (!wasVisible && !MirageViewMotion.isReduceMotion(screen)) {
                    ring.setAlpha(0f);
                    ring.animate().alpha(1f).setDuration(150L).start();
                } else {
                    ring.setAlpha(1f);
                }
            }
        } else {
            ring.animate().cancel();
            ring.setAlpha(1f);
            ring.setTag(null);
            ring.setVisibility(View.GONE);
        }
    }

    static void setTileMultiSelectState(
            SimpleScreen screen,
            @Nullable FrameLayout tile,
            boolean multiSelectMode,
            boolean checked) {
        if (tile == null) {
            return;
        }
        Object badgeObj = tile.getTag(R.id.tag_tile_check_badge);
        Object ringObj = tile.getTag(R.id.tag_tile_selection_ring);
        if (badgeObj instanceof TextView badge) {
            if (!multiSelectMode) {
                if (badge.getVisibility() == View.VISIBLE) {
                    MirageViewMotion.cancelScaleSpring(badge);
                    badge.animate().cancel();
                    badge.setVisibility(View.GONE);
                    badge.setScaleX(1f);
                    badge.setScaleY(1f);
                    badge.setAlpha(1f);
                }
            } else {
                boolean wasVisible = badge.getVisibility() == View.VISIBLE;
                boolean wasChecked = "✓".equals(badge.getText().toString());
                if (!wasVisible || wasChecked != checked) {
                    GradientDrawable bg = new GradientDrawable();
                    bg.setShape(GradientDrawable.OVAL);
                    if (checked) {
                        bg.setColor(screen.getColor(R.color.mirage_brand));
                        bg.setStroke(screen.dp(2), Color.WHITE);
                        badge.setText("✓");
                    } else {
                        bg.setColor(COLOR_TILE_MULTI_UNCHECKED_BG);
                        bg.setStroke(screen.dp(2), COLOR_TILE_MULTI_UNCHECKED_STROKE);
                        badge.setText("");
                    }
                    badge.setBackground(bg);
                    badge.setVisibility(View.VISIBLE);
                    badge.bringToFront();
                    if (!MirageViewMotion.isReduceMotion(screen)) {
                        if (!wasVisible) {
                            badge.setScaleX(0.35f);
                            badge.setScaleY(0.35f);
                            badge.setAlpha(0f);
                            badge.animate().alpha(1f).setDuration(140L).start();
                            MirageViewMotion.springScale(badge, 1f, MirageViewMotion.BOUNCY_DAMPING, 520f, null);
                        } else {
                            badge.setScaleX(0.76f);
                            badge.setScaleY(0.76f);
                            MirageViewMotion.springScale(badge, 1f, MirageViewMotion.BOUNCY_DAMPING, 560f, null);
                        }
                    } else {
                        badge.setScaleX(1f);
                        badge.setScaleY(1f);
                        badge.setAlpha(1f);
                    }
                }
            }
        }
        if (ringObj instanceof View ring) {
            if (multiSelectMode && checked) {
                boolean wasShown = ring.getVisibility() == View.VISIBLE;
                if (!wasShown || !Boolean.TRUE.equals(ring.getTag())) {
                    GradientDrawable stroke = new GradientDrawable();
                    stroke.setColor(COLOR_TILE_MULTI_SELECTED_TINT);
                    stroke.setCornerRadius(screen.dp(MirageSpace.RADIUS_TILE));
                    stroke.setStroke(screen.dp(3), screen.getColor(R.color.mirage_brand));
                    ring.setBackground(stroke);
                    ring.setTag(Boolean.TRUE);
                    ring.setVisibility(View.VISIBLE);
                    if (!wasShown && !MirageViewMotion.isReduceMotion(screen)) {
                        ring.setAlpha(0f);
                        ring.animate().alpha(1f).setDuration(150L).start();
                    } else {
                        ring.setAlpha(1f);
                    }
                }
            } else if (multiSelectMode || Boolean.TRUE.equals(ring.getTag())) {
                ring.animate().cancel();
                ring.setAlpha(1f);
                ring.setTag(null);
                ring.setVisibility(View.GONE);
            }
        }
    }

    static void setTileTitle(FrameLayout tile, String title) {
        Object tagged = tile.getTag(R.id.tag_tile_caption);
        if (tagged instanceof TextView caption) {
            SimpleScreen.setTextIfChanged(caption, title);
        }
    }

    static void resetTileHover(@Nullable View tile) {
        if (tile == null) {
            return;
        }
        tile.animate().cancel();
        MirageViewMotion.cancelViewSprings(tile);
        tile.setScaleX(1f);
        tile.setScaleY(1f);
        tile.setElevation(0f);
        Object badgeObj = tile.getTag(R.id.tag_tile_check_badge);
        if (badgeObj instanceof View badge) {
            badge.animate().cancel();
            MirageViewMotion.cancelViewSprings(badge);
            badge.setScaleX(1f);
            badge.setScaleY(1f);
            badge.setAlpha(1f);
        }
        Object ringObj = tile.getTag(R.id.tag_tile_selection_ring);
        if (ringObj instanceof View ring) {
            ring.animate().cancel();
            ring.setAlpha(1f);
        }
    }

    private static void addCornerBadge(SimpleScreen screen, LinearLayout container, String text, int bgColor) {
        TextView badge = createCapsuleBadge(screen, text, bgColor);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        if (container.getChildCount() > 0) {
            lp.topMargin = screen.dp(4);
        }
        container.addView(badge, lp);
    }

    private static GradientDrawable capsuleDrawable(SimpleScreen screen, int bgColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(screen.dp(99));
        return bg;
    }

    /**
     * Lightweight horizontal wrapping flow layout for metadata and tag pills so children wrap by
     * actual measured pixel width across CJK text, RTL locales, and arbitrary font scales.
     */
    static final class WrapFlowLayout extends ViewGroup {
        private final int hGap;
        private final int vGap;
        private final boolean centered;

        WrapFlowLayout(Context context) {
            this(context, 0, 0, false);
        }

        WrapFlowLayout(Context context, int hGapPx, int vGapPx, boolean centered) {
            super(context);
            this.hGap = Math.max(0, hGapPx);
            this.vGap = Math.max(0, vGapPx);
            this.centered = centered;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxWidth = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
                    ? Integer.MAX_VALUE
                    : Math.max(0, MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight());
            int childWSpec = maxWidth == Integer.MAX_VALUE
                    ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    : MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST);
            int childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

            int rowW = 0;
            int rowH = 0;
            int totalH = 0;
            int widest = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == View.GONE) {
                    continue;
                }
                child.measure(childWSpec, childHSpec);
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();
                if (rowW > 0 && rowW + hGap + cw > maxWidth) {
                    widest = Math.max(widest, rowW);
                    totalH += rowH + vGap;
                    rowW = cw;
                    rowH = ch;
                } else {
                    rowW = rowW == 0 ? cw : rowW + hGap + cw;
                    rowH = Math.max(rowH, ch);
                }
            }
            if (rowW > 0) {
                widest = Math.max(widest, rowW);
                totalH += rowH;
            }
            int measuredW = resolveSize(widest + getPaddingLeft() + getPaddingRight(), widthMeasureSpec);
            int measuredH = resolveSize(totalH + getPaddingTop() + getPaddingBottom(), heightMeasureSpec);
            setMeasuredDimension(measuredW, measuredH);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int padL = getPaddingLeft();
            int availW = Math.max(0, (r - l) - padL - getPaddingRight());
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            int count = getChildCount();
            int y = getPaddingTop();
            int rowStart = 0;
            while (rowStart < count) {
                int rowW = 0;
                int rowH = 0;
                int rowEnd = rowStart;
                while (rowEnd < count) {
                    View child = getChildAt(rowEnd);
                    if (child.getVisibility() == View.GONE) {
                        rowEnd++;
                        continue;
                    }
                    int cw = child.getMeasuredWidth();
                    int ch = child.getMeasuredHeight();
                    if (rowW > 0 && rowW + hGap + cw > availW) {
                        break;
                    }
                    rowW = rowW == 0 ? cw : rowW + hGap + cw;
                    rowH = Math.max(rowH, ch);
                    rowEnd++;
                }
                if (rowEnd == rowStart) {
                    rowEnd++;
                }
                int centerOffset = centered && availW > rowW ? (availW - rowW) / 2 : 0;
                if (rtl) {
                    int rightX = padL + availW - centerOffset;
                    for (int i = rowStart; i < rowEnd; i++) {
                        View child = getChildAt(i);
                        if (child.getVisibility() == View.GONE) {
                            continue;
                        }
                        int cw = child.getMeasuredWidth();
                        int ch = child.getMeasuredHeight();
                        int top = y + (rowH - ch) / 2;
                        child.layout(rightX - cw, top, rightX, top + ch);
                        rightX -= cw + hGap;
                    }
                } else {
                    int x = padL + centerOffset;
                    for (int i = rowStart; i < rowEnd; i++) {
                        View child = getChildAt(i);
                        if (child.getVisibility() == View.GONE) {
                            continue;
                        }
                        int cw = child.getMeasuredWidth();
                        int ch = child.getMeasuredHeight();
                        int top = y + (rowH - ch) / 2;
                        child.layout(x, top, x + cw, top + ch);
                        x += cw + hGap;
                    }
                }
                if (rowH > 0) {
                    y += rowH + vGap;
                }
                rowStart = rowEnd;
            }
        }
    }
}
