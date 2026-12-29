package com.excent.audioenhancer;

import com.excent.audioenhancer.host.PlaybackAndLyricsHostTargets;
import com.excent.audioenhancer.sing.model.SingFadeGateStateMachine;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** AutoMix and native crossfade share the same fade control. Observe their final decision. */
final class SingFadeObserver implements PluginObserver {
    private final Consumer<Boolean> changed;
    private final PlaybackAndLyricsHostTargets.FadeControlTarget target;
    private final SingFadeGateStateMachine gate = new SingFadeGateStateMachine();
    private final WeakHashMap<Object, Long> controlIds = new WeakHashMap<>();
    private long nextControlId;

    SingFadeObserver(Class<?> control, Consumer<Boolean> changed) throws ReflectiveOperationException {
        this.changed = changed;
        this.target = PlaybackAndLyricsHostTargets.fadeControl(control);
    }

    void install(PluginHooks hooks, HookGroup group, Class<?> holder) throws NoSuchMethodException {
        target.observeLifecycle(hooks, holder, this, group::add);
    }

    // Apple may already have sent volume changes while the phase still says IDLE.
    // Only decline a fresh unplanned fade owned by the active Sing playback session.
    void installPriority(PluginHooks hooks, HookGroup group, Class<?> holder, Predicate<Object> preferSingForControl)
            throws ReflectiveOperationException {
        PluginRegistration reg = target.hookPriority(hooks, holder,
                control -> !active() && preferSingForControl.test(control));
        if (reg != null) group.add(reg);
    }

    private long idFor(Object control) {
        Long existing = controlIds.get(control);
        if (existing != null) return existing;
        long id = ++nextControlId;
        controlIds.put(control, id);
        return id;
    }

    private void pruneDeadLocked() {
        if (gate.pruneMissing(controlIds.values())) changed.accept(false);
    }

    synchronized boolean active() {
        pruneDeadLocked();
        return gate.isActive();
    }

    synchronized boolean owns(Object control) {
        if (control == null) return false;
        pruneDeadLocked();
        Long id = controlIds.get(control);
        return id != null && gate.owns(id);
    }

    synchronized long generation() { return gate.generation(); }

    @Override public synchronized void after(PluginObservation call) {
        pruneDeadLocked();
        Object control = call.getReceiver();
        if (control == null) return;
        String method = call.getMethod().getName();
        long id = idFor(control);
        if ("reset".equals(method) || call.getThrowable() != null) {
            if (gate.onResetOrError(id)) changed.accept(false);
            return;
        }
        String state;
        try {
            state = target.readPhaseName(control);
        } catch (IllegalAccessException ignored) {
            if (gate.onResetOrError(id)) changed.accept(false);
            return;
        }
        boolean phaseActive = "FADE_OUT".equals(state) || "FADE_IN".equals(state)
                || ("maybeStartCrossFading".equals(method) && Boolean.TRUE.equals(call.getResult())
                    && !"COMPLETED".equals(state));
        if (gate.onPhaseObserved(id, phaseActive)) {
            changed.accept(gate.isActive());
        }
    }

    synchronized void cancelControl(Object control) {
        pruneDeadLocked();
        if (control == null) {
            cancel();
            return;
        }
        Long id = controlIds.get(control);
        if (id != null && gate.cancelControl(id)) changed.accept(false);
    }

    synchronized void cancel() {
        if (gate.cancelAll()) changed.accept(false);
    }
}
