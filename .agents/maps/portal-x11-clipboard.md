<!-- owns: app/java/today/honkai/oronix/portal/, app/java/today/honkai/oronix/x11/, app/java/today/honkai/oronix/api/ -->
<!-- tests: make test-java -->

# Portal, X11 Bridges, Clipboard & Oronix API

## 1. Scope & Key Files

| Area | Path & Key Files |
| :--- | :--- |
| Root ContentProviders | `app/java/today/honkai/oronix/OronixDocumentsProvider.java`, `app/java/today/honkai/oronix/OronixClipProvider.java` |
| XDG Portal (Android) | `app/java/today/honkai/oronix/portal/` — `PortalBridge.java`, `PortalDbusSession.java`, `PortalOpenUri.java`, `PortalFileChooser.java`, `PortalNotification.java`, `PortalNotificationReceiver.java`, `PortalActivity.java`, `SafPathResolver.java` |
| XDG Portal (Pure-JVM) | `app/java/today/honkai/oronix/portal/` — `DbusCodec.java`, `DocumentsLogic.java`, `PortalFileChooserLogic.java`, `PortalNotificationLogic.java` |
| API Bridge (Android) | `app/java/today/honkai/oronix/api/` — `ApiBridgeClient.java`, `ApiBridgeProtocol.java`, `ApiBridgeVerifier.java`, `ApiServer.java`, `ApiToolsExtractor.java` |
| API Bridge (Pure-JVM) | `app/java/today/honkai/oronix/api/` — `ApiBridgeLogic.java`, `ApiServerLogic.java`, `ApiToolsLogic.java` |
| X11 & Clipboard (Android) | `app/java/today/honkai/oronix/x11/` — `WaylandClipboardBridge.java`, `DndBridge.java`, `X11DndBridge.java`, `X11ImeBridge.java`; `app/java/today/honkai/oronix/platform/XwaylandSupervisor.java` |
| X11 & Clipboard (Pure-JVM) | `app/java/today/honkai/oronix/x11/` — `ClipboardLogic.java`, `DndLogic.java`, `X11WireCodec.java`, `XdndClientSession.java` |
| Cross-Layer Callers | `app/java/today/honkai/oronix/WaylandServer.java`, `app/java/today/honkai/oronix/distro/DesktopEntryLogic.java`, `app/java/today/honkai/oronix/core/GuestConfigLogic.java`, `janux/src/jx_elf.c` |
| Tests | `app/test/today/honkai/oronix/portal/` (`DbusCodecTest`, `DocumentsLogicTest`, `PortalFileChooserLogicTest`, `PortalNotificationLogicTest`), `app/test/today/honkai/oronix/api/` (`ApiBridgeLogicTest`, `ApiServerLogicTest`, `ApiToolsLogicTest`), `app/test/today/honkai/oronix/x11/` (`ClipboardLogicTest`, `DndLogicTest`, `X11WireCodecTest`), `app/test/wl_clipboard_test.c`, `app/test/wl_primary_selection_test.c` |

## 2. Runtime Flow & Contracts

### Per-Instance XDG Desktop Portal & DocumentsProvider
- `PortalDbusSession` supervises one `dbus-daemon` per running instance and speaks D-Bus SASL/wire framing via `DbusCodec`.
- Unexpected `dbus-daemon` exits are reported through `ReliabilityMonitor.recordSigkill()` for diagnostics attribution.
- `PortalBridge` serves `org.freedesktop.portal.OpenURI`, `org.freedesktop.portal.FileChooser` v3, and `org.freedesktop.portal.Settings` (`Read`/`ReadAll`, plus theme-change broadcasts from `LinuxService`).
- `OronixDocumentsProvider` (`today.honkai.oronix.documents`, `MANAGE_DOCUMENTS`) projects each instance's home directory via `DocumentsLogic` doc IDs, thumbnail downsampling, and `lstat`/`O_NOFOLLOW` checks.
- `PortalOpenUri` handles `OpenURI` and `OpenFile` (`recvmsg(..., MSG_CMSG_CLOEXEC)`), validating regular files inside instance home before handing URIs to Android via `OronixDocumentsProvider`.

### FileChooser Default Policy
- `PortalFileChooser` defaults to Linux-native Wayland dialogs by invoking `zenity` and falling back sequentially to `kdialog`.
- Keeping `org.freedesktop.portal.FileChooser` v3 registered ensures pure-portal apps (e.g., Zed) still reach Linux-native dialogs seamlessly.
- If neither `zenity` nor `kdialog` is installed, or when the user opts into Android SAF, `PortalFileChooser` falls back to `PortalActivity` + `SafPathResolver`.

### Native Linux Desktop Notifications (FDO + Portal)
- `PortalNotification` serves both `org.freedesktop.Notifications` (Spec 1.2) and `org.freedesktop.portal.Notification` v1 over per-instance D-Bus (`PortalDbusSession`) via pure-JVM `PortalNotificationLogic`.
- Posts to normal/urgent Android channels with replacement, bounded expiry timers, action buttons, flood rate-limiting, Privacy Mode redaction, and 128-bit session-nonce verified callbacks (`PortalNotificationReceiver`).

### Oronix API Bridge (`api/` Host Broker & Companion IPC)
- `ApiServer` brokers per-instance `SOCK_SEQPACKET` + `SCM_RIGHTS` RPCs (`/run/user/0/api.sock`, `ApiServerLogic`) from guest `oronix-api` / optional `termux-*` CLIs to `ApiBridgeClient` (0 threads & 0 Binder wakes when disabled).
- `ApiBridgeClient` verifies exclusive UID + single-signer SHA-256 against zero-network `today.honkai.oronix.api` (`ApiBridgeVerifier`), tracks 5-domain policy ceilings (`DOMAIN_DEVICE`..`DOMAIN_NEARBY`), and launches `ApiBridgeActionActivity` for `EVENT_ACTION_REQUIRED` only when foreground & unlocked.
- `ApiToolsExtractor` + `ApiToolsLogic` verify companion-embedded static arm64 ELF64 `oronix-api-tools` (0 `PT_INTERP`, 0 `DT_NEEDED`, `<= 4 MiB`) offline and bind-mount `/run/oronix/api-tools:ro` with `oronix-api` (plus 24 `termux-*` symlinks when `isApiTermuxCompatEnabled` is ON).

### Xwayland Supervision, X11 IME & XDND
- `XwaylandSupervisor` spawns `xwayland-satellite -glamor none -nolisten tcp` per instance, writes `<rtDir>/xwayland-display`, and respawns if the Unix socket disappears or the process exits.
- `X11ImeBridge` connects over raw Unix sockets (`X11WireCodec`, `MAX_SUN_PATH = 104`), queries `XTEST`, scans all keyboard devices (Master, XTEST slave, Xwayland slave), allocates safe temporary keycodes (`MAX_SLOTS = 32`), reloads XKB, and emits paced XTEST KeyPress/KeyRelease pairs.
- `X11ImeBridge` queues jobs in a bounded `LinkedBlockingQueue` (`MAX_QUEUE_JOBS = 64`) and exposes `X11ImeBridge.runOrdered()` to keep soft-keyboard virtual-modifier shortcuts strictly FIFO with in-flight XTEST commits.
- `DndBridge` dispatches Android drops and local Desktop DnD (`DndBridge.deliverStagedDrop`) to Wayland `wl_data_device` or `X11DndBridge`.
- `X11DndBridge` runs an atomic drop-time XDND handshake via `XdndClientSession` (omitting hover-time `XdndPosition` live preview) serialized under `X11_DND_LOCK`.

### Bidirectional Text & Image Clipboard
- `WaylandClipboardBridge` syncs Android `ClipboardManager` ↔ `WaylandServer` (`libwlbridge.so`) for both UTF-8 text and images (PNG/JPEG/BMP, `ClipboardLogic.MAX_IMAGE_BYTES` = 16 MiB).
- Host image copies stage asynchronously on `CLIP_IO` (`stageHostImage()` / `stageHostImageCore()`), verify magic bytes, and transcode within `MAX_TRANSCODE_DIM` / `MAX_TRANSCODE_PIXELS`.
- Guest image copies arrive via `onGuestClipboardFile()`, verify magic bytes and size, prune the cache (`MAX_GUEST_FILES` / `MAX_GUEST_CACHE_BYTES`), and expose `content://today.honkai.oronix.clipboard/...` via `OronixClipProvider`.

## 3. Hard Invariants

- **Root anchor pinning (Gate 2)**: `OronixDocumentsProvider` and `OronixClipProvider` must stay in package `today.honkai.oronix` (`tools/check-arch.sh`).
- **Symlink & `.ssh` containment**: `OronixDocumentsProvider`, `PortalOpenUri.OpenFile`, and `OronixClipProvider` must enforce canonical root containment, `lstat` + `O_NOFOLLOW | O_CLOEXEC` + `fstat` `S_ISREG`, and block `.ssh` exposure.
- **OpenURI log privacy**: `PortalOpenUri` must log via `DocumentsLogic.formatOpenUriLogLabel()`, preserving `:port` only for loopback URIs while stripping userinfo, path, query, and fragment.
- **Opt-in Android FileChooser gate**: export `GTK_USE_PORTAL=1` and `GDK_DEBUG=portals` ONLY when opt-in `/run/user/0/portal-use-android-filechooser` exists and external projection is not active.
- **Anti-portal recursion & safe argv**: spawned `zenity`/`kdialog` always set `GTK_USE_PORTAL=0` and `GDK_DEBUG=no-portals`, shell-quote all argv tokens, terminate `kdialog` flags with `--`, guard cancellation against PID reuse via `PortalFileChooserLogic.CancelGate`, and read output files via `O_NOFOLLOW` + `fstat`.
- **Xwayland Zink opt-out & Lavapipe append**: `XwaylandSupervisor` must unset `LD_PRELOAD MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER DISPLAY` and export `ORONIX_DISABLE_ZINK_SHIM=1`; `DesktopEntryLogic.buildLaunchScript()` must append `GuestConfigLogic.LVP_VK_ICD` (`lvp_icd.aarch64.json`) on X11 paths.
- **X11 serialization**: all XDND handshakes must hold `X11_DND_LOCK`; soft-keyboard virtual-modifier shortcuts targeting X11 windows must route via `X11ImeBridge.runOrdered()`.
- **Clipboard privacy & primary-selection isolation**: `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` stay off by default (`g_allow_data_control = 0`, opt-in `PrefsStore.isAllowDataControl`); `zwp_primary_selection_v1` never emits `CB_CLIP_*` to Android and stays hidden from Box64 (`c->is_box64`).
- **Desktop notification security**: `PortalNotificationReceiver` stays `exported="false"`, checks per-session 128-bit nonces in constant time, respects Privacy Mode redaction, and avoids Android 12+ notification trampolines.
- **API Bridge zero-wake & FD cleanup**: `ApiBridgeClient` never binds unless global API Bridge is enabled & same-signer verified; `ApiBridgeClient.invokeAsync()` and `ApiServer` unconditionally close `ParcelFileDescriptor`s on every path.
- **Pure-JVM zero-Android boundary (Gate 5)**: `DbusCodec`, `DocumentsLogic`, `PortalFileChooserLogic`, `PortalNotificationLogic`, `ApiBridgeLogic`, `ApiServerLogic`, `ApiToolsLogic`, `ClipboardLogic`, `DndLogic`, `X11WireCodec`, and `XdndClientSession` must contain zero `android.*` references.

## 4. Why & Footguns

- **Removing `ORONIX_DISABLE_ZINK_SHIM=1` breaks Xwayland**: `janux/src/jx_elf.c` (`maybe_restore_zink_preload()`) restores `/run/user/0/libzinkkopper.so` into `LD_PRELOAD` for glibc ELFs whenever a hardware Vulkan/Zink env is active; `XwaylandSupervisor` relies on this env opt-out to stay clean.
- **Why X11 apps need `LVP_VK_ICD` appended**: `xwayland-satellite -glamor none` provides no DRI3 hardware WSI; appending `lvp_icd.aarch64.json` lets X11 Vulkan clients fall back to Lavapipe without breaking Wayland hardware ICDs.
- **Never call `ClipData.Item.coerceToText()` on `image/*` URIs**: Android stringifies the `content://` URI into plain text and corrupts guest pastes; `WaylandClipboardBridge` checks MIME/URI before taking the text fast-path.
- **XTEST slave keycode & WPS pacing traps**: allocating a keycode used by modifiers or occupied on the XTEST slave device breaks typing, so `X11ImeBridge` queries every keyboard device and paces commits one character at a time for WPS's Qt5 XEmbed shell.
- **`kdialog` filter & leading-dash filename traps**: always pass `--` before paths in `buildKdialogArgv()` and keep `*` in name filters so Qt's `kdialog.cpp` classifies them as name filters rather than MIME filters.
- **Never omit `MSG_CMSG_CLOEXEC` in `PortalOpenUri`**: received guest FDs must stay close-on-exec and pass rootfs `S_ISREG` checks before wrapping into Android `ParcelFileDescriptor`s.

## 5. Verification

```bash
# Architecture gates + pure-JVM tests (DbusCodec, DocumentsLogic, PortalFileChooserLogic, ClipboardLogic, DndLogic, X11WireCodec)
make test-java

# Targeted pure-JVM runs
java -cp build/test-classes today.honkai.oronix.portal.DbusCodecTest
java -cp build/test-classes today.honkai.oronix.portal.DocumentsLogicTest
java -cp build/test-classes today.honkai.oronix.portal.PortalFileChooserLogicTest
java -cp build/test-classes today.honkai.oronix.portal.PortalNotificationLogicTest
java -cp build/test-classes today.honkai.oronix.api.ApiBridgeLogicTest
java -cp build/test-classes today.honkai.oronix.api.ApiServerLogicTest
java -cp build/test-classes today.honkai.oronix.api.ApiToolsLogicTest
java -cp build/test-classes today.honkai.oronix.x11.ClipboardLogicTest
java -cp build/test-classes today.honkai.oronix.x11.DndLogicTest
java -cp build/test-classes today.honkai.oronix.x11.X11WireCodecTest

# Host C Wayland clipboard & primary-selection isolation suites
make test-jni
./build/wl_clipboard_test && ./build/wl_primary_selection_test
```
