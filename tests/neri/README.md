# NeriPlayer USB host checks

Run from this plugin repository with a C++17 GCC or Clang toolchain and Python 3:

```sh
python3 tests/neri/run.py
python3 tests/neri/run.py --sanitizers
# Optional: put jps (a JDK tool) on PATH, then also verify the upstream lab shell harness.
python3 tests/neri/run.py --lab
```

The default source is `vendor/neriplayer`, using the same layout and source
lists as the Android build. `--src <NeriPlayer checkout>` runs against a separate
pristine checkout. The runner honors CXX and AR, uses temporary build output,
and requires assertions even on optimized builds. It rejects a changed source
or test count until that pinned upstream release is reviewed rather than silently
dropping any test. The host-only C++ library links the extra five source files
specified by upstream's host CMake target; this does not verify production Android
linking or JNI.

In addition to upstream's 33 C++ programs, the matrix proves deterministic sample
serialization for stereo samples at 44.1/48/88.2/96/176.4/192 kHz: signed
16-bit, packed 24-bit, signed 32-bit, 24-in-32 (including widening packed samples
into left-aligned subslots), and exact dyadic float samples converted to signed
32-bit. The float test establishes correct conversion for those values, not
universal preservation of floating-point data. The data path includes partial
frame rejection, full-ring short writes, zero-return retry, short reads, zero
padding, refill, and mute across pipeline reconfiguration.

The virtual scheduler steps 60 seconds per rate in the order 44.1 → 176.4 → 192
→ 48 → 96 → 44.1 kHz. It verifies Q32 phase, 176.4 kHz fractional pacing,
endpoint capacity rejection without phase loss, and short/failed completion
accounting. The upstream clock-graph, estimator, feedback replay, explicit
feedback and recovery tests provide separate control-plane and feedback checks.
These synthetic checks don't simulate an Android AudioTrack lifecycle, reproduce
specific DAC feedback or kernel scheduling, claim a USB interface, measure
analog volume/output, or prove any fixed DAC's hardware support. Physical test
results must be recorded separately.
