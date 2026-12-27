package android.media;

public class AudioManager {
    public interface OnPreferredMixerAttributesChangedListener {
        void onPreferredMixerAttributesChanged(AudioAttributes a, AudioDeviceInfo device, AudioMixerAttributes mixer);
    }
    // UsbMediaVolume resolves this symbol even for the exclusive mock's null audio service.
    public volatile int level = 4, reads;
    public int getStreamVolume(int stream) { reads++; return level; }
    public boolean isVolumeFixed() { return false; }
    public int getMode() { return 0; }
    public boolean isStreamMute(int stream) { return level == 0; }
    public int getStreamMinVolume(int stream) { return 0; }
    public int getStreamMaxVolume(int stream) { return 15; }
    public java.util.List<AudioDeviceInfo> getAudioDevicesForAttributes(AudioAttributes a) {
        return java.util.Arrays.asList(outputs);
    }
    public AudioDeviceCallback registered;
    public AudioDeviceInfo[] outputs = {};
    public AudioDeviceInfo[] getDevices(int filter) { return outputs; }
    public int removals;
    public void registerAudioDeviceCallback(AudioDeviceCallback callback, android.os.Handler handler) {
        if (registered != null) throw new AssertionError("leaked device callback");
        registered = callback;
    }
    public void unregisterAudioDeviceCallback(AudioDeviceCallback callback) {
        if (registered != callback) throw new AssertionError("wrong device callback");
        registered = null;
        removals++;
    }
}
