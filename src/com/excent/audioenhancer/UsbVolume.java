package com.excent.audioenhancer;

import java.util.function.BooleanSupplier;

/**
 * One device's volume state, owned by the USB control worker. No Android calls on the
 * audio/UI threads. Only an explicit gesture may write to Android; never echo a poll.
 */
final class UsbVolume {
    interface SystemVolume {
        Reading read();
        void write(int index, BooleanSupplier current);
    }

    static final class Reading {
        final long route;
        final String target;
        final int min, max, index;
        final boolean mute;

        Reading(long route, String target, int min, int max, int index, boolean mute) {
            this.route = route;
            this.target = target;
            this.min = min;
            this.max = max;
            this.index = index;
            this.mute = mute || index == 0;
        }

        boolean usable() {
            // A nonzero minimum cannot map a USB mute to a safe, reversible stream index.
            return route != 0 && min == 0 && max > min && index >= min && index <= max;
        }

        boolean sameRoute(Reading other) {
            return other != null && route == other.route && min == other.min && max == other.max;
        }

        int level() { return mute ? 0 : index; }
    }

    static final class View {
        final Object token;
        final int value, max;
        final boolean following, verified, muted;
        final String target;

        private View(Object token, int value, int max, boolean following,
                     boolean verified, boolean muted, String target) {
            this.token = token;
            this.value = value;
            this.max = max;
            this.following = following;
            this.verified = verified;
            this.muted = muted;
            this.target = target;
        }

        View attenuated(int index) {
            int level = Math.max(0, Math.min(index, value));
            return new View(token, level, max, following, verified, muted || level == 0, target);
        }

        float ratio() { return muted ? 0f : (float) value / max; }

        boolean matches(View v) {
            return v != null && token == v.token && value == v.value && max == v.max
                    && following == v.following && verified == v.verified && muted == v.muted;
        }
    }

    private static final int SAFE_START = 20;
    private int local = SAFE_START; // Percent, kept only until this DAC disconnects.
    private boolean independent, localGesture, verified, muted, sampled;
    private Reading last;
    private boolean following;
    private Object token = new Object();

    void newSession() {
        token = new Object(); // Supersede a pending drag even on a same-device resume.
    }

    // During drain the lane must not adopt another route's saved volume or
    // move a hardware control. Only the original, followed scale can attenuate.
    int tailCeiling(Reading reading) {
        if (reading == null) return Integer.MAX_VALUE;
        if (reading.mute) return 0;
        return following && reading.usable() && reading.sameRoute(last) ? reading.level() : Integer.MAX_VALUE;
    }

    private static Reading read(SystemVolume system) {
        try {
            return system.read();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void observe(Reading now, boolean acknowledged) {
        boolean usable = now != null && now.usable();
        boolean same = usable && now.sameRoute(last);
        if (now != null) muted = now.mute;
        if (!same && (last != null || usable)) {
            token = new Object();
            verified = false;
        }
        // A route switch or a fixed-volume path can report a *different* saved level
        // (often maximum). Never amplify on that observation alone. A subsequent
        // change on the same route is a real signal, not a stale broadcast payload.
        boolean changed = same && now.level() != last.level();
        boolean noIncrease = usable && 100L * now.level() <= (long) local * now.max;
        boolean safe = usable && (acknowledged || (now.level() == now.max
                ? same && following && last.level() > 0
                : (same && following) || noIncrease || !sampled || changed));
        boolean next = safe && !independent;
        if (next != following) token = new Object();
        if (next) local = (int) (100L * now.level() / now.max);
        else if (following && local == 100) local = SAFE_START;
        if (!next) verified = false;
        following = next;
        last = usable ? now : null;
        sampled = true;
    }

    private View view() {
        if (following) return new View(token, last.level(), last.max, true, verified, muted, last.target);
        return new View(token, local, 100, false, false, muted, "");
    }

    /** Returns null for a cancelled run. Callers also recheck before USB I/O and publication. */
    View update(SystemVolume system, View gesture, int index, BooleanSupplier current) {
        if (!current.getAsBoolean()) return null;
        // Once explicitly adjusted as independent, a fixed/muted system route is
        // not the DAC's mute switch. Its broadcasts must not undo the user's choice.
        Reading before = localGesture ? null : read(system);
        if (!current.getAsBoolean()) return null;
        if (!localGesture) observe(before, false);
        if (gesture == null || token != gesture.token || index < 0 || index > gesture.max) {
            return view();
        }
        if (!following) {
            local = index;
            independent = localGesture = true;
            muted = index == 0;
            return view();
        }
        if (index == before.level()) return view();

        boolean wrote = false;
        try {
            if (!current.getAsBoolean()) return null;
            system.write(index, current);
            wrote = true;
        } catch (RuntimeException refused) {
            // DND, policy or AppOps. Never retry a system write from a callback.
        }
        Reading after = read(system);
        if (!current.getAsBoolean()) return null;
        if (wrote && after != null && after.usable() && after.sameRoute(before)
                && after.level() == index) {
            observe(after, true);
            verified = following;
        } else {
            // Including silently ignored/clamped writes. Do not jump past a system limit.
            // Subsequent gestures are explicitly local; late echoes cannot overwrite them.
            local = Math.min(local, (int) (100L * index / gesture.max));
            if (after != null) {
                muted = after.mute;
                if (after.usable()) local = Math.min(local, (int) (100L * after.level() / after.max));
            }
            independent = true;
            following = verified = false;
            token = new Object();
            last = after != null && after.usable() ? after : null;
        }
        return view();
    }
}
