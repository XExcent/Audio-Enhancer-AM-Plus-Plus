package android.media;

public class AudioManager {
    public AudioMixerAttributes preference;
    public int sets, clears;
    public boolean refuseMixer, throwMixer, ignoreMixer;
    public Runnable duringMixerGet = () -> {}, duringMixerSet = () -> {}, duringMixerClear = () -> {};
    public AudioMixerAttributes getPreferredMixerAttributes(AudioAttributes a,AudioDeviceInfo d) {
        duringMixerGet.run(); return preference;
    }
    public boolean setPreferredMixerAttributes(AudioAttributes a,AudioDeviceInfo d,AudioMixerAttributes m) {
        sets++; duringMixerSet.run();
        if (!ignoreMixer) preference=m;
        if (throwMixer) throw new SecurityException("synthetic set failed after effect");
        return !refuseMixer;
    }
    public boolean clearPreferredMixerAttributes(AudioAttributes a,AudioDeviceInfo d) {
        clears++; duringMixerClear.run();
        if (!ignoreMixer) preference=null;
        if (throwMixer) throw new SecurityException("synthetic clear failed after effect");
        return !refuseMixer;
    }
    public volatile int streamWrites;
    public volatile boolean ignoreStreamWrite;
    public void setStreamVolume(int stream,int value,int flags) {streamWrites++; if (!ignoreStreamWrite) level=value;}

    public static class AudioPlaybackCallback { public void onPlaybackConfigChanged(java.util.List<AudioPlaybackConfiguration> entries){} }
    public java.util.List<AudioPlaybackConfiguration> activeConfigs=java.util.List.of();
    public java.util.List<AudioPlaybackConfiguration> getActivePlaybackConfigurations(){return activeConfigs;}
    public AudioPlaybackCallback playbackCallback;
    public void registerAudioPlaybackCallback(AudioPlaybackCallback callback, android.os.Handler handler){playbackCallback=callback;}
    public void unregisterAudioPlaybackCallback(AudioPlaybackCallback callback){if(playbackCallback==callback)playbackCallback=null;}
    public void addOnPreferredMixerAttributesChangedListener(java.util.concurrent.Executor executor,OnPreferredMixerAttributesChangedListener listener){}
    public void removeOnPreferredMixerAttributesChangedListener(OnPreferredMixerAttributesChangedListener listener){}
    public interface OnPreferredMixerAttributesChangedListener {
        void onPreferredMixerAttributesChanged(AudioAttributes a, AudioDeviceInfo device, AudioMixerAttributes mixer);
    }
    // UsbMediaVolume resolves this symbol even for the exclusive mock's null audio service.
    public volatile int level = 4, reads, maxVolume=15;
    public volatile boolean readVolumeError;
    public int getStreamVolume(int stream) { reads++; if (readVolumeError) throw new SecurityException("synthetic volume read failure"); return level; }
    public boolean isVolumeFixed() { return false; }
    public int getMode() { return 0; }
    public boolean isStreamMute(int stream) { return level == 0; }
    public int getStreamMinVolume(int stream) { return 0; }
    public int getStreamMaxVolume(int stream) { return maxVolume; }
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
