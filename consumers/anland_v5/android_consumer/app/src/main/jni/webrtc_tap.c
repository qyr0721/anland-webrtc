#define _GNU_SOURCE
#include "webrtc_tap.h"

/* The dma-buf fields (width/height/format/handle) come from the vendored AOSP
 * layout: the NDK keeps ANativeWindowBuffer opaque. */
#include "anw_hidden.h"

#include <android/log.h>
#include <android/native_window.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <errno.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define TAG "AnlandWebRtcTap"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

/*
 * Only 8-bit RGBA surfaces are tapped. A 10-bit (RGBA_1010102) or FP16 surface
 * is what HDR produces, and its pixels cannot be sampled as plain RGBA without
 * a tone map -- feeding them to an SDR encoder would either fail on import or
 * stream visibly wrong colours. Skipping is the honest answer; the periodic log
 * says how many frames went that way, and the docs tell users to stream with
 * HDR off.
 */
#define TAP_FORMAT_RGBA_8888 1
#define TAP_FORMAT_RGBX_8888 2

/* The tap's own vertex layout: a quad in clip space plus matching texture
 * coordinates. Two triangles, six vertices, never changes. */
static const GLfloat QUAD_VERTICES[] = {
    -1.0f, -1.0f, 0.0f, 1.0f,
     1.0f, -1.0f, 1.0f, 1.0f,
    -1.0f,  1.0f, 0.0f, 0.0f,
     1.0f,  1.0f, 1.0f, 0.0f,
};

static const char *VERTEX_SHADER =
    "attribute vec2 aPos;\n"
    "attribute vec2 aTex;\n"
    "uniform mat2 uRot;\n"
    "uniform vec2 uOff;\n"
    "varying vec2 vTex;\n"
    "void main() {\n"
    "    vTex = uRot * aTex + uOff;\n"
    "    gl_Position = vec4(aPos, 0.0, 1.0);\n"
    "}\n";

/* samplerExternalOES, not sampler2D: the frame arrives as an EGLImage over a
 * dma-buf, which is the external-texture path every Android GPU driver
 * implements for Surface buffers. */
static const char *FRAGMENT_SHADER =
    "#extension GL_OES_EGL_image_external : require\n"
    "precision mediump float;\n"
    "uniform samplerExternalOES uTex;\n"
    "varying vec2 vTex;\n"
    "void main() {\n"
    "    gl_FragColor = texture2D(uTex, vTex);\n"
    "}\n";

/* Extension entry points. eglGetProcAddress for the EGL 1.5/ANDROID bits (the
 * NDK's EGL headers expose the typedefs, not the symbols) and for the GL
 * external-image upload, which is an extension with no link-time symbol. */
static PFNEGLCREATEIMAGEKHRPROC p_eglCreateImageKHR;
static PFNEGLDESTROYIMAGEKHRPROC p_eglDestroyImageKHR;
static PFNEGLPRESENTATIONTIMEANDROIDPROC p_eglPresentationTimeANDROID;
static PFNGLEGLIMAGETARGETTEXTURE2DOESPROC p_glEGLImageTargetTexture2DOES;

struct webrtc_tap {
    pthread_mutex_t lock;

    /* Pending attach from Java's thread; adopted by the render thread. */
    ANativeWindow *pending_window; /* reference held */
    int pending_width;
    int pending_height;

    /* Adopted, render-thread-owned state. */
    ANativeWindow *window; /* reference held */
    bool enabled;
    bool dirty; /* pending_* changed since the last capture */

    EGLDisplay dpy;
    EGLContext ctx;
    EGLConfig config;
    EGLSurface surface;
    bool egl_ready;
    int surface_w;
    int surface_h;
    /* The rotated size of the last buffer the geometry check rejected, so the
     * periodic line can say what the producer is actually sending. */
    int last_src_w;
    int last_src_h;

    GLuint program;
    GLuint tex;
    GLint u_rot;
    GLint u_off;
    GLint u_tex;

    uint64_t captured;
    uint64_t skipped;
    uint64_t errors;
    /* Why frames were dropped, one counter per branch. A single "skipped" total
     * cannot tell "the producer never gave us a fence" apart from "we never got
     * a Surface to draw into", and those have opposite fixes. */
    uint64_t skip_no_window;
    uint64_t skip_format;
    uint64_t skip_fence;
    uint64_t skip_geometry;
    /* Pacing gate: the render loop's rate is the panel's, not the stream's. */
    uint32_t max_fps;
    uint64_t last_present_ns;
    bool format_warned;
    bool import_warned;
    bool geometry_warned;
};

/* Quarter-turn texture-coordinate transform, in the same convention as
 * ANativeWindow_setBuffersTransform's ROT_90 (clockwise on scanout). Turning
 * the sampled image clockwise means reading (y, 1-x), which is a mat2 plus a
 * constant, so both go to the shader as uniforms instead of a branch. */
static void turn_transform(int turns, GLfloat rot[4], GLfloat off[2])
{
    /* A negative count is the display path's "no transform" (it skips
     * setBuffersTransform entirely), and -1 & 3 would wrap to 3. */
    if (turns < 0)
        turns = 0;
    switch (turns & 3) {
    case 1:
        rot[0] = 0.0f; rot[1] = -1.0f; rot[2] = 1.0f; rot[3] = 0.0f;
        off[0] = 0.0f; off[1] = 1.0f;
        break;
    case 2:
        rot[0] = -1.0f; rot[1] = 0.0f; rot[2] = 0.0f; rot[3] = -1.0f;
        off[0] = 1.0f; off[1] = 1.0f;
        break;
    case 3:
        rot[0] = 0.0f; rot[1] = 1.0f; rot[2] = -1.0f; rot[3] = 0.0f;
        off[0] = 1.0f; off[1] = 0.0f;
        break;
    default:
        rot[0] = 1.0f; rot[1] = 0.0f; rot[2] = 0.0f; rot[3] = 1.0f;
        off[0] = 0.0f; off[1] = 0.0f;
        break;
    }
}

/* Load a program and fail loudly with the driver's own reason; a silent black
 * stream is much harder to diagnose than a log line. */
static GLuint build_program(const char *vs_src, const char *fs_src)
{
    GLuint vs = glCreateShader(GL_VERTEX_SHADER);
    GLuint fs = glCreateShader(GL_FRAGMENT_SHADER);
    GLuint program = 0;
    if (!vs || !fs)
        return 0;

    glShaderSource(vs, 1, &vs_src, NULL);
    glCompileShader(vs);
    glShaderSource(fs, 1, &fs_src, NULL);
    glCompileShader(fs);

    GLint ok = 0;
    char log[512];
    glGetShaderiv(vs, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        glGetShaderInfoLog(vs, sizeof(log), NULL, log);
        LOGE("vertex shader: %s", log);
        goto out;
    }
    glGetShaderiv(fs, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        glGetShaderInfoLog(fs, sizeof(log), NULL, log);
        LOGE("fragment shader: %s", log);
        goto out;
    }

    program = glCreateProgram();
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glBindAttribLocation(program, 0, "aPos");
    glBindAttribLocation(program, 1, "aTex");
    glLinkProgram(program);
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    if (!ok) {
        glGetProgramInfoLog(program, sizeof(log), NULL, log);
        LOGE("program link: %s", log);
        glDeleteProgram(program);
        program = 0;
    }

out:
    glDeleteShader(vs);
    glDeleteShader(fs);
    return program;
}

static void teardown_surface(struct webrtc_tap *tap)
{
    if (tap->surface != EGL_NO_SURFACE) {
        if (tap->dpy != EGL_NO_DISPLAY) {
            eglMakeCurrent(tap->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            eglDestroySurface(tap->dpy, tap->surface);
        }
        tap->surface = EGL_NO_SURFACE;
    }
    if (tap->window) {
        ANativeWindow_release(tap->window);
        tap->window = NULL;
    }
    tap->egl_ready = false;
    tap->surface_w = 0;
    tap->surface_h = 0;
}

static void teardown_egl(struct webrtc_tap *tap)
{
    teardown_surface(tap);
    /* No glDeleteTextures/glDeleteProgram here: GL objects belong to the
     * context, destroying it frees them, and deleting them would need the
     * context current -- which it is not on the thread that tears down (the
     * render thread has already stopped by then). */
    tap->program = 0;
    tap->tex = 0;
    tap->u_rot = -1;
    tap->u_off = -1;
    tap->u_tex = -1;
    if (tap->ctx != EGL_NO_CONTEXT) {
        eglDestroyContext(tap->dpy, tap->ctx);
        tap->ctx = EGL_NO_CONTEXT;
    }
    if (tap->dpy != EGL_NO_DISPLAY) {
        eglTerminate(tap->dpy);
        tap->dpy = EGL_NO_DISPLAY;
    }
}

/* Display, config and context: everything that can be created without a
 * current context. Called on the render thread with the lock held. */
static bool ensure_egl(struct webrtc_tap *tap)
{
    if (tap->dpy == EGL_NO_DISPLAY) {
        p_eglCreateImageKHR = (PFNEGLCREATEIMAGEKHRPROC)eglGetProcAddress("eglCreateImageKHR");
        p_eglDestroyImageKHR = (PFNEGLDESTROYIMAGEKHRPROC)eglGetProcAddress("eglDestroyImageKHR");
        p_eglPresentationTimeANDROID =
            (PFNEGLPRESENTATIONTIMEANDROIDPROC)eglGetProcAddress("eglPresentationTimeANDROID");
        p_glEGLImageTargetTexture2DOES =
            (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)eglGetProcAddress("glEGLImageTargetTexture2DOES");
        if (!p_eglCreateImageKHR || !p_eglDestroyImageKHR || !p_glEGLImageTargetTexture2DOES) {
            LOGE("required EGL/GL image extensions are missing on this driver");
            return false;
        }

        tap->dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (tap->dpy == EGL_NO_DISPLAY || !eglInitialize(tap->dpy, NULL, NULL)) {
            LOGE("eglInitialize failed");
            tap->dpy = EGL_NO_DISPLAY;
            return false;
        }

        const EGLint cfg_attrs[] = {
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_NONE,
        };
        EGLint num = 0;
        if (!eglChooseConfig(tap->dpy, cfg_attrs, &tap->config, 1, &num) || num < 1) {
            LOGE("no EGL config with an RGB888 window surface");
            teardown_egl(tap);
            return false;
        }

        const EGLint ctx_attrs[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
        tap->ctx = eglCreateContext(tap->dpy, tap->config, EGL_NO_CONTEXT, ctx_attrs);
        if (tap->ctx == EGL_NO_CONTEXT) {
            LOGE("eglCreateContext failed");
            teardown_egl(tap);
            return false;
        }
    }
    return true;
}

/* Program and texture need this thread's context to be current, so they are
 * created after eglMakeCurrent rather than with the rest of the EGL state. */
static bool ensure_objects(struct webrtc_tap *tap)
{
    if (!tap->program) {
        tap->program = build_program(VERTEX_SHADER, FRAGMENT_SHADER);
        if (!tap->program)
            return false;
        tap->u_rot = glGetUniformLocation(tap->program, "uRot");
        tap->u_off = glGetUniformLocation(tap->program, "uOff");
        tap->u_tex = glGetUniformLocation(tap->program, "uTex");
    }
    if (!tap->tex) {
        glGenTextures(1, &tap->tex);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, tap->tex);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    return true;
}

/* Adopt a pending window, and rebuild the EGL surface when its size moved.
 * Called on the render thread with the lock held. */
static bool ensure_surface(struct webrtc_tap *tap)
{
    if (tap->dirty) {
        teardown_surface(tap);
        /* Ownership moves from pending to adopted: the reference taken by
         * webrtc_tap_set_window() is the one the EGL surface now uses, so no
         * second acquire and no unmatched release later. */
        tap->window = tap->pending_window;
        tap->pending_window = NULL;
        tap->surface_w = tap->pending_width;
        tap->surface_h = tap->pending_height;
        tap->dirty = false;
        LOGI("capture target %dx%d", tap->surface_w, tap->surface_h);
    }
    if (!tap->window)
        return false;
    if (tap->surface != EGL_NO_SURFACE && tap->egl_ready) {
        /* EGL contexts are per-thread. The pipeline can be restarted (the window
         * going away and coming back) and that start is a new render thread, so
         * the context has to be made current again on whichever thread is
         * presenting -- otherwise glDraw and eglSwapBuffers fail on every frame
         * while the counters stay otherwise clean. */
        if (eglGetCurrentContext() != tap->ctx &&
            !eglMakeCurrent(tap->dpy, tap->surface, tap->surface, tap->ctx)) {
            LOGE("eglMakeCurrent on the render thread failed: 0x%x", eglGetError());
            teardown_surface(tap);
            return false;
        }
        return true;
    }

    if (!ensure_egl(tap))
        return false;

    /* The capture Surface is a SurfaceTexture consumer, so its buffer size is
     * whatever the producer asks for -- which is the default buffer size set on
     * the SurfaceTexture side. Creating the window surface here adopts it. */
    tap->surface = eglCreateWindowSurface(tap->dpy, tap->config,
                                          (EGLNativeWindowType)tap->window, NULL);
    if (tap->surface == EGL_NO_SURFACE) {
        LOGE("eglCreateWindowSurface failed: 0x%x", eglGetError());
        return false;
    }
    if (!eglMakeCurrent(tap->dpy, tap->surface, tap->surface, tap->ctx)) {
        LOGE("eglMakeCurrent failed: 0x%x", eglGetError());
        teardown_surface(tap);
        return false;
    }
    if (!ensure_objects(tap)) {
        LOGE("could not build the blit program");
        teardown_egl(tap);
        return false;
    }

    EGLint w = 0, h = 0;
    eglQuerySurface(tap->dpy, tap->surface, EGL_WIDTH, &w);
    eglQuerySurface(tap->dpy, tap->surface, EGL_HEIGHT, &h);
    if (w > 0 && h > 0) {
        tap->surface_w = w;
        tap->surface_h = h;
    }
    glViewport(0, 0, tap->surface_w, tap->surface_h);
    tap->egl_ready = true;
    LOGI("capture surface ready %dx%d", tap->surface_w, tap->surface_h);
    return true;
}

struct webrtc_tap *webrtc_tap_create(void)
{
    struct webrtc_tap *tap = calloc(1, sizeof(*tap));
    if (!tap)
        return NULL;
    pthread_mutex_init(&tap->lock, NULL);
    tap->dpy = EGL_NO_DISPLAY;
    tap->ctx = EGL_NO_CONTEXT;
    tap->surface = EGL_NO_SURFACE;
    tap->u_rot = -1;
    tap->u_off = -1;
    tap->u_tex = -1;
    return tap;
}

void webrtc_tap_set_window(struct webrtc_tap *tap, ANativeWindow *window,
                           int width, int height)
{
    if (!tap)
        return;
    pthread_mutex_lock(&tap->lock);
    if (tap->pending_window) {
        ANativeWindow_release(tap->pending_window);
        tap->pending_window = NULL;
    }
    if (window) {
        /* ANativeWindow_acquire() returns void: take the reference, then keep
         * the pointer ourselves. The caller's reference stays theirs. */
        ANativeWindow_acquire(window);
        tap->pending_window = window;
        tap->pending_width = width;
        tap->pending_height = height;
    }
    tap->dirty = true;
    pthread_mutex_unlock(&tap->lock);
}

void webrtc_tap_set_enabled(struct webrtc_tap *tap, bool enabled)
{
    if (!tap)
        return;
    pthread_mutex_lock(&tap->lock);
    tap->enabled = enabled;
    pthread_mutex_unlock(&tap->lock);
}

bool webrtc_tap_enabled(struct webrtc_tap *tap)
{
    if (!tap)
        return false;
    pthread_mutex_lock(&tap->lock);
    bool enabled = tap->enabled;
    pthread_mutex_unlock(&tap->lock);
    return enabled;
}

void webrtc_tap_set_max_fps(struct webrtc_tap *tap, int fps)
{
    if (!tap)
        return;
    pthread_mutex_lock(&tap->lock);
    tap->max_fps = fps > 0 ? (uint32_t)fps : 0;
    pthread_mutex_unlock(&tap->lock);
}

/* Monotonic nanoseconds. CLOCK_MONOTONIC is the timebase eglPresentationTimeANDROID
 * and SurfaceTexture both use, so the same clock serves pacing and timestamps. */
static uint64_t tap_now_ns(void)
{
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0)
        return 0;
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

/* One diagnostic line per 120 dropped frames: which branch is eating them, and
 * what the tap actually holds right now. Called with the lock held. */
static void log_skip_reasons_locked(struct webrtc_tap *tap)
{
    if (tap->skipped == 0 || tap->skipped % 120 != 0)
        return;
    LOGI("skips=%llu no_window=%llu format=%llu import=%llu fence=%llu geometry=%llu "
         "window=%d surface=%d egl_ready=%d enabled=%d src=%dx%d surface_size=%dx%d",
         (unsigned long long)tap->skipped,
         (unsigned long long)tap->skip_no_window,
         (unsigned long long)tap->skip_format,
         (unsigned long long)tap->errors,
         (unsigned long long)tap->skip_fence,
         (unsigned long long)tap->skip_geometry,
         tap->window != NULL, tap->surface != EGL_NO_SURFACE,
         (int)tap->egl_ready, (int)tap->enabled,
         tap->last_src_w, tap->last_src_h, tap->surface_w, tap->surface_h);
}

int webrtc_tap_capture(struct webrtc_tap *tap, struct ANativeWindowBuffer *buffer,
                       int rotation_turns, uint64_t timestamp_ns)
{
    if (!tap || !buffer)
        return 1;

    pthread_mutex_lock(&tap->lock);
    if (!tap->enabled) {
        pthread_mutex_unlock(&tap->lock);
        return 1;
    }

    const uint64_t now_ns = tap_now_ns();
    if (tap->max_fps && tap->last_present_ns &&
        now_ns >= tap->last_present_ns &&
        now_ns - tap->last_present_ns < 1000000000ULL / tap->max_fps) {
        /* Too soon: the panel is faster than the stream was configured for.
         * Deliberately not counted as a skip -- on a 120 Hz panel this is the
         * normal case half the time, and counting it would make the counter
         * useless for spotting real losses. */
        pthread_mutex_unlock(&tap->lock);
        return 1;
    }

    if ((int)buffer->format != TAP_FORMAT_RGBA_8888 &&
        (int)buffer->format != TAP_FORMAT_RGBX_8888) {
        tap->skipped++;
        tap->skip_format++;
        bool warn = !tap->format_warned;
        tap->format_warned = true;
        log_skip_reasons_locked(tap);
        pthread_mutex_unlock(&tap->lock);
        if (warn)
            LOGW("buffer format %d is not 8-bit RGBA; streaming it would need a tone map",
                 (int)buffer->format);
        return 1;
    }

    if (!ensure_surface(tap)) {
        tap->skipped++;
        tap->skip_no_window++;
        log_skip_reasons_locked(tap);
        pthread_mutex_unlock(&tap->lock);
        return 1;
    }

    /* The buffer's shape is not the surface's shape, and it is not supposed to
     * be: the surface is sized from the window (2640x1216 view, streamed at
     * 1920x884) while the buffer is the desktop's own resolution (1920x1200).
     * The blit therefore fits instead of fills -- see the viewport below -- so
     * a difference in shape is normal and must not hold the frame. Only a
     * degenerate buffer is worth dropping. */
    int expected_w = (rotation_turns & 1) ? buffer->height : buffer->width;
    int expected_h = (rotation_turns & 1) ? buffer->width : buffer->height;
    tap->last_src_w = expected_w;
    tap->last_src_h = expected_h;
    if (expected_w <= 0 || expected_h <= 0) {
        tap->skipped++;
        tap->skip_geometry++;
        log_skip_reasons_locked(tap);
        pthread_mutex_unlock(&tap->lock);
        return 1;
    }

    /* The dma-buf is already the consumer's; importing it costs no copy, and the
     * image is destroyed as soon as the draw is queued. */
    /* No attribute list: EGLImageKHR attributes only mean something for the
     * EGL_GL_TEXTURE_* targets, and a native buffer import must pass NULL. */
    EGLImageKHR image = p_eglCreateImageKHR(tap->dpy, EGL_NO_CONTEXT,
                                            EGL_NATIVE_BUFFER_ANDROID,
                                            (EGLClientBuffer)buffer, NULL);
    if (image == EGL_NO_IMAGE_KHR) {
        tap->skipped++;
        tap->errors++;
        bool warn = !tap->import_warned;
        tap->import_warned = true;
        pthread_mutex_unlock(&tap->lock);
        if (warn)
            LOGW("eglCreateImageKHR on the frame dma-buf failed (0x%x); driver cannot import it",
                 eglGetError());
        return 1;
    }

    glBindTexture(GL_TEXTURE_EXTERNAL_OES, tap->tex);
    p_glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, (GLeglImageOES)image);
    p_eglDestroyImageKHR(tap->dpy, image);

    GLfloat rot[4], off[2];
    turn_transform(rotation_turns, rot, off);

    /* Fit the buffer inside the surface and centre it. A full-surface viewport
     * stretches, and 1920x1200 into 1920x884 is a 26% vertical squash that a
     * viewer reads as "the fonts are wrong" long before they can name it. The
     * bars are the same bars the phone shows, because the app letterboxes the
     * desktop into the window for the same reason. */
    int vp_w = tap->surface_w;
    int vp_h = tap->surface_h;
    if (vp_w > 0 && vp_h > 0) {
        if ((long long)vp_w * expected_h <= (long long)vp_h * expected_w) {
            /* Bounded by the width: bars above and below. */
            vp_h = (int)((long long)vp_w * expected_h / expected_w);
        } else {
            /* Bounded by the height: bars left and right. */
            vp_w = (int)((long long)vp_h * expected_w / expected_h);
        }
        if (vp_w < 1) vp_w = 1;
        if (vp_h < 1) vp_h = 1;
    }
    glViewport((tap->surface_w - vp_w) / 2, (tap->surface_h - vp_h) / 2, vp_w, vp_h);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    glUseProgram(tap->program);
    glUniformMatrix2fv(tap->u_rot, 1, GL_FALSE, rot);
    glUniform2fv(tap->u_off, 1, off);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, tap->tex);
    glUniform1i(tap->u_tex, 0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat),
                         (const void *)&QUAD_VERTICES[0]);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat),
                         (const void *)&QUAD_VERTICES[2]);
    glEnableVertexAttribArray(1);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

    /* The timestamp is what the SurfaceTexture hands the encoder; without it the
     * encoder sees frames arriving "now" and its pacing is meaningless. */
    if (p_eglPresentationTimeANDROID && timestamp_ns)
        p_eglPresentationTimeANDROID(tap->dpy, tap->surface, (int64_t)timestamp_ns);

    if (!eglSwapBuffers(tap->dpy, tap->surface)) {
        tap->errors++;
        pthread_mutex_unlock(&tap->lock);
        return -1;
    }

    tap->captured++;
    tap->last_present_ns = now_ns;
    pthread_mutex_unlock(&tap->lock);
    return 0;
}

void webrtc_tap_stats(struct webrtc_tap *tap, uint64_t *captured, uint64_t *skipped,
                      uint64_t *errors)
{
    if (!tap)
        return;
    pthread_mutex_lock(&tap->lock);
    if (captured)
        *captured = tap->captured;
    if (skipped)
        *skipped = tap->skipped;
    if (errors)
        *errors = tap->errors;
    pthread_mutex_unlock(&tap->lock);
}

/* The surface the tap actually presents into, plus the desktop buffer it fits
 * inside. Neither is the size the exporter asked for -- the window is the
 * view's aspect and the producer renders at the desktop's own mode -- and the
 * blit fits one inside the other, which means the frame a viewer sees has
 * letterbox bars. Input mapping has to undo exactly that fit, and this is the
 * only copy of those numbers that cannot drift away from what the shader did.
 * The buffer dims are the rotated ones, the same orientation the fit used. */
void webrtc_tap_surface_size(struct webrtc_tap *tap, int *width, int *height,
                             int *content_width, int *content_height)
{
    if (!tap)
        return;
    pthread_mutex_lock(&tap->lock);
    if (width)
        *width = tap->surface_w;
    if (height)
        *height = tap->surface_h;
    if (content_width)
        *content_width = tap->last_src_w;
    if (content_height)
        *content_height = tap->last_src_h;
    pthread_mutex_unlock(&tap->lock);
}

void webrtc_tap_note_skip(struct webrtc_tap *tap)
{
    if (!tap)
        return;
    pthread_mutex_lock(&tap->lock);
    tap->skipped++;
    tap->skip_fence++;
    log_skip_reasons_locked(tap);
    pthread_mutex_unlock(&tap->lock);
}

void webrtc_tap_destroy(struct webrtc_tap *tap)
{
    if (!tap)
        return;
    pthread_mutex_lock(&tap->lock);
    tap->enabled = false;
    if (tap->pending_window) {
        ANativeWindow_release(tap->pending_window);
        tap->pending_window = NULL;
    }
    teardown_egl(tap);
    pthread_mutex_unlock(&tap->lock);
    pthread_mutex_destroy(&tap->lock);
    free(tap);
}
