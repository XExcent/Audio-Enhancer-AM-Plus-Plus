package android.media;

/** 48 kHz stereo can be either raw music or a native binaural Dolby render. */
public class AudioFormat {
    public int getSampleRate() { return 48000; }
    public int getChannelCount() { return 2; }
    public int getEncoding() { return 4; }
}
