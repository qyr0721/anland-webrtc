package com.anland.consumer.webrtc;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import com.anland.consumer.Native;

import org.webrtc.CandidatePairChangeEvent;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.IceCandidateErrorEvent;
import org.webrtc.Logging;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpParameters;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpSender;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One display pipeline's WebRTC exporter: the capture tap, the encoder, the
 * peer connection and the signalling endpoint, tied to one {@link Native}.
 *
 * <p>The shape mirrors what {@code crosvm --webrtc-server} gives DroidVM -- a
 * page, an answer, hardware H.264 and a DataChannel back into the input path --
 * with one difference forced by where anland's frames live. crosvm owns its
 * guest's framebuffer, so it can hand it straight to an encoder. Here the
 * de-facto owner is the Android consumer, which never touches pixels: it hands
 * dma-bufs to SurfaceFlinger. So the exporter borrows the buffer for one blit
 * (see {@code webrtc_tap.c}) and everything after that blit is libwebrtc's.</p>
 *
 * <p>Nothing runs until a viewer actually asks: the factory and the capture
 * Surface are created in {@link #start}, but the peer connection, the encoder
 * and the tap gate all appear on the first offer and disappear when the last
 * peer leaves. A phone with streaming enabled and nobody watching is a phone
 * that does exactly what it did before.</p>
 */
final class WebRtcExporter implements SignalingServer.Answerer {
    private static final String TAG = "AnlandRtc";
    private static final long OFFER_TIMEOUT_MS = 8000;
    private static final long STATS_INTERVAL_MS = 5000;
    /** Untouched video track id: the browser does not care, the SDP just needs one. */
    private static final String STREAM_ID = "anland-desktop";
    private static final String VIDEO_TRACK_ID = "anland-video";

    private static boolean factoryInitialized;

    private final Context context;
    private final Native target;
    /** Effective frame rate, stepped down for large pictures. */
    private int fps;
    private final int bitrateKbps;

    private final HandlerThread workerThread;
    private final Handler worker;

    private EglBase eglBase;
    private PeerConnectionFactory factory;
    private SurfaceTextureHelper helper;
    /* A discard-only SurfaceTexture: when the window goes away the display
     * pipeline is pointed here instead of being torn down, so the producer and
     * the tap keep running at full size. */
    private DiscardSurface discard;
    /** Address of the network the viewer reached us on; SDP host candidates are
     * rewritten to it. */
    private volatile String boundAddress;
    private DisplayCapturer capturer;
    private VideoSource videoSource;
    private VideoTrack videoTrack;
    private SignalingServer server;

    private final Object offerLock = new Object();
    private PeerConnection connection;
    /* Written by the DataChannel/connection callbacks, read by the HTTP worker
     * and the UI: volatile rather than behind the offer lock, because the
     * observer must not block on an offer that is waiting for its answer. */
    private volatile RemoteInput input;
    private volatile CountDownLatch iceGathered;
    private volatile boolean captureActive;
    /* Every candidate libwebrtc gathered for the current answer, kept before
     * the SDP is pruned to the viewer's subnet. "The hotspot produced no port"
     * and "the port was pruned away" need opposite fixes, and the answer SDP
     * alone cannot tell them apart. */
    private final List<String> gathered = Collections.synchronizedList(new ArrayList<String>());
    private volatile String answerSdp = "";

    /* The display's buffer geometry before rotation, plus the quarter-turn the
     * display path applies on scanout. The capture side needs both: an odd turn
     * has to be presented into a swapped-size target, because rotating a
     * 2400x1080 image inside a 2400x1080 target squashes it. */
    private volatile int width;
    private volatile int height;
    private volatile int turns;
    private volatile boolean started;

    WebRtcExporter(Context context, Native target, int width, int height, int turns,
                   int fps, int bitrateKbps) {
        this.context = context.getApplicationContext();
        this.target = target;
        this.width = width;
        this.height = height;
        this.turns = turns;
        this.fps = fps;
        this.bitrateKbps = bitrateKbps;
        workerThread = new HandlerThread("anland-rtc");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
    }

    int port() {
        return server != null ? server.port() : -1;
    }

    /** True while the pipeline, the encoder and the signalling are all up. */
    boolean isRunning() {
        return started;
    }

    /** The discard Surface a backgrounded pipeline can keep presenting into.
     * Null before start. */
    Surface discardSurface() {
        return discard != null ? discard.surface() : null;
    }

    SignalingServer server() {
        return server;
    }

    /** Candidates gathered for the current answer, before subnet pruning. */
    List<String> gatheredCandidates() {
        synchronized (gathered) {
            return new ArrayList<>(gathered);
        }
    }

    /** The answer SDP actually handed to the viewer. */
    String answerSdp() {
        return answerSdp;
    }

    synchronized void start(int port, String token) throws Exception {
        if (started)
            return;

        if (!factoryInitialized) {
            AllNetworksDetector.install(context);
            // The address fix below depends on something answering on 3478.
            // Started before any peer exists so a gather never races it.
            StunResponder.ensureStarted();
            // Once per process: libwebrtc's global initialisation is not
            // reference counted, and a second call after a stop would leak.
            PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                            .setEnableInternalTracer(false)
                            .createInitializationOptions());
            // ICE failures are silent otherwise: libwebrtc logs why a network got
            // no UDP port only through its own logger, and that logger is off by
            // default. LS_INFO is what portallocator needs to say it.
            Logging.enableLogToDebugOutput(Logging.Severity.LS_INFO);
            factoryInitialized = true;
        }

        // The shared EGL context is only used by the encoder/decoder factories
        // and the SurfaceTextureHelper's YUV conversion -- the frames themselves
        // are drawn by the native tap into a Surface, not into a texture here.
        eglBase = EglBase.create();
        DefaultVideoEncoderFactory encoders = new DefaultVideoEncoderFactory(
                eglBase.getEglBaseContext(), true /* VP8 on Intel */, true /* H264 high profile */);
        DefaultVideoDecoderFactory decoders = new DefaultVideoDecoderFactory(
                eglBase.getEglBaseContext());
        factory = PeerConnectionFactory.builder()
                .setOptions(new PeerConnectionFactory.Options())
                .setVideoEncoderFactory(encoders)
                .setVideoDecoderFactory(decoders)
                .createPeerConnectionFactory();

        final int captureWidth = surfaceWidth();
        final int captureHeight = surfaceHeight();
        helper = SurfaceTextureHelper.create("anland-capture", eglBase.getEglBaseContext());
        SurfaceTexture texture = helper.getSurfaceTexture();
        if (texture == null)
            throw new IOException("no SurfaceTexture for the capture surface");
        texture.setDefaultBufferSize(captureWidth, captureHeight);
        helper.setTextureSize(captureWidth, captureHeight);
        Surface surface = new Surface(texture);

        videoSource = factory.createVideoSource(true /* isScreencast */);
        videoTrack = factory.createVideoTrack(VIDEO_TRACK_ID, videoSource);
        capturer = new DisplayCapturer(helper, surface, captureWidth, captureHeight);
        // The capturer takes the helper's observer path: frames arrive through
        // helper.startListening, which is where the tap's presented buffers
        // become VideoFrames.
        capturer.initialize(helper, context, videoSource.getCapturerObserver());
        this.fps = Math.min(fps, (captureWidth >= 1600 || captureHeight >= 1600) ? 30 : 60);
        capturer.startCapture(captureWidth, captureHeight, this.fps);
        target.attachWebRtcSurface(surface, captureWidth, captureHeight, this.fps);

        // Same size as the capture surface, so a swap to it does not change what
        // the producer renders: only where the result is presented.
        discard = new DiscardSurface();
        discard.start(captureWidth, captureHeight);
        // Gate first: the tap must not start presenting into a Surface whose
        // frames nobody consumes yet.
        target.setWebRtcCaptureEnabled(false);

        server = new SignalingServer(context, port, token, this);
        // Marked running before the socket accepts, or the first offer can race
        // the flag and be refused by a stream that is already up.
        started = true;
        try {
            server.start();
        } catch (IOException e) {
            // A busy port must not leave a half-built exporter behind: stop()
            // unwinds the factory, the capture Surface and the tap attach.
            stop();
            throw e;
        }
        Log.i(TAG, "exporter started at " + captureWidth + "x" + captureHeight + "@" + this.fps);
    }

    /** The size the encoder should receive: rotated onto the screen, then
     * capped at 1920 on the long edge. 2640x1216 at 60fps overloaded the phone's
     * encoder; 1920x884 has one fifth the pixels and looks the same on a LAN. */
    private int surfaceWidth() {
        int w = (turns & 1) == 1 ? height : width;
        int h = (turns & 1) == 1 ? width : height;
        if (Math.max(w, h) <= 1920) return w;
        float scale = 1920f / Math.max(w, h);
        return Math.round(w * scale / 2) * 2;
    }

    private int surfaceHeight() {
        int w = (turns & 1) == 1 ? height : width;
        int h = (turns & 1) == 1 ? width : height;
        if (Math.max(w, h) <= 1920) return h;
        float scale = 1920f / Math.max(w, h);
        return Math.round(h * scale / 2) * 2;
    }

    /* Input arrives normalised against the frame, but the producer reads pixels
     * of the desktop buffer, and that is neither the view's size nor the
     * capture surface's. The tap is the only component that knows both, so it
     * reports them; the view's size is the fallback for the window between
     * start-up and the first presented frame. */
    private static int contentWidth(int[] surface, int fallback) {
        return surface.length >= 4 && surface[2] > 0 ? surface[2] : fallback;
    }

    private static int contentHeight(int[] surface, int fallback) {
        return surface.length >= 4 && surface[3] > 0 ? surface[3] : fallback;
    }

    /** Follow a rotation or a resolution change: the capture Surface is sized
     * from the SurfaceTexture, so both sides have to be told together. */
    synchronized void updateGeometry(int width, int height, int turns) {
        if (!started || width <= 0 || height <= 0)
            return;
        if (width == this.width && height == this.height && turns == this.turns)
            return;
        this.width = width;
        this.height = height;
        this.turns = turns;
        capturer.updateGeometry(surfaceWidth(), surfaceHeight());
        target.attachWebRtcSurface(capturer.surface(), surfaceWidth(), surfaceHeight(), fps);
        RemoteInput current = input;
        if (current != null) {
            int[] surface = target.webRtcSurfaceSize();
            current.setGeometry(contentWidth(surface, width), contentHeight(surface, height),
                    turns, surface[0], surface[1]);
        }
        Log.i(TAG, "capture geometry now " + width + "x" + height + " turns=" + turns);
    }

    synchronized void stop() {
        if (!started)
            return;
        started = false;
        // Back to the system default: leaving the process pinned would follow
        // the app around after streaming stops.
        ViewerNetwork.unbind(context);
        boundAddress = null;
        if (server != null) {
            server.stop();
            server = null;
        }
        target.setWebRtcCaptureEnabled(false);
        target.detachWebRtcSurface();
        synchronized (offerLock) {
            disposeConnectionLocked();
        }
        if (capturer != null) {
            try {
                capturer.stopCapture();
            } catch (Exception e) {
                Log.w(TAG, "stopCapture: " + e.getMessage());
            }
            capturer.dispose();
            capturer = null;
        }
        if (helper != null) {
            helper.dispose();
            helper = null;
        }
        if (discard != null) {
            discard.stop();
            discard = null;
        }
        if (videoTrack != null) {
            videoTrack.dispose();
            videoTrack = null;
        }
        if (videoSource != null) {
            videoSource.dispose();
            videoSource = null;
        }
        if (factory != null) {
            factory.dispose();
            factory = null;
        }
        if (eglBase != null) {
            eglBase.release();
            eglBase = null;
        }
        workerThread.quitSafely();
        Log.i(TAG, "exporter stopped");
    }

    // ---- offer / answer ----

    @Override
    public String answer(String sdp, String type, String viewerHost) throws Exception {
        if (!started || factory == null)
            throw new IOException("exporter is not running");
        synchronized (offerLock) {
            // A new offer means a new viewer page. Tearing the old connection
            // down first keeps one screen with one encoder, the same rule the
            // app applies to its own display exporters.
            disposeConnectionLocked();
            gathered.clear();
            answerSdp = "";
            // Pin the process to the interface the viewer reached us on, before
            // any socket exists. Measured without it: libwebrtc created the port
            // for the hotspot network but the socket's local address was the
            // cellular one, so every STUN packet went out the wrong interface and
            // the connection timed out after 15 s.
            ViewerNetwork.Binding bound = ViewerNetwork.bind(context, viewerHost);
            boundAddress = bound != null ? bound.address : null;
            Log.i(TAG, "viewer " + viewerHost + " bound to " + boundAddress);

            // No relay: the viewer is on the same hotspot subnet, so a direct
            // pair is the only thing worth gathering.
            //
            // The bound address, however, doubles as a self-addressed STUN
            // server when we are pinned to an interface. libwebrtc binds its
            // UDP ports to the wildcard address and takes the candidate address
            // from the socket's resolved local address; a socket that has not
            // sent anything yet resolves to 0.0.0.0, and a 0.0.0.0 candidate is
            // discarded before it reaches the SDP. One packet sent to ourselves
            // on that interface resolves the source address to 10.95.177.9
            // before gathering, which is what puts a usable candidate in the
            // answer.
            List<PeerConnection.IceServer> iceServers = Collections.emptyList();
            if (boundAddress != null) {
                iceServers = Collections.singletonList(PeerConnection.IceServer
                        .builder("stun:" + boundAddress + ":" + StunResponder.PORT)
                        .createIceServer());
            }
            PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(iceServers);
            config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            config.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
            config.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
            config.continualGatheringPolicy =
                    PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;
            // UDP is the fast path, but a phone on a VPN, a corporate network or a
            // machine with a transparent proxy/TUN can drop it outright. TCP
            // candidates cost nothing when unused and are the only way such a
            // viewer ever connects.
            config.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED;
            // Prefer Wi-Fi/Ethernet over cellular: a carrier address in the SDP is
            // not reachable from the viewer's LAN, and the browser sitting on that
            // pair is the classic "waiting for connection" hang.
            // ALL: with the process bound to the viewer's network, restricting
            // candidates by Android's classification drops the bound interface.

            PeerConnection connection = factory.createPeerConnection(config, observer);
            if (connection == null)
                throw new IOException("createPeerConnection failed");
            this.connection = connection;

            SessionDescription offer = new SessionDescription(
                    SessionDescription.Type.fromCanonicalForm(type), sdp);
            awaitSdp(connection, offer, null);
            // After the remote description, not before: with unified plan this
            // makes the track ride the recvonly m-line the page offered instead
            // of creating a second, unused video section in the answer.
            connection.addTrack(videoTrack, Collections.singletonList(STREAM_ID));
            SessionDescription answer = awaitSdp(connection, null, null);
            if (answer == null)
                throw new IOException("empty answer");

            iceGathered = new CountDownLatch(1);
            awaitSdp(connection, null, answer);
            CountDownLatch gathered = iceGathered;
            if (gathered != null)
                gathered.await(OFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            applyBitrate(connection);
            SessionDescription local = connection.getLocalDescription();
            if (local == null || local.description == null)
                throw new IOException("no local description after gathering");
            String pruned = SdpCandidates.onlyTheViewerSubnet(local.description, viewerHost);
            answerSdp = pruned;
            Log.i(TAG, "answered offer, " + local.description.length() + " bytes of SDP"
                    + (pruned.length() == local.description.length() ? "" : " (pruned)"));
            return pruned;
        }
    }

    /**
     * Runs one SDP step and blocks until libwebrtc reports it.
     *
     * <p>The three callbacks land on libwebrtc's own threads, so an HTTP worker
     * answering a request has to wait rather than return early: returning before
     * ICE gathering completes would send an answer with no candidates, and the
     * page would sit at "connecting" forever.</p>
     */
    private SessionDescription awaitSdp(PeerConnection connection, SessionDescription remote,
                                        SessionDescription local) throws Exception {
        SdpStep step = new SdpStep();
        // libwebrtc's parameter order is (observer, sdp), not (sdp, observer).
        if (remote != null)
            connection.setRemoteDescription(step, remote);
        else if (local != null)
            connection.setLocalDescription(step, local);
        else
            connection.createAnswer(step, new MediaConstraints());
        step.await();
        return step.created();
    }

    private void applyBitrate(PeerConnection connection) {
        for (RtpSender sender : connection.getSenders()) {
            if (!(sender.track() instanceof VideoTrack))
                continue;
            RtpParameters parameters = sender.getParameters();
            if (parameters == null)
                continue;
            // The list is normally already populated by the answer; it is only
            // absent when the remote side did not declare an encoding, and an
            // empty list would make setParameters() a no-op.
            // `encodings` is final in org.webrtc.RtpParameters: fill it in
            // place instead of assigning a new list.
            if (parameters.encodings.isEmpty())
                parameters.encodings.add(new RtpParameters.Encoding(null, true, null));
            RtpParameters.Encoding encoding = parameters.encodings.get(0);
            encoding.maxBitrateBps = bitrateKbps * 1000;
            encoding.maxFramerate = fps;
            if (!sender.setParameters(parameters))
                Log.w(TAG, "sender rejected the bitrate ceiling");
        }
    }

    private void disposeConnectionLocked() {
        RemoteInput current = input;
        input = null;
        if (current != null)
            current.close();
        PeerConnection previous = connection;
        connection = null;
        iceGathered = null;
        if (previous != null) {
            previous.close();
            previous.dispose();
        }
        setCaptureActive(false);
    }

    private void setCaptureActive(boolean active) {
        if (captureActive == active)
            return;
        captureActive = active;
        target.setWebRtcCaptureEnabled(active);
        Log.i(TAG, "capture " + (active ? "enabled" : "disabled"));
    }

    // ---- libwebrtc callbacks ----

    private final PeerConnection.Observer observer = new PeerConnection.Observer() {
        @Override
        public void onSignalingChange(PeerConnection.SignalingState state) {
        }

        @Override
        public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
        }

        @Override
        public void onStandardizedIceConnectionChange(PeerConnection.IceConnectionState state) {
        }

        @Override
        public void onConnectionChange(PeerConnection.PeerConnectionState state) {
            Log.i(TAG, "connection " + state);
            if (state == PeerConnection.PeerConnectionState.CONNECTED) {
                setCaptureActive(true);
                scheduleStats();
            } else if (state == PeerConnection.PeerConnectionState.DISCONNECTED
                    || state == PeerConnection.PeerConnectionState.FAILED
                    || state == PeerConnection.PeerConnectionState.CLOSED) {
                setCaptureActive(false);
            }
        }

        @Override
        public void onIceConnectionReceivingChange(boolean receiving) {
        }

        @Override
        public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) {
                CountDownLatch latch = iceGathered;
                if (latch != null)
                    latch.countDown();
            }
        }

        @Override
        public void onIceCandidate(IceCandidate candidate) {
            if (candidate == null || candidate.sdp == null)
                return;
            String line = (candidate.sdpMid != null ? candidate.sdpMid : "-")
                    + "/" + candidate.sdpMLineIndex + " " + candidate.sdp;
            gathered.add(line);
            Log.i(TAG, "candidate " + line);
        }

        @Override
        public void onIceCandidateError(IceCandidateErrorEvent event) {
        }

        @Override
        public void onIceCandidatesRemoved(IceCandidate[] candidates) {
        }

        @Override
        public void onSelectedCandidatePairChanged(CandidatePairChangeEvent event) {
        }

        @Override
        public void onAddStream(MediaStream stream) {
        }

        @Override
        public void onRemoveStream(MediaStream stream) {
        }

        @Override
        public void onDataChannel(DataChannel channel) {
            // The viewer page creates the channel, so this is the only place it
            // appears. Whatever it carries goes to the same input records the
            // touch screen produces.
            Log.i(TAG, "input channel " + channel.label());
            int[] surface = target.webRtcSurfaceSize();
            Log.i(TAG, "input geometry surface=" + surface[0] + "x" + surface[1]
                    + " desktop=" + surface[2] + "x" + surface[3]);
            RemoteInput current = new RemoteInput(target, contentWidth(surface, width),
                    contentHeight(surface, height), turns, surface[0], surface[1]);
            input = current;
            channel.registerObserver(current);
            scheduleStats();
        }

        @Override
        public void onRenegotiationNeeded() {
        }

        @Override
        public void onAddTrack(RtpReceiver receiver, MediaStream[] streams) {
        }

        @Override
        public void onRemoveTrack(RtpReceiver receiver) {
        }

        @Override
        public void onTrack(RtpTransceiver transceiver) {
        }
    };

    private final Runnable statsTask = new Runnable() {
        @Override
        public void run() {
            if (!started)
                return;
            long[] stats = target.webRtcStats();
            long captured = stats[0];
            long skipped = stats[1];
            long errors = stats[2];
            Log.i(TAG, "tap captured=" + captured + " skipped=" + skipped
                    + " errors=" + errors + " capture=" + captureActive);
            scheduleStats();
        }
    };

    private void scheduleStats() {
        worker.removeCallbacks(statsTask);
        worker.postDelayed(statsTask, STATS_INTERVAL_MS);
    }

    /** One blocking SDP step. Each instance is used exactly once. */
    private static final class SdpStep implements SdpObserver {
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile String error;
        private volatile SessionDescription created;

        @Override
        public void onCreateSuccess(SessionDescription sdp) {
            created = sdp;
            done.countDown();
        }

        @Override
        public void onSetSuccess() {
            done.countDown();
        }

        @Override
        public void onCreateFailure(String reason) {
            error = reason;
            done.countDown();
        }

        @Override
        public void onSetFailure(String reason) {
            error = reason;
            done.countDown();
        }

        SessionDescription created() {
            return created;
        }

        void await() throws Exception {
            if (!done.await(OFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                throw new IOException("SDP step timed out");
            if (error != null)
                throw new IOException(error);
        }
    }
}
