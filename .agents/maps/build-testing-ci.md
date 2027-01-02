<!-- owns: Makefile, tools/, app/test/ -->
<!-- tests: make test -->

# Build System, Native & Java Testing, and CI

## Build boundaries

`Makefile` drives the Gradle-free Android build, host test lists and ELF checks. `janux/janux.mk` shares runtime flags. `tools/` owns generators and gates. Host fixtures live in `app/test/` and `janux/test/`. See `tools/bench-pkg-managers/` for Android benchmarks.

The Android bridge and host C tests build pinned libwayland and wlroots via `tools/wayland-deps/deps.sh`. Set `WAYLAND_DEPS_SRC` to share verified source archives. The scanner fallback needs host Expat headers. Only WLCS needs the system Wayland client development package.

1. `make i18n` runs `tools/I18nCompiler.java` on JDK 11+ and writes generated sources and assets under `build/`.
2. `make android-bins` targets `aarch64-linux-android29-clang`. Release strips all symbols from Janux and unneeded symbols elsewhere. Never bundle third-party GPU drivers.
3. `make apk` compiles and links resources with `aapt2` and generated keep rules. Compile Java with `--release 11 -Xlint:deprecation` and remove inlined `S.class`. Release defaults to R8 with `build/mapping.txt`, debug to D8 (`USE_R8=0`).
4. Run `tools/verify-dex-contracts.py` after either compiler. Preserve Manifest constructors, JNI anchors and native methods. Register C `GetStaticMethodID` callbacks and reflective `EnumMap` keys there and in `app/proguard-rules.pro`. The phone gamepad needs `Profile.values()` and `Control.values()` even in the shrunk DEX.
5. Use deterministic ZIP times (1980), deflated release libraries and `zipalign -f -p -z 4`, stored debug libraries and `zipalign -f -p 4`. `tools/sign-apk.sh` accepts `KEYSTORE_PROPERTIES`, `KEYSTORE` or the debug keystore. Check the packaged Manifest for Accessibility declarations with `aapt2 dump`.

`make apk-local` (side by side) and `make apk-with-usb` (original IDs) stage both checkouts via `tools/build_paired_apk.py`. Check contracts before and after ID changes. Require the same signer and test the embedded APK against the compiled installer policy before publishing either file.

`make sync-assets` writes `app/assets/mirrors/mirrors.json` from the packages channel flake at `CHANNEL_PACKAGES_FLAKE`.

## ELF and host gates

- All `arm64-v8a` ELF64 libraries need `-Wl,-z,max-page-size=16384` and `PT_LOAD` alignment ≥ 0x4000. Janux allows no `R_AARCH64_*` relocations or `PT_INTERP`. `libwlbridge.so` must load EGL, GLES and Vulkan lazily.
- Build Zink and vGBM shims with `-nostdlib`, no `DT_NEEDED` or Android/RELR relocations. vGBM needs `-Wl,-Bsymbolic-functions` and zero internal `JUMP_SLOT` or `GLOB_DAT`. Host JNI tests also check shim dependencies and relocations.
- `libhardware.so` needs unversioned global `FUNC` exports `hw_get_module` and `call_once` without `VERDEF` or `VERDEFNUM`. Forward to `pthread_once` without `<threads.h>` to avoid the NDK 30 `__RENAME`.
- `make test` runs Janux (`janux/test/run.sh`), host C tests, `make test-java`, then `make test-ptybridge-jni`. `SKIP_JAVA_TESTS=1` skips the JVM suites and JNI integration. `make bench-janux` adds benchmarks. Register host tests in `Makefile`.
- Optional terminal tests run separately. `make test-terminal` (Node.js 18+, no npm install) checks mocked transport, configuration, fallback and vendor integrity. `make test-terminal-browser` (Node.js 22+, Brave/Chromium via `TERMINAL_BROWSER`) checks SIXEL/IIP pixels and replies in an isolated profile, not Android WebView.
- `make test-java` always runs `tools/check-arch.sh`, guest script syntax and line-ending checks, and Python tests. Register pure-JVM production classes once in `tools/pure-jvm-classes.txt`. `PureJvmTestRunner` discovers `*Test` classes under `app/test/today/` and isolates each suite with a separate `URLClassLoader` in one JVM.
- `make test-ptybridge-jni` compiles `app/test/jni/` with native and Java stubs from `app/test/stubs/`. It checks the production bridge against JDK-generated headers and runs `TerminalSessionManager`, `AppProcessRunner`, Xwayland and virtual TTY supervisors with host `build/janux` under `-Xcheck:jni`. Bash scripts stand in for apps and daemons. Android scheduling, services, catalog and window registration use stubs.
- Check 6 runs `tools/check-agents.py` to enforce budgets, prose density, live paths, index parity, headers, ownership and at most 12 internal source file paths per map.
- `make apk` compiles in layers against `android.jar` and the layers below only: `core/` with `I18n` and `S`, then `widget/` with `R`, then the rest. An upward reference fails to compile.

## CI and toolchain pitfalls

- Inspect both jobs in `.github/workflows/ci.yml`. `build` runs the host suite, Android packaging and `apksigner verify` on Ubuntu. `test-janux-arm64` uses Ubuntu ARM64 GCC/Clang with `-Werror`, the `JANUX_ENABLE_{VINPUT,BINFMT,SYSV,TEST_HOOKS}=0` matrix and `make CC=gcc SKIP_JAVA_TESTS=1 test`.
- WLCS and curated LTP differential tests (`janux/test/conformance/`) run separately from `make test`. Check non-login `PATH`, `/dev` enumeration, idle wakeups and toggle races when integrating cross-domain changes.
- Build stock WLCS 1.8.1 with assertions via `tools/wayland-deps/build-wlcs.sh`. Review case changes and failure messages in the raw artifacts before editing `app/test/wlcs/expectations.txt`. Improvements pass without rewriting the baseline.
- Ubuntu glibc `_FORTIFY_SOURCE=3` catches ignored results that default NixOS GCC may miss. Check `read`, `write`, `chdir`, `ftruncate`, `chown` and `getcwd` even if cast to `void`. ARM64 `__nonnull` rejects `utimensat(fd, NULL, ts, 0)`. Use `futimens` or a raw `SYS_utimensat` syscall.
- Smoke compile with `cc -O2 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=3 -Wall -Wextra -Werror -Ijanux/test <file.c> -o /tmp/check && rm -f /tmp/check`.
- Start multi-line Make shell conditionals with `set -eu`. ARM64 Ubuntu musl wrappers may be named `aarch64-linux-musl-gcc`. Detect `musl-gcc.specs` for `-static -no-pie`. Supply missing kernel UAPI headers by staging only `linux`, `asm-generic` and `asm` with `-idirafter`. Avoid `-I/usr/include`.

## Verification

```bash
# Full local test pyramid (Janux + host C JNI suites + check-arch.sh + i18n + pure-JVM tests + JNI integration)
make test

# Targeted gates & suites
./tools/check-arch.sh
make i18n && make test-java
make test-jni
make test-ptybridge-jni
make test-janux
make -C janux test SUITE=robind
python3 -m unittest discover -s tools -p 'test_*.py' -v

# Optional upstream conformance suites (zero APK impact, isolated from daily make test)
make test-wlcs
make test-janux-ltp CASE=openat01 MODE=overlay

# Android arm64-v8a native libs + signed APK (BUILD_TYPE=release default, or BUILD_TYPE=debug / USE_R8=0)
make android-bins && make apk
```
