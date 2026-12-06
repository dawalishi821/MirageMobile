package cn.mirage.mobilehelper;

import android.content.Context;
import android.util.SparseArray;
import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Measures previews in whole pixels so even incomplete rows use identical squares. */
final class WallpaperGrid extends ViewGroup {
    private static final int MAX_RECYCLE_POOL = 24;

    interface VirtualAdapter {
        int getLeadingCount();
        View getLeadingView(int index);
        int getItemCount();
        View createItemView();
        void bindItemView(int itemIndex, View view);
        void recycleItemView(int itemIndex, View view);
    }

    private final int gap;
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
                    if (recyclePool.size() < MAX_RECYCLE_POOL) {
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
            if (recyclePool.size() < MAX_RECYCLE_POOL) {
                recyclePool.addLast(view);
            }
        }
        boundItems.clear();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int available = Math.max(
                0, Math.min(width - 2 * SimpleScreen.dp(getContext(), 8), SimpleScreen.dp(getContext(), 1440)));
        if (available < SimpleScreen.dp(getContext(), 280)) {
            columns = 1;
        } else if (width < SimpleScreen.dp(getContext(), 600)) {
            columns = 2;
        } else {
            columns = Math.min(
                    6, 3 + (width - SimpleScreen.dp(getContext(), 600)) / SimpleScreen.dp(getContext(), 220));
        }
        cellSide = (available - (columns - 1) * gap) / columns;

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
