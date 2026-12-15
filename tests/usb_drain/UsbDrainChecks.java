package com.excent.audioenhancer;

import android.app.Application;
import android.hardware.usb.UsbDeviceConnection;
import com.excent.audioenhancer.UsbAudioDeviceController.ActiveStream;
import dev.amenhancer.plugin.api.PluginContext;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Exercise the real controller and volume executor. Only Android I/O and JNI are doubles. */
public final class UsbDrainChecks {
    static int checks;
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    static void await(CountDownLatch latch) {
        try { if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("volume timeout"); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }

    static Field field(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static final class Fixture implements AutoCloseable {
        final UsbAudioDeviceController controller;
        final ActiveStream stream = new ActiveStream(7, 48000, 2, 16, 2, 2, "fake", false, 120, 1, "");
        final UsbDeviceConnection conn = new UsbDeviceConnection();
        final UsbVolumeWorker worker;
        final ScheduledThreadPoolExecutor executor;

        Fixture(int index, boolean hardware) throws Exception {
            UsbNativeBridge.reset();
            UsbMediaVolume.index = index;
            PluginContext host = (PluginContext) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PluginContext.class}, (p, method, args) -> {
                        if (method.getName().equals("getApplication")) return new Application();
                        throw new AssertionError(method);
                    });
            controller = new UsbAudioDeviceController(host, null);
            worker = (UsbVolumeWorker) field(controller, "volumes").get(controller);
            executor = (ScheduledThreadPoolExecutor) field(worker, "queue").get(worker);
            field(controller, "activeStream").set(controller, stream);
            field(controller, "openConnection").set(controller, conn);
            stream.volumeState = new UsbVolume();
            if (hardware) stream.playbackUnit =
                    new UsbAudioDescriptorParser.FeatureUnitInfo(3, 0, 2, false, true, false);
            controller.syncLiveHardwareVolume(hardware);
        }

        void play() {
            controller.play(stream);
            await(UsbNativeBridge.started);
        }

        void settled() {
            CountDownLatch done = new CountDownLatch(1);
            executor.execute(done::countDown);
            await(done);
        }

        // Run the real worker poll deterministically, without a wall-clock sleep.
        void forcePoll(boolean overdue) throws Exception {
            Future<?> done;
            synchronized (worker) {
                Object playback = field(worker, "active").get(worker);
                Object dac = field(playback, "dac").get(playback);
                long now = System.nanoTime();
                field(dac, "lastVerifiedAt").setLong(dac, overdue ? now - 2_000_000_000L : now);
                Field task = field(playback, "task");
                ScheduledFuture<?> pending = (ScheduledFuture<?>) task.get(playback);
                if (pending != null) pending.cancel(false);
                task.set(playback, null);
                done = executor.submit((Runnable) playback);
            }
            done.get(3, TimeUnit.SECONDS);
        }

        void stop() { controller.releaseStream(stream, true); }

        @Override public void close() {
            controller.close();
            check(stream.released.get() && UsbNativeBridge.closes == 1, "release exactly once");
            check(stream.volume == null && stream.systemGain == 0 && UsbNativeBridge.gain == 0,
                    "always close muted");
        }
    }

    private static void checkDacReadback() throws Exception {
        try (Fixture f = new Fixture(5, true)) {
            f.stream.pure = new UsbPurePath(48000, 7);
            f.play();
            check(f.conn.curReads == 1 && f.conn.writes == 1 && f.stream.pure.reason() == null,
                    "verified initial level admits pure PCM");
            f.forcePoll(false);
            check(f.conn.curReads == 1 && f.conn.writes == 1, "ordinary poll before deadline sends no USB control");
            f.conn.onCur = () -> check(!f.worker.freezeForDrain(f.stream),
                    "don't freeze a tail while hardware attenuation is unconfirmed");
            f.forcePoll(true);
            check(f.conn.curReads == 2 && f.conn.writes == 1 && f.stream.pure.reason() == null
                    && UsbNativeBridge.gain == 1f, "due unchanged poll checks CUR, never SET or relabels pure");
            f.forcePoll(false);
            check(f.conn.curReads == 2 && f.conn.writes == 1, "healthy readback starts a new budget");
            f.controller.syncLiveHardwareVolume(false);
            f.forcePoll(true);
            check(f.conn.curReads == 2 && f.conn.writes == 1 && !f.stream.hardwareVolumeActive
                    && UsbNativeBridge.gain == .25f, "hardware disabled: software gain, no CUR or SET");
        }
        for (int mode = 0; mode < 4; mode++) {
            try (Fixture f = new Fixture(5, true)) {
                f.stream.pure = new UsbPurePath(48000, 7);
                f.play();
                f.conn.resetToUnity = mode == 0;
                if (mode == 1) f.conn.curBytes = 1;
                if (mode == 2) f.conn.curBytes = -1;
                f.conn.throwOnCur = mode == 3;
                f.forcePoll(true);
                check(f.conn.curReads == 2 && f.conn.writes == 1 && !f.stream.hardwareVolumeActive
                        && f.stream.hardwareVolumeLabel.isEmpty() && UsbNativeBridge.gain == .25f
                        && UsbPurePath.SOFTWARE.equals(f.stream.pure.reason()),
                        "external reset / short / negative / refused readback demotes the current stream " + mode);
                f.conn.resetToUnity = f.conn.throwOnCur = false;
                f.conn.curBytes = 2;
                f.forcePoll(true);
                UsbMediaVolume.index = 4;
                f.forcePoll(true);
                check(f.conn.curReads == 2 && f.conn.writes == 1 && Math.abs(UsbNativeBridge.gain - .16f) < .0001f,
                        "verification failure latches even after system volume changes " + mode);
                UsbMediaVolume.index = 0;
                f.forcePoll(true);
                check(f.conn.curReads == 2 && f.conn.writes == 1 && UsbNativeBridge.gain == 0f,
                        "software mute still wins " + mode);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean hw : new boolean[]{false, true}) {
            try (Fixture f = new Fixture(5, hw)) {
                f.play();
                check(f.stream.hardwareVolumeActive == hw, "volume mode");
                UsbNativeBridge.onDrain = () -> {
                    UsbMediaVolume.index = 9;
                    f.worker.hint();
                    f.controller.setVolume(f.stream.volume, 9);
                    f.settled();
                };
                f.stop();
                check(UsbNativeBridge.tail == (hw ? 16384 : 4096), "last impulse at existing gain");
                check(f.conn.curReads == (hw ? 1 : 0) && f.conn.writes == (hw ? 1 : 0),
                        "no DAC I/O during drain");
                f.stop();
                check(UsbNativeBridge.stops == 1, "no duplicate stop");
            }
        }
        for (String mode : new String[]{"release", "pause", "muted", "disconnected", "reset",
                                        "failure", "notStarted", "queuedMute"}) {
            try (Fixture f = new Fixture(mode.equals("muted") ? 0 : 5, false)) {
                if (!mode.equals("notStarted")) f.play();
                switch (mode) {
                    case "release" -> f.controller.releaseStream(f.stream);
                    case "reset" -> f.controller.resetAllStreams();
                    case "failure" -> f.controller.onStreamFailure(f.stream);
                    case "pause" -> { f.controller.pause(f.stream); f.stop(); }
                    case "disconnected" -> { UsbNativeBridge.disconnected = true; f.stop(); }
                    case "queuedMute" -> {
                        synchronized (f.worker) {
                            f.controller.setVolume(f.stream.volume, 0);
                            f.stop();
                        }
                    }
                    default -> f.stop();
                }
                check(UsbNativeBridge.stops == 0 && UsbNativeBridge.gain == 0, "discard " + mode);
            }
        }
        for (boolean os : new boolean[]{false, true}) {
            try (Fixture f = new Fixture(5, true)) {
                f.play();
                UsbNativeBridge.onDrain = () -> {
                    f.settled();
                    if (os) { UsbMediaVolume.index = 0; f.worker.hint(); }
                    else f.controller.setVolume(f.stream.volume, 0);
                    f.settled();
                    UsbMediaVolume.index = 9;
                    f.worker.hint();
                    f.controller.setVolume(f.stream.volume, 9);
                    f.settled();
                };
                f.stop();
                check(UsbNativeBridge.stops == 1 && UsbNativeBridge.tail == 0, "mute wins until close");
                check(f.conn.writes == 1, "no late hardware raise");
            }
        }
        try (Fixture f = new Fixture(5, false)) {
            f.play();
            UsbNativeBridge.onDrain = () -> { throw new IllegalStateException("injected"); };
            try { f.stop(); throw new AssertionError("expected simulated stop failure"); }
            catch (IllegalStateException expected) { check(f.stream.released.get(), "finally closes"); }
        }
        checkDacReadback();
        System.out.println("USB drain/volume: " + checks + " checks passed");
    }
}

final class UsbMediaVolume implements UsbVolume.SystemVolume {
    static volatile int index;
    UsbMediaVolume(android.media.AudioManager audio) {}
    public UsbVolume.Reading read() { return new UsbVolume.Reading(1, "fake", 0, 10, index, false); }
    public void write(int value, BooleanSupplier current) {
        throw new AssertionError("no system writes while draining");
    }
}

final class UsbNativeBridge {
    static volatile float gain;
    static volatile boolean disconnected;
    static int stops, closes, tail;
    static CountDownLatch started;
    static Runnable onDrain;
    static void reset() {
        stops = closes = tail = 0;
        disconnected = false;
        started = new CountDownLatch(1);
        onDrain = () -> {};
    }
    static void nativeStart(long h) { started.countDown(); }
    static void nativeSetSystemGain(long h, float next) { gain = next; }
    static boolean nativeIsDisconnected(long h) { return disconnected; }
    static void nativePause(long h) { if (gain != 0) throw new AssertionError("pause not muted"); }
    static void nativeStop(long h) {
        stops++;
        onDrain.run();
        // Simulate the last queued PCM16 impulse being scaled at USB packet submission.
        tail = Math.round(16384 * gain);
    }
    static void nativeClose(long h) {
        if (gain != 0) throw new AssertionError("close not muted");
        closes++;
    }
}
