package com.excent.audioenhancer.selection.model;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Pure JVM bounded cache of preloaded periods, stale host period markers, and recent decoder
 * formats used by {@code PlaybackSession}.
 */
public final class SelectionPeriodCache<P, F> {
    public record PeriodKey(long queueId, long windowSeq) {}

    /** Identity is per invocation, even when the host reuses a key. A session change
     * on a different item does not invalidate a pass for this queue entry. */
    public record Preload(PeriodKey key, String track) {}
    private final LinkedHashMap<PeriodKey, Preload> pending = new LinkedHashMap<>();

    public Preload begin(long queue, long window, String track) {
        PeriodKey key = new PeriodKey(queue, window);
        Preload pass = new Preload(key, track);
        pending.remove(key);
        pending.put(key, pass);
        if (pending.size() > maxPrepared) pending.remove(pending.keySet().iterator().next());
        return pass;
    }

    public boolean pending(Preload pass) {
        return pass != null && pending.get(pass.key) == pass;
    }

    public void retire(long queue) {
        pending.keySet().removeIf(key -> key.queueId == queue);
    }

    public void cancelPending() { pending.clear(); }

    public boolean accepts(Preload pass, boolean sameSession, long activeQueue, long activeWindow,
                           String activeTrack, boolean unclaimed) {
        if (!pending(pass)) return false;
        if (pass.key.queueId != activeQueue) return true;
        if (sameSession) return pass.key.windowSeq != activeWindow; // future repeat
        // Host advanced before selection finished. Never replace a bound window or a user's pin.
        if (!unclaimed || activeWindow != Long.MIN_VALUE || pass.key.windowSeq < 0
                || pass.track.isEmpty() || activeTrack != null && !pass.track.equals(activeTrack)) return false;
        for (Preload other : pending.values()) {
            if (other != pass && other.key.queueId == activeQueue) return false;
        }
        return true;
    }

    private final int maxPrepared;
    private final int maxRecent;
    private final LinkedHashMap<PeriodKey, P> prepared = new LinkedHashMap<>();
    private final LinkedHashSet<PeriodKey> stale = new LinkedHashSet<>();
    private final LinkedHashMap<Long, F> recent = new LinkedHashMap<>();

    public SelectionPeriodCache(int maxPrepared, int maxRecent) {
        this.maxPrepared = maxPrepared;
        this.maxRecent = maxRecent;
    }

    public void clearAll() {
        pending.clear();
        prepared.clear();
        stale.clear();
        recent.clear();
    }

    public void putPrepared(PeriodKey key, P entry) {
        pending.remove(key);
        stale.remove(key);
        prepared.remove(key);
        prepared.put(key, entry);
        while (prepared.size() > maxPrepared) {
            prepared.remove(prepared.keySet().iterator().next());
        }
    }

    public void markStale(PeriodKey key) {
        stale.add(key);
        while (stale.size() > maxPrepared) {
            stale.remove(stale.iterator().next());
        }
    }

    public boolean isStale(PeriodKey key) {
        return stale.contains(key);
    }

    public boolean removeStale(PeriodKey key) {
        return stale.remove(key);
    }

    public void putRecentFormat(long queueId, F format) {
        recent.remove(queueId);
        recent.put(queueId, format);
        while (recent.size() > maxRecent) {
            recent.remove(recent.keySet().iterator().next());
        }
    }

    public F recentFormat(long queueId) {
        return recent.get(queueId);
    }

    public P findPrepared(long queueId, long preferredWindowSeq, long unsetWindowSeq) {
        P latest = null;
        for (var entry : prepared.entrySet()) {
            PeriodKey key = entry.getKey();
            if (key.queueId() != queueId) continue;
            if (preferredWindowSeq != unsetWindowSeq && key.windowSeq() == preferredWindowSeq) {
                return entry.getValue();
            }
            latest = entry.getValue();
        }
        return latest;
    }

    public P findPreparedExcluding(long queueId, long excludedWindowSeq, long unsetWindowSeq) {
        if (excludedWindowSeq == unsetWindowSeq) return null;
        P latest = null;
        for (var entry : prepared.entrySet()) {
            PeriodKey key = entry.getKey();
            if (key.queueId() == queueId && key.windowSeq() != excludedWindowSeq) {
                latest = entry.getValue();
            }
        }
        return latest;
    }

    public Set<Long> windowSeqsForQueue(long queueId, long activeWindowSeq, long unsetWindowSeq) {
        Set<Long> out = new HashSet<>();
        if (activeWindowSeq != unsetWindowSeq) out.add(activeWindowSeq);
        for (PeriodKey key : prepared.keySet()) {
            if (key.queueId() == queueId) out.add(key.windowSeq());
        }
        return out;
    }
}
