package android.app;

public class Application extends android.content.Context {
    public final android.hardware.usb.UsbManager usb = new android.hardware.usb.UsbManager(); public Object getSystemService(String name) { return "usb".equals(name) ? usb : null; }
}
