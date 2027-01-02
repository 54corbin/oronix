/* wlroots owns positioner rules, scheduled geometry and configure tokens.
 * Oronix supplies the visible canvas and tracks its changes per popup. */
#include "popup.h"
#include "devices.h"
#include <math.h>
#include <stdlib.h>
#include <wlr/types/wlr_xdg_shell.h>

struct placement {
    struct wlr_xdg_popup *popup;
    struct wl_listener reposition, destroy;
    struct wlr_box constraint;
};

struct window *up_popup_owner(struct wlr_surface *surface) {
    while (surface) {
        struct wlr_xdg_surface *xdg = wlr_xdg_surface_try_from_wlr_surface(surface);
        if (!xdg) return NULL;
        if (xdg->role == WLR_XDG_SURFACE_ROLE_TOPLEVEL) return xdg->data;
        if (xdg->role != WLR_XDG_SURFACE_ROLE_POPUP || !xdg->popup) return NULL;
        surface = xdg->popup->parent;
    }
    return NULL;
}

/* Invert the same transform used for presentation, including CSD shadows,
 * centered dialogs and the desktop WM's placement on the output. */
static struct wlr_box bounds(const struct up_view *v) {
    struct up_stage st = up_stage(v->id);
    if (st.canvas_w <= 0 || st.canvas_h <= 0)
        st = (struct up_stage){ .canvas_w = v->w, .canvas_h = v->h };
    double mx = st.w > 0 ? (double)st.w / v->w : 1;
    double my = st.h > 0 ? (double)st.h / v->h : 1;
    int x = lround((-(double)st.x / mx - v->ox) / v->dx);
    int y = lround((-(double)st.y / my - v->oy) / v->dy);
    int right = lround((((double)st.canvas_w - st.x) / mx - v->ox) / v->dx);
    int bottom = lround((((double)st.canvas_h - st.y) / my - v->oy) / v->dy);
    return (struct wlr_box){ x, y, right > x ? right - x : 1, bottom > y ? bottom - y : 1 };
}

static void place(struct placement *p) {
    struct wlr_xdg_popup *popup = p->popup;
    struct window *w = up_popup_owner(popup->parent);
    if (w) {
        struct up_view v = up_window_view(w);
        if (v.w > 0 && v.h > 0) {
            struct wlr_box box = bounds(&v);
            wlr_xdg_popup_unconstrain_from_box(popup, &box);
            return;
        }
    }
    wlr_xdg_surface_schedule_configure(popup->base);
}

static void reposition(struct wl_listener *l, void *data) {
    (void)data;
    struct placement *p = wl_container_of(l, p, reposition);
    p->constraint = (struct wlr_box){0};
    place(p);
}

static void destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct placement *p = wl_container_of(l, p, destroy);
    p->popup->base->data = NULL;
    wl_list_remove(&p->reposition.link);
    wl_list_remove(&p->destroy.link);
    free(p);
}

void up_popup_init(struct wlr_xdg_popup *popup) {
    struct placement *p = popup->base->data;
    if (!p) {
        p = calloc(1, sizeof(*p));
        if (!p) { wl_resource_post_no_memory(popup->resource); return; }
        popup->base->data = p;
        p->popup = popup;
        p->reposition.notify = reposition;
        p->destroy.notify = destroy;
        wl_signal_add(&popup->events.reposition, &p->reposition);
        wl_signal_add(&popup->events.destroy, &p->destroy);
    }
    place(p);
}

static void visit(struct wlr_xdg_surface *parent, const struct up_view *v,
                  struct up_popups *state, struct wlr_box *box) {
    struct wlr_xdg_popup *popup;
    wl_list_for_each(popup, &parent->popups, link) {
        if (!popup->base->surface->mapped) continue;
        visit(popup->base, v, state, box);
        if (!state->grab && popup->seat && wlr_seat_keyboard_has_grab(popup->seat)) state->grab = popup;
        struct placement *p = popup->base->data;
        if (!p || !popup->current.reactive || v->w <= 0 || v->h <= 0) continue;
        if (!state->reactive) *box = bounds(v);
        state->reactive = true;

        // current.reactive only becomes true on the acknowledged commit.
        // Evaluate then even if the parent moved before the first frame.
        int tx, ty;
        wlr_xdg_popup_get_toplevel_coords(popup, 0, 0, &tx, &ty);
        struct wlr_box local = { box->x - tx, box->y - ty, box->width, box->height };
        if (wlr_box_equal(&p->constraint, &local)) continue;
        p->constraint = local;
        struct wlr_box next;
        wlr_xdg_positioner_rules_get_geometry(&popup->scheduled.rules, &next);
        wlr_xdg_positioner_rules_unconstrain_box(&popup->scheduled.rules, &local, &next);
        if (!wlr_box_equal(&popup->scheduled.geometry, &next)) {
            popup->scheduled.geometry = next;
            wlr_xdg_surface_schedule_configure(popup->base);
        }
    }
}

struct up_popups up_popup_update(const struct up_view *v) {
    struct up_popups state = {0};
    struct wlr_box box;
    visit(v->base, v, &state, &box);
    return state;
}

void up_popup_dismiss(struct wlr_xdg_surface *base) {
    struct wlr_xdg_popup *popup, *tmp;
    wl_list_for_each_safe(popup, tmp, &base->popups, link) {
        if (popup->seat) wlr_xdg_popup_destroy(popup);
        else up_popup_dismiss(popup->base);
    }
}
