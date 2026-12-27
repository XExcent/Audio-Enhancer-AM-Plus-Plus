package android.app;

public class Application extends android.content.Context {
    public final android.hardware.usb.UsbManager usb = new android.hardware.usb.UsbManager();
    public android.media.AudioManager routeManager;
    public Object getSystemService(String name) {
        return "usb".equals(name) ? usb : "audio".equals(name) ? routeManager : null;
    }
}
