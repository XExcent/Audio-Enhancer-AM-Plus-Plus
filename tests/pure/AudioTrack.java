package android.media;

/** No audio bytes; an isolated JVM double, not a playback test. */
public final class AudioTrack {
    public static int min = 6000;
    public static int released;
    public static boolean mismatch;
    final int hz, encoding;
    public AudioTrack(int hz, int encoding) { this.hz = hz; this.encoding = encoding; }
    public static int getMinBufferSize(int hz, int mask, int encoding) {
        if (mask != 12 || encoding != 21) throw new AssertionError("Android format");
        return min;
    }
    public int getState() { return 1; }
    public int getSampleRate() { return hz; }
    public int getAudioFormat() { return mismatch ? 2 : encoding; }
    public int getChannelCount() { return 2; }
    public void release() { released++; }
}
