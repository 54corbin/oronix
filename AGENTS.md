# Oronix (`wmdroid`) — Contributor & AI Agent Guide

Oronix (`today.honkai.oronix`, `arm64-v8a`, `minSdk=29`, `targetSdk=35`) runs unmodified Linux CLI/GUI (Wayland & rootless X11) apps on non-rooted Android without Termux, `proot`/`ptrace`, or a VM. Built **without Gradle** (Java 11 + C, zero AndroidX, zero bundled GPU drivers).

---

## 1. Overview & Architecture

```text
Android UI (Java 11, UiKit + FormBuilder — zero AndroidX/Compose)
  └─► LinuxService (foregroundServiceType="specialUse|microphone")
        ├─► TermServer                  (127.0.0.1 offline xterm.js PTY bridge)
        ├─► PulseServer / GamepadServer (libpabridge.so AAudio; libgpbridge.so virtual evdev)
        ├─► UsbServer / ApiServer / PortalBridge (UsbBridge OTG; Oronix API; D-Bus portal)
        ├─► XwaylandSupervisor          (xwayland-satellite + rootless X11 IME/clipboard/XDND)
        ├─► WaylandServer (libwlbridge.so → ASurfaceControl)
        │     └─ wl_shm | linux-dmabuf → Host Vulkan (Turnip/PanVK/SysVk) → AHardwareBuffer
        └─► PtyBridge (libptybridge.so) → execv libjanux.so (static-pie, zero libc/PT_INTERP/relocs)
              └─ seccomp-bpf + SIGSYS → Stage-0 Alpine + shared /nix + per-instance glibc rootfs
```

Source roots include `app/java/today/honkai/oronix/` (root anchors + domain packages), `app/jni/`, `janux/`, `wm/`, `app/i18n/`, `app/assets/`, `app/test/`, `tools/`.

---

## 2. Domain Maps (Read On Demand)

For a local edit, read the 1–2 affected maps first. Java packages below are relative to `app/java/today/honkai/oronix/`.

**For lifecycle, state ownership, settings or policy changes, trace actual callers across domains.** Follow the initiating UI or IPC call through persistence, runtime consumers and native or guest boundaries. Find who can cancel, fail, restart or release the operation. Read any additional maps those paths touch and test the behavior across the boundary.

| Domain Map | Owned Areas | Read Before Editing |
| :--- | :--- | :--- |
| `.agents/maps/janux-runtime.md` | `janux/`, `app/jni/pty/` | seccomp/SIGSYS, procfs/mount/`:ro` binds, ELF preload, PTY spawn, Linux 4.9/5.x |
| `.agents/maps/wayland-compositor.md` | `app/jni/wayland/`, `WaylandServer` | `libwlbridge.so`, `g_lock`, Mailbox/vsync/`wp_presentation`, XKB/cursor, `wl_wm_ipc` |
| `.agents/maps/gpu-drivers.md` | `app/jni/gpu/`, `gpu/` | Host Vulkan (Turnip/PanVK/SysVk), `zinkkopper`/`vgbm`/`hwstub`, `/run/oronix/gpu:ro` |
| `.agents/maps/display-desktop-cast.md` | `display/`, `desktop/`, `wm/` | `WaylandActivity`, external displays, `scrcpy` virtual displays, HUD, `oronix-wm-niri` |
| `.agents/maps/input-ime-keybridge.md` | `input/` | Touch/trackpad/stylus, IME modes & soft-mod routing, modifier rail, `KeyBridge` |
| `.agents/maps/audio-gamepad-usb.md` | `app/jni/audio/`, `app/jni/gamepad/`, `usb/` | PulseAudio↔AAudio playback & mic hub, virtual evdev, `UsbServer`/`UsbBridge`/OTG |
| `.agents/maps/portal-x11-clipboard.md` | `portal/`, `x11/`, `api/` | D-Bus portal (`OpenURI`/`FileChooser`/Notifications), `Oronix API` bridge, Documents/Clip, X11 |
| `.agents/maps/nix-distro-store-templates.md` | `distro/`, `store/`, `template/` | Instances, managed bases, shared `/nix`, Flake prefetch, Store, presets, backup |
| `.agents/maps/service-terminal-reliability.md` | `core/`, `platform/`, `LinuxService` | Session lifecycle, `TermServer`/terminals, WakeLock, OEM/phantom reliability, doctor |
| `.agents/maps/ui-settings-i18n.md` | `ui/`, `app/i18n/` | `UiKit`/`FormBuilder`, Global & Instance Settings, `SettingsSearchLogic`, i18n |
| `.agents/maps/updates-security-release.md` | `.github/`, Manifest, ProGuard | 3-tier updates, verified APK installer, GitHub PAT/mirrors, `release-manifest.json` |
| `.agents/maps/build-testing-ci.md` | `Makefile`, `tools/`, `app/test/` | No-Gradle build, R8/DEX checks, host C/Java/Janux tests, CI matrix, asset sync |

---

## 3. Invariants, Refactoring & Debt

### True Hard Invariants (Non-Negotiable)

Keep the non-root Android execution model in section 1. Build without Gradle or bundled GPU drivers. All eight `tools/check-arch.sh` gates run in `make test-java`.

| Gate | Requirement |
| --- | --- |
| 1. Packages | Match Java packages to directories in `app/java/` and `app/test/`. No internal wildcard imports. |
| 2. Root anchors | Keep Manifest anchors `OronixApp`, `MainActivity`, `ShortcutLaunchActivity`, `OronixDocumentsProvider`, `OronixClipProvider`, `LinuxService` and JNI anchors `WaylandServer`, `PulseServer`, `PtyBridge`, `GamepadServer` in `today.honkai.oronix`. |
| 3. Core | `core/` cannot reference `ui`, `store`, `template`, `gpu`, `portal`, `x11`, `desktop`, `usb` or `api`. |
| 4. Store | `core`, `distro`, `gpu`, `display`, `input`, `x11`, `portal`, `platform`, `desktop`, `usb` and `api` cannot reference `store/`. |
| 5. Host JVM | Keep `PURE_JVM_FILES` free of `android.*`. Register new pure classes in `tools/check-arch.sh` and `Makefile` with plain `main()` tests on JDK 11+. |
| 6. UI | No AndroidX, `AlertDialog` or `Spinner` in `app/java/`. Use `UiKit` and `FormBuilder` with `--release 11 -Xlint:deprecation`. |
| 7. Manifest | No `BIND_ACCESSIBILITY_SERVICE` or `AccessibilityService` in the main Manifest or APK. The main APK must also declare zero USB permissions. |
| 8. Agent docs | `tools/check-agents.py` checks budgets, prose density, live paths, map headers and index parity, module ownership and a per-map source reference cap. |

- **Mandatory redaction** applies to every diagnostic report and upload. Strip credentials, tokens, proxy values and private paths. Keep secrets out of logs and backups.
- **Nix.** Use `--max-jobs 0` for substitution. Only allowlisted offline glue may build locally. Never combine `--max-jobs 1` with `--option fallback true`.
- **Responsiveness.** Load JNI bridges lazily so a cold `MainActivity` maps none. Keep I/O, `/proc`, logcat, probes and Nix off the UI thread.
- **While static locks remain**, serialize shared `/nix` writes with `SharedNixStore.NIX_LOCK`. Keep HTTP prefetch and `GUEST_GPU_LOCK`, `HOST_TURNIP_LOCK`, `HOST_SYSVK_LOCK` outside it. Never invert `WaylandServer.class` → `HOST_SYSVK_LOCK`.
- **Wayland.** Never hold `g_lock` across GPU, Binder or blocking calls. Serialize lifecycle via `g_lifecycle_lock` while present. Keep `g_vk_err_lock` and `g_wl_log_lock` leaf mutexes.
- **Zero internal compat shells.** Change all callers and tests together. Delete dead and test-only overloads. Preserve required persisted-data and wire migrations and Android API compatibility.

`make android-bins` requires 16 KB `PT_LOAD` alignment (`-Wl,-z,max-page-size=16384`) for every arm64 library, including PTY, audio and gamepad bridges.

| ELF | Additional requirements |
| --- | --- |
| `libjanux.so` | Standalone static PIE, no libc, `PT_INTERP` or `R_AARCH64_*` relocations. |
| `libzinkkopper.so` and `libvgbm.so` | No `DT_NEEDED` or Android/RELR relocations. No internal `JUMP_SLOT` or `GLOB_DAT` in vGBM. |
| `libwlbridge.so` | No static dependency on EGL, GLES or Vulkan. |
| `libhardware.so` | Export unversioned `hw_get_module` and `call_once` without `VERDEF`. |

### Architecture Discipline & Stop-and-Refactor Triggers (Anti-Band-Aid Rule)

**Architectural soundness overrides outdated map implementation details.** Preserve the observable contract. Split, rename or delete internals as needed and update or delete stale map notes in the same change.

Stop adding patches when any trigger below applies. Extract the responsibility and test the failure path. If extraction crosses the authorized scope, propose the change and identify the affected callers.

| Stop when the change would… | Structural response |
| --- | --- |
| Cancel another layer’s implicit behavior, e.g. add an env flag to undo preload injection | Give one layer explicit launch policy and test its consumers. |
| Grow a capped class or giant constructor (`SessionManager`, `PrefsStore`, `TurnipActivity`) with parameters or rollback booleans | Extract a resource owner or move policy into its domain. |
| Copy a third companion bridge or extractor | Share the implementation and keep each companion’s permission rules explicit. |
| Fix a second bug in the same concurrency or lifecycle path | Put transitions and cleanup under one owner or state machine. Test conflicting event orders. Do not patch the race with sleeps, retries or flags. |
| Call or extend a dead `LinuxService` static compatibility facade | Route callers to the actual owner and remove the unused forwarder. |

### Known Debt — Do Not Imitate

| Current debt | Direction when touched |
| --- | --- |
| `SessionManager.InstanceSession` has 23 parameters and manual rollback | Pair acquisition and release under one owner. |
| `PrefsStore` has reverse dependencies and setters with runtime effects | Separate stored values from applying policy. |
| `LinuxService` static compat facades and global locks | Expose the owner and narrow synchronization. |
| `OronixActivity` rebuilds with `removeAllViews()` and defers redraws for switches | Update persistent rows while preserving focus and scroll. |
| Scattered `/run/` marker files | Identify readers and writers, then consolidate publication and cleanup. |
| In-process Vulkan probing | Preserve crash protection and isolate risky work. |
| Duplicated `usb/` and `api/` bridge and extraction code | Share mechanics while preserving separate permission ceilings. |
| Untested Android orchestration paths | Extract testable decisions and verify Android lifecycle behavior separately. |

## 4. Common Commands & CI Pitfalls

```bash
make i18n
./tools/check-arch.sh
make test-java
make test-jni
make test-janux
make -C janux test SUITE=fs
make test                 # all three host suites
python3 -m unittest tools/test_check_agents.py tools/test_gen_release_manifest.py -v
make sync-assets
make android-bins
make apk                  # release with R8 and DEX checks
make apk BUILD_TYPE=debug
```

Ubuntu glibc with `_FORTIFY_SOURCE=3` and `-Werror` catches ignored return values even with `(void)` casts. Check results and avoid literal `NULL` for `__nonnull` arguments. See the build map for the smoke compile and ARM64 toolchain details.

## 5. UI, Release & Documentation

- Keep Android permissions in Global Settings. Use categorized, instant-save `OronixActivity` cards for more than five actions. Preserve scroll, wrap chips and avoid duplicate actions or decorative row icons.
- Sync settings changes with `SettingsSearchLogic`, its test, `MainActivity.openSettingsSearchTarget()`, both locales in `app/i18n/` and paired English and `docs/zh-CN/` pages. Run `make i18n`.
- Increment `android:versionCode` by one for **each** RC and final release. Match `android:versionName` in `app/AndroidManifest.xml`, `MirrorLogic.DEFAULT_USER_AGENT` and `OronixActivity.FALLBACK_VERSION` to the tag without `v`.
- RCs (`vX.Y.Z-rcN`) target the next version and leave `## Unreleased` intact. For `vX.Y.Z` promote it to `## vX.Y.Z (YYYY-MM-DD)` before tagging. See the release map for publication.
- For notable user changes append `### 中文` and `### English` entries under `## Unreleased` in `CHANGELOG.md`. Preserve history and omit RC headings. Write short top-level summaries with indented detail bullets. Telegram strips details. Cite diagnostic IDs only in details and the commit body or trailer (`Refs: OX-XXXXXX`).
- Document boundaries, real pitfalls and verification in the owning map. Claim new modules in `<!-- owns: ... -->` and run `./tools/check-arch.sh`. Keep feature logs and drifting test or file counts out of this guide.

## 6. External Companion Repositories

| Repository | Role |
| :--- | :--- |
| `Era-Nova/oronix-gpu` | Oronix Driver Spec v1 packs (Turnip, PanVK universal & Kirin 990), ECDSA P-256 signed `catalog/v2/index.json` & `rules-seed.json`. |
| `Era-Nova/oronix-mirrors` | ECDSA P-256 signed official mirrors, Quick Profiles, GitHub proxies, extra caches & source catalog (`catalog/v1/index.json` & `mirrors-seed.json`). |
| `Era-Nova/oronix-packages` | Managed `bases.{desktop,cli}`, zero-compile glue packages, `app-recipes.json`, presets, Store seeds, legacy `updates-v1.json`. |
| `Era-Nova/oronix-keyboard` | Zero-network, zero-permission `Oronix KeyBridge` companion APK (`today.honkai.oronix.keybridge`, Binder IPC v1, same cert). |
| `Era-Nova/oronix-usbbridge` | Zero-network `Oronix UsbBridge` companion APK (`today.honkai.oronix.usbbridge`, Binder IPC v1, policy ceiling) + Linux CLIs. |
| `Era-Nova/oronix-api` | Zero-network `Oronix API` companion APK (`today.honkai.oronix.api`, Binder IPC v1, 5-domain policy ceiling) + `oronix-api-tools`. |
| `qrzbing/nur-packages` | Built-in NUR Flake package source paired with Honkai Attic binary cache (`NixStoreLogic.QRZ_NUR_SOURCE_ID`). |
