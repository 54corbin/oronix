#ifndef ORONIX_WL_UPSTREAM_PRESENT_H
#define ORONIX_WL_UPSTREAM_PRESENT_H

#include <android/native_window.h>

struct wl_event_loop;
struct wlgpu_win;
struct wlr_buffer;
struct up_inflight;

/* Zero-initializable, embeddable presentation layer for one wlroots surface. */
struct up_layer {
    struct wlgpu_win *gpu;
    struct up_inflight *inflight;
    struct wlgpu_buf *staged; /* pending DMA import retained across BUSY */
};

/* Present a wlroots SHM or single-plane linear DMA-BUF to an Android window.
 * Returns 1 on present, 0 if busy (retry later), -1 on permanent failure. */
int up_present(struct up_layer *layer, struct wl_event_loop *loop,
               struct wlr_buffer *buffer, ANativeWindow *nw,
               int x, int y, int w, int h, int z, float hz);

/* Discard the import before replacing or releasing the pending buffer. */
void up_discard(struct up_layer *layer);

/* Drain any unfinished DMA reads, close fences, and release GPU/private state.
 * Leaves *layer zeroed and safe to reuse or destroy. */
void up_retire(struct up_layer *layer);

#endif
