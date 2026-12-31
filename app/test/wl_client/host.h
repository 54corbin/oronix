#ifndef ORONIX_WL_CLIENT_HOST_H
#define ORONIX_WL_CLIENT_HOST_H

#include <stdint.h>

const char *host_start(void);
void host_open(void);
void host_bind(int width, int height, int scale);
void host_client_view(int width, int height);
void host_expect_view(int x, int y, int w, int h);
void host_vsync(uint64_t ns);
int host_shm_count(void);
void host_signal_dma(void);
void host_check_dma(int attempts, int freed);
void host_truncate_during_upload(int fd);
void host_expect_requests(int maximized, int fullscreen);
void host_stop(int decorations);
void host_focus(void);
void host_wait_editor(void);
void host_touch(int kind, int x, int y);
void host_wait_popup(int open);
void host_desktop(void);
void host_desktop_state(int both);
void host_desktop_place(int x, int y);
void host_desktop_close(void);
void host_wait_damage(void);

#endif
