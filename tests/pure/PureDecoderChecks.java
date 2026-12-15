package com.excent.audioenhancer;

import android.media.AudioTrack;
import com.apple.android.music.playback.renderer.SVAudioRendererV2;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.audio.DefaultAudioSink;
import com.google.android.exoplayer2.audio.DefaultAudioSink.Configuration;
import com.excent.audioenhancer.UsbAudioDescriptorParser.FeatureUnitInfo;
import com.excent.audioenhancer.UsbAudioDescriptorParser.StreamingAltSetting;
import com.excent.audioenhancer.UsbExclusiveOutput.VirtualSession;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;
import java.util.*;

/** Calls the production interceptors with independent synthetic host/session doubles. */
public final class PureDecoderChecks implements UsbPureDecoder.Target {
    static int checks;
    static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
    }

    boolean on = true, hw = true, attach = true;
    int device = 17;
    final Map<AudioTrack, VirtualSession> sessions = new IdentityHashMap<>();
    final Map<String, PluginInterceptor> hooks = new HashMap<>();
    final DefaultAudioSink sink = new DefaultAudioSink();
    final SVAudioRendererV2 renderer = new SVAudioRendererV2();
    final Format format = new Format();

    @Override public boolean requested() { return on; }
    @Override public boolean wantsHardware() { return hw; }
    @Override public int deviceId(int rate) { return device; }
    @Override public VirtualSession lookup(AudioTrack track) { return sessions.get(track); }
    @Override public void fallback(String reason) {}

    private <T> T proxy(Class<T> type, InvocationHandler body) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, body));
    }

    private PluginContext host() {
        renderer.audioSink = sink;
        PluginHooks api = proxy(PluginHooks.class, (p,m,a) -> switch (m.getName()) {
            case "deoptimize" -> true;
            case "intercept" -> {
                String name = ((Method) a[0]).getName();
                hooks.put(name, (PluginInterceptor) a[3]);
                yield (PluginRegistration) () -> hooks.remove(name);
            }
            default -> throw new AssertionError(m);
        });
        return proxy(PluginContext.class, (p,m,a) -> switch (m.getName()) {
            case "getHostClassLoader" -> getClass().getClassLoader();
            case "getHostPackageName" -> "com.apple.android.music";
            case "getHostVersionCode" -> 1631L;
            case "getHooks" -> api;
            default -> throw new AssertionError(m);
        });
    }

    interface Body { Object run(Object[] args) throws Throwable; }
    Object call(String name, Object owner, Body body, Object... args) throws Throwable {
        return hooks.get(name).intercept(new PluginChain() {
            boolean done;
            public Executable getExecutable() { throw new AssertionError(); }
            public Object getThisObject() { return owner; }
            public Object getArg(int i) { return args[i]; }
            public Object[] getArgs() { return args.clone(); }
            public Object proceed() throws Throwable { return proceed(args); }
            public Object proceed(Object[] a) throws Throwable {
                if (done) throw new AssertionError("duplicate proceed " + name);
                done = true;
                return body.run(a);
            }
        });
    }

    Configuration configure(boolean pending) throws Throwable {
        Configuration original = Configuration.stock();
        call("initializeAudioSink", renderer, args -> {
            if (pending) sink.pendingConfiguration = original;
            else sink.configuration = original;
            return null;
        }, format);
        return original;
    }

    AudioTrack build(Configuration original) throws Throwable {
        DefaultAudioSink.register = track -> {
            if (attach) sessions.put(track, new VirtualSession(96000, 2, track.getAudioFormat()));
        };
        return (AudioTrack) call("buildAudioTrack", original,
                args -> original.buildAudioTrack(false, null, 73), false, null, 73);
    }

    int clock(AudioTrack track) throws Throwable {
        return (int) call("setAudioTrack", new Object(), args -> args[1], track, 21, 6, 144000);
    }

    void stock(String reason) throws Throwable {
        Configuration original = configure(false);
        AudioTrack result = build(original);
        check(sink.configuration == original && result.getAudioFormat() == 4 && lookup(result).pure == null, reason);
    }

    void profile() throws Throwable {
        check(!UsbPureDecoder.supported("com.apple.android.music", 1629L, 31)
                && !UsbPureDecoder.supported("example", 1631L, 31)
                && !UsbPureDecoder.supported("com.apple.android.music", 1631L, 30), "host gate");
        try (UsbPureDecoder adapter = new UsbPureDecoder(host(), this)) {
            check(hooks.size() == 5, "optional hooks");
            on = false;
            stock("default off");
            on = true;
            hw = false;
            stock("hardware volume disabled");
            hw = true;
            device = -1;
            stock("unauthorized or narrow DAC");
            device = 17;
            format.encoderDelay = 33;
            stock("delay preserved");
            format.encoderDelay = 0;
            format.encoderPadding = 32;
            stock("padding preserved");
            format.encoderPadding = 0;
            renderer.isSoundCheckEnabled = true;
            stock("sound check");
            renderer.isSoundCheckEnabled = false;
            renderer.decoderOutputNumOfChannels = 1;
            stock("mono");
            renderer.decoderOutputNumOfChannels = 2;
            format.sampleMimeType = "audio/mp4a-latm";
            stock("AAC");
            format.sampleMimeType = "audio/alac";
            format.bitDepth = 16;
            stock("source width");
            format.bitDepth = 24;
            renderer.decoderOutputBitsPerChannel = 32;
            stock("decoder width");
            renderer.decoderOutputBitsPerChannel = 24;
            sink.volume = 0;
            stock("muted player");
            sink.volume = 1;
            sink.tunneling = true;
            stock("tunneling");
            sink.tunneling = false;
            AudioTrack.min = -2;
            stock("unsupported min buffer");
            AudioTrack.min = 6001;
            DefaultAudioSink.fail24 = true;
            stock("constructor failure");
            DefaultAudioSink.fail24 = false;
            attach = false;
            Configuration missing = configure(false);
            int released = AudioTrack.released;
            check(build(missing).getAudioFormat() == 4 && sink.configuration == missing
                    && AudioTrack.released == released + 1, "unbound trial released; restore original before first write");
            attach = true;
            AudioTrack.mismatch = true;
            Configuration mismatch = configure(false);
            build(mismatch);
            check(sink.configuration == mismatch && AudioTrack.released == released + 2, "format mismatch released");
            AudioTrack.mismatch = false;
            Configuration stale = configure(false);
            device++;
            check(build(stale).getAudioFormat() == 4 && sink.configuration == stale, "DAC changed before build");
            Configuration pending = configure(true);
            check(sink.configuration == stale, "new request cannot replace live configuration early");
            check(Boolean.FALSE.equals(call("canReuseAudioTrack", pending, args -> true, stale)), "no float reuse");
            sink.configuration = pending;
            sink.pendingConfiguration = null;
            AudioTrack track = build(pending);
            Configuration trial = sink.configuration;
            check(trial != pending && !trial.processingEnabled && !trial.canApplyPlaybackParameters
                    && trial.outputEncoding == 21 && trial.inputPcmFrameSize == 6 && trial.outputPcmFrameSize == 6
                    && trial.bufferSize % 6 == 0 && trial.outputSampleRate == 96000, "truthful PCM geometry");
            check(lookup(track).pure != null && lookup(track).pure.rate == 96000, "per-session commitment");
            check(clock(track) == 0x20000000 && clock(new AudioTrack(96000, 21)) == 21, "tracker scoped to exact track");
            on = false;
            check(clock(track) == 0x20000000 && sink.configuration == trial, "off does not interrupt current track");
            call("initialize", sink, args -> {
                check(sink.configuration == pending, "restore complete stock config before seek rebuild");
                check(build(pending).getAudioFormat() == 4, "disabled on next build");
                return null;
            }, 0L);
            on = true;
            Configuration unknown = Configuration.stock();
            check(build(unknown).getAudioFormat() == 4, "unrelated sink untouched");
        }
        check(hooks.isEmpty(), "all registrations closed");
    }

    static StreamingAltSetting alt(int slot, int bits, FeatureUnitInfo unit) {
        return new StreamingAltSetting(1, 1, 2, 1, 2, slot, bits, 1, 1024, 1, 1, 0, 0,
                false, List.of(96000), null, unit);
    }

    static void gates() throws Exception {
        UsbExclusiveConfig legacy = UsbExclusiveConfig.decode("hardwareVolume=true\n".getBytes());
        check(!legacy.pureDecoder && !UsbExclusiveConfig.defaults().pureDecoder, "legacy and defaults opt out");
        UsbExclusiveConfig trial = legacy.withPureDecoder(true).withHardwareVolume(false).withBufferDurationMs(150);
        check(trial.pureDecoder && !trial.hardwareVolume && trial.bufferDurationMs == 150
                && trial.equals(UsbExclusiveConfig.decode(trial.encode()))
                && !trial.equals(trial.withPureDecoder(false)), "settings persistence and copies");
        FeatureUnitInfo volume = new FeatureUnitInfo(1, 1, 2, false, true, false);
        check(!UsbPurePath.suitable(alt(4,16,volume)) && !UsbPurePath.suitable(alt(4,0,volume))
                && !UsbPurePath.suitable(alt(2,24,volume)) && !UsbPurePath.suitable(alt(3,24,null)),
                "reject narrow/unknown/no-hardware endpoint");
        check(UsbPurePath.suitable(alt(3,24,volume)) && UsbPurePath.suitable(alt(4,24,volume))
                && UsbPurePath.suitable(alt(4,32,volume)), "known non-narrowing endpoints");
        UsbPurePath path = new UsbPurePath(96000, 17);
        check(path.matches(17,96000,2,24,21) && !path.matches(18,96000,2,24,21)
                && !path.matches(17,48000,2,24,21) && !path.matches(17,96000,2,16,21), "recheck at open");
        check(!path.status(true,true,false,true).contains("直出中")
                && !path.status(false,true,true,true).contains("直出中")
                && !path.status(true,false,true,true).contains("直出中"), "no false active status");
        check(path.status(true,true,true,true).contains("直出中"), "active after gain proof and first completion");
        check(path.playerGain(0f,1f) && !path.playerGain(1f,1f)
                && !path.status(true,true,true,true).contains("直出中"), "sticky mute / no relabel");
        check(new UsbPurePath(48000, 1).hardware(true,.99f), "residual attenuation");
        check(new UsbPurePath(48000, 1).hardware(false,1f), "software full scale is not hardware");
        check(new UsbPurePath(48000, 1).playerGain(Float.NaN,1f), "unknown gain");
    }

    public static void main(String[] args) throws Throwable {
        gates();
        new PureDecoderChecks().profile();
        System.out.println(checks + " pure integer PCM checks passed (synthetic host, no device)");
    }
}
