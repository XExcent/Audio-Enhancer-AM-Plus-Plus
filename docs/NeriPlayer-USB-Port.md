# NeriPlayer USB exclusive backend

## Scope and provenance

Audio Enhancer continues to own the Apple Music `AudioTrack` integration, USB
permission and device selection, UI, persistent policy and system-volume
coordination. It passes an already authorized connection's descriptor to
NeriPlayer. NeriPlayer owns the native handle and the streaming interfaces,
clock and endpoint negotiation, explicit USB feedback, packet scheduling, PCM
buffering and transfer lifecycle. The Java connection stays alive until the
native child handle is closed. Do not run a second USB claimant alongside it.
The separate Android system Bit-perfect mode does not use this backend.

- Upstream: https://github.com/cwuom/NeriPlayer
- Pin: `a739a8c97f958e9fb6c473b4031fafbd14c4222c`
- Native snapshot: `vendor/neriplayer/modules/native/src/main/cpp/` (USB, the
  USB host tests, shared native compiler options, and the bundled libusb).
- libusb snapshot: the above tree's `third_party/libusb/`; its version headers
  declare 1.0.30 / nano 12037. Do not replace the snapshot implicitly with a
  system dependency or an unrelated checkout of upstream libusb.
- Upstream Kotlin/native interface and selectively ported USB-only state and
  format/recovery code are identified by their original package or source
  notice. The Android host-specific adaptation is maintained here.
- See [third-party notices](../THIRD_PARTY_NOTICES.md) for component licenses.

## Import or update

Keep the known-working branch and its release artifacts untouched. Start a
new local branch, clone upstream, inspect the USB diff including JNI symbol
changes and read its licensing notices. Change the explicit pin in
`vendor/sync-neriplayer-usb.sh` and run that script against the upstream
checkout. Refresh the selected Kotlin/JNI code with
`python tools/sync_neri_kotlin.py /path/to/NeriPlayer` and repeat with
`--check` to check the working copy without rewriting it. Sync source and test
paths together; review both added and removed files. Do not regenerate a safety patch merely to hide a conflict. Recheck all
locations that change hardware mute or volume on open, rearm and close, and
the exact-rate decision before accepting an update. Update the pin and license
inventory here and in `THIRD_PARTY_NOTICES.md`. Diff the imported files against
the pinned Git tree so every divergence has a documented reason.

## Rebuild and relink

Use JDK 21, Android SDK platform 37.0 and build-tools 37.0.0, Android NDK r28c
(or the recorded revision for the exact binary), CMake and Ninja. The plugin
build uses the pinned dependency coordinates in `build-dependencies.json`,
with the matching Kotlin and Compose compiler plugins, and the checked-in
AM++ SDK v2 compile-only JAR.

```sh
python build.py --sdk "<sdk>" --ndk "<ndk>" \
  --gradle-cache "<maven-cache>" --jdk-bin "<jdk-bin>" --output-dir out
```

The Android build uses API 26 and produces arm64-v8a and armeabi-v7a native
libraries. The native entry builds an upstream core and Android objects against
the vendored libusb target. The Kotlin/Java phase builds the plugin DEX and
the final archive. If the exact source matches the version provided with a
binary, a recipient can modify or replace the LGPL libusb sources in the
vendored directory, delete the two generated `build/native/<abi>/cmake` trees,
and repeat the build to relink both native libraries. A replacement must
preserve the interfaces consumed by NeriPlayer and compile with the target
Android API/ABI. Leave the library name, JNI interface and per-ABI archive
paths unchanged. A supplied replacement static archive can also be
linked directly using the `AUDIO_ENHANCER_LIBUSB_ARCHIVE` CMake option. See
[the native import README](../vendor/NERIPLAYER-USB.md) for relinking commands
and the [Native safety patch](../vendor/neriplayer-ampp-safety.patch) for the
exact upstream changes. Do not run the upstream sync script after making a local
libusb change because it can overwrite it.

For any binary distribution, accompany the exact package with the complete
corresponding source or the applicable compliant source-delivery mechanism.
This includes the natively linked libusb snapshot, exact plugin source and
dependency revisions, local patches, licenses and NOTICE, build and install
instructions, and the materials needed to modify libusb and relink. Record
the binary and source SHA-256 values together. A link to unmodified upstream
or a diff alone is not the matching source deliverable. Preserve the
recipient's ability to modify and relink the combined work and debug those
changes. Review the licenses of the actual delivered artifacts, not unrelated
parts of the upstream player.

## Background playback and diagnostics

AE reserves the NeriPlayer background ring (1,500 ms by default) when it opens
a DAC. The foreground target follows the existing setting (250 ms by default).
With no visible activity or with the display off, the target becomes 750 ms.
A background underrun raises it to 1,500 ms for that stream. Returning to
the foreground lets excess PCM play out normally. These are limits on the
ring, separate from packets already submitted to USB. They do not predict
the actual latency of a device.

When the confirmed head catches up with all accepted frames and the driver
keeps reporting new underruns, AE reports `USB waiting for PCM`. It can pause
an empty transport and prime it from the next write. A stalled head with
outstanding frames instead gets one same-handle retry after three seconds,
subject to queue accounting, permission and volume checks. Native terminal
errors still follow the driver's recovery policy. A mismatched queue stops
the stream. Neither recovery path forwards unconsumed data to Android.

For lag reports, compare the same offline track and DAC with the screen
on, with another app in front and with the screen off. Record AE's
`USB PCM target`, `USB waiting for PCM`, `USB PCM resumed` and
`USB stalled` events alongside playback position, host UI frame times
and the driver's `NeriUsbExclusive` events. Compare debugging disabled,
enabled with no client, and active wireless logging separately. Keep the
app, audio format, device temperature and power settings comparable.

## Device verification still required

Run the upstream host suite with `python tests/neri/run.py --lab` (JDK's
`jps` on PATH for the upstream shell self-tests). See
[test coverage](../tests/USB-PORT-COVERAGE.md). Run the Android build above and
`python tests/run.py` with the same SDK, JDK and Maven cache plus the exact
`--plugin-zip` and available `--ampp-apk` arguments. A host test, two real AM++ package ABI checks, or a packaged native
library do not verify that a specific DAC plays correctly. Identify each USB
device by VID/PID and firmware; two boards with the same chip name can expose
different audio formats.

1. **Safe start**: disconnect headphones and mute or disconnect the downstream
   amplifier before the first run. Check USB authorization success and denial,
   status with no DAC, mute/low volume on first play, retuning and detach, and
   that closing the session restores the previous state where the DAC allows.
   Never diagnose a bad route by repeatedly listening to noise.
2. **Exact rates**: use deterministic local stereo PCM and exercise 44.1, 48,
   88.2, 96, 176.4 and 192 kHz in 16-bit, 24-bit packed, 24-in-32, 32-bit and
   Float where supported. Compare metadata separately from audible output and
   check the documented exact/unsupported/fallback status. Exercise
   44.1 → 176.4 → 192 → 48 → 96 → 44.1 kHz with no hidden resampling.
3. **Transport and timing**: compare short writes, starvation, detach and
   recovery, seek, pause, rapid track changes, tails, next-track preload,
   AutoMix, focus loss, lock screen and 30-minute playback. Verify exact frame
   progress rather than equating submitted bytes with heard audio.
4. **Isolation**: check default off, normal system routing, system Bit-perfect,
   Sing, supported Dolby behavior, quality menus, notifications and settings.
   Test on both claimed AM++ host versions and at least one physical UAC1 and
   one UAC2 DAC. Require a separate result for the reported CX31993 fault.
5. **Resource use**: compare process native/Java heap, worker and FD counts, CPU,
   thermal state and latency before/after 30 minutes and after disabling.
   Report unknowns rather than estimating them from build size.
