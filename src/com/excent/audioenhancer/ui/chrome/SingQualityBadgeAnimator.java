package com.excent.audioenhancer.ui.chrome;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;
import android.view.animation.LinearInterpolator;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

/**
 * Shared iOS 17.7 quality-badge yield and restore animator used by both {@code PlayerBadgeBinder}
 * (extended badge/menu ON) and {@code SingPipelineHooks} (extended badge/menu OFF).
 *
 * <ul>
 *   <li>Yield ({@code OFF -> ON}): shrinks {@code 1.0 -> 0.9} (spring {@code m=1, k=300, c=40})
 *       and fades {@code current -> 0} over 250 ms ({@code cubic-bezier(0.75, 0, 0.25, 1)}).</li>
 *   <li>Restore ({@code ON -> OFF}, iOS mode): starts at {@code alpha=0, scale=0.9}, springs
 *       {@code 0.9 -> 1.0} ({@code m=1, k=40, c=12}) and fades {@code 0 -> 1} over 1000 ms.</li>
 * </ul>
 */
public final class SingQualityBadgeAnimator {
    private static final long FALLBACK_FADE_IN_MS = 300L;

    private final WeakHashMap<View, ValueAnimator> running = new WeakHashMap<>();
    private final WeakHashMap<View, ValueAnimator> yielding = new WeakHashMap<>();

    public boolean isYielding(View view) {
        return view != null && yielding.containsKey(view);
    }

    public void yieldForSing(View view, BooleanSupplier stillActive) {
        cancel(view);
        if (view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0.01f
                || !ValueAnimator.areAnimatorsEnabled()) {
            view.setScaleX(1f);
            view.setScaleY(1f);
            view.setAlpha(0f);
            if (view.getVisibility() == View.VISIBLE) {
                view.setVisibility(View.INVISIBLE);
            }
            return;
        }
        float startAlpha = view.getAlpha();
        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(SingBadgeTransitionStateMachine.QUALITY_YIELD_MS);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(a -> {
            float u = a.getAnimatedFraction();
            long elapsedMs = Math.round(u * SingBadgeTransitionStateMachine.QUALITY_YIELD_MS);
            float alpha = startAlpha * (1f - SingBadgeTransitionStateMachine.easeIos(u));
            float scale = SingBadgeTransitionStateMachine.exitScale(elapsedMs);
            view.setAlpha(alpha);
            view.setScaleX(scale);
            view.setScaleY(scale);
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (running.get(view) == animation) running.remove(view);
                if (yielding.get(view) == animation) yielding.remove(view);
                view.setScaleX(1f);
                view.setScaleY(1f);
                if (!cancelled && stillActive.getAsBoolean()) {
                    view.setAlpha(0f);
                    view.setVisibility(View.INVISIBLE);
                }
            }
        });
        running.put(view, anim);
        yielding.put(view, anim);
        anim.start();
    }

    public void restoreAfterSing(View view, boolean animateFadeIn, boolean iosMode) {
        cancel(view);
        if (!animateFadeIn || view.getVisibility() != View.VISIBLE || !ValueAnimator.areAnimatorsEnabled()) {
            view.setScaleX(1f);
            view.setScaleY(1f);
            view.setAlpha(1f);
            return;
        }
        long durationMs = iosMode ? SingBadgeTransitionStateMachine.QUALITY_RESTORE_MS : FALLBACK_FADE_IN_MS;
        view.setAlpha(0f);
        float initScale = iosMode ? SingBadgeTransitionStateMachine.EXIT_TARGET_SCALE : 1f;
        view.setScaleX(initScale);
        view.setScaleY(initScale);

        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(durationMs);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(a -> {
            float u = a.getAnimatedFraction();
            float alpha = iosMode ? SingBadgeTransitionStateMachine.easeInOut(u) : u;
            view.setAlpha(alpha);
            if (iosMode) {
                long elapsedMs = Math.round(u * durationMs);
                float scale = SingBadgeTransitionStateMachine.restoreScale(elapsedMs);
                view.setScaleX(scale);
                view.setScaleY(scale);
            }
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (running.get(view) == animation) running.remove(view);
                if (!cancelled) {
                    view.setAlpha(1f);
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                }
            }
        });
        running.put(view, anim);
        anim.start();
    }

    public void hideImmediately(View view) {
        cancel(view);
        view.setScaleX(1f);
        view.setScaleY(1f);
        view.setAlpha(0f);
        if (view.getVisibility() == View.VISIBLE) {
            view.setVisibility(View.INVISIBLE);
        }
    }

    public void snapVisible(View view) {
        cancel(view);
        view.setScaleX(1f);
        view.setScaleY(1f);
        view.setAlpha(1f);
    }

    public void cancel(View view) {
        if (view == null) return;
        yielding.remove(view);
        ValueAnimator prev = running.remove(view);
        if (prev != null) prev.cancel();
        if (view.animate() != null) view.animate().cancel();
    }

    public void cancelAll() {
        yielding.clear();
        for (ValueAnimator anim : running.values().toArray(new ValueAnimator[0])) {
            if (anim != null) anim.cancel();
        }
        running.clear();
    }
}
