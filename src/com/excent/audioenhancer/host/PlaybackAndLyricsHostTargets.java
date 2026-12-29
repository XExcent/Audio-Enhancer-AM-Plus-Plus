package com.excent.audioenhancer.host;

import android.view.MotionEvent;
import android.view.View;
import android.widget.PopupWindow;
import dev.amenhancer.plugin.api.PluginCall;
import dev.amenhancer.plugin.api.PluginHook;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginObserver;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Host Anti-Corruption Layer (ACL) for reflective bindings used by playback observation,
 * Sing AutoMix/crossfade observation, and lyrics player-controls timer arbitration.
 */
public final class PlaybackAndLyricsHostTargets {
    private PlaybackAndLyricsHostTargets() {}

    public static FadeControlTarget fadeControl(Class<?> control) throws ReflectiveOperationException {
        return new FadeControlTarget(control);
    }

    public static ExoPlaybackTarget exoPlayback(
            ClassLoader loader, String playerClassName, String formatClassName)
            throws ReflectiveOperationException {
        return new ExoPlaybackTarget(loader, playerClassName, formatClassName);
    }

    public static LyricsPageTarget lyricsPage(
            ClassLoader loader, String pageClassName, String startMethodName, String cancelMethodName)
            throws ReflectiveOperationException {
        return new LyricsPageTarget(loader, pageClassName, startMethodName, cancelMethodName);
    }

    /** Reflective bindings for Apple Music's AutoMix / crossfade controller. */
    public static final class FadeControlTarget {
        private final Class<?> control;
        private final Field phase;

        FadeControlTarget(Class<?> control) throws ReflectiveOperationException {
            this.control = control;
            this.phase = declaredField(control, "fadePhase");
        }

        public void observeLifecycle(
                PluginHooks hooks,
                Class<?> holder,
                PluginObserver observer,
                Consumer<PluginRegistration> register)
                throws NoSuchMethodException {
            Method[] targets = {
                control.getDeclaredMethod("maybeStartCrossFading", holder, holder, long.class),
                control.getDeclaredMethod("maybeDoFadeOut", holder, long.class),
                control.getDeclaredMethod("doCrossFade", holder, holder, long.class),
                control.getDeclaredMethod("reset")
            };
            for (Method method : targets) {
                register.accept(hooks.observe(method, PluginHooks.PRIORITY_HIGH, observer));
            }
        }

        public interface FadeDecision {
            boolean decline(Object control, boolean idle, boolean planned, boolean computing);
        }

        public PluginRegistration hookPriority(PluginHooks hooks, Class<?> holder, FadeDecision decision)
                throws ReflectiveOperationException {
            Method canFade = control.getDeclaredMethod("canFadeBetweenPeriods", holder, holder);
            Field planned = control.getDeclaredField("transitionDataAvailable");
            Field started = control.getDeclaredField("isComputeTransitionJobExecuted");
            if (canFade.getReturnType() != boolean.class
                    || planned.getType() != boolean.class
                    || started.getType() != boolean.class) {
                return null;
            }
            planned.setAccessible(true);
            started.setAccessible(true);
            return hooks.hook(canFade, false, new PluginHook() {
                @Override public void before(PluginCall call) {
                    Object target = call.getReceiver();
                    if (target == null) return;
                    try {
                        if (phase.get(target) instanceof Enum<?> state && decision.decline(target,
                                "IDLE".equals(state.name()), planned.getBoolean(target), started.getBoolean(target))) {
                            call.returnResult(false);
                        }
                    } catch (IllegalAccessException | IllegalArgumentException ignored) {
                        // A changed host keeps full control.
                    }
                }
            });
        }

        public String readPhaseName(Object target) throws IllegalAccessException {
            Object value = phase.get(target);
            return value instanceof Enum<?> ? ((Enum<?>) value).name() : "";
        }
    }

    /** Reflective bindings for Apple Music's ExoMediaPlayer and ExoPlayer Format fields/callbacks. */
    public static final class ExoPlaybackTarget {
        private final Class<?> playerClass;
        private final Field queueField;
        private final Field readyField;
        private final Field stateField;
        private final Field currentFormatField;
        private final Field rateField;
        private final Field depthField;
        private final Field bitrateField;
        private final Field mimeField;
        private final Field codecField;
        private final Method formatChangedMethod;
        private final boolean hasPeriodArg;

        ExoPlaybackTarget(ClassLoader loader, String playerClassName, String formatClassName)
                throws ReflectiveOperationException {
            this.playerClass = Class.forName(playerClassName, false, loader);
            Class<?> format = Class.forName(formatClassName, false, loader);
            this.queueField = declaredField(playerClass, "playbackQueueId");
            this.readyField = declaredField(playerClass, "playWhenReady");
            this.stateField = declaredField(playerClass, "playbackState");
            this.currentFormatField = optionalDeclaredField(playerClass, "currentTrackFormat");
            this.rateField = format.getField("sampleRate");
            this.depthField = optionalField(format, "bitDepth");
            this.bitrateField = format.getField("bitrate");
            this.mimeField = format.getField("sampleMimeType");
            this.codecField = format.getField("codecs");

            Method twoArg = optionalDeclaredMethod(
                    playerClass, "onAudioInputFormatChanged", Object.class, format);
            if (twoArg != null) {
                this.formatChangedMethod = twoArg;
                this.hasPeriodArg = true;
            } else {
                this.formatChangedMethod = playerClass.getDeclaredMethod("onAudioInputFormatChanged", format);
                this.hasPeriodArg = false;
            }
        }

        public boolean hasPeriodArg() {
            return hasPeriodArg;
        }

        public long readQueueId(Object player) throws IllegalAccessException {
            return queueField.getLong(player);
        }

        public int readPlaybackState(Object player) throws IllegalAccessException {
            return stateField.getInt(player);
        }

        public boolean readPlayWhenReady(Object player) throws IllegalAccessException {
            return readyField.getBoolean(player);
        }

        public Object readCurrentTrackFormat(Object player) throws IllegalAccessException {
            return currentFormatField != null ? currentFormatField.get(player) : null;
        }

        public String readFormatMime(Object format) throws IllegalAccessException {
            return (String) mimeField.get(format);
        }

        public String readFormatCodecs(Object format) throws IllegalAccessException {
            return (String) codecField.get(format);
        }

        public int readFormatSampleRate(Object format) throws IllegalAccessException {
            return rateField.getInt(format);
        }

        public int readFormatBitDepth(Object format) throws IllegalAccessException {
            return depthField != null ? depthField.getInt(format) : 0;
        }

        public int readFormatBitrate(Object format) throws IllegalAccessException {
            return bitrateField.getInt(format);
        }

        public PluginRegistration observeFormatChanged(PluginHooks registry, PluginObserver observer) {
            return registry.observe(formatChangedMethod, observer);
        }

        public PluginRegistration observeOptionalMethod(
                PluginHooks registry, String name, Class<?>[] params, PluginObserver observer) {
            Method method = optionalDeclaredMethod(playerClass, name, params);
            return method == null ? null : registry.observe(method, observer);
        }
    }

    /** Reflective bindings for Apple Music's lyrics fragment and optional translation/touch extras. */
    public static final class LyricsPageTarget {
        private final ClassLoader loader;
        private final Class<?> pageClass;
        private final Method startMethod;
        private final Method cancelMethod;
        private final Method isResumedMethod;
        private final Method isHiddenMethod;
        private final Method getViewMethod;
        private final AtomicReference<Field> popupField = new AtomicReference<>();

        LyricsPageTarget(
                ClassLoader loader,
                String pageClassName,
                String startMethodName,
                String cancelMethodName)
                throws ReflectiveOperationException {
            this.loader = loader;
            this.pageClass = loader.loadClass(pageClassName);
            Class<?> timerOwner = pageClass.getSuperclass();
            if (timerOwner == null) {
                throw new IllegalStateException("Missing superclass on " + pageClassName);
            }
            this.startMethod = timerOwner.getDeclaredMethod(startMethodName);
            this.startMethod.setAccessible(true);
            this.cancelMethod = timerOwner.getDeclaredMethod(cancelMethodName);
            this.cancelMethod.setAccessible(true);
            if (startMethod.equals(cancelMethod)
                    || startMethod.getReturnType() != void.class
                    || cancelMethod.getReturnType() != void.class) {
                throw new IllegalStateException("Invalid lyrics fade timer methods");
            }
            this.isResumedMethod = pageClass.getMethod("isResumed");
            this.isHiddenMethod = pageClass.getMethod("isHidden");
            this.getViewMethod = pageClass.getMethod("getView");
        }

        public boolean isPageInstance(Object candidate) {
            return pageClass.isInstance(candidate);
        }

        public boolean isPageActive(Object page) throws ReflectiveOperationException {
            if (!Boolean.TRUE.equals(isResumedMethod.invoke(page))) return false;
            if (!Boolean.FALSE.equals(isHiddenMethod.invoke(page))) return false;
            Object view = getViewMethod.invoke(page);
            return view instanceof View && ((View) view).isShown();
        }

        public Object getPageView(Object page) throws ReflectiveOperationException {
            return getViewMethod.invoke(page);
        }

        public void invokeCancel(Object page) throws ReflectiveOperationException {
            cancelMethod.invoke(page);
        }

        public void invokeStart(Object page) throws ReflectiveOperationException {
            startMethod.invoke(page);
        }

        public PopupWindow getPopupWindow(Object page) throws ReflectiveOperationException {
            Object value = resolvePopupField().get(page);
            return value instanceof PopupWindow ? (PopupWindow) value : null;
        }

        public PluginRegistration observeOnResume(PluginHooks hooks, PluginObserver observer)
                throws NoSuchMethodException {
            return hooks.observe(pageClass.getDeclaredMethod("onResume"), observer);
        }

        public PluginRegistration observeOnHiddenChanged(PluginHooks hooks, PluginObserver observer)
                throws NoSuchMethodException {
            return hooks.observe(pageClass.getDeclaredMethod("onHiddenChanged", boolean.class), observer);
        }

        public PluginRegistration observeLifecycleMethod(
                PluginHooks hooks, String name, PluginObserver observer)
                throws NoSuchMethodException {
            return hooks.observe(pageClass.getDeclaredMethod(name), observer);
        }

        public PluginRegistration observeStartTimer(PluginHooks hooks, PluginObserver observer) {
            return hooks.observe(startMethod, observer);
        }

        public LyricsExtrasTarget resolveExtras(String clickClassName, String touchClassName)
                throws ReflectiveOperationException {
            Class<?> clickClass = loader.loadClass(clickClassName);
            Class<?> touchClass = loader.loadClass(touchClassName);
            Field clickPageField = findSingleField(clickClass, f -> f.getType() == pageClass);
            resolvePopupField(); // Validate the host field before registering observers.
            Method onClick = clickClass.getDeclaredMethod("onClick", View.class);
            Method onTouch = touchClass.getDeclaredMethod("onTouch", View.class, MotionEvent.class);
            return new LyricsExtrasTarget(clickPageField, onClick, onTouch);
        }

        private Field resolvePopupField() {
            Field cached = popupField.get();
            if (cached != null) return cached;
            Field found = findSingleField(pageClass, f -> PopupWindow.class.isAssignableFrom(f.getType()));
            popupField.compareAndSet(null, found);
            return popupField.get();
        }
    }

    /** Reflective bindings for optional lyrics translation click &amp; gesture touch listeners. */
    public static final class LyricsExtrasTarget {
        private final Field clickPageField;
        private final Method onClickMethod;
        private final Method onTouchMethod;

        LyricsExtrasTarget(Field clickPageField, Method onClickMethod, Method onTouchMethod) {
            this.clickPageField = clickPageField;
            this.onClickMethod = onClickMethod;
            this.onTouchMethod = onTouchMethod;
        }

        public Object readClickPage(Object listener) throws IllegalAccessException {
            return clickPageField.get(listener);
        }

        public PluginRegistration observeClick(PluginHooks hooks, PluginObserver observer) {
            return hooks.observe(onClickMethod, observer);
        }

        public PluginRegistration observeTouch(PluginHooks hooks, PluginObserver observer) {
            return hooks.observe(onTouchMethod, observer);
        }
    }

    private static Field declaredField(Class<?> owner, String name) throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Field optionalDeclaredField(Class<?> owner, String name) {
        try {
            return declaredField(owner, name);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static Field optionalField(Class<?> owner, String name) {
        try {
            return owner.getField(name);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static Method optionalDeclaredMethod(Class<?> owner, String name, Class<?>... params) {
        try {
            return owner.getDeclaredMethod(name, params);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Field findSingleField(Class<?> owner, Predicate<Field> predicate) {
        Field found = null;
        for (Field f : owner.getDeclaredFields()) {
            if (!predicate.test(f)) continue;
            if (found != null) {
                throw new IllegalArgumentException("Multiple matching fields on " + owner.getName());
            }
            found = f;
        }
        if (found == null) {
            throw new NoSuchElementException("Missing matching field on " + owner.getName());
        }
        found.setAccessible(true);
        return found;
    }
}
