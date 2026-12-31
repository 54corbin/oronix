#pragma once
#include <stdint.h>

#define WL_VIRT_MOD_SHIFT 0x01U
#define WL_VIRT_MOD_CTRL  0x04U
#define WL_VIRT_MOD_ALT   0x08U
#define WL_VIRT_MOD_SUPER 0x40U
#define WL_VIRT_MOD_MASK  (WL_VIRT_MOD_SHIFT | WL_VIRT_MOD_CTRL | WL_VIRT_MOD_ALT | WL_VIRT_MOD_SUPER)
#define WL_VIRT_MOD_COUNT 4

struct virt_mod_entry {
    uint32_t bit;
    uint32_t left_key;
    uint32_t right_key;
};

static const struct virt_mod_entry k_virt_mods[WL_VIRT_MOD_COUNT] = {
    { WL_VIRT_MOD_CTRL,  29U,  97U  },
    { WL_VIRT_MOD_SHIFT, 42U,  54U  },
    { WL_VIRT_MOD_ALT,   56U,  100U },
    { WL_VIRT_MOD_SUPER, 125U, 126U },
};

static inline int virt_mod_index_for_key(uint32_t key) {
    for (int m = 0; m < WL_VIRT_MOD_COUNT; m++) {
        if (k_virt_mods[m].left_key == key || k_virt_mods[m].right_key == key) return m;
    }
    return -1;
}
