package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import cn.mirage.steam.SteamCore;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

final class AuthorSection {
    private static final String TAG = "MirageAuthor";
    private static final String PREFS_AUTHORS = "workshop-authors";
    private static final long PROFILE_CACHE_TTL_MS = 600_000L;

    private record CachedProfile(SteamCore.Creator profile, long received) {}

    private static final LruCache<String, CachedProfile> PROFILES = new LruCache<>(80);
    private static final LruCache<String, String> ITEM_CREATORS = new LruCache<>(200);
    private final SimpleScreen screen;
    private final WorkshopImages images;
    private final SteamRuntime runtime;
    private final LinearLayout section;
    private final ImageView avatar;
    private final View avatarPlaceholder;
    private String avatarUrl = "";
    private final TextView name;
    private final TextView idLabel;
    private final MiuixButton works;
    private final boolean compact;
    private String creatorId = "";
    private String itemId = "";
    private Future<?> pending;
    private boolean closed;
    private boolean local;

    static void remember(SteamCore.Creator profile) {
        PROFILES.put(profile.id(), new CachedProfile(profile, SystemClock.elapsedRealtime()));
    }

    static List<SteamCore.Creator> matching(String query) {
        String needle = query.toLowerCase(Locale.ROOT);
        return PROFILES.snapshot().values().stream().map(CachedProfile::profile)
                .filter(profile -> profile.id().equals(query)
                        || profile.name().toLowerCase(Locale.ROOT).contains(needle))
                .sorted(Comparator.comparing((SteamCore.Creator profile) -> !profile.name().equalsIgnoreCase(query))
                        .thenComparing(SteamCore.Creator::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(SteamCore.Creator::id))
                .limit(6)
                .collect(Collectors.toList());
    }

    static void openWorks(SimpleScreen screen, String id, String name) {
        BottomNavigation.Tab tab = screen.bottomTab();
        String originTab = tab == null ? BottomNavigation.Tab.WORKSHOP.name() : tab.name();
        screen.startActivity(new Intent(screen, AuthorWallpapersActivity.class)
                .putExtra("creator", id)
                .putExtra("name", name)
                .putExtra(BottomNavigation.ORIGIN_TAB, originTab));
    }

    static void rememberDownload(Context context, String itemId) {
        rememberDownloads(context, List.of(itemId));
    }

    static void rememberDownloads(Context context, List<String> itemIds) {
        SharedPreferences.Editor edit = null;
        for (String itemId : itemIds) {
            String creator = ITEM_CREATORS.get(itemId);
            if (creator == null) {
                continue;
            }
            if (edit == null) {
                edit = context.getSharedPreferences(PREFS_AUTHORS, Context.MODE_PRIVATE).edit();
            }
            edit.putString(itemId, creator);
            var cached = PROFILES.get(creator);
            if (cached != null) {
                edit.putString(itemId + ":name", cached.profile.name());
                if (!cached.profile.avatar().isBlank()) {
                    edit.putString(itemId + ":avatar", cached.profile.avatar());
                }
            }
        }
        if (edit != null) {
            edit.apply();
        }
    }

    AuthorSection(SimpleScreen screen, WorkshopImages images, LinearLayout parent) {
        this(screen, images, parent, false);
    }

    static AuthorSection inlineHeader(SimpleScreen screen, WorkshopImages images) {
        return new AuthorSection(screen, images, null, true);
    }

    View rootView() {
        return section;
    }

    private AuthorSection(SimpleScreen screen, WorkshopImages images, LinearLayout parent, boolean compact) {
        this.screen = screen;
        this.images = images;
        this.compact = compact;
        runtime = SteamRuntime.get(screen);
        avatarPlaceholder = new View(screen);
        avatarPlaceholder.setBackground(new DefaultAvatarDrawable(screen.getColor(R.color.mirage_muted)));
        avatar = new ImageView(screen);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        FrameLayout avatarFrame = createAvatarFrame(screen);
        if (compact) {
            section = new LinearLayout(screen);
            section.setOrientation(LinearLayout.HORIZONTAL);
            section.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(screen.dp(22), screen.dp(22));
            avatarLp.setMarginEnd(screen.dp(6));
            section.addView(avatarFrame, avatarLp);
            name = new TextView(screen);
            name.setText(AppLocale.tr("正在读取作者…", "Loading creator…"));
            name.setTextSize(MirageType.CAPTION);
            name.setTextColor(screen.getColor(R.color.mirage_muted));
            name.setMaxLines(1);
            name.setEllipsize(TextUtils.TruncateAt.END);
            section.addView(name, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
            idLabel = null;
            works = null;
            section.setOnClickListener(v -> {
                if (!creatorId.isEmpty()) {
                    var cached = PROFILES.get(creatorId);
                    openWorks(screen, creatorId, cached == null ? creatorId : cached.profile.name());
                }
            });
            return;
        }
        section = screen.detailCard(parent);
        LinearLayout row = new LinearLayout(screen);
        row.setGravity(Gravity.CENTER_VERTICAL);
        section.addView(row);
        LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(screen.dp(44), screen.dp(44));
        avatarLp.setMarginStart(screen.dp(8));
        avatarLp.setMarginEnd(screen.dp(6));
        row.addView(avatarFrame, avatarLp);
        LinearLayout identity = new LinearLayout(screen);
        identity.setOrientation(LinearLayout.VERTICAL);
        row.addView(identity, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        name = screen.text(identity, AppLocale.tr("正在读取作者…", "Loading creator…"), MirageType.BODY);
        idLabel = screen.text(identity, "", MirageType.CAPTION);
        idLabel.setVisibility(View.GONE);
        idLabel.setTextColor(screen.getColor(R.color.mirage_accent));
        View.OnClickListener openProfile = v -> {
            if (!creatorId.isEmpty()) {
                screen.openExternalUrl("https://steamcommunity.com/profiles/" + creatorId,
                        AppLocale.tr("手机上没有可打开 Steam 页面的应用", "No app available to open Steam pages"));
            }
        };
        avatarFrame.setOnClickListener(openProfile);
        identity.setOnClickListener(openProfile);
        works = screen.button(section, AppLocale.tr("查看作者其他作品", "More by This Creator"), v -> {
            var cached = PROFILES.get(creatorId);
            openWorks(screen, creatorId, cached == null ? creatorId : cached.profile.name());
        });
        works.setVisibility(View.GONE);
    }

    private FrameLayout createAvatarFrame(SimpleScreen screen) {
        FrameLayout avatarFrame = new FrameLayout(screen);
        GradientDrawable avatarBg = new GradientDrawable();
        avatarBg.setShape(GradientDrawable.OVAL);
        avatarBg.setColor(screen.getColor(R.color.mirage_placeholder));
        avatarFrame.setBackground(avatarBg);
        avatarFrame.setClipToOutline(true);
        avatarFrame.addView(avatarPlaceholder, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        avatarFrame.addView(avatar, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        return avatarFrame;
    }

    void showForDownload(String id) {
        local = true;
        itemId = id;
        String known = screen.getSharedPreferences(PREFS_AUTHORS, Context.MODE_PRIVATE)
                .getString(id, ITEM_CREATORS.get(id));
        if (known != null) {
            show(id, known);
            return;
        }
        if (pending != null) {
            pending.cancel(true);
        }
        pending = runtime.requests.submit(() -> {
            try {
                String creator = runtime.core.details(id).creatorSteamId;
                screen.runOnUiThread(() -> {
                    if (!closed && !screen.isDestroyed() && !screen.isFinishing()) {
                        show(id, creator);
                    }
                });
            } catch (Exception error) {
                Log.w(TAG, "Failed to resolve creator for item " + id, error);
                failed();
            }
        });
    }

    private void clearPendingAndAvatar() {
        if (pending != null) {
            pending.cancel(true);
            pending = null;
        }
        images.cancel(avatar);
        avatar.setImageDrawable(null);
        avatarPlaceholder.setVisibility(View.VISIBLE);
        avatarUrl = "";
    }

    void reset() {
        clearPendingAndAvatar();
        creatorId = "";
        itemId = "";
        name.setText(AppLocale.tr("作者信息不可用", "Creator info unavailable"));
        name.setTextColor(screen.getColor(R.color.mirage_text));
        if (idLabel != null) {
            idLabel.setText("");
            idLabel.setVisibility(View.GONE);
        }
        if (works != null) {
            works.setVisibility(View.GONE);
        }
    }

    void show(String id, String creator) {
        if (closed) {
            return;
        }
        itemId = id;
        if (creator == null || !creator.matches("[1-9][0-9]{0,19}")) {
            reset();
            itemId = id;
            return;
        }
        ITEM_CREATORS.put(id, creator);
        if (creatorId.equals(creator)) {
            if (local) {
                rememberDownload(screen, id);
            }
            return;
        }
        clearPendingAndAvatar();
        creatorId = creator;
        if (compact) {
            name.setText(AppLocale.tr("查看作者作品 ›", "Creator ›"));
            name.setTextColor(screen.getColor(R.color.mirage_accent));
        } else {
            name.setText(AppLocale.tr("作品作者", "Creator"));
        }
        if (idLabel != null) {
            idLabel.setText(screen.getString(R.string.creator_steam_id, creator));
            idLabel.setVisibility(View.VISIBLE);
        }
        if (works != null) {
            works.setVisibility(View.VISIBLE);
        }
        if (local) {
            var saved = screen.getSharedPreferences(PREFS_AUTHORS, Context.MODE_PRIVATE);
            String lastName = saved.getString(id + ":name", "");
            if (!lastName.isEmpty()) {
                name.setText(compact ? lastName + " ›" : screen.getString(R.string.creator_name, lastName));
            }
            String savedAvatar = normalizeAvatarUrl(saved.getString(id + ":avatar", ""));
            if (!savedAvatar.isBlank() && avatarUrl.isBlank()) {
                avatarUrl = savedAvatar;
                resumeAvatar();
            }
            rememberDownload(screen, id);
        }
        CachedProfile cached = PROFILES.get(creator);
        if (cached != null) {
            display(cached.profile);
        }
        if (cached == null || SystemClock.elapsedRealtime() - cached.received > PROFILE_CACHE_TTL_MS) {
            fetchProfile();
        }
    }

    private void fetchProfile() {
        String id = creatorId;
        if (pending != null) {
            pending.cancel(true);
        }
        pending = runtime.requests.submit(() -> {
            try {
                var profile = runtime.core.creator(id);
                screen.runOnUiThread(() -> {
                    remember(profile);
                    if (!closed && !screen.isDestroyed() && !screen.isFinishing() && id.equals(creatorId)) {
                        display(profile);
                    }
                });
            } catch (Exception error) {
                Log.w(TAG, "Failed to load creator profile " + id, error);
                failed();
            }
        });
    }

    private void display(SteamCore.Creator profile) {
        if (compact) {
            name.setText(screen.getString(R.string.creator_name_compact, profile.name()));
            name.setTextColor(screen.getColor(R.color.mirage_accent));
        } else {
            name.setText(screen.getString(R.string.creator_name, profile.name()));
        }
        if (local) {
            rememberDownload(screen, itemId);
        }
        String nextAvatar = normalizeAvatarUrl(profile.avatar());
        if (!avatarUrl.equals(nextAvatar)) {
            images.cancel(avatar);
            avatar.setImageDrawable(null);
            avatarPlaceholder.setVisibility(View.VISIBLE);
        }
        avatarUrl = nextAvatar;
        if (!avatarUrl.isBlank()) {
            resumeAvatar();
        }
    }

    void resumeAvatar() {
        if (closed || avatarUrl.isBlank()) {
            return;
        }
        if (avatar.getDrawable() != null) {
            avatarPlaceholder.setVisibility(View.GONE);
            return;
        }
        if (images.needsPreview(avatar)) {
            images.loadAvatar(screen, avatar, avatarUrl, () -> {
                if (!closed) {
                    avatarPlaceholder.setVisibility(avatar.getDrawable() != null ? View.GONE : View.VISIBLE);
                }
            });
        }
    }

    private void failed() {
        screen.runOnUiThread(() -> {
            if (closed || screen.isDestroyed() || screen.isFinishing()) {
                return;
            }
            if (creatorId.isEmpty()) {
                name.setText(AppLocale.tr("作者资料暂不可用", "Creator profile unavailable"));
            }
        });
    }

    void close() {
        closed = true;
        images.cancel(avatar);
        if (pending != null) {
            pending.cancel(true);
        }
    }

    private static String normalizeAvatarUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("http://")) {
            return "https://" + trimmed.substring("http://".length());
        }
        return trimmed;
    }

    private static final class DefaultAvatarDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        DefaultAvatarDrawable(int color) {
            paint.setColor(color);
            paint.setAlpha(140);
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            if (w <= 0f || h <= 0f) {
                return;
            }
            float cx = b.left + w / 2f;
            float headR = Math.min(w, h) * 0.19f;
            float headCy = b.top + h * 0.37f;
            canvas.drawCircle(cx, headCy, headR, paint);
            float bodyRx = Math.min(w, h) * 0.34f;
            float bodyRy = Math.min(w, h) * 0.28f;
            float bodyCy = b.top + h * 0.90f;
            canvas.drawOval(cx - bodyRx, bodyCy - bodyRy, cx + bodyRx, bodyCy + bodyRy, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        // Drawable#getOpacity is still abstract on API 29 even though deprecated on newer SDKs.
        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
