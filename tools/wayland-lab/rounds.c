/* Reuse the lab client against the foreground service's actual socket. */
#include "lab.h"
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

const char *shm_path = "rounds";
void lab_wake(void) {}

int main(int argc, char **argv) {
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    if (argc != 3 || strlen(argv[1]) >= sizeof(addr.sun_path) ||
        (strcmp(argv[2], "shm") && strcmp(argv[2], "dma"))) return 2;
    strcpy(addr.sun_path, argv[1]);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0 || connect(fd, (struct sockaddr *)&addr, sizeof(addr))) {
        perror("connect");
        return 1;
    }
    bool dma = !strcmp(argv[2], "dma");
    struct exercise test = { .fd = fd, .index = dma, .dma = dma, .external = true };
    lab_client(&test);
    bool ok = atomic_load(&test.result) == 1;
    puts(ok ? "PASS" : "FAIL");
    return !ok;
}
