package cn.mirage.mobilehelper;

import android.app.Activity;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.BitmapDrawable;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;
import android.widget.ImageView;
import cn.mirage.scene.DevicePerformanceProfile;
import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.WeakHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okio.Buffer;
import okio.BufferedSource;

final class WorkshopImages {
    private static final String TAG = "MirageImages";
    private record SourceKey(String source, long modified, long offset, long length) {}
    private record ImageKey(SourceKey source, int edge, boolean staticOnly) {}
    private static final int MIB = 1024 * 1024;
    static final int TILE_PREVIEW_MAX_BYTES = 20 * MIB;
    static final int DETAIL_PREVIEW_MAX_BYTES = 20 * MIB;
    private static final int ENCODED_CACHE_ENTRY_MAX_BYTES = 8 * MIB;
    private static final int ENCODED_BUDGET = (int) Math.min(24 * MIB, Runtime.getRuntime().maxMemory() / 8);
    private static final LruCache<SourceKey, ByteBuffer> ENCODED = new LruCache<>(ENCODED_BUDGET) {
        @Override protected int sizeOf(SourceKey key, ByteBuffer buffer) { return buffer.capacity(); }
    };
    private static final LruCache<ImageKey, Bitmap> POSTERS =
            new LruCache<>(ENCODED_BUDGET / 2) {
                @Override protected int sizeOf(ImageKey key, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
            };
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(22, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build();
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();
    private static final ThreadPoolExecutor SHARED_TILE_EXECUTOR = newDaemonPool("mirage-img-tile-", 3);
    private static final ThreadPoolExecutor SHARED_PRIORITY_EXECUTOR = newDaemonPool("mirage-img-prio-", 2);

    private static ThreadPoolExecutor newDaemonPool(String prefix, int threads) {
        return (ThreadPoolExecutor) Executors.newFixedThreadPool(threads, runnable -> {
            Thread t = new Thread(runnable, prefix + THREAD_SEQ.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    private final IdentityHashMap<ImageView, Load> pending = new IdentityHashMap<>();
    private final WeakHashMap<ImageView, Long> retries = new WeakHashMap<>();
    private volatile boolean paused;
    private volatile boolean closed;

    private interface Decode {
        Drawable run(Load load) throws Exception;
    }

    static final class Load {
        Runnable work;
        volatile boolean cancelled;
        volatile Call call;

        void checkActive() throws IOException {
            if (cancelled || Thread.currentThread().isInterrupted()) {
                throw new IOException(AppLocale.tr("预览读取已停止", "Preview loading stopped"));
            }
        }

        // Animated frames on Android 10 require a direct buffer. Read known-size responses
        // straight into it; chunked responses keep bounded segments until their size is known.
        ByteBuffer readPreview(BufferedSource source, long length, int limit) throws IOException {
            if (length > limit) {
                throw new IOException(AppLocale.tr("预览过大", "Preview too large"));
            }
            BufferedSource input = source;
            if (length < 0) {
                Buffer segments = new Buffer();
                while (true) {
                    checkActive();
                    long count = source.read(segments, Math.min(16_384L, limit + 1L - segments.size()));
                    if (count == -1) {
                        break;
                    }
                    if (segments.size() > limit) {
                        throw new IOException(AppLocale.tr("预览过大", "Preview too large"));
                    }
                }
                input = segments;
                length = segments.size();
            }

            ByteBuffer bytes = ByteBuffer.allocateDirect((int) length);
            while (bytes.hasRemaining()) {
                checkActive();
                if (input.read(bytes) < 0) {
                    throw new IOException(AppLocale.tr("预览文件不完整", "Incomplete preview file"));
                }
            }
            bytes.flip();
            return bytes;
        }

        void cancel() {
            cancelled = true;
            Call current = call;
            if (current != null) {
                current.cancel();
            }
        }
    }

    boolean needsPreview(ImageView view) {
        return view.getDrawable() == null && !pending.containsKey(view)
                && SystemClock.elapsedRealtime() >= retries.getOrDefault(view, 0L);
    }

    void resetRetry(ImageView view) { retries.remove(view); }

    void discardTile(ImageView view) {
        setPlaying(view, false);
        cancel(view);
    }

    void cancel(ImageView view) {
        if (view != null) {
            view.setTag(R.id.tag_image_ready_callback, null);
        }
        Load load = pending.remove(view);
        if (load == null) {
            return;
        }
        load.cancel();
        SHARED_TILE_EXECUTOR.remove(load.work);
        SHARED_PRIORITY_EXECUTOR.remove(load.work);
    }

    private void enqueue(Activity activity, ImageView view, boolean priority, Decode decode, Runnable ready) {
        if (paused || closed || activity == null || view == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        Load existing = pending.get(view);
        if (existing != null) {
            if (!priority) {
                return;
            }
            cancel(view);
        }
        view.setTag(R.id.tag_image_ready_callback, ready);
        WeakReference<Activity> activityRef = new WeakReference<>(activity);
        WeakReference<ImageView> viewRef = new WeakReference<>(view);
        Load load = new Load();
        load.work = () -> {
            Drawable result;
            try {
                load.checkActive();
                result = decode.run(load);
            } catch (OutOfMemoryError oom) {
                trimMemory();
                Log.w(TAG, "Preview decode OOM; caches trimmed");
                result = null;
            } catch (Exception unavailable) {
                if (!load.cancelled) {
                    Log.d(TAG, "Preview load failed: " + unavailable.getMessage());
                }
                result = null;
            }
            Drawable preview = result;
            Activity host = activityRef.get();
            if (host == null || host.isFinishing() || host.isDestroyed() || load.cancelled) {
                return;
            }
            host.runOnUiThread(() -> {
                ImageView target = viewRef.get();
                if (target == null || pending.get(target) != load) {
                    return;
                }
                pending.remove(target);
                Object tag = target.getTag(R.id.tag_image_ready_callback);
                target.setTag(R.id.tag_image_ready_callback, null);
                if (closed || host.isFinishing() || host.isDestroyed()) {
                    return;
                }
                if (preview != null) {
                    retries.remove(target);
                    target.setImageDrawable(preview);
                } else if (target.isAttachedToWindow()) {
                    retries.put(target, SystemClock.elapsedRealtime() + 20_000);
                }
                if (tag instanceof Runnable cb) {
                    cb.run();
                }
            });
        };
        pending.put(view, load);
        (priority ? SHARED_PRIORITY_EXECUTOR : SHARED_TILE_EXECUTOR).execute(load.work);
    }

    void loadPreview(Activity activity, ImageView view, String url, String poster, Runnable ready) {
        loadPreview(activity, view, url, poster, 960, true, ready);
    }

    void loadTile(Activity activity, ImageView view, String url, String poster, Runnable ready) {
        loadTile(activity, view, url, poster, true, ready);
    }

    void loadTile(
            Activity activity, ImageView view, String url, String poster, boolean allowAnimation, Runnable ready) {
        loadPreview(activity, view, url, poster, 384, allowAnimation, ready);
    }

    void loadAvatar(Activity activity, ImageView view, String url, Runnable ready) {
        Resources resources = activity.getApplicationContext().getResources();
        enqueue(activity, view, true, load -> networkPreview(resources, load, url, 4 * MIB, 256, true), ready);
    }

    static void configureForDevice(Context context) {
        if (context == null) {
            return;
        }
        int maxBytes = DevicePerformanceProfile.imageCacheMaxBytes(context);
        int budget = (int) Math.min(maxBytes, Math.max(2L * MIB, Runtime.getRuntime().maxMemory() / 8));
        ENCODED.resize(budget);
        POSTERS.resize(Math.max(MIB, budget / 2));
    }

    static void trimMemory() {
        POSTERS.evictAll();
        ENCODED.evictAll();
    }

    private void loadPreview(
            Activity activity,
            ImageView view,
            String url,
            String poster,
            int edge,
            boolean allowAnimation,
            Runnable ready) {
        Resources resources = activity.getApplicationContext().getResources();
        int limit = edge > 384 ? DETAIL_PREVIEW_MAX_BYTES : TILE_PREVIEW_MAX_BYTES;
        enqueue(activity, view, edge > 384, load -> {
            if (!allowAnimation) {
                String primary = (poster != null && !poster.isEmpty()) ? poster : url;
                String fallback = (url != null && !url.isEmpty() && !url.equals(primary)) ? url : null;
                try {
                    return networkPreview(resources, load, primary, limit, edge, false);
                } catch (Exception error) {
                    load.checkActive();
                    return fallback == null ? null : networkPreview(resources, load, fallback, limit, edge, false);
                }
            }
            try {
                return networkPreview(resources, load, url, limit, edge, true);
            } catch (Exception error) {
                load.checkActive();
                return (poster == null || poster.isEmpty() || poster.equals(url))
                        ? null : networkPreview(resources, load, poster, 6 * MIB, edge, true);
            }
        }, ready);
    }

    private static Drawable networkPreview(
            Resources resources, Load load, String url, int limit, int edge, boolean allowAnimation)
            throws IOException {
        return cachedDecode(resources, load, new SourceKey(url, 0, 0, 0), edge, limit, allowAnimation,
                () -> fetch(load, url, limit));
    }

    private interface ReadBytes {
        ByteBuffer read() throws IOException;
    }

    private static Drawable cachedDecode(
            Resources resources, Load load, SourceKey key, int edge, int limit, boolean allowAnimation, ReadBytes read)
            throws IOException {
        load.checkActive();
        ImageKey naturalKey = new ImageKey(key, edge, false);
        Bitmap poster = POSTERS.get(naturalKey);
        if (poster != null) {
            return new BitmapDrawable(resources, poster);
        }
        if (!allowAnimation) {
            ImageKey staticKey = new ImageKey(key, edge, true);
            Bitmap staticPoster = POSTERS.get(staticKey);
            if (staticPoster != null) {
                return new BitmapDrawable(resources, staticPoster);
            }
            ByteBuffer buffer = ENCODED.get(key);
            if (buffer == null) {
                buffer = read.read();
            }
            if (buffer.capacity() > limit) {
                throw new IOException(AppLocale.tr("预览过大", "Preview too large"));
            }
            load.checkActive();
            Bitmap decoded = decodeBitmap(ImageDecoder.createSource(buffer.asReadOnlyBuffer()), edge);
            POSTERS.put(staticKey, decoded);
            return new BitmapDrawable(resources, decoded);
        }
        ByteBuffer buffer = ENCODED.get(key);
        boolean missed = buffer == null;
        if (missed) {
            buffer = read.read();
        }
        if (buffer.capacity() > limit) {
            throw new IOException(AppLocale.tr("预览过大", "Preview too large"));
        }
        load.checkActive();
        Drawable drawable = decodePreview(ImageDecoder.createSource(buffer.asReadOnlyBuffer()), edge);
        if (drawable instanceof BitmapDrawable bitmap) {
            POSTERS.put(naturalKey, bitmap.getBitmap());
        }
        // Cache encoded bytes only for animations (e.g. GIF/animated WebP); static bitmaps live in POSTERS.
        if (missed && !(drawable instanceof BitmapDrawable) && buffer.capacity() <= ENCODED_CACHE_ENTRY_MAX_BYTES) {
            ENCODED.put(key, buffer);
        }
        return drawable;
    }

    void loadLocal(Activity activity, ImageView view, WorkshopTasks.Downloaded item, int edge, Runnable ready) {
        loadLocal(activity, view, item, edge, true, ready);
    }

    void loadLocal(
            Activity activity,
            ImageView view,
            WorkshopTasks.Downloaded item,
            int edge,
            boolean allowAnimation,
            Runnable ready) {
        Resources resources = activity.getApplicationContext().getResources();
        enqueue(activity, view, edge > 384, load -> decodeLocal(resources, load, item, edge, allowAnimation), ready);
    }

    void loadDownloadedPreview(Activity activity, ImageView view, String id, Runnable ready) {
        Context appCtx = activity.getApplicationContext();
        Resources resources = appCtx.getResources();
        enqueue(activity, view, true, load -> {
            WorkshopTasks.Downloaded item = WorkshopTasks.find(appCtx, id);
            return item == null ? null : decodeLocal(resources, load, item, 960, true);
        }, ready);
    }

    private static Drawable decodeLocal(
            Resources resources, Load load, WorkshopTasks.Downloaded item, int edge, boolean allowAnimation)
            throws Exception {
        int limit = edge > 384 ? DETAIL_PREVIEW_MAX_BYTES : TILE_PREVIEW_MAX_BYTES;
        File local = item.previewFile;
        if (local != null && local.isFile()) {
            try { return localPreview(resources, load, local, 0, local.length(), edge, limit, allowAnimation); }
            catch (IOException ignored) { load.checkActive(); }
        }
        if (item.packageFile == null) {
            return null;
        }
        var pkg = item.packageInfo == null
                ? cn.mirage.mobilehelper.protocol.MobilePackage.inspect(item.packageFile) : item.packageInfo;
        return localPreview(
                resources, load, item.packageFile, pkg.previewOffset, pkg.previewLength, edge, limit, allowAnimation);
    }

    private static Drawable localPreview(
            Resources resources, Load load, File file, long offset, long size, int edge, int limit,
            boolean allowAnimation)
            throws IOException {
        SourceKey key = new SourceKey(file.getAbsolutePath(), file.lastModified(), offset, size);
        return cachedDecode(resources, load, key, edge, limit, allowAnimation,
                () -> readLocalSlice(file, offset, size, limit, load));
    }

    private static Bitmap decodeBitmap(ImageDecoder.Source source, int maxEdge) throws IOException {
        return ImageDecoder.decodeBitmap(source, (decoder, info, ignored) -> {
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            int edge = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
            if (edge > maxEdge) {
                decoder.setTargetSize(
                        Math.max(1, (int) ((long) info.getSize().getWidth() * maxEdge / edge)),
                        Math.max(1, (int) ((long) info.getSize().getHeight() * maxEdge / edge)));
            }
        });
    }

    private static ByteBuffer readLocalSlice(File file, long offset, long size, int limit, Load load)
            throws IOException {
        if (size <= 0 || size > limit) {
            throw new IOException(AppLocale.tr("预览大小无效", "Invalid preview size"));
        }
        try (var input = new java.io.RandomAccessFile(file, "r")) {
            if (offset < 0 || size > input.length() - offset) {
                throw new IOException(AppLocale.tr("预览已变更", "Preview changed"));
            }
            var buffer = ByteBuffer.allocateDirect((int) size);
            var channel = input.getChannel();
            channel.position(offset);
            while (buffer.hasRemaining()) {
                if (load != null) {
                    load.checkActive();
                }
                if (channel.read(buffer) < 0) {
                    throw new IOException(AppLocale.tr("预览文件不完整", "Incomplete preview file"));
                }
            }
            buffer.flip();
            return buffer;
        }
    }

    static Bitmap decodeStaticPreview(
            Context context, WorkshopTasks.Downloaded localItem, String remoteUrl, int maxEdge) {
        if (context == null) {
            return null;
        }
        int edge = Math.max(64, maxEdge);
        if (localItem != null) {
            int limit = 20 * MIB;
            File local = localItem.previewFile;
            if (local != null && local.isFile() && !java.nio.file.Files.isSymbolicLink(local.toPath())) {
                try {
                    ByteBuffer buf = readLocalSlice(local, 0L, local.length(), limit, null);
                    return decodeBitmap(ImageDecoder.createSource(buf.asReadOnlyBuffer()), edge);
                } catch (Exception | OutOfMemoryError ignored) {
                    // Ignored: fallback when thumbnail or bitmap decoding exhausts memory.
                }
            }
            if (localItem.packageFile != null && localItem.packageFile.isFile()
                    && !java.nio.file.Files.isSymbolicLink(localItem.packageFile.toPath())) {
                try {
                    var pkg = localItem.packageInfo == null
                            ? cn.mirage.mobilehelper.protocol.MobilePackage.inspect(localItem.packageFile)
                            : localItem.packageInfo;
                    ByteBuffer buf = readLocalSlice(
                            localItem.packageFile, pkg.previewOffset, pkg.previewLength, limit, null);
                    return decodeBitmap(ImageDecoder.createSource(buf.asReadOnlyBuffer()), edge);
                } catch (Exception | OutOfMemoryError ignored) {
                    // Ignored: fallback when thumbnail or bitmap decoding exhausts memory.
                }
            }
        }
        if (remoteUrl == null || remoteUrl.isEmpty()) {
            return null;
        }
        SourceKey key = new SourceKey(remoteUrl, 0, 0, 0);
        for (int candidateEdge : new int[]{edge, 960, 384}) {
            Bitmap cached = POSTERS.get(new ImageKey(key, candidateEdge, false));
            if (cached == null || cached.isRecycled()) {
                cached = POSTERS.get(new ImageKey(key, candidateEdge, true));
            }
            if (cached != null && !cached.isRecycled()) {
                return cached;
            }
        }
        try {
            ByteBuffer buffer = ENCODED.get(key);
            if (buffer == null) {
                buffer = fetch(new Load(), remoteUrl, 12 * MIB);
            }
            return decodeBitmap(ImageDecoder.createSource(buffer.asReadOnlyBuffer()), edge);
        } catch (Exception | OutOfMemoryError ignored) {
            return null;
        }
    }

    private static Drawable decodePreview(ImageDecoder.Source source, int maxEdge) throws IOException {
        return ImageDecoder.decodeDrawable(source, (decoder, info, ignored) -> {
            int edge = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
            if (edge > maxEdge) {
                decoder.setTargetSize(
                        Math.max(1, (int) ((long) info.getSize().getWidth() * maxEdge / edge)),
                        Math.max(1, (int) ((long) info.getSize().getHeight() * maxEdge / edge)));
            }
        });
    }

    static void setPlaying(ImageView view, boolean playing) {
        if (view == null || !(view.getDrawable() instanceof AnimatedImageDrawable animation)) {
            return;
        }
        if (playing && !animation.isRunning()) {
            animation.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE);
            animation.start();
        } else if (!playing && animation.isRunning()) {
            animation.stop();
        }
    }

    private static HttpUrl validateSteamHttpsUrl(HttpUrl parsed) throws IOException {
        if (parsed == null
                || !"https".equals(parsed.scheme())
                || parsed.port() != 443
                || !parsed.username().isEmpty()
                || !parsed.password().isEmpty()) {
            throw new IOException(AppLocale.tr("预览地址无效", "Invalid preview URL"));
        }
        String host = parsed.host().toLowerCase(Locale.ROOT);
        if (!(host.endsWith(".steamusercontent.com")
                || host.endsWith(".steamstatic.com")
                || host.endsWith(".steamuserimages-a.akamaihd.net")
                || host.equals("steamuserimages-a.akamaihd.net")
                || host.endsWith(".steamcdn-a.akamaihd.net")
                || host.equals("steamcdn-a.akamaihd.net"))) {
            throw new IOException(AppLocale.tr("预览地址无效", "Invalid preview URL"));
        }
        return parsed;
    }

    private static ByteBuffer fetch(Load load, String url, int limit) throws IOException {
        HttpUrl current = validateSteamHttpsUrl(url == null ? null : HttpUrl.parse(url));
        for (int redirectCount = 0; redirectCount <= 3; redirectCount++) {
            Call call = HTTP.newCall(new Request.Builder().url(current).build());
            load.call = call;
            try {
                load.checkActive();
                try (var response = call.execute()) {
                    int code = response.code();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String location = response.header("Location");
                        if (location == null || location.isEmpty() || redirectCount == 3) {
                            throw new IOException(AppLocale.tr("预览不可用", "Preview unavailable"));
                        }
                        current = validateSteamHttpsUrl(current.resolve(location));
                        continue;
                    }
                    var body = response.body();
                    if (!response.isSuccessful() || body == null) {
                        throw new IOException(AppLocale.tr("预览不可用", "Preview unavailable"));
                    }
                    return load.readPreview(body.source(), body.contentLength(), limit);
                }
            } finally {
                load.call = null;
            }
        }
        throw new IOException(AppLocale.tr("预览不可用", "Preview unavailable"));
    }

    void close() {
        closed = true;
        pause();
    }

    void resume() {
        if (!closed) {
            paused = false;
        }
    }

    void pause() {
        paused = true;
        for (Load load : pending.values()) {
            load.cancel();
            SHARED_TILE_EXECUTOR.remove(load.work);
            SHARED_PRIORITY_EXECUTOR.remove(load.work);
        }
        pending.clear();
    }
}
