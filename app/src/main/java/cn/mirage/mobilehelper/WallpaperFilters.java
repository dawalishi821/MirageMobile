package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.widget.LinearLayout;
import java.util.Arrays;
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

    static boolean matches(WorkshopTasks.Downloaded item, String type, String rating) {
        if (item == null) {
            return false;
        }
        String t = type == null ? "" : type;
        String r = rating == null ? "" : rating;
        boolean typeMatches = t.isEmpty() || t.equals(item.type)
                || ("unknown".equals(t) && !Arrays.asList(TYPES).contains(item.type));
        return typeMatches && (r.isEmpty() || r.equals(item.rating));
    }

    static boolean canConvert(String type) {
        return "video".equals(type) || "scene".equals(type) || "web".equals(type);
    }
}
