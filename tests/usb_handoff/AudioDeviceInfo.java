package android.media;

public final class AudioDeviceInfo {
    public static final int TYPE_BUILTIN_EARPIECE = 1;
    public static final int TYPE_BUILTIN_SPEAKER = 2;
    public static final int TYPE_WIRED_HEADSET = 3;
    public static final int TYPE_WIRED_HEADPHONES = 4;
    public static final int TYPE_BLUETOOTH_SCO = 7;
    public static final int TYPE_BLUETOOTH_A2DP = 8;
    public static final int TYPE_USB_DEVICE = 11;
    public static final int TYPE_USB_ACCESSORY = 12;
    public static final int TYPE_TELEPHONY = 18;
    public static final int TYPE_USB_HEADSET = 22;
    public static final int TYPE_BUILTIN_SPEAKER_SAFE = 24;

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
