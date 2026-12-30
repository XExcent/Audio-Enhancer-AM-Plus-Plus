package com.excent.audioenhancer;

import android.app.Application;
import com.excent.audioenhancer.UsbExclusiveOutput.VirtualSession;
import com.excent.audioenhancer.host.UsbExoHostHooks;
import dev.amenhancer.plugin.api.*;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import static moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveNativeBridge.INSTANCE;

public final class UsbHandoffChecks {
    private static int checks;
    private static final Application app = new Application();
    private static UsbExclusiveOutput output;
    private static UsbAudioDeviceController devices;
    private static ScheduledThreadPoolExecutor lane;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message + " / " + output.status().message);
        checks++;
    }
    private static Field field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
    private static void refresh() throws Exception {
        var method = UsbExclusiveOutput.class.getDeclaredMethod("refresh");
        method.setAccessible(true);
        method.invoke(output);
    }
    private static void sync() throws Exception {
        lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
    }
    private static void await(BooleanSupplier ready, String label) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!ready.getAsBoolean() && System.nanoTime() < end) Thread.sleep(3);
        check(ready.getAsBoolean(), label);
    }
    private static int send(VirtualSession s, ByteBuffer data) {
        return output.submit(s, data, data.remaining(), 1);
    }
    @SuppressWarnings("unchecked")
    private static void play(VirtualSession s) throws Exception {
        // The status observer iterates values. No Android AudioTrack is constructed.
        var sessions = (java.util.Map<?, VirtualSession>) field(output, "sessions").get(output);
        sessions.put(null, s);
        output.playSession(s);
        sync();
        check(s.stream != null && s.stream.gate.isOpen() && !s.stream.failed, "stream ready");
    }

    private static void handoff() throws Exception {
        var usb = INSTANCE;
        var a = new VirtualSession(44100, 2, 2, 24000);
        var b = new VirtualSession(48000, 2, 4, 48000);
        play(a);
        var first = a.stream;
        check(send(a, ByteBuffer.allocateDirect(4096)) == 4096, "ordinary PCM");
        await(() -> first.started, "host started");
        usb.completed = 441;
        usb.queued -= 441;
        output.pauseSession(a);
        sync();
        check(usb.pauses == 1 && a.positionUs() == 10000, "confirmed pause clock");
        play(a);
        check(a.stream == first && usb.opens == 1 && usb.flushes == 0 && usb.queued == 583,
                "same track resumes original queue");
        output.pauseSession(a);
        app.usb.enumerated = false;
        refresh();
        check(output.status().active, "authorized session survives transient empty USB list");
        play(b);
        app.usb.enumerated = true;
        check(first.retiring && first.released.get() && !first.gate.isOpen()
                && usb.closes == 1 && usb.rate == 48000, "release host before rate change");
        check(send(b, ByteBuffer.allocateDirect(1536 * 8)) == 1536 * 8 && usb.queued == 1536,
                "zero preload, first ready SE write accepts 1536 frames");
        check(a.headFrames() == 441 && a.positionUs() == 10000, "retired clock stable");
        check(output.status().active && usb.level <= .2f, "handoff stays routed with safe volume");
        output.pauseSession(b);
        play(a);
        check(b.stream.retiring && usb.rate == 44100 && usb.opens == 3, "reverse takeover before release");
        check(a.headFrames() == 441 && send(a, ByteBuffer.allocateDirect(4096)) == 4096, "resume baseline");
        await(() -> a.stream.started, "reopened host started");
        usb.completed = 441;
        check(a.headFrames() == 882 && a.positionUs() == 20000, "new epoch adds only confirmed frames");

        output.playSession(b);
        ByteBuffer pending = ByteBuffer.allocateDirect(1536 * 8);
        check(b.stream == null && send(b, pending) == 0 && pending.position() == 0
                && !a.stream.retiring && a.stream.playing && usb.opens == 3, "playing holder refuses takeover");
        sync();
        int lists = app.usb.enumerations, permissions = app.usb.permissionChecks;
        for (int i = 0; i < 250; i++) {
            if (send(b, pending) != 0) throw new AssertionError("busy session consumed PCM");
        }
        check(app.usb.enumerations == lists && app.usb.permissionChecks == permissions && pending.position() == 0,
                "250 busy writes perform zero USB service queries");
        output.pauseSession(a);
        int written = send(b, pending);
        check(a.stream.retiring && b.stream != null, "first retry after async pause reserves DAC");
        sync();
        if (written == 0) written = send(b, pending);
        check(written == 1536 * 8 && !pending.hasRemaining(), "retry consumes once after prepare");
        output.flushSession(a);
        check(a.headFrames() == 0 && a.positionUs() == 0 && !b.stream.retiring, "old flush scoped to host");
        output.pauseSession(b);
        var c = new VirtualSession(48000, 2, 4, 48000);
        int opens = usb.opens;
        play(c);
        check(usb.opens == opens && usb.queued == 0, "compatible interface reused after flush");
        output.releaseSession(b, true);
        check(!c.stream.retiring && b.headFrames() == 0, "late release cannot close successor");
        output.flushSession(c);
        sync();
        refresh();
        check(output.status().active, "parked DAC remains connected");
        app.usb.enumerated = false;
        refresh();
        check(output.status().active, "parked interface bridges rebind");
        app.usb.enumerated = true;
    }

    private static void prefill(int rate, int encoding, int bytes) throws Exception {
        var usb = INSTANCE;
        int frames = rate * 120 / 1000;
        var track = new VirtualSession(rate, 2, encoding, frames * bytes);
        byte[] input = new byte[(frames + 10) * bytes];
        for (int i = 0; i < input.length; i++) input[i] = (byte)(i * 13);
        ByteBuffer data = ByteBuffer.wrap(input);
        check(send(track, data) == frames * bytes && track.stream == null && send(track, data) == 0,
                "preload respects capacity without taking DAC");
        usb.limitFrames = 917;
        usb.stall = true;
        output.playSession(track);
        await(() -> usb.writes >= 2 && track.stream.started, "start transport after partial prime");
        check(send(track, data) == 0 && data.remaining() == 10 * bytes, "live data cannot overtake prefill");
        output.pauseSession(track);
        sync();
        check(track.stream.acceptedFrames == 917 && !track.stream.gate.isOpen(), "pause preserves partial prime");
        output.playSession(track);
        sync();
        check(!track.stream.gate.isOpen() && !track.stream.failed, "resume waits for remaining prime");
        usb.stall = false;
        await(() -> track.stream.gate.isOpen(), "prime drains after zero and short writes");
        check(usb.maxRequest <= rate * 75 / 1000 && track.stream.acceptedFrames == frames,
                "each prime fits smallest ring");
        check(send(track, data) == 10 * bytes && Arrays.equals(input, usb.pcm.toByteArray()), "byte order preserved");
        output.releaseSession(track, true);
        sync();
        usb.limitFrames = Integer.MAX_VALUE;
    }

    private static void visibility(boolean foreground) throws Exception {
        var callback = field(devices, "lifecycle").get(devices);
        field(devices, "trackingVisibility").setBoolean(devices, true);
        callback.getClass().getMethod(foreground ? "onActivityResumed" : "onActivityStopped",
                android.app.Activity.class).invoke(callback, new Object[]{null});
        field(devices, "trackingVisibility").setBoolean(devices, false);
        sync();
    }

    private static void backgroundBuffer() throws Exception {
        var usb = INSTANCE;
        visibility(true);
        var a = new VirtualSession(48000, 2, 4, 48000);
        play(a);
        var stream = a.stream;
        int opens = usb.opens, flushes = usb.flushes;
        check(usb.bufferMs == 1500 && stream.queueTargetMs == 250, "full reserve, foreground target");
        ByteBuffer data = ByteBuffer.allocateDirect(48000 * 8);
        for (int i = 0; i < 3; i++) send(a, data);
        check(data.position() == 12000 * 8 && usb.queued == 12000, "foreground applies backpressure");
        visibility(false);
        Thread.sleep(4);
        check(stream.queueTargetMs == 750, "upstream background queue target");
        for (int i = 0; i < 5; i++) send(a, data);
        check(usb.queued == 36000 && data.position() == 36000 * 8, "background absorbs longer producer gaps");
        visibility(true);
        check(send(a, data) == 0 && usb.queued == 36000 && a.stream == stream && usb.opens == opens
                && usb.flushes == flushes, "foreground drains excess naturally without losing PCM");
        usb.completed = 30000;
        usb.queued -= 30000;
        Thread.sleep(4);
        check(send(a, data) == 6000 * 8 && usb.queued == 12000, "only newly freed room is used");
        output.releaseSession(a, true);
        sync();
    }

    // Use the actual control lane with a simulated DAC. Advance only the
    // monitor deadline, so the tests do not sleep through repeated timeouts.
    private static void sample(UsbAudioDeviceController.ActiveStream s, boolean dry) throws Exception {
        var method = UsbAudioDeviceController.class.getDeclaredMethod("sample", s.getClass());
        method.setAccessible(true);
        lane.submit(() -> {
            if (dry) {
                INSTANCE.underrunBytes += 4096;
                s.health.sample(System.nanoTime() - 1_000_000_000L, true, s.head(), s.acceptedFrames,
                        INSTANCE.dropped, INSTANCE.queued, true);
            } else {
                s.health.markProgress(System.nanoTime() - 4_000_000_000L);
            }
            method.invoke(devices, s);
            return true;
        }).get(3, TimeUnit.SECONDS);
        sync();
    }

    private static void droppedFrameAccountingRecovery() throws Exception {
        var usb = INSTANCE;
        // Paired matrix matching the 5 reported scenarios:
        // (background/foreground, droppedFrames = 0 / 1 / 44, starvation > 3.4s including dry-pause cooldown).
        boolean[] foregrounds = {false, false, false, false, true};
        long[] dropCounts = {0, 44, 44, 1, 44};
        boolean[] prolonged = {true, false, true, true, true};
        for (int i = 0; i < dropCounts.length; i++) {
            visibility(foregrounds[i]);
            var track = new VirtualSession(44100, 2, 2, 8192);
            play(track);
            var s = track.stream;
            check(send(track, ByteBuffer.allocateDirect(4096)) == 4096, "dropped scenario initial write " + i);
            await(() -> s.started, "dropped scenario started " + i);
            long dropped = dropCounts[i];
            long completed = 1024 - dropped;
            usb.completed = completed;
            usb.dropped = dropped;
            usb.queued = 0;
            // Observe real confirmed playback clock (never inflated by dropped frames).
            sample(s, false);
            check(track.headFrames() == completed && !s.failed,
                    "real playback clock excludes dropped frames: scenario " + i);
            int pauses = usb.pauses, opens = usb.opens;
            // First starvation (>700ms): triggers PAUSE_DRY and cleanly pauses the empty transport.
            sample(s, true);
            check(s.health.waitingForInput() && !s.failed && !s.started && s.gate.isOpen()
                    && usb.pauses == pauses + 1, "dry pause works with dropped=" + dropped + " scenario " + i);
            if (prolonged[i]) {
                // Simulate >3.40s continued starvation both while dry-paused and after resuming into cooldown WAIT.
                sample(s, false);
                check(!s.failed && s.health.waitingForInput() && s.gate.isOpen(),
                        "prolonged starvation stays healthy with dropped=" + dropped + " scenario " + i);
                check(send(track, ByteBuffer.allocateDirect(4096)) == 4096, "resume write 1 scenario " + i);
                await(() -> s.started, "auto restart after dry pause scenario " + i);
                usb.completed += 1024;
                usb.queued = 0;
                sample(s, false);
                check(!s.health.waitingForInput() && track.headFrames() == completed + 1024,
                        "resumed cleanly after dropped starvation scenario " + i);
                // Second starvation inside 30s dry-pause cooldown (Decision.WAIT keeps s.started=true) for >3.4s:
                sample(s, true);
                check(s.health.waitingForInput() && s.started && !s.failed,
                        "cooldown WAIT keeps waiting state scenario " + i);
                sample(s, false);
                check(!s.failed && s.started && s.health.waitingForInput(),
                        "prolonged >3.4s cooldown starvation with dropped=" + dropped + " never falsely stalls");
            }
            // Supply fresh PCM and confirm full recovery without seeking or reopening the handle.
            check(send(track, ByteBuffer.allocateDirect(4096)) == 4096, "recovery write scenario " + i);
            await(() -> s.started, "restarted after starvation scenario " + i);
            usb.completed += 1024;
            usb.queued = 0;
            sample(s, false);
            check(!s.health.waitingForInput() && !s.failed && usb.opens == opens,
                    "recovered on same handle with dropped=" + dropped + " scenario " + i);
            // End-of-track drain must finish immediately when queued=0 and completed+dropped==accepted (not 2.5s timeout).
            long drainStartNs = System.nanoTime();
            output.releaseSession(track, true);
            sync();
            long drainMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - drainStartNs);
            check(drainMs < 1000L, "drain settled promptly with dropped=" + dropped + " (" + drainMs + " ms)");
        }

        // Real bus stall AFTER 44 dropped frames with queued data still present -> consistentQueue passes & rearms.
        visibility(false);
        var stallTrack = new VirtualSession(44100, 2, 2, 8192);
        play(stallTrack);
        var st = stallTrack.stream;
        check(send(stallTrack, ByteBuffer.allocateDirect(8192)) == 8192, "stall with drop initial write");
        await(() -> st.started, "stall with drop started");
        usb.completed = 980;
        usb.dropped = 44;
        usb.queued = 1024;
        int plays = usb.plays, pauses = usb.pauses;
        sample(st, false); // advances progress.head to 980
        sample(st, false); // >3s stalled with 1024 queued frames
        check(!st.failed && st.started && st.gate.isOpen() && usb.pauses == pauses + 1 && usb.plays == plays + 1,
                "real stall after 44 dropped frames passes consistentQueue and rearms");
        output.releaseSession(stallTrack, true);
        sync();

        // Corrupt unaccounted queue drop AFTER 44 prior dropped frames MUST still fail closed.
        var corruptTrack = new VirtualSession(44100, 2, 2, 8192);
        play(corruptTrack);
        var ct = corruptTrack.stream;
        check(send(corruptTrack, ByteBuffer.allocateDirect(8192)) == 8192, "corrupt stall write");
        await(() -> ct.started, "corrupt stall started");
        usb.completed = 980;
        usb.dropped = 44;
        usb.queued = 1024;
        sample(ct, false);
        usb.dropOnPause = true;
        int playsBeforeCorrupt = usb.plays;
        sample(ct, false);
        usb.dropOnPause = false;
        check(ct.failed && usb.plays == playsBeforeCorrupt,
                "unaccounted frame loss on pause still fails closed even with prior dropped frames");
        output.releaseSession(corruptTrack, true);
        sync();

        // Misaligned or missing playerDroppedBytes MUST fail closed on stall consistency check.
        for (long badRaw : new long[]{353L, -2L}) {
            var badTrack = new VirtualSession(44100, 2, 2, 8192);
            play(badTrack);
            var bt = badTrack.stream;
            check(send(badTrack, ByteBuffer.allocateDirect(8192)) == 8192, "bad report write " + badRaw);
            await(() -> bt.started, "bad report started " + badRaw);
            usb.completed = 980;
            usb.dropped = 44;
            usb.queued = 1024;
            sample(bt, false);
            usb.rawDroppedBytes = badRaw;
            int playsBeforeBad = usb.plays;
            try {
                sample(bt, false);
            } finally {
                usb.rawDroppedBytes = -1;
            }
            check(bt.failed && usb.plays == playsBeforeBad,
                    "corrupt/missing playerDroppedBytes fails closed: raw=" + badRaw);
            output.releaseSession(badTrack, true);
            sync();
        }
    }

    private static final class SyntheticWriteException extends Exception {
        final int errorCode;
        SyntheticWriteException(int errorCode) { this.errorCode = errorCode; }
    }

    @SuppressWarnings("unchecked")
    private static final class SimulatedDefaultAudioSink {
        android.media.AudioTrack audioTrack;
        VirtualSession session;
        int flushes;
        final Map<android.media.AudioTrack, VirtualSession> sessions;
        final int sampleRate, channels, encoding, bufferBytes;

        SimulatedDefaultAudioSink(Map<android.media.AudioTrack, VirtualSession> sessions,
                int sampleRate, int channels, int encoding, int bufferBytes) {
            this.sessions = sessions;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.encoding = encoding;
            this.bufferBytes = bufferBytes;
        }

        void mountNewTrack() {
            audioTrack = new android.media.AudioTrack();
            session = new VirtualSession(sampleRate, channels, encoding, bufferBytes);
            sessions.put(audioTrack, session);
            output.playSession(session);
        }

        public void flush() {
            flushes++;
            if (audioTrack != null && session != null) {
                output.pauseSession(session);
                output.flushSession(session);
                output.endTrack(audioTrack, session, true);
            }
            audioTrack = null;
            session = null;
        }

        boolean handleBuffer(ByteBuffer pcm) throws Throwable {
            Field trackField = SimulatedDefaultAudioSink.class.getDeclaredField("audioTrack");
            trackField.setAccessible(true);
            var flushMethod = SimulatedDefaultAudioSink.class.getDeclaredMethod("flush");
            flushMethod.setAccessible(true);
            return (Boolean) UsbExoHostHooks.handleHostBufferRecovery(
                    this, trackField, flushMethod, SyntheticWriteException.class,
                    output::evaluateFailedTrackRecovery,
                    () -> {
                        if (audioTrack == null) {
                            mountNewTrack();
                        }
                        int written = send(session, pcm);
                        if (written < 0) throw new SyntheticWriteException(written);
                        return !pcm.hasRemaining();
                    });
        }
    }

    private static String stalledSameHandleReport(int rate, int slot, long queued, long dropped) {
        return "reportVersion=2 source=player_pcm feedbackMode=Explicit feedbackEndpoint=0x81 feedbackState=Locked "
                + "recommendedAction=FreshOpen actionOwner=Kotlin nativeStreamGeneration=2 candidateId=2 recoveryEpoch=0 actionGeneration=2 actionId=1 "
                + "transportRunning=false feedbackReady=true realPcmReleased=true canAcceptPcm=false "
                + "playbackReady=false feedbackReusable=true terminalFailure=true actionLatched=true "
                + "transportFailed=true deviceOnline=true running=false inFlight=4 "
                + "errorCode=TransferCompletionStalled lastError=event_loop_completion_stalled "
                + "playerUnderrunBytes=0 playerDroppedBytes=" + (dropped * 2 * slot) + " "
                + "uacVersion=2.0 rateControl=active_alt_get_cur_verified pcmLevel=" + (queued * 2 * slot) + "/" + (rate * 2L * slot * 1500 / 1000)
                + " sampleRate=" + rate + " negotiatedRate=" + rate + " channels=2 bits=16 subslotBytes=" + slot;
    }

    private static String feedbackLostFreshOpenReport(int rate, int slot, long queued, long actionId) {
        return "reportVersion=2 source=player_pcm feedbackMode=Explicit feedbackEndpoint=0x81 feedbackState=Failed "
                + "recommendedAction=FreshOpen actionOwner=Kotlin nativeStreamGeneration=2 candidateId=2 recoveryEpoch=0 actionGeneration=2 actionId=" + actionId + " "
                + "transportRunning=false feedbackReady=false realPcmReleased=true canAcceptPcm=false "
                + "playbackReady=false feedbackReusable=false terminalFailure=true actionLatched=true "
                + "transportFailed=true deviceOnline=true running=false inFlight=0 "
                + "errorCode=FeedbackLost lastError=feedback_lost "
                + "playerUnderrunBytes=0 playerDroppedBytes=0 "
                + "uacVersion=2.0 rateControl=active_alt_get_cur_verified pcmLevel=" + (queued * 2 * slot) + "/" + (rate * 2L * slot * 1500 / 1000)
                + " sampleRate=" + rate + " negotiatedRate=" + rate + " channels=2 bits=16 subslotBytes=" + slot;
    }

    @SuppressWarnings("unchecked")
    private static void sameHandleRearmAndHostRebuildClosedLoop() throws Throwable {
        var usb = INSTANCE;
        field(output, "guarding").setBoolean(output, false);
        field(output, "draining").setBoolean(output, false);
        devices.resetAllStreams();
        sync();

        // 1. P0 #1: Native 1500 ms stall latches stopRequested=true with transfers/eventThread still pending.
        // SameHandleRearm MUST call pausePlayerPcm first so playPlayerPcm clears stopRequested instead of failing.
        var rearmTrack = new VirtualSession(44100, 2, 2, 8192);
        play(rearmTrack);
        var rs = rearmTrack.stream;
        check(send(rearmTrack, ByteBuffer.allocateDirect(4096)) == 4096, "rearm initial write");
        await(() -> rs.started, "rearm initial start");
        int pausesBefore = usb.pauses, playsBefore = usb.plays, opensBefore = usb.opens;
        usb.stopRequested = true;
        usb.resourcesPending = true;
        usb.reportOverride = stalledSameHandleReport(44100, 2, usb.queued, 0);
        try {
            sample(rs, false);
        } finally {
            usb.reportOverride = null;
        }
        check(!rs.failed && rs.started && rs.gate.isOpen() && !usb.stopRequested && !usb.resourcesPending
                        && usb.pauses == pausesBefore + 1 && usb.plays == playsBefore + 1 && usb.opens == opensBefore,
                "SameHandleRearm pauses/cleans pending transfers first and restarts on same handle");
        check(send(rearmTrack, ByteBuffer.allocateDirect(4096)) == 4096, "post-rearm PCM write succeeds");
        output.releaseSession(rearmTrack, true);
        sync();

        // 2. P0 #2 + P1 #3: Explicit async feedback loss requests FreshOpen with 10,240 queued frames.
        // In-place reopen refuses (preserving queue safety), then DefaultAudioSink recovery hook closes the loop!
        var sessions = (Map<android.media.AudioTrack, VirtualSession>) field(output, "sessions").get(output);
        var sink = new SimulatedDefaultAudioSink(sessions, 44100, 2, 2, 48000);
        sink.mountNewTrack();
        sync();
        var s1 = sink.session.stream;
        check(sink.handleBuffer(ByteBuffer.allocateDirect(10240 * 4)), "feedback scenario 10,240 frames written");
        await(() -> s1.started, "feedback scenario started");
        int acksBefore = usb.acknowledgedActions;
        usb.forcedCloseStatus = 1; // keep native close pending briefly to test WAIT_CLOSE defer!
        usb.reportOverride = feedbackLostFreshOpenReport(44100, 2, usb.queued, 1);
        try {
            sample(s1, false);
        } finally {
            usb.reportOverride = null;
        }
        check(s1.failed && usb.acknowledgedActions == acksBefore + 1 && devices.closeInProgress(),
                "FreshOpen with 10,240 queued frames fails closed and starts verified native close");
        ByteBuffer nextPcm = ByteBuffer.allocateDirect(4096);
        int flushesBefore = sink.flushes;
        check(!sink.handleBuffer(nextPcm) && sink.flushes == flushesBefore && nextPcm.position() == 0,
                "while close is pending, handleBuffer defers without flush or WriteException");
        // Complete verified close -> next handleBuffer cleanly flushes & rebuilds AudioTrack and resumes playback!
        usb.forcedCloseStatus = 2;
        devices.requestCloseReconcile();
        sync();
        check(!devices.closeInProgress(), "verified close completed before host track rebuild");
        // First handleBuffer after close triggers flush() + mountNewTrack(); prepare runs async on lane so wait and retry.
        sink.handleBuffer(nextPcm);
        sync();
        check(sink.flushes == flushesBefore + 1 && sink.session != null && sink.session.stream != null
                        && !sink.session.stream.failed && sink.session.stream != s1,
                "DefaultAudioSink recovery hook rebuilt AudioTrack and opened fresh USB stream");
        if (nextPcm.hasRemaining()) check(sink.handleBuffer(nextPcm), "rebuilt track consumes deferred PCM cleanly");
        await(() -> sink.session.stream.started, "rebuilt track started playback without seek");

        // 3. In-flight WriteException(-6) caught inside handleBuffer triggers flush and returns false (never throws to MediaCodecAudioRenderer or loops in SVAudioRendererV2).
        Thread.sleep(160); // exceed 150 ms rebuild backoff
        var s2 = sink.session.stream;
        s2.failed = true; // simulate write-path failure BEFORE monitor sample ran!
        ByteBuffer inflightPcm = ByteBuffer.allocateDirect(4096);
        int flushesBeforeInflight = sink.flushes;
        // First tick retires s2 immediately and defers while close runs.
        check(!sink.handleBuffer(inflightPcm) && inflightPcm.position() == 0,
                "in-flight WriteException(-6) caught, retired old stream, and deferred without throwing");
        sync();
        // Next tick after close finishes flushes & rebuilds!
        sink.handleBuffer(inflightPcm);
        sync();
        check(sink.flushes == flushesBeforeInflight + 1 && sink.session.stream != null && !sink.session.stream.failed,
                "in-flight WriteException cleanly rebuilt AudioTrack on next tick");
        if (inflightPcm.hasRemaining()) check(sink.handleBuffer(inflightPcm), "rebuilt track after WriteException wrote PCM");

        // 4. Summary #4: Post-starvation startWhenReady playPlayerPcm failure triggers bounded rebuild (attempt 3/3).
        Thread.sleep(160);
        var s3 = sink.session.stream;
        usb.completed = s3.acceptedFrames;
        usb.queued = 0;
        sample(s3, false);
        sample(s3, true); // enters PAUSE_DRY -> s3.started = false
        check(!s3.started && !s3.failed, "starvation paused empty transport");
        usb.forcePlayFail = true;
        try {
            check(send(sink.session, ByteBuffer.allocateDirect(4096)) == 4096, "refill triggers startWhenReady");
            await(() -> s3.failed, "startWhenReady play failure marked stream failed");
            sync();
        } finally {
            usb.forcePlayFail = false;
        }
        ByteBuffer afterStarve = ByteBuffer.allocateDirect(4096);
        int flushesBeforeStarve = sink.flushes;
        sink.handleBuffer(afterStarve);
        sync();
        check(sink.flushes == flushesBeforeStarve + 1 && sink.session.stream != null && !sink.session.stream.failed,
                "post-starvation restart failure recovered via bounded host track rebuild (3/3)");
        if (afterStarve.hasRemaining()) check(sink.handleBuffer(afterStarve), "post-starvation rebuilt track consumes PCM");

        // 5. Budget exhaustion (4th failure inside 30s window) MUST NOT rebuild and MUST fail closed (rethrows WriteException).
        Thread.sleep(160);
        var s4 = sink.session.stream;
        usb.reportOverride = feedbackLostFreshOpenReport(44100, 2, Math.max(1L, usb.queued), 99);
        try {
            sample(s4, false);
        } finally {
            usb.reportOverride = null;
        }
        sync();
        check(s4.failed, "4th failure inside 30s window");
        int flushesAtCap = sink.flushes;
        boolean threwAtCap = false;
        try {
            sink.handleBuffer(ByteBuffer.allocateDirect(4096));
        } catch (SyntheticWriteException expected) {
            threwAtCap = expected.errorCode == -6;
        }
        check(threwAtCap && sink.flushes == flushesAtCap,
                "rebuild budget exhaustion refuses flush and fails closed with WriteException(-6)");
        sink.flush();
        sync();
        devices.resetAllStreams();
        sync();

        // 6. Safety: detached DAC or disabled exclusive mode MUST decline rebuild (PASS_THROUGH, zero flushes).
        sink.mountNewTrack();
        sync();
        var s5 = sink.session.stream;
        check(sink.handleBuffer(ByteBuffer.allocateDirect(4096)), "detach safety initial write");
        await(() -> s5.started, "detach safety started");
        s5.detached = true;
        s5.failed = true;
        int flushesBeforeDetach = sink.flushes;
        boolean threwOnDetach = false;
        try {
            sink.handleBuffer(ByteBuffer.allocateDirect(4096));
        } catch (SyntheticWriteException expected) {
            threwOnDetach = expected.errorCode == -6;
        }
        check(threwOnDetach && sink.flushes == flushesBeforeDetach,
                "detached DAC refuses host track rebuild and fails closed");
        sink.flush();
        sync();
        devices.resetAllStreams();
        sync();
    }

    private static void recoverInput() throws Exception {
        visibility(false);
        var usb = INSTANCE;
        var a = new VirtualSession(44100, 2, 2, 8192);
        play(a);
        var s = a.stream;
        send(a, ByteBuffer.allocateDirect(4096));
        await(() -> s.started, "first packet");
        usb.queued = 0;
        usb.completed = 1024;
        sample(s, false);
        int opens = usb.opens, pauses = usb.pauses;
        sample(s, true);
        check(s.health.waitingForInput() && !s.failed && s.gate.isOpen() && usb.pauses == pauses + 1
                && output.status().message.contains("等待播放器提供音频"), "starved transport waits with no zero traffic");
        check(s.queueTargetMs == 1500 && output.status().active && a.headFrames() == 1024,
                "underrun expands reserve without disconnect or clock reset");
        check(send(a, ByteBuffer.allocateDirect(4096)) == 4096, "new PCM accepted once");
        await(() -> s.started, "new input automatically restarts");
        usb.completed = 2048;
        usb.queued = 0;
        sample(s, false);
        check(!s.health.waitingForInput() && a.headFrames() == 2048 && usb.opens == opens && usb.pcm.size() == 8192,
                "same handle returns to normal, no duplicate frames");
        output.releaseSession(a, true);
        sync();
    }

    private static void recoverTransport(boolean corrupt) throws Exception {
        var usb = INSTANCE;
        var a = new VirtualSession(44100, 2, 2, 8192);
        play(a);
        var s = a.stream;
        send(a, ByteBuffer.allocateDirect(4096));
        await(() -> s.started, "transport started");
        int opens = usb.opens, plays = usb.plays, pauses = usb.pauses;
        usb.dropOnPause = corrupt;
        sample(s, false);
        usb.dropOnPause = false;
        if (!corrupt) {
            check(!s.failed && s.started && s.gate.isOpen() && usb.queued == 1024
                    && usb.plays == plays + 1 && usb.pauses == pauses + 1 && usb.opens == opens
                    && usb.pcm.size() == 4096 && usb.level <= .2f, "stall preserves queued data and safe gain");
            sample(s, false);
            check(usb.plays == plays + 1, "persistent stall exhausts retry budget");
        } else {
            check(usb.plays == plays, "never restart unaccounted queue");
        }
        var pending = ByteBuffer.allocateDirect(4096);
        check(s.failed && send(a, pending) == -6 && pending.position() == 0 && !a.fallbackToAndroid,
                "transport failure cannot leak PCM or silently drop the next write");
        output.releaseSession(a, true);
        sync();
    }

    private static void rejectUnsafeTransfers() throws Exception {
        var config = UsbExclusiveConfig.defaults();
        var reservation = devices.openStream(44100, 2, 2, config);
        try {
            devices.openStream(48000, 2, 4, config);
            throw new AssertionError("unstarted reservation stolen");
        } catch (UsbAudioDeviceController.Busy expected) {
            check(!reservation.retiring, "new reservation is not a pause");
        }
        devices.releaseStream(reservation);
        sync();

        var a = new VirtualSession(44100, 2, 2, 8192);
        var b = new VirtualSession(48000, 2, 4, 48000);
        play(a);
        output.pauseSession(a);
        INSTANCE.rejectFormat = true;
        output.playSession(b);
        sync();
        sync(); // also wait for the release queued by prepare()
        INSTANCE.rejectFormat = false;
        ByteBuffer data = ByteBuffer.allocateDirect(1024);
        check(b.stream.failed && !b.stream.fallback && send(b, data) == -6 && data.position() == 0
                && !b.fallbackToAndroid, "failed handoff cannot route unconsumed PCM through Android");
        output.releaseSession(b, true);
        output.endTrack(null, a, true);
        sync();
    }

    @SuppressWarnings("unchecked")
    private static int writeThroughHook(android.media.AudioTrack track, UsbExclusiveOutput.SystemTrack state,
                                        ByteBuffer pcm) throws Exception {
        var tracks = (java.util.Map<android.media.AudioTrack, UsbExclusiveOutput.SystemTrack>)
                field(output, "systemTracks").get(output);
        if (state != null) tracks.put(track, state);
        var hook = UsbExclusiveOutput.class.getDeclaredMethod("handleWriteByteBuffer", PluginChain.class);
        hook.setAccessible(true);
        return (int) hook.invoke(output, new PluginChain() {
            public java.lang.reflect.Executable getExecutable() { throw new AssertionError(); }
            public Object getThisObject() { return track; }
            public Object[] getArgs() { return new Object[]{pcm, pcm.remaining(), 1}; }
            public Object getArg(int i) { return getArgs()[i]; }
            public Object proceed() {
                int count = Math.min(pcm.remaining(), track.writeLimit);
                pcm.position(pcm.position() + count);
                return count;
            }
            public Object proceed(Object[] args) { throw new AssertionError("unexpected PCM conversion"); }
        });
    }

    private static void nativeDolbyHandoff() throws Exception {
        android.os.Build.VERSION.SDK_INT = 33; // public AudioDeviceInfo address available
        var attrs = new android.media.AudioAttributes();
        var format = new android.media.AudioFormat();
        var a = output.createEligibleSession(attrs, format, 1, false, 48000);
        check(a != null, "ordinary 48 kHz stereo eligible");
        play(a);
        output.releaseSession(a, true);
        sync();
        check(INSTANCE.handle != 0, "stereo handle parked");
        output.setBypassUsbForNativeDolby(true);
        devices.beforeSystemTrack();
        sync();
        check(INSTANCE.handle == 0, "native Dolby releases parked DAC without waiting 750 ms");
        check(output.createEligibleSession(attrs, format, 1, false, 48000) == null,
                "binaural PCM gets no interception");
        check(devices.openStream(48000, 2, 4, UsbExclusiveConfig.defaults()) == null, "no competing USB opens");
        output.setBypassUsbForNativeDolby(false);
        var b = output.createEligibleSession(attrs, format, 1, false, 48000);
        play(b);
        check(send(b, ByteBuffer.allocateDirect(8192)) > 0, "stereo restores DAC");
        output.pauseSession(b);
        output.setBypassUsbForNativeDolby(true);
        sync();
        check(INSTANCE.handle == 0 && b.stream.retiring, "paused owner relinquishes immediately");
        output.playSession(b);
        var retry = ByteBuffer.allocateDirect(2048);
        check(send(b, retry) == -6 && retry.position() == 0, "old USB session cannot leak pending PCM");
        output.setBypassUsbForNativeDolby(false);
        var c = output.createEligibleSession(attrs, format, 1, false, 48000);
        play(c);
        var state = new UsbExclusiveOutput.SystemTrack();
        var track = new android.media.AudioTrack();
        var systemPcm = ByteBuffer.allocateDirect(512);
        var standby = output.createEligibleSession(attrs, format, 1, false, 48000);
        output.setNativeDolbyRoute(true, false);
        check(output.systemRoute(true) && !output.systemRoute(false), "Dolby preload has independent output");
        output.setNativeDolbyRoute(true, true);
        sync();
        check(!devices.beforeSystemTrack() && !devices.systemTrackReady() && INSTANCE.handle != 0,
                "completed park task cannot authorize playback before late pause");
        check(writeThroughHook(track, state, systemPcm) == 0 && systemPcm.position() == 0,
                "late pause blocks AudioTrack.write before USB release");
        var input = ByteBuffer.allocateDirect(8192);
        output.playSession(standby);
        check(send(standby, input) == 0 && input.position() == 0 && !standby.retired,
                "prebuilt stereo waits without losing its session or PCM");
        check(!output.systemRoute(false) && output.systemRoute(true), "stereo preload retains USB route");
        output.pauseSession(c);
        sync();
        check(INSTANCE.handle == 0 && devices.systemTrackReady(), "late pause releases before system playback");
        output.setNativeDolbyRoute(true, false);
        await(() -> input.position() > 0 || send(standby, input) > 0, "prebuilt stereo resumes without dead object");
        output.pauseSession(standby);
        sync();
        var latch = new java.util.concurrent.CountDownLatch(1);
        lane.execute(() -> {
            try { latch.await(2, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        try {
            output.setNativeDolbyRoute(true, true);
            check(!devices.beforeSystemTrack() && !devices.systemTrackReady() && INSTANCE.handle != 0,
                    "timeout cannot authorize a write while the old handle is live");
            check(writeThroughHook(track, state, systemPcm) == 0 && systemPcm.position() == 0,
                    "timeout cannot consume system PCM");
        } finally {
            latch.countDown();
        }
        sync();
        check(devices.systemTrackReady() && INSTANCE.handle == 0, "slow close eventually authorizes route check");
        var manager = new android.media.AudioManager();
        var speaker = new android.media.AudioDeviceInfo(2, 1);
        var usb = new android.media.AudioDeviceInfo(11, 2);
        manager.outputs = new android.media.AudioDeviceInfo[]{speaker};
        app.routeManager = manager;
        check(!state.pin(track, manager, devices), "speaker cannot substitute for a reattaching DAC");
        manager.outputs = new android.media.AudioDeviceInfo[]{speaker, usb};
        check(state.pin(track, manager, devices) && !state.routed(track, devices), "pin is not route confirmation");
        for (int stopped : new int[]{1, 2}) {
            track.playState = stopped;
            check(writeThroughHook(track, state, systemPcm) == 0 && systemPcm.position() == 0,
                    "no unverified system prefill before play or during pause");
        }
        track.playState = 3;
        track.routed = speaker;
        check(!state.routed(track, devices), "route change to speaker rejected");
        check(writeThroughHook(track, state, systemPcm) == 0 && systemPcm.position() == 0,
                "system write refuses a speaker route");
        track.routed = usb;
        check(writeThroughHook(track, state, systemPcm) == 512 && systemPcm.position() == 512,
                "USB system write proceeds exactly once after handback");
        android.os.Build.VERSION.SDK_INT = 36;
        try {
            systemPcm.clear();
            track.secondary = speaker;
            check(writeThroughHook(track, state, systemPcm) == 0 && systemPcm.position() == 0,
                    "API 36 speaker mirror blocks the whole write");
            track.secondary = new android.media.AudioDeviceInfo(11, 33);
            check(writeThroughHook(track, state, systemPcm) == 0 && systemPcm.position() == 0,
                    "a second DAC is not the intended output");
            track.secondary = null;
            track.routed = null;
            check(writeThroughHook(track, state, systemPcm) == 0 && systemPcm.position() == 0,
                    "no routes cannot authorize a write");
            track.routed = usb;
            check(writeThroughHook(track, state, systemPcm) == 512, "single target resumes API 36");
        } finally {
            android.os.Build.VERSION.SDK_INT = 33;
        }
        var other = new android.media.AudioDeviceInfo(11, 23, "Unrelated DAC");
        var rebound = new android.media.AudioDeviceInfo(11, 88);
        manager.outputs = new android.media.AudioDeviceInfo[]{other, rebound};
        track.routed = other;
        systemPcm.clear();
        check(writeThroughHook(track, state, systemPcm) == 0 && systemPcm.position() == 0
                && track.preferred == rebound, "rebind original DAC, never the first unrelated USB output");
        track.routed = rebound;
        check(writeThroughHook(track, state, systemPcm) == 512, "new port ID resumes without replay");
        manager.outputs = new android.media.AudioDeviceInfo[]{usb, rebound};
        check(!new UsbExclusiveOutput.SystemTrack().pin(track, manager, devices),
                "ambiguous identical names do not authorize an arbitrary DAC");
        var alias = new android.media.AudioDeviceInfo(11, 99, "USB Audio");
        manager.outputs = new android.media.AudioDeviceInfo[]{speaker, alias};
        app.usb.enumerated = false;
        check(!state.pin(track, manager, devices), "cannot assume alias identity during enumeration");
        app.usb.enumerated = true;
        check(!state.pin(track, manager, devices),
                "single output with ALSA address cannot prove physical DAC");
        // Recover with the fixture's verified USB path, not label or port count.
        alias = new android.media.AudioDeviceInfo(11, 99, "USB Audio", "/dev/bus/usb/001/007");
        manager.outputs = new android.media.AudioDeviceInfo[]{alias};
        check(state.pin(track, manager, devices), "explicit USB path proves binding");
        track.routed = alias;
        check(state.waitForRoute(1) == 0 && state.waitForRoute(3_500_000_000L) == 0
                && state.waitForRoute(3_500_000_001L) == -6, "route wait bounded, never fail open");
        state.resetWait();
        check(state.waitForRoute(9_000_000_000L) == 0, "pause/flush resets route deadline");
        var pending = new android.media.AudioTrack();
        var paused = new android.media.AudioTrack();
        var pendingState = new UsbExclusiveOutput.SystemTrack();
        var pausedState = new UsbExclusiveOutput.SystemTrack();
        var queued = ByteBuffer.allocateDirect(512);
        pending.playState = 1;
        paused.playState = 2;
        pending.deferPlay = () -> output.deferSystemPlay(pending);
        paused.deferPlay = () -> output.deferSystemPlay(paused);
        manager.outputs = new android.media.AudioDeviceInfo[]{speaker};
        check(writeThroughHook(pending, pendingState, queued) == 0
                && writeThroughHook(paused, pausedState, queued) == 0, "preload stays with host");
        pending.play();
        check(pendingState.pendingPlay && pending.plays == 0, "defer while DAC is unavailable");

        var key = new android.media.AudioTrack();
        var deck = new VirtualSession(48000, 2, 4, 8192);
        @SuppressWarnings("unchecked")
        var virtuals = (java.util.Map<android.media.AudioTrack, VirtualSession>) field(output, "sessions").get(output);
        virtuals.put(key, deck);
        output.setEnabled(false);
        output.setBypassUsbForNativeDolby(false);
        systemPcm.clear();
        check(field(output, "guarding").getBoolean(output) && writeThroughHook(track, null, systemPcm) == 512,
                "disabled guard leaves playing Android track alone");
        check(writeThroughHook(pending, null, queued) == 0 && pending.plays == 0 && queued.position() == 0,
                "disable does not abandon deferred play on an unsafe route");
        manager.outputs = new android.media.AudioDeviceInfo[]{alias};
        pending.routed = speaker;
        pendingState.resetWait();
        check(writeThroughHook(pending, null, queued) == 0 && pending.plays == 1 && queued.position() == 0,
                "deferred play is delivered once but actual USB routing must still be confirmed");
        pending.routed = alias;
        pending.writeLimit = 256;
        check(writeThroughHook(pending, null, queued) == 256 && pending.plays == 1,
                "deferred audio begins only on the intended DAC");
        pending.routed = speaker;
        check(writeThroughHook(pending, null, queued) == 0 && queued.position() == 256,
                "partial writes stay guarded after disable");
        pending.routed = alias;
        check(writeThroughHook(pending, null, queued) == 256 && pending.plays == 1,
                "remaining PCM committed exactly once");
        queued.clear();
        paused.routed = alias;
        check(writeThroughHook(paused, null, queued) == 0 && paused.plays == 0,
                "disable never resumes a manually paused system track");
        paused.play();
        check(writeThroughHook(paused, null, queued) == 512 && paused.plays == 1,
                "manual resume after disable succeeds");
        check(!field(output, "finishingSystem").getBoolean(output), "system guard released when complete");
        app.routeManager = null;
        systemPcm.clear();
        check(writeThroughHook(key, null, systemPcm) == -6 && systemPcm.position() == 0,
                "virtual deck remains guarded when system track is released");
        output.endTrack(key, deck, true);
        field(output, "enabled").setBoolean(output, true);
        ((AtomicBoolean) field(devices, "disabled").get(devices)).set(false);
        field(devices, "registered").setBoolean(devices, true);
        devices.acceptStreams(true);
        check(!devices.systemTrackReady(), "previous handback cannot authorize a new epoch");

        class Renderer { String inputFormat = "stereo"; }
        var renderer = new Renderer();
        var formatField = field(renderer, "inputFormat");
        check("atmos".equals(UsbExclusiveOutput.outputFormat("atmos", formatField, renderer)),
                "output format wins over next stereo input");
        renderer.inputFormat = "atmos";
        check("stereo".equals(UsbExclusiveOutput.outputFormat("stereo", formatField, renderer))
                && "atmos".equals(UsbExclusiveOutput.outputFormat(null, formatField, renderer)),
                "reverse transition and renderer without output argument");
    }

    private static void acknowledgeSystemRelease(android.media.AudioTrack track, UsbExclusiveOutput.SystemTrack state) throws Exception {
        track.release();
        check(AudioRouteAuthority.platformReleased(track), "confirmed real mock platform release");
        state.releaseConfirmed();
        var method = UsbExclusiveOutput.class.getDeclaredMethod("finishSystemTrack",
                android.media.AudioTrack.class, UsbExclusiveOutput.SystemTrack.class, boolean.class);
        method.setAccessible(true);
        method.invoke(output, track, state, false);
    }

    private static void replaceDac() throws Exception {
        output.setBypassUsbForNativeDolby(true);
        sync();
        var manager = new android.media.AudioManager();
        app.routeManager = manager;
        var port = new android.media.AudioDeviceInfo(11, 101);
        manager.outputs = new android.media.AudioDeviceInfo[]{port};
        var oldTrack = new android.media.AudioTrack();
        var oldState = new UsbExclusiveOutput.SystemTrack();
        oldTrack.routed = port;
        check(oldState.pin(oldTrack, manager, devices) && devices.systemTarget().getDeviceId() == 7, "original DAC bound");
        app.usb.replacement = new android.hardware.usb.UsbDevice() {
            public int getDeviceId() { return 8; }
            public String getProductName() { return "New DAC"; }
        };
        var detach = UsbAudioDeviceController.class.getDeclaredMethod("handleDetached", int.class);
        detach.setAccessible(true);
        detach.invoke(devices, 7);
        sync();
        refresh();
        output.setNativeDolbyRoute(true, true);
        check(output.status().active && devices.systemTrackReady() && devices.systemTarget().getDeviceId() == 8,
                "physical replacement without toggling exclusive or native policy");
        var pcm = ByteBuffer.allocateDirect(512);
        oldState.waitForRoute(1);
        check(writeThroughHook(oldTrack, oldState, pcm) == 0 && pcm.position() == 0,
                "stale sole port cannot act as replacement alias and expired deadline resets");
        var replacement = new android.media.AudioDeviceInfo(11, 102, "New DAC", "/dev/bus/usb/001/008");
        manager.outputs = new android.media.AudioDeviceInfo[]{port, replacement};
        oldTrack.routed = replacement;
        oldState.resetWait();
        check(writeThroughHook(oldTrack, oldState, pcm) <= 0 && pcm.position() == 0,
                "old PCM owner cannot cross physical DAC attach");
        acknowledgeSystemRelease(oldTrack, oldState);
        var secondTrack = new android.media.AudioTrack();
        var secondState = new UsbExclusiveOutput.SystemTrack();
        secondTrack.routed = replacement;
        check(writeThroughHook(secondTrack, secondState, pcm) == 512 && secondTrack.preferred == replacement,
                "newly constructed track after verified release may use the new DAC");
        detach.invoke(devices, 8);
        app.usb.enumerated = app.usb.authorized = false;
        refresh();
        output.setNativeDolbyRoute(false, false);
        sync();
        check(!output.status().active, "unplug gap deactivates native handback");
        app.usb.replacement = new android.hardware.usb.UsbDevice() {
            public int getDeviceId() { return 9; }
            public String getProductName() { return "Third DAC"; }
        };
        app.usb.enumerated = app.usb.authorized = true;
        refresh();
        output.setNativeDolbyRoute(true, true);
        sync();
        manager.outputs = new android.media.AudioDeviceInfo[]{replacement};
        pcm.clear();
        check(writeThroughHook(secondTrack, null, pcm) == 0 && pcm.position() == 0
                && devices.systemTarget().getDeviceId() == 9, "policy cycle cannot recycle a stale sole output");
        detach.invoke(devices, 9);
        app.usb.replacement = new android.hardware.usb.UsbDevice() {
            public int getDeviceId() { return 10; }
            public String getProductName() { return "New DAC"; }
        };
        refresh();
        sync();
        check(writeThroughHook(secondTrack, null, pcm) == 0 && pcm.position() == 0,
                "unbound intermediate DAC cannot erase quarantine even for an identical name");
        manager.outputs = new android.media.AudioDeviceInfo[0];
        check(!secondState.pin(secondTrack, manager, devices), "observe old port leaving the system");
        acknowledgeSystemRelease(secondTrack, secondState);
        var reused = new android.media.AudioDeviceInfo(11, 102, "New DAC", "/dev/bus/usb/001/010");
        manager.outputs = new android.media.AudioDeviceInfo[]{reused};
        var track = new android.media.AudioTrack();
        var state = new UsbExclusiveOutput.SystemTrack();
        track.routed = reused;
        state.resetWait();
        check(writeThroughHook(track, state, pcm) == 512 && track.preferred == reused,
                "port ID may be reused by a new track after old port disappearance and release");

        var partial = new android.media.AudioTrack();
        var partialState = new UsbExclusiveOutput.SystemTrack();
        partial.routed = reused;
        partial.writeLimit = 128;
        var tail = ByteBuffer.allocateDirect(512);
        check(writeThroughHook(partial, partialState, tail) == 128, "partial write before disabling");
        track.playState = partial.playState = 2;
        track.deferPlay = () -> output.deferSystemPlay(track);
        partial.deferPlay = () -> output.deferSystemPlay(partial);
        output.setEnabled(false);
        output.setNativeDolbyRoute(false, false);
        AtomicBoolean drained = new AtomicBoolean();
        check(output.whenDrained(() -> drained.set(true)), "paused tracks keep drain callback pending");
        app.usb.enumerated = app.usb.authorized = false;
        check(!devices.confirmedUnplug(10), "permission loss and transient enumeration cannot authorize speaker");
        detach.invoke(devices, 10);
        refresh();
        sync();
        app.usb.enumerated = true;
        app.usb.replacement = new android.hardware.usb.UsbDevice() {
            public int getDeviceId() { return 11; }
        };
        check(!devices.confirmedUnplug(10), "another DAC without permission still blocks unpinning");
        app.usb.enumerated = false;
        manager.outputs = new android.media.AudioDeviceInfo[]{new android.media.AudioDeviceInfo(2, 1)};
        track.routed = partial.routed = manager.outputs[0];
        check(track.plays == 0 && track.flushes == 0, "disconnect never resumes a paused track");
        partial.play();
        check(partial.plays == 0 && partial.flushes == 0 && writeThroughHook(partial, null, tail) == 0
                && tail.position() == 128, "unconsumed tail cannot follow manual resume to speaker");
        partialState.resetWait();
        partialState.waitForRoute(System.nanoTime() - 4_000_000_000L);
        check(writeThroughHook(partial, null, tail) == -6 && tail.position() == 128,
                "timed out partial write never passes to Android");
        var finish = UsbExclusiveOutput.class.getDeclaredMethod("finishSystemTrack",
                android.media.AudioTrack.class, UsbExclusiveOutput.SystemTrack.class, boolean.class);
        finish.setAccessible(true);
        partial.release();
        check(AudioRouteAuthority.platformReleased(partial), "platform release receipt");
        partialState.releaseConfirmed();
        finish.invoke(output, partial, partialState, false);
        check(!drained.get(), "still waiting for clean paused track");
        track.play();
        check(track.plays == 1 && track.flushes == 0 && track.playbackHead == 48000
                && track.preferred == null && drained.get()
                && !field(output, "finishingSystem").getBoolean(output), "fresh play preserves the paused track clock");
        check(writeThroughHook(track, null, ByteBuffer.allocateDirect(512)) == 512,
                "fresh audio follows normal system routing without a timeout");
        app.usb.enumerated = app.usb.authorized = true;
        field(output, "enabled").setBoolean(output, true);
        ((AtomicBoolean) field(devices, "disabled").get(devices)).set(false);
        field(devices, "registered").setBoolean(devices, true);
        devices.acceptStreams(true);
        app.routeManager = null;
        app.usb.replacement = null;
        var attach = devices.getClass().getDeclaredMethod("handleRawAttach", android.hardware.usb.UsbDevice.class);
        attach.setAccessible(true);
        attach.invoke(devices, new android.hardware.usb.UsbDevice());
    }

    private static void disconnect() throws Exception {
        var s = new VirtualSession(44100, 2, 2, 8192);
        play(s);
        app.usb.authorized = false;
        refresh();
        sync();
        refresh();
        check(!output.status().active, "permission lost after exact close receipt");
        app.usb.authorized = true;
        INSTANCE.loaded = false;
        refresh();
        check(!output.status().active, "driver lost");
        INSTANCE.loaded = true;
        refresh();
        check(output.status().active, "authorized again");
        var detach = UsbAudioDeviceController.class.getDeclaredMethod("handleDetached", int.class);
        detach.setAccessible(true);
        detach.invoke(devices, 7);
        sync();
        refresh();
        ByteBuffer pcm = ByteBuffer.allocateDirect(256);
        check(!output.status().active && send(s, pcm) == -6 && pcm.position() == 0 && !s.fallbackToAndroid,
                "stale enumeration cannot reactivate detached DAC or forward PCM");
    }

    private static void mixerLifecycle() throws Throwable {
        var audio = new android.media.AudioManager();
        var mixerApp = new Application() {
            @Override public Object getSystemService(String name) {
                return "audio".equals(name) ? audio : super.getSystemService(name);
            }
        };
        var registered = new java.util.concurrent.atomic.AtomicInteger();
        PluginInterceptor[] write = {null};
        PluginHooks hooks = (PluginHooks) Proxy.newProxyInstance(PluginHooks.class.getClassLoader(),
                new Class<?>[]{PluginHooks.class}, (proxy, method, params) -> {
                    if (method.getName().equals("intercept"))
                        write[0] = (PluginInterceptor) params[params.length - 1];
                    registered.incrementAndGet();
                    return (PluginRegistration) () -> registered.decrementAndGet();
                });
        PluginContext runtime = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class}, (proxy, method, params) -> switch (method.getName()) {
                    case "getApplication" -> mixerApp;
                    case "getHooks" -> hooks;
                    default -> null;
                });
        UsbOutput34 mixer = new UsbOutput34(runtime);
        check(audio.registered != null, "mixer device callback registered");
        var attach = UsbOutput34.class.getDeclaredMethod("ensureWriteHooks");
        attach.setAccessible(true);
        check(Boolean.TRUE.equals(attach.invoke(mixer)), "write hooks installed");
        var releaseHook = UsbOutput34.class.getDeclaredMethod("ensureReleaseHook");
        releaseHook.setAccessible(true);
        check(Boolean.TRUE.equals(releaseHook.invoke(mixer)), "release hook installed");
        var reservation = mixer.reserveCreation(UsbPcmConverter.Mode.FLOAT_TO_PCM_32, 1);
        mixer.close();
        mixer.close();
        check(audio.registered == null && audio.removals == 1 && registered.get() == 8,
                "master close unregisters devices exactly once but preserves in-flight converter");
        var finish = UsbOutput34.class.getDeclaredMethod("finishCreatedTrack", UsbOutput34.PendingCreation.class, Object.class, Throwable.class);
        finish.setAccessible(true);
        var track = new android.media.AudioTrack();
        finish.invoke(mixer, reservation, track, null);
        var data = ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.nativeOrder());
        data.putFloat(0, 0.001f);
        Object wrote = write[0].intercept(new PluginChain() {
            public java.lang.reflect.Executable getExecutable() { throw new AssertionError(); }
            public Object getThisObject() { return track; }
            public Object[] getArgs() { return new Object[]{data, 4, 1}; }
            public Object getArg(int i) { return getArgs()[i]; }
            public Object proceed() { throw new AssertionError("raw float leaked after close"); }
            public Object proceed(Object[] args) {
                int pcm = ((ByteBuffer)args[0]).order(java.nio.ByteOrder.nativeOrder()).getInt(0);
                check(Math.abs(pcm - 2147484) <= 1, "old integer track still gets converted PCM");
                return 4;
            }
        });
        check(wrote.equals(4) && data.position() == 4, "converted write consumed exactly once");
        var release = UsbOutput34.class.getDeclaredMethod("releaseConversion", android.media.AudioTrack.class);
        release.setAccessible(true);
        release.invoke(mixer, track);
        check(registered.get() == 1, "conversion retirement alone is not a system output release");
        var stopped = UsbOutput34.class.getDeclaredMethod("stopped", android.media.AudioTrack.class, boolean.class);
        stopped.setAccessible(true);
        stopped.invoke(mixer, track, true);
        check(registered.get() == 0, "successful host release retires all remaining hooks");
    }

    public static void main(String[] args) throws Throwable {
        PluginContext runtime = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class}, (proxy, method, params) -> {
                    if ("getApplication".equals(method.getName())) return app;
                    if ("log".equals(method.getName())) {
                        if (!INSTANCE.rejectFormat) System.err.println(params[0]);
                        if (params.length > 1 && params[1] instanceof Throwable e) e.printStackTrace();
                    }
                    return null;
                });
        output = new UsbExclusiveOutput(runtime, new UsbExclusiveConfig.Store(new File("unused")));
        try {
            devices = (UsbAudioDeviceController) field(output, "devices").get(output);
            lane = (ScheduledThreadPoolExecutor) field(devices, "lane").get(devices);
            field(output, "enabled").setBoolean(output, true);
            ((AtomicBoolean) field(devices, "disabled").get(devices)).set(false);
        field(devices, "registered").setBoolean(devices, true);
        devices.acceptStreams(true);
            refresh();
            check(output.status().active, "authorized idle DAC");
            mixerLifecycle();
            AtomicBoolean lostRoute = new AtomicBoolean();
            try (var subscription = output.observe(status -> {
                if (!status.active) lostRoute.set(true);
            })) {
                handoff();
                prefill(48000, 4, 8);
                prefill(44100, 2, 4);
                backgroundBuffer();
                recoverInput();
                check(!lostRoute.get(), "no false disconnect published during handoffs or priming");
            }
            var live = new VirtualSession(48000, 2, 4, 48000);
            play(live);
            var owner = live.stream;
            var standby = new VirtualSession(44100, 2, 2, 24000);
            var staged = new VirtualSession(44100, 2, 2, 24000);
            var firstKey = new android.media.AudioTrack();
            var secondKey = new android.media.AudioTrack();
            @SuppressWarnings("unchecked")
            var sessions = (java.util.Map<android.media.AudioTrack, VirtualSession>) field(output, "sessions").get(output);
            sessions.put(firstKey, standby);
            sessions.put(secondKey, staged);
            check(send(staged, ByteBuffer.allocateDirect(4096)) == 4096, "preloaded PCM staged");
            output.setEnabled(false);
            check(output.status().active && output.status().volume != null, "owner keeps route and slider");
            output.setVolume(output.status().volume, 10);
            await(() -> owner.volume.value == 10, "independent volume still works after disable");
            output.pauseSession(live);
            sync();
            output.playSession(standby);
            output.playSession(staged);
            ByteBuffer retry = ByteBuffer.allocateDirect(4096);
            check(send(standby, retry) == -6 && send(staged, retry) == -6 && retry.position() == 0
                    && staged.takePrefill() == null && devices.owner() == owner, "no paused handoff or speaker retry");
            output.playSession(live);
            sync();
            check(output.isDraining() && live.stream == owner && !owner.retiring,
                    "disable keeps only the existing virtual route until stop");
            check(send(live, ByteBuffer.allocateDirect(1536 * 8)) == 1536 * 8 && !live.fallbackToAndroid,
                    "disable cannot switch a running stream to a stopped system track");
            output.pauseSession(live);
            output.setEnabled(true);
            output.playSession(live);
            sync();
            check(!output.isDraining() && live.stream == owner, "re-enable keeps paused native queue");
            output.setEnabled(false);
            var finished = new AtomicBoolean();
            check(output.whenDrained(() -> finished.set(true)), "master cleanup waits for playback");
            int drains = INSTANCE.drains, opens = INSTANCE.opens;
            long tail = INSTANCE.queued, confirmed = INSTANCE.confirmedTail;
            INSTANCE.holdDrain = true;
            output.endTrack(null, live, false);
            await(() -> INSTANCE.drains == drains + 1, "normal stop requests native drain");
            check(tail > 0 && output.isDraining() && output.status().active && !finished.get(),
                    "route still active during native tail");
            app.usb.enumerated = false;
            refresh();
            check(output.status().active && output.status().volume != null, "empty enumeration keeps authorized tail");
            app.usb.enumerated = true;
            output.setVolume(output.status().volume, 5);
            await(() -> owner.volume.value == 5 && owner.systemGain <= .00251f, "attenuate pending tail");
            output.setVolume(output.status().volume, 20);
            output.setVolume(output.status().volume, 0);
            await(() -> owner.systemGain == 0f, "mute pending tail");
            INSTANCE.confirmTail();
            INSTANCE.holdDrain = false;
            sync();
            check(!INSTANCE.amplifiedDrain, "pending tail cannot be amplified");
            check(INSTANCE.confirmedTail == confirmed + tail && INSTANCE.handle == 0 && output.isDraining()
                    && !output.status().active, "all tail frames confirmed but preloaded tombstones retain hook guards");
            output.playSession(standby);
            check(send(standby, retry) == -6 && retry.position() == 0 && INSTANCE.opens == opens,
                    "precreated track cannot reopen DAC after previous owner stops");
            output.endTrack(firstKey, standby, true);
            output.endTrack(secondKey, staged, true);
            check(output.isDraining() && !finished.get() && live.retired, "old stopped track remains tombstoned");
            output.endTrack(null, live, true);
            check(!output.isDraining() && finished.get(), "host release completes deferred exit");
            ByteBuffer leftover = ByteBuffer.allocateDirect(512);
            check(send(live, leftover) == -6 && leftover.position() == 0, "no retired PCM leaks to Android");
            check(!output.status().active, "disabled exclusive output");
            field(output, "enabled").setBoolean(output, true);
            ((AtomicBoolean) field(devices, "disabled").get(devices)).set(false);
        field(devices, "registered").setBoolean(devices, true);
        devices.acceptStreams(true);
            devices.acceptStreams(true);
            var solo = new VirtualSession(48000, 2, 4, 48000);
            play(solo);
            check(send(solo, ByteBuffer.allocateDirect(1536 * 8)) > 0, "fresh track after disable");
            output.setEnabled(false);
            AtomicBoolean inactiveAtCleanup = new AtomicBoolean();
            check(output.whenDrained(() -> inactiveAtCleanup.set(!output.status().active)),
                    "wait for single owner");
            output.endTrack(null, solo, false);
            sync();
            check(!inactiveAtCleanup.get(), "physical close alone does not release host track");
            output.endTrack(null, solo, true);
            check(inactiveAtCleanup.get() && INSTANCE.drains == drains + 2, "inactive before master disconnect");
            field(output, "enabled").setBoolean(output, true);
            ((AtomicBoolean) field(devices, "disabled").get(devices)).set(false);
        field(devices, "registered").setBoolean(devices, true);
        devices.acceptStreams(true);
            devices.acceptStreams(true);
            nativeDolbyHandoff();
            droppedFrameAccountingRecovery();
            sameHandleRearmAndHostRebuildClosedLoop();
            recoverTransport(false);
            recoverTransport(true);
            rejectUnsafeTransfers();
            replaceDac();
            disconnect();
            System.out.println("UsbHandoffChecks: " + checks + " passed");
        } finally {
            output.close();
        }
    }
}
