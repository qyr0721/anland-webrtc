package com.anland.consumer.webrtc;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A Surface that accepts frames and throws them away.
 *
 * <p>When the app is backgrounded its SurfaceView is destroyed, and the display
 * pipeline has nowhere to present to. Tearing the pipeline down would stop the
 * producer and with it the only thing the WebRTC tap reads. Pointing it at this
 * surface instead keeps everything running at full size: the producer still
 * renders, the fences still come back, the tap still captures -- only the
 * destination of the presentation changes.</p>
 *
 * <p>A SurfaceTexture is a BufferQueue consumer, so somebody has to call
 * {@link SurfaceTexture#updateTexImage()} or the queue fills up and the producer
 * blocks after three frames. That is all this class does, on its own thread with
 * its own EGL context (updateTexImage needs one). Deliberately not built on
 * libwebrtc's SurfaceTextureHelper: that one runs its own capture pipeline, and
 * handing it a discard role crashed its thread the moment the swap happened.</p>
 */
final class DiscardSurface {
    private static final String TAG = "AnlandRtcSink";

    private HandlerThread thread;
    private Handler handler;
    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface surface;

    /** Create the consumer and hand back the Surface to present into. Returns
     * null if EGL could not be set up, which simply means the caller keeps its
     * old behaviour (the pipeline stops in the background). */
    Surface start(int width, int height) {        thread = new HandlerThread("anland-discard");
        thread.start();
        handler = new Handler(thread.getLooper());
        final CountDownLatch ready = new CountDownLatch(1);
        handler.post(new Runnable() {
            @Override public void run() {
                try {
                    init(width, height);
                } catch (Exception e) {
                    Log.w(TAG, "could not build the discard surface: " + e.getMessage());
                } finally {
                    ready.countDown();
                }
            }
        });
        try {
            if (!ready.await(3, TimeUnit.SECONDS))
                Log.w(TAG, "discard surface setup timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return surface;
    }

    /** The Surface to present into, or null before {@link #start} succeeded. */
    Surface surface() {
        return surface;
    }

    private void init(int width, int height) {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (dpy == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(dpy, version, 0, version, 1))
            throw new IllegalStateException("eglInitialize failed");
        int[] configAttribs = {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(dpy, configAttribs, 0, configs, 0, 1, count, 0) || count[0] <= 0)
            throw new IllegalStateException("no EGL config");
        ctx = EGL14.eglCreateContext(dpy, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        pbuffer = EGL14.eglCreatePbufferSurface(dpy, configs[0],
                new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        if (!EGL14.eglMakeCurrent(dpy, pbuffer, pbuffer, ctx))
            throw new IllegalStateException("eglMakeCurrent failed");

        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, names[0]);
        texture = new SurfaceTexture(names[0]);
        texture.setDefaultBufferSize(width, height);
        texture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override public void onFrameAvailable(SurfaceTexture st) {
                // updateTexImage must run on the thread that owns the context.
                Handler h = handler;
                if (h != null)
                    h.post(DiscardSurface.this::drain);
            }
        });
        surface = new Surface(texture);
        Log.i(TAG, "discard surface ready " + width + "x" + height);
    }

    private void drain() {
        SurfaceTexture st = texture;
        if (st == null)
            return;
        try {
            st.updateTexImage();
        } catch (Exception e) {
            Log.w(TAG, "updateTexImage: " + e.getMessage());
        }
    }

    void stop() {
        Surface s = surface;
        surface = null;
        if (s != null)
            s.release();
        SurfaceTexture st = texture;
        texture = null;
        if (st != null)
            st.release();
        Handler h = handler;
        handler = null;
        if (h != null)
            h.post(new Runnable() {
                @Override public void run() {
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT);
                    if (pbuffer != EGL14.EGL_NO_SURFACE)
                        EGL14.eglDestroySurface(dpy, pbuffer);
                    if (ctx != EGL14.EGL_NO_CONTEXT)
                        EGL14.eglDestroyContext(dpy, ctx);
                    if (dpy != EGL14.EGL_NO_DISPLAY)
                        EGL14.eglTerminate(dpy);
                }
            });
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
    }
}
