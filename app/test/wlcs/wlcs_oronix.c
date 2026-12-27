/*
 * Clean-room Canonical WLCS (Wayland Conformance Test Suite) server integration
 * plugin for Oronix's rootless Wayland compositor core (libwlbridge.so).
 *
 * Exports the standard WLCS entry symbol `wlcs_server_integration` built into
 * build/host/libwlcs_oronix.so against -fPIC libwlcore_host_pic.a and
 * wl_test_harness_pic.o (zero APK size or make test-jni impact).
 */
#include "wl_test_harness.h"
#include <wlcs/display_server.h>
#include <wlcs/pointer.h>
#include <wlcs/touch.h>

#ifdef WL_HOST_TEST
extern int g_wl_test_disable_clip_sync;
#endif

#define WLCS_STAGE_W 1920
#define WLCS_STAGE_H 1080
#define WLCS_STAGE_MM_W 240
#define WLCS_STAGE_MM_H 150
#define WLCS_STAGE_SCALE120 120
#define WLCS_STAGE_REFRESH_MHZ 60000
#define WLCS_MAX_PENDING_POS 64

#define WLCS_MID_OPEN        ((jmethodID)(uintptr_t)1)
#define WLCS_MID_CLOSE       ((jmethodID)(uintptr_t)2)
#define WLCS_MID_VSYNC       ((jmethodID)(uintptr_t)4)
#define WLCS_MID_CLIENT_SIZE ((jmethodID)(uintptr_t)16)
#define WLCS_MID_OTHER       ((jmethodID)(uintptr_t)99)

static const jclass k_fake_cls = (jclass)(uintptr_t)1;

/* Exact globals and max versions advertised by app/jni/wayland/wl_dispatch.c
 * in default headless/wl_shm mode (g_allow_data_control=0, wlgpu_available=0). */
static const WlcsExtensionDescriptor k_supported_extensions[] = {
    { "wl_compositor", 6 },
    { "wl_shm", 1 },
    { "xdg_wm_base", 3 },
    { "wl_seat", 5 },
    { "wl_output", 4 },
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
    int client_idx;
    uint32_t surf_id;
    int32_t x, y;
    int32_t w, h;
    uint64_t z_order;
    ANativeWindow fake_nw;
};

struct wlcs_pending_pos {
    int in_use;
    int client_idx;
    uint32_t surf_id;
    int32_t x, y;
};

struct wlcs_client_id {
    int valid;
    dev_t dev;
    ino_t ino;
};

struct wlcs_oronix_server {
    WlcsDisplayServer base;
    char sock_path[108];
    int started;
    uint64_t z_seq;
    int focused_win_id;
    int cur_ptr_win_id;
    int cur_ptr_popup_id;
    double ptr_x, ptr_y;
    int ptr_pos_init;
    int32_t next_touch_id;
    struct wlcs_stage_win stage[MAX_WINS];
    struct wlcs_pending_pos pending_pos[WLCS_MAX_PENDING_POS];
    struct wlcs_client_id client_ids[MAX_CLIENTS];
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
    int active_popup_id;
    double origin_x, origin_y;
};

struct wlcs_hit {
    int win_id;
    int popup_id;
    double base_x;
    double base_y;
    double local_x;
    double local_y;
};

/* Leaf mutex protecting wlcs stage/pointer/client-fd tables.
 * Lock order: g_lock -> g_stage_lock. NEVER acquire g_lock or call JNI under g_stage_lock. */
static pthread_mutex_t g_stage_lock = PTHREAD_MUTEX_INITIALIZER;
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

static struct wlcs_stage_win *stage_ensure_win_locked(struct wlcs_oronix_server *srv,
                                                      int win_id, int cidx, uint32_t surf_id) {
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, win_id);
    if (sw) {
        sw->client_idx = cidx;
        sw->surf_id = surf_id;
        return sw;
    }
    for (int i = 0; i < MAX_WINS; i++) {
        if (!srv->stage[i].in_use) {
            sw = &srv->stage[i];
            memset(sw, 0, sizeof(*sw));
            sw->in_use = 1;
            sw->win_id = win_id;
            sw->client_idx = cidx;
            sw->surf_id = surf_id;
            sw->z_order = ++srv->z_seq;
            sw->fake_nw.dummy = win_id;
            return sw;
        }
    }
    return NULL;
}

static int stage_take_pending_pos_locked(struct wlcs_oronix_server *srv,
                                         int cidx, uint32_t surf_id,
                                         int32_t *out_x, int32_t *out_y) {
    for (int i = 0; i < WLCS_MAX_PENDING_POS; i++) {
        struct wlcs_pending_pos *pp = &srv->pending_pos[i];
        if (pp->in_use && pp->client_idx == cidx && pp->surf_id == surf_id) {
            *out_x = pp->x;
            *out_y = pp->y;
            pp->in_use = 0;
            return 1;
        }
    }
    return 0;
}

static void stage_store_pending_pos_locked(struct wlcs_oronix_server *srv,
                                           int cidx, uint32_t surf_id,
                                           int32_t x, int32_t y) {
    int free_slot = -1;
    for (int i = 0; i < WLCS_MAX_PENDING_POS; i++) {
        struct wlcs_pending_pos *pp = &srv->pending_pos[i];
        if (pp->in_use && pp->client_idx == cidx && pp->surf_id == surf_id) {
            pp->x = x;
            pp->y = y;
            return;
        }
        if (free_slot < 0 && !pp->in_use) free_slot = i;
    }
    if (free_slot < 0) free_slot = 0;
    srv->pending_pos[free_slot] = (struct wlcs_pending_pos){
        .in_use = 1, .client_idx = cidx, .surf_id = surf_id, .x = x, .y = y,
    };
}

static int stage_find_client_by_stat_locked(const struct wlcs_oronix_server *srv,
                                            dev_t dev, ino_t ino) {
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (srv->client_ids[i].valid &&
            srv->client_ids[i].dev == dev &&
            srv->client_ids[i].ino == ino) {
            return i;
        }
    }
    return -1;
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
    if (!ok) return -1; /* instructs wl_present.c to emit WL_SHM_ERROR_INVALID_FD */

    if (gw) {
        gw->attached = 1;
        gw->has_slot = 1;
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
    if (strcmp(name, "onWindowClientSize") == 0) return WLCS_MID_CLIENT_SIZE;
    return WLCS_MID_OTHER;
}

static void wlcs_jni_call_static_void(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)cls;
    if (mid == WLCS_MID_OPEN) {
        int win_id = (int)va_arg(ap, jint);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);

        int cidx = -1;
        uint32_t sid = 0;
        int32_t lw = 0, lh = 0;
        pthread_mutex_lock(&g_lock);
        struct wl_win *w = find_win(win_id);
        if (w && w->in_use) {
            cidx = w->client_idx;
            sid = w->surf_id;
            if (cidx >= 0 && cidx < MAX_CLIENTS && g_clients[cidx].in_use) {
                struct wl_surf *s = surf_get(&g_clients[cidx], sid);
                if (s) surf_log_size(s, &lw, &lh);
            }
        }
        pthread_mutex_unlock(&g_lock);

        ANativeWindow *nw = NULL;
        int32_t sx = 0, sy = 0;
        int prev_focused = 0;
        pthread_mutex_lock(&g_stage_lock);
        struct wlcs_oronix_server *srv = g_active_srv;
        if (srv) {
            struct wlcs_stage_win *sw = stage_ensure_win_locked(srv, win_id, cidx, sid);
            if (sw) {
                if (stage_take_pending_pos_locked(srv, cidx, sid, &sx, &sy)) {
                    sw->x = sx;
                    sw->y = sy;
                } else {
                    sx = sw->x;
                    sy = sw->y;
                }
                if (lw > 0 && lh > 0) {
                    sw->w = lw;
                    sw->h = lh;
                }
                nw = &sw->fake_nw;
                prev_focused = srv->focused_win_id;
                srv->focused_win_id = win_id;
            }
        }
        pthread_mutex_unlock(&g_stage_lock);

        if (prev_focused > 0 && prev_focused != win_id) {
            Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
                env, g_cls, (jint)prev_focused, JNI_FALSE);
        }

        if (nw) {
            pthread_mutex_lock(&g_lock);
            w = find_win(win_id);
            if (w && w->in_use) {
                w->desk_x = sx;
                w->desk_y = sy;
                w->desk_w = lw;
                w->desk_h = lh;
            }
            pthread_mutex_unlock(&g_lock);

            (void)Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
                env, g_cls, (jint)win_id, (jobject)nw,
                WLCS_STAGE_W, WLCS_STAGE_H, WLCS_STAGE_W, WLCS_STAGE_H,
                WLCS_STAGE_SCALE120, WIN_FLAG_UNMAXIMIZED);
        }
    } else if (mid == WLCS_MID_CLOSE) {
        int win_id = (int)va_arg(ap, jint);
        int restore_focus_wid = 0;
        pthread_mutex_lock(&g_stage_lock);
        struct wlcs_oronix_server *srv = g_active_srv;
        if (srv) {
            struct wlcs_stage_win *sw = stage_find_win_locked(srv, win_id);
            if (sw) sw->in_use = 0;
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
                srv->cur_ptr_popup_id = 0;
            }
        }
        pthread_mutex_unlock(&g_stage_lock);

        if (restore_focus_wid > 0) {
            Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
                env, g_cls, (jint)restore_focus_wid, JNI_TRUE);
        }
    } else if (mid == WLCS_MID_CLIENT_SIZE) {
        int win_id = (int)va_arg(ap, jint);
        int cw = (int)va_arg(ap, jint);
        int ch = (int)va_arg(ap, jint);
        struct wlcs_oronix_server *srv_snap = NULL;
        int ptr_sync = 0;
        double px = 0.0, py = 0.0;
        pthread_mutex_lock(&g_stage_lock);
        struct wlcs_oronix_server *srv = g_active_srv;
        if (srv) {
            srv_snap = srv;
            struct wlcs_stage_win *sw = stage_find_win_locked(srv, win_id);
            int resized = 0;
            if (sw) {
                resized = (sw->w > 0 && sw->h > 0 && (sw->w != cw || sw->h != ch));
                sw->w = cw;
                sw->h = ch;
            }
            if (resized && srv->ptr_pos_init) {
                ptr_sync = 1;
                px = srv->ptr_x;
                py = srv->ptr_y;
            }
        }
        pthread_mutex_unlock(&g_stage_lock);

        pthread_mutex_lock(&g_lock);
        struct wl_win *w = find_win(win_id);
        if (w && w->in_use) {
            w->desk_w = cw;
            w->desk_h = ch;
        }
        pthread_mutex_unlock(&g_lock);

        if (ptr_sync && srv_snap) {
            pointer_sync_hover(srv_snap, px, py, 0);
        }
    } else if (mid == WLCS_MID_VSYNC) {
        int win_id = (int)va_arg(ap, jint);
        Java_today_honkai_oronix_WaylandServer_nativeVsync(
            env, g_cls, (jint)win_id, (jlong)now_ns());
    }
}

static const struct wl_test_jni_hooks k_wlcs_jni_hooks = {
    .get_static_mid = wlcs_jni_get_static_mid,
    .call_static_void = wlcs_jni_call_static_void,
};

/* ============================================================================
 * 3. 2D Virtual Stage Hit-Testing & Focus
 * ============================================================================ */

/* Check whether surface tree rooted at `s` (placed at logical ox, oy relative to
 * window geometry origin) contains point (lx, ly) on any non-empty-input surface. */
static int surf_tree_contains_locked(struct wl_client *c, struct wl_surf *s,
                                     double ox, double oy, double lx, double ly,
                                     int fallback_w, int fallback_h, int depth) {
    if (!c || !s || depth >= MAX_SUB_DEPTH) return 0;
    if (s->sub && !s->sub_mapped) return 0;
    if (!s->sub && s->c_bw == 0 && s->c_bh == 0 && fallback_w <= 0) return 0;

    for (int i = s->c_stack.n - 1; i >= 0; i--) {
        uint32_t id = s->c_stack.ids[i];
        if (id == s->id) {
            if (!s->c_input_empty) {
                int32_t lw = 0, lh = 0;
                if (!surf_log_size(s, &lw, &lh) && !s->sub && fallback_w > 0 && fallback_h > 0) {
                    lw = fallback_w;
                    lh = fallback_h;
                }
                if (lw > 0 && lh > 0 &&
                    lx >= ox && lx < ox + (double)lw &&
                    ly >= oy && ly < oy + (double)lh) {
                    return 1;
                }
            }
        } else {
            struct wl_surf *cs = surf_get(c, id);
            if (cs && cs->sub &&
                surf_tree_contains_locked(c, cs,
                                          ox + (double)cs->sub->c_x,
                                          oy + (double)cs->sub->c_y,
                                          lx, ly, 0, 0, depth + 1)) {
                return 1;
            }
        }
    }

    if (s->c_stack.n == 0 && !s->c_input_empty) {
        int32_t lw = 0, lh = 0;
        if (!surf_log_size(s, &lw, &lh) && !s->sub && fallback_w > 0 && fallback_h > 0) {
            lw = fallback_w;
            lh = fallback_h;
        }
        if (lw > 0 && lh > 0 &&
            lx >= ox && lx < ox + (double)lw &&
            ly >= oy && ly < oy + (double)lh) {
            return 1;
        }
    }
    return 0;
}

/* Acquire g_lock -> g_stage_lock, hit-test popups first then toplevels by Z-order. */
static int stage_hit_test(struct wlcs_oronix_server *srv, double gx, double gy,
                          struct wlcs_hit *out) {
    memset(out, 0, sizeof(*out));
    pthread_mutex_lock(&g_lock);
    pthread_mutex_lock(&g_stage_lock);

    /* Pass 1: Mapped popups ordered by (parent window z_order, popup order). */
    int found_popup = 0;
    uint64_t best_pz = 0;
    uint32_t best_pord = 0;
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (!p->in_use || !p->mapped || p->done_sent) continue;
        if (p->win_idx < 0 || p->win_idx >= MAX_WINS || !g_wins[p->win_idx].in_use) continue;
        if (p->client_idx < 0 || p->client_idx >= MAX_CLIENTS) continue;
        struct wl_client *c = &g_clients[p->client_idx];
        if (!c->in_use || c->dead) continue;
        struct wl_surf *ps = surf_get(c, p->surf_id);
        if (!ps) continue;

        struct wl_win *pw = &g_wins[p->win_idx];
        struct wlcs_stage_win *sw = stage_find_win_locked(srv, pw->win_id);
        double wx = sw ? (double)sw->x : (double)pw->desk_x;
        double wy = sw ? (double)sw->y : (double)pw->desk_y;
        uint64_t wz = sw ? sw->z_order : 0ULL;

        double bx = wx + (double)p->phys_x;
        double by = wy + (double)p->phys_y;
        double lx = gx - bx;
        double ly = gy - by;
        if (!surf_tree_contains_locked(c, ps, -(double)ps->c_gx, -(double)ps->c_gy,
                                       lx, ly, p->phys_w, p->phys_h, 0)) {
            continue;
        }
        if (!found_popup || wz > best_pz || (wz == best_pz && p->order > best_pord)) {
            found_popup = 1;
            best_pz = wz;
            best_pord = p->order;
            out->win_id = pw->win_id;
            out->popup_id = p->popup_id;
            out->base_x = bx;
            out->base_y = by;
            out->local_x = lx;
            out->local_y = ly;
        }
    }

    if (found_popup) {
        pthread_mutex_unlock(&g_stage_lock);
        pthread_mutex_unlock(&g_lock);
        return 1;
    }

    /* Pass 2: Mapped toplevel windows ordered by stage z_order descending. */
    int found_win = 0;
    uint64_t best_wz = 0;
    int best_wid = 0;
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use || !w->mapped) continue;
        if (w->client_idx < 0 || w->client_idx >= MAX_CLIENTS) continue;
        struct wl_client *c = &g_clients[w->client_idx];
        if (!c->in_use || c->dead) continue;
        struct wl_surf *root = surf_get(c, w->surf_id);
        if (!root) continue;

        struct wlcs_stage_win *sw = stage_find_win_locked(srv, w->win_id);
        double wx = sw ? (double)sw->x : (double)w->desk_x;
        double wy = sw ? (double)sw->y : (double)w->desk_y;
        uint64_t wz = sw ? sw->z_order : 0ULL;
        double lx = gx - wx;
        double ly = gy - wy;

        if (!surf_tree_contains_locked(c, root, -(double)root->c_gx, -(double)root->c_gy,
                                       lx, ly, 0, 0, 0)) {
            continue;
        }
        if (!found_win || wz > best_wz || (wz == best_wz && w->win_id > best_wid)) {
            found_win = 1;
            best_wz = wz;
            best_wid = w->win_id;
            out->win_id = w->win_id;
            out->popup_id = 0;
            out->base_x = wx;
            out->base_y = wy;
            out->local_x = lx;
            out->local_y = ly;
        }
    }

    pthread_mutex_unlock(&g_stage_lock);
    pthread_mutex_unlock(&g_lock);
    return found_win;
}

static void stage_focus_win(struct wlcs_oronix_server *srv, int win_id) {
    if (!srv || win_id <= 0) return;
    int prev_focused = 0;
    pthread_mutex_lock(&g_stage_lock);
    prev_focused = srv->focused_win_id;
    srv->focused_win_id = win_id;
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, win_id);
    if (sw) sw->z_order = ++srv->z_seq;
    pthread_mutex_unlock(&g_stage_lock);

    if (prev_focused > 0 && prev_focused != win_id) {
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
            &g_wl_jni_env, g_cls, (jint)prev_focused, JNI_FALSE);
    }
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
        &g_wl_jni_env, g_cls, (jint)win_id, JNI_TRUE);
}

/* Query active pointer lock/confine/button-grab state for the currently focused pointer window. */
static int stage_query_ptr_hold(struct wlcs_oronix_server *srv, int *out_win_id,
                                int *out_popup_id, double *out_bx, double *out_by,
                                int *out_locked, int *out_confined, int *out_btn_grab) {
    *out_win_id = 0;
    *out_popup_id = 0;
    *out_bx = 0.0;
    *out_by = 0.0;
    *out_locked = 0;
    *out_confined = 0;
    *out_btn_grab = 0;

    pthread_mutex_lock(&g_lock);
    pthread_mutex_lock(&g_stage_lock);
    int wid = srv->cur_ptr_win_id;
    int pid = srv->cur_ptr_popup_id;
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, wid);
    struct wl_win *w = wid > 0 ? find_win(wid) : NULL;
    if (w && w->in_use && w->client_idx >= 0 && w->client_idx < MAX_CLIENTS) {
        struct wl_client *c = &g_clients[w->client_idx];
        if (c->in_use && !c->dead) {
            int wi = (int)(w - g_wins);
            int locked = (ptr_active_lock_for_win(c, wi) != NULL);
            int confined = (ptr_active_confine_for_win(c, wi) != NULL);
            int btn_grab = (c->nptr_btns > 0);
            if (locked || confined || btn_grab) {
                double bx = sw ? (double)sw->x : (double)w->desk_x;
                double by = sw ? (double)sw->y : (double)w->desk_y;
                int eff_pid = 0;
                if (!locked && !confined && pid > 0) {
                    struct wl_popup *p = find_popup(pid);
                    if (p && p->in_use && p->win_idx == wi && p->mapped && !p->done_sent) {
                        eff_pid = pid;
                        bx += (double)p->phys_x;
                        by += (double)p->phys_y;
                    }
                }
                *out_win_id = wid;
                *out_popup_id = eff_pid;
                *out_bx = bx;
                *out_by = by;
                *out_locked = locked;
                *out_confined = confined;
                *out_btn_grab = btn_grab;
                pthread_mutex_unlock(&g_stage_lock);
                pthread_mutex_unlock(&g_lock);
                return 1;
            }
        }
    }
    pthread_mutex_unlock(&g_stage_lock);
    pthread_mutex_unlock(&g_lock);
    return 0;
}

/* ============================================================================
 * 4. WlcsPointer implementation
 * ============================================================================ */

static void pointer_move_to(struct wlcs_oronix_server *srv, double gx, double gy) {
    uint32_t tms = now_ms();
    int hold_wid = 0, hold_pid = 0, locked = 0, confined = 0, btn_grab = 0;
    double hbx = 0.0, hby = 0.0;
    if (stage_query_ptr_hold(srv, &hold_wid, &hold_pid, &hbx, &hby,
                             &locked, &confined, &btn_grab)) {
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
                    &g_wl_jni_env, g_cls, (jint)hold_wid,
                    (jfloat)dx, (jfloat)dy, (jlong)now_us());
            }
            return;
        }
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, g_cls, (jint)hold_wid, (jint)hold_pid, 0,
            (jint)tms, (jfloat)(gx - hbx), (jfloat)(gy - hby), 0);

        /* Sync stage cursor back to clamped coordinates when pointer is confined. */
        double final_x = gx, final_y = gy;
        if (confined) {
            pthread_mutex_lock(&g_lock);
            struct wl_win *w = find_win(hold_wid);
            if (w && w->in_use && w->client_idx >= 0 && w->client_idx < MAX_CLIENTS) {
                struct wl_client *c = &g_clients[w->client_idx];
                if (c->in_use && !c->dead && c->ptr_pos_valid) {
                    final_x = hbx + (double)c->ptr_fx / 256.0;
                    final_y = hby + (double)c->ptr_fy / 256.0;
                }
            }
            pthread_mutex_unlock(&g_lock);
        }
        pthread_mutex_lock(&g_stage_lock);
        srv->ptr_x = final_x;
        srv->ptr_y = final_y;
        srv->ptr_pos_init = 1;
        pthread_mutex_unlock(&g_stage_lock);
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
    srv->cur_ptr_popup_id = got ? hit.popup_id : 0;
    pthread_mutex_unlock(&g_stage_lock);

    if (prev_wid > 0 && prev_wid != (got ? hit.win_id : 0)) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, g_cls, (jint)prev_wid, 0, 4 /* leave */,
            (jint)tms, 0.0f, 0.0f, 0);
    }
    if (got) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, g_cls, (jint)hit.win_id, (jint)hit.popup_id, 0 /* motion */,
            (jint)tms, (jfloat)hit.local_x, (jfloat)hit.local_y, 0);
    }
}

/* Re-evaluate stationary pointer hover after a window moves, resizes, or closes. */
static void pointer_sync_hover(struct wlcs_oronix_server *srv, double gx, double gy, int force_motion) {
    int hold_wid = 0, hold_pid = 0, locked = 0, confined = 0, btn_grab = 0;
    double hbx = 0.0, hby = 0.0;
    if (stage_query_ptr_hold(srv, &hold_wid, &hold_pid, &hbx, &hby,
                             &locked, &confined, &btn_grab)) {
        return;
    }

    struct wlcs_hit hit;
    int got = stage_hit_test(srv, gx, gy, &hit);
    int cur_wid = 0, cur_pid = 0;
    pthread_mutex_lock(&g_stage_lock);
    cur_wid = srv->cur_ptr_win_id;
    cur_pid = srv->cur_ptr_popup_id;
    pthread_mutex_unlock(&g_stage_lock);

    int new_wid = got ? hit.win_id : 0;
    int new_pid = got ? hit.popup_id : 0;
    if (new_wid != cur_wid || new_pid != cur_pid || (force_motion && got)) {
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

    int hold_wid = 0, hold_pid = 0, locked = 0, confined = 0, btn_grab = 0;
    double hbx = 0.0, hby = 0.0;
    if (stage_query_ptr_hold(srv, &hold_wid, &hold_pid, &hbx, &hby,
                             &locked, &confined, &btn_grab) && locked) {
        Java_today_honkai_oronix_WaylandServer_nativePointerRelative(
            &g_wl_jni_env, g_cls, (jint)hold_wid,
            (jfloat)ddx, (jfloat)ddy, (jlong)now_us());
        return;
    }

    double nx = ddx, ny = ddy;
    pthread_mutex_lock(&g_stage_lock);
    if (srv->ptr_pos_init) {
        nx = srv->ptr_x + ddx;
        ny = srv->ptr_y + ddy;
    }
    pthread_mutex_unlock(&g_stage_lock);
    pointer_move_to(srv, nx, ny);
}

static void wlcs_pointer_button_down(WlcsPointer *ptr, int button) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    struct wlcs_oronix_server *srv = p->srv;
    uint32_t tms = now_ms();

    double gx = 0.0, gy = 0.0;
    pthread_mutex_lock(&g_stage_lock);
    gx = srv->ptr_x;
    gy = srv->ptr_y;
    pthread_mutex_unlock(&g_stage_lock);

    int hold_wid = 0, hold_pid = 0, locked = 0, confined = 0, btn_grab = 0;
    double hbx = 0.0, hby = 0.0;
    if (stage_query_ptr_hold(srv, &hold_wid, &hold_pid, &hbx, &hby,
                             &locked, &confined, &btn_grab)) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, g_cls, (jint)hold_wid, (jint)hold_pid, 1 /* down */,
            (jint)tms, (jfloat)(gx - hbx), (jfloat)(gy - hby), (jint)button);
        return;
    }

    struct wlcs_hit hit;
    if (!stage_hit_test(srv, gx, gy, &hit)) return;

    int prev_wid = 0;
    pthread_mutex_lock(&g_stage_lock);
    prev_wid = srv->cur_ptr_win_id;
    srv->cur_ptr_win_id = hit.win_id;
    srv->cur_ptr_popup_id = hit.popup_id;
    pthread_mutex_unlock(&g_stage_lock);

    if (prev_wid > 0 && prev_wid != hit.win_id) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, g_cls, (jint)prev_wid, 0, 4 /* leave */,
            (jint)tms, 0.0f, 0.0f, 0);
    }
    stage_focus_win(srv, hit.win_id);
    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_wl_jni_env, g_cls, (jint)hit.win_id, (jint)hit.popup_id, 1 /* down */,
        (jint)tms, (jfloat)hit.local_x, (jfloat)hit.local_y, (jint)button);
}

static void wlcs_pointer_button_up(WlcsPointer *ptr, int button) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    struct wlcs_oronix_server *srv = p->srv;
    uint32_t tms = now_ms();

    double gx = 0.0, gy = 0.0;
    int cur_wid = 0, cur_pid = 0;
    pthread_mutex_lock(&g_stage_lock);
    gx = srv->ptr_x;
    gy = srv->ptr_y;
    cur_wid = srv->cur_ptr_win_id;
    cur_pid = srv->cur_ptr_popup_id;
    pthread_mutex_unlock(&g_stage_lock);

    int hold_wid = 0, hold_pid = 0, locked = 0, confined = 0, btn_grab = 0;
    double hbx = 0.0, hby = 0.0;
    if (stage_query_ptr_hold(srv, &hold_wid, &hold_pid, &hbx, &hby,
                             &locked, &confined, &btn_grab)) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, g_cls, (jint)hold_wid, (jint)hold_pid, 2 /* up */,
            (jint)tms, (jfloat)(gx - hbx), (jfloat)(gy - hby), (jint)button);
        /* If no buttons remain held and unconstrained, re-sync hover under current coords. */
        if (!locked && !confined &&
            !stage_query_ptr_hold(srv, &hold_wid, &hold_pid, &hbx, &hby,
                                  &locked, &confined, &btn_grab)) {
            struct wlcs_hit hit;
            int got = stage_hit_test(srv, gx, gy, &hit);
            if (!got || hit.win_id != cur_wid || hit.popup_id != cur_pid) {
                pointer_move_to(srv, gx, gy);
            }
        }
        return;
    }

    if (cur_wid > 0) {
        struct wlcs_hit hit;
        int got = stage_hit_test(srv, gx, gy, &hit);
        double lx = (got && hit.win_id == cur_wid) ? hit.local_x : 0.0;
        double ly = (got && hit.win_id == cur_wid) ? hit.local_y : 0.0;
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, g_cls, (jint)cur_wid, (jint)cur_pid, 2 /* up */,
            (jint)tms, (jfloat)lx, (jfloat)ly, (jint)button);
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
        t->active_popup_id = 0;
        return;
    }

    stage_focus_win(t->srv, hit.win_id);
    t->down = 1;
    t->active_win_id = hit.win_id;
    t->active_popup_id = hit.popup_id;
    t->origin_x = hit.base_x;
    t->origin_y = hit.base_y;

    uint32_t tms = now_ms();
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, g_cls, (jint)hit.win_id, (jint)hit.popup_id,
        0 /* down */, (jint)tms, (jint)t->touch_id,
        (jfloat)hit.local_x, (jfloat)hit.local_y);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, g_cls, (jint)hit.win_id, (jint)hit.popup_id,
        3 /* frame */, (jint)tms, 0, 0.0f, 0.0f);
}

static void wlcs_touch_move(WlcsTouch *touch, wl_fixed_t x, wl_fixed_t y) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (!t || !t->srv || !t->down || t->active_win_id <= 0) return;
    double lx = (double)x - t->origin_x;
    double ly = (double)y - t->origin_y;
    uint32_t tms = now_ms();
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, g_cls, (jint)t->active_win_id, (jint)t->active_popup_id,
        1 /* motion */, (jint)tms, (jint)t->touch_id, (jfloat)lx, (jfloat)ly);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, g_cls, (jint)t->active_win_id, (jint)t->active_popup_id,
        3 /* frame */, (jint)tms, 0, 0.0f, 0.0f);
}

static void wlcs_touch_up(WlcsTouch *touch) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (!t || !t->srv || !t->down || t->active_win_id <= 0) return;
    uint32_t tms = now_ms();
    int wid = t->active_win_id;
    int pid = t->active_popup_id;
    t->down = 0;
    t->active_win_id = 0;
    t->active_popup_id = 0;
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, g_cls, (jint)wid, (jint)pid,
        2 /* up */, (jint)tms, (jint)t->touch_id, 0.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, g_cls, (jint)wid, (jint)pid,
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
#ifdef WL_HOST_TEST
    g_wl_test_disable_clip_sync = 1;
#endif

    pthread_mutex_lock(&g_stage_lock);
    memset(srv->stage, 0, sizeof(srv->stage));
    memset(srv->pending_pos, 0, sizeof(srv->pending_pos));
    memset(srv->client_ids, 0, sizeof(srv->client_ids));
    srv->z_seq = 0;
    srv->focused_win_id = 0;
    srv->cur_ptr_win_id = 0;
    srv->cur_ptr_popup_id = 0;
    srv->ptr_x = 0.0;
    srv->ptr_y = 0.0;
    srv->ptr_pos_init = 0;
    srv->next_touch_id = 0;
    g_active_srv = srv;
    pthread_mutex_unlock(&g_stage_lock);

    uint32_t seq = __atomic_add_fetch(&g_sock_seq, 1U, __ATOMIC_RELAXED);
    snprintf(srv->sock_path, sizeof(srv->sock_path),
             "/tmp/ow-%ld-%u.sock", (long)getpid(), seq);

    jboolean ok = Java_today_honkai_oronix_WaylandServer_nativeStart(
        &g_wl_jni_env, k_fake_cls, (jstring)srv->sock_path,
        WLCS_STAGE_W, WLCS_STAGE_H, WLCS_STAGE_MM_W, WLCS_STAGE_MM_H,
        WLCS_STAGE_SCALE120, WLCS_STAGE_REFRESH_MHZ, NULL);
    srv->started = (ok == JNI_TRUE) ? 1 : 0;
}

static void wlcs_server_stop(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv) return;
    if (srv->started) {
        Java_today_honkai_oronix_WaylandServer_nativeStop(&g_wl_jni_env, k_fake_cls);
        srv->started = 0;
    }

    pthread_mutex_lock(&g_lock);
    g_next_win_id = 1;
    g_next_popup_id = 1;
    g_popup_order = 1;
    pthread_mutex_unlock(&g_lock);

    pthread_mutex_lock(&g_stage_lock);
    if (g_active_srv == srv) g_active_srv = NULL;
    memset(srv->stage, 0, sizeof(srv->stage));
    memset(srv->pending_pos, 0, sizeof(srv->pending_pos));
    memset(srv->client_ids, 0, sizeof(srv->client_ids));
    srv->focused_win_id = 0;
    srv->cur_ptr_win_id = 0;
    srv->cur_ptr_popup_id = 0;
    pthread_mutex_unlock(&g_stage_lock);

    wl_test_jni_reset();
    wl_test_gpu_reset();
}

static int wlcs_server_create_client_socket(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv || !srv->started) return -1;

    int sp[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sp) != 0) return -1;
    int fl = fcntl(sp[0], F_GETFL, 0);
    if (fl >= 0) (void)fcntl(sp[0], F_SETFL, fl | O_NONBLOCK);

    struct stat cst;
    int has_stat = (fstat(sp[1], &cst) == 0);

    int slot = -1;
    for (int attempt = 0; attempt < 50 && slot < 0; attempt++) {
        pthread_mutex_lock(&g_lock);
        for (int i = 0; i < MAX_CLIENTS; i++) {
            if (!g_clients[i].in_use) {
                slot = i;
                break;
            }
        }
        if (slot >= 0) {
            memset(&g_clients[slot], 0, sizeof(g_clients[slot]));
            g_clients[slot].in_use = 1;
            g_clients[slot].fd = sp[0];
            g_clients[slot].pid = getpid();
            g_clients[slot].is_box64 = 0;
            g_clients[slot].next_srv_id = WL_SERVER_ID_START;
            obj_set(&g_clients[slot], 1, OBJ_DISPLAY, 1, NULL, 0);

            pthread_mutex_lock(&g_stage_lock);
            srv->client_ids[slot].valid = has_stat ? 1 : 0;
            srv->client_ids[slot].dev = has_stat ? cst.st_dev : 0;
            srv->client_ids[slot].ino = has_stat ? cst.st_ino : 0;
            pthread_mutex_unlock(&g_stage_lock);

            wake_server();
        }
        pthread_mutex_unlock(&g_lock);
        if (slot < 0) {
            wake_server();
            usleep(2000);
        }
    }

    if (slot < 0) {
        close(sp[0]);
        close(sp[1]);
        return -1;
    }
    return sp[1];
}

static void wlcs_server_position_window_absolute(WlcsDisplayServer *server,
                                                 wl_display *client,
                                                 wl_surface *surface,
                                                 int x, int y) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv || !client || !surface) return;

    int fd = wl_display_get_fd(client);
    if (fd < 0) return;
    struct stat st;
    if (fstat(fd, &st) != 0) return;
    uint32_t sid = wl_proxy_get_id((struct wl_proxy *)surface);
    if (sid == 0) return;

    int moved_wid = 0;
    int ptr_sync = 0;
    double px = 0.0, py = 0.0;
    pthread_mutex_lock(&g_lock);
    pthread_mutex_lock(&g_stage_lock);
    int cidx = stage_find_client_by_stat_locked(srv, st.st_dev, st.st_ino);
    if (cidx >= 0 && g_clients[cidx].in_use && !g_clients[cidx].dead) {
        struct wl_win *found = NULL;
        for (int i = 0; i < MAX_WINS; i++) {
            if (g_wins[i].in_use &&
                g_wins[i].client_idx == cidx &&
                g_wins[i].surf_id == sid) {
                found = &g_wins[i];
                break;
            }
        }
        if (found) {
            moved_wid = found->win_id;
            int32_t lw = 0, lh = 0;
            struct wl_surf *s = surf_get(&g_clients[cidx], sid);
            if (s) surf_log_size(s, &lw, &lh);
            found->desk_x = (int32_t)x;
            found->desk_y = (int32_t)y;
            if (lw > 0 && lh > 0) {
                found->desk_w = lw;
                found->desk_h = lh;
            }
            struct wlcs_stage_win *sw = stage_ensure_win_locked(srv, found->win_id, cidx, sid);
            if (sw) {
                sw->x = (int32_t)x;
                sw->y = (int32_t)y;
                if (lw > 0 && lh > 0) {
                    sw->w = lw;
                    sw->h = lh;
                }
            }
        } else {
            stage_store_pending_pos_locked(srv, cidx, sid, (int32_t)x, (int32_t)y);
        }
    }
    if (moved_wid > 0 && srv->ptr_pos_init) {
        ptr_sync = 1;
        px = srv->ptr_x;
        py = srv->ptr_y;
    }
    pthread_mutex_unlock(&g_stage_lock);
    pthread_mutex_unlock(&g_lock);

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
