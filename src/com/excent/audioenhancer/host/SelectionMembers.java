package com.excent.audioenhancer.host;

import java.lang.reflect.*;
import java.util.*;

/** Shared structural lookups for selection and media source reconstruction. */
final class SelectionMembers {
    private SelectionMembers() {}

    static final String PLAY = "com.apple.android.music.playback.";
    static final String EXO = "com.google.android.exoplayer2.";
    static final String SELECT = EXO + "trackselection.DefaultTrackSelector";
    static Class<?> load(ClassLoader loader, String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    static Class<?> optionalLoad(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException ignored) {
            return null;
        }
    }

    static Method method(Class<?> owner, String name, Class<?>... args) throws NoSuchMethodException {
        Method m = owner.getDeclaredMethod(name, args);
        m.setAccessible(true);
        return m;
    }

    static Method optionalMethod(Class<?> owner, String name, Class<?>... args) {
        try {
            return method(owner, name, args);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    static Method findMethod(Class<?> owner, String name, Class<?>... args) throws NoSuchMethodException {
        try {
            Method m = owner.getMethod(name, args);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            return method(owner, name, args);
        }
    }

    static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static Field optionalField(Class<?> owner, String name) {
        try {
            return field(owner, name);
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }
    static Constructor<?> optionalConstructor(Class<?> owner, Class<?>... params) {
        try {
            Constructor<?> c = owner.getDeclaredConstructor(params);
            c.setAccessible(true);
            return c;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    static List<Constructor<?>> collectUsableConstructors(Class<?> cls) {
        List<Constructor<?>> list = new ArrayList<>();
        for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
            if (ctor.isSynthetic()) continue;
            Class<?>[] pts = ctor.getParameterTypes();
            if (pts.length > 0 && "kotlin.jvm.internal.DefaultConstructorMarker".equals(pts[pts.length - 1].getName())) {
                continue;
            }
            ctor.setAccessible(true);
            list.add(ctor);
        }
        return list;
    }

    static boolean matchesRole(Class<?> roleType, Class<?> paramType) {
        return roleType != null && paramType != Object.class && roleType.isAssignableFrom(paramType);
    }

    static boolean hasFieldOfType(Class<?> owner, Class<?> targetType) {
        if (owner == null || targetType == null || targetType == Object.class) return false;
        Class<?> c = owner;
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> ft = f.getType();
                if (ft == targetType || (ft != Object.class && targetType.isAssignableFrom(ft))) {
                    return true;
                }
            }
            c = c.getSuperclass();
        }
        return false;
    }

    static Object readFieldOrByType(Field field, Object exoPlayer, Object currentSource,
                                            Class<?> paramType) throws Exception {
        if (field != null && exoPlayer != null) {
            Object val = field.get(exoPlayer);
            if (val != null && (paramType == Object.class || paramType.isInstance(val))) {
                return val;
            }
        }
        Object fromSource = findFieldValueByType(currentSource, paramType);
        if (fromSource != null) return fromSource;
        return findFieldValueByType(exoPlayer, paramType);
    }

    static Object findFieldValueByType(Object owner, Class<?> targetType) throws Exception {
        if (owner == null || targetType == null || targetType == Object.class) return null;
        List<Field> exact = new ArrayList<>();
        List<Field> assignable = new ArrayList<>();
        Class<?> c = owner.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> ft = f.getType();
                if (ft == targetType) {
                    exact.add(f);
                } else if (ft != Object.class && targetType.isAssignableFrom(ft)) {
                    assignable.add(f);
                }
            }
            c = c.getSuperclass();
        }
        Object chosen = pickFromFields(owner, exact);
        return chosen != null ? chosen : pickFromFields(owner, assignable);
    }

    static Object pickFromFields(Object owner, List<Field> fields) throws Exception {
        if (fields.isEmpty()) return null;
        if (fields.size() == 1) {
            Field f = fields.get(0);
            f.setAccessible(true);
            return f.get(owner);
        }
        Object nonNull = null;
        int nonNullCount = 0;
        for (Field f : fields) {
            f.setAccessible(true);
            Object v = f.get(owner);
            if (v != null) {
                nonNull = v;
                nonNullCount++;
            }
        }
        return nonNullCount == 1 ? nonNull : null;
    }

    static Boolean findUniqueBooleanField(Object owner) throws Exception {
        if (owner == null) return Boolean.FALSE;
        List<Field> boolFields = new ArrayList<>();
        Class<?> c = owner.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (f.getType() == boolean.class) boolFields.add(f);
            }
            c = c.getSuperclass();
        }
        if (boolFields.size() == 1) {
            Field f = boolFields.get(0);
            f.setAccessible(true);
            return (Boolean) f.get(owner);
        }
        return Boolean.FALSE;
    }

    static Object defaultPrimitiveValue(Class<?> pt) {
        if (pt == long.class) return 0L;
        if (pt == float.class) return 0.0f;
        if (pt == double.class) return 0.0d;
        if (pt == short.class) return (short) 0;
        if (pt == byte.class) return (byte) 0;
        if (pt == char.class) return '\0';
        return 0;
    }
}
