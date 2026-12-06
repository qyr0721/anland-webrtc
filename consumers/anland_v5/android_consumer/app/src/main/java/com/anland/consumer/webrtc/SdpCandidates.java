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
 * <p>The signalling server knows the address the viewer reached us from, and it
 * knows which of our addresses answered that connection. The answer only needs
 * the candidates on that same subnet: those are the ones the viewer can route
 * to by construction. Non-host candidates (srflx, relay) are kept, because they
 * exist precisely for the cases where direct routing does not work.</p>
 *
 * <p>Fail open: if filtering would leave no host candidate at all, the original
 * description is returned untouched. A wrong candidate is better than an answer
 * that cannot connect at all.</p>
 */
final class SdpCandidates {

    private SdpCandidates() {
    }

    /** Keep only the host candidates the viewer can route to, given the address
     * it connected from. Anything unparseable is left alone. */
    static String onlyTheViewerSubnet(String sdp, String viewerHost) {
        if (sdp == null || sdp.isEmpty() || viewerHost == null)
            return sdp;
        int[] viewer = ipv4(viewerHost);
        if (viewer == null)
            return sdp;

        String[] lines = sdp.split("\n", -1);
        List<String> filtered = new ArrayList<>(lines.length);
        int keptHost = 0;
        int dropped = 0;

        for (String line : lines) {
            String candidate = candidateAddress(line);
            if (candidate == null) {
                filtered.add(line);
                continue;
            }
            String type = candidateType(line);
            if (!"host".equals(type)) {
                // srflx/relay are the only path on networks that block direct
                // traffic; never second-guess them.
                filtered.add(line);
                continue;
            }
            int[] address = ipv4(candidate);
            if (address == null || sameSubnet24(viewer, address)) {
                filtered.add(line);
                keptHost++;
            } else {
                dropped++;
            }
        }

        if (keptHost == 0 || dropped == 0)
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
        if (parts.length < 6)
            return null;
        String address = parts[4];
        // mDNS and other names cannot be compared to a subnet: keep them.
        return address.matches("[0-9.]+") ? address : "keep";
    }

    private static String candidateType(String line) {
        String[] parts = line.substring("a=candidate:".length()).trim().split(" ");
        for (int i = 0; i + 1 < parts.length; i++) {
            if ("typ".equals(parts[i]))
                return parts[i + 1];
        }
        return "";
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
     * out, and a /16 match would keep unrelated addresses on some carrier
     * networks. */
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
