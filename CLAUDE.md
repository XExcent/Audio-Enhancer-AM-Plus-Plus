# CLAUDE.md — AudioEnhancer Agent Instructions

@AGENTS.md

## Quick Non-Negotiable Checklist for Claude Code

1. **Read `AGENTS.md` and `docs/ARCHITECTURE.md` before editing code.**
2. **No new files in flat `src/com/excent/audioenhancer/`**: place all new/extracted classes under `core/`, `host/`, `coordinator/`, `usb/`, `selection/`, `sing/`, or `ui/`, with zero horizontal imports across `usb`, `selection`, `sing`, and `ui`.
3. **Never inflate ratcheted God classes or bump `tests/arch_baseline.json`**: do not add new mutable boolean flags or lines past the ratchet ceilings on `UsbAudioDeviceController`, `UsbExclusiveOutput`, `StreamSelection`, `PlaybackSession`, `HostResolver`, `SingPipelineHooks`, or `PlayerBadgeBinder`. Extract focused `<300`-line pure components instead, then run `python tests/arch_checks.py --tighten`.
4. **Pure state machines + randomized invariant fuzzing**: keep `*StateMachine`, `*Reducer`, `*Arbitrator`, `*Policy`, `coordinator/**`, and `**/model/**` 100% free of `AudioTrack`/`Handler`/`View`/`Thread`/reflection bytecode references, and verify stateful changes with ≥2,000 random event permutations via `tests/InvariantFuzzRunner.java`.
5. **Run `python tests/arch_checks.py` and `tests/run.py` before finishing.**
