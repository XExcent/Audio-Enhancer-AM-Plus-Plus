package com.excent.audioenhancer.ui.chrome;

import java.util.HashSet;
import java.util.Set;

/** The adapter serializes transitions and executes timers and notifications.
 * Visible native animations hold independent leases beyond the fallback timer. */
public final class SingBadgeAvoidanceStateMachine {
    public enum Transition { RESTORE_IMMEDIATE, FADE_OUT, HOLD_HIDDEN, FADE_IN }
    public record State(boolean enabled, boolean active, Transition transition, long sequence) {}
    private final Set<Object> glowing = new HashSet<>();
    private volatile State state = new State(false, false, Transition.RESTORE_IMMEDIATE, 0);

    public State state() { return state; }

    private boolean change(boolean enabled, boolean active, Transition transition) {
        state = new State(enabled, active, transition, state.sequence() + 1);
        return true;
    }

    public boolean nativeGlow(Object token, boolean visible) {
        if (visible) return glowing.add(token) && !state.active()
                && change(false, true, Transition.HOLD_HIDDEN);
        return glowing.remove(token) && restore(Transition.FADE_IN);
    }

    public boolean modeChanged(boolean enabled) {
        if (enabled) return !state.enabled() && change(true, true, Transition.FADE_OUT);
        return state.active() && change(false, true, Transition.HOLD_HIDDEN);
    }

    private boolean restore(Transition transition) {
        return !state.enabled() && state.active() && glowing.isEmpty() && change(false, false, transition);
    }

    public boolean seek() { return restore(Transition.RESTORE_IMMEDIATE); }
    public boolean cooldown(long sequence) {
        return sequence == state.sequence() && restore(Transition.FADE_IN);
    }

    public boolean reset() {
        glowing.clear();
        boolean changed = state.active();
        state = new State(false, false, Transition.RESTORE_IMMEDIATE, state.sequence() + (changed ? 1 : 0));
        return changed;
    }
}
