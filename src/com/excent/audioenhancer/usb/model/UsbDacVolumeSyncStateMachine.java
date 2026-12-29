package com.excent.audioenhancer.usb.model;

import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RememberedVolume;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RestoreDecision;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Pure JVM storage synchronization and per-DAC fault-isolation state machine.
 *
 * <p>Distinguishes missing, successfully loaded, and unreadable disk states so a temporary
 * read failure never overwrites existing records on disk; isolates write failures to the
 * failing DAC without wiping other DACs; and retains per-key tombstones for failed
 * lowering/mute writes so stale louder gains are stripped on the next writable flush.
 */
public final class UsbDacVolumeSyncStateMachine {
    public enum LoadStatus {
        MISSING,
        LOADED,
        FAILED
    }

    public record CommitPlan(
            boolean needsDiskReload,
            boolean refused,
            Map<String, RememberedVolume> snapshotToSave) {}

    private final UsbDacVolumeMemoryStateMachine persisted = new UsbDacVolumeMemoryStateMachine();
    private final Set<String> tombstones = new LinkedHashSet<>();
    private boolean diskSynced;

    public boolean diskSynced() {
        return diskSynced;
    }

    public boolean hasPendingTombstones() {
        return !tombstones.isEmpty();
    }

    public Set<String> tombstonesSnapshot() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(tombstones));
    }

    public boolean onDiskLoaded(LoadStatus status, Map<String, RememberedVolume> entries) {
        if (status == null || status == LoadStatus.FAILED) {
            return false;
        }
        diskSynced = true;
        persisted.loadEntries(entries);
        return true;
    }

    public void onDiskReadFailed() {
        diskSynced = false;
    }

    public RestoreDecision resolveInitialLevel(
            DacIdentity identity,
            int currentMax,
            boolean routeAndMuteKnown,
            boolean userOrSystemMuted,
            boolean rememberEnabled,
            boolean capAt60Percent) {
        if (identity != null && tombstones.contains(identity.storageKey())) {
            return UsbDacVolumeMemoryStateMachine.unseenDecision(
                    currentMax, routeAndMuteKnown, userOrSystemMuted);
        }
        return persisted.resolveInitialLevel(
                identity, currentMax, routeAndMuteKnown, userOrSystemMuted, rememberEnabled, capAt60Percent);
    }

    /**
     * Plans a disk-backed commit for one DAC. Always strips any previously tombstoned stale
     * high-volume keys before producing the snapshot to write. Refuses to produce a write
     * snapshot while {@link #diskSynced()} is {@code false}.
     */
    public CommitPlan stageCommit(
            DacIdentity identity,
            CommitSource source,
            boolean rememberEnabled,
            boolean verifiedOwner,
            int value,
            int max,
            boolean muted,
            long nowMs) {
        if (!rememberEnabled || identity == null || !verifiedOwner
                || source == null || source == CommitSource.AUTOMATIC_OR_SYSTEM) {
            return new CommitPlan(false, true, null);
        }
        if (source == CommitSource.EXPLICIT_TAIL_MUTE && (value != 0 || !muted)) {
            return new CommitPlan(false, true, null);
        }
        if (RememberedVolume.ofOrNull(value, max, muted, nowMs, identity.displayName()) == null) {
            return new CommitPlan(false, true, null);
        }
        if (!diskSynced) {
            return new CommitPlan(true, true, null);
        }
        UsbDacVolumeMemoryStateMachine staged = buildSanitizedBase();
        boolean updated = staged.recordUserCommittedVolume(
                identity, source, true, true, value, max, muted, nowMs);
        if (!updated) {
            return new CommitPlan(false, true, null);
        }
        return new CommitPlan(false, false, staged.snapshot());
    }

    /**
     * Produces a snapshot stripping all pending tombstones when storage is synchronized and
     * tombstones are waiting to be flushed, or {@code null} if nothing needs flushing.
     */
    public Map<String, RememberedVolume> stageTombstoneFlush() {
        if (!diskSynced || tombstones.isEmpty()) {
            return null;
        }
        return buildSanitizedBase().snapshot();
    }

    public void onSaveSucceeded(Map<String, RememberedVolume> savedSnapshot) {
        diskSynced = true;
        persisted.loadEntries(savedSnapshot);
        tombstones.clear();
    }

    /**
     * Records a failed write for one DAC without corrupting other DACs' entries.
     *
     * @return {@code true} only when this DAC was the sole persisted entry on a synchronized
     *         store and the caller may safely delete the store file as an immediate fail-safe
     *         purge for a failed lowering/mute write.
     */
    public boolean onSaveFailed(DacIdentity identity, int value, int max, boolean muted) {
        if (identity == null) {
            return false;
        }
        RememberedVolume previous = persisted.lookup(identity);
        boolean loweredOrMuted = previous != null
                && UsbDacVolumeMemoryStateMachine.isStrictlyLower(value, max, muted, previous);
        if (loweredOrMuted) {
            tombstones.add(identity.storageKey());
            return diskSynced && persisted.count() == 1 && previous != null;
        }
        if (!diskSynced && muted) {
            // Even when disk was unreadable at startup, an explicit mute that failed to save
            // must block any louder record for this DAC once disk becomes readable again.
            tombstones.add(identity.storageKey());
        }
        return false;
    }

    public void onWholeFilePurged() {
        diskSynced = true;
        persisted.clear();
        tombstones.clear();
    }

    public int onClearSucceeded() {
        diskSynced = true;
        int removed = persisted.clear();
        tombstones.clear();
        return removed;
    }

    public int rememberedCount() {
        return persisted.count();
    }

    public RememberedVolume lookupEffective(DacIdentity identity) {
        if (identity == null || tombstones.contains(identity.storageKey())) {
            return null;
        }
        return persisted.lookup(identity);
    }

    private UsbDacVolumeMemoryStateMachine buildSanitizedBase() {
        Map<String, RememberedVolume> clean = new LinkedHashMap<>();
        for (Map.Entry<String, RememberedVolume> entry : persisted.snapshot().entrySet()) {
            if (!tombstones.contains(entry.getKey())) {
                clean.put(entry.getKey(), entry.getValue());
            }
        }
        UsbDacVolumeMemoryStateMachine staged = new UsbDacVolumeMemoryStateMachine();
        staged.loadEntries(clean);
        return staged;
    }
}
