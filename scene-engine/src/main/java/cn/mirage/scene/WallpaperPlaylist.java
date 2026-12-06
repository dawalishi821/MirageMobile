package cn.mirage.scene;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Direct-Boot-safe persistent wallpaper playlist and rotation scheduler shared between the main
 * app UI and {@link MirageVideoWallpaperService}.
 */
public final class WallpaperPlaylist {
    public static final String ACTION_PLAYLIST_UPDATED = "cn.mirage.scene.ACTION_PLAYLIST_UPDATED";
    public static final String ACTION_PLAYLIST_NEXT = "cn.mirage.scene.ACTION_PLAYLIST_NEXT";

    public static final int MODE_SEQUENTIAL = 0;
    public static final int MODE_RANDOM = 1;
    public static final int MODE_TIME_OF_DAY = 2;

    public static final int DEFAULT_INTERVAL_MINUTES = 30;
    public static final int MIN_INTERVAL_MINUTES = 1;
    public static final int MAX_INTERVAL_MINUTES = 1440;
    public static final long MIN_UNLOCK_COOLDOWN_MS = 3000L;
    public static final String FILE_NAME = "playlist.json";

    private static final String TAG = "MirageScene";
    private static final Object IO_LOCK = new Object();

    public static final class Entry {
        private final String wallpaperId;
        private final String title;
        private final String wallpaperType;
        private final String sourcePath;
        private final long sourceOffset;
        private final long sourceLength;
        private final boolean hasColors;
        private final int colorPrimary;
        private final int colorSecondary;
        private final int colorTertiary;
        private final int colorHints;

        public Entry(
                String wallpaperId,
                String title,
                String wallpaperType,
                String sourcePath,
                long sourceOffset,
                long sourceLength,
                boolean hasColors,
                int colorPrimary,
                int colorSecondary,
                int colorTertiary,
                int colorHints) {
            this.wallpaperId = wallpaperId != null ? wallpaperId : "";
            this.title = title != null ? title : "";
            this.wallpaperType = SceneConfig.normalizeType(wallpaperType);
            this.sourcePath = sourcePath != null ? sourcePath : "";
            this.sourceOffset = Math.max(0L, sourceOffset);
            this.sourceLength = Math.max(0L, sourceLength);
            this.hasColors = hasColors;
            this.colorPrimary = colorPrimary;
            this.colorSecondary = colorSecondary;
            this.colorTertiary = colorTertiary;
            this.colorHints = colorHints;
        }

        public String getWallpaperId() {
            return wallpaperId;
        }

        public String getTitle() {
            return title;
        }

        public String getWallpaperType() {
            return wallpaperType;
        }

        public String getSourcePath() {
            return sourcePath;
        }

        public long getSourceOffset() {
            return sourceOffset;
        }

        public long getSourceLength() {
            return sourceLength;
        }

        public boolean hasColors() {
            return hasColors;
        }

        public int getColorPrimary() {
            return colorPrimary;
        }

        public int getColorSecondary() {
            return colorSecondary;
        }

        public int getColorTertiary() {
            return colorTertiary;
        }

        public int getColorHints() {
            return colorHints;
        }

        public boolean isSourceValid() {
            return !wallpaperId.isEmpty()
                    && SceneConfig.wallpaperSourceExists(
                            wallpaperType, sourcePath, sourceOffset, sourceLength);
        }

        public JSONObject toJson() {
            final JSONObject obj = new JSONObject();
            try {
                obj.put("wallpaperId", wallpaperId);
                obj.put("title", title);
                obj.put("wallpaperType", wallpaperType);
                obj.put("sourcePath", sourcePath);
                obj.put("sourceOffset", sourceOffset);
                obj.put("sourceLength", sourceLength);
                obj.put("hasColors", hasColors);
                obj.put("colorPrimary", colorPrimary);
                obj.put("colorSecondary", colorSecondary);
                obj.put("colorTertiary", colorTertiary);
                obj.put("colorHints", colorHints);
            } catch (JSONException ignored) {
                // Ignored: malformed JSON field falls back to default.
            }
            return obj;
        }

        public static Entry fromJson(JSONObject json) {
            if (json == null) {
                return null;
            }
            final String id = SceneIo.optNonNullString(json, "wallpaperId", "").trim();
            final String path = SceneIo.optNonNullString(json, "sourcePath", "").trim();
            if (id.isEmpty() || path.isEmpty()) {
                return null;
            }
            final boolean hasColors = json.optBoolean("hasColors", false);
            final int p = hasColors ? json.optInt("colorPrimary", 0) : 0;
            final int s = hasColors ? json.optInt("colorSecondary", p) : 0;
            final int t = hasColors ? json.optInt("colorTertiary", s) : 0;
            final int hints = hasColors ? json.optInt("colorHints", 0) : 0;
            return new Entry(
                    id,
                    SceneIo.optNonNullString(json, "title", ""),
                    SceneIo.optNonNullString(json, "wallpaperType", SceneConfig.TYPE_VIDEO),
                    path,
                    json.optLong("sourceOffset", 0L),
                    json.optLong("sourceLength", 0L),
                    hasColors,
                    p,
                    s,
                    t,
                    hints);
        }
    }

    static final class SelectionResult {
        final Entry entry;
        final int validIndex;
        final List<String> nextVisitedIds;

        SelectionResult(Entry entry, int validIndex, List<String> nextVisitedIds) {
            this.entry = entry;
            this.validIndex = validIndex;
            this.nextVisitedIds = nextVisitedIds != null
                    ? Collections.unmodifiableList(new ArrayList<>(nextVisitedIds))
                    : Collections.emptyList();
        }
    }

    private final long revision;
    private final boolean enabled;
    private final int mode;
    private final int intervalMinutes;
    private final boolean changeOnUnlock;
    private final int currentIndex;
    private final long lastSwitchWallMs;
    private final List<String> visitedIds;
    private final List<Entry> entries;

    public WallpaperPlaylist() {
        this(new Builder());
    }

    private WallpaperPlaylist(Builder b) {
        this.revision = Math.max(0L, b.revision);
        this.enabled = b.enabled;
        this.mode = clampMode(b.mode);
        this.intervalMinutes = clampIntervalMinutes(b.intervalMinutes);
        this.changeOnUnlock = b.changeOnUnlock;
        this.currentIndex = b.currentIndex;
        this.lastSwitchWallMs = Math.max(0L, b.lastSwitchWallMs);
        this.visitedIds = Collections.unmodifiableList(new ArrayList<>(b.visitedIds));
        this.entries = Collections.unmodifiableList(new ArrayList<>(b.entries));
    }

    public static final class Builder {
        private long revision = 0L;
        private boolean enabled = false;
        private int mode = MODE_RANDOM;
        private int intervalMinutes = DEFAULT_INTERVAL_MINUTES;
        private boolean changeOnUnlock = false;
        private int currentIndex = -1;
        private long lastSwitchWallMs = 0L;
        private final List<String> visitedIds = new ArrayList<>();
        private final List<Entry> entries = new ArrayList<>();

        public Builder() {}

        private Builder(WallpaperPlaylist src) {
            this.revision = src.revision;
            this.enabled = src.enabled;
            this.mode = src.mode;
            this.intervalMinutes = src.intervalMinutes;
            this.changeOnUnlock = src.changeOnUnlock;
            this.currentIndex = src.currentIndex;
            this.lastSwitchWallMs = src.lastSwitchWallMs;
            this.visitedIds.addAll(src.visitedIds);
            this.entries.addAll(src.entries);
        }

        public Builder revision(long revision) {
            this.revision = revision;
            return this;
        }

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder mode(int mode) {
            this.mode = mode;
            return this;
        }

        public Builder intervalMinutes(int intervalMinutes) {
            this.intervalMinutes = intervalMinutes;
            return this;
        }

        public Builder changeOnUnlock(boolean changeOnUnlock) {
            this.changeOnUnlock = changeOnUnlock;
            return this;
        }

        public Builder currentIndex(int currentIndex) {
            this.currentIndex = currentIndex;
            return this;
        }

        public Builder lastSwitchWallMs(long lastSwitchWallMs) {
            this.lastSwitchWallMs = lastSwitchWallMs;
            return this;
        }

        public Builder visitedIds(List<String> ids) {
            this.visitedIds.clear();
            if (ids != null) {
                for (String id : ids) {
                    if (id != null && !id.isEmpty() && !this.visitedIds.contains(id)) {
                        this.visitedIds.add(id);
                    }
                }
            }
            return this;
        }

        public Builder entries(List<Entry> list) {
            this.entries.clear();
            if (list != null) {
                final Set<String> seen = new HashSet<>(list.size());
                for (Entry e : list) {
                    if (e != null
                            && !e.wallpaperId.isEmpty()
                            && !e.sourcePath.isEmpty()
                            && seen.add(e.wallpaperId)) {
                        this.entries.add(e);
                    }
                }
            }
            return this;
        }

        public WallpaperPlaylist build() {
            return new WallpaperPlaylist(this);
        }
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public static int clampMode(int mode) {
        return (mode >= MODE_SEQUENTIAL && mode <= MODE_TIME_OF_DAY) ? mode : MODE_RANDOM;
    }

    public static int clampIntervalMinutes(int minutes) {
        if (minutes <= 0) {
            return DEFAULT_INTERVAL_MINUTES;
        }
        return Math.max(MIN_INTERVAL_MINUTES, Math.min(MAX_INTERVAL_MINUTES, minutes));
    }

    public long getRevision() {
        return revision;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getMode() {
        return mode;
    }

    public int getIntervalMinutes() {
        return intervalMinutes;
    }

    public boolean isChangeOnUnlock() {
        return changeOnUnlock;
    }

    public int getCurrentIndex() {
        return currentIndex;
    }

    public long getLastSwitchWallMs() {
        return lastSwitchWallMs;
    }

    public List<String> getVisitedIds() {
        return visitedIds;
    }

    public List<Entry> getEntries() {
        return entries;
    }

    public JSONObject toJson() {
        final JSONObject obj = new JSONObject();
        try {
            obj.put("revision", revision);
            obj.put("enabled", enabled);
            obj.put("mode", mode);
            obj.put("intervalMinutes", intervalMinutes);
            obj.put("changeOnUnlock", changeOnUnlock);
            obj.put("currentIndex", currentIndex);
            obj.put("lastSwitchWallMs", lastSwitchWallMs);
            final JSONArray visitedArr = new JSONArray();
            for (String id : visitedIds) {
                visitedArr.put(id);
            }
            obj.put("visitedIds", visitedArr);
            final JSONArray entryArr = new JSONArray();
            for (Entry e : entries) {
                entryArr.put(e.toJson());
            }
            obj.put("entries", entryArr);
        } catch (JSONException ignored) {
            // Ignored: malformed JSON field falls back to default.
        }
        return obj;
    }

    public static WallpaperPlaylist fromJson(JSONObject json) {
        if (json == null) {
            return new WallpaperPlaylist();
        }
        final List<String> visited = new ArrayList<>();
        final JSONArray visitedArr = json.optJSONArray("visitedIds");
        if (visitedArr != null) {
            for (int i = 0; i < visitedArr.length(); i++) {
                if (visitedArr.isNull(i)) {
                    continue;
                }
                final String id = visitedArr.optString(i, "").trim();
                if (!id.isEmpty() && !visited.contains(id)) {
                    visited.add(id);
                }
            }
        }
        final List<Entry> parsedEntries = new ArrayList<>();
        final JSONArray entryArr = json.optJSONArray("entries");
        if (entryArr != null) {
            for (int i = 0; i < entryArr.length(); i++) {
                final Entry entry = Entry.fromJson(entryArr.optJSONObject(i));
                if (entry != null) {
                    parsedEntries.add(entry);
                }
            }
        }
        return new Builder()
                .revision(json.optLong("revision", 0L))
                .enabled(json.optBoolean("enabled", false))
                .mode(json.optInt("mode", MODE_RANDOM))
                .intervalMinutes(json.optInt("intervalMinutes", DEFAULT_INTERVAL_MINUTES))
                .changeOnUnlock(json.optBoolean("changeOnUnlock", false))
                .currentIndex(json.optInt("currentIndex", -1))
                .lastSwitchWallMs(json.optLong("lastSwitchWallMs", 0L))
                .visitedIds(visited)
                .entries(parsedEntries)
                .build();
    }

    public static File playlistFile(Context context) {
        final File dir = VideoWallpaperState.storageDirectory(context);
        return dir == null ? null : new File(dir, FILE_NAME);
    }

    public static WallpaperPlaylist load(Context context) {
        if (context == null) {
            return new WallpaperPlaylist();
        }
        return load(playlistFile(context));
    }

    static WallpaperPlaylist load(File file) {
        if (file == null || !file.isFile() || Files.isSymbolicLink(file.toPath())) {
            return new WallpaperPlaylist();
        }
        try {
            return fromJson(new JSONObject(SceneIo.readUtf8(file)));
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Failed to read wallpaper playlist: " + e.getMessage());
            return new WallpaperPlaylist();
        }
    }

    public boolean save(Context context) {
        if (context == null) {
            return false;
        }
        final boolean saved = save(playlistFile(context));
        if (saved) {
            notifyPlaylistUpdated(context);
        }
        return saved;
    }

    boolean save(File file) {
        if (file == null) {
            return false;
        }
        return SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> SceneIo.writeAtomicUtf8(file, toJson().toString(), TAG, "savePlaylist"),
                false,
                TAG,
                "savePlaylist");
    }

    public static WallpaperPlaylist update(Context context, UnaryOperator<Builder> updater) {
        if (context == null || updater == null) {
            return new WallpaperPlaylist();
        }
        final File file = playlistFile(context);
        if (file == null) {
            return new WallpaperPlaylist();
        }
        final boolean[] wrote = {false};
        final WallpaperPlaylist updated = SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    final WallpaperPlaylist current = load(file);
                    final Builder builder = updater.apply(current.toBuilder());
                    if (builder == null) {
                        return current;
                    }
                    final WallpaperPlaylist next = builder
                            .revision(current.revision + 1L)
                            .build();
                    if (SceneIo.writeAtomicUtf8(
                            file, next.toJson().toString(), TAG, "updatePlaylist")) {
                        wrote[0] = true;
                        return next;
                    }
                    return current;
                },
                null,
                TAG,
                "updatePlaylist");
        if (wrote[0]) {
            notifyPlaylistUpdated(context);
            return updated;
        }
        return updated != null ? updated : load(file);
    }

    public static boolean contains(Context context, String wallpaperId) {
        if (context == null || wallpaperId == null || wallpaperId.isEmpty()) {
            return false;
        }
        final WallpaperPlaylist playlist = load(context);
        for (Entry entry : playlist.entries) {
            if (wallpaperId.equals(entry.wallpaperId)) {
                return true;
            }
        }
        return false;
    }

    public static WallpaperPlaylist addOrReplaceEntry(Context context, Entry entry) {
        if (context == null || entry == null
                || entry.wallpaperId.isEmpty() || entry.sourcePath.isEmpty()) {
            return load(context);
        }
        return update(context, b -> {
            final List<Entry> next = new ArrayList<>(b.entries);
            boolean replaced = false;
            for (int i = 0; i < next.size(); i++) {
                if (entry.wallpaperId.equals(next.get(i).wallpaperId)) {
                    next.set(i, entry);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                next.add(entry);
            }
            return b.entries(next);
        });
    }

    public static WallpaperPlaylist removeEntry(Context context, String wallpaperId) {
        if (context == null || wallpaperId == null || wallpaperId.isEmpty()) {
            return load(context);
        }
        return update(context, b -> {
            final List<Entry> next = new ArrayList<>(b.entries.size());
            int removedIdx = -1;
            for (int i = 0; i < b.entries.size(); i++) {
                final Entry item = b.entries.get(i);
                if (removedIdx < 0 && wallpaperId.equals(item.wallpaperId)) {
                    removedIdx = i;
                } else {
                    next.add(item);
                }
            }
            if (removedIdx < 0) {
                return null;
            }
            final List<String> nextVisited = new ArrayList<>(b.visitedIds);
            nextVisited.remove(wallpaperId);
            int nextIndex = b.currentIndex;
            if (next.isEmpty()) {
                nextIndex = -1;
            } else if (nextIndex == removedIdx) {
                nextIndex = removedIdx - 1;
            } else if (nextIndex > removedIdx) {
                nextIndex--;
            }
            return b.entries(next).visitedIds(nextVisited).currentIndex(nextIndex);
        });
    }

    public static WallpaperPlaylist moveEntry(Context context, int fromIndex, int toIndex) {
        if (context == null) {
            return new WallpaperPlaylist();
        }
        return update(context, b -> {
            final int size = b.entries.size();
            if (fromIndex < 0 || fromIndex >= size
                    || toIndex < 0 || toIndex >= size
                    || fromIndex == toIndex) {
                return null;
            }
            final List<Entry> next = new ArrayList<>(b.entries);
            final Entry moved = next.remove(fromIndex);
            next.add(toIndex, moved);
            int nextCur = b.currentIndex;
            if (nextCur == fromIndex) {
                nextCur = toIndex;
            } else if (fromIndex < nextCur && nextCur <= toIndex) {
                nextCur--;
            } else if (toIndex <= nextCur && nextCur < fromIndex) {
                nextCur++;
            }
            return b.entries(next).currentIndex(nextCur);
        });
    }

    public static WallpaperPlaylist clearEntries(Context context) {
        if (context == null) {
            return new WallpaperPlaylist();
        }
        return update(context, b -> b
                .entries(Collections.emptyList())
                .visitedIds(Collections.emptyList())
                .currentIndex(-1));
    }

    public static void requestSwitchNext(Context context) {
        if (context == null) {
            return;
        }
        sendPackageBroadcast(context, ACTION_PLAYLIST_NEXT);
    }

    static int resolveTimeOfDaySlot(int minuteOfDay, int count) {
        if (count <= 0) {
            return -1;
        }
        final int clampedMinute = Math.max(0, Math.min(1439, minuteOfDay));
        return Math.max(0, Math.min(count - 1, (int) (((long) clampedMinute * count) / 1440L)));
    }

    static boolean shouldAdvanceByTimer(
            WallpaperPlaylist playlist,
            String activeWallpaperId,
            long nowWallMs,
            int minuteOfDay) {
        return shouldAdvanceByTimer(playlist, activeWallpaperId, nowWallMs, minuteOfDay, null);
    }

    static boolean shouldAdvanceByTimer(
            WallpaperPlaylist playlist,
            String activeWallpaperId,
            long nowWallMs,
            int minuteOfDay,
            Predicate<Entry> validityCheck) {
        if (playlist == null || !playlist.enabled) {
            return false;
        }
        final List<Entry> pool = filterEntries(playlist.entries, validityCheck);
        if (pool.size() < 2) {
            return false;
        }
        if (playlist.mode == MODE_TIME_OF_DAY) {
            final int slot = resolveTimeOfDaySlot(minuteOfDay, pool.size());
            return slot >= 0 && !Objects.equals(pool.get(slot).wallpaperId, activeWallpaperId);
        }
        if (playlist.lastSwitchWallMs <= 0L || nowWallMs < playlist.lastSwitchWallMs) {
            return true;
        }
        final long intervalMs = playlist.intervalMinutes * 60_000L;
        return (nowWallMs - playlist.lastSwitchWallMs) >= intervalMs;
    }

    static boolean shouldAdvanceOnUnlock(WallpaperPlaylist playlist, long nowWallMs) {
        if (playlist == null
                || !playlist.enabled
                || !playlist.changeOnUnlock
                || playlist.mode == MODE_TIME_OF_DAY
                || playlist.entries.size() < 2) {
            return false;
        }
        return playlist.lastSwitchWallMs <= 0L
                || nowWallMs < playlist.lastSwitchWallMs
                || (nowWallMs - playlist.lastSwitchWallMs) >= MIN_UNLOCK_COOLDOWN_MS;
    }

    static SelectionResult pickNext(
            WallpaperPlaylist playlist,
            String activeWallpaperId,
            int minuteOfDay,
            Random random,
            Predicate<Entry> validityCheck) {
        return pickNext(playlist, activeWallpaperId, minuteOfDay, random, validityCheck, false);
    }

    static SelectionResult pickNext(
            WallpaperPlaylist playlist,
            String activeWallpaperId,
            int minuteOfDay,
            Random random,
            Predicate<Entry> validityCheck,
            boolean forceNext) {
        if (playlist == null) {
            return null;
        }
        final List<Entry> valid = filterEntries(playlist.entries, validityCheck);
        if (valid.isEmpty()) {
            return null;
        }
        if (valid.size() == 1) {
            final Entry only = valid.get(0);
            if (Objects.equals(only.wallpaperId, activeWallpaperId)) {
                return null;
            }
            return new SelectionResult(only, 0, Collections.singletonList(only.wallpaperId));
        }

        if (playlist.mode == MODE_TIME_OF_DAY) {
            final int slot = resolveTimeOfDaySlot(minuteOfDay, valid.size());
            final Entry target = valid.get(slot);
            if (!Objects.equals(target.wallpaperId, activeWallpaperId)) {
                return new SelectionResult(target, slot, playlist.visitedIds);
            }
            if (!forceNext) {
                return null;
            }
            // Fall through to sequential selection so manual "Switch to Next Now" leaves the active slot.
        }

        if (playlist.mode == MODE_SEQUENTIAL || playlist.mode == MODE_TIME_OF_DAY) {
            int curIdx = -1;
            if (activeWallpaperId != null && !activeWallpaperId.isEmpty()) {
                for (int i = 0; i < valid.size(); i++) {
                    if (activeWallpaperId.equals(valid.get(i).wallpaperId)) {
                        curIdx = i;
                        break;
                    }
                }
            }
            if (curIdx < 0
                    && playlist.currentIndex >= 0
                    && playlist.currentIndex < valid.size()) {
                curIdx = playlist.currentIndex;
            }
            final int nextIdx = (curIdx >= 0) ? ((curIdx + 1) % valid.size()) : 0;
            return new SelectionResult(valid.get(nextIdx), nextIdx, playlist.visitedIds);
        }

        final Set<String> validIds = new HashSet<>(valid.size());
        for (Entry e : valid) {
            validIds.add(e.wallpaperId);
        }
        final List<String> nextVisited = new ArrayList<>();
        for (String id : playlist.visitedIds) {
            if (validIds.contains(id) && !nextVisited.contains(id)) {
                nextVisited.add(id);
            }
        }
        final List<Integer> candidateIndices = new ArrayList<>();
        for (int i = 0; i < valid.size(); i++) {
            final String id = valid.get(i).wallpaperId;
            if (!nextVisited.contains(id) && !Objects.equals(id, activeWallpaperId)) {
                candidateIndices.add(i);
            }
        }
        if (candidateIndices.isEmpty()) {
            nextVisited.clear();
            for (int i = 0; i < valid.size(); i++) {
                if (!Objects.equals(valid.get(i).wallpaperId, activeWallpaperId)) {
                    candidateIndices.add(i);
                }
            }
            if (candidateIndices.isEmpty()) {
                candidateIndices.add(0);
            }
        }
        final Random rng = random != null ? random : new Random();
        final int nextIdx = candidateIndices.get(rng.nextInt(candidateIndices.size()));
        final Entry chosen = valid.get(nextIdx);
        if (!nextVisited.contains(chosen.wallpaperId)) {
            nextVisited.add(chosen.wallpaperId);
        }
        return new SelectionResult(chosen, nextIdx, nextVisited);
    }

    public static Entry advanceAndApply(
            Context context, String currentWallpaperId, boolean forceNext) {
        if (context == null) {
            return null;
        }
        final File file = playlistFile(context);
        if (file == null) {
            return null;
        }
        record PickedCandidate(SelectionResult selection, long baseRevision, long switchWallMs) {}

        final PickedCandidate candidate = SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    final WallpaperPlaylist current = load(file);
                    final long nowMs = System.currentTimeMillis();
                    final int minuteOfDay = currentMinuteOfDay();
                    if (!forceNext
                            && (!current.enabled
                            || !shouldAdvanceByTimer(
                                    current,
                                    currentWallpaperId,
                                    nowMs,
                                    minuteOfDay,
                                    Entry::isSourceValid))) {
                        return null;
                    }
                    final SelectionResult picked = pickNext(
                            current,
                            currentWallpaperId,
                            minuteOfDay,
                            new Random(),
                            Entry::isSourceValid,
                            forceNext);
                    return picked != null
                            ? new PickedCandidate(picked, current.revision, nowMs)
                            : null;
                },
                null,
                TAG,
                "pickNextPlaylistEntry");
        if (candidate == null) {
            return null;
        }
        final SelectionResult selection = candidate.selection();
        if (!VideoWallpaperState.applyPlaylistEntryCommitted(context, selection.entry)) {
            return null;
        }
        final long baseRevision = candidate.baseRevision();
        final long switchWallMs = candidate.switchWallMs();
        final Boolean saved = SceneIo.withCrossProcessLock(
                SceneIo.lockFileFor(file),
                IO_LOCK,
                () -> {
                    final WallpaperPlaylist latest = load(file);
                    final WallpaperPlaylist.Builder b = latest.toBuilder()
                            .revision(latest.revision + 1L)
                            .lastSwitchWallMs(switchWallMs);
                    if (latest.revision == baseRevision) {
                        b.currentIndex(selection.validIndex)
                                .visitedIds(selection.nextVisitedIds);
                    } else {
                        final int newIdx = indexOfEntryId(latest.entries, selection.entry.getWallpaperId());
                        if (newIdx >= 0) {
                            b.currentIndex(newIdx);
                        }
                        if (!latest.visitedIds.contains(selection.entry.getWallpaperId())) {
                            final List<String> updatedVisited = new ArrayList<>(latest.visitedIds);
                            updatedVisited.add(selection.entry.getWallpaperId());
                            b.visitedIds(updatedVisited);
                        }
                    }
                    return SceneIo.writeAtomicUtf8(
                            file, b.build().toJson().toString(), TAG, "advancePlaylist");
                },
                Boolean.FALSE,
                TAG,
                "advancePlaylist");
        if (Boolean.TRUE.equals(saved)) {
            notifyPlaylistUpdated(context);
        }
        return selection.entry;
    }

    private static int indexOfEntryId(List<Entry> entries, String wallpaperId) {
        if (entries == null || wallpaperId == null) {
            return -1;
        }
        for (int i = 0; i < entries.size(); i++) {
            final Entry e = entries.get(i);
            if (e != null && wallpaperId.equals(e.wallpaperId)) {
                return i;
            }
        }
        return -1;
    }

    private static List<Entry> filterEntries(List<Entry> entries, Predicate<Entry> validityCheck) {
        final List<Entry> out = new ArrayList<>(entries.size());
        for (Entry e : entries) {
            if (e != null && (validityCheck == null || validityCheck.test(e))) {
                out.add(e);
            }
        }
        return out;
    }

    static int currentMinuteOfDay() {
        final LocalTime now = LocalTime.now();
        return now.getHour() * 60 + now.getMinute();
    }

    private static void notifyPlaylistUpdated(Context context) {
        sendPackageBroadcast(context, ACTION_PLAYLIST_UPDATED);
    }

    private static void sendPackageBroadcast(Context context, String action) {
        final Context appCtx = context.getApplicationContext();
        final Context target = appCtx != null ? appCtx : context;
        try {
            final Intent intent = new Intent(action);
            intent.setPackage(target.getPackageName());
            target.sendBroadcast(intent);
        } catch (RuntimeException ignored) {
            // Ignored: optional platform or media state transition failed.
        }
    }
}
