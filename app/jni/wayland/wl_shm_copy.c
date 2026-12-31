/* Shared by the native compositor and the rendererless wlroots experiment. */
#include "wlgpu.h"

#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

/* Single static SIGBUS guard serialized by leaf g_shm_guard_lock so the signal handler never touches dynamic TLS. */
static pthread_mutex_t g_shm_guard_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t g_sigbus_once = PTHREAD_ONCE_INIT;
static struct sigaction g_old_sigbus;
static pid_t g_shm_guard_tid;
static uintptr_t g_shm_guard_lo;
static uintptr_t g_shm_guard_hi;
static sigjmp_buf g_shm_guard_jmp;

static void shm_sigbus_handler(int sig, siginfo_t *info, void *uctx) {
    pid_t tid = (pid_t)syscall(__NR_gettid);
    if (tid > 0 && __atomic_load_n(&g_shm_guard_tid, __ATOMIC_ACQUIRE) == tid && info) {
        uintptr_t addr = (uintptr_t)info->si_addr;
        if (addr >= g_shm_guard_lo && addr < g_shm_guard_hi) {
            __atomic_store_n(&g_shm_guard_tid, 0, __ATOMIC_RELAXED);
            siglongjmp(g_shm_guard_jmp, 1);
        }
    }
    if ((g_old_sigbus.sa_flags & SA_SIGINFO) && g_old_sigbus.sa_sigaction) {
        g_old_sigbus.sa_sigaction(sig, info, uctx);
        return;
    }
    if (g_old_sigbus.sa_handler == SIG_IGN) return;
    if (g_old_sigbus.sa_handler != SIG_DFL && g_old_sigbus.sa_handler != NULL) {
        g_old_sigbus.sa_handler(sig);
        return;
    }
    struct sigaction dfl;
    memset(&dfl, 0, sizeof(dfl));
    dfl.sa_handler = SIG_DFL;
    sigaction(sig, &dfl, NULL);
    if (info && info->si_code <= 0) {
        sigset_t set;
        sigemptyset(&set);
        sigaddset(&set, sig);
        sigprocmask(SIG_UNBLOCK, &set, NULL);
        raise(sig);
    }
}

static void install_sigbus_handler(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = shm_sigbus_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGBUS, &sa, &g_old_sigbus);
}

static __attribute__((noinline)) void copy_bgra_rows(uint32_t *dst_base, uint32_t dst_stride_px,
                                                     const uint8_t *src_base, uint32_t src_stride,
                                                     uint32_t w, uint32_t h, int opaque) {
    uint32_t alpha_or = opaque ? 0xFF000000U : 0U; /* XRGB8888 -> opaque */
    for (uint32_t y = 0; y < h; y++) {
        const uint32_t * restrict src = (const uint32_t *)(src_base + (size_t)y * src_stride);
        uint32_t * restrict dst = dst_base + (size_t)y * dst_stride_px;
        for (uint32_t x = 0; x < w; x++) {
            uint32_t p = src[x];
            dst[x] = (p & 0xFF00FF00U) | ((p & 0x00FF0000U) >> 16) | ((p & 0x000000FFU) << 16) | alpha_or;
        }
    }
}

int wl_shm_copy_bgra(uint32_t *dst_base, uint32_t dst_stride_px,
                     const uint8_t *src_base, uint32_t src_stride,
                     uint32_t w, uint32_t h, int opaque) {
    if (w == 0 || h == 0) return 1;
    pthread_once(&g_sigbus_once, install_sigbus_handler);
    pthread_mutex_lock(&g_shm_guard_lock);
    g_shm_guard_lo = (uintptr_t)src_base;
    g_shm_guard_hi = (uintptr_t)(src_base + (size_t)(h - 1) * src_stride + (size_t)w * 4);
    pid_t tid = (pid_t)syscall(__NR_gettid);
    if (sigsetjmp(g_shm_guard_jmp, 1) != 0) {
        __atomic_store_n(&g_shm_guard_tid, 0, __ATOMIC_RELEASE);
        pthread_mutex_unlock(&g_shm_guard_lock);
        return 0;
    }
    __atomic_store_n(&g_shm_guard_tid, tid, __ATOMIC_RELEASE);
    __atomic_signal_fence(__ATOMIC_SEQ_CST);
    copy_bgra_rows(dst_base, dst_stride_px, src_base, src_stride, w, h, opaque);
    __atomic_signal_fence(__ATOMIC_SEQ_CST);
    __atomic_store_n(&g_shm_guard_tid, 0, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_shm_guard_lock);
    return 1;
}
