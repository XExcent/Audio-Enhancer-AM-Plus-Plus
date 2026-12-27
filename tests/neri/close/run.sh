#!/usr/bin/env bash
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../../.." && pwd)"
native="$root/vendor/neriplayer/modules/native/src/main/cpp"
: "${CXX:=g++}" "${JAVA_HOME:?Point JAVA_HOME at a Linux JDK providing jni.h}"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
"$CXX" -O1 -std=c++17 -ffunction-sections -fdata-sections -Wl,--gc-sections -pthread \
  -I"$native" -I"$native/third_party" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
  -I"$dir/../volume/stubs" "$dir/test.cpp" \
  "$native/usb/exclusive/usb_exclusive_handle_registry.cpp" "$native/usb/exclusive/usb_exclusive_device_session.cpp" "$native/usb/exclusive/usb_exclusive_bridge.cpp" \
  "$native"/usb/pcm/*.cpp "$native"/usb/feedback/*.cpp -l:libusb-1.0.so.0 -o "$scratch/close-test"
"$scratch/close-test"
"$scratch/close-test" unpublished
"$scratch/close-test" partial-free
