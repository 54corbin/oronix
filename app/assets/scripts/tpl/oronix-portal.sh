if [ -x /run/user/0/bin/xdg-open ] || [ -x /run/user/0/bin/oronix-vgbm ]; then
  case ":${PATH:-}:" in
    *:/run/user/0/bin:*) ;;
    *) export PATH="/run/user/0/bin:${PATH:-/usr/bin:/bin}" ;;
  esac
fi
if [ -x /run/user/0/bin/xdg-open ]; then
  export BROWSER="${BROWSER:-/run/user/0/bin/xdg-open}"
  if [ -e /run/user/0/portal-use-android-filechooser ]; then
    export GTK_USE_PORTAL="${GTK_USE_PORTAL:-1}"
    case ",${GDK_DEBUG:-}," in
      *,portals,*|*,no-portals,*|*:portals,*|*,portals:*|*:portals:*|*:no-portals,*|*,no-portals:*|*:no-portals:*) ;;
      *) export GDK_DEBUG="${GDK_DEBUG:+${GDK_DEBUG},}portals" ;;
    esac
  fi
fi
