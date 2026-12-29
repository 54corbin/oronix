/* Host unit tests for app/jni/pty/ptybridge.c (-DPTYBRIDGE_HOST_TEST). */
#define _GNU_SOURCE
#include <assert.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

int pty_test_path_matches_one(const char *path, const char *prefix, int allow_colon, int cmdline);
int pty_test_path_matches_pair(const char *path, const char *raw_root, const char *raw_rt, int cmdline);
ssize_t pty_test_recv_unix_fds(int sock_fd, uint8_t *buf, size_t len,
                               int *out_fds, int max_fds, int *out_nfds);
size_t pty_test_format_exec_error(char *buf, size_t cap, int err);
int pty_test_is_valid_sysprop_key(const char *key);
int pty_test_listen_unix_seqpacket(const char *socket_path);
int pty_test_create_wake_pipe(int out_fds[2]);
int pty_test_accept_unix_client(int listen_fd, int cancel_read_fd);
int pty_test_recv_unix_packet(int client_fd, uint8_t *buf, size_t len, int timeout_ms);
int pty_test_recv_unix_packet_with_fd(int client_fd, uint8_t *buf, size_t len,
                                      int *out_fd, int timeout_ms);
int pty_test_send_unix_packet_with_fd(int client_fd, const uint8_t *buf, size_t len,
                                      int fd_to_send, int timeout_ms);
int pty_test_send_unix_packet_nowait(int client_fd, const uint8_t *buf, size_t len);

static int g_tests_passed;

static void write_file_bytes(const char *path, const void *data, size_t len) {
    unlink(path);
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    assert(fd >= 0);
    size_t off = 0;
    while (off < len) {
        ssize_t w = write(fd, (const char *)data + off, len - off);
        assert(w > 0);
        off += (size_t)w;
    }
    close(fd);
}

static void fmt_str(char *dst, size_t sz, const char *a, const char *b) {
    int n = snprintf(dst, sz, "%s%s", a, b);
    assert(n >= 0 && (size_t)n < sz);
}

static void mkdir_p(const char *path) {
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            (void)mkdir(tmp, 0700);
            *p = '/';
        }
    }
    (void)mkdir(tmp, 0700);
}

/* ---- Test 3: path_matches_any() / prefix boundaries / symlinks ---- */
static void test_path_matches_any(const char *tmp) {
    /* Exact prefix and directory boundary */
    assert(pty_test_path_matches_one("/tmp/foo", "/tmp/foo", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foo/", "/tmp/foo", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foo/bin/bash", "/tmp/foo", 0, 0) == 1);

    /* Sibling prefix MUST NOT match */
    assert(pty_test_path_matches_one("/tmp/foobar", "/tmp/foo", 0, 0) == 0);
    assert(pty_test_path_matches_one("/tmp/foo2/bin/sh", "/tmp/foo", 0, 0) == 0);
    assert(pty_test_path_matches_one("/tmp/fo", "/tmp/foo", 0, 0) == 0);

    /* Trailing slash normalization */
    assert(pty_test_path_matches_one("/tmp/foo", "/tmp/foo///", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foo/bar", "/tmp/foo///", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foobar", "/tmp/foo///", 0, 0) == 0);

    /* Root "/" or relative prefix MUST NEVER match anything */
    assert(pty_test_path_matches_one("/tmp/foo", "/", 0, 0) == 0);
    assert(pty_test_path_matches_one("/tmp/foo", "///", 0, 0) == 0);
    assert(pty_test_path_matches_one("tmp/foo/bar", "tmp/foo", 0, 0) == 0);

    /* Colon boundary only allowed when allow_colon=1 && cmdline=1 (bind-mount args in /proc/pid/cmdline) */
    assert(pty_test_path_matches_one("/tmp/rt:/run/user/0", "/tmp/rt", 1, 1) == 1);
    assert(pty_test_path_matches_one("/tmp/rt:/run/user/0", "/tmp/rt", 0, 1) == 0);
    assert(pty_test_path_matches_one("/tmp/rt:/run/user/0", "/tmp/rt", 1, 0) == 0);

    /* " (deleted)" suffix only allowed for non-cmdline (/proc/pid/maps, /proc/pid/fd) */
    assert(pty_test_path_matches_one("/tmp/foo (deleted)", "/tmp/foo", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foo (deleted)", "/tmp/foo", 0, 1) == 0);
    assert(pty_test_path_matches_one("/tmp/foo (deleted)extra", "/tmp/foo", 0, 0) == 0);

    /* Symlink canonicalization via add_prefixes (matches both raw symlink path and realpath target) */
    char real_dir[PATH_MAX], link_dir[PATH_MAX], real_rt[PATH_MAX], probe[PATH_MAX];
    fmt_str(real_dir, sizeof(real_dir), tmp, "/real_inst");
    fmt_str(link_dir, sizeof(link_dir), tmp, "/link_inst");
    fmt_str(real_rt, sizeof(real_rt), tmp, "/rt_inst");
    mkdir_p(real_dir);
    mkdir_p(real_rt);
    unlink(link_dir);
    assert(symlink(real_dir, link_dir) == 0);

    fmt_str(probe, sizeof(probe), real_dir, "/usr/bin/sh");
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 0) == 1);
    fmt_str(probe, sizeof(probe), link_dir, "/usr/bin/sh");
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 1) == 1);
    fmt_str(probe, sizeof(probe), real_rt, ":/run/user/0");
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 1) == 1);
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 0) == 0);
    fmt_str(probe, sizeof(probe), real_dir, "_sibling/sh");
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 0) == 0);

    unlink(link_dir);
}

static int count_open_fds(void) {
    DIR *d = opendir("/proc/self/fd");
    assert(d != NULL);
    int n = 0;
    struct dirent *ent;
    while ((ent = readdir(d)) != NULL) {
        if (ent->d_name[0] >= '0' && ent->d_name[0] <= '9') n++;
    }
    closedir(d);
    return n;
}

static void send_unix_fds(int sock_fd, const void *data, size_t len, const int *fds, int nfds) {
    struct iovec iov = { .iov_base = (void *)data, .iov_len = len };
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    union {
        char buf[CMSG_SPACE(16 * sizeof(int))];
        struct cmsghdr align;
    } ctrl;
    if (nfds > 0) {
        memset(&ctrl, 0, sizeof(ctrl));
        msg.msg_control = ctrl.buf;
        msg.msg_controllen = CMSG_SPACE((size_t)nfds * sizeof(int));
        struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN((size_t)nfds * sizeof(int));
        memcpy(CMSG_DATA(cm), fds, (size_t)nfds * sizeof(int));
    }
    ssize_t w = sendmsg(sock_fd, &msg, 0);
    assert(w == (ssize_t)len);
}

/* ---- Test 5: recv_unix_fds() SCM_RIGHTS + MSG_CMSG_CLOEXEC + leak guards ---- */
static void test_recv_unix_fds(void) {
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);

    uint8_t buf[64];
    int rx_fds[16];
    int nfds = -1;

    /* Invalid arguments */
    errno = 0;
    assert(pty_test_recv_unix_fds(-1, buf, sizeof(buf), rx_fds, 16, &nfds) == -1 && errno == EINVAL && nfds == 0);
    errno = 0;
    assert(pty_test_recv_unix_fds(sv[1], NULL, 8, rx_fds, 16, &nfds) == -1 && errno == EINVAL && nfds == 0);
    errno = 0;
    assert(pty_test_recv_unix_fds(sv[1], buf, 0, rx_fds, 16, &nfds) == -1 && errno == EINVAL && nfds == 0);

    /* Plain payload without ancillary FDs */
    send_unix_fds(sv[0], "hello", 5, NULL, 0);
    ssize_t n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 16, &nfds);
    assert(n == 5 && memcmp(buf, "hello", 5) == 0 && nfds == 0);

    /* Single FD with MSG_CMSG_CLOEXEC verification */
    int p1[2];
    assert(pipe2(p1, O_CLOEXEC) == 0);
    assert(write(p1[1], "PDF!", 4) == 4);
    send_unix_fds(sv[0], "OPEN", 4, &p1[0], 1);
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 16, &nfds);
    assert(n == 4 && memcmp(buf, "OPEN", 4) == 0 && nfds == 1);
    assert(rx_fds[0] >= 0 && rx_fds[0] != p1[0]);
    int fl = fcntl(rx_fds[0], F_GETFD);
    assert(fl >= 0 && (fl & FD_CLOEXEC) != 0);
    char peek[8];
    assert(read(rx_fds[0], peek, 4) == 4 && memcmp(peek, "PDF!", 4) == 0);
    close(rx_fds[0]);
    close(p1[0]);
    close(p1[1]);

    /* Multi-FD transfer preserves order and sets FD_CLOEXEC on all */
    int pa[2], pb[2], pc[2];
    assert(pipe2(pa, O_CLOEXEC) == 0 && pipe2(pb, O_CLOEXEC) == 0 && pipe2(pc, O_CLOEXEC) == 0);
    assert(write(pa[1], "A", 1) == 1 && write(pb[1], "B", 1) == 1 && write(pc[1], "C", 1) == 1);
    int send3[3] = { pa[0], pb[0], pc[0] };
    send_unix_fds(sv[0], "3FD", 3, send3, 3);
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 16, &nfds);
    assert(n == 3 && memcmp(buf, "3FD", 3) == 0 && nfds == 3);
    const char expected[3] = { 'A', 'B', 'C' };
    for (int i = 0; i < 3; i++) {
        int f = fcntl(rx_fds[i], F_GETFD);
        assert(f >= 0 && (f & FD_CLOEXEC) != 0);
        char c = 0;
        assert(read(rx_fds[i], &c, 1) == 1 && c == expected[i]);
        close(rx_fds[i]);
    }
    close(pa[0]); close(pa[1]);
    close(pb[0]); close(pb[1]);
    close(pc[0]); close(pc[1]);

    /* Overflow (max_fds < received): returns -1/EMSGSIZE and leaks zero FDs */
    int fd_before = count_open_fds();
    assert(pipe2(pa, O_CLOEXEC) == 0 && pipe2(pb, O_CLOEXEC) == 0);
    int send2[2] = { pa[0], pb[0] };
    send_unix_fds(sv[0], "OV", 2, send2, 2);
    errno = 0;
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 1, &nfds);
    assert(n == -1 && errno == EMSGSIZE && nfds == 0);
    close(pa[0]); close(pa[1]);
    close(pb[0]); close(pb[1]);
    assert(count_open_fds() == fd_before);

    /* Discard mode (out_fds == NULL): closes stray FD and leaks zero FDs */
    assert(pipe2(pa, O_CLOEXEC) == 0);
    send_unix_fds(sv[0], "NOFD", 4, &pa[0], 1);
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), NULL, 0, &nfds);
    assert(n == 4 && memcmp(buf, "NOFD", 4) == 0 && nfds == 0);
    close(pa[0]); close(pa[1]);
    assert(count_open_fds() == fd_before);

    /* Clean EOF */
    assert(shutdown(sv[0], SHUT_WR) == 0);
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 16, &nfds);
    assert(n == 0 && nfds == 0);

    close(sv[0]);
    close(sv[1]);
}

/* ---- Test 6: format_exec_error() async-signal-safe execve errno formatting ---- */
static void test_format_exec_error(void) {
    char buf[128];
    char expect[128];

    size_t n = pty_test_format_exec_error(buf, sizeof(buf) - 1, ENOEXEC);
    buf[n] = '\0';
    snprintf(expect, sizeof(expect), "ptybridge: execve libjanux.so failed (errno=%d, ENOEXEC)\n", ENOEXEC);
    assert(strcmp(buf, expect) == 0);

    n = pty_test_format_exec_error(buf, sizeof(buf) - 1, ENOENT);
    buf[n] = '\0';
    snprintf(expect, sizeof(expect), "ptybridge: execve libjanux.so failed (errno=%d, ENOENT)\n", ENOENT);
    assert(strcmp(buf, expect) == 0);

    n = pty_test_format_exec_error(buf, sizeof(buf) - 1, EACCES);
    buf[n] = '\0';
    snprintf(expect, sizeof(expect), "ptybridge: execve libjanux.so failed (errno=%d, EACCES)\n", EACCES);
    assert(strcmp(buf, expect) == 0);

    n = pty_test_format_exec_error(buf, sizeof(buf) - 1, 999);
    buf[n] = '\0';
    assert(strcmp(buf, "ptybridge: execve libjanux.so failed (errno=999)\n") == 0);

    n = pty_test_format_exec_error(buf, sizeof(buf) - 1, 0);
    buf[n] = '\0';
    assert(strcmp(buf, "ptybridge: execve libjanux.so failed (errno=0)\n") == 0);

    /* Truncation & NULL/zero-cap safety */
    assert(pty_test_format_exec_error(NULL, 32, ENOEXEC) == 0);
    assert(pty_test_format_exec_error(buf, 0, ENOEXEC) == 0);
    memset(buf, 'Z', sizeof(buf));
    n = pty_test_format_exec_error(buf, 10, ENOEXEC);
    assert(n == 10 && memcmp(buf, "ptybridge:", 10) == 0 && buf[10] == 'Z');
}

/* ---- Test 7: is_valid_sysprop_key() validation ---- */
static void test_is_valid_sysprop_key(void) {
    assert(pty_test_is_valid_sysprop_key("persist.sys.fflag.override.settings_enable_monitor_phantom_procs") == 1);
    assert(pty_test_is_valid_sysprop_key("ro.build.version.oneui") == 1);
    assert(pty_test_is_valid_sysprop_key(NULL) == 0);
    assert(pty_test_is_valid_sysprop_key("") == 0);
    assert(pty_test_is_valid_sysprop_key("persist.sys.with space") == 0);
    assert(pty_test_is_valid_sysprop_key("persist.sys.\nline") == 0);
    assert(pty_test_is_valid_sysprop_key("persist.sys.\x7f" "del") == 0);

    char max_ok[257];
    memset(max_ok, 'a', 256);
    max_ok[256] = '\0';
    assert(pty_test_is_valid_sysprop_key(max_ok) == 1);

    char too_long[258];
    memset(too_long, 'a', 257);
    too_long[257] = '\0';
    assert(pty_test_is_valid_sysprop_key(too_long) == 0);
}

static int64_t monotonic_ms(void) {
    struct timespec ts;
    assert(clock_gettime(CLOCK_MONOTONIC, &ts) == 0);
    return (int64_t)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static int connect_seqpacket_path(const char *path) {
    int cfd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    assert(cfd >= 0);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    size_t len = strlen(path);
    int dfd = -1;
    socklen_t slen = 0;
    if (len < sizeof(un.sun_path)) {
        memcpy(un.sun_path, path, len + 1);
        slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + len + 1);
    } else {
        const char *slash = strrchr(path, '/');
        assert(slash != NULL && slash[1] != '\0');
        char dir[PATH_MAX];
        size_t dlen = (size_t)(slash - path);
        memcpy(dir, path, dlen);
        dir[dlen] = '\0';
        dfd = open(dir, O_PATH | O_DIRECTORY | O_CLOEXEC);
        assert(dfd >= 0);
        int pn = snprintf(un.sun_path, sizeof(un.sun_path), "/proc/self/fd/%d/%s", dfd, slash + 1);
        assert(pn > 0 && (size_t)pn < sizeof(un.sun_path));
        slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + (size_t)pn + 1);
    }
    int r = connect(cfd, (struct sockaddr *)&un, slen);
    if (dfd >= 0) close(dfd);
    assert(r == 0);
    return cfd;
}

/* ---- Test 8: Generic Unix SOCK_SEQPACKET + SCM_RIGHTS server helpers ---- */
static void test_unix_seqpacket_helpers(const char *tmp) {
    int fds_start = count_open_fds();

    /* Invalid paths rejected cleanly */
    assert(pty_test_listen_unix_seqpacket(NULL) == -EINVAL);
    assert(pty_test_listen_unix_seqpacket("") == -EINVAL);
    assert(pty_test_listen_unix_seqpacket("/tmp/trailing/") == -EINVAL);
    char missing_path[PATH_MAX];
    fmt_str(missing_path, sizeof(missing_path), tmp, "/no_such_dir/ctl");
    assert(pty_test_listen_unix_seqpacket(missing_path) == -ENOENT);

    /* Short path listen + stale file unlink + chmod 0600 + SOCK_SEQPACKET + FD_CLOEXEC */
    char short_sock[PATH_MAX];
    fmt_str(short_sock, sizeof(short_sock), tmp, "/seq_ctl");
    write_file_bytes(short_sock, "stale", 5);
    int lfd = pty_test_listen_unix_seqpacket(short_sock);
    assert(lfd >= 0);
    int lfl = fcntl(lfd, F_GETFD);
    assert(lfl >= 0 && (lfl & FD_CLOEXEC) != 0);
    int stype = 0;
    socklen_t stlen = sizeof(stype);
    assert(getsockopt(lfd, SOL_SOCKET, SO_TYPE, &stype, &stlen) == 0 && stype == SOCK_SEQPACKET);
    struct stat st;
    assert(lstat(short_sock, &st) == 0 && S_ISSOCK(st.st_mode) && (st.st_mode & 0777) == 0600);

    /* create_wake_pipe: non-blocking + CLOEXEC */
    int wake[2] = { -1, -1 };
    assert(pty_test_create_wake_pipe(NULL) == -EINVAL);
    assert(pty_test_create_wake_pipe(wake) == 0);
    assert(wake[0] >= 0 && wake[1] >= 0);
    assert((fcntl(wake[0], F_GETFD) & FD_CLOEXEC) != 0);
    assert((fcntl(wake[1], F_GETFD) & FD_CLOEXEC) != 0);
    assert((fcntl(wake[0], F_GETFL) & O_NONBLOCK) != 0);
    assert((fcntl(wake[1], F_GETFL) & O_NONBLOCK) != 0);

    /* accept_unix_client invalid listen fd */
    assert(pty_test_accept_unix_client(-1, wake[0]) == -1);

    /* accept_unix_client blocking wakeup via wake pipe from forked child */
    pid_t wp = fork();
    assert(wp >= 0);
    if (wp == 0) {
        usleep(30000);
        char b = 1;
        ssize_t w = write(wake[1], &b, 1);
        (void)w;
        _exit(0);
    }
    int64_t t0 = monotonic_ms();
    assert(pty_test_accept_unix_client(lfd, wake[0]) == -2);
    int64_t dt = monotonic_ms() - t0;
    assert(dt >= 15 && dt < 2000);
    int wst = 0;
    assert(waitpid(wp, &wst, 0) == wp && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);
    /* Drain wake byte so pipe is quiet again */
    char drain = 0;
    assert(read(wake[0], &drain, 1) == 1);

    /* accept_unix_client POLLHUP when wake write end closed */
    int wake2[2] = { -1, -1 };
    assert(pty_test_create_wake_pipe(wake2) == 0);
    close(wake2[1]);
    assert(pty_test_accept_unix_client(lfd, wake2[0]) == -2);
    close(wake2[0]);

    /* End-to-end connect, accept (SOCK_CLOEXEC), recv_unix_packet, send_unix_packet_with_fd */
    int cfd = connect_seqpacket_path(short_sock);
    int sfd = pty_test_accept_unix_client(lfd, wake[0]);
    assert(sfd >= 0);
    assert((fcntl(sfd, F_GETFD) & FD_CLOEXEC) != 0);

    /* Invalid arguments on recv_unix_packet & send_unix_packet_with_fd */
    uint8_t rbuf[64];
    assert(pty_test_recv_unix_packet(-1, rbuf, sizeof(rbuf), 100) == -1);
    assert(pty_test_recv_unix_packet(sfd, NULL, 16, 100) == -1);
    assert(pty_test_recv_unix_packet(sfd, rbuf, 0, 100) == -1);
    assert(pty_test_send_unix_packet_with_fd(-1, (const uint8_t *)"x", 1, -1, 100) == -EINVAL);
    assert(pty_test_send_unix_packet_with_fd(sfd, NULL, 1, -1, 100) == -EINVAL);
    assert(pty_test_send_unix_packet_with_fd(sfd, (const uint8_t *)"x", 0, -1, 100) == -EINVAL);

    /* Plain packet without FD */
    const uint8_t msg1[] = "REQ_USB_OPEN";
    assert(pty_test_send_unix_packet_with_fd(cfd, msg1, sizeof(msg1) - 1, -1, 500) == (int)(sizeof(msg1) - 1));
    int n = pty_test_recv_unix_packet(sfd, rbuf, sizeof(rbuf), 500);
    assert(n == (int)(sizeof(msg1) - 1) && memcmp(rbuf, msg1, (size_t)n) == 0);

    /* Truncation detection via MSG_TRUNC -> -2 */
    const uint8_t big_msg[] = "0123456789ABCDEF0123456789ABCDEF";
    assert(pty_test_send_unix_packet_with_fd(cfd, big_msg, sizeof(big_msg) - 1, -1, 500) == (int)(sizeof(big_msg) - 1));
    assert(pty_test_recv_unix_packet(sfd, rbuf, 16, 500) == -2);

    /* Timeout detection (timeoutMs=1 clamped to 100ms) -> -2 */
    t0 = monotonic_ms();
    assert(pty_test_recv_unix_packet(sfd, rbuf, sizeof(rbuf), 1) == -2);
    dt = monotonic_ms() - t0;
    assert(dt >= 80 && dt < 2000);

    /* SCM_RIGHTS FD passing from server to client */
    int pfd[2];
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    assert(write(pfd[1], "USB_FD_OK", 9) == 9);
    const uint8_t resp_hdr[] = "RESP_OK_WITH_FD!";
    assert(pty_test_send_unix_packet_with_fd(sfd, resp_hdr, sizeof(resp_hdr) - 1, pfd[0], 500) ==
           (int)(sizeof(resp_hdr) - 1));
    /* Sender's FD remains valid until sender closes it */
    assert(fcntl(pfd[0], F_GETFD) >= 0);

    int rx_fds[4] = { -1, -1, -1, -1 };
    int rx_nfds = 0;
    ssize_t rn = pty_test_recv_unix_fds(cfd, rbuf, sizeof(rbuf), rx_fds, 4, &rx_nfds);
    assert(rn == (ssize_t)(sizeof(resp_hdr) - 1) && memcmp(rbuf, resp_hdr, (size_t)rn) == 0);
    assert(rx_nfds == 1 && rx_fds[0] >= 0 && rx_fds[0] != pfd[0]);
    assert((fcntl(rx_fds[0], F_GETFD) & FD_CLOEXEC) != 0);
    char pdata[16] = {0};
    assert(read(rx_fds[0], pdata, 9) == 9 && memcmp(pdata, "USB_FD_OK", 9) == 0);
    close(rx_fds[0]);
    close(pfd[0]);
    close(pfd[1]);

    /* Clean EOF returns 0; send to closed peer fails with negative errno without SIGPIPE */
    close(cfd);
    assert(pty_test_recv_unix_packet(sfd, rbuf, sizeof(rbuf), 500) == 0);
    int sres = pty_test_send_unix_packet_with_fd(sfd, msg1, 4, -1, 500);
    assert(sres == -EPIPE || sres == -ECONNRESET);
    close(sfd);
    close(lfd);
    unlink(short_sock);

    /* Long path (>108 bytes) listen + chmod 0600 + connect + accept + packet exchange */
    char long_dir[PATH_MAX], long_sock[PATH_MAX];
    snprintf(long_dir, sizeof(long_dir),
             "%s/long_a_12345678901234567890/long_b_12345678901234567890/"
             "long_c_12345678901234567890/long_d_12345678901234567890", tmp);
    mkdir_p(long_dir);
    fmt_str(long_sock, sizeof(long_sock), long_dir, "/ctl");
    assert(strlen(long_sock) > sizeof(((struct sockaddr_un *)0)->sun_path));

    int llfd = pty_test_listen_unix_seqpacket(long_sock);
    assert(llfd >= 0);
    assert(lstat(long_sock, &st) == 0 && S_ISSOCK(st.st_mode) && (st.st_mode & 0777) == 0600);

    int lcfd = connect_seqpacket_path(long_sock);
    int lsfd = pty_test_accept_unix_client(llfd, wake[0]);
    assert(lsfd >= 0);
    assert(pty_test_send_unix_packet_with_fd(lcfd, (const uint8_t *)"LONG_OK", 7, -1, 500) == 7);
    n = pty_test_recv_unix_packet(lsfd, rbuf, sizeof(rbuf), 500);
    assert(n == 7 && memcmp(rbuf, "LONG_OK", 7) == 0);

    close(lcfd);
    close(lsfd);
    close(llfd);
    unlink(long_sock);
    /* Remove nested long_dir leaves best-effort */
    for (int i = 0; i < 4; i++) {
        (void)rmdir(long_dir);
        char *sl = strrchr(long_dir, '/');
        if (!sl) break;
        *sl = '\0';
    }

    close(wake[0]);
    close(wake[1]);
    assert(count_open_fds() == fds_start);
}

/* ---- Test 9: send_unix_packet_nowait() non-blocking EAGAIN + EPIPE without SIGPIPE ---- */
static void test_send_unix_packet_nowait(void) {
    int fds_start = count_open_fds();
    int sv[2] = { -1, -1 };
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) == 0);

    /* Invalid arguments */
    const uint8_t sample[] = "add@/devices/virtual/usb/1-2";
    assert(pty_test_send_unix_packet_nowait(-1, sample, sizeof(sample)) == -EINVAL);
    assert(pty_test_send_unix_packet_nowait(sv[0], NULL, sizeof(sample)) == -EINVAL);
    assert(pty_test_send_unix_packet_nowait(sv[0], sample, 0) == -EINVAL);

    /* Normal datagram delivery */
    assert(pty_test_send_unix_packet_nowait(sv[0], sample, sizeof(sample)) == (int)sizeof(sample));
    uint8_t rbuf[64] = {0};
    ssize_t rn = recv(sv[1], rbuf, sizeof(rbuf), MSG_DONTWAIT);
    assert(rn == (ssize_t)sizeof(sample) && memcmp(rbuf, sample, sizeof(sample)) == 0);

    /* Saturate socket buffer with unread packets: must return -EAGAIN/-EWOULDBLOCK immediately */
    int small_buf = 4096;
    (void)setsockopt(sv[0], SOL_SOCKET, SO_SNDBUF, &small_buf, sizeof(small_buf));
    (void)setsockopt(sv[1], SOL_SOCKET, SO_RCVBUF, &small_buf, sizeof(small_buf));
    uint8_t chunk[1024];
    memset(chunk, 'U', sizeof(chunk));
    int hit_eagain = 0;
    int64_t t0 = monotonic_ms();
    for (int i = 0; i < 4096; i++) {
        int r = pty_test_send_unix_packet_nowait(sv[0], chunk, sizeof(chunk));
        if (r == -EAGAIN || r == -EWOULDBLOCK) {
            hit_eagain = 1;
            break;
        }
        assert(r == (int)sizeof(chunk));
    }
    int64_t dt = monotonic_ms() - t0;
    assert(hit_eagain == 1 && dt < 1000);

    /* Peer close returns -EPIPE / -ECONNRESET cleanly without raising SIGPIPE */
    close(sv[1]);
    int perr = pty_test_send_unix_packet_nowait(sv[0], sample, sizeof(sample));
    assert(perr == -EPIPE || perr == -ECONNRESET);

    close(sv[0]);
    assert(count_open_fds() == fds_start);
}

/* ---- Test 10: recv_unix_packet_with_fd() FD receive, timeout, EOF, overflow & 65560B packet ---- */
static void test_recv_unix_packet_with_fd(const char *tmp) {
    int fds_start = count_open_fds();

    char sock_path[PATH_MAX];
    fmt_str(sock_path, sizeof(sock_path), tmp, "/vapi_ctl");
    int lfd = pty_test_listen_unix_seqpacket(sock_path);
    assert(lfd >= 0);

    int wake[2] = { -1, -1 };
    assert(pty_test_create_wake_pipe(wake) == 0);

    int cfd = connect_seqpacket_path(sock_path);
    int sfd = pty_test_accept_unix_client(lfd, wake[0]);
    assert(sfd >= 0);

    /* Invalid args always initialize *out_fd = -1 */
    uint8_t rbuf[64];
    int rx_fd = 999;
    assert(pty_test_recv_unix_packet_with_fd(-1, rbuf, sizeof(rbuf), &rx_fd, 100) == -1 && rx_fd == -1);
    rx_fd = 999;
    assert(pty_test_recv_unix_packet_with_fd(sfd, NULL, 16, &rx_fd, 100) == -1 && rx_fd == -1);
    rx_fd = 999;
    assert(pty_test_recv_unix_packet_with_fd(sfd, rbuf, 0, &rx_fd, 100) == -1 && rx_fd == -1);

    /* Packet without FD */
    const uint8_t plain[] = "API1_NO_FD_REQ";
    assert(pty_test_send_unix_packet_with_fd(cfd, plain, sizeof(plain) - 1, -1, 500) ==
           (int)(sizeof(plain) - 1));
    rx_fd = 777;
    int n = pty_test_recv_unix_packet_with_fd(sfd, rbuf, sizeof(rbuf), &rx_fd, 500);
    assert(n == (int)(sizeof(plain) - 1) && memcmp(rbuf, plain, (size_t)n) == 0);
    assert(rx_fd == -1);

    /* Packet with single FD + FD_CLOEXEC check */
    int p1[2] = { -1, -1 };
    assert(pipe2(p1, O_CLOEXEC) == 0);
    assert(write(p1[1], "SHARE_PAYLOAD", 13) == 13);
    const uint8_t with_fd_msg[] = "API1_WITH_FD";
    assert(pty_test_send_unix_packet_with_fd(cfd, with_fd_msg, sizeof(with_fd_msg) - 1, p1[0], 500) ==
           (int)(sizeof(with_fd_msg) - 1));
    rx_fd = -1;
    n = pty_test_recv_unix_packet_with_fd(sfd, rbuf, sizeof(rbuf), &rx_fd, 500);
    assert(n == (int)(sizeof(with_fd_msg) - 1) && memcmp(rbuf, with_fd_msg, (size_t)n) == 0);
    assert(rx_fd >= 0 && rx_fd != p1[0]);
    int fl = fcntl(rx_fd, F_GETFD);
    assert(fl >= 0 && (fl & FD_CLOEXEC) != 0);
    char peek[16] = {0};
    assert(read(rx_fd, peek, 13) == 13 && memcmp(peek, "SHARE_PAYLOAD", 13) == 0);
    close(rx_fd);
    close(p1[0]);
    close(p1[1]);

    /* Overflow extra FDs (>1 FD sent): keeps first FD, unconditionally closes extras (0 FD leak) */
    int fd_before_ov = count_open_fds();
    int pa[2] = { -1, -1 }, pb[2] = { -1, -1 }, pc[2] = { -1, -1 };
    assert(pipe2(pa, O_CLOEXEC) == 0 && pipe2(pb, O_CLOEXEC) == 0 && pipe2(pc, O_CLOEXEC) == 0);
    assert(write(pa[1], "FIRST", 5) == 5 && write(pb[1], "SECOND", 6) == 6 && write(pc[1], "THIRD", 5) == 5);
    int send3[3] = { pa[0], pb[0], pc[0] };
    send_unix_fds(cfd, "MULTI3", 6, send3, 3);
    rx_fd = -1;
    n = pty_test_recv_unix_packet_with_fd(sfd, rbuf, sizeof(rbuf), &rx_fd, 500);
    assert(n == 6 && memcmp(rbuf, "MULTI3", 6) == 0);
    assert(rx_fd >= 0 && (fcntl(rx_fd, F_GETFD) & FD_CLOEXEC) != 0);
    memset(peek, 0, sizeof(peek));
    assert(read(rx_fd, peek, 5) == 5 && memcmp(peek, "FIRST", 5) == 0);
    close(rx_fd);
    close(pa[0]); close(pa[1]);
    close(pb[0]); close(pb[1]);
    close(pc[0]); close(pc[1]);
    assert(count_open_fds() == fd_before_ov);

    /* Discard mode (out_fd == NULL): closes all received FDs (0 FD leak) */
    assert(pipe2(pa, O_CLOEXEC) == 0 && pipe2(pb, O_CLOEXEC) == 0);
    int send2[2] = { pa[0], pb[0] };
    send_unix_fds(cfd, "DROPFD", 6, send2, 2);
    n = pty_test_recv_unix_packet_with_fd(sfd, rbuf, sizeof(rbuf), NULL, 500);
    assert(n == 6 && memcmp(rbuf, "DROPFD", 6) == 0);
    close(pa[0]); close(pa[1]);
    close(pb[0]); close(pb[1]);
    assert(count_open_fds() == fd_before_ov);

    /* Truncation (MSG_TRUNC) with attached FD: returns -1, closes FD, sets *out_fd = -1 (0 FD leak) */
    assert(pipe2(pa, O_CLOEXEC) == 0);
    const uint8_t trunc_msg[] = "0123456789ABCDEF0123456789ABCDEF";
    assert(pty_test_send_unix_packet_with_fd(cfd, trunc_msg, sizeof(trunc_msg) - 1, pa[0], 500) ==
           (int)(sizeof(trunc_msg) - 1));
    rx_fd = 123;
    assert(pty_test_recv_unix_packet_with_fd(sfd, rbuf, 16, &rx_fd, 500) == -1 && rx_fd == -1);
    close(pa[0]); close(pa[1]);
    assert(count_open_fds() == fd_before_ov);

    /* Timeout returns -2 and initializes *out_fd = -1 */
    rx_fd = 456;
    int64_t t0 = monotonic_ms();
    assert(pty_test_recv_unix_packet_with_fd(sfd, rbuf, sizeof(rbuf), &rx_fd, 120) == -2 && rx_fd == -1);
    int64_t dt = monotonic_ms() - t0;
    assert(dt >= 90 && dt < 2000);

    /* Max VAPI packet transfer: 24 + 65536 = 65560 bytes + SCM_RIGHTS FD */
    const size_t max_vapi_len = 24U + 65536U;
    uint8_t *big_tx = (uint8_t *)malloc(max_vapi_len);
    uint8_t *big_rx = (uint8_t *)malloc(max_vapi_len);
    assert(big_tx != NULL && big_rx != NULL);
    for (size_t i = 0; i < max_vapi_len; i++) {
        big_tx[i] = (uint8_t)((i * 31U + 7U) & 0xFFU);
    }
    assert(pipe2(pa, O_CLOEXEC) == 0);
    assert(write(pa[1], "BIG65K", 6) == 6);
    assert(pty_test_send_unix_packet_with_fd(cfd, big_tx, max_vapi_len, pa[0], 2000) ==
           (int)max_vapi_len);
    rx_fd = -1;
    n = pty_test_recv_unix_packet_with_fd(sfd, big_rx, max_vapi_len, &rx_fd, 2000);
    assert(n == (int)max_vapi_len && memcmp(big_rx, big_tx, max_vapi_len) == 0);
    assert(rx_fd >= 0 && (fcntl(rx_fd, F_GETFD) & FD_CLOEXEC) != 0);
    memset(peek, 0, sizeof(peek));
    assert(read(rx_fd, peek, 6) == 6 && memcmp(peek, "BIG65K", 6) == 0);
    close(rx_fd);
    close(pa[0]); close(pa[1]);
    free(big_tx);
    free(big_rx);
    assert(count_open_fds() == fd_before_ov);

    /* EOF returns 0 and initializes *out_fd = -1 */
    close(cfd);
    rx_fd = 321;
    assert(pty_test_recv_unix_packet_with_fd(sfd, rbuf, sizeof(rbuf), &rx_fd, 500) == 0 && rx_fd == -1);

    close(sfd);
    close(lfd);
    unlink(sock_path);
    close(wake[0]);
    close(wake[1]);
    assert(count_open_fds() == fds_start);
}

int main(void) {
    char tmpl[] = "/tmp/oronix_ptybridge_test_XXXXXX";
    char *tmp = mkdtemp(tmpl);
    assert(tmp != NULL);

    printf("Running ptybridge_test...\n");
    test_path_matches_any(tmp);
    g_tests_passed++;
    printf("  PASS: test_path_matches_any\n");

    test_recv_unix_fds();
    g_tests_passed++;
    printf("  PASS: test_recv_unix_fds\n");

    test_format_exec_error();
    g_tests_passed++;
    printf("  PASS: test_format_exec_error\n");

    test_is_valid_sysprop_key();
    g_tests_passed++;
    printf("  PASS: test_is_valid_sysprop_key\n");

    test_unix_seqpacket_helpers(tmp);
    g_tests_passed++;
    printf("  PASS: test_unix_seqpacket_helpers\n");

    test_send_unix_packet_nowait();
    g_tests_passed++;
    printf("  PASS: test_send_unix_packet_nowait\n");

    test_recv_unix_packet_with_fd(tmp);
    g_tests_passed++;
    printf("  PASS: test_recv_unix_packet_with_fd\n");

    /* Best-effort cleanup of temp dirs */
    char cmd[PATH_MAX + 32];
    snprintf(cmd, sizeof(cmd), "%s/real_inst", tmp);
    (void)rmdir(cmd);
    snprintf(cmd, sizeof(cmd), "%s/rt_inst", tmp);
    (void)rmdir(cmd);
    (void)rmdir(tmp);

    printf("ptybridge_test: %d/%d tests passed.\n", g_tests_passed, g_tests_passed);
    return 0;
}
