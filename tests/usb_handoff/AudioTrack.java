package android.media;

import java.nio.ByteBuffer;

public class AudioTrack {
    public int write(ByteBuffer b, int n, int mode) { throw new AssertionError("unexpected playback"); }
    public int write(ByteBuffer b, int n, int mode, long time) { throw new AssertionError("unexpected playback"); }
    public int playState = 3;
    public int playbackHead = 48000;
    public int getPlaybackHeadPosition() { return playbackHead; }
    public int getAudioFormat() { return 2; }
    public int getChannelCount() { return 2; }
    public int setVolume(float gain) { return 0; }
    public int plays, flushes, writeLimit = Integer.MAX_VALUE;
    public void flush() {
        if (playState == 3) return;
        flushes++;
        playbackHead = 0;
    }
    public java.util.function.BooleanSupplier deferPlay;
    public void play() {
        if (deferPlay != null && deferPlay.getAsBoolean()) return;
        plays++;
        playState = 3;
    }
    public int getPlayState() { return playState; }
    public AudioDeviceInfo routed, preferred, secondary;
    public java.util.List<AudioDeviceInfo> getRoutedDevices() {
        if (playState != 3 || routed == null) return java.util.List.of();
        return secondary == null ? java.util.List.of(routed) : java.util.List.of(routed, secondary);
    }
    public boolean setPreferredDevice(AudioDeviceInfo device) { preferred = device; return true; }
    public AudioDeviceInfo getRoutedDevice() { return playState == 3 ? routed : null; }
    public void release() {}
    public static final class Builder {}
}
