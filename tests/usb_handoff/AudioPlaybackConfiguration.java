package android.media;

/** Public playback rows expose usage, but not an application identity. */
public final class AudioPlaybackConfiguration {
    private final AudioAttributes attributes;
    public AudioPlaybackConfiguration(int usage) {
        attributes = new AudioAttributes() {
            @Override public int getUsage() { return usage; }
        };
    }
    public AudioAttributes getAudioAttributes() { return attributes; }
}
