package com.excent.audioenhancer.selection.model;

import com.excent.audioenhancer.Mode;
import com.excent.audioenhancer.selection.model.SpatialTakeoverStateMachine.Choice;
import java.util.Set;

/** Per-play host decisions. All calls are serialized by the session lock. */
public final class SelectionOverrideStateMachine implements SelectionTypes {
    public enum ReloadStage {
        NONE,
        QUEUED,
        SOURCE_REPLACED
    }

    private record Reload(
            long token,
            boolean switching,
            OverrideSnapshot rollback,
            ReloadStage stage,
            Set<Long> excludedWindowSeqs,
            long claimedWindowSeq) {}

    private record Guard(boolean enabled, boolean forced, Mode target, long token, Pin prior) {}
    private record Correction(long session, long epoch, long token) {}
    private record UsbCorrection(long session, long windowSeq, long policyEpoch, long token) {}

    private static final Pin NATIVE = new Pin(ControlMode.NATIVE, null, 0);
    private static final long UNSET_WINDOW = Long.MIN_VALUE;

    private Pin pin = NATIVE;
    private Observed observed = new Observed(ControlMode.NATIVE, false, null);
    private Reload reload = new Reload(0, false, null, ReloadStage.NONE, Set.of(), UNSET_WINDOW);
    private Guard guard = new Guard(false, false, null, -1, null);
    private Correction correction;
    private UsbCorrection usbCorrection;
    private long decisionGeneration;

    public ControlMode overrideState() { return pin.kind(); }
    public Mode manualMode() { return pin.mode(); }
    public int manualRateHz() { return pin.rateHz(); }
    public ControlMode controlMode() { return observed.control(); }
    public boolean automaticApplied() { return observed.automatic(); }
    public Mode automaticMode() { return observed.mode(); }
    public boolean switching() { return reload.switching(); }
    public boolean awaiting() { return reload.rollback() != null; }
    public ReloadStage reloadStage() { return reload.stage(); }
    public boolean awaitingSourceReplacement() {
        return reload.rollback() != null && reload.stage() == ReloadStage.SOURCE_REPLACED;
    }
    public long token() { return reload.token(); }
    public boolean current(long token) { return awaiting() && token == token(); }
    public boolean sing() { return guard.enabled(); }
    public boolean forced() { return guard.forced(); }
    public Mode target() { return guard.target(); }
    public boolean singReload(long token) { return guard.token() == token; }

    public void newDecision() { decisionGeneration++; }
    public boolean corrected(long session) {
        return correction != null && correction.session() == session && correction.epoch() == decisionGeneration;
    }

    public boolean usbCorrected(long session, long windowSeq, long policyEpoch) {
        return usbCorrection != null && usbCorrection.session() == session
                && usbCorrection.windowSeq() == windowSeq
                && usbCorrection.policyEpoch() == policyEpoch;
    }

    public void correct(long session, OverrideSnapshot rollback) {
        correction = new Correction(session, decisionGeneration, begin(rollback));
    }

    public long beginUsbCorrection(long session, long windowSeq, long policyEpoch, OverrideSnapshot rollback) {
        usbCorrection = new UsbCorrection(session, windowSeq, policyEpoch, begin(rollback));
        return token();
    }

    /** Only a pre-commit cancellation refunds the claim. Return whether to restore a stale period. */
    public boolean refundQueuedCorrection() {
        if (reload.stage() != ReloadStage.QUEUED) return false;
        if (usbCorrection != null && usbCorrection.token() == token()) usbCorrection = null;
        if (correction == null || correction.token() != token()) return false;
        correction = null;
        return true;
    }

    public OverrideSnapshot snapshot(Choice spatial) { return new OverrideSnapshot(pin, observed, spatial); }

    public OverrideSnapshot capture(SpatialTakeoverStateMachine spatial, long command) {
        if (!awaiting()) return snapshot(spatial.choice());
        OverrideSnapshot stable = reload.rollback();
        return new OverrideSnapshot(stable.pin(), stable.observed(), spatial.capture(command, stable.spatial()));
    }

    public void observe(ControlMode control, boolean automatic, Mode mode) {
        observed = new Observed(control, automatic, automatic ? mode : null);
    }

    public void selected(ControlMode control, boolean automatic, Mode mode) {
        observe(control, automatic, mode);
        if (control != ControlMode.MANUAL && pin.kind() == ControlMode.MANUAL) pin = NATIVE;
    }

    /**
     * Marks a queued host reload as having actually replaced the host MediaSource, locking out
     * any pre-existing window sequences from hijacking reload confirmation.
     */
    public boolean markSourceReplaced(long token, Set<Long> priorWindowSeqs) {
        if (!current(token) || reload.stage() != ReloadStage.QUEUED) return false;
        Set<Long> excluded = priorWindowSeqs == null || priorWindowSeqs.isEmpty()
                ? Set.of()
                : Set.copyOf(priorWindowSeqs);
        reload = new Reload(
                reload.token(),
                reload.switching(),
                reload.rollback(),
                ReloadStage.SOURCE_REPLACED,
                excluded,
                UNSET_WINDOW);
        return true;
    }

    public boolean canAdmitReplacementPeriod(long windowSeq, boolean fromPreReplacementTimeline) {
        return awaitingSourceReplacement()
                && !fromPreReplacementTimeline
                && !reload.excludedWindowSeqs().contains(windowSeq)
                && (reload.claimedWindowSeq() == UNSET_WINDOW || reload.claimedWindowSeq() == windowSeq);
    }

    public void claimReplacementWindow(long windowSeq) {
        if (!awaitingSourceReplacement() || reload.claimedWindowSeq() != UNSET_WINDOW) return;
        reload = new Reload(
                reload.token(),
                reload.switching(),
                reload.rollback(),
                reload.stage(),
                reload.excludedWindowSeqs(),
                windowSeq);
    }

    public void releaseReplacementWindow(long token, long windowSeq) {
        if (!current(token) || reload.stage() != ReloadStage.SOURCE_REPLACED) return;
        if (reload.claimedWindowSeq() == windowSeq) {
            reload = new Reload(
                    reload.token(),
                    reload.switching(),
                    reload.rollback(),
                    reload.stage(),
                    reload.excludedWindowSeqs(),
                    UNSET_WINDOW);
        }
    }

    public boolean canConfirm(long token, long windowSeq) {
        return current(token)
                && reload.stage() == ReloadStage.SOURCE_REPLACED
                && !reload.excludedWindowSeqs().contains(windowSeq)
                && (reload.claimedWindowSeq() == UNSET_WINDOW || reload.claimedWindowSeq() == windowSeq);
    }

    public void confirm() {
        reload = new Reload(token(), switching(), null, ReloadStage.NONE, Set.of(), UNSET_WINDOW);
    }

    public void settled() {
        reload = new Reload(
                token(),
                false,
                reload.rollback(),
                reload.stage(),
                reload.excludedWindowSeqs(),
                reload.claimedWindowSeq());
    }

    private static boolean allowedPin(Pin p, boolean automatic, boolean interactive) {
        if (p == null || p.kind() == ControlMode.NATIVE) return true;
        if (!interactive) return false;
        return p.kind() != ControlMode.NATIVE_BYPASS || automatic;
    }

    /**
     * Level-triggered configuration reconciliation: clears the active pin, any Sing-saved
     * prior pin, and any in-flight reload rollback pin no longer permitted by configuration.
     */
    public boolean reconcilePolicy(boolean automatic, boolean interactive) {
        boolean changed = false;
        if (!allowedPin(pin, automatic, interactive)) {
            pin = NATIVE;
            observed = new Observed(ControlMode.NATIVE, automaticApplied(), automaticMode());
            begin(null);
            changed = true;
        }
        if (guard.prior() != null && !allowedPin(guard.prior(), automatic, interactive)) {
            guard = new Guard(sing(), forced(), target(), guard.token(), null);
            changed = true;
        }
        if (reload.rollback() != null && !allowedPin(reload.rollback().pin(), automatic, interactive)) {
            OverrideSnapshot rb = reload.rollback();
            Observed cleanObs = new Observed(ControlMode.NATIVE, rb.observed().automatic(), rb.observed().mode());
            reload = new Reload(
                    reload.token(),
                    reload.switching(),
                    new OverrideSnapshot(NATIVE, cleanObs, rb.spatial()),
                    reload.stage(),
                    reload.excludedWindowSeqs(),
                    reload.claimedWindowSeq());
            changed = true;
        }
        return changed;
    }

    public void dropPin() {
        pin = NATIVE;
        observed = new Observed(ControlMode.NATIVE, automaticApplied(), automaticMode());
        guard = new Guard(sing(), forced(), target(), guard.token(), null);
    }

    // Every issuance, even an immediate pin, supersedes the previous token.
    public long begin(OverrideSnapshot rollback) {
        reload = new Reload(
                token() + 1,
                rollback != null,
                rollback,
                rollback != null ? ReloadStage.QUEUED : ReloadStage.NONE,
                Set.of(),
                UNSET_WINDOW);
        return token();
    }

    public long select(Mode mode, int rate, OverrideSnapshot rollback) {
        pin = new Pin(mode == null ? ControlMode.NATIVE_BYPASS : ControlMode.MANUAL, mode, rate);
        observe(pin.kind(), false, null);
        guard = new Guard(sing(), forced(), target(), guard.token(), null);
        return begin(rollback);
    }

    public void changeSing(boolean enable) {
        if (sing() != enable) newDecision();
        guard = new Guard(enable, forced(), target(), guard.token(), guard.prior());
    }

    public void clearTarget() { guard = new Guard(sing(), false, null, guard.token(), null); }
    public void markForced() { guard = new Guard(sing(), true, target(), guard.token(), guard.prior()); }
    public long forceStereo(Mode mode, OverrideSnapshot rollback) {
        long token = begin(rollback);
        guard = new Guard(sing(), true, mode, token, rollback.pin());
        return token;
    }

    public void cancelSingReload() {
        if (singReload(token()) && awaiting()) begin(null);
    }

    public void restorePin() { restorePin(true, true); }

    public void restorePin(boolean automatic, boolean interactive) {
        if (guard.prior() != null && allowedPin(guard.prior(), automatic, interactive)) {
            pin = guard.prior();
        }
        clearTarget();
    }

    public void reset() {
        pin = NATIVE;
        observe(ControlMode.NATIVE, false, null);
        reload = new Reload(token(), false, null, ReloadStage.NONE, Set.of(), UNSET_WINDOW);
        clearTarget();
    }

    public void rollback(OverrideSnapshot previous) {
        pin = previous.pin();
        observed = previous.observed();
        reload = new Reload(token(), false, null, ReloadStage.NONE, Set.of(), UNSET_WINDOW);
    }

    private void supersede() {
        begin(null);
        guard = new Guard(sing(), forced(), target(), -1, guard.prior());
    }

    public void invalidate() {
        newDecision();
        if (!awaiting()) return;
        rollback(reload.rollback());
        supersede();
    }

    public void expire() {
        supersede();
        pin = NATIVE;
        observe(ControlMode.NATIVE, false, null);
        guard = new Guard(sing(), forced(), target(), -1, null);
    }

    /**
     * Expires an unconfirmed reload. When a Sing stereo switch times out, rollback matches
     * explicit reload failure: restore the pre-Sing pin/observed policy (subject to current
     * configuration) so the user's manual selection on the still-playing Dolby track is preserved.
     *
     * @return {@code true} if the expired reload belonged to a Sing stereo switch.
     */
    public boolean expire(long token, boolean automatic, boolean interactive) {
        boolean wasSing = singReload(token);
        if (wasSing && reload.rollback() != null) {
            rollback(reload.rollback());
            reconcilePolicy(automatic, interactive);
            guard = new Guard(sing(), false, null, -1, null);
            return true;
        }
        expire();
        return wasSing;
    }
}
