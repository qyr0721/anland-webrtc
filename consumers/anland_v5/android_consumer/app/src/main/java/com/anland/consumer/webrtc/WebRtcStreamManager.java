package com.anland.consumer.webrtc;

import android.content.Context;
import android.util.Log;

import com.anland.consumer.Native;

import android.view.Surface;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Process-wide owner of the one WebRTC exporter.
 *
 * <p>One stream at a time, for the same reason the app has one focused window:
 * a second concurrent encoder would be a second hardware encoder session for a
 * desktop only one person is looking at. The exporter follows whichever display
 * pipeline is live -- a window start binds it, a window stop unbinds it.</p>
 *
 * <p>This class deliberately holds no Activity: the tap attaches to a Surface,
 * not to a View, so the stream does not need the UI to stay up in order to be
 * reasoned about -- it just ends when the window that owns the pipeline does.</p>
 */
public final class WebRtcStreamManager {
    private static final String TAG = "AnlandRtcManager";
    private static final WebRtcStreamManager INSTANCE = new WebRtcStreamManager();

    private WebRtcExporter exporter;
    private Native bound;
    private Context appContext;
    private int width;
    private int height;
    private int turns;
    private boolean offscreen;

    private WebRtcStreamManager() {
    }

    public static WebRtcStreamManager get() {
        return INSTANCE;
    }

    public synchronized boolean isStreaming() {
        return exporter != null;
    }

    /**
     * A display pipeline just started (first start or a reconnect). Called on
     * the main thread right after {@code Native.start}.
     */
    public synchronized void onDisplayStarted(Context context, Native target,
                                               int width, int height, int turns) {
        if (target == null)
            return;
        appContext = context.getApplicationContext();
        this.width = width;
        this.height = height;
        this.turns = turns;
        if (!WebRtcConfig.enabled(context)) {
            stopLocked();
            return;
        }
        if (exporter != null && bound == target) {
            // Same pipeline, new geometry: no need to rebuild the peer
            // connection or re-open the port.
            exporter.updateGeometry(width, height, turns);
            return;
        }
        stopLocked();
        try {
            WebRtcExporter created = new WebRtcExporter(context, target, width, height, turns,
                    WebRtcConfig.fps(context), WebRtcConfig.bitrateKbps(context));
            created.start(WebRtcConfig.port(context), WebRtcConfig.token(context));
            exporter = created;
            bound = target;
            // From here on the stream has to survive the window going away, or a
            // locked screen would look exactly like a dead phone to the viewer.
            StreamingService.launch(appContext);
            Log.i(TAG, "streaming " + width + "x" + height + " on port " + created.port());
        } catch (Exception e) {
            Log.e(TAG, "could not start the exporter", e);
            exporter = null;
            bound = null;
        }
    }

    /** The pipeline is going away (stop or destroy). */
    public synchronized void onDisplayStopped(Native target) {
        if (bound != null && bound != target)
            return;
        stopLocked();
    }

    /** The notification's "stop" action: tear the stream and its pipeline down
     * even though no window is around to do it. */
    public synchronized void stopFromNotification() {
        Native target = bound;
        stopLocked();
        if (target != null) {
            try {
                target.stop();
            } catch (Exception e) {
                Log.w(TAG, "could not stop the background pipeline: " + e.getMessage());
            }
        }
    }

    /**
     * The Surface a backgrounded pipeline can present into, so the producer and
     * the tap keep running with no window on screen. Null when there is no
     * stream or the discard surface could not be built.
     *
     * <p>The pipeline cannot simply be re-pointed at it: the buffer set is bound
     * to a Surface when the pipeline starts, so switching destinations means
     * starting it again against this Surface. That restart is the caller's job
     * ({@code MainActivity}), which is where the pipeline is owned.</p>
     */
    public synchronized Surface offscreenSurface() {
        return exporter != null ? exporter.discardSurface() : null;
    }

    public synchronized void markOffscreen(boolean offscreen) {
        this.offscreen = offscreen;
    }

    public synchronized boolean isOffscreen() {
        return offscreen;
    }

    /** Re-read the settings: a toggle or a port change needs a fresh exporter. */
    public synchronized void restartIfEnabled(Context context) {
        Native target = bound;
        if (target == null) {
            if (!WebRtcConfig.enabled(context))
                stopLocked();
            return;
        }
        stopLocked();
        if (WebRtcConfig.enabled(context))
            onDisplayStarted(context, target, width, height, turns);
    }

    /**
     * The links to hand to a viewer, one per local address.
     *
     * <p>A wildcard bind is reachable at every address the phone has, and a
     * phone is frequently on Wi-Fi and a tether at once. Enumerating them beats
     * guessing which one the other machine can route to.</p>
     */
    public synchronized List<String> urls(Context context) {
        int port = exporter != null ? exporter.port() : WebRtcConfig.port(context);
        String token = WebRtcConfig.token(context);
        List<String> hosts = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback())
                    continue;
                for (InetAddress address : Collections.list(nif.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        String host = address.getHostAddress();
                        if (!hosts.contains(host))
                            hosts.add(host);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "could not enumerate addresses: " + e.getMessage());
        }
        if (hosts.isEmpty())
            hosts.add("127.0.0.1");
        List<String> urls = new ArrayList<>(hosts.size());
        for (String host : hosts)
            urls.add("http://" + host + ":" + port + "/?token=" + token);
        return urls;
    }

    private void stopLocked() {
        if (exporter != null) {
            exporter.stop();
            exporter = null;
            StreamingService.stop(appContext);
        }
        bound = null;
    }
}
