/* Two independent guests. Observe JNI window lifetime, keyboard focus and
 * modifiers on the actual sockets, including a role destroyed before attach. */
#include "wl_test_harness.h"
#include <assert.h>
#include <semaphore.h>
#include <wayland-client.h>
#include "text-input-unstable-v3-client-protocol.h"
#include "xdg-shell-client-protocol.h"

#define JNI(name) Java_today_honkai_oronix_WaylandServer_native##name
#define ENV &g_wl_jni_env, (jclass)1

struct guest {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_compositor *compositor;
    struct wl_shm *shm;
    struct wl_seat *seat;
    struct wl_keyboard *kbd;
    struct zwp_text_input_manager_v3 *text;
    struct xdg_wm_base *shell;
    struct wl_surface *surface;
    struct xdg_surface *base;
    struct xdg_toplevel *top;
    ANativeWindow target;
    int id, configured, keys, entered, mods;
    sem_t opened, closed;
};
static struct guest guests[3];
static unsigned opens, closes;

static void callback(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)env; (void)cls;
    wl_test_assert_glock_unlocked("Java callback");
    if (mid == g_mid_open) {
        assert(opens < 3);
        struct guest *g = &guests[opens++];
        g->id = va_arg(ap, jint);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);
        assert(g->id > 0 && va_arg(ap, jint) == getpid());
        assert(!sem_post(&g->opened));
    } else if (mid == g_mid_close) {
        int id = va_arg(ap, jint);
        unsigned i = 0;
        while (i < opens && guests[i].id != id) ++i;
        assert(i < opens);
        ++closes;
        assert(!sem_post(&guests[i].closed));
    }
}

static void global(void *data, struct wl_registry *r, uint32_t name, const char *iface, uint32_t version) {
    (void)version;
    struct guest *g = data;
    if (!strcmp(iface, "wl_compositor")) g->compositor = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    if (!strcmp(iface, "wl_shm")) g->shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    if (!strcmp(iface, "xdg_wm_base")) g->shell = wl_registry_bind(r, name, &xdg_wm_base_interface, 1);
    if (!strcmp(iface, "wl_seat")) g->seat = wl_registry_bind(r, name, &wl_seat_interface, 3);
    if (!strcmp(iface, "zwp_text_input_manager_v3"))
        g->text = wl_registry_bind(r, name, &zwp_text_input_manager_v3_interface, 1);
}

static void keymap(void *data, struct wl_keyboard *k, uint32_t fmt, int fd, uint32_t size) {
    (void)data; (void)k;
    assert(fmt == WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1 && size > 0);
    assert((fcntl(fd, F_GETFL) & O_ACCMODE) == O_RDONLY);
    close(fd);
}
static void enter(void *data, struct wl_keyboard *k, uint32_t serial, struct wl_surface *s, struct wl_array *keys) {
    (void)k; (void)serial; (void)keys;
    struct guest *g = data;
    assert(g->surface == s);
    g->entered = 1;
}
static void leave(void *data, struct wl_keyboard *k, uint32_t serial, struct wl_surface *s) {
    (void)k; (void)serial; (void)s;
    ((struct guest *)data)->entered = 0;
}
static void key(void *data, struct wl_keyboard *k, uint32_t serial, uint32_t ms, uint32_t code, uint32_t state) {
    (void)k; (void)serial; (void)ms;
    struct guest *g = data;
    assert(g->entered && code == 30 && state == (uint32_t)!g->keys && !g->mods);
    ++g->keys;
}
static void mods(void *data, struct wl_keyboard *k, uint32_t serial, uint32_t dep, uint32_t lat,
                 uint32_t locked, uint32_t group) {
    (void)k; (void)serial; (void)group;
    assert(!(dep | lat | locked));
    ((struct guest *)data)->mods = dep;
}
static void configure(void *data, struct xdg_surface *base, uint32_t serial) {
    ((struct guest *)data)->configured++;
    xdg_surface_ack_configure(base, serial);
}

static void create(struct guest *g, const char *path, bool map) {
    static const struct wl_registry_listener globals = { .global = global };
    static const struct wl_keyboard_listener keyboard = {
        .keymap = keymap, .enter = enter, .leave = leave, .key = key, .modifiers = mods,
    };
    static const struct xdg_surface_listener shell = { configure };
    assert(!sem_init(&g->opened, 0, 0) && !sem_init(&g->closed, 0, 0));
    g->display = wl_display_connect(path);
    assert(g->display);
    g->registry = wl_display_get_registry(g->display);
    wl_registry_add_listener(g->registry, &globals, g);
    assert(wl_display_roundtrip(g->display) >= 0);
    g->kbd = wl_seat_get_keyboard(g->seat);
    wl_keyboard_add_listener(g->kbd, &keyboard, g);
    g->surface = wl_compositor_create_surface(g->compositor);
    g->base = xdg_wm_base_get_xdg_surface(g->shell, g->surface);
    xdg_surface_add_listener(g->base, &shell, g);
    g->top = xdg_surface_get_toplevel(g->base);
    wl_surface_commit(g->surface);
    if (!map) return;
    assert(wl_display_flush(g->display) >= 0 && !sem_wait(&g->opened));
    assert(JNI(AttachSurface)(ENV, g->id, &g->target, 8, 8, 8, 8, 120, 0));
    while (!g->configured) assert(wl_display_dispatch(g->display) >= 0);
    int fd = wl_test_make_memfd("guest", 256, 0);
    struct wl_shm_pool *pool = wl_shm_create_pool(g->shm, fd, 256);
    close(fd);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, 8, 8, 32, WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);
    wl_surface_attach(g->surface, b, 0, 0);
    wl_surface_commit(g->surface);
    wl_buffer_destroy(b);
    assert(wl_display_roundtrip(g->display) >= 0);
}

static void destroy(struct guest *g) {
    xdg_toplevel_destroy(g->top);
    xdg_surface_destroy(g->base);
    wl_surface_destroy(g->surface);
    wl_keyboard_release(g->kbd);
    zwp_text_input_manager_v3_destroy(g->text);
    wl_seat_destroy(g->seat);
    wl_shm_destroy(g->shm);
    wl_compositor_destroy(g->compositor);
    xdg_wm_base_destroy(g->shell);
    wl_registry_destroy(g->registry);
    assert(wl_display_roundtrip(g->display) >= 0);
    wl_display_disconnect(g->display);
    assert(!sem_wait(&g->closed));
    sem_destroy(&g->opened);
    sem_destroy(&g->closed);
}

int main(void) {
    alarm(10);
    char path[96];
    snprintf(path, sizeof(path), "/tmp/oronix-focus-%d.sock", getpid());
    wl_test_gpu_enable_mock(1);
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){ .call_static_void = callback });
    assert(wl_test_server_start(ENV, (jstring)path, 320, 200, 240, 150, 120, 60000));
    struct guest *a = &guests[0], *b = &guests[1];
    create(a, path, true);
    JNI(SetFocus)(ENV, a->id, JNI_TRUE);
    while (!a->entered) assert(wl_display_dispatch(a->display) >= 0);
    struct zwp_text_input_v3 *ti = zwp_text_input_manager_v3_get_text_input(a->text, a->seat);
    zwp_text_input_v3_enable(ti);
    zwp_text_input_v3_commit(ti);
    assert(wl_display_roundtrip(a->display) >= 0 && JNI(HasActiveTextInput)(ENV, a->id));
    create(b, path, true);
    JNI(SetFocus)(ENV, b->id, JNI_TRUE);
    JNI(Key)(ENV, b->id, 1, 30, 1, -1, -1);
    JNI(Key)(ENV, b->id, 2, 30, 0, -1, -1);
    while (b->keys < 2) assert(wl_display_dispatch(b->display) >= 0);
    assert(wl_display_roundtrip(a->display) >= 0 && !a->keys && !a->entered);
    assert(!JNI(HasActiveTextInput)(ENV, a->id) && !JNI(HasActiveTextInput)(ENV, b->id));
    JNI(SetFocus)(ENV, a->id, JNI_TRUE);
    while (!a->entered) assert(wl_display_dispatch(a->display) >= 0);
    zwp_text_input_v3_commit(ti); // A stale update cannot restore the editor after leave.
    assert(wl_display_roundtrip(a->display) >= 0 && !JNI(HasActiveTextInput)(ENV, a->id));
    zwp_text_input_v3_enable(ti);
    zwp_text_input_v3_commit(ti);
    assert(wl_display_roundtrip(a->display) >= 0 && JNI(HasActiveTextInput)(ENV, a->id));
    // Enter queued by the old editor must not leak. The listener accepts only the new key pair.
    JNI(ImeKey)(ENV, a->id, 1, 28, 0, 1);
    JNI(ImeKey)(ENV, a->id, 2, 30, 0, 1);
    while (a->keys < 2) assert(wl_display_dispatch(a->display) >= 0);
    zwp_text_input_v3_destroy(ti);
    create(&guests[2], path, false);
    destroy(&guests[2]);
    destroy(a);
    destroy(b);
    assert(!wl_test_server_stop() && opens == 3 && closes == 3);
    assert(!g_wl_gpu.live_gws && !g_wl_gpu.live_gbufs && !g_wl_gpu.live_grefs);
    puts("Window lifetime, cross-client first key and modifier state passed");
    return 0;
}
