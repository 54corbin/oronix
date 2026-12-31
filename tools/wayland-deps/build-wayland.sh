#!/usr/bin/env bash
set -euo pipefail

TARGET=${TARGET:-android}
: "${WAYLAND_SCANNER:?}" "${OUT:?}" "${WAYLAND_SRC:?}" "${FFI_SRC:?}"

case "$TARGET" in
    android)
        : "${NDK_BIN:?}"
        CC="$NDK_BIN/aarch64-linux-android29-clang"
        CXX="$NDK_BIN/aarch64-linux-android29-clang++"
        AR="$NDK_BIN/llvm-ar"
        RANLIB="$NDK_BIN/llvm-ranlib"
        STRIP="$NDK_BIN/llvm-strip"
        ;;
    host)
        CC=${CC:-cc}
        AR=${AR:-ar}
        RANLIB=${RANLIB:-ranlib}
        ;;
    *)
        echo "ERROR: unsupported TARGET '$TARGET' (expected host or android)" >&2
        exit 2
        ;;
esac

WL_VER=$(sed -n "s/^[[:space:]]*version:[[:space:]]*'\([0-9][0-9.]*\)'.*/\1/p; T; q" "$WAYLAND_SRC/meson.build")
IFS=. read -r WL_MAJ WL_MIN WL_MIC <<< "$WL_VER"

mkdir -p "$OUT/include" "$OUT/lib"
BUILD=$(mktemp -d "$OUT/.build-wl.XXXXXX")
trap 'rm -rf "$BUILD"' EXIT

# 1. libffi: reuse system libffi on host when directly usable via -lffi, otherwise build pinned libffi.a.
use_sys_ffi=0
if [[ "$TARGET" == host ]]; then
    cat > "$BUILD/ffi-probe.c" <<'EOF'
#include <ffi.h>
int main(void) {
    ffi_cif cif;
    return ffi_prep_cif(&cif, FFI_DEFAULT_ABI, 0, &ffi_type_void, 0) != FFI_OK;
}
EOF
    if "$CC" "$BUILD/ffi-probe.c" -lffi -o "$BUILD/ffi-probe" >/dev/null 2>&1; then
        use_sys_ffi=1
        rm -f "$OUT/lib/libffi.a" "$OUT/lib/libffi.la" "$OUT/include/ffi.h" "$OUT/include/ffitarget.h"
    fi
fi

if [[ "$use_sys_ffi" == 0 ]]; then
    mkdir -p "$BUILD/ffi"
    (
        cd "$BUILD/ffi"
        ffi_env=(
            CC="$CC" AR="$AR" RANLIB="$RANLIB"
            CFLAGS="-fPIC -O2 -ffunction-sections -fdata-sections"
            CCASFLAGS="-fPIC"
        )
        ffi_cfg=(
            --prefix="$OUT"
            --disable-shared --enable-static --disable-docs --disable-multi-os-directory
        )
        if [[ "$TARGET" == android ]]; then
            ffi_env+=(CXX="$CXX" STRIP="$STRIP")
            ffi_cfg+=(--host=aarch64-linux-android)
        fi
        env -u MAKEFLAGS -u MFLAGS "${ffi_env[@]}" "$FFI_SRC/configure" "${ffi_cfg[@]}"
        env -u MAKEFLAGS -u MFLAGS make -j"$(nproc 2>/dev/null || echo 4)"
        env -u MAKEFLAGS -u MFLAGS make install
    )
fi

# 2. Wayland headers & protocol C
WL_B="$BUILD/wl"
mkdir -p "$WL_B/src"
cat > "$WL_B/config.h" <<EOF
#define PACKAGE "wayland"
#define PACKAGE_VERSION "$WL_VER"
#define HAVE_SYS_PRCTL_H 1
#define HAVE_ACCEPT4 1
#define HAVE_MKOSTEMP 1
#define HAVE_POSIX_FALLOCATE 1
#define HAVE_PRCTL 1
#define HAVE_MEMFD_CREATE 1
#define HAVE_MREMAP 1
#define HAVE_STRNDUP 1
#define HAVE_GETTID 1
#define HAVE_XUCRED_CR_PID 0
#define HAVE_BROKEN_MSG_CMSG_CLOEXEC 0
EOF

sed -e "s/@WAYLAND_VERSION_MAJOR@/$WL_MAJ/g" \
    -e "s/@WAYLAND_VERSION_MINOR@/$WL_MIN/g" \
    -e "s/@WAYLAND_VERSION_MICRO@/$WL_MIC/g" \
    -e "s/@WAYLAND_VERSION@/$WL_VER/g" \
    "$WAYLAND_SRC/src/wayland-version.h.in" > "$OUT/include/wayland-version.h"

XML="$WAYLAND_SRC/protocol/wayland.xml"
"$WAYLAND_SCANNER" -s server-header "$XML" "$OUT/include/wayland-server-protocol.h"
"$WAYLAND_SCANNER" -s server-header -c "$XML" "$OUT/include/wayland-server-protocol-core.h"
"$WAYLAND_SCANNER" -s client-header "$XML" "$OUT/include/wayland-client-protocol.h"
"$WAYLAND_SCANNER" -s client-header -c "$XML" "$OUT/include/wayland-client-protocol-core.h"
"$WAYLAND_SCANNER" -s public-code "$XML" "$WL_B/wayland-protocol.c"

for h in wayland-util.h wayland-server.h wayland-server-core.h wayland-client.h wayland-client-core.h; do
    install -m 0644 "$WAYLAND_SRC/src/$h" "$OUT/include/$h"
done

# 3. Compile & archive (-fPIC; shared .o in both archives for on-demand static link)
FLAGS=(
    -std=c99 -O2 -fPIC -DNDEBUG -ffunction-sections -fdata-sections
    -D_POSIX_C_SOURCE=200809L -fvisibility=hidden
    -I"$WL_B" -I"$WL_B/src" -I"$OUT/include" -I"$WAYLAND_SRC/src"
)
for f in connection wayland-util wayland-os wayland-server wayland-shm event-loop; do
    "$CC" "${FLAGS[@]}" -c "$WAYLAND_SRC/src/$f.c" -o "$WL_B/$f.o"
done
"$CC" "${FLAGS[@]}" -c "$WL_B/wayland-protocol.c" -o "$WL_B/wayland-protocol.o"

COMMON=("$WL_B/connection.o" "$WL_B/wayland-util.o" "$WL_B/wayland-os.o" "$WL_B/wayland-protocol.o")
"$AR" rcsD "$WL_B/libwayland-server.a" "${COMMON[@]}" "$WL_B/wayland-server.o" "$WL_B/wayland-shm.o" "$WL_B/event-loop.o"
mv -f "$WL_B/libwayland-server.a" "$OUT/lib/libwayland-server.a"
if [[ "$TARGET" == host ]]; then
    "$CC" "${FLAGS[@]}" -c "$WAYLAND_SRC/src/wayland-client.c" -o "$WL_B/wayland-client.o"
    "$AR" rcsD "$WL_B/libwayland-client.a" "${COMMON[@]}" "$WL_B/wayland-client.o"
    mv -f "$WL_B/libwayland-client.a" "$OUT/lib/libwayland-client.a"
fi
