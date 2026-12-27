package android.media;

public final class AudioDeviceInfo {
    private final int type, id;
    private final String name;
    public AudioDeviceInfo(int type, int id) { this(type, id, "Mock DAC"); }
    public AudioDeviceInfo(int type, int id, String name) { this.type = type; this.id = id; this.name = name; }
    public CharSequence getProductName() { return name; }
    public int getType() { return type; }
    public int getId() { return id; }
    public boolean isSink() { return true; }
}
