package android.media;

public final class AudioDeviceInfo {
    private final int type, id;
    public AudioDeviceInfo(int type, int id) { this.type = type; this.id = id; }
    public int getType() { return type; }
    public int getId() { return id; }
}
