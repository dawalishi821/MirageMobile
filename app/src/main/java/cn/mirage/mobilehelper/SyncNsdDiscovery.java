package cn.mirage.mobilehelper;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import java.io.Closeable;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import cn.mirage.mobilehelper.sync.SyncHandshake;
import cn.mirage.mobilehelper.sync.SyncProtocol;

/**
 * Android {@link NsdManager} advertiser and serialized browser for {@code _mirage-sync._tcp.}.
 * Serializes {@code resolveService} calls to avoid {@code FAILURE_ALREADY_ACTIVE} on Android 10-13.
 */
final class SyncNsdDiscovery implements Closeable {

    record DiscoveredPeer(
            String serviceName,
            String deviceId,
            String name,
            String platform,
            List<String> capabilities,
            String host,
            int port) {

        boolean hasCapability(String capability) {
            return capability != null && capabilities.contains(capability);
        }

        boolean supportsWallpaperType(String type) {
            if (capabilities.isEmpty()) {
                return true;
            }
            if ("video".equals(type)) {
                return hasCapability(SyncProtocol.CAP_RAW_VIDEO);
            }
            if ("scene".equals(type)) {
                return hasCapability(SyncProtocol.CAP_RAW_SCENE);
            }
            if ("web".equals(type)) {
                return hasCapability(SyncProtocol.CAP_RAW_WEB);
            }
            return false;
        }
    }

    interface Listener {
        void onPeersChanged(List<DiscoveredPeer> peers);
        default void onLog(String message) {}
    }

    private final NsdManager nsdManager;
    private final Listener listener;
    private final Object lock = new Object();
    private final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
    private final Map<String, DiscoveredPeer> peersByServiceName = new LinkedHashMap<>();

    private boolean started;
    private boolean resolving;
    private long resolveGeneration;
    private boolean registeredActive;
    private boolean discoveryActive;
    private String selfDeviceId = "";
    private String desiredServiceName = "";
    private String registeredServiceName = "";
    private NsdManager.RegistrationListener registrationListener;
    private NsdManager.DiscoveryListener discoveryListener;

    SyncNsdDiscovery(Context context, Listener listener) {
        this.nsdManager = (NsdManager) context.getApplicationContext().getSystemService(Context.NSD_SERVICE);
        this.listener = listener != null ? listener : peers -> {};
    }

    void start(SyncHandshake.LocalIdentity identity, int port) {
        if (nsdManager == null || identity == null || port <= 0 || port > 65535) {
            return;
        }
        close();

        String suffix = identity.deviceId().length() >= 8
                ? identity.deviceId().substring(0, 8)
                : identity.deviceId();
        String serviceName = SyncProtocol.sanitizeDisplay("Mirage-" + suffix, 48);
        if (serviceName.isEmpty()) {
            serviceName = "Mirage-" + port;
        }

        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(serviceName);
        info.setServiceType(SyncProtocol.SERVICE_TYPE);
        info.setPort(port);
        info.setAttribute("v", String.valueOf(SyncProtocol.VERSION));
        info.setAttribute("id", identity.deviceId());
        info.setAttribute("name", SyncProtocol.sanitizeDisplay(identity.deviceName(), 64));
        info.setAttribute("platform", identity.platform());
        info.setAttribute("caps", String.join(",", identity.capabilities()));

        NsdManager.RegistrationListener regListener = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                synchronized (lock) {
                    if (started) {
                        registeredServiceName = nonNull(serviceInfo.getServiceName());
                    }
                }
                listener.onLog("mDNS registered as " + nonNull(serviceInfo.getServiceName()));
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                synchronized (lock) {
                    registeredActive = false;
                }
                listener.onLog("mDNS registration failed (" + errorCode + ")");
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo serviceInfo) {}

            @Override
            public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
        };

        NsdManager.DiscoveryListener discListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String regType) {
                listener.onLog("mDNS browsing " + regType);
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                handleServiceFound(serviceInfo);
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                handleServiceLost(serviceInfo);
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                synchronized (lock) {
                    discoveryActive = false;
                }
                listener.onLog("mDNS discovery failed (" + errorCode + ")");
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
        };

        synchronized (lock) {
            started = true;
            resolving = false;
            selfDeviceId = identity.deviceId();
            desiredServiceName = serviceName;
            registeredServiceName = serviceName;
            registrationListener = regListener;
            discoveryListener = discListener;
            registeredActive = true;
            discoveryActive = true;
        }

        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener);
        } catch (Exception error) {
            synchronized (lock) {
                registeredActive = false;
            }
            listener.onLog("mDNS register error: " + error.getMessage());
        }
        try {
            nsdManager.discoverServices(SyncProtocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener);
        } catch (Exception error) {
            synchronized (lock) {
                discoveryActive = false;
            }
            listener.onLog("mDNS discover error: " + error.getMessage());
        }
    }

    List<DiscoveredPeer> peers() {
        synchronized (lock) {
            return snapshotPeersLocked();
        }
    }

    boolean isDiscoveryHealthy() {
        synchronized (lock) {
            return started && registeredActive && discoveryActive;
        }
    }

    @Override
    public void close() {
        NsdManager.RegistrationListener reg;
        NsdManager.DiscoveryListener disc;
        boolean hadReg;
        boolean hadDisc;
        boolean hadPeers;
        synchronized (lock) {
            started = false;
            resolving = false;
            resolveGeneration++;
            resolveQueue.clear();
            hadPeers = !peersByServiceName.isEmpty();
            peersByServiceName.clear();
            reg = registrationListener;
            disc = discoveryListener;
            hadReg = registeredActive;
            hadDisc = discoveryActive;
            registrationListener = null;
            discoveryListener = null;
            registeredActive = false;
            discoveryActive = false;
            selfDeviceId = "";
            desiredServiceName = "";
            registeredServiceName = "";
        }
        if (nsdManager != null) {
            if (hadDisc && disc != null) {
                try {
                    nsdManager.stopServiceDiscovery(disc);
                } catch (IllegalArgumentException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
            if (hadReg && reg != null) {
                try {
                    nsdManager.unregisterService(reg);
                } catch (IllegalArgumentException ignored) {
                    // Ignored: best-effort cleanup.
                }
            }
        }
        if (hadPeers) {
            listener.onPeersChanged(List.of());
        }
    }

    private void handleServiceFound(NsdServiceInfo serviceInfo) {
        if (serviceInfo == null) {
            return;
        }
        String serviceType = nonNull(serviceInfo.getServiceType()).toLowerCase(Locale.ROOT);
        if (!serviceType.contains("_mirage-sync._tcp")) {
            return;
        }
        String name = nonNull(serviceInfo.getServiceName());
        synchronized (lock) {
            if (!started || isSelfServiceNameLocked(name)) {
                return;
            }
            resolveQueue.removeIf(item -> name.equals(item.getServiceName()));
            resolveQueue.addLast(serviceInfo);
            pumpResolveLocked();
        }
    }

    private void handleServiceLost(NsdServiceInfo serviceInfo) {
        if (serviceInfo == null) {
            return;
        }
        String name = nonNull(serviceInfo.getServiceName());
        List<DiscoveredPeer> updated = null;
        synchronized (lock) {
            resolveQueue.removeIf(item -> name.equals(item.getServiceName()));
            if (peersByServiceName.remove(name) != null) {
                updated = snapshotPeersLocked();
            }
        }
        if (updated != null) {
            listener.onPeersChanged(updated);
        }
    }

    // NsdManager.resolveService is deprecated on API 34+, but minSdk is 29 and this supports API 29-33.
    @SuppressWarnings("deprecation")
    private void pumpResolveLocked() {
        if (!started || resolving || resolveQueue.isEmpty() || nsdManager == null) {
            return;
        }
        NsdServiceInfo next = resolveQueue.pollFirst();
        if (next == null) {
            return;
        }
        resolving = true;
        final long gen = ++resolveGeneration;
        try {
            nsdManager.resolveService(next, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    synchronized (lock) {
                        if (gen != resolveGeneration) {
                            return;
                        }
                        resolving = false;
                        pumpResolveLocked();
                    }
                }

                @Override
                public void onServiceResolved(NsdServiceInfo serviceInfo) {
                    handleResolved(gen, serviceInfo);
                }
            });
        } catch (Exception error) {
            if (gen == resolveGeneration) {
                resolving = false;
                pumpResolveLocked();
            }
        }
    }

    // NsdServiceInfo.getHost is deprecated on API 34+, kept for minSdk 29 compatibility.
    @SuppressWarnings("deprecation")
    private void handleResolved(long gen, NsdServiceInfo info) {
        List<DiscoveredPeer> updated = null;
        synchronized (lock) {
            if (gen != resolveGeneration) {
                return;
            }
            try {
                if (!started) {
                    return;
                }
                String serviceName = nonNull(info.getServiceName());
                if (isSelfServiceNameLocked(serviceName)) {
                    return;
                }
                InetAddress addr = info.getHost();
                int port = info.getPort();
                if (addr == null || port < 1 || port > 65535) {
                    return;
                }
                String host = addr.getHostAddress();
                if (host == null || host.trim().isEmpty()) {
                    return;
                }

                Map<String, byte[]> attrs = info.getAttributes();
                String protoVer = txtString(attrs, "v");
                if (!protoVer.isEmpty() && !String.valueOf(SyncProtocol.VERSION).equals(protoVer)) {
                    if (peersByServiceName.remove(serviceName) != null) {
                        updated = snapshotPeersLocked();
                    }
                } else {
                    String deviceId = txtString(attrs, "id");
                    if ((selfDeviceId.isEmpty() || !selfDeviceId.equals(deviceId))
                            && (deviceId.isEmpty() || SyncProtocol.isValidDeviceId(deviceId))) {
                        String rawName = firstNonEmpty(txtString(attrs, "name"), txtString(attrs, "n"));
                        String displayName = SyncProtocol.sanitizeDisplay(rawName, 64);
                        if (displayName.isEmpty()) {
                            displayName = SyncProtocol.sanitizeDisplay(serviceName, 64);
                        }
                        if (displayName.isEmpty()) {
                            displayName = host;
                        }
                        String rawPlatform = firstNonEmpty(txtString(attrs, "platform"), txtString(attrs, "p"));
                        String platform = SyncProtocol.sanitizeDisplay(rawPlatform, 32)
                                .toLowerCase(Locale.ROOT);
                        List<String> caps = parseCaps(firstNonEmpty(txtString(attrs, "caps"), txtString(attrs, "c")));

                        DiscoveredPeer peer = new DiscoveredPeer(
                                serviceName, deviceId, displayName, platform, caps, host.trim(), port);
                        peersByServiceName.put(serviceName, peer);
                        updated = snapshotPeersLocked();
                    }
                }
            } finally {
                resolving = false;
                pumpResolveLocked();
            }
        }
        if (updated != null) {
            listener.onPeersChanged(updated);
        }
    }

    private boolean isSelfServiceNameLocked(String name) {
        return (!registeredServiceName.isEmpty() && registeredServiceName.equals(name))
                || (!desiredServiceName.isEmpty() && desiredServiceName.equals(name));
    }

    private List<DiscoveredPeer> snapshotPeersLocked() {
        List<DiscoveredPeer> list = new ArrayList<>(peersByServiceName.values());
        list.sort(Comparator.comparing(
                (DiscoveredPeer p) -> p.name().toLowerCase(Locale.ROOT))
                .thenComparing(DiscoveredPeer::serviceName));
        return Collections.unmodifiableList(list);
    }

    private static String txtString(Map<String, byte[]> attrs, String key) {
        if (attrs == null) {
            return "";
        }
        byte[] raw = attrs.get(key);
        if (raw == null || raw.length == 0) {
            return "";
        }
        return new String(raw, StandardCharsets.UTF_8).trim();
    }

    private static List<String> parseCaps(String csv) {
        if (csv == null || csv.isEmpty()) {
            return List.of();
        }
        String[] parts = csv.split(",");
        List<String> caps = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty() && trimmed.length() <= 64 && !caps.contains(trimmed)) {
                caps.add(trimmed);
            }
        }
        return Collections.unmodifiableList(caps);
    }

    private static String firstNonEmpty(String primary, String fallback) {
        return primary != null && !primary.isEmpty() ? primary : fallback;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
