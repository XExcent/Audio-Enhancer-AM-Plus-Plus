package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginCall;
import dev.amenhancer.plugin.api.PluginHook;
import java.util.function.BooleanSupplier;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.Consumer;

/** AutoMix and native crossfade share the same fade control. Observe their final decision. */
final class SingFadeObserver implements PluginObserver {
    private final Consumer<Boolean> changed;
    private final Field phase;
    private volatile Object owner;
    private volatile long generation;

    SingFadeObserver(Class<?> control, Consumer<Boolean> changed) throws ReflectiveOperationException {
        this.changed = changed;
        phase = control.getDeclaredField("fadePhase");
        phase.setAccessible(true);
    }

    void install(PluginHooks hooks, HookGroup group, Class<?> holder) throws NoSuchMethodException {
        Class<?> control = phase.getDeclaringClass();
        Method[] targets = {
            control.getDeclaredMethod("maybeStartCrossFading", holder, holder, long.class),
            control.getDeclaredMethod("maybeDoFadeOut", holder, long.class),
            control.getDeclaredMethod("doCrossFade", holder, holder, long.class),
            control.getDeclaredMethod("reset")
        };
        for (Method method : targets) {
            group.add(hooks.observe(method, PluginHooks.PRIORITY_HIGH, this));
        }
    }

    // Apple may already have sent volume changes while the phase still says IDLE.
    // Only decline a new plan. Never cancel a prepared one or set renderer volume.
    void installPriority(PluginHooks hooks, HookGroup group, Class<?> holder, BooleanSupplier preferSing)
            throws ReflectiveOperationException {
        Class<?> control = phase.getDeclaringClass();
        Method canFade = control.getDeclaredMethod("canFadeBetweenPeriods", holder, holder);
        Field planned = control.getDeclaredField("transitionDataAvailable");
        Field started = control.getDeclaredField("isComputeTransitionJobExecuted");
        if (canFade.getReturnType() != boolean.class || planned.getType() != boolean.class
                || started.getType() != boolean.class) return;
        planned.setAccessible(true);
        started.setAccessible(true);
        group.add(hooks.hook(canFade, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                Object target = call.getReceiver();
                if (target == null || active() || !preferSing.getAsBoolean()) return;
                try {
                    if (phase.get(target) instanceof Enum<?> state && "IDLE".equals(state.name())
                            && !planned.getBoolean(target) && !started.getBoolean(target)) {
                        call.returnResult(false);
                    }
                } catch (IllegalAccessException | IllegalArgumentException ignored) {
                    // A changed host keeps full control.
                }
            }
        }));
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
        Object value;
        try {
            value = phase.get(control);
        } catch (IllegalAccessException ignored) {
            if (owner == control) cancel();
            return;
        }
        String state = value instanceof Enum<?> ? ((Enum<?>) value).name() : "";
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
