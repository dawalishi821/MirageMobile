package cn.mirage.steam;

import static cn.mirage.steam.SteamLocale.tr;
import static cn.mirage.steam.SteamLocale.trf;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.networking.steam3.ProtocolTypes;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_AreFilesInSubscriptionList_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_GetDetails_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_GetUserFiles_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_QueryFiles_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_Subscribe_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.CPublishedFile_Unsubscribe_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.PublishedFileDetails;
import in.dragonbra.javasteam.rpc.service.PublishedFile;
import in.dragonbra.javasteam.steam.authentication.AuthPollResult;
import in.dragonbra.javasteam.steam.authentication.AuthSession;
import in.dragonbra.javasteam.steam.authentication.AuthSessionDetails;
import in.dragonbra.javasteam.steam.cdn.Client;
import in.dragonbra.javasteam.steam.discovery.ServerRecord;
import in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages;
import in.dragonbra.javasteam.steam.handlers.steamuser.AnonymousLogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

import java.io.Closeable;
import java.io.IOException;
import java.net.SocketException;
import java.security.SecureRandom;
import java.security.Security;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** SteamKit-equivalent Android/JVM core. Public browsing uses a real anonymous Steam session. */
public final class SteamCore implements Closeable {
    public static String accountRequiredMessage() {
        return tr("需要登录已购入 Wallpaper Engine 的 Steam 账号", "Sign in to a Steam account that owns Wallpaper Engine");
    }

    public static final int APP_ID = 431960;
    public static final int WORKSHOP_PAGE_SIZE = 20;
    // QueryFiles rejects offsets greater than 50,000 even when its match total is higher.
    public static final int WORKSHOP_QUERY_PAGE_LIMIT = 50_000 / WORKSHOP_PAGE_SIZE + 1;

    private static final int WORKSHOP_SUBSCRIPTION_LIST = 1;
    private static final int WORKSHOP_FILETYPE_ITEMS = 18;
    private static final long STEAM_ID64_INDIVIDUAL_BASE = 76561197960265728L;
    private static final long STEAM_ID64_INDIVIDUAL_MAX = 76561202255233023L;

    public static final class Credentials {
        public final String account;
        public final String refreshToken;
        public final String guardData;

        public Credentials(String account, String refreshToken, String guardData) {
            this.account = account;
            this.refreshToken = refreshToken;
            this.guardData = guardData;
        }
    }
    public enum StatePhase {
        IDLE,
        GUEST,
        CONNECTING,
        GENERATING_QR,
        VERIFYING_CREDENTIALS,
        WAITING_CONFIRMATION,
        WAITING_RESULT,
        CONFIRMING_TIMEOUT_RESULT,
        SIGNED_IN,
        CANCELLED,
        FAILED;

        public boolean isVerifyingOrWaitingResult() {
            return this == VERIFYING_CREDENTIALS || this == WAITING_RESULT;
        }

        public boolean isInProgress() {
            return switch (this) {
                case CONNECTING,
                        GENERATING_QR,
                        VERIFYING_CREDENTIALS,
                        WAITING_CONFIRMATION,
                        WAITING_RESULT,
                        CONFIRMING_TIMEOUT_RESULT -> true;
                default -> false;
            };
        }
    }

    public static final class CredentialStoreException extends IOException {
        public CredentialStoreException(String message) {
            super(message);
        }

        public CredentialStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public interface CredentialStore {
        Credentials load() throws Exception;
        void save(Credentials credentials) throws Exception;
        void clear() throws Exception;
    }

    public interface AuthUi {
        CompletableFuture<String> code(String kind, String hint, boolean incorrect);
        CompletableFuture<Boolean> confirm();
        void qr(String url);
    }

    public interface Listener {
        void state(String message);
    }

    @FunctionalInterface
    interface StateSink {
        void update(StatePhase phase, String message);
    }
    public static final class Page {
        public final List<WorkshopItem> items;
        public final long total;
        public final int pageCount;
        public final int returnedCount;

        Page(List<WorkshopItem> items, int total, int returnedCount, int pageLimit) {
            this.items = List.copyOf(items);
            this.total = Integer.toUnsignedLong(total);
            this.returnedCount = returnedCount;
            this.pageCount = (int) Math.min(
                    pageLimit, Math.max(1, (this.total + WORKSHOP_PAGE_SIZE - 1) / WORKSHOP_PAGE_SIZE));
        }
    }

    private final CredentialStore store;
    private final Listener listener;
    private final ReentrantLock connectionGate = new ReentrantLock();
    private final Object sessionGate = new Object();
    private final AtomicInteger authGeneration = new AtomicInteger();
    private volatile boolean guestOnly;
    private Call directoryCall;
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(SteamSsrfGuard.HOST_GUARD_INTERCEPTOR)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(WorkshopCdn::limitStalledRequests)
            .addInterceptor(chain -> {
                Request request = chain.request();
                return chain.proceed(request.newBuilder().url(normalizeManifestUrl(request.url())).build());
            })
            .build();
    private volatile Connection connection;
    private final OkHttpClient communityHttp = http.newBuilder()
            .retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .build();
    private final OkHttpClient accountHttp = communityHttp.newBuilder()
            .dispatcher(new Dispatcher())
            .addInterceptor(chain -> {
                requireAccountMode();
                return chain.proceed(chain.request());
            })
            .build();
    private volatile String account = "";
    private volatile StatePhase statePhase = StatePhase.IDLE;
    private volatile String state = tr("尚未连接 Steam", "Not connected to Steam");
    private volatile boolean authBusy;
    private volatile boolean connecting;
    private final Object communityGate = new Object();
    private record CommunitySession(Connection connection, String steamId, String token, long expires) {}
    private volatile CommunitySession communitySession;
    private final int loginId = 1 + new SecureRandom().nextInt(Integer.MAX_VALUE - 1);

    static void ensureBouncyCastle() {
        synchronized (SteamCore.class) {
            if (!(Security.getProvider("BC") instanceof BouncyCastleProvider)) {
                Security.removeProvider("BC");
                Security.addProvider(new BouncyCastleProvider());
            }
        }
    }

    public SteamCore(CredentialStore store, Listener listener) {
        ensureBouncyCastle();
        this.store = store;
        this.listener = listener;
    }

    public String state() {
        return state;
    }

    public StatePhase statePhase() {
        return statePhase;
    }

    public boolean isVerifyingOrWaitingResult() {
        return statePhase.isVerifyingOrWaitingResult();
    }

    public boolean isInProgress() {
        return statePhase.isInProgress();
    }

    public String account() {
        return guestOnly ? "" : account;
    }

    public boolean loggedIn() {
        Connection c = connection;
        return !guestOnly && c != null && c.user && c.online();
    }

    private void state(StatePhase phase, String value) {
        statePhase = phase;
        state = value;
        listener.state(value);
    }

    public void setGuestOnly(boolean value) {
        Connection previous;
        Call call;
        synchronized (sessionGate) {
            if (guestOnly == value) {
                return;
            }
            guestOnly = value;
            authGeneration.incrementAndGet();
            call = directoryCall;
            directoryCall = null;
            previous = connection;
            connection = null;
            account = "";
            communitySession = null;
            if (value) {
                accountHttp.dispatcher().cancelAll();
            }
            state(
                    value ? StatePhase.GUEST : StatePhase.IDLE,
                    value ? tr("Steam 访客模式", "Steam guest mode") : tr("尚未连接 Steam", "Not connected to Steam"));
        }
        if (call != null) {
            call.cancel();
        }
        if (previous != null) {
            previous.close();
        }
    }

    private void requireAccountMode() throws IOException {
        if (guestOnly) {
            throw new IOException(accountRequiredMessage());
        }
    }

    static final class Connection implements Closeable {
        final SteamClient client;
        final PublishedFile files;
        final OkHttpClient clientHttp;
        final CompletableFuture<Void> disconnected = new CompletableFuture<>();
        final CompletableFuture<Void> connected = new CompletableFuture<>();
        final CompletableFuture<LoggedOnCallback> loggedOn = new CompletableFuture<>();
        final Set<CompletableFuture<?>> inFlightRpcs = ConcurrentHashMap.newKeySet();
        final Thread callbacks;
        volatile boolean closed;
        volatile boolean user;
        private Client cdn;
        private record RecentDetail(PublishedFileDetails item, long received) {}
        private final Map<String, RecentDetail> recentDetails = new LinkedHashMap<>();

        synchronized void rememberDetail(String id, PublishedFileDetails detail) {
            recentDetails.remove(id);
            recentDetails.put(id, new RecentDetail(detail, System.nanoTime()));
            if (recentDetails.size() > 24) {
                recentDetails.remove(recentDetails.keySet().iterator().next());
            }
        }

        synchronized PublishedFileDetails recentDetail(String id) {
            RecentDetail detail = recentDetails.get(id);
            return detail != null && System.nanoTime() - detail.received < TimeUnit.MINUTES.toNanos(2)
                    ? detail.item : null;
        }

        long recentManifest(String id) {
            PublishedFileDetails detail = recentDetail(id);
            return detail == null ? 0 : detail.getHcontentFile();
        }

        Connection(OkHttpClient http) {
            clientHttp = http.newBuilder()
                    .dispatcher(new Dispatcher())
                    .connectionPool(new ConnectionPool())
                    .eventListenerFactory(CdnRequests.listenerFactory())
                    .build();
            client = new SteamClient(SteamConfiguration.create(builder -> builder
                    .withProtocolTypes(ProtocolTypes.WEB_SOCKET)
                    .withConnectionTimeout(20_000)
                    .withHttpClient(clientHttp)));
            CallbackManager manager = new CallbackManager(client);
            manager.subscribe(ConnectedCallback.class, ignored -> connected.complete(null));
            manager.subscribe(DisconnectedCallback.class, ignored -> {
                IOException error = new SocketException(tr("Steam 连接已断开", "Steam connection disconnected"));
                disconnected.completeExceptionally(error);
                connected.completeExceptionally(error);
                loggedOn.completeExceptionally(error);
                failInFlightRpcs(error);
                // Reap callback thread and per-connection OkHttp pool immediately on server disconnect.
                close();
            });
            manager.subscribe(LoggedOnCallback.class, loggedOn::complete);
            files = client.getHandler(SteamUnifiedMessages.class).createService(PublishedFile.class);
            callbacks = new Thread(() -> {
                while (!closed && !Thread.currentThread().isInterrupted()) {
                    try {
                        manager.runWaitCallbacks(250L);
                    } catch (Throwable error) {
                        if (!closed) {
                            loggedOn.completeExceptionally(error);
                            // Close this connection immediately so online() never stays true on a dead callback loop.
                            close();
                        }
                        if (error instanceof VirtualMachineError fatal) {
                            throw fatal;
                        }
                        break;
                    }
                }
            }, "mirage-steam-callbacks");
            callbacks.setDaemon(true);
            callbacks.start();
        }

        boolean online() {
            LoggedOnCallback result = loggedOn.getNow(null);
            return !closed
                    && client.isConnected()
                    && loggedOn.isDone()
                    && !loggedOn.isCompletedExceptionally()
                    && result != null
                    && result.getResult() == EResult.OK;
        }

        synchronized Client cdn() throws IOException {
            if (closed) {
                throw new SocketException(tr("Steam 连接已断开", "Steam connection disconnected"));
            }
            if (cdn == null) {
                cdn = new Client(client);
            }
            return cdn;
        }

        private void failInFlightRpcs(Throwable error) {
            for (CompletableFuture<?> f : inFlightRpcs) {
                f.completeExceptionally(error);
            }
            inFlightRpcs.clear();
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            IOException closedError = new IOException(tr("Steam 连接已关闭", "Steam connection closed"));
            disconnected.completeExceptionally(closedError);
            connected.completeExceptionally(closedError);
            loggedOn.completeExceptionally(closedError);
            failInFlightRpcs(closedError);
            if (cdn != null) {
                cdn.close();
            }
            client.disconnect();
            callbacks.interrupt();
            clientHttp.dispatcher().cancelAll();
            clientHttp.dispatcher().executorService().shutdownNow();
            clientHttp.connectionPool().evictAll();
        }
    }

    private record ConnectionObserver(Runnable activity, Consumer<Call> directory, BooleanSupplier cancelled) {
        static final ConnectionObserver NONE = new ConnectionObserver(() -> {}, ignored -> {}, () -> false);
    }

    private List<String> endpoints(int generation, ConnectionObserver observer) throws Exception {
        Request request = new Request.Builder()
                .url("https://api.steampowered.com/ISteamDirectory/GetCMListForConnect/v1/?cellid=0&cmtype=websockets")
                .build();
        var call = http.newCall(request);
        call.timeout().timeout(WorkshopDownload.REQUEST_IDLE_MS, TimeUnit.MILLISECONDS);
        synchronized (sessionGate) {
            checkGeneration(generation);
            directoryCall = call;
        }
        observer.directory.accept(call);
        try (var response = call.execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException(tr("无法获取 Steam 服务器列表", "Failed to get Steam server list"));
            }
            var source = response.body().source();
            if (source.request(2 * 1024 * 1024L + 1)) {
                throw new IOException(tr("Steam 服务器列表响应过大", "Steam server list response too large"));
            }
            String json = source.readUtf8();
            List<String> endpoints = new ArrayList<>();
            try {
                for (var entry : JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("response")
                        .getAsJsonArray("serverlist")) {
                    String endpoint = entry.getAsJsonObject().get("endpoint").getAsString();
                    // Port 443 works on mobile networks that block Steam's 27018 port.
                    if (endpoint.matches("[A-Za-z0-9.-]+:443")
                            && !SteamSsrfGuard.isDisallowedHost(endpoint.substring(0, endpoint.length() - 4))
                            && !endpoints.contains(endpoint)) {
                        endpoints.add(endpoint);
                    }
                }
            } catch (RuntimeException malformed) {
                throw new IOException(tr("Steam 服务器列表格式无效", "Invalid Steam server list format"), malformed);
            }
            if (endpoints.isEmpty()) {
                throw new IOException(
                        tr("Steam 未返回可用的安全 WebSocket 服务器", "Steam returned no usable secure WebSocket servers"));
            }
            return endpoints;
        } catch (IOException error) {
            if (!call.isCanceled()) {
                http.connectionPool().evictAll();
            }
            throw error;
        } finally {
            observer.directory.accept(null);
            synchronized (sessionGate) {
                if (directoryCall == call) {
                    directoryCall = null;
                }
            }
        }
    }

    private Connection connect(int generation, ConnectionObserver observer) throws Exception {
        state(StatePhase.CONNECTING, tr("正在获取 Steam 服务器…", "Fetching Steam servers…"));
        observer.activity.run();
        List<String> endpoints = endpoints(generation, observer);
        Exception last = null;
        for (int index = 0; index < Math.min(4, endpoints.size()); index++) {
            checkGeneration(generation);
            observer.activity.run();
            state(
                    StatePhase.CONNECTING,
                    trf("正在连接 Steam（%d/%d）…", "Connecting to Steam (%d/%d)…", index + 1,
                    Math.min(4, endpoints.size())));
            Connection current = new Connection(http);
            try {
                synchronized (sessionGate) {
                    checkGeneration(generation);
                    connection = current;
                    current.client.connect(ServerRecord.createWebSocketServer(endpoints.get(index)));
                }
                current.connected.get(25, TimeUnit.SECONDS);
                checkGeneration(generation);
                return current;
            } catch (Exception error) {
                current.close();
                http.connectionPool().evictAll();
                if (error instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    throw error;
                }
                last = error;
            }
        }
        throw new IOException(
                tr("无法连接 Steam，请检查网络后重试", "Unable to connect to Steam, check your network and retry"), last);
    }

    private void logOn(Connection current, Credentials credentials, int generation) throws Exception {
        state(StatePhase.CONNECTING, tr("正在建立 Steam 会话…", "Establishing Steam session…"));
        LogOnDetails details = new LogOnDetails();
        details.setUsername(credentials.account);
        details.setAccessToken(credentials.refreshToken);
        details.setLoginID(loginId);
        synchronized (sessionGate) {
            checkGeneration(generation);
            requireAccountMode();
            current.client.getHandler(SteamUser.class).logOn(details);
        }
        LoggedOnCallback result = current.loggedOn.get(35, TimeUnit.SECONDS);
        if (result.getResult() != EResult.OK) {
            throw new SteamLoginError(result.getResult());
        }
        synchronized (sessionGate) {
            checkGeneration(generation);
            current.user = true;
            account = credentials.account;
            state(StatePhase.SIGNED_IN, tr("Steam 已登录：", "Steam signed in: ") + account);
        }
    }

    private Connection logOnWithRetry(Connection current, Credentials credentials, int generation,
                                      ConnectionObserver observer) throws Exception {
        try {
            observer.activity.run();
            logOn(current, credentials, generation);
            return current;
        } catch (Exception error) {
            if (!SteamLoginError.retryable(error)) {
                throw error;
            }
            checkGeneration(generation);
            current.close();
            var retry = connect(generation, observer);
            observer.activity.run();
            logOn(retry, credentials, generation);
            return retry;
        }
    }

    private Connection ensure(boolean authenticated) throws Exception {
        return ensure(authenticated, ConnectionObserver.NONE);
    }

    private Connection ensure(boolean authenticated, ConnectionObserver observer) throws Exception {
        if (authenticated) {
            requireAccountMode();
        }
        if (authBusy && !guestOnly) {
            throw new IOException(
                    tr("Steam 正在登录，请完成验证后重试", "Steam sign-in in progress, complete verification and retry"));
        }
        // A download queued behind a reconnect must be able to stop without closing the owner's session.
        connectionGate.lockInterruptibly();
        try {
            WorkshopDownload.check(observer.cancelled());
            Connection current;
            boolean guest;
            int generation;
            synchronized (sessionGate) {
                if (authenticated) {
                    requireAccountMode();
                }
                current = connection;
                guest = guestOnly;
                generation = authGeneration.get();
                if (current != null && current.online() && (guest ? !current.user : !authenticated || current.user)) {
                    return current;
                }
                if (current != null) {
                    connection = null;
                }
            }
            if (current != null) {
                current.close();
            }
            Credentials saved = guest ? null : store.load();
            if (authenticated && saved == null) {
                throw new IOException(accountRequiredMessage());
            }
            try {
                connecting = true;
                checkGeneration(generation);
                current = connect(generation, observer);
                if (saved != null) {
                    current = logOnWithRetry(current, saved, generation, observer);
                } else {
                    current.client.getHandler(SteamUser.class).logOnAnonymous(new AnonymousLogOnDetails());
                    LoggedOnCallback result = current.loggedOn.get(30, TimeUnit.SECONDS);
                    if (result.getResult() != EResult.OK) {
                        throw new IOException(
                                tr("Steam 访客连接失败：", "Steam guest connection failed: ") + result.getResult());
                    }
                    synchronized (sessionGate) {
                        checkGeneration(generation);
                        state(StatePhase.GUEST, tr("Steam 访客已连接，可浏览作品", "Steam guest connected, ready to browse"));
                    }
                }
                return current;
            } catch (Exception error) {
                Connection active;
                synchronized (sessionGate) {
                    active = connection;
                    connection = null;
                }
                if (active != null) {
                    active.close();
                }
                if (generation == authGeneration.get()) {
                    state(
                            StatePhase.FAILED,
                            saved == null
                                    ? tr("Steam 访客连接失败", "Steam guest connection failed")
                                    : tr("Steam 登录未恢复", "Steam sign-in not restored"));
                }
                throw error;
            } finally {
                connecting = false;
            }
        } finally {
            connectionGate.unlock();
        }
    }

    public void loginPassword(String username, String password, AuthUi ui) throws Exception {
        authenticate(username, password, ui, false);
    }
    public void loginQr(AuthUi ui) throws Exception { authenticate("", "", ui, true); }

    private void authenticate(String username, String password, AuthUi ui, boolean qr) throws Exception {
        final int generation;
        Call pendingDirectory;
        Connection inFlight;
        synchronized (sessionGate) {
            requireAccountMode();
            generation = authGeneration.incrementAndGet();
            authBusy = true;
            pendingDirectory = directoryCall;
            directoryCall = null;
            inFlight = connecting ? connection : null;
            if (inFlight != null) {
                connection = null;
            }
        }
        // Abort any slow in-flight anonymous connect/directory call before acquiring connectionGate.
        if (pendingDirectory != null) {
            pendingDirectory.cancel();
        }
        if (inFlight != null) {
            inFlight.close();
        }
        try {
            connectionGate.lockInterruptibly();
            try {
                checkGeneration(generation);
                String phase = tr("连接 Steam", "Connect to Steam");
                try {
                    Connection existing;
                    synchronized (sessionGate) {
                        existing = connection;
                        connection = null;
                    }
                    if (existing != null) {
                        existing.close();
                    }
                    Connection current = connect(generation, ConnectionObserver.NONE);
                    checkGeneration(generation);
                    SteamGuardFlow guard = new SteamGuardFlow(current.disconnected);
                    AuthSessionDetails details = new AuthSessionDetails();
                    details.deviceFriendlyName = "Mirage Android";
                    details.persistentSession = true;
                    AuthSession session;
                    if (qr) {
                        phase = tr("创建扫码登录", "Create QR sign-in");
                        state(StatePhase.GENERATING_QR, tr("正在生成 Steam 登录二维码…", "Generating Steam sign-in QR code…"));
                        var scan = guard.awaitRpc(current.client.getAuthentication().beginAuthSessionViaQR(details));
                        scan.setChallengeUrlChanged(changed -> ui.qr(changed.getChallengeUrl()));
                        ui.qr(scan.getChallengeUrl());
                        session = scan;
                    } else {
                        phase = tr("验证账号密码", "Verify credentials");
                        state(StatePhase.VERIFYING_CREDENTIALS, tr("正在验证 Steam 账号…", "Verifying Steam account…"));
                        details.username = username;
                        details.password = password;
                        // An unreadable old record must not prevent a fresh sign-in.
                        try {
                            Credentials saved = store.load();
                            if (saved != null && username.equalsIgnoreCase(saved.account)) {
                                details.guardData = saved.guardData;
                            }
                        } catch (Exception ignored) {
                            // Ignored: optional read or probe failed; fallback applies.
                        }
                        try {
                            session = guard.awaitRpc(
                                    current.client.getAuthentication().beginAuthSessionViaCredentials(details));
                        } finally {
                            details.password = null;
                        }
                    }
                    phase = tr("等待 Steam Guard", "Wait for Steam Guard");
                    AuthPollResult result = guard.finish(session, ui, this::state);
                    ui.qr("");
                    checkGeneration(generation);
                    String guardData = result.getNewGuardData();
                    if (guardData == null || guardData.isEmpty()) {
                        guardData = details.guardData;
                    }
                    Credentials credentials = new Credentials(
                            result.getAccountName(), result.getRefreshToken(), guardData);
                    // The grant is already valid. A broken connection during logOn can now be restored.
                    phase = tr("保存本机登录", "Save local session");
                    synchronized (sessionGate) {
                        checkGeneration(generation);
                        store.save(credentials);
                    }
                    phase = tr("建立 Steam 会话", "Establish Steam session");
                    checkGeneration(generation);
                    try {
                        logOnWithRetry(current, credentials, generation, ConnectionObserver.NONE);
                    } catch (Exception logOnError) {
                        // Only erase freshly saved credentials when Steam explicitly rejects them,
                        // never on transient network / DNS / SSL / socket errors.
                        if (SteamLoginError.isCredentialInvalid(logOnError) && generation == authGeneration.get()) {
                            try {
                                synchronized (sessionGate) {
                                    store.clear();
                                }
                            } catch (Exception ignored) {
                                // Ignored: best-effort cleanup.
                            }
                        }
                        throw logOnError;
                    }
                } catch (Exception error) {
                    SteamLoginError failure = error instanceof SteamLoginError existing
                            ? existing : new SteamLoginError(phase, error);
                    if (!guestOnly) {
                        boolean wasCancelled = generation != authGeneration.get();
                        state(
                                wasCancelled ? StatePhase.CANCELLED : StatePhase.FAILED,
                                wasCancelled ? tr("Steam 登录已取消", "Steam sign-in cancelled") : failure.getMessage());
                    }
                    Connection active;
                    synchronized (sessionGate) {
                        active = connection;
                        connection = null;
                    }
                    if (active != null) {
                        active.close();
                    }
                    throw failure;
                }
            } finally {
                connectionGate.unlock();
            }
        } finally {
            synchronized (sessionGate) {
                authBusy = false;
            }
        }
    }

    public void cancelLogin() {
        Call call;
        Connection current;
        boolean closeActive;
        synchronized (sessionGate) {
            authGeneration.incrementAndGet();
            call = directoryCall;
            directoryCall = null;
            communitySession = null;
            current = connection;
            closeActive = authBusy || connecting;
            if (closeActive) {
                connection = null;
            }
        }
        if (call != null) {
            call.cancel();
        }
        accountHttp.dispatcher().cancelAll();
        if (closeActive && current != null) {
            current.close();
        }
    }
    private void checkGeneration(int generation) throws IOException {
        if (Thread.currentThread().isInterrupted() || generation != authGeneration.get()) {
            throw new IOException(tr("登录已取消", "Sign-in cancelled"));
        }
    }
    public void logout() throws Exception {
        requireAccountMode();
        cancelLogin();
        connectionGate.lock();
        try {
            Connection previous;
            Call call;
            synchronized (sessionGate) {
                requireAccountMode();
                call = directoryCall;
                directoryCall = null;
                previous = connection;
                connection = null;
                communitySession = null;
                store.clear();
                account = "";
                state(StatePhase.IDLE, tr("Steam 已退出登录", "Signed out of Steam"));
            }
            if (call != null) {
                call.cancel();
            }
            accountHttp.dispatcher().cancelAll();
            if (previous != null) {
                previous.close();
            }
        } finally {
            connectionGate.unlock();
        }
    }

    public Page query(
            String search, String[] types, int sort, int page, String[] ratings, String[] categories, int days)
            throws Exception {
        return queryBranch(
                search, WorkshopTagFilter.types(types), WorkshopTagFilter.ratings(ratings), sort, page, categories,
                days);
    }

    private static <T> T awaitRpc(CompletableFuture<T> future, Connection current, long timeoutSeconds)
            throws Exception {
        final CompletableFuture<T> race = new CompletableFuture<>();
        current.inFlightRpcs.add(race);
        if (current.closed || current.disconnected.isDone()) {
            current.inFlightRpcs.remove(race);
            race.completeExceptionally(new SocketException(tr("Steam 连接已关闭", "Steam connection closed")));
        } else {
            future.whenComplete((value, err) -> {
                if (err != null) {
                    race.completeExceptionally(err);
                } else {
                    race.complete(value);
                }
            });
        }
        try {
            return race.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw e;
        } finally {
            current.inFlightRpcs.remove(race);
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private Page queryBranch(String search, WorkshopTagFilter type, WorkshopTagFilter rating,
                             int sort, int page, String[] categories, int days) throws Exception {
        Connection current = ensure(false);
        var request = CPublishedFile_QueryFiles_Request.newBuilder()
                .setAppid(APP_ID)
                .setFiletype(WORKSHOP_FILETYPE_ITEMS)
                .setQueryType(sort)
                .setDays(Math.max(1, days))
                .setPage(Math.max(1, page))
                .setNumperpage(WORKSHOP_PAGE_SIZE)
                .setSearchText(search == null ? "" : search.trim())
                .setReturnTags(true)
                .setReturnDetails(true)
                .setReturnPreviews(true)
                .setReturnShortDescription(true)
                .setStripDescriptionBbcode(true)
                .setMatchAllTags(true);
        request.addAllRequiredtags(WorkshopTagFilter.categories(categories));
        addQueryTagFilter(request, type);
        addQueryTagFilter(request, rating);
        var response = awaitRpc(current.files.queryFiles(request.build()).toFuture(), current, 40);
        if (response.getResult() != EResult.OK) {
            throw new IOException(tr("创意工坊查询失败：", "Workshop query failed: ") + response.getResult());
        }
        var body = response.getBody().build();
        List<WorkshopItem> items = new ArrayList<>();
        for (var detail : body.getPublishedfiledetailsList()) {
            if (detail.getResult() == EResult.OK.code()
                    && detail.getConsumerAppid() == APP_ID
                    && detail.getFileSize() > 0) {
                items.add(new WorkshopItem(detail));
            }
        }
        return new Page(items, body.getTotal(), body.getPublishedfiledetailsCount(), WORKSHOP_QUERY_PAGE_LIMIT);
    }

    private static void addQueryTagFilter(CPublishedFile_QueryFiles_Request.Builder request, WorkshopTagFilter filter) {
        request.addAllExcludedtags(filter.excludedTags());
        List<String> tags = filter.requiredTags();
        if (tags.size() == 1) {
            request.addRequiredtags(tags.get(0));
        } else if (tags.size() > 1) {
            request.addTaggroups(CPublishedFile_QueryFiles_Request.TagGroup.newBuilder().addAllTags(tags));
        }
    }

    public Page creatorWorks(String steamId, int page) throws Exception {
        long creator = parseId(steamId);
        var request = CPublishedFile_GetUserFiles_Request.newBuilder().setSteamid(creator).setAppid(APP_ID)
                .setType("myfiles").setFiletype(0).setPage(Math.max(1, page)).setNumperpage(WORKSHOP_PAGE_SIZE)
                .setReturnTags(true).setReturnPreviews(true).setReturnShortDescription(true)
                .setStripDescriptionBbcode(true).build();
        Connection current = ensure(false);
        var response = awaitRpc(current.files.getUserFiles(request).toFuture(), current, 40);
        if (response.getResult() != EResult.OK) {
            throw new IOException(tr("无法读取作者作品", "Unable to load creator items"));
        }
        var body = response.getBody();
        List<WorkshopItem> items = new ArrayList<>();
        for (var detail : body.getPublishedfiledetailsList()) {
            if (detail.getCreator() == creator && detail.getConsumerAppid() == APP_ID && detail.getFileSize() > 0) {
                items.add(new WorkshopItem(detail));
            }
        }
        return new Page(items, body.getTotal(), body.getPublishedfiledetailsCount(), Integer.MAX_VALUE);
    }

    public record Creator(String id, String name, String avatar) {}

    public static boolean isPublicSteamId(String value) {
        if (value == null || !value.matches("[0-9]{17}")) {
            return false;
        }
        long id = Long.parseLong(value);
        return id > STEAM_ID64_INDIVIDUAL_BASE && id <= STEAM_ID64_INDIVIDUAL_MAX;
    }

    public List<Creator> searchCreators(String nickname) throws Exception {
        String query = nickname == null ? "" : nickname.strip();
        if (query.isEmpty()) {
            return List.of();
        }
        CommunitySession session = communityAccessToken();
        String sessionId = UUID.randomUUID().toString().replace("-", "");
        var url = new HttpUrl.Builder().scheme("https").host("steamcommunity.com")
                .addPathSegments("search/SearchCommunityAjax").addQueryParameter("text", query)
                .addQueryParameter("filter", "users").addQueryParameter("page", "1")
                .addQueryParameter("steamid_user", session.steamId).addQueryParameter("sessionid", sessionId).build();
        var request = new Request.Builder().url(url).header("Referer", "https://steamcommunity.com/search/users/")
                .header("X-Requested-With", "XMLHttpRequest")
                .header(
                "Cookie", "steamLoginSecure=" + session.steamId + "%7C%7C" + session.token + "; sessionid=" + sessionId)
                .build();
        var rows = parseCreatorSearch(communityResponse(request));
        var matches = new LinkedHashMap<String, Creator>();
        int vanityLookups = 0;
        for (var row : rows) {
            if (matches.size() >= 6 || Thread.currentThread().isInterrupted()) {
                break;
            }
            Creator candidate = row.creator();
            if (!isPublicSteamId(candidate.id())) {
                if (vanityLookups >= 6) {
                    continue;
                }
                vanityLookups++;
                var profileUrl = HttpUrl.get("https://steamcommunity.com").newBuilder().addPathSegment("id")
                        .addPathSegment(row.vanity()).addPathSegment("").addQueryParameter("xml", "1").build();
                try {
                    candidate = parseCreator(null, communityResponse(new Request.Builder().url(profileUrl).build()));
                } catch (IOException unavailable) {
                    continue;
                }
            }
            matches.putIfAbsent(candidate.id(), candidate);
        }
        return List.copyOf(matches.values());
    }

    record CreatorSearchRow(Creator creator, String vanity) {}

    static List<CreatorSearchRow> parseCreatorSearch(String json) throws IOException {
        final JsonElement result;
        try {
            result = JsonParser.parseString(json);
        } catch (RuntimeException malformed) {
            throw new IOException(tr("Steam 作者搜索暂不可用", "Steam creator search is temporarily unavailable"), malformed);
        }
        if (!result.isJsonObject()) {
            throw new IOException(tr("Steam 作者搜索暂不可用", "Steam creator search is temporarily unavailable"));
        }
        var object = result.getAsJsonObject();
        if (!object.has("html") || !object.get("html").isJsonPrimitive()) {
            throw new IOException(tr("Steam 作者搜索暂不可用", "Steam creator search is temporarily unavailable"));
        }
        var rows = new ArrayList<CreatorSearchRow>();
        for (var name : Jsoup.parseBodyFragment(object.get("html").getAsString()).select("a.searchPersonaName[href]")) {
            var profile = HttpUrl.parse(name.attr("href"));
            if (profile == null || !profile.host().equals("steamcommunity.com") || name.text().isBlank()) {
                continue;
            }
            var segments = profile.pathSegments();
            if (segments.size() < 2) {
                continue;
            }
            boolean vanity = segments.get(0).equals("id") && segments.get(1).matches("[A-Za-z0-9_-]{1,100}");
            String id = segments.get(0).equals("profiles") ? segments.get(1) : "";
            Element row = name.closest(".search_row");
            Element mini = name.hasAttr("data-miniprofile") ? name : row == null ? null
                    : row.selectFirst("[data-miniprofile]");
            if (vanity && mini != null) {
                id = idFromAccount(mini.attr("data-miniprofile"));
            }
            if (!isPublicSteamId(id) && !vanity) {
                continue;
            }
            Element photo = row == null ? null : row.selectFirst(".playerAvatar img[src], img.avatarMedium[src]");
            rows.add(new CreatorSearchRow(new Creator(id, name.text(), photo == null ? "" : photo.attr("src")),
                    vanity ? segments.get(1) : ""));
        }
        return rows;
    }

    public Creator creator(String steamId) throws Exception {
        parseId(steamId);
        var url = new HttpUrl.Builder().scheme("https").host("steamcommunity.com").addPathSegment("profiles")
                .addPathSegment(steamId).addPathSegment("").addQueryParameter("xml", "1").build();
        return parseCreator(steamId, communityResponse(new Request.Builder().url(url).build()));
    }

    static Creator parseCreator(String steamId, String xml) throws IOException {
        var profile = Jsoup.parse(xml, "", Parser.xmlParser()).selectFirst("profile");
        if (profile == null) {
            throw new IOException(tr("作者资料不可用", "Creator profile unavailable"));
        }
        String profileId = profile.select("steamID64").text();
        if (!isPublicSteamId(profileId) || steamId != null && !steamId.equals(profileId)) {
            throw new IOException(tr("作者资料不可用", "Creator profile unavailable"));
        }
        String name = profile.select("steamID").text().strip();
        if (name.isEmpty()) {
            throw new IOException(tr("作者昵称不可用", "Creator name unavailable"));
        }
        return new Creator(profileId, name, profile.select("avatarMedium").text());
    }

    public Page subscriptions(int page, String[] types, String[] ratings, String[] categories) throws Exception {
        WorkshopTagFilter typeFilter = WorkshopTagFilter.types(types);
        WorkshopTagFilter ratingFilter = WorkshopTagFilter.ratings(ratings);
        Connection current = ensure(true);
        var steamUser = current.client.getHandler(SteamUser.class);
        var steamIdObj = steamUser == null ? null : steamUser.getSteamID();
        if (steamIdObj == null) {
            throw new IOException(tr("Steam 会话已断开，请重试", "Steam session disconnected, please retry"));
        }
        long userSteamId = steamIdObj.convertToUInt64();
        // Steam applies the tags before paginating, so the total and page contents agree.
        var request = CPublishedFile_GetUserFiles_Request.newBuilder().setSteamid(userSteamId).setAppid(APP_ID)
                .setType("mysubscriptions").setPage(Math.max(1, page)).setNumperpage(WORKSHOP_PAGE_SIZE)
                .addAllRequiredtags(WorkshopTagFilter.categories(categories));
        for (WorkshopTagFilter filter : List.of(typeFilter, ratingFilter)) {
            request.addAllExcludedtags(filter.excludedTags());
            List<String> tags = filter.requiredTags();
            if (tags.size() == 1) {
                request.addRequiredtags(tags.get(0));
            } else if (tags.size() > 1) {
                request.addTaggroups(CPublishedFile_GetUserFiles_Request.TagGroup.newBuilder().addAllTags(tags));
            }
        }
        var response = awaitRpc(current.files.getUserFiles(request.build()).toFuture(), current, 40);
        if (response.getResult() != EResult.OK) {
            throw new IOException(tr("读取已订阅作品失败：", "Failed to load subscriptions: ") + response.getResult());
        }
        var body = response.getBody().build();
        List<WorkshopItem> items = new ArrayList<>();
        var ids = new LinkedHashSet<Long>();
        for (var record : body.getPublishedfiledetailsList()) {
            if (record.getConsumerAppid() == APP_ID && record.getPublishedfileid() != 0) {
                ids.add(record.getPublishedfileid());
            }
        }
        if (ids.isEmpty()) {
            return new Page(items, body.getTotal(), body.getPublishedfiledetailsCount(), Integer.MAX_VALUE);
        }
        var details = awaitRpc(
                current.files.getDetails(detailRequest().addAllPublishedfileids(ids).build()).toFuture(),
                current,
                40);
        if (details.getResult() != EResult.OK) {
            throw new IOException(tr("读取订阅详情失败：", "Failed to load subscription details: ") + details.getResult());
        }
        var byId = new HashMap<Long, WorkshopItem>();
        for (var detail : details.getBody().getPublishedfiledetailsList()) {
            if (detail.getResult() == EResult.OK.code() && detail.getConsumerAppid() == APP_ID) {
                byId.put(detail.getPublishedfileid(), new WorkshopItem(detail));
            }
        }
        for (long id : ids) {
            WorkshopItem item = byId.get(id);
            if (item != null) {
                items.add(item);
            }
        }
        return new Page(items, body.getTotal(), body.getPublishedfiledetailsCount(), Integer.MAX_VALUE);
    }

    public static final class WorkshopComment {
        public final String authorName;
        public final String text;
        public final long timestamp;
        public final int upvotes;
        public final boolean hidden;

        WorkshopComment(String authorName, String text, long timestamp, int upvotes, boolean hidden) {
            this.authorName = authorName;
            this.text = text;
            this.timestamp = timestamp;
            this.upvotes = upvotes;
            this.hidden = hidden;
        }
    }

    public static final class CommentPage {
        public final List<WorkshopComment> comments;
        public final int start;
        public final int total;
        private final int receivedCount;

        CommentPage(List<WorkshopComment> comments, int start, int total, int receivedCount) {
            this.comments = Collections.unmodifiableList(comments);
            this.start = start;
            this.total = total;
            this.receivedCount = receivedCount;
        }

        public int nextStart() {
            return (int) Math.min(Integer.MAX_VALUE, (long) start + receivedCount);
        }

        public int previousStart(int pageSize) {
            return Math.max(0, start - pageSize);
        }
    }

    public CommentPage comments(String workshopId, String creatorId, int start, int count) throws Exception {
        long fileId = parseId(workshopId);
        long creator = parseId(creatorId);
        int offset = Math.max(0, start);
        int limit = Math.max(1, Math.min(50, count));
        HttpUrl url = new HttpUrl.Builder().scheme("https").host("steamcommunity.com")
                .addPathSegments("comment/PublishedFile_Public/render").addPathSegment(Long.toUnsignedString(creator))
                .addPathSegment(Long.toUnsignedString(fileId)).addPathSegment("")
                .addQueryParameter("start", Integer.toString(offset))
                .addQueryParameter("count", Integer.toString(limit))
                .addQueryParameter("oldestfirst", "0").build();
        return parseComments(communityRequest(url, null, null), offset, limit);
    }

    static CommentPage parseComments(String json, int offset, int limit) throws IOException {
        final JsonElement parsed;
        try {
            parsed = JsonParser.parseString(json);
        } catch (RuntimeException malformed) {
            throw new IOException(tr("Steam 评论读取失败", "Failed to load Steam comments"), malformed);
        }
        if (!parsed.isJsonObject()) {
            throw new IOException(tr("Steam 评论读取失败", "Failed to load Steam comments"));
        }
        var response = parsed.getAsJsonObject();
        var successEl = response.get("success");
        boolean ok = successEl != null && successEl.isJsonPrimitive()
                && ("true".equalsIgnoreCase(successEl.getAsString()) || "1".equals(successEl.getAsString()));
        if (!ok) {
            var errorEl = response.get("error");
            String error = errorEl != null
                    && errorEl.isJsonPrimitive() ? errorEl.getAsString()
                    : tr("Steam 评论读取失败", "Failed to load Steam comments");
            throw new IOException(error);
        }
        var totalEl = response.get("total_count");
        int total = 0;
        if (totalEl != null && totalEl.isJsonPrimitive()) {
            try {
                total = Math.max(0, totalEl.getAsInt());
            } catch (RuntimeException ignored) {
                // Ignored: optional read or probe failed; fallback applies.
            }
        }
        var htmlEl = response.get("comments_html");
        String html = htmlEl != null && htmlEl.isJsonPrimitive() ? htmlEl.getAsString() : "";
        var document = Jsoup.parseBodyFragment(html);
        List<WorkshopComment> comments = new ArrayList<>();
        var rows = document.select(".commentthread_comment");
        for (Element comment : rows) {
            if (comments.size() == limit) {
                break;
            }
            String commentId = comment.id().replaceFirst("^comment_", "");
            if (!commentId.matches("[0-9]{1,24}")) {
                continue;
            }
            Element author = comment.selectFirst(".commentthread_author_link");
            String authorName = author == null ? tr("Steam 用户", "Steam User") : author.text().trim();
            Element content = comment.selectFirst(".commentthread_comment_text");
            String text = content == null ? "" : content.wholeText().trim();
            Element timestamp = comment.selectFirst(".commentthread_comment_timestamp[data-timestamp]");
            long created = 0;
            if (timestamp != null) {
                try {
                    created = Long.parseLong(timestamp.attr("data-timestamp"));
                } catch (NumberFormatException ignored) {
                    // Ignored: invalid numeric input falls back to default.
                }
            }
            Element votes = comment.selectFirst(".commentthread_upvote_count");
            int upvotes = 0;
            if (votes != null) {
                try {
                    upvotes = Integer.parseInt(votes.text().replaceAll("[^0-9-]", ""));
                } catch (NumberFormatException ignored) {
                    // Ignored: invalid numeric input falls back to default.
                }
            }
            boolean hidden = comment.hasClass("commentthread_comment_hidden") || content != null
                    && content.text().contains("This comment has been hidden");
            comments.add(new WorkshopComment(authorName, text, created, upvotes, hidden));
        }
        return new CommentPage(comments, offset, total, Math.min(rows.size(), limit));
    }

    public void postComment(String workshopId, String creatorId, String text) throws Exception {
        long fileId = parseId(workshopId);
        long creator = parseId(creatorId);
        String value = text == null ? "" : text.trim();
        if (value.isEmpty() || value.length() > 8000) {
            throw new IllegalArgumentException(tr("评论长度需为 1–8000 个字符", "Comment must be 1–8000 characters"));
        }
        HttpUrl url = new HttpUrl.Builder().scheme("https").host("steamcommunity.com")
                .addPathSegments("comment/PublishedFile_Public/post").addPathSegment(Long.toUnsignedString(creator))
                .addPathSegment(Long.toUnsignedString(fileId)).addPathSegment("").build();
        String sessionId = UUID.randomUUID().toString().replace("-", "");
        var body = new FormBody.Builder().add("comment", value).add("count", "12").add("start", "0")
                .add("sessionid", sessionId).build();
        final JsonObject response;
        try {
            var parsed = JsonParser.parseString(communityRequest(url, body, sessionId));
            if (!parsed.isJsonObject()) {
                throw new IOException(tr("评论发布失败，Steam 返回格式异常", "Failed to post comment, invalid response from Steam"));
            }
            response = parsed.getAsJsonObject();
        } catch (RuntimeException malformed) {
            throw new IOException(
                    tr("评论发布失败，Steam 返回格式异常", "Failed to post comment, invalid response from Steam"), malformed);
        }
        var successEl = response.get("success");
        String success = successEl != null && successEl.isJsonPrimitive() ? successEl.getAsString() : "";
        if (!("true".equals(success) || "1".equals(success))) {
            throw new IOException(
                    tr("评论发布失败，请检查 Steam 是否允许评论", "Failed to post comment, check if Steam allows comments"));
        }
    }

    private String communityRequest(HttpUrl url, RequestBody body, String sessionId) throws Exception {
        Request.Builder request = new Request.Builder().url(url).header("User-Agent", "MirageMobile/1.0")
                .header(
                "Referer", "https://steamcommunity.com/sharedfiles/filedetails/?id=" + url.pathSegments().get(4));
        if (body != null) {
            CommunitySession session = communityAccessToken();
            request.header("Origin", "https://steamcommunity.com").header("X-Requested-With", "XMLHttpRequest")
                    .header(
                    "Cookie",
                    "steamLoginSecure=" + session.steamId + "%7C%7C" + session.token + "; sessionid=" + sessionId)
                    .post(body);
        }
        return communityResponse(request.build());
    }

    private String communityResponse(Request request) throws IOException {
        var call = (request.header("Cookie") == null ? communityHttp : accountHttp).newCall(request);
        try (var response = call.execute()) {
            if (response.body() == null) {
                throw new IOException(tr("Steam 社区返回空响应", "Steam Community returned an empty response"));
            }
            if (!response.isSuccessful()) {
                throw new IOException(
                        tr("Steam 社区请求失败：HTTP ", "Steam Community request failed: HTTP ") + response.code());
            }
            var source = response.body().source();
            if (source.request(2 * 1024 * 1024L + 1)) {
                throw new IOException(tr("Steam 社区响应过大", "Steam Community response too large"));
            }
            return source.readUtf8();
        }
    }

    private CommunitySession communityAccessToken() throws Exception {
        synchronized (communityGate) {
            Connection current = ensure(true);
            var steamUser = current.client.getHandler(SteamUser.class);
            var user = steamUser == null ? null : steamUser.getSteamID();
            if (user == null) {
                throw new IOException(tr("Steam 会话已断开，请重试", "Steam session disconnected, please retry"));
            }
            String userId = Long.toUnsignedString(user.convertToUInt64());
            CommunitySession existing = communitySession;
            if (existing != null && existing.connection == current
                    && existing.expires - System.nanoTime() > 0) {
                return existing;
            }
            Credentials credentials = store.load();
            if (credentials == null || credentials.refreshToken == null || credentials.refreshToken.isEmpty()) {
                throw new IOException(tr("请先登录 Steam", "Please sign in to Steam first"));
            }
            var issued = awaitRpc(current.client.getAuthentication().generateAccessTokenForApp(
                    user, credentials.refreshToken), current, 30);
            if (issued == null || issued.getAccessToken() == null
                    || !issued.getAccessToken().matches("[A-Za-z0-9_.-]{1,4096}")) {
                throw new IOException(tr("Steam 社区登录状态已失效", "Steam Community sign-in expired"));
            }
            synchronized (sessionGate) {
                if (guestOnly || connection != current || !current.online()) {
                    throw new IOException(tr("Steam 社区登录状态已失效", "Steam Community sign-in expired"));
                }
                communitySession = new CommunitySession(
                        current, userId, issued.getAccessToken(), System.nanoTime() + TimeUnit.MINUTES.toNanos(10));
                return communitySession;
            }
        }
    }

    private static String idFromAccount(String account) {
        try {
            return Long.toString(
                    Integer.toUnsignedLong(Integer.parseUnsignedInt(account)) + STEAM_ID64_INDIVIDUAL_BASE);
        } catch (NumberFormatException ignored) {
            return "";
        }
    }

    public Map<String, Boolean> subscriptionStates(List<String> ids) throws Exception {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyMap();
        }
        Connection current = ensure(true);
        var request = CPublishedFile_AreFilesInSubscriptionList_Request.newBuilder().setAppid(APP_ID)
                .setListtype(WORKSHOP_SUBSCRIPTION_LIST);
        for (String id : ids) {
            request.addPublishedfileids(parseId(id));
        }
        var response = awaitRpc(current.files.areFilesInSubscriptionList(request.build()).toFuture(), current, 40);
        if (response.getResult() != EResult.OK) {
            throw new IOException(tr("读取订阅状态失败：", "Failed to load subscription state: ") + response.getResult());
        }
        Map<String, Boolean> result = new HashMap<>();
        for (var entry : response.getBody().getFilesList()) {
            result.put(Long.toUnsignedString(entry.getPublishedfileid()), entry.getInlist());
        }
        return result;
    }

    public void setSubscribed(String id, boolean subscribed) throws Exception {
        Connection current = ensure(true);
        long fileId = parseId(id);
        if (subscribed) {
            var request = CPublishedFile_Subscribe_Request.newBuilder().setPublishedfileid(fileId)
                    .setListType(WORKSHOP_SUBSCRIPTION_LIST).setAppid(APP_ID).setNotifyClient(true)
                    .setIncludeDependencies(true).build();
            var response = awaitRpc(current.files.subscribe(request).toFuture(), current, 40);
            if (response.getResult() != EResult.OK) {
                throw new IOException(tr("订阅作品失败：", "Failed to subscribe: ") + response.getResult());
            }
        } else {
            var request = CPublishedFile_Unsubscribe_Request.newBuilder().setPublishedfileid(fileId)
                    .setListType(WORKSHOP_SUBSCRIPTION_LIST).setAppid(APP_ID).setNotifyClient(true).build();
            var response = awaitRpc(current.files.unsubscribe(request).toFuture(), current, 40);
            if (response.getResult() != EResult.OK) {
                throw new IOException(tr("取消订阅失败：", "Failed to unsubscribe: ") + response.getResult());
            }
        }
    }

    public WorkshopItem details(String id) throws Exception {
        Connection current = ensure(false);
        PublishedFileDetails cached = current.recentDetail(id);
        return new WorkshopItem(cached == null ? detailRecord(current, id) : cached);
    }
    public void restoreLogin() throws Exception {
        ensure(true);
    }

    PublishedFileDetails detailRecord(Connection current, String id) throws Exception {
        long value = parseId(id);
        var request = detailRequest().addPublishedfileids(value).setIncludemetadata(true).setIncludechildren(true)
                .build();
        var response = awaitRpc(current.files.getDetails(request).toFuture(), current, 40);
        if (response.getResult() != EResult.OK) {
            throw new IOException(tr("作品详情读取失败：", "Failed to load item details: ") + response.getResult());
        }
        var details = response.getBody().getPublishedfiledetailsList();
        for (var item : details) {
            if (item.getPublishedfileid() == value
                    && item.getResult() == EResult.OK.code()
                    && item.getConsumerAppid() == APP_ID) {
                current.rememberDetail(id, item);
                return item;
            }
        }
        throw new IOException(tr("作品不可用，或不属于 Wallpaper Engine", "Item is unavailable or not for Wallpaper Engine"));
    }

    private CPublishedFile_GetDetails_Request.Builder detailRequest() {
        return CPublishedFile_GetDetails_Request.newBuilder()
                .setAppid(APP_ID)
                .setIncludetags(true)
                .setIncludeadditionalpreviews(true)
                .setStripDescriptionBbcode(true);
    }

    Connection downloadConnection(Runnable activity, Consumer<Call> directory, BooleanSupplier cancelled)
            throws Exception {
        return ensure(true, new ConnectionObserver(activity, directory, cancelled));
    }

    public static long parseId(String id) {
        if (id == null || !id.matches("[0-9]{1,20}")) {
            throw new IllegalArgumentException(tr("创意工坊 ID 应为数字", "Workshop ID must be numeric"));
        }
        long value = Long.parseUnsignedLong(id);
        if (value == 0) {
            throw new IllegalArgumentException(tr("创意工坊 ID 无效", "Invalid Workshop ID"));
        }
        return value;
    }

    static HttpUrl normalizeManifestUrl(HttpUrl url) {
        var parts = url.pathSegments();
        // JavaSteam 1.8 formats uint64 manifest IDs and request codes as signed Longs; Steam expects unsigned decimal.
        if (parts.size() >= 5 && parts.get(0).equals("depot") && parts.get(2).equals("manifest")) {
            var builder = url.newBuilder();
            boolean changed = false;
            if (parts.get(3).matches("-[0-9]{1,19}")) {
                try {
                    builder.setPathSegment(3, Long.toUnsignedString(Long.parseLong(parts.get(3))));
                    changed = true;
                } catch (NumberFormatException ignored) {
                    // Ignored: invalid numeric input falls back to default.
                }
            }
            if (parts.size() >= 6 && parts.get(5).matches("-[0-9]{1,19}")) {
                try {
                    builder.setPathSegment(5, Long.toUnsignedString(Long.parseLong(parts.get(5))));
                    changed = true;
                } catch (NumberFormatException ignored) {
                    // Ignored: invalid numeric input falls back to default.
                }
            }
            if (changed) {
                return builder.build();
            }
        }
        return url;
    }

    @Override
    public void close() {
        cancelLogin();
        Connection current;
        Call call;
        synchronized (sessionGate) {
            call = directoryCall;
            directoryCall = null;
            current = connection;
            connection = null;
            communitySession = null;
        }
        if (call != null) {
            call.cancel();
        }
        if (current != null) {
            current.close();
        }
        accountHttp.dispatcher().cancelAll();
        accountHttp.dispatcher().executorService().shutdownNow();
        http.dispatcher().cancelAll();
        http.dispatcher().executorService().shutdownNow();
        http.connectionPool().evictAll();
    }
}
