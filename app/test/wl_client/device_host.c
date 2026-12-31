/* Host-side JNI/GPU harness for real libwayland-client device, cursor and HUD tests. */
#include "wl_test_harness.h"
#include "device_host.h"
#include <assert.h>
#include <semaphore.h>

static struct {
    char dir[64], path[96];
    ANativeWindow target1, target2, desk_sink, desk_cur1, desk_cur2;
    sem_t opened, closed, ptr_lock;
    int last_ptr_lock;
    jlong desk_token;
    int id;
} host;

static int tag_of(const ANativeWindow *nw) {
    if (nw == &host.target1) return 1;
    if (nw == &host.target2) return 2;
    if (nw == &host.desk_cur1) return 3;
    if (nw == &host.desk_cur2) return 4;
    return 0;
}

static ANativeWindow *target_by_tag(int tag) {
    if (tag == 1) return &host.target1;
    if (tag == 2) return &host.target2;
    if (tag == 3) return &host.desk_cur1;
    if (tag == 4) return &host.desk_cur2;
    return NULL;
}

static void on_event(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)env; (void)cls;
    if (mid == g_mid_open) {
        assert(!host.id);
        host.id = va_arg(ap, jint);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);
        assert(host.id > 0 && va_arg(ap, jint) == getpid());
        assert(sem_post(&host.opened) == 0);
    } else if (mid == g_mid_ptr_lock) {
        assert(va_arg(ap, jint) == host.id);
        __atomic_store_n(&host.last_ptr_lock, va_arg(ap, jint), __ATOMIC_RELEASE);
        assert(sem_post(&host.ptr_lock) == 0);
    } else if (mid == g_mid_close) {
        assert(host.id && va_arg(ap, jint) == host.id);
        assert(sem_post(&host.closed) == 0);
    }
}

#define JNI(name) Java_today_honkai_oronix_WaylandServer_native##name
#define ENV &g_wl_jni_env, g_cls

const char *dev_host_start(void) {
    memset(&host, 0, sizeof(host));
    strcpy(host.dir, "/tmp/oronix-dev-XXXXXX");
    assert(mkdtemp(host.dir));
    snprintf(host.path, sizeof(host.path), "%s/w", host.dir);
    assert(!sem_init(&host.opened, 0, 0) && !sem_init(&host.closed, 0, 0) && !sem_init(&host.ptr_lock, 0, 0));
    wl_test_gpu_enable_mock(1);
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){ .call_static_void = on_event });
    assert(wl_test_server_start(&g_wl_jni_env, (jclass)1, (jstring)host.path,
                                320, 200, 240, 150, 120, 60000));
    return host.path;
}

void dev_host_bind(int target_tag, int width, int height, int scale) {
    ANativeWindow *nw = target_by_tag(target_tag);
    if (nw && width > 0 && height > 0) {
        assert(JNI(AttachSurface)(ENV, host.id, (jobject)nw, width, height, 0, 0, scale, 0));
    } else {
        JNI(DetachSurface)(ENV, host.id);
    }
}

void dev_host_open(void) {
    assert(!sem_wait(&host.opened));
    dev_host_bind(1, 320, 200, 120);
}

void dev_host_focus(int focused) { JNI(SetFocus)(ENV, host.id, focused ? JNI_TRUE : JNI_FALSE); }

void dev_host_stop(void) {
    assert(!sem_wait(&host.closed));
    assert(!wl_test_server_stop());
    assert(!sem_destroy(&host.opened) && !sem_destroy(&host.closed) && !sem_destroy(&host.ptr_lock));
    assert(!g_wl_gpu.live_gws && !g_wl_gpu.live_gbufs);
    assert(!rmdir(host.dir));
}

void dev_host_soft_cursor(int enabled) { JNI(SetSoftCursor)(ENV, host.id, enabled ? JNI_TRUE : JNI_FALSE); }
void dev_host_tablet_mode(int mode) { JNI(SetTabletCursorMode)(ENV, mode); }
void dev_host_pointer(int kind, int ms, float x, float y, int arg) {
    JNI(Pointer)(ENV, host.id, 0, kind, ms, x, y, arg);
}
void dev_host_pointer_delta(int ms, float dx, float dy) { JNI(PointerMoveDelta)(ENV, host.id, ms, dx, dy); }
void dev_host_pointer_relative(float dx, float dy, int64_t us) { JNI(PointerRelative)(ENV, host.id, dx, dy, us); }
void dev_host_pointer_unlock(void) { JNI(PointerUnlock)(ENV, host.id); }

int dev_host_cursor_pos(float *x, float *y) {
    struct wl_test_float_array arr = { .len = 2 };
    jboolean vis = JNI(GetSoftCursorPos)(ENV, host.id, (jfloatArray)&arr);
    if (x) *x = arr.data[0];
    if (y) *y = arr.data[1];
    return vis ? 1 : 0;
}

void dev_host_desktop_open(int cur_target_tag) {
    ANativeWindow *cur = target_by_tag(cur_target_tag);
    host.desk_token = JNI(StreamSinkOpenEx)(ENV, (jobject)&host.desk_sink, (jobject)cur,
                                            320, 200, 60, WLGPU_SINK_MODE_DESKTOP,
                                            0, wl_test_server_generation());
    assert(host.desk_token > 0);
}

void dev_host_desktop_replace(int cur_target_tag) {
    ANativeWindow *cur = target_by_tag(cur_target_tag);
    jlong next = JNI(StreamSinkOpenEx)(ENV, (jobject)&host.desk_sink, (jobject)cur,
                                       320, 200, 60, WLGPU_SINK_MODE_DESKTOP,
                                       host.desk_token, wl_test_server_generation());
    assert(next > 0 && next != host.desk_token);
    host.desk_token = next;
}

void dev_host_desktop_cursor(float x, float y, int shape, int visible) {
    assert(host.desk_token > 0);
    JNI(DesktopUpdateCursor)(ENV, host.desk_token, host.id, x, y, shape, visible ? JNI_TRUE : JNI_FALSE);
}

void dev_host_desktop_close(void) {
    assert(host.desk_token > 0);
    assert(JNI(StreamSinkCloseToken)(ENV, host.desk_token, JNI_TRUE, 150));
    host.desk_token = 0;
}

void dev_host_touch(int kind, int ms, int pid, float x, float y) {
    JNI(Touch)(ENV, host.id, 0, kind, ms, pid, x, y);
}

void dev_host_touch_logical(int action, int ms, int pid, float x, float y) {
    wl_input_route_touch_logical_c(host.id, 0, action, (uint32_t)ms, pid, x, y);
}

void dev_host_tablet(int kind, int tool, int ms, float x, float y,
                     float pressure, float dist, float tx, float ty, int buttons) {
    JNI(Tablet)(ENV, host.id, 0, kind, tool, ms, x, y, pressure, dist, tx, ty, buttons);
}

void dev_host_gesture(int kind, int phase, int ms, int fingers,
                      float x, float y, float dx, float dy, float scale, float rot, int at_cursor) {
    if (at_cursor) {
        JNI(PointerGestureAtCursor)(ENV, host.id, kind, phase, ms, fingers, dx, dy, scale, rot);
    } else {
        JNI(PointerGesture)(ENV, host.id, 0, kind, phase, ms, fingers, x, y, dx, dy, scale, rot);
    }
}

void dev_host_caps(struct dev_caps *out) {
    out->touch = JNI(HasTouch)(ENV, host.id) ? 1 : 0;
    out->tablet = JNI(HasTablet)(ENV, host.id) ? 1 : 0;
    out->gestures = JNI(HasPointerGestures)(ENV, host.id) ? 1 : 0;
    out->pinch = JNI(HasPointerPinch)(ENV, host.id) ? 1 : 0;
    out->constraint = JNI(HasActivePointerConstraint)(ENV, host.id) ? 1 : 0;
    out->locked = __atomic_load_n(&host.last_ptr_lock, __ATOMIC_ACQUIRE);
}

void dev_host_wait_ptr_lock(int expected_locked) {
    assert(!sem_wait(&host.ptr_lock));
    assert(__atomic_load_n(&host.last_ptr_lock, __ATOMIC_ACQUIRE) == expected_locked);
}

void dev_host_hud_enable(int enabled) { JNI(SetHudEnabled)(ENV, enabled ? JNI_TRUE : JNI_FALSE); }

uint64_t dev_host_hud_stats(int unknown_win) {
    return (uint64_t)JNI(WindowHudStats)(ENV, unknown_win ? 9999 : host.id);
}

void dev_host_set_present_rgba_rc(int rc) {
    __atomic_store_n(&g_wl_gpu.present_rgba_rc, rc, __ATOMIC_RELEASE);
}

void dev_host_set_gpu_caps(int driver_mode, int has_ubwc, int sync_fd_flags) {
    g_wl_gpu.driver_mode = driver_mode;
    g_wl_gpu.has_ubwc = has_ubwc;
    g_wl_gpu.sync_fd_flags = sync_fd_flags;
}

void dev_host_gpu_stats(struct dev_gpu_stats *out) {
    *out = (struct dev_gpu_stats){
        .present_rgba = __atomic_load_n(&g_wl_gpu.cnt_present_rgba, __ATOMIC_RELAXED),
        .cursor_move = __atomic_load_n(&g_wl_gpu.cnt_cursor_move, __ATOMIC_RELAXED),
        .destroy = __atomic_load_n(&g_wl_gpu.cnt_destroy, __ATOMIC_RELAXED),
        .present_shm = __atomic_load_n(&g_wl_gpu.cnt_present_shm, __ATOMIC_RELAXED),
        .present_try = __atomic_load_n(&g_wl_gpu.cnt_present_try, __ATOMIC_RELAXED),
        .last_rgba_target = tag_of(g_wl_gpu.last_rgba.nw),
        .last_rgba_dx = g_wl_gpu.last_rgba.dx,
        .last_rgba_dy = g_wl_gpu.last_rgba.dy,
        .last_rgba_dw = g_wl_gpu.last_rgba.dw,
        .last_rgba_dh = g_wl_gpu.last_rgba.dh,
        .last_rgba_w = g_wl_gpu.last_rgba.w_px,
        .last_rgba_h = g_wl_gpu.last_rgba.h_px,
        .last_rgba_first_px = g_wl_gpu.last_rgba.first_px,
        .last_rgba_center_px = g_wl_gpu.last_rgba.center_px,
        .last_rgba_nz = g_wl_gpu.last_rgba.non_zero_px,
        .last_rgba_premul_ok = g_wl_gpu.last_rgba.premul_ok,
        .last_move_target = tag_of(g_wl_gpu.last_move.nw),
        .last_move_dx = g_wl_gpu.last_move.dx,
        .last_move_dy = g_wl_gpu.last_move.dy,
        .last_move_dw = g_wl_gpu.last_move.dw,
        .last_move_dh = g_wl_gpu.last_move.dh,
        .last_move_visible = g_wl_gpu.last_move.visible,
        .desk_soft_vis = g_wl_gpu.desk_soft_cursor_vis,
        .desk_soft_x = g_wl_gpu.desk_soft_cursor_x,
        .desk_soft_y = g_wl_gpu.desk_soft_cursor_y,
    };
}
