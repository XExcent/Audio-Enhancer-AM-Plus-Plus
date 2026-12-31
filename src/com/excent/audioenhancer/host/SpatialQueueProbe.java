package com.excent.audioenhancer.host;

import android.os.Handler;
import java.lang.reflect.Method;

/** Only the real queue, including shuffle/repeat, can identify a successor. */
public final class SpatialQueueProbe {
    public record Order(long session, long queue, long next, String track) {}
    private volatile Order order;
    private volatile Runnable change;

    public void listen(Runnable listener) { change = listener; }
    public Order current(long session, long queue) {
        Order o = order;
        return o != null && o.session == session && o.queue == queue ? o : null;
    }

    // Post a wake only. The runnable reads fresh player/session facts, never a captured selection.
    public void request(SelectionHostTargets t, Object player, Runnable refresh) {
        if (player == null || t == null || change == null) return;
        try {
            Handler handler = (Handler) t.exoEventHandler.get(player);
            if (handler != null && handler.post(refresh)) return;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        order = null;
    }

    public void refresh(SelectionHostTargets t, Object player, long session, long queue) {
        order = read(t, player, session, queue);
        Runnable listener = change;
        if (listener != null) listener.run();
    }

    private static Order read(SelectionHostTargets t, Object player, long session, long queue) {
        if (t == null || player == null || session <= 0 || queue < 0) return null;
        try {
            if (t.exoPlaybackQueueId.getLong(player) != queue) return null;
            Method next = t.exoMediaPlayer.getMethod("getNextItemIndex");
            int index = (int) next.invoke(player);
            if (index < 0) return null;
            Object entry = t.exoMediaPlayer.getMethod("getQueueItemAtIndex", int.class).invoke(player, index);
            if (entry == null) return null;
            long id = (long) t.queueItemGetPlaybackQueueId.invoke(entry);
            Object media = t.queueItemGetItem.invoke(entry);
            if (media == null || id < 0 || id == queue) return null;
            String track = SelectionTrackClassifier.resolveNumericStoreId(t, media);
            return track != null && queue == t.exoPlaybackQueueId.getLong(player)
                    && index == (int) next.invoke(player) ? new Order(session, queue, id, track) : null;
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }
}
