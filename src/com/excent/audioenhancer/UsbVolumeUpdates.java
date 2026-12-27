package com.excent.audioenhancer;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** A per-stream mailbox on the existing serial USB lane. No extra thread or poll. */
final class UsbVolumeUpdates {
    interface Sink { void apply(UsbVolume.View origin, int index); }
    private final ScheduledThreadPoolExecutor lane;
    interface StepSink { void apply(UsbVolume.View origin, int index, UsbVolume.Step step); }
    private final StepSink sink;
    private ScheduledFuture<?> task;
    private long generation;
    private UsbVolume.View gesture;
    private UsbVolume.Step step;
    private int index, pendingMutes;

    UsbVolumeUpdates(ScheduledThreadPoolExecutor lane, Sink sink) {
        this(lane, (origin, index, step) -> sink.apply(origin, index));
    }

    UsbVolumeUpdates(ScheduledThreadPoolExecutor lane, StepSink sink) {
        this.lane = lane;
        this.sink = sink;
    }

    synchronized void hint() { schedule(12); }
    synchronized void invalidateStep() { step = null; schedule(12); }
    synchronized void step(UsbVolume.Step incoming) {
        // Latest observation only: never replay a queue of old key hints.
        if (gesture == null && pendingMutes == 0) step = incoming;
        schedule(12);
    }

    synchronized void gesture(UsbVolume.View origin, int value) {
        step = null;
        if (value == 0) {
            // Explicit mute takes priority. A later positive drag cannot replace
            // this command while a slow USB operation is holding the lane.
            cancel();
            ++pendingMutes;
            try {
                lane.execute(() -> {
                    try { sink.apply(origin, 0, null); }
                    finally { synchronized (this) { --pendingMutes; } }
                });
            } catch (RejectedExecutionException ignored) { --pendingMutes; }
            return;
        }
        gesture = origin;
        index = value;
        schedule(20);
    }

    // A burst replaces the target, never postpones the deadline. Broadcasts
    // provide no level; only a user gesture is allowed to write to Android.
    private void schedule(int ms) {
        if (task != null) {
            if (task.getDelay(TimeUnit.MILLISECONDS) <= ms) return;
            task.cancel(false);
        }
        long token = ++generation;
        try {
            task = lane.schedule(() -> {
                UsbVolume.View origin;
                int value;
                UsbVolume.Step incoming;
                synchronized (this) {
                    if (generation != token) return;
                    task = null;
                    origin = gesture;
                    value = index;
                    gesture = null;
                    incoming = step;
                    step = null;
                }
                sink.apply(origin, value, incoming);
            }, ms, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { cancel(); }
    }

    synchronized boolean cancel() {
        ++generation;
        if (task != null) task.cancel(false);
        task = null;
        gesture = null;
        step = null;
        return pendingMutes > 0;
    }
}
