package com.excent.audioenhancer;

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
import com.excent.audioenhancer.usb.model.UsbAttachmentPortStateMachine;
import com.excent.audioenhancer.usb.model.UsbAttachmentPortStateMachine.Port;
import com.excent.audioenhancer.usb.model.UsbPcmTrackGuardStateMachine;
import com.excent.audioenhancer.usb.model.UsbPcmTrackGuardStateMachine.Write;
import com.excent.audioenhancer.usb.model.UsbCloseBarrierStateMachine;
import com.excent.audioenhancer.usb.model.UsbCloseBarrierStateMachine.Action;
import com.excent.audioenhancer.usb.model.UsbTransportHealthStateMachine;
import com.excent.audioenhancer.usb.model.UsbTransportHealthStateMachine.Decision;
import com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine;
import com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.Level;
import com.excent.audioenhancer.selection.model.SpatialTakeoverStateMachine;
import com.excent.audioenhancer.selection.model.SelectionOverrideStateMachine;
import com.excent.audioenhancer.sing.model.SingProcessorFallbackStateMachine;
import com.excent.audioenhancer.sing.model.SingSessionStateMachine;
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
import java.nio.ByteBuffer;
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

    public static void main(String[] args) {
        testFuzzRunnerCounterexampleShrinking();
        testSingSlotArbitrationAndMotionInvariants();
        testPlaybackSessionRandomizedInvariants();
        testNeriPolicyNoSrcInvariants();
        testLyricsHolds();
        testChromeAndPolicy();
        testPcmGuard();
        testPorts();
        testCloseBarrier();
        testTransportHealth();
        testVolumeSafety();
        testIndependentUsbObservations();
        testIndependentReceipts();
        sequences("spatial commands", 0x53E1L, SpatialTrace::new);
        sequences("override tokens", 0x53E2L, OverrideTrace::new);
        sequences("Sing fallback", 0x53E3L, FallbackTrace::new);
        sequences("Sing session", 0x53E4L, SingTrace::new);
        sequences("route phases", 0x53E5L, RouteTrace::new);
        sequences("route tickets", 0x53E9L, RouteTicketTrace::new);
        sequences("mixer leases", 0x53E6L, MixerTrace::new);
        sequences("badge avoidance", 0x53E7L, BadgeTrace::new);
        testSingClockAndMenuMaterialPolicies();
        testUsbDacVolumeMemoryInvariants();
        sequences("volume sync fault isolation", 0xDAC055L, VolumeSyncTrace::new);
        sequences("volume receipts", 0xDAC048L, VolumeReceiptTrace::new);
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
    // 2. SingSlotContent priority & SingBadgeMotion randomized invariant fuzzing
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
            SingBadgeMotion motion, WaveMotionStateMachine wave,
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

        // 2b. Randomized time/frame sequence invariants on SingBadgeMotion
        checks += InvariantFuzzRunner.runSequences(
                "sing-badge-motion",
                0x7712L,
                2000,
                25,
                new InvariantFuzzRunner.ModelSpec<MotionModelState, MotionStep>() {
                    @Override
                    public MotionModelState initialState(InvariantFuzzRunner.DeterministicRng rng) {
                        return new MotionModelState(new SingBadgeMotion(), new WaveMotionStateMachine(), 0L, 1_000L, -1L, false, false);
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
                        boolean active = s.motion.active(nextFrames, nextNow, a.animationsEnabled);
                        if (!a.animationsEnabled && active) {
                            throw new AssertionError("Wave animation must stop immediately when system animations are disabled");
                        }
                        if (nextLastAdvance < 0 && active) {
                            throw new AssertionError("Motion cannot activate before a positive frame advance or after rewind");
                        }
                        if (nextLastAdvance >= 0 && nextNow - nextLastAdvance > 320L && active) {
                            throw new AssertionError("Motion must quiesce >320ms after separated frames stop advancing");
                        }
                        if (s.wave.step(nextFrames, nextNow, a.animationsEnabled) != active
                                || active != (a.animationsEnabled && nextLastAdvance >= 0
                                        && nextNow - nextLastAdvance <= 320)) {
                            throw new AssertionError("Wave progress window or adapter mismatch");
                        }
                        return new MotionModelState(s.motion, s.wave, nextFrames, nextNow, nextLastAdvance, true, active);
                    }

                    @Override
                    public void checkInvariants(MotionModelState state, List<MotionStep> history) {}

                    @Override
                    public void checkLiveness(MotionModelState finalState, List<MotionStep> history) {
                        // Liveness/quiescence: after 400ms of zero frame progress, wave MUST rest
                        boolean stillMoving = finalState.motion.active(finalState.frames, finalState.nowMs + 400L, true);
                        if (stillMoving || finalState.wave.step(finalState.frames, finalState.nowMs + 321, true)) {
                            throw new AssertionError("SingBadgeMotion failed quiescence liveness after 400ms pause");
                        }
                    }
                });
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
                });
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
                });
        checks += InvariantFuzzRunner.verifyOrderIndependence("plugin-policy", 0xFACADEL, 2000, 5,
                rng -> {
                    var tiers = rng.shuffledCopy(Settings.TIERS);
                    var track = rng.nextInt(6) == 0 ? TrackPolicyFacts.empty() : new TrackPolicyFacts(
                            true, rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean(),
                            rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean(),
                            rng.nextBoolean(), rng.nextBoolean() ? rng.pick(tiers) : null,
                            tiers.subList(0, rng.nextInt(tiers.size() + 1)));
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
                                    || result.bypassUsbForNativeDolby())
                                throw new AssertionError("Sing lost priority");
                        } else if (cap.deferSpatialForUsb()
                                && !PluginPolicyReducer.POLICY_DEFER.equals(result.spatialPolicy()))
                            throw new AssertionError("USB did not defer spatial");
                        boolean allowed = cap.usbExclusiveActive() && cap.usbSystemFallbackAllowed();
                        if (result.usbNativeDolbyAllowed() != allowed
                                || result.bypassUsbForNativeDolby() != (allowed && track.hasSnapshot()
                                    && track.hasItem() && track.encodedDolby() && !track.singStereoOnly()))
                            throw new AssertionError("native bypass mismatch");
                    }
                    return result;
                });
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
                });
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
                });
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
                });
    }

    private enum HealthEvent { DRY, ADVANCE, STALL, PAUSED, FRESH, FRESH_QUEUED, FRESH_UNPLAYED, EXTEND }
    private static final class HealthModel {
        final UsbTransportHealthStateMachine health = new UsbTransportHealthStateMachine();
        long now = 1, head, lastRetry, lastPause;
        boolean attempted, extended;
    }

    private static void testTransportHealth() {
        checks += InvariantFuzzRunner.runSequences("transport-health", 0xDACC0DEL, 2000, 42,
                new InvariantFuzzRunner.ModelSpec<HealthModel, HealthEvent>() {
                    public HealthModel initialState(DeterministicRng rng) { return new HealthModel(); }
                    public HealthEvent randomAction(HealthModel m, DeterministicRng rng) {
                        return rng.pick(HealthEvent.values());
                    }
                    public HealthModel step(HealthModel m, HealthEvent e) {
                        var h = m.health;
                        switch (e) {
                            case DRY -> {
                                boolean waiting = h.waitingForInput();
                                h.sample(m.now, true, m.head, m.head, true);
                                m.now += 700_000_000L;
                                Decision dry = h.sample(m.now, true, m.head, m.head, true);
                                boolean eligible = m.lastPause == 0 || m.now - m.lastPause >= 30_000_000_000L;
                                if (dry != (waiting ? Decision.NONE : eligible ? Decision.PAUSE_DRY : Decision.WAIT)
                                        || !h.waitingForInput()) throw new AssertionError("dry misclassified");
                                if (dry == Decision.PAUSE_DRY) h.dryPauseConfirmed(m.lastPause = m.now);
                            }
                            case ADVANCE, PAUSED -> {
                                m.now += 10_000_000_000L;
                                if (e == HealthEvent.ADVANCE) m.head++;
                                var result = h.sample(m.now, e == HealthEvent.ADVANCE, m.head, m.head, false);
                                if (result == Decision.REARM || result == Decision.STOP)
                                    throw new AssertionError("progress or pause treated as stall");
                            }
                            case STALL -> {
                                m.now += 3_000_000_001L;
                                var result = h.sample(m.now, true, m.head, m.head + 1, false);
                                if (result == Decision.REARM) {
                                    if (m.lastRetry != 0 && m.now - m.lastRetry < 30_000_000_000L)
                                        throw new AssertionError("rearm budget");
                                    h.rearmed(m.lastRetry = m.now);
                                    h.markProgress(m.now);
                                } else if (result != Decision.STOP || m.lastRetry == 0)
                                    throw new AssertionError("missed bus stall");
                            }
                            case FRESH, FRESH_QUEUED, FRESH_UNPLAYED -> {
                                boolean allowed = h.claimFreshOpen(m.head + (e == HealthEvent.FRESH_UNPLAYED ? 1 : 0),
                                        m.head, e == HealthEvent.FRESH_QUEUED ? 1 : 0);
                                if (allowed != (!m.attempted && e == HealthEvent.FRESH))
                                    throw new AssertionError("unsafe fresh open");
                                if (allowed) h.reopened(m.head);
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
                    }
                    public void checkLiveness(HealthModel m, List<HealthEvent> history) {
                        m.head++;
                        m.now += 30_000_000_000L;
                        m.health.sample(m.now, true, m.head, m.head, false);
                        if (m.health.waitingForInput()
                                || m.health.sample(m.now + 3_000_000_000L, true, m.head, m.head + 1, false) != Decision.NONE
                                || m.health.sample(m.now + 3_000_000_001L, true, m.head, m.head + 1, false) != Decision.REARM)
                            throw new AssertionError("progress did not renew recovery budget");
                    }
                });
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
    private record GainEvent(int kind, int cap, int outstanding, int queued) {}

    private static void testVolumeSafety() {
        checks += InvariantFuzzRunner.runSequences("volume-safety", 0xA77EL, 2000, 36,
                new InvariantFuzzRunner.ModelSpec<GainModel, GainEvent>() {
                    public GainModel initialState(DeterministicRng rng) { return new GainModel(); }
                    public GainEvent randomAction(GainModel m, DeterministicRng rng) {
                        return new GainEvent(rng.nextInt(9), rng.nextInt(16), rng.nextInt(3), rng.nextInt(3));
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
                        boolean allow = UsbVolumeSafetyStateMachine.canRestore(true, 80 + e.outstanding, 20, 60, e.queued);
                        if (allow != (e.outstanding == 0 && e.queued == 0))
                            throw new AssertionError("unity replay after hardware restore");
                        return m;
                    }
                    public void checkInvariants(GainModel m, List<GainEvent> history) {
                        if (m.tail.tailLimit() != m.ceiling || m.safety.explicitMute() != m.muted)
                            throw new AssertionError("tail or mute intent drift");
                    }
                    public void checkLiveness(GainModel m, List<GainEvent> history) {
                        m.tail.hardwareVerified(m.epoch);
                        if (m.tail.verificationDue(true, true, m.epoch + 999_999_999L)
                                || !m.tail.verificationDue(true, true, m.epoch + 1_000_000_000L))
                            throw new AssertionError("verification interval");
                        m.tail.muteTail();
                        if (m.tail.tailLimit() != 0) throw new AssertionError("mute did not settle");
                        long old = m.safety.lease(7, "p", m.epoch);
                        if (old != m.safety.lease(7, "p", m.epoch)
                                || old == m.safety.lease(7, "p", m.epoch + 1) || m.safety.explicitMute() != m.muted)
                            throw new AssertionError("mute preference lost on replug");
                    }
                });
    }

    private record UsbObservation(int kind, int value) {}
    private record SettledUsb(boolean quarantine, boolean pending, boolean waiting, boolean extended,
                              boolean announced, int ceiling, boolean muted) {}

    private static void testIndependentUsbObservations() {
        checks += InvariantFuzzRunner.verifyOrderIndependence("usb-independent-observations",
                0x3C105EL, 2000, 5,
                rng -> List.of(new UsbObservation(0, rng.nextIntRange(1, 5)),
                        new UsbObservation(1, rng.nextBoolean() ? 2 : 3),
                        new UsbObservation(2, rng.nextBoolean() ? 750 : 250),
                        new UsbObservation(3, rng.nextInt(2)),
                        new UsbObservation(4, rng.nextInt(16)), new UsbObservation(4, rng.nextInt(16)),
                        new UsbObservation(5, rng.nextInt(2)), new UsbObservation(6, rng.nextInt(2))),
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
                        }
                    }
                    if (!gain.safety.explicitMute()) throw new AssertionError("stale raw gain cleared mute");
                    return new SettledUsb(barrier.quarantined(), barrier.pending(), health.waitingForInput(),
                            health.extendedBuffer(), announced, gain.tail.tailLimit(), gain.safety.explicitMute());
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

    private static void sequences(String name, long seed, java.util.function.Supplier<Trace> factory) {
        checks += InvariantFuzzRunner.runSequences(name, seed, 2000, 40,
                new InvariantFuzzRunner.ModelSpec<Trace, Integer>() {
                    public Trace initialState(DeterministicRng rng) { return factory.get(); }
                    public Integer randomAction(Trace state, DeterministicRng rng) { return rng.nextInt(256); }
                    public Trace step(Trace state, Integer action) { state.step(action); return state; }
                    public void checkInvariants(Trace state, List<Integer> history) { state.verify(); }
                    public void checkLiveness(Trace state, List<Integer> history) { state.settle(); }
                });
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
        boolean automatic = true, interactive = true;
        public void step(int a) {
            var prior = selection.capture(spatial, 1);
            switch (a % 13) {
                case 0 -> { if (interactive) selection.select(Mode.HIGH, 44100, prior); }
                case 1 -> { if (interactive && automatic) selection.select(null, 0, null); }
                case 2 -> selection.invalidate();
                case 3 -> { selection.changeSing(true); selection.forceStereo(Mode.HIGH, prior); }
                case 4 -> { selection.cancelSingReload(); selection.changeSing(false); selection.restorePin(automatic, interactive); }
                case 5 -> { if (selection.current(token)) selection.confirm(); }
                case 6 -> { if (!selection.awaiting()) selection.settled(); }
                case 7 -> {
                    if (!selection.corrected(1) && !selection.awaiting()) selection.correct(1, prior);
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
                default -> selection.reset();
            }
        }
        public void verify() {
            check(selection.token() >= token && !selection.current(selection.token() - 1)
                    && (!selection.awaiting() || selection.switching()), "reload token or switching drift");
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
            check(!selection.current(token) && !selection.switching() && selection.manualMode() == null,
                    "reload did not retire");
            selection.restorePin(automatic, interactive);
            check(selection.overrideState() == PlaybackSession.ControlMode.NATIVE,
                    "expired or dropped pin resurrected by Sing restorePin");
            selection.newDecision();
            check(!selection.corrected(1), "correction budget never renewed");
        }
    }

    private static final class FallbackTrace implements Trace {
        final SingProcessorFallbackStateMachine fault = new SingProcessorFallbackStateMachine();
        final SingProcessorFallbackStateMachine.Deadline deadline = new SingProcessorFallbackStateMachine.Deadline();
        final Throwable error = new IllegalStateException("test");
        long now, since = -1;
        boolean shortTail;
        public void step(int a) {
            now += (a + 1) * 5L;
            switch (a % 8) {
                case 0 -> { deadline.reset(); since = -1; shortTail = a > 100; fault.enable(); }
                case 1 -> { fault.flush(); fault.resetStream(); }
                case 2 -> {
                    long token = fault.getGeneration();
                    boolean first = fault.getPending() == null;
                    fault.latch(error);
                    check(fault.getGeneration() == token + (first ? 1 : 0), "duplicate fatal receipt");
                }
                case 3 -> { deadline.progress(now); since = now; }
                case 4 -> check(!fault.report(true, false, true), "short tail killed microphone");
                case 5 -> fault.report(true, false, false);
                default -> {
                    if (since < 0) since = now;
                    boolean due = now - since >= (shortTail ? 1000 : 4000);
                    check(deadline.expired(now, true, 0, 0, shortTail ? 9 : 10, shortTail, 10) == due,
                            "startup deadline mismatch");
                    if (due) {
                        check(deadline.getShortTailBypass() == shortTail, "wrong tail disposition");
                        deadline.reset();
                        since = -1;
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
        UsbRouteTicketStateMachine ticket = new UsbRouteTicketStateMachine(
                generation, UsbRoutePhaseStateMachine.Mode.EXCLUSIVE, false, false, true);
        boolean expectedDeferred;
        boolean pausedOrStopped;
        public void step(int a) {
            switch (a % 9) {
                case 0 -> {
                    // Cold-start play() blocked by a late platform owner while STABLE EXCLUSIVE.
                    boolean setPending = ticket.recordConflictingPlay(
                            false, true, UsbRoutePhaseStateMachine.Phase.STABLE, generation, Kind.CONTROLLED);
                    check(!setPending, "managed non-pending ticket stores deferred play internally");
                    if (!ticket.blocked() && !ticket.released() && ticket.generation() == generation) {
                        expectedDeferred = true;
                        pausedOrStopped = false;
                    }
                }
                case 1 -> {
                    ticket.onControl("pause");
                    expectedDeferred = false;
                    pausedOrStopped = true;
                }
                case 2 -> {
                    ticket.onControl("stop");
                    expectedDeferred = false;
                    pausedOrStopped = true;
                }
                case 3 -> {
                    ticket.onControl("setVolume");
                    // Volume changes must NOT cancel a pending deferred play.
                }
                case 4 -> {
                    if (!ticket.blocked() && !ticket.released()) {
                        boolean resume = ticket.enter(Kind.CONTROLLED, false, false, generation);
                        check(resume == (expectedDeferred && ticket.generation() == generation),
                                "write() resumeDeferredPlay mismatch: expected=" + expectedDeferred + " got=" + resume);
                        if (pausedOrStopped) check(!resume, "pause/stop must suppress deferred play resume");
                        expectedDeferred = false;
                        ticket.leave();
                    }
                }
                case 5 -> {
                    if (!ticket.blocked() && !ticket.released()) {
                        boolean resume = ticket.enter(Kind.CONTROLLED, true, false, generation);
                        check(!resume, "explicit play() call must not double-trigger resumeDeferredPlay");
                        expectedDeferred = false;
                        ticket.leave();
                    }
                }
                case 6 -> {
                    ticket.revokeAdmission();
                    expectedDeferred = false;
                }
                case 7 -> {
                    generation++;
                    expectedDeferred = false;
                }
                default -> {
                    ticket.markReleased();
                    expectedDeferred = false;
                }
            }
        }
        public void verify() {
            if (ticket.blocked() || ticket.released()) {
                check(!ticket.deferredPlay(), "blocked or released ticket retained deferredPlay");
            }
            check(ticket.inFlight() == 0, "unbalanced ticket in-flight count");
        }
        public void settle() {
            long g = ++generation;
            var fresh = new UsbRouteTicketStateMachine(g, UsbRoutePhaseStateMachine.Mode.EXCLUSIVE, false, false, true);
            fresh.recordConflictingPlay(false, true, UsbRoutePhaseStateMachine.Phase.STABLE, g, Kind.CONTROLLED);
            check(fresh.deferredPlay(), "conflicting cold-start play must be preserved");
            boolean resumed = fresh.enter(Kind.CONTROLLED, false, false, g);
            fresh.leave();
            check(resumed && !fresh.deferredPlay(), "first post-release write must consume and resume deferred play");
            boolean secondWrite = fresh.enter(Kind.CONTROLLED, false, false, g);
            fresh.leave();
            check(!secondWrite, "subsequent write must not re-trigger deferred play");
        }
    }

    private static final class RouteTrace implements Trace {
        final UsbRoutePhaseStateMachine route = new UsbRoutePhaseStateMachine();
        int creating, calls, late;
        public void step(int a) {
            long token = route.generation();
            var before = route.actual();
            switch (a % 11) {
                case 0 -> { route.beginCreation(); creating++; }
                case 1 -> { if (creating > 0) { route.finishCreation(); creating--; } }
                case 2 -> { route.enter(); calls++; }
                case 3 -> { if (calls > 0) { route.leave(); calls--; } }
                case 4 -> route.start(token);
                case 5 -> route.commit(token);
                case 6 -> route.fail(token, "error");
                case 7 -> { route.lateOwner(); late++; }
                case 8 -> { if (late > 0) { route.releaseLateOwner(); late--; } }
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
                    && route.awaitingLateRelease() == (late > 0 && phase == UsbRoutePhaseStateMachine.Phase.STABLE),
                    "route phase or owner drift");
        }
        public void settle() {
            while (creating-- > 0) route.finishCreation();
            while (calls-- > 0) route.leave();
            while (late-- > 0) route.releaseLateOwner();
            long token = route.request(UsbRoutePhaseStateMachine.Mode.NATIVE);
            if (route.phase() != UsbRoutePhaseStateMachine.Phase.STABLE)
                check(route.start(token) && route.commit(token), "native handback blocked");
            route.close();
            route.fail(token, "late");
            check(route.actual() == UsbRoutePhaseStateMachine.Mode.NATIVE
                    && route.phase() == UsbRoutePhaseStateMachine.Phase.CLOSED, "terminal route reopened");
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
        public void step(int a) {
            int id = a % 5;
            switch (a % 8) {
                case 0, 1 -> { glowing.add(id); badge.nativeGlow(id, true); }
                case 2 -> { glowing.remove(id); badge.nativeGlow(id, false); }
                case 3 -> { enabled = true; badge.modeChanged(true); }
                case 4 -> { enabled = false; badge.modeChanged(false); }
                case 5 -> badge.seek();
                case 6 -> badge.cooldown(badge.state().sequence());
                default -> { badge.reset(); glowing.clear(); enabled = false; }
            }
        }
        public void verify() {
            var state = badge.state();
            check(!badge.cooldown(state.sequence() - 1) && state.equals(badge.state())
                    && state.enabled() == enabled && (state.active() || !enabled && glowing.isEmpty()),
                    "visible native pill lost its slot");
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
        UsbDacVolumeSyncStateMachine sync = new UsbDacVolumeSyncStateMachine();
        Map<String, RememberedVolume> disk = new java.util.LinkedHashMap<>();
        boolean diskFileExists;
        long nowMs = 1_000L;

        VolumeSyncTrace() {
            sync.onDiskLoaded(LoadStatus.MISSING, Collections.emptyMap());
        }

        public void step(int a) {
            nowMs += 10L;
            int idx = a % dacs.length;
            DacIdentity dac = dacs[idx];
            switch ((a / 3) % 8) {
                case 0, 1, 2 -> {
                    // User commit (mute, low, or high), with random write/read/delete faults.
                    int val = (a / 24) % 3 == 0 ? 0 : (a / 24) % 3 == 1 ? 2 : 12;
                    boolean muted = val == 0;
                    boolean diskUnreadable = (a & 0x40) != 0;
                    boolean writeFails = (a & 0x20) != 0;
                    boolean deleteFails = (a & 0x80) != 0;
                    CommitPlan plan = sync.stageCommit(dac, CommitSource.EXPLICIT_SLIDER, true, true, val, 15, muted, nowMs);
                    if (plan.needsDiskReload()) {
                        if (diskUnreadable) {
                            sync.onSaveFailed(dac, val, 15, muted);
                            return;
                        }
                        sync.onDiskLoaded(diskFileExists ? LoadStatus.LOADED : LoadStatus.MISSING, disk);
                        plan = sync.stageCommit(dac, CommitSource.EXPLICIT_SLIDER, true, true, val, 15, muted, nowMs);
                    }
                    check(!plan.refused() && plan.snapshotToSave() != null, "synced valid commit must produce plan");
                    // Invariant (#3): No tombstoned key may be written back to disk by another DAC's save.
                    for (String tomb : sync.tombstonesSnapshot()) {
                        if (!tomb.equals(dac.storageKey())) {
                            check(!plan.snapshotToSave().containsKey(tomb),
                                    "tombstoned DAC resurrected during another DAC's save");
                        }
                    }
                    // Invariant (#7): When disk was previously unread and reloaded, existing unrelated disk keys survive.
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
                        boolean allowPurge = sync.onSaveFailed(dac, val, 15, muted);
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
                    // Simulate restart with temporary startup read failure!
                    sync = new UsbDacVolumeSyncStateMachine();
                    sync.onDiskReadFailed();
                    check(!sync.diskSynced(), "startup read failure leaves diskSynced false");
                    // While unreadable, stageCommit MUST request disk reload rather than blindly overwriting disk.
                    CommitPlan blocked = sync.stageCommit(dac, CommitSource.EXPLICIT_SLIDER, true, true, 5, 15, false, nowMs);
                    check(blocked.needsDiskReload() && blocked.snapshotToSave() == null,
                            "Issue #7: unreadable store must refuse blind overwrite");
                }
                case 4 -> {
                    // Simulate clean restart from persisted disk.
                    sync = new UsbDacVolumeSyncStateMachine();
                    sync.onDiskLoaded(diskFileExists ? LoadStatus.LOADED : LoadStatus.MISSING, disk);
                }
                case 5 -> {
                    // Opportunistic tombstone flush once disk is writable.
                    Map<String, RememberedVolume> flush = sync.stageTombstoneFlush();
                    if (flush != null) {
                        for (String tomb : sync.tombstonesSnapshot()) {
                            check(!flush.containsKey(tomb), "tombstone flush must strip tombstoned key");
                        }
                        disk = new java.util.LinkedHashMap<>(flush);
                        diskFileExists = true;
                        sync.onSaveSucceeded(flush);
                    }
                }
                case 6 -> {
                    // Clear all succeeds.
                    disk.clear();
                    diskFileExists = false;
                    sync.onClearSucceeded();
                }
                default -> {
                    // Resolve initial level: tombstoned keys must never auto-restore > 1.
                    RestoreDecision d = sync.resolveInitialLevel(dac, 15, true, false, true, false);
                    if (sync.tombstonesSnapshot().contains(dac.storageKey())) {
                        check(d.level() == 1 && !d.restoredFromMemory(), "tombstoned DAC must stay unseen 1/15");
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
            // Once disk is readable and writable, tombstones flush cleanly and disk == memory.
            if (!sync.diskSynced()) {
                sync.onDiskLoaded(diskFileExists ? LoadStatus.LOADED : LoadStatus.MISSING, disk);
            }
            Map<String, RememberedVolume> flush = sync.stageTombstoneFlush();
            if (flush != null) {
                disk = new java.util.LinkedHashMap<>(flush);
                diskFileExists = true;
                sync.onSaveSucceeded(flush);
            }
            check(!sync.hasPendingTombstones() && sync.diskSynced(), "sync failed to converge");
        }
    }

    private static final class VolumeReceiptTrace implements Trace, UsbVolume.SystemVolume {
        final DacIdentity[] ids = {
                DacIdentity.of(0x1234, 0x5678, "ABC/1", "", "Twin"),
                DacIdentity.of(0x1234, 0x5678, "ABC_1", "", "Twin") };
        final int[] saved = {-1, -1};
        final UsbDacVolumeCoordinator memory = new UsbDacVolumeCoordinator(null, true, false, () -> 1L);
        long now;
        int index = 1;
        boolean enabled = true;
        public UsbVolume.Reading read() { return new UsbVolume.Reading(1L, "USB", 0, 15, index, false); }
        public void write(int value, java.util.function.BooleanSupplier current) { index = value; }

        public void step(int a) {
            int owner = a % 2;
            now += 1_000_000_000L;
            int event = (a / 2) % 10;
            var id = ids[owner];
            var volume = new UsbVolume(() -> now);
            index = 1;
            var start = volume.update(this, null, 0, () -> true);
            int previous = (a / 20) % 12 + 1;
            var prior = volume.update(this, start, previous, () -> true);
            long epoch = memory.epoch();
            index = event == 1 ? previous + 1 : previous - 1;
            var step = new UsbVolume.Step(prior, event == 2 ? previous + 1 : previous,
                    event == 3 ? index + 1 : index, event == 4 ? now - 350_000_001L : now);
            if (event == 5) volume.beginTrack(2);
            if (event == 6) {
                memory.clearAll(null);
                java.util.Arrays.fill(saved, -1);
            }
            if (event == 7) memory.updatePolicy(enabled = !enabled, false);
            var next = volume.update(this, null, 0, () -> true, step);
            boolean verified = event != 8;
            float gain = event == 9 ? (next.muted ? 1f : 0f) : next.ratio();
            boolean committed = memory.recordLiveCommit(id, verified, fact(prior), fact(next), null, 0,
                    step.confirmed, prior.token, epoch, gain, null);
            boolean allowed = enabled && (event == 0 || event == 1);
            check(committed == allowed, "system receipt accepted without matching proof or lost valid input");
            if (allowed) saved[owner] = index;
        }

        private Level fact(UsbVolume.View v) { return new Level(v.token, v.value, v.max, v.muted); }

        public void verify() {
            for (int i = 0; i < ids.length; i++) {
                var decision = memory.resolveInitialLevel(ids[i], 15, true, false);
                boolean seen = enabled && saved[i] >= 0;
                check(decision.restoredFromMemory() == seen && decision.level() == (seen ? saved[i] : 1),
                        "user receipt crossed a serial number or policy generation");
            }
        }
        public void settle() {
            memory.clearAll(null);
            memory.updatePolicy(true, true);
            check(memory.rememberedCount() == 0 && memory.resolveInitialLevel(ids[0], 15, true, false).level() == 1,
                    "clear did not restore safe first step");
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

        // Monotonic persistence identity refinement: upgrades null/fallback -> serial, never downgrades
        DacIdentity emptyProd = DacIdentity.of(0x1234, 0x5678, null, "Acme", "");
        DacIdentity fullProd = DacIdentity.of(0x1234, 0x5678, null, "Acme", "DAC Pro");
        DacIdentity serialSame = DacIdentity.of(0x1234, 0x5678, "SER-9", "Acme", "DAC Pro");
        DacIdentity otherVid = DacIdentity.of(0x9999, 0x5678, "OTHER", "Other", "Other");
        check(DacIdentity.refine(null, serialSame).equals(serialSame), "null refines to recovered serial");
        check(DacIdentity.refine(emptyProd, fullProd).equals(fullProd), "empty product refines to full product");
        check(DacIdentity.refine(fullProd, emptyProd).equals(fullProd), "transient missing product never downgrades");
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
                });
    }
}
