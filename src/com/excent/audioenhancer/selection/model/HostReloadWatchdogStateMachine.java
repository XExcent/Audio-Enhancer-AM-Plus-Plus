package com.excent.audioenhancer.selection.model;

/**
 * Pure JVM watchdog ownership state machine for pending host track reloads.
 *
 * <p>Guarantees an older or superseded reload request can never cancel or overwrite a newer
 * request's 15-second timeout watchdog, and ensures confirmation, cancellation, and timeout
 * expiration act strictly on their matching {@code (sessionId, reloadToken, queueId, timerId)}.
 */
public final class HostReloadWatchdogStateMachine {
    public record Armed(long sessionId, long reloadToken, long queueId, long timerId) {
        public boolean matchesRequest(long sid, long token, long qid) {
            return sessionId == sid && reloadToken == token && queueId == qid;
        }
    }

    public record ArmDecision(boolean armedNewTimer, long cancelTimerId, long startTimerId) {}

    private long nextTimerId;
    private Armed current;

    public Armed current() {
        return current;
    }

    public boolean isArmed() {
        return current != null;
    }

    /**
     * Attempts to arm the watchdog for {@code (sessionId, reloadToken, queueId)}.
     *
     * <p>Never cancels an existing watchdog when the incoming request is not current or is
     * strictly older within the same session.
     */
    public ArmDecision arm(long sessionId, long reloadToken, long queueId, boolean requestIsCurrent) {
        if (!requestIsCurrent || sessionId <= 0L || reloadToken <= 0L || queueId < 0L) {
            return new ArmDecision(false, 0L, 0L);
        }
        Armed existing = current;
        if (existing != null) {
            if (existing.matchesRequest(sessionId, reloadToken, queueId)) {
                return new ArmDecision(false, 0L, 0L);
            }
            if (existing.sessionId() == sessionId && reloadToken < existing.reloadToken()) {
                return new ArmDecision(false, 0L, 0L);
            }
        }
        long cancelId = existing != null ? existing.timerId() : 0L;
        long startId = ++nextTimerId;
        current = new Armed(sessionId, reloadToken, queueId, startId);
        return new ArmDecision(true, cancelId, startId);
    }

    /** Cancels the currently armed timer only if it is no longer current in the session. */
    public long cancelIfNotCurrent(boolean currentArmedIsValid) {
        Armed existing = current;
        if (existing == null || currentArmedIsValid) {
            return 0L;
        }
        current = null;
        return existing.timerId();
    }

    /** Cancels the armed timer only if it matches the exact specified reload token. */
    public long cancelMatching(long sessionId, long reloadToken, long queueId) {
        Armed existing = current;
        if (existing == null || !existing.matchesRequest(sessionId, reloadToken, queueId)) {
            return 0L;
        }
        current = null;
        return existing.timerId();
    }

    /**
     * Handles a fired watchdog callback. Returns {@code true} only if the callback belongs to
     * the currently armed timer, clearing it so no stale timeout can disturb a newer reload.
     */
    public boolean onTimeoutFired(long timerId, long sessionId, long reloadToken, long queueId) {
        Armed existing = current;
        if (existing == null
                || existing.timerId() != timerId
                || !existing.matchesRequest(sessionId, reloadToken, queueId)) {
            return false;
        }
        current = null;
        return true;
    }

    /** Unconditionally clears the watchdog during full teardown ({@code close()}). */
    public long cancelAll() {
        Armed existing = current;
        if (existing == null) {
            return 0L;
        }
        current = null;
        return existing.timerId();
    }
}
