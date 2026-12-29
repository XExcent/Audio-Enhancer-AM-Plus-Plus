package com.excent.audioenhancer;

import com.excent.audioenhancer.core.OrderedPublisher;
import com.excent.audioenhancer.host.PlaybackAndLyricsHostTargets;
import com.excent.audioenhancer.sing.model.SingFadeGateStateMachine;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** AutoMix and native crossfade share the same fade control. Observe their final decision. */
final class SingFadeObserver implements PluginObserver {
    private final OrderedPublisher<Boolean> changes = new OrderedPublisher<>();
    private final PlaybackAndLyricsHostTargets.FadeControlTarget target;
    private final SingFadeGateStateMachine gate = new SingFadeGateStateMachine();
    private final WeakHashMap<Object, Long> controlIds = new WeakHashMap<>();
    private final Supplier<Object> currentControl;
    private long nextControlId;

    SingFadeObserver(Class<?> control, Consumer<Boolean> changed) throws ReflectiveOperationException {
        this(control, () -> null, changed);
    }

    SingFadeObserver(Class<?> control, Supplier<Object> currentControl, Consumer<Boolean> changed)
            throws ReflectiveOperationException {
        this.currentControl = currentControl;
        changes.subscribe(changed, null);
        this.target = PlaybackAndLyricsHostTargets.fadeControl(control);
    }

    void install(PluginHooks hooks, HookGroup group, Class<?> holder) throws NoSuchMethodException {
        target.observeLifecycle(hooks, holder, this, group::add);
    }

    // Apple may already have sent volume changes while the phase still says IDLE.
    // Only decline a fresh unplanned fade owned by the active Sing playback session.
    void installPriority(PluginHooks hooks, HookGroup group, Class<?> holder,
                         BooleanSupplier enabled, Predicate<Object> preferredOwner) throws ReflectiveOperationException {
        PluginRegistration reg = target.hookPriority(hooks, holder, (control, idle, planned, computing) -> {
            if (!idle || planned || computing) return false;
            boolean owned = preferredOwner.test(control);
            boolean running = enabled.getAsBoolean();
            synchronized (this) {
                return gate.shouldDeclineNewFade(running || gate.micReserved(), owned, idle, planned, computing);
            }
        });
        if (reg != null) group.add(reg);
    }

    long reserveMic() {
        // Late binding may miss the start. Re-read the proven owner, never infer completion from IDLE.
        Object control = owner();
        if (control != null && fading(phase(control))) return 0;
        long ticket;
        synchronized (this) {
            pruneDeadLocked();
            ticket = gate.reserveMic(control == null ? 0 : idFor(control));
        }
        changes.drain();
        return ticket;
    }

    synchronized boolean holdsMic(long ticket) { return gate.holdsMic(ticket); }
    synchronized void releaseMic(long ticket) { gate.releaseMic(ticket); }

    private long idFor(Object control) {
        Long existing = controlIds.get(control);
        if (existing != null) return existing;
        long id = ++nextControlId;
        controlIds.put(control, id);
        return id;
    }

    private void pruneDeadLocked() {
        if (gate.pruneMissing(controlIds.values())) changes.enqueue(false);
    }

    boolean active() {
        synchronized (this) { pruneDeadLocked(); }
        changes.drain();
        synchronized (this) { return gate.isActive(); }
    }

    synchronized boolean owns(Object control) {
        Long id = controlIds.get(control);
        return id != null && gate.owns(id);
    }

    synchronized long generation() { return gate.generation(); }

    private Object owner() {
        try { return currentControl.get(); }
        catch (RuntimeException | LinkageError unavailable) { return null; }
    }

    private String phase(Object control) {
        try { return target.readPhaseName(control); }
        catch (IllegalAccessException | IllegalArgumentException ignored) { return ""; }
    }

    private static boolean fading(String phase) {
        return "FADE_OUT".equals(phase) || "FADE_IN".equals(phase);
    }

    private static boolean canStart(String method) {
        return "maybeStartCrossFading".equals(method) || "maybeDoFadeOut".equals(method)
                || "doCrossFade".equals(method);
    }

    @Override public void before(PluginObservation call) {
        Object control = call.getReceiver();
        if (control == null || !canStart(call.getMethod().getName())) return;
        synchronized (this) { gate.beginStart(idFor(control)); }
    }

    @Override public void after(PluginObservation call) {
        Object control = call.getReceiver();
        if (control == null) return;
        String method = call.getMethod().getName();
        boolean reset = "reset".equals(method) || call.getThrowable() != null;
        long id, stamp;
        synchronized (this) {
            pruneDeadLocked();
            id = idFor(control);
            if (reset) {
                if (canStart(method)) gate.endStart(id);
                if (gate.onResetOrError(id)) changes.enqueue(false);
                stamp = 0;
            } else stamp = gate.beginObservation(id);
        }
        if (reset) {
            changes.drain();
            return;
        }
        String phase = phase(control);
        boolean active = fading(phase)
                || ("maybeStartCrossFading".equals(method) && Boolean.TRUE.equals(call.getResult())
                    && !"COMPLETED".equals(phase));
        // Resolve player identity outside the gate. Unknown owners keep the conservative
        // multi-controller protection, proven foreign starts cannot preempt this player.
        Object owner = active && !owns(control) ? owner() : null;
        synchronized (this) {
            if (canStart(method)) gate.endStart(id, stamp);
            if (gate.isCurrentObservation(id, stamp) && (owner == null || owner == control)
                    && (active || "COMPLETED".equals(phase))
                    && gate.onPhaseObserved(id, active)) {
                changes.enqueue(gate.isActive());
            }
        }
        changes.drain();
    }

    /** A seek is only a reason to look for a receipt. Never clear other controllers. */
    void recheck() {
        java.util.List<Object> controls;
        synchronized (this) { controls = new java.util.ArrayList<>(controlIds.keySet()); }
        for (Object control : controls) {
            long id, stamp;
            synchronized (this) {
                id = controlIds.getOrDefault(control, 0L);
                if (!gate.canRecheck(id)) continue;
                stamp = gate.beginObservation(id);
            }
            String live = phase(control);
            if (!"IDLE".equals(live) && !"COMPLETED".equals(live)) continue;
            synchronized (this) {
                if (gate.isCurrentObservation(id, stamp) && gate.cancelControl(id)) changes.enqueue(false);
            }
        }
        changes.drain();
    }

    void cancelControl(Object control) {
        synchronized (this) {
            pruneDeadLocked();
            Long id = controlIds.get(control);
            if (id != null && gate.cancelControl(id)) changes.enqueue(false);
        }
        changes.drain();
    }

    void cancel() {
        synchronized (this) {
            if (gate.cancelAll()) changes.enqueue(false);
        }
        changes.drain();
    }
}
