package android.hardware.usb;

public class UsbDevice {
    private final int vendor, product;
    private final String serial, name;
    public UsbDevice() { this(0, 0, null, "Mock DAC"); }
    public UsbDevice(int vendor, int product, String serial, String name) {
        this.vendor = vendor;
        this.product = product;
        this.serial = serial;
        this.name = name;
    }
    public int getDeviceId() { return 7; }
    public int getVendorId() { return vendor; }
    public int getProductId() { return product; }
    public String getSerialNumber() { return serial; }
    public String getDeviceName() { return "/dev/bus/usb/001/" + String.format("%03d",getDeviceId()); }
    public String getManufacturerName() { return "Fixture"; }
    public String getProductName() { return name; }
    public int getInterfaceCount() { return 1; }
    public UsbInterface getInterface(int i) { return new UsbInterface(); }
}
