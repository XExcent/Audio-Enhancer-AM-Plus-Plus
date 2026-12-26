package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginContext;

import java.util.function.Consumer;

/**
 * Coordinates audio output features under the unified "音频输出" module:
 * - User-space USB exclusive direct output (Android 8+, UAC 1.0/2.0, highest priority when enabled)
 * - Android 14+ experimental system Bit-perfect mixer request ({@link UsbOutput34})
 */
final class AudioOutputController implements AutoCloseable {
    private final PluginContext runtime;
    private final UsbExclusiveOutput exclusive;
    private final UsbOutput bitPerfect;
    private volatile boolean closed;

    AudioOutputController(PluginContext runtime, UsbExclusiveConfig.Store configStore) {
        this.runtime = runtime;
        this.exclusive = new UsbExclusiveOutput(runtime, configStore);
        this.bitPerfect = UsbOutput.create(runtime);
    }

    synchronized void apply(Settings settings) {
        if (closed) return;
        boolean master = settings.checked(Settings.Feature.USB);
        boolean wantExclusive = master && settings.enabled(Settings.Feature.USB_EXCLUSIVE);
        boolean wantBitPerfect = master && settings.enabled(Settings.Feature.BIT_PERFECT) && !wantExclusive;

        if (wantExclusive) {
            bitPerfect.setEnabled(false);
            exclusive.setEnabled(true);
        } else {
            exclusive.setEnabled(false);
            bitPerfect.setEnabled(wantBitPerfect);
        }
    }

    boolean isDraining() { return exclusive.isDraining(); }

    boolean whenDrained(Runnable callback) { return exclusive.whenDrained(callback); }

    void setBypassUsbForNativeDolby(boolean allowed, boolean bypass) {
        if (!closed) exclusive.setNativeDolbyRoute(allowed, bypass);
    }

    void setSpatialRendering(boolean active) {
        if (closed) return;
        exclusive.setSpatialRendering(active);
        bitPerfect.setSpatialRendering(active);
    }

    UsbOutput.Status exclusiveStatus() {
        return exclusive.status();
    }

    AutoCloseable observeExclusiveStatus(Consumer<UsbOutput.Status> observer) {
        return exclusive.observe(observer);
    }

    UsbOutput.Status bitPerfectStatus() {
        return bitPerfect.status();
    }

    AutoCloseable observeBitPerfectStatus(Consumer<UsbOutput.Status> observer) {
        return bitPerfect.observe(observer);
    }

    UsbExclusiveConfig exclusiveConfig() {
        return exclusive.currentConfig();
    }

    boolean updateExclusiveConfig(UsbExclusiveConfig next) {
        return exclusive.updateConfig(next);
    }

    void setExclusiveVolume(UsbVolume.View origin, int index) {
        if (!closed) exclusive.setVolume(origin, index);
    }

    boolean requestUsbPermission() {
        return exclusive.requestPermission();
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            exclusive.close();
        } catch (RuntimeException error) {
            runtime.log("USB exclusive cleanup failed", error);
        }
        try {
            bitPerfect.close();
        } catch (RuntimeException error) {
            runtime.log("USB bit-perfect cleanup failed", error);
        }
    }
}
