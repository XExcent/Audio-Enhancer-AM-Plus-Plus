package com.excent.audioenhancer;

import android.app.Application;
import com.excent.audioenhancer.UsbExclusiveOutput.VirtualSession;
import dev.amenhancer.plugin.api.*;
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
                s.emptySinceNs = System.nanoTime() - 1_000_000_000L;
            } else {
                s.lastProgressNs = System.nanoTime() - 4_000_000_000L;
            }
            method.invoke(devices, s);
            return true;
        }).get(3, TimeUnit.SECONDS);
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
        check(s.waitingForInput && !s.failed && s.gate.isOpen() && usb.pauses == pauses + 1
                && output.status().message.contains("等待播放器提供音频"), "starved transport waits with no zero traffic");
        check(s.queueTargetMs == 1500 && output.status().active && a.headFrames() == 1024,
                "underrun expands reserve without disconnect or clock reset");
        check(send(a, ByteBuffer.allocateDirect(4096)) == 4096, "new PCM accepted once");
        await(() -> s.started, "new input automatically restarts");
        usb.completed = 2048;
        usb.queued = 0;
        sample(s, false);
        check(!s.waitingForInput && a.headFrames() == 2048 && usb.opens == opens && usb.pcm.size() == 8192,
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
    }

    @SuppressWarnings("unchecked")
    private static int writeThroughHook(android.media.AudioTrack track, UsbExclusiveOutput.SystemTrack state,
                                        ByteBuffer pcm) throws Exception {
        var tracks = (java.util.Map<android.media.AudioTrack, UsbExclusiveOutput.SystemTrack>)
                field(output, "systemTracks").get(output);
        tracks.put(track, state);
        var hook = UsbExclusiveOutput.class.getDeclaredMethod("handleWriteByteBuffer", PluginChain.class);
        hook.setAccessible(true);
        return (int) hook.invoke(output, new PluginChain() {
            public java.lang.reflect.Executable getExecutable() { throw new AssertionError(); }
            public Object getThisObject() { return track; }
            public Object[] getArgs() { return new Object[]{pcm, pcm.remaining(), 1}; }
            public Object getArg(int i) { return getArgs()[i]; }
            public Object proceed() {
                int count = pcm.remaining();
                pcm.position(pcm.limit());
                return count;
            }
            public Object proceed(Object[] args) { throw new AssertionError("unexpected PCM conversion"); }
        });
    }

    private static void nativeDolbyHandoff() throws Exception {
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
        check(!state.pin(track, manager), "speaker cannot substitute for a reattaching DAC");
        manager.outputs = new android.media.AudioDeviceInfo[]{speaker, usb};
        check(state.pin(track, manager) && state.routed(track), "system playback pinned to USB");
        track.routed = speaker;
        check(!state.routed(track), "route change to speaker rejected");
        check(writeThroughHook(track, state, systemPcm) == 0 && systemPcm.position() == 0,
                "system write refuses a speaker route");
        track.routed = usb;
        check(writeThroughHook(track, state, systemPcm) == 512 && systemPcm.position() == 512,
                "USB system write proceeds exactly once after handback");
        output.setBypassUsbForNativeDolby(false);
        check(!devices.systemTrackReady(), "previous handback cannot authorize a new epoch");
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
        check(Boolean.TRUE.equals(attach.invoke(mixer)), "write and release hooks installed");
        field(mixer, "converting").setInt(mixer, 1);
        mixer.close();
        mixer.close();
        check(audio.registered == null && audio.removals == 1 && registered.get() == 3,
                "master close unregisters devices exactly once but preserves in-flight converter");
        Class<?> pending = Class.forName(UsbOutput34.class.getName() + "$PendingCreation");
        var ctor = pending.getDeclaredConstructor(UsbPcmConverter.Mode.class);
        ctor.setAccessible(true);
        var finish = UsbOutput34.class.getDeclaredMethod("finishCreatedTrack", pending, Object.class, Throwable.class);
        finish.setAccessible(true);
        var track = new android.media.AudioTrack();
        finish.invoke(mixer, ctor.newInstance(UsbPcmConverter.Mode.FLOAT_TO_PCM_32), track, null);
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
        check(registered.get() == 0, "last converted track released all remaining hooks");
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
            app.usb.authorized = false;
            refresh();
            check(!output.status().active && output.status().volume == null, "tail cannot advertise revoked DAC");
            app.usb.authorized = true;
            refresh();
            check(output.status().active && output.status().volume != null, "tail checks held USB permission");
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
            check(INSTANCE.confirmedTail == confirmed + tail && INSTANCE.handle == 0 && !output.isDraining()
                    && !output.status().active, "all tail frames confirmed before disconnect despite preloaded decks");
            output.playSession(standby);
            check(send(standby, retry) == -6 && retry.position() == 0 && INSTANCE.opens == opens,
                    "precreated track cannot reopen DAC after previous owner stops");
            output.endTrack(firstKey, standby, true);
            output.endTrack(secondKey, staged, true);
            check(!output.isDraining() && finished.get() && live.retired, "stop completes deferred exit");
            ByteBuffer leftover = ByteBuffer.allocateDirect(512);
            check(send(live, leftover) == -6 && leftover.position() == 0, "no retired PCM leaks to Android");
            check(!output.status().active, "disabled exclusive output");
            field(output, "enabled").setBoolean(output, true);
            ((AtomicBoolean) field(devices, "disabled").get(devices)).set(false);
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
            check(inactiveAtCleanup.get() && INSTANCE.drains == drains + 2, "inactive before master disconnect");
            field(output, "enabled").setBoolean(output, true);
            ((AtomicBoolean) field(devices, "disabled").get(devices)).set(false);
            devices.acceptStreams(true);
            nativeDolbyHandoff();
            recoverTransport(false);
            recoverTransport(true);
            rejectUnsafeTransfers();
            disconnect();
            System.out.println("UsbHandoffChecks: " + checks + " passed");
        } finally {
            output.close();
        }
    }
}
