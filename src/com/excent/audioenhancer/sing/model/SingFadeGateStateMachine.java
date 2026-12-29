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
    private record Starts(long first, int depth) {}
    private final java.util.Map<Long, Starts> starts = new java.util.HashMap<>();
    private long nextMic;
    private long mic;
    private long sequence;
    private final java.util.Map<Long, Long> observations = new java.util.HashMap<>();

    /** Sample host facts outside the owner lock and commit only the newest sample for this ID. */
    public long beginObservation(long id) {
        observations.put(id, ++sequence);
        return sequence;
    }

    public boolean isCurrentObservation(long id, long stamp) {
        return stamp > 0 && observations.getOrDefault(id, 0L) == stamp;
    }

    public boolean canRecheck(long id) { return owns(id) && !starts.containsKey(id); }

    /** Pair host entry and return, including nested calls. A query never grants a start. */
    public void beginStart(long id) {
        if (id > 0) {
            observations.remove(id);
            starts.merge(id, new Starts(++sequence, 1), (batch, added) -> new Starts(batch.first(), batch.depth() + 1));
        }
    }

    public void endStart(long id) { endStart(id, sequence); }

    public void endStart(long id, long sample) {
        Starts batch = starts.get(id);
        if (batch == null || batch.first() > sample) return;
        if (batch.depth() == 1) starts.remove(id);
        else starts.put(id, new Starts(batch.first(), batch.depth() - 1));
    }

    public long reserveMic() { return reserveMic(0); }

    /** Unknown ownership conservatively covers every in-flight host call. */
    public long reserveMic(long owner) {
        if (mic != 0 || isActive() || (owner > 0 ? starts.containsKey(owner) : !starts.isEmpty())) return 0;
        return mic = ++nextMic;
    }

    public boolean micReserved() { return mic != 0; }
    public boolean holdsMic(long ticket) { return ticket != 0 && ticket == mic; }
    public void releaseMic(long ticket) { if (holdsMic(ticket)) mic = 0; }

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
        mic = 0; // Observed external start wins even when a hook overrode the eligibility result.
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
        observations.remove(controlId);
        return removeControl(controlId);
    }

    public boolean cancelControl(long controlId) {
        starts.remove(controlId);
        return onResetOrError(controlId);
    }

    public boolean cancelAll() {
        mic = 0;
        observations.clear();
        starts.clear();
        if (activeControls.isEmpty()) return false;
        activeControls.clear();
        return true;
    }

    public boolean pruneMissing(Collection<Long> liveIds) {
        if (liveIds == null) observations.clear(); else observations.keySet().retainAll(liveIds);
        if (liveIds == null) starts.clear(); else starts.keySet().retainAll(liveIds);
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
