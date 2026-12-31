/*
 * Android <-> Wayland clipboard, primary-selection isolation, ext/zwlr
 * data-control opt-in, and Box64 client policy on wlroots 0.20.3.
 *
 * Selection authorization relies on explicit request origin passed by wlroots
 * (ev->seat_client):
 *   - wlroots checks serials and routes offers to the keyboard focus. A
 *     non-Box64 client may finish a pending copy after focus moves. Clearing
 *     the clipboard and setting primary selection still require focus.
 *   - Active ext_data_control_v1 / zwlr_data_control_v1 devices are the sole
 *     callers with ev->seat_client == NULL and are gated on explicit allow_dc.
 */
#define _GNU_SOURCE
#ifndef WLR_USE_UNSTABLE
#define WLR_USE_UNSTABLE
#endif

#include "wlbridge_priv.h"
#include "host.h"
#include "data_priv.h"
#include "input.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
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
    CLIP_MAX_HOST_FILES     = 4,
    CLIP_MAX_BYTES          = 1024 * 1024,
    CLIP_MAX_IMG_BYTES      = 16 * 1024 * 1024,
    CLIP_READ_IDLE_MS       = 5000,
    CLIP_READ_TOTAL_MS      = 15000,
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

/* Cross-thread clipboard snapshot protected strictly by g_lock. */
static struct {
    uint32_t sel_gen;
    bool allow_dc;
    char clip_dir[DATA_MAX_PATH_LEN];
} clip_snap;

enum clip_cmd_kind {
    CLIP_CMD_SET,
    CLIP_CMD_ALLOW_DC,
};

struct clip_cmd {
    struct data_cmd_hdr hdr;
    enum clip_cmd_kind kind;
    union {
        struct {
            uint32_t gen;
            uint8_t *text;
            size_t text_len;
            struct host_clip_file files[CLIP_MAX_HOST_FILES];
            int nfiles;
        } set;
        struct {
            bool allow;
        } dc;
    };
};

/* Service-thread-only structures. */
struct data_client {
    struct wl_list link;
    struct wl_client *client;
    struct wl_listener destroy;
    bool is_box64;
    uint32_t press_serial, press_gen;
};

struct dc_slot {
    struct wl_list link;
    struct up_clip *owner;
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
    struct up_clip *owner;
    uint8_t *text;
    size_t text_len;
    struct host_clip_file files[CLIP_MAX_HOST_FILES];
    int nfiles;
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

struct up_clip {
    bool active;
    struct wl_display *display;
    struct wl_event_loop *loop;
    struct wlr_seat *seat;
    struct wlr_primary_selection_v1_device_manager *prim_mgr;
    bool allow_dc;

    struct wl_listener seat_destroy;
    struct wl_listener client_created;
    struct wl_listener keyboard_focus;
    struct wl_protocol_logger *input_observer;
    struct wl_listener req_set_sel;
    struct wl_listener set_sel;
    struct wl_listener req_set_prim;

    struct wl_list clients;  /* data_client.link */
    struct wl_list dc_slots; /* dc_slot.link */

    struct host_source *active_host_src;
    struct wlr_data_source *guest_src;
    uint32_t selection_gen; /* Generation applied on the service thread. */
    bool in_host_set_selection;

    /* Last completed guest->host sync kept for source-gone persistence. */
    uint32_t backup_gen;
    uint8_t *backup_text;
    size_t backup_text_len;
    struct host_clip_file backup_files[CLIP_MAX_HOST_FILES];
    int backup_nfiles;

    struct clip_read read;
    uint32_t tmp_seq;
};

static struct up_clip clip;

/* --- Small utilities --- */

static uint32_t next_sel_gen_locked(void) {
    uint32_t next = (clip_snap.sel_gen & 0x7fffffffU) + 1U;
    if (next > 0x7fffffffU) next = 1U;
    clip_snap.sel_gen = next;
    return next;
}

/* Check and reserve together. Android may have queued a newer generation
 * which has not reached the service thread yet. Zero means superseded. */
static uint32_t reserve_selection(const struct data_client *delayed) {
    pthread_mutex_lock(&g_lock);
    uint32_t g = delayed && delayed->press_gen != clip_snap.sel_gen ? 0 : next_sel_gen_locked();
    pthread_mutex_unlock(&g_lock);
    return g;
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
        uint64_t t = now_us();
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

static struct data_client *find_client(const struct up_clip *c, const struct wl_client *client) {
    struct data_client *dc;
    wl_list_for_each(dc, &c->clients, link) {
        if (dc->client == client) return dc;
    }
    return NULL;
}

static void track_client(struct up_clip *c, struct wl_client *client) {
    if (find_client(c, client)) return;
    struct data_client *dc = calloc(1, sizeof(*dc));
    if (!dc) return;
    dc->client = client;
    dc->is_box64 = detect_box64_client(client);
    dc->destroy.notify = on_client_destroy;
    wl_client_add_destroy_listener(client, &dc->destroy);
    wl_list_insert(&c->clients, &dc->link);
}

static void on_client_created(struct wl_listener *l, void *data) {
    struct up_clip *c = wl_container_of(l, c, client_created);
    track_client(c, data);
}

static bool client_is_box64(const struct up_clip *c, const struct wl_client *client) {
    struct data_client *dc = find_client(c, client);
    return dc ? dc->is_box64 : detect_box64_client(client);
}

/* Expire the previous focus period even if the client only bound a pointer
 * or touch device. Switching surfaces within one client keeps the press. */
static void on_keyboard_focus(struct wl_listener *l, void *data) {
    struct up_clip *c = wl_container_of(l, c, keyboard_focus);
    const struct wlr_seat_keyboard_focus_change_event *ev = data;
    struct wlr_seat_client *focused = c->seat->keyboard_state.focused_client;
    if (!focused) return;
    if (ev->old_surface && wl_resource_get_client(ev->old_surface->resource) == focused->client) return;
    struct data_client *dc = find_client(c, focused->client);
    if (dc) dc->press_serial = 0;
}

static void on_input_event(void *data, enum wl_protocol_logger_type direction,
                           const struct wl_protocol_logger_message *event) {
    if (direction != WL_PROTOCOL_LOGGER_EVENT) return;
    uint32_t serial = up_input_press_serial(event);
    if (!serial) return;

    struct up_clip *c = data;
    struct wl_client *client = wl_resource_get_client(event->resource);
    struct wlr_seat_client *focused = c->seat->keyboard_state.focused_client;
    if (!focused || focused->client != client) return;
    struct data_client *dc = find_client(c, client);
    if (!dc || dc->is_box64) return;
    dc->press_serial = serial;
    dc->press_gen = c->selection_gen;
}

/* --- Data-control (ext_data_control_v1 & zwlr_data_control_v1) --- */

static bool is_retired_dc_global(const struct up_clip *c, const struct wl_global *global) {
    struct dc_slot *s;
    wl_list_for_each(s, &c->dc_slots, link) {
        if (s->global == global && s->unpublished) return true;
    }
    return false;
}

static bool filter_global(const struct wl_client *client, const struct wl_global *global, void *data) {
    const struct up_clip *c = data;
    const char *name = wl_global_get_interface(global)->name;
    if (strcmp(name, "zwp_primary_selection_device_manager_v1") == 0) {
        return !client_is_box64(c, client);
    }
    if (strcmp(name, "ext_data_control_manager_v1") == 0 ||
        strcmp(name, "zwlr_data_control_manager_v1") == 0) {
        return c->allow_dc && !is_retired_dc_global(c, global) && !client_is_box64(c, client);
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
    if (s->unpublished || !s->owner->allow_dc || client_is_box64(s->owner, client)) {
        wlr_ext_data_control_device_v1_destroy(dev);
    }
}

static void on_wlr_dc_new_device(struct wl_listener *l, void *data) {
    struct dc_slot *s = wl_container_of(l, s, new_device);
    struct wlr_data_control_device_v1 *dev = data;
    struct wl_client *client = wl_resource_get_client(dev->resource);
    if (s->unpublished || !s->owner->allow_dc || client_is_box64(s->owner, client)) {
        wlr_data_control_device_v1_destroy(dev);
    }
}

static void dc_disable(struct up_clip *c) {
    c->allow_dc = false;
    struct dc_slot *s;
    wl_list_for_each(s, &c->dc_slots, link) {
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

static bool dc_enable(struct up_clip *c) {
    if (c->allow_dc) return true;
    c->allow_dc = true;

    struct dc_slot *se = calloc(1, sizeof(*se));
    struct dc_slot *sw = calloc(1, sizeof(*sw));
    if (!se || !sw) {
        free(se);
        free(sw);
        c->allow_dc = false;
        return false;
    }

    struct wlr_ext_data_control_manager_v1 *ext = wlr_ext_data_control_manager_v1_create(c->display, 1);
    if (!ext) {
        free(se);
        free(sw);
        c->allow_dc = false;
        return false;
    }
    se->owner = c;
    se->is_ext = true;
    se->ext = ext;
    se->global = ext->global;
    se->new_device.notify = on_ext_dc_new_device;
    wl_signal_add(&ext->events.new_device, &se->new_device);
    se->mgr_destroy.notify = on_dc_mgr_destroy;
    wl_signal_add(&ext->events.destroy, &se->mgr_destroy);
    wl_list_insert(&c->dc_slots, &se->link);

    struct wlr_data_control_manager_v1 *wlr = wlr_data_control_manager_v1_create(c->display);
    if (!wlr) {
        free(sw);
        dc_disable(c);
        return false;
    }
    sw->owner = c;
    sw->is_ext = false;
    sw->wlr = wlr;
    sw->global = wlr->global;
    sw->new_device.notify = on_wlr_dc_new_device;
    wl_signal_add(&wlr->events.new_device, &sw->new_device);
    sw->mgr_destroy.notify = on_dc_mgr_destroy;
    wl_signal_add(&wlr->events.destroy, &sw->mgr_destroy);
    wl_list_insert(&c->dc_slots, &sw->link);
    return true;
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
        up_data_write_file(fd, f->path);
    } else if (is_host_text_mime(mime) && hs->text && hs->text_len > 0) {
        up_data_write_mem(fd, hs->text, hs->text_len);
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
static void set_host_selection(struct up_clip *c, uint8_t *text, size_t text_len,
                               const struct host_clip_file *files, int nfiles) {
    if (!c->seat) {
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
        hs->owner = c;
        hs->text = text;
        hs->text_len = text ? text_len : 0;
        hs->nfiles = nfiles > CLIP_MAX_HOST_FILES ? CLIP_MAX_HOST_FILES : nfiles;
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

    c->in_host_set_selection = true;
    c->guest_src = NULL;
    c->active_host_src = hs;
    /* Preserve seat->selection_serial so async Android sync never supersedes a
     * focused client's valid input serial. */
    wlr_seat_set_selection(c->seat, hs ? &hs->base : NULL, c->seat->selection_serial);
    c->in_host_set_selection = false;
}

static void clear_backup(struct up_clip *c) {
    free(c->backup_text);
    c->backup_text = NULL;
    c->backup_text_len = 0;
    memset(c->backup_files, 0, sizeof(c->backup_files));
    c->backup_nfiles = 0;
    c->backup_gen = 0;
}

static void promote_backup_to_host(struct up_clip *c) {
    if (!c->seat) return;
    if (c->backup_nfiles <= 0 && (!c->backup_text || c->backup_text_len == 0)) return;
    uint8_t *copy = NULL;
    if (c->backup_text && c->backup_text_len > 0) {
        copy = malloc(c->backup_text_len);
        if (!copy) return;
        memcpy(copy, c->backup_text, c->backup_text_len);
    }
    c->backup_gen = c->selection_gen = reserve_selection(NULL);
    set_host_selection(c, copy, copy ? c->backup_text_len : 0, c->backup_files, c->backup_nfiles);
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

static void clip_read_abort(struct up_clip *c) {
    struct clip_read *cr = &c->read;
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
    struct up_clip *c = data;
    clip_read_abort(c);
    return 0;
}

static int on_clip_read_fd(int fd, uint32_t mask, void *data) {
    (void)fd;
    struct up_clip *c = data;
    struct clip_read *cr = &c->read;
    uint8_t tmp[16384];
    size_t tick_bytes = 0;
    bool done = false;
    bool got_bytes = false;

    while (tick_bytes < DATA_IO_BUDGET) {
        size_t want = sizeof(tmp);
        if (want > DATA_IO_BUDGET - tick_bytes) want = DATA_IO_BUDGET - tick_bytes;
        if (!cr->is_file) {
            if (cr->len >= CLIP_MAX_BYTES) { done = true; break; }
            size_t rem_text = CLIP_MAX_BYTES - cr->len;
            if (want > rem_text) want = rem_text;
        }
        ssize_t n = read(cr->fd, tmp, want);
        if (n > 0) {
            got_bytes = true;
            tick_bytes += (size_t)n;
            if (cr->is_file) {
                if (cr->len + (size_t)n > CLIP_MAX_IMG_BYTES) {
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
                    if (nc > CLIP_MAX_BYTES) nc = CLIP_MAX_BYTES;
                    uint8_t *nb = realloc(cr->buf, nc);
                    if (!nb) { cr->aborted = true; done = true; break; }
                    cr->buf = nb;
                    cr->cap = nc;
                }
                memcpy(cr->buf + cr->len, tmp, (size_t)n);
                cr->len += (size_t)n;
                if (cr->len >= CLIP_MAX_BYTES) { done = true; break; }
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
        wl_event_source_timer_update(cr->idle_timer, CLIP_READ_IDLE_MS);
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

            clear_backup(c);
            memcpy(c->backup_files[0].mime, cb_mime, sizeof(c->backup_files[0].mime));
            memcpy(c->backup_files[0].path, cb_path, sizeof(c->backup_files[0].path));
            c->backup_nfiles = 1;
            c->backup_gen = cb_gen;

            if (c->seat && !c->seat->selection_source) {
                promote_backup_to_host(c);
            }
            pthread_mutex_lock(&g_lock);
            queue_cb(CB_CLIP_FILE, (int)cb_gen, cb_path, cb_mime);
            pthread_mutex_unlock(&g_lock);
        }
    } else if (!cr->aborted && cr->len > 0 && cr->buf) {
        uint8_t *hc = malloc(cr->len);
        if (hc) {
            memcpy(hc, cr->buf, cr->len);
            clear_backup(c);
            c->backup_text = hc;
            c->backup_text_len = cr->len;
            c->backup_gen = cr->gen;
            if (c->seat && !c->seat->selection_source) {
                promote_backup_to_host(c);
            }
        }
        pthread_mutex_lock(&g_lock);
        queue_cb_bytes(CB_CLIP_SET, 0, cr->buf, cr->len, 0, 0, 0);
        pthread_mutex_unlock(&g_lock);
    }

    clip_read_abort(c);
    return 0;
}

static void start_guest_clip_sync(struct up_clip *c, struct wlr_data_source *src, uint32_t gen) {
    if (!c->loop || !src) return;
    const char *raw_mime = NULL;
    const char *canon_mime = NULL;
    const char *ext = NULL;
    int kind = pick_best_sync_mime(&src->mime_types, &raw_mime, &canon_mime, &ext);
    if (kind == 0 || !raw_mime) return;

    char dir[DATA_MAX_PATH_LEN];
    dir[0] = '\0';
    if (kind == 2) {
        pthread_mutex_lock(&g_lock);
        memcpy(dir, clip_snap.clip_dir, sizeof(dir));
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
        int tn = snprintf(tmp_path, sizeof(tmp_path), "%s/.g-%u-%u.tmp", dir, gen, ++c->tmp_seq);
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

    clip_read_abort(c);
    struct clip_read *cr = &c->read;
    cr->fd = pfd[0];
    cr->out_fd = out_fd;
    cr->gen = gen;
    cr->is_file = (kind == 2);
    if (kind == 2) {
        snprintf(cr->mime, sizeof(cr->mime), "%s", canon_mime);
        memcpy(cr->tmp_path, tmp_path, sizeof(cr->tmp_path));
        memcpy(cr->final_path, final_path, sizeof(cr->final_path));
    }

    cr->fd_ev = wl_event_loop_add_fd(c->loop, pfd[0], WL_EVENT_READABLE, on_clip_read_fd, c);
    cr->idle_timer = wl_event_loop_add_timer(c->loop, on_clip_read_timeout, c);
    cr->total_timer = wl_event_loop_add_timer(c->loop, on_clip_read_timeout, c);
    if (!cr->fd_ev || !cr->idle_timer || !cr->total_timer) {
        close(pfd[1]);
        clip_read_abort(c);
        return;
    }
    wl_event_source_timer_update(cr->idle_timer, CLIP_READ_IDLE_MS);
    wl_event_source_timer_update(cr->total_timer, CLIP_READ_TOTAL_MS);

    /* wlroots closes pfd[1] inside wlr_data_source_send(). */
    wlr_data_source_send(src, raw_mime, pfd[1]);
}

/* --- Seat selection & primary-selection policy --- */

enum selection_access { SELECTION_DENIED, SELECTION_BOX64, SELECTION_BACKGROUND, SELECTION_ALLOWED };

static enum selection_access selection_access(const struct up_clip *c,
                                              const struct wlr_seat_client *requester) {
    if (!requester) {
        /* Only active ext/zwlr data-control devices issue requests without a seat_client. */
        return c->allow_dc ? SELECTION_ALLOWED : SELECTION_DENIED;
    }
    if (client_is_box64(c, requester->client)) return SELECTION_BOX64;
    return requester == c->seat->keyboard_state.focused_client ? SELECTION_ALLOWED : SELECTION_BACKGROUND;
}

static void on_request_set_selection(struct wl_listener *l, void *data) {
    struct up_clip *c = wl_container_of(l, c, req_set_sel);
    struct wlr_seat_request_set_selection_event *ev = data;
    struct wlr_seat *seat = c->seat;
    if (!seat) return;

    enum selection_access access = selection_access(c, ev->seat_client);
    if (ev->source && ev->source == seat->selection_source) {
        if (access == SELECTION_ALLOWED) wlr_seat_set_selection(seat, ev->source, ev->serial);
        return;
    }

    uint32_t gen = 0;
    if (access == SELECTION_ALLOWED) {
        gen = reserve_selection(NULL);
    } else if (access == SELECTION_BACKGROUND && ev->source && ev->serial) {
        struct data_client *dc = find_client(c, ev->seat_client->client);
        if (dc && dc->press_serial == ev->serial) gen = reserve_selection(dc);
    }
    if (!gen) {
        /* Never send wl_data_source.cancelled to Box64 (missing listener wrapper). */
        if (ev->source && access != SELECTION_BOX64) wlr_data_source_destroy(ev->source);
        return;
    }

    c->selection_gen = gen;
    clip_read_abort(c);
    if (!ev->source) {
        clear_backup(c);
        c->guest_src = NULL;
    }
    wlr_seat_set_selection(seat, ev->source, ev->serial);
}

static void on_set_selection(struct wl_listener *l, void *data) {
    (void)data;
    struct up_clip *c = wl_container_of(l, c, set_sel);
    if (c->in_host_set_selection || !c->seat) return;

    struct wlr_data_source *src = c->seat->selection_source;
    if (src) {
        c->guest_src = src;
        start_guest_clip_sync(c, src, c->selection_gen);
        return;
    }

    if (c->guest_src) {
        c->guest_src = NULL;
        if (c->backup_gen == c->selection_gen &&
            (c->backup_nfiles > 0 || (c->backup_text && c->backup_text_len > 0))) {
            promote_backup_to_host(c);
        } else {
            c->selection_gen = reserve_selection(NULL);
        }
    }
}

/* Primary selection stays strictly isolated from Android clipboard (never CB_CLIP_*). */
static void on_request_set_primary(struct wl_listener *l, void *data) {
    struct up_clip *c = wl_container_of(l, c, req_set_prim);
    struct wlr_seat_request_set_primary_selection_event *ev = data;
    struct wlr_seat *seat = c->seat;
    if (!seat) return;

    enum selection_access access = selection_access(c, ev->seat_client);
    if (access != SELECTION_ALLOWED) {
        if (ev->source && access != SELECTION_BOX64) {
            wlr_primary_selection_source_destroy(ev->source);
        }
        return;
    }

    wlr_seat_set_primary_selection(seat, ev->source, ev->serial);
}

/* --- Lifecycle & command dispatch --- */

static void detach_seat_listeners(struct up_clip *c) {
    if (!c->seat) return;
    if (c->input_observer) wl_protocol_logger_destroy(c->input_observer);
    c->input_observer = NULL;
    wl_list_remove(&c->keyboard_focus.link);
    wl_list_remove(&c->seat_destroy.link);
    wl_list_remove(&c->req_set_sel.link);
    wl_list_remove(&c->set_sel.link);
    wl_list_remove(&c->req_set_prim.link);
    c->seat = NULL;
}

static void on_seat_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct up_clip *c = wl_container_of(l, c, seat_destroy);
    detach_seat_listeners(c);
}

bool up_clip_init(struct wl_display *display, struct wlr_seat *seat) {
    if (!display || !seat) return false;
    if (clip.active) up_clip_finish();

    memset(&clip, 0, sizeof(clip));
    clip.active = true;
    clip.display = display;
    clip.loop = wl_display_get_event_loop(display);
    clip.seat = seat;
    clip.read.fd = -1;
    clip.read.out_fd = -1;
    wl_list_init(&clip.clients);
    wl_list_init(&clip.dc_slots);

    clip.client_created.notify = on_client_created;
    wl_display_add_client_created_listener(display, &clip.client_created);
    struct wl_client *existing;
    wl_client_for_each(existing, wl_display_get_client_list(display)) {
        track_client(&clip, existing);
    }

    wl_display_set_global_filter(display, filter_global, &clip);

    clip.seat_destroy.notify = on_seat_destroy;
    wl_signal_add(&seat->events.destroy, &clip.seat_destroy);
    clip.keyboard_focus.notify = on_keyboard_focus;
    wl_signal_add(&seat->keyboard_state.events.focus_change, &clip.keyboard_focus);
    clip.req_set_sel.notify = on_request_set_selection;
    wl_signal_add(&seat->events.request_set_selection, &clip.req_set_sel);
    clip.set_sel.notify = on_set_selection;
    wl_signal_add(&seat->events.set_selection, &clip.set_sel);
    clip.req_set_prim.notify = on_request_set_primary;
    wl_signal_add(&seat->events.request_set_primary_selection, &clip.req_set_prim);

    clip.input_observer = wl_display_add_protocol_logger(display, on_input_event, &clip);
    clip.prim_mgr = wlr_primary_selection_v1_device_manager_create(display);
    if (!clip.input_observer || !clip.prim_mgr) {
        up_clip_finish();
        return false;
    }

    pthread_mutex_lock(&g_lock);
    clip_snap.sel_gen = 0;
    bool want_dc = clip_snap.allow_dc;
    pthread_mutex_unlock(&g_lock);

    if (want_dc && !dc_enable(&clip)) {
        up_clip_finish();
        return false;
    }
    return true;
}

void up_clip_apply(void *payload) {
    struct clip_cmd *cmd = payload;
    if (!cmd || !clip.active) return;

    switch (cmd->kind) {
    case CLIP_CMD_SET: {
        pthread_mutex_lock(&g_lock);
        bool stale = (cmd->set.gen != clip_snap.sel_gen);
        pthread_mutex_unlock(&g_lock);
        if (stale) return;
        clip.selection_gen = cmd->set.gen;
        clip_read_abort(&clip);
        clear_backup(&clip);
        uint8_t *text = cmd->set.text;
        cmd->set.text = NULL;
        set_host_selection(&clip, text, cmd->set.text_len, cmd->set.files, cmd->set.nfiles);
        break;
    }
    case CLIP_CMD_ALLOW_DC:
        if (cmd->dc.allow) (void)dc_enable(&clip);
        else dc_disable(&clip);
        break;
    }
}

void up_clip_dispose(void *payload) {
    struct clip_cmd *cmd = payload;
    if (!cmd) return;
    if (cmd->kind == CLIP_CMD_SET) {
        free(cmd->set.text);
    }
    free(cmd);
}

void up_clip_finish(void) {
    if (clip.active) {
        clip.active = false;
        if (clip.display) {
            wl_display_set_global_filter(clip.display, NULL, NULL);
            wl_list_remove(&clip.client_created.link);
        }

        clip_read_abort(&clip);

        struct wlr_seat *seat = clip.seat;
        detach_seat_listeners(&clip);
        if (clip.active_host_src) {
            if (seat && seat->selection_source == &clip.active_host_src->base) {
                wlr_seat_set_selection(seat, NULL, seat->selection_serial);
            } else {
                clip.active_host_src->owner = NULL;
            }
            clip.active_host_src = NULL;
        }

        struct dc_slot *s, *s_tmp;
        wl_list_for_each_safe(s, s_tmp, &clip.dc_slots, link) {
            dc_slot_detach(s);
        }

        struct data_client *dc, *dc_tmp;
        wl_list_for_each_safe(dc, dc_tmp, &clip.clients, link) {
            wl_list_remove(&dc->destroy.link);
            wl_list_remove(&dc->link);
            free(dc);
        }

        clear_backup(&clip);
        memset(&clip, 0, sizeof(clip));
        clip.read.fd = -1;
        clip.read.out_fd = -1;
    }

    pthread_mutex_lock(&g_lock);
    memset(&clip_snap, 0, sizeof(clip_snap));
    pthread_mutex_unlock(&g_lock);
}

/* --- Clipboard & data-control JNI exports --- */

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboard(JNIEnv *env, jclass cls, jbyteArray jUtf8) {
    (void)cls;
    uint8_t *cp = NULL;
    size_t len = 0;
    if (jUtf8) {
        jsize n = (*env)->GetArrayLength(env, jUtf8);
        if (n > 0) {
            len = (size_t)n > CLIP_MAX_BYTES ? CLIP_MAX_BYTES : (size_t)n;
            cp = malloc(len);
            if (!cp) return;
            (*env)->GetByteArrayRegion(env, jUtf8, 0, (jsize)len, (jbyte *)cp);
        }
    }
    struct clip_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) {
        free(cp);
        return;
    }
    cmd->hdr.domain = DATA_DOM_CLIP;
    cmd->kind = CLIP_CMD_SET;
    cmd->set.text = cp;
    cmd->set.text_len = len;

    pthread_mutex_lock(&g_lock);
    if (!g_running) {
        pthread_mutex_unlock(&g_lock);
        up_clip_dispose(cmd);
        return;
    }
    cmd->set.gen = next_sel_gen_locked();
    pthread_mutex_unlock(&g_lock);

    (void)up_data_post(0, cmd);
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
    memcpy(clip_snap.clip_dir, dir, sizeof(clip_snap.clip_dir));
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSelectionGen(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    pthread_mutex_lock(&g_lock);
    jint gen = (jint)clip_snap.sel_gen;
    pthread_mutex_unlock(&g_lock);
    return gen;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboardRich(
    JNIEnv *env, jclass cls, jint expectedGen, jbyteArray jUtf8,
    jobjectArray jMimes, jobjectArray jFilePaths) {
    (void)cls;
    struct clip_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return JNI_FALSE;
    cmd->hdr.domain = DATA_DOM_CLIP;
    cmd->kind = CLIP_CMD_SET;

    if (jUtf8) {
        jsize n = (*env)->GetArrayLength(env, jUtf8);
        if (n > 0) {
            size_t len = (size_t)n > CLIP_MAX_BYTES ? CLIP_MAX_BYTES : (size_t)n;
            cmd->set.text = malloc(len);
            if (!cmd->set.text) {
                up_clip_dispose(cmd);
                return JNI_FALSE;
            }
            (*env)->GetByteArrayRegion(env, jUtf8, 0, (jsize)len, (jbyte *)cmd->set.text);
            cmd->set.text_len = len;
        }
    }

    int nfiles = 0;
    if (jMimes && jFilePaths) {
        jsize nm = (*env)->GetArrayLength(env, jMimes);
        jsize np = (*env)->GetArrayLength(env, jFilePaths);
        jsize count = nm < np ? nm : np;
        for (jsize i = 0; i < count && nfiles < CLIP_MAX_HOST_FILES; i++) {
            jstring jm = (jstring)(*env)->GetObjectArrayElement(env, jMimes, i);
            jstring jp = (jstring)(*env)->GetObjectArrayElement(env, jFilePaths, i);
            if (jm && jp) {
                const char *ms = (*env)->GetStringUTFChars(env, jm, NULL);
                const char *ps = (*env)->GetStringUTFChars(env, jp, NULL);
                if (ms && ms[0] && ps && ps[0] &&
                    strlen(ms) < DATA_MAX_MIME_LEN && strlen(ps) < DATA_MAX_PATH_LEN) {
                    bool dup = false;
                    for (int k = 0; k < nfiles; k++) {
                        if (strcmp(cmd->set.files[k].mime, ms) == 0) { dup = true; break; }
                    }
                    if (!dup) {
                        snprintf(cmd->set.files[nfiles].mime, DATA_MAX_MIME_LEN, "%s", ms);
                        snprintf(cmd->set.files[nfiles].path, DATA_MAX_PATH_LEN, "%s", ps);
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
    cmd->set.nfiles = nfiles;

    pthread_mutex_lock(&g_lock);
    if (!g_running || (expectedGen != 0 && (uint32_t)expectedGen != clip_snap.sel_gen)) {
        pthread_mutex_unlock(&g_lock);
        up_clip_dispose(cmd);
        return JNI_FALSE;
    }
    cmd->set.gen = next_sel_gen_locked();
    pthread_mutex_unlock(&g_lock);

    return up_data_post(0, cmd);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetAllowDataControl(JNIEnv *env, jclass cls, jboolean allow) {
    (void)env;
    (void)cls;
    bool on = (allow != JNI_FALSE);
    pthread_mutex_lock(&g_lock);
    clip_snap.allow_dc = on;
    bool running = (g_running != 0);
    pthread_mutex_unlock(&g_lock);
    if (!running) return;

    struct clip_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return;
    cmd->hdr.domain = DATA_DOM_CLIP;
    cmd->kind = CLIP_CMD_ALLOW_DC;
    cmd->dc.allow = on;
    (void)up_data_post(0, cmd);
}
