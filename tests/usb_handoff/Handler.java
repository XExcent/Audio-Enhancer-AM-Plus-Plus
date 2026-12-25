package android.os;

public class Handler {
    public Handler(Looper looper) {}
    public Looper getLooper() { return Looper.getMainLooper(); }
    public boolean post(Runnable callback) { callback.run(); return true; }
    public void removeCallbacksAndMessages(Object token) {}
    public void removeCallbacks(Runnable callback) {}
}
