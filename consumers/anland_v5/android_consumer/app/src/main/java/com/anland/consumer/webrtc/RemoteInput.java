package com.anland.consumer.webrtc;

import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.anland.consumer.Native;

import org.json.JSONObject;
import org.webrtc.DataChannel;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * The reverse half of the stream: pointer, keyboard and wheel events arriving
 * over the viewer's DataChannel, translated into the same input records the
 * on-device touch and keyboard paths already send.
 *
 * <p>Nothing here invents a new input path. anland's producer already accepts
 * {@code INPUT_TYPE_*} records from whichever consumer is attached, so a remote
 * viewer is just another producer of those records -- the same reason crosvm's
 * WebRTC page can drive a VM through its DataChannel instead of a second
 * protocol.</p>
 *
 * <p>Coordinates arrive normalised (0..1) against the video frame, because the
 * viewer's own canvas size is none of the desktop's business; they are scaled to
 * the current frame here. All calls run on one worker thread so a burst of
 * move events cannot interleave with a button press.</p>
 */
final class RemoteInput implements DataChannel.Observer {
    private static final String TAG = "AnlandWebRtcInput";
    /** Matches ImmersiveMode's wheel step: one notch is 10 axis units. */
    private static final float WHEEL_STEP = 10f;
    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;

    private final Native target;
    private final HandlerThread thread;
    private final Handler handler;
    private volatile int frameWidth;
    private volatile int frameHeight;
    private volatile int turns;
    /* The surface the viewer's frame is. The desktop is fitted inside it, so
     * the frame carries letterbox bars and a click on the desktop's left edge
     * arrives at the frame's left edge -- a whole bar's width away from where
     * the user aimed. Zero until capture reports a size, in which case the
     * mapping stays the old, bar-less one. */
    private volatile int surfaceWidth;
    private volatile int surfaceHeight;
    private volatile boolean closed;

    RemoteInput(Native target, int frameWidth, int frameHeight, int turns,
                int surfaceWidth, int surfaceHeight) {
        this.target = target;
        this.frameWidth = frameWidth;
        this.frameHeight = frameHeight;
        this.turns = turns & 3;
        this.surfaceWidth = surfaceWidth;
        this.surfaceHeight = surfaceHeight;
        thread = new HandlerThread("anland-rtc-input");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    void setGeometry(int width, int height, int turns, int surfaceWidth, int surfaceHeight) {
        if (width > 0 && height > 0) {
            frameWidth = width;
            frameHeight = height;
            this.turns = turns & 3;
            this.surfaceWidth = surfaceWidth;
            this.surfaceHeight = surfaceHeight;
        }
    }

    void close() {
        closed = true;
        thread.quitSafely();
    }

    @Override
    public void onBufferedAmountChange(long previousAmount) {
    }

    @Override
    public void onStateChange() {
    }

    @Override
    public void onMessage(DataChannel.Buffer buffer) {
        if (closed || buffer == null)
            return;
        // Text protocol on purpose: the viewer page is the only peer, and a
        // few bytes per event is cheaper than a binary layout nobody can debug
        // in devtools.
        ByteBuffer data = buffer.data;
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        String text = new String(bytes, StandardCharsets.UTF_8);
        for (String line : text.split("\n")) {
            if (!line.isEmpty())
                dispatch(line);
        }
    }

    private void dispatch(String line) {
        final JSONObject event;
        try {
            event = new JSONObject(line);
        } catch (Exception e) {
            Log.w(TAG, "unparseable input: " + line);
            return;
        }
        handler.post(new Runnable() {
            @Override
            public void run() {
                apply(event);
            }
        });
    }

    private void apply(JSONObject event) {
        if (closed)
            return;
        // A viewer can open its channel before the first frame has been
        // presented, and until then the tap has no geometry to report -- the
        // constructor's copy would be zeros and every click would miss. Ask
        // again on the first event that arrives, and stop asking once it
        // answers.
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            int[] surface = target.webRtcSurfaceSize();
            if (surface.length >= 4 && surface[0] > 0 && surface[1] > 0) {
                surfaceWidth = surface[0];
                surfaceHeight = surface[1];
                if (surface[2] > 0 && surface[3] > 0) {
                    frameWidth = surface[2];
                    frameHeight = surface[3];
                }
            }
        }
        String type = event.optString("t");
        try {
            if ("touch".equals(type)) {
                // a: 0 down, 1 up, 2 move -- the same action codes the touch
                // ledger uses for on-device fingers.
                int action = event.optInt("a", 2);
                int id = event.optInt("id", 0);
                float[] point = toBuffer(event.optDouble("x", 0), event.optDouble("y", 0));
                // Moves arrive by the hundred; presses are rare and are the only
                // ones where "did the click land where I aimed" is answerable
                // from a log line.
                if (action != 2)
                    Log.i(TAG, "touch a=" + action + " -> " + Math.round(point[0]) + ","
                            + Math.round(point[1]) + " of " + bufferWidth() + "x" + bufferHeight());
                target.sendTouch(action, point[0], point[1], id);
                target.sendTouchFrame();
            } else if ("wheel".equals(type)) {
                double dy = event.optDouble("dy", 0);
                double dx = event.optDouble("dx", 0);
                if (dy != 0)
                    target.sendMouseScroll(0, (float) (dy * WHEEL_STEP));
                if (dx != 0)
                    target.sendMouseScroll(1, (float) (dx * WHEEL_STEP));
            } else if ("btn".equals(type)) {
                int button = event.optInt("b", BTN_LEFT);
                if (button != BTN_LEFT && button != BTN_RIGHT && button != BTN_MIDDLE)
                    button = BTN_LEFT;
                target.sendMouseButton(button, event.optInt("p", 0) != 0);
            } else if ("key".equals(type)) {
                // evdev codes, straight from the browser's KeyboardEvent.code
                // table in the viewer page: the producer feeds them to libinput,
                // which expects exactly that space.
                int keycode = event.optInt("k", 0);
                if (keycode > 0 && keycode < 0x300)
                    target.sendKey(event.optInt("a", 0) != 0 ? 1 : 0, keycode);
            } else if ("text".equals(type)) {
                String text = event.optString("s", "");
                if (!text.isEmpty())
                    target.sendTextInput(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "input failed: " + e.getMessage());
        }
    }

    /**
     * Viewer coordinates to desktop coordinates.
     *
     * <p>Two conversions, in this order. First undo the letterbox: the frame the
     * viewer sees is the capture surface, and the desktop is fitted inside it,
     * so the frame's edges are bars and the desktop's edges are inset -- a
     * click at the frame's left edge has to become the desktop's left edge, not
     * a point 13% into it. Then undo the rotation: the fit was computed on the
     * rotated desktop, the producer wants unrotated pixels.</p>
     */
    private float[] toBuffer(double nx, double ny) {
        double x = Math.max(0.0, Math.min(1.0, nx));
        double y = Math.max(0.0, Math.min(1.0, ny));
        // frameWidth/Height are the desktop as the blit fitted it (rotated);
        // surfaceWidth/Height are the surface it was fitted into.
        int sw = surfaceWidth;
        int sh = surfaceHeight;
        if (sw > 0 && sh > 0 && frameWidth > 0 && frameHeight > 0) {
            double fitW = sw;
            double fitH = sh;
            if ((long) sw * frameHeight <= (long) sh * frameWidth) {
                fitH = (double) sw * frameHeight / frameWidth;
            } else {
                fitW = (double) sh * frameWidth / frameHeight;
            }
            if (fitW > 0 && fitH > 0) {
                double offsetX = (sw - fitW) / 2.0;
                double offsetY = (sh - fitH) / 2.0;
                x = (x * sw - offsetX) / fitW;
                y = (y * sh - offsetY) / fitH;
                x = Math.max(0.0, Math.min(1.0, x));
                y = Math.max(0.0, Math.min(1.0, y));
            }
        }
        switch (turns) {
            case 1: {
                double bx = y;
                double by = 1.0 - x;
                x = bx;
                y = by;
                break;
            }
            case 2:
                x = 1.0 - x;
                y = 1.0 - y;
                break;
            case 3: {
                double bx = 1.0 - y;
                double by = x;
                x = bx;
                y = by;
                break;
            }
            default:
                break;
        }
        int bufferWidth = (turns & 1) == 1 ? frameHeight : frameWidth;
        int bufferHeight = (turns & 1) == 1 ? frameWidth : frameHeight;
        return new float[]{(float) (x * bufferWidth), (float) (y * bufferHeight)};
    }

    /** Desktop pixels, unrotated: the space the producer reads input in. */    private int bufferWidth() {
        return (turns & 1) == 1 ? frameHeight : frameWidth;
    }

    private int bufferHeight() {
        return (turns & 1) == 1 ? frameWidth : frameHeight;
    }
}
