#!/bin/sh
# Managed by Oronix
if [ "$#" -eq 0 ]; then
  echo "Usage: oronix-vgbm <chromium|code|obsidian|...> [args...]" >&2
  exit 2
fi
cmd="$1"
shift
_skip=0 _ozone=0 _gl=0 _angle=0 _prev=""
for _a in "$@"; do
  case "$_prev" in
    --ozone-platform) _ozone=1; [ "$_a" = x11 ] && _skip=1; _prev=""; continue ;;
    --use-gl) _gl=1; [ "$_a" != angle ] && _skip=1; _prev=""; continue ;;
    --use-angle) _angle=1; [ "$_a" != vulkan ] && _skip=1; _prev=""; continue ;;
  esac
  case "$_a" in
    --) break ;;
    --disable-gpu|--render-node-override|--render-node-override=*|--ozone-platform=x11) _skip=1 ;;
    --ozone-platform) _ozone=1; _prev="$_a" ;;
    --ozone-platform=*) _ozone=1 ;;
    --use-gl) _gl=1; _prev="$_a" ;;
    --use-gl=angle) _gl=1 ;;
    --use-gl=*) _gl=1; _skip=1 ;;
    --use-angle) _angle=1; _prev="$_a" ;;
    --use-angle=vulkan) _angle=1 ;;
    --use-angle=*) _angle=1; _skip=1 ;;
  esac
done
[ -n "$_prev" ] && _skip=1
_oronix_vk="${VK_DRIVER_FILES:-${VK_ICD_FILENAMES:-}}"
_oronix_hw_vk=0
_oronix_vk_rem="$_oronix_vk"
while [ -n "$_oronix_vk_rem" ]; do
  case "$_oronix_vk_rem" in
    *:*) _oronix_vk_seg="${_oronix_vk_rem%%:*}"; _oronix_vk_rem="${_oronix_vk_rem#*:}" ;;
    *) _oronix_vk_seg="$_oronix_vk_rem"; _oronix_vk_rem="" ;;
  esac
  case "$_oronix_vk_seg" in
    ""|*/[Ll][Vv][Pp]_*|[Ll][Vv][Pp]_*|*/[Ll][Vv][Pp].*|[Ll][Vv][Pp].*|*/[Ss][Ww][Rr][Aa][Ss][Tt]*|[Ss][Ww][Rr][Aa][Ss][Tt]*) ;;
    *) _oronix_hw_vk=1; break ;;
  esac
done
unset _oronix_vk _oronix_vk_rem _oronix_vk_seg
if [ "$_skip" -eq 0 ] && [ "${ORONIX_DISABLE_VGBM:-0}" != 1 ] \
  && [ "$_oronix_hw_vk" -eq 1 ] \
  && [ ! -r /dev/dri/renderD128 ] \
  && [ -e /run/user/0/wl-dmabuf ] && [ -e /run/user/0/wl-dmabuf-heap ] \
  && { [ -r /dev/kgsl-3d0 ] || [ -r /dev/mali0 ]; } \
  && [ -r /dev/dma_heap/system ] && [ -r /run/user/0/libvgbm.so ]; then
  case ":${LD_PRELOAD:-}:" in
    *:/run/user/0/libvgbm.so:*) ;;
    *) export LD_PRELOAD="/run/user/0/libvgbm.so${LD_PRELOAD:+:$LD_PRELOAD}" ;;
  esac
  set -- --render-node-override=/dev/dri/renderD191 "$@"
  [ "$_angle" -eq 0 ] && set -- --use-angle=vulkan "$@"
  [ "$_gl" -eq 0 ] && set -- --use-gl=angle "$@"
  [ "$_ozone" -eq 0 ] && set -- --ozone-platform=wayland "$@"
fi
exec "$cmd" "$@"
