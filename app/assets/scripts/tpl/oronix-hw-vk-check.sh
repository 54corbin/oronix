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
