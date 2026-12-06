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
    /** Effective frame rate: the configured value, stepped down when the
     * encode size is too large for it. */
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
    /** Host addresses advertised in the last answer: what the viewer will try. */
    private volatile java.util.List<String> candidateHosts = java.util.Collections.emptyList();
    /** Everything libwebrtc gathered, before pruning: if the viewer's subnet is
     * absent here, no media path can exist whatever the viewer does. */
    private volatile java.util.List<String> candidateHostsAll = java.util.Collections.emptyList();
    /** Address of the network the viewer reached us on; SDP host candidates are
     * rewritten to it so the browser does not try a different interface. */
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

    java.util.List<String> candidateHosts() {
        return candidateHosts;
    }

    java.util.List<String> candidateHostsAll() {
        return candidateHostsAll;
    }

    /** {width, height} of what the encoder is currently fed. */
    synchronized int[] encodeGeometry() {
        return encodeSize();
    }

    SignalingServer server() {
        return server;
    }

    synchronized void start(int port, String token) throws Exception {
        if (started)
            return;

        if (!factoryInitialized) {
            // Once per process: libwebrtc's global initialisation is not
            // reference counted, and a second call after a stop would leak.
            //
            // The field trial is what makes a multi-homed phone usable: by
            // default libwebrtc binds every ICE socket to Android's *default*
            // network, so a phone that is on Wi-Fi and also reachable on a
            // second interface (hotspot, Wi-Fi Direct, tether) only advertises
            // the first one. A viewer on the other subnet then gets an SDP with
            // no candidate it can reach -- the page loads, the media never does,
            // and nothing in the logs says why. Turning the binding off makes it
            // gather host candidates on every interface. Other trials are left
            // at their defaults.
            String fieldTrials = "WebRTC-BindUsingDefaultNetwork/Disabled/";
            PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                            .setEnableInternalTracer(false)
                            .setFieldTrials(fieldTrials)
                            .createInitializationOptions());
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

        final int[] encode = encodeSize();
        final int captureWidth = encode[0];
        final int captureHeight = encode[1];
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
        // The encode size decides the frame budget: asking for 60fps at a size
        // the phone cannot encode makes both look bad. Keep the caller's value
        // as an upper bound and step down when the picture is large.
        this.fps = Math.min(fps, (captureWidth >= 1600 || captureHeight >= 1600) ? 30 : 60);
        capturer.startCapture(captureWidth, captureHeight, this.fps);
        target.attachWebRtcSurface(surface, captureWidth, captureHeight, this.fps);

        // Same size as the capture surface, so a swap to it does not change what
        // the producer renders: only where the result is presented.
        discard = new DiscardSurface();
        discard.start(surfaceWidth(), surfaceHeight());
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

    /** The size the encoder should receive: the buffer rotated onto the screen. */
    private int surfaceWidth() {
        return (turns & 1) == 1 ? height : width;
    }

    private int surfaceHeight() {
        return (turns & 1) == 1 ? width : height;
    }

    /** Longest side handed to the encoder.
     *
     * <p>A 2640x1216 desktop at the panel rate is ~2.5x the pixels of 1080p, and
     * the phone cannot encode it fast enough: the viewer then sees stutter, not
     * detail -- it is looking at a six-inch screen. Capping the long side keeps
     * the aspect, cuts the GPU blit and the encoder load, and is invisible at
     * viewing size. Raise it if the target is a tablet or a TV.</p> */
    static final int MAX_ENCODE_LONG_SIDE = 1920;

    /** Rotated geometry, scaled to fit {@link #MAX_ENCODE_LONG_SIDE}, even-sided
     * (H.264 needs even dimensions for chroma). */
    private int[] encodeSize() {
        int w = surfaceWidth();
        int h = surfaceHeight();
        int longSide = Math.max(w, h);
        if (longSide > MAX_ENCODE_LONG_SIDE) {
            double scale = (double) MAX_ENCODE_LONG_SIDE / longSide;
            w = (int) Math.round(w * scale);
            h = (int) Math.round(h * scale);
        }
        w &= ~1;
        h &= ~1;
        return new int[]{ Math.max(2, w), Math.max(2, h) };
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
        int[] encode = encodeSize();
        capturer.updateGeometry(encode[0], encode[1]);
        target.attachWebRtcSurface(capturer.surface(), encode[0], encode[1], fps);
        RemoteInput current = input;
        if (current != null)
            current.setGeometry(width, height, turns);
        Log.i(TAG, "capture geometry now " + width + "x" + height + " turns=" + turns);
    }

    synchronized void stop() {
        if (!started)
            return;
        started = false;
        // Release the per-viewer network binding: the app is a normal Wi-Fi
        // client again once streaming stops.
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

            // The viewer may be on a network Android does not consider "Internet"
            // (a phone hotspot with no uplink is LOCAL_NETWORK). libwebrtc would
            // never gather a candidate there, so pin the process to that network
            // *before* the ICE sockets are created and rewrite the host
            // candidates to the address we actually bound to.
            ViewerNetwork.Binding binding = ViewerNetwork.bind(context, viewerHost);
            boundAddress = binding == null ? null : binding.address;

            PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(
                    Collections.<PeerConnection.IceServer>emptyList());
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
            config.candidateNetworkPolicy = PeerConnection.CandidateNetworkPolicy.LOW_COST;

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
            String rewritten = ViewerNetwork.rewriteCandidates(local.description, boundAddress);
            candidateHostsAll = SdpCandidates.hostAddresses(rewritten);
            String pruned = SdpCandidates.onlyTheViewerSubnet(rewritten, viewerHost);
            candidateHosts = SdpCandidates.hostAddresses(pruned);
            Log.i(TAG, "answered offer, " + local.description.length() + " bytes of SDP"
                    + (boundAddress != null ? " bound=" + boundAddress : "")
                    + (pruned.length() == rewritten.length() ? "" : " (pruned)"));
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
            RemoteInput current = new RemoteInput(target, width, height, turns);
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
