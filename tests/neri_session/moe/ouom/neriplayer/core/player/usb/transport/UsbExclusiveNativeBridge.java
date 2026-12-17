package moe.ouom.neriplayer.core.player.usb.transport;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Isolated fake JNI; never compiled into production or used by other JVM suites. */
public final class UsbExclusiveNativeBridge {
    public static final UsbExclusiveNativeBridge INSTANCE = new UsbExclusiveNativeBridge();
    public final List<String> calls = new ArrayList<>();
    public int nextWrite, offset, requested, writes;
    public long completed, queued;
    public float lastGain;
    public boolean failMute, failVolume;
    public byte firstByte;

    public void reset() {
        calls.clear();
        nextWrite = offset = requested = writes = 0;
        completed = queued = 0;
        lastGain = 0;
        failMute = failVolume = false;
    }

    private static void checkHandle(long handle) {
        if (handle != 1L) throw new AssertionError("stale/invalid native handle: " + handle);
    }

    public int writePlayerPcm(long handle, ByteBuffer pcm, int offset, int size, float gain) {
        checkHandle(handle);
        if (!pcm.isDirect()) throw new AssertionError("JNI must receive direct PCM");
        writes++;
        this.offset = offset;
        requested = size;
        lastGain = gain;
        firstByte = pcm.get(offset);
        calls.add("write");
        return nextWrite;
    }

    public boolean setPlayerFocusMuted(long handle, boolean muted) {
        checkHandle(handle);
        calls.add("mute:" + muted);
        return !failMute;
    }

    public boolean setPlayerBitPerfect(long handle, boolean enabled) {
        checkHandle(handle);
        calls.add("exact:" + enabled);
        return true;
    }

    public boolean setPlayerVolume(long handle, float gain) {
        checkHandle(handle);
        calls.add("gain:" + gain);
        return !failVolume;
    }

    public long completedAudioFrames(long handle) {
        checkHandle(handle);
        return completed;
    }

    public long queuedPlayerFrames(long handle) {
        checkHandle(handle);
        return queued;
    }
}
