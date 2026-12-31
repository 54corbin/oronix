#ifndef ORONIX_WL_CLIENT_HOST_H
#define ORONIX_WL_CLIENT_HOST_H

#include <stdint.h>

const char *host_start(void);
void host_open(void);
void host_bind(int width);
void host_vsync(uint64_t ns);
int host_shm_count(void);
void host_stop(void);

#endif
