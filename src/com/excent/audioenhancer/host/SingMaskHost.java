package com.excent.audioenhancer.host;

import android.content.res.XmlResourceParser;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.view.View;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.lang.reflect.Method;

/** The 1635 MaskingView contract. Resolve only within the host class loader. */
public final class SingMaskHost {
    private static final String MASK_CLASS = "com.apple.android.music.common.views.MaskingView";
    public interface Renderer {
        boolean draw(View mask, Canvas canvas);
    }

    private final Method drawable;
    private final int id;

    private SingMaskHost(Method drawable, int id) {
        this.drawable = drawable;
        this.id = id;
    }

    public static PluginRegistration install(ClassLoader loader, PluginHooks hooks, Renderer renderer)
            throws ReflectiveOperationException {
        Class<?> type = loader.loadClass(MASK_CLASS);
        Method onDraw = type.getDeclaredMethod("onDraw", Canvas.class);
        return hooks.intercept(onDraw, false, chain -> {
            if (chain.getThisObject() instanceof View view && chain.getArg(0) instanceof Canvas canvas) {
                try {
                    if (renderer.draw(view, canvas)) return null;
                } catch (RuntimeException | LinkageError ignored) {
                    // Fail open. Never retry a throwing host implementation.
                }
            }
            return chain.proceed();
        });
    }

    public static SingMaskHost resolve(View control, String pkg) throws ReflectiveOperationException {
        int id = control.getResources().getIdentifier("vocal_on", "id", pkg);
        View mask = id == 0 ? null : control.findViewById(id);
        if (mask == null || !mask.getClass().getName().equals(MASK_CLASS)) return null;
        return new SingMaskHost(mask.getClass().getMethod("getDrawableMask"), id);
    }

    public View find(View control) {
        View mask = control.findViewById(id);
        return drawable.getDeclaringClass().isInstance(mask) ? mask : null;
    }

    public Drawable mask(View view) {
        try {
            // b(Drawable) has already applied both getMask*() values (including
            // intrinsic fallbacks), integer gravity and padding to these bounds.
            return (Drawable) drawable.invoke(view);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    /** Use the installed host's own six contours, without shipping artwork. */
    public static String contours(View view, String pkg) throws Exception {
        int res = view.getResources().getIdentifier("ic_nowplaying_vocal", "drawable", pkg);
        if (res == 0) return null;
        String ns = "http://schemas.android.com/apk/res/android";
        try (XmlResourceParser xml = view.getResources().getXml(res)) {
            String path = null;
            while (xml.next() != XmlResourceParser.END_DOCUMENT) {
                if (xml.getEventType() != XmlResourceParser.START_TAG) continue;
                if ("vector".equals(xml.getName())) {
                    if (xml.getAttributeFloatValue(ns, "viewportWidth", 0) != 36
                            || xml.getAttributeFloatValue(ns, "viewportHeight", 0) != 36) return null;
                } else if ("path".equals(xml.getName()) && path == null) {
                    path = xml.getAttributeValue(ns, "pathData");
                } else return null;
            }
            return path;
        }
    }
}
