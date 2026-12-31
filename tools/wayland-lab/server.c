/* Rendererless Android experiment. Only the worker running runLab owns Wayland objects. */
#include "lab.h"
#include "wlgpu.h"
#include <android/native_window_jni.h>
#include <drm_fourcc.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <wayland-server-core.h>
#include <wlr/types/wlr_linux_dmabuf_v1.h>
#include <wlr/types/wlr_shm.h>
#include <wlr/types/wlr_subcompositor.h>
#include <wlr/types/wlr_xdg_decoration_v1.h>

struct window {
    ANativeWindow *target;
    struct wlr_xdg_toplevel *top;
    struct wl_listener commit, unmap, destroy;
    struct wlgpu_win *layer;
    struct wlgpu_buf *imported;
    struct wlr_buffer *reading;
    int fence;
    uint32_t last_tx;
    int maps, hides, frames;
    bool failed;
};

struct server {
    struct wl_display *display;
    struct wlr_xdg_decoration_manager_v1 *decorations;
    struct wl_listener new_top;
    struct window windows[WINDOWS];
};

// Process lifetime, like wlgpu's callback. A late binder wake carries no object pointer.
static int wake_fd = -1;
const char *lab_path; // Pinned until both client threads and the server have stopped.

void lab_wake(void) {
    int rc;
    do { rc = eventfd_write(wake_fd, 1); } while (rc < 0 && errno == EINTR);
}

static void release_import(struct window *w) {
    if (w->fence >= 0) close(w->fence);
    w->fence = -1;
    if (w->imported) wlgpu_free_dmabuf(w->imported);
    w->imported = NULL;
    if (w->reading) wlr_buffer_unlock(w->reading);
    w->reading = NULL;
}

static void retire(struct window *w) {
    if (w->reading) wlgpu_wait_idle();
    release_import(w);
    wlgpu_win_destroy(&w->layer);
    w->last_tx = 0;
}

static void unmap(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, unmap);
    w->hides++;
    retire(w);
}

static void destroy(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, destroy);
    wl_list_remove(&w->commit.link);
    wl_list_remove(&w->unmap.link);
    wl_list_remove(&w->destroy.link);
    w->top = NULL;
    retire(w);
}

static bool present(struct window *w, struct wlr_buffer *buffer) {
    if (buffer->width != SIDE || buffer->height != SIDE || !wlgpu_win_ensure(&w->layer)) return false;
    uint32_t generation = wlgpu_win_detach_gen(w->layer);
    wlgpu_win_set_tx_wake(w->layer, 1, 0);
    int width = ANativeWindow_getWidth(w->target), height = ANativeWindow_getHeight(w->target);
    struct wlr_shm_attributes shm;
    if (wlr_buffer_get_shm(buffer, &shm)) {
        // Read the FD directly. Do not nest wlroots' SIGBUS guard and wl_shm_copy_bgra.
        if (shm.format != DRM_FORMAT_XRGB8888 || shm.stride != SIDE * 4 || shm.offset != 0) return false;
        size_t len = SIDE * shm.stride;
        void *map = mmap(NULL, len, PROT_READ, MAP_SHARED, shm.fd, 0);
        if (map == MAP_FAILED) return false;
        int rc = wlgpu_present_shm(w->layer, generation, w->target, 0, 0, width, height,
                                   1, 120, 1, map, shm.stride, SIDE, SIDE, 0, 0, 0, 0);
        munmap(map, len);
        return rc == 1;
    }
    struct wlr_dmabuf_attributes dm;
    if (w->reading || !wlr_buffer_get_dmabuf(buffer, &dm) || dm.n_planes != 1 ||
        dm.format != DRM_FORMAT_XRGB8888 || dm.modifier != DRM_FORMAT_MOD_LINEAR) return false;
    int fd = fcntl(dm.fd[0], F_DUPFD_CLOEXEC, 0);
    if (fd < 0) return false;
    w->imported = wlgpu_import_dmabuf(fd, SIDE, SIDE, dm.offset[0], dm.stride[0], dm.format, dm.modifier);
    if (!w->imported) return false;
    w->reading = wlr_buffer_lock(buffer);
    int rc = wlgpu_present_rect_try(w->layer, generation, w->target, 0, 0, width, height,
                                    1, 120, 1, 0, 0, 0, 0, w->imported, 3, &w->fence);
    if (w->fence < 0) {
        // A missing sync FD can also mean a wait timed out after submission.
        // Finish the queue before returning storage to the client in that case.
        wlgpu_wait_idle();
        release_import(w);
    }
    return rc == 1;
}

static void commit(struct wl_listener *listener, void *data) {
    struct window *w = wl_container_of(listener, w, commit);
    struct wlr_surface *surface = data;
    if (w->top->base->initial_commit) {
        struct server *server = w->top->base->data;
        struct wlr_xdg_toplevel_decoration_v1 *deco;
        wl_list_for_each(deco, &server->decorations->decorations, link) {
            if (deco->toplevel == w->top) {
                wlr_xdg_toplevel_decoration_v1_set_mode(deco, WLR_XDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
            }
        }
        wlr_xdg_toplevel_set_size(w->top, SIDE, SIDE);
        w->maps++;
    }
    if (!surface->current.buffer) return;
    if (!present(w, surface->current.buffer)) {
        LOG("buffer rejected: %s", wlgpu_last_error());
        w->failed = true;
        return;
    }
    // Creating an ASurfaceControl clears the previous wake request. Arm after
    // submission, then check for a transaction that finished before arming.
    wlgpu_win_set_tx_wake(w->layer, 1, 1);
    if (wlgpu_win_tx_done_seq(w->layer, NULL) != w->last_tx) lab_wake();
}

static void new_top(struct wl_listener *listener, void *data) {
    struct server *server = wl_container_of(listener, server, new_top);
    struct wlr_xdg_toplevel *top = data;
    struct window *w = wl_client_get_user_data(wl_resource_get_client(top->resource));
    if (w->top) {
        w->failed = true;
        return;
    }
    w->top = top;
    top->base->data = server;
    w->commit.notify = commit;
    w->unmap.notify = unmap;
    w->destroy.notify = destroy;
    wl_signal_add(&top->base->surface->events.commit, &w->commit);
    wl_signal_add(&top->base->surface->events.unmap, &w->unmap);
    wl_signal_add(&top->events.destroy, &w->destroy);
}

static bool setup(struct server *s, bool dma, const char *driver) {
    struct wl_display *d = s->display;
    uint32_t formats[] = { DRM_FORMAT_ARGB8888, DRM_FORMAT_XRGB8888 };
    if (!wlr_compositor_create(d, 6, NULL) || !wlr_subcompositor_create(d) ||
        !wlr_shm_create(d, 1, formats, 2)) return false;
    struct wlr_xdg_shell *shell = wlr_xdg_shell_create(d, 3);
    s->decorations = wlr_xdg_decoration_manager_v1_create(d);
    if (!shell || !s->decorations) return false;
    s->new_top.notify = new_top;
    wl_signal_add(&shell->events.new_toplevel, &s->new_top);
    if (!dma) return true;
    if (!wlgpu_init_target(driver, driver ? WLGPU_TARGET_CUSTOM_ICD : WLGPU_TARGET_SYSVK)) {
        LOG("Vulkan unavailable: %s", wlgpu_last_error());
        return false;
    }
    struct wlr_linux_dmabuf_feedback_v1 fb = {0};
    struct wlr_linux_dmabuf_feedback_v1_tranche *t = wlr_linux_dmabuf_feedback_add_tranche(&fb);
    bool ok = t && wlr_drm_format_set_add(&t->formats, DRM_FORMAT_XRGB8888, DRM_FORMAT_MOD_LINEAR)
        && wlr_linux_dmabuf_v1_create(d, 3, &fb);
    wlr_linux_dmabuf_feedback_v1_finish(&fb);
    return ok;
}

// The test app alone owns this socket in its cache directory. Bind each accepted
// connection to its Android target once, before dispatching any client requests.
static bool connect_peers(struct server *s, const char *path, struct exercise *test) {
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    if (strlen(path) >= sizeof(addr.sun_path)) return false;
    strcpy(addr.sun_path, path);
    int listener = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (listener < 0) return false;
    unlink(path);
    bool ok = bind(listener, (struct sockaddr *)&addr, sizeof(addr)) == 0 && listen(listener, 2) == 0;
    for (int i = 0; ok && i < WINDOWS; ++i) {
        int fd = test[i].fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        ok = fd >= 0 && connect(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0;
        if (!ok) break;
        int peer = accept4(listener, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        struct wl_client *c = peer >= 0 ? wl_client_create(s->display, peer) : NULL;
        if (c) wl_client_set_user_data(c, &s->windows[i], NULL);
        else {
            if (peer >= 0) close(peer);
            ok = false;
        }
    }
    close(listener);
    unlink(path);
    return ok;
}

static void report(JNIEnv *env, jobject activity, const char *message) {
    LOG("%s", message);
    jclass cls = (*env)->GetObjectClass(env, activity);
    jmethodID method = (*env)->GetMethodID(env, cls, "result", "(Ljava/lang/String;)V");
    jstring text = (*env)->NewStringUTF(env, message);
    (*env)->CallVoidMethod(env, activity, method, text);
}

static bool dispatch(struct server *s, int cancel, struct exercise *test, JNIEnv *env, jobject activity) {
    struct wl_event_loop *loop = wl_display_get_event_loop(s->display);
    bool passed = false;
    for (;;) {
        wl_display_flush_clients(s->display);
        struct pollfd fds[3 + WINDOWS] = {
            { wl_event_loop_get_fd(loop), POLLIN, 0 }, { cancel, POLLIN, 0 }, { wake_fd, POLLIN, 0 }
        };
        for (int i = 0; i < WINDOWS; ++i) fds[3+i] = (struct pollfd){ s->windows[i].fence, POLLIN, 0 };
        int rc = poll(fds, 3 + WINDOWS, passed ? -1 : 10000);
        if (rc < 0 && errno == EINTR) continue;
        if (rc <= 0) return false;
        if (fds[1].revents) return true;
        if (fds[2].revents) {
            eventfd_t count;
            if (eventfd_read(wake_fd, &count) < 0 && errno != EAGAIN) return false;
        }
        for (int i = 0; i < WINDOWS; ++i) {
            struct window *w = &s->windows[i];
            if (fds[3+i].revents & (POLLERR | POLLHUP | POLLNVAL)) return false;
            if (fds[3+i].revents & POLLIN) release_import(w);
            if (!w->top || !w->layer || w->reading) continue;
            uint64_t us;
            uint32_t seq = wlgpu_win_tx_done_seq(w->layer, &us);
            if (seq == w->last_tx) continue;
            w->last_tx = seq;
            struct timespec ts = { us / 1000000, (us % 1000000) * 1000 };
            wlr_surface_send_frame_done(w->top->base->surface, &ts);
            w->frames++;
        }
        if (wl_event_loop_dispatch(loop, 0) < 0) return false;
        for (int i = 0; i < WINDOWS; ++i) if (s->windows[i].failed) return false;
        int finished = 0;
        for (int i = 0; i < WINDOWS; ++i) {
            int result = atomic_load(&test[i].result);
            if (result < 0) return false;
            finished += result;
        }
        if (!passed && finished == WINDOWS) {
            for (int i = 0; i < WINDOWS; ++i) {
                struct window *w = &s->windows[i];
                if (w->frames != ROUNDS + STREAM || w->maps != ROUNDS || w->hides != ROUNDS-1) return false;
            }
            report(env, activity, test[1].dma ? "PASS   SHM + DMA-BUF" : "PASS   SHM + SHM");
            passed = true;
        }
    }
}

JNIEXPORT void JNICALL Java_today_honkai_oronix_waylandlab_LabActivity_runLab(
        JNIEnv *env, jobject activity, jobject left, jobject right, jstring socket_path,
        jint cancel, jboolean dma, jstring icd) {
    struct server s = { .display = wl_display_create() };
    struct exercise test[WINDOWS] = {{.fd = -1}, {.fd = -1, .index = 1, .dma = dma}};
    pthread_t threads[WINDOWS];
    int started = 0;
    bool ok = false;
    if (wake_fd < 0) wake_fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    for (int i = 0; i < WINDOWS; ++i) {
        s.windows[i].fence = -1;
        s.windows[i].target = ANativeWindow_fromSurface(env, i ? right : left);
    }
    if (!s.display || wake_fd < 0 || !s.windows[0].target || !s.windows[1].target) goto end;
    lab_path = (*env)->GetStringUTFChars(env, socket_path, NULL);
    if (!lab_path) goto end;
    const char *driver = icd ? (*env)->GetStringUTFChars(env, icd, NULL) : NULL;
    bool ready = setup(&s, dma, driver);
    if (driver) (*env)->ReleaseStringUTFChars(env, icd, driver);
    if (!ready) goto end;
    wlgpu_set_wake_cb(lab_wake);
    if (!connect_peers(&s, lab_path, test)) goto end;
    for (; started < WINDOWS; ++started) {
        if (pthread_create(&threads[started], NULL, lab_client, &test[started]) != 0) goto end;
    }
    ok = dispatch(&s, cancel, test, env, activity);
end:
    if (!ok) report(env, activity, "FAIL   See OronixLab log");
    if (s.new_top.link.next) wl_list_remove(&s.new_top.link);
    if (s.display) wl_display_destroy_clients(s.display);
    for (int i = 0; i < WINDOWS; ++i) {
        if (i < started) pthread_join(threads[i], NULL);
        else if (test[i].fd >= 0) close(test[i].fd);
    }
    if (s.display) wl_display_destroy(s.display);
    for (int i = 0; i < WINDOWS; ++i) {
        if (s.windows[i].target) ANativeWindow_release(s.windows[i].target);
    }
    wlgpu_set_wake_cb(NULL);
    if (dma) wlgpu_shutdown();
    if (lab_path) (*env)->ReleaseStringUTFChars(env, socket_path, lab_path);
    lab_path = NULL;
    LOG("stopped");
}
