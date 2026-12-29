package com.excent.audioenhancer.ui.chrome;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Decorative glints on the *active glyph* of the lyrics slider, not on the quality badge.
 * Only a Drawable is added to ViewOverlay: gestures, accessibility, mask/fill, and hit area are the host's.
 */
public final class SingSliderGlints implements AutoCloseable {
    private final BooleanSupplier singing;
    private final LongSupplier frames;
    private final WeakHashMap<View, WeakReference<Binding>> bindings = new WeakHashMap<>();

    public SingSliderGlints(BooleanSupplier singing, LongSupplier frames) {
        this.singing = singing;
        this.frames = frames;
    }

    /** Main thread. Registration is idempotent across constructor chaining / page rebinds. */
    public void bind(View control, View on, ImageView off) {
        WeakReference<Binding> ref = bindings.get(control);
        Binding old = ref == null ? null : ref.get();
        if (old != null && old.glyph == on && old.off == off) return;
        if (old != null) old.close();
        if (on == null) { bindings.remove(control); return; }
        Binding binding = new Binding(control, on, off, singing, frames);
        bindings.put(control, new WeakReference<>(binding));
        binding.install();
    }

    /** Called by the existing Sing-mode notification; inactive lyrics pages require no per-frame listener. */
    public void stateChanged() {
        for (WeakReference<Binding> ref : bindings.values()) {
            Binding binding = ref.get();
            if (binding != null) binding.refresh();
        }
    }

    @Override public void close() {
        for (WeakReference<Binding> ref : bindings.values()) {
            Binding binding = ref.get();
            if (binding != null) binding.close();
        }
        bindings.clear();
    }

    private static final class Binding implements View.OnAttachStateChangeListener,
            ViewTreeObserver.OnPreDrawListener, ViewTreeObserver.OnWindowFocusChangeListener, Runnable {
        final View control, glyph;
        final ImageView off;
        final BooleanSupplier singing;
        final LongSupplier frames;
        final SingSliderMotion motion = new SingSliderMotion();
        final Ink ink = new Ink(motion);
        final RectF rect = new RectF();
        final int[] from = new int[2], to = new int[2];
        ViewTreeObserver observer;
        boolean attachedInk, scheduled, retired;

        Binding(View control, View glyph, ImageView off, BooleanSupplier singing, LongSupplier frames) {
            this.control = control; this.glyph = glyph; this.off = off;
            this.singing = singing; this.frames = frames;
        }

        void install() {
            glyph.addOnAttachStateChangeListener(this);
            refresh();
        }
        void close() {
            if (retired) return;
            // Android may already be iterating a snapshot of attach listeners during a synchronous rebind.
            retired = true;
            glyph.removeOnAttachStateChangeListener(this);
            onViewDetachedFromWindow(glyph);
        }

        @Override public void onViewAttachedToWindow(View v) { refresh(); }
        void refresh() {
            if (retired || !singing.getAsBoolean() || !glyph.isAttachedToWindow()) { unwatch(); return; }
            if (observer != null && observer.isAlive()) return;
            observer = glyph.getViewTreeObserver();
            observer.addOnPreDrawListener(this);
            observer.addOnWindowFocusChangeListener(this);
            glyph.invalidate();
        }
        @Override public void onViewDetachedFromWindow(View v) { unwatch(); }
        private void unwatch() {
            if (observer != null && observer.isAlive()) {
                observer.removeOnPreDrawListener(this);
                observer.removeOnWindowFocusChangeListener(this);
            }
            observer = null;
            stop();
        }
        @Override public void onWindowFocusChanged(boolean focus) {
            if (retired) return;
            if (!focus) stop();
            else glyph.invalidate();
        }

        private boolean eligible() {
            if (retired || !singing.getAsBoolean() || !glyph.isAttachedToWindow() || !glyph.hasWindowFocus()
                    || glyph.getWindowVisibility() != View.VISIBLE || !control.isEnabled()
                    || !glyph.isShown() || !ValueAnimator.areAnimatorsEnabled()) return false;
            boolean belongsToControl = false;
            for (View node = glyph; node != null;) {
                if (node == control) belongsToControl = true;
                if (node.getAlpha() <= .01f) return false;
                ViewParent parent = node.getParent();
                node = parent instanceof View ? (View) parent : null;
            }
            return belongsToControl;
        }
        @Override public boolean onPreDraw() {
            if (!eligible()) { stop(); return true; }
            boolean moving = motion.update(true, frames.getAsLong(), SystemClock.uptimeMillis());
            if (!moving || !position()) { removeInk(); return true; }
            if (!attachedInk) {
                glyph.getOverlay().add(ink);
                attachedInk = true;
            }
            if (!scheduled) {
                scheduled = true;
                glyph.postOnAnimationDelayed(this, 24L);
            }
            return true;
        }
        /** Never poll a paused/hidden control. Host redraws on playback/layout changes wake the observer. */
        @Override public void run() {
            scheduled = false;
            if (!eligible()) { stop(); return; }
            if (attachedInk) ink.invalidateSelf();
        }
        private void stop() { motion.clear(); removeInk(); }
        private void removeInk() {
            if (scheduled) { glyph.removeCallbacks(this); scheduled = false; }
            if (attachedInk) { glyph.getOverlay().remove(ink); attachedInk = false; }
        }

        /** Locate the existing glyph, not the centre of a tall slider, which moves during a drag. */
        private boolean position() {
            int w = glyph.getWidth(), h = glyph.getHeight();
            if (w <= 0 || h <= 0) return false;
            float density = glyph.getResources().getDisplayMetrics().density;
            // An off-state ImageView can remain measured while invisible and share the on-state anchor.
            // Only accept its actual mapped icon if wholly within the active slot.
            if (off != null && off.isAttachedToWindow() && off.getVisibility() != View.GONE
                    && off.getWidth() > 0 && off.getHeight() > 0) {
                Drawable icon = off.getDrawable();
                if (icon != null && !icon.getBounds().isEmpty()) {
                    rect.set(icon.getBounds());
                    off.getImageMatrix().mapRect(rect);
                    off.getLocationInWindow(from);
                    glyph.getLocationInWindow(to);
                    rect.offset(from[0] - to[0] + off.getPaddingLeft() - off.getScrollX(),
                                from[1] - to[1] + off.getPaddingTop() - off.getScrollY());
                    if (rect.left >= -.5f && rect.top >= -.5f && rect.right <= w + .5f && rect.bottom <= h + .5f
                            && smallSquare(rect.width(), rect.height(), density)) return bounds(rect);
                }
            }
            // Some builds give vocal_on its own icon-sized mask view, with no laid-out off sibling.
            rect.set(glyph.getPaddingLeft(), glyph.getPaddingTop(),
                    w - glyph.getPaddingRight(), h - glyph.getPaddingBottom());
            if (!smallSquare(rect.width(), rect.height(), density)) return false;
            return bounds(rect);
        }
        private static boolean smallSquare(float w, float h, float d) {
            return w >= 9*d && h >= 9*d && Math.max(w,h) <= 60*d && Math.min(w,h) >= .82f*Math.max(w,h);
        }
        private boolean bounds(RectF area) {
            ink.setBounds(Math.round(area.left), Math.round(area.top), Math.round(area.right), Math.round(area.bottom));
            return !ink.getBounds().isEmpty();
        }
    }

    /** Existing host microphone and stars remain intact; brief local highlights never draw a second mic. */
    private static final class Ink extends Drawable {
        final SingSliderMotion motion;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path ray = new Path();
        Ink(SingSliderMotion motion) {
            this.motion = motion;
            ray.moveTo(0,-1); ray.quadTo(.09f,-.12f,.76f,0); ray.quadTo(.1f,.13f,0,1);
            ray.quadTo(-.09f,.13f,-.76f,0); ray.quadTo(-.09f,-.12f,0,-1); ray.close();
        }
        @Override public void draw(Canvas c) {
            Rect b = getBounds(); float side = Math.min(b.width(), b.height());
            long now = SystemClock.uptimeMillis();
            for (int i=0; i<3; i++) {
                float p = motion.pulse(i,now);
                if (p <= .015f) continue;
                float x = i==0 ? .24f : i==1 ? .79f : .50f;
                float y = i==0 ? .30f : i==1 ? .68f : .84f;
                float r = side*(i==1 ? .128f : .094f)*(.35f + .65f*p);
                int save = c.save();
                c.translate(b.exactCenterX() + (x-.5f)*side, b.exactCenterY() + (y-.5f)*side);
                c.scale(r,r);
                // A very soft dark rim keeps a white glint legible on the white half of the native fill.
                paint.setColor(Color.argb((int)(60*p),33,30,38)); c.drawPath(ray,paint);
                c.scale(.78f,.78f); paint.setColor(Color.argb((int)(226*p),255,255,255)); c.drawPath(ray,paint);
                c.restoreToCount(save);
            }
        }
        @Override public void setAlpha(int alpha) {} // Internal overlay only; visibility follows its host.
        @Override public void setColorFilter(ColorFilter filter) {}
        @SuppressWarnings("deprecation") @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
