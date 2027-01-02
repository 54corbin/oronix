<!-- owns: janux/, app/jni/pty/, app/jni/janux/ -->
<!-- tests: make test-janux && make test-jni && make test-ptybridge-jni -->

# Janux Runtime & PTY Bridge

## Execution boundary

`GuestProcessLauncher` takes a `GuestLaunchSpec` for each PTY or pipe launch. The spec validates the rootfs, username and any required shell, derives the home path and parses the first 128 bind slots once. Null and empty slots count toward the limit.

`GuestProcess` takes the PID and descriptor for every PTY or pipe before the launcher returns, including direct daemons and portal helpers. Its waiter observes exit with `waitid(WNOWAIT)`, waits for any in-flight group signals, then reaps once. The wake pipe interrupts blocked I/O even if a descendant keeps a descriptor open. Supervisors own readiness, restart and socket policy. Each reader releases its stream independently of child exit.

`GuestLaunchSpec.forDirect` needs no shell. `GuestProcessLauncher.spawnDirectPipe` runs the D-Bus, Xwayland and virtual TTY daemons without login scripts or probes. `JanuxArgvBuilder.buildDirect` appends the guest argv verbatim after the rootfs. Shell launches use the same builder with `-l` or `-lc`.

`GuestEnvBuilder.buildMinimalEnv` inherits nothing from the host. It supplies the base guest environment, `XDG_RUNTIME_DIR` for a usable runtime bind and only the requested path prefix and extra variables. Standalone maintenance commands use this same minimal environment with a login shell (`forStandalone`). Keep daemon inputs separate from the session’s D-Bus activation snapshot.

`SessionResourceStack` uses `GuestConfigLogic.BindEntry` for reservation, merging and lookup. Session binds require an explicit host path. Reserve the first user runtime bind, including read-only overrides, before merging. Keep the first effective `/run/user/0/wayland-0` bind after the merge limit. Drop later duplicate runtime binds in `preparedBinds` so static and `--ro-root` mounts agree.

For raw Janux `-b` arguments, relative explicit runtime host paths resolve to absolute paths before the 4064-byte UTF-8 check, probes and `--state-dir`. A bare, read-only or oversized first match disables probes and omits `--state-dir`.

`JanuxArgvBuilder` emits `--state-dir <runtimeHostDir>/.sysv` only when `runtimeHostDir` is set. Janux never infers state from binds and rejects existing non-directories, dangling symlinks and missing or non-directory parents with exit 2. Without it, Janux uses `<rootfs>/dev/shm/.sysv` or `<rootfs>/tmp/.janux-sysv` for `dirgen`, SysV IPC, TCP and mount state.

`SessionResources` supplies endpoints from the merged binds and acquired resources. A custom runtime skips managed graphics, audio and Portal. Automatically set `WAYLAND_DISPLAY=wayland-0` only with a usable runtime and an effective default socket bind. Pulse needs the session’s acquired port and cookie bind. Only a published session with a ready managed Portal and a live socket supplies the shell bus address.

`GuestEnvProbe` reads Vulkan ICD files for session shells. With a usable runtime it also checks `wl-dmabuf` and calls the optional live `XwaylandSupervisor` display supplier once. Portal helpers use the same session endpoints with SDL HID disabled. Maintenance commands skip all session probes.

The pure-JVM `GuestEnvBuilder` sets `HOME` from the spec, `TMPDIR=/tmp` and `TERM=xterm-256color`. It sets `USER` and `LOGNAME` to `root` for fake root or the effective username for named non-root launches. Both keys are absent for unnamed non-root launches.

For session shells it filters host paths, identity, Android and Zygote variables, `MESA_LOADER_DRIVER_OVERRIDE` and `GALLIUM_DRIVER` from `System.getenv()`. Only a usable runtime bind enables `XDG_RUNTIME_DIR` and requested SDL HID defaults. Validate ICD and display values. Omit `DISPLAY` without a usable runtime directory or valid display, including when Xwayland is closed, stopping or pending respawn. With a session bus default `GTK_A11Y` to `none`.

Janux uses the caller’s real UID and GID by default. `JanuxArgvBuilder` passes `--fake-root` only for fake root and `--try-cwd` with the home path for named non-root launches or `/` otherwise. Janux resolves the directory after mount setup. Failure leaves the cwd at `/` and preserves `HOME`. Janux passes the caller’s `envp` unchanged to the ELF loader.

Use absolute paths shorter than 4096 bytes for `--try-cwd` (guest) and `--state-dir` (host, excluding `/`). The last value of each wins. End options with `--` before the rootfs. Unknown options and missing arguments exit with status 2.

The pinned JNI entry `app/java/today/honkai/oronix/PtyBridge.java` passes both vectors to `app/jni/pty/ptybridge.c`, which copies them before opening the PTY or pipe and calling `fork`. The child uses async-signal-safe operations to `execve` into `libjanux.so` or report errno on stderr and `_exit(127)` on failure.

Follow a syscall from selective seccomp-BPF through SIGSYS dispatch to path translation, device emulation or ELF loading in `janux/src/`.

By default, Oronix’s `JanuxArgvBuilder` supplies five Box64 candidates for `x86_64` ELF files via `--binfmt x86_64=<interp>` before `--`. Linux `i386` ELF files remain unmapped, so running one returns `ENOEXEC`. Janux searches absolute entries in the current guest `PATH` for `box64`, then tries `/usr/local/bin`, `/usr/bin`, `/root/.nix-profile/bin` and `/run/current-system/sw/bin`. The `ORONIX_BINFMT_*` overrides are gone.

Janux copies up to 32 rules into static storage before rewriting the host command line. Interpreter strings share 16 KiB including NULs. Native rules count but never redirect. Without a matching executable or after two redirects, a foreign ELF fails with `ENOEXEC`. `JANUX_ENABLE_BINFMT=0` omits rule storage and rejects `--binfmt` with exit 2.

`janux/include/jx_exec_policy.h` selects the exec policy at compile time. Standalone `make -C janux` builds pure Janux with no-op hooks. The root Makefile sets `JANUX_EXEC_POLICY_INC` for `build/janux` and `libjanux.so`. `app/jni/janux/oronix_exec_policy.c` still handles Chromium/Electron `--no-sandbox` and Zink preload restoration.

The Unity Build includes the policy before `janux/src/jx_elf.c` defines `struct exec_stage`, so the structure is invisible to the hooks. They read staged strings and return decisions. The loader alone edits argv and envp and enforces capacity limits. Include order provides no opaque ABI boundary.

- Compile the freestanding runtime through `janux/janux.c` as a single translation unit. Every raw host syscall must lie in `[__executable_start, _etext)`. Host and Android static PIE require zero libc, `PT_INTERP` and `R_X86_64_*` or `R_AARCH64_*` relocations. Align both Android libraries to 16 KB.
- Require native arm64 before provisioning. Cross-check uname, Android 64-bit ABIs and packaged Janux ELF machine. Reject translated emulators.
- Allow 128 binds including 23 reserved system slots (105 user). Pass each `-b` verbatim. For non-root launches emit `--ro-root` and at most 128 total `-w` paths (5 base plus up to 123 custom). Use normalized guest paths for `-w`. Skip `:ro`, empty and unknown options.
- `GuestEnvBuilder` starts `PATH` at `/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin` and appends the tool directories for exact binds in USB→API order. Mirror these in login profiles and test non-login launches.
- The bridge also supplies wait status, child counting, NDK system properties and Unix `SOCK_SEQPACKET` IPC with nonblocking sends and `SCM_RIGHTS`. Receive with `MSG_CMSG_CLOEXEC`, cap at 16 FDs and close overflow.

## Filesystem and execution semantics

- `-b host:guest:ro` sets `DMNT_LOCK_RDONLY`. Root overrides cannot unlock it. Reject attempts to clear `RDONLY` via remount or `mount_setattr` with `-EPERM`. Report `ST_RDONLY` on `statfs` and `fstatfs`.
- Return `-EROFS` on `fchmod`, `fchown`, `fsetxattr` and `fremovexattr` with both real and virtual credentials. Preserve containment through `/proc/(self|thread-self|<pid>)[/task/<tid>]/(fd|cwd|root|map_files|exe)` magic links.
- Ignore dirfd for absolute paths. For relative `*at` calls distinguish invalid `-EBADF` from non-directory `-ENOTDIR`. Preserve trailing slash errors even on cold paths. Validate flags and errno precedence for `faccessat2`, `linkat` and `unlinkat`. Evict stale overlay state on FD reuse.
- Trap `setfsuid` and `setfsgid`. Across `execve`, `execveat`, shebang and binfmt require a regular executable, enforce `DMNT_NOEXEC` and `X_OK`, and normalize empty argv to one empty string (CVE-2021-4034).

## Virtual devices and wire ABI

- Keep `janux/include/jx_vinput_proto.h`, `janux/include/jx_vusb_proto.h` and `janux/include/jx_vtty_proto.h` freestanding with only stdint/stddef and no static pointers. Share Unix connect, device numbers, stat/statx and O_PATH handling. Use relocation-free bind indices. Unix paths ≥108 bytes need O_PATH fallback.
- `DMA_HEAP_IOCTL_ALLOC` (0xc0184800, type H number 0) must bypass SIGSYS. Keep hidraw numbers 0x01–0x0d intercepted.
- Require `JANUX_ENABLE_VTTY` and exact `-b <vttyDir>:/run/oronix/vtty`. Inactive builds and sessions add no BPF rules. That bind alone supplies `/dev/tty{ACM,USB}<0..15>` (majors 166/188), `/sys/class/tty`, `/sys/dev/char`, `/run/udev/data` and a `/proc/tty/drivers` memfd.
- Use `data` stream for bytes and `ctl` seqpacket for termios, termios2, modem and flock. Preserve stateless `oxtt:` identity across dup, fork and exec. Leave `FIONREAD` untrapped.
- Omit `dev-view` at zero ports to expose real `/dev`. Otherwise merge real and bound devices including `/dev/input` before atomic rename.

## Kernel and CI pitfalls

- Android 10/Linux 4.9 may lack `statx`. Probe quietly after installing alt stack and SIGSYS handler. Return ENOSYS both in BPF and dispatch because stacked parent TRAP outranks ERRNO. Avoid host calls and stderr spam on unsupported paths.
- Return silent `-ENOSYS` for unsupported `pidfd_open`, `close_range`, `pidfd_send_signal`, `pidfd_getfd`, `process_madvise`, `epoll_pwait2`, `landlock_*`, `memfd_secret` and `futex_waitv`.
- Firefox ≥155 `DupReadOnly` encounters SELinux `EACCES` reopening `/proc/self/fd/<memfd>` (Bug 2045119). Limit fallback to allowlisted read-only flags and own-process FDs. Validate the duplicate from `F_DUPFD[_CLOEXEC]` for `/memfd:mozilla-ipc` followed by space or hyphen. Require write sealing or the ability to add `F_SEAL_FUTURE_WRITE`. Handle ENOSYS below Linux 5.1.
- Never export `MOZ_SHM_NO_SEALS=1` here. Linux ≥6.3 `MFD_NOEXEC_SEAL` clears `F_SEAL_SEAL` and Firefox Freeze can skip future-write sealing.
- Ubuntu `_FORTIFY_SOURCE=3` with `-Werror` requires checked read/write/chdir/ftruncate/chown/getcwd results even with void casts. ARM64 glibc rejects literal NULL in nonnull wrappers. Use `futimens` or raw `SYS_utimensat`. Inspect both x86_64 and ARM64 CI jobs.

## Known Debt (Do Not Imitate)

- Trace `GuestConfigLogic`, `DesktopEntryLogic`, `AppCatalog` and D-Bus activation alongside the PTY and ELF paths before changing implicit `LD_PRELOAD` restoration. Exec and shell hardware checks consult `VK_ICD_FILENAMES` only when `VK_DRIVER_FILES` is unset. An empty value suppresses fallback.
- `app/jni/janux/oronix_exec_policy.c` requests restoration of only `/run/user/0/libzinkkopper.so` for dynamic glibc `ld-linux*` with a nonempty `WAYLAND_DISPLAY` and either Zink or a hardware ICD. Exclude `lvp_*`, `lvp.*` and `swrast*` from hardware detection. Honor `ORONIX_DISABLE_ZINK_SHIM=1`. Keep the zero-syscall fast path when every preload entry contains the shim. Never restore vGBM.
- `/run/user/0/wl-dmabuf` gates GPU settings at launch and in the guest. Trace both consumers before changing it.

## Verification

```bash
# Generic suites on build/janux, then product, pure and BINFMT=0 policy checks
make test-janux

# Pure standalone suite (fs | proc | sig | sysv | execmod | android | vinput | vusb | vtty | mount | robind)
make -C janux test SUITE=vtty
# Benchmark the Oronix build
make bench-janux

# Host ptybridge tests (included in make test-jni)
make build/ptybridge_test && ./build/ptybridge_test

# Real marker probes and PTY/pipe launches with build/janux (in make test unless SKIP_JAVA_TESTS=1)
make test-ptybridge-jni

# Local Ubuntu CI _FORTIFY_SOURCE=3 smoke-check for touched janux/test/*.c
cc -O2 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=3 -Wall -Wextra -Werror \
  -Ijanux/test janux/test/t_ro_bind.c -o /tmp/check && rm -f /tmp/check
```

Optional `make test-janux-ltp` runs the differential suite in `janux/test/conformance/`. Run `make android-bins` for Android relocation, interpreter and alignment gates.
