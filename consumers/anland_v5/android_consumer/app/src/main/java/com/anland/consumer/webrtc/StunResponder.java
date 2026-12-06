package com.anland.consumer.webrtc;

import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * A STUN Binding server running inside this process, on the port the exporter
 * already points its ICE servers at.
 *
 * <p>Why this has to exist: libwebrtc binds its UDP ports to the wildcard
 * address and takes the host candidate's address from the socket's resolved
 * local address. A socket that has never sent anything resolves to
 * {@code 0.0.0.0}, and libwebrtc throws a {@code 0.0.0.0} candidate away before
 * it reaches the SDP -- measured on the hotspot setup, the port for
 * {@code wlan2} is allocated and ready and then discarded:</p>
 *
 * <pre>
 * Net[wlan2:10.95.177.9/24:Wifi:id=6]: Allocation Phase=Udp
 * Port[...]: Gathered candidate: Cand[...:0.0.0.0:45259:host:...]
 * Port[...]: Port ready.
 * Discarding candidate because it doesn't match filter.
 * </pre>
 *
 * <p>The socket itself is fine: tcpdump shows it sending from
 * {@code 10.95.177.9:45259} to the configured STUN server, which resolves its
 * source address. So the only missing piece is something to answer on 3478.
 * One Binding success response carrying {@code XOR-MAPPED-ADDRESS} makes
 * libwebrtc emit a {@code srflx} candidate at the real address, and a
 * {@code srflx} candidate is not subject to the wildcard-address discard.</p>
 *
 * <p>Answering locally rather than pointing at a server on the viewer's machine
 * keeps the exporter self-contained: no second program has to be running on the
 * other end for the phone to produce a reachable candidate.</p>
 *
 * <p>Process-wide and idempotent. The socket costs nothing when no viewer is
 * connected, and keeping it up across exporter restarts avoids a window where a
 * fresh gather runs before the server is listening.</p>
 */
final class StunResponder {
    private static final String TAG = "AnlandStun";

    /** The port {@code WebRtcExporter} builds its {@code stun:} URL from. */
    static final int PORT = 3478;

    private static final int MAGIC_COOKIE = 0x2112A442;
    private static final int BINDING_REQUEST = 0x0001;
    private static final int BINDING_SUCCESS = 0x0101;
    private static final int ATTR_XOR_MAPPED_ADDRESS = 0x0020;

    private static StunResponder instance;

    private final DatagramSocket socket;
    private volatile boolean running = true;

    private StunResponder(DatagramSocket socket) {
        this.socket = socket;
    }

    /** Start the server if it is not up yet. Safe to call on every start. */
    static synchronized void ensureStarted() {
        if (instance != null)
            return;
        try {
            DatagramSocket socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            // Wildcard on purpose: the exporter points at whichever local
            // address it bound the process to, and that differs per viewer.
            socket.bind(new InetSocketAddress(PORT));
            StunResponder responder = new StunResponder(socket);
            instance = responder;
            responder.run();
            Log.i(TAG, "listening on udp/" + PORT);
        } catch (Throwable e) {
            // A busy port only costs the srflx candidate; the exporter still
            // works on networks whose host candidates resolve properly.
            Log.w(TAG, "could not start on udp/" + PORT + ": " + e);
        }
    }

    static synchronized void shutdown() {
        StunResponder current = instance;
        instance = null;
        if (current == null)
            return;
        current.running = false;
        try {
            current.socket.close();
        } catch (Throwable ignored) {
        }
    }

    private void run() {
        Thread thread = new Thread(this::loop, "anland-stun");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        byte[] buffer = new byte[1500];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                byte[] reply = answer(packet.getData(), packet.getLength(),
                        packet.getAddress(), packet.getPort());
                if (reply != null) {
                    socket.send(new DatagramPacket(reply, reply.length,
                            packet.getAddress(), packet.getPort()));
                }
            } catch (Throwable e) {
                if (!running)
                    return;
                // A malformed packet must not kill the server.
                Log.w(TAG, "receive: " + e);
            }
        }
    }

    /**
     * Build a Binding success response for a Binding request, or null when the
     * packet is not one. Only the header and {@code XOR-MAPPED-ADDRESS} are
     * needed: libwebrtc's ICE binding requests carry no MESSAGE-INTEGRITY
     * against a bare {@code stun:} URL, so there is nothing to authenticate.
     */
    private static byte[] answer(byte[] data, int length, InetAddress from, int fromPort) {
        if (length < 20 || from == null)
            return null;
        int type = ((data[0] & 0xFF) << 8) | (data[1] & 0xFF);
        if (type != BINDING_REQUEST)
            return null;
        int cookie = ((data[4] & 0xFF) << 24) | ((data[5] & 0xFF) << 16)
                | ((data[6] & 0xFF) << 8) | (data[7] & 0xFF);
        if (cookie != MAGIC_COOKIE)
            return null;
        if (!(from instanceof Inet4Address))
            return null;

        byte[] ip = from.getAddress();
        byte[] reply = new byte[32];
        reply[0] = (byte) (BINDING_SUCCESS >> 8);
        reply[1] = (byte) BINDING_SUCCESS;
        reply[2] = 0;
        reply[3] = 12; // attribute length: 4 header + 8 value
        reply[4] = (byte) (MAGIC_COOKIE >> 24);
        reply[5] = (byte) (MAGIC_COOKIE >> 16);
        reply[6] = (byte) (MAGIC_COOKIE >> 8);
        reply[7] = (byte) MAGIC_COOKIE;
        // The transaction id has to come back verbatim or libwebrtc drops the
        // response as unsolicited.
        System.arraycopy(data, 8, reply, 8, 12);

        reply[20] = (byte) (ATTR_XOR_MAPPED_ADDRESS >> 8);
        reply[21] = (byte) ATTR_XOR_MAPPED_ADDRESS;
        reply[22] = 0;
        reply[23] = 8;
        reply[24] = 0;
        reply[25] = 0x01; // IPv4
        int xPort = fromPort ^ (MAGIC_COOKIE >>> 16);
        reply[26] = (byte) (xPort >> 8);
        reply[27] = (byte) xPort;
        reply[28] = (byte) (ip[0] ^ (MAGIC_COOKIE >> 24));
        reply[29] = (byte) (ip[1] ^ (MAGIC_COOKIE >> 16));
        reply[30] = (byte) (ip[2] ^ (MAGIC_COOKIE >> 8));
        reply[31] = (byte) (ip[3] ^ MAGIC_COOKIE);
        return reply;
    }
}
