# Sourced by deps.sh (and optionally with WAYLAND_SOURCES_ONLY_VARS=1 for paths).
: "${OUT:?}"
SRC_DIR=${WAYLAND_DEPS_SRC:-$OUT/src}

export SRC_DIR
export FFI_SRC=$SRC_DIR/libffi-3.4.6
export WAYLAND_SRC=$SRC_DIR/wayland-1.26.0
export WAYLAND_PROTOCOLS=$SRC_DIR/wayland-protocols-1.50
export WLR_SRC=$SRC_DIR/wlroots-0.20.3
export PIXMAN_SRC=$SRC_DIR/pixman-0.46.4
export DRM_SRC=$SRC_DIR/libdrm-2.4.134
export XKB_SRC=$SRC_DIR/xkbcommon-1.13.2

if [[ "${WAYLAND_SOURCES_ONLY_VARS:-0}" == "1" ]]; then
    return 0
fi

fetch() {
    local url=$1 sha=$2 file=$SRC_DIR/${1##*/} dest=$SRC_DIR/$3
    if [[ ! -f "$file" ]]; then
        curl --fail --location --show-error --silent "$url" -o "$file.part"
        mv -f "$file.part" "$file"
    fi
    echo "$sha  $file" | sha256sum --check
    if [[ ! -e "$dest/.unpacked-$sha" ]]; then
        rm -rf "$dest"
        mkdir -p "$dest"
        tar -xf "$file" --strip-components=1 -C "$dest"
        touch "$dest/.unpacked-$sha"
    fi
}

mkdir -p "$SRC_DIR"
fetch https://github.com/libffi/libffi/releases/download/v3.4.6/libffi-3.4.6.tar.gz \
    b0dea9df23c863a7a50e825440f3ebffabd65df1497108e5d437747843895a4e libffi-3.4.6
fetch https://gitlab.freedesktop.org/wayland/wayland/-/releases/1.26.0/downloads/wayland-1.26.0.tar.xz \
    64176eaa46e4969903e286f8e5ef8331affc17fdf03ac9b58381d2b23162b7a3 wayland-1.26.0
fetch https://gitlab.freedesktop.org/wayland/wayland-protocols/-/releases/1.50/downloads/wayland-protocols-1.50.tar.xz \
    4460c20cfcf68b994a5ee206ed15fc19ad312f16c96075186e83b0e3f4aa48a5 wayland-protocols-1.50
fetch https://gitlab.freedesktop.org/-/project/12103/uploads/60e59d6a314832f8bf3bd7c754650a26/wlroots-0.20.3.tar.gz \
    461111b1642392c274d09b661147ed53e71e557c096ff63c9ff1ee1831b9fb62 wlroots-0.20.3
fetch https://cairographics.org/releases/pixman-0.46.4.tar.gz \
    d09c44ebc3bd5bee7021c79f922fe8fb2fb57f7320f55e97ff9914d2346a591c pixman-0.46.4
fetch https://dri.freedesktop.org/libdrm/libdrm-2.4.134.tar.xz \
    ac5e74d157830eb8bee44c6a6bf3ad49774ef0dd2a72bdad74a8f20308b52a95 libdrm-2.4.134
fetch https://github.com/xkbcommon/libxkbcommon/archive/refs/tags/xkbcommon-1.13.2.tar.gz \
    acc4d5f7c3cbba5f9f8d08d8bdbeede84ecede46792f47929aa9321873385528 xkbcommon-1.13.2
