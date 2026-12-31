# Oronix Wayland Lab

This separate debug APK exercises libwayland-server 1.26.0 and wlroots 0.20.3 on Android arm64, API 29+. The full application links the same server libraries and uses the Android adapter in `app/jni/wayland/upstream/`.

## Build and run

Use the project's Android build environment, Bash, a host C toolchain, GNU Make, Python 3, curl, tar with gzip and xz, patch, sha256sum and a host `wayland-scanner` with enum-header support or Expat headers to build it. The first build fetches the pinned source archives in [sources.sh](sources.sh). For offline builds put the same archives under `build/wayland-lab/src/` for Android and `build/wayland-host/src/` for host tests, or use one `WAYLAND_DEPS_SRC` directory for both.

```sh
make wayland-lab
adb install -r build/wayland-lab/wayland-lab.apk
pkg=today.honkai.oronix.waylandlab
adb shell am start -S -W -n "$pkg/.LabActivity"
adb logcat -s OronixLab OronixWL
```

The default run uses SHM in both panels. Pass `--ez dmabuf true` to the start command for SHM on the left and linear XRGB8888 DMA-BUF on the right. This requires access to the system DMA heap and a Vulkan driver capable of importing the allocation. The lab tries the system driver unless a host ICD has been staged in its private cache. For an external Android arm64 ICD, use the following commands from a shell with `HOST_ICD` set to the local file.

```sh
adb shell -T "run-as $pkg sh -c 'mkdir -p cache && cat >cache/driver.tmp && chmod 400 cache/driver.tmp && mv cache/driver.tmp cache/driver.so'" < "$HOST_ICD"
adb shell am start -S -W -n "$pkg/.LabActivity" --ez dmabuf true
```

After the result appears, press Back and wait for the `stopped` log before clearing the cache with `adb shell run-as "$pkg" rm -f cache/driver.so`. No driver is packaged. A driver failure fails the DMA-BUF test.

## What counts as a pass

Two concurrent libwayland clients connect over a private Unix socket. Each draws a 256×256 buffer, hides and remaps twice without a host resize, then sends 120 paced updates. Each mapping requests 33 frame callbacks and checks that none fire before commit. Round two destroys the buffer immediately and uses an O_RDONLY file for SHM. Each log must show 219 callbacks and 122 releases. The final panels should be teal (`#17af9b`) and orange (`#ff9235`). Press Back to tear down the server.

A single worker owns the wlroots objects. Its poll loop handles the Wayland event loop, cancellation, GPU fences and transaction notifications. Each connection has one fixed Android panel. wlroots manages xdg-shell state with a NULL renderer. Oronix maps the SHM file read-only and uses the existing guarded pixel copy. For DMA-BUF it holds the wlroots buffer until the GPU has finished reading. Frame callbacks follow Android transaction completions. The elapsed time measures this single-outstanding-frame exercise, including allocation and import, without the production mailbox.

[android.patch](android.patch) applies to temporary copies of the pinned sources. It supports read-only pools and rejects writable data access. For DMA-BUF v3 it permits a zero main device on Android, which has no DRM render node. The presenter handles import. [android-shm.c](android-shm.c) supplies the format table file pair using the app cache in place of POSIX shm_open.

This test has no production session routing, external application launch, desktop shell, popup placement, IME, or high-refresh scheduling policy. A passing run does not establish production parity.

## Full application pilot

`make wayland-pilot` builds the full Android application under the separate ID
`today.honkai.oronix.pilot` with the debug key. It uses the same compositor as `make apk`. The APK uses the production service, Janux, socket, callback queue,
window registry, Activity and wlgpu. The service thread owns the Wayland display,
seat, surfaces, layers and fence sources. JNI producers enqueue input and target
changes. The production APK excludes the launcher and test clients.

Use the same prerequisites as the lab. Select a device with `ANDROID_SERIAL`.
The following example starts a fresh pilot with an empty test instance for external
clients. It needs no installed distro or root access. The instance file is written
only on first use. The two binaries run in the debug app's cache directory.

```sh
make wayland-pilot
dir=build/wayland-pilot
pkg=today.honkai.oronix.pilot
entry=$pkg/today.honkai.oronix.PilotActivity
socket=/data/user/0/$pkg/no_backup/wl/wayland-0
adb install -r "$dir/build/oronix.apk"
adb shell "run-as $pkg mkdir -p files/instances/pilot cache"
adb shell -T "run-as $pkg sh -c 'test -e files/instances.json || cat >files/instances.json'" <<JSON
[{"id":"pilot","distroId":"nix","rootfsPath":"/data/user/0/$pkg/files/instances/pilot"}]
JSON
for name in probe rounds; do
    adb shell -T "run-as $pkg sh -c 'cat >cache/$name && chmod 700 cache/$name'" < "$dir/$name"
done
adb shell am start -W --activity-clear-task -n "$entry"
adb shell "run-as $pkg sh -c 'for i in \$(seq 1 100); do test -S no_backup/wl/wayland-0 && exit 0; sleep .1; done; exit 1'"
adb shell "run-as $pkg sh -c 'cd cache && ./probe $socket 240 5'"
adb shell "run-as $pkg sh -c 'cd cache && ./rounds $socket shm'"
adb shell am start -W --activity-clear-task -n "$entry" --ez stop true
```

The shell-only activity requires Android's DUMP permission. It starts an existing
instance through LinuxService. To run a guest application, supply its instance ID
and desktop entry key, for example `--es instance gtk-demo --es app oronix-gtk-demo.desktop`
when that fixture is installed. Stop the chosen session with `--es instance gtk-demo
--ez stop true`. Closing the launcher leaves session ownership with the service.
Check `adb logcat -s OronixWL` for ready, open, first frame, close and stopped.

`probe` takes a socket, frame count, hold time in seconds and optional SHM offset
(default 4352). It checks a synchronized child before and after parent commit,
popup configuration, callbacks and releases. Verify the blue root, green child
and orange popup separately in a screenshot. `rounds` exercises initial mapping,
two remaps, 33 ordered callbacks per mapping, early buffer destruction, and 120
paced frames. The SHM run includes an O_RDONLY file. Use `dma` in place of `shm`
when the pilot's own host driver supports linear DMA-BUF import. No GPU driver
or guest rootfs is packaged. PASS covers protocol observations. It does not
measure physical display timing.

These probes cover rootless presentation and remapping. Additional protocols,
desktop composition, clipboard transfers, device input and high refresh rates
need separate checks. `make test-jni` includes the real-socket host probes.
`make test-wlcs` runs the upstream suite with the system client library.
