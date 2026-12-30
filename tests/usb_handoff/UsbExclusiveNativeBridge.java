package moe.ouom.neriplayer.core.player.usb.transport;

import android.hardware.usb.UsbDeviceConnection;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/** Test-only JNI stand-in loaded in a separate JVM. Only one handle may own the DAC. */
public final class UsbExclusiveNativeBridge {
    public static final UsbExclusiveNativeBridge INSTANCE = new UsbExclusiveNativeBridge();
    public final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
    public volatile long handle, completed, queued, dropped;
    public volatile long rawDroppedBytes = -1;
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
    public volatile float level, firstGain, gainAtPrepare, gainAtReport;
    public volatile boolean invalidReport;
    public volatile Runnable duringReport = () -> {};
    public volatile long underrunBytes;
    public volatile int bufferMs, plays;
    public volatile boolean dropOnPause;
    public volatile boolean stopRequested, resourcesPending, forcePlayFail, forcePauseFail;
    public volatile String reportOverride;
    public volatile boolean focusMuted;
    public volatile int hardwareFailRemaining;
    public volatile int hardwareRestores;
    public volatile int acknowledgedActions;
    private int bits, slot, outChannels = 2, frameBytes;

    public boolean ensureLoaded() { return loaded; }
    public String lastOpenError() { return "sample_rate_negotiation_failed:uac2_sample_rate_unsupported_by_range"; }
    public long open(UsbDeviceConnection connection, int hz, int channels, int depth, int subslot) {
        if (handle != 0) throw new AssertionError("concurrent DAC owners");
        if (rejectFormat) return 0;
        rate = hz;
        bits = depth;
        slot = subslot;
        outChannels = channels;
        frameBytes = hz == 44100 ? 4 : 8;
        level = firstGain = gainAtPrepare = gainAtReport = -1;
        clear();
        return handle = ++opens;
    }
    private void check(long h) {
        if (h == 0 || h != handle) throw new AssertionError("stale handle " + h);
    }
    private void clear() {
        completed = queued = dropped = writes = maxRequest = 0;
        rawDroppedBytes = -1;
        underrunBytes = 0;
        stopRequested = resourcesPending = false;
        focusMuted = false;
        pcm.reset();
    }
    public String runtimeReport(long h) {
        check(h);
        gainAtReport = level;
        duringReport.run();
        if (invalidReport) return "synthetic invalid report";
        if (reportOverride != null) return reportOverride;
        String droppedField = rawDroppedBytes == -2 ? ""
                : " playerDroppedBytes=" + (rawDroppedBytes >= 0 ? rawDroppedBytes : dropped * outChannels * slot);
        return "reportVersion=2 feedbackMode=Disabled feedbackState=Disabled "
                + "recommendedAction=None actionOwner=None nativeStreamGeneration=2 candidateId=2 recoveryEpoch=0 actionGeneration=2 actionId=0 "
                + "transportRunning=true feedbackReady=true realPcmReleased=true canAcceptPcm=true "
                + "playbackReady=true feedbackReusable=true terminalFailure=false actionLatched=false "
                + "transportFailed=false deviceOnline=true running=true playerUnderrunBytes=" + underrunBytes + droppedField + " "
                + "uacVersion=2.0 rateControl=active_alt_get_cur_verified pcmLevel=" + queued * outChannels * slot + "/" + rate * (long) outChannels * slot * bufferMs / 1000
                + " sampleRate=" + rate + " negotiatedRate=" + rate + " channels=" + outChannels + " bits=" + bits + " subslotBytes=" + slot;
    }
    public volatile boolean hardwareSupported;
    public volatile int hardwareSets;
    public volatile float hardwareRatio;
    public volatile Runnable duringHardwareSet = () -> {};
    public boolean hasHardwareVolume(long h) { check(h); return hardwareSupported; }
    public float hardwareFloorGain(long h) { check(h); return hardwareSupported ? .01f : 0f; }
    public boolean setHardwareVolume(long h,float fraction) {
        check(h);
        duringHardwareSet.run();
        hardwareSets++;
        if (hardwareFailRemaining > 0) {
            hardwareFailRemaining--;
            focusMuted = true;
            return false;
        }
        hardwareRatio=fraction;
        return hardwareSupported;
    }
    public boolean restoreHardwareVolume(long h) { check(h); hardwareRestores++; hardwareRatio=0f; return hardwareSupported; }
    public boolean setPlayerFocusMuted(long h, boolean muted) { check(h); focusMuted = muted; return true; }
    public boolean setPlayerBitPerfect(long h, boolean exact) { check(h); return true; }
    public boolean setPlayerVolume(long h, float value) {
        check(h);
        if (holdDrain && value > level) amplifiedDrain = true;
        if (firstGain < 0) firstGain = value;
        level = value;
        return true;
    }
    public boolean configurePlayerBufferDuration(long h, int ms) { check(h); bufferMs = ms; return true; }
    public Long playerPcmFreeBytes(long h) {
        check(h);
        return (rate * (long) bufferMs / 1000 - queued) * 2 * slot;
    }
    public boolean configurePlayerTransferWindow(long h, int ms) { check(h); return true; }
    public boolean preparePlayerPcm(long h, int hz, int channels, int encoding) { check(h); gainAtPrepare=level; return true; }
    public boolean playPlayerPcm(long h) {
        check(h);
        // Mirror native startStreamingInternal (usb_exclusive_transfer_run.cpp:402-411):
        // when stopRequested is latched while transfers/eventThread are still pending,
        // playPlayerPcm refuses until pausePlayerPcm runs stopStreamingInternal first.
        if (stopRequested && resourcesPending) return false;
        if (forcePlayFail) return false;
        stopRequested = false;
        resourcesPending = false;
        plays++;
        return true;
    }
    public boolean pausePlayerPcm(long h) {
        check(h);
        if (forcePauseFail) return false;
        pauses++;
        resourcesPending = false;
        if (dropOnPause) queued = 0;
        return true;
    }
    public moe.ouom.neriplayer.data.model.playback.usb.UsbExclusiveRecoveryActionAckStatus acknowledgeRecoveryAction(
            long h, long actionGeneration, long actionId) {
        check(h);
        acknowledgedActions++;
        return moe.ouom.neriplayer.data.model.playback.usb.UsbExclusiveRecoveryActionAckStatus.Acked;
    }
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
    public volatile int forcedCloseStatus = 2;
    public volatile long closingHandle;
    private final java.util.Set<Long> receipts = new java.util.HashSet<>();
    public synchronized int closeVerified(long h) {
        check(h);
        closingHandle = h;
        return closeStatus(h);
    }
    public synchronized int closeStatus(long h) {
        if (receipts.contains(h)) return 2;
        if (h != closingHandle) return 0;
        if (forcedCloseStatus == 2 || forcedCloseStatus == 3 || forcedCloseStatus == 5) {
            close(h);
            receipts.add(h);
            closingHandle = 0;
        }
        return forcedCloseStatus;
    }
    public synchronized void forgetClose(long h) { receipts.remove(h); }
    public synchronized int closeBarrier() { return closingHandle != 0 ? 1 : 2; }
    public void close(long h) { check(h); closes++; handle = 0; }
}
