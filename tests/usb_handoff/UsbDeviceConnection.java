package android.hardware.usb;

public class UsbDeviceConnection {
    public int getFileDescriptor() { return 123; }
    public boolean closed;
    public void close() { closed = true; }
}
