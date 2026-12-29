package com.excent.audioenhancer;

import android.content.res.Resources;
import dev.amenhancer.plugin.api.*;
import com.excent.audioenhancer.host.NativeSettingsHostTargets;
import com.excent.audioenhancer.host.NativeSettingsHostTargets.RowAdapter;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * Top-level and second-level native audio quality settings takeover.
 * Discovers category and row model classes/constructors/fields purely structurally so it works
 * across Apple Music 7.0.x, 7.1.0-beta (1629 -repackageclasses ""), and future updates without
 * colliding with AM++'s SettingsViewModel.getPreferenceItems hook.
 */
final class NativeQualityPage implements AutoCloseable {
    static final String NOTICE = "请在「音质增强」插件中调整此设置";

    private final PluginContext context;
    private final BooleanSupplier active;
    private final BooleanSupplier nativeDolbySupported;
    private final Resources resources;
    private final int spatialId, downloadSpatialId, qualityId;
    private final NativeSettingsHostTargets targets;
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

        targets = new NativeSettingsHostTargets(context.getHostClassLoader());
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

    void install() {
        registrations.requireInstallAllowed();
        registrations.add(hookTopLevelCategory(targets.audioCategoryMethod, false, "接管一级音频设置分类失败"));
        registrations.add(hookTopLevelCategory(targets.downloadsCategoryMethod, true, "接管一级下载设置分类失败"));
        registrations.add(context.getHooks().hook(targets.qualityItemsMethod, false, new PluginHook() {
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
        List<?> rows = targets.rows(elem);
        if (rows == null || rows.isEmpty()) return null;
        String spatialTitle = stringOrNull(downloads ? downloadSpatialId : spatialId);
        String audioQualityTitle = downloads ? null : stringOrNull(qualityId);
        List<Object> changedRows = null;
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            Object row = rows.get(rowIndex);
            if (row == null) continue;
            RowAdapter adapter = targets.adapterFor(row.getClass());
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
        return targets.copyCategory(elem, changedRows, null);
    }

    List<Object> transformAudioQualityItems(List<?> items) throws ReflectiveOperationException {
        if (items == null || items.isEmpty()) return null;
        List<Object> changedItems = null;
        for (int catIndex = 0; catIndex < items.size(); catIndex++) {
            Object elem = items.get(catIndex);
            List<?> rows = targets.rows(elem);
            if (rows == null) continue;
            List<Object> disabledRows = new ArrayList<>(rows.size());
            for (Object row : rows) {
                RowAdapter adapter = row == null ? RowAdapter.UNSUPPORTED : targets.adapterFor(row.getClass());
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
            changedItems.set(catIndex, targets.copyCategory(elem, disabledRows, NOTICE));
        }
        return changedItems;
    }

    @Override public void close() {
        registrations.close();
    }
}
