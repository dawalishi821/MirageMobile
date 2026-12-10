package cn.mirage.mobilehelper;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Persists user-defined drag-and-drop ordering of local downloaded wallpapers.
 * Newly downloaded or imported wallpapers not yet recorded appear first (newest-first),
 * followed by all recorded wallpapers in the user's saved custom order.
 */
final class DownloadedLibraryOrder {
    private static final String PREFS_NAME = "downloaded-library-order";
    private static final String KEY_ORDER = "order";

    private DownloadedLibraryOrder() {}

    static List<String> load(@Nullable Context context) {
        if (context == null) {
            return Collections.emptyList();
        }
        String raw = prefs(context).getString(KEY_ORDER, "");
        return parseJson(raw);
    }

    static void save(@Nullable Context context, @Nullable List<String> ids) {
        if (context == null) {
            return;
        }
        if (ids == null || ids.isEmpty()) {
            prefs(context).edit().remove(KEY_ORDER).apply();
            return;
        }
        JSONArray array = new JSONArray();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String id : ids) {
            if (id != null && !id.isEmpty() && seen.add(id)) {
                array.put(id);
            }
        }
        prefs(context).edit().putString(KEY_ORDER, array.toString()).apply();
    }

    static List<String> parseJson(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            JSONArray array = new JSONArray(raw);
            List<String> result = new ArrayList<>(array.length());
            Set<String> seen = new HashSet<>(array.length() * 2);
            for (int i = 0; i < array.length(); i++) {
                String id = array.optString(i, "");
                if (!id.isEmpty() && seen.add(id)) {
                    result.add(id);
                }
            }
            return result;
        } catch (Exception ignored) {
            // Corrupt or legacy preference payload; fall back to default order.
            return Collections.emptyList();
        }
    }

    /**
     * Reorders {@code scanned} items according to {@code savedOrder}. Items not present in
     * {@code savedOrder} are kept ahead of saved items in their original scanned order.
     */
    static List<WorkshopTasks.Downloaded> applyOrder(
            @Nullable List<WorkshopTasks.Downloaded> scanned,
            @Nullable List<String> savedOrder) {
        if (scanned == null || scanned.isEmpty()) {
            return Collections.emptyList();
        }
        if (savedOrder == null || savedOrder.isEmpty()) {
            return new ArrayList<>(scanned);
        }
        Map<String, WorkshopTasks.Downloaded> byId = new HashMap<>(scanned.size() * 2);
        for (WorkshopTasks.Downloaded item : scanned) {
            if (item != null && item.id != null && !item.id.isEmpty()) {
                byId.putIfAbsent(item.id, item);
            }
        }
        Set<String> savedSet = new HashSet<>(savedOrder);
        List<WorkshopTasks.Downloaded> ordered = new ArrayList<>(scanned.size());
        Set<String> added = new HashSet<>(scanned.size() * 2);

        // Keep newly arrived items at the top so recent downloads remain immediately visible.
        for (WorkshopTasks.Downloaded item : scanned) {
            if (item != null && item.id != null && !savedSet.contains(item.id) && added.add(item.id)) {
                ordered.add(item);
            }
        }
        for (String id : savedOrder) {
            WorkshopTasks.Downloaded item = byId.get(id);
            if (item != null && added.add(id)) {
                ordered.add(item);
            }
        }
        return ordered;
    }

    /**
     * Moves {@code sourceId} to the slot currently occupied by {@code targetId} in {@code fullOrder}.
     * Works identically whether the grid is unfiltered or displaying a filtered subset.
     */
    static List<String> moveId(
            @Nullable List<String> fullOrder,
            @Nullable String sourceId,
            @Nullable String targetId) {
        if (fullOrder == null || fullOrder.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> copy = new ArrayList<>(fullOrder.size());
        Set<String> seen = new HashSet<>(fullOrder.size() * 2);
        for (String id : fullOrder) {
            if (id != null && !id.isEmpty() && seen.add(id)) {
                copy.add(id);
            }
        }
        if (sourceId == null || targetId == null || sourceId.equals(targetId)) {
            return copy;
        }
        int fromIdx = copy.indexOf(sourceId);
        int toIdx = copy.indexOf(targetId);
        if (fromIdx < 0 || toIdx < 0 || fromIdx == toIdx) {
            return copy;
        }
        String moved = copy.remove(fromIdx);
        copy.add(toIdx, moved);
        return copy;
    }

    static List<String> extractIds(@Nullable List<WorkshopTasks.Downloaded> items) {
        if (items == null || items.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> ids = new ArrayList<>(items.size());
        for (WorkshopTasks.Downloaded item : items) {
            if (item != null && item.id != null && !item.id.isEmpty()) {
                ids.add(item.id);
            }
        }
        return ids;
    }

    static List<String> pruneMissing(@Nullable List<String> savedOrder, @Nullable Collection<String> existingIds) {
        if (savedOrder == null || savedOrder.isEmpty() || existingIds == null || existingIds.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> valid = existingIds instanceof Set<String> s ? s : new HashSet<>(existingIds);
        List<String> kept = new ArrayList<>(savedOrder.size());
        for (String id : savedOrder) {
            if (id != null && valid.contains(id)) {
                kept.add(id);
            }
        }
        return kept;
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        return (app != null ? app : context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
