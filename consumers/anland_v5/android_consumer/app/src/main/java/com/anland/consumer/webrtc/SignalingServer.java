package com.anland.consumer.webrtc;

import android.content.Context;
import android.util.Log;

import com.anland.consumer.R;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The phone's half of the signalling: a tiny HTTP endpoint that hands out the
 * viewer page and exchanges one SDP offer for one answer.
 *
 * <p>This is what {@code crosvm --webrtc-server host:port,token=…} is on the
 * DroidVM side. Doing it in the app instead of in the daemon is a deliberate
 * choice: the frames and the input records already live here, the app has the
 * network permission, and the daemon is a root process in its own SELinux
 * domain that has no business opening TCP ports.</p>
 *
 * <p>No WebSocket, no trickle ICE. The endpoint is a single request/response,
 * the offer carries its candidates because the answer has only one chance to
 * send them, and a long-lived socket protocol would add a parser without buying
 * anything -- the viewer reloads the page to reconnect.</p>
 */
final class SignalingServer {
    private static final String TAG = "AnlandRtcSignal";
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_BODY_BYTES = 512 * 1024;

    /** Turns an offer into an answer. Implemented by the exporter.
     *
     * <p>The viewer's address is part of the contract: the answer only advertises
     * candidates on the network the viewer actually reached us through, so a
     * phone with a carrier IP, a tether bridge and a Wi-Fi address does not make
     * the browser gamble on the wrong one.</p> */
    interface Answerer {
        String answer(String sdp, String type, String viewerHost) throws Exception;
    }

    private final Context context;
    private final Answerer answerer;
    private final int port;
    private volatile String token;
    private volatile ServerSocket serverSocket;
    private Thread acceptThread;
    private final AtomicBoolean running = new AtomicBoolean(false);
    // Unbounded pool on purpose: an answer takes seconds (ICE gathering), and a
    // fixed pool of two let one slow viewer block the next page load -- which
    // looks exactly like "the phone stopped responding".
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private volatile byte[] page;

    SignalingServer(Context context, int port, String token, Answerer answerer) {
        this.context = context.getApplicationContext();
        this.port = port;
        this.token = token;
        this.answerer = answerer;
    }

    int port() {
        return port;
    }

    void setToken(String token) {
        this.token = token;
    }

    void start() throws IOException {
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        // Wildcard bind: the phone may be on Wi-Fi and a USB tether at once, and
        // the user picks whichever address the other machine can reach.
        socket.bind(new InetSocketAddress(port));
        serverSocket = socket;
        running.set(true);
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "anland-rtc-accept");
        acceptThread.start();
        Log.i(TAG, "signalling on 0.0.0.0:" + port);
    }

    void stop() {
        running.set(false);
        ServerSocket socket = serverSocket;
        serverSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        if (acceptThread != null) {
            try {
                acceptThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            acceptThread = null;
        }
        workers.shutdownNow();
    }

    /** Bare address text, no scope id and no leading slash: this goes into JSON
     * and into SDP matching. */
    private static String addressOf(java.net.InetAddress address) {
        if (address == null)
            return "";
        String host = address.getHostAddress();
        int scope = host.indexOf('%');
        return scope < 0 ? host : host.substring(0, scope);
    }

    private void acceptLoop() {
        while (running.get()) {
            ServerSocket socket = serverSocket;
            if (socket == null)
                return;
            final Socket client;
            try {
                client = socket.accept();
            } catch (IOException e) {
                if (running.get())
                    Log.w(TAG, "accept failed: " + e.getMessage());
                return;
            }
            try {
                workers.execute(new Runnable() {
                    @Override
                    public void run() {
                        serve(client);
                    }
                });
            } catch (Exception e) {
                closeQuietly(client);
            }
        }
    }

    private void serve(Socket client) {
        try {
            client.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null)
                return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 3)
                return;
            String method = parts[0];
            String target = parts[1];

            int contentLength = 0;
            String header;
            while ((header = readLine(in)) != null && !header.isEmpty()) {
                int colon = header.indexOf(':');
                if (colon <= 0)
                    continue;
                String name = header.substring(0, colon).trim().toLowerCase(Locale.US);
                if ("content-length".equals(name)) {
                    try {
                        contentLength = Integer.parseInt(header.substring(colon + 1).trim());
                    } catch (NumberFormatException e) {
                        contentLength = 0;
                    }
                }
            }
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                respond(out, 413, "text/plain", "too large".getBytes(StandardCharsets.UTF_8));
                return;
            }

            String path = target;
            String query = "";
            int question = target.indexOf('?');
            if (question >= 0) {
                path = target.substring(0, question);
                query = target.substring(question + 1);
            }

            if (!authorised(query)) {
                respond(out, 403, "text/plain", "invalid token".getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                respond(out, 200, "text/html; charset=utf-8", page());
            } else if ("GET".equals(method) && "/api/info".equals(path)) {
                // The local end of *this* connection is the phone address that is
                // provably reachable from the viewer -- whatever it typed may have
                // been one of the other interfaces. Handing it back lets the page
                // tell the user which link to use instead of leaving them guessing.
                JSONObject info = new JSONObject();
                info.put("app", "anland-webrtc");
                info.put("port", port);
                info.put("local", addressOf(client.getLocalAddress()));
                info.put("remote", addressOf(client.getInetAddress()));
                if (answerer instanceof WebRtcExporter) {
                    WebRtcExporter exporter = (WebRtcExporter) answerer;
                    info.put("streaming", exporter.isRunning());
                    // What the browser is going to try to reach, and at what size.
                    // A viewer whose own subnet appears nowhere in this list can
                    // never connect, and the page can say so instead of spinning.
                    JSONArray candidates = new JSONArray();
                    for (String host : exporter.candidateHosts())
                        candidates.put(host);
                    info.put("candidates", candidates);
                    JSONArray gathered = new JSONArray();
                    for (String host : exporter.candidateHostsAll())
                        gathered.put(host);
                    info.put("gathered", gathered);
                    int[] geometry = exporter.encodeGeometry();
                    info.put("width", geometry[0]);
                    info.put("height", geometry[1]);
                } else {
                    info.put("streaming", false);
                }
                respond(out, 200, "application/json", info.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/offer".equals(path)) {
                byte[] body = readBody(in, contentLength);
                String sdp;
                String type;
                try {
                    JSONObject offer = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    sdp = offer.getString("sdp");
                    type = offer.optString("type", "offer");
                } catch (Exception e) {
                    respond(out, 400, "application/json",
                            "{\"error\":\"bad offer\"}".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                String answer;
                try {
                    answer = answerer.answer(sdp, type, addressOf(client.getInetAddress()));
                } catch (Exception e) {
                    Log.e(TAG, "offer failed", e);
                    JSONObject error = new JSONObject();
                    error.put("error", String.valueOf(e.getMessage()));
                    respond(out, 500, "application/json",
                            error.toString().getBytes(StandardCharsets.UTF_8));
                    return;
                }
                JSONObject reply = new JSONObject();
                reply.put("type", "answer");
                reply.put("sdp", answer);
                respond(out, 200, "application/json", reply.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                respond(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "request failed: " + e.getMessage());
        } finally {
            closeQuietly(client);
        }
    }

    /**
     * Token from the query, which is what the shared link carries. Compared in
     * constant time: this port is reachable by anything on the LAN, and a
     * timing oracle on a 64-bit secret is free to avoid.
     */
    private boolean authorised(String query) {
        String expected = token;
        if (expected == null || expected.isEmpty())
            return true;
        String supplied = null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && "token".equals(pair.substring(0, eq)))
                supplied = pair.substring(eq + 1);
        }
        if (supplied == null)
            return false;
        return MessageDigest.isEqual(supplied.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }

    /** The page is a raw resource: it is HTML with CSS and JS in it, and a Java
     * string literal would make every quote a maintenance hazard. */
    private byte[] page() throws IOException {
        byte[] cached = page;
        if (cached != null)
            return cached;
        InputStream in = context.getResources().openRawResource(R.raw.anland_viewer);
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) > 0)
            out.write(chunk, 0, read);
        in.close();
        cached = out.toByteArray();
        page = cached;
        return cached;
    }

    private static byte[] readBody(InputStream in, int length) throws IOException {
        byte[] body = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(body, offset, length - offset);
            if (read < 0)
                break;
            offset += read;
        }
        if (offset == body.length)
            return body;
        byte[] shorter = new byte[offset];
        System.arraycopy(body, 0, shorter, 0, offset);
        return shorter;
    }

    /** One CRLF-terminated header line, or null at EOF. Bounded so a hostile
     * client cannot make the worker allocate without limit. */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                byte[] bytes = line.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r')
                    length--;
                return new String(bytes, 0, length, StandardCharsets.US_ASCII);
            }
            if (line.size() >= MAX_HEADER_BYTES)
                throw new IOException("header line too long");
            line.write(c);
        }
        return null;
    }

    private static void respond(OutputStream out, int status, String contentType, byte[] body)
            throws IOException {
        String reason = status == 200 ? "OK" : status == 400 ? "Bad Request"
                : status == 403 ? "Forbidden" : status == 404 ? "Not Found"
                : status == 413 ? "Payload Too Large" : "Internal Server Error";
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
