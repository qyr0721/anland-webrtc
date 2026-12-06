package com.anland.consumer.webrtc;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.List;

/**
 * Pins the process to the network the viewer actually reached us on.
 *
 * <p>A phone with a hotspot, a container bridge and Wi-Fi at once has several
 * IPv4 addresses. libwebrtc's Android NetworkMonitor only reports interfaces on
 * a network with the INTERNET capability -- a "local only" hotspot (the kind a
 * PC tethers to, or a travel router with no uplink) has LOCAL_NETWORK instead,
 * so its address never appears in an ICE candidate. The viewer can load the
 * page over TCP and still never receive a frame: SDP has no pair it can use.</p>
 *
 * <p>Signalling knows the viewer's source address. Matching it against each
 * Network's link addresses gives us the exact interface to bind to; from then on
 * libwebrtc's sockets are created on that network and the rewritten candidate
 * is reachable. The binding is per-process and lasts until the next viewer (or
 * until streaming stops), which is the same lifetime as the single encoder.</p>
 */
final class ViewerNetwork {

    /** The address we bound to, or null when no network matched. */
    static final class Binding {
        final Network network;
        final String address;

        Binding(Network network, String address) {
            this.network = network;
            this.address = address;
        }
    }

    private ViewerNetwork() {
    }

    static Binding bind(Context context, String viewerHost) {
        if (context == null || viewerHost == null)
            return null;
        ConnectivityManager cm = (ConnectivityManager)
                context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null)
            return null;

        byte[] wanted = ipv4(viewerHost);
        if (wanted == null)
            return null;

        Network[] networks = cm.getAllNetworks();
        if (networks == null)
            return null;

        Binding best = null;
        for (Network network : networks) {
            LinkProperties lp = cm.getLinkProperties(network);
            if (lp == null)
                continue;
            for (LinkAddress la : lp.getLinkAddresses()) {
                InetAddress ia = la.getAddress();
                if (!(ia instanceof Inet4Address))
                    continue;
                byte[] local = ia.getAddress();
                // Same /24 as the viewer: this is the interface the packets
                // came in on and the one the browser can reach.
                if (local[0] != wanted[0] || local[1] != wanted[1] || local[2] != wanted[2])
                    continue;
                try {
                    cm.bindProcessToNetwork(network);
                    best = new Binding(network, ia.getHostAddress());
                    android.util.Log.i("AnlandRtc", "bound process to " + ia.getHostAddress()
                            + " for viewer " + viewerHost);
                    return best;
                } catch (Exception e) {
                    android.util.Log.w("AnlandRtc", "bindProcessToNetwork failed: " + e);
                }
            }
        }
        return best;
    }

    static void unbind(Context context) {
        if (context == null)
            return;
        ConnectivityManager cm = (ConnectivityManager)
                context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null)
            return;
        try {
            cm.bindProcessToNetwork(null);
        } catch (Exception ignored) {
        }
    }

    /** Rewrite host candidates that libwebrtc gathered on another interface to
     * the address we actually bound to. srflx/relay lines are left alone. */
    static String rewriteCandidates(String sdp, String address) {
        if (sdp == null || address == null)
            return sdp;
        String[] lines = sdp.split("\n", -1);
        StringBuilder out = new StringBuilder(sdp.length());
        for (String line : lines) {
            if (line.startsWith("a=candidate:") && line.contains(" typ host ")) {
                String[] parts = line.split(" ");
                if (parts.length >= 6) {
                    String[] withAddr = parts.clone();
                    withAddr[4] = address;
                    out.append(String.join(" ", withAddr));
                } else {
                    out.append(line);
                }
            } else {
                out.append(line);
            }
            out.append('\n');
        }
        String result = out.toString();
        // split(-1) kept the trailing empty element; drop the extra newline it
        // reintroduced.
        if (sdp.endsWith("\n") && result.endsWith("\n\n"))
            result = result.substring(0, result.length() - 1);
        return result;
    }

    private static byte[] ipv4(String host) {
        String[] parts = host.split("\\.");
        if (parts.length != 4)
            return null;
        byte[] out = new byte[4];
        try {
            for (int i = 0; i < 4; i++) {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255)
                    return null;
                out[i] = (byte) v;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }
}
