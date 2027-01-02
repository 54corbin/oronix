/*
 * Wayland -> Java JNI callback queue, upfront jmethodID table, and batched drain.
 */
#include "wlbridge_priv.h"

struct java_cb {
    enum cb_kind kind;
    int win_id;
    int32_t i0, i1, i2, i3, i4;
    int64_t owner_token;
    union {
        struct { char a[256], b[128]; };
        struct ime_snapshot ime;
    };
    uint8_t *bytes;
    size_t blen;
};
#define CB_BATCH_SIZE 128
jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_app_id, g_mid_activate, g_mid_parent, g_mid_vsync, g_mid_client_size;
jmethodID g_mid_popup_open, g_mid_popup_close;
jmethodID g_mid_clip_set, g_mid_ime_snapshot, g_mid_ptr_lock;
jmethodID g_mid_modal, g_mid_clip_file;
jmethodID g_mid_deco_mode, g_mid_toplevel_req, g_mid_toplevel_limits, g_mid_desktop_vsync;
jmethodID g_mid_wm_client_state, g_mid_wm_focused_win, g_mid_wm_win_action, g_mid_wm_host_action;

static struct java_cb *g_cbs;
static int g_cb_cap, g_cb_error;
static int g_ncbs;

static int g_desktop_vsync_pending;
static uint64_t g_desktop_vsync_req_us;

/* Retired GlobalRefs handed off from wl-sink-reaper (L6 leaf lock; drained by the service thread). */
static pthread_mutex_t g_retired_mu = PTHREAD_MUTEX_INITIALIZER;
static struct sink_ref *g_retired_refs;

struct cb_mid_entry {
    jmethodID *slot;
    const char *name;
    const char *sig;
};

static const struct cb_mid_entry k_cb_mids[] = {
    { &g_mid_open,        "onWindowOpen",         "(ILjava/lang/String;Ljava/lang/String;I)V" },
    { &g_mid_close,       "onWindowClose",        "(I)V" },
    { &g_mid_title,       "onWindowTitle",        "(ILjava/lang/String;)V" },
    { &g_mid_app_id,      "onWindowAppId",        "(ILjava/lang/String;)V" },
    { &g_mid_activate,    "onWindowActivate",     "(I)V" },
    { &g_mid_parent,      "onWindowParent",       "(II)V" },
    { &g_mid_client_size, "onWindowClientSize",   "(III)V" },
    { &g_mid_vsync,       "onRequestVsync",       "(I)V" },
    { &g_mid_popup_open,  "onPopupOpen",          "(IIIIII)V" },
    { &g_mid_popup_close, "onPopupClose",         "(I)V" },
    { &g_mid_clip_set,    "onGuestClipboard",     "([B)V" },
    { &g_mid_ime_snapshot, "onImeSnapshot",       "(IIIII[BIIIIIIIII)V" },
    { &g_mid_ptr_lock,    "onPointerLock",        "(IZ)V" },
    { &g_mid_modal,           "onWindowModal",            "(II)V" },
    { &g_mid_clip_file,       "onGuestClipboardFile",     "(ILjava/lang/String;Ljava/lang/String;)V" },
    { &g_mid_deco_mode,       "onWindowDecoration",       "(IZII)V" },
    { &g_mid_toplevel_req,    "onWindowToplevelRequest",  "(IIII)V" },
    { &g_mid_toplevel_limits, "onWindowLimits",           "(IIIII)V" },
    { &g_mid_desktop_vsync,   "onDesktopVsyncRequest",    "()V" },
    { &g_mid_wm_client_state, "onWmClientState",          "(JZLjava/lang/String;)V" },
    { &g_mid_wm_focused_win,  "onWmFocusedWinChanged",    "(JI)V" },
    { &g_mid_wm_win_action,   "onWmWinAction",            "(JII)V" },
    { &g_mid_wm_host_action,  "onWmHostAction",           "(JII)V" },
};

int cb_init_mids(JNIEnv *env, jclass cls) {
    if (!env || !cls || !(*env)->GetStaticMethodID) return 0;
    for (size_t i = 0; i < sizeof(k_cb_mids) / sizeof(k_cb_mids[0]); i++) {
        const struct cb_mid_entry *m = &k_cb_mids[i];
        *m->slot = (*env)->GetStaticMethodID(env, cls, m->name, m->sig);
        if (!*m->slot || (*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            LOGE("Missing Wayland callback %s%s", m->name, m->sig);
            return 0;
        }
    }
    return 1;
}

void cb_reset_on_stop(void) {
    for (int i = 0; i < g_ncbs; i++) free(g_cbs[i].bytes);
    free(g_cbs);
    g_cbs = NULL;
    g_ncbs = g_cb_cap = g_cb_error = 0;
    g_desktop_vsync_pending = 0;
    g_desktop_vsync_req_us = 0;
    for (size_t i = 0; i < sizeof(k_cb_mids) / sizeof(k_cb_mids[0]); i++) {
        *k_cb_mids[i].slot = NULL;
    }
}

int cb_fatal_locked(void) {
    return g_cb_error;
}

static void cb_fail_locked(enum cb_kind kind, int error) {
    if (g_cb_error) return;
    /* Clipboard transfers are independent of the window registry. */
    if (kind == CB_CLIP_SET || kind == CB_CLIP_FILE) {
        LOGW("Clipboard callback failed kind=%d errno=%d", kind, error);
        return;
    }
    g_cb_error = error;
    LOGE("Wayland callback failed kind=%d errno=%d", kind, error);
    wake_server();
}

static struct java_cb *alloc_cb(enum cb_kind kind, int win_id) {
    if (!g_running || g_cb_error) return NULL;
    if (g_ncbs == g_cb_cap) {
        size_t cap = g_cb_cap ? (size_t)g_cb_cap * 2 : CB_BATCH_SIZE;
        struct java_cb *buf = cap <= INT32_MAX && cap <= SIZE_MAX / sizeof(*buf)
                              ? realloc(g_cbs, cap * sizeof(*buf)) : NULL;
        if (!buf) {
            cb_fail_locked(kind, ENOMEM);
            return NULL;
        }
        g_cbs = buf;
        g_cb_cap = (int)cap;
    }
    if (!g_ncbs) wake_server();
    struct java_cb *cb = &g_cbs[g_ncbs++];
    memset(cb, 0, sizeof(*cb));
    cb->kind = kind;
    cb->win_id = win_id;
    return cb;
}

void queue_cb(enum cb_kind kind, int win_id, const char *a, const char *b) {
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) return;
    if (a) snprintf(cb->a, sizeof(cb->a), "%s", a);
    if (b) snprintf(cb->b, sizeof(cb->b), "%s", b);
}

void queue_cb_open(int id, const char *title, const char *app_id, pid_t pid) {
    struct java_cb *cb = alloc_cb(CB_OPEN, id);
    if (!cb) return;
    snprintf(cb->a, sizeof(cb->a), "%s", title && *title ? title : "Linux");
    snprintf(cb->b, sizeof(cb->b), "%s", app_id ? app_id : "");
    cb->i0 = pid;
}

/* WM notifications originate on the IPC thread, outside g_lock. */
void queue_cb_wm(enum cb_kind kind, int64_t owner_token, int arg, int32_t value, const char *name) {
    pthread_mutex_lock(&g_lock);
    struct java_cb *cb = alloc_cb(kind, arg);
    if (cb) {
        cb->owner_token = owner_token;
        cb->i0 = value;
        if (name) snprintf(cb->a, sizeof(cb->a), "%s", name);
    }
    pthread_mutex_unlock(&g_lock);
}

void queue_cb_ints(enum cb_kind kind, int win_id, int32_t i0, int32_t i1, int32_t i2, int32_t i3, int32_t i4) {
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) return;
    cb->i0 = i0; cb->i1 = i1; cb->i2 = i2; cb->i3 = i3; cb->i4 = i4;
}

static struct java_cb *alloc_cb_bytes(enum cb_kind kind, int win_id, const void *data, size_t len) {
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb || !data) return cb;
    // A present, empty surrounding string must reach Java as byte[0].
    cb->bytes = malloc(len ? len : 1);
    if (!cb->bytes) {
        g_ncbs--;
        cb_fail_locked(kind, ENOMEM);
        return NULL;
    }
    memcpy(cb->bytes, data, len);
    cb->blen = len;
    return cb;
}

void queue_cb_clipboard(const uint8_t *data, size_t len) {
    alloc_cb_bytes(CB_CLIP_SET, 0, data, len);
}

void queue_cb_ime(int win_id, const struct ime_snapshot *ime, const char *surrounding) {
    struct java_cb *cb = alloc_cb_bytes(CB_IME_SNAPSHOT, win_id, surrounding,
                                        surrounding ? strlen(surrounding) : 0);
    if (cb) cb->ime = *ime;
}

void queue_cb_desktop_vsync_locked(void) {
    for (int i = 0; i < g_ncbs; i++) {
        if (g_cbs[i].kind == CB_DESKTOP_VSYNC) return;
    }
    uint64_t now = now_us();
    if (g_desktop_vsync_pending && now >= g_desktop_vsync_req_us &&
        (now - g_desktop_vsync_req_us) < 50000ULL) {
        return;
    }
    g_desktop_vsync_pending = 1;
    g_desktop_vsync_req_us = now;
    queue_cb(CB_DESKTOP_VSYNC, 0, NULL, NULL);
}

void cb_desktop_vsync_ack_locked(void) {
    g_desktop_vsync_pending = 0;
    g_desktop_vsync_req_us = 0;
}

/* The reaper transfers the existing allocation, even under memory pressure.
 * g_retired_mu is a leaf. Neither wake nor JNI runs while it is held. */
void wl_retire_jobject(struct sink_ref *ref) {
    pthread_mutex_lock(&g_retired_mu);
    ref->next = g_retired_refs;
    g_retired_refs = ref;
    pthread_mutex_unlock(&g_retired_mu);
    wake_server();
}

void wl_drain_retired_jobjects(JNIEnv *env) {
    pthread_mutex_lock(&g_retired_mu);
    struct sink_ref *refs = g_retired_refs;
    g_retired_refs = NULL;
    pthread_mutex_unlock(&g_retired_mu);
    while (refs) {
        struct sink_ref *ref = refs;
        refs = ref->next;
        (*env)->DeleteGlobalRef(env, ref->surface);
        free(ref);
    }
}

/* Recheck after preparing JNI arguments. A stop or producer failure cancels even
 * the undelivered part of a batch already detached by the service thread. */
static int cb_active(void) {
    pthread_mutex_lock(&g_lock);
    int active = g_running && !g_cb_error;
    pthread_mutex_unlock(&g_lock);
    return active;
}

static int deliver_cb(JNIEnv *env, const struct java_cb *cb) {
    jstring a = NULL, b = NULL;
    jbyteArray bytes = NULL;
    int error = ENOMEM;
    if (cb->kind == CB_OPEN || cb->kind == CB_CLIP_FILE || cb->kind == CB_TITLE ||
        cb->kind == CB_APP_ID || cb->kind == CB_WM_CLIENT_STATE) {
        a = (*env)->NewStringUTF(env, cb->a);
        if (!a || (*env)->ExceptionCheck(env)) goto out;
        if (cb->kind == CB_OPEN || cb->kind == CB_CLIP_FILE) {
            b = (*env)->NewStringUTF(env, cb->b);
            if (!b || (*env)->ExceptionCheck(env)) goto out;
        }
    } else if (cb->bytes) {
        bytes = (*env)->NewByteArray(env, (jsize)cb->blen);
        if (!bytes || (*env)->ExceptionCheck(env)) goto out;
        if (cb->blen) {
            (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)cb->blen, (const jbyte *)cb->bytes);
            if ((*env)->ExceptionCheck(env)) goto out;
        }
    }

    if (!cb_active()) { error = ECANCELED; goto out; }
    jint id = cb->win_id;
    switch (cb->kind) {
    case CB_OPEN:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_open, id, a, b, cb->i0);
        break;
    case CB_CLOSE:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_close, id);
        break;
    case CB_TITLE:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_title, id, a);
        break;
    case CB_APP_ID:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_app_id, id, a);
        break;
    case CB_ACTIVATE:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_activate, id);
        break;
    case CB_PARENT:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_parent, id, cb->i0);
        break;
    case CB_CLIENT_SIZE:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_client_size, id, cb->i0, cb->i1);
        break;
    case CB_VSYNC:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_vsync, id);
        break;
    case CB_POPUP_OPEN:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_open, id,
                                     cb->i0, cb->i1, cb->i2, cb->i3, cb->i4);
        break;
    case CB_POPUP_CLOSE:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_close, id);
        break;
    case CB_CLIP_SET:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_clip_set, bytes);
        break;
    case CB_IME_SNAPSHOT: {
        const struct ime_snapshot *ime = &cb->ime;
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ime_snapshot, id,
                                     (jint)ime->session, (jint)ime->serial, ime->hint, ime->purpose,
                                     bytes, ime->cursor, ime->anchor, ime->cause,
                                     ime->x, ime->y, ime->width, ime->height,
                                     ime->logical_width, ime->logical_height);
        break;
    }
    case CB_PTR_LOCK:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ptr_lock, id, cb->i0 ? JNI_TRUE : JNI_FALSE);
        break;
    case CB_MODAL:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_modal, id, cb->i0);
        break;
    case CB_CLIP_FILE:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_clip_file, id, a, b);
        break;
    case CB_DECO_MODE:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_deco_mode, id,
                                     cb->i0 ? JNI_TRUE : JNI_FALSE, cb->i1, cb->i2);
        break;
    case CB_TOPLEVEL_REQ:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_toplevel_req, id, cb->i0, cb->i1, cb->i2);
        break;
    case CB_TOPLEVEL_LIMITS:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_toplevel_limits, id,
                                     cb->i0, cb->i1, cb->i2, cb->i3);
        break;
    case CB_DESKTOP_VSYNC:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_desktop_vsync);
        break;
    case CB_WM_CLIENT_STATE:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_wm_client_state,
                                     (jlong)cb->owner_token, id ? JNI_TRUE : JNI_FALSE, a);
        break;
    case CB_WM_FOCUSED_WIN:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_wm_focused_win, (jlong)cb->owner_token, id);
        break;
    case CB_WM_WIN_ACTION:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_wm_win_action, (jlong)cb->owner_token, id, cb->i0);
        break;
    case CB_WM_HOST_ACTION:
        (*env)->CallStaticVoidMethod(env, g_cls, g_mid_wm_host_action, (jlong)cb->owner_token, id, cb->i0);
        break;
    }
    error = (*env)->ExceptionCheck(env) ? EIO : 0;
out:
    if (error && error != ECANCELED) (*env)->ExceptionClear(env);
    if (a) (*env)->DeleteLocalRef(env, a);
    if (b) (*env)->DeleteLocalRef(env, b);
    if (bytes) (*env)->DeleteLocalRef(env, bytes);
    return error;
}

/* Only server_loop consumes. Reentrant producers append to the next batch. */
void drain_cbs(JNIEnv *env) {
    wl_drain_retired_jobjects(env);
    pthread_mutex_lock(&g_lock);
    if (!g_ncbs || !g_running || g_cb_error) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    struct java_cb *batch = g_cbs;
    int count = g_ncbs, cap = g_cb_cap;
    g_cbs = NULL;
    g_ncbs = g_cb_cap = 0;
    pthread_mutex_unlock(&g_lock);

    int i = 0;
    for (; i < count; i++) {
        int error = env && g_cls ? deliver_cb(env, &batch[i]) : EIO;
        if (error == ECANCELED) break;
        if (error) {
            pthread_mutex_lock(&g_lock);
            cb_fail_locked(batch[i].kind, error);
            int fatal = g_cb_error;
            pthread_mutex_unlock(&g_lock);
            if (fatal) break;
        }
        free(batch[i].bytes);
    }
    for (; i < count; i++) free(batch[i].bytes);

    pthread_mutex_lock(&g_lock);
    if (!g_cbs) {
        g_cbs = batch;
        g_cb_cap = cap;
        batch = NULL;
    }
    pthread_mutex_unlock(&g_lock);
    free(batch);
}
