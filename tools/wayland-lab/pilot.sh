#!/usr/bin/env bash
# Keep the app, signing key and all intermediate files separate from make apk.
set -euo pipefail
export OUT="${OUT:-$PWD/build/wayland-lab}"
WAYLAND_SOURCES_ONLY_VARS=1 source tools/wayland-lab/sources.sh
dir=build/wayland-pilot
mkdir -p "$dir"
cc=("$NDK_BIN/aarch64-linux-android29-clang" -O2 -Wall -Wextra -Werror -I"$OUT/include"
    -I"$WLR_SRC/include" -L"$OUT/lib" -Wl,--gc-sections,-z,max-page-size=16384)
libs=(-lwlroots -lwayland-client -lffi -lm -landroid)
"${cc[@]}" tools/wayland-lab/probe.c "${libs[@]}" -o "$dir/probe"
"${cc[@]}" -DPILOT_CLIENT tools/wayland-lab/{rounds,client}.c "${libs[@]}" -o "$dir/rounds"

for src in Makefile app janux tools; do ln -sfn "../../$src" "$dir/$src"; done
sed -e 's/android:label="Oronix"/android:label="Oronix Pilot" android:debuggable="true"/' \
    -e 's/android:authorities="today.honkai.oronix\./android:authorities="today.honkai.oronix.pilot./g' \
    -e '/<\/application>/i\        <activity android:name=".PilotActivity" android:exported="true" android:permission="android.permission.DUMP" android:configChanges="orientation|screenSize|smallestScreenSize|screenLayout|keyboard|keyboardHidden|navigation|uiMode" />' \
    app/AndroidManifest.xml > "$dir/AndroidManifest.xml"
OUT="$OUT" "$MAKE" -C "$dir" WL_ANDROID="$OUT" -f Makefile BUILD_TYPE=debug -f tools/wayland-lab/pilot.mk apk
