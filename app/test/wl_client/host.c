/* Production listener and server loop, with only Android and the GPU stubbed.
 * Keep the compositor's private protocol types out of the client translation unit. */
#include "wl_test_harness.h"
#include "host.h"
#include <assert.h>
#include <semaphore.h>

static struct {
    char dir[64], path[96];
    ANativeWindow target;
    sem_t opened, closed;
    int id;
} host;

static void event(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)env; (void)cls;
    if (mid == g_mid_open) {
        assert(!host.id);
        host.id = va_arg(ap, jint);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);
        assert(host.id > 0 && va_arg(ap, jint) == getpid());
        assert(sem_post(&host.opened) == 0);
    } else if (mid == g_mid_close) {
        assert(host.id && va_arg(ap, jint) == host.id);
        assert(sem_post(&host.closed) == 0);
    }
}

const char *host_start(void) {
    strcpy(host.dir, "/tmp/oronix-client-XXXXXX");
    assert(mkdtemp(host.dir));
    snprintf(host.path, sizeof(host.path), "%s/w", host.dir);
    assert(!sem_init(&host.opened, 0, 0) && !sem_init(&host.closed, 0, 0));
    wl_test_gpu_enable_mock(1);
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){ .call_static_void = event });
    assert(wl_test_server_start(&g_wl_jni_env, (jclass)1, (jstring)host.path,
                                320, 200, 240, 150, 120, 60000));
    return host.path;
}

void host_bind(int width) {
    if (width) {
        assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
            &g_wl_jni_env, g_cls, host.id, (jobject)&host.target, width, 200, width, 200, 120, 0));
    } else {
        Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_wl_jni_env, g_cls, host.id);
    }
}

void host_open(void) {
    assert(!sem_wait(&host.opened));
    printf("OPEN window=%d\n", host.id);
    host_bind(320);
}

int host_shm_count(void) {
    assert(g_wl_gpu.present_shm_rc == 1);
    return __atomic_load_n(&g_wl_gpu.cnt_present_shm, __ATOMIC_RELAXED);
}

void host_vsync(uint64_t ns) {
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, host.id, (jlong)ns);
}

void host_stop(void) {
    assert(!sem_wait(&host.closed));
    assert(!wl_test_server_stop());
    assert(sem_trywait(&host.closed) == -1 && errno == EAGAIN);
    assert(!sem_destroy(&host.opened) && !sem_destroy(&host.closed));
    assert(!g_wl_gpu.live_gws && !g_wl_gpu.live_gbufs);
    assert(!rmdir(host.dir));
    printf("CLOSE window=%d\n", host.id);
}
