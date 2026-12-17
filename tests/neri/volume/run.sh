#!/usr/bin/env bash
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$dir/../../.." && pwd)"
native="$root/vendor/neriplayer/modules/native/src/main/cpp"
: "${CXX:=g++}"
: "${JAVA_HOME:?Point JAVA_HOME at a Linux JDK providing jni.h}"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
# GC unused JNI routines, but link the Linux libusb runtime for the handle's
# feedback objects. This harness never initializes or opens a USB device.
"$CXX" -O2 -std=c++17 -ffunction-sections -fdata-sections -Wl,--gc-sections -pthread \
  -I"$native" -I"$native/third_party" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
  -I"$dir/stubs" "$dir/test.cpp" "$native/usb/exclusive/usb_exclusive_pcm_playback.cpp" \
  "$native/usb/exclusive/usb_exclusive_feature_units.cpp" "$native/usb/control/usb_feature_unit.cpp" \
  "$native"/usb/pcm/*.cpp "$native"/usb/feedback/*.cpp -l:libusb-1.0.so.0 -o "$scratch/volume-test"
"$scratch/volume-test"
