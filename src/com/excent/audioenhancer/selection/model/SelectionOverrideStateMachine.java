package com.excent.audioenhancer.selection.model;

import com.excent.audioenhancer.Mode;
import com.excent.audioenhancer.selection.model.SpatialTakeoverStateMachine.Choice;

/** Per-play host decisions. All calls are serialized by the session lock. */
public final class SelectionOverrideStateMachine implements SelectionTypes {
    private record Reload(long token, boolean switching, OverrideSnapshot rollback) {}
    private record Guard(boolean enabled, boolean forced, Mode target, long token, Pin prior) {}
    private record Correction(long session, long epoch) {}

    private static final Pin NATIVE = new Pin(ControlMode.NATIVE, null, 0);
    private Pin pin = NATIVE;
    private Observed observed = new Observed(ControlMode.NATIVE, false, null);
    private Reload reload = new Reload(0, false, null);
    private Guard guard = new Guard(false, false, null, -1, null);
    private Correction correction = new Correction(0, -1);
    private long decisionGeneration;

    public ControlMode overrideState() { return pin.kind(); }
    public Mode manualMode() { return pin.mode(); }
    public int manualRateHz() { return pin.rateHz(); }
    public ControlMode controlMode() { return observed.control(); }
    public boolean automaticApplied() { return observed.automatic(); }
    public Mode automaticMode() { return observed.mode(); }
    public boolean switching() { return reload.switching(); }
    public boolean awaiting() { return reload.rollback() != null; }
    public long token() { return reload.token(); }
    public boolean current(long token) { return awaiting() && token == token(); }
    public boolean sing() { return guard.enabled(); }
    public boolean forced() { return guard.forced(); }
    public Mode target() { return guard.target(); }
    public boolean singReload(long token) { return guard.token() == token; }

    public void newDecision() { decisionGeneration++; }
    public boolean corrected(long session) {
        return correction.session() == session && correction.epoch() == decisionGeneration;
    }

    public void correct(long session, OverrideSnapshot rollback) {
        correction = new Correction(session, decisionGeneration);
        begin(rollback);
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

    public void confirm() { reload = new Reload(token(), switching(), null); }
    public void settled() { reload = new Reload(token(), false, reload.rollback()); }

    public void dropPin() {
        pin = NATIVE;
        observed = new Observed(ControlMode.NATIVE, automaticApplied(), automaticMode());
    }

    // Every issuance, even an immediate pin, supersedes the previous token.
    public long begin(OverrideSnapshot rollback) {
        reload = new Reload(token() + 1, rollback != null, rollback);
        return token();
    }

    public long select(Mode mode, int rate, OverrideSnapshot rollback) {
        pin = new Pin(mode == null ? ControlMode.NATIVE_BYPASS : ControlMode.MANUAL, mode, rate);
        observe(pin.kind(), false, null);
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

    public void restorePin() {
        if (guard.prior() != null) pin = guard.prior();
        clearTarget();
    }

    public void reset() {
        pin = NATIVE;
        observe(ControlMode.NATIVE, false, null);
        reload = new Reload(token(), false, null);
        clearTarget();
    }

    public void rollback(OverrideSnapshot previous) {
        pin = previous.pin();
        observed = previous.observed();
        reload = new Reload(token(), false, null);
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
    }
}
