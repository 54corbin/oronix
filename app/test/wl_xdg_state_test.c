/* Configure serials, mapping cycles and the independent Android target lifetime. */
#include "wl_test_harness.h"
#include <assert.h>
#include <sys/eventfd.h>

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
    assert(w->parent_win_id == 0); /* unmapped parent */
    wl_test_dispatch(0, 40, 6, NULL);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_wl_jni_env, g_cls, parent->win_id, 0);
    wl_test_map_toplevel(parent->win_id);
    wl_test_dispatch_u32_1(0, TOP, 1, 42);
    assert(w->parent_win_id == parent->win_id);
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
    wl_test_dispatch_u32_1(0, 52, 1, TOP);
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
    wl_test_dispatch_u32_1(0, TOP, 1, 42);
    wl_test_dispatch_u32_1(0, 52, 1, TOP);
    wl_test_dispatch(0, TOP, 0, NULL);
    assert(child->parent_win_id == parent->win_id);
    wl_test_teardown_client(0, peer);
    assert(!g_wl_gpu.live_gws && !g_wl_gpu.live_gbufs);
}

static struct wl_win *map_window(int *peer, ANativeWindow *nw) {
    struct wl_win *w = setup(peer);
    commit();
    bind_target(w, nw, WIN_FLAG_UNMAXIMIZED);
    ack(last_configure(*peer));
    submit(BUF);
    wl_test_run_pending();
    assert(win_is_mapped(w));
    wl_test_drain_client_out(0, *peer);
    wl_test_clear_evs();
    return w;
}

static void test_remap_before_rebind(void) {
    int peer;
    ANativeWindow nw = {1}, next = {2};
    struct wl_win *w = map_window(&peer, &nw);
    submit(0);
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_wl_jni_env, g_cls, w->win_id);
    commit();
    ack(last_configure(peer));
    wl_test_dispatch_u32_2(0, 10, 1, SURF, 60);
    submit(BUF);
    wl_test_run_pending();
    assert(w->mb_buf && !w->gpu && w->mb_pres_n == 1);
    assert(g_wl_gpu.cnt_present_shm == 1);
    bind_target(w, &nw, WIN_FLAG_UNMAXIMIZED);
    bind_target(w, &next, WIN_FLAG_UNMAXIMIZED); /* replaced before the service loop drained */
    assert(w->mb_buf_id == BUF);
    wl_test_run_pending();
    assert(!w->mb_buf && w->gpu && g_wl_gpu.cnt_present_shm == 2);
    assert(g_wl_gpu.last_shm.nw == &next);
    wl_test_drain_client_out(0, peer);
    assert(wl_test_count_ev(BUF, 0) == 1 && !wl_test_count_ev(60, 1));
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 1234000000);
    wl_test_drain_client_out(0, peer);
    assert(wl_test_count_ev(60, 1) == 1 && !wl_test_count_ev(60, 2));
    wl_test_teardown_client(0, peer);
}

static void test_coalesced_rebind(void) {
    int peer;
    ANativeWindow nw = {1}, next = {2};
    struct wl_win *w = map_window(&peer, &nw);
    wl_test_dispatch_bind(0, 2, G_DMABUF, "zwp_linux_dmabuf_v1", 3, 15);
    wl_test_create_dmabuf(0, 15, 71, 72, 32, 32, 0x34325258U, 1, 0);
    wl_test_create_dmabuf(0, 15, 73, 74, 32, 32, 0x34325258U, 1, 0);
    submit(0);
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_wl_jni_env, g_cls, w->win_id);
    commit();
    wl_test_ack_configure(0, SURF);
    submit(74);
    bind_target(w, &nw, WIN_FLAG_UNMAXIMIZED);
    submit(72);
    bind_target(w, &next, WIN_FLAG_UNMAXIMIZED);
    assert(w->mb_buf_id == 72 && !g_wl_gpu.cnt_present_try);
    wl_test_run_pending();
    wl_test_drain_client_out(0, peer);
    assert(g_wl_gpu.cnt_present_try == 1 && g_wl_gpu.last_rect.nw == &next);
    assert(wl_test_count_ev(72, 0) == 1 && wl_test_count_ev(74, 0) == 1);
    wl_test_teardown_client(0, peer);
}

static void test_failed_rebind_feedback(void) {
    int peer;
    ANativeWindow nw = {1};
    struct wl_win *w = map_window(&peer, &nw);
    submit(0);
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_wl_jni_env, g_cls, w->win_id);
    commit();
    wl_test_ack_configure(0, SURF);
    submit(BUF);
    submit(BUF);
    wl_test_drain_client_out(0, peer);
    assert(wl_test_count_ev(BUF, 0) == 0); /* still in use */
    bind_target(w, &nw, WIN_FLAG_UNMAXIMIZED);
    g_wl_gpu.present_shm_rc = 0;
    wl_test_run_pending();
    wl_test_dispatch_u32_2(0, 10, 1, SURF, 60);
    commit();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 1234000000);
    wl_test_drain_client_out(0, peer);
    assert(wl_test_count_ev(BUF, 0) == 1);
    assert(!wl_test_count_ev(60, 1) && wl_test_count_ev(60, 2) == 1);
    wl_test_teardown_client(0, peer);
}

static void test_child_joins_after_rebind(void) {
    int peer;
    ANativeWindow nw = {1};
    struct wl_win *w = map_window(&peer, &nw);
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_wl_jni_env, g_cls, w->win_id);
    wl_test_dispatch_bind(0, 2, G_SUBCOMP, "wl_subcompositor", 1, 14);
    wl_test_dispatch_u32_1(0, 3, 0, 40);
    wl_test_dispatch_u32_3(0, 14, 1, 41, 40, SURF);
    wl_test_dispatch(0, 41, 5, NULL);
    wl_test_dispatch_u32_2(0, 10, 1, 40, 60);
    wl_test_dispatch_u32_1(0, 40, 3, 61);
    wl_test_attach_commit(0, 40, BUF, 0, 0, 0);
    bind_target(w, &nw, WIN_FLAG_UNMAXIMIZED);
    wl_test_run_pending();
    assert(g_wl_gpu.cnt_present_shm == 1);
    commit(); /* pending child joins the committed tree */
    wl_test_run_pending();
    assert(g_wl_gpu.cnt_present_shm == 2);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 1234000000);
    wl_test_drain_client_out(0, peer);
    assert(wl_test_count_ev(BUF, 0) == 1 && wl_test_count_ev(60, 1) == 1);
    assert(wl_test_count_ev(61, 0) == 1 && !g_clients[0].pres_fb_inflight);
    wl_test_teardown_client(0, peer);
}

static void test_grandchild_replaces_held_buffer(void) {
    int peer;
    ANativeWindow nw = {1};
    struct wl_win *w = map_window(&peer, &nw);
    wl_test_dispatch_bind(0, 2, G_SUBCOMP, "wl_subcompositor", 1, 14);
    wl_test_create_shm_buf(0, 5, 70, 71, 15, 15, 1, 0xffaa2233, 1, 0);
    wl_test_create_shm_buf(0, 5, 74, 75, 64, 64, 1, 0xffaa3344, 1, 0);
    for (int id = 40; id <= 50; id += 10) {
        wl_test_dispatch_u32_1(0, 3, 0, id);
        wl_test_dispatch_u32_3(0, 14, 1, id + 1, id, id == 40 ? SURF : 40);
        wl_test_dispatch(0, id + 1, 5, NULL); /* set_desync */
    }
    wl_test_attach_commit(0, 50, BUF, 0, 0, 0);
    wl_test_attach_commit(0, 40, BUF, 0, 0, 0);
    commit();
    submit(0);
    wl_test_run_pending();
    wl_test_dispatch_u32_2(0, 10, 1, 50, 60);
    wl_test_attach_commit(0, 50, 75, 0, 0, 0);
    struct wl_surf *s = surf_get(&g_clients[0], 50);
    assert(s->sub->held_buf_id == 75 && !s->sub->has_cached);
    commit();
    wl_test_ack_configure(0, SURF);
    submit(BUF);
    wl_test_dispatch_u32_2(0, 10, 1, 50, 61);
    wl_test_attach_commit(0, 50, 71, 0, 0, 0);
    wl_test_run_pending();
    assert(!s->sub->held_buf && s->c_bw == 15 && g_wl_gpu.last_shm.w_px == 15);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 1234000000);
    wl_test_drain_client_out(0, peer);
    assert(wl_test_count_ev(75, 0) == 1 && wl_test_count_ev(71, 0) == 1);
    assert(wl_test_count_ev(60, 2) == 1 && !wl_test_count_ev(60, 1));
    assert(wl_test_count_ev(61, 1) == 1 && !wl_test_count_ev(61, 2));
    wl_test_teardown_client(0, peer);
}

static struct wl_popup *popup(int sid, int parent, int grab) {
    wl_test_dispatch_u32_1(0, 4, 1, sid + 3);
    wl_test_dispatch_u32_2(0, sid + 3, 1, 24, 24);
    struct msg_buf rect = {0};
    mb_i32(&rect, 10); mb_i32(&rect, 10); mb_i32(&rect, 20); mb_i32(&rect, 20);
    wl_test_dispatch(0, sid + 3, 2, &rect);
    wl_test_dispatch_u32_1(0, 3, 0, sid);
    wl_test_dispatch_u32_2(0, 4, 2, sid + 1, sid);
    wl_test_dispatch_u32_3(0, sid + 1, 2, sid + 2, parent, sid + 3);
    if (grab) wl_test_dispatch_u32_2(0, sid + 2, 1, 6, 10);
    wl_test_dispatch(0, sid, 6, NULL);
    wl_test_ack_configure(0, sid);
    return &g_popups[surf_get(&g_clients[0], sid)->popup_idx];
}

static void dismiss_during_submit(void) {
    assert(Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(
        &g_wl_jni_env, g_cls, g_wins[0].win_id));
}

static void test_popup_remap_with_held_child(void) {
    int peer;
    ANativeWindow nw = {1}, next = {2};
    struct wl_win *w = map_window(&peer, &nw);
    struct wl_popup *p = popup(40, XDG, 0);
    wl_test_attach_commit(0, 40, BUF, 0, 0, 0);
    wl_test_dispatch_bind(0, 2, G_SUBCOMP, "wl_subcompositor", 1, 14);
    wl_test_dispatch_u32_1(0, 3, 0, 50);
    wl_test_dispatch_u32_3(0, 14, 1, 51, 50, 40);
    wl_test_dispatch(0, 51, 5, NULL);
    wl_test_dispatch(0, 40, 6, NULL);
    wl_test_run_pending();
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_wl_jni_env, g_cls, w->win_id);
    wl_test_create_shm_buf(0, 5, 74, 75, 16, 16, 1, 0xffaa3344, 1, 0);
    wl_test_attach_commit(0, 50, 75, 0, 0, 0);
    struct wl_surf *child = surf_get(&g_clients[0], 50);
    wl_test_attach_commit(0, 40, 0, 0, 0, 0);
    wl_test_run_pending();
    wl_test_drain_client_out(0, peer);
    assert(!popup_is_mapped(p) && child->sub->held_buf_id == 75 && !wl_test_count_ev(75, 0));
    wl_test_dispatch(0, 40, 6, NULL);
    wl_test_ack_configure(0, 40);
    wl_test_attach_commit(0, 40, BUF, 0, 0, 0);
    bind_target(w, &next, WIN_FLAG_UNMAXIMIZED);
    wl_test_run_pending();
    wl_test_drain_client_out(0, peer);
    assert(popup_is_mapped(p) && child->sub_layer && !child->sub->held_buf);
    assert(wl_test_count_ev(75, 0) == 1);
    wl_test_teardown_client(0, peer);
}

static void test_popup_retirement(void) {
    int peer;
    ANativeWindow nw = {1};
    struct wl_win *w = map_window(&peer, &nw);
    struct wl_popup *p = popup(40, XDG, 0);
    wl_test_attach_commit(0, 40, BUF, 0, 0, 0);
    struct wl_popup *q = popup(50, 41, 0);
    wl_test_attach_commit(0, 50, BUF, 0, 0, 0);
    wl_test_run_pending();
    assert(popup_is_mapped(q) && q->gpu->attached);
    wl_test_attach_commit(0, 40, 0, 0, 0, 0);
    wl_test_run_pending();
    assert(!popup_is_mapped(p) && !popup_is_mapped(q) && !q->gpu->attached);
    assert(find_popup_at((int)(w - g_wins), q->phys_x + 1, q->phys_y + 1) == -1);
    wl_test_dispatch_u32_1(0, 40, 3, 63);
    wl_test_dispatch(0, 40, 6, NULL);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 1234000000);
    wl_test_drain_client_out(0, peer);
    assert(!wl_test_count_ev(63, 0));
    wl_test_ack_configure(0, 40);
    wl_test_attach_commit(0, 40, BUF, 0, 0, 0);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 1250000000);
    wl_test_drain_client_out(0, peer);
    assert(wl_test_count_ev(63, 0) == 1);
    wl_test_teardown_client(0, peer);

    map_window(&peer, &nw);
    wl_test_dispatch_bind(0, 2, G_DMABUF, "zwp_linux_dmabuf_v1", 3, 15);
    wl_test_create_dmabuf(0, 15, 71, 72, 32, 32, 0x34325258U, 1, 0);
    p = popup(40, XDG, 1);
    g_wl_gpu.ops.after_present_rect = dismiss_during_submit;
    g_wl_gpu.present_rect_done_fd = eventfd(1, EFD_CLOEXEC);
    wl_test_attach_commit(0, 40, 72, 0, 0, 0);
    g_wl_gpu.ops.after_present_rect = NULL;
    assert(p->done_sent && g_nrels == 1 && g_rels[0].cidx == 0);
    wl_test_drain_client_out(0, peer);
    assert(!wl_test_count_ev(72, 0));
    pthread_mutex_lock(&g_lock);
    complete_pending_rel(0);
    pthread_mutex_unlock(&g_lock);
    struct msg_buf geom = {0};
    mb_i32(&geom, 1); mb_i32(&geom, 1); mb_i32(&geom, 30); mb_i32(&geom, 30);
    wl_test_dispatch(0, 41, 3, &geom);
    wl_test_dispatch(0, 40, 6, NULL);
    wl_test_drain_client_out(0, peer);
    assert(!g_nrels && wl_test_count_ev(72, 0) == 1);
    assert(g_wl_gpu.last_set_rect.gw != p->gpu || !g_wl_gpu.last_set_rect.visible);
    wl_test_teardown_client(0, peer);
}

static void test_decoration_v1(void) {
    for (int committed = 0; committed <= 1; committed++) {
        int peer;
        ANativeWindow nw = {1};
        struct wl_win *w = setup(&peer);
        commit();
        bind_target(w, &nw, 0);
        ack(last_configure(peer));
        wl_test_dispatch_u32_3(0, SURF, 1, BUF, 0, 0);
        if (committed) commit();
        wl_test_dispatch_bind(0, 2, G_DECO_MGR, "zxdg_decoration_manager_v1", 1, 24);
        wl_test_dispatch_u32_2(0, 24, 1, 25, TOP);
        wl_test_drain_client_out(0, peer);
        int i = wl_test_find_ev(1, 0, 0);
        assert(g_clients[0].dead && i >= 0);
        assert(g_wl_evs[i].args[0] == 25 && g_wl_evs[i].args[1] == 0);
        wl_test_teardown_client(0, peer);
    }
}

int main(void) {
    test_ack_order();
    test_handshake();
    test_content_lifetime();
    test_remap_before_rebind();
    test_failed_rebind_feedback();
    test_coalesced_rebind();
    test_child_joins_after_rebind();
    test_grandchild_replaces_held_buffer();
    test_popup_retirement();
    test_popup_remap_with_held_child();
    test_decoration_v1();
    puts("xdg_surface serials, mapping and host lifetime passed");
    return 0;
}
