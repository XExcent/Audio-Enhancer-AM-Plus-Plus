package android.content;

public class Context {
    public boolean failReceiverRegistration;
    public int registerReceiverCalls, unregisterReceiverCalls;
    public BroadcastReceiver usbReceiver;
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter) {
        return registerReceiver(receiver, filter, 0);
    }
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, int flags) {
        registerReceiverCalls++;
        usbReceiver = receiver;
        if (failReceiverRegistration) throw new SecurityException("synthetic partial receiver registration");
        return null;
    }
    public void unregisterReceiver(BroadcastReceiver receiver) {
        unregisterReceiverCalls++;
        if (usbReceiver == receiver) usbReceiver = null;
    }
    public Object getSystemService(String name) { return null; }
    public int checkSelfPermission(String name) { return -1; }
}
