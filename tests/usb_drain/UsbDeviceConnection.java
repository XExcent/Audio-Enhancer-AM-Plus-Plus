package android.hardware.usb;

// Synthetic UAC2 master: -40 to 0 dB, 1 dB steps. Reject unexpected transfers.
public class UsbDeviceConnection {
    private byte[] level;
    public volatile int writes, curReads;
    public volatile int curBytes = 2;
    public volatile boolean resetToUnity, throwOnCur;
    public Runnable onCur = () -> {};
    public int controlTransfer(int type, int request, int value, int unit, byte[] b, int n, int timeout) {
        if (request == 2 && type == 0xa1 && n == 8) {
            b[0] = 1; b[3] = -40; b[7] = 1;
        } else if (request == 1 && type == 0x21 && n == 2) {
            writes++;
            level = b.clone();
        } else if (request == 1 && type == 0xa1 && n == 2) {
            curReads++;
            onCur.run();
            if (throwOnCur) throw new IllegalStateException("CUR failed");
            if (!resetToUnity) System.arraycopy(level, 0, b, 0, 2);
            return curBytes;
        } else throw new AssertionError("unexpected UAC control request");
        return n;
    }
    public void close() {}
}
