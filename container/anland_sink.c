/* anland_sink — headless anland consumer for a Linux container.
 *
 * The Android app is a consumer because SurfaceFlinger hands it dma-bufs. In a
 * container there is no SurfaceFlinger, but the consumer side of the anland
 * contract is independent of Surface: the consumer allocates the dma-bufs, hands
 * the fds to the producer via push_dmabufs(), and the producer (KWin) renders
 * into them. So we allocate from /dev/dma_heap/system, keep them mmap'd, and read
 * the pixels ourselves -- no EGL, no gralloc, no SurfaceFlinger.
 *
 * Frame path: select_dmabuf(idx) -> wait_render_done() -> (wait fence) ->
 *             mmap read -> RGBA8888 -> I420 -> shared-memory ring for aiortc.
 *
 * Usage:
 *   anland_sink --socket /run/display.sock --width 1216 --height 1920 \
 *               --fps 30 --shm /dev/shm/anland_frames [--dump out.ppm] [--seconds N]
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/dma-heap.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "libdisplay_consumer/display_consumer.h"

#define SHM_MAGIC 0x414e4c44u /* 'ANLD' */
#define SHM_VERSION 1
#define SHM_SLOTS 3
#define SHM_ALIGN 64

struct shm_slot_meta {
    uint64_t seq;
    uint64_t ts_ns;
    uint32_t bytes;
    uint32_t ready;
};

struct shm_header {
    uint32_t magic;
    uint32_t version;
    uint32_t width;
    uint32_t height;
    uint32_t slot_bytes;   /* I420 packed: w*h + 2*(w/2)*(h/2) */
    uint32_t nslots;
    uint32_t stop;
    uint32_t writer_pid;
    uint64_t seq;          /* last published sequence */
    uint64_t ts_ns;
    uint32_t data_off;     /* byte offset of slot 0 from the header start */
    uint32_t flags;
    struct shm_slot_meta slots[SHM_SLOTS];
};

static volatile sig_atomic_t g_stop = 0;
static void on_signal(int sig) { (void)sig; g_stop = 1; }

static uint64_t now_ns(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void logmsg(const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    fputs("[sink] ", stderr);
    vfprintf(stderr, fmt, ap);
    fputc('\n', stderr);
    va_end(ap);
}

/* ---- dma-buf allocation ---------------------------------------------------- */

static int alloc_dmabuf(size_t bytes, void **out_map)
{
    int heap = open("/dev/dma_heap/system", O_RDWR | O_CLOEXEC);
    if (heap < 0) {
        logmsg("open /dev/dma_heap/system: %s", strerror(errno));
        return -1;
    }
    struct dma_heap_allocation_data req;
    memset(&req, 0, sizeof(req));
    req.len = (uint64_t)bytes;
    req.fd_flags = O_RDWR | O_CLOEXEC;
    req.heap_flags = 0;
    if (ioctl(heap, DMA_HEAP_IOCTL_ALLOC, &req) < 0) {
        logmsg("DMA_HEAP_IOCTL_ALLOC(%zu): %s", bytes, strerror(errno));
        close(heap);
        return -1;
    }
    close(heap);
    void *map = mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, (int)req.fd, 0);
    if (map == MAP_FAILED) {
        logmsg("mmap dmabuf: %s", strerror(errno));
        close((int)req.fd);
        return -1;
    }
    *out_map = map;
    return (int)req.fd;
}

/* ---- RGBA8888 -> I420 (BT.601 limited range, 2x2 box chroma) --------------- */

static void rgba_to_i420(const uint8_t *src, uint32_t stride, uint32_t w, uint32_t h,
                         uint8_t *dst)
{
    uint8_t *yp = dst;
    uint8_t *up = dst + (size_t)w * h;
    uint8_t *vp = up + (size_t)(w / 2) * (h / 2);
    const uint32_t cw = w / 2;

    for (uint32_t y = 0; y < h; y++) {
        const uint8_t *row = src + (size_t)y * stride;
        uint8_t *yrow = yp + (size_t)y * w;
        for (uint32_t x = 0; x < w; x++) {
            int r = row[x * 4 + 0], g = row[x * 4 + 1], b = row[x * 4 + 2];
            yrow[x] = (uint8_t)(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
        }
    }
    for (uint32_t y = 0; y < h; y += 2) {
        const uint8_t *r0 = src + (size_t)y * stride;
        const uint8_t *r1 = src + (size_t)(y + 1 < h ? y + 1 : y) * stride;
        uint8_t *urow = up + (size_t)(y / 2) * cw;
        uint8_t *vrow = vp + (size_t)(y / 2) * cw;
        for (uint32_t x = 0; x < w; x += 2) {
            int r = 0, g = 0, b = 0;
            for (int dy = 0; dy < 2; dy++) {
                const uint8_t *row = dy ? r1 : r0;
                for (int dx = 0; dx < 2; dx++) {
                    uint32_t px = (x + dx < w ? x + dx : x) * 4;
                    r += row[px + 0];
                    g += row[px + 1];
                    b += row[px + 2];
                }
            }
            r >>= 2; g >>= 2; b >>= 2;
            urow[x / 2] = (uint8_t)(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
            vrow[x / 2] = (uint8_t)(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
        }
    }
}

static void write_ppm(const char *path, const uint8_t *src, uint32_t stride,
                      uint32_t w, uint32_t h){
    FILE *f = fopen(path, "wb");
    if (!f) {
        logmsg("fopen %s: %s", path, strerror(errno));
        return;
    }
    fprintf(f, "P6\n%u %u\n255\n", w, h);
    uint8_t *line = malloc((size_t)w * 3);
    for (uint32_t y = 0; y < h; y++) {
        const uint8_t *row = src + (size_t)y * stride;
        for (uint32_t x = 0; x < w; x++) {
            line[x * 3 + 0] = row[x * 4 + 0];
            line[x * 3 + 1] = row[x * 4 + 1];
            line[x * 3 + 2] = row[x * 4 + 2];
        }
        fwrite(line, 1, (size_t)w * 3, f);
    }
    free(line);
    fclose(f);
    logmsg("wrote %s (%ux%u)", path, w, h);
}

/* ---- input bridge ---------------------------------------------------------
 * The remote viewer's DataChannel events arrive as one short text line each,
 * forwarded by the Python side (which already has a JSON parser). They become
 * the same InputEvent records the on-device touch/keyboard paths send, so the
 * producer needs no new protocol and no uinput device: the compositor's anland
 * backend is the injector.
 *
 * Coordinates are normalised (0..1) in the video frame and scaled to buffer
 * pixels here, which is the space the producer expects.
 */
#define INPUT_SOCK "/tmp/anland_input.sock"

struct input_state {
    display_ctx *ctx;
    uint32_t width, height;
    int fd;
    float last_x, last_y;
    bool has_last;
    uint64_t events;
};

static void *input_thread(void *arg)
{
    struct input_state *st = arg;
    char line[600];

    for (;;) {
        ssize_t n = recv(st->fd, line, sizeof(line) - 1, 0);
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) {
                if (g_stop) break;
                continue;
            }
            logmsg("input recv: %s", strerror(errno));
            break;
        }
        if (n == 0) {
            if (g_stop) break;
            continue;
        }
        line[n] = 0;
        while (n > 0 && (line[n - 1] == '\n' || line[n - 1] == '\r'))
            line[--n] = 0;
        if (!n)
            continue;

        struct InputEvent ev;
        memset(&ev, 0, sizeof(ev));
        switch (line[0]) {
        case 'M': {
            float nx = 0, ny = 0;
            if (sscanf(line + 1, "%f %f", &nx, &ny) != 2)
                break;
            ev.type = INPUT_TYPE_POINTER_MOTION;
            ev.pointer_motion.x = nx * (float)st->width;
            ev.pointer_motion.y = ny * (float)st->height;
            if (st->has_last) {
                ev.pointer_motion.dx = ev.pointer_motion.x - st->last_x;
                ev.pointer_motion.dy = ev.pointer_motion.y - st->last_y;
            }
            st->last_x = ev.pointer_motion.x;
            st->last_y = ev.pointer_motion.y;
            st->has_last = true;
            push_input_event(st->ctx, &ev);
            st->events++;
            break;
        }
        case 'B': {
            unsigned button = 0;
            int pressed = 0;
            if (sscanf(line + 1, "%u %d", &button, &pressed) != 2)
                break;
            ev.type = INPUT_TYPE_POINTER_BUTTON;
            ev.pointer_button.button = button;
            ev.pointer_button.pressed = pressed ? 1 : 0;
            push_input_event(st->ctx, &ev);
            st->events++;
            break;
        }
        case 'A': {
            unsigned axis = 0;
            float value = 0;
            int discrete = 0;
            if (sscanf(line + 1, "%u %f %d", &axis, &value, &discrete) != 3)
                break;
            ev.type = INPUT_TYPE_POINTER_AXIS;
            ev.pointer_axis.axis = axis;
            ev.pointer_axis.value = value;
            ev.pointer_axis.discrete = discrete;
            push_input_event(st->ctx, &ev);
            st->events++;
            break;
        }
        case 'K': {
            int action = 0, keycode = 0;
            if (sscanf(line + 1, "%d %d", &action, &keycode) != 2)
                break;
            ev.type = INPUT_TYPE_KEY;
            ev.key.action = action;
            ev.key.keycode = keycode;
            push_input_event(st->ctx, &ev);
            st->events++;
            break;
        }
        case 'T': {
            int action = 2, id = 0;
            float nx = 0, ny = 0;
            if (sscanf(line + 1, "%d %d %f %f", &action, &id, &nx, &ny) != 4)
                break;
            ev.type = INPUT_TYPE_TOUCH;
            ev.touch.action = action;
            ev.touch.pointer_id = id;
            ev.touch.x = nx * (float)st->width;
            ev.touch.y = ny * (float)st->height;
            push_input_event(st->ctx, &ev);
            struct InputEvent frame;
            memset(&frame, 0, sizeof(frame));
            frame.type = INPUT_TYPE_TOUCH_FRAME;
            push_input_event(st->ctx, &frame);
            st->events++;
            break;
        }
        case 'S': {
            const char *text = line + 2;
            size_t len = strlen(text);
            if (!len)
                break;
            ev.type = INPUT_TYPE_TEXT_INPUT;
            ev.text_input.size = (uint32_t)len;
            push_input_event_with_length(st->ctx, &ev, (void *)text, len);
            st->events++;
            break;
        }
        default:
            break;
        }
    }
    return NULL;
}

static int input_open(struct input_state *st)
{
    unlink(INPUT_SOCK);
    st->fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (st->fd < 0) {
        logmsg("input socket: %s", strerror(errno));
        return -1;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", INPUT_SOCK);
    if (bind(st->fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        logmsg("input bind %s: %s", INPUT_SOCK, strerror(errno));
        close(st->fd);
        st->fd = -1;
        return -1;
    }
    chmod(INPUT_SOCK, 0666);
    struct timeval tv = { .tv_sec = 0, .tv_usec = 200000 };
    setsockopt(st->fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    return 0;
}

int main(int argc, char **argv)
{
    const char *sock = "/run/display.sock";
    const char *shm_path = "/dev/shm/anland_frames";
    const char *dump_path = NULL;
    uint32_t width = 1216, height = 1920, fps = 30;
    double seconds = 0;

    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--socket") && i + 1 < argc) sock = argv[++i];
        else if (!strcmp(argv[i], "--shm") && i + 1 < argc) shm_path = argv[++i];
        else if (!strcmp(argv[i], "--dump") && i + 1 < argc) dump_path = argv[++i];
        else if (!strcmp(argv[i], "--width") && i + 1 < argc) width = (uint32_t)atoi(argv[++i]);
        else if (!strcmp(argv[i], "--height") && i + 1 < argc) height = (uint32_t)atoi(argv[++i]);
        else if (!strcmp(argv[i], "--fps") && i + 1 < argc) fps = (uint32_t)atoi(argv[++i]);
        else if (!strcmp(argv[i], "--seconds") && i + 1 < argc) seconds = atof(argv[++i]);
        else { fprintf(stderr, "unknown arg %s\n", argv[i]); return 2; }
    }
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    const uint32_t stride = width * 4;
    const size_t buf_bytes = (size_t)stride * height;

    display_ctx *ctx = NULL;
    int rc = connect_to_deamon(&ctx, sock);
    if (rc < 0 || !ctx) {
        logmsg("connect(%s): %s", sock, strerror(errno));
        return 1;
    }
    logmsg("connected to %s", sock);

    /* format 1 = ABGR8888 (RGBA bytes in memory), refresh in milli-Hz. */
    if (set_screen_info(ctx, width, height, 1, fps * 1000) < 0) {
        logmsg("set_screen_info(%ux%u): %s", width, height, strerror(errno));
        disconnect(ctx);
        return 1;
    }
    logmsg("screen info %ux%u fmt=1 refresh=%u", width, height, fps * 1000);

    int fds[MAX_BUFS];
    void *maps[MAX_BUFS];
    struct buf_info infos[MAX_BUFS];
    int nbuf = 3;
    for (int i = 0; i < nbuf; i++) {
        maps[i] = NULL;
        fds[i] = alloc_dmabuf(buf_bytes, &maps[i]);
        if (fds[i] < 0) return 1;
        memset(&infos[i], 0, sizeof(infos[i]));
        infos[i].stride = stride;
        infos[i].width = width;
        infos[i].height = height;
        infos[i].format = 1;   /* ABGR8888 */
        infos[i].modifier = 0; /* linear */
        infos[i].offset = 0;
        logmsg("dmabuf[%d] fd=%d %zu bytes mapped=%p", i, fds[i], buf_bytes, maps[i]);
    }
    if (push_dmabufs(ctx, fds, infos, nbuf) < 0) {
        logmsg("push_dmabufs: %s", strerror(errno));
        disconnect(ctx);
        return 1;
    }
    logmsg("pushed %d buffers, waiting for frames", nbuf);

    struct input_state ist;
    memset(&ist, 0, sizeof(ist));
    ist.ctx = ctx;
    ist.width = width;
    ist.height = height;
    ist.fd = -1;
    pthread_t input_tid;
    bool input_running = false;
    if (input_open(&ist) == 0) {
        if (pthread_create(&input_tid, NULL, input_thread, &ist) == 0) {
            input_running = true;
            logmsg("input bridge listening on %s", INPUT_SOCK);
        } else {
            logmsg("input thread: %s", strerror(errno));
            close(ist.fd);
            ist.fd = -1;
        }
    }

    /* ---- shared memory ring for the Python side ---- */
    const uint32_t slot_bytes = width * height + 2 * (width / 2) * (height / 2);
    /* Slot data must start on a cache line, and the mapping has to cover the
     * padding: writing past the file size is a SIGBUS waiting to happen. */
    const size_t data_off =
        ((sizeof(struct shm_header) + SHM_ALIGN - 1) / SHM_ALIGN) * SHM_ALIGN;
    const size_t shm_bytes = data_off + (size_t)SHM_SLOTS * slot_bytes;
    int shm_fd = open(shm_path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
    if (shm_fd < 0) {
        logmsg("open %s: %s", shm_path, strerror(errno));
        disconnect(ctx);
        return 1;
    }
    if (ftruncate(shm_fd, (off_t)shm_bytes) < 0) {
        logmsg("ftruncate: %s", strerror(errno));
        return 1;
    }
    void *shm = mmap(NULL, shm_bytes, PROT_READ | PROT_WRITE, MAP_SHARED, shm_fd, 0);
    if (shm == MAP_FAILED) {
        logmsg("mmap shm: %s", strerror(errno));
        return 1;
    }
    struct shm_header *hdr = shm;
    memset(hdr, 0, sizeof(*hdr));
    hdr->version = SHM_VERSION;
    hdr->width = width;
    hdr->height = height;
    hdr->slot_bytes = slot_bytes;
    hdr->nslots = SHM_SLOTS;
    hdr->writer_pid = (uint32_t)getpid();
    hdr->data_off = (uint32_t)data_off;
    uint8_t *shm_data = (uint8_t *)shm + data_off;
    __atomic_store_n(&hdr->magic, SHM_MAGIC, __ATOMIC_RELEASE);
    logmsg("shm %s ready: %zu bytes, %u slots x %u", shm_path, shm_bytes, SHM_SLOTS, slot_bytes);

    uint64_t frames = 0, published = 0, timeouts = 0;
    uint64_t seq = 0;
    uint64_t last_pub_ns = 0;
    const uint64_t frame_interval = fps ? 1000000000ull / fps : 0;
    const uint64_t t_start = now_ns();
    int idx = 0;
    int dumped = 0;
    uint32_t max_val = 0;
    uint64_t sum_val = 0;

    while (!g_stop) {
        if (seconds > 0 && (now_ns() - t_start) / 1000000000ull >= (uint64_t)seconds) break;
        if (__atomic_load_n(&hdr->stop, __ATOMIC_ACQUIRE)) break;

        if (select_dmabuf(ctx, idx) < 0) {
            logmsg("select_dmabuf(%d): %s", idx, strerror(errno));
            break;
        }
        int fence = -1;
        int rendered = wait_render_done(ctx, -1, &fence);
        if (rendered < 0) {
            logmsg("wait_render_done: %s", strerror(errno));
            break;
        }
        if (rendered == 0) {
            /* nothing pending; back off a touch instead of spinning */
            struct pollfd p = { .fd = -1, .events = 0 };
            poll(&p, 1, 4);
            idx = (idx + 1) % nbuf;
            continue;
        }
        if (fence >= 0) {
            struct pollfd p = { .fd = fence, .events = POLLIN };
            int pr = poll(&p, 1, 500);
            close(fence);
            if (pr <= 0) {
                timeouts++;
                idx = (idx + 1) % nbuf;
                continue;
            }
        }
        frames++;

        const uint64_t t = now_ns();
        if (frame_interval && last_pub_ns && t - last_pub_ns < frame_interval) {
            idx = (idx + 1) % nbuf;
            continue;
        }
        last_pub_ns = t;

        const uint8_t *src = maps[idx];
        if (dump_path && !dumped) {
            write_ppm(dump_path, src, stride, width, height);
            dumped = 1;
        }
        /* cheap sanity: is anything actually drawn? */
        for (uint32_t i = 0; i < 4096; i++) {
            uint32_t v = src[(size_t)i * 997 % buf_bytes];
            if (v > max_val) max_val = v;
            sum_val += v;
        }

        seq++;
        struct shm_slot_meta *meta = &hdr->slots[seq % SHM_SLOTS];
        uint8_t *dst = shm_data + (size_t)(seq % SHM_SLOTS) * slot_bytes;
        rgba_to_i420(src, stride, width, height, dst);
        meta->ts_ns = t;
        meta->bytes = slot_bytes;
        __atomic_store_n(&meta->seq, seq, __ATOMIC_RELEASE);
        __atomic_store_n(&hdr->ts_ns, t, __ATOMIC_RELEASE);
        __atomic_store_n(&hdr->seq, seq, __ATOMIC_RELEASE);
        published++;

        idx = (idx + 1) % nbuf;
    }

    logmsg("loop done: rendered=%llu published=%llu timeouts=%llu input=%llu maxbyte=%u avg=%.1f",
           (unsigned long long)frames, (unsigned long long)published,
           (unsigned long long)timeouts, (unsigned long long)ist.events, max_val,
           published ? (double)sum_val / (4096.0 * (double)published) : 0.0);
    __atomic_store_n(&hdr->stop, 1u, __ATOMIC_RELEASE);
    g_stop = 1;
    if (input_running) {
        pthread_join(input_tid, NULL);
        if (ist.fd >= 0)
            close(ist.fd);
        unlink(INPUT_SOCK);
    }
    disconnect(ctx);
    return 0;
}
