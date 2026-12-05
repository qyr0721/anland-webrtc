package com.anland.consumer.webrtc;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.view.Surface;

import org.webrtc.CapturerObserver;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

/**
 * A capturer with no source of its own: frames are drawn into its Surface by the
 * native display tap.
 *
 * <p>libwebrtc's capturers normally drive a source (a camera, a screen capture
 * session). Here the source is anland's own frame stream, which is already the
 * exact pixels the producer rendered -- a second screen capture would be a copy
 * of a copy, and would pick up the HUD on top as well. So this class only owns
 * the handoff: {@link SurfaceTextureHelper} turns each presented buffer into a
 * {@code VideoFrame}, and this sink passes it to the observer libwebrtc handed
 * us. Everything above that line -- encoding, RTP, pacing -- is libwebrtc's.</p>
 */
final class DisplayCapturer implements VideoCapturer, VideoSink {
    private final SurfaceTextureHelper helper;
    private final Surface surface;
    private CapturerObserver observer;
    private volatile boolean disposed;
    private int width;
    private int height;

    DisplayCapturer(SurfaceTextureHelper helper, Surface surface, int width, int height) {
        this.helper = helper;
        this.surface = surface;
        this.width = width;
        this.height = height;
    }

    /** The Surface the native tap draws into. Owned by this object. */
    Surface surface() {
        return surface;
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    /**
     * Follow a geometry change (rotation, custom resolution). The caller is
     * responsible for telling native to re-attach afterwards: the EGL surface
     * is sized from the SurfaceTexture, so it has to be rebuilt, and native
     * owns that.
     */
    void updateGeometry(int width, int height) {
        if (width <= 0 || height <= 0)
            return;
        this.width = width;
        this.height = height;
        SurfaceTexture texture = helper.getSurfaceTexture();
        if (texture != null)
            texture.setDefaultBufferSize(width, height);
        helper.setTextureSize(width, height);
    }

    @Override
    public void initialize(SurfaceTextureHelper ignoredHelper, Context context,
                           CapturerObserver capturerObserver) {
        if (observer != null)
            throw new IllegalStateException("DisplayCapturer already initialized");
        observer = capturerObserver;
        // From here every buffer the tap presents becomes one VideoFrame. The
        // helper releases each frame after onFrame returns, so nothing is kept.
        helper.startListening(this);
    }

    @Override
    public void startCapture(int width, int height, int framerate) {
        // The tap's own gate is the real switch; there is nothing to start.
        CapturerObserver target = observer;
        if (target != null)
            target.onCapturerStarted(true);
    }

    @Override
    public void stopCapture() throws InterruptedException {
        CapturerObserver target = observer;
        if (target != null)
            target.onCapturerStopped();
    }

    @Override
    public void changeCaptureFormat(int width, int height, int framerate) {
        updateGeometry(width, height);
    }

    @Override
    public void dispose() {
        if (disposed)
            return;
        disposed = true;
        helper.stopListening();
        surface.release();
    }

    @Override
    public boolean isScreencast() {
        return true;
    }

    @Override
    public void onFrame(VideoFrame frame) {
        CapturerObserver target = observer;
        if (target == null || disposed)
            return;
        target.onFrameCaptured(frame);
    }
}
