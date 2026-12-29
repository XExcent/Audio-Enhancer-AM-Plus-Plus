package com.excent.audioenhancer.ui.chrome;

/** Pure decoration clock, driven by separated output already counted by the audio path. */
public final class SingSliderMotion {
    private final PlayerChromeArbitrator.WaveMotionStateMachine progress =
            new PlayerChromeArbitrator.WaveMotionStateMachine();
    private long started = -1L;
    public static final int PERIOD_MS = 2140;

    /** Exposed separately for the existing randomized progress-window contract. */
    public boolean active(long frames, long now, boolean animations) {
        return progress.step(frames, now, animations);
    }

    /** A hidden, stopped, or inaccessible surface must see fresh progress before it can animate again. */
    public boolean update(boolean eligible, long frames, long now) {
        if (!eligible) {
            clear();
            return false;
        }
        if (!active(frames, now, true)) {
            started = -1L;
            return false;
        }
        if (started < 0 || now < started) started = now;
        return true;
    }

    public void clear() { progress.clear(); started = -1L; }

    /** Three short, staggered, smooth glints; not a claim about the iOS timing or an audio meter. */
    public float pulse(int star, long now) {
        if (started < 0L || now < started || star < 0 || star > 2) return 0f;
        int shift = star == 0 ? 0 : star == 1 ? 695 : 1370;
        int cycle = (int) ((now - started) % PERIOD_MS);
        int phase = (cycle - shift + PERIOD_MS) % PERIOD_MS;
        if (phase >= 600) return 0f;
        float t = phase / 600f;
        float x = t < .5f ? 2 * t : 2 * (1 - t);
        return x * x * (3 - 2 * x);
    }
}
