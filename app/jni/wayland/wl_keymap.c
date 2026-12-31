#include "wlbridge_priv.h"

const char MIN_XKB_KEYMAP[] =
"xkb_keymap {\n"
"xkb_keycodes \"evdev_min\" {\n"
"  minimum = 8; maximum = 255;\n"
"  <ESC> = 9;\n"
"  <AE01> = 10; <AE02> = 11; <AE03> = 12; <AE04> = 13; <AE05> = 14;\n"
"  <AE06> = 15; <AE07> = 16; <AE08> = 17; <AE09> = 18; <AE10> = 19;\n"
"  <AE11> = 20; <AE12> = 21; <BKSP> = 22; <TAB> = 23;\n"
"  <AD01> = 24; <AD02> = 25; <AD03> = 26; <AD04> = 27; <AD05> = 28;\n"
"  <AD06> = 29; <AD07> = 30; <AD08> = 31; <AD09> = 32; <AD10> = 33;\n"
"  <AD11> = 34; <AD12> = 35; <RTRN> = 36; <LCTL> = 37;\n"
"  <AC01> = 38; <AC02> = 39; <AC03> = 40; <AC04> = 41; <AC05> = 42;\n"
"  <AC06> = 43; <AC07> = 44; <AC08> = 45; <AC09> = 46; <AC10> = 47;\n"
"  <AC11> = 48; <TLDE> = 49; <LFSH> = 50; <BKSL> = 51;\n"
"  <AB01> = 52; <AB02> = 53; <AB03> = 54; <AB04> = 55; <AB05> = 56;\n"
"  <AB06> = 57; <AB07> = 58; <AB08> = 59; <AB09> = 60; <AB10> = 61;\n"
  "  <RTSH> = 62; <KPMU> = 63; <LALT> = 64; <SPCE> = 65; <CAPS> = 66;\n"
  "  <FK01> = 67; <FK02> = 68; <FK03> = 69; <FK04> = 70; <FK05> = 71;\n"
  "  <FK06> = 72; <FK07> = 73; <FK08> = 74; <FK09> = 75; <FK10> = 76;\n"
  "  <NMLK> = 77; <KP7> = 79; <KP8> = 80; <KP9> = 81; <KPSU> = 82;\n"
  "  <KP4> = 83; <KP5> = 84; <KP6> = 85; <KPAD> = 86;\n"
  "  <KP1> = 87; <KP2> = 88; <KP3> = 89; <KP0> = 90; <KPDL> = 91;\n"
  "  <FK11> = 95; <FK12> = 96; <KPEN> = 104; <RCTL> = 105; <KPDV> = 106; <RALT> = 108;\n"
  "  <HOME> = 110; <UP> = 111; <PGUP> = 112; <LEFT> = 113; <RGHT> = 114;\n"
  "  <END> = 115; <DOWN> = 116; <PGDN> = 117; <INS> = 118; <DELE> = 119;\n"
  "  <KPEQ> = 125; <KPCO> = 129; <LWIN> = 133; <RWIN> = 134;\n"
"  <I166> = 166; <I167> = 167; <I187> = 187; <I188> = 188;\n"
"  indicator 1 = \"Caps Lock\";\n"
"  indicator 2 = \"Num Lock\";\n"
"  indicator 3 = \"Scroll Lock\";\n"
"};\n"
  "xkb_types \"min\" {\n"
  "  virtual_modifiers NumLock;\n"
  "  type \"ONE_LEVEL\" { modifiers=none; level_name[Level1]=\"Any\"; };\n"
  "  type \"TWO_LEVEL\" { modifiers=Shift; map[Shift]=Level2; level_name[Level1]=\"Base\"; level_name[Level2]=\"Shift\"; };\n"
  "  type \"ALPHABETIC\" {\n"
  "    modifiers=Shift+Lock;\n"
  "    map[Shift]=Level2; map[Lock]=Level2; map[Shift+Lock]=Level1;\n"
  "    level_name[Level1]=\"Base\"; level_name[Level2]=\"Caps\";\n"
  "  };\n"
  "  type \"KEYPAD\" {\n"
  "    modifiers=Shift+NumLock;\n"
  "    map[Shift]=Level2; map[NumLock]=Level2; map[Shift+NumLock]=Level1;\n"
  "    level_name[Level1]=\"Base\"; level_name[Level2]=\"Number\";\n"
  "  };\n"
  "};\n"
  "xkb_compatibility \"min\" {\n"
  "  virtual_modifiers NumLock;\n"
  "  interpret.useModMapMods=AnyLevel;\n"
  "  interpret VoidSymbol { repeat=True; };\n"
  "  interpret Caps_Lock { action=LockMods(modifiers=Lock); };\n"
"  interpret Num_Lock+Any { virtualModifier=NumLock; action=LockMods(modifiers=NumLock); };\n"
"  indicator \"Caps Lock\" { !allowExplicit; whichModState=locked; modifiers=Lock; };\n"
"  indicator \"Num Lock\" { !allowExplicit; whichModState=locked; modifiers=NumLock; };\n"
"  indicator \"Scroll Lock\" { !allowExplicit; whichModState=locked; modifiers=Mod3; };\n"
"};\n"
  "xkb_symbols \"us_min\" {\n"
  "  name[group1]=\"English (US)\";\n"
  "  virtual_modifiers NumLock;\n"
  "  key.type=\"ONE_LEVEL\";\n"
  "  key <ESC> { [ Escape ] }; key <BKSP> { [ BackSpace ] };\n"
  "  key <RTRN> { [ Return ] }; key <SPCE> { [ space ] };\n"
  "  key <CAPS> { [ Caps_Lock ] }; key <NMLK> { [ Num_Lock ] };\n"
  "  key <KPDV> { [ KP_Divide ] }; key <KPMU> { [ KP_Multiply ] };\n"
  "  key <KPSU> { [ KP_Subtract ] }; key <KPAD> { [ KP_Add ] };\n"
  "  key <KPEN> { [ KP_Enter ] }; key <KPEQ> { [ KP_Equal ] };\n"
  "  key <KPCO> { [ KP_Separator ] };\n"
  "  key <I187> { [ parenleft ] }; key <I188> { [ parenright ] };\n"
"  key <LFSH> { [ Shift_L ] }; key <RTSH> { [ Shift_R ] };\n"
"  key <LCTL> { [ Control_L ] }; key <RCTL> { [ Control_R ] };\n"
"  key <LALT> { [ Alt_L ] }; key <RALT> { [ Alt_R ] };\n"
"  key <LWIN> { [ Super_L ] }; key <RWIN> { [ Super_R ] };\n"
"  key <FK01> { [ F1 ] }; key <FK02> { [ F2 ] }; key <FK03> { [ F3 ] }; key <FK04> { [ F4 ] };\n"
"  key <FK05> { [ F5 ] }; key <FK06> { [ F6 ] }; key <FK07> { [ F7 ] }; key <FK08> { [ F8 ] };\n"
"  key <FK09> { [ F9 ] }; key <FK10> { [ F10 ] }; key <FK11> { [ F11 ] }; key <FK12> { [ F12 ] };\n"
"  key <HOME> { [ Home ] }; key <END> { [ End ] }; key <PGUP> { [ Prior ] }; key <PGDN> { [ Next ] };\n"
"  key <INS> { [ Insert ] }; key <DELE> { [ Delete ] };\n"
"  key <UP> { [ Up ] }; key <DOWN> { [ Down ] }; key <LEFT> { [ Left ] }; key <RGHT> { [ Right ] };\n"
"  key <I166> { [ XF86Back ] }; key <I167> { [ XF86Forward ] };\n"
"  key.type=\"TWO_LEVEL\";\n"
"  key <TAB> { [ Tab, ISO_Left_Tab ] };\n"
"  key <TLDE> { [ grave, asciitilde ] };\n"
"  key <AE01> { [ 1, exclam ] }; key <AE02> { [ 2, at ] }; key <AE03> { [ 3, numbersign ] };\n"
"  key <AE04> { [ 4, dollar ] }; key <AE05> { [ 5, percent ] }; key <AE06> { [ 6, asciicircum ] };\n"
"  key <AE07> { [ 7, ampersand ] }; key <AE08> { [ 8, asterisk ] }; key <AE09> { [ 9, parenleft ] };\n"
"  key <AE10> { [ 0, parenright ] }; key <AE11> { [ minus, underscore ] }; key <AE12> { [ equal, plus ] };\n"
"  key <AD11> { [ bracketleft, braceleft ] }; key <AD12> { [ bracketright, braceright ] };\n"
"  key <BKSL> { [ backslash, bar ] }; key <AC10> { [ semicolon, colon ] };\n"
"  key <AC11> { [ apostrophe, quotedbl ] }; key <AB08> { [ comma, less ] };\n"
"  key <AB09> { [ period, greater ] }; key <AB10> { [ slash, question ] };\n"
"  key.type=\"ALPHABETIC\";\n"
"  key <AD01> { [ q, Q ] }; key <AD02> { [ w, W ] }; key <AD03> { [ e, E ] }; key <AD04> { [ r, R ] };\n"
"  key <AD05> { [ t, T ] }; key <AD06> { [ y, Y ] }; key <AD07> { [ u, U ] }; key <AD08> { [ i, I ] };\n"
"  key <AD09> { [ o, O ] }; key <AD10> { [ p, P ] };\n"
"  key <AC01> { [ a, A ] }; key <AC02> { [ s, S ] }; key <AC03> { [ d, D ] }; key <AC04> { [ f, F ] };\n"
"  key <AC05> { [ g, G ] }; key <AC06> { [ h, H ] }; key <AC07> { [ j, J ] }; key <AC08> { [ k, K ] };\n"
"  key <AC09> { [ l, L ] };\n"
"  key <AB01> { [ z, Z ] }; key <AB02> { [ x, X ] }; key <AB03> { [ c, C ] }; key <AB04> { [ v, V ] };\n"
"  key <AB05> { [ b, B ] }; key <AB06> { [ n, N ] }; key <AB07> { [ m, M ] };\n"
"  key.type=\"KEYPAD\";\n"
"  key <KP7> { [ KP_Home, KP_7 ] }; key <KP8> { [ KP_Up, KP_8 ] }; key <KP9> { [ KP_Prior, KP_9 ] };\n"
"  key <KP4> { [ KP_Left, KP_4 ] }; key <KP5> { [ KP_Begin, KP_5 ] }; key <KP6> { [ KP_Right, KP_6 ] };\n"
"  key <KP1> { [ KP_End, KP_1 ] }; key <KP2> { [ KP_Down, KP_2 ] }; key <KP3> { [ KP_Next, KP_3 ] };\n"
"  key <KP0> { [ KP_Insert, KP_0 ] }; key <KPDL> { [ KP_Delete, KP_Decimal ] };\n"
"  modifier_map Shift { <LFSH>, <RTSH> };\n"
"  modifier_map Lock { <CAPS> };\n"
"  modifier_map Control { <LCTL>, <RCTL> };\n"
"  modifier_map Mod1 { <LALT>, <RALT> };\n"
"  modifier_map Mod2 { <NMLK> };\n"
"  modifier_map Mod4 { <LWIN>, <RWIN> };\n"
"};\n"
"};\n";
const size_t MIN_XKB_KEYMAP_SIZE = sizeof(MIN_XKB_KEYMAP);

static int wl_write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        if (n == 0) return 0;
        off += (size_t)n;
    }
    return 1;
}

int wl_create_keymap_fd_ex(const char *sock_path, int allow_proc_reopen) {
    size_t len = MIN_XKB_KEYMAP_SIZE;
    /* Prefer an unlinked O_RDONLY regular file next to the socket: Android SELinux denies
     * reopening /proc/self/fd/<memfd> O_RDONLY, leaving a memfd O_RDWR; adding F_SEAL_WRITE
     * on an O_RDWR memfd makes Linux < 6.7 kernels (without e8e17ee90eaf) reject
     * mmap(PROT_READ, MAP_SHARED) with EPERM, breaking wl_seat <7 clients (Electron 43 SEGV
     * on modifiers, Chromium XKB error). */
    if (sock_path && sock_path[0]) {
        char kpath[300];
        int pn = snprintf(kpath, sizeof(kpath), "%s.xkb", sock_path);
        if (pn > 0 && (size_t)pn < sizeof(kpath)) {
            unlink(kpath);
            int wfd = open(kpath, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC | O_NOFOLLOW, 0600);
            if (wfd >= 0) {
                int rfd = -1;
                if (wl_write_all(wfd, MIN_XKB_KEYMAP, len)) {
                    (void)fchmod(wfd, 0400);
                    rfd = open(kpath, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
                    if (rfd >= 0) {
                        struct stat wst, rst;
                        if (fstat(wfd, &wst) != 0 || fstat(rfd, &rst) != 0 ||
                            !S_ISREG(rst.st_mode) ||
                            wst.st_dev != rst.st_dev || wst.st_ino != rst.st_ino ||
                            (size_t)rst.st_size != len) {
                            close(rfd);
                            rfd = -1;
                        }
                    }
                }
                unlink(kpath);
                close(wfd);
                if (rfd >= 0) return rfd;
            }
        }
    }

    int kfd = (int)syscall(__NR_memfd_create, "wl-xkb", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (kfd < 0) kfd = (int)syscall(__NR_memfd_create, "wl-xkb", MFD_CLOEXEC);
    if (kfd >= 0) {
        if (wl_write_all(kfd, MIN_XKB_KEYMAP, len)) {
            lseek(kfd, 0, SEEK_SET);
            int ro = -1;
            if (allow_proc_reopen) {
                char pfd[32];
                snprintf(pfd, sizeof(pfd), "/proc/self/fd/%d", kfd);
                ro = open(pfd, O_RDONLY | O_CLOEXEC);
            }
            if (ro >= 0) {
                (void)fcntl(kfd, F_ADD_SEALS,
                            F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL);
                close(kfd);
                kfd = ro;
            } else {
                /* Keep F_SEAL_WRITE off while fd is O_RDWR so MAP_SHARED+PROT_READ works on
                 * Linux < 6.7; prefer F_SEAL_FUTURE_WRITE (Linux 5.1+) to block writes and
                 * writable mmaps while permitting read-only MAP_SHARED. */
                if (fcntl(kfd, F_ADD_SEALS,
                          F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_FUTURE_WRITE | F_SEAL_SEAL) != 0) {
                    (void)fcntl(kfd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL);
                }
            }
            return kfd;
        }
        close(kfd);
    }
    return -1;
}
