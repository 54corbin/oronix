/*
 * Coordinator for Android <-> Wayland clipboard (clipboard.c) and host-to-guest
 * drag-and-drop (dnd.c), plus the shared nonblocking pipe writer pool.
 *
 * Ownership boundary:
 *   - The Wayland service thread exclusively owns `io` (display destroy
 *     listener and async pipe writer event sources) and delegates protocol
 *     objects to clipboard.c and dnd.c.
 *   - JNI threads touch only per-subdomain snapshots under g_lock and enqueue
 *     copied commands via up_data_post().
 */
#define _GNU_SOURCE
#ifndef WLR_USE_UNSTABLE
#define WLR_USE_UNSTABLE
#endif

#include "wlbridge_priv.h"
#include "host.h"
#include "data.h"
#include "data_priv.h"

#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <wayland-server.h>

struct pipe_write {
    struct wl_list link;
    struct data_io *owner;
    struct wl_event_source *ev;
    int fd;
    int src_fd;
    uint8_t *buf;
    size_t len, off, cap;
};

struct data_io {
    bool active;
    struct wl_display *display;
    struct wl_event_loop *loop;
    struct wl_listener display_destroy;
    struct wl_list writes; /* pipe_write.link */
    int nwrites;
};

static struct data_io io;

bool up_data_post(int win_id, void *cmd) {
    if (!cmd) return false;
    return up_post((struct up_cmd){ .type = UP_DATA, .id = win_id, .payload = cmd });
}

/* --- Shared async nonblocking pipe writers (host -> guest) --- */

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

void up_data_write_mem(int fd, const uint8_t *data, size_t len) {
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
    if (off >= len || !io.active || !io.loop || io.nwrites >= DATA_MAX_WRITES) {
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
    pw->owner = &io;
    pw->fd = fd;
    pw->src_fd = -1;
    pw->buf = cp;
    pw->len = rem;
    pw->cap = rem;
    pw->ev = wl_event_loop_add_fd(io.loop, fd, WL_EVENT_WRITABLE, on_pipe_writable, pw);
    if (!pw->ev) {
        free(cp);
        free(pw);
        close(fd);
        return;
    }
    wl_list_insert(&io.writes, &pw->link);
    io.nwrites++;
}

void up_data_write_file(int fd, const char *path) {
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
    if (pipe_write_step(pw) || !io.active || !io.loop || io.nwrites >= DATA_MAX_WRITES) {
        pipe_write_destroy(pw);
        return;
    }
    pw->ev = wl_event_loop_add_fd(io.loop, fd, WL_EVENT_WRITABLE, on_pipe_writable, pw);
    if (!pw->ev) {
        pipe_write_destroy(pw);
        return;
    }
    pw->owner = &io;
    wl_list_insert(&io.writes, &pw->link);
    io.nwrites++;
}

/* --- Lifecycle & command routing --- */

static void on_display_destroy(struct wl_listener *l, void *data) {
    (void)l;
    (void)data;
    up_data_finish();
}

bool up_data_init(struct wl_display *display, struct wlr_seat *seat) {
    if (!display || !seat) return false;
    if (io.active) up_data_finish();

    memset(&io, 0, sizeof(io));
    io.active = true;
    io.display = display;
    io.loop = wl_display_get_event_loop(display);
    wl_list_init(&io.writes);

    io.display_destroy.notify = on_display_destroy;
    wl_display_add_destroy_listener(display, &io.display_destroy);

    if (!up_clip_init(display, seat) || !up_dnd_init(display, seat)) {
        up_data_finish();
        return false;
    }
    return true;
}

void up_data_apply(void *payload) {
    struct data_cmd_hdr *hdr = payload;
    if (!hdr || !io.active) return;
    switch (hdr->domain) {
    case DATA_DOM_CLIP: up_clip_apply(payload); break;
    case DATA_DOM_DND:  up_dnd_apply(payload);  break;
    }
}

void up_data_dispose(void *payload) {
    struct data_cmd_hdr *hdr = payload;
    if (!hdr) return;
    switch (hdr->domain) {
    case DATA_DOM_CLIP: up_clip_dispose(payload); break;
    case DATA_DOM_DND:  up_dnd_dispose(payload);  break;
    }
}

void up_data_finish(void) {
    if (io.active) {
        io.active = false;
        if (io.display) {
            wl_list_remove(&io.display_destroy.link);
        }
        struct pipe_write *pw, *pw_tmp;
        wl_list_for_each_safe(pw, pw_tmp, &io.writes, link) {
            pipe_write_destroy(pw);
        }
        memset(&io, 0, sizeof(io));
    }
    up_dnd_finish();
    up_clip_finish();
}
