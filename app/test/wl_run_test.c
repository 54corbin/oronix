/* Android owns the listening socket and wake descriptor through prepare/finish. */
#include <wayland-client.h>
#include "wl_test_harness.h"
#include <assert.h>
#include <dirent.h>
#define JNI(name) Java_today_honkai_oronix_WaylandServer_native##name
#define ENV &g_wl_jni_env, (jclass)1
#define ARGS ENV, (jstring)addr.sun_path, 1920, 1080, 240, 150, 120, 60000

static struct sockaddr_un addr = { .sun_family = AF_UNIX };
static int base_fds;
static enum { NORMAL, LISTEN, STAT, UNLINK } fault;
int __real_listen(int fd, int backlog);
int __real_lstat(const char *path, struct stat *st);
int __real_unlink(const char *path);

int __wrap_listen(int fd, int backlog) {
    wl_test_assert_glock_unlocked("listen");
    assert(!g_running && access(addr.sun_path, F_OK) == 0);
    if (fault == LISTEN) { errno = EADDRINUSE; return -1; }
    return __real_listen(fd, backlog);
}

int __wrap_lstat(const char *path, struct stat *st) {
    if (fault == STAT && g_sock_path[0]) { errno = EIO; return -1; }
    return __real_lstat(path, st);
}

int __wrap_unlink(const char *path) {
    if (fault == UNLINK && g_sock_path[0]) { errno = EACCES; return -1; }
    return __real_unlink(path);
}

static int fd_count(void) {
    DIR *d = opendir("/proc/self/fd");
    assert(d);
    int n = 0;
    while (readdir(d)) n++;
    closedir(d);
    return n;
}

static void clean(void) {
    assert(!g_running && !g_cls && !g_mid_open);
    assert(g_wake_fd < 0 && g_listen_fd < 0 && !g_sock_path[0]);
    assert(access(addr.sun_path, F_OK) != 0 && errno == ENOENT);
    assert(!g_wl_gpu.wake_cb && !g_wl_gpu.sink_open && !wlgpu_available());
    assert(!g_wl_gpu.live_grefs && !g_wl_gpu.live_gbufs && !g_wl_gpu.live_gws);
    assert(fd_count() == base_fds + (g_keymap_fd >= 0));
    int shutdowns = g_wl_gpu.cnt_shutdown;
    assert(JNI(Finish)(ENV) == 0 && g_wl_gpu.cnt_shutdown == shutdowns);
}

static jobject no_class(JNIEnv *env, jobject obj) {
    (void)env; (void)obj;
    return NULL;
}

static jmethodID missing_mid(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    (void)env; (void)cls; (void)sig;
    wl_test_assert_glock_unlocked("GetStaticMethodID");
    return strcmp(name, "onDesktopVsyncRequest") == 0 ? NULL : (jmethodID)1;
}

static void prepare_failures(void) {
    /* A service that fails between GPU init and prepare still owns this GPU. */
    assert(JNI(InitGpu)(ENV, NULL, WLGPU_TARGET_SYSVK));
    assert(JNI(Finish)(ENV) == 0 && g_wl_gpu.cnt_shutdown == 1);
    clean();

    JNIEnv saved = g_wl_jni_env;
    struct JNINativeInterface_ missing = *saved;
    missing.NewGlobalRef = no_class;
    g_wl_jni_env = &missing;
    assert(!wl_test_server_start(ARGS));
    g_wl_jni_env = saved;
    clean();

    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){ .get_static_mid = missing_mid });
    assert(!wl_test_server_start(ARGS));
    wl_test_jni_reset();
    clean();

    /* Roll back the bound socket and GPU before publishing the run. */
    fault = LISTEN;
    int shutdowns = g_wl_gpu.cnt_shutdown;
    assert(JNI(InitGpu)(ENV, NULL, WLGPU_TARGET_SYSVK));
    assert(!wl_test_server_start(ARGS));
    assert(g_wl_gpu.cnt_shutdown == shutdowns + 1);
    clean();

    /* Never unlink a path without a confirmed identity, even on partial prepare. */
    fault = STAT;
    assert(!JNI(Prepare)(ARGS, 1));
    assert(JNI(Finish)(ENV) == EIO);
    fault = NORMAL;
    assert(JNI(Finish)(ENV) == ESTALE);
    assert(unlink(addr.sun_path) == 0 && JNI(Finish)(ENV) == 0);
    clean();
}

static void early_stop(void) {
    assert(JNI(Prepare)(ARGS, 2));
    uint64_t full = UINT64_MAX - 1; /* Subsequent wakes return EAGAIN. */
    assert(write(g_wake_fd, &full, sizeof(full)) == sizeof(full));
    pthread_mutex_lock(&g_lock);
    queue_cb(CB_CLOSE, 17, NULL, NULL);
    pthread_mutex_unlock(&g_lock);
    JNI(RequestStop)(ENV);
    assert(JNI(Loop)(ENV) == 0 && !g_running);
    fault = UNLINK;
    assert(JNI(Finish)(ENV) == EACCES);
    fault = NORMAL;
    /* No extra finish call between runs. The next demand reclaims our socket. */
    assert(JNI(Prepare)(ARGS, 3));
    assert(unlink(addr.sun_path) == 0);
    int replacement = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    assert(replacement >= 0 && bind(replacement, (struct sockaddr *)&addr, sizeof(addr)) == 0);
    assert(JNI(Finish)(ENV) == ESTALE);
    assert(!JNI(Prepare)(ARGS, 4));
    assert(JNI(Finish)(ENV) == ESTALE && access(addr.sun_path, F_OK) == 0);
    close(replacement);
    assert(unlink(addr.sun_path) == 0 && JNI(Prepare)(ARGS, 4));
    assert(JNI(Finish)(ENV) == 0);
    clean();
}

static void healthy_run(void) {
    assert(wl_test_server_start(ARGS));
    struct wl_display *a = wl_display_connect(addr.sun_path);
    struct wl_display *b = wl_display_connect(addr.sun_path);
    assert(a && b);
    assert(wl_display_roundtrip(a) >= 0 && wl_display_roundtrip(b) >= 0);
    wl_display_disconnect(a);
    assert(wl_display_roundtrip(b) >= 0);
    assert(wl_test_server_stop() == 0);
    wl_display_disconnect(b);
    clean();
}

int main(void) {
    alarm(15);
    char dir[] = "/tmp/oronix-run-XXXXXX";
    assert(mkdtemp(dir));
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/wl.sock", dir);
    base_fds = fd_count();
    g_wl_gpu.check_glock_unlocked = 1;
    prepare_failures();
    early_stop();
    healthy_run();
    healthy_run();
    assert(rmdir(dir) == 0);
    puts("wl_run_test: prepare, cancellation, cleanup and reconnect passed");
    return 0;
}
