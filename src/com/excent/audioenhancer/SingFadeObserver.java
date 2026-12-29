package com.excent.audioenhancer;

import com.excent.audioenhancer.host.PlaybackAndLyricsHostTargets;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** AutoMix and native crossfade share the same fade control. Observe their final decision. */
final class SingFadeObserver implements PluginObserver {
    private final Consumer<Boolean> changed;
    private final PlaybackAndLyricsHostTargets.FadeControlTarget target;
    private volatile Object owner;
    private volatile long generation;

    SingFadeObserver(Class<?> control, Consumer<Boolean> changed) throws ReflectiveOperationException {
        this.changed = changed;
        this.target = PlaybackAndLyricsHostTargets.fadeControl(control);
    }

    void install(PluginHooks hooks, HookGroup group, Class<?> holder) throws NoSuchMethodException {
        target.observeLifecycle(hooks, holder, this, group::add);
    }

    // Apple may already have sent volume changes while the phase still says IDLE.
    // Only decline a new plan. Never cancel a prepared one or set renderer volume.
    void installPriority(PluginHooks hooks, HookGroup group, Class<?> holder, BooleanSupplier preferSing)
            throws ReflectiveOperationException {
        PluginRegistration reg = target.hookPriority(hooks, holder, () -> !active() && preferSing.getAsBoolean());
        if (reg != null) group.add(reg);
    }

    boolean active() { return owner != null; }
    boolean owns(Object control) { return owner == control; }
    long generation() { return generation; }

    @Override public synchronized void after(PluginObservation call) {
        Object control = call.getReceiver();
        if (control == null) return;
        String method = call.getMethod().getName();
        if ("reset".equals(method) || call.getThrowable() != null) {
            if (owner == control) cancel();
            return;
        }
        String state;
        try {
            state = target.readPhaseName(control);
        } catch (IllegalAccessException ignored) {
            if (owner == control) cancel();
            return;
        }
        if ("FADE_OUT".equals(state) || "FADE_IN".equals(state)
                || ("maybeStartCrossFading".equals(method) && Boolean.TRUE.equals(call.getResult())
                    && !"COMPLETED".equals(state))) {
            boolean entering = owner == null;
            owner = control;
            if (entering) {
                generation++;
                changed.accept(true);
            }
        } else if (owner == control) {
            cancel();
        }
    }

    synchronized void cancel() {
        if (owner == null) return;
        owner = null;
        changed.accept(false);
    }
}
