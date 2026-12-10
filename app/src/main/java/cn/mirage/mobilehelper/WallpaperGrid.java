package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.SparseArray;
import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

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

    record GridMetrics(int columns, int cellSide) {}

    private final int gap;
    private Density density;
    private int referenceWidthOffsetPx;
    private int columns = 1;
    private int cellSide;
    private VirtualAdapter virtualAdapter;
    private final List<View> attachedLeading = new ArrayList<>();
    private final SparseArray<View> boundItems = new SparseArray<>();
    private final ArrayDeque<View> recyclePool = new ArrayDeque<>();
    private boolean suppressVirtualRelayout;

    WallpaperGrid(Context context) {
        super(context);
        gap = SimpleScreen.dp(context, 10);
        density = Density.load(context);
    }

    void setDensity(Density next) {
        Density clean = next != null ? next : Density.COMFORTABLE;
        if (density != clean) {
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
        recycleAllBoundItems();
        attachedLeading.clear();
        removeAllViews();
        attachLeadingViews();
        requestLayout();
    }

    void clearVirtualPool() {
        recycleAllBoundItems();
        attachedLeading.clear();
        removeAllViews();
        recyclePool.clear();
    }

    View getBoundItemView(int itemIndex) {
        return boundItems.get(itemIndex);
    }

    void forEachBoundItem(java.util.function.BiConsumer<Integer, View> action) {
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
            // 1. Recycle items that moved outside [start, end).
            for (int i = boundItems.size() - 1; i >= 0; i--) {
                int idx = boundItems.keyAt(i);
                if (idx < start || idx >= end) {
                    View view = boundItems.valueAt(i);
                    boundItems.removeAt(i);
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
                virtualAdapter.bindItemView(idx, view);
                boundItems.put(idx, view);
                addView(view);
                if (canLayoutNow) {
                    view.measure(sizeSpec, sizeSpec);
                    layoutAtPosition(view, leadingCount + idx, startX, rtl);
                }
                changed = true;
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
        if (virtualAdapter == null) {
            for (int i = 0; i < getChildCount(); i++) {
                layoutAtPosition(getChildAt(i), i, start, rtl);
            }
            return;
        }
        int leadingCount = attachedLeading.size();
        for (int i = 0; i < leadingCount; i++) {
            layoutAtPosition(attachedLeading.get(i), i, start, rtl);
        }
        for (int i = 0; i < boundItems.size(); i++) {
            int itemIndex = boundItems.keyAt(i);
            layoutAtPosition(boundItems.valueAt(i), leadingCount + itemIndex, start, rtl);
        }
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
