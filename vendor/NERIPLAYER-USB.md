# Vendored NeriPlayer USB engine

Source: https://github.com/cwuom/NeriPlayer at
`a739a8c97f958e9fb6c473b4031fafbd14c4222c`.
The original directory layout is retained under `vendor/neriplayer`.
The USB library uses the upstream `neri_usb_core`, `neri_usb_android`
and `neri_libusb` targets; only this subsystem is linked. The upstream
libusb is 1.0.30 and its code has not been modified.
NeriPlayer's repository licence, native licence notice, and libusb's
LGPL-2.1 licence text are packaged with the plugin.

## Reproducing and updating the source import

1. Clone the public upstream into a separate checkout and fetch the recorded commit.
   From the plugin checkout run `vendor/sync-neriplayer-usb.sh /path/to/NeriPlayer`.
2. This restores the source files from the pinned tree and reapplies
   `vendor/neriplayer-ampp-safety.patch`,
   `vendor/neriplayer-ampp-close-contract.patch`,
   `vendor/neriplayer-ampp-iso-health.patch`,
   `vendor/neriplayer-ampp-performance.patch`,
   `vendor/neriplayer-ampp-trace.patch` (bounded per-stream ISO diagnostics),
   `vendor/neriplayer-ampp-frame-budget.patch` (PCM completion and recovery limits), then
   `vendor/neriplayer-ampp-idle-adpf.patch` (feedback-aligned ADPF target, IN+OUT event-thread work duration reporting, and non-fatal ISO anomaly retention). The checked-in libusb COPYING text and
   separately adapted Kotlin bridge/small policies are not changed by the script.
3. To upgrade, compare the USB, libusb, tests, licences and Kotlin portions between
   pinned versions. Start with a clean vendored directory for the new snapshot
   so upstream deletions cannot leave stale files. Update the pin and any changed
   import paths, refresh the exact libusb COPYING if applicable, and rebase the safety
   patch against the new upstream sources.
4. Verify against this plugin's complete host suite, the imported CTest tests and
   plugin ELF/JNI/DEX checks, then run the hardware matrix before shipping. No
   network download of NeriPlayer is performed by the plugin or normal build.

## Changes to upstream Native files

The patch prohibits open-time gain increases and unmuting, requires verified
hardware writes, restores the readable originals, and guards hardware gain when
starting/rearming. Live hardware steps are verified without restarting the
transport; a failed readback mutes instead of restoring possibly louder defaults
while transfers are live. A read-only JNI query reports the loudest channel's
hardware floor so the host can add only the missing software attenuation.
It requires UAC2 readback after selecting the actual alternate
setting and rejects unexpected UAC1 rate readback; fixed UAC1 descriptor-only
operation remains allowed. It disallows implicit rate/channel conversion in the
plugin JNI prepare call, extends exact integer widening to little endian data,
and zero-fills immediately for digital mute (including replay after pause). Start
and re-arm seed the gain ramp at the current target instead of stale unity.
Pre-packed replay after pause is capped at the new digital-gain envelope using
the highest applied gain in this pipeline epoch. This may conservatively soften
that short replay prefix after a drop; fresh PCM is never attenuated twice. USB descriptor parsing, transport,
feedback, ring, and recovery remain upstream.

## AE close acknowledgement and hardware-volume routing

The incremental close-contract patch leaves the upstream transfer callback,
event-loop, feedback and PCM scheduling implementation unchanged. JNI close
receipts distinguish pending quarantine, confirmed cleanup, confirmed physical
detach, unconfirmed cleanup, and unsafe cleanup (e.g. failure to restore gain,
park an alternate or release an interface). Only the confirmed states permit
automatic handback; an unregistered/open-failure close is also represented by the
global admission barrier. A later exact-token detach may update a quarantined
handle. Unsafe/unconfirmed failures cannot be erased with forgetClose; recovery
requires a controlled process restart. A failed USB release does not guarantee
that an external DAC's analog output has stopped.

Hardware volume is enabled only after the selected AudioStreaming alternate's
terminal link identifies a matching USB streaming input terminal, with a
complete simple Feature Unit chain to a single physical output and either
master volume or writable volume for every output channel. Unsupported,
ambiguous or branched topologies use software attenuation. Changing the
selected alternate when such a hardware route exists requires reopening and
re-proving the route; no cached route is inherited across that change.

`tests/neri/close/run.sh` exercises the actual registry and close finalizer with
mocked USB interface operations/cancellation completion on Linux; no physical
USB driver calls or audio playback occur in this harness.

## High-Speed ISO health & real-PCM settlement (`neriplayer-ampp-iso-health.patch`)

On High-Speed UAC2 `interval=1` DACs (`intervalsPerSecond=8000`, 125 µs per
microframe packet, 64 packets = 8 ms per URB), upstream's raw per-packet count
(`kIsoPacketErrorFailureScore = 8`) tripped `IsoPacketErrorBurst` (`FreshOpen`)
on a single 1 ms background scheduling hiccup even when the remaining 56 packets
and subsequent in-flight transfers succeeded with explicit feedback locked.
Conversely, on low-frequency endpoints (`intervalsPerSecond < 1000`) each packet
lasts > 1 ms, and periodic heavy loss (e.g. `63/64` failed every 3rd transfer)
decayed back to score 0 without triggering recovery. Additionally, `transferCallback`
previously summed completed bytes across silence-padded tail packets, allowing
completed silence packets to mask failed real-audio packets in the same transfer.

`neriplayer-ampp-iso-health.patch` addresses all three in `usb_iso_transfer_health.h`,
`usb_exclusive_session_state.h`, and `usb_exclusive_transfer_run.cpp`:
1. **Real-audio interval settlement**: `accumulateIsoPacketRealAudio` computes the
   intersection of each completed packet's `[offset, offset + min(req, actual))`
   with `[0, queuedPlayerFrames * frameBytes)`, advancing offset by requested
   length, counting only complete frames per packet (no cross-packet stitching),
   and preserving contiguous completed-prefix semantics on cancelled transfers.
2. **Unified microsecond duration & burst score**: converts packet counts to
   microseconds via `ceil(count * 1_000_000 / intervalsPerSecond)` across all
   rates (including `< 1000`), capping a partial-error transfer at 2 points and
   a 100%-failed transfer at 3 points (`kIsoPacketErrorFailureScore = 8`).
3. **Sustained-loss leaky bucket**: tracks session-scoped scaled loss debt
   (5% tolerance, 50 ms excess debt threshold, scaled ×100 for fractional
   remainder preservation without floats), triggering `IsoPacketErrorBurst → FreshOpen`
   on periodic/sustained loss (~250 ms at 25% loss, ~1 s at 10% loss) while
   allowing transient 1–2 ms jitters to drain back to 0.

Upstream `LIBUSB_TRANSFER_NO_DEVICE`, non-completed transfer status, explicit
feedback clock failure, and 1500 ms completion-stall checks remain unchanged.

## Building with a replacement LGPL library

`native/CMakeLists.txt` accepts
`-DAUDIO_ENHANCER_LIBUSB_ARCHIVE=/absolute/path/to/libusb.a` to relink against a
compatible modified libusb instead of the vendored archive. Build it with the
same NDK/ABI, at API 26 or lower, with PIC and the included compatible headers.
Example invocations (replace these example paths):

```sh
cmake -S native -B /tmp/audioenhancer-usb-arm64 -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 \
  -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
  -DAUDIO_ENHANCER_LIBUSB_ARCHIVE=/path/to/replacement/libusb-arm64.a
cmake --build /tmp/audioenhancer-usb-arm64
```

Repeat with `armeabi-v7a` and its matching archive as needed. The output
`libaudioenhancer_usb.so` replaces `lib/<abi>/libaudioenhancer_usb.so` in the
test ZIP. For binary distribution, provide the matching complete corresponding
source and relinking materials with the licence notices; the test package is not
a formal release.
