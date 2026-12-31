#include "wlbridge_priv.h"

int frame_cb_queue_push(struct wl_frame_cb_queue *q, uint32_t cb_id) {
    if (!q || !cb_id) return 0;
    struct wl_frame_cb_node *node = malloc(sizeof(*node));
    if (!node) return 0;
    node->next = NULL;
    node->id = cb_id;
    if (q->tail) q->tail->next = node;
    else q->head = node;
    q->tail = node;
    return 1;
}

void frame_cb_queue_splice(struct wl_frame_cb_queue *dst, struct wl_frame_cb_queue *src) {
    if (!dst || !src || dst == src || !src->head) return;
    if (dst->tail) dst->tail->next = src->head;
    else dst->head = src->head;
    dst->tail = src->tail;
    src->head = NULL;
    src->tail = NULL;
}

/* NULL time cancels a callback without synthesizing a frame. NULL client
 * releases local storage only, after the connection is gone. */
static void frame_cb_drain(struct wl_client *c, struct wl_frame_cb_queue *q, const uint32_t *time_ms) {
    struct wl_frame_cb_node *n = q->head;
    *q = (struct wl_frame_cb_queue){0};
    while (n) {
        struct wl_frame_cb_node *next = n->next;
        if (c && c->in_use && !c->dead) {
            if (time_ms) send_callback_done(c, n->id, *time_ms);
            else send_delete_id(c, n->id);
        }
        free(n);
        n = next;
    }
}

void frame_cb_queue_fire(struct wl_client *c, struct wl_frame_cb_queue *q, uint32_t time_ms) {
    frame_cb_drain(c, q, &time_ms);
}

void frame_cb_queue_cancel(struct wl_client *c, struct wl_frame_cb_queue *q) {
    frame_cb_drain(c, q, NULL);
}

static void begin_toplevel(struct wl_client *c, struct wl_surf *s, struct wl_win *w) {
    if (!w->host_opened) {
        w->host_opened = 1;
        queue_cb_open(w, c->pid);
        if (w->parent_win_id > 0) {
            queue_cb_ints(CB_PARENT, w->win_id, w->parent_win_id, 0, 0, 0, 0);
        }
        queue_cb_ints(CB_MODAL, w->win_id, win_effective_modal(c, w), 0, 0, 0, 0);
        if (w->deco_bound) {
            queue_cb_ints(CB_DECO_MODE, w->win_id, 1,
                          (int32_t)w->deco_client_req, (int32_t)win_negotiate_deco_mode(w), 0, 0);
        }
        if (w->min_w > 0 || w->min_h > 0 || w->max_w > 0 || w->max_h > 0) {
            queue_cb_ints(CB_TOPLEVEL_LIMITS, w->win_id,
                          w->min_w, w->min_h, w->max_w, w->max_h, 0);
        }
    }
    /* An existing host may already have the right size. No resize is
     * required to start a fresh configure/ack cycle. */
    if (win_has_valid_layout(w)) {
        surf_enter_output(c, s);
        send_frac_scale(c, s);
        send_win_configure(w);
    }
}

static int commit_xdg_surface(struct wl_client *c, struct wl_surf *s) {
    struct wl_xdg_surface *xs = &s->xdg;
    struct wl_win *w = s->win_idx >= 0 ? &g_wins[s->win_idx] : NULL;
    struct wl_popup *p = s->popup_idx >= 0 ? &g_popups[s->popup_idx] : NULL;
    if ((!w && !p) || (p && p->done_sent)) return 1;

    if (xs->pending_ack.serial) {
        xs->committed_ack = xs->pending_ack;
        xs->pending_ack = (struct wl_xdg_cfg_entry){0};
    }

    if (xs->stage == WL_XDG_STAGE_INITIAL) {
        xs->stage = WL_XDG_STAGE_AWAITING_CONFIGURE;
        if (w) begin_toplevel(c, s, w);
        else {
            surf_enter_output(c, s);
            send_frac_scale(c, s);
            send_popup_configure(c, p);
        }
    } else if (s->has_pending_buf && !s->pending_buf && xdg_surface_is_mapped(xs)) {
        xdg_surface_unmap_reset_locked(xs);
        /* Window geometry belongs to xdg_surface until set_window_geometry replaces it. */
        if (w) win_unmap_content_locked(w);
        else xdg_popup_unmap_content_locked(p);
    } else if (s->pending_buf && !xdg_surface_is_mapped(xs)) {
        if (!xdg_surface_has_configured(xs) || xs->committed_ack.cycle != xs->map_cycle) {
            send_error(c, xs->id, XDG_SURFACE_ERROR_UNCONFIGURED_BUFFER, "unconfigured_buffer");
            return 0;
        }
        xs->stage = WL_XDG_STAGE_MAPPED;
        if (w) win_map_content_locked(w);
        else {
            sync_win_popup_z_orders(p->win_idx);
            if (!p->host_opened) {
                int wid = (p->win_idx >= 0 && p->win_idx < MAX_WINS && g_wins[p->win_idx].in_use)
                          ? g_wins[p->win_idx].win_id : 0;
                if (wid > 0) {
                    p->host_opened = 1;
                    queue_cb_ints(CB_POPUP_OPEN, p->popup_id, wid,
                                  p->phys_x, p->phys_y, p->phys_w, p->phys_h);
                }
            }
        }
    }
    return !c->dead;
}

void dispatch_surface(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    struct wl_surf *s = (struct wl_surf *)o->ptr;
    if (op == 0) { /* destroy */
        ptr_constraints_on_surface_destroy(c, s->id);
        if (s->win_idx >= 0) destroy_win(&g_wins[s->win_idx], 1);
        if (s->popup_idx >= 0) destroy_popup(&g_popups[s->popup_idx], 1);
        uint32_t restack_parent_id = 0;
        if (s->sub) {
            struct wl_sub *sub = s->sub;
            struct wl_surf *ps = surf_get(c, sub->parent_id);
            if (ps) {
                slist_remove(&ps->p_stack, s->id);
                slist_remove(&ps->c_stack, s->id);
                restack_parent_id = ps->id;
            }
            sub_mailbox_discard(c, sub, !c->dead);
            pres_discard_list(c, sub->cached_pres_fb, &sub->cached_pres_n);
            frame_cb_queue_cancel(c, &sub->cached_frame_cbs);
            sub->surf_id = 0;
            sub->parent_id = 0;
            s->sub = NULL;
            defer_destroy_gpu_win(&s->sub_layer);
        }
        for (int i = 0; i < s->p_stack.n; i++) {
            if (s->p_stack.ids[i] == s->id) continue;
            struct wl_surf *cs = surf_get(c, s->p_stack.ids[i]);
            if (cs && cs->sub) {
                cs->sub->parent_id = 0;
                sub_mailbox_discard(c, cs->sub, !c->dead);
                pres_discard_tree(c, cs, 0, 0);
                detach_sub_tree(c, cs, 0);
                defer_detach_gpu_win(cs->sub_layer);
            }
        }
        for (int i = 0; i < s->c_stack.n; i++) {
            if (s->c_stack.ids[i] == s->id) continue;
            struct wl_surf *cs = surf_get(c, s->c_stack.ids[i]);
            if (cs && cs->sub) {
                cs->sub->parent_id = 0;
                sub_mailbox_discard(c, cs->sub, !c->dead);
                pres_discard_tree(c, cs, 0, 0);
                detach_sub_tree(c, cs, 0);
                defer_detach_gpu_win(cs->sub_layer);
            }
        }
        if (c->focused_ptr_surf == s->id) {
            c->focused_ptr_surf = 0;
            c->ptr_pos_valid = 0;
            c->ptr_view_valid = 0;
        }
        tablet_leave_surface(c, s->id, !c->dead);
        dnd_on_surface_destroy(cidx, s->id, !c->dead);
        cursor_on_surface_destroy(c, s);
        pres_discard_list(c, s->p_pres_fb, &s->p_pres_n);
        pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
        frame_cb_queue_cancel(c, &s->pending_frame_cbs);
        frame_cb_queue_cancel(c, &s->committed_frame_cbs);
        if (s->xdg.id) {
            struct wl_obj *xo = obj_get(c, s->xdg.id);
            if (xo && xo->type == OBJ_XDG_SURFACE && xo->ptr == s) xo->ptr = NULL;
        }
        xdg_surface_reset_queue(&s->xdg);
        free(s->p_stack.ids);
        free(s->c_stack.ids);
        buf_unref(s->pending_buf);
        free(s);
        obj_del(c, oid, 1);
        if (restack_parent_id) {
            struct wl_surf *ps = surf_get(c, restack_parent_id);
            if (ps) {
                struct surf_host h;
                if (find_surf_host(c, ps, &h)) restack_and_sync_tree(c, h.root, 0);
            }
        }
    } else if (op == 1) { /* attach(buf, x, y) */
        uint32_t bid = rd_u32(r);
        int32_t ax = rd_i32(r), ay = rd_i32(r);
        if (!r->ok) return;
        if (o->ver < 5) {
            s->p_off_x = ax;
            s->p_off_y = ay;
        } else if (ax != 0 || ay != 0) {
            send_error(c, oid, WL_SURFACE_ERROR_INVALID_OFFSET, "nonzero attach offset on wl_surface v5+");
            return;
        }
        if (bid && s->xdg.id && !xdg_surface_has_configured(&s->xdg) &&
            !(s->popup_idx >= 0 && g_popups[s->popup_idx].done_sent)) {
            send_error(c, s->xdg.id, XDG_SURFACE_ERROR_UNCONFIGURED_BUFFER, "unconfigured_buffer");
            return;
        }
        buf_unref(s->pending_buf);
        s->pending_buf = NULL;
        s->pending_buf_id = 0;
        s->has_pending_buf = 1;
        if (bid != 0) {
            struct wl_obj *bo = obj_get(c, bid);
            if (bo && bo->type == OBJ_BUFFER && bo->ptr) {
                s->pending_buf = (struct shm_buf *)bo->ptr;
                s->pending_buf->refs++;
                s->pending_buf_id = bid;
            }
        }
    } else if (op == 3) { /* frame(cb) */
        uint32_t cb = rd_u32(r);
        if (r->ok && cb && !frame_cb_queue_push(&s->pending_frame_cbs, cb)) {
            send_error(c, 1, WL_DISPLAY_ERROR_NO_MEMORY, "oom");
        }
    } else if (op == 4) { /* set_opaque_region(region?) */
        uint32_t rid = rd_u32(r);
        if (!r->ok) return;
        s->has_pending_opaque = 1;
        if (rid == 0) {
            memset(&s->p_opaque_reg, 0, sizeof(s->p_opaque_reg));
            s->p_opaque_reg.empty = 1;
        } else {
            struct wl_obj *ro = obj_get(c, rid);
            if (ro && ro->type == OBJ_REGION && ro->ptr) {
                s->p_opaque_reg = *(struct wl_region *)ro->ptr;
            } else {
                memset(&s->p_opaque_reg, 0, sizeof(s->p_opaque_reg));
                s->p_opaque_reg.empty = 1;
            }
        }
    } else if (op == 5) { /* set_input_region(region?) */
        uint32_t rid = rd_u32(r);
        if (!r->ok) return;
        s->has_pending_input = 1;
        if (rid == 0) {
            s->p_has_input_region = 0;
            memset(&s->p_input_reg, 0, sizeof(s->p_input_reg));
            s->p_input_reg.empty = 1;
        } else {
            struct wl_obj *ro = obj_get(c, rid);
            if (ro && ro->type == OBJ_REGION && ro->ptr) {
                s->p_has_input_region = 1;
                s->p_input_reg = *(struct wl_region *)ro->ptr;
            } else {
                s->p_has_input_region = 0;
                memset(&s->p_input_reg, 0, sizeof(s->p_input_reg));
                s->p_input_reg.empty = 1;
            }
        }
    } else if (op == 6) { /* commit */
        if (s->sub && sub_is_eff_sync(c, s)) {
            struct wl_sub *sub = s->sub;
            if (s->has_pending_src) {
                sub->ch_sx = s->p_sx; sub->ch_sy = s->p_sy; sub->ch_sw = s->p_sw; sub->ch_sh = s->p_sh;
                sub->has_cached_src = 1; s->has_pending_src = 0;
            }
            if (s->has_pending_dst) {
                sub->ch_dw = s->p_dw; sub->ch_dh = s->p_dh;
                sub->has_cached_dst = 1; s->has_pending_dst = 0;
            }
            if (s->has_pending_scale) {
                sub->ch_scale = s->p_scale; sub->has_cached_scale = 1; s->has_pending_scale = 0;
            }
            if (s->has_pending_input) {
                sub->ch_has_input_region = s->p_has_input_region;
                sub->ch_input_reg = s->p_input_reg;
                sub->has_cached_input = 1; s->has_pending_input = 0;
            }
            if (s->has_pending_opaque) {
                sub->ch_opaque_reg = s->p_opaque_reg; sub->has_cached_opaque = 1; s->has_pending_opaque = 0;
            }
            int had_buf = s->has_pending_buf;
            struct shm_buf *pbuf = s->pending_buf;
            if (s->has_pending_buf) {
                if (sub->has_cached_buf) {
                    release_buf_if_live(c, sub->cached_buf_id, sub->cached_buf);
                    buf_unref(sub->cached_buf);
                }
                sub->cached_buf = s->pending_buf;
                sub->cached_buf_id = s->pending_buf_id;
                sub->has_cached_buf = 1;
                s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
            }
            frame_cb_queue_splice(&sub->cached_frame_cbs, &s->pending_frame_cbs);
            if (had_buf) {
                if (pbuf == NULL) {
                    pres_discard_list(c, sub->cached_pres_fb, &sub->cached_pres_n);
                    pres_discard_list(c, s->p_pres_fb, &s->p_pres_n);
                } else if (s->p_pres_n > 0) {
                    pres_move_list(c, sub->cached_pres_fb, &sub->cached_pres_n, s->p_pres_fb, &s->p_pres_n);
                } else {
                    pres_discard_list(c, sub->cached_pres_fb, &sub->cached_pres_n);
                }
            } else if (s->p_pres_n > 0) {
                pres_move_list(c, sub->cached_pres_fb, &sub->cached_pres_n, s->p_pres_fb, &s->p_pres_n);
            }
            sub->has_cached = 1;
            sub->has_sync_cached = 1;
            return;
        }

        if (s->has_pending_src) {
            s->c_sx = s->p_sx; s->c_sy = s->p_sy; s->c_sw = s->p_sw; s->c_sh = s->p_sh;
            s->has_pending_src = 0;
        }
        int dst_changed = 0;
        if (s->has_pending_dst) {
            s->c_dw = s->p_dw; s->c_dh = s->p_dh; s->has_pending_dst = 0; dst_changed = 1;
        }
        if (s->has_pending_scale) {
            s->scale = s->p_scale; s->has_pending_scale = 0; dst_changed = 1;
        }
        int input_changed = 0;
        if (s->has_pending_input) {
            s->c_has_input_region = s->p_has_input_region;
            s->c_input_reg = s->p_input_reg;
            s->has_pending_input = 0;
            input_changed = 1;
        }
        if (s->has_pending_opaque) {
            s->c_opaque_reg = s->p_opaque_reg; s->has_pending_opaque = 0;
        }
        int32_t off_x = s->p_off_x, off_y = s->p_off_y;
        s->p_off_x = 0; s->p_off_y = 0;
        int geom_changed = 0;
        if (s->has_pending_geom) {
            if (s->c_gx != s->p_gx || s->c_gy != s->p_gy) geom_changed = 1;
            s->c_gx = s->p_gx; s->c_gy = s->p_gy; s->c_gw = s->p_gw; s->c_gh = s->p_gh;
            s->has_pending_geom = 0;
        }
        {
            uint32_t eff_bw = s->has_pending_buf ? (s->pending_buf ? s->pending_buf->w : 0U) : s->c_bw;
            uint32_t eff_bh = s->has_pending_buf ? (s->pending_buf ? s->pending_buf->h : 0U) : s->c_bh;
            if (!surf_validate_viewport(c, s, eff_bw, eff_bh)) return;
        }
        if (s->xdg.id && !commit_xdg_surface(c, s)) return;
        ptr_constraints_on_surface_commit(c, s->id);

        if (s->win_idx >= 0) {
            int snap_wi = s->win_idx;
            uint32_t snap_sid = s->id;
            struct wl_win *w = &g_wins[snap_wi];
            int snap_wid = w->win_id;
            uint32_t pfb[MAX_PRES_FBS];
            int pn = 0;
            pres_take_list(pfb, &pn, s->p_pres_fb, &s->p_pres_n);
            int presented = 0;
            int need_pres_vsync = 0;
            if (s->has_pending_buf) {
                struct shm_buf *pbuf = s->pending_buf;
                uint32_t pbuf_id = s->pending_buf_id;
                s->pending_buf = NULL;
                s->pending_buf_id = 0;
                s->has_pending_buf = 0;

                int deferred = 0;
                if (pbuf) { s->c_bw = pbuf->w; s->c_bh = pbuf->h; s->has_committed_buf = 1; }
                else { s->c_bw = s->c_bh = 0; s->has_committed_buf = 0; }
                if (pbuf && w->nw) {
                    int32_t bsx = 0, bsy = 0, bsw = 0, bsh = 0;
                    surf_buf_src_rect(s, &bsx, &bsy, &bsw, &bsh);
                    if (pbuf->is_dmabuf) {
                        if (w->mb_buf) {
                            /* 1-slot Mailbox coalescing hot path: 100% inside g_lock, zero unlock overhead. */
                            uint32_t ts = w->mb_ts_ms;
                            win_mailbox_discard(c, w, 1);
                            w->mb_buf = pbuf;
                            w->mb_buf->refs++;
                            w->mb_buf_id = pbuf_id;
                            w->mb_sx = bsx; w->mb_sy = bsy;
                            w->mb_sw = bsw; w->mb_sh = bsh;
                            w->mb_ts_ms = ts;
                            if (pn > 0) {
                                if (win_can_present_vsync(w)) {
                                    pres_move_list(c, w->mb_pres_fb, &w->mb_pres_n, pfb, &pn);
                                } else {
                                    pres_discard_list(c, pfb, &pn);
                                }
                            }
                            deferred = 1;
                        } else {
                            int had_gpu = (w->gpu != NULL);
                            uint32_t snap_geom = w->geom_gen;
                            uint32_t snap_attach_seq = w->attach_seq;
                            int32_t dx, dy, dw, dh;
                            win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
                            int32_t sx = bsx, sy = bsy, sw = bsw, sh = bsh;
                            int surf_opaque = surf_is_fully_opaque(s);
                            int eff_opaque = (buf_format_is_opaque(pbuf) || surf_opaque) ? 1 : 0;
                            /* Allow 3 busy slots (1 on-screen cur_slot + 2 pipelined tx) out of GPU_SLOTS=4
                             * for both paced and uncapped commits, matching wl_subsurface.c and avoiding
                             * post-composition on_tx_complete bubbles at 120/144 Hz. */
                            struct dmabuf_present_req req = {
                                .c = c, .cidx = cidx, .layer = &w->gpu, .nw = w->nw,
                                .buf = pbuf, .buf_id = pbuf_id,
                                .dx = dx, .dy = dy, .dw = dw, .dh = dh,
                                .z_order = DMABUF_BASE_Z, .hz = win_target_refresh_hz(w),
                                .opaque_override = surf_opaque,
                                .sx = sx, .sy = sy, .sw = sw, .sh = sh,
                                .nonblock = 1, .max_busy = 3,
                                .ext_vsync = w->external_vsync, .ext_vsync_armed = w->ext_vsync_armed,
                                .stream_culled = (w->stream_active && w->stream_culled) ? 1 : 0,
                                .flush_on_release = 0, .skip_release_on_busy = 1,
                                .live_win_idx = snap_wi, .live_popup_idx = -1, .live_id = snap_wid,
                            };
                            int rc = present_dmabuf_unlocked(&req);
                            deferred = req.out_released;

                            w = &g_wins[snap_wi];
                            int win_live = (c->in_use && !c->dead && w->in_use && w->win_id == snap_wid);
                            int same_attach = (win_live && w->attach_seq == snap_attach_seq);
                            if (rc == 1) {
                                s = win_live ? surf_get(c, snap_sid) : NULL;
                                if (win_live && s && w->nw && same_attach) {
                                    win_log_first_frame_locked(w, pbuf, eff_opaque);
                                    wl_hud_record_frame(w, 0, WL_HUD_MODE_DMABUF);
                                    presented = 1;
                                    if (win_can_present_vsync(w)) {
                                        if (pn > 0) {
                                            pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                                        } else {
                                            pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                        }
                                        if (s->c_pres_n > 0) need_pres_vsync = 1;
                                    } else {
                                        pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                        pres_discard_list(c, pfb, &pn);
                                    }
                                    if (!had_gpu && w->gpu && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                                        s->stack_dirty = 1;
                                    }
                                    if (w->geom_gen != snap_geom) {
                                        w->needs_resync = 1;
                                    }
                                } else {
                                    pres_discard_list(c, pfb, &pn);
                                    if (win_live && w->geom_gen != snap_geom && w->nw) {
                                        w->needs_resync = 1;
                                    }
                                }
                            } else if (rc == WLGPU_PRESENT_BUSY) {
                                if (win_live && w->nw && same_attach) {
                                    win_mailbox_discard(c, w, 1);
                                    w->mb_buf = pbuf;
                                    w->mb_buf->refs++;
                                    w->mb_buf_id = pbuf_id;
                                    w->mb_sx = sx; w->mb_sy = sy;
                                    w->mb_sw = sw; w->mb_sh = sh;
                                    w->mb_ts_ms = now_ms();
                                    if (pn > 0) {
                                        if (win_can_present_vsync(w)) {
                                            pres_move_list(c, w->mb_pres_fb, &w->mb_pres_n, pfb, &pn);
                                        } else {
                                            pres_discard_list(c, pfb, &pn);
                                        }
                                    }
                                    deferred = 1;
                                } else {
                                    pres_discard_list(c, pfb, &pn);
                                }
                            } else {
                                pres_discard_list(c, pfb, &pn);
                                if (rc == WLGPU_PRESENT_ABORTED && win_live && w->geom_gen != snap_geom && w->nw) {
                                    w->needs_resync = 1;
                                }
                            }
                        }
                    } else {
                        win_mailbox_discard(c, w, 1);
                        int had_gpu = (w->gpu != NULL);
                        uint32_t snap_geom = w->geom_gen;
                        uint32_t snap_attach_seq = w->attach_seq;
                        int32_t dx, dy, dw, dh;
                        win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
                        float hz = win_target_refresh_hz(w);
                        if (w->external_vsync) {
                            struct wlgpu_win *gw = wlgpu_win_ensure(&w->gpu);
                            if (gw) {
                                wlgpu_win_set_tx_wake(gw, 1, w->ext_vsync_armed);
                                wlgpu_win_set_stream_culled(gw, w->stream_active && w->stream_culled);
                            }
                        }
                        int surf_opaque = surf_is_fully_opaque(s);
                        int eff_opaque = (buf_format_is_opaque(pbuf) || surf_opaque) ? 1 : 0;
                        int rc = present_shm_opaque_unlocked(c, &w->gpu, w->nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                                             pbuf, bsx, bsy, bsw, bsh, surf_opaque);
                        w = &g_wins[snap_wi];
                        int win_live = (c->in_use && !c->dead && w->in_use && w->win_id == snap_wid);
                        int same_attach = (win_live && w->attach_seq == snap_attach_seq);
                        s = win_live ? surf_get(c, snap_sid) : NULL;
                        if (rc == 1 && win_live && s && w->nw && same_attach) {
                            win_log_first_frame_locked(w, pbuf, eff_opaque);
                            wl_hud_record_frame(w, 0, WL_HUD_MODE_SC_SHM);
                            presented = 1;
                            if (win_can_present_vsync(w)) {
                                if (pn > 0) {
                                    pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                                } else {
                                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                }
                                if (s->c_pres_n > 0) need_pres_vsync = 1;
                            } else {
                                pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                pres_discard_list(c, pfb, &pn);
                            }
                            if (!had_gpu && w->gpu && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                                s->stack_dirty = 1;
                            }
                            if (w->geom_gen != snap_geom) {
                                w->needs_resync = 1;
                            }
                        } else {
                            pres_discard_list(c, pfb, &pn);
                            if ((rc == 1 || rc == WLGPU_PRESENT_ABORTED) && win_live && w->geom_gen != snap_geom && w->nw) {
                                w->needs_resync = 1;
                            }
                        }
                    }
                } else {
                    win_mailbox_discard(c, w, 1);
                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                    pres_discard_list(c, pfb, &pn);
                }
                if (!deferred && c->in_use && !c->dead) release_buf_if_live(c, pbuf_id, pbuf);
                buf_unref(pbuf);
            } else if (pn > 0) {
                if (win_can_present_vsync(w) && s->c_bw > 0 && s->c_bh > 0) {
                    if (w->mb_buf) {
                        pres_move_list(c, w->mb_pres_fb, &w->mb_pres_n, pfb, &pn);
                    } else {
                        pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                        need_pres_vsync = 1;
                    }
                } else {
                    pres_discard_list(c, pfb, &pn);
                }
            }
            if (!c->in_use || c->dead) return;
            w = &g_wins[snap_wi];
            if (!w->in_use || w->win_id != snap_wid) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            if (win_is_mapped(w)) {
                int32_t clw = 0, clh = 0;
                if (s->c_gw > 0 && s->c_gh > 0) {
                    clw = s->c_gw; clh = s->c_gh;
                } else {
                    surf_log_size(s, &clw, &clh);
                }
                if (clw > 0 && clh > 0) {
                    int32_t eff_s120 = win_eff_scale120(c, w);
                    int32_t cw = log_to_phys(clw, eff_s120);
                    int32_t ch = log_to_phys(clh, eff_s120);
                    if (cw > 0 && ch > 0 && (cw != w->last_client_w || ch != w->last_client_h)) {
                        w->last_client_w = cw;
                        w->last_client_h = ch;
                        queue_cb_ints(CB_CLIENT_SIZE, w->win_id, cw, ch, 0, 0, 0);
                    }
                }
            }
            commit_child_subsurfaces(c, cidx, s, 0);
            if (!c->in_use || c->dead) return;
            w = &g_wins[snap_wi];
            if (!w->in_use || w->win_id != snap_wid) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            if ((geom_changed || (!presented && dst_changed))) {
                restack_and_sync_tree(c, s, 0);
                if (!c->in_use || c->dead) return;
                w = &g_wins[snap_wi];
                if (!w->in_use || w->win_id != snap_wid) return;
                s = surf_get(c, snap_sid);
                if (!s) return;
            }
            if (input_changed) {
                pointer_rehit_test_surf_tree_locked(c, s);
            }
            int need_vsync = (need_pres_vsync && s->c_pres_n > 0) ? 1 : 0;
            if (!frame_cb_queue_empty(&s->pending_frame_cbs)) {
                frame_cb_queue_splice(&s->committed_frame_cbs, &s->pending_frame_cbs);
                need_vsync = 1;
            }
            if (need_vsync && w->nw) win_request_vsync_locked(w);
            if (presented && w->stream_active && !w->stream_culled) {
                queue_cb_desktop_vsync_locked();
            }
        } else if (s->popup_idx >= 0) {
            int snap_pi = s->popup_idx;
            uint32_t snap_sid = s->id;
            struct wl_popup *p = &g_popups[snap_pi];
            int snap_pid = p->popup_id;
            uint32_t pfb[MAX_PRES_FBS];
            int pn = 0;
            pres_take_list(pfb, &pn, s->p_pres_fb, &s->p_pres_n);
            int presented = 0;
            int need_pres_vsync = 0;
            if (s->has_pending_buf) {
                struct shm_buf *pbuf = s->pending_buf;
                uint32_t pbuf_id = s->pending_buf_id;
                s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
                if (pbuf && !p->done_sent) {
                    s->c_bw = pbuf->w; s->c_bh = pbuf->h; s->has_committed_buf = 1;
                    int32_t bsx = 0, bsy = 0, bsw = 0, bsh = 0;
                    surf_buf_src_rect(s, &bsx, &bsy, &bsw, &bsh);
                    if (popup_host_nw(p)) {
                        popup_release_held(c, p);
                        int snap_pwi = p->win_idx;
                        struct wl_win *pw = (snap_pwi >= 0 && snap_pwi < MAX_WINS && g_wins[snap_pwi].in_use)
                                            ? &g_wins[snap_pwi] : NULL;
                        int snap_pwid = pw ? pw->win_id : 0;
                        uint32_t snap_attach_seq = pw ? pw->attach_seq : 0;
                        int rc = present_popup_buf(c, cidx, p, pbuf, pbuf_id,
                                                   bsx, bsy, bsw, bsh);
                        p = &g_popups[snap_pi];
                        int live = (c->in_use && !c->dead && p->in_use &&
                                    p->popup_id == snap_pid && !p->done_sent);
                        s = live ? surf_get(c, snap_sid) : NULL;
                        struct wl_win *pw2 = (live && p->win_idx == snap_pwi &&
                                              snap_pwi >= 0 && snap_pwi < MAX_WINS &&
                                              g_wins[snap_pwi].in_use && g_wins[snap_pwi].win_id == snap_pwid)
                                             ? &g_wins[snap_pwi] : NULL;
                        int same_attach = (pw2 && pw2->attach_seq == snap_attach_seq);
                        if (rc == 1 && live && s && popup_host_nw(p) && same_attach) {
                            presented = 1;
                            if (win_can_present_vsync(pw2)) {
                                if (pn > 0) {
                                    pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                                } else {
                                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                }
                                if (s->c_pres_n > 0) need_pres_vsync = 1;
                            } else {
                                pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                pres_discard_list(c, pfb, &pn);
                            }
                        } else {
                            pres_discard_list(c, pfb, &pn);
                        }
                    } else {
                        /* Hold initial popup frame until parent window ANativeWindow attaches */
                        popup_release_held(c, p);
                        pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                        p->held_buf = pbuf;
                        p->held_buf->refs++;
                        p->held_buf_id = pbuf_id;
                        p->held_sx = bsx; p->held_sy = bsy;
                        p->held_sw = bsw; p->held_sh = bsh;
                        p->has_held = 1;
                        if (pn > 0) pres_move_list(c, p->held_pres_fb, &p->held_pres_n, pfb, &pn);
                    }
                } else {
                    if (!pbuf) { s->c_bw = s->c_bh = 0; s->has_committed_buf = 0; }
                    popup_release_held(c, p);
                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                    pres_discard_list(c, pfb, &pn);
                    release_buf_if_live(c, pbuf_id, pbuf);
                }
                buf_unref(pbuf);
            } else if (p->done_sent) {
                pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                pres_discard_list(c, pfb, &pn);
            } else if (pn > 0) {
                struct wl_win *pw = (p->win_idx >= 0 && p->win_idx < MAX_WINS && g_wins[p->win_idx].in_use)
                                    ? &g_wins[p->win_idx] : NULL;
                int host_culled = (pw && pw->stream_active && pw->stream_culled);
                if (popup_is_mapped(p) && p->has_held && !host_culled) {
                    pres_move_list(c, p->held_pres_fb, &p->held_pres_n, pfb, &pn);
                } else if (popup_is_mapped(p) && popup_host_nw(p) &&
                           win_can_present_vsync(pw) && s->c_bw > 0 && s->c_bh > 0) {
                    pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                    need_pres_vsync = 1;
                } else {
                    pres_discard_list(c, pfb, &pn);
                }
            }
            if (!c->in_use || c->dead) return;
            p = &g_popups[snap_pi];
            if (!p->in_use || p->popup_id != snap_pid) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            commit_child_subsurfaces(c, cidx, s, 0);
            if (!c->in_use || c->dead) return;
            p = &g_popups[snap_pi];
            if (!p->in_use || p->popup_id != snap_pid) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            if ((geom_changed || (!presented && dst_changed))) {
                restack_and_sync_tree(c, s, 0);
                if (!c->in_use || c->dead) return;
                p = &g_popups[snap_pi];
                if (!p->in_use || p->popup_id != snap_pid) return;
                s = surf_get(c, snap_sid);
                if (!s) return;
            }
            if (input_changed) {
                pointer_rehit_test_surf_tree_locked(c, s);
            }
            int need_vsync = (need_pres_vsync && s->c_pres_n > 0) ? 1 : 0;
            if (!frame_cb_queue_empty(&s->pending_frame_cbs)) {
                frame_cb_queue_splice(&s->committed_frame_cbs, &s->pending_frame_cbs);
                need_vsync = 1;
            }
            if (need_vsync && !p->done_sent && popup_host_nw(p) && g_wins[p->win_idx].in_use) {
                win_request_vsync_locked(&g_wins[p->win_idx]);
            }
            if (presented && !p->done_sent && p->win_idx >= 0 && p->win_idx < MAX_WINS &&
                g_wins[p->win_idx].in_use && g_wins[p->win_idx].stream_active &&
                !g_wins[p->win_idx].stream_culled) {
                queue_cb_desktop_vsync_locked();
            }
        } else if (s->sub) {
            /* Desynchronized subsurface: apply immediately */
            uint32_t snap_sid = s->id;
            uint32_t pfb[MAX_PRES_FBS];
            int pn = 0;
            pres_take_list(pfb, &pn, s->p_pres_fb, &s->p_pres_n);
            int had_buf = s->has_pending_buf;
            enum sub_pres_rc prc = SUB_PRES_FAILED;
            if (had_buf) {
                struct shm_buf *pbuf = s->pending_buf;
                uint32_t pbuf_id = s->pending_buf_id;
                s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
                prc = present_sub_buffer(c, cidx, s, pbuf, pbuf_id);
                buf_unref(pbuf);
            } else if (dst_changed) {
                struct surf_host h;
                if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
            }
            if (!c->in_use || c->dead) {
                pres_discard_list(c, pfb, &pn);
                return;
            }
            s = surf_get(c, snap_sid);
            if (!s) {
                pres_discard_list(c, pfb, &pn);
                return;
            }
            int need_pres_vsync = 0;
            sub_finish_pres_commit(c, s, had_buf, prc, pfb, &pn, &need_pres_vsync);
            commit_child_subsurfaces(c, cidx, s, 0);
            if (!c->in_use || c->dead) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            if (had_buf || dst_changed || input_changed) {
                pointer_rehit_test_surf_tree_locked(c, s);
            }
            int need_vsync = (need_pres_vsync && s->c_pres_n > 0) ? 1 : 0;
            if (!frame_cb_queue_empty(&s->pending_frame_cbs)) {
                frame_cb_queue_splice(&s->committed_frame_cbs, &s->pending_frame_cbs);
                need_vsync = 1;
            }
            if (need_vsync) {
                struct surf_host h;
                if (find_surf_host(c, s, &h) && h.nw && h.win && h.win->in_use) {
                    win_request_vsync_locked(h.win);
                }
            }
        } else {
            /* Cursor surface (Pattern A) or unassigned surface (Pattern B staging before set_cursor) */
            cursor_commit_surface(cidx, c, s, off_x, off_y, dst_changed);
        }
    } else if (op == 8) { /* set_buffer_scale */
        int32_t sc = rd_i32(r);
        if (!r->ok) return;
        if (sc <= 0) {
            send_error(c, oid, WL_SURFACE_ERROR_INVALID_SCALE, "invalid buffer scale");
            return;
        }
        s->p_scale = sc;
        s->has_pending_scale = 1;
    } else if (op == 10) { /* offset(x, y) (v5) */
        if (o->ver < 5) {
            send_error(c, 1, WL_DISPLAY_ERROR_INVALID_METHOD, "wl_surface.offset requires v5");
            return;
        }
        int32_t ox = rd_i32(r), oy = rd_i32(r);
        if (r->ok) { s->p_off_x = ox; s->p_off_y = oy; }
    }
}

static int win_has_active_interactive_input(struct wl_client *c, const struct wl_win *w) {
    if (!c || !c->in_use || !w || !w->in_use) return 0;
    if (c->nptr_btns > 0) return 1;
    for (int i = 0; i < MAX_TOUCH_PTS; i++) {
        if (w->touches[i].active) return 1;
    }
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) {
            struct srv_obj *so = &c->srv_objs[i];
            if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
                (so->tool->tip_down || so->tool->btns != 0)) {
                return 1;
            }
        }
    }
    return 0;
}

static struct wl_win *toplevel_win_get(struct wl_client *c, int cidx, uint32_t tid) {
    struct wl_obj *to = obj_get(c, tid);
    if (!to || to->type != OBJ_XDG_TOPLEVEL) return NULL;
    struct wl_win *w = find_win((int)to->aux);
    if (w && w->in_use && w->client_idx == cidx && w->toplevel_id == tid) return w;
    return NULL;
}

void dispatch_xdg(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    switch (o->type) {
    case OBJ_XDG_BASE:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* create_positioner */
            uint32_t pid = rd_u32(r);
            if (!r->ok) return;
            struct xdg_pos *pos = calloc(1, sizeof(*pos));
            if (!pos) { send_error(c, 1, 2, "oom"); return; }
            if (!obj_set(c, pid, OBJ_XDG_POS, o->ver, pos, 0)) free(pos);
        } else if (op == 2) { /* get_xdg_surface(id, surface) */
            uint32_t xid = rd_u32(r), sid = rd_u32(r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r->ok || !so || so->type != OBJ_SURFACE || !so->ptr) {
                send_error(c, oid, XDG_WM_BASE_ERROR_ROLE, "invalid surface for xdg_surface");
                return;
            }
            struct wl_surf *s = (struct wl_surf *)so->ptr;
            if (s->has_role || s->xdg.id != 0) {
                send_error(c, oid, XDG_WM_BASE_ERROR_ROLE, "surface already has a role");
                return;
            }
            if (s->pending_buf != NULL || s->has_committed_buf || s->c_bw > 0 || s->c_bh > 0) {
                send_error(c, oid, XDG_WM_BASE_ERROR_INVALID_SURFACE_STATE,
                           "surface already has an attached or committed buffer");
                return;
            }
            if (obj_set(c, xid, OBJ_XDG_SURFACE, o->ver, s, sid)) {
                xdg_surface_reset_queue(&s->xdg);
                s->xdg.id = xid;
                s->xdg.stage = WL_XDG_STAGE_INITIAL;
                s->xdg.map_cycle = 1;
            }
        }
        break;

    case OBJ_XDG_POS: {
        struct xdg_pos *pos = (struct xdg_pos *)o->ptr;
        if (op == 0) {
            free(pos);
            obj_del(c, oid, 1);
        } else if (pos) {
            if (op == 1) { /* set_size(w, h) */
                int32_t w = rd_i32(r), h = rd_i32(r);
                if (r->ok) {
                    if (w <= 0 || h <= 0) { send_error(c, oid, 0, "invalid_input"); return; }
                    pos->w = w; pos->h = h;
                }
            } else if (op == 2) { /* set_anchor_rect(x, y, w, h) */
                int32_t x = rd_i32(r), y = rd_i32(r), w = rd_i32(r), h = rd_i32(r);
                if (r->ok) {
                    if (w < 0 || h < 0) { send_error(c, oid, 0, "invalid_input"); return; }
                    pos->ax = x; pos->ay = y; pos->aw = w; pos->ah = h;
                }
            } else if (op == 3) {
                uint32_t a = rd_u32(r); if (r->ok) pos->anchor = a;
            } else if (op == 4) {
                uint32_t g = rd_u32(r); if (r->ok) pos->gravity = g;
            } else if (op == 5) {
                uint32_t ca = rd_u32(r); if (r->ok) pos->constraint = ca;
            } else if (op == 6) {
                int32_t ox = rd_i32(r), oy = rd_i32(r);
                if (r->ok) { pos->ox = ox; pos->oy = oy; }
            } else if (op == 7) { /* set_reactive (v3) */
            } else if (op == 8) { /* set_parent_size (v3) */
                (void)rd_i32(r); (void)rd_i32(r);
            } else if (op == 9) { /* set_parent_configure (v3) */
                (void)rd_u32(r);
            }
        }
        break;
    }

    case OBJ_XDG_SURFACE: {
        struct wl_surf *s = (struct wl_surf *)o->ptr;
        if (op == 0) { /* destroy */
            if (s && s->xdg.id == oid) {
                if (s->win_idx >= 0 || s->popup_idx >= 0) {
                    send_error(c, oid, XDG_SURFACE_ERROR_DEFUNCT_ROLE_OBJECT, "defunct_role_object");
                    return;
                }
                xdg_surface_reset_queue(&s->xdg);
                s->xdg.id = 0;
                s->xdg.stage = WL_XDG_STAGE_INITIAL;
            }
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_toplevel(id) */
            uint32_t tid = rd_u32(r);
            if (!r->ok || !tid || !s || s->has_role) {
                send_error(c, oid, XDG_SURFACE_ERROR_ALREADY_CONSTRUCTED, "already has role");
                return;
            }
            int wi = -1;
            for (int i = 0; i < MAX_WINS; i++) if (!g_wins[i].in_use) { wi = i; break; }
            if (wi < 0) { send_error(c, 1, 2, "too many windows"); return; }
            struct wl_win *w = &g_wins[wi];
            memset(w, 0, sizeof(*w));
            w->in_use = 1;
            w->win_id = g_next_win_id++;
            w->client_idx = cidx;
            w->surf_id = s->id;
            w->toplevel_id = tid;
            w->xdg = &s->xdg;
            w->scale120 = g_disp_scale120;
            w->focused = 1;
            /* Store monotonic win_id in aux (never raw struct wl_win *) to prevent slot-reuse aliasing. */
            if (!obj_set(c, tid, OBJ_XDG_TOPLEVEL, o->ver, NULL, (uint32_t)w->win_id)) {
                memset(w, 0, sizeof(*w));
                return;
            }
            cursor_surf_clear_staging(c, s);
            s->win_idx = wi;
            s->has_role = 1;
        } else if (op == 2) { /* get_popup(id, parent?, positioner) */
            uint32_t pid = rd_u32(r), parent_xid = rd_u32(r), pos_id = rd_u32(r);
            if (!r->ok || !pid || !s || s->has_role) {
                send_error(c, oid, XDG_SURFACE_ERROR_ALREADY_CONSTRUCTED, "already has role");
                return;
            }
            struct wl_obj *pxo = parent_xid ? obj_get(c, parent_xid) : NULL;
            struct wl_obj *pso = obj_get(c, pos_id);
            struct wl_surf *ps = (pxo && pxo->type == OBJ_XDG_SURFACE) ? (struct wl_surf *)pxo->ptr : NULL;
            struct xdg_pos *pos = (pso && pso->type == OBJ_XDG_POS) ? (struct xdg_pos *)pso->ptr : NULL;
            int wi = -1, ppi = -1;
            if (ps) {
                if (ps->win_idx >= 0 && g_wins[ps->win_idx].in_use) {
                    wi = ps->win_idx;
                } else if (ps->popup_idx >= 0 && g_popups[ps->popup_idx].in_use && !g_popups[ps->popup_idx].done_sent) {
                    ppi = ps->popup_idx;
                    wi = g_popups[ppi].win_idx;
                }
            }
            int pi = -1;
            if (wi >= 0 && pos && pos->w > 0 && pos->h > 0) {
                for (int i = 0; i < MAX_POPUPS; i++) if (!g_popups[i].in_use) { pi = i; break; }
            }
            if (pi < 0) {
                obj_set(c, pid, OBJ_XDG_POPUP, o->ver, NULL, MAX_POPUPS);
                wl_send_raw(c, pid, 1, NULL, 0, -1); /* xdg_popup.popup_done */
                break;
            }
            struct wl_popup *p = &g_popups[pi];
            memset(p, 0, sizeof(*p));
            p->in_use = 1;
            p->popup_id = g_next_popup_id++;
            p->client_idx = cidx;
            p->win_idx = wi;
            p->parent_popup_idx = ppi;
            p->surf_id = s->id;
            p->popup_obj_id = pid;
            p->xdg = &s->xdg;
            p->order = g_popup_order++;
            if (!obj_set(c, pid, OBJ_XDG_POPUP, o->ver, p, (uint32_t)pi)) {
                memset(p, 0, sizeof(*p));
                return;
            }
            place_popup(p, pos);
            cursor_surf_clear_staging(c, s);
            s->popup_idx = pi;
            s->has_role = 1;
            send_frac_scale(c, s);
        } else if (op == 3) { /* set_window_geometry(x, y, w, h) */
            int32_t gx = rd_i32(r), gy = rd_i32(r), gw = rd_i32(r), gh = rd_i32(r);
            if (!r->ok) return;
            if (!s || !s->has_role) {
                send_error(c, oid, XDG_SURFACE_ERROR_NOT_CONSTRUCTED, "not_constructed");
                return;
            }
            if (gw <= 0 || gh <= 0) {
                send_error(c, oid, XDG_SURFACE_ERROR_INVALID_SIZE, "invalid_size");
                return;
            }
            s->p_gx = gx; s->p_gy = gy; s->p_gw = gw; s->p_gh = gh; s->has_pending_geom = 1;
        } else if (op == 4) { /* ack_configure(serial) */
            uint32_t serial = rd_u32(r);
            if (!r->ok) return;
            if (!s || !s->has_role) {
                send_error(c, oid, XDG_SURFACE_ERROR_NOT_CONSTRUCTED, "not_constructed");
                return;
            }
            xdg_surface_ack_configure_locked(c, &s->xdg, serial);
        }
        break;
    }

    case OBJ_XDG_POPUP: {
        uint32_t pi = o->aux;
        struct wl_popup *p = (pi < MAX_POPUPS && g_popups[pi].in_use &&
                              g_popups[pi].client_idx == cidx && g_popups[pi].popup_obj_id == oid)
                             ? &g_popups[pi] : NULL;
        if (op == 0) { /* destroy */
            if (p) destroy_popup(p, 1);
            obj_del(c, oid, 1);
        } else if (op == 1) { /* grab(seat, serial) */
            (void)rd_u32(r); (void)rd_u32(r);
            if (r->ok && p && !p->done_sent) {
                if (popup_is_mapped(p)) {
                    send_error(c, oid, XDG_POPUP_ERROR_INVALID_GRAB, "invalid_grab");
                    return;
                }
                struct wl_win *w = &g_wins[p->win_idx];
                int recent_dnd = w->has_dnd_drop && w->nw != NULL &&
                                 (uint32_t)(now_ms() - w->last_dnd_drop_ms) < 2000U;
                if (w->in_use && (w->focused || recent_dnd)) {
                    p->grabbed = 1;
                } else {
                    dismiss_popup_tree((int)pi);
                }
            }
        } else if (op == 2) { /* reposition(positioner, token) (v3) */
            uint32_t pos_id = rd_u32(r), token = rd_u32(r);
            struct wl_obj *pso = obj_get(c, pos_id);
            struct xdg_pos *pos = (pso && pso->type == OBJ_XDG_POS) ? (struct xdg_pos *)pso->ptr : NULL;
            if (!r->ok || !p || p->done_sent || !g_wins[p->win_idx].in_use) break;
            if (!pos || pos->w <= 0 || pos->h <= 0) {
                send_error(c, oid, 0, "invalid_positioner");
                return;
            }
            place_popup(p, pos);
            wl_send_raw(c, p->popup_obj_id, 2, &token, 4, -1); /* xdg_popup.repositioned */
            send_popup_configure(c, p);
            if (popup_is_mapped(p)) {
                p->geom_gen++;
                p->needs_resync = 1;
                wake_server();
            }
        }
        break;
    }

    case OBJ_XDG_TOPLEVEL: {
        struct wl_win *w = toplevel_win_get(c, cidx, oid);
        if (op == 0) { /* destroy */
            if (w && w->deco_id != 0) {
                send_error(c, w->deco_id, ZXDG_TOPLEVEL_DECORATION_V1_ERROR_ORPHANED, "orphaned");
            }
            if (w) destroy_win(w, 1);
            obj_del(c, oid, 1);
        } else if (op == 1) { /* set_parent(parent?) */
            uint32_t ptid = rd_u32(r);
            if (!r->ok || !w) break;
            int new_pid = 0;
            if (ptid) {
                struct wl_win *pw = toplevel_win_get(c, cidx, ptid);
                if (!pw) {
                    send_error(c, oid, XDG_TOPLEVEL_ERROR_INVALID_PARENT, "invalid_parent");
                    return;
                }
                int cycle = 0;
                for (int d = 0, cur = pw->win_id; d < MAX_WINS && cur > 0; d++) {
                    if (cur == w->win_id) { cycle = 1; break; }
                    struct wl_win *cw = find_win(cur);
                    cur = cw ? cw->parent_win_id : 0;
                }
                if (cycle) {
                    send_error(c, oid, XDG_TOPLEVEL_ERROR_INVALID_PARENT, "invalid_parent");
                    return;
                }
                new_pid = pw->win_id;
            }
            if (w->parent_win_id != new_pid) {
                w->parent_win_id = new_pid;
                if (win_host_opened(w)) queue_cb_ints(CB_PARENT, w->win_id, new_pid, 0, 0, 0, 0);
            }
        } else if (op == 2) { /* set_title */
            const char *t = rd_str(r);
            if (r->ok && w) {
                snprintf(w->title, sizeof(w->title), "%s", t);
                if (win_host_opened(w)) queue_cb(CB_TITLE, w->win_id, w->title, NULL);
            }
        } else if (op == 3) { /* set_app_id */
            const char *a = rd_str(r);
            if (r->ok && w) {
                snprintf(w->app_id, sizeof(w->app_id), "%s", a);
                if (win_host_opened(w)) queue_cb(CB_APP_ID, w->win_id, w->app_id, NULL);
            }
        } else if (op == 4) { /* show_window_menu(seat, serial, x, y) */
            (void)rd_u32(r); (void)rd_u32(r);
            int32_t lx = rd_i32(r), ly = rd_i32(r);
            if (r->ok && win_is_mapped(w) && w->focused) {
                struct wl_surf *rs = surf_get(c, w->surf_id);
                int32_t rel_lx = lx - (rs ? rs->c_gx : 0);
                int32_t rel_ly = ly - (rs ? rs->c_gy : 0);
                int32_t s120 = win_eff_scale120(c, w);
                int32_t px = win_v2d_x(w, log_to_phys(rel_lx, s120));
                int32_t py = win_v2d_y(w, log_to_phys(rel_ly, s120));
                queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id, WL_TOPLEVEL_REQ_SHOW_MENU, px, py, 0, 0);
            }
        } else if (op == 5) { /* move(seat, serial) */
            (void)rd_u32(r);
            uint32_t serial = rd_u32(r);
            if (r->ok && win_is_mapped(w) && w->focused &&
                win_has_active_interactive_input(c, w)) {
                queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id, WL_TOPLEVEL_REQ_MOVE,
                              0, (int32_t)serial, 0, 0);
            }
        } else if (op == 6) { /* resize(seat, serial, edges) */
            (void)rd_u32(r);
            uint32_t serial = rd_u32(r);
            uint32_t edges = rd_u32(r);
            if (r->ok && win_is_mapped(w) && w->focused &&
                win_has_active_interactive_input(c, w)) {
                if (edges != 0 && (edges & ~0xFU) == 0 &&
                    (edges & 3U) != 3U && (edges & 12U) != 12U) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id, WL_TOPLEVEL_REQ_RESIZE,
                                  (int32_t)edges, (int32_t)serial, 0, 0);
                }
            }
        } else if (op == 7) { /* set_max_size(w, h) */
            int32_t mw = rd_i32(r), mh = rd_i32(r);
            if (r->ok && w) {
                if (mw < 0) mw = 0;
                if (mh < 0) mh = 0;
                if (w->max_w != mw || w->max_h != mh) {
                    w->max_w = mw;
                    w->max_h = mh;
                    if (win_host_opened(w)) {
                        queue_cb_ints(CB_TOPLEVEL_LIMITS, w->win_id,
                                      w->min_w, w->min_h, w->max_w, w->max_h, 0);
                    }
                }
            }
        } else if (op == 8) { /* set_min_size(w, h) */
            int32_t mw = rd_i32(r), mh = rd_i32(r);
            if (r->ok && w) {
                if (mw < 0) mw = 0;
                if (mh < 0) mh = 0;
                if (w->min_w != mw || w->min_h != mh) {
                    w->min_w = mw;
                    w->min_h = mh;
                    if (win_host_opened(w)) {
                        queue_cb_ints(CB_TOPLEVEL_LIMITS, w->win_id,
                                      w->min_w, w->min_h, w->max_w, w->max_h, 0);
                    }
                }
            }
        } else if (op == 9) { /* set_maximized */
            if (w) {
                if (win_host_opened(w) && w->stream_active) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                                  WL_TOPLEVEL_REQ_SET_MAXIMIZED, 0, 0, 0, 0);
                }
                if (win_has_configured(w)) send_win_configure(w);
            }
        } else if (op == 10) { /* unset_maximized */
            if (w) {
                if (win_host_opened(w) && w->stream_active) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                                  WL_TOPLEVEL_REQ_UNSET_MAXIMIZED, 0, 0, 0, 0);
                }
                if (win_has_configured(w)) send_win_configure(w);
            }
        } else if (op == 11) { /* set_fullscreen(output?) */
            (void)rd_u32(r);
            if (r->ok && w) {
                if (win_host_opened(w) && w->stream_active) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                                  WL_TOPLEVEL_REQ_SET_FULLSCREEN, 0, 0, 0, 0);
                }
                if (win_has_configured(w)) send_win_configure(w);
            }
        } else if (op == 12) { /* unset_fullscreen */
            if (w) {
                if (win_host_opened(w) && w->stream_active) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                                  WL_TOPLEVEL_REQ_UNSET_FULLSCREEN, 0, 0, 0, 0);
                }
                if (win_has_configured(w)) send_win_configure(w);
            }
        } else if (op == 13) { /* set_minimized */
            if (w && win_host_opened(w) && w->stream_active) {
                queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                              WL_TOPLEVEL_REQ_SET_MINIMIZED, 0, 0, 0, 0);
            }
        }
        break;
    }

    case OBJ_XDG_DIALOG_MGR:
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_xdg_dialog(new_id id, object toplevel) */
            uint32_t did = rd_u32(r), tid = rd_u32(r);
            if (!r->ok || !did) return;
            struct wl_win *w = toplevel_win_get(c, cidx, tid);
            if (!w) {
                send_error(c, 1, 0, "invalid toplevel for xdg_dialog_v1");
                return;
            }
            if (w->dialog_id != 0) {
                send_error(c, oid, 0, "already_used");
                return;
            }
            /* Store monotonic win_id in aux (never raw struct wl_win *) to prevent slot-reuse UAF/aliasing. */
            if (!obj_set(c, did, OBJ_XDG_DIALOG, 1, NULL, (uint32_t)w->win_id)) return;
            int prev_modal = win_effective_modal(c, w);
            w->dialog_id = did;
            w->dialog_modal = 0;
            int new_modal = win_effective_modal(c, w);
            if (win_host_opened(w) && new_modal != prev_modal) {
                queue_cb_ints(CB_MODAL, w->win_id, new_modal, 0, 0, 0, 0);
            }
        }
        break;

    case OBJ_XDG_DIALOG: {
        struct wl_win *w = find_win((int)o->aux);
        if (w && (w->client_idx != cidx || w->dialog_id != oid)) w = NULL;
        if (op == 0) { /* destroy */
            if (w) {
                w->dialog_id = 0;
                w->dialog_modal = 0;
                if (win_host_opened(w)) {
                    queue_cb_ints(CB_MODAL, w->win_id, win_effective_modal(c, w), 0, 0, 0, 0);
                }
            }
            obj_del(c, oid, 1);
        } else if (op == 1) { /* set_modal */
            if (w) {
                w->dialog_modal = 1;
                if (win_host_opened(w)) {
                    queue_cb_ints(CB_MODAL, w->win_id, WL_MODAL_EXPLICIT_TRUE, 0, 0, 0, 0);
                }
            }
        } else if (op == 2) { /* unset_modal */
            if (w) {
                w->dialog_modal = 0;
                if (win_host_opened(w)) {
                    queue_cb_ints(CB_MODAL, w->win_id, win_effective_modal(c, w), 0, 0, 0, 0);
                }
            }
        }
        break;
    }

    case OBJ_DECO_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_toplevel_decoration(id, toplevel) */
            uint32_t did = rd_u32(r), tid = rd_u32(r);
            if (!r->ok || !did) return;
            struct wl_win *w = toplevel_win_get(c, cidx, tid);
            if (!w) {
                send_error(c, 1, 0, "invalid toplevel for decoration");
                return;
            }
            if (w->deco_id != 0) {
                send_error(c, oid, 1, "already_constructed");
                return;
            }
            /* Store monotonic win_id in aux (never raw struct wl_win *) to prevent slot-reuse UAF/aliasing. */
            if (!obj_set(c, did, OBJ_DECO, 1, NULL, (uint32_t)w->win_id)) return;
            w->deco_id = did;
            w->deco_bound = 1;
            w->deco_client_req = WL_DECO_MODE_UNSET;
            uint8_t mode = win_negotiate_deco_mode(w);
            if (win_has_configured(w)) {
                struct msg_buf dm = {.n = 0};
                mb_u32(&dm, (uint32_t)mode);
                wl_send_raw(c, did, 0, dm.b, dm.n, -1); /* zxdg_toplevel_decoration_v1.configure */
                w->deco_mode_sent = mode;
                xdg_surface_send_configure_locked(c, w->xdg);
            }
            if (win_host_opened(w)) {
                queue_cb_ints(CB_DECO_MODE, w->win_id, 1,
                              (int32_t)w->deco_client_req, (int32_t)mode, 0, 0);
            }
        }
        break;

    case OBJ_DECO: {
        struct wl_win *w = find_win((int)o->aux);
        if (w && (w->client_idx != cidx || w->deco_id != oid)) w = NULL;
        if (op == 0) { /* destroy */
            if (w) {
                w->deco_id = 0;
                w->deco_bound = 0;
                w->deco_client_req = WL_DECO_MODE_UNSET;
                w->deco_mode_sent = WL_DECO_MODE_UNSET;
                if (win_host_opened(w)) {
                    queue_cb_ints(CB_DECO_MODE, w->win_id, 0,
                                  WL_DECO_MODE_UNSET, WL_DECO_MODE_UNSET, 0, 0);
                }
            }
            obj_del(c, oid, 1);
        } else if (op == 1 || op == 2) { /* set_mode / unset_mode */
            uint32_t req = op == 1 ? rd_u32(r) : WL_DECO_MODE_UNSET;
            if (!r->ok) return;
            if (op == 1 && req != WL_DECO_MODE_CLIENT && req != WL_DECO_MODE_SERVER) {
                send_error(c, oid, ZXDG_TOPLEVEL_DECORATION_V1_ERROR_BAD_MODE, "invalid decoration mode");
                return;
            }
            if (w) {
                w->deco_client_req = (uint8_t)req;
                uint8_t mode = win_negotiate_deco_mode(w);
                /* Before initial layout the role configure carries this mode. */
                if (win_has_configured(w)) {
                    struct msg_buf dm = {.n = 0};
                    mb_u32(&dm, mode);
                    wl_send_raw(c, oid, 0, dm.b, dm.n, -1);
                    w->deco_mode_sent = mode;
                    xdg_surface_send_configure_locked(c, w->xdg);
                }
                if (win_host_opened(w)) {
                    queue_cb_ints(CB_DECO_MODE, w->win_id, 1, (int32_t)req, (int32_t)mode, 0, 0);
                }
            }
        }
        break;
    }

    default:
        break;
    }
}

void dispatch_subcomp(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    switch (o->type) {
    case OBJ_SUBCOMP:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_subsurface(id, surface, parent) */
            uint32_t id = rd_u32(r), sid = rd_u32(r), pid = rd_u32(r);
            if (!r->ok || !id) return;
            struct wl_surf *s = surf_get(c, sid);
            struct wl_surf *ps = surf_get(c, pid);
            if (!s || s->has_role || s->xdg.id != 0 || sid == pid) { send_error(c, oid, 0, "bad_surface"); return; }
            if (!ps) { send_error(c, oid, 1, "bad_parent"); return; }
            /* Reject cycles where parent is already a descendant of surface */
            struct wl_surf *anc = ps;
            for (int d = 0; d < MAX_SUB_DEPTH && anc && anc->sub; d++) {
                if (anc->sub->parent_id == sid) { send_error(c, oid, 0, "bad_surface"); return; }
                anc = surf_get(c, anc->sub->parent_id);
            }
            struct wl_sub *sub = calloc(1, sizeof(*sub));
            if (!sub) { send_error(c, 1, 2, "oom"); return; }
            sub->id = id; sub->surf_id = sid; sub->parent_id = pid; sub->sync = 1;
            if (ps->p_stack.n == 0) {
                if (!slist_insert(&ps->p_stack, 0, pid)) { free(sub); send_error(c, 1, 2, "oom"); return; }
            }
            if (!slist_insert(&ps->p_stack, ps->p_stack.n, sid)) { free(sub); send_error(c, 1, 2, "oom"); return; }
            ps->stack_dirty = 1;
            cursor_surf_clear_staging(c, s);
            s->sub = sub;
            s->has_role = 1;
            if (!obj_set(c, id, OBJ_SUBSURFACE, 1, sub, sid)) {
                sub_detach_and_free(c, sub);
                return;
            }
            send_frac_scale(c, s);
        }
        break;
    case OBJ_SUBSURFACE: {
        struct wl_sub *sub = (struct wl_sub *)o->ptr;
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
            sub_detach_and_free(c, sub);
        } else if (sub && sub->surf_id) {
            if (op == 1) { /* set_position(x, y) */
                int32_t x = rd_i32(r), y = rd_i32(r);
                if (r->ok) { sub->p_x = x; sub->p_y = y; sub->has_p_pos = 1; }
            } else if (op == 2 || op == 3) { /* place_above / place_below(sibling) */
                uint32_t sib = rd_u32(r);
                if (!r->ok) return;
                struct wl_surf *ps = surf_get(c, sub->parent_id);
                if (!ps) break;
                int si = slist_find(&ps->p_stack, sib);
                int ci = slist_find(&ps->p_stack, sub->surf_id);
                if (si < 0 || ci < 0) { send_error(c, oid, 0, "bad_surface"); return; }
                if (sib != sub->surf_id) {
                    slist_remove(&ps->p_stack, sub->surf_id);
                    si = slist_find(&ps->p_stack, sib);
                    slist_insert(&ps->p_stack, op == 2 ? si + 1 : si, sub->surf_id);
                    ps->stack_dirty = 1;
                }
            } else if (op == 4) { /* set_sync */
                sub->sync = 1;
            } else if (op == 5) { /* set_desync */
                struct wl_surf *s = surf_get(c, sub->surf_id);
                int was = s ? sub_is_eff_sync(c, s) : 0;
                sub->sync = 0;
                if (s && was && !sub_is_eff_sync(c, s)) {
                    uint32_t snap_sid = s->id;
                    int flushed = 0;
                    if (sub->has_cached) {
                        flushed = 1;
                        apply_sub_cached(c, cidx, s, 0);
                        if (!c->in_use || c->dead) return;
                        s = surf_get(c, snap_sid);
                    }
                    if (s) flush_desync_child_caches(c, cidx, s, 0);
                    if (flushed && c->in_use && !c->dead) {
                        s = surf_get(c, snap_sid);
                        if (s) pointer_rehit_test_surf_tree_locked(c, s);
                    }
                }
            }
        }
        break;
    }
    default:
        break;
    }
}
