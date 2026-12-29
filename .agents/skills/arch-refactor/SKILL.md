---
name: arch-refactor
description: Surgical refactoring workflow for extracting pure state machines from legacy AudioEnhancer God classes and tightening tests/arch_baseline.json without regressions.
---

# Surgical Extraction & Ratchet Tightening Workflow

Activate this skill whenever fixing a stateful bug or refactoring one of the legacy root-package classes (`UsbAudioDeviceController`, `UsbExclusiveOutput`, `StreamSelection`, `PlaybackSession`, `HostResolver`, `SingPipelineHooks`, `PlayerBadgeBinder`, `QualityPlugin`).

## Step-by-Step Procedure

1. **Identify the Isolated State Boundary**
   - Never add another `volatile boolean` flag or inline `if` branch to a ratcheted legacy class.
   - List the exact inputs (Facts / Receipts / Timestamps) and outputs (Immutable Decision / Effects) of the sub-problem.

2. **Create a Pure Subpackage Component**
   - Place the new class under the matching domain subpackage (`src/com/excent/audioenhancer/{core,host,coordinator,usb,selection,sing,ui}/...`).
   - Keep it under **500 lines** and **≤10 mutable instance fields** (prefer immutable snapshots / pure static reducers with 0 mutable fields).
   - Pure state machines (`coordinator/**`, `**/model/**`, `*StateMachine`, `*Reducer`, `*Arbitrator`, `*Policy`) must have **zero bytecode references** to `AudioTrack`, `AudioManager`, `UsbManager`, `View`, `Toast`, `Handler`, `Looper`, `Thread`, `Executor`, or `java.lang.reflect.*`.

3. **Write Randomized Invariant Fuzz Tests First**
   - Use `com.excent.audioenhancer.InvariantFuzzRunner` in `tests/` to run ≥2,000 seeded random event sequences across arbitrary event orderings.
   - Assert **Safety** (e.g., zero leaked bytes, monotonic volume attenuation), **Liveness** (finite-step recovery from terminal facts, zero permanent deadlock), and **Permutation Invariance** (identical facts produce identical decisions regardless of event arrival order).

4. **Delegate from Legacy Class & Shrink Its Footprint**
   - Delete the old scattered boolean fields and branches from the legacy class and delegate to the new component.
   - Ensure the legacy class's line count and mutable field count decrease or stay strictly within `tests/arch_baseline.json`.

5. **Tighten the Ratchet & Run Full Verification**
   - Run `python tests/arch_checks.py --tighten` after shrinking legacy debt so future edits cannot re-inflate the legacy class.
   - Run the full verification suite (`tests/run.py`) to confirm 0 regressions across all unit, handoff, bytecode architecture, and host-contract checks.
