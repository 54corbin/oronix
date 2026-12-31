// Bionic has no shm_open. The wlroots format table and the read-only client
// case both need two access modes referring to the *same* file.
#define _GNU_SOURCE
#include <stdbool.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>
#include "util/shm.h"

extern const char *shm_path;

bool allocate_shm_file_pair(size_t size, int *rw_fd, int *ro_fd) {
    char path[256];
    int n = snprintf(path, sizeof(path), "%s.XXXXXX", shm_path);
    if (n < 0 || (size_t)n >= sizeof(path)) return false;
    int fd = mkostemp(path, O_CLOEXEC);
    if (fd < 0) return false;
    int ro = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    struct stat a, b;
    if (unlink(path) < 0 || ro < 0 || fstat(fd, &a) < 0 || fstat(ro, &b) < 0 ||
        a.st_dev != b.st_dev || a.st_ino != b.st_ino || fchmod(fd, 0) < 0 ||
        ftruncate(fd, (off_t)size) < 0) {
        if (ro >= 0) close(ro);
        close(fd);
        return false;
    }
    *rw_fd = fd;
    *ro_fd = ro;
    return true;
}
