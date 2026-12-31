/*
 * Shared host-side Wayland test harness for wlroots-backed libwlbridge.so suites.
 *
 * Provides:
 *   - Configurable, hookable wlgpu_* mock backend (lock-ordering assertions,
 *     leak counters, call logs, Desktop compositor/reaper mocks, and hooks).
 *   - Shared mock JNIEnv, callback recording hooks, and host server thread lifecycle.
 *   - Host-only window source identity correlation (wl_test_window_open) and memfd helper.
 */
#ifndef ORONIX_WL_TEST_HARNESS_H
#define ORONIX_WL_TEST_HARNESS_H

#include "wlbridge_priv.h"
#include "wl_jni_exports.h"
#include <stdarg.h>
#include <stdbool.h>

#ifndef MAX_WINS
#define MAX_WINS 64
#endif
#ifndef WIN_FLAG_UNMAXIMIZED
#define WIN_FLAG_UNMAXIMIZED 1
#endif
#ifndef WL_TOPLEVEL_REQ_SET_MAXIMIZED
#define WL_TOPLEVEL_REQ_SET_MAXIMIZED 4
#endif
#ifndef LOGI
#define LOGI(...) wl_log_write(ANDROID_LOG_INFO, "OronixWL", __VA_ARGS__)
#define LOGW(...) wl_log_write(ANDROID_LOG_WARN, "OronixWL", __VA_ARGS__)
#define LOGE(...) wl_log_write(ANDROID_LOG_ERROR, "OronixWL", __VA_ARGS__)
#endif

static inline uint64_t wl_test_now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static inline uint64_t wl_test_now_us(void) {
    return wl_test_now_ns() / 1000ULL;
}

static inline uint32_t wl_test_now_ms(void) {
    return (uint32_t)(wl_test_now_ns() / 1000000ULL);
}

/* ============================================================================
 * 1. Mock wlgpu backend (struct wlgpu_buf / struct wlgpu_win + hooks)
 * ============================================================================ */

struct wlgpu_buf {
    int magic;
    int fd;
    uint32_t w, h;
    int opaque;
};

struct wlgpu_win {
    int refs;
    pthread_mutex_t op_lock;
    pthread_mutex_t lock; /* leaf lock for ext_vsync / tx_done_seq / detach_gen */
    uint32_t detach_gen;
    int destroyed;
    int attached;
    int has_slot;
    int ext_vsync;
    int ext_wake;
    int stream_culled;
    uint32_t tx_done_seq;
    uint64_t tx_done_us;
    void *user_data;
};

struct wl_test_gpu_call {
    struct wlgpu_win *gw;
    ANativeWindow *nw;
    int32_t dx, dy, dw, dh, z;
    int visible;
    int opaque;
    float hz;
    uint32_t w_px, h_px;
    uint32_t first_px;
    uint32_t corner_px;
    uint32_t center_px;
    uint32_t non_zero_px;
    int premul_ok;
};

struct wl_test_gpu_ops {
    /* After a blocking dmabuf submit, before returning to caller. */
    void (*after_present_rect)(void);

    /* Invoked inside wlgpu_present_rect_try() while holding gw->op_lock
     * (after detach_gen/destroyed check). Return value becomes the present rc. */
    int (*on_present_rect_try)(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd);

    /* Invoked inside wlgpu_present_shm() while holding gw->op_lock
     * (after detach_gen/destroyed check). Return value becomes the present rc. */
    int (*on_present_shm)(struct wlgpu_win *gw, uint32_t expected_gen,
                          const uint8_t *src_base, uint32_t src_stride,
                          uint32_t bw, uint32_t bh, int opaque);

    /* One-shot hook invoked in wlgpu_present_rgba() BEFORE gw->op_lock (cleared before call). */
    void (*on_pre_present_rgba)(struct wlgpu_win *gw);

    /* One-shot hook invoked in wlgpu_win_detach() BEFORE cancel_wait/op_lock (cleared before call). */
    void (*on_pre_detach)(struct wlgpu_win *gw);

    /* Hook invoked inside mock Desktop wl-comp while rendering a frame (used for bounded-close ANR test). */
    void (*on_desk_comp_frame)(uint64_t frame_seq);
};

struct wl_test_gpu_state {
    /* Capabilities & default return codes */
    int available;
    int driver_mode;          /* returned by wlgpu_driver_mode() when available != 0 */
    int has_ubwc;
    int has_drm_mod;          /* returned by wlgpu_has_drm_mod() when available != 0 */
    int has_afbc;             /* returned by wlgpu_has_afbc() when available != 0 */
    int needs_guest_sync;     /* returned by wlgpu_needs_guest_present_sync() when available != 0 */
    int has_dmaheap_import;   /* returned by wlgpu_has_dmaheap_import() when available != 0 */
    int sync_fd_flags;        /* returned by wlgpu_has_sync_fd() when available != 0 */
    int init_target_fail;     /* when 1, mock wlgpu_init_target() fails closed */
    int present_rect_rc;
    int present_try_rc;
    int present_shm_rc;
    int present_rgba_rc;
    int present_rect_done_fd; /* one-shot sync_fd handed out by wlgpu_present_rect[_try], reset to -1 */

    /* Strict lock-ordering assertions */
    int check_glock_unlocked;
    int check_nested_op_lock;

    /* Live object leak counters (atomic; preserved across wl_test_gpu_reset) */
    int live_gws;
    int live_gbufs;
    int live_grefs;

    /* Call counters (atomic) */
    int cnt_init;
    int cnt_init_target;
    int cnt_shutdown;
    int cnt_probe_sysvk;
    int cnt_import;
    int cnt_free_dmabuf;
    int cnt_present_rect;
    int cnt_present_try;
    int cnt_present_shm;
    int cnt_present_rgba;
    int cnt_cursor_move;
    int cnt_set_rect;
    int cnt_detach;
    int cnt_destroy;
    int cnt_sink_open;
    int cnt_sink_close;
    int sink_open_fail;
    int last_init_target_mode;
    char last_init_path[256];
    const char *probe_sysvk_reply;
    char last_jni_str[512];

    /* Shared mock stream sink state */
    int sink_open;
    ANativeWindow *sink_nw;
    int32_t sink_w, sink_h, sink_fps;
    uint64_t sink_submitted;

    /* Mock Desktop compositor & anti-ANR reaper observability */
    int sink_mode;
    int desk_paused;
    int desk_comp_wake_count;
    int desk_comp_frame_count;
    int cnt_sink_reaper_handoff;
    int cnt_sink_reaper_done;
    int cnt_reaper_attach;
    int cnt_reaper_detach;
    int desk_resize_count;
    int32_t desk_last_resize_w, desk_last_resize_h;
    int desk_last_nlayers;
    uint32_t desk_last_clear_argb;
    uint32_t desk_last_epoch;
    struct wlgpu_comp_layer desk_last_layers[WLGPU_STREAM_MAX_LAYERS];
    int desk_submit_count;
    int desk_last_submit_ncmds;
    uint32_t desk_last_submit_clear_argb;
    uint32_t desk_last_submit_epoch;
    int32_t desk_last_submit_ints[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
    float   desk_last_submit_floats[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];
    size_t desk_overlay_total_bytes;
    int desk_overlay_active_slots;
    int desk_overlay_upload_count;
    int32_t desk_last_ov_dx, desk_last_ov_dy, desk_last_ov_dw, desk_last_ov_dh;
    uint32_t desk_last_ov_first_px;
    int desk_soft_cursor_updates;
    int desk_soft_cursor_vis;
    float desk_soft_cursor_x, desk_soft_cursor_y;

    /* Last recorded call parameters */
    struct wl_test_gpu_call last_rect;
    struct wl_test_gpu_call last_shm;
    struct wl_test_gpu_call last_rgba;
    struct wl_test_gpu_call last_move;
    struct wl_test_gpu_call last_set_rect;
    float last_present_hz;
    int last_max_busy;

    /* Wake callback registered via wlgpu_set_wake_cb() */
    void (*wake_cb)(void);

    /* Per-test hook table */
    struct wl_test_gpu_ops ops;
};

extern struct wl_test_gpu_state g_wl_gpu;

/* Assert g_lock is NOT currently held by any thread (aborts on violation). */
void wl_test_assert_glock_unlocked(const char *where);

/* Reset GPU mock config, counters, last_*, wake_cb, and hooks to minimal defaults
 * (available=0, present_*_rc=0). Preserves live_gws/live_gbufs/live_grefs leak counters. */
void wl_test_gpu_reset(void);

/* Reset and enable the active GPU mock (available=1, sync_fd_flags=1, present_*_rc=1). */
void wl_test_gpu_enable_mock(int check_glock_unlocked);

/* Simulate SurfaceFlinger binder on_tx_complete (leaf gw->lock only, wake_cb unlocked). */
void wl_test_gpu_simulate_tx_complete(struct wlgpu_win *gw, uint64_t latch_us);

/* Wait until mock Desktop wl-comp finishes at least target_frames (returns 1 if reached within timeout_ms). */
int wl_test_wait_desk_frames(int target_frames, int timeout_ms);

/* Wait until mock wl-sink-reaper finishes all handed-off contexts (returns 1 if drained within timeout_ms). */
int wl_test_wait_reaper_done(int target_done, int timeout_ms);

/* ============================================================================
 * 2. Shared Mock JNIEnv, Desktop/WM JNI exports, and server lifecycle
 * ============================================================================ */

struct wl_test_float_array {
    jsize len;
    jfloat data[4];
};

struct wl_test_int_array {
    jsize len;
    jint data[MAX_WINS * 4];
};

struct wl_test_scene_int_array {
    jsize len;
    jint data[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
};

struct wl_test_scene_float_array {
    jsize len;
    jfloat data[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];
};

struct wl_test_direct_buf {
    void *addr;
    jlong cap;
};

struct wl_test_long_array {
    jsize len;
    jlong data[4];
};

struct wl_test_byte_array {
    jsize len;
    const uint8_t *data;
};

/* Desktop & WM JNI exports (supplementing app/test/wl_jni_exports.h) */
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
    JNIEnv *, jclass, jlong, jboolean, jint);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
    JNIEnv *, jclass, jlong, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopSetPaused(
    JNIEnv *, jclass, jlong, jboolean);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopSetWindows(
    JNIEnv *, jclass, jlong, jintArray, jintArray, jintArray, jintArray, jintArray, jint, jfloat);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
    JNIEnv *, jclass, jlong, jintArray, jfloatArray, jint, jint, jint);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
    JNIEnv *, jclass, jlong, jint, jint, jint, jint, jint, jint, jint, jobject, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopFreeOverlay(
    JNIEnv *, jclass, jlong, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(
    JNIEnv *, jclass, jlong, jlong);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopUpdateCursor(
    JNIEnv *, jclass, jlong, jint, jfloat, jfloat, jint, jboolean);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetAllowDataControl(
    JNIEnv *, jclass, jboolean);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcIsConnected(
    JNIEnv *, jclass);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcWantsVsync(
    JNIEnv *, jclass);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendOutput(
    JNIEnv *, jclass, jint, jint, jint, jint, jint, jint, jint, jint, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinMeta(
    JNIEnv *, jclass, jboolean, jint, jint, jint, jint, jint, jstring, jstring);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinClose(
    JNIEnv *, jclass, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinReq(
    JNIEnv *, jclass, jint, jint, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendVsync(
    JNIEnv *, jclass, jlong);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendKey(
    JNIEnv *, jclass, jint, jint, jint, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendBack(
    JNIEnv *, jclass);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcDispatchTouch(
    JNIEnv *, jclass, jint, jint, jint, jint, jintArray, jfloatArray, jfloatArray);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcDispatchPointer(
    JNIEnv *, jclass, jint, jint, jfloat, jfloat, jint);

struct wl_test_jni_hooks {
    jmethodID (*get_static_mid)(JNIEnv *env, jclass cls, const char *name, const char *sig);
    void (*call_static_void)(JNIEnv *env, jclass cls, jmethodID mid, va_list ap);
    /* Optional hook invoked on the service thread from wl_test_window_open()
     * immediately after recording the window origin (outside g_origin_lock). */
    void (*on_window_open)(int win_id, uint32_t surface_id);
};

extern JNIEnv g_wl_jni_env;

void wl_test_jni_reset(void);
void wl_test_jni_set_hooks(const struct wl_test_jni_hooks *hooks);

/* The host thread owns prepare/loop/finish. Join after a fatal error or stop explicitly. */
jboolean wl_test_server_start(JNIEnv *env, jclass cls, jstring path, jint w, jint h,
                              jint mm_w, jint mm_h, jint scale, jint refresh_mhz);
jlong wl_test_server_generation(void);
int wl_test_server_join(void);
int wl_test_server_stop(void);

/* ============================================================================
 * 3. Host Test Utilities & Window Source Identity Tracking
 * ============================================================================ */

struct wl_test_win_origin {
    int win_id;
    uint32_t surface_id;
    socklen_t addr_len;
    struct sockaddr_un peer_addr;
};

/* Host-only hook (-DWL_HOST_TEST) invoked by the compositor service thread when
 * a toplevel opens. fd is wl_client_get_fd(); peer address correlates with the
 * client socket's bound local address (getsockname). Pure leaf lock; never calls JNI. */
void wl_test_window_open(int id, int fd, uint32_t surface_id);

void wl_test_win_origins_reset(void);
void wl_test_win_origin_remove(int win_id);
int wl_test_win_origin_get(int win_id, struct wl_test_win_origin *out);
int wl_test_sock_addr_eq(const struct sockaddr_un *a, socklen_t alen,
                         const struct sockaddr_un *b, socklen_t blen);
int wl_test_client_local_addr(int client_fd, struct sockaddr_un *out, socklen_t *out_len);
int wl_test_win_origin_find_by_client_fd(int client_fd, uint32_t surface_id);

int wl_test_make_memfd(const char *name, size_t sz, uint32_t fill_px);

#endif /* ORONIX_WL_TEST_HARNESS_H */
