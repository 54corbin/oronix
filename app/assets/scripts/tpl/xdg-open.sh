#!/bin/sh
u="${1:-}"
if [ -n "${_ORONIX_XDG_OPEN_ACTIVE:-}" ]; then
  echo "xdg-open: unsupported or unavailable: $u" >&2
  exit 3
fi
if [ -n "${DBUS_SESSION_BUS_ADDRESS:-}" ]; then
  case "$u" in
    http://*|https://*|mailto:*|tel:*)
      if command -v gdbus >/dev/null 2>&1; then
        exec gdbus call --session --dest org.freedesktop.portal.Desktop \
          --object-path /org/freedesktop/portal/desktop \
          --method org.freedesktop.portal.OpenURI.OpenURI "" "$u" "{}" >/dev/null
      elif command -v dbus-send >/dev/null 2>&1; then
        exec dbus-send --session --print-reply --dest=org.freedesktop.portal.Desktop \
          /org/freedesktop/portal/desktop org.freedesktop.portal.OpenURI.OpenURI \
          string:"" "string:$u" dict:string:variant: >/dev/null
      fi ;;
    file://*)
      if command -v gdbus >/dev/null 2>&1; then
        gdbus call --session --dest org.freedesktop.portal.Desktop \
          --object-path /org/freedesktop/portal/desktop \
          --method org.freedesktop.portal.OpenURI.OpenURI "" "$u" "{}" >/dev/null 2>&1 && exit 0
      elif command -v dbus-send >/dev/null 2>&1; then
        dbus-send --session --print-reply --dest=org.freedesktop.portal.Desktop \
          /org/freedesktop/portal/desktop org.freedesktop.portal.OpenURI.OpenURI \
          string:"" "string:$u" dict:string:variant: >/dev/null 2>&1 && exit 0
      fi ;;
    *)
      # A TUI may pass a Markdown source location instead of a literal path.
      # Keep existing names and URI schemes intact, and never change fallback "$@".
      case "$u" in
        file:*|http:*|https:*) ;;
        *:[0-9]*|*'#L'[0-9]*)
          if [ ! -e "$u" ] && [ ! -L "$u" ]; then
            _src="$(printf '%s\n' "$u" | LC_ALL=C sed -E 's/(:[0-9]+(:[0-9]+)?|#L[0-9]+(-L[0-9]+)?)$//')"
            case "$_src" in
              *:*) ;;
              *) if [ -f "$_src" ]; then u="$_src"; fi ;;
            esac
          fi ;;
      esac
      if [ -n "$u" ] && { [ -e "$u" ] || [ -L "$u" ]; }; then
        case "$u" in
          /*) _p="$u" ;;
          *) _p="$(pwd)/$u" ;;
        esac
        _enc="$({ printf '%s' "$_p" | od -An -v -tx1 | tr -s ' \n\t' '%'; echo; } | sed 's/^%//; s/%$//; s/^/%/; s/%2[fF]/\//g')"
        if [ -n "$_enc" ]; then
          _fu="file://$_enc"
          if command -v gdbus >/dev/null 2>&1; then
            gdbus call --session --dest org.freedesktop.portal.Desktop \
              --object-path /org/freedesktop/portal/desktop \
              --method org.freedesktop.portal.OpenURI.OpenURI "" "$_fu" "{}" >/dev/null 2>&1 && exit 0
          elif command -v dbus-send >/dev/null 2>&1; then
            dbus-send --session --print-reply --dest=org.freedesktop.portal.Desktop \
              /org/freedesktop/portal/desktop org.freedesktop.portal.OpenURI.OpenURI \
              string:"" "string:$_fu" dict:string:variant: >/dev/null 2>&1 && exit 0
          fi
        fi
      fi ;;
  esac
fi
export _ORONIX_XDG_OPEN_ACTIVE=1
case "${BROWSER:-}" in /run/user/0/bin/xdg-open) unset BROWSER ;; esac
_np=""; _op="${PATH:-}"
while [ -n "$_op" ]; do
  _seg="${_op%%:*}"
  if [ "$_seg" = "$_op" ]; then _op=""; else _op="${_op#*:}"; fi
  if [ -n "$_seg" ] && [ "$_seg" != "/run/user/0/bin" ]; then _np="${_np:+$_np:}$_seg"; fi
done
[ -n "$_np" ] && export PATH="$_np"
for _xo in /usr/bin/xdg-open /root/.nix-profile/bin/xdg-open /root/.local/state/oronix/runtime/bin/xdg-open; do
  if [ -x "$_xo" ]; then exec "$_xo" "$@"; fi
done
echo "xdg-open: unsupported or unavailable: $u" >&2
exit 3
