package android.os;

public class Handler {
    public Handler(Looper looper) {}
    public Looper getLooper() { return Looper.getMainLooper(); }
    private record Posted(Handler handler, Runnable task){}
    public static volatile boolean deferPosts;
    private static final java.util.concurrent.ConcurrentLinkedQueue<Posted> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    public boolean post(Runnable callback) {
        if (deferPosts) queue.add(new Posted(this,callback)); else callback.run();
        return true;
    }
    public static boolean hasPosted() { return !queue.isEmpty(); }
    public static void drainPosted() {
        // Simulate main Looper scheduling. Do not execute posts inline under a
        // producer/USB-lane lock. Bound each drain to permit concurrent events.
        for(int i=0;i<128;i++){
            Posted next=queue.poll(); if(next==null)return; next.task().run();
        }
    }
    public void removeCallbacksAndMessages(Object token) { queue.removeIf(p->p.handler()==this); }
    public void removeCallbacks(Runnable callback) { queue.removeIf(p->p.handler()==this&&p.task()==callback); }
}
