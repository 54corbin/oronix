#ifndef ORONIX_WL_SHELL_H
#define ORONIX_WL_SHELL_H

#include "wl_wire.h"

#pragma GCC visibility push(hidden)

extern struct wl_win g_wins[MAX_WINS];

/* --- xdg_surface / toplevel / popup state predicates --- */

static inline int xdg_surface_is_mapped(const struct wl_xdg_surface *xs) {
    return xs != NULL && xs->stage == WL_XDG_STAGE_MAPPED;
}

static inline int xdg_surface_can_configure(const struct wl_xdg_surface *xs) {
    return xs != NULL && xs->stage >= WL_XDG_STAGE_AWAITING_CONFIGURE;
}

static inline int xdg_surface_has_configured(const struct wl_xdg_surface *xs) {
    return xs != NULL && xs->stage >= WL_XDG_STAGE_CONFIGURED;
}

static inline int xdg_surface_needs_initial_configure(const struct wl_xdg_surface *xs) {
    return xs != NULL && xs->stage == WL_XDG_STAGE_AWAITING_CONFIGURE;
}

static inline int win_host_opened(const struct wl_win *w) {
    return w != NULL && w->in_use && w->host_opened != 0;
}

static inline int win_can_configure(const struct wl_win *w) {
    return w != NULL && w->in_use && xdg_surface_can_configure(w->xdg);
}

static inline int win_needs_initial_configure(const struct wl_win *w) {
    return w != NULL && w->in_use && xdg_surface_needs_initial_configure(w->xdg);
}

static inline int win_has_configured(const struct wl_win *w) {
    return w != NULL && w->in_use && xdg_surface_has_configured(w->xdg);
}

static inline int win_is_mapped(const struct wl_win *w) {
    return w != NULL && w->in_use && xdg_surface_is_mapped(w->xdg);
}

static inline int win_has_valid_layout(const struct wl_win *w) {
    return w != NULL && w->in_use && w->phys_w > 0 && w->phys_h > 0;
}

static inline int popup_can_configure(const struct wl_popup *p) {
    return p != NULL && p->in_use && !p->done_sent && xdg_surface_can_configure(p->xdg);
}

static inline int popup_is_mapped(const struct wl_popup *p) {
    return p != NULL && p->in_use && !p->done_sent && xdg_surface_is_mapped(p->xdg);
}

static inline ANativeWindow *popup_host_nw(const struct wl_popup *p) {
    if (!p || !p->in_use || p->win_idx < 0 || p->win_idx >= MAX_WINS) return NULL;
    struct wl_win *w = &g_wins[p->win_idx];
    return win_is_mapped(w) ? w->nw : NULL;
}

/* wl_shell.c */
struct wl_win *find_mapped_win(int win_id);
void xdg_surface_reset_queue(struct wl_xdg_surface *xs);
void xdg_surface_send_configure_locked(struct wl_client *c, struct wl_xdg_surface *xs);
void send_decoration_configure(struct wl_client *c, struct wl_win *w, uint32_t mode);
void xdg_surface_ack_configure_locked(struct wl_client *c, struct wl_xdg_surface *xs, uint32_t serial);
void xdg_surface_unmap_reset_locked(struct wl_xdg_surface *xs);
void win_map_content_locked(struct wl_win *w);
void win_unmap_content_locked(struct wl_win *w);
void xdg_popup_unmap_content_locked(struct wl_popup *p);
int surf_enter_output(struct wl_client *c, struct wl_surf *s);
struct wl_win *find_win(int win_id);
struct wl_popup *find_popup(int popup_id);
int find_win_idx_for_surf(struct wl_client *c, uint32_t sid);
int win_effective_modal(const struct wl_client *c, const struct wl_win *w);
int32_t win_eff_scale120(struct wl_client *c, const struct wl_win *w);
int32_t win_v2d_x(const struct wl_win *w, int32_t v);
int32_t win_v2d_y(const struct wl_win *w, int32_t v);
void win_rect_v2d(const struct wl_win *w, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
float win_d2v_x(const struct wl_win *w, float d);
float win_d2v_y(const struct wl_win *w, float d);
int win_root_disp_rect(struct wl_client *c, const struct wl_win *w, const struct wl_surf *s, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
int32_t client_agreed_output_scale(struct wl_client *c);
void sync_client_output_scale(struct wl_client *c);
int find_surf_host(struct wl_client *c, struct wl_surf *s, struct surf_host *h);
int surf_log_size(const struct wl_surf *s, int32_t *lw, int32_t *lh);
int surf_validate_viewport(struct wl_client *c, const struct wl_surf *s, uint32_t eff_bw, uint32_t eff_bh);
static inline void surf_buf_src_rect(const struct wl_surf *s,
                                     int32_t *sx, int32_t *sy, int32_t *sw, int32_t *sh) {
    if (!s || s->c_sw <= 0 || s->c_sh <= 0) {
        *sx = *sy = *sw = *sh = 0;
        return;
    }
    int64_t sc = s->scale > 0 ? (int64_t)s->scale : 1;
    int64_t x0 = ((int64_t)s->c_sx * sc) >> 8;
    int64_t y0 = ((int64_t)s->c_sy * sc) >> 8;
    int64_t x1 = (((int64_t)s->c_sx + (int64_t)s->c_sw) * sc + 128LL) >> 8;
    int64_t y1 = (((int64_t)s->c_sy + (int64_t)s->c_sh) * sc + 128LL) >> 8;
    int64_t w = x1 - x0;
    int64_t h = y1 - y0;
    if (w < 1) w = 1;
    if (h < 1) h = 1;
    *sx = (int32_t)x0;
    *sy = (int32_t)y0;
    *sw = (int32_t)w;
    *sh = (int32_t)h;
}
int root_phys_rect(const struct wl_surf *s, int32_t s120, int32_t host_w, int32_t host_h, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
void send_frac_scale(struct wl_client *c, struct wl_surf *s);
void send_win_configure(struct wl_win *w);
void win_mailbox_discard(struct wl_client *c, struct wl_win *w, int send_release);
void on_win_eff_scale_changed(struct wl_client *c, struct wl_win *w, struct wl_surf *root);
void destroy_win(struct wl_win *w, int notify_java);
void send_output_info(struct wl_client *c, uint32_t oid, uint8_t ver);
void broadcast_output_info_locked(int scale_changed);

/* wl_present.c */
int present_shm_unlocked(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                         int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                         int32_t z_order, float hz, struct shm_buf *b,
                         int32_t sx, int32_t sy, int32_t sw, int32_t sh);

/* wl_subsurface.c */
enum sub_pres_rc {
    SUB_PRES_FAILED = 0,
    SUB_PRES_OK,
    SUB_PRES_MAILBOX,
    SUB_PRES_HELD,
    SUB_PRES_UNMAPPED,
};
extern int g_nsub_mbs;
void sub_release_held(struct wl_client *c, struct wl_sub *sub, const struct shm_buf *replacement);
void sub_mailbox_discard(struct wl_client *c, struct wl_sub *sub, int send_release);
void drain_sub_mailboxes(void);
void slist_remove(struct wl_sub_list *l, uint32_t id);
int slist_find(const struct wl_sub_list *l, uint32_t id);
int slist_insert(struct wl_sub_list *l, int pos, uint32_t id);
int sub_is_eff_sync(struct wl_client *c, struct wl_surf *s);
int sub_in_committed_tree(struct wl_client *c, struct wl_surf *s);
void send_tree_frac_scale(struct wl_client *c, struct wl_surf *s, int depth);
void restack_and_sync_tree(struct wl_client *c, struct wl_surf *root, int send_scale);
void collect_detach_sub_tree(struct wl_client *c, struct wl_surf *s, struct gw_list *out, int depth);
void detach_sub_tree(struct wl_client *c, struct wl_surf *s, int depth);
void flush_attached_subs(struct wl_client *c, int cidx, struct wl_surf *s, int depth);
int surf_tree_has_frame_cb(struct wl_client *c, struct wl_surf *s, int depth);
void fire_tree_frames(struct wl_client *c, struct wl_surf *s, uint32_t time_ms,
                      const struct wl_pres_info *pi, int depth);
void pres_discard_tree(struct wl_client *c, struct wl_surf *s, int include_pending, int depth);
void sub_detach_and_free(struct wl_client *c, struct wl_sub *sub);
enum sub_pres_rc present_sub_buffer(struct wl_client *c, int cidx, struct wl_surf *s, struct shm_buf *buf, uint32_t buf_id);
void sub_finish_pres_commit(struct wl_client *c, struct wl_surf *s, int has_buf, enum sub_pres_rc prc,
                            uint32_t *pfb, int *pn, int *need_pres_vsync);
void commit_child_subsurfaces(struct wl_client *c, int cidx, struct wl_surf *s, int depth);
void flush_desync_child_caches(struct wl_client *c, int cidx, struct wl_surf *s, int depth);
void apply_sub_cached(struct wl_client *c, int cidx, struct wl_surf *s, int depth);

/* wl_popup.c */
int popup_root_disp_rect(const struct wl_win *w, const struct wl_popup *p, const struct wl_surf *ps, int32_t s120, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
void place_popup(struct wl_popup *p, const struct xdg_pos *pos);
void popup_release_held(struct wl_client *c, struct wl_popup *p);
void dismiss_popup_tree_collect(int pidx, struct gw_list *det);
void dismiss_popup_tree(int pidx);
void send_popup_configure(struct wl_client *c, struct wl_popup *p);
void dismiss_win_popups(int win_idx);
int dismiss_win_grabbed_popups_collect(int win_idx, int keep_pidx, struct gw_list *det);
int dismiss_win_grabbed_popups(int win_idx, int keep_pidx);
void raise_popup_if_occluded(int pidx);
void destroy_popup(struct wl_popup *p, int notify_java);
int present_popup_buf(struct wl_client *c, int cidx, struct wl_popup *p, struct shm_buf *buf, uint32_t buf_id, int32_t sx, int32_t sy, int32_t sw, int32_t sh);
void sync_win_popup_z_orders(int wi);
void sync_win_popups_scale(struct wl_client *c, struct wl_win *w, int send_scale);

/* wl_dispatch_surface.c */
static inline int frame_cb_queue_empty(const struct wl_frame_cb_queue *q) {
    return !q || !q->head;
}
int frame_cb_queue_push(struct wl_frame_cb_queue *q, uint32_t cb_id);
void frame_cb_queue_splice(struct wl_frame_cb_queue *dst, struct wl_frame_cb_queue *src);
void frame_cb_queue_fire(struct wl_client *c, struct wl_frame_cb_queue *q, uint32_t time_ms);
void frame_cb_queue_cancel(struct wl_client *c, struct wl_frame_cb_queue *q);
void dispatch_surface(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);
void dispatch_xdg(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);
void dispatch_subcomp(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);

#pragma GCC visibility pop

#endif
