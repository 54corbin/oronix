#pragma once

#include <android/native_window.h>
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include "wl_callbacks.h"

/* Only copied commands and snapshots cross the JNI / Wayland thread boundary. */
enum up_op { UP_TARGET, UP_FOCUS, UP_CLOSE, UP_POINTER, UP_KEY, UP_MODIFIERS, UP_IME, UP_HZ, UP_VSYNC, UP_DISMISS };
enum up_field { UP_PID, UP_TEXT, UP_ACTIVE };
struct up_cmd {
    struct up_cmd *next;
    enum up_op type;
    int id;
    union {
        struct { ANativeWindow *target; int width, height, logical_w, logical_h; };
        struct { uint32_t ms; int a, b, c, d; float x, y; char *commit, *preedit; };
        int64_t ns;
    };
};

bool up_prepare(int listener, int wake, int keymap, const char *path,
                int w, int h, int mm_w, int mm_h, int scale, int mhz);
int up_loop(JNIEnv *env);
void up_finish(void);

bool up_target(int id, ANativeWindow *target, ANativeWindow *expected,
               int w, int h, int vw, int vh, int scale, int flags);
void up_post(struct up_cmd cmd);
void up_text(JNIEnv *env, int id, int before, int after, jbyteArray text, jbyteArray preedit, int cursor);
int up_query(int id, enum up_field field);
bool up_dismiss(int id);

/* Called only by the service thread. */
int up_open(int pid, const char *title, const char *app);
void up_notify(int id, enum cb_kind kind, const char *str, int a, int b);
struct up_ime_state {
    bool enabled, update;
    int hint, purpose, cursor, anchor, cause;
    int x, y, width, height;
    const char *surrounding;
};
void up_state(int id, bool text, bool popup, const struct up_ime_state *ime);
void up_apply(struct up_cmd *cmd);
void up_render(void);
int up_dispatch(void);
void up_destroy(void);
