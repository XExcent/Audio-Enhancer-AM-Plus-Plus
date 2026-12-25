package android.hardware.usb;

public class UsbInterface {
    public int getInterfaceClass() { return 1; }
    public int getInterfaceSubclass() { return 2; }
    public int getEndpointCount() { return 1; }
    public UsbEndpoint getEndpoint(int i) { return new UsbEndpoint(); }
}
