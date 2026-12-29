---
description: Mandatory architectural rules, module boundaries, state-machine invariants, and verification gates for AudioEnhancer (com.excent.audioenhancer).
---

# AGENTS.md — AudioEnhancer Mandatory Architectural Guardrails

Every agent working in this repository MUST follow these rules. They are mechanically enforced at both source and JVM bytecode (`.class` constant-pool) levels by `tests/arch_checks.py` (executed automatically inside `tests/run.py` and `.githooks/pre-commit`). **Any violation fails the test suite.**

For detailed rationale, dependency matrices, and 1.6.5–1.6.10 post-mortems, read [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

---

## 1. Module Topology & Dependency Walls (Zero Flat-Package Dumping)

1. **Root Package Is Frozen (`src/com/excent/audioenhancer/`)**:
   - The 72 legacy files directly in `src/com/excent/audioenhancer/` are a **frozen migration zone**.
   - **NEVER create new `.java` or `.kt` files directly in `src/com/excent/audioenhancer/`.**
   - Every new class or extracted component MUST live inside one of the 7 domain subpackages:
     - `com.excent.audioenhancer.core` — Pure value types & small utilities (zero feature, UI, audio, or reflection imports).
     - `com.excent.audioenhancer.host` — **Host Anti-Corruption Layer (ACL)**: the ONLY package allowed to add Apple Music / ExoPlayer obfuscated reflection (`Class.forName`, `java.lang.reflect.*`) or raw host member bindings.
     - `com.excent.audioenhancer.coordinator` — Top-level immutable `Facts` snapshots & pure level-triggered policy reducers.
     - `com.excent.audioenhancer.usb` — USB attachment/port proofs, route/lease authority, session close barriers, and volume safety state machines.
     - `com.excent.audioenhancer.selection` — Stream selection state machines & host reload executors.
     - `com.excent.audioenhancer.sing` — Vocal separation DSP/inference engines, audio pipeline proxies, and model catalog.
     - `com.excent.audioenhancer.ui` — Compose UI (`menu`, `settings`) and single-owner host chrome arbitration (`ui.chrome`).

2. **Strict One-Way Subpackage DAG (Bytecode-Enforced)**:
   - Peer feature subpackages (`usb`, `selection`, `sing`, `ui`) **MUST NEVER reference each other** (neither via Java imports nor Kotlin `internal` calls).
   - `core` depends on no other subpackage; `host` depends only on `core`; feature subpackages may depend on `core` and `host` contracts; cross-feature orchestration happens ONLY via `coordinator` (and legacy `QualityPlugin` during migration).
   - R8 builds with `-allowaccessmodification -repackageclasses 'c'`, so subpackages and clean interfaces have **zero DEX size or runtime overhead**.

---

## 2. Anti-God-Class & Downward-Only Debt Ratchet (`tests/arch_baseline.json`)

1. **Hard Ceilings on New Classes & Files**:
   - Domain / logic source files: **≤ 500 lines**.
   - Compose declarative UI screen files (`*Page.kt`, `*Screen.kt`, `*PopupContent.kt`, `*Components.kt`): **≤ 650 lines**.
   - Compiled `.class` mutable instance fields (non-`static`, non-`final`): **≤ 10 per class**.
   - Compiled `.class` mutable `static` fields (non-`final` `static`): **0** (no global mutable singletons or cross-module static flags).

2. **Strict No-Growth Ratchet on Legacy God Classes**:
   - Oversized legacy files (`StreamSelection.java`, `UsbAudioDeviceController.java`, `UsbExclusiveOutput.java`, `PlaybackSession.java`, `HostResolver.java`, `SingPipelineHooks.kt`, `PlayerBadgeBinder.kt`, etc.) are locked in `tests/arch_baseline.json` at their current line counts, mutable field counts, and reflection counts.
   - **NEVER fix a bug by appending another `volatile boolean` flag or +50 lines of `if` branches into a ratcheted legacy class.**
   - **FORBIDDEN — DO NOT TAMPER WITH THE RATCHET**: Never raise any numeric ceiling or add new legacy exemptions in `tests/arch_baseline.json` without explicit user approval in chat. `tests/arch_checks.py` compares `tests/arch_baseline.json` against `git HEAD` and hard-fails if any debt limit increases.
   - **Required Surgical Pattern**: Extract the sub-problem into a focused class (`< 300` lines) inside the proper subpackage, delegate to it from the legacy class so the legacy class shrinks, and run `python tests/arch_checks.py --tighten` to lock in the reduction.

---

## 3. State-Machine & Concurrency Design Mandates

1. **Level-Triggered Pure Reducers Over Edge-Triggered Callback Ping-Pong**:
   - **BANNED**: Imperative cross-module callback chains passing historical diff flags (`previouslySystem`, `wasDolby`, `externalChange`, `lostGuard`) where swapping async event arrival order produces divergent state.
   - **REQUIRED**: Aggregate current observations into immutable **Facts** (`Settings`, `UsbFact`, `SpatialFact`, `TrackFact`, `SingFact`) and compute effective policy/UI output via a deterministic pure function (`Reducer` / `Arbitrator`). Identical current facts MUST produce identical outputs regardless of event order.

2. **Receipt-Based Resource Ownership & Lease-Set Shared Controls**:
   - **BANNED**: Inferring DAC/port/buffer ownership via product display names, routing query call counts, `ByteBuffer` content equality (`equals`), or arbitrary timeout releases.
   - **REQUIRED (Audio/USB)**: Hold route protection until verified platform `AudioTrack` release receipts, native close receipts, or explicit host track rebuild boundaries arrive.
   - **REQUIRED (Shared Host UI & Timers)**: Any shared host slot (player quality/karaoke badge slot, lyrics auto-hide fade timer) MUST have a **single Arbitrator** evaluating a total priority order (e.g. `SING_GLOW > SING_DIM > SE_ATMOS > EXTENDED_BADGE > NATIVE`) and a reference-counted lease set (`Set<HoldToken>`) rather than independent boolean toggles.

3. **Bytecode-Pure Domain Models**:
   - Any class in `coordinator/**`, `**/model/**`, or ending with `StateMachine`, `Reducer`, `Arbitrator`, or `Policy` (outside frozen legacy entries) MUST have **zero bytecode references** to `android.view.*`, `android.widget.*`, `android.media.AudioTrack`, `android.media.AudioManager`, `android.hardware.usb.*`, `android.os.Handler`, `android.os.Looper`, `java.lang.Thread`, `java.util.concurrent.Executor*`, or `java.lang.reflect.*`.
   - Pass timestamps (`nowMs`/`nowNs`) and observations in as arguments; return immutable decisions/effects for a thin outer adapter to execute.

---

## 4. Verification & Randomized Invariant Fuzzing Mandate

1. **No Whack-a-Mole Single-Path Tests Alone**:
   - Whenever adding or modifying stateful transitions (USB routing/handoff/volume, stream selection, SpatialEnhancer coordination, or UI slot/timer arbitration), you MUST include **seeded randomized action-sequence invariant tests** using `tests/InvariantFuzzRunner.java` (≥ 2,000 random interleavings), asserting:
     - **Safety Invariants** (e.g., `0` bytes leaked to non-target audio routes while guarded; drain gain is monotonically non-increasing `gain(t+1) <= gain(t)`).
     - **Liveness / No-Deadlock Invariants** (e.g., from any reachable state, settling into detached/rebuilt terminal facts converges to a playable or cleanly released state within bounded steps).
     - **Order-Independence Invariants** (permuting the arrival order of independent facts yields the exact same derived state).

2. **Preserve Upstream & Safety Contracts**:
   - Do not modify upstream NeriPlayer native USB transport (`vendor/neriplayer`), Sing for Android (SFA) pre-decode/fallback behavior, SpatialEnhancer v1/v2 bridge compatibility, or USB 1/15 startup volume safety unless explicitly requested.
   - Never claim "real-device verified" from JVM simulation or static APK contract checks alone; state clearly what was verified in JVM/static checks vs. physical device/DAC testing.

3. **Mandatory Gate Execution Before Completion**:
   - Always run the architecture check and full verification suite before finishing code changes:
     ```powershell
     python tests/arch_checks.py
     python tests/run.py --sdk <ANDROID_SDK> --gradle-cache <GRADLE_CACHE>
     ```
     *(Note: `tests/run.py` automatically invokes `tests/arch_checks.py` against both `src/` and compiled `.class` bytecode.)*
