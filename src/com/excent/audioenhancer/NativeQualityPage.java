package com.excent.audioenhancer;

import android.content.res.Resources;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** The two category factories on the 1626 top-level settings page. */
final class NativeQualityPage implements AutoCloseable {
    private static final String MODEL = "com.apple.android.music.settings2.model.";
    private static final String NOTICE = "该选项已被音质增强插件接管";
    private final PluginContext context;
    private final BooleanSupplier active;
    private final Class<?> toggle, link;
    private final Constructor<?> categoryCopy, toggleCopy, linkCopy;
    private final Field categoryTitle, categoryItems, categoryFooter;
    private final Field toggleTitle, checked, onChanged;
    private final Field linkTitle, linkValue, linkArtwork, linkG, linkH, linkI;
    private final Resources resources;
    private final int spatial, downloadSpatial, quality;
    private final List<PluginRegistration> registrations = new ArrayList<>(2);

    NativeQualityPage(PluginContext context, BooleanSupplier active) throws ReflectiveOperationException {
        this.context = context;
        this.active = active;
        resources = context.getApplication().getResources();
        spatial = stringId("settings_dolby_atmos_preference_title");
        downloadSpatial = stringId("setting_dolby_atmos_download_title");
        quality = stringId("settings_audio_quality_preference_title");
        Class<?> category = type(MODEL + "b$a");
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
        checked = toggle.getField("b");
        onChanged = toggle.getField("f");
        linkTitle = link.getField("b");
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
        Class<?> vm = type(MODEL + "SettingsViewModel"), action = type("oi.a");
        Method audio = vm.getDeclaredMethod("getAudioCategory",
                action, action, action, String.class, boolean.class, boolean.class);
        Method downloads = vm.getDeclaredMethod("getDownloadsCategory", action, action, action,
                String.class, boolean.class, boolean.class, boolean.class, boolean.class);
        hook(audio, false);
        hook(downloads, true);
    }

    private void hook(Method target, boolean downloads) {
        registrations.add(context.getHooks().hook(target, false, new PluginHook() {
            @Override public void after(PluginCall call) throws Exception {
                Object category = call.getResult();
                if (!active.getAsBoolean() || call.getThrowable() != null || category == null) return;
                List<?> rows = (List<?>) categoryItems.get(category);
                List<Object> changed = null;
                String spatialTitle = resources.getString(downloads ? downloadSpatial : spatial);
                String audioQualityTitle = downloads ? null : resources.getString(quality);
                for (int index = 0; index < rows.size(); index++) {
                    Object row = rows.get(index), replacement;
                    if (toggle.isInstance(row) && spatialTitle.equals(toggleTitle.get(row))) {
                        replacement = toggleCopy.newInstance(checked.getBoolean(row), spatialTitle,
                                NOTICE, false, onChanged.get(row));
                    } else if (!downloads && link.isInstance(row) && audioQualityTitle.equals(linkTitle.get(row))) {
                        int mask = (linkG.getBoolean(row) ? 0 : 64) | (linkH.getBoolean(row) ? 0 : 128)
                                | (linkI.getBoolean(row) ? 0 : 256);
                        replacement = linkCopy.newInstance(audioQualityTitle, NOTICE, false,
                                linkValue.get(row), linkArtwork.get(row), null, mask);
                    } else continue;
                    if (changed == null) changed = new ArrayList<>(rows);
                    changed.set(index, replacement);
                }
                if (changed != null) call.returnResult(categoryCopy.newInstance(
                        categoryTitle.get(category), changed, categoryFooter.get(category), 0));
            }
        }));
    }

    @Override public void close() {
        for (PluginRegistration registration : registrations) registration.close();
        registrations.clear();
    }
}
