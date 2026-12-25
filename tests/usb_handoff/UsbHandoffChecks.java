package com.excent.audioenhancer;

import android.app.Application;
import com.excent.audioenhancer.UsbExclusiveOutput.VirtualSession;
import dev.amenhancer.plugin.api.PluginContext;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.Arrays;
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
    }

    private static void disconnect() throws Exception {
        var s = new VirtualSession(44100, 2, 2, 8192);
        play(s);
        app.usb.authorized = false;
        refresh();
        check(!output.status().active, "permission lost");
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

    public static void main(String[] args) throws Exception {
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
            refresh();
            check(output.status().active, "authorized idle DAC");
            AtomicBoolean lostRoute = new AtomicBoolean();
            try (var subscription = output.observe(status -> {
                if (!status.active) lostRoute.set(true);
            })) {
                handoff();
                prefill(48000, 4, 8);
                prefill(44100, 2, 4);
                check(!lostRoute.get(), "no false disconnect published during handoffs or priming");
            }
            output.setEnabled(false);
            check(!output.status().active, "disabled exclusive output");
            field(output, "enabled").setBoolean(output, true);
            ((AtomicBoolean) field(devices, "disabled").get(devices)).set(false);
            rejectUnsafeTransfers();
            disconnect();
            System.out.println("UsbHandoffChecks: " + checks + " passed");
        } finally {
            output.close();
        }
    }
}
