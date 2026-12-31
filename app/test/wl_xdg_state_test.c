/* Configure serials, mapping cycles and the independent Android target lifetime. */
#include "wl_test_harness.h"
#include <assert.h>

enum { SURF = 20, XDG = 21, TOP = 22, BUF = 31 };

static struct wl_win *toplevel(uint32_t id) {
    wl_test_dispatch_u32_1(0, 3, 0, id);
    wl_test_dispatch_u32_2(0, 4, 2, id + 1, id);
    wl_test_dispatch_u32_1(0, id + 1, 1, id + 2);
    return &g_wins[surf_get(&g_clients[0], id)->win_idx];
}

static struct wl_win *setup(int *peer) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    wl_test_setup_client(0, peer);
    wl_test_dispatch_u32_1(0, 1, 1, 2);
    wl_test_dispatch_bind(0, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_dispatch_bind(0, 2, G_XDG_BASE, "xdg_wm_base", 3, 4);
    wl_test_dispatch_bind(0, 2, G_SHM, "wl_shm", 1, 5);
    wl_test_dispatch_bind(0, 2, G_SEAT, "wl_seat", 5, 6);
    wl_test_dispatch_u32_1(0, 6, 0, 7);
    wl_test_dispatch_u32_1(0, 6, 1, 8);
    wl_test_dispatch_bind(0, 2, G_OUTPUT, "wl_output", 4, 9);
    wl_test_dispatch_bind(0, 2, G_PRESENTATION, "wp_presentation", 1, 10);
    wl_test_create_shm_buf(0, 5, 30, BUF, 64, 64, 1, 0xff442233, 1, 0);
    return toplevel(SURF);
}

static void bind_target(struct wl_win *w, ANativeWindow *target, int flags) {
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, w->win_id, (jobject)target, 320, 200, 320, 200, 120, flags));
}

static void expect_error(int peer, uint32_t code) {
    wl_test_drain_client_out(0, peer);
    int i = wl_test_find_ev(1, 0, 0);
    assert(g_clients[0].dead && i >= 0);
    assert(g_wl_evs[i].args[0] == XDG && g_wl_evs[i].args[1] == code);
    wl_test_teardown_client(0, peer);
}

static void commit(void) { wl_test_dispatch(0, SURF, 6, NULL); }
static void submit(uint32_t id) { wl_test_attach_commit(0, SURF, id, 0, 0, 0); }
static void ack(uint32_t serial) { wl_test_dispatch_u32_1(0, XDG, 4, serial); }

static uint32_t last_configure(int peer) {
    wl_test_clear_evs();
    wl_test_drain_client_out(0, peer);
    int i = wl_test_find_last_ev(XDG, 0);
    assert(i > wl_test_find_last_ev(TOP, 0) && i > 0);
    return g_wl_evs[i].args[0];
}

static void test_ack_order(void) {
    ANativeWindow nw = {1};
    int peer;
    struct wl_win *w = setup(&peer);
    commit();
    assert(win_host_opened(w) && win_needs_initial_configure(w));
    uint32_t serials[24];
    for (int i = 0; i < 24; i++) {
        bind_target(w, &nw, 0);
        serials[i] = last_configure(peer);
    }
    ack(serials[7]);
    ack(serials[17]);
    assert(!win_is_mapped(w) && w->xdg->pending_len == 6);
    submit(BUF);
    assert(win_is_mapped(w) && w->xdg->committed_ack.serial == serials[17]);
    commit();
    assert(win_is_mapped(w) && w->gpu);
    ack(serials[16]);
    expect_error(peer, XDG_SURFACE_ERROR_INVALID_SERIAL);

    w = setup(&peer);
    commit();
    bind_target(w, &nw, 0);
    uint32_t serial = last_configure(peer);
    ack(serial);
    ack(serial);
    expect_error(peer, XDG_SURFACE_ERROR_INVALID_SERIAL);

    w = setup(&peer);
    commit();
    bind_target(w, &nw, 0);
    ack(0);
    expect_error(peer, XDG_SURFACE_ERROR_INVALID_SERIAL);

    w = setup(&peer);
    commit();
    bind_target(w, &nw, 0);
    bind_target(w, &nw, 0);
    /* Simulate serial wrap without changing the compositor's global serial. */
    w->xdg->pending_cfgs[0].serial = UINT32_MAX;
    w->xdg->pending_cfgs[1].serial = 1;
    ack(1);
    assert(!g_clients[0].dead && !w->xdg->pending_len);
    ack(UINT32_MAX);
    expect_error(peer, XDG_SURFACE_ERROR_INVALID_SERIAL);
}

static void test_handshake(void) {
    ANativeWindow nw = {2};
    int peer;
    setup(&peer);
    wl_test_dispatch_u32_3(0, SURF, 1, BUF, 0, 0);
    expect_error(peer, XDG_SURFACE_ERROR_UNCONFIGURED_BUFFER);

    struct wl_win *w = setup(&peer);
    commit();
    bind_target(w, &nw, 0);
    submit(BUF);
    expect_error(peer, XDG_SURFACE_ERROR_UNCONFIGURED_BUFFER);

    /* A resize may cross unmap on the wire. Its ack is legal but cannot
     * substitute for the next initial configure, even on the same target. */
    for (int valid = 0; valid <= 1; valid++) {
        w = setup(&peer);
        commit();
        bind_target(w, &nw, 0);
        ack(last_configure(peer));
        commit(); /* ack can be applied before a buffer arrives */
        assert(!win_is_mapped(w));
        submit(BUF);
        bind_target(w, &nw, 0);
        uint32_t old = last_configure(peer);
        assert(win_is_mapped(w));
        submit(0);
        commit();
        uint32_t fresh = last_configure(peer);
        assert(old != fresh);
        ack(old);
        assert(!g_clients[0].dead && !win_is_mapped(w));
        if (valid) ack(fresh);
        submit(BUF);
        if (!valid) expect_error(peer, XDG_SURFACE_ERROR_UNCONFIGURED_BUFFER);
        else {
            assert(win_is_mapped(w) && w->xdg->committed_ack.serial == fresh);
            wl_test_teardown_client(0, peer);
        }
    }
}

static void pointer(int wid) {
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid, 0, 0, 1, 10, 10, 0);
}

static void test_content_lifetime(void) {
    ANativeWindow nw = {3}, replacement = {4};
    int peer;
    struct wl_win *w = setup(&peer);
    int wid = w->win_id;
    int flags = WIN_FLAG_UNMAXIMIZED | WIN_FLAG_EXTERNAL_VSYNC;
    struct wl_client *c = &g_clients[0];
    struct wl_win *parent = toplevel(40), *child = toplevel(50);
    wl_test_dispatch_u32_1(0, TOP, 1, 42);
    wl_test_dispatch_u32_1(0, 52, 1, TOP);
    struct msg_buf text = {0};
    mb_str(&text, "Example");
    wl_test_dispatch(0, TOP, 2, &text);
    wl_test_dispatch(0, TOP, 3, &text);
    wl_test_dispatch_u32_2(0, TOP, 8, 12, 10);
    struct msg_buf geom = {0};
    mb_i32(&geom, 12); mb_i32(&geom, 5); mb_i32(&geom, 32); mb_i32(&geom, 32);
    wl_test_dispatch(0, XDG, 3, &geom);
    commit();
    bind_target(w, &nw, flags);
    pointer(wid);
    assert(!c->focused_kb_surf && !c->focused_ptr_surf);
    ack(last_configure(peer));
    assert(wl_test_count_ev(SURF, 0) == 1);
    wl_test_dispatch_u32_2(0, 10, 1, SURF, 60);
    submit(BUF);
    pointer(wid);
    assert(c->focused_kb_surf == SURF && c->focused_ptr_surf == SURF);
    assert(w->min_w == 12 && w->title[0] && w->app_id[0] && child->parent_win_id == wid);
    struct wlgpu_win *old = w->gpu;
    assert(old && w->ext_vsync_armed);
    wlgpu_win_ref(old);
    submit(0);
    assert(!w->gpu && !w->ext_vsync_armed && !win_is_mapped(w));
    assert(!w->title[0] && !w->app_id[0] && !w->min_w && !w->parent_win_id);
    assert(child->parent_win_id == parent->win_id);
    assert(!c->focused_kb_surf && !c->focused_ptr_surf && !c->pres_fb_inflight);
    pointer(wid);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_wl_jni_env, g_cls, wid, 1, 30, 1, 0, 0);
    assert(!c->focused_kb_surf && !c->focused_ptr_surf);
    assert(w->nw == &nw && w->external_vsync && win_host_opened(w));
    wl_test_dispatch_u32_1(0, SURF, 3, 61);
    commit();
    ack(last_configure(peer));
    assert(!wl_test_count_ev(SURF, 0) && wl_test_count_ev(60, 2) == 1);
    assert(!wl_test_count_ev(61, 0));
    submit(BUF);
    assert(win_is_mapped(w) && w->gpu && w->gpu != old && w->ext_vsync_armed);
    assert(c->focused_kb_surf == SURF);
    pointer(wid);
    assert(c->focused_ptr_surf == SURF);
    wl_test_gpu_simulate_tx_complete(old, 1234);
    assert(wlgpu_win_tx_done_seq(w->gpu, NULL) == 0);
    struct wl_surf *s = surf_get(c, SURF);
    assert(s->c_gx == 12 && s->c_gy == 5 && s->c_gw == 32 && s->c_gh == 32);
    assert(c->ptr_fx == (10 + 12) * 256 && c->ptr_fy == (10 + 5) * 256);
    drain_deferred_gpu_work();
    wlgpu_win_unref(old);
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_wl_jni_env, g_cls, wid);
    assert(win_is_mapped(w) && !w->nw);
    bind_target(w, &replacement, flags);
    assert(win_is_mapped(w) && w->nw == &replacement);
    wl_test_teardown_client(0, peer);
    assert(!g_wl_gpu.live_gws && !g_wl_gpu.live_gbufs);
}

int main(void) {
    test_ack_order();
    test_handshake();
    test_content_lifetime();
    puts("xdg_surface serials, mapping and host lifetime passed");
    return 0;
}
