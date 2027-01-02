#pragma once
#include <stdint.h>

/* The queue owns the optional UTF-8 bytes alongside these values. */
struct ime_snapshot {
    uint32_t session, serial;
    int hint, purpose, cursor, anchor, cause;
    int x, y, width, height, logical_width, logical_height;
};

/* Pending callbacks emitted after dropping g_lock */
enum cb_kind {
    CB_OPEN = 1, CB_CLOSE = 2, CB_TITLE = 3, CB_VSYNC = 4, CB_APP_ID = 13, CB_ACTIVATE = 14,
    CB_PARENT = 15, CB_CLIENT_SIZE = 16,
    CB_POPUP_OPEN = 5, CB_POPUP_CLOSE = 6,
    CB_CLIP_SET = 8, CB_IME_SNAPSHOT = 9,
    CB_PTR_LOCK = 17,
    CB_MODAL = 18,
    CB_CLIP_FILE = 19,
    CB_DECO_MODE = 20,
    CB_TOPLEVEL_REQ = 21,
    CB_TOPLEVEL_LIMITS = 22,
    CB_DESKTOP_VSYNC = 23,
    CB_WM_CLIENT_STATE = 24,
    CB_WM_FOCUSED_WIN = 25,
    CB_WM_WIN_ACTION = 26,
    CB_WM_HOST_ACTION = 27,
};
