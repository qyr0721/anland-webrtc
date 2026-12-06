package com.anland.consumer.webrtc;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Candidate filtering for the answer SDP.
 *
 * <p>A phone is usually on more than one network at once: Wi-Fi, a USB tether
 * bridge, a container bridge, and often a carrier data connection. libwebrtc
 * gathers a host candidate per interface and puts all of them in the answer.
 * The viewer's browser then has to pick -- and with no TURN server it can sit on
 * a pair it cannot route to, which is indistinguishable from "the phone is down"
 * to whoever is looking at the page.</p>
 *
 * <p>The signalling server knows the address the viewer reached us from. If the
 * gathered set contains a host candidate on that same subnet, the others can be
 * dropped: they are strictly worse, and one of them being tried first is what
 * makes connections look random. If it does <em>not</em> contain one, nothing is
 * dropped -- the answer is returned untouched, because a candidate the viewer
 * cannot route to is still better than an answer with no path at all.</p>
 */
final class SdpCandidates {

    private SdpCandidates() {
    }

    /** Keep only the host candidates on the viewer's own subnet -- but only when
     * at least one such candidate exists. */
    static String onlyTheViewerSubnet(String sdp, String viewerHost) {
        if (sdp == null || sdp.isEmpty() || viewerHost == null)
            return sdp;
        int[] viewer = ipv4(viewerHost);
        if (viewer == null)
            return sdp;

        String[] lines = sdp.split("\n", -1);
        List<String> filtered = new ArrayList<>(lines.length);
        int kept = 0;
        int dropped = 0;

        for (String line : lines) {
            String address = candidateAddress(line);
            int[] parsed = address == null ? null : ipv4(address);
            // Not a candidate at all, or an address this code cannot compare
            // (IPv6, mDNS name): leave it alone. Counting those as "kept" is how
            // an earlier version pruned away the only reachable candidate.
            if (parsed == null || !"host".equals(candidateType(line))) {
                filtered.add(line);
                continue;
            }
            if (sameSubnet24(viewer, parsed)) {
                filtered.add(line);
                kept++;
            } else {
                dropped++;
            }
        }

        // No candidate on the viewer's subnet: pruning could only remove options.
        if (kept == 0 || dropped == 0)
            return sdp;
        return String.join("\n", filtered);
    }

    /** The connection address of an {@code a=candidate:} line, or null when the
     * line is not one. */
    private static String candidateAddress(String line) {
        if (!line.startsWith("a=candidate:"))
            return null;
        // a=candidate:foundation component transport priority address port typ type
        String[] parts = line.substring("a=candidate:".length()).trim().split(" ");
        return parts.length < 6 ? null : parts[4];
    }

    private static String candidateType(String line) {
        if (!line.startsWith("a=candidate:"))
            return "";
        String[] parts = line.substring("a=candidate:".length()).trim().split(" ");
        for (int i = 0; i + 1 < parts.length; i++) {
            if ("typ".equals(parts[i]))
                return parts[i + 1];
        }
        return "";
    }

    /** The IPv4 host addresses an answer advertises, in order, without duplicates.
     * Used to tell the page whether any of them is even on its own subnet. */
    static List<String> hostAddresses(String sdp) {
        List<String> out = new ArrayList<>();
        if (sdp == null)
            return out;
        for (String line : sdp.split("\n")) {
            if (!"host".equals(candidateType(line)))
                continue;
            String address = candidateAddress(line);
            if (address == null || ipv4(address) == null)
                continue;
            if (!out.contains(address))
                out.add(address);
        }
        return out;
    }

    private static int[] ipv4(String host) {
        if (host == null)
            return null;
        String[] parts = host.split("\\.");
        if (parts.length != 4)
            return null;
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return null;
            }
            if (out[i] < 0 || out[i] > 255)
                return null;
        }
        return out;
    }

    /** /24 is the safe assumption: it is what consumer routers and tethers hand
     * out, and a /16 match would keep unrelated addresses on some carriers. */
    private static boolean sameSubnet24(int[] a, int[] b) {
        return a[0] == b[0] && a[1] == b[1] && a[2] == b[2];
    }

    /** Diagnostics for the info endpoint: which candidates were advertised. */
    static JSONObject summarise(String sdp) {
        JSONObject out = new JSONObject();
        try {
            int host = 0, other = 0;
            for (String line : sdp.split("\n")) {
                if (candidateAddress(line) == null)
                    continue;
                if ("host".equals(candidateType(line)))
                    host++;
                else
                    other++;
            }
            out.put("hostCandidates", host);
            out.put("otherCandidates", other);
        } catch (Exception ignored) {
        }
        return out;
    }
}
