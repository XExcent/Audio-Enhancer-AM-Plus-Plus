package android.hardware.usb;

public class UsbManager {
    public volatile boolean authorized = true, enumerated = true;
    public volatile int enumerations, permissionChecks;
    private final UsbDevice dac = new UsbDevice();
    public UsbDevice replacement, extra;
    public java.util.HashMap<String, UsbDevice> getDeviceList() {
        enumerations++;
        var devices = new java.util.HashMap<String, UsbDevice>();
        if (enumerated) devices.put("test", replacement == null ? dac : replacement);
        if (extra != null) devices.put("other", extra);
        return devices;
    }
    public int permissionErrors;
    public boolean hasPermission(UsbDevice device) {
        permissionChecks++;
        if (permissionErrors > 0) {
            permissionErrors--;
            throw new IllegalStateException("permission service unavailable");
        }
        return authorized;
    }
    public UsbDeviceConnection openDevice(UsbDevice device) { return new UsbDeviceConnection(); }
}
