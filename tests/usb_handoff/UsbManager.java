package android.hardware.usb;

public class UsbManager {
    public volatile boolean authorized = true, enumerated = true;
    public volatile int enumerations, permissionChecks;
    private final UsbDevice dac = new UsbDevice();
    public java.util.HashMap<String, UsbDevice> getDeviceList() {
        enumerations++;
        var devices = new java.util.HashMap<String, UsbDevice>();
        if (enumerated) devices.put("test", dac);
        return devices;
    }
    public boolean hasPermission(UsbDevice device) { permissionChecks++; return authorized; }
    public UsbDeviceConnection openDevice(UsbDevice device) { return new UsbDeviceConnection(); }
}
