package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;
import java.util.*;

/** The 1626 page models are copied; native saved preferences are never changed. */
final class NativeQualityPage {
    private static final String MODEL = "com.apple.android.music.settings2.model.";
    private static final String NOTICE = "已被音质增强插件接管";
    private final Class<?> category, toggle, link;
    private final Constructor<?> categoryConstructor, toggleConstructor, linkConstructor;
    private final Map<String, Field> fields = new HashMap<>();
    private final PluginContext context;

    NativeQualityPage(PluginContext context) throws ReflectiveOperationException {
        this.context = context;
        category = type(MODEL + "b$a");
        toggle = type(MODEL + "b$b$e");
        link = type(MODEL + "b$b$b");
        categoryConstructor = category.getConstructor(String.class, List.class, CharSequence.class, int.class);
        toggleConstructor = toggle.getConstructor(boolean.class, String.class, String.class, boolean.class, type("oi.l"));
        linkConstructor = link.getConstructor(String.class, String.class, boolean.class, String.class,
                type("Sa.M"), type("oi.a"), int.class);
        for (Class<?> owner : Arrays.asList(category, toggle, link)) {
            for (Field field : owner.getDeclaredFields()) {
                field.setAccessible(true);
                fields.put(owner.getName() + ":" + field.getName(), field);
            }
        }
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, context.getHostClassLoader());
    }
    private Object field(Object item, String name) throws IllegalAccessException {
        return fields.get(item.getClass().getName() + ":" + name).get(item);
    }

    void install() throws ReflectiveOperationException {
        Method target = type(MODEL + "AudioQualitySettingsViewModel").getDeclaredMethod(
                "getPreferenceItems", type("oi.a"), type("oi.a"), type("oi.a"));
        context.getHooks().hook(target, true, new PluginHook() {
            @Override public void after(PluginCall call) throws Exception {
                if (call.getThrowable() == null && call.getResult() instanceof List<?>) {
                    call.returnResult(disabledPage((List<?>) call.getResult()));
                }
            }
        });
    }

    List<Object> disabledPage(List<?> original) throws ReflectiveOperationException {
        List<Object> result = new ArrayList<>();
        for (Object item : original) result.add(disabled(item));
        // An ordinary native category footer remains readable and scrolls with the page.
        result.add(categoryConstructor.newInstance("", Collections.emptyList(), NOTICE, 0));
        return result;
    }

    private Object disabled(Object item) throws ReflectiveOperationException {
        if (category.isInstance(item)) {
            List<Object> children = new ArrayList<>();
            for (Object child : (List<?>) field(item, "c")) children.add(disabled(child));
            return categoryConstructor.newInstance(field(item, "a"), children, field(item, "d"), 0);
        }
        if (toggle.isInstance(item)) {
            return toggleConstructor.newInstance(field(item, "b"), field(item, "c"), field(item, "d"),
                    false, field(item, "f"));
        }
        if (link.isInstance(item)) {
            int mask = ((boolean) field(item, "g") ? 0 : 64)
                    | ((boolean) field(item, "h") ? 0 : 128) | ((boolean) field(item, "i") ? 0 : 256);
            return linkConstructor.newInstance(field(item, "b"), field(item, "c"), false,
                    field(item, "e"), field(item, "f"), null, mask);
        }
        throw new IllegalStateException("Unexpected audio quality preference: " + item.getClass().getName());
    }
}
