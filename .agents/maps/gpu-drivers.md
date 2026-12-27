<!-- owns: app/jni/gpu/, app/java/today/honkai/oronix/gpu/, app/assets/gpu/ -->
<!-- tests: make test-jni && make test-java -->

# GPU Drivers, Vulkan Host Presenter & Guest Shims

## Driver boundaries

`app/java/today/honkai/oronix/gpu/` owns host selection, signed packs, guest storage and driver UI. Keep it independent of `store/`. `app/jni/gpu/wlgpu.h` is the native presenter boundary. Trace guest launch through Janux, dmabuf capability publication and `app/jni/gpu/` presentation to AHardwareBuffer and ASurfaceControl.

- Native init attempts one target (`WLGPU_TARGET_CUSTOM_ICD` or `WLGPU_TARGET_SYSVK`). Java controls fallback and crash breakers for Turnip, PanVK, System Vulkan Mode 2A and external ICDs. In Auto on Mali try SysVk first and PanVK after failure or trip. On Adreno prefer custom Turnip.
- Rank recommended channels first. Compare host and guest families and channels without flagging custom imports, stock Mesa, off/system modes or unsupported devices. Keep matching and cache reads off the UI thread and route status badges to actionable screens.

## Probe isolation

- `TurnipStore.probeSystemVulkanGuarded()` uses the non-exported `GpuProbeService` in `:gpu_probe`. Keep the read-only SysVk query off the UI thread, outside `g_lock` and independent of `g_vk`. `GpuProbeClient` serializes requests. The probe process exits after 1.5 seconds idle without bindings.
- Run first-load preflight in `:gpu_probe`. Cache success by custom ICD SHA-256 or SysVk fingerprint. If required IPC is unavailable, skip that driver attempt without tripping its breaker or probing locally.
- The main process persists `PENDING` only for the actual presenter load, including after a cached preflight. A matching leftover marker trips the crash breaker on the next load.

## Catalog and installation

- Never bundle third-party GPU drivers. Verify `Era-Nova/oronix-gpu` catalog v2 and identity-encoded `.sig` against pinned ECDSA P-256 k1/k2, canonical Base64/ASN.1 DER and monotonic `catalogSeq`.
- Restrict official packs to `https://github.com/Era-Nova/oronix-gpu/releases/download/`. Require streaming SHA-256, ≤128 MiB, ≤32 entries, ZIP containment and ELF64 ABI checks. Inspect local .so or ZIP ABI before redirecting to host or guest import. Normalize RUNPATH and 64 KB alignment via `patchelf --page-size 65536`.
- Install immutable `<filesDir>/gpu-guest/packs/<packId>/` (0555/0444), atomically switch `current` and bind `/run/oronix/gpu:ro` with `DMNT_LOCK_RDONLY`. No Nix builds for guest drivers.
- Preserve `guestGpuMode` values `default` (desktop default), `pinned` with `guestGpuPackId` and `mesa` (CLI default). Check `/run/current-system/sw/share/nix-ld/lib` for `libdrm.so.2`, `libwayland-client.so.0`, `libxcb-dri3.so.0`, `libX11-xcb.so.1` and `libxshmfence.so.1`. Missing WSI dependencies warrant Update Base and are the only legacy Nix opengl-driver fallback.
- Restrict pack `guestEnv` to `TU_`, `FD_`, `IR3_`, `PAN_`, `PANVK_`, `PANFROST_`, `RADV_`, `MESA_VK_`, `MESA_SHADER_`, `ZINK_`, `DRI_` prefixes or `VK_LOADER_DEBUG`. Reject `LD_PRELOAD`, `PATH` and `ORONIX_*`. Only explicit user `customIcd` permits ungated Vulkan JSON, environment and sshd entries. Remove stale managed values.

## Guest fallback and shim ABI

- With missing, failed or disabled host acceleration fall back to `wl_shm`, llvmpipe and Lavapipe. Without hardware use `lvp_icd.aarch64.json` to avoid broken DRM-only Mesa ICDs such as powervr. Append Lavapipe for X11 because `-glamor none` lacks DRI3.
- Software-only `lvp_*`, `lvp.*` and `swrast*` ICDs cannot enable Zink, its preload shim, Electron ANGLE-Vulkan or vGBM. Keep this true across launch scripts, PTY and Janux exec.
- Both preload shims require 16 KB alignment, empty .data, no DT_NEEDED and no Android/RELR relocations.
- `libzinkkopper.so` exports only `dlsym` and `getenv`, filters `VK_KHR_display` and chains dual preloads by tail-calling RTLD_NEXT. Preserve host-probed `vkQueuePresentKHR` synchronization on Linux before 6.0.
- `libvgbm.so` is opt-in Chromium/Electron virtual DRM/GBM. Never restore it globally. Keep Node mode (`ELECTRON_RUN_AS_NODE=1`) and sibling resources inert. Use explicit virtual FD tracking, `-Wl,-Bsymbolic-functions` and zero internal JUMP_SLOT/GLOB_DAT.

## Host driver pitfalls

- Avoid PanVK semaphore import. Wait and close SurfaceFlinger release and source sync FDs outside `g_vk_lock` to avoid panvk-kbase leaks and submit stalls.
- On SysVk probe GPU-only AFBC buffers without `AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN` and retain fallback. Use `VK_ACCESS_TRANSFER_READ_BIT` as destination access on external queue acquire.
- `libhardware.so` must be 16 KB aligned with unversioned global FUNC exports `hw_get_module` and `call_once`, no VERDEF. Forward to pthread_once without threads.h to avoid NDK 30 renaming.
- For custom host ICDs importing `call_once@LIBC_R` below API 30, preload `RTLD_NOW | RTLD_GLOBAL` and pin after load. Use RTLD_LOCAL from API 30 onward. Never preload for SysVk.

## Known Debt (Do Not Imitate)

- Until global locks are replaced, keep `GUEST_GPU_LOCK`, `HOST_TURNIP_LOCK` and `HOST_SYSVK_LOCK` outside `NIX_LOCK`. Never reverse `WaylandServer.class` → `HOST_SYSVK_LOCK`. Record sanitized events outside locks without local paths.
- Markers under `/run/user/0/` currently couple host capabilities to guest launch. `wl-dmabuf` gates Zink, `PANVK_KBASE_DRI3` and managed hardware ICD pinning. `wl-dmabuf-nosync` controls present sync. `wl-dmabuf-heap` reflects `WLGPU_CAP_DMAHEAP_IMPORT` for vGBM. Coordinate publishers and readers before changing these.
- Extract policy and state ownership before growing `TurnipActivity` with more update and rollback paths.

## Verification

```bash
# Native GPU C tests (slot pool, Vulkan modes + hwstub, zinkkopper, vgbm)
make test-jni
make build/wlgpu_vk_mode_test && ./build/wlgpu_vk_mode_test
make build/zinkkopper_test && ./build/zinkkopper_test
make build/vgbm_test && ./build/vgbm_test

# Pure-JVM GPU tests + architecture boundary gate
make test-java

# Android .so binary checks (0 DT_NEEDED, 0 RELR, 0 internal JUMP_SLOT, 0 VERDEF, 16KB)
make android-bins
```

`make sync-assets` refreshes `app/assets/gpu/rules-seed.json` from `ORONIX_GPU_DIR` when available. See `docs/gpu-acceleration.md`.
