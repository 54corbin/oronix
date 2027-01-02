[← README](../README.md) | English | [简体中文](zh-CN/desktop-and-casting.md)

# Desktop, External Display & `scrcpy` Virtual Display

Oronix includes a built-in pure-C Wayland compositor, on-demand rootless X11 (`Xwayland`), audio/gamepad/portal bridges, external display projection with Graphics Tablet Mode, pluggable external Linux Desktop Window Managers (`oronix-wm-v1`), and built-in refinements for streaming to a PC with `scrcpy --new-display`.

**System bars:** Oronix hides the status and navigation bars by default on the home screen, in terminals and Linux windows, and on the phone gamepad during projection. Swipe inward from a screen edge to reveal them briefly. **Settings → Window & Display → System Bars** (formerly **Status Bar**) now defaults to **Always Hide** instead of **Hide Only in Landscape**. Existing selections still apply. Android controls the bars in multi-window mode.

---

## Display Modes at a Glance

| Mode | Best For | Multi-Window Model | Audio & Input |
| :--- | :--- | :--- | :--- |
| **On-Device Multi-Window** | Everyday use on phones, tablets, foldables, and Samsung DeX / Android Desktop | Each Linux top-level window maps 1:1 to a native Android multitasking window (split-screen, freeform, recents) | Local Android AAudio; touch, stylus, relative trackpad, captured mouse, physical keyboard, IME, virtual gamepads |
| **External Display Projection** | Connecting a phone or stylus tablet to a USB-C DP Alt Mode / HDMI monitor or Miracast TV | Single-window `ASurfaceControl` external-display projection with floating 4-edge glass Dock, All Apps Start Menu, and `Alt+Tab` cycling (auto-yields to DeX / Android Desktop) | Local Android audio routing; phone acts as a pure-black OLED Touchpad Companion, ExpressKeys rail, or **Graphics Tablet**, plus captured mouse & direct keyboard |
| **External Linux Desktop WM (`oronix-wm-v1`)** | Full multi-window Linux desktop inside a single Android surface on tablets, external displays, or virtual displays | Any `.desktop` entry tagged `X-Oronix-Desktop-WM=true` (e.g., `oronix-wm-niri` or custom user WM packages) launches `DesktopHostActivity` to manage all windows of that instance | Shared native AAudio, zero-copy desktop compositor sink, dual-sibling hardware cursor, IME, KeyBridge shortcuts, clipboard, drag-and-drop, and gamepads |
| **PC Streaming (`scrcpy --new-display`)** | Using Linux apps or a full Linux Desktop WM from a PC over USB or Wi-Fi ADB | 1 large virtual display hosting a full Desktop WM (recommended), or 2–3 concurrent `--new-display` windows for individual rootless apps | PC hardware-accelerated video + Opus playback audio (`--audio-source=playback`); UHID keyboard, mouse, and gamepad passthrough (or SDK mouse on Android 10–14) |

---

## Native Wayland & Rootless X11 Windows

### 1:1 Android Multitasking Windows

Oronix's shared Wayland compositor maps every Linux top-level window 1:1 to an Android multitasking window, supporting:

- **Android split-screen & freeform windows**, **Multi-Resume foreground stacking** (without spurious background-launch notifications), **secondary-display targeting**, **desktop/XR wide layouts** (with pointer/ray hover), and standard Android Recents.
- **Per-window viewport and virtual resolution** support centered `1:1`, aspect-fit and client-chosen sizes. Save a default per app or switch in **Running Tasks**. In `client` and `client@fit` modes, resizable windows can still request maximization or fullscreen on the available canvas.
- **Per-app display & launch overrides**: long-press any app card inside an instance to customize DPI scaling, window size & virtual resolution, orientation, IME layout & auto-popup, Back action, launch recipe, arguments, and environment variables.

### On-Demand Rootless X11

Legacy X11 applications automatically launch rootless `Xwayland` via `xwayland-satellite`, complete with:

- **X11 Unicode / CJK IME** input from Android soft or hardware keyboards.
- **Android → X11 `XDND` drag-and-drop** for dragging files, images, and text into X11 apps such as WPS Office.

For the full list of implemented Wayland protocols, see [Architecture](./architecture.md).

---

## Input, Clipboard & Drag-and-Drop

### Touch, Virtual Trackpad & Captured Mouse

- **Direct touch & hardware cursor**: Default direct touch with touch-to-pointer fallback for desktop apps that do not handle touch directly, plus hardware-composited cursors, pipelined 120/144 Hz `dmabuf` presentation, and per-display peak refresh-rate requests (including Android 15+ / API 35+ ARR high-Hz voting).
- **Relative Trackpad mode** (**Settings → Touch & Trackpad**, opt-in): Turns the entire screen (including letterbox bars) into a laptop-style touchpad with physical-millimeter acceleration, 1-finger move/tap/double-tap-drag, 2-finger tap right-click, 2-finger scroll and pinch (with automatic `Ctrl+Wheel` fallback for apps without native pinch gesture support), and safe 3-finger tap middle-click (plus an optional 3-finger drag middle-click toggle).
- **Captured physical mouse**: Uses Android pointer capture for 1:1 raw relative deltas in 3D apps and games. Press **`Ctrl+Alt+G`** (customizable) at any time to release pointer capture.
- **Desktop peripherals**: Supports mouse side back/forward buttons and full numpad input (`NumLock`).

### Stylus & Pen Support

- Native **pressure**, **tilt**, **hover distance**, and **barrel buttons**, with hardware tablet cursor support and automatic pointer fallback.
- **Hardened palm rejection** with **2-finger pinch breakout**, so you can rest your palm while still pinching to zoom.
- **Pen / eraser switching** supporting standard tail eraser buttons as well as **OPPO / OnePlus Pencil double-tap**.

### IME, Keyboard Shortcuts, Modifier Rail, HUD & Back Navigation

- **Wayland CJK / Unicode IME**. Rootless windows default to **Pan to Cursor** to keep the Linux window size stable. **Settings → Soft Keyboard** also offers **Floating Overlay** and **Resize Window**. Long-press an app card to change its layout or automatic keyboard behavior.
- **Hardware Keyboard & Shortcuts** (**Settings → Hardware Keyboard & Shortcuts**, zero extra permissions):
  - Choose local **Physical Keyboard Input (Local / Desktop / XR)** mode (**Android IME Bridge (Default)** vs. **Direct Passthrough (Desktop / XR)**), and under **Android IME Bridge** optionally enable the single-screen **Android IME Window with Physical Keyboard** policy (**Hidden (Default)** / **Floating Button (Manual On-Demand)** / **Auto-Follow Text Input (Candidate Bar)**) so IMEs with compact hardware candidate bars (e.g., Gboard) can display candidates without blind typing.
  - Customize **Unlock Pointer** (default `Ctrl+Alt+G`), **Cycle External Windows** (default `Alt+Tab`, with `Shift` reverse cycling and safe presets such as ``Alt+` `` / `Ctrl+Alt+Tab`), **Toggle Start Menu** (default `Ctrl+Alt+Space`), and **Toggle Android IME** (default disabled; presets `Ctrl+Alt+K` / `I` / `O`) live across all open windows and external displays.
  - Remap 5 physical key slots (`CapsLock` → `Esc`/`Left Ctrl`/`Left Super`/disabled, `Right Alt` → `Left Super`/`Right Ctrl`/`Esc`, `Right Ctrl` → `Left Super`/`Right Alt`, `Esc` → `CapsLock`/`` ` ``, `` ` `` → `Esc`) before host shortcuts evaluate, with automatic `CapsLock` lock-bit handling and per-side modifier separation.
  - Built-in chord recorder detects OS/OEM shortcut hijacking in real time and offers one-tap safe preset chips; `onKeyPreIme()` recovers chords and remapped keys from Android IMEs without breaking CJK composition.
  - **Optional Oronix KeyBridge Companion APK (`today.honkai.oronix.keybridge`)**: Separate `~42 KB` (release), zero-permission (zero `INTERNET`, `canRetrieveWindowContent="false"`) companion APK ([`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)) that reclaims OS-hijacked `Super/Win`, `Alt+Tab`, `Alt+F4`, and opt-in `Esc`/`Ctrl+Space` without adding Accessibility permission to the main APK.
- **Floating Modifier & MMB Rail + Soft-Keyboard Shortcut Routing** (**Settings → Touch & Trackpad**, off by default): Collapsible left- or right-edge pill providing `Ctrl`, `Shift`, `Alt`, `MMB` (with Blender Continuous Grab support), `Esc`, `Undo`, and a quick `Pad` toggle (tap = one-shot, hold = chord, long-press or double-tap = lock). Active `Ctrl`/`Alt`/`Super` also routes soft-keyboard text edits and `Backspace`/`Delete` (including line-start and Emoji surrogate pairs) as Linux evdev shortcuts across Wayland and X11 windows without breaking normal CJK/Shift typing. See [Keyboard, IME, Shortcuts & KeyBridge](./keyboard-and-ime.md) for the full guide.
- **Performance HUD** (**Settings → Performance HUD**, off by default): Optional touch-passthrough capsule showing live GPU rendering mode and FPS.
- **Configurable Back Navigation** (**Settings → Window Back Action**, overridable per app): Always dismisses open popup menus first, then triggers your chosen action — **`Esc` (default)**, `XF86Back`, move window to background, double-back close, or ignore (prevents accidental edge swipes while drawing or gaming).

### Clipboard & Drag-and-Drop

- **Bidirectional clipboard** syncs plain UTF-8 text (up to **1 MiB**) and raster images (up to **16 MiB**) between Android and Linux. The app with keyboard focus receives clipboard offers. After you switch apps, the previous app can finish one copy triggered by its last key press, mouse press or touch if the clipboard is unchanged.
- **Linux middle-click primary selection**: Works across Linux Wayland apps while staying strictly isolated from Android's system clipboard (and disabled for Box64 clients).
- **Android → Linux drag-and-drop**: Drag files, images, or text from Android apps in split-screen or freeform mode directly into Wayland and X11 Linux windows.
- **CLI clipboard (`wl-copy` / `wl-paste`)**: Disabled by default to prevent unfocused background processes from snooping your clipboard (opt in under **Settings → Rendering & Compatibility**; see [Security & Limitations](./security-and-limitations.md)).

---

## Audio, Virtual Gamepads & Desktop Portals

### Audio (PulseAudio → AAudio)

- Built-in PulseAudio TCP bridge feeding low-latency Android **AAudio** playback (down to **18–25 ms** on hardware MMAP streams, with safe latency floors for FastMixer and Bluetooth A2DP), automatic native sample-rate resampling, automatic stream reopen across output route switches, and ALSA-to-PulseAudio routing for ALSA-only apps.
- **3-state Audio Focus policies** (**Settings → Audio & Microphone**):
  - **Standard (Default)**: Soft-mutes on focus loss or calls, ducks on short notifications, and restores automatically.
  - **Duck Only (Never Mute)**: Lowers volume when other apps play or calls arrive; never mutes on focus loss.
  - **Ignore Audio Focus**: Mixes Linux audio freely with Android music or podcasts.
- **Headphone-unplug protection**: Disconnecting wired or Bluetooth headphones automatically soft-ramps Linux audio to mute without pausing guest playback clocks, and displays a one-tap **Restore Audio** notification.
- **Opt-in Microphone Capture (`oronix-source`)**: Disabled by default under **Settings → Audio & Microphone** (requires runtime `RECORD_AUDIO` permission). Fans out a single shared Android **AAudio** input stream across concurrent Linux recorders with anti-aliased resampling, incremental `peak_detect` metering, live PulseAudio hot-plug events, 3 selectable Android HAL presets (**Voice Communication**, **Standard Recording**, **Unprocessed/Raw**), live recording status in the service notification, and a one-tap **Disable Mic** kill-switch.

### Virtual Gamepad Bridge

- Exposes up to **16 connected USB, Bluetooth, or built-in handheld Android gamepads** into Linux guests as standard `/dev/input/event*` devices with live hotplug events, automatically filtering out OEM kernel `/dev/uinput` virtual injectors (such as `uinput-xiaomi`), touchscreen/alphabetic omni-injectors, and BLE HID keyboards while preserving non-rumble controllers and DualSense touchpads.
- Supported physical controllers offer dual-motor rumble on Android 12+ and single-motor fallback on Android 10–11. **Settings → Gamepad** provides bridge and rumble switches, connected devices, and a rumble test.

For instructions, go to **Settings → Gamepad** or search Settings for **Phone Gamepad**. Tap **Local windows and desktop** to open the floating modifier rail settings. During projection, open the gamepad from the phone’s touchpad toolbar without enabling the rail.

### On-screen gamepad without projection

1. Enable **Settings → Touch & Trackpad → Floating Modifier Rail** (off by default). Check that **Settings → Gamepad → Enable Gamepad Bridge** is on (the default).
2. In a local Linux app window or Linux desktop, expand the rail on the left or right edge. Tap **Gamepad** next to **Pad**. The rail collapses and translucent controls appear over the game. During pointer capture, **Gamepad** is below **Unlock**.
3. Tap the down arrow at the top center to expand the toolbar. Tap the **current profile name** to switch profiles or **Layout** to [customize the controls](#customize-the-controls).
4. Expand the rail and tap **Gamepad** again to disconnect.

Both entry points share the same profiles and controller slot, so only one can be active at a time. Each profile saves portrait and landscape layouts separately.

### Gyro aim on the device and during projection

Tap the down arrow at the top of the gamepad. The **gyroscope icon** turns motion controls on or off and collapses the toolbar. Cyan means on. The **Rel / Tilt** button beside it shows the current mode. Tap it to switch modes without changing the on/off setting. The phone and projection share both settings. Gyro aim is off by default.

- **Rel (Relative swipe, default):** Turn the phone to move the mouse or deflect the right stick. When you stop turning, the cursor stays where it is and the stick returns to center.
- **Tilt (Tilt to move):** When you enable motion controls or switch to Tilt, hold the phone at a comfortable angle. That angle becomes the center when the toolbar closes. You don't need to lay the phone flat. To recalibrate, turn motion controls off and back on.

In Tilt mode, watch the **tilt indicator** near the top of the gamepad. While the dot stays inside the cyan ring (within 5° of center), the view stays still. When the dot crosses the ring, it turns amber and the view starts moving slowly in that direction. Tilt farther to move faster. The outer arc grows with speed. Bring the dot back inside the ring to stop without snapping back.

**Standard gamepad** profiles combine gyro aim with your thumb on the right stick. **Minecraft** and **General keyboard and mouse** profiles move the menu cursor. If a game locks the pointer, holding a tilt keeps turning the camera. Swipe-to-look can stay off. Two-finger scrolling pauses gyro aim.

**Long-press the gyroscope icon** to adjust aim speed on any screen. If the toolbar has room, you can also tap the current multiplier. **Settings → Gamepad → Motion controls → Gyro aim speed** opens the same slider.

Drag the slider from **0.1× to 5×**, tap **+ / −** for 0.05× steps, or reset to **1×**. Tap **Save** to apply. Both modes and all profiles share this speed on the phone and during projection. Your previous sensitivity carries over. Speed affects gyro input to the right stick and mouse, not touch controls or the safe zone.

**Motion controls** also lets you switch modes or invert the Y axis. Aiming pauses while the toolbar or layout editor is open or the game loses focus. If the sensor is unavailable, Oronix turns the switch off and shows a message. Touch controls still work.

### Portals & Android File Access

- Runs an on-demand `dbus-daemon` and minimal `xdg-desktop-portal` providing:
  - **`OpenURI` & `OpenFile`**: Opens links (`http`, `https`, `mailto`, `tel`) and zero-permission local home files (`file://` / `xdg-open`) in Android apps.
    Terminal apps such as jcode that use `xdg-open` can hand links to Android. For source locations like `src/main.c:12:3` or `src/main.c#L12`, the portal opens the file, not a specific line. An exact filename takes priority.
  - **`FileChooser` (Linux-native first)**: GTK, Qt, and Electron apps use their built-in Linux file dialogs by default, while pure-portal apps such as Zed launch in-container `zenity` or `kdialog` Wayland dialogs returning direct container paths. An opt-in **Android File Picker (SAF)** mode for opening files is also available under **Settings → File Dialogs**; saving and folder selection always use a Linux dialog (automatically preferring Linux native while projecting to an external display).
  - **`Settings`**: Syncs Android light/dark appearance preferences to Linux apps.
- **Android Files integration**: A built-in zero-permission document provider exposes each instance's home directory in Android's Files app and system pickers, enforcing symlink-escape checks and excluding `.ssh`.

---

## External Display Projection & Graphics Tablet Mode

Connect a **USB-C DisplayPort Alt Mode / HDMI** monitor or **Miracast** wireless presentation display and configure behavior under **Settings → External Display**:

- **Single-window `ASurfaceControl` projection**: Renders Linux windows directly on the external monitor at its native refresh rate with independent external display VSync, live resolution/scaling updates, automatic **`4K → 1080p Fit`** HWC scaling (plus **Native 1×**, **Native 2× (HiDPI)**, **1080p Fit**, and **720p Fit** presets), and seamless unplug handback to your phone screen.
- **DeX & Android Desktop cooperation**: Auto-yields to Samsung DeX and Android 15–16 native desktop mode by default, controlled by a 3-state mode preference (**Auto (Recommended)**, **Force Oronix Projection**, or **Native Multi-Window Desktop**). Virtual displays created by `scrcpy` are automatically ignored by auto-projection so PC streaming never conflicts with external monitor mode.
- **Pure-black OLED Touchpad Companion**: Your phone acts as a full-screen OLED touchpad (with **Default OLED Dim Mode** to reduce burn-in), a landscape **left/right mirrorable vertical ExpressKeys rail**, and a **`Shift` / `Ctrl` / `Alt` / `Super` / `MMB`** modifier bar. Plugging in a physical mouse drives the external display's hardware cursor directly.
- **Graphics Tablet Mode** (for stylus tablets & pen-enabled phones):
  - **Hybrid** (finger trackpad + absolute stylus with palm rejection) or **Pen Only** lock (blocks single-finger and palm touches while keeping 2-finger zoom and pan).
  - **Aspect-ratio-locked active-area framing** so circles never stretch, **`100%` / `75%` / `50%`** active area scaling, **left-handed 180° flip**, and app-following tablet cursor or always-reticle hardware cursor modes.
- **External desktop controls**:
  - **4-edge macOS-style floating glass Dock** with an **All Apps** Start Menu launcher — toggleable via **`Ctrl+Alt+Space`** (customizable, works even with 0 open windows), supporting hardware-keyboard direct typing (including first-character CJK composition without popping the phone soft keyboard), highlighted first match with `Enter` / soft-keyboard Search to launch, and remap-aware `Esc` dismissal — plus a dark long-press menu and customizable **`Alt+Tab`** window cycling.
  - **Direct Passthrough (Desktop / XR)** for physical keyboards (configured under **Settings → Hardware Keyboard & Shortcuts** for single-screen/Desktop/XR and **Settings → External Display** for external displays) so hardware typing never triggers a phone keyboard bar, plus on-demand phone CJK IME that never resizes the external window.
  - Native Linux file dialogs appear directly on the external monitor.

### Use your phone as a gamepad

1. Check **Settings → Gamepad → Enable Gamepad Bridge** (on by default). Tap **Project** to show a Linux game on the monitor. On Android native desktop, use the floating modifier rail instead.
2. Tap the **gamepad icon** in the top bar of the phone’s touchpad to enter fullscreen. The phone hides the touchpad toolbar without changing touchpad mode or the external display. Tap the down arrow at the top center to show the toolbar and the up arrow to hide it.
   - If the game only detects controllers at startup, switch to gamepad mode with the instance running, then launch the game from **All Apps** in the toolbar. The phone uses one of the 16 shared controller slots.
   - Before a window opens, you can edit **Layout** but cannot switch profiles yet. Save the layout as the default for Standard gamepad to use it automatically in games that match that preset.
3. Press **Back** or open the toolbar and tap **Touchpad** to return without ending projection. Switching back or unplugging the display disconnects the virtual controller. This mode applies only to the current controller session.

The standard gamepad has twin analog sticks, an eight-way D-pad, ABXY, LB/RB, L3/R3, Select/Start and LT/RT. In evdev mode, each trigger reports a digital button and an axis (0 released, 1023 pressed). The phone does not rumble. Switching windows, losing focus, pausing or rotating releases held buttons and resets axes.

#### Customize the controls

On the device or during projection, focus the Linux game window in Oronix. Tap the top arrow, then the **current profile name**.

- **Bind to current app**: Choose one built-in or personal profile for this app in this Linux instance. Use **Change binding** or **Unbind profile** here later. Deleting a profile removes all its bindings.
- **Temporary switch**: Tap a profile directly to override the binding for this window only. Tap **Resume automatic profile selection**, switch windows or reopen the window to use the binding again.
- **No binding**: Oronix uses the **Minecraft** default for recognized Minecraft Java windows and the **Standard gamepad** default otherwise.

Local and projected windows share profiles and up to 256 app bindings on this device. Neither is included in instance backups. Choose manually for apps without a reliable identifier or to distinguish games sharing one.

Copy the current profile or start blank, then select **Use as default for this preset** when saving if desired.

For keyboard shortcuts, mouse buttons or wheel steps, choose **General keyboard and mouse** or **Minecraft**. **Standard gamepad** only offers gamepad buttons. Personal defaults appear at the top of the picker.

Tap **Layout** to edit. Scroll the toolbar horizontally for more tools. The game receives no input from the controls while you edit.

1. Tap **＋ Add button**. After you select a binding, the editor looks for free space. Drag it into place. Select a button to **Edit**, **Duplicate**, or **Delete** it. For overlapping buttons, use **› (Next)** to select one, then **Bring to front**.
2. In button properties, choose **Direct** for an independent binding (e.g., `R` to reload) or choose **New action** to name `Space` “Jump”. On another button, select **Link action → Jump**. A single change to Jump now updates both buttons. Choose **Tap** or **Hold** (wheel scrolling is tap only), then **Test locally** to preview the binding.
3. Adjust size and opacity. Open **More** to add a stick or enable swipe-to-look in empty areas for keyboard profiles. Deleting an action in **More → Manage actions** keeps the individual button bindings. **Reset** restores the selection and **Reset all** restores the current layout.
4. Tap **✓** to save both orientations. To discard changes, tap **×** or press Android **Back**. A built-in preset creates a personal copy only if you change it. Switching windows discards an unsaved draft.

Existing custom layouts migrate automatically. You can save up to 32 personal profiles, each with up to 128 controls and 128 actions.

#### Minecraft Java Edition (vanilla defaults)

The Minecraft Java Edition preset needs no mod. If detection fails, tap the profile name in the toolbar and choose **Minecraft**. This preset still requires the bridge and occupies one slot, but sends only Wayland keyboard and mouse input.

In **Swipe** mode (default), swipe anywhere on the screen to look around or move the menu cursor. You can slide across any button or hold Mine and drag to turn. Swiping from Menu, Inventory or Confirm won't trigger a tap. Drags starting on the movement stick, D-pad or hotbar stick control those instead. Movement follows swipe distance without acceleration and stops when your finger stops.

In a menu, swipe until the pointer rests on a button, then tap **Confirm** to click at the pointer’s current position.

Tap **Swipe / Stick** to switch to a floating stick centered where your finger lands. Hold it off center to turn continuously. Speed increases linearly with deflection. The adjacent button cycles through **1× (default) → 1.5× → 0.6×** for both modes. Mode and sensitivity last only for this gamepad session.

In either mode, **press and hold an empty area with one finger** to attack or mine (hold the left mouse button). Drag to turn while holding. Lift your finger to stop, or swipe with two fingers to switch to scrolling. The left stick and the separate Mine button work independently.

On the bottom **Items** stick, slide left for the previous slot or right for the next. Slide farther to switch multiple slots. Holding still does not change slots. Release to recenter.

Place **two fingers on empty space**, not on controls, and swipe vertically to scroll menus at the cursor or switch hotbar slots. Swipe up for wheel down (next slot), down for wheel up (previous slot). Held controls keep working independently. Lift either finger to resume aiming from the other finger’s current position.

Buttons show actions instead of ABXY:

| Control | Default mapping |
| --- | --- |
| Left stick / D-pad | WASD / arrow keys |
| Attack or mine / use or place | Left click / right click |
| Confirm | Left click at the current pointer position |
| Hotbar stick (Items) | Slide left for wheel up, right for wheel down |
| Jump / sneak / sprint | Space / left Shift / left Ctrl |
| Swap hands / inventory / pick block | F / E / middle click |
| Player list / menu | Tab / Esc |

---

## External Linux Desktop Window Managers (`oronix-wm-v1`)

Alongside 1:1 rootless Android windows, any Linux instance can launch an external Linux desktop window manager simply by installing a `.desktop` entry tagged with `X-Oronix-Desktop-WM=true`:

- **App-like launch & zero global toggles**: Regular apps continue opening 1:1 rootless fullscreen by default. Opening a desktop WM app from the instance app list (or a pinned Android home-screen shortcut) launches `DesktopHostActivity` over the per-instance `oronix-wm-v1` binary IPC socket (`/run/user/0/oronix-wm.sock`), hosting all windows of that instance while active and cleanly falling back to rootless mode when closed.
- **Reference WM (`oronix-wm-niri`) & user-customizable desktop packages**: Oronix ships the reference horizontal-scrolling WM [`wm/oronix-wm-niri/`](../wm/oronix-wm-niri/) — install **Niri Desktop (`wm-niri`)** in one tap from **Package Store → Oronix Curated / Recommended** (prebuilt in the packages channel), or pick the **Starter Desktop** or standalone **Niri Desktop Workbench** preset. Advanced users can also package and launch **any custom Linux desktop WM** speaking the `oronix-wm-v1` protocol (`app/jni/wayland/oronix_wm_proto.h`) by providing a `.desktop` entry with `X-Oronix-Desktop-WM=true`.
- **Full native host integration**: Shares Oronix's zero-copy GLES2/AHB desktop compositor sink (`wlgpu_stream.c`), dual-sibling hardware cursor `SurfaceControl`, IME, KeyBridge shortcuts, clipboard, drag-and-drop, modifier rail, and gamepad passthrough.

---

## Streaming to a PC with `scrcpy --new-display`

To stream Oronix Linux apps or a full Linux desktop to a PC over USB or Wi-Fi ADB, pair Oronix with upstream **[`scrcpy`](https://github.com/Genymobile/scrcpy)** using Android's native virtual display (`--new-display`). This keeps zero streaming/encoder complexity inside Oronix while delivering hardware-accelerated H.264/HEVC/AV1 video, low-latency Opus audio, and UHID peripheral passthrough directly from Android.

### Recommended: Single-Window Full Desktop WM Workflow

Launch Oronix inside a dedicated `scrcpy` virtual display and open **Niri Desktop (`oronix-wm-niri`)** — or any custom `X-Oronix-Desktop-WM=true` Linux Desktop WM — inside that window:

```bash
scrcpy --new-display=2560x1440/160 -x --no-vd-system-decorations \
  --keyboard=uhid --mouse=uhid --audio-source=playback \
  --start-app=today.honkai.oronix
```

Key flags and benefits:

- **`-x` / `--flex-display` (`scrcpy v4.0+`)**: Dynamically resizes the Android virtual display whenever you resize or maximize the `scrcpy` window on your PC (on **`scrcpy v5.0+`**, add `--hwdec=auto` for hardware-accelerated PC decoding).
- **`--no-vd-system-decorations`**: Hides Android's virtual-display chrome so your Linux Desktop WM fills the entire PC window cleanly.
- **UHID peripherals & Opus audio**: `--keyboard=uhid --mouse=uhid` (and optional `--gamepad=uhid`) pass keyboard, mouse, and controller input directly to Android as virtual HID devices, while `--audio-source=playback` streams Linux AAudio playback to your PC via Opus.
- **Full custom Desktop WM compatibility**: Because `DesktopHostActivity` renders the entire Linux Desktop WM inside a single Android surface, one `scrcpy` window gives you unlimited tiled/scrolling Linux windows with **any** custom Linux Desktop WM package at single-encoder efficiency.

### Multi-Window `scrcpy` Workflow (2–3 Rootless Apps)

If you prefer separate OS-native windows on your PC desktop for individual rootless Linux apps, you can launch **2–3 concurrent `scrcpy --new-display` windows** and start each app inside its own display:

```bash
# Window 1
scrcpy --new-display=1920x1080/160 -x --no-vd-system-decorations \
  --keyboard=uhid --mouse=uhid --start-app=today.honkai.oronix

# Window 2 (independent virtual display)
scrcpy --new-display=1600x1000/160 -x --no-vd-system-decorations \
  --keyboard=uhid --mouse=uhid --start-app=today.honkai.oronix
```

> [!NOTE]
> **SoC hardware `MediaCodec` slot limits**: Every concurrent `scrcpy --new-display` opens an independent hardware video encoder session on your phone/tablet. Mobile SoCs have strict concurrent `MediaCodec` encoder slot limits and scale memory/thermals with each encoder. When running **more than 3 Linux windows** simultaneously, use **1 large Desktop WM virtual display** instead of spawning many separate `scrcpy` windows.

### Practical Notes & Oronix Virtual-Display Refinements

- **Android 10–14 vs. Android 15+ `--mouse=uhid`**:
  - On **Android 15+**, `--mouse=uhid` works directly on `scrcpy --new-display` virtual displays.
  - On **Android 10–14**, UHID mouse routing to virtual displays is not supported by the OS — omit `--mouse=uhid` so `scrcpy` falls back to its default SDK mouse injection.
  - On **Xiaomi HyperOS / MIUI**, enable **USB debugging (Security settings)** in Developer Options if SDK input injection is blocked, and verify virtual-display / permission prompts if `--new-display` fails to initialize.
- **Chinese / CJK IME**:
  - With `--keyboard=uhid`, input goes through Linux as a physical keyboard — use an in-container Linux IME such as **`fcitx5`** inside your Desktop WM or Linux session for native CJK composition, or set **Physical Keyboard Input** to **Android IME Bridge** / use Android's IME if you prefer host Android input methods.
- **Built-in Oronix virtual-display refinements**:
  - **Caller-display launch pinning (`setLaunchDisplayId`)**: When you open `DesktopHostActivity`, a rootless Linux app, or the built-in terminal from Oronix running on a `scrcpy` virtual display, Oronix pins the launched Activity to the caller's display ID so windows open right inside the virtual display instead of jumping back to your phone screen.
  - **Automatic `"scrcpy"` virtual-display guard**: Oronix's External Display monitor automatically ignores virtual displays named `"scrcpy"`, preventing External Display auto-projection and the OLED Touchpad Companion from hijacking an active `scrcpy` session.
