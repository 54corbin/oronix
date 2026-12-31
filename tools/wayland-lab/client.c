/* Only public Wayland client APIs. Each connection owns one xdg_toplevel. */
#include "lab.h"
#include <android/sharedmem.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <linux/dma-heap.h>
#include "util/shm.h"
#include <string.h>
#include <time.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include <drm_fourcc.h>
#include "xdg-shell-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"
#include "linux-dmabuf-v1-client-protocol.h"

enum { BURST = 33 };

struct peer {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_compositor *compositor;
    struct wl_shm *shm;
    struct xdg_wm_base *shell;
    struct zxdg_decoration_manager_v1 *deco_manager;
    struct zwp_linux_dmabuf_v1 *dma;
    struct wl_surface *surface;
    struct xdg_surface *xdg;
    struct xdg_toplevel *top;
    struct zxdg_toplevel_decoration_v1 *deco;
    struct wl_callback *waiting[BURST];
    struct wl_buffer *outstanding;
    int configures, width, height, done, releases;
    uint32_t mode;
};

static void global(void *data, struct wl_registry *reg, uint32_t id, const char *name, uint32_t version) {
    struct peer *p = data;
#define BIND(member, iface, v) if (!strcmp(name, iface.name) && version >= v) \
    p->member = wl_registry_bind(reg, id, &iface, v)
    BIND(compositor, wl_compositor_interface, 6);
    BIND(shm, wl_shm_interface, 1);
    BIND(shell, xdg_wm_base_interface, 1);
    BIND(deco_manager, zxdg_decoration_manager_v1_interface, 1);
    BIND(dma, zwp_linux_dmabuf_v1_interface, 3);
#undef BIND
}

static void configure(void *data, struct xdg_surface *x, uint32_t serial) {
    struct peer *p = data;
    xdg_surface_ack_configure(x, serial);
    p->configures++;
}

static void size(void *data, struct xdg_toplevel *top, int width, int height, struct wl_array *states) {
    (void)top; (void)states;
    struct peer *p = data;
    p->width = width;
    p->height = height;
}

static void mode(void *data, struct zxdg_toplevel_decoration_v1 *deco, uint32_t value) {
    (void)deco;
    ((struct peer *)data)->mode = value;
}

static void frame(void *data, struct wl_callback *cb, uint32_t time) {
    (void)time;
    struct peer *p = data;
    // The only outstanding batch is indexed in request order.
    if (p->done < 0) return;
    int slot = p->done < BURST * ROUNDS ? p->done % BURST : 0;
    if (p->waiting[slot] != cb) {
        p->done = -1;
        return;
    }
    p->waiting[slot] = NULL;
    p->done++;
    wl_callback_destroy(cb);
}

static void release(void *data, struct wl_buffer *buf) {
    struct peer *p = data;
    p->outstanding = NULL;
    p->releases++;
    wl_buffer_destroy(buf);
}

static bool open_peer(struct peer *p, int fd) {
    static const struct wl_registry_listener registry = { .global = global };
    static const struct xdg_surface_listener xdg = { .configure = configure };
    static const struct xdg_toplevel_listener top = { .configure = size };
    static const struct zxdg_toplevel_decoration_v1_listener deco = { .configure = mode };
    p->display = wl_display_connect_to_fd(fd);
    if (!p->display) return false;
    p->registry = wl_display_get_registry(p->display);
    wl_registry_add_listener(p->registry, &registry, p);
    if (wl_display_roundtrip(p->display) < 0 || !p->compositor || !p->shm ||
            !p->shell || !p->deco_manager) return false;
    p->surface = wl_compositor_create_surface(p->compositor);
    p->xdg = xdg_wm_base_get_xdg_surface(p->shell, p->surface);
    p->top = xdg_surface_get_toplevel(p->xdg);
    p->deco = zxdg_decoration_manager_v1_get_toplevel_decoration(p->deco_manager, p->top);
    xdg_surface_add_listener(p->xdg, &xdg, p);
    xdg_toplevel_add_listener(p->top, &top, p);
    zxdg_toplevel_decoration_v1_add_listener(p->deco, &deco, p);
    return true;
}

static int dma_alloc(size_t len) {
    int heap = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
    if (heap < 0) return -1;
    struct dma_heap_allocation_data req = { .len = len, .fd_flags = O_RDWR | O_CLOEXEC };
    int rc = ioctl(heap, DMA_HEAP_IOCTL_ALLOC, &req);
    close(heap);
    return rc == 0 ? (int)req.fd : -1;
}

static struct wl_buffer *solid(struct peer *p, uint32_t color, bool dma, bool readonly) {
    const int len = SIDE * SIDE * 4;
    int fd, ro = -1;
    if (readonly) {
        if (!allocate_shm_file_pair(len, &fd, &ro)) return NULL;
    } else {
        fd = dma ? dma_alloc(len) : ASharedMemory_create("oronix-lab", len);
    }
    if (fd < 0) return NULL;
    struct wl_buffer *buf = NULL;
    uint32_t *pixels = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (pixels == MAP_FAILED) goto out;
    struct dma_buf_sync sync = { .flags = DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE };
    if (dma && ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync) < 0) goto unmap;
    for (int i = 0; i < SIDE * SIDE; ++i) pixels[i] = color;
    if (dma) {
        sync.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE;
        if (ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync) < 0 || !p->dma) goto unmap;
        struct zwp_linux_buffer_params_v1 *params = zwp_linux_dmabuf_v1_create_params(p->dma);
        zwp_linux_buffer_params_v1_add(params, fd, 0, 0, SIDE * 4, 0, DRM_FORMAT_MOD_LINEAR);
        buf = zwp_linux_buffer_params_v1_create_immed(params, SIDE, SIDE, DRM_FORMAT_XRGB8888, 0);
        zwp_linux_buffer_params_v1_destroy(params);
    } else {
        struct wl_shm_pool *pool = wl_shm_create_pool(p->shm, readonly ? ro : fd, len);
        buf = wl_shm_pool_create_buffer(pool, 0, SIDE, SIDE, SIDE * 4, WL_SHM_FORMAT_XRGB8888);
        wl_shm_pool_destroy(pool);
    }
unmap:
    munmap(pixels, len);
out:
    if (ro >= 0) close(ro);
    close(fd);
    return buf;
}

static bool configure_round(struct peer *p, int round, bool external) {
    if (round) {
        wl_surface_attach(p->surface, NULL, 0, 0);
        wl_surface_commit(p->surface);
        if (wl_display_roundtrip(p->display) < 0 || (!external && p->configures != round)) return false;
    }
    int before = p->configures;
    p->width = p->height = 0;
    zxdg_toplevel_decoration_v1_set_mode(p->deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    wl_surface_commit(p->surface);
    while (p->configures == before) if (wl_display_dispatch(p->display) < 0) return false;
    // The service may also configure focus, and supplies the Activity layout.
    if (external) return p->width > 0 && p->height > 0 &&
        p->mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE;
    return p->configures == round + 1 && p->width == SIDE && p->height == SIDE &&
        p->mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE;
}

static bool draw(struct peer *p, int round, uint32_t color, bool dma) {
    static const struct wl_callback_listener cb = { .done = frame };
    static const struct wl_buffer_listener buffer = { .release = release };
    int before = p->done, callbacks = round < ROUNDS ? BURST : 1;
    int expected_releases = p->releases + (round != 1);
    for (int i = 0; i < callbacks; ++i) {
        p->waiting[i] = wl_surface_frame(p->surface);
        if (!p->waiting[i] || wl_callback_add_listener(p->waiting[i], &cb, p) < 0) return false;
    }
    if (round < ROUNDS && (wl_display_roundtrip(p->display) < 0 || p->done != before)) return false;

    struct wl_buffer *buf = p->outstanding = solid(p, color, dma, !dma && round == 1);
    if (!buf) return false;
    wl_buffer_add_listener(buf, &buffer, p);
    wl_surface_attach(p->surface, buf, 0, 0);
    wl_surface_damage(p->surface, 0, 0, SIDE, SIDE);
    wl_surface_commit(p->surface);
    if (round == 1) {
        wl_buffer_destroy(buf);
        p->outstanding = NULL;
    }
    while (p->done < before + callbacks || p->releases < expected_releases) {
        if (wl_display_dispatch(p->display) < 0 || p->done < 0) return false;
    }
    return p->done == before + callbacks && p->releases == expected_releases;
}

static void close_peer(struct peer *p) {
    if (!p->display) return;
    // wl_display_disconnect does not free live proxies on cancellation.
    for (int i = 0; i < BURST; ++i) {
        if (p->waiting[i]) wl_callback_destroy(p->waiting[i]);
    }
    if (p->outstanding) wl_buffer_destroy(p->outstanding);
    if (p->deco) zxdg_toplevel_decoration_v1_destroy(p->deco);
    if (p->top) xdg_toplevel_destroy(p->top);
    if (p->xdg) xdg_surface_destroy(p->xdg);
    if (p->surface) wl_surface_destroy(p->surface);
    if (p->dma) zwp_linux_dmabuf_v1_destroy(p->dma);
    if (p->deco_manager) zxdg_decoration_manager_v1_destroy(p->deco_manager);
    if (p->shell) xdg_wm_base_destroy(p->shell);
    if (p->shm) wl_shm_destroy(p->shm);
    if (p->compositor) wl_compositor_destroy(p->compositor);
    if (p->registry) wl_registry_destroy(p->registry);
    wl_display_disconnect(p->display);
}

void *lab_client(void *data) {
    struct exercise *test = data;
    struct peer p = {0};
    static const uint32_t colors[ROUNDS][WINDOWS] = {
        {0xff6846ce, 0xff3689dd}, {0xff6cae30, 0xffca4464}, {0xff17af9b, 0xffff9235}
    };
    int id = test->index;
    bool ok = open_peer(&p, test->fd);
    for (int r = 0; r < ROUNDS && ok; ++r) {
        ok = configure_round(&p, r, test->external) && draw(&p, r, colors[r][id], test->dma);
        LOG("client=%d round=%d %s configures=%d done=%d releases=%d error=%d",
            id, r, test->dma ? "DMA-BUF" : r == 1 ? "SHM-RO" : "SHM",
            p.configures, p.done, p.releases, wl_display_get_error(p.display));
    }
    struct timespec start, end;
    clock_gettime(CLOCK_MONOTONIC, &start);
    for (int i = 0; i < STREAM && ok; ++i) {
        uint32_t color = colors[ROUNDS-1][id] ^ ((i % 2) ? 0 : 0x00030303);
        ok = draw(&p, ROUNDS, color, test->dma);
    }
    clock_gettime(CLOCK_MONOTONIC, &end);
    if (ok) {
        double ms = (end.tv_sec - start.tv_sec) * 1e3 + (end.tv_nsec - start.tv_nsec) * 1e-6;
        ok = wl_display_roundtrip(p.display) >= 0 && p.done == BURST * ROUNDS + STREAM &&
             p.releases == ROUNDS - 1 + STREAM;
        LOG("client=%d stream=%d elapsed=%.1fms done=%d releases=%d", id, STREAM, ms, p.done, p.releases);
    }
    atomic_store(&test->result, ok ? 1 : -1);
    if (!test->external) lab_wake();
    // Keep the final frame visible until the activity releases its windows.
    if (ok && !test->external) while (wl_display_dispatch(p.display) >= 0) {}
    close_peer(&p);
    return NULL;
}
