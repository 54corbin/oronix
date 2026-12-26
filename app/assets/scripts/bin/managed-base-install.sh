#!/bin/sh
set -eu
set -f

export NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt

if [ "$#" -ne 5 ]; then
  echo 'Usage: managed-base-install.sh <gc_dir> <flake_base> <profile> <connect_timeout> <stalled_timeout>' >&2
  exit 2
fi

GC="$1"
FLAKE_BASE="$2"
PROFILE="$3"
CT="$4"
ST="$5"

case "$GC" in
  /*) ;;
  *) echo "invalid gc_dir: $GC" >&2; exit 2 ;;
esac
case "$FLAKE_BASE" in
  path:/nix/store/*)
    _fb_base=${FLAKE_BASE#path:/nix/store/}
    case "$_fb_base" in ''|*/*|*" "*) echo "invalid flake_base: $FLAKE_BASE" >&2; exit 2 ;; esac
    ;;
  *) echo "invalid flake_base: $FLAKE_BASE" >&2; exit 2 ;;
esac
case "$PROFILE" in
  desktop|cli) ;;
  *) echo "invalid profile: $PROFILE" >&2; exit 2 ;;
esac
case "$CT" in
  ''|*[!0-9]*) echo "invalid connect_timeout: $CT" >&2; exit 2 ;;
esac
case "$ST" in
  ''|*[!0-9]*) echo "invalid stalled_timeout: $ST" >&2; exit 2 ;;
esac

mkdir -p "$GC"

KEEP_EXT_GL=0
if [ "$PROFILE" = cli ]; then
  set -- "${FLAKE_BASE}#bases.cli.runtime" "${FLAKE_BASE}#bases.cli.config"
else
  if [ -L "$GC/opengl-driver" ]; then
    GL_TARGET=$(readlink "$GC/opengl-driver" 2>/dev/null || true)
    case "$GL_TARGET" in
      *-oronix-opengl-driver-turnip-*|*-oronix-opengl-driver-panvk-*) KEEP_EXT_GL=1 ;;
    esac
  fi
  if [ "$KEEP_EXT_GL" -eq 1 ]; then
    set -- \
      "${FLAKE_BASE}#bases.desktop.runtime" \
      "${FLAKE_BASE}#bases.desktop.config" \
      "${FLAKE_BASE}#bases.desktop.fonts-conf"
  else
    set -- \
      "${FLAKE_BASE}#bases.desktop.runtime" \
      "${FLAKE_BASE}#bases.desktop.config" \
      "${FLAKE_BASE}#bases.desktop.fonts-conf" \
      "${FLAKE_BASE}#bases.desktop.opengl-driver"
  fi
fi

DRY=$(nix build --dry-run --no-link --option flake-registry '' \
  --option always-allow-substitutes true \
  --option connect-timeout "$CT" \
  --option stalled-download-timeout "$ST" "$@" 2>&1) || {
  rc=$?
  printf '%s\n' "$DRY" >&2
  exit "$rc"
}

NL='
'
OLD_IFS=$IFS

emit_dry_diag() {
  W_CNT=0
  IFS=$NL
  for WLINE in $DRY; do
    case "$WLINE" in
      warning:*|error:*|Warning:*|Error:*|*"warning:"*|*"error:"*)
        printf '%s\n' "$WLINE" >&2
        W_CNT=$((W_CNT + 1))
        if [ "$W_CNT" -ge 6 ]; then
          break
        fi
        ;;
    esac
  done
  IFS=$OLD_IFS
}

MODE=none
FETCH_LIST=""
IFS=$NL
for LINE in $DRY; do
  IFS=$OLD_IFS
  case "$LINE" in
    "this derivation will be built:"|"these "*" derivations will be built:") MODE=build ;;
    "this path will be fetched"*|"these "*" paths will be fetched"*) MODE=fetch ;;
    "  /nix/store/"*)
      P=${LINE#  }
      BASE=${P#/nix/store/}
      case "$BASE" in
        ''|*/*|*" "*) echo "invalid store path: $P" >&2; exit 1 ;;
      esac
      if [ "$MODE" = build ]; then
        NAME=${BASE#*-}
        case "$NAME" in
          oronix-runtime-desktop.drv|oronix-config-desktop.drv|oronix-runtime-cli.drv|oronix-config-cli.drv|oronix-fonts.conf.drv|oronix-opengl-driver.drv|oronix-nix-ld-libraries.drv|oronix-alsa-pulse.drv|builder.pl.drv) ;;
          *)
            emit_dry_diag
            echo "refusing on-device compilation of $P (prebuilt cache miss; check mirrors)" >&2
            exit 1
            ;;
        esac
      elif [ "$MODE" = fetch ]; then
        FETCH_LIST="$FETCH_LIST$P$NL"
      fi
      ;;
    *) MODE=none ;;
  esac
  IFS=$NL
done
IFS=$OLD_IFS

if [ -n "$FETCH_LIST" ]; then
  TARGETS_SAVE=""
  for T in "$@"; do
    TARGETS_SAVE="$TARGETS_SAVE$T$NL"
  done
  set --
  IFS=$NL
  for P in $FETCH_LIST; do
    [ -n "$P" ] && set -- "$@" "$P"
  done
  IFS=$OLD_IFS
  if [ "$#" -gt 0 ]; then
    nix-store -r --option max-jobs 0 --option always-allow-substitutes true \
      --option connect-timeout "$CT" --option stalled-download-timeout "$ST" "$@" >/dev/null
  fi
  set --
  IFS=$NL
  for T in $TARGETS_SAVE; do
    [ -n "$T" ] && set -- "$@" "$T"
  done
  IFS=$OLD_IFS
fi

OUT=$(nix build --max-jobs 1 --offline --no-link --print-out-paths --option flake-registry '' "$@")
set -- $OUT

if [ "$PROFILE" = cli ]; then
  [ "$#" -eq 2 ] || { echo "unexpected nix build outputs: $#" >&2; exit 1; }
  ln -sfn "$1" "$GC/runtime"
  ln -sfn "$2" "$GC/config"
  rm -f "$GC/fonts-conf"
elif [ "$KEEP_EXT_GL" -eq 1 ]; then
  [ "$#" -eq 3 ] || { echo "unexpected nix build outputs: $#" >&2; exit 1; }
  ln -sfn "$1" "$GC/runtime"
  ln -sfn "$2" "$GC/config"
  ln -sfn "$3" "$GC/fonts-conf"
else
  [ "$#" -eq 4 ] || { echo "unexpected nix build outputs: $#" >&2; exit 1; }
  ln -sfn "$1" "$GC/runtime"
  ln -sfn "$2" "$GC/config"
  ln -sfn "$3" "$GC/fonts-conf"
  ln -sfn "$4" "$GC/opengl-driver"
fi
