package com.excent.audioenhancer;

import android.app.Application;
import android.hardware.usb.UsbDevice;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import com.excent.audioenhancer.UsbExclusiveOutput.SystemTrack;
import com.excent.audioenhancer.UsbExclusiveOutput.VirtualSession;
import dev.amenhancer.plugin.api.PluginChain;
import dev.amenhancer.plugin.api.PluginContext;

import java.io.File;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveNativeBridge.INSTANCE;

/** Exercise the actual write interceptors with a separate route, physical device and fake JNI clock. */
public final class UsbLifecycleChecks implements AutoCloseable {
    private static int checks;
    private final Application app = new Application();
    private final AudioManager audio = new AudioManager();
    private final AudioTrack track = new AudioTrack();
    private final AudioDeviceInfo dac = new AudioDeviceInfo(11, 101);
    private final AudioDeviceInfo speaker = new AudioDeviceInfo(2, 1);
    private final SystemTrack state = new SystemTrack();
    private final UsbExclusiveOutput out;
    private final UsbAudioDeviceController devices;
    private final ScheduledThreadPoolExecutor lane;
    private final Map<AudioTrack, SystemTrack> tracks;
    private volatile Runnable duringWrite;

    private static Field field(Object owner, String name) throws Exception {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        checks++;
    }

    private static void await(BooleanSupplier predicate) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!predicate.getAsBoolean() && System.nanoTime() < until) Thread.sleep(2);
        if (!predicate.getAsBoolean()) throw new AssertionError("USB lane deadline");
    }

    @SuppressWarnings("unchecked")
    private UsbLifecycleChecks() throws Exception {
        Build.VERSION.SDK_INT = 33;
        app.routeManager = audio;
        audio.outputs = new AudioDeviceInfo[]{dac};
        track.routed = dac;
        PluginContext runtime = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class}, (o, m, a) -> m.getName().equals("getApplication") ? app : null);
        out = new UsbExclusiveOutput(runtime, new UsbExclusiveConfig.Store(new File("unused")));
        devices = (UsbAudioDeviceController) field(out, "devices").get(out);
        lane = (ScheduledThreadPoolExecutor) field(devices, "lane").get(devices);
        field(out, "enabled").setBoolean(out, true);
        ((AtomicBoolean) field(devices, "disabled").get(devices)).set(false);
        field(devices, "registered").setBoolean(devices, true);
        devices.acceptStreams(true);
        tracks = (Map<AudioTrack, SystemTrack>) field(out, "systemTracks").get(out);
        track.deferPlay = () -> out.deferSystemPlay(track);
    }

    private void sync() throws Exception { lane.submit(() -> {}).get(2, TimeUnit.SECONDS); }

    private void system() throws Exception {
        out.setBypassUsbForNativeDolby(true);
        sync();
        tracks.put(track, state);
    }

    private void disable() {
        out.setEnabled(false);
        out.setNativeDolbyRoute(false, false);
    }

    private void detach() throws Exception {
        var m = devices.getClass().getDeclaredMethod("handleDetached", int.class);
        m.setAccessible(true);
        m.invoke(devices, 7);
        sync();
    }

    @Override public void close() throws Exception {
        INSTANCE.rejectFormat = false;
        INSTANCE.holdDrain = false;
        INSTANCE.forcedCloseStatus = 2;
        // Simulate terminal host release for all fixture AudioTracks; the
        // production close path must retain live track tombstones.
        tracks.clear();
        @SuppressWarnings("unchecked") Map<AudioTrack, VirtualSession> virtuals =
                (Map<AudioTrack, VirtualSession>) field(out, "sessions").get(out);
        virtuals.clear();
        out.close();
        devices.close();
        if (!lane.awaitTermination(4, TimeUnit.SECONDS)) throw new AssertionError("USB shutdown timeout");
    }

    private static ByteBuffer pcm(int bytes) { return ByteBuffer.allocateDirect(bytes); }

    private int write(Object source, int offset, int count, int capacity) throws Exception {
        boolean buffer = source instanceof ByteBuffer;
        Method m = out.getClass().getDeclaredMethod(buffer ? "handleWriteByteBuffer" : "handleWriteArray",
                PluginChain.class);
        m.setAccessible(true);
        return (int) m.invoke(out, new PluginChain() {
            public Executable getExecutable() { throw new AssertionError(); }
            public Object getThisObject() { return track; }
            public Object[] getArgs() {
                return buffer ? new Object[]{source, count, 1, 0L} : new Object[]{source, offset, count, 1};
            }
            public Object getArg(int i) { return getArgs()[i]; }
            public Object proceed() {
                Runnable callback = duringWrite;
                if (callback != null) callback.run();
                int n = Math.min(count, capacity);
                if (source instanceof ByteBuffer data) data.position(data.position() + n);
                return n;
            }
            public Object proceed(Object[] args) { throw new AssertionError("unexpected replacement"); }
        });
    }

    private int send(ByteBuffer data, int count, int capacity) throws Exception {
        return write(data, 0, count, capacity);
    }

    private void flush(Runnable operation) throws Exception {
        try {
            out.flushSystemTrack(new PluginChain() {
                public Executable getExecutable() { throw new AssertionError(); }
                public Object getThisObject() { return track; }
                public Object[] getArgs() { return new Object[0]; }
                public Object getArg(int i) { throw new AssertionError(); }
                public Object proceed() { operation.run(); return null; }
                public Object proceed(Object[] args) { throw new AssertionError(); }
            });
        } catch (Throwable t) { throw new Exception(t); }
    }

    private void resumeOnSpeaker(boolean allow) throws Exception {
        track.playState = 2;
        track.plays = 0;
        disable();
        app.usb.authorized = app.usb.enumerated = false;
        audio.outputs = new AudioDeviceInfo[]{speaker};
        track.routed = speaker;
        detach();
        track.play();
        check(track.plays == (allow ? 1 : 0) && tracks.containsKey(track) != allow
                && (track.preferred == null) == allow, "resume only after verified completion");
    }

    private void flushBoundary(int mode) throws Exception {
        system();
        if (mode == 3) tracks.put(track, new SystemTrack(null, false));
        track.play();
        track.playbackHead = 12;
        check(send(pcm(512), 512, 512) == 512, "queue 128 frames with 12 played");
        if (mode != 0) track.playState = mode == 2 ? 1 : 2;
        if (mode == 4) {
            flush(() -> {
                track.play();
                try { send(pcm(512), 512, 128); }
                catch (Exception e) { throw new AssertionError(e); }
                track.playState = 2;
            });
        } else if (mode == 5) {
            try {
                flush(() -> { throw new IllegalStateException(); });
                throw new AssertionError("flush failure swallowed");
            } catch (Exception e) { check(e.getCause() instanceof IllegalStateException, "flush exception"); }
        } else flush(() -> { if (mode != 3) track.flush(); });
        boolean reset = mode == 1 || mode == 2;
        check(track.flushes == (reset ? 1 : 0), "only paused or stopped stream flushes");
        resumeOnSpeaker(reset);
    }

    private void partialFlush() throws Exception {
        system();
        track.play();
        var data = pcm(512);
        check(send(data, 512, 128) == 128, "partial before no-op flush");
        flush(track::flush);
        disable();
        check(track.flushes == 0 && send(data, 128, 128) == 128, "retry after no-op flush");
        track.routed = speaker;
        check(send(data, 256, 256) == 0 && data.position() == 256, "unconsumed tail stays guarded");
    }

    private void duplicateRetry(int mode) throws Exception {
        if (mode == 7 || mode == 8) {
            Build.VERSION.SDK_INT = 26;
            system();
            track.play();
            check(send(pcm(512),512,512)==0, "API26 has no public AudioPort address, no automatic fallback");
            ByteBuffer first = pcm(512);
            state.account(first,0,512,128);
            ByteBuffer unrelated = pcm(512).position(128);
            if (mode == 8) unrelated.put(200,(byte)7);
            state.account(unrelated,128,384,384);
            check(!state.clean(), "API26 direct content never certifies owner");
            return;
        }
        system();
        track.play();
        ByteBuffer first = mode == 1 ? ByteBuffer.allocate(512) : pcm(512);
        check(send(first, 512, 128) == 128, "initial buffer");
        ByteBuffer retry = first.duplicate();
        if (mode == 2) retry = pcm(512).position(128);
        if (mode == 3) retry.position(124);
        if (mode == 4) track.playbackHead = 127;
        if (mode == 5 || mode == 8) retry = pcm(512).put(200, (byte) 7).position(128);
        if (mode == 6) disable();
        check(send(retry, 128, 128) == 128 && first.position() == 128, "independent retry cursor");
        check(send(retry.duplicate(), 256, 256) == 256, "final view");
        if (mode == 6) check(tracks.containsKey(track), "direct views require explicit resume");
        resumeOnSpeaker(mode == 1);
    }

    private void randomizedWrite(Random rng) throws Exception {
        system();
        track.play();
        int n = (1 + rng.nextInt(63)) * 4;
        int op = rng.nextInt(4);
        var data = pcm(512);
        check(send(data, 512, n) == n, "initial partial");
        if (op != 3) disable();
        if (op == 1 || op == 3) {
            int step = (1 + rng.nextInt(63)) * 4;
            check(send(data, step, step) == step, "smaller contiguous retry");
        } else if (op == 2) {
            check(send(data, data.remaining(), 4) == 4, "another partial retry");
        }
        int left = data.remaining();
        track.routed = speaker;
        check(send(data, left, left) == 0 && data.remaining() == left, "no pending bytes on speaker");
        track.routed = dac;
        check(send(data, left, left) == left && !data.hasRemaining() && tracks.containsKey(track) == (op == 3),
                "only the last byte resolves a pending request");
    }

    private void arrayRetry(Object data) throws Exception {
        system();
        track.play();
        check(write(data, 8, 64, 16) == 16, "array partial");
        disable();
        check(write(data, 24, 16, 16) == 16 && tracks.containsKey(track), "array offset and element count");
        track.routed = speaker;
        check(write(data, 40, 32, 32) == 0, "array guard");
        track.routed = dac;
        check(write(data, 40, 32, 32) == 32 && !tracks.containsKey(track), "array completion");
    }

    private void concurrentExit() throws Exception {
        system();
        track.play();
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var second = pcm(256);
        duringWrite = () -> {
            entered.countDown();
            try { finish.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        };
        try (var pool = Executors.newSingleThreadExecutor()) {
            var writer = pool.submit(() -> send(pcm(512), 512, 512));
            check(entered.await(2, TimeUnit.SECONDS), "writer entered");
            duringWrite = null;
            disable();
            check(send(second, 256, 256) == 0, "concurrent writer denied");
            finish.countDown();
            check(writer.get(2, TimeUnit.SECONDS) == 512, "first writer completed");
            track.routed = speaker;
            check(send(second, 256, 256) == 0 && second.position() == 0, "first writer cannot retire second");
        }
    }

    private void unplug(boolean early) throws Exception {
        system();
        track.play();
        check(send(pcm(512), 512, 512) == 512, "clean playback");
        track.playState = 2;
        track.plays = 0;
        disable();
        app.usb.authorized = app.usb.enumerated = false;
        audio.outputs = new AudioDeviceInfo[]{speaker};
        track.routed = speaker;
        if (early) track.play();
        int explicitPlays = track.plays;
        detach();
        check(track.plays == explicitPlays && track.flushes == 0, "detach is never a play request");
    }

    private void freshPlay(boolean early) throws Exception {
        unplug(early);
        if (track.plays == 0) track.play();
        check(track.plays == 1 && track.playbackHead == 48000 && track.flushes == 0
                && !tracks.containsKey(track), "explicit play on either side of detach preserves head");
    }

    private void hostClock() throws Exception {
        track.playbackHead = 12;
        unplug(true);
        track.play();
        check(track.plays == 0 && tracks.containsKey(track), "undrained Android queue remains pinned");
        class Sink {
            AudioTrack audioTrack = track;
            long writtenFrames = 128, trackedPosition = 12;
            void flush() { audioTrack = null; writtenFrames = trackedPosition = 0; }
        }
        var sink = new Sink();
        var flush = Sink.class.getDeclaredMethod("flush");
        flush.setAccessible(true);
        out.resumeHost(sink, field(sink, "audioTrack"), flush);
        check(sink.audioTrack == null && sink.writtenFrames == 0 && sink.trackedPosition == 0
                && track.flushes == 0 && track.plays == 0, "sink owns queue and clock reset");
        check(send(pcm(64), 64, 64) == -6, "stale sink writes blocked until async release");
    }

    private void pendingRetry() throws Exception {
        system();
        track.play();
        var data = pcm(512);
        check(send(data, 512, 128) == 128, "unconsumed audio before pause");
        track.playState = 2;
        track.plays = 0;
        disable();
        app.usb.authorized = app.usb.enumerated = false;
        track.play();
        detach();
        track.routed = speaker;
        track.play();
        check(send(data, 384, 384) == 0 && track.plays == 0 && data.position() == 128,
                "external and internal retries cannot unpin pending data");
    }

    private void systemPermission() throws Exception {
        system();
        track.play();
        check(send(pcm(128), 128, 128) == 128, "first authorized system write");
        app.usb.authorized = false;
        devices.snapshot();
        var data = pcm(128);
        check(send(data, 128, 128) == 0 && data.position() == 0, "revocation invalidates cached route");
        app.usb.authorized = true;
        state.resetWait();
        check(send(data, 128, 128) == 128, "authorized same DAC may be rebound");
        int permissions = app.usb.permissionChecks;
        for (int i = 0; i < 16; i++) {
            data.clear();
            if (send(data, 128, 128) != 128) throw new AssertionError("warm write");
        }
        check(app.usb.permissionChecks - permissions < 16, "normal writes do not issue Binder queries per packet");
        app.usb.authorized = false;
        // Simulate expiry without an Android broadcast or a status refresh.
        field(state, "nextPermissionCheck").setLong(state, System.nanoTime() - 1);
        data.clear();
        check(send(data, 128, 128) == 0 && data.position() == 0, "periodic permission check rejects silent loss");
    }

    private void actualRouteIdentity(int api) throws Exception {
        Build.VERSION.SDK_INT=api;
        system();
        track.play();
        check(send(pcm(16),16,16)==16,"verified initial route");
        var replacement = new AudioDeviceInfo(dac.getType(),dac.getId(),"same id, different attachment",
                "/dev/bus/usb/001/008");
        // Actual route changes before enumeration, USB broadcast or permission
        // cache expiry. The old ID is unchanged; the original buffer stays owned.
        track.routed = replacement;
        field(state,"nextPermissionCheck").setLong(state,System.nanoTime()+300_000_000L);
        var data=pcm(16);
        check(send(data,16,16)==0 && data.position()==0,
                "F02 same actual port id with different public address cannot consume PCM API"+api);
        track.routed=dac;
        state.resetWait();
        check(send(data,16,16)==16,"verified original route can consume same buffer");
        if (api>=36) {
            track.secondary=new AudioDeviceInfo(dac.getType(),dac.getId(),"other path mirror","/dev/bus/usb/001/008");
            var mirrored=pcm(16);
            check(send(mirrored,16,16)==0 && mirrored.position()==0,"full actual route list rejects mismatching mirror");
            track.secondary=null;
        }
    }

    private void ambiguous(boolean beforePin) throws Exception {
        system();
        if (beforePin) {
            detach();
            app.usb.replacement = new UsbDevice() {
                public int getDeviceId() { return 8; }
                public String getProductName() { return "Different"; }
            };
        } else app.usb.extra = new UsbDevice() { public int getDeviceId() { return 8; } };
        track.play();
        check(track.plays == 0 && send(pcm(512), 512, 512) == 0, "ambiguous physical identity");
    }

    @SuppressWarnings("unchecked")
    private void unsupportedFormat() throws Exception {
        var session = new VirtualSession(44100, 2, 2, 8192);
        ((Map<AudioTrack, VirtualSession>) field(out, "sessions").get(out)).put(track, session);
        INSTANCE.rejectFormat = true;
        out.playSession(session);
        sync();
        sync();
        check(session.stream.fallback, "initial unsupported format eligible");
        track.routed = speaker;
        track.playState = 1;
        var data = pcm(512);
        check(send(data, 512, 512) == 0 && data.position() == 0, "default USB is not a routed track");
        track.routed = dac;
        check(send(data, 512, 512) == 512 && track.plays == 1, "real DAC permits fallback exactly once");
        track.routed = speaker;
        check(send(pcm(64), 64, 64) == 0, "fallback remains protected");
        track.routed = dac;
        app.usb.authorized = false;
        devices.snapshot();
        check(send(pcm(64), 64, 64) == 0, "revocation also invalidates a non-Dolby fallback");
    }

    private void replacedPort(int mode) throws Exception {
        system();
        if (mode == 1 || mode == 2 || mode == 7) {
            track.play();
            check(send(pcm(512), 512, 512) == 512, "initial port 101");
        }
        var old = new UsbDevice();
        app.usb.replacement = new UsbDevice() {
            public int getDeviceId() { return 8; }
            public String getProductName() { return mode == 3 ? "Mock DAC" : "New DAC"; }
        };
        var next = new AudioDeviceInfo(11, 103, switch (mode) {
            case 2, 3, 7 -> "Mock DAC";
            case 4 -> "USB Audio";
            case 5 -> "Fixture New DAC";
            default -> "New DAC";
        }, (mode == 0 || mode == 1 || mode == 5 || mode == 6) ? "/dev/bus/usb/001/008" : "card=1;device=0");
        audio.outputs = mode == 6 ? null : new AudioDeviceInfo[]{next};
        if (mode == 7) audio.outputs = new AudioDeviceInfo[]{dac};
        var m = devices.getClass().getDeclaredMethod("handleDetached", int.class, UsbDevice.class);
        m.setAccessible(true);
        m.invoke(devices, 7, old);
        sync();
        audio.outputs = new AudioDeviceInfo[]{next};
        track.routed = next;
        track.play();
        // Mode 1 had a previously pinned PCM owner; a physically new DAC
        // requires a new track, even if the replacement exact port is known.
        boolean exact = mode == 0 || mode == 5 || mode == 6;
        var data = pcm(512);
        check(send(data, 512, 512) == (exact ? 512 : 0) && data.position() == (exact ? 512 : 0),
                "late detach and port reassignment " + mode);
        if (!exact) {
            field(state, "waitingSince").setLong(state, System.nanoTime() - 4_000_000_000L);
            field(state, "lastPin").setLong(state, 0L);
            check(send(data, 512, 512) == -6 && data.position() == 0, "timeout never bypasses guard");
        }
    }

    private void permissionFailure(boolean persistent) throws Exception {
        var session = new VirtualSession(44100, 2, 2, 8192);
        out.playSession(session);
        sync();
        var original = session.stream;
        check(out.submit(session, pcm(4096), 4096, 1) == 4096, "authorized stream");
        sync();
        app.usb.permissionErrors = persistent ? 100 : 1;
        check(devices.snapshot().authorized != persistent, "one bounded permission retry");
        sync();
        var data = pcm(256);
        int result = out.submit(session, data, 256, 1);
        check(session.stream == original && original.failed == persistent
                && result == (persistent ? -6 : 256) && data.position() == (persistent ? 0 : 256),
                "preserve queue only after verified permission");
    }

    private void revoke(boolean pause) throws Exception {
        var s = new VirtualSession(44100, 2, 2, 8192);
        out.playSession(s);
        sync();
        out.submit(s, pcm(4096), 4096, 1);
        if (pause) out.pauseSession(s);
        sync();
        int plays = INSTANCE.plays;
        app.usb.authorized = false;
        if (pause) out.playSession(s);
        else await(() -> s.stream.retiring);
        await(() -> s.stream.released.get() && !out.status().active);
        sync();
        var data = pcm(256);
        check(out.submit(s, data, 256, 1) == -6 && data.position() == 0 && INSTANCE.plays == plays
                && !out.status().active, "lost permission retires transport before resume or next poll");
    }

    private void tail(int mode) throws Exception {
        audio.level = 6;
        var a = new VirtualSession(44100, 2, 2, 8192);
        out.playSession(a);
        sync();
        out.submit(a, pcm(8192), 8192, 1);
        await(() -> a.stream.started);
        var owner = a.stream;
        if (mode == 1) {
            // Test.4 starts at first nonzero; establish a genuinely louder
            // current DAC level through the explicit verified slider first.
            out.setVolume(owner.volume, 6);
            await(() -> owner.volume.value == 6 && audio.level == 6);
        }
        var view = owner.volume;
        float before = INSTANCE.level;
        int drains = INSTANCE.drains;
        INSTANCE.holdDrain = true;
        try {
            out.endTrack(track, a, false);
            await(() -> INSTANCE.drains > drains);
            if (mode == 0) {
                var b = new VirtualSession(48000, 2, 4, 8192);
                out.playSession(b);
                out.endTrack(new AudioTrack(), b, false);
                check(devices.snapshot().stream == owner, "second stop cannot steal the audible tail");
                out.setVolume(view, 0);
                await(() -> INSTANCE.level == 0);
            } else if (mode == 1) {
                var hint = devices.getClass().getDeclaredMethod("volumeHint");
                hint.setAccessible(true);
                audio.level = 2;
                hint.invoke(devices);
                await(() -> INSTANCE.level < before);
                float lower = INSTANCE.level;
                check(lower > 0f && lower <= .018f, "same-route nonzero reduction");
                audio.level = 10;
                int reads = audio.reads;
                hint.invoke(devices);
                await(() -> audio.reads > reads);
                check(INSTANCE.level == lower, "tail never amplified");
                audio.level = 0;
                hint.invoke(devices);
                await(() -> INSTANCE.level == 0);
            } else {
                app.usb.authorized = false;
                devices.snapshot();
                await(() -> owner.released.get() && !out.status().active);
                check(owner.cancelDrain && !out.status().active, "revoke cancels held tail");
                return;
            }
            check(INSTANCE.level == 0f && INSTANCE.queued > 0, "mute reaches audible queue");
        } finally {
            INSTANCE.confirmTail();
            INSTANCE.holdDrain = false;
            sync();
        }
    }

    private void dualPlay() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 100; i++) {
                var a = new VirtualSession(44100, 2, 2, 8192);
                var b = new VirtualSession(48000, 2, 4, 8192);
                var start = new CyclicBarrier(2);
                var fa = pool.submit(() -> { start.await(); out.playSession(a); return true; });
                var fb = pool.submit(() -> { start.await(); out.playSession(b); return true; });
                fa.get(2, TimeUnit.SECONDS);
                fb.get(2, TimeUnit.SECONDS);
                sync();
                check((a.stream == null) != (b.stream == null), "one owner");
                var holder = a.stream == null ? b : a;
                var waiting = holder == a ? b : a;
                var data = pcm(256);
                check(out.submit(waiting, data, 256, 1) == 0 && data.position() == 0, "busy leaves input");
                out.pauseSession(holder);
                out.submit(waiting, data, 256, 1);
                sync();
                check(waiting.stream == devices.owner() && holder.stream.retiring && !waiting.stream.failed,
                        "handoff after pause");
                out.releaseSession(waiting, true);
                out.releaseSession(holder, true);
                sync();
            }
        }
    }

    private void closeReceiptSafety() throws Exception {
        var session = new VirtualSession(44100, 2, 2, 8192);
        out.playSession(session);
        sync();
        var stream = session.stream;
        var connection = stream.connection;
        check(connection != null && stream.handle != 0, "real lease before mock close");
        INSTANCE.forcedCloseStatus = 1;
        out.releaseSession(session, true);
        sync();
        check(devices.outputPending() && !connection.closed && !stream.released.get(),
                "pending close retains FD and output lease");
        out.setBypassUsbForNativeDolby(true);
        sync();
        check(!devices.systemTrackReady(), "pending close cannot certify handback");
        INSTANCE.forcedCloseStatus = 2;
        await(() -> stream.released.get());
        check(connection.closed && !devices.outputPending(), "exact receipt retires FD and lease");
    }

    private void failedCloseQuarantine() throws Exception {
        var session = new VirtualSession(44100,2,2,8192);
        out.playSession(session);
        sync();
        var stream = session.stream;
        var connection = stream.connection;
        INSTANCE.forcedCloseStatus = 4;
        out.releaseSession(session,true);
        sync();
        out.setBypassUsbForNativeDolby(true);
        sync();
        check(devices.outputPending() && devices.routeQuarantined() && !connection.closed
                && !devices.systemTrackReady(), "failed close retains quarantine forever, no handback");
        // Fixture cleanup only: simulate process death, not application recovery.
        INSTANCE.forcedCloseStatus=2;
        INSTANCE.closeStatus(stream.handle);
        INSTANCE.forgetClose(stream.handle);
    }

    private void ordinaryAndDenied() throws Exception {
        var guard = out.getClass().getDeclaredMethod("guardNewTrack");
        guard.setAccessible(true);
        app.usb.enumerated=false;
        check(!(boolean)guard.invoke(out), "no target or lease: ordinary output not intercepted");
        app.usb.enumerated=true;
        app.usb.authorized=false;
        check((boolean)guard.invoke(out), "target without permission stays guarded");
        app.usb.authorized=true;
        var session = new VirtualSession(44100,2,2,8192);
        out.playSession(session);
        sync();
        INSTANCE.forcedCloseStatus=1;
        out.releaseSession(session,true);
        sync();
        disable();
        check((boolean)guard.invoke(out), "disabled request cannot bypass existing closing lease");
        INSTANCE.forcedCloseStatus=2;
        await(() -> !devices.outputPending());
        await(() -> !out.isDraining());
        check(!(boolean)guard.invoke(out), "after verified closure ordinary tracks are permitted");
    }

    private void pendingPlaybackGuard() throws Exception {
        system();
        track.play();
        track.playbackHead = 0;
        disable();
        check(send(pcm(512), 512, 512) == 512 && tracks.containsKey(track),
                "complete write does not release unplayed PCM");
        track.routed = speaker;
        check(send(pcm(64), 64, 64) == 0 && tracks.containsKey(track),
                "old guard remains after route changed");
        track.playState = 2;
        flush(track::flush);
        check(tracks.containsKey(track), "zero-head flush cannot prove discarded unplayed queue");
        track.release();
        field(state,"terminalRelease").setBoolean(state,true);
        var departed=out.getClass().getDeclaredMethod("finishSystemTrack",AudioTrack.class,SystemTrack.class,boolean.class);
        departed.setAccessible(true);departed.invoke(out,track,state,false);
        check(!tracks.containsKey(track), "confirmed platform release after ambiguous flush permits exit");
    }

    private void nativeSystemLeaseBlocksStereo() throws Exception {
        system();
        track.play();
        check(send(pcm(512),512,512)==512, "verified system lease plays");
        // 128 frames accepted, only 32 presented: actual pause+flush resets
        // a positive head to zero, unlike a short-circuited zero-head operation.
        track.playbackHead=32;
        out.setNativeDolbyRoute(false,false);
        var stereo = new VirtualSession(44100,2,2,8192);
        out.playSession(stereo);
        sync();
        check(stereo.stream==null && devices.owner()==null, "new stereo cannot claim old system lease");
        track.playState=2;
        flush(track::flush);
        var data=pcm(256);
        out.submit(stereo,data,256,1);
        sync();
        check(stereo.stream!=null && stereo.stream==devices.owner(), "acknowledged system flush releases DAC lease");
        out.releaseSession(stereo,true);
        sync();
    }

    private void staleDetachEpoch() throws Exception {
        var epoch = devices.getClass().getDeclaredMethod("attachmentEpoch", int.class);
        epoch.setAccessible(true);
        long old = (long) epoch.invoke(devices, 7);
        var m = devices.getClass().getDeclaredMethod("handleDetached", int.class, UsbDevice.class, long.class);
        m.setAccessible(true);
        m.invoke(devices,7,new UsbDevice(),old);
        sync();
        // Captured old event is deliberately delivered again after current attach.
        @SuppressWarnings("unchecked") var ids = (java.util.Set<Integer>) field(devices,"detachedIds").get(devices);
        ids.remove(7);
        var session = new VirtualSession(44100,2,2,8192);
        out.playSession(session);
        sync();
        var owner = devices.owner();
        check(owner != null && owner.attachmentEpoch != old, "new attachment lease");
        m.invoke(devices,7,new UsbDevice(),old);
        sync();
        check(devices.owner() == owner && !owner.failed, "stale captured DETACH cannot retire replacement");
    }

    // Android Handler.post is an enqueue, not a call into the UI thread from
    // the USB worker. Fence the real controller worker and dispatch queued main
    // callbacks at named causal boundaries, with no sleeps or guessed delay.
    private static void settleDelayedMode(ScheduledThreadPoolExecutor lane) throws Exception {
        for (int pass = 0; pass < 16; pass++) {
            if (!lane.isShutdown()) {
                try { lane.submit(() -> {}).get(4, TimeUnit.SECONDS); }
                catch (java.util.concurrent.RejectedExecutionException stopped) {
                    if (!lane.isShutdown()) throw stopped;
                }
            }
            if (!android.os.Handler.hasPosted()) return;
            android.os.Handler.drainPosted();
        }
        throw new AssertionError("delayed mode fixture did not reach queued main/worker boundary");
    }

    /** Real controller callback/release path, with only pre-existing host observation seeded. */
    @SuppressWarnings("unchecked")
    private static void delayedModeFailure() throws Exception { delayedModeFailure(false); }

    @SuppressWarnings("unchecked")
    private static void delayedModeFailure(boolean queuedMain) throws Exception {
        int previousApi = Build.VERSION.SDK_INT;
        Build.VERSION.SDK_INT = 34;
        Application app = new Application();
        app.routeManager = new AudioManager();
        app.routeManager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};
        var failureLogs = new java.util.ArrayList<Throwable>();
        var hookCount = new java.util.concurrent.atomic.AtomicInteger();
        var failHooks = new AtomicBoolean();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var hooks = (dev.amenhancer.plugin.api.PluginHooks) Proxy.newProxyInstance(
                dev.amenhancer.plugin.api.PluginHooks.class.getClassLoader(),
                new Class<?>[]{dev.amenhancer.plugin.api.PluginHooks.class}, (p,m,a) -> {
                    if (failHooks.get() && m.getName().equals("hook")) {
                        attempts.incrementAndGet();
                        throw new IllegalStateException("synthetic hook registration failure");
                    }
                    hookCount.incrementAndGet();
                    return (dev.amenhancer.plugin.api.PluginRegistration) hookCount::decrementAndGet;
                });
        PluginContext runtime = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class}, (p,m,a) -> switch(m.getName()) {
                    case "getApplication" -> app;
                    case "getHooks" -> hooks;
                    case "log" -> {
                        if (a.length > 1 && a[1] instanceof Throwable t
                                && String.valueOf(a[0]).contains("delayed output transition failed")) failureLogs.add(t);
                        yield null;
                    }
                    default -> null;
                });
        // Use the same queued-main semantics as the real production Handler.
        // The old inline fake allowed the control worker to impersonate main.
        boolean previousDeferredPosts = android.os.Handler.deferPosts;
        if (queuedMain) android.os.Handler.deferPosts = true;
        AudioOutputController controller = new AudioOutputController(runtime,
                new UsbExclusiveConfig.Store(new File("unused-delayed-fixture")));
        UsbExclusiveOutput exclusive = (UsbExclusiveOutput)field(controller,"exclusive").get(controller);
        UsbOutput34 system = (UsbOutput34)field(controller,"bitPerfect").get(controller);
        UsbAudioDeviceController devices = (UsbAudioDeviceController)field(exclusive,"devices").get(exclusive);
        ScheduledThreadPoolExecutor lane = (ScheduledThreadPoolExecutor)field(devices,"lane").get(devices);
        // The lightweight fixture omits Android's receiver/lifecycle registration.
        // Model its already-registered state so failure is injected at actual hook setup.
        boolean closed = false;
        try {
            controller.apply(Settings.defaults().withSwitch(Settings.Feature.USB,true)
                    .withSwitch(Settings.Feature.BIT_PERFECT,true));
            if (queuedMain) settleDelayedMode(lane);
            AudioRouteAuthority authority = (AudioRouteAuthority) field(controller, "authority").get(controller);
            check(authority.mode() == AudioRouteAuthority.Mode.SYSTEM_MIXER, "initial system mixer grant");
            var writeHooks = system.getClass().getDeclaredMethod("ensureWriteHooks");
            var releaseHook = system.getClass().getDeclaredMethod("ensureReleaseHook");
            writeHooks.setAccessible(true); releaseHook.setAccessible(true);
            check((boolean)writeHooks.invoke(system) && (boolean)releaseHook.invoke(system), "old system guards installed");
            authority.beginCreation();
            AudioTrack old = new AudioTrack();
            authority.finishCreation(old, null);
            field(system,"enabled").setBoolean(system,true);
            field(system,"converting").setInt(system,1);
            Class<?> pending = Class.forName(UsbOutput34.class.getName()+"$PendingCreation");
            var ctor = pending.getDeclaredConstructor(UsbPcmConverter.Mode.class,int.class);
            ctor.setAccessible(true);
            var finish = system.getClass().getDeclaredMethod("finishCreatedTrack",pending,Object.class,Throwable.class);
            finish.setAccessible(true);
            finish.invoke(system,ctor.newInstance(UsbPcmConverter.Mode.FLOAT_TO_PCM_32,2),old,null);
            var retiring = (java.util.Set<AudioTrack>)field(system,"retiringTracks").get(system);
            var converters = (Map<AudioTrack,UsbWriteInterceptor>)field(system,"conversions").get(system);
            Settings desired = Settings.defaults().withSwitch(Settings.Feature.USB,true)
                    .withSwitch(Settings.Feature.USB_EXCLUSIVE,true);
            failHooks.set(true);
            controller.apply(desired);
            if (queuedMain) settleDelayedMode(lane);
            check(retiring.contains(old) && converters.containsKey(old) && hookCount.get() >= 8
                    && !field(exclusive,"enabled").getBoolean(exclusive) && attempts.get()==0,
                    "old track guard retained and exclusive setup not attempted before release");
            var released = system.getClass().getDeclaredMethod("stopped",AudioTrack.class,boolean.class);
            released.setAccessible(true);
            old.release();
            authority.confirmedRelease(old);
            released.invoke(system,old,true); // actual platform receipt wakes latest route transaction
            if (queuedMain) settleDelayedMode(lane);
            check(failureLogs.size()==1 && attempts.get()==1 && retiring.isEmpty() && converters.isEmpty(),
                    "release acknowledged then delayed failure logged without escaping Handler");
            check(authority.desired()==AudioRouteAuthority.Mode.EXCLUSIVE
                    && authority.mode() != AudioRouteAuthority.Mode.EXCLUSIVE
                    && authority.notice() != null && !controller.exclusiveStatus().active && devices.owner()==null
                    && !field(devices,"acceptingStreams").getBoolean(devices),
                    "desired exclusive retained; failed hook setup closes admission and has no effective output");
            boolean synchronousFailure = false;
            try { controller.apply(desired); }
            catch (IllegalStateException expected) { synchronousFailure = true; }
            if (queuedMain) settleDelayedMode(lane);
            check(synchronousFailure && attempts.get()==2 && desired.enabled(Settings.Feature.USB_EXCLUSIVE)
                    && !controller.exclusiveStatus().active,
                    "explicit reapply retries setup, reports synchronous failure, leaves settings unchanged");
            // Necessary receiver registration failure is now actually injected,
            // not an accidental missing method in the lightweight fixture.
            devices.stopListening();
            app.failReceiverRegistration = true;
            boolean startupFailed = false;
            try { controller.apply(desired); }
            catch (IllegalStateException expected) { startupFailed=true; }
            if (queuedMain) settleDelayedMode(lane);
            check(startupFailed && !devices.listenerReady()
                    && !field(devices,"acceptingStreams").getBoolean(devices)
                    && !controller.exclusiveStatus().active, "failed listener latches inactive admission");
            app.failReceiverRegistration = false;
            try { controller.apply(desired); }
            catch (IllegalStateException expected) { /* fake hook registration remains unavailable */ }
            if (queuedMain) settleDelayedMode(lane);
            check(attempts.get()>=3, "same desired request retries after listener startup failure");
            controller.close(); closed=true;
            if (queuedMain) settleDelayedMode(lane);
            check(hookCount.get()==0 && app.routeManager.registered==null, "close releases all fixture hooks and device callbacks");
        } finally {
            if(!closed) controller.close();
            devices.close();
            lane.awaitTermination(4,TimeUnit.SECONDS);
            if (queuedMain) {
                android.os.Handler.drainPosted();
                android.os.Handler.deferPosts = previousDeferredPosts;
            }
            Build.VERSION.SDK_INT = previousApi;
        }
    }

    public static void main(String[] args) throws Exception {
        delayedModeFailure(); delayedModeFailure(true);
        // The four former static route-token helper assertions are superseded
        // by UsbRouteAuthorityChecks' actual joined transition + intent permutations:
        // the helper no longer exists and cannot approve an owner on its own.
        java.util.List<Throwable> delayedErrors = new java.util.ArrayList<>();
        AudioOutputController.guardedTransition(() -> { throw new IllegalStateException("hook setup"); }, delayedErrors::add).run();
        AudioOutputController.guardedTransition(() -> { throw new UnsatisfiedLinkError("JNI setup"); }, delayedErrors::add).run();
        java.util.concurrent.atomic.AtomicBoolean delayedRan = new java.util.concurrent.atomic.AtomicBoolean();
        AudioOutputController.guardedTransition(() -> delayedRan.set(true), delayedErrors::add).run();
        check(delayedErrors.size() == 2 && delayedRan.get(), "deferred setup errors reported without escaping main Handler");
        try (var p = new UsbLifecycleChecks()) { p.closeReceiptSafety(); }
        try (var p = new UsbLifecycleChecks()) { p.ordinaryAndDenied(); }
        try (var p = new UsbLifecycleChecks()) { p.pendingPlaybackGuard(); }
        try (var p = new UsbLifecycleChecks()) { p.staleDetachEpoch(); }
        try (var p = new UsbLifecycleChecks()) { p.nativeSystemLeaseBlocksStereo(); }
        for (boolean b : new boolean[]{true, false}) {
            try (var p = new UsbLifecycleChecks()) { p.permissionFailure(b); }
            try (var p = new UsbLifecycleChecks()) { p.ambiguous(b); }
            try (var p = new UsbLifecycleChecks()) { p.revoke(b); }
        }
        for (int i = 0; i < 9; i++) {
            if (i < 8) try (var p = new UsbLifecycleChecks()) { p.replacedPort(i); }
            try (var p = new UsbLifecycleChecks()) { p.duplicateRetry(i); }
            if (i < 6) try (var p = new UsbLifecycleChecks()) { p.flushBoundary(i); }
        }
        try (var p = new UsbLifecycleChecks()) { p.partialFlush(); }
        try (var p = new UsbLifecycleChecks()) { p.unsupportedFormat(); }
        try (var p = new UsbLifecycleChecks()) { p.hostClock(); }
        try (var p = new UsbLifecycleChecks()) { p.pendingRetry(); }
        try (var p = new UsbLifecycleChecks()) { p.systemPermission(); }
        for (int api : new int[]{33,36}) try (var p = new UsbLifecycleChecks()) { p.actualRouteIdentity(api); }
        try (var p = new UsbLifecycleChecks()) { p.concurrentExit(); }
        for (int i = 0; i < 3; i++) try (var p = new UsbLifecycleChecks()) { p.tail(i); }
        for (Object a : new Object[]{new byte[80], new short[80], new float[80]})
            try (var p = new UsbLifecycleChecks()) { p.arrayRetry(a); }
        try (var p = new UsbLifecycleChecks()) { p.dualPlay(); }
        Random rng = new Random(166);
        for (int i = 0; i < 128; i++) try (var p = new UsbLifecycleChecks()) { p.randomizedWrite(rng); }
        for (int i = 0; i < 64; i++) try (var p = new UsbLifecycleChecks()) { p.freshPlay(rng.nextBoolean()); }
        try (var p = new UsbLifecycleChecks()) { p.failedCloseQuarantine(); }
        System.out.println("UsbLifecycleChecks: " + checks + " passed");
    }
}
