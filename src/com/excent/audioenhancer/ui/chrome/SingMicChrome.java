package com.excent.audioenhancer.ui.chrome;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewTreeObserver;
import com.excent.audioenhancer.host.SingMaskHost;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** One session clock survives lyrics view replacement. Only the visible owner posts frames. */
public final class SingMicChrome implements AutoCloseable {
    private final BooleanSupplier enabled;
    private final AtomicBoolean resetPending = new AtomicBoolean();
    private final WeakHashMap<View, Binding> bindings = new WeakHashMap<>();
    private SingMicStateMachine state = SingMicStateMachine.REST;
    private Rect clip;
    private SingMicMask icon;
    private SingMaskHost host;
    private Binding owner;
    private String pkg;

    public SingMicChrome(BooleanSupplier enabled) {
        this.enabled = enabled;
    }

    public PluginRegistration install(ClassLoader loader, PluginHooks hooks, String packageName)
            throws ReflectiveOperationException {
        PluginRegistration registration = SingMaskHost.install(loader, hooks, this::draw);
        pkg = packageName;
        return registration;
    }

    public void bind(View control) {
        if (pkg == null || bindings.containsKey(control)) return;
        try {
            if (host == null) host = SingMaskHost.resolve(control, pkg);
            if (host == null || host.find(control) == null) return;
            if (icon == null) icon = new SingMicMask(SingMaskHost.contours(control, pkg));
            if (clip == null) clip = new Rect();
        } catch (Exception | LinkageError unsupported) {
            return;
        }
        Binding binding = new Binding(control);
        bindings.put(control, binding);
        control.addOnAttachStateChangeListener(binding);
        if (control.isAttachedToWindow()) binding.onViewAttachedToWindow(control);
    }

    /** A background disable still ends the session if ON arrives before the main queue drains. */
    public void requestRefresh(Handler main) {
        if (!enabled.getAsBoolean()) resetPending.set(true);
        if (Looper.myLooper() == main.getLooper()) refresh();
        else main.post(this::refresh);
    }

    private void reset() {
        if (owner != null) owner.stop();
        state = SingMicStateMachine.REST;
    }

    public void refresh() {
        boolean active = enabled.getAsBoolean();
        if (resetPending.getAndSet(false) || !active) reset();
        if (!active) return;
        for (Binding binding : bindings.values()) binding.onPreDraw();
    }

    private boolean draw(View view, Canvas canvas) {
        Binding current = owner;
        if (current == null || current.mask.get() != view) return false;
        View control = current.root.get();
        if (control == null || !eligible(control, view) || host.find(control) != view) {
            current.stop();
            return false;
        }
        if (!state.animating() || !canvas.getClipBounds(clip)) return false;
        Drawable drawable = host.mask(view);
        if (drawable == null || drawable.getBounds().isEmpty()) {
            current.stop();
            return false;
        }
        icon.draw(canvas, drawable.getBounds(), state);
        return true;
    }

    private boolean eligible(View root, View view) {
        if (!enabled.getAsBoolean() || view == null || !ValueAnimator.areAnimatorsEnabled()
                || !root.hasWindowFocus() || !view.hasWindowFocus() || !view.isAttachedToWindow() || !view.isShown()
                || view.getWindowVisibility() != View.VISIBLE || view.getWidth() <= 0 || view.getHeight() <= 0
                || view.getLayerType() == View.LAYER_TYPE_NONE || view.getBackground() == null
                || (view.getClipBounds(clip) && clip.isEmpty())) return false;
        boolean bound = false;
        for (View v = view; v != null; v = v.getParent() instanceof View p ? p : null) {
            if (!(v.getAlpha() > 0)) return false;
            if (v == root) bound = true;
        }
        return bound;
    }

    @Override public void close() {
        pkg = null;
        reset();
        bindings.forEach((control, binding) -> {
            control.removeOnAttachStateChangeListener(binding);
            binding.onViewDetachedFromWindow(control);
        });
        bindings.clear();
        host = null;
        icon = null;
    }

    private final class Binding implements View.OnAttachStateChangeListener,
            ViewTreeObserver.OnPreDrawListener, ViewTreeObserver.OnWindowFocusChangeListener, Runnable {
        final WeakReference<View> root;
        WeakReference<View> mask = new WeakReference<>(null);
        WeakReference<ViewTreeObserver> observer = new WeakReference<>(null);
        boolean posted;

        Binding(View control) { root = new WeakReference<>(control); }

        @Override public void onViewAttachedToWindow(View v) {
            if (v != root.get()) return;
            ViewTreeObserver tree = v.getViewTreeObserver();
            if (tree == observer.get() || !tree.isAlive()) return;
            unlisten();
            tree.addOnPreDrawListener(this);
            tree.addOnWindowFocusChangeListener(this);
            observer = new WeakReference<>(tree);
            onPreDraw();
        }

        private void unlisten() {
            ViewTreeObserver tree = observer.get();
            observer.clear();
            if (tree != null && tree.isAlive()) {
                tree.removeOnPreDrawListener(this);
                tree.removeOnWindowFocusChangeListener(this);
            }
        }

        @Override public void onViewDetachedFromWindow(View v) {
            if (v == root.get()) unlisten();
            releaseMask();
        }

        private void releaseMask() {
            View old = mask.get();
            if (old != null) old.removeOnAttachStateChangeListener(this);
            stop();
            mask.clear();
        }

        @Override public void onWindowFocusChanged(boolean focus) {
            if (!focus) stop();
            else onPreDraw();
        }

        void stop() {
            View control = root.get(), target = mask.get();
            if (posted && control != null) control.removeCallbacks(this);
            posted = false;
            if (owner == this) {
                owner = null;
                state = state.sample(SystemClock.uptimeMillis(), enabled.getAsBoolean(), false);
                if (target != null) target.invalidate();
            }
        }

        @Override public boolean onPreDraw() {
            sync(false);
            return true;
        }

        @Override public void run() {
            if (!posted) return;
            posted = false;
            sync(true);
        }

        private void sync(boolean tick) {
            View control = root.get();
            if (!enabled.getAsBoolean()) {
                reset();
                return;
            }
            if (control == null || observer.get() == null || host == null) {
                stop();
                return;
            }
            View target = host.find(control);
            if (target != mask.get()) {
                releaseMask();
                if (target != null && target.isAttachedToWindow()) {
                    mask = new WeakReference<>(target);
                    target.addOnAttachStateChangeListener(this);
                }
            }
            if ((owner != null && owner != this) || !eligible(control, target)) {
                stop();
                return;
            }
            if (owner != this) {
                Drawable drawable = host.mask(target);
                if (drawable == null || drawable.getBounds().isEmpty()) return;
            }
            state = state.sample(SystemClock.uptimeMillis(), true, true);
            if (tick || owner != this) target.invalidate();
            owner = this;
            if (!posted) {
                posted = true;
                control.postOnAnimation(this);
            }
        }
    }
}
