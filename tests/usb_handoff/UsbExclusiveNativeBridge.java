package moe.ouom.neriplayer.core.player.usb.transport;

import android.hardware.usb.UsbDeviceConnection;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/** Test-only JNI stand-in loaded in a separate JVM. Only one handle may own the DAC. */
public final class UsbExclusiveNativeBridge {
    public static final UsbExclusiveNativeBridge INSTANCE = new UsbExclusiveNativeBridge();
    public final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
    public volatile long handle, completed, queued;
    public volatile int drains;
    public volatile long confirmedTail;
    public volatile boolean holdDrain, amplifiedDrain;
    public boolean drainPlayerPcm(long h) {
        check(h);
        drains++;
        if (!holdDrain) confirmTail();
        return true;
    }
    public void confirmTail() {
        confirmedTail += queued;
        completed += queued;
        queued = 0;
    }
    public volatile int opens, closes, flushes, pauses, rate, writes, maxRequest;
    public volatile int limitFrames = Integer.MAX_VALUE;
    public volatile boolean stall, rejectFormat, loaded = true;
    public volatile float level;
    public volatile long underrunBytes;
    public volatile int bufferMs, plays;
    public volatile boolean dropOnPause;
    private int bits, slot, frameBytes;

    public boolean ensureLoaded() { return loaded; }
    public String lastOpenError() { return "sample_rate_negotiation_failed:uac2_sample_rate_unsupported_by_range"; }
    public long open(UsbDeviceConnection connection, int hz, int channels, int depth, int subslot) {
        if (handle != 0) throw new AssertionError("concurrent DAC owners");
        if (rejectFormat) return 0;
        rate = hz;
        bits = depth;
        slot = subslot;
        frameBytes = hz == 44100 ? 4 : 8;
        level = -1;
        clear();
        return handle = ++opens;
    }
    private void check(long h) {
        if (h == 0 || h != handle) throw new AssertionError("stale handle " + h);
    }
    private void clear() {
        completed = queued = writes = maxRequest = 0;
        underrunBytes = 0;
        pcm.reset();
    }
    public String runtimeReport(long h) {
        check(h);
        return "reportVersion=2 feedbackMode=Disabled feedbackState=Disabled "
                + "recommendedAction=None actionOwner=None nativeStreamGeneration=2 candidateId=2 recoveryEpoch=0 actionGeneration=2 actionId=0 "
                + "transportRunning=true feedbackReady=true realPcmReleased=true canAcceptPcm=true "
                + "playbackReady=true feedbackReusable=true terminalFailure=false actionLatched=false "
                + "transportFailed=false deviceOnline=true running=true playerUnderrunBytes=" + underrunBytes + " "
                + "uacVersion=2.0 rateControl=active_alt_get_cur_verified pcmLevel=" + queued * 2 * slot + "/" + rate * 2L * slot * bufferMs / 1000
                + " sampleRate=" + rate + " negotiatedRate=" + rate + " channels=2 bits=" + bits + " subslotBytes=" + slot;
    }
    public boolean hasHardwareVolume(long h) { check(h); return false; }
    public boolean setPlayerFocusMuted(long h, boolean muted) { check(h); return true; }
    public boolean setPlayerBitPerfect(long h, boolean exact) { check(h); return true; }
    public boolean setPlayerVolume(long h, float value) {
        check(h);
        if (holdDrain && value > level) amplifiedDrain = true;
        level = value;
        return true;
    }
    public boolean configurePlayerBufferDuration(long h, int ms) { check(h); bufferMs = ms; return true; }
    public Long playerPcmFreeBytes(long h) {
        check(h);
        return (rate * (long) bufferMs / 1000 - queued) * 2 * slot;
    }
    public boolean configurePlayerTransferWindow(long h, int ms) { check(h); return true; }
    public boolean preparePlayerPcm(long h, int hz, int channels, int encoding) { check(h); return true; }
    public boolean playPlayerPcm(long h) { check(h); plays++; return true; }
    public boolean pausePlayerPcm(long h) { check(h); pauses++; if (dropOnPause) queued = 0; return true; }
    public boolean flushPlayerPcm(long h) { check(h); flushes++; clear(); return true; }
    public long completedAudioFrames(long h) { check(h); return completed; }
    public long queuedPlayerFrames(long h) { check(h); return queued; }
    public int writePlayerPcm(long h, ByteBuffer data, int offset, int size, float gain) {
        check(h);
        if (!data.isDirect() || size % frameBytes != 0 || !(level >= 0 && level <= 1))
            throw new AssertionError("unaligned write or unset gain");
        maxRequest = Math.max(maxRequest, size / frameBytes);
        writes++;
        if (stall && writes > 1) return 0;
        int bytes = Math.min(size / frameBytes, limitFrames) * frameBytes;
        for (int i = 0; i < bytes; i++) pcm.write(data.get(offset + i));
        queued += bytes / frameBytes;
        return bytes;
    }
    public void markDeviceDetached(long h) { check(h); }
    public void close(long h) { check(h); closes++; handle = 0; }
}
