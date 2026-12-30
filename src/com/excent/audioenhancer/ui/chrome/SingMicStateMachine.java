package com.excent.audioenhancer.ui.chrome;

/** One uptime clock per Sing session. Visibility controls frame delivery only. */
public record SingMicStateMachine(long started, long elapsed, boolean animating) {
    public static final int ON_MS = 1000;
    public static final SingMicStateMachine REST = new SingMicStateMachine(-1, 0, false);

    public SingMicStateMachine sample(long now, boolean enabled, boolean eligible) {
        if (!enabled || (started < 0 && !eligible)) return REST;
        if (started < 0) return new SingMicStateMachine(Math.max(0, now), 0, true);
        // A stale timestamp must never rewind a loop into the opening burst.
        long age = now < started ? elapsed : Math.max(elapsed, now - started);
        if (age == elapsed && animating == eligible) return this;
        return new SingMicStateMachine(started, age, eligible);
    }

    // MusicCoreUI Microphone.caar, iOS 17.7 (21H16), animation 1015. Solve the x component of
    // cubic-bezier(.42, 0, .58, 1) before evaluating y on each half-cycle.
    public static float breath(long ms) {
        long phase = Math.floorMod(ms, 3000L);
        double x = Math.min(phase, 3000 - phase) / 1500.0;
        double t = x;
        for (int i = 0; i < 4; i++) {
            t -= (t * (1.26 + t * (-.78 + .52 * t)) - x) / (1.26 - 1.56 * t * (1 - t));
        }
        return (float) (1 + .15 * t * t * (3 - 2 * t));
    }

    /** The breath wraps both mic and stars. The two On springs affect only the body. */
    public float scale() {
        return elapsed < ON_MS ? 1 : breath(elapsed - ON_MS);
    }

    public float bodyScale() {
        if (elapsed >= ON_MS) return 1;
        float out = 1 + .2f * standard(elapsed);
        float in = 1 - .16667f * standard(elapsed - 250);
        return out * in;
    }

    // Zero initial velocity, unit step. The authored duration cuts off the tail.
    private static float spring(long ms, double mass, double stiffness, double damping, double duration) {
        if (ms <= 0) return 0;
        double t = ms * .001;
        if (t >= duration) return 1;
        double a = damping / (2 * mass);
        double w2 = stiffness / mass - a * a;
        double w = Math.sqrt(Math.abs(w2));
        double residual;
        if (w2 > 0) residual = Math.cos(w * t) + a / w * Math.sin(w * t);
        else if (w2 < 0) residual = Math.cosh(w * t) + a / w * Math.sinh(w * t);
        else residual = 1 + a * t;
        return (float) (1 - Math.exp(-a * t) * residual);
    }

    private static float standard(long ms) { return spring(ms, 2, 300, 50, .8); }

    public Pose outgoing(Star star) {
        return elapsed < ON_MS ? star.depart(elapsed) : star.loop(elapsed - ON_MS);
    }

    public Pose incoming(Star star) {
        return elapsed < ON_MS ? star.arrive(elapsed) : null;
    }

    // Register each Mica rest position to the corresponding Android contour.
    // The package's 28 pt group is scaled to 32 pt inside its 36 pt canvas.
    // Inverting Y also reverses the sign of the rotation in Canvas coordinates.
    public enum Star {
        LEFT(12.069f, 12.499f, 355, 90, 585),
        RIGHT(23.985f, 21.303f, 830, 195, 745),
        BOTTOM(17.684f, 25.267f, 0, 0, 490);

        private static final float UNIT = 1.14286f;
        public final float x, y;
        public final int delay, leave, enter;

        Star(float x, float y, int delay, int leave, int enter) {
            this.x = x;
            this.y = y;
            this.delay = delay;
            this.leave = leave;
            this.enter = enter;
        }

        // Fill backwards at key zero before beginTime. Reset in the invisible
        // 0.50..0.51 interval, then grow back to the exact rest pose.
        public Pose loop(long ms) {
            int age = (int) (Math.max(0L, ms - delay) % 2000);
            float outward = age <= 1000 ? age / 1000f : age < 1020 ? (1020 - age) / 20f : 0;
            float inward = age <= 1000 ? 0 : age < 1020 ? (age - 1000) / 20f : (2000 - age) / 980f;
            float drift = outward - inward;
            float opacity = age < 1020 ? Math.max(0, 1 - age / (this == RIGHT ? 800f : 1000f))
                    : 1 - inward;
            float dx = switch (this) {
                case LEFT -> -drift;
                case RIGHT -> 1.588f * outward - inward;
                case BOTTOM -> 0;
            };
            float dy = this == LEFT ? -1.5f * drift : drift;
            float degrees = switch (this) {
                case LEFT -> 10 * drift;
                case RIGHT -> -10 * drift;
                case BOTTOM -> -5 * outward + 10 * inward;
            };
            return new Pose(x + UNIT * dx, y + UNIT * dy,
                    1 + (this == RIGHT ? .4f : .5f) * drift, opacity, degrees);
        }

        private Pose depart(long ms) {
            long t = ms - leave;
            float move = standard(t);
            float size = this == RIGHT ? spring(t, 1, 220.012, 29.6656, .985578563) : move;
            float fade = switch (this) {
                case LEFT -> spring(t, 1, 242.855, 31.1676, .896632585);
                case RIGHT -> move;
                case BOTTOM -> spring(t, 1, 255.635, 31.9772, .6);
            };
            return new Pose(x, y, 1 + size, 1 - fade, (this == RIGHT ? 10 : -10) * move);
        }

        private Pose arrive(long ms) {
            long t = ms - enter;
            if (t <= 0) return null;
            float move = spring(t, 1.4, 111, 11, 1.860124383);
            float shift = this == RIGHT ? UNIT * (1 - spring(ms - 740, 1.4, 111, 11, 1.860124383)) : 0;
            return new Pose(x - .7516f * shift, y - .6396f * shift, .2f + .8f * move,
                    standard(t), (this == RIGHT ? -10 : 10) * (1 - move));
        }
    }

    public record Pose(float x, float y, float scale, float opacity, float degrees) {}
}
