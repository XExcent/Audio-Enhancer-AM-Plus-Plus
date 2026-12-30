package android.content;

public class Context {
    public static final int RECEIVER_EXPORTED = 2;
    public static final int RECEIVER_NOT_EXPORTED = 4;
    public boolean failReceiverRegistration, failSecondReceiverRegistration;
    public int registerReceiverCalls, unregisterReceiverCalls, lastFlags;
    public BroadcastReceiver usbReceiver;
    public final java.util.List<BroadcastReceiver> receivers = new java.util.ArrayList<>();
    public final java.util.Map<BroadcastReceiver, Integer> receiverFlags = new java.util.IdentityHashMap<>();
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter) {
        return registerReceiver(receiver, filter, 0);
    }
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, int flags) {
        registerReceiverCalls++;
        lastFlags = flags;
        usbReceiver = receiver;
        receivers.add(receiver);
        receiverFlags.put(receiver, flags);
        if (failReceiverRegistration || (failSecondReceiverRegistration && registerReceiverCalls >= 2)) {
            throw new SecurityException("synthetic partial receiver registration");
        }
        return null;
    }
    public void unregisterReceiver(BroadcastReceiver receiver) {
        unregisterReceiverCalls++;
        receivers.remove(receiver);
        receiverFlags.remove(receiver);
        if (usbReceiver == receiver) usbReceiver = receivers.isEmpty() ? null : receivers.get(receivers.size() - 1);
    }
    public Object getSystemService(String name) { return null; }
    public int checkSelfPermission(String name) { return -1; }
}
