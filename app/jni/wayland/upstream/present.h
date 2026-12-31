#ifndef ORONIX_WL_UPSTREAM_PRESENT_H
#define ORONIX_WL_UPSTREAM_PRESENT_H

#include <android/native_window.h>
#include <stdbool.h>

struct wl_event_loop;
struct wlgpu_win;
struct wlr_buffer;
struct wlr_surface;
struct up_inflight;
struct wlr_dmabuf_attributes;

/* Zero-initializable, embeddable presentation layer for one wlroots surface. */
struct up_layer {
    struct wlgpu_win *gpu;
    unsigned mode;
    struct up_inflight *inflight;
};

/* Present a wlroots SHM or single-plane DMA-BUF to an Android window.
 * Returns 1 on present, 0 if busy (retry later), -1 on permanent failure. */
int up_present(struct up_layer *layer, struct wl_event_loop *loop,
               struct wlr_surface *surface, struct wlr_buffer *buffer, ANativeWindow *nw,
               int x, int y, int w, int h, int z, float hz);

bool up_check_dmabuf(struct wlr_dmabuf_attributes *attrs, void *data);

/* Drain any unfinished DMA reads, close fences, and release GPU/private state.
 * Leaves *layer zeroed and safe to reuse or destroy. */
void up_retire(struct up_layer *layer);

#endif
