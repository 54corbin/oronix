/* Public client API only. --baseline asserts the pre-fix observations on eef0c35. */
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include "xdg-shell.h"
#include "xdg-decoration.h"
#include "presentation-time.h"
#include "host.h"

struct client {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_compositor *compositor;
    struct wl_shm *shm;
    struct xdg_wm_base *wm;
    struct zxdg_decoration_manager_v1 *deco_mgr;
    struct zxdg_toplevel_decoration_v1 *deco;
    struct wp_presentation *presentation;
    struct wl_surface *surface;
    uint32_t version, deco_mode;
    int configures, deco_configures, width, height, releases, presented, discarded;
    uint64_t tick;
};

static void global(void *data, struct wl_registry *r, uint32_t name, const char *iface, uint32_t v) {
    struct client *c = data;
    if (!strcmp(iface, "wl_compositor")) {
        assert(v >= c->version);
        c->compositor = wl_registry_bind(r, name, &wl_compositor_interface, c->version);
    } else if (!strcmp(iface, "wl_shm")) {
        c->shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    } else if (!strcmp(iface, "xdg_wm_base")) {
        c->wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1);
    } else if (!strcmp(iface, "zxdg_decoration_manager_v1")) {
        c->deco_mgr = wl_registry_bind(r, name, &zxdg_decoration_manager_v1_interface, 1);
    } else if (!strcmp(iface, "wp_presentation")) {
        c->presentation = wl_registry_bind(r, name, &wp_presentation_interface, 1);
    }
}

static void sync_client(struct client *c) {
    assert(wl_display_roundtrip(c->display) >= 0);
}

static void connect_client(struct client *c, const char *path, uint32_t version) {
    static const struct wl_registry_listener listener = { .global = global };
    c->version = version;
    c->display = wl_display_connect(path);
    assert(c->display);
    c->registry = wl_display_get_registry(c->display);
    assert(!wl_registry_add_listener(c->registry, &listener, c));
    sync_client(c);
    assert(c->compositor && c->shm && c->wm && c->presentation);
    c->surface = wl_compositor_create_surface(c->compositor);
}

static void disconnect_client(struct client *c) {
    wl_surface_destroy(c->surface);
    wp_presentation_destroy(c->presentation);
    if (c->deco_mgr) zxdg_decoration_manager_v1_destroy(c->deco_mgr);
    xdg_wm_base_destroy(c->wm);
    wl_shm_destroy(c->shm);
    wl_compositor_destroy(c->compositor);
    wl_registry_destroy(c->registry);
    wl_display_disconnect(c->display);
}

static void configure(void *data, struct xdg_surface *xdg, uint32_t serial) {
    struct client *c = data;
    c->configures++;
    printf("configure #%d serial=%u size=%dx%d -> ack\n", c->configures, serial, c->width, c->height);
    assert(c->width > 0 && c->height == 200);
    xdg_surface_ack_configure(xdg, serial);
}

static void deco_configure(void *data, struct zxdg_toplevel_decoration_v1 *d, uint32_t mode) {
    (void)d;
    struct client *c = data;
    c->deco_configures++;
    c->deco_mode = mode;
}

static void size(void *data, struct xdg_toplevel *top, int32_t w, int32_t h, struct wl_array *states) {
    (void)top; (void)states;
    struct client *c = data;
    c->width = w;
    c->height = h;
}

static void release(void *data, struct wl_buffer *buffer) {
    struct client *c = data;
    printf("release #%d\n", ++c->releases);
    wl_buffer_destroy(buffer);
}

static void presented(void *data, struct wp_presentation_feedback *fb,
                      uint32_t hi, uint32_t lo, uint32_t ns, uint32_t refresh,
                      uint32_t seq_hi, uint32_t seq_lo, uint32_t flags) {
    (void)refresh; (void)seq_hi; (void)seq_lo;
    struct client *c = data;
    assert((((uint64_t)hi << 32) | lo) * 1000000000ULL + ns == c->tick);
    assert(flags & WP_PRESENTATION_FEEDBACK_KIND_VSYNC);
    printf("presented #%d\n", ++c->presented);
    wp_presentation_feedback_destroy(fb);
}

static void discarded(void *data, struct wp_presentation_feedback *fb) {
    struct client *c = data;
    printf("discarded #%d\n", ++c->discarded);
    wp_presentation_feedback_destroy(fb);
}

static void feedback(struct client *c) {
    static const struct wp_presentation_feedback_listener listener = {
        .presented = presented, .discarded = discarded
    };
    struct wp_presentation_feedback *fb = wp_presentation_feedback(c->presentation, c->surface);
    assert(!wp_presentation_feedback_add_listener(fb, &listener, c));
}

static void tick(struct client *c) {
    c->tick += 16666667ULL;
    host_vsync(c->tick);
    sync_client(c);
}

static void draw(struct client *c, int frame) {
    static const struct wl_buffer_listener listener = { .release = release };
    assert(c->width > 0 && c->height == 200);
    int bytes = c->width * c->height * 4;
    int fd = memfd_create("client-shm", MFD_CLOEXEC);
    assert(fd >= 0 && !ftruncate(fd, bytes));
    assert(write(fd, &frame, sizeof(frame)) == sizeof(frame));
    struct wl_shm_pool *pool = wl_shm_create_pool(c->shm, fd, bytes);
    close(fd);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, c->width, c->height, c->width * 4,
                                                     WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);
    assert(!wl_buffer_add_listener(b, &listener, c));
    feedback(c);
    printf("attach SHM #%d -> commit\n", frame);
    wl_surface_attach(c->surface, b, 0, 0);
    wl_surface_damage(c->surface, 0, 0, c->width, c->height);
    wl_surface_commit(c->surface);
    sync_client(c);
    assert(c->releases == frame && host_shm_count() == frame && c->presented == frame - 1);
    tick(c);
    assert(c->presented == frame);
}

struct callback {
    int index;
    int *done;
};

static void done(void *data, struct wl_callback *cb, uint32_t time) {
    struct callback *item = data;
    assert((*item->done)++ == item->index);
    printf("done index=%d time=%u\n", item->index, time);
    wl_callback_destroy(cb);
}

static void frames(struct client *c, int baseline) {
    static const struct wl_callback_listener listener = { .done = done };
    const int counts[] = {16, 17, 18, 33};
    for (unsigned n = 0; n < sizeof(counts) / sizeof(*counts); n++) {
        struct callback items[33];
        int completed = 0, count = counts[n];
        for (int i = 0; i < count; i++) {
            items[i] = (struct callback){ i, &completed };
            assert(!wl_callback_add_listener(wl_surface_frame(c->surface), &listener, &items[i]));
        }
        sync_client(c);
        printf("frame requests=%d before commit=%d\n", count, completed);
        assert(completed == (baseline ? count - 16 : 0));
        wl_surface_commit(c->surface);
        sync_client(c);
        assert(completed == (baseline ? count - 16 : 0));
        tick(c);
        assert(completed == count);
        tick(c);
        assert(completed == count);
    }
}

static void remap(struct client *c, int baseline) {
    for (int cycle = 1; cycle <= 2; cycle++) {
        int prev = c->configures, prev_deco = c->deco_configures;
        feedback(c);
        puts("attach NULL -> commit");
        wl_surface_attach(c->surface, NULL, 0, 0);
        wl_surface_commit(c->surface);
        sync_client(c);
        assert(c->discarded == cycle && c->configures == prev);
        if (c->deco) {
            c->width = c->height = 0;
            zxdg_toplevel_decoration_v1_set_mode(c->deco, cycle == 1
                ? ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE
                : ZXDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE);
        }
        puts("empty commit");
        wl_surface_commit(c->surface);
        for (int i = 0; i < 12 && c->configures == prev; i++) sync_client(c);
        printf("remap cycle=%d new configures=%d\n", cycle, c->configures - prev);
        if (baseline) {
            assert(c->configures == prev);
            host_bind(320 + cycle);
            sync_client(c);
        }
        assert(c->configures == prev + 1 && c->width == (baseline ? 320 + cycle : 320));
        if (c->deco) assert(c->deco_configures == prev_deco + 1);
        draw(c, cycle + 1);
    }
}

static void offset(const char *path, int baseline) {
    for (unsigned v = 4; v <= 6; v++) {
        struct client c = {0};
        connect_client(&c, path, v);
        if (v == 4) wl_surface_attach(c.surface, NULL, -2, 1);
        else {
            wl_surface_offset(c.surface, -2, 1);
            wl_surface_attach(c.surface, NULL, 0, 0);
        }
        wl_surface_commit(c.surface);
        sync_client(&c);
        if (v == 4) wl_surface_offset(c.surface, 1, 0);
        else wl_surface_attach(c.surface, NULL, v == 5 ? -1 : 0, v == 6 ? 1 : 0);
        int ret = wl_display_roundtrip(c.display);
        const struct wl_interface *iface = NULL;
        uint32_t id = 0, code = wl_display_get_protocol_error(c.display, &iface, &id);
        printf("invalid offset v%u result=%d object=%u code=%u\n", v, ret, id, code);
        if (baseline) assert(ret >= 0);
        else {
            assert(ret < 0 && wl_display_get_error(c.display) == (v == 4 ? EINVAL : EPROTO));
            if (v == 4) assert(iface == &wl_display_interface && id == 1 && code == WL_DISPLAY_ERROR_INVALID_METHOD);
            else assert(iface == &wl_surface_interface && id == wl_proxy_get_id((struct wl_proxy *)c.surface)
                        && code == WL_SURFACE_ERROR_INVALID_OFFSET);
        }
        disconnect_client(&c);
    }
}

int main(int argc, char **argv) {
    static const struct xdg_surface_listener xdg_listener = { .configure = configure };
    static const struct xdg_toplevel_listener top_listener = { .configure = size };
    static const struct zxdg_toplevel_decoration_v1_listener deco_listener = { .configure = deco_configure };
    alarm(15); /* A watchdog only. Ordering uses protocol replies and host callbacks. */
    setvbuf(stdout, NULL, _IOLBF, 0);
    int baseline = argc == 2 && !strcmp(argv[1], "--baseline");
    struct client c = { .tick = 5100000000123456ULL };
    const char *path = host_start();
    connect_client(&c, path, 6);
    struct xdg_surface *x = xdg_wm_base_get_xdg_surface(c.wm, c.surface);
    struct xdg_toplevel *top = xdg_surface_get_toplevel(x);
    assert(!xdg_surface_add_listener(x, &xdg_listener, &c));
    assert(!xdg_toplevel_add_listener(top, &top_listener, &c));
    if (!baseline) {
        assert(c.deco_mgr);
        c.deco = zxdg_decoration_manager_v1_get_toplevel_decoration(c.deco_mgr, top);
        assert(!zxdg_toplevel_decoration_v1_add_listener(c.deco, &deco_listener, &c));
        zxdg_toplevel_decoration_v1_set_mode(c.deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE);
    }
    wl_surface_commit(c.surface);
    sync_client(&c);
    if (c.deco) {
        zxdg_toplevel_decoration_v1_set_mode(c.deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
        sync_client(&c);
        assert(c.deco_configures == 1 && c.deco_mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE && !c.configures);
    }
    host_open();
    sync_client(&c);
    assert(c.configures == 1 && c.width == 320 && (!c.deco || c.deco_configures == 1));
    draw(&c, 1);
    if (c.deco) {
        zxdg_toplevel_decoration_v1_unset_mode(c.deco);
        sync_client(&c);
        assert(c.deco_configures == 2 && c.configures == 2);
    }
    if (argc == 1 || baseline) {
        frames(&c, baseline);
        offset(path, baseline);
        remap(&c, baseline);
    } else for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "frames")) frames(&c, 0);
        else if (!strcmp(argv[i], "offset")) offset(path, 0);
        else if (!strcmp(argv[i], "remap")) remap(&c, 0);
        else {
            fprintf(stderr, "usage: %s [--baseline | frames offset remap]\n", argv[0]);
            return 2;
        }
    }
    if (c.deco) zxdg_toplevel_decoration_v1_destroy(c.deco);
    xdg_toplevel_destroy(top);
    xdg_surface_destroy(x);
    sync_client(&c);
    disconnect_client(&c);
    host_stop();
    return 0;
}
