package com.excent.audioenhancer;

import com.excent.audioenhancer.coordinator.PluginPolicyReducer.SingState;
import com.excent.audioenhancer.sing.model.SingSessionStateMachine;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.*;
import java.net.URI;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.tools.*;

/**
 * Self-contained regression suite for {@link PlaybackSession} and {@link StreamSelection}.
 *
 * <p>Exercises the real production classes against an in-memory 1626-mirrored host harness
 * (compiled on the fly with JDK's JavaCompiler inside a child-first ClassLoader) so it runs
 * on any JDK 17+ without Android runtime stubs throwing {@code Stub!}.
 *
 * <p>Note: all host interactions are simulated in-process; real-device verification is separate.
 */
public final class StreamSelectionChecks {
    private static int checks;

    private static void check(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError("FAILED: " + name);
        }
        checks++;
    }

    public static void main(String[] args) throws Exception {
        testOrderedPublication();
        testConcurrentPublication();
        testPlaybackSessionUnit();
        testConfigurationEpoch();
        testIndependentCorrectionBudget();
        runIsolatedHostSuite();
        System.out.println(checks + " stream-selection checks passed");
    }

    // -------------------------------------------------------------------------
    // Part 1: Pure PlaybackSession unit checks (zero Android/host dependencies)
    // -------------------------------------------------------------------------
    private static void testConcurrentPublication() throws Exception {
        var session = new PlaybackSession();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var delivered = new java.util.concurrent.CopyOnWriteArrayList<Long>();
        session.addListener(s -> {
            if (s.revision != 1) return;
            entered.countDown();
            try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        });
        session.addListener(s -> delivered.add(s.revision));
        Thread first = new Thread(session::invalidateSelectionPolicy);
        Thread second = new Thread(session::invalidateSelectionPolicy);
        first.start();
        try {
            check(entered.await(3, java.util.concurrent.TimeUnit.SECONDS), "first delivery started");
            second.start();
            second.join(2000);
            check(!second.isAlive() && delivered.isEmpty(), "concurrent commit neither waits nor overtakes");
        } finally {
            release.countDown();
            first.join(3000);
            second.join(3000);
        }
        check(delivered.equals(List.of(1L, 2L)), "both commits delivered in order");
    }

    private static void testOrderedPublication() {
        var session = new PlaybackSession();
        List<Long> delivered = new java.util.ArrayList<>();
        List<Long> rebound = new java.util.ArrayList<>();
        Runnable[] old = new Runnable[1];
        session.addListener(s -> {
            if (s.revision == 1) {
                session.invalidateSelectionPolicy();
                old[0].run();
                session.observeCurrent(x -> rebound.add(x.revision));
            }
        });
        old[0] = session.addListener(s -> delivered.add(-s.revision));
        session.addListener(s -> { throw new IllegalStateException("broken observer"); });
        session.addListener(s -> delivered.add(s.revision));
        session.invalidateSelectionPolicy();
        session.invalidateSelectionPolicy();
        check(delivered.equals(List.of(1L, 2L, 3L)), "reentry, detach and listener failure isolation");
        check(rebound.equals(List.of(2L, 3L)), "rebound observer starts at current revision exactly once");
    }

    private static void testIndependentCorrectionBudget() throws Exception {
        PlaybackSession s = new PlaybackSession();
        PlaybackSession.Item item = new PlaybackSession.Item(7, "7", "Synthetic", "", 1, 0, false);
        PlaybackSession.FormatInfo a = new PlaybackSession.FormatInfo(Mode.HIGH, "audio/aac", "mp4a", 48000, 16, 256000, 2);
        PlaybackSession.FormatInfo b = new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 0, 2);
        List<Mode> modes = List.of(Mode.HIGH, Mode.LOSSLESS);
        Map<Mode, PlaybackSession.FormatInfo> fmts = Map.of(Mode.HIGH,a,Mode.LOSSLESS,b);
        s.setConfiguration(true,true,true);
        s.setHostSwitchAvailability(true,null);
        s.onSelectionCompleted(s.planSelection(item,7,1),item,7,1,modes,fmts,PlaybackSession.ControlMode.AUTOMATIC,true,Mode.HIGH,a,"initial");
        s.onAudioInputFormatChanged(7,a);
        var old=s.planSelection(item,7,1);
        s.commitSelectionMutation(old,()->{});
        check(!s.requestManualMode(s.snapshot().sessionId,Mode.HIGH).needsHostReload,"first explicit same-tier decision");
        s.noteStaleHostMutation(old,7,1);
        var previous = s.snapshot();
        s.setHostSwitchAvailability(false, "temporarily unavailable");
        s.setHostSwitchAvailability(true, null);
        check(s.requestPolicyCorrection(previous.sessionId, 7, previous.revision) == null,
                "stale posted wake-up cannot spend the current correction budget");
        var repair=s.requestPolicyCorrection(s.snapshot().sessionId,7);
        check(repair!=null,"first correction budget");
        s.failReload(repair, "transition", false, true);
        check(!s.snapshot().switching && s.snapshot().stalePeriod, "pre-commit abort restores stale preload");
        repair=s.requestPolicyCorrection(s.snapshot().sessionId,7);
        check(repair != null, "deferred preload can retry once");
        check(s.markReloadSourceReplaced(repair),"first correction source replaced");
        s.onSelectionCompleted(s.planSelection(item,7,2),item,7,2,modes,fmts,PlaybackSession.ControlMode.MANUAL,false,null,a,"repair");
        s.onPlayerStateChanged(true,3);
        s.onAudioInputFormatChanged(7,b);
        var old2=s.planSelection(item,7,2);
        s.commitSelectionMutation(old2,()->{});
        check(!s.requestManualMode(s.snapshot().sessionId,Mode.LOSSLESS).needsHostReload,"second explicit same-tier decision");
        s.noteStaleHostMutation(old2,7,2);
        var repair2=s.requestPolicyCorrection(s.snapshot().sessionId,7);
        check(repair2!=null,"new user decision has independent correction budget");
        check(s.expireHostReload(repair2) && !s.snapshot().switching && s.snapshot().actualFormat.equals(b),"timeout clears matching unresolved reload and keeps actual format");
        check(!s.expireHostReload(repair2) && !s.expireHostReload(repair),"old timeout cannot affect newer decision");
        s.noteStaleHostMutation(old2,7,2);
        check(s.requestPolicyCorrection(s.snapshot().sessionId,7)==null,"timeout cannot repeatedly reset correction budget");
    }

    private static void testConfigurationEpoch() {
        PlaybackSession session = new PlaybackSession();
        PlaybackSession.Item a = new PlaybackSession.Item(101L, "1001", "Synthetic", "", 1, 0, false);
        PlaybackSession.Item b = new PlaybackSession.Item(102L, "1002", "Synthetic", "", 1, 0, false);
        PlaybackSession.FormatInfo format = new PlaybackSession.FormatInfo(Mode.HIGH, "audio/aac", "mp4a", 48000, 16, 256000, 2);
        PlaybackSession.FormatInfo second = new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 0, 2);
        List<Mode> modes = List.of(Mode.HIGH, Mode.LOSSLESS);
        Map<Mode, PlaybackSession.FormatInfo> fmts = Map.of(Mode.HIGH, format, Mode.LOSSLESS, second);
        session.setConfiguration(true, true, true);
        session.onSelectionCompleted(session.planSelection(a, 101L, 1L), a, 101L, 1L, modes, fmts,
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.HIGH, format, "initial");
        PlaybackSession.SelectionPlan old = session.planSelection(a, 101L, 1L);
        session.onSelectionCompleted(session.planSelection(b, 102L, 2L), b, 102L, 2L, modes, fmts,
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.HIGH, format, "preload");
        session.setConfiguration(true, false, true);
        check(!session.isSelectionPolicyCurrent(old), "stale plan invalidated when automatic disabled");
        session.onSelectionCompleted(old, a, 101L, 1L, modes, fmts,
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.HIGH, format, "stale");
        session.setConfiguration(true, true, true);
        check(!session.snapshot().automaticApplied && session.snapshot().controlMode == PlaybackSession.ControlMode.NATIVE,
                "old selection does not resurrect auto on re-enable");
        session.onPlaybackPositionEvent(102L, b, 0, false);
        check(!session.snapshot().automaticApplied && session.snapshot().availableModes.contains(Mode.HIGH),
                "old preload keeps candidates but not stale auto decision");
        // A no-reload pin changes policy even when the actual clock is already on the chosen track.
        session.setHostSwitchAvailability(true, null);
        session.onAudioInputFormatChanged(102L, format);
        PlaybackSession.SelectionPlan beforePin = session.planSelection(b, 102L, 2L);
        PlaybackSession.ReloadRequest pinned = session.requestManualMode(session.snapshot().sessionId, Mode.HIGH);
        check(pinned.result.isAccepted() && !pinned.needsHostReload && !session.isSelectionPolicyCurrent(beforePin),
                "no-reload pin rejects old automatic mutation");
        // An accepted in-flight reload must not leave its switching latch set
        // once a settings generation makes its selection obsolete.
        session.setHostSwitchAvailability(true, null);
        session.onAudioInputFormatChanged(102L, format);
        PlaybackSession.SelectionPlan tokenOld = session.planSelection(b, 102L, 2L);
        PlaybackSession.ReloadRequest pending = session.requestManualMode(session.snapshot().sessionId, Mode.LOSSLESS);
        check(pending.needsHostReload, "manual change requires reload");
        check(!session.isSelectionPolicyCurrent(tokenOld), "same-epoch older reload token cannot commit");
        int[] mutations = {0};
        try {
            check(!session.commitSelectionMutation(tokenOld, () -> mutations[0]++) && mutations[0] == 0,
                    "stale host mutation denied before publication");
        } catch (Exception failure) { throw new AssertionError(failure); }
        session.invalidateSelectionPolicy();
        check(!session.snapshot().switching && !session.isReloadCurrent(pending.sessionId, pending.reloadToken, pending.queueId),
                "policy generation releases stale reload latch");
    }

    private static void testPlaybackSessionUnit() {
        PlaybackSession session = new PlaybackSession();
        List<PlaybackSession.Snapshot> events = new ArrayList<>();
        Runnable unsub = session.addListener(events::add);

        PlaybackSession.Snapshot initial = session.snapshot();
        check(!initial.switchable, "initial not switchable");
        check(initial.sessionId == PlaybackSession.NO_SESSION, "initial sessionId is 0");
        check(initial.availableModes.isEmpty(), "initial modes empty");

        session.setConfiguration(true, true, true);
        session.setHostSwitchAvailability(true, null);

        PlaybackSession.Item song1 = new PlaybackSession.Item(101L, "1001", "Song 1", "Artist", 1, 0, false);
        PlaybackSession.FormatInfo hires = new PlaybackSession.FormatInfo(Mode.HI_RES, "audio/alac", "alac", 192000, 24, 0, 2);
        PlaybackSession.FormatInfo lossless = new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 0, 2);
        PlaybackSession.FormatInfo atmos = new PlaybackSession.FormatInfo(Mode.ATMOS, "audio/eac3-joc", "ec-3", 48000, 0, 768000, 6);
        Map<Mode, PlaybackSession.FormatInfo> fmts = new EnumMap<>(Mode.class);
        fmts.put(Mode.ATMOS, atmos);
        fmts.put(Mode.HI_RES, hires);
        fmts.put(Mode.LOSSLESS, lossless);

        PlaybackSession.SelectionPlan plan1 = session.planSelection(song1, 101L, 1L);
        check(plan1.activeSession && plan1.decision == PlaybackSession.ControlMode.AUTOMATIC, "song1 planned AUTOMATIC");
        session.onSelectionCompleted(plan1, song1, 101L, 1L,
                List.of(Mode.ATMOS, Mode.HI_RES, Mode.LOSSLESS), fmts,
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.HI_RES, hires, "最近一次选轨：高解析度无损");
        session.onAudioInputFormatChanged(101L, hires);

        PlaybackSession.Snapshot s1 = session.snapshot();
        check(s1.switchable, "song1 switchable");
        check(s1.automaticApplied && s1.automaticMode == Mode.HI_RES, "song1 automaticApplied");
        check(s1.actualFormat.equals(hires), "song1 actual hires");
        check(s1.canRestoreNative(), "song1 canRestoreNative");

        // Stale menu rejection
        PlaybackSession.ReloadRequest stale = session.requestManualMode(s1.sessionId + 99, Mode.ATMOS);
        check(stale.result.status == PlaybackSession.SwitchResult.Status.STALE_SESSION, "stale session rejected");
        check(!stale.needsHostReload, "stale session no reload");

        // Unavailable mode rejection
        PlaybackSession.ReloadRequest unavail = session.requestManualMode(s1.sessionId, Mode.EFFICIENT);
        check(unavail.result.status == PlaybackSession.SwitchResult.Status.MODE_UNAVAILABLE, "unavailable mode rejected");

        // Pin exact playing mode without reload
        PlaybackSession.ReloadRequest pin = session.requestManualMode(s1.sessionId, Mode.HI_RES);
        check(pin.result.status == PlaybackSession.SwitchResult.Status.APPLIED, "pin exact mode applied");
        check(!pin.needsHostReload, "pin exact mode needs no reload");
        check(pin.result.snapshot.controlMode == PlaybackSession.ControlMode.MANUAL, "pin controlMode MANUAL");
        check(!pin.result.snapshot.automaticApplied, "pin clears automaticApplied");

        // Repeat same manual mode -> NO_OP
        PlaybackSession.ReloadRequest noop = session.requestManualMode(s1.sessionId, Mode.HI_RES);
        check(noop.result.status == PlaybackSession.SwitchResult.Status.NO_OP, "repeat manual NO_OP");

        // Switch to ATMOS -> needs reload; stale decoder callback ignored during awaitingReloadSelection
        PlaybackSession.ReloadRequest toAtmos = session.requestManualMode(s1.sessionId, Mode.ATMOS);
        check(toAtmos.needsHostReload && toAtmos.result.snapshot.switching, "switch to ATMOS reloads");
        session.onAudioInputFormatChanged(101L, hires); // stale callback from old period
        check(session.snapshot().switching, "stale decoder callback ignored while awaiting reload");

        // Rollback on reload failure restores MANUAL(HI_RES)
        PlaybackSession.SwitchResult failed = session.failReload(toAtmos, "boom");
        check(failed.status == PlaybackSession.SwitchResult.Status.HOST_UNAVAILABLE, "failReload returns HOST_UNAVAILABLE");
        check(session.snapshot().controlMode == PlaybackSession.ControlMode.MANUAL
                && session.snapshot().manualMode == Mode.HI_RES
                && !session.snapshot().switching, "failReload rolled back cleanly");

        var first = session.requestManualMode(s1.sessionId, Mode.LOSSLESS);
        var second = session.requestManualMode(s1.sessionId, Mode.ATMOS);
        check(first.needsHostReload && second.needsHostReload, "two overlapping changes");
        session.failReload(second, "handler rejected second");
        check(!session.snapshot().switching && session.snapshot().manualMode == Mode.HI_RES
                && !session.isReloadCurrent(s1.sessionId, first.reloadToken, 101L),
                "return to committed pin, never revive a superseded task");
        var se = SpatialBadgeBridge.ExternalSpatialState.read(Map.of("se_version", 2, "se_pid", 7,
                "se_ready", true, "se_can_takeover", true, "se_active", true,
                "se_active_track_id", "1001", "se_phase", "ACTIVE", "se_ack_cmd_seq", Long.MAX_VALUE), 7);
        session.requestSpatial(s1.sessionId, se);
        long command = session.pendingSpatialCommand();
        session.acknowledgeSpatial(se);
        check(!session.expireSpatial(s1.sessionId, command), "confirmed spatial command has no timeout");
        var stereo = session.requestManualMode(s1.sessionId, Mode.LOSSLESS, 0, true);
        session.failReload(stereo, "stereo failed");
        long retry = session.pendingSpatialCommand();
        check(retry > command && session.snapshot().manualMode == Mode.ATMOS
                && session.snapshot().switching, "failed stereo exit reissues SE request once");
        check(!session.expireSpatial(s1.sessionId, command) && !session.expireSpatial(s1.sessionId + 1, retry),
                "stale timeout cannot disturb current command");
        session.acknowledgeSpatial(se);
        var nativeExit = session.requestRestoreNative(s1.sessionId, true);
        session.failReload(nativeExit, "native failed");
        check(nativeExit.needsHostReload && session.snapshot().manualMode == Mode.ATMOS,
                "failed native exit restores companion over manual clock");
        session.acknowledgeSpatial(SpatialBadgeBridge.ExternalSpatialState.read(Map.of("se_version", 2,
                "se_pid", 7, "se_ready", true, "se_phase", "IDLE", "se_ack_cmd_seq", Long.MAX_VALUE), 7));
        check(session.expireSpatial(s1.sessionId, session.pendingSpatialCommand())
                && session.failedSpatial(s1.sessionId) && !session.snapshot().switching
                && session.snapshot().manualMode == Mode.HI_RES, "ack without terminal event expires to clock");
        session.requestSpatial(s1.sessionId, se);
        session.failReload(session.requestManualMode(s1.sessionId, Mode.LOSSLESS), "route lost", false);
        check(session.snapshot().manualMode == Mode.HI_RES && !session.snapshot().switching,
                "never reacquire an unavailable route");

        var rejected = SpatialBadgeBridge.ExternalSpatialState.read(Map.of("se_version", 2,
                "se_pid", 7, "se_ready", true, "se_active_track_id", "1001", "se_phase", "FAILED",
                "se_error", "engine failed", "se_ack_cmd_seq", Long.MAX_VALUE), 7);
        long id = s1.sessionId;
        for (boolean timeout : new boolean[]{false, true}) {
            session.requestSpatial(id, se);
            session.acknowledgeSpatial(se);
            var old = session.requestManualMode(id, Mode.LOSSLESS, 0, true);
            session.requestSpatial(id, se);
            if (timeout) check(session.expireSpatial(id, session.pendingSpatialCommand()), "new SE timeout");
            else check("engine failed".equals(session.acknowledgeSpatial(rejected)), "new SE rejection");
            session.failReload(old, "late host failure", true);
            check(session.failedSpatial(id) && session.pendingSpatialCommand() == -1
                    && session.snapshot().manualMode == Mode.HI_RES && !session.snapshot().switching,
                    "host rollback cannot retry a newer failed SE command");
        }

        for (boolean restoreNative : new boolean[]{false, true}) {
            var older = session.requestManualMode(id, Mode.LOSSLESS);
            session.requestSpatial(id, se);
            long confirmed = session.pendingSpatialCommand();
            session.acknowledgeSpatial(se);
            var leave = restoreNative ? session.requestRestoreNative(id, true)
                    : session.requestManualMode(id, Mode.LOSSLESS, 0, true);
            check(older.needsHostReload && leave.needsHostReload, "host reloads flank confirmed SE");
            session.failReload(older, "superseded", true);
            check(session.isReloadCurrent(id, leave.reloadToken, 101L), "new host token survives");
            session.failReload(leave, "exit failed", true);
            check(session.snapshot().manualMode == Mode.ATMOS && session.pendingSpatialCommand() > confirmed,
                    "rollback restores latest confirmed SE over stable host");
            session.acknowledgeSpatial(se);
            check(!session.snapshot().switching, "restored command confirmed");
            session.failReload(session.requestManualMode(id, Mode.LOSSLESS, 0, true), "unplugged", false);
            check(session.snapshot().manualMode == Mode.HI_RES, "stable pin independent of pending host");
        }
        unsub.run();
        check(!events.isEmpty(), "listener received snapshot updates");
    }

    // -------------------------------------------------------------------------
    // Part 2: Full end-to-end StreamSelection suite in child-first ClassLoader
    // -------------------------------------------------------------------------
    private static void runIsolatedHostSuite() throws Exception {
        Map<String, String> fullHostSources = buildHostSources(true);
        Map<String, String> noReloadHostSources = buildHostSources(false);

        Map<String, byte[]> fullHostBytes = compileInMemory(fullHostSources);
        Map<String, byte[]> noReloadHostBytes = compileInMemory(noReloadHostSources);

        // Compile production classes + runner against our non-throwing Android stubs & ampp-plugin-api-v2.jar
        // Note: we reuse already-compiled production .class bytes from the current classpath!
        ChildFirstLoader fullLoader = new ChildFirstLoader(fullHostBytes, StreamSelectionChecks.class.getClassLoader());
        ChildFirstLoader noReloadLoader = new ChildFirstLoader(noReloadHostBytes, StreamSelectionChecks.class.getClassLoader());

        Class<?> runner = fullLoader.loadClass(HostSuiteRunner.class.getName());
        Method runFull = runner.getDeclaredMethod("runFullSuite", ClassLoader.class);
        int passedFull = (int) runFull.invoke(null, fullLoader);
        checks += passedFull;

        Class<?> runnerNoReload = noReloadLoader.loadClass(HostSuiteRunner.class.getName());
        Method runNoReload = runnerNoReload.getDeclaredMethod("runNoReloadSuite", ClassLoader.class);
        int passedNoReload = (int) runNoReload.invoke(null, noReloadLoader);
        checks += passedNoReload;
    }

    /**
     * Runs inside {@link ChildFirstLoader} so {@code android.*} and {@code com.excent.audioenhancer.*}
     * resolve cleanly against our non-throwing test stubs and fake 1626 host classes.
     */
    public static final class HostSuiteRunner {
        private int count;

        private void ok(boolean condition, String msg) {
            if (!condition) throw new AssertionError("FAILED: " + msg);
            count++;
        }

        public static int runFullSuite(ClassLoader loader) throws Throwable {
            HostSuiteRunner r = new HostSuiteRunner();
            r.testConfigureLifecycleAndRollback(loader);
            r.testPeriodCompletionRace(loader);
            r.testCommittedPolicyRace(loader);
            r.testNativeInteractiveDiscoveryWithoutPreferenceMutation(loader);
            r.testSelectableRatesAndExactReload(loader);
            r.testAutomaticPriorityAndFailureStopHandler(loader);
            r.testAtmosOnlyNativePreflight(loader);
            r.testSpatialCompanion(loader);
            r.testUsbSpatialRoutes(loader);
            r.testUsbPolicyChanges(loader);
            r.testAtmosOnlyDownloadHooks(loader);
            r.testManualAndRestoreNativeAndPauseSeekRepeatAndPreload(loader);
            r.testDownloadedLocalTracks(loader);
            r.testUnavailablePlayerStateAndReloadFailureRollback(loader);
            r.testHlsCacheDedicatedPlaylistUnblocking(loader);
            r.testOffFramePolicyHonorsManualAndNativeBypass(loader);
            r.testLibraryStaleDownloadLocationNotMisclassified(loader);
            r.testRendererFamilyAndCrossFadeGating(loader);
            r.testZeroPeriodIdAndMissingCodecMetadataFallback(loader);
            r.testReviewSelectionAndWatchdogRegressions(loader);
            r.testPolicyCommitBoundaries(loader);
            r.testDualTrackAndLateMetadataRegressions(loader);
            return r.count;
        }

        public static int runNoReloadSuite(ClassLoader loader) throws Exception {
            HostSuiteRunner r = new HostSuiteRunner();
            r.testMissingHostReloadInterface(loader);
            return r.count;
        }

        private void testConfigureLifecycleAndRollback(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            AtomicReference<Settings> settingsRef = new AtomicReference<>(Settings.defaults());
            StreamSelection ss = new StreamSelection(rt.contextProxy(), settingsRef::get);

            // 1. Default (false, false): zero hooks registered, zero host impact.
            ss.start();
            ok(rt.activeCount() == 0, "unenabled registers 0 hooks");
            ok(!ss.snapshot().switchable, "unenabled not switchable");

            // 2. Interactive only: shared hooks installed, NO stopHandler, all non-exclusive.
            ss.configure(false, true);
            int sharedCount = rt.activeCount();
            ok(sharedCount > 0, "interactive installs shared hooks");
            ok(!rt.hasHookOn("onPlayerError"), "interactive-only does not install stopHandler");
            ok(rt.allHooksNonExclusive(), "all hooks registered non-exclusive for coexistence");

            // 3. Automatic + interactive: adds stopHandler without duplicating shared hooks.
            ss.configure(true, true);
            ok(rt.activeCount() == sharedCount + 1, "automatic adds stopHandler only");
            ok(rt.hasHookOn("onPlayerError"), "automatic installs stopHandler");

            // 4. Disable automatic while keeping interactive: removes stopHandler only.
            ss.configure(false, true);
            ok(rt.activeCount() == sharedCount, "disabling automatic removes stopHandler");
            ok(!rt.hasHookOn("onPlayerError"), "stopHandler closed when automatic disabled");

            // 5. Disable both: closes every single PluginRegistration.
            ss.configure(false, false);
            ok(rt.activeCount() == 0, "disabling both closes all registrations");

            // 6. Re-enable and close() cleanly.
            ss.configure(true, true);
            ok(rt.activeCount() == sharedCount + 1, "re-enabled cleanly");
            ss.close();
            ok(rt.activeCount() == 0, "close releases all registrations");
            ss.close(); // idempotent
            ok(rt.activeCount() == 0, "close is idempotent");

            FakeRuntime discard = new FakeRuntime(loader);
            StreamSelection probe = new StreamSelection(discard.contextProxy(), settingsRef::get);
            probe.start(); probe.configure(true, true);
            discard.failStopClose = true;
            try { probe.configure(false,true); } catch(Exception | LinkageError expected) {}
            int attemptsAfterClose = discard.registrationAttempts;
            try { probe.configure(true,true); } catch(Exception | LinkageError expected) {}
            long outstanding = discard.active.stream().filter(e -> e.target.getName().equals("onPlayerError")).count();
            ok(outstanding == 1 && discard.registrationAttempts == attemptsAfterClose,
                    "unconfirmed stopHandler teardown blocks new actual hook registration");
            discard.failStopClose = false;
            probe.close();

            // 7. Fault injection: fail at EVERY registration index 0..sharedCount (including stopHandler)
            //    and verify 100% reverse rollback via PluginRegistration.close().
            for (int failAt = 0; failAt <= sharedCount; failAt++) {
                FakeRuntime failRt = new FakeRuntime(loader);
                failRt.failOnRegistrationIndex = failAt;
                Settings both = Settings.defaults()
                        .withSwitch(Settings.Feature.QUALITY, true)
                        .withSwitch(Settings.Feature.MENU, true)
                        .withSwitch(Settings.Feature.QUICK_MENU, true);
                StreamSelection failing = new StreamSelection(failRt.contextProxy(), () -> both);
                boolean threw = false;
                try {
                    failing.start();
                } catch (Exception expected) {
                    threw = true;
                }
                ok(threw, "fault injection threw at index " + failAt);
                ok(failRt.activeCount() == 0, "rollback left 0 active registrations for failAt=" + failAt);
                ok(failRt.closedInReverseOrder(), "rollback closed registrations in reverse order for failAt=" + failAt);
            }
        }

        private void testPeriodCompletionRace(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            Settings base = Settings.defaults().withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true).withSwitch(Settings.Feature.QUICK_MENU, true);
            Settings cfg = base.withRoute(Settings.Scene.WIFI, base.stored(Settings.Scene.WIFI).toggle(Mode.HI_RES, true));
            try (StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg)) {
                ss.start();
                Object a = world.newSongItem("701","A","",false);
                Object b = world.newSongItem("702","B","",false);
                Object c = world.newSongItem("703","C","",false);
                Object d = world.newSongItem("704","D","",false);
                world.playSong(701L,a,world.allFiveFormats());
                world.drainEventHandler();
                int count = world.reloadPrepareCount();
                world.afterDefinitions = () -> {
                    world.switchCurrentItemWithoutReselect(702L,b,0);
                    return null;
                };
                world.preloadPeriod(702L,72,b,world.allFiveFormats());
                ok(ss.snapshot().item.queueId == 702L && ss.snapshot().availableModes.contains(Mode.HI_RES)
                        && ss.snapshot().automaticApplied, "host promotion during B selection receives candidates");
                world.preloadPeriod(703L,73,c,world.allFiveFormats());
                world.afterDefinitions = () -> {
                    world.switchCurrentItemWithoutReselect(703L,c,0);
                    return null;
                };
                world.preloadPeriod(704L,74,d,world.allFiveFormats());
                ok(ss.snapshot().item.queueId == 703L, "D completion cannot take the active session from C");
                world.switchCurrentItemWithoutReselect(704L,d,0);
                world.drainEventHandler();
                ok(ss.snapshot().item.queueId == 704L && ss.snapshot().availableModes.contains(Mode.HI_RES)
                        && ss.snapshot().automaticApplied, "D survives an intermediate host transition");
                ok(world.reloadPrepareCount() == count, "accepted preload does not schedule corrective host prepare");
            }
        }

        private void testCommittedPolicyRace(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            Settings base = Settings.defaults().withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true).withSwitch(Settings.Feature.QUICK_MENU, true);
            AtomicReference<Settings> cfg = new AtomicReference<>(base.withRoute(Settings.Scene.WIFI,
                    base.stored(Settings.Scene.WIFI).toggle(Mode.HI_RES, true)));
            try (StreamSelection ss = new StreamSelection(rt.contextProxy(), cfg::get)) {
                ss.start();
                Object song = world.newSongItem("7701", "Synthetic", "", false);
                // The actual host definitions have already been changed. Simulate a config
                // change from another thread before DefaultTrackSelector.selectTracks returns.
                world.afterDefinitions = () -> {
                    Thread change = new Thread(() -> ss.configure(false, true));
                    change.start();
                    change.join(5000);
                    ok(!change.isAlive(), "configuration change does not block behind host selection");
                    return null;
                };
                world.playSong(7701L, song, world.allFiveFormats());
                ok(ss.snapshot().actualFormat != null && ss.snapshot().actualFormat.mode == Mode.HI_RES
                            && !ss.snapshot().automaticApplied,
                        "obsolete definitions remain actual format evidence, not new policy success");
                int before = world.reloadPrepareCount();
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == before + 1, "stale committed policy triggers one verified host reprepare");
                ok(ss.snapshot().actualFormat != null && ss.snapshot().actualFormat.mode == Mode.HIGH
                            && !ss.snapshot().automaticApplied, "corrective reload restores real native selection");
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == before + 1, "correction does not loop");

                ss.configure(true, true);
                world.afterDefinitions = () -> { ss.configure(false, true); return null; };
                world.playSong(7702L, song, world.allFiveFormats());
                HostWorld newer = new HostWorld(loader, rt);
                newer.setNativePrefs("HIGH_QUALITY", "OFF", false);
                newer.setDeviceCapabilities(true, true);
                newer.playSong(7703L, song, newer.allFiveFormats());
                ok(ss.snapshot().item == null, "ambiguous bootstrap peers cannot elect owner from latest callback");
                newer.externalRetapSameSong(7703L, song, newer.allFiveFormats());
                before = world.reloadPrepareCount();
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == before, "queued stale correction cannot reprepare superseded player");
                long newSession = ss.snapshot().sessionId;
                Method release = world.exoMediaPlayer.getClass().getDeclaredMethod("release");
                rt.dispatch(release, world.exoMediaPlayer, new Object[0], () -> release.invoke(world.exoMediaPlayer));
                world.fireAudioInputFormatChanged(7702L, world.fmtLossless());
                world.firePlayerStateChanged(false, 1);
                world.fireTimelineChanged();
                ok(ss.snapshot().sessionId == newSession && ss.snapshot().item.queueId == 7703L,
                        "late predecessor release/format/state/timeline cannot take replacement ownership");
                world.playSong(7704L, song, world.allFiveFormats());
                Method prep = Arrays.stream(world.exoMediaPlayer.getClass().getDeclaredMethods())
                        .filter(m -> m.getName().equals("prepare")).findFirst().orElseThrow();
                Object provider = prep.getParameterTypes()[0].getDeclaredConstructor().newInstance();
                rt.dispatch(prep, world.exoMediaPlayer, new Object[]{provider, 1, true, -1}, () -> {
                    newer.externalRetapSameSong(7705L, song, newer.allFiveFormats());
                    ok(ss.snapshot().item != null && ss.snapshot().item.queueId == 7705L,
                            "newer verified queue activation completed during predecessor prepare");
                    return null;
                });
                world.fireAudioInputFormatChanged(7704L, world.fmtLossless());
                ok(ss.snapshot().item != null && ss.snapshot().item.queueId == 7705L,
                        "old nested prepare completion cannot reacquire newer owner");
                long sameSession = ss.snapshot().sessionId;
                try {
                    rt.dispatch(prep, world.exoMediaPlayer, new Object[]{provider, 1, true, -1}, () -> {
                        throw new IllegalStateException("synthetic prepare failure");
                    });
                } catch (IllegalStateException expected) { /* failed invocation grants nothing */ }
                world.fireAudioInputFormatChanged(7704L, world.fmtHigh());
                ok(ss.snapshot().sessionId == sameSession && ss.snapshot().item.queueId == 7705L,
                        "failed predecessor prepare cannot grant activation");
                // Nested excluded insertion must not supersede the outer explicit prepare.
                rt.dispatch(prep, world.exoMediaPlayer, new Object[]{provider, 1, true, -1}, () -> {
                    rt.dispatch(prep, newer.exoMediaPlayer, new Object[]{provider, 7, true, -1}, () -> null);
                    return null;
                });
                world.fireAudioInputFormatChanged(7704L, world.fmtHigh());
                ok(ss.snapshot().item != null && ss.snapshot().item.queueId == 7705L,
                        "old unchanged usable snapshot cannot certify a new prepare");
                world.playSong(7708L, song, world.allFiveFormats());
                ok(ss.snapshot().item != null && ss.snapshot().item.queueId == 7708L,
                        "non-activating nested insertion does not steal explicit invocation token when queue changes");
                long[] innerSession = {0L};
                rt.dispatch(prep, world.exoMediaPlayer, new Object[]{provider, 1, true, -1}, () -> {
                    world.externalRetapSameSong(7706L, song, world.allFiveFormats());
                    innerSession[0] = ss.snapshot().sessionId;
                    return null;
                });
                ok(ss.snapshot().sessionId == innerSession[0] && ss.snapshot().item.queueId == 7706L,
                        "older same-player prepare does not reset completed nested activation");

                java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CountDownLatch releaseOld = new java.util.concurrent.CountDownLatch(1);
                AtomicReference<Throwable> oldFailure = new AtomicReference<>();
                Thread retiredThread = new Thread(() -> {
                    try {
                        rt.dispatch(prep, newer.exoMediaPlayer, new Object[]{provider, 1, true, -1}, () -> {
                            entered.countDown();
                            if (!releaseOld.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                throw new AssertionError("test activation interleave timeout");
                            return null;
                        });
                    } catch (Throwable failure) { oldFailure.set(failure); }
                });
                retiredThread.start();
                try {
                    ok(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "old concurrent prepare entered");
                    world.externalRetapSameSong(7707L, song, world.allFiveFormats());
                } finally {
                    releaseOld.countDown();
                    retiredThread.join(5000);
                }
                ok(!retiredThread.isAlive() && oldFailure.get() == null, "old concurrent prepare unwound");
                newer.fireAudioInputFormatChanged(7705L, newer.fmtLossless());
                ok(ss.snapshot().item != null && ss.snapshot().item.queueId == 7707L,
                        "cross-thread older prepare completion cannot acquire new owner");


            }
        }

        private void testNativeInteractiveDiscoveryWithoutPreferenceMutation(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            // Native prefs: Lossless OFF, Atmos OFF, High AAC 256k
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);

            Settings interactiveOnly = Settings.defaults()
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true);
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> interactiveOnly);
            ss.start();

            // Verify shouldStreamHlsAlways -> true while native preference getters stay untouched.
            ok(world.callShouldStreamHlsAlways(), "interactive-only forces HLS master playlist");
            ok("HIGH_QUALITY".equals(world.callGetAudioQualitySetting()), "native audioQuality untouched");
            ok("OFF".equals(world.callGetDolbyAtmosState()), "native dolbyAtmosState untouched");
            ok(!world.callIsLosslessEnabled(), "native isLosslessEnabled untouched");
            ok(world.prefMutationCount() == 0, "zero global preference mutations");

            // Full 5-tier HLS track group across SVAudioRendererV2 (ALAC/AAC) & SVMediaCodecAudioRenderer (Atmos/AAC)
            Object song = world.newSongItem("1001", "Full Song", "Artist", false);
            var currentFrame = StreamSelection.class.getDeclaredMethod("currentFrame");
            currentFrame.setAccessible(true);
            world.verifyNestedFrame = () -> currentFrame.invoke(ss);
            world.playSong(101L, song, world.allFiveFormats());
            ok(world.verifyNestedFrame == null && currentFrame.invoke(ss) == null,
                    "nested failure restored parent and removed outer frame");

            PlaybackSession.Snapshot snap = ss.snapshot();
            ok(snap.hasItem() && snap.item.queueId == 101L, "captured current playing item");
            ok(snap.controlMode == PlaybackSession.ControlMode.NATIVE, "native mode preserved");
            ok(!snap.automaticApplied, "automaticApplied false in interactive-only");
            ok(snap.actualFormat != null && snap.actualFormat.mode == Mode.HIGH, "native picked HIGH AAC");
            ok(snap.availableModes.equals(List.of(Mode.HI_RES, Mode.LOSSLESS, Mode.HIGH, Mode.EFFICIENT, Mode.ATMOS)),
                    "discovered all 5 real modes across both renderers: " + snap.availableModes);
            ok(snap.switchable, "switchable in interactive-only mode");

            // Manual switch to ATMOS even when native Atmos OFF & automatic OFF!
            PlaybackSession.SwitchResult res = ss.selectMode(snap.sessionId, Mode.ATMOS);
            ok(res.status == PlaybackSession.SwitchResult.Status.APPLIED, "manual ATMOS accepted in interactive-only");
            world.drainEventHandler();
            PlaybackSession.Snapshot afterAtmos = ss.snapshot();
            ok(afterAtmos.sessionId == snap.sessionId, "sessionId preserved across manual reload");
            ok(afterAtmos.controlMode == PlaybackSession.ControlMode.MANUAL, "controlMode MANUAL");
            ok(afterAtmos.manualMode == Mode.ATMOS, "manualMode ATMOS");
            ok(afterAtmos.actualFormat != null && afterAtmos.actualFormat.mode == Mode.ATMOS, "actually playing ATMOS");
            ok(world.lastSelectedRendererIndex() == 1, "findRenderer steered Atmos to SVMediaCodecAudioRenderer (1)");
            ok(world.prefMutationCount() == 0, "manual switch never mutates global prefs");

            // No static fabrication: song with only LOSSLESS + HIGH exposes ONLY [LOSSLESS, HIGH]
            Object twoTrackSong = world.newSongItem("1002", "Stereo Only", "Artist", false);
            world.playSong(102L, twoTrackSong, List.of(world.fmtLossless(), world.fmtHigh()));
            PlaybackSession.Snapshot s2 = ss.snapshot();
            ok(s2.sessionId != afterAtmos.sessionId, "song change bumped sessionId");
            ok(s2.controlMode == PlaybackSession.ControlMode.NATIVE, "override cleared on song change");
            ok(s2.availableModes.equals(List.of(Mode.LOSSLESS, Mode.HIGH)),
                    "no static fabrication: " + s2.availableModes);

            // Device Atmos unavailable -> Atmos filtered out even if present in HLS
            world.setDeviceCapabilities(true, false);
            Object song3 = world.newSongItem("1003", "No Device Atmos", "Artist", false);
            world.playSong(103L, song3, world.allFiveFormats());
            ok(ss.snapshot().availableModes.equals(List.of(Mode.HI_RES, Mode.LOSSLESS, Mode.HIGH, Mode.EFFICIENT)),
                    "device-disallowed Atmos filtered out");

            // Host enhanced audio disabled -> Atmos/Hi-Res/Lossless filtered out
            world.setDeviceCapabilities(false, false);
            Object song4 = world.newSongItem("1004", "No Enhanced", "Artist", false);
            world.playSong(104L, song4, world.allFiveFormats());
            ok(ss.snapshot().availableModes.equals(List.of(Mode.HIGH, Mode.EFFICIENT)),
                    "host-disallowed enhanced modes filtered out");

            ss.close();

            // Mid-song format event with null / non-Long periodUid hydrates active item and records actualFormat
            StreamSelection midSong = new StreamSelection(rt.contextProxy(), () -> interactiveOnly);
            midSong.start();
            ok(!midSong.snapshot().hasItem(), "fresh mid-song StreamSelection starts without item");
            Object song5 = world.newSongItem("1005", "Mid-Song Track", "Artist", false);
            world.fireRawAudioInputFormatChanged(105L, song5, null, world.fmtHigh());
            PlaybackSession.Snapshot midSnap1 = midSong.snapshot();
            ok(midSnap1.hasItem() && midSnap1.item.queueId == 105L, "null periodUid hydrated mid-song item");
            ok(midSnap1.actualFormat != null && midSnap1.actualFormat.mode == Mode.HIGH,
                    "null periodUid recorded actualFormat");
            midSong.close();

            StreamSelection midSongNonLong = new StreamSelection(rt.contextProxy(), () -> interactiveOnly);
            midSongNonLong.start();
            ok(!midSongNonLong.snapshot().hasItem(), "fresh non-Long StreamSelection starts without item");
            Object song6 = world.newSongItem("1006", "Non-Long UID", "Artist", false);
            world.fireRawAudioInputFormatChanged(106L, song6, "opaque-period-uid", world.fmtAtmos());
            PlaybackSession.Snapshot midSnap2 = midSongNonLong.snapshot();
            ok(midSnap2.hasItem() && midSnap2.item.queueId == 106L, "non-Long periodUid hydrated mid-song item");
            ok(midSnap2.actualFormat != null && midSnap2.actualFormat.mode == Mode.ATMOS,
                    "non-Long periodUid fell back to live playbackQueueId");
            midSongNonLong.close();
        }

        private void testSelectableRatesAndExactReload(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);
            Settings base = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true)
                    .withSwitch(Settings.Feature.FAST_MENU, true);
            Settings cfg = base.withRoute(Settings.Scene.WIFI,
                    base.stored(Settings.Scene.WIFI).toggle(Mode.HI_RES, true).toggle(Mode.LOSSLESS, true));
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg);
            ss.start();
            Object song = world.newSongItem("1801", "Multi-rate", "Artist", false);
            Object low16 = world.newCustomFormat("audio/alac", "alac", 44100, 16, 0, 2);
            Object low24 = world.newCustomFormat("audio/alac", "alac", 44100, 24, 0, 2);
            Object medium = world.newCustomFormat("audio/alac", "alac", 96000, 24, 0, 2);
            Object unknown = world.newCustomFormat("audio/mp4a-latm", "mp4a.40.2", -1, 0, 256000, 2);
            List<Object> formats = new ArrayList<>(world.allFiveFormats());
            formats.addAll(List.of(low16, medium, low24, unknown));
            world.playSong(181L, song, formats);
            PlaybackSession.Snapshot initial = ss.snapshot();
            long sid = initial.sessionId;
            ok(initial.automaticApplied && initial.actualFormat.sampleRate == 192000,
                    "auto still uses the best eligible rate");
            ok(initial.availableModes.size() == 5 && initial.candidateFormats.get(Mode.LOSSLESS).sampleRate == 48000,
                    "five tier actions preserved, best candidate unchanged");
            List<PlaybackSession.FormatInfo> lossless = initial.rateFormats.get(Mode.LOSSLESS);
            ok(lossless.size() == 2 && lossless.get(0).sampleRate == 48000
                    && lossless.get(1).sampleRate == 44100 && lossless.get(1).bitDepth == 24,
                    "one best supported variant per Hz, ordered high to low");
            MenuPlaybackSnapshot menu = MenuIntegration.adaptSessionSnapshot(initial);
            MenuTrackCandidate highRes = menu.orderedCandidates.get(0);
            MenuTrackCandidate loss = menu.orderedCandidates.get(1);
            ok(loss.rateOptions.size() == 2 && "多采样率 · 48 / 44.1 kHz".equals(loss.subtitle),
                    "lossless shows both actual sample rates");
            ok(highRes.rateOptions.size() == 2 && highRes.rateOptions.get(0).selected
                    && !highRes.rateOptions.get(1).selected, "rendered Hz marks only its actual child");
            ok(menu.orderedCandidates.get(2).rateOptions.isEmpty(),
                    "unknown Hz and duplicates across renderers do not create disclosures");
            MenuTrackCandidate chosen = loss.rateOptions.get(1);
            ok(chosen.id.equals("LOSSLESS:44100") && chosen.title.equals("44.1 kHz")
                    && chosen.parentId.equals(loss.id) && chosen.sampleRateHz == 44100,
                    "child carries distinct drag id, parent tier and precise integer Hz");
            try {
                loss.rateOptions.clear();
                throw new AssertionError("rate options are mutable");
            } catch (UnsupportedOperationException expected) {
                ok(true, "rate options immutable");
            }

            ok(ss.selectMode(sid, Mode.HI_RES, 96000).isAccepted(), "same-tier lower Hz accepted");
            world.drainEventHandler();
            ok(world.reloadPrepareCount() == 1 && ss.snapshot().actualFormat.sampleRate == 96000
                    && world.targetedFormatFor("1801") == medium, "reloaded and targeted exact Hi-Res track");
            ok(ss.selectMode(sid, Mode.HI_RES, 96000).status == PlaybackSession.SwitchResult.Status.NO_OP,
                    "same exact choice is a no-op");
            ok(ss.selectMode(sid, Mode.HI_RES, 192000).isAccepted(), "same manual tier higher Hz accepted");
            world.drainEventHandler();
            ok(world.reloadPrepareCount() == 2 && ss.snapshot().actualFormat.sampleRate == 192000,
                    "same manual tier different Hz triggers another reload");
            ok(ss.selectMode(sid, Mode.valueOf(chosen.parentId), chosen.sampleRateHz).isAccepted(),
                    "lossless child selected");
            world.drainEventHandler();
            ok(ss.snapshot().actualFormat.sampleRate == 44100 && world.targetedFormatFor("1801") == low24,
                    "wins exact 44.1 kHz / 24 bit instead of highest rate or first duplicate");
            ok(ss.selectMode(sid, Mode.LOSSLESS, 96000).status == PlaybackSession.SwitchResult.Status.MODE_UNAVAILABLE,
                    "rate must be available in the requested tier");
            world.failHandlerPost = true;
            ok(!ss.selectMode(sid, Mode.LOSSLESS, 48000).isAccepted(), "failed rate reload rejected");
            world.failHandlerPost = false;
            ok(ss.selectMode(sid, Mode.LOSSLESS, 44100).status == PlaybackSession.SwitchResult.Status.NO_OP,
                    "failed reload rolls back exact rate pin");
            ok(ss.selectMode(sid, Mode.LOSSLESS).isAccepted(), "tier label still selects the default");
            world.drainEventHandler();
            ok(ss.snapshot().actualFormat.sampleRate == 48000, "tier action unpins lower rate and restores winner");

            ok(ss.selectMode(sid, Mode.LOSSLESS, 44100).isAccepted(), "request accepted before manifest update");
            world.formatsByQueueId.put(181L, world.allFiveFormats());
            world.drainEventHandler();
            PlaybackSession.Snapshot missing = ss.snapshot();
            ok(missing.controlMode == PlaybackSession.ControlMode.NATIVE && missing.manualMode == null
                    && missing.actualFormat.mode == Mode.HIGH, "vanished rate never reported as manual success");
            ok(missing.lastSelectionRecord.contains("采样率已不可用") && world.lastToast().contains("采样率已不可用"),
                    "asynchronous disappearance is surfaced, not silently substituted");
            ok(ss.selectMode(sid, Mode.LOSSLESS, 44100).status == PlaybackSession.SwitchResult.Status.MODE_UNAVAILABLE,
                    "stale child rejected against refreshed choices");
            Object next = world.newSongItem("1802", "Next", "Artist", false);
            var nextEntry = world.cls(HostWorld.PLAY + "model.PlayerQueueItem")
                    .getDeclaredConstructor(long.class, world.cls(HostWorld.PLAY + "model.PlayerMediaItem")).newInstance(182L, next);
            HostWorld.setField(world.exoMediaPlayer, "nextItem", nextEntry);
            int[] wakes = {0};
            ss.queueProbe.listen(() -> wakes[0]++);
            long queue = ss.snapshot().item.queueId;
            world.preloadPeriod(182L, 50L, next, formats);
            world.preloadPeriod(183L, 51L, world.newSongItem("1803","Third","Artist",false), formats);
            ok(wakes[0] == 0, "preload never blocks for queue scan");
            world.drainEventHandler();
            var order = ss.queueProbe.current(sid,queue);
            ok(wakes[0] > 0 && order != null && order.next() == 182 && order.track().equals("1802"),
                    "host successor beats last preloaded item");
            ss.queueProbe.listen(null);
            world.switchCurrentItemWithoutReselect(182L, next, 0);
            ok(ss.snapshot().rateFormats.get(Mode.LOSSLESS).size() == 2 && ss.snapshot().manualMode == null,
                    "preloaded period hydrates full rate list without leaking old override");
            ok(ss.selectMode(sid, Mode.LOSSLESS, 44100).status == PlaybackSession.SwitchResult.Status.STALE_SESSION,
                    "old menu cannot apply the same Hz to a different song");
            world.setNativePrefs("LOSSLESS", "OFF", true);
            ok(ss.restoreNative(ss.snapshot().sessionId).isAccepted(), "return to native for adaptive pin");
            world.drainEventHandler();
            long nextId = ss.snapshot().sessionId;
            int prepares = world.reloadPrepareCount();
            ok(ss.snapshot().actualFormat.sampleRate == 48000, "native playback currently at 48 kHz");
            ok(ss.selectMode(nextId, Mode.LOSSLESS, 48000).isAccepted(), "explicit pin of native current Hz");
            world.drainEventHandler();
            ok(world.reloadPrepareCount() == prepares + 1 && ss.snapshot().manualMode == Mode.LOSSLESS,
                    "matching native badge alone does not prove a fixed selection");
            world.fireAudioInputFormatChanged(182L, low24);
            ok(ss.snapshot().manualMode == null && ss.snapshot().actualFormat.sampleRate == 44100
                    && world.lastToast().contains("采样率未生效"),
                    "contradictory decoder event clears the pin and identifies actual format");
            ok(world.prefMutationCount() == 0, "rate choices never change global settings");
            ss.close();
        }

        private void testAutomaticPriorityAndFailureStopHandler(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);

            // Wi-Fi route: [HI_RES, LOSSLESS, ATMOS]; Cellular route: [HIGH, EFFICIENT]
            Settings base = Settings.defaults().withSwitch(Settings.Feature.QUALITY, true);
            Settings.Route wifi = base.stored(Settings.Scene.WIFI)
                    .toggle(Mode.HI_RES, true).toggle(Mode.LOSSLESS, true).toggle(Mode.ATMOS, true);
            // Move ATMOS after LOSSLESS -> order is [HI_RES, LOSSLESS, ATMOS]
            Settings.Route cell = base.stored(Settings.Scene.CELLULAR)
                    .toggle(Mode.HIGH, true).toggle(Mode.EFFICIENT, true);
            Settings cfg = base.withRoute(Settings.Scene.WIFI, wifi).withRoute(Settings.Scene.CELLULAR, cell);
            AtomicReference<Settings> ref = new AtomicReference<>(cfg);

            StreamSelection ss = new StreamSelection(rt.contextProxy(), ref::get);
            ss.start();

            // Even if default findRenderer prefers Atmos renderer (1), automatic [HI_RES, ...] steers to ALAC renderer (0)
            world.preferAtmosRendererByDefault = true;
            Object song1 = world.newSongItem("2001", "Auto Song", "Artist", false);
            world.playSong(201L, song1, world.allFiveFormats());

            PlaybackSession.Snapshot s1 = ss.snapshot();
            ok(s1.controlMode == PlaybackSession.ControlMode.AUTOMATIC, "auto controlMode AUTOMATIC");
            ok(s1.automaticApplied && s1.automaticMode == Mode.HI_RES, "auto picked HI_RES");
            ok(s1.actualFormat != null && s1.actualFormat.mode == Mode.HI_RES, "actual format HI_RES");
            ok(world.lastSelectedRendererIndex() == 0, "findRenderer steered HI_RES to SVAudioRendererV2 (0)");
            ok(world.targetedFormatFor("2001") != null, "targetedTrackFormat updated");
            ok(ss.selectionRecord().contains("高解析度无损"), "selectionRecord recorded HI_RES");

            // Cellular scene switches to HIGH
            world.setWifi(false);
            Object song2 = world.newSongItem("2002", "Cell Song", "Artist", false);
            world.playSong(202L, song2, world.allFiveFormats());
            ok(ss.snapshot().automaticApplied && ss.snapshot().automaticMode == Mode.HIGH, "cellular picked HIGH");

            // Automatic no-matching-track -> throws ExoPlaybackException(NoTrackException) -> stopHandler stops player!
            world.setWifi(true);
            Settings atmosOnly = cfg.withRoute(Settings.Scene.WIFI,
                    Settings.defaults().stored(Settings.Scene.WIFI).toggle(Mode.ATMOS, true));
            ref.set(atmosOnly);

            Object song3 = world.newSongItem("2003", "AAC Only", "Artist", false);
            Throwable caught = world.playSongCatchingError(203L, song3, List.of(world.fmtHigh(), world.fmtEfficient()));
            ok(caught != null, "missing automatic track threw ExoPlaybackException");
            ok(ss.selectionRecord().equals("无可选择的音轨，已停止播放"), "selectionRecord reports stop");
            ok(world.stopCount() == 1, "stopHandler invoked ExoMediaPlayer.stop()");
            ok(world.lastToast().contains("无可选择的音轨"), "stopHandler posted toast");

            ss.close();
        }

        private void testSpatialCompanion(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "ALWAYS_ON", false);
            world.setDeviceCapabilities(true, true); // spoofed no-arg probe
            world.setWifi(true);
            var only = Settings.defaults().stored(Settings.Scene.WIFI).toggle(Mode.ATMOS, true);
            var after = only.toggle(Mode.LOSSLESS, true).toggle(Mode.HIGH, true);
            var before = after.move(1, 0);
            var config = new AtomicReference<>(Settings.defaults().withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true).withSwitch(Settings.Feature.QUICK_MENU, true)
                    .withRoute(Settings.Scene.WIFI, after).withRoute(Settings.Scene.CELLULAR, before));
            var seq = new java.util.concurrent.atomic.AtomicLong(10);
            var packet = new HashMap<String,Object>(Map.of("se_version", 2, "se_pid", 56, "se_ready", true,
                    "se_can_takeover", true, "se_native_dolby", "UNSUPPORTED", "se_probe_track_id", "987",
                    "se_probe_status", "AVAILABLE"));
            try (var mgr = DolbyCapabilityManager.forTesting(new DolbyCapabilityManager.ReflectiveHostProbe(loader));
                 var ss = new StreamSelection(rt.contextProxy(), config::get, mgr, seq)) {
                mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                ss.start();
                ok(world.callGetHlsVariant(false) == 2 && world.callGetPreferredVariant(true) == 2
                        && world.callGetDolbyAtmosState().equals("OFF"), "SE never requests DolbyForce variant 4");
                var song = world.newSongItem("987", "SE", "Singer", false);
                world.playSong(901, song, world.allFiveFormats());
                ok("AUTO_PREFER".equals(ss.spatialPolicy(ss.snapshot())) && ss.snapshot().actualFormat.mode == Mode.LOSSLESS,
                        "WiFi prefers SE with lossless clock");
                ok(!ss.snapshot().availableModes.contains(Mode.ATMOS), "no spoofed host Dolby");
                world.setWifi(false);
                world.playSong(902, song, world.allFiveFormats());
                ok("AUTO_DEFER".equals(ss.spatialPolicy(ss.snapshot())), "cellular defers to available lossless");
                world.playSong(903, song, List.of(world.fmtHigh(), world.fmtEfficient()));
                ok("AUTO_PREFER".equals(ss.spatialPolicy(ss.snapshot())) && ss.snapshot().actualFormat.mode == Mode.HIGH,
                        "missing higher tier allows SE");
                config.set(config.get().withRoute(Settings.Scene.WIFI, only));
                world.setWifi(true);
                world.playSong(904, song, world.allFiveFormats());
                ok(world.stopCount() == 0 && ss.snapshot().actualFormat.mode == Mode.HI_RES
                        && "AUTO_PREFER".equals(ss.spatialPolicy(ss.snapshot())), "Atmos-only uses best stereo clock");
                ss.setSingStereoOnly(true);
                ok("SING_BLOCKED".equals(ss.spatialPolicy(ss.snapshot())), "Sing stops auto takeover");
                ss.setSingStereoOnly(false);
                ok("AUTO_PREFER".equals(ss.spatialPolicy(ss.snapshot())), "auto resumes");
                world.setNativePrefs("LOSSLESS", "OFF", true);
                world.playSong(905, world.newSongItem("987", "Local SE", "Singer", true), List.of(world.fmtLossless()));
                long id = ss.snapshot().sessionId;
                ok(ss.snapshot().actualFormat != null && ss.snapshot().actualFormat.mode == Mode.LOSSLESS, "local clock playing");
                ok("AUTO_DEFER".equals(ss.spatialPolicy(ss.snapshot())), "download never auto hijacked");
                int prepares = world.reloadPrepareCount();
                packet.put("se_can_takeover", false);
                packet.put("se_unavailable_reason", "请先连接耳机");
                mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                ok(ss.selectMode(id, Mode.ATMOS).reason.equals("请先连接耳机"), "route rejection");
                packet.put("se_can_takeover", true);
                packet.put("se_probe_status", "UNAVAILABLE");
                mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                ok(ss.selectMode(id, Mode.ATMOS).reason.equals("这首歌没有杜比全景声版本"), "unavailable rejection");
                packet.put("se_probe_status", "AVAILABLE");
                mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                ok(ss.selectMode(id, Mode.ATMOS).isAccepted() && ss.snapshot().switching && seq.get() == 13
                        && "MANUAL_ATMOS".equals(ss.spatialPolicy(ss.snapshot())), "local manual spatial pending");
                packet.putAll(Map.of("se_active", true, "se_phase", "ACTIVE", "se_active_track_id", "987", "se_ack_cmd_seq", 12L));
                ss.onSpatialChanged(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                ok(ss.snapshot().switching, "stale ack ignored");
                packet.put("se_ack_cmd_seq", 13L);
                packet.put("se_active_track_id", "456");
                ss.onSpatialChanged(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                world.fireAudioInputFormatChanged(905L, world.fmtLossless());
                ok(ss.snapshot().switching, "neither another track nor the host clock acknowledges takeover");
                packet.put("se_active_track_id", "987");
                mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                ss.onSpatialChanged(mgr.externalSpatial());
                ok(!ss.snapshot().switching && ss.snapshot().manualMode == Mode.ATMOS, "manual ack");
                ss.setSingStereoOnly(true);
                ok(!ss.selectMode(id, Mode.ATMOS).isAccepted() && "SING_BLOCKED".equals(ss.spatialPolicy(ss.snapshot())),
                        "manual cannot override Sing");
                ss.releaseSingForTransition();
                ok("MANUAL_ATMOS".equals(ss.spatialPolicy(ss.snapshot())) && seq.get() == 15, "restore manual after fade");
                ok(ss.selectMode(id, Mode.LOSSLESS).isAccepted() && seq.get() == 16
                        && "MANUAL_STEREO".equals(ss.spatialPolicy(ss.snapshot())), "return to local clock");
                ss.selectMode(id, Mode.ATMOS);
                packet.putAll(Map.of("se_active", false, "se_phase", "FAILED", "se_ack_cmd_seq", 17L, "se_error", "引擎错误"));
                ss.onSpatialChanged(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                ok(!ss.snapshot().switching, "failed manual stops switching, seq=" + seq.get());
                ok(ss.snapshot().manualMode == Mode.LOSSLESS, "failed manual restores previous pin: " + ss.snapshot().manualMode);
                ok(world.lastToast().contains("引擎错误"), "report SE failure: " + world.lastToast());
                ss.selectMode(id, Mode.ATMOS);
                ok(ss.restoreNative(id).isAccepted() && seq.get() == 19 && "NATIVE_BYPASS".equals(ss.spatialPolicy(ss.snapshot())),
                        "exit spatial via native default");
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == prepares, "no clock reload on local switches");
                world.playSong(906, song, world.allFiveFormats());
                ok(!ss.selectMode(id, Mode.ATMOS).isAccepted() && seq.get() == 19, "stale menu rejected");
                ss.selectMode(ss.snapshot().sessionId, Mode.ATMOS);
                ss.selectMode(ss.snapshot().sessionId, Mode.HIGH);
                world.drainEventHandler();
                ok(ss.snapshot().actualFormat.mode == Mode.HIGH && world.reloadPrepareCount() == prepares + 1,
                        "different stereo tier reloads normally");
                ss.configure(false, true);
                world.playSong(907, song, world.allFiveFormats());
                ok("FOLLOW_NATIVE".equals(ss.spatialPolicy(ss.snapshot()))
                        && world.callGetPreferredVariant(true) == 2, "menu-only preserves Apple stereo setting");
                long launch = ss.snapshot().sessionId;
                ss.selectMode(launch, Mode.ATMOS);
                var rateSwitch = ss.selectMode(launch, Mode.LOSSLESS, 48000);
                ok(rateSwitch.isAccepted() && !ss.snapshot().switching && "MANUAL_STEREO".equals(ss.spatialPolicy(ss.snapshot())),
                        "same clock Hz returns without host reload");
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == prepares + 1, "no additional reload at same Hz");
                ok(ss.selectMode(launch, Mode.ATMOS).isAccepted(), "manual retry arms timeout");
                var timer = StreamSelection.class.getDeclaredField("timeoutHandler");
                timer.setAccessible(true);
                Object handler = timer.get(ss);
                handler.getClass().getMethod("drain").invoke(handler);
                ok(!ss.snapshot().switching && ss.snapshot().manualMode == Mode.LOSSLESS
                        && world.lastToast().contains("超时"), "missing SE callback times out and restores pinned stereo");
            }
        }

        private void testUsbPolicyChanges(ClassLoader loader) throws Throwable {
            enum Scenario { USB_ONLY, MENU, RESTORE, EMPTY_ROUTE, MISSING_HIGH }
            for (Scenario scenario : Scenario.values()) {
                FakeRuntime rt = new FakeRuntime(loader);
                HostWorld w = new HostWorld(loader, rt);
                w.setNativePrefs("HIGH_QUALITY", "OFF", false);
                w.setDeviceCapabilities(true, true);
                w.setWifi(true);
                var policy = UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL;
                var system = UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK;
                boolean menu = scenario != Scenario.USB_ONLY;
                boolean auto = menu && scenario != Scenario.MENU;
                var cfg = Settings.defaults().withSwitch(Settings.Feature.MENU, menu)
                        .withSwitch(Settings.Feature.QUICK_MENU, menu).withSwitch(Settings.Feature.QUALITY, auto);
                var empty = cfg.stored(Settings.Scene.WIFI);
                var chosen = cfg.withRoute(Settings.Scene.WIFI, switch (scenario) {
                    case EMPTY_ROUTE -> empty;
                    case MISSING_HIGH -> empty.toggle(Mode.HIGH, true);
                    default -> empty.toggle(Mode.ATMOS, true).toggle(Mode.HIGH, true);
                });
                var wire = new HashMap<String, Object>(Map.of("se_version", 2, "se_pid", 7, "se_native_dolby", "SUPPORTED",
                       "se_ready", true, "se_probe_track_id", "987", "se_probe_status", "AVAILABLE", "se_can_takeover", false));
                try (var mgr = DolbyCapabilityManager.forTesting(new DolbyCapabilityManager.ReflectiveHostProbe(loader));
                    var ss = new StreamSelection(rt.contextProxy(), () -> chosen, mgr)) {
                    mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(wire, 7));
                    if (!menu) mgr.updateUsb(true, policy);
                    ss.configure(auto, menu, false);
                    ss.start();
                    var song = w.newSongItem("987", "Test", "Test", false);
                    var all = w.allFiveFormats();
                    if (scenario == Scenario.MISSING_HIGH) all = List.of(w.fmtLossless(), w.fmtEfficient());
                    if (scenario == Scenario.MENU) {
                        var err = w.playSongCatchingError(100, song, all);
                        ok(err == null && ss.snapshot().actualFormat.mode == Mode.HIGH, "native control");
                    }
                    mgr.updateUsb(true, policy);
                    if (scenario == Scenario.EMPTY_ROUTE || scenario == Scenario.MISSING_HIGH) {
                        ok(w.playSongCatchingError(101, song, all) != null, "USB preserves user tier exclusions");
                        continue;
                    }
                    w.playSong(101, song, all);
                    var s = ss.snapshot();
                    ok(s.actualFormat.mode == Mode.HIGH, "USB preserves stereo preference");
                    if (scenario == Scenario.MENU) {
                        var se = mgr.externalSpatial();
                        mgr.updateUsb(true, system);
                        ss.onSpatialChanged(se);
                        ss.reconcilePolicy();
                        w.drainEventHandler();
                        var after = MenuIntegration.adaptSessionSnapshot(ss.snapshot(), mgr.currentSnapshot(), se, Settings.TIERS);
                        ok(after.orderedCandidates.stream().anyMatch(x -> x.id.equals("ATMOS") && x.available),
                                "native Atmos becomes available without song change");
                        ok(ss.selectMode(s.sessionId, Mode.ATMOS).isAccepted(), "native Atmos switch accepted");
                        w.drainEventHandler();
                        ok(ss.snapshot().actualFormat.mode == Mode.ATMOS, "manual native Atmos after unblock");
                    }
                    if (scenario == Scenario.RESTORE) {
                        ss.restoreNative(s.sessionId);
                        w.drainEventHandler();
                        ok(ss.snapshot().actualFormat.mode == Mode.HIGH, "USB preserves restored default");
                    }
                }
            }
        }

        private void testUsbSpatialRoutes(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_RES_LOSSLESS", "ALWAYS_ON", true);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);
            var only = Settings.defaults().stored(Settings.Scene.WIFI).toggle(Mode.ATMOS, true);
            var normal = only.toggle(Mode.LOSSLESS, true).toggle(Mode.HIGH, true);
            var cfg = new AtomicReference<>(Settings.defaults().withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true).withSwitch(Settings.Feature.QUICK_MENU, true));
            var packet = new HashMap<String,Object>(Map.of("se_version", 2, "se_pid", 56, "se_ready", true,
                    "se_can_takeover", true, "se_probe_track_id", "987", "se_probe_status", "AVAILABLE"));
            try (var mgr = DolbyCapabilityManager.forTesting(new DolbyCapabilityManager.ReflectiveHostProbe(loader));
                 var ss = new StreamSelection(rt.contextProxy(), cfg::get, mgr)) {
                ss.start();
                var song = world.newSongItem("987", "USB", "Singer", false);
                int queue = 1100;
                for (boolean nativeDevice : new boolean[]{false, true}) {
                    packet.put("se_native_dolby", nativeDevice ? "SUPPORTED" : "UNSUPPORTED");
                    for (var policy : UsbExclusiveConfig.SpatialAudioPolicy.values()) {
                        mgr.updateUsb(true, policy);
                        packet.put("se_usb_spatial_enabled", false);
                        mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                        ss.onSpatialChanged(mgr.externalSpatial());
                        boolean system = nativeDevice && policy == UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK;
                        cfg.set(cfg.get().withRoute(Settings.Scene.WIFI, normal));
                        world.playSong(++queue, song, world.allFiveFormats());
                        ok(ss.snapshot().actualFormat.mode == (system ? Mode.ATMOS : Mode.LOSSLESS),
                                "USB priority native fallback vs next stereo tier");
                        ok(ss.bypassUsbForNativeDolby(ss.snapshot()) == system, "bypass only native Dolby");
                        ok("AUTO_DEFER".equals(ss.spatialPolicy(ss.snapshot())), "USB disallows SE by default");
                        ok((world.callGetHlsVariant(false) == 4) == system
                                && (world.callGetPreferredVariant(true) == 4) == system, "native variant gate");
                        if (!system) {
                            ok(!ss.selectMode(ss.snapshot().sessionId, Mode.ATMOS).isAccepted(), "USB blocks manual SE");
                            cfg.set(cfg.get().withRoute(Settings.Scene.WIFI, only));
                            world.playSong(++queue, song, world.allFiveFormats());
                            ok(world.stopCount() == 0 && ss.snapshot().actualFormat.mode != Mode.ATMOS
                                    && world.callGetHlsVariant(false) != 4, "only hidden Atmos keeps stereo clock");
                        }
                        packet.put("se_usb_spatial_enabled", true);
                        mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                        cfg.set(cfg.get().withRoute(Settings.Scene.WIFI, normal));
                        world.playSong(++queue, song, world.allFiveFormats());
                        ok("AUTO_PREFER".equals(ss.spatialPolicy(ss.snapshot())) && !ss.bypassUsbForNativeDolby(ss.snapshot())
                                && ss.snapshot().actualFormat.mode == Mode.LOSSLESS, "USB SE even on native device");
                        ok(world.callGetHlsVariant(false) == 2 && world.callGetPreferredVariant(true) == 2
                                && "OFF".equals(world.callGetDolbyAtmosState()), "SE always requests stereo");
                        ok(ss.selectMode(ss.snapshot().sessionId, Mode.ATMOS).isAccepted()
                                && "MANUAL_ATMOS".equals(ss.spatialPolicy(ss.snapshot())), "manual USB SE");
                        packet.put("se_usb_spatial_enabled", false);
                        mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                        ss.onSpatialChanged(mgr.externalSpatial());
                        ok(!ss.snapshot().switching && "AUTO_DEFER".equals(ss.spatialPolicy(ss.snapshot())),
                                "live disable clears pending SE");
                    }
                }
                int count = world.reloadPrepareCount();
                ss.reconcilePolicy();
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == count + 1 && ss.bypassUsbForNativeDolby(ss.snapshot()),
                        "live switch to native Dolby reselects active song");
                mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL);
                ss.reconcilePolicy();
                world.drainEventHandler();
                ok(ss.snapshot().actualFormat.mode == Mode.LOSSLESS && !ss.bypassUsbForNativeDolby(ss.snapshot()),
                        "live block restores stereo USB");
                packet.put("se_usb_spatial_enabled", true);
                mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(packet, 56));
                ss.reconcilePolicy();
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == count + 2 && "AUTO_PREFER".equals(ss.spatialPolicy(ss.snapshot())),
                        "SE on existing stereo path does not reload");
                mgr.updateUsb(false, UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL);
                ok(world.callGetHlsVariant(false) == 4, "non-USB device keeps native playback");
            }
        }

        private void testAtmosOnlyNativePreflight(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_RES_LOSSLESS", "AUTOMATIC", true);
            world.setDeviceCapabilities(true, false);
            Settings.Route only = Settings.defaults().stored(Settings.Scene.WIFI).toggle(Mode.ATMOS, true);
            Settings cfg = Settings.defaults().withSwitch(Settings.Feature.QUALITY, true)
                    .withRoute(Settings.Scene.WIFI, only)
                    .withRoute(Settings.Scene.CELLULAR, only.toggle(Mode.HIGH, true));
            Class<?> host = loader.loadClass("com.apple.android.music.util.AudioDeviceCapabilities");
            try (DolbyCapabilityManager mgr = DolbyCapabilityManager.forTesting(
                        new DolbyCapabilityManager.ReflectiveHostProbe(loader));
                 StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg, mgr)) {
                ss.start();
                for (boolean unknown : new boolean[]{false, true}) {
                    host.getField("probeFails").setBoolean(null, unknown);
                    mgr.onAudioRouteChanged();
                    ok(mgr.currentSnapshot().isUnknown() == unknown, "unavailable vs unknown capability");
                    ok("HIGH_RES_LOSSLESS".equals(world.callGetAudioQualitySetting()) && world.callIsLosslessEnabled(),
                            "unavailable Atmos-only must not lower the native quality ceiling or switch off lossless");
                    ok("AUTOMATIC".equals(world.callGetDolbyAtmosState()), "host space preference preserved");
                    for (boolean flag : new boolean[]{false, true}) {
                        ok(world.callGetHlsVariant(flag) == 3 && world.callGetPreferredVariant(flag) == 3,
                                "native streaming variants in both directions");
                    }
                    ok(!world.callShouldStreamHlsAlways()
                            && "cache".equals(world.callGetDedicateDownloadedPlaylist("cache", false)),
                            "automatic alone neither forces HLS nor evicts the cached playlist");
                    long id = unknown ? 206L : 205L;
                    world.playSong(id, world.newSongItem("20" + id, "Native", "Artist", false), world.allFiveFormats());
                    ok(ss.snapshot().controlMode == PlaybackSession.ControlMode.NATIVE
                            && ss.snapshot().actualFormat.mode == Mode.HI_RES && world.stopCount() == 0,
                            "native selection survives unavailable Atmos-only");
                }
                host.getField("probeFails").setBoolean(null, false);
                mgr.onAudioRouteChanged();
                world.setWifi(false);
                ok("HIGH_QUALITY".equals(world.callGetAudioQualitySetting()) && !world.callIsLosslessEnabled()
                        && world.callShouldStreamHlsAlways() && world.callGetDedicateDownloadedPlaylist("cache", false) == null,
                        "mixed cellular route still requests stereo and discovery");
                world.setWifi(true);
                ss.configure(true, true, false);
                ok(world.callShouldStreamHlsAlways() && world.callGetDedicateDownloadedPlaylist("cache", false) == null
                        && world.callIsLosslessEnabled(), "menu discovery stays independent of unavailable auto route");
                ok(ss.selectMode(ss.snapshot().sessionId, Mode.HIGH).isAccepted(), "manual stereo allowed");
                world.drainEventHandler();
                ok("HIGH_QUALITY".equals(world.callGetAudioQualitySetting()) && !world.callIsLosslessEnabled()
                        && world.callGetHlsVariant(false) == 1, "manual policy has priority over fallback");
                ss.configure(true, false, true);
                ok(world.callShouldStreamHlsAlways() && world.callGetDedicateDownloadedPlaylist("cache", false) == null
                        && "download".equals(world.callGetDedicateDownloadedPlaylist("download", true))
                        && world.callGetHlsVariant(false) == 3, "idle Sing can discover without mutating preferences");
                ss.setSingStereoOnly(true);
                ok("OFF".equals(world.callGetDolbyAtmosState()) && world.callGetPreferredVariant(true) == 2,
                        "active Sing guard keeps independent stereo policy");
                world.playSong(207L, world.newSongItem("2070", "Sing", "Artist", false), world.allFiveFormats());
                ok(ss.snapshot().actualFormat.mode == Mode.HI_RES && !ss.snapshot().automaticApplied,
                        "Sing can choose stereo without attributing it to the unavailable automatic route");
                ss.setSingStereoOnly(false);
                ss.configure(true, false, false);
                world.setDeviceCapabilities(true, true);
                mgr.onAudioRouteChanged();
                ok(world.callShouldStreamHlsAlways() && world.callGetHlsVariant(false) == 4
                        && "ALWAYS_ON".equals(world.callGetDolbyAtmosState()), "confirmed route resumes Atmos");
                world.playSong(208L, world.newSongItem("2080", "Atmos", "Artist", false), world.allFiveFormats());
                ok(ss.snapshot().automaticMode == Mode.ATMOS, "supported Atmos-only still selects Atmos");

                // End-to-end Issue #5R2 (native Atmos blocked during Sing, zero reloads) &
                // Issue #4R2 (preloaded stereo next track restores Atmos after Sing turns off).
                ss.configure(true, true, true);
                ss.setSingStereoOnly(true);
                world.drainEventHandler();
                int preparesBeforeBlocked = world.reloadPrepareCount();
                PlaybackSession.SwitchResult blockedAtmos = ss.selectMode(ss.snapshot().sessionId, Mode.ATMOS);
                world.drainEventHandler();
                ok(!blockedAtmos.isAccepted()
                        && blockedAtmos.status == PlaybackSession.SwitchResult.Status.MODE_UNAVAILABLE
                        && world.reloadPrepareCount() == preparesBeforeBlocked
                        && ss.snapshot().manualMode == null
                        && ss.snapshot().actualFormat.mode != Mode.ATMOS,
                        "Issue #5R2 host e2e: manual native Atmos rejected during Sing with zero reloads");
                Object nextAtmosSong = world.newSongItem("2081", "Next Atmos", "Artist", false);
                Mode preloadedMode = world.preloadPeriod(2081L, 9001L, nextAtmosSong, world.allFiveFormats());
                ok(preloadedMode != Mode.ATMOS, "next song preloaded stereo while Sing is ON");
                ss.setSingStereoOnly(false);
                world.drainEventHandler();
                world.switchCurrentItemWithoutReselect(2081L, nextAtmosSong, 0);
                world.drainEventHandler();
                ok(ss.snapshot().actualFormat != null && ss.snapshot().actualFormat.mode == Mode.ATMOS,
                        "Issue #4R2 host e2e: preloaded stereo song re-selects Dolby Atmos after Sing turned off");
                ss.configure(true, false, false);

                world.setDeviceCapabilities(false, true);
                ok("HIGH_RES_LOSSLESS".equals(world.callGetAudioQualitySetting())
                        && "AUTOMATIC".equals(world.callGetDolbyAtmosState()) && !world.callIsLosslessEnabled()
                        && world.callGetHlsVariant(false) == 3 && world.callGetPreferredVariant(true) == 3,
                        "disabled enhanced audio leaves native quality and variants despite native Dolby capability");
                ok(!world.callShouldStreamHlsAlways()
                        && "cache".equals(world.callGetDedicateDownloadedPlaylist("cache", false)),
                        "disabled enhanced audio alone does not force HLS or evict the manifest");
                world.playSong(209L, world.newSongItem("2090", "Enhanced off", "Artist", false), world.allFiveFormats());
                ok(ss.snapshot().controlMode == PlaybackSession.ControlMode.NATIVE
                        && ss.snapshot().actualFormat.mode == Mode.HIGH && world.stopCount() == 0,
                        "disabled enhanced audio preserves native stereo despite an Atmos candidate");

                world.setDeviceCapabilities(true, true);
                world.setEnhancedAudioProbeFails(true);
                ok("HIGH_RES_LOSSLESS".equals(world.callGetAudioQualitySetting()) && world.callIsLosslessEnabled()
                        && "AUTOMATIC".equals(world.callGetDolbyAtmosState())
                        && world.callGetHlsVariant(false) == 3 && world.callGetPreferredVariant(true) == 3
                        && !world.callShouldStreamHlsAlways()
                        && "cache".equals(world.callGetDedicateDownloadedPlaylist("cache", false)),
                        "failed enhanced-audio probe leaves all preflight calls native");
                world.setEnhancedAudioProbeFails(false);

                host.getField("routeBlocked").setBoolean(null, true);
                ok(!world.callShouldStreamHlsAlways() && world.callGetHlsVariant(false) == 3
                        && world.callIsLosslessEnabled(), "active selector can veto general device support");
                HostWorld other = new HostWorld(loader, rt);
                ok(other.callGetHlsVariant(false) != 4,
                        "foreign player context retains its native variant");
                ok(world.prefMutationCount() == 0 && cfg.effective(Settings.Scene.WIFI) == only,
                        "no host or saved-route mutation");
            } finally {
                host.getField("probeFails").setBoolean(null, false);
                host.getField("routeBlocked").setBoolean(null, false);
            }
        }

        private void testAtmosOnlyDownloadHooks(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            HostResolver resolver = new HostResolver(loader, List.of(), null, 1626L);
            var sel = resolver.resolveDownloadSelector();
            var flavor = resolver.resolveDownloadFlavor();
            var fmt = loader.loadClass("com.apple.android.music.playback.player.HlsFormat").getConstructor(String.class);
            Map<String, Object> offered = Map.of("atmos", fmt.newInstance("ec-3"), "stereo", fmt.newInstance("alac"));
            Settings.Route only = Settings.defaults().stored(Settings.Scene.DOWNLOAD).toggle(Mode.ATMOS, true);
            AtomicReference<Settings.Route> route = new AtomicReference<>(only);
            AtomicReference<Boolean> supported = new AtomicReference<>(false);
            try (DownloadPolicy dl = new DownloadPolicy(rt.contextProxy(), resolver, route::get, () -> {
                if (supported.get() == null) throw new IllegalStateException("unknown");
                return supported.get();
            })) {
                dl.install();
                for (int scenario = 0; scenario < 4; scenario++) {
                    // Unsupported, probe failure, supported, and mixed stereo on an unsupported route.
                    supported.set(scenario == 1 ? null : Boolean.valueOf(scenario == 2));
                    route.set(scenario == 3 ? only.toggle(Mode.LOSSLESS, true) : only);
                    boolean nativeOnly = scenario < 2;
                    Object quality = rt.dispatch(sel.qualityMethod, null, null, () -> sel.qualityMethod.invoke(null));
                    ok(quality.equals(nativeOnly ? 1 : 3), "download quality hook: " + scenario);
                    Object config = flavor.ctor.newInstance();
                    Object initial = flavor.audioFlavorField.get(config);
                    rt.dispatch(flavor.ctor, config, null, () -> null);
                    Object audio = flavor.audioFlavorField.get(config);
                    ok(nativeOnly ? audio == initial : List.of("HLS").equals(audio), "download flavor hook: " + scenario);
                    var original = new kotlin.Pair<>("native", 1);
                    Object result = rt.dispatch(sel.chooseMethod, null, new Object[]{quality, offered}, () -> original);
                    ok(nativeOnly ? result == original : result.equals(scenario == 2
                            ? new kotlin.Pair<>("atmos", 4) : new kotlin.Pair<>("stereo", 2)),
                            "download native proceed vs supported/mixed selection: " + scenario);
                }
            }
            try (DownloadPolicy dl = new DownloadPolicy(rt.contextProxy(), resolver, () -> only, () -> false, () -> true)) {
                dl.install();
                var forced = new kotlin.Pair<>("atmos", 4);
                Object result = rt.dispatch(sel.chooseMethod, null, new Object[]{3, offered}, () -> forced);
                ok(result.equals(new kotlin.Pair<>("stereo", 2)), "SE-only Dolby never written to download");
                Object missing = rt.dispatch(sel.chooseMethod, null, new Object[]{3, Map.of("atmos", offered.get("atmos"))},
                        () -> forced);
                ok(missing == null, "no eligible offline stereo never falls through to Dolby");
            }
            ok(rt.activeCount() == 0, "download hooks unregistered");
        }

        private void testManualAndRestoreNativeAndPauseSeekRepeatAndPreload(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);

            Settings base = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true);
            Settings.Route wifi = base.stored(Settings.Scene.WIFI)
                    .toggle(Mode.HI_RES, true).toggle(Mode.LOSSLESS, true);
            Settings cfg = base.withRoute(Settings.Scene.WIFI, wifi);

            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg);
            ss.start();

            Object song1 = world.newSongItem("3001", "Priority Song", "Artist", false);
            world.setPositionAndDuration(100L, 240_000L); // triggers ms-vs-us guard: 100*1000 < 240000
            world.playSong(301L, song1, world.allFiveFormats());

            PlaybackSession.Snapshot sAuto = ss.snapshot();
            ok(sAuto.automaticApplied && sAuto.automaticMode == Mode.HI_RES, "starts on AUTOMATIC HI_RES");
            long sid1 = sAuto.sessionId;

            // 1. Manual ATMOS overrides automatic; early-position ms-vs-us guard uses resetPosition=true (no seekTo)
            int preparesBefore = world.reloadPrepareCount();
            PlaybackSession.SwitchResult toAtmos = ss.selectMode(sid1, Mode.ATMOS);
            ok(toAtmos.status == PlaybackSession.SwitchResult.Status.APPLIED, "manual ATMOS accepted");
            world.drainEventHandler();
            ok(world.reloadPrepareCount() == preparesBefore + 1, "fresh PlaybackQueueMediaSource prepared");
            ok(world.lastPrepareResetPosition() == true && world.lastPrepareResetState() == false,
                    "early-position guard passes prepare(src, resetPosition=true, resetState=false)");
            ok(world.lastSeekToPosMs() == -1L, "no premature seekTo during pending prepare");
            PlaybackSession.Snapshot sAtmos = ss.snapshot();
            ok(sAtmos.sessionId == sid1, "sessionId stable after manual switch");
            ok(sAtmos.controlMode == PlaybackSession.ControlMode.MANUAL && sAtmos.manualMode == Mode.ATMOS,
                    "manual ATMOS active");
            ok(!sAtmos.automaticApplied && sAtmos.actualFormat.mode == Mode.ATMOS, "actual format ATMOS");

            // 2. Pause, resume, seek, and Play-Next timeline refresh all PRESERVE manual override
            world.setPositionAndDuration(30_000L, 240_000L);
            world.firePlayerStateChanged(false, 3); // pause
            world.firePlayerStateChanged(true, 3);  // resume
            world.firePositionDiscontinuity(1);     // seek
            world.fireTimelineChanged();            // e.g. Play Next added
            ok(ss.snapshot().sessionId == sid1 && ss.snapshot().manualMode == Mode.ATMOS,
                    "pause/resume/seek/timeline-refresh preserve manual override");

            // 3. Switch while PAUSED: normal position preserves position (resetPosition=false) and clears switching on STATE_READY
            world.firePlayerStateChanged(false, 3); // pause
            world.deferAudioFormatCallback = true;
            PlaybackSession.SwitchResult pausedSwitch = ss.selectMode(sid1, Mode.LOSSLESS);
            ok(pausedSwitch.status == PlaybackSession.SwitchResult.Status.APPLIED, "paused manual switch accepted");
            world.drainEventHandler();
            ok(world.lastPrepareResetPosition() == false && world.lastPrepareResetState() == false,
                    "normal-position reload passes prepare(src, resetPosition=false, resetState=false)");
            // Simulate ExoPlayer reaching STATE_READY while still paused (no onAudioInputFormatChanged yet)
            world.firePlayerStateChanged(false, 3);
            PlaybackSession.Snapshot pausedSnap = ss.snapshot();
            ok(!pausedSnap.switching, "paused switch clears switching on STATE_READY");
            ok(pausedSnap.actualFormat == null && pausedSnap.selectedFormat.mode == Mode.LOSSLESS,
                    "paused switch does not report the selected format before the renderer callback");
            world.deferAudioFormatCallback = false;
            world.firePlayerStateChanged(true, 3);

            // 4. "本次停止接管" (restoreNative) immediately bypasses automatic and restores native HIGH AAC!
            PlaybackSession.SwitchResult stopTakeover = ss.restoreNative(sid1);
            ok(stopTakeover.status == PlaybackSession.SwitchResult.Status.APPLIED, "restoreNative accepted");
            world.drainEventHandler();
            PlaybackSession.Snapshot sNative = ss.snapshot();
            ok(sNative.sessionId == sid1, "restoreNative keeps same sessionId");
            ok(sNative.controlMode == PlaybackSession.ControlMode.NATIVE_BYPASS, "controlMode NATIVE_BYPASS");
            ok(sNative.nativeBypassed && !sNative.automaticApplied, "nativeBypassed=true, automaticApplied=false");
            ok(sNative.actualFormat != null && sNative.actualFormat.mode == Mode.HIGH,
                    "restoreNative immediately restored native HIGH AAC");
            ok(!sNative.canRestoreNative(), "cannot restoreNative again while already bypassed");

            // 5. Subsequent manual switch AFTER "本次停止接管" STILL works!
            PlaybackSession.SwitchResult afterBypass = ss.selectMode(sid1, Mode.ATMOS);
            ok(afterBypass.status == PlaybackSession.SwitchResult.Status.APPLIED, "manual works after restoreNative");
            world.drainEventHandler();
            ok(ss.snapshot().controlMode == PlaybackSession.ControlMode.MANUAL
                    && ss.snapshot().manualMode == Mode.ATMOS
                    && !ss.snapshot().nativeBypassed, "manual ATMOS active again after restoreNative");

            // 6. Rapid double-switch: queued reload #1 is skipped as stale; reload #2 lands cleanly on EFFICIENT
            PlaybackSession.SwitchResult rapid1 = ss.selectMode(sid1, Mode.LOSSLESS);
            PlaybackSession.SwitchResult rapid2 = ss.selectMode(sid1, Mode.EFFICIENT);
            ok(rapid1.isAccepted() && rapid2.isAccepted(), "rapid switches accepted");
            int preparesBeforeRapid = world.reloadPrepareCount();
            world.drainEventHandler();
            ok(world.reloadPrepareCount() == preparesBeforeRapid + 1, "superseded reload skipped cleanly");
            ok(ss.snapshot().manualMode == Mode.EFFICIENT && ss.snapshot().actualFormat.mode == Mode.EFFICIENT,
                    "landed on latest rapid switch EFFICIENT");

            // 7. Preload next song (queueId=302) & preload repeat-one loop #2 (queueId=301, windowSeq=99):
            //    Neither inherits Song 1's MANUAL(EFFICIENT)!
            Object song2 = world.newSongItem("3002", "Preloaded Next", "Artist", false);
            Mode preloadedSong2Mode = world.preloadPeriod(302L, 50L, song2, List.of(world.fmtLossless(), world.fmtHigh()));
            ok(preloadedSong2Mode == Mode.LOSSLESS, "preloaded next song uses AUTOMATIC, not Song 1 manual override");
            ok(ss.snapshot().sessionId == sid1 && ss.snapshot().manualMode == Mode.EFFICIENT,
                    "preloading next song does not disturb active Song 1 session");

            Mode preloadedRepeatMode = world.preloadPeriod(301L, 99L, song1, world.allFiveFormats());
            ok(preloadedRepeatMode == Mode.HI_RES, "preloaded repeat-one loop #2 uses AUTOMATIC, not loop #1 manual override");

            // 8. Repeat-one transition (onPositionDiscontinuity(0) with SAME queueId=301) clears override & bumps sessionId!
            world.firePositionDiscontinuity(0);
            PlaybackSession.Snapshot sRepeat = ss.snapshot();
            ok(sRepeat.sessionId != sid1, "repeat-one bumped sessionId");
            ok(sRepeat.controlMode == PlaybackSession.ControlMode.AUTOMATIC && sRepeat.automaticMode == Mode.HI_RES,
                    "repeat-one cleared manual override and promoted preloaded loop #2");
            ok(ss.selectMode(sid1, Mode.ATMOS).status == PlaybackSession.SwitchResult.Status.STALE_SESSION,
                    "expired menu rejected after repeat-one");

            // 9. Advance to preloaded Song 2 -> promotes cached [LOSSLESS, HIGH] immediately!
            long sidRepeat = sRepeat.sessionId;
            world.switchCurrentItemWithoutReselect(302L, song2, 0);
            PlaybackSession.Snapshot sPromoted = ss.snapshot();
            ok(sPromoted.sessionId != sidRepeat && sPromoted.item.queueId == 302L, "advanced to Song 2");
            ok(sPromoted.availableModes.equals(List.of(Mode.LOSSLESS, Mode.HIGH)),
                    "promoted preloaded Song 2 real candidates");
            ok(sPromoted.automaticApplied && sPromoted.automaticMode == Mode.LOSSLESS,
                    "promoted preloaded Song 2 automatic state");

            // 10. Manual queue re-tap of the SAME song (ExoMediaPlayer.prepare(provider, 1, ...)) clears override!
            PlaybackSession.SwitchResult pinHigh = ss.selectMode(sPromoted.sessionId, Mode.HIGH);
            ok(pinHigh.isAccepted(), "manual HIGH on Song 2");
            world.drainEventHandler();
            long sidBeforeRetap = ss.snapshot().sessionId;
            ok(ss.snapshot().manualMode == Mode.HIGH, "Song 2 pinned to HIGH");
            world.externalRetapSameSong(302L, song2, List.of(world.fmtLossless(), world.fmtHigh()));
            PlaybackSession.Snapshot sAfterRetap = ss.snapshot();
            ok(sAfterRetap.sessionId != sidBeforeRetap, "manual re-tap bumped sessionId");
            ok(sAfterRetap.controlMode == PlaybackSession.ControlMode.AUTOMATIC
                    && sAfterRetap.automaticMode == Mode.LOSSLESS, "manual re-tap cleared override");

            ss.close();
        }

        private void testDownloadedLocalTracks(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("LOSSLESS", "OFF", true);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);

            // Automatic wants ATMOS only; downloaded local song has ONLY LOSSLESS -> must NOT be rejected!
            Settings cfg = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true)
                    .withRoute(Settings.Scene.WIFI, Settings.defaults().stored(Settings.Scene.WIFI).toggle(Mode.ATMOS, true));
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg);
            ss.start();

            Object localSingle = world.newSongItem("4001", "Local ALAC", "Artist", true);
            world.playSong(401L, localSingle, List.of(world.fmtLossless()));
            PlaybackSession.Snapshot snap1 = ss.snapshot();
            ok(snap1.item.downloaded, "local song flagged downloaded");
            ok(snap1.controlMode == PlaybackSession.ControlMode.NATIVE && !snap1.automaticApplied,
                    "downloaded song bypasses streaming automatic route");
            ok(snap1.availableModes.equals(List.of(Mode.LOSSLESS)),
                    "local single-track exposes only real local mode: " + snap1.availableModes);
            ok(world.stopCount() == 0, "downloaded song never rejected with NoTrackException");

            // Downloaded multi-track local HLS exposes only its real local tracks and allows switching
            Object localMulti = world.newSongItem("4002", "Local Multi", "Artist", true);
            world.playSong(402L, localMulti, List.of(world.fmtLossless(), world.fmtHigh()));
            PlaybackSession.Snapshot snap2 = ss.snapshot();
            ok(snap2.availableModes.equals(List.of(Mode.LOSSLESS, Mode.HIGH)),
                    "local multi-track exposes real local modes");
            PlaybackSession.SwitchResult sw = ss.selectMode(snap2.sessionId, Mode.HIGH);
            ok(sw.status == PlaybackSession.SwitchResult.Status.APPLIED, "local multi-track manual switch accepted");
            world.drainEventHandler();
            ok(ss.snapshot().actualFormat.mode == Mode.HIGH, "local multi-track switched to HIGH");

            ss.close();
        }

        private void testUnavailablePlayerStateAndReloadFailureRollback(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);

            Settings cfg = Settings.defaults()
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true);
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg);
            ss.start();

            Object song = world.newSongItem("5001", "Live/Failure Test", "Artist", false);
            world.playSong(501L, song, world.allFiveFormats());
            PlaybackSession.Snapshot ready = ss.snapshot();
            ok(ready.switchable, "ready song switchable");

            // 1. Live stream -> switchable == false, HOST_UNAVAILABLE
            world.setLiveStream(true);
            PlaybackSession.SwitchResult liveRes = ss.selectMode(ready.sessionId, Mode.LOSSLESS);
            ok(liveRes.status == PlaybackSession.SwitchResult.Status.HOST_UNAVAILABLE, "live stream rejected");
            ok(!ss.snapshot().switchable, "live stream snapshot not switchable");
            world.setLiveStream(false);

            // 2. Handler.post failure -> rollback cleanly, no pretended success
            world.failHandlerPost = true;
            PlaybackSession.SwitchResult postFail = ss.selectMode(ready.sessionId, Mode.LOSSLESS);
            ok(postFail.status == PlaybackSession.SwitchResult.Status.HOST_UNAVAILABLE, "post failure returns HOST_UNAVAILABLE");
            ok(ss.snapshot().controlMode == PlaybackSession.ControlMode.NATIVE && !ss.snapshot().switching,
                    "post failure rolled back state");
            world.failHandlerPost = false;

            // 3. ExoPlayer.prepare throws on player thread -> rollback cleanly
            world.failExoPrepare = true;
            PlaybackSession.SwitchResult prepReq = ss.selectMode(ready.sessionId, Mode.LOSSLESS);
            ok(prepReq.status == PlaybackSession.SwitchResult.Status.APPLIED, "dispatched reload");
            world.drainEventHandler();
            ok(rt.loggedErrors.size() == 1, "prepare failure logged once");
            ok(ss.snapshot().controlMode == PlaybackSession.ControlMode.NATIVE
                    && ss.snapshot().manualMode == null
                    && !ss.snapshot().switching, "prepare exception rolled back cleanly");
            world.failExoPrepare = false;

            // 4. Stop clears session
            world.fireStop();
            ok(!ss.snapshot().hasItem() && !ss.snapshot().switchable, "stop clears active session");

            ss.close();
        }

        private void testReviewSelectionAndWatchdogRegressions(ClassLoader loader) throws Throwable {
            // Regression #5: Repeat-one preload BEFORE reload executes, DURING replacement, and AFTER confirm.
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);
            Settings base = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true);
            Settings.Route wifi = base.stored(Settings.Scene.WIFI)
                    .toggle(Mode.HI_RES, true).toggle(Mode.LOSSLESS, true);
            Settings cfg = base.withRoute(Settings.Scene.WIFI, wifi);
            try (StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg)) {
                ss.start();
                Object song1 = world.newSongItem("9501", "Repeat Song", "Artist", false);
                world.playSong(9501L, song1, world.allFiveFormats());
                long sid = ss.snapshot().sessionId;
                ok(ss.snapshot().automaticMode == Mode.HI_RES, "R5: initial auto HI_RES");

                // (a) Preload repeat-one BEFORE reload handler runs -> must NOT inherit ATMOS or steal confirm!
                int preparesBefore = world.reloadPrepareCount();
                PlaybackSession.SwitchResult req = ss.selectMode(sid, Mode.ATMOS);
                ok(req.isAccepted() && ss.snapshot().switching, "R5a: manual ATMOS queued");
                Mode preBefore = world.preloadPeriod(9501L, 9901L, song1, world.allFiveFormats());
                ok(preBefore == Mode.HI_RES, "R5a: repeat preload before prepare keeps AUTOMATIC HI_RES, got " + preBefore);
                ok(ss.snapshot().switching, "R5a: queued reload stays pending after repeat preload");
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == preparesBefore + 1, "R5a: real host prepare executed once");
                ok(ss.snapshot().manualMode == Mode.ATMOS && ss.snapshot().actualFormat != null
                        && ss.snapshot().actualFormat.mode == Mode.ATMOS && !ss.snapshot().switching,
                        "R5a: current song switched to ATMOS");

                // (b) Preload repeat-one AFTER confirm (even while awaiting decoder format) -> isolated!
                world.deferAudioFormatCallback = true;
                int preparesB = world.reloadPrepareCount();
                ss.selectMode(sid, Mode.LOSSLESS);
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == preparesB + 1, "R5b: lossless prepare ran");
                Mode preAfter = world.preloadPeriod(9501L, 9902L, song1, world.allFiveFormats());
                ok(preAfter == Mode.HI_RES, "R5b: post-confirm repeat preload stays isolated at HI_RES");
                ok(ss.snapshot().manualMode == Mode.LOSSLESS && ss.snapshot().selectedFormat.mode == Mode.LOSSLESS,
                        "R5b: active selection preserved as LOSSLESS");
                world.deferAudioFormatCallback = false;
                world.fireAudioInputFormatChanged(9501L, world.fmtLossless());

                // (c) Timeout path when repeat preload happens before prepare and host NEVER executes prepare!
                ss.selectMode(sid, Mode.HIGH);
                Mode preHung = world.preloadPeriod(9501L, 9903L, song1, world.allFiveFormats());
                ok(preHung == Mode.HI_RES && ss.snapshot().switching, "R5c: hung reload still awaiting after preload");
                Field timerField = StreamSelection.class.getDeclaredField("hostReloadWatchdog");
                timerField.setAccessible(true);
                Object watchdogHandler = timerField.get(ss);
                watchdogHandler.getClass().getMethod("drain").invoke(watchdogHandler);
                ok(!ss.snapshot().switching && ss.snapshot().manualMode == null,
                        "R5c: watchdog still armed and expires hung reload cleanly");
                world.drainEventHandler();

                // (d) Regression #7: Reentrant nested reload MUST NOT have its 15s watchdog cancelled by outer!
                java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
                var sub = ss.addListener(x -> {
                    if (x.switching && once.compareAndSet(false, true)) ss.selectMode(sid, Mode.LOSSLESS);
                });
                ss.selectMode(sid, Mode.HIGH);
                sub.close();
                Field watchedField = StreamSelection.class.getDeclaredField("watchedReload");
                watchedField.setAccessible(true);
                ok(ss.snapshot().manualMode == Mode.LOSSLESS && ss.snapshot().switching
                        && watchedField.get(ss) != null,
                        "R7: outer stale request preserved inner LOSSLESS watchdog");
                // Drain watchdog to prove inner LOSSLESS expires cleanly if host never responds
                watchdogHandler.getClass().getMethod("drain").invoke(watchdogHandler);
                ok(!ss.snapshot().switching && watchedField.get(ss) == null,
                        "R7: inner watchdog fires and clears switching on host hang");
                // Delayed handler task from superseded/expired requests cannot resurrect switching
                world.drainEventHandler();
                ok(!ss.snapshot().switching, "R7: delayed handler after expiration stays settled");

                // Also verify normal host completion after nested reentrant reload lands on latest LOSSLESS
                once.set(false);
                var sub2 = ss.addListener(x -> {
                    if (x.switching && once.compareAndSet(false, true)) ss.selectMode(sid, Mode.LOSSLESS);
                });
                ss.selectMode(sid, Mode.HIGH);
                sub2.close();
                ok(watchedField.get(ss) != null, "R7b: inner watchdog armed");
                world.drainEventHandler();
                ok(!ss.snapshot().switching && ss.snapshot().actualFormat.mode == Mode.LOSSLESS
                        && watchedField.get(ss) == null,
                        "R7b: normal host completion lands on LOSSLESS and disarms watchdog");

                // Verify repeat-one loop transition promotes isolated AUTOMATIC HI_RES (no manual leak)
                world.preloadPeriod(9501L, 9999L, song1, world.allFiveFormats());
                world.firePositionDiscontinuity(0);
                ok(ss.snapshot().sessionId != sid && ss.snapshot().manualMode == null
                        && ss.snapshot().selectedFormat.mode == Mode.HI_RES,
                        "R5: next repeat-one iteration isolated from prior manual override");
            }

            // Regression #6: Preloaded Atmos next track must be reselected when USB switches to BLOCK_SPATIAL,
            // and preloaded stereo next track must upgrade when USB switches to SYSTEM_FALLBACK, while manual pins stay intact.
            FakeRuntime rt6 = new FakeRuntime(loader);
            HostWorld w6 = new HostWorld(loader, rt6);
            w6.setNativePrefs("HIGH_RES_LOSSLESS", "ALWAYS_ON", true);
            w6.setDeviceCapabilities(true, true);
            w6.setWifi(true);
            Settings.Route atmosFirst = Settings.defaults().stored(Settings.Scene.WIFI)
                    .toggle(Mode.ATMOS, true).toggle(Mode.LOSSLESS, true).toggle(Mode.HIGH, true);
            Settings cfg6 = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true)
                    .withRoute(Settings.Scene.WIFI, atmosFirst);
            Map<String, Object> pkt = new HashMap<>(Map.of("se_version", 2, "se_pid", 56, "se_ready", true,
                    "se_can_takeover", true, "se_native_dolby", "SUPPORTED", "se_usb_spatial_enabled", false,
                    "se_probe_track_id", "9601", "se_probe_status", "AVAILABLE"));
            var state = new java.util.concurrent.atomic.AtomicReference<>(
                    com.excent.audioenhancer.coordinator.PluginPolicyReducer.SingState.OFF);
            try (DolbyCapabilityManager mgr = DolbyCapabilityManager.forTesting(new DolbyCapabilityManager.ReflectiveHostProbe(loader));
                 StreamSelection ss = new StreamSelection(rt6.contextProxy(), () -> cfg6, mgr,
                         new java.util.concurrent.atomic.AtomicLong(), state::get)) {
                mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK);
                mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(pkt, 56));
                ss.start();
                Object curSong = w6.newSongItem("9601", "Current", "Singer", false);
                Object nextSong = w6.newSongItem("9602", "Next", "Singer", false);
                w6.playSong(9601L, curSong, w6.allFiveFormats());
                ok(ss.snapshot().actualFormat.mode == Mode.ATMOS && ss.bypassUsbForNativeDolby(ss.snapshot()),
                        "R6: current song starts on native Atmos under SYSTEM_FALLBACK");
                Mode preloadedNext = w6.preloadPeriod(9602L, 9100L, nextSong, w6.allFiveFormats());
                ok(preloadedNext == Mode.ATMOS, "R6: next song preloaded Atmos under SYSTEM_FALLBACK");

                // Switch USB policy to BLOCK_SPATIAL -> current song switches to stereo
                mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL);
                int initial = w6.reloadPrepareCount();
                ss.reconcilePolicy();
                state.set(com.excent.audioenhancer.coordinator.PluginPolicyReducer.SingState.TRANSITION);
                ss.reconcilePolicy();
                w6.drainEventHandler();
                ok(w6.reloadPrepareCount() == initial && !ss.snapshot().switching,
                        "transition supersedes pending USB repair without spending its budget");
                state.set(com.excent.audioenhancer.coordinator.PluginPolicyReducer.SingState.OFF);
                ss.reconcilePolicy();
                ss.reconcilePolicy();
                w6.drainEventHandler();
                ok(w6.reloadPrepareCount() == initial + 1, "repeated wakes produce one repair after handoff");
                ok(ss.snapshot().actualFormat.mode == Mode.LOSSLESS && !ss.bypassUsbForNativeDolby(ss.snapshot()),
                        "R6: current song moved to stereo on BLOCK_SPATIAL");

                // Advance to preloaded Atmos nextSong without host reselect -> bounded 1-shot reload fixes it!
                int reloadsBefore = w6.reloadPrepareCount();
                w6.switchCurrentItemWithoutReselect(9602L, nextSong, 0);
                w6.drainEventHandler();
                ok(w6.reloadPrepareCount() == reloadsBefore + 1,
                        "R6: promoted preloaded Atmos triggered exactly 1 bounded corrective reload");
                ok(ss.snapshot().selectedFormat.mode == Mode.LOSSLESS
                        && ss.snapshot().actualFormat.mode == Mode.LOSSLESS
                        && !ss.bypassUsbForNativeDolby(ss.snapshot())
                        && !ss.snapshot().switching,
                        "R6: promoted next song switched from blocked Atmos to LOSSLESS stereo");
                // Extra drain/timeline refresh must NOT loop reloads!
                w6.fireTimelineChanged();
                w6.drainEventHandler();
                ok(w6.reloadPrepareCount() == reloadsBefore + 1, "R6: bounded correction does not loop");

                // Reverse: preload third song as stereo under BLOCK_SPATIAL, unblock to SYSTEM_FALLBACK, promote!
                Object thirdSong = w6.newSongItem("9603", "Third", "Singer", false);
                Mode preThird = w6.preloadPeriod(9603L, 9101L, thirdSong, w6.allFiveFormats());
                ok(preThird == Mode.LOSSLESS, "R6b: third song preloaded stereo under BLOCK_SPATIAL");
                mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK);
                ss.reconcilePolicy();
                w6.drainEventHandler();
                int beforeThird = w6.reloadPrepareCount();
                w6.switchCurrentItemWithoutReselect(9603L, thirdSong, 0);
                w6.drainEventHandler();
                ok(w6.reloadPrepareCount() == beforeThird + 1
                        && ss.snapshot().actualFormat.mode == Mode.ATMOS
                        && ss.bypassUsbForNativeDolby(ss.snapshot()),
                        "R6b: promoted preloaded stereo upgrades to Atmos once under SYSTEM_FALLBACK");

                // The same target now has both Sing and USB constraints. Only Sing may claim it.
                state.set(com.excent.audioenhancer.coordinator.PluginPolicyReducer.SingState.ACTIVE);
                int beforeSing = w6.reloadPrepareCount();
                mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL);
                ss.reconcilePolicy();
                w6.drainEventHandler();
                ok(w6.reloadPrepareCount() == beforeSing, "USB waits for Sing to claim the stereo correction");
                var stale = ss.snapshot();
                ss.invalidateSelectionPolicy();
                ok(ss.correctSing(stale) == null, "obsolete stereo request cannot consume the new revision");
                var applied = ss.correctSing(ss.snapshot());
                ss.reconcilePolicy();
                w6.drainEventHandler();
                ok(applied != null && applied.isAccepted() && w6.reloadPrepareCount() == beforeSing + 1
                        && ss.snapshot().singStereoOnly && ss.snapshot().actualFormat.mode != Mode.ATMOS,
                        "one stereo repair satisfies Sing and blocked USB");
                state.set(com.excent.audioenhancer.coordinator.PluginPolicyReducer.SingState.OFF);
                mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK);
                ss.setSingStereoOnly(false);
                w6.drainEventHandler();

                // Manual stereo pin MUST NOT be overridden by USB policy reconciliation!
                long sid3 = ss.snapshot().sessionId;
                ss.selectMode(sid3, Mode.HIGH);
                w6.drainEventHandler();
                ok(ss.snapshot().manualMode == Mode.HIGH && ss.snapshot().actualFormat.mode == Mode.HIGH,
                        "R6c: manual stereo pin active");
                int beforePinCheck = w6.reloadPrepareCount();
                ss.reconcilePolicy();
                w6.fireTimelineChanged();
                w6.drainEventHandler();
                ok(w6.reloadPrepareCount() == beforePinCheck && ss.snapshot().manualMode == Mode.HIGH,
                        "R6c: manual stereo pin preserved with zero reloads");

                // Policy change while switching: BLOCK_SPATIAL arrives mid-reload to ATMOS -> settles to stereo!
                ss.selectMode(sid3, Mode.ATMOS);
                mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL);
                ss.reconcilePolicy(); // switching=true -> does not interrupt in-flight reload
                w6.drainEventHandler();
                ok(!ss.snapshot().switching && ss.snapshot().actualFormat.mode != Mode.ATMOS
                        && !ss.bypassUsbForNativeDolby(ss.snapshot()),
                        "R6d: mid-switch BLOCK_SPATIAL converges cleanly to stereo without Atmos leak");
            }
        }

        private void testPolicyCommitBoundaries(ClassLoader loader) throws Throwable {
            for (int scenario = 0; scenario <= 7; scenario++) {
                FakeRuntime rt = new FakeRuntime(loader);
                HostWorld host = new HostWorld(loader, rt);
                host.setNativePrefs("HIGH_RES_LOSSLESS", "ALWAYS_ON", true);
                host.setDeviceCapabilities(true, true);
                host.setWifi(true);
                var route = Settings.defaults().stored(Settings.Scene.WIFI)
                        .toggle(Mode.ATMOS, true).toggle(Mode.LOSSLESS, true).toggle(Mode.HIGH, true);
                var cfg = Settings.defaults().withSwitch(Settings.Feature.QUALITY, true)
                        .withSwitch(Settings.Feature.MENU, true).withSwitch(Settings.Feature.QUICK_MENU, true)
                        .withRoute(Settings.Scene.WIFI, route);
                var phase = new AtomicReference<>(SingState.OFF);
                var duringRead = new AtomicReference<Runnable>();
                try (var mgr = DolbyCapabilityManager.forTesting(new DolbyCapabilityManager.ReflectiveHostProbe(loader));
                     var ss = new StreamSelection(rt.contextProxy(), () -> {
                         var change = duringRead.getAndSet(null);
                         if (change != null) change.run();
                         return cfg;
                     }, mgr, new java.util.concurrent.atomic.AtomicLong(), phase::get)) {
                    mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK);
                    mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(Map.of(
                            "se_version", 2, "se_pid", 56, "se_ready", true, "se_can_takeover", true,
                            "se_native_dolby", "SUPPORTED", "se_usb_spatial_enabled", false,
                            "se_probe_track_id", "9601", "se_probe_status", "AVAILABLE"), 56));
                    ss.start();
                    host.playSong(9601L, host.newSongItem("9601", "Current", "Artist", false), host.allFiveFormats());
                    var next = host.newSongItem("9602", "Next", "Artist", false);
                    ok(host.preloadPeriod(9602L, 9100L, next, host.allFiveFormats()) == Mode.ATMOS
                            && ss.snapshot().isPlayingDolby(), "fixture starts with two Atmos periods");
                    int initial = host.reloadPrepareCount();
                    if (scenario < 2) {
                        var sing = new SingSessionStateMachine();
                        ok(ss.setSingStereoOnly(true).isAccepted(), "Sing initially allowed");
                        host.drainEventHandler();
                        phase.set(SingState.ACTIVE);
                        sing.enable();
                        sing.setSeparationActive(true);
                        sing.playback(false, true, false, ss.snapshot().sessionId);
                        if (scenario == 0) {
                            host.setLiveStream(true);
                            ss.selectMode(ss.snapshot().sessionId, Mode.HIGH);
                            host.setLiveStream(false);
                        }
                        initial = host.reloadPrepareCount();
                        host.switchCurrentItemWithoutReselect(9602L, next, 0);
                        var snap = ss.snapshot();
                        ok(snap.switchable == (scenario == 1) && sing.playback(snap.isPlayingDolby(),
                                snap.singStereoOnly, snap.switching, snap.sessionId) == SingSessionStateMachine.Playback.REQUIRE_STEREO,
                                "preloaded Dolby needs correction");
                        if (scenario == 1) duringRead.set(ss::invalidateSelectionPolicy);
                        var result = ss.correctSing(snap);
                        ok(result != null && result.status == PlaybackSession.SwitchResult.Status.APPLIED,
                                "fresh Sing correction after recovery or revision conflict");
                        sing.stereoDispatched(result.sessionId);
                        host.drainEventHandler();
                        var after = ss.snapshot();
                        ok(host.reloadPrepareCount() == initial + 1 && !after.isPlayingDolby() && after.singStereoOnly
                                && sing.playback(false, true, after.switching, after.sessionId) == SingSessionStateMachine.Playback.PUBLISH,
                                "one accepted reload keeps Sing active");
                        continue;
                    }
                    mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL);
                    if (scenario == 7) {
                        try (var hook = ss.addListener(s -> {
                            if (s.switching) mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK);
                        })) {
                            ss.reconcilePolicy();
                            host.drainEventHandler();
                            ok(host.reloadPrepareCount() == initial && !ss.snapshot().switching
                                    && ss.bypassUsbForNativeDolby(ss.snapshot()), "new policy wins at commit");
                        }
                        mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL);
                    }
                    if (scenario == 6) {
                        try (var hook = ss.addListener(s -> { if (s.switching) phase.set(SingState.TRANSITION); })) {
                            ss.reconcilePolicy();
                            host.drainEventHandler();
                            ok(phase.get() == SingState.TRANSITION && host.reloadPrepareCount() == initial
                                    && !ss.snapshot().switching && ss.snapshot().isPlayingDolby(),
                                    "transition at publication rolls back before host mutation");
                        }
                        phase.set(SingState.OFF);
                    }
                    ss.reconcilePolicy();
                    if (scenario == 2) {
                        for (int i = 1; i < 64; i++) ss.reconcilePolicy();
                        ok(((Deque<?>) HostWorld.getField(host.eventHandler, "queue")).size() == 1,
                                "64 callbacks must share one player wake");
                    } else if (scenario == 3) duringRead.set(ss::invalidateSelectionPolicy);
                    else if (scenario == 4) {
                        host.setLiveStream(true);
                        host.drainEventHandler();
                        host.setLiveStream(false);
                        host.firePlayerStateChanged(true, 3);
                    }
                    host.drainEventHandler();
                    ok(host.reloadPrepareCount() == initial + 1 && !ss.snapshot().switching
                            && ss.snapshot().actualFormat.mode == Mode.LOSSLESS && !ss.bypassUsbForNativeDolby(ss.snapshot()),
                            "USB repair converges after scenario " + scenario);
                    if (scenario == 5) {
                        mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK);
                        ss.reconcilePolicy();
                        duringRead.set(ss::invalidateSelectionPolicy);
                        host.drainEventHandler();
                        ok(host.reloadPrepareCount() == initial + 2 && ss.snapshot().isPlayingDolby()
                                && ss.bypassUsbForNativeDolby(ss.snapshot()), "fallback upgrade survives invalidation");
                    }
                }
            }
        }

        private void testDualTrackAndLateMetadataRegressions(ClassLoader loader) throws Throwable {
            // Borrowed scenario checklist (zero third-party code): dual-track handoff, same-song
            // wrapper replacement, duplicate repeat-queue entries with identical storeId, late
            // metadata arrival ("unknown" != "unavailable"), and Sing toggle during handoff.
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_RES_LOSSLESS", "ALWAYS_ON", true);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);
            Settings base = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true);
            Settings.Route wifi = base.stored(Settings.Scene.WIFI)
                    .toggle(Mode.ATMOS, true).toggle(Mode.HI_RES, true).toggle(Mode.LOSSLESS, true);
            Settings cfg = base.withRoute(Settings.Scene.WIFI, wifi);

            try (StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg)) {
                ss.start();
                ss.configure(true, true, true);

                // 1. Duplicate song queued back-to-back with fresh host wrapper object & identical storeId:
                //    storeId must NEVER alias playback-instance ownership or leak manual override!
                Object songWrap1 = world.newSongItem("4201", "Duplicate Song", "Artist", false);
                Object songWrap2 = world.newSongItem("4201", "Duplicate Song", "Artist", false);
                ok(songWrap1 != songWrap2, "And-Mix scenario 1: distinct host wrapper objects for same storeId");
                world.playSong(4201L, songWrap1, world.allFiveFormats());
                long sid1 = ss.snapshot().sessionId;
                ok(ss.selectMode(sid1, Mode.LOSSLESS).isAccepted(), "scenario 1: pin queue 4201 to LOSSLESS");
                world.drainEventHandler();
                ok(ss.snapshot().manualMode == Mode.LOSSLESS && ss.snapshot().actualFormat.mode == Mode.LOSSLESS,
                        "scenario 1: queue 4201 active on manual LOSSLESS");

                // Preload duplicate queue item 4202 (same storeId="4201", different queueItemId)
                Mode dupPreload = world.preloadPeriod(4202L, 9202L, songWrap2, world.allFiveFormats());
                ok(dupPreload == Mode.ATMOS, "scenario 1: duplicate song next queue item stays AUTOMATIC ATMOS");
                // Promote 4202 -> new sessionId, no leaked manual LOSSLESS, no stuck switching!
                world.switchCurrentItemWithoutReselect(4202L, songWrap2, 0);
                world.drainEventHandler();
                long sid2 = ss.snapshot().sessionId;
                ok(sid2 != sid1 && ss.snapshot().manualMode == null && !ss.snapshot().switching
                        && ss.snapshot().selectedFormat != null && ss.snapshot().selectedFormat.mode == Mode.ATMOS,
                        "scenario 1: promoted duplicate queue item starts fresh session on ATMOS");
                // Stale decoder format from outgoing 4201 MUST NOT populate or corrupt 4202!
                world.fireAudioInputFormatChanged(4201L, world.fmtHigh());
                ok(ss.snapshot().actualFormat == null && ss.snapshot().sessionId == sid2,
                        "scenario 1: stale outgoing format before incoming decoder cannot leak into 4202");
                world.fireAudioInputFormatChanged(4202L, world.fmtAtmos());
                world.fireAudioInputFormatChanged(4201L, world.fmtHigh());
                ok(ss.snapshot().actualFormat != null && ss.snapshot().actualFormat.mode == Mode.ATMOS
                        && ss.snapshot().sessionId == sid2,
                        "scenario 1: stale outgoing format after incoming decoder cannot corrupt 4202");
                ok(ss.selectMode(sid1, Mode.HIGH).status == PlaybackSession.SwitchResult.Status.STALE_SESSION,
                        "scenario 1: stale sessionId switch rejected cleanly");

                // 2. Late metadata arrival ("unknown" / blank metadata != "unavailable"):
                //    Item starts with blank storeId/title and deferred decoder format; settles cleanly when metadata arrives.
                world.deferAudioFormatCallback = true;
                Object lateBlank = world.newSongItem("", "", "", false);
                world.playSong(4301L, lateBlank, world.allFiveFormats());
                long sidLate = ss.snapshot().sessionId;
                ok(sidLate != sid2 && ss.snapshot().hasItem() && ss.snapshot().selectedFormat.mode == Mode.ATMOS
                        && !ss.snapshot().switching,
                        "scenario 2: blank/late metadata establishes valid session without stalling");
                world.deferAudioFormatCallback = false;
                world.fireAudioInputFormatChanged(4301L, world.fmtAtmos());
                world.fireTimelineChanged();
                ok(ss.snapshot().sessionId == sidLate && ss.snapshot().actualFormat != null
                        && ss.snapshot().actualFormat.mode == Mode.ATMOS,
                        "scenario 2: late format + timeline update settle cleanly on same session");

                // 3. Outgoing track tail -> incoming track promotion while toggling Sing ON and OFF mid-handoff:
                Object outTrack = world.newSongItem("6101", "Outgoing", "Artist", false);
                Object inTrack = world.newSongItem("6102", "Incoming", "Artist", false);
                world.playSong(6101L, outTrack, world.allFiveFormats());
                long outSid = ss.snapshot().sessionId;
                Mode preIn = world.preloadPeriod(6102L, 9612L, inTrack, world.allFiveFormats());
                ok(preIn == Mode.ATMOS, "scenario 3: incoming preloaded Atmos before Sing");

                // Toggle Sing ON while outgoing is finishing and incoming is preloaded Atmos
                ss.setSingStereoOnly(true);
                world.drainEventHandler();
                ok(ss.snapshot().actualFormat.mode != Mode.ATMOS && !ss.snapshot().switching,
                        "scenario 3: outgoing switched cleanly to stereo on Sing ON");

                // Promote incoming 6102 while Sing is ON -> bounded reselection moves it off preloaded Atmos to stereo!
                world.switchCurrentItemWithoutReselect(6102L, inTrack, 0);
                world.drainEventHandler();
                long inSid = ss.snapshot().sessionId;
                ok(inSid != outSid && !ss.snapshot().switching
                        && ss.snapshot().actualFormat != null && ss.snapshot().actualFormat.mode != Mode.ATMOS,
                        "scenario 3: promoted incoming track under Sing ON converges to stereo without freezing");

                // Stale outgoing events after handoff cannot corrupt incoming
                world.fireAudioInputFormatChanged(6101L, world.fmtAtmos());
                ok(ss.snapshot().actualFormat.mode != Mode.ATMOS && ss.snapshot().sessionId == inSid,
                        "scenario 3: stale outgoing Atmos event cannot mutate incoming stereo Sing track");

                // Toggle Sing OFF -> incoming restores Atmos cleanly
                ss.setSingStereoOnly(false);
                world.drainEventHandler();
                ok(ss.snapshot().sessionId == inSid && !ss.snapshot().switching
                        && ss.snapshot().actualFormat != null && ss.snapshot().actualFormat.mode == Mode.ATMOS,
                        "scenario 3: Sing OFF cleanly restores incoming track to Atmos");

                // 4. Downloaded Atmos song promoted while Sing is ON must not leave stale policy looping!
                Object dlTrack = world.newSongItem("6201", "Downloaded Atmos", "Artist", true);
                world.preloadPeriod(6201L, 9621L, dlTrack, world.allFiveFormats());
                ss.setSingStereoOnly(true);
                world.drainEventHandler();
                int preparesBeforeDl = world.reloadPrepareCount();
                world.switchCurrentItemWithoutReselect(6201L, dlTrack, 0);
                world.drainEventHandler();
                world.fireTimelineChanged();
                world.drainEventHandler();
                ok(world.reloadPrepareCount() == preparesBeforeDl,
                        "scenario 4: downloaded song does not loop no-op stale policy corrections");
                ss.setSingStereoOnly(false);
                world.drainEventHandler();
            }
        }

        private void testMissingHostReloadInterface(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);

            Settings cfg = Settings.defaults()
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true);
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg);
            ss.start();

            Object song = world.newSongItem("6001", "No Reload Host", "Artist", false);
            world.playSong(601L, song, world.allFiveFormats());

            PlaybackSession.Snapshot snap = ss.snapshot();
            ok(snap.hasItem() && snap.availableModes.size() == 5, "discovery still works without reload interface");
            ok(!snap.switchable, "switchable is false when host reload interface is missing");
            ok(snap.switchUnavailableReason != null && snap.switchUnavailableReason.contains("不支持切换音质"),
                    "concrete unavailable reason reported: " + snap.switchUnavailableReason);
            PlaybackSession.SwitchResult res = ss.selectMode(snap.sessionId, Mode.ATMOS);
            ok(res.status == PlaybackSession.SwitchResult.Status.HOST_UNAVAILABLE,
                    "selectMode returns HOST_UNAVAILABLE without pretending success");
            ok(ss.snapshot().controlMode == PlaybackSession.ControlMode.NATIVE, "state unmutated");

            ss.close();
        }

        private void testHlsCacheDedicatedPlaylistUnblocking(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNetworkReachable(true);

            // Inactive / unstarted: passes through unchanged
            ok("cached_high.m3u8".equals(world.callGetDedicateDownloadedPlaylist("cached_high.m3u8", false)),
                    "inactive plugin preserves dedicated cached playlist");

            Settings cfg = Settings.defaults().withSwitch(Settings.Feature.QUALITY, true);
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg);
            ss.start();

            // Online streaming with cached single-variant manifest -> unblocked (returns null)
            ok(world.callGetDedicateDownloadedPlaylist("cached_high.m3u8", false) == null,
                    "active plugin unblocks cached streaming single-variant playlist");

            // Offline download (hlsDownloadInfo.isValid() == true) -> preserved
            ok("offline_dl.m3u8".equals(world.callGetDedicateDownloadedPlaylist("offline_dl.m3u8", true)),
                    "active plugin preserves real offline download manifest");

            // Offline network conditions -> cached playlist preserved
            world.setNetworkReachable(false);
            ok("cached_high.m3u8".equals(world.callGetDedicateDownloadedPlaylist("cached_high.m3u8", false)),
                    "offline mode preserves cached playlist");
            world.setNetworkReachable(true);

            // After close(): restored to host behavior
            ss.close();
            ok("cached_high.m3u8".equals(world.callGetDedicateDownloadedPlaylist("cached_high.m3u8", false)),
                    "closing StreamSelection restores dedicated playlist behavior");
        }

        private void testOffFramePolicyHonorsManualAndNativeBypass(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);

            // 1. Menu-only mode (QUALITY OFF, QUICK_MENU ON)
            Settings menuOnly = Settings.defaults()
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true);
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> menuOnly);
            ss.start();

            Object song = world.newSongItem("7001", "OffFrame Song", "Artist", false);
            world.playSong(701L, song, world.allFiveFormats());
            PlaybackSession.Snapshot s1 = ss.snapshot();

            // Select MANUAL(HI_RES) and check BaseMediaPlayerContext getters OUTSIDE SelectionFrame (frame == null)
            ss.selectMode(s1.sessionId, Mode.HI_RES);
            ok("HIGH_RES_LOSSLESS".equals(world.callGetAudioQualitySetting()),
                    "off-frame menu-only manual HI_RES overrides audioQuality");
            ok("OFF".equals(world.callGetDolbyAtmosState()),
                    "off-frame menu-only manual HI_RES disables Atmos");
            ok(world.callIsLosslessEnabled(),
                    "off-frame menu-only manual HI_RES enables Lossless");
            ok(world.callGetHlsVariant(false) == 3 && world.callGetPreferredVariant(false) == 3,
                    "off-frame menu-only manual HI_RES returns variant 5");

            // Switch to MANUAL(ATMOS) and check off-frame getters
            world.drainEventHandler();
            ss.selectMode(s1.sessionId, Mode.ATMOS);
            ok("ALWAYS_ON".equals(world.callGetDolbyAtmosState()),
                    "off-frame menu-only manual ATMOS sets ALWAYS_ON");
            ok(world.callGetHlsVariant(false) == 4 && world.callGetPreferredVariant(true) == 4,
                    "off-frame menu-only manual ATMOS returns variant 4");
            world.drainEventHandler();
            ss.close();

            // 2. Auto + Menu mode: NATIVE_BYPASS must restore native prefs off-frame too!
            Settings autoPlusMenu = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true)
                    .withRoute(Settings.Scene.WIFI, Settings.defaults().stored(Settings.Scene.WIFI).toggle(Mode.HI_RES, true));
            StreamSelection ss2 = new StreamSelection(rt.contextProxy(), () -> autoPlusMenu);
            ss2.start();
            world.playSong(702L, song, world.allFiveFormats());
            PlaybackSession.Snapshot s2 = ss2.snapshot();
            ss2.restoreNative(s2.sessionId);
            ok("HIGH_QUALITY".equals(world.callGetAudioQualitySetting()),
                    "off-frame NATIVE_BYPASS returns native HIGH_QUALITY");
            ok("OFF".equals(world.callGetDolbyAtmosState()),
                    "off-frame NATIVE_BYPASS returns native OFF atmos");
            ok(!world.callIsLosslessEnabled(),
                    "off-frame NATIVE_BYPASS returns native lossless=false");
            world.drainEventHandler();
            ss2.close();
        }

        private void testLibraryStaleDownloadLocationNotMisclassified(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);

            Settings cfg = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withRoute(Settings.Scene.WIFI, Settings.defaults().stored(Settings.Scene.WIFI).toggle(Mode.LOSSLESS, true));
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg);
            ss.start();

            // Simulated LibraryMediaItem where isDownloadedAsset() returns true (non-empty stale downloadLocation),
            // but getDownloadMediaAssetType() == 0 (no actual downloaded file on disk).
            Object staleLibraryItem = world.newItemWithFlags("8001", "Stale DL", "Artist", 0, true);
            world.playSong(801L, staleLibraryItem, world.allFiveFormats());
            PlaybackSession.Snapshot snap = ss.snapshot();
            ok(!snap.item.downloaded, "dlType==0 item not misclassified as downloaded despite isDownloadedAsset()==true");
            ok(snap.controlMode == PlaybackSession.ControlMode.AUTOMATIC && snap.automaticMode == Mode.LOSSLESS,
                    "stale-download library song still receives automatic quality selection");

            Object realDownloaded = world.newItemWithFlags("8002", "Real DL", "Artist", 2, true);
            world.playSong(802L, realDownloaded, List.of(world.fmtHigh()));
            ok(ss.snapshot().item.downloaded && ss.snapshot().controlMode == PlaybackSession.ControlMode.NATIVE,
                    "dlType==2 item still treated as downloaded");

            ss.close();
        }

        private void testRendererFamilyAndCrossFadeGating(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);

            // Configure 3 renderers:
            //   r=0: SVAudioRendererV2 (AAC+ALAC), active (state=1)
            //   r=1: SVAudioRendererV2 (AAC+ALAC), idle (state=0)
            //   r=2: SVMediaCodecAudioRenderer (AAC+ATMOS), idle (state=0)
            world.configureThreeRenderers(1, 0, 0);

            Settings cfg = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true)
                    .withRoute(Settings.Scene.WIFI, Settings.defaults().stored(Settings.Scene.WIFI).toggle(Mode.HIGH, true));
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg);
            ss.start();

            Object song1 = world.newSongItem("9001", "Gapless AAC", "Artist", false);
            // Crossfade OFF: must keep SVAudioRendererV2 r=0 (neither idle r=1 nor SVMediaCodecAudioRenderer r=2 steals AAC!)
            world.setCrossFade(false, false);
            world.playSong(901L, song1, List.of(world.fmtHigh()));
            ok(world.lastSelectedRendererIndex() == 0,
                    "crossfade OFF keeps active SVAudioRendererV2 (0), got " + world.lastSelectedRendererIndex());

            // Crossfade ON: prefers idle same-family SVAudioRendererV2 r=1, NOT SVMediaCodecAudioRenderer r=2!
            world.configureThreeRenderers(1, 0, 0);
            world.setCrossFade(true, true);
            world.playSong(902L, song1, List.of(world.fmtHigh()));
            ok(world.lastSelectedRendererIndex() == 1,
                    "crossfade ON prefers idle SVAudioRendererV2 (1), got " + world.lastSelectedRendererIndex());

            // Crossfade ON when only SVMediaCodecAudioRenderer (r=2) is idle (r=0,1 both active): must NOT steal AAC!
            world.configureThreeRenderers(1, 1, 0);
            world.setCrossFade(true, true);
            world.playSong(903L, song1, List.of(world.fmtHigh()));
            ok(world.lastSelectedRendererIndex() == 0,
                    "crossfade ON never lets SVMediaCodecAudioRenderer steal AAC from SVAudioRendererV2, got " + world.lastSelectedRendererIndex());

            ss.close();
        }

        private void testZeroPeriodIdAndMissingCodecMetadataFallback(ClassLoader loader) throws Exception {
            FakeRuntime rt = new FakeRuntime(loader);
            HostWorld world = new HostWorld(loader, rt);
            world.setNativePrefs("HIGH_QUALITY", "OFF", false);
            world.setDeviceCapabilities(true, true);
            world.setWifi(true);

            Settings cfg = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withSwitch(Settings.Feature.MENU, true)
                    .withSwitch(Settings.Feature.QUICK_MENU, true)
                    .withRoute(Settings.Scene.WIFI, Settings.defaults().stored(Settings.Scene.WIFI).toggle(Mode.HIGH, true));
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> cfg);
            ss.start();

            // 1. Play HIGH AAC; suppress auto format callback, then deliver periodId=0L with bitrate=0 decoder Format
            world.deferAudioFormatCallback = true;
            Object song = world.newSongItem("9501", "Decoder Metadata Test", "Artist", false);
            world.playSong(951L, song, world.allFiveFormats());
            Object aacDecoderFmt = world.newCustomFormat("audio/mp4a-latm", null, 44100, 0, 0, 2);
            world.fireAudioInputFormatChanged(0L, aacDecoderFmt); // periodId == 0L!
            PlaybackSession.Snapshot snapAac = ss.snapshot();
            ok(snapAac.actualFormat != null && snapAac.actualFormat.mode == Mode.HIGH && snapAac.actualFormat.bitrate == 256000,
                    "periodId=0L fell back to live queueId and preserved selected AAC HIGH mode/bitrate");

            // 2. ALAC format with codecs == null (sampleMimeType == "audio/alac") classifies accurately
            Object alacNoCodec = world.newCustomFormat("audio/alac", null, 96000, 24, 0, 2);
            world.fireAudioInputFormatChanged(0L, alacNoCodec);
            ok(ss.snapshot().actualFormat != null && ss.snapshot().actualFormat.mode == Mode.HI_RES,
                    "audio/alac with null codecs classified as HI_RES");

            world.deferAudioFormatCallback = false;
            ss.close();
        }

        // ---------------------------------------------------------------------
        // Fake AM++ PluginContext / PluginHooks (runs inside ChildFirstLoader)
        // ---------------------------------------------------------------------
        private static final class FakeRuntime {
            final ClassLoader loader;
            final List<RegEntry> active = new ArrayList<>();
            final List<Integer> closeOrder = new ArrayList<>();
            final List<Integer> registerOrder = new ArrayList<>();
            final List<Throwable> loggedErrors = new ArrayList<>();
            int nextId = 1;
            int failOnRegistrationIndex = -1;
            boolean failStopClose;
            int registrationAttempts = 0;

            FakeRuntime(ClassLoader loader) {
                this.loader = loader;
            }

            static final class RegEntry {
                final int id;
                final Executable target;
                final boolean exclusive;
                dev.amenhancer.plugin.api.PluginInterceptor interceptor;
                final dev.amenhancer.plugin.api.PluginHook hook;
                final dev.amenhancer.plugin.api.PluginObserver observer;
                boolean closed;

                RegEntry(int id, Executable target, boolean exclusive,
                         dev.amenhancer.plugin.api.PluginHook hook,
                         dev.amenhancer.plugin.api.PluginObserver observer) {
                    this.id = id;
                    this.target = target;
                    this.exclusive = exclusive;
                    this.hook = hook;
                    this.observer = observer;
                }
            }

            int activeCount() { return active.size(); }

            boolean hasHookOn(String methodName) {
                for (RegEntry e : active) {
                    if (e.target.getName().equals(methodName)) return true;
                }
                return false;
            }

            boolean allHooksNonExclusive() {
                for (RegEntry e : active) {
                    if (e.hook != null && e.exclusive) return false;
                }
                return true;
            }

            boolean closedInReverseOrder() {
                if (closeOrder.size() != registerOrder.size()) return false;
                for (int i = 0; i < registerOrder.size(); i++) {
                    if (!registerOrder.get(registerOrder.size() - 1 - i).equals(closeOrder.get(i))) {
                        return false;
                    }
                }
                return true;
            }

            dev.amenhancer.plugin.api.PluginContext contextProxy() {
                dev.amenhancer.plugin.api.PluginHooks hooks = new TestPluginHooks() {
                    @Override
                    public dev.amenhancer.plugin.api.PluginRegistration observe(
                            Executable target, dev.amenhancer.plugin.api.PluginObserver observer) {
                        return register(target, false, null, observer);
                    }

                    @Override
                    public dev.amenhancer.plugin.api.PluginRegistration hook(
                            Executable target, boolean exclusive, dev.amenhancer.plugin.api.PluginHook hook) {
                        return register(target, exclusive, hook, null);
                    }
                    @Override public dev.amenhancer.plugin.api.PluginRegistration intercept(
                            Executable target, boolean exclusive, dev.amenhancer.plugin.api.PluginInterceptor callback) {
                        if (exclusive && !"F8.k".equals(target.getDeclaringClass().getName())) {
                            throw new AssertionError("exclusive selection");
                        }
                        var registration = register(target, exclusive, null, null);
                        active.get(active.size()-1).interceptor = callback;
                        return registration;
                    }
                };
                return (dev.amenhancer.plugin.api.PluginContext) Proxy.newProxyInstance(
                        loader,
                        new Class<?>[]{dev.amenhancer.plugin.api.PluginContext.class},
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "getHostClassLoader": return loader;
                                case "getHooks": return hooks;
                                case "getApplication": return loader.loadClass("android.app.Application").getDeclaredConstructor().newInstance();
                                case "getHostPackageName": return "com.apple.android.music";
                                case "getHostVersionName": return "7.0.3";
                                case "getHostVersionCode": return 1626L;
                                case "log":
                                    if (args != null && args.length >= 2 && args[1] instanceof Throwable) {
                                        loggedErrors.add((Throwable) args[1]);
                                    }
                                    return null;
                                case "onClose": return null;
                                default: return null;
                            }
                        });
            }

            private dev.amenhancer.plugin.api.PluginRegistration register(
                    Executable target, boolean exclusive,
                    dev.amenhancer.plugin.api.PluginHook hook,
                    dev.amenhancer.plugin.api.PluginObserver observer) {
                int idx = registrationAttempts++;
                if (failOnRegistrationIndex >= 0 && idx == failOnRegistrationIndex) {
                    throw new RuntimeException("injected hook failure at " + idx + " on " + target.getName());
                }
                RegEntry entry = new RegEntry(nextId++, target, exclusive, hook, observer);
                active.add(entry);
                registerOrder.add(entry.id);
                return () -> {
                    if (failStopClose && target.getName().equals("onPlayerError"))
                        throw new UnsatisfiedLinkError("synthetic unregister failure before removal");
                    if (!entry.closed) {
                        entry.closed = true;
                        active.remove(entry);
                        closeOrder.add(entry.id);
                    }
                };
            }

            @FunctionalInterface
            interface Body {
                Object run() throws Throwable;
            }

            Object dispatch(Executable target, Object receiver, Object[] args, Body body) throws Throwable {
                List<RegEntry> matched = new ArrayList<>();
                for (RegEntry e : new ArrayList<>(active)) {
                    if (e.target.equals(target)) matched.add(e);
                }
                Object[] effectiveArgs = args == null ? new Object[0] : args;
                if (matched.size() == 1 && matched.get(0).interceptor != null) {
                    return TestPluginHooks.invoke(matched.get(0).interceptor, target, receiver, effectiveArgs, body::run);
                }
                dev.amenhancer.plugin.api.PluginCall beforeCall =
                        new dev.amenhancer.plugin.api.PluginCall(target, receiver, effectiveArgs, null, null);
                for (RegEntry e : matched) {
                    if (e.observer != null) {
                        e.observer.before(new dev.amenhancer.plugin.api.PluginObservation(target, receiver, effectiveArgs, null, null));
                    } else if (e.hook != null) {
                        e.hook.before(beforeCall);
                        if (beforeCall.isOutcomeChanged()) break;
                    }
                }
                Object result;
                Throwable thrown;
                if (beforeCall.isOutcomeChanged()) {
                    result = beforeCall.getResult();
                    thrown = beforeCall.getThrowable();
                } else {
                    try {
                        result = body.run();
                        thrown = null;
                    } catch (Throwable t) {
                        result = null;
                        thrown = t;
                    }
                }
                dev.amenhancer.plugin.api.PluginCall afterCall =
                        new dev.amenhancer.plugin.api.PluginCall(target, receiver, effectiveArgs, result, thrown);
                for (int i = matched.size() - 1; i >= 0; i--) {
                    RegEntry e = matched.get(i);
                    if (e.observer != null) {
                        e.observer.after(new dev.amenhancer.plugin.api.PluginObservation(
                                target, receiver, effectiveArgs, afterCall.getResult(), afterCall.getThrowable()));
                    } else if (e.hook != null) {
                        e.hook.after(afterCall);
                    }
                }
                if (afterCall.getThrowable() != null) throw afterCall.getThrowable();
                return afterCall.getResult();
            }
        }

        // ---------------------------------------------------------------------
        // Simulated 1626 Apple Music + ExoPlayer world wired to FakeRuntime
        // ---------------------------------------------------------------------
        private static final class HostWorld {
            private static final String PLAY = "com.apple.android.music.playback.";
            private static final String EXO = "com.google.android.exoplayer2.";

            final ClassLoader loader;
            final FakeRuntime rt;
            final Object playerContext;
            final Object selector;
            final Object exoMediaPlayer;
            final Object innerPlayer;
            final Object eventHandler;
            final Map<Long, Object> itemsByQueueId = new HashMap<>();
            final Map<Long, List<Object>> formatsByQueueId = new HashMap<>();
            long windowSeqCounter = 1L;
            FakeRuntime.Body verifyNestedFrame;
            FakeRuntime.Body afterDefinitions;
            boolean preferAtmosRendererByDefault = false;
            boolean deferAudioFormatCallback = false;
            boolean failHandlerPost = false;
            boolean failExoPrepare = false;
            int lastRendererIdx = -1;
            int prepareCount = 0;
            boolean lastResetPosition = true;
            boolean lastResetState = true;
            long lastSeekPosMs = -1L;

            HostWorld(ClassLoader loader, FakeRuntime rt) throws Exception {
                this.loader = loader;
                this.rt = rt;
                this.playerContext = cls(PLAY + "player.BaseMediaPlayerContext").getDeclaredConstructor().newInstance();
                this.eventHandler = cls("android.os.Handler").getDeclaredConstructor().newInstance();
                this.innerPlayer = cls(EXO + "ExoPlayer").getDeclaredConstructor().newInstance();
                this.selector = cls(PLAY + "player.PlayerTrackSelector").getDeclaredConstructor().newInstance();
                this.exoMediaPlayer = cls(PLAY + "player.ExoMediaPlayer").getDeclaredConstructor().newInstance();

                // Wire Handler & ExoPlayer callbacks
                setField(eventHandler, "postGate", (Supplier<Boolean>) () -> !failHandlerPost);
                setField(innerPlayer, "prepareHook", (Consumer<Object[]>) this::onInnerExoPrepare);
                setField(innerPlayer, "seekHook", (Consumer<Object[]>) args -> lastSeekPosMs = (long) args[1]);

                // Wire renderers: 0 = SVAudioRendererV2 (AAC+ALAC), 1 = SVMediaCodecAudioRenderer (Atmos+AAC)
                Object r0 = cls("com.apple.android.music.playback.renderer.SVAudioRendererV2")
                        .getDeclaredConstructor(int.class, boolean.class, boolean.class)
                        .newInstance(1, true, false); // ALAC + AAC
                Object r1 = cls("com.apple.android.music.playback.renderer.SVMediaCodecAudioRenderer")
                        .getDeclaredConstructor(int.class, boolean.class, boolean.class)
                        .newInstance(1, false, true); // Atmos + AAC
                Object rendererArray = Array.newInstance(cls(EXO + "Renderer"), 2);
                Array.set(rendererArray, 0, r0);
                Array.set(rendererArray, 1, r1);

                Object audioCaps = cls(EXO + "audio.AudioCapabilities").getDeclaredConstructor().newInstance();
                setField(selector, "playerContext", playerContext);
                setField(selector, "player", exoMediaPlayer);
                setField(selector, "audioCapabilities", audioCaps);
                setField(selector, "renderers", rendererArray);
                setField(selector, "itemLookup", itemsByQueueId);

                setField(exoMediaPlayer, "player", innerPlayer);
                setField(exoMediaPlayer, "eventHandler", eventHandler);
                setField(exoMediaPlayer, "trackSelector", selector);
                setField(exoMediaPlayer, "mediaSource", new Object());
                setField(exoMediaPlayer, "playbackState", 3);
                setField(exoMediaPlayer, "playWhenReady", true);
                setField(exoMediaPlayer, "playbackWindowCount", 1);
                setField(exoMediaPlayer, "playbackWindowIndex", 0);
                setField(exoMediaPlayer, "playbackQueueId", -1L);
            }

            private Class<?> cls(String name) throws ClassNotFoundException {
                return Class.forName(name, true, loader);
            }

            private static void setField(Object target, String name, Object value) throws Exception {
                Class<?> c = target.getClass();
                while (c != null) {
                    try {
                        Field f = c.getDeclaredField(name);
                        f.setAccessible(true);
                        f.set(target, value);
                        return;
                    } catch (NoSuchFieldException ignored) {
                        c = c.getSuperclass();
                    }
                }
                throw new NoSuchFieldException(name);
            }

            private static Object getField(Object target, String name) throws Exception {
                Class<?> c = target.getClass();
                while (c != null) {
                    try {
                        Field f = c.getDeclaredField(name);
                        f.setAccessible(true);
                        return f.get(target);
                    } catch (NoSuchFieldException ignored) {
                        c = c.getSuperclass();
                    }
                }
                throw new NoSuchFieldException(name);
            }

            void setNativePrefs(String qualityName, String dolbyName, boolean lossless) throws Exception {
                Object q = cls(PLAY + "model.AudioQuality").getField(qualityName).get(null);
                Object d = cls(PLAY + "model.DolbyAtmosState").getField(dolbyName).get(null);
                setField(playerContext, "nativeQuality", q);
                setField(playerContext, "nativeAtmos", d);
                setField(playerContext, "nativeLossless", lossless);
            }

            void setDeviceCapabilities(boolean enhanced, boolean deviceAtmos) throws Exception {
                setField(playerContext, "enhancedAudio", enhanced);
                Field f = cls("com.apple.android.music.util.AudioDeviceCapabilities").getField("atmosAvailable");
                f.setBoolean(null, deviceAtmos);
            }

            void setEnhancedAudioProbeFails(boolean fails) throws Exception {
                setField(playerContext, "enhancedAudioProbeFails", fails);
            }

            void setWifi(boolean wifi) throws Exception {
                setField(playerContext, "wifi", wifi);
            }

            void setNetworkReachable(boolean reachable) throws Exception {
                setField(playerContext, "canMakeNetworkRequest", reachable);
            }

            void setCrossFade(boolean fadeEnabled, boolean crossFadeToNext) throws Exception {
                Object fc = getField(selector, "fadeControl");
                setField(fc, "crossFadeEnabled", fadeEnabled);
                setField(selector, "crossFadeToNext", crossFadeToNext);
            }

            void configureThreeRenderers(int s0, int s1, int s2) throws Exception {
                Object r0 = cls("com.apple.android.music.playback.renderer.SVAudioRendererV2")
                        .getDeclaredConstructor(int.class, boolean.class, boolean.class)
                        .newInstance(1, true, false);
                Object r1 = cls("com.apple.android.music.playback.renderer.SVAudioRendererV2")
                        .getDeclaredConstructor(int.class, boolean.class, boolean.class)
                        .newInstance(1, true, false);
                Object r2 = cls("com.apple.android.music.playback.renderer.SVMediaCodecAudioRenderer")
                        .getDeclaredConstructor(int.class, boolean.class, boolean.class)
                        .newInstance(1, false, true);
                setField(r0, "state", s0);
                setField(r1, "state", s1);
                setField(r2, "state", s2);
                Object arr = Array.newInstance(cls(EXO + "Renderer"), 3);
                Array.set(arr, 0, r0);
                Array.set(arr, 1, r1);
                Array.set(arr, 2, r2);
                setField(selector, "renderers", arr);
            }

            void setLiveStream(boolean live) throws Exception {
                setField(exoMediaPlayer, "currentWindowDynamic", live);
            }

            void setPositionAndDuration(long posMs, long durMs) throws Exception {
                setField(exoMediaPlayer, "currentPositionMs", posMs);
                setField(exoMediaPlayer, "durationMs", durMs);
            }

            int prefMutationCount() throws Exception {
                return (int) getField(playerContext, "prefMutations");
            }

            int stopCount() throws Exception {
                return (int) getField(exoMediaPlayer, "stopCount");
            }

            String lastToast() throws Exception {
                return (String) cls("android.widget.Toast").getField("lastMessage").get(null);
            }

            int lastSelectedRendererIndex() { return lastRendererIdx; }
            int reloadPrepareCount() { return prepareCount; }
            boolean lastPrepareResetPosition() { return lastResetPosition; }
            boolean lastPrepareResetState() { return lastResetState; }
            long lastSeekToPosMs() { return lastSeekPosMs; }

            @SuppressWarnings("unchecked")
            Object targetedFormatFor(String storeId) throws Exception {
                Map<Long, Object> map = (Map<Long, Object>) getField(selector, "targetedTrackFormat");
                return map.get(Long.parseLong(storeId));
            }

            boolean callShouldStreamHlsAlways() throws Throwable {
                Method m = cls(PLAY + "player.BaseMediaPlayerContext").getDeclaredMethod("shouldStreamHlsAlways");
                return (boolean) rt.dispatch(m, playerContext, new Object[0], () -> m.invoke(playerContext));
            }

            String callGetAudioQualitySetting() throws Throwable {
                Method m = cls(PLAY + "player.BaseMediaPlayerContext").getDeclaredMethod("getAudioQualitySetting");
                return String.valueOf(rt.dispatch(m, playerContext, new Object[0], () -> m.invoke(playerContext)));
            }

            String callGetDolbyAtmosState() throws Throwable {
                Method m = cls(PLAY + "player.BaseMediaPlayerContext").getDeclaredMethod("getDolbyAtmosState");
                return String.valueOf(rt.dispatch(m, playerContext, new Object[0], () -> m.invoke(playerContext)));
            }

            boolean callIsLosslessEnabled() throws Throwable {
                Method m = cls(PLAY + "player.BaseMediaPlayerContext").getDeclaredMethod("isLosslessEnabled");
                return (boolean) rt.dispatch(m, playerContext, new Object[0], () -> m.invoke(playerContext));
            }

            int callGetHlsVariant(boolean flag) throws Throwable {
                Method m = cls(PLAY + "player.BaseMediaPlayerContext").getDeclaredMethod("getHlsVariant", boolean.class);
                return (int) rt.dispatch(m, playerContext, new Object[]{flag}, () -> m.invoke(playerContext, flag));
            }

            int callGetPreferredVariant(boolean flag) throws Throwable {
                Method m = cls(PLAY + "player.BaseMediaPlayerContext").getDeclaredMethod("getPreferredVariant", boolean.class);
                return (int) rt.dispatch(m, playerContext, new Object[]{flag}, () -> m.invoke(playerContext, flag));
            }

            String callGetDedicateDownloadedPlaylist(String cachedManifest, boolean offlineDownload) throws Throwable {
                Object dlInfo = cls(PLAY + "util.HlsDownloadInfo")
                        .getDeclaredConstructor(String.class, boolean.class)
                        .newInstance(offlineDownload ? cachedManifest : null, offlineDownload);
                Object factory = cls(PLAY + "player.datasource.PlayerHlsDataSourceFactory")
                        .getDeclaredConstructor(cls(PLAY + "player.MediaPlayerContext"), String.class, cls(PLAY + "util.HlsDownloadInfo"))
                        .newInstance(playerContext, offlineDownload ? null : cachedManifest, dlInfo);
                Method m = factory.getClass().getDeclaredMethod("getDedicateDownloadedPlaylist");
                return (String) rt.dispatch(m, factory, new Object[0], () -> m.invoke(factory));
            }

            Object newSongItem(String storeId, String title, String artist, boolean downloaded) throws Exception {
                return newItemWithFlags(storeId, title, artist, downloaded ? 2 : 0, downloaded);
            }

            Object newItemWithFlags(String storeId, String title, String artist, int dlType, boolean downloadedFlag) throws Exception {
                return cls(PLAY + "model.PlayerMediaItem")
                        .getDeclaredConstructor(String.class, String.class, String.class, int.class, int.class, boolean.class)
                        .newInstance(storeId, title, artist, 1, dlType, downloadedFlag);
            }

            Object newCustomFormat(String mime, String codecs, int rate, int depth, int bitrate, int ch) throws Exception {
                return newFormat(mime, codecs, rate, depth, bitrate, ch);
            }

            Object fmtAtmos() throws Exception { return newFormat("audio/eac3-joc", "ec-3", 48000, 0, 768000, 6); }
            Object fmtHiRes() throws Exception { return newFormat("audio/alac", "alac", 192000, 24, 0, 2); }
            Object fmtLossless() throws Exception { return newFormat("audio/alac", "alac", 48000, 24, 0, 2); }
            Object fmtHigh() throws Exception { return newFormat("audio/mp4a-latm", "mp4a.40.2", 44100, 0, 256000, 2); }
            Object fmtEfficient() throws Exception { return newFormat("audio/mp4a-latm", "mp4a.40.5", 44100, 0, 64000, 2); }

            List<Object> allFiveFormats() throws Exception {
                return List.of(fmtAtmos(), fmtHiRes(), fmtLossless(), fmtHigh(), fmtEfficient());
            }

            private Object newFormat(String mime, String codecs, int rate, int depth, int bitrate, int ch) throws Exception {
                return cls(EXO + "Format")
                        .getDeclaredConstructor(String.class, String.class, int.class, int.class, int.class, int.class)
                        .newInstance(mime, codecs, rate, depth, bitrate, ch);
            }

            void playSong(long queueId, Object mediaItem, List<Object> formats) throws Exception {
                Throwable err = playSongCatchingError(queueId, mediaItem, formats);
                if (err != null) throw new RuntimeException("Unexpected playback error", err);
            }

            Throwable playSongCatchingError(long queueId, Object mediaItem, List<Object> formats) throws Exception {
                itemsByQueueId.put(queueId, mediaItem);
                formatsByQueueId.put(queueId, formats);
                Object qItem = cls(PLAY + "model.PlayerQueueItem")
                        .getDeclaredConstructor(long.class, cls(PLAY + "model.PlayerMediaItem"))
                        .newInstance(queueId, mediaItem);
                setField(exoMediaPlayer, "playbackQueueId", queueId);
                setField(exoMediaPlayer, "currentQueueItem", qItem);
                setField(exoMediaPlayer, "playbackState", 3);
                setField(exoMediaPlayer, "playbackWindowCount", 1);
                fireTimelineChanged();
                try {
                    Object chosenFmt = runSelectionPipeline(queueId, windowSeqCounter++, formats);
                    if (chosenFmt != null && !deferAudioFormatCallback) {
                        fireAudioInputFormatChanged(queueId, chosenFmt);
                    }
                    return null;
                } catch (Throwable err) {
                    if (cls(EXO + "ExoPlaybackException").isInstance(err)) {
                        firePlayerError(err);
                    }
                    return err;
                }
            }

            Mode preloadPeriod(long queueId, long windowSeq, Object mediaItem, List<Object> formats) throws Exception {
                itemsByQueueId.put(queueId, mediaItem);
                formatsByQueueId.put(queueId, formats);
                try {
                    Object chosen = runSelectionPipeline(queueId, windowSeq, formats);
                    return classifySimple(chosen);
                } catch (Throwable err) {
                    throw new RuntimeException("Preload selection failed", err);
                }
            }

            void switchCurrentItemWithoutReselect(long queueId, Object mediaItem, int reason) throws Exception {
                Object qItem = cls(PLAY + "model.PlayerQueueItem")
                        .getDeclaredConstructor(long.class, cls(PLAY + "model.PlayerMediaItem"))
                        .newInstance(queueId, mediaItem);
                setField(exoMediaPlayer, "playbackQueueId", queueId);
                setField(exoMediaPlayer, "currentQueueItem", qItem);
                firePositionDiscontinuity(reason);
            }

            void externalRetapSameSong(long queueId, Object mediaItem, List<Object> formats) throws Exception {
                try {
                    Method prep = cls(PLAY + "player.ExoMediaPlayer").getDeclaredMethod(
                            "prepare", cls(PLAY + "queue.PlaybackQueueItemProvider"), int.class, boolean.class, int.class);
                    Object provider = cls(PLAY + "queue.PlaybackQueueItemProvider").getDeclaredConstructor().newInstance();
                    rt.dispatch(prep, exoMediaPlayer, new Object[]{provider, 1, true, -1}, () -> null);

                    Method qc = cls(PLAY + "player.ExoMediaPlayer").getDeclaredMethod(
                            "onPlaybackQueueChanged", cls(PLAY + "queue.PlaybackQueueManager"), int.class);
                    Object qm = cls(PLAY + "queue.PlaybackQueueManager").getDeclaredConstructor().newInstance();
                    rt.dispatch(qc, exoMediaPlayer, new Object[]{qm, 1}, () -> null);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
                playSong(queueId, mediaItem, formats);
            }

            private void onInnerExoPrepare(Object[] args) {
                if (failExoPrepare) {
                    throw new RuntimeException("injected ExoPlayer.prepare failure");
                }
                prepareCount++;
                lastResetPosition = (boolean) args[1];
                lastResetState = (boolean) args[2];
                try {
                    long qid = (long) getField(exoMediaPlayer, "playbackQueueId");
                    List<Object> formats = formatsByQueueId.get(qid);
                    Object chosen = runSelectionPipeline(qid, windowSeqCounter++, formats);
                    if (chosen != null && !deferAudioFormatCallback) {
                        fireAudioInputFormatChanged(qid, chosen);
                    }
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }

            void drainEventHandler() throws Exception {
                Method drain = cls("android.os.Handler").getDeclaredMethod("drain");
                drain.invoke(eventHandler);
            }

            void fireAudioInputFormatChanged(long queueId, Object format) throws Exception {
                try {
                    Method m = cls(PLAY + "player.ExoMediaPlayer")
                            .getDeclaredMethod("onAudioInputFormatChanged", Object.class, cls(EXO + "Format"));
                    rt.dispatch(m, exoMediaPlayer, new Object[]{queueId, format}, () -> null);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }

            void fireRawAudioInputFormatChanged(long queueId, Object mediaItem, Object periodUid, Object format)
                    throws Exception {
                Object qItem = cls(PLAY + "model.PlayerQueueItem")
                        .getDeclaredConstructor(long.class, cls(PLAY + "model.PlayerMediaItem"))
                        .newInstance(queueId, mediaItem);
                setField(exoMediaPlayer, "playbackQueueId", queueId);
                setField(exoMediaPlayer, "currentQueueItem", qItem);
                setField(exoMediaPlayer, "playbackState", 3);
                try {
                    Method m = cls(PLAY + "player.ExoMediaPlayer")
                            .getDeclaredMethod("onAudioInputFormatChanged", Object.class, cls(EXO + "Format"));
                    rt.dispatch(m, exoMediaPlayer, new Object[]{periodUid, format}, () -> null);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }

            void firePositionDiscontinuity(int reason) throws Exception {
                try {
                    Method m = cls(PLAY + "player.ExoMediaPlayer").getDeclaredMethod("onPositionDiscontinuity", int.class);
                    rt.dispatch(m, exoMediaPlayer, new Object[]{reason}, () -> null);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }

            void fireTimelineChanged() throws Exception {
                try {
                    Method m = cls(PLAY + "player.ExoMediaPlayer").getDeclaredMethod("onTimelineChanged", cls(EXO + "Timeline"), int.class);
                    Object tl = cls(EXO + "Timeline").getDeclaredConstructor().newInstance();
                    rt.dispatch(m, exoMediaPlayer, new Object[]{tl, 0}, () -> null);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }

            void firePlayerStateChanged(boolean playWhenReady, int state) throws Exception {
                setField(exoMediaPlayer, "playWhenReady", playWhenReady);
                setField(exoMediaPlayer, "playbackState", state);
                try {
                    Method m = cls(PLAY + "player.ExoMediaPlayer").getDeclaredMethod("onPlayerStateChanged", boolean.class, int.class);
                    rt.dispatch(m, exoMediaPlayer, new Object[]{playWhenReady, state}, () -> null);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }

            void firePlayerError(Throwable exoPlaybackException) throws Exception {
                try {
                    Method m = cls(PLAY + "player.ExoMediaPlayer").getDeclaredMethod("onPlayerError", cls(EXO + "ExoPlaybackException"));
                    rt.dispatch(m, exoMediaPlayer, new Object[]{exoPlaybackException}, () -> null);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }

            void fireStop() throws Exception {
                try {
                    Method m = cls(PLAY + "player.ExoMediaPlayer").getDeclaredMethod("stop");
                    rt.dispatch(m, exoMediaPlayer, new Object[0], () -> m.invoke(exoMediaPlayer));
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }

            /**
             * Mirrors 1626 MappingTrackSelector.selectTracks -> PlayerTrackSelector.findRenderer ->
             * DefaultTrackSelector.selectAllTracks -> DefaultTrackSelector.selectTracks!
             */
            private Object runSelectionPipeline(long queueId, long windowSeq, List<Object> formats) throws Throwable {
                Class<?> fmtCls = cls(EXO + "Format");
                Object fmtArr = Array.newInstance(fmtCls, formats.size());
                for (int i = 0; i < formats.size(); i++) Array.set(fmtArr, i, formats.get(i));
                Object tg = cls(EXO + "source.TrackGroup").getDeclaredConstructor(fmtArr.getClass()).newInstance(fmtArr);
                Object tgArr = Array.newInstance(cls(EXO + "source.TrackGroup"), 1);
                Array.set(tgArr, 0, tg);
                Object tga = cls(EXO + "source.TrackGroupArray").getDeclaredConstructor(tgArr.getClass()).newInstance(tgArr);

                Object[] renderers = (Object[]) getField(selector, "renderers");
                Object caps = Array.newInstance(cls(EXO + "RendererCapabilities"), renderers.length);
                for (int i = 0; i < renderers.length; i++) Array.set(caps, i, renderers[i]);

                Object periodId = cls(EXO + "source.MediaSource$MediaPeriodId")
                        .getDeclaredConstructor(Object.class, long.class)
                        .newInstance(queueId, windowSeq);
                Object timeline = cls(EXO + "Timeline").getDeclaredConstructor().newInstance();

                Method mappingSelect = cls(EXO + "trackselection.MappingTrackSelector")
                        .getDeclaredMethod("selectTracks", caps.getClass(), tga.getClass(), periodId.getClass(), timeline.getClass());

                return rt.dispatch(mappingSelect, selector, new Object[]{caps, tga, periodId, timeline}, () -> {
                    if (verifyNestedFrame != null) {
                        FakeRuntime.Body frame = verifyNestedFrame;
                        verifyNestedFrame = null;
                        Object outer = frame.run();
                        if (outer == null) throw new AssertionError("missing outer selection frame");
                        RuntimeException expected = new IllegalStateException("nested selection failure");
                        try {
                            rt.dispatch(mappingSelect, selector, new Object[]{caps, tga, periodId, timeline}, () -> {
                                Object inner = frame.run();
                                if (inner == null || inner == outer) throw new AssertionError("frame not isolated");
                                throw expected;
                            });
                            throw new AssertionError("exception swallowed");
                        } catch (RuntimeException actual) {
                            if (actual != expected || frame.run() != outer) throw new AssertionError("outer frame lost");
                        }
                    }
                    // Step A: findRenderer maps the single HLS TrackGroup to ONE renderer
                    Method findRenderer = cls(PLAY + "player.PlayerTrackSelector")
                            .getDeclaredMethod("findRenderer", caps.getClass(), tg.getClass(), int[].class, boolean.class);
                    int defaultRenderer = preferAtmosRendererByDefault && renderers.length > 1 ? 1 : 0;
                    int[] rendererFormatSupports = new int[renderers.length];
                    int chosenRenderer = (int) rt.dispatch(findRenderer, selector,
                            new Object[]{caps, tg, rendererFormatSupports, false},
                            () -> defaultRenderer);

                    // Build MappedTrackInfo & support[][][] ONLY for the chosen renderer (just like real ExoPlayer!)
                    Object emptyTga = cls(EXO + "source.TrackGroupArray")
                            .getDeclaredConstructor(tgArr.getClass())
                            .newInstance(Array.newInstance(cls(EXO + "source.TrackGroup"), 0));
                    Object[] perRendererTga = new Object[renderers.length];
                    Arrays.fill(perRendererTga, emptyTga);
                    perRendererTga[chosenRenderer] = tga;
                    int[] rendererTypes = new int[renderers.length];
                    Arrays.fill(rendererTypes, 1);
                    Object mapped = cls(EXO + "trackselection.MappingTrackSelector$MappedTrackInfo")
                            .getDeclaredConstructor(int[].class, Array.newInstance(tga.getClass(), 0).getClass())
                            .newInstance(rendererTypes, toTypedArray(tga.getClass(), perRendererTga));

                    int[][][] support = new int[renderers.length][][];
                    Method supportsFmt = cls(EXO + "RendererCapabilities").getDeclaredMethod("supportsFormat", fmtCls);
                    for (int r = 0; r < renderers.length; r++) {
                        if (r != chosenRenderer) {
                            support[r] = new int[0][];
                        } else {
                            support[r] = new int[1][formats.size()];
                            for (int ti = 0; ti < formats.size(); ti++) {
                                support[r][0][ti] = (int) supportsFmt.invoke(renderers[r], formats.get(ti));
                            }
                        }
                    }

                    // Step B: DefaultTrackSelector.selectTracks -> selectAllTracks
                    Object params = cls(EXO + "trackselection.DefaultTrackSelector")
                            .getDeclaredMethod("getParameters").invoke(selector);
                    Method defaultSelect = cls(EXO + "trackselection.DefaultTrackSelector")
                            .getDeclaredMethod("selectTracks", mapped.getClass(), int[][][].class, int[].class, periodId.getClass());
                    Method selectAll = cls(EXO + "trackselection.DefaultTrackSelector")
                            .getDeclaredMethod("selectAllTracks", mapped.getClass(), int[][][].class, int[].class, params.getClass(), periodId.getClass());

                    Object pair = rt.dispatch(defaultSelect, selector,
                            new Object[]{mapped, support, new int[renderers.length], periodId},
                            () -> {
                                Object[] defs = (Object[]) rt.dispatch(selectAll, selector,
                                        new Object[]{mapped, support, new int[renderers.length], params, periodId},
                                        () -> nativeSelectAllTracks(renderers.length, chosenRenderer, tg, formats, support[chosenRenderer][0]));
                                FakeRuntime.Body interleave = afterDefinitions;
                                afterDefinitions = null;
                                if (interleave != null) interleave.run();
                                Object selArr = Array.newInstance(cls(EXO + "trackselection.TrackSelection"), defs.length);
                                for (int r = 0; r < defs.length; r++) {
                                    if (defs[r] != null) {
                                        Object g = getField(defs[r], "group");
                                        int[] tracks = (int[]) getField(defs[r], "tracks");
                                        Object ts = cls(EXO + "trackselection.TrackSelection")
                                                .getDeclaredConstructor(g.getClass(), int[].class)
                                                .newInstance(g, tracks);
                                        Array.set(selArr, r, ts);
                                    }
                                }
                                return cls("android.util.Pair")
                                        .getDeclaredConstructor(Object.class, Object.class)
                                        .newInstance(new Object[defs.length], selArr);
                            });

                    // Extract chosen format & renderer index from Pair.second
                    Object[] selections = (Object[]) getField(pair, "second");
                    for (int r = 0; r < selections.length; r++) {
                        if (selections[r] != null) {
                            lastRendererIdx = r;
                            return cls(EXO + "trackselection.TrackSelection")
                                    .getDeclaredMethod("getFormat", int.class).invoke(selections[r], 0);
                        }
                    }
                    return null;
                });
            }

            /** Native Apple Music selection simulation driven by (potentially hooked) BaseMediaPlayerContext methods. */
            private Object[] nativeSelectAllTracks(int rendererCount, int rendererIdx, Object tg, List<Object> formats, int[] sup) throws Throwable {
                String quality = callGetAudioQualitySetting();
                String atmosState = callGetDolbyAtmosState();
                boolean lossless = callIsLosslessEnabled();
                int bestIdx = -1;
                int bestRank = -1;
                for (int i = 0; i < formats.size(); i++) {
                    if ((sup[i] & 7) != 4) continue;
                    Mode m = classifySimple(formats.get(i));
                    if (m == null) continue;
                    int rank = -1;
                    if (m == Mode.ATMOS && "ALWAYS_ON".equals(atmosState)) rank = 100;
                    else if (m == Mode.HI_RES && lossless && "HIGH_RES_LOSSLESS".equals(quality)) rank = 90;
                    else if (m == Mode.LOSSLESS && lossless && ("LOSSLESS".equals(quality) || "HIGH_RES_LOSSLESS".equals(quality))) rank = 80;
                    else if (m == Mode.HIGH && ("HIGH_QUALITY".equals(quality) || "LOSSLESS".equals(quality) || "HIGH_RES_LOSSLESS".equals(quality))) rank = 50;
                    else if (m == Mode.EFFICIENT) rank = 20;
                    if (rank > bestRank) {
                        bestRank = rank;
                        bestIdx = i;
                    }
                }
                Object defArr = Array.newInstance(cls(EXO + "trackselection.TrackSelection$Definition"), rendererCount);
                if (bestIdx >= 0) {
                    Object def = cls(EXO + "trackselection.TrackSelection$Definition")
                            .getDeclaredConstructor(tg.getClass(), int[].class)
                            .newInstance(tg, new int[]{bestIdx});
                    Array.set(defArr, rendererIdx, def);
                }
                return (Object[]) defArr;
            }

            private Mode classifySimple(Object f) throws Exception {
                if (f == null) return null;
                String mime = (String) getField(f, "sampleMimeType");
                int rate = (int) getField(f, "sampleRate");
                int bps = (int) getField(f, "bitrate");
                if ("audio/eac3-joc".equals(mime)) return Mode.ATMOS;
                if ("audio/alac".equals(mime)) return rate > 48000 ? Mode.HI_RES : Mode.LOSSLESS;
                if ("audio/mp4a-latm".equals(mime)) return bps >= 256000 ? Mode.HIGH : Mode.EFFICIENT;
                return null;
            }

            private static Object toTypedArray(Class<?> componentType, Object[] items) {
                Object arr = Array.newInstance(componentType, items.length);
                for (int i = 0; i < items.length; i++) Array.set(arr, i, items[i]);
                return arr;
            }
        }
    }

    // -------------------------------------------------------------------------
    // In-memory Java compilation & Child-First ClassLoader
    // -------------------------------------------------------------------------
    private static final class ChildFirstLoader extends ClassLoader {
        private final Map<String, byte[]> generated;
        private final Map<String, Class<?>> loaded = new HashMap<>();

        ChildFirstLoader(Map<String, byte[]> generated, ClassLoader parent) {
            super(parent);
            this.generated = generated;
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> existing = loaded.get(name);
            if (existing != null) {
                if (resolve) resolveClass(existing);
                return existing;
            }
            byte[] gen = generated.get(name);
            if (gen != null) {
                Class<?> c = defineClass(name, gen, 0, gen.length);
                loaded.put(name, c);
                if (resolve) resolveClass(c);
                return c;
            }
            // Reload plugin classes + API interfaces + test runner inside this ClassLoader so nestmates & android.* stubs match!
            if (name.startsWith("com.excent.audioenhancer.")
                    || name.startsWith("dev.amenhancer.plugin.api.")) {
                String path = name.replace('.', '/') + ".class";
                try (var in = getParent().getResourceAsStream(path)) {
                    if (in != null) {
                        byte[] bytes = in.readAllBytes();
                        Class<?> c = defineClass(name, bytes, 0, bytes.length);
                        loaded.put(name, c);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
            return super.loadClass(name, resolve);
        }
    }

    private static Map<String, byte[]> compileInMemory(Map<String, String> sources) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("JDK compiler unavailable");
        Map<String, byte[]> out = new HashMap<>();
        StandardJavaFileManager std = compiler.getStandardFileManager(null, null, null);
        JavaFileManager fm = new ForwardingJavaFileManager<StandardJavaFileManager>(std) {
            @Override
            public JavaFileObject getJavaFileForOutput(Location loc, String className, JavaFileObject.Kind kind, FileObject sibling) {
                return new SimpleJavaFileObject(URI.create("mem:///" + className.replace('.', '/') + kind.extension), kind) {
                    @Override public OutputStream openOutputStream() {
                        return new ByteArrayOutputStream() {
                            @Override public void close() throws IOException {
                                super.close();
                                out.put(className, toByteArray());
                            }
                        };
                    }
                };
            }
        };
        List<JavaFileObject> units = new ArrayList<>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            units.add(new SimpleJavaFileObject(
                    URI.create("mem:///" + e.getKey().replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return e.getValue(); }
            });
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        Boolean ok = compiler.getTask(null, fm, diagnostics, List.of("--release", "17"), null, units).call();
        if (!Boolean.TRUE.equals(ok)) {
            StringBuilder sb = new StringBuilder("In-memory fake host compile failed:\n");
            for (Diagnostic<?> d : diagnostics.getDiagnostics()) sb.append(d).append('\n');
            throw new IllegalStateException(sb.toString());
        }
        return out;
    }

    /** Generates minimal 1626-mirrored host + non-throwing Android test stub sources. */
    private static Map<String, String> buildHostSources(boolean includeReloadClasses) {
        Map<String, String> s = new LinkedHashMap<>();
        // Non-throwing Android test stubs
        s.put("android.content.Context", "package android.content; public class Context {}");
        s.put("android.app.Application", "package android.app; public class Application extends android.content.Context {}");
        s.put("android.os.Looper", "package android.os; public class Looper { private static final Looper MAIN = new Looper(); public static Looper getMainLooper() { return MAIN; } }");
        s.put("android.os.Handler",
                "package android.os; import java.util.*; import java.util.function.Supplier;\n"
              + "public class Handler {\n"
              + "  private final Deque<Runnable> queue = new ArrayDeque<>();\n"
              + "  private final boolean immediate;\n"
              + "  public Supplier<Boolean> postGate = () -> true;\n"
              + "  public Handler() { this.immediate = false; }\n"
              + "  public Handler(Looper l) { this.immediate = true; }\n"
              + "  public boolean post(Runnable r) { if (!Boolean.TRUE.equals(postGate.get())) return false; if (immediate) { r.run(); } else { queue.addLast(r); } return true; }\n"
              + "  public boolean postDelayed(Runnable r, long delay) { queue.addLast(r); return true; }\n"
              + "  public void removeCallbacks(Runnable r) { queue.remove(r); }\n"
              + "  public void removeCallbacksAndMessages(Object token) { queue.clear(); }\n"
              + "  public void drain() { while (!queue.isEmpty()) queue.removeFirst().run(); }\n"
              + "}");
        s.put("android.widget.Toast",
                "package android.widget;\n"
              + "public class Toast {\n"
              + "  public static final int LENGTH_LONG = 1;\n"
              + "  public static String lastMessage = \"\";\n"
              + "  private final String msg;\n"
              + "  private Toast(String m) { this.msg = m; }\n"
              + "  public static Toast makeText(android.content.Context c, CharSequence text, int dur) { return new Toast(String.valueOf(text)); }\n"
              + "  public void show() { lastMessage = msg; }\n"
              + "}");
        s.put("android.util.Pair",
                "package android.util;\n"
              + "public class Pair<F, S> { public final F first; public final S second; public Pair(F f, S s) { first = f; second = s; } }");

        s.put("F8.k", """
                package F8;
                public final class k {
                    public static int f() { return 1; }
                    public static kotlin.Pair<?, ?> g(int quality, java.util.Map<?, ?> offered) { return null; }
                }
                """);
        s.put("z8.b", "package z8; public class b { public java.util.List<String> e = java.util.List.of(\"HQ\"); }");
        s.put("com.apple.android.music.playback.player.HlsFormat", """
                package com.apple.android.music.playback.player;
                public record HlsFormat(String getCodecs) {
                    public int getSampleRate() { return 48000; }
                    public int getBitrate() { return 768000; }
                    public String getAudioGroupId() { return null; }
                }
                """);

        // 1626 Apple Music playback model & utilities
        s.put("com.apple.android.music.playback.model.AudioQuality",
                "package com.apple.android.music.playback.model;\n"
              + "public enum AudioQuality {\n"
              + "  HIGH_EFFICIENCY(0), HIGH_QUALITY(1), LOSSLESS(2), HIGH_RES_LOSSLESS(3), DOLBY_ATMOS(4), DOLBY_AUDIO(5);\n"
              + "  private final int v; AudioQuality(int v) { this.v = v; } public int getValue() { return v; }\n"
              + "}");
        s.put("com.apple.android.music.playback.model.DolbyAtmosState",
                "package com.apple.android.music.playback.model; public enum DolbyAtmosState { OFF, AUTOMATIC, ALWAYS_ON }");
        s.put("com.apple.android.music.playback.player.AudioCodec",
                "package com.apple.android.music.playback.player; public final class AudioCodec { public static final String AUDIO_CODEC_ALAC = \"alac\"; }");
        s.put("com.google.android.exoplayer2.audio.AudioCapabilities",
                "package com.google.android.exoplayer2.audio; public class AudioCapabilities {}");
        s.put("com.apple.android.music.util.AudioDeviceCapabilities",
                "package com.apple.android.music.util;\n"
              + "import com.google.android.exoplayer2.audio.AudioCapabilities;\n"
              + "public final class AudioDeviceCapabilities {\n"
              + "  public static boolean atmosAvailable = true, probeFails, routeBlocked;\n"
              + "  public static boolean isDolbyAtmosAvailable() { if (probeFails) throw new IllegalStateException(); return atmosAvailable; }\n"
              + "  public static boolean isDolbyAtmosAvailable(AudioCapabilities c) { return !routeBlocked && isDolbyAtmosAvailable(); }\n"
              + "}");
        s.put("com.apple.android.music.playback.model.PlayerMediaItem",
                "package com.apple.android.music.playback.model;\n"
              + "public class PlayerMediaItem {\n"
              + "  private final String storeId, title, artist; private final int type, dlType; private final boolean downloaded;\n"
              + "  public PlayerMediaItem(String id, String t, String a, int type, int dl, boolean d) { storeId=id; title=t; artist=a; this.type=type; dlType=dl; downloaded=d; }\n"
              + "  public int getType() { return type; }\n"
              + "  public int getDownloadMediaAssetType() { return dlType; }\n"
              + "  public boolean isDownloadedAsset() { return downloaded; }\n"
              + "  public String getSubscriptionStoreId() { return storeId; }\n"
              + "  public String getPlaybackStoreId() { return storeId; }\n"
              + "  public String getTitle() { return title; }\n"
              + "  public String getArtistName() { return artist; }\n"
              + "}");
        s.put("com.apple.android.music.playback.model.PlayerQueueItem",
                "package com.apple.android.music.playback.model;\n"
              + "public class PlayerQueueItem {\n"
              + "  private final long id; private final PlayerMediaItem item;\n"
              + "  public PlayerQueueItem(long id, PlayerMediaItem item) { this.id = id; this.item = item; }\n"
              + "  public PlayerMediaItem getItem() { return item; }\n"
              + "  public long getPlaybackQueueId() { return id; }\n"
              + "}");
        s.put("com.apple.android.music.playback.queue.PlaybackQueueManager",
                "package com.apple.android.music.playback.queue; public class PlaybackQueueManager {}");
        s.put("com.apple.android.music.playback.queue.PlaybackQueueItemProvider",
                "package com.apple.android.music.playback.queue; public class PlaybackQueueItemProvider {}");

        s.put("com.apple.android.music.playback.player.MediaPlayerContext",
                "package com.apple.android.music.playback.player;\n"
              + "public interface MediaPlayerContext { boolean isLosslessEnabled(); boolean isAtmosEnabled(); }");
        s.put("com.apple.android.music.playback.player.BaseMediaPlayerContext",
                "package com.apple.android.music.playback.player;\n"
              + "import com.apple.android.music.playback.model.*;\n"
              + "public class BaseMediaPlayerContext implements MediaPlayerContext {\n"
              + "  public boolean wifi = true, enhancedAudio = true, nativeLossless = false, canMakeNetworkRequest = true;\n"
              + "  public AudioQuality nativeQuality = AudioQuality.HIGH_QUALITY;\n"
              + "  public DolbyAtmosState nativeAtmos = DolbyAtmosState.OFF;\n"
              + "  public int prefMutations = 0;\n"
              + "  public boolean isConnectedToWifi() { return wifi; }\n"
              + "  public boolean canMakeNetworkRequestWithCurrentConditions() { return canMakeNetworkRequest; }\n"
              + "  public boolean enhancedAudioProbeFails;\n"
              + "  public boolean isEnhancedAudioEnabled() { if (enhancedAudioProbeFails) throw new IllegalStateException(); return enhancedAudio; }\n"
              + "  public AudioQuality getAudioQualitySetting() { return nativeQuality; }\n"
              + "  public DolbyAtmosState getDolbyAtmosState() { return nativeAtmos; }\n"
              + "  public boolean isLosslessEnabled() { return nativeLossless && enhancedAudio; }\n"
              + "  public boolean isAtmosEnabled() { return nativeAtmos != DolbyAtmosState.OFF && enhancedAudio; }\n"
              + "  public boolean shouldStreamHlsAlways() { return false; }\n"
              + "  public int getHlsVariant(boolean flag) { return nativeQuality.getValue(); }\n"
              + "  public int getPreferredVariant(boolean flag) { return nativeQuality.getValue(); }\n"
              + "}");
        s.put("com.apple.android.music.playback.util.HlsDownloadInfo",
                "package com.apple.android.music.playback.util;\n"
              + "public class HlsDownloadInfo {\n"
              + "  private final String playlistManifest; private final boolean valid;\n"
              + "  public HlsDownloadInfo(String manifest, boolean valid) { this.playlistManifest = manifest; this.valid = valid; }\n"
              + "  public boolean isValid() { return valid; }\n"
              + "  public String getPlaylistManifest() { return playlistManifest; }\n"
              + "}");
        s.put("com.apple.android.music.playback.player.datasource.PlayerHlsDataSourceFactory",
                "package com.apple.android.music.playback.player.datasource;\n"
              + "import com.apple.android.music.playback.player.MediaPlayerContext;\n"
              + "import com.apple.android.music.playback.util.HlsDownloadInfo;\n"
              + "public final class PlayerHlsDataSourceFactory {\n"
              + "  private final MediaPlayerContext playerContext;\n"
              + "  private final String assetDownloadedName;\n"
              + "  private final HlsDownloadInfo hlsDownloadInfo;\n"
              + "  public PlayerHlsDataSourceFactory(MediaPlayerContext pc, String name, HlsDownloadInfo dl) {\n"
              + "    this.playerContext = pc; this.assetDownloadedName = name; this.hlsDownloadInfo = dl;\n"
              + "  }\n"
              + "  public String getDedicateDownloadedPlaylist() {\n"
              + "    return hlsDownloadInfo.isValid() ? hlsDownloadInfo.getPlaylistManifest() : assetDownloadedName;\n"
              + "  }\n"
              + "}");

        // ExoPlayer core & track selection types
        s.put("com.google.android.exoplayer2.Format",
                "package com.google.android.exoplayer2;\n"
              + "public class Format {\n"
              + "  public final String sampleMimeType, codecs; public final int sampleRate, bitDepth, bitrate, channelCount;\n"
              + "  public Format(String m, String c, int r, int d, int b, int ch) { sampleMimeType=m; codecs=c; sampleRate=r; bitDepth=d; bitrate=b; channelCount=ch; }\n"
              + "}");
        s.put("com.google.android.exoplayer2.Timeline", "package com.google.android.exoplayer2; public class Timeline {}");
        s.put("com.google.android.exoplayer2.RendererCapabilities",
                "package com.google.android.exoplayer2; public interface RendererCapabilities { int getTrackType(); int supportsFormat(Format f); }");
        s.put("com.google.android.exoplayer2.Renderer",
                "package com.google.android.exoplayer2;\n"
              + "public class Renderer implements RendererCapabilities {\n"
              + "  private final int type; private final boolean supportsAlac, supportsAtmos; public int state = 0;\n"
              + "  public Renderer(int t, boolean alac, boolean atmos) { type=t; supportsAlac=alac; supportsAtmos=atmos; }\n"
              + "  public int getTrackType() { return type; }\n"
              + "  public int getState() { return state; }\n"
              + "  public int supportsFormat(Format f) {\n"
              + "    if (\"audio/mp4a-latm\".equals(f.sampleMimeType)) return 4;\n"
              + "    if (\"audio/alac\".equals(f.sampleMimeType)) return supportsAlac ? 4 : 0;\n"
              + "    if (\"audio/eac3-joc\".equals(f.sampleMimeType)) return supportsAtmos ? 4 : 0;\n"
              + "    return 0;\n"
              + "  }\n"
              + "}");
        s.put("com.apple.android.music.playback.renderer.SVAudioRendererV2",
                "package com.apple.android.music.playback.renderer;\n"
              + "import com.google.android.exoplayer2.Renderer;\n"
              + "public final class SVAudioRendererV2 extends Renderer {\n"
              + "  public SVAudioRendererV2(int t, boolean alac, boolean atmos) { super(t, alac, atmos); }\n"
              + "}");
        s.put("com.apple.android.music.playback.renderer.SVMediaCodecAudioRenderer",
                "package com.apple.android.music.playback.renderer;\n"
              + "import com.google.android.exoplayer2.Renderer;\n"
              + "public final class SVMediaCodecAudioRenderer extends Renderer {\n"
              + "  public SVMediaCodecAudioRenderer(int t, boolean alac, boolean atmos) { super(t, alac, atmos); }\n"
              + "}");
        s.put("com.google.android.exoplayer2.AudioFadeControl",
                "package com.google.android.exoplayer2;\n"
              + "public class AudioFadeControl {\n"
              + "  public boolean crossFadeEnabled = false;\n"
              + "  public boolean isCrossFadeEnabled() { return crossFadeEnabled; }\n"
              + "}");
        s.put("com.google.android.exoplayer2.ExoPlaybackException",
                "package com.google.android.exoplayer2;\n"
              + "import java.io.IOException;\n"
              + "public class ExoPlaybackException extends Exception {\n"
              + "  private ExoPlaybackException(Throwable c) { super(c); }\n"
              + "  public static ExoPlaybackException createForSource(IOException e) { return new ExoPlaybackException(e); }\n"
              + "}");
        s.put("com.google.android.exoplayer2.source.TrackGroup",
                "package com.google.android.exoplayer2.source;\n"
              + "import com.google.android.exoplayer2.Format;\n"
              + "public class TrackGroup {\n"
              + "  private final Format[] formats; public final int length;\n"
              + "  public TrackGroup(Format[] fs) { formats = fs; length = fs.length; }\n"
              + "  public Format getFormat(int i) { return formats[i]; }\n"
              + "}");
        s.put("com.google.android.exoplayer2.source.TrackGroupArray",
                "package com.google.android.exoplayer2.source;\n"
              + "public class TrackGroupArray {\n"
              + "  private final TrackGroup[] groups; public final int length;\n"
              + "  public TrackGroupArray(TrackGroup[] gs) { groups = gs; length = gs.length; }\n"
              + "  public TrackGroup get(int i) { return groups[i]; }\n"
              + "}");
        s.put("com.google.android.exoplayer2.source.MediaSource",
                "package com.google.android.exoplayer2.source;\n"
              + "public interface MediaSource {\n"
              + "  class MediaPeriodId {\n"
              + "    public final Object periodUid; public final long windowSequenceNumber;\n"
              + "    public MediaPeriodId(Object uid, long seq) { periodUid = uid; windowSequenceNumber = seq; }\n"
              + "  }\n"
              + "}");
        s.put("com.google.android.exoplayer2.trackselection.TrackSelection",
                "package com.google.android.exoplayer2.trackselection;\n"
              + "import com.google.android.exoplayer2.Format; import com.google.android.exoplayer2.source.TrackGroup;\n"
              + "public class TrackSelection {\n"
              + "  public static class Definition { public final TrackGroup group; public final int[] tracks;\n"
              + "    public Definition(TrackGroup g, int[] t) { group = g; tracks = t; } }\n"
              + "  private final TrackGroup group; private final int[] tracks;\n"
              + "  public TrackSelection(TrackGroup g, int[] t) { group = g; tracks = t; }\n"
              + "  public int length() { return tracks.length; }\n"
              + "  public Format getFormat(int i) { return group.getFormat(tracks[i]); }\n"
              + "}");
        s.put("com.google.android.exoplayer2.trackselection.MappingTrackSelector",
                "package com.google.android.exoplayer2.trackselection;\n"
              + "import com.google.android.exoplayer2.*; import com.google.android.exoplayer2.source.*;\n"
              + "public class MappingTrackSelector {\n"
              + "  public static class MappedTrackInfo {\n"
              + "    private final int[] types; private final TrackGroupArray[] groups;\n"
              + "    public MappedTrackInfo(int[] t, TrackGroupArray[] g) { types = t; groups = g; }\n"
              + "    public int getRendererType(int r) { return types[r]; }\n"
              + "    public TrackGroupArray getTrackGroups(int r) { return groups[r]; }\n"
              + "  }\n"
              + "  public Object selectTracks(RendererCapabilities[] c, TrackGroupArray g, MediaSource.MediaPeriodId p, Timeline t) { return null; }\n"
              + "}");
        s.put("com.google.android.exoplayer2.trackselection.DefaultTrackSelector",
                "package com.google.android.exoplayer2.trackselection;\n"
              + "import android.util.Pair; import com.google.android.exoplayer2.Format; import com.google.android.exoplayer2.source.MediaSource;\n"
              + "public class DefaultTrackSelector extends MappingTrackSelector {\n"
              + "  public static class Parameters {\n"
              + "    public boolean exceedAudioConstraintsIfNecessary = false;\n"
              + "    public boolean getRendererDisabled(int r) { return false; }\n"
              + "  }\n"
              + "  public static class AudioTrackScore {\n"
              + "    public final boolean isWithinConstraints;\n"
              + "    public AudioTrackScore(Format f, Parameters p, int support) { isWithinConstraints = (support & 7) == 4; }\n"
              + "  }\n"
              + "  private final Parameters params = new Parameters();\n"
              + "  public Parameters getParameters() { return params; }\n"
              + "  public TrackSelection.Definition[] selectAllTracks(MappedTrackInfo m, int[][][] s, int[] f, Parameters p, MediaSource.MediaPeriodId id) { return new TrackSelection.Definition[0]; }\n"
              + "  public Pair<Object[], TrackSelection[]> selectTracks(MappedTrackInfo m, int[][][] s, int[] f, MediaSource.MediaPeriodId id) { return null; }\n"
              + "}");
        s.put("com.apple.android.music.playback.player.PlayerTrackSelector",
                "package com.apple.android.music.playback.player;\n"
              + "import com.apple.android.music.playback.model.PlayerMediaItem;\n"
              + "import com.apple.android.music.util.AudioDeviceCapabilities;\n"
              + "import com.google.android.exoplayer2.*; import com.google.android.exoplayer2.audio.AudioCapabilities;\n"
              + "import com.google.android.exoplayer2.source.*; import com.google.android.exoplayer2.trackselection.DefaultTrackSelector;\n"
              + "import java.util.*;\n"
              + "public class PlayerTrackSelector extends DefaultTrackSelector {\n"
              + "  public MediaPlayerContext playerContext;\n"
              + "  public Map<Long, Format> targetedTrackFormat = new HashMap<>();\n"
              + "  public Object player;\n"
              + "  public AudioCapabilities audioCapabilities;\n"
              + "  public Renderer[] renderers;\n"
              + "  public AudioFadeControl fadeControl = new AudioFadeControl();\n"
              + "  public boolean crossFadeToNext = false;\n"
              + "  public Map<Long, Object> itemLookup = new HashMap<>();\n"
              + "  public boolean shouldCrossFadeToNextItem() { return crossFadeToNext; }\n"
              + "  public static boolean isAac(Format f) { return \"audio/mp4a-latm\".equals(f.sampleMimeType); }\n"
              + "  public static boolean isAlac(Format f) { return \"audio/alac\".equals(f.sampleMimeType); }\n"
              + "  public boolean isDolbyAtmosStream(Format f) { return \"audio/eac3-joc\".equals(f.sampleMimeType); }\n"
              + "  public boolean isDolbyAtmosEnabled() { return playerContext.isAtmosEnabled() && AudioDeviceCapabilities.isDolbyAtmosAvailable(audioCapabilities); }\n"
              + "  public PlayerMediaItem getCurrentItem(MediaSource.MediaPeriodId id) { return (PlayerMediaItem) itemLookup.get(id.periodUid); }\n"
              + "  public long parseLong(String v) { return Long.parseLong(v); }\n"
              + "  public int findRenderer(RendererCapabilities[] c, TrackGroup g, int[] f, boolean b) { return 0; }\n"
              + "}");
        s.put("com.google.android.exoplayer2.ExoPlayer",
                "package com.google.android.exoplayer2;\n"
              + "import com.google.android.exoplayer2.source.MediaSource; import java.util.function.Consumer;\n"
              + "public class ExoPlayer {\n"
              + "  public Consumer<Object[]> prepareHook;\n"
              + "  public Consumer<Object[]> seekHook;\n"
              + "  public void prepare(MediaSource src, boolean resetPos, boolean resetState) { if (prepareHook != null) prepareHook.accept(new Object[]{src, resetPos, resetState}); }\n"
              + "  public void seekTo(int w, long posMs) { if (seekHook != null) seekHook.accept(new Object[]{w, posMs}); }\n"
              + "}");

        // Reload collaborator classes (optionally omitted to test missing host switch interface!)
        s.put("com.apple.android.music.playback.player.datasource.PlayerDataSourceFactory",
                "package com.apple.android.music.playback.player.datasource; public class PlayerDataSourceFactory {}");
        s.put("com.apple.android.music.playback.player.mediasource.PlaybackAssetRequestManager",
                "package com.apple.android.music.playback.player.mediasource; public class PlaybackAssetRequestManager {}");
        s.put("com.apple.android.music.playback.player.PlayerMediaItemPositionProvider",
                "package com.apple.android.music.playback.player; public interface PlayerMediaItemPositionProvider {}");
        s.put("com.apple.android.music.playback.player.PlaybackEventControl",
                "package com.apple.android.music.playback.player; public class PlaybackEventControl {}");
        s.put("com.apple.android.music.playback.player.MediaPlayer",
                "package com.apple.android.music.playback.player; public interface MediaPlayer { interface ListenerDelegate {} }");
        s.put("com.apple.android.music.playback.player.mediasource.MediaSourcePrepareListener",
                "package com.apple.android.music.playback.player.mediasource; public interface MediaSourcePrepareListener {}");
        s.put("com.google.android.exoplayer2.drm.appledrm.DrmManager",
                "package com.google.android.exoplayer2.drm.appledrm; public class DrmManager {}");
        if (includeReloadClasses) {
            s.put("com.apple.android.music.playback.player.mediasource.PlaybackQueueMediaSource",
                    "package com.apple.android.music.playback.player.mediasource;\n"
                  + "import com.apple.android.music.playback.player.*;\n"
                  + "import com.apple.android.music.playback.player.datasource.PlayerDataSourceFactory;\n"
                  + "import com.apple.android.music.playback.queue.PlaybackQueueManager;\n"
                  + "import com.google.android.exoplayer2.drm.appledrm.DrmManager;\n"
                  + "import com.google.android.exoplayer2.source.MediaSource;\n"
                  + "public class PlaybackQueueMediaSource implements MediaSource {\n"
                  + "  public final PlayerMediaItemPositionProvider positionProvider;\n"
                  + "  public PlaybackQueueMediaSource(PlaybackQueueManager qm, PlayerDataSourceFactory dsf,\n"
                  + "      PlaybackAssetRequestManager arm, PlayerMediaItemPositionProvider pp, int state,\n"
                  + "      PlaybackEventControl ec, MediaPlayer.ListenerDelegate ld, MediaSourcePrepareListener pl, DrmManager dm) {\n"
                  + "    this.positionProvider = pp;\n"
                  + "  }\n"
                  + "}");
        }
        s.put("com.apple.android.music.playback.player.ExoMediaPlayer",
                "package com.apple.android.music.playback.player;\n"
              + "import android.os.Handler; import com.apple.android.music.playback.model.PlayerQueueItem;\n"
              + "import com.apple.android.music.playback.player.datasource.PlayerDataSourceFactory;\n"
              + "import com.apple.android.music.playback.player.mediasource.*;\n"
              + "import com.apple.android.music.playback.queue.*;\n"
              + "import com.google.android.exoplayer2.*; import com.google.android.exoplayer2.drm.appledrm.DrmManager;\n"
              + "public class ExoMediaPlayer implements MediaSourcePrepareListener {\n"
              + "  public static class ListenerDelegateImpl implements MediaPlayer.ListenerDelegate {\n"
              + "    public ListenerDelegateImpl(ExoMediaPlayer a, ExoMediaPlayer b) {}\n"
              + "  }\n"
              + "  public long playbackQueueId = -1L;\n"
              + "  public int playbackWindowIndex = 0, playbackWindowCount = 0, playbackState = 1;\n"
              + "  public boolean playWhenReady = false, currentWindowDynamic = false;\n"
              + "  public PlayerQueueItem currentQueueItem, nextItem;\n"
              + "  public int getNextItemIndex() { return nextItem == null ? -1 : 5; }\n"
              + "  public PlayerQueueItem getQueueItemAtIndex(int i) { return i == 5 ? nextItem : null; }\n"
              + "  public ExoPlayer player;\n"
              + "  public Object mediaSource;\n"
              + "  public Handler eventHandler;\n"
              + "  public PlayerTrackSelector trackSelector;\n"
              + "  public PlaybackQueueManager playbackQueueManager = new PlaybackQueueManager();\n"
              + "  public PlayerDataSourceFactory dataSourceFactory = new PlayerDataSourceFactory();\n"
              + "  public PlaybackAssetRequestManager assetRequestManager = new PlaybackAssetRequestManager();\n"
              + "  public PlaybackEventControl playbackEventControl = new PlaybackEventControl();\n"
              + "  public DrmManager drmManager = new DrmManager();\n"
              + "  public long currentPositionMs = 5000L, durationMs = 240000L;\n"
              + "  public int stopCount = 0;\n"
              + "  public static int convertPlayerState(int state, boolean ready) { return state; }\n"
              + "  public long getCurrentPosition() { return currentPositionMs; }\n"
              + "  public long getDuration() { return durationMs; }\n"
              + "  public void onAudioInputFormatChanged(Object uid, Format f) {}\n"
              + "  public void onPositionDiscontinuity(int reason) {}\n"
              + "  public void onTimelineChanged(Timeline tl, int reason) {}\n"
              + "  public void onPlayerStateChanged(boolean ready, int state) {}\n"
              + "  public void onPlaybackQueueChanged(PlaybackQueueManager m, int type) {}\n"
              + "  public void onPlayerError(ExoPlaybackException e) {}\n"
              + "  public void prepare(PlaybackQueueItemProvider p, int t, boolean r, int s) {}\n"
              + "  public void stop() { stopCount++; playbackState = 1; playbackWindowCount = 0; }\n"
              + "  public void release() { playbackState = 1; playbackWindowCount = 0; }\n"
              + "}");
        return s;
    }
}
