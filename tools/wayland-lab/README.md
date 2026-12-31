# Oronix Wayland Lab

This separate debug APK exercises libwayland-server 1.26.0 and wlroots 0.20.3 on Android arm64, API 29+. The normal `make apk` path keeps its existing compositor and dependencies.

## Build and run

Use the project's Android build environment, Bash, a host C toolchain, GNU Make, Python 3, curl, tar with gzip and xz, patch, sha256sum and host `wayland-scanner` 1.26.0. The first build fetches the pinned source archives in [sources.sh](sources.sh). For offline builds put the same archives under `build/wayland-lab/src/`.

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
