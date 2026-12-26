ORONIX_VGBM_ARGS=''
if { [ "${_oronix_vgbm_default:-0}" = 1 ] || [ "${ORONIX_ENABLE_VGBM:-0}" = 1 ]; } \
  && [ "${ORONIX_DISABLE_VGBM:-0}" != 1 ] \
  && [ "${_oronix_hw_vk:-0}" -eq 1 ] \
  && [ ! -r /dev/dri/renderD128 ] \
  && [ -e /run/user/0/wl-dmabuf ] \
  && [ -e /run/user/0/wl-dmabuf-heap ] \
  && { [ -r /dev/kgsl-3d0 ] || [ -r /dev/mali0 ]; } \
  && [ -r /dev/dma_heap/system ] \
  && [ -r /run/user/0/libvgbm.so ]; then
  case ":${LD_PRELOAD:-}:" in
    *:/run/user/0/libvgbm.so:*) ;;
    *) export LD_PRELOAD="/run/user/0/libvgbm.so${LD_PRELOAD:+:$LD_PRELOAD}" ;;
  esac
  ORONIX_VGBM_ARGS='--render-node-override=/dev/dri/renderD191'
fi
unset _oronix_vgbm_default
