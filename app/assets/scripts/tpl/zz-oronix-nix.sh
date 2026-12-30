export NIX_REMOTE=
export SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt
export NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt
export GC_NPROCS="${GC_NPROCS:-$(nproc 2>/dev/null || echo 1)}"
_oronix_cfg_dir=""
if [ -n "${HOME:-}" ] && [ -d "$HOME/.local/state/oronix/config" ]; then
  _oronix_cfg_dir="$HOME/.local/state/oronix/config"
elif [ -d /root/.local/state/oronix/config ]; then
  _oronix_cfg_dir=/root/.local/state/oronix/config
fi
if [ -n "$_oronix_cfg_dir" ]; then
  export ORONIX_CONFIG_DIR="$_oronix_cfg_dir"
fi
case ":${PATH:-}:" in
  *:/root/.local/state/oronix/runtime/bin:*) ;;
  *) export PATH="/root/.local/state/oronix/runtime/bin:${PATH:-/usr/bin:/bin}" ;;
esac
case ":${PATH:-}:" in
  *:/root/.nix-profile/bin:*) ;;
  *) export PATH="/root/.nix-profile/bin:/nix/var/nix/profiles/default/bin:${PATH:-/usr/bin:/bin}" ;;
esac
# TUIs run xdg-open by name. Prefer session tools over Nix's xdg-utils, but
# still let the user's ~/.local/bin and profile override them below.
if [ -x /run/user/0/bin/xdg-open ] || [ -x /run/user/0/bin/oronix-vgbm ]; then
  case ":${PATH:-}:" in
    *:/run/user/0/bin:*) ;;
    *) export PATH="/run/user/0/bin:${PATH:-/usr/bin:/bin}" ;;
  esac
fi
case ":${XDG_DATA_DIRS:-}:" in
  *:/root/.local/share:*) ;;
  *)
    # Resolve profile symlink once so Qt/GTK icon scans hit immutable /nix/store directly.
    _oronix_np_share=/root/.nix-profile/share
    if _oronix_np_real="$(readlink -f /root/.nix-profile 2>/dev/null)" && [ -n "$_oronix_np_real" ]; then
      _oronix_np_share="${_oronix_np_real}/share"
    fi
    export XDG_DATA_DIRS="/root/.local/share:${_oronix_np_share}:/root/.local/state/oronix/runtime/share:/nix/var/nix/profiles/default/share:/usr/local/share:/usr/share${XDG_DATA_DIRS:+:$XDG_DATA_DIRS}"
    unset _oronix_np_share _oronix_np_real
    ;;
esac
if [ -n "$_oronix_cfg_dir" ] && [ -d "$_oronix_cfg_dir/xdg" ]; then
  case ":${XDG_CONFIG_DIRS:-}:" in
    *:"$_oronix_cfg_dir/xdg":*) ;;
    *) export XDG_CONFIG_DIRS="$_oronix_cfg_dir/xdg${XDG_CONFIG_DIRS:+:$XDG_CONFIG_DIRS}" ;;
  esac
fi
for _oronix_cd in /root/.nix-profile/etc/xdg '/root/.local/state/oronix/runtime/etc/xdg' /nix/var/nix/profiles/default/etc/xdg /etc/xdg; do
  case ":${XDG_CONFIG_DIRS:-}:" in
    *:"$_oronix_cd":*) ;;
    *) export XDG_CONFIG_DIRS="${XDG_CONFIG_DIRS:+$XDG_CONFIG_DIRS:}$_oronix_cd" ;;
  esac
done
unset _oronix_cd
if [ -n "${HOME:-}" ] && [ "$HOME" != /root ]; then
  case ":${PATH:-}:" in
    *:"$HOME/.local/bin":*) ;;
    *) export PATH="$HOME/.local/bin:${PATH:-/usr/bin:/bin}" ;;
  esac
  case ":${XDG_DATA_DIRS:-}:" in
    *:"$HOME/.local/share":*) ;;
    *) export XDG_DATA_DIRS="$HOME/.local/share:$XDG_DATA_DIRS" ;;
  esac
fi
for _oronix_gs in /root/.nix-profile/share/gsettings-schemas/*/glib-2.0/schemas /root/.local/state/oronix/runtime/share/gsettings-schemas/*/glib-2.0/schemas; do
  if [ -d "$_oronix_gs" ]; then
    _oronix_gd="${_oronix_gs%/glib-2.0/schemas}"
    case ":${XDG_DATA_DIRS}:" in
      *:"$_oronix_gd":*) ;;
      *) export XDG_DATA_DIRS="$_oronix_gd:$XDG_DATA_DIRS" ;;
    esac
  fi
done
unset _oronix_gs _oronix_gd
if [ -z "${FONTCONFIG_FILE:-}" ]; then
  if [ -n "${HOME:-}" ] && [ -r "$HOME/.local/state/oronix/fonts.conf" ]; then
    export FONTCONFIG_FILE="$HOME/.local/state/oronix/fonts.conf"
  elif [ -r /root/.local/state/oronix/fonts.conf ]; then
    export FONTCONFIG_FILE=/root/.local/state/oronix/fonts.conf
  elif [ -r /etc/fonts/oronix-fonts.conf ]; then
    export FONTCONFIG_FILE=/etc/fonts/oronix-fonts.conf
  fi
fi
if [ -z "${LOCALE_ARCHIVE:-}" ]; then
  if [ -r /root/.nix-profile/lib/locale/locale-archive ]; then
    export LOCALE_ARCHIVE=/root/.nix-profile/lib/locale/locale-archive
  elif [ -r /root/.local/state/oronix/runtime/lib/locale/locale-archive ]; then
    export LOCALE_ARCHIVE=/root/.local/state/oronix/runtime/lib/locale/locale-archive
  fi
fi
if [ -x /root/.nix-profile/bin/bash ]; then
  export SHELL=/root/.nix-profile/bin/bash
elif [ -x /root/.local/state/oronix/runtime/bin/bash ]; then
  export SHELL=/root/.local/state/oronix/runtime/bin/bash
fi
if [ -r /root/.local/state/oronix/runtime/share/nix-ld/lib/ld.so ]; then
  export NIX_LD="${NIX_LD:-/root/.local/state/oronix/runtime/share/nix-ld/lib/ld.so}"
  export NIX_LD_LIBRARY_PATH="${NIX_LD_LIBRARY_PATH:-/root/.local/state/oronix/runtime/share/nix-ld/lib}"
fi
export SDL_JOYSTICK_DISABLE_UDEV="${SDL_JOYSTICK_DISABLE_UDEV:-1}"
export SDL_HINT_HIDAPI_LIBUSB="${SDL_HINT_HIDAPI_LIBUSB:-0}"
export APPIMAGE_EXTRACT_AND_RUN="${APPIMAGE_EXTRACT_AND_RUN:-1}"
_oronix_has_cfg_prof=0
if [ -n "${ORONIX_CONFIG_DIR:-}" ] && [ -d "$ORONIX_CONFIG_DIR/profile.d" ]; then
  for _oronix_cf in "$ORONIX_CONFIG_DIR"/profile.d/*.sh; do
    if [ -r "$_oronix_cf" ]; then
      _oronix_has_cfg_prof=1
      . "$_oronix_cf"
    fi
  done
  unset _oronix_cf
fi
if [ "$_oronix_has_cfg_prof" -eq 0 ]; then
  export GSETTINGS_BACKEND="${GSETTINGS_BACKEND:-keyfile}"
  export GTK_A11Y="${GTK_A11Y:-none}"
  if [ -n "${HOME:-}" ] && [ -d "$HOME" ] && [ -w "$HOME" ]; then
    _oronix_ucfg="${XDG_CONFIG_HOME:-$HOME/.config}"
    if [ ! -e "$_oronix_ucfg/user-dirs.dirs" ]; then
      mkdir -p "$_oronix_ucfg" "$HOME/Desktop" "$HOME/Downloads" "$HOME/Templates" "$HOME/Public" "$HOME/Documents" "$HOME/Music" "$HOME/Pictures" "$HOME/Videos" 2>/dev/null || true
      if [ -d "$_oronix_ucfg" ] && [ -w "$_oronix_ucfg" ]; then
        printf '%s\n' \
          'XDG_DESKTOP_DIR="$HOME/Desktop"' \
          'XDG_DOWNLOAD_DIR="$HOME/Downloads"' \
          'XDG_TEMPLATES_DIR="$HOME/Templates"' \
          'XDG_PUBLICSHARE_DIR="$HOME/Public"' \
          'XDG_DOCUMENTS_DIR="$HOME/Documents"' \
          'XDG_MUSIC_DIR="$HOME/Music"' \
          'XDG_PICTURES_DIR="$HOME/Pictures"' \
          'XDG_VIDEOS_DIR="$HOME/Videos"' \
          > "$_oronix_ucfg/user-dirs.dirs" 2>/dev/null || true
      fi
    fi
    unset _oronix_ucfg
  fi
  if [ -f /etc/oronix/instance-env.sh ] && [ -r /etc/oronix/instance-env.sh ]; then . /etc/oronix/instance-env.sh; fi
  if [ -f "${HOME:-/root}/.config/oronix/profile.sh" ] && [ -r "${HOME:-/root}/.config/oronix/profile.sh" ]; then . "${HOME:-/root}/.config/oronix/profile.sh"; fi
fi
unset _oronix_has_cfg_prof _oronix_cfg_dir
