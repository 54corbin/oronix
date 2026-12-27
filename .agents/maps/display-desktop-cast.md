<!-- owns: app/java/today/honkai/oronix/display/, app/java/today/honkai/oronix/desktop/, wm/ -->
<!-- tests: make test-java && make test-jni -->

# Display, External Projection, `scrcpy` VD & Desktop WM

Rootless Android window lifecycle, API 35 ARR, external display projection (`WaylandPresentation`), `scrcpy --new-display` virtual-display refinements, and pluggable external Linux Desktop WM hosting (`oronix-wm-v1`).

## 1. Scope & Key Files

| Path | Role |
| :--- | :--- |
| `app/java/today/honkai/oronix/display/WaylandActivity.java`, `app/java/today/honkai/oronix/display/WaylandWindowHost.java`, `app/java/today/honkai/oronix/display/WaylandWindowRegistry.java` | Rootless per-window Activity, surface lifecycle & lock-free `WIN_X11_CACHE` |
| `app/java/today/honkai/oronix/display/WaylandTaskController.java`, `app/java/today/honkai/oronix/display/WindowTaskMatcher.java`, `app/java/today/honkai/oronix/display/WindowDisplayOverrides.java`, `app/java/today/honkai/oronix/display/WindowIconResolver.java`, `app/java/today/honkai/oronix/display/WaylandPopupController.java` | Multi-window task routing (`BAL_TRANSITION_GRACE_MS`), per-window display overrides, icons & popups |
| `app/java/today/honkai/oronix/display/WaylandViewportController.java`, `app/java/today/honkai/oronix/display/ViewportLayoutLogic.java`, `app/java/today/honkai/oronix/display/WaylandHudController.java`, `app/java/today/honkai/oronix/display/HudPoller.java`, `app/java/today/honkai/oronix/display/HudLogic.java` | Viewport scaling, API 35 ARR frame-rate voting & GPU/FPS HUD |
| `app/java/today/honkai/oronix/display/ExternalDisplayMonitor.java`, `app/java/today/honkai/oronix/display/ExternalDisplayController.java`, `app/java/today/honkai/oronix/display/ExternalDisplayLogic.java`, `app/java/today/honkai/oronix/display/ExternalProjectionHost.java`, `app/java/today/honkai/oronix/display/WaylandPresentation.java` | Secondary display detection, `"scrcpy"` virtual-display guard (`isScrcpyVirtualDisplayName`) & single-window `ASurfaceControl` projection |
| `app/java/today/honkai/oronix/display/TouchpadControllerActivity.java`, `app/java/today/honkai/oronix/display/TouchpadStartMenu.java`, `app/java/today/honkai/oronix/display/TouchpadDockView.java`, `app/java/today/honkai/oronix/display/TouchpadTopBarView.java`, `app/java/today/honkai/oronix/display/TouchpadModifierBarView.java`, `app/java/today/honkai/oronix/display/DockWindowContextMenu.java`, `app/java/today/honkai/oronix/display/DimWakeContainer.java` | Phone OLED touchpad companion & Graphics Tablet UI for external displays |
| `app/java/today/honkai/oronix/desktop/DesktopHostActivity.java`, `app/java/today/honkai/oronix/desktop/DesktopSessionHost.java`, `app/java/today/honkai/oronix/desktop/DesktopWmSupervisor.java`, `app/java/today/honkai/oronix/desktop/DesktopWmLogic.java` | External Linux Desktop WM host, process supervisor & `oronix-wm-v1` command/backoff policy |
| `wm/oronix-wm-niri/` | Reference Linux WM (`oronix_wm_niri.c`, `oronix_wm_proto.h`, `oronix-wm-niri.desktop`, `Makefile`, `flake.nix`, `test_niri.c`) |

## 2. Runtime Flow & Contracts

```text
Rootless local / external window -> ASurfaceControl direct (WaylandActivity / WaylandPresentation)
Desktop WM (X-Oronix-Desktop-WM) -> DesktopWmSupervisor -> /run/user/0/oronix-wm.sock (oronix-wm-v1) -> g_sink
scrcpy --new-display session     -> caller display pinning (setLaunchDisplayId) + ExternalDisplay auto-project guard
```

### API 35 ARR, External Projection & `scrcpy` Virtual-Display Polish

- `WaylandViewportController.Api35` invokes `View.setRequestedFrameRate` + `WindowManager.LayoutParams.setFrameRatePowerSavingsBalanced(false)` (via `ViewportLayoutLogic`).
- Single-window `WaylandPresentation` renders directly via `ASurfaceControl` on USB-C DP Alt Mode / HDMI / Miracast external displays while yielding by default to Samsung DeX and Android Desktop (`ExternalDisplayLogic`).
- `startActivityOnCallerDisplay` passes `ActivityOptions.setLaunchDisplayId(...)` so `DesktopHostActivity`, rootless Linux windows, and `TerminalActivity` launched from a `scrcpy --new-display` virtual display open on the caller's display instead of jumping back to the phone screen.
- `ExternalDisplayLogic.isScrcpyVirtualDisplayName` filters out `"scrcpy"` virtual displays during secondary-display detection so External Display auto-projection and `TouchpadControllerActivity` never hijack `scrcpy` sessions.

### External Linux Desktop WM (`desktop/`, `wm/oronix-wm-niri/`)

- Launched directly from any `.desktop` entry tagged `X-Oronix-Desktop-WM=true`; `DesktopWmSupervisor` spawns the WM via `PtyBridge.spawnPipe` (or `manual` socket attach).
- Applies bounded rapid-crash backoff (`MAX_RAPID_CRASHES = 3`, `{300, 800, 2000} ms`, reset after 10 s uptime) and exports `ORONIX_WM_SOCKET=/run/user/0/oronix-wm.sock` + `WAYLAND_DISPLAY=wayland-0`.
- `oronix-wm-v1` uses plain `read()`/`write()` on the hot path (0 `janux` `SIGSYS` traps; `SCM_RIGHTS` only once per `ORWM_C2H_OVERLAY_ATTACH`) with 1:1 `WLGPU_SCENE_{I,F}_*` layer layout driving the lazy-`dlopen` EGL/GLES2 desktop compositor sink (`app/jni/gpu/wlgpu_stream.c`).

## 3. Hard Invariants

- **Package & pure-JVM boundaries (Gates 4 & 5)**: neither `display/` nor `desktop/` may import `store/`; all `*Logic` classes and `WindowTaskMatcher` must contain zero `android.*` references.
- **Direct external `ASurfaceControl` path**: single-window `WaylandPresentation` renders directly via `ASurfaceControl` rather than routing through the Desktop WM EGL sink.
- **`scrcpy` virtual-display isolation**: `ExternalDisplayMonitor` / `ExternalDisplayLogic.isScrcpyVirtualDisplayName` must ignore `"scrcpy"` virtual displays for auto-projection while preserving physical USB-C / HDMI / Miracast displays.
- **Caller-display pinning**: activity launches originating from secondary or `scrcpy` virtual displays must preserve the caller's display ID via `startActivityOnCallerDisplay` (`setLaunchDisplayId`).
- **UI-thread close marshaling**: `WaylandServer.requestClose()` must marshal `markCloseRequested`/`notifyWindowChanged` onto `MAIN`; off-thread calls poison Android's view tree.

## 4. Why & Footguns

- **Spurious BAL alerts (`WindowTaskMatcher.BAL_TRANSITION_GRACE_MS = 600 ms`)**: `WaylandTaskController` defers BAL notifications while another `WaylandActivity` launch is in flight so rapid secondary dialogs during `onPause -> onResume` never emit false BAL warnings.
- **Do not `recreate()` `DesktopHostActivity` on `FLAG_SECURE` / config toggles**: recreating tears down the hosted `oronix-wm-v1` Desktop WM session; preserve the active surface and supervisor lifecycle.
- **External vs. virtual displays**: keep `isScrcpyVirtualDisplayName` scoped strictly to `scrcpy` virtual displays so wireless Miracast presentation displays still auto-project when configured.

## 5. Verification

```bash
# Pure-JVM display & desktop unit tests + arch gate
make test-java

# Native Wayland external-display, HUD, desktop sink & wm-ipc tests
make test-jni

# Reference external Linux WM host unit tests
make -C wm/oronix-wm-niri test
```

### Test Suites

- Display/Desktop Java tests: `app/test/today/honkai/oronix/display/ExternalDisplayLogicTest.java`, `app/test/today/honkai/oronix/display/HudLogicTest.java`, `app/test/today/honkai/oronix/display/ViewportLayoutLogicTest.java`, `app/test/today/honkai/oronix/display/WindowTaskMatcherTest.java`, `app/test/today/honkai/oronix/desktop/DesktopWmLogicTest.java`.
- Native C tests: `app/test/wl_external_display_test.c`, `app/test/wl_hud_test.c`, `app/test/wl_desktop_proto_test.c`, `app/test/wl_desktop_sink_test.c`, `app/test/wl_wm_ipc_test.c`. See also `docs/desktop-and-casting.md`.
