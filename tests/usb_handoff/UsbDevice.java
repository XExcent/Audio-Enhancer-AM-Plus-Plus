package android.hardware.usb;

public class UsbDevice {
    public int getDeviceId() { return 7; }
    public String getDeviceName() { return "/dev/bus/usb/001/" + String.format("%03d",getDeviceId()); }
    public String getManufacturerName() { return "Fixture"; }
    public String getProductName() { return "Mock DAC"; }
    public int getInterfaceCount() { return 1; }
    public UsbInterface getInterface(int i) { return new UsbInterface(); }
}
