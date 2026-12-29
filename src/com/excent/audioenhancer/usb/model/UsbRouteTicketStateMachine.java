package com.excent.audioenhancer.usb.model;

/**
 * Pure JVM per-AudioTrack admission, conflict, and deferred-play state machine.
 *
 * <p>Preserves a temporarily blocked {@code play()} intent on an eligible USB exclusive
 * track while a late-discovered legacy platform track is releasing, while ensuring
 * {@code pause()}, {@code stop()}, {@code release()}, revocation, or route generation
 * changes immediately cancel that deferred intent.
 */
public final class UsbRouteTicketStateMachine implements UsbRouteTypes {
    public enum Kind { UNDECIDED, PLATFORM, CONTROLLED }

    private record State(
            long generation,
            Mode mode,
            Kind kind,
            boolean blocked,
            boolean released,
            boolean initializedObserved,
            boolean mayOwnPcm,
            boolean lateOwner,
            boolean deferredPlay) {}

    private State state;
    private int inFlight;

    public UsbRouteTicketStateMachine(
            long generation,
            Mode mode,
            boolean blocked,
            boolean mayOwnPcm,
            boolean initializedObserved) {
        this.state = new State(
                generation,
                mode,
                Kind.UNDECIDED,
                blocked,
                false,
                initializedObserved,
                mayOwnPcm,
                false,
                false);
    }

    public long generation() { return state.generation(); }
    public Mode mode() { return state.mode(); }
    public Kind kind() { return state.kind(); }
    public boolean blocked() { return state.blocked(); }
    public boolean released() { return state.released(); }
    public boolean initializedObserved() { return state.initializedObserved(); }
    public boolean mayOwnPcm() { return state.mayOwnPcm(); }
    public boolean lateOwner() { return state.lateOwner(); }
    public boolean deferredPlay() { return state.deferredPlay(); }
    public int inFlight() { return inFlight; }

    public boolean ownsResources(boolean hasRawPlatformLease) {
        return inFlight != 0 || !state.released() && (state.mayOwnPcm() || hasRawPlatformLease);
    }

    public void setKind(Kind kind) {
        state = new State(state.generation(), state.mode(), kind, state.blocked(), state.released(),
                state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(), state.deferredPlay());
    }

    public void observeInitialized(boolean initialized) {
        if (!initialized || state.initializedObserved()) return;
        state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                true, state.mayOwnPcm(), state.lateOwner(), state.deferredPlay());
    }

    public void markMayOwnPcm() {
        if (state.mayOwnPcm()) return;
        state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                state.initializedObserved(), true, state.lateOwner(), state.deferredPlay());
    }

    public void markLateOwner() {
        if (state.lateOwner()) return;
        state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                state.initializedObserved(), state.mayOwnPcm(), true, false);
    }

    public void revokeAdmission() {
        state = new State(state.generation(), state.mode(), state.kind(), true, state.released(),
                state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(), false);
    }

    public void unblockCommittedPending(long token, boolean hasRawPlatformLease) {
        if (state.generation() == token && !ownsResources(hasRawPlatformLease) && !state.released()) {
            state = new State(state.generation(), state.mode(), state.kind(), false, false,
                    state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(), state.deferredPlay());
        }
    }

    public void markReleased() {
        state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), true,
                state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(), false);
    }

    public void onControl(String method) {
        if ("pause".equals(method) || "stop".equals(method)) {
            if (state.deferredPlay()) {
                state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                        state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(), false);
            }
        }
    }

    /**
     * Records a deferred play intent when an eligible EXCLUSIVE controlled track is
     * temporarily blocked solely because an incompatible legacy owner has not released yet.
     *
     * @return {@code true} if the caller should set {@code pending.play = true} instead.
     */
    public boolean recordConflictingPlay(
            boolean hasPending,
            boolean managed,
            Phase phase,
            long currentGeneration,
            Kind resolvedKind) {
        if (state.blocked() || state.released() || state.mode() != Mode.EXCLUSIVE
                || phase != Phase.STABLE || state.generation() != currentGeneration
                || resolvedKind != Kind.CONTROLLED) {
            return false;
        }
        if (hasPending) {
            return true;
        }
        if (managed) {
            state = new State(state.generation(), state.mode(), state.kind(), false, false,
                    state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(), true);
        }
        return false;
    }

    /**
     * Enters an admitted play or write call, atomically consuming any valid deferred play
     * intent so the first post-release write restores playback without requiring a second {@code play()}.
     */
    public boolean enter(Kind resolvedKind, boolean isPlayCall, boolean hasPending, long currentGeneration) {
        boolean resumeDeferred = !isPlayCall && state.deferredPlay()
                && !state.blocked() && !state.released()
                && state.generation() == currentGeneration;
        boolean nextMayOwnPcm = state.mayOwnPcm() || !hasPending;
        state = new State(state.generation(), state.mode(), resolvedKind, state.blocked(), state.released(),
                state.initializedObserved(), nextMayOwnPcm, state.lateOwner(), false);
        inFlight++;
        return resumeDeferred;
    }

    public void leave() {
        if (inFlight <= 0) {
            throw new IllegalStateException("Unbalanced leave on USB route ticket");
        }
        inFlight--;
    }
}
