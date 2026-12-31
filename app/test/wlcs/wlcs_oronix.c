/*
 * Canonical WLCS (Wayland Conformance Test Suite) server integration plugin
 * for Oronix's wlroots-backed Wayland compositor (libwlbridge.so).
 *
 * Ownership boundary:
 *   - All libwayland-server and wlroots objects belong exclusively to the
 *     compositor service thread (wl_test_server_start -> nativePrepare/Loop/Finish).
 *   - WLCS test threads NEVER touch wlroots objects or g_lock directly; they
 *     interact only via real Unix socket connections, public JNI commands, and
 *     leaf-locked host snapshots (wl_test_window_open + JNI callbacks).
 */
#include "wl_test_harness.h"
#include <wlcs/display_server.h>
#include <wlcs/pointer.h>
#include <wlcs/touch.h>

#define WLCS_STAGE_W 1920
#define WLCS_STAGE_H 1080
#define WLCS_STAGE_MM_W 240
#define WLCS_STAGE_MM_H 150
#define WLCS_STAGE_SCALE120 120
#define WLCS_STAGE_REFRESH_MHZ 60000
#define WLCS_MAX_PENDING_POS 64
#define WLCS_MAX_POPUPS 32
#define WLCS_MAX_PTR_BTNS 8

#define WLCS_MID_OPEN        ((jmethodID)(uintptr_t)1)
#define WLCS_MID_CLOSE       ((jmethodID)(uintptr_t)2)
#define WLCS_MID_VSYNC       ((jmethodID)(uintptr_t)4)
#define WLCS_MID_POPUP_OPEN  ((jmethodID)(uintptr_t)5)
#define WLCS_MID_POPUP_CLOSE ((jmethodID)(uintptr_t)6)
#define WLCS_MID_CLIENT_SIZE ((jmethodID)(uintptr_t)16)
#define WLCS_MID_PTR_LOCK    ((jmethodID)(uintptr_t)17)
#define WLCS_MID_OTHER       ((jmethodID)(uintptr_t)99)

static const jclass k_fake_cls = (jclass)(uintptr_t)1;

/* Full production protocol set advertised by the wlroots compositor in default
 * headless/wl_shm mode (never under-report or filter to hide gaps). */
static const WlcsExtensionDescriptor k_supported_extensions[] = {
    { "wl_compositor", 6 },
    { "wl_shm", 1 },
    { "xdg_wm_base", 3 },
    { "wl_seat", 9 },
    { "wl_output", 4 },
    { "zxdg_output_manager_v1", 3 },
    { "zxdg_decoration_manager_v1", 1 },
    { "wl_subcompositor", 1 },
    { "wl_data_device_manager", 3 },
    { "zwp_primary_selection_device_manager_v1", 1 },
    { "wp_fractional_scale_manager_v1", 1 },
    { "wp_viewporter", 1 },
    { "zwp_text_input_manager_v3", 1 },
    { "xdg_activation_v1", 1 },
    { "zwp_tablet_manager_v2", 1 },
    { "zwp_relative_pointer_manager_v1", 1 },
    { "zwp_pointer_constraints_v1", 1 },
    { "xdg_wm_dialog_v1", 1 },
    { "zwp_pointer_gestures_v1", 3 },
    { "wp_presentation", 1 },
};

static const WlcsIntegrationDescriptor k_integration_descriptor = {
    .version = WLCS_INTEGRATION_DESCRIPTOR_VERSION,
    .num_extensions = sizeof(k_supported_extensions) / sizeof(k_supported_extensions[0]),
    .supported_extensions = k_supported_extensions,
};

struct wlcs_stage_win {
    int in_use;
    int win_id;
    int32_t x, y;
    int32_t w, h;
    int pos_set;
    int attached;
    int present_seen;
    int has_size;
    uint64_t z_order;
    ANativeWindow fake_nw;
};

struct wlcs_stage_popup {
    int in_use;
    int popup_id;
    int win_id;
    int32_t x, y, w, h;
    uint64_t order;
};

struct wlcs_pending_pos {
    int in_use;
    socklen_t addr_len;
    struct sockaddr_un peer_addr;
    uint32_t surf_id;
    int32_t x, y;
};

struct wlcs_oronix_server {
    WlcsDisplayServer base;
    char sock_path[108];
    int started;
    uint64_t z_seq;
    uint64_t popup_seq;
    int focused_win_id;
    int locked_win_id;
    int cur_ptr_win_id;
    uint32_t ptr_btns[WLCS_MAX_PTR_BTNS];
    int ptr_nbtns;
    double ptr_x, ptr_y;
    int ptr_pos_init;
    int32_t next_touch_id;
    struct wlcs_stage_win stage[MAX_WINS];
    struct wlcs_stage_popup popups[WLCS_MAX_POPUPS];
    struct wlcs_pending_pos pending_pos[WLCS_MAX_PENDING_POS];
};

struct wlcs_oronix_pointer {
    WlcsPointer base;
    struct wlcs_oronix_server *srv;
};

struct wlcs_oronix_touch {
    WlcsTouch base;
    struct wlcs_oronix_server *srv;
    int32_t touch_id;
    int down;
    int active_win_id;
    double origin_x, origin_y;
};

struct wlcs_hit {
    int win_id;
    double base_x;
    double base_y;
    double local_x;
    double local_y;
    int fallback;
};

/* Pure leaf lock protecting WLCS stage state.
 * NEVER acquire g_lock, touch wlroots, or call JNI while holding g_stage_lock. */
static pthread_mutex_t g_stage_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_stage_cv = PTHREAD_COND_INITIALIZER;
static struct wlcs_oronix_server *g_active_srv = NULL;
static uint32_t g_sock_seq = 0;

/* ============================================================================
 * 1. Stage helpers (caller holds g_stage_lock)
 * ============================================================================ */

static struct wlcs_stage_win *stage_find_win_locked(struct wlcs_oronix_server *srv, int win_id) {
    if (!srv || win_id <= 0) return NULL;
    for (int i = 0; i < MAX_WINS; i++) {
        if (srv->stage[i].in_use && srv->stage[i].win_id == win_id) {
            return &srv->stage[i];
        }
    }
    return NULL;
}

static struct wlcs_stage_win *stage_ensure_win_locked(struct wlcs_oronix_server *srv, int win_id) {
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, win_id);
    if (sw) return sw;
    for (int i = 0; i < MAX_WINS; i++) {
        if (!srv->stage[i].in_use) {
            sw = &srv->stage[i];
            memset(sw, 0, sizeof(*sw));
            sw->in_use = 1;
            sw->win_id = win_id;
            sw->z_order = ++srv->z_seq;
            sw->fake_nw.dummy = win_id;
            return sw;
        }
    }
    return NULL;
}

static int stage_take_pending_pos_locked(struct wlcs_oronix_server *srv,
                                         const struct sockaddr_un *addr, socklen_t alen,
                                         uint32_t surf_id, int32_t *out_x, int32_t *out_y) {
    for (int i = 0; i < WLCS_MAX_PENDING_POS; i++) {
        struct wlcs_pending_pos *pp = &srv->pending_pos[i];
        if (pp->in_use && pp->surf_id == surf_id &&
            wl_test_sock_addr_eq(&pp->peer_addr, pp->addr_len, addr, alen)) {
            *out_x = pp->x;
            *out_y = pp->y;
            pp->in_use = 0;
            return 1;
        }
    }
    return 0;
}

static void stage_store_pending_pos_locked(struct wlcs_oronix_server *srv,
                                           const struct sockaddr_un *addr, socklen_t alen,
                                           uint32_t surf_id, int32_t x, int32_t y) {
    int free_slot = -1;
    for (int i = 0; i < WLCS_MAX_PENDING_POS; i++) {
        struct wlcs_pending_pos *pp = &srv->pending_pos[i];
        if (pp->in_use && pp->surf_id == surf_id &&
            wl_test_sock_addr_eq(&pp->peer_addr, pp->addr_len, addr, alen)) {
            pp->x = x;
            pp->y = y;
            return;
        }
        if (free_slot < 0 && !pp->in_use) free_slot = i;
    }
    if (free_slot < 0) free_slot = 0;
    srv->pending_pos[free_slot] = (struct wlcs_pending_pos){
        .in_use = 1,
        .addr_len = alen,
        .peer_addr = *addr,
        .surf_id = surf_id,
        .x = x,
        .y = y,
    };
}

static void stage_ptr_btn_add_locked(struct wlcs_oronix_server *srv, uint32_t btn) {
    for (int i = 0; i < srv->ptr_nbtns; i++) {
        if (srv->ptr_btns[i] == btn) return;
    }
    if (srv->ptr_nbtns < WLCS_MAX_PTR_BTNS) {
        srv->ptr_btns[srv->ptr_nbtns++] = btn;
    }
}

static void stage_ptr_btn_remove_locked(struct wlcs_oronix_server *srv, uint32_t btn) {
    for (int i = 0; i < srv->ptr_nbtns; i++) {
        if (srv->ptr_btns[i] == btn) {
            srv->ptr_btns[i] = srv->ptr_btns[--srv->ptr_nbtns];
            return;
        }
    }
}

static int stage_has_pending_initial_size_locked(const struct wlcs_oronix_server *srv) {
    for (int i = 0; i < MAX_WINS; i++) {
        if (srv->stage[i].in_use && srv->stage[i].present_seen && !srv->stage[i].has_size) {
            return 1;
        }
    }
    return 0;
}

/* Synchronize with drain_cbs() when a newly presented window's CB_CLIENT_SIZE
 * (and its 1:1 UP_TARGET resize) is in flight after wl_display_flush_clients(). */
static void stage_wait_initial_sizes(struct wlcs_oronix_server *srv) {
    pthread_mutex_lock(&g_stage_lock);
    if (stage_has_pending_initial_size_locked(srv)) {
        struct timespec end;
        clock_gettime(CLOCK_REALTIME, &end);
        end.tv_nsec += 50000000L; /* 50 ms cap; typically wakes in microseconds */
        if (end.tv_nsec >= 1000000000L) {
            end.tv_sec += 1;
            end.tv_nsec -= 1000000000L;
        }
        while (g_active_srv == srv && stage_has_pending_initial_size_locked(srv)) {
            if (pthread_cond_timedwait(&g_stage_cv, &g_stage_lock, &end) != 0) break;
        }
    }
    pthread_mutex_unlock(&g_stage_lock);
}

/* ============================================================================
 * 2. Production SHM copy hook (real SIGBUS exercise) & JNI callback hooks
 * ============================================================================ */

static int wlcs_on_present_shm(struct wlgpu_win *gw, uint32_t expected_gen,
                               const uint8_t *src_base, uint32_t src_stride,
                               uint32_t bw, uint32_t bh, int opaque) {
    (void)expected_gen;
    if (!src_base || bw == 0 || bh == 0) return 1;

    uint32_t stack_row[2048];
    uint32_t *row = stack_row;
    if (bw > (uint32_t)(sizeof(stack_row) / sizeof(stack_row[0]))) {
        row = malloc((size_t)bw * sizeof(uint32_t));
        if (!row) return 0;
    }

    int ok = 1;
    for (uint32_t y = 0; y < bh; y++) {
        if (!wl_shm_copy_bgra(row, bw, src_base + (size_t)y * src_stride,
                              src_stride, bw, 1U, opaque)) {
            ok = 0;
            break;
        }
    }
    if (row != stack_row) free(row);
    if (!ok) return -1; /* signals SIGBUS / unreadable SHM back to compositor */

    if (gw) {
        gw->attached = 1;
        gw->has_slot = 1;
    }

    ANativeWindow *nw = g_wl_gpu.last_shm.nw;
    int wid = nw ? nw->dummy : 0;
    if (wid > 0) {
        pthread_mutex_lock(&g_stage_lock);
        if (g_active_srv) {
            struct wlcs_stage_win *sw = stage_find_win_locked(g_active_srv, wid);
            if (sw && !sw->has_size) sw->present_seen = 1;
        }
        pthread_mutex_unlock(&g_stage_lock);
    }
    return 1;
}

static void pointer_move_to(struct wlcs_oronix_server *srv, double gx, double gy);
static void pointer_sync_hover(struct wlcs_oronix_server *srv, double gx, double gy, int force_motion);

static jmethodID wlcs_jni_get_static_mid(JNIEnv *env, jclass cls,
                                         const char *name, const char *sig) {
    (void)env; (void)cls; (void)sig;
    if (!name) return WLCS_MID_OTHER;
    if (strcmp(name, "onWindowOpen") == 0) return WLCS_MID_OPEN;
    if (strcmp(name, "onWindowClose") == 0) return WLCS_MID_CLOSE;
    if (strcmp(name, "onRequestVsync") == 0) return WLCS_MID_VSYNC;
    if (strcmp(name, "onPopupOpen") == 0) return WLCS_MID_POPUP_OPEN;
    if (strcmp(name, "onPopupClose") == 0) return WLCS_MID_POPUP_CLOSE;
    if (strcmp(name, "onWindowClientSize") == 0) return WLCS_MID_CLIENT_SIZE;
    if (strcmp(name, "onPointerLock") == 0) return WLCS_MID_PTR_LOCK;
    return WLCS_MID_OTHER;
}

static void wlcs_attach_new_window(JNIEnv *env, int win_id) {
    struct wl_test_win_origin origin;
    int has_origin = wl_test_win_origin_get(win_id, &origin);

    ANativeWindow *nw = NULL;
    int32_t wx = 0, wy = 0;
    pthread_mutex_lock(&g_stage_lock);
    struct wlcs_oronix_server *srv = g_active_srv;
    if (srv) {
        struct wlcs_stage_win *sw = stage_ensure_win_locked(srv, win_id);
        if (sw && !sw->attached) {
            int32_t sx = 0, sy = 0;
            if (!sw->pos_set && has_origin &&
                stage_take_pending_pos_locked(srv, &origin.peer_addr, origin.addr_len,
                                              origin.surface_id, &sx, &sy)) {
                sw->x = sx;
                sw->y = sy;
                sw->pos_set = 1;
            }
            wx = sw->x;
            wy = sw->y;
            sw->attached = 1;
            sw->z_order = ++srv->z_seq;
            nw = &sw->fake_nw;
            srv->focused_win_id = win_id;
        }
    }
    pthread_mutex_unlock(&g_stage_lock);

    if (nw) {
        wl_test_set_window_stage(win_id, wx, wy, WLCS_STAGE_W, WLCS_STAGE_H);
        /* Focus before attaching target so initial configure carries ACTIVATED once. */
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
            env, k_fake_cls, (jint)win_id, JNI_TRUE);
        (void)Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
            env, k_fake_cls, (jint)win_id, (jobject)nw,
            WLCS_STAGE_W, WLCS_STAGE_H, WLCS_STAGE_W, WLCS_STAGE_H,
            WLCS_STAGE_SCALE120, WIN_FLAG_UNMAXIMIZED);
    }
}

static void wlcs_on_window_open(int win_id, uint32_t surface_id) {
    (void)surface_id;
    wlcs_attach_new_window(&g_wl_jni_env, win_id);
}

static void wlcs_jni_call_static_void(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)cls;
    if (mid == WLCS_MID_OPEN) {
        int win_id = (int)va_arg(ap, jint);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jint);
        wlcs_attach_new_window(env, win_id);
    } else if (mid == WLCS_MID_CLOSE) {
        int win_id = (int)va_arg(ap, jint);
        wl_test_win_origin_remove(win_id);

        int restore_focus_wid = 0;
        pthread_mutex_lock(&g_stage_lock);
        struct wlcs_oronix_server *srv = g_active_srv;
        if (srv) {
            struct wlcs_stage_win *sw = stage_find_win_locked(srv, win_id);
            if (sw) sw->in_use = 0;
            for (int i = 0; i < WLCS_MAX_POPUPS; i++) {
                if (srv->popups[i].in_use && srv->popups[i].win_id == win_id) {
                    srv->popups[i].in_use = 0;
                }
            }
            if (srv->focused_win_id == win_id) {
                uint64_t best_z = 0;
                for (int i = 0; i < MAX_WINS; i++) {
                    if (srv->stage[i].in_use && srv->stage[i].z_order >= best_z) {
                        best_z = srv->stage[i].z_order;
                        restore_focus_wid = srv->stage[i].win_id;
                    }
                }
                srv->focused_win_id = restore_focus_wid;
            }
            if (srv->cur_ptr_win_id == win_id) {
                srv->cur_ptr_win_id = 0;
                srv->ptr_nbtns = 0;
            }
            if (srv->locked_win_id == win_id) {
                srv->locked_win_id = 0;
            }
            pthread_cond_broadcast(&g_stage_cv);
        }
        pthread_mutex_unlock(&g_stage_lock);

        if (restore_focus_wid > 0) {
            Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
                env, k_fake_cls, (jint)restore_focus_wid, JNI_TRUE);
        }
    } else if (mid == WLCS_MID_CLIENT_SIZE) {
        int win_id = (int)va_arg(ap, jint);
        int cw = (int)va_arg(ap, jint);
        int ch = (int)va_arg(ap, jint);

        ANativeWindow *nw = NULL;
        struct wlcs_oronix_server *srv_snap = NULL;
        int resized = 0;
        int ptr_sync = 0;
        double px = 0.0, py = 0.0;

        pthread_mutex_lock(&g_stage_lock);
        struct wlcs_oronix_server *srv = g_active_srv;
        if (srv) {
            srv_snap = srv;
            struct wlcs_stage_win *sw = stage_find_win_locked(srv, win_id);
            if (sw && cw > 0 && ch > 0) {
                nw = &sw->fake_nw;
                resized = (sw->has_size && (sw->w != cw || sw->h != ch));
            }
        }
        pthread_mutex_unlock(&g_stage_lock);

        /* Sync target dimensions to wlroots's actual committed geometry (1:1 logical px)
         * BEFORE waking waiters so UP_TARGET(cw, ch) precedes any input in the FIFO. */
        if (nw && cw > 0 && ch > 0) {
            (void)Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
                env, k_fake_cls, (jint)win_id, (jobject)nw,
                cw, ch, cw, ch, WLCS_STAGE_SCALE120, WIN_FLAG_UNMAXIMIZED);
        }

        pthread_mutex_lock(&g_stage_lock);
        if (g_active_srv == srv_snap && srv_snap) {
            struct wlcs_stage_win *sw = stage_find_win_locked(srv_snap, win_id);
            if (sw && cw > 0 && ch > 0) {
                sw->w = cw;
                sw->h = ch;
                sw->has_size = 1;
            }
            if (resized && srv_snap->ptr_pos_init) {
                ptr_sync = 1;
                px = srv_snap->ptr_x;
                py = srv_snap->ptr_y;
            }
            pthread_cond_broadcast(&g_stage_cv);
        }
        pthread_mutex_unlock(&g_stage_lock);

        if (ptr_sync && srv_snap) {
            pointer_sync_hover(srv_snap, px, py, 1);
        }
    } else if (mid == WLCS_MID_POPUP_OPEN) {
        int popup_id = (int)va_arg(ap, jint);
        int win_id = (int)va_arg(ap, jint);
        int px = (int)va_arg(ap, jint);
        int py = (int)va_arg(ap, jint);
        int pw = (int)va_arg(ap, jint);
        int ph = (int)va_arg(ap, jint);

        pthread_mutex_lock(&g_stage_lock);
        struct wlcs_oronix_server *srv = g_active_srv;
        if (srv && popup_id > 0 && win_id > 0) {
            int slot = -1;
            for (int i = 0; i < WLCS_MAX_POPUPS; i++) {
                if (srv->popups[i].in_use && srv->popups[i].popup_id == popup_id) {
                    slot = i;
                    break;
                }
                if (slot < 0 && !srv->popups[i].in_use) slot = i;
            }
            if (slot >= 0) {
                srv->popups[slot] = (struct wlcs_stage_popup){
                    .in_use = 1, .popup_id = popup_id, .win_id = win_id,
                    .x = px, .y = py, .w = pw, .h = ph, .order = ++srv->popup_seq,
                };
            }
        }
        pthread_mutex_unlock(&g_stage_lock);
    } else if (mid == WLCS_MID_POPUP_CLOSE) {
        int popup_id = (int)va_arg(ap, jint);
        pthread_mutex_lock(&g_stage_lock);
        struct wlcs_oronix_server *srv = g_active_srv;
        if (srv && popup_id > 0) {
            for (int i = 0; i < WLCS_MAX_POPUPS; i++) {
                if (srv->popups[i].in_use && srv->popups[i].popup_id == popup_id) {
                    srv->popups[i].in_use = 0;
                }
            }
        }
        pthread_mutex_unlock(&g_stage_lock);
    } else if (mid == WLCS_MID_PTR_LOCK) {
        int win_id = (int)va_arg(ap, jint);
        int locked = (int)va_arg(ap, jint);
        pthread_mutex_lock(&g_stage_lock);
        if (g_active_srv) {
            if (locked) g_active_srv->locked_win_id = win_id;
            else if (g_active_srv->locked_win_id == win_id) g_active_srv->locked_win_id = 0;
        }
        pthread_mutex_unlock(&g_stage_lock);
    } else if (mid == WLCS_MID_VSYNC) {
        int win_id = (int)va_arg(ap, jint);
        Java_today_honkai_oronix_WaylandServer_nativeVsync(
            env, k_fake_cls, (jint)win_id, (jlong)wl_test_now_ns());
    }
}

static const struct wl_test_jni_hooks k_wlcs_jni_hooks = {
    .get_static_mid = wlcs_jni_get_static_mid,
    .call_static_void = wlcs_jni_call_static_void,
    .on_window_open = wlcs_on_window_open,
};

/* ============================================================================
 * 3. 2D Virtual Stage Hit-Testing & Focus (zero wlroots access on test thread)
 * ============================================================================ */

static int stage_hit_test(struct wlcs_oronix_server *srv, double gx, double gy,
                          struct wlcs_hit *out) {
    memset(out, 0, sizeof(*out));
    stage_wait_initial_sizes(srv);

    pthread_mutex_lock(&g_stage_lock);

    /* Pass 1: Known popups ordered by (parent z_order, popup order). */
    int found_popup = 0;
    uint64_t best_pz = 0, best_pord = 0;
    for (int i = 0; i < WLCS_MAX_POPUPS; i++) {
        const struct wlcs_stage_popup *p = &srv->popups[i];
        if (!p->in_use || p->w <= 0 || p->h <= 0) continue;
        const struct wlcs_stage_win *pw = stage_find_win_locked(srv, p->win_id);
        if (!pw) continue;
        double px = (double)pw->x + (double)p->x;
        double py = (double)pw->y + (double)p->y;
        if (gx < px || gx >= px + (double)p->w || gy < py || gy >= py + (double)p->h) {
            continue;
        }
        if (!found_popup || pw->z_order > best_pz ||
            (pw->z_order == best_pz && p->order > best_pord)) {
            found_popup = 1;
            best_pz = pw->z_order;
            best_pord = p->order;
            out->win_id = pw->win_id;
            out->base_x = (double)pw->x;
            out->base_y = (double)pw->y;
            out->local_x = gx - (double)pw->x;
            out->local_y = gy - (double)pw->y;
        }
    }
    if (found_popup) {
        pthread_mutex_unlock(&g_stage_lock);
        return 1;
    }

    /* Pass 2: Sized toplevels ordered by stage z_order descending. */
    int found_win = 0;
    uint64_t best_wz = 0;
    int best_wid = 0;
    int live_wins = 0;
    const struct wlcs_stage_win *only_sw = NULL;
    for (int i = 0; i < MAX_WINS; i++) {
        const struct wlcs_stage_win *sw = &srv->stage[i];
        if (!sw->in_use) continue;
        live_wins++;
        only_sw = sw;
        if (!sw->has_size || sw->w <= 0 || sw->h <= 0) continue;
        double wx = (double)sw->x;
        double wy = (double)sw->y;
        if (gx < wx || gx >= wx + (double)sw->w || gy < wy || gy >= wy + (double)sw->h) {
            continue;
        }
        if (!found_win || sw->z_order > best_wz ||
            (sw->z_order == best_wz && sw->win_id > best_wid)) {
            found_win = 1;
            best_wz = sw->z_order;
            best_wid = sw->win_id;
            out->win_id = sw->win_id;
            out->base_x = wx;
            out->base_y = wy;
            out->local_x = gx - wx;
            out->local_y = gy - wy;
        }
    }

    /* Pass 3: Single-window fallback lets wlroots wlr_xdg_surface_surface_at()
     * hit-test off-bounds subsurfaces/popups and cleanly emit leave outside them. */
    if (!found_win && live_wins == 1 && only_sw) {
        found_win = 1;
        out->win_id = only_sw->win_id;
        out->base_x = (double)only_sw->x;
        out->base_y = (double)only_sw->y;
        out->local_x = gx - (double)only_sw->x;
        out->local_y = gy - (double)only_sw->y;
        out->fallback = 1;
    }

    pthread_mutex_unlock(&g_stage_lock);
    return found_win;
}

static void stage_focus_win(struct wlcs_oronix_server *srv, int win_id) {
    if (!srv || win_id <= 0) return;
    int changed = 0;
    pthread_mutex_lock(&g_stage_lock);
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, win_id);
    if (sw) sw->z_order = ++srv->z_seq;
    if (srv->focused_win_id != win_id) {
        srv->focused_win_id = win_id;
        changed = 1;
    }
    pthread_mutex_unlock(&g_stage_lock);

    if (changed) {
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
            &g_wl_jni_env, k_fake_cls, (jint)win_id, JNI_TRUE);
    }
}

static int stage_query_ptr_hold(struct wlcs_oronix_server *srv, int *out_win_id,
                                double *out_bx, double *out_by,
                                int *out_locked, int *out_constrained, int *out_btn_grab) {
    *out_win_id = 0;
    *out_bx = 0.0;
    *out_by = 0.0;
    *out_locked = 0;
    *out_constrained = 0;
    *out_btn_grab = 0;

    int wid = 0;
    int locked = 0;
    int btn_grab = 0;
    double bx = 0.0, by = 0.0;

    pthread_mutex_lock(&g_stage_lock);
    wid = srv->cur_ptr_win_id > 0 ? srv->cur_ptr_win_id : srv->locked_win_id;
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, wid);
    if (sw) {
        bx = (double)sw->x;
        by = (double)sw->y;
        locked = (srv->locked_win_id == wid);
        btn_grab = (srv->ptr_nbtns > 0);
    } else {
        wid = 0;
    }
    pthread_mutex_unlock(&g_stage_lock);

    if (wid <= 0) return 0;

    int constrained = locked;
    if (!constrained) {
        constrained = Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(
            &g_wl_jni_env, k_fake_cls, (jint)wid) ? 1 : 0;
    }
    if (!locked && !constrained && !btn_grab) return 0;

    *out_win_id = wid;
    *out_bx = bx;
    *out_by = by;
    *out_locked = locked;
    *out_constrained = constrained;
    *out_btn_grab = btn_grab;
    return 1;
}

/* ============================================================================
 * 4. WlcsPointer implementation
 * ============================================================================ */

static void pointer_move_to(struct wlcs_oronix_server *srv, double gx, double gy) {
    uint32_t tms = wl_test_now_ms();
    int hold_wid = 0, locked = 0, constrained = 0, btn_grab = 0;
    double hbx = 0.0, hby = 0.0;
    if (stage_query_ptr_hold(srv, &hold_wid, &hbx, &hby,
                             &locked, &constrained, &btn_grab)) {
        if (locked) {
            double dx = 0.0, dy = 0.0;
            pthread_mutex_lock(&g_stage_lock);
            if (srv->ptr_pos_init) {
                dx = gx - srv->ptr_x;
                dy = gy - srv->ptr_y;
            }
            srv->ptr_x = gx;
            srv->ptr_y = gy;
            srv->ptr_pos_init = 1;
            pthread_mutex_unlock(&g_stage_lock);
            if (dx != 0.0 || dy != 0.0) {
                Java_today_honkai_oronix_WaylandServer_nativePointerRelative(
                    &g_wl_jni_env, k_fake_cls, (jint)hold_wid,
                    (jfloat)dx, (jfloat)dy, (jlong)wl_test_now_us());
            }
            return;
        }
        pthread_mutex_lock(&g_stage_lock);
        srv->ptr_x = gx;
        srv->ptr_y = gy;
        srv->ptr_pos_init = 1;
        pthread_mutex_unlock(&g_stage_lock);
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, k_fake_cls, (jint)hold_wid, 0, 0 /* motion */,
            (jint)tms, (jfloat)(gx - hbx), (jfloat)(gy - hby), 0);
        return;
    }

    struct wlcs_hit hit;
    int got = stage_hit_test(srv, gx, gy, &hit);

    int prev_wid = 0;
    pthread_mutex_lock(&g_stage_lock);
    prev_wid = srv->cur_ptr_win_id;
    srv->ptr_x = gx;
    srv->ptr_y = gy;
    srv->ptr_pos_init = 1;
    srv->cur_ptr_win_id = got ? hit.win_id : 0;
    pthread_mutex_unlock(&g_stage_lock);

    if (prev_wid > 0 && prev_wid != (got ? hit.win_id : 0)) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, k_fake_cls, (jint)prev_wid, 0, 4 /* leave */,
            (jint)tms, 0.0f, 0.0f, 0);
    }
    if (got) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, k_fake_cls, (jint)hit.win_id, 0, 0 /* motion */,
            (jint)tms, (jfloat)hit.local_x, (jfloat)hit.local_y, 0);
    }
}

static void pointer_sync_hover(struct wlcs_oronix_server *srv, double gx, double gy, int force_motion) {
    int hold_wid = 0, locked = 0, constrained = 0, btn_grab = 0;
    double hbx = 0.0, hby = 0.0;
    if (stage_query_ptr_hold(srv, &hold_wid, &hbx, &hby,
                             &locked, &constrained, &btn_grab)) {
        return;
    }

    struct wlcs_hit hit;
    int got = stage_hit_test(srv, gx, gy, &hit);
    pthread_mutex_lock(&g_stage_lock);
    int cur_wid = srv->cur_ptr_win_id;
    pthread_mutex_unlock(&g_stage_lock);

    int new_wid = got ? hit.win_id : 0;
    if (new_wid != cur_wid || (force_motion && got)) {
        pointer_move_to(srv, gx, gy);
    }
}

static void wlcs_pointer_move_absolute(WlcsPointer *ptr, wl_fixed_t x, wl_fixed_t y) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    pointer_move_to(p->srv, wl_fixed_to_double(x), wl_fixed_to_double(y));
}

static void wlcs_pointer_move_relative(WlcsPointer *ptr, wl_fixed_t dx, wl_fixed_t dy) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    struct wlcs_oronix_server *srv = p->srv;
    double ddx = wl_fixed_to_double(dx);
    double ddy = wl_fixed_to_double(dy);

    int hold_wid = 0, locked = 0, constrained = 0, btn_grab = 0;
    double hbx = 0.0, hby = 0.0;
    if (stage_query_ptr_hold(srv, &hold_wid, &hbx, &hby,
                             &locked, &constrained, &btn_grab)) {
        if (locked) {
            Java_today_honkai_oronix_WaylandServer_nativePointerRelative(
                &g_wl_jni_env, k_fake_cls, (jint)hold_wid,
                (jfloat)ddx, (jfloat)ddy, (jlong)wl_test_now_us());
            return;
        }
        if (constrained) {
            Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(
                &g_wl_jni_env, k_fake_cls, (jint)hold_wid,
                (jint)wl_test_now_ms(), (jfloat)ddx, (jfloat)ddy);
            return;
        }
    }

    double nx = ddx, ny = ddy;
    int rel_wid = 0;
    pthread_mutex_lock(&g_stage_lock);
    if (srv->ptr_pos_init) {
        nx = srv->ptr_x + ddx;
        ny = srv->ptr_y + ddy;
    }
    rel_wid = srv->cur_ptr_win_id;
    pthread_mutex_unlock(&g_stage_lock);
    pointer_move_to(srv, nx, ny);
    pthread_mutex_lock(&g_stage_lock);
    if (srv->cur_ptr_win_id > 0) rel_wid = srv->cur_ptr_win_id;
    pthread_mutex_unlock(&g_stage_lock);
    if (rel_wid > 0 && (ddx != 0.0 || ddy != 0.0)) {
        Java_today_honkai_oronix_WaylandServer_nativePointerRelative(
            &g_wl_jni_env, k_fake_cls, (jint)rel_wid,
            (jfloat)ddx, (jfloat)ddy, (jlong)wl_test_now_us());
    }
}

static void wlcs_pointer_button_down(WlcsPointer *ptr, int button) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    struct wlcs_oronix_server *srv = p->srv;
    uint32_t tms = wl_test_now_ms();

    pthread_mutex_lock(&g_stage_lock);
    double gx = srv->ptr_x;
    double gy = srv->ptr_y;
    pthread_mutex_unlock(&g_stage_lock);

    int hold_wid = 0, locked = 0, constrained = 0, btn_grab = 0;
    double hbx = 0.0, hby = 0.0;
    if (stage_query_ptr_hold(srv, &hold_wid, &hbx, &hby,
                             &locked, &constrained, &btn_grab)) {
        pthread_mutex_lock(&g_stage_lock);
        stage_ptr_btn_add_locked(srv, (uint32_t)button);
        pthread_mutex_unlock(&g_stage_lock);
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, k_fake_cls, (jint)hold_wid, 0, 1 /* down */,
            (jint)tms, (jfloat)(gx - hbx), (jfloat)(gy - hby), (jint)button);
        return;
    }

    struct wlcs_hit hit;
    if (!stage_hit_test(srv, gx, gy, &hit)) return;

    int prev_wid = 0;
    pthread_mutex_lock(&g_stage_lock);
    prev_wid = srv->cur_ptr_win_id;
    srv->cur_ptr_win_id = hit.win_id;
    stage_ptr_btn_add_locked(srv, (uint32_t)button);
    pthread_mutex_unlock(&g_stage_lock);

    if (prev_wid > 0 && prev_wid != hit.win_id) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, k_fake_cls, (jint)prev_wid, 0, 4 /* leave */,
            (jint)tms, 0.0f, 0.0f, 0);
    }
    if (!hit.fallback) {
        stage_focus_win(srv, hit.win_id);
    }
    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_wl_jni_env, k_fake_cls, (jint)hit.win_id, 0, 1 /* down */,
        (jint)tms, (jfloat)hit.local_x, (jfloat)hit.local_y, (jint)button);
}

static void wlcs_pointer_button_up(WlcsPointer *ptr, int button) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    struct wlcs_oronix_server *srv = p->srv;
    uint32_t tms = wl_test_now_ms();

    int cur_wid = 0;
    double gx = 0.0, gy = 0.0;
    double bx = 0.0, by = 0.0;
    int remaining = 0;

    pthread_mutex_lock(&g_stage_lock);
    gx = srv->ptr_x;
    gy = srv->ptr_y;
    cur_wid = srv->cur_ptr_win_id > 0 ? srv->cur_ptr_win_id : srv->locked_win_id;
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, cur_wid);
    if (sw) {
        bx = (double)sw->x;
        by = (double)sw->y;
    } else {
        cur_wid = 0;
    }
    stage_ptr_btn_remove_locked(srv, (uint32_t)button);
    remaining = srv->ptr_nbtns;
    pthread_mutex_unlock(&g_stage_lock);

    if (cur_wid <= 0) return;

    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_wl_jni_env, k_fake_cls, (jint)cur_wid, 0, 2 /* up */,
        (jint)tms, (jfloat)(gx - bx), (jfloat)(gy - by), (jint)button);

    if (remaining == 0) {
        int hold_wid = 0, locked = 0, constrained = 0, btn_grab = 0;
        double hbx = 0.0, hby = 0.0;
        if (!stage_query_ptr_hold(srv, &hold_wid, &hbx, &hby,
                                  &locked, &constrained, &btn_grab)) {
            struct wlcs_hit hit;
            int got = stage_hit_test(srv, gx, gy, &hit);
            if (!got || hit.win_id != cur_wid) {
                pointer_move_to(srv, gx, gy);
            }
        }
    }
}

static void wlcs_pointer_destroy(WlcsPointer *ptr) {
    free(ptr);
}

/* ============================================================================
 * 5. WlcsTouch implementation
 * ============================================================================ */

/* Note: despite touch.h typing x/y as wl_fixed_t, upstream WLCS passes raw
 * integer compositor pixel coordinates to touch_down and touch_move. */
static void wlcs_touch_down(WlcsTouch *touch, wl_fixed_t x, wl_fixed_t y) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (!t || !t->srv) return;
    double gx = (double)x;
    double gy = (double)y;

    struct wlcs_hit hit;
    if (!stage_hit_test(t->srv, gx, gy, &hit)) {
        t->down = 0;
        t->active_win_id = 0;
        return;
    }

    if (!hit.fallback) {
        stage_focus_win(t->srv, hit.win_id);
    }
    t->down = 1;
    t->active_win_id = hit.win_id;
    t->origin_x = hit.base_x;
    t->origin_y = hit.base_y;

    uint32_t tms = wl_test_now_ms();
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)hit.win_id, 0,
        0 /* down */, (jint)tms, (jint)t->touch_id,
        (jfloat)hit.local_x, (jfloat)hit.local_y);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)hit.win_id, 0,
        3 /* frame */, (jint)tms, 0, 0.0f, 0.0f);
}

static void wlcs_touch_move(WlcsTouch *touch, wl_fixed_t x, wl_fixed_t y) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (!t || !t->srv || !t->down || t->active_win_id <= 0) return;
    double lx = (double)x - t->origin_x;
    double ly = (double)y - t->origin_y;
    uint32_t tms = wl_test_now_ms();
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)t->active_win_id, 0,
        1 /* motion */, (jint)tms, (jint)t->touch_id, (jfloat)lx, (jfloat)ly);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)t->active_win_id, 0,
        3 /* frame */, (jint)tms, 0, 0.0f, 0.0f);
}

static void wlcs_touch_up(WlcsTouch *touch) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (!t || !t->srv || !t->down || t->active_win_id <= 0) return;
    uint32_t tms = wl_test_now_ms();
    int wid = t->active_win_id;
    t->down = 0;
    t->active_win_id = 0;
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)wid, 0,
        2 /* up */, (jint)tms, (jint)t->touch_id, 0.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)wid, 0,
        3 /* frame */, (jint)tms, 0, 0.0f, 0.0f);
}

static void wlcs_touch_destroy(WlcsTouch *touch) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (t && t->down) wlcs_touch_up(touch);
    free(t);
}

/* ============================================================================
 * 6. WlcsDisplayServer & WlcsServerIntegration entrypoints
 * ============================================================================ */

static void wlcs_server_start(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv || srv->started) return;

    signal(SIGPIPE, SIG_IGN);
    wl_test_gpu_reset();
    g_wl_gpu.present_shm_rc = 1;
    g_wl_gpu.present_rgba_rc = 1;
    g_wl_gpu.ops.on_present_shm = wlcs_on_present_shm;
    wl_test_jni_set_hooks(&k_wlcs_jni_hooks);

    pthread_mutex_lock(&g_stage_lock);
    memset(srv->stage, 0, sizeof(srv->stage));
    memset(srv->popups, 0, sizeof(srv->popups));
    memset(srv->pending_pos, 0, sizeof(srv->pending_pos));
    srv->z_seq = 0;
    srv->popup_seq = 0;
    srv->focused_win_id = 0;
    srv->locked_win_id = 0;
    srv->cur_ptr_win_id = 0;
    srv->ptr_nbtns = 0;
    srv->ptr_x = 0.0;
    srv->ptr_y = 0.0;
    srv->ptr_pos_init = 0;
    srv->next_touch_id = 0;
    g_active_srv = srv;
    pthread_mutex_unlock(&g_stage_lock);

    uint32_t seq = __atomic_add_fetch(&g_sock_seq, 1U, __ATOMIC_RELAXED);
    snprintf(srv->sock_path, sizeof(srv->sock_path),
             "/tmp/ow-%ld-%u.sock", (long)getpid(), seq);

    jboolean ok = wl_test_server_start(
        &g_wl_jni_env, k_fake_cls, (jstring)srv->sock_path,
        WLCS_STAGE_W, WLCS_STAGE_H, WLCS_STAGE_MM_W, WLCS_STAGE_MM_H,
        WLCS_STAGE_SCALE120, WLCS_STAGE_REFRESH_MHZ);
    srv->started = (ok == JNI_TRUE) ? 1 : 0;
}

static void wlcs_server_stop(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv) return;
    if (srv->started) {
        if (wl_test_server_stop() != 0) abort();
        srv->started = 0;
    }

    pthread_mutex_lock(&g_stage_lock);
    if (g_active_srv == srv) g_active_srv = NULL;
    memset(srv->stage, 0, sizeof(srv->stage));
    memset(srv->popups, 0, sizeof(srv->popups));
    memset(srv->pending_pos, 0, sizeof(srv->pending_pos));
    srv->focused_win_id = 0;
    srv->locked_win_id = 0;
    srv->cur_ptr_win_id = 0;
    srv->ptr_nbtns = 0;
    pthread_cond_broadcast(&g_stage_cv);
    pthread_mutex_unlock(&g_stage_lock);

    wl_test_jni_reset();
    wl_test_gpu_reset();
}

static int wlcs_server_create_client_socket(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv || !srv->started) return -1;

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    /* Linux autobind assigns a unique abstract Unix address to this client
     * socket so getpeername(wl_client_get_fd()) in wl_test_window_open()
     * correlates cleanly with getsockname(wl_display_get_fd(client)). */
    struct sockaddr_un local;
    memset(&local, 0, sizeof(local));
    local.sun_family = AF_UNIX;
    if (bind(fd, (struct sockaddr *)&local, sizeof(sa_family_t)) != 0) {
        close(fd);
        return -1;
    }

    struct sockaddr_un peer;
    memset(&peer, 0, sizeof(peer));
    peer.sun_family = AF_UNIX;
    snprintf(peer.sun_path, sizeof(peer.sun_path), "%s", srv->sock_path);
    socklen_t peer_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) +
                                     strlen(peer.sun_path) + 1);
    int rc = -1;
    for (int attempt = 0; attempt < 50; attempt++) {
        rc = connect(fd, (struct sockaddr *)&peer, peer_len);
        if (rc == 0) break;
        if (errno == EINTR) continue;
        if (errno == EAGAIN) {
            usleep(2000);
            continue;
        }
        break;
    }
    if (rc != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void wlcs_server_position_window_absolute(WlcsDisplayServer *server,
                                                 wl_display *client,
                                                 wl_surface *surface,
                                                 int x, int y) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv || !client || !surface) return;

    int cfd = wl_display_get_fd(client);
    uint32_t sid = wl_proxy_get_id((struct wl_proxy *)surface);
    if (cfd < 0 || sid == 0) return;

    int win_id = wl_test_win_origin_find_by_client_fd(cfd, sid);
    struct sockaddr_un local;
    socklen_t llen = 0;
    int has_local = (win_id <= 0) ? wl_test_client_local_addr(cfd, &local, &llen) : 0;

    int moved_wid = 0;
    int ptr_sync = 0;
    double px = 0.0, py = 0.0;

    pthread_mutex_lock(&g_stage_lock);
    if (win_id > 0) {
        struct wlcs_stage_win *sw = stage_ensure_win_locked(srv, win_id);
        if (sw) {
            sw->x = (int32_t)x;
            sw->y = (int32_t)y;
            sw->pos_set = 1;
            moved_wid = win_id;
        }
    } else if (has_local) {
        stage_store_pending_pos_locked(srv, &local, llen, sid, (int32_t)x, (int32_t)y);
    }
    if (moved_wid > 0 && srv->ptr_pos_init) {
        ptr_sync = 1;
        px = srv->ptr_x;
        py = srv->ptr_y;
    }
    pthread_mutex_unlock(&g_stage_lock);

    if (moved_wid > 0) {
        wl_test_set_window_stage(moved_wid, (int32_t)x, (int32_t)y, WLCS_STAGE_W, WLCS_STAGE_H);
    }
    if (ptr_sync) {
        pointer_sync_hover(srv, px, py, 1);
    }
}

static WlcsPointer *wlcs_server_create_pointer(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    struct wlcs_oronix_pointer *p = calloc(1, sizeof(*p));
    if (!p) return NULL;
    p->base.version = WLCS_POINTER_VERSION;
    p->base.move_absolute = wlcs_pointer_move_absolute;
    p->base.move_relative = wlcs_pointer_move_relative;
    p->base.button_up = wlcs_pointer_button_up;
    p->base.button_down = wlcs_pointer_button_down;
    p->base.destroy = wlcs_pointer_destroy;
    p->srv = srv;
    return &p->base;
}

static WlcsTouch *wlcs_server_create_touch(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    struct wlcs_oronix_touch *t = calloc(1, sizeof(*t));
    if (!t) return NULL;
    t->base.version = WLCS_TOUCH_VERSION;
    t->base.touch_down = wlcs_touch_down;
    t->base.touch_move = wlcs_touch_move;
    t->base.touch_up = wlcs_touch_up;
    t->base.destroy = wlcs_touch_destroy;
    t->srv = srv;
    pthread_mutex_lock(&g_stage_lock);
    t->touch_id = srv ? srv->next_touch_id++ : 0;
    pthread_mutex_unlock(&g_stage_lock);
    return &t->base;
}

static WlcsIntegrationDescriptor const *wlcs_server_get_descriptor(WlcsDisplayServer const *server) {
    (void)server;
    return &k_integration_descriptor;
}

static WlcsDisplayServer *wlcs_create_server(int argc, char const **argv) {
    (void)argc; (void)argv;
    signal(SIGPIPE, SIG_IGN);
    struct wlcs_oronix_server *srv = calloc(1, sizeof(*srv));
    if (!srv) return NULL;
    srv->base.version = 2;
    srv->base.start = wlcs_server_start;
    srv->base.stop = wlcs_server_stop;
    srv->base.create_client_socket = wlcs_server_create_client_socket;
    srv->base.position_window_absolute = wlcs_server_position_window_absolute;
    srv->base.create_pointer = wlcs_server_create_pointer;
    srv->base.create_touch = wlcs_server_create_touch;
    srv->base.get_descriptor = wlcs_server_get_descriptor;
    return &srv->base;
}

static void wlcs_destroy_server(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv) return;
    if (srv->started) wlcs_server_stop(server);
    free(srv);
}

__attribute__((visibility("default")))
WlcsServerIntegration const wlcs_server_integration = {
    .version = WLCS_SERVER_INTEGRATION_VERSION,
    .create_server = wlcs_create_server,
    .destroy_server = wlcs_destroy_server,
};
