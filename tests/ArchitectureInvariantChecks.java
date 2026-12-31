package com.excent.audioenhancer;
import com.excent.audioenhancer.coordinator.SpatialStartReducer.*;
import com.excent.audioenhancer.coordinator.SpatialStartReducer;

import android.media.AudioFormat;
import com.excent.audioenhancer.InvariantFuzzRunner.DeterministicRng;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer.CapabilityPolicyFacts;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer.TrackPolicyFacts;
import com.excent.audioenhancer.ui.chrome.LyricsHoldArbitrator;
import com.excent.audioenhancer.ui.chrome.LyricsHoldArbitrator.HoldSlot;
import com.excent.audioenhancer.ui.chrome.LyricsHoldArbitrator.TimerEffect;
import com.excent.audioenhancer.ui.chrome.PlayerChromeArbitrator;
import com.excent.audioenhancer.ui.chrome.PlayerChromeArbitrator.QualityBadgeMode;
import com.excent.audioenhancer.ui.chrome.PlayerChromeArbitrator.QualityTier;
import com.excent.audioenhancer.ui.chrome.PlayerChromeArbitrator.WaveMotionStateMachine;
import com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine;
import com.excent.audioenhancer.ui.chrome.SingMicStateMachine;
import com.excent.audioenhancer.ui.chrome.PlayerChromeArbitrator.WaveMotionStateMachine;
import com.excent.audioenhancer.usb.model.UsbAttachmentPortStateMachine;
import com.excent.audioenhancer.usb.model.UsbAttachmentPortStateMachine.Port;
import com.excent.audioenhancer.usb.model.UsbPcmTrackGuardStateMachine;
import com.excent.audioenhancer.usb.model.UsbPcmTrackGuardStateMachine.Write;
import com.excent.audioenhancer.usb.model.UsbCloseBarrierStateMachine;
import com.excent.audioenhancer.usb.model.UsbCloseBarrierStateMachine.Action;
import com.excent.audioenhancer.usb.model.UsbSignalPathPolicy;
import com.excent.audioenhancer.usb.model.UsbSignalPathPolicy.InputFacts;
import com.excent.audioenhancer.usb.model.UsbSignalPathPolicy.SignalPathSnapshot;
import com.excent.audioenhancer.usb.model.UsbSignalPathPolicy.Stage;
import com.excent.audioenhancer.usb.model.UsbTrackRecoveryStateMachine;
import com.excent.audioenhancer.usb.model.UsbTransportHealthStateMachine;
import com.excent.audioenhancer.usb.model.UsbTransportHealthStateMachine.Decision;
import com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine;
import com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.Level;
import com.excent.audioenhancer.selection.model.HostReloadWatchdogStateMachine;
import com.excent.audioenhancer.selection.model.SpatialTakeoverStateMachine;
import com.excent.audioenhancer.selection.model.SelectionOverrideStateMachine;
import com.excent.audioenhancer.selection.model.SelectionOverrideStateMachine.ReloadStage;
import com.excent.audioenhancer.sing.model.SingFadeGateStateMachine;
import com.excent.audioenhancer.sing.model.SingProcessorFallbackStateMachine;
import com.excent.audioenhancer.sing.model.SingSessionStateMachine;
import com.excent.audioenhancer.selection.model.PolicyReconciliationStateMachine;
import com.excent.audioenhancer.ui.chrome.SingBadgeAvoidanceStateMachine;
import com.excent.audioenhancer.sing.model.SingClockOffsetPolicy;
import com.excent.audioenhancer.ui.model.MenuMaterialStatePolicy;
import com.excent.audioenhancer.usb.model.UsbRoutePhaseStateMachine;
import com.excent.audioenhancer.usb.model.UsbRouteTicketStateMachine;
import com.excent.audioenhancer.usb.model.UsbRouteTicketStateMachine.Kind;
import com.excent.audioenhancer.usb.model.UsbMixerConversionStateMachine;
import com.excent.audioenhancer.usb.UsbDacVolumeCoordinator;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RememberedVolume;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RestoreDecision;
import com.excent.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine;
import com.excent.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine.CommitPlan;
import com.excent.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine.LoadStatus;
import com.excent.audioenhancer.usb.model.UsbAbsoluteVolumeStateMachine;
import com.excent.audioenhancer.usb.model.UsbAbsoluteVolumeStateMachine.Evaluation;
import com.excent.audioenhancer.usb.model.UsbAbsoluteVolumeStateMachine.Snapshot;
import com.excent.audioenhancer.usb.model.UsbAbsoluteVolumeStateMachine.SystemReading;
import com.excent.audioenhancer.usb.model.UsbVolumeEchoStateMachine;
import com.excent.audioenhancer.usb.model.UsbVolumeEchoStateMachine.ObservationKind;
import com.excent.audioenhancer.core.DiagnosticRecorderStateMachine;
import com.excent.audioenhancer.usb.model.UsbVolumeRoutePolicy;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Reference randomized state-machine invariant &amp; order-independence suite powered by
 * {@link InvariantFuzzRunner}.
 *
 * <p>Demonstrates the mandatory verification pattern documented in {@code AGENTS.md} and
 * {@code docs/ARCHITECTURE.md}: assert global Safety, Liveness (no deadlock), and Fact-Order
 * Independence invariants across thousands of seeded random interleavings instead of relying
 * solely on scripted single-path regression examples.
 */
public final class ArchitectureInvariantChecks {
    private static int checks;

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        Path fuzzReport = null;
        for (int i = 0; i < args.length; i++) {
            if ("--fuzz-report".equals(args[i]) && i + 1 < args.length) {
                fuzzReport = Path.of(args[++i]);
            }
        }
        testFuzzRunnerCounterexampleShrinking();
        testSingSlotArbitrationAndMotionInvariants();
        testSingBadgeTransitionInvariants();
        testMicMotion();
        testPlaybackSessionRandomizedInvariants();
        testCrossModulePolicyAndSessionFuzz();
        testNeriPolicyNoSrcInvariants();
        testLyricsHolds();
        testChromeAndPolicy();
        testPcmGuard();
        testPorts();
        testCloseBarrier();
        testTransportHealth();
        testTrackRecovery();
        testVolumeSafety();
        testDiagnosticRecorderStateMachine();
        testIndependentUsbObservations();
        testIndependentReceipts();
        sequences("host and selection interleavings", 0xAE1536L, PeriodTrace::new);
        sequences("spatial period plans", 0xA1536L, StartTrace::new, SpatialStartReducer.class);
        sequences("spatial commands", 0x53E1L, SpatialTrace::new, SpatialTakeoverStateMachine.class);
        sequences("override tokens", 0x53E2L, OverrideTrace::new, SelectionOverrideStateMachine.class);
        sequences("reload watchdog", 0x53EAL, WatchdogTrace::new, HostReloadWatchdogStateMachine.class);
        sequences("Sing fallback", 0x53E3L, FallbackTrace::new, SingProcessorFallbackStateMachine.class);
        sequences("session publication and admission", 0x5EC0L, SessionTrace::new, SingFadeGateStateMachine.class);
        sequences("Sing fade gate", 0x53EBL, SingFadeGateTrace::new, SingFadeGateStateMachine.class);
        sequences("policy wake ownership", 0xAE172L, WakeTrace::new, PolicyReconciliationStateMachine.class);
        sequences("Sing session", 0x53E4L, SingTrace::new, SingSessionStateMachine.class);
        sequences("route phases", 0x53E5L, RouteTrace::new, UsbRoutePhaseStateMachine.class);
        sequences("route tickets", 0x53E9L, RouteTicketTrace::new, UsbRouteTicketStateMachine.class);
        sequences("mixer leases", 0x53E6L, MixerTrace::new, UsbMixerConversionStateMachine.class);
        sequences("badge avoidance", 0x53E7L, BadgeTrace::new, SingBadgeAvoidanceStateMachine.class);
        testSingClockAndMenuMaterialPolicies();
        testUsbDacVolumeMemoryInvariants();
        testUsbSignalPathPolicyInvariants();
        testUsbVolumeRoutePolicyInvariants();
        testUsbAbsoluteVolumeStateMachineInvariants();
        sequences("volume sync fault isolation", 0xDAC055L, VolumeSyncTrace::new, UsbDacVolumeSyncStateMachine.class);
        sequences("volume echo sync", 0xDAC0E0L, VolumeEchoTrace::new, UsbVolumeEchoStateMachine.class);
        sequences("volume receipts", 0xDAC048L, VolumeReceiptTrace::new);
        if (fuzzReport != null) {
            InvariantFuzzRunner.writeCoverageReport(fuzzReport);
        }
        System.out.println(checks + " architecture invariant fuzz checks passed");
    }

    // -------------------------------------------------------------------------
    // 1. Verify InvariantFuzzRunner catches & shrinks multi-step async ordering bugs
    // -------------------------------------------------------------------------
    private enum ToyUsbAction {
        WRITE_FULL,
        SHORT_WRITE,
        INVALID_PLAYING_FLUSH,
        STOP_SUCCESS,
        ROUTE_TO_SPEAKER,
        NOOP_POLL
    }

    private record ToyBuggyGuardState(
            boolean playing, int guardTrackedBytes, int realQueuedBytes, int speakerLeakedBytes) {}

    private static void testFuzzRunnerCounterexampleShrinking() {
        InvariantFuzzRunner.ModelSpec<ToyBuggyGuardState, ToyUsbAction> intentionallyBuggyModel =
                new InvariantFuzzRunner.ModelSpec<>() {
                    @Override
                    public ToyBuggyGuardState initialState(InvariantFuzzRunner.DeterministicRng rng) {
                        return new ToyBuggyGuardState(true, 0, 0, 0);
                    }

                    @Override
                    public ToyUsbAction randomAction(ToyBuggyGuardState state, InvariantFuzzRunner.DeterministicRng rng) {
                        return rng.pick(ToyUsbAction.values());
                    }

                    @Override
                    public ToyBuggyGuardState step(ToyBuggyGuardState s, ToyUsbAction action) {
                        return switch (action) {
                            case WRITE_FULL -> new ToyBuggyGuardState(s.playing, 0, 0, s.speakerLeakedBytes);
                            case SHORT_WRITE -> new ToyBuggyGuardState(
                                    s.playing, s.playing ? 256 : 0, s.playing ? 256 : 0, s.speakerLeakedBytes);
                            // Intentional bug mirroring historical review #2: clearing guard while AudioTrack is playing
                            // (Android AudioTrack.flush() is a no-op while playing, so realQueuedBytes stays non-zero!)
                            case INVALID_PLAYING_FLUSH -> new ToyBuggyGuardState(
                                    s.playing, 0, s.playing ? s.realQueuedBytes : 0, s.speakerLeakedBytes);
                            case STOP_SUCCESS -> new ToyBuggyGuardState(false, 0, 0, s.speakerLeakedBytes);
                            case ROUTE_TO_SPEAKER -> (s.guardTrackedBytes == 0 && s.realQueuedBytes > 0)
                                    ? new ToyBuggyGuardState(
                                            s.playing, 0, 0, s.speakerLeakedBytes + s.realQueuedBytes)
                                    : s;
                            case NOOP_POLL -> s;
                        };
                    }

                    @Override
                    public void checkInvariants(ToyBuggyGuardState state, List<ToyUsbAction> history) {
                        if (state.speakerLeakedBytes > 0) {
                            throw new AssertionError(
                                    "Speaker leaked " + state.speakerLeakedBytes + " unconsumed PCM bytes");
                        }
                    }
                };

        AssertionError caught = null;
        try {
            InvariantFuzzRunner.runSequences("toy-shrinker-selftest", 0x1610L, 400, 30, intentionallyBuggyModel);
        } catch (AssertionError expected) {
            caught = expected;
        }
        check(caught != null, "InvariantFuzzRunner must detect hidden multi-step ordering bug");
        String msg = caught.getMessage();
        check(
                msg.contains("-> 3 steps): [SHORT_WRITE, INVALID_PLAYING_FLUSH, ROUTE_TO_SPEAKER]"),
                "Expected minimal 3-step shrunk counterexample, got: " + msg);
    }

    // -------------------------------------------------------------------------
    // 2. SingSlotContent priority & SingSliderMotion randomized invariant fuzzing
    // -------------------------------------------------------------------------
    private enum BadgeFactEvent {
        SHOW_ON,
        SHOW_OFF,
        NATIVE_VISIBLE,
        NATIVE_HIDDEN,
        MIC_ENABLED,
        MIC_DISABLED
    }

    private record MotionStep(long frameDelta, long timeDeltaMs, boolean animationsEnabled) {}

    private record MotionModelState(
            WaveMotionStateMachine wave,
            long frames,
            long nowMs,
            long lastAdvanceMs,
            boolean everInitialized,
            boolean lastActive) {}

    private static void testSingSlotArbitrationAndMotionInvariants() {
        // 2a. Level-triggered order-independence: setting final facts in ANY permutation yields identical slot
        checks += InvariantFuzzRunner.verifyOrderIndependence(
                "sing-slot-order-independence",
                0x51A6L,
                250,
                8,
                rng -> {
                    List<BadgeFactEvent> events = new ArrayList<>();
                    events.add(rng.nextBoolean() ? BadgeFactEvent.SHOW_ON : BadgeFactEvent.SHOW_OFF);
                    events.add(rng.nextBoolean() ? BadgeFactEvent.NATIVE_VISIBLE : BadgeFactEvent.NATIVE_HIDDEN);
                    events.add(rng.nextBoolean() ? BadgeFactEvent.MIC_ENABLED : BadgeFactEvent.MIC_DISABLED);
                    return events;
                },
                events -> {
                    boolean shown = false, nativeVis = false, enabled = false;
                    for (BadgeFactEvent e : events) {
                        switch (e) {
                            case SHOW_ON -> shown = true;
                            case SHOW_OFF -> shown = false;
                            case NATIVE_VISIBLE -> nativeVis = true;
                            case NATIVE_HIDDEN -> nativeVis = false;
                            case MIC_ENABLED -> enabled = true;
                            case MIC_DISABLED -> enabled = false;
                        }
                    }
                    SingSlotContent resolved = SingSlotContent.resolve(shown, nativeVis, enabled);
                    // Priority invariant: !shown => EMPTY; nativeVisible => GLOW > DIM
                    if (!shown && resolved != SingSlotContent.EMPTY) {
                        throw new AssertionError("Hidden slot must always be EMPTY");
                    }
                    if (shown && nativeVis && resolved != SingSlotContent.GLOW) {
                        throw new AssertionError("Native glow must always preempt DIM");
                    }
                    return resolved;
                });

        // 2b. Randomized time/frame sequence invariants on SingSliderMotion
        checks += InvariantFuzzRunner.runSequences(
                "sing-slider-motion",
                0x7712L,
                2000,
                25,
                new InvariantFuzzRunner.ModelSpec<MotionModelState, MotionStep>() {
                    @Override
                    public MotionModelState initialState(InvariantFuzzRunner.DeterministicRng rng) {
                        return new MotionModelState(new WaveMotionStateMachine(), 0L, 1_000L, -1L, false, false);
                    }

                    @Override
                    public MotionStep randomAction(MotionModelState state, InvariantFuzzRunner.DeterministicRng rng) {
                        int kind = rng.nextInt(4);
                        long fDelta = switch (kind) {
                            case 0 -> 0L; // paused
                            case 1 -> rng.nextIntRange(1, 4096); // normal advance
                            case 2 -> -Math.min(state.frames, rng.nextIntRange(1, 500)); // reset/rewind
                            default -> 0L;
                        };
                        long tDelta = rng.nextIntRange(0, 500);
                        boolean anim = rng.nextInt(4) != 0;
                        return new MotionStep(fDelta, tDelta, anim);
                    }

                    @Override
                    public MotionModelState step(MotionModelState s, MotionStep a) {
                        long nextFrames = Math.max(0L, s.frames + a.frameDelta);
                        long nextNow = s.nowMs + a.timeDeltaMs;
                        long nextLastAdvance = s.lastAdvanceMs;
                        if (!s.everInitialized) {
                            nextLastAdvance = -1L;
                        } else if (nextFrames > s.frames) {
                            nextLastAdvance = nextNow;
                        } else if (nextFrames < s.frames) {
                            nextLastAdvance = -1L;
                        }
                        boolean active = s.wave.step(nextFrames, nextNow, a.animationsEnabled);
                        if (!a.animationsEnabled && active) {
                            throw new AssertionError("Wave animation must stop immediately when system animations are disabled");
                        }
                        if (nextLastAdvance < 0 && active) {
                            throw new AssertionError("Motion cannot activate before a positive frame advance or after rewind");
                        }
                        if (nextLastAdvance >= 0 && nextNow - nextLastAdvance > 320L && active) {
                            throw new AssertionError("Motion must quiesce >320ms after separated frames stop advancing");
                        }
                        if (active != (a.animationsEnabled && nextLastAdvance >= 0
                                && nextNow - nextLastAdvance <= 320)) {
                            throw new AssertionError("Wave progress window mismatch");
                        }
                        return new MotionModelState(s.wave, nextFrames, nextNow, nextLastAdvance, true, active);
                    }

                    @Override
                    public void checkInvariants(MotionModelState state, List<MotionStep> history) {}

                    @Override
                    public void checkLiveness(MotionModelState finalState, List<MotionStep> history) {
                        // Liveness/quiescence: after 400ms of zero frame progress, wave MUST rest
                        if (finalState.wave.step(finalState.frames, finalState.nowMs + 321, true)) {
                            throw new AssertionError("WaveMotionStateMachine failed quiescence liveness after pause");
                        }
                    }
                }, PlayerChromeArbitrator.class);
    }

    // -------------------------------------------------------------------------
    // 3. PlaybackSession randomized multi-step safety & liveness invariant fuzzing
    // -------------------------------------------------------------------------
    private enum SessionAction {
        COMPLETE_SONG_SELECTION,
        MANUAL_SWITCH_HI_RES,
        MANUAL_SWITCH_ATMOS,
        RESTORE_NATIVE,
        STALE_SESSION_MANUAL_ATTEMPT,
        ENABLE_SING_STEREO,
        DISABLE_SING_STEREO,
        EXPIRE_RELOAD,
        TOGGLE_HOST_SWITCHABLE,
        USB_NATIVE_PATH_OFF,
        DISABLE_MODULE_AND_REENABLE
    }

    private static final class SessionHarness {
        final PlaybackSession session = new PlaybackSession();
        long highestSessionIdSeen = 0L;
        long highestRevisionSeen = 0L;
        long nextQueueId = 100L;
        long nextWindowSeq = 1L;
        PlaybackSession.ReloadRequest lastReload;

        SessionHarness() {
            session.setConfiguration(true, true, true);
            session.setHostSwitchAvailability(true, null);
        }
    }

    private static void testPlaybackSessionRandomizedInvariants() {
        PlaybackSession.FormatInfo high =
                new PlaybackSession.FormatInfo(Mode.HIGH, "audio/mp4a-latm", "mp4a.40.2", 44100, 16, 256000, 2);
        PlaybackSession.FormatInfo lossless =
                new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 0, 2);
        PlaybackSession.FormatInfo hiRes =
                new PlaybackSession.FormatInfo(Mode.HI_RES, "audio/alac", "alac", 96000, 24, 0, 2);
        PlaybackSession.FormatInfo atmos =
                new PlaybackSession.FormatInfo(Mode.ATMOS, "audio/eac3-joc", "ec+3", 48000, 16, 768000, 6);
        List<Mode> allModes = List.of(Mode.HIGH, Mode.LOSSLESS, Mode.HI_RES, Mode.ATMOS);
        Map<Mode, PlaybackSession.FormatInfo> allFormats = new EnumMap<>(Mode.class);
        allFormats.put(Mode.HIGH, high);
        allFormats.put(Mode.LOSSLESS, lossless);
        allFormats.put(Mode.HI_RES, hiRes);
        allFormats.put(Mode.ATMOS, atmos);
        Settings.Route autoStereoFirst = Settings.defaults().effective(Settings.Scene.WIFI);

        checks += InvariantFuzzRunner.runSequences(
                "playback-session-invariants",
                0xA11D10L,
                350,
                24,
                new InvariantFuzzRunner.ModelSpec<SessionHarness, SessionAction>() {
                    @Override
                    public SessionHarness initialState(InvariantFuzzRunner.DeterministicRng rng) {
                        return new SessionHarness();
                    }

                    @Override
                    public SessionAction randomAction(SessionHarness state, InvariantFuzzRunner.DeterministicRng rng) {
                        return rng.pick(SessionAction.values());
                    }

                    @Override
                    public SessionHarness step(SessionHarness h, SessionAction action) {
                        PlaybackSession.Snapshot before = h.session.snapshot();
                        switch (action) {
                            case COMPLETE_SONG_SELECTION -> {
                                long qid = ++h.nextQueueId;
                                long win = ++h.nextWindowSeq;
                                PlaybackSession.Item item =
                                        new PlaybackSession.Item(qid, String.valueOf(qid), "Song-" + qid, "Artist", 1, 0, false);
                                PlaybackSession.SelectionPlan plan = h.session.planSelection(item, qid, win);
                                PlaybackSession.FormatInfo picked = plan.excludeAtmos ? lossless : atmos;
                                Mode pickedMode = plan.excludeAtmos ? Mode.LOSSLESS : Mode.ATMOS;
                                h.session.onSelectionCompleted(
                                        plan,
                                        item,
                                        qid,
                                        win,
                                        allModes,
                                        allFormats,
                                        PlaybackSession.ControlMode.AUTOMATIC,
                                        true,
                                        pickedMode,
                                        picked,
                                        "fuzz-select");
                                h.session.onPlaybackPositionEvent(qid, item, 0, false);
                                h.session.onAudioInputFormatChanged(qid, picked);
                            }
                            case MANUAL_SWITCH_HI_RES -> {
                                h.lastReload = h.session.requestManualMode(before.sessionId, Mode.HI_RES);
                            }
                            case MANUAL_SWITCH_ATMOS -> {
                                if (!before.singStereoOnly) {
                                    h.lastReload = h.session.requestManualMode(before.sessionId, Mode.ATMOS);
                                }
                            }
                            case RESTORE_NATIVE -> {
                                h.lastReload = h.session.requestRestoreNative(before.sessionId);
                            }
                            case STALE_SESSION_MANUAL_ATTEMPT -> {
                                long staleId = before.sessionId <= 0 ? 999_999L : before.sessionId - 1;
                                if (staleId <= 0) staleId = before.sessionId + 500L;
                                PlaybackSession.Snapshot snapBeforeStale = h.session.snapshot();
                                PlaybackSession.ReloadRequest rejected =
                                        h.session.requestManualMode(staleId, Mode.LOSSLESS);
                                if (rejected.result.status != PlaybackSession.SwitchResult.Status.STALE_SESSION) {
                                    throw new AssertionError("Stale session token must be rejected with STALE_SESSION");
                                }
                                PlaybackSession.Snapshot snapAfterStale = h.session.snapshot();
                                if (snapAfterStale.revision != snapBeforeStale.revision
                                        || snapAfterStale.manualMode != snapBeforeStale.manualMode) {
                                    throw new AssertionError("Rejected STALE_SESSION request mutated PlaybackSession state");
                                }
                            }
                            case ENABLE_SING_STEREO -> {
                                h.lastReload = h.session.requestSingStereoMode(true, autoStereoFirst);
                            }
                            case DISABLE_SING_STEREO -> {
                                h.lastReload = h.session.requestSingStereoMode(false, autoStereoFirst);
                            }
                            case EXPIRE_RELOAD -> {
                                if (h.lastReload != null) {
                                    h.session.expireHostReload(h.lastReload);
                                }
                            }
                            case TOGGLE_HOST_SWITCHABLE -> {
                                h.session.setHostSwitchAvailability(!before.switchable, "fuzz-unavailable");
                            }
                            case USB_NATIVE_PATH_OFF -> {
                                PlaybackSession.ReloadRequest usbReq =
                                        h.session.requestUsbReselection(before.sessionId, false);
                                if (usbReq != null) h.lastReload = usbReq;
                            }
                            case DISABLE_MODULE_AND_REENABLE -> {
                                h.session.setConfiguration(false, false, false);
                                PlaybackSession.Snapshot off = h.session.snapshot();
                                if (off.hasItem() || off.singStereoOnly || off.switching || off.manualMode != null) {
                                    throw new AssertionError("Disabling PlaybackSession leaked residual session/override state");
                                }
                                h.highestSessionIdSeen = Math.max(h.highestSessionIdSeen, off.sessionId);
                                h.highestRevisionSeen = Math.max(h.highestRevisionSeen, off.revision);
                                h.session.setConfiguration(true, true, true);
                                h.session.setHostSwitchAvailability(true, null);
                            }
                        }
                        return h;
                    }

                    @Override
                    public void checkInvariants(SessionHarness h, List<SessionAction> history) {
                        PlaybackSession.Snapshot snap = h.session.snapshot();
                        // Invariant 1: Revision is strictly non-decreasing
                        if (snap.revision < h.highestRevisionSeen) {
                            throw new AssertionError(
                                    "Snapshot revision regressed: " + snap.revision + " < " + h.highestRevisionSeen);
                        }
                        h.highestRevisionSeen = snap.revision;

                        // Invariant 2: Active sessionId never reuses an older positive token
                        if (snap.sessionId > 0) {
                            if (snap.sessionId < h.highestSessionIdSeen) {
                                throw new AssertionError(
                                        "Active sessionId regressed: " + snap.sessionId + " < " + h.highestSessionIdSeen);
                            }
                            h.highestSessionIdSeen = snap.sessionId;
                        }

                        // Invariant 3: Sing stereo guard MUST forbid Atmos in any new preloaded SelectionPlan
                        if (snap.singStereoOnly && snap.hasItem()) {
                            PlaybackSession.Item probeItem = new PlaybackSession.Item(999999L, "999999", "P", "A", 1, 0, false);
                            PlaybackSession.SelectionPlan plan = h.session.planSelection(probeItem, 999999L, 999999L);
                            if (!plan.excludeAtmos) {
                                throw new AssertionError("SelectionPlan failed to exclude Atmos while singStereoOnly=true");
                            }
                        }
                    }

                    @Override
                    public void checkLiveness(SessionHarness h, List<SessionAction> history) {
                        // Liveness invariant: expiring any pending reload, turning off temporary Sing stereo guard,
                        // and completing a fresh song selection MUST always converge out of 'switching' into a
                        // clean, interactive-switchable playable state without residual lockouts.
                        if (h.lastReload != null) {
                            h.session.expireHostReload(h.lastReload);
                        }
                        PlaybackSession.ReloadRequest leaveSing =
                                h.session.requestSingStereoMode(false, autoStereoFirst);
                        if (leaveSing != null && leaveSing.needsHostReload) {
                            h.session.expireHostReload(leaveSing);
                        }
                        h.session.setHostSwitchAvailability(true, null);
                        long qid = ++h.nextQueueId;
                        long win = ++h.nextWindowSeq;
                        PlaybackSession.Item item =
                                new PlaybackSession.Item(qid, String.valueOf(qid), "Terminal", "Artist", 1, 0, false);
                        PlaybackSession.SelectionPlan plan = h.session.planSelection(item, qid, win);
                        h.session.onSelectionCompleted(
                                plan,
                                item,
                                qid,
                                win,
                                allModes,
                                allFormats,
                                PlaybackSession.ControlMode.AUTOMATIC,
                                true,
                                Mode.LOSSLESS,
                                lossless,
                                "terminal-liveness");
                        h.session.onPlaybackPositionEvent(qid, item, 0, false);
                        h.session.onAudioInputFormatChanged(qid, lossless);
                        PlaybackSession.Snapshot settled = h.session.snapshot();
                        if (!settled.hasItem() || settled.switching || settled.singStereoOnly || !settled.switchable) {
                            throw new AssertionError("PlaybackSession failed liveness convergence to playable state");
                        }
                    }
                });
    }

    private enum CrossPolicyOp {
        USB_BLOCK, USB_SYSTEM_FALLBACK, USB_DETACH,
        SE_USB_ON, SE_USB_OFF,
        SING_ON, SING_OFF,
        PRELOAD_NEXT, PROMOTE_PRELOADED,
        MANUAL_STEREO, MANUAL_ATMOS,
        COMPLETE_RELOAD, RECONCILE_USB
    }

    private static final class CrossPolicyModel {
        final PlaybackSession session = new PlaybackSession();
        final PlaybackSession.FormatInfo atmos =
                new PlaybackSession.FormatInfo(Mode.ATMOS, "audio/eac3-joc", "ec-3", 48000, 0, 768000, 6);
        final PlaybackSession.FormatInfo lossless =
                new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 0, 2);
        final List<Mode> modes = List.of(Mode.ATMOS, Mode.LOSSLESS);
        final Map<Mode, PlaybackSession.FormatInfo> fmts = Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless);
        final Settings.Route route = Settings.defaults().stored(Settings.Scene.WIFI)
                .toggle(Mode.ATMOS, true).toggle(Mode.LOSSLESS, true);

        boolean usbActive = true;
        boolean usbBlockSpatial;
        boolean seUsbSpatial;
        long policyEpoch = 1L;
        long nextQueue = 100L;
        long nextWin = 10L;
        long preloadedQueue = -1L;
        PlaybackSession.Item preloadedItem;
        PlaybackSession.ReloadRequest pendingReload;

        CrossPolicyModel() {
            session.setConfiguration(true, true, true);
            session.setHostSwitchAvailability(true, null);
            PlaybackSession.Item first = new PlaybackSession.Item(100L, "100", "Init", "A", 1, 0, false);
            var p = session.planSelection(first, 100L, 1L);
            session.onSelectionCompleted(p, first, 100L, 1L, modes, fmts,
                    PlaybackSession.ControlMode.AUTOMATIC, true, Mode.ATMOS, atmos, "init");
            session.onAudioInputFormatChanged(100L, atmos);
        }

        CapabilityPolicyFacts capFacts() {
            boolean software = usbActive && seUsbSpatial;
            boolean systemFallback = usbActive && !usbBlockSpatial && !software;
            boolean defer = usbActive && !software;
            return new CapabilityPolicyFacts(true, usbActive, systemFallback, defer, software, route);
        }

        TrackPolicyFacts trackFacts(PlaybackSession.Snapshot snap) {
            boolean hasItem = snap.item != null;
            PlaybackSession.FormatInfo f = snap.actualFormat != null ? snap.actualFormat : snap.selectedFormat;
            return new TrackPolicyFacts(true, hasItem, hasItem && snap.item.isStreamingAutoEligible(),
                    snap.singStereoOnly, snap.nativeBypassed, snap.switching, false,
                    f != null && f.isDolby(), f != null, snap.manualMode, snap.availableModes, snap.isPlayingDolby());
        }

        void completePendingIfAny() {
            PlaybackSession.ReloadRequest req = pendingReload;
            if (req == null) return;
            pendingReload = null;
            if (!session.markReloadSourceReplaced(req)) return;
            PlaybackSession.Snapshot snap = session.snapshot();
            if (snap.item == null) return;
            long win = ++nextWin;
            var plan = session.planSelection(snap.item, snap.item.queueId, win, false);
            boolean allowNativeAtmos = !plan.excludeAtmos && (!usbActive || capFacts().usbSystemFallbackAllowed());
            Mode picked;
            PlaybackSession.ControlMode ctrl;
            if (plan.decision == PlaybackSession.ControlMode.MANUAL && plan.manualTarget != null) {
                picked = (plan.manualTarget == Mode.ATMOS && !allowNativeAtmos) ? Mode.LOSSLESS : plan.manualTarget;
                ctrl = (picked == plan.manualTarget) ? PlaybackSession.ControlMode.MANUAL : PlaybackSession.ControlMode.NATIVE;
            } else {
                picked = allowNativeAtmos ? Mode.ATMOS : Mode.LOSSLESS;
                ctrl = PlaybackSession.ControlMode.AUTOMATIC;
            }
            PlaybackSession.FormatInfo fmt = picked == Mode.ATMOS ? atmos : lossless;
            session.onSelectionCompleted(plan, snap.item, snap.item.queueId, win, modes, fmts,
                    ctrl, ctrl == PlaybackSession.ControlMode.AUTOMATIC,
                    ctrl == PlaybackSession.ControlMode.AUTOMATIC ? picked : null, fmt, "reload");
            session.onAudioInputFormatChanged(snap.item.queueId, fmt);
        }

        void reconcileUsb() {
            PlaybackSession.Snapshot snap = session.snapshot();
            CapabilityPolicyFacts cap = capFacts();
            var eff = PluginPolicyReducer.derive(trackFacts(snap), cap);
            if (!snap.switching && eff.usbReselectionNeeded()
                    && session.canRequestUsbReselection(snap.sessionId, cap.usbSystemFallbackAllowed(), policyEpoch)) {
                var req = session.requestUsbReselection(snap.sessionId, cap.usbSystemFallbackAllowed(), policyEpoch);
                if (req != null) pendingReload = req;
            }
        }
    }

    private static void testCrossModulePolicyAndSessionFuzz() {
        checks += InvariantFuzzRunner.runSequences(
                "cross-module-usb-se-sing-preload",
                0xC055171L,
                2400,
                32,
                new InvariantFuzzRunner.ModelSpec<CrossPolicyModel, CrossPolicyOp>() {
                    @Override public CrossPolicyModel initialState(DeterministicRng rng) { return new CrossPolicyModel(); }
                    @Override public CrossPolicyOp randomAction(CrossPolicyModel m, DeterministicRng rng) {
                        return rng.pick(CrossPolicyOp.values());
                    }
                    @Override public CrossPolicyModel step(CrossPolicyModel m, CrossPolicyOp op) {
                        PlaybackSession.Snapshot snap = m.session.snapshot();
                        switch (op) {
                            case USB_BLOCK -> { m.usbActive = true; m.usbBlockSpatial = true; m.policyEpoch++; }
                            case USB_SYSTEM_FALLBACK -> { m.usbActive = true; m.usbBlockSpatial = false; m.policyEpoch++; }
                            case USB_DETACH -> { m.usbActive = false; m.policyEpoch++; }
                            case SE_USB_ON -> { m.seUsbSpatial = true; m.policyEpoch++; }
                            case SE_USB_OFF -> { m.seUsbSpatial = false; m.policyEpoch++; }
                            case SING_ON -> {
                                var r = m.session.requestSingStereoMode(true, m.route);
                                if (r != null && r.needsHostReload) m.pendingReload = r;
                            }
                            case SING_OFF -> {
                                var r = m.session.requestSingStereoMode(false, m.route);
                                if (r != null && r.needsHostReload) m.pendingReload = r;
                            }
                            case PRELOAD_NEXT -> {
                                long qid = ++m.nextQueue;
                                long win = ++m.nextWin;
                                PlaybackSession.Item item = new PlaybackSession.Item(qid, String.valueOf(qid), "P", "A", 1, 0, false);
                                var plan = m.session.planSelection(item, qid, win, false);
                                boolean allowAtmos = !plan.excludeAtmos && (!m.usbActive || m.capFacts().usbSystemFallbackAllowed());
                                Mode picked = allowAtmos ? Mode.ATMOS : Mode.LOSSLESS;
                                m.session.onSelectionCompleted(plan, item, qid, win, m.modes, m.fmts,
                                        PlaybackSession.ControlMode.AUTOMATIC, true, picked,
                                        picked == Mode.ATMOS ? m.atmos : m.lossless, "preload");
                                m.preloadedQueue = qid;
                                m.preloadedItem = item;
                            }
                            case PROMOTE_PRELOADED -> {
                                if (m.preloadedItem != null) {
                                    m.session.onPlaybackPositionEvent(m.preloadedQueue, m.preloadedItem, 0, false);
                                    m.pendingReload = null;
                                    m.preloadedItem = null;
                                    m.reconcileUsb();
                                }
                            }
                            case MANUAL_STEREO -> {
                                var r = m.session.requestManualMode(snap.sessionId, Mode.LOSSLESS);
                                if (r != null && r.needsHostReload) m.pendingReload = r;
                            }
                            case MANUAL_ATMOS -> {
                                if (!m.usbActive || m.capFacts().usbSystemFallbackAllowed()) {
                                    var r = m.session.requestManualMode(snap.sessionId, Mode.ATMOS);
                                    if (r != null && r.needsHostReload) m.pendingReload = r;
                                }
                            }
                            case COMPLETE_RELOAD -> {
                                m.completePendingIfAny();
                                m.reconcileUsb();
                            }
                            case RECONCILE_USB -> m.reconcileUsb();
                        }
                        return m;
                    }
                    @Override public void checkInvariants(CrossPolicyModel m, List<CrossPolicyOp> history) {
                        PlaybackSession.Snapshot snap = m.session.snapshot();
                        CapabilityPolicyFacts cap = m.capFacts();
                        TrackPolicyFacts track = m.trackFacts(snap);
                        var eff = PluginPolicyReducer.derive(track, cap);
                        // Safety: Manual stereo pin must NEVER trigger automatic USB Atmos upgrade
                        if (snap.manualMode == Mode.LOSSLESS && !track.encodedDolby()) {
                            if (eff.usbReselectionNeeded()) {
                                throw new AssertionError("USB reselection tried to override manual stereo pin");
                            }
                        }
                        // Safety: bypassUsbForNativeDolby is never true when native Dolby disallowed or Sing active
                        if ((!cap.usbExclusiveActive() || !cap.usbSystemFallbackAllowed() || snap.singStereoOnly)
                                && eff.bypassUsbForNativeDolby()) {
                            throw new AssertionError("bypassUsbForNativeDolby leaked illegally");
                        }
                    }
                    @Override public void checkLiveness(CrossPolicyModel m, List<CrossPolicyOp> history) {
                        // Bounded convergence: completing in-flight reload + at most 1 USB reconciliation
                        // MUST converge to a non-switching, policy-compliant track with zero loop!
                        m.completePendingIfAny();
                        m.reconcileUsb();
                        m.completePendingIfAny();
                        PlaybackSession.Snapshot settled = m.session.snapshot();
                        CapabilityPolicyFacts cap = m.capFacts();
                        TrackPolicyFacts track = m.trackFacts(settled);
                        var eff = PluginPolicyReducer.derive(track, cap);
                        if (settled.switching) {
                            throw new AssertionError("Cross-module session stuck in switching");
                        }
                        if (cap.usbExclusiveActive() && !cap.usbSystemFallbackAllowed() && track.encodedDolby()) {
                            throw new AssertionError("Settled track still encoded Dolby under USB spatial block");
                        }
                        if (eff.usbReselectionNeeded()) {
                            throw new AssertionError("Bounded reconciliation failed to converge: " + eff);
                        }
                    }
                },
                PluginPolicyReducer.class);
    }

    // -------------------------------------------------------------------------
    // 4. NeriPolicy zero-SRC & bit-depth safety invariants across random formats
    // -------------------------------------------------------------------------
    private static void testNeriPolicyNoSrcInvariants() {
        int[] sampleRates = {0, -48000, 44100, 48000, 88200, 96000, 176400, 192000, 384000};
        int[] encodings = {
            AudioFormat.ENCODING_PCM_16BIT,
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_32BIT,
            AudioFormat.ENCODING_PCM_FLOAT,
            AudioFormat.ENCODING_AC3
        };
        InvariantFuzzRunner.DeterministicRng rng = new InvariantFuzzRunner.DeterministicRng(0xBEEFCAFE1610L);
        for (int i = 0; i < 600; i++) {
            int rate = rng.pick(new Integer[] {0, -1, 44100, 48000, 88200, 96000, 176400, 192000, 384000});
            int channels = rng.nextIntRange(0, 10);
            int enc = encodings[rng.nextInt(encodings.length)];
            int provenBits = rng.pick(new Integer[] {0, 16, 20, 24, 32});
            List<NeriPolicy.Candidate> cands = NeriPolicy.candidates(rate, channels, enc, provenBits);
            if (rate <= 0 || channels < 1 || channels > 8 || enc == AudioFormat.ENCODING_AC3) {
                check(cands.isEmpty(), "Invalid rate/channels/compressed format must yield zero USB PCM candidates");
                continue;
            }
            for (NeriPolicy.Candidate c : cands) {
                // Zero-SRC invariant: NeriPolicy MUST NEVER alter sampleRate or channelCount
                check(c.getSampleRate() == rate, "USB candidate altered sample rate (SRC violation)");
                check(c.getChannelCount() == channels, "USB candidate altered channel count");
                // No truncation invariant: integer PCM without proven padding bits must never truncate width
                if (enc == AudioFormat.ENCODING_PCM_24BIT_PACKED && provenBits == 0) {
                    check(c.getBitDepth() >= 24, "24-bit integer PCM truncated below 24-bit");
                }
                if (enc == AudioFormat.ENCODING_PCM_32BIT && provenBits == 0) {
                    check(c.getBitDepth() >= 32, "Unproven 32-bit integer PCM truncated below 32-bit");
                }
            }
        }
        // Keep compiler happy about unused array
        check(sampleRates.length == 9, "sample rate table sanity");
    }

    private static final class LyricsModel {
        final LyricsHoldArbitrator<Object> holds = new LyricsHoldArbitrator<>();
        // Equal values, distinct references. Multiple slots may also share one reference.
        final Object[] tokens = {new String("a"), new String("a"), new Object()};
        final EnumMap<HoldSlot, Object> expected = new EnumMap<>(HoldSlot.class);
        final Set<Object> watched = Collections.newSetFromMap(new IdentityHashMap<>());

        void apply(LyricsHoldArbitrator.Transition<Object> effect) {
            if (!expected.isEmpty() && effect.timerEffect() == TimerEffect.RESTART_FADE_TIMER)
                throw new AssertionError("restart during another lease");
            for (Object token : effect.unwatched())
                if (!watched.remove(token)) throw new AssertionError("unknown unwatch");
            for (Object token : effect.newlyWatched())
                if (!watched.add(token)) throw new AssertionError("duplicate watch");
        }
    }

    private record HoldAction(int operation, HoldSlot slot, int index) {}

    private static void testLyricsHolds() {
        checks += InvariantFuzzRunner.runSequences("lyrics", 0x115ACEL, 2000, 35,
                new InvariantFuzzRunner.ModelSpec<LyricsModel, HoldAction>() {
                    public LyricsModel initialState(DeterministicRng rng) { return new LyricsModel(); }

                    public HoldAction randomAction(LyricsModel m, DeterministicRng rng) {
                        return new HoldAction(rng.nextInt(7), rng.pick(HoldSlot.values()), rng.nextInt(3));
                    }

                    public LyricsModel step(LyricsModel m, HoldAction action) {
                        Object token = m.tokens[action.index()];
                        HoldSlot slot = action.slot();
                        switch (action.operation()) {
                            case 0 -> {
                                m.expected.values().removeIf(value -> value == token);
                                m.apply(m.holds.releaseToken(token));
                            }
                            case 1 -> {
                                m.expected.remove(HoldSlot.TRANSLATION_POPUP);
                                m.expected.remove(HoldSlot.SING_SLIDER_DRAG);
                                m.apply(m.holds.clearOptionalExtras());
                            }
                            case 2 -> {
                                if (m.holds.onHostTimerStarted() != (m.expected.isEmpty()
                                        ? TimerEffect.NONE : TimerEffect.PAUSE_FADE_TIMER))
                                    throw new AssertionError("host timer resumed while held");
                            }
                            case 3 -> {
                                m.expected.remove(slot);
                                var cleared = m.holds.setSlot(slot, null, true);
                                if (cleared.timerEffect() != (m.expected.isEmpty()
                                        ? TimerEffect.RESTART_FADE_TIMER : TimerEffect.PAUSE_FADE_TIMER))
                                    throw new AssertionError("explicit no-popup timer decision");
                                m.apply(cleared);
                            }
                            default -> {
                                m.expected.put(slot, token);
                                m.apply(m.holds.setSlot(slot, token, true));
                            }
                        }
                        return m;
                    }

                    public void checkInvariants(LyricsModel m, List<HoldAction> history) {
                        Set<Object> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
                        distinct.addAll(m.expected.values());
                        if (!distinct.equals(m.watched) || m.holds.isHeld() != !distinct.isEmpty())
                            throw new AssertionError("watch set does not match held tokens");
                        for (HoldSlot slot : HoldSlot.values())
                            if (m.holds.tokenFor(slot) != m.expected.get(slot))
                                throw new AssertionError("slot owner changed");
                    }

                    public void checkLiveness(LyricsModel m, List<HoldAction> history) {
                        boolean held = m.holds.isHeld();
                        m.expected.clear();
                        var release = m.holds.clearAll(true);
                        m.apply(release);
                        if (release.timerEffect() != (held ? TimerEffect.RESTART_FADE_TIMER : TimerEffect.NONE))
                            throw new AssertionError("final lease did not restart timer exactly once");
                        checkInvariants(m, history);
                    }
                },
                LyricsHoldArbitrator.class);
    }

    private record BadgeUpdate(int index, boolean value, QualityTier tier) {}

    private static void testChromeAndPolicy() {
        Map<QualityTier, QualityBadgeMode> extended = Map.of(
                QualityTier.HIGH, QualityBadgeMode.EXTENDED_HIGH_QUALITY,
                QualityTier.EFFICIENT, QualityBadgeMode.EXTENDED_STANDARD,
                QualityTier.LOSSLESS, QualityBadgeMode.PRESERVE_LOSSLESS,
                QualityTier.HI_RES, QualityBadgeMode.PRESERVE_HI_RES,
                QualityTier.ATMOS, QualityBadgeMode.EXTENDED_DOLBY);
        checks += InvariantFuzzRunner.verifyOrderIndependence("chrome", 0xC4A0L, 2000, 6,
                rng -> List.of(new BadgeUpdate(0, rng.nextBoolean(), null),
                        new BadgeUpdate(1, rng.nextBoolean(), rng.pick(QualityTier.values())),
                        new BadgeUpdate(2, rng.nextBoolean(), null),
                        new BadgeUpdate(3, rng.nextBoolean(), null)),
                updates -> {
                    boolean[] flags = new boolean[4];
                    QualityTier tier = QualityTier.NONE;
                    QualityBadgeMode actual = null;
                    for (BadgeUpdate update : updates) {
                        flags[update.index()] = update.value();
                        if (update.tier() != null) tier = update.tier();
                        actual = PlayerChromeArbitrator.resolveQualityBadgeMode(
                                flags[0], flags[1], tier, flags[2], flags[3]);
                        QualityBadgeMode expected = QualityBadgeMode.NATIVE_UNMODIFIED;
                        if (flags[0] && flags[1]) expected = extended.getOrDefault(tier, expected);
                        if (flags[3] && flags[1] && tier == QualityTier.ATMOS)
                            expected = QualityBadgeMode.EXTENDED_DOLBY;
                        if (flags[2]) expected = QualityBadgeMode.SING_AVOIDANCE;
                        if (expected != actual) throw new AssertionError("badge priority");
                    }
                    return actual;
                },
                PlayerChromeArbitrator.class);
        checks += InvariantFuzzRunner.verifyOrderIndependence("plugin-policy", 0xFACADEL, 2000, 5,
                rng -> {
                    var tiers = rng.shuffledCopy(Settings.TIERS);
                    var track = rng.nextInt(6) == 0 ? TrackPolicyFacts.empty() : new TrackPolicyFacts(
                            true, rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean(),
                            rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean(),
                            rng.nextBoolean(), rng.nextBoolean() ? rng.pick(tiers) : null,
                            tiers.subList(0, rng.nextInt(tiers.size() + 1)), rng.nextBoolean());
                    var cap = new CapabilityPolicyFacts(rng.nextBoolean(), rng.nextBoolean(),
                            rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean(),
                            new Settings.Route(rng.shuffledCopy(tiers), rng.nextInt(tiers.size() + 1)));
                    return List.<Object>of(track, cap);
                },
                updates -> {
                    var track = TrackPolicyFacts.empty();
                    var cap = new CapabilityPolicyFacts(false, false, false, false, false, null);
                    var result = PluginPolicyReducer.derive(track, cap);
                    for (Object update : updates) {
                        if (update instanceof TrackPolicyFacts item) track = item;
                        else cap = (CapabilityPolicyFacts) update;
                        result = PluginPolicyReducer.derive(track, cap);
                        if (track.singStereoOnly()) {
                            if (!PluginPolicyReducer.POLICY_SING.equals(result.spatialPolicy())
                                    || result.bypassUsbForNativeDolby()
                                    || (!track.encodedDolby() && result.usbReselectionNeeded()))
                                throw new AssertionError("Sing lost priority");
                        } else if (cap.deferSpatialForUsb()
                                && !PluginPolicyReducer.POLICY_DEFER.equals(result.spatialPolicy()))
                            throw new AssertionError("USB did not defer spatial");
                        boolean allowed = cap.usbExclusiveActive() && cap.usbSystemFallbackAllowed();
                        if (result.usbNativeDolbyAllowed() != allowed
                                || result.bypassUsbForNativeDolby() != (allowed && track.hasSnapshot()
                                    && track.hasItem() && track.encodedDolby() && !track.singStereoOnly()))
                            throw new AssertionError("native bypass mismatch");
                        for (boolean stale : new boolean[]{false, true}) {
                            for (var sing : PluginPolicyReducer.SingState.values()) {
                                var plan = PluginPolicyReducer.plan(track, cap, sing, stale);
                                String expected = track.switching() || sing == PluginPolicyReducer.SingState.TRANSITION ? "NONE"
                                        : sing == PluginPolicyReducer.SingState.ACTIVE && track.needsStereoForSing() ? "SING"
                                        : stale ? "PRELOAD" : result.usbReselectionNeeded() ? "USB" : "NONE";
                                if (!plan.correction().name().equals(expected) || !plan.policy().equals(result))
                                    throw new AssertionError("conflicting reloads");
                            }
                        }
                        if (result.usbReselectionNeeded() != PluginPolicyReducer.needsUsbReselection(track, cap))
                            throw new AssertionError("usbReselectionNeeded mismatch");
                    }
                    return result;
                },
                PluginPolicyReducer.class);
    }

    private enum PcmAction {
        FULL, SHORT, ARRAY, DUPLICATE, RETRY, FOREIGN_DIRECT, CONFLICT, STOP,
        PLAYING_FLUSH, STALE_FLUSH, PAUSED_FLUSH, WAIT
    }

    private static final class PcmModel {
        final UsbPcmTrackGuardStateMachine guard = new UsbPcmTrackGuardStateMachine(true);
        Object tail;
        boolean boundary, stopped;
        long bytes;

        void act(PcmAction action) {
            switch (action) {
                case STOP -> {
                    stopped = true;
                    guard.stop();
                }
                case WAIT -> {
                    guard.resetWait();
                    if (!guard.retryPin(1) || guard.retryPin(80_000_000L) || !guard.retryPin(80_000_001L)
                            || guard.routeExpired(1) || guard.routeExpired(3_500_000_000L)
                            || !guard.routeExpired(3_500_000_001L))
                        throw new AssertionError("retry throttle or deadline");
                }
                case PLAYING_FLUSH, STALE_FLUSH, PAUSED_FLUSH -> {
                    long before = guard.beforeFlush();
                    if (action == PcmAction.STALE_FLUSH) guard.playAttempt();
                    boolean accepted = guard.flushed(before, action != PcmAction.PLAYING_FLUSH);
                    if (accepted != (action == PcmAction.PAUSED_FLUSH))
                        throw new AssertionError("flush receipt or activity token");
                    if (accepted) {
                        tail = null;
                        stopped = boundary = false;
                        bytes = 0;
                    }
                }
                default -> write(action);
            }
        }

        void write(PcmAction action) {
            Write admission = guard.beginWrite(1);
            if (stopped) {
                if (admission != Write.DENIED) throw new AssertionError("write after stop");
                return;
            }
            if (admission != Write.OUTER || guard.isClean() || guard.beforeFlush() >= 0
                    || guard.beginWrite(1) != Write.NESTED)
                throw new AssertionError("outer write ownership");
            if (action == PcmAction.CONFLICT) {
                if (guard.beginWrite(2) != Write.CONFLICT) throw new AssertionError("two writers");
                boundary = true;
            }
            boolean retry = tail != null && (action == PcmAction.RETRY || action == PcmAction.DUPLICATE);
            Object source;
            if (retry) {
                source = action == PcmAction.DUPLICATE && tail instanceof ByteBuffer buf
                        ? buf.duplicate() : tail;
            } else if (action == PcmAction.ARRAY) source = new short[16];
            else if (action == PcmAction.FOREIGN_DIRECT) source = ByteBuffer.allocateDirect(16);
            else source = ByteBuffer.allocate(16);
            boolean partial = action == PcmAction.SHORT || action == PcmAction.ARRAY;
            int start = retry || action == PcmAction.FOREIGN_DIRECT ? 4 : 0;
            int accepted = partial ? 4 : 16 - start;
            guard.finishWrite(source, start, 16 - start, accepted);
            bytes += accepted * (source instanceof short[] ? 2 : 1);
            if (tail != null && !retry) boundary = true;
            tail = partial ? source : null;
        }
    }

    private static void testPcmGuard() {
        checks += InvariantFuzzRunner.verifyOrderIndependence("pcm-time-and-queue", 0xCA11L, 2000, 4,
                rng -> List.of(PcmAction.WAIT, rng.nextBoolean() ? PcmAction.SHORT : PcmAction.FULL),
                actions -> {
                    var m = new PcmModel();
                    actions.forEach(m::act);
                    return List.of(m.guard.isClean(), m.guard.playedQueue(4, 1), m.guard.retryPin(90_000_000L),
                            m.guard.routeExpired(3_500_000_001L));
                });
        checks += InvariantFuzzRunner.runSequences("pcm", 0x1610ACEL, 2000, 40,
                new InvariantFuzzRunner.ModelSpec<PcmModel, PcmAction>() {
                    public PcmModel initialState(DeterministicRng rng) { return new PcmModel(); }
                    public PcmAction randomAction(PcmModel m, DeterministicRng rng) {
                        return rng.pick(PcmAction.values());
                    }
                    public PcmModel step(PcmModel m, PcmAction action) { m.act(action); return m; }
                    public void checkInvariants(PcmModel m, List<PcmAction> history) {
                        if (m.guard.isClean() != (!m.stopped && !m.boundary && m.tail == null))
                            throw new AssertionError("unconfirmed range or conflict cleared");
                        int frames = (int) (m.bytes / 4);
                        if (!m.guard.playedQueue(4, frames) || !m.guard.playedQueue(4, -1)
                                || (frames > 0 && (m.guard.playedQueue(4, frames - 1)
                                    || m.guard.playedQueue(0, frames))))
                            throw new AssertionError("queue head or frame units");
                    }
                    public void checkLiveness(PcmModel m, List<PcmAction> history) {
                        if (history.size() % 2 == 0) {
                            m.act(PcmAction.PAUSED_FLUSH);
                        } else {
                            if (!m.stopped) m.guard.beginWrite(1);
                            m.guard.releaseConfirmed();
                            if (!m.stopped) {
                                if (m.guard.isClean()) throw new AssertionError("lost in-flight writer");
                                m.guard.finishWrite(new byte[8], 0, 8, 2);
                            }
                            if (m.guard.beginWrite(1) != Write.DENIED)
                                throw new AssertionError("released track admitted a write");
                        }
                        if (!m.guard.isClean() || m.guard.hasQueuedBytes())
                            throw new AssertionError("receipt failed to settle");
                    }
                },
                UsbPcmTrackGuardStateMachine.class);
    }

    private enum PortAction {
        ATTACH, REPLACE_PATH, SWITCH_ID, DETACH, AMBIGUOUS, GAP, RESTART,
        REQUEST, COMPLETE, RECONCILE, DISAPPEAR, BIND
    }

    private static final class PortModel {
        final UsbAttachmentPortStateMachine ports = new UsbAttachmentPortStateMachine();
        int id = 7;
        String path = "/dev/bus/usb/001/007";
        long epoch, query;
        boolean retired, bound;

        PortModel() { attach(); }

        void attach() {
            if (!ports.attach(id, path, true)) throw new AssertionError("audio attach");
            epoch = ports.attachmentEpoch(id);
            query = 0;
            retired |= bound;
            bound = false;
        }

        Port visible() { return new Port(101, true, path); }

        boolean bind(long generation, long token) {
            return ports.bind(generation, visible(), id, path, token, true);
        }

        void act(PortAction action) {
            long old = epoch, generation = ports.routeGeneration(), previousQuery = query;
            int oldId = id;
            String oldPath = path;
            switch (action) {
                case ATTACH, REPLACE_PATH -> {
                    if (action == PortAction.REPLACE_PATH) path = path.endsWith("7")
                            ? "/dev/bus/usb/001/008" : "/dev/bus/usb/001/007";
                    attach();
                }
                case SWITCH_ID, DETACH, AMBIGUOUS -> {
                    if (!ports.detach(id, path, epoch, action != PortAction.AMBIGUOUS, List.of(visible())))
                        throw new AssertionError("current epoch rejected");
                    if (ports.detached(id) != (action != PortAction.AMBIGUOUS))
                        throw new AssertionError("physical receipt classification");
                    if (action == PortAction.SWITCH_ID) id = 15 - id;
                    attach();
                    retired = true;
                }
                case GAP -> {
                    ports.listenerGap();
                    if (ports.confirmedAbsent(id, true)) throw new AssertionError("unsafe gap detach");
                    epoch = ports.attachmentEpoch(id);
                    query = 0;
                    retired |= bound;
                    bound = false;
                }
                case RESTART -> {
                    ports.listenerGap();
                    ports.resetIdle();
                    bound = retired = false;
                    attach();
                }
                case REQUEST -> {
                    query = ports.beginPermissionQuery(id, path, epoch);
                    if (query <= 0 || query == previousQuery) throw new AssertionError("query reuse");
                }
                case COMPLETE -> {
                    if (ports.finishPermissionQuery(id, path, epoch, query) != (query != 0))
                        throw new AssertionError("latest query completion");
                    query = 0;
                }
                case RECONCILE -> {
                    if (!ports.reconcile(generation, List.of(visible())))
                        throw new AssertionError("current port snapshot rejected");
                }
                case DISAPPEAR -> {
                    ports.reconcile(generation, List.of());
                    retired = bound = false;
                }
                case BIND -> {
                    if (bind(generation, epoch) == retired) throw new AssertionError("quarantine");
                    bound = !retired;
                }
            }
            if (previousQuery != 0 && previousQuery != query
                    && ports.finishPermissionQuery(oldId, oldPath, old, previousQuery))
                throw new AssertionError("stale permission query accepted");
            if (old != epoch && (ports.current(oldId, oldPath, old)
                    || ports.detach(oldId, oldPath, old, true, null)
                    || ports.beginPermissionQuery(oldId, oldPath, old) != 0
                    || bind(ports.routeGeneration(), old) || bind(generation, epoch)
                    || ports.reconcile(generation, List.of())))
                throw new AssertionError("stale epoch or generation accepted");
        }
    }

    private static void testPorts() {
        // Detach may arrive without a snapshot. Reordering visible outputs cannot make a
        // retired usbfs path eligible or quarantine the unrelated replacement.
        checks += InvariantFuzzRunner.verifyOrderIndependence("port-publication", 0xDACL, 2000, 4,
                rng -> List.of(new Port(101, true, "old"), new Port(102, true, "new"),
                        new Port(103, rng.nextBoolean(), rng.nextBoolean() ? "old" : "other")),
                outputs -> {
                    var ports = new UsbAttachmentPortStateMachine();
                    long first = ports.observe(7, "old");
                    ports.detach(7, "old", first, true, null);
                    ports.attach(7, "new", true);
                    long current = ports.observe(7, "new");
                    long generation = ports.routeGeneration();
                    if (ports.acceptsRawDetach(7, "old", true) || !ports.reconcile(generation, outputs)
                            || !ports.stalePort(101, 7, false) || !ports.stalePort(102, 7, true)
                            || !ports.bind(generation, new Port(102, true, "new"), 7, "new", current, true))
                        throw new AssertionError("deferred port quarantine or exact bind");
                    ports.revokeBinding(7);
                    if (ports.routeGeneration() == generation)
                        throw new AssertionError("revocation left previous route valid");
                    return List.of(ports.stalePort(101, 7, false), ports.stalePort(102, 7, false),
                            ports.stalePort(103, 7, false), ports.stalePort(103, 7, true));
                });
        checks += InvariantFuzzRunner.runSequences("ports", 0xA77AC4L, 2000, 40,
                new InvariantFuzzRunner.ModelSpec<PortModel, PortAction>() {
                    public PortModel initialState(DeterministicRng rng) { return new PortModel(); }
                    public PortAction randomAction(PortModel m, DeterministicRng rng) {
                        return rng.pick(PortAction.values());
                    }
                    public PortModel step(PortModel m, PortAction action) { m.act(action); return m; }
                    public void checkInvariants(PortModel m, List<PortAction> history) {
                        long g = m.ports.routeGeneration();
                        if (!m.ports.current(m.id, m.path, m.epoch)
                                || m.ports.bind(g, new Port(102, true, "alias"), m.id, m.path, m.epoch, true)
                                || m.ports.bind(g, new Port(102, false, m.path), m.id, m.path, m.epoch, true)
                                || m.retired && m.bind(g, m.epoch))
                            throw new AssertionError("invalid attachment or port accepted");
                    }
                    public void checkLiveness(PortModel m, List<PortAction> history) {
                        m.act(PortAction.DISAPPEAR);
                        m.attach();
                        m.act(PortAction.RECONCILE);
                        if (!m.bind(m.ports.routeGeneration(), m.epoch))
                            throw new AssertionError("fresh port cannot bind");
                    }
                },
                UsbAttachmentPortStateMachine.class);
    }

    private static final class BarrierModel {
        final UsbCloseBarrierStateMachine barrier = new UsbCloseBarrierStateMachine();
        UsbCloseBarrierStateMachine.Handle handle = new UsbCloseBarrierStateMachine.Handle();
        boolean terminal, clear = true;
        long now = 1;
        String reason;
    }

    private record Receipt(int source, int status, int elapsedMs) {}

    private static void testCloseBarrier() {
        checks += InvariantFuzzRunner.runSequences("close-receipts", 0xC105EL, 2000, 32,
                new InvariantFuzzRunner.ModelSpec<BarrierModel, Receipt>() {
                    public BarrierModel initialState(DeterministicRng rng) { return new BarrierModel(); }
                    public Receipt randomAction(BarrierModel m, DeterministicRng rng) {
                        return new Receipt(rng.nextInt(5), rng.nextInt(6), rng.nextInt(2500));
                    }
                    public BarrierModel step(BarrierModel m, Receipt r) {
                        m.now += r.elapsedMs * 1_000_000L;
                        int status = r.status;
                        if (r.source < 2) {
                            m.barrier.observeBarrier(status, m.now);
                            m.clear = status == 2;
                            m.terminal |= status >= 4;
                        } else if (r.source == 2 && status == 4) {
                            m.barrier.descriptorFailed(m.handle);
                            m.terminal = true;
                        } else {
                            if (m.handle.terminal()) m.handle = new UsbCloseBarrierStateMachine.Handle();
                            m.handle.begin(m.now);
                            var action = m.barrier.observeHandle(m.handle, status);
                            Action expected = switch (status) {
                                case 2, 3 -> Action.CLOSE_DESCRIPTOR;
                                case 4 -> Action.KEEP_DESCRIPTOR;
                                case 5 -> Action.CLOSE_UNSAFE_DESCRIPTOR;
                                default -> Action.RETRY;
                            };
                            if (action != expected) throw new AssertionError("wrong descriptor lifetime");
                            if (status < 2) m.clear = false;
                            if (status == 2 || status == 3) m.handle.closed();
                            m.terminal |= status >= 4;
                        }
                        if (m.terminal && m.reason == null) m.reason = m.barrier.closeWaitStatus(m.now, 0);
                        return m;
                    }
                    public void checkInvariants(BarrierModel m, List<Receipt> history) {
                        if (m.barrier.clear() != (m.clear && !m.terminal) || m.barrier.quarantined() != m.terminal)
                            throw new AssertionError("barrier safety");
                        if (m.terminal && (m.reason == null || !m.reason.equals(m.barrier.closeWaitStatus(m.now, 1))))
                            throw new AssertionError("lost terminal reason");
                        long delay = m.barrier.nextRetryMs();
                        if (m.terminal || m.clear ? delay != 0 : delay < 50 || delay > 5000)
                            throw new AssertionError("invalid retry");
                    }
                    public void checkLiveness(BarrierModel m, List<Receipt> history) {
                        m.barrier.observeBarrier(2, m.now);
                        if (m.terminal) {
                            if (m.barrier.clear() || !m.barrier.quarantined()) throw new AssertionError("quarantine");
                            return;
                        }
                        m.barrier.observeBarrier(1, m.now);
                        if (m.barrier.closeWaitStatus(m.now + 1_999_999_999L, 0) != null
                                || m.barrier.closeWaitStatus(m.now + 2_000_000_000L, 0) == null)
                            throw new AssertionError("global notice deadline");
                        long previous = 0;
                        for (int i = 1; i <= 110; i++) {
                            long delay = m.barrier.nextRetryMs();
                            if (delay < previous || delay > 5000 || (i <= 8 && delay != 50))
                                throw new AssertionError("retry backoff");
                            previous = delay;
                        }
                        m.barrier.observeBarrier(2, m.now);
                        if (!m.barrier.clear() || m.barrier.closeWaitStatus(m.now + 2_000_000_000L, 0) != null
                                || m.barrier.closeWaitStatus(m.now + 2_000_000_000L, m.now) == null)
                            throw new AssertionError("stream notice or settlement");
                    }
                },
                UsbCloseBarrierStateMachine.class);
    }

    private enum HealthEvent {
        DRY, ADVANCE, DROP_ONE, DROP_BURST, STALL, UNACCOUNTED_STALL, PAUSED,
        FRESH, FRESH_QUEUED, FRESH_UNPLAYED, FRESH_DROPPED, FRESH_UNVERIFIED, EXTEND
    }
    private static final class HealthModel {
        final UsbTransportHealthStateMachine health = new UsbTransportHealthStateMachine();
        long now = 1, head, dropped, lastRetry, lastPause;
        boolean attempted, extended;
        long accepted() { return head + dropped; }
    }

    private static void testTransportHealth() {
        checks += InvariantFuzzRunner.runSequences("transport-health", 0xDACC0DEL, 2400, 48,
                new InvariantFuzzRunner.ModelSpec<HealthModel, HealthEvent>() {
                    public HealthModel initialState(DeterministicRng rng) { return new HealthModel(); }
                    public HealthEvent randomAction(HealthModel m, DeterministicRng rng) {
                        return rng.pick(HealthEvent.values());
                    }
                    public HealthModel step(HealthModel m, HealthEvent e) {
                        var h = m.health;
                        long base = h.base();
                        switch (e) {
                            case DROP_ONE, DROP_BURST -> {
                                // Non-fatal native ISO packet error drops frames without advancing playback clock head.
                                long delta = e == HealthEvent.DROP_ONE ? 1L : 44L;
                                m.dropped += delta;
                                m.now += 100_000_000L;
                                var result = h.sample(m.now, true, m.head, m.accepted(), m.dropped, 0L, false);
                                if (result == Decision.REARM || result == Decision.STOP)
                                    throw new AssertionError("drained stream with dropped frames treated as stall");
                            }
                            case DRY -> {
                                boolean waiting = h.waitingForInput();
                                h.sample(m.now, true, m.head, m.accepted(), m.dropped, 0L, true);
                                m.now += 700_000_000L;
                                Decision dry = h.sample(m.now, true, m.head, m.accepted(), m.dropped, 0L, true);
                                boolean eligible = m.lastPause == 0 || m.now - m.lastPause >= 30_000_000_000L;
                                if (dry != (waiting ? Decision.NONE : eligible ? Decision.PAUSE_DRY : Decision.WAIT)
                                        || !h.waitingForInput()) throw new AssertionError("dry misclassified with dropped=" + m.dropped);
                                if (dry == Decision.PAUSE_DRY) h.dryPauseConfirmed(m.lastPause = m.now);
                                // Prolonged starvation (>3.4s) after dropped frames must stay waiting, never stall/stop.
                                m.now += 3_400_000_000L;
                                Decision prolonged = h.sample(m.now, true, m.head, m.accepted(), m.dropped, 0L, true);
                                if (prolonged == Decision.REARM || prolonged == Decision.STOP || !h.waitingForInput())
                                    throw new AssertionError("prolonged dry starvation with dropped frames falsely stalled");
                            }
                            case ADVANCE, PAUSED -> {
                                m.now += 10_000_000_000L;
                                if (e == HealthEvent.ADVANCE) m.head++;
                                var result = h.sample(m.now, e == HealthEvent.ADVANCE, m.head, m.accepted(), m.dropped, 0L, false);
                                if (result == Decision.REARM || result == Decision.STOP)
                                    throw new AssertionError("progress or pause treated as stall");
                            }
                            case STALL -> {
                                m.now += 3_000_000_001L;
                                long queued = 10L;
                                long acceptedWithQueue = m.accepted() + queued;
                                var result = h.sample(m.now, true, m.head, acceptedWithQueue, m.dropped, queued, false);
                                long completedInEpoch = m.head - base;
                                if (!h.consistentQueue(acceptedWithQueue, completedInEpoch, m.dropped, queued)
                                        || h.consistentQueue(acceptedWithQueue, completedInEpoch, m.dropped, queued - 1)
                                        || h.consistentQueue(acceptedWithQueue, completedInEpoch, -1L, queued))
                                    throw new AssertionError("consistentQueue dropped-frame conservation check failed");
                                if (result == Decision.REARM) {
                                    if (m.lastRetry != 0 && m.now - m.lastRetry < 30_000_000_000L)
                                        throw new AssertionError("rearm budget");
                                    h.rearmed(m.lastRetry = m.now);
                                    h.markProgress(m.now);
                                } else if (result != Decision.STOP || m.lastRetry == 0)
                                    throw new AssertionError("missed bus stall");
                            }
                            case UNACCOUNTED_STALL -> {
                                // Unaccounted missing frame (queued=0 but accepted > head + dropped) is NOT empty and fails consistentQueue.
                                m.now += 3_000_000_001L;
                                long corruptAccepted = m.accepted() + 1L;
                                var result = h.sample(m.now, true, m.head, corruptAccepted, m.dropped, 0L, true);
                                if (result != Decision.REARM && result != Decision.STOP)
                                    throw new AssertionError("unaccounted missing frame masked as dry starvation");
                                if (h.consistentQueue(corruptAccepted, m.head - base, m.dropped, 0L))
                                    throw new AssertionError("unaccounted missing frame passed consistentQueue");
                                if (result == Decision.REARM) {
                                    h.rearmed(m.lastRetry = m.now);
                                    h.markProgress(m.now);
                                }
                            }
                            case FRESH, FRESH_QUEUED, FRESH_UNPLAYED, FRESH_DROPPED, FRESH_UNVERIFIED -> {
                                long freshDropped = switch (e) {
                                    case FRESH_DROPPED -> Math.max(1L, m.dropped);
                                    case FRESH_UNVERIFIED -> -1L;
                                    default -> m.dropped;
                                };
                                long freshQueued = e == HealthEvent.FRESH_QUEUED ? 1L : 0L;
                                long freshAccepted = m.head + Math.max(0L, freshDropped) + freshQueued
                                        + (e == HealthEvent.FRESH_UNPLAYED ? 1L : 0L);
                                boolean allowed = h.claimFreshOpen(freshAccepted, m.head, freshDropped, freshQueued);
                                boolean expected = !m.attempted && e == HealthEvent.FRESH && m.dropped == 0L;
                                if (allowed != expected)
                                    throw new AssertionError("unsafe fresh open: allowed=" + allowed + " expected=" + expected);
                                if (allowed) {
                                    h.reopened(m.head);
                                    m.dropped = 0L;
                                }
                                m.attempted = true;
                            }
                            case EXTEND -> {
                                if (h.extendOnUnderrun(250, 250) || h.extendOnUnderrun(750, 250) == m.extended)
                                    throw new AssertionError("background extension");
                                m.extended = true;
                            }
                        }
                        return m;
                    }
                    public void checkInvariants(HealthModel m, List<HealthEvent> history) {
                        if (m.health.freshOpenUsed() != m.attempted || m.health.extendedBuffer() != m.extended)
                            throw new AssertionError("lost stream budget");
                        if (!m.health.isDrainedAtHead(m.accepted(), m.head, m.dropped, 0L)
                                || m.health.isDrainedAtHead(m.accepted(), m.head, -1L, 0L)
                                || m.health.isDrainedAtHead(m.accepted(), m.head, m.dropped, 1L))
                            throw new AssertionError("drained ledger invariant broken");
                    }
                    public void checkLiveness(HealthModel m, List<HealthEvent> history) {
                        m.head++;
                        m.now += 30_000_000_000L;
                        m.health.sample(m.now, true, m.head, m.accepted(), m.dropped, 0L, false);
                        if (m.health.waitingForInput()
                                || m.health.sample(m.now + 3_000_000_000L, true, m.head, m.accepted() + 1, m.dropped, 1L, false) != Decision.NONE
                                || m.health.sample(m.now + 3_000_000_001L, true, m.head, m.accepted() + 1, m.dropped, 1L, false) != Decision.REARM)
                            throw new AssertionError("progress did not renew recovery budget");
                    }
                },
                UsbTransportHealthStateMachine.class);
    }

    private static final class GainModel {
        final UsbVolumeSafetyStateMachine safety = new UsbVolumeSafetyStateMachine();
        final UsbVolumeSafetyStateMachine.Channel tail = new UsbVolumeSafetyStateMachine.Channel();
        final Object token = new Object();
        final Level zero = new Level(token, 0, 15, true), one = new Level(token, 1, 15, false);
        int ceiling = Integer.MAX_VALUE;
        long epoch = 1;
        boolean muted;
    }
    private record GainEvent(int kind, int cap, int outstanding, int dropped, int queued) {}

    private static void testVolumeSafety() {
        checks += InvariantFuzzRunner.runSequences("volume-safety", 0xA77EL, 2000, 36,
                new InvariantFuzzRunner.ModelSpec<GainModel, GainEvent>() {
                    public GainModel initialState(DeterministicRng rng) { return new GainModel(); }
                    public GainEvent randomAction(GainModel m, DeterministicRng rng) {
                        int[] drops = {0, 1, 44, -1};
                        return new GainEvent(rng.nextInt(9), rng.nextInt(16), rng.nextInt(3), drops[rng.nextInt(drops.length)], rng.nextInt(3));
                    }
                    public GainModel step(GainModel m, GainEvent e) {
                        int before = m.tail.tailLimit();
                        switch (e.kind) {
                            case 0 -> {
                                m.safety.commitMuteIntent(true, m.epoch, m.epoch, m.one, m.zero, m.one, 0, false, null, 0);
                                m.muted = true;
                            }
                            case 1, 2, 3, 4 -> {
                                boolean raw = e.kind == 4;
                                long commandEpoch = m.epoch;
                                if (e.kind == 2) m.epoch++;
                                m.safety.commitMuteIntent(e.kind != 1, commandEpoch, m.epoch,
                                        m.zero, m.one, raw ? null : m.zero, 1, raw, m.token, .01f);
                                if (e.kind >= 3) m.muted = false;
                            }
                            case 5, 6 -> {
                                m.tail.requestExplicitMute(m.token, m.epoch, m.epoch);
                                m.ceiling = 0;
                                if (e.kind == 6) m.epoch++;
                                m.safety.commitTailMuteIntent(m.tail, true, m.epoch, m.zero, 0);
                                if (e.kind == 5) m.muted = true;
                            }
                            default -> {
                                m.tail.limitTail(e.cap);
                                m.ceiling = Math.min(m.ceiling, e.cap);
                            }
                        }
                        if (m.tail.tailLimit() > before) throw new AssertionError("tail amplified");
                        long accepted = 80L + Math.max(0, e.dropped) + e.outstanding;
                        boolean allow = UsbVolumeSafetyStateMachine.canRestore(true, accepted, 20, 60, e.dropped, e.queued);
                        if (allow != (e.dropped >= 0 && e.outstanding == 0 && e.queued == 0))
                            throw new AssertionError("unity replay after hardware restore");
                        return m;
                    }
                    public void checkInvariants(GainModel m, List<GainEvent> history) {
                        if (m.tail.tailLimit() != m.ceiling || m.safety.explicitMute() != m.muted)
                            throw new AssertionError("tail or mute intent drift");
                    }
                    public void checkLiveness(GainModel m, List<GainEvent> history) {
                        m.tail.hardwareVerified(m.epoch);
                        if (m.tail.verificationDue(true, true,
                                        m.epoch + UsbVolumeSafetyStateMachine.HARDWARE_VERIFY_INTERVAL_NS - 1L)
                                || !m.tail.verificationDue(true, true,
                                        m.epoch + UsbVolumeSafetyStateMachine.HARDWARE_VERIFY_INTERVAL_NS))
                            throw new AssertionError("verification interval");
                        m.tail.muteTail();
                        if (m.tail.tailLimit() != 0) throw new AssertionError("mute did not settle");
                        long old = m.safety.lease(7, "p", m.epoch);
                        if (old != m.safety.lease(7, "p", m.epoch)
                                || old == m.safety.lease(7, "p", m.epoch + 1) || m.safety.explicitMute() != m.muted)
                            throw new AssertionError("mute preference lost on replug");
                        m.safety.preferHardware(true);
                        var ch = new UsbVolumeSafetyStateMachine.Channel();
                        ch.setFloor(0.01f);
                        long leaseEpoch = m.epoch + 2;
                        m.safety.lease(7, "p", leaseEpoch);
                        if (!m.safety.wantsHardware(ch, 7, "p", leaseEpoch))
                            throw new AssertionError("healthy attachment refused hardware volume");
                        m.safety.markHardwareFault(7, "p", leaseEpoch);
                        if (m.safety.wantsHardware(ch, 7, "p", leaseEpoch) || m.safety.wantsHardware(ch))
                            throw new AssertionError("faulted attachment still requested hardware volume");
                        // Same attachment lease must preserve hardware fault across track rebuilds.
                        m.safety.lease(7, "p", leaseEpoch);
                        if (!m.safety.hardwareFaulted(7, "p", leaseEpoch))
                            throw new AssertionError("same-attachment rebuild cleared hardware fault");
                        // New attachment epoch (replug) or explicit clearHardwareFault restores eligibility.
                        m.safety.lease(7, "p", leaseEpoch + 1);
                        if (m.safety.hardwareFaulted(7, "p", leaseEpoch + 1)
                                || !m.safety.wantsHardware(ch, 7, "p", leaseEpoch + 1))
                            throw new AssertionError("replug did not clear previous attachment hardware fault");
                        m.safety.markHardwareFault(7, "p", leaseEpoch + 1);
                        m.safety.clearHardwareFault();
                        if (!m.safety.wantsHardware(ch, 7, "p", leaseEpoch + 1))
                            throw new AssertionError("explicit clearHardwareFault did not restore eligibility");
                    }
                },
                UsbVolumeSafetyStateMachine.class);
    }

    private record UsbObservation(int kind, int value) {}
    private record SettledUsb(boolean quarantine, boolean pending, boolean waiting, boolean extended,
                              boolean announced, int ceiling, boolean muted, boolean lost) {}

    private static void testIndependentUsbObservations() {
        checks += InvariantFuzzRunner.verifyOrderIndependence("usb-independent-observations",
                0x3C105EL, 2000, 5,
                rng -> List.of(new UsbObservation(0, rng.nextIntRange(1, 5)),
                        new UsbObservation(1, rng.nextBoolean() ? 2 : 3),
                        new UsbObservation(2, rng.nextBoolean() ? 750 : 250),
                        new UsbObservation(3, rng.nextInt(2)),
                        new UsbObservation(4, rng.nextInt(16)), new UsbObservation(4, rng.nextInt(16)),
                        new UsbObservation(5, rng.nextInt(2)), new UsbObservation(6, rng.nextInt(2)),
                        new UsbObservation(7, rng.nextInt(2)), new UsbObservation(7, 0)),
                events -> {
                    var barrier = new UsbCloseBarrierStateMachine();
                    var health = new UsbTransportHealthStateMachine();
                    var gain = new GainModel();
                    boolean announced = false;
                    health.sample(1, true, 0, 0, true);
                    gain.safety.commitMuteIntent(true, 1, 1, gain.one, gain.zero, gain.one, 0, false, null, 0);
                    for (var event : events) {
                        switch (event.kind) {
                            case 0 -> barrier.observeBarrier(event.value, 10);
                            case 1 -> barrier.observeHandle(new UsbCloseBarrierStateMachine.Handle(), event.value);
                            case 2 -> health.extendOnUnderrun(event.value, 250);
                            case 3 -> announced = health.announceTransfer(event.value == 1);
                            case 4 -> gain.tail.limitTail(event.value);
                            case 5 -> gain.safety.commitMuteIntent(event.value == 1, 1, 2,
                                    gain.zero, gain.one, null, 1, true, gain.token, .01f);
                            case 6 -> health.sample(700_000_001L, true, 0, 0, event.value == 1);
                            case 7 -> health.observeMusicLoss(event.value);
                        }
                    }
                    if (!gain.safety.explicitMute()) throw new AssertionError("stale raw gain cleared mute");
                    boolean lost = events.stream().anyMatch(e -> e.kind == 7 && e.value > 0);
                    if (health.hasMusicLoss() != lost || health.observeMusicLoss(0)
                            || health.observeMusicLoss(-1) || health.hasMusicLoss() != lost
                            || new UsbTransportHealthStateMachine().hasMusicLoss())
                        throw new AssertionError("USB loss escaped its stream or cleared prematurely");
                    return new SettledUsb(barrier.quarantined(), barrier.pending(), health.waitingForInput(),
                            health.extendedBuffer(), announced, gain.tail.tailLimit(), gain.safety.explicitMute(), health.hasMusicLoss());
                });
    }

    private record Receipts(boolean quiescent, boolean releasable, boolean visible, boolean ready,
                            long command, boolean awaiting, boolean pendingFault) {}

    private static void testIndependentReceipts() {
        checks += InvariantFuzzRunner.verifyOrderIndependence("independent-receipts", 0x53E8L, 2000, 5,
                rng -> rng.shuffledCopy(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11))
                        .subList(0, rng.nextIntRange(1, 12)), events -> {
                    var route = new UsbRoutePhaseStateMachine();
                    var mixer = new UsbMixerConversionStateMachine();
                    var badge = new SingBadgeAvoidanceStateMachine();
                    var sing = new SingSessionStateMachine();
                    var spatial = new SpatialTakeoverStateMachine();
                    var selection = new SelectionOverrideStateMachine();
                    var fallback = new SingProcessorFallbackStateMachine();
                    long generation = route.request(UsbRoutePhaseStateMachine.Mode.EXCLUSIVE);
                    route.beginCreation();
                    route.enter();
                    long first = mixer.reserve(), second = mixer.reserve();
                    badge.nativeGlow(1, true);
                    badge.nativeGlow(2, true);
                    spatial.requestSpatial();
                    selection.begin(selection.snapshot(spatial.choice()));
                    fallback.latch(new IllegalStateException());
                    for (int receipt : events) {
                        switch (receipt) {
                            case 0 -> route.finishCreation();
                            case 1 -> route.leave();
                            case 2 -> mixer.finish(first);
                            case 3 -> mixer.finish(second);
                            case 4, 5 -> badge.nativeGlow(receipt - 3, false);
                            case 6 -> sing.enable();
                            case 7 -> sing.runtimeChecked(true);
                            case 8 -> spatial.acknowledgeSpatial(true, false, 2, 2, true, true, "ACTIVE");
                            case 9 -> selection.confirm();
                            case 10 -> fallback.flush();
                            case 11 -> fallback.enable();
                        }
                    }
                    return new Receipts(route.quiescent(generation), mixer.releasable(false, 0), badge.state().active(),
                            sing.getModuleEnabled() && sing.getRuntimeReady(), spatial.pendingSpatialCommand(2, false),
                            selection.awaiting(), fallback.getPending() != null);
                });
    }

    private interface Trace {
        void step(int action);
        void verify();
        void settle();
    }

    private static void sequences(
            String name, long seed, java.util.function.Supplier<Trace> factory, Class<?>... coveredModels) {
        checks += InvariantFuzzRunner.runSequences(name, seed, 2400, 40,
                new InvariantFuzzRunner.ModelSpec<Trace, Integer>() {
                    public Trace initialState(DeterministicRng rng) { return factory.get(); }
                    public Integer randomAction(Trace state, DeterministicRng rng) { return rng.nextInt(256); }
                    public Trace step(Trace state, Integer action) { state.step(action); return state; }
                    public void checkInvariants(Trace state, List<Integer> history) { state.verify(); }
                    public void checkLiveness(Trace state, List<Integer> history) { state.settle(); }
                },
                coveredModels);
    }

    // Run a real publication between independent events. A delivery can change both
    // the session and the previously published plan, unlike swapping local assignments.
    private static final class PeriodTrace implements Trace {
        static final PlaybackSession.Item A = song(1), B = song(2), C = song(3);
        static PlaybackSession.Item song(long q) {
            return new PlaybackSession.Item(q, "" + (100 + q), "", "", 1, 0, false);
        }
        static final List<Mode> MODES = List.of(Mode.HIGH, Mode.LOSSLESS);
        static final PlaybackSession.FormatInfo AUDIO =
                new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "", 44100, 16, 0, 2);
        static final Settings.Route ROUTE = new Settings.Route(
                List.of(Mode.ATMOS, Mode.LOSSLESS, Mode.HIGH, Mode.HI_RES, Mode.EFFICIENT), 2);
        static final CapabilityPolicyFacts CAP = new CapabilityPolicyFacts(true,false,false,false,true,ROUTE);
        final PlaybackSession s = new PlaybackSession();
        final PlaybackSession.SelectionPlan pass;
        final PlaybackSession.Item target;
        Plans last = Plans.EMPTY;
        long sequence;
        int action;
        PeriodTrace() { this(C); }
        PeriodTrace(PlaybackSession.Item target) {
            this.target = target;
            s.setConfiguration(true,true,true);
            s.setHostSwitchAvailability(true,null);
            complete(s.planSelection(A,1,11), A);
            if (target == C) complete(s.planSelection(B,2,12), B);
            pass = s.planSelection(target,target.queueId,10+target.queueId);
            publish();
        }
        void complete(PlaybackSession.SelectionPlan plan, PlaybackSession.Item item) {
            s.onSelectionCompleted(plan,item,item.queueId,plan.windowSeq,MODES,Map.of(Mode.LOSSLESS,AUDIO),
                    PlaybackSession.ControlMode.AUTOMATIC,true,Mode.LOSSLESS,AUDIO,"selected");
        }
        void publish() {
            var snap = s.snapshot();
            long q = snap.item == null ? -1 : snap.item.queueId;
            var track = new TrackPolicyFacts(true, snap.item != null, snap.item != null, snap.singStereoOnly,
                    snap.nativeBypassed, snap.switching, snap.failedSpatial, false, snap.selectedFormat != null,
                    snap.manualMode, snap.availableModes, false);
            var policy = PluginPolicyReducer.deriveSpatialPolicy(track,CAP);
            var facts = s.startFacts(snap,policy,CAP,q+1,""+(101+q));
            Plans next = SpatialStartReducer.plan(last,facts,sequence+1);
            if (!next.commit().equals(last.commit()) || !next.prepare().equals(last.prepare())) sequence++;
            last = next;
        }
        void deliver(boolean host) {
            if (host) s.onPlaybackPositionEvent(2,B,0,false);
            else complete(pass,target);
            publish();
        }
        public void step(int a) {
            if (action++ == 0) {
                for (var item : List.of(B,C)) {
                    var left = new PeriodTrace(item);
                    var right = new PeriodTrace(item);
                    boolean host = (a & 1) == 0;
                    left.deliver(host); right.deliver(!host);
                    left.s.onPlayerStateChanged(false,3);
                    left.deliver(!host); right.deliver(host);
                    var x = left.s.snapshot(); var y = right.s.snapshot();
                    check(x.item == B && y.item == B && x.availableModes.equals(MODES)
                            && x.availableModes.equals(y.availableModes), "host-first and selector-first candidates");
                    check(left.last.facts().current().equals(right.last.facts().current())
                            && java.util.Objects.equals(left.last.facts().next(), right.last.facts().next()),
                            "equivalent active and future periods after intermediate publication");
                    if (item == C) {
                        String wire = left.last.prepare();
                        left.s.onPlaybackPositionEvent(3,C,0,false); left.publish();
                        check(!wire.isEmpty() && wire.equals(left.last.commit()), "C survives A to B");
                    }
                }
            }
            switch (a % 11) {
                case 0 -> complete(pass,C);
                case 1 -> s.onPlaybackPositionEvent(2,B,0,false);
                case 2 -> s.onPlaybackPositionEvent(3,C,0,false);
                case 3 -> s.onExternalQueueReset();
                case 4 -> s.invalidateSelectionPolicy();
                case 5 -> s.onPlayerStopped(true);
                case 6 -> s.requestSingStereoMode((a & 16) != 0, ROUTE);
                case 7 -> s.requestManualMode(s.snapshot().sessionId, Mode.HIGH);
                case 8 -> s.onPlayerStateChanged(false,3);
                case 9 -> s.onPlaybackPositionEvent(1,A,1,false);
                default -> complete(s.planSelection(C,3,14),C);
            }
            publish();
        }
        public void verify() {
            var snap = s.snapshot();
            if (snap.item == null) check(last.prepare().isEmpty() && last.commit().isEmpty(),"reset revokes");
            if (!last.prepare().isEmpty()) check(last.facts().next().queue() == snap.item.queueId+1,"verified next");
            if (!last.commit().isEmpty()) check(last.facts().current().queue() == snap.item.queueId,"active identity");
            if (snap.singStereoOnly || snap.manualMode == Mode.HIGH)
                check(last.commit().isEmpty() && last.prepare().isEmpty(), "blocked route never authorizes SE");
        }
        public void settle() {
            s.onExternalQueueReset(); complete(pass,C); publish();
            check(s.snapshot().item == null && last.prepare().isEmpty(),"late completion after reset");
            complete(s.planSelection(A,1,21),A);
            check(s.snapshot().availableModes.equals(MODES),"new playback after arbitrary events");
        }
    }

    private static final class StartTrace implements Trace {
        final Object player = new Object();
        long session = 1, epoch, seq = 1;
        Period current = new Period(8, 87, "123"), next = new Period(9, 88, "456");
        boolean allow = true, ordered = true;
        Plans plans = SpatialStartReducer.plan(Plans.EMPTY, facts(), seq);
        Facts facts() {
            return new Facts(player, epoch, session, allow ? current : null,
                    ordered && allow ? next : null);
        }
        public void step(int action) {
            Plans old = plans;
            int kind = action % 9;
            switch (kind) {
                case 0 -> allow = !allow;
                case 1 -> ordered = !ordered;
                case 2 -> epoch++;
                case 3 -> { current = next; session++; next = new Period(session+10,session+91,"9"+session); }
                case 4 -> session++;
                case 5 -> next = new Period(next.queue(), -1, next.track());
                case 6 -> next = new Period(current.queue(), 89, current.track());
                case 7 -> next = new Period(7, 99, "x");
                default -> { }
            }
            plans = SpatialStartReducer.plan(old, facts(), ++seq);
            if (kind == 3 && !old.prepare().isEmpty())
                check(old.prepare().equals(plans.commit()), "promote the complete wire identity");
            if (kind == 4 || kind == 2)
                check(old.commit().isEmpty() || !old.commit().equals(plans.commit()), "new iteration");
        }
        public void verify() {
            check((allow && current.track().matches("[0-9]+")) == !plans.commit().isEmpty(), "current authorization");
            check(plans.prepare().isEmpty() || allow && ordered && next.window() >= 0
                    && !next.track().equals(current.track()) && next.track().matches("[0-9]+"), "safe next");
            check(plans.equals(SpatialStartReducer.plan(plans, facts(), seq+1)), "idempotent publication");
        }
        public void settle() {
            Plans stopped = SpatialStartReducer.plan(plans, Facts.OFF, ++seq);
            check(stopped.commit().isEmpty() && stopped.prepare().isEmpty(),
                    "release all authorizations");
        }
    }

    private static final class SpatialTrace implements Trace {
        final SpatialTakeoverStateMachine spatial = new SpatialTakeoverStateMachine();
        long command;
        boolean sing;
        SpatialTakeoverStateMachine.Choice prior = spatial.choice();
        public void step(int a) {
            switch (a % 8) {
                case 0 -> { if (!sing) { command++; spatial.requestSpatial(); } }
                case 1 -> { sing = !sing; command++; spatial.singChanged(sing); }
                case 2 -> { prior = spatial.choice(); spatial.exit(++command); }
                case 3 -> { if (spatial.restore(command, prior, true, sing)) command++; }
                case 4 -> spatial.expireSpatial(1, 1, command, command, sing);
                case 5 -> spatial.clear();
                default -> spatial.acknowledgeSpatial(true, sing, command, command, a < 200,
                        true, a % 2 == 0 ? "ACTIVE" : "FAILED");
            }
        }
        public void verify() {
            var choice = spatial.choice();
            long pending = spatial.pendingSpatialCommand(command, sing);
            check(!spatial.expireSpatial(2, 1, command, command, sing)
                    && !spatial.expireSpatial(1, 1, command - 1, command, sing), "stale timeout");
            check(spatial.acknowledgeSpatial(true, sing, command - 1, command, true, true, "FAILED")
                    == SpatialTakeoverStateMachine.Receipt.IGNORED, "stale acknowledgment");
            check(choice.equals(spatial.choice()) && pending == spatial.pendingSpatialCommand(command, sing)
                    && (!spatial.pending() || spatial.manual() && !sing)
                    && !(spatial.failedSpatial() && spatial.manual()), "spatial state drift");
        }
        public void settle() {
            spatial.singChanged(false);
            spatial.requestSpatial();
            check(spatial.expireSpatial(1, 1, ++command, command, false)
                    && spatial.failedSpatial() && !spatial.manual(), "takeover timeout did not release");
            spatial.requestSpatial();
            check(spatial.acknowledgeSpatial(true, false, ++command, command, true, true, "ACTIVE")
                    == SpatialTakeoverStateMachine.Receipt.ACTIVE && !spatial.pending(), "fresh request wedged");
        }
    }

    private static final class OverrideTrace implements Trace {
        final SelectionOverrideStateMachine selection = new SelectionOverrideStateMachine();
        final SpatialTakeoverStateMachine spatial = new SpatialTakeoverStateMachine();
        long token;
        long nextWindow = 10L;
        long excludedWindow = 1L;
        long usbEpoch = 1L;
        boolean automatic = true, interactive = true;
        public void step(int a) {
            var prior = selection.capture(spatial, 1);
            switch (a % 16) {
                case 0 -> { if (interactive) selection.select(Mode.HIGH, 44100, prior); }
                case 1 -> { if (interactive && automatic) selection.select(null, 0, null); }
                case 2 -> selection.invalidate();
                case 3 -> { selection.changeSing(true); selection.forceStereo(Mode.HIGH, prior); }
                case 4 -> { selection.cancelSingReload(); selection.changeSing(false); selection.restorePin(automatic, interactive); }
                case 5 -> {
                    // Attempt confirm BEFORE source replacement (must NEVER be allowed while QUEUED!)
                    if (selection.reloadStage() == ReloadStage.QUEUED) {
                        check(!selection.canAdmitReplacementPeriod(nextWindow + 1, false)
                                        && !selection.canConfirm(selection.token(), nextWindow + 1),
                                "P2-5: QUEUED reload must never admit or confirm a preload period");
                    } else if (selection.reloadStage() == ReloadStage.SOURCE_REPLACED) {
                        // Excluded window and pre-replacement timeline must NEVER admit or confirm
                        check(!selection.canAdmitReplacementPeriod(excludedWindow, false)
                                        && !selection.canAdmitReplacementPeriod(nextWindow + 1, true)
                                        && !selection.canConfirm(selection.token(), excludedWindow),
                                "P2-5: excluded window or old timeline must never confirm reload");
                        long freshWin = ++nextWindow;
                        check(selection.canAdmitReplacementPeriod(freshWin, false), "fresh replacement window admitted");
                        selection.claimReplacementWindow(freshWin);
                        check(!selection.canAdmitReplacementPeriod(freshWin + 1, false),
                                "concurrent repeat preload blocked while replacement window is claimed");
                        check(selection.canConfirm(selection.token(), freshWin), "claimed replacement window confirms");
                        selection.confirm();
                    }
                }
                case 6 -> { if (!selection.awaiting()) selection.settled(); }
                case 7 -> {
                    if (!selection.corrected(1) && !selection.awaiting()) {
                        selection.correct(1, prior);
                        if ((a & 32) != 0) {
                            check(selection.refundQueuedCorrection() && !selection.corrected(1),
                                    "deferred preload must restore its claim");
                            selection.rollback(prior);
                            selection.correct(1, prior);
                        }
                    }
                    check(selection.awaiting() || selection.corrected(1), "correction budget");
                }
                case 8 -> { interactive = !interactive; selection.reconcilePolicy(automatic, interactive); }
                case 9 -> { automatic = !automatic; selection.reconcilePolicy(automatic, interactive); }
                case 10 -> selection.dropPin();
                case 11 -> {
                    if (selection.awaiting()) {
                        boolean wasSing = selection.singReload(selection.token());
                        var expectedPin = selection.capture(spatial, 1).pin();
                        boolean expiredSing = selection.expire(selection.token(), automatic, interactive);
                        check(expiredSing == wasSing, "expire(token) Sing classification mismatch");
                        if (wasSing) {
                            selection.changeSing(false);
                            selection.clearTarget();
                            if (interactive && expectedPin.kind() == PlaybackSession.ControlMode.MANUAL) {
                                check(selection.overrideState() == PlaybackSession.ControlMode.MANUAL
                                                && selection.manualMode() == expectedPin.mode(),
                                        "Sing reload timeout must preserve prior manual pin when interactive menu is ON");
                            }
                        }
                    }
                }
                case 12 -> {
                    // Transition QUEUED -> SOURCE_REPLACED with excluded pre-replacement windows
                    if (selection.reloadStage() == ReloadStage.QUEUED) {
                        excludedWindow = ++nextWindow;
                        check(selection.markSourceReplaced(selection.token(), Set.of(excludedWindow)),
                                "QUEUED reload transitions cleanly to SOURCE_REPLACED");
                        check(!selection.refundQueuedCorrection(), "committed preload cannot be refunded");
                    }
                }
                case 13 -> {
                    // Bounded USB correction per (session, window, policyEpoch)
                    if (!selection.awaiting() && !selection.usbCorrected(1L, excludedWindow, usbEpoch)) {
                        selection.beginUsbCorrection(1L, excludedWindow, usbEpoch, prior);
                        check(selection.usbCorrected(1L, excludedWindow, usbEpoch), "USB correction budget recorded");
                        if ((a & 32) != 0) {
                            check(!selection.refundQueuedCorrection() && !selection.usbCorrected(1L, excludedWindow, usbEpoch),
                                    "deferred USB claim must be reusable without flagging a stale preload");
                            selection.rollback(prior);
                        }
                    }
                }
                case 14 -> usbEpoch++;
                default -> selection.reset();
            }
        }
        public void verify() {
            check(selection.token() >= token && !selection.current(selection.token() - 1)
                    && (!selection.awaiting() || selection.switching()), "reload token or switching drift");
            check(selection.awaiting() == (selection.reloadStage() != ReloadStage.NONE),
                    "awaiting must match ReloadStage != NONE");
            check(selection.manualRateHz() == 0 || selection.manualMode() == Mode.HIGH, "orphan rate pin");
            if (!interactive) {
                check(selection.overrideState() == PlaybackSession.ControlMode.NATIVE,
                        "manual/bypass override leaked while interactive menu is disabled");
            }
            if (!automatic) {
                check(selection.overrideState() != PlaybackSession.ControlMode.NATIVE_BYPASS,
                        "native bypass leaked while automatic selection is disabled");
            }
            token = selection.token();
        }
        public void settle() {
            selection.expire();
            check(!selection.current(token) && !selection.switching() && selection.manualMode() == null
                    && selection.reloadStage() == ReloadStage.NONE,
                    "reload did not retire");
            selection.restorePin(automatic, interactive);
            check(selection.overrideState() == PlaybackSession.ControlMode.NATIVE,
                    "expired or dropped pin resurrected by Sing restorePin");
            selection.newDecision();
            check(!selection.corrected(1), "correction budget never renewed");
        }
    }

    private static final class WatchdogTrace implements Trace {
        final HostReloadWatchdogStateMachine watchdog = new HostReloadWatchdogStateMachine();
        long sessionId = 1L;
        long latestToken = 0L;
        boolean latestCurrent;
        long staleTimerId = 0L;
        long staleToken = 0L;
        long staleSession = 1L;

        public void step(int a) {
            switch (a % 9) {
                case 0, 1 -> {
                    // Issue new reload token and arm watchdog (simulates normal & nested inner requests)
                    if (watchdog.isArmed()) {
                        staleTimerId = watchdog.current().timerId();
                        staleToken = watchdog.current().reloadToken();
                        staleSession = watchdog.current().sessionId();
                    }
                    latestToken++;
                    latestCurrent = true;
                    var d = watchdog.arm(sessionId, latestToken, 10L, true);
                    check(d.armedNewTimer() && watchdog.isArmed()
                                    && watchdog.current().reloadToken() == latestToken,
                            "current reload must arm watchdog");
                }
                case 2, 3 -> {
                    // Outer/stale reload tries to arm AFTER newer token already armed -> MUST NOT cancel newer!
                    var before = watchdog.current();
                    long oldToken = Math.max(1L, latestToken - 1L);
                    var d = watchdog.arm(sessionId, oldToken, 10L, false);
                    check(!d.armedNewTimer() && d.cancelTimerId() == 0L && java.util.Objects.equals(before, watchdog.current()),
                            "P2-7: stale reload cancelled or disturbed active watchdog");
                    if (before != null && oldToken < before.reloadToken()) {
                        var dRace = watchdog.arm(sessionId, oldToken, 10L, true);
                        check(!dRace.armedNewTimer() && java.util.Objects.equals(before, watchdog.current()),
                                "P2-7: strictly older same-session token cannot supersede newer watchdog");
                    }
                }
                case 4 -> {
                    // Stale timeout fires -> MUST NOT clear newer armed timer!
                    if (staleTimerId > 0L) {
                        var before = watchdog.current();
                        boolean fired = watchdog.onTimeoutFired(staleTimerId, staleSession, staleToken, 10L);
                        boolean matched = before != null && before.timerId() == staleTimerId
                                && before.sessionId() == staleSession && before.reloadToken() == staleToken;
                        check(fired == matched, "stale timeout firing mismatch");
                        if (!matched) check(java.util.Objects.equals(before, watchdog.current()),
                                "stale timeout cleared newer watchdog");
                    }
                }
                case 5 -> {
                    // Current reload confirmed -> cancelIfNotCurrent disarms cleanly
                    latestCurrent = false;
                    var before = watchdog.current();
                    long cancelled = watchdog.cancelIfNotCurrent(false);
                    check((before != null) == (cancelled != 0L) && !watchdog.isArmed(),
                            "resolved reload must disarm watchdog");
                }
                case 6 -> {
                    // Current timeout fires on host hang -> disarms cleanly
                    var before = watchdog.current();
                    if (before != null) {
                        check(watchdog.onTimeoutFired(before.timerId(), before.sessionId(), before.reloadToken(), before.queueId())
                                        && !watchdog.isArmed(),
                                "active watchdog timeout must fire and disarm");
                        latestCurrent = false;
                    }
                }
                case 7 -> {
                    // Session bump (song switch)
                    sessionId++;
                    latestToken = 0L;
                    latestCurrent = false;
                    watchdog.cancelIfNotCurrent(false);
                }
                default -> {
                    // cancelMatching with stale token must NOT disturb active watchdog
                    var before = watchdog.current();
                    if (before != null && before.reloadToken() > 1L) {
                        check(watchdog.cancelMatching(before.sessionId(), before.reloadToken() - 1L, before.queueId()) == 0L
                                        && java.util.Objects.equals(before, watchdog.current()),
                                "stale cancelMatching disturbed newer watchdog");
                    }
                }
            }
        }
        public void verify() {
            if (latestCurrent && latestToken > 0L) {
                check(watchdog.isArmed() && watchdog.current().sessionId() == sessionId
                                && watchdog.current().reloadToken() == latestToken,
                        "active unresolved reload lost its watchdog");
            }
        }
        public void settle() {
            long tok = ++latestToken;
            var d = watchdog.arm(sessionId, tok, 10L, true);
            check(d.armedNewTimer() && watchdog.isArmed(), "liveness arm");
            check(watchdog.onTimeoutFired(d.startTimerId(), sessionId, tok, 10L) && !watchdog.isArmed(),
                    "liveness timeout expiration");
            watchdog.cancelAll();
            check(!watchdog.isArmed(), "liveness teardown");
        }
    }

    private static final class SessionTrace implements Trace {
        final PlaybackSession session = new PlaybackSession();
        final SingFadeGateStateMachine gate = new SingFadeGateStateMachine();
        final List<Long> seen = new ArrayList<>();
        long ticket;
        int starting;
        boolean active;
        boolean reenter;
        SessionTrace() {
            session.addListener(s -> {
                if (reenter) {
                    reenter = false;
                    session.invalidateSelectionPolicy();
                }
            });
            session.addListener(s -> seen.add(s.revision));
        }
        public void step(int a) {
            switch (a % 8) {
                case 0, 1 -> { reenter = (a & 8) != 0; session.invalidateSelectionPolicy(); }
                case 2 -> {
                    int owner = a % 3;
                    long t = gate.reserveMic(owner);
                    check((t != 0) == (!active && (starting == 0 || owner == 2) && ticket == 0),
                            "exclusive mic grant scoped to the current player");
                    if (t != 0) ticket = t;
                }
                case 3 -> { gate.releaseMic(ticket); ticket = 0; }
                case 4 -> { gate.beginStart(1); starting++; }
                case 5 -> { gate.endStart(1); starting = Math.max(0, starting - 1); }
                case 6 -> { gate.onPhaseObserved(1, true); active = true; ticket = 0; }
                default -> { gate.onPhaseObserved(1, false); active = false; }
            }
            gate.releaseMic(ticket - 1);
            if (ticket != 0) check(gate.holdsMic(ticket), "stale release stole mic");
        }
        public void verify() {
            check(seen.size() == session.snapshot().revision, "every commit published");
            for (int i = 0; i < seen.size(); i++)
                if (seen.get(i) != i + 1L) throw new AssertionError("reentrant publication out of order");
            check(gate.isActive() == active && gate.micReserved() == (ticket != 0), "receipt ownership");
        }
        public void settle() {
            gate.cancelAll();
            active = false;
            starting = 0;
            ticket = gate.reserveMic();
            check(ticket != 0, "teardown clears reservations");
            session.invalidateSelectionPolicy();
            verify();
        }
    }

    private static final class WakeTrace implements Trace {
        final PolicyReconciliationStateMachine work = new PolicyReconciliationStateMachine();
        // Equal host objects still own independent handler queues.
        final Object[] players = {new String("player"), new String("player")};
        final PolicyReconciliationStateMachine.Ticket[] queued = new PolicyReconciliationStateMachine.Ticket[2];
        final int[] revision = new int[2], applied = new int[2];

        void wake(int i) {
            revision[i]++;
            var ticket = work.request(players[i]);
            check((ticket != null) == (queued[i] == null), "one handler post per player");
            if (ticket != null) queued[i] = ticket;
        }
        void run(int i, boolean invalidate, boolean reenter) {
            var ticket = queued[i];
            if (ticket == null) return;
            check(work.start(ticket), "pending player must own its wake");
            int sampled = revision[i];
            if (reenter) wake(i);
            if (invalidate) revision[i]++;
            if (sampled == revision[i]) applied[i] = sampled;
            boolean retry = work.finish(ticket, invalidate);
            check(retry == (invalidate || reenter), "lost or redundant repair");
            if (!retry) queued[i] = null;
        }
        public void step(int a) {
            int i = a & 1;
            switch ((a >> 1) % 5) {
                case 0, 1 -> wake(i);
                case 2 -> {
                    var old = queued[i];
                    work.clear();
                    queued[0] = queued[1] = null;
                    wake(i);
                    if (old != null) check(!work.start(old), "cancelled wake cannot steal a new ticket");
                }
                default -> run(i, (a & 16) != 0, (a & 32) != 0);
            }
        }
        public void verify() {
            for (int i = 0; i < 2; i++) check(applied[i] <= revision[i], "future policy applied");
        }
        public void settle() {
            int first = revision[0] & 1;
            wake(first); wake(1 - first);
            run(1 - first, false, false); run(first, false, false);
            for (int i = 0; i < 2; i++)
                check(applied[i] == revision[i] && queued[i] == null, "independent queues converge in either order");
        }
    }

    private static final class SingFadeGateTrace implements Trace {
        final SingFadeGateStateMachine gate = new SingFadeGateStateMachine();
        final Set<Long> oracle = new java.util.HashSet<>();
        long generation;
        public void step(int a) {
            long id = 1L + ((a / 9) % 6);
            boolean wasActive = !oracle.isEmpty();
            long sample = gate.beginObservation(id);
            long other = gate.beginObservation(20);
            check(gate.isCurrentObservation(id, sample), "independent sample order changed ownership");
            switch (a % 9) {
                case 0, 1 -> {
                    oracle.add(id);
                    boolean edge = gate.onPhaseObserved(id, true);
                    check(edge == !wasActive, "entering active edge mismatch");
                }
                case 2 -> {
                    oracle.remove(id);
                    boolean edge = gate.onPhaseObserved(id, false);
                    check(edge == (wasActive && oracle.isEmpty()), "exiting active edge mismatch");
                }
                case 3 -> {
                    oracle.remove(id);
                    boolean edge = gate.onResetOrError(id);
                    check(!gate.isCurrentObservation(id, sample), "reset must fence stale phase");
                    check(edge == (wasActive && oracle.isEmpty()), "reset edge mismatch");
                }
                case 4 -> {
                    oracle.remove(id);
                    boolean edge = gate.cancelControl(id);
                    check(!gate.isCurrentObservation(id, sample), "cancel must fence stale phase");
                    check(edge == (wasActive && oracle.isEmpty()), "cancelControl edge mismatch");
                }
                case 5 -> {
                    // Priority check: MUST decline ONLY when priorityEnabled, !active, ownerMatched, idle, !planned, !started
                    boolean prio = (a & 8) != 0, matched = (a & 16) != 0, idle = (a & 32) != 0,
                            planned = (a & 64) != 0, started = (a & 128) != 0;
                    boolean expected = prio && oracle.isEmpty() && matched && idle && !planned && !started;
                    check(gate.shouldDeclineNewFade(prio, matched, idle, planned, started) == expected,
                            "Issue #3-A: priority decline predicate mismatch");
                }
                case 6 -> {
                    // Prune subset of live IDs (simulates GC of dead host controllers)
                    Set<Long> live = new java.util.HashSet<>();
                    for (long k = 1L; k <= 6L; k++) if (((a >>> (int) (k % 5)) & 1) != 0) live.add(k);
                    oracle.retainAll(live);
                    boolean edge = gate.pruneMissing(live);
                    check(edge == (wasActive && oracle.isEmpty()), "pruneMissing edge mismatch");
                }
                default -> {
                    oracle.clear();
                    boolean edge = gate.cancelAll();
                    check(!gate.isCurrentObservation(id, sample), "teardown must fence stale phase");
                    check(edge == wasActive, "cancelAll edge mismatch");
                }
            }
            if (a % 9 < 6) check(gate.isCurrentObservation(20, other), "foreign observation invalidated");
            gate.beginObservation(id);
            check(!gate.isCurrentObservation(id, sample), "newer phase must supersede older phase");
        }
        public void verify() {
            check(gate.isActive() == !oracle.isEmpty() && gate.activeCount() == oracle.size()
                            && gate.generation() >= generation,
                    "Issue #3-B: multi-controller fade gate diverged from oracle");
            for (long k = 1L; k <= 6L; k++) {
                check(gate.owns(k) == oracle.contains(k), "owns(" + k + ") diverged");
            }
            generation = gate.generation();
        }
        public void settle() {
            // Overlap liveness: A active, B active, B resets -> A stays active; A finishes -> inactive!
            gate.cancelAll();
            oracle.clear();
            gate.beginStart(10L);
            long sample = gate.beginObservation(10L);
            gate.cancelControl(10L);
            gate.beginStart(10L);
            gate.endStart(10L, sample);
            check(gate.reserveMic(10L) == 0, "cancelled callback cannot end a new controller start");
            gate.endStart(10L);
            check(gate.onPhaseObserved(10L, true) && !gate.onPhaseObserved(11L, true), "overlap enter");
            check(!gate.onResetOrError(11L) && gate.isActive() && gate.owns(10L) && !gate.owns(11L),
                    "Issue #3-B liveness: B reset cannot unlock A");
            check(gate.onPhaseObserved(10L, false) && !gate.isActive(), "A completion unlocks cleanly");
        }
    }

    private static final class FallbackTrace implements Trace {
        final SingProcessorFallbackStateMachine fault = new SingProcessorFallbackStateMachine();
        final SingProcessorFallbackStateMachine.Deadline deadline = new SingProcessorFallbackStateMachine.Deadline();
        final Throwable error = new IllegalStateException("test");
        long now, since = -1, lastPass = -1, gen = 1L;
        int passes = 1, completedPasses = 0;
        boolean shortTail;
        public void step(int a) {
            now += (a + 1) * 15L;
            switch (a % 9) {
                case 0 -> {
                    deadline.reset();
                    gen++;
                    passes = (a % 3 == 0) ? 1 : (a % 3 == 1) ? 2 : 4;
                    deadline.beginWork(gen, passes);
                    since = -1; lastPass = -1; completedPasses = 0;
                    shortTail = a > 120;
                    fault.enable();
                }
                case 1 -> { fault.flush(); fault.resetStream(); }
                case 2 -> {
                    long token = fault.getGeneration();
                    boolean first = fault.getPending() == null;
                    fault.latch(error);
                    check(fault.getGeneration() == token + (first ? 1 : 0), "duplicate fatal receipt");
                }
                case 3 -> { deadline.progress(now); since = now; lastPass = now; completedPasses = 0; }
                case 4 -> check(!fault.report(true, false, true), "short tail killed microphone");
                case 5 -> fault.report(true, false, false);
                case 6 -> {
                    // Intermediate pass progress (current gen vs stale gen)
                    boolean stale = (a & 16) != 0;
                    int nextPass = completedPasses + 1;
                    boolean accepted = deadline.recordPassProgress(now, stale ? gen - 1L : gen, nextPass, passes);
                    boolean shouldAccept = !stale && passes > 1 && nextPass < passes;
                    check(accepted == shouldAccept, "pass progress acceptance mismatch");
                    if (accepted) {
                        completedPasses = nextPass;
                        if (since >= 0 && now >= since) lastPass = Math.max(lastPass, now);
                    }
                }
                default -> {
                    if (since < 0) { since = now; lastPass = now; }
                    long passBudget = shortTail ? 1000L : 4000L;
                    long totalBudget = shortTail ? (passes >= 4 ? 3500L : passes >= 2 ? 2000L : 1000L)
                            : (passes >= 4 ? 8000L : passes >= 2 ? 6000L : 4000L);
                    boolean due = (now - since >= totalBudget) || (now - lastPass >= passBudget);
                    check(deadline.expired(now, true, 0, 0, shortTail ? 9 : 10, shortTail, 10, passes, gen) == due,
                            "startup/multi-pass deadline mismatch");
                    if (due) {
                        check(deadline.getShortTailBypass() == shortTail, "wrong tail disposition");
                        deadline.reset();
                        deadline.beginWork(gen, passes);
                        since = -1; lastPass = -1; completedPasses = 0;
                    }
                }
            }
        }
        public void verify() {
            check(!fault.bypassing(fault.getGeneration() - 1, true) && !deadline.runnable(false, 9, 10)
                    && deadline.runnable(true, 9, 10) && deadline.runnable(false, 10, 10), "early startup or stale fault");
        }
        public void settle() {
            fault.flush();
            fault.enable();
            check(fault.getPending() == null && !fault.bypassing(fault.getGeneration(), true), "fault survived restart");
            for (int input : new int[]{9, 10}) {
                deadline.reset();
                long due = now + (input == 9 ? 1000 : 4000);
                check(!deadline.expired(now, true, 0, 0, input, true, 10)
                        && !deadline.expired(due - 1, true, 0, 0, input, true, 10)
                        && deadline.expired(due, true, 0, 0, input, true, 10), "bounded tail drain");
            }
        }
    }

    private static final class SingTrace implements Trace {
        final SingSessionStateMachine session = new SingSessionStateMachine();
        long token;
        long songSession = 1L;
        int retriesInEpisode;
        SingTrace() { session.enable(); session.runtimeChecked(true); }
        public void step(int a) {
            switch (a % 8) {
                case 0 -> {
                    session.setSeparationActive(!session.getSeparationActive());
                    if (!session.getSeparationActive()) retriesInEpisode = 0;
                }
                case 1 -> {
                    session.setTransitioning(!session.getTransitioning());
                    if (session.getTransitioning()) retriesInEpisode = 0;
                }
                case 2 -> session.cancelBackend();
                case 3 -> {
                    var action = session.playback(true, a < 128, false, songSession);
                    if (session.getTransitioning() || !session.getSeparationActive())
                        check(action != SingSessionStateMachine.Playback.REQUIRE_STEREO, "spurious stereo reload");
                    if (action == SingSessionStateMachine.Playback.REQUIRE_STEREO) {
                        if ((a & 16) != 0) {
                            check(session.playback(true, a < 128, false, songSession) == action,
                                    "rejected stale request cannot consume a retry");
                            break;
                        }
                        session.stereoDispatched(songSession);
                        retriesInEpisode++;
                        check(retriesInEpisode <= SingSessionStateMachine.MAX_STEREO_RETRIES,
                                "unbounded stereo switch retry loop on same Dolby session");
                    } else if (action == SingSessionStateMachine.Playback.STOP) {
                        session.setSeparationActive(false);
                        retriesInEpisode = 0;
                    }
                }
                case 4 -> {
                    // Track change to a new song or stereo playback resets retry budget.
                    if ((a & 1) == 0) { songSession++; retriesInEpisode = 0; }
                    else { session.playback(false, false, false, songSession); retriesInEpisode = 0; }
                }
                default -> {
                    boolean busy = a > 120;
                    var load = session.requestBackend(busy);
                    check((load == SingSessionStateMachine.Load.START) == (!session.getSeparationActive() && !busy),
                            "replacement during active processing or drain");
                }
            }
        }
        public void verify() {
            check(session.getGeneration() >= token && !session.current(session.getGeneration() - 1),
                    "stale backend completion");
            token = session.getGeneration();
        }
        public void settle() {
            // Repeated timeouts on the same Dolby session must terminate in STOP, never loop.
            session.setTransitioning(false);
            session.setSeparationActive(true);
            songSession++;
            var first = session.playback(true, true, false, songSession);
            check(first == SingSessionStateMachine.Playback.REQUIRE_STEREO, "initial stereo switch allowed");
            session.stereoDispatched(songSession - 1);
            check(session.playback(true, true, false, songSession) == first, "stale dispatch charged a new track");
            session.stereoDispatched(songSession);
            var second = session.playback(true, true, false, songSession);
            check(second == SingSessionStateMachine.Playback.STOP, "repeated Dolby timeout must STOP Sing");
            session.setSeparationActive(false);
            for (int i = 0; i < 30; i++) session.requestBackend(true);
            check(session.requestBackend(true) == SingSessionStateMachine.Load.DEFER, "unbounded drain polling");
            check(session.requestBackend(false) == SingSessionStateMachine.Load.START
                    && !session.getBackendDeferred() && !session.current(token), "deferred backend wedged");
            long last = session.getGeneration();
            session.close();
            check(!session.current(last) && !session.getModuleEnabled(), "backend installed after close");
        }
    }

    private static final class RouteTicketTrace implements Trace {
        long generation = 1L;
        UsbRoutePhaseStateMachine.Phase phase = UsbRoutePhaseStateMachine.Phase.STABLE;
        UsbRouteTicketStateMachine ticket = new UsbRouteTicketStateMachine(
                generation, UsbRoutePhaseStateMachine.Mode.EXCLUSIVE, false, false, true);
        boolean expectedDeferred;
        boolean pausedOrStopped;
        // Split "claim grant in enter()" and "consume grant in confirmDeferredPlay()" into separate steps
        // across BOTH VirtualSession (playing) and SystemTrack (pendingPlay) side-effect boundaries!
        long inFlightGrantSeq = 0L;
        int enteredCalls = 0;
        boolean virtualPlaying = false;
        boolean systemPendingPlay = false;

        public void step(int a) {
            switch (a % 11) {
                case 0 -> {
                    boolean setPending = ticket.recordConflictingPlay(false, true, phase, generation, Kind.CONTROLLED);
                    check(!setPending, "managed non-pending ticket stores deferred play internally");
                    if (!ticket.blocked() && !ticket.released()
                            && phase == UsbRoutePhaseStateMachine.Phase.STABLE
                            && ticket.generation() == generation) {
                        expectedDeferred = true;
                        pausedOrStopped = false;
                    }
                }
                case 1 -> {
                    ticket.onControl("pause");
                    expectedDeferred = false;
                    pausedOrStopped = true;
                    virtualPlaying = false;
                    systemPendingPlay = false;
                }
                case 2 -> {
                    ticket.onControl("stop");
                    expectedDeferred = false;
                    pausedOrStopped = true;
                    virtualPlaying = false;
                    systemPendingPlay = false;
                }
                case 3 -> ticket.onControl("setVolume");
                case 4 -> {
                    // Step A ONLY: enter write() claims grantSeq, does NOT yet run playSession / leave!
                    if (!ticket.blocked() && !ticket.released() && enteredCalls < 3) {
                        long claimed = ticket.enter(Kind.CONTROLLED, false, false, generation);
                        enteredCalls++;
                        boolean shouldClaim = expectedDeferred && ticket.generation() == generation;
                        check((claimed > 0L) == shouldClaim,
                                "write() claim mismatch: expected=" + shouldClaim + " got=" + claimed);
                        if (pausedOrStopped) check(claimed == 0L, "pause/stop must suppress claim");
                        if (claimed > 0L) inFlightGrantSeq = claimed;
                        expectedDeferred = false;
                    }
                }
                case 5 -> {
                    // Step B ONLY: delayed writer reaches session lock & verifies grant AFTER arbitrary interleaving!
                    if (inFlightGrantSeq > 0L) {
                        long grant = inFlightGrantSeq;
                        inFlightGrantSeq = 0L;
                        boolean ok = ticket.confirmDeferredPlay(grant, phase, generation);
                        if (pausedOrStopped || ticket.blocked() || ticket.released()
                                || phase != UsbRoutePhaseStateMachine.Phase.STABLE
                                || ticket.generation() != generation) {
                            check(!ok, "P1-2: invalidated deferred play grant MUST be rejected at session boundary");
                        }
                        if (ok) {
                            virtualPlaying = true;
                            systemPendingPlay = true;
                        }
                        // A grant can never be consumed twice!
                        check(!ticket.confirmDeferredPlay(grant, phase, generation), "deferred grant double-consumed");
                    }
                }
                case 6 -> {
                    // Step C: leave one in-flight call
                    if (enteredCalls > 0) {
                        if (inFlightGrantSeq > 0L && enteredCalls == 1) {
                            ticket.abortDeferredPlay(inFlightGrantSeq);
                            inFlightGrantSeq = 0L;
                        }
                        ticket.leave();
                        enteredCalls--;
                    }
                }
                case 7 -> {
                    if (!ticket.blocked() && !ticket.released() && enteredCalls < 3) {
                        long claimed = ticket.enter(Kind.CONTROLLED, true, false, generation);
                        check(claimed == 0L, "explicit play() call must not double-trigger deferred play");
                        ticket.leave();
                        expectedDeferred = false;
                        pausedOrStopped = false;
                    }
                }
                case 8 -> {
                    ticket.revokeAdmission();
                    expectedDeferred = false;
                }
                case 9 -> {
                    generation++;
                    phase = (a & 0x20) == 0 ? UsbRoutePhaseStateMachine.Phase.QUIESCING
                            : UsbRoutePhaseStateMachine.Phase.STABLE;
                    expectedDeferred = false;
                }
                default -> {
                    ticket.markReleased();
                    expectedDeferred = false;
                    virtualPlaying = false;
                    systemPendingPlay = false;
                }
            }
        }
        public void verify() {
            if (ticket.blocked() || ticket.released()) {
                check(!ticket.deferredPlay() && ticket.activeDeferredSeq() == 0L,
                        "blocked or released ticket retained deferredPlay");
            }
            if (pausedOrStopped) {
                check(!virtualPlaying && !systemPendingPlay,
                        "P1-2: paused/stopped session reopened by stale deferred play");
            }
            check(ticket.inFlight() == enteredCalls, "ticket in-flight count diverged");
        }
        public void settle() {
            while (enteredCalls > 0) {
                if (inFlightGrantSeq > 0L) {
                    ticket.abortDeferredPlay(inFlightGrantSeq);
                    inFlightGrantSeq = 0L;
                }
                ticket.leave();
                enteredCalls--;
            }
            long g = ++generation;
            var fresh = new UsbRouteTicketStateMachine(g, UsbRoutePhaseStateMachine.Mode.EXCLUSIVE, false, false, true);
            fresh.recordConflictingPlay(false, true, UsbRoutePhaseStateMachine.Phase.STABLE, g, Kind.CONTROLLED);
            check(fresh.deferredPlay(), "conflicting cold-start play must be preserved");
            long grant = fresh.enter(Kind.CONTROLLED, false, false, g);
            check(grant > 0L && !fresh.deferredPlay(), "first post-release write claims deferred grant");
            check(fresh.confirmDeferredPlay(grant, UsbRoutePhaseStateMachine.Phase.STABLE, g),
                    "uninterrupted deferred grant confirms cleanly");
            fresh.leave();
            // Interleaved pause between claim and confirm MUST reject confirm!
            fresh.recordConflictingPlay(false, true, UsbRoutePhaseStateMachine.Phase.STABLE, g, Kind.CONTROLLED);
            long racedGrant = fresh.enter(Kind.CONTROLLED, false, false, g);
            fresh.onControl("pause");
            check(racedGrant > 0L && !fresh.confirmDeferredPlay(racedGrant, UsbRoutePhaseStateMachine.Phase.STABLE, g),
                    "P1-2 liveness: pause between enter and playSession rejects stale grant");
            fresh.leave();
        }
    }

    private static final class RouteTrace implements Trace {
        final UsbRoutePhaseStateMachine route = new UsbRoutePhaseStateMachine();
        int creating, calls, late;
        boolean trusted;
        long obsEpoch;
        public void step(int a) {
            long token = route.generation();
            var before = route.actual();
            switch (a % 14) {
                case 0 -> { route.beginCreation(); creating++; }
                case 1 -> { if (creating > 0) { route.finishCreation(); creating--; } }
                case 2 -> { route.enter(); calls++; }
                case 3 -> { if (calls > 0) { route.leave(); calls--; } }
                case 4 -> route.start(token);
                case 5 -> route.commit(token);
                case 6 -> route.fail(token, "error");
                case 7 -> { route.lateOwner(); late++; }
                case 8 -> { if (late > 0) { route.releaseLateOwner(); late--; } }
                case 9 -> {
                    route.observationLost();
                    trusted = false;
                    obsEpoch++;
                }
                case 10 -> {
                    // Confirm quiet baseline with current epoch vs stale epoch
                    if ((a & 32) != 0 && obsEpoch > 0L) {
                        route.confirmQuietBaseline(obsEpoch - 1L); // stale epoch MUST NOT restore trusted!
                    } else {
                        route.confirmQuietBaseline(obsEpoch);
                        trusted = true;
                    }
                }
                default -> route.request(UsbRoutePhaseStateMachine.Mode.values()[a % 3]);
            }
            if (creating + calls > 0) check(before == route.actual(), "route changed under in-flight operation");
        }
        public void verify() {
            long stale = route.generation() - 1;
            var phase = route.phase();
            route.fail(stale, "stale");
            check(!route.start(stale) && !route.commit(stale) && route.phase() == phase
                    && route.idle() == (creating + calls == 0)
                    && route.trustedBaseline() == trusted
                    && route.requireQuiet() == (!trusted || route.desired() == UsbRoutePhaseStateMachine.Mode.SYSTEM_MIXER)
                    && route.awaitingLateRelease() == (late > 0 && phase == UsbRoutePhaseStateMachine.Phase.STABLE),
                    "route phase, baseline, or owner drift");
        }
        public void settle() {
            while (creating-- > 0) route.finishCreation();
            while (calls-- > 0) route.leave();
            while (late-- > 0) route.releaseLateOwner();
            // Cold-start fresh machine MUST require quiet baseline until confirmed!
            var cold = new UsbRoutePhaseStateMachine();
            cold.request(UsbRoutePhaseStateMachine.Mode.EXCLUSIVE);
            check(!cold.trustedBaseline() && cold.requireQuiet(),
                    "U3 liveness: cold-start EXCLUSIVE requires quiet baseline");
            cold.confirmQuietBaseline(cold.observationEpoch());
            check(cold.trustedBaseline() && !cold.requireQuiet(),
                    "U3 liveness: quiet baseline clears EXCLUSIVE requireQuiet");
            long token = route.request(UsbRoutePhaseStateMachine.Mode.NATIVE);
            if (route.phase() != UsbRoutePhaseStateMachine.Phase.STABLE)
                check(route.start(token) && route.commit(token), "native handback blocked");
            route.close();
            route.fail(token, "late");
            check(route.actual() == UsbRoutePhaseStateMachine.Mode.NATIVE
                    && route.phase() == UsbRoutePhaseStateMachine.Phase.CLOSED && !route.trustedBaseline(),
                    "terminal route reopened");
        }
    }

    private static final class MixerTrace implements Trace {
        final UsbMixerConversionStateMachine mixer = new UsbMixerConversionStateMachine();
        final List<Long> leases = new ArrayList<>();
        int owners;
        boolean enabled;
        public void step(int a) {
            switch (a % 7) {
                case 0 -> enabled = !enabled;
                case 1, 2 -> { if (enabled) leases.add(mixer.reserve()); }
                case 3 -> {
                    if (leases.isEmpty()) return;
                    long token = leases.remove(a % leases.size());
                    check(mixer.finish(token) && !mixer.finish(token), "duplicate creation receipt");
                    if (a < 128) owners++;
                }
                case 4 -> { if (owners > 0) owners--; }
                case 5 -> {
                    check(mixer.beginMixer() && !mixer.beginRefresh() && mixer.dirty(), "lost mixer callback");
                    mixer.endMixer();
                }
                default -> {
                    check(mixer.beginRefresh(), "refresh stuck");
                    mixer.beginPass();
                    check(!mixer.dirty() && !mixer.beginRefresh() && mixer.dirty(), "lost reentrant refresh");
                    mixer.endRefresh();
                }
            }
        }
        public void verify() {
            check(!mixer.finish(-1) && mixer.inFlight() == leases.size()
                    && mixer.releasable(enabled, owners) == (!enabled && leases.isEmpty() && owners == 0),
                    "premature converter retirement");
        }
        public void settle() {
            for (long token : leases) check(mixer.finish(token), "lost creation");
            check(mixer.releasable(false, 0), "mixer failed to retire");
        }
    }

    private static final class BadgeTrace implements Trace {
        final SingBadgeAvoidanceStateMachine badge = new SingBadgeAvoidanceStateMachine();
        final Set<Integer> glowing = new java.util.HashSet<>();
        boolean enabled;
        long enabledSeq = -1L;
        public void step(int a) {
            int id = a % 5;
            switch (a % 8) {
                case 0, 1 -> { glowing.add(id); badge.nativeGlow(id, true); }
                case 2 -> { glowing.remove(id); badge.nativeGlow(id, false); }
                case 3 -> {
                    boolean wasEnabled = enabled;
                    enabled = true;
                    badge.modeChanged(true);
                    if (!wasEnabled) {
                        long seq = badge.state().sequence();
                        check(seq > enabledSeq, "new Sing ON session must advance sequence");
                        enabledSeq = seq;
                    }
                }
                case 4 -> { enabled = false; badge.modeChanged(false); }
                case 5 -> badge.seek();
                case 6 -> badge.cooldown(badge.state().sequence());
                default -> { badge.reset(); glowing.clear(); enabled = false; }
            }
        }
        public void verify() {
            var state = badge.state();
            check(!badge.cooldown(state.sequence() - 1) && state.equals(badge.state())
                    && state.enabled() == enabled && (state.active() || !enabled && glowing.isEmpty())
                    && (!enabled || state.sequence() == enabledSeq),
                    "visible native pill lost its slot or ON session sequence drifted");
        }
        public void settle() {
            badge.modeChanged(false);
            for (int id : glowing) badge.nativeGlow(id, false);
            badge.cooldown(badge.state().sequence());
            check(!badge.state().active(), "badge held after final glow");
        }
    }

    private enum ClockFactUpdate {
        BUFFERING_ON,
        BUFFERING_OFF,
        BUF_OFFSET_SMALL,
        BUF_OFFSET_HUGE,
        LAT_OFFSET_SMALL,
        LAT_OFFSET_HUGE,
        LAT_OFFSET_NEGATIVE
    }

    private static void testSingClockAndMenuMaterialPolicies() {
        // 1. SingClockOffsetPolicy: 2,000 order-independence & overflow/clamp property trials
        checks += InvariantFuzzRunner.verifyOrderIndependence(
                "sing-clock-offset-order",
                0xC10C4L,
                500,
                4,
                rng -> {
                    List<ClockFactUpdate> updates = new ArrayList<>(3);
                    updates.add(rng.nextBoolean() ? ClockFactUpdate.BUFFERING_ON : ClockFactUpdate.BUFFERING_OFF);
                    updates.add(rng.nextBoolean() ? ClockFactUpdate.BUF_OFFSET_SMALL : ClockFactUpdate.BUF_OFFSET_HUGE);
                    int latPick = rng.nextInt(3);
                    updates.add(latPick == 0 ? ClockFactUpdate.LAT_OFFSET_SMALL
                            : latPick == 1 ? ClockFactUpdate.LAT_OFFSET_HUGE : ClockFactUpdate.LAT_OFFSET_NEGATIVE);
                    return updates;
                },
                updates -> {
                    SingClockOffsetPolicy.Snapshot s = SingClockOffsetPolicy.Snapshot.ZERO;
                    for (ClockFactUpdate u : updates) {
                        s = switch (u) {
                            case BUFFERING_ON -> s.withBuffering(true);
                            case BUFFERING_OFF -> s.withBuffering(false);
                            case BUF_OFFSET_SMALL -> s.withBufferingOffsetUs(240_000L);
                            case BUF_OFFSET_HUGE -> s.withBufferingOffsetUs(Long.MAX_VALUE - 10L);
                            case LAT_OFFSET_SMALL -> s.withLatencyOffsetUs(85_000L);
                            case LAT_OFFSET_HUGE -> s.withLatencyOffsetUs(Long.MAX_VALUE - 10L);
                            case LAT_OFFSET_NEGATIVE -> s.withLatencyOffsetUs(-50_000L);
                        };
                    }
                    long raw = 1_500_000L;
                    long adj = s.adjustPositionUs(raw);
                    check(adj >= 0L && adj <= raw, "Adjusted positive position escaped [0, raw]");
                    check(s.adjustPositionUs(-100L) == -100L && s.adjustPositionUs(0L) == 0L,
                            "Non-positive raw positions must remain untouched");
                    if (!s.buffering()) {
                        check(s.effectiveOffsetUs() == s.latencyOffsetUs(),
                                "bufferingOffsetUs leaked while buffering=false");
                    }
                    return adj;
                });

        // 2. MenuMaterialStatePolicy: 2,000 randomized capability probe priority & bound trials
        DeterministicRng rng = new DeterministicRng(0x61A55L);
        MenuMaterialStatePolicy.KifraneiStyle[] styles = {
            null,
            MenuMaterialStatePolicy.KifraneiStyle.BOTTOM_BAR,
            MenuMaterialStatePolicy.KifraneiStyle.MORE_MENU,
            MenuMaterialStatePolicy.KifraneiStyle.NO_FROST
        };
        int[] sdks = {26, 29, 31, 33, 34, 36};
        for (int i = 0; i < 2000; i++) {
            int sdk = sdks[rng.nextInt(sdks.length)];
            boolean hw = rng.nextBoolean();
            boolean prefs = rng.nextBoolean();
            boolean healthy = rng.nextBoolean();
            boolean backdrop = rng.nextBoolean();
            int blur = rng.nextIntRange(-20, 80);
            boolean miuix = rng.nextBoolean();
            Integer amColor = rng.nextBoolean() ? 0xFF1C1C1E : null;
            boolean glassOn = rng.nextBoolean();
            int diff = rng.nextIntRange(-50, 180);
            boolean clear = rng.nextBoolean();
            MenuMaterialStatePolicy.KifraneiStyle kif = styles[rng.nextInt(styles.length)];
            MenuMaterialStatePolicy.Probe probe = new MenuMaterialStatePolicy.Probe(
                    sdk, hw, prefs, healthy, backdrop, blur, miuix, amColor, glassOn, diff, clear, kif);
            MenuMaterialStatePolicy.Decision d = MenuMaterialStatePolicy.resolve(probe);

            check(d.panelBlurDp() >= 0 && d.panelBlurDp() <= MenuMaterialStatePolicy.MAX_PANEL_BLUR_DP,
                    "panelBlurDp escaped [0, 24]");
            check(d.diffusionPercent() >= 0 && d.diffusionPercent() <= 100,
                    "diffusionPercent escaped [0, 100]");
            if (!glassOn) {
                check(d.tier() == (amColor != null
                                ? MenuMaterialStatePolicy.Tier.APPLE_MUSIC_BOTTOM_BAR
                                : MenuMaterialStatePolicy.Tier.UNAVAILABLE) && d.panelBlurDp() == 0,
                        "Liquid glass OFF must never select glass or Miuix");
            } else if (sdk >= 33 && hw && backdrop && kif != null) {
                check(d.tier() == MenuMaterialStatePolicy.Tier.AMPP_BOTTOM_BAR_GLASS
                        && d.kifraneiPopupGlassStyle() == kif
                        && d.clearMaterial() == (kif == MenuMaterialStatePolicy.KifraneiStyle.NO_FROST),
                        "Kifranei glass priority violated");
            } else if (sdk >= 33 && hw && prefs && healthy && backdrop) {
                check(d.tier() == MenuMaterialStatePolicy.Tier.AMPP_BOTTOM_BAR_GLASS
                        && d.kifraneiPopupGlassStyle() == null
                        && d.clearMaterial() == clear,
                        "AM++ native glass priority violated");
            } else if (miuix) {
                check(d.tier() == MenuMaterialStatePolicy.Tier.MIUIX_MENU, "Miuix fallback violated");
            } else if (amColor != null) {
                check(d.tier() == MenuMaterialStatePolicy.Tier.APPLE_MUSIC_BOTTOM_BAR,
                        "Apple Music fallback violated");
            } else {
                check(d.tier() == MenuMaterialStatePolicy.Tier.UNAVAILABLE, "Unavailable fallback violated");
            }
        }
    }

    // -------------------------------------------------------------------------
    // 10. UsbDacVolumeMemoryStateMachine 2,000+ randomized invariant fuzzing
    // -------------------------------------------------------------------------
    // Exercise the receipt boundary as well as the pure saved-volume table.
    // Each trace uses two same-model DACs and an in-memory coordinator.
    private static final class VolumeSyncTrace implements Trace {
        final DacIdentity[] dacs = {
                DacIdentity.of(0x1234, 0x5678, "DAC-A", "Acme", "Model A"),
                DacIdentity.of(0x1234, 0x5678, "DAC-B", "Acme", "Model B"),
                DacIdentity.of(0x1234, 0x5678, null, "Acme", "Model C+")
        };
        static final int[] SCALES = {15, 25, 30};
        UsbDacVolumeSyncStateMachine sync = new UsbDacVolumeSyncStateMachine();
        Map<String, RememberedVolume> disk = new java.util.LinkedHashMap<>();
        Map<String, UsbDacVolumeSyncStateMachine.PendingIntent> expectedUnverified = new java.util.LinkedHashMap<>();
        boolean diskFileExists;
        boolean rememberEnabled = true;
        long nowMs = 1_000L;

        VolumeSyncTrace() {
            sync.onDiskLoaded(LoadStatus.MISSING, Collections.emptyMap());
        }

        public void step(int a) {
            nowMs += 10L;
            int idx = a % dacs.length;
            DacIdentity dac = dacs[idx];
            int scale = SCALES[(a / 7) % SCALES.length];
            switch ((a / 3) % 9) {
                case 0, 1, 2 -> {
                    int val = (a / 24) % 4 == 0 ? 0 : (a / 24) % 4 == 1 ? 2 : (a / 24) % 4 == 2 ? (scale / 3) : (scale - 2);
                    boolean muted = val == 0;
                    boolean diskUnreadable = (a & 0x40) != 0;
                    boolean writeFails = (a & 0x20) != 0;
                    boolean deleteFails = (a & 0x80) != 0;
                    CommitPlan plan = sync.stageCommit(dac, CommitSource.EXPLICIT_SLIDER, rememberEnabled, true, val, scale, muted, nowMs);
                    if (!rememberEnabled) {
                        check(plan.refused() && !plan.needsDiskReload() && plan.snapshotToSave() == null,
                                "rememberEnabled=false must refuse commit cleanly");
                        return;
                    }
                    if (plan.needsDiskReload()) {
                        if (diskUnreadable) {
                            sync.onSaveFailed(dac, val, scale, muted);
                            expectedUnverified.put(dac.storageKey(), new UsbDacVolumeSyncStateMachine.PendingIntent(val, scale, muted));
                            return;
                        }
                        sync.onDiskLoaded(diskFileExists ? LoadStatus.LOADED : LoadStatus.MISSING, disk);
                        expectedUnverified.clear();
                        plan = sync.stageCommit(dac, CommitSource.EXPLICIT_SLIDER, true, true, val, scale, muted, nowMs);
                    }
                    check(!plan.refused() && plan.snapshotToSave() != null, "synced valid commit must produce plan");
                    for (String tomb : sync.tombstonesSnapshot()) {
                        if (!tomb.equals(dac.storageKey())) {
                            check(!plan.snapshotToSave().containsKey(tomb),
                                    "tombstoned DAC resurrected during another DAC's save");
                        }
                    }
                    for (String diskKey : disk.keySet()) {
                        if (!diskKey.equals(dac.storageKey()) && !sync.tombstonesSnapshot().contains(diskKey)) {
                            check(plan.snapshotToSave().containsKey(diskKey),
                                    "unrelated persisted DAC lost during commit merge");
                        }
                    }
                    if (!writeFails) {
                        disk = new java.util.LinkedHashMap<>(plan.snapshotToSave());
                        diskFileExists = true;
                        sync.onSaveSucceeded(plan.snapshotToSave());
                    } else {
                        int otherDiskEntries = (int) disk.keySet().stream().filter(k -> !k.equals(dac.storageKey())).count();
                        boolean allowPurge = sync.onSaveFailed(dac, val, scale, muted);
                        if (otherDiskEntries > 0) {
                            check(!allowPurge, "Issue #2: write failure for one DAC must never allow purging other DACs");
                        }
                        if (allowPurge && !deleteFails) {
                            disk.clear();
                            diskFileExists = false;
                            sync.onWholeFilePurged();
                        }
                    }
                }
                case 3 -> {
                    sync = new UsbDacVolumeSyncStateMachine();
                    sync.onDiskReadFailed();
                    expectedUnverified.clear();
                    check(!sync.diskSynced(), "startup read failure leaves diskSynced false");
                    CommitPlan blocked = sync.stageCommit(dac, CommitSource.EXPLICIT_SLIDER, true, true, 5, 15, false, nowMs);
                    check(blocked.needsDiskReload() && blocked.snapshotToSave() == null,
                            "Issue #7: unreadable store must refuse blind overwrite");
                }
                case 4 -> {
                    // Disk recovers in-process (reconciles pending unverified intents by normalized ratio!)
                    if (!sync.diskSynced()) {
                        sync.onDiskLoaded(diskFileExists ? LoadStatus.LOADED : LoadStatus.MISSING, disk);
                        for (var entry : expectedUnverified.entrySet()) {
                            RememberedVolume loaded = disk.get(entry.getKey());
                            var intent = entry.getValue();
                            if (loaded != null && UsbDacVolumeMemoryStateMachine.isStrictlyLower(
                                    intent.value(), intent.max(), intent.muted(), loaded)) {
                                check(sync.tombstonesSnapshot().contains(entry.getKey()),
                                        "P2-4: louder disk entry MUST be tombstoned after unreadable-store low intent");
                            }
                        }
                        expectedUnverified.clear();
                    } else {
                        sync = new UsbDacVolumeSyncStateMachine();
                        sync.onDiskLoaded(diskFileExists ? LoadStatus.LOADED : LoadStatus.MISSING, disk);
                    }
                }
                case 5 -> {
                    Map<String, RememberedVolume> flush = sync.stageTombstoneFlush();
                    if (flush != null && (a & 0x10) == 0) {
                        for (String tomb : sync.tombstonesSnapshot()) {
                            check(!flush.containsKey(tomb), "tombstone flush must strip tombstoned key");
                        }
                        disk = new java.util.LinkedHashMap<>(flush);
                        diskFileExists = true;
                        sync.onSaveSucceeded(flush);
                    }
                }
                case 6 -> {
                    disk.clear();
                    diskFileExists = false;
                    expectedUnverified.clear();
                    sync.onClearSucceeded();
                }
                case 7 -> rememberEnabled = !rememberEnabled;
                default -> {
                    RestoreDecision d = sync.resolveInitialLevel(dac, scale, true, false, rememberEnabled, false);
                    if (!rememberEnabled || sync.tombstonesSnapshot().contains(dac.storageKey())) {
                        check(d.level() == 1 && !d.restoredFromMemory(), "tombstoned or disabled DAC must stay unseen 1/max");
                    }
                }
            }
        }

        public void verify() {
            for (DacIdentity dac : dacs) {
                if (sync.tombstonesSnapshot().contains(dac.storageKey())) {
                    RestoreDecision d = sync.resolveInitialLevel(dac, 15, true, false, true, false);
                    check(d.level() == 1, "tombstoned DAC leaked remembered level");
                }
            }
        }

        public void settle() {
            if (!sync.diskSynced()) {
                sync.onDiskLoaded(diskFileExists ? LoadStatus.LOADED : LoadStatus.MISSING, disk);
                expectedUnverified.clear();
            }
            Map<String, RememberedVolume> flush = sync.stageTombstoneFlush();
            if (flush != null) {
                disk = new java.util.LinkedHashMap<>(flush);
                diskFileExists = true;
                sync.onSaveSucceeded(flush);
            }
            check(!sync.hasPendingTombstones() && sync.pendingIntentsSnapshot().isEmpty() && sync.diskSynced(),
                    "sync failed to converge");
        }
    }

    private static final class VolumeEchoTrace implements Trace {
        final UsbVolumeEchoStateMachine echo = new UsbVolumeEchoStateMachine();
        long lease = 1L;
        Object route = "usb-1";
        int max = 15;
        int dacValue = 9;
        int systemBaseline = 8;
        boolean explicitUserAction;

        public void step(int a) {
            switch (a % 10) {
                case 0, 1 -> {
                    // Plugin automatic restore write (up or down) with delayed readback
                    int target = (a % 2 == 0) ? 9 : 1;
                    int before = systemBaseline;
                    boolean immediate = (a & 0x20) != 0;
                    int after = immediate ? target : before;
                    echo.onWriteAttempt(lease, route, 0, max, before, target, true, after, false, true);
                    dacValue = target;
                    systemBaseline = after;
                    explicitUserAction = false;
                }
                case 2 -> {
                    // Delayed echo arriving at target -> MUST be ABSORB_BASELINE_ONLY and clear writeSuppressed
                    var pending = echo.pendingWrite();
                    if (pending != null) {
                        int target = pending.targetLevel();
                        int prev = systemBaseline;
                        var dec = echo.observeSameRoute(lease, route, 0, max, prev, target, false);
                        if (prev != target) {
                            check(dec.kind() == ObservationKind.ABSORB_BASELINE_ONLY && dec.writeSuppressedCleared(),
                                    "P1-3: exact delayed echo must be absorbed baseline-only and clear writeSuppressed");
                            check(!echo.writeSuppressed() && echo.pendingWrite() == null,
                                    "P1-3: target arrival clears pending write");
                        }
                        systemBaseline = target;
                    }
                }
                case 3 -> {
                    // Partial upward progress toward target -> MUST be absorbed without raising dacValue
                    var pending = echo.pendingWrite();
                    if (pending != null && pending.lastObservedLevel() + 1 < pending.targetLevel()) {
                        int mid = pending.lastObservedLevel() + 1;
                        var dec = echo.observeSameRoute(lease, route, 0, max, systemBaseline, mid, false);
                        check(dec.kind() == ObservationKind.ABSORB_BASELINE_ONLY && !dec.writeSuppressedCleared(),
                                "P1-3: intermediate upward step toward target must be absorbed");
                        systemBaseline = mid;
                    }
                }
                case 4 -> {
                    // Real user Volume DOWN before upward echo (moves away from target -> NORMAL!)
                    if (systemBaseline > 0) {
                        int next = systemBaseline - 1;
                        var pending = echo.pendingWrite();
                        var dec = echo.observeSameRoute(lease, route, 0, max, systemBaseline, next, next == 0);
                        boolean couldBeDownEcho = pending != null && pending.lastObservedLevel() > pending.targetLevel()
                                && next == pending.targetLevel() && !(next == 0 && pending.targetLevel() > 0);
                        check((dec.kind() == ObservationKind.ABSORB_BASELINE_ONLY) == couldBeDownEcho,
                                "P1-3: real user Volume DOWN classification mismatch");
                        if (dec.kind() == ObservationKind.NORMAL) {
                            dacValue = Math.max(0, dacValue - 1);
                            explicitUserAction = true;
                        }
                        systemBaseline = next;
                    }
                }
                case 5 -> {
                    // Real user Volume UP (exceeds 60% cap ONLY when not absorbed as pending echo!)
                    if (systemBaseline < max) {
                        int next = systemBaseline + 1;
                        var pending = echo.pendingWrite();
                        var dec = echo.observeSameRoute(lease, route, 0, max, systemBaseline, next, false);
                        boolean couldBeUpEcho = pending != null && pending.lastObservedLevel() < pending.targetLevel()
                                && next <= pending.targetLevel();
                        check((dec.kind() == ObservationKind.ABSORB_BASELINE_ONLY) == couldBeUpEcho,
                                "P1-3: Volume UP echo vs real step mismatch");
                        if (dec.kind() == ObservationKind.NORMAL) {
                            dacValue = Math.min(max, dacValue + 1);
                            explicitUserAction = true;
                        }
                        systemBaseline = next;
                    }
                }
                case 6 -> {
                    // Duplicate broadcast at unchanged baseline -> NORMAL no-op, pending preserved
                    var before = echo.pendingWrite();
                    var dec = echo.observeSameRoute(lease, route, 0, max, systemBaseline, systemBaseline, false);
                    check(dec.kind() == ObservationKind.NORMAL && java.util.Objects.equals(before, echo.pendingWrite()),
                            "unchanged duplicate poll must not clear pending write");
                }
                case 7 -> {
                    // Explicit mute while positive write pending -> never absorbed as echo!
                    var dec = echo.observeSameRoute(lease, route, 0, max, systemBaseline, 0, true);
                    if (echo.pendingWrite() == null) {
                        check(dec.kind() == ObservationKind.NORMAL, "mute with positive target must be NORMAL");
                    }
                    systemBaseline = 0;
                    dacValue = 0;
                }
                case 8 -> {
                    // Route swap invalidates pending write
                    route = "usb-" + ((a % 3) + 1);
                    echo.clear();
                }
                default -> {
                    // Lease change clears pending write
                    lease++;
                    echo.clear();
                }
            }
        }

        public void verify() {
            if (!explicitUserAction && echo.pendingWrite() != null && echo.pendingWrite().automatic()) {
                check(dacValue <= echo.pendingWrite().targetLevel(),
                        "P1-3: automatic sync raised DAC above target without user action");
            }
            if (!echo.writeSuppressed()) {
                check(echo.pendingWrite() == null, "cleared writeSuppressed cannot retain pending write");
            }
        }

        public void settle() {
            echo.clear();
            echo.onWriteAttempt(lease, route, 0, 15, 8, 9, true, 8, false, true);
            check(echo.writeSuppressed() && echo.pendingWrite() != null, "delayed 8->9 write tracked");
            var absorbed = echo.observeSameRoute(lease, route, 0, 15, 8, 9, false);
            check(absorbed.kind() == ObservationKind.ABSORB_BASELINE_ONLY && absorbed.writeSuppressedCleared()
                    && !echo.writeSuppressed(), "8->9 delayed echo absorbed and aligned");
            var realUp = echo.observeSameRoute(lease, route, 0, 15, 9, 10, false);
            check(realUp.kind() == ObservationKind.NORMAL, "9->10 real user step after echo allowed");
        }
    }

    private static final class VolumeReceiptTrace implements Trace, UsbVolume.SystemVolume {
        final DacIdentity[] ids = {
                DacIdentity.of(0x1234, 0x5678, "ABC/1", "", "Twin"),
                DacIdentity.of(0x1234, 0x5678, "ABC_1", "", "Twin") };
        final int[] saved = {-1, -1};
        final UsbDacVolumeCoordinator memory = new UsbDacVolumeCoordinator(null, true, false, () -> 1L);
        long now;
        int index = 5;
        boolean enabled = true;
        public UsbVolume.Reading read() { return new UsbVolume.Reading(1L, "USB", 0, 15, index, index == 0); }
        public void write(int value, java.util.function.BooleanSupplier current) { index = value; }

        public void step(int a) {
            int owner = a % 2;
            now += 1_000_000_000L;
            int event = (a / 2) % 8;
            var id = ids[owner];
            var volume = new UsbVolume(() -> now);
            volume.beginTrack(1L);
            index = (a / 16) % 16;
            var prior = volume.update(this, null, 0, () -> true);
            check(prior.value == index && prior.muted == (index == 0), "direct absolute startup sync");
            long epoch = memory.epoch();
            int target = (index + 3) % 16;
            if (event == 3) volume.beginTrack(2L);
            if (event == 4) {
                memory.clearAll(null);
                java.util.Arrays.fill(saved, -1);
            }
            if (event == 5) memory.updatePolicy(enabled = !enabled, false);
            var gesture = prior.command(epoch);
            var next = volume.update(this, gesture, target, () -> true);
            boolean verified = event != 6;
            float gain = event == 7 ? (next.muted ? 1f : 0f) : (next.muted ? 0f : Math.max(0.01f, next.ratio()));
            boolean committed = memory.recordLiveCommit(id, verified, fact(prior), fact(next),
                    fact(gesture), target, false, null, gesture.commandEpoch, gain, null);
            boolean allowed = enabled && (event == 0 || event == 1 || event == 2);
            check(committed == allowed, "slider receipt commit mismatch: event=" + event + " got=" + committed);
            if (allowed) saved[owner] = target;
        }

        private Level fact(UsbVolume.View v) { return new Level(v.token, v.value, v.max, v.muted); }

        public void verify() {
            for (int i = 0; i < ids.length; i++) {
                var decision = memory.resolveInitialLevel(ids[i], 15, true, false);
                boolean seen = enabled && saved[i] >= 0;
                check(decision.restoredFromMemory() == seen
                        && decision.level() == (seen ? saved[i] : 1),
                        "user receipt crossed a serial number or policy generation");
            }
        }
        public void settle() {
            memory.clearAll(null);
            memory.updatePolicy(true, false);
            check(memory.rememberedCount() == 0 && !memory.resolveInitialLevel(ids[0], 15, true, false).restoredFromMemory(),
                    "clear did not reset remembered entries");
        }
    }

    private enum DacMemOp {
        USER_SLIDER_COMMIT,
        USER_STEP_COMMIT,
        USER_TAIL_MUTE,
        POLLUTION_AUTO_OR_DRAIN,
        POLLUTION_UNVERIFIED_OWNER,
        POLLUTION_NONZERO_TAIL,
        RESOLVE_AND_VERIFY,
        TOGGLE_REMEMBER,
        TOGGLE_CAP,
        CLEAR_ALL
    }

    private record DacMemAction(
            DacMemOp op,
            int dacIndex,
            int value,
            int max,
            boolean routeKnown,
            boolean userOrSystemMuted) {}

    private static final class DacMemModel {
        static final int[] SCALES = {5, 15, 25, 30, 50, 100};
        final UsbDacVolumeMemoryStateMachine machine = new UsbDacVolumeMemoryStateMachine();
        final List<DacIdentity> dacs = new ArrayList<>();
        final Map<String, RememberedVolume> oracle = new java.util.LinkedHashMap<>();
        boolean rememberEnabled = true;
        boolean capAt60 = true;
        long clockMs = 1_000L;

        DacMemModel() {
            // 40 distinct DACs (> MAX_REMEMBERED_DACS=32) plus slot 0 reserved as permanently unseen probe
            for (int i = 0; i < 40; i++) {
                String serial = (i % 3 == 0) ? ("SN-" + i + "-A9") : (i % 3 == 1 ? "000000" : null);
                dacs.add(DacIdentity.of(0x1200 + i, 0x3400 + i, serial, "Mfg-" + i, "DAC-" + i));
            }
        }

        void evictOracle() {
            while (oracle.size() > UsbDacVolumeMemoryStateMachine.MAX_REMEMBERED_DACS) {
                String oldestKey = null;
                long oldestTs = Long.MAX_VALUE;
                for (Map.Entry<String, RememberedVolume> e : oracle.entrySet()) {
                    if (oldestKey == null || e.getValue().updatedAtMs() < oldestTs) {
                        oldestKey = e.getKey();
                        oldestTs = e.getValue().updatedAtMs();
                    }
                }
                if (oldestKey == null) break;
                oracle.remove(oldestKey);
            }
        }
    }

    private static void testUsbDacVolumeMemoryInvariants() {
        // Identity sanitization & anonymous stub isolation
        check(DacIdentity.of(0, 0, "ABC123", "Fixture", "Mock DAC") == null,
                "anonymous stub (0:0) must produce null DacIdentity");
        check(DacIdentity.of(-1, 0, "ABC123", "Fixture", "Mock DAC") == null,
                "non-positive VID/PID must produce null DacIdentity");
        DacIdentity withSerial = DacIdentity.of(0x1234, 0x5678, "  SN-99A ", "Fiio", "KA13");
        check(withSerial != null && "sn:1234:5678:SN-99A".equals(withSerial.storageKey()),
                "valid serial produces sn: key");
        for (String badSerial : new String[]{null, "", "   ", "00000000", "unknown", "UNKNOWN", "null", "ab\ncd", "a\u0000b"}) {
            DacIdentity fallback = DacIdentity.of(0x1234, 0x5678, badSerial, "Apple Inc.", "USB-C Dongle");
            check(fallback != null && "id2:1234:5678:Apple%20Inc.:USB-C%20Dongle".equals(fallback.storageKey()),
                    "invalid serial '" + badSerial + "' falls back to lossless id2: key");
        }
        // Injective lossless fingerprint guarantees: punctuation, trailing underscore, colon boundaries, and >64 chars
        DacIdentity dacPlain = DacIdentity.of(0x1234, 0x5678, null, "Acme", "DAC");
        DacIdentity dacPlus = DacIdentity.of(0x1234, 0x5678, null, "Acme", "DAC+");
        DacIdentity dacUnder = DacIdentity.of(0x1234, 0x5678, null, "Acme", "DAC_");
        DacIdentity dacColonA = DacIdentity.of(0x1234, 0x5678, null, "A:B", "C");
        DacIdentity dacColonB = DacIdentity.of(0x1234, 0x5678, null, "A", "B:C");
        String prefix64 = "X".repeat(64);
        DacIdentity dacLongA = DacIdentity.of(0x1234, 0x5678, null, "Acme", prefix64 + "A");
        DacIdentity dacLongB = DacIdentity.of(0x1234, 0x5678, null, "Acme", prefix64 + "B");
        check(!dacPlain.storageKey().equals(dacPlus.storageKey())
                && !dacPlain.storageKey().equals(dacUnder.storageKey())
                && !dacPlus.storageKey().equals(dacUnder.storageKey())
                && !dacColonA.storageKey().equals(dacColonB.storageKey())
                && !dacLongA.storageKey().equals(dacLongB.storageKey()),
                "lossless id2 keys must never alias distinct serial-less DAC models");
        // Legacy ambiguous id: records from v1.7.0 must be rejected on load and never auto-restore
        UsbDacVolumeMemoryStateMachine legacyCheck = new UsbDacVolumeMemoryStateMachine();
        Map<String, RememberedVolume> mixed = new java.util.LinkedHashMap<>();
        mixed.put("id:1234:5678:Acme:DAC", new RememberedVolume(12, 15, false, 100L, "DAC+"));
        mixed.put(withSerial.storageKey(), new RememberedVolume(10, 15, false, 200L, "KA13"));
        mixed.put(dacPlus.storageKey(), new RememberedVolume(12, 15, false, 300L, "DAC+"));
        legacyCheck.loadEntries(mixed);
        check(legacyCheck.count() == 2 && legacyCheck.lookup(dacPlain) == null
                && legacyCheck.lookup(withSerial) != null && legacyCheck.lookup(dacPlus) != null,
                "legacy ambiguous id: entries rejected while sn: and id2: retained");
        check(legacyCheck.resolveInitialLevel(dacPlain, 15, true, false, true, false).level() == 1,
                "unseen DAC never inherits volume from DAC+ or legacy id: entry");

        // U1: Incomplete or placeholder serial-less descriptors return null and cannot be stored/loaded
        check(DacIdentity.of(0x1234, 0x5678, null, null, null) == null
                        && DacIdentity.of(0x1234, 0x5678, null, "Acme", "") == null
                        && DacIdentity.of(0x1234, 0x5678, null, "", "DAC Pro") == null
                        && DacIdentity.of(0x1234, 0x5678, null, "unknown", "DAC Pro") == null
                        && DacIdentity.of(0x1234, 0x5678, null, "Acme", "null") == null,
                "U1: incomplete or placeholder serial-less descriptors must return null");
        check(!UsbDacVolumeMemoryStateMachine.isValidStorageKey("id2:1234:5678::")
                        && !UsbDacVolumeMemoryStateMachine.isValidStorageKey("id2:1234:5678:Acme:")
                        && !UsbDacVolumeMemoryStateMachine.isValidStorageKey("id2:1234:5678::DAC")
                        && !UsbDacVolumeMemoryStateMachine.isValidStorageKey("id2:1234:5678:unknown:DAC"),
                "U1: ambiguous/incomplete id2 storage keys rejected");
        // Monotonic persistence identity refinement: upgrades null/fallback -> serial, never downgrades
        DacIdentity fullProd = DacIdentity.of(0x1234, 0x5678, null, "Acme", "DAC Pro");
        DacIdentity serialSame = DacIdentity.of(0x1234, 0x5678, "SER-9", "Acme", "DAC Pro");
        DacIdentity otherVid = DacIdentity.of(0x9999, 0x5678, "OTHER", "Other", "Other");
        check(DacIdentity.refine(null, serialSame).equals(serialSame), "null refines to recovered serial");
        check(DacIdentity.refine(null, fullProd).equals(fullProd), "null refines to recovered complete model");
        check(DacIdentity.refine(fullProd, null).equals(fullProd), "transient missing descriptors never downgrade");
        check(DacIdentity.refine(fullProd, serialSame).equals(serialSame), "fallback id2 refines to verified serial");
        check(DacIdentity.refine(serialSame, fullProd).equals(serialSame), "verified serial never downgrades to fallback");
        check(DacIdentity.refine(serialSame, null).equals(serialSame), "null observation never erases identity");
        check(DacIdentity.refine(serialSame, otherVid).equals(serialSame), "different VID/PID cannot overwrite identity");

        String shared = "0".repeat(64);
        check(!DacIdentity.of(1, 2, shared + "A", null, null).storageKey().equals(
                DacIdentity.of(1, 2, shared + "B", null, null).storageKey()), "long serials remain distinct");
        check(DacIdentity.of(0x10001, 2, "X", null, null) == null
                && DacIdentity.of(1, -1, "X", null, null) == null, "invalid IDs cannot wrap to another DAC");

        // Deterministic LRU > 32 eviction verification
        UsbDacVolumeMemoryStateMachine lru = new UsbDacVolumeMemoryStateMachine();
        List<DacIdentity> fifty = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            DacIdentity id = DacIdentity.of(0x2000 + i, 0x0001, "SER" + i, "V", "P" + i);
            fifty.add(id);
            check(lru.recordUserCommittedVolume(id, CommitSource.EXPLICIT_SLIDER, true, true, 7, 15, false, 1000L + i),
                    "commit DAC #" + i);
            check(lru.count() <= UsbDacVolumeMemoryStateMachine.MAX_REMEMBERED_DACS,
                    "LRU count never exceeds 32");
        }
        check(lru.count() == UsbDacVolumeMemoryStateMachine.MAX_REMEMBERED_DACS, "LRU capped at exactly 32");
        for (int i = 0; i < 18; i++) {
            check(lru.lookup(fifty.get(i)) == null, "oldest DAC #" + i + " evicted");
        }
        for (int i = 18; i < 50; i++) {
            check(lru.lookup(fifty.get(i)) != null, "newest DAC #" + i + " retained");
        }

        // 2,400 seeded randomized action sequences checking all 5 invariants
        checks += InvariantFuzzRunner.runSequences(
                "usb-dac-volume-memory",
                0xDAC01610L,
                2400,
                32,
                new InvariantFuzzRunner.ModelSpec<DacMemModel, DacMemAction>() {
                    @Override
                    public DacMemModel initialState(DeterministicRng rng) {
                        return new DacMemModel();
                    }

                    @Override
                    public DacMemAction randomAction(DacMemModel m, DeterministicRng rng) {
                        DacMemOp op = rng.pick(DacMemOp.values());
                        // Reserve index 0 as strictly unseen for commits so Unseen DAC Safety is always probed
                        int idx = (op == DacMemOp.RESOLVE_AND_VERIFY || op == DacMemOp.POLLUTION_AUTO_OR_DRAIN)
                                ? rng.nextInt(m.dacs.size())
                                : rng.nextIntRange(1, m.dacs.size() - 1);
                        int max = DacMemModel.SCALES[rng.nextInt(DacMemModel.SCALES.length)];
                        int val = rng.nextIntRange(0, max);
                        return new DacMemAction(op, idx, val, max, rng.nextBoolean(), rng.nextBoolean());
                    }

                    @Override
                    public DacMemModel step(DacMemModel m, DacMemAction a) {
                        DacIdentity id = m.dacs.get(a.dacIndex());
                        m.clockMs += 10L;
                        switch (a.op()) {
                            case USER_SLIDER_COMMIT, USER_STEP_COMMIT -> {
                                CommitSource src = a.op() == DacMemOp.USER_SLIDER_COMMIT
                                        ? CommitSource.EXPLICIT_SLIDER : CommitSource.CONFIRMED_USER_STEP;
                                boolean muted = a.value() == 0;
                                boolean changed = m.machine.recordUserCommittedVolume(
                                        id, src, m.rememberEnabled, true, a.value(), a.max(), muted, m.clockMs);
                                if (changed != m.rememberEnabled) {
                                    throw new AssertionError("Expected commit=" + m.rememberEnabled + " got " + changed);
                                }
                                if (m.rememberEnabled) {
                                    m.oracle.remove(id.storageKey());
                                    m.oracle.put(id.storageKey(), new RememberedVolume(
                                            a.value(), a.max(), muted, m.clockMs, id.displayName()));
                                    m.evictOracle();
                                }
                            }
                            case USER_TAIL_MUTE -> {
                                boolean changed = m.machine.recordUserCommittedVolume(
                                        id, CommitSource.EXPLICIT_TAIL_MUTE, m.rememberEnabled, true, 0, a.max(), true, m.clockMs);
                                if (changed != m.rememberEnabled) {
                                    throw new AssertionError("Expected explicit tail mute commit=" + m.rememberEnabled);
                                }
                                if (m.rememberEnabled) {
                                    m.oracle.remove(id.storageKey());
                                    m.oracle.put(id.storageKey(), new RememberedVolume(
                                            0, a.max(), true, m.clockMs, id.displayName()));
                                    m.evictOracle();
                                }
                            }
                            case POLLUTION_AUTO_OR_DRAIN -> {
                                RememberedVolume before = m.machine.lookup(id);
                                boolean changed = m.machine.recordUserCommittedVolume(
                                        id, CommitSource.AUTOMATIC_OR_SYSTEM, m.rememberEnabled, true,
                                        a.value(), a.max(), a.value() == 0, m.clockMs);
                                if (changed || !java.util.Objects.equals(before, m.machine.lookup(id))) {
                                    throw new AssertionError("AUTOMATIC_OR_SYSTEM polluted remembered volume");
                                }
                            }
                            case POLLUTION_UNVERIFIED_OWNER -> {
                                RememberedVolume before = m.machine.lookup(id);
                                boolean changed = m.machine.recordUserCommittedVolume(
                                        id, CommitSource.EXPLICIT_SLIDER, m.rememberEnabled, false,
                                        a.value(), a.max(), a.value() == 0, m.clockMs);
                                if (changed || !java.util.Objects.equals(before, m.machine.lookup(id))) {
                                    throw new AssertionError("Unverified owner polluted remembered volume");
                                }
                            }
                            case POLLUTION_NONZERO_TAIL -> {
                                RememberedVolume before = m.machine.lookup(id);
                                int nonZero = Math.max(1, a.value());
                                boolean changed = m.machine.recordUserCommittedVolume(
                                        id, CommitSource.EXPLICIT_TAIL_MUTE, m.rememberEnabled, true,
                                        nonZero, a.max(), false, m.clockMs);
                                if (changed || !java.util.Objects.equals(before, m.machine.lookup(id))) {
                                    throw new AssertionError("Non-zero tail drain polluted remembered volume");
                                }
                            }
                            case RESOLVE_AND_VERIFY -> {
                                RememberedVolume before = m.machine.lookup(id);
                                RestoreDecision d = m.machine.resolveInitialLevel(
                                        id, a.max(), a.routeKnown(), a.userOrSystemMuted(), m.rememberEnabled, m.capAt60);
                                // Anti-pollution: resolving (including capped restore or provisional 0) NEVER mutates memory
                                if (!java.util.Objects.equals(before, m.machine.lookup(id))) {
                                    throw new AssertionError("resolveInitialLevel mutated remembered volume");
                                }
                                verifyDecision(d, before, a.max(), a.routeKnown(), a.userOrSystemMuted(),
                                        m.rememberEnabled, m.capAt60);
                            }
                            case TOGGLE_REMEMBER -> m.rememberEnabled = !m.rememberEnabled;
                            case TOGGLE_CAP -> m.capAt60 = !m.capAt60;
                            case CLEAR_ALL -> {
                                int expected = m.oracle.size();
                                int removed = m.machine.clear();
                                m.oracle.clear();
                                if (removed != expected || m.machine.count() != 0) {
                                    throw new AssertionError("clear() mismatch: removed=" + removed + " expected=" + expected);
                                }
                            }
                        }
                        return m;
                    }

                    private void verifyDecision(
                            RestoreDecision d,
                            RememberedVolume saved,
                            int max,
                            boolean known,
                            boolean userOrSystemMuted,
                            boolean rememberEnabled,
                            boolean capAt60) {
                        if (d.max() != max || d.level() < 0 || d.level() > max) {
                            throw new AssertionError("RestoreDecision out of bounds: " + d);
                        }
                        if (!rememberEnabled || saved == null) {
                            // 1. Unseen DAC / disabled safety
                            int expected = (userOrSystemMuted || !known) ? 0 : 1;
                            if (d.level() != expected || d.restoredFromMemory()) {
                                throw new AssertionError("Unseen DAC safety violated: " + d + " expected=" + expected);
                            }
                            return;
                        }
                        if (userOrSystemMuted || saved.muted()) {
                            if (d.level() != 0 || d.pendingFirstProof() || !d.restoredFromMemory()
                                    || d.restoredMuted() != saved.muted()) {
                                throw new AssertionError("Muted restore violated: " + d);
                            }
                            return;
                        }
                        if (!known) {
                            if (d.level() != 0 || !d.pendingFirstProof()) {
                                throw new AssertionError("Unknown-route provisional zero violated: " + d);
                            }
                            return;
                        }
                        // 2. 60% Ceiling safety
                        if (capAt60) {
                            int cap = Math.max(1, (int) (max * 60L / 100L));
                            if (d.level() > cap) {
                                throw new AssertionError("60% ceiling violated: " + d.level() + " > " + cap);
                            }
                        }
                        // 3. Cross-scale non-amplification (floor never rounds up; clamps to 1 only when floor == 0)
                        if (d.level() > 1 && (long) d.level() * saved.max() > (long) saved.value() * max) {
                            throw new AssertionError("Cross-scale amplification: " + d.level() + "/" + max
                                    + " > " + saved.value() + "/" + saved.max());
                        }
                    }

                    @Override
                    public void checkInvariants(DacMemModel m, List<DacMemAction> history) {
                        // 5. LRU bound & oracle equality
                        if (m.machine.count() > UsbDacVolumeMemoryStateMachine.MAX_REMEMBERED_DACS) {
                            throw new AssertionError("LRU size exceeded 32: " + m.machine.count());
                        }
                        if (!m.machine.snapshot().equals(m.oracle)) {
                            throw new AssertionError("State machine diverged from LRU oracle");
                        }
                        // 1. Permanently unseen DAC #0 must ALWAYS stay <= 1
                        DacIdentity unseen = m.dacs.get(0);
                        RestoreDecision uKnown = m.machine.resolveInitialLevel(
                                unseen, 15, true, false, m.rememberEnabled, m.capAt60);
                        RestoreDecision uMuted = m.machine.resolveInitialLevel(
                                unseen, 15, true, true, m.rememberEnabled, m.capAt60);
                        RestoreDecision uUnknown = m.machine.resolveInitialLevel(
                                unseen, 15, false, false, m.rememberEnabled, m.capAt60);
                        if (uKnown.level() != 1 || uMuted.level() != 0 || uUnknown.level() != 0) {
                            throw new AssertionError("Unseen DAC probe failed: " + uKnown + ", " + uMuted + ", " + uUnknown);
                        }
                    }

                    @Override
                    public void checkLiveness(DacMemModel m, List<DacMemAction> history) {
                        // After clear(), every DAC returns to unseen 1/max startup safety
                        m.machine.clear();
                        m.oracle.clear();
                        for (int i = 0; i < 5; i++) {
                            RestoreDecision d = m.machine.resolveInitialLevel(
                                    m.dacs.get(i), 15, true, false, true, false);
                            if (d.level() != 1 || d.restoredFromMemory()) {
                                throw new AssertionError("Post-clear liveness failed for DAC " + i + ": " + d);
                            }
                        }
                    }
                },
                UsbDacVolumeMemoryStateMachine.class);
    }

    private record SignalPathState(InputFacts facts, SignalPathSnapshot snap, boolean outputPending) {}

    private static void testUsbSignalPathPolicyInvariants() {
        List<Integer> encodings = List.of(
                UsbSignalPathPolicy.PCM_16BIT, UsbSignalPathPolicy.PCM_24BIT_PACKED,
                UsbSignalPathPolicy.PCM_32BIT, UsbSignalPathPolicy.PCM_FLOAT);
        List<Integer> rates = List.of(44100, 48000, 88200, 96000, 176400, 192000);
        List<String> rateControls = List.of(
                "active_alt_get_cur_verified", "set_cur_verified",
                "fixed_descriptor_no_control", "fixed_descriptor_set_cur_unsupported:epipe", "");
        List<String> names = List.of(
                "CX31993 DAC", "FiiO KA13 /dev/bus/usb/001/042", "USB DAC Serial=SN998877", "");

        checks += InvariantFuzzRunner.runSequences(
                "usb-signal-path-policy",
                0x51A19A1L,
                2400,
                12,
                new InvariantFuzzRunner.ModelSpec<SignalPathState, InputFacts>() {
                    @Override
                    public SignalPathState initialState(DeterministicRng rng) {
                        InputFacts init = InputFacts.nonLive(true, true, false, false, false, false, false, null,
                                false, false, false, null, false, null, null, 0, false, false);
                        return new SignalPathState(init, UsbSignalPathPolicy.evaluate(init), false);
                    }

                    @Override
                    public InputFacts randomAction(SignalPathState s, DeterministicRng rng) {
                        int enc = rng.pick(encodings);
                        int rate = rng.pick(rates);
                        int uac = rng.nextInt(3); // 0, 1, 2
                        int targetBits = rng.pick(List.of(16, 24, 32));
                        int subslot = targetBits == 16 ? rng.pick(List.of(2, 4)) : rng.pick(List.of(3, 4));
                        boolean hasLive = rng.nextInt(3) != 0;
                        boolean ready = hasLive && rng.nextInt(5) != 0;
                        boolean spatial = rng.nextInt(5) == 0;
                        float sysGain = rng.pick(List.of(0f, 0.25f, 0.7f, 1f, 1f, 1f));
                        float trkGain = rng.pick(List.of(0.5f, 1f, 1f, 1f));
                        boolean volPresent = rng.nextInt(6) != 0;
                        boolean muted = rng.nextInt(7) == 0;
                        int volVal = muted ? 0 : rng.nextIntRange(0, 15);
                        boolean perfect = enc != UsbSignalPathPolicy.PCM_FLOAT && sysGain == 1f && trkGain == 1f
                                && (!volPresent || (!muted && volVal > 0)) && rng.nextInt(5) != 0;
                        boolean processed = !perfect || rng.nextInt(3) == 0;
                        String err = rng.nextInt(4) == 0 ? "DAC 候选时钟不支持 " + rate + " Hz SERIAL=X1 /DEV/BUS/USB/002/009" : null;
                        String closeNotice = rng.nextInt(4) == 0 ? "正在等待关闭 /dev/bus/usb/001/005" : null;
                        return new InputFacts(
                                rng.nextInt(12) != 0, rng.nextInt(12) != 0, rng.nextInt(6) != 0, rng.nextInt(8) == 0,
                                rng.nextInt(14) == 0, rng.nextInt(14) == 0, rng.nextInt(10) == 0, closeNotice,
                                rng.nextInt(8) != 0, rng.nextBoolean(), rng.nextInt(6) != 0, rng.pick(names),
                                rng.nextInt(10) == 0, "原生杜比旁路说明", spatial,
                                err, err != null ? rate : 0, err != null && rng.nextBoolean(), err != null && rng.nextBoolean(),
                                hasLive, rng.nextInt(8) == 0, ready, rng.nextInt(4) != 0,
                                rng.nextInt(4) != 0, rng.nextInt(4) != 0, rng.nextInt(7) == 0, rng.nextInt(7) == 0,
                                rate, 2, enc, rate, targetBits, subslot, uac, rng.pick(rateControls),
                                perfect, processed, rng.nextBoolean(), volPresent, muted, volVal,
                                sysGain, trkGain, rng.nextInt(5), rng.pick(List.of(120, 2500)), 120);
                    }

                    @Override
                    public SignalPathState step(SignalPathState prev, InputFacts f) {
                        SignalPathSnapshot a = UsbSignalPathPolicy.evaluate(f);
                        SignalPathSnapshot b = UsbSignalPathPolicy.evaluate(f);
                        if (!a.equals(b) || a.hashCode() != b.hashCode()) {
                            throw new AssertionError("UsbSignalPathPolicy must be deterministic");
                        }
                        var pres = UsbSignalPathPolicy.evaluatePresentation(f, !prev.outputPending);
                        if (!a.equals(pres.signalPath())) {
                            throw new AssertionError("evaluatePresentation diverged from evaluate");
                        }
                        assertTextRedacted(pres.message());
                        return new SignalPathState(f, a, !prev.outputPending);
                    }

                    private void assertTextRedacted(String s) {
                        if (s == null) throw new AssertionError("SignalPath string must not be null");
                        String lower = s.toLowerCase(java.util.Locale.ROOT);
                        if (lower.contains("/dev/bus/usb/") || lower.contains("serial=")) {
                            throw new AssertionError("Leaked USB bus path or serial: " + s);
                        }
                    }

                    private void assertNoLeakedSecrets(SignalPathSnapshot sp) {
                        for (String s : new String[]{
                                sp.headerBadge(), sp.deviceLine(), sp.inputPcmLine(), sp.dacNegotiationLine(),
                                sp.processingLine(), sp.volumePathLine(), sp.transportLine(), sp.detailNote()}) {
                            assertTextRedacted(s);
                        }
                    }

                    @Override
                    public void checkInvariants(SignalPathState st, List<InputFacts> history) {
                        InputFacts f = st.facts();
                        SignalPathSnapshot sp = st.snap();
                        assertNoLeakedSecrets(sp);

                        boolean liveStage = sp.stage() == Stage.PREPARING || sp.stage() == Stage.WAITING_INPUT
                                || sp.stage() == Stage.PAUSED || sp.stage() == Stage.DRAINING
                                || sp.stage() == Stage.TRANSFERRING;
                        if (sp.liveTransfer() != (sp.stage() == Stage.TRANSFERRING)) {
                            throw new AssertionError("liveTransfer must match TRANSFERRING stage: " + sp);
                        }
                        if (!liveStage) {
                            if (sp.bitExactSegment() || sp.liveTransfer()
                                    || !UsbSignalPathPolicy.UNCONFIRMED.equals(sp.dacNegotiationLine())
                                    || !UsbSignalPathPolicy.UNCONFIRMED.equals(sp.processingLine())
                                    || !UsbSignalPathPolicy.UNCONFIRMED.equals(sp.volumePathLine())
                                    || !UsbSignalPathPolicy.UNCONFIRMED.equals(sp.transportLine())) {
                                throw new AssertionError("Non-live stage retained stale stream fields: " + sp);
                            }
                        }
                        if (sp.bitExactSegment()) {
                            if (!sp.liveTransfer() || f.spatialRendering()
                                    || f.inputEncoding() == UsbSignalPathPolicy.PCM_FLOAT
                                    || !f.perfect() || f.processed()
                                    || f.systemGain() < 1f || f.trackGain() < 1f
                                    || (f.volumePresent() && (f.volumeMuted() || f.volumeValue() <= 0))) {
                                throw new AssertionError("False bitExactSegment claim for facts=" + f + " snap=" + sp);
                            }
                        }
                        if (liveStage && f.streamReady() && f.inputEncoding() == UsbSignalPathPolicy.PCM_FLOAT
                                && !f.spatialRendering()
                                && (!sp.processingLine().contains("Float → 整数") || !sp.processingLine().contains("非逐比特"))) {
                            throw new AssertionError("Float PCM must be explicitly labeled non-bit-exact: " + sp);
                        }
                        if (liveStage && f.streamReady() && f.uacVersion() == 1
                                && f.rateControl().startsWith("fixed_descriptor")
                                && (sp.dacNegotiationLine().contains("GET_CUR") || !sp.dacNegotiationLine().contains("固定描述符档位"))) {
                            throw new AssertionError("UAC1 fixed descriptor mislabeled: " + sp);
                        }
                        SignalPathSnapshot handoff = UsbSignalPathPolicy.withRouteNotice(
                                sp, "等待旧会话关闭 /dev/bus/usb/001/002 serial=Z", false);
                        assertNoLeakedSecrets(handoff);
                        if (handoff.liveTransfer() || handoff.bitExactSegment()
                                || !UsbSignalPathPolicy.UNCONFIRMED.equals(handoff.dacNegotiationLine())
                                || !UsbSignalPathPolicy.UNCONFIRMED.equals(handoff.inputPcmLine())) {
                            throw new AssertionError("Route override retained stale stream claims: " + handoff);
                        }
                    }

                    @Override
                    public void checkLiveness(SignalPathState finalState, List<InputFacts> history) {
                        InputFacts exactLive = new InputFacts(
                                true, true, true, false, false, false, false, null,
                                true, true, true, "CX31993 DAC", false, null, false, null, 0, false, false,
                                true, false, true, true, true, true, false, false,
                                96000, 2, UsbSignalPathPolicy.PCM_24BIT_PACKED,
                                96000, 24, 4, 2, "active_alt_get_cur_verified",
                                true, false, true, true, false, 10, 1f, 1f, 0, 120, 120);
                        SignalPathSnapshot live = UsbSignalPathPolicy.evaluate(exactLive);
                        if (live.stage() != Stage.TRANSFERRING || !live.liveTransfer() || !live.bitExactSegment()) {
                            throw new AssertionError("Valid exact live stream failed to reach TRANSFERRING/bitExact: " + live);
                        }
                        InputFacts detached = InputFacts.nonLive(
                                true, true, true, false, false, false, false, null,
                                false, false, false, null, false, null, null, 0, false, false);
                        SignalPathSnapshot empty = UsbSignalPathPolicy.evaluate(detached);
                        if (empty.stage() != Stage.NO_DEVICE || empty.liveTransfer()
                                || !UsbSignalPathPolicy.UNCONFIRMED.equals(empty.dacNegotiationLine())) {
                            throw new AssertionError("Detached state failed to clear stale path: " + empty);
                        }
                    }
                },
                UsbSignalPathPolicy.class);
    }

    private record BadgeTransitionAction(
            boolean secondSlot,
            boolean bumpSession,
            boolean singEnabled,
            boolean avoidanceActive,
            boolean nativeGlowVisible,
            boolean shown,
            boolean qualityYielding,
            boolean animationsEnabled,
            long advanceMs,
            boolean detachSlot) {}

    private static final class BadgeTransitionModel {
        final SingBadgeTransitionStateMachine machine = new SingBadgeTransitionStateMachine();
        final Object slotA = new Object();
        final Object slotB = new Object();
        long nowMs = 1_000L;
        long highWaterMs = 1_000L;
        long sessionSeq = 1L;
        boolean everSteadyInCurrentOn;
        boolean prevSingEnabled;
        boolean prevNativeGlow;
        SingBadgeTransitionStateMachine.Frame lastFrame = SingBadgeTransitionStateMachine.Frame.HIDDEN;
    }

    private record MicStep(int dt, boolean enabled, boolean shown, boolean focused, boolean animations) {}
    private record MicRun(long now, SingMicStateMachine state) {}

    private static void testMicMotion() {
        checks += InvariantFuzzRunner.runSequences("sing-mic", 0x51A6CAFE, 3200, 64,
                new InvariantFuzzRunner.ModelSpec<MicRun, MicStep>() {
                    public MicRun initialState(DeterministicRng rng) {
                        return new MicRun(0, SingMicStateMachine.REST);
                    }
                    public MicStep randomAction(MicRun m, DeterministicRng rng) {
                        int dt = switch (rng.nextInt(10)) {
                            case 0 -> -rng.nextInt(5000);
                            case 1 -> rng.nextInt(30000);
                            case 2 -> 1000;
                            default -> rng.nextInt(120);
                        };
                        return new MicStep(dt, rng.nextInt(14) != 0, rng.nextInt(8) != 0,
                                rng.nextInt(9) != 0, rng.nextInt(10) != 0);
                    }
                    public MicRun step(MicRun m, MicStep a) {
                        long t = Math.max(0, m.now + a.dt);
                        boolean ok = a.shown && a.focused && a.animations;
                        var old = m.state;
                        var f = old.sample(t, a.enabled, ok);
                        if (!f.equals(old.sample(t, a.enabled, a.animations && a.focused && a.shown))
                                || !f.equals(f.sample(t, a.enabled, ok))) throw new AssertionError("fact order or duplicate");
                        if (f.animating() != (a.enabled && ok)) throw new AssertionError("frame eligibility");
                        if (!a.enabled || (!ok && old.started() < 0)) {
                            if (f != SingMicStateMachine.REST) throw new AssertionError("reset or waiting for visibility");
                        } else if (old.started() < 0) {
                            if (f.started() != t || f.elapsed() != 0 || f.bodyScale() != 1 || f.scale() != 1)
                                throw new AssertionError("immediate native entry pose");
                        } else if (f.started() != old.started() || f.elapsed() != Math.max(old.elapsed(), t-old.started())) {
                            throw new AssertionError("session lost, stalled or rewound");
                        }
                        return new MicRun(t, f);
                    }
                    private boolean bounded(SingMicStateMachine.Pose p) {
                        return p.x() > 0 && p.x() < 36 && p.y() > 0 && p.y() < 36
                                && p.opacity() >= 0 && p.opacity() <= 1 && Math.abs(p.degrees()) <= 10;
                    }
                    public void checkInvariants(MicRun m, List<MicStep> history) {
                        var f = m.state;
                        long t = m.now;
                        float b = SingMicStateMachine.breath(t);
                        if (!(f.scale() >= 1 && f.scale() <= 1.15f
                                && f.bodyScale() >= .99f && f.bodyScale() <= 1.2f
                                && b >= 1 && b <= 1.15f && b == SingMicStateMachine.breath(t + 3000)
                                && b == SingMicStateMachine.breath(3000 - t)))
                            throw new AssertionError("breath bounds");
                        for (var s : SingMicStateMachine.Star.values()) {
                            var p = s.loop(t + s.delay);
                            int age = (int) (t % 2000);
                            int fade = s == SingMicStateMachine.Star.RIGHT ? 800 : 1000;
                            float alpha = age < fade ? (fade-age)/(float)fade : Math.max(0, (age-1020)/980f);
                            if (!p.equals(s.loop(t + s.delay + 2000)) || !(p.x() > 0 && p.x() < 36
                                    && p.y() > 0 && p.y() < 36 && p.scale() >= .5f && p.scale() <= 1.5f
                                    && p.opacity() >= 0 && p.opacity() <= 1 && Math.abs(p.degrees()) <= 10)
                                    || Math.abs(p.opacity() - alpha) > .00001f)
                                throw new AssertionError(s + " phase or bounds " + p);
                            var out = f.outgoing(s);
                            var in = f.incoming(s);
                            if (!(bounded(out) && out.scale() >= .5f && out.scale() <= 2)
                                    || (in != null && !(f.elapsed() > s.enter && f.elapsed() < 1000
                                    && bounded(in) && in.scale() >= .2f
                                    && in.scale() < 1.3f)))
                                throw new AssertionError("entry spring bounds");
                            if (f.elapsed() >= 1000 && !out.equals(s.loop(f.elapsed()-1000)))
                                throw new AssertionError("loop origin");
                        }
                    }
                    public void checkLiveness(MicRun m, List<MicStep> history) {
                        var active = m.state.sample(m.now, true, true);
                        long t = active.started() + active.elapsed();
                        var hidden = active.sample(t, true, false);
                        var resumed = hidden.sample(t + 5000, true, true);
                        if (hidden.animating() || !resumed.animating() || resumed.started() != active.started()
                                || resumed.elapsed() != active.elapsed() + 5000
                                || !resumed.equals(resumed.sample(active.started() - 1, true, true)))
                            throw new AssertionError("hidden callbacks or opening replay");
                        var off = hidden.sample(t, false, false);
                        var fresh = off.sample(t, true, true);
                        var star = SingMicStateMachine.Star.BOTTOM;
                        var loop = fresh.sample(t+1000, true, true);
                        if (off != SingMicStateMachine.REST || fresh.elapsed() != 0 || !fresh.animating()
                                || fresh.sample(t+999, true, true).incoming(star) == null
                                || loop.incoming(star) != null || !loop.outgoing(star).equals(star.loop(0))
                                || !loop.sample(t+60000, true, true).animating())
                            throw new AssertionError("disable, fresh entry or uninterrupted loop");
                    }
                }, SingMicStateMachine.class);
    }

    private static void testSingBadgeTransitionInvariants() {
        // Pure curve and analytical spring invariants across boundary and extreme inputs.
        check(SingBadgeTransitionStateMachine.easeIos(0.0) == 0f
                && SingBadgeTransitionStateMachine.easeIos(1.0) == 1f
                && Math.abs(SingBadgeTransitionStateMachine.easeIos(0.5) - 0.5f) < 1e-4f,
                "easeIos endpoints and midpoint");
        check(SingBadgeTransitionStateMachine.easeInOut(0.0) == 0f
                && SingBadgeTransitionStateMachine.easeInOut(1.0) == 1f
                && Math.abs(SingBadgeTransitionStateMachine.easeInOut(0.5) - 0.5f) < 1e-4f,
                "easeInOut endpoints and midpoint");
        float prevIos = 0f, prevInOut = 0f, prevExitScale = 1f;
        for (int i = 0; i <= 100; i++) {
            double u = i / 100.0;
            float e1 = SingBadgeTransitionStateMachine.easeIos(u);
            float e2 = SingBadgeTransitionStateMachine.easeInOut(u);
            float eSym = SingBadgeTransitionStateMachine.easeIos(1.0 - u);
            float exScale = SingBadgeTransitionStateMachine.exitScale(i * 5L);
            check(e1 >= prevIos - 1e-6f && e1 <= 1f && Math.abs((e1 + eSym) - 1f) < 1e-4f,
                    "easeIos monotonic and symmetric at u=" + u);
            check(e2 >= prevInOut - 1e-6f && e2 <= 1f, "easeInOut monotonic at u=" + u);
            check(exScale <= prevExitScale + 1e-6f && exScale >= SingBadgeTransitionStateMachine.EXIT_TARGET_SCALE - 1e-6f,
                    "exitScale monotonic shrink to 0.9");
            prevIos = e1;
            prevInOut = e2;
            prevExitScale = exScale;
        }
        check(Float.isFinite(SingBadgeTransitionStateMachine.springUnit(1_000_000_000L, 1, 300, 40))
                && Math.abs(SingBadgeTransitionStateMachine.exitScale(1_000_000_000L) - 0.9f) < 1e-5f
                && Math.abs(SingBadgeTransitionStateMachine.enterAlpha(1_000_000_000L) - 1f) < 1e-5f
                && Math.abs(SingBadgeTransitionStateMachine.restoreScale(1_000_000_000L) - 1f) < 1e-5f,
                "analytical springs remain overflow-free for extreme elapsed times");

        checks += InvariantFuzzRunner.runSequences(
                "sing-badge-transition",
                0x51A6FADEL,
                3200,
                48,
                new InvariantFuzzRunner.ModelSpec<BadgeTransitionModel, BadgeTransitionAction>() {
                    @Override public BadgeTransitionModel initialState(DeterministicRng rng) { return new BadgeTransitionModel(); }
                    @Override public BadgeTransitionAction randomAction(BadgeTransitionModel m, DeterministicRng rng) {
                        boolean secondSlot = rng.nextInt(4) == 0;
                        boolean bumpSession = rng.nextInt(12) == 0;
                        boolean singOn = rng.nextInt(3) != 0;
                        boolean avoid = singOn || rng.nextInt(2) == 0;
                        boolean nativeGlow = rng.nextInt(14) == 0;
                        boolean shown = rng.nextInt(7) != 0;
                        boolean yielding = rng.nextInt(3) == 0;
                        boolean anim = rng.nextInt(7) != 0;
                        long dt = switch (rng.nextInt(10)) {
                            case 0 -> -rng.nextInt(500);
                            case 1 -> rng.nextIntRange(1000, 6000);
                            case 2 -> 0L;
                            default -> rng.nextIntRange(16, 300);
                        };
                        boolean detach = rng.nextInt(16) == 0;
                        return new BadgeTransitionAction(
                                secondSlot, bumpSession, singOn, avoid, nativeGlow, shown, yielding, anim, dt, detach);
                    }
                    @Override public BadgeTransitionModel step(BadgeTransitionModel m, BadgeTransitionAction a) {
                        Object slot = a.secondSlot() ? m.slotB : m.slotA;
                        m.nowMs = Math.max(0L, m.nowMs + a.advanceMs());
                        m.highWaterMs = Math.max(m.highWaterMs, m.nowMs);
                        if (a.detachSlot()) {
                            m.machine.detachSlot(slot);
                            m.lastFrame = SingBadgeTransitionStateMachine.Frame.HIDDEN;
                            return m;
                        }
                        if (a.bumpSession()) {
                            m.sessionSeq++;
                            m.everSteadyInCurrentOn = false;
                        }
                        if (!a.singEnabled() || a.nativeGlowVisible()) {
                            m.everSteadyInCurrentOn = false;
                        }
                        m.lastFrame = m.machine.sync(
                                slot,
                                m.sessionSeq,
                                a.singEnabled(),
                                a.avoidanceActive(),
                                a.nativeGlowVisible(),
                                a.shown(),
                                a.qualityYielding(),
                                m.nowMs,
                                a.animationsEnabled());
                        if (a.singEnabled() && !a.nativeGlowVisible()
                                && m.lastFrame.phase() == SingBadgeTransitionStateMachine.Phase.STEADY) {
                            m.everSteadyInCurrentOn = true;
                        }
                        m.prevSingEnabled = a.singEnabled();
                        m.prevNativeGlow = a.nativeGlowVisible();
                        return m;
                    }
                    @Override public void checkInvariants(BadgeTransitionModel m, List<BadgeTransitionAction> history) {
                        if (history.isEmpty()) return;
                        BadgeTransitionAction last = history.get(history.size() - 1);
                        if (last.detachSlot()) return;
                        var f = m.lastFrame;
                        if (f.rootAlpha() < -1e-6f || f.rootAlpha() > 1f + 1e-6f
                                || f.rootScale() < SingBadgeTransitionStateMachine.EXIT_TARGET_SCALE - 1e-6f
                                || f.rootScale() > 1f + 1e-6f
                                || f.sweepProgress() < -1e-6f || f.sweepProgress() > 1f + 1e-6f
                                || f.sweepAlpha() < -1e-6f || f.sweepAlpha() > 1f + 1e-6f
                                || f.shadowOpacity() < -1e-6f
                                || f.shadowOpacity() > SingBadgeTransitionStateMachine.SHADOW_PEAK_OPACITY + 1e-6f) {
                            throw new AssertionError("Frame parameter out of bounds: " + f);
                        }
                        if ((!last.shown() || last.nativeGlowVisible()) && (f.visible() || f.animating())) {
                            throw new AssertionError("Hidden slot or native glow must never draw or animate: " + f);
                        }
                        if (!last.animationsEnabled() && f.animating()) {
                            throw new AssertionError("Reduced motion must never schedule animations: " + f);
                        }
                        if (f.phase() == SingBadgeTransitionStateMachine.Phase.YIELDING && f.visible()) {
                            throw new AssertionError("YIELDING must remain invisible until sibling quality finishes: " + f);
                        }
                        if (f.phase() == SingBadgeTransitionStateMachine.Phase.STEADY) {
                            if (f.rootAlpha() != 1f || f.rootScale() != 1f || f.sweepAlpha() != 0f
                                    || f.shadowOpacity() != 0f || f.animating()) {
                                throw new AssertionError("STEADY must be crisp base glyph with zero callbacks: " + f);
                            }
                        }
                        if (f.phase() == SingBadgeTransitionStateMachine.Phase.IDLE
                                && (f.visible() || f.animating() || f.rootAlpha() != 0f)) {
                            throw new AssertionError("IDLE must be hidden and silent: " + f);
                        }
                        if (f.exitCompleted() && (last.singEnabled() || f.phase() != SingBadgeTransitionStateMachine.Phase.IDLE)) {
                            throw new AssertionError("exitCompleted may only emit on transition to IDLE while disabled: " + f);
                        }
                        if (m.everSteadyInCurrentOn && last.singEnabled() && !last.nativeGlowVisible()
                                && f.phase() != SingBadgeTransitionStateMachine.Phase.STEADY) {
                            throw new AssertionError("Steady session must never rewind back into sweep/decay: " + f);
                        }
                    }
                    @Override public void checkLiveness(BadgeTransitionModel m, List<BadgeTransitionAction> history) {
                        long t = m.highWaterMs + 100L;
                        long liveSeq = m.sessionSeq + 10L;
                        m.machine.sync(m.slotA, liveSeq, true, true, false, true, true, t, true);
                        // Hidden slotB syncing with qualityYielding=false must NOT prematurely end slotA's YIELDING.
                        var hiddenWait = m.machine.sync(m.slotB, liveSeq, true, true, false, false, false, t + 100L, true);
                        if (m.machine.phase() != SingBadgeTransitionStateMachine.Phase.YIELDING || hiddenWait.visible()) {
                            throw new AssertionError("Hidden slot prematurely ended YIELDING: " + hiddenWait);
                        }
                        var yielded = m.machine.sync(
                                m.slotA, liveSeq, true, true, false, true, true,
                                t + SingBadgeTransitionStateMachine.QUALITY_YIELD_MS, true);
                        var settled = m.machine.sync(
                                m.slotA, liveSeq, true, true, false, true, false,
                                t + SingBadgeTransitionStateMachine.QUALITY_YIELD_MS
                                        + SingBadgeTransitionStateMachine.ACTIVE_ANIM_MS,
                                true);
                        if (settled.phase() != SingBadgeTransitionStateMachine.Phase.STEADY
                                || !settled.visible() || settled.animating() || settled.rootAlpha() != 1f) {
                            throw new AssertionError("Failed to converge to STEADY: " + yielded + " -> " + settled);
                        }
                        // Second slot (e.g. Now Playing after leaving Lyrics) inherits STEADY without sweep replay.
                        var handoff = m.machine.sync(
                                m.slotB, liveSeq, true, true, false, true, false,
                                t + SingBadgeTransitionStateMachine.QUALITY_YIELD_MS
                                        + SingBadgeTransitionStateMachine.ACTIVE_ANIM_MS + 50L,
                                true);
                        if (handoff.phase() != SingBadgeTransitionStateMachine.Phase.STEADY
                                || !handoff.visible() || handoff.animating()) {
                            throw new AssertionError("Shared session replayed sweep on second slot: " + handoff);
                        }
                        // Detached OFF -> ON with a newer sessionSeq must start a fresh opening sweep.
                        m.machine.detachSlot(m.slotA);
                        m.machine.detachSlot(m.slotB);
                        var fresh = m.machine.sync(
                                m.slotA, liveSeq + 2L, true, true, false, true, false,
                                t + 9_000L, true);
                        if (fresh.phase() != SingBadgeTransitionStateMachine.Phase.SWEEPING
                                || !fresh.visible() || !fresh.animating()) {
                            throw new AssertionError("Detached OFF->ON new session skipped sweep: " + fresh);
                        }
                        long exitStart = t + 10_000L;
                        m.machine.sync(m.slotA, liveSeq + 2L, true, true, false, true, false, exitStart - 10L, true);
                        m.machine.sync(m.slotA, liveSeq + 3L, false, true, false, true, false, exitStart, true);
                        var exited = m.machine.sync(
                                m.slotA, liveSeq + 3L, false, true, false, true, false,
                                exitStart + SingBadgeTransitionStateMachine.EXIT_MS, true);
                        if (exited.phase() != SingBadgeTransitionStateMachine.Phase.IDLE
                                || exited.visible() || exited.animating() || !exited.exitCompleted()) {
                            throw new AssertionError("EXITING failed to settle within EXIT_MS: " + exited);
                        }
                    }
                },
                SingBadgeTransitionStateMachine.class);
    }

    private record RoutePolicyState(UsbVolumeRoutePolicy.Facts facts, UsbVolumeRoutePolicy.Resolution resolution) {}

    private static void testUsbVolumeRoutePolicyInvariants() {
        check(UsbVolumeRoutePolicy.parseAlsaCard("card=1;device=0;") == 1, "parse ALSA with trailing semicolon");
        check(UsbVolumeRoutePolicy.parseAlsaCard("card=0;device=0") == 0, "parse ALSA without trailing semicolon");
        check(UsbVolumeRoutePolicy.parseAlsaCard("device=0;card=3;") == 3, "parse reversed ALSA key order");
        check(UsbVolumeRoutePolicy.parseAlsaCard("/dev/bus/usb/001/007") == -1, "reject usbfs path as ALSA");
        check(UsbVolumeRoutePolicy.parseAlsaCard("card=1") == -1, "reject incomplete ALSA missing device");
        check(UsbVolumeRoutePolicy.parseAlsaCard("card=-1;device=0") == -1, "reject negative card");
        check(UsbVolumeRoutePolicy.kernelUsbBusMatchesPath("001/007\n", "/dev/bus/usb/001/007"), "kernel usbbus matches");
        check(!UsbVolumeRoutePolicy.kernelUsbBusMatchesPath("001/008\n", "/dev/bus/usb/001/007"), "kernel usbbus mismatch");
        check(!UsbVolumeRoutePolicy.shouldInvalidateOnMediaEpochChange(true)
                && UsbVolumeRoutePolicy.shouldInvalidateOnMediaEpochChange(false),
                "media epoch invalidation only applies outside independent mode");
        for (int mask = 0; mask < 64; mask++) {
            boolean inv = (mask & 1) != 0, curU = (mask & 2) != 0, prevU = (mask & 4) != 0,
                    same = (mask & 8) != 0, curI = (mask & 16) != 0, prevI = (mask & 32) != 0;
            boolean reset = UsbVolumeRoutePolicy.shouldResetRoute(inv, curU, prevU, same, curI, prevI);
            if (curI && prevI) check(!reset, "independent->independent never resets on media churn");
            else if (curI != prevI) check(reset, "mode toggle between linked and independent always resets safely");
            else check(reset == (inv || (!same && (curU || prevU))), "linked->linked preserves exact route reset policy");
        }

        checks += InvariantFuzzRunner.runSequences(
                "usb-volume-route-policy",
                0xDA5A15A1L,
                2400,
                16,
                new InvariantFuzzRunner.ModelSpec<RoutePolicyState, UsbVolumeRoutePolicy.Facts>() {
                    @Override public RoutePolicyState initialState(DeterministicRng rng) {
                        var f = new UsbVolumeRoutePolicy.Facts(false, true, true, false, 0,
                                UsbVolumeRoutePolicy.RouteKind.NONE, false, false, false, -1, null, false, false);
                        return new RoutePolicyState(f, UsbVolumeRoutePolicy.resolve(f));
                    }
                    @Override public UsbVolumeRoutePolicy.Facts randomAction(RoutePolicyState s, DeterministicRng rng) {
                        boolean link = rng.nextInt(5) != 0;
                        boolean api = rng.nextInt(8) != 0;
                        boolean audio = rng.nextInt(8) != 0;
                        boolean owner = rng.nextInt(6) != 0;
                        int count = rng.nextInt(4);
                        var kind = rng.pick(UsbVolumeRoutePolicy.RouteKind.values());
                        boolean sink = rng.nextInt(6) != 0;
                        boolean exactDirect = rng.nextInt(4) == 0;
                        boolean exactOther = !exactDirect && rng.nextInt(4) == 0;
                        int card = rng.nextInt(3) == 0 ? -1 : rng.nextInt(4);
                        int kPick = rng.nextInt(3);
                        Boolean kMatch = kPick == 0 ? null : (kPick == 1 ? Boolean.TRUE : Boolean.FALSE);
                        return new UsbVolumeRoutePolicy.Facts(link, api, audio, owner, count, kind, sink,
                                exactDirect, exactOther, card, kMatch, rng.nextBoolean(), rng.nextBoolean());
                    }
                    @Override public RoutePolicyState step(RoutePolicyState s, UsbVolumeRoutePolicy.Facts f) {
                        return new RoutePolicyState(f, UsbVolumeRoutePolicy.resolve(f));
                    }
                    @Override public void checkInvariants(RoutePolicyState st, List<UsbVolumeRoutePolicy.Facts> history) {
                        var f = st.facts();
                        var r = st.resolution();
                        if (r != UsbVolumeRoutePolicy.resolve(f)) {
                            throw new AssertionError("Non-deterministic route resolution");
                        }
                        if (!f.systemLinkEnabled() && r != UsbVolumeRoutePolicy.Resolution.INDEPENDENT) {
                            throw new AssertionError("Disabled link must always be INDEPENDENT: " + r);
                        }
                        if (f.systemLinkEnabled() && r == UsbVolumeRoutePolicy.Resolution.INDEPENDENT) {
                            throw new AssertionError("Enabled link cannot return INDEPENDENT");
                        }
                        if (r.linksToSystem()) {
                            if (!r.isWritableSystemRoute()) {
                                throw new AssertionError("All linked routes in bidirectional mode must be writable: " + r);
                            }
                            if (!f.systemLinkEnabled() || !f.apiSupported() || !f.audioAvailable()
                                    || !f.directOwnerActive() || f.activeRouteCount() != 1 || !f.sinkAndValidId()) {
                                throw new AssertionError("Linked despite invalid preconditions: " + f + " -> " + r);
                            }
                        }
                        if (f.routeKind() == UsbVolumeRoutePolicy.RouteKind.SPEAKER
                                || f.routeKind() == UsbVolumeRoutePolicy.RouteKind.WIRED) {
                            if (r.matchesDirectUsb()) {
                                throw new AssertionError("Speaker/wired must resolve to LOCAL_ABSOLUTE, not direct USB: " + r);
                            }
                        }
                        if (f.routeKind() == UsbVolumeRoutePolicy.RouteKind.UNSUPPORTED
                                || f.routeKind() == UsbVolumeRoutePolicy.RouteKind.NONE) {
                            if (r.linksToSystem()) {
                                throw new AssertionError("Unsupported/Bluetooth route must never link: " + r);
                            }
                        }
                        if (f.routeKind() == UsbVolumeRoutePolicy.RouteKind.USB && !f.exactUsbMatchesDirect()) {
                            if (f.exactUsbMatchesOther() && r.linksToSystem()) {
                                throw new AssertionError("Proven other USB DAC must always be rejected: " + r);
                            }
                            if (Boolean.FALSE.equals(f.kernelBusMatches()) && r.linksToSystem()) {
                                throw new AssertionError("Kernel usbbus mismatch must always be rejected: " + r);
                            }
                            if (f.kernelBusMatches() == null && (!f.soleUsbIsDirect() || !f.portVisibleAndUniqueAlsaCard())
                                    && r.linksToSystem()) {
                                throw new AssertionError("Ambiguous multi-DAC USB route must be rejected: " + r);
                            }
                        }
                    }
                    @Override public void checkLiveness(RoutePolicyState st, List<UsbVolumeRoutePolicy.Facts> history) {
                        var soleAlsa = new UsbVolumeRoutePolicy.Facts(true, true, true, true, 1,
                                UsbVolumeRoutePolicy.RouteKind.USB, true, false, false, 1, null, true, true);
                        if (UsbVolumeRoutePolicy.resolve(soleAlsa) != UsbVolumeRoutePolicy.Resolution.SOLE_ALSA_USB) {
                            throw new AssertionError("Sole ALSA USB DAC must resolve to SOLE_ALSA_USB");
                        }
                        var speakerLocal = new UsbVolumeRoutePolicy.Facts(true, true, true, true, 1,
                                UsbVolumeRoutePolicy.RouteKind.SPEAKER, true, false, false, -1, null, false, false);
                        if (UsbVolumeRoutePolicy.resolve(speakerLocal) != UsbVolumeRoutePolicy.Resolution.LOCAL_ABSOLUTE
                                || !UsbVolumeRoutePolicy.Resolution.LOCAL_ABSOLUTE.isWritableSystemRoute()) {
                            throw new AssertionError("Speaker media route must resolve to writable LOCAL_ABSOLUTE");
                        }
                        var unlinked = new UsbVolumeRoutePolicy.Facts(false, true, true, true, 1,
                                UsbVolumeRoutePolicy.RouteKind.USB, true, true, false, 1, Boolean.TRUE, true, true);
                        if (UsbVolumeRoutePolicy.resolve(unlinked) != UsbVolumeRoutePolicy.Resolution.INDEPENDENT) {
                            throw new AssertionError("Disabled link must resolve to INDEPENDENT");
                        }
                    }
                },
                UsbVolumeRoutePolicy.class);
    }

    private enum AbsVolOp {
        BACKGROUND_POLL_JUMP,
        BACKGROUND_DROP_TO_ZERO,
        BACKGROUND_RECOVER_FROM_ZERO,
        SYSTEM_MUTE_FLAG_TOGGLE,
        SLIDER_WRITE_IMMEDIATE,
        SLIDER_WRITE_DELAYED_ASYNC,
        SLIDER_WRITE_CLAMPED,
        SLIDER_WRITE_DND_REFUSED,
        STALE_SLIDER_TOKEN,
        SWITCH_LOCAL_ROUTE,
        BLUETOOTH_UNLINK_TEMP,
        TOGGLE_INDEPENDENT_MODE,
        SAME_LEASE_TRACK_SWITCH,
        NEW_LEASE_REPLUG,
        ADVANCE_SETTLE_CLOCK,
        TAIL_CEILING_PROBE
    }

    private static final class AbsVolModel {
        static final int[] SCALES = {15, 25, 150};
        final UsbAbsoluteVolumeStateMachine sm = new UsbAbsoluteVolumeStateMachine();
        long lease = 1L;
        long nowNs = 1_000_000_000L;
        String routeKey = "speaker-1";
        String targetLabel = "扬声器";
        int scaleMax = 15;
        int sysIndex = 8;
        boolean sysMuted = false;
        boolean independentMode = false;
        boolean btTempUnlinked = false;
        Integer rememberedIndependent = null;
        Integer asyncTarget = null;
        int asyncOrigin = 0;
        int asyncLast = 0;
        long asyncDeadlineNs = 0L;
        boolean dndOverrideActive = false;
        int dndSysBaseline = 0;
        int dndOverrideValue = 0;
        Snapshot lastSnap;

        AbsVolModel() {
            sm.beginTrack(lease);
            lastSnap = sm.evaluate(currentReading(), null, -1, 0, rememberedIndependent, nowNs).snapshot();
        }

        int effectiveSys() {
            return sysMuted || sysIndex <= 0 ? 0 : sysIndex;
        }

        void clearOverrides() {
            asyncTarget = null;
            asyncDeadlineNs = 0L;
            dndOverrideActive = false;
        }

        void observeSameLinkedRouteInShadow() {
            int cur = effectiveSys();
            if (asyncTarget != null) {
                if (nowNs - asyncDeadlineNs >= 0L) {
                    if (cur != asyncOrigin || cur != asyncLast) {
                        clearOverrides();
                    } else {
                        dndOverrideActive = true;
                        dndSysBaseline = cur;
                        dndOverrideValue = asyncTarget;
                        asyncTarget = null;
                        asyncDeadlineNs = 0L;
                    }
                    return;
                }
                if (cur == asyncLast) {
                    return;
                }
                if (sysMuted && asyncTarget > 0) {
                    clearOverrides();
                    return;
                }
                if (asyncLast < asyncTarget && cur > asyncLast && cur <= asyncTarget) {
                    if (cur == asyncTarget) {
                        clearOverrides();
                    } else {
                        asyncLast = cur;
                    }
                    return;
                }
                if (asyncLast > asyncTarget && cur < asyncLast && cur == asyncTarget) {
                    clearOverrides();
                    return;
                }
                clearOverrides();
                return;
            }
            if (dndOverrideActive && cur != dndSysBaseline) {
                dndOverrideActive = false;
            }
        }

        SystemReading currentReading() {
            if (independentMode) {
                return new SystemReading(null, null, 0, UsbAbsoluteVolumeStateMachine.LOCAL_MAX, 0, false, false, true);
            }
            if (btTempUnlinked) {
                return new SystemReading(null, null, 0, scaleMax, sysIndex, sysMuted, false, false);
            }
            return new SystemReading(routeKey, targetLabel, 0, scaleMax, sysIndex, sysMuted, true, false);
        }
    }

    private static void testUsbAbsoluteVolumeStateMachineInvariants() {
        // 1. Order-independence: permuting arrival order of STREAM_MUTE_CHANGED, VOLUME_CHANGED,
        //    and periodic 350 ms background poll from 0 -> target always converges to exact target!
        checks += InvariantFuzzRunner.verifyOrderIndependence(
                "usb-abs-volume-unmute-order",
                0xAB50155L,
                500,
                6,
                rng -> {
                    int max = rng.pick(new Integer[]{15, 25, 150});
                    int target = rng.nextIntRange(1, max);
                    List<Integer> ops = new ArrayList<>(List.of(0, 1, 2));
                    return ops.stream().map(op -> new int[]{op, target, max}).toList();
                },
                events -> {
                    int max = events.get(0)[2];
                    int target = events.get(0)[1];
                    var sm = new UsbAbsoluteVolumeStateMachine();
                    sm.beginTrack(1L);
                    // Start muted at 0 in background
                    sm.evaluate(new SystemReading("usb-1", "USB", 0, max, 0, true, true, false), null, -1, 0, null, 100L);
                    boolean unmutedFlag = false;
                    int observedIdx = 0;
                    long t = 200L;
                    Snapshot snap = sm.currentSnapshot();
                    for (int[] ev : events) {
                        t += 50_000_000L;
                        switch (ev[0]) {
                            case 0 -> unmutedFlag = true; // STREAM_MUTE_CHANGED(false)
                            case 1 -> observedIdx = target; // VOLUME_CHANGED(0 -> target)
                            default -> {} // 350 ms background sample() poll
                        }
                        boolean mutedNow = !unmutedFlag || observedIdx == 0;
                        snap = sm.evaluate(
                                new SystemReading("usb-1", "USB", 0, max, observedIdx, mutedNow, true, false),
                                null, -1, 0, null, t).snapshot();
                    }
                    if (snap.value() != target || snap.muted() || !snap.following() || !snap.verified()) {
                        throw new AssertionError("Background 0->target failed to unmute cleanly: " + snap);
                    }
                    return List.of(snap.value(), snap.max(), snap.following(), snap.verified(), snap.muted());
                },
                UsbAbsoluteVolumeStateMachine.class);

        // 2. 2,400 seeded randomized action sequences asserting Safety & Liveness (never stuck at 0,
        //    bidirectional absolute convergence in foreground & background, independent mode isolation).
        checks += InvariantFuzzRunner.runSequences(
                "usb-absolute-volume-state-machine",
                0x155AB50L,
                2400,
                40,
                new InvariantFuzzRunner.ModelSpec<AbsVolModel, Integer>() {
                    @Override public AbsVolModel initialState(DeterministicRng rng) { return new AbsVolModel(); }
                    @Override public Integer randomAction(AbsVolModel m, DeterministicRng rng) { return rng.nextInt(1024); }
                    @Override public AbsVolModel step(AbsVolModel m, Integer code) {
                        AbsVolOp[] ops = AbsVolOp.values();
                        AbsVolOp op = ops[code % ops.length];
                        int arg = (code >>> 4);
                        m.nowNs += 40_000_000L;
                        switch (op) {
                            case BACKGROUND_POLL_JUMP -> {
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                m.sysIndex = arg % (m.scaleMax + 1);
                                m.sysMuted = m.sysIndex == 0;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case BACKGROUND_DROP_TO_ZERO -> {
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                m.sysIndex = 0;
                                m.sysMuted = true;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case BACKGROUND_RECOVER_FROM_ZERO -> {
                                // Simulate background drop to 0 followed by 350 ms sample()/key raise 0 -> target.
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                m.sysIndex = 0;
                                m.sysMuted = true;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs);
                                m.nowNs += 350_000_000L;
                                m.sysIndex = 1 + (arg % m.scaleMax);
                                m.sysMuted = false;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                                if (wasLinked) {
                                    if (m.lastSnap.value() != m.sysIndex || m.lastSnap.muted()) {
                                        throw new AssertionError("Background recovery from 0 stuck: expected="
                                                + m.sysIndex + " got=" + m.lastSnap);
                                    }
                                }
                            }
                            case SYSTEM_MUTE_FLAG_TOGGLE -> {
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                m.sysMuted = !m.sysMuted;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case SLIDER_WRITE_IMMEDIATE -> {
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                var cur = m.sm.currentSnapshot();
                                int req = arg % (cur.max() + 1);
                                SystemReading before = m.currentReading();
                                Evaluation ev = m.sm.evaluate(before, cur.token(), cur.max(), req, m.rememberedIndependent, m.nowNs);
                                if (ev.needsSystemWrite()) {
                                    m.sysIndex = ev.systemWriteIndex();
                                    m.sysMuted = m.sysIndex == 0;
                                    m.lastSnap = m.sm.onSystemWriteCompleted(before, req, true, m.currentReading(), m.nowNs);
                                } else {
                                    m.lastSnap = ev.snapshot();
                                    if (m.independentMode) m.rememberedIndependent = req;
                                }
                                m.clearOverrides();
                            }
                            case SLIDER_WRITE_DELAYED_ASYNC -> {
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                var cur = m.sm.currentSnapshot();
                                int req = arg % (cur.max() + 1);
                                SystemReading before = m.currentReading();
                                Evaluation ev = m.sm.evaluate(before, cur.token(), cur.max(), req, m.rememberedIndependent, m.nowNs);
                                if (ev.needsSystemWrite()) {
                                    // Readback has not caught up yet
                                    m.lastSnap = m.sm.onSystemWriteCompleted(before, req, true, before, m.nowNs);
                                    m.dndOverrideActive = false;
                                    m.asyncOrigin = before.effectiveSystemLevel();
                                    m.asyncLast = m.asyncOrigin;
                                    m.asyncTarget = req;
                                    m.asyncDeadlineNs = m.nowNs + UsbAbsoluteVolumeStateMachine.PENDING_WRITE_SETTLE_NS;
                                    if (m.lastSnap.value() != req) {
                                        throw new AssertionError("Async write bounced slider back before settle: " + m.lastSnap);
                                    }
                                } else {
                                    m.clearOverrides();
                                    m.lastSnap = ev.snapshot();
                                }
                            }
                            case SLIDER_WRITE_CLAMPED -> {
                                if (!m.independentMode && !m.btTempUnlinked && m.sysIndex < m.scaleMax - 1) {
                                    m.observeSameLinkedRouteInShadow();
                                    var cur = m.sm.currentSnapshot();
                                    int req = m.scaleMax;
                                    int clamped = Math.max(1, m.scaleMax * 3 / 5);
                                    if (clamped != m.effectiveSys()) {
                                        SystemReading before = m.currentReading();
                                        Evaluation ev = m.sm.evaluate(before, cur.token(), cur.max(), req, null, m.nowNs);
                                        if (ev.needsSystemWrite()) {
                                            m.sysIndex = clamped;
                                            m.sysMuted = false;
                                            m.lastSnap = m.sm.onSystemWriteCompleted(before, req, true, m.currentReading(), m.nowNs);
                                            m.clearOverrides();
                                            if (m.lastSnap.value() != clamped) {
                                                throw new AssertionError("Clamped write failed to align with system: " + m.lastSnap);
                                            }
                                        }
                                    }
                                }
                            }
                            case SLIDER_WRITE_DND_REFUSED -> {
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                var cur = m.sm.currentSnapshot();
                                int req = arg % (cur.max() + 1);
                                SystemReading before = m.currentReading();
                                Evaluation ev = m.sm.evaluate(before, cur.token(), cur.max(), req, m.rememberedIndependent, m.nowNs);
                                if (ev.needsSystemWrite()) {
                                    m.lastSnap = m.sm.onSystemWriteCompleted(before, req, false, before, m.nowNs);
                                    m.asyncTarget = null;
                                    m.asyncDeadlineNs = 0L;
                                    m.dndOverrideActive = true;
                                    m.dndSysBaseline = before.effectiveSystemLevel();
                                    m.dndOverrideValue = req;
                                    if (m.lastSnap.value() != req) {
                                        throw new AssertionError("DND refused write must still apply user drag locally: " + m.lastSnap);
                                    }
                                } else {
                                    m.clearOverrides();
                                    m.lastSnap = ev.snapshot();
                                }
                            }
                            case STALE_SLIDER_TOKEN -> {
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                var beforeSnap = m.sm.currentSnapshot();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), new Object(), beforeSnap.max(),
                                        beforeSnap.max(), m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case SWITCH_LOCAL_ROUTE -> {
                                String prevKey = m.routeKey;
                                int prevMax = m.scaleMax;
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                int pick = arg % 3;
                                m.routeKey = pick == 0 ? "usb-1" : (pick == 1 ? "speaker-1" : "wired-1");
                                m.targetLabel = pick == 0 ? "USB" : (pick == 1 ? "扬声器" : "有线耳机");
                                m.scaleMax = AbsVolModel.SCALES[(arg / 3) % AbsVolModel.SCALES.length];
                                m.sysIndex = Math.min(m.scaleMax, arg % (m.scaleMax + 1));
                                m.sysMuted = m.sysIndex == 0;
                                m.btTempUnlinked = false;
                                if (!wasLinked || !m.routeKey.equals(prevKey) || m.scaleMax != prevMax) {
                                    m.clearOverrides();
                                } else {
                                    m.observeSameLinkedRouteInShadow();
                                }
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case BLUETOOTH_UNLINK_TEMP -> {
                                m.btTempUnlinked = !m.btTempUnlinked;
                                m.clearOverrides();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case TOGGLE_INDEPENDENT_MODE -> {
                                m.independentMode = !m.independentMode;
                                m.clearOverrides();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case SAME_LEASE_TRACK_SWITCH -> {
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                var oldTok = m.sm.currentSnapshot().token();
                                m.sm.beginTrack(m.lease);
                                if (m.sm.currentSnapshot().token() == oldTok) {
                                    throw new AssertionError("beginTrack must always rotate gesture token");
                                }
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case NEW_LEASE_REPLUG -> {
                                m.lease++;
                                m.sm.beginTrack(m.lease);
                                m.clearOverrides();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case ADVANCE_SETTLE_CLOCK -> {
                                boolean wasLinked = !m.independentMode && !m.btTempUnlinked;
                                m.nowNs += UsbAbsoluteVolumeStateMachine.PENDING_WRITE_SETTLE_NS + 10_000_000L;
                                if (wasLinked) m.observeSameLinkedRouteInShadow();
                                m.lastSnap = m.sm.evaluate(m.currentReading(), null, -1, 0, m.rememberedIndependent, m.nowNs).snapshot();
                            }
                            case TAIL_CEILING_PROBE -> {
                                SystemReading r = m.currentReading();
                                int ceil = m.sm.tailCeiling(r);
                                if (!m.independentMode && !m.btTempUnlinked && m.lastSnap.following()) {
                                    if (ceil > m.lastSnap.value()) {
                                        throw new AssertionError("Tail ceiling amplified above current value: " + ceil + " > " + m.lastSnap.value());
                                    }
                                    if (r.effectiveSystemLevel() == 0 && ceil != 0) {
                                        throw new AssertionError("System mute must zero tail ceiling, got " + ceil);
                                    }
                                }
                            }
                        }
                        return m;
                    }
                    @Override public void checkInvariants(AbsVolModel m, List<Integer> history) {
                        Snapshot s = m.sm.currentSnapshot();
                        if (s.max() <= 0 || s.value() < 0 || s.value() > s.max()) {
                            throw new AssertionError("Volume snapshot out of bounds: " + s);
                        }
                        if (s.muted() != (s.value() == 0)) {
                            throw new AssertionError("Muted flag desynchronized from value==0: " + s);
                        }
                        if (m.independentMode || m.btTempUnlinked) {
                            if (s.following() || s.verified() || s.max() != UsbAbsoluteVolumeStateMachine.LOCAL_MAX) {
                                throw new AssertionError("Unlinked/independent mode leaked following state: " + s);
                            }
                        } else {
                            int expected = m.asyncTarget != null
                                    ? m.asyncTarget
                                    : (m.dndOverrideActive ? m.dndOverrideValue : m.effectiveSys());
                            boolean expectedVerified = (m.asyncTarget == null && !m.dndOverrideActive);
                            if (!s.following() || s.max() != m.scaleMax || s.value() != expected
                                    || s.verified() != expectedVerified) {
                                throw new AssertionError("Linked mode diverged from expected level: expected="
                                        + expected + "/" + m.scaleMax + " (verified=" + expectedVerified + ") got=" + s);
                            }
                        }
                    }
                    @Override public void checkLiveness(AbsVolModel m, List<Integer> history) {
                        // Liveness: from ANY reachable state (even muted 0, DND suppressed, independent, or BT unlinked),
                        // enabling system link on a local route and lowering to 0 then raising in background to 7
                        // MUST converge in 1 observation to 7/max unmuted!
                        m.independentMode = false;
                        m.btTempUnlinked = false;
                        m.routeKey = "speaker-live";
                        m.targetLabel = "扬声器";
                        m.scaleMax = 15;
                        m.sysIndex = 0;
                        m.sysMuted = true;
                        m.nowNs += 500_000_000L;
                        Snapshot atZero = m.sm.evaluate(m.currentReading(), null, -1, 0, null, m.nowNs).snapshot();
                        if (atZero.value() != 0 || !atZero.muted()) {
                            throw new AssertionError("Failed to mute at 0 in liveness check: " + atZero);
                        }
                        m.sysIndex = 7;
                        m.sysMuted = false;
                        m.nowNs += 350_000_000L;
                        Snapshot recovered = m.sm.evaluate(m.currentReading(), null, -1, 0, null, m.nowNs).snapshot();
                        if (recovered.value() != 7 || recovered.max() != 15 || recovered.muted()
                                || !recovered.following() || !recovered.verified()) {
                            throw new AssertionError("Liveness failure: stuck after 0->7 in background: " + recovered);
                        }
                    }
                },
                UsbAbsoluteVolumeStateMachine.class);
    }

    private enum DiagnosticOp {
        START, CHUNK_SMALL, CHUNK_LARGE, CHUNK_STALE, BEGIN_STOP, COMPLETE_STOP, COMPLETE_STALE, INSTANT_EXPORT, ABORT
    }

    private static final class DiagnosticModel {
        final DiagnosticRecorderStateMachine sm = new DiagnosticRecorderStateMachine(512L);
        long nowMs = 1_000L;
        long highestSessionId = 0L;
        long activeSessionId = 0L;
        long expectedBytes = 0L;
        long expectedLines = 0L;
        long expectedDropped = 0L;
        boolean expectedTruncated = false;
        DiagnosticRecorderStateMachine.Phase expectedPhase = DiagnosticRecorderStateMachine.Phase.IDLE;
    }

    private static void testDiagnosticRecorderStateMachine() {
        checks += InvariantFuzzRunner.runSequences(
                "diagnostic-recorder-state-machine",
                0xD1A6106L,
                2400,
                40,
                new InvariantFuzzRunner.ModelSpec<DiagnosticModel, DiagnosticOp>() {
                    @Override public DiagnosticModel initialState(DeterministicRng rng) { return new DiagnosticModel(); }
                    @Override public DiagnosticOp randomAction(DiagnosticModel m, DeterministicRng rng) {
                        return rng.pick(DiagnosticOp.values());
                    }
                    @Override public DiagnosticModel step(DiagnosticModel m, DiagnosticOp op) {
                        m.nowMs += 250L;
                        switch (op) {
                            case START -> {
                                var r = m.sm.start(m.nowMs);
                                if (m.expectedPhase == DiagnosticRecorderStateMachine.Phase.IDLE) {
                                    if (!r.accepted() || r.sessionId() <= m.highestSessionId)
                                        throw new AssertionError("valid start rejected or non-monotonic id");
                                    m.highestSessionId = r.sessionId();
                                    m.activeSessionId = r.sessionId();
                                    m.expectedPhase = DiagnosticRecorderStateMachine.Phase.RECORDING;
                                    m.expectedBytes = m.expectedLines = m.expectedDropped = 0L;
                                    m.expectedTruncated = false;
                                } else if (r.accepted()) {
                                    throw new AssertionError("double start accepted while " + m.expectedPhase);
                                }
                            }
                            case CHUNK_SMALL, CHUNK_LARGE -> {
                                int len = op == DiagnosticOp.CHUNK_SMALL ? 96 : 300;
                                var r = m.sm.recordChunk(m.activeSessionId, len, 1);
                                if (m.expectedPhase != DiagnosticRecorderStateMachine.Phase.RECORDING) {
                                    if (r.accepted() || r.bytesToWrite() != 0)
                                        throw new AssertionError("chunk accepted outside RECORDING");
                                } else if (m.expectedBytes + len <= m.sm.maxBytes()) {
                                    if (!r.accepted() || r.bytesToWrite() != len || r.justTruncated())
                                        throw new AssertionError("in-budget chunk misclassified");
                                    m.expectedBytes += len;
                                    m.expectedLines += 1;
                                } else {
                                    boolean first = !m.expectedTruncated;
                                    if (!r.accepted() || r.bytesToWrite() != 0 || r.justTruncated() != first)
                                        throw new AssertionError("overflow chunk violated cap or first-truncation flag");
                                    m.expectedTruncated = true;
                                    m.expectedDropped += 1;
                                }
                            }
                            case CHUNK_STALE -> {
                                long stale = m.activeSessionId == 0L ? 999L : m.activeSessionId - 1L;
                                var r = m.sm.recordChunk(stale, 32, 1);
                                if (r.accepted() || r.bytesToWrite() != 0)
                                    throw new AssertionError("stale session chunk accepted");
                            }
                            case BEGIN_STOP -> {
                                var r = m.sm.beginStop();
                                if (m.expectedPhase == DiagnosticRecorderStateMachine.Phase.RECORDING) {
                                    if (!r.accepted() || r.sessionId() != m.activeSessionId)
                                        throw new AssertionError("valid stop rejected");
                                    m.expectedPhase = DiagnosticRecorderStateMachine.Phase.STOPPING;
                                } else if (r.accepted()) {
                                    throw new AssertionError("beginStop accepted while " + m.expectedPhase);
                                }
                            }
                            case COMPLETE_STOP -> {
                                var summary = new DiagnosticRecorderStateMachine.ExportSummary(
                                        "ae.txt", "Download/AudioEnhancer/ae.txt", "content://test/1",
                                        m.expectedBytes, m.expectedLines, m.expectedDropped, 500L, m.expectedTruncated, true, null);
                                boolean ok = m.sm.completeStop(m.activeSessionId, summary);
                                if (m.expectedPhase == DiagnosticRecorderStateMachine.Phase.STOPPING) {
                                    if (!ok) throw new AssertionError("matching completeStop rejected");
                                    m.expectedPhase = DiagnosticRecorderStateMachine.Phase.IDLE;
                                    m.activeSessionId = 0L;
                                    m.expectedBytes = m.expectedLines = m.expectedDropped = 0L;
                                    m.expectedTruncated = false;
                                } else if (ok) {
                                    throw new AssertionError("completeStop accepted while " + m.expectedPhase);
                                }
                            }
                            case COMPLETE_STALE -> {
                                var summary = new DiagnosticRecorderStateMachine.ExportSummary(
                                        "stale.txt", "stale", null, 1L, 1L, 0L, 1L, false, true, null);
                                if (m.sm.completeStop(m.activeSessionId + 77L, summary))
                                    throw new AssertionError("stale completeStop accepted");
                            }
                            case INSTANT_EXPORT -> {
                                var summary = new DiagnosticRecorderStateMachine.ExportSummary(
                                        "snap.txt", "Download/AudioEnhancer/snap.txt", "content://test/2",
                                        128L, 3L, 0L, 0L, false, false, null);
                                m.sm.recordInstantExport(summary);
                            }
                            case ABORT -> {
                                m.sm.abort();
                                m.expectedPhase = DiagnosticRecorderStateMachine.Phase.IDLE;
                                m.activeSessionId = 0L;
                                m.expectedBytes = m.expectedLines = m.expectedDropped = 0L;
                                m.expectedTruncated = false;
                            }
                        }
                        return m;
                    }
                    @Override public void checkInvariants(DiagnosticModel m, List<DiagnosticOp> history) {
                        var snap = m.sm.snapshot();
                        if (snap.phase() != m.expectedPhase || snap.sessionId() != m.activeSessionId)
                            throw new AssertionError("phase/session drift: " + snap);
                        if (snap.bytesWritten() < 0 || snap.bytesWritten() > m.sm.maxBytes())
                            throw new AssertionError("byte cap violated: " + snap.bytesWritten());
                        if (snap.bytesWritten() != m.expectedBytes || snap.linesCaptured() != m.expectedLines
                                || snap.droppedLines() != m.expectedDropped || snap.truncated() != m.expectedTruncated)
                            throw new AssertionError("accounting drift: " + snap);
                    }
                    @Override public void checkLiveness(DiagnosticModel m, List<DiagnosticOp> history) {
                        m.sm.abort();
                        var started = m.sm.start(m.nowMs + 10L);
                        if (!started.accepted()) throw new AssertionError("cannot start after abort");
                        var chunk = m.sm.recordChunk(started.sessionId(), 64, 1);
                        if (!chunk.accepted() || chunk.bytesToWrite() != 64)
                            throw new AssertionError("fresh recording failed to accept in-budget chunk");
                        var stop = m.sm.beginStop();
                        if (!stop.accepted()) throw new AssertionError("cannot stop active recording");
                        var done = new DiagnosticRecorderStateMachine.ExportSummary(
                                "final.txt", "Download/AudioEnhancer/final.txt", "content://test/3",
                                64L, 1L, 0L, 100L, false, true, null);
                        if (!m.sm.completeStop(stop.sessionId(), done)
                                || m.sm.snapshot().phase() != DiagnosticRecorderStateMachine.Phase.IDLE)
                            throw new AssertionError("recorder failed to converge to IDLE");
                    }
                },
                DiagnosticRecorderStateMachine.class);
    }

    private enum RecoveryOp {
        RECOVERABLE_REBUILD_SHORT_STEP,
        RECOVERABLE_REBUILD_NEAR_WINDOW_EDGE,
        CLOSE_PENDING_SHORT,
        CLOSE_PENDING_EXPIRED,
        BACKOFF_STEP,
        DUPLICATE_STREAM,
        UNSAFE_DETACHED,
        UNSAFE_DISABLED,
        UNSAFE_QUARANTINED,
        UNSAFE_DOLBY,
        UNSAFE_NON_RECOVERABLE,
        UNSAFE_PAUSED,
        SAME_ATTACHMENT_OBSERVE,
        ADVANCE_HALF_WINDOW,
        WINDOW_EXPIRE,
        REPLUG_ATTACHMENT,
        SWITCH_OTHER_DAC
    }

    private static final class RecoveryModel {
        final UsbTrackRecoveryStateMachine sm = new UsbTrackRecoveryStateMachine();
        long nowNs = 1_000_000_000L;
        int deviceId = 7;
        String devicePath = "/dev/bus/usb/001/007";
        long epoch = 1L;
        long currentStreamId = sm.nextStreamId();
        long lastRebuiltStreamId = 0L;
        final List<Long> approvedNs = new ArrayList<>();

        int activeCountAt(long tNs) {
            int count = 0;
            for (long ts : approvedNs) {
                if (tNs >= ts && tNs - ts < UsbTrackRecoveryStateMachine.WINDOW_NS) count++;
            }
            return count;
        }

        long newestApprovedNs() {
            return approvedNs.isEmpty() ? 0L : approvedNs.get(approvedNs.size() - 1);
        }
    }

    private static void testTrackRecovery() {
        var recoverableKinds = new UsbTrackRecoveryStateMachine.FailureKind[] {
                UsbTrackRecoveryStateMachine.FailureKind.SAME_HANDLE_REARM_FAILED,
                UsbTrackRecoveryStateMachine.FailureKind.FRESH_OPEN_BLOCKED,
                UsbTrackRecoveryStateMachine.FailureKind.START_RESTART_FAILED,
                UsbTrackRecoveryStateMachine.FailureKind.STALL_RECOVERY_FAILED,
                UsbTrackRecoveryStateMachine.FailureKind.HARDWARE_VOLUME_FAILED,
                UsbTrackRecoveryStateMachine.FailureKind.TRANSPORT_ERROR
        };

        // Deterministic regression for the fixed-window boundary loophole:
        // Rebuilds at t=0s, 29s, 29.5s -> at t=30.0s only t=0s expired (so t=30.0s is 3rd in [0.001s..30.0s]),
        // then t=30.2s MUST be declined until t=59.0s (when t=29.0s expires).
        {
            var sm = new UsbTrackRecoveryStateMachine();
            long t0 = 10_000_000_000L;
            long[] approveTimes = {
                    t0,
                    t0 + 29_000_000_000L,
                    t0 + 29_500_000_000L,
                    t0 + 30_000_000_000L
            };
            for (long t : approveTimes) {
                long sid = sm.nextStreamId();
                var f = new UsbTrackRecoveryStateMachine.RebuildFacts(
                        7, "/dev/bus/usb/001/007", 1L, sid,
                        UsbTrackRecoveryStateMachine.FailureKind.FRESH_OPEN_BLOCKED,
                        true, true, false, false, false, true, false);
                if (sm.evaluateAndClaimRebuild(f, t) != UsbTrackRecoveryStateMachine.Decision.REBUILD_HOST_TRACK)
                    throw new AssertionError("sliding window should allow rebuild at t=" + (t - t0));
            }
            long blockedSid = sm.nextStreamId();
            var blockedFacts = new UsbTrackRecoveryStateMachine.RebuildFacts(
                    7, "/dev/bus/usb/001/007", 1L, blockedSid,
                    UsbTrackRecoveryStateMachine.FailureKind.FRESH_OPEN_BLOCKED,
                    true, true, false, false, false, true, false);
            if (sm.evaluateAndClaimRebuild(blockedFacts, t0 + 30_200_000_000L)
                    != UsbTrackRecoveryStateMachine.Decision.DECLINE_BUDGET_EXHAUSTED)
                throw new AssertionError("sliding window loophole: 4th rebuild inside 30s was approved");
            // Still blocked at t0 + 58.999s; becomes live at t0 + 59.0s when t=29.0s expires.
            if (sm.evaluateAndClaimRebuild(blockedFacts, t0 + 58_999_000_000L)
                    != UsbTrackRecoveryStateMachine.Decision.DECLINE_BUDGET_EXHAUSTED)
                throw new AssertionError("budget expired before oldest active timestamp reached 30s");
            if (sm.evaluateAndClaimRebuild(blockedFacts, t0 + 59_000_000_000L)
                    != UsbTrackRecoveryStateMachine.Decision.REBUILD_HOST_TRACK)
                throw new AssertionError("budget failed to renew when oldest timestamp expired at 59s");
            checks += 7;
        }

        // Order-independence check: permuting independent unsafe/observation facts produces identical decisions.
        {
            var a = new UsbTrackRecoveryStateMachine();
            var b = new UsbTrackRecoveryStateMachine();
            long t = 5_000_000_000L;
            var paused = new UsbTrackRecoveryStateMachine.RebuildFacts(
                    7, "/dev/bus/usb/001/007", 1L, 10L,
                    UsbTrackRecoveryStateMachine.FailureKind.FRESH_OPEN_BLOCKED,
                    true, true, false, false, false, false, false);
            var dolby = new UsbTrackRecoveryStateMachine.RebuildFacts(
                    7, "/dev/bus/usb/001/007", 1L, 11L,
                    UsbTrackRecoveryStateMachine.FailureKind.FRESH_OPEN_BLOCKED,
                    true, true, false, true, false, true, false);
            var valid = new UsbTrackRecoveryStateMachine.RebuildFacts(
                    7, "/dev/bus/usb/001/007", 1L, 12L,
                    UsbTrackRecoveryStateMachine.FailureKind.FRESH_OPEN_BLOCKED,
                    true, true, false, false, false, true, false);
            a.observeAttachment(7, "/dev/bus/usb/001/007", 1L);
            a.evaluateAndClaimRebuild(paused, t);
            a.evaluateAndClaimRebuild(dolby, t);
            var decA = a.evaluateAndClaimRebuild(valid, t);

            b.evaluateAndClaimRebuild(dolby, t);
            b.evaluateAndClaimRebuild(paused, t);
            b.observeAttachment(7, "/dev/bus/usb/001/007", 1L);
            var decB = b.evaluateAndClaimRebuild(valid, t);
            if (decA != decB || decA != UsbTrackRecoveryStateMachine.Decision.REBUILD_HOST_TRACK
                    || a.rebuildsInWindow(t) != b.rebuildsInWindow(t))
                throw new AssertionError("order-independence violated: " + decA + " vs " + decB);
            checks += 1;
        }

        checks += InvariantFuzzRunner.runSequences("usb-track-recovery", 0x71AC5EEDL, 2400, 48,
                new InvariantFuzzRunner.ModelSpec<RecoveryModel, RecoveryOp>() {
                    @Override public RecoveryModel initialState(DeterministicRng rng) { return new RecoveryModel(); }
                    @Override public RecoveryOp randomAction(RecoveryModel m, DeterministicRng rng) {
                        var ops = RecoveryOp.values();
                        return ops[rng.nextInt(ops.length)];
                    }
                    @Override public RecoveryModel step(RecoveryModel m, RecoveryOp op) {
                        var kind = recoverableKinds[(int) (m.currentStreamId % recoverableKinds.length)];
                        switch (op) {
                            case RECOVERABLE_REBUILD_SHORT_STEP, RECOVERABLE_REBUILD_NEAR_WINDOW_EDGE -> {
                                m.nowNs += op == RecoveryOp.RECOVERABLE_REBUILD_SHORT_STEP
                                        ? UsbTrackRecoveryStateMachine.MIN_BACKOFF_NS + 1_000_000L
                                        : 14_500_000_000L;
                                m.currentStreamId = m.sm.nextStreamId();
                                m.sm.recordFailure(m.currentStreamId, kind);
                                var facts = new UsbTrackRecoveryStateMachine.RebuildFacts(
                                        m.deviceId, m.devicePath, m.epoch, m.currentStreamId,
                                        m.sm.failureKindFor(m.currentStreamId, true, true, false),
                                        true, true, false, false, false, true, false);
                                int active = m.activeCountAt(m.nowNs);
                                var dec = m.sm.evaluateAndClaimRebuild(facts, m.nowNs);
                                if (active >= UsbTrackRecoveryStateMachine.MAX_REBUILDS_PER_WINDOW) {
                                    if (dec != UsbTrackRecoveryStateMachine.Decision.DECLINE_BUDGET_EXHAUSTED)
                                        throw new AssertionError("expected budget exhaustion, got " + dec);
                                } else {
                                    if (dec != UsbTrackRecoveryStateMachine.Decision.REBUILD_HOST_TRACK)
                                        throw new AssertionError("expected REBUILD_HOST_TRACK, got " + dec);
                                    m.approvedNs.add(m.nowNs);
                                    m.lastRebuiltStreamId = m.currentStreamId;
                                }
                            }
                            case CLOSE_PENDING_SHORT -> {
                                m.nowNs += 50_000_000L;
                                long sid = m.sm.nextStreamId();
                                var facts = new UsbTrackRecoveryStateMachine.RebuildFacts(
                                        m.deviceId, m.devicePath, m.epoch, sid, kind,
                                        true, true, false, false, false, true, true);
                                var dec = m.sm.evaluateAndClaimRebuild(facts, m.nowNs);
                                var expected = m.activeCountAt(m.nowNs) >= UsbTrackRecoveryStateMachine.MAX_REBUILDS_PER_WINDOW
                                        ? UsbTrackRecoveryStateMachine.Decision.DECLINE_BUDGET_EXHAUSTED
                                        : UsbTrackRecoveryStateMachine.Decision.WAIT_CLOSE;
                                if (dec != expected) throw new AssertionError("close-wait mismatch: " + dec + " vs " + expected);
                            }
                            case CLOSE_PENDING_EXPIRED -> {
                                long sid = m.sm.nextStreamId();
                                var facts = new UsbTrackRecoveryStateMachine.RebuildFacts(
                                        m.deviceId, m.devicePath, m.epoch, sid, kind,
                                        true, true, false, false, false, true, true);
                                var first = m.sm.evaluateAndClaimRebuild(facts, m.nowNs);
                                if (first == UsbTrackRecoveryStateMachine.Decision.WAIT_CLOSE) {
                                    m.nowNs += UsbTrackRecoveryStateMachine.MAX_CLOSE_WAIT_NS;
                                    var dec = m.sm.evaluateAndClaimRebuild(facts, m.nowNs);
                                    if (dec != UsbTrackRecoveryStateMachine.Decision.DECLINE_NOT_RECOVERABLE
                                            && dec != UsbTrackRecoveryStateMachine.Decision.DECLINE_BUDGET_EXHAUSTED)
                                        throw new AssertionError("expired close wait did not fail closed: " + dec);
                                } else if (first != UsbTrackRecoveryStateMachine.Decision.DECLINE_BUDGET_EXHAUSTED) {
                                    throw new AssertionError("unexpected initial close-wait decision: " + first);
                                }
                            }
                            case BACKOFF_STEP -> {
                                int active = m.activeCountAt(m.nowNs);
                                if (active > 0 && active < UsbTrackRecoveryStateMachine.MAX_REBUILDS_PER_WINDOW
                                        && m.nowNs - m.newestApprovedNs() < UsbTrackRecoveryStateMachine.MIN_BACKOFF_NS) {
                                    long sid = m.sm.nextStreamId();
                                    var facts = new UsbTrackRecoveryStateMachine.RebuildFacts(
                                            m.deviceId, m.devicePath, m.epoch, sid, kind,
                                            true, true, false, false, false, true, false);
                                    var dec = m.sm.evaluateAndClaimRebuild(facts, m.nowNs);
                                    if (dec != UsbTrackRecoveryStateMachine.Decision.WAIT_BACKOFF)
                                        throw new AssertionError("expected WAIT_BACKOFF, got " + dec);
                                }
                            }
                            case DUPLICATE_STREAM -> {
                                if (m.lastRebuiltStreamId > 0L) {
                                    m.nowNs += UsbTrackRecoveryStateMachine.MIN_BACKOFF_NS;
                                    var facts = new UsbTrackRecoveryStateMachine.RebuildFacts(
                                            m.deviceId, m.devicePath, m.epoch, m.lastRebuiltStreamId, kind,
                                            true, true, false, false, false, true, false);
                                    var dec = m.sm.evaluateAndClaimRebuild(facts, m.nowNs);
                                    if (dec != UsbTrackRecoveryStateMachine.Decision.DECLINE_ALREADY_REBUILT)
                                        throw new AssertionError("same failed stream rebuilt twice: " + dec);
                                }
                            }
                            case UNSAFE_DETACHED, UNSAFE_DISABLED, UNSAFE_QUARANTINED,
                                    UNSAFE_DOLBY, UNSAFE_NON_RECOVERABLE, UNSAFE_PAUSED -> {
                                long sid = m.sm.nextStreamId();
                                var fk = op == RecoveryOp.UNSAFE_NON_RECOVERABLE
                                        ? UsbTrackRecoveryStateMachine.FailureKind.NON_RECOVERABLE : kind;
                                var facts = new UsbTrackRecoveryStateMachine.RebuildFacts(
                                        m.deviceId, m.devicePath, m.epoch, sid, fk,
                                        op != RecoveryOp.UNSAFE_DISABLED,
                                        op != RecoveryOp.UNSAFE_DETACHED,
                                        op == RecoveryOp.UNSAFE_QUARANTINED,
                                        op == RecoveryOp.UNSAFE_DOLBY,
                                        false,
                                        op != RecoveryOp.UNSAFE_PAUSED,
                                        false);
                                var dec = m.sm.evaluateAndClaimRebuild(facts, m.nowNs);
                                if (dec != UsbTrackRecoveryStateMachine.Decision.DECLINE_NOT_RECOVERABLE)
                                    throw new AssertionError("unsafe rebuild granted for " + op + ": " + dec);
                            }
                            case SAME_ATTACHMENT_OBSERVE -> {
                                m.sm.observeAttachment(m.deviceId, m.devicePath, m.epoch);
                            }
                            case ADVANCE_HALF_WINDOW -> {
                                m.nowNs += 15_000_000_000L;
                            }
                            case WINDOW_EXPIRE -> {
                                m.nowNs += UsbTrackRecoveryStateMachine.WINDOW_NS;
                            }
                            case REPLUG_ATTACHMENT -> {
                                m.epoch++;
                                m.sm.observeAttachment(m.deviceId, m.devicePath, m.epoch);
                                m.approvedNs.clear();
                                m.lastRebuiltStreamId = 0L;
                            }
                            case SWITCH_OTHER_DAC -> {
                                m.deviceId = m.deviceId == 7 ? 9 : 7;
                                m.devicePath = "/dev/bus/usb/001/00" + m.deviceId;
                                m.epoch++;
                                m.sm.observeAttachment(m.deviceId, m.devicePath, m.epoch);
                                m.approvedNs.clear();
                                m.lastRebuiltStreamId = 0L;
                            }
                        }
                        return m;
                    }
                    @Override public void checkInvariants(RecoveryModel m, List<RecoveryOp> history) {
                        int expectedActive = m.activeCountAt(m.nowNs);
                        int actualActive = m.sm.rebuildsInWindow(m.nowNs);
                        if (actualActive != expectedActive
                                || actualActive < 0
                                || actualActive > UsbTrackRecoveryStateMachine.MAX_REBUILDS_PER_WINDOW)
                            throw new AssertionError("sliding-window count drift: actual="
                                    + actualActive + " expected=" + expectedActive);
                        // Verify EVERY sliding 30s interval in the attachment's approved history has <= 3 rebuilds!
                        for (int i = 0; i < m.approvedNs.size(); i++) {
                            long end = m.approvedNs.get(i);
                            int inWindow = 0;
                            for (int j = i; j >= 0 && end - m.approvedNs.get(j) < UsbTrackRecoveryStateMachine.WINDOW_NS; j--) {
                                inWindow++;
                            }
                            if (inWindow > UsbTrackRecoveryStateMachine.MAX_REBUILDS_PER_WINDOW)
                                throw new AssertionError("sliding-window safety violated: " + inWindow + " in 30s");
                        }
                        if (m.sm.failureKindFor(999_999L, true, false, false).recoverable()
                                || m.sm.failureKindFor(m.currentStreamId, true, false, true).recoverable())
                            throw new AssertionError("unready or detached stream classified recoverable");
                        if (UsbTrackRecoveryStateMachine.classifyNativeTerminalFailure("StopPreserveIntent", true, true).recoverable()
                                || UsbTrackRecoveryStateMachine.classifyNativeTerminalFailure("FreshOpen", true, false).recoverable())
                            throw new AssertionError("offline or StopPreserveIntent classified recoverable");
                    }
                    @Override public void checkLiveness(RecoveryModel m, List<RecoveryOp> history) {
                        long t = m.nowNs + UsbTrackRecoveryStateMachine.WINDOW_NS + UsbTrackRecoveryStateMachine.MIN_BACKOFF_NS;
                        long sid = m.sm.nextStreamId();
                        m.sm.recordFailure(sid, UsbTrackRecoveryStateMachine.FailureKind.FRESH_OPEN_BLOCKED);
                        var facts = new UsbTrackRecoveryStateMachine.RebuildFacts(
                                m.deviceId, m.devicePath, m.epoch, sid,
                                m.sm.failureKindFor(sid, true, true, false),
                                true, true, false, false, false, true, false);
                        if (m.sm.evaluateAndClaimRebuild(facts, t) != UsbTrackRecoveryStateMachine.Decision.REBUILD_HOST_TRACK)
                            throw new AssertionError("recovery failed to become live after window expiry");
                    }
                },
                UsbTrackRecoveryStateMachine.class);
    }
}
