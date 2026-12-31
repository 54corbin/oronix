<!-- owns: app/jni/wayland/ -->
<!-- tests: make test-jni -->

# Wayland Compositor (`libwlbridge.so`)

## Compositor boundary

`app/java/today/honkai/oronix/WaylandServer.java` is the pinned, lazy JNI anchor. `app/jni/wayland/wlbridge.c` runs the server loop. Follow client requests in `app/jni/wayland/` through commit, presentation in `app/jni/gpu/`, release and disconnect. Each rootless xdg_toplevel maps to one ANativeWindow with child ASurfaceControl layers for popups, subsurfaces and cursors.

- Keep `libwlbridge.so` 16 KB aligned with no static `DT_NEEDED` on EGL, GLESv2 or Vulkan. Load the EGL/GLES2 desktop sink on demand.
- `app/jni/wayland/oronix_wm_proto.h` defines `oronix-wm-v1` at `/run/user/0/oronix-wm.sock`. Use read/write for frames to avoid Janux SIGSYS traps. Send SCM_RIGHTS only once per `ORWM_C2H_OVERLAY_ATTACH`.

`make wayland-pilot` builds a separate debug app with the wlroots adapter in `app/jni/wayland/upstream/`. The service thread owns its display, seat and buffer references. MAIN enqueues changes by window ID. See `tools/wayland-lab/README.md` for real socket and guest checks. Default builds retain the existing compositor.

## Lock order and presentation

- Serialize GPU init, `nativePrepare` and `nativeFinish` with `g_lifecycle_lock` outside `g_lock`. WM startup and shutdown use `g_ipc.ctl_lock`. Never hold `g_stream_ctl_lock` or `g_lock` while joining IPC. Never hold `g_lock` across GPU, EGL, Vulkan, Binder, ASurfaceControl, JNI callbacks, blocking I/O or per-layer `op_lock`.
- Only the Java-owned service thread drains the native FIFO, outside the lock. Other producers enqueue and wake it. Resume complete buffered requests without waiting for POLLIN. Batch between messages and grow the queue when a batch exceeds its budget.
- Keep GPU capability queries lock-free, `g_vk_err_lock`, `g_wl_log_lock` and `wlgpu_win.lock` as leaves, and `WaylandServer.class` → `HOST_SYSVK_LOCK` acyclic.
- `isRunning()` reports the published run on every thread. Gate window operations on `visibleOnMain()` until MAIN activates that run. Stop wakes the loop. The owner invalidates the run, releases acquired resources in finally and queues MAIN cleanup before any successor starts. Cancel stale events and preserve OPEN (including PID) through CLOSE on MAIN.
- Keep paced and uncapped dmabuf commits nonblocking for both roots and subsurfaces. A one-slot mailbox coalesces frames (max busy 3, age below 500 ms). Two transactions can overlap the current slot. Waiting for completion in the loop stalls 120/144 Hz displays.
- Keep SHM/RGBA cursor waits (40 ms) independent of blocking dmabuf waits (100 ms). Detach or destroy must invalidate in-flight presents via generation change and abort waiting. Discard busy submissions for the replaced target and its children. Retain the newest unsubmitted buffer until a target is available. Keep held child buffers separate from synchronized commits. Release buffers and balance the subsurface count.
- `wp_presentation` v1 consumes full 64-bit `CLOCK_MONOTONIC` nanoseconds through Java and JNI vsync. Report `seq = 0` and `VSYNC` on physical displays. Never fabricate `HW_CLOCK`.
- Promote feedback only for accepted content. Release fenced buffers by client and resource identity even after popup dismissal. Check attachment sequence against reuse, committed tree membership and vsync eligibility. Discard culled desktop windows. With no feedback in flight skip clocks and object scans in O(1). Keep the disabled HUD check a relaxed atomic.

## Wire and input behavior

| Protocol | Required behavior |
| --- | --- |
| `wl_shm_pool` | Validate signed offset ≥0 and positive width, height and stride before overflow-safe 64-bit bounds checks. Validate resize. Preserve `INVALID_FORMAT`, `INVALID_STRIDE` and `INVALID_FD`. |
| Surface tree | Splice pending frame callbacks into the synchronized cache or committed FIFO. Only applied commits can fire. Cancel without done on destruction. Flush nested caches on ancestor commit or desync. Reject nonpositive scale with `INVALID_SCALE`. Use attach offsets through v4 and only `wl_surface.offset` from v5. |
| Region and pointer | Honor input regions in tree hit tests (16 fixed rectangles, four-way subtract, bounding-box fallback). Clamp confinement to `(x1 - 1) * 256`. Preserve implicit drag grabs and re-hit-test stationary pointers on commit. |
| `wp_viewporter` | Source coordinates are surface-local 24.8. Avoid dividing by scale twice. Enforce `BAD_SIZE` and `OUT_OF_BUFFER`. |
| xdg shell and decoration | Start each map with a bufferless commit and role configure. Track all configure serials per xdg_surface, including decoration and popup changes. Latch early decoration modes until the first role layout ends the configure sequence. Acks for earlier maps cannot authorize a new one. Reject cyclic parents and handle `ORPHANED`. |
| `zwp_pointer_constraints_v1` | Coordinate locked/confined relative motion with Android pointer capture. Invalidate cached view geometry on scale or layout changes. |
| `zwp_text_input_v3` | Floor cursor offsets to UTF-8 boundaries. Clear preedit with `preedit_string(NULL, 0, 0)`. |
| Clipboard | Keep ext and zwlr data-control managers off unless explicitly enabled. Preserve focused `wl_data_device`. Isolate `zwp_primary_selection_v1` from Android and hide it from Box64. Never issue `CB_CLIP_*` for primary selection. |

A NULL attachment followed by commit retires mapped content, input and presentation feedback. Keep the host identity and layout for remapping. Losing an Android target preserves the protocol mapping. Pair a single OPEN with CLOSE on role teardown.

## Kernel and OEM pitfalls

- Stage XKB keymaps beside the socket with `O_WRONLY`, chmod 0400, reopen `O_RDONLY | O_NOFOLLOW`, verify inode by fstat and unlink immediately. If SELinux blocks `/proc/self/fd` reopen, fall back to a memfd with `F_SEAL_FUTURE_WRITE | F_SEAL_SEAL`.
- Never add `F_SEAL_WRITE` to an O_RDWR memfd. Linux before 6.7 can reject `mmap(PROT_READ, MAP_SHARED)` with EPERM, breaking Chromium and Electron 43 XKB loading.
- OEMs may suppress logcat. Retain display errors, rate-limited dmabuf failures and first-frame summaries in a 32 KiB BSS ring sanitized for JNI Modified UTF-8. Reading it must never load the bridge.

## Known Debt (Do Not Imitate)

The global compositor lock couples unrelated clients. When a lifecycle race recurs, make one owner responsible for the affected buffer or surface through commit, cancellation and release. Keep the lock order above during migration.

## Verification

```bash
# Run all Wayland C suites + GPU/audio/pty/gamepad host C tests
make test-jni

# Run targeted Wayland C suites (reuses cached build/libwlcore_host.a)
make build/wl_run_test && ./build/wl_run_test
make build/wl_callback_order_test && ./build/wl_callback_order_test
make build/wl_glock_decouple_test && ./build/wl_glock_decouple_test
make build/wl_primary_selection_test && ./build/wl_primary_selection_test
make build/wl_log_test && ./build/wl_log_test
make build/wl_desktop_sink_test && ./build/wl_desktop_sink_test
make build/wl_wm_ipc_test && ./build/wl_wm_ipc_test
```

Optional `make test-wl-client` exercises the real socket with libwayland-client. `make test-wlcs` runs upstream conformance through `app/test/wlcs/`. Run `make android-bins` for dependency and alignment checks and `make apk` for `tools/verify-dex-contracts.py`.
