# USB backend migration: test boundaries

The pre-port driver and its protocol fixtures remain recoverable from the Git
baseline. They are not compiled against the new backend. Keep the following
checks when updating the NeriPlayer snapshot:

| Concern | Current tests |
|---|---|
| System mixer output, conversion, existing menu/hook behavior, verified Android-volume mapping, settings, prebuffer isolation | `python tests/run.py` → `UsbOutputChecks` and the unchanged related suites |
| USB descriptor topology, alternate selection, format/clock controls, packet framing and recovery | Imported NeriPlayer C++ tests and deterministic format/timing tests via `python tests/neri/run.py` |
| Host-side strict PCM negotiation, rejection of malformed/coherency-conflicting runtime telemetry, closing an I/O gate while writers are in flight | `NeriPolicyChecks` |
| DAC rate diagnostic scope: per-clock range exclusion, UAC1 descriptor evidence, ambiguous control failures, candidate retries and per-track reset | `NeriPolicyChecks` with synthetic native error strings |
| Renderer short writes, bounded backpressure, Java intake accounting vs playback progress, pause/flush/release generation semantics, first-write gain order and fail-silent transition | `tests/neri_session/NeriSessionChecks.java`, using a fake JNI implementation only on the isolated suite classpath |
| Foreground and background PCM limits, competing writers and USB service calls, automatic starvation recovery, bounded stall recovery and rejection of missing replay frames | `tests/usb_handoff/UsbHandoffChecks.java` exercises the serial control lane and advances monitoring deadlines against a simulated DAC |
| SDK v2 plugin ZIP, both ABIs, 16 KiB ELF alignment, exported JNI entry points, DEX descriptors and bundled licenses | `python tests/run.py --plugin-zip <test-build.zip>` (pass a new build explicitly) |

Only Android hardware tests exercise USB authorization, physical endpoints,
timing feedback, Feature Unit handling/readback with real device firmware, and
analog or acoustic output. A fake-JNI call order test does not prove DAC mute
behavior or speaker safety. Never infer bit-perfect delivery or DAC compatibility
from successful ZIP inspection or host-only test results.
