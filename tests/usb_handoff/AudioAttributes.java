package android.media;

public class AudioAttributes {
    public static final int USAGE_MEDIA = 1, USAGE_NOTIFICATION = 5;
    public int getUsage() { return 1; }
    public static class Builder {
        public Builder setUsage(int value) { return this; }
        public Builder setContentType(int value) { return this; }
        public AudioAttributes build() { return new AudioAttributes(); }
    }
}
