#ifndef ORONIX_WL_CLIENT_DEVICE_HOST_H
#define ORONIX_WL_CLIENT_DEVICE_HOST_H

#include <stdint.h>

struct dev_gpu_stats {
    int present_rgba;
    int cursor_move;
    int destroy;
    int present_shm;
    int present_try;
    int last_rgba_target;
    int last_rgba_dx, last_rgba_dy, last_rgba_dw, last_rgba_dh;
    uint32_t last_rgba_w, last_rgba_h, last_rgba_first_px, last_rgba_center_px, last_rgba_nz;
    int last_rgba_premul_ok;
    int last_move_target;
    int last_move_dx, last_move_dy, last_move_dw, last_move_dh, last_move_visible;
    int desk_soft_vis;
    float desk_soft_x, desk_soft_y;
};

struct dev_caps {
    int touch, tablet, gestures, pinch, constraint, locked;
};

const char *dev_host_start(void);
void dev_host_open(void);
void dev_host_bind(int target_tag, int width, int height, int scale);
void dev_host_focus(int focused);
void dev_host_stop(void);

void dev_host_soft_cursor(int enabled);
void dev_host_tablet_mode(int mode);
void dev_host_pointer(int kind, int ms, float x, float y, int arg);
void dev_host_pointer_delta(int ms, float dx, float dy);
void dev_host_pointer_relative(float dx, float dy, int64_t us);
void dev_host_pointer_unlock(void);
int dev_host_cursor_pos(float *x, float *y);

void dev_host_desktop_open(int cur_target_tag);
void dev_host_desktop_replace(int cur_target_tag);
void dev_host_desktop_cursor(float x, float y, int shape, int visible);
void dev_host_desktop_close(void);

void dev_host_touch(int kind, int ms, int pid, float x, float y);
void dev_host_touch_logical(int action, int ms, int pid, float x, float y);
void dev_host_tablet(int kind, int tool, int ms, float x, float y,
                     float pressure, float dist, float tx, float ty, int buttons);
void dev_host_gesture(int kind, int phase, int ms, int fingers,
                      float x, float y, float dx, float dy, float scale, float rot, int at_cursor);

void dev_host_caps(struct dev_caps *out);
void dev_host_wait_ptr_lock(int expected_locked);

void dev_host_hud_enable(int enabled);
uint64_t dev_host_hud_stats(int unknown_win);

void dev_host_set_present_rgba_rc(int rc);
void dev_host_set_gpu_caps(int driver_mode, int has_ubwc, int sync_fd_flags);
void dev_host_gpu_stats(struct dev_gpu_stats *out);

#endif
