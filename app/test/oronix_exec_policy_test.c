#if defined(DUMMY_ZINK_DSO)

static int g_zink_ctor_val = 0;

__attribute__((constructor))
static void dummy_zink_init(void) {
    g_zink_ctor_val = 0x5A1C;
}

int jx_dummy_zink_get_ctor(void) {
    return g_zink_ctor_val;
}

int jx_dummy_preload_first(void) {
    return 2;
}

#elif defined(DUMMY_OTHER_DSO)

static int g_other_ctor_val = 0;

__attribute__((constructor))
static void dummy_other_init(void) {
    g_other_ctor_val = 0x07AE;
}

int jx_dummy_other_get_ctor(void) {
    return g_other_ctor_val;
}

int jx_dummy_preload_first(void) {
    return 1;
}

#elif defined(STATIC_ENV_PROBE)

#include <stddef.h>
#include <stdint.h>
#if defined(__x86_64__)
#include <asm/unistd_64.h>
#elif defined(__aarch64__)
#include <asm/unistd.h>
#else
#error "Unsupported architecture"
#endif

static inline long p_sc1(long nr, long a1) {
#if defined(__x86_64__)
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1) : "rcx", "r11", "memory");
    return ret;
#elif defined(__aarch64__)
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8) : "memory");
    return x0;
#endif
}

static inline long p_sc3(long nr, long a1, long a2, long a3) {
#if defined(__x86_64__)
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1), "S"(a2), "d"(a3) : "rcx", "r11", "memory");
    return ret;
#elif defined(__aarch64__)
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
    return x0;
#endif
}

static void p_write_str(const char *s) {
    size_t n = 0;
    while (s[n]) n++;
    if (p_sc3(__NR_write, 1, (long)s, (long)n) != (long)n) (void)p_sc1(__NR_exit_group, 1);
}

static int p_starts_with_ld_preload(const char *s) {
    static const char k_pfx[] = "LD_PRELOAD=";
    for (size_t i = 0; i < sizeof(k_pfx) - 1; i++) {
        if (s[i] != k_pfx[i]) return 0;
    }
    return 1;
}

void static_probe_main(unsigned long *sp) __attribute__((used));
void static_probe_main(unsigned long *sp) {
    unsigned long argc = sp[0];
    char **envp = (char **)(sp + 1 + argc + 1);
    int found = 0;
    for (unsigned long i = 0; envp[i]; i++) {
        if (p_starts_with_ld_preload(envp[i])) {
            if (!found) p_write_str("LD_PRELOAD=");
            else p_write_str(";");
            p_write_str(envp[i] + 11);
            found = 1;
        }
    }
    if (!found) {
        p_write_str("LD_PRELOAD=<unset>");
    }
    p_write_str("\n");
    (void)p_sc1(__NR_exit_group, 0);
    __builtin_unreachable();
}

#if defined(__x86_64__)
__asm__(
    ".text\n"
    ".globl _start\n"
    ".type _start, @function\n"
    "_start:\n"
    "  mov %rsp, %rdi\n"
    "  and $-16, %rsp\n"
    "  call static_probe_main\n"
    "  ud2\n"
);
#elif defined(__aarch64__)
__asm__(
    ".text\n"
    ".globl _start\n"
    ".type _start, @function\n"
    "_start:\n"
    "  mov x0, sp\n"
    "  and sp, x0, #-16\n"
    "  bl static_probe_main\n"
    "  brk #0\n"
);
#endif

#else /* main test binary */

#define _GNU_SOURCE
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#define CHECK(cond) do { \
    if (!(cond)) { \
        fprintf(stderr, "%s:%d: %s failed (errno=%d)\n", __FILE__, __LINE__, #cond, errno); \
        exit(1); \
    } \
} while (0)

extern __attribute__((weak)) int jx_dummy_zink_get_ctor(void);
extern __attribute__((weak)) int jx_dummy_other_get_ctor(void);
extern __attribute__((weak)) int jx_dummy_preload_first(void);

static void write_synth_foreign_elf(const char *path, uint8_t elf_class, uint16_t e_machine) {
    unsigned char b[64];
    memset(b, 0, sizeof(b));
    b[0] = 0x7f; b[1] = 'E'; b[2] = 'L'; b[3] = 'F';
    b[4] = elf_class; /* 1=ELFCLASS32, 2=ELFCLASS64 */
    b[5] = 1;         /* ELFDATA2LSB */
    b[6] = 1;         /* EV_CURRENT */
    uint16_t e_type = 2; /* ET_EXEC */
    uint32_t e_ver = 1;
    uint16_t e_ehsize = (elf_class == 1) ? 52 : 64;
    memcpy(b + 16, &e_type, 2);
    memcpy(b + 18, &e_machine, 2);
    memcpy(b + 20, &e_ver, 4);
    memcpy(b + (elf_class == 1 ? 40 : 52), &e_ehsize, 2);
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0755);
    CHECK(fd >= 0 && write(fd, b, e_ehsize) == (ssize_t)e_ehsize);
    close(fd);
}

static int run_zink_child(void) {
    int found = 0;
    printf("PRELOAD=");
    for (char **ep = environ; *ep; ep++) {
        if (strncmp(*ep, "LD_PRELOAD=", 11) != 0) continue;
        printf("%s%s", found ? ";" : "", *ep + 11);
        found = 1;
    }
    if (!found) printf("<unset>");
    printf("|ZINK=0x%x|OTHER=0x%x|FIRST=%d\n",
           jx_dummy_zink_get_ctor ? jx_dummy_zink_get_ctor() : 0,
           jx_dummy_other_get_ctor ? jx_dummy_other_get_ctor() : 0,
           jx_dummy_preload_first ? jx_dummy_preload_first() : 0);
    return 0;
}

static void read_output(int fd, char *buf, size_t size) {
    size_t pos = 0;
    for (;;) {
        CHECK(pos < size - 1);
        ssize_t n = read(fd, buf + pos, size - 1 - pos);
        if (n < 0 && errno == EINTR) continue;
        CHECK(n >= 0);
        if (!n) break;
        pos += (size_t)n;
    }
    buf[pos] = '\0';
    close(fd);
}

/* Verify both the environment and actual DSO constructors, with no loader warnings. */
static void assert_exec_eq(const char *label, char *const argv[], char *const envp[], const char *want) {
    int p_out[2], p_err[2];
    CHECK(pipe(p_out) == 0 && pipe(p_err) == 0);
    pid_t pid = fork();
    CHECK(pid >= 0);
    if (pid == 0) {
        close(p_out[0]);
        close(p_err[0]);
        CHECK(dup2(p_out[1], STDOUT_FILENO) >= 0 && dup2(p_err[1], STDERR_FILENO) >= 0);
        close(p_out[1]);
        close(p_err[1]);
        execve(argv[0], argv, envp);
        _exit(127);
    }
    close(p_out[1]);
    close(p_err[1]);
    char out[1024], err[512];
    read_output(p_out[0], out, sizeof(out));
    read_output(p_err[0], err, sizeof(err));
    int st;
    CHECK(waitpid(pid, &st, 0) == pid);
    size_t n = strlen(out);
    if (n && out[n - 1] == '\n') out[n - 1] = '\0';
    if (!WIFEXITED(st) || WEXITSTATUS(st) != 0 || err[0] || strcmp(out, want) != 0) {
        fprintf(stderr, "%s: want '%s', got '%s' (status=%#x stderr='%s')\n", label, want, out, st, err);
        exit(1);
    }
}

static int run_zink_preload_tests(const char *single_expect) {
    char *child[] = { "/bin/policy", "--zink-child", NULL };
    char *wayland = "WAYLAND_DISPLAY=wayland-0";
    char *zink = "MESA_LOADER_DRIVER_OVERRIDE=zink";
    char *hw = "VK_DRIVER_FILES=/gpu/freedreno_icd.json";
    char *lvp = "VK_DRIVER_FILES=/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json";
    char *legacy_hw = "VK_ICD_FILENAMES=/gpu/freedreno_icd.json";
    char *gpu_env[] = { wayland, zink, NULL };
    char want_zink_only[] =
        "PRELOAD=/run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x0|FIRST=2";
    const char *want_other_then_zink =
        "PRELOAD=/run/user/0/libother_dummy.so:/run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x7ae|FIRST=1";
    char want_unset[] =
        "PRELOAD=<unset>|ZINK=0x0|OTHER=0x0|FIRST=0";

    if (single_expect) {
        assert_exec_eq("nested-single", child, gpu_env, single_expect);
        puts("ZINK_PRELOAD_SINGLE_OK");
        return 0;
    }

    const struct {
        const char *label;
        const char *want;
        char *env[5];
    } cases[] = {
        { "A-zink-stripped", want_zink_only,
          { wayland, zink, NULL } },
        { "B1-vk-driver-files", want_zink_only,
          { wayland, "VK_DRIVER_FILES=/some/icd.json", NULL } },
        { "B2-vk-driver-unset-falls-back", want_zink_only,
          { wayland, legacy_hw, NULL } },
        { "B3-vk-lvp-only", want_unset,
          { wayland, lvp, NULL } },
        { "B4-vk-swrast-colon", want_unset,
          { wayland,
            "VK_ICD_FILENAMES=/run/opengl-driver/share/vulkan/icd.d/LVP_icd.json:/usr/share/vulkan/icd.d/swrast_icd.json", NULL } },
        { "B5-vk-mixed-hw-lvp", want_zink_only,
          { wayland,
            "VK_DRIVER_FILES=/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json:/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json", NULL } },
        { "B6-vk-lvp-overrides-legacy-hw", want_unset,
          { wayland, lvp, legacy_hw, NULL } },
        { "B7-vk-empty-overrides-legacy-hw", want_unset,
          { wayland, "VK_DRIVER_FILES=", legacy_hw, NULL } },
        { "B8-vk-hw-overrides-legacy-lvp", want_zink_only,
          { wayland, "VK_ICD_FILENAMES=/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json", hw, NULL } },
        { "B9-vk-repeated-driver-empty-first", want_unset,
          { wayland, "VK_DRIVER_FILES=", hw, NULL } },
        { "C-empty-preload", want_zink_only,
          { wayland, zink, "LD_PRELOAD=", NULL } },
        { "D-append-order", want_other_then_zink,
          { wayland, zink, "LD_PRELOAD=/run/user/0/libother_dummy.so", NULL } },
        { "E1-already-exact", want_zink_only,
          { wayland, zink, "LD_PRELOAD=/run/user/0/libzinkkopper.so", NULL } },
        { "E2-already-colon", want_other_then_zink,
          { wayland, zink, "LD_PRELOAD=/run/user/0/libother_dummy.so:/run/user/0/libzinkkopper.so", NULL } },
        { "E3-already-space",
          "PRELOAD=/run/user/0/libother_dummy.so /run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x7ae|FIRST=1",
          { wayland, zink, "LD_PRELOAD=/run/user/0/libother_dummy.so /run/user/0/libzinkkopper.so", NULL } },
        { "E4-repeated-ld-preload",
          "PRELOAD=/run/user/0/libzinkkopper.so;/run/user/0/libother_dummy.so:/run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x7ae|FIRST=1",
          { wayland, zink, "LD_PRELOAD=/run/user/0/libzinkkopper.so",
            "LD_PRELOAD=/run/user/0/libother_dummy.so", NULL } },
        { "F1-disable-hatch", want_unset,
          { wayland, zink, "VK_DRIVER_FILES=/some/icd.json", "ORONIX_DISABLE_ZINK_SHIM=1", NULL } },
        { "F2-disable-preserves-other",
          "PRELOAD=/run/user/0/libother_dummy.so|ZINK=0x0|OTHER=0x7ae|FIRST=1",
          { wayland, zink, "LD_PRELOAD=/run/user/0/libother_dummy.so", "ORONIX_DISABLE_ZINK_SHIM=1", NULL } },
        { "G1-no-wayland", want_unset,
          { zink, "VK_DRIVER_FILES=/some/icd.json", NULL } },
        { "G2-empty-wayland", want_unset,
          { "WAYLAND_DISPLAY=", zink, NULL } },
        { "G3-swrast-no-vk", want_unset,
          { wayland, "MESA_LOADER_DRIVER_OVERRIDE=swrast", NULL } },
        { "G4-empty-vk", want_unset,
          { wayland, "VK_DRIVER_FILES=", "VK_ICD_FILENAMES=", NULL } },
        { "G5-repeated-wayland-empty-first", want_unset,
          { "WAYLAND_DISPLAY=", wayland, zink, NULL } },
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
        assert_exec_eq(cases[i].label, child, cases[i].env, cases[i].want);
    }

    /* Pass the grandchild's ICD and expected preload to the child. */
    char *to_lvp[] = { child[0], child[1], lvp, want_unset, NULL };
    char *to_hw[] = { child[0], child[1], hw, want_zink_only, NULL };
    assert_exec_eq("K1-hw-to-lvp", to_lvp, (char *[]){ wayland, zink, hw, NULL }, want_zink_only);
    assert_exec_eq("K2-lvp-to-hw", to_hw, (char *[]){ wayland, lvp, NULL }, want_unset);

    char *static_probe[] = { "/bin/static_env_probe", NULL };
    char *musl[] = { "/bin/policy_musl", "--zink-child", NULL };
    assert_exec_eq("I-static-elf", static_probe, gpu_env, "LD_PRELOAD=<unset>");
    assert_exec_eq("J-musl-interp", musl, gpu_env, want_unset);

    const char *shim = "/run/user/0/libzinkkopper.so";
    const char *backup = "/run/user/0/libzinkkopper.so.bak";
    CHECK(rename(shim, backup) == 0);
    assert_exec_eq("H1-absent-shim", child, gpu_env, want_unset);
    CHECK(mkdir(shim, 0755) == 0);
    assert_exec_eq("H2-dir-shim", child, gpu_env, want_unset);
    CHECK(rmdir(shim) == 0);
    CHECK(rename(backup, shim) == 0);
    puts("ZINK_PRELOAD_OK");
    return 0;
}

int main(int argc, char **argv) {
    CHECK(argc >= 2);
    if (strcmp(argv[1], "--emit-foreign") == 0) {
        CHECK(argc == 4);
        write_synth_foreign_elf(argv[2], ELFCLASS32, EM_386);
        write_synth_foreign_elf(argv[3], ELFCLASS64, EM_X86_64);
        return 0;
    }
    if (strcmp(argv[1], "--exec-foreign") == 0) {
        CHECK(argc >= 3);
        errno = 0;
        CHECK(execv(argv[2], argv + 2) == -1 && errno == ENOEXEC);
        puts("ENOEXEC_OK");
        return 0;
    }
    if (strcmp(argv[1], "--zink-child") == 0) {
        CHECK(argc == 2 || argc == 4);
        if (argc == 4) {
            char *grandchild[] = { argv[0], argv[1], NULL };
            char *env[] = { "WAYLAND_DISPLAY=wayland-0", argv[2], NULL };
            assert_exec_eq("zink-grandchild", grandchild, env, argv[3]);
        }
        return run_zink_child();
    }
    if (strcmp(argv[1], "--zink-preload") == 0) {
        return run_zink_preload_tests(argc >= 3 ? argv[2] : NULL);
    }

    int echo = strcmp(argv[0], "/bin/echo") == 0;
    int print_args = 0;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--print-args") == 0) print_args = 1;
    }
    CHECK(echo || print_args);
    for (int i = 1; i < argc; i++) {
        if (i > 1) putchar(echo ? ' ' : '|');
        fputs(argv[i], stdout);
    }
    putchar('\n');
    return 0;
}

#endif /* main test binary */
