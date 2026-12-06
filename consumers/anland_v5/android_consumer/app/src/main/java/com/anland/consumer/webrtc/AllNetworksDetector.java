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
import java.util.List;

/**
 * Reports local-only networks (hotspots, tethers, container bridges) to
 * libwebrtc as normal Wi-Fi interfaces.
 *
 * <p>Stock {@link NetworkMonitorAutoDetect} only reports networks carrying the
 * INTERNET capability. When the phone's default network is cellular and the PC
 * reaches it through a hotspot (a LOCAL_NETWORK), libwebrtc gathers no candidate
 * on the hotspot and the viewer can never complete ICE. This detector adds
 * every IPv4 interface so ICE opens sockets on all of them.</p>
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

        @Override
        public void onNetworkConnect(NetworkInformation info) {
            downstream.onNetworkConnect(info);
            for (NetworkInformation extra : localNetworks(context)) {
                if (extra.handle != info.handle)
                    downstream.onNetworkConnect(extra);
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

    @Override
    public List<NetworkInformation> getActiveNetworkList() {
        List<NetworkInformation> out = new ArrayList<>();
        try {
            List<NetworkInformation> stock = delegate.getActiveNetworkList();
            if (stock != null)
                out.addAll(stock);
        } catch (Throwable e) {
            Log.w(TAG, "stock list failed: " + e);
        }
        out.addAll(localNetworks(context));
        return out;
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
                // A synthetic handle keeps libwebrtc from treating this as a
                // duplicate of the stock entry (which it classified as UNKNOWN
                // and gave a loopback-only socket). High bit avoids collisions
                // with Android's real network handles.
                long handle = network.getNetworkHandle() | (1L << 60);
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
