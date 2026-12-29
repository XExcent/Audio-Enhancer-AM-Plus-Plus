package com.excent.audioenhancer.sing.model;

import java.util.Collection;
import java.util.LinkedHashSet;

/**
 * Pure JVM multi-controller AutoMix / crossfade lock and Sing priority gate.
 *
 * <p>Tracks each active fade controller independently by monotonic ID so a second controller's
 * reset or error can never unlock Sing while another controller is still actively fading, and
 * gates new-plan priority suppression strictly on proven owner association.
 */
public final class SingFadeGateStateMachine {
    public static final int MAX_ACTIVE_CONTROLS = 64;

    private final LinkedHashSet<Long> activeControls = new LinkedHashSet<>();
    private long generation;

    public boolean isActive() {
        return !activeControls.isEmpty();
    }

    public int activeCount() {
        return activeControls.size();
    }

    public boolean owns(long controlId) {
        return controlId > 0L && activeControls.contains(controlId);
    }

    public long generation() {
        return generation;
    }

    /**
     * Records an observed phase for {@code controlId}.
     *
     * @return {@code true} iff aggregate {@link #isActive()} changed.
     */
    public boolean onPhaseObserved(long controlId, boolean phaseActive) {
        if (controlId <= 0L) return false;
        if (!phaseActive) return removeControl(controlId);
        boolean wasActive = isActive();
        activeControls.remove(controlId);
        activeControls.add(controlId);
        while (activeControls.size() > MAX_ACTIVE_CONTROLS) {
            activeControls.remove(activeControls.iterator().next());
        }
        if (!wasActive) {
            generation++;
            return true;
        }
        return false;
    }

    public boolean onResetOrError(long controlId) {
        return removeControl(controlId);
    }

    public boolean cancelControl(long controlId) {
        return removeControl(controlId);
    }

    public boolean cancelAll() {
        if (activeControls.isEmpty()) return false;
        activeControls.clear();
        return true;
    }

    public boolean pruneMissing(Collection<Long> liveIds) {
        if (activeControls.isEmpty()) return false;
        if (liveIds == null || liveIds.isEmpty()) {
            activeControls.clear();
            return true;
        }
        activeControls.retainAll(liveIds);
        return activeControls.isEmpty();
    }

    /**
     * Pure decision on whether to decline a freshly planned native fade.
     * Never suppresses an already-active fade, an already-planned/computed transition,
     * or any controller not proven to belong to the active Sing owner.
     */
    public boolean shouldDeclineNewFade(
            boolean priorityEnabled,
            boolean ownerMatched,
            boolean phaseIdle,
            boolean transitionPlanned,
            boolean computeJobStarted) {
        return priorityEnabled
                && !isActive()
                && ownerMatched
                && phaseIdle
                && !transitionPlanned
                && !computeJobStarted;
    }

    private boolean removeControl(long controlId) {
        if (controlId <= 0L || !activeControls.remove(controlId)) return false;
        return activeControls.isEmpty();
    }
}
