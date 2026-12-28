package android.media;

import java.nio.ByteBuffer;

public class AudioTrack {
    public static final int ERROR_DEAD_OBJECT=-6;
    public AudioTrack() {}
    public AudioTrack(AudioAttributes attributes, AudioFormat format, int size, int mode, int sessionId) {}
    public int write(ByteBuffer b, int n, int mode) { throw new AssertionError("unexpected playback"); }
    public int write(ByteBuffer b, int n, int mode, long time) { throw new AssertionError("unexpected playback"); }
    public int write(byte[] b,int o,int n) { throw new AssertionError("unexpected playback"); }
    public int write(byte[] b,int o,int n,int m) { throw new AssertionError("unexpected playback"); }
    public int write(short[] b,int o,int n) { throw new AssertionError("unexpected playback"); }
    public int write(short[] b,int o,int n,int m) { throw new AssertionError("unexpected playback"); }
    public int write(float[] b,int o,int n,int m) { throw new AssertionError("unexpected playback"); }
    public int playState = 3;
    public int state = 1;
    public int getState() { return state; }
    public AudioAttributes getAudioAttributes(){return new AudioAttributes();}
    public AudioFormat getFormat(){return new AudioFormat();}
    public boolean offloaded;
    public boolean isOffloadedPlayback(){return offloaded;}
    public int getBufferSizeInFrames(){return 2048;}
    public void pause(){playState=2;}
    public void stop(){playState=1;}
    public int setStereoVolume(float a,float b){return 0;}
    public boolean getTimestamp(AudioTimestamp t){return false;}
    public int getUnderrunCount(){return 0;}
    public void addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener l, android.os.Handler h){}
    public void removeOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener l){}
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
    public void release() { state=0; playState=1; }
    public static final class Builder {
        public Builder setAudioAttributes(AudioAttributes a){return this;}
        public Builder setAudioFormat(AudioFormat a){return this;}
        public Builder setBufferSizeInBytes(int n){return this;}
        public Builder setTransferMode(int n){return this;}
        public Builder setOffloadedPlayback(boolean b){return this;}
        public AudioTrack build(){return new AudioTrack();}
    }
}
