package com.excent.audioenhancer.usb.model;

import java.util.Objects;

/**
 * Pure JVM state machine governing bounded host {@code AudioTrack} recovery rebuilds after
 * recoverable USB exclusive transport or volume-safety failures.
 *
 * <p>Zero Android, JNI, or reflection dependencies. Enforces:
 * <ul>
 *   <li>Fail-closed refusal on detach, permission loss, disabled mode, quarantine, Dolby bypass,
 *       unplayable open/format failures, or non-playing host tracks.</li>
 *   <li>At-most-once host track rebuild per failed native stream instance.</li>
 *   <li>Bounded waiting while native handle closure and close-barrier verification finish.</li>
 *   <li>Sliding-window rebuild budget ({@value #MAX_REBUILDS_PER_WINDOW} per 30 s) with minimum
 *       150 ms backoff and automatic renewal after 10 s of confirmed advancing playback.</li>
 * </ul>
 */
public final class UsbTrackRecoveryStateMachine {
    public static final int MAX_REBUILDS_PER_WINDOW = 3;
    public static final long WINDOW_NS = 30_000_000_000L;
    public static final long STABLE_RESET_NS = 10_000_000_000L;
    public static final long MIN_BACKOFF_NS = 150_000_000L;
    public static final long MAX_CLOSE_WAIT_NS = 4_000_000_000L;

    public enum FailureKind {
        NONE(false),
        SAME_HANDLE_REARM_FAILED(true),
        FRESH_OPEN_BLOCKED(true),
        START_RESTART_FAILED(true),
        STALL_RECOVERY_FAILED(true),
        HARDWARE_VOLUME_FAILED(true),
        TRANSPORT_ERROR(true),
        NON_RECOVERABLE(false);

        private final boolean recoverable;

        FailureKind(boolean recoverable) {
            this.recoverable = recoverable;
        }

        public boolean recoverable() {
            return recoverable;
        }
    }

    public enum Decision {
        REBUILD_HOST_TRACK,
        WAIT_CLOSE,
        WAIT_BACKOFF,
        DECLINE_NOT_RECOVERABLE,
        DECLINE_ALREADY_REBUILT,
        DECLINE_BUDGET_EXHAUSTED
    }

    public record RebuildFacts(
            int deviceId,
            String devicePath,
            long attachmentEpoch,
            long streamId,
            FailureKind failureKind,
            boolean exclusiveEnabled,
            boolean deviceAttachedAndPermitted,
            boolean routeQuarantined,
            boolean nativeDolbyBypass,
            boolean streamRetiredForDisable,
            boolean hostPlaying,
            boolean closeInProgress) {}

    private record AttachmentKey(int deviceId, String path, long epoch) {}

    private record FailedStream(long streamId, FailureKind kind) {}

    private record WindowState(
            AttachmentKey attachment,
            int rebuildsInWindow,
            long windowStartNs,
            long lastRebuildNs,
            long lastRebuiltStreamId,
            long closeWaitStreamId,
            long closeWaitStartNs,
            long stableSinceNs,
            long stableHead) {

        static WindowState fresh(AttachmentKey key) {
            return new WindowState(key, 0, 0L, 0L, 0L, 0L, 0L, 0L, -1L);
        }

        WindowState withCounts(int count, long startNs) {
            return new WindowState(
                    attachment, count, startNs, lastRebuildNs, lastRebuiltStreamId,
                    closeWaitStreamId, closeWaitStartNs, stableSinceNs, stableHead);
        }

        WindowState withCloseWait(long streamId, long startNs) {
            return new WindowState(
                    attachment, rebuildsInWindow, windowStartNs, lastRebuildNs, lastRebuiltStreamId,
                    streamId, startNs, stableSinceNs, stableHead);
        }

        WindowState clearCloseWait() {
            if (closeWaitStreamId == 0L && closeWaitStartNs == 0L) return this;
            return withCloseWait(0L, 0L);
        }

        WindowState withStable(int count, long winStartNs, long sinceNs, long head) {
            return new WindowState(
                    attachment, count, winStartNs, lastRebuildNs, lastRebuiltStreamId,
                    closeWaitStreamId, closeWaitStartNs, sinceNs, head);
        }
    }

    private WindowState window;
    private FailedStream lastFailure;
    private long nextStreamId = 1L;

    public long nextStreamId() {
        return nextStreamId++;
    }

    public int rebuildsInWindow() {
        return window == null ? 0 : window.rebuildsInWindow;
    }

    public void reset() {
        window = null;
        lastFailure = null;
    }

    public void observeAttachment(int deviceId, String path, long epoch) {
        AttachmentKey key = new AttachmentKey(deviceId, path, epoch);
        if (window != null && !Objects.equals(window.attachment, key)) {
            window = WindowState.fresh(key);
        }
    }

    public void recordFailure(long streamId, FailureKind kind) {
        if (streamId <= 0L) return;
        FailureKind normalized = kind == null ? FailureKind.NON_RECOVERABLE : kind;
        if (lastFailure != null && lastFailure.streamId == streamId
                && lastFailure.kind == FailureKind.NON_RECOVERABLE) {
            return;
        }
        lastFailure = new FailedStream(streamId, normalized);
    }

    public FailureKind failureKindFor(
            long streamId, boolean streamFailed, boolean streamReady, boolean streamDetached) {
        if (!streamFailed || streamId <= 0L) return FailureKind.NONE;
        if (streamDetached) return FailureKind.NON_RECOVERABLE;
        if (lastFailure != null && lastFailure.streamId == streamId) {
            return lastFailure.kind;
        }
        return streamReady ? FailureKind.TRANSPORT_ERROR : FailureKind.NON_RECOVERABLE;
    }

    public static FailureKind classifyNativeTerminalFailure(
            String nativeAction, boolean reportValid, boolean deviceOnline) {
        if (!reportValid || !deviceOnline || "StopPreserveIntent".equals(nativeAction)) {
            return FailureKind.NON_RECOVERABLE;
        }
        if ("FreshOpen".equals(nativeAction)) return FailureKind.FRESH_OPEN_BLOCKED;
        if ("SameHandleRearm".equals(nativeAction)) return FailureKind.SAME_HANDLE_REARM_FAILED;
        return FailureKind.TRANSPORT_ERROR;
    }

    public void observeConfirmedProgress(int deviceId, String path, long epoch, long head, long nowNs) {
        if (head <= 0L) return;
        AttachmentKey key = new AttachmentKey(deviceId, path, epoch);
        WindowState cur = window != null && Objects.equals(window.attachment, key)
                ? window : WindowState.fresh(key);
        if (cur.stableHead < 0L || cur.stableSinceNs == 0L || head < cur.stableHead) {
            window = cur.withStable(cur.rebuildsInWindow, cur.windowStartNs, nowNs, head);
            return;
        }
        if (head == cur.stableHead) {
            window = cur;
            return;
        }
        if (nowNs >= cur.stableSinceNs && nowNs - cur.stableSinceNs >= STABLE_RESET_NS) {
            window = cur.withStable(0, 0L, nowNs, head);
        } else {
            window = cur.withStable(cur.rebuildsInWindow, cur.windowStartNs, cur.stableSinceNs, head);
        }
    }

    public Decision evaluateAndClaimRebuild(RebuildFacts facts, long nowNs) {
        if (facts == null
                || !facts.exclusiveEnabled()
                || !facts.deviceAttachedAndPermitted()
                || facts.routeQuarantined()
                || facts.nativeDolbyBypass()
                || facts.streamRetiredForDisable()
                || !facts.hostPlaying()
                || facts.streamId() <= 0L
                || facts.failureKind() == null
                || !facts.failureKind().recoverable()) {
            return Decision.DECLINE_NOT_RECOVERABLE;
        }

        AttachmentKey key = new AttachmentKey(facts.deviceId(), facts.devicePath(), facts.attachmentEpoch());
        WindowState cur = window != null && Objects.equals(window.attachment, key)
                ? window : WindowState.fresh(key);

        if (cur.lastRebuiltStreamId == facts.streamId()) {
            window = cur;
            return Decision.DECLINE_ALREADY_REBUILT;
        }

        int used = cur.rebuildsInWindow;
        long winStart = cur.windowStartNs;
        if (used > 0 && nowNs >= winStart && nowNs - winStart >= WINDOW_NS) {
            used = 0;
            winStart = 0L;
        }

        if (used >= MAX_REBUILDS_PER_WINDOW) {
            window = cur.withCounts(used, winStart);
            return Decision.DECLINE_BUDGET_EXHAUSTED;
        }

        if (facts.closeInProgress()) {
            long waitStart = cur.closeWaitStreamId == facts.streamId() ? cur.closeWaitStartNs : nowNs;
            if (nowNs >= waitStart && nowNs - waitStart >= MAX_CLOSE_WAIT_NS) {
                window = cur.withCounts(used, winStart).withCloseWait(facts.streamId(), waitStart);
                return Decision.DECLINE_NOT_RECOVERABLE;
            }
            window = cur.withCounts(used, winStart).withCloseWait(facts.streamId(), waitStart);
            return Decision.WAIT_CLOSE;
        }

        if (cur.lastRebuildNs > 0L && nowNs >= cur.lastRebuildNs && nowNs - cur.lastRebuildNs < MIN_BACKOFF_NS) {
            window = cur.withCounts(used, winStart).clearCloseWait();
            return Decision.WAIT_BACKOFF;
        }

        int nextUsed = used + 1;
        long nextWinStart = used == 0 ? nowNs : winStart;
        window = new WindowState(key, nextUsed, nextWinStart, nowNs, facts.streamId(), 0L, 0L, 0L, -1L);
        return Decision.REBUILD_HOST_TRACK;
    }
}
