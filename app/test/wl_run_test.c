/* W2a: exercise the Java owner's four JNI calls against a real Unix listener. */
#include "wl_test_harness.h"
#include <assert.h>
#include <dirent.h>
#include <semaphore.h>
#include <stdatomic.h>

#define JNI(name) Java_today_honkai_oronix_WaylandServer_native##name
#define ENV &g_wl_jni_env, (jclass)1
#define ARGS ENV, (jstring)addr.sun_path, 1920, 1080, 240, 150, 120, 60000

static struct sockaddr_un addr = { .sun_family = AF_UNIX };
static int base_fds;
static sem_t parked, resume;
static enum { NORMAL, LISTEN, EVENTFD, STAT, UNLINK, BEFORE_POLL, INTERRUPT,
              POLL_FAIL, LISTENER_BAD, WAKE_HUP, WAKE_BAD } fault;
static int poll_calls, wake_writes, wake_reads;
static atomic_int inject_exit;

int __real_listen(int fd, int backlog);
int __real_eventfd(unsigned int init, int flags);
int __real_lstat(const char *path, struct stat *st);
int __real_unlink(const char *path);
int __real_poll(struct pollfd *fds, nfds_t n, int ms);
ssize_t __real_write(int fd, const void *buf, size_t len);
ssize_t __real_read(int fd, void *buf, size_t len);

int __wrap_listen(int fd, int backlog) {
    wl_test_assert_glock_unlocked("listen");
    assert(!g_running && access(addr.sun_path, F_OK) == 0);
    if (fault == LISTEN) { errno = EADDRINUSE; return -1; }
    return __real_listen(fd, backlog);
}

int __wrap_eventfd(unsigned int init, int flags) {
    if (fault == EVENTFD) { errno = EMFILE; return -1; }
    return __real_eventfd(init, flags);
}

int __wrap_lstat(const char *path, struct stat *st) {
    if (fault == STAT && g_sock_path[0]) { errno = EIO; return -1; }
    return __real_lstat(path, st);
}

int __wrap_unlink(const char *path) {
    if (fault == UNLINK && g_sock_path[0]) { errno = EACCES; return -1; }
    return __real_unlink(path);
}

ssize_t __wrap_write(int fd, const void *buf, size_t len) {
    if (fault == INTERRUPT && fd == g_wake_fd && !wake_writes++) {
        errno = EINTR;
        return -1;
    }
    return __real_write(fd, buf, len);
}

ssize_t __wrap_read(int fd, void *buf, size_t len) {
    if (fault == INTERRUPT && fd == g_wake_fd && !wake_reads++) {
        errno = EINTR;
        return -1;
    }
    return __real_read(fd, buf, len);
}

ssize_t __wrap___read_chk(int fd, void *buf, size_t len, size_t cap) {
    assert(len <= cap);
    return __wrap_read(fd, buf, len);
}

int __wrap_poll(struct pollfd *fds, nfds_t n, int ms) {
    if (n < 2 || fds[0].fd != g_listen_fd) return __real_poll(fds, n, ms);
    assert(fault != BEFORE_POLL && fds[1].fd == g_wake_fd);
    if (fault >= INTERRUPT && !poll_calls++) { errno = EINTR; return -1; }
    if (fault >= POLL_FAIL && inject_exit) {
        assert(sem_post(&parked) == 0 && sem_wait(&resume) == 0);
        if (fault == POLL_FAIL) { errno = ENOMEM; return -1; }
        if (fault == LISTENER_BAD) fds[0].revents = POLLNVAL;
        else fds[1].revents = fault == WAKE_HUP ? POLLHUP : POLLERR;
        return 1;
    }
    return __real_poll(fds, n, ms);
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
    assert(!g_running && !g_cls && !g_mid_open && !g_ncbs && !g_nrels);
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

    for (fault = LISTEN; fault <= EVENTFD; fault++) {
        int shutdowns = g_wl_gpu.cnt_shutdown;
        assert(JNI(InitGpu)(ENV, NULL, WLGPU_TARGET_SYSVK));
        assert(!wl_test_server_start(ARGS));
        assert(g_wl_gpu.cnt_shutdown == shutdowns + 1);
        clean();
    }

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
    fault = BEFORE_POLL;
    assert(JNI(Prepare)(ARGS, 2));
    uint64_t full = UINT64_MAX - 1; /* Subsequent wakes return EAGAIN. */
    assert(write(g_wake_fd, &full, sizeof(full)) == sizeof(full));
    pthread_mutex_lock(&g_lock);
    queue_cb(CB_CLOSE, 17, NULL, NULL);
    pthread_mutex_unlock(&g_lock);
    JNI(RequestStop)(ENV);
    assert(JNI(Loop)(ENV) == 0 && !g_running && g_ncbs == 1);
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

static int connect_client(void) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    assert(fd >= 0 && connect(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0);
    return fd;
}

static void roundtrip(int fd) {
    static uint32_t id = 30;
    uint32_t req[] = {1, 12u << 16, ++id}, reply[6];
    assert(send(fd, req, sizeof(req), MSG_NOSIGNAL) == sizeof(req));
    assert(recv(fd, reply, sizeof(reply), MSG_WAITALL) == sizeof(reply));
    assert(reply[0] == id && reply[1] == (12u << 16)); /* wl_callback.done */
    assert(reply[3] == 1 && reply[4] == ((12u << 16) | 1) && reply[5] == id);
}

static void healthy_run(void) {
    fault = INTERRUPT;
    poll_calls = wake_reads = wake_writes = 0;
    assert(wl_test_server_start(ARGS));
    wake_server();
    int a = connect_client(), b = connect_client();
    roundtrip(a);
    roundtrip(b);
    assert(shutdown(a, SHUT_WR) == 0);
    char byte;
    assert(recv(a, &byte, 1, 0) == 0);
    close(a);
    roundtrip(b);
    assert(wl_test_server_stop() == 0);
    close(b);
    assert(poll_calls > 1 && wake_reads > 1 && wake_writes > 1);
    clean();
}

static void unexpected_exit(int mode, int expected) {
    fault = mode;
    poll_calls = 0;
    inject_exit = 0;
    int shutdowns = g_wl_gpu.cnt_shutdown;
    assert(JNI(InitGpu)(ENV, NULL, WLGPU_TARGET_SYSVK));
    assert(wl_test_server_start(ARGS));
    int client = connect_client();
    roundtrip(client);
    inject_exit = 1;
    wake_server();
    assert(sem_wait(&parked) == 0);
    int old_fd = g_wake_fd;
    void (*late_wake)(void) = g_wl_gpu.wake_cb;
    ANativeWindow sink = {0}, cursor = {0};
    assert(JNI(StreamSinkOpenEx)(ENV, &sink, &cursor, 64, 64, 60, WLGPU_SINK_MODE_DESKTOP, 0, g_running) > 0);
    struct sink_ref *retired = calloc(1, sizeof(*retired));
    assert(retired);
    retired->surface = g_wl_jni_env->NewGlobalRef(&g_wl_jni_env, &sink);
    wl_retire_jobject(retired);

    struct shm_buf *buf = calloc(1, sizeof(*buf));
    assert(buf);
    buf->refs = buf->is_dmabuf = 1;
    buf->gpu = wlgpu_import_dmabuf(-1, 8, 8, 0, 32, 0, 0);
    int fence = eventfd(0, EFD_CLOEXEC);
    assert(fence >= 0 && buf->gpu);
    pthread_mutex_lock(&g_lock);
    g_rels[g_nrels++] = (struct pending_rel){ .fd = fence, .cidx = -1, .buf = buf };
    struct wlgpu_win *gw = NULL;
    wlgpu_win_ensure(&gw);
    defer_destroy_gpu_win(&gw);
    queue_cb_bytes(CB_CLIP_SET, 0, (const uint8_t *)"a", 1, 0, 0, 0);
    pthread_mutex_unlock(&g_lock);

    assert(sem_post(&resume) == 0);
    assert(wl_test_server_join() == expected && g_wl_gpu.cnt_shutdown == shutdowns + 1);
    char byte;
    assert(recv(client, &byte, 1, 0) == 0);
    close(client);
    clean();
    int reused = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    assert(reused >= 0 && dup2(reused, old_fd) == old_fd);
    late_wake();
    uint64_t value;
    assert(read(old_fd, &value, sizeof(value)) < 0 && errno == EAGAIN);
    if (reused != old_fd) close(reused);
    close(old_fd);
    healthy_run();
}

int main(void) {
    alarm(15);
    char dir[] = "/tmp/oronix-run-XXXXXX";
    assert(mkdtemp(dir));
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/wl.sock", dir);
    assert(sem_init(&parked, 0, 0) == 0 && sem_init(&resume, 0, 0) == 0);
    base_fds = fd_count();
    g_wl_gpu.check_glock_unlocked = 1;
    prepare_failures();
    early_stop();
    healthy_run();
    unexpected_exit(POLL_FAIL, ENOMEM);
    unexpected_exit(LISTENER_BAD, EBADF);
    unexpected_exit(WAKE_HUP, EPIPE);
    unexpected_exit(WAKE_BAD, EIO);
    sem_destroy(&parked);
    sem_destroy(&resume);
    assert(rmdir(dir) == 0);
    puts("wl_run_test: prepare, cancellation, poll faults, cleanup and reconnect passed");
    return 0;
}
