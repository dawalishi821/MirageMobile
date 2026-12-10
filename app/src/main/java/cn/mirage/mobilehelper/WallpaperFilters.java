package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.widget.LinearLayout;
import androidx.annotation.Nullable;
import java.util.Locale;

final class WallpaperFilters {
    static final String[] TYPES = {"", "video", "scene", "web", "preset", "unknown"};
    static final String[] RATINGS = {"", "Everyone", "Questionable", "Mature", "Unknown"};

    private WallpaperFilters() {}

    static String[] typeLabels() {
        return new String[]{
                AppLocale.tr("全部类型", "All types"),
                AppLocale.tr("视频", "Video"),
                AppLocale.tr("场景", "Scene"),
                AppLocale.tr("网页", "Web"),
                AppLocale.tr("预设", "Preset"),
                AppLocale.tr("其他", "Other")
        };
    }

    static String[] ratingLabels() {
        return new String[]{
                AppLocale.tr("全部分级", "All ratings"),
                AppLocale.tr("全年龄", "Everyone"),
                AppLocale.tr("轻度裸露", "Questionable"),
                AppLocale.tr("成人", "Mature"),
                AppLocale.tr("未分级", "Unrated")
        };
    }

    static MiuixSelect selector(SimpleScreen screen, LinearLayout parent, String label, String[] values) {
        MiuixSelect selector = new MiuixSelect(screen, label, values);
        parent.addView(selector, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        return selector;
    }

    static String rating(String value) {
        if (value == null) {
            return "Unknown";
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "everyone" -> "Everyone";
            case "questionable" -> "Questionable";
            case "mature" -> "Mature";
            default -> "Unknown";
        };
    }

    static String label(String type) {
        String[] labels = typeLabels();
        if (type == null) {
            return labels[labels.length - 1];
        }
        for (int index = 1; index < TYPES.length; index++) {
            if (TYPES[index].equals(type)) {
                return labels[index];
            }
        }
        return labels[labels.length - 1];
    }

    static String ratingLabel(String rating) {
        String[] labels = ratingLabels();
        if (rating == null) {
            return labels[labels.length - 1];
        }
        for (int index = 1; index < RATINGS.length; index++) {
            if (RATINGS[index].equals(rating)) {
                return labels[index];
            }
        }
        return labels[labels.length - 1];
    }

    static boolean isAllSelection(@Nullable int[] selection) {
        return selection == null || selection.length == 0 || (selection.length == 1 && selection[0] == 0);
    }

    static int[] normalizeSelection(@Nullable int[] indices, int size) {
        if (indices == null || size <= 0) {
            return new int[]{0};
        }
        boolean[] seen = new boolean[size];
        int count = 0;
        for (int index : indices) {
            if (index == 0) {
                return new int[]{0};
            }
            if (index > 0 && index < size && !seen[index]) {
                seen[index] = true;
                count++;
            }
        }
        if (count == 0) {
            return new int[]{0};
        }
        int[] result = new int[count];
        int pos = 0;
        for (int i = 1; i < size; i++) {
            if (seen[i]) {
                result[pos++] = i;
            }
        }
        return result;
    }

    private static boolean matchesType(@Nullable String itemType, @Nullable String filterType) {
        if (filterType == null || filterType.isEmpty()) {
            return true;
        }
        String actual = itemType == null ? "" : itemType.trim().toLowerCase(Locale.ROOT);
        if ("unknown".equals(filterType)) {
            return !"video".equals(actual) && !"scene".equals(actual)
                    && !"web".equals(actual) && !"preset".equals(actual);
        }
        return filterType.equals(actual);
    }

    private static boolean matchesRating(@Nullable String itemRating, @Nullable String filterRating) {
        if (filterRating == null || filterRating.isEmpty()) {
            return true;
        }
        return filterRating.equals(rating(itemRating));
    }

    static boolean matches(WorkshopTasks.Downloaded item, String type, String rating) {
        if (item == null) {
            return false;
        }
        return matchesType(item.type, type) && matchesRating(item.rating, rating);
    }

    static boolean matches(
            WorkshopTasks.Downloaded item,
            @Nullable int[] typeIndices,
            @Nullable int[] ratingIndices) {
        if (item == null) {
            return false;
        }
        boolean typeMatches;
        if (isAllSelection(typeIndices)) {
            typeMatches = true;
        } else {
            typeMatches = false;
            for (int index : typeIndices) {
                if (index == 0) {
                    typeMatches = true;
                    break;
                }
                if (index > 0 && index < TYPES.length && matchesType(item.type, TYPES[index])) {
                    typeMatches = true;
                    break;
                }
            }
        }
        if (!typeMatches) {
            return false;
        }
        if (isAllSelection(ratingIndices)) {
            return true;
        }
        for (int index : ratingIndices) {
            if (index == 0) {
                return true;
            }
            if (index > 0 && index < RATINGS.length && matchesRating(item.rating, RATINGS[index])) {
                return true;
            }
        }
        return false;
    }

    static String formatSelectionSummary(@Nullable int[] selection, String[] labels) {
        if (isAllSelection(selection) || labels == null || labels.length == 0) {
            return "";
        }
        String sep = AppLocale.isEnglish() ? " / " : "、";
        StringBuilder sb = new StringBuilder();
        for (int index : selection) {
            if (index > 0 && index < labels.length) {
                if (sb.length() > 0) {
                    sb.append(sep);
                }
                sb.append(labels[index]);
            }
        }
        return sb.toString();
    }

    static boolean canConvert(String type) {
        return "video".equals(type) || "scene".equals(type) || "web".equals(type);
    }
}
