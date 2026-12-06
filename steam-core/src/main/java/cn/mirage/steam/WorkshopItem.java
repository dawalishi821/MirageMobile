package cn.mirage.steam;

import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.PublishedFileDetails;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/** Immutable metadata snapshot for a Steam Workshop wallpaper item. */
public final class WorkshopItem {
    private static final List<String> TYPE_TAGS = WorkshopTagFilter.KNOWN_TYPES.stream()
            .map(tag -> tag.toLowerCase(Locale.ROOT))
            .toList();
    private static final Map<String, String> RATINGS = WorkshopTagFilter.KNOWN_RATINGS.stream()
            .collect(Collectors.toUnmodifiableMap(tag -> tag.toLowerCase(Locale.ROOT), tag -> tag));

    public final String id;
    public final String title;
    public final String preview;
    public final String description;
    public final String type;
    public final String creatorSteamId;
    public final String rating;
    public final String animatedPreview;
    public final long size;
    public final List<String> tags;

    WorkshopItem(PublishedFileDetails detail) {
        id = Long.toUnsignedString(detail.getPublishedfileid());
        creatorSteamId = Long.toUnsignedString(detail.getCreator());
        title = detail.getTitle();
        preview = detail.getPreviewUrl();
        description = detail.getFileDescription().isEmpty()
                ? detail.getShortDescription()
                : detail.getFileDescription();
        size = detail.getFileSize();
        List<String> values = new ArrayList<>(detail.getTagsCount());
        int typeIndex = TYPE_TAGS.size();
        String detectedRating = "";
        for (var tag : detail.getTagsList()) {
            String value = tag.getTag();
            values.add(value);
            String normalized = value.toLowerCase(Locale.ROOT);
            int index = TYPE_TAGS.indexOf(normalized);
            if (index >= 0) {
                typeIndex = Math.min(typeIndex, index);
            }
            if (detectedRating.isEmpty()) {
                detectedRating = RATINGS.getOrDefault(normalized, "");
            }
        }
        tags = Collections.unmodifiableList(values);
        rating = detectedRating;
        // Preserve the previous Video > Scene > Web precedence for inconsistent metadata.
        type = typeIndex < TYPE_TAGS.size() ? TYPE_TAGS.get(typeIndex) : "unknown";
        animatedPreview = isAnimation(preview)
                ? preview
                : detail.getPreviewsList().stream()
                        .filter(asset -> isAnimation(asset.getFilename()) || isAnimation(asset.getUrl()))
                        .map(PublishedFileDetails.Preview::getUrl)
                        .filter(url -> !url.isEmpty())
                        .findFirst()
                        .orElse(preview);
    }

    private static boolean isAnimation(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        int end = url.length();
        int query = url.indexOf('?');
        int fragment = url.indexOf('#');
        if (query >= 0) {
            end = query;
        }
        if (fragment >= 0) {
            end = Math.min(end, fragment);
        }
        String path = url.substring(0, end).toLowerCase(Locale.ROOT);
        return path.endsWith(".gif") || path.endsWith(".webp");
    }
}
