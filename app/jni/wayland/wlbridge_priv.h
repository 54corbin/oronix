#pragma once

/* JNI, WM and GPU integration. All wlroots objects belong to the loop thread. */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "wl_callbacks.h"
#include "wlgpu.h"
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#ifndef __NR_memfd_create
#if defined(__aarch64__)
#define __NR_memfd_create 279
#elif defined(__x86_64__)
#define __NR_memfd_create 319
#endif
#endif
#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif
#ifndef MFD_ALLOW_SEALING
#define MFD_ALLOW_SEALING 0x0002U
#endif
#ifndef F_ADD_SEALS
#define F_ADD_SEALS 1033
#define F_SEAL_SEAL 0x0001
#define F_SEAL_SHRINK 0x0002
#define F_SEAL_GROW 0x0004
#define F_SEAL_WRITE 0x0008
#endif
#ifndef F_SEAL_FUTURE_WRITE
#define F_SEAL_FUTURE_WRITE 0x0010
#endif
#ifndef MSG_CMSG_CLOEXEC
#define MSG_CMSG_CLOEXEC 0x40000000
#endif

#include "wl_log.h"
#define LOGI(...) wl_log_write(ANDROID_LOG_INFO, "OronixWL", __VA_ARGS__)
#define LOGW(...) wl_log_write(ANDROID_LOG_WARN, "OronixWL", __VA_ARGS__)
#define LOGE(...) wl_log_write(ANDROID_LOG_ERROR, "OronixWL", __VA_ARGS__)

#define MAX_CLIENTS      32
#define MAX_WINS         64
#define CURSOR_Z         100000
#define MAX_CURSOR_DIM   256
#define WL_CURSOR_UNSET  0
#define WL_CURSOR_CUSTOM 1
#define WL_CURSOR_HIDDEN 2
#define WL_CURSOR_SRC_POINTER 0
#define WL_CURSOR_SRC_TABLET  1
#define WL_TABLET_CURSOR_AUTO    0
#define WL_TABLET_CURSOR_RETICLE 1
#define WIN_FLAG_UNMAXIMIZED 1
#define WIN_FLAG_EXTERNAL_VSYNC 2
#define WL_MODAL_LEGACY_UNKNOWN 0
#define WL_MODAL_EXPLICIT_FALSE 1
#define WL_MODAL_EXPLICIT_TRUE  2
#define WL_HUD_MODE_NONE        0U
#define WL_HUD_MODE_DMABUF      1U
#define WL_HUD_MODE_SC_SHM      2U
#define WL_HUD_TOP_MODE_SHIFT   0
#define WL_HUD_SUB_MODE_SHIFT   2
#include "wl_modifiers.h"

#define WL_DECO_MODE_UNSET   0U
#define WL_DECO_MODE_CLIENT  1U
#define WL_DECO_MODE_SERVER  2U

#define WL_TOPLEVEL_REQ_MOVE             1
#define WL_TOPLEVEL_REQ_RESIZE           2
#define WL_TOPLEVEL_REQ_SHOW_MENU        3
#define WL_TOPLEVEL_REQ_SET_MAXIMIZED    4
#define WL_TOPLEVEL_REQ_UNSET_MAXIMIZED  5
#define WL_TOPLEVEL_REQ_SET_FULLSCREEN   6
#define WL_TOPLEVEL_REQ_UNSET_FULLSCREEN 7
#define WL_TOPLEVEL_REQ_SET_MINIMIZED    8

/* Aligned with DesktopHost.WIN_STATE_* (frozen SPI v1) */
#define WL_DESK_STATE_ACTIVATED    (1U << 0)
#define WL_DESK_STATE_MAXIMIZED    (1U << 1)
#define WL_DESK_STATE_FULLSCREEN   (1U << 2)
#define WL_DESK_STATE_RESIZING     (1U << 3)
#define WL_DESK_STATE_TILED_LEFT   (1U << 4)
#define WL_DESK_STATE_TILED_RIGHT  (1U << 5)
#define WL_DESK_STATE_TILED_TOP    (1U << 6)
#define WL_DESK_STATE_TILED_BOTTOM (1U << 7)
#define WL_DESK_STATE_CULLED       (1U << 8)
#define WL_DESK_STATE_CSD_CROP     (1U << 9)

/* Aligned with DesktopHost.CURSOR_* (frozen SPI v1) */
#define WL_DESK_CURSOR_CLIENT      0
#define WL_DESK_CURSOR_ARROW       1
#define WL_DESK_CURSOR_RESIZE_EW   2
#define WL_DESK_CURSOR_RESIZE_NS   3
#define WL_DESK_CURSOR_RESIZE_NWSE 4
#define WL_DESK_CURSOR_RESIZE_NESW 5
#define WL_DESK_CURSOR_GRAB        6
struct cursor_pix {
    int refs; /* atomic refcount */
    uint32_t w, h;
    uint32_t rgba[]; /* premultiplied RGBA8888, w * h pixels */
};

#pragma GCC visibility push(hidden)
extern pthread_mutex_t g_lock;
extern jclass g_cls;
extern jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_app_id, g_mid_activate, g_mid_parent, g_mid_vsync, g_mid_client_size;
extern jmethodID g_mid_popup_open, g_mid_popup_close;
extern jmethodID g_mid_clip_set, g_mid_ime_state, g_mid_ime_surr, g_mid_ime_cursor, g_mid_ptr_lock;
extern jmethodID g_mid_modal, g_mid_clip_file;
extern jmethodID g_mid_deco_mode, g_mid_toplevel_req, g_mid_toplevel_limits, g_mid_desktop_vsync;
extern jmethodID g_mid_wm_client_state, g_mid_wm_focused_win, g_mid_wm_win_action, g_mid_wm_host_action;
extern jlong g_running; /* Protocol generation under g_lock, 0 when revoked. Java owns readiness. */
extern int g_hud_enabled;
extern int g_listen_fd, g_wake_fd, g_next_win_id, g_keymap_fd;
extern char g_sock_path[256];
extern const char MIN_XKB_KEYMAP[];
extern const size_t MIN_XKB_KEYMAP_SIZE;
int32_t log_to_phys(int32_t v, int32_t scale);
int32_t phys_to_log(int32_t v, int32_t scale);
uint64_t now_us(void);
static inline uint32_t now_ms(void) { return now_us() / 1000; }
void wake_server(void);
int set_wake_fd(int fd);
/* wl_cb.c */
int cb_init_mids(JNIEnv *env, jclass cls);
int cb_fatal_locked(void);
void cb_reset_on_stop(void);
void queue_cb_open(int id, const char *title, const char *app_id, pid_t pid);
void queue_cb_wm(enum cb_kind kind, int64_t owner_token, int arg, int32_t value, const char *name);
void queue_cb(enum cb_kind kind, int win_id, const char *a, const char *b);
void queue_cb_ints(enum cb_kind kind, int win_id, int32_t i0, int32_t i1, int32_t i2, int32_t i3, int32_t i4);
void queue_cb_bytes(enum cb_kind kind, int win_id, const uint8_t *data, size_t len, int32_t i0, int32_t i1, int32_t i2);
void queue_cb_desktop_vsync_locked(void);
void cb_desktop_vsync_ack_locked(void);
struct sink_ref {
    JavaVM *vm;
    jobject surface;
    jlong generation;
    struct sink_ref *next;
};
void wl_retire_jobject(struct sink_ref *ref);
void wl_drain_retired_jobjects(JNIEnv *env);
void drain_cbs(JNIEnv *env);

int wl_desktop_expand_scene_cb(const int32_t *ints, const float *floats, int ncmds,
                               struct wlgpu_comp_layer *out_layers, int cap,
                               int32_t canvas_w, int32_t canvas_h, void *user);

/* wl_cursor_raster.c */
struct cursor_pix *cursor_pix_alloc(uint32_t w, uint32_t h);
void cursor_pix_ref(struct cursor_pix *p);
void cursor_pix_unref(struct cursor_pix *p);
int32_t round_f32(float v);
float clamp_f32(float v, float lo, float hi);
int32_t cursor_default_size_px(int32_t eff_s120);
int32_t cursor_default_hotspot(int32_t sz);
struct cursor_pix *cursor_rasterize_default_arrow(int32_t sz);
struct cursor_pix *cursor_rasterize_tablet_reticle(int32_t sz);
void wl_input_route_touch_logical_c(int win_id, int popup_id, int orwm_action,
                                    uint32_t time_ms, int32_t pid,
                                    float local_x, float local_y);
void wl_input_route_pointer_logical_c(int win_id, int popup_id, int orwm_kind,
                                      uint32_t time_ms, float local_x, float local_y,
                                      int32_t arg);
void wl_input_route_key_c(int win_id, uint32_t time_ms, int evdev_key, int state,
                          int mods_depressed, int mods_locked);
/* wl_jni.c */
int wl_create_keymap_fd_ex(const char *sock_path, int allow_proc_reopen);
int wl_desktop_sink_current(int64_t owner_token);
int wl_desktop_set_windows_c(int64_t owner_token,
                             const int32_t *win_ids, const int32_t *log_sizes,
                             const int32_t *scales120, const uint32_t *wm_flags,
                             const int32_t *culled_arr, int count, float refresh_hz);
int wl_desktop_submit_scene_c(int64_t owner_token,
                              const int32_t *ints, const float *floats,
                              int layer_count, uint32_t clear_argb, uint32_t layout_epoch);
int wl_desktop_upload_overlay_c(int64_t owner_token, int32_t tex_id,
                                int32_t width, int32_t height,
                                int32_t dirty_x, int32_t dirty_y,
                                int32_t dirty_w, int32_t dirty_h,
                                const uint8_t *rgba_base, size_t buf_cap,
                                size_t byte_offset, int32_t stride_bytes);
void wl_desktop_free_overlay_c(int64_t owner_token, int32_t tex_id);

#pragma GCC visibility pop
