[← README](../README.md) | English | [简体中文](zh-CN/building.md)

# Building from Source & Testing

Oronix builds its `arm64-v8a` release APK and all host/native test suites **without Gradle** using a single [`Makefile`](../Makefile).

---

## Prerequisites

Toolchain requirements depend on which targets you want to build or test:

| Target Scope | Required Tools |
| :--- | :--- |
| **Host `janux` & C bridge tests** (`make -C janux test`, `make test-janux`, `make test-jni`) | `gcc` (with `-static-pie` support), `readelf` (`binutils`), and `make` on an `x86_64` or `aarch64` glibc Linux host — no JDK or Android SDK required |
| **i18n & full test suite** (`make i18n`, `make test-java`, `make test`) | **JDK 11+** (`javac` / `java`), in addition to the host C toolchain above |
| **Android APK** (`make android-bins`, `make apk`) | **JDK 21** (or JDK 11+, compiled with `--release 11`), **Android SDK** (`build-tools`: `aapt2`, `d8`/`R8` via `d8.jar`, `dexdump`, `zipalign`, `apksigner`; `platforms/android-*/android.jar`), **Android NDK Clang** (`aarch64-linux-android29-clang` + `llvm-strip`), and `python3` |

The APK and host Wayland tests share pinned versions of libwayland-server and wlroots. The first build needs Python 3, curl, tar, xz, patch, sha256sum and a host C toolchain. Provide a wayland-scanner with `enum-header` support or Expat development headers to build it automatically. Set `WAYLAND_DEPS_SRC` to share the source cache or prepopulate it with the archives in [sources.sh](../tools/wayland-deps/sources.sh).

> [!NOTE]
> The default `make test` requires **JDK 11+**. For C tests without a JDK, run `make test-janux` and `make test-jni` from the repository root. Use `make -C janux test` for standalone Janux.

---

## Building the Android APK (Gradle-Free)

[`Makefile`](../Makefile) auto-detects Android SDK and JDK paths under `/nix/store` when present; on other Linux distributions, pass them via environment variables:

```bash
# 1. Validate & compile i18n translation tables (requires JDK 11+ only)
make i18n

# 2. Build host janux and run regression, C bridge, and Java unit tests (requires C toolchain + JDK 11+)
make test

# 3. Build arm64-v8a Android native binaries (build/jni/arm64-v8a/*.so)
make android-bins

# 4. Build and sign APK (output: build/oronix.apk; default BUILD_TYPE=release, pass BUILD_TYPE=debug for unstripped symbols)
make apk \
  ANDROID_SDK_ROOT=/path/to/android-sdk \
  JAVA_HOME=/path/to/jdk-21 \
  NDK_BIN=/path/to/android-ndk/toolchains/llvm/prebuilt/linux-x86_64/bin

# 5. Install on device
adb install -r build/oronix.apk

# 6. Clean build artifacts
make clean
```

> [!TIP]
> **Building optional companion APKs**: `Oronix KeyBridge` (`today.honkai.oronix.keybridge`, [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)) and `Oronix UsbBridge` (`today.honkai.oronix.usbbridge`, [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge)) are maintained in their own Gradle-free / NDK-free repositories. Sign each with the **same keystore** as Oronix (`KEYSTORE_PROPERTIES=/path/to/keystore.properties make apk`), verify wire-contract parity against this repo with `make check-sync WMDROID_DIR=/path/to/oronix`, and verify same-signer parity with `make verify-apk ORONIX_MAIN_APK=/path/to/oronix/build/oronix.apk`.

### Self-signed builds with UsbBridge

An official UsbBridge APK cannot pair with a self-signed host. To install alongside the official apps, build both APKs with the same key:

```bash
git clone --branch v1.1.0 https://github.com/Era-Nova/oronix-usbbridge.git ../oronix-usbbridge
make apk-local
```

Use `USBBRIDGE_DIR` for an existing checkout. The companion needs `diff` and an arm64 musl compiler or Zig. Alternatively, set `PREBUILT_USB_TOOLS_ASSET` to a trusted, version-matched static `oronix-usb-tools` binary. Reuse the same keystore when updating. Both builds use temporary copies and verify the shared contracts, APKs and signing certificates.

Install `build/oronix-local.apk` (`today.honkai.oronix.local`). Open **Settings → Components → Oronix UsbBridge → Install bundled APK**, or install `build/oronix-usbbridge-local.apk` separately. The bundled APK works offline and is updated by rebuilding the pair, not from the public release feed.

If you already maintain self-signed builds under the original package IDs, use `make apk-with-usb` for `build/oronix-with-usb.apk` and `build/oronix-usbbridge.apk`. They cannot replace differently signed apps. Regular `make apk` still builds the host alone.

### Optional Build & Signing Overrides

| Variable | Default / Behavior |
| :--- | :--- |
| `BUILD_TYPE` | `release` (stripped `.so`, compressed native libs, `R8 --release` shrinking/obfuscation with `build/mapping.txt`, Zopfli) or `debug` (unstripped symbols, uncompressed `.so`, `d8 --debug`) |
| `USE_R8` | Defaults to `1` for `BUILD_TYPE=release` and `0` for `BUILD_TYPE=debug`; set `USE_R8=0` to build a non-R8 release APK via `d8 --release` |
| `BUILD_TOOLS` | Auto-detected latest `$(ANDROID_SDK_ROOT)/build-tools/*` |
| `ANDROID_JAR` | Auto-detected latest `$(ANDROID_SDK_ROOT)/platforms/android-*/android.jar` |
| `KEYSTORE_PROPERTIES` | Path to a `keystore.properties` file (`storeFile`, `keyAlias`, `storePassword`, `keyPassword`) |
| `KEYSTORE` / `KEY_ALIAS` / `KEYSTORE_PASS` / `KEY_PASS` | Explicit signing credentials (alternative to `KEYSTORE_PROPERTIES`) |

If signing variables are omitted, `tools/sign-apk.sh` reads `./keystore.properties` when present, or automatically generates and uses `~/.android/debug.keystore`.

> [!NOTE]
> **CI & GitHub Releases (`.github/workflows/ci.yml`, `.github/workflows/release.yml`)**: Both workflows automatically build and verify release and debug APKs for **Oronix**, publishing `oronix-<tag>.apk` and `oronix-<tag>-debug.apk` alongside `.sha256` checksums on `v*` tags (supporting both stable releases `vX.Y.Z` and RC pre-releases `vX.Y.Z-rcN`). The optional **Oronix KeyBridge** and **Oronix UsbBridge** companion APKs are built and released independently from [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) and [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) using the same release signing key.

---

## Standalone `janux` Build & CLI (Linux)

`janux` can be built, tested, and run directly on a standard `x86_64` or `aarch64` Linux host without an Android SDK or JDK (see [`janux/README.md`](../janux/README.md) for compile-time feature flags and details):

```bash
make -C janux && make -C janux test
./janux/janux [--fake-root] [--try-cwd <guest_dir>] [--state-dir <host_dir>] [--ro-root] [-w <guest_path>]... [-b host[:guest[:ro|:rw]]]... [--binfmt <arch>=<interp>]... [--] <rootfs_dir> <guest_cmd> [args...]
```

Janux uses the caller’s real UID and GID by default. Pass `--fake-root` for virtual root. `--try-cwd` takes an absolute guest path and `--state-dir` takes an absolute host path other than `/`. Without `--state-dir`, Janux stores shared state in `<rootfs>/dev/shm/.sysv` or, when `dev/shm` is absent, `<rootfs>/tmp/.janux-sysv`. Unknown options exit with status 2.

Repeat `--binfmt` for `x86_64` or `i386` in search order. For example, `--binfmt x86_64=box64 --binfmt x86_64=/usr/bin/box64` searches absolute directories in the current guest `PATH` before trying the fixed guest path. By default, Oronix’s `JanuxArgvBuilder` configures Box64 candidates for `x86_64` ELF files. Linux `i386` ELF files remain unmapped, so running one returns `ENOEXEC`. The `ORONIX_BINFMT_*` overrides have been removed.

This example starts a virtual root shell with two binds and an explicit state directory.

```bash
./janux/janux --fake-root --state-dir "$HOME/.janux-state" \
  -b "$HOME/nix:/nix" -b "$HOME/work:/mnt/work" -- ./work/nix-rootfs /bin/bash -l
```

---

## Running Tests & Architecture Checks

The standalone targets use `janux/janux` with no-op hooks. The root targets still compile `oronix_exec_policy.c` into `build/janux` for Chromium/Electron arguments and Zink preload restoration. Both builds check for zero relocations and no `PT_INTERP`.

When invoked directly, `./janux/test/run.sh` prefers an executable `build/janux` unless `JANUX_BIN` is set. This applies to both `--suite <name>` and `--bench` (with optional `--markdown` or `--json`). The script runs the generic suites or benchmark. The root `make test-janux` target also runs the policy tests.

| Command | Toolchain | What It Verifies |
| :--- | :--- | :--- |
| `make test` | C toolchain + JDK 11+ | Runs `test-janux`, `test-jni`, `test-java` and `test-ptybridge-jni` in order |
| `make test-terminal` | Node.js 18+ and `make`, no npm dependencies | Optional frontend transport/configuration, failure-fallback and vendor-integrity mock regressions. Not included in default `make test`; does not verify rendered pixels |
| `make test-terminal-browser` | Node.js 22+ and Brave/Chromium | Optional real SIXEL/IIP image-pixel and terminal-reply checks using a separate test profile. Set `TERMINAL_BROWSER` to a browser executable if needed. This is not an Android WebView device test |
| `make -C janux test` | `gcc`, `readelf`, `make` | Runs all generic regression suites on standalone Janux. Add `SUITE=<name>` to select `fs`, `proc`, `sig`, `sysv`, `execmod`, `android`, `vinput`, `vusb`, `vtty`, `mount` or `robind` |
| `make test-janux` | `gcc`, `readelf`, `make` | Runs the generic suites on `build/janux`, then [`app/test/run_exec_policy_test.sh`](../app/test/run_exec_policy_test.sh) checks pure Janux and the Oronix builds with and without foreign ELF dispatch (`JANUX_ENABLE_BINFMT=0`) |
| `make -C janux bench` | `gcc`, `readelf`, `make` | Benchmarks standalone Janux. Pass `BENCH_ARGS=--markdown` or `BENCH_ARGS=--json` to select the output format |
| `make bench-janux` | `gcc`, `readelf`, `make` | Runs the same [microbenchmark](./benchmarks.md) on the Oronix build |
| `make test-jni` | GCC, binutils, Make, Python 3, curl, patch, tar, xz | Runs real Wayland clients, window and service lifetime tests, desktop and WM IPC, GPU and other native bridge suites. |
| `make test-ptybridge-jni` | Linux, C toolchain, Bash, JDK 11+ with JNI headers | Runs the production PTY bridge, terminal and GUI launchers, Xwayland and virtual TTY supervisors with host Janux under `-Xcheck:jni` |
| `make test-java` | JDK 11+ | Runs the architecture gates, script checks and Python tests, compiles i18n tables, and compiles Java tests with `--release 11 -Xlint:deprecation`. Register pure-JVM production classes once in [`tools/pure-jvm-classes.txt`](../tools/pure-jvm-classes.txt). [`PureJvmTestRunner`](../app/test/today/honkai/oronix/PureJvmTestRunner.java) auto-discovers `*Test` suites and runs each in an isolated class loader within one JVM. Includes `platform/TerminalTabsLogicTest` for restoration, selection, capacity and main-tab protection. |
| `./tools/check-arch.sh` | `bash`, `awk`, `python3` | Runs 6 checks covering package layout, root anchors, pure-JVM boundaries, AndroidX and legacy widget bans, Manifest and accessibility declarations, and agent docs ([`tools/check-agents.py`](../tools/check-agents.py)). |
| `make test-wl-client` | Same tools as `make test-jni` | Runs three real Wayland clients against mock Android and GPU targets to test windows and buffers, input devices, and cross-client clipboard and drag-and-drop. |
| `make test-wlcs` | Host C tools, pkg-config, WLCS 1.8.1 with assertions, libwayland-dev, Python 3 | Runs Canonical WLCS with the system libwayland-client. See `build/wlcs-report.json` and `build/wlcs-raw.log`. |
| `make test-janux-ltp` | `gcc`, `make`, `xz`, `python3` | Optional curated upstream LTP differential conformance suite (`native` vs `build/janux` across `nofakeroot`/`fakeroot`/`overlay`/`robind`/`ro-root`; supports `CASE=` & `MODE=` single-case reproduction; runs in `.github/workflows/janux-conformance.yml`) |
| `python3 -m unittest tools/test_check_agents.py tools/test_gen_release_manifest.py tools/test_run_wlcs.py tools/test_ltp_diff.py -v` | `python3` | Verifies agent-doc checks, decentralized `release-meta` manifest generation, WLCS runner gating, and LTP differential verdict logic |
| `make sync-assets` | Nix and `CHANNEL_PACKAGES_FLAKE` (default `../oronix-channel-packages`) | Evaluates the packages channel's `mirrors.json` into `app/assets/mirrors/mirrors.json` |

### Process lifecycle tests

`make test-java` checks that instance cleanup waits for launch rollback and desktop shutdown. The WebSocket tests fill a client’s receive buffer and observe the writer waiting for socket capacity before ending output, closing the server or replacing the client.

`make test-ptybridge-jni` runs [TerminalSessionTest](../app/test/jni/today/honkai/oronix/platform/TerminalSessionTest.java) through `TerminalSessionManager` and `AppProcessRunner`. Bash scripts exercise cancellation, real exit codes and output tails. A descendant writes after the launcher’s exit callback and holds the pipe open during instance shutdown. Launch listeners run inline, and the service, app catalog and window registry use host stubs.

### Wayland clipboard tests

`make build/wl_data_test && ./build/wl_data_test` runs the [clipboard and drag-and-drop tests](../app/test/wl_client/data_test.c) included in `make test`. Two clients switch focus and verify that a delayed copy reaches the new recipient once and cannot overwrite a newer clipboard update.

### WLCS regression check

`make test` includes Oronix's real-client tests. The separate [WLCS workflow](../.github/workflows/wayland-conformance.yml) builds unmodified Canonical WLCS 1.8.1 from a checksum-verified archive. Keep assertions enabled because the SHM truncation test calls `ftruncate` inside `assert`. These commands reproduce the workflow on Ubuntu 24.04 with the host test prerequisites installed.

```bash
sudo apt-get install g++ cmake pkg-config libboost-dev libgtest-dev libgmock-dev libwayland-bin libwayland-dev libexpat1-dev libffi-dev
bash tools/wayland-deps/build-wlcs.sh
PKG_CONFIG_PATH="$PWD/build/wlcs/lib/pkgconfig" WLCS_BIN="$PWD/build/wlcs/libexec/wlcs/wlcs" make test-wlcs
```

The [runner](../tools/run-wlcs.py) compares each GTest name and outcome against the [reviewed baseline](../app/test/wlcs/expectations.txt). A green check means no regression. The initial baseline has 242 passes, 272 failures and 223 skips. Of the failures, 259 report `xdg_surface` error 3 before the client acknowledges the initial configuration. Those cases may stop before exercising their intended behavior. The test WM handles interactive move and resize. Android manages rootless windows.

New failures, changed failure messages, newly skipped tests, missing or unreviewed cases and runner errors fail the check. Recovered cases appear as improvements. CI preserves the raw log and GTest JSON on every run. Review those artifacts before changing the baseline by hand. Keep modified clients and their diagnostic results separate.

---

Before opening a pull request, see [`CONTRIBUTING.md`](../CONTRIBUTING.md) for contribution guidelines and dual-licensing terms, [`AGENTS.md`](../AGENTS.md) (and its on-demand `.agents/maps/` domain maps) for engineering invariants, and [`app/i18n/README.md`](../app/i18n/README.md) for translation validation.
