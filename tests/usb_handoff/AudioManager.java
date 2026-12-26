package android.media;

public class AudioManager {
    public interface OnPreferredMixerAttributesChangedListener {
        void onPreferredMixerAttributesChanged(AudioAttributes a, AudioDeviceInfo device, AudioMixerAttributes mixer);
    }
    // UsbMediaVolume resolves this symbol even for the exclusive mock's null audio service.
    public int getStreamVolume(int stream) { throw new AssertionError("unexpected system volume read"); }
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
