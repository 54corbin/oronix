/* Real server loop, Unix peers and controlled JNI / poll boundaries. */
#include "wl_test_harness.h"
#include <assert.h>
#include <semaphore.h>
#include <stdatomic.h>

static sem_t paused, resume_loop, closed;
static _Atomic int pause_poll;
static _Thread_local int service, fail_malloc, fail_realloc;
static int pause_string, watch_input, reenter, exception, refs;
static enum fault { NONE, GROW, COPY, STRING, THROW, CANCEL } fault;
static int count, close_count, clip_attempts;
static struct event { enum cb_kind kind; int id, arg; } events[2048];
static struct sockaddr_un addr = { .sun_family = AF_UNIX };

static void wait_for(sem_t *s) {
    while (sem_wait(s)) assert(errno == EINTR);
}

static void pause_service(void) {
    assert(service);
    sem_post(&paused);
    wait_for(&resume_loop);
}

int __real_poll(struct pollfd *, nfds_t, int);
int __wrap_poll(struct pollfd *fds, nfds_t n, int ms) {
    if (service) {
        if (watch_input) {
            /* Only an incomplete sync header remains when the batch is done. */
            if (g_clients[0].in_len > 8) assert(ms == 0);
            else assert(g_clients[0].in_len == 8 && ms == -1);
        }
        if (ms == -1 && atomic_exchange(&pause_poll, 0)) pause_service();
    }
    return __real_poll(fds, n, ms);
}

void *__real_malloc(size_t);
void *__real_realloc(void *, size_t);
void *__wrap_malloc(size_t n) {
    if (fail_malloc) { fail_malloc = 0; return NULL; }
    return __real_malloc(n);
}
void *__wrap_realloc(void *p, size_t n) {
    if (fail_realloc) { fail_realloc = 0; return NULL; }
    return __real_realloc(p, n);
}

static jmethodID lookup(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    (void)env; (void)cls;
    service = 1;
    if (!strcmp(name, "onWindowOpen"))
        assert(!strcmp(sig, "(ILjava/lang/String;Ljava/lang/String;I)V"));
    return (jmethodID)name;
}

static jstring new_string(JNIEnv *env, const char *s) {
    (void)env;
    assert(service && !exception);
    if (fault == STRING && refs) {
        exception = 1; /* Failure creating the second local reference. */
        return NULL;
    }
    if (pause_string) {
        pause_string = 0;
        pause_service();
    }
    refs++;
    return (jstring)s;
}

static jbyteArray new_bytes(JNIEnv *env, jsize len) {
    (void)env;
    static struct wl_test_byte_array bytes;
    bytes.len = len;
    refs++;
    return (jbyteArray)&bytes;
}

static void delete_ref(JNIEnv *env, jobject obj) {
    (void)env;
    assert(obj && refs > 0);
    refs--;
}

static jboolean check_exception(JNIEnv *env) { (void)env; return exception; }
static void clear_exception(JNIEnv *env) { (void)env; exception = 0; }

static void capture(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    assert(service && !exception && count < (int)(sizeof(events) / sizeof(events[0])));
    if (mid == g_mid_clip_set || mid == g_mid_clip_file) {
        assert(refs == (mid == g_mid_clip_set ? 1 : 2));
        clip_attempts++;
        exception = 1;
        return;
    }
    struct event *ev = &events[count++];
    *ev = (struct event){ .id = va_arg(ap, jint) };
    if (mid == g_mid_open) {
        ev->kind = CB_OPEN;
        const char *title = (const char *)va_arg(ap, jstring);
        const char *app_id = (const char *)va_arg(ap, jstring);
        ev->arg = !strcmp(title, "abc") && !strcmp(app_id, "app");
        assert(ev->arg || (!strcmp(title, "Linux") && !app_id[0]));
        assert(va_arg(ap, jint) == getpid());
        if (reenter) {
            reenter = 0;
            pthread_mutex_lock(&g_lock);
            queue_cb(CB_ACTIVATE, ev->id, NULL, NULL);
            pthread_mutex_unlock(&g_lock);
            Java_today_honkai_oronix_WaylandServer_nativePointer(env, cls, ev->id, 0, 0, 1, 1, 1, 0);
            assert(count == 1); /* No recursive drain. */
        }
    } else if (mid == g_mid_close) {
        ev->kind = CB_CLOSE;
        if (++close_count == 1) sem_post(&closed);
    } else if (mid == g_mid_title || mid == g_mid_app_id) {
        ev->kind = mid == g_mid_title ? CB_TITLE : CB_APP_ID;
        ev->arg = atoi((const char *)va_arg(ap, jstring));
    } else if (mid == g_mid_parent || mid == g_mid_modal || mid == g_mid_popup_open) {
        ev->kind = mid == g_mid_parent ? CB_PARENT : mid == g_mid_modal ? CB_MODAL : CB_POPUP_OPEN;
        ev->arg = va_arg(ap, jint);
    } else if (mid == g_mid_popup_close) ev->kind = CB_POPUP_CLOSE;
    else if (mid == g_mid_client_size) ev->kind = CB_CLIENT_SIZE;
    else if (mid == g_mid_vsync) ev->kind = CB_VSYNC;
    else if (mid == g_mid_activate) ev->kind = CB_ACTIVATE;
    else assert(0);
    if (fault == THROW) exception = 1;
}

static void start(void) {
    count = close_count = 0;
    assert(wl_test_server_start(&g_wl_jni_env, (jclass)1, (jstring)addr.sun_path,
                                1920, 1080, 240, 150, 120, 60000));
}

static void send_all(int fd, const void *data, size_t n) {
    const char *p = data;
    while (n) {
        ssize_t sent = send(fd, p, n, MSG_NOSIGNAL);
        assert(sent > 0);
        p += sent;
        n -= (size_t)sent;
    }
}

static void expect_done(int fd, uint32_t id) {
    for (;;) {
        uint32_t h[2], body[256];
        assert(recv(fd, h, sizeof(h), MSG_WAITALL) == sizeof(h));
        size_t len = (h[1] >> 16) - 8;
        assert(len <= sizeof(body));
        assert(recv(fd, body, len, MSG_WAITALL) == (ssize_t)len);
        if (h[0] == id) {
            assert(h[1] == (12U << 16)); /* wl_callback.done */
            return;
        }
        assert(h[0] != 1 || (h[1] & 0xffff) != 0);
    }
}

static int connect_peer(void) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    assert(fd >= 0 && !connect(fd, (struct sockaddr *)&addr, sizeof(addr)));
    uint32_t sync[] = {1, 12U << 16, 101};
    send_all(fd, sync, sizeof(sync));
    expect_done(fd, 101);
    return fd;
}

struct requests { uint32_t data[8192]; size_t n; };

static void append(struct requests *r, uint32_t id, uint16_t op, const void *data, size_t n) {
    assert(r->n + 2 + n / 4 <= sizeof(r->data) / 4);
    r->data[r->n++] = id;
    r->data[r->n++] = ((uint32_t)(n + 8) << 16) | op;
    if (n) memcpy(&r->data[r->n], data, n);
    r->n += n / 4;
}

#define REQ(r, id, op, ...) do { \
    const uint32_t args[] = {__VA_ARGS__}; \
    append(r, id, op, args, sizeof(args)); \
} while (0)

static void bind_global(struct requests *r, int name, const char *iface, int id) {
    struct msg_buf m = {0};
    mb_u32(&m, name); mb_str(&m, iface); mb_u32(&m, 1); mb_u32(&m, id);
    append(r, 2, 0, m.b, m.n);
}

static void toplevel(struct requests *r, int surface) {
    REQ(r, 3, 0, surface);
    REQ(r, 4, 2, surface + 1, surface);
    REQ(r, surface + 1, 1, surface + 2);
}

static void setup(struct requests *r) {
    REQ(r, 1, 1, 2);
    bind_global(r, G_COMPOSITOR, "wl_compositor", 3);
    bind_global(r, G_XDG_BASE, "xdg_wm_base", 4);
    toplevel(r, 5);
}

/* T4: pause after taking OPEN, before entering Java. Force the competing JNI
 * paths to encounter another pending event, and disconnect before resuming. */
static void test_order(void) {
    pause_string = reenter = 1;
    start();
    int fd = connect_peer();
    struct requests r = {0};
    setup(&r);
    bind_global(&r, G_SEAT, "wl_seat", 8);
    bind_global(&r, G_DATA_MGR, "wl_data_device_manager", 9);
    REQ(&r, 9, 1, 10, 8);
    REQ(&r, 5, 6);
    send_all(fd, r.data, 4 * r.n);
    wait_for(&paused);
    pthread_mutex_lock(&g_lock);
    int id = g_wins[0].win_id;
    assert(g_ncbs == 0 && id > 0);
    queue_cb(CB_VSYNC, id, NULL, NULL);
    pthread_mutex_unlock(&g_lock);
    JNIEnv *env = &g_wl_jni_env;
    ANativeWindow window = {1};
    Java_today_honkai_oronix_WaylandServer_nativePointer(env, g_cls, id, 0, 0, 1, 1, 1, 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        env, g_cls, id, (jobject)&window, 800, 600, 800, 600, 120, 0));
    wl_test_map_toplevel(id);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDndEnter(env, g_cls, id, 1, 1, NULL));
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(env, g_cls, id);
    close(fd);
    assert(count == 0);
    sem_post(&resume_loop);
    wait_for(&closed);
    assert(!wl_test_server_stop());
    enum cb_kind order[] = {CB_OPEN, CB_MODAL, CB_VSYNC, CB_CLIENT_SIZE, CB_ACTIVATE, CB_CLOSE};
    assert(count == 6);
    for (int i = 0; i < count; i++) assert(events[i].kind == order[i] && events[i].id == id);
}

/* Hold the loop at poll, transfer all bytes into the real client's input buffer,
 * then let the loop consume them without any further POLLIN on this client. */
static void preload(int fd, const struct requests *r) {
    pause_poll = 1;
    wake_server();
    wait_for(&paused);
    send_all(fd, r->data, r->n * 4);
    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[0];
    assert(c->in_use && !c->in_len && c->in_cap >= r->n * 4);
    while (c->in_len < r->n * 4) {
        ssize_t n = recv(c->fd, c->in_buf + c->in_len, r->n * 4 - c->in_len, 0);
        assert(n > 0);
        c->in_len += (size_t)n;
    }
    pthread_mutex_unlock(&g_lock);
}

static void send_with_fd(int fd, const void *data, size_t n, int send_fd) {
    struct iovec iov = { .iov_base = (void *)data, .iov_len = n };
    char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof(cbuf));
    struct msghdr msg = {
        .msg_iov = &iov, .msg_iovlen = 1,
        .msg_control = cbuf, .msg_controllen = sizeof(cbuf),
    };
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &send_fd, sizeof(int));
    ssize_t sent = sendmsg(fd, &msg, MSG_NOSIGNAL);
    assert(sent == (ssize_t)n);
}

static uint32_t expect_xdg_configure(int fd, uint32_t xdg_id) {
    for (;;) {
        uint32_t h[2], body[64];
        assert(recv(fd, h, sizeof(h), MSG_WAITALL) == sizeof(h));
        uint32_t sz = h[1] >> 16;
        assert(sz >= 8 && !(sz & 3) && sz - 8 <= sizeof(body));
        if (sz > 8) assert(recv(fd, body, sz - 8, MSG_WAITALL) == (ssize_t)(sz - 8));
        if (h[0] == xdg_id && (h[1] & 0xffff) == 0) {
            assert(sz == 12);
            return body[0];
        }
        assert(h[0] != 1 || (h[1] & 0xffff) != 0);
    }
}

static void test_short_lived(void) {
    start();
    int fd = connect_peer();
    /* Set up SHM 1x1 buffer and popup initial configure so the burst can legally map & destroy it. */
    struct requests pre = {0};
    setup(&pre);
    bind_global(&pre, G_SHM, "wl_shm", 17);
    bind_global(&pre, G_XDG_DIALOG, "xdg_wm_dialog_v1", 15);
    send_all(fd, pre.data, pre.n * 4);
    int mfd = wl_test_make_memfd("cb-short-shm", 16, 0xFF112233U);
    struct requests pool_req = {0};
    REQ(&pool_req, 17, 0, 18, 16);     /* wl_shm.create_pool(18, fd, 16) */
    send_with_fd(fd, pool_req.data, pool_req.n * 4, mfd);
    close(mfd);

    struct requests pre2 = {0};
    REQ(&pre2, 18, 0, 19, 0, 1, 1, 4, 0); /* wl_shm_pool.create_buffer(19, 0, 1, 1, 4, ARGB8888) */
    REQ(&pre2, 5, 6);
    toplevel(&pre2, 8);
    REQ(&pre2, 10, 1, 7);                 /* parent */
    REQ(&pre2, 10, 2, 4, 0x636261);       /* title "abc" */
    REQ(&pre2, 10, 3, 4, 0x707061);       /* app_id "app" */
    REQ(&pre2, 15, 1, 16, 10);
    REQ(&pre2, 16, 1);                    /* set_modal */
    REQ(&pre2, 8, 6);
    REQ(&pre2, 4, 1, 11);                 /* positioner */
    REQ(&pre2, 11, 1, 36, 24);
    REQ(&pre2, 3, 0, 12);
    REQ(&pre2, 4, 2, 13, 12);
    REQ(&pre2, 13, 2, 14, 9, 11);         /* popup on child */
    REQ(&pre2, 12, 6);                    /* popup initial bufferless commit */
    send_all(fd, pre2.data, pre2.n * 4);
    uint32_t pop_serial = expect_xdg_configure(fd, 13);

    /* Now preload title + popup ack/attach/commit/destroy + child/parent destroy in one burst
     * and pause on CB_TITLE so all live objects are destroyed before Java consumes the burst. */
    struct requests r = {0};
    REQ(&r, 10, 2, 4, 0x333231);          /* title "123" */
    REQ(&r, 13, 4, pop_serial);           /* xdg_surface.ack_configure(pop_serial) */
    REQ(&r, 12, 1, 19, 0, 0);             /* wl_surface.attach(19, 0, 0) */
    REQ(&r, 12, 6);                       /* wl_surface.commit -> maps popup (CB_POPUP_OPEN) */
    REQ(&r, 14, 0);                       /* xdg_popup.destroy (CB_POPUP_CLOSE) */
    REQ(&r, 10, 0);                       /* child xdg_toplevel.destroy (CB_CLOSE) */
    REQ(&r, 7, 0);                        /* parent xdg_toplevel.destroy (CB_CLOSE) */
    preload(fd, &r);
    pause_string = 1;
    wake_server();
    sem_post(&resume_loop);
    wait_for(&paused);
    assert(!g_wins[0].in_use && !g_wins[1].in_use && !g_popups[0].in_use);
    sem_post(&resume_loop);
    wait_for(&closed);
    pause_poll = 1;
    wake_server();
    wait_for(&paused);
    assert(count == 10);
    int parent = events[0].id, child = events[2].id;
    assert(parent != child && events[0].kind == CB_OPEN && events[1].kind == CB_MODAL);
    assert(events[2].kind == CB_OPEN && events[2].arg && events[3].kind == CB_PARENT && events[3].arg == parent);
    assert(events[4].kind == CB_MODAL && events[4].arg == WL_MODAL_EXPLICIT_TRUE);
    assert(events[5].kind == CB_TITLE && events[5].arg == 123);
    assert(events[6].kind == CB_POPUP_OPEN && events[6].arg == child);
    assert(events[7].kind == CB_POPUP_CLOSE && events[7].id == events[6].id);
    assert(events[8].kind == CB_CLOSE && events[8].id == child);
    assert(events[9].kind == CB_CLOSE && events[9].id == parent);
    sem_post(&resume_loop);
    close(fd);
    assert(!wl_test_server_stop());
}

/* T5: exact old overflow boundaries, mixed bursts, a competing peer and a
 * partial request that must return to blocking poll before receiving its ID. */
static void test_burst(int n) {
    start();
    int fd = connect_peer(), other = connect_peer();
    struct requests r = {0};
    setup(&r);
    REQ(&r, 5, 6);
    for (int i = 0; i < n; i++) {
        uint32_t title = ('0' + i / 100) | (('0' + i / 10 % 10) << 8) | (('0' + i % 10) << 16);
        REQ(&r, 7, n > 130 && (i & 1) ? 3 : 2, 4, title);
    }
    REQ(&r, 7, 0);
    REQ(&r, 1, 0, 102);
    r.n--; /* withhold callback ID */
    preload(fd, &r);
    pause_string = watch_input = 1;
    uint32_t sync[] = {1, 12U << 16, 103};
    send_all(other, sync, sizeof(sync));
    sem_post(&resume_loop);
    wait_for(&paused);
    expect_done(other, 103); /* Must make progress in the very first batch. */
    if (n >= 126) assert(g_clients[0].in_len > 8);
    pause_poll = 1;
    sem_post(&resume_loop);
    wait_for(&paused);
    wait_for(&closed);
    assert(count == n + 3 && events[0].kind == CB_OPEN && events[1].kind == CB_MODAL);
    for (int i = 0; i < n; i++) {
        struct event ev = events[i + 2];
        assert(ev.id == events[0].id && ev.arg == i);
        assert(ev.kind == (n > 130 && (i & 1) ? CB_APP_ID : CB_TITLE));
    }
    assert(events[n + 2].kind == CB_CLOSE && events[n + 2].id == events[0].id);
    watch_input = 0;
    sem_post(&resume_loop);
    send_all(fd, &r.data[r.n], 4);
    expect_done(fd, 102);
    close(other);
    close(fd);
    assert(!wl_test_server_stop());
}

static void test_disconnect(void) {
    start();
    int fd = connect_peer();
    struct requests r = {0};
    setup(&r);
    REQ(&r, 5, 6);
    for (int i = 1; i < MAX_WINS; i++) {
        int sid = 5 + i * 3;
        toplevel(&r, sid);
        REQ(&r, sid + 2, 1, 7); /* also unlink each child on disconnect */
        REQ(&r, sid, 6);
    }
    REQ(&r, 1, 0, 300);
    send_all(fd, r.data, r.n * 4);
    expect_done(fd, 300);
    close(fd);
    wait_for(&closed);
    pause_poll = 1;
    wake_server();
    wait_for(&paused);
    assert(close_count == MAX_WINS);
    int next = 0;
    for (int i = 0; i < count; i++) {
        if (events[i].kind != CB_CLOSE) continue;
        while (next < i && events[next].kind != CB_OPEN) next++;
        assert(next < i && events[next++].id == events[i].id);
    }
    sem_post(&resume_loop);
    assert(!wl_test_server_stop());
}

static void test_wake_and_failure(void) {
    /* The first poll is already committed to an infinite timeout. */
    pause_poll = 1;
    start();
    wait_for(&paused);
    pthread_mutex_lock(&g_lock);
    /* Neither a failed copy nor a throwing clipboard callback breaks window state. */
    fail_malloc = 1;
    queue_cb_bytes(CB_CLIP_SET, 0, (const uint8_t *)"abc", 3, 0, 0, 0);
    assert(!fail_malloc && !g_ncbs);
    queue_cb_bytes(CB_CLIP_SET, 0, (const uint8_t *)"abc", 3, 0, 0, 0);
    queue_cb(CB_CLIP_FILE, 1, "file", "image/png");
    queue_cb(CB_CLOSE, 42, NULL, NULL);
    pthread_mutex_unlock(&g_lock);
    sem_post(&resume_loop);
    wait_for(&closed);
    close(connect_peer());
    assert(!wl_test_server_stop() && count == 1 && events[0].id == 42);
    assert(clip_attempts == 2 && !refs && !exception);

    for (fault = GROW; fault <= CANCEL; fault++) {
        pause_poll = 1;
        start();
        wait_for(&paused);
        pthread_mutex_lock(&g_lock);
        if (fault == GROW) {
            for (int i = 0; i < CB_BATCH_SIZE; i++) queue_cb(CB_VSYNC, i, NULL, NULL);
            fail_realloc = 1;
            queue_cb(CB_CLOSE, 1, NULL, NULL);
            assert(!fail_realloc);
        } else {
            pause_string = fault == CANCEL;
            if (fault != COPY) queue_cb_open(&(struct wl_win){ .win_id = 1 }, getpid());
            fail_malloc = fault == COPY;
            queue_cb_bytes(CB_IME_SURR, 1, (const uint8_t *)"abc", 3, 0, 3, 0);
            assert(!fail_malloc);
            queue_cb(CB_CLOSE, 1, NULL, NULL);
        }
        pthread_mutex_unlock(&g_lock);
        sem_post(&resume_loop);
        if (fault == CANCEL) {
            wait_for(&paused);
            /* Both the detached batch and the next queue own a byte payload. */
            pthread_mutex_lock(&g_lock);
            queue_cb_bytes(CB_CLIP_SET, 0, (const uint8_t *)"x", 1, 0, 0, 0);
            pthread_mutex_unlock(&g_lock);
            Java_today_honkai_oronix_WaylandServer_nativeRequestStop(&g_wl_jni_env, g_cls);
            sem_post(&resume_loop);
        }
        int expected = fault == CANCEL ? 0 : fault == THROW ? EIO : ENOMEM;
        assert(wl_test_server_join() == expected);
        assert(count == (fault == THROW) && !exception && !refs && !g_ncbs && !cb_fatal_locked());
    }
    fault = NONE;
    start();
    close(connect_peer());
    assert(!wl_test_server_stop());
}

int main(void) {
    alarm(30);
    assert(!sem_init(&paused, 0, 0) && !sem_init(&resume_loop, 0, 0) && !sem_init(&closed, 0, 0));
    snprintf(addr.sun_path, sizeof(addr.sun_path), "/tmp/oronix-order-%d.sock", getpid());
    struct JNINativeInterface_ env = *g_wl_jni_env;
    env.NewStringUTF = new_string;
    env.NewByteArray = new_bytes;
    env.DeleteLocalRef = delete_ref;
    env.ExceptionCheck = check_exception;
    env.ExceptionClear = clear_exception;
    g_wl_jni_env = &env;
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){.get_static_mid = lookup, .call_static_void = capture});
    test_order();
    test_short_lived();
    test_burst(125);
    test_burst(126);
    test_burst(130);
    test_burst(900);
    test_disconnect();
    test_wake_and_failure();
    assert(!refs && !g_wl_gpu.live_grefs);
    sem_destroy(&closed);
    sem_destroy(&resume_loop);
    sem_destroy(&paused);
    puts("ALL wl_callback_order tests passed!");
    return 0;
}
