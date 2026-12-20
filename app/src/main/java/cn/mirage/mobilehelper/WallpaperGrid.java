package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ScrollView;

import androidx.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/** Measures previews in whole pixels so even incomplete rows use identical squares. */
final class WallpaperGrid extends ViewGroup {
    private static final String DENSITY_PREFS = "ui-prefs";
    private static final String KEY_GRID_DENSITY = "grid_density";
    private static final int MIN_RECYCLE_POOL = 24;
    private static final int RECYCLE_POOL_PER_COLUMN = 8;

    enum Density {
        COMPACT(144),
        COMFORTABLE(180),
        LARGE(230);

        final int targetCellDp;

        Density(int targetCellDp) {
            this.targetCellDp = targetCellDp;
        }

        static Density fromOrdinal(int ordinal) {
            Density[] all = values();
            return ordinal >= 0 && ordinal < all.length ? all[ordinal] : COMFORTABLE;
        }

        static Density load(Context context) {
            if (context == null) {
                return COMFORTABLE;
            }
            SharedPreferences prefs = context.getSharedPreferences(DENSITY_PREFS, Context.MODE_PRIVATE);
            return fromOrdinal(prefs.getInt(KEY_GRID_DENSITY, COMFORTABLE.ordinal()));
        }

        void save(Context context) {
            if (context == null) {
                return;
            }
            context.getSharedPreferences(DENSITY_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_GRID_DENSITY, ordinal())
                    .apply();
        }
    }

    interface VirtualAdapter {
        int getLeadingCount();
        View getLeadingView(int index);
        int getItemCount();
        View createItemView();
        void bindItemView(int itemIndex, View view);
        void recycleItemView(int itemIndex, View view);
    }

    interface DragReorderCallbacks {
        void onDragStarted(int itemIndex);
        void onDragMoved(int fromIndex, int toIndex);
        void onDragFinished(int startIndex, int finalIndex, boolean cancelled);
        void onDragAutoScroll();
    }

    interface DragSelectCallbacks {
        void onDragSelectStarted(int anchorIndex, boolean toggleAnchor);
        void onDragSelectRangeChanged(int anchorIndex, int currentIndex);
        void onDragSelectFinished();
        void onDragSelectAutoScroll();
    }

    record GridMetrics(int columns, int cellSide) {}

    private static final long REORDER_ANIM_MS = 160L;
    private static final int AUTO_SCROLL_EDGE_DP = 64;
    private static final int AUTO_SCROLL_MAX_STEP_DP = 14;

    private final int gap;
    private final int dragStartSlopPx;
    private final int autoScrollEdgePx;
    private final int autoScrollMaxStepPx;
    private final float dragElevationPx;
    private Density density;
    private int referenceWidthOffsetPx;
    private int columns = 1;
    private int lastLaidOutColumns;
    private boolean animateColumnRelayout;
    private boolean pendingDensityMorph;
    private int previousDensityCellSide;
    private int cellSide;
    private VirtualAdapter virtualAdapter;
    private final List<View> attachedLeading = new ArrayList<>();
    private final SparseArray<View> boundItems = new SparseArray<>();
    private final ArrayDeque<View> recyclePool = new ArrayDeque<>();
    private boolean suppressVirtualRelayout;

    @Nullable private ScrollView dragScrollHost;
    @Nullable private DragReorderCallbacks dragCallbacks;
    @Nullable private DragSelectCallbacks dragSelectCallbacks;
    private boolean multiSelectGestureActive;
    private int armedItemIndex = -1;
    private int armedSelectIndex = -1;
    private float armedStartRawX;
    private float armedStartRawY;
    private int downSelectIndex = -1;
    private float downRawX;
    private float downRawY;
    private int dragSelectAnchorIndex = -1;
    private int dragSelectLastIndex = -1;
    private float lastTouchRawX;
    private float lastTouchRawY;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private int dragStartIndex = -1;
    private int draggingItemIndex = -1;
    @Nullable private View draggedView;
    private float dragAnchorRawX;
    private float dragAnchorRawY;
    private int dragOriginLeft;
    private int dragOriginTop;
    private int dragOriginScrollY;
    private boolean autoScrollPosted;
    private final int[] scrollHostLocation = new int[2];
    private final int[] gridScreenLocation = new int[2];
    private final Runnable autoScrollTick = this::runAutoScrollTick;

    WallpaperGrid(Context context) {
        super(context);
        gap = SimpleScreen.dp(context, 10);
        int touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        dragStartSlopPx = Math.max(touchSlop, SimpleScreen.dp(context, 12));
        autoScrollEdgePx = SimpleScreen.dp(context, AUTO_SCROLL_EDGE_DP);
        autoScrollMaxStepPx = Math.max(4, SimpleScreen.dp(context, AUTO_SCROLL_MAX_STEP_DP));
        dragElevationPx = SimpleScreen.dp(context, 12);
        density = Density.load(context);
        setClipChildren(false);
        setClipToPadding(false);
    }

    void setDragReorderHost(@Nullable ScrollView scrollHost, @Nullable DragReorderCallbacks callbacks) {
        dragScrollHost = scrollHost;
        dragCallbacks = callbacks;
    }

    void setDragSelectHost(@Nullable ScrollView scrollHost, @Nullable DragSelectCallbacks callbacks) {
        if (scrollHost != null) {
            dragScrollHost = scrollHost;
        }
        dragSelectCallbacks = callbacks;
    }

    void setMultiSelectGestureActive(boolean active) {
        multiSelectGestureActive = active;
        if (!active) {
            armedSelectIndex = -1;
            downSelectIndex = -1;
            if (dragSelectAnchorIndex >= 0) {
                finishDragSelect();
            }
        }
    }

    /**
     * Arms drag-to-reorder on the currently pressed tile after a long-press fires.
     * If the finger subsequently moves past {@code dragStartSlopPx} before lifting, drag begins;
     * if the finger lifts without dragging, the screen remains in multi-select mode.
     */
    void armDragForItem(int itemIndex) {
        if (virtualAdapter == null || dragCallbacks == null || itemIndex < 0
                || itemIndex >= virtualAdapter.getItemCount() || draggingItemIndex >= 0
                || dragSelectAnchorIndex >= 0) {
            return;
        }
        armedSelectIndex = -1;
        armedItemIndex = itemIndex;
        armedStartRawX = lastTouchRawX;
        armedStartRawY = lastTouchRawY;
        ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(true);
        }
    }

    /**
     * Arms drag-to-multi-select on the currently pressed tile after a long-press fires.
     * Keeping the finger down and dragging sweeps a continuous selection range with edge auto-scroll.
     */
    void armDragSelectForItem(int itemIndex) {
        int count = selectableItemCount();
        if (dragSelectCallbacks == null || itemIndex < 0 || itemIndex >= count
                || draggingItemIndex >= 0 || dragSelectAnchorIndex >= 0) {
            return;
        }
        armedItemIndex = -1;
        armedSelectIndex = itemIndex;
        armedStartRawX = lastTouchRawX;
        armedStartRawY = lastTouchRawY;
        ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(true);
        }
    }

    boolean isDragging() {
        return draggingItemIndex >= 0;
    }

    boolean isDragSelecting() {
        return dragSelectAnchorIndex >= 0;
    }

    void cancelActiveDrag() {
        armedItemIndex = -1;
        armedSelectIndex = -1;
        downSelectIndex = -1;
        if (draggingItemIndex >= 0) {
            finishActiveDrag(true);
        } else if (dragSelectAnchorIndex >= 0) {
            finishDragSelect();
        } else {
            ViewParent parent = getParent();
            if (parent != null) {
                parent.requestDisallowInterceptTouchEvent(false);
            }
        }
    }

    private int selectableItemCount() {
        return virtualAdapter != null ? virtualAdapter.getItemCount() : getChildCount();
    }

    private int leadingSlotOffset() {
        return virtualAdapter != null ? attachedLeading.size() : 0;
    }

    private int hitTestSelectableItemAtRaw(float rawX, float rawY, boolean clampToEdges) {
        int count = selectableItemCount();
        if (count <= 0 || columns <= 0 || cellSide <= 0) {
            return -1;
        }
        getLocationOnScreen(gridScreenLocation);
        float xInGrid = rawX - gridScreenLocation[0];
        float yInGrid = rawY - gridScreenLocation[1];
        int leading = leadingSlotOffset();
        boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        if (clampToEdges) {
            return hitTestItemSlot(xInGrid, yInGrid, getWidth(), columns, cellSide, gap, leading, count, rtl);
        }
        return hitTestExactItemSlot(xInGrid, yInGrid, getWidth(), columns, cellSide, gap, leading, count, rtl);
    }

    static int hitTestExactItemSlot(
            float xInGrid,
            float yInGrid,
            int width,
            int columns,
            int cellSide,
            int gap,
            int leadingCount,
            int itemCount,
            boolean rtl) {
        if (itemCount <= 0 || columns <= 0 || cellSide <= 0) {
            return -1;
        }
        int stride = cellSide + gap;
        if (stride <= 0 || yInGrid < 0f) {
            return -1;
        }
        int gridWidth = columns * cellSide + (columns - 1) * gap;
        int startX = (width - gridWidth) / 2;
        if (xInGrid < startX || xInGrid >= startX + gridWidth) {
            return -1;
        }
        int rawCol = (int) Math.floor((xInGrid - startX) / stride);
        if (rawCol < 0 || rawCol >= columns) {
            return -1;
        }
        int logicalCol = rtl ? (columns - 1 - rawCol) : rawCol;
        int row = (int) Math.floor(yInGrid / stride);
        int slot = row * columns + logicalCol;
        int itemIndex = slot - Math.max(0, leadingCount);
        return itemIndex >= 0 && itemIndex < itemCount ? itemIndex : -1;
    }

    static int hitTestItemSlot(
            float xInGrid,
            float yInGrid,
            int width,
            int columns,
            int cellSide,
            int gap,
            int leadingCount,
            int itemCount,
            boolean rtl) {
        if (itemCount <= 0 || columns <= 0 || cellSide <= 0) {
            return -1;
        }
        int stride = cellSide + gap;
        if (stride <= 0) {
            return -1;
        }
        int gridWidth = columns * cellSide + (columns - 1) * gap;
        int startX = (width - gridWidth) / 2;
        int rawCol = (int) Math.floor((xInGrid - startX) / stride);
        int clampedCol = Math.max(0, Math.min(columns - 1, rawCol));
        int logicalCol = rtl ? (columns - 1 - clampedCol) : clampedCol;
        int row = Math.max(0, (int) Math.floor(yInGrid / stride));
        int slot = row * columns + logicalCol;
        int itemIndex = slot - Math.max(0, leadingCount);
        return Math.max(0, Math.min(itemCount - 1, itemIndex));
    }

    void setDensity(Density next) {
        Density clean = next != null ? next : Density.COMFORTABLE;
        if (density != clean) {
            if (cellSide > 0 && !MirageViewMotion.isReduceMotion(getContext())) {
                pendingDensityMorph = true;
                previousDensityCellSide = cellSide;
            }
            density = clean;
            requestLayout();
        }
    }

    /**
     * When a collapsible left filter sidebar is expanded alongside the grid on tablets, pass its
     * pixel width here so tile sizing stays anchored to the unexpanded width instead of jumping.
     */
    void setReferenceWidthOffsetPx(int offsetPx) {
        int clean = Math.max(0, offsetPx);
        if (referenceWidthOffsetPx != clean) {
            referenceWidthOffsetPx = clean;
            requestLayout();
        }
    }

    /** Enables smooth spring tile relocation when column count changes during sidebar slide. */
    void setAnimateColumnRelayout(boolean animate) {
        animateColumnRelayout = animate;
    }

    static GridMetrics computeMetrics(
            int widthPx,
            int referenceWidthOffsetPx,
            int gapPx,
            int horizontalInsetPx,
            int maxAvailablePx,
            float scale,
            Density density) {
        float safeScale = scale > 0f ? scale : 1f;
        int available = Math.max(0, Math.min(widthPx - 2 * horizontalInsetPx, maxAvailablePx));
        if (available <= 0) {
            return new GridMetrics(1, 0);
        }
        if (referenceWidthOffsetPx <= 0) {
            int availableDp = Math.round(available / safeScale);
            int widthDp = Math.round(widthPx / safeScale);
            int cols = computeColumns(availableDp, widthDp, density);
            int side = Math.max(0, (available - (cols - 1) * gapPx) / cols);
            return new GridMetrics(cols, side);
        }
        int refWidth = widthPx + referenceWidthOffsetPx;
        int refAvailable = Math.max(0, Math.min(refWidth - 2 * horizontalInsetPx, maxAvailablePx));
        int refAvailableDp = Math.round(refAvailable / safeScale);
        int refWidthDp = Math.round(refWidth / safeScale);
        int refCols = computeColumns(refAvailableDp, refWidthDp, density);
        int refCellSide = Math.max(0, (refAvailable - (refCols - 1) * gapPx) / refCols);
        int side = Math.min(refCellSide, available);
        int cols = side > 0 ? Math.max(1, Math.min(7, (available + gapPx) / (side + gapPx))) : 1;
        return new GridMetrics(cols, side);
    }

    static int computeColumns(int availableDp, int gridWidthDp, Density density) {
        Density clean = density != null ? density : Density.COMFORTABLE;
        if (availableDp < 280) {
            return 1;
        }
        if (gridWidthDp < WindowLayout.MEDIUM_WIDTH_DP
                && (clean == Density.LARGE || availableDp < 480
                        || (clean == Density.COMFORTABLE && availableDp < 540))) {
            return 2;
        }
        int estimated = Math.max(2, (availableDp + 10) / (clean.targetCellDp + 10));
        return Math.max(2, Math.min(7, estimated));
    }

    private int maxRecyclePool() {
        return Math.max(MIN_RECYCLE_POOL, columns * RECYCLE_POOL_PER_COLUMN);
    }

    int columns() { return columns; }
    int rowStride() { return cellSide + gap; }

    @Override public void requestLayout() {
        if (suppressVirtualRelayout) {
            return;
        }
        super.requestLayout();
    }

    void setVirtualAdapter(VirtualAdapter adapter) {
        resetDragState();
        recycleAllBoundItems();
        attachedLeading.clear();
        removeAllViews();
        recyclePool.clear();
        virtualAdapter = adapter;
        attachLeadingViews();
        requestLayout();
    }

    void notifyVirtualDataChanged() {
        if (virtualAdapter == null) {
            return;
        }
        resetDragState();
        recycleAllBoundItems();
        attachedLeading.clear();
        removeAllViews();
        attachLeadingViews();
        requestLayout();
    }

    void clearVirtualPool() {
        resetDragState();
        recycleAllBoundItems();
        attachedLeading.clear();
        removeAllViews();
        recyclePool.clear();
    }

    private void resetDragState() {
        final boolean wasDragging = draggingItemIndex >= 0;
        final int prevStart = dragStartIndex;
        final int prevIndex = draggingItemIndex;
        final boolean wasDragSelecting = dragSelectAnchorIndex >= 0;
        removeCallbacks(autoScrollTick);
        autoScrollPosted = false;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        armedItemIndex = -1;
        dragStartIndex = -1;
        draggingItemIndex = -1;
        draggedView = null;
        armedSelectIndex = -1;
        downSelectIndex = -1;
        dragSelectAnchorIndex = -1;
        dragSelectLastIndex = -1;
        ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(false);
        }
        if (wasDragging && dragCallbacks != null) {
            dragCallbacks.onDragFinished(prevStart, prevIndex, true);
        }
        if (wasDragSelecting && dragSelectCallbacks != null) {
            dragSelectCallbacks.onDragSelectFinished();
        }
    }

    View getBoundItemView(int itemIndex) {
        return boundItems.get(itemIndex);
    }

    void forEachBoundItem(BiConsumer<Integer, View> action) {
        if (action == null) {
            return;
        }
        for (int i = 0; i < boundItems.size(); i++) {
            action.accept(boundItems.keyAt(i), boundItems.valueAt(i));
        }
    }

    void updateVisibleWindow(int firstItemIndex, int lastItemIndexExclusive) {
        if (virtualAdapter == null) {
            return;
        }
        int itemCount = virtualAdapter.getItemCount();
        int start = Math.max(0, Math.min(itemCount, firstItemIndex));
        int end = Math.max(start, Math.min(itemCount, lastItemIndexExclusive));

        boolean canLayoutNow = cellSide > 0 && getWidth() > 0;
        boolean changed = false;

        // Suppress parent ScrollView relayout while swapping fixed-size visible tiles because the
        // grid's measured height depends solely on totalCount, while still using standard addView/
        // removeView so RenderNodes, window attachment, and accessibility stay intact.
        suppressVirtualRelayout = canLayoutNow;
        try {
            // 1. Recycle items that moved outside [start, end), keeping any actively dragged tile pinned.
            for (int i = boundItems.size() - 1; i >= 0; i--) {
                int idx = boundItems.keyAt(i);
                if (idx == draggingItemIndex) {
                    continue;
                }
                if (idx < start || idx >= end) {
                    View view = boundItems.valueAt(i);
                    boundItems.removeAt(i);
                    resetTileTransform(view);
                    virtualAdapter.recycleItemView(idx, view);
                    removeView(view);
                    if (recyclePool.size() < maxRecyclePool()) {
                        recyclePool.addLast(view);
                    }
                    changed = true;
                }
            }

            // 2. Bind items entering [start, end) and measure/layout immediately into their slots.
            int leadingCount = virtualAdapter.getLeadingCount();
            int sizeSpec = canLayoutNow ? MeasureSpec.makeMeasureSpec(cellSide, MeasureSpec.EXACTLY) : 0;
            int gridWidth = columns * cellSide + (columns - 1) * gap;
            int startX = (getWidth() - gridWidth) / 2;
            boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;

            for (int idx = start; idx < end; idx++) {
                if (boundItems.get(idx) != null) {
                    continue;
                }
                View view = recyclePool.pollFirst();
                if (view == null) {
                    view = virtualAdapter.createItemView();
                }
                resetTileTransform(view);
                virtualAdapter.bindItemView(idx, view);
                boundItems.put(idx, view);
                addView(view);
                if (canLayoutNow) {
                    view.measure(sizeSpec, sizeSpec);
                    layoutAtPosition(view, leadingCount + idx, startX, rtl);
                }
                changed = true;
            }
            if (draggedView != null && draggedView.getParent() == this) {
                draggedView.bringToFront();
            }
        } finally {
            suppressVirtualRelayout = false;
        }
        if (changed && canLayoutNow) {
            invalidate();
        }
    }

    private void attachLeadingViews() {
        if (virtualAdapter == null) {
            return;
        }
        int leadingCount = virtualAdapter.getLeadingCount();
        for (int i = 0; i < leadingCount; i++) {
            View v = virtualAdapter.getLeadingView(i);
            if (v.getParent() instanceof ViewGroup oldParent) {
                oldParent.removeView(v);
            }
            attachedLeading.add(v);
            addView(v);
        }
    }

    private void recycleAllBoundItems() {
        if (virtualAdapter == null) {
            return;
        }
        for (int i = boundItems.size() - 1; i >= 0; i--) {
            int idx = boundItems.keyAt(i);
            View view = boundItems.valueAt(i);
            resetTileTransform(view);
            virtualAdapter.recycleItemView(idx, view);
            if (recyclePool.size() < maxRecyclePool()) {
                recyclePool.addLast(view);
            }
        }
        boundItems.clear();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int horizontalInset = SimpleScreen.dp(getContext(), 8);
        int maxAvailable = SimpleScreen.dp(getContext(), 1440);
        float rawDensity = getResources().getDisplayMetrics().density;
        GridMetrics metrics = computeMetrics(
                width, referenceWidthOffsetPx, gap, horizontalInset, maxAvailable, rawDensity, density);
        columns = metrics.columns();
        cellSide = metrics.cellSide();

        int sizeSpec = MeasureSpec.makeMeasureSpec(cellSide, MeasureSpec.EXACTLY);
        int attached = getChildCount();
        for (int i = 0; i < attached; i++) {
            getChildAt(i).measure(sizeSpec, sizeSpec);
        }
        int totalCount = virtualAdapter == null
                ? attached
                : virtualAdapter.getLeadingCount() + virtualAdapter.getItemCount();
        int rows = (totalCount + columns - 1) / columns;
        int height = rows == 0 ? 0 : rows * rowStride() - gap;
        setMeasuredDimension(width, resolveSize(height, heightSpec));
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int width = right - left;
        int gridWidth = columns * cellSide + (columns - 1) * gap;
        int start = (width - gridWidth) / 2;
        boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        boolean reduceMotion = MirageViewMotion.isReduceMotion(getContext());
        boolean shouldAnimateDensity = pendingDensityMorph
                && previousDensityCellSide > 0
                && cellSide > 0
                && (previousDensityCellSide != cellSide || lastLaidOutColumns != columns)
                && !reduceMotion;
        int oldDensityCellSide = previousDensityCellSide;
        pendingDensityMorph = false;
        boolean shouldAnimateRelayout = !shouldAnimateDensity
                && animateColumnRelayout
                && lastLaidOutColumns > 0
                && lastLaidOutColumns != columns
                && !reduceMotion;
        lastLaidOutColumns = columns;
        if (virtualAdapter == null) {
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                layoutSlotWithOptionalMotion(
                        child, i, start, rtl, shouldAnimateRelayout, shouldAnimateDensity, oldDensityCellSide);
            }
            return;
        }
        int leadingCount = attachedLeading.size();
        for (int i = 0; i < leadingCount; i++) {
            layoutSlotWithOptionalMotion(
                    attachedLeading.get(i), i, start, rtl,
                    shouldAnimateRelayout, shouldAnimateDensity, oldDensityCellSide);
        }
        for (int i = 0; i < boundItems.size(); i++) {
            int itemIndex = boundItems.keyAt(i);
            View child = boundItems.valueAt(i);
            if (itemIndex == draggingItemIndex && child == draggedView) {
                layoutAtPosition(child, leadingCount + itemIndex, start, rtl);
                applyDragVisualTranslation();
            } else {
                layoutSlotWithOptionalMotion(
                        child, leadingCount + itemIndex, start, rtl,
                        shouldAnimateRelayout, shouldAnimateDensity, oldDensityCellSide);
            }
        }
    }

    private void layoutSlotWithOptionalMotion(
            View child,
            int pos,
            int start,
            boolean rtl,
            boolean animateRelayout,
            boolean animateDensity,
            int oldDensityCellSide) {
        if (animateDensity) {
            if (child.getWidth() > 0 && child.getHeight() > 0) {
                float oldCenterX = child.getLeft() + child.getTranslationX() + oldDensityCellSide / 2f;
                float oldCenterY = child.getTop() + child.getTranslationY() + oldDensityCellSide / 2f;
                layoutAtPosition(child, pos, start, rtl);
                float newCenterX = child.getLeft() + cellSide / 2f;
                float newCenterY = child.getTop() + cellSide / 2f;
                float dx = oldCenterX - newCenterX;
                float dy = oldCenterY - newCenterY;
                float startScale = Math.max(0.55f, Math.min(1.65f, (float) oldDensityCellSide / cellSide));
                child.animate().cancel();
                MirageViewMotion.cancelViewSprings(child);
                child.setAlpha(1f);
                child.setTranslationX(dx);
                child.setTranslationY(dy);
                child.setScaleX(startScale);
                child.setScaleY(startScale);
                MirageViewMotion.springTranslation(
                        child, 0f, 0f, MirageViewMotion.SNAPPY_DAMPING, 440f, null);
                MirageViewMotion.springScale(
                        child, 1f, MirageViewMotion.SNAPPY_DAMPING, 440f, null);
            } else {
                layoutAtPosition(child, pos, start, rtl);
                child.animate().cancel();
                MirageViewMotion.cancelViewSprings(child);
                child.setAlpha(0f);
                child.setScaleX(0.88f);
                child.setScaleY(0.88f);
                child.animate()
                        .alpha(1f)
                        .setDuration(180L)
                        .setInterpolator(MirageViewMotion.SILKY_EASE)
                        .start();
                MirageViewMotion.springScale(
                        child, 1f, MirageViewMotion.SNAPPY_DAMPING, 460f, null);
            }
            return;
        }
        if (!animateRelayout || child.getWidth() <= 0 || child.getHeight() <= 0) {
            layoutAtPosition(child, pos, start, rtl);
            return;
        }
        float oldVisualX = child.getLeft() + child.getTranslationX();
        float oldVisualY = child.getTop() + child.getTranslationY();
        layoutAtPosition(child, pos, start, rtl);
        float dx = oldVisualX - child.getLeft();
        float dy = oldVisualY - child.getTop();
        if (Math.abs(dx) > 1f || Math.abs(dy) > 1f) {
            MirageViewMotion.cancelTranslationSpring(child);
            child.setTranslationX(dx);
            child.setTranslationY(dy);
            MirageViewMotion.springTranslation(
                    child, 0f, 0f, MirageViewMotion.SNAPPY_DAMPING, MirageViewMotion.SNAPPY_STIFFNESS, null);
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            armedItemIndex = -1;
            armedSelectIndex = -1;
            activePointerId = ev.getPointerId(0);
            lastTouchRawX = ev.getRawX();
            lastTouchRawY = ev.getRawY();
            downRawX = lastTouchRawX;
            downRawY = lastTouchRawY;
            downSelectIndex = multiSelectGestureActive && dragSelectCallbacks != null
                    ? hitTestSelectableItemAtRaw(lastTouchRawX, lastTouchRawY, false)
                    : -1;
            if (draggingItemIndex >= 0) {
                finishActiveDrag(true);
            }
            if (dragSelectAnchorIndex >= 0) {
                finishDragSelect();
            }
            return super.dispatchTouchEvent(ev);
        }

        if (action == MotionEvent.ACTION_MOVE) {
            int ptrIdx = activePointerId == MotionEvent.INVALID_POINTER_ID
                    ? 0 : ev.findPointerIndex(activePointerId);
            if (ptrIdx >= 0) {
                lastTouchRawX = ev.getRawX(ptrIdx);
                lastTouchRawY = ev.getRawY(ptrIdx);
            } else {
                lastTouchRawX = ev.getRawX();
                lastTouchRawY = ev.getRawY();
            }
            if (draggingItemIndex >= 0) {
                updateDragPosition();
                scheduleAutoScrollIfNeeded();
                return true;
            }
            if (dragSelectAnchorIndex >= 0) {
                updateDragSelectPosition();
                scheduleAutoScrollIfNeeded();
                return true;
            }
            if (armedSelectIndex >= 0) {
                float dx = lastTouchRawX - armedStartRawX;
                float dy = lastTouchRawY - armedStartRawY;
                if (dx * dx + dy * dy >= (float) dragStartSlopPx * dragStartSlopPx) {
                    beginActiveDragSelect(armedSelectIndex, false);
                    return true;
                }
                return true;
            }
            if (armedItemIndex >= 0) {
                float dx = lastTouchRawX - armedStartRawX;
                float dy = lastTouchRawY - armedStartRawY;
                if (dx * dx + dy * dy >= (float) dragStartSlopPx * dragStartSlopPx) {
                    if (beginActiveDrag(armedItemIndex)) {
                        cancelChildTouchState();
                        updateDragPosition();
                        scheduleAutoScrollIfNeeded();
                        return true;
                    }
                    armedItemIndex = -1;
                } else {
                    return true;
                }
            }
            if (multiSelectGestureActive && dragSelectCallbacks != null && downSelectIndex >= 0) {
                float adx = Math.abs(lastTouchRawX - downRawX);
                float ady = Math.abs(lastTouchRawY - downRawY);
                if (adx >= dragStartSlopPx && adx > ady * 1.35f) {
                    int anchor = downSelectIndex;
                    downSelectIndex = -1;
                    beginActiveDragSelect(anchor, true);
                    return true;
                }
                if (ady >= dragStartSlopPx && ady > adx) {
                    // Vertical scroll gesture: release candidate so ScrollView scrolls smoothly.
                    downSelectIndex = -1;
                }
            }
            return super.dispatchTouchEvent(ev);
        }

        if (action == MotionEvent.ACTION_POINTER_UP) {
            int pointerIndex = ev.getActionIndex();
            int pointerId = ev.getPointerId(pointerIndex);
            if (pointerId == activePointerId) {
                int newIndex = pointerIndex == 0 ? 1 : 0;
                if (newIndex < ev.getPointerCount()) {
                    float nextRawX = ev.getRawX(newIndex);
                    float nextRawY = ev.getRawY(newIndex);
                    dragAnchorRawX += nextRawX - lastTouchRawX;
                    dragAnchorRawY += nextRawY - lastTouchRawY;
                    lastTouchRawX = nextRawX;
                    lastTouchRawY = nextRawY;
                    activePointerId = ev.getPointerId(newIndex);
                } else {
                    activePointerId = MotionEvent.INVALID_POINTER_ID;
                }
            }
            return draggingItemIndex >= 0 || dragSelectAnchorIndex >= 0
                    || super.dispatchTouchEvent(ev);
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            activePointerId = MotionEvent.INVALID_POINTER_ID;
            downSelectIndex = -1;
            if (draggingItemIndex >= 0) {
                finishActiveDrag(action == MotionEvent.ACTION_CANCEL);
                return true;
            }
            if (dragSelectAnchorIndex >= 0) {
                finishDragSelect();
                return true;
            }
            if (armedItemIndex >= 0 || armedSelectIndex >= 0) {
                armedItemIndex = -1;
                armedSelectIndex = -1;
                ViewParent parent = getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(false);
                }
            }
            return super.dispatchTouchEvent(ev);
        }

        return super.dispatchTouchEvent(ev);
    }

    private void beginActiveDragSelect(int anchorIndex, boolean toggleAnchor) {
        armedSelectIndex = -1;
        armedItemIndex = -1;
        downSelectIndex = -1;
        dragSelectAnchorIndex = anchorIndex;
        dragSelectLastIndex = anchorIndex;
        ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(true);
        }
        cancelChildTouchState();
        if (dragSelectCallbacks != null) {
            dragSelectCallbacks.onDragSelectStarted(anchorIndex, toggleAnchor);
        }
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        updateDragSelectPosition();
        scheduleAutoScrollIfNeeded();
    }

    private void updateDragSelectPosition() {
        if (dragSelectAnchorIndex < 0 || dragSelectCallbacks == null) {
            return;
        }
        int targetIndex = hitTestSelectableItemAtRaw(lastTouchRawX, lastTouchRawY, true);
        if (targetIndex >= 0 && targetIndex != dragSelectLastIndex) {
            dragSelectLastIndex = targetIndex;
            dragSelectCallbacks.onDragSelectRangeChanged(dragSelectAnchorIndex, targetIndex);
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    private void finishDragSelect() {
        removeCallbacks(autoScrollTick);
        autoScrollPosted = false;
        dragSelectAnchorIndex = -1;
        dragSelectLastIndex = -1;
        ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(false);
        }
        if (dragSelectCallbacks != null) {
            dragSelectCallbacks.onDragSelectFinished();
        }
    }

    private boolean beginActiveDrag(int itemIndex) {
        View target = boundItems.get(itemIndex);
        if (target == null || dragCallbacks == null || virtualAdapter == null) {
            return false;
        }
        armedItemIndex = -1;
        dragStartIndex = itemIndex;
        draggingItemIndex = itemIndex;
        draggedView = target;
        dragAnchorRawX = lastTouchRawX;
        dragAnchorRawY = lastTouchRawY;
        dragOriginLeft = target.getLeft();
        dragOriginTop = target.getTop();
        dragOriginScrollY = dragScrollHost != null ? dragScrollHost.getScrollY() : 0;

        target.animate().cancel();
        MirageViewMotion.cancelViewSprings(target);
        target.setTag(R.id.tag_tile_dragging, Boolean.TRUE);
        target.bringToFront();
        target.setElevation(dragElevationPx);
        target.animate()
                .alpha(0.94f)
                .setDuration(130L)
                .start();
        MirageViewMotion.springScale(target, 1.06f, MirageViewMotion.BOUNCY_DAMPING, 560f, null);
        dragCallbacks.onDragStarted(itemIndex);
        return true;
    }

    private void cancelChildTouchState() {
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0);
        try {
            super.dispatchTouchEvent(cancel);
        } finally {
            cancel.recycle();
        }
    }

    private void updateDragPosition() {
        if (draggingItemIndex < 0 || draggedView == null || virtualAdapter == null) {
            return;
        }
        int curScrollY = dragScrollHost != null ? dragScrollHost.getScrollY() : 0;
        float desiredLeft = dragOriginLeft + (lastTouchRawX - dragAnchorRawX);
        float desiredTop = dragOriginTop + (lastTouchRawY - dragAnchorRawY) + (curScrollY - dragOriginScrollY);
        draggedView.setTranslationX(desiredLeft - draggedView.getLeft());
        draggedView.setTranslationY(desiredTop - draggedView.getTop());

        float centerX = desiredLeft + cellSide / 2f;
        float centerY = desiredTop + cellSide / 2f;
        boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        int targetIndex = hitTestItemSlot(
                centerX,
                centerY,
                getWidth(),
                columns,
                cellSide,
                gap,
                attachedLeading.size(),
                virtualAdapter.getItemCount(),
                rtl);
        if (targetIndex >= 0 && targetIndex != draggingItemIndex) {
            int fromIndex = draggingItemIndex;
            draggingItemIndex = targetIndex;
            if (dragCallbacks != null) {
                dragCallbacks.onDragMoved(fromIndex, targetIndex);
            }
            moveBoundItem(fromIndex, targetIndex);
            applyDragVisualTranslation();
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    private void applyDragVisualTranslation() {
        if (draggingItemIndex < 0 || draggedView == null) {
            return;
        }
        int curScrollY = dragScrollHost != null ? dragScrollHost.getScrollY() : 0;
        float desiredLeft = dragOriginLeft + (lastTouchRawX - dragAnchorRawX);
        float desiredTop = dragOriginTop + (lastTouchRawY - dragAnchorRawY) + (curScrollY - dragOriginScrollY);
        draggedView.setTranslationX(desiredLeft - draggedView.getLeft());
        draggedView.setTranslationY(desiredTop - draggedView.getTop());
    }

    private void moveBoundItem(int fromIndex, int toIndex) {
        if (fromIndex == toIndex || cellSide <= 0 || columns <= 0) {
            return;
        }
        int leadingCount = attachedLeading.size();
        int gridWidth = columns * cellSide + (columns - 1) * gap;
        int startX = (getWidth() - gridWidth) / 2;
        boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;

        View moving = boundItems.get(fromIndex);
        boundItems.remove(fromIndex);
        if (fromIndex < toIndex) {
            for (int i = fromIndex + 1; i <= toIndex; i++) {
                View shifted = boundItems.get(i);
                if (shifted == null) {
                    continue;
                }
                boundItems.remove(i);
                int nextIdx = i - 1;
                boundItems.put(nextIdx, shifted);
                animateRelayoutSlot(shifted, leadingCount + nextIdx, startX, rtl);
            }
        } else {
            for (int i = fromIndex - 1; i >= toIndex; i--) {
                View shifted = boundItems.get(i);
                if (shifted == null) {
                    continue;
                }
                boundItems.remove(i);
                int nextIdx = i + 1;
                boundItems.put(nextIdx, shifted);
                animateRelayoutSlot(shifted, leadingCount + nextIdx, startX, rtl);
            }
        }
        if (moving != null) {
            boundItems.put(toIndex, moving);
            layoutAtPosition(moving, leadingCount + toIndex, startX, rtl);
            moving.bringToFront();
        }
        invalidate();
    }

    private void animateRelayoutSlot(View child, int slotPos, int startX, boolean rtl) {
        float visualX = child.getLeft() + child.getTranslationX();
        float visualY = child.getTop() + child.getTranslationY();
        layoutAtPosition(child, slotPos, startX, rtl);
        child.animate().cancel();
        child.setTranslationX(visualX - child.getLeft());
        child.setTranslationY(visualY - child.getTop());
        MirageViewMotion.springTranslation(
                child, 0f, 0f, MirageViewMotion.SNAPPY_DAMPING, 520f, null);
    }

    private void finishActiveDrag(boolean cancelled) {
        removeCallbacks(autoScrollTick);
        autoScrollPosted = false;
        int startIdx = dragStartIndex;
        int endIdx = draggingItemIndex;
        View settling = draggedView;
        dragStartIndex = -1;
        draggingItemIndex = -1;
        draggedView = null;

        ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(false);
        }
        if (settling != null) {
            settling.setTag(R.id.tag_tile_dragging, null);
            settling.animate().cancel();
            settling.animate()
                    .alpha(1f)
                    .setDuration(REORDER_ANIM_MS)
                    .start();
            MirageViewMotion.springScale(
                    settling, 1f, MirageViewMotion.BOUNCY_DAMPING, MirageViewMotion.BOUNCY_STIFFNESS, null);
            MirageViewMotion.springTranslation(
                    settling,
                    0f,
                    0f,
                    MirageViewMotion.BOUNCY_DAMPING,
                    MirageViewMotion.BOUNCY_STIFFNESS,
                    () -> settling.setElevation(0f));
        }
        if (dragCallbacks != null && startIdx >= 0 && endIdx >= 0) {
            dragCallbacks.onDragFinished(startIdx, endIdx, cancelled);
        }
    }

    private int computeAutoScrollDelta() {
        if ((draggingItemIndex < 0 && dragSelectAnchorIndex < 0) || dragScrollHost == null) {
            return 0;
        }
        dragScrollHost.getLocationOnScreen(scrollHostLocation);
        int hostTop = scrollHostLocation[1];
        int hostBottom = hostTop + dragScrollHost.getHeight();
        if (hostBottom <= hostTop) {
            return 0;
        }
        if (lastTouchRawY < hostTop + autoScrollEdgePx && dragScrollHost.canScrollVertically(-1)) {
            float ratio = Math.min(
                    1f, Math.max(0.15f, (hostTop + autoScrollEdgePx - lastTouchRawY) / autoScrollEdgePx));
            return -Math.max(2, Math.round(autoScrollMaxStepPx * ratio));
        }
        if (lastTouchRawY > hostBottom - autoScrollEdgePx && dragScrollHost.canScrollVertically(1)) {
            float ratio = Math.min(
                    1f, Math.max(0.15f, (lastTouchRawY - (hostBottom - autoScrollEdgePx)) / autoScrollEdgePx));
            return Math.max(2, Math.round(autoScrollMaxStepPx * ratio));
        }
        return 0;
    }

    private void scheduleAutoScrollIfNeeded() {
        if (autoScrollPosted || (draggingItemIndex < 0 && dragSelectAnchorIndex < 0)) {
            return;
        }
        if (computeAutoScrollDelta() != 0) {
            autoScrollPosted = true;
            postOnAnimation(autoScrollTick);
        }
    }

    private void runAutoScrollTick() {
        autoScrollPosted = false;
        if ((draggingItemIndex < 0 && dragSelectAnchorIndex < 0) || dragScrollHost == null) {
            return;
        }
        int delta = computeAutoScrollDelta();
        if (delta == 0) {
            return;
        }
        int before = dragScrollHost.getScrollY();
        dragScrollHost.scrollBy(0, delta);
        if (dragScrollHost.getScrollY() != before) {
            if (draggingItemIndex >= 0) {
                if (dragCallbacks != null) {
                    dragCallbacks.onDragAutoScroll();
                }
                updateDragPosition();
            } else if (dragSelectAnchorIndex >= 0) {
                if (dragSelectCallbacks != null) {
                    dragSelectCallbacks.onDragSelectAutoScroll();
                }
                updateDragSelectPosition();
            }
            autoScrollPosted = true;
            postOnAnimation(autoScrollTick);
        }
    }

    private static void resetTileTransform(View view) {
        view.setTag(R.id.tag_tile_dragging, null);
        view.animate().cancel();
        MirageViewMotion.cancelViewSprings(view);
        view.setTranslationX(0f);
        view.setTranslationY(0f);
        view.setScaleX(1f);
        view.setScaleY(1f);
        view.setAlpha(1f);
        view.setElevation(0f);
    }

    private void layoutAtPosition(View child, int pos, int start, boolean rtl) {
        int column = pos % columns;
        int x = start + (rtl ? columns - 1 - column : column) * rowStride();
        int y = (pos / columns) * rowStride();
        child.layout(x, y, x + cellSide, y + cellSide);
    }

    @Override protected LayoutParams generateDefaultLayoutParams() {
        return new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
    }
}
