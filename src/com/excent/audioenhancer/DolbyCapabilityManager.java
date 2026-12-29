package com.excent.audioenhancer;

import android.app.Application;
import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import dev.amenhancer.plugin.api.PluginContext;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Unified native Dolby Atmos capability detector & audio-route change coordinator.
 *
 * <p>Strictly delegates to Apple Music's own {@code AudioDeviceCapabilities.isDolbyAtmosAvailable()}
 * and {@code isDolbyAtmosAvailable(AudioCapabilities)} interfaces without inferring support from
 * device brand/model/properties or spoofing native results.
 *
 * <p>Design separation:
 * <ol>
 *   <li><b>Native capability</b> ({@link Status}): device &amp; active audio route support ONLY.</li>
 *   <li><b>User preference</b> ({@link Settings}): persisted routes, never mutated here.</li>
 *   <li><b>Session allowance</b> ({@link PlaybackSession#isSingStereoOnly()}): orthogonal runtime restriction.</li>
 *   <li><b>Actual track</b> ({@link PlaybackSession.FormatInfo}): real decoder/renderer output.</li>
 * </ol>
 */
final class DolbyCapabilityManager implements AutoCloseable {
    private static final String CAPABILITIES_CLASS = "com.apple.android.music.util.AudioDeviceCapabilities";
    private static final String AUDIO_CAPABILITIES_CLASS = "com.google.android.exoplayer2.audio.AudioCapabilities";
    private static final long CACHE_TTL_MS = 5_000L;
    private static final long ROUTE_REFRESH_DEBOUNCE_MS = 150L;

    enum Status {
        SUPPORTED,
        UNSUPPORTED,
        UNKNOWN
    }

    static final class Snapshot {
        final Status status;
        final boolean software, usbSpatialEnabled;
        final UsbExclusiveConfig.SpatialAudioPolicy usbPolicy; // null when no exclusive DAC
        final String source;
        final String detail;
        final long routeGeneration;
        final long evaluatedAtMs;

        Snapshot(Status status, String source, String detail, long routeGeneration, long evaluatedAtMs) {
            this(status, source, detail, routeGeneration, evaluatedAtMs, false, false, null);
        }

        private Snapshot(Status status, String source, String detail, long routeGeneration, long evaluatedAtMs,
                         boolean software, boolean usbSpatialEnabled, UsbExclusiveConfig.SpatialAudioPolicy policy) {
            this.software = software;
            this.usbSpatialEnabled = usbSpatialEnabled;
            this.usbPolicy = policy;
            this.status = Objects.requireNonNull(status, "status");
            this.source = source == null ? "" : source;
            this.detail = detail;
            this.routeGeneration = routeGeneration;
            this.evaluatedAtMs = evaluatedAtMs;
        }

        /** True ONLY when Apple Music's native interface reliably confirmed Dolby Atmos support. */
        boolean isNativeDolbySupported() {
            return status == Status.SUPPORTED;
        }

        boolean isHardwareDolbySupported() { return isNativeDolbySupported(); }
        boolean isSoftwareDolbySupported() { return software; }
        boolean nativeStreaming() {
            return isHardwareDolbySupported() && !software
                    && (usbPolicy == null || usbPolicy == UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK);
        }
        boolean isStreamingDolbySupported() { return nativeStreaming() || software; }
        boolean isUsbSpatialBlocked() { return usbPolicy != null && !isStreamingDolbySupported(); }
        boolean usbActive() { return usbPolicy != null; }
        boolean deferSpatialForUsb() { return usbPolicy != null && !software; }
        boolean systemFallback() { return usbPolicy != null && nativeStreaming(); }

        boolean isKnownUnsupported() {
            return status == Status.UNSUPPORTED;
        }

        boolean isUnknown() {
            return status == Status.UNKNOWN;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Snapshot)) return false;
            Snapshot other = (Snapshot) o;
            return software == other.software && status == other.status
                    && usbPolicy == other.usbPolicy && usbSpatialEnabled == other.usbSpatialEnabled
                    && routeGeneration == other.routeGeneration
                    && Objects.equals(source, other.source)
                    && Objects.equals(detail, other.detail);
        }

        @Override public int hashCode() {
            return Objects.hash(software, usbPolicy, usbSpatialEnabled, status, source, detail, routeGeneration);
        }

        @Override public String toString() {
            return "DolbyCapabilitySnapshot{status=" + status
                    + ", source=" + source
                    + (detail != null ? ", detail=" + detail : "")
                    + ", gen=" + routeGeneration + "}";
        }
    }

    /** Abstraction over host reflection for clean pure-JVM unit testing. */
    interface NativeProbe {
        Snapshot probeNoArg(long routeGeneration, long nowMs);
        Snapshot probeWithAudioCapabilities(Object audioCapabilities, long routeGeneration, long nowMs);
    }

    private final PluginContext runtime;
    private final NativeProbe probe;
    private final CopyOnWriteArrayList<Consumer<Snapshot>> observers = new CopyOnWriteArrayList<>();
    private final AtomicLong routeGeneration = new AtomicLong(1L);
    private final AtomicLong capabilityEpoch = new AtomicLong(1L);
    private final Object cacheLock = new Object();

    private volatile SpatialBadgeBridge.ExternalSpatialState external = SpatialBadgeBridge.ExternalSpatialState.INACTIVE;
    private volatile Snapshot cachedNoArg;
    private volatile UsbExclusiveConfig.SpatialAudioPolicy usbPolicy;

    long policyEpoch() { return capabilityEpoch.get(); }

    boolean updateUsb(boolean active, UsbExclusiveConfig.SpatialAudioPolicy policy) {
        UsbExclusiveConfig.SpatialAudioPolicy next = active ? Objects.requireNonNull(policy) : null;
        if (usbPolicy == next) return false;
        usbPolicy = next;
        capabilityEpoch.incrementAndGet();
        notifyObservers(currentSnapshot());
        return true;
    }

    boolean usbActive() { return usbPolicy != null; }
    boolean deferSpatialForUsb() { return currentSnapshot().deferSpatialForUsb(); }

    SpatialBadgeBridge.ExternalSpatialState externalSpatial() { return external; }

    void updateSpatial(SpatialBadgeBridge.ExternalSpatialState next) {
        SpatialBadgeBridge.ExternalSpatialState previous = external;
        external = next;
        if (previous.ready != next.ready || previous.usbSpatialEnabled != next.usbSpatialEnabled
                || !previous.nativeDolby.equals(next.nativeDolby)
                || previous.version != next.version) {
            capabilityEpoch.incrementAndGet();
            notifyObservers(refresh());
        }
    }

    // SE measured the device before DolbyForce changed both host overloads.
    private Snapshot capability(Snapshot raw) {
        SpatialBadgeBridge.ExternalSpatialState se = external;
        Status status = "SUPPORTED".equals(se.nativeDolby) ? Status.SUPPORTED :
                "UNSUPPORTED".equals(se.nativeDolby) ? Status.UNSUPPORTED : null;
        UsbExclusiveConfig.SpatialAudioPolicy policy = usbPolicy;
        if (status == null && !se.ready && !se.usbSpatialEnabled && policy == null) return raw;
        boolean software = se.ready && (policy != null ? se.usbSpatialEnabled
                : (status != null ? status : raw.status) != Status.SUPPORTED);
        return new Snapshot(status != null ? status : raw.status, status != null ? "SE pre-hook" : raw.source,
                status != null ? null : raw.detail, raw.routeGeneration, raw.evaluatedAtMs,
                software, se.usbSpatialEnabled, policy);
    }

    boolean isHardwareDolbySupported() { return currentSnapshot().isHardwareDolbySupported(); }
    boolean nativeStreaming() { return currentSnapshot().nativeStreaming(); }
    boolean nativeStreaming(Object caps) { return capability(evaluateForAudioCapabilities(caps)).nativeStreaming(); }
    boolean isHardwareDolbySupported(Object caps) { return capability(evaluateForAudioCapabilities(caps)).isHardwareDolbySupported(); }
    boolean isSoftwareDolbySupported() { return external.ready && currentSnapshot().isSoftwareDolbySupported(); }
    boolean isStreamingDolbySupported() { return currentSnapshot().isStreamingDolbySupported(); }

    private volatile String lastLoggedFailureKey;
    private volatile boolean closed;

    private AudioManager audioManager;
    private AudioDeviceCallback deviceCallback;
    private Handler mainHandler;
    private Runnable pendingRouteRefresh;

    DolbyCapabilityManager(PluginContext runtime) {
        this(runtime, new ReflectiveHostProbe(runtime), true);
    }

    /** Package-private constructor for deterministic pure-JVM testing. */
    DolbyCapabilityManager(PluginContext runtime, NativeProbe probe, boolean registerAudioCallbacks) {
        this.runtime = runtime;
        this.probe = Objects.requireNonNull(probe, "probe");
        if (registerAudioCallbacks) registerAudioDeviceCallback();
    }

    static DolbyCapabilityManager forTesting(NativeProbe probe) {
        return new DolbyCapabilityManager(null, probe, false);
    }

    Snapshot currentSnapshot() { return capability(evaluateNoArg(false)); }
    boolean isNativeDolbySupported() { return isHardwareDolbySupported(); }

    /**
     * Evaluates native Dolby Atmos capability live for a specific ExoPlayer
     * {@code AudioCapabilities} instance (e.g., once per {@code PlayerTrackSelector.selectTracks}
     * pass), falling back to the no-arg native method if {@code audioCapabilities} is null.
     */
    Snapshot evaluateForAudioCapabilities(Object audioCapabilities) {
        if (audioCapabilities == null) {
            return evaluateNoArg(true);
        }
        long gen = routeGeneration.get();
        long now = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        Snapshot fresh;
        try {
            fresh = probe.probeWithAudioCapabilities(audioCapabilities, gen, now);
        } catch (Throwable error) {
            fresh = new Snapshot(Status.UNKNOWN, "probeWithAudioCapabilities",
                    describeThrowable(error), gen, now);
        }
        if (fresh == null) {
            fresh = new Snapshot(Status.UNKNOWN, "probeWithAudioCapabilities", "null snapshot", gen, now);
        }
        logUnknownOnce(fresh);
        return fresh;
    }

    boolean isNativeDolbySupported(Object audioCapabilities) {
        return isHardwareDolbySupported(audioCapabilities);
    }

    /**
     * Invalidates cached results and re-evaluates native Dolby capability immediately,
     * notifying listeners if the capability status changed.
     */
    Snapshot refresh() {
        routeGeneration.incrementAndGet();
        capabilityEpoch.incrementAndGet();
        synchronized (cacheLock) {
            cachedNoArg = null;
        }
        return capability(evaluateNoArg(true));
    }

    /** Invoked on audio route/device change (or in tests) to invalidate cache and notify observers. */
    void onAudioRouteChanged() {
        if (closed) return;
        Snapshot previous = cachedNoArg;
        Snapshot updated = refresh();
        if (previous == null || previous.status != updated.status) {
            notifyObservers(updated);
        }
    }

    AutoCloseable observe(Consumer<Snapshot> observer) {
        Objects.requireNonNull(observer, "observer");
        observers.add(observer);
        try {
            observer.accept(currentSnapshot());
        } catch (Throwable ignored) {}
        return () -> observers.remove(observer);
    }

    // SettingsViewModel already confirmed availability before building a spatial toggle.
    // A cached negative/unknown can predate that check and leave a clickable row until the
    // next composition. Recheck via the host; the presence of a row never grants support.
    boolean isHardwareDolbySupportedForVisibleSetting() {
        return capability(evaluateNoArg(false, true)).isHardwareDolbySupported();
    }

    boolean isNativeDolbySupportedForVisibleSetting() {
        return isHardwareDolbySupportedForVisibleSetting();
    }

    private Snapshot evaluateNoArg(boolean forceRefresh) {
        return evaluateNoArg(forceRefresh, false);
    }

    private Snapshot evaluateNoArg(boolean forceRefresh, boolean recheckNegative) {
        long gen = routeGeneration.get();
        long now = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        Snapshot previous = cachedNoArg;
        if (!forceRefresh
                && previous != null
                && previous.routeGeneration == gen
                && (!recheckNegative || previous.isNativeDolbySupported())
                && (now - previous.evaluatedAtMs) < CACHE_TTL_MS) {
            return previous;
        }
        Snapshot fresh;
        try {
            fresh = probe.probeNoArg(gen, now);
        } catch (Throwable error) {
            fresh = new Snapshot(Status.UNKNOWN, "probeNoArg", describeThrowable(error), gen, now);
        }
        if (fresh == null) {
            fresh = new Snapshot(Status.UNKNOWN, "probeNoArg", "null snapshot", gen, now);
        }
        logUnknownOnce(fresh);
        boolean statusChanged;
        synchronized (cacheLock) {
            statusChanged = cachedNoArg != null && cachedNoArg.status != fresh.status;
            cachedNoArg = fresh;
        }
        if (statusChanged && !forceRefresh) {
            notifyObservers(capability(fresh));
        }
        return fresh;
    }

    private void notifyObservers(Snapshot snapshot) {
        for (Consumer<Snapshot> observer : observers) {
            try {
                observer.accept(snapshot);
            } catch (Throwable ignored) {}
        }
    }

    private void logUnknownOnce(Snapshot snap) {
        if (snap.status != Status.UNKNOWN || runtime == null) return;
        String key = snap.source + ":" + snap.detail;
        if (key.equals(lastLoggedFailureKey)) return;
        lastLoggedFailureKey = key;
        runtime.log("无法可靠确认原生 Dolby Atmos 能力，已保持原生行为 (" + key + ")", null);
    }

    private void registerAudioDeviceCallback() {
        if (runtime == null) return;
        try {
            Application app = runtime.getApplication();
            if (app == null) return;
            Object service = app.getSystemService(Context.AUDIO_SERVICE);
            if (!(service instanceof AudioManager)) return;
            AudioManager am = (AudioManager) service;
            Handler handler = new Handler(Looper.getMainLooper());
            Runnable refreshTask = () -> {
                if (!closed) {
                    onAudioRouteChanged();
                }
            };
            AudioDeviceCallback cb = new AudioDeviceCallback() {
                @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                    if (hasSinkDevice(addedDevices)) scheduleDebouncedRefresh(handler, refreshTask);
                }

                @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                    if (hasSinkDevice(removedDevices)) scheduleDebouncedRefresh(handler, refreshTask);
                }
            };
            am.registerAudioDeviceCallback(cb, handler);
            this.audioManager = am;
            this.deviceCallback = cb;
            this.mainHandler = handler;
            this.pendingRouteRefresh = refreshTask;
        } catch (Throwable error) {
            if (!(error instanceof LinkageError) && !"Stub!".equals(error.getMessage())) {
                runtime.log("注册音频路由变更监听失败，杜比能力将按需刷新", error);
            }
        }
    }

    private void scheduleDebouncedRefresh(Handler handler, Runnable task) {
        if (closed) return;
        routeGeneration.incrementAndGet();
        synchronized (cacheLock) {
            cachedNoArg = null;
        }
        handler.removeCallbacks(task);
        handler.postDelayed(task, ROUTE_REFRESH_DEBOUNCE_MS);
    }

    private static boolean hasSinkDevice(AudioDeviceInfo[] devices) {
        if (devices == null || devices.length == 0) return true;
        for (AudioDeviceInfo info : devices) {
            if (info != null && info.isSink()) return true;
        }
        return false;
    }

    @Override public void close() {
        closed = true;
        observers.clear();
        Handler h = mainHandler;
        Runnable task = pendingRouteRefresh;
        if (h != null && task != null) {
            try { h.removeCallbacks(task); } catch (Throwable ignored) {}
        }
        AudioManager am = audioManager;
        AudioDeviceCallback cb = deviceCallback;
        if (am != null && cb != null) {
            try { am.unregisterAudioDeviceCallback(cb); } catch (Throwable ignored) {}
        }
        audioManager = null;
        deviceCallback = null;
        mainHandler = null;
        pendingRouteRefresh = null;
    }

    private static String describeThrowable(Throwable error) {
        Throwable root = error instanceof InvocationTargetException && error.getCause() != null
                ? error.getCause() : error;
        String msg = root.getMessage();
        return msg == null || msg.isEmpty()
                ? root.getClass().getSimpleName()
                : root.getClass().getSimpleName() + ": " + msg;
    }

    /**
     * Reflective bridge to Apple Music's own {@code AudioDeviceCapabilities} static methods.
     * Never throws to callers; missing classes/methods or invocation failures map cleanly to UNKNOWN.
     */
    static final class ReflectiveHostProbe implements NativeProbe {
        private final ClassLoader hostLoader;
        private volatile boolean resolved;
        private Method noArgMethod;
        private Method withCapsMethod;
        private Class<?> audioCapsType;
        private String resolveError;

        ReflectiveHostProbe(PluginContext runtime) {
            this(runtime != null ? runtime.getHostClassLoader() : null);
        }

        ReflectiveHostProbe(ClassLoader hostLoader) {
            this.hostLoader = hostLoader;
        }

        private void ensureResolved() {
            if (resolved) return;
            synchronized (this) {
                if (resolved) return;
                try {
                    if (hostLoader == null) {
                        resolveError = "missing host ClassLoader";
                    } else {
                        Class<?> capClass = Class.forName(CAPABILITIES_CLASS, false, hostLoader);
                        try {
                            Method m0 = capClass.getDeclaredMethod("isDolbyAtmosAvailable");
                            m0.setAccessible(true);
                            noArgMethod = m0;
                        } catch (NoSuchMethodException ignored) {
                            noArgMethod = null;
                        }
                        try {
                            Class<?> acType = Class.forName(AUDIO_CAPABILITIES_CLASS, false, hostLoader);
                            Method m1 = capClass.getDeclaredMethod("isDolbyAtmosAvailable", acType);
                            m1.setAccessible(true);
                            audioCapsType = acType;
                            withCapsMethod = m1;
                        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
                            audioCapsType = null;
                            withCapsMethod = null;
                        }
                        if (noArgMethod == null && withCapsMethod == null) {
                            resolveError = "no isDolbyAtmosAvailable overload found on " + CAPABILITIES_CLASS;
                        }
                    }
                } catch (Throwable error) {
                    resolveError = describeThrowable(error);
                } finally {
                    resolved = true;
                }
            }
        }

        @Override public Snapshot probeNoArg(long routeGeneration, long nowMs) {
            ensureResolved();
            Method m0 = noArgMethod;
            if (m0 != null) {
                try {
                    Object res = m0.invoke(null);
                    if (res instanceof Boolean) {
                        return new Snapshot(
                                (Boolean) res ? Status.SUPPORTED : Status.UNSUPPORTED,
                                "AudioDeviceCapabilities.isDolbyAtmosAvailable()",
                                null,
                                routeGeneration,
                                nowMs);
                    }
                    return new Snapshot(Status.UNKNOWN, "AudioDeviceCapabilities.isDolbyAtmosAvailable()",
                            "non-boolean return: " + res, routeGeneration, nowMs);
                } catch (Throwable error) {
                    return new Snapshot(Status.UNKNOWN, "AudioDeviceCapabilities.isDolbyAtmosAvailable()",
                            describeThrowable(error), routeGeneration, nowMs);
                }
            }
            Method m1 = withCapsMethod;
            if (m1 != null) {
                try {
                    Object res = m1.invoke(null, new Object[]{null});
                    if (res instanceof Boolean) {
                        return new Snapshot(
                                (Boolean) res ? Status.SUPPORTED : Status.UNSUPPORTED,
                                "AudioDeviceCapabilities.isDolbyAtmosAvailable(null)",
                                null,
                                routeGeneration,
                                nowMs);
                    }
                } catch (Throwable error) {
                    return new Snapshot(Status.UNKNOWN, "AudioDeviceCapabilities.isDolbyAtmosAvailable(null)",
                            describeThrowable(error), routeGeneration, nowMs);
                }
            }
            return new Snapshot(Status.UNKNOWN, CAPABILITIES_CLASS,
                    resolveError != null ? resolveError : "method unavailable", routeGeneration, nowMs);
        }

        @Override public Snapshot probeWithAudioCapabilities(Object audioCapabilities, long routeGeneration, long nowMs) {
            ensureResolved();
            Method m1 = withCapsMethod;
            if (m1 != null && (audioCapabilities == null || (audioCapsType != null && audioCapsType.isInstance(audioCapabilities)))) {
                try {
                    Object res = m1.invoke(null, audioCapabilities);
                    if (res instanceof Boolean) {
                        return new Snapshot(
                                (Boolean) res ? Status.SUPPORTED : Status.UNSUPPORTED,
                                "AudioDeviceCapabilities.isDolbyAtmosAvailable(AudioCapabilities)",
                                null,
                                routeGeneration,
                                nowMs);
                    }
                    return new Snapshot(Status.UNKNOWN, "AudioDeviceCapabilities.isDolbyAtmosAvailable(AudioCapabilities)",
                            "non-boolean return: " + res, routeGeneration, nowMs);
                } catch (Throwable error) {
                    return new Snapshot(Status.UNKNOWN, "AudioDeviceCapabilities.isDolbyAtmosAvailable(AudioCapabilities)",
                            describeThrowable(error), routeGeneration, nowMs);
                }
            }
            return probeNoArg(routeGeneration, nowMs);
        }
    }
}
