package android.media;

import java.nio.ByteBuffer;

public class AudioTrack {
    public int write(ByteBuffer b, int n, int mode) { throw new AssertionError("unexpected playback"); }
    public int write(ByteBuffer b, int n, int mode, long time) { throw new AssertionError("unexpected playback"); }
    public void release() {}
    public static final class Builder {}
}
