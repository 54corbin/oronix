#!/usr/bin/env bash
set -euo pipefail
lab=tools/wayland-lab
export OUT=$PWD/build/wayland-lab
export PATH="$JAVA_HOME/bin:$PATH"
WAYLAND_SCANNER=$(command -v "$WAYLAND_SCANNER") || { echo "Missing wayland-scanner" >&2; exit 1; }
source "$lab/sources.sh"
bash "$lab/build-wayland.sh"
bash "$lab/build-wlroots.sh"

mkdir -p "$OUT"/{classes,dex,lib/arm64-v8a}
"$NDK_BIN/aarch64-linux-android29-clang" -shared -O2 -fPIC -Wl,-soname,libhardware.so,-z,max-page-size=16384 \
    app/jni/gpu/hwstub.c -o "$OUT/lib/arm64-v8a/libhardware.so"
so=$OUT/lib/arm64-v8a/libwaylandlab.so
"$NDK_BIN/aarch64-linux-android29-clang" -std=gnu11 -DWLR_USE_UNSTABLE -O2 -Wall -Wextra \
    -fPIC -ffunction-sections -fdata-sections -fvisibility=hidden -shared \
    -Wl,--no-undefined,--gc-sections,--exclude-libs,ALL,-z,max-page-size=16384 \
    -Iapp/jni/gpu -Iapp/jni/wayland -I"$OUT/include" -I"$WLR_SRC/include" \
    "$lab/server.c" "$lab/client.c" app/jni/wayland/{wl_shm_copy,wl_log}.c "$@" \
    -L"$OUT/lib" -lwlroots -lpixman-1 -lwayland-server -lwayland-client -lffi \
    -landroid -llog -ldl -lm -o "$so"
"$NDK_BIN/llvm-strip" --strip-unneeded "$so"
"$NDK_BIN/llvm-readelf" -lW "$so" | awk '/ LOAD / {n++; if ($NF != "0x4000") exit 1} END {if (!n) exit 1}'
if "$NDK_BIN/llvm-readelf" -d "$so" | grep -Ei 'NEEDED.*(libEGL|libGLES|libvulkan)'; then exit 1; fi

javac --release 11 -classpath "$ANDROID_JAR" -d "$OUT/classes" "$lab/LabActivity.java"
"$BUILD_TOOLS/d8" --min-api 29 --lib "$ANDROID_JAR" --output "$OUT/dex" \
    "$OUT"/classes/today/honkai/oronix/waylandlab/*.class
"$BUILD_TOOLS/aapt2" link -I "$ANDROID_JAR" -o "$OUT/base.apk" --manifest "$lab/AndroidManifest.xml"
(
    cd "$OUT"
    python3 - <<'PY'
import zipfile
with zipfile.ZipFile("base.apk", "a", zipfile.ZIP_DEFLATED) as apk:
    apk.write("dex/classes.dex", "classes.dex")
    apk.write("lib/arm64-v8a/libwaylandlab.so")
    apk.write("lib/arm64-v8a/libhardware.so")
PY
    "$BUILD_TOOLS/zipalign" -f 4 base.apk aligned.apk
    # Use only the debug key for this separate test package.
    unset KEYSTORE_PROPERTIES KEYSTORE KEY_ALIAS KEYSTORE_PASS KEY_PASS
    bash ../../tools/sign-apk.sh aligned.apk wayland-lab.apk
    "$BUILD_TOOLS/apksigner" verify wayland-lab.apk
)
