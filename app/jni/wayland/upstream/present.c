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
#include <sys/mman.h>
#include <sys/stat.h>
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

static int present_shm(struct up_layer *layer, const struct wlr_shm_attributes *shm,
                       ANativeWindow *nw, int x, int y, int w, int h, int z, float hz, struct crop crop) {
    int opaque;
    if (shm->format == DRM_FORMAT_XRGB8888) opaque = 1;
    else if (shm->format == DRM_FORMAT_ARGB8888) opaque = 0;
    else return -1;

    if (shm->fd < 0 || shm->width <= 0 || shm->height <= 0 ||
        shm->stride <= 0 || shm->offset < 0 ||
        (uint64_t)shm->stride < (uint64_t)shm->width * 4ULL) {
        return -1;
    }

    long page_sz = sysconf(_SC_PAGESIZE);
    if (page_sz <= 0) return -1;
    uint64_t page = (uint64_t)page_sz;
    uint64_t off = (uint64_t)shm->offset;
    uint64_t delta = off % page;
    uint64_t map_off = off - delta;
    uint64_t span = (uint64_t)(shm->height - 1) * (uint64_t)shm->stride +
                    (uint64_t)shm->width * 4ULL;
    if (span > (uint64_t)SIZE_MAX - delta || off > (uint64_t)INT64_MAX - span) {
        return -1;
    }

    struct stat st;
    if (fstat(shm->fd, &st) == 0 && S_ISREG(st.st_mode) &&
        (st.st_size < 0 || (uint64_t)st.st_size < off + span)) {
        return -1;
    }

    /* Map the backing FD read-only directly; never nest wlroots' and wlgpu's SIGBUS guards. */
    size_t map_len = (size_t)(delta + span);
    void *map = mmap(NULL, map_len, PROT_READ, MAP_SHARED, shm->fd, (off_t)map_off);
    if (map == MAP_FAILED) return -1;

    if (!wlgpu_win_ensure(&layer->gpu)) {
        munmap(map, map_len);
        return -1;
    }

    uint32_t gen = wlgpu_win_detach_gen(layer->gpu);
    int rc = wlgpu_present_shm(layer->gpu, gen, nw, x, y, w, h, z, hz, opaque || crop.opaque,
                               (const uint8_t *)map + delta,
                               (uint32_t)shm->stride,
                               (uint32_t)shm->width, (uint32_t)shm->height,
                               crop.x, crop.y, crop.w, crop.h);
    munmap(map, map_len);
    // Failure to attach a new Android target is transient. SIGBUS is not.
    return rc == 1 ? 1 : rc == -1 ? -1 : 0;
}

/* wlroots calls its check hook before allocating the wl_buffer. Validate
 * creation there, then keep the rendering import with the actual buffer.
 * A fence holds the buffer, so the addon outlives every in-flight read. */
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

bool up_check_dmabuf(struct wlr_dmabuf_attributes *dm, void *data) {
    (void)data;
    struct wlgpu_buf *test = import_buffer(dm);
    if (!test) return false;
    wlgpu_free_dmabuf(test);
    return true;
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

static struct wlgpu_buf *get_import(struct wlr_buffer *buffer, const struct wlr_dmabuf_attributes *dm) {
    static const struct wlr_addon_interface impl = { .name = "wlgpu", .destroy = destroy_import };
    struct wlr_addon *addon = wlr_addon_find(&buffer->addons, NULL, &impl);
    struct dma_import *cache;
    if (addon) {
        cache = wl_container_of(addon, cache, addon);
        return cache->gpu;
    }
    cache = calloc(1, sizeof(*cache));
    if (!cache) return NULL;
    cache->gpu = import_buffer(dm);
    if (!cache->gpu) { free(cache); return NULL; }
    wlr_addon_init(&cache->addon, &buffer->addons, NULL, &impl);
    return cache->gpu;
}

static int present_dmabuf(struct up_layer *layer, struct wl_event_loop *loop,
                          struct wlr_buffer *buffer, const struct wlr_dmabuf_attributes *dm,
                          ANativeWindow *nw, int x, int y, int w, int h, int z, float hz, struct crop crop) {
    int opaque;
    if (dm->format == DRM_FORMAT_XRGB8888 || dm->format == DRM_FORMAT_XBGR8888) opaque = 1;
    else if (dm->format == DRM_FORMAT_ARGB8888 || dm->format == DRM_FORMAT_ABGR8888) opaque = 0;
    else return -1;

    if (!wlgpu_win_ensure(&layer->gpu)) return -1;
    struct wlgpu_buf *imported = get_import(buffer, dm);
    if (!imported) return -1;
    uint32_t gen = wlgpu_win_detach_gen(layer->gpu);
    int done_fd = -1;
    int rc = wlgpu_present_rect_try(layer->gpu, gen, nw, x, y, w, h, z, hz,
                                    opaque || crop.opaque, crop.x, crop.y, crop.w, crop.h, imported, 3, &done_fd);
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
    struct wlr_shm_attributes shm;
    if (wlr_buffer_get_shm(buffer, &shm)) {
        layer->mode = WL_HUD_MODE_SC_SHM;
        return present_shm(layer, &shm, nw, x, y, w, h, z, hz, crop);
    }

    struct wlr_dmabuf_attributes dm;
    if (wlr_buffer_get_dmabuf(buffer, &dm)) {
        layer->mode = WL_HUD_MODE_DMABUF;
        return present_dmabuf(layer, loop, buffer, &dm, nw, x, y, w, h, z, hz, crop);
    }

    return -1;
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
