case ":${LD_PRELOAD:-}:" in
  *:/run/user/0/libvgbm.so:*|*" /run/user/0/libvgbm.so:"*|*":/run/user/0/libvgbm.so "*|*" /run/user/0/libvgbm.so "*)
    case "$-" in *f*) _oronix_noglob=1 ;; *) _oronix_noglob=0; set -f ;; esac
    if [ "${IFS+x}" = x ]; then _oronix_has_ifs=1; _oronix_ifs="$IFS"; else _oronix_has_ifs=0; fi
    _oronix_lp=""
    IFS=': '
    for _oronix_e in $LD_PRELOAD; do
      if [ -n "$_oronix_e" ] && [ "$_oronix_e" != "/run/user/0/libvgbm.so" ]; then
        _oronix_lp="${_oronix_lp:+$_oronix_lp:}$_oronix_e"
      fi
    done
    if [ "$_oronix_has_ifs" -eq 1 ]; then IFS="$_oronix_ifs"; else unset IFS; fi
    if [ "$_oronix_noglob" -eq 0 ]; then set +f; fi
    if [ -n "$_oronix_lp" ]; then export LD_PRELOAD="$_oronix_lp"; else unset LD_PRELOAD; fi
    unset _oronix_lp _oronix_e _oronix_ifs _oronix_has_ifs _oronix_noglob
    ;;
esac
