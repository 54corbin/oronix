<!-- owns: app/jni/audio/, app/jni/gamepad/, app/java/today/honkai/oronix/usb/ -->
<!-- tests: make test-jni && make test-java -->

# Audio, Gamepad & USB OTG / Storage

PulseAudio TCP v21 <-> AAudio playback & opt-in mic capture (`libpabridge.so`), virtual evdev/hidraw gamepad bridge (`libgpbridge.so`), opt-in per-instance `Oronix UsbBridge` OTG broker (`UsbServer`), companion-embedded `oronix-usb-tools` + virtual USB serial (`VttySupervisor`, `/dev/ttyACM*` / `/dev/ttyUSB*`), and zero-restart hot-plug removable USB storage (`/mnt/usb`).

## 1. Scope & Key Files

| Path | Role |
| :--- | :--- |
| `app/jni/audio/pabridge_priv.h`, `app/jni/audio/pabridge.c`, `app/jni/audio/pa_proto.c`, `app/jni/audio/pa_aaudio.c`, `app/jni/audio/pa_dsp.c`, `app/jni/audio/pa_cmd.c` | PulseAudio native TCP v21 server (`libpabridge.so`): 256B cookie, DSP, AAudio playback & `g_rec_hub` mic |
| `app/java/today/honkai/oronix/PulseServer.java`, `app/java/today/honkai/oronix/platform/AudioFocusController.java`, `app/java/today/honkai/oronix/platform/AudioFocusLogic.java` | Root JNI anchor (lazy-loaded) + audio focus & dynamic `MICROPHONE` FGS mode policy |
| `app/jni/gamepad/gpbridge.c`, `janux/include/jx_vinput_proto.h`, `janux/src/jx_vinput.c` | Virtual evdev/hidraw daemon (`libgpbridge.so`), frozen `OXGP` wire contract & guest interceptor |
| `app/java/today/honkai/oronix/GamepadServer.java`, `app/java/today/honkai/oronix/input/GamepadLogic.java`, `app/java/today/honkai/oronix/input/GamepadApi31.java` | Root JNI anchor (lazy-loaded), device classification & API 31+ `VibratorManager` rumble |
| `app/java/today/honkai/oronix/usb/UsbBridgeLogic.java`, `app/java/today/honkai/oronix/usb/UsbServerLogic.java`, `app/java/today/honkai/oronix/usb/UsbStorageLogic.java`, `app/java/today/honkai/oronix/usb/UsbToolsLogic.java` | Pure-JVM USB companion policy, VFS/broker protocol, `/mnt/usb` planner & static arm64 ELF64 / vtty helpers |
| `app/java/today/honkai/oronix/usb/UsbBridgeProtocol.java`, `app/java/today/honkai/oronix/usb/UsbBridgeVerifier.java`, `app/java/today/honkai/oronix/usb/UsbBridgeClient.java` | Zero-wake Binder IPC v1 client & peer signer verifier for `today.honkai.oronix.usbbridge` |
| `app/java/today/honkai/oronix/usb/UsbVfsManager.java`, `app/java/today/honkai/oronix/usb/UsbServer.java`, `app/java/today/honkai/oronix/usb/UsbStorageManager.java`, `app/java/today/honkai/oronix/usb/UsbToolsExtractor.java` | Symlink-safe `/dev/bus/usb` + `/sys` + udev projection, `SOCK_SEQPACKET` broker, `/mnt/usb` & verified companion tool extractor |
| `app/java/today/honkai/oronix/platform/VttySupervisor.java`, `janux/include/jx_vtty_proto.h`, `janux/src/jx_vtty.c` | Serialized per-instance `vtty-daemon` supervisor, frozen `TTY1` wire contract & guest `/dev/ttyACM*` / `/dev/ttyUSB*` interceptor |
| `janux/include/jx_vusb_proto.h`, `janux/src/jx_vusb.c`, `app/jni/pty/ptybridge.c` | Cross-refs: frozen `USB1` wire contract, guest USB interceptor & `SCM_RIGHTS` / `usb-sdl-hid` helpers |

## 2. Runtime Flow & Contracts

```text
Audio:   Guest PA TCP v21 (256B cookie) -> libpabridge.so -> AAudio playback / shared g_rec_hub mic
Gamepad: Android InputDevice -> GamepadServer -> libgpbridge.so <-> oxvd: AF_UNIX <-> janux/src/jx_vinput.c
USB OTG: Guest /dev/bus/usb | oronix-usb -> /run/user/0/usb.sock (SEQPACKET+SCM_RIGHTS) -> UsbServer -> UsbBridge
vTTY:    Guest /dev/ttyACM* | /dev/ttyUSB* -> janux/src/jx_vtty.c <-> /run/oronix/vtty/{ctl,data} <-> VttySupervisor
Storage: Android StorageManager/media -> UsbStorageManager -> /mnt/.android-storage + <no_backup>/usb-storage:/mnt/usb
```

### Audio (`PulseServer`, `libpabridge.so`, `AudioFocusLogic`)

- PulseAudio native TCP v21 (`oronix-sink` / `oronix-source`, 48 kHz default, max 16 clients / 12 playback / 4 record streams) backed by AAudio.
- Opt-in mic capture runs one shared AAudio hub (`g_rec_hub`) fanned out across concurrent guest recorders.
- Packed 64-bit atomics (`g_mic_state`, `g_mic_preset_state`, `g_source_state`) synchronize tear-free hot-plug/mute/preset/kill-switch state with instant `AAUDIO_CALLBACK_RESULT_STOP` on disable.
- `AudioFocusLogic.desiredFgsMode` drives least-privilege dynamic API 30–35 `FOREGROUND_SERVICE_TYPE_MICROPHONE` in `LinuxService`.

### Gamepad (`GamepadServer`, `libgpbridge.so`, `jx_vinput_proto.h`)

- Projects virtual `/dev/input/event*` (major 13, minor 64+) and `/dev/hidraw*` (major 240) + uevent + `FF_RUMBLE`.
- Uses abstract `AF_UNIX` client bind addresses `oxvd:<e|h><idx><r|w>:<16-hex-cookie>` (stateless across `dup`/`fork`/`execve`/`SCM_RIGHTS`, carries open mode & linearizes pending `write(EV_FF)` before control ioctls).

### USB OTG (`UsbServer`, `Era-Nova/oronix-usbbridge`) & Hot-Plug Storage

- Standalone zero-network companion APK (`today.honkai.oronix.usbbridge`, frozen Binder IPC v1, `PROTOCOL_VERSION=1`, companion-owned policy ceiling `off`/`ask`/`allow_attach`, pure-C11 Linux CLIs `oronix-usb`, `oronix-usb-serial`, `oronix-usb-flash`).
- Shares release signing cert, 4 vendored Java contract classes (`CompanionPackageVerifier`, `UsbBridgeLogic`, `UsbBridgeProtocol`, `UsbBridgeVerifier`), and `jx_vusb_proto.h` (`make check-sync` & `make verify-apk`).
- Zero-cost when disabled: `UsbServer` allocates 0 threads, 0 sockets, and 0 Binder connections unless USB Bridge is enabled AND an instance registers.
- `UsbVfsManager` projects symlink-safe `/dev/bus/usb`, `/sys/bus/usb/devices`, `/run/udev/data/c189:*`, and `/sys/dev/char/189:*` (cleanly sharing `vinput` dirs when gamepad is active).

### USB Broker Protocol & Hot-Plug `/mnt/usb`

- Per-instance `SOCK_SEQPACKET` + `SCM_RIGHTS` broker speaks `jx_vusb_proto.h` (`VUSB_OP_OPEN`/`LIST`/`REQ_PERM`/`STATUS`/`SUBSCRIBE_UEVENT`) on `/run/user/0/usb.sock`.
- Pushes live `NETLINK_KOBJECT_UEVENT` datagrams non-blockingly via `PtyBridge.sendUnixPacketNoWait` (capped at **16 subscribers/instance**).
- Opt-in `<rtDir>/usb-sdl-hid` marker instructs `app/jni/pty/ptybridge.c` to export `SDL_HINT_HIDAPI_LIBUSB=1`.
- `UsbStorageManager` projects validated `/storage/<UUID>` volumes live without instance restart via `/mnt/.android-storage` + atomic symlink-only `<no_backup>/usb-storage/<runtimeId>:/mnt/usb`.

### Companion USB Tools, Per-Instance Opt-In & Virtual Serial (vTTY)

- **Per-instance opt-in & migration**: `Instance.usbBridgeEnabled` defaults to `false`; effective USB requires both the global switch and instance flag (`UsbToolsLogic.isUsbEffectivelyEnabled`). `InstanceStore` runs a one-time migration (`PrefsStore.isUsbPerInstanceMigrated`) enabling existing instances if legacy global USB was already ON.
- **Verified companion tool extraction**: `UsbToolsExtractor.extractOrReuse(ctx, activeDirNames)` runs one `CompanionPackageVerifier.verifySameSignaturePackage` check, streams `assets/bin/arm64-v8a/oronix-usb-tools` (`<= 4 MiB`), and validates static arm64 ELF64 (`0 PT_INTERP`, `0 DT_NEEDED`) via `UsbToolsLogic`.
- Staged `0555` binary + relative symlinks (`oronix-usb`, `oronix-usb-serial`, `oronix-usb-flash`) commit atomically to `<no_backup>/usb-tools/<verCode>-<lastUpdateTime>/`, mounted `:ro` at `/run/oronix/usb-tools:ro` (`PATH` via `/etc/profile.d/oronix-usb-tools.sh`).
- **Virtual serial (`VttySupervisor` + `janux/include/jx_vtty_proto.h`)**: each USB+tools-enabled `InstanceSession` owns one persistent `final VttySupervisor` running `oronix-usb-serial --vtty-daemon /run/oronix/vtty` (`fakeRoot=true`) with serialized `lifecycleLock`, non-blocking `stateLock`, pause (`stop()`) vs. permanent `close()`, `restartIfAllowed()`, and `{250, 500, 1000, 2000}ms` crash backoff.
- `janux/src/jx_vtty.c` activates when `/run/oronix/vtty` is bound, exposing `/dev/ttyACM<0..15>` (major 166) & `/dev/ttyUSB<0..15>` (major 188) over `oxtt:<a|u><idx><r|w>:<16-hex-cookie>` abstract `AF_UNIX` streams + `SOCK_SEQPACKET` ioctl/`flock` RPCs (`TTY1`).

## 3. Hard Invariants

### Audio Privacy, Cookie & Concurrency

- **256-byte `0600` random cookie** (`PA_COOKIE_LEN = 256`, 5 s auth timeout) required before any PulseAudio command (`app/jni/audio/pabridge.c`, `app/jni/audio/pa_cmd.c`).
- **Mic disabled by default**: requires opt-in + runtime `RECORD_AUDIO` + dynamic `MICROPHONE` FGS, exposing a foreground notification badge, one-tap `Disable Mic` kill-switch, and `AppLogStore` audit events.
- **`MIC_CFG_LOCK` & Dekker barrier**: `MIC_CFG_LOCK` is a leaf lock protecting `setMicConfig` (never blocks UI on `nativeStop()`); `g_rec_hub` enforces a Dekker `SEQ_CST` RT callback barrier across concurrent recorders.

### USB Security, Kill-Switch & Locking

- **Zero USB permissions in main APK**: `app/AndroidManifest.xml` declares zero USB permissions — only `<queries><package android:name="today.honkai.oronix.usbbridge"/></queries>`.
- **1-tap Disconnect USB & canonical global toggle**: `LinuxService.setUsbBridgeEnabled(ctx, on)` (and `disableUsbNow(ctx)` / `ACTION_DISABLE_USB`) is the sole global ON/OFF path, invoking `SessionManager.onUsbBridgeDisabled()` exactly once per OFF (serially pausing `VttySupervisor`s on `vttyExec` and wiping `<vttyDir>`), `UsbServer.disconnectAllSessions()`, and `UsbStorageManager.disconnectAllSessions()`.
- **Startup kill-switch & tool safety**: `SessionManager.startInstance()` and `UsbServer.registerInstance()` recheck `PrefsStore.isUsbBridgeEnabled` at commit so in-flight daemons cannot survive a kill-switch; `UsbToolsExtractor` validates exclusive app UID, sole-signer SHA-256, `<= 4 MiB` cap, and static arm64 ELF64 (`0 PT_INTERP`, `0 DT_NEEDED`) and degrades to `null` on older companions.
- **Leaf locking & caps**: `UsbStorageManager.LOCK` is never held across `StorageManager`, `registerReceiver`, filesystem I/O, or callbacks (0 threads/receivers when inactive); `UsbServer` caps uevent subscribers at 16/instance.
- **Lazy `.so` loading & boundaries**: `PulseServer` and `GamepadServer` stay pinned in `today.honkai.oronix` and lazy-load 16 KB aligned `libpabridge.so` / `libgpbridge.so`; `usb/` never imports `store/`.

## 4. Why & Footguns

### Gamepad Classification & `gpbridge.c` Traps

- **Never classify gamepads via raw `GamepadLogic.isGamepadSource(sources)` alone**: BLE HID keyboards with Consumer Control `ABS_VOLUME` report `SOURCE_JOYSTICK`, and OEM `/dev/uinput` daemons (e.g. `uinput-xiaomi`) advertise broad gamepad/touchscreen/keyboard sources.
- Always use `GamepadServer.isGamepadInputDevice()` / `GamepadLogic.isGamepadDevice()` (unconditional `isOemUinputVirtualDevice()` for `uinput*`, exact `SOURCE_TOUCHSCREEN`, and internal zero-VID/PID alpha-keyboard guards).
- Keep `HardwareKeyboardObserver` aligned via `GamepadLogic.isNonPhysicalVirtualInputDevice()`.
- **Never filter `caps == 0` in `app/jni/gamepad/gpbridge.c`**: `caps` tracks `FF_RUMBLE` capability only, so non-rumble gamepads legitimately have `caps == 0`.

### PulseAudio & USB Coexistence Traps

- **PulseAudio `PA_SOURCE_DYNAMIC_LATENCY` flag bit**: source `DYNAMIC_LATENCY` is `0x0040U`, NOT sink's `0x0080U` (`app/jni/audio/pabridge_priv.h`).
- **Shared `vinput` / `vusb` dir cleanup**: `UsbVfsManager` shares `/run/udev/data` and `/sys/dev/char` with gamepad `vinput`; only prune USB `c189:*` / `189:*` entries so active gamepad nodes stay intact.
- **Companion sync drift**: changes to `UsbBridgeLogic`, `UsbBridgeProtocol`, `UsbBridgeVerifier`, `CompanionPackageVerifier`, `janux/include/jx_vusb_proto.h`, or `janux/include/jx_vtty_proto.h` must be synced to `Era-Nova/oronix-usbbridge` (`make check-sync` & `make verify-apk`).
### Companion Tools & Virtual Daemon Pitfalls

- **Companion-embedded static tools over Nix**: bundle companion-coupled CLIs as static `aarch64-linux-musl` ELFs in companion APK `assets/` (never run by companion Android process; 0 permissions / 0 `.so` / 0 `NATIVE` DEX), extracted offline after sole-signer + static ELF64 checks and mounted `:ro` only for opted-in instances.
- **Single-owner `VttySupervisor` serialization**: never replace `InstanceSession.vtty` or spawn overlapping disable/reenable threads on `<vttyDir>` — route global ON/OFF via `LinuxService.setUsbBridgeEnabled` -> `SessionManager` `vttyExec` -> `VttySupervisor.lifecycleLock` (awaiting reap, reader exit & cleanup before restart).
- **Kill-switch commit & dedup**: recheck `PrefsStore.isUsbBridgeEnabled` on `SESSIONS.put()` / `UsbServer.registerInstance()` commit, and never fire `onUsbBridgeDisabled()` twice via redundant hooks.
- **Daemon power & directory lock invariants**: `vtty-daemon` must sleep in `poll()` until the earliest real deadline (no 50 ms idle clamps), hold non-blocking `flock` on `<vttyDir>/.lock`, and verify socket `(st_dev, st_ino)` before unlinking on exit.

## 5. Verification

```bash
# Native audio, gamepad & ptybridge host C tests
make test-jni
make build/pabridge_latency_test && ./build/pabridge_latency_test
make build/gpbridge_test && ./build/gpbridge_test

# Pure-JVM audio-focus, gamepad & USB tests + arch gate
make test-java

# Guest janux virtual input, USB & vtty syscall regression suites
make -C janux test SUITE=vinput
make -C janux test SUITE=vusb
make -C janux test SUITE=vtty
```

### Pure-JVM & Native Test Coverage

- Pure-JVM tests: `app/test/today/honkai/oronix/platform/AudioFocusLogicTest.java`, `app/test/today/honkai/oronix/input/GamepadLogicTest.java`, `app/test/today/honkai/oronix/usb/UsbBridgeLogicTest.java`, `app/test/today/honkai/oronix/usb/UsbServerLogicTest.java`, `app/test/today/honkai/oronix/usb/UsbStorageLogicTest.java`, `app/test/today/honkai/oronix/usb/UsbToolsLogicTest.java`.
- Native C tests: `app/test/pabridge_latency_test.c`, `app/test/gpbridge_test.c`, `janux/test/test_vinput/vinput_guest_test.c`, `janux/test/t_vusb.c`, `janux/test/t_vtty.c`.
