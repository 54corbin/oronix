#ifndef JANUX_EXEC_POLICY_H
#define JANUX_EXEC_POLICY_H

/* Policies see only the staged strings. The loader owns all argv/envp edits. */
#ifdef JANUX_EXEC_POLICY_INC
#include JANUX_EXEC_POLICY_INC
#else
static inline const char *jx_policy_extra_argv1(const char *host_path, int argc, const char *const *argv,
                                                int envc, const char *const *envp) {
    (void)host_path; (void)argc; (void)argv; (void)envc; (void)envp;
    return NULL;
}

static inline const char *jx_policy_ensure_preload(const char *interp, int envc, const char *const *envp) {
    (void)interp; (void)envc; (void)envp;
    return NULL;
}
#endif

#endif /* JANUX_EXEC_POLICY_H */
