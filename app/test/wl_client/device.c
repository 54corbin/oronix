/* Real libwayland-client device tests: soft cursor caching/move-only vs refresh,
 * touch/stylus, pointer gestures/constraints, and HUD critical paths. */
#define _GNU_SOURCE
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "linux-dmabuf-v1-client-protocol.h"
#include "pointer-constraints-unstable-v1-client-protocol.h"
#include "pointer-gestures-unstable-v1-client-protocol.h"
#include "relative-pointer-unstable-v1-client-protocol.h"
#include "tablet-v2-client-protocol.h"
#include "device_host.h"

#define DRM_FORMAT_XRGB8888 0x34325258U

struct client {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_compositor *compositor;
    struct wl_subcompositor *subcomp;
    struct wl_shm *shm;
    struct wl_seat *seat;
    struct wl_pointer *pointer;
    struct xdg_wm_base *wm;
    struct zwp_linux_dmabuf_v1 *dmabuf;
    struct zwp_pointer_gestures_v1 *gestures;
    struct zwp_pointer_constraints_v1 *constraints;
    struct zwp_relative_pointer_manager_v1 *rel_mgr;
    struct zwp_tablet_manager_v2 *tablet_mgr;
    struct wl_surface *surface;
    struct xdg_surface *xdg;
    struct xdg_toplevel *top;

    int configures;
    uint32_t enter_serial;
    int ptr_enters, ptr_leaves, ptr_motions, ptr_btns;
    double ptr_x, ptr_y;
    uint32_t last_btn, last_btn_state;

    int touch_downs, touch_motions, touch_ups, touch_frames, touch_cancels;
    int last_touch_id;
    double touch_x, touch_y;

    int tablets_added, tools_added;
    struct zwp_tablet_v2 *tablet;
    struct zwp_tablet_tool_v2 *tools[2], *pen_tool, *eraser_tool;
    uint32_t tool_types[2];
    int pen_prox_in, pen_prox_out, pen_downs, pen_ups, pen_motions, pen_frames, pen_btns;
    int eraser_prox_in, eraser_prox_out;
    double pen_x, pen_y, pen_tilt_x, pen_tilt_y;
    uint32_t pen_pressure, pen_distance, pen_last_btn, pen_last_btn_state;

    int swipe_begin, swipe_update, swipe_end, swipe_cancelled;
    uint32_t swipe_fingers;
    double swipe_dx, swipe_dy;
    int pinch_begin, pinch_update, pinch_end, pinch_cancelled;
    double pinch_scale, pinch_rot;
    int hold_begin, hold_end, hold_cancelled;

    int confined, unconfined, locked, unlocked;
    int rel_events;
    double rel_dx, rel_dy;
};

static void sync_host(struct client *c) {
    assert(wl_display_roundtrip(c->display) >= 0);
    assert(wl_display_roundtrip(c->display) >= 0);
}

static void on_global(void *data, struct wl_registry *r, uint32_t name, const char *iface, uint32_t v) {
    struct client *c = data;
    (void)v;
    if (!strcmp(iface, "wl_compositor"))
        c->compositor = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    else if (!strcmp(iface, "wl_subcompositor"))
        c->subcomp = wl_registry_bind(r, name, &wl_subcompositor_interface, 1);
    else if (!strcmp(iface, "wl_shm"))
        c->shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    else if (!strcmp(iface, "wl_seat"))
        c->seat = wl_registry_bind(r, name, &wl_seat_interface, 5);
    else if (!strcmp(iface, "xdg_wm_base"))
        c->wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1);
    else if (!strcmp(iface, "zwp_linux_dmabuf_v1"))
        c->dmabuf = wl_registry_bind(r, name, &zwp_linux_dmabuf_v1_interface, 3);
    else if (!strcmp(iface, "zwp_pointer_gestures_v1"))
        c->gestures = wl_registry_bind(r, name, &zwp_pointer_gestures_v1_interface, 3);
    else if (!strcmp(iface, "zwp_pointer_constraints_v1"))
        c->constraints = wl_registry_bind(r, name, &zwp_pointer_constraints_v1_interface, 1);
    else if (!strcmp(iface, "zwp_relative_pointer_manager_v1"))
        c->rel_mgr = wl_registry_bind(r, name, &zwp_relative_pointer_manager_v1_interface, 1);
    else if (!strcmp(iface, "zwp_tablet_manager_v2"))
        c->tablet_mgr = wl_registry_bind(r, name, &zwp_tablet_manager_v2_interface, 1);
}

static void on_xdg_configure(void *data, struct xdg_surface *x, uint32_t serial) {
    struct client *c = data;
    c->configures++;
    xdg_surface_ack_configure(x, serial);
}
static void on_top_configure(void *data, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *s) {
    (void)data; (void)t; (void)w; (void)h; (void)s;
}
static void on_top_close(void *data, struct xdg_toplevel *t) { (void)data; (void)t; }

static void on_ptr_enter(void *data, struct wl_pointer *p, uint32_t serial, struct wl_surface *s,
                         wl_fixed_t x, wl_fixed_t y) {
    (void)p; (void)s;
    struct client *c = data;
    c->enter_serial = serial;
    c->ptr_enters++;
    c->ptr_x = wl_fixed_to_double(x);
    c->ptr_y = wl_fixed_to_double(y);
}
static void on_ptr_leave(void *data, struct wl_pointer *p, uint32_t serial, struct wl_surface *s) {
    (void)p; (void)serial; (void)s;
    ((struct client *)data)->ptr_leaves++;
}
static void on_ptr_motion(void *data, struct wl_pointer *p, uint32_t ms, wl_fixed_t x, wl_fixed_t y) {
    (void)p; (void)ms;
    struct client *c = data;
    c->ptr_motions++;
    c->ptr_x = wl_fixed_to_double(x);
    c->ptr_y = wl_fixed_to_double(y);
}
static void on_ptr_button(void *data, struct wl_pointer *p, uint32_t serial, uint32_t ms,
                          uint32_t button, uint32_t state) {
    (void)p; (void)serial; (void)ms;
    struct client *c = data;
    c->ptr_btns++;
    c->last_btn = button;
    c->last_btn_state = state;
}
static void on_ptr_axis(void *d, struct wl_pointer *p, uint32_t ms, uint32_t a, wl_fixed_t v) {
    (void)d; (void)p; (void)ms; (void)a; (void)v;
}
static void on_ptr_frame(void *d, struct wl_pointer *p) { (void)d; (void)p; }
static void on_ptr_axis_src(void *d, struct wl_pointer *p, uint32_t s) { (void)d; (void)p; (void)s; }
static void on_ptr_axis_stop(void *d, struct wl_pointer *p, uint32_t ms, uint32_t a) {
    (void)d; (void)p; (void)ms; (void)a;
}
static void on_ptr_axis_disc(void *d, struct wl_pointer *p, uint32_t a, int32_t v) {
    (void)d; (void)p; (void)a; (void)v;
}

static struct wl_buffer *make_shm_buf(struct client *c, int w, int h, uint32_t format, uint32_t fill) {
    int npix = w * h;
    int bytes = npix * 4;
    int fd = memfd_create("dev-shm", MFD_CLOEXEC);
    assert(fd >= 0 && !ftruncate(fd, bytes));
    uint32_t *map = mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    assert(map != MAP_FAILED);
    for (int i = 0; i < npix; i++) map[i] = fill;
    munmap(map, bytes);
    struct wl_shm_pool *pool = wl_shm_create_pool(c->shm, fd, bytes);
    close(fd);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, w, h, w * 4, format);
    wl_shm_pool_destroy(pool);
    return b;
}

static void commit_shm(struct client *c, struct wl_surface *s, int w, int h, uint32_t format, uint32_t fill) {
    struct wl_buffer *b = make_shm_buf(c, w, h, format, fill);
    wl_surface_attach(s, b, 0, 0);
    wl_surface_damage(s, 0, 0, w, h);
    wl_surface_commit(s);
    sync_host(c);
    wl_buffer_destroy(b);
}

/* ---- 1. Touch listeners ---- */
static void on_touch_down(void *data, struct wl_touch *t, uint32_t serial, uint32_t ms,
                          struct wl_surface *s, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    (void)t; (void)serial; (void)ms;
    struct client *c = data;
    assert(s == c->surface);
    c->touch_downs++;
    c->last_touch_id = id;
    c->touch_x = wl_fixed_to_double(x);
    c->touch_y = wl_fixed_to_double(y);
}
static void on_touch_up(void *data, struct wl_touch *t, uint32_t serial, uint32_t ms, int32_t id) {
    (void)t; (void)serial; (void)ms;
    struct client *c = data;
    c->touch_ups++;
    c->last_touch_id = id;
}
static void on_touch_motion(void *data, struct wl_touch *t, uint32_t ms, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    (void)t; (void)ms;
    struct client *c = data;
    c->touch_motions++;
    c->last_touch_id = id;
    c->touch_x = wl_fixed_to_double(x);
    c->touch_y = wl_fixed_to_double(y);
}
static void on_touch_frame(void *data, struct wl_touch *t) { (void)t; ((struct client *)data)->touch_frames++; }
static void on_touch_cancel(void *data, struct wl_touch *t) { (void)t; ((struct client *)data)->touch_cancels++; }
static void on_touch_shape(void *d, struct wl_touch *t, int32_t id, wl_fixed_t a, wl_fixed_t b) {
    (void)d; (void)t; (void)id; (void)a; (void)b;
}
static void on_touch_orient(void *d, struct wl_touch *t, int32_t id, wl_fixed_t o) {
    (void)d; (void)t; (void)id; (void)o;
}

/* ---- 2. Tablet v2 listeners ---- */
static void on_tool_type(void *data, struct zwp_tablet_tool_v2 *tool, uint32_t type) {
    struct client *c = data;
    for (int i = 0; i < 2; i++) if (c->tools[i] == tool) c->tool_types[i] = type;
    if (type == ZWP_TABLET_TOOL_V2_TYPE_PEN) c->pen_tool = tool;
    else if (type == ZWP_TABLET_TOOL_V2_TYPE_ERASER) c->eraser_tool = tool;
}
static void on_tool_serial(void *d, struct zwp_tablet_tool_v2 *t, uint32_t hi, uint32_t lo) { (void)d;(void)t;(void)hi;(void)lo; }
static void on_tool_hwid(void *d, struct zwp_tablet_tool_v2 *t, uint32_t hi, uint32_t lo) { (void)d;(void)t;(void)hi;(void)lo; }
static void on_tool_cap(void *d, struct zwp_tablet_tool_v2 *t, uint32_t cap) { (void)d;(void)t;(void)cap; }
static void on_tool_done(void *d, struct zwp_tablet_tool_v2 *t) { (void)d;(void)t; }
static void on_tool_removed(void *d, struct zwp_tablet_tool_v2 *t) { (void)d;(void)t; }
static void on_tool_prox_in(void *data, struct zwp_tablet_tool_v2 *tool, uint32_t serial,
                            struct zwp_tablet_v2 *tab, struct wl_surface *s) {
    (void)serial; (void)tab;
    struct client *c = data;
    assert(s == c->surface);
    if (tool == c->pen_tool) c->pen_prox_in++;
    else c->eraser_prox_in++;
}
static void on_tool_prox_out(void *data, struct zwp_tablet_tool_v2 *tool) {
    struct client *c = data;
    if (tool == c->pen_tool) c->pen_prox_out++;
    else c->eraser_prox_out++;
}
static void on_tool_down(void *data, struct zwp_tablet_tool_v2 *tool, uint32_t serial) {
    (void)tool; (void)serial;
    ((struct client *)data)->pen_downs++;
}
static void on_tool_up(void *data, struct zwp_tablet_tool_v2 *tool) {
    (void)tool;
    ((struct client *)data)->pen_ups++;
}
static void on_tool_motion(void *data, struct zwp_tablet_tool_v2 *tool, wl_fixed_t x, wl_fixed_t y) {
    (void)tool;
    struct client *c = data;
    c->pen_motions++;
    c->pen_x = wl_fixed_to_double(x);
    c->pen_y = wl_fixed_to_double(y);
}
static void on_tool_pressure(void *data, struct zwp_tablet_tool_v2 *tool, uint32_t p) {
    (void)tool; ((struct client *)data)->pen_pressure = p;
}
static void on_tool_distance(void *data, struct zwp_tablet_tool_v2 *tool, uint32_t d) {
    (void)tool; ((struct client *)data)->pen_distance = d;
}
static void on_tool_tilt(void *data, struct zwp_tablet_tool_v2 *tool, wl_fixed_t tx, wl_fixed_t ty) {
    (void)tool;
    struct client *c = data;
    c->pen_tilt_x = wl_fixed_to_double(tx);
    c->pen_tilt_y = wl_fixed_to_double(ty);
}
static void on_tool_rot(void *d, struct zwp_tablet_tool_v2 *t, wl_fixed_t r) { (void)d;(void)t;(void)r; }
static void on_tool_slider(void *d, struct zwp_tablet_tool_v2 *t, int32_t p) { (void)d;(void)t;(void)p; }
static void on_tool_wheel(void *d, struct zwp_tablet_tool_v2 *t, wl_fixed_t deg, int32_t clk) { (void)d;(void)t;(void)deg;(void)clk; }
static void on_tool_button(void *data, struct zwp_tablet_tool_v2 *tool, uint32_t serial, uint32_t btn, uint32_t state) {
    (void)tool; (void)serial;
    struct client *c = data;
    c->pen_btns++;
    c->pen_last_btn = btn;
    c->pen_last_btn_state = state;
}
static void on_tool_frame(void *data, struct zwp_tablet_tool_v2 *tool, uint32_t ms) {
    (void)tool; (void)ms;
    ((struct client *)data)->pen_frames++;
}

static const struct zwp_tablet_tool_v2_listener tool_listener = {
    .type = on_tool_type, .hardware_serial = on_tool_serial, .hardware_id_wacom = on_tool_hwid,
    .capability = on_tool_cap, .done = on_tool_done, .removed = on_tool_removed,
    .proximity_in = on_tool_prox_in, .proximity_out = on_tool_prox_out,
    .down = on_tool_down, .up = on_tool_up, .motion = on_tool_motion,
    .pressure = on_tool_pressure, .distance = on_tool_distance, .tilt = on_tool_tilt,
    .rotation = on_tool_rot, .slider = on_tool_slider, .wheel = on_tool_wheel,
    .button = on_tool_button, .frame = on_tool_frame,
};

static void on_tablet_added(void *data, struct zwp_tablet_seat_v2 *ts, struct zwp_tablet_v2 *tab) {
    (void)ts;
    struct client *c = data;
    c->tablets_added++;
    c->tablet = tab;
}
static void on_tool_added(void *data, struct zwp_tablet_seat_v2 *ts, struct zwp_tablet_tool_v2 *tool) {
    (void)ts;
    struct client *c = data;
    assert(c->tools_added < 2);
    c->tools[c->tools_added++] = tool;
    zwp_tablet_tool_v2_add_listener(tool, &tool_listener, c);
}
static void on_pad_added(void *d, struct zwp_tablet_seat_v2 *ts, struct zwp_tablet_pad_v2 *pad) {
    (void)d; (void)ts; (void)pad;
}

/* ---- 3. Gestures, constraints & relative pointer listeners ---- */
static void on_swipe_begin(void *data, struct zwp_pointer_gesture_swipe_v1 *s, uint32_t serial,
                           uint32_t ms, struct wl_surface *surf, uint32_t fingers) {
    (void)s; (void)serial; (void)ms; (void)surf;
    struct client *c = data;
    c->swipe_begin++;
    c->swipe_fingers = fingers;
}
static void on_swipe_update(void *data, struct zwp_pointer_gesture_swipe_v1 *s, uint32_t ms,
                            wl_fixed_t dx, wl_fixed_t dy) {
    (void)s; (void)ms;
    struct client *c = data;
    c->swipe_update++;
    c->swipe_dx = wl_fixed_to_double(dx);
    c->swipe_dy = wl_fixed_to_double(dy);
}
static void on_swipe_end(void *data, struct zwp_pointer_gesture_swipe_v1 *s, uint32_t serial,
                         uint32_t ms, int32_t cancelled) {
    (void)s; (void)serial; (void)ms;
    struct client *c = data;
    c->swipe_end++;
    c->swipe_cancelled = cancelled;
}

static void on_pinch_begin(void *data, struct zwp_pointer_gesture_pinch_v1 *p, uint32_t serial,
                           uint32_t ms, struct wl_surface *surf, uint32_t fingers) {
    (void)p; (void)serial; (void)ms; (void)surf; (void)fingers;
    ((struct client *)data)->pinch_begin++;
}
static void on_pinch_update(void *data, struct zwp_pointer_gesture_pinch_v1 *p, uint32_t ms,
                            wl_fixed_t dx, wl_fixed_t dy, wl_fixed_t scale, wl_fixed_t rot) {
    (void)p; (void)ms; (void)dx; (void)dy;
    struct client *c = data;
    c->pinch_update++;
    c->pinch_scale = wl_fixed_to_double(scale);
    c->pinch_rot = wl_fixed_to_double(rot);
}
static void on_pinch_end(void *data, struct zwp_pointer_gesture_pinch_v1 *p, uint32_t serial,
                         uint32_t ms, int32_t cancelled) {
    (void)p; (void)serial; (void)ms;
    struct client *c = data;
    c->pinch_end++;
    c->pinch_cancelled = cancelled;
}

static void on_hold_begin(void *data, struct zwp_pointer_gesture_hold_v1 *h, uint32_t serial,
                          uint32_t ms, struct wl_surface *surf, uint32_t fingers) {
    (void)h; (void)serial; (void)ms; (void)surf; (void)fingers;
    ((struct client *)data)->hold_begin++;
}
static void on_hold_end(void *data, struct zwp_pointer_gesture_hold_v1 *h, uint32_t serial,
                        uint32_t ms, int32_t cancelled) {
    (void)h; (void)serial; (void)ms;
    struct client *c = data;
    c->hold_end++;
    c->hold_cancelled = cancelled;
}

static void on_confined(void *data, struct zwp_confined_pointer_v1 *cp) { (void)cp; ((struct client *)data)->confined++; }
static void on_unconfined(void *data, struct zwp_confined_pointer_v1 *cp) { (void)cp; ((struct client *)data)->unconfined++; }
static void on_locked(void *data, struct zwp_locked_pointer_v1 *lp) { (void)lp; ((struct client *)data)->locked++; }
static void on_unlocked(void *data, struct zwp_locked_pointer_v1 *lp) { (void)lp; ((struct client *)data)->unlocked++; }
static void on_rel_motion(void *data, struct zwp_relative_pointer_v1 *rp, uint32_t hi, uint32_t lo,
                          wl_fixed_t dx, wl_fixed_t dy, wl_fixed_t udx, wl_fixed_t udy) {
    (void)rp; (void)hi; (void)lo; (void)udx; (void)udy;
    struct client *c = data;
    c->rel_events++;
    c->rel_dx = wl_fixed_to_double(dx);
    c->rel_dy = wl_fixed_to_double(dy);
}

/* ============================================================================
 * Suite 1: Soft cursor caching, move-only fast path, switching, hiding,
 *          scale/target/desktop/texture replacement & failure retry.
 * ============================================================================ */
static void test_cursor(struct client *c) {
    struct dev_gpu_stats s0, s1;
    float cx = 0, cy = 0;

    dev_host_focus(1);
    dev_host_soft_cursor(1);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == 1 && s0.last_rgba_w == 24 && s0.last_rgba_h == 24);
    assert(s0.last_rgba_target == 1 && s0.last_rgba_premul_ok == 1 && s0.last_rgba_nz > 0);
    assert(dev_host_cursor_pos(&cx, &cy) == 1 && cx == 160.f && cy == 100.f);

    /* Unchanged default arrow: moves must only call wlgpu_cursor_move, never present_rgba. */
    dev_host_pointer_delta(10, 12.f, -8.f);
    dev_host_pointer_delta(20, -4.f, 15.f);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba);
    assert(s1.cursor_move == s0.cursor_move + 2);
    assert(s1.last_move_visible == 1 && s1.last_move_target == 1 && s1.last_move_dw == 24);

    /* Custom client cursor: upload once, move-only thereafter, then replace same-size texture. */
    struct wl_surface *cur = wl_compositor_create_surface(c->compositor);
    wl_pointer_set_cursor(c->pointer, c->enter_serial, cur, 3, 4);
    commit_shm(c, cur, 16, 16, WL_SHM_FORMAT_ARGB8888, 0xff112233U); /* BGRA -> RGBA 0xff332211 */
    dev_host_pointer(0, 30, 80.f, 60.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba + 1);
    assert(s0.last_rgba_w == 16 && s0.last_rgba_h == 16 && s0.last_rgba_first_px == 0xff332211U);
    assert(s0.last_rgba_dx == 77 && s0.last_rgba_dy == 56);

    dev_host_pointer(0, 40, 90.f, 70.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba && s1.cursor_move == s0.cursor_move + 1);
    assert(s1.last_move_dx == 87 && s1.last_move_dy == 66);

    /* Hotspot-only update on same cursor surface: move-only, zero upload. */
    wl_pointer_set_cursor(c->pointer, c->enter_serial, cur, 6, 8);
    dev_host_pointer(0, 45, 90.f, 70.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.cursor_move == s1.cursor_move + 1);
    assert(s0.last_move_dx == 84 && s0.last_move_dy == 62);

    /* Same-size texture replacement: refcounted c->pix prevents pointer reuse -> must re-upload. */
    commit_shm(c, cur, 16, 16, WL_SHM_FORMAT_ARGB8888, 0xff445566U); /* BGRA -> RGBA 0xff665544 */
    dev_host_pointer(0, 50, 95.f, 75.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba + 1 && s1.last_rgba_first_px == 0xff665544U);

    dev_host_pointer(0, 55, 100.f, 80.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.cursor_move == s1.cursor_move + 1);

    /* Hide via set_cursor(NULL), repeated move stays hidden (no redundant hides), restore -> upload. */
    wl_pointer_set_cursor(c->pointer, c->enter_serial, NULL, 0, 0);
    sync_host(c);
    dev_host_pointer(0, 60, 110.f, 80.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba && s1.cursor_move == s0.cursor_move + 1);
    assert(s1.last_move_visible == 0 && dev_host_cursor_pos(&cx, &cy) == 0);

    dev_host_pointer(0, 65, 115.f, 85.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.cursor_move == s1.cursor_move);

    /* Restore default arrow by setting an empty surface then destroying it. */
    wl_pointer_set_cursor(c->pointer, c->enter_serial, cur, 0, 0);
    wl_surface_destroy(cur);
    sync_host(c);
    dev_host_pointer(0, 70, 120.f, 90.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba + 1 && s1.last_rgba_w == 24 && s1.last_rgba_h == 24);

    /* Scale change (120 -> 240 -> 120) on SAME target: arrow size changes 24 -> 48 -> 24. */
    dev_host_bind(1, 320, 200, 240);
    sync_host(c);
    dev_host_pointer(0, 80, 130.f, 90.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba + 1 && s0.last_rgba_w == 48 && s0.last_rgba_h == 48);

    dev_host_pointer(0, 85, 135.f, 95.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba && s1.cursor_move == s0.cursor_move + 1);
    assert(s1.last_move_dw == 48 && s1.last_move_dh == 48);

    dev_host_bind(1, 320, 200, 120);
    sync_host(c);
    dev_host_pointer(0, 90, 140.f, 95.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba + 1 && s0.last_rgba_w == 24 && s0.last_rgba_h == 24);

    /* Target switch (target1 -> target2 -> target1): must upload on new target, then move-only. */
    dev_host_bind(2, 320, 200, 120);
    sync_host(c);
    dev_host_pointer(0, 95, 100.f, 100.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba + 1 && s1.last_rgba_target == 2);

    dev_host_pointer(0, 100, 105.f, 105.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.cursor_move == s1.cursor_move + 1);
    assert(s0.last_move_target == 2);

    dev_host_bind(1, 320, 200, 120);
    sync_host(c);

    /* Failure & retry: failed wlgpu_present_rgba must NOT cache upload; retry succeeds then move-only. */
    dev_host_set_present_rgba_rc(0);
    dev_host_pointer(0, 105, 100.f, 100.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba + 1 && s1.cursor_move == s0.cursor_move);

    dev_host_pointer(0, 110, 110.f, 100.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba + 1 && s0.cursor_move == s1.cursor_move);

    dev_host_set_present_rgba_rc(1);
    dev_host_pointer(0, 115, 120.f, 100.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba + 1 && s1.cursor_move == s0.cursor_move);

    dev_host_pointer(0, 120, 125.f, 105.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.cursor_move == s1.cursor_move + 1);

    /* Desktop cursor: hardware cursor move-only, hide/re-show, failure retry, target switch & soft fallback. */
    dev_host_desktop_open(3);
    dev_host_desktop_cursor(40.f, 50.f, 1, 1); /* WL_DESK_CURSOR_ARROW on desk_cur1 */
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba + 1 && s1.last_rgba_target == 3 && s1.desk_soft_vis == 0);

    dev_host_desktop_cursor(60.f, 70.f, 1, 1);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.cursor_move == s1.cursor_move + 1);
    assert(s0.last_move_target == 3 && s0.last_move_visible == 1);

    dev_host_desktop_cursor(60.f, 70.f, 1, 0); /* hide */
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba && s1.cursor_move == s0.cursor_move + 1 && s1.last_move_visible == 0);

    dev_host_desktop_cursor(65.f, 75.f, 1, 1); /* re-show same cached arrow -> move-only! */
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.cursor_move == s1.cursor_move + 1 && s0.last_move_visible == 1);

    /* Switch desktop cursor target in-place (desk_cur1 -> desk_cur2) with failure then retry. */
    dev_host_desktop_replace(4);
    dev_host_set_present_rgba_rc(0);
    dev_host_desktop_cursor(20.f, 30.f, 1, 1);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba + 1);
    dev_host_set_present_rgba_rc(1);
    dev_host_desktop_cursor(25.f, 35.f, 1, 1);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba + 1 && s0.last_rgba_target == 4);
    dev_host_desktop_cursor(30.f, 40.f, 1, 1);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba && s1.cursor_move == s0.cursor_move + 1);

    /* Switch desktop cursor to NULL cursorParentSurface -> destroys hw cursor & uses soft fallback. */
    dev_host_desktop_replace(0);
    dev_host_desktop_cursor(77.f, 88.f, 1, 1);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.destroy > s1.destroy && s0.desk_soft_vis == 1);
    assert(s0.desk_soft_x == 77.f && s0.desk_soft_y == 88.f);
    /* Client-hidden cursor must stay hidden in desktop soft fallback too. */
    wl_pointer_set_cursor(c->pointer, c->enter_serial, NULL, 0, 0);
    sync_host(c);
    dev_host_desktop_cursor(80.f, 90.f, 0, 1); /* WL_DESK_CURSOR_CLIENT */
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.desk_soft_vis == 0);
    struct wl_surface *cur2 = wl_compositor_create_surface(c->compositor);
    wl_pointer_set_cursor(c->pointer, c->enter_serial, cur2, 1, 1);
    wl_surface_destroy(cur2);
    sync_host(c);
    dev_host_desktop_cursor(77.f, 88.f, 1, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.desk_soft_vis == 0);
    dev_host_desktop_close();
    puts("PASS test_cursor");
}

/* ============================================================================
 * Suite 2: Touch (pointer fallback + real wl_touch) and Tablet v2 (pen/eraser + reticle).
 * ============================================================================ */
static void test_touch_and_tablet(struct client *c) {
    struct dev_caps caps;
    dev_host_caps(&caps);
    assert(!caps.touch && !caps.tablet);

    /* Without wl_touch bound, logical touch falls back to wl_pointer. */
    int btns_before = c->ptr_btns;
    dev_host_touch_logical(0, 100, 1, 50.f, 40.f);
    dev_host_touch_logical(2, 110, 1, 50.f, 40.f);
    sync_host(c);
    assert(c->ptr_btns >= btns_before + 2 && c->last_btn == 0x110);

    /* Bind wl_touch: multi-touch down, motion, up, cancel. */
    static const struct wl_touch_listener tl = {
        .down = on_touch_down, .up = on_touch_up, .motion = on_touch_motion,
        .frame = on_touch_frame, .cancel = on_touch_cancel,
        .shape = on_touch_shape, .orientation = on_touch_orient,
    };
    struct wl_touch *touch = wl_seat_get_touch(c->seat);
    wl_touch_add_listener(touch, &tl, c);
    sync_host(c);
    dev_host_caps(&caps);
    assert(caps.touch == 1);

    dev_host_touch(0, 120, 1, 30.f, 40.f);
    dev_host_touch(0, 120, 2, 60.f, 70.f);
    dev_host_touch(3, 120, 0, 0.f, 0.f);
    dev_host_touch(1, 130, 1, 45.f, 55.f);
    dev_host_touch(3, 130, 0, 0.f, 0.f);
    dev_host_touch(2, 140, 1, 45.f, 55.f);
    dev_host_touch(3, 140, 0, 0.f, 0.f);
    dev_host_touch(4, 150, 2, 0.f, 0.f);
    sync_host(c);
    assert(c->touch_downs == 2 && c->touch_motions == 1 && c->touch_ups == 1);
    assert(c->touch_frames >= 3 && c->touch_cancels == 1);
    assert(fabs(c->touch_x - 45.0) < 0.5 && fabs(c->touch_y - 55.0) < 0.5);
    wl_touch_release(touch);
    sync_host(c);

    /* Tablet v2: pen + eraser tools, pressure/distance/tilt/buttons + reticle cache/move-only. */
    static const struct zwp_tablet_seat_v2_listener tsl = {
        .tablet_added = on_tablet_added, .tool_added = on_tool_added, .pad_added = on_pad_added,
    };
    struct zwp_tablet_seat_v2 *tseat = zwp_tablet_manager_v2_get_tablet_seat(c->tablet_mgr, c->seat);
    zwp_tablet_seat_v2_add_listener(tseat, &tsl, c);
    sync_host(c);
    assert(c->tablets_added == 1 && c->tools_added == 2);
    assert(c->pen_tool && c->eraser_tool && c->pen_tool != c->eraser_tool);
    dev_host_caps(&caps);
    assert(caps.tablet == 1);

    dev_host_tablet_mode(1); /* WL_TABLET_CURSOR_RETICLE */
    sync_host(c);
    struct dev_gpu_stats s0, s1;
    dev_host_gpu_stats(&s0);

    /* Pen proximity-in + down + tilt + pressure + button 0 -> uploads reticle once. */
    dev_host_tablet(1, 0, 200, 120.f, 80.f, 0.5f, 0.25f, 15.f, -10.f, 1);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba + 1 && s1.last_rgba_w == 24 && s1.last_rgba_center_px != 0);
    assert(c->pen_prox_in == 1 && c->pen_downs == 1 && c->pen_motions >= 1 && c->pen_frames >= 1);
    assert(c->pen_pressure > 30000 && c->pen_pressure < 36000);
    assert(c->pen_distance > 15000 && c->pen_distance < 18000);
    assert(fabs(c->pen_tilt_x - 15.0) < 0.5 && fabs(c->pen_tilt_y + 10.0) < 0.5);
    assert(c->pen_last_btn == 0x14b && c->pen_last_btn_state == 1);

    /* Pen drag: reticle already uploaded -> move-only! */
    dev_host_tablet(2, 0, 210, 140.f, 90.f, 0.75f, 0.0f, 5.f, 5.f, 3);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.cursor_move == s1.cursor_move + 1);
    assert(c->pen_last_btn == 0x14c && c->pen_last_btn_state == 1);

    /* Pen up + switch to eraser -> pen gets proximity_out, eraser gets proximity_in. */
    dev_host_tablet(3, 0, 220, 140.f, 90.f, 0.0f, 0.1f, 0.f, 0.f, 0);
    dev_host_tablet(0, 1, 230, 150.f, 95.f, 0.0f, 0.2f, 0.f, 0.f, 0);
    sync_host(c);
    assert(c->pen_ups == 1 && c->pen_prox_out == 1 && c->eraser_prox_in == 1);

    /* Proximity out hides reticle, re-entry re-shows via move-only, pointer switches back to arrow. */
    dev_host_gpu_stats(&s0);
    dev_host_tablet(4, 1, 240, 0.f, 0.f, 0.f, 0.f, 0.f, 0.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(c->eraser_prox_out == 1 && s1.present_rgba == s0.present_rgba);
    assert(s1.cursor_move == s0.cursor_move + 1 && s1.last_move_visible == 0);

    dev_host_tablet(0, 0, 250, 100.f, 60.f, 0.f, 0.2f, 0.f, 0.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s0);
    assert(s0.present_rgba == s1.present_rgba && s0.cursor_move == s1.cursor_move + 1 && s0.last_move_visible == 1);
    dev_host_tablet(4, 0, 255, 0.f, 0.f, 0.f, 0.f, 0.f, 0.f, 0);
    dev_host_pointer(0, 260, 110.f, 65.f, 0);
    sync_host(c);
    dev_host_gpu_stats(&s1);
    assert(s1.present_rgba == s0.present_rgba + 1);

    for (int i = 0; i < 2; i++) zwp_tablet_tool_v2_destroy(c->tools[i]);
    zwp_tablet_v2_destroy(c->tablet);
    zwp_tablet_seat_v2_destroy(tseat);
    sync_host(c);
    puts("PASS test_touch_and_tablet");
}

/* ============================================================================
 * Suite 3: Pointer gestures (swipe/pinch/hold/cancel) & constraints (confined/locked/relative).
 * ============================================================================ */
static void test_gestures_and_constraints(struct client *c) {
    struct dev_caps caps;
    dev_host_caps(&caps);
    assert(!caps.gestures && !caps.pinch && !caps.constraint);

    static const struct zwp_pointer_gesture_swipe_v1_listener swl = {
        .begin = on_swipe_begin, .update = on_swipe_update, .end = on_swipe_end,
    };
    static const struct zwp_pointer_gesture_pinch_v1_listener pnl = {
        .begin = on_pinch_begin, .update = on_pinch_update, .end = on_pinch_end,
    };
    static const struct zwp_pointer_gesture_hold_v1_listener hdl = {
        .begin = on_hold_begin, .end = on_hold_end,
    };
    struct zwp_pointer_gesture_swipe_v1 *swipe = zwp_pointer_gestures_v1_get_swipe_gesture(c->gestures, c->pointer);
    struct zwp_pointer_gesture_pinch_v1 *pinch = zwp_pointer_gestures_v1_get_pinch_gesture(c->gestures, c->pointer);
    struct zwp_pointer_gesture_hold_v1 *hold = zwp_pointer_gestures_v1_get_hold_gesture(c->gestures, c->pointer);
    zwp_pointer_gesture_swipe_v1_add_listener(swipe, &swl, c);
    zwp_pointer_gesture_pinch_v1_add_listener(pinch, &pnl, c);
    zwp_pointer_gesture_hold_v1_add_listener(hold, &hdl, c);
    sync_host(c);
    dev_host_caps(&caps);
    assert(caps.gestures == 1 && caps.pinch == 1);

    /* Swipe begin -> update -> end */
    dev_host_gesture(1, 0, 300, 3, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0);
    dev_host_gesture(1, 1, 310, 3, 100.f, 80.f, 12.f, -6.f, 1.f, 0.f, 0);
    dev_host_gesture(1, 2, 320, 3, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0);
    sync_host(c);
    assert(c->swipe_begin == 1 && c->swipe_fingers == 3 && c->swipe_update == 1 && c->swipe_end == 1 && !c->swipe_cancelled);
    assert(fabs(c->swipe_dx - 12.0) < 0.5 && fabs(c->swipe_dy + 6.0) < 0.5);

    /* Pinch at cursor: begin -> update -> end */
    dev_host_gesture(2, 0, 330, 2, 0.f, 0.f, 0.f, 0.f, 1.f, 0.f, 1);
    dev_host_gesture(2, 1, 340, 2, 0.f, 0.f, 2.f, 3.f, 1.5f, 22.5f, 1);
    dev_host_gesture(2, 2, 350, 2, 0.f, 0.f, 0.f, 0.f, 1.5f, 22.5f, 1);
    sync_host(c);
    assert(c->pinch_begin == 1 && c->pinch_update == 1 && c->pinch_end == 1 && !c->pinch_cancelled);
    assert(fabs(c->pinch_scale - 1.5) < 0.05 && fabs(c->pinch_rot - 22.5) < 0.5);

    /* Hold cancel + blur auto-cancel of active swipe */
    dev_host_gesture(3, 0, 360, 4, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0);
    dev_host_gesture(3, 3, 370, 4, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0);
    dev_host_gesture(1, 0, 380, 3, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0);
    sync_host(c);
    dev_host_focus(0);
    sync_host(c);
    assert(c->hold_begin == 1 && c->hold_end == 1 && c->hold_cancelled == 1);
    assert(c->swipe_end == 2 && c->swipe_cancelled == 1);

    /* Confined pointer constraint */
    dev_host_focus(1);
    dev_host_pointer(0, 400, 60.f, 50.f, 0);
    sync_host(c);

    static const struct zwp_confined_pointer_v1_listener cpl = { .confined = on_confined, .unconfined = on_unconfined };
    struct wl_region *reg = wl_compositor_create_region(c->compositor);
    wl_region_add(reg, 20, 20, 100, 80);
    struct zwp_confined_pointer_v1 *cp = zwp_pointer_constraints_v1_confine_pointer(
        c->constraints, c->surface, c->pointer, reg, ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_PERSISTENT);
    wl_region_destroy(reg);
    zwp_confined_pointer_v1_add_listener(cp, &cpl, c);
    sync_host(c);
    assert(c->confined == 1);
    dev_host_caps(&caps);
    assert(caps.constraint == 1 && caps.locked == 0);

    dev_host_pointer(0, 410, 260.f, 180.f, 0);
    sync_host(c);
    assert(c->ptr_x >= 20.0 && c->ptr_x <= 120.0 && c->ptr_y >= 20.0 && c->ptr_y <= 100.0);
    zwp_confined_pointer_v1_destroy(cp);
    sync_host(c);
    dev_host_caps(&caps);
    assert(caps.constraint == 0);

    /* Locked pointer + relative motion + unlock */
    static const struct zwp_relative_pointer_v1_listener rpl = { .relative_motion = on_rel_motion };
    static const struct zwp_locked_pointer_v1_listener lpl = { .locked = on_locked, .unlocked = on_unlocked };
    struct zwp_relative_pointer_v1 *rp = zwp_relative_pointer_manager_v1_get_relative_pointer(c->rel_mgr, c->pointer);
    zwp_relative_pointer_v1_add_listener(rp, &rpl, c);
    struct zwp_locked_pointer_v1 *lp = zwp_pointer_constraints_v1_lock_pointer(
        c->constraints, c->surface, c->pointer, NULL, ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_PERSISTENT);
    zwp_locked_pointer_v1_add_listener(lp, &lpl, c);
    sync_host(c);
    dev_host_wait_ptr_lock(1);
    assert(c->locked == 1);
    dev_host_caps(&caps);
    assert(caps.constraint == 1 && caps.locked == 1);

    double frozen_x = c->ptr_x, frozen_y = c->ptr_y;
    dev_host_pointer_relative(14.f, -7.f, 50000);
    sync_host(c);
    assert(c->rel_events == 1 && fabs(c->rel_dx - 14.0) < 0.5 && fabs(c->rel_dy + 7.0) < 0.5);

    dev_host_pointer_delta(420, 9.f, 4.f);
    sync_host(c);
    assert(c->rel_events == 2 && fabs(c->rel_dx - 9.0) < 0.5 && fabs(c->rel_dy - 4.0) < 0.5);
    assert(fabs(c->ptr_x - frozen_x) < 0.5 && fabs(c->ptr_y - frozen_y) < 0.5);

    dev_host_pointer_unlock();
    sync_host(c);
    dev_host_wait_ptr_lock(0);
    assert(c->unlocked == 1);
    dev_host_caps(&caps);
    assert(caps.constraint == 0 && caps.locked == 0);

    zwp_locked_pointer_v1_destroy(lp);
    zwp_relative_pointer_v1_destroy(rp);
    zwp_pointer_gesture_hold_v1_destroy(hold);
    zwp_pointer_gesture_pinch_v1_destroy(pinch);
    zwp_pointer_gesture_swipe_v1_destroy(swipe);
    sync_host(c);
    puts("PASS test_gestures_and_constraints");
}

/* ============================================================================
 * Suite 4: HUD critical paths (enable/disable, SHM/DMABUF, subsurface, flags, reset).
 * ============================================================================ */
static void test_hud(struct client *c) {
    assert(dev_host_hud_stats(1) == 0); /* unknown winId -> 0 */

    /* Disabled by default: commits must not advance HUD counters. */
    commit_shm(c, c->surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff102030U);
    uint64_t st = dev_host_hud_stats(0);
    assert(((st >> 62) & 1U) == 1U && ((st >> 57) & 1U) == 1U);
    assert((st & 0xffffffU) == 0 && ((st >> 24) & 0xffffffU) == 0);
    assert(((st >> 48) & 3U) == 0 && ((st >> 50) & 3U) == 0 && ((st >> 58) & 1U) == 0);

    /* Enable HUD: SHM toplevel + SHM subsurface. */
    dev_host_hud_enable(1);
    commit_shm(c, c->surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff203040U);
    commit_shm(c, c->surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff304050U);
    st = dev_host_hud_stats(0);
    assert((st & 0xffffffU) == 2 && ((st >> 48) & 3U) == 2); /* WL_HUD_MODE_SC_SHM */
    assert(((st >> 24) & 0xffffffU) == 0 && ((st >> 58) & 1U) == 0);

    struct wl_surface *sub_s = wl_compositor_create_surface(c->compositor);
    struct wl_subsurface *sub = wl_subcompositor_get_subsurface(c->subcomp, sub_s, c->surface);
    wl_subsurface_set_desync(sub);
    struct wl_buffer *sub_b = make_shm_buf(c, 40, 30, WL_SHM_FORMAT_ARGB8888, 0xffabcdefU);
    wl_surface_attach(sub_s, sub_b, 0, 0);
    wl_surface_damage(sub_s, 0, 0, 40, 30);
    wl_surface_commit(sub_s);
    wl_surface_commit(c->surface);
    sync_host(c);
    wl_buffer_destroy(sub_b);
    st = dev_host_hud_stats(0);
    assert(((st >> 24) & 0xffffffU) >= 1 && ((st >> 50) & 3U) == 2 && ((st >> 58) & 1U) == 1);

    /* DMABUF toplevel + GPU capability bits (driver_mode=1 Turnip, ubwc=1, sync=cap|export). */
    dev_host_set_gpu_caps(1, 1, 3);
    int dfd = memfd_create("dev-dma", MFD_CLOEXEC);
    assert(dfd >= 0 && !ftruncate(dfd, 320 * 200 * 4));
    struct zwp_linux_buffer_params_v1 *params = zwp_linux_dmabuf_v1_create_params(c->dmabuf);
    zwp_linux_buffer_params_v1_add(params, dfd, 0, 0, 320 * 4, 0, 0);
    struct wl_buffer *dbuf = zwp_linux_buffer_params_v1_create_immed(params, 320, 200, DRM_FORMAT_XRGB8888, 0);
    zwp_linux_buffer_params_v1_destroy(params);
    close(dfd);
    wl_surface_attach(c->surface, dbuf, 0, 0);
    wl_surface_damage(c->surface, 0, 0, 320, 200);
    wl_surface_commit(c->surface);
    sync_host(c);
    wl_buffer_destroy(dbuf);

    st = dev_host_hud_stats(0);
    uint32_t top_cnt = (uint32_t)(st & 0xffffffU);
    uint32_t sub_cnt = (uint32_t)((st >> 24) & 0xffffffU);
    assert(top_cnt == 3 && ((st >> 48) & 3U) == 1); /* WL_HUD_MODE_DMABUF */
    assert(((st >> 52) & 1U) == 1 && ((st >> 53) & 1U) == 1);
    assert(((st >> 54) & 3U) == 3 && ((st >> 59) & 7U) == 1);

    /* Disable -> commit ignored -> re-enable clears mode bits while preserving counts. */
    dev_host_hud_enable(0);
    commit_shm(c, c->surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff405060U);
    st = dev_host_hud_stats(0);
    assert((st & 0xffffffU) == top_cnt);

    dev_host_hud_enable(1);
    st = dev_host_hud_stats(0);
    assert((st & 0xffffffU) == top_cnt && ((st >> 24) & 0xffffffU) == sub_cnt);
    assert(((st >> 48) & 3U) == 0 && ((st >> 50) & 3U) == 0 && ((st >> 58) & 1U) == 0);

    commit_shm(c, c->surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff506070U);
    st = dev_host_hud_stats(0);
    assert((st & 0xffffffU) == top_cnt + 1 && ((st >> 48) & 3U) == 2);

    dev_host_hud_enable(0);
    wl_subsurface_destroy(sub);
    wl_surface_destroy(sub_s);
    sync_host(c);
    puts("PASS test_hud");
}

int main(void) {
    static const struct wl_registry_listener reg_l = { .global = on_global };
    static const struct xdg_surface_listener xdg_l = { .configure = on_xdg_configure };
    static const struct xdg_toplevel_listener top_l = { .configure = on_top_configure, .close = on_top_close };
    static const struct wl_pointer_listener ptr_l = {
        .enter = on_ptr_enter, .leave = on_ptr_leave, .motion = on_ptr_motion, .button = on_ptr_button,
        .axis = on_ptr_axis, .frame = on_ptr_frame, .axis_source = on_ptr_axis_src,
        .axis_stop = on_ptr_axis_stop, .axis_discrete = on_ptr_axis_disc,
    };

    alarm(15);
    setvbuf(stdout, NULL, _IOLBF, 0);
    struct client c = {0};
    const char *path = dev_host_start();
    c.display = wl_display_connect(path);
    assert(c.display);
    c.registry = wl_display_get_registry(c.display);
    wl_registry_add_listener(c.registry, &reg_l, &c);
    sync_host(&c);
    assert(c.compositor && c.subcomp && c.shm && c.seat && c.wm && c.dmabuf &&
           c.gestures && c.constraints && c.rel_mgr && c.tablet_mgr);

    c.pointer = wl_seat_get_pointer(c.seat);
    wl_pointer_add_listener(c.pointer, &ptr_l, &c);
    c.surface = wl_compositor_create_surface(c.compositor);
    c.xdg = xdg_wm_base_get_xdg_surface(c.wm, c.surface);
    c.top = xdg_surface_get_toplevel(c.xdg);
    xdg_surface_add_listener(c.xdg, &xdg_l, &c);
    xdg_toplevel_add_listener(c.top, &top_l, &c);
    wl_surface_commit(c.surface);
    assert(wl_display_flush(c.display) >= 0);

    dev_host_open();
    while (!c.configures) assert(wl_display_dispatch(c.display) >= 0);
    commit_shm(&c, c.surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff010203U);

    test_cursor(&c);
    test_touch_and_tablet(&c);
    test_gestures_and_constraints(&c);
    test_hud(&c);

    xdg_toplevel_destroy(c.top);
    xdg_surface_destroy(c.xdg);
    wl_surface_destroy(c.surface);
    wl_pointer_release(c.pointer);
    zwp_tablet_manager_v2_destroy(c.tablet_mgr);
    zwp_relative_pointer_manager_v1_destroy(c.rel_mgr);
    zwp_pointer_constraints_v1_destroy(c.constraints);
    zwp_pointer_gestures_v1_destroy(c.gestures);
    zwp_linux_dmabuf_v1_destroy(c.dmabuf);
    xdg_wm_base_destroy(c.wm);
    wl_seat_release(c.seat);
    wl_shm_destroy(c.shm);
    wl_subcompositor_destroy(c.subcomp);
    wl_compositor_destroy(c.compositor);
    wl_registry_destroy(c.registry);
    assert(wl_display_roundtrip(c.display) >= 0);
    wl_display_disconnect(c.display);
    dev_host_stop();
    puts("ALL device tests PASSED");
    return 0;
}
