package com.excent.audioenhancer;

import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import dev.amenhancer.plugin.api.PluginChain;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHooks;

import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Apple Music 1631 only. No PCM/decoder hook. We let the renderer configure its stock sink first.
 * The alternative is committed only after building a truthful 6-byte/frame Android track, before
 * initialize() sets up processors and clocks. Stock configuration stays available for every retry.
 */
final class UsbPureDecoder implements AutoCloseable {
    interface Target {
        boolean requested();
        boolean wantsHardware();
        int deviceId(int rate);
        UsbExclusiveOutput.VirtualSession lookup(AudioTrack track);
        void fallback(String reason);
    }

    private static final String EXO = "com.google.android.exoplayer2.";
    private static final String AUDIO = EXO + "audio.";
    private static final String INCOMPATIBLE = "原生音频处理链不匹配";
    private static final String SYSTEM = "系统无法创建匹配的 24 位音轨，沿用原生处理";
    private static final class Request {
        final WeakReference<Object> owner;
        final int rate, id;
        final String reason;
        Request(Object sink, int rate, int id, String reason) {
            owner = new WeakReference<>(sink);
            this.rate = rate;
            this.id = id;
            this.reason = reason;
        }
    }

    private final HookGroup hooks = new HookGroup();
    private final Target target;
    // Both 1631 configuration types use Object identity. Values never retain the key or a live sink.
    private final Map<Object, Request> requests = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, Object> originals = Collections.synchronizedMap(new WeakHashMap<>());
    private final Field output, soundCheck, channels, sampleRate, decodedBits, sourceBits, mime, delay, padding, active, pending,
            gain, tunneling, inputPcm, inputFrame, inputRate, outFrame, outRate, mask, encoding, processors;
    private final Object emptyChain;
    private final Method build;
    private final Constructor<?> configure;
    private final Class<?> floatProcessor;
    private volatile boolean ready;

    private static Field field(Class<?> type, String name, Class<?> expected) throws ReflectiveOperationException {
        Field f = type.getDeclaredField(name);
        if (f.getType() != expected) throw new NoSuchFieldException(name);
        f.setAccessible(true);
        return f;
    }

    static boolean supported(String pkg, long version, int sdk) {
        return sdk >= 31 && version == 1631L && "com.apple.android.music".equals(pkg);
    }

    UsbPureDecoder(PluginContext runtime, Target target) throws ReflectiveOperationException {
        this.target = target;
        if (!supported(runtime.getHostPackageName(), runtime.getHostVersionCode(), Build.VERSION.SDK_INT))
            throw new NoSuchMethodException("Unsupported host");
        ClassLoader cl = runtime.getHostClassLoader();
        Class<?> renderer = Class.forName("com.apple.android.music.playback.renderer.SVAudioRendererV2", false, cl);
        Class<?> sink = Class.forName(AUDIO + "DefaultAudioSink", false, cl);
        Class<?> cfg = Class.forName(AUDIO + "DefaultAudioSink$Configuration", false, cl);
        Class<?> attr = Class.forName(AUDIO + "AudioAttributes", false, cl);
        Class<?> format = Class.forName(EXO + "Format", false, cl);
        Class<?> tracker = Class.forName(AUDIO + "AudioTrackPositionTracker", false, cl);
        floatProcessor = Class.forName(AUDIO + "FloatResamplingAudioProcessor", false, cl);
        emptyChain = Array.newInstance(Class.forName(AUDIO + "AudioProcessor", false, cl), 0);
        output = field(renderer, "audioSink", Class.forName(AUDIO + "AudioSink", false, cl));
        soundCheck = field(renderer, "isSoundCheckEnabled", boolean.class);
        channels = field(renderer, "decoderOutputNumOfChannels", int.class);
        sampleRate = field(renderer, "decoderOutputSampleRate", int.class);
        decodedBits = field(renderer, "decoderOutputBitsPerChannel", int.class);
        sourceBits = field(format, "bitDepth", int.class);
        mime = field(format, "sampleMimeType", String.class);
        delay = field(format, "encoderDelay", int.class);
        padding = field(format, "encoderPadding", int.class);
        active = field(sink, "configuration", cfg);
        pending = field(sink, "pendingConfiguration", cfg);
        gain = field(sink, "volume", float.class);
        tunneling = field(sink, "tunneling", boolean.class);
        inputPcm = field(cfg, "isInputPcm", boolean.class);
        inputFrame = field(cfg, "inputPcmFrameSize", int.class);
        inputRate = field(cfg, "inputSampleRate", int.class);
        outFrame = field(cfg, "outputPcmFrameSize", int.class);
        outRate = field(cfg, "outputSampleRate", int.class);
        mask = field(cfg, "outputChannelConfig", int.class);
        encoding = field(cfg, "outputEncoding", int.class);
        processors = field(cfg, "availableAudioProcessors", emptyChain.getClass());
        configure = cfg.getDeclaredConstructor(boolean.class, int.class, int.class, int.class, int.class,
                int.class, int.class, int.class, boolean.class, boolean.class, emptyChain.getClass());
        configure.setAccessible(true);
        build = cfg.getDeclaredMethod("buildAudioTrack", boolean.class, attr, int.class);
        if (build.getReturnType() != AudioTrack.class) throw new NoSuchMethodException("buildAudioTrack");
        build.setAccessible(true);
        Method render = renderer.getDeclaredMethod("initializeAudioSink", format);
        Method init = sink.getDeclaredMethod("initialize", long.class);
        Method reuse = cfg.getDeclaredMethod("canReuseAudioTrack", cfg);
        Method clock = tracker.getDeclaredMethod("setAudioTrack", AudioTrack.class, int.class, int.class, int.class);
        if (render.getReturnType() != void.class || init.getReturnType() != void.class
                || reuse.getReturnType() != boolean.class || clock.getReturnType() != void.class)
            throw new NoSuchMethodException("unexpected audio contract");
        PluginHooks ph = runtime.getHooks();
        int high = PluginHooks.PRIORITY_HIGH;
        try {
            // Best-effort deoptimize only the callers that may have inlined these private methods.
            ph.deoptimize(init);
            ph.deoptimize(sink.getDeclaredMethod("handleBuffer", java.nio.ByteBuffer.class, long.class));
            ph.deoptimize(renderer.getDeclaredMethod("render", long.class, long.class));
            hooks.add(ph.intercept(clock, high, false, this::clock));
            hooks.add(ph.intercept(build, high, false, this::buildTrack));
            hooks.add(ph.intercept(init, high, false, this::prepare));
            hooks.add(ph.intercept(reuse, high, false, chain -> {
                Request r = ready ? requests.get(chain.getThisObject()) : null;
                // A stock float track must never be relabelled as packed PCM.
                return r != null && r.reason == null && target.requested() ? Boolean.FALSE : chain.proceed();
            }));
            hooks.add(ph.intercept(render, high, false, this::renderer));
            ready = true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            close();
            throw error;
        }
    }

    private Object renderer(PluginChain chain) throws Throwable {
        if (!ready || !target.requested()) return chain.proceed();
        Object renderer = chain.getThisObject();
        Object sink, before, next;
        try {
            sink = output.get(renderer);
            before = active.get(sink);
            next = pending.get(sink);
        } catch (ReflectiveOperationException | RuntimeException error) {
            target.fallback(INCOMPATIBLE);
            return chain.proceed();
        }
        Object result = chain.proceed();
        try {
            Object current = active.get(sink), future = pending.get(sink);
            Object cfg = future != null && future != next ? future : current != before ? current : null;
            if (cfg != null && ready && target.requested() && output.get(renderer) == sink) {
                Object format = chain.getArg(0);
                int rate = sampleRate.getInt(renderer);
                String reason = UsbPurePath.checkSource((String) mime.get(format), channels.getInt(renderer),
                        rate, inputFrame.getInt(cfg), delay.getInt(format), padding.getInt(format),
                        soundCheck.getBoolean(renderer), gain.getFloat(sink));
                int nominalBits = sourceBits.getInt(format);
                if (decodedBits.getInt(renderer) != 24 || (nominalBits > 0 && nominalBits != 24))
                    reason = UsbPurePath.UNSUPPORTED;
                Object[] stock = (Object[]) processors.get(cfg);
                if (reason == null && (!inputPcm.getBoolean(cfg) || inputRate.getInt(cfg) != rate
                        || outRate.getInt(cfg) != rate || outFrame.getInt(cfg) != 8
                        || encoding.getInt(cfg) != AudioFormat.ENCODING_PCM_FLOAT
                        || mask.getInt(cfg) != AudioFormat.CHANNEL_OUT_STEREO
                        || stock.length != 1 || stock[0].getClass() != floatProcessor
                        || tunneling.getBoolean(sink))) reason = INCOMPATIBLE;
                if (reason == null && !target.wantsHardware()) reason = "未开启 DAC 硬件音量直控";
                int id = reason == null ? target.deviceId(rate) : -1;
                if (reason == null && id < 0) reason = UsbPurePath.NO_DAC;
                requests.put(cfg, new Request(sink, rate, id, reason));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            target.fallback(INCOMPATIBLE);
        }
        return result;
    }

    private Object prepare(PluginChain chain) throws Throwable {
        // On seek/reinitialization restore the original first; a lost DAC can use stock processing
        // again before any next buffer has been accepted. Never splice two clocks into one track.
        if (ready) {
            Object sink = chain.getThisObject();
            try {
                Object original = originals.get(active.get(sink));
                if (original != null) active.set(sink, original);
            } catch (ReflectiveOperationException | RuntimeException error) {
                target.fallback(INCOMPATIBLE);
            }
        }
        return chain.proceed();
    }

    private Object buildTrack(PluginChain chain) throws Throwable {
        Object stock = chain.getThisObject();
        Request r = ready && target.requested() ? requests.get(stock) : null;
        if (r == null) return chain.proceed(); // includes the trial's own nested build
        Object sink = r.owner.get();
        String reason = r.reason;
        if (reason == null && sink != null) {
            try {
                if (active.get(sink) != stock || !Boolean.FALSE.equals(chain.getArg(0))
                        || tunneling.getBoolean(sink)) reason = INCOMPATIBLE;
                else if (gain.getFloat(sink) != 1f || !target.wantsHardware()) reason = UsbPurePath.SOFTWARE;
                else if (target.deviceId(r.rate) != r.id) reason = UsbPurePath.NO_DAC;
                else {
                    AudioTrack candidate = tryTrack(sink, stock, r, chain.getArgs());
                    if (candidate != null) return candidate;
                    reason = SYSTEM;
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                reason = SYSTEM;
            }
        }
        Object result = chain.proceed();
        UsbExclusiveOutput.VirtualSession s = result instanceof AudioTrack ? target.lookup((AudioTrack) result) : null;
        if (s != null) s.pureReason = reason;
        else if (reason != null) target.fallback(reason);
        return result;
    }

    private AudioTrack tryTrack(Object sink, Object stock, Request r, Object[] args)
            throws ReflectiveOperationException {
        int bytes = AudioTrack.getMinBufferSize(r.rate, AudioFormat.CHANNEL_OUT_STEREO, UsbPurePath.ANDROID_PACKED);
        if (bytes <= 0 || bytes > r.rate * UsbPurePath.FRAME) return null;
        int frames = Math.max((bytes + 5) / 6, r.rate / 4);
        Object replacement = configure.newInstance(true, 6, r.rate, 6, r.rate,
                AudioFormat.CHANNEL_OUT_STEREO, UsbPurePath.ANDROID_PACKED, frames * 6,
                false, false, emptyChain);
        AudioTrack candidate = (AudioTrack) build.invoke(replacement, args);
        if (candidate == null) return null;
        boolean committed = false;
        try {
            UsbExclusiveOutput.VirtualSession s = target.lookup(candidate);
            if (s == null || s.retired || s.stream != null || s.fallbackToAndroid
                    || s.encoding != UsbPurePath.ANDROID_PACKED || s.sampleRate != r.rate
                    || s.frameBytes != 6 || s.channels != 2
                    || candidate.getState() != AudioTrack.STATE_INITIALIZED
                    || candidate.getAudioFormat() != UsbPurePath.ANDROID_PACKED
                    || candidate.getChannelCount() != 2 || candidate.getSampleRate() != r.rate
                    || !ready || !target.requested() || !target.wantsHardware()
                    || active.get(sink) != stock || gain.getFloat(sink) != 1f) return null;
            originals.put(replacement, stock);
            s.pure = new UsbPurePath(r.rate, r.id);
            active.set(sink, replacement); // final commit, before initialize() reads config again
            committed = true;
            return candidate;
        } finally {
            if (!committed) candidate.release();
        }
    }

    private Object clock(PluginChain chain) throws Throwable {
        Object track = chain.getArg(0);
        UsbExclusiveOutput.VirtualSession s = ready && track instanceof AudioTrack ? target.lookup((AudioTrack) track) : null;
        if (s == null || s.pure == null || !Integer.valueOf(UsbPurePath.ANDROID_PACKED).equals(chain.getArg(1))
                || !Integer.valueOf(UsbPurePath.FRAME).equals(chain.getArg(2))) return chain.proceed();
        Object[] args = chain.getArgs();
        // This Exo fork recognizes private 0x20000000 as linear PCM, not Android 21. The real
        // AudioTrack, UAC write and sink frame accounting all continue to describe packed 24.
        args[1] = UsbPurePath.EXO_PACKED;
        return chain.proceed(args);
    }

    @Override public void close() {
        ready = false;
        requests.clear();
        originals.clear();
        hooks.close();
    }
}
