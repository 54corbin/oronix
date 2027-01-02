/*
 * Present wlroots 0.20.3 SHM and single-plane DMA-BUF buffers to wlgpu.
 * Single-threaded with the wlroots event loop; no global locks or WM callbacks.
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#ifndef WLR_USE_UNSTABLE
#define WLR_USE_UNSTABLE
#endif

#include "present.h"
#include "wlbridge_priv.h"
#include <wlr/types/wlr_compositor.h>
#include <math.h>

#include <drm_fourcc.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdint.h>
#include <stdlib.h>
#include <wlr/types/wlr_linux_dmabuf_v1.h>
#include <unistd.h>
#include <wayland-server-core.h>
#include <wlr/types/wlr_buffer.h>
#include <wlr/util/addon.h>

struct up_inflight {
    struct up_layer *layer;
    struct up_inflight *next;
    struct wlr_buffer *buffer;
    struct wl_event_source *source;
    int fence_fd;
};

static int fence_signaled(int fd) {
    if (fd < 0) return 0;
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    int rc;
    do {
        rc = poll(&pfd, 1, 0);
    } while (rc < 0 && errno == EINTR);
    return rc == 1 && pfd.revents == POLLIN;
}

static int on_fence(int fd, uint32_t mask, void *data) {
    (void)fd;
    struct up_inflight *f = data;
    struct up_layer *layer = f->layer;

    if ((mask & (WL_EVENT_ERROR | WL_EVENT_HANGUP)) || !(mask & WL_EVENT_READABLE)) {
        wlgpu_wait_idle();
    }

    struct up_inflight **pp = &layer->inflight;
    while (*pp && *pp != f) pp = &(*pp)->next;
    if (*pp == f) *pp = f->next;

    wl_event_source_remove(f->source);
    close(f->fence_fd);
    struct wlr_buffer *buf = f->buffer;
    free(f);
    wlr_buffer_unlock(buf);
    return 0;
}

struct crop {
    int x, y, w, h;
    bool opaque;
};

static int present_shm(struct up_layer *layer, struct wlr_buffer *buffer,
                       ANativeWindow *nw, int x, int y, int w, int h, int z, float hz, struct crop crop) {
    if (!wlgpu_win_ensure(&layer->gpu)) return -1;
    void *pixels;
    uint32_t format;
    size_t stride;
    if (!wlr_buffer_begin_data_ptr_access(buffer, WLR_BUFFER_DATA_PTR_ACCESS_READ,
                                          &pixels, &format, &stride)) return -1;
    int rc = -1;
    if ((format == DRM_FORMAT_XRGB8888 || format == DRM_FORMAT_ARGB8888) &&
        stride >= (size_t)buffer->width * 4 && stride <= UINT32_MAX) {
        rc = wlgpu_present_shm(layer->gpu, wlgpu_win_detach_gen(layer->gpu), nw,
                               x, y, w, h, z, hz, format == DRM_FORMAT_XRGB8888 || crop.opaque,
                               pixels, stride, buffer->width, buffer->height,
                               crop.x, crop.y, crop.w, crop.h);
    }
    wlr_buffer_end_data_ptr_access(buffer);
    // Failure to attach a new Android target is transient. SIGBUS is not.
    return rc == 1 ? 1 : rc == -1 ? -1 : 0;
}

static struct wlgpu_buf *import_buffer(const struct wlr_dmabuf_attributes *dm) {
    if (dm->n_planes != 1 || dm->width <= 0 || dm->height <= 0 ||
        (uint64_t)dm->stride[0] < (uint64_t)dm->width * 4 ||
        (dm->modifier != WLGPU_MOD_LINEAR &&
         (dm->modifier != WLGPU_MOD_QCOM_COMPRESSED || !wlgpu_has_ubwc()))) return NULL;
    int fd = fcntl(dm->fd[0], F_DUPFD_CLOEXEC, 0);
    if (fd < 0) return NULL;
    return wlgpu_import_dmabuf(fd, dm->width, dm->height, dm->offset[0], dm->stride[0],
                               dm->format, dm->modifier);
}

struct dma_import {
    struct wlr_addon addon;
    struct wlgpu_buf *gpu;
};

static void destroy_import(struct wlr_addon *addon) {
    struct dma_import *cache = wl_container_of(addon, cache, addon);
    wlr_addon_finish(addon);
    wlgpu_free_dmabuf(cache->gpu);
    free(cache);
}

static const struct wlr_addon_interface import_impl = { .name = "wlgpu", .destroy = destroy_import };

/* Validate before publishing the wl_buffer. The addon lives through all
 * submissions and retries, including the last outstanding fence. */
bool up_check_dmabuf(struct wlr_dmabuf_v1_buffer *buffer, void *data) {
    (void)data;
    struct dma_import *cache = calloc(1, sizeof(*cache));
    if (!cache) return false;
    cache->gpu = import_buffer(&buffer->attributes);
    if (!cache->gpu) { free(cache); return false; }
    wlr_addon_init(&cache->addon, &buffer->base.addons, NULL, &import_impl);
    return true;
}

static int present_dmabuf(struct up_layer *layer, struct wl_event_loop *loop,
                          struct wlr_buffer *buffer, const struct wlr_dmabuf_attributes *dm,
                          ANativeWindow *nw, int x, int y, int w, int h, int z, float hz, struct crop crop) {
    int opaque;
    if (dm->format == DRM_FORMAT_XRGB8888 || dm->format == DRM_FORMAT_XBGR8888) opaque = 1;
    else if (dm->format == DRM_FORMAT_ARGB8888 || dm->format == DRM_FORMAT_ABGR8888) opaque = 0;
    else return -1;

    if (!wlgpu_win_ensure(&layer->gpu)) return -1;
    struct wlr_addon *addon = wlr_addon_find(&buffer->addons, NULL, &import_impl);
    if (!addon) return -1;
    struct dma_import *cache = wl_container_of(addon, cache, addon);
    uint32_t gen = wlgpu_win_detach_gen(layer->gpu);
    int done_fd = -1;
    int rc = wlgpu_present_rect_try(layer->gpu, gen, nw, x, y, w, h, z, hz,
                                    opaque || crop.opaque, crop.x, crop.y, crop.w, crop.h, cache->gpu, 3, &done_fd);
    if (rc == WLGPU_PRESENT_BUSY) return 0;
    if (rc == 1 && done_fd < 0) return 1;
    struct up_inflight *f = rc == 1 && done_fd >= 0 ? calloc(1, sizeof(*f)) : NULL;
    if (f) {
        f->layer = layer;
        f->fence_fd = done_fd;
        f->source = wl_event_loop_add_fd(loop, done_fd, WL_EVENT_READABLE, on_fence, f);
    }
    if (!f || !f->source) {
        // The GPU may still be reading even if exporting or waiting for a fence failed.
        free(f);
        wlgpu_wait_idle();
        if (done_fd >= 0) close(done_fd);
        return rc == 1 ? 1 : 0;
    }
    f->buffer = wlr_buffer_lock(buffer);
    f->next = layer->inflight;
    layer->inflight = f;
    return 1;
}

int up_present(struct up_layer *layer, struct wl_event_loop *loop,
               struct wlr_surface *surface, struct wlr_buffer *buffer, ANativeWindow *nw,
               int x, int y, int w, int h, int z, float hz) {
    if (!layer || !loop || !buffer || !nw || w <= 0 || h <= 0 ||
        buffer->width <= 0 || buffer->height <= 0) {
        return -1;
    }

    struct crop crop = {0};
    if (surface->current.viewport.has_src) {
        struct wlr_fbox box;
        wlr_surface_get_buffer_source_box(surface, &box);
        crop.x = floor(box.x);
        crop.y = floor(box.y);
        crop.w = ceil(box.x + box.width) - crop.x;
        crop.h = ceil(box.y + box.height) - crop.y;
    }
    pixman_box32_t area = {0, 0, surface->current.width, surface->current.height};
    crop.opaque = pixman_region32_contains_rectangle(&surface->opaque_region, &area) == PIXMAN_REGION_IN;
    struct wlr_dmabuf_attributes dm;
    if (wlr_buffer_get_dmabuf(buffer, &dm)) {
        layer->mode = WL_HUD_MODE_DMABUF;
        return present_dmabuf(layer, loop, buffer, &dm, nw, x, y, w, h, z, hz, crop);
    }

    layer->mode = WL_HUD_MODE_SC_SHM;
    return present_shm(layer, buffer, nw, x, y, w, h, z, hz, crop);
}

void up_retire(struct up_layer *layer) {
    struct up_inflight *list = layer->inflight;
    layer->inflight = NULL;
    for (struct up_inflight *f = list; f; f = f->next) {
        if (!fence_signaled(f->fence_fd)) {
            wlgpu_wait_idle();
            break;
        }
    }
    wlgpu_win_destroy(&layer->gpu);
    while (list) {
        struct up_inflight *next = list->next;
        wl_event_source_remove(list->source);
        close(list->fence_fd);
        wlr_buffer_unlock(list->buffer);
        free(list);
        list = next;
    }
}
