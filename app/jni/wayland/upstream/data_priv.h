#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

struct wl_display;
struct wlr_seat;

enum {
    DATA_MAX_MIME_LEN = 96,
    DATA_MAX_PATH_LEN = 256,
    DATA_IO_BUDGET    = 256 * 1024,
    DATA_FILE_CHUNK   = 32768,
    DATA_MAX_WRITES   = 16,
};

enum data_cmd_domain {
    DATA_DOM_CLIP,
    DATA_DOM_DND,
};

struct data_cmd_hdr {
    enum data_cmd_domain domain;
};

/* Shared data coordinator helpers (data.c). */
bool up_data_post(int win_id, void *cmd);
void up_data_write_mem(int fd, const uint8_t *data, size_t len);
void up_data_write_file(int fd, const char *path);

/* Clipboard, primary-selection, data-control, and Box64 policy (clipboard.c). */
bool up_clip_init(struct wl_display *display, struct wlr_seat *seat);
void up_clip_apply(void *payload);
void up_clip_dispose(void *payload);
void up_clip_finish(void);

/* Android two-phase host->guest DnD and guest-drag cancellation (dnd.c). */
bool up_dnd_init(struct wl_display *display, struct wlr_seat *seat);
void up_dnd_apply(void *payload);
void up_dnd_dispose(void *payload);
void up_dnd_finish(void);
