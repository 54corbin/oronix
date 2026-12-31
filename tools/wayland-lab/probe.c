/* Standalone libwayland-client visual regression probe for Oronix. */
#define _POSIX_C_SOURCE 200809L
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"

enum { DEF_W = 480, DEF_H = 320, DEF_HOLD = 5, DEF_OFF = 4352, TIMEOUT_MS = 5000 };
static const uint32_t C_ROOT = 0xff1e5aa8u, C_ROOT_B = 0xff266bc4u, C_SUB = 0xff1a9e5cu, C_POP = 0xffe87a24u;
#define KILL(x, fn) do { if (x) { fn(x); (x) = NULL; } } while (0)

struct cb { int n; struct wl_callback *wl; };
struct probe {
    struct wl_display *dpy; struct wl_registry *reg;
    struct wl_compositor *comp; struct wl_subcompositor *subcomp;
    struct wl_shm *shm; struct xdg_wm_base *wm;
    struct wl_surface *root_s, *sub_s, *pop_s;
    struct xdg_surface *root_x, *pop_x;
    struct xdg_toplevel *top; struct wl_subsurface *sub; struct xdg_popup *pop;
    struct wl_buffer *rbuf[2], *sbuf, *pbuf;
    struct cb rcb, scb, pcb;
    int cfg_w, cfg_h, w, h, px, py, pw, ph, root_cfg, pop_cfg, pop_xcfg, rels, off, redraw, closed;
};

static volatile sig_atomic_t g_stop;
static void on_sig(int s) { (void)s; g_stop = 1; }
static int64_t now_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void on_global(void *d, struct wl_registry *r, uint32_t id, const char *n, uint32_t v) {
    struct probe *p = d;
#define BIND(m, i, mv) if (!p->m && !strcmp(n, i.name)) p->m = wl_registry_bind(r, id, &i, v < (mv) ? v : (mv))
    BIND(comp, wl_compositor_interface, 6); BIND(subcomp, wl_subcompositor_interface, 1);
    BIND(shm, wl_shm_interface, 1); BIND(wm, xdg_wm_base_interface, 1);
#undef BIND
}
static void on_gremove(void *d, struct wl_registry *r, uint32_t id) { (void)d; (void)r; (void)id; }
static void on_ping(void *d, struct xdg_wm_base *wm, uint32_t s) { (void)d; xdg_wm_base_pong(wm, s); }
static void on_close(void *d, struct xdg_toplevel *t) { (void)t; ((struct probe *)d)->closed = 1; }
static void on_rel(void *d, struct wl_buffer *wl) { (void)wl; ((struct probe *)d)->rels++; }
static void on_pxcfg(void *d, struct xdg_surface *x, uint32_t s) { xdg_surface_ack_configure(x, s); ((struct probe *)d)->pop_xcfg++; }
static void on_pdone(void *d, struct xdg_popup *pop) { struct probe *p = d; if (p->pop == pop) KILL(p->pop, xdg_popup_destroy); }
static void on_tcfg(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *st) {
    (void)t; (void)st; ((struct probe *)d)->cfg_w = w; ((struct probe *)d)->cfg_h = h;
}
static void on_rxcfg(void *d, struct xdg_surface *x, uint32_t s) {
    struct probe *p = d;
    xdg_surface_ack_configure(x, s); p->root_cfg++;
    int nw = p->cfg_w > 0 ? p->cfg_w : (p->w > 0 ? p->w : DEF_W);
    int nh = p->cfg_h > 0 ? p->cfg_h : (p->h > 0 ? p->h : DEF_H);
    if (nw != p->w || nh != p->h) { p->w = nw; p->h = nh; p->redraw = 1; }
}
static void on_pcfg(void *d, struct xdg_popup *pop, int32_t x, int32_t y, int32_t w, int32_t h) {
    (void)pop; struct probe *p = d;
    p->px = x; p->py = y; if (w > 0) p->pw = w; if (h > 0) p->ph = h; p->pop_cfg++;
}
static void on_frame(void *d, struct wl_callback *w, uint32_t ms) {
    (void)ms; struct cb *c = d;
    c->n++; if (c->wl == w) c->wl = NULL; wl_callback_destroy(w);
}

static int pump(struct probe *p, int ms) {
    if (wl_display_prepare_read(p->dpy) != 0)
        return wl_display_dispatch_pending(p->dpy) < 0 ? -1 : 1;
    int fl = wl_display_flush(p->dpy);
    if (fl < 0 && errno != EAGAIN) { wl_display_cancel_read(p->dpy); return -1; }
    struct pollfd pfd = { .fd = wl_display_get_fd(p->dpy), .events = (short)(POLLIN | (fl < 0 ? POLLOUT : 0)) };
    int r = poll(&pfd, 1, ms);
    if (r <= 0) { wl_display_cancel_read(p->dpy); return (r < 0 && errno != EINTR) ? -1 : 0; }
    if (pfd.revents & (POLLIN | POLLERR | POLLHUP)) {
        if (wl_display_read_events(p->dpy) < 0) return -1;
    } else wl_display_cancel_read(p->dpy);
    return (wl_display_dispatch_pending(p->dpy) < 0 || (pfd.revents & (POLLERR | POLLHUP | POLLNVAL))) ? -1 : 1;
}

static int wait_ge(struct probe *p, const int *cnt, int want) {
    for (int64_t end = now_ms() + TIMEOUT_MS; *cnt < want && !p->closed && !g_stop; ) {
        int64_t rem = end - now_ms();
        if (rem <= 0 || pump(p, (int)rem) < 0) return 0;
    }
    return *cnt >= want;
}

static struct wl_buffer *make_buf(struct probe *p, int w, int h, uint32_t argb) {
    static const struct wl_buffer_listener bl = { .release = on_rel };
    static const uint8_t poison[4] = { 0xff, 0x00, 0xff, 0xff };
    if (w <= 0 || h <= 0 || w > (INT32_MAX - p->off) / 4 / h) return NULL;
    int stride = w * 4;
    size_t pay = (size_t)stride * (size_t)h, tot = (size_t)p->off + pay;
    char tpl[] = "wl-probe-XXXXXX";
    int fd = mkstemp(tpl);
    if (fd < 0 || unlink(tpl) < 0 || ftruncate(fd, (off_t)tot) < 0) {
        perror("shm"); if (fd >= 0) close(fd); return NULL;
    }
    uint8_t *m = mmap(NULL, tot, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (m == MAP_FAILED) { perror("mmap"); close(fd); return NULL; }
    for (int i = 0; i < p->off; i++) m[i] = poison[i & 3];
    uint8_t px[4] = { (uint8_t)argb, (uint8_t)(argb >> 8), (uint8_t)(argb >> 16), (uint8_t)(argb >> 24) };
    for (size_t i = 0; i < pay; i += 4) memcpy(m + p->off + i, px, 4);
    munmap(m, tot);
    struct wl_shm_pool *pool = wl_shm_create_pool(p->shm, fd, (int32_t)tot);
    close(fd);
    if (!pool) return NULL;
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, p->off, w, h, stride, WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);
    if (!b || wl_buffer_add_listener(b, &bl, p) < 0) { KILL(b, wl_buffer_destroy); return NULL; }
    return b;
}

static int commit_buf(struct wl_surface *s, struct wl_buffer *b, int w, int h, struct cb *cb) {
    static const struct wl_callback_listener cl = { .done = on_frame };
    wl_surface_attach(s, b, 0, 0); wl_surface_damage(s, 0, 0, w, h);
    if (cb) {
        KILL(cb->wl, wl_callback_destroy);
        if (!(cb->wl = wl_surface_frame(s)) || wl_callback_add_listener(cb->wl, &cl, cb) < 0) return 0;
    }
    wl_surface_commit(s);
    return 1;
}

static int render_root(struct probe *p, int check_sync) {
    int w = p->w, h = p->h, sx = w / 12, sy = h / 6;
    int sw = w / 3 < 16 ? w : w / 3, sh = h / 2 < 16 ? h : h / 2;
    p->redraw = 0;
    if (!p->sub) {
        p->sub_s = wl_compositor_create_surface(p->comp);
        p->sub = wl_subcompositor_get_subsurface(p->subcomp, p->sub_s, p->root_s);
    }
    KILL(p->rbuf[0], wl_buffer_destroy); KILL(p->rbuf[1], wl_buffer_destroy); KILL(p->sbuf, wl_buffer_destroy);
    if (!(p->sbuf = make_buf(p, sw, sh, C_SUB)) || !(p->rbuf[0] = make_buf(p, w, h, C_ROOT))) return 0;
    wl_subsurface_set_sync(p->sub); wl_subsurface_set_position(p->sub, sx, sy);
    if (!commit_buf(p->sub_s, p->sbuf, sw, sh, check_sync ? &p->scb : NULL)) return 0;
    if (check_sync && (wl_display_roundtrip(p->dpy) < 0 || p->scb.n != 0)) return 0;
    xdg_surface_set_window_geometry(p->root_x, 0, 0, w, h);
    if (!commit_buf(p->root_s, p->rbuf[0], w, h, &p->rcb)) return 0;
    printf("scene root=%dx%d(#%06x) sub=%d,%d+%dx%d(#%06x) off=%d\n",
           w, h, C_ROOT & 0xffffffu, sx, sy, sw, sh, C_SUB & 0xffffffu, p->off);
    return 1;
}

static int open_popup(struct probe *p) {
    static const struct xdg_surface_listener pxl = { .configure = on_pxcfg };
    static const struct xdg_popup_listener pl = { .configure = on_pcfg, .popup_done = on_pdone };
    int pw = p->w / 3 < 16 ? p->w : p->w / 3, ph = p->h / 2 < 16 ? p->h : p->h / 2;
    int px = (int)((int64_t)p->w * 7 / 12), py = p->h / 4;
    if (px + pw > p->w) px = p->w - pw;
    if (py + ph > p->h) py = p->h - ph;
    p->pw = pw; p->ph = ph;
    struct xdg_positioner *pos = xdg_wm_base_create_positioner(p->wm);
    if (!pos) return 0;
    xdg_positioner_set_size(pos, pw, ph); xdg_positioner_set_anchor_rect(pos, px, py, 1, 1);
    xdg_positioner_set_anchor(pos, XDG_POSITIONER_ANCHOR_TOP_LEFT);
    xdg_positioner_set_gravity(pos, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT);
    xdg_positioner_set_constraint_adjustment(
        pos, XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_Y);
    p->pop_s = wl_compositor_create_surface(p->comp);
    p->pop_x = xdg_wm_base_get_xdg_surface(p->wm, p->pop_s);
    p->pop = xdg_surface_get_popup(p->pop_x, p->root_x, pos);
    xdg_positioner_destroy(pos);
    if (!p->pop || xdg_surface_add_listener(p->pop_x, &pxl, p) < 0 ||
        xdg_popup_add_listener(p->pop, &pl, p) < 0) return 0;
    wl_surface_commit(p->pop_s);
    if (!wait_ge(p, &p->pop_xcfg, 1) || p->pop_cfg < 1) return 0;
    if (!(p->pbuf = make_buf(p, p->pw, p->ph, C_POP)) ||
        !commit_buf(p->pop_s, p->pbuf, p->pw, p->ph, &p->pcb)) return 0;
    printf("popup=%d,%d+%dx%d(#%06x)\n", p->px, p->py, p->pw, p->ph, C_POP & 0xffffffu);
    return wait_ge(p, &p->pcb.n, 1);
}

int main(int argc, char **argv) {
    static const struct wl_registry_listener rl = { .global = on_global, .global_remove = on_gremove };
    static const struct xdg_wm_base_listener wml = { .ping = on_ping };
    static const struct xdg_surface_listener rxl = { .configure = on_rxcfg };
    static const struct xdg_toplevel_listener tl = { .configure = on_tcfg, .close = on_close };
    setvbuf(stdout, NULL, _IOLBF, 0);
    if (argc < 2 || !strcmp(argv[1], "-h") || !strcmp(argv[1], "--help")) {
        fprintf(stderr, "usage: %s <abs-socket> [frames] [hold-sec] [shm-offset]\n", argv[0]);
        return argc < 2 ? 2 : 0;
    }
    int frames = argc > 2 ? atoi(argv[2]) : 0, hold = argc > 3 ? atoi(argv[3]) : DEF_HOLD;
    int off = argc > 4 ? atoi(argv[4]) : DEF_OFF, ok = 0;
    if (frames < 0 || frames > INT32_MAX - 3 || hold < 0 || off < 0) return 2;
    struct sigaction sa = { .sa_handler = on_sig };
    sigaction(SIGINT, &sa, NULL); sigaction(SIGTERM, &sa, NULL);

    struct probe p = { .off = off };
    if (!(p.dpy = wl_display_connect(argv[1]))) { perror("wl_display_connect"); return 1; }
    p.reg = wl_display_get_registry(p.dpy);
    wl_registry_add_listener(p.reg, &rl, &p);
    if (wl_display_roundtrip(p.dpy) < 0 || !p.comp || !p.subcomp || !p.shm || !p.wm) goto out;
    xdg_wm_base_add_listener(p.wm, &wml, &p);
    p.root_s = wl_compositor_create_surface(p.comp);
    p.root_x = xdg_wm_base_get_xdg_surface(p.wm, p.root_s);
    p.top = xdg_surface_get_toplevel(p.root_x);
    xdg_surface_add_listener(p.root_x, &rxl, &p); xdg_toplevel_add_listener(p.top, &tl, &p);
    xdg_toplevel_set_title(p.top, "oronix-probe");
    wl_surface_commit(p.root_s);
    if (!wait_ge(&p, &p.root_cfg, 1) || !render_root(&p, 1) ||
        !wait_ge(&p, &p.rcb.n, 1) || !wait_ge(&p, &p.scb.n, 1) || !open_popup(&p)) goto out;
    if (frames > 0) {
        int64_t t0 = now_ms(); int done = 0;
        for (int i = 0; i < frames && !p.closed && !g_stop; i++, done++) {
            if (p.redraw && !render_root(&p, 0)) goto out;
            int idx = (frames - 1 - i) & 1, next = p.rcb.n + 1;
            if (!p.rbuf[idx] && !(p.rbuf[idx] = make_buf(&p, p.w, p.h, idx ? C_ROOT_B : C_ROOT))) goto out;
            if (!commit_buf(p.root_s, p.rbuf[idx], p.w, p.h, &p.rcb) || !wait_ge(&p, &p.rcb.n, next)) goto out;
        }
        printf("paced=%d/%d elapsed=%lldms rels=%d\n", done, frames, (long long)(now_ms() - t0), p.rels);
        if (done != frames) goto out;
    }
    for (int64_t end = now_ms() + (int64_t)hold * 1000; !p.closed && !g_stop; ) {
        if (p.redraw && !render_root(&p, 0)) goto out;
        int64_t rem = end - now_ms();
        if (rem <= 0) break;
        if (pump(&p, (int)rem) < 0) goto out;
    }
    ok = !p.closed && !g_stop && p.rcb.n >= frames + 1 && p.scb.n == 1 && p.pcb.n == 1 &&
         wait_ge(&p, &p.rels, frames + 3);
out:
    KILL(p.pcb.wl, wl_callback_destroy); KILL(p.scb.wl, wl_callback_destroy); KILL(p.rcb.wl, wl_callback_destroy);
    KILL(p.pop, xdg_popup_destroy); KILL(p.pop_x, xdg_surface_destroy); KILL(p.pop_s, wl_surface_destroy);
    KILL(p.sub, wl_subsurface_destroy); KILL(p.sub_s, wl_surface_destroy);
    KILL(p.top, xdg_toplevel_destroy); KILL(p.root_x, xdg_surface_destroy); KILL(p.root_s, wl_surface_destroy);
    KILL(p.rbuf[0], wl_buffer_destroy); KILL(p.rbuf[1], wl_buffer_destroy);
    KILL(p.sbuf, wl_buffer_destroy); KILL(p.pbuf, wl_buffer_destroy);
    if (ok && wl_display_get_error(p.dpy) == 0 && wl_display_roundtrip(p.dpy) < 0) ok = 0;
    KILL(p.wm, xdg_wm_base_destroy); KILL(p.subcomp, wl_subcompositor_destroy);
    KILL(p.shm, wl_shm_destroy); KILL(p.comp, wl_compositor_destroy); KILL(p.reg, wl_registry_destroy);
    wl_display_flush(p.dpy); wl_display_disconnect(p.dpy);
    printf("%s root_cfg=%d pop_cfg=%d frames=%d/%d/%d rels=%d closed=%d\n",
           ok ? "PASS" : "FAIL", p.root_cfg, p.pop_cfg, p.rcb.n, p.scb.n, p.pcb.n, p.rels, p.closed);
    return ok ? 0 : 1;
}
