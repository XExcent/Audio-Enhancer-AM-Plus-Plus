package com.excent.audioenhancer.core;

/**
 * Pure JVM state machine governing diagnostic log recording sessions, generation tokens,
 * and bounded byte/line budgets.
 *
 * <p>Zero Android, Thread, Executor, I/O, or reflection references. Pass timestamps in
 * milliseconds and enforce the returned receipts in the outer I/O adapter.
 */
public final class DiagnosticRecorderStateMachine {
    public static final long DEFAULT_MAX_BYTES = 4L * 1024L * 1024L;

    public enum Phase {
        IDLE,
        RECORDING,
        STOPPING
    }

    public record ExportSummary(
            String fileName,
            String displayLocation,
            String shareUri,
            long bytesWritten,
            long linesCaptured,
            long droppedLines,
            long durationMs,
            boolean truncated,
            boolean fromRecording,
            String error) {
        public boolean succeeded() {
            return error == null || error.isEmpty();
        }
    }

    public record Snapshot(
            Phase phase,
            long sessionId,
            long startedAtMs,
            long bytesWritten,
            long linesCaptured,
            long droppedLines,
            boolean truncated,
            long maxBytes,
            ExportSummary lastExport) {}

    public record StartReceipt(boolean accepted, long sessionId) {
        public static final StartReceipt REJECTED = new StartReceipt(false, 0L);
    }

    public record AppendReceipt(boolean accepted, int bytesToWrite, boolean justTruncated) {
        public static final AppendReceipt REJECTED = new AppendReceipt(false, 0, false);
    }

    public record StopReceipt(
            boolean accepted,
            long sessionId,
            long startedAtMs,
            long bytesWritten,
            long linesCaptured,
            long droppedLines,
            boolean truncated) {
        public static final StopReceipt REJECTED = new StopReceipt(false, 0L, 0L, 0L, 0L, 0L, false);
    }

    private record State(
            Phase phase,
            long nextSessionId,
            long activeSessionId,
            long startedAtMs,
            long bytesWritten,
            long linesCaptured,
            long droppedLines,
            boolean truncated,
            ExportSummary lastExport) {
        static final State INITIAL = new State(Phase.IDLE, 1L, 0L, 0L, 0L, 0L, 0L, false, null);
    }

    private final long maxBytes;
    private State state = State.INITIAL;

    public DiagnosticRecorderStateMachine() {
        this(DEFAULT_MAX_BYTES);
    }

    public DiagnosticRecorderStateMachine(long maxBytes) {
        if (maxBytes <= 0L) throw new IllegalArgumentException("maxBytes must be positive");
        this.maxBytes = maxBytes;
    }

    public long maxBytes() {
        return maxBytes;
    }

    public Snapshot snapshot() {
        State s = state;
        return new Snapshot(
                s.phase,
                s.activeSessionId,
                s.startedAtMs,
                s.bytesWritten,
                s.linesCaptured,
                s.droppedLines,
                s.truncated,
                maxBytes,
                s.lastExport);
    }

    public StartReceipt start(long nowMs) {
        State s = state;
        if (s.phase != Phase.IDLE) return StartReceipt.REJECTED;
        long id = s.nextSessionId;
        long started = Math.max(0L, nowMs);
        state = new State(Phase.RECORDING, id + 1L, id, started, 0L, 0L, 0L, false, s.lastExport);
        return new StartReceipt(true, id);
    }

    /**
     * Accounts for a chunk about to be appended to the active recording file.
     * Enforces {@code bytesWritten <= maxBytes}: once full, lines are counted as dropped
     * and {@code bytesToWrite == 0} so storage never grows unbounded.
     */
    public AppendReceipt recordChunk(long sessionId, int byteLength, int lineCount) {
        State s = state;
        if (s.phase != Phase.RECORDING || sessionId != s.activeSessionId || byteLength < 0 || lineCount < 0) {
            return AppendReceipt.REJECTED;
        }
        if (byteLength == 0 && lineCount == 0) {
            return new AppendReceipt(true, 0, false);
        }
        long remaining = maxBytes - s.bytesWritten;
        if (remaining <= 0L) {
            state = new State(
                    Phase.RECORDING,
                    s.nextSessionId,
                    s.activeSessionId,
                    s.startedAtMs,
                    s.bytesWritten,
                    s.linesCaptured,
                    s.droppedLines + Math.max(1, lineCount),
                    true,
                    s.lastExport);
            return new AppendReceipt(true, 0, false);
        }
        if (byteLength <= remaining) {
            state = new State(
                    Phase.RECORDING,
                    s.nextSessionId,
                    s.activeSessionId,
                    s.startedAtMs,
                    s.bytesWritten + byteLength,
                    s.linesCaptured + lineCount,
                    s.droppedLines,
                    s.truncated,
                    s.lastExport);
            return new AppendReceipt(true, byteLength, false);
        }
        boolean firstTruncation = !s.truncated;
        state = new State(
                Phase.RECORDING,
                s.nextSessionId,
                s.activeSessionId,
                s.startedAtMs,
                s.bytesWritten,
                s.linesCaptured,
                s.droppedLines + Math.max(1, lineCount),
                true,
                s.lastExport);
        return new AppendReceipt(true, 0, firstTruncation);
    }

    public StopReceipt beginStop() {
        State s = state;
        if (s.phase != Phase.RECORDING) return StopReceipt.REJECTED;
        state = new State(
                Phase.STOPPING,
                s.nextSessionId,
                s.activeSessionId,
                s.startedAtMs,
                s.bytesWritten,
                s.linesCaptured,
                s.droppedLines,
                s.truncated,
                s.lastExport);
        return new StopReceipt(
                true,
                s.activeSessionId,
                s.startedAtMs,
                s.bytesWritten,
                s.linesCaptured,
                s.droppedLines,
                s.truncated);
    }

    public boolean completeStop(long sessionId, ExportSummary summary) {
        State s = state;
        if (s.phase != Phase.STOPPING || sessionId != s.activeSessionId) return false;
        state = new State(
                Phase.IDLE,
                s.nextSessionId,
                0L,
                0L,
                0L,
                0L,
                0L,
                false,
                summary != null ? summary : s.lastExport);
        return true;
    }

    public void recordInstantExport(ExportSummary summary) {
        if (summary == null) return;
        State s = state;
        state = new State(
                s.phase,
                s.nextSessionId,
                s.activeSessionId,
                s.startedAtMs,
                s.bytesWritten,
                s.linesCaptured,
                s.droppedLines,
                s.truncated,
                summary);
    }

    /** Unconditional teardown on plugin close; invalidates any in-flight session token. */
    public void abort() {
        State s = state;
        long nextId = s.phase == Phase.IDLE ? s.nextSessionId : s.nextSessionId + 1L;
        state = new State(Phase.IDLE, nextId, 0L, 0L, 0L, 0L, 0L, false, s.lastExport);
    }

    public static long elapsedMs(long startedAtMs, long nowMs) {
        return startedAtMs > 0L && nowMs > startedAtMs ? nowMs - startedAtMs : 0L;
    }
}
