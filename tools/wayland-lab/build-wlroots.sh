#!/usr/bin/env bash
# Compile the rendererless protocol subset. Do not enable a DRM backend.
set -euo pipefail
work=$(mktemp -d "$OUT/.wlr.XXXXXX")
trap 'rm -rf "$work"' EXIT
inc=$OUT/include
mkdir -p "$inc"/{wlr,wayland-protocols} "$work"/{obj,drm,pix}
cc=("$NDK_BIN/aarch64-linux-android29-clang" -O2 -fPIC -fvisibility=hidden -DNDEBUG
    -ffunction-sections -fdata-sections -I"$inc"
    "-ffile-prefix-map=$OUT/src/=upstream/" "-ffile-prefix-map=$work/=android/")
ar=$NDK_BIN/llvm-ar

# Only the xkbcommon headers are needed for the keyboard types in wlr_seat.h.
cp -R "$XKB_SRC/include/xkbcommon" "$inc/"
cp -R "$WLR_SRC/include/wlr/." "$inc/wlr/"
sed -E 's/^#mesondefine (.*)/#define \1 0/' "$WLR_SRC/include/wlr/config.h.in" > "$inc/wlr/config.h"
cp "$PIXMAN_SRC/pixman/pixman.h" "$inc/"
sed -e 's/@PIXMAN_VERSION_MAJOR@/0/g;s/@PIXMAN_VERSION_MINOR@/46/g;s/@PIXMAN_VERSION_MICRO@/4/g' \
    "$PIXMAN_SRC/pixman/pixman-version.h.in" > "$inc/pixman-version.h"
cp "$DRM_SRC/include/drm/"{drm,drm_fourcc,drm_mode}.h "$DRM_SRC/xf86drm.h" "$inc/"

for name in stable/xdg-shell/xdg-shell unstable/xdg-decoration/xdg-decoration-unstable-v1 stable/linux-dmabuf/linux-dmabuf-v1 unstable/text-input/text-input-unstable-v3; do
    xml="$WAYLAND_PROTOCOLS/$name.xml"
    base=${name##*/}
    "$WAYLAND_SCANNER" enum-header "$xml" "$inc/wayland-protocols/$base-enum.h"
    "$WAYLAND_SCANNER" server-header "$xml" "$inc/$base-protocol.h"
    "$WAYLAND_SCANNER" client-header "$xml" "$inc/$base-client-protocol.h"
    "$WAYLAND_SCANNER" private-code "$xml" "$work/$base-protocol.c"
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
    "$ar" rcs libpixman-1.a ./*.o
    mv libpixman-1.a "$OUT/lib/"
)
python3 "$DRM_SRC/gen_table_fourcc.py" "$inc/drm_fourcc.h" "$work/drm/generated_static_table_fourcc.h"
(
    cd "$work/drm"
    "${cc[@]}" -DHAVE_SYS_SYSMACROS_H -DHAVE_VISIBILITY -DHAVE_OPEN_MEMSTREAM \
        -DMAJOR_IN_SYSMACROS -D_GNU_SOURCE -I. -I"$DRM_SRC" -I"$DRM_SRC/include/drm" \
        -c "$DRM_SRC"/xf86drm{,Hash,Random}.c
)

# Adapt only temporary copies of the pinned sources.
cp "$WLR_SRC"/types/{wlr_linux_dmabuf_v1,wlr_shm}.c "$WLR_SRC"/types/seat/wlr_seat_keyboard.c "$work/"
patch --batch --fuzz=0 -s -d "$work" -p0 < tools/wayland-lab/android.patch
touch "$work/config.h"
port=$PWD/tools/wayland-lab/android-shm.c
(
    cd "$work/obj"
    "${cc[@]}" -std=c11 -D_POSIX_C_SOURCE=200809L -DWLR_USE_UNSTABLE -DWLR_PRIVATE= \
        -DWLR_LITTLE_ENDIAN=1 -DWLR_BIG_ENDIAN=0 -DHAVE_EVENTFD=1 -DHAVE_LINUX_SYNC_FILE=1 \
        -I"$work" -I"$WLR_SRC/include" -c "$port" "$work"/*.c \
        "$WLR_SRC"/types/wlr_{compositor,subcompositor,region,xdg_decoration_v1,primary_selection,text_input_v3}.c \
        "$WLR_SRC"/types/{buffer,xdg_shell,data_device}/*.c \
        "$WLR_SRC"/types/seat/wlr_seat{,_pointer,_touch}.c \
        "$WLR_SRC"/types/output/{output,cursor,state}.c "$WLR_SRC"/types/wlr_output_layer.c \
        "$WLR_SRC"/render/{color,color_fallback,drm_syncobj,swapchain,pixel_format,drm_format_set,dmabuf,wlr_texture,wlr_renderer}.c \
        "$WLR_SRC"/util/{addon,array,box,env,fd,global,log,matrix,mem,rect_union,region,set,time,token,transform,utf8}.c
    "$ar" rcs libwlroots.a ./*.o ../drm/*.o
    mv libwlroots.a "$OUT/lib/"
)
