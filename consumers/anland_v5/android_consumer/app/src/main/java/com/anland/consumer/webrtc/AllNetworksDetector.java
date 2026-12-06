package com.anland.consumer.webrtc;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;

import org.webrtc.NetworkChangeDetector;
import org.webrtc.NetworkChangeDetectorFactory;
import org.webrtc.NetworkMonitor;
import org.webrtc.NetworkMonitorAutoDetect;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Adds an IPv4-only view of every interface to libwebrtc's network list.
 *
 * <p>Measured on the hotspot setup (PKX110, Android 17): stock
 * {@link NetworkMonitorAutoDetect} does report the hotspot interface --
 * {@code list wlan2 type=CONNECTION_WIFI ips=2} -- so the old story about
 * LOCAL_NETWORK being filtered out of the list was wrong. What actually happens
 * is later: libwebrtc gives each Network a single best IP and prefers IPv6, so
 * wlan2 with both {@code 10.95.177.9} and a public IPv6 allocated every UDP port
 * on the IPv6 address. The gathered candidates then held no {@code 10.95.177.9}
 * at all and a viewer on the IPv4 hotspot subnet could never pair.</p>
 *
 * <p>So this detector does not try to add a missing network. It adds a twin:
 * same interface name, IPv4 addresses only, synthetic id. webrtc allocates a
 * second set of ports on the IPv4 address, and the IPv4 candidate appears
 * alongside the IPv6 one instead of replacing it.</p>
 */
final class AllNetworksDetector implements NetworkChangeDetector {

    private static final String TAG = "AnlandRtcNet";

    private final NetworkChangeDetector delegate;
    private final Context context;

    private AllNetworksDetector(NetworkChangeDetector delegate, Context context) {
        this.delegate = delegate;
        this.context = context;
    }

    static void install(Context appContext) {
        try {
            NetworkMonitor.getInstance().setNetworkChangeDetectorFactory(
                    new Factory(appContext.getApplicationContext()));
            Log.i(TAG, "installed");
        } catch (Throwable e) {
            Log.e(TAG, "install failed: " + e);
        }
    }

    private static final class Factory implements NetworkChangeDetectorFactory {
        private final Context context;

        Factory(Context context) {
            this.context = context;
        }

        @Override
        public NetworkChangeDetector create(Observer observer, Context ignored) {
            NetworkChangeDetector stock = new NetworkMonitorAutoDetect(
                    new ObserverWrapper(observer, context), context);
            return new AllNetworksDetector(stock, context);
        }
    }

    /** Forward stock callbacks, and inject local-only networks alongside them. */
    private static final class ObserverWrapper extends Observer {
        private final Observer downstream;
        private final Context context;

        ObserverWrapper(Observer downstream, Context context) {
            this.downstream = downstream;
            this.context = context;
        }

        @Override
        public void onConnectionTypeChanged(ConnectionType type) {
            downstream.onConnectionTypeChanged(type);
        }

        private final Set<Long> announced = new HashSet<>();

        @Override
        public void onNetworkConnect(NetworkInformation info) {
            NetworkInformation fixed = fixType(info);
            downstream.onNetworkConnect(fixed);
            announced.add(fixed.handle);
            Log.i(TAG, "connect " + fixed.name + " type=" + fixed.type
                    + " ips=" + fixed.ipAddresses.length);
            // Android never sends onNetworkConnect for LOCAL_NETWORK interfaces
            // (hotspot / tether), but libwebrtc only opens UDP sockets in
            // response to that callback. Announce them ourselves.
            for (NetworkInformation local : localNetworks(context)) {
                if (!announced.contains(local.handle)) {
                    downstream.onNetworkConnect(local);
                    announced.add(local.handle);
                    Log.i(TAG, "connect (local-only) " + local.name + " "
                            + local.ipAddresses.length + " ips");
                }
            }
        }

        @Override
        public void onNetworkDisconnect(long handle) {
            downstream.onNetworkDisconnect(handle);
        }

        @Override
        public void onNetworkPreference(List<ConnectionType> types, int preference) {
            downstream.onNetworkPreference(types, preference);
        }

        @Override
        public String getFieldTrialsString() {
            return downstream.getFieldTrialsString();
        }
    }

    @Override
    public ConnectionType getCurrentConnectionType() {
        return delegate.getCurrentConnectionType();
    }

    @Override
    public boolean supportNetworkCallback() {
        return delegate.supportNetworkCallback();
    }

    @Override
    public void destroy() {
        delegate.destroy();
    }

    /**
     * Stock list plus every local-only interface it dropped.
     *
     * <p>This is the path libwebrtc reads on PeerConnection creation, so a
     * hotspot missing here means no port allocation on it for the whole
     * session -- the callback injection alone is not enough.</p>
     */
    @Override
    public List<NetworkInformation> getActiveNetworkList() {
        List<NetworkInformation> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        try {
            List<NetworkInformation> stock = delegate.getActiveNetworkList();
            if (stock != null) {
                for (NetworkInformation ni : stock) {
                    NetworkInformation fixed = fixType(ni);
                    out.add(fixed);
                    seen.add(fixed.handle);
                    Log.i(TAG, "list " + fixed.name + " type=" + fixed.type
                            + " ips=" + fixed.ipAddresses.length);
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "stock list failed: " + e);
        }
        // Stock's entry for an interface carries every address, and webrtc picks
        // one best IP from it -- IPv6 when there is one. Swap those entries for
        // the IPv4-only view so the interface's best IP is the IPv4 address the
        // viewer can actually reach, then append whatever stock never listed.
        List<NetworkInformation> locals = localNetworks(context);
        List<NetworkInformation> merged = new ArrayList<>();
        for (NetworkInformation ni : out) {
            NetworkInformation twin = null;
            for (NetworkInformation local : locals) {
                if (local.handle == ni.handle) {
                    twin = local;
                    break;
                }
            }
            if (twin != null) {
                merged.add(twin);
                Log.i(TAG, "list " + ni.name + " -> ipv4 only");
            } else {
                merged.add(ni);
            }
        }
        for (NetworkInformation local : locals) {
            if (seen.contains(local.handle))
                continue;
            merged.add(local);
            seen.add(local.handle);
            Log.i(TAG, "list (extra) " + local.name + " "
                    + local.ipAddresses.length + " ips");
        }
        Log.i(TAG, "active network list: " + merged.size() + " entries");
        return merged;
    }

    /** Android reports hotspot/tether networks as CONNECTION_UNKNOWN because
     * their NetworkCapabilities have no transport subtype. libwebrtc refuses to
     * open UDP sockets on UNKNOWN networks (only loopback + TCP active), so
     * relabel them as WIFI with the same handle. */
    private static NetworkInformation fixType(NetworkInformation ni) {
        if (ni == null || ni.type != ConnectionType.CONNECTION_UNKNOWN)
            return ni;
        return new NetworkInformation(ni.name,
                ConnectionType.CONNECTION_WIFI,
                ConnectionType.CONNECTION_NONE,
                ni.handle,
                ni.ipAddresses);
    }

    private static List<NetworkInformation> localNetworks(Context context) {
        List<NetworkInformation> out = new ArrayList<>();
        ConnectivityManager cm = (ConnectivityManager)
                context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null)
            return out;
        try {
            Network[] networks = cm.getAllNetworks();
            if (networks == null)
                return out;
            for (Network network : networks) {
                LinkProperties lp = cm.getLinkProperties(network);
                if (lp == null)
                    continue;
                List<IPAddress> addresses = new ArrayList<>();
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress ia = la.getAddress();
                    if (ia instanceof Inet4Address && !ia.isLoopbackAddress())
                        addresses.add(new IPAddress(ia.getAddress()));
                }
                if (addresses.isEmpty())
                    continue;
                String name = lp.getInterfaceName() != null
                        ? lp.getInterfaceName() : ("net" + network.getNetworkHandle());
                // The real handle: this entry replaces stock's for the same
                // interface, so it has to be the id webrtc already knows.
                long handle = network.getNetworkHandle();
                out.add(new NetworkInformation(name,
                        ConnectionType.CONNECTION_WIFI,
                        ConnectionType.CONNECTION_NONE,
                        handle,
                        addresses.toArray(new IPAddress[0])));
                Log.i(TAG, "added " + name + " (" + addresses.size() + " ipv4)");
            }
        } catch (Throwable e) {
            Log.w(TAG, "enumerate failed: " + e);
        }
        return out;
    }
}
