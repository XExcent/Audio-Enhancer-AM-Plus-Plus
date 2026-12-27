package com.excent.audioenhancer;

import android.content.res.Resources;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Top-level and second-level native audio quality settings takeover.
 * Discovers category and row model classes/constructors/fields purely structurally so it works
 * across Apple Music 7.0.x, 7.1.0-beta (1629 -repackageclasses ""), and future updates without
 * colliding with AM++'s SettingsViewModel.getPreferenceItems hook.
 */
final class NativeQualityPage implements AutoCloseable {
    private static final String MODEL = "com.apple.android.music.settings2.model.";
    static final String NOTICE = "请在「音质增强」插件中调整此设置";

    private final PluginContext context;
    private final BooleanSupplier active;
    private final BooleanSupplier nativeDolbySupported;
    private final Resources resources;
    private final int spatialId, downloadSpatialId, qualityId;
    private final Class<?> vmTop, vmQuality, categoryClass;
    private final Method audioCategoryMethod, downloadsCategoryMethod, qualityItemsMethod;
    private final Constructor<?> categoryCtor;
    private final boolean categoryCtorFull;
    private final Field categoryTitle, categoryItems, categoryFooter;
    private final Map<Class<?>, RowAdapter> rowAdapters = new ConcurrentHashMap<>();
    private final HookGroup registrations;

    NativeQualityPage(PluginContext context, BooleanSupplier active) throws ReflectiveOperationException {
        this(context, active, () -> true);
    }

    NativeQualityPage(
            PluginContext context,
            BooleanSupplier active,
            BooleanSupplier nativeDolbySupported) throws ReflectiveOperationException {
        this.context = context;
        registrations = new HookGroup(context);
        this.active = active;
        this.nativeDolbySupported = nativeDolbySupported != null ? nativeDolbySupported : () -> false;
        this.resources = context.getApplication().getResources();
        this.spatialId = optionalStringId("settings_dolby_atmos_preference_title");
        this.downloadSpatialId = optionalStringId("setting_dolby_atmos_download_title");
        this.qualityId = optionalStringId("settings_audio_quality_preference_title");

        this.vmTop = type(MODEL + "SettingsViewModel");
        this.vmQuality = type(MODEL + "AudioQualitySettingsViewModel");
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

    private int optionalStringId(String key) {
        try {
            return resources.getIdentifier(key, "string", context.getHostPackageName());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private String stringOrNull(int id) {
        if (id == 0) return null;
        try {
            return resources.getString(id);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, context.getHostClassLoader());
    }

    void install() {
        registrations.requireInstallAllowed();
        registrations.add(hookTopLevelCategory(audioCategoryMethod, false, "接管一级音频设置分类失败"));
        registrations.add(hookTopLevelCategory(downloadsCategoryMethod, true, "接管一级下载设置分类失败"));
        registrations.add(context.getHooks().hook(qualityItemsMethod, false, new PluginHook() {
            @Override public void after(PluginCall call) {
                try {
                    if (!active.getAsBoolean() || call.getThrowable() != null) return;
                    Object result = call.getResult();
                    if (!(result instanceof List<?>)) return;
                    List<Object> replaced = transformAudioQualityItems((List<?>) result);
                    if (replaced != null) call.returnResult(replaced);
                } catch (Throwable error) {
                    context.log("接管音频质量二级设置页失败", error);
                }
            }
        }));
    }

    private PluginRegistration hookTopLevelCategory(Method target, boolean downloads, String errorLog) {
        return context.getHooks().hook(target, false, new PluginHook() {
            @Override public void after(PluginCall call) {
                try {
                    if (!active.getAsBoolean() || call.getThrowable() != null) return;
                    Object replaced = transformTopLevelCategory(call.getResult(), downloads);
                    if (replaced != null) call.returnResult(replaced);
                } catch (Throwable error) {
                    context.log(errorLog, error);
                }
            }
        });
    }

    Object transformTopLevelCategory(Object elem, boolean downloads) throws ReflectiveOperationException {
        if (!categoryClass.isInstance(elem)) return null;
        List<?> rows = (List<?>) categoryItems.get(elem);
        if (rows == null || rows.isEmpty()) return null;
        String spatialTitle = stringOrNull(downloads ? downloadSpatialId : spatialId);
        String audioQualityTitle = downloads ? null : stringOrNull(qualityId);
        List<Object> changedRows = null;
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            Object row = rows.get(rowIndex);
            if (row == null) continue;
            RowAdapter adapter = adapterFor(row.getClass());
            if (adapter == RowAdapter.UNSUPPORTED) continue;
            String title = adapter.readTitle(row);
            Object replacement = null;
            if (adapter.kind == RowAdapter.Kind.TOGGLE && spatialTitle != null && spatialTitle.equals(title)) {
                // The host omits these rows when unavailable. Only recheck a visible matching row;
                // a failed Dolby probe must not prevent the separate Audio Quality link takeover.
                try {
                    if (!nativeDolbySupported.getAsBoolean()) continue;
                } catch (Throwable ignored) {
                    continue;
                }
                replacement = adapter.copyDisabled(row, title, NOTICE);
            } else if (!downloads && adapter.kind == RowAdapter.Kind.LINK
                    && audioQualityTitle != null && audioQualityTitle.equals(title)) {
                replacement = adapter.copyDisabled(row, title, NOTICE);
            }
            if (replacement != null) {
                if (changedRows == null) changedRows = new ArrayList<>(rows);
                changedRows.set(rowIndex, replacement);
            }
        }
        if (changedRows == null) return null;
        String title = (String) categoryTitle.get(elem);
        return newCategory(title != null ? title : "", changedRows, (CharSequence) categoryFooter.get(elem));
    }

    List<Object> transformAudioQualityItems(List<?> items) throws ReflectiveOperationException {
        if (items == null || items.isEmpty()) return null;
        List<Object> changedItems = null;
        for (int catIndex = 0; catIndex < items.size(); catIndex++) {
            Object elem = items.get(catIndex);
            if (!categoryClass.isInstance(elem)) continue;
            List<?> rows = (List<?>) categoryItems.get(elem);
            if (rows == null) continue;
            List<Object> disabledRows = new ArrayList<>(rows.size());
            for (Object row : rows) {
                RowAdapter adapter = row == null ? RowAdapter.UNSUPPORTED : adapterFor(row.getClass());
                if (adapter != RowAdapter.UNSUPPORTED) {
                    String title = adapter.readTitle(row);
                    if (title != null) {
                        Object copy = adapter.copyDisabled(row, title, adapter.readSummary(row));
                        if (copy != null) {
                            disabledRows.add(copy);
                            continue;
                        }
                    }
                }
                disabledRows.add(row);
            }
            if (changedItems == null) changedItems = new ArrayList<>(items);
            String title = (String) categoryTitle.get(elem);
            changedItems.set(catIndex, newCategory(title != null ? title : "", disabledRows, NOTICE));
        }
        return changedItems;
    }

    private Object newCategory(String title, List<Object> rows, CharSequence footer) throws ReflectiveOperationException {
        if (categoryCtorFull) {
            return categoryCtor.newInstance(title, true, rows, footer, true, 0f);
        }
        return categoryCtor.newInstance(title, rows, footer, 0);
    }

    private RowAdapter adapterFor(Class<?> rowClass) {
        return rowAdapters.computeIfAbsent(rowClass, NativeQualityPage::inspectRowAdapter);
    }

    private static final class RowAdapter {
        enum Kind { TOGGLE, LINK, UNKNOWN }

        static final RowAdapter UNSUPPORTED = new RowAdapter(Kind.UNKNOWN);

        final Kind kind;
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

        String readTitle(Object row) throws ReflectiveOperationException {
            if (titleGetter != null) {
                Object val = titleGetter.invoke(row);
                if (val instanceof String) return (String) val;
            }
            return (String) titleField.get(row);
        }

        String readSummary(Object row) throws ReflectiveOperationException {
            return summaryField == null ? null : (String) summaryField.get(row);
        }

        Object copyDisabled(Object row, String title, String summary) throws ReflectiveOperationException {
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

    @Override public void close() {
        registrations.close();
    }
}
