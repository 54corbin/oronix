#!/bin/sh
set -eu

if [ "$#" -lt 5 ] || [ "$5" != "--" ]; then
  echo 'Usage: portal-filechooser.sh <default_home> <nix_profile_or_empty> <out_guest_path> <backend_cmd> -- [backend_args...]' >&2
  exit 2
fi

_oronix_home="$1"
_oronix_prof="$2"
_oronix_out="$3"
_oronix_backend="$4"
shift 5

if [ -z "$_oronix_home" ]; then
  _oronix_home='/root'
fi
if [ -z "$_oronix_out" ] || [ -z "$_oronix_backend" ]; then
  echo 'portal-filechooser.sh: empty output path or backend command' >&2
  exit 2
fi

export WAYLAND_DISPLAY="${WAYLAND_DISPLAY:-wayland-0}"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/0}"
if [ -z "${HOME:-}" ]; then
  export HOME="$_oronix_home"
fi
export XDG_SESSION_TYPE='wayland'
export XDG_CURRENT_DESKTOP="${XDG_CURRENT_DESKTOP:-Oronix}"
export GDK_BACKEND='wayland,x11'
export QT_QPA_PLATFORM='wayland;xcb'
export GTK_USE_PORTAL='0'
export GDK_DEBUG='no-portals'
unset QT_QPA_PLATFORMTHEME

_oronix_prepend_path() {
  if [ -d "$1" ]; then
    case ":${PATH:-}:" in
      *":$1:"*) ;;
      *) export PATH="$1:${PATH:-/usr/bin:/bin}" ;;
    esac
  fi
}

_oronix_append_data_dir() {
  if [ -d "$1" ]; then
    case ":${XDG_DATA_DIRS:-}:" in
      *":$1:"*) ;;
      *) export XDG_DATA_DIRS="${XDG_DATA_DIRS:+$XDG_DATA_DIRS:}$1" ;;
    esac
  fi
}

_oronix_prepend_schemas() {
  _oronix_sr="$1"
  [ -d "$_oronix_sr" ] || return 0
  for _oronix_gs in "$_oronix_sr"/*/glib-2.0/schemas; do
    if [ -d "$_oronix_gs" ]; then
      _oronix_gd="${_oronix_gs%/glib-2.0/schemas}"
      case ":${XDG_DATA_DIRS:-}:" in
        *":$_oronix_gd:"*) ;;
        *) export XDG_DATA_DIRS="$_oronix_gd:${XDG_DATA_DIRS:-/usr/share}" ;;
      esac
    fi
  done
}

_oronix_rt='/root/.local/state/oronix/runtime'

# Prepend lowest-priority first so highest-priority ends up FIRST in PATH.
_oronix_prepend_path '/nix/var/nix/profiles/default/bin'
_oronix_prepend_path "$_oronix_rt/bin"
_oronix_prepend_path '/root/.nix-profile/bin'
if [ "$HOME" != "/root" ]; then
  _oronix_prepend_path "$HOME/.local/bin"
  _oronix_prepend_path "$HOME/.nix-profile/bin"
fi
if [ -n "$_oronix_prof" ]; then
  _oronix_prepend_path "$_oronix_prof/bin"
fi

if [ "$HOME" != "/root" ]; then
  _oronix_append_data_dir "$HOME/.local/share"
  _oronix_append_data_dir "$HOME/.nix-profile/share"
fi
if [ -n "$_oronix_prof" ]; then
  _oronix_append_data_dir "$_oronix_prof/share"
fi
_oronix_append_data_dir '/root/.local/share'
_oronix_append_data_dir '/root/.nix-profile/share'
_oronix_append_data_dir "$_oronix_rt/share"
_oronix_append_data_dir '/nix/var/nix/profiles/default/share'
_oronix_append_data_dir '/usr/local/share'
_oronix_append_data_dir '/usr/share'

# Prepend runtime schemas first so instance Nix profile schemas win.
_oronix_prepend_schemas "$_oronix_rt/share/gsettings-schemas"
_oronix_prepend_schemas '/root/.nix-profile/share/gsettings-schemas'
if [ -n "$_oronix_prof" ]; then
  _oronix_prepend_schemas "$_oronix_prof/share/gsettings-schemas"
fi

command -v "$_oronix_backend" >/dev/null 2>&1 || exit 127
if [ "$#" -gt 0 ]; then
  exec "$_oronix_backend" "$@" > "$_oronix_out"
else
  exec "$_oronix_backend" > "$_oronix_out"
fi
