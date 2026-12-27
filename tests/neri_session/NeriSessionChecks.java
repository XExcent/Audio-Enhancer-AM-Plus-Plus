package com.excent.audioenhancer;

import android.media.AudioFormat;
import android.media.AudioTrack;
import java.nio.ByteBuffer;
import java.util.List;
import moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveNativeBridge;

public final class NeriSessionChecks {
    private static final UsbExclusiveNativeBridge JNI = UsbExclusiveNativeBridge.INSTANCE;
    private static int checks;
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    private static NeriSession ready(int format) {
        JNI.reset();
        var s = new NeriSession(176400, 2, format);
        s.handle = 1L;
        s.ready = s.started = s.playing = true;
        return s;
    }

    private static void writesAndClock() {
        var s = ready(AudioFormat.ENCODING_PCM_24BIT_PACKED);
        ByteBuffer pcm = ByteBuffer.allocateDirect(52);
        pcm.put(5, (byte) 91).position(5).limit(41);
        check(s.applySystemGain(1f, true), "known hardware path initializes");
        s.allowWrites();
        JNI.nextWrite = 12;
        check(s.write(pcm, 36, false) == 12, "return real partial write, not size requested");
        check(JNI.offset == 5 && JNI.requested == 36 && JNI.firstByte == 91 && pcm.position() == 5
                && pcm.limit() == 41 && s.acceptedFrames == 2, "exact caller offset, byte limit and accounting");
        check(s.head() == 0, "accepted frames are not presented frames");
        JNI.completed = 1;
        check(s.head() == 1, "completed frame advances playhead");
        s.playing = false;
        JNI.completed = 2;
        check(s.head() == 1 && s.write(pcm, 36, false) == 0, "pause freezes progress and writes");
        check(s.suspendWrites(), "pause closes and drains gate");
        s.resetClock(false);
        JNI.completed = 0;
        s.playing = true;
        s.allowWrites();
        check(s.head() == 0 && s.acceptedFrames == 0, "flush starts a new relative clock");
        JNI.nextWrite = 0;
        int before = JNI.writes;
        check(s.write(pcm, 36, false) == 0 && JNI.writes == before + 1,
                "nonblocking backpressure returns without a retry");
        long start = System.nanoTime();
        check(s.write(pcm, 36, true) == 0 && System.nanoTime() - start < 2_000_000_000L,
                "blocked ring returns bounded zero, never fabricates bytes");
        check(s.write(pcm, 10, false) == AudioTrack.ERROR_BAD_VALUE, "reject partial PCM frames");
        JNI.nextWrite = 3;
        check(s.write(pcm, 12, false) == AudioTrack.ERROR_DEAD_OBJECT && s.acceptedFrames == 0,
                "impossible native short write fails stream closed without accounting");
        before = JNI.writes;
        s.released.set(true);
        check(s.write(pcm, 12, false) == AudioTrack.ERROR_DEAD_OBJECT && JNI.writes == before,
                "retired handle never touched");
    }

    private static void recoveryClock() {
        var s = ready(AudioFormat.ENCODING_PCM_16BIT);
        s.acceptedFrames = 1000;
        JNI.completed = 400;
        check(s.head() == 400, "initial progress only observes completed USB frames");
        check(s.suspendWrites(), "close writes before retiring generation");
        s.playing = false;
        s.resetClock(true);
        JNI.completed = 0;
        check(s.head() == 400 && s.acceptedFrames == 400,
                "recovery keeps only old confirmed progress, not old accepted but unplayed frames");
        s.playing = true;
        s.allowWrites();
        JNI.nextWrite = 40;
        check(s.write(ByteBuffer.allocateDirect(40), 40, false) == 40 && s.acceptedFrames == 410,
                "new generation accounting starts from frozen frame total");
        JNI.completed = 8;
        check(s.head() == 408, "new generation joins confirmed old timeline");
    }

    private static void orderedPrefill() {
        var s = ready(AudioFormat.ENCODING_PCM_16BIT);
        check(s.applySystemGain(.25f, false), "prefill gain initialized");
        ByteBuffer pcm = ByteBuffer.allocateDirect(20);
        pcm.put(3, (byte) 41).position(3).limit(15);
        JNI.nextWrite = 8;
        check(s.write(pcm, 12, false) == 0 && JNI.writes == 0,
                "new audio cannot overtake prefill across closed gate");
        check(s.prime(pcm) == 8 && s.acceptedFrames == 2 && pcm.position() == 3
                && JNI.offset == 3 && JNI.firstByte == 41 && JNI.lastGain == .25f,
                "stage writes the actual prefilled bytes at safe gain and reports only consumed frames");
        s.allowWrites();
        int before = JNI.writes;
        check(s.prime(pcm) < 0 && JNI.writes == before, "cannot duplicate prefill after opening");
    }

    private static void gainBeforeFirstFrame() {
        var initial = ready(AudioFormat.ENCODING_PCM_16BIT);
        initial.ready = false;
        check(initial.applyStartupMute() && !initial.processed && !initial.perfect
                        && JNI.lastGain == 0f && JNI.writes == 0,
                "zero guard before any accepted PCM does not falsely label processed data");
        check(initial.applySystemGain(1f, true) && initial.perfect && !initial.processed,
                "verified integer unity after temporary guard may remain bit-perfect");
        initial.ready = true;
        initial.allowWrites();
        JNI.nextWrite = 4;
        check(initial.write(ByteBuffer.allocateDirect(4), 4, false) == 4 && JNI.lastGain == 1f,
                "first actual integer PCM follows final confirmed unity, not startup mute");
        check(initial.applySystemGain(0f, false) && initial.processed,
                "mute with live PCM may affect data and must record processed state");
        JNI.nextWrite = 4;
        check(initial.write(ByteBuffer.allocateDirect(4), 4, false) == 4 && JNI.lastGain == 0f,
                "actual delivered zero gain remains processing");
        initial.ready = false;
        initial.gate.close();
        check(initial.applyStartupMute() && initial.processed, "temporary guard never erases already processed PCM history");
        var s = ready(AudioFormat.ENCODING_PCM_16BIT);
        check(s.applySystemGain(.25f, false)
                && JNI.calls.equals(List.of("mute:true", "exact:false", "gain:0.25", "mute:false")),
                "verify mute guard, disable unity forcing, set safe volume, then unmute");
        s.allowWrites();
        JNI.nextWrite = 4;
        check(s.write(ByteBuffer.allocateDirect(4), 4, false) == 4 && JNI.lastGain == .25f,
                "first write has confirmed software attenuation");
        JNI.calls.clear();
        check(!s.playerGain(Float.NaN), "attenuated path mutes without redundant UI updates");
        check(JNI.calls.equals(List.of("mute:true", "exact:false", "gain:0.0", "mute:false")),
                "nonfinite gain fails silent; never unmute");
        check(s.write(ByteBuffer.allocateDirect(4), 4, false) == 4 && JNI.lastGain == 0f,
                "writes respect mute");
        JNI.failMute = true;
        check(!s.applySystemGain(1f, true) && s.failed && !s.gate.isOpen(),
                "failed volume update fails closed");
        check(s.write(ByteBuffer.allocateDirect(4), 4, false) == AudioTrack.ERROR_DEAD_OBJECT,
                "cannot play after failed volume transition");
        s = ready(AudioFormat.ENCODING_PCM_FLOAT);
        check(s.applySystemGain(1f, true) && !s.perfect && JNI.calls.contains("exact:false"),
                "float path never falsely confirms bit-perfect");
    }

    private static void liveGain() {
        var exact = ready(AudioFormat.ENCODING_PCM_16BIT);
        check(exact.applySystemGain(1f, true) && !exact.playerGain(1f), "no change to exact gain");
        check(exact.playerGain(.75f) && exact.processed, "first attenuation publishes fidelity change");
        JNI.calls.clear();
        check(!exact.playerGain(.5f) && JNI.calls.equals(List.of("gain:0.5")),
                "fade updates still reach native gain without UI or USB queries");
        var s = ready(AudioFormat.ENCODING_PCM_FLOAT);
        check(s.applySystemGain(1f, true), "start guarded at verified hardware gain");
        JNI.calls.clear();
        check(s.applySystemGain(1f, true) && JNI.calls.isEmpty(),
                "hardware-only adjustment does not pump focus mute into PCM");
        check(s.applySystemGain(.25f, true) && JNI.calls.equals(List.of("gain:0.25")),
                "hardware floor compensation changes digital target without a focus glitch");
        JNI.calls.clear();
        check(s.applySystemGain(.16f, false) && JNI.calls.equals(List.of("gain:0.16")),
                "ordinary attenuated Float update uses one native ramp retarget");
        JNI.calls.clear();
        check(s.applySystemGain(0f, false) && JNI.calls.equals(
                List.of("mute:true", "exact:false", "gain:0.0", "mute:false")), "immediate mute still guarded");
        JNI.calls.clear();
        check(s.applySystemGain(.25f, false) && JNI.calls.equals(
                List.of("mute:true", "exact:false", "gain:0.25", "mute:false")), "unmute still guarded");
        JNI.calls.clear();
        s.allowWrites();
        JNI.failVolume = true;
        check(!s.applySystemGain(.5f, false) && s.failed && !s.gate.isOpen()
                        && JNI.calls.equals(List.of("gain:0.5", "mute:true")),
                "failed live digital change requests immediate mute and closes write gate");
        s = ready(AudioFormat.ENCODING_PCM_16BIT);
        check(s.applySystemGain(1f, true), "integer hardware start");
        JNI.calls.clear();
        check(s.applySystemGain(.25f, true) && !s.perfect && s.processed
                        && JNI.calls.equals(List.of("mute:true", "exact:false", "gain:0.25", "mute:false")),
                "leaving exact integer mode at floor retains mute guard");
        JNI.calls.clear();
        check(s.applySystemGain(1f, true) && s.perfect && s.processed
                        && JNI.calls.equals(List.of("mute:true", "exact:true", "gain:1.0", "mute:false")),
                "return to hardware never erases prior digital processing");
    }

    private static void trackClock() {
        var old = ready(AudioFormat.ENCODING_PCM_16BIT);
        old.acceptedFrames = 176400 * 4;
        JNI.queued = 176400;
        JNI.completed = 176400 * 3;
        check(old.positionUs() == 3000000L, "queued samples do not subtract additional latency");
        var next = new NeriSession(176400, 2, AudioFormat.ENCODING_PCM_16BIT);
        check(old.compatibleWith(next) && next.positionUs() == 0, "same format starts at zero before open");
        check(!old.compatibleWith(new NeriSession(44100, 2, AudioFormat.ENCODING_PCM_16BIT))
                && !old.compatibleWith(new NeriSession(176400, 2, AudioFormat.ENCODING_PCM_FLOAT))
                && !old.compatibleWith(new NeriSession(176400, 1, AudioFormat.ENCODING_PCM_16BIT)),
                "rate, encoding and channel changes require fresh negotiation");
        next.playing = next.ready = next.started = true;
        next.handle = 1;
        JNI.completed = 0;
        next.acceptedFrames = 44100;
        check(next.positionUs() == 0, "priming queue never advances the clock");
        JNI.completed = 1764;
        check(next.positionUs() == 10000, "track clock follows new completions only");
        next.playing = false;
        JNI.completed = 3528;
        check(next.positionUs() == 10000, "pause freezes USB clock");
    }

    public static void main(String[] args) {
        trackClock();
        writesAndClock();
        gainBeforeFirstFrame();
        liveGain();
        recoveryClock();
        orderedPrefill();
        System.out.println(checks + " NeriPlayer render seam checks passed");
    }
}
