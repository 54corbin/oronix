unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER
if [ -r /run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json ]; then
  if [ -n "${VK_DRIVER_FILES:-}" ]; then
    case ":${VK_DRIVER_FILES}:" in
      *:/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json:*) ;;
      *) export VK_DRIVER_FILES="${VK_DRIVER_FILES}:/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json" ;;
    esac
  fi
  if [ -n "${VK_ICD_FILENAMES:-}" ]; then
    case ":${VK_ICD_FILENAMES}:" in
      *:/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json:*) ;;
      *) export VK_ICD_FILENAMES="${VK_ICD_FILENAMES}:/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json" ;;
    esac
  fi
fi
