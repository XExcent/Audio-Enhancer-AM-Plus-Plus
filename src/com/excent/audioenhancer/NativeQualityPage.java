package com.excent.audioenhancer;

import android.content.res.Resources;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Top-level and second-level native audio quality settings takeover for Apple Music 1626. */
final class NativeQualityPage implements AutoCloseable {
    private static final String MODEL = "com.apple.android.music.settings2.model.";
    static final String NOTICE = "该选项已被音质增强插件接管";
    private final PluginContext context;
    private final BooleanSupplier active;
    private final Class<?> category, toggle, link;
    private final Constructor<?> categoryCopy, toggleCopy, linkCopy;
    private final Field categoryTitle, categoryItems, categoryFooter;
    private final Field toggleTitle, toggleSummary, checked, onChanged;
    private final Field linkTitle, linkSummary, linkValue, linkArtwork, linkG, linkH, linkI;
    private final Resources resources;
    private final int spatial, downloadSpatial, quality;
    private final List<PluginRegistration> registrations = new ArrayList<>(3);

    NativeQualityPage(PluginContext context, BooleanSupplier active) throws ReflectiveOperationException {
        this.context = context;
        this.active = active;
        resources = context.getApplication().getResources();
        spatial = stringId("settings_dolby_atmos_preference_title");
        downloadSpatial = stringId("setting_dolby_atmos_download_title");
        quality = stringId("settings_audio_quality_preference_title");
        category = type(MODEL + "b$a");
        toggle = type(MODEL + "b$b$e");
        link = type(MODEL + "b$b$b");
        categoryCopy = category.getConstructor(String.class, List.class, CharSequence.class, int.class);
        toggleCopy = toggle.getConstructor(boolean.class, String.class, String.class, boolean.class, type("oi.l"));
        linkCopy = link.getConstructor(String.class, String.class, boolean.class, String.class,
                type("Sa.M"), type("oi.a"), int.class);
        categoryTitle = category.getField("a");
        categoryItems = category.getField("c");
        categoryFooter = category.getField("d");
        toggleTitle = toggle.getField("c");
        toggleSummary = toggle.getField("d");
        checked = toggle.getField("b");
        onChanged = toggle.getField("f");
        linkTitle = link.getField("b");
        linkSummary = link.getField("c");
        linkValue = link.getField("e");
        linkArtwork = link.getField("f");
        linkG = link.getField("g");
        linkH = link.getField("h");
        linkI = link.getField("i");
    }

    private int stringId(String key) {
        int id = resources.getIdentifier(key, "string", context.getHostPackageName());
        if (id == 0) throw new IllegalStateException("缺少宿主设置资源 " + key);
        return id;
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, context.getHostClassLoader());
    }

    void install() throws ReflectiveOperationException {
        // Hook category builders instead of SettingsViewModel.getPreferenceItems to avoid colliding with AM++.
        Class<?> vmTop = type(MODEL + "SettingsViewModel");
        Method audioCategory = findUniqueMethod(vmTop, "getAudioCategory", category);
        Method downloadsCategory = findUniqueMethod(vmTop, "getDownloadsCategory", category);
        Class<?> vmQuality = type(MODEL + "AudioQualitySettingsViewModel");
        Class<?> action = type("oi.a");
        Method qualityItems = vmQuality.getDeclaredMethod("getPreferenceItems", action, action, action);

        registrations.add(hookTopLevelCategory(audioCategory, false, "接管一级音频设置分类失败"));
        registrations.add(hookTopLevelCategory(downloadsCategory, true, "接管一级下载设置分类失败"));

        registrations.add(context.getHooks().hook(qualityItems, false, new PluginHook() {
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

    private static Method findUniqueMethod(Class<?> owner, String name, Class<?> expectedReturnType)
            throws NoSuchMethodException {
        Method found = null;
        for (Method candidate : owner.getDeclaredMethods()) {
            if (name.equals(candidate.getName()) && expectedReturnType.isAssignableFrom(candidate.getReturnType())) {
                if (found != null) {
                    throw new NoSuchMethodException(owner.getName() + "." + name + " is ambiguous");
                }
                found = candidate;
            }
        }
        if (found == null) {
            throw new NoSuchMethodException(owner.getName() + "." + name);
        }
        return found;
    }

    Object transformTopLevelCategory(Object elem, boolean downloads) throws ReflectiveOperationException {
        if (!category.isInstance(elem)) return null;
        List<?> rows = (List<?>) categoryItems.get(elem);
        if (rows == null || rows.isEmpty()) return null;
        String spatialTitle = resources.getString(downloads ? downloadSpatial : spatial);
        String audioQualityTitle = downloads ? null : resources.getString(quality);
        List<Object> changedRows = null;
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            Object row = rows.get(rowIndex);
            Object replacement = null;
            if (toggle.isInstance(row)) {
                Object titleObj = toggleTitle.get(row);
                if (spatialTitle.equals(titleObj)) {
                    Object callback = onChanged.get(row);
                    if (callback != null) {
                        replacement = toggleCopy.newInstance(
                                checked.getBoolean(row),
                                (String) titleObj,
                                NOTICE,
                                false,
                                callback);
                    }
                }
            } else if (!downloads && link.isInstance(row)) {
                Object titleObj = linkTitle.get(row);
                if (audioQualityTitle.equals(titleObj)) {
                    replacement = disabledLinkCopy(row, (String) titleObj, NOTICE);
                }
            }
            if (replacement != null) {
                if (changedRows == null) changedRows = new ArrayList<>(rows);
                changedRows.set(rowIndex, replacement);
            }
        }
        if (changedRows == null) return null;
        Object titleObj = categoryTitle.get(elem);
        return categoryCopy.newInstance(
                titleObj != null ? (String) titleObj : "",
                changedRows,
                (CharSequence) categoryFooter.get(elem),
                0);
    }

    List<Object> transformAudioQualityItems(List<?> items) throws ReflectiveOperationException {
        if (items == null || items.isEmpty()) return null;
        List<Object> changedItems = null;
        for (int catIndex = 0; catIndex < items.size(); catIndex++) {
            Object elem = items.get(catIndex);
            if (!category.isInstance(elem)) continue;
            List<?> rows = (List<?>) categoryItems.get(elem);
            if (rows == null) continue;
            List<Object> disabledRows = new ArrayList<>(rows.size());
            for (Object row : rows) {
                if (toggle.isInstance(row)) {
                    Object callback = onChanged.get(row);
                    Object titleObj = toggleTitle.get(row);
                    if (callback != null && titleObj != null) {
                        disabledRows.add(toggleCopy.newInstance(
                                checked.getBoolean(row),
                                (String) titleObj,
                                (String) toggleSummary.get(row),
                                false,
                                callback));
                        continue;
                    }
                } else if (link.isInstance(row)) {
                    Object titleObj = linkTitle.get(row);
                    if (titleObj != null) {
                        disabledRows.add(disabledLinkCopy(row, (String) titleObj, (String) linkSummary.get(row)));
                        continue;
                    }
                }
                disabledRows.add(row);
            }
            if (changedItems == null) changedItems = new ArrayList<>(items);
            Object titleObj = categoryTitle.get(elem);
            changedItems.set(catIndex, categoryCopy.newInstance(
                    titleObj != null ? (String) titleObj : "",
                    disabledRows,
                    NOTICE,
                    0));
        }
        return changedItems;
    }

    private Object disabledLinkCopy(Object row, String title, String summary) throws ReflectiveOperationException {
        int mask = (linkG.getBoolean(row) ? 0 : 64)
                | (linkH.getBoolean(row) ? 0 : 128)
                | (linkI.getBoolean(row) ? 0 : 256);
        return linkCopy.newInstance(
                title,
                summary,
                false,
                linkValue.get(row),
                linkArtwork.get(row),
                null,
                mask);
    }

    @Override public void close() {
        for (PluginRegistration registration : registrations) registration.close();
        registrations.clear();
    }
}
