package com.excent.audioenhancer;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * One exact DAC connection and direct-output lease's level, owned by the USB
 * control lane. A system index is an observation, not the DAC's level. The
 * platform's numeric broadcast contains no originating route; only matching,
 * fresh adjacent events on an already established route may step up one level.
 */
final class UsbVolume {
    interface SystemVolume {
        Reading read();
        void write(int index, BooleanSupplier current);
        default void write(int index, Reading expected, BooleanSupplier current) { write(index, current); }
    }

    static final class Reading {
        final Object route;
        final String target;
        final int min, max, index;
        final boolean mute, writable;

        Reading(long route, String target, int min, int max, int index, boolean mute) {
            this(route == 0 ? null : Long.valueOf(route), target, min, max, index, mute, true);
        }
        Reading(Object route, String target, int min, int max, int index, boolean mute) {
            this(route, target, min, max, index, mute, true);
        }
        Reading(Object route, String target, int min, int max, int index, boolean mute, boolean writable) {
            this.route = route;
            this.target = target;
            this.min = min;
            this.max = max;
            this.index = index;
            this.mute = mute || index == 0;
            this.writable = writable;
        }

        boolean usable() {
            // A boolean or extremely coarse media scale would make its first
            // nonzero index effectively loud/full-scale. Use independent control.
            return route != null && min == 0 && max >= 5 && index >= min && index <= max;
        }

        boolean samePhysicalRoute(Reading other) {
            return other != null && java.util.Objects.equals(route, other.route)
                    && min == other.min && max == other.max;
        }
        boolean sameRoute(Reading other) {
            return samePhysicalRoute(other) && writable == other.writable;
        }

        int level() { return mute ? 0 : index; }
    }

    static final class View {
        final Object token;
        final int value, max;
        // following uses the observed system scale. verified means matching
        // system index on the exact writable USB route, not just a relative link.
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
            return new View(token, level, max, following, verified && level == value, muted || level == 0, target);
        }

        float ratio() { return muted ? 0f : (float) value / max; }

        boolean matches(View v) {
            return v != null && token == v.token && value == v.value && max == v.max
                    && following == v.following && verified == v.verified && muted == v.muted;
        }
    }

    /** Receipt-time correlation only; this is NOT a trusted originating route. */
    static final class Step {
        final View origin;
        final int previous, current;
        final long receivedNs;
        Step(View origin, int previous, int current, long receivedNs) {
            this.origin = origin;
            this.previous = previous;
            this.current = current;
            this.receivedNs = receivedNs;
        }
    }

    private static final int LOCAL_MAX = 100;
    private static final long MAX_STEP_AGE_NS = 350_000_000L;
    private static final long MIN_UP_STEP_NS = 100_000_000L;
    private final LongSupplier clock;
    private long lease = Long.MIN_VALUE;
    private int value, max = LOCAL_MAX;
    private boolean initialized, pendingFirstProof, muteIntent, previousSystemMute, writeSuppressed;
    private Reading last;
    private long lastIncreaseNs = Long.MIN_VALUE;
    private long observedMediaEpoch = Long.MIN_VALUE;
    private boolean mediaRouteInvalidated;
    private Object token = new Object();

    UsbVolume() { this(System::nanoTime); }
    UsbVolume(LongSupplier clock) { this.clock = clock; }

    /** New AudioTrack ticket, not necessarily a new physical output lease. */
    void beginTrack(long newLease) { beginTrack(newLease, false); }
    void beginTrack(long newLease, boolean committedUserMute) {
        token = new Object(); // Never carry an old slider/mailbox receipt to a successor.
        if (newLease == lease) {
            // A successful explicit mute on the actual draining tail is also
            // the user's intent for its same-lease successor.
            if (committedUserMute) { value = 0; muteIntent = true; pendingFirstProof = false; }
            return;
        }
        // A user explicitly muted the DAC output; a replacement attachment
        // may inherit that user intent, never a previous device's high level.
        muteIntent = committedUserMute;
        lease = newLease;
        initialized = false;
        pendingFirstProof = false;
        previousSystemMute = writeSuppressed = false;
        value = 0;
        max = LOCAL_MAX;
        last = null;
        lastIncreaseNs = Long.MIN_VALUE;
        observedMediaEpoch = Long.MIN_VALUE;
        mediaRouteInvalidated = false;
        // Only the actually committed user mute persists into a true new lease;
        // an inferred unknown-route zero is not a durable preference.
    }

    /** The physical controller already owns this observation epoch. Even if
     * both media-route reads are unknown, an observed route change invalidates
     * old local UI gestures; do not deduce identity from two null snapshots. */
    void observeMediaEpoch(long epoch) {
        if (observedMediaEpoch != Long.MIN_VALUE && observedMediaEpoch != epoch && initialized) {
            mediaRouteInvalidated = true;
            token = new Object();
        }
        observedMediaEpoch = epoch;
    }

    private static boolean usable(Reading r) { return r != null && r.usable(); }
    private static boolean knownMuteAndRoute(Reading r) {
        return r != null && r.route != null && r.max > 0
                && r.index >= r.min && r.index <= r.max;
    }
    private static Reading read(SystemVolume system) {
        try { return system.read(); }
        catch (RuntimeException | LinkageError ignored) { return null; }
    }

    // Tail is output already owned by the old track. Only lower; never adopt
    // new route indices or permit a new track to turn the tail up.
    int tailCeiling(Reading now) {
        if (now != null && now.mute) {
            // Pending startup was already zero: an actual observed mute
            // ends that automatic budget even if no tail gain write is needed.
            if (pendingFirstProof) { pendingFirstProof = false; muteIntent = true; }
            return 0;
        }
        if (!usable(now) || !now.samePhysicalRoute(last)) return Integer.MAX_VALUE;
        return Math.max(0, value - Math.max(0, last.level() - now.level()));
    }

    /** Only the actual successful native tail gain update may lower the
     * remembered level. If its same-route system observation contributed,
     * consume that numeric baseline once so the successor doesn't subtract it
     * again. No old tail command can elevate any future lease. */
    void retainTailAttenuation(View applied, Reading observed) {
        if (applied == null || applied.token != token || applied.max != max
                || applied.value < 0 || applied.value > value) return;
        value = applied.value;
        if (value == 0) muteIntent = true;
        if (usable(observed) && observed.samePhysicalRoute(last)) {
            // Draining can be read-only while the same actual route is still
            // the future scale. Preserve the write-authority distinction:
            // the successor must obtain a fresh actual writable proof itself.
            last = new Reading(last.route, last.target, last.min, last.max,
                    observed.index, observed.mute, last.writable);
            previousSystemMute = observed.mute;
        }
    }

    private View view() {
        boolean following = usable(last);
        boolean aligned = following && last.writable && !writeSuppressed && last.level() == value;
        return new View(token, value, max, following, aligned, value == 0,
                following ? last.target : "");
    }

    /** New route means new control baseline. Retain a mute, and never raise the
     * old fractional level merely because the media route/scale changed. */
    private void changeRoute(Reading now) {
        int nextMax = usable(now) ? now.max : LOCAL_MAX;
        value = Math.min(1, (int)(1L * value * nextMax / max));
        max = nextMax;
        if (!knownMuteAndRoute(now) || now.mute || muteIntent) value = 0;
        if (value == 0) muteIntent = true;
        token = new Object();
        writeSuppressed = false;
        lastIncreaseNs = Long.MIN_VALUE;
        last = usable(now) ? now : null;
        previousSystemMute = now != null && now.mute;
    }

    private void initialize(Reading now) {
        // First nonzero step, not the saved absolute Android volume. If Android
        // cannot identify its route/mute safely, stay muted until explicit
        // control. A known but excessively coarse scale uses an independent step.
        max = usable(now) ? now.max : LOCAL_MAX;
        // If even mute/readback is unavailable, do not override a possibly
        // muted user. An explicit current DAC slider can recover from zero.
        boolean actualMute = muteIntent || now != null && now.mute;
        boolean known = knownMuteAndRoute(now);
        value = actualMute || !known ? 0 : 1;
        // An unproven startup is provisionally zero, not a user/system mute
        // preference. Its first trustworthy unmuted observation can spend
        // exactly one first-step initialization, once in this lease.
        pendingFirstProof = !known && !actualMute;
        muteIntent = actualMute;
        last = usable(now) ? now : null;
        previousSystemMute = now != null && now.mute;
        initialized = true;
    }

    /** Try an exact, currently observed writable USB route only. A false/ignored
     * write or changed route is not a receipt and will never authorize a jump. */
    private boolean tryWrite(SystemVolume system, Reading before, int requested, BooleanSupplier current) {
        if (!current.getAsBoolean()) return false;
        boolean wrote = false;
        try {
            system.write(requested, before, current);
            wrote = true;
        } catch (RuntimeException | LinkageError refused) { /* no blind retry */ }
        Reading after = read(system);
        if (!current.getAsBoolean()) return false;
        if (!usable(after) || !after.sameRoute(before)) {
            changeRoute(after);
            return false;
        }
        if (wrote && after.level() == requested) {
            value = requested;
            muteIntent = value == 0;
            last = after;
            previousSystemMute = after.mute;
            writeSuppressed = false;
            return true;
        }
        // A failed system write never turns the DAC up. A later explicit drag
        // can control it locally; relative system key steps remain bounded.
        value = Math.min(requested, Math.max(0, value - Math.max(0, before.level() - after.level())));
        if (after.mute) value = 0;
        if (value == 0) muteIntent = true;
        last = after;
        previousSystemMute = after.mute;
        writeSuppressed = true;
        return true;
    }

    private boolean freshAdjacentStep(Step step, Reading now) {
        if (step == null || step.origin == null || step.origin.token != token
                || !usable(now) || !now.sameRoute(last) || now.mute
                || last.index != step.previous || now.index != step.current
                || step.current != step.previous + 1) return false;
        long time = clock.getAsLong();
        long age = time - step.receivedNs;
        // A raw event can still be an old route event delivered now. Matching
        // the current baseline cannot prove its origin, hence bounded +1 only.
        // Consume a suppressed event's observed baseline too, not a burst debt.
        if (age < 0 || age > MAX_STEP_AGE_NS
                || lastIncreaseNs != Long.MIN_VALUE && time - lastIncreaseNs < MIN_UP_STEP_NS)
            return false;
        lastIncreaseNs = time;
        return true;
    }

    View update(SystemVolume system, View gesture, int index, BooleanSupplier current) {
        return update(system, gesture, index, current, null);
    }

    /** Called after verified direct physical output setup, and subsequently by
     * the existing lane. System events are optional, no periodic poll can raise. */
    View update(SystemVolume system, View gesture, int index, BooleanSupplier current, Step step) {
        if (!current.getAsBoolean()) return null;
        Reading now = read(system);
        if (!current.getAsBoolean()) return null;
        // A current explicit zero wins over the first unmuted route
        // observation. Keep its exact local scale/token for the real commit;
        // the next observation reconciles the route without lifting this zero.
        // observeMediaEpoch already invalidates any cross-epoch gesture.
        if (pendingFirstProof && gesture != null && gesture.token == token
                && gesture.max == max && index == 0) {
            pendingFirstProof = mediaRouteInvalidated = false;
            value = 0;
            muteIntent = true;
            return current.getAsBoolean() ? view() : null;
        }
        if (!initialized || pendingFirstProof && (knownMuteAndRoute(now) || now != null && now.mute)) {
            if (initialized) token = new Object(); // no gesture from the provisional unknown route
            mediaRouteInvalidated = false;
            initialize(now);
            // Either the first gated prepare, or the one deferred first
            // proof after provisional silence. Never inherit a high saved
            // index. Only exact writable DAC media may be synchronized.
            if (value == 1 && usable(now) && now.writable && now.index > 1
                    && !tryWrite(system, now, 1, current) && !current.getAsBoolean()) return null;
            return current.getAsBoolean() ? view() : null;
        }
        if (pendingFirstProof) {
            // Still unknown: a valid explicit USB-only gesture may unlock
            // (or mute) this output and ends the deferred automatic start.
            // Observation-epoch invalidation already rotated the token.
            mediaRouteInvalidated = false;
            if (gesture != null && gesture.token == token && gesture.max == max
                    && index >= 0 && index <= max && current.getAsBoolean()) {
                pendingFirstProof = false;
                value = index;
                muteIntent = value == 0;
            }
            return current.getAsBoolean() ? view() : null;
        }

        boolean same = usable(now) && now.sameRoute(last);
        if (mediaRouteInvalidated || !same && (usable(now) || usable(last))) {
            mediaRouteInvalidated = false;
            changeRoute(now); // Also makes a delivered old gesture/step stale.
        } else {
            if (now != null && now.mute && !previousSystemMute) {
                value = 0;
                muteIntent = true;
            } else if (same && now.level() < last.level()) {
                value = Math.max(0, value - (last.level() - now.level()));
                if (value == 0) muteIntent = true;
            } else if (gesture == null && freshAdjacentStep(step, now)) {
                value = Math.min(max, value + 1);
                if (value > 0) muteIntent = false;
            }
            last = usable(now) ? now : null;
            previousSystemMute = now != null && now.mute;
        }

        if (gesture == null || gesture.token != token || gesture.max != max || index < 0 || index > max)
            return current.getAsBoolean() ? view() : null;
        if (!current.getAsBoolean()) return null;
        // System volume output is device-scoped only by the verified route check.
        // For other routes/unknown failures use an explicit local USB adjustment.
        if (usable(now) && now.writable && !writeSuppressed) {
            if (now.level() == index) {
                value = index;
                muteIntent = value == 0;
            } else if (!tryWrite(system, now, index, current) && !current.getAsBoolean()) {
                return null;
            }
        } else {
            value = index;
            muteIntent = value == 0;
        }
        return current.getAsBoolean() ? view() : null;
    }
}
