package com.excent.audioenhancer;

import android.hardware.usb.UsbDeviceConnection;
import android.media.AudioManager;

import com.excent.audioenhancer.UsbAudioDeviceController.ActiveStream;
import com.excent.audioenhancer.UsbAudioDescriptorParser.FeatureUnitInfo;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One serial lane per controller, not per track. Never run Binder or UAC I/O in onReceive. */
final class UsbVolumeWorker implements AutoCloseable {
    private static final int POLL_MS = 350;
    private final ScheduledThreadPoolExecutor queue = new ScheduledThreadPoolExecutor(1, task -> {
        Thread t = new Thread(task, "AM++ USB volume");
        t.setDaemon(true);
        return t;
    });
    private final UsbVolume.SystemVolume system;
    private final Runnable changed;
    private volatile Playback active;
    private volatile boolean hardware;

    UsbVolumeWorker(AudioManager audio, Runnable changed) {
        this.system = new UsbMediaVolume(audio);
        this.changed = changed;
        queue.setRemoveOnCancelPolicy(true);
        queue.setKeepAliveTime(3, TimeUnit.SECONDS);
        queue.allowCoreThreadTimeOut(true);
    }

    synchronized void start(ActiveStream stream, UsbDeviceConnection connection,
                            UsbVolume state, FeatureUnitInfo fu) {
        if (queue.isShutdown() || stream.released.get()) return;
        if (active != null && active.stream == stream) {
            active.schedule(0);
            return;
        }
        stop();
        active = new Playback(stream, connection, state, fu);
        active.schedule(0);
    }

    synchronized void stop() {
        Playback old = active;
        active = null;
        if (old == null) return;
        if (old.task != null) old.task.cancel(false);
        old.stream.volume = null;
        UsbNativeBridge.nativeSetSystemGain(old.stream.nativeHandle, 0f);
    }

    synchronized void hint() {
        if (active != null) active.schedule(12);
    }

    synchronized void setHardware(boolean enabled) {
        hardware = enabled;
        if (active != null) active.schedule(0);
    }

    synchronized void gesture(UsbVolume.View origin, int index) {
        Playback p = active;
        if (p == null || origin == null || p.stream.volume == null
                || origin.token != p.stream.volume.token || index < 0 || index > origin.max) return;
        p.gesture = origin;
        p.index = index;
        p.schedule(index == 0 ? 0 : 20);
    }

    @Override public synchronized void close() {
        stop();
        queue.shutdownNow();
    }

    private final class Playback implements Runnable {
        final ActiveStream stream;
        final UsbVolume state;
        final UsbHardwareVolume dac;
        ScheduledFuture<?> task;
        UsbVolume.View gesture;
        int index;
        boolean started, lastHardware;

        Playback(ActiveStream stream, UsbDeviceConnection conn, UsbVolume state, FeatureUnitInfo fu) {
            this.stream = stream;
            this.state = state;
            this.dac = fu == null ? null : new UsbHardwareVolume(fu, stream.uacVersion,
                    (read, request, value, unit, bytes) -> {
                        // Teardown serializes with at most one bounded control transfer.
                        synchronized (conn) {
                            if (!live()) return -1;
                            return conn.controlTransfer(read ? 0xA1 : 0x21, request,
                                    value, unit, bytes, bytes.length, 80);
                        }
                    });
        }

        // Called under the worker monitor. A burst replaces the target, not the deadline.
        void schedule(int delayMs) {
            if (task != null) {
                if (task.getDelay(TimeUnit.MILLISECONDS) <= delayMs) return;
                task.cancel(false);
            }
            task = queue.schedule(this, delayMs, TimeUnit.MILLISECONDS);
        }

        boolean live() {
            return active == this && !stream.released.get()
                    && !UsbNativeBridge.nativeIsDisconnected(stream.nativeHandle);
        }

        @Override public void run() {
            UsbVolume.View pending;
            int requested;
            synchronized (UsbVolumeWorker.this) {
                if (!live()) return;
                task = null;
                pending = gesture;
                requested = index;
                gesture = null;
            }
            if (!started) state.newSession();
            UsbVolume.View value = state.update(system, pending, requested, this::live);
            if (value == null || !live()) return;
            boolean preferHardware = hardware;
            if (!value.matches(stream.volume) || lastHardware != preferHardware) {
                float ratio = value.ratio();
                String label = null;
                if (ratio > 0 && preferHardware && dac != null) {
                    try {
                        label = dac.apply(ratio);
                    } catch (RuntimeException unavailable) {
                        // A failing DAC never authorizes digital unity as a fallback.
                    }
                }
                synchronized (UsbVolumeWorker.this) {
                    if (!live()) return;
                    float gain = label == null ? UsbAudioDeviceController.softwareVolume(
                            value.muted ? 0 : value.value, value.max) : dac.residualGain();
                    UsbNativeBridge.nativeSetSystemGain(stream.nativeHandle, gain);
                    stream.hardwareVolumeActive = label != null;
                    stream.hardwareVolumeLabel = label == null ? ""
                            : label + (gain < 1f ? " + 软件衰减" : "");
                    stream.volume = value;
                    lastHardware = preferHardware;
                    if (!started) {
                        // Opened muted. Do not consume prefilled frames until the first level is ready.
                        UsbNativeBridge.nativeStart(stream.nativeHandle);
                        started = true;
                    }
                }
                changed.run();
            }
            synchronized (UsbVolumeWorker.this) {
                if (live()) schedule(POLL_MS);
            }
        }
    }
}
