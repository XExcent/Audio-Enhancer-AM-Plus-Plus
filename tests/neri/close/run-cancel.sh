#!/usr/bin/env bash
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../../.." && pwd)"
native="$root/vendor/neriplayer/modules/native/src/main/cpp"
: "${CXX:=g++}" "${JAVA_HOME:?Point JAVA_HOME at a Linux JDK providing jni.h}"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
mapfile -t sources < <(find "$native/usb" -name '*.cpp' | sort)
"$CXX" -O1 -std=c++17 -ffunction-sections -fdata-sections -Wl,--gc-sections -pthread \
 -I"$native" -I"$native/third_party" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
 -I"$dir/../volume/stubs" "$dir/cancel.cpp" "${sources[@]}" -l:libusb-1.0.so.0 -o "$scratch/cancel-test"
timeout 15 "$scratch/cancel-test"
