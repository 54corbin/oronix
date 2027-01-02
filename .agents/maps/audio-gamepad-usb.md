<!-- owns: app/jni/audio/, app/jni/gamepad/, app/java/today/honkai/oronix/usb/ -->
<!-- tests: make test-jni && make test-java -->

# Audio, Gamepad & USB OTG / Storage

## Bridge boundaries

Pinned `PulseServer` and `GamepadServer` lazy-load 16 KB aligned `libpabridge.so` and `libgpbridge.so` from `app/jni/audio/` and `app/jni/gamepad/`. `usb/` owns companion IPC, device projection, tools and storage. Keep it independent of `store/`. Follow policy changes through `LinuxService`, instance registration, Janux and guest clients.

Pulse and Gamepad use `SharedServiceLease` directly. `UsbServer` and `ApiServer` use it via `BridgeEndpointRegistry` (single-entry registration, lock-free teardown and per-generation companion activation). Each bridge keeps one holder per instance ID across native restarts until the last release. Wayland manages its holders and runs in `WaylandLifecycle`. Read running state without the lifecycle lock in input and JNI callbacks.

## PulseAudio and microphone privacy

- Require a random 256-byte cookie stored 0600 before accepting commands (5 s auth timeout). Native TCP v21 exposes `oronix-sink` and `oronix-source` at 48 kHz by default. Cap clients at 16, playback streams at 12 and recorders at four. Source dynamic latency is 0x0040, sink is 0x0080.
- Mic defaults off. Require user opt-in, runtime `RECORD_AUDIO` and least-privilege dynamic `MICROPHONE` foreground service on API 30–35. Only `LinuxService` publishes `AudioFocusLogic.resolveEffectiveMicState` to Pulse. Keep capture off before promotion, on denial and after destruction. Defer only a denied request from an active service. Disable before demotion and preserve the notification badge, one-tap disable and audit events.
- Share one AAudio capture stream across recorders. Publish hot-plug, mute, preset and disable state without tearing (packed 64-bit atomics). Disable must immediately return `AAUDIO_CALLBACK_RESULT_STOP`. Preserve the Dekker `SEQ_CST` real-time callback barrier. Keep `MIC_CFG_LOCK` a leaf and never block UI config on native shutdown.

## Gamepad and virtual input

- `janux/include/jx_vinput_proto.h` covers virtual evdev (major 13, minors 64+), hidraw (240), uevents and `FF_RUMBLE`. Zero caps means no rumble and remains a valid device.
- Abstract AF_UNIX address `oxvd:<e|h><idx><r|w>:<16-hex-cookie>` preserves open mode across dup, fork, exec and SCM_RIGHTS. Order pending `write(EV_FF)` before control ioctls.
- BLE HID keyboards may report `SOURCE_JOYSTICK` via Consumer Control `ABS_VOLUME`. Exclude OEM `uinput*` devices unconditionally. Retain exact touchscreen and internal zero-VID/PID alphabetic keyboard guards. Align virtual device filtering with physical keyboard detection.
- `GamepadServer.PhonePad` reserves one non-rumbling slot shared exclusively by the local overlay or projection. `PhoneGamepadLogic` routes each profile to evdev or Wayland keyboard/mouse. Aggregate duplicate bindings, stick directions and mining before releasing channels. Cancel through the old route before switching profiles or windows, blur, rotation and bridge teardown.
- `PhoneGyroController` listens only on opted-in, visible, focused pads outside tools. Fence old streams on route or mode changes. `PhoneGyroLogic` maps angular rate or tilt to stick or mouse velocity. Share one `GyroSpeed` multiplier across both modes, independent of touch sensitivity and the dead zone. Center tilt on activation. Share its 5° safe zone and speed with the dial. Expire input without recalibrating or releasing the thumb.
- `PhoneGamepadEditor` cancels input on entry. Keep shared actions and both orientations in one draft keyed by stable control IDs. Reserve the toolbar handle. Migrate legacy geometry only without a versioned file. Serialize atomic saves off the UI thread and publish only on success.
- Selection priority: manual per window, instance-scoped application binding, detected preset default. Recheck late window metadata. Never persist titles. Keep bindings and schemes in the same snapshot and drop references on deletion.
- `MinecraftLookLogic` arms mining only in Minecraft on a fresh stationary background contact. Never resize the optional look plane. Two background contacts cancel mining and stick frames, then scroll by vertical midpoint travel. Rebase the survivor without rearming. Preserve movement, D-pad and hotbar drags. Fire taps on lift, never on cancellation.

## USB authority and teardown

- Main APK declares no USB permissions. Query only `<host app ID>.usbbridge` for USB. Local builds use `today.honkai.oronix.local` as host, keeping component class names and Binder descriptors unchanged. The same-cert, zero-network companion owns the Binder v1 policy ceiling (`off`, `ask`, `allow_attach`).
- Guest USB requires both switches and instance registration. New instances default off. Keep the one-time migration from the legacy global setting. Settings may bind a verified companion with just the global switch. Disabled bridges never start a binding. Inactive storage needs no threads or receivers.
- Route global toggles and `ACTION_DISABLE_USB` through one transition. For each OFF, pause serial daemons and wipe their directories exactly once, disconnect all device and storage sessions, and recheck global state at session, broker and storage registration commit to defeat in-flight startup.
- `janux/include/jx_vusb_proto.h` defines USB1 at `/run/user/0/usb.sock` (per-instance seqpacket with SCM_RIGHTS). Preserve OPEN, LIST, REQ_PERM, STATUS and SUBSCRIBE_UEVENT. Deliver NETLINK_KOBJECT_UEVENT without blocking to at most 16 subscribers per instance.
- Project symlink-safe `/dev/bus/usb` and `/sys/bus/usb/devices`. Prune only `c189:*` in `/run/udev/data` and `189:*` in `/sys/dev/char` to preserve gamepads.
- Hot-plug validated `/storage/<UUID>` via `/mnt/.android-storage` and atomic symlinks in `<no_backup>/usb-storage/<runtimeId>:/mnt/usb`. Never hold the storage leaf lock across StorageManager, receiver registration, filesystem I/O or callbacks.

## Companion tools and virtual serial

- Extract `assets/bin/arm64-v8a/oronix-usb-tools` offline only after verifying exclusive UID, sole signer SHA-256, ≤4 MiB and static arm64 ELF64 with no PT_INTERP or DT_NEEDED. Older companions can lack tools. Keep musl CLIs in assets, never executed by the companion (no permissions, shared libraries or native DEX methods).
- Atomically publish the 0555 binary with relative `oronix-usb`, `oronix-usb-serial` and `oronix-usb-flash` links under `<no_backup>/usb-tools/<verCode>-<lastUpdateTime>`. Bind read-only at `/run/oronix/usb-tools` for opted-in instances and expose on login and non-login PATH.
- `janux/include/jx_vtty_proto.h` defines TTY1. Exact `/run/oronix/vtty` bind exposes `/dev/ttyACM<0..15>` (166) and `/dev/ttyUSB<0..15>` (188). Use `oxtt:<a|u><idx><r|w>:<16-hex-cookie>` streams and seqpacket ioctl/flock RPC.
- One owner per enabled session runs `oronix-usb-serial --vtty-daemon /run/oronix/vtty` with fake root. Serialize lifecycle separately from nonblocking state access. Bind each pause to the generation observed at the USB toggle. A pause allows resume and permanent close forbids it. Await child reaping, output release and directory cleanup before restart. Back off 250/500/1000/2000 ms on crashes.
- Poll until a real deadline without idle clamps. Hold nonblocking flock on `<vttyDir>/.lock`. Verify socket device and inode before unlink.

## Companion connections

Publish the USB session only after the first device list arrives. An empty list means no devices and can remove guest VFS entries. Refresh after publication to catch hot-plug events during registration. Attach permission waiters to their exact session before sending. Only a prompt needs a callback.

## Verification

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

Run `make check-sync` and `make verify-apk` in `Era-Nova/oronix-usbbridge` for vendored Java, USB1 and TTY1 contracts.
