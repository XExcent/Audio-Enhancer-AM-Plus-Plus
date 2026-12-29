package com.excent.audioenhancer.selection.model;

/** Companion commands have their own sequence, independent of host reload tokens.
 * The session owns sequence allocation and passes it in under its lock. */
public final class SpatialTakeoverStateMachine {
    public record Choice(boolean manual, boolean failed) {}
    public enum Receipt { IGNORED, CLEARED, ACTIVE, FAILED }

    private long exitCommand = -1;
    private boolean manual, pending, failed;

    public void clear() {
        exitCommand = -1;
        manual = pending = failed = false;
    }

    public void requestSpatial() {
        clear();
        manual = pending = true;
    }

    public void singChanged(boolean enabled) { pending = manual && !enabled; }
    public boolean manual() { return manual; }
    public boolean pending() { return pending; }
    public boolean failedSpatial() { return failed; }
    public long pendingSpatialCommand(long command, boolean sing) {
        return manual && pending && !sing ? command : -1;
    }

    public Receipt acknowledgeSpatial(boolean ready, boolean sing, long ack, long command,
                                      boolean sameTrack, boolean active, String phase) {
        if (!manual) return Receipt.IGNORED;
        if (!ready) {
            clear();
            return Receipt.CLEARED;
        }
        if (sing || ack < command || !sameTrack) return Receipt.IGNORED;
        // A later route loss can still fail an already acknowledged command.
        if ("FAILED".equals(phase)) {
            clear();
            failed = true;
            return Receipt.FAILED;
        }
        if (!pending || !active || !"ACTIVE".equals(phase)) return Receipt.IGNORED;
        pending = false;
        return Receipt.ACTIVE;
    }

    public boolean expireSpatial(long expected, long session, long cmd, long current, boolean sing) {
        if (cmd < 0 || session != expected || pendingSpatialCommand(current, sing) != cmd) return false;
        clear();
        failed = true;
        return true;
    }

    public void exit(long command) {
        clear();
        exitCommand = command;
    }

    public void forgetExit() { exitCommand = -1; }
    public Choice choice() { return new Choice(manual, failed); }

    public Choice capture(long command, Choice previous) {
        return exitCommand == command ? previous : choice();
    }

    /** Returns true only when the adapter must issue a new companion request. */
    public boolean restore(long command, Choice prior, boolean allowed, boolean sing) {
        if (exitCommand != command) return false;
        forgetExit();
        failed = prior.failed();
        if (!prior.manual() || !allowed) return false;
        manual = true;
        pending = !sing;
        return true;
    }
}
