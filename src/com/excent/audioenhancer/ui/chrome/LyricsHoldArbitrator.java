package com.excent.audioenhancer.ui.chrome;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;

/**
 * Pure reference-counted lease-set arbitrator for the Apple Music lyrics controls auto-hide fade
 * timer.
 *
 * <p>Replaces ad-hoc per-view nullable fields with a single {@link HoldSlot} lease table: as long
 * as at least one slot holds a live token, the host fade timer remains paused; only when the last
 * slot releases does the arbitrator emit {@link TimerEffect#RESTART_FADE_TIMER}.
 *
 * <p>100% pure JVM domain logic (zero Android View, Handler, or reflection dependencies).
 */
public final class LyricsHoldArbitrator<T> {
    public enum HoldSlot {
        TRANSLATION_POPUP,
        SING_SLIDER_DRAG,
        QUALITY_MENU,
        SING_BADGE_GLOW
    }

    public enum TimerEffect {
        NONE,
        PAUSE_FADE_TIMER,
        RESTART_FADE_TIMER
    }

    public record Transition<T>(
            TimerEffect timerEffect,
            List<T> newlyWatched,
            List<T> unwatched) {
        public Transition {
            Objects.requireNonNull(timerEffect, "timerEffect");
            newlyWatched = newlyWatched.isEmpty() ? List.of() : List.copyOf(newlyWatched);
            unwatched = unwatched.isEmpty() ? List.of() : List.copyOf(unwatched);
        }
    }

    private final EnumMap<HoldSlot, T> activeLeases = new EnumMap<>(HoldSlot.class);

    public boolean isHeld() {
        return !activeLeases.isEmpty();
    }

    public T tokenFor(HoldSlot slot) {
        return activeLeases.get(slot);
    }

    /** Acquire or replace the lease token for {@code slot} (or release it if {@code token == null}). */
    public Transition<T> setSlot(HoldSlot slot, T token, boolean restartWhenEmpty) {
        Objects.requireNonNull(slot, "slot");
        T previous = activeLeases.get(slot);
        // A translation tap can finish without opening a popup. Re-evaluate the timer
        // even if that slot was already empty, respecting any other active leases.
        if (previous == token && (token != null || !restartWhenEmpty)) {
            return new Transition<>(TimerEffect.NONE, List.of(), List.of());
        }
        List<T> unwatched = new ArrayList<>(1);
        List<T> watched = new ArrayList<>(1);
        if (previous != null) {
            activeLeases.remove(slot);
            if (!containsIdentity(previous)) {
                unwatched.add(previous);
            }
        }
        if (token != null) {
            boolean alreadyWatched = containsIdentity(token);
            activeLeases.put(slot, token);
            if (!alreadyWatched) {
                watched.add(token);
            }
        }
        TimerEffect effect;
        if (isHeld()) {
            effect = TimerEffect.PAUSE_FADE_TIMER;
        } else {
            effect = restartWhenEmpty ? TimerEffect.RESTART_FADE_TIMER : TimerEffect.NONE;
        }
        return new Transition<>(effect, watched, unwatched);
    }

    /** Update the Sing badge glow hold slot. */
    public Transition<T> updateSingGlow(T badge, boolean visible) {
        Objects.requireNonNull(badge, "badge");
        if (!visible) {
            if (activeLeases.get(HoldSlot.SING_BADGE_GLOW) == badge) {
                return releaseToken(badge);
            }
            return new Transition<>(TimerEffect.NONE, List.of(), List.of());
        }
        return setSlot(HoldSlot.SING_BADGE_GLOW, badge, false);
    }

    /** Release any slot(s) currently bound to the exact {@code token} reference. */
    public Transition<T> releaseToken(T token) {
        if (token == null) {
            return new Transition<>(TimerEffect.NONE, List.of(), List.of());
        }
        boolean removedAny = false;
        for (HoldSlot slot : HoldSlot.values()) {
            if (activeLeases.get(slot) == token) {
                activeLeases.remove(slot);
                removedAny = true;
            }
        }
        if (!removedAny) {
            return new Transition<>(TimerEffect.NONE, List.of(), List.of());
        }
        TimerEffect effect = isHeld() ? TimerEffect.NONE : TimerEffect.RESTART_FADE_TIMER;
        return new Transition<>(effect, List.of(), List.of(token));
    }

    /** Release optional "keep lyrics controls" slots (translation popup &amp; Sing slider drag). */
    public Transition<T> clearOptionalExtras() {
        List<T> unwatched = new ArrayList<>(2);
        boolean removed = false;
        for (HoldSlot slot : new HoldSlot[] {HoldSlot.TRANSLATION_POPUP, HoldSlot.SING_SLIDER_DRAG}) {
            T prev = activeLeases.remove(slot);
            if (prev != null) {
                removed = true;
                if (!containsIdentity(prev) && !containsIdentity(unwatched, prev)) {
                    unwatched.add(prev);
                }
            }
        }
        if (!removed) {
            return new Transition<>(TimerEffect.NONE, List.of(), List.of());
        }
        TimerEffect effect = isHeld() ? TimerEffect.NONE : TimerEffect.RESTART_FADE_TIMER;
        return new Transition<>(effect, List.of(), unwatched);
    }

    /** Called when the host lyrics fragment re-arms its fade timer internally. */
    public TimerEffect onHostTimerStarted() {
        return isHeld() ? TimerEffect.PAUSE_FADE_TIMER : TimerEffect.NONE;
    }

    /** Clear all held slots (e.g., when fragment pauses/unbinds or module closes). */
    public Transition<T> clearAll(boolean resumeHostTimer) {
        if (activeLeases.isEmpty()) {
            return new Transition<>(TimerEffect.NONE, List.of(), List.of());
        }
        List<T> unwatched = new ArrayList<>(activeLeases.size());
        for (T tok : activeLeases.values()) {
            if (tok != null && !containsIdentity(unwatched, tok)) {
                unwatched.add(tok);
            }
        }
        activeLeases.clear();
        TimerEffect effect = resumeHostTimer ? TimerEffect.RESTART_FADE_TIMER : TimerEffect.NONE;
        return new Transition<>(effect, List.of(), Collections.unmodifiableList(unwatched));
    }

    private boolean containsIdentity(T candidate) {
        for (T value : activeLeases.values()) {
            if (value == candidate) return true;
        }
        return false;
    }

    private static <T> boolean containsIdentity(List<T> list, T candidate) {
        for (T item : list) {
            if (item == candidate) return true;
        }
        return false;
    }
}
