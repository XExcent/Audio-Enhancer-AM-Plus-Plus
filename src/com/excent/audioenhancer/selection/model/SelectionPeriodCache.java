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
        prepared.clear();
        stale.clear();
        recent.clear();
    }

    public void putPrepared(PeriodKey key, P entry) {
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
