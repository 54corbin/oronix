#include "wlbridge_priv.h"
#include "host.h"

/* g_lock protects just the FIFO and these MAIN-visible snapshots. 'target'
 * borrows the latest ref owned by the command queue or the display thread. */
static struct slot {
    int id, pid;
    ANativeWindow *target;
    bool text, active, popup;
} slots[MAX_WINS];
static struct up_cmd *head, *tail;
static int error;

static struct slot *lookup(int id) {
    for (size_t i = 0; i < MAX_WINS; ++i) if (slots[i].id == id) return &slots[i];
    return NULL;
}

int up_open(int pid, const char *title, const char *app) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(0);
    int id = 0;
    if (s && g_running) {
        id = g_next_win_id++;
        *s = (struct slot){ .id = id, .pid = pid };
        queue_cb_open(id, title, app, pid);
    }
    pthread_mutex_unlock(&g_lock);
    return id;
}

void up_notify(int id, enum cb_kind kind, const char *str, int a, int b) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    if (s && id) {
        if (kind == CB_CLOSE) *s = (struct slot){0};
        if (str) queue_cb(kind, id, str, NULL);
        else queue_cb_ints(kind, id, a, b, 0, 0, 0);
    }
    pthread_mutex_unlock(&g_lock);
}

void up_state(int id, bool text, bool popup, const struct up_ime_state *ime) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    if (s && id) {
        s->text = text;
        if (s->active != ime->enabled) {
            int status = ime->enabled ? (ime->surrounding ? 5 : 1) : 0;
            queue_cb_ints(CB_IME_STATE, id, status, ime->hint, ime->purpose, ime->width, ime->height);
        }
        if (ime->update && ime->enabled) {
            if (ime->surrounding)
                queue_cb_bytes(CB_IME_SURR, id, (const uint8_t *)ime->surrounding, strlen(ime->surrounding),
                               ime->cursor, ime->anchor, ime->cause);
            if (ime->width > 0 || ime->height > 0)
                queue_cb_ints(CB_IME_CURSOR, id, ime->x, ime->y, ime->width, ime->height, 0);
        }
        s->active = ime->enabled;
        s->popup = popup;
    }
    pthread_mutex_unlock(&g_lock);
}

int up_query(int id, enum up_field field) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    int result = !s ? 0 : field == UP_PID ? s->pid : field == UP_TEXT ? s->text : s->active;
    pthread_mutex_unlock(&g_lock);
    return result;
}

static void dispose(struct up_cmd *cmd) {
    if (cmd->type == UP_TARGET && cmd->target) ANativeWindow_release(cmd->target);
    if (cmd->type == UP_IME) {
        free(cmd->commit);
        free(cmd->preedit);
    }
}

static bool enqueue(struct up_cmd value, ANativeWindow *expected) {
    struct up_cmd *cmd = malloc(sizeof(*cmd));
    bool queued = false;
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(value.id);
    if (!cmd) error = ENOMEM;
    if (cmd && s && value.id && g_running && (!expected || s->target == expected) &&
            (value.type != UP_DISMISS || s->popup)) {
        *cmd = value;
        if (value.type == UP_TARGET) s->target = value.target;
        if (tail) tail->next = cmd;
        else head = cmd;
        tail = cmd;
        queued = true;
    }
    pthread_mutex_unlock(&g_lock);
    if (queued || !cmd) wake_server();
    if (!queued) {
        dispose(&value);
        free(cmd);
    }
    if (expected) ANativeWindow_release(expected);
    return queued;
}

void up_post(struct up_cmd cmd) { enqueue(cmd, NULL); }

bool up_dismiss(int id) {
    return enqueue((struct up_cmd){ .id = id, .type = UP_DISMISS }, NULL);
}

bool up_target(int id, ANativeWindow *target, ANativeWindow *expected,
               int w, int h, int vw, int vh, int scale, int flags) {
    int s = scale > 120 ? scale : 120;
    return enqueue((struct up_cmd){ .id = id, .type = UP_TARGET, .target = target,
        .width = w, .height = h,
        .logical_w = flags & WIN_FLAG_UNMAXIMIZED ? 0 : phys_to_log(vw > 0 ? vw : w, s),
        .logical_h = flags & WIN_FLAG_UNMAXIMIZED ? 0 : phys_to_log(vh > 0 ? vh : h, s) }, expected);
}

static char *copy_bytes(JNIEnv *env, jbyteArray bytes) {
    if (!bytes) return NULL;
    jsize len = (*env)->GetArrayLength(env, bytes);
    char *buf = malloc((size_t)len + 1);
    if (buf) {
        (*env)->GetByteArrayRegion(env, bytes, 0, len, (jbyte *)buf);
        buf[len] = 0;
    }
    return buf;
}

void up_text(JNIEnv *env, int id, int before, int after, jbyteArray text, jbyteArray preedit, int cursor) {
    struct up_cmd cmd = { .id = id, .type = UP_IME, .a = before, .b = after, .c = cursor };
    cmd.commit = copy_bytes(env, text);
    cmd.preedit = copy_bytes(env, preedit);
    if ((text && !cmd.commit) || (preedit && !cmd.preedit)) dispose(&cmd);
    else up_post(cmd);
}

static void consume(struct up_cmd *cmd, bool run) {
    while (cmd) {
        struct up_cmd *next = cmd->next;
        if (run) up_apply(cmd);
        dispose(cmd);
        free(cmd);
        cmd = next;
    }
}

int up_loop(JNIEnv *env) {
    int rc = 0;
    for (;;) {
        pthread_mutex_lock(&g_lock);
        if (!rc) rc = error ? error : cb_fatal_locked();
        if (rc || !g_running) {
            g_running = 0;
            pthread_mutex_unlock(&g_lock);
            return rc;
        }
        struct up_cmd *commands = head;
        head = tail = NULL;
        pthread_mutex_unlock(&g_lock);
        consume(commands, true);
        up_render();
        drain_cbs(env);
        rc = up_dispatch();
    }
}

void up_finish(void) {
    up_destroy();
    pthread_mutex_lock(&g_lock);
    struct up_cmd *commands = head;
    head = tail = NULL;
    error = 0;
    memset(slots, 0, sizeof(slots));
    pthread_mutex_unlock(&g_lock);
    consume(commands, false);
}
