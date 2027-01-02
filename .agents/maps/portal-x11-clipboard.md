<!-- owns: app/java/today/honkai/oronix/portal/, app/java/today/honkai/oronix/x11/, app/java/today/honkai/oronix/api/ -->
<!-- tests: make test-java -->

# Portal, X11 Bridges, Clipboard & Oronix API

## Boundaries

`portal/` translates per-instance D-Bus requests to Android documents, dialogs and notifications. `x11/` handles X11 input, drops and clipboard exchange. `api/` brokers guest access to the companion. Keep codecs, policy, validation and XDND session logic Android-free. Trace grants and FD lifetime through the service, guest and recipient.

## Portals and file containment

- Start `dbus-daemon` only when installed and the instance has a managed runtime with no user bind for `/run/user/0/bus`. Use Nix `PATH` and `XDG_DATA_DIRS` for discovery. Use D-Bus SASL and wire framing. Report unexpected kills to reliability monitoring. Serve `org.freedesktop.portal` OpenURI, FileChooser v3 and Settings (Read, ReadAll and service theme broadcasts).
- `SessionSubsystems` owns the startup activation snapshot, including resolved GPU settings and structured instance `extraEnv` (always stripping `LD_PRELOAD`). No shell runs `~/.config/oronix/profile.sh`. Unsets omit snapshot keys only and cannot clear base vars inherited from `dbus-daemon`'s minimal env. Portal sends `UpdateActivationEnvironment` after `Hello` and before `RequestName`. Log failures and continue. Later `DISPLAY` changes and Wayland restarts do not refresh it.
- Keep `app/java/today/honkai/oronix/OronixDocumentsProvider.java` and `app/java/today/honkai/oronix/OronixClipProvider.java` pinned at root. Documents authority `today.honkai.oronix.documents` requires `MANAGE_DOCUMENTS`. Scope document IDs to instance home and downsample thumbnails.
- For both providers and OpenFile, enforce canonical root containment and block `.ssh`. Check `lstat`, open with `O_NOFOLLOW | O_CLOEXEC` and verify `S_ISREG` by fstat. Receive guest FDs with `MSG_CMSG_CLOEXEC` and validate inside instance home before Android handoff.
- Strip userinfo, path, query and fragment from OpenURI log labels. Retain ports only for loopback.
- In login shells, `zz-oronix-nix.sh` puts session tools ahead of Nix `xdg-utils` before user overrides. TUIs such as jcode run `xdg-open` by name, independently of `BROWSER`. Test both profiles together and keep fallback arguments intact.
- Keep FileChooser registered for portal-only clients like Zed. Default to native Wayland dialogs via zenity, then kdialog.
- Only opening files may use Android SAF, by fallback or explicit selection. SAF returns a mounted path or a read-only copy. Stage outside the runtime directory. Only the active request may publish. Delivered copies survive D-Bus exit. Saving and folder selection answer `Response` 2 without a Linux dialog. Use the session’s prepared `/bin/sh` spec for chooser helpers. Preserve live X11 fallback and never invent a Wayland address.
- Prevent recursive portals in chooser children with `GTK_USE_PORTAL=0` and `GDK_DEBUG=no-portals`. Quote each argv token. Put `--` before kdialog paths and keep `*` in Qt name filters to avoid MIME interpretation. Cancel the exact `GuestProcess` on Close. Drain native chooser workers on disconnect before removing their output directory. Read output using `O_NOFOLLOW` and fstat.
- Serve `org.freedesktop.Notifications` 1.2 and portal Notification v1 on normal and urgent Android channels. Support replacement, bounded expiry, actions and flood limits. Keep the receiver unexported, verify 128-bit session nonces in constant time and avoid notification trampolines on Android 12+.

## Oronix API

- Per-instance `/run/user/0/api.sock` uses `SOCK_SEQPACKET` and `SCM_RIGHTS` under `BridgeEndpointRegistry` (`SharedServiceLease`). Require global enablement and verify exclusive UID and sole signer SHA-256 of zero-network `today.honkai.oronix.api` before binding. Settings may bind independently of guest endpoints. Disable cancels calls and prevents new bindings. The request worker owns terminal socket writes and FD cleanup. Close late or duplicate result FDs immediately.
- Keep `api/` free of `platform/` imports. Inject host foreground checks per endpoint/call via `ApiHostPolicy` (fail-closed when absent). Respect all five companion policy ceilings from `DOMAIN_DEVICE` through `DOMAIN_NEARBY`. Present `EVENT_ACTION_REQUIRED` only for a matching pending call while foreground.
- Verify embedded `oronix-api-tools` offline through `core/` `CompanionToolsExtractor` (≤4 MiB static arm64 ELF64, no PT_INTERP or DT_NEEDED, exact `0555` binary and symlink inventory). Bind `/run/oronix/api-tools:ro` with `oronix-api` and only enable the 24 `termux-*` symlinks when compatibility is on.

## X11, drops and clipboard

- `DndBridge` and `X11ImeBridge` read session state through `X11SessionAccess.current()`. `OronixApp` installs the `platform/` implementation in the main process. Before installation lookups return no session or sockets. Keep `x11/` free of `platform/` imports.
- `XwaylandSupervisor` directly executes `xwayland-satellite -glamor none -nolisten tcp` with `WAYLAND_DISPLAY=wayland-0` and `RUST_LOG=info`. After exit or Unix socket loss, respawn on the next `ensureReady`. Runtime diagnostics probe the active X11 Unix socket and report `xwayland-socket` if it is missing. Without DRI3, append `lvp_icd.aarch64.json` for X11 fallback while retaining Wayland hardware ICDs.
- Respect the 104-byte X11 Unix socket limit. Query XTEST, inspect master and both XTEST and Xwayland slaves, and avoid occupied or modifier keycodes. Use up to 32 temporary slots, reload XKB and pace press/release pairs one character at a time for WPS Qt5 XEmbed.
- Keep virtual-modifier shortcuts FIFO with XTEST commits (queue limit 64). Keep Android provider I/O on the drop worker, separate from WM teardown. Route Android and desktop drops to `wl_data_device` or serialized XDND. Complete the atomic handshake at drop time, without hover-time XdndPosition previews.
- Sync UTF-8 text and PNG/JPEG/BMP up to 16 MiB. Inspect MIME and URI before text coercion. Android `coerceToText()` turns image URIs into pasted strings. Verify magic and size both ways. Stage host images asynchronously with dimension and pixel limits. Bound guest cache by file count and bytes and expose via `content://today.honkai.oronix.clipboard/...`.
- Keep ext and zwlr data control off by default. Hide primary selection from Box64 and never forward it to Android via `CB_CLIP_*`.

## Known Debt (Do Not Imitate)

- Trace marker readers before replacing `/run/user/0/portal-use-android-filechooser`. Only the chooser opt-in marker with no external projection permits `GTK_USE_PORTAL=1` and `GDK_DEBUG=portals`.
- Keep XDND serialized under `X11_DND_LOCK` while it exists.

## Verification

```bash
# Architecture checks + pure-JVM tests (DbusCodec, DocumentsLogic, PortalFileChooserLogic, ClipboardLogic, DndLogic, X11WireCodec)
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
java -cp build/test-classes today.honkai.oronix.x11.X11SessionAccessTest
java -cp build/test-classes today.honkai.oronix.x11.X11WireCodecTest

# Wayland integration plus upstream CopyCutPaste and PrimarySelection
make test-jni
make test-wlcs
```
