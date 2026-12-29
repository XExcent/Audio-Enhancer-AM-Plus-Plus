package com.excent.audioenhancer.selection.model;

import com.excent.audioenhancer.Mode;

/** Immutable contract shared by the session and its selection decisions. */
public interface SelectionTypes {
    enum ControlMode { NATIVE, AUTOMATIC, MANUAL, NATIVE_BYPASS }

    record Pin(ControlMode kind, Mode mode, int rateHz) {}
    record Observed(ControlMode control, boolean automatic, Mode mode) {}
    record OverrideSnapshot(Pin pin, Observed observed, SpatialTakeoverStateMachine.Choice spatial) {}
}
