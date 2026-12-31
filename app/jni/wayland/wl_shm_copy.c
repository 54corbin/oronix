/* The service thread holds wlroots read access until the upload returns. */
#include "wlgpu.h"
#include <string.h>
#include <wlr/types/wlr_shm.h>

int wl_shm_copy_bgra(uint32_t *dst_base, uint32_t dst_stride_px,
                     const uint8_t *src_base, uint32_t src_stride,
                     uint32_t w, uint32_t h, int opaque) {
    uint32_t alpha = opaque ? 0xFF000000U : 0;
    for (uint32_t y = 0; y < h; y++) {
        const uint8_t *restrict src = src_base + (size_t)y * src_stride;
        uint32_t *restrict dst = dst_base + (size_t)y * dst_stride_px;
        for (uint32_t x = 0; x < w; x++) {
            uint32_t p;
            memcpy(&p, src + (size_t)x * 4, sizeof(p)); // pool offsets need not be aligned
            dst[x] = (p & 0xFF00FF00U) | ((p & 0xFF0000U) >> 16) | ((p & 0xFFU) << 16) | alpha;
        }
    }
    return !wlr_shm_access_failed();
}
