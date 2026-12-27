package android.media;

public final class AudioDeviceInfo {
    private final int type, id;
    private final String name, address;
    public AudioDeviceInfo(int type, int id) { this(type, id, "Mock DAC", type == 11 ? "/dev/bus/usb/001/007" : ""); }
    public AudioDeviceInfo(int type, int id, String name) { this(type, id, name, "card=1;device=0"); }
    public AudioDeviceInfo(int type, int id, String name, String address) {
        this.type = type; this.id = id; this.name = name; this.address = address;
    }
    public String getAddress() { return address; }
    public CharSequence getProductName() { return name; }
    public int getType() { return type; }
    public int getId() { return id; }
    public boolean isSink() { return true; }
}
