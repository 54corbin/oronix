/* Real protocol traffic through the Android lifecycle and mock output. */
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"
#include "presentation-time-client-protocol.h"
#include "text-input-unstable-v3-client-protocol.h"
#include "host.h"

struct client {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_seat *seat;
    struct zwp_text_input_manager_v3 *text;
    int downs, cancelled, popup_configured, maximized;
    wl_fixed_t touch_x, touch_y;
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
    } else if (!strcmp(iface, "wl_seat")) {
        c->seat = wl_registry_bind(r, name, &wl_seat_interface, 5);
    } else if (!strcmp(iface, "zwp_text_input_manager_v3")) {
        c->text = wl_registry_bind(r, name, &zwp_text_input_manager_v3_interface, 1);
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
    zwp_text_input_manager_v3_destroy(c->text);
    wl_seat_release(c->seat);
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
    assert((c->width > 0 && c->height == 200) || (!c->maximized && !c->width && !c->height));
    xdg_surface_ack_configure(xdg, serial);
}

static void deco_configure(void *data, struct zxdg_toplevel_decoration_v1 *d, uint32_t mode) {
    (void)d;
    struct client *c = data;
    c->deco_configures++;
    c->deco_mode = mode;
}

static void size(void *data, struct xdg_toplevel *top, int32_t w, int32_t h, struct wl_array *states) {
    (void)top;
    struct client *c = data;
    c->maximized = 0;
    uint32_t *state;
    wl_array_for_each(state, states) {
        if (*state == XDG_TOPLEVEL_STATE_MAXIMIZED) c->maximized = 1;
    }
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
    while (c->releases < frame) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->releases == frame && host_shm_count() == frame && c->presented == frame - 1);
    tick(c);
    while (c->presented < frame) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->presented == frame);
}

struct callback {
    int index;
    int *done;
};

static void done(void *data, struct wl_callback *cb, uint32_t time) {
    struct callback *item = data;
    assert((*item->done)++ == item->index);
    (void)time;
    wl_callback_destroy(cb);
}

static void frames(struct client *c) {
    static const struct wl_callback_listener listener = { .done = done };
    const int counts[] = {1, 33};
    for (unsigned n = 0; n < sizeof(counts) / sizeof(*counts); n++) {
        struct callback items[33];
        int completed = 0, count = counts[n];
        for (int i = 0; i < count; i++) {
            items[i] = (struct callback){ i, &completed };
            assert(!wl_callback_add_listener(wl_surface_frame(c->surface), &listener, &items[i]));
        }
        sync_client(c);
        printf("frame requests=%d before commit=%d\n", count, completed);
        assert(completed == 0);
        wl_surface_commit(c->surface);
        sync_client(c);
        assert(completed == 0);
        tick(c);
        while (completed < count) assert(wl_display_dispatch(c->display) >= 0);
        assert(completed == count);
        tick(c);
        assert(completed == count);
    }
}

static void remap(struct client *c) {
    for (int cycle = 1; cycle <= 2; cycle++) {
        int prev = c->configures;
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
        while (c->configures == prev) assert(wl_display_dispatch(c->display) >= 0);
        printf("remap cycle=%d new configures=%d\n", cycle, c->configures - prev);
        assert(c->configures == prev + 1 && c->width == 320);
        assert(c->deco_mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
        draw(c, cycle + 1);
    }
}

static void offset(const char *path) {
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
        assert(ret < 0 && wl_display_get_error(c.display) == (v == 4 ? EINVAL : EPROTO));
        if (v == 4) assert(iface == &wl_display_interface && id == 1 && code == WL_DISPLAY_ERROR_INVALID_METHOD);
        else assert(iface == &wl_surface_interface && id == wl_proxy_get_id((struct wl_proxy *)c.surface)
                        && code == WL_SURFACE_ERROR_INVALID_OFFSET);
        disconnect_client(&c);
    }
}

static void touch_down(void *data, struct wl_touch *touch, uint32_t serial, uint32_t ms,
                 struct wl_surface *surface, int id, wl_fixed_t x, wl_fixed_t y) {
    (void)touch; (void)serial; (void)ms;
    struct client *c = data;
    assert(surface == c->surface && id == 1);
    c->touch_x = x;
    c->touch_y = y;
    c->downs++;
}
static void touch_cancel(void *data, struct wl_touch *touch) {
    (void)touch;
    ((struct client *)data)->cancelled++;
}
static void touch_frame(void *data, struct wl_touch *touch) { (void)data; (void)touch; }
static void popup_ack(void *data, struct xdg_surface *x, uint32_t serial) {
    ((struct client *)data)->popup_configured++;
    xdg_surface_ack_configure(x, serial);
}

static void shm_commit(struct client *c, struct wl_surface *s, int w, int h) {
    int fd = memfd_create("paint", MFD_CLOEXEC);
    assert(fd >= 0 && !ftruncate(fd, w*h*4));
    struct wl_shm_pool *pool = wl_shm_create_pool(c->shm, fd, w*h*4);
    close(fd);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, w, h, w*4, WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);
    wl_surface_attach(s, b, 0, 0);
    wl_surface_damage(s, 0, 0, w, h);
    wl_surface_commit(s);
    wl_buffer_destroy(b);
    sync_client(c);
}

// GTK commits fixed limits together with the first buffer, after configure.
static void fixed_dialog(struct client *c, struct xdg_surface *base, struct xdg_toplevel *top) {
    int prev = c->configures;
    host_bind(480, 300, 180);
    while (c->configures == prev) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->maximized);
    int submitted = host_shm_count();
    xdg_toplevel_set_min_size(top, 120, 60);
    xdg_toplevel_set_max_size(top, 120, 60);
    xdg_surface_set_window_geometry(base, 4, 8, 120, 60);
    shm_commit(c, c->surface, 128, 76);
    while (c->maximized) assert(wl_display_dispatch(c->display) >= 0);
    assert(!c->width && !c->height);

    int before = c->downs;
    host_touch(0, 14, 18); // margin: must not claim this touch ID
    host_touch(0, 174, 120);
    while (c->downs == before) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->touch_x == wl_fixed_from_int(20) && c->touch_y == wl_fixed_from_int(18));
    host_touch(4, 174, 120);

    xdg_toplevel_set_min_size(top, 480, 180);
    xdg_toplevel_set_max_size(top, 480, 180);
    xdg_surface_set_window_geometry(base, 0, 0, 480, 180);
    shm_commit(c, c->surface, 480, 180);

    xdg_toplevel_set_min_size(top, 0, 0);
    xdg_toplevel_set_max_size(top, 0, 0);
    xdg_surface_set_window_geometry(base, 0, 0, 320, 200);
    shm_commit(c, c->surface, 320, 200);
    while (!c->maximized) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->width == 320 && c->height == 200);
    assert(host_shm_count() == submitted + 3);
    host_bind(320, 200, 120);
}

static void transitions(struct client *c, struct xdg_surface *parent, struct xdg_toplevel *top) {
    static const struct wl_touch_listener events = { .down = touch_down, .cancel = touch_cancel, .frame = touch_frame };
    static const struct xdg_surface_listener config = { popup_ack };
    struct wl_touch *touch = wl_seat_get_touch(c->seat);
    wl_touch_add_listener(touch, &events, c);
    struct zwp_text_input_v3 *ti = zwp_text_input_manager_v3_get_text_input(c->text, c->seat);
    host_focus();
    sync_client(c);
    for (unsigned i = 0; i < 3; i++) {
        zwp_text_input_v3_enable(ti);
        zwp_text_input_v3_set_content_type(ti, 0, i == 2 ? ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PASSWORD : 0);
        // A new editor can have the same type, features and no surrounding text.
        // Ordinary cursor updates in the same editor must not restart Android IME.
        zwp_text_input_v3_set_cursor_rectangle(ti, 0, 0, i ? 1 : 72, i ? 18 : 24);
        zwp_text_input_v3_commit(ti);
        sync_client(c);
        host_wait_editor();
        zwp_text_input_v3_set_cursor_rectangle(ti, 7, 4, i ? 1 : 72, i ? 18 : 24);
        zwp_text_input_v3_commit(ti);
        sync_client(c);
    }
    zwp_text_input_v3_destroy(ti);

    struct xdg_positioner *pos = xdg_wm_base_create_positioner(c->wm);
    xdg_positioner_set_size(pos, 40, 40);
    xdg_positioner_set_anchor_rect(pos, 30, 30, 8, 8);
    struct wl_surface *s = wl_compositor_create_surface(c->compositor);
    struct xdg_surface *xs = xdg_wm_base_get_xdg_surface(c->wm, s);
    struct xdg_popup *popup = xdg_surface_get_popup(xs, parent, pos);
    xdg_surface_add_listener(xs, &config, c);
    xdg_positioner_destroy(pos);
    wl_surface_commit(s);
    while (!c->popup_configured) assert(wl_display_dispatch(c->display) >= 0);
    shm_commit(c, s, 40, 40);
    host_wait_popup(1);
    tick(c);
    xdg_popup_destroy(popup);
    xdg_surface_destroy(xs);
    wl_surface_destroy(s);
    sync_client(c);
    host_wait_popup(0);

    host_touch(0, 14, 18);
    while (c->downs < 1) assert(wl_display_dispatch(c->display) >= 0);
    host_bind(0, 0, 0);
    while (!c->cancelled) assert(wl_display_dispatch(c->display) >= 0);
    host_touch(4, 14, 18);
    host_bind(320, 200, 120);
    host_touch(0, 14, 18);
    while (c->downs < 2) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->cancelled == 1);
    host_touch(4, 14, 18);
    fixed_dialog(c, parent, top);
    wl_touch_release(touch);
    sync_client(c);

    host_desktop();
    shm_commit(c, c->surface, 320, 200); // deliberately no frame or presentation request
    host_wait_damage();
}

int main(void) {
    static const struct xdg_surface_listener xdg_listener = { .configure = configure };
    static const struct xdg_toplevel_listener top_listener = { .configure = size };
    static const struct zxdg_toplevel_decoration_v1_listener deco_listener = { .configure = deco_configure };
    alarm(15); /* A watchdog only. Ordering uses protocol replies and host callbacks. */
    setvbuf(stdout, NULL, _IOLBF, 0);
    struct client c = { .tick = 5100000000123456ULL };
    const char *path = host_start();
    connect_client(&c, path, 6);
    struct xdg_surface *x = xdg_wm_base_get_xdg_surface(c.wm, c.surface);
    struct xdg_toplevel *top = xdg_surface_get_toplevel(x);
    assert(!xdg_surface_add_listener(x, &xdg_listener, &c));
    assert(!xdg_toplevel_add_listener(top, &top_listener, &c));
    assert(c.deco_mgr);
    c.deco = zxdg_decoration_manager_v1_get_toplevel_decoration(c.deco_mgr, top);
    assert(!zxdg_toplevel_decoration_v1_add_listener(c.deco, &deco_listener, &c));
    zxdg_toplevel_decoration_v1_set_mode(c.deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE);
    wl_surface_commit(c.surface);
    sync_client(&c);
    if (c.deco) {
        zxdg_toplevel_decoration_v1_set_mode(c.deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
        sync_client(&c);
        assert(!c.deco_configures && !c.configures);
    }
    host_open();
    while (!c.configures) assert(wl_display_dispatch(c.display) >= 0);
    assert(c.configures == 1 && c.width == 320 && c.deco_configures == 1);
    assert(c.deco_mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    draw(&c, 1);
    zxdg_toplevel_decoration_v1_unset_mode(c.deco);
    while (c.configures < 2) assert(wl_display_dispatch(c.display) >= 0);
    assert(c.deco_mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    frames(&c);
    offset(path);
    remap(&c);
    transitions(&c, x, top);
    if (c.deco) zxdg_toplevel_decoration_v1_destroy(c.deco);
    xdg_toplevel_destroy(top);
    xdg_surface_destroy(x);
    sync_client(&c);
    disconnect_client(&c);
    host_stop();
    return 0;
}
