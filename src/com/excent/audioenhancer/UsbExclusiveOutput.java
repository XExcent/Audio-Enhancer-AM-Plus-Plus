package com.excent.audioenhancer;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;

import dev.amenhancer.plugin.api.PluginCall;
import dev.amenhancer.plugin.api.PluginChain;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHook;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginInterceptor;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;

import java.lang.reflect.Method;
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
final class UsbExclusiveOutput implements UsbOutput, UsbPureDecoder.Target {
    private static final class BuilderState {
        AudioAttributes attributes;
        AudioFormat format;
        int transferMode = AudioTrack.MODE_STREAM;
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
        final int frameBytes;
        volatile boolean retired;
        volatile UsbPurePath pure;
        volatile String pureReason;

        VirtualSession(int sampleRate, int channels, int encoding) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.encoding = encoding;
            this.frameBytes = channels * (encoding == AudioFormat.ENCODING_PCM_16BIT ? 2
                    : encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED ? 3 : 4);
        }

        // AudioTrack consumes raw native PCM. duplicate()/slice() can change order()
        // without changing the bytes. Never reinterpret samples based on that flag.
        ByteBuffer copyPcmBytes(ByteBuffer src, int bytes) {
            if (fallbackCopyBuf == null || fallbackCopyBuf.capacity() < bytes) {
                fallbackCopyBuf = ByteBuffer.allocateDirect(Math.max(4096, bytes));
            }
            ByteBuffer view = src.duplicate();
            view.limit(view.position() + bytes);
            fallbackCopyBuf.clear();
            fallbackCopyBuf.put(view);
            fallbackCopyBuf.flip();
            return fallbackCopyBuf;
        }

        // Keep preloaded PCM local until play(). Every native ring holds at least 2048 frames.
        synchronized int stageBeforePlay(ByteBuffer src, int requested) {
            if (retired) return AudioTrack.ERROR_DEAD_OBJECT;
            if (playState == AudioTrack.PLAYSTATE_PLAYING || stream != null) return -1;
            if (prefill == null) prefill = ByteBuffer.allocateDirect(2048 * frameBytes);
            int bytes = Math.min(prefill.remaining(), requested);
            bytes -= bytes % frameBytes;
            ByteBuffer view = src.duplicate();
            view.limit(view.position() + bytes);
            prefill.put(view);
            src.position(src.position() + bytes);
            return bytes;
        }

        synchronized ByteBuffer takePrefill() {
            ByteBuffer data = prefill;
            prefill = null;
            if (data != null) data.flip();
            return data;
        }

        void restorePrefill(AudioTrack track) {
            ByteBuffer data = takePrefill();
            if (data != null && data.hasRemaining()) {
                track.write(data, data.remaining(), AudioTrack.WRITE_BLOCKING);
            }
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
    private final ThreadLocal<Boolean> writing = new ThreadLocal<>();

    private volatile UsbExclusiveConfig config;
    private volatile boolean enabled, closed;
    private boolean hookFailed;
    private volatile UsbPureDecoder pureDecoder;
    private volatile String pureFailure, pureFallback;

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
            if (next.pureDecoder != previous.pureDecoder) {
                pureFallback = null;
                // Do not remove a playing track's clock hook or reopen its stream on a setting change.
                if (next.pureDecoder && enabled && !hookFailed) attachPure();
            }
            if (previous.hardwareVolume != next.hardwareVolume) {
                if (!next.hardwareVolume) {
                    synchronized (sessions) {
                        for (VirtualSession s : sessions.values()) {
                            if (s.pure != null) s.pure.reject("已关闭 DAC 硬件音量直控");
                        }
                    }
                }
                devices.syncLiveHardwareVolume(next.hardwareVolume);
            }
            refresh();
            return true;
        } catch (Exception | LinkageError error) {
            runtime.log("Failed to save USB exclusive config", error);
            return false;
        }
    }

    @Override public boolean requested() {
        return enabled && !closed && config.pureDecoder && pureDecoder != null;
    }

    @Override public boolean wantsHardware() { return config.hardwareVolume; }
    @Override public int deviceId(int rate) { return devices.pureDeviceId(rate); }
    @Override public VirtualSession lookup(AudioTrack track) { return sessions.get(track); }

    @Override public void fallback(String reason) {
        pureFallback = reason;
        devices.notifyStateChanged();
    }

    private void attachPure() {
        if (pureDecoder != null || !config.pureDecoder || !devices.isUsbHostAvailable()) return;
        if (Build.VERSION.SDK_INT < 31) {
            pureFailure = "需要 Android 12 或更高版本";
            return;
        }
        try {
            pureDecoder = new UsbPureDecoder(runtime, this);
            pureFailure = null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            // This optional path must never disable standard USB output.
            pureFailure = "仅支持 Apple Music 1631，或当前宿主接口不匹配";
            runtime.log("USB integer PCM experiment unavailable", error);
        }
    }

    void setVolume(UsbVolume.View origin, int index) {
        if (enabled && !closed) devices.setVolume(origin, index);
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
        enabled = value;
        if (value) {
            devices.startListening();
            attachHooks();
        } else {
            detachHooks();
            devices.resetAllStreams();
            devices.stopListening();
        }
        refresh();
        if (value && hookFailed) throw new IllegalStateException("USB 独占输出监听未能启用");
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
            attachPure();
        } catch (Exception | LinkageError error) {
            runtime.log("USB exclusive hook setup failed", error);
            detachHooks();
            hookFailed = true;
        }
    }

    private void detachHooks() {
        hookFailed = false;
        UsbPureDecoder pure = pureDecoder;
        pureDecoder = null;
        pureFailure = pureFallback = null;
        if (pure != null) {
            try { pure.close(); }
            catch (RuntimeException error) { runtime.log("USB integer PCM hook cleanup failed", error); }
        }
        try {
            hooks.close();
        } catch (RuntimeException error) {
            runtime.log("USB exclusive hook cleanup failed", error);
        }
        synchronized (lock) {
            builders.clear();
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

    private VirtualSession createEligibleSession(AudioAttributes attrs, AudioFormat format, int mode, boolean offloaded) {
        if (!enabled || closed || hookFailed || attrs == null || format == null) return null;
        if (attrs.getUsage() != AudioAttributes.USAGE_MEDIA) return null;
        if (mode != AudioTrack.MODE_STREAM || offloaded) return null;
        int rate = format.getSampleRate();
        int ch = format.getChannelCount();
        int enc = format.getEncoding();
        if (rate <= 0 || (ch != 1 && ch != 2) || UsbAudioDescriptorParser.sourceBitDepth(enc) == 0) return null;
        if (!devices.hasAuthorizedPlaybackCandidate(rate, ch, enc)) {
            UsbAudioDeviceController.DeviceSnapshot snap = devices.snapshot();
            if (snap.hasDevice && !snap.authorized) {
                devices.requestPermission(false);
                refresh();
            }
            return null;
        }
        return new VirtualSession(rate, ch, enc);
    }

    private void installCreationHooks() throws NoSuchMethodException {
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
                        VirtualSession session = createEligibleSession(attrs, format, mode, false);
                        if (session != null) pendingInitSession.set(session);
                    }

                    @Override public void after(PluginCall call) {
                        if (builderBuildDepth.get() > 0) return;
                        VirtualSession session = pendingInitSession.get();
                        pendingInitSession.remove();
                        if (session != null && call.getThrowable() == null
                                && call.getReceiver() instanceof AudioTrack) {
                            sessions.put((AudioTrack) call.getReceiver(), session);
                        }
                    }
                }));

        observeBuilderSetter("setAudioAttributes", AudioAttributes.class, AudioAttributes.class,
                (s, a) -> s.attributes = (AudioAttributes) a);
        observeBuilderSetter("setAudioFormat", AudioFormat.class, AudioFormat.class,
                (s, a) -> s.format = (AudioFormat) a);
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
                    int depth = builderBuildDepth.get();
                    builderBuildDepth.set(depth + 1);
                    Object created;
                    try {
                        created = chain.proceed();
                    } finally {
                        if (depth == 0) builderBuildDepth.remove();
                        else builderBuildDepth.set(depth);
                    }
                    if (created instanceof AudioTrack && state != null) {
                        VirtualSession session = createEligibleSession(
                                state.attributes, state.format, state.transferMode, state.offloaded);
                        if (session != null) {
                            sessions.put((AudioTrack) created, session);
                        }
                    }
                    return created;
                }));
    }

    private void installMethodInterceptors() throws NoSuchMethodException {
        PluginHooks ph = runtime.getHooks();
        int prio = PluginHooks.PRIORITY_HIGH;

        hooks.add(ph.intercept(AudioTrack.class.getDeclaredMethod("play"), prio, false, chain -> {
            VirtualSession s = activeSession(chain.getThisObject());
            if (s == null) return chain.proceed();
            UsbAudioDeviceController.ActiveStream stream;
            synchronized (s) {
                stream = ensureStreamOpen(s);
                if (stream != null) devices.play(stream);
                if (!s.fallbackToAndroid) s.playState = AudioTrack.PLAYSTATE_PLAYING;
            }
            if (stream == null && s.fallbackToAndroid) {
                ((AudioTrack) chain.getThisObject()).setVolume(s.gain);
                Object result = chain.proceed();
                s.restorePrefill((AudioTrack) chain.getThisObject());
                return result;
            }
            refresh();
            return null;
        }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class, int.class, int.class),
                prio, false, chain -> handleWriteByteBuffer(chain, false)));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class, int.class, int.class, long.class),
                prio, false, chain -> handleWriteByteBuffer(chain, true)));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("write", byte[].class, int.class, int.class),
                prio, false, this::handleWriteByteArray));
        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("write", byte[].class, int.class, int.class, int.class),
                prio, false, this::handleWriteByteArray));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("pause"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    synchronized (s) {
                        s.playState = AudioTrack.PLAYSTATE_PAUSED;
                        UsbAudioDeviceController.ActiveStream stream = s.stream;
                        if (stream != null) devices.pause(stream);
                        if (s.pure != null) devices.notifyStateChanged();
                    }
                    return null;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("flush"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    synchronized (s) {
                        UsbAudioDeviceController.ActiveStream stream = s.stream;
                        if (s.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            // A paused, flushed deck has no audio left to own the DAC.
                            s.takePrefill();
                            s.stream = null;
                            devices.releaseStream(stream);
                        } else if (stream != null) {
                            UsbNativeBridge.nativeFlush(stream.nativeHandle);
                        }
                    }
                    return null;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("stop"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    releaseSession(s, false);
                    refresh();
                    return null;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("release"),
                prio, false, chain -> {
                    Object recv = chain.getThisObject();
                    VirtualSession s = recv instanceof AudioTrack ? sessions.remove(recv) : null;
                    if (s != null) {
                        releaseSession(s, true);
                        refresh();
                    }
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
                    UsbAudioDeviceController.ActiveStream stream = s.stream;
                    if (stream == null || stream.released.get()) return 0;
                    long[] snap = new long[5];
                    UsbNativeBridge.nativeGetClockSnapshot(stream.nativeHandle, snap);
                    noteTransfer(stream, snap[0]);
                    return (int) snap[0];
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("getTimestamp", AudioTimestamp.class),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    UsbAudioDeviceController.ActiveStream stream = s.stream;
                    if (stream == null || stream.released.get()) return Boolean.FALSE;
                    Object arg = chain.getArg(0);
                    if (!(arg instanceof AudioTimestamp)) return Boolean.FALSE;
                    long[] snap = new long[5];
                    UsbNativeBridge.nativeGetClockSnapshot(stream.nativeHandle, snap);
                    if (snap[1] <= 0) return Boolean.FALSE;
                    noteTransfer(stream, snap[1]);
                    AudioTimestamp ts = (AudioTimestamp) arg;
                    ts.framePosition = snap[1];
                    ts.nanoTime = snap[2];
                    return Boolean.TRUE;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("getUnderrunCount"),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    UsbAudioDeviceController.ActiveStream stream = s.stream;
                    if (stream == null || stream.released.get()) return 0;
                    long[] snap = new long[5];
                    UsbNativeBridge.nativeGetClockSnapshot(stream.nativeHandle, snap);
                    return (int) snap[4];
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("setVolume", float.class),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    Object arg = chain.getArg(0);
                    float gain = arg instanceof Float ? (Float) arg : 1.0f;
                    if (s.pure != null && s.pure.playerGain(gain, gain)) devices.notifyStateChanged();
                    s.gain = gain;
                    UsbAudioDeviceController.ActiveStream stream = s.stream;
                    if (stream != null) UsbNativeBridge.nativeSetSoftwareGain(stream.nativeHandle, gain);
                    return AudioTrack.SUCCESS;
                }));

        hooks.add(ph.intercept(
                AudioTrack.class.getDeclaredMethod("setStereoVolume", float.class, float.class),
                prio, false, chain -> {
                    VirtualSession s = activeSession(chain.getThisObject());
                    if (s == null) return chain.proceed();
                    float left = chain.getArg(0) instanceof Float ? (Float) chain.getArg(0) : 1.0f;
                    float right = chain.getArg(1) instanceof Float ? (Float) chain.getArg(1) : 1.0f;
                    float gain = 0.5f * (left + right);
                    if (s.pure != null) {
                        // The native engine exposes only a common multiplier: never boost a muted side.
                        if (s.pure.playerGain(left, right)) devices.notifyStateChanged();
                        gain = Math.min(left, right);
                    }
                    s.gain = gain;
                    UsbAudioDeviceController.ActiveStream stream = s.stream;
                    if (stream != null) UsbNativeBridge.nativeSetSoftwareGain(stream.nativeHandle, gain);
                    return AudioTrack.SUCCESS;
                }));

        try {
            Method getLatency = AudioTrack.class.getDeclaredMethod("getLatency");
            hooks.add(ph.intercept(getLatency, prio, false, chain -> {
                VirtualSession s = activeSession(chain.getThisObject());
                if (s == null) return chain.proceed();
                UsbAudioDeviceController.ActiveStream stream = s.stream;
                if (stream == null || stream.released.get()) return 0;
                long[] snap = new long[5];
                UsbNativeBridge.nativeGetClockSnapshot(stream.nativeHandle, snap);
                return (int) Math.max(0L, (snap[3] * 1000L) / Math.max(1, s.sampleRate));
            }));
        } catch (NoSuchMethodException ignored) {}
    }

    private Object handleWriteByteBuffer(PluginChain chain, boolean withTimestamp) throws Throwable {
        if (writing.get() != null) return chain.proceed();
        VirtualSession s = activeSession(chain.getThisObject());
        if (s == null) return chain.proceed();

        Object a0 = chain.getArg(0);
        Object a1 = chain.getArg(1);
        Object a2 = chain.getArg(2);
        if (!(a0 instanceof ByteBuffer) || !(a1 instanceof Integer) || !(a2 instanceof Integer)) {
            return chain.proceed();
        }
        ByteBuffer src = (ByteBuffer) a0;
        int requested = Math.min((Integer) a1, src.remaining());
        if (requested <= 0) return 0;
        if (requested < s.frameBytes || (s.pure != null && requested % s.frameBytes != 0))
            return AudioTrack.ERROR_BAD_VALUE;
        if (s.stream == null && s.playState != AudioTrack.PLAYSTATE_PLAYING) {
            int staged = s.stageBeforePlay(src, requested);
            if (staged != -1) return staged;
        }
        boolean blocking = ((Integer) a2) == AudioTrack.WRITE_BLOCKING;

        writing.set(Boolean.TRUE);
        try {
            UsbAudioDeviceController.ActiveStream stream = ensureStreamOpen(s);
            if (stream == null) {
                if (!s.fallbackToAndroid) return s.retired ? AudioTrack.ERROR_DEAD_OBJECT : 0;
                if (s.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    AudioTrack track = (AudioTrack) chain.getThisObject();
                    track.setVolume(s.gain);
                    track.play();
                    s.restorePrefill(track);
                }
                return chain.proceed();
            }
            if (stream.released.get() || UsbNativeBridge.nativeIsDisconnected(stream.nativeHandle)) {
                devices.onStreamFailure(stream);
                return AudioTrack.ERROR_DEAD_OBJECT;
            }
            int pos = src.position();
            int written;
            if (src.isDirect()) {
                written = UsbNativeBridge.nativeWriteDirect(
                        stream.nativeHandle, src, pos, requested, s.encoding, blocking);
            } else if (src.hasArray()) {
                written = UsbNativeBridge.nativeWriteArray(
                        stream.nativeHandle, src.array(), src.arrayOffset() + pos, requested, s.encoding, blocking);
            } else {
                synchronized (s.copyLock) {
                    ByteBuffer copy = s.copyPcmBytes(src, requested);
                    written = UsbNativeBridge.nativeWriteDirect(
                            stream.nativeHandle, copy, 0, copy.remaining(), s.encoding, blocking);
                }
            }
            if (written < 0 && s.pure != null) devices.onStreamFailure(stream);
            if (written > 0) {
                src.position(Math.min(src.limit(), pos + written));
            }
            return written;
        } finally {
            writing.remove();
        }
    }

    private Object handleWriteByteArray(PluginChain chain) throws Throwable {
        if (writing.get() != null) return chain.proceed();
        VirtualSession s = activeSession(chain.getThisObject());
        if (s == null) return chain.proceed();

        Object a0 = chain.getArg(0);
        Object a1 = chain.getArg(1);
        Object a2 = chain.getArg(2);
        if (!(a0 instanceof byte[]) || !(a1 instanceof Integer) || !(a2 instanceof Integer)) {
            return chain.proceed();
        }
        byte[] arr = (byte[]) a0;
        int offset = (Integer) a1;
        int length = (Integer) a2;
        if (length == 0) return 0;
        if (offset < 0 || length < s.frameBytes || offset > arr.length - length
                || (s.pure != null && length % s.frameBytes != 0)) return AudioTrack.ERROR_BAD_VALUE;
        if (s.stream == null && s.playState != AudioTrack.PLAYSTATE_PLAYING) {
            int staged = s.stageBeforePlay(ByteBuffer.wrap(arr, offset, length), length);
            if (staged != -1) return staged;
        }

        writing.set(Boolean.TRUE);
        try {
            UsbAudioDeviceController.ActiveStream stream = ensureStreamOpen(s);
            if (stream == null) {
                if (!s.fallbackToAndroid) return s.retired ? AudioTrack.ERROR_DEAD_OBJECT : 0;
                if (s.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    AudioTrack track = (AudioTrack) chain.getThisObject();
                    track.setVolume(s.gain);
                    track.play();
                    s.restorePrefill(track);
                }
                return chain.proceed();
            }
            if (stream.released.get() || UsbNativeBridge.nativeIsDisconnected(stream.nativeHandle)) {
                devices.onStreamFailure(stream);
                return AudioTrack.ERROR_DEAD_OBJECT;
            }
            int written = UsbNativeBridge.nativeWriteArray(
                    stream.nativeHandle, arr, offset, length, s.encoding,
                    chain.getArgs().length == 3 || (Integer) chain.getArg(3) == AudioTrack.WRITE_BLOCKING);
            if (written < 0 && s.pure != null) devices.onStreamFailure(stream);
            return written;
        } finally {
            writing.remove();
        }
    }

    private VirtualSession activeSession(Object receiver) {
        if (!enabled || closed || !(receiver instanceof AudioTrack)) return null;
        VirtualSession s = sessions.get(receiver);
        if (s == null || s.fallbackToAndroid) return null;
        return s;
    }

    private void releaseSession(VirtualSession s, boolean retire) {
        synchronized (s) {
            s.retired |= retire;
            s.playState = AudioTrack.PLAYSTATE_STOPPED;
            s.takePrefill();
            UsbAudioDeviceController.ActiveStream stream = s.stream;
            s.stream = null;
            if (stream != null) {
                devices.releaseStream(stream, !retire);
            }
        }
    }

    private UsbAudioDeviceController.ActiveStream ensureStreamOpen(VirtualSession s) {
        synchronized (s) {
            if (s.retired || closed || !enabled || s.fallbackToAndroid) return null;
            if (s.stream != null) return s.stream;
            UsbAudioDeviceController.ActiveStream opened;
            try {
                opened = devices.openStream(s.sampleRate, s.channels, s.encoding, config, s.pure);
            } catch (UsbAudioDeviceController.Busy busy) {
                // Another deck still owns the DAC. Let ExoPlayer retry without
                // consuming PCM, opening Android output or closing the first deck.
                return null;
            }
            if (opened == null) {
                if (s.pure != null) {
                    // A preloaded deck may already have accepted audio. Do not replay that data
                    // to a speaker, reopen another device, or let a later write continue the tail.
                    s.retired = true;
                    s.takePrefill();
                    fallback(UsbPurePath.DISCONNECTED);
                    return null;
                }
                s.fallbackToAndroid = true;
                return null;
            }
            s.stream = opened;
            if (s.pure != null) s.pure.playerGain(s.gain, s.gain);
            UsbNativeBridge.nativeSetSoftwareGain(opened.nativeHandle, s.gain);
            ByteBuffer staged = s.takePrefill();
            if (staged != null && staged.hasRemaining()) {
                int bytes = staged.remaining();
                if (UsbNativeBridge.nativeWriteDirect(opened.nativeHandle, staged, 0, bytes, s.encoding, false) != bytes) {
                    if (s.pure != null) devices.onStreamFailure(opened);
                    else devices.releaseStream(opened);
                    return opened; // subsequent write reports ERROR_DEAD_OBJECT
                }
            }
            if (s.playState == AudioTrack.PLAYSTATE_PLAYING) devices.play(opened);
            return opened;
        }
    }

    private void noteTransfer(UsbAudioDeviceController.ActiveStream stream, long frames) {
        if (stream.pure != null && !stream.transferred && frames > 0) {
            stream.transferred = true;
            devices.notifyStateChanged();
        }
    }

    private String pureDetail(VirtualSession s, UsbAudioDeviceController.ActiveStream stream) {
        UsbPurePath route = s == null ? null : s.pure;
        if (route == null) {
            if (!config.pureDecoder) return "";
            String reason = pureFailure != null ? pureFailure : s != null ? s.pureReason : pureFallback;
            if (reason == null && !config.hardwareVolume) reason = "未开启 DAC 硬件音量直控";
            return reason == null ? "等待新建兼容音轨" : "未生效：" + reason;
        }
        if (stream == null || stream.released.get() || s.retired) return UsbPurePath.DISCONNECTED;
        UsbVolume.View volume = stream.volume;
        boolean verified = volume != null && !volume.muted && stream.hardwareVolumeActive
                && stream.systemGain == 1f && s.gain == 1f && config.hardwareVolume;
        return route.status(s.playState == AudioTrack.PLAYSTATE_PLAYING, verified,
                stream.transferred, config.pureDecoder);
    }

    private void refresh() {
        if (closed) return;
        if (!devices.isUsbHostAvailable()) {
            observers.publish(new UsbOutput.Status(false, "系统不支持 USB Host 模式"));
            return;
        }
        VirtualSession playing = findPlayingSession();
        UsbAudioDeviceController.ActiveStream stream = playing != null ? playing.stream : null;
        if (enabled && stream != null && !stream.released.get() && !UsbNativeBridge.nativeIsDisconnected(stream.nativeHandle)) {
            double[] diag = new double[2];
            UsbNativeBridge.nativeGetDiagnostics(stream.nativeHandle, diag);
            long[] clock = new long[5];
            UsbNativeBridge.nativeGetClockSnapshot(stream.nativeHandle, clock);
            String uacTag = "UAC " + stream.uacVersion + ".0";
            String fbNote = diag[0] > 0.0
                    ? String.format(java.util.Locale.ROOT, " · 异步时钟 %.1f Hz", diag[0])
                    : "";
            UsbVolume.View volume = stream.volume;
            String volNote = volume == null ? "" : volume.muted || volume.value == 0
                    ? " · 静音" : stream.hardwareVolumeActive
                    ? " · 硬件音量 " + stream.hardwareVolumeLabel
                    : " · 软件音量";
            String underrunNote = clock[4] > 0 ? " · 欠载 " + clock[4] : "";
            observers.publish(new UsbOutput.Status(true,
                    (playing.playState == AudioTrack.PLAYSTATE_PAUSED ? "独占已暂停 · " : "独占直出中 · ")
                            + stream.deviceName + " (" + uacTag + ") · "
                            + stream.sampleRate + " Hz / " + stream.targetBits + "-bit"
                            + fbNote + volNote + underrunNote, volume, pureDetail(playing, stream)));
            return;
        }

        if (playing != null && playing.pure != null && stream != null) {
            observers.publish(new UsbOutput.Status(false, UsbPurePath.DISCONNECTED, null, UsbPurePath.DISCONNECTED));
            return;
        }
        UsbAudioDeviceController.DeviceSnapshot snap = devices.snapshot();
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
        if (!UsbNativeBridge.ensureLoaded()) {
            String err = UsbNativeBridge.lastLoadError();
            observers.publish(new UsbOutput.Status(false,
                    err.isEmpty() ? "原生 USB 驱动库加载失败" : "原生 USB 驱动库加载失败：" + err));
            return;
        }
        if (!snap.authorized) {
            observers.publish(new UsbOutput.Status(true,
                    "已检测到 " + snap.productName + "（未授权），播放时或点击下方设备项申请 USB 权限"));
            return;
        }

        String failure = devices.lastOpenError;
        if (failure != null) {
            observers.publish(new UsbOutput.Status(true, failure, null, pureDetail(null, null)));
            return;
        }
        String caps = snap.maxRateHz > 0
                ? String.format(java.util.Locale.ROOT, "（UAC %d.0，最高 %d Hz / %d-bit）",
                        snap.uacVersion, snap.maxRateHz, snap.maxBits)
                : "";
        observers.publish(new UsbOutput.Status(true,
                "已就绪 · " + snap.productName + caps + "，下次播放或切歌时进入 USB 独占直出",
                null, pureDetail(null, null)));
    }

    private VirtualSession findPlayingSession() {
        synchronized (sessions) {
            for (VirtualSession s : sessions.values()) {
                if (s != null && s.stream != null && s.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    return s;
                }
            }
            for (VirtualSession s : sessions.values()) {
                if (s != null && s.stream != null) return s;
            }
            return null;
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            detachHooks();
            devices.close();
        }
        observers.close();
    }
}
