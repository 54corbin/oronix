#!/bin/sh
set -eu

if [ "$#" -ne 2 ] && [ "$#" -ne 4 ]; then
  echo 'Usage: patchelf-driver.sh <target_so> <runpath> [replace_old replace_new]' >&2
  exit 2
fi

TARGET="$1"
RUNPATH="$2"

PATCHELF=""
for p in \
  /root/.local/state/oronix/runtime/bin/patchelf \
  /root/.nix-profile/bin/patchelf \
  /nix/var/nix/profiles/default/bin/patchelf \
  /usr/bin/patchelf; do
  if [ -x "$p" ]; then
    PATCHELF="$p"
    break
  fi
done
if [ -z "$PATCHELF" ]; then
  PATCHELF="$(command -v patchelf 2>/dev/null || true)"
fi
if [ -z "$PATCHELF" ]; then
  echo 'patchelf binary not found in guest instance' >&2
  exit 127
fi

if [ "$#" -eq 4 ]; then
  exec "$PATCHELF" --page-size 65536 --set-rpath "$RUNPATH" --replace-needed "$3" "$4" "$TARGET"
else
  exec "$PATCHELF" --page-size 65536 --set-rpath "$RUNPATH" "$TARGET"
fi
