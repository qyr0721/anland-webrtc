#ifndef ANLAND_WEBRTC_TAP_H
#define ANLAND_WEBRTC_TAP_H

/*
 * Frame tap for the WebRTC exporter.
 *
 * The consumer already owns every frame the producer renders: it dequeues a
 * Surface buffer, hands the producer that buffer's dma-buf, and gets a
 * render-done fence back. The local display path then queues the buffer to
 * SurfaceFlinger and never looks at the pixels. This module is the second
 * reader of those same pixels: it imports the dequeued buffer as an EGLImage
 * and draws it into a Surface the WebRTC side owns, so the pixels reach an
 * encoder without a CPU copy.
 *
 * It is deliberately not a compositor and not an encoder. Whoever owns the
 * destination Surface decides what happens next; this file's only job is to
 * turn (dma-buf, rotation) into "one frame presented on that Surface".
 *
 * Threading: webrtc_tap_capture() is called from the render thread and is the
 * only place EGL is made current, so the context lives and dies on that thread.
 * Attach/detach come from Java's thread and merely swap an inert pending
 * pointer under the lock; the render thread adopts it on its next frame. That
 * keeps every EGL call on one thread without making Java wait for a frame.
 */

#include <stdbool.h>
#include <stdint.h>

#include <android/native_window.h>

/* The NDK does not declare this one; the ABI-matching layout lives in
 * anw_hidden.h, which only the implementation needs. A tag forward declaration
 * is enough for the interface and keeps that vendored header out of every
 * translation unit that touches this one. */
struct ANativeWindowBuffer;

struct webrtc_tap;

/* Create an idle tap. Returns NULL only on allocation failure. No EGL state is
 * created here: a tap nobody attached a Surface to must cost nothing. */
struct webrtc_tap *webrtc_tap_create(void);

/* Hand over the destination Surface (the WebRTC capture Surface). The window
 * reference is retained; the caller may drop its own reference afterwards.
 * Pass NULL to detach. Safe to call from any thread. */
void webrtc_tap_set_window(struct webrtc_tap *tap, ANativeWindow *window,
                           int width, int height);

/* Gate capture without tearing anything down: a connected viewer flips this on,
 * the last viewer leaving flips it off. While disabled, capture() returns
 * immediately after a lock and a flag read. */
void webrtc_tap_set_enabled(struct webrtc_tap *tap, bool enabled);
bool webrtc_tap_enabled(struct webrtc_tap *tap);

/* Capture rate ceiling. The render loop runs at the panel's rate -- 90 or
 * 120 Hz on a modern phone -- while the encoder and the link were configured
 * for something smaller, and pushing every panel frame into a full buffer queue
 * only makes eglSwapBuffers block the render thread. Frames that arrive inside
 * one interval are counted as skipped instead of presented. 0 disables the
 * gate. */
void webrtc_tap_set_max_fps(struct webrtc_tap *tap, int fps);

/* Present one frame. buffer must still be dequeued and its render fence must
 * already have signalled -- the caller owns that wait because only it knows how
 * to cancel it. rotation_turns is the same 0..3 quarter-turn count the display
 * path gives SurfaceFlinger, applied here in the shader so the stream matches
 * the screen. timestamp_ns feeds eglPresentationTimeANDROID, which is where the
 * SurfaceTexture frame timestamp comes from.
 *
 * Returns 0 when a frame was presented, 1 when it was skipped (disabled, no
 * window, unsupported buffer, EGL failure), negative on a fatal EGL error. */
int webrtc_tap_capture(struct webrtc_tap *tap, struct ANativeWindowBuffer *buffer,
                       int rotation_turns, uint64_t timestamp_ns);

/* Counters for the periodic log line. Any out pointer may be NULL. */
void webrtc_tap_stats(struct webrtc_tap *tap, uint64_t *captured, uint64_t *skipped,
                      uint64_t *errors);

/* Size of the surface frames are presented into, and of the desktop buffer
 * fitted inside it. Those are the frame a viewer receives and the space its
 * clicks have to be mapped back into. Zero before a window is attached. */
void webrtc_tap_surface_size(struct webrtc_tap *tap, int *width, int *height,
                             int *content_width, int *content_height);

/* Record a frame the caller refused to hand over (its render fence did not
 * signal in time). The tap never sees those, so it cannot count them itself. */
void webrtc_tap_note_skip(struct webrtc_tap *tap);

/* Release EGL state and the window reference. Called from any thread once
 * capture has stopped; idempotent. */
void webrtc_tap_destroy(struct webrtc_tap *tap);

#endif /* ANLAND_WEBRTC_TAP_H */
