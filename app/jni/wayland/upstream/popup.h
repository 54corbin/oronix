#pragma once

#include <stdbool.h>

struct up_view;
struct window;
struct wlr_surface;
struct wlr_xdg_surface;
struct wlr_xdg_popup;

struct up_popups {
    struct wlr_xdg_popup *grab;
    bool reactive;
};

struct window *up_popup_owner(struct wlr_surface *surface);
void up_popup_init(struct wlr_xdg_popup *popup);
struct up_popups up_popup_update(const struct up_view *view);
void up_popup_dismiss(struct wlr_xdg_surface *base);
