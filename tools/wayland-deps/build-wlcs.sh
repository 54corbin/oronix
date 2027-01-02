#!/usr/bin/env bash
# Host test runner only. WLCS 1.8.1 truncates the test SHM file inside assert().
set -euo pipefail

out="$PWD/build/wlcs"
mkdir -p "$out"
curl -fsSL https://github.com/canonical/wlcs/archive/refs/tags/v1.8.1.tar.gz -o "$out/v1.8.1.tar.gz"
echo "6faaa0ac942d388bbabfac8840949a0548d351400005adca008df6291ee99819  $out/v1.8.1.tar.gz" | sha256sum -c -
tar -xzf "$out/v1.8.1.tar.gz" -C "$out"
CMAKE_POLICY_VERSION_MINIMUM=3.5 cmake -S "$out/wlcs-1.8.1" -B "$out/obj" \
    -DCMAKE_INSTALL_PREFIX="$out" -DCMAKE_INSTALL_LIBDIR=lib -DCMAKE_BUILD_TYPE=Debug \
    -DWLCS_BUILD_ASAN=OFF -DWLCS_BUILD_TSAN=OFF -DWLCS_BUILD_UBSAN=OFF
cmake --build "$out/obj" --target wlcs --parallel 4
cmake --install "$out/obj"
