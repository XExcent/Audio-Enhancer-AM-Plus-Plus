package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.*;
import java.lang.reflect.Executable;

/** Shared base for host doubles that exercise only the two original registration methods. */
abstract class TestPluginHooks implements PluginHooks {
    @FunctionalInterface interface Action { Object run() throws Throwable; }

    static Object invoke(PluginInterceptor interceptor, Executable target, Object receiver,
                         Object[] args, Action body) throws Throwable {
        return interceptor.intercept(new PluginChain() {
            boolean proceeded;
            public Executable getExecutable() { return target; }
            public Object getThisObject() { return receiver; }
            public Object getArg(int index) { return args[index]; }
            public Object[] getArgs() { return args.clone(); }
            public Object proceed() throws Throwable {
                if (proceeded) throw new AssertionError("Double proceed");
                proceeded = true;
                return body.run();
            }
            public Object proceed(Object[] changed) { throw new AssertionError("Unexpected argument rewrite"); }
        });
    }

    @Override public boolean deoptimize(Executable target) {
        throw new AssertionError("Unexpected deoptimization: " + target);
    }

    @Override public PluginRegistration observe(Executable target, int priority, PluginObserver callback) {
        if (priority != PRIORITY_DEFAULT) throw new AssertionError("Unexpected priority: " + priority);
        return observe(target, callback);
    }

    @Override public PluginRegistration hook(Executable target, int priority, boolean exclusive, PluginHook callback) {
        boolean variant = target.getName().equals("getHlsVariant") || target.getName().equals("getPreferredVariant");
        if (priority != (variant ? PRIORITY_HIGH : PRIORITY_DEFAULT))
            throw new AssertionError("Unexpected hook priority: " + target + " " + priority);
        return hook(target, exclusive, callback);
    }

    @Override public PluginRegistration intercept(Executable target, boolean exclusive, PluginInterceptor callback) {
        return intercept(target, PRIORITY_DEFAULT, exclusive, callback);
    }

    @Override public PluginRegistration intercept(Executable target, int priority, boolean exclusive, PluginInterceptor callback) {
        throw new AssertionError("Unexpected interceptor: " + target);
    }
}
