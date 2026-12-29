package com.excent.audioenhancer.sing.model;

/**
 * Pure media-clock offset math used by {@code SingClockSync} so lyrics stay synchronized while
 * the Sing AI pipeline buffers or processes chunks.
 *
 * <p>100% pure JVM domain logic (zero Android, Handler, Thread, or reflection references; zero
 * mutable fields).
 */
public final class SingClockOffsetPolicy {
    private SingClockOffsetPolicy() {}

    /**
     * Immutable clock offset state snapshot.
     *
     * @param buffering whether the Sing pipeline is actively buffering
     * @param bufferingOffsetUs offset in microseconds applied only while {@code buffering} is true
     * @param latencyOffsetUs steady-state pipeline latency offset in microseconds
     */
    public record Snapshot(boolean buffering, long bufferingOffsetUs, long latencyOffsetUs) {
        public static final Snapshot ZERO = new Snapshot(false, 0L, 0L);

        public Snapshot withBuffering(boolean value) {
            return buffering == value ? this : new Snapshot(value, bufferingOffsetUs, latencyOffsetUs);
        }

        public Snapshot withBufferingOffsetUs(long value) {
            return bufferingOffsetUs == value ? this : new Snapshot(buffering, value, latencyOffsetUs);
        }

        public Snapshot withLatencyOffsetUs(long value) {
            return latencyOffsetUs == value ? this : new Snapshot(buffering, bufferingOffsetUs, value);
        }

        public long effectiveOffsetUs() {
            return SingClockOffsetPolicy.effectiveOffsetUs(buffering, bufferingOffsetUs, latencyOffsetUs);
        }

        public long adjustPositionUs(long rawPositionUs) {
            return SingClockOffsetPolicy.adjustPositionUs(this, rawPositionUs);
        }
    }

    /**
     * Computes the total active offset in microseconds with overflow saturation.
     */
    public static long effectiveOffsetUs(boolean buffering, long bufferingOffsetUs, long latencyOffsetUs) {
        long activeBuffering = buffering ? bufferingOffsetUs : 0L;
        if (activeBuffering > 0L && latencyOffsetUs > Long.MAX_VALUE - activeBuffering) {
            return Long.MAX_VALUE;
        }
        if (activeBuffering < 0L && latencyOffsetUs < Long.MIN_VALUE - activeBuffering) {
            return Long.MIN_VALUE;
        }
        return activeBuffering + latencyOffsetUs;
    }

    /**
     * Adjusts a raw media playback position using the supplied clock offset snapshot.
     * Non-positive positions and non-positive effective offsets are returned unchanged; positive
     * adjusted positions are clamped at {@code 0L}.
     */
    public static long adjustPositionUs(Snapshot snapshot, long rawPositionUs) {
        if (snapshot == null) {
            return rawPositionUs;
        }
        return adjustPositionUs(
                snapshot.buffering(),
                snapshot.bufferingOffsetUs(),
                snapshot.latencyOffsetUs(),
                rawPositionUs);
    }

    /**
     * Adjusts a raw media playback position using explicit clock offset components.
     */
    public static long adjustPositionUs(
            boolean buffering,
            long bufferingOffsetUs,
            long latencyOffsetUs,
            long rawPositionUs) {
        if (rawPositionUs <= 0L) {
            return rawPositionUs;
        }
        long offset = effectiveOffsetUs(buffering, bufferingOffsetUs, latencyOffsetUs);
        if (offset <= 0L) {
            return rawPositionUs;
        }
        if (offset >= rawPositionUs) {
            return 0L;
        }
        return rawPositionUs - offset;
    }
}
