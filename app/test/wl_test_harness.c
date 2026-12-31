/*
 * Shared host-side Wayland test harness implementation.
 */
#include "wl_test_harness.h"
#include <assert.h>
#include <semaphore.h>

#define WLGPU_TEST_BUF_MAGIC 0x574C4742

/* ============================================================================
 * 1. Mock wlgpu backend
 * ============================================================================ */

struct wl_test_gpu_state g_wl_gpu = {
    .present_rect_done_fd = -1,
};

static _Thread_local int t_op_locks_held = 0;

void wl_test_assert_glock_unlocked(const char *where) {
    int rc = pthread_mutex_trylock(&g_lock);
    for (int i = 0; rc == EBUSY && i < 2000; i++) {
        usleep(100);
        rc = pthread_mutex_trylock(&g_lock);
    }
    if (rc != 0) {
        fprintf(stderr, "FAIL: g_lock WAS HELD inside %s (trylock=%d)\n", where, rc);
        abort();
    }
    pthread_mutex_unlock(&g_lock);
}

static void maybe_assert_glock_unlocked(const char *where) {
    if (g_wl_gpu.check_glock_unlocked) wl_test_assert_glock_unlocked(where);
}

static void enter_op_lock(struct wlgpu_win *gw, const char *where) {
    if (g_wl_gpu.check_nested_op_lock && t_op_locks_held != 0) {
        fprintf(stderr, "FAIL: nested op_lock acquisition inside %s (held=%d)\n",
                where, t_op_locks_held);
        abort();
    }
    pthread_mutex_lock(&gw->op_lock);
    t_op_locks_held++;
}

static void leave_op_lock(struct wlgpu_win *gw) {
    t_op_locks_held--;
    pthread_mutex_unlock(&gw->op_lock);
}

static int lock_op_if_valid(struct wlgpu_win *gw, uint32_t expected_gen, const char *where) {
    maybe_assert_glock_unlocked(where);
    if (!gw) return 0;
    enter_op_lock(gw, where);
    if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
        __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0) {
        leave_op_lock(gw);
        return 0;
    }
    return 1;
}

void wl_test_gpu_reset(void) {
    int live_gws = __atomic_load_n(&g_wl_gpu.live_gws, __ATOMIC_ACQUIRE);
    int live_gbufs = __atomic_load_n(&g_wl_gpu.live_gbufs, __ATOMIC_ACQUIRE);
    int live_grefs = __atomic_load_n(&g_wl_gpu.live_grefs, __ATOMIC_ACQUIRE);
    memset(&g_wl_gpu, 0, sizeof(g_wl_gpu));
    g_wl_gpu.present_rect_done_fd = -1;
    g_wl_gpu.sink_mode = -1;
    __atomic_store_n(&g_wl_gpu.live_gws, live_gws, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.live_gbufs, live_gbufs, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.live_grefs, live_grefs, __ATOMIC_RELEASE);
}

void wl_test_gpu_enable_mock(int check_glock_unlocked) {
    wl_test_gpu_reset();
    g_wl_gpu.available = 1;
    g_wl_gpu.sync_fd_flags = 1;
    g_wl_gpu.present_rect_rc = 1;
    g_wl_gpu.present_try_rc = 1;
    g_wl_gpu.present_shm_rc = 1;
    g_wl_gpu.present_rgba_rc = 1;
    g_wl_gpu.check_glock_unlocked = check_glock_unlocked;
}

void wl_test_gpu_simulate_tx_complete(struct wlgpu_win *gw, uint64_t latch_us) {
    assert(gw != NULL);
    int do_wake = 0;
    pthread_mutex_lock(&gw->lock);
    if (!gw->destroyed) {
        gw->tx_done_us = latch_us;
        gw->tx_done_seq++;
        if (gw->ext_wake) {
            gw->ext_wake = 0;
            do_wake = 1;
        }
    }
    pthread_mutex_unlock(&gw->lock);
    if (do_wake) {
        void (*cb)(void) = __atomic_load_n(&g_wl_gpu.wake_cb, __ATOMIC_ACQUIRE);
        if (cb) cb();
    }
}

int wlgpu_init_target(const char *p, int target_mode) {
    maybe_assert_glock_unlocked("wlgpu_init_target");
    __atomic_fetch_add(&g_wl_gpu.cnt_init_target, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_init_target_mode = target_mode;
    snprintf(g_wl_gpu.last_init_path, sizeof(g_wl_gpu.last_init_path), "%s", p ? p : "");
    if (g_wl_gpu.init_target_fail ||
        (target_mode != WLGPU_TARGET_CUSTOM_ICD && target_mode != WLGPU_TARGET_SYSVK) ||
        (target_mode == WLGPU_TARGET_CUSTOM_ICD && (!p || !p[0]))) {
        g_wl_gpu.available = 0;
        g_wl_gpu.driver_mode = WLGPU_MODE_NONE;
        g_wl_gpu.has_drm_mod = 0;
        g_wl_gpu.needs_guest_sync = 0;
        g_wl_gpu.has_dmaheap_import = 0;
        return 0;
    }
    g_wl_gpu.available = 1;
    g_wl_gpu.has_drm_mod = 1;
    g_wl_gpu.driver_mode = (target_mode == WLGPU_TARGET_SYSVK) ? WLGPU_MODE_SYSVK : WLGPU_MODE_TURNIP;
    return 1;
}
int wlgpu_init(const char *p) {
    maybe_assert_glock_unlocked("wlgpu_init");
    __atomic_fetch_add(&g_wl_gpu.cnt_init, 1, __ATOMIC_RELAXED);
    snprintf(g_wl_gpu.last_init_path, sizeof(g_wl_gpu.last_init_path), "%s", p ? p : "");
    return g_wl_gpu.available;
}
void wlgpu_shutdown(void) {
    maybe_assert_glock_unlocked("wlgpu_shutdown");
    __atomic_fetch_add(&g_wl_gpu.cnt_shutdown, 1, __ATOMIC_RELAXED);
    g_wl_gpu.available = 0;
    g_wl_gpu.driver_mode = WLGPU_MODE_NONE;
    g_wl_gpu.has_drm_mod = 0;
    g_wl_gpu.needs_guest_sync = 0;
    g_wl_gpu.has_dmaheap_import = 0;
}
int wlgpu_available(void) { return g_wl_gpu.available; }
int wlgpu_driver_mode(void) { return g_wl_gpu.available ? g_wl_gpu.driver_mode : WLGPU_MODE_NONE; }
int wlgpu_has_ubwc(void) { return g_wl_gpu.available && g_wl_gpu.has_ubwc; }
int wlgpu_has_drm_mod(void) { return g_wl_gpu.available && g_wl_gpu.has_drm_mod; }
int wlgpu_has_afbc(void) { return g_wl_gpu.available && g_wl_gpu.has_afbc; }
int wlgpu_has_sync_fd(void) { return g_wl_gpu.available ? g_wl_gpu.sync_fd_flags : 0; }
int wlgpu_needs_guest_present_sync(void) { return g_wl_gpu.available && g_wl_gpu.needs_guest_sync; }
int wlgpu_has_dmaheap_import(void) { return g_wl_gpu.available && g_wl_gpu.has_dmaheap_import; }
const char *wlgpu_last_error(void) { return ""; }
void wlgpu_copy_last_error(char *out, size_t cap) {
    if (out && cap > 0) out[0] = '\0';
}
int wlgpu_probe_system_vulkan(char *out_buf, size_t out_cap) {
    maybe_assert_glock_unlocked("wlgpu_probe_system_vulkan");
    __atomic_fetch_add(&g_wl_gpu.cnt_probe_sysvk, 1, __ATOMIC_RELAXED);
    if (!out_buf || out_cap == 0) return 0;
    const char *msg = g_wl_gpu.probe_sysvk_reply
        ? g_wl_gpu.probe_sysvk_reply
        : "dev=MockGPU api=1.3.296 drv=0x1 mem_fd=1 dmabuf=1 drm_mod=1 ahb=1 fence_fd=1 sem_fd=1 sync_fd=1 lin_mod=1";
    snprintf(out_buf, out_cap, "%s", msg);
    return strncmp(msg, "err=", 4) != 0;
}
void wlgpu_set_wake_cb(void (*cb)(void)) { __atomic_store_n(&g_wl_gpu.wake_cb, cb, __ATOMIC_RELEASE); }
void wlgpu_wait_idle(void) { maybe_assert_glock_unlocked("wlgpu_wait_idle"); }

struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t o, uint32_t s, uint32_t f, uint64_t m) {
    (void)o; (void)s; (void)f; (void)m;
    maybe_assert_glock_unlocked("wlgpu_import_dmabuf");
    if (!g_wl_gpu.available) {
        if (fd >= 0) close(fd);
        return NULL;
    }
    __atomic_fetch_add(&g_wl_gpu.cnt_import, 1, __ATOMIC_RELAXED);
    struct wlgpu_buf *b = calloc(1, sizeof(*b));
    assert(b != NULL);
    b->magic = WLGPU_TEST_BUF_MAGIC;
    b->fd = fd;
    b->w = w;
    b->h = h;
    b->opaque = (f == 0x34325258U || f == 0x34324258U) ? 1 : 0;
    __atomic_fetch_add(&g_wl_gpu.live_gbufs, 1, __ATOMIC_RELAXED);
    return b;
}

void wlgpu_free_dmabuf(struct wlgpu_buf *b) {
    maybe_assert_glock_unlocked("wlgpu_free_dmabuf");
    if (!b) return;
    assert(b->magic == WLGPU_TEST_BUF_MAGIC);
    b->magic = 0;
    if (b->fd >= 0) close(b->fd);
    free(b);
    __atomic_fetch_add(&g_wl_gpu.cnt_free_dmabuf, 1, __ATOMIC_RELAXED);
    __atomic_fetch_sub(&g_wl_gpu.live_gbufs, 1, __ATOMIC_RELAXED);
}

struct wlgpu_win *wlgpu_win_ensure(struct wlgpu_win **winp) {
    if (!winp) return NULL;
    if (*winp) return *winp;
    struct wlgpu_win *gw = calloc(1, sizeof(*gw));
    assert(gw != NULL);
    gw->refs = 1;
    pthread_mutex_init(&gw->op_lock, NULL);
    pthread_mutex_init(&gw->lock, NULL);
    __atomic_fetch_add(&g_wl_gpu.live_gws, 1, __ATOMIC_RELAXED);
    *winp = gw;
    return gw;
}

void wlgpu_win_ref(struct wlgpu_win *gw) {
    if (gw) __atomic_fetch_add(&gw->refs, 1, __ATOMIC_RELAXED);
}

void wlgpu_win_unref(struct wlgpu_win *gw) {
    if (!gw) return;
    if (__atomic_sub_fetch(&gw->refs, 1, __ATOMIC_ACQ_REL) == 0) {
        pthread_mutex_destroy(&gw->lock);
        pthread_mutex_destroy(&gw->op_lock);
        free(gw);
        __atomic_fetch_sub(&g_wl_gpu.live_gws, 1, __ATOMIC_RELAXED);
    }
}

uint32_t wlgpu_win_cancel_wait(struct wlgpu_win *gw) {
    if (!gw) return 0U;
    pthread_mutex_lock(&gw->lock);
    uint32_t gen = __atomic_add_fetch(&gw->detach_gen, 1U, __ATOMIC_ACQ_REL);
    pthread_mutex_unlock(&gw->lock);
    return gen;
}

uint32_t wlgpu_win_detach_gen(const struct wlgpu_win *gw) {
    return gw ? __atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) : 0U;
}

void wlgpu_win_set_tx_wake(struct wlgpu_win *gw, int ext_vsync, int wake) {
    if (!gw) return;
    pthread_mutex_lock(&gw->lock);
    gw->ext_vsync = ext_vsync ? 1 : 0;
    gw->ext_wake = (ext_vsync && wake) ? 1 : 0;
    pthread_mutex_unlock(&gw->lock);
}

void wlgpu_win_set_stream_culled(struct wlgpu_win *gw, int culled) {
    if (!gw) return;
    __atomic_store_n(&gw->stream_culled, culled ? 1 : 0, __ATOMIC_RELEASE);
}

uint32_t wlgpu_win_tx_done_seq(const struct wlgpu_win *gw, uint64_t *out_us) {
    if (!gw) {
        if (out_us) *out_us = 0;
        return 0U;
    }
    struct wlgpu_win *w = (struct wlgpu_win *)gw;
    pthread_mutex_lock(&w->lock);
    uint32_t seq = w->tx_done_seq;
    if (out_us) *out_us = w->tx_done_us;
    pthread_mutex_unlock(&w->lock);
    return seq;
}

int wlgpu_present_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, float hz, int opaque_override,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd) {
    (void)sx; (void)sy; (void)sw; (void)sh;
    if (out_done_fd) *out_done_fd = -1;
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_present_rect")) return WLGPU_PRESENT_ABORTED;
    __atomic_fetch_add(&g_wl_gpu.cnt_present_rect, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_present_hz = hz;
    int eff_opaque = ((b && b->opaque) || opaque_override) ? 1 : 0;
    g_wl_gpu.last_rect = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z,
        .visible = 1, .opaque = eff_opaque, .hz = hz
    };
    if (out_done_fd && g_wl_gpu.present_rect_done_fd >= 0) {
        *out_done_fd = g_wl_gpu.present_rect_done_fd;
        g_wl_gpu.present_rect_done_fd = -1;
    }
    gw->attached = 1;
    gw->has_slot = 1;
    if (nw && __atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE) && nw == g_wl_gpu.sink_nw) {
        if (!__atomic_load_n(&gw->stream_culled, __ATOMIC_ACQUIRE)) {
            wlgpu_stream_sink_mark_dirty();
        }
        wl_test_gpu_simulate_tx_complete(gw, now_us());
    }
    int rc = g_wl_gpu.present_rect_rc;
    leave_op_lock(gw);
    if (g_wl_gpu.ops.after_present_rect) g_wl_gpu.ops.after_present_rect();
    return rc;
}

int wlgpu_present_rect_try(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                           int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                           int32_t z, float hz, int opaque_override,
                           int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int mb, int *out_done_fd) {
    (void)sx; (void)sy; (void)sw; (void)sh;
    if (out_done_fd) *out_done_fd = -1;
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_present_rect_try")) return WLGPU_PRESENT_ABORTED;
    __atomic_fetch_add(&g_wl_gpu.cnt_present_try, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_present_hz = hz;
    g_wl_gpu.last_max_busy = mb;
    int eff_opaque = ((b && b->opaque) || opaque_override) ? 1 : 0;
    g_wl_gpu.last_rect = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z,
        .visible = 1, .opaque = eff_opaque, .hz = hz
    };
    int rc;
    if (g_wl_gpu.ops.on_present_rect_try) {
        rc = g_wl_gpu.ops.on_present_rect_try(gw, expected_gen, out_done_fd);
    } else {
        if (out_done_fd && g_wl_gpu.present_rect_done_fd >= 0) {
            *out_done_fd = g_wl_gpu.present_rect_done_fd;
            g_wl_gpu.present_rect_done_fd = -1;
        }
        gw->attached = 1;
        gw->has_slot = 1;
        if (nw && __atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE) && nw == g_wl_gpu.sink_nw) {
            if (!__atomic_load_n(&gw->stream_culled, __ATOMIC_ACQUIRE)) {
                wlgpu_stream_sink_mark_dirty();
            }
            wl_test_gpu_simulate_tx_complete(gw, now_us());
        }
        rc = g_wl_gpu.present_try_rc;
    }
    leave_op_lock(gw);
    return rc;
}

int wlgpu_present_shm(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                      int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                      int32_t z, float hz, int opaque,
                      const uint8_t *src_base, uint32_t src_stride,
                      uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    (void)sx; (void)sy; (void)sw; (void)sh;
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_present_shm")) return WLGPU_PRESENT_ABORTED;
    __atomic_fetch_add(&g_wl_gpu.cnt_present_shm, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_present_hz = hz;
    g_wl_gpu.last_shm = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z,
        .visible = 1, .opaque = opaque ? 1 : 0, .hz = hz, .w_px = bw, .h_px = bh
    };
    int rc;
    if (g_wl_gpu.ops.on_present_shm) {
        rc = g_wl_gpu.ops.on_present_shm(gw, expected_gen, src_base, src_stride, bw, bh, opaque);
    } else {
        gw->attached = 1;
        gw->has_slot = 1;
        if (nw && __atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE) && nw == g_wl_gpu.sink_nw) {
            if (!__atomic_load_n(&gw->stream_culled, __ATOMIC_ACQUIRE)) {
                wlgpu_stream_sink_mark_dirty();
            }
            wl_test_gpu_simulate_tx_complete(gw, now_us());
        }
        rc = g_wl_gpu.present_shm_rc;
    }
    leave_op_lock(gw);
    return rc;
}

int wlgpu_present_rgba(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, const uint32_t *rgba, uint32_t w_px, uint32_t h_px) {
    maybe_assert_glock_unlocked("wlgpu_present_rgba");
    if (g_wl_gpu.ops.on_pre_present_rgba) {
        void (*fn)(struct wlgpu_win *) = g_wl_gpu.ops.on_pre_present_rgba;
        g_wl_gpu.ops.on_pre_present_rgba = NULL;
        fn(gw);
    }
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_present_rgba")) return WLGPU_PRESENT_ABORTED;
    __atomic_fetch_add(&g_wl_gpu.cnt_present_rgba, 1, __ATOMIC_RELAXED);
    int premul_ok = 1;
    uint32_t nz = 0;
    if (rgba) {
        for (uint32_t i = 0; i < w_px * h_px; i++) {
            uint32_t p = rgba[i];
            uint32_t r = p & 0xFFU, g = (p >> 8) & 0xFFU, b = (p >> 16) & 0xFFU, a = (p >> 24) & 0xFFU;
            if (r > a || g > a || b > a) premul_ok = 0;
            if (a > 0) nz++;
        }
    }
    g_wl_gpu.last_rgba = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z,
        .visible = 1, .w_px = w_px, .h_px = h_px,
        .first_px = (rgba && w_px && h_px) ? rgba[0] : 0,
        .corner_px = (rgba && w_px && h_px) ? rgba[w_px - 1] : 0,
        .center_px = (rgba && w_px && h_px) ? rgba[(size_t)(h_px / 2) * (size_t)w_px + (size_t)(w_px / 2)] : 0,
        .non_zero_px = nz,
        .premul_ok = premul_ok,
    };
    gw->attached = 1;
    int rc = g_wl_gpu.present_rgba_rc;
    leave_op_lock(gw);
    return rc;
}

void wlgpu_cursor_move(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, int visible) {
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_cursor_move")) return;
    __atomic_fetch_add(&g_wl_gpu.cnt_cursor_move, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_move = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = visible
    };
    leave_op_lock(gw);
}

void wlgpu_win_set_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                        int32_t z, int visible) {
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_win_set_rect")) return;
    __atomic_fetch_add(&g_wl_gpu.cnt_set_rect, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_set_rect = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = visible
    };
    leave_op_lock(gw);
}

void wlgpu_win_detach(struct wlgpu_win *gw) {
    maybe_assert_glock_unlocked("wlgpu_win_detach");
    if (!gw) return;
    if (g_wl_gpu.ops.on_pre_detach) {
        void (*fn)(struct wlgpu_win *) = g_wl_gpu.ops.on_pre_detach;
        g_wl_gpu.ops.on_pre_detach = NULL;
        fn(gw);
    }
    wlgpu_win_cancel_wait(gw);
    enter_op_lock(gw, "wlgpu_win_detach");
    pthread_mutex_lock(&gw->lock);
    gw->attached = 0;
    gw->ext_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    __atomic_fetch_add(&g_wl_gpu.cnt_detach, 1, __ATOMIC_RELAXED);
    leave_op_lock(gw);
}

void wlgpu_win_destroy(struct wlgpu_win **winp) {
    maybe_assert_glock_unlocked("wlgpu_win_destroy");
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    *winp = NULL;
    wlgpu_win_cancel_wait(gw);
    enter_op_lock(gw, "wlgpu_win_destroy");
    pthread_mutex_lock(&gw->lock);
    __atomic_store_n(&gw->destroyed, 1, __ATOMIC_RELEASE);
    gw->attached = 0;
    gw->has_slot = 0;
    gw->ext_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    __atomic_fetch_add(&g_wl_gpu.cnt_destroy, 1, __ATOMIC_RELAXED);
    leave_op_lock(gw);
    wlgpu_win_unref(gw);
}

static pthread_mutex_t g_mock_sink_lock = PTHREAD_MUTEX_INITIALIZER;

/* Real multi-threaded mock Desktop wl-comp & wl-sink-reaper for bounded-close & wakeup tests. */
struct mock_desk_ov {
    int allocated;
    int32_t w, h;
    size_t bytes;
};

struct mock_sink_ctx {
    int mode;
    ANativeWindow *enc_nw;
    int32_t w, h, fps;
    void *host_ref;
    void (*retire_host_ref)(void *);
    wlgpu_desktop_expand_fn expand_fn;
    void *expand_user;

    pthread_mutex_t sched_lock;
    pthread_cond_t comp_cv;
    pthread_cond_t comp_done_cv;
    pthread_t comp_thread;
    int comp_started;
    int comp_stop;
    int comp_done;
    int comp_paused;
    int has_scene;
    int scene_dirty;
    int content_dirty;
    int scene_ncmds;
    uint32_t scene_clear;
    uint32_t scene_epoch;
    int32_t scene_ints[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
    float   scene_floats[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];

    pthread_mutex_t ov_lock;
    struct mock_desk_ov ovs[WLGPU_OVERLAY_MAX_SLOTS];
    size_t ov_total_bytes;

    struct mock_sink_ctx *reap_next;
};

static struct mock_sink_ctx *g_mock_ctx = NULL;
static pthread_mutex_t g_mock_reap_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_mock_reap_cv = PTHREAD_COND_INITIALIZER;
static pthread_cond_t  g_mock_reaped_cv = PTHREAD_COND_INITIALIZER;
static struct mock_sink_ctx *g_mock_reap_head = NULL;
static struct mock_sink_ctx *g_mock_reap_tail = NULL;
static int g_mock_reap_started = 0;

static void mock_ctx_destroy(struct mock_sink_ctx *c) {
    if (!c) return;
    pthread_mutex_destroy(&c->ov_lock);
    pthread_cond_destroy(&c->comp_done_cv);
    pthread_cond_destroy(&c->comp_cv);
    pthread_mutex_destroy(&c->sched_lock);
    free(c);
}

static void *mock_desk_comp_main(void *arg) {
    struct mock_sink_ctx *c = (struct mock_sink_ctx *)arg;
    int32_t lints[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
    float   lfloats[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];
    struct wlgpu_comp_layer layers[WLGPU_STREAM_MAX_LAYERS];

    for (;;) {
        int do_draw = 0;
        int ncmds = 0;
        uint32_t clear_argb = 0;
        uint32_t epoch = 0;

        pthread_mutex_lock(&c->sched_lock);
        while (!c->comp_stop && (c->comp_paused || !c->scene_dirty)) {
            pthread_cond_wait(&c->comp_cv, &c->sched_lock);
        }
        if (c->comp_stop) {
            pthread_mutex_unlock(&c->sched_lock);
            break;
        }
        __atomic_fetch_add(&g_wl_gpu.desk_comp_wake_count, 1, __ATOMIC_ACQ_REL);
        if (!c->comp_paused && c->scene_dirty) {
            do_draw = 1;
            ncmds = c->scene_ncmds;
            clear_argb = c->scene_clear;
            epoch = c->scene_epoch;
            if (ncmds > 0) {
                memcpy(lints, c->scene_ints, (size_t)ncmds * WLGPU_SCENE_INT_STRIDE * sizeof(int32_t));
                memcpy(lfloats, c->scene_floats, (size_t)ncmds * WLGPU_SCENE_FLOAT_STRIDE * sizeof(float));
            }
            c->scene_dirty = 0;
            __atomic_store_n(&c->content_dirty, 0, __ATOMIC_RELEASE);
        }
        pthread_mutex_unlock(&c->sched_lock);

        if (do_draw) {
            int32_t cw = __atomic_load_n(&c->w, __ATOMIC_ACQUIRE);
            int32_t ch = __atomic_load_n(&c->h, __ATOMIC_ACQUIRE);
            int nl = 0;
            if (c->expand_fn && ncmds > 0) {
                nl = c->expand_fn(lints, lfloats, ncmds, layers, WLGPU_STREAM_MAX_LAYERS,
                                  cw, ch, c->expand_user);
            }
            if (g_wl_gpu.ops.on_desk_comp_frame) {
                g_wl_gpu.ops.on_desk_comp_frame((uint64_t)(__atomic_load_n(&g_wl_gpu.desk_comp_frame_count, __ATOMIC_ACQUIRE) + 1));
            }
            pthread_mutex_lock(&g_mock_sink_lock);
            g_wl_gpu.desk_last_nlayers = nl;
            g_wl_gpu.desk_last_clear_argb = clear_argb;
            g_wl_gpu.desk_last_epoch = epoch;
            if (nl > 0) memcpy(g_wl_gpu.desk_last_layers, layers, (size_t)nl * sizeof(layers[0]));
            __atomic_fetch_add(&g_wl_gpu.sink_submitted, 1ULL, __ATOMIC_RELEASE);
            pthread_mutex_unlock(&g_mock_sink_lock);

            for (int i = 0; i < nl; i++) {
                if (layers[i].gw) wlgpu_win_unref(layers[i].gw);
            }
            __atomic_fetch_add(&g_wl_gpu.desk_comp_frame_count, 1, __ATOMIC_ACQ_REL);
        }
    }

    pthread_mutex_lock(&c->sched_lock);
    c->comp_done = 1;
    pthread_cond_broadcast(&c->comp_done_cv);
    pthread_mutex_unlock(&c->sched_lock);
    return NULL;
}

static _Thread_local int on_reaper;

static void *mock_reaper_main(void *arg) {
    (void)arg;
    on_reaper = 1;
    for (;;) {
        pthread_mutex_lock(&g_mock_reap_mu);
        while (!g_mock_reap_head) {
            pthread_cond_wait(&g_mock_reap_cv, &g_mock_reap_mu);
        }
        struct mock_sink_ctx *c = g_mock_reap_head;
        g_mock_reap_head = c->reap_next;
        if (!g_mock_reap_head) g_mock_reap_tail = NULL;
        c->reap_next = NULL;
        pthread_mutex_unlock(&g_mock_reap_mu);

        if (c->comp_started) {
            pthread_join(c->comp_thread, NULL);
            c->comp_started = 0;
        }
        void *href = c->host_ref;
        void (*retire_fn)(void *) = c->retire_host_ref;
        c->host_ref = NULL;
        if (href && retire_fn) retire_fn(href);
        mock_ctx_destroy(c);
        pthread_mutex_lock(&g_mock_reap_mu);
        g_wl_gpu.cnt_sink_reaper_done++;
        pthread_cond_broadcast(&g_mock_reaped_cv);
        pthread_mutex_unlock(&g_mock_reap_mu);
    }
    return NULL;
}

static void mock_reaper_enqueue(struct mock_sink_ctx *c) {
    pthread_mutex_lock(&g_mock_reap_mu);
    if (!g_mock_reap_started) {
        pthread_t tid;
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        if (pthread_create(&tid, &attr, mock_reaper_main, NULL) == 0) g_mock_reap_started = 1;
        pthread_attr_destroy(&attr);
    }
    c->reap_next = NULL;
    if (g_mock_reap_tail) { g_mock_reap_tail->reap_next = c; g_mock_reap_tail = c; }
    else { g_mock_reap_head = g_mock_reap_tail = c; }
    pthread_cond_signal(&g_mock_reap_cv);
    pthread_mutex_unlock(&g_mock_reap_mu);
}

int wl_test_wait_desk_frames(int target_frames, int timeout_ms) {
    for (int i = 0; i < timeout_ms * 2; i++) {
        if (__atomic_load_n(&g_wl_gpu.desk_comp_frame_count, __ATOMIC_ACQUIRE) >= target_frames) return 1;
        usleep(500);
    }
    return __atomic_load_n(&g_wl_gpu.desk_comp_frame_count, __ATOMIC_ACQUIRE) >= target_frames;
}

int wl_test_wait_reaper_done(int target_done, int timeout_ms) {
    struct timespec end;
    clock_gettime(CLOCK_REALTIME, &end);
    end.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    end.tv_sec += timeout_ms / 1000 + end.tv_nsec / 1000000000L;
    end.tv_nsec %= 1000000000L;
    pthread_mutex_lock(&g_mock_reap_mu);
    while (g_wl_gpu.cnt_sink_reaper_done < target_done) {
        if (pthread_cond_timedwait(&g_mock_reaped_cv, &g_mock_reap_mu, &end) != 0) break;
    }
    int done = g_wl_gpu.cnt_sink_reaper_done >= target_done;
    pthread_mutex_unlock(&g_mock_reap_mu);
    return done;
}

int wlgpu_stream_sink_open_ex(ANativeWindow *enc_nw, int32_t width, int32_t height,
                              int32_t fps, int mode,
                              void *host_ref, void (*retire_host_ref)(void *),
                              wlgpu_desktop_expand_fn expand_fn, void *expand_user) {
    maybe_assert_glock_unlocked("wlgpu_stream_sink_open_ex");
    if (!enc_nw || width <= 0 || height <= 0 || fps <= 0 || g_wl_gpu.sink_open_fail) return 0;
    if (mode != WLGPU_SINK_MODE_DESKTOP) return 0;

    (void)wlgpu_stream_sink_close_bounded(-1, NULL);

    struct mock_sink_ctx *c = calloc(1, sizeof(*c));
    assert(c != NULL);
    c->mode = mode;
    c->enc_nw = enc_nw;
    c->w = width;
    c->h = height;
    c->fps = fps;
    c->host_ref = host_ref;
    c->retire_host_ref = retire_host_ref;
    c->expand_fn = expand_fn;
    c->expand_user = expand_user;
    pthread_mutex_init(&c->sched_lock, NULL);
    pthread_mutex_init(&c->ov_lock, NULL);
    pthread_condattr_t ca;
    pthread_condattr_init(&ca);
    pthread_condattr_setclock(&ca, CLOCK_MONOTONIC);
    pthread_cond_init(&c->comp_cv, &ca);
    pthread_cond_init(&c->comp_done_cv, &ca);
    pthread_condattr_destroy(&ca);

    pthread_mutex_lock(&g_mock_sink_lock);
    g_mock_ctx = c;
    g_wl_gpu.sink_nw = enc_nw;
    g_wl_gpu.sink_w = width;
    g_wl_gpu.sink_h = height;
    g_wl_gpu.sink_fps = fps;
    g_wl_gpu.sink_mode = mode;
    g_wl_gpu.desk_paused = 0;
    g_wl_gpu.desk_overlay_total_bytes = 0;
    g_wl_gpu.desk_overlay_active_slots = 0;
    __atomic_store_n(&g_wl_gpu.sink_submitted, 0ULL, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.sink_open, 1, __ATOMIC_RELEASE);
    __atomic_fetch_add(&g_wl_gpu.cnt_sink_open, 1, __ATOMIC_RELAXED);
    assert(pthread_create(&c->comp_thread, NULL, mock_desk_comp_main, c) == 0);
    c->comp_started = 1;
    pthread_mutex_unlock(&g_mock_sink_lock);
    return 1;
}

int wlgpu_stream_sink_close_bounded(int max_wait_ms, void **out_host_ref) {
    maybe_assert_glock_unlocked("wlgpu_stream_sink_close_bounded");
    if (out_host_ref) *out_host_ref = NULL;

    pthread_mutex_lock(&g_mock_sink_lock);
    struct mock_sink_ctx *c = g_mock_ctx;
    g_mock_ctx = NULL;
    int was = __atomic_exchange_n(&g_wl_gpu.sink_open, 0, __ATOMIC_ACQ_REL);
    __atomic_store_n(&g_wl_gpu.sink_submitted, 0ULL, __ATOMIC_RELEASE);
    g_wl_gpu.sink_nw = NULL;
    g_wl_gpu.sink_w = g_wl_gpu.sink_h = g_wl_gpu.sink_fps = 0;
    g_wl_gpu.sink_mode = -1;
    g_wl_gpu.desk_overlay_total_bytes = 0;
    g_wl_gpu.desk_overlay_active_slots = 0;
    if (was) __atomic_fetch_add(&g_wl_gpu.cnt_sink_close, 1, __ATOMIC_RELAXED);
    pthread_mutex_unlock(&g_mock_sink_lock);

    if (!c) return 1;
    if (c->comp_started) {
        pthread_mutex_lock(&c->sched_lock);
        c->comp_stop = 1;
        pthread_cond_broadcast(&c->comp_cv);
        int done = c->comp_done;
        if (!done) {
            if (max_wait_ms < 0) {
                while (!c->comp_done) pthread_cond_wait(&c->comp_done_cv, &c->sched_lock);
                done = 1;
            } else if (max_wait_ms > 0) {
                struct timespec ts;
                clock_gettime(CLOCK_MONOTONIC, &ts);
                int64_t add_ns = (int64_t)max_wait_ms * 1000000LL;
                ts.tv_sec += (time_t)(add_ns / 1000000000LL);
                ts.tv_nsec += (long)(add_ns % 1000000000LL);
                if (ts.tv_nsec >= 1000000000L) { ts.tv_sec += 1; ts.tv_nsec -= 1000000000L; }
                while (!c->comp_done) {
                    if (pthread_cond_timedwait(&c->comp_done_cv, &c->sched_lock, &ts) == ETIMEDOUT) break;
                }
                done = c->comp_done;
            }
        }
        pthread_mutex_unlock(&c->sched_lock);

        if (!done) {
            __atomic_fetch_add(&g_wl_gpu.cnt_sink_reaper_handoff, 1, __ATOMIC_ACQ_REL);
            mock_reaper_enqueue(c);
            return 0;
        }
        pthread_join(c->comp_thread, NULL);
        c->comp_started = 0;
    }

    void *href = c->host_ref;
    void (*retire_fn)(void *) = c->retire_host_ref;
    c->host_ref = NULL;
    if (out_host_ref) *out_host_ref = href;
    else if (href && retire_fn) retire_fn(href);
    mock_ctx_destroy(c);
    return 1;
}

void wlgpu_stream_sink_close(void) {
    (void)wlgpu_stream_sink_close_bounded(-1, NULL);
}

int wlgpu_stream_sink_mode(void) {
    return __atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE) ? g_wl_gpu.sink_mode : -1;
}

int wlgpu_desktop_resize_sink(int32_t width, int32_t height) {
    maybe_assert_glock_unlocked("wlgpu_desktop_resize_sink");
    if (width <= 0 || height <= 0) return 0;
    pthread_mutex_lock(&g_mock_sink_lock);
    struct mock_sink_ctx *c = g_mock_ctx;
    if (!c || c->mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_mock_sink_lock);
        return 0;
    }
    __atomic_store_n(&c->w, width, __ATOMIC_RELEASE);
    __atomic_store_n(&c->h, height, __ATOMIC_RELEASE);
    g_wl_gpu.sink_w = width;
    g_wl_gpu.sink_h = height;
    g_wl_gpu.desk_last_resize_w = width;
    g_wl_gpu.desk_last_resize_h = height;
    g_wl_gpu.desk_resize_count++;
    pthread_mutex_unlock(&g_mock_sink_lock);
    return 1;
}

void wlgpu_desktop_set_paused(int paused) {
    pthread_mutex_lock(&g_mock_sink_lock);
    struct mock_sink_ctx *c = g_mock_ctx;
    if (c && c->mode == WLGPU_SINK_MODE_DESKTOP) {
        int p = paused ? 1 : 0;
        g_wl_gpu.desk_paused = p;
        pthread_mutex_lock(&c->sched_lock);
        int prev = c->comp_paused;
        c->comp_paused = p;
        if (prev && !p) {
            if (c->has_scene && __atomic_exchange_n(&c->content_dirty, 0, __ATOMIC_ACQ_REL)) {
                c->scene_dirty = 1;
            }
            if (c->scene_dirty) pthread_cond_signal(&c->comp_cv);
        }
        pthread_mutex_unlock(&c->sched_lock);
    }
    pthread_mutex_unlock(&g_mock_sink_lock);
}

int wlgpu_desktop_submit_scene(const int32_t *ints, const float *floats, int ncmds,
                               uint32_t clear_argb, uint32_t layout_epoch) {
    maybe_assert_glock_unlocked("wlgpu_desktop_submit_scene");
    if (ncmds < 0 || ncmds > WLGPU_SCENE_MAX_INPUT_LAYERS) return 0;
    if (ncmds > 0 && (!ints || !floats)) return 0;
    pthread_mutex_lock(&g_mock_sink_lock);
    struct mock_sink_ctx *c = g_mock_ctx;
    if (!c || c->mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_mock_sink_lock);
        return 0;
    }
    pthread_mutex_lock(&c->sched_lock);
    if (ncmds > 0) {
        memcpy(c->scene_ints, ints, (size_t)ncmds * WLGPU_SCENE_INT_STRIDE * sizeof(int32_t));
        memcpy(c->scene_floats, floats, (size_t)ncmds * WLGPU_SCENE_FLOAT_STRIDE * sizeof(float));
        memcpy(g_wl_gpu.desk_last_submit_ints, ints,
               (size_t)ncmds * WLGPU_SCENE_INT_STRIDE * sizeof(int32_t));
        memcpy(g_wl_gpu.desk_last_submit_floats, floats,
               (size_t)ncmds * WLGPU_SCENE_FLOAT_STRIDE * sizeof(float));
    }
    g_wl_gpu.desk_last_submit_ncmds = ncmds;
    g_wl_gpu.desk_last_submit_clear_argb = clear_argb;
    g_wl_gpu.desk_last_submit_epoch = layout_epoch;
    __atomic_fetch_add(&g_wl_gpu.desk_submit_count, 1, __ATOMIC_ACQ_REL);
    c->scene_ncmds = ncmds;
    c->scene_clear = clear_argb;
    c->scene_epoch = layout_epoch;
    c->has_scene = 1;
    c->scene_dirty = 1;
    if (!c->comp_paused) pthread_cond_signal(&c->comp_cv);
    pthread_mutex_unlock(&c->sched_lock);
    pthread_mutex_unlock(&g_mock_sink_lock);
    return 1;
}

int wlgpu_desktop_recomposite_if_dirty(void) {
    maybe_assert_glock_unlocked("wlgpu_desktop_recomposite_if_dirty");
    pthread_mutex_lock(&g_mock_sink_lock);
    struct mock_sink_ctx *c = g_mock_ctx;
    if (!c || c->mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_mock_sink_lock);
        return 0;
    }
    if (!__atomic_exchange_n(&c->content_dirty, 0, __ATOMIC_ACQ_REL)) {
        pthread_mutex_unlock(&g_mock_sink_lock);
        return 0;
    }
    int woke = 0;
    pthread_mutex_lock(&c->sched_lock);
    if (c->has_scene && !c->comp_stop) {
        c->scene_dirty = 1;
        if (!c->comp_paused) {
            pthread_cond_signal(&c->comp_cv);
            woke = 1;
        }
    }
    pthread_mutex_unlock(&c->sched_lock);
    pthread_mutex_unlock(&g_mock_sink_lock);
    return woke;
}

static int mock_validate_overlay(int32_t tex_id, int32_t w, int32_t h,
                                 int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                 size_t cap, size_t off, int32_t stride,
                                 size_t cur_bytes, size_t total_bytes,
                                 int32_t *odx, int32_t *ody, int32_t *odw, int32_t *odh,
                                 size_t *onew_bytes) {
    if (tex_id < 1 || tex_id > WLGPU_OVERLAY_MAX_SLOTS) return 0;
    if (w < 1 || w > WLGPU_OVERLAY_MAX_DIM_PX || h < 1 || h > WLGPU_OVERLAY_MAX_DIM_PX) return 0;
    uint64_t nb = (uint64_t)w * (uint64_t)h * 4ULL;
    if (nb == 0 || nb > (uint64_t)WLGPU_OVERLAY_SINGLE_BYTES_CAP) return 0;
    uint64_t base = (total_bytes >= cur_bytes) ? ((uint64_t)total_bytes - (uint64_t)cur_bytes) : 0ULL;
    if (base > (uint64_t)WLGPU_OVERLAY_TOTAL_BYTES_CAP || nb > (uint64_t)WLGPU_OVERLAY_TOTAL_BYTES_CAP - base) return 0;
    if (dx == 0 && dy == 0 && dw == 0 && dh == 0) { dw = w; dh = h; }
    else if (dx < 0 || dy < 0 || dw <= 0 || dh <= 0 ||
             (int64_t)dx + dw > w || (int64_t)dy + dh > h) return 0;
    uint64_t rb = (uint64_t)dw * 4ULL;
    if (stride < 0 || (uint64_t)stride < rb) return 0;
    uint64_t tail = (uint64_t)(dh - 1) * (uint64_t)stride;
    if (tail > UINT64_MAX - rb) return 0;
    uint64_t need = tail + rb;
    if ((uint64_t)off > (uint64_t)cap || need > (uint64_t)cap - (uint64_t)off) return 0;
    *odx = dx; *ody = dy; *odw = dw; *odh = dh; *onew_bytes = (size_t)nb;
    return 1;
}

int wlgpu_desktop_upload_overlay(int32_t tex_id, int32_t width, int32_t height,
                                 int32_t dirty_x, int32_t dirty_y, int32_t dirty_w, int32_t dirty_h,
                                 const uint8_t *rgba_base, size_t buf_cap,
                                 size_t byte_offset, int32_t stride_bytes) {
    maybe_assert_glock_unlocked("wlgpu_desktop_upload_overlay");
    if (!rgba_base) return 0;
    pthread_mutex_lock(&g_mock_sink_lock);
    struct mock_sink_ctx *c = g_mock_ctx;
    if (!c || c->mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_mock_sink_lock);
        return 0;
    }
    int ok = 0;
    pthread_mutex_lock(&c->ov_lock);
    if (tex_id >= 1 && tex_id <= WLGPU_OVERLAY_MAX_SLOTS) {
        struct mock_desk_ov *slot = &c->ovs[tex_id - 1];
        int32_t dx = 0, dy = 0, dw = 0, dh = 0;
        size_t nb = 0;
        if (mock_validate_overlay(tex_id, width, height, dirty_x, dirty_y, dirty_w, dirty_h,
                                  buf_cap, byte_offset, stride_bytes,
                                  slot->bytes, c->ov_total_bytes, &dx, &dy, &dw, &dh, &nb)) {
            int is_partial = (dx != 0 || dy != 0 || dw != width || dh != height);
            if (!is_partial || (slot->allocated && slot->w == width && slot->h == height)) {
                if (!slot->allocated) g_wl_gpu.desk_overlay_active_slots++;
                c->ov_total_bytes = c->ov_total_bytes - slot->bytes + nb;
                slot->allocated = 1;
                slot->w = width;
                slot->h = height;
                slot->bytes = nb;
                g_wl_gpu.desk_overlay_total_bytes = c->ov_total_bytes;
                g_wl_gpu.desk_last_ov_dx = dx;
                g_wl_gpu.desk_last_ov_dy = dy;
                g_wl_gpu.desk_last_ov_dw = dw;
                g_wl_gpu.desk_last_ov_dh = dh;
                uint32_t fpx = 0;
                if (byte_offset + 4U <= buf_cap) memcpy(&fpx, rgba_base + byte_offset, 4);
                g_wl_gpu.desk_last_ov_first_px = fpx;
                __atomic_fetch_add(&g_wl_gpu.desk_overlay_upload_count, 1, __ATOMIC_ACQ_REL);
                ok = 1;
            }
        }
    }
    pthread_mutex_unlock(&c->ov_lock);
    pthread_mutex_unlock(&g_mock_sink_lock);
    return ok;
}

void wlgpu_desktop_free_overlay(int32_t tex_id) {
    pthread_mutex_lock(&g_mock_sink_lock);
    struct mock_sink_ctx *c = g_mock_ctx;
    if (c && c->mode == WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_lock(&c->ov_lock);
        if (tex_id == 0) {
            memset(c->ovs, 0, sizeof(c->ovs));
            c->ov_total_bytes = 0;
            g_wl_gpu.desk_overlay_active_slots = 0;
            g_wl_gpu.desk_overlay_total_bytes = 0;
        } else if (tex_id >= 1 && tex_id <= WLGPU_OVERLAY_MAX_SLOTS) {
            struct mock_desk_ov *slot = &c->ovs[tex_id - 1];
            if (slot->allocated) {
                if (c->ov_total_bytes >= slot->bytes) c->ov_total_bytes -= slot->bytes;
                else c->ov_total_bytes = 0;
                memset(slot, 0, sizeof(*slot));
                if (g_wl_gpu.desk_overlay_active_slots > 0) g_wl_gpu.desk_overlay_active_slots--;
                g_wl_gpu.desk_overlay_total_bytes = c->ov_total_bytes;
            }
        }
        pthread_mutex_unlock(&c->ov_lock);
    }
    pthread_mutex_unlock(&g_mock_sink_lock);
}

void wlgpu_desktop_set_soft_cursor(float canvas_x, float canvas_y, int32_t hx, int32_t hy,
                                   const uint32_t *rgba, uint32_t w_px, uint32_t h_px, int visible) {
    (void)hx; (void)hy; (void)rgba; (void)w_px; (void)h_px;
    /* Explicitly does NOT signal comp_cv! */
    g_wl_gpu.desk_soft_cursor_x = canvas_x;
    g_wl_gpu.desk_soft_cursor_y = canvas_y;
    g_wl_gpu.desk_soft_cursor_vis = visible ? 1 : 0;
    __atomic_fetch_add(&g_wl_gpu.desk_soft_cursor_updates, 1, __ATOMIC_ACQ_REL);
}

int wlgpu_stream_sink_info(ANativeWindow **out_nw, int32_t *out_w, int32_t *out_h, int32_t *out_fps) {
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) {
        if (out_nw) *out_nw = NULL;
        if (out_w) *out_w = 0;
        if (out_h) *out_h = 0;
        if (out_fps) *out_fps = 0;
        return 0;
    }
    if (out_nw) *out_nw = g_wl_gpu.sink_nw;
    if (out_w) *out_w = g_wl_gpu.sink_w;
    if (out_h) *out_h = g_wl_gpu.sink_h;
    if (out_fps) *out_fps = g_wl_gpu.sink_fps;
    return 1;
}

void wlgpu_stream_sink_mark_dirty(void) {
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) return;
    if (g_wl_gpu.sink_mode == WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_lock(&g_mock_sink_lock);
        if (g_mock_ctx && g_mock_ctx->mode == WLGPU_SINK_MODE_DESKTOP) {
            __atomic_store_n(&g_mock_ctx->content_dirty, 1, __ATOMIC_RELEASE);
        }
        pthread_mutex_unlock(&g_mock_sink_lock);
    }
}

uint64_t wlgpu_stream_sink_submitted_count(void) {
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) return 0ULL;
    return __atomic_load_n(&g_wl_gpu.sink_submitted, __ATOMIC_ACQUIRE);
}

/* ============================================================================
 * 2. Shared Mock JNIEnv / server lifecycle
 * ============================================================================ */

static struct wl_test_jni_hooks g_jni_hooks;

static jint reaper_attach(JavaVM *vm, JNIEnv **env, void *args) {
    (void)vm; (void)args;
    assert(on_reaper);
    g_wl_gpu.cnt_reaper_attach++;
    *env = &g_wl_jni_env;
    return JNI_OK;
}

static jint reaper_detach(JavaVM *vm) {
    (void)vm;
    assert(on_reaper);
    g_wl_gpu.cnt_reaper_detach++;
    return JNI_OK;
}

static jint harness_sink_vm(JNIEnv *env, JavaVM **vm) {
    (void)env;
    static const struct JNIInvokeInterface_ ops = {
        .AttachCurrentThread = reaper_attach, .DetachCurrentThread = reaper_detach
    };
    static JavaVM instance = &ops;
    *vm = &instance;
    return JNI_OK;
}

/* Keep the fortified bounds check before dispatching to each suite's --wrap=poll. */
int __wrap___poll_chk(struct pollfd *fds, nfds_t n, int ms, size_t bytes) {
    if (n > bytes / sizeof(*fds)) abort();
    return poll(fds, n, ms);
}

static struct {
    pthread_t thread;
    sem_t ready;
    JNIEnv *env;
    jclass cls;
    jstring path;
    jint w, h, mm_w, mm_h, scale, refresh_mhz;
    jlong generation;
    jboolean prepared;
    int result;
} server;

static void *test_server_main(void *unused) {
    (void)unused;
    server.prepared = Java_today_honkai_oronix_WaylandServer_nativePrepare(
        server.env, server.cls, server.path, server.w, server.h, server.mm_w, server.mm_h,
        server.scale, server.refresh_mhz, ++server.generation);
    sem_post(&server.ready);
    if (server.prepared)
        server.result = Java_today_honkai_oronix_WaylandServer_nativeLoop(server.env, server.cls);
    int error = Java_today_honkai_oronix_WaylandServer_nativeFinish(server.env, server.cls);
    if (error) server.result = error;
    return NULL;
}

jboolean wl_test_server_start(JNIEnv *env, jclass cls, jstring path, jint w, jint h,
                              jint mm_w, jint mm_h, jint scale, jint refresh_mhz) {
    assert(!server.env);
    if (sem_init(&server.ready, 0, 0) != 0) return JNI_FALSE;
    server.env = env;
    server.result = 0;
    server.cls = cls;
    server.path = path;
    server.w = w;
    server.h = h;
    server.mm_w = mm_w;
    server.mm_h = mm_h;
    server.scale = scale;
    server.refresh_mhz = refresh_mhz;
    if (pthread_create(&server.thread, NULL, test_server_main, NULL) != 0) {
        sem_destroy(&server.ready);
        server.env = NULL;
        return JNI_FALSE;
    }
    while (sem_wait(&server.ready) != 0) if (errno != EINTR) abort();
    if (!server.prepared) wl_test_server_join();
    return server.prepared;
}

int wl_test_server_join(void) {
    if (pthread_join(server.thread, NULL) != 0) abort();
    sem_destroy(&server.ready);
    server.env = NULL;
    return server.result;
}

int wl_test_server_stop(void) {
    Java_today_honkai_oronix_WaylandServer_nativeRequestStop(server.env, server.cls);
    return wl_test_server_join();
}

static jobject harness_new_gref(JNIEnv *e, jobject o) {
    (void)e;
    if (o) __atomic_fetch_add(&g_wl_gpu.live_grefs, 1, __ATOMIC_ACQ_REL);
    return o;
}
static void harness_del_gref(JNIEnv *e, jobject o) {
    (void)e;
    if (o) __atomic_fetch_sub(&g_wl_gpu.live_grefs, 1, __ATOMIC_ACQ_REL);
}
static void harness_del_lref(JNIEnv *e, jobject o) { (void)e; (void)o; }
static jstring harness_new_str(JNIEnv *e, const char *s) {
    (void)e;
    snprintf(g_wl_gpu.last_jni_str, sizeof(g_wl_gpu.last_jni_str), "%s", s ? s : "");
    return (jstring)g_wl_gpu.last_jni_str;
}
static const char *harness_get_str(JNIEnv *e, jstring s, jboolean *isCopy) {
    (void)e;
    if (isCopy) *isCopy = JNI_FALSE;
    return (const char *)s;
}
static void harness_rel_str(JNIEnv *e, jstring s, const char *utf) {
    (void)e; (void)s; (void)utf;
}
static jboolean harness_exc_check(JNIEnv *e) { (void)e; return JNI_FALSE; }
static void harness_exc_desc(JNIEnv *e) { (void)e; }
static void harness_exc_clear(JNIEnv *e) { (void)e; }

static jmethodID harness_get_static_mid(JNIEnv *e, jclass c, const char *name, const char *sig) {
    if (g_jni_hooks.get_static_mid) return g_jni_hooks.get_static_mid(e, c, name, sig);
    return (jmethodID)name;
}

static void harness_call_static_void(JNIEnv *e, jclass c, jmethodID mid, ...) {
    if (g_jni_hooks.call_static_void) {
        va_list ap;
        va_start(ap, mid);
        g_jni_hooks.call_static_void(e, c, mid, ap);
        va_end(ap);
    }
}

static jsize harness_arr_len(JNIEnv *e, jarray a) {
    (void)e;
    return a ? ((struct wl_test_float_array *)a)->len : 0;
}

static void harness_get_iarr(JNIEnv *e, jintArray a, jsize start, jsize len, jint *buf) {
    (void)e;
    struct wl_test_int_array *ia = (struct wl_test_int_array *)a;
    assert(ia && start >= 0 && start + len <= ia->len);
    memcpy(buf, ia->data + start, (size_t)len * sizeof(jint));
}

static void harness_set_larr(JNIEnv *e, jlongArray a, jsize start, jsize len, const jlong *buf) {
    (void)e;
    struct wl_test_long_array *la = (struct wl_test_long_array *)a;
    assert(la && start >= 0 && start + len <= la->len);
    memcpy(la->data + start, buf, (size_t)len * sizeof(jlong));
}

static void harness_get_farr(JNIEnv *e, jfloatArray a, jsize start, jsize len, jfloat *buf) {
    (void)e;
    struct wl_test_float_array *fa = (struct wl_test_float_array *)a;
    assert(fa && start >= 0 && start + len <= fa->len);
    memcpy(buf, fa->data + start, (size_t)len * sizeof(jfloat));
}

static void harness_set_farr(JNIEnv *e, jfloatArray a, jsize start, jsize len, const jfloat *buf) {
    (void)e;
    struct wl_test_float_array *fa = (struct wl_test_float_array *)a;
    assert(fa && start >= 0 && start + len <= fa->len);
    memcpy(fa->data + start, buf, (size_t)len * sizeof(jfloat));
}

static void *harness_get_dbuf_addr(JNIEnv *e, jobject buf) {
    (void)e;
    struct wl_test_direct_buf *db = (struct wl_test_direct_buf *)buf;
    return db ? db->addr : NULL;
}

static jlong harness_get_dbuf_cap(JNIEnv *e, jobject buf) {
    (void)e;
    struct wl_test_direct_buf *db = (struct wl_test_direct_buf *)buf;
    return db ? db->cap : 0;
}

static jbyteArray harness_new_barr(JNIEnv *e, jsize len) {
    (void)e;
    static _Thread_local struct wl_test_byte_array arr;
    arr = (struct wl_test_byte_array){ .len = len };
    return (jbyteArray)&arr;
}

static void harness_set_breg(JNIEnv *e, jbyteArray a, jsize start, jsize len, const jbyte *buf) {
    (void)e;
    struct wl_test_byte_array *arr = (struct wl_test_byte_array *)a;
    assert(start == 0 && len == arr->len);
    arr->data = (const uint8_t *)buf; /* Borrowed until the synchronous callback returns. */
}

static jbyte *harness_get_barr(JNIEnv *e, jbyteArray a, jboolean *isCopy) {
    (void)e;
    if (isCopy) *isCopy = JNI_FALSE;
    struct wl_test_byte_array *ba = (struct wl_test_byte_array *)a;
    return ba ? (jbyte *)ba->data : NULL;
}

static void harness_rel_barr(JNIEnv *e, jbyteArray a, jbyte *elems, jint mode) {
    (void)e; (void)a; (void)elems; (void)mode;
}

static const struct JNINativeInterface_ g_harness_jni_vtable = {
    .GetJavaVM = harness_sink_vm,
    .NewGlobalRef = harness_new_gref,
    .DeleteGlobalRef = harness_del_gref,
    .DeleteLocalRef = harness_del_lref,
    .GetStaticMethodID = harness_get_static_mid,
    .CallStaticVoidMethod = harness_call_static_void,
    .NewStringUTF = harness_new_str,
    .GetStringUTFChars = harness_get_str,
    .ReleaseStringUTFChars = harness_rel_str,
    .NewByteArray = harness_new_barr,
    .SetByteArrayRegion = harness_set_breg,
    .GetIntArrayRegion = harness_get_iarr,
    .SetLongArrayRegion = harness_set_larr,
    .GetFloatArrayRegion = harness_get_farr,
    .SetFloatArrayRegion = harness_set_farr,
    .GetByteArrayElements = harness_get_barr,
    .ReleaseByteArrayElements = harness_rel_barr,
    .GetArrayLength = harness_arr_len,
    .GetDirectBufferAddress = harness_get_dbuf_addr,
    .GetDirectBufferCapacity = harness_get_dbuf_cap,
    .ExceptionCheck = harness_exc_check,
    .ExceptionDescribe = harness_exc_desc,
    .ExceptionClear = harness_exc_clear,
};
JNIEnv g_wl_jni_env = &g_harness_jni_vtable;

void wl_test_jni_reset(void) {
    memset(&g_jni_hooks, 0, sizeof(g_jni_hooks));
}

void wl_test_jni_set_hooks(const struct wl_test_jni_hooks *hooks) {
    if (hooks) g_jni_hooks = *hooks;
    else memset(&g_jni_hooks, 0, sizeof(g_jni_hooks));
}

/* ============================================================================
 * 3. Shared Wire Event Capture & Protocol Helpers
 * ============================================================================ */

struct wl_test_ev g_wl_evs[WL_TEST_MAX_EVS];
int g_wl_nevs = 0;

void wl_test_clear_evs(void) { g_wl_nevs = 0; }

void wl_test_drain_client_out(int cidx, int peer_fd) {
    pthread_mutex_lock(&g_lock);
    client_flush(&g_clients[cidx]);
    pthread_mutex_unlock(&g_lock);
    uint8_t buf[65536];
    for (;;) {
        ssize_t n = recv(peer_fd, buf, sizeof(buf), MSG_DONTWAIT);
        if (n <= 0) break;
        size_t off = 0;
        while (off + 8 <= (size_t)n) {
            uint32_t hdr[2];
            memcpy(hdr, buf + off, 8);
            uint32_t sz = hdr[1] >> 16;
            uint16_t op = (uint16_t)(hdr[1] & 0xffffU);
            assert(sz >= 8 && (sz & 3) == 0 && off + sz <= (size_t)n);
            if (g_wl_nevs < WL_TEST_MAX_EVS) {
                struct wl_test_ev *e = &g_wl_evs[g_wl_nevs++];
                memset(e, 0, sizeof(*e));
                e->obj = hdr[0];
                e->op = op;
                e->plen = sz - 8;
                size_t copy_len = e->plen < sizeof(e->raw) ? e->plen : sizeof(e->raw);
                if (copy_len > 0) memcpy(e->raw, buf + off + 8, copy_len);
                size_t nw = copy_len / 4;
                if (nw > 16) nw = 16;
                if (nw > 0) memcpy(e->args, e->raw, nw * 4);
            }
            off += sz;
        }
        assert(off == (size_t)n);
    }
}

int wl_test_find_ev(uint32_t obj, uint16_t op, int start) {
    for (int i = start; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == obj && g_wl_evs[i].op == op) return i;
    }
    return -1;
}

int wl_test_find_last_ev(uint32_t obj, uint16_t op) {
    for (int i = g_wl_nevs - 1; i >= 0; i--) {
        if (g_wl_evs[i].obj == obj && g_wl_evs[i].op == op) return i;
    }
    return -1;
}

int wl_test_count_ev(uint32_t obj, uint16_t op) {
    int n = 0;
    for (int i = 0; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == obj && g_wl_evs[i].op == op) n++;
    }
    return n;
}

void wl_test_dispatch(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m) {
    pthread_mutex_lock(&g_lock);
    dispatch_msg(cidx, oid, op, m ? m->b : NULL, m ? m->n : 0);
    pthread_mutex_unlock(&g_lock);
}

void wl_test_dispatch_fd(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m, int fd) {
    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    assert(c->in_nfds < MAX_FDS);
    c->in_fds[c->in_nfds++] = fd;
    dispatch_msg(cidx, oid, op, m ? m->b : NULL, m ? m->n : 0);
    pthread_mutex_unlock(&g_lock);
}

void wl_test_dispatch_u32_1(int cidx, uint32_t oid, uint16_t op, uint32_t a) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a);
    wl_test_dispatch(cidx, oid, op, &m);
}

void wl_test_dispatch_u32_2(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b);
    wl_test_dispatch(cidx, oid, op, &m);
}

void wl_test_dispatch_u32_3(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b, uint32_t c) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b); mb_u32(&m, c);
    wl_test_dispatch(cidx, oid, op, &m);
}

void wl_test_dispatch_bind(int cidx, uint32_t reg, uint32_t name, const char *iface, uint32_t ver, uint32_t nid) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, name); mb_str(&m, iface); mb_u32(&m, ver); mb_u32(&m, nid);
    wl_test_dispatch(cidx, reg, 0, &m);
}

void wl_test_send_req(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m) {
    wl_test_dispatch(cidx, oid, op, m);
    drain_cbs(&g_wl_jni_env);
}

void wl_test_send_req_fd(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m, int fd) {
    wl_test_dispatch_fd(cidx, oid, op, m, fd);
    drain_cbs(&g_wl_jni_env);
}

void wl_test_send_u32_1(int cidx, uint32_t oid, uint16_t op, uint32_t a) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a);
    wl_test_send_req(cidx, oid, op, &m);
}

void wl_test_send_u32_2(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b);
    wl_test_send_req(cidx, oid, op, &m);
}

void wl_test_send_u32_3(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b, uint32_t c) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b); mb_u32(&m, c);
    wl_test_send_req(cidx, oid, op, &m);
}

void wl_test_send_bind(int cidx, uint32_t reg, uint32_t name, const char *iface, uint32_t ver, uint32_t nid) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, name); mb_str(&m, iface); mb_u32(&m, ver); mb_u32(&m, nid);
    wl_test_send_req(cidx, reg, 0, &m);
}

void wl_test_run_pending(void) {
    pthread_mutex_lock(&g_lock);
    drain_pending_surface_ops();
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    drain_cbs(&g_wl_jni_env);
}

int wl_test_setup_client(int cidx, int *peer_fd_out) {
    int sp[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, sp) == 0);
    pthread_mutex_lock(&g_lock);
    g_running = 1; /* Manual tests drive the loop one turn at a time. */
    if (!g_cls) g_cls = (jclass)1;
    memset(&g_clients[cidx], 0, sizeof(g_clients[cidx]));
    g_clients[cidx].in_use = 1;
    g_clients[cidx].fd = sp[0];
    g_clients[cidx].next_srv_id = WL_SERVER_ID_START;
    obj_set(&g_clients[cidx], 1, OBJ_DISPLAY, 1, NULL, 0);
    pthread_mutex_unlock(&g_lock);
    *peer_fd_out = sp[1];
    return cidx;
}

void wl_test_teardown_client(int cidx, int peer_fd) {
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    drain_cbs(&g_wl_jni_env);
    close(peer_fd);
}

void wl_test_reset_server_state(void) {
    pthread_mutex_lock(&g_lock);
    g_running = 0;
    g_cls = NULL;
    for (int i = 0; i < MAX_CLIENTS; i++) client_destroy(i);
    for (int i = 0; i < MAX_POPUPS; i++) destroy_popup(&g_popups[i], 0);
    for (int i = 0; i < MAX_WINS; i++) destroy_win(&g_wins[i], 0);
    cursor_reset_on_stop();
    for (int i = 0; i < g_nrels; i++) {
        buf_unref(g_rels[i].buf);
        close(g_rels[i].fd);
    }
    g_nrels = 0;
    cb_reset_on_stop();
    g_disp_w = 1920; g_disp_h = 1080; g_disp_mm_w = 240; g_disp_mm_h = 150;
    g_disp_scale120 = 120; g_disp_refresh_mhz = 60000;
    g_next_win_id = 1; g_next_popup_id = 1; g_popup_order = 1;
    pthread_mutex_unlock(&g_lock);
    set_wake_fd(-1);
    drain_deferred_gpu_work();
    wl_test_clear_evs();
}

int wl_test_make_memfd(const char *name, size_t sz, uint32_t fill_px) {
    int fd = (int)syscall(__NR_memfd_create, name ? name : "wl-test", MFD_CLOEXEC);
    assert(fd >= 0);
    if (sz > 0) {
        assert(ftruncate(fd, (off_t)sz) == 0);
        if (fill_px) {
            uint32_t *p = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            assert(p != MAP_FAILED);
            for (size_t i = 0; i < sz / 4; i++) p[i] = fill_px;
            munmap(p, sz);
        }
    }
    return fd;
}

void wl_test_create_shm_buf(int cidx, uint32_t shm_oid, uint32_t pool_id, uint32_t buf_id,
                            uint32_t w, uint32_t h, uint32_t fmt, uint32_t fill_px,
                            int destroy_pool, int drain) {
    size_t sz = (size_t)w * (size_t)h * 4U;
    int fd = wl_test_make_memfd("wl-test-shm", sz, fill_px);
    struct msg_buf cp = {.n = 0};
    mb_u32(&cp, pool_id); mb_i32(&cp, (int32_t)sz);
    if (drain) wl_test_send_req_fd(cidx, shm_oid, 0, &cp, fd);
    else wl_test_dispatch_fd(cidx, shm_oid, 0, &cp, fd);

    struct msg_buf cb = {.n = 0};
    mb_u32(&cb, buf_id); mb_i32(&cb, 0); mb_i32(&cb, (int32_t)w);
    mb_i32(&cb, (int32_t)h); mb_i32(&cb, (int32_t)(w * 4U)); mb_u32(&cb, fmt);
    if (drain) wl_test_send_req(cidx, pool_id, 0, &cb);
    else wl_test_dispatch(cidx, pool_id, 0, &cb);

    if (destroy_pool) {
        if (drain) wl_test_send_req(cidx, pool_id, 1, NULL);
        else wl_test_dispatch(cidx, pool_id, 1, NULL);
    }
}

void wl_test_create_dmabuf(int cidx, uint32_t dmabuf_oid, uint32_t params_id, uint32_t buf_id,
                           uint32_t w, uint32_t h, uint32_t drm_fmt,
                           int destroy_params, int drain) {
    if (drain) wl_test_send_u32_1(cidx, dmabuf_oid, 1, params_id);
    else wl_test_dispatch_u32_1(cidx, dmabuf_oid, 1, params_id);

    int fd = wl_test_make_memfd("wl-test-dma", (size_t)w * (size_t)h * 4U, 0);
    struct msg_buf add = {.n = 0};
    mb_u32(&add, 0); mb_u32(&add, 0); mb_u32(&add, w * 4U); mb_u32(&add, 0); mb_u32(&add, 0);
    if (drain) wl_test_send_req_fd(cidx, params_id, 1, &add, fd);
    else wl_test_dispatch_fd(cidx, params_id, 1, &add, fd);

    struct msg_buf ci = {.n = 0};
    mb_u32(&ci, buf_id); mb_i32(&ci, (int32_t)w); mb_i32(&ci, (int32_t)h);
    mb_u32(&ci, drm_fmt); mb_u32(&ci, 0);
    if (drain) wl_test_send_req(cidx, params_id, 3, &ci);
    else wl_test_dispatch(cidx, params_id, 3, &ci);

    if (destroy_params) {
        if (drain) wl_test_send_req(cidx, params_id, 0, NULL);
        else wl_test_dispatch(cidx, params_id, 0, NULL);
    }
}

void wl_test_attach_commit(int cidx, uint32_t surf_id, uint32_t buf_id,
                           int32_t ax, int32_t ay, int drain) {
    struct msg_buf a = {.n = 0};
    mb_u32(&a, buf_id); mb_i32(&a, ax); mb_i32(&a, ay);
    if (drain) {
        wl_test_send_req(cidx, surf_id, 1, &a);
        wl_test_send_req(cidx, surf_id, 6, NULL);
    } else {
        wl_test_dispatch(cidx, surf_id, 1, &a);
        wl_test_dispatch(cidx, surf_id, 6, NULL);
    }
}

uint32_t wl_test_ack_configure(int cidx, uint32_t surf_id) {
    pthread_mutex_lock(&g_lock);
    struct wl_surf *s = surf_get(&g_clients[cidx], surf_id);
    assert(s != NULL && s->xdg.id != 0 && s->xdg.pending_len > 0);
    uint32_t xdg_id = s->xdg.id;
    uint32_t last = (s->xdg.pending_head + s->xdg.pending_len - 1U) % s->xdg.pending_cap;
    uint32_t serial = s->xdg.pending_cfgs[last].serial;
    pthread_mutex_unlock(&g_lock);
    wl_test_dispatch_u32_1(cidx, xdg_id, 4, serial);
    return serial;
}

/* Input fixtures need real mapped content even without an Android target.
 * Exercise the same configure, ack and SHM commit as an attached client. */
void wl_test_map_toplevel(int win_id) {
    pthread_mutex_lock(&g_lock);
    struct wl_win *w = find_win(win_id);
    assert(w && !win_is_mapped(w));
    int ci = w->client_idx;
    struct wl_client *c = &g_clients[ci];
    uint32_t sid = w->surf_id, shm = c->objs_hi + 256; /* keep release events outside client sync IDs */
    if (!w->phys_w || !w->phys_h) {
        w->phys_w = 800;
        w->phys_h = 600;
        send_win_configure(w);
    }
    int need_ack = !w->xdg->pending_ack.serial;
    assert(obj_set(c, shm, OBJ_SHM, 1, NULL, 0));
    pthread_mutex_unlock(&g_lock);
    if (need_ack) wl_test_ack_configure(ci, sid);
    wl_test_create_shm_buf(ci, shm, shm + 1, shm + 2, 800, 600, 1, 0xff334455, 1, 0);
    wl_test_attach_commit(ci, sid, shm + 2, 0, 0, 0);
    wl_test_dispatch(ci, shm + 2, 0, NULL);
    pthread_mutex_lock(&g_lock);
    obj_del(c, shm, 0);
    assert(!c->dead && win_is_mapped(w));
    pthread_mutex_unlock(&g_lock);
}
