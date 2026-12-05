package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import android.content.Intent;
import android.os.SystemClock;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import cn.mirage.steam.SteamCore;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Future;

final class AuthorSection {
    private record CachedProfile(SteamCore.Creator profile, long received) {}
    private static final LruCache<String, CachedProfile> profiles = new LruCache<>(80);
    private static final LruCache<String, String> itemCreators = new LruCache<>(200);
    private final SimpleScreen screen;
    private final WorkshopImages images;
    private final SteamRuntime runtime;
    private final LinearLayout section;
    private final ImageView avatar;
    private String avatarUrl = "";
    private final TextView name, idLabel;
    private final MiuixButton works, retry;
    private String creatorId = "", itemId = "";
    private Future<?> pending;
    private boolean closed, local;

    static void remember(SteamCore.Creator profile) {
        profiles.put(profile.id(), new CachedProfile(profile, SystemClock.elapsedRealtime()));
    }

    static List<SteamCore.Creator> matching(String query) {
        String needle = query.toLowerCase(Locale.ROOT);
        return profiles.snapshot().values().stream().map(CachedProfile::profile)
                .filter(profile -> profile.id().equals(query) || profile.name().toLowerCase(Locale.ROOT).contains(needle))
                .sorted(Comparator.comparing((SteamCore.Creator profile) -> !profile.name().equalsIgnoreCase(query))
                        .thenComparing(SteamCore.Creator::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(SteamCore.Creator::id))
                .limit(6).collect(java.util.stream.Collectors.toList());
    }

    static void openWorks(SimpleScreen screen, String id, String name) {
        BottomNavigation.Tab tab = screen.bottomTab();
        screen.startActivity(new Intent(screen, AuthorWallpapersActivity.class).putExtra("creator", id)
                .putExtra("name", name)
                .putExtra(BottomNavigation.ORIGIN_TAB, tab == null ? BottomNavigation.Tab.WORKSHOP.name() : tab.name()));
    }

    static void rememberDownload(android.content.Context context, String itemId) {
        String creator = itemCreators.get(itemId);
        if (creator == null) return;
        var edit = context.getSharedPreferences("workshop-authors", 0).edit().putString(itemId, creator);
        var cached = profiles.get(creator);
        if (cached != null) {
            edit.putString(itemId + ":name", cached.profile.name());
            if (!cached.profile.avatar().isBlank()) {
                edit.putString(itemId + ":avatar", cached.profile.avatar());
            }
        }
        edit.apply();
    }

    AuthorSection(SimpleScreen screen, WorkshopImages images, LinearLayout parent) {
        this.screen = screen;
        this.images = images;
        runtime = SteamRuntime.get(screen);
        section = screen.detailCard(parent);
        LinearLayout row = new LinearLayout(screen);
        row.setGravity(Gravity.CENTER_VERTICAL);
        section.addView(row);
        avatar = new ImageView(screen);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatar.setVisibility(View.GONE);
        LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(screen.dp(44), screen.dp(44));
        avatarLp.setMarginEnd(screen.dp(10));
        row.addView(avatar, avatarLp);
        LinearLayout identity = new LinearLayout(screen);
        identity.setOrientation(LinearLayout.VERTICAL);
        row.addView(identity, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        name = screen.text(identity, AppLocale.tr("正在读取作者…", "Loading creator…"), 16);
        idLabel = screen.text(identity, "", 12);
        idLabel.setVisibility(View.GONE);
        idLabel.setTextColor(screen.getColor(R.color.mirage_accent));
        identity.setOnClickListener(v -> {
            if (!creatorId.isEmpty()) {
                screen.openExternalUrl("https://steamcommunity.com/profiles/" + creatorId,
                        AppLocale.tr("手机上没有可打开 Steam 页面的应用", "No app available to open Steam pages"));
            }
        });
        works = screen.button(section, AppLocale.tr("查看作者其他作品", "More by This Creator"), v -> {
            var cached = profiles.get(creatorId);
            openWorks(screen, creatorId, cached == null ? creatorId : cached.profile.name());
        });
        works.setVisibility(View.GONE);
        retry = screen.button(section, AppLocale.tr("重试作者资料", "Retry Creator Profile"), v -> {
            v.setVisibility(View.GONE);
            if (creatorId.isEmpty()) showForDownload(itemId);
            else fetchProfile();
        });
        retry.setVisibility(View.GONE);
    }

    void showForDownload(String id) {
        local = true;
        itemId = id;
        String known = screen.getSharedPreferences("workshop-authors", 0).getString(id, itemCreators.get(id));
        if (known != null) { show(id, known); return; }
        if (pending != null) pending.cancel(true);
        pending = runtime.requests.submit(() -> {
            try {
                String creator = runtime.core.details(id).creatorSteamId;
                screen.runOnUiThread(() -> {
                    if (!closed && !screen.isDestroyed() && !screen.isFinishing()) show(id, creator);
                });
            } catch (Exception error) { failed(); }
        });
    }

    void show(String id, String creator) {
        if (closed || creatorId.equals(creator) && !creatorId.isEmpty()) return;
        itemId = id;
        if (creator == null || !creator.matches("[1-9][0-9]{0,19}")) {
            name.setText(AppLocale.tr("作者信息不可用", "Creator info unavailable"));
            return;
        }
        creatorId = creator;
        itemCreators.put(id, creator);
        name.setText(AppLocale.tr("作品作者", "Creator"));
        idLabel.setText(screen.getString(R.string.creator_steam_id, creator));
        idLabel.setVisibility(View.VISIBLE);
        works.setVisibility(View.VISIBLE);
        if (local) {
            var saved = screen.getSharedPreferences("workshop-authors", 0);
            String lastName = saved.getString(id + ":name", "");
            if (!lastName.isEmpty()) name.setText(screen.getString(R.string.creator_name, lastName));
            String savedAvatar = saved.getString(id + ":avatar", "");
            if (!savedAvatar.isBlank() && avatarUrl.isBlank()) {
                avatarUrl = savedAvatar;
                resumeAvatar();
            }
            rememberDownload(screen, id);
        }
        CachedProfile cached = profiles.get(creator);
        if (cached != null) display(cached.profile);
        if (cached == null || SystemClock.elapsedRealtime() - cached.received > 600_000) fetchProfile();
    }

    private void fetchProfile() {
        String id = creatorId;
        if (pending != null) pending.cancel(true);
        pending = runtime.requests.submit(() -> {
            try {
                var profile = runtime.core.creator(id);
                screen.runOnUiThread(() -> {
                    remember(profile);
                    if (!closed && !screen.isDestroyed() && !screen.isFinishing() && id.equals(creatorId)) {
                        display(profile);
                    }
                });
            } catch (Exception error) { failed(); }
        });
    }

    private void display(SteamCore.Creator profile) {
        retry.setVisibility(View.GONE);
        name.setText(screen.getString(R.string.creator_name, profile.name()));
        if (local) rememberDownload(screen, itemId);
        if (!avatarUrl.equals(profile.avatar())) {
            images.cancel(avatar);
            avatar.setImageDrawable(null);
            avatar.setVisibility(View.GONE);
        }
        avatarUrl = profile.avatar();
        if (avatarUrl.isBlank()) {
            avatar.setVisibility(View.GONE);
        } else {
            resumeAvatar();
        }
    }

    void resumeAvatar() {
        if (closed || avatarUrl.isBlank()) return;
        if (avatar.getDrawable() != null) {
            avatar.setVisibility(View.VISIBLE);
            return;
        }
        if (images.needsPreview(avatar)) {
            images.loadTile(screen, avatar, avatarUrl, avatarUrl, () -> {
                if (!closed) {
                    avatar.setVisibility(avatar.getDrawable() != null ? View.VISIBLE : View.GONE);
                }
            });
        }
    }

    private void failed() {
        screen.runOnUiThread(() -> {
            if (closed || screen.isDestroyed() || screen.isFinishing()) return;
            if (creatorId.isEmpty()) name.setText(AppLocale.tr("作者资料暂不可用", "Creator profile unavailable"));
            retry.setVisibility(View.VISIBLE);
        });
    }

    void close() {
        closed = true;
        images.cancel(avatar);
        if (pending != null) pending.cancel(true);
    }
}
