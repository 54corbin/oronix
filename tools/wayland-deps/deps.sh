#!/usr/bin/env bash
# Unified dependency builder for pinned Wayland + wlroots (host or Android).
# Usage: OUT=/abs/dir [CC=cc] [NDK_BIN=...] [WAYLAND_SCANNER=...] bash tools/wayland-deps/deps.sh host|android
set -euo pipefail

target=${1:-}
case "$target" in
    host|android) ;;
    *)
        echo "Usage: OUT=/abs/dir bash $0 host|android" >&2
        exit 2
        ;;
esac

if [[ -z "${OUT:-}" || "$OUT" != /* ]]; then
    echo "ERROR: OUT must be set to an absolute directory path (got '${OUT:-}')" >&2
    exit 2
fi

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

resolve_host_cc() {
    local cand
    for cand in "${1:-}" cc gcc clang; do
        [[ -n "$cand" ]] || continue
        if command -v "$cand" >/dev/null 2>&1; then
            printf '%s\n' "$cand"
            return 0
        fi
    done
    echo "ERROR: no host C compiler found (tried ${1:-cc/gcc/clang})" >&2
    return 1
}

if [[ "$target" == host ]]; then
    CC=$(resolve_host_cc "${CC:-}")
    AR=${AR:-ar}
    RANLIB=${RANLIB:-ranlib}
    HOST_CC=${HOST_CC:-$CC}
    export CC AR RANLIB
else
    if [[ -z "${NDK_BIN:-}" || ! -x "$NDK_BIN/aarch64-linux-android29-clang" ]]; then
        echo "ERROR: NDK_BIN must point to an Android NDK bin dir with aarch64-linux-android29-clang" >&2
        exit 2
    fi
    HOST_CC=$(resolve_host_cc "${HOST_CC:-}")
    export NDK_BIN
fi

mkdir -p "$OUT"
export OUT
source "$script_dir/sources.sh"

scanner_ok() {
    local bin=$1
    [[ -n "$bin" && -x "$bin" ]] || return 1
    "$bin" -s server-header "$WAYLAND_SRC/protocol/wayland.xml" /dev/null >/dev/null 2>&1 || return 1
    "$bin" enum-header "$WAYLAND_PROTOCOLS/stable/xdg-shell/xdg-shell.xml" /dev/null >/dev/null 2>&1 || return 1
}

scanner_tmp=""
cleanup_scanner_tmp() {
    if [[ -n "$scanner_tmp" ]]; then
        rm -rf "$scanner_tmp"
    fi
}
trap cleanup_scanner_tmp EXIT

build_wayland_scanner() {
    local ver maj min mic
    local -a expat_cflags=() expat_libs=()

    scanner_tmp=$(mktemp -d "$OUT/.build-scanner.XXXXXX")

    ver=$(sed -n "s/^[[:space:]]*version:[[:space:]]*'\([0-9][0-9.]*\)'.*/\1/p; T; q" "$WAYLAND_SRC/meson.build")
    IFS=. read -r maj min mic <<< "$ver"
    sed -e "s/@WAYLAND_VERSION_MAJOR@/$maj/g" \
        -e "s/@WAYLAND_VERSION_MINOR@/$min/g" \
        -e "s/@WAYLAND_VERSION_MICRO@/$mic/g" \
        -e "s/@WAYLAND_VERSION@/$ver/g" \
        "$WAYLAND_SRC/src/wayland-version.h.in" > "$scanner_tmp/wayland-version.h"

    cat > "$scanner_tmp/expat-probe.c" <<'EOF'
#include <expat.h>
int main(void) { XML_Parser p = XML_ParserCreate(0); if (p) XML_ParserFree(p); return 0; }
EOF
    if command -v pkg-config >/dev/null 2>&1 && pkg-config --exists expat; then
        read -r -a expat_cflags <<< "$(pkg-config --cflags expat)"
        read -r -a expat_libs <<< "$(pkg-config --libs expat)"
    elif "$HOST_CC" "$scanner_tmp/expat-probe.c" -lexpat -o "$scanner_tmp/expat-probe" >/dev/null 2>&1; then
        expat_libs=(-lexpat)
    else
        echo "ERROR: libexpat development files are required to build wayland-scanner (install libexpat1-dev or provide WAYLAND_SCANNER>=1.24)" >&2
        return 1
    fi

    mkdir -p "$OUT/bin"
    "$HOST_CC" -std=c99 -O2 -D_POSIX_C_SOURCE=200809L -DHAVE_STRNDUP=1 \
        -I"$scanner_tmp" -I"$WAYLAND_SRC/src" "${expat_cflags[@]}" \
        "$WAYLAND_SRC/src/scanner.c" "$WAYLAND_SRC/src/wayland-util.c" \
        "${expat_libs[@]}" -o "$OUT/bin/wayland-scanner.tmp"
    mv -f "$OUT/bin/wayland-scanner.tmp" "$OUT/bin/wayland-scanner"
    rm -rf "$scanner_tmp"
    scanner_tmp=""
    if ! scanner_ok "$OUT/bin/wayland-scanner"; then
        echo "ERROR: built wayland-scanner failed functional probe" >&2
        return 1
    fi
}

select_wayland_scanner() {
    local cand=""
    if [[ -n "${WAYLAND_SCANNER:-}" ]]; then
        cand=$(command -v "$WAYLAND_SCANNER" 2>/dev/null || true)
        if scanner_ok "$cand"; then
            WAYLAND_SCANNER=$cand
            return 0
        fi
    fi
    if scanner_ok "$OUT/bin/wayland-scanner"; then
        WAYLAND_SCANNER="$OUT/bin/wayland-scanner"
        return 0
    fi
    cand=$(command -v wayland-scanner 2>/dev/null || true)
    if scanner_ok "$cand"; then
        WAYLAND_SCANNER=$cand
        return 0
    fi
    build_wayland_scanner
    WAYLAND_SCANNER="$OUT/bin/wayland-scanner"
}

select_wayland_scanner
export WAYLAND_SCANNER

TARGET="$target" bash "$script_dir/build-wayland.sh"
TARGET="$target" bash "$script_dir/build-wlroots.sh"
