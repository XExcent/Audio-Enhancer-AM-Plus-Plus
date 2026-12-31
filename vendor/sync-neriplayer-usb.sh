#!/usr/bin/env bash
set -euo pipefail
if (( $# != 1 )); then
    echo "Usage: $0 /path/to/NeriPlayer" >&2
    exit 2
fi
pin=a739a8c97f958e9fb6c473b4031fafbd14c4222c
repo="$(cd "$(dirname "$0")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cpp=modules/native/src/main/cpp
git -C "$1" archive "$pin" LICENSE THIRD_PARTY_LICENSES.md \
  "$cpp/usb" "$cpp/README.md" "$cpp/cmake/NeriNativeCompileOptions.cmake" "$cpp/third_party/libusb" "$cpp/tests/usb" \
  tools_pub/usb-async-lab | tar -x -C "$tmp"
if [[ -f "$repo/vendor/neriplayer-ampp-safety.patch" ]]; then
    patch -d "$tmp" -p1 < "$repo/vendor/neriplayer-ampp-safety.patch"
fi
if [[ -f "$repo/vendor/neriplayer-ampp-close-contract.patch" ]]; then
    patch -d "$tmp" -p1 < "$repo/vendor/neriplayer-ampp-close-contract.patch"
fi
if [[ -f "$repo/vendor/neriplayer-ampp-iso-health.patch" ]]; then
    patch -d "$tmp" -p1 < "$repo/vendor/neriplayer-ampp-iso-health.patch"
fi
patch -d "$tmp" -p1 < "$repo/vendor/neriplayer-ampp-performance.patch"
patch -d "$tmp" -p1 < "$repo/vendor/neriplayer-ampp-trace.patch"
patch -d "$tmp" -p1 < "$repo/vendor/neriplayer-ampp-frame-budget.patch"
patch -d "$tmp" -p1 < "$repo/vendor/neriplayer-ampp-idle-adpf.patch"
mkdir -p "$repo/vendor/neriplayer"
cp -a "$tmp/." "$repo/vendor/neriplayer/"
