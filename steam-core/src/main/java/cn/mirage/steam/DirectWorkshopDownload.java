package cn.mirage.steam;

import static cn.mirage.steam.SteamLocale.tr;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.cdn.Client;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration;
import in.dragonbra.javasteam.types.DepotManifest;
import okhttp3.Call;
import okhttp3.Dispatcher;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** The original direct-channel protocol, without a Steam login or a managed runtime. */
public final class DirectWorkshopDownload implements AutoCloseable {
    static final int DEPOT_ID = SteamCore.APP_ID;

    private static final OkHttpClient SHARED_HTTP = new OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(SteamSsrfGuard.HOST_GUARD_INTERCEPTOR)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(WorkshopCdn::limitStalledRequests)
            .build();

    public static final class Configuration {
        private final byte[] contentKey = new byte[32];
        private final List<String> manifestProviders;

        public Configuration(String hexKey, List<String> manifestProviders) {
            if (hexKey == null || !hexKey.matches("[0-9a-fA-F]{64}")
                    || manifestProviders == null || manifestProviders.isEmpty()) {
                throw new IllegalArgumentException("Invalid direct download configuration");
            }
            for (String provider : manifestProviders) {
                if (provider == null || !provider.trim().toLowerCase(Locale.ROOT).startsWith("https://")) {
                    throw new IllegalArgumentException("Manifest provider must use HTTPS");
                }
            }
            byte[] decoded = DirectActivation.parseHexBytes(hexKey);
            System.arraycopy(decoded, 0, contentKey, 0, contentKey.length);
            Arrays.fill(decoded, (byte) 0);
            this.manifestProviders = List.copyOf(manifestProviders);
        }

        public synchronized void clear() {
            Arrays.fill(contentKey, (byte) 0);
        }

        synchronized byte[] copyContentKey() {
            return contentKey.clone();
        }
    }

    private final Configuration configuration;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile CdnRequests activeRequests;
    private final OkHttpClient http = SHARED_HTTP.newBuilder()
            .dispatcher(new Dispatcher())
            .eventListenerFactory(CdnRequests.listenerFactory())
            .addInterceptor(chain -> {
                check();
                var url = SteamCore.normalizeManifestUrl(chain.request().url());
                return chain.proceed(chain.request().newBuilder().url(url).build());
            })
            .build();

    public DirectWorkshopDownload(Configuration configuration) {
        SteamCore.ensureBouncyCastle();
        this.configuration = configuration;
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public void cancel() {
        cancelled.set(true);
        CdnRequests requests = activeRequests;
        if (requests != null) {
            requests.close();
        }
        http.dispatcher().cancelAll();
    }

    public File download(String code, String device, String item, File contentRoot,
                         WorkshopDownload.Progress progress) throws Exception {
        check();
        long initialExpiry = DirectActivation.verify(code, device, System.currentTimeMillis() / 1000);
        SteamCore.parseId(item);
        progress.update(
                WorkshopDownload.Phase.CONNECTING,
                tr("正在获取壁纸下载信息…", "Fetching wallpaper download info…"),
                0,
                0);
        Request detailReq = new Request.Builder()
                .url("https://api.steampowered.com/ISteamRemoteStorage/GetPublishedFileDetails/v1/")
                .post(new FormBody.Builder().add("itemcount", "1").add("publishedfileids[0]", item).build())
                .build();
        Request serverReq = new Request.Builder()
                .url("https://api.steampowered.com/IContentServerDirectoryService/GetServersForSteamPipe/v1/?cell_id=0&"
                + "max_servers=30")
                .build();
        // The public directory is independent of the item. Never use its Date to validate activation.
        Call directory = http.newCall(serverReq);
        var listing = http.dispatcher().executorService().submit(
                () -> parseServers(request(directory, 4 * 1024 * 1024).body()));
        long manifestId;
        List<Server> servers;
        try {
            ApiReply detail = request(http.newCall(detailReq), 512 * 1024);
            manifestId = parseDetails(detail.body(), item);
            long effectiveNow = detail.activationTime(initialExpiry, System.currentTimeMillis() / 1000);
            DirectActivation.verify(code, device, effectiveNow);
            progress.activity();
            servers = listing.get();
            check();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new DirectActivation.Failure("DOWNLOAD_CANCELLED");
        } catch (ExecutionException error) {
            check();
            if (error.getCause() instanceof Exception cause) {
                throw cause;
            }
            if (error.getCause() instanceof Error cause) {
                throw cause;
            }
            throw error;
        } finally {
            if (!listing.isDone()) {
                directory.cancel();
                listing.cancel(true);
            }
        }
        if (servers.isEmpty()) {
            throw new DirectActivation.Failure("DIRECT_UPSTREAM_UNAVAILABLE");
        }
        progress.activity();
        byte[] key = configuration.copyContentKey();
        // A CDN client only needs HTTP configuration; it never connects or logs in to Steam.
        try (var client = new Client(
                new SteamClient(SteamConfiguration.create(builder -> builder.withHttpClient(http))));
             var cdn = new CdnRequests(client, progress)) {
            activeRequests = cdn;
            Set<Server> failedConnections = new HashSet<>();
            DepotManifest manifest = fetchManifest(manifestId, servers, key, cdn, progress, failedConnections);
            if (manifest.getDepotID() != DEPOT_ID
                    || manifest.getManifestGID() != manifestId
                    || manifest.getFilenamesEncrypted()) {
                throw new DirectActivation.Failure("VALIDATION_FAILED");
            }
            progress.activity();
            var endpoints = new ArrayList<WorkshopCdn.Endpoint>(servers.size());
            for (Server server : servers) {
                endpoints.add(new WorkshopCdn.Endpoint(server, null));
            }
            WorkshopCdn routes = new WorkshopCdn(endpoints);
            routes.coolDownConnections(failedConnections);
            File stage = new File(contentRoot, ".direct-staging/" + item);
            File destination = new File(contentRoot, item);
            File backup = new File(contentRoot, ".direct-staging/" + item + ".previous");
            int parallelism = WorkshopDownload.defaultParallelism();
            return WorkshopDownload.materialize(
                    stage,
                    destination,
                    backup,
                    contentRoot,
                    true,
                    manifest.getFiles(),
                    parallelism,
                    cancelled::get,
                    progress,
                    routes,
                    (endpoint, chunk, buffer, stopped) -> cdn.chunk(
                            DEPOT_ID, chunk, endpoint.server(), buffer, key, null, stopped));
        } catch (Exception error) {
            check();
            throw error;
        } finally {
            activeRequests = null;
            Arrays.fill(key, (byte) 0);
        }
    }

    private DepotManifest fetchManifest(long id, List<Server> servers, byte[] key, CdnRequests cdn,
                                        WorkshopDownload.Progress progress, Set<Server> failedConnections)
            throws Exception {
        progress.update(
                WorkshopDownload.Phase.READING_MANIFEST,
                tr("正在读取内容清单…", "Reading content manifest…"),
                0,
                0);
        boolean receivedCode = false;
        Exception last = null;
        int serverOffset = 0;
        int providerCount = configuration.manifestProviders.size();
        for (int attempt = 0; attempt < 2; attempt++) {
            for (int p = 0; p < providerCount; p++) {
                String provider = configuration.manifestProviders.get((attempt + p) % providerCount);
                check();
                progress.activity();
                long requestCode;
                try {
                    Request codeReq = new Request.Builder()
                            .url(provider + Long.toUnsignedString(id))
                            .build();
                    requestCode = parseRequestCode(request(http.newCall(codeReq), 64 * 1024).body());
                    receivedCode = true;
                } catch (Exception error) {
                    check();
                    last = error;
                    continue;
                }
                progress.activity();
                int tries = Math.min(4, servers.size());
                for (int i = 0; i < tries; i++) {
                    int index = (serverOffset + i) % servers.size();
                    Server server = servers.get(index);
                    try {
                        DepotManifest manifest = cdn.manifest(
                                DEPOT_ID, id, requestCode, server, key, null, cancelled::get);
                        // Start chunks on the working CDN and move the failed prefix to the end.
                        Collections.rotate(servers, -index);
                        failedConnections.remove(server);
                        return manifest;
                    } catch (Exception error) {
                        check();
                        WorkshopCdn.checkTransportFailure(error);
                        // Manifest-specific rejections do not imply the host cannot serve chunks.
                        Throwable cause = WorkshopCdn.unwrap(error);
                        if (cause instanceof SocketTimeoutException || cause instanceof SocketException
                                || cause instanceof UnknownHostException) {
                            failedConnections.add(server);
                        }
                        last = error;
                    }
                }
                serverOffset = (serverOffset + tries) % servers.size();
            }
            if (attempt == 0) {
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                while (until - System.nanoTime() > 0) {
                    check();
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        check();
                    }
                }
            }
        }
        var error = new DirectActivation.Failure(
                receivedCode ? "MANIFEST_DOWNLOAD_FAILED" : "DIRECT_UPSTREAM_UNAVAILABLE");
        if (last != null) {
            error.initCause(last);
        }
        throw error;
    }

    record ApiReply(String body, long serverEpochSeconds) {
        long activationTime(long initialExpiry, long now) throws DirectActivation.Failure {
            if (initialExpiry > 0 && serverEpochSeconds <= 0) {
                throw new DirectActivation.Failure("DIRECT_UPSTREAM_UNAVAILABLE");
            }
            return Math.max(now, serverEpochSeconds);
        }
    }

    private ApiReply request(Call call, int maximum) throws IOException {
        check();
        call.timeout().timeout(30, TimeUnit.SECONDS);
        // Cover cancellation before OkHttp registers this call with its dispatcher.
        if (cancelled.get()) {
            call.cancel();
        }
        try (var response = call.execute()) {
            var dateInstant = response.headers().getInstant("Date");
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("Direct upstream HTTP " + response.code());
            }
            if (response.body().contentLength() > maximum) {
                throw new IOException("Direct response too large");
            }
            try (var input = response.body().byteStream();
                 var out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    check();
                    if (out.size() > maximum - count) {
                        throw new IOException("Direct response too large");
                    }
                    out.write(buffer, 0, count);
                }
                return new ApiReply(out.toString(StandardCharsets.UTF_8),
                        dateInstant == null ? 0L : dateInstant.getEpochSecond());
            }
        } finally {
            check();
        }
    }

    static long parseDetails(String json, String item) throws IOException {
        try {
            var records = JsonParser.parseString(json)
                    .getAsJsonObject()
                    .getAsJsonObject("response")
                    .getAsJsonArray("publishedfiledetails");
            if (records.size() != 1) {
                throw new DirectActivation.Failure("WORKSHOP_DETAILS_UNAVAILABLE");
            }
            var detail = records.get(0).getAsJsonObject();
            if (detail.get("result").getAsInt() != EResult.OK.code()
                    || !detail.get("publishedfileid").getAsString().equals(item)
                    || (detail.has("banned") && detail.get("banned").isJsonPrimitive() && bool(detail.get("banned")))) {
                throw new DirectActivation.Failure("WORKSHOP_DETAILS_UNAVAILABLE");
            }
            if (detail.get("consumer_app_id").getAsInt() != SteamCore.APP_ID) {
                throw new DirectActivation.Failure("WRONG_APP");
            }
            return SteamCore.parseId(detail.get("hcontent_file").getAsString());
        } catch (DirectActivation.Failure error) {
            throw error;
        } catch (Exception error) {
            DirectActivation.Failure failure = new DirectActivation.Failure("CONTENT_MANIFEST_MISSING");
            failure.initCause(error);
            throw failure;
        }
    }

    static long parseRequestCode(String response) throws IOException {
        try {
            String text = response.trim();
            if (text.startsWith("{")) {
                var object = JsonParser.parseString(text).getAsJsonObject();
                text = object.has("content") ? object.get("content").getAsString() : "";
            }
            return SteamCore.parseId(text.trim());
        } catch (Exception error) {
            DirectActivation.Failure failure = new DirectActivation.Failure("DIRECT_UPSTREAM_UNAVAILABLE");
            failure.initCause(error);
            throw failure;
        }
    }

    static List<Server> parseServers(String json) throws IOException {
        try {
            JsonArray entries = JsonParser.parseString(json)
                    .getAsJsonObject()
                    .getAsJsonObject("response")
                    .getAsJsonArray("servers");
            var result = new ArrayList<Server>();
            var seenHosts = new HashSet<String>();
            for (JsonElement entry : entries) {
                try {
                    if (!entry.isJsonObject()) {
                        continue;
                    }
                    JsonObject row = entry.getAsJsonObject();
                    JsonElement hostEl = row.get("host");
                    JsonElement vhostEl = row.get("vhost");
                    JsonElement typeEl = row.get("type");
                    if (hostEl == null || !hostEl.isJsonPrimitive()
                            || typeEl == null || !typeEl.isJsonPrimitive()) {
                        continue;
                    }
                    String rawHost = hostEl.getAsString();
                    String vhost = vhostEl != null && vhostEl.isJsonPrimitive() ? vhostEl.getAsString() : "";
                    String host = !vhost.isEmpty() ? vhost : rawHost;
                    String type = typeEl.getAsString();
                    if (!host.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}")
                            || SteamSsrfGuard.isDisallowedHost(host)
                            || !("CDN".equals(type) || "SteamCache".equals(type))
                            || (row.has("use_as_proxy")
                                    && row.get("use_as_proxy").isJsonPrimitive()
                                    && bool(row.get("use_as_proxy")))) {
                        continue;
                    }
                    if (!seenHosts.add(host.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    boolean allowed = true;
                    if (row.has("allowed_app_ids")
                            && row.get("allowed_app_ids").isJsonArray()
                            && row.getAsJsonArray("allowed_app_ids").size() > 0) {
                        allowed = false;
                        for (JsonElement app : row.getAsJsonArray("allowed_app_ids")) {
                            if (app.isJsonPrimitive()) {
                                try {
                                    if (app.getAsInt() == SteamCore.APP_ID) {
                                        allowed = true;
                                        break;
                                    }
                                } catch (RuntimeException ignored) {
                                    // Ignored: optional read or probe failed; fallback applies.
                                }
                            }
                        }
                    }
                    if (!allowed) {
                        continue;
                    }
                    float load = 0f;
                    if (row.has("weighted_load") && row.get("weighted_load").isJsonPrimitive()) {
                        try {
                            float parsedLoad = row.get("weighted_load").getAsFloat();
                            if (Float.isFinite(parsedLoad)) {
                                load = parsedLoad;
                            }
                        } catch (RuntimeException ignored) {
                            // Ignored: optional read or probe failed; fallback applies.
                        }
                    }
                    result.add(createCdnServer(host, type, load));
                } catch (RuntimeException ignored) {
                    // Skip malformed server rows instead of aborting the entire server list.
                }
            }
            result.sort(Comparator.comparingDouble(Server::getWeightedLoad));
            return result;
        } catch (Exception error) {
            DirectActivation.Failure failure = new DirectActivation.Failure("DIRECT_UPSTREAM_UNAVAILABLE");
            failure.initCause(error);
            throw failure;
        }
    }

    /**
     * Isolates JavaSteam's Kotlin {@code internal} property setters behind one helper:
     * {@link Server#fromHostAndPort(String, int)} leaves {@code type} and {@code weightedLoad} unset.
     */
    private static Server createCdnServer(String host, String type, float weightedLoad) {
        Server server = Server.fromHostAndPort(host, 443);
        server.setType$javasteam(type);
        server.setWeightedLoad$javasteam(weightedLoad);
        return server;
    }

    private static boolean bool(JsonElement value) {
        String str = value.getAsString();
        return "1".equals(str) || "true".equalsIgnoreCase(str);
    }

    private void check() throws IOException {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
            throw new DirectActivation.Failure("DOWNLOAD_CANCELLED");
        }
    }

    @Override
    public void close() {
        cancel();
        http.dispatcher().executorService().shutdownNow();
    }
}
