package cn.mirage.steam;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Encodes an OR within a category without weakening the AND between categories. */
record WorkshopTagFilter(List<String> requiredTags, List<String> excludedTags) {
    static final List<String> KNOWN_TYPES = List.of("Video", "Scene", "Web", "Preset");
    static final List<String> KNOWN_RATINGS = List.of("Everyone", "Questionable", "Mature");
    private static final WorkshopTagFilter ALL = new WorkshopTagFilter(List.of(), List.of());

    static WorkshopTagFilter types(String[] selection) {
        return categorical(selection, KNOWN_TYPES);
    }

    static WorkshopTagFilter ratings(String[] selection) {
        return categorical(selection, KNOWN_RATINGS);
    }

    private static WorkshopTagFilter categorical(String[] selection, List<String> knownTags) {
        Set<String> selected = normalized(selection);
        if (selected.isEmpty()) {
            return ALL;
        }
        boolean includesUnknown = selected.contains("unknown");
        List<String> included = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        for (String tag : knownTags) {
            if (selected.contains(tag.toLowerCase(Locale.ROOT))) {
                included.add(tag);
            } else if (includesUnknown) {
                excluded.add(tag);
            }
        }
        // Unknown has no required tag. Adding required known tags here would eliminate it.
        return includesUnknown
                ? new WorkshopTagFilter(List.of(), List.copyOf(excluded))
                : new WorkshopTagFilter(List.copyOf(included), List.of());
    }

    static List<String> categories(String[] selection) {
        if (selection == null) {
            return List.of();
        }
        var tags = new LinkedHashSet<String>();
        for (String tag : selection) {
            if (tag != null && !tag.isBlank()) {
                tags.add(tag.trim());
            }
        }
        return List.copyOf(tags);
    }

    private static Set<String> normalized(String[] selection) {
        if (selection == null) {
            return Set.of();
        }
        var selected = new LinkedHashSet<String>();
        for (String value : selection) {
            if (value == null || value.isBlank()) {
                continue;
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            if ("all".equals(normalized)) {
                return Set.of();
            }
            selected.add(normalized);
        }
        return selected;
    }
}
