package cn.mirage.mobilehelper;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import java.io.Closeable;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import cn.mirage.mobilehelper.protocol.PairingProtocol;

final class WifiDiscovery implements Closeable {
    static final class WifiLink {
        final Network network;
        final LinkProperties properties;
        WifiLink(Network network, LinkProperties properties) {
            this.network = network;
            this.properties = properties;
        }
    }

    private final ConnectivityManager connectivity;
    private final Runnable onChanged;
    private final Map<Network, LinkProperties> wifiNetworks = new ConcurrentHashMap<>();
    private final boolean callbackRegistered;
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            try {
                LinkProperties properties = connectivity.getLinkProperties(network);
                if (properties != null) {
                    wifiNetworks.put(network, properties);
                }
            } catch (RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
            notifyChanged();
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
            if (linkProperties != null) {
                wifiNetworks.put(network, linkProperties);
            }
            notifyChanged();
        }

        @Override public void onLost(Network network) {
            wifiNetworks.remove(network);
            notifyChanged();
        }

        @Override public void onUnavailable() {
            wifiNetworks.clear();
            notifyChanged();
        }
    };

    WifiDiscovery(Context context) {
        this(context, null);
    }

    WifiDiscovery(Context context, Runnable onChanged) {
        this.onChanged = onChanged;
        connectivity = context.getSystemService(ConnectivityManager.class);
        boolean registered = false;
        if (connectivity != null) {
            try {
                connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(), networkCallback);
                registered = true;
            } catch (RuntimeException ignored) {
                // Ignored: optional platform or media state transition failed.
            }
        }
        callbackRegistered = registered;
    }

    List<WifiLink> links() {
        List<WifiLink> result = new ArrayList<>();
        for (var entry : wifiNetworks.entrySet()) {
            LinkProperties properties = entry.getValue();
            if (properties != null) {
                result.add(new WifiLink(entry.getKey(), properties));
            }
        }
        if (result.isEmpty() && connectivity != null) {
            Network active = connectivity.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities caps = connectivity.getNetworkCapabilities(active);
                LinkProperties properties = connectivity.getLinkProperties(active);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && properties != null) {
                    result.add(new WifiLink(active, properties));
                }
            }
        }
        return result;
    }

    String addresses(List<WifiLink> wifi) {
        Set<String> addresses = new LinkedHashSet<>();
        for (WifiLink link : wifi) {
            for (LinkAddress address : link.properties.getLinkAddresses()) {
                if (address.getAddress() instanceof Inet4Address) {
                    addresses.add(address.getAddress().getHostAddress());
                }
            }
        }
        return addresses.isEmpty()
                ? AppLocale.tr("未检测到 Wi-Fi IPv4 地址", "No Wi-Fi IPv4 address detected")
                : String.join(" / ", addresses);
    }

    int announce(byte[] payload, List<WifiLink> wifi) throws Exception {
        int sent = 0;
        Exception failure = null;
        // The official wildcard UDP listener also receives loopback datagrams, enabling same-device
        // pairing even when Wi-Fi is disconnected.
        try (DatagramSocket local = new DatagramSocket()) {
            local.send(packet(payload, InetAddress.getByName("127.0.0.1")));
            sent++;
        } catch (Exception error) { failure = error; }
        for (WifiLink link : wifi) {
            try (MulticastSocket socket = new MulticastSocket()) {
                link.network.bindSocket(socket);
                socket.setBroadcast(true);
                socket.setTimeToLive(1);
                socket.setLoopbackMode(false);
                String interfaceName = link.properties.getInterfaceName();
                NetworkInterface networkInterface = interfaceName == null ? null
                        : NetworkInterface.getByName(interfaceName);
                if (networkInterface != null) {
                    socket.setNetworkInterface(networkInterface);
                }
                Set<InetAddress> destinations = new LinkedHashSet<>();
                destinations.add(InetAddress.getByName(PairingProtocol.MULTICAST));
                destinations.add(InetAddress.getByName("255.255.255.255"));
                for (LinkAddress address : link.properties.getLinkAddresses()) {
                    if (address.getAddress() instanceof Inet4Address) {
                        destinations.add(address.getAddress());
                    }
                }
                if (networkInterface != null) {
                    for (InterfaceAddress address : networkInterface.getInterfaceAddresses()) {
                        if (address.getBroadcast() != null) {
                            destinations.add(address.getBroadcast());
                        }
                    }
                }
                for (InetAddress destination : destinations) {
                    try {
                        socket.send(packet(payload, destination));
                        sent++;
                    } catch (Exception error) { failure = error; }
                }
            } catch (Exception error) { failure = error; }
        }
        if (sent == 0 && failure != null) {
            throw failure;
        }
        return sent;
    }

    @Override public void close() {
        if (callbackRegistered && connectivity != null) {
            try { connectivity.unregisterNetworkCallback(networkCallback); }
            catch (RuntimeException ignored) {
                // Ignored: best-effort cleanup.
            }
        }
        wifiNetworks.clear();
    }

    private void notifyChanged() {
        if (onChanged != null) {
            onChanged.run();
        }
    }

    private DatagramPacket packet(byte[] payload, InetAddress address) {
        return new DatagramPacket(payload, payload.length, address, PairingProtocol.DISCOVERY_PORT);
    }
}
