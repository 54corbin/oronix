/* Included through jx_exec_policy.h in the Oronix build of Janux. */

static int has_entry_nofollow(int dfd, const char *name) {
    struct stat st;
    return sc4(__NR_newfstatat, dfd, (long)name, (long)&st, AT_SYMLINK_NOFOLLOW) == 0;
}

/* Match AppCatalog's Chromium/Electron directory markers so terminal/wrapper launches need no whitelist. */
static const char *jx_policy_extra_argv1(const char *host_path, int argc, const char *const *argv,
                                         int envc, const char *const *envp) {
    int enabled = 0;
    for (int i = 0; i < envc; i++) {
        if (c_strcmp(envp[i], "ORONIX_NO_SANDBOX=1") == 0) enabled = 1;
        else if (c_strncmp(envp[i], "ELECTRON_RUN_AS_NODE=", 21) == 0 &&
                 envp[i][21] != '\0' && c_strcmp(envp[i] + 21, "0") != 0) return NULL;
    }
    if (!enabled) return NULL;

    size_t slash = c_strlen(host_path);
    while (slash > 0 && host_path[slash - 1] != '/') slash--;
    const char *base = host_path + slash;
    if (c_strcmp(base, "chrome-sandbox") == 0 || ends_with(base, "crashpad_handler")) return NULL;

    for (int i = 1; i < argc; i++) {
        if (c_strcmp(argv[i], "--") == 0) break;
        if (c_strcmp(argv[i], "--no-sandbox") == 0 || c_strncmp(argv[i], "--type=", 7) == 0) return NULL;
    }

    char dir[PATH_MAX_LEN];
    if (slash >= sizeof(dir)) return NULL;
    memcpy(dir, host_path, slash);
    dir[slash] = '\0';
    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)(slash ? dir : "/"), O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (dfd < 0) return NULL;

    int hit = has_entry_nofollow(dfd, "icudtl.dat")
        && has_entry_nofollow(dfd, "resources.pak")
        && has_entry_nofollow(dfd, "chrome_100_percent.pak")
        && !has_entry_nofollow(dfd, "libcef.so");
    sc1(__NR_close, dfd);
    return hit ? "--no-sandbox" : NULL;
}

static int is_glibc_interp(const char *interp) {
    if (!interp || !interp[0]) return 0;
    const char *base = interp;
    for (const char *p = interp; *p; p++) {
        if (*p == '/') base = p + 1;
    }
    static const char k_ld_linux[] = "ld-linux";
    return c_strncmp(base, k_ld_linux, sizeof(k_ld_linux) - 1) == 0;
}

static int vk_icd_ci_prefix(const char *s, size_t len, const char *pfx) {
    for (size_t i = 0; pfx[i]; i++) {
        if (i >= len) return 0;
        unsigned char a = (unsigned char)s[i];
        unsigned char b = (unsigned char)pfx[i];
        if (a >= 'A' && a <= 'Z') a = (unsigned char)(a - 'A' + 'a');
        if (a != b) return 0;
    }
    return 1;
}

/* True when VK_DRIVER_FILES / VK_ICD_FILENAMES contains at least one non-software ICD entry
 * (ignoring Mesa software Lavapipe / swrast JSONs so libzinkkopper.so is never preloaded for CPU Vulkan). */
static int is_hw_vk_icd_env(const char *val) {
    if (!val || val[0] == '\0') return 0;
    const char *p = val;
    while (*p) {
        const char *seg = p;
        while (*p && *p != ':') p++;
        size_t slen = (size_t)(p - seg);
        if (slen > 0) {
            const char *base = seg;
            for (size_t i = 0; i < slen; i++) {
                if (seg[i] == '/') base = seg + i + 1;
            }
            size_t blen = (size_t)((seg + slen) - base);
            if (!vk_icd_ci_prefix(base, blen, "lvp_") &&
                !vk_icd_ci_prefix(base, blen, "lvp.") &&
                !vk_icd_ci_prefix(base, blen, "swrast")) {
                return 1;
            }
        }
        if (*p == ':') p++;
    }
    return 0;
}

/* Restore LD_PRELOAD=/run/user/0/libzinkkopper.so for glibc dynamic ELFs when stripped by
 * parent runtimes (e.g. VS Code removeDangerousEnvVariables()) while Wayland + GPU env is active. */
static const char *jx_policy_ensure_preload(const char *interp, int envc, const char *const *envp) {
    if (!is_glibc_interp(interp)) return NULL;

    static const char k_disable[]         = "ORONIX_DISABLE_ZINK_SHIM=1";
    static const char k_wayland_display[] = "WAYLAND_DISPLAY=";
    static const char k_mesa_override[]   = "MESA_LOADER_DRIVER_OVERRIDE=";
    static const char k_zink[]            = "zink";
    static const char k_vk_driver_files[] = "VK_DRIVER_FILES=";
    static const char k_vk_icd_files[]    = "VK_ICD_FILENAMES=";

    const size_t wl_len   = sizeof(k_wayland_display) - 1;
    const size_t mesa_len = sizeof(k_mesa_override) - 1;
    const size_t vkdf_len = sizeof(k_vk_driver_files) - 1;
    const size_t vki_len  = sizeof(k_vk_icd_files) - 1;

    const char *wayland_display = NULL;
    const char *mesa_override = NULL;
    const char *vk_driver_files = NULL;
    const char *vk_icd_files = NULL;

    for (int i = 0; i < envc; i++) {
        const char *e = envp[i];
        if (c_strcmp(e, k_disable) == 0) return NULL;
        if (!wayland_display && c_strncmp(e, k_wayland_display, wl_len) == 0) {
            wayland_display = e + wl_len;
        } else if (!mesa_override && c_strncmp(e, k_mesa_override, mesa_len) == 0) {
            mesa_override = e + mesa_len;
        } else if (!vk_driver_files && c_strncmp(e, k_vk_driver_files, vkdf_len) == 0) {
            vk_driver_files = e + vkdf_len;
        } else if (!vk_icd_files && c_strncmp(e, k_vk_icd_files, vki_len) == 0) {
            vk_icd_files = e + vki_len;
        }
    }

    if (!wayland_display || wayland_display[0] == '\0') return NULL;

    /* The Vulkan loader falls back only when VK_DRIVER_FILES is absent. */
    const char *effective_vk_icd = vk_driver_files ? vk_driver_files : vk_icd_files;
    int has_gpu_env =
        (mesa_override && c_strcmp(mesa_override, k_zink) == 0) ||
        is_hw_vk_icd_env(effective_vk_icd);
    return has_gpu_env ? "/run/user/0/libzinkkopper.so" : NULL;
}
