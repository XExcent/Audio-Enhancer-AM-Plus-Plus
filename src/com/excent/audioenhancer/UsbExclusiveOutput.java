package com.excent.audioenhancer;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.hardware.usb.UsbDevice;

import dev.amenhancer.plugin.api.PluginCall;
import dev.amenhancer.plugin.api.PluginChain;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHook;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginInterceptor;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import android.os.Build;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * Intercepts AudioTrack construction, PCM writes, transport controls, hardware clock queries, and
 * volume when USB Exclusive UAC 1.0/2.0 direct output is enabled, bypassing Android SRC.
 */
final class UsbExclusiveOutput implements UsbOutput {
    private static final class BuilderState {
        AudioAttributes attributes;
        AudioFormat format;
        int transferMode = AudioTrack.MODE_STREAM;
        int bufferBytes;
        boolean offloaded;
    }

    static final class VirtualSession {
        final int sampleRate;
        final int channels;
        final int encoding;
        volatile int playState = AudioTrack.PLAYSTATE_STOPPED;
        volatile float gain = 1.0f;
        volatile boolean fallbackToAndroid;
        volatile UsbAudioDeviceController.ActiveStream stream;
        private final Object copyLock = new Object();
        private ByteBuffer fallbackCopyBuf;
        private ByteBuffer prefill;
        final int frameBytes, bufferSizeFrames;
        volatile boolean retired;
        volatile long pausedHeadFrames;
        private long streamBaseFrames;
        private boolean handoff;

        VirtualSession(int sampleRate, int channels, int encoding, int bufferBytes) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.encoding = encoding;
            this.frameBytes = bytesPerFrame(channels, encoding);
            bufferSizeFrames = Math.max(1, bufferBytes / frameBytes);
        }

        private static int bytesPerFrame(int channels, int encoding) {
            return channels * (encoding == AudioFormat.ENCODING_PCM_16BIT ? 2
                    : encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED ? 3 : 4);
        }

        // A new DAC epoch starts at zero. Only add the preceding *confirmed* position
        // on a handoff, never on an ordinary resume of the same native queue.
        synchronized long headFrames() {
            if (stream == null) return pausedHeadFrames;
            long frames = streamBaseFrames + stream.head();
            if (stream.retiring || stream.released.get() || playState == AudioTrack.PLAYSTATE_PAUSED) {
                pausedHeadFrames = Math.max(pausedHeadFrames, frames);
            }
            return Math.max(pausedHeadFrames, frames);
        }

        long positionUs() {
            long frames = headFrames();
            return frames / sampleRate * 1_000_000L + frames % sampleRate * 1_000_000L / sampleRate;
        }

        private void clearClock() {
            pausedHeadFrames = streamBaseFrames = 0;
        }

        static final int COPY_BYTES = 65536;

        private ByteBuffer scratch(int bytes) {
            if (fallbackCopyBuf == null || fallbackCopyBuf.capacity() < bytes) {
                fallbackCopyBuf = ByteBuffer.allocateDirect(Math.max(COPY_BYTES, bytes))
                        .order(java.nio.ByteOrder.nativeOrder());
            }
            fallbackCopyBuf.clear();
            return fallbackCopyBuf;
        }

        // AudioTrack consumes native PCM bytes irrespective of ByteBuffer.order().
        ByteBuffer copyPcmBytes(ByteBuffer src, int bytes) {
            ByteBuffer out = scratch(bytes);
            int pos = src.position();
            if (src.hasArray()) out.put(src.array(), src.arrayOffset() + pos, bytes);
            else for (int i = 0; i < bytes; i++) out.put(src.get(pos + i));
            out.flip();
            return out;
        }

        // Keep preloaded PCM local until play(). No second deck can claim the active DAC.
        synchronized int stageBeforePlay(ByteBuffer src, int requested) {
            if (retired) return AudioTrack.ERROR_DEAD_OBJECT;
            if (playState == AudioTrack.PLAYSTATE_PLAYING || stream != null) return -1;
            if (prefill == null) {
                int frames = (int) Math.min(bufferSizeFrames, Math.max(1L, sampleRate * 120L / 1000));
                prefill = ByteBuffer.allocateDirect(frames * frameBytes);
            }
            int bytes = Math.min(prefill.remaining(), requested);
            bytes -= bytes % frameBytes;
            int limit = src.limit();
            try {
                src.limit(src.position() + bytes);
                prefill.put(src);
            } finally {
                src.limit(limit);
            }
            return bytes;
        }

        synchronized ByteBuffer takePrefill() {
            ByteBuffer data = prefill;
            prefill = null;
            if (data != null) data.flip();
            return data;
        }

    }

    private interface BuilderUpdater {
        void apply(BuilderState state, Object arg);
    }

    private final PluginContext runtime;
    private final UsbAudioDeviceController devices;
    private final UsbExclusiveConfig.Store configStore;
    private final UsbOutput.Observers observers;
    private final HookGroup hooks = new HookGroup();
    private final Object lock = new Object();
    private final Map<AudioTrack.Builder, BuilderState> builders = new WeakHashMap<>();
    private final Map<AudioTrack, VirtualSession> sessions = Collections.synchronizedMap(new WeakHashMap<>());
    private final ThreadLocal<Integer> builderBuildDepth = ThreadLocal.withInitial(() -> 0);
    private final ThreadLocal<VirtualSession> pendingInitSession = new ThreadLocal<>();

    private volatile UsbExclusiveConfig config;
    private volatile boolean enabled, closed, draining;
    private boolean guarding;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable afterDrain;
    private boolean hookFailed;
    private volatile boolean spatialRendering;
    private volatile boolean bypassUsbForNativeDolby, nativeDolbyAllowed;
    private volatile boolean finishingSystem;
    private final ThreadLocal<Boolean> rendererDolby = new ThreadLocal<>();
    private final ThreadLocal<Boolean> pendingSystem = new ThreadLocal<>();
    private final Map<AudioTrack, SystemTrack> systemTracks = Collections.synchronizedMap(new WeakHashMap<>());

    // The owner of the DAC follows the current item. A different renderer may
    // already be constructing the next track, including a binaural PCM sink.
    boolean systemRoute(Boolean encodedDolby) {
        return encodedDolby == null ? bypassUsbForNativeDolby : nativeDolbyAllowed && encodedDolby;
    }

    // MediaCodecAudioRenderer receives the format for this buffer as its last
    // argument. The renderer input may already refer to the next stream.
    static Object outputFormat(Object bufferFormat, Field input, Object renderer) throws IllegalAccessException {
        return bufferFormat != null ? bufferFormat : input.get(renderer);
    }

    private void bindRenderer(String type, String methodName) {
        try {
            Class<?> renderer = Class.forName(type, false, runtime.getHostClassLoader());
            Field input = renderer.getDeclaredField("inputFormat");
            input.setAccessible(true);
            Field mime = input.getType().getField("sampleMimeType");
            Field codecs = input.getType().getField("codecs");
            for (Method m : renderer.getDeclaredMethods()) {
                if (!m.getName().equals(methodName)) continue;
                int last = m.getParameterCount() - 1;
                boolean hasOutputFormat = last >= 0 && m.getParameterTypes()[last] == input.getType();
                hooks.add(runtime.getHooks().intercept(m, PluginHooks.PRIORITY_HIGH, false, chain -> {
                    if (!nativeDolbyAllowed) return chain.proceed();
                    Boolean previous = rendererDolby.get();
                    try {
                        Object format = outputFormat(hasOutputFormat ? chain.getArg(last) : null,
                                input, chain.getThisObject());
                        if (format != null) rendererDolby.set(AudioFormatUtil.isDolby(
                                (String) mime.get(format), (String) codecs.get(format)));
                        return chain.proceed();
                    } finally {
                        if (previous == null) rendererDolby.remove();
                        else rendererDolby.set(previous);
                    }
                }));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            runtime.log("USB renderer format unavailable: " + type, e);
        }
    }

    static final class SystemTrack {
        final UsbDevice formatDevice;
        private final boolean streaming;
        SystemTrack() { this(null); }
        SystemTrack(UsbDevice formatDevice) { this(formatDevice, true); }
        SystemTrack(UsbDevice formatDevice, boolean streaming) {
            this.formatDevice = formatDevice;
            this.streaming = streaming;
        }
        volatile boolean pendingPlay;
        private Object pendingSource;
        private int pendingStart, pendingEnd;
        private boolean requireBoundary, verifyDrain;
        private long activity;
        private volatile boolean rebuilding;
        private long acceptedBytes;
        private Thread writer;
        private int lastDeviceId = -1;
        private volatile UsbDevice pinned;
        private volatile boolean alias;
        private volatile long nextPermissionCheck;
        private volatile int preferredId = -1;
        private volatile long generation = -1;
        private long waitingSince, lastPin;

        // A duplicate advances its own cursor. Do not modify either buffer to
        // test aliasing. Direct buffers need a drain/rebuild even if they match.
        private boolean continuesRange(Object source, int start) {
            if (start != pendingStart) return false;
            if (source == pendingSource) return true;
            if (!(pendingSource instanceof ByteBuffer a) || !(source instanceof ByteBuffer b)
                    || a.capacity() != b.capacity() || a.limit() != b.limit() || pendingEnd > a.limit()
                    || a.isDirect() != b.isDirect()) return false;
            if (a.hasArray() && b.hasArray()) {
                if (a.array() != b.array() || a.arrayOffset() != b.arrayOffset()) return false;
                if (a.isDirect()) verifyDrain = true;
                return true;
            }
            if (!a.isDirect()) return false;
            try {
                // Alignment can disprove aliasing, never prove it. Compare
                // the actual retry range too, then require an explicit resume.
                if (Build.VERSION.SDK_INT >= 33 &&
                        a.alignmentOffset(0, 1 << 30) != b.alignmentOffset(0, 1 << 30)) return false;
                ByteBuffer first = a.duplicate(), retry = b.duplicate();
                first.position(start).limit(pendingEnd);
                retry.position(start).limit(pendingEnd);
                if (!first.equals(retry)) return false;
                verifyDrain = true;
                return true;
            } catch (RuntimeException | LinkageError unavailable) {
                return false;
            }
        }

        // ByteBuffer positions are bytes. Array offsets and results are elements.
        // Only a contiguous retry of the same range can retire a partial write.
        // Interleaved sources require an explicit flush/stop/release boundary.
        void account(Object source, int start, int count, int accepted) {
            if (accepted < 0 || accepted > count || start < 0 || start > Integer.MAX_VALUE - count) {
                requireBoundary = true;
                return;
            }
            acceptedBytes += (long) accepted * (source instanceof short[] ? 2 : source instanceof float[] ? 4 : 1);
            if (requireBoundary) return;
            if (pendingSource != null && !continuesRange(source, start)) {
                requireBoundary = true;
                return;
            }
            pendingEnd = Math.max(pendingEnd, start + count);
            pendingStart = start + accepted;
            pendingSource = pendingStart < pendingEnd ? source : null;
            if (pendingSource == null) pendingEnd = 0;
        }

        boolean clean() { return writer == null && !requireBoundary && pendingSource == null; }

        synchronized long beforeFlush() {
            return !streaming || writer != null ? -1 : activity;
        }

        synchronized void flushed(long before) {
            if (before < 0 || activity != before || writer != null) return;
            requireBoundary = verifyDrain = false;
            pendingSource = null;
            pendingStart = pendingEnd = 0;
            acceptedBytes = 0;
            resetWait();
        }

        synchronized void syncTarget(UsbAudioDeviceController devices) {
            long current = devices.routeGeneration();
            if (generation == current) return;
            preferredId = -1;
            pinned = null;
            resetWait();
            generation = current;
        }

        synchronized void resetWait() {
            waitingSince = lastPin = 0;
        }

        synchronized boolean retryPin(long now) {
            if (lastPin != 0 && now - lastPin < 80_000_000L) return false;
            lastPin = now;
            return true;
        }

        synchronized int waitForRoute(long now) {
            if (waitingSince == 0) waitingSince = now;
            // Ask the sink to rebuild a stale track. Never fail open to the speaker.
            return now - waitingSince >= 3_500_000_000L ? AudioTrack.ERROR_DEAD_OBJECT : 0;
        }

        static boolean usb(AudioDeviceInfo device) {
            if (device == null) return false;
            int type = device.getType();
            return type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET
                    || type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
        }

        // Audio port IDs are not UsbDevice IDs and may change after a kernel rebind.
        // Do not select an arbitrary USB output when more than one DAC is present.
        boolean pin(AudioTrack track, AudioManager manager, UsbAudioDeviceController devices) {
            if (manager == null) return false;
            syncTarget(devices);
            long expected = generation;
            AudioDeviceInfo[] ports = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (!devices.reconcilePorts(expected, ports)) return false;
            UsbDevice target = formatDevice == null ? devices.systemTarget() : formatDevice;
            if (target == null) return false;
            int deviceId = target.getDeviceId();
            AudioDeviceInfo match = null, only = null;
            int outputs = 0;
            for (AudioDeviceInfo device : ports) {
                if (!usb(device)) continue;
                boolean exact = UsbAudioDeviceController.matchesPort(target, device);
                if (devices.stalePort(device.getId(), deviceId, !exact)) continue;
                outputs++;
                only = device;
                if (!exact) continue;
                if (match != null) return false;
                match = device;
            }
            boolean useAlias = match == null;
            if (useAlias && outputs == 1) match = only;
            if (match == null || !devices.validSystemDevice(target, useAlias)
                    || !track.setPreferredDevice(match)) return false;
            synchronized (this) {
                if (generation != expected || !devices.bindPort(expected, match.getId(), deviceId,
                        formatDevice != null, useAlias)) return false;
                lastDeviceId = deviceId;
                alias = useAlias;
                pinned = target;
                nextPermissionCheck = System.nanoTime() + 350_000_000L;
                preferredId = match.getId();
                return true;
            }
        }

        boolean ready(UsbAudioDeviceController devices) {
            return formatDevice != null ? devices.formatRouteReady(formatDevice.getDeviceId())
                    : devices.systemTrackReady();
        }

        boolean authorized(UsbAudioDeviceController devices, long now) {
            UsbDevice target = pinned;
            if (target == null) return false;
            if (now >= nextPermissionCheck) {
                if (!devices.validSystemDevice(target, alias)) {
                    preferredId = -1;
                    return false;
                }
                nextPermissionCheck = now + 350_000_000L;
            }
            return generation == devices.routeGeneration();
        }

        boolean routed(AudioTrack track) {
            if (preferredId < 0) return false;
            if (Build.VERSION.SDK_INT >= 36) return Api36.onlyTarget(track, preferredId);
            AudioDeviceInfo actual = track.getRoutedDevice();
            return usb(actual) && actual.getId() == preferredId;
        }

        private static final class Api36 {
            static boolean onlyTarget(AudioTrack track, int preferredId) {
                java.util.List<AudioDeviceInfo> routes = track.getRoutedDevices();
                if (routes == null || routes.isEmpty()) return false;
                for (AudioDeviceInfo route : routes) {
                    if (!usb(route) || route.getId() != preferredId) return false;
                }
                return true;
            }
        }
    }

    private boolean prepareSystem(AudioTrack track, SystemTrack state) {
        if (!(finishingSystem || bypassUsbForNativeDolby || state.formatDevice != null)
                || !state.ready(devices)) return false;
        try {
            return state.pin(track, (AudioManager) runtime.getApplication()
                    .getSystemService(android.content.Context.AUDIO_SERVICE), devices);
        } catch (RuntimeException e) {
            return false;
        }
    }

    boolean deferSystemPlay(AudioTrack track) {
        SystemTrack state = systemTracks.get(track);
        if (state == null) return false;
        synchronized (state) { state.activity++; }
        if (state.rebuilding) return true;
        // systemWrite retries play on its own writer thread. A pending request
        // alone must not hide a subsequent external play after a late detach.
        if (finishingSystem && resumeAfterUnplug(track, state)) {
            state.pendingPlay = false;
            return false;
        }
        state.pendingPlay = !prepareSystem(track, state);
        return state.pendingPlay;
    }

    private boolean canResumeWithoutUsb(AudioTrack track, SystemTrack state) {
        return !enabled && finishingSystem && !state.rebuilding && state.clean()
                && systemTracks.get(track) == state && track.getPlayState() == AudioTrack.PLAYSTATE_PAUSED
                && devices.confirmedUnplug(state.lastDeviceId);
    }

    // Standalone PCM tracks have no host clock reset API. Never flush behind the
    // player's back or unpin an unplayed queue. Unknown/offloaded formats need
    // an explicit host boundary instead.
    private synchronized boolean resumeAfterUnplug(AudioTrack track, SystemTrack state) {
        synchronized (state) {
            try {
                if (!canResumeWithoutUsb(track, state)) return false;
                if (state.acceptedBytes > 0) {
                    int encoding = track.getAudioFormat();
                    if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_PCM_FLOAT
                            && encoding != AudioFormat.ENCODING_PCM_24BIT_PACKED
                            && encoding != AudioFormat.ENCODING_PCM_32BIT) return false;
                    int frame = VirtualSession.bytesPerFrame(track.getChannelCount(), encoding);
                    if (frame <= 0 || state.acceptedBytes % frame != 0
                            || Integer.toUnsignedLong(track.getPlaybackHeadPosition()) < state.acceptedBytes / frame)
                        return false;
                }
                if (!track.setPreferredDevice(null)) return false;
            } catch (RuntimeException | LinkageError unavailable) {
                return false;
            }
            systemTracks.remove(track, state);
        }
        finishDrainIfIdle();
        return true;
    }

    // Called before DefaultAudioSink.play on the renderer thread. The sink owns
    // written frame counts, timestamp polling and the position tracker together.
    void resumeHost(Object sink, Field audioTrack, Method flush) throws ReflectiveOperationException {
        if (!finishingSystem) return;
        AudioTrack track = (AudioTrack) audioTrack.get(sink);
        SystemTrack state = systemTracks.get(track);
        if (state == null) return;
        synchronized (state) {
            if (!canResumeWithoutUsb(track, state)) return;
            state.rebuilding = true;
        }
        try {
            flush.invoke(sink);
            // The old track is released asynchronously by the sink. Keep it
            // guarded against stale writes until the release hook arrives.
        } finally {
            synchronized (state) {
                state.rebuilding = audioTrack.get(sink) != track;
            }
        }
    }

    private void installHostResume(PluginHooks hooksApi, int priority) {
        try {
            Class<?> sink = runtime.getHostClassLoader().loadClass("com.google.android.exoplayer2.audio.DefaultAudioSink");
            Field audioTrack = sink.getDeclaredField("audioTrack");
            Method flush = sink.getDeclaredMethod("flush");
            if (audioTrack.getType() != AudioTrack.class || flush.getReturnType() != void.class) return;
            audioTrack.setAccessible(true);
            flush.setAccessible(true);
            hooks.add(hooksApi.intercept(sink.getDeclaredMethod("play"), priority, false, chain -> {
                try { resumeHost(chain.getThisObject(), audioTrack, flush); }
                catch (ReflectiveOperationException | RuntimeException error) {
                    runtime.log("USB sink resume unavailable", error);
                }
                return chain.proceed();
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            runtime.log("USB sink resume unavailable", error);
        }
    }

    // A successful method return alone is insufficient: flush is a no-op
    // while playing and on static tracks. Never hold our lock across Android.
    private static int flushState(AudioTrack track) {
        try {
            int mode = track.getPlayState();
            if (mode == AudioTrack.PLAYSTATE_PAUSED || mode == AudioTrack.PLAYSTATE_STOPPED) return mode;
        } catch (RuntimeException | LinkageError ignored) { }
        return -1;
    }

    Object flushSystemTrack(PluginChain chain) throws Throwable {
        AudioTrack track = (AudioTrack) chain.getThisObject();
        SystemTrack state = systemTracks.get(track);
        if (state == null) return chain.proceed();
        long before = state.beforeFlush();
        int mode = before < 0 ? -1 : flushState(track);
        Object result = chain.proceed();
        if (mode >= 0 && flushState(track) == mode) state.flushed(before);
        return result;
    }

    private Object systemWrite(PluginChain chain) throws Throwable {
        AudioTrack track = (AudioTrack) chain.getThisObject();
        SystemTrack state = systemTracks.get(track);
        if (state == null) return chain.proceed();
        Object source = chain.getArg(0);
        int requested = (Integer) chain.getArg(source instanceof ByteBuffer ? 1 : 2);
        int offset = source instanceof ByteBuffer ? ((ByteBuffer) source).position() : (Integer) chain.getArg(1);
        if (requested <= 0) return requested == 0 ? 0 : AudioTrack.ERROR_BAD_VALUE;
        // Android can delegate between write overloads. Only the outer call can
        // certify that the complete buffer was consumed. Never lock across write().
        boolean outer;
        synchronized (state) {
            if (systemTracks.get(track) != state) return 0;
            if (state.rebuilding) return AudioTrack.ERROR_DEAD_OBJECT;
            outer = state.writer == null;
            state.activity++;
            if (!outer && state.writer != Thread.currentThread()) {
                state.requireBoundary = true;
                return 0;
            }
            state.writer = Thread.currentThread();
        }
        Object written = null;
        try {
            written = guardedSystemWrite(chain, track, state);
            return written;
        } finally {
            if (outer) {
                boolean complete;
                synchronized (state) {
                    state.account(source, offset, requested, written instanceof Integer ? (int) written : -1);
                    state.writer = null;
                    complete = state.clean();
                }
                if (complete && finishingSystem) finishSystemTrack(track, state, true);
            }
        }
    }

    private Object guardedSystemWrite(PluginChain chain, AudioTrack track, SystemTrack state) throws Throwable {
        if (!finishingSystem) {
            if (!enabled) return 0; // The old virtual owner is still draining.
            if (state.formatDevice == null) {
                if (!nativeDolbyAllowed || Boolean.FALSE.equals(rendererDolby.get())) return AudioTrack.ERROR_DEAD_OBJECT;
                if (!bypassUsbForNativeDolby) return 0;
            } else if (bypassUsbForNativeDolby) return AudioTrack.ERROR_DEAD_OBJECT;
        }
        try {
            // A paused/stopped AudioTrack cannot report its actual route. Leave
            // the buffer (including array and timestamp writes) with the caller.
            if (!state.pendingPlay && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) return 0;
            state.syncTarget(devices);
            long now = System.nanoTime();
            if (!state.ready(devices)) return state.waitForRoute(now);
            if (state.pendingPlay) {
                if (!state.retryPin(now)) return state.waitForRoute(now);
                track.play();
                if (state.pendingPlay) return state.waitForRoute(now);
            }
            if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) return 0;
            if (!state.routed(track) && (!state.retryPin(now) || !prepareSystem(track, state)
                    || !state.routed(track))) return state.waitForRoute(now);
            if (!state.authorized(devices, now)) return state.waitForRoute(now);
            state.resetWait();
        } catch (RuntimeException e) {
            return AudioTrack.ERROR_DEAD_OBJECT;
        }
        // Retain protection across partial writes. Only this already-created
        // track is handed back, never the PCM of a retired virtual session.
        return chain.proceed();
    }

    private synchronized void finishSystemTrack(AudioTrack track, SystemTrack state, boolean afterWrite) {
        synchronized (state) {
            if (enabled || (afterWrite && (!state.clean() || state.verifyDrain))
                    || !systemTracks.remove(track, state)) return;
        }
        finishDrainIfIdle();
    }

    private void setFinishingSystem(boolean value) {
        synchronized (lock) {
            finishingSystem = value;
            devices.setNativeDolby(value || bypassUsbForNativeDolby);
        }
    }

    void setNativeDolbyRoute(boolean allowed, boolean bypass) {
        nativeDolbyAllowed = allowed;
        updateBypass(allowed && bypass);
    }

    void setBypassUsbForNativeDolby(boolean bypass) {
        setNativeDolbyRoute(bypass, bypass);
    }

    private void updateBypass(boolean bypass) {
        synchronized (lock) {
            if (closed || bypassUsbForNativeDolby == bypass) return;
            devices.setNativeDolby(finishingSystem || bypass);
            bypassUsbForNativeDolby = bypass;
        }
        devices.notifyStateChanged();
    }

    @Override public void setSpatialRendering(boolean active) {
        if (spatialRendering == active) return;
        spatialRendering = active;
        refresh();
    }

    static String fidelityLabel(boolean spatial, boolean perfect) {
        if (spatial) return " · SpatialEnhancer 空间渲染 PCM（非原始音轨逐比特）";
        return perfect ? " · USB 段逐比特" : " · USB 段非逐比特";
    }

    UsbExclusiveOutput(PluginContext runtime, UsbExclusiveConfig.Store configStore) {
        this.runtime = runtime;
        this.configStore = configStore;
        this.config = configStore.read();
        this.observers = new UsbOutput.Observers(runtime, new UsbOutput.Status(false, "正在检测 USB DAC"));
        this.devices = new UsbAudioDeviceController(runtime, this::refresh);
        refresh();
    }

    @Override public UsbOutput.Status status() {
        return observers.current();
    }

    @Override public AutoCloseable observe(Consumer<UsbOutput.Status> observer) {
        return observers.add(observer);
    }

    UsbExclusiveConfig currentConfig() {
        return config;
    }

    synchronized boolean updateConfig(UsbExclusiveConfig next) {
        if (next == null) return false;
        try {
            configStore.write(next);
            UsbExclusiveConfig previous = config;
            config = next;
            if (previous.hardwareVolume != next.hardwareVolume) {
                devices.syncLiveHardwareVolume(next.hardwareVolume);
            }
            refresh();
            return true;
        } catch (Exception | LinkageError error) {
            runtime.log("Failed to save USB exclusive config", error);
            return false;
        }
    }

    void setVolume(UsbVolume.View origin, int index) {
        if ((enabled || draining) && !closed) devices.setVolume(origin, index);
    }

    boolean requestPermission() {
        if (closed) return false;
        boolean prompted = devices.requestPermission(true);
        refresh();
        return prompted;
    }

    @Override public synchronized void setEnabled(boolean value) {
        if (closed) return;
        if (enabled == value && !(value && hookFailed)) return;
        if (value) {
            if (finishingSystem) setFinishingSystem(false);
            devices.acceptStreams(true);
            enabled = true;
            afterDrain = null;
            // Re-enabling during a deferred shutdown must not rebuild an active DAC.
            if (!draining) {
                devices.startListening();
                if (!guarding) attachHooks();
            }
            guarding = draining = false;
        } else {
            // Close admission before inspecting sessions. An open already committed
            // under stateLock completes its assignment under the session lock.
            devices.acceptStreams(false);
            // Keep deferred play requests and paused tracks until a confirmed
            // write or an explicit stop/release. New tracks go straight to Android.
            VirtualSession[] tracks;
            synchronized (sessions) {
                sessions.values().removeIf(s -> s.fallbackToAndroid);
                tracks = sessions.values().toArray(new VirtualSession[0]);
            }
            for (VirtualSession s : tracks) {
                synchronized (s) {
                    if (s.stream == null || s.stream != devices.owner()) releaseSession(s, true);
                }
            }
            draining = true;
            enabled = false;
            finishDrainIfIdle();
        }
        refresh();
        if (value && hookFailed) throw new IllegalStateException("USB 独占输出监听未能启用");
    }

    boolean isDraining() { return draining; }

    synchronized boolean whenDrained(Runnable callback) {
        if (!draining && !guarding) return false;
        afterDrain = callback;
        return true;
    }

    private synchronized void finishDrainIfIdle() {
        if (enabled || closed || (!draining && !guarding)) return;
        if (draining) {
            if (devices.outputPending()) return;
            draining = false;
            if (!systemTracks.isEmpty()) {
                guarding = true;
                setFinishingSystem(true);
                return;
            }
            devices.resetAllStreams();
            devices.stopListening();
        }
        if (finishingSystem) {
            if (!systemTracks.isEmpty()) return;
            setFinishingSystem(false);
            devices.stopListening();
        }
        // Dead tracks keep only the write guard until stop/release. No USB
        // resources or route announcement depend on a preloaded deck exiting.
        guarding = !sessions.isEmpty();
        if (guarding) return;
        detachHooks();
        Runnable done = afterDrain;
        afterDrain = null;
        if (done != null) {
            // Queue the final route/slider update before master cleanup cancels observers.
            refresh();
            main.post(done);
        }
    }

    private synchronized void registerSession(AudioTrack track, VirtualSession session) {
        if (enabled && !closed) sessions.put(track, session);
    }

    void endTrack(Object track, VirtualSession s, boolean release) {
        synchronized (this) {
            boolean retire = release || !enabled || s.retired;
            if (retire) sessions.remove(track);
            // stop() is also the host's normal end-of-stream signal.
            releaseSession(s, retire, !release);
            finishDrainIfIdle();
        }
        refresh();
    }

    private void attachHooks() {
        detachHooks();
        hookFailed = false;
        if (!devices.isUsbHostAvailable()) {
            refresh();
            return;
        }
        try {
            deoptimizeHotTargets();
            installCreationHooks();
            installMethodInterceptors();
        } catch (Exception | LinkageError error) {
            runtime.log("USB exclusive hook setup failed", error);
            detachHooks();
            hookFailed = true;
        }
    }

    private void detachHooks() {
        hookFailed = false;
        try {
            hooks.close();
        } catch (RuntimeException error) {
            runtime.log("USB exclusive hook cleanup failed", error);
        }
        synchronized (lock) {
            builders.clear();
            systemTracks.clear();
        }
        synchronized (sessions) {
            for (VirtualSession s : sessions.values()) {
                releaseSession(s, true);
            }
            sessions.clear();
        }
    }

    private void deoptimizeHotTargets() {
        ClassLoader hostLoader = runtime.getHostClassLoader();
        if (hostLoader == null) return;
        PluginHooks ph = runtime.getHooks();
        for (String clsName : new String[]{
                "com.google.android.exoplayer2.audio.DefaultAudioSink",
                "com.google.android.exoplayer2.audio.AudioTrackPositionTracker"}) {
            try {
                Class<?> cls = Class.forName(clsName, false, hostLoader);
                for (Method m : cls.getDeclaredMethods()) {
                    String n = m.getName();
                    if (n.contains("write") || n.contains("handleBuffer") || n.contains("Buffer")
                            || n.contains("Position") || n.contains("Latency")
                            || n.equals("play") || n.equals("pause") || n.equals("flush")) {
                        ph.deoptimize(m);
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private void observeBuilderSetter(String method, Class<?> argType, Class<?> expected, BuilderUpdater updater)
            throws NoSuchMethodException {
        hooks.add(runtime.getHooks().observe(
                AudioTrack.Builder.class.getDeclaredMethod(method, argType),
                new PluginObserver() {
                    @Override public void after(PluginObservation call) {
                        if (closed || !enabled || call.getThrowable() != null) return;
                        Object recv = call.getReceiver();
                        Object[] args = call.getArguments();
                        if (!(recv instanceof AudioTrack.Builder) || args == null || args.length < 1) return;
                        if (!expected.isInstance(args[0])) return;
                        synchronized (lock) {
                            BuilderState state = builders.computeIfAbsent((AudioTrack.Builder) recv, k -> new BuilderState());
                            updater.apply(state, args[0]);
                        }
                    }
                }));
    }

    VirtualSession createEligibleSession(AudioAttributes attrs, AudioFormat format, int mode, boolean offloaded, int bufferBytes) {
        if (systemRoute(rendererDolby.get())) return null;
        return createStereoSession(attrs, format, mode, offloaded, bufferBytes);
    }

    private VirtualSession createStereoSession(AudioAttributes attrs, AudioFormat format, int mode,
                                                boolean offloaded, int bufferBytes) {
        if (!enabled || closed || hookFailed || attrs == null || format == null) return null;
        if (attrs.getUsage() != AudioAttributes.USAGE_MEDIA) return null;
        if (mode != AudioTrack.MODE_STREAM || offloaded) return null;
        int rate = format.getSampleRate();
        int ch = format.getChannelCount();
        int enc = format.getEncoding();
        if (rate <= 0 || (ch != 1 && ch != 2)) return null;
        if (!devices.hasAuthorizedPlaybackCandidate(rate, ch, enc)) {
            UsbAudioDeviceController.DeviceSnapshot snap = devices.snapshot();
            if (snap.hasDevice && !snap.authorized) {
                devices.requestPermission(false);
                refresh();
            }
            return null;
        }
        return new VirtualSession(rate, ch, enc, bufferBytes);
    }

    private void installCreationHooks() throws NoSuchMethodException {
        bindRenderer("com.apple.android.music.playback.renderer.SVAudioRendererV2", "consumeDecoderOutputBuffers");
        bindRenderer("com.google.android.exoplayer2.audio.MediaCodecAudioRenderer", "processOutputBuffer");
        hooks.add(runtime.getHooks().hook(
                AudioTrack.class.getDeclaredConstructor(
                        AudioAttributes.class, AudioFormat.class, int.class, int.class, int.class),
                PluginHooks.PRIORITY_HIGH, false,
                new PluginHook() {
                    @Override public void before(PluginCall call) {
                        if (builderBuildDepth.get() > 0) return;
                        Object[] args = call.getArguments();
                        if (args == null || args.length < 5) return;
                        AudioAttributes attrs = args[0] instanceof AudioAttributes ? (AudioAttributes) args[0] : null;
                        AudioFormat format = args[1] instanceof AudioFormat ? (AudioFormat) args[1] : null;
                        int mode = args[3] instanceof Integer ? (Integer) args[3] : -1;
                        if (enabled && systemRoute(rendererDolby.get()) && attrs != null
                                && attrs.getUsage() == AudioAttributes.USAGE_MEDIA && mode == AudioTrack.MODE_STREAM) {
                            devices.beforeSystemTrack();
                            pendingSystem.set(true);
                            return;
                        }
                        VirtualSession session = createStereoSession(attrs, format, mode, false, (Integer) args[2]);
                        if (session != null) pendingInitSession.set(session);
                    }

                    @Override public void after(PluginCall call) {
                        if (builderBuildDepth.get() > 0) return;
                        if (pendingSystem.get() != null) {
                            pendingSystem.remove();
                            if (call.getThrowable() == null && call.getReceiver() instanceof AudioTrack)
                                registerSystemTrack((AudioTrack) call.getReceiver(), true);
                            return;
                        }
                        VirtualSession session = pendingInitSession.get();
                        pendingInitSession.remove();
                        if (session != null && call.getThrowable() == null
                                && call.getReceiver() instanceof AudioTrack) {
                            registerSession((AudioTrack) call.getReceiver(), session);
                        }
                    }
                }));

        observeBuilderSetter("setAudioAttributes", AudioAttributes.class, AudioAttributes.class,
                (s, a) -> s.attributes = (AudioAttributes) a);
        observeBuilderSetter("setAudioFormat", AudioFormat.class, AudioFormat.class,
                (s, a) -> s.format = (AudioFormat) a);
        observeBuilderSetter("setBufferSizeInBytes", int.class, Integer.class,
                (s, a) -> s.bufferBytes = (Integer) a);
        observeBuilderSetter("setTransferMode", int.class, Integer.class,
                (s, a) -> s.transferMode = (Integer) a);
        if (Build.VERSION.SDK_INT >= 29) {
            observeBuilderSetter("setOffloadedPlayback", boolean.class, Boolean.class,
                    (s, a) -> s.offloaded = (Boolean) a);
        }

        hooks.add(runtime.getHooks().intercept(
                AudioTrack.Builder.class.getDeclaredMethod("build"),
                PluginHooks.PRIORITY_HIGH, false, chain -> {
                    BuilderState state;
                    synchronized (lock) {
                        state = builders.get(chain.getThisObject());
                    }
                    boolean systemTrack = enabled && systemRoute(rendererDolby.get())
                            && (state == null || state.attributes == null
                            || state.attributes.getUsage() == AudioAttributes.USAGE_MEDIA);
                    if (systemTrack) devices.beforeSystemTrack();
                    int depth = builderBuildDepth.get();
                    builderBuildDepth.set(depth + 1);
                    Object created;
                    try {
                        created = chain.proceed();
                    } finally {
                        if (depth == 0) builderBuildDepth.remove();
                        else builderBuildDepth.set(depth);
                    }
                    if (systemTrack && created instanceof AudioTrack) {
                        registerSystemTrack((AudioTrack) created,
                                state != null && state.transferMode == AudioTrack.MODE_STREAM);
                    } else if (created instanceof AudioTrack && state != null) {
                        int bytes = state.bufferBytes;
                        if (bytes <= 0 && state.format != null) {
                            int frameBytes = VirtualSession.bytesPerFrame(
                                    state.format.getChannelCount(), state.format.getEncoding());
                            bytes = ((AudioTrack) created).getBufferSizeInFrames() * frameBytes;
                        }
                        VirtualSession session = createStereoSession(
                                state.attributes, state.format, state.transferMode, state.offloaded, bytes);
                        if (session != null) {
                            registerSession((AudioTrack) created, session);
                        }
                    }
                    return created;
                }));
    }

    private synchronized void registerSystemTrack(AudioTrack track, boolean streaming) {
        if (enabled && !closed) systemTracks.put(track, new SystemTrack(null, streaming));
    }

    // ExoPlayer normally smooths AudioTrack samples against elapsed time. That
    // estimate can keep moving while a USB transfer is stalled. Keep the sink's
    // own media offset, speed mapping, and end-of-stream clock intact.
    private void installUsbClock(PluginHooks ph, int priority) {
        try {
            Class<?> tracker = runtime.getHostClassLoader().loadClass(
                    "com.google.android.exoplayer2.audio.AudioTrackPositionTracker");
            Field track = tracker.getDeclaredField("audioTrack");
            Method position = tracker.getDeclaredMethod("getCurrentPositionUs", boolean.class);
            if (track.getType() != AudioTrack.class || position.getReturnType() != long.class) return;
            track.setAccessible(true);
            hooks.add(ph.intercept(position, priority, false, chain -> {
                VirtualSession session = activeSession(track.get(chain.getThisObject()));
                if (session == null || session.playState == AudioTrack.PLAYSTATE_STOPPED)
                    return chain.proceed();
                return session.positionUs();
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            runtime.log("USB clock using AudioTrack playback head", e);
        }
    }

    private void installMethodInterceptors() throws NoSuchMethodException {
        PluginHooks ph = runtime.getHooks();
        int prio = PluginHooks.PRIORITY_HIGH;
        installUsbClock(ph, prio);
        installHostResume(ph, prio);

        hooks.add(ph.intercept(AudioTrack.class.getDeclaredMethod("play"), prio, false, chain -> {
            VirtualSession s = activeSession(chain.getThisObject());
            if (s == null) {
                if (deferSystemPlay((AudioTrack) chain.getThisObject())) return null;
                return chain.proceed();
            }
            playSession(s);
            refresh();
            return null;
        }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class, int.class, int.class),
                prio, false, this::handleWriteByteBuffer));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class, int.class, int.class, long.class),
                prio, false, this::handleWriteByteBuffer));

        for (Class<?> type : new Class<?>[] {byte[].class, short[].class, float[].class}) {
            if (type != float[].class) {
                hooks.add(ph.intercept(AudioTrack.class.getDeclaredMethod("write", type, int.class, int.class),
                        prio, false, this::handleWriteArray));
            }
            hooks.add(ph.intercept(AudioTrack.class.getDeclaredMethod("write", type, int.class, int.class, int.class),
                    prio, false, this::handleWriteArray));
        }

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("pause"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) {
                        SystemTrack state = systemTracks.get(chain.getThisObject());
                        if (state != null) {
                            state.pendingPlay = false;
                            state.resetWait();
                        }
                        return chain.proceed();
                    }
                    pauseSession(s);
                    return null;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("flush"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return flushSystemTrack(chain);
                    flushSession(s);
                    return null;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("stop"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) {
                        SystemTrack state = systemTracks.get(chain.getThisObject());
                        if (state != null) {
                            state.pendingPlay = false;
                            state.resetWait();
                            if (!enabled) finishSystemTrack((AudioTrack) chain.getThisObject(), state, false);
                        }
                        return chain.proceed();
                    }
                    endTrack(chain.getThisObject(), s, false);
                    return null;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("release"),
                prio, false, chain -> {
                    Object recv = chain.getThisObject();
                    if (systemTracks.remove(recv) != null && !enabled) finishDrainIfIdle();
                    VirtualSession s = recv instanceof AudioTrack ? sessions.get(recv) : null;
                    if (s != null) endTrack(recv, s, true);
                    return chain.proceed();
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("getPlayState"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    return s == null ? chain.proceed() : s.playState;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("getPlaybackHeadPosition"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    return (int) s.headFrames();
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("getTimestamp", AudioTimestamp.class),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    // USB transfer completions are not DAC presentation timestamps.
                    return Boolean.FALSE;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("getUnderrunCount"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    UsbAudioDeviceController.ActiveStream stream = s.stream;
                    if (stream == null || stream.released.get()) return 0;
                    return stream.underruns();
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("setVolume", float.class),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    Object arg = chain.getArg(0);
                    float gain = arg instanceof Float ? NeriSession.clampGain((Float) arg) : 0f;
                    s.gain = gain;
                    UsbAudioDeviceController.ActiveStream stream = s.stream;
                    if (stream != null && stream.playerGain(gain)) devices.notifyStateChanged();
                    return AudioTrack.SUCCESS;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("setStereoVolume", float.class, float.class),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    float left = chain.getArg(0) instanceof Float ? (Float) chain.getArg(0) : 1.0f;
                    float right = chain.getArg(1) instanceof Float ? (Float) chain.getArg(1) : 1.0f;
                    // The backend has one multiplier; never boost a muted channel.
                    float gain = NeriSession.clampGain(Math.min(left, right));
                    s.gain = gain;
                    UsbAudioDeviceController.ActiveStream stream = s.stream;
                    if (stream != null && stream.playerGain(gain)) devices.notifyStateChanged();
                    return AudioTrack.SUCCESS;
                }));

        try {
            Method getLatency = AudioTrack.class.getDeclaredMethod("getLatency");
            hooks.add(ph.intercept(getLatency, prio, false, chain -> {
                VirtualSession s = activeSession(chain.getThisObject());
                if (s == null) return chain.proceed();
                // Do not subtract the unsent USB queue a second time.
                return 0;
            }));
        } catch (NoSuchMethodException ignored) {}
    }

    private Object handleWriteByteBuffer(PluginChain chain) throws Throwable {
        VirtualSession s = activeSession(chain.getThisObject());
        if (s == null) return systemWrite(chain);
        if (!(chain.getArg(0) instanceof ByteBuffer)) return AudioTrack.ERROR_BAD_VALUE;
        ByteBuffer src = (ByteBuffer) chain.getArg(0);
        int requested = (Integer) chain.getArg(1);
        int mode = (Integer) chain.getArg(2);
        if (requested < 0 || requested > src.remaining()) return AudioTrack.ERROR_BAD_VALUE;
        int written = submit(s, src, requested, mode);
        return written == FALLBACK ? androidFallback(chain, s) : written;
    }

    private Object handleWriteArray(PluginChain chain) throws Throwable {
        VirtualSession s = activeSession(chain.getThisObject());
        if (s == null) return systemWrite(chain);
        Object a = chain.getArg(0);
        int offset = (Integer) chain.getArg(1);
        int count = (Integer) chain.getArg(2);
        int mode = chain.getArgs().length == 3 ? AudioTrack.WRITE_BLOCKING : (Integer) chain.getArg(3);
        if (!(a instanceof byte[] || a instanceof short[] || a instanceof float[]))
            return AudioTrack.ERROR_BAD_VALUE;
        int width = a instanceof byte[] ? 1 : a instanceof short[] ? 2 : 4;
        if ((width == 2 && s.encoding != AudioFormat.ENCODING_PCM_16BIT)
                || (width == 4 && s.encoding != AudioFormat.ENCODING_PCM_FLOAT))
            return AudioTrack.ERROR_INVALID_OPERATION;
        int length = a instanceof byte[] ? ((byte[]) a).length
                : a instanceof short[] ? ((short[]) a).length : ((float[]) a).length;
        if (offset < 0 || count < 0 || offset > length - count) return AudioTrack.ERROR_BAD_VALUE;
        int written;
        synchronized (s.copyLock) {
            int n = Math.min(count, VirtualSession.COPY_BYTES / width);
            int bytes = n * width;
            bytes -= bytes % s.frameBytes;
            ByteBuffer copy = s.scratch(bytes);
            if (width == 1) copy.put((byte[]) a, offset, bytes);
            else if (width == 2)
                for (int i = 0; i < bytes / 2; i++) copy.putShort(((short[]) a)[offset + i]);
            else
                for (int i = 0; i < bytes / 4; i++) copy.putFloat(((float[]) a)[offset + i]);
            copy.flip();
            written = submit(s, copy, bytes, mode);
        }
        if (written == FALLBACK) return androidFallback(chain, s);
        return written <= 0 ? written : written / width;
    }

    private static final int FALLBACK = Integer.MIN_VALUE;

    int submit(VirtualSession s, ByteBuffer src, int requested, int mode) {
        if (mode != AudioTrack.WRITE_BLOCKING && mode != AudioTrack.WRITE_NON_BLOCKING)
            return AudioTrack.ERROR_BAD_VALUE;
        if (requested == 0) return 0;
        if (nativeDolbyAllowed && Boolean.TRUE.equals(rendererDolby.get())) return AudioTrack.ERROR_DEAD_OBJECT;
        if (requested < s.frameBytes)
            return AudioTrack.ERROR_BAD_VALUE;
        requested -= requested % s.frameBytes;
        if (s.playState != AudioTrack.PLAYSTATE_PLAYING) {
            int staged = s.stageBeforePlay(src, requested);
            if (staged != -1) return staged;
        }
        UsbAudioDeviceController.ActiveStream stream = ensureStreamOpen(s);
        if (stream == null) return s.retired ? AudioTrack.ERROR_DEAD_OBJECT : 0;
        if (stream.fallback) {
            if (!stream.released.get()) return 0;
            synchronized (s) {
                if (s.stream != stream || s.retired || !enabled || bypassUsbForNativeDolby || !devices.mayFallback(stream))
                    return AudioTrack.ERROR_DEAD_OBJECT;
                return FALLBACK;
            }
        }
        int written;
        int pos = src.position();
        boolean blocking = mode == AudioTrack.WRITE_BLOCKING;
        if (src.isDirect()) {
            written = stream.write(src, requested, blocking);
        } else {
            synchronized (s.copyLock) {
                int bytes = Math.min(requested, VirtualSession.COPY_BYTES);
                bytes -= bytes % s.frameBytes;
                written = stream.write(s.copyPcmBytes(src, bytes), bytes, blocking);
            }
        }
        if (written > 0) src.position(pos + written);
        return written;
    }

    private Object androidFallback(PluginChain chain, VirtualSession s) throws Throwable {
        AudioTrack track = (AudioTrack) chain.getThisObject();
        SystemTrack state;
        synchronized (this) {
            synchronized (s) {
                if (closed || !enabled || s.retired || s.stream == null || sessions.get(track) != s
                        || !s.stream.fallback || bypassUsbForNativeDolby) return AudioTrack.ERROR_DEAD_OBJECT;
                state = new SystemTrack(s.stream.device);
                state.rebuilding = true;
                state.pendingPlay = s.playState == AudioTrack.PLAYSTATE_PLAYING;
                // Install the route guard before switching the hooks away from
                // the virtual session. Even the first write must pass it.
                systemTracks.put(track, state);
                s.fallbackToAndroid = true;
                s.stream = null;
                sessions.remove(track);
            }
        }
        if (track.setVolume(s.gain) != AudioTrack.SUCCESS) {
            state.pendingPlay = false;
            return AudioTrack.ERROR_DEAD_OBJECT;
        }
        state.rebuilding = false;
        return systemWrite(chain);
    }

    private VirtualSession activeSession(Object receiver) {
        if (closed || !(receiver instanceof AudioTrack)) return null;
        VirtualSession s = sessions.get(receiver);
        if (s == null || s.fallbackToAndroid) return null;
        return s;
    }

    void playSession(VirtualSession s) {
        synchronized (s) {
            if (s.retired || s.fallbackToAndroid) return;
            // A busy reservation consumes nothing. The next write retries after the
            // other AudioTrack's asynchronous pause reaches the controller.
            s.playState = AudioTrack.PLAYSTATE_PLAYING;
            UsbAudioDeviceController.ActiveStream stream = ensureStreamOpen(s);
            if (stream != null && !stream.playing) devices.play(stream);
        }
    }

    void pauseSession(VirtualSession s) {
        synchronized (s) {
            s.playState = AudioTrack.PLAYSTATE_PAUSED;
            if (s.stream != null) devices.pause(s.stream);
            s.headFrames();
        }
    }

    void flushSession(VirtualSession s) {
        synchronized (s) {
            s.takePrefill();
            if (!enabled) s.retired = true;
            devices.releaseStream(s.stream);
            s.stream = null;
            s.clearClock();
        }
    }

    void releaseSession(VirtualSession s, boolean retire) {
        releaseSession(s, retire, !retire);
    }

    private void releaseSession(VirtualSession s, boolean retire, boolean stop) {
        synchronized (s) {
            s.retired |= retire;
            s.playState = AudioTrack.PLAYSTATE_STOPPED;
            s.clearClock();
            s.takePrefill();
            UsbAudioDeviceController.ActiveStream stream = s.stream;
            s.stream = null;
            if (stream != null) {
                devices.releaseStream(stream, stop);
            }
        }
    }

    private UsbAudioDeviceController.ActiveStream ensureStreamOpen(VirtualSession s) {
        synchronized (s) {
            if (s.retired || closed || s.fallbackToAndroid) return null;
            if (enabled && bypassUsbForNativeDolby && s.stream == null) {
                // A preloaded stereo deck must retry on return, never fall through to Android.
                s.handoff = true;
                return null;
            }
            if (s.stream != null) {
                if (!s.stream.retiring && !s.stream.released.get()) return s.stream;
                // A terminal transport error must never become a silent retry or
                // fall through to Android. Preserve the original verified USB-only
                // fallback check for a first open with no consumed PCM.
                if (s.stream.failed || s.stream.detached) return s.stream;
                s.headFrames();
                s.stream = null;
                s.handoff = true;
            }
            if (!enabled || bypassUsbForNativeDolby) {
                s.retired = true;
                return null;
            }
            if (s.playState != AudioTrack.PLAYSTATE_PLAYING) return null;
            // A competing deck can retry every few milliseconds. No Binder
            // queries or exception allocation until the owner actually pauses.
            if (devices.busy()) {
                s.handoff = true;
                return null;
            }
            UsbAudioDeviceController.ActiveStream opened;
            try {
                opened = devices.openStream(s.sampleRate, s.channels, s.encoding, config);
            } catch (UsbAudioDeviceController.Busy busy) {
                s.handoff = true;
                // Another deck still owns the DAC. Let ExoPlayer retry without
                // consuming PCM, opening Android output or closing the first deck.
                return null;
            }
            if (opened == null) {
                if (enabled && bypassUsbForNativeDolby) return null;
                // The selected device disappeared. Never spill staged PCM to the speaker.
                s.retired = true;
                s.takePrefill();
                return null;
            }
            opened.handoff |= s.handoff;
            s.handoff = opened.handoff;
            s.streamBaseFrames = s.pausedHeadFrames;
            opened.playerGain(s.gain);
            opened.prefill = s.takePrefill();
            s.stream = opened;
            devices.play(opened);
            return opened;
        }
    }

    private void refresh() {
        if (closed) return;
        if (draining && !devices.outputPending()) finishDrainIfIdle();
        if (closed) return;
        if (!devices.isUsbHostAvailable()) {
            observers.publish(new UsbOutput.Status(false, "系统不支持 USB Host 模式"));
            return;
        }
        UsbAudioDeviceController.DeviceSnapshot snap = devices.snapshot();
        UsbAudioDeviceController.ActiveStream stream = snap.stream;
        boolean tail = snap.tail;
        if ((enabled || draining) && !hookFailed && stream != null && !stream.released.get() && !stream.failed
                && (tail || !stream.retiring) && !stream.detached && snap.authorized && NeriSession.USB.ensureLoaded()) {
            UsbVolume.View volume = stream.volume;
            String volNote = volume == null ? "" : volume.muted || volume.value == 0
                    ? " · 静音" : !stream.hardwareVolumeActive ? " · 软件音量"
                    : stream.systemGain < 1f ? " · 硬件音量 + 软件衰减" : " · 硬件音量";
            String underrunNote = stream.underruns() > 0 ? " · 欠载 " + stream.underruns() : "";
            boolean active = stream.ready && stream.started && stream.transferred && stream.playing;
            String prefix = tail ? "正在播放曲尾 · " : stream.paused ? "独占已暂停 · "
                    : stream.waitingForInput ? "等待播放器提供音频 · "
                    : active ? "独占直出中 · " : "正在准备 USB 独占 · ";
            String path = !active ? "" : " · 已绕过 Android SRC"
                    + fidelityLabel(spatialRendering, stream.perfect && !stream.processed);
            String format = stream.ready ? " (UAC " + stream.uacVersion + ".0) · "
                    + stream.sampleRate + " Hz / " + stream.targetBits + "-bit" : "";
            if (draining) prefix = "当前音轨停止后退出独占 · " + prefix;
            observers.publish(new UsbOutput.Status(true, prefix + stream.deviceName + format + path
                    + volNote + underrunNote + (stream.queueTargetMs > stream.durationMs
                    ? " · 后台缓冲 " + stream.queueTargetMs + " ms" : ""), volume, true));
            return;
        }

        if (!snap.hasDevice) {
            observers.publish(new UsbOutput.Status(false, "未检测到 USB 音频设备，请插入小尾巴或 DAC"));
            return;
        }
        if (!enabled) {
            observers.publish(new UsbOutput.Status(true,
                    "已检测到 " + snap.productName + "，开启 USB 独占直出后可绕过 Android SRC"));
            return;
        }
        if (hookFailed) {
            observers.publish(new UsbOutput.Status(true, "USB 独占监听未能启用，详情见插件日志"));
            return;
        }
        if (!NeriSession.USB.ensureLoaded()) {
            observers.publish(new UsbOutput.Status(false, "原生 USB 驱动库加载失败"));
            return;
        }
        if (!snap.authorized) {
            observers.publish(new UsbOutput.Status(true,
                    "已检测到 " + snap.productName + "（未授权），播放时或点击下方设备项申请 USB 权限"));
            return;
        }

        if (bypassUsbForNativeDolby) {
            observers.publish(new UsbOutput.Status(true, "原生杜比全景声由 Android 系统输出，立体声音轨将恢复 USB 独占", null, true));
            return;
        }
        String failure = devices.lastOpenError(snap);
        if (failure != null) {
            observers.publish(new UsbOutput.Status(true, failure));
            return;
        }
        observers.publish(new UsbOutput.Status(true,
                "已就绪 · " + snap.productName + "，下次播放或切歌时进入 USB 独占直出", null, true));
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            draining = false;
            afterDrain = null;
            main.removeCallbacksAndMessages(null);
            detachHooks();
            devices.close();
        }
        observers.close();
    }
}
