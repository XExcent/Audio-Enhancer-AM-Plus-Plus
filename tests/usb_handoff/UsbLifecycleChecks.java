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
        out.close();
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
        if (mode == 7 || mode == 8) Build.VERSION.SDK_INT = 26;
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
        resumeOnSpeaker(mode == 0 || mode == 1 || mode == 6 || mode == 7);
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
        detach();
        check(track.plays == 0 && track.flushes == 0, "detach is never a play request");
    }

    private void freshPlay(boolean early) throws Exception {
        unplug(early);
        track.play();
        check(track.plays == 1 && track.playbackHead == 48000 && track.flushes == 0
                && !tracks.containsKey(track), "explicit play on either side of detach preserves head");
    }

    private void hostClock() throws Exception {
        unplug(true);
        track.playbackHead = 12;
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
        });
        audio.outputs = mode == 6 ? null : new AudioDeviceInfo[]{next};
        if (mode == 7) audio.outputs = new AudioDeviceInfo[]{dac};
        var m = devices.getClass().getDeclaredMethod("handleDetached", int.class, UsbDevice.class);
        m.setAccessible(true);
        m.invoke(devices, 7, old);
        sync();
        audio.outputs = new AudioDeviceInfo[]{next};
        track.routed = next;
        track.play();
        boolean exact = mode == 0 || mode == 1 || mode == 5 || mode == 6;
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

    public static void main(String[] args) throws Exception {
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
        try (var p = new UsbLifecycleChecks()) { p.concurrentExit(); }
        for (int i = 0; i < 3; i++) try (var p = new UsbLifecycleChecks()) { p.tail(i); }
        for (Object a : new Object[]{new byte[80], new short[80], new float[80]})
            try (var p = new UsbLifecycleChecks()) { p.arrayRetry(a); }
        try (var p = new UsbLifecycleChecks()) { p.dualPlay(); }
        Random rng = new Random(166);
        for (int i = 0; i < 128; i++) try (var p = new UsbLifecycleChecks()) { p.randomizedWrite(rng); }
        for (int i = 0; i < 64; i++) try (var p = new UsbLifecycleChecks()) { p.freshPlay(rng.nextBoolean()); }
        System.out.println("UsbLifecycleChecks: " + checks + " passed");
    }
}
