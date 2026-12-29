#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
JANUX_BIN="${JANUX_BIN:-$REPO_ROOT/build/janux}"
JANUX_PURE_BIN="${JANUX_PURE_BIN:-$REPO_ROOT/build/janux-pure}"
JANUX_NOBINFMT_BIN="${JANUX_NOBINFMT_BIN:-$REPO_ROOT/build/janux-nobinfmt}"
CC="${CC:-gcc}"
ARCH="$(uname -m)"
SRC="$SCRIPT_DIR/oronix_exec_policy_test.c"
ROOT="$(mktemp -d /tmp/oronix-exec-policy.XXXXXX)"
trap 'rm -rf "$ROOT"' EXIT

# Use the host glibc in a private guest filesystem, including for the alternate interpreter name.
LD_HOST="$(readelf -l /bin/sh | sed -n 's/.*\[Requesting program interpreter: \(.*\)\].*/\1/p')"
LIBC_HOST="$(ldd /bin/sh | awk '/libc\.so\.6/ {print $3; exit}')"
mkdir -p "$ROOT/bin" "$ROOT/usr/lib" "$ROOT/tmp" "$ROOT/run/user/0" "$ROOT/opt/fake-chr"
cp -L "$LD_HOST" "$ROOT/usr/lib/${LD_HOST##*/}"
cp -L "$LIBC_HOST" "$ROOT/usr/lib/libc.so.6"
ln "$ROOT/usr/lib/${LD_HOST##*/}" "$ROOT/usr/lib/ld-musl-test.so.1"

flags=(-O2 -Wall -Wextra -Werror)
guest_flags=(-Wl,--disable-new-dtags -Wl,-rpath,/usr/lib)
"$CC" "${flags[@]}" "${guest_flags[@]}" -Wl,--dynamic-linker="/usr/lib/${LD_HOST##*/}" "$SRC" -o "$ROOT/bin/policy"
"$CC" "${flags[@]}" "${guest_flags[@]}" -Wl,--dynamic-linker=/usr/lib/ld-musl-test.so.1 "$SRC" -o "$ROOT/bin/policy_musl"
if [[ "$ARCH" == aarch64 || "$ARCH" == arm64 ]]; then
    flags+=(-mno-outline-atomics -mbranch-protection=none)
fi
flags+=(-nostdlib -fno-stack-protector)
"$CC" "${flags[@]}" -shared -fPIC -DDUMMY_ZINK_DSO "$SRC" -o "$ROOT/run/user/0/libzinkkopper.so"
"$CC" "${flags[@]}" -shared -fPIC -DDUMMY_OTHER_DSO "$SRC" -o "$ROOT/run/user/0/libother_dummy.so"
"$CC" "${flags[@]}" -DSTATIC_ENV_PROBE -fvisibility=hidden -ffreestanding -fno-asynchronous-unwind-tables \
    -fPIE -static-pie -Wl,--no-dynamic-linker "$SRC" -o "$ROOT/bin/static_env_probe"
if readelf -l "$ROOT/bin/static_env_probe" | grep -q INTERP; then
    echo "FAIL: static_env_probe has PT_INTERP" >&2
    exit 1
fi

# Keep inherited desktop, Electron and binfmt settings out of every guest.
expect() {
    local want="$1" got
    shift
    if ! got="$(env -i "$@")" || [[ "$got" != "$want" ]]; then
        echo "FAIL ($*): want '$want', got '$got'" >&2
        exit 1
    fi
}

for name in chromium chrome-sandbox chrome_crashpad_handler; do
    ln "$ROOT/bin/policy" "$ROOT/opt/fake-chr/$name"
done
ln -s /nix/store/fake-dangling-icudtl "$ROOT/opt/fake-chr/icudtl.dat"
touch "$ROOT/opt/fake-chr/resources.pak" "$ROOT/opt/fake-chr/chrome_100_percent.pak"
chrome=("$ROOT" /opt/fake-chr/chromium)
expect '--print-args|https://a' "$JANUX_BIN" "${chrome[@]}" --print-args https://a
expect '--no-sandbox|--print-args|https://a' ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "${chrome[@]}" --print-args https://a
expect '--print-args|https://a' ORONIX_NO_SANDBOX=1 "$JANUX_PURE_BIN" "${chrome[@]}" --print-args https://a
expect '--no-sandbox|--print-args|https://a' ORONIX_NO_SANDBOX=1 "$JANUX_NOBINFMT_BIN" "${chrome[@]}" --print-args https://a
expect '--print-args|--no-sandbox' ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "${chrome[@]}" --print-args --no-sandbox
expect '--type=renderer|--print-args' ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "${chrome[@]}" --type=renderer --print-args
expect '--print-args' ORONIX_NO_SANDBOX=1 ELECTRON_RUN_AS_NODE=1 "$JANUX_BIN" "${chrome[@]}" --print-args
expect '--no-sandbox|--print-args' ORONIX_NO_SANDBOX=1 ELECTRON_RUN_AS_NODE=0 "$JANUX_BIN" "${chrome[@]}" --print-args
expect '--print-args' ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chrome-sandbox --print-args
expect '--print-args' ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chrome_crashpad_handler --print-args
expect '--print-args' ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /bin/policy --print-args
touch "$ROOT/opt/fake-chr/libcef.so"
expect '--print-args' ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "${chrome[@]}" --print-args
echo '[PASS] Chromium / Electron argv'

ln "$ROOT/bin/policy" "$ROOT/bin/echo"
env -i "$JANUX_BIN" "$ROOT" /bin/policy --emit-foreign /tmp/fake_i386 /tmp/fake_x86_64
expect '/tmp/fake_i386 --print-args foo' \
    ORONIX_BINFMT_I386=/bin/echo ORONIX_BINFMT_X86_64=/bin/policy \
    "$JANUX_BIN" "$ROOT" /tmp/fake_i386 --print-args foo
expect '/tmp/fake_i386 baz' ORONIX_BINFMT_X86_64=/bin/echo "$JANUX_BIN" "$ROOT" /tmp/fake_i386 baz
expect '/tmp/fake_i386 stale' ORONIX_BINFMT_I386=/nonexistent/box64 ORONIX_BINFMT_X86_64=/bin/echo \
    "$JANUX_BIN" "$ROOT" /tmp/fake_i386 stale

# Only a surviving caller that got ENOEXEC can print ENOEXEC_OK.
i386=("$ROOT" /bin/policy --exec-foreign /tmp/fake_i386 foo)
expect '/tmp/fake_i386 foo' ORONIX_BINFMT_I386=/bin/echo "$JANUX_BIN" "${i386[@]}"
expect ENOEXEC_OK ORONIX_BINFMT_I386=/bin/echo "$JANUX_PURE_BIN" "${i386[@]}"
expect ENOEXEC_OK ORONIX_BINFMT_I386=/bin/echo "$JANUX_NOBINFMT_BIN" "${i386[@]}"
expect ENOEXEC_OK ORONIX_BINFMT_I386=bin/echo "$JANUX_BIN" "${i386[@]}"
expect ENOEXEC_OK ORONIX_BINFMT_DISABLE=1 ORONIX_BINFMT_I386=/bin/echo "$JANUX_BIN" "${i386[@]}"
expect ENOEXEC_OK ORONIX_BINFMT_I386=/tmp/fake_i386 "$JANUX_BIN" "${i386[@]}"
if [[ "$ARCH" == aarch64 || "$ARCH" == arm64 ]]; then
    x64=("$ROOT" /bin/policy --exec-foreign /tmp/fake_x86_64 x64arg)
    expect '/tmp/fake_x86_64 x64arg' ORONIX_BINFMT_X86_64=/bin/echo "$JANUX_BIN" "$ROOT" /tmp/fake_x86_64 x64arg
    expect ENOEXEC_OK ORONIX_BINFMT_DISABLE=1 ORONIX_BINFMT_X86_64=/bin/echo "$JANUX_BIN" "${x64[@]}"
    expect ENOEXEC_OK ORONIX_BINFMT_X86_64=/tmp/fake_x86_64 "$JANUX_BIN" "${x64[@]}"

    # Install both candidates only after the override rejection checks.
    mkdir -p "$ROOT/opt/compat" "$ROOT/run/current-system/sw/bin"
    printf '#!/bin/echo PATH\n' > "$ROOT/opt/compat/box64"
    printf '#!/bin/echo NIX\n' > "$ROOT/run/current-system/sw/bin/box64"
    chmod 755 "$ROOT/opt/compat/box64" "$ROOT/run/current-system/sw/bin/box64"
    expect 'PATH /opt/compat/box64 /tmp/fake_x86_64 arg' \
        PATH=/opt/compat:/usr/bin:/bin "$JANUX_BIN" "$ROOT" /tmp/fake_x86_64 arg
    expect 'NIX /run/current-system/sw/bin/box64 /tmp/fake_x86_64 arg' \
        "$JANUX_BIN" "$ROOT" /tmp/fake_x86_64 arg
    echo '[PASS] ARM64 box64 PATH priority and NixOS fallback'
fi
echo '[PASS] Foreign ELF overrides and ENOEXEC'

expect ZINK_PRELOAD_OK "$JANUX_BIN" "$ROOT" /bin/policy --zink-preload
expect ZINK_PRELOAD_OK "$JANUX_BIN" --no-fake-root "$ROOT" /bin/policy --zink-preload
gpu=(WAYLAND_DISPLAY=wayland-0 MESA_LOADER_DRIVER_OVERRIDE=zink)
restored='PRELOAD=/run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x0|FIRST=2'
unset_out='PRELOAD=<unset>|ZINK=0x0|OTHER=0x0|FIRST=0'
expect ZINK_PRELOAD_SINGLE_OK "$JANUX_NOBINFMT_BIN" "$ROOT" /bin/policy --zink-preload "$restored"
expect "$restored" "${gpu[@]}" "$JANUX_BIN" "$ROOT" /bin/policy --zink-child
expect "$unset_out" "${gpu[@]}" "$JANUX_PURE_BIN" "$ROOT" /bin/policy --zink-child
expect "$restored" "${gpu[@]}" "$JANUX_NOBINFMT_BIN" "$ROOT" /bin/policy --zink-child
if [[ "$(id -u)" != 0 ]]; then
    chmod 000 "$ROOT/run/user/0/libzinkkopper.so"
    expect ZINK_PRELOAD_SINGLE_OK "$JANUX_BIN" --no-fake-root "$ROOT" /bin/policy --zink-preload "$unset_out"
fi
echo '[PASS] Zink LD_PRELOAD'
