package android.hardware.usb;

public class UsbManager {
    public volatile boolean authorized = true, enumerated = true;
    private final UsbDevice dac = new UsbDevice();
    public java.util.HashMap<String, UsbDevice> getDeviceList() {
        var devices = new java.util.HashMap<String, UsbDevice>();
        if (enumerated) devices.put("test", dac);
        return devices;
    }
    public boolean hasPermission(UsbDevice device) { return authorized; }
    public UsbDeviceConnection openDevice(UsbDevice device) { return new UsbDeviceConnection(); }
}
