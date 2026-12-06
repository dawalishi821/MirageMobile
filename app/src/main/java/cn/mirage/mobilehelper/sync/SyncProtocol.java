package cn.mirage.mobilehelper.sync;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Mirage Sync Protocol v2 ({@code MRGSYNC1}) wire constants, models, and manifest validation.
 * Pure Java with no {@code android.*} dependencies so it can be shared and tested on host JVMs.
 */
public final class SyncProtocol {
    public static final String MAGIC_TEXT = "MRGSYNC1";
    public static final byte[] MAGIC_BYTES = MAGIC_TEXT.getBytes(StandardCharsets.US_ASCII);
    public static final int VERSION = 2;
    public static final String SERVICE_TYPE = "_mirage-sync._tcp.";
    public static final int DEFAULT_PORT = 7895;

    public static final int FRAME_HEADER_BYTES = 8;
    public static final int GCM_TAG_BYTES = 16;
    public static final int MAX_HANDSHAKE_FRAME = 16 * 1024;
    public static final int DEFAULT_CHUNK_SIZE = 256 * 1024;
    public static final int MAX_CHUNK_SIZE = 1024 * 1024;
    public static final int MAX_ENCRYPTED_FRAME = (1024 + 64) * 1024;
    public static final int MAX_OFFER_FRAME = 16 * 1024 * 1024;
    public static final int MAX_OFFER_PLAINTEXT_BYTES = MAX_OFFER_FRAME - GCM_TAG_BYTES;
    public static final int FILE_CHUNK_PREFIX_BYTES = 12;

    public static int maxEncryptedFrameSize(byte rawType) {
        return rawType == TYPE_TRANSFER_OFFER ? MAX_OFFER_FRAME : MAX_ENCRYPTED_FRAME;
    }

    public static final int MAX_FILES = 10_000;
    public static final int MAX_PATH_UTF8_BYTES = 1024;
    public static final long MAX_PROJECT_JSON_BYTES = 1024L * 1024L;
    public static final long MAX_TOTAL_BYTES = 32L * 1024L * 1024L * 1024L;

    public static final byte TYPE_CLIENT_HELLO = 0x01;
    public static final byte TYPE_SERVER_HELLO = 0x02;
    public static final byte TYPE_CLIENT_AUTH = 0x03;
    public static final byte TYPE_SERVER_AUTH = 0x04;
    public static final byte TYPE_CLIENT_PAKE_CONFIRM = 0x05;
    public static final byte TYPE_SERVER_PAKE_CONFIRM = 0x06;
    public static final byte TYPE_PING = 0x10;
    public static final byte TYPE_PONG = 0x11;
    public static final byte TYPE_TRANSFER_OFFER = 0x20;
    public static final byte TYPE_TRANSFER_ACCEPT = 0x21;
    public static final byte TYPE_FILE_HEADER = 0x22;
    public static final byte TYPE_FILE_CHUNK = 0x23;
    public static final byte TYPE_TRANSFER_COMMIT = 0x24;
    public static final byte TYPE_TRANSFER_RESULT = 0x25;
    public static final byte TYPE_TRANSFER_CANCEL = 0x26;
    public static final byte TYPE_ERROR = 0x7F;

    public static final String CAP_RAW_VIDEO = "raw-video";
    public static final String CAP_RAW_SCENE = "raw-scene";
    public static final String CAP_RAW_WEB = "raw-web";
    public static final String CAP_RESUME = "resume";

    public static final String AUTH_MODE_TRUSTED = "trusted";
    public static final String AUTH_MODE_PIN = "pin";
    public static final String AUTH_MODE_QR = "qr";

    public static final String KEX_ECDH_P256 = "ecdh-p256";
    public static final String KEX_SPAKE2_P256 = "spake2-p256";

    public static final String AUTH_STATUS_OK = "ok";
    public static final String AUTH_STATUS_PIN_REQUIRED = "pin_required";
    public static final String AUTH_STATUS_FAILED = "auth_failed";
    public static final String AUTH_STATUS_LOCKED_OUT = "locked_out";
    public static final String AUTH_STATUS_VERSION_MISMATCH = "version_mismatch";

    public static final String POLICY_REPLACE = "replace";
    public static final String POLICY_KEEP_BOTH = "keep_both";
    public static final String POLICY_SKIP_IF_EXISTS = "skip_if_exists";

    public static final String SOURCE_WORKSHOP = "workshop";
    public static final String SOURCE_LOCAL = "local";

    public static final String ERR_PROTOCOL = "ERR_PROTOCOL";
    public static final String ERR_AUTH_FAILED = "ERR_AUTH_FAILED";
    public static final String ERR_PIN_REQUIRED = "ERR_PIN_REQUIRED";
    public static final String ERR_LOCKED_OUT = "ERR_LOCKED_OUT";
    public static final String ERR_VERSION_MISMATCH = "ERR_VERSION_MISMATCH";
    public static final String ERR_USER_DECLINED = "ERR_USER_DECLINED";
    public static final String ERR_INSUFFICIENT_SPACE = "ERR_INSUFFICIENT_SPACE";
    public static final String ERR_UNSUPPORTED_TYPE = "ERR_UNSUPPORTED_TYPE";
    public static final String ERR_INVALID_MANIFEST = "ERR_INVALID_MANIFEST";
    public static final String ERR_BUSY = "ERR_BUSY";
    public static final String ERR_CHECKSUM_MISMATCH = "ERR_CHECKSUM_MISMATCH";
    public static final String ERR_CANCELLED = "ERR_CANCELLED";
    public static final String ERR_IO = "ERR_IO";

    private SyncProtocol() {}

    public record PeerInfo(
            String deviceId,
            String deviceName,
            String platform,
            String appVersion,
            List<String> capabilities,
            String fingerprintHex,
            int maxOfferFrame) {

        public PeerInfo {
            deviceId = deviceId == null ? "" : deviceId;
            deviceName = sanitizeDisplay(deviceName, 64);
            if (deviceName.isEmpty()) {
                deviceName = "Mirage";
            }
            platform = sanitizeDisplay(platform, 32).toLowerCase(Locale.ROOT);
            appVersion = sanitizeDisplay(appVersion, 32);
            capabilities = capabilities == null
                    ? List.of()
                    : Collections.unmodifiableList(new ArrayList<>(capabilities));
            fingerprintHex = fingerprintHex == null ? "" : fingerprintHex.toLowerCase(Locale.ROOT);
            maxOfferFrame = maxOfferFrame >= 4096
                    ? Math.min(maxOfferFrame, MAX_OFFER_FRAME)
                    : MAX_ENCRYPTED_FRAME;
        }

        public PeerInfo(
                String deviceId,
                String deviceName,
                String platform,
                String appVersion,
                List<String> capabilities,
                String fingerprintHex) {
            this(deviceId, deviceName, platform, appVersion, capabilities, fingerprintHex, MAX_ENCRYPTED_FRAME);
        }

        public boolean hasCapability(String cap) {
            return cap != null && capabilities.contains(cap);
        }
    }

    public record FileEntry(int index, String path, long size, String sha256) {
        public JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("index", index)
                    .put("path", path)
                    .put("size", size)
                    .put("sha256", sha256);
        }

        public static FileEntry fromJson(JSONObject json) throws JSONException {
            return new FileEntry(
                    json.getInt("index"),
                    optNonNullString(json, "path", ""),
                    json.getLong("size"),
                    optNonNullString(json, "sha256", "").toLowerCase(Locale.ROOT));
        }
    }

    public record TransferOffer(
            String transferId,
            String wallpaperId,
            String sourceKind,
            String title,
            String type,
            String contentRating,
            String description,
            boolean baked,
            String dependencyId,
            long totalBytes,
            List<FileEntry> files,
            JSONObject userProperties) {

        public JSONObject toJson() throws JSONException {
            JSONArray array = new JSONArray();
            for (FileEntry entry : files) {
                array.put(entry.toJson());
            }
            JSONObject obj = new JSONObject()
                    .put("transferId", transferId)
                    .put("wallpaperId", wallpaperId == null ? "" : wallpaperId)
                    .put("sourceKind", sourceKind == null ? SOURCE_LOCAL : sourceKind)
                    .put("title", title == null ? "" : title)
                    .put("type", type == null ? "" : type)
                    .put("contentRating", contentRating == null ? "Unknown" : contentRating)
                    .put("description", description == null ? "" : description)
                    .put("baked", baked)
                    .put("dependencyId", dependencyId == null ? "" : dependencyId)
                    .put("totalBytes", totalBytes)
                    .put("files", array);
            if (userProperties != null) {
                obj.put("userProperties", userProperties);
            }
            return obj;
        }

        public static TransferOffer fromJson(JSONObject json) throws JSONException {
            JSONArray arr = json.getJSONArray("files");
            List<FileEntry> entries = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                entries.add(FileEntry.fromJson(arr.getJSONObject(i)));
            }
            JSONObject userProps = json.has("userProperties") && !json.isNull("userProperties")
                    ? json.getJSONObject("userProperties")
                    : null;
            return new TransferOffer(
                    optNonNullString(json, "transferId", ""),
                    optNonNullString(json, "wallpaperId", ""),
                    optNonNullString(json, "sourceKind", SOURCE_LOCAL),
                    optNonNullString(json, "title", ""),
                    optNonNullString(json, "type", "").toLowerCase(Locale.ROOT),
                    optNonNullString(json, "contentRating", "Unknown"),
                    optNonNullString(json, "description", ""),
                    json.optBoolean("baked", false),
                    optNonNullString(json, "dependencyId", ""),
                    json.getLong("totalBytes"),
                    Collections.unmodifiableList(entries),
                    userProps);
        }
    }

    public record ResumePlan(int index, long offset, boolean skip) {
        public JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("index", index)
                    .put("offset", offset)
                    .put("skip", skip);
        }

        public static ResumePlan fromJson(JSONObject json) throws JSONException {
            return new ResumePlan(
                    json.getInt("index"),
                    json.optLong("offset", 0L),
                    json.optBoolean("skip", false));
        }
    }

    public record TransferAccept(
            String transferId,
            boolean accepted,
            String reason,
            String conflictPolicy,
            List<ResumePlan> resume) {

        public JSONObject toJson() throws JSONException {
            JSONArray arr = new JSONArray();
            if (resume != null) {
                for (ResumePlan plan : resume) {
                    arr.put(plan.toJson());
                }
            }
            return new JSONObject()
                    .put("transferId", transferId)
                    .put("accepted", accepted)
                    .put("reason", reason == null ? "" : reason)
                    .put("conflictPolicy", conflictPolicy == null ? POLICY_REPLACE : conflictPolicy)
                    .put("resume", arr);
        }

        public static TransferAccept fromJson(JSONObject json) throws JSONException {
            List<ResumePlan> plans = new ArrayList<>();
            JSONArray arr = json.optJSONArray("resume");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    plans.add(ResumePlan.fromJson(arr.getJSONObject(i)));
                }
            }
            return new TransferAccept(
                    optNonNullString(json, "transferId", ""),
                    json.getBoolean("accepted"),
                    optNonNullString(json, "reason", ""),
                    optNonNullString(json, "conflictPolicy", POLICY_REPLACE),
                    Collections.unmodifiableList(plans));
        }
    }

    public record TransferResult(
            String transferId,
            boolean ok,
            String savedId,
            String errorCode,
            String message) {

        public JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("transferId", transferId)
                    .put("ok", ok)
                    .put("savedId", savedId == null ? "" : savedId)
                    .put("errorCode", errorCode == null ? "" : errorCode)
                    .put("message", message == null ? "" : message);
        }

        public static TransferResult fromJson(JSONObject json) throws JSONException {
            return new TransferResult(
                    optNonNullString(json, "transferId", ""),
                    json.getBoolean("ok"),
                    optNonNullString(json, "savedId", ""),
                    optNonNullString(json, "errorCode", ""),
                    optNonNullString(json, "message", ""));
        }
    }

    public record QrPairingPayload(
            int version,
            String host,
            int port,
            String fingerprintHex,
            String token,
            String deviceId,
            String deviceName) {

        public String toUri() {
            StringBuilder sb = new StringBuilder("miragesync://pair?v=").append(version);
            appendParam(sb, "h", host);
            appendParam(sb, "p", String.valueOf(port));
            appendParam(sb, "fp", fingerprintHex == null ? "" : fingerprintHex.toLowerCase(Locale.ROOT));
            appendParam(sb, "t", token);
            if (deviceId != null && !deviceId.isEmpty()) {
                appendParam(sb, "id", deviceId);
            }
            if (deviceName != null && !deviceName.isEmpty()) {
                appendParam(sb, "n", sanitizeDisplay(deviceName, 64));
            }
            return sb.toString();
        }

        public static QrPairingPayload parseUri(String rawUri) {
            if (rawUri == null || rawUri.isEmpty()) {
                throw new IllegalArgumentException("Empty QR pairing URI");
            }
            URI uri = URI.create(rawUri.trim());
            if (!"miragesync".equalsIgnoreCase(uri.getScheme()) || !"pair".equalsIgnoreCase(uri.getHost())) {
                throw new IllegalArgumentException("Invalid QR pairing URI scheme");
            }
            Map<String, String> params = parseQuery(uri.getRawQuery());
            int version;
            int port;
            try {
                version = Integer.parseInt(params.getOrDefault("v", "0"));
                port = Integer.parseInt(params.getOrDefault("p", "0"));
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException("Malformed numeric field in QR pairing URI", error);
            }
            if (version != VERSION) {
                throw new IllegalArgumentException("Unsupported QR pairing version: " + version);
            }
            String host = params.getOrDefault("h", "").trim();
            if (host.isEmpty() || port < 1 || port > 65535) {
                throw new IllegalArgumentException("Invalid host or port in QR pairing URI");
            }
            String fp = params.getOrDefault("fp", "").toLowerCase(Locale.ROOT);
            if (!SyncCrypto.isHexSha256(fp)) {
                throw new IllegalArgumentException("Invalid fingerprint in QR pairing URI");
            }
            String token = params.getOrDefault("t", "");
            if (token.length() < 16 || token.length() > 128) {
                throw new IllegalArgumentException("Invalid token in QR pairing URI");
            }
            String deviceId = params.getOrDefault("id", "");
            if (!deviceId.isEmpty() && !isValidDeviceId(deviceId)) {
                throw new IllegalArgumentException("Invalid device ID in QR pairing URI");
            }
            String deviceName = sanitizeDisplay(params.getOrDefault("n", ""), 64);
            return new QrPairingPayload(version, host, port, fp, token, deviceId, deviceName);
        }

        private static void appendParam(StringBuilder sb, String key, String value) {
            sb.append('&').append(key).append('=').append(urlEncode(value == null ? "" : value));
        }

        private static String urlEncode(String value) {
            try {
                return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
            } catch (Exception fatal) {
                throw new IllegalStateException(fatal);
            }
        }

        private static Map<String, String> parseQuery(String rawQuery) {
            Map<String, String> map = new HashMap<>();
            if (rawQuery == null || rawQuery.isEmpty()) {
                return map;
            }
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = urlDecode(pair.substring(0, eq));
                String val = urlDecode(pair.substring(eq + 1));
                map.put(key, val);
            }
            return map;
        }

        private static String urlDecode(String value) {
            try {
                return URLDecoder.decode(value, "UTF-8");
            } catch (Exception error) {
                throw new IllegalArgumentException("Malformed percent encoding in QR pairing URI", error);
            }
        }
    }

    public static void validateOffer(TransferOffer offer) {
        if (offer == null) {
            throw new IllegalArgumentException("Null transfer offer");
        }
        if (!isValidTransferId(offer.transferId())) {
            throw new IllegalArgumentException("Invalid transferId");
        }
        if (!isSupportedWallpaperType(offer.type())) {
            throw new IllegalArgumentException("Unsupported wallpaper type: " + offer.type());
        }
        if (!SOURCE_WORKSHOP.equals(offer.sourceKind()) && !SOURCE_LOCAL.equals(offer.sourceKind())) {
            throw new IllegalArgumentException("Invalid sourceKind: " + offer.sourceKind());
        }
        if (offer.files() == null || offer.files().isEmpty() || offer.files().size() > MAX_FILES) {
            throw new IllegalArgumentException("Invalid file count");
        }
        Set<String> lowerPaths = new HashSet<>(offer.files().size() * 2);
        long sum = 0L;
        FileEntry projectJson = null;
        for (int i = 0; i < offer.files().size(); i++) {
            FileEntry entry = offer.files().get(i);
            if (entry == null || entry.index() != i) {
                throw new IllegalArgumentException("Non-sequential file index at " + i);
            }
            if (!isSafeRelativePath(entry.path())) {
                throw new IllegalArgumentException("Unsafe relative path: " + entry.path());
            }
            if (entry.size() < 0L || entry.size() > MAX_TOTAL_BYTES) {
                throw new IllegalArgumentException("Invalid file size for " + entry.path());
            }
            if (!SyncCrypto.isHexSha256(entry.sha256())) {
                throw new IllegalArgumentException("Invalid SHA-256 for " + entry.path());
            }
            String lower = entry.path().toLowerCase(Locale.ROOT);
            if (!lowerPaths.add(lower)) {
                throw new IllegalArgumentException("Case-insensitive duplicate path: " + entry.path());
            }
            if ("project.json".equals(lower)) {
                projectJson = entry;
            }
            if (MAX_TOTAL_BYTES - sum < entry.size()) {
                throw new IllegalArgumentException("Wallpaper total size exceeds protocol limit");
            }
            sum += entry.size();
        }
        if (sum != offer.totalBytes()) {
            throw new IllegalArgumentException("totalBytes mismatch");
        }
        for (String lower : lowerPaths) {
            int slash = lower.indexOf('/');
            while (slash >= 0) {
                if (lowerPaths.contains(lower.substring(0, slash))) {
                    throw new IllegalArgumentException("File/directory path collision: " + lower);
                }
                slash = lower.indexOf('/', slash + 1);
            }
        }
        if (projectJson == null || projectJson.size() < 1L || projectJson.size() > MAX_PROJECT_JSON_BYTES) {
            throw new IllegalArgumentException("Missing or invalid project.json in offer");
        }
        try {
            encodeOffer(offer);
        } catch (JSONException error) {
            throw new IllegalArgumentException("Malformed transfer offer JSON", error);
        }
    }

    public static byte[] encodeOffer(TransferOffer offer) throws JSONException {
        if (offer == null) {
            throw new IllegalArgumentException("Null transfer offer");
        }
        byte[] encoded = offer.toJson().toString().getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_OFFER_PLAINTEXT_BYTES) {
            throw new IllegalArgumentException(
                    "Transfer offer exceeds maximum encoded frame size ("
                            + encoded.length + " > " + MAX_OFFER_PLAINTEXT_BYTES + " bytes)");
        }
        return encoded;
    }

    public static boolean isSupportedWallpaperType(String type) {
        return "video".equals(type) || "scene".equals(type) || "web".equals(type);
    }

    public static boolean isValidTransferId(String id) {
        if (id == null || !id.matches("[A-Fa-f0-9]{8}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{12}")) {
            return false;
        }
        try {
            UUID.fromString(id);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    public static String canonicalTransferId(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.toLowerCase(Locale.ROOT);
    }

    public static boolean isValidDeviceId(String id) {
        if (id == null || id.isEmpty() || id.length() > 128) {
            return false;
        }
        for (int i = 0; i < id.length();) {
            int cp = id.codePointAt(i);
            if (cp < 0x20 || cp == 0x7F || Character.isWhitespace(cp)
                    || (cp <= 0xFFFF && Character.isSurrogate((char) cp))) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    public static boolean isSafeRelativePath(String path) {
        if (path == null || path.isEmpty()
                || path.getBytes(StandardCharsets.UTF_8).length > MAX_PATH_UTF8_BYTES
                || path.indexOf('\0') >= 0
                || path.indexOf('\\') >= 0
                || path.startsWith("/")
                || path.endsWith("/")) {
            return false;
        }
        for (int i = 0; i < path.length();) {
            int cp = path.codePointAt(i);
            if (cp < 0x20 || cp == 0x7F || (cp <= 0xFFFF && Character.isSurrogate((char) cp))) {
                return false;
            }
            i += Character.charCount(cp);
        }
        String[] segments = path.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return false;
            }
        }
        return true;
    }

    public static String optNonNullString(JSONObject obj, String key, String fallback) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) {
            return fallback;
        }
        return obj.optString(key, fallback);
    }

    public static List<String> parseCapabilities(JSONArray array) {
        if (array == null) {
            return List.of();
        }
        List<String> list = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, "");
            if (!value.isEmpty() && value.length() <= 64 && !list.contains(value)) {
                list.add(value);
            }
        }
        return Collections.unmodifiableList(list);
    }

    public static String sanitizeDisplay(String raw, int maxCodePoints) {
        if (raw == null || raw.isEmpty() || maxCodePoints <= 0) {
            return "";
        }
        StringBuilder clean = new StringBuilder(Math.min(raw.length(), maxCodePoints));
        int count = 0;
        boolean lastSpace = false;
        for (int i = 0; i < raw.length() && count < maxCodePoints;) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 0x20 || cp == 0x7F
                    || (cp >= 0x80 && cp <= 0x9F)
                    || (cp >= 0x202A && cp <= 0x202E)
                    || (cp >= 0x2066 && cp <= 0x2069)
                    || cp == 0x200E || cp == 0x200F
                    || (cp <= 0xFFFF && Character.isSurrogate((char) cp))) {
                continue;
            }
            if (Character.isWhitespace(cp)) {
                if (clean.length() > 0 && !lastSpace) {
                    clean.append(' ');
                    count++;
                    lastSpace = true;
                }
                continue;
            }
            clean.appendCodePoint(cp);
            count++;
            lastSpace = false;
        }
        return clean.toString().trim();
    }
}
