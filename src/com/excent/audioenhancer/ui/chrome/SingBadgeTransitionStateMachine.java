package com.excent.audioenhancer.ui.chrome;

import java.util.HashSet;
import java.util.Set;

/**
 * Pure JVM state machine faithfully modeling the iOS 17.7 (21H16) {@code SingIndicatorView}
 * lifecycle inside the shared Now Playing / Lyrics quality-badge slot.
 *
 * <p>Lifecycle stages (verified against {@code MusicApplication.framework}):
 * <ol>
 *   <li>{@link Phase#YIELDING}: Optional serial wait (&le; 250 ms) while a visible sibling quality
 *       badge shrinks ({@code 1.0 -> 0.9}, spring {@code m=1, k=300, c=40}) and fades to 0
 *       ({@code cubic-bezier(0.75, 0, 0.25, 1)}). Skipped immediately when no quality badge is visible.</li>
 *   <li>{@link Phase#SWEEPING} ({@code 0..3000 ms}): Root alpha springs {@code 0 -> 1}
 *       ({@code m=1, k=40, c=12}) while the feathered white sweep crosses {@code (-L, 0) -> (0, 0)}
 *       with {@code cubic-bezier(0.75, 0, 0.25, 1)} and glyph mask shadow opacity {@code 0.6}.</li>
 *   <li>{@link Phase#DECAYING} ({@code 3000..5000 ms}): Sweep opacity decays {@code 1 -> 0} and
 *       mask shadow opacity decays {@code 0.6 -> 0} in parallel using {@code cubic-bezier(0.75, 0, 0.25, 1)}.</li>
 *   <li>{@link Phase#STEADY} ({@code >= 5000 ms}): The exact same glyph persists at {@code rootAlpha=1},
 *       {@code rootScale=1}, {@code sweepAlpha=0}, {@code shadowOpacity=0} with zero frame callbacks.</li>
 *   <li>{@link Phase#EXITING} ({@code 0..250 ms}): Shrinks {@code 1.0 -> 0.9} (spring {@code 1/300/40})
 *       and fades {@code current -> 0} ({@code cubic-bezier(0.75, 0, 0.25, 1)}), emitting
 *       {@code exitCompleted=true} upon completion so the quality badge restores immediately.</li>
 * </ol>
 *
 * <p>Zero Android, View, Handler, or reflection imports. Tracks visible slot tokens so a single
 * session instance can be shared across Now Playing and Lyrics layouts without replaying the
 * opening sweep or letting a hidden layout abort an active layout's exit transition.
 */
public final class SingBadgeTransitionStateMachine {
    public static final long QUALITY_YIELD_MS = 250L;
    public static final long SWEEP_MS = 3_000L;
    public static final long DECAY_MS = 2_000L;
    public static final long ACTIVE_ANIM_MS = SWEEP_MS + DECAY_MS;
    public static final long EXIT_MS = 250L;
    public static final long QUALITY_RESTORE_MS = 1_000L;
    public static final float SHADOW_PEAK_OPACITY = 0.6f;
    public static final float EXIT_TARGET_SCALE = 0.9f;
    public static final int DEFAULT_BASE_ALPHA = 115;
    public static final long NO_SESSION = -1L;

    private static final Object DEFAULT_SLOT = new Object();

    public enum Phase {
        IDLE,
        YIELDING,
        SWEEPING,
        DECAYING,
        STEADY,
        EXITING
    }

    public record Frame(
            Phase phase,
            float rootAlpha,
            float rootScale,
            float sweepProgress,
            float sweepAlpha,
            float shadowOpacity,
            boolean visible,
            boolean animating,
            boolean exitCompleted) {
        public static final Frame HIDDEN = new Frame(Phase.IDLE, 0f, 1f, 0f, 0f, 0f, false, false, false);
    }

    private record State(
            Phase phase,
            long originMs,
            long elapsedMs,
            float exitStartAlpha,
            float exitSweepProgress,
            float exitSweepAlpha,
            float exitShadowOpacity,
            boolean nativeGlowHandled,
            long sessionSeq) {
        static final State IDLE = new State(Phase.IDLE, -1L, 0L, 0f, 0f, 0f, 0f, false, NO_SESSION);
    }

    private final Set<Object> visibleSlots = new HashSet<>();
    private final Set<Object> yieldingSlots = new HashSet<>();
    private State state = State.IDLE;

    public void reset() {
        visibleSlots.clear();
        yieldingSlots.clear();
        state = State.IDLE;
    }

    public void detachSlot(Object slotToken) {
        if (slotToken != null) {
            visibleSlots.remove(slotToken);
            yieldingSlots.remove(slotToken);
        }
    }

    public Phase phase() {
        return state.phase();
    }

    public boolean isSessionActive() {
        return state.phase() != Phase.IDLE;
    }

    public boolean isAnimating() {
        Phase p = state.phase();
        return !visibleSlots.isEmpty()
                && (p == Phase.YIELDING || p == Phase.SWEEPING || p == Phase.DECAYING || p == Phase.EXITING);
    }

    /** Single-slot convenience overload. */
    public Frame sync(
            boolean singEnabled,
            boolean avoidanceActive,
            boolean nativeGlowVisible,
            boolean containerShown,
            boolean qualityYielding,
            long nowMs,
            boolean animationsEnabled) {
        return sync(
                DEFAULT_SLOT,
                NO_SESSION,
                singEnabled,
                avoidanceActive,
                nativeGlowVisible,
                containerShown,
                qualityYielding,
                nowMs,
                animationsEnabled);
    }

    /** Multi-slot overload without an explicit session sequence token. */
    public Frame sync(
            Object slotToken,
            boolean singEnabled,
            boolean avoidanceActive,
            boolean nativeGlowVisible,
            boolean containerShown,
            boolean qualityYielding,
            long nowMs,
            boolean animationsEnabled) {
        return sync(
                slotToken,
                NO_SESSION,
                singEnabled,
                avoidanceActive,
                nativeGlowVisible,
                containerShown,
                qualityYielding,
                nowMs,
                animationsEnabled);
    }

    /**
     * Reconciles the shared Sing badge session against current level-triggered facts for
     * {@code slotToken} at {@code nowMs}. Passing {@code sessionSeq} (constant throughout one
     * continuous Sing ON session and strictly incremented across any OFF -> ON cycle) ensures
     * a brand-new Sing session always replays the opening sweep even if every view was detached
     * during the OFF -> ON toggle.
     */
    public Frame sync(
            Object slotToken,
            long sessionSeq,
            boolean singEnabled,
            boolean avoidanceActive,
            boolean nativeGlowVisible,
            boolean containerShown,
            boolean qualityYielding,
            long nowMs,
            boolean animationsEnabled) {
        Object token = slotToken != null ? slotToken : DEFAULT_SLOT;
        if (containerShown) {
            visibleSlots.add(token);
        } else {
            visibleSlots.remove(token);
        }
        if (containerShown && qualityYielding) {
            yieldingSlots.add(token);
        } else {
            yieldingSlots.remove(token);
        }
        boolean anyShown = !visibleSlots.isEmpty();
        boolean anyYielding = !yieldingSlots.isEmpty();

        // Fallback mode safety: if the host's native Android glow pill is visible, yield immediately
        // and mark this Sing session as already having shown a glow so we settle cleanly afterward.
        if (nativeGlowVisible) {
            state = singEnabled
                    ? new State(Phase.IDLE, -1L, 0L, 0f, 0f, 0f, 0f, true, sessionSeq)
                    : State.IDLE;
            return Frame.HIDDEN;
        }

        if (singEnabled) {
            return syncEnabled(sessionSeq, containerShown, anyShown, anyYielding, nowMs, animationsEnabled);
        }
        return syncDisabled(avoidanceActive, containerShown, anyShown, nowMs, animationsEnabled);
    }

    private Frame syncEnabled(
            long sessionSeq,
            boolean containerShown,
            boolean anyShown,
            boolean anyYielding,
            long nowMs,
            boolean animationsEnabled) {
        State cur = state;
        boolean sessionChanged = sessionSeq != NO_SESSION
                && cur.sessionSeq() != NO_SESSION
                && sessionSeq != cur.sessionSeq();
        long resolvedSeq = sessionSeq != NO_SESSION ? sessionSeq : cur.sessionSeq();

        if (cur.phase() == Phase.IDLE || cur.phase() == Phase.EXITING || sessionChanged) {
            boolean handled = cur.phase() == Phase.IDLE && cur.nativeGlowHandled() && !sessionChanged;
            if (!animationsEnabled || handled) {
                state = new State(Phase.STEADY, nowMs, ACTIVE_ANIM_MS, 0f, 1f, 0f, 0f, handled, resolvedSeq);
                return frameForSteady(containerShown);
            }
            if (anyYielding && anyShown) {
                state = new State(Phase.YIELDING, nowMs, 0L, 0f, 0f, 0f, 0f, false, resolvedSeq);
                return new Frame(Phase.YIELDING, 0f, 1f, 0f, 0f, 0f, false, containerShown, false);
            }
            state = new State(Phase.SWEEPING, nowMs, 0L, 0f, 0f, 0f, 0f, false, resolvedSeq);
            return frameForActive(state, containerShown);
        }

        if (cur.phase() == Phase.YIELDING) {
            if (!animationsEnabled) {
                state = new State(Phase.STEADY, nowMs, ACTIVE_ANIM_MS, 0f, 1f, 0f, 0f, false, resolvedSeq);
                return frameForSteady(containerShown);
            }
            long yieldElapsed = advanceElapsed(cur.originMs(), cur.elapsedMs(), nowMs);
            if (!anyYielding || !anyShown || yieldElapsed >= QUALITY_YIELD_MS) {
                state = new State(Phase.SWEEPING, nowMs, 0L, 0f, 0f, 0f, 0f, false, resolvedSeq);
                return frameForActive(state, containerShown);
            }
            state = new State(Phase.YIELDING, cur.originMs(), yieldElapsed, 0f, 0f, 0f, 0f, false, resolvedSeq);
            return new Frame(Phase.YIELDING, 0f, 1f, 0f, 0f, 0f, false, containerShown, false);
        }

        // SWEEPING, DECAYING, or STEADY
        if (!animationsEnabled) {
            state = new State(
                    Phase.STEADY, cur.originMs(), ACTIVE_ANIM_MS, 0f, 1f, 0f, 0f, cur.nativeGlowHandled(), resolvedSeq);
            return frameForSteady(containerShown);
        }
        long elapsed = advanceElapsed(cur.originMs(), cur.elapsedMs(), nowMs);
        Phase nextPhase = elapsed >= ACTIVE_ANIM_MS
                ? Phase.STEADY
                : (elapsed >= SWEEP_MS ? Phase.DECAYING : Phase.SWEEPING);
        state = new State(nextPhase, cur.originMs(), elapsed, 0f, 0f, 0f, 0f, cur.nativeGlowHandled(), resolvedSeq);
        return frameForActive(state, containerShown);
    }

    private Frame syncDisabled(
            boolean avoidanceActive,
            boolean containerShown,
            boolean anyShown,
            long nowMs,
            boolean animationsEnabled) {
        State cur = state;
        if (!avoidanceActive) {
            state = State.IDLE;
            return Frame.HIDDEN;
        }
        if (cur.phase() == Phase.IDLE) {
            return Frame.HIDDEN;
        }
        if (cur.phase() == Phase.YIELDING) {
            state = State.IDLE;
            return new Frame(Phase.IDLE, 0f, 1f, 0f, 0f, 0f, false, false, true);
        }
        if (cur.phase() == Phase.SWEEPING || cur.phase() == Phase.DECAYING || cur.phase() == Phase.STEADY) {
            Frame snapshot = frameForActive(cur, true);
            if (!anyShown || !animationsEnabled || snapshot.rootAlpha() <= 0.001f) {
                state = State.IDLE;
                return new Frame(Phase.IDLE, 0f, 1f, 0f, 0f, 0f, false, false, true);
            }
            state = new State(
                    Phase.EXITING,
                    nowMs,
                    0L,
                    snapshot.rootAlpha(),
                    snapshot.sweepProgress(),
                    snapshot.sweepAlpha(),
                    snapshot.shadowOpacity(),
                    false,
                    cur.sessionSeq());
            return frameForExiting(state, containerShown);
        }

        // Phase.EXITING
        if (!anyShown || !animationsEnabled) {
            state = State.IDLE;
            return new Frame(Phase.IDLE, 0f, 1f, 0f, 0f, 0f, false, false, true);
        }
        long exitElapsed = advanceElapsed(cur.originMs(), cur.elapsedMs(), nowMs);
        if (exitElapsed >= EXIT_MS) {
            state = State.IDLE;
            return new Frame(Phase.IDLE, 0f, 1f, 0f, 0f, 0f, false, false, true);
        }
        state = new State(
                Phase.EXITING,
                cur.originMs(),
                exitElapsed,
                cur.exitStartAlpha(),
                cur.exitSweepProgress(),
                cur.exitSweepAlpha(),
                cur.exitShadowOpacity(),
                false,
                cur.sessionSeq());
        return frameForExiting(state, containerShown);
    }

    private static Frame frameForSteady(boolean containerShown) {
        return new Frame(Phase.STEADY, 1f, 1f, 1f, 0f, 0f, containerShown, false, false);
    }

    private static Frame frameForActive(State s, boolean containerShown) {
        long elapsed = s.elapsedMs();
        if (elapsed >= ACTIVE_ANIM_MS || s.phase() == Phase.STEADY) {
            return frameForSteady(containerShown);
        }
        if (elapsed < SWEEP_MS) {
            float alpha = enterAlpha(elapsed);
            float sweep = easeIos(elapsed / (double) SWEEP_MS);
            return new Frame(
                    Phase.SWEEPING,
                    alpha,
                    1f,
                    sweep,
                    1f,
                    SHADOW_PEAK_OPACITY,
                    containerShown,
                    containerShown,
                    false);
        }
        float decay = 1f - easeIos((elapsed - SWEEP_MS) / (double) DECAY_MS);
        return new Frame(
                Phase.DECAYING,
                1f,
                1f,
                1f,
                decay,
                SHADOW_PEAK_OPACITY * decay,
                containerShown,
                containerShown,
                false);
    }

    private static Frame frameForExiting(State s, boolean containerShown) {
        float fade = easeIos(s.elapsedMs() / (double) EXIT_MS);
        float alpha = clamp01(s.exitStartAlpha() * (1f - fade));
        float scale = exitScale(s.elapsedMs());
        boolean vis = containerShown && alpha > 0.001f;
        return new Frame(
                Phase.EXITING,
                alpha,
                scale,
                s.exitSweepProgress(),
                s.exitSweepAlpha(),
                s.exitShadowOpacity(),
                vis,
                containerShown,
                false);
    }

    private static long advanceElapsed(long originMs, long prevElapsedMs, long nowMs) {
        if (originMs < 0L || nowMs < originMs) {
            return prevElapsedMs;
        }
        return Math.max(prevElapsedMs, nowMs - originMs);
    }

    /** Exact cubic-bezier(0.75, 0, 0.25, 1) curve used across iOS 17.7 Sing badge animations. */
    public static float easeIos(double u) {
        if (u <= 0.0) return 0f;
        if (u >= 1.0) return 1f;
        double t = u;
        for (int i = 0; i < 6; i++) {
            double x = t * (2.25 + t * (-3.75 + 2.5 * t));
            double dx = 2.25 + t * (-7.5 + 7.5 * t);
            t = Math.max(0.0, Math.min(1.0, t - (x - u) / dx));
        }
        return clamp01((float) (t * t * (3.0 - 2.0 * t)));
    }

    /** Standard UIKit easeInEaseOut cubic-bezier(0.42, 0, 0.58, 1) for quality badge fade-in. */
    public static float easeInOut(double u) {
        if (u <= 0.0) return 0f;
        if (u >= 1.0) return 1f;
        double t = u;
        for (int i = 0; i < 5; i++) {
            double x = t * (1.26 + t * (-0.78 + 0.52 * t));
            double dx = 1.26 - 1.56 * t * (1.0 - t);
            t = Math.max(0.0, Math.min(1.0, t - (x - u) / dx));
        }
        return clamp01((float) (t * t * (3.0 - 2.0 * t)));
    }

    /** Analytical unit-step spring response with zero initial velocity (overflow-free for all t >= 0). */
    public static float springUnit(long ms, double mass, double stiffness, double damping) {
        if (ms <= 0L) return 0f;
        double t = ms * 0.001;
        double a = damping / (2.0 * mass);
        double w2 = stiffness / mass - a * a;
        if (w2 > 1e-12) {
            double w = Math.sqrt(w2);
            double residual = Math.exp(-a * t) * (Math.cos(w * t) + (a / w) * Math.sin(w * t));
            return (float) (1.0 - residual);
        }
        if (w2 < -1e-12) {
            double w = Math.sqrt(-w2);
            double residual = 0.5 * ((1.0 + a / w) * Math.exp(-(a - w) * t)
                    + (1.0 - a / w) * Math.exp(-(a + w) * t));
            return (float) (1.0 - residual);
        }
        return (float) (1.0 - Math.exp(-a * t) * (1.0 + a * t));
    }

    /** iOS 17.7 Sing entrance opacity spring (m=1, k=40, c=12), clamped to [0, 1]. */
    public static float enterAlpha(long elapsedMs) {
        return clamp01(springUnit(elapsedMs, 1.0, 40.0, 12.0));
    }

    /** iOS 17.7 shrink scale spring (1.0 -> 0.9, m=1, k=300, c=40) for quality yield & Sing exit. */
    public static float exitScale(long elapsedMs) {
        float s = clamp01(springUnit(elapsedMs, 1.0, 300.0, 40.0));
        return 1.0f - (1.0f - EXIT_TARGET_SCALE) * s;
    }

    /** iOS 17.7 quality badge restore scale spring (0.9 -> 1.0, m=1, k=40, c=12). */
    public static float restoreScale(long elapsedMs) {
        float s = springUnit(elapsedMs, 1.0, 40.0, 12.0);
        return EXIT_TARGET_SCALE + (1.0f - EXIT_TARGET_SCALE) * s;
    }

    private static float clamp01(float v) {
        if (Float.isNaN(v) || v <= 0f) return 0f;
        return Math.min(1f, v);
    }
}
