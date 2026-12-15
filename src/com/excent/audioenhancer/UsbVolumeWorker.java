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

    // Controller holds stateLock through nativeStop and the matching stop(). Do not
    // hold the worker monitor while draining: explicit mute must still be able to win.
    synchronized boolean freezeForDrain(ActiveStream stream) {
        Playback p = active;
        if (p == null || p.stream != stream || !p.started || !p.live() || p.adjusting
                || (p.gesture != null && p.index == 0) || stream.volume == null
                || stream.volume.muted || !(stream.systemGain > 0f)) return false;
        p.draining = true;
        if (p.task != null) p.task.cancel(false);
        p.task = null;
        p.gesture = null;
        p.schedule(0); // recheck a possible queued system mute; never increase gain
        return true;
    }

    synchronized void stop() {
        Playback old = active;
        active = null;
        if (old == null) return;
        if (old.task != null) old.task.cancel(false);
        old.stream.volume = null;
        old.stream.systemGain = 0f;
        old.stream.hardwareVolumeActive = false;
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
        if (p.draining) {
            if (index == 0) p.muteTail();
            return;
        }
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
        boolean started, lastHardware, adjusting;
        volatile boolean draining;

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
            if (draining) {
                if (task == null && stream.volume.following && stream.systemGain > 0f) {
                    task = queue.schedule(this::checkTailMute, 0, TimeUnit.MILLISECONDS);
                }
                return;
            }
            if (task != null) {
                if (task.getDelay(TimeUnit.MILLISECONDS) <= delayMs) return;
                task.cancel(false);
            }
            task = queue.schedule(this, delayMs, TimeUnit.MILLISECONDS);
        }

        // A broadcast is only a hint. Read off the UI thread; a stale result must
        // not touch a replacement stream. No DAC control writes or periodic polling.
        void checkTailMute() {
            synchronized (UsbVolumeWorker.this) {
                if (active != this) return;
                task = null;
            }
            UsbVolume.Reading current;
            try { current = system.read(); }
            catch (RuntimeException unavailable) { return; }
            if (current != null && current.mute) {
                synchronized (UsbVolumeWorker.this) { muteTail(); }
            }
        }

        void muteTail() {
            if (active != this || !draining || !(stream.systemGain > 0f)) return;
            UsbNativeBridge.nativeSetSystemGain(stream.nativeHandle, 0f);
            stream.systemGain = 0f;
        }

        boolean live() {
            return active == this && !draining && !stream.released.get()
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
                adjusting = pending != null && requested == 0;
                gesture = null;
            }
            if (!started) state.newSession();
            UsbVolume.View value = state.update(system, pending, requested, this::live);
            if (value == null || !live()) return;
            boolean preferHardware = hardware;
            boolean volumeChanged = !value.matches(stream.volume) || lastHardware != preferHardware;
            float ratio = value.ratio();
            // Matching Android index is not evidence the DAC kept its attenuation.
            boolean verify = !volumeChanged && ratio > 0 && preferHardware
                    && stream.hardwareVolumeActive && dac != null && dac.verificationDue();
            if (volumeChanged || verify) {
                String label = null;
                if (ratio > 0 && preferHardware && dac != null) {
                    synchronized (UsbVolumeWorker.this) {
                        if (!live()) return;
                        // Do not freeze a hardware gain with an unconfirmed update or readback.
                        adjusting = true;
                    }
                    try {
                        if (!verify) {
                            label = dac.apply(ratio);
                        } else if (dac.verifyCurrent()) {
                            // No gain/UI work on a successful read-only check.
                            synchronized (UsbVolumeWorker.this) {
                                adjusting = false;
                                if (live()) schedule(POLL_MS);
                            }
                            return;
                        }
                    } catch (RuntimeException unavailable) {
                        // A failing DAC never authorizes digital unity as a fallback.
                    }
                }
                synchronized (UsbVolumeWorker.this) {
                    if (!live()) return;
                    float gain = label == null ? UsbAudioDeviceController.softwareVolume(
                            value.muted ? 0 : value.value, value.max) : dac.residualGain();
                    if (stream.pure != null) stream.pure.hardware(label != null, gain);
                    UsbNativeBridge.nativeSetSystemGain(stream.nativeHandle, gain);
                    stream.systemGain = gain;
                    stream.hardwareVolumeActive = label != null;
                    stream.hardwareVolumeLabel = label == null ? ""
                            : label + (gain < 1f ? " + 软件衰减" : "");
                    stream.volume = value;
                    adjusting = false;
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
                adjusting = false;
                if (live()) schedule(POLL_MS);
            }
        }
    }
}
