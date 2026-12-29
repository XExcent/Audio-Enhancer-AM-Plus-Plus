package com.excent.audioenhancer.host;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Structural settings2 bindings, scoped to a single host class loader. */
public final class NativeSettingsHostTargets {
    private static final String MODEL = "com.apple.android.music.settings2.model.";
    private final Class<?> vmTop, vmQuality, categoryClass;
    public final Method audioCategoryMethod, downloadsCategoryMethod, qualityItemsMethod;
    private final Constructor<?> categoryCtor;
    private final boolean categoryCtorFull;
    private final Field categoryTitle, categoryItems, categoryFooter;
    private final Map<Class<?>, RowAdapter> rowAdapters = new ConcurrentHashMap<>();

    public NativeSettingsHostTargets(ClassLoader loader) throws ReflectiveOperationException {
        this.vmTop = Class.forName(MODEL + "SettingsViewModel", false, loader);
        this.vmQuality = Class.forName(MODEL + "AudioQualitySettingsViewModel", false, loader);
        this.audioCategoryMethod = findUniqueMethod(vmTop, "getAudioCategory", null);
        this.categoryClass = audioCategoryMethod.getReturnType();
        this.downloadsCategoryMethod = findUniqueMethod(vmTop, "getDownloadsCategory", categoryClass);
        this.qualityItemsMethod = findUniqueMethod(vmQuality, "getPreferenceItems", List.class);

        this.categoryTitle = findFirstFieldOfType(categoryClass, String.class);
        this.categoryItems = findFirstFieldOfType(categoryClass, List.class);
        this.categoryFooter = findExactFieldOfType(categoryClass, CharSequence.class);
        if (categoryTitle == null || categoryItems == null || categoryFooter == null) {
            throw new NoSuchFieldException("Missing category fields on " + categoryClass.getName());
        }

        Constructor<?> defaultCtor = findConstructor(categoryClass,
                String.class, List.class, CharSequence.class, int.class);
        if (defaultCtor != null) {
            this.categoryCtor = defaultCtor;
            this.categoryCtorFull = false;
        } else {
            Constructor<?> fullCtor = findConstructor(categoryClass,
                    String.class, boolean.class, List.class, CharSequence.class, boolean.class, float.class);
            if (fullCtor == null) {
                throw new NoSuchMethodException("Missing PreferenceCategory copy constructor");
            }
            this.categoryCtor = fullCtor;
            this.categoryCtorFull = true;
        }
    }

    public List<?> rows(Object elem) throws IllegalAccessException {
        return categoryClass.isInstance(elem) ? (List<?>) categoryItems.get(elem) : null;
    }

    public Object copyCategory(Object elem, List<Object> rows, CharSequence footer) throws ReflectiveOperationException {
        String title = (String) categoryTitle.get(elem);
        return newCategory(title != null ? title : "", rows,
                footer != null ? footer : (CharSequence) categoryFooter.get(elem));
    }

    private Object newCategory(String title, List<Object> rows, CharSequence footer) throws ReflectiveOperationException {
        if (categoryCtorFull) {
            return categoryCtor.newInstance(title, true, rows, footer, true, 0f);
        }
        return categoryCtor.newInstance(title, rows, footer, 0);
    }

    public RowAdapter adapterFor(Class<?> rowClass) {
        return rowAdapters.computeIfAbsent(rowClass, NativeSettingsHostTargets::inspectRowAdapter);
    }

    public static final class RowAdapter {
        public enum Kind { TOGGLE, LINK, UNKNOWN }

        public static final RowAdapter UNSUPPORTED = new RowAdapter(Kind.UNKNOWN);

        public final Kind kind;
        final Constructor<?> ctor;
        final boolean fullLinkCtor;
        final Method titleGetter;
        final Field titleField, summaryField, checkedField, valueField, artworkField, callbackField;
        final Field flagG, flagH, flagI;

        private RowAdapter(Kind kind) {
            this(kind, null, false, null, null, null, null, null, null, null, null, null, null);
        }

        RowAdapter(
                Kind kind,
                Constructor<?> ctor,
                boolean fullLinkCtor,
                Method titleGetter,
                Field titleField,
                Field summaryField,
                Field checkedField,
                Field valueField,
                Field artworkField,
                Field callbackField,
                Field flagG,
                Field flagH,
                Field flagI) {
            this.kind = kind;
            this.ctor = ctor;
            this.fullLinkCtor = fullLinkCtor;
            this.titleGetter = titleGetter;
            this.titleField = titleField;
            this.summaryField = summaryField;
            this.checkedField = checkedField;
            this.valueField = valueField;
            this.artworkField = artworkField;
            this.callbackField = callbackField;
            this.flagG = flagG;
            this.flagH = flagH;
            this.flagI = flagI;
        }

        public String readTitle(Object row) throws ReflectiveOperationException {
            if (titleGetter != null) {
                Object val = titleGetter.invoke(row);
                if (val instanceof String) return (String) val;
            }
            return (String) titleField.get(row);
        }

        public String readSummary(Object row) throws ReflectiveOperationException {
            return summaryField == null ? null : (String) summaryField.get(row);
        }

        public Object copyDisabled(Object row, String title, String summary) throws ReflectiveOperationException {
            if (kind == Kind.TOGGLE) {
                Object callback = callbackField.get(row);
                if (callback == null) return null;
                return ctor.newInstance(checkedField.getBoolean(row), title, summary, false, callback);
            }
            if (kind == Kind.LINK) {
                Object value = valueField != null ? valueField.get(row) : null;
                Object artwork = artworkField != null ? artworkField.get(row) : null;
                if (fullLinkCtor) {
                    return ctor.newInstance(
                            title, summary, false, value, artwork,
                            flagG != null && flagG.getBoolean(row),
                            flagH != null && flagH.getBoolean(row),
                            flagI != null && flagI.getBoolean(row),
                            null);
                }
                int mask = (flagG != null && !flagG.getBoolean(row) ? 64 : 0)
                        | (flagH != null && !flagH.getBoolean(row) ? 128 : 0)
                        | (flagI != null && !flagI.getBoolean(row) ? 256 : 0);
                return ctor.newInstance(title, summary, false, value, artwork, null, mask);
            }
            return null;
        }
    }

    private static RowAdapter inspectRowAdapter(Class<?> rowClass) {
        List<Field> strings = new ArrayList<>();
        List<Field> booleans = new ArrayList<>();
        List<Field> objects = new ArrayList<>();
        for (Field f : rowClass.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            Class<?> ft = f.getType();
            if (ft == String.class) strings.add(f);
            else if (ft == boolean.class) booleans.add(f);
            else if (!ft.isPrimitive()) objects.add(f);
        }
        Comparator<Field> byName = Comparator.comparing(Field::getName);
        strings.sort(byName);
        booleans.sort(byName);

        Method titleGetter = null;
        for (Method m : rowClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 0
                    && m.getReturnType() == String.class
                    && !"toString".equals(m.getName())) {
                m.setAccessible(true);
                titleGetter = m;
                break;
            }
        }

        // Toggle pattern: (boolean, String, String, boolean, callback)
        for (Constructor<?> c : rowClass.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 5 && p[0] == boolean.class && p[1] == String.class
                    && p[2] == String.class && p[3] == boolean.class && !p[4].isPrimitive()
                    && strings.size() >= 2 && booleans.size() >= 2) {
                Field callback = findAssignableField(objects, p[4], null);
                if (callback != null) {
                    c.setAccessible(true);
                    return new RowAdapter(
                            RowAdapter.Kind.TOGGLE, c, false, titleGetter,
                            strings.get(0), strings.get(1), booleans.get(0),
                            null, null, callback, null, null, null);
                }
            }
        }

        // Link pattern (7-arg default-mask ctor): (String, String, boolean, String, artwork, action, int)
        for (Constructor<?> c : rowClass.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 7 && p[0] == String.class && p[1] == String.class
                    && p[2] == boolean.class && p[3] == String.class
                    && !p[4].isPrimitive() && !p[5].isPrimitive() && p[6] == int.class
                    && strings.size() >= 3 && booleans.size() >= 4) {
                Field artwork = findAssignableField(objects, p[4], null);
                Field action = findAssignableField(objects, p[5], artwork);
                c.setAccessible(true);
                return new RowAdapter(
                        RowAdapter.Kind.LINK, c, false, titleGetter,
                        strings.get(0), strings.get(1), null,
                        strings.get(2), artwork, action,
                        booleans.get(1), booleans.get(2), booleans.get(3));
            }
            if (p.length == 9 && p[0] == String.class && p[1] == String.class
                    && p[2] == boolean.class && p[3] == String.class
                    && !p[4].isPrimitive() && p[5] == boolean.class && p[6] == boolean.class
                    && p[7] == boolean.class && !p[8].isPrimitive()
                    && strings.size() >= 3 && booleans.size() >= 4) {
                Field artwork = findAssignableField(objects, p[4], null);
                c.setAccessible(true);
                return new RowAdapter(
                        RowAdapter.Kind.LINK, c, true, titleGetter,
                        strings.get(0), strings.get(1), null,
                        strings.get(2), artwork, null,
                        booleans.get(1), booleans.get(2), booleans.get(3));
            }
        }
        return RowAdapter.UNSUPPORTED;
    }

    private static Field findAssignableField(List<Field> candidates, Class<?> targetType, Field exclude) {
        Field exact = null;
        for (Field f : candidates) {
            if (f == exclude) continue;
            if (f.getType() == targetType) {
                exact = f;
                break;
            }
        }
        if (exact != null) return exact;
        for (Field f : candidates) {
            if (f == exclude) continue;
            if (targetType.isAssignableFrom(f.getType())) return f;
        }
        return null;
    }

    private static Method findUniqueMethod(Class<?> owner, String name, Class<?> expectedReturnType)
            throws NoSuchMethodException {
        Method found = null;
        for (Method candidate : owner.getDeclaredMethods()) {
            if (name.equals(candidate.getName())
                    && candidate.getReturnType() != void.class
                    && (expectedReturnType == null || expectedReturnType.isAssignableFrom(candidate.getReturnType()))) {
                if (found != null) {
                    throw new NoSuchMethodException(owner.getName() + "." + name + " is ambiguous");
                }
                found = candidate;
            }
        }
        if (found == null) {
            throw new NoSuchMethodException(owner.getName() + "." + name);
        }
        found.setAccessible(true);
        return found;
    }

    private static Field findFirstFieldOfType(Class<?> owner, Class<?> type) {
        List<Field> matches = new ArrayList<>();
        for (Field f : owner.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && type.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                matches.add(f);
            }
        }
        if (matches.isEmpty()) return null;
        matches.sort(Comparator.comparing(Field::getName));
        return matches.get(0);
    }

    private static Field findExactFieldOfType(Class<?> owner, Class<?> exactType) {
        for (Field f : owner.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == exactType) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Constructor<?> findConstructor(Class<?> owner, Class<?>... params) {
        try {
            Constructor<?> c = owner.getDeclaredConstructor(params);
            c.setAccessible(true);
            return c;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

}
