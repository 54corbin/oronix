#include "wlbridge_priv.h"

/* Zero-heap multi-rectangle wl_region operations (exact up to WL_MAX_REGION_RECTS,
 * conservative bounding-box fallback on overflow):
 * exact_rect == 1 holds ONLY when the region is provably the exact single filled rectangle
 * [x, x+w) x [y, y+h) (zero false positives for wl_surface.set_opaque_region). */
static void wl_region_coalesce_rects(struct wl_rect *rects, int *n_inout) {
    int n = *n_inout;
    int changed = 1;
    while (changed && n > 1) {
        changed = 0;
        for (int i = 0; i < n && !changed; i++) {
            int64_t ix1 = rects[i].x, iy1 = rects[i].y;
            int64_t ix2 = ix1 + rects[i].w, iy2 = iy1 + rects[i].h;
            for (int j = i + 1; j < n; j++) {
                int64_t jx1 = rects[j].x, jy1 = rects[j].y;
                int64_t jx2 = jx1 + rects[j].w, jy2 = jy1 + rects[j].h;
                if (ix1 <= jx1 && iy1 <= jy1 && ix2 >= jx2 && iy2 >= jy2) {
                    rects[j] = rects[--n];
                    changed = 1;
                    break;
                }
                if (jx1 <= ix1 && jy1 <= iy1 && jx2 >= ix2 && jy2 >= iy2) {
                    rects[i] = rects[--n];
                    changed = 1;
                    break;
                }
                if (iy1 == jy1 && iy2 == jy2 && ix1 <= jx2 && jx1 <= ix2) {
                    int64_t nx1 = ix1 < jx1 ? ix1 : jx1;
                    int64_t nx2 = ix2 > jx2 ? ix2 : jx2;
                    if (nx2 - nx1 <= INT32_MAX) {
                        rects[i].x = (int32_t)nx1;
                        rects[i].w = (int32_t)(nx2 - nx1);
                        rects[j] = rects[--n];
                        changed = 1;
                        break;
                    }
                }
                if (ix1 == jx1 && ix2 == jx2 && iy1 <= jy2 && jy1 <= iy2) {
                    int64_t ny1 = iy1 < jy1 ? iy1 : jy1;
                    int64_t ny2 = iy2 > jy2 ? iy2 : jy2;
                    if (ny2 - ny1 <= INT32_MAX) {
                        rects[i].y = (int32_t)ny1;
                        rects[i].h = (int32_t)(ny2 - ny1);
                        rects[j] = rects[--n];
                        changed = 1;
                        break;
                    }
                }
            }
        }
    }
    *n_inout = n;
}

static void wl_region_recompute_bbox(struct wl_region *reg) {
    if (!reg || reg->overflow) return;
    if (reg->nrects <= 0) {
        reg->empty = 1;
        reg->exact_rect = 0;
        reg->nrects = 0;
        reg->x = reg->y = reg->w = reg->h = 0;
        return;
    }
    int64_t min_x = reg->rects[0].x;
    int64_t min_y = reg->rects[0].y;
    int64_t max_x = min_x + reg->rects[0].w;
    int64_t max_y = min_y + reg->rects[0].h;
    for (int i = 1; i < reg->nrects; i++) {
        int64_t rx1 = reg->rects[i].x, ry1 = reg->rects[i].y;
        int64_t rx2 = rx1 + reg->rects[i].w, ry2 = ry1 + reg->rects[i].h;
        if (rx1 < min_x) min_x = rx1;
        if (ry1 < min_y) min_y = ry1;
        if (rx2 > max_x) max_x = rx2;
        if (ry2 > max_y) max_y = ry2;
    }
    reg->x = min_x;
    reg->y = min_y;
    reg->w = max_x - min_x;
    reg->h = max_y - min_y;
    reg->empty = 0;
    reg->exact_rect = (reg->nrects == 1) ? 1 : 0;
}

static void wl_region_add(struct wl_region *reg, int32_t x, int32_t y, int32_t w, int32_t h) {
    if (!reg || w <= 0 || h <= 0) return;
    int64_t bx1 = x, by1 = y;
    int64_t bx2 = bx1 + (int64_t)w, by2 = by1 + (int64_t)h;
    if (reg->empty ||
        (bx1 <= reg->x && by1 <= reg->y && bx2 >= reg->x + reg->w && by2 >= reg->y + reg->h)) {
        /* Empty or new rect covers entire existing bbox -> union is exactly B */
        reg->rects[0] = (struct wl_rect){ x, y, w, h };
        reg->nrects = 1;
        reg->overflow = 0;
        reg->x = bx1; reg->y = by1; reg->w = (int64_t)w; reg->h = (int64_t)h;
        reg->empty = 0;
        reg->exact_rect = 1;
        return;
    }
    if (reg->overflow) {
        int64_t nx1 = reg->x < bx1 ? reg->x : bx1;
        int64_t ny1 = reg->y < by1 ? reg->y : by1;
        int64_t nx2 = (reg->x + reg->w) > bx2 ? (reg->x + reg->w) : bx2;
        int64_t ny2 = (reg->y + reg->h) > by2 ? (reg->y + reg->h) : by2;
        reg->x = nx1; reg->y = ny1;
        reg->w = nx2 - nx1; reg->h = ny2 - ny1;
        reg->exact_rect = 0;
        return;
    }
    /* Fast skip if an existing rect already subsumes B */
    for (int i = 0; i < reg->nrects; i++) {
        int64_t rx1 = reg->rects[i].x, ry1 = reg->rects[i].y;
        int64_t rx2 = rx1 + reg->rects[i].w, ry2 = ry1 + reg->rects[i].h;
        if (rx1 <= bx1 && ry1 <= by1 && rx2 >= bx2 && ry2 >= by2) return;
    }
    struct wl_rect tmp[WL_MAX_REGION_RECTS + 1];
    int ntmp = reg->nrects;
    if (ntmp > WL_MAX_REGION_RECTS) ntmp = WL_MAX_REGION_RECTS;
    memcpy(tmp, reg->rects, (size_t)ntmp * sizeof(struct wl_rect));
    tmp[ntmp++] = (struct wl_rect){ x, y, w, h };
    wl_region_coalesce_rects(tmp, &ntmp);
    if (ntmp <= WL_MAX_REGION_RECTS) {
        memcpy(reg->rects, tmp, (size_t)ntmp * sizeof(struct wl_rect));
        reg->nrects = ntmp;
        reg->overflow = 0;
        wl_region_recompute_bbox(reg);
    } else {
        int64_t nx1 = reg->x < bx1 ? reg->x : bx1;
        int64_t ny1 = reg->y < by1 ? reg->y : by1;
        int64_t nx2 = (reg->x + reg->w) > bx2 ? (reg->x + reg->w) : bx2;
        int64_t ny2 = (reg->y + reg->h) > by2 ? (reg->y + reg->h) : by2;
        reg->x = nx1; reg->y = ny1;
        reg->w = nx2 - nx1; reg->h = ny2 - ny1;
        reg->nrects = 0;
        reg->overflow = 1;
        reg->empty = 0;
        reg->exact_rect = 0;
    }
}

static void wl_region_push_piece(struct wl_rect *tmp, int *ntmp, int cap,
                                 int64_t x1, int64_t y1, int64_t x2, int64_t y2) {
    if (x2 <= x1 || y2 <= y1 || *ntmp >= cap) return;
    if (x1 < INT32_MIN || x1 > INT32_MAX || y1 < INT32_MIN || y1 > INT32_MAX) return;
    int64_t pw = x2 - x1, ph = y2 - y1;
    if (pw <= 0 || ph <= 0) return;
    if (pw > INT32_MAX) pw = INT32_MAX;
    if (ph > INT32_MAX) ph = INT32_MAX;
    tmp[(*ntmp)++] = (struct wl_rect){ (int32_t)x1, (int32_t)y1, (int32_t)pw, (int32_t)ph };
}

static void wl_region_subtract(struct wl_region *reg, int32_t x, int32_t y, int32_t w, int32_t h) {
    if (!reg || reg->empty || w <= 0 || h <= 0) return;
    int64_t ax1 = reg->x, ay1 = reg->y;
    int64_t ax2 = ax1 + reg->w, ay2 = ay1 + reg->h;
    int64_t bx1 = x, by1 = y;
    int64_t bx2 = bx1 + (int64_t)w, by2 = by1 + (int64_t)h;
    if (bx2 <= ax1 || bx1 >= ax2 || by2 <= ay1 || by1 >= ay2) {
        return; /* Disjoint from bbox */
    }
    if (bx1 <= ax1 && by1 <= ay1 && bx2 >= ax2 && by2 >= ay2) {
        memset(reg, 0, sizeof(*reg));
        reg->empty = 1;
        return;
    }
    if (reg->overflow) {
        if (by1 <= ay1 && by2 >= ay2) {
            if (bx1 <= ax1 && bx2 < ax2) {
                reg->x = bx2; reg->w = ax2 - bx2;
            } else if (bx1 > ax1 && bx2 >= ax2) {
                reg->w = bx1 - ax1;
            }
        } else if (bx1 <= ax1 && bx2 >= ax2) {
            if (by1 <= ay1 && by2 < ay2) {
                reg->y = by2; reg->h = ay2 - by2;
            } else if (by1 > ay1 && by2 >= ay2) {
                reg->h = by1 - ay1;
            }
        }
        reg->exact_rect = 0;
        return;
    }
    struct wl_rect tmp[WL_MAX_REGION_RECTS * 4];
    int ntmp = 0;
    const int cap = WL_MAX_REGION_RECTS * 4;
    for (int i = 0; i < reg->nrects; i++) {
        int64_t rx1 = reg->rects[i].x, ry1 = reg->rects[i].y;
        int64_t rx2 = rx1 + reg->rects[i].w, ry2 = ry1 + reg->rects[i].h;
        if (bx2 <= rx1 || bx1 >= rx2 || by2 <= ry1 || by1 >= ry2) {
            if (ntmp < cap) tmp[ntmp++] = reg->rects[i];
            continue;
        }
        int64_t ix1 = rx1 > bx1 ? rx1 : bx1;
        int64_t iy1 = ry1 > by1 ? ry1 : by1;
        int64_t ix2 = rx2 < bx2 ? rx2 : bx2;
        int64_t iy2 = ry2 < by2 ? ry2 : by2;
        /* Exact 4-way split of R \ (R ∩ B): top, bottom, left, right strips */
        wl_region_push_piece(tmp, &ntmp, cap, rx1, ry1, rx2, iy1);
        wl_region_push_piece(tmp, &ntmp, cap, rx1, iy2, rx2, ry2);
        wl_region_push_piece(tmp, &ntmp, cap, rx1, iy1, ix1, iy2);
        wl_region_push_piece(tmp, &ntmp, cap, ix2, iy1, rx2, iy2);
    }
    wl_region_coalesce_rects(tmp, &ntmp);
    if (ntmp == 0) {
        memset(reg, 0, sizeof(*reg));
        reg->empty = 1;
        return;
    }
    if (ntmp <= WL_MAX_REGION_RECTS) {
        memcpy(reg->rects, tmp, (size_t)ntmp * sizeof(struct wl_rect));
        reg->nrects = ntmp;
        reg->overflow = 0;
        wl_region_recompute_bbox(reg);
    } else {
        int64_t min_x = tmp[0].x, min_y = tmp[0].y;
        int64_t max_x = min_x + tmp[0].w, max_y = min_y + tmp[0].h;
        for (int i = 1; i < ntmp; i++) {
            int64_t rx1 = tmp[i].x, ry1 = tmp[i].y;
            int64_t rx2 = rx1 + tmp[i].w, ry2 = ry1 + tmp[i].h;
            if (rx1 < min_x) min_x = rx1;
            if (ry1 < min_y) min_y = ry1;
            if (rx2 > max_x) max_x = rx2;
            if (ry2 > max_y) max_y = ry2;
        }
        reg->x = min_x; reg->y = min_y;
        reg->w = max_x - min_x; reg->h = max_y - min_y;
        reg->nrects = 0;
        reg->overflow = 1;
        reg->empty = 0;
        reg->exact_rect = 0;
    }
}

void dispatch_msg(int cidx, uint32_t oid, uint16_t op, const uint8_t *payload, size_t plen) {
    struct wl_client *c = &g_clients[cidx];
    struct rd r = { payload, 0, plen, 1 };

    if (oid >= WL_SERVER_ID_START) {
        dispatch_srv_obj(cidx, c, oid, op, &r);
        return;
    }

    struct wl_obj *o = obj_get(c, oid);
    if (!o) {
        send_error(c, 1, 0, "invalid object");
        return;
    }

    switch (o->type) {
    case OBJ_DISPLAY:
        if (op == 0) { /* sync(new_id cb) */
            uint32_t cb = rd_u32(&r);
            if (r.ok && cb) send_callback_done(c, cb, next_serial());
        } else if (op == 1) { /* get_registry(new_id reg) */
            uint32_t reg = rd_u32(&r);
            if (!r.ok || !obj_set(c, reg, OBJ_REGISTRY, 1, NULL, 0)) return;
            static const struct { uint32_t id; const char *name; uint32_t ver; } globs[] = {
                { G_COMPOSITOR, "wl_compositor", 6 },
                { G_SHM,        "wl_shm", 1 },
                { G_XDG_BASE,   "xdg_wm_base", 3 },
                { G_SEAT,       "wl_seat", 5 },
                { G_OUTPUT,     "wl_output", 4 },
                { G_DECO_MGR,   "zxdg_decoration_manager_v1", 1 },
                { G_SUBCOMP,    "wl_subcompositor", 1 },
                { G_DATA_MGR,   "wl_data_device_manager", 3 },
                { G_DATA_CTRL,  "ext_data_control_manager_v1", 1 },
                { G_WLR_DATA_CTRL, "zwlr_data_control_manager_v1", 2 },
                { G_PRIM_SEL,   "zwp_primary_selection_device_manager_v1", 1 },
                { G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1 },
                { G_VIEWPORTER, "wp_viewporter", 1 },
                { G_TEXT_INPUT, "zwp_text_input_manager_v3", 1 },
                { G_ACTIVATION, "xdg_activation_v1", 1 },
                { G_TABLET_MGR, "zwp_tablet_manager_v2", 1 },
                { G_REL_PTR,    "zwp_relative_pointer_manager_v1", 1 },
                { G_PTR_CONSTR, "zwp_pointer_constraints_v1", 1 },
                { G_XDG_DIALOG, "xdg_wm_dialog_v1", 1 },
                { G_PTR_GESTURES, "zwp_pointer_gestures_v1", 3 },
                { G_PRESENTATION, "wp_presentation", 1 },
            };
            for (size_t i = 0; i < sizeof(globs) / sizeof(globs[0]); i++) {
                /* Omit data-control globals unless explicitly enabled (default off to prevent
                 * unfocused background cross-instance clipboard snooping). Box64 0.4.4 also omits
                 * zwlr/ext data-control listeners so Wine falls back safely to wl_data_device_manager. */
                if ((globs[i].id == G_WLR_DATA_CTRL || globs[i].id == G_DATA_CTRL) &&
                    (!g_allow_data_control || c->is_box64)) {
                    continue;
                }
                if (globs[i].id == G_PRIM_SEL && c->is_box64) {
                    continue;
                }
                struct msg_buf m = {.n = 0};
                mb_u32(&m, globs[i].id); mb_str(&m, globs[i].name); mb_u32(&m, globs[i].ver);
                wl_send_raw(c, reg, 0, m.b, m.n, -1);
            }
            if (wlgpu_available()) {
                struct msg_buf m = {.n = 0};
                mb_u32(&m, G_DMABUF); mb_str(&m, "zwp_linux_dmabuf_v1"); mb_u32(&m, 3);
                wl_send_raw(c, reg, 0, m.b, m.n, -1);
            }
        }
        break;

    case OBJ_REGISTRY:
        if (op == 0) { /* bind(name, iface_str, ver, new_id) */
            uint32_t name = rd_u32(&r);
            (void)rd_str(&r);
            uint32_t ver = rd_u32(&r);
            uint32_t nid = rd_u32(&r);
            if (!r.ok) return;
            uint8_t v = ver > 255 ? 255 : (uint8_t)ver;
            if (name == G_COMPOSITOR) {
                obj_set(c, nid, OBJ_COMPOSITOR, v > 6 ? 6 : v, NULL, 0);
            } else if (name == G_SHM) {
                if (obj_set(c, nid, OBJ_SHM, v, NULL, 0)) {
                    uint32_t f0 = 0, f1 = 1; /* ARGB8888, XRGB8888 */
                    wl_send_raw(c, nid, 0, &f0, 4, -1);
                    wl_send_raw(c, nid, 0, &f1, 4, -1);
                }
            } else if (name == G_XDG_BASE) {
                obj_set(c, nid, OBJ_XDG_BASE, v > 3 ? 3 : v, NULL, 0);
            } else if (name == G_SEAT) {
                if (obj_set(c, nid, OBJ_SEAT, v, NULL, 0)) {
                    uint32_t caps = 1 | 2 | 4; /* pointer | keyboard | touch */
                    wl_send_raw(c, nid, 0, &caps, 4, -1);
                    if (v >= 2) {
                        struct msg_buf m = {.n = 0};
                        mb_str(&m, "seat0");
                        wl_send_raw(c, nid, 1, m.b, m.n, -1);
                    }
                }
            } else if (name == G_OUTPUT) {
                uint8_t ov = v > 4 ? 4 : v;
                if (obj_set(c, nid, OBJ_OUTPUT, ov, NULL, 0)) {
                    if (c->primary_output_id == 0) c->primary_output_id = nid;
                    send_output_info(c, nid, ov);
                }
            } else if (name == G_DECO_MGR) {
                obj_set(c, nid, OBJ_DECO_MGR, v, NULL, 0);
            } else if (name == G_SUBCOMP) {
                obj_set(c, nid, OBJ_SUBCOMP, v, NULL, 0);
            } else if (name == G_DATA_MGR) {
                obj_set(c, nid, OBJ_DATA_MGR, v, NULL, 0);
            } else if (name == G_DATA_CTRL) {
                if (!g_allow_data_control || c->is_box64) {
                    send_error(c, 1, 0, "data_control disabled");
                    return;
                }
                obj_set(c, nid, OBJ_DATA_MGR, v > 1 ? 1 : v, NULL, 1);
            } else if (name == G_WLR_DATA_CTRL) {
                if (!g_allow_data_control || c->is_box64) {
                    send_error(c, 1, 0, "data_control disabled");
                    return;
                }
                obj_set(c, nid, OBJ_DATA_MGR, v > 2 ? 2 : v, NULL, 2);
            } else if (name == G_PRIM_SEL) {
                if (c->is_box64) {
                    send_error(c, 1, 0, "primary_selection disabled");
                    return;
                }
                obj_set(c, nid, OBJ_PRIM_MGR, v > 1 ? 1 : v, NULL, 0);
            } else if (name == G_DMABUF && wlgpu_available()) {
                if (obj_set(c, nid, OBJ_DMABUF, v, NULL, 0)) {
                    static const uint32_t fmts[] = { 0x34325258U, 0x34325241U, 0x34324258U, 0x34324241U };
                    int ubwc = wlgpu_has_ubwc();
                    for (size_t i = 0; i < sizeof(fmts) / sizeof(fmts[0]); i++) {
                        wl_send_raw(c, nid, 0, &fmts[i], 4, -1); /* format */
                        if (v >= 3) {
                            if (ubwc) {
                                struct msg_buf um = {.n = 0};
                                mb_u32(&um, fmts[i]);
                                mb_u32(&um, (uint32_t)(WLGPU_MOD_QCOM_COMPRESSED >> 32));
                                mb_u32(&um, (uint32_t)WLGPU_MOD_QCOM_COMPRESSED);
                                wl_send_raw(c, nid, 1, um.b, um.n, -1);
                            }
                            struct msg_buf mm = {.n = 0};
                            mb_u32(&mm, fmts[i]); mb_u32(&mm, 0); mb_u32(&mm, 0); /* LINEAR */
                            wl_send_raw(c, nid, 1, mm.b, mm.n, -1);
                        }
                    }
                }
            } else if (name == G_FRAC_SCALE) {
                obj_set(c, nid, OBJ_FRAC_SCALE_MGR, v, NULL, 0);
            } else if (name == G_VIEWPORTER) {
                obj_set(c, nid, OBJ_VIEWPORTER, v, NULL, 0);
            } else if (name == G_TEXT_INPUT) {
                obj_set(c, nid, OBJ_TEXT_INPUT_MGR, v, NULL, 0);
            } else if (name == G_ACTIVATION) {
                obj_set(c, nid, OBJ_ACTIVATION, v > 1 ? 1 : v, NULL, 0);
            } else if (name == G_TABLET_MGR) {
                obj_set(c, nid, OBJ_TABLET_MGR, v > 1 ? 1 : v, NULL, 0);
            } else if (name == G_REL_PTR) {
                obj_set(c, nid, OBJ_REL_PTR_MGR, v > 1 ? 1 : v, NULL, 0);
            } else if (name == G_PTR_CONSTR) {
                obj_set(c, nid, OBJ_PTR_CONSTR, v > 1 ? 1 : v, NULL, 0);
            } else if (name == G_XDG_DIALOG) {
                if (obj_set(c, nid, OBJ_XDG_DIALOG_MGR, v > 1 ? 1 : v, NULL, 0)) {
                    c->has_xdg_dialog_mgr = 1;
                }
            } else if (name == G_PTR_GESTURES) {
                obj_set(c, nid, OBJ_PTR_GESTURE_MGR, v > 3 ? 3 : v, NULL, 0);
            } else if (name == G_PRESENTATION) {
                if (obj_set(c, nid, OBJ_PRESENTATION, 1, NULL, 0)) {
                    uint32_t clk = (uint32_t)CLOCK_MONOTONIC;
                    wl_send_raw(c, nid, 0, &clk, 4, -1); /* wp_presentation.clock_id */
                }
            }
        }
        break;

    case OBJ_COMPOSITOR:
        if (op == 0) { /* create_surface */
            uint32_t sid = rd_u32(&r);
            if (!r.ok) return;
            struct wl_surf *s = calloc(1, sizeof(*s));
            if (!s) { send_error(c, 1, 2, "oom"); return; }
            s->id = sid; s->win_idx = -1; s->popup_idx = -1; s->scale = 1;
            s->c_opaque_reg.empty = 1;
            if (!obj_set(c, sid, OBJ_SURFACE, o->ver, s, 0)) free(s);
        } else if (op == 1) { /* create_region */
            uint32_t rid = rd_u32(&r);
            if (!r.ok) return;
            struct wl_region *reg = calloc(1, sizeof(*reg));
            if (!reg) { send_error(c, 1, 2, "oom"); return; }
            reg->empty = 1;
            reg->exact_rect = 0;
            if (!obj_set(c, rid, OBJ_REGION, 1, reg, 0)) free(reg);
        }
        break;

    case OBJ_REGION: {
        struct wl_region *reg = (struct wl_region *)o->ptr;
        if (op == 0) {
            free(reg);
            obj_del(c, oid, 1);
        } else if (op == 1 && reg) { /* add(x,y,w,h) */
            int32_t x = rd_i32(&r), y = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r);
            if (r.ok) wl_region_add(reg, x, y, w, h);
        } else if (op == 2 && reg && !reg->empty) { /* subtract(x,y,w,h) */
            int32_t x = rd_i32(&r), y = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r);
            if (r.ok) wl_region_subtract(reg, x, y, w, h);
        }
        break;
    }

    case OBJ_SHM:
        if (op == 0) { /* create_pool(id, fd, size) */
            uint32_t pid = rd_u32(&r);
            int32_t sz = rd_i32(&r);
            int fd = pop_in_fd(c);
            if (!r.ok || sz <= 0) {
                if (fd >= 0) close(fd);
                send_error(c, oid, WL_SHM_ERROR_INVALID_STRIDE, "invalid shm pool");
                return;
            }
            if (fd < 0) {
                send_error(c, oid, WL_SHM_ERROR_INVALID_FD, "invalid shm fd");
                return;
            }
            uint8_t *data = mmap(NULL, (size_t)sz, PROT_READ, MAP_SHARED, fd, 0);
            if (data == MAP_FAILED) {
                close(fd);
                send_error(c, oid, WL_SHM_ERROR_INVALID_FD, "mmap shm pool failed");
                return;
            }
            struct shm_map *map = shm_map_new(data, (size_t)sz);
            if (!map) { munmap(data, (size_t)sz); close(fd); send_error(c, 1, 2, "oom"); return; }
            struct shm_pool *p = calloc(1, sizeof(*p));
            if (!p) { shm_map_unref(map); close(fd); send_error(c, 1, 2, "oom"); return; }
            p->refs = 1; p->fd = fd; p->map = map;
            if (!obj_set(c, pid, OBJ_SHM_POOL, 1, p, 0)) pool_unref(p);
        } else if (op == 1) {
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_SHM_POOL: {
        struct shm_pool *p = (struct shm_pool *)o->ptr;
        if (op == 0) { /* create_buffer(id, off, w, h, stride, fmt) */
            uint32_t bid = rd_u32(&r);
            int32_t off = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r), st = rd_i32(&r);
            uint32_t fmt = rd_u32(&r);
            size_t psz = (p && p->map) ? p->map->size : 0;
            if (!r.ok || !p || !p->map) {
                send_error(c, oid, WL_SHM_ERROR_INVALID_STRIDE, "invalid shm buffer");
                return;
            }
            if (fmt != 0 && fmt != 1) {
                send_error(c, oid, WL_SHM_ERROR_INVALID_FORMAT, "invalid shm format");
                return;
            }
            if (off < 0 || w <= 0 || h <= 0 || st <= 0 ||
                (uint64_t)st < (uint64_t)w * 4ULL ||
                (uint64_t)st > (uint64_t)psz / (uint64_t)h ||
                (uint64_t)off > (uint64_t)psz - (uint64_t)st * (uint64_t)h) {
                send_error(c, oid, WL_SHM_ERROR_INVALID_STRIDE, "invalid shm buffer");
                return;
            }
            struct shm_buf *b = calloc(1, sizeof(*b));
            if (!b) { send_error(c, 1, 2, "oom"); return; }
            b->refs = 1; b->pool = p; p->refs++;
            b->offset = (uint32_t)off; b->w = (uint32_t)w; b->h = (uint32_t)h;
            b->stride = (uint32_t)st; b->format = fmt;
            if (!obj_set(c, bid, OBJ_BUFFER, 1, b, 0)) buf_unref(b);
        } else if (op == 1) { /* destroy */
            pool_unref(p);
            obj_del(c, oid, 1);
        } else if (op == 2) { /* resize(size) */
            int32_t nsz = rd_i32(&r);
            size_t cur_sz = (p && p->map) ? p->map->size : 0;
            if (!r.ok || !p || !p->map || nsz <= 0 || (uint64_t)nsz < (uint64_t)cur_sz) {
                send_error(c, oid, WL_SHM_ERROR_INVALID_STRIDE, "invalid pool resize");
                return;
            }
            if ((uint64_t)nsz > (uint64_t)cur_sz) {
                uint8_t *nd = mmap(NULL, (size_t)nsz, PROT_READ, MAP_SHARED, p->fd, 0);
                if (nd == MAP_FAILED) {
                    send_error(c, oid, WL_SHM_ERROR_INVALID_FD, "remap failed");
                    return;
                }
                struct shm_map *nm = shm_map_new(nd, (size_t)nsz);
                if (!nm) { munmap(nd, (size_t)nsz); send_error(c, 1, 2, "oom"); return; }
                struct shm_map *old = p->map;
                p->map = nm;
                shm_map_unref(old);
            }
        }
        break;
    }

    case OBJ_BUFFER:
        if (op == 0) {
            buf_unref((struct shm_buf *)o->ptr);
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_SURFACE:
        dispatch_surface(cidx, c, oid, o, op, &r);
        break;

    case OBJ_XDG_BASE:
    case OBJ_XDG_POS:
    case OBJ_XDG_SURFACE:
    case OBJ_XDG_POPUP:
    case OBJ_XDG_TOPLEVEL:
    case OBJ_XDG_DIALOG_MGR:
    case OBJ_XDG_DIALOG:
    case OBJ_DECO_MGR:
    case OBJ_DECO:
        dispatch_xdg(cidx, c, oid, o, op, &r);
        break;

    case OBJ_SEAT:
        if (op == 0) { /* get_pointer */
            uint32_t pid = rd_u32(&r);
            if (r.ok) obj_set(c, pid, OBJ_POINTER, o->ver, NULL, 0);
        } else if (op == 1) { /* get_keyboard */
            uint32_t kid = rd_u32(&r);
            if (r.ok && obj_set(c, kid, OBJ_KEYBOARD, o->ver, NULL, 0)) {
                if (g_keymap_fd >= 0) {
                    struct msg_buf km = {.n = 0};
                    mb_u32(&km, 1); /* xkb_v1 */
                    mb_u32(&km, (uint32_t)MIN_XKB_KEYMAP_SIZE);
                    wl_send_raw(c, kid, 0, km.b, km.n, g_keymap_fd);
                }
                if (o->ver >= 4) {
                    struct msg_buf rm = {.n = 0};
                    mb_i32(&rm, 25); mb_i32(&rm, 400);
                    wl_send_raw(c, kid, 5, rm.b, rm.n, -1);
                }
            }
        } else if (op == 2) { /* get_touch */
            uint32_t tid = rd_u32(&r);
            if (r.ok) obj_set(c, tid, OBJ_TOUCH, o->ver, NULL, 0);
        } else if (op == 3) {
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_POINTER:
        if (op == 0) { /* set_cursor(serial, surface?, hotspot_x, hotspot_y) */
            uint32_t serial = rd_u32(&r);
            uint32_t sid = rd_u32(&r);
            int32_t hx = rd_i32(&r);
            int32_t hy = rd_i32(&r);
            if (!r.ok) return;
            cursor_set_surface_locked(c, oid, c->focused_ptr_surf != 0, c->ptr_enter_serial,
                                      serial, sid, hx, hy,
                                      &c->cursor_surf_id, &c->cursor_hx, &c->cursor_hy, &c->cursor_mode);
        } else if (op == 1) {
            ptr_on_pointer_release(c, oid);
            obj_del(c, oid, 1);
        }
        break;
    case OBJ_KEYBOARD:
        if (op == 0) obj_del(c, oid, 1);
        break;
    case OBJ_TOUCH:
        if (op == 0) obj_del(c, oid, 1);
        break;
    case OBJ_OUTPUT:
        if (op == 0) {
            if (oid == c->primary_output_id) c->primary_output_id = 0;
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_SUBCOMP:
    case OBJ_SUBSURFACE:
        dispatch_subcomp(cidx, c, oid, o, op, &r);
        break;

    case OBJ_DATA_MGR:
    case OBJ_DATA_DEV:
    case OBJ_DATA_SRC:
    case OBJ_PRIM_MGR:
    case OBJ_PRIM_DEV:
    case OBJ_PRIM_SRC:
        dispatch_data_device(cidx, c, oid, o, op, &r);
        break;

    case OBJ_DMABUF:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* create_params */
            uint32_t pid = rd_u32(&r);
            if (!r.ok || !pid) break;
            struct dmabuf_params *dp = calloc(1, sizeof(*dp));
            if (!dp) { send_error(c, 1, 2, "oom"); return; }
            dp->fd = -1;
            if (!obj_set(c, pid, OBJ_DMABUF_PARAMS, o->ver, dp, 0)) free(dp);
        }
        break;
    case OBJ_DMABUF_PARAMS: {
        struct dmabuf_params *dp = (struct dmabuf_params *)o->ptr;
        if (op == 0) { /* destroy */
            if (dp) { if (dp->fd >= 0) close(dp->fd); free(dp); }
            obj_del(c, oid, 1);
        } else if (op == 1) { /* add(fd, plane_idx, offset, stride, mod_hi, mod_lo) */
            int fd = pop_in_fd(c);
            uint32_t plane = rd_u32(&r), off = rd_u32(&r), st = rd_u32(&r);
            uint32_t mhi = rd_u32(&r), mlo = rd_u32(&r);
            if (!r.ok || !dp || fd < 0 || plane != 0 || dp->fd >= 0) {
                if (fd >= 0) close(fd);
                if (dp) dp->bad = 1;
                break;
            }
            dp->fd = fd; dp->offset = off; dp->stride = st;
            dp->modifier = ((uint64_t)mhi << 32) | mlo;
        } else if (op == 2) { /* create (v1 async server-allocated id) - shortcut: reject, clients on v3 use create_immed */
            if (dp && dp->fd >= 0) { close(dp->fd); dp->fd = -1; }
            wl_send_raw(c, oid, 1, NULL, 0, -1); /* failed */
        } else if (op == 3) { /* create_immed(buffer_id, w, h, format, flags) */
            uint32_t bid = rd_u32(&r);
            int32_t w = rd_i32(&r), h = rd_i32(&r);
            uint32_t fmt = rd_u32(&r);
            (void)rd_u32(&r); /* flags */
            if (!r.ok || !dp || dp->bad || dp->fd < 0 || w <= 0 || h <= 0) {
                if (dp && dp->fd >= 0) { close(dp->fd); dp->fd = -1; }
                send_error(c, oid, 2, "invalid dmabuf params");
                return;
            }
            int fd = dp->fd; dp->fd = -1;
            uint32_t off = dp->offset, st = dp->stride;
            uint64_t mod = dp->modifier;
            pthread_mutex_unlock(&g_lock);
            struct wlgpu_buf *gb = wlgpu_import_dmabuf(fd, (uint32_t)w, (uint32_t)h,
                                                       off, st, fmt, mod);
            pthread_mutex_lock(&g_lock);
            /* g_lock was dropped across wlgpu_import_dmabuf; o and dp are potentially stale. */
            o = NULL;
            dp = NULL;
            c = &g_clients[cidx];
            if (!c->in_use || c->dead) {
                if (gb) defer_free_gpu_buf(gb);
                return;
            }
            struct wl_obj *po = obj_get(c, oid);
            if (!po || po->type != OBJ_DMABUF_PARAMS) {
                if (gb) defer_free_gpu_buf(gb);
                return;
            }
            if (!gb) { send_error(c, oid, 3, "dmabuf import failed"); return; }
            struct shm_buf *b = calloc(1, sizeof(*b));
            if (!b) { defer_free_gpu_buf(gb); send_error(c, 1, 2, "oom"); return; }
            b->refs = 1; b->is_dmabuf = 1; b->gpu = gb; b->w = (uint32_t)w; b->h = (uint32_t)h; b->format = fmt;
            if (!obj_set(c, bid, OBJ_BUFFER, 1, b, 0)) buf_unref(b);
            return;
        }
        break;
    }
    case OBJ_FRAC_SCALE_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_fractional_scale(id, surface) */
            uint32_t fid = rd_u32(&r), sid = rd_u32(&r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r.ok || !fid || !so || so->type != OBJ_SURFACE || !so->ptr) return;
            struct wl_surf *s = (struct wl_surf *)so->ptr;
            if (s->frac_scale_id) { send_error(c, oid, 0, "fractional_scale_exists"); return; }
            struct wl_win *w = (s->win_idx >= 0 && g_wins[s->win_idx].in_use) ? &g_wins[s->win_idx] : NULL;
            int32_t old_eff = w ? win_eff_scale120(c, w) : 0;
            if (obj_set(c, fid, OBJ_FRAC_SCALE, 1, NULL, sid)) {
                s->frac_scale_id = fid;
                s->last_frac_scale = 0;
                send_frac_scale(c, s);
                if (w && w->configured && win_eff_scale120(c, w) != old_eff) {
                    on_win_eff_scale_changed(c, w, s);
                }
            }
        }
        break;
    case OBJ_FRAC_SCALE:
        if (op == 0) {
            uint32_t sid = o->aux;
            obj_del(c, oid, 1);
            struct wl_obj *so = obj_get(c, sid);
            if (so && so->type == OBJ_SURFACE && so->ptr) {
                struct wl_surf *s = (struct wl_surf *)so->ptr;
                if (s->frac_scale_id == oid) {
                    struct wl_win *w = (s->win_idx >= 0 && g_wins[s->win_idx].in_use) ? &g_wins[s->win_idx] : NULL;
                    int32_t old_eff = w ? win_eff_scale120(c, w) : 0;
                    s->frac_scale_id = 0;
                    s->last_frac_scale = 0;
                    if (w && w->configured && win_eff_scale120(c, w) != old_eff) {
                        on_win_eff_scale_changed(c, w, s);
                    }
                }
            }
        }
        break;
    case OBJ_VIEWPORTER:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_viewport(id, surface) */
            uint32_t vid = rd_u32(&r), sid = rd_u32(&r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r.ok || !vid || !so || so->type != OBJ_SURFACE || !so->ptr) return;
            struct wl_surf *s = (struct wl_surf *)so->ptr;
            if (s->viewport_id) { send_error(c, oid, 0, "viewport_exists"); return; }
            if (obj_set(c, vid, OBJ_VIEWPORT, 1, NULL, sid)) s->viewport_id = vid;
        }
        break;
    case OBJ_VIEWPORT: {
        struct wl_obj *so = obj_get(c, o->aux);
        struct wl_surf *s = (so && so->type == OBJ_SURFACE && so->ptr &&
                             ((struct wl_surf *)so->ptr)->viewport_id == oid)
                            ? (struct wl_surf *)so->ptr : NULL;
        if (op == 0) {
            if (s) {
                s->viewport_id = 0;
                s->has_pending_src = 1;
                s->p_sx = s->p_sy = s->p_sw = s->p_sh = 0;
                s->has_pending_dst = 1;
                s->p_dw = s->p_dh = 0;
            }
            obj_del(c, oid, 1);
        } else if (!s) {
            send_error(c, oid, WP_VIEWPORT_ERROR_NO_SURFACE, "no_surface");
        } else if (op == 1) { /* set_source(fixed x, y, w, h) */
            int32_t fx = rd_i32(&r), fy = rd_i32(&r), fw = rd_i32(&r), fh = rd_i32(&r);
            if (!r.ok) return;
            if (fx == -256 && fy == -256 && fw == -256 && fh == -256) {
                s->has_pending_src = 1; s->p_sx = s->p_sy = s->p_sw = s->p_sh = 0;
            } else if (fx >= 0 && fy >= 0 && fw > 0 && fh > 0) {
                s->has_pending_src = 1;
                s->p_sx = fx; s->p_sy = fy; s->p_sw = fw; s->p_sh = fh;
            } else {
                send_error(c, oid, WP_VIEWPORT_ERROR_BAD_VALUE, "bad_value");
            }
        } else if (op == 2) { /* set_destination(int w, h) */
            int32_t dw = rd_i32(&r), dh = rd_i32(&r);
            if (!r.ok) return;
            if (dw == -1 && dh == -1) {
                s->has_pending_dst = 1; s->p_dw = s->p_dh = 0;
            } else if (dw > 0 && dh > 0) {
                s->has_pending_dst = 1; s->p_dw = dw; s->p_dh = dh;
            } else {
                send_error(c, oid, WP_VIEWPORT_ERROR_BAD_VALUE, "bad_value");
            }
        }
        break;
    }

    case OBJ_PRESENTATION:
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
        } else if (op == 1) { /* feedback(surface, callback) */
            uint32_t sid = rd_u32(&r), fbid = rd_u32(&r);
            if (!r.ok || !fbid) break;
            struct wl_surf *s = surf_get(c, sid);
            if (!s) {
                send_pres_discarded(c, fbid);
                break;
            }
            pres_push_fb(c, s->p_pres_fb, &s->p_pres_n, fbid);
        }
        break;

    case OBJ_TEXT_INPUT_MGR:
    case OBJ_TEXT_INPUT:
        dispatch_text_input(c, oid, o, op, &r);
        break;

    case OBJ_ACTIVATION:
    case OBJ_ACTIVATION_TOKEN:
        dispatch_activation(c, oid, o, op, &r);
        break;

    case OBJ_TABLET_MGR:
    case OBJ_TABLET_SEAT:
    case OBJ_REL_PTR_MGR:
    case OBJ_REL_PTR:
    case OBJ_PTR_CONSTR:
    case OBJ_LOCKED_PTR:
    case OBJ_CONFINED_PTR:
    case OBJ_PTR_GESTURE_MGR:
    case OBJ_PTR_GESTURE_SWIPE:
    case OBJ_PTR_GESTURE_PINCH:
    case OBJ_PTR_GESTURE_HOLD:
        dispatch_input_ext(c, oid, o, op, &r);
        break;

    default:
        break;
    }
}
