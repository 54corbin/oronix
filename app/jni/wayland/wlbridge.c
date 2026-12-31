/* Wake source shared with Android and GPU completion callbacks. */
#include "wlbridge_priv.h"

pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
jclass g_cls;

jlong g_running;
int g_hud_enabled;
int g_listen_fd = -1;
int g_wake_fd = -1;
/* Leaf lock. GPU callbacks can wake without holding g_lock. Pin the fd through write. */
static pthread_mutex_t g_wake_lock = PTHREAD_MUTEX_INITIALIZER;
char g_sock_path[256];
int g_next_win_id = 1;
int g_keymap_fd = -1;
int set_wake_fd(int fd) {
    pthread_mutex_lock(&g_wake_lock);
    int old = g_wake_fd;
    g_wake_fd = fd;
    pthread_mutex_unlock(&g_wake_lock);
    return old >= 0 && close(old) != 0 ? errno : 0;
}

void wake_server(void) {
    int error = 0;
    pthread_mutex_lock(&g_wake_lock);
    if (g_wake_fd >= 0) {
        int rc;
        do rc = eventfd_write(g_wake_fd, 1); while (rc < 0 && errno == EINTR);
        /* EAGAIN means there is already a wake pending. */
        if (rc < 0 && errno != EAGAIN) error = errno;
    }
    pthread_mutex_unlock(&g_wake_lock);
    if (error) LOGE("Wayland wake failed: %s", strerror(error));
}

int32_t log_to_phys(int32_t v, int32_t s120) {
    if (s120 <= 0) s120 = 120;
    int64_t p = (int64_t)v * s120;
    return (int32_t)(p >= 0 ? (p + 60) / 120 : (p - 60) / 120);
}

int32_t phys_to_log(int32_t v, int32_t s120) {
    if (s120 <= 0) s120 = 120;
    int32_t l = (int32_t)(((int64_t)v * 120 + s120 / 2) / s120);
    return l > 0 ? l : 1;
}

uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)ts.tv_nsec / 1000ULL;
}
