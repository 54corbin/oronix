/*
 * Android <-> Wayland clipboard, primary-selection isolation, ext/zwlr
 * data-control visibility, and host-to-guest DnD on wlroots 0.20.3.
 *
 * Ownership boundary:
 *   - The Wayland service thread exclusively owns `srv` (all libwayland-server
 *     and wlroots objects, listeners, async pipe event sources, and DnD state).
 *   - JNI threads touch only `snap` under g_lock and enqueue copied payloads
 *     via up_post((struct up_cmd){ .type = UP_DATA, ... }).
 */
#define _GNU_SOURCE
#ifndef WLR_USE_UNSTABLE
#define WLR_USE_UNSTABLE
#endif

#include "wlbridge_priv.h"
#include "host.h"
#include "data.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <wayland-server.h>
#include <wlr/types/wlr_compositor.h>
#include <wlr/types/wlr_data_control_v1.h>
#include <wlr/types/wlr_data_device.h>
#include <wlr/types/wlr_ext_data_control_v1.h>
#include <wlr/types/wlr_primary_selection.h>
#include <wlr/types/wlr_primary_selection_v1.h>
#include <wlr/types/wlr_seat.h>

enum {
    DATA_MAX_MIME_LEN       = 96,
    DATA_MAX_PATH_LEN       = 256,
    DATA_MAX_HOST_FILES     = 4,
    DATA_MAX_DND_MIMES      = 16,
    DATA_MAX_DND_DROPS      = 4,
    DATA_MAX_CLIP_BYTES     = 1024 * 1024,
    DATA_MAX_CLIP_IMG_BYTES = 16 * 1024 * 1024,
    DATA_MAX_DND_MEM_BYTES  = 4 * 1024 * 1024,
    DATA_IO_BUDGET          = 256 * 1024,
    DATA_FILE_CHUNK         = 32768,
    DATA_MAX_WRITES         = 16,
    DATA_READ_IDLE_MS       = 5000,
    DATA_READ_TOTAL_MS      = 15000,
};

static const char *const k_host_text_mimes[4] = {
    "text/plain;charset=utf-8",
    "UTF8_STRING",
    "text/plain",
    "TEXT",
};

struct host_clip_file {
    char mime[DATA_MAX_MIME_LEN];
    char path[DATA_MAX_PATH_LEN];
};

struct dnd_item {
    char mime[DATA_MAX_MIME_LEN];
    uint8_t *data;
    size_t len;
    char *file_path;
};

/* Cross-thread snapshot protected strictly by g_lock (no protocol objects). */
static struct {
    uint32_t sel_gen;
    bool allow_dc;
    char clip_dir[DATA_MAX_PATH_LEN];
    int dnd_hover_win_id;
    bool dnd_hover_accepted;
} snap;

enum data_cmd_kind {
    DATA_CMD_SET_CLIP,
    DATA_CMD_ALLOW_DC,
    DATA_CMD_DND_ENTER,
    DATA_CMD_DND_MOTION,
    DATA_CMD_DND_LEAVE,
    DATA_CMD_DND_DROP,
};

/* Only final drop delivery runs synchronously on the Android DnD worker.
 * Hover and all MAIN operations remain asynchronous. */
struct drop_result {
    pthread_mutex_t lock;
    pthread_cond_t changed;
    enum { DROP_PENDING, DROP_SENT, DROP_CANCELLED } state;
};

struct data_cmd {
    enum data_cmd_kind kind;
    int win_id;
    union {
        struct {
            uint32_t gen;
            uint8_t *text;
            size_t text_len;
            struct host_clip_file files[DATA_MAX_HOST_FILES];
            int nfiles;
        } clip;
        struct {
            bool allow;
        } dc;
        struct {
            float x, y;
            uint32_t time_ms;
            char mimes[DATA_MAX_DND_MIMES][DATA_MAX_MIME_LEN];
            int nmimes;
        } hover;
        struct {
            float x, y;
            struct dnd_item items[DATA_MAX_DND_MIMES];
            int nitems;
            struct drop_result *result;
        } drop;
    };
};

/* Service-thread-only structures. */
struct data_client {
    struct wl_list link;
    struct wl_client *client;
    struct wl_listener destroy;
    bool is_box64;
};

struct dc_slot {
    struct wl_list link;
    struct up_data *owner;
    struct wl_global *global;
    union {
        struct wlr_ext_data_control_manager_v1 *ext;
        struct wlr_data_control_manager_v1 *wlr;
    };
    struct wl_listener new_device;
    struct wl_listener mgr_destroy;
    bool is_ext;
    bool unpublished;
};

struct host_source {
    struct wlr_data_source base;
    struct up_data *owner;
    uint8_t *text;
    size_t text_len;
    struct host_clip_file files[DATA_MAX_HOST_FILES];
    int nfiles;
};

struct pipe_write {
    struct wl_list link;
    struct up_data *owner;
    struct wl_event_source *ev;
    int fd;
    int src_fd;
    uint8_t *buf;
    size_t len, off, cap;
};

struct clip_read {
    struct wl_event_source *fd_ev;
    struct wl_event_source *idle_timer;
    struct wl_event_source *total_timer;
    int fd;
    int out_fd;
    uint32_t gen;
    bool is_file;
    bool aborted;
    uint8_t *buf;
    size_t len, cap;
    char mime[DATA_MAX_MIME_LEN];
    char tmp_path[DATA_MAX_PATH_LEN];
    char final_path[DATA_MAX_PATH_LEN];
};

struct dnd_drop;

struct dnd_offer {
    struct wl_list link;
    struct wl_resource *res;
    struct wl_resource *dev;
    struct wl_listener dev_destroy;
    struct up_data *owner;
    struct dnd_drop *drop;
    uint32_t selected_action;
    bool in_hover;
};

struct dnd_drop {
    struct wl_list link;
    struct wl_list offers;
    struct dnd_item items[DATA_MAX_DND_MIMES];
    int nitems;
    uint32_t seq;
    bool finished;
};

struct dnd_hover {
    bool active;
    int win_id;
    struct wlr_surface *surface;
    struct wlr_seat_client *seat_client;
    struct wl_listener surface_destroy;
    struct wl_listener seat_client_destroy;
    struct wl_list offers;
    char mimes[DATA_MAX_DND_MIMES][DATA_MAX_MIME_LEN];
    int nmimes;
    bool accepted;
    bool rejected;
    bool received_during_hover;
    char accepted_mime[DATA_MAX_MIME_LEN];
    wl_fixed_t last_fx, last_fy;
};

struct up_data {
    bool active;
    struct wl_display *display;
    struct wl_event_loop *loop;
    struct wlr_seat *seat;
    struct wlr_primary_selection_v1_device_manager *prim_mgr;
    bool allow_dc;

    struct wl_listener display_destroy;
    struct wl_listener seat_destroy;
    struct wl_listener client_created;
    struct wl_listener req_set_sel;
    struct wl_listener set_sel;
    struct wl_listener req_set_prim;
    struct wl_listener req_start_drag;

    struct wl_list clients;     /* data_client.link */
    struct wl_list dc_slots;    /* dc_slot.link */
    struct wl_list writes;      /* pipe_write.link */
    int nwrites;

    struct host_source *active_host_src;
    struct wlr_data_source *guest_src;
    uint32_t guest_sel_gen;
    bool in_host_set_selection;

    /* Last completed guest->host sync kept for source-gone persistence. */
    uint32_t backup_gen;
    uint8_t *backup_text;
    size_t backup_text_len;
    struct host_clip_file backup_files[DATA_MAX_HOST_FILES];
    int backup_nfiles;

    struct clip_read read;
    uint32_t tmp_seq;

    struct dnd_hover hover;
    struct wl_list dnd_drops;   /* dnd_drop.link */
    int ndrops;
    uint32_t drop_seq;
};

static struct up_data srv;

/* --- Small utilities --- */

static uint32_t mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint32_t)((uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL);
}

static uint64_t mono_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)ts.tv_nsec / 1000ULL;
}

static uint32_t next_sel_gen_locked(void) {
    uint32_t next = (snap.sel_gen & 0x7fffffffU) + 1U;
    if (next > 0x7fffffffU) next = 1U;
    snap.sel_gen = next;
    return next;
}

static uint32_t bump_sel_gen(void) {
    pthread_mutex_lock(&g_lock);
    uint32_t g = next_sel_gen_locked();
    pthread_mutex_unlock(&g_lock);
    return g;
}

static void publish_hover_snap(int win_id, bool accepted) {
    pthread_mutex_lock(&g_lock);
    snap.dnd_hover_win_id = win_id;
    snap.dnd_hover_accepted = accepted;
    pthread_mutex_unlock(&g_lock);
}

static bool ascii_ieq(const char *a, const char *b) {
    if (!a || !b) return false;
    while (*a && *b) {
        unsigned char ca = (unsigned char)*a++;
        unsigned char cb = (unsigned char)*b++;
        if (ca >= 'A' && ca <= 'Z') ca = (unsigned char)(ca + ('a' - 'A'));
        if (cb >= 'A' && cb <= 'Z') cb = (unsigned char)(cb + ('a' - 'A'));
        if (ca != cb) return false;
    }
    return *a == '\0' && *b == '\0';
}

static bool is_host_text_mime(const char *m) {
    if (!m) return false;
    for (size_t i = 0; i < sizeof(k_host_text_mimes) / sizeof(k_host_text_mimes[0]); i++) {
        if (strcmp(m, k_host_text_mimes[i]) == 0) return true;
    }
    return false;
}

static void fill_random_hex32(char out[33]) {
    static const char hex[] = "0123456789abcdef";
    static uint64_t fallback_seq = 1;
    uint8_t rnd[16];
    size_t got = 0;
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        while (got < sizeof(rnd)) {
            ssize_t r = read(fd, rnd + got, sizeof(rnd) - got);
            if (r > 0) { got += (size_t)r; continue; }
            if (r < 0 && errno == EINTR) continue;
            break;
        }
        close(fd);
    }
    if (got < sizeof(rnd)) {
        uint64_t t = mono_us();
        uint64_t c = ((uint64_t)(uint32_t)getpid() << 32) ^ (++fallback_seq * 0x9e3779b97f4a7c15ULL);
        uint64_t a = t ^ (c * 0xbf58476d1ce4e5b9ULL);
        uint64_t b = (t * 0x94d049bb133111ebULL) ^ c;
        memcpy(rnd, &a, 8);
        memcpy(rnd + 8, &b, 8);
    }
    for (int i = 0; i < 16; i++) {
        out[i * 2] = hex[rnd[i] >> 4];
        out[i * 2 + 1] = hex[rnd[i] & 0x0f];
    }
    out[32] = '\0';
}

/* --- Box64 detection & client tracking --- */

static bool detect_box64_pid(pid_t pid) {
    if (pid <= 0) return false;
    char path[64];
    int n = snprintf(path, sizeof(path), "/proc/%d/cmdline", (int)pid);
    if (n <= 0 || (size_t)n >= sizeof(path)) return false;
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char buf[1024];
    ssize_t r;
    do {
        r = read(fd, buf, sizeof(buf) - 1);
    } while (r < 0 && errno == EINTR);
    close(fd);
    if (r <= 0) return false;
    buf[r] = '\0';
    const char *base = strrchr(buf, '/');
    base = base ? base + 1 : buf;
    return strcmp(base, "box64") == 0 || strcmp(base, "oronix-box64") == 0;
}

static bool detect_box64_client(const struct wl_client *client) {
    if (!client) return false;
    pid_t pid = 0;
    wl_client_get_credentials(client, &pid, NULL, NULL);
    return detect_box64_pid(pid);
}

static void on_client_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct data_client *dc = wl_container_of(l, dc, destroy);
    wl_list_remove(&dc->destroy.link);
    wl_list_remove(&dc->link);
    free(dc);
}

static void track_client(struct up_data *d, struct wl_client *client) {
    struct data_client *existing;
    wl_list_for_each(existing, &d->clients, link) {
        if (existing->client == client) return;
    }
    struct data_client *dc = calloc(1, sizeof(*dc));
    if (!dc) return;
    dc->client = client;
    dc->is_box64 = detect_box64_client(client);
    dc->destroy.notify = on_client_destroy;
    wl_client_add_destroy_listener(client, &dc->destroy);
    wl_list_insert(&d->clients, &dc->link);
}

static void on_client_created(struct wl_listener *l, void *data) {
    struct up_data *d = wl_container_of(l, d, client_created);
    track_client(d, data);
}

static bool client_is_box64(const struct up_data *d, const struct wl_client *client) {
    if (!client) return false;
    struct data_client *dc;
    wl_list_for_each(dc, &d->clients, link) {
        if (dc->client == client) return dc->is_box64;
    }
    return detect_box64_client(client);
}

/* --- Data-control (ext_data_control_v1 & zwlr_data_control_v1) --- */

static bool is_retired_dc_global(const struct up_data *d, const struct wl_global *global) {
    struct dc_slot *s;
    wl_list_for_each(s, &d->dc_slots, link) {
        if (s->global == global && s->unpublished) return true;
    }
    return false;
}

static bool filter_global(const struct wl_client *client, const struct wl_global *global, void *data) {
    const struct up_data *d = data;
    const char *name = wl_global_get_interface(global)->name;
    if (strcmp(name, "zwp_primary_selection_device_manager_v1") == 0) {
        return !client_is_box64(d, client);
    }
    if (strcmp(name, "ext_data_control_manager_v1") == 0 ||
        strcmp(name, "zwlr_data_control_manager_v1") == 0) {
        return d->allow_dc && !is_retired_dc_global(d, global) && !client_is_box64(d, client);
    }
    return true;
}

static void dc_slot_detach(struct dc_slot *s) {
    wl_list_remove(&s->new_device.link);
    wl_list_remove(&s->mgr_destroy.link);
    wl_list_remove(&s->link);
    free(s);
}

static void on_dc_mgr_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct dc_slot *s = wl_container_of(l, s, mgr_destroy);
    dc_slot_detach(s);
}

static void on_ext_dc_new_device(struct wl_listener *l, void *data) {
    struct dc_slot *s = wl_container_of(l, s, new_device);
    struct wlr_ext_data_control_device_v1 *dev = data;
    struct wl_client *client = wl_resource_get_client(dev->resource);
    if (!s->owner->allow_dc || client_is_box64(s->owner, client)) {
        wlr_ext_data_control_device_v1_destroy(dev);
    }
}

static void on_wlr_dc_new_device(struct wl_listener *l, void *data) {
    struct dc_slot *s = wl_container_of(l, s, new_device);
    struct wlr_data_control_device_v1 *dev = data;
    struct wl_client *client = wl_resource_get_client(dev->resource);
    if (!s->owner->allow_dc || client_is_box64(s->owner, client)) {
        wlr_data_control_device_v1_destroy(dev);
    }
}

static void dc_disable(struct up_data *d) {
    d->allow_dc = false;
    struct dc_slot *s;
    wl_list_for_each(s, &d->dc_slots, link) {
        if (s->is_ext) {
            struct wlr_ext_data_control_device_v1 *dev, *tmp;
            wl_list_for_each_safe(dev, tmp, &s->ext->devices, link) {
                wlr_ext_data_control_device_v1_destroy(dev);
            }
        } else {
            struct wlr_data_control_device_v1 *dev, *tmp;
            wl_list_for_each_safe(dev, tmp, &s->wlr->devices, link) {
                wlr_data_control_device_v1_destroy(dev);
            }
        }
        if (!s->unpublished) {
            s->unpublished = true;
            wl_global_remove(s->global);
        }
    }
}

static bool dc_enable(struct up_data *d) {
    if (d->allow_dc) return true;
    d->allow_dc = true;

    struct dc_slot *se = calloc(1, sizeof(*se));
    struct dc_slot *sw = calloc(1, sizeof(*sw));
    if (!se || !sw) {
        free(se);
        free(sw);
        d->allow_dc = false;
        return false;
    }

    struct wlr_ext_data_control_manager_v1 *ext = wlr_ext_data_control_manager_v1_create(d->display, 1);
    if (!ext) {
        free(se);
        free(sw);
        d->allow_dc = false;
        return false;
    }
    se->owner = d;
    se->is_ext = true;
    se->ext = ext;
    se->global = ext->global;
    se->new_device.notify = on_ext_dc_new_device;
    wl_signal_add(&ext->events.new_device, &se->new_device);
    se->mgr_destroy.notify = on_dc_mgr_destroy;
    wl_signal_add(&ext->events.destroy, &se->mgr_destroy);
    wl_list_insert(&d->dc_slots, &se->link);

    struct wlr_data_control_manager_v1 *wlr = wlr_data_control_manager_v1_create(d->display);
    if (!wlr) {
        free(sw);
        dc_disable(d);
        return false;
    }
    sw->owner = d;
    sw->is_ext = false;
    sw->wlr = wlr;
    sw->global = wlr->global;
    sw->new_device.notify = on_wlr_dc_new_device;
    wl_signal_add(&wlr->events.new_device, &sw->new_device);
    sw->mgr_destroy.notify = on_dc_mgr_destroy;
    wl_signal_add(&wlr->events.destroy, &sw->mgr_destroy);
    wl_list_insert(&d->dc_slots, &sw->link);
    return true;
}

/* --- Async nonblocking pipe writers (host -> guest) --- */

static void pipe_write_destroy(struct pipe_write *pw) {
    if (pw->ev) wl_event_source_remove(pw->ev);
    if (pw->fd >= 0) close(pw->fd);
    if (pw->src_fd >= 0) close(pw->src_fd);
    free(pw->buf);
    if (pw->owner) {
        wl_list_remove(&pw->link);
        pw->owner->nwrites--;
    }
    free(pw);
}

static bool pipe_write_step(struct pipe_write *pw) {
    size_t budget = DATA_IO_BUDGET;
    for (;;) {
        if (pw->off < pw->len) {
            ssize_t n = write(pw->fd, pw->buf + pw->off, pw->len - pw->off);
            if (n > 0) {
                pw->off += (size_t)n;
                if (pw->off >= pw->len && pw->src_fd < 0) return true;
                if ((size_t)n >= budget) return false;
                budget -= (size_t)n;
                continue;
            }
            if (n < 0 && errno == EINTR) continue;
            if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return false;
            return true;
        }
        if (pw->src_fd < 0) return true;
        ssize_t r = read(pw->src_fd, pw->buf, pw->cap);
        if (r > 0) {
            pw->off = 0;
            pw->len = (size_t)r;
            continue;
        }
        if (r < 0 && errno == EINTR) continue;
        return true;
    }
}

static int on_pipe_writable(int fd, uint32_t mask, void *data) {
    (void)fd;
    struct pipe_write *pw = data;
    if ((mask & (WL_EVENT_ERROR | WL_EVENT_HANGUP)) || pipe_write_step(pw)) {
        pipe_write_destroy(pw);
    }
    return 0;
}

static void start_pipe_write_mem(struct up_data *d, int fd, const uint8_t *data, size_t len) {
    if (fd < 0) return;
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) (void)fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n > 0) { off += (size_t)n; continue; }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        close(fd);
        return;
    }
    if (off >= len || !d->loop || d->nwrites >= DATA_MAX_WRITES) {
        close(fd);
        return;
    }
    size_t rem = len - off;
    uint8_t *cp = malloc(rem);
    struct pipe_write *pw = calloc(1, sizeof(*pw));
    if (!cp || !pw) {
        free(cp);
        free(pw);
        close(fd);
        return;
    }
    memcpy(cp, data + off, rem);
    pw->owner = d;
    pw->fd = fd;
    pw->src_fd = -1;
    pw->buf = cp;
    pw->len = rem;
    pw->cap = rem;
    pw->ev = wl_event_loop_add_fd(d->loop, fd, WL_EVENT_WRITABLE, on_pipe_writable, pw);
    if (!pw->ev) {
        free(cp);
        free(pw);
        close(fd);
        return;
    }
    wl_list_insert(&d->writes, &pw->link);
    d->nwrites++;
}

static void start_pipe_write_file(struct up_data *d, int fd, const char *path) {
    if (fd < 0) return;
    if (!path || !path[0]) { close(fd); return; }
    int sfd = open(path, O_RDONLY | O_CLOEXEC);
    if (sfd < 0) { close(fd); return; }
    struct stat st;
    if (fstat(sfd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(sfd);
        close(fd);
        return;
    }
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) (void)fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    uint8_t *buf = malloc(DATA_FILE_CHUNK);
    struct pipe_write *pw = calloc(1, sizeof(*pw));
    if (!buf || !pw) {
        free(buf);
        free(pw);
        close(sfd);
        close(fd);
        return;
    }
    pw->fd = fd;
    pw->src_fd = sfd;
    pw->buf = buf;
    pw->cap = DATA_FILE_CHUNK;
    if (pipe_write_step(pw) || !d->loop || d->nwrites >= DATA_MAX_WRITES) {
        pipe_write_destroy(pw);
        return;
    }
    pw->ev = wl_event_loop_add_fd(d->loop, fd, WL_EVENT_WRITABLE, on_pipe_writable, pw);
    if (!pw->ev) {
        pipe_write_destroy(pw);
        return;
    }
    pw->owner = d;
    wl_list_insert(&d->writes, &pw->link);
    d->nwrites++;
}

/* --- Host clipboard wlr_data_source --- */

static const struct host_clip_file *host_source_find_file(const struct host_source *hs, const char *mime) {
    if (!mime || !mime[0]) return NULL;
    for (int i = 0; i < hs->nfiles; i++) {
        if (strcmp(hs->files[i].mime, mime) == 0 && hs->files[i].path[0]) {
            return &hs->files[i];
        }
    }
    return NULL;
}

static void host_source_send(struct wlr_data_source *wlr_src, const char *mime, int32_t fd) {
    struct host_source *hs = wl_container_of(wlr_src, hs, base);
    if (!hs->owner) { close(fd); return; }
    const struct host_clip_file *f = host_source_find_file(hs, mime);
    if (f) {
        start_pipe_write_file(hs->owner, fd, f->path);
    } else if (is_host_text_mime(mime) && hs->text && hs->text_len > 0) {
        start_pipe_write_mem(hs->owner, fd, hs->text, hs->text_len);
    } else {
        close(fd);
    }
}

static void host_source_destroy(struct wlr_data_source *wlr_src) {
    struct host_source *hs = wl_container_of(wlr_src, hs, base);
    if (hs->owner && hs->owner->active_host_src == hs) {
        hs->owner->active_host_src = NULL;
    }
    free(hs->text);
    free(hs);
}

static const struct wlr_data_source_impl k_host_source_impl = {
    .send = host_source_send,
    .destroy = host_source_destroy,
};

static bool array_push_unique_mime(struct wl_array *arr, const char *mime) {
    if (!mime || !mime[0]) return true;
    const char **p;
    wl_array_for_each(p, arr) {
        if (strcmp(*p, mime) == 0) return true;
    }
    char *dup = strdup(mime);
    if (!dup) return false;
    char **slot = wl_array_add(arr, sizeof(*slot));
    if (!slot) {
        free(dup);
        return false;
    }
    *slot = dup;
    return true;
}

/* Takes ownership of `text` on both success and failure. */
static void set_host_selection(struct up_data *d, uint8_t *text, size_t text_len,
                               const struct host_clip_file *files, int nfiles) {
    if (!d->seat) {
        free(text);
        return;
    }
    struct host_source *hs = NULL;
    if ((text && text_len > 0) || nfiles > 0) {
        hs = calloc(1, sizeof(*hs));
        if (!hs) {
            free(text);
            return;
        }
        wlr_data_source_init(&hs->base, &k_host_source_impl);
        hs->owner = d;
        hs->text = text;
        hs->text_len = text ? text_len : 0;
        hs->nfiles = nfiles > DATA_MAX_HOST_FILES ? DATA_MAX_HOST_FILES : nfiles;
        if (hs->nfiles > 0 && files) {
            memcpy(hs->files, files, (size_t)hs->nfiles * sizeof(files[0]));
        }
        bool ok = true;
        for (int i = 0; i < hs->nfiles && ok; i++) {
            if (hs->files[i].mime[0] && hs->files[i].path[0]) {
                ok = array_push_unique_mime(&hs->base.mime_types, hs->files[i].mime);
            }
        }
        if (ok && hs->text && hs->text_len > 0) {
            for (size_t i = 0; i < sizeof(k_host_text_mimes) / sizeof(k_host_text_mimes[0]) && ok; i++) {
                ok = array_push_unique_mime(&hs->base.mime_types, k_host_text_mimes[i]);
            }
        }
        if (!ok) {
            wlr_data_source_destroy(&hs->base);
            return;
        }
    } else {
        free(text);
    }

    d->in_host_set_selection = true;
    d->guest_src = NULL;
    d->active_host_src = hs;
    /* Preserve seat->selection_serial so async Android sync never supersedes a
     * focused client's valid input serial. */
    wlr_seat_set_selection(d->seat, hs ? &hs->base : NULL, d->seat->selection_serial);
    d->in_host_set_selection = false;
}

static void clear_backup(struct up_data *d) {
    free(d->backup_text);
    d->backup_text = NULL;
    d->backup_text_len = 0;
    memset(d->backup_files, 0, sizeof(d->backup_files));
    d->backup_nfiles = 0;
    d->backup_gen = 0;
}

static void promote_backup_to_host(struct up_data *d) {
    if (!d->seat) return;
    if (d->backup_nfiles <= 0 && (!d->backup_text || d->backup_text_len == 0)) return;
    uint8_t *copy = NULL;
    if (d->backup_text && d->backup_text_len > 0) {
        copy = malloc(d->backup_text_len);
        if (!copy) return;
        memcpy(copy, d->backup_text, d->backup_text_len);
    }
    d->backup_gen = bump_sel_gen();
    set_host_selection(d, copy, copy ? d->backup_text_len : 0, d->backup_files, d->backup_nfiles);
}

/* --- Guest -> host async clipboard sync --- */

/* Matches ClipboardLogic.selectGuestSyncTarget priority exactly:
 * returns 0=none, 1=plain text, 2=raster image. */
static int pick_best_sync_mime(const struct wl_array *mimes,
                               const char **out_raw, const char **out_canon, const char **out_ext) {
    int best_text_rank = 100;
    const char *best_text_raw = NULL;
    int best_img_rank = 100;
    const char *best_img_raw = NULL;
    const char *best_img_canon = NULL;
    const char *best_img_ext = NULL;

    char **entry;
    wl_array_for_each(entry, mimes) {
        const char *m = *entry;
        if (!m || !m[0]) continue;

        int tr = -1;
        if (ascii_ieq(m, "text/plain;charset=utf-8") || ascii_ieq(m, "text/plain; charset=utf-8")) tr = 0;
        else if (strcmp(m, "UTF8_STRING") == 0) tr = 1;
        else if (ascii_ieq(m, "text/plain")) tr = 2;
        if (tr >= 0) {
            if (tr < best_text_rank) {
                best_text_rank = tr;
                best_text_raw = m;
            }
            continue;
        }

        int ir = -1;
        const char *canon = NULL;
        const char *ext = NULL;
        if (ascii_ieq(m, "image/png")) { ir = 0; canon = "image/png"; ext = "png"; }
        else if (ascii_ieq(m, "image/jpeg")) { ir = 1; canon = "image/jpeg"; ext = "jpg"; }
        else if (ascii_ieq(m, "image/jpg")) { ir = 2; canon = "image/jpeg"; ext = "jpg"; }
        else if (ascii_ieq(m, "image/webp")) { ir = 3; canon = "image/webp"; ext = "webp"; }
        else if (ascii_ieq(m, "image/gif")) { ir = 4; canon = "image/gif"; ext = "gif"; }
        else if (ascii_ieq(m, "image/bmp")) { ir = 5; canon = "image/bmp"; ext = "bmp"; }
        else if (ascii_ieq(m, "image/x-bmp")) { ir = 6; canon = "image/bmp"; ext = "bmp"; }
        else if (ascii_ieq(m, "image/x-ms-bmp")) { ir = 7; canon = "image/bmp"; ext = "bmp"; }
        if (ir >= 0 && ir < best_img_rank) {
            best_img_rank = ir;
            best_img_raw = m;
            best_img_canon = canon;
            best_img_ext = ext;
        }
    }

    if (best_text_raw) {
        if (out_raw) *out_raw = best_text_raw;
        if (out_canon) *out_canon = "text/plain";
        if (out_ext) *out_ext = NULL;
        return 1;
    }
    if (best_img_raw) {
        if (out_raw) *out_raw = best_img_raw;
        if (out_canon) *out_canon = best_img_canon;
        if (out_ext) *out_ext = best_img_ext;
        return 2;
    }
    return 0;
}

static void clip_read_abort(struct up_data *d) {
    struct clip_read *cr = &d->read;
    if (cr->fd_ev) wl_event_source_remove(cr->fd_ev);
    if (cr->idle_timer) wl_event_source_remove(cr->idle_timer);
    if (cr->total_timer) wl_event_source_remove(cr->total_timer);
    if (cr->fd >= 0) close(cr->fd);
    if (cr->out_fd >= 0) close(cr->out_fd);
    if (cr->is_file && cr->tmp_path[0]) {
        (void)unlink(cr->tmp_path);
    }
    free(cr->buf);
    memset(cr, 0, sizeof(*cr));
    cr->fd = -1;
    cr->out_fd = -1;
}

static int on_clip_read_timeout(void *data) {
    struct up_data *d = data;
    clip_read_abort(d);
    return 0;
}

static int on_clip_read_fd(int fd, uint32_t mask, void *data) {
    (void)fd;
    struct up_data *d = data;
    struct clip_read *cr = &d->read;
    uint8_t tmp[16384];
    size_t tick_bytes = 0;
    bool done = false;
    bool got_bytes = false;

    while (tick_bytes < DATA_IO_BUDGET) {
        size_t want = sizeof(tmp);
        if (want > DATA_IO_BUDGET - tick_bytes) want = DATA_IO_BUDGET - tick_bytes;
        if (!cr->is_file) {
            if (cr->len >= DATA_MAX_CLIP_BYTES) { done = true; break; }
            size_t rem_text = DATA_MAX_CLIP_BYTES - cr->len;
            if (want > rem_text) want = rem_text;
        }
        ssize_t n = read(cr->fd, tmp, want);
        if (n > 0) {
            got_bytes = true;
            tick_bytes += (size_t)n;
            if (cr->is_file) {
                if (cr->len + (size_t)n > DATA_MAX_CLIP_IMG_BYTES) {
                    cr->aborted = true;
                    done = true;
                    break;
                }
                size_t woff = 0;
                while (woff < (size_t)n) {
                    ssize_t w = write(cr->out_fd, tmp + woff, (size_t)n - woff);
                    if (w > 0) { woff += (size_t)w; continue; }
                    if (w < 0 && errno == EINTR) continue;
                    cr->aborted = true;
                    done = true;
                    break;
                }
                if (done) break;
                cr->len += (size_t)n;
            } else {
                if (cr->len + (size_t)n > cr->cap) {
                    size_t nc = cr->cap ? cr->cap : 4096;
                    while (nc < cr->len + (size_t)n) nc *= 2;
                    if (nc > DATA_MAX_CLIP_BYTES) nc = DATA_MAX_CLIP_BYTES;
                    uint8_t *nb = realloc(cr->buf, nc);
                    if (!nb) { cr->aborted = true; done = true; break; }
                    cr->buf = nb;
                    cr->cap = nc;
                }
                memcpy(cr->buf + cr->len, tmp, (size_t)n);
                cr->len += (size_t)n;
                if (cr->len >= DATA_MAX_CLIP_BYTES) { done = true; break; }
            }
            continue;
        }
        if (n == 0) { done = true; break; }
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        cr->aborted = true;
        done = true;
        break;
    }

    if (got_bytes && !done && cr->idle_timer) {
        wl_event_source_timer_update(cr->idle_timer, DATA_READ_IDLE_MS);
    }
    if (!done && (mask & WL_EVENT_ERROR)) {
        cr->aborted = true;
        done = true;
    }
    if (!done) return 0;

    if (cr->is_file) {
        if (cr->out_fd >= 0) {
            int rc = close(cr->out_fd);
            cr->out_fd = -1;
            if (rc != 0) cr->aborted = true;
        }
        if (!cr->aborted && cr->len > 0 && cr->tmp_path[0] && cr->final_path[0] &&
            rename(cr->tmp_path, cr->final_path) == 0) {
            cr->tmp_path[0] = '\0';
            uint32_t cb_gen = cr->gen;
            char cb_path[DATA_MAX_PATH_LEN];
            char cb_mime[DATA_MAX_MIME_LEN];
            memcpy(cb_path, cr->final_path, sizeof(cb_path));
            memcpy(cb_mime, cr->mime, sizeof(cb_mime));

            clear_backup(d);
            memcpy(d->backup_files[0].mime, cb_mime, sizeof(d->backup_files[0].mime));
            memcpy(d->backup_files[0].path, cb_path, sizeof(d->backup_files[0].path));
            d->backup_nfiles = 1;
            d->backup_gen = cb_gen;

            if (d->seat && !d->seat->selection_source) {
                promote_backup_to_host(d);
            }
            pthread_mutex_lock(&g_lock);
            queue_cb(CB_CLIP_FILE, (int)cb_gen, cb_path, cb_mime);
            pthread_mutex_unlock(&g_lock);
        }
    } else if (!cr->aborted && cr->len > 0 && cr->buf) {
        uint8_t *hc = malloc(cr->len);
        if (hc) {
            memcpy(hc, cr->buf, cr->len);
            clear_backup(d);
            d->backup_text = hc;
            d->backup_text_len = cr->len;
            d->backup_gen = cr->gen;
            if (d->seat && !d->seat->selection_source) {
                promote_backup_to_host(d);
            }
        }
        pthread_mutex_lock(&g_lock);
        queue_cb_bytes(CB_CLIP_SET, 0, cr->buf, cr->len, 0, 0, 0);
        pthread_mutex_unlock(&g_lock);
    }

    clip_read_abort(d);
    return 0;
}

static void start_guest_clip_sync(struct up_data *d, struct wlr_data_source *src, uint32_t gen) {
    if (!d->loop || !src) return;
    const char *raw_mime = NULL;
    const char *canon_mime = NULL;
    const char *ext = NULL;
    int kind = pick_best_sync_mime(&src->mime_types, &raw_mime, &canon_mime, &ext);
    if (kind == 0 || !raw_mime) return;

    char dir[DATA_MAX_PATH_LEN];
    dir[0] = '\0';
    if (kind == 2) {
        pthread_mutex_lock(&g_lock);
        memcpy(dir, snap.clip_dir, sizeof(dir));
        pthread_mutex_unlock(&g_lock);
        if (!dir[0] || !ext || strlen(dir) > DATA_MAX_PATH_LEN - 48) return;
    }

    int out_fd = -1;
    char tmp_path[DATA_MAX_PATH_LEN];
    char final_path[DATA_MAX_PATH_LEN];
    tmp_path[0] = '\0';
    final_path[0] = '\0';

    if (kind == 2) {
        char hex32[33];
        fill_random_hex32(hex32);
        int tn = snprintf(tmp_path, sizeof(tmp_path), "%s/.g-%u-%u.tmp", dir, gen, ++d->tmp_seq);
        int fn = snprintf(final_path, sizeof(final_path), "%s/g-%s.%s", dir, hex32, ext);
        if (tn <= 0 || (size_t)tn >= sizeof(tmp_path) ||
            fn <= 0 || (size_t)fn >= sizeof(final_path)) {
            return;
        }
        out_fd = open(tmp_path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
        if (out_fd < 0) return;
    }

    int pfd[2];
    if (pipe2(pfd, O_CLOEXEC) != 0) {
        if (out_fd >= 0) { close(out_fd); (void)unlink(tmp_path); }
        return;
    }
    int rfl = fcntl(pfd[0], F_GETFL, 0);
    if (rfl >= 0) (void)fcntl(pfd[0], F_SETFL, rfl | O_NONBLOCK);

    clip_read_abort(d);
    struct clip_read *cr = &d->read;
    cr->fd = pfd[0];
    cr->out_fd = out_fd;
    cr->gen = gen;
    cr->is_file = (kind == 2);
    if (kind == 2) {
        snprintf(cr->mime, sizeof(cr->mime), "%s", canon_mime);
        memcpy(cr->tmp_path, tmp_path, sizeof(cr->tmp_path));
        memcpy(cr->final_path, final_path, sizeof(cr->final_path));
    }

    cr->fd_ev = wl_event_loop_add_fd(d->loop, pfd[0], WL_EVENT_READABLE, on_clip_read_fd, d);
    cr->idle_timer = wl_event_loop_add_timer(d->loop, on_clip_read_timeout, d);
    cr->total_timer = wl_event_loop_add_timer(d->loop, on_clip_read_timeout, d);
    if (!cr->fd_ev || !cr->idle_timer || !cr->total_timer) {
        close(pfd[1]);
        clip_read_abort(d);
        return;
    }
    wl_event_source_timer_update(cr->idle_timer, DATA_READ_IDLE_MS);
    wl_event_source_timer_update(cr->total_timer, DATA_READ_TOTAL_MS);

    /* wlroots closes pfd[1] inside wlr_data_source_send(). */
    wlr_data_source_send(src, raw_mime, pfd[1]);
}

/* --- Seat selection & primary-selection policy --- */

static bool ringset_has_exact(const struct wlr_serial_ringset *set, uint32_t cur, uint32_t serial) {
    uint32_t rev_dist = cur - serial;
    if (rev_dist >= UINT32_MAX / 2) return false;
    for (int i = 0; i < set->count; i++) {
        int j = (set->end - i + WLR_SERIAL_RINGSET_SIZE) % WLR_SERIAL_RINGSET_SIZE;
        if (rev_dist < cur - set->data[j].max_incl) return false;
        if (rev_dist <= cur - set->data[j].min_incl) return true;
    }
    return false;
}

static struct wlr_seat_client *seat_client_for_serial(struct wlr_seat *seat, uint32_t serial) {
    uint32_t cur = wl_display_get_serial(seat->display);
    struct wlr_seat_client *sc;
    wl_list_for_each(sc, &seat->clients, link) {
        if (ringset_has_exact(&sc->serials, cur, serial)) return sc;
    }
    return NULL;
}

static void on_request_set_selection(struct wl_listener *l, void *data) {
    struct up_data *d = wl_container_of(l, d, req_set_sel);
    struct wlr_seat_request_set_selection_event *ev = data;
    struct wlr_seat *seat = d->seat;
    if (!seat) return;

    struct wlr_seat_client *focused = seat->keyboard_state.focused_client;
    struct wlr_seat_client *owner = seat_client_for_serial(seat, ev->serial);
    uint32_t cur = wl_display_get_serial(d->display);

    bool from_dc = false;
    bool from_box64 = false;
    bool allowed = false;

    if (ev->source && ev->source->impl->accept == NULL) {
        /* wlr_ext_data_control_v1 / wlr_data_control_v1 sources omit accept(). */
        from_dc = true;
        allowed = d->allow_dc;
    } else if (ev->source) {
        /* wl_data_device source: must come from the focused non-Box64 client. */
        if (owner) {
            from_box64 = client_is_box64(d, owner->client);
            allowed = (owner == focused) && !from_box64;
        } else if (focused && wlr_seat_client_validate_event_serial(focused, ev->serial)) {
            from_box64 = client_is_box64(d, focused->client);
            allowed = !from_box64;
        }
    } else {
        /* set_selection(NULL): allow focused client or active data-control. */
        if (owner) {
            allowed = (owner == focused);
        } else if (d->allow_dc && ev->serial == cur) {
            from_dc = true;
            allowed = true;
        } else if (focused && wlr_seat_client_validate_event_serial(focused, ev->serial)) {
            allowed = true;
        }
    }

    if (!allowed) {
        /* Never send wl_data_source.cancelled to Box64 (missing listener wrapper). */
        if (ev->source && !from_box64) {
            wlr_data_source_destroy(ev->source);
        }
        return;
    }

    (void)from_dc;
    if (ev->source && ev->source == seat->selection_source) {
        wlr_seat_set_selection(seat, ev->source, ev->serial);
        return;
    }

    clip_read_abort(d);
    if (!ev->source) {
        clear_backup(d);
        d->guest_src = NULL;
        (void)bump_sel_gen();
    }
    wlr_seat_set_selection(seat, ev->source, ev->serial);
}

static void on_set_selection(struct wl_listener *l, void *data) {
    (void)data;
    struct up_data *d = wl_container_of(l, d, set_sel);
    if (d->in_host_set_selection || !d->seat) return;

    struct wlr_data_source *src = d->seat->selection_source;
    if (src) {
        uint32_t gen = bump_sel_gen();
        d->guest_src = src;
        d->guest_sel_gen = gen;
        start_guest_clip_sync(d, src, gen);
        return;
    }

    if (d->guest_src) {
        uint32_t dying_gen = d->guest_sel_gen;
        d->guest_src = NULL;
        if (d->backup_gen == dying_gen &&
            (d->backup_nfiles > 0 || (d->backup_text && d->backup_text_len > 0))) {
            promote_backup_to_host(d);
        } else {
            (void)bump_sel_gen();
        }
    }
}

/* Primary selection stays strictly isolated from Android clipboard (never CB_CLIP_*). */
static void on_request_set_primary(struct wl_listener *l, void *data) {
    struct up_data *d = wl_container_of(l, d, req_set_prim);
    struct wlr_seat_request_set_primary_selection_event *ev = data;
    struct wlr_seat *seat = d->seat;
    if (!seat) return;

    struct wlr_seat_client *focused = seat->keyboard_state.focused_client;
    struct wlr_seat_client *owner = seat_client_for_serial(seat, ev->serial);
    uint32_t cur = wl_display_get_serial(d->display);

    bool from_box64 = false;
    bool allowed = false;
    if (owner) {
        from_box64 = client_is_box64(d, owner->client);
        allowed = (owner == focused) && !from_box64;
    } else if (d->allow_dc && ev->serial == cur) {
        allowed = true;
    } else if (focused && wlr_seat_client_validate_event_serial(focused, ev->serial)) {
        from_box64 = client_is_box64(d, focused->client);
        allowed = !from_box64;
    }

    if (!allowed) {
        if (ev->source && !from_box64) {
            wlr_primary_selection_source_destroy(ev->source);
        }
        return;
    }

    wlr_seat_set_primary_selection(seat, ev->source, ev->serial);
}

/* Cancel guest-initiated drags immediately without leaking wlr_drag. */
static void on_request_start_drag(struct wl_listener *l, void *data) {
    struct up_data *d = wl_container_of(l, d, req_start_drag);
    struct wlr_seat_request_start_drag_event *ev = data;
    if (!ev || !ev->drag) return;
    if (ev->drag->source) {
        wlr_data_source_destroy(ev->drag->source);
    } else if (d->seat) {
        wlr_seat_start_drag(d->seat, ev->drag, ev->serial);
        wlr_seat_keyboard_end_grab(d->seat);
    }
}

/* --- Host -> guest Drag & Drop (wl_data_device v3) --- */

static void dnd_drop_free(struct up_data *d, struct dnd_drop *drop);

static void dnd_offer_detach(struct dnd_offer *offer) {
    if (offer->res) wl_resource_set_user_data(offer->res, NULL);
    wl_list_remove(&offer->dev_destroy.link);
    wl_list_remove(&offer->link);
    free(offer);
}

static void on_dnd_offer_dev_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct dnd_offer *offer = wl_container_of(l, offer, dev_destroy);
    if (offer->in_hover) {
        // A new device on the same seat needs its own offer and enter.
        struct up_data *d = offer->owner;
        dnd_offer_detach(offer);
        if (wl_list_empty(&d->hover.offers)) publish_hover_snap(d->hover.win_id, false);
        return;
    }
    offer->dev = NULL;
    wl_list_remove(&offer->dev_destroy.link);
    wl_list_init(&offer->dev_destroy.link);
}

static void dnd_offer_handle_accept(struct wl_client *client, struct wl_resource *res,
                                    uint32_t serial, const char *mime) {
    (void)client; (void)serial;
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (!offer || !offer->in_hover || !offer->owner || !offer->owner->hover.active) return;
    struct dnd_hover *h = &offer->owner->hover;
    if (mime && mime[0]) {
        h->accepted = true;
        h->rejected = false;
        snprintf(h->accepted_mime, sizeof(h->accepted_mime), "%s", mime);
    } else {
        h->accepted = false;
        h->rejected = true;
        h->accepted_mime[0] = '\0';
    }
    publish_hover_snap(h->win_id, h->accepted);
}

static void dnd_offer_handle_receive(struct wl_client *client, struct wl_resource *res,
                                     const char *mime, int32_t fd) {
    (void)client;
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (!offer || !offer->owner || !mime || !mime[0]) {
        close(fd);
        return;
    }
    if (!offer->drop) {
        /* Qt6 caches an empty hover-time receive() per offer; force a fresh offer on drop. */
        if (offer->in_hover && offer->owner->hover.active) {
            offer->owner->hover.received_during_hover = true;
        }
        close(fd);
        return;
    }
    const struct dnd_item *found = NULL;
    for (int i = 0; i < offer->drop->nitems; i++) {
        if (strcmp(offer->drop->items[i].mime, mime) == 0) {
            found = &offer->drop->items[i];
            break;
        }
    }
    if (!found) {
        close(fd);
    } else if (found->data) {
        start_pipe_write_mem(offer->owner, fd, found->data, found->len);
    } else if (found->file_path) {
        start_pipe_write_file(offer->owner, fd, found->file_path);
    } else {
        close(fd);
    }
}

static void dnd_offer_handle_destroy(struct wl_client *client, struct wl_resource *res) {
    (void)client;
    wl_resource_destroy(res);
}

static void dnd_offer_handle_finish(struct wl_client *client, struct wl_resource *res) {
    (void)client;
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (offer && offer->drop) {
        offer->drop->finished = true;
    }
}

static void dnd_offer_handle_set_actions(struct wl_client *client, struct wl_resource *res,
                                         uint32_t dnd_actions, uint32_t preferred) {
    (void)client;
    const uint32_t all = WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY |
                         WL_DATA_DEVICE_MANAGER_DND_ACTION_MOVE |
                         WL_DATA_DEVICE_MANAGER_DND_ACTION_ASK;
    if (dnd_actions & ~all) {
        wl_resource_post_error(res, WL_DATA_OFFER_ERROR_INVALID_ACTION_MASK,
                               "invalid action mask %x", dnd_actions);
        return;
    }
    if (preferred && (!(preferred & dnd_actions) || __builtin_popcount(preferred) > 1)) {
        wl_resource_post_error(res, WL_DATA_OFFER_ERROR_INVALID_ACTION,
                               "invalid preferred action %x", preferred);
        return;
    }
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (!offer) return;
    /* Only COPY or NONE is offered for Android drops, never MOVE. */
    uint32_t chosen = (dnd_actions & WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY)
                          ? WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY
                          : WL_DATA_DEVICE_MANAGER_DND_ACTION_NONE;
    offer->selected_action = chosen;
    if (wl_resource_get_version(res) >= WL_DATA_OFFER_ACTION_SINCE_VERSION) {
        wl_data_offer_send_action(res, chosen);
    }
}

static const struct wl_data_offer_interface k_dnd_offer_impl = {
    .accept = dnd_offer_handle_accept,
    .receive = dnd_offer_handle_receive,
    .destroy = dnd_offer_handle_destroy,
    .finish = dnd_offer_handle_finish,
    .set_actions = dnd_offer_handle_set_actions,
};

static void dnd_offer_resource_destroy(struct wl_resource *res) {
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (!offer) return;
    struct up_data *d = offer->owner;
    struct dnd_drop *drop = offer->drop;
    bool was_hover = offer->in_hover;
    offer->res = NULL;
    dnd_offer_detach(offer);
    if (was_hover && d && d->hover.active && wl_list_empty(&d->hover.offers)) {
        d->hover.accepted = false;
        d->hover.accepted_mime[0] = '\0';
        publish_hover_snap(d->hover.win_id, false);
    }
    if (drop && wl_list_empty(&drop->offers)) {
        dnd_drop_free(d, drop);
    }
}

static void dnd_drop_free(struct up_data *d, struct dnd_drop *drop) {
    struct dnd_offer *offer, *tmp;
    wl_list_for_each_safe(offer, tmp, &drop->offers, link) {
        dnd_offer_detach(offer);
    }
    for (int i = 0; i < drop->nitems; i++) {
        free(drop->items[i].data);
        free(drop->items[i].file_path);
    }
    wl_list_remove(&drop->link);
    if (d) d->ndrops--;
    free(drop);
}

static struct dnd_drop *dnd_drop_alloc(struct up_data *d) {
    if (d->ndrops >= DATA_MAX_DND_DROPS) {
        struct dnd_drop *victim = NULL;
        for (int pass = 0; pass < 2 && !victim; pass++) {
            struct dnd_drop *cand;
            wl_list_for_each(cand, &d->dnd_drops, link) {
                if (pass == 0 && !cand->finished) continue;
                if (!victim || (int32_t)(cand->seq - victim->seq) < 0) victim = cand;
            }
        }
        if (victim) dnd_drop_free(d, victim);
    }
    struct dnd_drop *drop = calloc(1, sizeof(*drop));
    if (!drop) return NULL;
    wl_list_init(&drop->offers);
    drop->seq = ++d->drop_seq;
    wl_list_insert(&d->dnd_drops, &drop->link);
    d->ndrops++;
    return drop;
}

static void dnd_hover_cancel(struct up_data *d, bool send_leave) {
    struct dnd_hover *h = &d->hover;
    if (!h->active) return;
    h->active = false;
    wl_list_remove(&h->surface_destroy.link);
    wl_list_init(&h->surface_destroy.link);
    wl_list_remove(&h->seat_client_destroy.link);
    wl_list_init(&h->seat_client_destroy.link);

    struct dnd_offer *offer, *tmp;
    wl_list_for_each_safe(offer, tmp, &h->offers, link) {
        if (send_leave && offer->dev) {
            wl_data_device_send_leave(offer->dev);
        }
        dnd_offer_detach(offer);
    }
    h->win_id = 0;
    h->surface = NULL;
    h->seat_client = NULL;
    h->nmimes = 0;
    h->accepted = false;
    h->rejected = false;
    h->received_during_hover = false;
    h->accepted_mime[0] = '\0';
    publish_hover_snap(0, false);
}

static void on_hover_surface_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct up_data *d = wl_container_of(l, d, hover.surface_destroy);
    dnd_hover_cancel(d, true);
}

static void on_hover_seat_client_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct up_data *d = wl_container_of(l, d, hover.seat_client_destroy);
    dnd_hover_cancel(d, false);
}

static int dnd_send_offers_and_enter(struct up_data *d, struct wlr_seat_client *sc,
                                     struct wlr_surface *target, wl_fixed_t fx, wl_fixed_t fy,
                                     const char *const *mimes, int nmimes,
                                     struct wl_list *out_offers, struct dnd_drop *drop,
                                     bool is_hover) {
    int created = 0;
    uint32_t serial = wl_display_next_serial(d->display);
    struct wl_resource *dev;
    wl_resource_for_each(dev, &sc->data_devices) {
        uint32_t ver = (uint32_t)wl_resource_get_version(dev);
        struct dnd_offer *offer = calloc(1, sizeof(*offer));
        if (!offer) continue;
        struct wl_resource *ores = wl_resource_create(sc->client, &wl_data_offer_interface, (int)ver, 0);
        if (!ores) {
            free(offer);
            wl_client_post_no_memory(sc->client);
            continue;
        }
        wl_resource_set_implementation(ores, &k_dnd_offer_impl, offer, dnd_offer_resource_destroy);
        offer->res = ores;
        offer->dev = dev;
        offer->owner = d;
        offer->drop = drop;
        offer->in_hover = is_hover;
        offer->selected_action = (ver >= WL_DATA_OFFER_ACTION_SINCE_VERSION)
                                     ? WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY
                                     : WL_DATA_DEVICE_MANAGER_DND_ACTION_NONE;
        offer->dev_destroy.notify = on_dnd_offer_dev_destroy;
        wl_resource_add_destroy_listener(dev, &offer->dev_destroy);
        wl_list_insert(out_offers, &offer->link);

        wl_data_device_send_data_offer(dev, ores);
        for (int i = 0; i < nmimes; i++) {
            if (mimes[i] && mimes[i][0]) wl_data_offer_send_offer(ores, mimes[i]);
        }
        if (ver >= WL_DATA_OFFER_ACTION_SINCE_VERSION) {
            wl_data_offer_send_source_actions(ores, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
            wl_data_offer_send_action(ores, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
        }
        wl_data_device_send_enter(dev, serial, target->resource, fx, fy, ores);
        wl_data_device_send_motion(dev, mono_ms(), fx, fy);
        created++;
    }
    return created;
}

static bool dnd_hover_start(struct up_data *d, int win_id, struct wlr_surface *target,
                            double sx, double sy, const char *const *mimes, int nmimes) {
    if (!d->seat || !target) return false;
    struct wlr_seat_client *sc = wlr_seat_client_for_wl_client(
        d->seat, wl_resource_get_client(target->resource));
    if (!sc || wl_list_empty(&sc->data_devices)) return false;

    wlr_seat_pointer_notify_clear_focus(d->seat);

    wl_fixed_t fx = wl_fixed_from_double(sx);
    wl_fixed_t fy = wl_fixed_from_double(sy);
    wl_list_init(&d->hover.offers);
    if (dnd_send_offers_and_enter(d, sc, target, fx, fy, mimes, nmimes,
                                  &d->hover.offers, NULL, true) <= 0) {
        return false;
    }

    struct dnd_hover *h = &d->hover;
    h->active = true;
    h->win_id = win_id;
    h->surface = target;
    h->seat_client = sc;
    h->surface_destroy.notify = on_hover_surface_destroy;
    wl_signal_add(&target->events.destroy, &h->surface_destroy);
    h->seat_client_destroy.notify = on_hover_seat_client_destroy;
    wl_signal_add(&sc->events.destroy, &h->seat_client_destroy);
    h->nmimes = nmimes > DATA_MAX_DND_MIMES ? DATA_MAX_DND_MIMES : nmimes;
    for (int i = 0; i < h->nmimes; i++) {
        snprintf(h->mimes[i], sizeof(h->mimes[i]), "%s", mimes[i] ? mimes[i] : "");
    }
    h->accepted = false;
    h->rejected = false;
    h->received_during_hover = false;
    h->accepted_mime[0] = '\0';
    h->last_fx = fx;
    h->last_fy = fy;
    publish_hover_snap(win_id, false);
    return true;
}

static void apply_dnd_enter(struct up_data *d, const struct data_cmd *cmd) {
    dnd_hover_cancel(d, true);
    double sx = 0.0, sy = 0.0;
    struct wlr_surface *target = up_hit(cmd->win_id, cmd->hover.x, cmd->hover.y, &sx, &sy);
    if (!target) return;
    const char *ptrs[DATA_MAX_DND_MIMES];
    for (int i = 0; i < cmd->hover.nmimes; i++) ptrs[i] = cmd->hover.mimes[i];
    (void)dnd_hover_start(d, cmd->win_id, target, sx, sy, ptrs, cmd->hover.nmimes);
}

static void apply_dnd_motion(struct up_data *d, const struct data_cmd *cmd) {
    struct dnd_hover *h = &d->hover;
    if (!h->active || h->win_id != cmd->win_id) return;

    double sx = 0.0, sy = 0.0;
    struct wlr_surface *target = up_hit(cmd->win_id, cmd->hover.x, cmd->hover.y, &sx, &sy);
    if (!target) {
        dnd_hover_cancel(d, true);
        return;
    }

    if (target != h->surface) {
        char saved[DATA_MAX_DND_MIMES][DATA_MAX_MIME_LEN];
        const char *ptrs[DATA_MAX_DND_MIMES];
        int nm = h->nmimes;
        for (int i = 0; i < nm; i++) {
            memcpy(saved[i], h->mimes[i], sizeof(saved[i]));
            ptrs[i] = saved[i];
        }
        dnd_hover_cancel(d, true);
        (void)dnd_hover_start(d, cmd->win_id, target, sx, sy, ptrs, nm);
        return;
    }

    wl_fixed_t fx = wl_fixed_from_double(sx);
    wl_fixed_t fy = wl_fixed_from_double(sy);
    struct dnd_offer *offer;
    wl_list_for_each(offer, &h->offers, link) {
        if (offer->dev) wl_data_device_send_motion(offer->dev, cmd->hover.time_ms, fx, fy);
    }
    h->last_fx = fx;
    h->last_fy = fy;
}

static void apply_dnd_leave(struct up_data *d, const struct data_cmd *cmd) {
    if (d->hover.active && (cmd->win_id <= 0 || d->hover.win_id == cmd->win_id)) {
        dnd_hover_cancel(d, true);
    }
}

bool up_data_hovering(void) {
    return srv.hover.active;
}

static bool apply_dnd_drop(struct up_data *d, struct data_cmd *cmd) {
    if (!d->seat || cmd->drop.nitems <= 0) {
        if (d->hover.active && d->hover.win_id == cmd->win_id) dnd_hover_cancel(d, true);
        return false;
    }
    double sx = 0.0, sy = 0.0;
    struct wlr_surface *target = up_hit(cmd->win_id, cmd->drop.x, cmd->drop.y, &sx, &sy);
    struct wlr_seat_client *sc = target
        ? wlr_seat_client_for_wl_client(d->seat, wl_resource_get_client(target->resource))
        : NULL;
    if (!target || !sc || wl_list_empty(&sc->data_devices)) {
        if (d->hover.active && d->hover.win_id == cmd->win_id) dnd_hover_cancel(d, true);
        return false;
    }

    wl_fixed_t fx = wl_fixed_from_double(sx);
    wl_fixed_t fy = wl_fixed_from_double(sy);
    struct dnd_hover *h = &d->hover;
    bool use_fast = false;
    if (h->active && !h->received_during_hover &&
        h->win_id == cmd->win_id && h->surface == target && h->seat_client == sc &&
        !wl_list_empty(&h->offers)) {
        if (h->accepted && h->accepted_mime[0]) {
            for (int i = 0; i < cmd->drop.nitems; i++) {
                if (strcmp(cmd->drop.items[i].mime, h->accepted_mime) == 0) {
                    use_fast = true;
                    break;
                }
            }
        } else if (!h->rejected && h->nmimes == cmd->drop.nitems) {
            bool all_match = true;
            for (int i = 0; i < cmd->drop.nitems; i++) {
                bool found = false;
                for (int j = 0; j < h->nmimes; j++) {
                    if (strcmp(cmd->drop.items[i].mime, h->mimes[j]) == 0) { found = true; break; }
                }
                if (!found) { all_match = false; break; }
            }
            use_fast = all_match;
        }
    }

    struct dnd_drop *drop = dnd_drop_alloc(d);
    if (!drop) {
        if (h->active && h->win_id == cmd->win_id) dnd_hover_cancel(d, true);
        return false;
    }

    if (use_fast) {
        struct dnd_offer *offer, *tmp;
        wl_list_for_each_safe(offer, tmp, &h->offers, link) {
            wl_list_remove(&offer->link);
            offer->in_hover = false;
            offer->drop = drop;
            wl_list_insert(&drop->offers, &offer->link);
            if (offer->dev && (fx != h->last_fx || fy != h->last_fy)) {
                wl_data_device_send_motion(offer->dev, mono_ms(), fx, fy);
            }
            if (offer->res &&
                wl_resource_get_version(offer->res) >= WL_DATA_OFFER_ACTION_SINCE_VERSION &&
                offer->selected_action != WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY) {
                offer->selected_action = WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY;
                wl_data_offer_send_action(offer->res, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
            }
        }
        /* Clear hover listeners/state without sending leave before drop. */
        dnd_hover_cancel(d, false);
    } else {
        dnd_hover_cancel(d, true);
        wlr_seat_pointer_notify_clear_focus(d->seat);
        const char *ptrs[DATA_MAX_DND_MIMES];
        for (int i = 0; i < cmd->drop.nitems; i++) ptrs[i] = cmd->drop.items[i].mime;
        if (dnd_send_offers_and_enter(d, sc, target, fx, fy, ptrs, cmd->drop.nitems,
                                      &drop->offers, drop, false) <= 0) {
            dnd_drop_free(d, drop);
            return false;
        }
    }

    /* Transfer payload ownership from cmd into drop. */
    drop->nitems = cmd->drop.nitems;
    memcpy(drop->items, cmd->drop.items, (size_t)drop->nitems * sizeof(drop->items[0]));
    cmd->drop.nitems = 0;

    bool sent = false;
    struct dnd_offer *offer;
    wl_list_for_each(offer, &drop->offers, link) {
        if (offer->dev) {
            wl_data_device_send_drop(offer->dev);
            sent = true;
            wl_data_device_send_leave(offer->dev);
        }
    }
    if (!sent) dnd_drop_free(d, drop);
    return sent;
}

/* --- Teardown & lifecycle --- */

static void detach_seat_listeners(struct up_data *d) {
    if (!d->seat) return;
    wl_list_remove(&d->seat_destroy.link);
    wl_list_remove(&d->req_set_sel.link);
    wl_list_remove(&d->set_sel.link);
    wl_list_remove(&d->req_set_prim.link);
    wl_list_remove(&d->req_start_drag.link);
    d->seat = NULL;
}

static void on_seat_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct up_data *d = wl_container_of(l, d, seat_destroy);
    dnd_hover_cancel(d, false);
    detach_seat_listeners(d);
}

static void on_display_destroy(struct wl_listener *l, void *data) {
    (void)data;
    (void)l;
    up_data_finish();
}

bool up_data_init(struct wl_display *display, struct wlr_seat *seat) {
    if (!display || !seat) return false;
    if (srv.active) up_data_finish();

    memset(&srv, 0, sizeof(srv));
    srv.active = true;
    srv.display = display;
    srv.loop = wl_display_get_event_loop(display);
    srv.seat = seat;
    srv.read.fd = -1;
    srv.read.out_fd = -1;
    wl_list_init(&srv.clients);
    wl_list_init(&srv.dc_slots);
    wl_list_init(&srv.writes);
    wl_list_init(&srv.hover.offers);
    wl_list_init(&srv.hover.surface_destroy.link);
    wl_list_init(&srv.hover.seat_client_destroy.link);
    wl_list_init(&srv.dnd_drops);

    srv.display_destroy.notify = on_display_destroy;
    wl_display_add_destroy_listener(display, &srv.display_destroy);

    srv.client_created.notify = on_client_created;
    wl_display_add_client_created_listener(display, &srv.client_created);
    struct wl_client *existing;
    wl_client_for_each(existing, wl_display_get_client_list(display)) {
        track_client(&srv, existing);
    }

    wl_display_set_global_filter(display, filter_global, &srv);

    srv.seat_destroy.notify = on_seat_destroy;
    wl_signal_add(&seat->events.destroy, &srv.seat_destroy);
    srv.req_set_sel.notify = on_request_set_selection;
    wl_signal_add(&seat->events.request_set_selection, &srv.req_set_sel);
    srv.set_sel.notify = on_set_selection;
    wl_signal_add(&seat->events.set_selection, &srv.set_sel);
    srv.req_set_prim.notify = on_request_set_primary;
    wl_signal_add(&seat->events.request_set_primary_selection, &srv.req_set_prim);
    srv.req_start_drag.notify = on_request_start_drag;
    wl_signal_add(&seat->events.request_start_drag, &srv.req_start_drag);

    srv.prim_mgr = wlr_primary_selection_v1_device_manager_create(display);
    if (!srv.prim_mgr) {
        up_data_finish();
        return false;
    }

    pthread_mutex_lock(&g_lock);
    snap.sel_gen = 0;
    snap.dnd_hover_win_id = 0;
    snap.dnd_hover_accepted = false;
    bool want_dc = snap.allow_dc;
    pthread_mutex_unlock(&g_lock);

    if (want_dc && !dc_enable(&srv)) {
        up_data_finish();
        return false;
    }
    return true;
}

static void complete_drop(struct data_cmd *cmd, bool sent) {
    struct drop_result *result = cmd->drop.result;
    if (!result) return;
    cmd->drop.result = NULL;
    pthread_mutex_lock(&result->lock);
    result->state = sent ? DROP_SENT : DROP_CANCELLED;
    pthread_cond_signal(&result->changed);
    pthread_mutex_unlock(&result->lock);
}

void up_data_apply(void *payload) {
    struct data_cmd *cmd = payload;
    if (!cmd || !srv.active) return;

    switch (cmd->kind) {
    case DATA_CMD_SET_CLIP: {
        pthread_mutex_lock(&g_lock);
        bool stale = (cmd->clip.gen != snap.sel_gen);
        pthread_mutex_unlock(&g_lock);
        if (stale) return;
        clip_read_abort(&srv);
        clear_backup(&srv);
        uint8_t *text = cmd->clip.text;
        cmd->clip.text = NULL;
        set_host_selection(&srv, text, cmd->clip.text_len, cmd->clip.files, cmd->clip.nfiles);
        break;
    }
    case DATA_CMD_ALLOW_DC:
        if (cmd->dc.allow) (void)dc_enable(&srv);
        else dc_disable(&srv);
        break;
    case DATA_CMD_DND_ENTER:
        apply_dnd_enter(&srv, cmd);
        break;
    case DATA_CMD_DND_MOTION:
        apply_dnd_motion(&srv, cmd);
        break;
    case DATA_CMD_DND_LEAVE:
        apply_dnd_leave(&srv, cmd);
        break;
    case DATA_CMD_DND_DROP:
        complete_drop(cmd, apply_dnd_drop(&srv, cmd));
        break;
    }
}

void up_data_dispose(void *payload) {
    struct data_cmd *cmd = payload;
    if (!cmd) return;
    switch (cmd->kind) {
    case DATA_CMD_SET_CLIP:
        free(cmd->clip.text);
        break;
    case DATA_CMD_DND_DROP:
        for (int i = 0; i < cmd->drop.nitems; i++) {
            free(cmd->drop.items[i].data);
            free(cmd->drop.items[i].file_path);
        }
        complete_drop(cmd, false);
        break;
    default:
        break;
    }
    free(cmd);
}

void up_data_finish(void) {
    if (srv.active) {
        srv.active = false;
        if (srv.display) {
            wl_display_set_global_filter(srv.display, NULL, NULL);
            wl_list_remove(&srv.display_destroy.link);
            wl_list_remove(&srv.client_created.link);
        }

        clip_read_abort(&srv);

        struct pipe_write *pw, *pw_tmp;
        wl_list_for_each_safe(pw, pw_tmp, &srv.writes, link) {
            pipe_write_destroy(pw);
        }

        dnd_hover_cancel(&srv, false);
        struct dnd_drop *drop, *drop_tmp;
        wl_list_for_each_safe(drop, drop_tmp, &srv.dnd_drops, link) {
            dnd_drop_free(&srv, drop);
        }

        struct wlr_seat *seat = srv.seat;
        detach_seat_listeners(&srv);
        if (srv.active_host_src) {
            if (seat && seat->selection_source == &srv.active_host_src->base) {
                wlr_seat_set_selection(seat, NULL, seat->selection_serial);
            } else {
                srv.active_host_src->owner = NULL;
            }
            srv.active_host_src = NULL;
        }

        struct dc_slot *s, *s_tmp;
        wl_list_for_each_safe(s, s_tmp, &srv.dc_slots, link) {
            dc_slot_detach(s);
        }

        struct data_client *dc, *dc_tmp;
        wl_list_for_each_safe(dc, dc_tmp, &srv.clients, link) {
            wl_list_remove(&dc->destroy.link);
            wl_list_remove(&dc->link);
            free(dc);
        }

        clear_backup(&srv);
        memset(&srv, 0, sizeof(srv));
        srv.read.fd = -1;
        srv.read.out_fd = -1;
    }

    pthread_mutex_lock(&g_lock);
    memset(&snap, 0, sizeof(snap));
    pthread_mutex_unlock(&g_lock);
}

/* --- JNI exports (cross-thread commands & snapshots only) --- */

static bool is_running(void) {
    pthread_mutex_lock(&g_lock);
    bool r = (g_running != 0);
    pthread_mutex_unlock(&g_lock);
    return r;
}

static bool post_data_cmd(int win_id, struct data_cmd *cmd) {
    if (!cmd) return false;
    return up_post((struct up_cmd){ .type = UP_DATA, .id = win_id, .payload = cmd });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboard(JNIEnv *env, jclass cls, jbyteArray jUtf8) {
    (void)cls;
    uint8_t *cp = NULL;
    size_t len = 0;
    if (jUtf8) {
        jsize n = (*env)->GetArrayLength(env, jUtf8);
        if (n > 0) {
            len = (size_t)n > DATA_MAX_CLIP_BYTES ? DATA_MAX_CLIP_BYTES : (size_t)n;
            cp = malloc(len);
            if (!cp) return;
            (*env)->GetByteArrayRegion(env, jUtf8, 0, (jsize)len, (jbyte *)cp);
        }
    }
    struct data_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) {
        free(cp);
        return;
    }
    cmd->kind = DATA_CMD_SET_CLIP;
    cmd->clip.text = cp;
    cmd->clip.text_len = len;

    pthread_mutex_lock(&g_lock);
    if (!g_running) {
        pthread_mutex_unlock(&g_lock);
        up_data_dispose(cmd);
        return;
    }
    cmd->clip.gen = next_sel_gen_locked();
    pthread_mutex_unlock(&g_lock);

    (void)post_data_cmd(0, cmd);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetClipboardDir(JNIEnv *env, jclass cls, jstring jDir) {
    (void)cls;
    char dir[DATA_MAX_PATH_LEN];
    dir[0] = '\0';
    if (jDir) {
        const char *s = (*env)->GetStringUTFChars(env, jDir, NULL);
        if (s) {
            size_t slen = strlen(s);
            if (slen > 0 && slen < sizeof(dir)) {
                memcpy(dir, s, slen + 1);
            }
            (*env)->ReleaseStringUTFChars(env, jDir, s);
        }
    }
    size_t n = strlen(dir);
    while (n > 1 && dir[n - 1] == '/') dir[--n] = '\0';

    pthread_mutex_lock(&g_lock);
    memcpy(snap.clip_dir, dir, sizeof(snap.clip_dir));
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSelectionGen(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    jint gen = (jint)snap.sel_gen;
    pthread_mutex_unlock(&g_lock);
    return gen;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboardRich(
    JNIEnv *env, jclass cls, jint expectedGen, jbyteArray jUtf8,
    jobjectArray jMimes, jobjectArray jFilePaths) {
    (void)cls;
    struct data_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return JNI_FALSE;
    cmd->kind = DATA_CMD_SET_CLIP;

    if (jUtf8) {
        jsize n = (*env)->GetArrayLength(env, jUtf8);
        if (n > 0) {
            size_t len = (size_t)n > DATA_MAX_CLIP_BYTES ? DATA_MAX_CLIP_BYTES : (size_t)n;
            cmd->clip.text = malloc(len);
            if (!cmd->clip.text) {
                up_data_dispose(cmd);
                return JNI_FALSE;
            }
            (*env)->GetByteArrayRegion(env, jUtf8, 0, (jsize)len, (jbyte *)cmd->clip.text);
            cmd->clip.text_len = len;
        }
    }

    int nfiles = 0;
    if (jMimes && jFilePaths) {
        jsize nm = (*env)->GetArrayLength(env, jMimes);
        jsize np = (*env)->GetArrayLength(env, jFilePaths);
        jsize count = nm < np ? nm : np;
        for (jsize i = 0; i < count && nfiles < DATA_MAX_HOST_FILES; i++) {
            jstring jm = (jstring)(*env)->GetObjectArrayElement(env, jMimes, i);
            jstring jp = (jstring)(*env)->GetObjectArrayElement(env, jFilePaths, i);
            if (jm && jp) {
                const char *ms = (*env)->GetStringUTFChars(env, jm, NULL);
                const char *ps = (*env)->GetStringUTFChars(env, jp, NULL);
                if (ms && ms[0] && ps && ps[0] &&
                    strlen(ms) < DATA_MAX_MIME_LEN && strlen(ps) < DATA_MAX_PATH_LEN) {
                    bool dup = false;
                    for (int k = 0; k < nfiles; k++) {
                        if (strcmp(cmd->clip.files[k].mime, ms) == 0) { dup = true; break; }
                    }
                    if (!dup) {
                        snprintf(cmd->clip.files[nfiles].mime, DATA_MAX_MIME_LEN, "%s", ms);
                        snprintf(cmd->clip.files[nfiles].path, DATA_MAX_PATH_LEN, "%s", ps);
                        nfiles++;
                    }
                }
                if (ms) (*env)->ReleaseStringUTFChars(env, jm, ms);
                if (ps) (*env)->ReleaseStringUTFChars(env, jp, ps);
            }
            if (jm) (*env)->DeleteLocalRef(env, jm);
            if (jp) (*env)->DeleteLocalRef(env, jp);
        }
    }
    cmd->clip.nfiles = nfiles;

    pthread_mutex_lock(&g_lock);
    if (!g_running || (expectedGen != 0 && (uint32_t)expectedGen != snap.sel_gen)) {
        pthread_mutex_unlock(&g_lock);
        up_data_dispose(cmd);
        return JNI_FALSE;
    }
    cmd->clip.gen = next_sel_gen_locked();
    pthread_mutex_unlock(&g_lock);

    return post_data_cmd(0, cmd);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetAllowDataControl(JNIEnv *env, jclass cls, jboolean allow) {
    (void)env; (void)cls;
    bool on = (allow != JNI_FALSE);
    pthread_mutex_lock(&g_lock);
    snap.allow_dc = on;
    bool running = (g_running != 0);
    pthread_mutex_unlock(&g_lock);
    if (!running) return;

    struct data_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return;
    cmd->kind = DATA_CMD_ALLOW_DC;
    cmd->dc.allow = on;
    (void)post_data_cmd(0, cmd);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndEnter(JNIEnv *env, jclass cls, jint winId,
                                                      jfloat x, jfloat y, jobjectArray jMimes) {
    (void)cls;
    if (winId <= 0 || !is_running() || up_query(winId, UP_PID) <= 0) {
        return JNI_FALSE;
    }
    struct data_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return JNI_FALSE;
    cmd->kind = DATA_CMD_DND_ENTER;
    cmd->win_id = winId;
    cmd->hover.x = x;
    cmd->hover.y = y;

    int nmimes = 0;
    if (jMimes) {
        jsize n = (*env)->GetArrayLength(env, jMimes);
        for (jsize i = 0; i < n && nmimes < DATA_MAX_DND_MIMES; i++) {
            jstring js = (jstring)(*env)->GetObjectArrayElement(env, jMimes, i);
            if (!js) continue;
            const char *s = (*env)->GetStringUTFChars(env, js, NULL);
            if (s && s[0]) {
                bool dup = false;
                for (int k = 0; k < nmimes; k++) {
                    if (strcmp(cmd->hover.mimes[k], s) == 0) { dup = true; break; }
                }
                if (!dup) {
                    snprintf(cmd->hover.mimes[nmimes++], DATA_MAX_MIME_LEN, "%s", s);
                }
            }
            if (s) (*env)->ReleaseStringUTFChars(env, js, s);
            (*env)->DeleteLocalRef(env, js);
        }
    }
    cmd->hover.nmimes = nmimes;

    (void)up_dismiss(winId);
    return post_data_cmd(winId, cmd);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndMotion(JNIEnv *env, jclass cls, jint winId,
                                                       jint timeMs, jfloat x, jfloat y) {
    (void)env; (void)cls;
    if (winId <= 0 || !is_running() || up_query(winId, UP_PID) <= 0) {
        return JNI_FALSE;
    }
    struct data_cmd *cmd = calloc(1, sizeof(*cmd));
    if (cmd) {
        cmd->kind = DATA_CMD_DND_MOTION;
        cmd->win_id = winId;
        cmd->hover.time_ms = (uint32_t)timeMs;
        cmd->hover.x = x;
        cmd->hover.y = y;
        (void)post_data_cmd(winId, cmd);
    }
    pthread_mutex_lock(&g_lock);
    jboolean accepted = (snap.dnd_hover_win_id == winId && snap.dnd_hover_accepted) ? JNI_TRUE : JNI_FALSE;
    pthread_mutex_unlock(&g_lock);
    return accepted;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndLeave(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    if (!is_running()) return;
    struct data_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return;
    cmd->kind = DATA_CMD_DND_LEAVE;
    cmd->win_id = winId;
    (void)post_data_cmd(0, cmd);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndDrop(JNIEnv *env, jclass cls, jint winId,
                                                     jfloat x, jfloat y,
                                                     jobjectArray jMimes,
                                                     jobjectArray jPayloads,
                                                     jobjectArray jFilePaths) {
    (void)cls;
    struct data_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return JNI_FALSE;
    cmd->kind = DATA_CMD_DND_DROP;
    cmd->win_id = winId;
    cmd->drop.x = x;
    cmd->drop.y = y;

    int nitems = 0;
    if (jMimes) {
        jsize nm = (*env)->GetArrayLength(env, jMimes);
        jsize np = jPayloads ? (*env)->GetArrayLength(env, jPayloads) : 0;
        jsize nf = jFilePaths ? (*env)->GetArrayLength(env, jFilePaths) : 0;
        for (jsize i = 0; i < nm && nitems < DATA_MAX_DND_MIMES; i++) {
            jstring jm = (jstring)(*env)->GetObjectArrayElement(env, jMimes, i);
            if (!jm) continue;
            const char *ms = (*env)->GetStringUTFChars(env, jm, NULL);
            char mtmp[DATA_MAX_MIME_LEN];
            mtmp[0] = '\0';
            if (ms && ms[0]) snprintf(mtmp, sizeof(mtmp), "%s", ms);
            if (ms) (*env)->ReleaseStringUTFChars(env, jm, ms);
            (*env)->DeleteLocalRef(env, jm);
            if (!mtmp[0]) continue;

            bool dup = false;
            for (int k = 0; k < nitems; k++) {
                if (strcmp(cmd->drop.items[k].mime, mtmp) == 0) { dup = true; break; }
            }
            if (dup) continue;

            uint8_t *data = NULL;
            size_t len = 0;
            bool empty_ok = false;
            if (jPayloads && i < np) {
                jbyteArray jp = (jbyteArray)(*env)->GetObjectArrayElement(env, jPayloads, i);
                if (jp) {
                    jsize plen = (*env)->GetArrayLength(env, jp);
                    if (plen == 0) {
                        empty_ok = true;
                    } else if (plen > 0) {
                        size_t clen = (size_t)plen > DATA_MAX_DND_MEM_BYTES
                                          ? DATA_MAX_DND_MEM_BYTES
                                          : (size_t)plen;
                        data = malloc(clen);
                        if (data) {
                            (*env)->GetByteArrayRegion(env, jp, 0, (jsize)clen, (jbyte *)data);
                            len = clen;
                        }
                    }
                    (*env)->DeleteLocalRef(env, jp);
                }
            }

            char *fpath = NULL;
            if (!data && jFilePaths && i < nf) {
                jstring jf = (jstring)(*env)->GetObjectArrayElement(env, jFilePaths, i);
                if (jf) {
                    const char *fs = (*env)->GetStringUTFChars(env, jf, NULL);
                    if (fs && fs[0]) fpath = strdup(fs);
                    if (fs) (*env)->ReleaseStringUTFChars(env, jf, fs);
                    (*env)->DeleteLocalRef(env, jf);
                }
            }

            if (!data && !fpath && !empty_ok) continue;
            snprintf(cmd->drop.items[nitems].mime, DATA_MAX_MIME_LEN, "%s", mtmp);
            cmd->drop.items[nitems].data = data;
            cmd->drop.items[nitems].len = len;
            cmd->drop.items[nitems].file_path = fpath;
            nitems++;
        }
    }
    cmd->drop.nitems = nitems;

    if (nitems == 0 || winId <= 0 || !is_running() || up_query(winId, UP_PID) <= 0) {
        up_data_dispose(cmd);
        if (winId > 0 && is_running()) {
            struct data_cmd *lv = calloc(1, sizeof(*lv));
            if (lv) {
                lv->kind = DATA_CMD_DND_LEAVE;
                lv->win_id = winId;
                (void)post_data_cmd(0, lv);
            }
        }
        return JNI_FALSE;
    }

    (void)up_dismiss(winId);
    struct drop_result result = { PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER, DROP_PENDING };
    cmd->drop.result = &result;
    // Disposal also signals on a rejected post, stale window or shutdown.
    post_data_cmd(winId, cmd);
    pthread_mutex_lock(&result.lock);
    while (result.state == DROP_PENDING) pthread_cond_wait(&result.changed, &result.lock);
    pthread_mutex_unlock(&result.lock);
    pthread_cond_destroy(&result.changed);
    pthread_mutex_destroy(&result.lock);
    return result.state == DROP_SENT;
}
