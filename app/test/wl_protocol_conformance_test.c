/*
 * Host unit tests for Wayland core protocol conformance fixes:
 *   Suite 1: wl_shm_pool.create_buffer negative stride 64-bit wraparound, overflow,
 *            format error code (0 vs 1), wl_shm_pool.resize bounds, and SHM SIGBUS error code.
 *   Suite 2: Nested wl_subsurface sync parent + desync grandchild cached state & position,
 *            desync parent + sync grandchild isolation, and set_desync propagation.
 *   Suite 3: wl_surface.frame unbounded FIFO queue (16/17/18/33 pre-commit zero-done,
 *            multi-commit FIFO, nested sync/desync merge, cancel/destroy/disconnect,
 *            apply_sub_cached failure branches, cursor/unassigned commit, and OOM error).
 *   Suite 4: wl_surface.set_buffer_scale(scale <= 0) WL_SURFACE_ERROR_INVALID_SCALE (0).
 *   Suite 5: Multi-rectangle wl_region (add, exact 4-way subtract, >16 overflow bbox fallback,
 *            and subsurface partial input-region fall-through to parent).
 *   Suite 6: wp_viewporter scaled set_source surface-local sizing, BAD_SIZE (1), and
 *            OUT_OF_BUFFER (2) commit validation.
 *   Suite 7: xdg_surface role/buffer/unconfigured validation, cyclic xdg_toplevel.set_parent
 *            INVALID_PARENT (1), and xdg_decoration configure ordering + ORPHANED (2).
 *   Suite 8: Subsurface pointer drag grab (nptr_btns > 0) and commit re-hit-test for
 *            place_below, place_above, and set_position.
 */
#include "wl_test_harness.h"
#include <assert.h>
#include <limits.h>

/* Deterministic malloc/free wrapper for OOM injection and exact node leak tracking. */
void *__real_malloc(size_t);
void __real_free(void *);

static int g_fail_next_malloc = 0;
static int g_track_mallocs = 0;
static void *g_tracked_ptrs[512];
static int g_tracked_count = 0;

void *__wrap_malloc(size_t n) {
    if (g_fail_next_malloc) {
        g_fail_next_malloc = 0;
        return NULL;
    }
    void *p = __real_malloc(n);
    if (p && g_track_mallocs && n == sizeof(struct wl_frame_cb_node)) {
        assert(g_tracked_count < (int)(sizeof(g_tracked_ptrs) / sizeof(g_tracked_ptrs[0])));
        g_tracked_ptrs[g_tracked_count++] = p;
    }
    return p;
}

void __wrap_free(void *p) {
    if (p && g_tracked_count > 0) {
        for (int i = 0; i < g_tracked_count; i++) {
            if (g_tracked_ptrs[i] == p) {
                g_tracked_ptrs[i] = g_tracked_ptrs[--g_tracked_count];
                break;
            }
        }
    }
    __real_free(p);
}

enum {
    OID_REG        = 2,
    OID_COMP       = 3,
    OID_SHM        = 4,
    OID_XDG_BASE   = 5,
    OID_SUBCOMP    = 6,
    OID_SEAT       = 7,
    OID_PTR        = 8,
    OID_VIEWPORTER = 9,
    OID_DECO_MGR   = 10,
};

static void bind_globals(int cidx) {
    wl_test_send_u32_1(cidx, 1, 1, OID_REG); /* wl_display.get_registry */
    wl_test_send_bind(cidx, OID_REG, G_COMPOSITOR, "wl_compositor", 6, OID_COMP);
    wl_test_send_bind(cidx, OID_REG, G_SHM, "wl_shm", 1, OID_SHM);
    wl_test_send_bind(cidx, OID_REG, G_XDG_BASE, "xdg_wm_base", 3, OID_XDG_BASE);
    wl_test_send_bind(cidx, OID_REG, G_SUBCOMP, "wl_subcompositor", 1, OID_SUBCOMP);
    wl_test_send_bind(cidx, OID_REG, G_SEAT, "wl_seat", 7, OID_SEAT);
    wl_test_send_u32_1(cidx, OID_SEAT, 0, OID_PTR); /* wl_seat.get_pointer */
    wl_test_send_bind(cidx, OID_REG, G_VIEWPORTER, "wp_viewporter", 1, OID_VIEWPORTER);
    wl_test_send_bind(cidx, OID_REG, G_DECO_MGR, "zxdg_decoration_manager_v1", 1, OID_DECO_MGR);
}

static struct wl_win *create_configured_toplevel(int cidx, uint32_t sid, uint32_t xid, uint32_t tid,
                                             ANativeWindow *nw, int32_t w_px, int32_t h_px) {
    wl_test_send_u32_1(cidx, OID_COMP, 0, sid);          /* create_surface */
    wl_test_send_u32_2(cidx, OID_XDG_BASE, 2, xid, sid); /* get_xdg_surface */
    wl_test_send_u32_1(cidx, xid, 1, tid);               /* get_toplevel */
    wl_test_send_req(cidx, sid, 6, NULL);                /* initial commit */
    struct wl_surf *s = surf_get(&g_clients[cidx], sid);
    assert(s != NULL && s->win_idx >= 0);
    struct wl_win *w = &g_wins[s->win_idx];
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, w->win_id, (jobject)nw, w_px, h_px, w_px, h_px, 120, 0) == JNI_TRUE);
    wl_test_ack_configure(cidx, sid);
    return w;
}

static void send_create_pool(int cidx, uint32_t pool_id, int fd, int32_t size) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, pool_id);
    mb_i32(&m, size);
    wl_test_send_req_fd(cidx, OID_SHM, 0, &m, fd);
}

static void send_create_buffer(int cidx, uint32_t pool_id, uint32_t buf_id,
                               int32_t off, int32_t w, int32_t h, int32_t st, uint32_t fmt) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, buf_id);
    mb_i32(&m, off);
    mb_i32(&m, w);
    mb_i32(&m, h);
    mb_i32(&m, st);
    mb_u32(&m, fmt);
    wl_test_send_req(cidx, pool_id, 0, &m);
}

static void send_pool_resize(int cidx, uint32_t pool_id, int32_t new_size) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, new_size);
    wl_test_send_req(cidx, pool_id, 2, &m);
}

static void send_sub_position(int cidx, uint32_t sub_id, int32_t x, int32_t y) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, x);
    mb_i32(&m, y);
    wl_test_send_req(cidx, sub_id, 1, &m); /* wl_subsurface.set_position */
}

static void send_set_buffer_scale(int cidx, uint32_t surf_id, int32_t scale) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, scale);
    wl_test_send_req(cidx, surf_id, 8, &m); /* wl_surface.set_buffer_scale */
}

static void send_region_op(int cidx, uint32_t reg_id, uint16_t op,
                           int32_t x, int32_t y, int32_t w, int32_t h) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, x);
    mb_i32(&m, y);
    mb_i32(&m, w);
    mb_i32(&m, h);
    wl_test_send_req(cidx, reg_id, op, &m); /* 1=add, 2=subtract */
}

static void send_viewport_source(int cidx, uint32_t vp_id,
                                 int32_t fx, int32_t fy, int32_t fw, int32_t fh) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, fx);
    mb_i32(&m, fy);
    mb_i32(&m, fw);
    mb_i32(&m, fh);
    wl_test_send_req(cidx, vp_id, 1, &m); /* wp_viewport.set_source */
}

static void send_viewport_dest(int cidx, uint32_t vp_id, int32_t w, int32_t h) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, w);
    mb_i32(&m, h);
    wl_test_send_req(cidx, vp_id, 2, &m); /* wp_viewport.set_destination */
}

static void assert_protocol_error(int cidx, int peer_fd, uint32_t expected_oid, uint32_t expected_code) {
    wl_test_drain_client_out(cidx, peer_fd);
    assert(g_clients[cidx].dead == 1);
    int idx = wl_test_find_last_ev(1, 0); /* wl_display.error */
    assert(idx >= 0);
    assert(g_wl_evs[idx].args[0] == expected_oid);
    assert(g_wl_evs[idx].args[1] == expected_code);
}

static int find_delete_id(uint32_t deleted_id, int start) {
    for (int i = start; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == 1 && g_wl_evs[i].op == 1 && g_wl_evs[i].args[0] == deleted_id) {
            return i;
        }
    }
    return -1;
}

/* ============================================================================
 * Suite 1: wl_shm_pool.create_buffer, resize, and SIGBUS error conformance
 * ============================================================================ */

static void assert_shm_buf_rejected(int32_t pool_sz, int32_t off, int32_t w, int32_t h,
                                    int32_t st, uint32_t fmt, uint32_t expected_code) {
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    int fd = wl_test_make_memfd("shm-reject", (size_t)pool_sz, 0xFF000000U);
    send_create_pool(cidx, 100, fd, pool_sz);
    assert(g_clients[cidx].dead == 0);

    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    send_create_buffer(cidx, 100, 101, off, w, h, st, fmt);
    assert_protocol_error(cidx, peer, 100, expected_code);
    assert(obj_get(&g_clients[cidx], 101) == NULL);

    wl_test_teardown_client(cidx, peer);
}

static void assert_shm_resize_rejected(int32_t init_sz, int32_t new_sz, uint32_t expected_code) {
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    int fd = wl_test_make_memfd("shm-resize-bad", (size_t)init_sz, 0xFF000000U);
    send_create_pool(cidx, 100, fd, init_sz);
    assert(g_clients[cidx].dead == 0);

    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    send_pool_resize(cidx, 100, new_sz);
    assert_protocol_error(cidx, peer, 100, expected_code);

    wl_test_teardown_client(cidx, peer);
}

static void test_suite1_shm_pool_bounds_and_errors(void) {
    /* 1a. High-severity negative stride 64-bit wraparound: off=8, w=1, h=2, st=-4 -> error 1 */
    assert_shm_buf_rejected(16, 8, 1, 2, -4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(4096, 16, 1, 4, -4, 1, WL_SHM_ERROR_INVALID_STRIDE);

    /* 1b. Negative/zero dimensions, offset, stride, and stride < w*4 -> error 1 */
    assert_shm_buf_rejected(64, -4, 1, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 0, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, -1, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 1, 0, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 1, -1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 1, 1, 0, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 2, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);

    /* 1c. Large stride*h / w*4 / off+stride*h overflow cases -> error 1 */
    assert_shm_buf_rejected(4096, 0, 0x40000000, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(4096, 0, 1, 0x40000000, 16, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(4096, 0, 1, INT32_MAX, INT32_MAX, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(4096, INT32_MAX, 1, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(8, 1, 1, 2, 4, 0, WL_SHM_ERROR_INVALID_STRIDE); /* off+st*h == 9 > 8 */

    /* 1d. Invalid format MUST report WL_SHM_ERROR_INVALID_FORMAT (0), NOT 1 */
    assert_shm_buf_rejected(64, 0, 2, 2, 8, 2, WL_SHM_ERROR_INVALID_FORMAT);
    assert_shm_buf_rejected(64, 0, 2, 2, 8, 0x34325241U, WL_SHM_ERROR_INVALID_FORMAT);

    /* 1e. resize negative, zero, and shrink MUST report WL_SHM_ERROR_INVALID_STRIDE (1) */
    assert_shm_resize_rejected(64, -1, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_resize_rejected(64, INT32_MIN, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_resize_rejected(64, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_resize_rejected(64, 63, WL_SHM_ERROR_INVALID_STRIDE);

    /* 1f. Valid create_buffer (both ARGB8888=0 & XRGB8888=1, exact boundary) + same/grow resize */
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    int backing_fd = wl_test_make_memfd("shm-valid", 16, 0x11223344U);
    int dup_fd = fcntl(backing_fd, F_DUPFD_CLOEXEC, 0);
    assert(dup_fd >= 0);
    send_create_pool(cidx, 100, dup_fd, 16);
    assert(g_clients[cidx].dead == 0);

    /* Exact boundary: off=0, w=2, h=2, st=8 => 16 bytes; and off=8, w=1, h=2, st=4 => 16 bytes */
    send_create_buffer(cidx, 100, 101, 0, 2, 2, 8, 0);
    send_create_buffer(cidx, 100, 102, 8, 1, 2, 4, 1);
    assert(g_clients[cidx].dead == 0);
    struct wl_obj *bo1 = obj_get(&g_clients[cidx], 101);
    struct wl_obj *bo2 = obj_get(&g_clients[cidx], 102);
    assert(bo1 && bo1->type == OBJ_BUFFER && bo1->ptr != NULL);
    assert(bo2 && bo2->type == OBJ_BUFFER && bo2->ptr != NULL);

    /* Same-size resize is a legal no-op */
    send_pool_resize(cidx, 100, 16);
    assert(g_clients[cidx].dead == 0);

    /* Grow backing file and pool, then create buffer in the extended range */
    assert(ftruncate(backing_fd, 64) == 0);
    send_pool_resize(cidx, 100, 64);
    assert(g_clients[cidx].dead == 0);
    send_create_buffer(cidx, 100, 103, 32, 2, 4, 8, 0);
    assert(g_clients[cidx].dead == 0);
    assert(obj_get(&g_clients[cidx], 103) != NULL);

    /* 1g. SIGBUS on SHM present reports WL_SHM_ERROR_INVALID_FD (2) on live wl_buffer */
    wl_test_gpu_enable_mock(1);
    ANativeWindow nw = { .dummy = 1 };
    create_configured_toplevel(cidx, 20, 21, 22, &nw, 64, 64);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    g_wl_gpu.present_shm_rc = -1;
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    g_wl_gpu.present_shm_rc = 1;
    assert_protocol_error(cidx, peer, 101, WL_SHM_ERROR_INVALID_FD);

    close(backing_fd);
    wl_test_teardown_client(cidx, peer);

    /* 1h. Real SIGBUS on truncated cursor SHM pool reports WL_SHM_ERROR_INVALID_FD (2) */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    ANativeWindow nw_cur = { .dummy = 2 };
    create_configured_toplevel(cidx, 20, 21, 22, &nw_cur, 64, 64);
    int trunc_fd = wl_test_make_memfd("shm-trunc-cur", 4096, 0xFFFFFFFFU);
    int trunc_dup = fcntl(trunc_fd, F_DUPFD_CLOEXEC, 0);
    assert(trunc_dup >= 0);
    send_create_pool(cidx, 110, trunc_dup, 4096);
    send_create_buffer(cidx, 110, 111, 0, 16, 16, 64, 0);
    assert(ftruncate(trunc_fd, 0) == 0); /* Truncate backing file to provoke real SIGBUS on read */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30); /* cursor/unassigned surface */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 30, 111, 0, 0, 1);
    assert_protocol_error(cidx, peer, 111, WL_SHM_ERROR_INVALID_FD);

    close(trunc_fd);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 1: wl_shm_pool bounds, stride wraparound, format/resize/SIGBUS errors\n");
}

/* ============================================================================
 * Suite 2: Nested wl_subsurface (sync parent -> desync grandchild)
 * ============================================================================ */

static void test_suite2_nested_subsurface_commits(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 10 };
    struct wl_win *w = create_configured_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    assert(w != NULL);

    /* Create SHM buffers with distinct dimensions to verify exactly which buffer was applied */
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 200, 150, 1, 0xFF111111U, 1, 1); /* root */
    wl_test_create_shm_buf(cidx, OID_SHM, 102, 103, 100, 80,  0, 0xFF222222U, 1, 1); /* parent P */
    wl_test_create_shm_buf(cidx, OID_SHM, 104, 105, 32,  24,  0, 0xFF333333U, 1, 1); /* grandchild G v1 */
    wl_test_create_shm_buf(cidx, OID_SHM, 106, 107, 40,  30,  0, 0xFF444444U, 1, 1); /* grandchild G v2 */
    wl_test_create_shm_buf(cidx, OID_SHM, 108, 109, 48,  36,  0, 0xFF555555U, 1, 1); /* grandchild G v3 */
    wl_test_create_shm_buf(cidx, OID_SHM, 110, 111, 56,  42,  0, 0xFF666666U, 1, 1); /* grandchild G v4 */

    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == 1);

    /* Build tree: Toplevel 20 -> Sync child P (30, sub 31) -> Desync grandchild G (40, sub 41) */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20); /* P: sync=1 by default */
    send_sub_position(cidx, 31, 10, 20);

    wl_test_send_u32_1(cidx, OID_COMP, 0, 40);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 41, 40, 30); /* G under P */
    wl_test_send_req(cidx, 41, 5, NULL);                  /* G: set_desync (sync=0) */
    send_sub_position(cidx, 41, 5, 7);

    struct wl_surf *sp = surf_get(&g_clients[cidx], 30);
    struct wl_surf *sg = surf_get(&g_clients[cidx], 40);
    assert(sp && sp->sub && sp->sub->sync == 1);
    assert(sg && sg->sub && sg->sub->sync == 0);
    assert(sub_is_eff_sync(&g_clients[cidx], sg) == 1);

    /* 2a. Grandchild G commits first: MUST NOT apply immediately (effectively synchronized via P) */
    int shm_before = g_wl_gpu.cnt_present_shm;
    wl_test_attach_commit(cidx, 40, 105, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(sg->sub_mapped == 0 && sg->c_bw == 0 && sg->c_bh == 0);
    assert(sg->sub->has_cached == 1);
    assert(sg->sub->c_x == 0 && sg->sub->c_y == 0);

    /* 2b. Sync parent P commits: STILL must NOT apply P or G until root T commits */
    wl_test_attach_commit(cidx, 30, 103, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(sp->sub_mapped == 0 && sg->sub_mapped == 0);
    assert(sp->sub->has_cached == 1 && sg->sub->has_cached == 1);

    /* 2c. Root T commits: BOTH P and desync grandchild G MUST apply with positions & buffers! */
    wl_test_send_req(cidx, 20, 6, NULL);
    assert(g_wl_gpu.cnt_present_shm == shm_before + 2);
    assert(sp->sub_mapped == 1 && sp->c_bw == 100 && sp->c_bh == 80);
    assert(sp->sub->c_x == 10 && sp->sub->c_y == 20 && sp->sub->has_cached == 0);
    assert(sg->sub_mapped == 1 && sg->c_bw == 32 && sg->c_bh == 24);
    assert(sg->sub->c_x == 5 && sg->sub->c_y == 7 && sg->sub->has_cached == 0);
    /* Last SHM present was grandchild G at cumulative offset (10+5, 20+7) = (15, 27), size 32x24 */
    assert(g_wl_gpu.last_shm.dx == 15 && g_wl_gpu.last_shm.dy == 27);
    assert(g_wl_gpu.last_shm.dw == 32 && g_wl_gpu.last_shm.dh == 24);

    /* 2d. Subsequent G commit while P has no new commit: stays cached until T commits,
     *     then flushes on T commit WITHOUT prematurely applying uncommitted P->p_pos! */
    shm_before = g_wl_gpu.cnt_present_shm;
    send_sub_position(cidx, 41, 12, 18); /* scheduled on P's next commit, NOT committed on P yet */
    wl_test_attach_commit(cidx, 40, 107, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(sg->c_bw == 32 && sg->sub->has_cached == 1);

    wl_test_send_req(cidx, 20, 6, NULL); /* T commits without P committing */
    assert(g_wl_gpu.cnt_present_shm == shm_before + 1);
    assert(sg->c_bw == 40 && sg->c_bh == 30 && sg->sub->has_cached == 0);
    assert(sg->sub->c_x == 5 && sg->sub->c_y == 7); /* P has not committed yet! */
    assert(sg->sub->has_p_pos == 1);

    /* Now P commits + T commits -> G's scheduled position (12, 18) takes effect */
    wl_test_attach_commit(cidx, 40, 109, 0, 0, 1);
    wl_test_send_req(cidx, 30, 6, NULL);
    wl_test_send_req(cidx, 20, 6, NULL);
    assert(sg->c_bw == 48 && sg->c_bh == 36);
    assert(sg->sub->c_x == 12 && sg->sub->c_y == 18 && sg->sub->has_p_pos == 0);
    assert(g_wl_gpu.last_shm.dx == 22 && g_wl_gpu.last_shm.dy == 38);

    /* 2e. set_desync on P while P has no cached commit but desync grandchild G does -> flushes G */
    shm_before = g_wl_gpu.cnt_present_shm;
    wl_test_attach_commit(cidx, 40, 111, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(sg->sub->has_cached == 1);
    wl_test_send_req(cidx, 31, 5, NULL); /* P: set_desync -> G is no longer effectively sync */
    assert(sub_is_eff_sync(&g_clients[cidx], sg) == 0);
    assert(g_wl_gpu.cnt_present_shm == shm_before + 1);
    assert(sg->c_bw == 56 && sg->c_bh == 42 && sg->sub->has_cached == 0);

    /* 2f. Isolation check: desync parent D (50, sub 51) -> sync grandchild S (60, sub 61).
     *     Root T commit MUST NOT flush S; only D commit flushes S. */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 50);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 51, 50, 20);
    wl_test_send_req(cidx, 51, 5, NULL); /* D: desync */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 60);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 61, 60, 50); /* S: sync */
    wl_test_attach_commit(cidx, 60, 105, 0, 0, 1);
    wl_test_attach_commit(cidx, 50, 103, 0, 0, 1);
    wl_test_send_req(cidx, 20, 6, NULL); /* map D in T->c_stack */
    struct wl_surf *ss = surf_get(&g_clients[cidx], 60);
    assert(ss && ss->sub && ss->sub_mapped == 1 && ss->c_bw == 32);

    shm_before = g_wl_gpu.cnt_present_shm;
    wl_test_attach_commit(cidx, 60, 107, 0, 0, 1); /* cached on sync S */
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(ss->sub->has_cached == 1 && ss->c_bw == 32);

    wl_test_send_req(cidx, 20, 6, NULL); /* T commits: D is desync so S MUST remain cached! */
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(ss->sub->has_cached == 1 && ss->c_bw == 32);

    wl_test_send_req(cidx, 50, 6, NULL); /* D commits: S MUST apply immediately! */
    assert(g_wl_gpu.cnt_present_shm == shm_before + 1);
    assert(ss->sub->has_cached == 0 && ss->c_bw == 40 && ss->c_bh == 30);

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 2: nested wl_subsurface sync parent + desync grandchild conformance\n");
}

/* ============================================================================
 * Suite 3: wl_surface.frame unbounded FIFO queue
 * ============================================================================ */

static int g_hook_destroy_cidx = -1;
static uint32_t g_hook_destroy_sid = 0;

static int hook_destroy_surf_on_present_shm(struct wlgpu_win *gw, uint32_t expected_gen,
                                            const uint8_t *src_base, uint32_t src_stride,
                                            uint32_t bw, uint32_t bh, int opaque) {
    (void)gw; (void)expected_gen; (void)src_base; (void)src_stride;
    (void)bw; (void)bh; (void)opaque;
    if (g_hook_destroy_cidx >= 0 && g_hook_destroy_sid != 0) {
        uint32_t sid = g_hook_destroy_sid;
        int cidx = g_hook_destroy_cidx;
        g_hook_destroy_sid = 0;
        pthread_mutex_lock(&g_lock);
        dispatch_msg(cidx, sid, 0, NULL, 0); /* wl_surface.destroy while g_lock was dropped */
        pthread_mutex_unlock(&g_lock);
    }
    return 1;
}

static void assert_no_done_in_range(uint32_t base, uint32_t count) {
    for (uint32_t i = 0; i < count; i++) {
        assert(wl_test_find_ev(base + i, 0, 0) < 0);
    }
}

static void assert_no_delete_in_range(uint32_t base, uint32_t count) {
    for (uint32_t i = 0; i < count; i++) {
        assert(find_delete_id(base + i, 0) < 0);
    }
}

static void assert_done_fifo_once(uint32_t base, uint32_t count, uint32_t expected_ms) {
    int prev = -1;
    for (uint32_t i = 0; i < count; i++) {
        uint32_t cb = base + i;
        assert(wl_test_count_ev(cb, 0) == 1);
        int idx = wl_test_find_ev(cb, 0, 0);
        assert(idx > prev);
        assert(g_wl_evs[idx].args[0] == expected_ms);
        assert(find_delete_id(cb, idx) > idx);
        prev = idx;
    }
}

static void assert_cancelled_no_done(uint32_t base, uint32_t count) {
    int prev_del = -1;
    for (uint32_t i = 0; i < count; i++) {
        uint32_t cb = base + i;
        assert(wl_test_find_ev(cb, 0, 0) < 0);
        int di = find_delete_id(cb, 0);
        assert(di > prev_del);
        prev_del = di;
    }
}

static void test_suite3_multi_frame_callbacks(void) {
    g_tracked_count = 0;
    g_track_mallocs = 1;

    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 20 };
    struct wl_win *w = create_configured_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    assert(w != NULL);
    wl_test_map_toplevel(w->win_id);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();

    /* 3a. 16, 17, 18, and 33 requests: ZERO done before commit and before VSync;
     *     one legal VSync fires all in strict FIFO order once; next VSync fires none. */
    const uint32_t counts[] = { 16U, 17U, 18U, 33U };
    for (size_t k = 0; k < sizeof(counts) / sizeof(counts[0]); k++) {
        uint32_t n = counts[k];
        uint32_t base = 600U + (uint32_t)k * 100U;
        uint32_t ts = 1000U + (uint32_t)k * 100U;

        wl_test_clear_evs();
        for (uint32_t i = 0; i < n; i++) {
            wl_test_send_u32_1(cidx, 20, 3, base + i);
        }
        wl_test_drain_client_out(cidx, peer);
        assert_no_done_in_range(base, n);
        assert_no_delete_in_range(base, n);
        assert(frame_cb_queue_empty(&surf_get(&g_clients[cidx], 20)->committed_frame_cbs));

        /* VSync before commit MUST NOT fire pending callbacks */
        Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, (jlong)(ts - 16U) * 1000000LL);
        wl_test_drain_client_out(cidx, peer);
        assert_no_done_in_range(base, n);

        /* Commit promotes pending -> committed; still zero done until VSync */
        wl_test_send_req(cidx, 20, 6, NULL);
        wl_test_drain_client_out(cidx, peer);
        assert_no_done_in_range(base, n);
        assert(frame_cb_queue_empty(&surf_get(&g_clients[cidx], 20)->pending_frame_cbs));
        assert(!frame_cb_queue_empty(&surf_get(&g_clients[cidx], 20)->committed_frame_cbs));

        /* One legal VSync fires all n callbacks in FIFO order once */
        Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, (jlong)ts * 1000000LL);
        wl_test_drain_client_out(cidx, peer);
        assert_done_fifo_once(base, n, ts);
        assert(frame_cb_queue_empty(&surf_get(&g_clients[cidx], 20)->committed_frame_cbs));
        assert(g_tracked_count == 0);

        /* Second VSync MUST NOT repeat any callback */
        wl_test_clear_evs();
        Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, (jlong)(ts + 16U) * 1000000LL);
        wl_test_drain_client_out(cidx, peer);
        assert(g_wl_nevs == 0);
    }

    /* 3b. Cross-multiple-commit ordering (>16 total): 10 + 15 + 10 = 35 callbacks across 3 commits */
    wl_test_clear_evs();
    for (uint32_t i = 0; i < 10U; i++) wl_test_send_u32_1(cidx, 20, 3, 1100U + i);
    wl_test_send_req(cidx, 20, 6, NULL);
    for (uint32_t i = 10U; i < 25U; i++) wl_test_send_u32_1(cidx, 20, 3, 1100U + i);
    wl_test_send_req(cidx, 20, 6, NULL);
    for (uint32_t i = 25U; i < 35U; i++) wl_test_send_u32_1(cidx, 20, 3, 1100U + i);
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert_no_done_in_range(1100U, 35U);

    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 2345LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    assert_done_fifo_once(1100U, 35U, 2345U);
    assert(g_tracked_count == 0);
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 2361LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    assert(g_wl_nevs == 0);

    /* 3c. Nested sync subsurfaces (T -> sync P -> desync G & sync S) + ancestor commit + effective desync */
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20); /* P: sync under T */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 32);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 33, 32, 30); /* G: under P */
    wl_test_send_req(cidx, 33, 5, NULL);                  /* G: set_desync (effectively sync via P) */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 34);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 35, 34, 30); /* S: sync under P */
    wl_test_send_req(cidx, 30, 6, NULL);
    wl_test_send_req(cidx, 20, 6, NULL); /* commit tree stacks */

    /* Queue >16 callbacks across multiple commits on P (17), G (19), and S (18) */
    for (uint32_t i = 0; i < 10U; i++) wl_test_send_u32_1(cidx, 32, 3, 1200U + i);
    wl_test_send_req(cidx, 32, 6, NULL);
    for (uint32_t i = 10U; i < 19U; i++) wl_test_send_u32_1(cidx, 32, 3, 1200U + i);
    wl_test_send_req(cidx, 32, 6, NULL);

    for (uint32_t i = 0; i < 9U; i++) wl_test_send_u32_1(cidx, 34, 3, 1300U + i);
    wl_test_send_req(cidx, 34, 6, NULL);
    for (uint32_t i = 9U; i < 18U; i++) wl_test_send_u32_1(cidx, 34, 3, 1300U + i);
    wl_test_send_req(cidx, 34, 6, NULL);

    for (uint32_t i = 0; i < 8U; i++) wl_test_send_u32_1(cidx, 30, 3, 1400U + i);
    wl_test_send_req(cidx, 30, 6, NULL);
    for (uint32_t i = 8U; i < 17U; i++) wl_test_send_u32_1(cidx, 30, 3, 1400U + i);
    wl_test_send_req(cidx, 30, 6, NULL);

    /* VSync before root T commit MUST NOT fire any cached callbacks */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 3400LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    assert_no_done_in_range(1200U, 19U);
    assert_no_done_in_range(1300U, 18U);
    assert_no_done_in_range(1400U, 17U);

    /* Root T commit promotes P, G, S caches in order; VSync fires every callback once */
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert_no_done_in_range(1200U, 19U);
    assert_no_done_in_range(1300U, 18U);
    assert_no_done_in_range(1400U, 17U);

    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 3456LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    assert_done_fifo_once(1400U, 17U, 3456U);
    assert_done_fifo_once(1200U, 19U, 3456U);
    assert_done_fifo_once(1300U, 18U, 3456U);
    assert(g_tracked_count == 0);

    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 3472LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    assert(g_wl_nevs == 0);

    /* Effective set_desync on P promotes desync grandchild G without prematurely applying sync S */
    wl_test_clear_evs();
    for (uint32_t i = 0; i < 18U; i++) wl_test_send_u32_1(cidx, 32, 3, 1500U + i);
    wl_test_send_req(cidx, 32, 6, NULL); /* cached on G */
    for (uint32_t i = 0; i < 18U; i++) wl_test_send_u32_1(cidx, 34, 3, 1550U + i);
    wl_test_send_req(cidx, 34, 6, NULL); /* cached on S */
    wl_test_send_req(cidx, 31, 5, NULL); /* P: set_desync -> G promoted, S stays cached */
    wl_test_drain_client_out(cidx, peer);
    assert_no_done_in_range(1500U, 18U);
    assert_no_done_in_range(1550U, 18U);

    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 3500LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    assert_done_fifo_once(1500U, 18U, 3500U);
    assert_no_done_in_range(1550U, 18U);

    /* Commit P -> promotes sync child S -> fires on next VSync */
    wl_test_clear_evs();
    wl_test_send_req(cidx, 30, 6, NULL);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 3516LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    assert_done_fifo_once(1550U, 18U, 3516U);
    assert(g_tracked_count == 0);

    /* 3d. Cancel/destroy on live connection:
     *     sub_free_cached (wl_subsurface.destroy) MUST NOT fire done for unapplied cached callbacks,
     *     and MUST emit delete_id; wl_surface.destroy deletes pending, committed, and cached without done. */
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, OID_COMP, 0, 50);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 51, 50, 20); /* sync sub */
    for (uint32_t i = 0; i < 20U; i++) wl_test_send_u32_1(cidx, 50, 3, 1600U + i);
    wl_test_send_req(cidx, 50, 6, NULL); /* cached only, never applied */
    wl_test_send_req(cidx, 51, 0, NULL); /* wl_subsurface.destroy -> sub_free_cached */
    wl_test_drain_client_out(cidx, peer);
    assert_cancelled_no_done(1600U, 20U);
    assert(g_tracked_count == 0);
    wl_test_send_req(cidx, 50, 0, NULL); /* destroy surface 50 */

    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, OID_COMP, 0, 52);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 53, 52, 20);
    for (uint32_t i = 0; i < 18U; i++) wl_test_send_u32_1(cidx, 52, 3, 1700U + i);
    wl_test_send_req(cidx, 52, 6, NULL);
    wl_test_send_req(cidx, 20, 6, NULL); /* 1700..1717 committed */
    for (uint32_t i = 0; i < 18U; i++) wl_test_send_u32_1(cidx, 52, 3, 1720U + i);
    wl_test_send_req(cidx, 52, 6, NULL); /* 1720..1737 cached */
    for (uint32_t i = 0; i < 18U; i++) wl_test_send_u32_1(cidx, 52, 3, 1740U + i); /* 1740..1757 pending */
    wl_test_send_req(cidx, 52, 0, NULL); /* wl_surface.destroy(52) */
    wl_test_drain_client_out(cidx, peer);
    assert_cancelled_no_done(1720U, 18U);
    assert_cancelled_no_done(1740U, 18U);
    assert_cancelled_no_done(1700U, 18U);
    assert(g_tracked_count == 0);
    /* Destroying wl_subsurface afterwards must not fire or re-delete cached callbacks */
    wl_test_clear_evs();
    wl_test_send_req(cidx, 53, 0, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert_no_done_in_range(1720U, 18U);
    assert_no_delete_in_range(1720U, 18U);

    /* 3e. Unassigned & cursor surface commit paths:
     *     unassigned surface does NOT fire before commit, fires in FIFO order on commit via committed;
     *     cursor surface queues into committed on commit and fires on VSync once. */
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, OID_COMP, 0, 90);
    for (uint32_t i = 0; i < 20U; i++) wl_test_send_u32_1(cidx, 90, 3, 1800U + i);
    wl_test_drain_client_out(cidx, peer);
    assert_no_done_in_range(1800U, 20U);
    wl_test_send_req(cidx, 90, 6, NULL); /* commit -> pending->committed->fire */
    wl_test_drain_client_out(cidx, peer);
    assert_done_fifo_once(1800U, 20U, g_wl_evs[wl_test_find_ev(1800U, 0, 0)].args[0]);
    assert(frame_cb_queue_empty(&surf_get(&g_clients[cidx], 90)->committed_frame_cbs));
    assert(g_tracked_count == 0);
    wl_test_clear_evs();
    wl_test_send_req(cidx, 90, 6, NULL); /* second commit with no frame -> zero done */
    wl_test_drain_client_out(cidx, peer);
    assert(g_wl_nevs == 0);

    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_wl_jni_env, g_cls, w->win_id, JNI_TRUE);
    wl_test_run_pending();
    uint32_t enter_ser = g_clients[cidx].ptr_enter_serial;
    assert(enter_ser != 0);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 91);
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, enter_ser); mb_u32(&m, 91); mb_i32(&m, 0); mb_i32(&m, 0);
        wl_test_send_req(cidx, OID_PTR, 0, &m); /* wl_pointer.set_cursor */
    }
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    for (uint32_t i = 0; i < 20U; i++) wl_test_send_u32_1(cidx, 91, 3, 1850U + i);
    wl_test_drain_client_out(cidx, peer);
    assert_no_done_in_range(1850U, 20U);
    wl_test_send_req(cidx, 91, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert_no_done_in_range(1850U, 20U);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 4100LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    assert_done_fifo_once(1850U, 20U, 4100U);
    assert(g_tracked_count == 0);
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 4116LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    assert(g_wl_nevs == 0);

    /* 3f. apply_sub_cached post-unlock surface destroy (client alive) -> delete_id, zero done, zero leak */
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 32, 32, 0, 0xFF112233U, 1, 1);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 92);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 93, 92, 20);
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    for (uint32_t i = 0; i < 6U; i++) wl_test_send_u32_1(cidx, 92, 3, 1900U + i);
    wl_test_attach_commit(cidx, 92, 101, 0, 0, 1); /* cached */
    g_hook_destroy_cidx = cidx;
    g_hook_destroy_sid = 92;
    g_wl_gpu.ops.on_present_shm = hook_destroy_surf_on_present_shm;
    wl_test_send_req(cidx, 20, 6, NULL); /* apply_sub_cached -> present_sub_buffer unlocks -> destroys 92 */
    g_wl_gpu.ops.on_present_shm = NULL;
    wl_test_drain_client_out(cidx, peer);
    assert(g_clients[cidx].dead == 0);
    assert_cancelled_no_done(1900U, 6U);
    assert(g_tracked_count == 0);

    wl_test_teardown_client(cidx, peer);
    assert(g_tracked_count == 0);

    /* 3g. apply_sub_cached viewport error -> protocol error, zero done, zero leak */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    w = create_configured_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 16, 16, 0, 0xFF112233U, 1, 1);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20);
    wl_test_send_u32_2(cidx, OID_VIEWPORTER, 1, 32, 30);
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    send_viewport_source(cidx, 32, 0, 0, 32 << 8, 32 << 8); /* out of 16x16 buffer */
    for (uint32_t i = 0; i < 18U; i++) wl_test_send_u32_1(cidx, 30, 3, 2000U + i);
    wl_test_attach_commit(cidx, 30, 101, 0, 0, 1);
    wl_test_send_req(cidx, 20, 6, NULL);
    assert_protocol_error(cidx, peer, 32, WP_VIEWPORT_ERROR_OUT_OF_BUFFER);
    assert_no_done_in_range(2000U, 18U);
    assert(g_tracked_count == 0);
    wl_test_teardown_client(cidx, peer);
    assert(g_tracked_count == 0);

    /* 3h. apply_sub_cached post-unlock SIGBUS (client dies while unlocked) -> zero done, zero delete_id, zero leak */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    w = create_configured_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    wl_test_map_toplevel(w->win_id);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 16, 16, 0, 0xFF112233U, 1, 1);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20);
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    for (uint32_t i = 0; i < 18U; i++) wl_test_send_u32_1(cidx, 30, 3, 2100U + i);
    wl_test_attach_commit(cidx, 30, 101, 0, 0, 1);
    g_wl_gpu.present_shm_rc = -1; /* SIGBUS -> client dies inside present_sub_buffer */
    wl_test_send_req(cidx, 20, 6, NULL);
    g_wl_gpu.present_shm_rc = 1;
    assert_protocol_error(cidx, peer, 101, WL_SHM_ERROR_INVALID_FD);
    assert_no_done_in_range(2100U, 18U);
    assert_no_delete_in_range(2100U, 18U);
    assert(g_tracked_count == 0);
    wl_test_teardown_client(cidx, peer);
    assert(g_tracked_count == 0);

    /* 3i. Client disconnect (client_destroy) frees pending, committed, and cached locally (no done/delete_id) */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    w = create_configured_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20); /* sub id 31 > surf id 30 */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 45);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 40, 45, 20); /* sub id 40 < surf id 45 */
    wl_test_send_req(cidx, 20, 6, NULL);
    for (uint32_t i = 0; i < 20U; i++) wl_test_send_u32_1(cidx, 20, 3, 2200U + i);
    wl_test_send_req(cidx, 20, 6, NULL); /* committed on 20 */
    for (uint32_t i = 0; i < 20U; i++) wl_test_send_u32_1(cidx, 20, 3, 2220U + i); /* pending on 20 */
    for (uint32_t i = 0; i < 20U; i++) wl_test_send_u32_1(cidx, 30, 3, 2240U + i);
    wl_test_send_req(cidx, 30, 6, NULL); /* cached on sub 31 */
    for (uint32_t i = 0; i < 20U; i++) wl_test_send_u32_1(cidx, 45, 3, 2260U + i);
    wl_test_send_req(cidx, 45, 6, NULL); /* cached on sub 40 */
    assert(g_tracked_count == 80);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_teardown_client(cidx, peer); /* client_destroy */
    assert(g_tracked_count == 0);
    assert(g_wl_nevs == 0);

    /* 3j. Allocation failure on wl_surface.frame -> WL_DISPLAY_ERROR_NO_MEMORY, zero premature done, zero leak */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    w = create_configured_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    for (uint32_t i = 0; i < 5U; i++) wl_test_send_u32_1(cidx, 20, 3, 2300U + i);
    wl_test_send_req(cidx, 20, 6, NULL); /* 5 committed */
    for (uint32_t i = 0; i < 17U; i++) wl_test_send_u32_1(cidx, 20, 3, 2310U + i); /* 17 pending */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    assert(g_tracked_count == 22);

    g_fail_next_malloc = 1;
    wl_test_send_u32_1(cidx, 20, 3, 2399U); /* fails malloc -> OOM error, must NOT evict/fire existing cbs */
    assert(g_fail_next_malloc == 0);
    assert_protocol_error(cidx, peer, 1, WL_DISPLAY_ERROR_NO_MEMORY);
    assert_no_done_in_range(2300U, 5U);
    assert_no_done_in_range(2310U, 17U);
    assert(wl_test_find_ev(2399U, 0, 0) < 0);
    wl_test_teardown_client(cidx, peer);
    assert(g_tracked_count == 0);

    g_track_mallocs = 0;
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 3: wl_surface.frame unbounded FIFO, nested sync/desync, destroy/disconnect & OOM\n");
}

/* ============================================================================
 * Suite 4: wl_surface.set_buffer_scale(scale <= 0) protocol error
 * ============================================================================ */

static void assert_bad_buffer_scale(int32_t bad_scale) {
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    wl_test_send_u32_1(cidx, OID_COMP, 0, 20); /* create_surface(20) */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();

    send_set_buffer_scale(cidx, 20, bad_scale);
    assert_protocol_error(cidx, peer, 20, WL_SURFACE_ERROR_INVALID_SCALE);

    wl_test_teardown_client(cidx, peer);
}

static void test_suite4_set_buffer_scale_validation(void) {
    /* 4a. Non-positive scales MUST trigger WL_SURFACE_ERROR_INVALID_SCALE (0) on wl_surface */
    assert_bad_buffer_scale(0);
    assert_bad_buffer_scale(-1);
    assert_bad_buffer_scale(INT32_MIN);

    /* 4b. Positive scales remain valid and double-buffered */
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 20);
    struct wl_surf *s = surf_get(&g_clients[cidx], 20);
    assert(s != NULL && s->scale == 1);

    send_set_buffer_scale(cidx, 20, 2);
    assert(g_clients[cidx].dead == 0);
    assert(s->scale == 1 && s->has_pending_scale == 1 && s->p_scale == 2);

    wl_test_send_req(cidx, 20, 6, NULL); /* commit */
    assert(g_clients[cidx].dead == 0);
    assert(s->scale == 2 && s->has_pending_scale == 0);

    wl_test_teardown_client(cidx, peer);
    printf("  [PASS] Suite 4: wl_surface.set_buffer_scale(scale <= 0) WL_SURFACE_ERROR_INVALID_SCALE\n");
}

/* ============================================================================
 * Suite 5: Multi-rectangle wl_region (add, subtract, overflow, fall-through)
 * ============================================================================ */

static void test_suite5_multi_rect_input_regions(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    /* 5a. Two disjoint rects: interior gap must not match */
    wl_test_send_u32_1(cidx, OID_COMP, 1, 200); /* create_region(200) */
    send_region_op(cidx, 200, 1, 0, 0, 40, 40);
    send_region_op(cidx, 200, 1, 60, 0, 40, 40);
    struct wl_obj *ro = obj_get(&g_clients[cidx], 200);
    assert(ro && ro->type == OBJ_REGION && ro->ptr != NULL);
    struct wl_region *r = (struct wl_region *)ro->ptr;
    assert(!r->empty && !r->overflow && r->nrects == 2);
    assert(wl_region_contains_pt(r, 10.0, 10.0) == 1);
    assert(wl_region_contains_pt(r, 70.0, 10.0) == 1);
    assert(wl_region_contains_pt(r, 50.0, 10.0) == 0);
    assert(wl_region_contains_pt(r, 40.0, 10.0) == 0); /* half-open upper edge */

    /* 5b. Exact 4-way subtract cutout: center excluded, all 4 borders included */
    wl_test_send_u32_1(cidx, OID_COMP, 1, 201); /* create_region(201) */
    send_region_op(cidx, 201, 1, 0, 0, 100, 100);
    send_region_op(cidx, 201, 2, 30, 30, 40, 40);
    ro = obj_get(&g_clients[cidx], 201);
    assert(ro && ro->type == OBJ_REGION && ro->ptr != NULL);
    r = (struct wl_region *)ro->ptr;
    assert(!r->empty && !r->overflow && r->nrects == 4);
    assert(wl_region_contains_pt(r, 50.0, 50.0) == 0);
    assert(wl_region_contains_pt(r, 30.0, 30.0) == 0);
    assert(wl_region_contains_pt(r, 69.5, 69.5) == 0);
    assert(wl_region_contains_pt(r, 10.0, 50.0) == 1);
    assert(wl_region_contains_pt(r, 80.0, 50.0) == 1);
    assert(wl_region_contains_pt(r, 50.0, 10.0) == 1);
    assert(wl_region_contains_pt(r, 50.0, 80.0) == 1);

    /* 5c. Overflow past WL_MAX_REGION_RECTS (16) safely falls back to bbox */
    wl_test_send_u32_1(cidx, OID_COMP, 1, 202);
    for (int i = 0; i < WL_MAX_REGION_RECTS + 2; i++) {
        send_region_op(cidx, 202, 1, i * 10, 0, 4, 10);
    }
    ro = obj_get(&g_clients[cidx], 202);
    r = (struct wl_region *)ro->ptr;
    assert(!r->empty && r->overflow == 1);
    assert(r->x == 0 && r->y == 0 && r->w == (WL_MAX_REGION_RECTS + 1) * 10 + 4 && r->h == 10);
    assert(wl_region_contains_pt(r, 15.0, 5.0) == 1); /* inside bbox fallback */
    assert(wl_region_contains_pt(r, 15.0, 15.0) == 0);

    /* 5d. Subsurface partial cutout input region falls through to parent surface */
    ANativeWindow nw = { .dummy = 50 };
    struct wl_win *w = create_configured_toplevel(cidx, 20, 21, 22, &nw, 200, 200);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 200, 200, 1, 0xFF111111U, 1, 1);
    wl_test_create_shm_buf(cidx, OID_SHM, 102, 103, 100, 100, 0, 0xFF222222U, 1, 1);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);

    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20);
    send_sub_position(cidx, 31, 20, 20);
    wl_test_send_u32_1(cidx, 30, 5, 201); /* set_input_region(cutout 201) */
    wl_test_attach_commit(cidx, 30, 103, 0, 0, 1);
    wl_test_send_req(cidx, 20, 6, NULL); /* parent commit applies sync sub + input region */

    /* Border of subsurface at parent (25, 25) -> sub-local (5, 5) hits subsurface 30 */
    struct wl_surf *root = surf_get(&g_clients[cidx], 20);
    assert(root != NULL);
    uint32_t hit_sid = 0;
    int32_t hit_ox = 0, hit_oy = 0;
    assert(wl_surf_tree_hit_test(&g_clients[cidx], root, 0, 0, 25.0, 25.0, 200, 200, &hit_sid, &hit_ox, &hit_oy) == 1);
    assert(hit_sid == 30U && hit_ox == 20 && hit_oy == 20);
    /* Cutout hole at parent (70, 70) -> sub-local (50, 50) falls through to parent 20! */
    hit_sid = 0;
    assert(wl_surf_tree_hit_test(&g_clients[cidx], root, 0, 0, 70.0, 70.0, 200, 200, &hit_sid, &hit_ox, &hit_oy) == 1);
    assert(hit_sid == 20U && hit_ox == 0 && hit_oy == 0);

    /* Verify live pointer event dispatch follows the same fall-through */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, w->win_id, 0, 0, 10, 25.0f, 25.0f, 0);
    assert(g_clients[cidx].focused_ptr_surf == 30U);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, w->win_id, 0, 0, 20, 70.0f, 70.0f, 0);
    assert(g_clients[cidx].focused_ptr_surf == 20U);

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 5: multi-rect wl_region add/subtract/overflow and subsurface fall-through\n");
}

/* ============================================================================
 * Suite 6: wp_viewporter scaled source coords, BAD_SIZE, and OUT_OF_BUFFER
 * ============================================================================ */

static void test_suite6_wp_viewporter_conformance(void) {
    /* 6a. Scaled buffer (scale=2) + set_source without destination: source is already surface-local */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 60 };
    create_configured_toplevel(cidx, 20, 21, 22, &nw, 400, 300);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 200, 100, 1, 0xFF112233U, 1, 1);
    wl_test_send_u32_2(cidx, OID_VIEWPORTER, 1, 50, 20); /* get_viewport(50, 20) */
    send_set_buffer_scale(cidx, 20, 2);
    send_viewport_source(cidx, 50, 10 * 256, 5 * 256, 50 * 256, 30 * 256);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_clients[cidx].dead == 0);

    struct wl_surf *s = surf_get(&g_clients[cidx], 20);
    assert(s != NULL);
    int32_t lw = 0, lh = 0;
    assert(surf_log_size(s, &lw, &lh) == 1);
    assert(lw == 50 && lh == 30); /* NOT divided by scale=2 */
    int32_t bsx = 0, bsy = 0, bsw = 0, bsh = 0;
    surf_buf_src_rect(s, &bsx, &bsy, &bsw, &bsh);
    assert(bsx == 20 && bsy == 10 && bsw == 100 && bsh == 60); /* buffer-pixel crop */

    /* 6b. Fractional source size WITH destination set is valid */
    send_viewport_source(cidx, 50, 0, 0, 10 * 256 + 128, 10 * 256);
    send_viewport_dest(cidx, 50, 20, 20);
    wl_test_send_req(cidx, 20, 6, NULL);
    assert(g_clients[cidx].dead == 0);
    assert(surf_log_size(s, &lw, &lh) == 1 && lw == 20 && lh == 20);
    wl_test_teardown_client(cidx, peer);

    /* 6c. Fractional source size with destination UNSET raises WP_VIEWPORT_ERROR_BAD_SIZE (1) */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    create_configured_toplevel(cidx, 20, 21, 22, &nw, 200, 200);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 100, 100, 1, 0xFF112233U, 1, 1);
    wl_test_send_u32_2(cidx, OID_VIEWPORTER, 1, 50, 20);
    send_viewport_source(cidx, 50, 0, 0, 10 * 256 + 128, 10 * 256);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert_protocol_error(cidx, peer, 50, WP_VIEWPORT_ERROR_BAD_SIZE);
    wl_test_teardown_client(cidx, peer);

    /* 6d. Source rect exceeding scaled buffer bounds raises WP_VIEWPORT_ERROR_OUT_OF_BUFFER (2)
     *     even when fractional and destination is unset (OUT_OF_BUFFER takes precedence). */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    create_configured_toplevel(cidx, 20, 21, 22, &nw, 200, 200);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 200, 200, 1, 0xFF112233U, 1, 1);
    wl_test_send_u32_2(cidx, OID_VIEWPORTER, 1, 50, 20);
    send_set_buffer_scale(cidx, 20, 2); /* logical buffer size is 100x100 */
    send_viewport_source(cidx, 50, 60 * 256, 0, 40 * 256 + 128, 50 * 256); /* 60 + 40.5 = 100.5 > 100 */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert_protocol_error(cidx, peer, 50, WP_VIEWPORT_ERROR_OUT_OF_BUFFER);
    wl_test_teardown_client(cidx, peer);

    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 6: wp_viewporter scaled source coords, BAD_SIZE (1), and OUT_OF_BUFFER (2)\n");
}

/* ============================================================================
 * Suite 7: xdg_surface, cyclic xdg_toplevel.set_parent, and xdg_decoration
 * ============================================================================ */

static void test_suite7_xdg_and_decoration_validation(void) {
    /* 7a. get_xdg_surface on surface with existing subsurface role -> XDG_WM_BASE_ERROR_ROLE (0) */
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 20);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 21);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 22, 21, 20);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_send_u32_2(cidx, OID_XDG_BASE, 2, 23, 21); /* get_xdg_surface on subsurface */
    assert_protocol_error(cidx, peer, OID_XDG_BASE, XDG_WM_BASE_ERROR_ROLE);
    wl_test_teardown_client(cidx, peer);

    /* 7b. get_xdg_surface on surface with pending attached buffer -> INVALID_SURFACE_STATE (4) */
    wl_test_reset_server_state();
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 20);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 64, 64, 1, 0xFF000000U, 1, 1);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 0); /* attach only, no commit */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_send_u32_2(cidx, OID_XDG_BASE, 2, 21, 20);
    assert_protocol_error(cidx, peer, OID_XDG_BASE, XDG_WM_BASE_ERROR_INVALID_SURFACE_STATE);
    wl_test_teardown_client(cidx, peer);

    /* 7c. get_xdg_surface on surface with committed >256px buffer -> INVALID_SURFACE_STATE (4) */
    wl_test_reset_server_state();
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 20);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 300, 300, 1, 0xFF000000U, 1, 1);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_send_u32_2(cidx, OID_XDG_BASE, 2, 21, 20);
    assert_protocol_error(cidx, peer, OID_XDG_BASE, XDG_WM_BASE_ERROR_INVALID_SURFACE_STATE);
    wl_test_teardown_client(cidx, peer);

    /* 7d. Attaching buffer to unconfigured roleless xdg_surface -> UNCONFIGURED_BUFFER (3) */
    wl_test_reset_server_state();
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 20);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 64, 64, 1, 0xFF000000U, 1, 1);
    wl_test_send_u32_2(cidx, OID_XDG_BASE, 2, 21, 20);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 0);
    assert_protocol_error(cidx, peer, 21, XDG_SURFACE_ERROR_UNCONFIGURED_BUFFER);
    wl_test_teardown_client(cidx, peer);

    /* 7e. Cyclic xdg_toplevel.set_parent(self) -> XDG_TOPLEVEL_ERROR_INVALID_PARENT (1) */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    ANativeWindow nw1 = { .dummy = 71 };
    create_configured_toplevel(cidx, 20, 21, 22, &nw1, 200, 200);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, 22, 1, 22); /* set_parent(self) */
    assert_protocol_error(cidx, peer, 22, XDG_TOPLEVEL_ERROR_INVALID_PARENT);
    wl_test_teardown_client(cidx, peer);

    /* 7f. Cyclic xdg_toplevel.set_parent(descendant) (A <- B <- C, then A.set_parent(C)) -> INVALID_PARENT (1) */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    ANativeWindow nw2 = { .dummy = 72 }, nw3 = { .dummy = 73 };
    wl_test_map_toplevel(create_configured_toplevel(cidx, 20, 21, 22, &nw1, 200, 200)->win_id); /* A = 22 */
    wl_test_map_toplevel(create_configured_toplevel(cidx, 30, 31, 32, &nw2, 200, 200)->win_id); /* B = 32 */
    wl_test_map_toplevel(create_configured_toplevel(cidx, 40, 41, 42, &nw3, 200, 200)->win_id); /* C = 42 */
    wl_test_send_u32_1(cidx, 32, 1, 22); /* B.parent = A */
    wl_test_send_u32_1(cidx, 42, 1, 32); /* C.parent = B */
    assert(g_clients[cidx].dead == 0);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, 22, 1, 42); /* A.parent = C (cycle!) */
    assert_protocol_error(cidx, peer, 22, XDG_TOPLEVEL_ERROR_INVALID_PARENT);
    wl_test_teardown_client(cidx, peer);

    /* 7g. Early decoration requests latch mode without ending the initial configure
     *     until the first role layout arrives, then share the configure serial queue,
     *     and xdg_toplevel.destroy with live deco raises ZXDG_TOPLEVEL_DECORATION_V1_ERROR_ORPHANED (2) */
    wl_test_reset_server_state();
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 20);
    wl_test_send_u32_2(cidx, OID_XDG_BASE, 2, 21, 20);
    wl_test_send_u32_1(cidx, 21, 1, 22); /* get_toplevel */
    wl_test_send_u32_2(cidx, OID_DECO_MGR, 1, 25, 22); /* get_toplevel_decoration(25, 22) */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();

    wl_test_send_u32_1(cidx, 25, 1, WL_DECO_MODE_CLIENT); /* set_mode(CLIENT) before initial commit */
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_count_ev(25, 0) == 1 && wl_test_count_ev(21, 0) == 0);
    wl_test_clear_evs();
    wl_test_send_req(cidx, 20, 6, NULL);
    struct wl_win *w = &g_wins[surf_get(&g_clients[cidx], 20)->win_idx];
    wl_test_send_u32_1(cidx, 25, 1, WL_DECO_MODE_SERVER); /* same negotiated mode before layout */
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_count_ev(25, 0) == 0 && wl_test_count_ev(21, 0) == 0);
    assert(win_needs_initial_configure(w) && w->xdg->pending_len == 0);
    ANativeWindow nw = { .dummy = 1 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, w->win_id, (jobject)&nw, 320, 200, 320, 200, 120, 0));
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_count_ev(25, 0) == 0); /* same mode already latched in this cycle */
    int t_ev = wl_test_find_ev(22, 0, 0); /* xdg_toplevel.configure */
    int x_ev = wl_test_find_ev(21, 0, 0); /* xdg_surface.configure */
    assert(t_ev >= 0 && x_ev > t_ev && wl_test_count_ev(21, 0) == 1);
    assert(wl_test_ack_configure(cidx, 20) == g_wl_evs[x_ev].args[0]);

    wl_test_clear_evs();
    wl_test_send_req(cidx, 25, 2, NULL); /* unset_mode */
    wl_test_drain_client_out(cidx, peer);
    int d_ev = wl_test_find_ev(25, 0, 0);
    x_ev = wl_test_find_ev(21, 0, 0);
    assert(d_ev >= 0 && x_ev > d_ev);
    assert(wl_test_ack_configure(cidx, 20) == g_wl_evs[x_ev].args[0]);

    wl_test_clear_evs();
    wl_test_send_req(cidx, 22, 0, NULL); /* xdg_toplevel.destroy while deco 25 is still alive! */
    assert_protocol_error(cidx, peer, 25, ZXDG_TOPLEVEL_DECORATION_V1_ERROR_ORPHANED);
    wl_test_teardown_client(cidx, peer);

    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 7: xdg_surface role/buffer/unconfigured, cyclic set_parent, and xdg_decoration\n");
}

/* ============================================================================
 * Suite 8: Subsurface pointer drag grab & commit stationary-pointer re-hit-test
 * ============================================================================ */

static void test_suite8_subsurface_pointer_tracking(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 80 };
    struct wl_win *w = create_configured_toplevel(cidx, 20, 21, 22, &nw, 200, 200);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 200, 200, 1, 0xFF111111U, 1, 1);
    wl_test_create_shm_buf(cidx, OID_SHM, 102, 103, 50,  50,  0, 0xFF222222U, 1, 1);
    wl_test_create_shm_buf(cidx, OID_SHM, 104, 105, 50,  50,  0, 0xFF333333U, 1, 1);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);

    /* Create two overlapping 50x50 subsurfaces sub1(30, sub 31) and sub2(40, sub 41) at (0, 0) */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20);
    send_sub_position(cidx, 31, 0, 0);
    wl_test_attach_commit(cidx, 30, 103, 0, 0, 1);
    wl_test_send_req(cidx, 20, 6, NULL);

    wl_test_send_u32_1(cidx, OID_COMP, 0, 40);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 41, 40, 20);
    send_sub_position(cidx, 41, 0, 0);
    wl_test_attach_commit(cidx, 40, 105, 0, 0, 1);
    wl_test_send_req(cidx, 20, 6, NULL);

    /* 8a. Pointer enters topmost sub2 (40) at (10, 10); pressing button grabs sub2 during drag */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, w->win_id, 0, 0, 100, 10.0f, 10.0f, 0);
    assert(g_clients[cidx].focused_ptr_surf == 40U);

    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, w->win_id, 0, 1, 110, 10.0f, 10.0f, 272);
    assert(g_clients[cidx].nptr_btns == 1);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();

    /* Drag off sub2 onto parent at (120, 120): MUST keep focus on sub2 (40) and send motion! */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, w->win_id, 0, 0, 120, 120.0f, 120.0f, 0);
    wl_test_drain_client_out(cidx, peer);
    assert(g_clients[cidx].focused_ptr_surf == 40U);
    assert(wl_test_find_ev(OID_PTR, 1, 0) < 0); /* no wl_pointer.leave */
    int mot_ev = wl_test_find_ev(OID_PTR, 2, 0); /* wl_pointer.motion */
    assert(mot_ev >= 0 && (int32_t)g_wl_evs[mot_ev].args[1] == 120 * 256 && (int32_t)g_wl_evs[mot_ev].args[2] == 120 * 256);

    /* Release button at (120, 120): focus transitions cleanly to parent (20) */
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, w->win_id, 0, 2, 130, 120.0f, 120.0f, 272);
    wl_test_drain_client_out(cidx, peer);
    assert(g_clients[cidx].nptr_btns == 0);
    assert(g_clients[cidx].focused_ptr_surf == 20U);
    int lv_ev = wl_test_find_ev(OID_PTR, 1, 0); /* leave(40) */
    int en_ev = wl_test_find_ev(OID_PTR, 0, 0); /* enter(20) */
    assert(lv_ev >= 0 && g_wl_evs[lv_ev].args[1] == 40U);
    assert(en_ev > lv_ev && g_wl_evs[en_ev].args[1] == 20U);

    /* 8b. Stationary pointer over (5, 5) on sub2 (40): place_below(sub1) + parent commit switches focus to sub1 (30) */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, w->win_id, 0, 0, 140, 5.0f, 5.0f, 0);
    assert(g_clients[cidx].focused_ptr_surf == 40U);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();

    wl_test_send_u32_1(cidx, 41, 3, 30); /* sub2.place_below(sub1) */
    wl_test_send_req(cidx, 20, 6, NULL); /* parent commit */
    wl_test_drain_client_out(cidx, peer);
    assert(g_clients[cidx].focused_ptr_surf == 30U);
    lv_ev = wl_test_find_ev(OID_PTR, 1, 0);
    en_ev = wl_test_find_ev(OID_PTR, 0, 0);
    assert(lv_ev >= 0 && g_wl_evs[lv_ev].args[1] == 40U);
    assert(en_ev > lv_ev && g_wl_evs[en_ev].args[1] == 30U);

    /* place_above(sub1) + parent commit switches focus back to sub2 (40) */
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, 41, 2, 30); /* sub2.place_above(sub1) */
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert(g_clients[cidx].focused_ptr_surf == 40U);
    lv_ev = wl_test_find_ev(OID_PTR, 1, 0);
    en_ev = wl_test_find_ev(OID_PTR, 0, 0);
    assert(lv_ev >= 0 && g_wl_evs[lv_ev].args[1] == 30U);
    assert(en_ev > lv_ev && g_wl_evs[en_ev].args[1] == 40U);

    /* 8c. Subsurface set_position moves under and out from under a stationary pointer at (80, 80) */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, w->win_id, 0, 0, 150, 80.0f, 80.0f, 0);
    assert(g_clients[cidx].focused_ptr_surf == 20U);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();

    send_sub_position(cidx, 41, 60, 60); /* sub2 moves to [60..110, 60..110] covering (80, 80) */
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert(g_clients[cidx].focused_ptr_surf == 40U);
    en_ev = wl_test_find_ev(OID_PTR, 0, 0);
    assert(en_ev >= 0 && g_wl_evs[en_ev].args[1] == 40U &&
           (int32_t)g_wl_evs[en_ev].args[2] == 20 * 256 && (int32_t)g_wl_evs[en_ev].args[3] == 20 * 256);

    wl_test_clear_evs();
    send_sub_position(cidx, 41, 0, 0); /* sub2 moves back out from under (80, 80) */
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert(g_clients[cidx].focused_ptr_surf == 20U);
    en_ev = wl_test_find_ev(OID_PTR, 0, 0);
    assert(en_ev >= 0 && g_wl_evs[en_ev].args[1] == 20U &&
           (int32_t)g_wl_evs[en_ev].args[2] == 80 * 256 && (int32_t)g_wl_evs[en_ev].args[3] == 80 * 256);

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 8: subsurface pointer drag grab and commit re-hit-test\n");
}

int main(void) {
    printf("Running wl_protocol_conformance_test...\n");
    test_suite1_shm_pool_bounds_and_errors();
    test_suite2_nested_subsurface_commits();
    test_suite3_multi_frame_callbacks();
    test_suite4_set_buffer_scale_validation();
    test_suite5_multi_rect_input_regions();
    test_suite6_wp_viewporter_conformance();
    test_suite7_xdg_and_decoration_validation();
    test_suite8_subsurface_pointer_tracking();
    printf("ALL wl_protocol_conformance_test PASSED\n");
    return 0;
}
