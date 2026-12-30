package com.excent.audioenhancer;

import com.excent.audioenhancer.ui.chrome.PlayerChromeArbitrator.WaveMotionStateMachine;
import com.excent.audioenhancer.ui.chrome.SingMicStateMachine;
import org.francasio.sing.audio.PcmOutput;
import org.francasio.sing.audio.VrChunking;
import org.francasio.sing.audio.backend.MnnInferenceBackend;
import org.francasio.sing.audio.backend.SingModelSpec;
import android.content.Context;
import android.view.MotionEvent;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.tools.*;

/**
 * Pure-JVM verification suite for AM++ Sing vocal separation integration:
 * stem mixing math, multi-format PCM round-trips, VR chunking, Xiaomi 17 / SoC detection,
 * backend fallback planning, model catalog & SHA-256 integrity, config backward compatibility,
 * clock sync, and Dolby Atmos temporary stereo switching & restoration.
 */
public final class SingChecks {
    private static int checks = 0;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAILED: " + message);
        checks++;
    }

    private static void checkNear(float actual, float expected, float eps, String message) {
        if (Math.abs(actual - expected) > eps) {
            throw new AssertionError("FAILED: " + message + " (expected=" + expected + ", actual=" + actual + ")");
        }
        checks++;
    }

    private static void testSpatialSingCommands() {
        var seq = new java.util.concurrent.atomic.AtomicLong();
        var session = new PlaybackSession(seq);
        session.setConfiguration(true, true, true);
        var item = new PlaybackSession.Item(90, "78887", "", "", 1, 0, false);
        session.onPlaybackPositionEvent(90, item, 1, false);
        var state = SpatialBadgeBridge.ExternalSpatialState.read(Map.of("se_version", 2, "se_pid", 5,
                "se_ready", true, "se_can_takeover", true), 5);
        long id = session.snapshot().sessionId;
        session.requestSpatial(id, state);
        session.requestSingStereoMode(true, null);
        session.requestSingStereoMode(true, null);
        var snap = session.snapshot();
        var blocked = new SpatialBadgeBridge.AeOutboundState(true,true,snap.singStereoOnly,false,true,
                id,item,"MANUAL_ATMOS",seq.get());
        check(blocked.cmdSeq == 2 && blocked.policy.equals("SING_BLOCKED")
                && Boolean.TRUE.equals(blocked.values.get("ae_sing_active")), "Sing blocks spatial only once");
        session.requestSingStereoMode(false, null);
        snap = session.snapshot();
        check(seq.get() == 3 && snap.manualMode == Mode.ATMOS && !snap.singStereoOnly && snap.switching,
                "Sing release reissues manual override");
        session.acknowledgeSpatial(SpatialBadgeBridge.ExternalSpatialState.read(Map.of("se_version", 2, "se_pid", 5,
                "se_ready", true, "se_active", true, "se_active_track_id", "78887", "se_phase", "ACTIVE", "se_ack_cmd_seq", 1L), 5));
        check(session.snapshot().switching, "ignore pre-Sing acknowledgement");
        session.requestSingStereoMode(true, null);
        session.releaseSingForTransition();
        check(seq.get() == 5 && !session.snapshot().singStereoOnly, "crossfade releases SE block");
    }

    public static void main(String[] args) throws Throwable {
        testSpatialSingCommands();
        testStemMixerMath();
        testFrameEnvelope();
        testMdxQuality();
        testPerformanceAndTail();
        testExitFadeMonotonicContinuityAndShortTailNoPull();
        testSingPriority();
        testSingDeliveryRegressions();
        testLyricsSlider();
        testMic();
        testSliderTouchOwnership();
        testLyricsControls();
        testPcmRoundTrips();
        testVrChunking();
        testDeviceProfiles();
        testRecommendationCopy();
        testBackendFallbackPlanner();
        testModelCatalogAndIntegrity();
        testConfigAndSettingsCompatibility();
        testClockSync();
        testDolbyAtmosTemporarySwitchLifecycle();
        testHostVocalsGuard();
        testSingProxyAudioProcessor();
        testPcmTimeline();
        testFallbackBurstOrdering(16);
        testPrimingDeadlines();
        testPrimedOutputWithoutInput();
        testLateInferenceFailureWithoutInput();
        testFatalPcmAllocatorFailure();
        testLosslessFloatConfigurationExtraction();
        testRuntimeArtifactDigests();
        testRuntimeCache();
        testFadeObserver();
        testHookRelease();
        testSingBadgeAvoidanceModes();
        testModelCatalogUiMetadata();
        testAutoMixProcessorOrdering();
        testMultiDeckOwnerIsolation();
        testMnnPrecisionFlagResolution();
        testConfigureAndCreateAudioProcessorsHooks();
        testTrackedBadgeViewsWeakGc();
        testSingStereoTimeoutStopsWithoutInfiniteRetry();
        testDisableMenuDuringSingDoesNotResurrectManualPin();
        testPreloadedNextSongRestoresDolbyAfterSingOff();
        testNativeDolbyBlockedWhileSingActive();
        System.out.println(checks + " Sing integration checks passed");
    }

    private static void testFrameEnvelope() throws Exception {
        for (int rate : new int[]{44100, 48000, 96000}) {
            var envelope = new SingGainEnvelope();
            envelope.prepare(0f, 1f, rate, true, false);
            check(envelope.getVocal() == 0f && envelope.getAccompaniment() == 1f, "default first frame uses selected mix");
            for (int block : new int[]{1, 256, 1024, 8192}) {
                envelope.reset();
                envelope.prepare(0f, 1f, rate, true, false);
                int length = rate * 350 / 1000;
                for (int i = 0; i < length; i++) {
                    if (i % block == 0) envelope.prepare(1f, 0f, rate, true, false);
                    envelope.advance();
                    if (i + 1 == length / 2) {
                        checkNear(envelope.getVocal(), 0.5f, 0.001f, "time-based vocal ramp");
                        checkNear(envelope.getAccompaniment(), 0.5f, 0.001f, "paired accompaniment ramp");
                    }
                }
                check(envelope.getVocal() == 1f && envelope.getAccompaniment() == 0f, "exact end, all block sizes");
            }
            envelope.reset();
            envelope.prepare(0f, 1f, rate, false, true);
            for (int i = 0; i < rate * 3 / 10; i++) envelope.advance();
            checkNear(envelope.getVocal(), 0.5f, 0.001f, "halfway through optional mic fade");
            envelope.exit(19);
            for (int i = 0; i < 19; i++) envelope.advance();
            check(envelope.getVocal() == 1f, "short exit reaches unity");
            envelope.prepare(0f, 0.35f, rate, false, false);
            check(envelope.getVocal() == 0f && envelope.getAccompaniment() == 0.35f, "smoothing off");
        }
        SingConfig latest = SingConfig.decode("micFade=true\npreferSing=true\nmdxPasses=4\ncleanVocals=true".getBytes("UTF-8"));
        check(latest.getMicFade() && latest.getPreferSing() && latest.getMdxPasses() == 4
            && latest.getCleanVocals() && SingConfig.decode(latest.encode()).equals(latest), "Sing options persist");
        var legacy = SingConfig.decode("mdxPasses=999".getBytes("UTF-8"));
        check(!legacy.getMicFade() && !legacy.getPreferSing() && !legacy.getCleanVocals() &&
            legacy.getMdxPasses() == 1, "compatible defaults and invalid quality");
    }

    private static void testMdxQuality() {
        var mdx = new SingMdx();
        float[] signal = {1, 2, 3, 4, 5, 6, 7, 8};
        for (int passes : new int[]{1, 2, 4}) {
            float[] input = signal.clone(), output = new float[8];
            int[] n = {0};
            var model = new TestBackend(false) {
                @Override public void run(float[] x, float[] y) {
                    int pass = n[0]++;
                    check(x[0] == new float[]{1,-1,5,-5}[pass], "MDX phase and channel order");
                    for (int i = 0; i < 8; i++) y[i] = x[i] * (i < 4 ? 2 : 4) + 1;
                }
            };
            check(mdx.infer(model, input, output, 8, passes, () -> false), "MDX inference");
            check(Arrays.equals(input, signal) && n[0] == passes, "restore input and exact pass count");
            for (int i = 0; i < 8; i++) {
                float expected = signal[i] * (passes == 4 ? 3 : i < 4 ? 2 : 4) + (passes == 1 ? 1 : 0);
                checkNear(output[i], expected, 1e-6f, "unflip and average each channel");
            }
            if (passes == 4) {
                n[0] = 0;
                check(!mdx.infer(model, input, output, 8, 4, () -> n[0] >= 2)
                    && n[0] == 2 && Arrays.equals(input, signal), "seek cancels stale multipass inference");
            }
        }
        float[] source = {1,1,1,1,1,1,1,1}, estimate = {1,.01f,1,.01f,1,.01f,1,.01f};
        mdx.clean(source, estimate, 2);
        check(estimate[0] == 1 && estimate[1] > 0 && estimate[1] < .01f &&
            estimate[1] == estimate[7], "soft mask preserves dominant vocals and stereo balance");
    }

    private static void testPerformanceAndTail() throws Exception {
        var p = new SingPerformance();
        p.input(50L, 1L, 44100, false);
        p.input(150L, 44100L, 44100, false);
        p.result(250000000L, 44100, true, 400L);
        p.output(410L, 10);
        p.output(420L, 0);
        p.output(430L, 0);
        p.output(440L, 10);
        p.output(450L, 0);
        check(p.snapshot(44100, 0, 0).getUnderruns() == null, "unknown track has no fabricated underruns");
        Object firstTrack = new Object(), replacement = new Object();
        p.sampleTrack(firstTrack, 19);
        p.sampleTrack(firstTrack, 21);
        p.sampleTrack(firstTrack, 1);
        p.sampleTrack(replacement, 77);
        p.sampleTrack(replacement, 78);
        var stats = p.snapshot(44100, 22050L, 4410L);
        check(stats.getUnderruns() == 3L, "underrun counter baselines survive resets and track changes");
        check(stats.getInputMs() == 100 && stats.getFirstReadyMs() == 350 && stats.getFirstOutputMs() == 360,
            "input, inference availability and consumption timed separately");
        check(stats.getInputSpeed() == 10.0 && stats.getBackendSpeed() == 4.0 &&
            stats.getGaps() == 2 && stats.getReadyMs() == 100 && stats.getBufferedMs() == 500,
            "streaming throughput and distinct gaps");
        var core = new SingAudioProcessor();
        core.attachBackend(new TestBackend(false));
        core.setMicFade(true);
        core.setStemGains(0, 1);
        core.setEnabled(true);
        var holder = new SingProxyAudioProcessor(core, FakeExoAudioProcessor.class, FakeAudioFormat.class, () -> false);
        var proxy = (FakeExoAudioProcessor) holder.getProxyInstance();
        proxy.configure(new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT));
        try {
            // Simulate seeks to several short endings, including an exit during EOS.
            for (int count : new int[]{1, 135, 4095, 4097, 6144}) {
                proxy.flush();
                if (count != 135) core.setEnabled(false);
                core.setEnabled(true);
                proxy.queueInput(ByteBuffer.allocateDirect(count * 4));
                proxy.queueEndOfStream();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                int heard = 0;
                while (!proxy.isEnded() && System.nanoTime() < end) {
                    ByteBuffer next = proxy.getOutput().order(ByteOrder.LITTLE_ENDIAN);
                    if (!next.hasRemaining()) { Thread.sleep(1); continue; }
                    int n = next.remaining() / 4;
                    if (count == 135 && heard == 0)
                        check(next.getShort(0) == -4096, "seek with mic on does not replay intro");
                    if (heard == 0 && count > 2048) {
                        check(Math.abs(next.getShort(0)) <= 1 && next.getShort(next.limit() - 2) < -50,
                            "optional mic fade starts with first separated block");
                        check(core.fadeOutForUser(), "manual fade freezes only ready vocals");
                    }
                    heard += n;
                    if (heard == count && count > 2048)
                        check(next.getShort(next.limit() - 2) == 0, "mic exit returns to dry PCM without seeking");
                }
                check(proxy.isEnded() && heard == count, "consecutive seek/EOS keeps every frame once");
            }
        } finally { core.release(); }
    }

    private static void testExitFadeMonotonicContinuityAndShortTailNoPull() throws Exception {
        // 1. Issue #3 borrowed continuity check: monotonically-tagged PCM across exit-fade tail
        //    and immediate dry continuation (including single 3,765-frame request spanning fade end
        //    + dry) must deliver every frame exactly once, in exact index order, with zero gaps or replays.
        var core = new SingAudioProcessor();
        core.attachBackend(new TestBackend(false));
        core.setMicFade(true);
        core.setStemGains(0f, 1f);
        core.setEnabled(true);
        var holder = new SingProxyAudioProcessor(core, FakeExoAudioProcessor.class, FakeAudioFormat.class, () -> false);
        var proxy = (FakeExoAudioProcessor) holder.getProxyInstance();
        proxy.configure(new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT));
        try {
            int totalFrames = 44000;
            short[] expectedL = new short[totalFrames];
            short[] expectedR = new short[totalFrames];
            for (int i = 0; i < totalFrames; i++) {
                expectedL[i] = (short) (2000 + (i % 15000));
                expectedR[i] = (short) (-2000 - (i % 15000));
            }
            java.util.function.BiFunction<Integer, Integer, ByteBuffer> slicePcm = (start, count) -> {
                ByteBuffer buf = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < count; i++) {
                    buf.putShort(expectedL[start + i]);
                    buf.putShort(expectedR[start + i]);
                }
                buf.flip();
                return buf;
            };

            short[] actualL = new short[totalFrames];
            short[] actualR = new short[totalFrames];
            int[] outIndex = {0};
            Runnable drainOnce = () -> {
                ByteBuffer out = proxy.getOutput().order(ByteOrder.LITTLE_ENDIAN);
                while (out.hasRemaining()) {
                    check(outIndex[0] < totalFrames, "Issue #3 continuity: no extra/double-buffered frames emitted");
                    actualL[outIndex[0]] = out.getShort();
                    actualR[outIndex[0]] = out.getShort();
                    outIndex[0]++;
                }
            };

            // Feed ExoPlayer-sized 2,048-frame blocks past Vi-NNet's 16,384-frame lookahead until separated output flows.
            int queued = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (outIndex[0] == 0 && queued < 32768 && System.nanoTime() < deadline) {
                int step = Math.min(2048, 32768 - queued);
                ByteBuffer chunk = slicePcm.apply(queued, step);
                queued += step;
                while (chunk.hasRemaining() && System.nanoTime() < deadline) {
                    proxy.queueInput(chunk);
                    drainOnce.run();
                    if (chunk.hasRemaining()) Thread.sleep(1);
                }
                if (outIndex[0] == 0) {
                    Thread.sleep(2);
                    drainOnce.run();
                }
            }
            check(outIndex[0] > 0, "Issue #3 continuity: separated output started before mic-off");

            // Request user mic-off exit fade, then submit a 3,765-frame chunk spanning fade-end + dry,
            // followed by the remaining dry frames and EOS (draining every partial buffer like DefaultAudioSink).
            long sepBeforeFade = core.getSeparatedFrames();
            check(core.fadeOutForUser(), "Issue #3 continuity: fadeOutForUser started exit fade");
            int[] tailChunks = {3765, totalFrames - queued - 3765};
            for (int len : tailChunks) {
                if (len <= 0) continue;
                ByteBuffer chunk = slicePcm.apply(queued, len);
                queued += len;
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (chunk.hasRemaining() && System.nanoTime() < deadline) {
                    proxy.queueInput(chunk);
                    drainOnce.run();
                    if (chunk.hasRemaining()) Thread.sleep(1);
                }
                check(!chunk.hasRemaining(), "Issue #3 continuity: chunk of " + len + " frames fully consumed");
            }
            proxy.queueEndOfStream();
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (!proxy.isEnded() && System.nanoTime() < deadline) {
                drainOnce.run();
                if (!proxy.isEnded()) Thread.sleep(1);
            }
            check(proxy.isEnded() && outIndex[0] == totalFrames,
                    "Issue #3 continuity: exact 1:1 frame count (" + outIndex[0] + "/" + totalFrames + ")");
            check(core.getSeparatedFrames() > sepBeforeFade,
                    "Issue #3 continuity: exit-fade frames counted in separatedFrames");
            // Once exit fade completes, every remaining dry frame MUST match the exact original
            // monotonic tag at that exact frame index (0 skipped, 0 shifted, 0 replayed).
            int dryCheckStart = totalFrames - 4000;
            for (int i = dryCheckStart; i < totalFrames; i++) {
                check(actualL[i] == expectedL[i] && actualR[i] == expectedR[i],
                        "Issue #3 continuity: dry continuation mismatch at frame " + i
                                + " got=(" + actualL[i] + "," + actualR[i] + ") expected=("
                                + expectedL[i] + "," + expectedR[i] + ")");
            }

            // 2. Short-tail EOS no-pull contract: AE NEVER skips unheard tail frames when host pauses pulls!
            proxy.flush();
            core.setEnabled(false);
            core.setEnabled(true);
            int tailFrames = 1053;
            proxy.queueInput(slicePcm.apply(0, tailFrames));
            proxy.queueEndOfStream();
            Thread.sleep(150);
            check(!proxy.isEnded(), "Issue #3 no-pull contract: short-tail EOS must NOT end before host drains frames");
            int drainedTail = 0;
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (!proxy.isEnded() && System.nanoTime() < deadline) {
                ByteBuffer out = proxy.getOutput().order(ByteOrder.LITTLE_ENDIAN);
                if (!out.hasRemaining()) { Thread.sleep(1); continue; }
                drainedTail += out.remaining() / 4;
            }
            check(proxy.isEnded() && drainedTail == tailFrames,
                    "Issue #3 no-pull contract: resuming pulls delivers all " + tailFrames + " tail frames (got " + drainedTail + ")");
        } finally { core.release(); }
    }

    private static void testSingPriority() throws Exception {
        boolean[] enabled = {false};
        var observer = new SingFadeObserver(Fade.class, active -> {});
        var ownedControl = new Fade();
        var unrelatedControl = new Fade();
        PluginHook[] hook = {null};
        var target = Fade.class.getDeclaredMethod("canFadeBetweenPeriods", Object.class, Object.class);
        try (var group = new HookGroup()) {
            observer.installPriority(new TestPluginHooks() {
                @Override public PluginRegistration observe(Executable method, PluginObserver callback) {
                    throw new AssertionError("unexpected observer");
                }
                @Override public PluginRegistration hook(Executable method, boolean exclusive, PluginHook callback) {
                    check(target.equals(method) && !exclusive, "only decline new fade plans");
                    hook[0] = callback;
                    return () -> hook[0] = null;
                }
            }, group, Object.class, () -> enabled[0], control -> control == ownedControl);
            for (int i = 0; i < 5; i++) {
                enabled[0] = i != 0;
                ownedControl.fadePhase = i == 2 ? Phase.FADE_IN : Phase.IDLE;
                ownedControl.transitionDataAvailable = i == 3;
                ownedControl.isComputeTransitionJobExecuted = i == 4;
                var call = new PluginCall(target, ownedControl, new Object[]{new Object(), new Object()}, null, null);
                hook[0].before(call);
                check(i == 1 ? Boolean.FALSE.equals(call.getResult()) : !call.isOutcomeChanged(),
                    "priority leaves existing fades, jobs, and default preference untouched");
            }
            ownedControl.isComputeTransitionJobExecuted = false;
            enabled[0] = false;
            long pending = observer.reserveMic();
            check(pending != 0 && observer.holdsMic(pending), "preparing Sing owns admission");
            var preparing = new PluginCall(target, ownedControl, new Object[]{new Object(), new Object()}, null, null);
            hook[0].before(preparing);
            check(Boolean.FALSE.equals(preparing.getResult()), "preparation holds priority before processor starts");
            observer.after(new PluginObservation(Fade.class.getDeclaredMethod("maybeStartCrossFading",
                    Object.class, Object.class, long.class), ownedControl, new Object[0], true, null));
            check(!observer.holdsMic(pending) && observer.reserveMic() == 0, "external start revokes pending grant");
            observer.cancel();
            // Issue #3-A: unrelated second FadeControl B is NEVER suppressed even when ownedControl A has priority ON!
            enabled[0] = true;
            unrelatedControl.fadePhase = Phase.IDLE;
            unrelatedControl.transitionDataAvailable = false;
            unrelatedControl.isComputeTransitionJobExecuted = false;
            var foreignCall = new PluginCall(target, unrelatedControl, new Object[]{new Object(), new Object()}, null, null);
            hook[0].before(foreignCall);
            check(!foreignCall.isOutcomeChanged(),
                    "Issue #3-A: unrelated FadeControl B must remain untouched when Sing owns A");
        }
        check(hook[0] == null, "priority gate unregistered");
    }

    static final class FakeFadeSVAudioRendererV2 {
        final Object audioSink;
        FakeFadeSVAudioRendererV2(Object sink) { this.audioSink = sink; }
    }
    static final class FakeExoPlayerWithFade {
        final Object fadeControl;
        final Object[] renderers;
        FakeExoPlayerWithFade(Object fadeControl, Object sink) {
            this.fadeControl = fadeControl;
            this.renderers = new Object[]{new FakeFadeSVAudioRendererV2(sink)};
        }
    }
    static final class FakeControllerWithPlayer {
        final FakeExoPlayerWithFade player;
        FakeControllerWithPlayer(FakeExoPlayerWithFade player) { this.player = player; }
    }

    private static void testSingDeliveryRegressions() throws Exception {
        // 1. Issue #3-A: Host SingFadeOwnerTracker binds exact player/sink to its fadeControl, never suppressing B or unknown C.
        var tracker = new com.excent.audioenhancer.host.SingExoHostSupport.SingFadeOwnerTracker();
        tracker.setExoPlayerClass(FakeExoPlayerWithFade.class);
        Object sinkA = new Object(), sinkB = new Object();
        Fade fadeA = new Fade(), fadeB = new Fade(), fadeC = new Fade();
        var playerA = new FakeExoPlayerWithFade(fadeA, sinkA);
        var playerB = new FakeExoPlayerWithFade(fadeB, sinkB);
        var controllerA = new FakeControllerWithPlayer(playerA);
        tracker.observePlayer(playerA);
        tracker.observePlayer(playerB);
        tracker.markSingPlayer(playerA);
        check(tracker.isOwnedByActiveSing(fadeA, sinkA, controllerA), "Issue #3-A: active Sing sink owner matches fadeA");
        check(!tracker.isOwnedByActiveSing(fadeB, sinkA, controllerA), "Issue #3-A: foreign player fadeB never suppressed");
        check(!tracker.isOwnedByActiveSing(fadeC, sinkA, controllerA), "Issue #3-A: unproven fadeC fails closed");
        // Even if activeSink is null (just toggled mic ON before first PCM), only controller/sing player A matches:
        check(tracker.isOwnedByActiveSing(fadeA, null, controllerA)
                        && !tracker.isOwnedByActiveSing(fadeB, null, controllerA),
                "Issue #3-A: pre-PCM active player matches fadeA only");
        // When sink ownership switches to playerB's sink, active sink beats stale markSingPlayer(playerA):
        check(tracker.isOwnedByActiveSing(fadeB, sinkB, controllerA)
                        && !tracker.isOwnedByActiveSing(fadeA, sinkB, controllerA),
                "Issue #3-A: live active audio sink authoritatively resolves owning player");
        var controllerB = new FakeControllerWithPlayer(playerB);
        check(tracker.isOwnedByActiveSing(fadeB, null, controllerB)
                        && !tracker.isOwnedByActiveSing(fadeA, null, controllerB)
                        && !tracker.isOwnedByActiveSing(fadeC, null, controllerB),
                "current controller beats retained Sing hint without suppressing foreign plans");
        var events = new ArrayList<Boolean>();
        var observer = new SingFadeObserver(Fade.class, () -> tracker.currentFadeControl(null, controllerB), events::add);
        fadeB.fadePhase = Phase.FADE_OUT;
        observer.after(new PluginObservation(Fade.class.getDeclaredMethod("maybeStartCrossFading",
                Object.class, Object.class, long.class), fadeB, new Object[0], true, null));
        check(observer.active() && events.equals(List.of(true)) && observer.reserveMic() == 0,
                "current B fade blocks mic even while A is retained");
        tracker.clear();
        check(!tracker.isOwnedByActiveSing(fadeA, sinkA, null), "Issue #3-A: cleared tracker fails closed");

        // 2. Sing-3: Multi-pass MDX Deadline allows bounded per-pass progress (4x 4.2s < 4.92s hop)
        //    while still failing fast on pass-1 stall (4s) and enforcing hard total watchdog (8s)!
        var dl = new com.excent.audioenhancer.sing.model.SingProcessorFallbackStateMachine.Deadline();
        int window = 261120;
        dl.beginWork(7L, 4);
        check(!dl.expired(0L, true, 0L, 0L, window, false, window, 4, 7L), "MDX 4x starts at t=0");
        check(dl.recordPassProgress(1050L, 7L, 1, 4), "MDX 4x pass 1 progress");
        check(dl.recordPassProgress(2100L, 7L, 2, 4), "MDX 4x pass 2 progress");
        check(dl.recordPassProgress(3150L, 7L, 3, 4), "MDX 4x pass 3 progress");
        check(!dl.expired(4000L, true, 0L, 0L, window, false, window, 4, 7L),
                "Sing-3: MDX 4x making pass progress does NOT falsely expire at 4000ms");
        check(!dl.expired(4200L, true, 0L, 0L, window, false, window, 4, 7L),
                "Sing-3: MDX 4x 4200ms within bounded total watchdog");
        check(!dl.recordPassProgress(4500L, 6L, 1, 4), "stale generation pass progress rejected");
        check(dl.expired(7150L, true, 0L, 0L, window, false, window, 4, 7L),
                "Sing-3: MDX 4x stalled >4000ms after pass 3 expires promptly");
        // Pass-1 hang on 4x MUST fail fast at 4000ms (does NOT wait 8000ms)
        dl.reset();
        dl.beginWork(8L, 4);
        check(!dl.expired(0L, true, 0L, 0L, window, false, window, 4, 8L), "MDX 4x hang starts");
        check(!dl.expired(3999L, true, 0L, 0L, window, false, window, 4, 8L), "MDX 4x hang <4000ms");
        check(dl.expired(4000L, true, 0L, 0L, window, false, window, 4, 8L),
                "Sing-3: MDX 4x stalled pass 1 fails fast at 4000ms");
        // Slow device (2200ms/pass -> 8800ms total): hard total watchdog kills at 8000ms!
        dl.reset();
        dl.beginWork(9L, 4);
        check(!dl.expired(0L, true, 0L, 0L, window, false, window, 4, 9L), "slow 4x start");
        check(dl.recordPassProgress(2200L, 9L, 1, 4), "slow 4x pass 1");
        check(dl.recordPassProgress(4400L, 9L, 2, 4), "slow 4x pass 2");
        check(dl.recordPassProgress(6600L, 9L, 3, 4), "slow 4x pass 3");
        check(!dl.expired(7999L, true, 0L, 0L, window, false, window, 4, 9L), "slow 4x before 8000ms cap");
        check(dl.expired(8000L, true, 0L, 0L, window, false, window, 4, 9L),
                "Sing-3: slow 4x caught by hard 8000ms total watchdog");
        // Short EOS 4x: stall at 1000ms, total cap at 3500ms; 1x remains 1000ms unchanged!
        dl.reset();
        dl.beginWork(10L, 4);
        check(!dl.expired(0L, true, 0L, 0L, 1000L, true, window, 4, 10L), "short EOS 4x start");
        check(dl.recordPassProgress(700L, 10L, 1, 4), "short EOS 4x pass 1");
        check(!dl.expired(1000L, true, 0L, 0L, 1000L, true, window, 4, 10L), "short EOS 4x pass 1 alive at 1000ms");
        check(dl.recordPassProgress(1400L, 10L, 2, 4), "short EOS 4x pass 2");
        check(dl.recordPassProgress(2100L, 10L, 3, 4), "short EOS 4x pass 3");
        check(dl.expired(3500L, true, 0L, 0L, 1000L, true, window, 4, 10L) && dl.getShortTailBypass(),
                "Sing-3: short EOS 4x capped at 3500ms");

        // 3. Sing-4 & Sing-5a: Exit fade counts blended frames in separatedFrames and triggers onExitFadeComplete!
        var core = new SingAudioProcessor();
        core.attachBackend(new TestBackend(false));
        core.setMicFade(true);
        core.setSmoothRamp(false);
        core.setStemGains(0f, 1f);
        core.setEnabled(true);
        var holder = new SingProxyAudioProcessor(core, FakeExoAudioProcessor.class, FakeAudioFormat.class, () -> false);
        var proxy = (FakeExoAudioProcessor) holder.getProxyInstance();
        proxy.configure(new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT));
        try {
            // Prime enough separated frames (> 0.6s) so exit fade is active
            for (int i = 0; i < 14; i++) {
                proxy.queueInput(ByteBuffer.allocateDirect(4096 * 4));
            }
            long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (core.getSeparatedFrames() == 0 && System.nanoTime() < deadlineNs) {
                proxy.getOutput();
                Thread.sleep(2);
            }
            check(core.getSeparatedFrames() > 0, "Sing-5a: primed separated frames");
            int[] fadeCompleted = {0};
            core.setOnExitFadeComplete(() -> fadeCompleted[0]++);
            check(core.fadeOutForUser() && core.isExitFading(), "Sing-4: fadeOutForUser enters active exit fade");
            long sepBeforeFade = core.getSeparatedFrames();
            proxy.queueEndOfStream();
            long drainEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (!proxy.isEnded() && System.nanoTime() < drainEnd) {
                ByteBuffer out = proxy.getOutput();
                if (!out.hasRemaining()) Thread.sleep(1);
            }
            check(proxy.isEnded() && !core.isExitFading(), "Sing-4: exit fade drained cleanly");
            check(core.getSeparatedFrames() > sepBeforeFade,
                    "Sing-5a: exit-fade blended frames counted in separatedFrames");
            check(fadeCompleted[0] == 1,
                    "Sing-4: onExitFadeComplete fired exactly once when exit fade finished");
        } finally { core.release(); }

        // 4. Sing-4: SingSessionStateMachine deferred Atmos restore token lifecycle
        var sm = new com.excent.audioenhancer.sing.model.SingSessionStateMachine();
        sm.enable();
        sm.runtimeChecked(true);
        sm.setSeparationActive(false);
        long seq1 = sm.deferAtmosRestore();
        check(sm.getAtmosRestorePending() && sm.consumeDeferredAtmosRestore(seq1)
                        && !sm.getAtmosRestorePending() && !sm.consumeDeferredAtmosRestore(seq1),
                "Sing-4: deferred Atmos restore consumed exactly once");
        long seq2 = sm.deferAtmosRestore();
        sm.setSeparationActive(true); // user turned mic back ON before fade finished
        check(!sm.getAtmosRestorePending() && !sm.consumeDeferredAtmosRestore(seq2),
                "Sing-4: re-enabling Sing cancels pending Atmos restore");
        sm.setSeparationActive(false);
        long seq3 = sm.deferAtmosRestore();
        sm.setTransitioning(true);
        check(!sm.getAtmosRestorePending() && !sm.consumeDeferredAtmosRestore(seq3),
                "Sing-4: AutoMix transition cancels pending Atmos restore");
    }

    private static void testStemMixerMath() {
        float mix = 0.80f;
        float vocal = 0.30f;
        float inst = 0.50f;

        // Vocal-output model: exact original when vocal=1, inst=1
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 1f, 1f), mix, 1e-6f, "vocal model unity mix");
        // Pure karaoke (vocal=0, inst=1)
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 0f, 1f), inst, 1e-6f, "vocal model pure karaoke");
        // Pure acapella (vocal=1, inst=0)
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 1f, 0f), vocal, 1e-6f, "vocal model pure acapella");
        // Silence (vocal=0, inst=0)
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 0f, 0f), 0f, 1e-6f, "vocal model silence");
        // Arbitrary independent vocal + accompaniment volumes
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 0.25f, 0.80f), 0.80f * inst + 0.25f * vocal, 1e-6f, "vocal model independent ratio");

        // Instrumental-output model (e.g., Kim Inst)
        checkNear(SingStemMixer.blendSample(mix, inst, true, false, 0f, 1f, 1f), mix, 1e-6f, "inst model unity mix");
        checkNear(SingStemMixer.blendSample(mix, inst, true, false, 0f, 0f, 1f), inst, 1e-6f, "inst model pure karaoke");
        checkNear(SingStemMixer.blendSample(mix, inst, true, false, 0f, 1f, 0f), vocal, 1e-6f, "inst model pure acapella");
        checkNear(SingStemMixer.blendSample(mix, inst, true, false, 0f, 0.5f, 0.6f), 0.6f * inst + 0.5f * vocal, 1e-6f, "inst model independent ratio");

        // Preserve Side: center lead vocal is 0.20f, side backing vocal 0.10f stays inside inst (0.60f)
        checkNear(SingStemMixer.blendSample(mix, vocal, false, true, 0.20f, 0f, 1f), 0.60f, 1e-6f, "preserve side keeps backing vocals");
        checkNear(SingStemMixer.blendSample(mix, vocal, false, true, 0.20f, 1f, 0f), 0.20f, 1e-6f, "preserve side solo isolates lead");

        // Two-way native slider mapping
        SingStemMixer.DualGains g0 = SingStemMixer.mapNativeSlider(0.0f, true, 0.7f);
        checkNear(g0.getVocalGain(), 0.0f, 1e-6f, "two-way 0.0 vocal");
        checkNear(g0.getAccompanimentGain(), 1.0f, 1e-6f, "two-way 0.0 inst");

        SingStemMixer.DualGains g25 = SingStemMixer.mapNativeSlider(0.25f, true, 0.7f);
        checkNear(g25.getVocalGain(), 0.5f, 1e-6f, "two-way 0.25 vocal");
        checkNear(g25.getAccompanimentGain(), 1.0f, 1e-6f, "two-way 0.25 inst");

        SingStemMixer.DualGains g50 = SingStemMixer.mapNativeSlider(0.5f, true, 0.7f);
        checkNear(g50.getVocalGain(), 1.0f, 1e-6f, "two-way 0.5 vocal");
        checkNear(g50.getAccompanimentGain(), 1.0f, 1e-6f, "two-way 0.5 inst");

        SingStemMixer.DualGains g100 = SingStemMixer.mapNativeSlider(1.0f, true, 0.7f);
        checkNear(g100.getVocalGain(), 1.0f, 1e-6f, "two-way 1.0 vocal");
        checkNear(g100.getAccompanimentGain(), 0.0f, 1e-6f, "two-way 1.0 inst");

        // Standard native slider preserves independent accompaniment gain
        SingStemMixer.DualGains std = SingStemMixer.mapNativeSlider(0.35f, false, 0.72f);
        checkNear(std.getVocalGain(), 0.35f, 1e-6f, "standard slider vocal");
        checkNear(std.getAccompanimentGain(), 0.72f, 1e-6f, "standard slider preserves accompaniment");

        // NaN / Inf safety
        checkNear(SingStemMixer.clampSample(Float.NaN, 0.42f), 0.42f, 1e-6f, "NaN fallback");
        checkNear(SingStemMixer.clampSample(Float.POSITIVE_INFINITY, -0.5f), -0.5f, 1e-6f, "Inf fallback");
        checkNear(SingStemMixer.clampSample(2.5f, 0f), 1.0f, 1e-6f, "clamp upper");
        checkNear(SingStemMixer.clampSample(-2.5f, 0f), -1.0f, 1e-6f, "clamp lower");
    }

    private static final class SliderHooks extends TestPluginHooks {
        PluginInterceptor drag;
        PluginHook setter;
        Executable scrollMethod, setMethod, touchMethod;
        @Override public PluginRegistration observe(Executable m, PluginObserver callback) {
            check("onTouch".equals(m.getName()) && touchMethod == null, "one native touch observer");
            touchMethod = m;
            return () -> touchMethod = null;
        }
        @Override public PluginRegistration intercept(Executable m, boolean exclusive, PluginInterceptor callback) {
            scrollMethod = m;
            drag = callback;
            return () -> drag = null;
        }
        @Override public PluginRegistration hook(Executable m, boolean exclusive, PluginHook callback) {
            setMethod = m;
            setter = callback;
            return () -> setter = null;
        }
        float set(float raw) throws Throwable {
            PluginCall call = new PluginCall(setMethod, new LyricsControl(), new Object[]{raw}, null, null);
            setter.before(call);
            return (Float) call.getArguments()[0];
        }
        float scroll(float raw) throws Throwable {
            return (Float) invoke(drag, scrollMethod, scrollMethod.getDeclaringClass().getDeclaredConstructor().newInstance(),
                    new Object[4], () -> set(raw));
        }
    }

    private static void testLyricsControls() {
        int[] pauses = {0}, restarts = {0};
        Set<Object> watched = new HashSet<>();
        LyricsInteractions<Object> controls = new LyricsInteractions<>(
                () -> { pauses[0]++; return kotlin.Unit.INSTANCE; },
                () -> { restarts[0]++; return kotlin.Unit.INSTANCE; },
                view -> { check(watched.add(view), "attach listener once"); return kotlin.Unit.INSTANCE; },
                view -> { check(watched.remove(view), "detach registered listener"); return kotlin.Unit.INSTANCE; });
        Object nativeMenu = new Object(), wrappedMenu = new Object(), slider = new Object();
        controls.translation(null);
        check(restarts[0] == 1 && !controls.getHeld(), "no popup restarts countdown");
        controls.translation(nativeMenu);
        controls.translation(nativeMenu);
        check(controls.getHeld() && pauses[0] == 1 && restarts[0] == 1, "menu held until window detaches");
        controls.timerStarted();
        check(pauses[0] == 2 && restarts[0] == 1, "playback cannot rearm timer under menu");
        controls.translation(wrappedMenu);
        controls.release(nativeMenu);
        check(controls.getHeld() && watched.equals(Set.of(wrappedMenu)), "ignore replaced popup detachment");
        controls.press(slider);
        controls.release(wrappedMenu);
        check(controls.getHeld() && restarts[0] == 1, "keep timer paused until slider released");
        controls.release(slider);
        controls.release(slider);
        check(!controls.getHeld() && restarts[0] == 2 && watched.isEmpty(), "release or cancellation restarts once");
        controls.press(slider);
        controls.translation(wrappedMenu);
        controls.release(slider);
        check(restarts[0] == 2 && controls.getHeld(), "menu stays held after touch ends");
        controls.release(wrappedMenu);
        check(restarts[0] == 3 && !controls.getHeld(), "window detachment starts full timer");
        controls.translation(nativeMenu);
        controls.clear(false);
        controls.release(nativeMenu);
        check(watched.isEmpty() && restarts[0] == 3, "leaving page never rearms previous page");
        controls.press(slider);
        controls.clear(true);
        check(watched.isEmpty() && restarts[0] == 4, "disabling setting restores host behavior");
        int before = pauses[0];
        controls.timerStarted();
        check(pauses[0] == before, "idle host timer remains untouched");

        // Short tap and long press share the same overlay root for the entire session.
        Object full = new Object(), quick = new Object(), child = new Object();
        controls.qualityMenu(full);
        controls.qualityMenu(full);
        check(controls.getHeld() && pauses[0] == before + 1 && watched.equals(Set.of(full)),
                "tap menu pauses independently of translation or Sing");
        controls.timerStarted();
        controls.release(child);
        check(pauses[0] == before + 2 && restarts[0] == 4 && controls.getHeld(),
                "native rearm is cancelled; closing a child is not final dismissal");
        controls.release(full);
        controls.release(full);
        check(!controls.getHeld() && watched.isEmpty() && restarts[0] == 5,
                "final dismissal restarts exactly once");
        controls.qualityMenu(quick);
        controls.translation(nativeMenu);
        controls.press(slider);
        controls.clearExtras();
        check(controls.getHeld() && watched.equals(Set.of(quick)) && restarts[0] == 5,
                "disabling optional interactions cannot release long-press overlay");
        controls.release(quick);
        check(watched.isEmpty() && restarts[0] == 6, "drag cancellation releases the overlay");
        controls.qualityMenu(full);
        controls.qualityMenu(quick);
        controls.release(full);
        check(watched.equals(Set.of(quick)) && restarts[0] == 6, "ignore detach from previous menu");
        controls.press(slider);
        controls.release(quick);
        check(controls.getHeld() && restarts[0] == 6, "still dragging a slider after menu close");
        controls.release(slider);
        check(watched.isEmpty() && restarts[0] == 7, "last simultaneous hold restarts once");
        controls.qualityMenu(full);
        controls.clear(false);
        controls.release(full);
        check(watched.isEmpty() && restarts[0] == 7, "leaving fragment cannot restart previous timer");
        controls.qualityMenu(quick);
        controls.clear(true);
        controls.release(quick);
        check(watched.isEmpty() && restarts[0] == 8, "plugin unload resumes a live page only once");

        Object badge = new Object(), rebound = new Object();
        int idle = pauses[0];
        controls.singGlow(badge, true);
        controls.singGlow(badge, true);
        controls.timerStarted();
        check(pauses[0] == idle + 2 && controls.getHeld(), "glow cancels the fade timer and any host rearm");
        controls.press(slider);
        controls.clearExtras();
        check(watched.equals(Set.of(badge)) && restarts[0] == 8, "glow survives slider release and extras off");
        controls.singGlow(rebound, true);
        controls.singGlow(badge, false);
        check(watched.equals(Set.of(rebound)), "old badge cannot release the next glow");
        controls.qualityMenu(quick);
        controls.singGlow(rebound, false);
        check(watched.equals(Set.of(quick)) && restarts[0] == 8, "glow ends under open menu");
        controls.release(quick);
        check(watched.isEmpty() && restarts[0] == 9, "final hold restarts the normal host timer");
        controls.singGlow(badge, true);
        controls.clear(false);
        controls.singGlow(badge, false);
        check(watched.isEmpty() && restarts[0] == 9, "leaving page during glow never rearms controls");

        check(SingSlotContent.resolve(true, true, true) == SingSlotContent.GLOW &&
                SingSlotContent.resolve(true, true, false) == SingSlotContent.GLOW, "both host animations have priority");
        check(SingSlotContent.resolve(true, false, true) == SingSlotContent.DIM, "only enabled Sing keeps a dim indicator");
        check(SingSlotContent.resolve(true, false, false) == SingSlotContent.EMPTY &&
                SingSlotContent.resolve(false, true, true) == SingSlotContent.EMPTY, "no indicator on hidden tablet or mic off");
        var motion = new WaveMotionStateMachine();
        check(!motion.step(800, 100, true) && motion.step(1024, 180, true), "icon starts with advancing separation");
        check(!motion.step(1024, 600, true) && !motion.step(1300, 700, false), "pause and disabled animations stay still");
        check(motion.step(1500, 710, true) && !motion.step(0, 730, true), "icon resumes and resets on a new counter");
    }

    private static void testMic() {
        var idle = SingMicStateMachine.REST.sample(100, true, false);
        check(idle == SingMicStateMachine.REST, "wait for first eligible view");
        var start = idle.sample(110, true, true);
        check(start.animating() && start.bodyScale() == 1 && start.elapsed() == 0 && start.started() == 110,
                "On begins immediately at native size");
        var midpoint = start.sample(230, true, true);
        checkNear(midpoint.bodyScale(), 1.085403f, .00001f, "body spring before counterpulse");
        check(midpoint.scale() == 1 && midpoint.elapsed() == 120, "pulse independent of star parent");
        var hidden = midpoint.sample(340, true, false);
        check(!hidden.animating() && hidden.started() == 110, "visibility suspends frame delivery");
        check(hidden.sample(400, true, true).bodyScale() == micAt(290).bodyScale()
                && hidden.sample(400, true, true).elapsed() == 290, "brief focus loss preserves opening age");
        var resumed = hidden.sample(2610, true, true);
        check(resumed.animating() && resumed.scale() == 1.15f && resumed.bodyScale() == 1,
                "focus return catches up to loop peak");
        check(resumed.sample(100, true, true).equals(resumed) && resumed.sample(1110, true, true).equals(resumed),
                "clock regression cannot replay opening or rewind loop");
        var paused = resumed.sample(62610, true, true);
        check(paused.animating() && paused.elapsed() == 62500 && paused.scale() == resumed.scale(),
                "loop runs indefinitely without playback events");
        check(hidden.sample(500, false, false) == SingMicStateMachine.REST, "hidden disable resets clock");
        var off = paused.sample(62610, false, true);
        check(off == SingMicStateMachine.REST && off.sample(62610, true, true).elapsed() == 0,
                "visible disable resets even on same-timestamp reactivation");
        checkNear(SingMicStateMachine.breath(375), 1.019374f, .00001f, "cubic x inversion");
        checkNear(SingMicStateMachine.breath(750), 1.075f, .00001f, "rising midpoint");
        checkNear(SingMicStateMachine.breath(1500), 1.15f, .00001f, "breath peak");
        checkNear(SingMicStateMachine.breath(3000), 1f, .00001f, "breath rest");
        long[] delays = {355,830,0}, leave = {90,195,0}, enter = {585,745,490};
        float[] dx = {-1,1.588f,0}, dy = {-1.5f,1,1}, degrees = {10,-10,-5};
        for (var s : SingMicStateMachine.Star.values()) {
            int j = s.ordinal();
            long base = delays[j];
            check(s.delay == base && s.leave == leave[j] && s.enter == enter[j], "archive begin times");
            var a = s.loop(base);
            check(s.loop(0).equals(a) && a.opacity() == 1 && a.scale() == 1, "fill backwards");
            var b = s.loop(base + 1000);
            var c = s.loop(base + 1020);
            checkNear(b.x(), s.x + 1.14286f * dx[j], .00001f, "outward x");
            checkNear(b.y(), s.y + 1.14286f * dy[j], .00001f, "outward y");
            checkNear(b.degrees(), degrees[j], .00001f, "outward rotation");
            checkNear(c.degrees(), j == 0 ? -10 : 10, .00001f, "reset rotation");
            checkNear(c.x(), s.x + 1.14286f * (j == 0 ? 1 : j == 1 ? -1 : 0), .00001f, "inward x");
            checkNear(c.y(), s.y - 1.14286f * dy[j], .00001f, "inward y");
            checkNear(b.scale(), j == 1 ? 1.4f : 1.5f, .00001f, "outgoing scale");
            checkNear(c.scale(), j == 1 ? .6f : .5f, .00001f, "incoming scale");
            checkNear(s.loop(base+800).opacity(), j == 1 ? 0 : .2f, .00001f, "right fades early");
            checkNear(s.loop(base+1510).opacity(), .5f, .00001f, "second leg midpoint");
            check(b.opacity() == 0 && c.opacity() == 0 && s.loop(base+1010).opacity() == 0,
                    "invisible reset");
            check(s.loop(base+2000).equals(a), "seamless loop");
            check(micAt(s.enter).incoming(s) == null && micAt(s.enter+50).incoming(s).opacity() > 0,
                    "incoming spring delay");
            check(micAt(s.leave).outgoing(s).scale() == 1 && micAt(s.leave+50).outgoing(s).scale() > 1,
                    "outgoing spring delay");
            check(micAt(999).incoming(s) != null && micAt(1000).incoming(s) == null
                    && micAt(1000).outgoing(s).equals(a), "On Loop after one second");
            check(micAt(7000).outgoing(s).equals(micAt(13000).outgoing(s)), "no replay of On");
        }
    }

    private static SingMicStateMachine micAt(long ms) {
        return SingMicStateMachine.REST.sample(0, true, true).sample(ms, true, true);
    }

    private static void testSliderTouchOwnership() {
        Object slider = new Object(), other = new Object();
        boolean[] active = {true};
        List<Boolean> requests = new ArrayList<>();
        SliderTouchGuard<Object> guard = new SliderTouchGuard<>(() -> active[0], (view, block) -> {
            check(view == slider, "only the owning slider changes interception");
            requests.add(block);
            return kotlin.Unit.INSTANCE;
        });
        guard.afterTouch(slider, MotionEvent.ACTION_DOWN, true);
        check(requests.equals(List.of(true)), "protect slider before sheet sees first MOVE");
        guard.afterTouch(slider, MotionEvent.ACTION_MOVE, false);
        guard.afterTouch(slider, MotionEvent.ACTION_POINTER_UP, true);
        guard.afterTouch(other, MotionEvent.ACTION_CANCEL, false);
        check(requests.equals(List.of(true)), "keep ownership through moves and unrelated releases");
        active[0] = false;
        guard.afterTouch(slider, MotionEvent.ACTION_UP, false);
        check(requests.equals(List.of(true, false)), "release even if Sing turned off on UP");
        requests.clear();
        guard.afterTouch(slider, MotionEvent.ACTION_DOWN, true);
        guard.afterTouch(slider, MotionEvent.ACTION_UP, true);
        active[0] = true;
        guard.afterTouch(slider, MotionEvent.ACTION_DOWN, false);
        guard.afterTouch(slider, MotionEvent.ACTION_MOVE, true);
        check(requests.isEmpty(), "disabled Sing and rejected gestures leave page swipes alone");
        guard.afterTouch(slider, MotionEvent.ACTION_DOWN, true);
        guard.afterTouch(slider, MotionEvent.ACTION_CANCEL, false);
        guard.afterTouch(slider, MotionEvent.ACTION_UP, true);
        check(requests.equals(List.of(true, false)), "cancellation restores sheet exactly once");
        requests.clear();
        guard.afterTouch(slider, MotionEvent.ACTION_DOWN, true);
        guard.release();
        guard.release();
        check(requests.equals(List.of(true, false)), "unloading during drag restores page gestures");
    }

    private static void testLyricsSlider() throws Throwable {
        SingConfig[] cfg = {SingConfig.defaults()};
        boolean[] active = {true};
        List<Float> levels = new ArrayList<>();
        SingLyricsSlider slider = new SingLyricsSlider(() -> cfg[0], () -> active[0],
            value -> { levels.add(value); return kotlin.Unit.INSTANCE; });
        SliderHooks hooks = new SliderHooks();
        try (HookGroup group = new HookGroup()) {
            check(slider.install(LyricsControl.class, hooks, group, null), "lyrics control discovered");
            check(hooks.touchMethod.getDeclaringClass() == LyricsControl$e.class, "observe fallback gesture DOWN");
            float floor = LyricsControl.FLOOR;
            check(hooks.set(floor) == floor && levels.isEmpty(), "animation does not affect mixer");
            check(hooks.scroll(floor) == 0f && levels.remove(0) == 0f, "view and mixer reach zero");
            check(hooks.scroll(1f) == 1f, "standard release behavior unchanged");
            cfg[0] = SingConfig.decode("twoWaySlider=true\nallowZeroFloor=false".getBytes("UTF-8"));
            check(hooks.scroll(floor) == floor, "honor disabled zero setting");
            float top = hooks.scroll(1f);
            check(top < 1f && top > .999f && levels.get(levels.size()-1) == 1f, "solo without exit on release");
            check(slider.level(top) == 1f, "controller echo remains solo");
            for (float position : new float[]{0f, .25f, .5f, .75f, 1f}) {
                var gains = SingStemMixer.mapNativeSlider(position, true, 1f);
                cfg[0] = SingConfig.decode(("twoWaySlider=true\nvocalVolume=" + gains.getVocalGain()
                    + "\naccompanimentVolume=" + gains.getAccompanimentGain()).getBytes("UTF-8"));
                checkNear(slider.currentPosition(), position, 1e-6f, "restore two-way position " + position);
            }
            levels.clear();
            try {
                TestPluginHooks.invoke(hooks.drag, hooks.scrollMethod, null, new Object[4],
                    () -> { throw new IllegalStateException("gesture"); });
                throw new AssertionError("lost gesture failure");
            } catch (IllegalStateException expected) {
                check(hooks.set(floor) == floor && levels.isEmpty(), "drag scope cleaned on failure");
            }
            active[0] = false;
            check(hooks.scroll(floor) == floor && levels.isEmpty(), "inactive Sing leaves host unchanged");
        }
        check(hooks.drag == null && hooks.setter == null && hooks.touchMethod == null, "lyrics hooks released");
        active[0] = true;
        levels.clear();
        try (HookGroup group = new HookGroup()) {
            check(slider.install(LyricsControl.class, hooks, group, LyricsControl$g.class.getName()),
                    "1631 anonymous listener selected from DEX");
            check(hooks.scrollMethod.getDeclaringClass() == LyricsControl$g.class, "prefer scanned gesture to old suffix");
            check(hooks.touchMethod.getDeclaringClass() == LyricsControl$g.class, "observe scanned gesture DOWN");
            check(hooks.scroll(LyricsControl.FLOOR) == 0f && levels.remove(0) == 0f,
                    "1631 gesture reaches zero on view and mixer");
            check(hooks.scroll(1f) < 1f && levels.remove(0) == 1f, "1631 solo keeps Sing active");
        }
    }

    private static void testPcmRoundTrips() {
        float[] src = new float[]{-0.95f, -0.5f, 0.0f, 0.25f, 0.75f, 0.99f};
        int[] encodings = new int[]{
            PcmOutput.ENCODING_PCM_16BIT,
            PcmOutput.ENCODING_PCM_24BIT,
            PcmOutput.ENCODING_PCM_32BIT,
            PcmOutput.ENCODING_PCM_FLOAT
        };
        float[] tolerances = new float[]{1e-4f, 1e-6f, 1e-6f, 1e-7f};
        for (int idx = 0; idx < encodings.length; idx++) {
            int enc = encodings[idx];
            int bps = PcmOutput.bytesPerSample(enc);
            check(PcmOutput.isSupportedEncoding(enc), "encoding supported: " + enc);
            ByteBuffer buf = ByteBuffer.allocate(src.length * bps).order(ByteOrder.LITTLE_ENDIAN);
            PcmOutput.write(buf, src, src.length, enc);
            buf.flip();
            float[] dst = new float[src.length];
            PcmOutput.readToFloat(buf, dst, src.length, enc);
            for (int i = 0; i < src.length; i++) {
                checkNear(dst[i], src[i], tolerances[idx], "PCM round-trip enc=" + enc + " idx=" + i);
            }
        }
        check(!PcmOutput.isSupportedEncoding(999), "unknown encoding rejected");
    }

    private static void testVrChunking() {
        check(VrChunking.validSamples(512) == 255 * 512, "VR validSamples default");
        check(VrChunking.hopSamples(512) == 255 * 512 - 4096, "VR hopSamples default");
        checkNear(VrChunking.crossfadeWeight(0, 4096), 0.0f, 1e-6f, "VR fade start");
        checkNear(VrChunking.crossfadeWeight(2048, 4096), 0.5f, 1e-6f, "VR fade mid");
        checkNear(VrChunking.crossfadeWeight(4096, 4096), 1.0f, 1e-6f, "VR fade end");
        float prev = 0f;
        for (int i = 1; i <= 4096; i += 256) {
            float cur = VrChunking.crossfadeWeight(i, 4096);
            check(cur >= prev, "VR fade monotonic at " + i);
            prev = cur;
        }
    }

    private static void testDeviceProfiles() {
        // Xiaomi 17 / HyperOS 4 (Snapdragon 8 Elite Gen 5 SM8850 -> Hexagon V81 FP16)
        SingDeviceProfile xiaomi17 = SingDeviceProfile.classify(
            "SM8850", "Qualcomm", "kaanapali", "qcom", "", "", List.of("arm64-v8a", "armeabi-v7a"), 8);
        check(xiaomi17.isQualcomm(), "Xiaomi 17 is Qualcomm");
        check("V81".equals(xiaomi17.getHexagonArch()), "Xiaomi 17 Hexagon V81");
        check(xiaomi17.getSupportsQnnHtp(), "Xiaomi 17 supports QNN HTP");
        check(xiaomi17.getSupportsHtpFp16(), "Xiaomi 17 supports HTP FP16");
        check("fp16".equals(xiaomi17.getRecommendedOnnxPrecision()), "Xiaomi 17 recommends fp16");

        // Fallback via /sys/devices/soc0/soc_id = 660
        SingDeviceProfile bySocId = SingDeviceProfile.classify(
            "", "", "", "", "", "660", List.of("arm64-v8a"), 8);
        check("V81".equals(bySocId.getHexagonArch()) && bySocId.getSupportsHtpFp16(), "soc_id 660 -> V81 FP16");

        // Older Snapdragon 8 Gen 1 (SM8450 -> V69, QDQ16 only)
        SingDeviceProfile sd8g1 = SingDeviceProfile.classify(
            "SM8450", "Qualcomm", "taro", "qcom", "", "", List.of("arm64-v8a"), 8);
        check("V69".equals(sd8g1.getHexagonArch()), "SM8450 -> V69");
        check(sd8g1.getSupportsQnnHtp() && !sd8g1.getSupportsHtpFp16(), "SM8450 QNN INT16 only");
        check("qdq16".equals(sd8g1.getRecommendedOnnxPrecision()), "SM8450 recommends qdq16");

        // Non-Qualcomm MediaTek Dimensity -> CPU/GPU fallback
        SingDeviceProfile mtk = SingDeviceProfile.classify(
            "MT6991", "Mediatek", "k6991", "mt6991", "", "", List.of("arm64-v8a"), 8);
        check(!mtk.isQualcomm() && !mtk.getSupportsQnnHtp(), "MediaTek skips QNN HTP");
        check("fp32".equals(mtk.getRecommendedOnnxPrecision()), "MediaTek ONNX recommends fp32");
    }

    private static void testRecommendationCopy() {
        var auto = SingConfig.HardwareTarget.AUTO;
        var cpu = SingConfig.HardwareTarget.CPU;
        var model = SingModelCatalog.builtInCatalog().findModel("uvr_mdxnet_1");
        var arm = List.of("arm64-v8a");
        for (var profile : List.of(
                SingDeviceProfile.classify("SM8850-AD", "Qualcomm", "", "", "", "", arm, 8),
                SingDeviceProfile.classify("unknown", "", "kaanapali", "", "", "", arm, 8),
                SingDeviceProfile.classify("", "", "", "", "", "660", arm, 8),
                SingDeviceProfile.classify("Snapdragon 8 Elite Gen 5", "", "", "", "", "", arm, 8))) {
            var version = SingModelCatalog.selectRecommendedVersion(model, profile, auto);
            check("骁龙 8 Elite Gen 5 NPU 推荐".equals(profile.recommendationLabel(version, auto)),
                    "identify SM8850 by chip across device names and identifiers");
            check(profile.getSummaryText().contains("8 Elite Gen 5"), "details use same chip name");
            var manual = SingModelCatalog.selectRecommendedVersion(model, profile, cpu);
            check("CPU 推荐".equals(profile.recommendationLabel(manual, cpu)), "CPU preference overrides NPU hint");
        }
        var old = SingDeviceProfile.classify("SM8450", "Qualcomm", "", "", "", "", arm, 8);
        var quantized = SingModelCatalog.selectRecommendedVersion(model, old, auto);
        check("骁龙 8 Gen 1 NPU 推荐".equals(old.recommendationLabel(quantized, auto)),
                "older NPU label is specific to the matching precision");
        var generic = SingDeviceProfile.classify("Exynos", "Samsung", "", "", "", "", arm, 8);
        check(!generic.getSupportsQnnHtp(), "Samsung must not match SUN codename");
        check(generic.recommendationLabel(quantized, SingConfig.HardwareTarget.NPU) == null,
                "no unsupported NPU recommendation");
        String cached = """
                {"version":4,"models":[{"id":"uvr_mdxnet_1","description":"小米 17 NPU 推荐",
                "versions":[{"file":"UVR_MDXNET_1_9703_fp16.onnx","precision":"fp16","description":"小米 17"}]}]}
                """;
        var refreshed = SingModelCatalog.parseCatalogJson(cached, Map.of()).findModel("uvr_mdxnet_1");
        check(model.getDescription().equals(refreshed.getDescription()), "known models retain reviewed copy");
        check("ONNX FP16".equals(refreshed.getVersions().get(0).getShortDisplayTitle()),
                "version titles exclude upstream promotional strings");
    }

    private static void testBackendFallbackPlanner() {
        SingCatalogSnapshot cat = SingModelCatalog.builtInCatalog();
        SingModelEntry mdx = cat.findModel("uvr_mdxnet_1");
        SingModelEntry vinet = cat.findModel("apple_sing");
        check(mdx != null && vinet != null, "catalog contains uvr_mdxnet_1 and apple_sing");

        SingDeviceProfile xiaomi17 = SingDeviceProfile.classify("SM8850", "Qualcomm", "kaanapali", "qcom", "", "", List.of("arm64-v8a"), 8);
        SingDeviceProfile mtk = SingDeviceProfile.classify("MT6991", "Mediatek", "", "", "", "", List.of("arm64-v8a"), 8);

        SingModelVersion mdxFp16 = SingModelCatalog.selectRecommendedVersion(mdx, xiaomi17, SingConfig.HardwareTarget.AUTO);
        check("UVR_MDXNET_1_9703_fp16.onnx".equals(mdxFp16.getFileName()), "Xiaomi 17 AUTO picks ONNX FP16");
        var loaded = new SingLoadedModel(mdx, mdxFp16);
        var pending = new SingLoadedModel(vinet, vinet.getVersions().get(0));
        check(loaded.getEntry() == mdx && loaded.getVersion() == mdxFp16
                && !loaded.getVersion().equals(pending.getVersion()), "pending model cannot replace loaded version");
        check(loaded.getMethod().contains("FFT " + mdx.getFftSize())
                && loaded.getInputFormat().contains("44.1 kHz"), "running model supplies processing and input");
        check(!pending.getMethod().equals(loaded.getMethod()), "applied model changes processing details");

        List<SingBackendPlanner.ProviderAttempt> qnnChain =
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.AUTO, mdxFp16, xiaomi17);
        check(qnnChain.get(0) == SingBackendPlanner.ProviderAttempt.QNN_HTP_STRICT, "QNN strict first");
        check(qnnChain.get(1) == SingBackendPlanner.ProviderAttempt.QNN_HTP_PARTITIONED, "QNN partitioned second");
        check(qnnChain.contains(SingBackendPlanner.ProviderAttempt.ORT_NNAPI), "NNAPI fallback included");
        check(qnnChain.get(qnnChain.size() - 1) == SingBackendPlanner.ProviderAttempt.ORT_CPU, "CPU fallback guaranteed last");

        // Non-Qualcomm AUTO prefers MNN FP16 (GPU OpenCL/Vulkan -> CPU)
        SingModelVersion mtkRec = SingModelCatalog.selectRecommendedVersion(mdx, mtk, SingConfig.HardwareTarget.AUTO);
        check("UVR_MDXNET_1_9703_fp16.mnn".equals(mtkRec.getFileName()), "Non-Qualcomm AUTO picks MNN FP16");
        List<SingBackendPlanner.ProviderAttempt> mnnChain =
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.GPU, mtkRec, mtk);
        check(mnnChain.get(0) == SingBackendPlanner.ProviderAttempt.MNN_GPU, "MNN GPU first");
        check(mnnChain.get(mnnChain.size() - 1) == SingBackendPlanner.ProviderAttempt.MNN_CPU, "MNN CPU fallback last");

        // Non-Qualcomm ONNX FP32 skips QNN completely and uses XNNPACK -> CPU
        SingModelVersion mdxFp32 = mdx.getVersions().stream().filter(v -> v.getFileName().equals("UVR_MDXNET_1_9703.onnx")).findFirst().orElseThrow();
        List<SingBackendPlanner.ProviderAttempt> cpuChain =
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.AUTO, mdxFp32, mtk);
        check(!cpuChain.contains(SingBackendPlanner.ProviderAttempt.QNN_HTP_STRICT), "Non-Qualcomm skips QNN");
        check(cpuChain.contains(SingBackendPlanner.ProviderAttempt.ORT_XNNPACK), "FP32 includes XNNPACK");

        // Vi-NNet uses Native NEON engine
        SingModelVersion vinetVer = vinet.getVersions().get(0);
        List<SingBackendPlanner.ProviderAttempt> nativeChain =
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.AUTO, vinetVer, xiaomi17);
        check(nativeChain.size() == 1 && nativeChain.get(0) == SingBackendPlanner.ProviderAttempt.NATIVE_VINET, "Vi-NNet uses Native engine");
    }

    private static void testModelCatalogAndIntegrity() throws Exception {
        SingCatalogSnapshot cat = SingModelCatalog.builtInCatalog();
        check(cat.getVersion() == 3, "built-in catalog version 3");
        for (String id : List.of("uvr_voc_ft", "kim_vocal_2")) {
            SingModelEntry extra = cat.findModel(id);
            SingModelVersion version = extra.getVersions().get(0);
            check(extra.getNumBins() == 3072 && extra.getFftSize() == 7680 && !extra.isInstrumental()
                && version.getUrl().equals("https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/" + version.getFileName()),
                "specific release and vocal geometry");
            var spoofed = new SingModelVersion("fp32", version.getFileName(), "onnx", version.getSizeBytes(),
                version.getSha256(), "", "https://example.org/other.onnx");
            check(!SingModelCatalog.validResolvedModel(extra, spoofed), "supplemental model rejects alternate source");
        }
        check(cat.getModels().size() == 8, "six upstream models and two UVR releases");
        int totalVersions = 0;
        for (SingModelEntry m : cat.getModels()) {
            for (SingModelVersion v : m.getVersions()) {
                totalVersions++;
                check(v.getSizeBytes() > 0L, "positive size for " + v.getFileName());
                check(v.getSha256().length() == 64, "64-hex SHA-256 for " + v.getFileName());
                check(SingModelCatalog.validResolvedModel(m, v), "supported full ABI " + v.getFileName());
            }
        }
        check(totalVersions == 25, "all 25 model variants have SHA-256 and sizes");
        check(cat.findModel("uvr_mdxnet_kara_2").getFftSize() == 5120 &&
            cat.findModel("uvr_mdxnet_kara_2").getNumBins() == 2048 &&
            cat.findModel("uvr_mdxnet_kara_2").isInstrumental(), "Karaoke2 actual upstream ABI");
        checkNear(cat.findModel("kim_inst").getCompensation(), 1.02f, 0.0001f, "Kim actual compensation");
        check(!cat.findModel("uvr_mdxnet_kara").isInstrumental(), "Karaoke1 vocal stem contract");
        check(cat.findModel("apple_sing").isInstrumental(), "Vi-NNet accompaniment stem contract");
        String officialAlias = "{\"version\":3,\"models\":[{\"id\":\"uvr_mdxnet_1_9703\",\"networkType\":\"stft\",\"targetStem\":\"vocal\",\"sampleRate\":44100,\"fftSize\":6144,\"numBins\":2048,\"numFrames\":256,\"hopSize\":1024,\"versions\":[{\"file\":\"UVR_MDXNET_1_9703.onnx\",\"precision\":\"fp32\"}]}]}";
        check(SingModelCatalog.parseCatalogJson(officialAlias, java.util.Collections.emptyMap()).findModel("uvr_mdxnet_1") != null,
            "official upstream alias and DSP metadata recognized");
        check(SingModelCatalog.parseCatalogJson(officialAlias.replace("6144", "5120"), java.util.Collections.emptyMap()).getModels().isEmpty(),
            "known file identity cannot override historical model geometry");

        check(cat.findModel("apple_sing") != null, "apple_sing retained per user requirement");

        // Test remote catalog v4 + LFS tree parsing
        String sampleLfs = "[{\"path\":\"demo.onnx\",\"lfs\":{\"oid\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"size\":1234}}]";
        Map<String, kotlin.Pair<Long, String>> lfsMap = SingModelCatalog.parseLfsTreeJson(sampleLfs);
        check(lfsMap.containsKey("demo.onnx") && lfsMap.get("demo.onnx").getFirst() == 1234L, "LFS JSON parsed");

        String sampleCat = "{\"version\":4,\"models\":[{\"id\":\"demo\",\"name\":\"Demo\",\"fftSize\":6144,\"numBins\":2048,\"sampleRate\":44100,\"blockSize\":0,\"compensation\":1.035,\"isInstrumental\":false,\"isTimeDomain\":false,\"isVrModel\":false,\"keepsBackingVocals\":false,\"versions\":[{\"precision\":\"fp16\",\"file\":\"demo.onnx\",\"format\":\"onnx\"}]}]}";
        SingCatalogSnapshot parsed = SingModelCatalog.parseCatalogJson(sampleCat, lfsMap);
        check(parsed.getVersion() == 4 && parsed.findModel("demo") != null, "remote catalog v4 parsed");
        check(parsed.findVersion("demo", "demo.onnx").getSizeBytes() == 1234L, "remote catalog merges LFS size");

        String badGeometry = sampleCat.replace("\"blockSize\":0", "\"blockSize\":8192");
        check(SingModelCatalog.parseCatalogJson(badGeometry, lfsMap).getModels().isEmpty(), "reject oversized model geometry");
        check(!SingModelCatalog.validCatalogReplacement(cat, parsed), "partial catalog cannot replace complete verified catalog");
        var invalid = new TestBackend(false) {
            @Override public SingModelSpec getModelSpec() { return new SingModelSpec("bad", "bad", "", "", 0, 0, 1f,
                false, true, false, false, false, 8192, 44100); }
        };
        boolean rejectedGeometry = false;
        try { new SingSeparationEngine(invalid); } catch (IllegalArgumentException expected) { rejectedGeometry = true; }
        check(rejectedGeometry, "worker admission rejects oversized time domain geometry");
        // Test integrity checks: MISSING, SIZE_MISMATCH, CORRUPTED, READY
        File tmpDir = Files.createTempDirectory("sing-models-test").toFile();
        try {
            SingModelManager mgr = new SingModelManager(tmpDir);
            byte[] payload = "sing-model-integrity-test-bytes".getBytes("UTF-8");
            File target = new File(mgr.getModelsDir(), "test.onnx");
            mgr.getModelsDir().mkdirs();
            Files.write(target.toPath(), payload);
            String sha = SingModelCatalog.computeSha256(target);
            SingModelVersion goodVer = new SingModelVersion("fp16", "test.onnx", "onnx", payload.length, sha, "test", "http://invalid");
            SingModelVersion badSizeVer = new SingModelVersion("fp16", "test.onnx", "onnx", payload.length + 10, sha, "test", "http://invalid");
            SingModelVersion badHashVer = new SingModelVersion("fp16", "test.onnx", "onnx", payload.length, "0".repeat(64), "test", "http://invalid");
            SingModelVersion missingVer = new SingModelVersion("fp16", "missing.onnx", "onnx", 100L, sha, "test", "http://invalid");

            check(mgr.checkIntegrity(missingVer) == SingModelIntegrity.MISSING, "missing detected");
            check(mgr.checkIntegrity(badSizeVer) == SingModelIntegrity.SIZE_MISMATCH, "size mismatch detected");
            check(mgr.checkIntegrity(badHashVer) == SingModelIntegrity.CORRUPTED, "corrupted SHA-256 detected");
            check(mgr.checkIntegrity(goodVer) == SingModelIntegrity.READY, "valid SHA-256 ready");
            SingModelVersion noHash = new SingModelVersion("fp16", "test.onnx", "onnx", payload.length, "", "test", "http://invalid");
            check(mgr.checkIntegrity(noHash) == SingModelIntegrity.CORRUPTED, "missing digest never ready");
            check(!SingModelCatalog.validFileName("../test.onnx") && !SingModelCatalog.validFileName("/test.onnx"), "path traversal and absolute names rejected");
            check(SingModelCatalog.parseCatalogJson(sampleCat, java.util.Collections.emptyMap()).getModels().isEmpty(), "catalog without independent digest rejected");
            check(mgr.deleteModel(goodVer) && !target.exists(), "model deletion works");
            check(mgr.deleteModel(goodVer) && mgr.getModelsDir().list().length == 0, "repeat deletion creates no garbage");
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testConfigAndSettingsCompatibility() throws Exception {
        // Default Settings has SING = OFF
        Settings def = Settings.defaults();
        check(!def.checked(Settings.Feature.SING), "SING defaults OFF");

        // Legacy modules-v2 payload without SING key must decode cleanly with SING = false
        String legacyProps = "version=2\nQUALITY=true\nUSB=false\nMENU=true\nTOAST=false\n"
            + "CELLULAR=2:HI_RES,LOSSLESS,HIGH,EFFICIENT,ATMOS\n"
            + "WIFI=3:ATMOS,HI_RES,LOSSLESS,HIGH,EFFICIENT\n"
            + "DOWNLOAD=0:HI_RES,LOSSLESS,HIGH,EFFICIENT,ATMOS\n"
            + "cellularSame=false\ndownloadSame=false\n";
        Settings decodedLegacy = Settings.decode(legacyProps.getBytes("UTF-8"));
        check(decodedLegacy.checked(Settings.Feature.QUALITY), "legacy QUALITY preserved");
        check(decodedLegacy.checked(Settings.Feature.MENU), "legacy MENU preserved");
        check(!decodedLegacy.checked(Settings.Feature.SING), "legacy config keeps SING OFF");

        // SingConfigStore round-trip + sanitization
        File tmpDir = Files.createTempDirectory("sing-cfg-test").toFile();
        try {
            SingConfigStore store = new SingConfigStore(tmpDir);
            SingConfig initial = store.read();
            check(initial.getSelectedModelId().isEmpty(), "initial model empty (no forced download)");
            check(initial.getHardwareTarget() == SingConfig.HardwareTarget.AUTO, "initial target AUTO");

            for (int threads : new int[]{4, 5, 4, 1, 8, 4}) {
                float x = 12f + (threads - 1) * 100f;
                int selected = Math.round(1f + 7f * SingSliderScale.fraction(x, 724f, 12f, 6));
                check(selected == threads, "CPU thread tick " + threads);
                store.write(SingConfig.decode(("cpuThreads=" + selected).getBytes("UTF-8")));
                check(store.read().getCpuThreads() == threads, "CPU threads round trip " + threads);
            }

            SingConfig custom = new SingConfig(
                "uvr_mdxnet_1", "UVR_MDXNET_1_9703_fp16.onnx",
                SingConfig.HardwareTarget.NPU, 99, 1.5f, -0.2f,
                true, true, true, false, false, true, 3
            );
            store.write(custom);
            SingConfig readBack = store.read();
            check("uvr_mdxnet_1".equals(readBack.getSelectedModelId()), "model persisted");
            check(readBack.getHardwareTarget() == SingConfig.HardwareTarget.NPU, "target persisted");
            check(readBack.getCpuThreads() == SingConfig.MAX_CPU_THREADS, "threads clamped");
            checkNear(readBack.getVocalVolume(), 1.0f, 1e-6f, "vocal clamped upper");
            checkNear(readBack.getAccompanimentVolume(), 0.0f, 1e-6f, "inst clamped lower");
            check(readBack.getPreserveSide() && readBack.getTwoWaySlider(), "flags persisted");

            store.writeLater(initial, t -> { throw new AssertionError(t); });
            store.write(custom);
            store.writeLater(initial, t -> { throw new AssertionError(t); });
            SingConfig last = SingConfig.decode("vocalVolume=0.23".getBytes("UTF-8"));
            store.writeLater(last, t -> { throw new AssertionError(t); });
            check(store.read().getHardwareTarget() == SingConfig.HardwareTarget.NPU, "slider writes deferred");
            store.close();
            checkNear(store.read().getVocalVolume(), 0.23f, 1e-6f, "shutdown saves final slider position");
            var manager = new SingModelManager(tmpDir);
            var current = manager.catalog();
            var prior = new SingCatalogSnapshot(current.getVersion()-1, current.getModels());
            var rejected = manager.acceptCatalog(prior, "older", "older");
            check(!rejected.getHasUpdate() && rejected.getSnapshot() == current && manager.catalog() == current
                    && !new java.io.File(manager.getModelsDir(), "catalog-cache.json").exists(),
                    "older remote catalog never replaces memory or disk");
            // Legacy sing-v1.properties containing removed autoSwitchAtmosToStereo key decodes cleanly
            String legacySing = "version=1\nselectedModelId=uvr_mdxnet_1\nautoSwitchAtmosToStereo=false\n";
            SingConfig decodedLegacySing = SingConfig.decode(legacySing.getBytes("UTF-8"));
            check("uvr_mdxnet_1".equals(decodedLegacySing.getSelectedModelId()), "legacy autoSwitchAtmosToStereo ignored safely");
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testClockSync() {
        SingClockSync.reset();
        check(SingClockSync.adjustPositionUs(5_000_000L) == 5_000_000L, "clock unchanged at rest");
        SingClockSync.INSTANCE.setBuffering(true);
        SingClockSync.INSTANCE.setBufferingOffsetUs(400_000L);
        SingClockSync.INSTANCE.setLatencyOffsetUs(100_000L);
        check(SingClockSync.adjustPositionUs(5_000_000L) == 4_500_000L, "clock subtracts buffering + latency");
        check(SingClockSync.adjustPositionUs(200_000L) == 0L, "clock never goes negative");
        SingClockSync.reset();
        check(SingClockSync.adjustPositionUs(5_000_000L) == 5_000_000L, "clock reset restores raw position");
    }

    private static void testDolbyAtmosTemporarySwitchLifecycle() {
        PlaybackSession session = new PlaybackSession();
        // Only SING guard active (QUALITY=false, MENU=false) -> active=true, automatic=false, interactive=false
        session.setConfiguration(true, false, false);
        session.setHostSwitchAvailability(true, null);

        PlaybackSession.Item songA = new PlaybackSession.Item(101L, "store-A", "Atmos Song A", "Artist", 1, 0, false);
        PlaybackSession.FormatInfo atmosFmt = new PlaybackSession.FormatInfo(Mode.ATMOS, "audio/eac3-joc", "ec+3", 48000, 0, 768000, 6);
        PlaybackSession.FormatInfo losslessFmt = new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 1500000, 2);
        Map<Mode, PlaybackSession.FormatInfo> bothFormats = new EnumMap<>(Mode.class);
        bothFormats.put(Mode.ATMOS, atmosFmt);
        bothFormats.put(Mode.LOSSLESS, losslessFmt);

        // 1. Before Sing is started, Dolby Atmos plays natively untouched!
        PlaybackSession.SelectionPlan planInitial = session.planSelection(songA, 101L, 1L);
        check(!planInitial.excludeAtmos, "Atmos NOT excluded before Sing starts");
        session.onSelectionCompleted(planInitial, songA, 101L, 1L,
            List.of(Mode.LOSSLESS, Mode.ATMOS), bothFormats,
            PlaybackSession.ControlMode.NATIVE, false, null, atmosFmt, null);
        session.onAudioInputFormatChanged(101L, atmosFmt);
        check(session.snapshot().isPlayingDolby(), "Song A currently playing Dolby Atmos");
        check(!session.snapshot().singStereoOnly, "singStereoOnly false when Sing is OFF");

        // 2. Start Sing -> temporarily switch Dolby Atmos to stereo (LOSSLESS)
        PlaybackSession.ReloadRequest startReq = session.requestSingStereoMode(true, null);
        check(startReq.needsHostReload, "Atmos -> Stereo requires host reload");
        check(startReq.result.status == PlaybackSession.SwitchResult.Status.APPLIED, "Atmos -> Stereo accepted");
        check(session.isSingStereoOnly(), "singStereoOnly active");

        // During reload, planSelection must exclude Atmos and prefer LOSSLESS stereo
        check(session.markReloadSourceReplaced(startReq), "mark Sing stereo reload source replaced");
        PlaybackSession.SelectionPlan planReload = session.planSelection(songA, 101L, 2L);
        check(planReload.excludeAtmos, "reload plan excludes Atmos");
        check(planReload.singPreferredStereo == Mode.LOSSLESS, "reload plan targets LOSSLESS stereo");
        session.onSelectionCompleted(planReload, songA, 101L, 2L,
            List.of(Mode.LOSSLESS, Mode.ATMOS), bothFormats,
            PlaybackSession.ControlMode.NATIVE, false, null, losslessFmt, "人声分离临时立体声");
        session.onAudioInputFormatChanged(101L, losslessFmt);
        check(!session.snapshot().isPlayingDolby(), "Song A now playing stereo");
        check(session.snapshot().singStereoOnly, "singStereoOnly remains true");

        // 3. Stop Sing -> restores Dolby Atmos via host reload
        PlaybackSession.ReloadRequest stopReq = session.requestSingStereoMode(false, null);
        check(stopReq.needsHostReload, "stopping Sing restores Atmos via host reload");
        check(stopReq.result.status == PlaybackSession.SwitchResult.Status.APPLIED, "restore Atmos accepted");
        check(!session.isSingStereoOnly(), "singStereoOnly cleared on stop");
        check(session.markReloadSourceReplaced(stopReq), "mark Sing stop reload source replaced");
        PlaybackSession.SelectionPlan planRestored = session.planSelection(songA, 101L, 3L);
        check(!planRestored.excludeAtmos, "restored plan allows Atmos again");
        session.onSelectionCompleted(planRestored, songA, 101L, 3L,
            List.of(Mode.LOSSLESS, Mode.ATMOS), bothFormats,
            PlaybackSession.ControlMode.NATIVE, false, null, atmosFmt, null);
        session.onAudioInputFormatChanged(101L, atmosFmt);
        check(session.snapshot().isPlayingDolby(), "Song A restored to Dolby Atmos");

        PlaybackSession.ReloadRequest pending = session.requestSingStereoMode(true, null);
        check(pending.needsHostReload, "Sing queued a track reload");
        session.releaseSingForTransition();
        check(!session.snapshot().switching && !session.snapshot().singStereoOnly,
                "fade clears stereo guard without a replacement reload");
        check(!session.isReloadCurrent(pending.sessionId, pending.reloadToken, pending.queueId),
                "fade rejects pending stereo reload");
        check(!session.planSelection(songA, 101L, 3L).excludeAtmos, "no automatic re-enable after transition");

        // 4. Reload failure while switching Atmos -> Stereo must roll back safely
        PlaybackSession.ReloadRequest failReq = session.requestSingStereoMode(true, null);
        check(failReq.needsHostReload && session.isSingStereoOnly(), "second switch started");
        PlaybackSession.SwitchResult failed = session.failReload(failReq, "simulated host failure");
        check(!failed.isAccepted(), "failReload returns failure status");
        check(!session.isSingStereoOnly(), "failReload rolls back singStereoOnly");
        check(!session.snapshot().switching, "failReload clears switching flag");

        session.setHostSwitchAvailability(false, "unavailable");
        int[] depth = {0};
        Runnable remove = session.addListener(x -> {
            if (x.isPlayingDolby() && !x.switching && ++depth[0] < 10)
                session.requestSingStereoMode(true, null);
        });
        check(!session.requestSingStereoMode(true, null).result.isAccepted() && depth[0] == 0,
                "unchanged refusal cannot recursively trigger preloaded Dolby switch");
        remove.run();
        session.setHostSwitchAvailability(true, null);
        var singOnAgain = session.requestSingStereoMode(true, null);
        check(session.markReloadSourceReplaced(singOnAgain), "mark second Sing reload source replaced");
        session.onSelectionCompleted(session.planSelection(songA, 101L, 4L), songA, 101L, 4L,
                List.of(Mode.LOSSLESS, Mode.ATMOS), bothFormats,
                PlaybackSession.ControlMode.NATIVE, false, null, losslessFmt, null);
        session.onAudioInputFormatChanged(101L, losslessFmt);
        var micOff = session.requestSingStereoMode(false, null);
        check(micOff.needsHostReload, "restoration requires native reload");
        session.failReload(micOff, "restore rejected");
        check(!session.isSingStereoOnly() && !session.snapshot().switching
                && !session.planSelection(new PlaybackSession.Item(501, "501", "", "", 1, 0, false),
                501, 5).excludeAtmos, "failed restoration cannot block Dolby on the next song");

        // 5. Atmos-only track (NO stereo candidate) -> cleanly refused, never silently runs on Atmos
        PlaybackSession.Item atmosOnlySong = new PlaybackSession.Item(102L, "store-B", "Atmos Only", "Artist", 1, 0, false);
        Map<Mode, PlaybackSession.FormatInfo> atmosOnlyMap = new EnumMap<>(Mode.class);
        atmosOnlyMap.put(Mode.ATMOS, atmosFmt);
        session.onPlaybackPositionEvent(102L, atmosOnlySong, 0, false);
        PlaybackSession.SelectionPlan planOnly = session.planSelection(atmosOnlySong, 102L, 4L);
        session.onSelectionCompleted(planOnly, atmosOnlySong, 102L, 4L,
            List.of(Mode.ATMOS), atmosOnlyMap,
            PlaybackSession.ControlMode.NATIVE, false, null, atmosFmt, null);
        session.onAudioInputFormatChanged(102L, atmosFmt);
        PlaybackSession.ReloadRequest refused = session.requestSingStereoMode(true, null);
        check(!refused.needsHostReload, "Atmos-only refusal does not reload");
        check(refused.result.status == PlaybackSession.SwitchResult.Status.MODE_UNAVAILABLE, "Atmos-only returns MODE_UNAVAILABLE");
        check(!session.isSingStereoOnly(), "Atmos-only keeps singStereoOnly false");

        // 6. Stereo track -> NO_OP fast path (no reload glitch), cross-track enforcement on next Atmos song, then restore on stop!
        PlaybackSession.Item stereoSong = new PlaybackSession.Item(103L, "store-C", "Stereo Song", "Artist", 1, 0, false);
        Map<Mode, PlaybackSession.FormatInfo> stereoMap = new EnumMap<>(Mode.class);
        stereoMap.put(Mode.LOSSLESS, losslessFmt);
        session.onPlaybackPositionEvent(103L, stereoSong, 0, false);
        PlaybackSession.SelectionPlan planStereo = session.planSelection(stereoSong, 103L, 5L);
        session.onSelectionCompleted(planStereo, stereoSong, 103L, 5L,
            List.of(Mode.LOSSLESS), stereoMap,
            PlaybackSession.ControlMode.NATIVE, false, null, losslessFmt, null);
        session.onAudioInputFormatChanged(103L, losslessFmt);

        PlaybackSession.ReloadRequest stereoStart = session.requestSingStereoMode(true, null);
        check(!stereoStart.needsHostReload, "already-stereo track needs no reload");
        check(stereoStart.result.status == PlaybackSession.SwitchResult.Status.NO_OP, "already-stereo returns NO_OP");
        check(session.isSingStereoOnly(), "singStereoOnly armed for subsequent tracks");

        // Next song (Song D, supports Atmos + Lossless) preloaded while Sing stays ON
        PlaybackSession.Item songD = new PlaybackSession.Item(104L, "store-D", "Next Atmos Song", "Artist", 1, 0, false);
        PlaybackSession.SelectionPlan preloadD = session.planSelection(songD, 104L, 6L);
        check(preloadD.excludeAtmos, "next track preloaded while Sing active excludes Atmos");
        session.onSelectionCompleted(preloadD, songD, 104L, 6L,
            List.of(Mode.LOSSLESS, Mode.ATMOS), bothFormats,
            PlaybackSession.ControlMode.NATIVE, false, null, losslessFmt, null);
        session.onPlaybackPositionEvent(104L, songD, 0, false);
        // Stopping Sing on Song D must restore Dolby Atmos on Song D!
        PlaybackSession.ReloadRequest stopOnD = session.requestSingStereoMode(false, null);
        check(stopOnD.needsHostReload, "stopping Sing on cross-track Song D restores Atmos");
        check(!session.isSingStereoOnly(), "singStereoOnly cleared after Song D stop");
    }

    static final class FakeVocalsProcessor {}
    static final class FakeSVAudioRendererV2 {
        FakeVocalsProcessor vocals;
    }
    static final class FakeExoPlayerDirect {
        FakeVocalsProcessor vocalsAudioProcessor;
    }
    static final class FakeExoPlayerWithRenderer {
        Object[] renderers;
    }

    private static void testHostVocalsGuard() {
        FakeVocalsProcessor created = new FakeVocalsProcessor();

        var player = new FakeExoPlayerDirect();
        check(!SingPipelineHooks.hasHostVocalsProcessor(player, FakeVocalsProcessor.class)
            && player.vocalsAudioProcessor == null, "do not fabricate an uninitialized processor");
        player.vocalsAudioProcessor = created;
        check(SingPipelineHooks.hasHostVocalsProcessor(player, FakeVocalsProcessor.class), "detect existing processor");
        var renderer = new FakeSVAudioRendererV2();
        var nested = new FakeExoPlayerWithRenderer();
        nested.renderers = new Object[]{renderer};
        check(!SingPipelineHooks.hasHostVocalsProcessor(nested, FakeVocalsProcessor.class)
            && renderer.vocals == null, "do not modify renderer state");
        renderer.vocals = created;
        check(SingPipelineHooks.hasHostVocalsProcessor(nested, FakeVocalsProcessor.class), "detect nested processor");
    }

    public static final class FakeAudioFormat {
        public static final FakeAudioFormat NOT_SET = new FakeAudioFormat(-1, -1, -1);
        public final int sampleRate;
        public final int channelCount;
        public final int encoding;

        public FakeAudioFormat(int sampleRate, int channelCount, int encoding) {
            this.sampleRate = sampleRate;
            this.channelCount = channelCount;
            this.encoding = encoding;
        }
    }

    public interface FakeExoAudioProcessor {
        FakeAudioFormat configure(FakeAudioFormat inputAudioFormat);
        boolean isActive();
        void queueInput(ByteBuffer inputBuffer);
        void queueEndOfStream();
        ByteBuffer getOutput();
        boolean isEnded();
        void flush();
        void reset();
    }

    private static class TestBackend implements org.francasio.sing.audio.backend.InferenceBackend {
        final boolean fail;
        TestBackend(boolean fail) { this.fail = fail; }
        final SingModelSpec spec = new SingModelSpec("test", "test", "", "", 0, 0, 1f,
            false, true, false, false, false, 4096, 44100);
        public String getProviderName() { return "test"; }
        public String getShortProviderName() { return "test"; }
        public SingModelSpec getModelSpec() { return spec; }
        public int getNumBins() { return 0; }
        public void run(float[] a, float[] b) { throw new AssertionError(); }
        public void resetStates() {}
        public void close() {}
        public void runTimeDomain(float[] input, float[] output, int frames) {
            if (fail) throw new IllegalStateException("synthetic inference failure");
            Arrays.fill(output, 0.125f);
        }
    }

    private static void testFatalPcmAllocatorFailure() throws Exception {
        var start = new CountDownLatch(1);
        var core = new SingAudioProcessor();
        int[] notices = {0};
        core.setOnFallback(() -> { notices[0]++; return kotlin.Unit.INSTANCE; });
        core.attachBackend(new TestBackend(false) {
            @Override public void runTimeDomain(float[] in, float[] out, int frames) {
                try { start.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                Arrays.fill(out, 0.125f);
            }
        });
        try {
            core.setEnabled(true);
            Object owner = new Object();
            var input = ByteBuffer.allocateDirect(20480 * 4);
            while (input.hasRemaining()) {
                core.processDirect(input, 44100, 2, PcmOutput.ENCODING_PCM_16BIT, ByteBuffer::allocateDirect, owner);
            }
            var engine = core.getBurstEngine();
            start.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (engine.getAvailableVocalFrames() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
            check(engine.getAvailableVocalFrames() > 0, "fatal allocator test has primed PCM");
            boolean failed = false;
            try {
                core.pullPending(owner, false, 44100, 2, PcmOutput.ENCODING_PCM_16BIT,
                    count -> { throw new IllegalArgumentException("synthetic allocator failure"); });
            } catch (IllegalStateException e) { failed = true; }
            long generation = core.getFallbackGeneration();
            check(failed && notices[0] == 1 && !core.isEnabled(), "unrecoverable PCM failure is explicit, not silent passthrough");
            core.reset();
            check(core.stillBypassing(generation) && core.isFatalFallback(generation), "host flush preserves pending failure notification");
            core.setEnabled(true);
            check(!core.stillBypassing(generation), "user reactivation retires old failure generation");
        } finally {
            start.countDown();
            core.release();
        }
    }

    private static void testPrimedOutputWithoutInput() throws Exception {
        var release = new CountDownLatch(1);
        var core = new SingAudioProcessor();
        core.attachBackend(new TestBackend(false) {
            @Override public void runTimeDomain(float[] input, float[] output, int count) {
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                Arrays.fill(output, 0.125f);
            }
        });
        try {
            core.setEnabled(true);
            var holder = new SingProxyAudioProcessor(core, FakeExoAudioProcessor.class, FakeAudioFormat.class, () -> false);
            var proxy = (FakeExoAudioProcessor) holder.getProxyInstance();
            proxy.configure(new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT));
            var input = ByteBuffer.allocateDirect(20480 * 4);
            while (input.hasRemaining()) {
                proxy.queueInput(input);
                check(!proxy.getOutput().hasRemaining(), "no dry audio during burst priming");
            }
            var engine = core.getBurstEngine();
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (engine.getAvailableVocalFrames() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
            check(engine.getAvailableVocalFrames() == 4096, "one complete healthy inference block");
            check(engine.getNeedsStartupBurst(), "short first block allows bounded asynchronous refill");
            int first = proxy.getOutput().remaining() / 4;
            int next = proxy.getOutput().remaining() / 4;
            check(first == 2048 && next == 2048 && engine.getAvailableVocalFrames() == 0,
                    "output-only polls drain the complete primed range");
            check(!proxy.getOutput().hasRemaining() && !proxy.isEnded(), "no replay or premature EOS");
            proxy.queueEndOfStream();
            int heard = first + next;
            while (!proxy.isEnded() && System.nanoTime() < deadline) {
                heard += proxy.getOutput().remaining() / 4;
                Thread.sleep(1);
            }
            check(heard == 20480 && proxy.isEnded() && !engine.getBypass(),
                    "healthy EOS has no duplicate, lost or fallback frames");
        } finally {
            release.countDown();
            core.release();
        }
    }

    private static void testLateInferenceFailureWithoutInput() throws Exception {
        var start = new CountDownLatch(1);
        var failNext = new CountDownLatch(1);
        var core = new SingAudioProcessor();
        int[] notices = {0};
        core.setOnFallback(() -> { notices[0]++; return kotlin.Unit.INSTANCE; });
        core.attachBackend(new TestBackend(false) {
            private int block;
            @Override public void runTimeDomain(float[] in, float[] out, int frames) {
                try {
                    start.await(10, TimeUnit.SECONDS);
                    if (++block == 6) failNext.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (block == 6) throw new IllegalStateException("late test inference failure");
                Arrays.fill(out, 0.125f);
            }
        });
        try {
            core.setEnabled(true);
            var holder = new SingProxyAudioProcessor(core, FakeExoAudioProcessor.class, FakeAudioFormat.class, () -> false);
            var proxy = (FakeExoAudioProcessor) holder.getProxyInstance();
            proxy.configure(new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT));
            var input = ByteBuffer.allocateDirect(24576 * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 1; i <= 24576; i++) input.putShort((short) i).putShort((short) -i);
            input.flip();
            while (input.hasRemaining()) {
                proxy.queueInput(input);
                check(!proxy.getOutput().hasRemaining(), "no dry PCM before first inference");
            }
            var engine = core.getBurstEngine();
            start.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (engine.getAvailableVocalFrames() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
            int heard = proxy.getOutput().remaining() / 4;
            check(heard == 2048 && engine.getPendingPrimedFrames() == 2048, "failure starts mid-block");
            failNext.countDown();
            while (!engine.getBypass() && System.nanoTime() < deadline) Thread.sleep(1);
            check(engine.getBypass(), "worker signaled late failure");
            while (heard < 24576) {
                var out = proxy.getOutput().order(ByteOrder.LITTLE_ENDIAN);
                check(out.hasRemaining(), "output-only polls must drain late fallback");
                while (out.hasRemaining()) {
                    int i = ++heard;
                    if (out.getShort() != i || out.getShort() != -i)
                        throw new AssertionError("fallback reordered or replayed frame " + i);
                }
            }
            check(heard == 24576 && notices[0] == 1 && !proxy.getOutput().hasRemaining(),
                    "no input or EOS needed for complete fallback and one notification");
            proxy.queueEndOfStream();
            check(proxy.isEnded() && !proxy.getOutput().hasRemaining() && notices[0] == 1,
                    "late EOS cannot replay PCM or repeat fallback");
        } finally {
            start.countDown();
            failNext.countDown();
            core.release();
        }
    }

    private static void testPrimingDeadlines() throws Exception {
        // A delayed worker and a controllable monotonic clock keep deadline checks deterministic.
        for (int frames : new int[]{1, 6001, 20480}) {
            boolean shortTail = frames < 20480;
            var time = new java.util.concurrent.atomic.AtomicLong();
            var core = new SingAudioProcessor(time::get);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            int[] notices = {0};
            core.setOnFallback(() -> { notices[0]++; return kotlin.Unit.INSTANCE; });
            core.attachBackend(new TestBackend(false) {
                @Override public void runTimeDomain(float[] in, float[] out, int count) {
                    entered.countDown();
                    try { release.await(10, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    Arrays.fill(out, 0.125f);
                }
            });
            core.setEnabled(true);
            core.setVocalVolume(0f);
            core.setSmoothRamp(false);
            var holder = new SingProxyAudioProcessor(core, FakeExoAudioProcessor.class, FakeAudioFormat.class, () -> false);
            var proxy = (FakeExoAudioProcessor) holder.getProxyInstance();
            proxy.configure(new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT));
            try {
                var input = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 1; i <= frames; i++) input.putShort((short) i).putShort((short) -i);
                input.flip();
                while (input.hasRemaining()) {
                    proxy.queueInput(input);
                    check(!proxy.getOutput().hasRemaining(), "SFA withholds dry PCM until inference");
                }
                if (shortTail) {
                    time.addAndGet(8000);
                    check(!proxy.getOutput().hasRemaining(), "partial context alone cannot trigger fallback");
                    proxy.queueEndOfStream();
                }
                check(entered.await(2, TimeUnit.SECONDS), "short EOS and full input both run inference");
                time.addAndGet(shortTail ? 999 : 3999);
                if (shortTail) proxy.queueEndOfStream();
                check(!proxy.getOutput().hasRemaining() && !proxy.isEnded(), "deadline never releases early");
                time.incrementAndGet();
                if (shortTail) {
                    check(!proxy.isEnded(), "polling EOS cannot discard the unheard tail");
                    time.addAndGet(10000);
                    check(!proxy.isEnded(), "unpulled PCM still belongs to this stream");
                }
                int heard = 0;
                while (heard < frames) {
                    var out = proxy.getOutput().order(ByteOrder.LITTLE_ENDIAN);
                    check(out.hasRemaining(), "output-only poll drains watchdog fallback");
                    while (out.hasRemaining()) {
                        int i = ++heard;
                        if (out.getShort() != i || out.getShort() != -i)
                            throw new AssertionError("missing or repeated fallback frame " + i);
                    }
                }
                if (!shortTail) proxy.queueEndOfStream();
                check(proxy.isEnded() && !proxy.getOutput().hasRemaining() && heard == frames,
                        "drain completes without duplicate PCM");
                check(notices[0] == (shortTail ? 0 : 1) && core.getSeparatedFrames() == 0,
                        "short tail does not trip global mic failure");
                proxy.flush();
                release.countDown();
                proxy.queueInput(ByteBuffer.allocateDirect(4));
                proxy.queueEndOfStream();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                ByteBuffer next;
                while (!(next = proxy.getOutput()).hasRemaining() && System.nanoTime() < until)
                    Thread.sleep(1);
                check(next.remaining() == 4 && next.order(ByteOrder.LITTLE_ENDIAN).getShort() == -4096
                        && proxy.isEnded(), "next one-frame stream separates after a timeout");
                proxy.flush();
                proxy.queueEndOfStream();
                check(proxy.isEnded() && !proxy.getOutput().hasRemaining(), "empty EOS needs no worker output");
            } finally {
                release.countDown();
                core.release();
            }
        }
    }

    private static void testFallbackBurstOrdering(int rounds) throws Exception {
        // Push again immediately when inference and the next queueInput can race.
        var core = new SingAudioProcessor();
        var rendezvous = new java.util.concurrent.CyclicBarrier(2);
        core.attachBackend(new TestBackend(true) {
            @Override public void runTimeDomain(float[] input, float[] output, int frames) {
                try { rendezvous.await(2, TimeUnit.SECONDS); }
                catch (Exception e) { throw new IllegalStateException(e); }
                super.runTimeDomain(input, output, frames);
            }
        });
        core.setEnabled(true);
        var holder = new SingProxyAudioProcessor(core, FakeExoAudioProcessor.class, FakeAudioFormat.class, () -> false);
        var proxy = (FakeExoAudioProcessor) holder.getProxyInstance();
        proxy.configure(new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT));
        try {
            final int frames = 32769;
            var input = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < frames; i++) input.putShort((short)i).putShort((short)~i);
            for (int round = 0; round < rounds; round++) {
                proxy.flush();
                input.flip();
                proxy.queueInput(input);
                check(!proxy.getOutput().hasRemaining(), "still waiting for the first inference");
                rendezvous.await(2, TimeUnit.SECONDS);
                int heard = 0;
                boolean signalled = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!proxy.isEnded() && System.nanoTime() < deadline) {
                    if (input.hasRemaining()) {
                        proxy.queueInput(input);
                    } else if (!signalled) {
                        proxy.queueEndOfStream();
                        signalled = true;
                    }
                    ByteBuffer out = proxy.getOutput().order(ByteOrder.LITTLE_ENDIAN);
                    if (!out.hasRemaining() && signalled) Thread.sleep(1);
                    while (out.hasRemaining()) {
                        short l = out.getShort(), r = out.getShort();
                        if (l != (short)heard || r != (short)~heard) {
                            throw new AssertionError("fallback burst " + round + " expected " + heard + " got " + l + "/" + r);
                        }
                        heard++;
                    }
                }
                check(proxy.isEnded() && heard == frames, "concurrent bypass keeps ordered burst");
            }
        } finally { core.release(); }
    }

    private static void testPcmTimeline() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            SingAudioProcessor core = new SingAudioProcessor();
            int[] notifications = {0};
            core.setOnFallback(() -> { notifications[0]++; return kotlin.Unit.INSTANCE; });
            core.attachBackend(new TestBackend(mode == 1));
            core.setSmoothRamp(false);
            core.setVocalVolume(0f);
            core.setEnabled(true);
            var holder = new SingProxyAudioProcessor(core, FakeExoAudioProcessor.class, FakeAudioFormat.class, () -> false);
            var proxy = (FakeExoAudioProcessor) holder.getProxyInstance();
            proxy.configure(new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT));
            try {
                int frames = 117317;
                ByteBuffer input = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < frames; i++) input.putShort((short)(i % 22001)).putShort((short)-(i % 22001));
                input.flip();
                int count = 0;
                boolean signalled = false;
                long deadline = System.nanoTime() + 8_000_000_000L;
                while (!proxy.isEnded() && System.nanoTime() < deadline) {
                    if (input.hasRemaining()) {
                        proxy.queueInput(input);
                        if (mode == 2) core.setEnabled(false);
                    } else if (!signalled) {
                        proxy.queueEndOfStream();
                        signalled = true;
                    }
                    ByteBuffer out = proxy.getOutput().order(ByteOrder.LITTLE_ENDIAN);
                    if (!out.hasRemaining()) Thread.sleep(1);
                    while (out.hasRemaining()) {
                        int sample = count % 22001, shift = mode == 0 ? 4096 : 0;
                        if (out.getShort() != sample - shift || out.getShort() != -sample - shift)
                            throw new AssertionError("PCM mismatch at frame " + count + " mode " + mode);
                        count++;
                    }
                }
                check(notifications[0] == (mode == 1 ? 1 : 0), "fallback notice only on failure");
                if (mode != 2) check(core.getSeparatedFrames() == (mode == 0 ? frames : 0),
                        "processed input alone never counts as separated output");
                check(core.stillBypassing(core.getFallbackGeneration()) == (mode == 1),
                    "only an actual failure can turn off the mic");
                check(proxy.isEnded() && count == frames, "all frames once, in order, mode " + mode);
                proxy.flush();
                check(!core.stillBypassing(core.getFallbackGeneration()), "old failure cannot disable next track");
                check(core.activeOwner() == null, "flush retires stream after mode " + mode);
            } finally {
                core.release();
            }
        }
        var engine = new SingSeparationEngine(new TestBackend(false));
        try {
            engine.activate();
            engine.pushInput(new float[]{0.25f, -0.25f}, 1);
            engine.checkStall(100L);
            engine.checkStall(4100L);
            float[] output = new float[4];
            check(engine.popAndBlend(output, 2, 0f, 0f) == 1 && output[0] == 0.25f && output[1] == -0.25f,
                "stalled first block drains partial original PCM");
            engine.reset();
            check(!engine.getBypass() && engine.popAndBlend(output, 1, 1f, 1f) == 0, "seek discards bypass frames");
        } finally { engine.release(); }

        var changing = new SingSeparationEngine(new TestBackend(false));
        try {
            changing.activate();
            changing.pushInput(new float[4096], 2048);
            boolean rejected = false;
            try { changing.updateBackend(new TestBackend(false)); }
            catch (IllegalStateException expected) { rejected = true; }
            check(rejected && changing.getCushionFrames() == 2048, "backend replacement preserves buffered PCM");
        } finally { changing.release(); }

        var started = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        var disposed = new CountDownLatch(1);
        var busyEngine = new SingSeparationEngine(new TestBackend(false) {
            public void runTimeDomain(float[] input, float[] output, int frames) {
                started.countDown();
                try { unblock.await(4, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            public void close() { disposed.countDown(); }
        });
        try {
            busyEngine.activate();
            busyEngine.pushInput(new float[40960], 20480);
            check(started.await(2, TimeUnit.SECONDS), "simulated slow inference started");
            Thread closer = new Thread(busyEngine::release);
            closer.start();
            closer.join(800);
            check(!closer.isAlive() && disposed.getCount() == 1, "close returns without freeing live backend");
        } finally { unblock.countDown(); busyEngine.release(); }
        check(disposed.await(2, TimeUnit.SECONDS), "worker closes backend after inference returns");

        // Hold the first publishable block across a seek. Its late result must
        // never overwrite frame zero of the newly queued stream.
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var delayed = new SingSeparationEngine(new TestBackend(false) {
            int calls;
            @Override public void runTimeDomain(float[] input, float[] output, int frames) {
                if (++calls == 5) {
                    entered.countDown();
                    try { resume.await(3, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    Arrays.fill(output, 0.75f);
                } else Arrays.fill(output, 0.125f);
            }
        });
        try {
            delayed.activate();
            delayed.pushInput(new float[40960], 20480);
            check(entered.await(2, TimeUnit.SECONDS), "worker reached first publishable block");
            delayed.reset();
            delayed.pushInput(new float[]{0.5f, -0.5f}, 1);
            delayed.onEndOfStream();
            resume.countDown();
            long until = System.nanoTime() + 2_000_000_000L;
            while (delayed.getAvailableVocalFrames() == 0 && System.nanoTime() < until) Thread.sleep(1);
            float[] fresh = new float[2];
            check(delayed.popAndBlend(fresh, 1, 0f, 1f) == 1 && fresh[0] == 0.375f && fresh[1] == -0.625f,
                "late inference discarded across seek");
            check(delayed.isEnded(), "new one-frame stream drains exactly once");
        } finally {
            resume.countDown();
            delayed.release();
        }
    }

    private static void testSingProxyAudioProcessor() {
        SingAudioProcessor core = new SingAudioProcessor();
        final boolean[] nativeVocalsActive = new boolean[]{false};
        SingProxyAudioProcessor holder = new SingProxyAudioProcessor(
            core,
            FakeExoAudioProcessor.class,
            FakeAudioFormat.class,
            () -> nativeVocalsActive[0]
        );
        FakeExoAudioProcessor proxy = (FakeExoAudioProcessor) holder.getProxyInstance();

        // 1. Multichannel (Atmos 6ch) rejected -> returns NOT_SET and stays inactive
        FakeAudioFormat atmos6ch = new FakeAudioFormat(48000, 6, PcmOutput.ENCODING_PCM_16BIT);
        check(proxy.configure(atmos6ch) == FakeAudioFormat.NOT_SET, "proxy rejects 6ch Atmos format");
        core.setEnabled(true);
        check(!proxy.isActive(), "proxy stays inactive for multichannel format");

        // 2. Stereo 44.1kHz 16-bit accepted -> active when Sing enabled and native vocals absent
        FakeAudioFormat stereo = new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT);
        check(proxy.configure(stereo) == stereo, "proxy accepts stereo PCM format");
        check(proxy.isActive(), "proxy active when Sing enabled and native VocalsAudioProcessor absent");

        // 3. Yields cleanly when native VocalsAudioProcessor is active (zero double processing)
        nativeVocalsActive[0] = true;
        check(!proxy.isActive(), "proxy yields automatically when native VocalsAudioProcessor active");
        nativeVocalsActive[0] = false;
        check(proxy.isActive(), "proxy resumes when native VocalsAudioProcessor inactive");

        // 4. Passthrough bytes preserved verbatim when Sing is OFF (or no backend attached)
        core.setEnabled(false);
        check(!proxy.isActive(), "proxy inactive when Sing disabled");
        ByteBuffer input = ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN);
        input.putShort((short) 1234).putShort((short) -5678).putShort((short) 42).putShort((short) -99);
        input.flip();
        proxy.queueInput(input);
        ByteBuffer out = proxy.getOutput();
        check(out.remaining() == 8, "passthrough output preserves byte count");
        out.order(ByteOrder.LITTLE_ENDIAN);
        check(out.getShort() == 1234 && out.getShort() == -5678, "passthrough output preserves exact PCM samples");

        // 5. EOS / isEnded / flush / reset lifecycle
        proxy.queueEndOfStream();
        check(proxy.isEnded(), "proxy reports ended after EOS with drained output");
        proxy.flush();
        check(!proxy.isEnded(), "flush clears ended state");
        proxy.reset();
        check(!holder.isConfiguredStereo(), "reset clears configured stereo state");
    }

    static final class FakeInputFormat24 {
        int sampleRate = 48000;
        int channelCount = 2;
        int pcmEncoding = PcmOutput.ENCODING_PCM_24BIT;
    }

    static final class FakeLosslessFloatConfiguration {
        FakeInputFormat24 inputFormat = new FakeInputFormat24();
        int inputSampleRate = 48000;
        int inputPcmFrameSize = 6; // 2ch * 3 bytes (24-bit)
        int outputSampleRate = 48000;
        int outputEncoding = PcmOutput.ENCODING_PCM_FLOAT;
        int outputPcmFrameSize = 8; // 2ch * 4 bytes (float32 after FloatResamplingAudioProcessor)
    }

    private static void testLosslessFloatConfigurationExtraction() {
        FakeLosslessFloatConfiguration cfg = new FakeLosslessFloatConfiguration();
        int[] spec = SingPipelineHooks.extractFormatSpecFromConfiguration(cfg);
        check(spec != null, "24-bit Lossless float-resampled Configuration resolved non-null");
        check(spec[0] == 48000, "resolved outputSampleRate == 48000");
        check(spec[1] == 2, "resolved stereo channelCount == 2 (not inputPcmFrameSize/4 == 1)");
        check(spec[2] == PcmOutput.ENCODING_PCM_FLOAT,
            "resolved post-resampler outputEncoding == ENCODING_PCM_FLOAT (not raw 24-bit)");
    }

    enum Phase { IDLE, FADE_OUT, FADE_IN, COMPLETED }
    static final class Fade {
        Phase fadePhase = Phase.IDLE;
        boolean transitionDataAvailable, isComputeTransitionJobExecuted;
        boolean canFadeBetweenPeriods(Object first, Object second) { return true; }
        boolean maybeStartCrossFading(Object lead, Object follow, long position) { return false; }
        void doCrossFade(Object lead, Object follow, long position) {}
        void maybeDoFadeOut(Object lead, long position) {}
        void reset() {}
    }

    private static void testFadeObserver() throws Exception {
        List<Boolean> changes = new ArrayList<>();
        SingFadeObserver observer = new SingFadeObserver(Fade.class, changes::add);
        HookGroup group = new HookGroup();
        Map<String, Executable> methods = new HashMap<>();
        observer.install(new TestPluginHooks() {
            @Override public PluginRegistration observe(Executable m, int priority, PluginObserver callback) {
                check(priority == PRIORITY_HIGH && callback == observer, "observe final AutoMix outcome");
                methods.put(m.getName(), m);
                return () -> methods.remove(m.getName());
            }
            @Override public PluginRegistration observe(Executable m, PluginObserver callback) {
                throw new AssertionError("no default priority");
            }
            @Override public PluginRegistration hook(Executable m, boolean exclusive, PluginHook callback) {
                throw new AssertionError("never suppress host fade");
            }
        }, group, Object.class);
        Fade control = new Fade();
        Object[] args = new Object[0];
        var tick = new PluginObservation(methods.get("doCrossFade"), control, args, null, null);
        var fadeOut = new PluginObservation(methods.get("maybeDoFadeOut"), control, args, null, null);
        var start = methods.get("maybeStartCrossFading");
        var mixed = new PluginObservation(start, control, args, true, null);
        for (int action = 0; action < 3; action++) {
            var sampled = new java.util.concurrent.CountDownLatch(1);
            var resume = new java.util.concurrent.CountDownLatch(1);
            var race = new SingFadeObserver(Fade.class, () -> {
                sampled.countDown();
                try { resume.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return control;
            }, changes::add);
            control.fadePhase = Phase.FADE_OUT;
            race.before(mixed);
            Thread worker = new Thread(() -> race.after(mixed));
            worker.start();
            try {
                check(sampled.await(3, java.util.concurrent.TimeUnit.SECONDS), "sample before reset");
                control.fadePhase = Phase.IDLE;
                if (action == 0) race.after(new PluginObservation(methods.get("reset"), control, args, null, null));
                else if (action == 1) race.cancelControl(control);
                else race.cancel();
            } finally { resume.countDown(); worker.join(3000); }
            check(!worker.isAlive() && !race.active() && changes.isEmpty() && race.reserveMic() != 0,
                    "reset or cancellation fences a slow phase sample");
        }
        var direct = new SingFadeObserver(Fade.class, changes::add);
        long priorMic = direct.reserveMic();
        direct.before(mixed);
        check(direct.holdsMic(priorMic), "in-flight start cannot revoke earlier mic");
        direct.after(mixed);
        check(!direct.holdsMic(priorMic), "actual start revokes earlier mic");
        direct.after(tick);
        check(direct.active(), "idle tick alone is not a seek receipt");
        direct.recheck();
        check(!direct.active() && changes.equals(List.of(true, false)), "IDLE on seek releases a tracked fade");
        changes.clear();
        var scoped = new SingFadeObserver(Fade.class, () -> control, changes::add);
        var foreignStart = new PluginObservation(start, new Fade(), args, true, null);
        scoped.before(foreignStart);
        long independent = scoped.reserveMic();
        check(independent != 0, "an in-flight foreign fade cannot deny a proven local mic request");
        scoped.after(foreignStart);
        check(scoped.holdsMic(independent), "foreign receipt does not revoke a local preparation");
        scoped.releaseMic(independent);
        var localStart = new PluginObservation(start, control, args, false, null);
        scoped.before(localStart);
        check(scoped.reserveMic() == 0, "local start still excludes a racing mic");
        scoped.after(localStart);
        check(!scoped.active() && changes.isEmpty(), "verified foreign player cannot close active mic");
        control.fadePhase = Phase.FADE_IN;
        check(scoped.reserveMic() == 0, "binding during existing fade rejects mic before first callback");
        control.fadePhase = Phase.COMPLETED;
        scoped.after(tick);
        check(scoped.reserveMic() != 0, "verified end permits fresh click");
        changes.clear();

        var starting = new PluginObservation(start, control, args, false, null);
        observer.before(starting);
        check(observer.reserveMic() == 0, "pending start rejects a racing mic even before FADE_OUT");
        observer.after(starting);
        long mic = observer.reserveMic();
        check(mic != 0 && observer.holdsMic(mic), "skipped start releases mic without toggling UI");
        observer.releaseMic(mic);
        check(!observer.holdsMic(mic), "old preparation cannot re-enable Sing");
        observer.after(fadeOut);
        check(changes.isEmpty(), "no lock on planning, idle fade attempts or skipped mix");
        control.fadePhase = Phase.FADE_OUT;
        observer.after(new PluginObservation(start, control, args, true, null));
        observer.after(tick);
        control.fadePhase = Phase.FADE_IN;
        observer.after(tick);
        observer.after(new PluginObservation(methods.get("reset"), new Fade(), args, null, null));
        check(observer.active() && changes.equals(List.of(true)), "lock once through handoff and unrelated reset");
        control.fadePhase = Phase.COMPLETED;
        observer.after(tick);
        check(!observer.active() && changes.equals(List.of(true, false)), "unlock at mix completion");
        control.fadePhase = Phase.FADE_OUT;
        observer.after(fadeOut);
        check(observer.active(), "native fade-out locks even before crossfade");
        observer.after(new PluginObservation(methods.get("reset"), control, args, null, null));
        check(!observer.active(), "host reset releases mic");
        observer.after(fadeOut);
        observer.after(new PluginObservation(start, control, args, null, new IllegalStateException()));
        check(!observer.active(), "error releases mic");
        observer.after(fadeOut);
        observer.recheck();
        check(observer.active(), "seek cannot cancel an observed live fade");
        control.fadePhase = Phase.COMPLETED;
        observer.recheck();
        observer.cancel();
        check(!observer.active() && changes.size() == 8, "completion on seek and teardown notify once");
        // Issue #3-B: Dual-controller overlap (A FADE_OUT, B FADE_IN, B reset) MUST keep active() == true!
        changes.clear();
        Fade ctrlA = new Fade(), ctrlB = new Fade();
        ctrlA.fadePhase = Phase.FADE_OUT;
        observer.after(new PluginObservation(methods.get("maybeDoFadeOut"), ctrlA, args, null, null));
        check(observer.active() && observer.owns(ctrlA) && changes.equals(List.of(true)),
                "Issue #3-B: ctrlA FADE_OUT locks Sing");
        ctrlB.fadePhase = Phase.FADE_IN;
        observer.after(new PluginObservation(methods.get("maybeDoFadeOut"), ctrlB, args, null, null));
        check(observer.active() && observer.owns(ctrlA) && observer.owns(ctrlB) && changes.equals(List.of(true)),
                "Issue #3-B: ctrlB FADE_IN joins active set without duplicate edge");
        ctrlB.fadePhase = Phase.IDLE;
        observer.recheck();
        check(observer.owns(ctrlA) && !observer.owns(ctrlB) && changes.equals(List.of(true)),
                "seek releases only idle B while A is fading");
        ctrlB.fadePhase = Phase.FADE_IN;
        observer.after(new PluginObservation(methods.get("maybeDoFadeOut"), ctrlB, args, null, null));
        observer.after(new PluginObservation(methods.get("reset"), ctrlB, args, null, null));
        check(observer.active() && observer.owns(ctrlA) && !observer.owns(ctrlB) && changes.equals(List.of(true)),
                "Issue #3-B: ctrlB reset MUST NOT release lock while ctrlA is still in FADE_OUT");
        // cancelControl(ctrlB) also leaves ctrlA locked; completing ctrlA cleanly unlocks!
        observer.cancelControl(ctrlB);
        check(observer.active() && observer.owns(ctrlA), "Issue #3-B: cancelControl(B) keeps A locked");
        ctrlA.fadePhase = Phase.COMPLETED;
        observer.after(new PluginObservation(methods.get("doCrossFade"), ctrlA, args, null, null));
        check(!observer.active() && !observer.owns(ctrlA) && changes.equals(List.of(true, false)),
                "Issue #3-B: lock releases cleanly only when all overlapping controllers finish");
        group.close();
        check(methods.isEmpty(), "all fade observers unregistered");
    }

    private static void testHookRelease() {
        List<Integer> order = new ArrayList<>();
        HookGroup group = new HookGroup();
        group.add(() -> order.add(1));
        group.add(() -> { order.add(2); throw new IllegalStateException("unregister failed"); });
        group.add(() -> order.add(3));
        try { group.close(); throw new AssertionError("lost unregister failure"); }
        catch (IllegalStateException expected) { /* all callbacks still released */ }
        // Repeating close used to silently appear clean after a failed callback.
        // Preserve reverse-order cleanup and assert the authoritative failed receipt instead.
        try { group.close(); throw new AssertionError("uncertain cleanup was falsely confirmed"); }
        catch (IllegalStateException expected) { /* restart required, no duplicate closure */ }
        check(order.equals(List.of(3, 2, 1)), "cleanup proceeds past failed registration in reverse order");
        check(group.closeUnconfirmed(), "failed cleanup remains quarantined across a second close");
    }

    private static void testRuntimeCache() throws Exception {
        File dir = Files.createTempDirectory("sing-dsp-test").toFile();
        var profile = SingDeviceProfile.classify("", "", "", "", "", "", List.of("x86_64"), 4);
        var manager = new SingRuntimeManager(dir, profile);
        var artifact = SingRuntimeManager.Companion.getUPSTREAM_APK_BY_ABI().get("x86_64");
        File cache = manager.artifactDir(artifact);
        cache.mkdirs();
        File dsp = new File(cache, "libsing_dsp.so"), mnn = new File(cache, "libMNN.so");
        File marker = new File(cache, artifact.getId()+".sha256");
        try {
            Files.writeString(dsp.toPath(), "dsp");
            Files.writeString(mnn.toPath(), "mnn");
            check(!manager.isDspInstalled(), "unverified files alone are not ready");
            Files.writeString(marker.toPath(), "archive " + artifact.getExpectedDigest()
                    + "\nlibsing_dsp.so " + SingRuntimeManager.computeDigest(dsp, "SHA-256")
                    + "\nlibMNN.so " + SingRuntimeManager.computeDigest(mnn, "SHA-256"));
            check(manager.isDspInstalled(), "verified cache avoids a second download");
            File unknown = new File(cache, "libunexpected.so");
            Files.writeString(unknown.toPath(), "unlisted");
            check(!manager.isDspInstalled(), "unlisted native library makes runtime unverified");
            unknown.delete();
            Files.writeString(dsp.toPath(), "bad");
            check(!manager.isDspInstalled(), "same-size corruption requires reinstall");
            check(!manager.isOnnxInstalled() && !manager.isQnnInstalled(), "optional runtimes are independent");
            var x86 = SingDeviceProfile.classify("", "", "", "", "", "", List.of("x86"), 4);
            check("x86".equals(SingRuntimeManager.resolveSupportedAbi(x86)), "unsupported ABI never falls back to arm64");
        } finally {
            manager.close();
            deleteRecursively(dir);
        }
    }

    private static void testRuntimeArtifactDigests() {
        String qnnKey = SingBackendFactory.qnnCacheIdentity("a", "r", "v75", "strict", "fp16", false, 2, true);
        check(!qnnKey.equals(SingBackendFactory.qnnCacheIdentity("b", "r", "v75", "strict", "fp16", false, 2, true)),
            "QNN cache misses on changed model bytes");
        check(!qnnKey.equals(SingBackendFactory.qnnCacheIdentity("a", "r2", "v75", "strict", "fp16", false, 2, true)),
            "QNN cache misses on changed runtime bundle");
        List<SingRuntimeManager.RemoteArtifact> artifacts = new ArrayList<>();
        artifacts.addAll(SingRuntimeManager.Companion.getUPSTREAM_APK_BY_ABI().values());
        artifacts.add(SingRuntimeManager.Companion.getORT_QNN_AAR());
        artifacts.add(SingRuntimeManager.Companion.getORT_STD_AAR());
        artifacts.add(SingRuntimeManager.Companion.getQNN_RUNTIME_AAR());
        for (SingRuntimeManager.RemoteArtifact art : artifacts) {
            int expectedLen = "SHA-256".equals(art.getDigestAlgo()) ? 64 : 40;
            String d = art.getExpectedDigest();
            check(d.length() == expectedLen && d.matches("[0-9a-f]+"),
                "valid " + art.getDigestAlgo() + " digest length (" + expectedLen + ") for " + art.getId());
        }
    }

    private static void testSingBadgeAvoidanceModes() throws Exception {
        MenuRenderedFormat lossless = new MenuRenderedFormat(
            MenuQualityTier.LOSSLESS, "audio/alac", 44100, 16, 0, null, null, null, 1L, true
        );
        MenuRenderedFormat high = new MenuRenderedFormat(
            MenuQualityTier.HIGH, "audio/mp4a-latm", 44100, 0, 256000, null, null, null, 1L, true
        );
        MenuConfig extOn = new MenuConfig(true, true, true, false, false, false);
        MenuConfig extOff = new MenuConfig(false, false, false, false, false, false);

        // Both extended-badge ON and OFF must enter SING_AVOIDANCE when Sing is active
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOn, lossless, true) == PlayerBadgeVisualMode.SING_AVOIDANCE,
            "extended badge ON + Lossless yields to SING_AVOIDANCE when Sing active");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOn, high, true) == PlayerBadgeVisualMode.SING_AVOIDANCE,
            "extended badge ON + High Quality yields to SING_AVOIDANCE when Sing active");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOff, lossless, true) == PlayerBadgeVisualMode.SING_AVOIDANCE,
            "extended badge OFF + Lossless yields to SING_AVOIDANCE when Sing active");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOff, high, true) == PlayerBadgeVisualMode.SING_AVOIDANCE,
            "extended badge OFF + High Quality yields to SING_AVOIDANCE when Sing active");

        // When Sing turns OFF, exact normal badge modes restore for BOTH settings
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOn, lossless, false) == PlayerBadgeVisualMode.PRESERVE_LOSSLESS,
            "extended badge ON + Lossless restores PRESERVE_LOSSLESS when Sing stops");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOn, high, false) == PlayerBadgeVisualMode.EXTENDED_HIGH_QUALITY,
            "extended badge ON + High Quality restores EXTENDED_HIGH_QUALITY when Sing stops");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOff, lossless, false) == PlayerBadgeVisualMode.NATIVE_UNMODIFIED,
            "extended badge OFF restores NATIVE_UNMODIFIED when Sing stops");

        // SingBadgeState listener & binder ownership coordination
        SingBadgeState.resetImmediate();
        int[] notifications = new int[]{0};
        try (AutoCloseable sub = SingBadgeState.addListener(() -> notifications[0]++)) {
            SingBadgeState.setActive(true);
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive() && notifications[0] == 1,
                "SingBadgeState notifies listeners on false -> true");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_OUT,
                "SingBadgeState enters FADE_OUT when Sing turns ON");
            SingBadgeState.setActive(true);
            check(notifications[0] == 1, "SingBadgeState suppresses duplicate notifications");
            SingBadgeState.setActive(false);
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive() && notifications[0] == 2,
                "SingBadgeState notifies listeners on true -> false");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.RESTORE_IMMEDIATE,
                "setActive(false) performs immediate restore");
        }

        // Upstream Sing timing state machine: 250ms fade-out, 3500ms post-disable hold, 300ms fade-in,
        // seek/skip immediate restore during hold, re-enable cancelling cooldown.
        check(SingBadgeState.FADE_OUT_DURATION_MS == 250L, "fade-out duration matches upstream 250ms");
        check(SingBadgeState.DISABLE_COOLDOWN_MS == 3500L, "post-disable hold matches upstream 3500ms");
        check(SingBadgeState.FADE_IN_DURATION_MS == 300L, "fade-in duration matches upstream 300ms");

        final Runnable[] scheduledTask = new Runnable[]{null};
        final long[] scheduledDelay = new long[]{-1L};
        final int[] cancelledCount = new int[]{0};
        SingBadgeState.setTimerSchedulerForTests((delayMs, task) -> {
            scheduledDelay[0] = delayMs;
            scheduledTask[0] = task;
            return () -> {
                cancelledCount[0]++;
                if (scheduledTask[0] == task) {
                    scheduledTask[0] = null;
                }
            };
        });
        try {
            SingBadgeState.resetImmediate();
            // 1. Sing ON -> FADE_OUT, seek while Sing ON does NOT prematurely restore
            SingBadgeState.onSingModeChanged(true);
            check(SingBadgeState.INSTANCE.isSingEnabled(), "Sing enabled flag set");
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "badge suppressed while Sing ON");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_OUT, "transition is FADE_OUT");
            SingBadgeState.onPlaybackSeekOrSkip();
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "seek while Sing ON keeps badge suppressed");

            // 2. Sing OFF -> stays suppressed for 3500ms (HOLD_HIDDEN) while Apple Music shows "Sing Off"
            SingBadgeState.onSingModeChanged(false);
            check(!SingBadgeState.INSTANCE.isSingEnabled(), "Sing enabled flag cleared on OFF");
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "badge stays hidden during 3.5s cooldown");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.HOLD_HIDDEN, "transition is HOLD_HIDDEN");
            check(scheduledDelay[0] == 3500L && scheduledTask[0] != null, "3500ms cooldown timer scheduled");

            // 3. Cooldown elapses -> smoothly transitions to FADE_IN
            Runnable pending = scheduledTask[0];
            scheduledTask[0] = null;
            pending.run();
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "badge restored after 3.5s cooldown");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_IN, "transition is FADE_IN");

            // 4. Sing ON -> OFF -> Seek/Skip during cooldown immediately cancels timer & restores
            SingBadgeState.onSingModeChanged(true);
            SingBadgeState.onSingModeChanged(false);
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive() && scheduledTask[0] != null,
                "cooldown armed before seek/skip");
            int cancelsBefore = cancelledCount[0];
            SingBadgeState.onPlaybackSeekOrSkip();
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "seek/skip during cooldown restores badge immediately");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.RESTORE_IMMEDIATE,
                "seek/skip uses RESTORE_IMMEDIATE");
            check(cancelledCount[0] == cancelsBefore + 1 && scheduledTask[0] == null,
                "seek/skip cancels pending 3.5s cooldown timer");

            // 5. Sing ON -> OFF -> ON before 3.5s cancels timer & stays smoothly suppressed
            SingBadgeState.onSingModeChanged(true);
            SingBadgeState.onSingModeChanged(false);
            int cancelsBeforeReenable = cancelledCount[0];
            SingBadgeState.onSingModeChanged(true);
            check(SingBadgeState.INSTANCE.isSingEnabled() && SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(),
                "re-enabling during cooldown keeps Sing & avoidance active");
            check(cancelledCount[0] == cancelsBeforeReenable + 1 && scheduledTask[0] == null,
                "re-enabling cancels pending 3.5s cooldown timer");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_OUT,
                "re-enabling emits FADE_OUT");

            Object glow = new Object();
            SingBadgeState.INSTANCE.nativeGlow(glow, true);
            SingBadgeState.onSingModeChanged(false);
            Runnable stale = scheduledTask[0];
            SingBadgeState.onPlaybackSeekOrSkip();
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "seeking cannot overlay a visible native exit");
            stale.run();
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "native exit longer than 3.5s keeps the quality slot clear");
            SingBadgeState.INSTANCE.nativeGlow(glow, false);
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "native exit returns the slot on actual end");
            // A hidden window drops the slot token. The same view can be
            // shown again before the native exit animation has completed.
            SingBadgeState.INSTANCE.nativeGlow(glow, true);
            long restoredSeq = SingBadgeState.INSTANCE.getTransitionSeq();
            check(!SingBadgeState.INSTANCE.isSingEnabled() && SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive()
                    && SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.HOLD_HIDDEN,
                    "return during exit reclaims the quality slot without enabling Sing");
            Object otherGlow = new Object();
            SingBadgeState.INSTANCE.nativeGlow(glow, true);
            SingBadgeState.INSTANCE.nativeGlow(otherGlow, true);
            SingBadgeState.INSTANCE.nativeGlow(glow, false);
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive()
                    && SingBadgeState.INSTANCE.getTransitionSeq() == restoredSeq,
                    "duplicate callbacks and another window keep the returned glow stable");
            SingBadgeState.INSTANCE.nativeGlow(otherGlow, false);
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive()
                    && SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_IN,
                    "last visible exit releases the slot after return");
            SingBadgeState.onSingModeChanged(true);
            SingBadgeState.onSingModeChanged(false);
            stale.run();
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "earlier cooldown cannot end a newer exit");
            SingBadgeState.INSTANCE.nativeGlow(glow, true);
            SingBadgeState.INSTANCE.nativeGlow(glow, false);
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive() && scheduledTask[0] == null,
                    "short or disabled animation ends without a blank 3.5s wait");

            // 6. iOS 17.7 takeover mode: 250ms exit handoff instead of 3500ms Sing-Off wait
            SingBadgeState.setIosTakeoverActive(true);
            SingBadgeState.onSingModeChanged(true);
            check(SingBadgeState.isIosTakeoverActive() && SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(),
                    "iOS takeover keeps avoidance active on ON");
            SingBadgeState.onSingModeChanged(false);
            long exitSeq = SingBadgeState.INSTANCE.getTransitionSeq();
            check(scheduledDelay[0] == SingBadgeState.IOS_EXIT_DURATION_MS && scheduledTask[0] != null,
                    "iOS takeover schedules 250ms exit timer instead of 3500ms");
            SingBadgeState.completeExit(exitSeq - 1);
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "stale completeExit ignored");
            SingBadgeState.completeExit(exitSeq);
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive()
                    && SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_IN
                    && scheduledTask[0] == null,
                    "completeExit settles to FADE_IN immediately and cancels fallback timer");

            // 7. iOS 17.7 SingBadgeTransitionStateMachine exact timing & shared multi-slot session
            var sm = new com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine();
            Object lyricsSlot = new Object();
            Object playerSlot = new Object();
            var y0 = sm.sync(lyricsSlot, true, true, false, true, true, 1000L, true);
            check(y0.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.YIELDING
                    && !y0.visible() && y0.animating(), "yields invisibly while quality badge fades out");
            var yMid = sm.sync(lyricsSlot, true, true, false, true, true, 1200L, true);
            check(yMid.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.YIELDING
                    && !yMid.visible(), "remains yielding before 250ms");
            var s0 = sm.sync(lyricsSlot, true, true, false, true, false, 1250L, true);
            check(s0.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.SWEEPING
                    && s0.visible() && s0.animating() && s0.rootAlpha() == 0f && s0.sweepProgress() == 0f
                    && s0.sweepAlpha() == 1f && s0.shadowOpacity() == 0.6f, "starts sweeping at t=0 after yield");
            var sMid = sm.sync(lyricsSlot, true, true, false, true, false, 2750L, true);
            check(sMid.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.SWEEPING
                    && sMid.rootAlpha() > 0.99f && Math.abs(sMid.sweepProgress() - 0.5f) < 1e-4f
                    && sMid.sweepAlpha() == 1f && sMid.shadowOpacity() == 0.6f, "exact 1.5s sweep midpoint");
            var dMid = sm.sync(lyricsSlot, true, true, false, true, false, 5250L, true);
            check(dMid.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.DECAYING
                    && dMid.sweepProgress() == 1f && Math.abs(dMid.sweepAlpha() - 0.5f) < 1e-4f
                    && Math.abs(dMid.shadowOpacity() - 0.3f) < 1e-4f, "exact 4.0s decay midpoint");
            var steady = sm.sync(lyricsSlot, true, true, false, true, false, 6250L, true);
            check(steady.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.STEADY
                    && steady.visible() && !steady.animating() && steady.rootAlpha() == 1f
                    && steady.sweepAlpha() == 0f && steady.shadowOpacity() == 0f, "settles seamlessly into STEADY at 5s");
            var hiddenLyrics = sm.sync(lyricsSlot, true, true, false, false, false, 6500L, true);
            check(!hiddenLyrics.visible() && !hiddenLyrics.animating(), "hidden lyrics slot pauses callbacks");
            var coverSteady = sm.sync(playerSlot, true, true, false, true, false, 6600L, true);
            check(coverSteady.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.STEADY
                    && coverSteady.visible() && !coverSteady.animating(), "cover player inherits STEADY without sweep replay");
            var ex0 = sm.sync(playerSlot, false, true, false, true, false, 7000L, true);
            check(ex0.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.EXITING
                    && ex0.visible() && ex0.animating() && !ex0.exitCompleted(), "starts 250ms exit");
            // Hidden lyrics slot syncing during cover player's active exit must NOT abort cover player's exit.
            var hiddenDuringExit = sm.sync(lyricsSlot, false, true, false, false, false, 7100L, true);
            check(!hiddenDuringExit.visible() && !hiddenDuringExit.exitCompleted(), "hidden sibling does not abort exit");
            var exMid = sm.sync(playerSlot, false, true, false, true, false, 7125L, true);
            check(exMid.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.EXITING
                    && Math.abs(exMid.rootAlpha() - 0.5f) < 1e-4f && exMid.rootScale() < 0.96f
                    && exMid.rootScale() > 0.9f, "exact 125ms shrink+fade midpoint");
            var exEnd = sm.sync(playerSlot, false, true, false, true, false, 7250L, true);
            check(exEnd.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.IDLE
                    && !exEnd.visible() && !exEnd.animating() && exEnd.exitCompleted(), "completes exit at 250ms");
            // Detached OFF -> ON cycle with a newer session sequence must start a fresh opening sweep.
            var sess1 = sm.sync(lyricsSlot, 10L, true, true, false, true, false, 8000L, true);
            check(sess1.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.SWEEPING,
                    "session 10 enters SWEEPING");
            var sess1Steady = sm.sync(lyricsSlot, 10L, true, true, false, true, false, 13000L, true);
            check(sess1Steady.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.STEADY,
                    "session 10 reaches STEADY");
            sm.detachSlot(lyricsSlot);
            sm.detachSlot(playerSlot);
            var sess2 = sm.sync(playerSlot, 12L, true, true, false, true, false, 13500L, true);
            check(sess2.phase() == com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine.Phase.SWEEPING
                    && sess2.visible() && sess2.animating(),
                    "detached OFF->ON new session 12 restarts opening sweep");
        } finally {
            SingBadgeState.setIosTakeoverActive(false);
            SingBadgeState.setTimerSchedulerForTests(null);
            SingBadgeState.resetImmediate();
        }

        check(!SingBadgeState.getHasActiveBadgeBinder(), "no active badge binder initially");
        Object fakeView = new Object();
        try (AutoCloseable own = SingBadgeState.registerBadgeBinder()) {
            check(SingBadgeState.getHasActiveBadgeBinder(), "badge binder ownership registered");
            SingBadgeState.markManagedView(fakeView);
            check(SingBadgeState.isManagedView(fakeView), "managed view marked");
            SingBadgeState.unmarkManagedView(fakeView);
            check(!SingBadgeState.isManagedView(fakeView), "managed view unmarked");
        }
        check(!SingBadgeState.getHasActiveBadgeBinder(), "badge binder ownership released cleanly");
    }

    private static void testModelCatalogUiMetadata() {
        SingCatalogSnapshot cat = SingModelCatalog.builtInCatalog();
        SingModelEntry mdx = cat.findModel("uvr_mdxnet_1");
        SingModelEntry vr = cat.findModel("vr_3b_44100");
        SingModelEntry vinet = cat.findModel("apple_sing");
        check(mdx != null && mdx.isDefaultModel(), "uvr_mdxnet_1 marked as default recommended model");
        check("MDX-NET".equals(mdx.getFamilyName()) && "vocal".equals(mdx.getTargetStemKey()),
            "uvr_mdxnet_1 family & stem metadata");
        check(vr != null && "VR 3-Band".equals(vr.getFamilyName()), "vr_3b_44100 family metadata");
        check(vinet != null && vinet.isViNNetModel() && "Vi-NNet".equals(vinet.getFamilyName()),
            "apple_sing Vi-NNet family metadata");
        SingModelVersion fp16Onnx = cat.findVersion("uvr_mdxnet_1", "UVR_MDXNET_1_9703_fp16.onnx");
        SingModelVersion qdqOnnx = cat.findVersion("uvr_mdxnet_1", "UVR_MDXNET_1_9703_qdq16.onnx");
        SingModelVersion fp16Mnn = cat.findVersion("uvr_mdxnet_1", "UVR_MDXNET_1_9703_fp16.mnn");
        SingModelVersion vinetVer = cat.findVersion("apple_sing", "vi_nnet_fp32.vinet");
        check(fp16Onnx != null && "onnx".equals(fp16Onnx.getEngineKey()) && "ONNX FP16".equals(fp16Onnx.getShortDisplayTitle()),
            "ONNX FP16 version display metadata");
        check(qdqOnnx != null && "ONNX INT16 QDQ".equals(qdqOnnx.getShortDisplayTitle()),
            "ONNX QDQ16 version display metadata");
        check(fp16Mnn != null && "mnn".equals(fp16Mnn.getEngineKey()) && "MNN".equals(fp16Mnn.getEngineBadge()),
            "MNN FP16 version display metadata");
        check(vinetVer != null && "native".equals(vinetVer.getEngineKey()) && "Native".equals(vinetVer.getEngineBadge()),
            "Vi-NNet Native version display metadata");
    }

    static final class FakeAutoMixEqProcessor implements FakeExoAudioProcessor {
        @Override public FakeAudioFormat configure(FakeAudioFormat inputAudioFormat) { return inputAudioFormat; }
        @Override public boolean isActive() { return true; }
        @Override public void queueInput(ByteBuffer inputBuffer) {}
        @Override public void queueEndOfStream() {}
        @Override public ByteBuffer getOutput() { return ByteBuffer.allocate(0); }
        @Override public boolean isEnded() { return false; }
        @Override public void flush() {}
        @Override public void reset() {}
        @Override public String toString() { return "AM++ AutoMix EQ"; }
    }

    static final class FakeOtherAudioProcessor implements FakeExoAudioProcessor {
        @Override public FakeAudioFormat configure(FakeAudioFormat inputAudioFormat) { return inputAudioFormat; }
        @Override public boolean isActive() { return true; }
        @Override public void queueInput(ByteBuffer inputBuffer) {}
        @Override public void queueEndOfStream() {}
        @Override public ByteBuffer getOutput() { return ByteBuffer.allocate(0); }
        @Override public boolean isEnded() { return false; }
        @Override public void flush() {}
        @Override public void reset() {}
    }

    private static void testAutoMixProcessorOrdering() {
        SingAudioProcessor core = new SingAudioProcessor();
        SingProxyAudioProcessor holder1 = new SingProxyAudioProcessor(
            core, FakeExoAudioProcessor.class, FakeAudioFormat.class, () -> false
        );
        FakeExoAudioProcessor proxy1 = (FakeExoAudioProcessor) holder1.getProxyInstance();
        FakeAutoMixEqProcessor autoMixEq = new FakeAutoMixEqProcessor();
        FakeOtherAudioProcessor other = new FakeOtherAudioProcessor();

        var type = FakeExoAudioProcessor.class;
        Object[] ordered = SingPipelineHooks.withProcessor(type, new Object[]{other, autoMixEq}, proxy1);
        check(Arrays.equals(ordered, new Object[]{other, proxy1, autoMixEq}), "keep AutoMix last");
        check(Arrays.equals(ordered, SingPipelineHooks.withProcessor(type, ordered, proxy1)), "no duplicate");
        check(Arrays.equals(ordered, SingPipelineHooks.withProcessor(type, new Object[]{other, autoMixEq, proxy1}, proxy1)),
            "move misplaced proxy");
        holder1.detach();
        check(!proxy1.isActive(), "detached proxy inactive");
        var holder2 = new SingProxyAudioProcessor(core, type, FakeAudioFormat.class, () -> false);
        var replaced = SingPipelineHooks.withProcessor(type, ordered, holder2.getProxyInstance());
        check(Arrays.equals(replaced, new Object[]{other, holder2.getProxyInstance(), autoMixEq}), "replace retired proxy");
    }

    private static void testMultiDeckOwnerIsolation() {
        SingAudioProcessor proc = new SingAudioProcessor();
        Object deckA = new Object();
        Object deckB = new Object();

        check(proc.tryAcquireStreamOwner(deckA, 1000L), "deck A acquires initial stream ownership");
        check(proc.activeOwner() == deckA, "deck A recorded as active owner");
        check(proc.isCurrentOwner(deckA) && !proc.isCurrentOwner(deckB), "ownership distinguishes deck A vs deck B");

        // Deck B reset/flush mid-song (AutoMix invalidateNext/preload) must NEVER wipe Deck A!
        check(!proc.resetForOwner(deckB), "deck B resetForOwner rejected while deck A active");
        check(proc.activeOwner() == deckA, "deck B resetForOwner preserves deck A ownership");

        // Concurrent deck B feed within 450ms handoff window must passthrough rather than interleave
        check(!proc.tryAcquireStreamOwner(deckB, 1050L), "concurrent deck B rejected within handoff idle window");
        check(proc.activeOwner() == deckA, "failed handoff leaves deck A intact");

        // Handoff succeeds once Deck A has been idle >= 450ms
        check(proc.tryAcquireStreamOwner(deckB, 1500L), "deck B acquires ownership after idle handoff timeout");
        check(proc.activeOwner() == deckB, "deck B becomes active owner after handoff");

        // Explicit reset from active owner clears ownership so Deck A can immediately reclaim
        check(proc.resetForOwner(deckB) && proc.activeOwner() == null,
            "resetForOwner succeeds for active owner and clears activeOwner");
        check(proc.tryAcquireStreamOwner(deckA, 1510L), "deck A re-acquires immediately after explicit reset");
    }

    private static void testMnnPrecisionFlagResolution() {
        SingCatalogSnapshot cat = SingModelCatalog.builtInCatalog();
        SingModelEntry mdx = cat.findModel("uvr_mdxnet_1");
        SingModelVersion fp16Mnn = cat.findVersion("uvr_mdxnet_1", "UVR_MDXNET_1_9703_fp16.mnn");
        SingModelVersion fp32Mnn = cat.findVersion("uvr_mdxnet_1", "UVR_MDXNET_1_9703_fp32.mnn");
        check(mdx != null && fp16Mnn != null && fp32Mnn != null, "MNN catalog entries resolved");

        SingModelSpec fp16Spec = mdx.toModelSpec(fp16Mnn);
        SingModelSpec fp32Spec = mdx.toModelSpec(fp32Mnn);

        check(!MnnInferenceBackend.resolveNativeIsFp32(true, fp16Spec, fp16Mnn.getFileName()),
            "MNN FP16 with lowPrecision=true resolves isFp32=false (Precision_Low)");
        check(MnnInferenceBackend.resolveNativeIsFp32(false, fp16Spec, fp16Mnn.getFileName()),
            "MNN FP16 with lowPrecision=false resolves isFp32=true (Precision_Normal)");
        check(MnnInferenceBackend.resolveNativeIsFp32(true, fp32Spec, fp32Mnn.getFileName()),
            "MNN FP32 resolves isFp32=true even when lowPrecision=true");
    }

    private static void testConfigureAndCreateAudioProcessorsHooks() throws Throwable {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("com.google.android.exoplayer2.Format",
            "package com.google.android.exoplayer2;\npublic final class Format {}\n");
        sources.put("com.google.android.exoplayer2.audio.AudioProcessor",
            "package com.google.android.exoplayer2.audio;\n"
          + "import java.nio.ByteBuffer;\n"
          + "public interface AudioProcessor {\n"
          + "  final class AudioFormat {\n"
          + "    public static final AudioFormat NOT_SET = new AudioFormat(-1, -1, -1);\n"
          + "    public final int sampleRate;\n"
          + "    public final int channelCount;\n"
          + "    public final int encoding;\n"
          + "    public final int bytesPerFrame;\n"
          + "    public AudioFormat(int sr, int ch, int enc) {\n"
          + "      this.sampleRate = sr;\n"
          + "      this.channelCount = ch;\n"
          + "      this.encoding = enc;\n"
          + "      this.bytesPerFrame = Math.max(1, ch) * 4;\n"
          + "    }\n"
          + "  }\n"
          + "  AudioFormat configure(AudioFormat inputAudioFormat);\n"
          + "  boolean isActive();\n"
          + "  void queueInput(ByteBuffer inputBuffer);\n"
          + "  void queueEndOfStream();\n"
          + "  ByteBuffer getOutput();\n"
          + "  boolean isEnded();\n"
          + "  void flush();\n"
          + "  void reset();\n"
          + "}\n");
        sources.put("com.google.android.exoplayer2.audio.DefaultAudioSink",
            "package com.google.android.exoplayer2.audio;\n"
          + "import java.nio.ByteBuffer;\n"
          + "public class DefaultAudioSink {\n"
          + "  public static final class Configuration {\n"
          + "    public AudioProcessor[] availableAudioProcessors = new AudioProcessor[0];\n"
          + "    public int inputSampleRate = 48000;\n"
          + "    public int outputSampleRate = 48000;\n"
          + "    public int outputChannelConfig = 12;\n"
          + "    public int outputEncoding = 4;\n"
          + "    public int outputPcmFrameSize = 8;\n"
          + "    public int inputPcmFrameSize = 8;\n"
          + "    public int outputMode = 0;\n"
          + "    public boolean isInputPcm = true, processingEnabled = true, canApplyPlaybackParameters;\n"
          + "    public int bufferSize = 4096;\n"
          + "    public Configuration() {}\n"
          + "    public Configuration(boolean pcm,int inBytes,int inRate,int outBytes,int outRate,int mask,int encoding,int size,boolean enabled,boolean params,AudioProcessor[] chain) {\n"
          + "      isInputPcm=pcm; inputPcmFrameSize=inBytes; inputSampleRate=inRate; outputPcmFrameSize=outBytes; outputSampleRate=outRate; outputChannelConfig=mask; outputEncoding=encoding; bufferSize=size; processingEnabled=enabled; canApplyPlaybackParameters=params; availableAudioProcessors=chain; }\n"
          + "  }\n"
          + "  public boolean playing = true;\n"
          + "  public void flush() {}\n"
          + "  public AudioProcessor[] toIntPcmAvailableAudioProcessors;\n"
          + "  public AudioProcessor[] toFloatPcmAvailableAudioProcessors = new AudioProcessor[0];\n"
          + "  public AudioProcessor[] activeAudioProcessors = new AudioProcessor[0];\n"
          + "  public ByteBuffer[] outputBuffers = new ByteBuffer[0];\n"
          + "  public ByteBuffer inputBuffer, outputBuffer;\n"
          + "  public int drainingAudioProcessorIndex = -1;\n"
          + "  public Configuration configuration;\n"
          + "  public Configuration pendingConfiguration;\n"
          + "  public DefaultAudioSink(AudioProcessor... initial) {\n"
          + "    this.toIntPcmAvailableAudioProcessors = initial;\n"
          + "  }\n"
          + "  public void configure(int enc, int ch, int sr, int bufSize, int[] chMap, int trimStart, int trimEnd) {}\n"
          + "  public void configure(com.google.android.exoplayer2.Format fmt, int bufSize, int[] chMap) {}\n"
          + "  public void setupAudioProcessors() {}\n"
          + "  public void flushAudioProcessors() {}\n"
          + "  public boolean handleBuffer(ByteBuffer buf, long ptsUs) { return true; }\n"
          + "}\n");
        sources.put("com.apple.android.music.playback.controller.LocalMediaPlayerController", """
            package com.apple.android.music.playback.controller;
            public class LocalMediaPlayerController {
                public long position = 10000, target = -1;
                public long getCurrentPosition() { return position; }
                public void seekToPosition(long ms) { target = ms; }
            }
            """);
        sources.put("com.apple.android.music.playback.renderer.SVAudioRendererV2",
            "package com.apple.android.music.playback.renderer;\n"
          + "import com.google.android.exoplayer2.audio.AudioProcessor;\n"
          + "import com.google.android.exoplayer2.audio.DefaultAudioSink;\n"
          + "public class SVAudioRendererV2 {\n"
          + """
              public final DefaultAudioSink audioSink;
              public android.os.Handler handler = new android.os.Handler(android.os.Looper.myLooper());
              public boolean inputStreamReceivedEOS, reconfigurationInProgress;
              public int outputs, inputs, mode;
              public int firstSample = Integer.MIN_VALUE;
              private boolean consumeDecoderOutputBuffers() {
                  outputs++;
                  if (mode != 0) return mode == 1;
                  AudioProcessor sing = audioSink.activeAudioProcessors[0];
                  sing.queueInput(java.nio.ByteBuffer.allocateDirect(512 * 4));
                  java.nio.ByteBuffer result = sing.getOutput();
                  if (firstSample == Integer.MIN_VALUE && result.hasRemaining())
                      firstSample = result.order(java.nio.ByteOrder.LITTLE_ENDIAN).getShort();
                  return true;
              }
              private void consumeFromInputStream() { inputs++; }
            """
          + "  public SVAudioRendererV2(DefaultAudioSink sink) { this.audioSink = sink; }\n"
          + "  public AudioProcessor[] createAudioProcessors() { return audioSink.toIntPcmAvailableAudioProcessors; }\n"
          + "  public void onPositionReset(long positionUs, boolean joining) {}\n"
          + "  public void render(long positionUs, long elapsedRealtimeUs) {}\n"
          + "  public long getPositionUs() { return 0L; }\n"
          + "}\n");
        sources.put("dev.amenhancer.module.hook.AutoMixPcmEqualizer",
            "package dev.amenhancer.module.hook;\n"
          + "import com.google.android.exoplayer2.audio.AudioProcessor;\n"
          + "import java.nio.ByteBuffer;\n"
          + "public final class AutoMixPcmEqualizer implements AudioProcessor {\n"
          + "  @Override public AudioFormat configure(AudioFormat f) { return f; }\n"
          + "  @Override public boolean isActive() { return false; }\n"
          + "  @Override public void queueInput(ByteBuffer b) {}\n"
          + "  @Override public void queueEndOfStream() {}\n"
          + "  @Override public ByteBuffer getOutput() { return ByteBuffer.allocate(0); }\n"
          + "  @Override public boolean isEnded() { return false; }\n"
          + "  @Override public void flush() {}\n"
          + "  @Override public void reset() {}\n"
          + "  @Override public String toString() { return \"AM++ AutoMix EQ\"; }\n"
          + "}\n");

        Map<String, byte[]> compiled = compileInMemory(sources);
        Map<String, Class<?>> loadedClasses = new HashMap<>();
        ClassLoader testLoader = new ClassLoader(SingChecks.class.getClassLoader()) {
            @Override protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                Class<?> existing = loadedClasses.get(name);
                if (existing != null) {
                    if (resolve) resolveClass(existing);
                    return existing;
                }
                byte[] bytes = compiled.get(name);
                if (bytes != null) {
                    Class<?> cls = defineClass(name, bytes, 0, bytes.length);
                    loadedClasses.put(name, cls);
                    if (resolve) resolveClass(cls);
                    return cls;
                }
                if (name.startsWith("com.apple.android.music.") || name.startsWith("com.google.android.exoplayer2.")
                        || name.startsWith("q8.")) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };

        Class<?> rendererCls = testLoader.loadClass("com.apple.android.music.playback.renderer.SVAudioRendererV2");
        Class<?> sinkCls = testLoader.loadClass("com.google.android.exoplayer2.audio.DefaultAudioSink");
        Class<?> cfgCls = testLoader.loadClass("com.google.android.exoplayer2.audio.DefaultAudioSink$Configuration");
        Class<?> apCls = testLoader.loadClass("com.google.android.exoplayer2.audio.AudioProcessor");
        Class<?> eqCls = testLoader.loadClass("dev.amenhancer.module.hook.AutoMixPcmEqualizer");

        List<String> modifyTargets = new ArrayList<>();
        Map<Executable, PluginObserver> observers = new LinkedHashMap<>();
        TestPluginHooks recordingHooks = new TestPluginHooks() {
            @Override public PluginRegistration observe(Executable target, PluginObserver callback) {
                observers.put(target, callback);
                return () -> observers.remove(target);
            }
            @Override public PluginRegistration observe(Executable target, int priority, PluginObserver callback) {
                observers.put(target, callback);
                return () -> observers.remove(target);
            }
            @Override public PluginRegistration hook(Executable target, boolean exclusive, PluginHook callback) {
                modifyTargets.add(target.toString());
                return () -> {};
            }
            @Override public PluginRegistration hook(Executable target, int priority, boolean exclusive, PluginHook callback) {
                modifyTargets.add(target.toString());
                return () -> {};
            }
            @Override public PluginRegistration intercept(Executable target, int priority, boolean exclusive, PluginInterceptor callback) {
                modifyTargets.add(target.toString());
                return () -> {};
            }
        };

        File tmpDir = Files.createTempDirectory("sing-hooks-test").toFile();
        try {
            PluginContext fakeContext = (PluginContext) Proxy.newProxyInstance(
                SingChecks.class.getClassLoader(),
                new Class<?>[]{PluginContext.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPluginId": return "com.excent.audioenhancer";
                        case "getHostPackageName": return "com.apple.android.music";
                        case "getHostVersionCode": return 1631L;
                        case "getHostClassLoader": return testLoader;
                        case "getHooks": return recordingHooks;
                        case "getDataDirectory":
                        case "getCacheDirectory": return tmpDir;
                        case "getApplication":
                        case "log": return null;
                        default:
                            Class<?> rt = method.getReturnType();
                            if (rt == boolean.class) return Boolean.FALSE;
                            if (rt == long.class) return 0L;
                            if (rt == int.class) return 0;
                            return null;
                    }
                }
            );
            SingAudioProcessor proc = new SingAudioProcessor();
            proc.setEnabled(true);
            HostResolver resolver = new HostResolver(testLoader, Collections.emptyList(), tmpDir, 1631L);
            SingPipelineHooks hooks = new SingPipelineHooks(
                fakeContext, resolver, proc,
                t -> kotlin.Unit.INSTANCE,
                e -> true,
                lvl -> kotlin.Unit.INSTANCE,
                v -> kotlin.Unit.INSTANCE,
                () -> true,
                SingConfig::defaults
            );
            hooks.install();
            try {
                boolean hasCreateObserve = observers.keySet().stream()
                    .anyMatch(e -> e instanceof Method && e.getName().equals("createAudioProcessors"));
                boolean hasCreateModify = modifyTargets.stream()
                    .anyMatch(s -> s.contains("createAudioProcessors"));
                check(!hasCreateObserve && !hasCreateModify, "leave AutoMix renderer hooks untouched");
                check(observers.keySet().stream().noneMatch(e -> e.getName().equals("configure")),
                    "no modifications during pending track configuration");

                // Simulate AutoMix having placed AutoMixPcmEqualizer at tail of toInt, toFloat, and Configuration
                Object eq = eqCls.getConstructor().newInstance();
                Object initArr = Array.newInstance(apCls, 1);
                Array.set(initArr, 0, eq);
                Object floatArr = Array.newInstance(apCls, 1);
                Array.set(floatArr, 0, eq);
                Object cfgArrInit = Array.newInstance(apCls, 1);
                Array.set(cfgArrInit, 0, eq);

                Object sink = sinkCls.getConstructor(initArr.getClass()).newInstance(initArr);
                sinkCls.getField("toFloatPcmAvailableAudioProcessors").set(sink, floatArr);
                Object cfg = cfgCls.getConstructor().newInstance();
                cfgCls.getField("availableAudioProcessors").set(cfg, cfgArrInit);
                sinkCls.getField("configuration").set(sink, cfg);
                Method setup = sinkCls.getMethod("setupAudioProcessors");
                Method handle = sinkCls.getMethod("handleBuffer", ByteBuffer.class, long.class);
                var setupCall = new PluginObservation(setup, sink, new Object[0], null, null);
                var feed = new PluginObservation(handle, sink, new Object[]{ByteBuffer.allocate(4), 0L}, null, null);
                Object pending = cfgCls.getConstructor().newInstance();
                cfgCls.getField("outputSampleRate").setInt(pending, 96000);
                sinkCls.getField("pendingConfiguration").set(sink, pending);
                sinkCls.getField("activeAudioProcessors").set(sink, initArr);
                ByteBuffer outstanding = ByteBuffer.allocate(16);
                sinkCls.getField("outputBuffers").set(sink, new ByteBuffer[]{outstanding});
                proc.setEnabled(false);
                observers.get(setup).after(setupCall);
                check(sinkCls.getField("activeAudioProcessors").get(sink) == initArr, "even pre-mount never replaces an outstanding processor buffer");
                proc.setEnabled(true);
                observers.get(handle).before(feed);
                check(sinkCls.getField("activeAudioProcessors").get(sink) == initArr, "wait for outstanding writes");
                outstanding.position(outstanding.limit());
                observers.get(handle).before(feed);
                Object[] mounted = (Object[]) sinkCls.getField("activeAudioProcessors").get(sink);
                check(mounted.length == 2 && mounted[1] == eq, "proxy mounted before AutoMix");
                check(mounted[0].toString().contains("sr=48000"), "pending rate ignored until commit");
                ByteBuffer[] outputs = (ByteBuffer[]) sinkCls.getField("outputBuffers").get(sink);
                check(!outputs[0].hasRemaining() && outputs[1] == outstanding, "output association preserved");
                check(sinkCls.getField("toIntPcmAvailableAudioProcessors").get(sink) == initArr &&
                      sinkCls.getField("toFloatPcmAvailableAudioProcessors").get(sink) == floatArr &&
                      cfgCls.getField("availableAudioProcessors").get(cfg) == cfgArrInit,
                      "host processor arrays unchanged");
                observers.get(handle).before(feed);
                check(sinkCls.getField("activeAudioProcessors").get(sink) == mounted, "mount only once");
                check(proc.tryAcquireStreamOwner(mounted[0], 1000L), "first deck owns stream");
                Object other = sinkCls.getConstructor(initArr.getClass()).newInstance(initArr);
                sinkCls.getField("configuration").set(other, pending);
                var otherSetup = new PluginObservation(setup, other, new Object[0], null, null);
                observers.get(setup).after(otherSetup);
                Object[] second = (Object[]) sinkCls.getField("activeAudioProcessors").get(other);
                check(second.length == 1 && second[0] != mounted[0], "distinct proxy per sink");
                observers.get(setup).after(otherSetup);
                check(proc.activeOwner() == mounted[0], "preload flush preserves stream owner");
                observers.get(sinkCls.getDeclaredMethod("flush")).after(setupCall);
                check(proc.activeOwner() == null, "abandoned sink cannot keep the shared engine");
                Object direct = cfgCls.getConstructor().newInstance();
                cfgCls.getField("processingEnabled").setBoolean(direct, false);
                sinkCls.getField("configuration").set(sink, direct);
                sinkCls.getField("activeAudioProcessors").set(sink, initArr);
                sinkCls.getField("outputBuffers").set(sink, new ByteBuffer[]{ByteBuffer.allocate(0)});
                cfgCls.getField("isInputPcm").setBoolean(direct, false);
                observers.get(setup).after(setupCall);
                hooks.beginInputCheck();
                observers.get(handle).before(feed);
                check(sinkCls.getField("configuration").get(sink) == direct, "compressed passthrough untouched");
                check(hooks.inputDiagnostic().contains("压缩直通"), "identify compressed stream separately");
                cfgCls.getField("isInputPcm").setBoolean(direct, true);
                cfgCls.getField("outputPcmFrameSize").setInt(direct, 24);
                observers.get(handle).before(feed);
                check(hooks.inputDiagnostic().contains("6 声道") && sinkCls.getField("configuration").get(sink) == direct,
                        "diagnose confirmed multichannel PCM only");
                cfgCls.getField("outputPcmFrameSize").setInt(direct, 8);
                proc.setEnabled(false);
                observers.get(setup).after(setupCall);
                Object replacement = sinkCls.getField("configuration").get(sink);
                Object[] floatChain = (Object[]) sinkCls.getField("activeAudioProcessors").get(sink);
                check(replacement != direct && cfgCls.getField("processingEnabled").getBoolean(replacement)
                      && !cfgCls.getField("processingEnabled").getBoolean(direct),
                      "direct float enters the processing loop with an isolated configuration");
                check(floatChain.length == 1 && floatChain[0] == mounted[0]
                      && sinkCls.getField("pendingConfiguration").get(sink) == pending,
                      "float skips stale integer chain, keeps pending configuration");

                ByteBuffer bits = ByteBuffer.allocateDirect(16).putLong(0x7fc00000ff800000L).putLong(0xabcdef0123456789L).flip();
                ByteBuffer expectedBits = bits.duplicate();
                apCls.getMethod("queueInput", ByteBuffer.class).invoke(floatChain[0], bits);
                check(expectedBits.equals(apCls.getMethod("getOutput").invoke(floatChain[0])),
                        "pre-mounted direct float passes every bit unchanged while mic is off");
                proc.setEnabled(true);
                // On a full AudioTrack, handleBuffer can accept every input while the last
                // processor's output still has a partial nonblocking write in progress.
                for (boolean autoMix : new boolean[]{false, true}) {
                    Object chain = Array.newInstance(apCls, 1);
                    Object tail = autoMix ? eq : Proxy.newProxyInstance(testLoader, new Class[]{apCls},
                            (p, m, a) -> m.getName().equals("toString") ? "FloatResamplingAudioProcessor" : null);
                    Array.set(chain, 0, tail);
                    Object busy = sinkCls.getConstructor(chain.getClass()).newInstance(chain);
                    Object stereo = cfgCls.getConstructor().newInstance();
                    cfgCls.getField("outputSampleRate").setInt(stereo, 44100);
                    sinkCls.getField("configuration").set(busy, stereo);
                    sinkCls.getField("activeAudioProcessors").set(busy, chain);
                    ByteBuffer partial = ByteBuffer.allocateDirect(256).position(64);
                    sinkCls.getField("outputBuffers").set(busy, new ByteBuffer[]{partial});
                    var busyFeed = new PluginObservation(handle, busy, new Object[]{ByteBuffer.allocateDirect(128), 0L}, null, null);
                    sinkCls.getField("outputBuffer").set(busy, partial.duplicate());
                    observers.get(handle).before(busyFeed);
                    check(sinkCls.getField("activeAudioProcessors").get(busy) == chain, "reject unrelated outstanding write");
                    sinkCls.getField("outputBuffer").set(busy, partial);
                    sinkCls.getField("inputBuffer").set(busy, ByteBuffer.allocate(8));
                    observers.get(handle).before(busyFeed);
                    check(sinkCls.getField("activeAudioProcessors").get(busy) == chain, "never splice mid-input");
                    sinkCls.getField("inputBuffer").set(busy, null);
                    sinkCls.getField("drainingAudioProcessorIndex").setInt(busy, 0);
                    observers.get(handle).before(busyFeed);
                    check(sinkCls.getField("activeAudioProcessors").get(busy) == chain, "never splice during drain");
                    sinkCls.getField("drainingAudioProcessorIndex").setInt(busy, -1);
                    sinkCls.getField("pendingConfiguration").set(busy, pending);
                    observers.get(handle).before(busyFeed);
                    check(sinkCls.getField("activeAudioProcessors").get(busy) == chain,
                            "no outstanding buffer transfer to a pending track");
                    sinkCls.getField("pendingConfiguration").set(busy, null);
                    observers.get(handle).before(busyFeed);
                    Object[] live = (Object[]) sinkCls.getField("activeAudioProcessors").get(busy);
                    check(live.length == 2 && live[autoMix ? 1 : 0] == tail,
                            "late Sing activation must not starve behind continuous partial AudioTrack writes");
                    ByteBuffer[] liveOutputs = (ByteBuffer[]) sinkCls.getField("outputBuffers").get(busy);
                    check(liveOutputs[1] == partial && !liveOutputs[0].hasRemaining()
                            && partial.position() == 64 && partial.remaining() == 192,
                            "writeBuffer retries the same tail exactly once, with the original cursor");
                    check(hooks.inputDiagnostic().contains("已接入处理链"), "mount and audio intake are distinct");
                    partial.position(partial.limit());
                    proc.attachBackend(new TestBackend(false));
                    Object sing = live[autoMix ? 0 : 1];
                    long frames = proc.getTotalProcessedFrames();
                    apCls.getMethod("queueInput", ByteBuffer.class).invoke(sing, ByteBuffer.allocateDirect(128));
                    check(proc.getTotalProcessedFrames() == frames + 16, "first fresh stereo block reaches Sing");
                    proc.detachBackend();
                    proc.setEnabled(true);
                }
                testPremountAndBurst(proc, hooks, testLoader, observers, apCls, sinkCls, cfgCls, rendererCls, eq);
            } finally {
                proc.release();
                hooks.close();
            }
            check(observers.isEmpty(), "SingPipelineHooks.close unregisters all recorded observers");
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testPremountAndBurst(SingAudioProcessor proc, SingPipelineHooks hooks,
            ClassLoader loader, Map<Executable, PluginObserver> observers, Class<?> ap, Class<?> sinkType,
            Class<?> cfgType, Class<?> rendererType, Object eq) throws Throwable {
        Method setup = sinkType.getMethod("setupAudioProcessors");
        Method handle = sinkType.getMethod("handleBuffer", ByteBuffer.class, long.class);
        Method render = rendererType.getMethod("render", long.class, long.class);
        Method queue = ap.getMethod("queueInput", ByteBuffer.class);
        Method pop = ap.getMethod("getOutput");
        proc.setEnabled(false);
        proc.attachBackend(new TestBackend(false));
        Object initial = Array.newInstance(ap, 1);
        Array.set(initial, 0, eq);
        Object sink = sinkType.getConstructor(initial.getClass()).newInstance(initial);
        Object cfg = cfgType.getConstructor().newInstance();
        cfgType.getField("outputSampleRate").setInt(cfg, 44100);
        cfgType.getField("outputEncoding").setInt(cfg, 2);
        cfgType.getField("outputPcmFrameSize").setInt(cfg, 4);
        sinkType.getField("playing").setBoolean(sink, false);
        sinkType.getField("configuration").set(sink, cfg);
        sinkType.getField("activeAudioProcessors").set(sink, initial);
        sinkType.getField("outputBuffers").set(sink, new ByteBuffer[]{ByteBuffer.allocate(0)});
        observers.get(setup).after(new PluginObservation(setup, sink, new Object[0], null, null));
        Object[] chain = (Object[]) sinkType.getField("activeAudioProcessors").get(sink);
        check(chain.length == 2 && chain[1] == eq, "pre-mount before AutoMix at setup, mic off and not playing");
        Object sing = chain[0];
        long frames = proc.getTotalProcessedFrames();
        for (boolean enabled : new boolean[]{false, true}) {
            proc.setEnabled(enabled);
            ByteBuffer pcm = ByteBuffer.allocateDirect(8).putLong(0x00fefa1199abcdL).flip();
            ByteBuffer expected = pcm.duplicate();
            queue.invoke(sing, pcm);
            check(expected.equals(pop.invoke(sing)) && proc.activeOwner() == null
                    && proc.getTotalProcessedFrames() == frames, "preload cannot feed model");
        }
        proc.setEnabled(false);
        sinkType.getField("playing").setBoolean(sink, true);
        var feed = new PluginObservation(handle, sink, new Object[]{ByteBuffer.allocateDirect(4), 0L}, null, null);
        observers.get(handle).before(feed);
        ByteBuffer dry = ByteBuffer.allocateDirect(8).putLong(123L).flip();
        ByteBuffer expectedDry = dry.duplicate();
        queue.invoke(sing, dry);
        check(expectedDry.equals(pop.invoke(sing)) && proc.getTotalProcessedFrames() == frames,
                "playing with mic off uses exact bypass");
        // Simulate a long-lived partial write and an input being retried.
        ByteBuffer partial = ByteBuffer.allocateDirect(48).position(8);
        sinkType.getField("outputBuffer").set(sink, partial);
        sinkType.getField("inputBuffer").set(sink, ByteBuffer.allocateDirect(32));
        proc.setEnabled(true);
        hooks.beginInputCheck();
        observers.get(handle).before(feed);
        queue.invoke(sing, ByteBuffer.allocateDirect(64));
        check(sinkType.getField("activeAudioProcessors").get(sink) == chain && partial.position() == 8
                && proc.getTotalProcessedFrames() == frames + 16 && proc.activeOwner() == sing,
                "mic takes first new PCM without waiting for an empty sink or rebuilding");
        check(!((ByteBuffer) pop.invoke(sing)).hasRemaining(), "no dry PCM while priming");
        sinkType.getField("inputBuffer").set(sink, null);
        sinkType.getField("outputBuffer").set(sink, null);

        Class<?> ctrl = loader.loadClass("com.apple.android.music.playback.controller.LocalMediaPlayerController");
        Constructor<?> ctor = ctrl.getConstructor();
        Object controller = ctor.newInstance();
        observers.get(ctor).after(new PluginObservation(ctor, controller, new Object[0], null, null));
        Object renderer = rendererType.getConstructor(sinkType).newInstance(sink);
        var tick = new PluginObservation(render, renderer, new Object[]{0L, 0L}, null, null);
        var driver = observers.get(render);
        check(driver != null, "renderer burst observer installed");
        var capture = android.os.Handler.class.getField("capture");
        var tasks = new ArrayDeque<Runnable>();
        capture.set(null, tasks);
        try {
            for (String flag : List.of("inputStreamReceivedEOS", "reconfigurationInProgress")) {
                rendererType.getField(flag).setBoolean(renderer, true);
                driver.after(tick);
                check(tasks.isEmpty(), "no burst during " + flag);
                rendererType.getField(flag).setBoolean(renderer, false);
            }
            driver.after(tick);
            driver.after(tick);
            check(tasks.size() == 1 && rendererType.getField("outputs").getInt(renderer) == 0,
                    "one deferred startup pump, no blocking inside render");
            tasks.remove().run();
            check(rendererType.getField("outputs").getInt(renderer) == 32 &&
                    rendererType.getField("inputs").getInt(renderer) == 32 && tasks.size() == 1,
                    "burst yields to native decoder after 32 steps");
            check(proc.getTotalProcessedFrames() == frames + 16 + 32 * 512, "burst feeds the owning proxy");
            rendererType.getField("mode").setInt(renderer, 1);
            tasks.remove().run();
            check(tasks.isEmpty() && rendererType.getField("outputs").getInt(renderer) == 33,
                    "backpressure stops retry without busy looping");
            driver.after(tick);
            Runnable stale = tasks.remove();
            hooks.stopFromMic(() -> true);
            stale.run();
            check(rendererType.getField("outputs").getInt(renderer) == 33 && tasks.size() == 1,
                    "mic-off cancels decoding, schedules only the cushion correction");
            ctrl.getField("position").setLong(controller, 10120L);
            tasks.remove().run();
            check(ctrl.getField("target").getLong(controller) == 10120L - ((16400L * 1000 / 44100) - 240),
                    "SFA delay compensation after advancing playback");

            for (int n : new int[]{10584, 10630, 16000}) {
                ctrl.getField("target").setLong(controller, -1L);
                ctrl.getField("position").setLong(controller, 10000L);
                proc.setEnabled(true);
                ByteBuffer input = ByteBuffer.allocateDirect(n * 4);
                for (int i = 0; i < 2; i++) queue.invoke(sing, input);
                check(!input.hasRemaining(), "exact cushion input");
                hooks.stopFromMic(() -> true);
                if (n == 10584) {
                    check(tasks.isEmpty(), "240 ms does not seek");
                } else {
                    check(tasks.size() == 1, "over 240 ms schedules a single correction");
                    tasks.remove().run();
                    check(ctrl.getField("target").getLong(controller) == (n == 10630 ? 9999L : 9700L),
                            "SFA target for small delay or stationary clock");
                }
            }
            for (int cause = 0; cause < 3; cause++) {
                ctrl.getField("target").setLong(controller, -1L);
                proc.setEnabled(true);
                queue.invoke(sing, ByteBuffer.allocateDirect(8192 * 4));
                queue.invoke(sing, ByteBuffer.allocateDirect(8192 * 4));
                boolean sameTrack = cause != 0;
                hooks.stopFromMic(() -> sameTrack);
                Runnable correction = tasks.remove();
                if (cause == 1) proc.setEnabled(true);
                if (cause == 2) {
                    Method seek = ctrl.getMethod("seekToPosition", long.class);
                    observers.get(seek).after(new PluginObservation(seek, controller, new Object[]{55L}, null, null));
                }
                correction.run();
                check(ctrl.getField("target").getLong(controller) == -1L,
                        "track change, reopen or user seek cancels stale correction");
            }
            proc.setEnabled(true);
            queue.invoke(sing, ByteBuffer.allocateDirect(64));
            driver.after(tick);
            Runnable beforeFlush = tasks.remove();
            ap.getMethod("flush").invoke(sing);
            queue.invoke(sing, ByteBuffer.allocateDirect(64));
            beforeFlush.run();
            check(rendererType.getField("outputs").getInt(renderer) == 33, "seek retires old pump even on same sink");
            driver.after(tick);
            Runnable beforePause = tasks.remove();
            sinkType.getField("playing").setBoolean(sink, false);
            beforePause.run();
            check(rendererType.getField("outputs").getInt(renderer) == 33, "pause cancels queued decoder work");
            sinkType.getField("playing").setBoolean(sink, true);

            // A known synthetic vocal stem (0.125) subtracted from silence must
            // produce -4096 on the very first PCM16 sample, never a dry prefix.
            proc.setVocalVolume(0f);
            proc.setAccompanimentVolume(1f);
            ap.getMethod("flush").invoke(sing);
            queue.invoke(sing, ByteBuffer.allocateDirect(64));
            rendererType.getField("mode").setInt(renderer, 0);
            int baseline = rendererType.getField("outputs").getInt(renderer);
            long separated = proc.getSeparatedFrames();
            long deadline = System.nanoTime() + 3_000_000_000L;
            Method normalOutput = rendererType.getDeclaredMethod("consumeDecoderOutputBuffers");
            normalOutput.setAccessible(true);
            while (proc.getSeparatedFrames() == separated && System.nanoTime() < deadline) {
                if (!tasks.isEmpty()) tasks.remove().run();
                else {
                    driver.after(tick);
                    if (tasks.isEmpty() && proc.getBurstEngine() == null) normalOutput.invoke(renderer);
                }
                Thread.sleep(1);
            }
            check(rendererType.getField("outputs").getInt(renderer) - baseline >= 40,
                    "burst covers lookahead and first 4096-frame output block");
            check(proc.getSeparatedFrames() > separated && rendererType.getField("firstSample").getInt(renderer) == -4096,
                    "first emitted PCM comes from inference with the selected vocal gain");
            check(ctrl.getField("target").getLong(controller) == -1L, "mic-on never calls seekToPosition");
            proc.stopForUser();
            while (!tasks.isEmpty()) tasks.remove().run();
            int stopped = rendererType.getField("outputs").getInt(renderer);
            driver.after(tick);
            check(tasks.isEmpty() && rendererType.getField("outputs").getInt(renderer) == stopped,
                    "no decoder work after mic-off");
        } finally {
            capture.set(null, null);
        }
    }

    private static void testTrackedBadgeViewsWeakGc() throws Exception {
        // Issue #4: WeakHashMap<View, TrackedBadgeViews> must NOT strongly pin its View keys/siblings.
        PluginContext ctx = (PluginContext) Proxy.newProxyInstance(
                SingChecks.class.getClassLoader(),
                new Class<?>[]{PluginContext.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getHostPackageName" -> "com.apple.android.music";
                    case "getHostClassLoader" -> SingChecks.class.getClassLoader();
                    default -> null;
                });
        SingAudioProcessor proc = new SingAudioProcessor();
        SingPipelineHooks hooks = new SingPipelineHooks(
                ctx, new HostResolver(ctx), proc,
                active -> kotlin.Unit.INSTANCE,
                enable -> true,
                level -> kotlin.Unit.INSTANCE,
                v -> kotlin.Unit.INSTANCE,
                () -> true,
                () -> SingConfig.Companion.defaults());
        Method track = SingPipelineHooks.class.getDeclaredMethod(
                "trackBadgeViewsByIdentity",
                android.view.View.class, android.view.View.class, android.view.View.class, boolean.class);
        track.setAccessible(true);
        java.lang.reflect.Field mapField = SingPipelineHooks.class.getDeclaredField("trackedBadges");
        mapField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<android.view.View, Object> tracked = (Map<android.view.View, Object>) mapField.get(hooks);
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field fUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        fUnsafe.setAccessible(true);
        Object unsafe = fUnsafe.get(null);
        Method alloc = unsafeClass.getMethod("allocateInstance", Class.class);
        List<java.lang.ref.WeakReference<android.view.View>> refs = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            android.view.View withText = (android.view.View) alloc.invoke(unsafe, android.view.View.class);
            android.view.View noText = (android.view.View) alloc.invoke(unsafe, android.view.View.class);
            android.view.View karaoke = (android.view.View) alloc.invoke(unsafe, android.view.View.class);
            track.invoke(hooks, withText, noText, karaoke, false);
            refs.add(new java.lang.ref.WeakReference<>(withText));
            refs.add(new java.lang.ref.WeakReference<>(noText));
            refs.add(new java.lang.ref.WeakReference<>(karaoke));
        }
        check(tracked.size() == 128, "64 badge pairs initially tracked");
        for (int attempt = 0; attempt < 25; attempt++) {
            System.gc();
            if (tracked.isEmpty() && refs.stream().allMatch(r -> r.get() == null)) break;
            Thread.sleep(20);
        }
        long surviving = refs.stream().filter(r -> r.get() != null).count();
        check(surviving == 0 && tracked.isEmpty(),
                "Issue #4: TrackedBadgeViews must allow full GC reclamation (surviving=" + surviving + ", map=" + tracked.size() + ")");
    }

    private static void testSingStereoTimeoutStopsWithoutInfiniteRetry() {
        // Issue #6: Host timeout on Sing Dolby->Stereo reload clears sing guard and stops Sing cleanly.
        var session = new PlaybackSession();
        session.setConfiguration(true, true, true);
        session.setHostSwitchAvailability(true, null);
        var item = new PlaybackSession.Item(701L, "701", "Atmos Song", "Artist", 1, 0, false);
        var atmos = new PlaybackSession.FormatInfo(Mode.ATMOS, "audio/eac3-joc", "ec+3", 48000, 0, 768000, 6);
        var lossless = new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 44100, 16, 900000, 2);
        var plan = session.planSelection(item, 701L, 1L);
        session.onSelectionCompleted(plan, item, 701L, 1L,
                List.of(Mode.ATMOS, Mode.LOSSLESS),
                Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless),
                PlaybackSession.ControlMode.NATIVE, false, null, atmos, null);
        session.onAudioInputFormatChanged(701L, atmos);

        var singMachine = new com.excent.audioenhancer.sing.model.SingSessionStateMachine();
        singMachine.enable();
        singMachine.runtimeChecked(true);
        int[] reloadCount = {0};
        boolean[] stopped = {false};
        session.addListener(snap -> {
            var action = singMachine.playback(snap.isPlayingDolby(), snap.singStereoOnly, snap.switching, snap.sessionId);
            if (action == com.excent.audioenhancer.sing.model.SingSessionStateMachine.Playback.REQUIRE_STEREO) {
                reloadCount[0]++;
                singMachine.setSwitchingForSing(true);
                try {
                    var accepted = session.requestSingStereoMode(true, null);
                    if (accepted.needsHostReload) singMachine.stereoDispatched(accepted.sessionId);
                }
                finally { singMachine.setSwitchingForSing(false); }
            } else if (action == com.excent.audioenhancer.sing.model.SingSessionStateMachine.Playback.STOP) {
                stopped[0] = true;
                singMachine.setSeparationActive(false);
                session.requestSingStereoMode(false, null);
            }
        });

        var req = session.requestSingStereoMode(true, null);
        check(req.needsHostReload && req.result.snapshot.singStereoOnly, "initial Sing stereo reload issued");
        check(singMachine.acceptStereo(true, true, true, true, req.result.reason, req.sessionId),
                "Sing session accepts initial stereo reload");
        singMachine.setSeparationActive(true);

        // Simulate 15s watchdog timeout: host never confirmed stereo switch!
        check(session.expireHostReload(req), "first timeout expires Sing reload");
        check(!session.snapshot().singStereoOnly && !session.snapshot().switching,
                "Issue #6: expireHostReload clears singStereoOnly on Sing reload timeout");
        check(stopped[0] && !singMachine.getSeparationActive() && reloadCount[0] == 0,
                "Issue #6: timeout auto-stops Sing cleanly with zero infinite retries (reloads=" + reloadCount[0] + ")");

        // Also test preloaded Dolby song arriving while Sing is already active: at most 1 retry, then STOP.
        var item2 = new PlaybackSession.Item(702L, "702", "Atmos Song 2", "Artist", 1, 0, false);
        var plan2 = session.planSelection(item2, 702L, 2L);
        session.onSelectionCompleted(plan2, item2, 702L, 2L,
                List.of(Mode.ATMOS, Mode.LOSSLESS),
                Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless),
                PlaybackSession.ControlMode.NATIVE, false, null, atmos, null);
        stopped[0] = false;
        reloadCount[0] = 0;
        singMachine.setSeparationActive(true);
        session.onPlaybackPositionEvent(702L, item2, 0, false);
        check(reloadCount[0] == 1 && session.snapshot().switching && session.snapshot().singStereoOnly,
                "preloaded Dolby track triggers exactly one automatic stereo switch");
        // Expire that reload; Sing must stop instead of retrying forever.
        var activeSnap = session.snapshot();
        // Trigger 5 consecutive unconfirmed snapshots if anything remained alive: none may retry!
        for (int i = 0; i < 5; i++) {
            var nextAction = singMachine.playback(true, true, false, activeSnap.sessionId);
            check(nextAction != com.excent.audioenhancer.sing.model.SingSessionStateMachine.Playback.REQUIRE_STEREO,
                    "Issue #6: repeated timeout #" + i + " must never re-issue stereo switch");
            if (nextAction == com.excent.audioenhancer.sing.model.SingSessionStateMachine.Playback.STOP) {
                singMachine.setSeparationActive(false);
            }
        }
        // Issue #6 (round 2): Sing timeout on a MANUAL ATMOS track preserves MANUAL ATMOS just like failReload!
        var manualSession = new PlaybackSession();
        manualSession.setConfiguration(true, false, true);
        manualSession.setHostSwitchAvailability(true, null);
        var mPlan = manualSession.planSelection(item, 701L, 1L);
        manualSession.onSelectionCompleted(mPlan, item, 701L, 1L,
                List.of(Mode.ATMOS, Mode.LOSSLESS),
                Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless),
                PlaybackSession.ControlMode.NATIVE, false, null, atmos, null);
        manualSession.onAudioInputFormatChanged(701L, atmos);
        var pinReq = manualSession.requestManualMode(manualSession.snapshot().sessionId, Mode.ATMOS);
        check(pinReq.result.isAccepted() && manualSession.snapshot().manualMode == Mode.ATMOS,
                "manual ATMOS pinned before Sing timeout test");
        var singTimeoutReq = manualSession.requestSingStereoMode(true, null);
        check(singTimeoutReq.needsHostReload && manualSession.snapshot().singStereoOnly,
                "Sing stereo switch started over MANUAL ATMOS");
        check(manualSession.expireHostReload(singTimeoutReq), "Sing stereo switch timed out");
        check(!manualSession.snapshot().singStereoOnly && !manualSession.snapshot().switching
                        && manualSession.snapshot().manualMode == Mode.ATMOS
                        && manualSession.activePolicyOverride().mode == PlaybackSession.ControlMode.MANUAL,
                "Issue #6R2: Sing timeout preserves prior MANUAL ATMOS consistently with explicit failReload");
    }

    private static void testPreloadedNextSongRestoresDolbyAfterSingOff() {
        // Issue #4 (round 2): Preloaded stereo song while Sing ON must be marked stale once Sing turns OFF.
        var session = new PlaybackSession();
        session.setConfiguration(true, true, true);
        session.setHostSwitchAvailability(true, null);
        var atmos = new PlaybackSession.FormatInfo(Mode.ATMOS, "audio/eac3-joc", "ec+3", 48000, 0, 768000, 6);
        var lossless = new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 44100, 16, 900000, 2);
        var song1 = new PlaybackSession.Item(901L, "901", "Song 1", "Artist", 1, 0, false);
        var song2 = new PlaybackSession.Item(902L, "902", "Song 2", "Artist", 1, 0, false);

        var p1 = session.planSelection(song1, 901L, 1L);
        session.onSelectionCompleted(p1, song1, 901L, 1L,
                List.of(Mode.ATMOS, Mode.LOSSLESS), Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless),
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.LOSSLESS, lossless, null);
        session.onAudioInputFormatChanged(901L, lossless);
        session.requestSingStereoMode(true, null);
        check(session.isSingStereoOnly(), "Sing active while song 2 preloads");

        // Song 2 preloads while Sing is ON -> excludes Atmos and selects Lossless.
        var p2 = session.planSelection(song2, 902L, 2L);
        check(!p2.activeSession && p2.excludeAtmos, "preloaded song 2 carries excludeAtmos=true");
        session.onSelectionCompleted(p2, song2, 902L, 2L,
                List.of(Mode.ATMOS, Mode.LOSSLESS), Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless),
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.LOSSLESS, lossless, null);

        // User turns OFF Sing before song 2 starts.
        session.requestSingStereoMode(false, null);
        check(!session.isSingStereoOnly(), "Sing disabled before transition to song 2");

        // Song 2 becomes active: stale policy MUST trigger correction so Atmos is restored!
        session.onPlaybackPositionEvent(902L, song2, 0, false);
        check(session.hasStaleActivePolicy(),
                "Issue #4R2: preloaded stereo song 2 marked stale after Sing disabled");
        var correction = session.requestPolicyCorrection(session.snapshot().sessionId, 902L);
        check(correction != null && correction.needsHostReload,
                "Issue #4R2: policy correction issues host reload for song 2");
        check(session.markReloadSourceReplaced(correction), "mark policy correction source replaced");
        var correctedPlan = session.planSelection(song2, 902L, 3L);
        check(correctedPlan.activeSession && !correctedPlan.excludeAtmos
                        && correctedPlan.decision == PlaybackSession.ControlMode.AUTOMATIC,
                "Issue #4R2: corrected song 2 plan allows Dolby Atmos");

        // Control: if Sing stayed OFF during preload (Atmos already chosen), no stale reload occurs.
        var song3 = new PlaybackSession.Item(903L, "903", "Song 3", "Artist", 1, 0, false);
        var p3 = session.planSelection(song3, 903L, 4L);
        session.onSelectionCompleted(p3, song3, 903L, 4L,
                List.of(Mode.ATMOS, Mode.LOSSLESS), Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless),
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.ATMOS, atmos, null);
        session.onPlaybackPositionEvent(903L, song3, 0, false);
        check(!session.hasStaleActivePolicy(), "control: non-Sing Atmos preload is not marked stale");
    }

    private static void testNativeDolbyBlockedWhileSingActive() {
        // Issue #5 (round 2): Native Dolby Atmos must be unclickable in menu AND rejected by backend while Sing is ON.
        var session = new PlaybackSession();
        session.setConfiguration(true, true, true);
        session.setHostSwitchAvailability(true, null);
        var atmos = new PlaybackSession.FormatInfo(Mode.ATMOS, "audio/eac3-joc", "ec+3", 48000, 0, 768000, 6);
        var lossless = new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 44100, 16, 900000, 2);
        var song = new PlaybackSession.Item(951L, "951", "Sing Song", "Artist", 1, 0, false);
        var p = session.planSelection(song, 951L, 1L);
        session.onSelectionCompleted(p, song, 951L, 1L,
                List.of(Mode.ATMOS, Mode.LOSSLESS), Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless),
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.LOSSLESS, lossless, null);
        session.onAudioInputFormatChanged(951L, lossless);
        session.requestSingStereoMode(true, null);

        // 1. Menu UI marks native Dolby Atmos disabled with "人声分离中" tag (parity with SE Atmos).
        var menuSnap = MenuIntegration.adaptSessionSnapshot(session.snapshot(), true);
        MenuTrackCandidate atmosCand = menuSnap.orderedCandidates.stream()
                .filter(c -> Mode.ATMOS.name().equals(c.id)).findFirst().orElse(null);
        MenuTrackCandidate losslessCand = menuSnap.orderedCandidates.stream()
                .filter(c -> Mode.LOSSLESS.name().equals(c.id)).findFirst().orElse(null);
        check(atmosCand != null && !atmosCand.available && !atmosCand.selected
                        && "人声分离中".equals(atmosCand.badgeTag) && atmosCand.rateOptions.isEmpty(),
                "Issue #5R2: native Atmos candidate disabled in menu while Sing is active");
        check(losslessCand != null && losslessCand.available && losslessCand.selected,
                "stereo candidate remains enabled and selected while Sing is active");

        // 2. Backend rejects manual ATMOS request cleanly with zero reload and unchanged manualMode.
        var req = session.requestManualMode(session.snapshot().sessionId, Mode.ATMOS);
        check(!req.needsHostReload && !req.result.isAccepted()
                        && req.result.status == PlaybackSession.SwitchResult.Status.MODE_UNAVAILABLE
                        && session.snapshot().manualMode == null,
                "Issue #5R2: backend rejects manual native Atmos during Sing with zero reload");
    }

    private static void testDisableMenuDuringSingDoesNotResurrectManualPin() {
        // Issue #8: Disabling interactive menu while Sing holds prior MANUAL ATMOS must permanently cancel pin.
        for (boolean completedBeforeDisable : new boolean[]{true, false}) {
            var session = new PlaybackSession();
            session.setConfiguration(true, false, true);
            session.setHostSwitchAvailability(true, null);
            var item = new PlaybackSession.Item(801L, "801", "Atmos Track", "Artist", 1, 0, false);
            var atmos = new PlaybackSession.FormatInfo(Mode.ATMOS, "audio/eac3-joc", "ec+3", 48000, 0, 768000, 6);
            var lossless = new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 44100, 16, 900000, 2);
            var p0 = session.planSelection(item, 801L, 1L);
            session.onSelectionCompleted(p0, item, 801L, 1L,
                    List.of(Mode.ATMOS, Mode.LOSSLESS),
                    Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless),
                    PlaybackSession.ControlMode.NATIVE, false, null, atmos, null);
            session.onAudioInputFormatChanged(801L, atmos);

            // 1. Manually select Dolby Atmos
            var manualReq = session.requestManualMode(session.snapshot().sessionId, Mode.ATMOS);
            check(manualReq.result.isAccepted() && session.snapshot().manualMode == Mode.ATMOS,
                    "manual ATMOS pinned");

            // 2. Enable Sing (switches to stereo and stashes prior MANUAL ATMOS)
            var singOn = session.requestSingStereoMode(true, null);
            check(singOn.needsHostReload && session.snapshot().singStereoOnly, "Sing enabled and forced stereo");
            if (completedBeforeDisable) {
                check(session.markReloadSourceReplaced(singOn), "mark Sing source replaced before disable");
                var p1 = session.planSelection(item, 801L, 2L);
                session.onSelectionCompleted(p1, item, 801L, 2L,
                        List.of(Mode.ATMOS, Mode.LOSSLESS),
                        Map.of(Mode.ATMOS, atmos, Mode.LOSSLESS, lossless),
                        PlaybackSession.ControlMode.NATIVE, false, null, lossless, null);
                session.onAudioInputFormatChanged(801L, lossless);
            }

            // 3. Disable interactive quality menu
            session.setConfiguration(true, false, false);
            check(session.snapshot().manualMode == null
                            && session.activePolicyOverride().mode == PlaybackSession.ControlMode.NATIVE,
                    "menu disabled -> NATIVE (completedBeforeDisable=" + completedBeforeDisable + ")");

            // 4. Disable Sing -> MUST stay NATIVE, never resurrect cancelled MANUAL ATMOS!
            session.requestSingStereoMode(false, null);
            check(session.snapshot().manualMode == null
                            && session.activePolicyOverride().mode == PlaybackSession.ControlMode.NATIVE,
                    "Issue #8: Sing off keeps NATIVE instead of resurrecting MANUAL ATMOS (completedBeforeDisable="
                            + completedBeforeDisable + ")");
        }
    }

    private static Map<String, byte[]> compileInMemory(Map<String, String> sources) throws Exception {
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        Map<String, byte[]> out = new HashMap<>();
        List<JavaFileObject> units = new ArrayList<>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            units.add(new SimpleJavaFileObject(
                    URI.create("string:///" + e.getKey().replace('.', '/') + ".java"),
                    JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return e.getValue(); }
            });
        }
        try (StandardJavaFileManager std = jc.getStandardFileManager(null, null, null);
             JavaFileManager fm = new ForwardingJavaFileManager<>(std) {
                 @Override public JavaFileObject getJavaFileForOutput(
                         Location loc, String clsName, JavaFileObject.Kind kind, FileObject sibling) {
                     return new SimpleJavaFileObject(
                             URI.create("mem:///" + clsName.replace('.', '/') + ".class"), kind) {
                         @Override public OutputStream openOutputStream() {
                             return new ByteArrayOutputStream() {
                                 @Override public void close() throws IOException { out.put(clsName, toByteArray()); }
                             };
                         }
                     };
                 }
             }) {
            if (!Boolean.TRUE.equals(jc.getTask(null, fm, null, List.of("--release", "21"), null, units).call())) {
                throw new AssertionError("In-memory compilation failed");
            }
        }
        return out;
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }
}

// Like the anonymous listener in Apple Music 1626, this class is absent from getDeclaredClasses().
final class LyricsControl {
    static final float FLOOR = 10f / 156f;
    private static final float HEIGHT = 156f;
    private void setSliderFraction(float f) {}
}

final class LyricsControl$g implements android.view.View.OnTouchListener {
    final LyricsControl control = new LyricsControl();
    public boolean onTouch(android.view.View v, android.view.MotionEvent e) { return true; }
    public boolean onScroll(android.view.MotionEvent a, android.view.MotionEvent b, float dx, float dy) {
        return true;
    }
}

final class LyricsControl$e implements android.view.View.OnTouchListener {
    final LyricsControl control = new LyricsControl();
    public boolean onTouch(android.view.View v, android.view.MotionEvent e) { return true; }
    public boolean onScroll(android.view.MotionEvent a, android.view.MotionEvent b, float dx, float dy) {
        return true;
    }
}
