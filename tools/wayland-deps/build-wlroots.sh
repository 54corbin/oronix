#!/usr/bin/env bash
# Compile the rendererless protocol subset for host or Android. Do not enable a DRM backend.
set -euo pipefail

TARGET=${TARGET:-android}
: "${OUT:?}" "${WAYLAND_SCANNER:?}" "${WAYLAND_PROTOCOLS:?}" "${WLR_SRC:?}" "${PIXMAN_SRC:?}" "${DRM_SRC:?}" "${XKB_SRC:?}"

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
src_root=${SRC_DIR:-$OUT/src}

case "$TARGET" in
    android)
        : "${NDK_BIN:?}"
        cc_bin="$NDK_BIN/aarch64-linux-android29-clang"
        ar="$NDK_BIN/llvm-ar"
        shm_src="$script_dir/android-shm.c"
        ;;
    host)
        cc_bin=${CC:-cc}
        ar=${AR:-ar}
        shm_src="$WLR_SRC/util/shm.c"
        ;;
    *)
        echo "ERROR: unsupported TARGET '$TARGET' (expected host or android)" >&2
        exit 2
        ;;
esac

work=$(mktemp -d "$OUT/.wlr.XXXXXX")
trap 'rm -rf "$work"' EXIT
inc=$OUT/include
mkdir -p "$inc"/{wlr,wayland-protocols} "$OUT/lib" "$work"/{obj,drm,pix,proto,patched}

cc=("$cc_bin" -O2 -fPIC -fvisibility=hidden -DNDEBUG
    -ffunction-sections -fdata-sections -I"$inc"
    "-ffile-prefix-map=$src_root/=upstream/" "-ffile-prefix-map=$work/=$TARGET/")

# Only the xkbcommon headers are needed for the keyboard types in wlr_seat.h.
cp -R "$XKB_SRC/include/xkbcommon" "$inc/"
cp -R "$WLR_SRC/include/wlr/." "$inc/wlr/"
sed -E 's/^#mesondefine (.*)/#define \1 0/' "$WLR_SRC/include/wlr/config.h.in" > "$inc/wlr/config.h"
cp "$PIXMAN_SRC/pixman/pixman.h" "$inc/"
sed -e 's/@PIXMAN_VERSION_MAJOR@/0/g;s/@PIXMAN_VERSION_MINOR@/46/g;s/@PIXMAN_VERSION_MICRO@/4/g' \
    "$PIXMAN_SRC/pixman/pixman-version.h.in" > "$inc/pixman-version.h"
cp "$DRM_SRC/include/drm/"{drm,drm_fourcc,drm_mode}.h "$DRM_SRC"/xf86drm{,Mode}.h "$inc/"

PROTO_XMLS=(
    "$WAYLAND_PROTOCOLS/stable/xdg-shell/xdg-shell.xml"
    "$WAYLAND_PROTOCOLS/unstable/xdg-decoration/xdg-decoration-unstable-v1.xml"
    "$WAYLAND_PROTOCOLS/stable/linux-dmabuf/linux-dmabuf-v1.xml"
    "$WAYLAND_PROTOCOLS/unstable/text-input/text-input-unstable-v3.xml"
    "$WAYLAND_PROTOCOLS/stable/presentation-time/presentation-time.xml"
    "$WAYLAND_PROTOCOLS/stable/viewporter/viewporter.xml"
    "$WAYLAND_PROTOCOLS/staging/fractional-scale/fractional-scale-v1.xml"
    "$WAYLAND_PROTOCOLS/unstable/xdg-output/xdg-output-unstable-v1.xml"
    "$WAYLAND_PROTOCOLS/staging/xdg-dialog/xdg-dialog-v1.xml"
    "$WAYLAND_PROTOCOLS/staging/xdg-activation/xdg-activation-v1.xml"
    "$WAYLAND_PROTOCOLS/unstable/primary-selection/primary-selection-unstable-v1.xml"
    "$WAYLAND_PROTOCOLS/staging/ext-data-control/ext-data-control-v1.xml"
    "$WLR_SRC/protocol/wlr-data-control-unstable-v1.xml"
    "$WAYLAND_PROTOCOLS/unstable/pointer-constraints/pointer-constraints-unstable-v1.xml"
    "$WAYLAND_PROTOCOLS/unstable/relative-pointer/relative-pointer-unstable-v1.xml"
    "$WAYLAND_PROTOCOLS/unstable/pointer-gestures/pointer-gestures-unstable-v1.xml"
    "$WAYLAND_PROTOCOLS/stable/tablet/tablet-v2.xml"
)

for xml in "${PROTO_XMLS[@]}"; do
    base=$(basename "$xml" .xml)
    "$WAYLAND_SCANNER" enum-header "$xml" "$inc/wayland-protocols/$base-enum.h"
    "$WAYLAND_SCANNER" server-header "$xml" "$inc/$base-protocol.h"
    if [[ "$TARGET" == host ]]; then
        "$WAYLAND_SCANNER" client-header "$xml" "$inc/$base-client-protocol.h"
    fi
    "$WAYLAND_SCANNER" private-code "$xml" "$work/proto/$base-protocol.c"
done

# pixman regions and libdrm core only. Unused sections are removed at final link.
cat > "$work/pix/pixman-config.h" <<'CONFIG'
#define PACKAGE "pixman"
#define HAVE_PTHREADS 1
#define HAVE_BUILTIN_CLZ 1
#define HAVE_GCC_VECTOR_EXTENSIONS 1
#define SIZEOF_LONG 8
#define TOOLCHAIN_SUPPORTS_ATTRIBUTE_CONSTRUCTOR 1
CONFIG
(
    cd "$work/pix"
    "${cc[@]}" -DHAVE_CONFIG_H -I. -I"$PIXMAN_SRC/pixman" -c "$PIXMAN_SRC"/pixman/pixman-{region32,utils}.c
    "$ar" rcsD libpixman-1.a ./*.o
    mv -f libpixman-1.a "$OUT/lib/libpixman-1.a"
)

python3 "$DRM_SRC/gen_table_fourcc.py" "$inc/drm_fourcc.h" "$work/drm/generated_static_table_fourcc.h"
(
    cd "$work/drm"
    "${cc[@]}" -DHAVE_SYS_SYSMACROS_H -DHAVE_VISIBILITY -DHAVE_OPEN_MEMSTREAM \
        -DMAJOR_IN_SYSMACROS -D_GNU_SOURCE -I. -I"$DRM_SRC" -I"$DRM_SRC/include/drm" \
        -c "$DRM_SRC"/xf86drm{,Hash,Random}.c
)

# Adapt only temporary copies of the pinned sources (same patch on host and Android).
cp "$WLR_SRC"/types/{wlr_linux_dmabuf_v1,wlr_shm,wlr_text_input_v3,wlr_primary_selection,wlr_primary_selection_v1}.c \
   "$WLR_SRC"/types/{seat/wlr_seat_keyboard,data_device/wlr_data_device,xdg_shell/wlr_xdg_toplevel}.c "$work/patched/"
cp "$WLR_SRC"/include/wlr/types/{wlr_linux_dmabuf_v1,wlr_shm,wlr_text_input_v3,wlr_seat}.h "$work/patched/"
patch --batch --fuzz=0 -s -d "$work/patched" -p0 < "$script_dir/android.patch"
cp "$work"/patched/*.h "$inc/wlr/types/"
touch "$work/config.h"

WLR_SRCS=(
    "$shm_src"
    "$work"/proto/*.c
    "$work"/patched/*.c
    "$WLR_SRC"/types/wlr_{compositor,subcompositor,region,xdg_decoration_v1,output_layer}.c
    "$WLR_SRC"/types/xdg_shell/wlr_xdg_{popup,positioner,shell,surface}.c
    "$WLR_SRC"/types/wlr_{presentation_time,viewporter,fractional_scale_v1,xdg_output_v1,output_layout,xdg_dialog_v1,xdg_activation_v1}.c
    "$WLR_SRC"/types/wlr_{ext_data_control_v1,data_control_v1}.c
    "$WLR_SRC"/types/wlr_{pointer_constraints_v1,relative_pointer_v1,pointer_gestures_v1}.c
    "$WLR_SRC"/types/wlr_{input_device,tablet_tool}.c
    "$WLR_SRC"/types/{buffer,tablet_v2}/*.c
    "$WLR_SRC"/types/data_device/wlr_{data_offer,data_source,drag}.c
    "$WLR_SRC"/types/seat/wlr_seat{,_pointer,_touch}.c
    "$WLR_SRC"/types/output/{output,cursor,state,render,swapchain}.c
    "$WLR_SRC"/render/{pass,allocator/allocator}.c
    "$WLR_SRC"/render/{color,color_fallback,drm_syncobj,swapchain,pixel_format,drm_format_set,dmabuf,wlr_texture,wlr_renderer}.c
    "$WLR_SRC"/util/{addon,array,box,env,fd,global,log,matrix,mem,rect_union,region,set,time,token,transform,utf8}.c
)

WLR_CFLAGS=(
    "${cc[@]}" -std=c11 -D_POSIX_C_SOURCE=200809L -DWLR_USE_UNSTABLE -DWLR_PRIVATE=
    -DWLR_LITTLE_ENDIAN=1 -DWLR_BIG_ENDIAN=0 -DHAVE_EVENTFD=1 -DHAVE_LINUX_SYNC_FILE=1
    -I"$work" -I"$WLR_SRC/include"
)

jobs=$(nproc 2>/dev/null || echo 4)
i=0
pids=()
for src in "${WLR_SRCS[@]}"; do
    i=$((i + 1))
    obj="$work/obj/$(printf '%03d' "$i")_$(basename "$src" .c).o"
    "${WLR_CFLAGS[@]}" -c "$src" -o "$obj" &
    pids+=($!)
    if (( ${#pids[@]} >= jobs )); then
        wait "${pids[0]}"
        pids=("${pids[@]:1}")
    fi
done
for pid in "${pids[@]}"; do
    wait "$pid"
done

"$ar" rcsD "$work/libwlroots.a" "$work"/obj/*.o "$work"/drm/*.o
mv -f "$work/libwlroots.a" "$OUT/lib/libwlroots.a"
