package com.excent.audioenhancer;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import dev.amenhancer.plugin.api.PluginContext;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resolves obfuscated Apple Music host classes, methods, and fields structurally from the host
 * APK DEX tables (with persistent per-version caching and JVM-stub fallback).
 *
 * <p>Never relies on hardcoded R8 names as primary contracts so the plugin adapts across Apple Music
 * updates including 7.0.x, 7.1.0-beta (1629 -repackageclasses ""), and older releases.
 */
final class HostResolver {
    private static final String CACHE_FILE = "host-targets-v2.properties";
    private static final String MINIMAL_SEEK_BAR = "Lcom/apple/android/music/common/MinimalSeekBar;";
    private static final String FLEXBOX_LAYOUT = "Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout;";
    private static final String VIEW_DATA_BINDING = "Landroidx/databinding/ViewDataBinding;";
    private static final String BASE_OBSERVABLE = "Landroidx/databinding/BaseObservable;";

    static final class DownloadSelectorTarget {
        final Class<?> owner;
        final Method chooseMethod; // (int, Map) -> kotlin.Pair
        final Method qualityMethod; // () -> int (optional)

        DownloadSelectorTarget(Class<?> owner, Method chooseMethod, Method qualityMethod) {
            this.owner = owner;
            this.chooseMethod = chooseMethod;
            this.qualityMethod = qualityMethod;
        }
    }

    static final class DownloadFlavorTarget {
        final Constructor<?> ctor;
        final Field audioFlavorField;
        final Field secondaryField;

        DownloadFlavorTarget(Constructor<?> ctor, Field audioFlavorField, Field secondaryField) {
            this.ctor = ctor;
            this.audioFlavorField = audioFlavorField;
            this.secondaryField = secondaryField;
        }

        void requestHls(Object instance) throws IllegalAccessException {
            Field field = resolveAudioField(instance);
            if (field == null) return;
            if (field.getType() == List.class) {
                // 1631 stores HQ/HLS as singleton lists. Never replace the video list,
                // mutate a shared default, or change an unfamiliar host format.
                if (Collections.singletonList("HQ").equals(field.get(instance))) {
                    field.set(instance, Collections.singletonList("HLS"));
                }
            } else {
                field.set(instance, new String[]{"HLS"});
            }
        }

        Field resolveAudioField(Object instance) throws IllegalAccessException {
            if (audioFlavorField != null) return audioFlavorField;
            if (secondaryField == null) return null;
            Object val = secondaryField.get(instance);
            if (val instanceof String[]) {
                for (String s : (String[]) val) {
                    if ("720p".equals(s) || "480p".equals(s) || "1080p".equals(s)) {
                        return null;
                    }
                }
                return secondaryField;
            }
            return null;
        }
    }

    static final class PlayerBadgeImplTarget {
        final Class<?> implClass;
        final Method executeBindings;
        final Field nativeClickField;

        PlayerBadgeImplTarget(Class<?> implClass, Method executeBindings, Field nativeClickField) {
            this.implClass = implClass;
            this.executeBindings = executeBindings;
            this.nativeClickField = nativeClickField;
        }
    }

    static final class PlayerBadgeTarget {
        final Class<?> bindingBase;
        final List<PlayerBadgeImplTarget> impls;
        final Field rootViewField;
        final Field fallbackNoTextBadge;
        final Field fallbackBadgeText;
        final Field fallbackWithTextBadge;
        final Field karaokeBadgeField;
        final Field stateModelField;
        final Field presenterField;
        final Method presenterContextMethod;
        final Field y0Variant;
        final Field y0BitDepth;
        final Field y0SampleRate;
        final Field y0Codec;
        final Field y0Duration;
        final Field y0Live;

        PlayerBadgeTarget(
                Class<?> bindingBase,
                List<PlayerBadgeImplTarget> impls,
                Field rootViewField,
                Field fallbackNoTextBadge,
                Field fallbackBadgeText,
                Field fallbackWithTextBadge,
                Field karaokeBadgeField,
                Field stateModelField,
                Field presenterField,
                Method presenterContextMethod,
                Field y0Variant,
                Field y0BitDepth,
                Field y0SampleRate,
                Field y0Codec,
                Field y0Duration,
                Field y0Live) {
            this.bindingBase = bindingBase;
            this.impls = impls;
            this.rootViewField = rootViewField;
            this.fallbackNoTextBadge = fallbackNoTextBadge;
            this.fallbackBadgeText = fallbackBadgeText;
            this.fallbackWithTextBadge = fallbackWithTextBadge;
            this.karaokeBadgeField = karaokeBadgeField;
            this.stateModelField = stateModelField;
            this.presenterField = presenterField;
            this.presenterContextMethod = presenterContextMethod;
            this.y0Variant = y0Variant;
            this.y0BitDepth = y0BitDepth;
            this.y0SampleRate = y0SampleRate;
            this.y0Codec = y0Codec;
            this.y0Duration = y0Duration;
            this.y0Live = y0Live;
        }
    }

    static final class NavHelperTarget {
        final Method openMethod; // static (Context, int) -> void

        NavHelperTarget(Method openMethod) {
            this.openMethod = openMethod;
        }
    }

    static final class DialogBuilderTarget {
        final Class<?> builderClass;
        final Constructor<?> ctor;
        final Method setPositiveButton;
        final Method setNegativeButtonId;
        final Method setNegativeButtonText;
        final Method createMethod;

        DialogBuilderTarget(
                Class<?> builderClass,
                Constructor<?> ctor,
                Method setPositiveButton,
                Method setNegativeButtonId,
                Method setNegativeButtonText,
                Method createMethod) {
            this.builderClass = builderClass;
            this.ctor = ctor;
            this.setPositiveButton = setPositiveButton;
            this.setNegativeButtonId = setNegativeButtonId;
            this.setNegativeButtonText = setNegativeButtonText;
            this.createMethod = createMethod;
        }
    }

    static final String LYRICS_PAGE = "com.apple.android.music.player.fragment.PlayerLyricsViewFragment";
    static final String VOCAL_CONTROL = "com.apple.android.music.common.views.VocalAttenuationControl";

    static final class LyricsTargets {
        String start, cancel, click, touch;
        int timerId;
    }

    LyricsTargets resolveLyricsControls() {
        synchronized (scanLock) {
            ensureNames();
            if (names != null && names.lyrics == null) invalidateCacheAndRescan();
            return names == null ? null : names.lyrics;
        }
    }

    private static final class ResolvedNames {
        LyricsTargets lyrics;
        String selectorClass;
        String selectorChooseMethod;
        String selectorQualityMethod;
        String flavorClass;
        String flavorField;
        String badgeBaseClass;
        String badgeImplClasses;
        String badgeExecuteMethods;
        String badgeNativeClickFields;
        String badgeRootField;
        String badgeKaraokeField;
        String badgeStateModelField;
        String badgePresenterField;
        String badgePresenterCtxMethod;
        String y0Class;
        String y0Variant;
        String y0SampleRate;
        String y0BitDepth;
        String y0Codec;
        String y0Duration;
        String y0Live;
        String navClass;
        String navMethod;
        String dialogClass;

        Properties toProperties(String stamp) {
            Properties p = new Properties();
            p.setProperty("stamp", stamp);
            put(p, "selectorClass", selectorClass);
            put(p, "selectorChooseMethod", selectorChooseMethod);
            put(p, "selectorQualityMethod", selectorQualityMethod);
            put(p, "flavorClass", flavorClass);
            put(p, "flavorField", flavorField);
            put(p, "badgeBaseClass", badgeBaseClass);
            put(p, "badgeImplClasses", badgeImplClasses);
            put(p, "badgeExecuteMethods", badgeExecuteMethods);
            put(p, "badgeNativeClickFields", badgeNativeClickFields);
            put(p, "badgeRootField", badgeRootField);
            put(p, "badgeKaraokeField", badgeKaraokeField);
            put(p, "badgeStateModelField", badgeStateModelField);
            put(p, "badgePresenterField", badgePresenterField);
            put(p, "badgePresenterCtxMethod", badgePresenterCtxMethod);
            put(p, "y0Class", y0Class);
            put(p, "y0Variant", y0Variant);
            put(p, "y0SampleRate", y0SampleRate);
            put(p, "y0BitDepth", y0BitDepth);
            put(p, "y0Codec", y0Codec);
            put(p, "y0Duration", y0Duration);
            put(p, "y0Live", y0Live);
            put(p, "navClass", navClass);
            put(p, "navMethod", navMethod);
            put(p, "dialogClass", dialogClass);
            if (lyrics != null) {
                p.setProperty("lyrics.timer", Integer.toString(lyrics.timerId));
                put(p, "lyrics.start", lyrics.start);
                put(p, "lyrics.cancel", lyrics.cancel);
                put(p, "lyrics.click", lyrics.click);
                put(p, "lyrics.touch", lyrics.touch);
            }
            return p;
        }

        static ResolvedNames fromProperties(Properties p, String expectedStamp) {
            if (!expectedStamp.equals(p.getProperty("stamp"))) return null;
            ResolvedNames n = new ResolvedNames();
            n.selectorClass = emptyToNull(p.getProperty("selectorClass"));
            n.selectorChooseMethod = emptyToNull(p.getProperty("selectorChooseMethod"));
            n.selectorQualityMethod = emptyToNull(p.getProperty("selectorQualityMethod"));
            n.flavorClass = emptyToNull(p.getProperty("flavorClass"));
            n.flavorField = emptyToNull(p.getProperty("flavorField"));
            n.badgeBaseClass = emptyToNull(p.getProperty("badgeBaseClass"));
            n.badgeImplClasses = emptyToNull(p.getProperty("badgeImplClasses"));
            n.badgeExecuteMethods = emptyToNull(p.getProperty("badgeExecuteMethods"));
            n.badgeNativeClickFields = emptyToNull(p.getProperty("badgeNativeClickFields"));
            n.badgeRootField = emptyToNull(p.getProperty("badgeRootField"));
            n.badgeKaraokeField = emptyToNull(p.getProperty("badgeKaraokeField"));
            n.badgeStateModelField = emptyToNull(p.getProperty("badgeStateModelField"));
            n.badgePresenterField = emptyToNull(p.getProperty("badgePresenterField"));
            n.badgePresenterCtxMethod = emptyToNull(p.getProperty("badgePresenterCtxMethod"));
            n.y0Class = emptyToNull(p.getProperty("y0Class"));
            n.y0Variant = emptyToNull(p.getProperty("y0Variant"));
            n.y0SampleRate = emptyToNull(p.getProperty("y0SampleRate"));
            n.y0BitDepth = emptyToNull(p.getProperty("y0BitDepth"));
            n.y0Codec = emptyToNull(p.getProperty("y0Codec"));
            n.y0Duration = emptyToNull(p.getProperty("y0Duration"));
            n.y0Live = emptyToNull(p.getProperty("y0Live"));
            n.navClass = emptyToNull(p.getProperty("navClass"));
            n.navMethod = emptyToNull(p.getProperty("navMethod"));
            n.dialogClass = emptyToNull(p.getProperty("dialogClass"));
            if (p.containsKey("lyrics.timer")) {
                n.lyrics = new LyricsTargets();
                try { n.lyrics.timerId = Integer.parseInt(p.getProperty("lyrics.timer")); }
                catch (NumberFormatException corrupt) { return null; }
                n.lyrics.start = p.getProperty("lyrics.start");
                n.lyrics.cancel = p.getProperty("lyrics.cancel");
                n.lyrics.click = p.getProperty("lyrics.click");
                n.lyrics.touch = p.getProperty("lyrics.touch");
            }
            return n;
        }

        private static void put(Properties p, String k, String v) {
            if (v != null && !v.isEmpty()) p.setProperty(k, v);
        }

        private static String emptyToNull(String v) {
            return v == null || v.isEmpty() ? null : v;
        }
    }

    private final ClassLoader loader;
    private final List<String> apkPaths;
    private final File cacheDir;
    private final long versionCode;
    private final Object scanLock = new Object();

    private volatile boolean scanned;
    private ResolvedNames names;
    private volatile DownloadSelectorTarget selectorTarget;
    private volatile boolean selectorResolved;
    private volatile DownloadFlavorTarget flavorTarget;
    private volatile boolean flavorResolved;
    private volatile PlayerBadgeTarget badgeTarget;
    private volatile boolean badgeResolved;
    private volatile NavHelperTarget navTarget;
    private volatile boolean navResolved;
    private volatile DialogBuilderTarget dialogTarget;
    private volatile boolean dialogResolved;

    HostResolver(PluginContext runtime) {
        this(
                runtime.getHostClassLoader(),
                collectApkPaths(runtime.getApplication()),
                safeCacheDir(runtime),
                safeVersionCode(runtime));
    }

    HostResolver(ClassLoader loader, List<String> apkPaths, File cacheDir, long versionCode) {
        this.loader = loader;
        this.apkPaths = apkPaths != null ? apkPaths : Collections.emptyList();
        this.cacheDir = cacheDir;
        this.versionCode = versionCode;
    }

    private static File safeCacheDir(PluginContext runtime) {
        try {
            return runtime.getCacheDirectory();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long safeVersionCode(PluginContext runtime) {
        try {
            return runtime.getHostVersionCode();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static List<String> collectApkPaths(Application app) {
        if (app == null) return Collections.emptyList();
        ApplicationInfo info = app.getApplicationInfo();
        if (info == null) return Collections.emptyList();
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        if (info.sourceDir != null) paths.add(info.sourceDir);
        if (info.splitSourceDirs != null) {
            for (String s : info.splitSourceDirs) {
                if (s != null) paths.add(s);
            }
        }
        return new ArrayList<>(paths);
    }

    DownloadSelectorTarget resolveDownloadSelector() {
        if (selectorResolved) return selectorTarget;
        synchronized (scanLock) {
            if (selectorResolved) return selectorTarget;
            ensureNames();
            selectorTarget = buildDownloadSelector();
            if (selectorTarget == null && names != null && !apkPaths.isEmpty()) {
                invalidateCacheAndRescan();
                selectorTarget = buildDownloadSelector();
            }
            selectorResolved = true;
            return selectorTarget;
        }
    }

    DownloadFlavorTarget resolveDownloadFlavor() {
        if (flavorResolved) return flavorTarget;
        synchronized (scanLock) {
            if (flavorResolved) return flavorTarget;
            ensureNames();
            flavorTarget = buildDownloadFlavor();
            if (flavorTarget == null && names != null && !apkPaths.isEmpty()) {
                invalidateCacheAndRescan();
                flavorTarget = buildDownloadFlavor();
            }
            flavorResolved = true;
            return flavorTarget;
        }
    }

    PlayerBadgeTarget resolvePlayerBadge() {
        if (badgeResolved) return badgeTarget;
        synchronized (scanLock) {
            if (badgeResolved) return badgeTarget;
            ensureNames();
            badgeTarget = buildPlayerBadge();
            if (badgeTarget == null && names != null && !apkPaths.isEmpty()) {
                invalidateCacheAndRescan();
                badgeTarget = buildPlayerBadge();
            }
            badgeResolved = true;
            return badgeTarget;
        }
    }

    NavHelperTarget resolveNavHelper() {
        if (navResolved) return navTarget;
        synchronized (scanLock) {
            if (navResolved) return navTarget;
            ensureNames();
            navTarget = buildNavHelper();
            navResolved = true;
            return navTarget;
        }
    }

    DialogBuilderTarget resolveDialogBuilder() {
        if (dialogResolved) return dialogTarget;
        synchronized (scanLock) {
            if (dialogResolved) return dialogTarget;
            ensureNames();
            dialogTarget = buildDialogBuilder();
            dialogResolved = true;
            return dialogTarget;
        }
    }

    private void ensureNames() {
        if (scanned) return;
        if (apkPaths.isEmpty()) { scanned = true; return; }
        String stamp = computeApkStamp();
        File cacheFile = cacheDir != null ? new File(cacheDir, CACHE_FILE) : null;
        if (cacheFile != null && cacheFile.isFile()) {
            try (FileInputStream in = new FileInputStream(cacheFile)) {
                Properties p = new Properties();
                p.load(in);
                ResolvedNames cached = ResolvedNames.fromProperties(p, stamp);
                if (cached != null) {
                    names = cached;
                    scanned = true;
                    return;
                }
            } catch (IOException | IllegalArgumentException ignored) {
                // Disposable cache, including malformed Properties unicode escapes.
            }
        }
        names = scanAllApks();
        scanned = true;
        if (cacheFile != null && names != null) {
            writeCache(cacheFile, names.toProperties(stamp));
        }
    }

    private void invalidateCacheAndRescan() {
        File cacheFile = cacheDir != null ? new File(cacheDir, CACHE_FILE) : null;
        if (cacheFile != null && cacheFile.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            cacheFile.delete();
        }
        names = scanAllApks();
        if (cacheFile != null && names != null) {
            writeCache(cacheFile, names.toProperties(computeApkStamp()));
        }
    }

    private static void writeCache(File cacheFile, Properties p) {
        try {
            File parent = cacheFile.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            File temp = File.createTempFile("host-targets-", ".tmp", parent);
            try {
                try (FileOutputStream out = new FileOutputStream(temp)) {
                    p.store(out, null);
                }
                Files.move(temp.toPath(), cacheFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                // If atomic replacement is unavailable, retain the previous cache.
                temp.delete();
            }
        } catch (IOException ignored) {
        }
    }

    private String computeApkStamp() {
        StringBuilder sb = new StringBuilder();
        sb.append(versionCode);
        for (String path : apkPaths) {
            File f = new File(path);
            sb.append('|').append(f.length()).append(':').append(f.lastModified());
        }
        return sb.toString();
    }

    private DownloadSelectorTarget buildDownloadSelector() {
        if (names != null && names.selectorClass != null && names.selectorChooseMethod != null) {
            DownloadSelectorTarget t = validateSelector(
                    load(names.selectorClass), names.selectorChooseMethod, names.selectorQualityMethod);
            if (t != null) return t;
        }
        return validateSelector(load("F8.k"), null, null);
    }

    private static DownloadSelectorTarget validateSelector(Class<?> cls, String chooseName, String qualityName) {
        if (cls == null) return null;
        Method choose = null;
        Method quality = null;
        if (chooseName != null) {
            try {
                choose = cls.getDeclaredMethod(chooseName, int.class, Map.class);
                choose.setAccessible(true);
            } catch (NoSuchMethodException ignored) {
                choose = null;
            }
        }
        if (choose == null) {
            for (Method m : cls.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2
                        && p[0] == int.class
                        && Map.class.isAssignableFrom(p[1])
                        && "kotlin.Pair".equals(m.getReturnType().getName())) {
                    choose = m;
                    choose.setAccessible(true);
                    break;
                }
            }
        }
        if (choose == null) return null;
        if (qualityName != null) {
            try {
                quality = cls.getDeclaredMethod(qualityName);
                quality.setAccessible(true);
            } catch (NoSuchMethodException ignored) {
                quality = null;
            }
        }
        if (quality == null) {
            int intZeroCount = 0;
            Method candidate = null;
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getParameterCount() == 0
                        && m.getReturnType() == int.class) {
                    candidate = m;
                    intZeroCount++;
                }
            }
            if (intZeroCount == 1) {
                quality = candidate;
                quality.setAccessible(true);
            }
        }
        return new DownloadSelectorTarget(cls, choose, quality);
    }

    private DownloadFlavorTarget buildDownloadFlavor() {
        if (names != null && names.flavorClass != null) {
            DownloadFlavorTarget t = validateFlavor(load(names.flavorClass), names.flavorField);
            if (t != null) return t;
        }
        return validateFlavor(load("z8.b"), "e");
    }

    private static DownloadFlavorTarget validateFlavor(Class<?> cls, String preferredField) {
        if (cls == null) return null;
        Constructor<?> ctor;
        try {
            ctor = cls.getDeclaredConstructor();
            ctor.setAccessible(true);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
        List<Field> stringArrayFields = new ArrayList<>(2);
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (f.getType() == List.class && f.getName().equals(preferredField)) {
                f.setAccessible(true);
                return new DownloadFlavorTarget(ctor, f, null);
            }
            if (f.getType() == String[].class) {
                f.setAccessible(true);
                stringArrayFields.add(f);
            }
        }
        if (stringArrayFields.isEmpty()) return null;
        Field primary = null;
        Field secondary = null;
        if (preferredField != null) {
            for (Field f : stringArrayFields) {
                if (preferredField.equals(f.getName())) {
                    primary = f;
                    break;
                }
            }
        }
        if (primary == null) {
            if (stringArrayFields.size() == 1) {
                primary = stringArrayFields.get(0);
            } else {
                secondary = stringArrayFields.get(stringArrayFields.size() - 1);
            }
        }
        return new DownloadFlavorTarget(ctor, primary, secondary);
    }

    private PlayerBadgeTarget buildPlayerBadge() {
        if (names != null && names.badgeBaseClass != null && names.badgeImplClasses != null) {
            PlayerBadgeTarget t = validateBadge(
                    names.badgeBaseClass,
                    splitList(names.badgeImplClasses),
                    splitList(names.badgeExecuteMethods),
                    splitList(names.badgeNativeClickFields),
                    names.badgeRootField,
                    names.badgeKaraokeField,
                    names.badgeStateModelField,
                    names.badgePresenterField,
                    names.badgePresenterCtxMethod,
                    names.y0Class,
                    names.y0Variant,
                    names.y0SampleRate,
                    names.y0BitDepth,
                    names.y0Codec,
                    names.y0Duration,
                    names.y0Live);
            if (t != null) return t;
        }
        return validateBadge(
                "q8.pb",
                Collections.singletonList("q8.qb"),
                Collections.singletonList("l"),
                Collections.singletonList("n0"),
                null,
                "b0",
                "g0",
                "h0",
                null,
                "com.apple.android.music.player.Y0",
                "W",
                "U",
                "T",
                "V",
                "c",
                "a");
    }

    private PlayerBadgeTarget validateBadge(
            String baseName,
            List<String> implNames,
            List<String> execNames,
            List<String> clickNames,
            String rootFieldName,
            String karaokeFieldName,
            String stateModelFieldName,
            String presenterFieldName,
            String presenterCtxName,
            String y0ClassName,
            String y0VarName,
            String y0RateName,
            String y0BitsName,
            String y0CodecName,
            String y0DurName,
            String y0LiveName) {
        Class<?> base = load(baseName);
        if (base == null || implNames.isEmpty()) return null;

        List<PlayerBadgeImplTarget> implTargets = new ArrayList<>(implNames.size());
        for (int i = 0; i < implNames.size(); i++) {
            String implName = implNames.get(i);
            Class<?> impl = load(implName);
            if (impl == null || !base.isAssignableFrom(impl)) continue;
            String execName = i < execNames.size() ? execNames.get(i) : null;
            Method exec = findZeroArgVoidMethod(impl, execName);
            if (exec == null) continue;
            String clickName = i < clickNames.size() ? clickNames.get(i) : null;
            Field clickField = findField(impl, clickName, ViewOnClickFilter.INSTANCE);
            implTargets.add(new PlayerBadgeImplTarget(impl, exec, clickField));
        }
        if (implTargets.isEmpty()) return null;

        Field rootField = findHierarchyField(base, rootFieldName, android.view.View.class);
        Field fallbackNoText = findUniqueOrNamedField(base, "X", android.widget.ImageView.class);
        Field fallbackText = findUniqueOrNamedField(base, "Y", android.widget.TextView.class);
        Field fallbackWithText = findUniqueOrNamedField(base, "Z", android.widget.LinearLayout.class);
        Field karaokeField = findFieldByNameOrTypeName(base, karaokeFieldName,
                "com.apple.android.music.common.views.FullWidthAlphaGradientFlexboxLayout");
        Field stateField = findField(base, stateModelFieldName, null);
        Field presenterField = findField(base, presenterFieldName, null);

        Method presenterCtxMethod = presenterField != null
                ? findContextGetter(presenterField.getType(), presenterCtxName)
                : null;

        Class<?> y0Class = y0ClassName != null ? load(y0ClassName) : (stateField != null ? stateField.getType() : null);
        Field y0Var = findField(y0Class, y0VarName, null);
        Field y0Rate = findField(y0Class, y0RateName, null);
        Field y0Bits = findField(y0Class, y0BitsName, null);
        Field y0Codec = findField(y0Class, y0CodecName, null);
        if (y0Codec == null && y0Class != null) {
            y0Codec = findUniqueFieldByClass(y0Class, String.class);
        }
        Field y0Dur = findField(y0Class, y0DurName, null);
        Field y0Live = findField(y0Class, y0LiveName, null);

        return new PlayerBadgeTarget(
                base,
                Collections.unmodifiableList(implTargets),
                rootField,
                fallbackNoText,
                fallbackText,
                fallbackWithText,
                karaokeField,
                stateField,
                presenterField,
                presenterCtxMethod,
                y0Var,
                y0Bits,
                y0Rate,
                y0Codec,
                y0Dur,
                y0Live);
    }

    private NavHelperTarget buildNavHelper() {
        if (names != null && names.navClass != null && names.navMethod != null) {
            Class<?> cls = load(names.navClass);
            if (cls != null) {
                try {
                    Method m = cls.getDeclaredMethod(names.navMethod, Context.class, int.class);
                    m.setAccessible(true);
                    return new NavHelperTarget(m);
                } catch (NoSuchMethodException ignored) {
                }
            }
        }
        Class<?> fallback = load("M9.p");
        if (fallback != null) {
            try {
                Method m = fallback.getDeclaredMethod("a", Context.class, int.class);
                m.setAccessible(true);
                return new NavHelperTarget(m);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private DialogBuilderTarget buildDialogBuilder() {
        String[] candidates = names != null && names.dialogClass != null
                ? new String[]{names.dialogClass, "androidx.appcompat.app.AlertDialog$Builder", "androidx.appcompat.app.d$a"}
                : new String[]{"androidx.appcompat.app.AlertDialog$Builder", "androidx.appcompat.app.d$a"};
        for (String clsName : candidates) {
            if (clsName == null) continue;
            Class<?> cls = load(clsName);
            if (cls == null) continue;
            try {
                Constructor<?> ctor = cls.getConstructor(Context.class);
                Method pos = cls.getMethod("setPositiveButton", int.class, android.content.DialogInterface.OnClickListener.class);
                Method create = cls.getMethod("create");
                Method negId = null;
                try {
                    negId = cls.getMethod("setNegativeButton", int.class, android.content.DialogInterface.OnClickListener.class);
                } catch (NoSuchMethodException ignored) {
                }
                Method negText = null;
                try {
                    negText = cls.getMethod("setNegativeButton", CharSequence.class, android.content.DialogInterface.OnClickListener.class);
                } catch (NoSuchMethodException ignored) {
                    for (Method m : cls.getDeclaredMethods()) {
                        Class<?>[] p = m.getParameterTypes();
                        if (!Modifier.isStatic(m.getModifiers())
                                && p.length == 2
                                && p[0] == CharSequence.class
                                && p[1] == android.content.DialogInterface.OnClickListener.class) {
                            m.setAccessible(true);
                            negText = m;
                            break;
                        }
                    }
                }
                if (negId != null || negText != null) {
                    return new DialogBuilderTarget(cls, ctor, pos, negId, negText, create);
                }
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private Class<?> load(String name) {
        if (name == null || name.isEmpty()) return null;
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    private static List<String> splitList(String csv) {
        if (csv == null || csv.isEmpty()) return Collections.emptyList();
        return Arrays.asList(csv.split(",", -1));
    }

    private interface FieldFilter {
        boolean accept(Field f);
    }

    private static final class ViewOnClickFilter implements FieldFilter {
        static final ViewOnClickFilter INSTANCE = new ViewOnClickFilter();

        @Override public boolean accept(Field f) {
            return android.view.View.OnClickListener.class.isAssignableFrom(f.getType());
        }
    }

    private static Method findZeroArgVoidMethod(Class<?> owner, String name) {
        if (name == null || name.isEmpty()) return null;
        try {
            Method m = owner.getDeclaredMethod(name);
            if (m.getReturnType() == void.class) {
                m.setAccessible(true);
                return m;
            }
        } catch (NoSuchMethodException ignored) {
        }
        return null;
    }

    private static Field findField(Class<?> owner, String name, FieldFilter fallbackFilter) {
        if (owner == null) return null;
        if (name != null && !name.isEmpty()) {
            try {
                Field f = owner.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        if (fallbackFilter != null) {
            for (Field f : owner.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && fallbackFilter.accept(f)) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        return null;
    }

    private static Field findHierarchyField(Class<?> leaf, String name, Class<?> expectedType) {
        if (name == null || name.isEmpty()) return null;
        for (Class<?> cur = leaf; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                if (expectedType.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Field findUniqueOrNamedField(Class<?> owner, String fallbackName, Class<?> assignableTo) {
        if (owner == null) return null;
        Field named = null;
        Field unique = null;
        int count = 0;
        for (Field f : owner.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (assignableTo.isAssignableFrom(f.getType())) {
                if (fallbackName.equals(f.getName())) named = f;
                unique = f;
                count++;
            }
        }
        Field chosen = named != null ? named : (count == 1 ? unique : null);
        if (chosen != null) chosen.setAccessible(true);
        return chosen;
    }

    private static Field findFieldByNameOrTypeName(Class<?> owner, String name, String typeName) {
        Field byName = findField(owner, name, null);
        if (byName != null) return byName;
        if (owner == null) return null;
        for (Field f : owner.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && typeName.equals(f.getType().getName())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Field findUniqueFieldByClass(Class<?> owner, Class<?> type) {
        Field found = null;
        for (Field f : owner.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == type) {
                if (found != null) return null;
                found = f;
            }
        }
        if (found != null) found.setAccessible(true);
        return found;
    }

    private static Method findContextGetter(Class<?> owner, String preferredName) {
        if (owner == null) return null;
        if (preferredName != null && !preferredName.isEmpty()) {
            try {
                Method m = owner.getMethod(preferredName);
                if (Context.class.isAssignableFrom(m.getReturnType())) {
                    m.setAccessible(true);
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
            }
        }
        for (Method m : owner.getMethods()) {
            if (!Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 0
                    && Context.class.isAssignableFrom(m.getReturnType())) {
                m.setAccessible(true);
                return m;
            }
        }
        for (Class<?> cur = owner; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Method m : cur.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())
                        && m.getParameterCount() == 0
                        && Context.class.isAssignableFrom(m.getReturnType())) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Two-pass cross-DEX structural scanner (handles -repackageclasses "" and multi-dex)
    // -------------------------------------------------------------------------

    private ResolvedNames scanAllApks() {
        ResolvedNames result = new ResolvedNames();
        List<DexImage> images = new ArrayList<>();

        for (String apkPath : apkPaths) {
            File f = new File(apkPath);
            if (!f.isFile()) continue;
            try (ZipFile zip = new ZipFile(f)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!name.startsWith("classes") || !name.endsWith(".dex") || name.indexOf('/') >= 0) {
                        continue;
                    }
                    DexImage img = new DexImage(readAll(zip.getInputStream(entry)));
                    images.add(img);
                    img.pass1(result);
                }
            } catch (IOException ignored) {
            }
        }

        result.lyrics = findLyricsTargets(images);
        if (result.badgeBaseClass != null) {
            resolvePlayerBadgeDetails(result, images);
        }
        return result;
    }

    // Resolve the host's own timer pair, not a fixed duration or obfuscated method names.
    private static LyricsTargets findLyricsTargets(List<DexImage> images) {
        LyricsTargets out = new LyricsTargets();
        DexClassInfo page = findClassAcrossDexes(images, "L" + LYRICS_PAGE.replace('.', '/') + ";");
        if (page == null) return out;
        DexClassInfo parent = findClassAcrossDexes(images, page.superDescriptor);
        if (parent == null) return out;
        Map<Integer, String> starts = new HashMap<>(), stops = new HashMap<>();
        for (DexMethodInfo m : parent.methods) {
            if (!"()V".equals(m.proto) || Modifier.isStatic(m.access)) continue;
            LyricsCode code = m.image.lyricsCode(m.codeOffset);
            for (int id : code.ids) {
                if (code.calls.contains("sendMessageDelayed")) starts.put(id, m.name);
                if (code.calls.contains("removeMessages")) stops.put(id, m.name);
            }
        }
        starts.keySet().retainAll(stops.keySet());
        if (starts.size() != 1) return out;
        out.timerId = starts.keySet().iterator().next();
        out.start = starts.get(out.timerId);
        out.cancel = stops.get(out.timerId);
        out.click = findLyricsListener(images, page, "onCreateView", "onClick", "showAsDropDown");
        DexClassInfo vocal = findClassAcrossDexes(images, "L" + VOCAL_CONTROL.replace('.', '/') + ";");
        if (vocal != null) out.touch = findLyricsListener(images, vocal, null, "onTouch", "onTouchEvent");
        return out;
    }

    private static String findLyricsListener(List<DexImage> images, DexClassInfo owner,
                                             String setup, String callback, String call) {
        Set<String> candidates = new LinkedHashSet<>();
        for (DexMethodInfo m : owner.methods) {
            if (setup == null || setup.equals(m.name))
                candidates.addAll(m.image.lyricsCode(m.codeOffset).created);
        }
        String match = null;
        for (String type : candidates) {
            if (!type.startsWith(owner.descriptor.substring(0, owner.descriptor.lastIndexOf('/') + 1))) continue;
            DexClassInfo listener = findClassAcrossDexes(images, type);
            if (listener == null) continue;
            for (DexMethodInfo m : listener.methods) {
                if (!callback.equals(m.name) || !m.image.lyricsCode(m.codeOffset).calls.contains(call)) continue;
                if (match != null) return null;
                match = descriptorToClassName(type);
            }
        }
        return match;
    }

    private static final class LyricsCode {
        final Set<Integer> ids = new LinkedHashSet<>();
        final Set<String> calls = new LinkedHashSet<>(), created = new LinkedHashSet<>();
    }

    private static void resolvePlayerBadgeDetails(ResolvedNames result, List<DexImage> images) {
        String baseDesc = classNameToDescriptor(result.badgeBaseClass);
        DexClassInfo vdbInfo = findClassAcrossDexes(images, VIEW_DATA_BINDING);
        if (vdbInfo != null) {
            String root = vdbInfo.findUniqueInstanceFieldByType("Landroid/view/View;");
            if (root != null) result.badgeRootField = root;
        }

        DexClassInfo baseInfo = findClassAcrossDexes(images, baseDesc);
        if (baseInfo == null) return;

        Set<String> vdbAbstractVoidMethods = new LinkedHashSet<>();
        if (vdbInfo != null) {
            for (DexMethodInfo m : vdbInfo.methods) {
                if ((m.access & 0x0400) != 0 && "()V".equals(m.proto)) {
                    vdbAbstractVoidMethods.add(m.name);
                }
            }
        }

        // Targeted Pass 2: find all subclasses of badgeBaseClass across ANY dex
        List<DexClassInfo> impls = new ArrayList<>();
        for (DexImage img : images) {
            img.collectSubclasses(baseDesc, impls);
        }
        if (impls.isEmpty()) return;

        StringBuilder implNames = new StringBuilder();
        StringBuilder execNames = new StringBuilder();
        StringBuilder clickFields = new StringBuilder();
        DexMethodInfo disclosureMethod = null;
        DexMethodInfo primaryExecMethod = null;

        for (DexClassInfo impl : impls) {
            DexMethodInfo exec = impl.findExecuteBindings(vdbAbstractVoidMethods);
            if (exec == null) continue;
            if (primaryExecMethod == null) primaryExecMethod = exec;

            String clickField = null;
            for (DexFieldInfo fi : impl.instanceFields) {
                if ("Landroid/view/View$OnClickListener;".equals(fi.typeDescriptor)) {
                    clickField = fi.name;
                    break;
                }
                DexClassInfo fCls = findClassAcrossDexes(images, fi.typeDescriptor);
                if (fCls != null && fCls.implementsInterface("Landroid/view/View$OnClickListener;")) {
                    clickField = fi.name;
                    break;
                }
            }

            if (implNames.length() > 0) {
                implNames.append(',');
                execNames.append(',');
                clickFields.append(',');
            }
            implNames.append(descriptorToClassName(impl.descriptor));
            execNames.append(exec.name);
            clickFields.append(clickField != null ? clickField : "");

            if (disclosureMethod == null) {
                disclosureMethod = impl.findMethodReferencingString("AudioQualityDisclosure");
            }
        }
        if (implNames.length() == 0) return;

        result.badgeImplClasses = implNames.toString();
        result.badgeExecuteMethods = execNames.toString();
        result.badgeNativeClickFields = clickFields.toString();

        for (DexFieldInfo fi : baseInfo.instanceFields) {
            String t = fi.typeDescriptor;
            if (FLEXBOX_LAYOUT.equals(t)) {
                result.badgeKaraokeField = fi.name;
                continue;
            }
            if (!t.startsWith("L") || t.startsWith("Landroid/") || t.startsWith("Ljava/")
                    || t.equals(MINIMAL_SEEK_BAR) || t.contains("CustomTextView") || t.contains("LinearLayout")) {
                continue;
            }
            DexClassInfo fieldCls = findClassAcrossDexes(images, t);
            if (fieldCls == null) continue;
            if (isStateModelClass(fieldCls)) {
                result.badgeStateModelField = fi.name;
                result.y0Class = descriptorToClassName(t);
            } else {
                String ctxGetter = findContextGetterAcrossDexes(fieldCls, images, 0);
                if (ctxGetter != null) {
                    result.badgePresenterField = fi.name;
                    result.badgePresenterCtxMethod = ctxGetter;
                }
            }
        }

        if (result.y0Class != null) {
            String y0Desc = classNameToDescriptor(result.y0Class);
            DexClassInfo y0Info = findClassAcrossDexes(images, y0Desc);
            if (y0Info != null) {
                result.y0Codec = y0Info.findUniqueInstanceFieldByType("Ljava/lang/String;");
            }
            if (disclosureMethod != null) {
                List<DexFieldRef> reads = disclosureMethod.image.extractFieldReads(disclosureMethod.codeOffset, y0Desc);
                List<String> intReads = new ArrayList<>();
                for (DexFieldRef ref : reads) {
                    if ("I".equals(ref.type) && !intReads.contains(ref.name)) {
                        intReads.add(ref.name);
                    }
                }
                if (intReads.size() >= 1) result.y0Variant = intReads.get(0);
                if (intReads.size() >= 2) result.y0SampleRate = intReads.get(1);
                if (intReads.size() >= 3) result.y0BitDepth = intReads.get(2);
            }
            if (primaryExecMethod != null) {
                List<DexFieldRef> execReads = primaryExecMethod.image.extractFieldReads(primaryExecMethod.codeOffset, y0Desc);
                List<String> topInts = new ArrayList<>();
                for (int i = 0; i < execReads.size(); i++) {
                    DexFieldRef ref = execReads.get(i);
                    if ("I".equals(ref.type)) {
                        if (!topInts.contains(ref.name)) topInts.add(ref.name);
                        if (result.y0Variant != null && result.y0Variant.equals(ref.name) && i > 0) {
                            DexFieldRef prev = execReads.get(i - 1);
                            if ("Z".equals(prev.type)) result.y0Live = prev.name;
                        }
                    }
                }
                if (result.y0Variant == null) {
                    for (int i = 1; i < execReads.size(); i++) {
                        if ("I".equals(execReads.get(i).type) && "Z".equals(execReads.get(i - 1).type)) {
                            result.y0Variant = execReads.get(i).name;
                            result.y0Live = execReads.get(i - 1).name;
                            break;
                        }
                    }
                }
                if (topInts.size() >= 2) {
                    result.y0Duration = topInts.get(1);
                }
            }
        }
    }

    private static DexClassInfo findClassAcrossDexes(List<DexImage> images, String desc) {
        if (desc == null) return null;
        for (DexImage img : images) {
            DexClassInfo ci = img.loadClassInfo(desc);
            if (ci != null) return ci;
        }
        return null;
    }

    private static boolean isStateModelClass(DexClassInfo ci) {
        if (BASE_OBSERVABLE.equals(ci.superDescriptor)
                || "Landroidx/databinding/a;".equals(ci.superDescriptor)) {
            return true;
        }
        boolean hasString = false;
        boolean hasSb = false;
        for (DexFieldInfo f : ci.instanceFields) {
            if ("Ljava/lang/String;".equals(f.typeDescriptor)) hasString = true;
            if ("Ljava/lang/StringBuilder;".equals(f.typeDescriptor)) hasSb = true;
        }
        return hasString && hasSb;
    }

    private static String findContextGetterAcrossDexes(
            DexClassInfo cls, List<DexImage> images, int depth) {
        if (cls == null || depth > 5) return null;
        String firstMatch = null;
        for (DexMethodInfo m : cls.methods) {
            if ((m.access & 0x08) == 0 && m.proto.startsWith("()L") && m.proto.endsWith(";")) {
                String retDesc = m.proto.substring(2);
                if (isContextDescriptor(retDesc, images, 0)) {
                    if ("K".equals(m.name)) return m.name;
                    if (firstMatch == null) firstMatch = m.name;
                }
            }
        }
        if (firstMatch != null) return firstMatch;
        if (cls.superDescriptor != null && !cls.superDescriptor.startsWith("Ljava/")) {
            String found = findContextGetterAcrossDexes(findClassAcrossDexes(images, cls.superDescriptor), images, depth + 1);
            if (found != null) return found;
        }
        for (String iface : cls.interfaces) {
            String found = findContextGetterAcrossDexes(findClassAcrossDexes(images, iface), images, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean isContextDescriptor(String desc, List<DexImage> images, int depth) {
        if (desc == null || depth > 8) return false;
        if ("Landroid/content/Context;".equals(desc)
                || "Landroid/content/ContextWrapper;".equals(desc)
                || "Landroid/app/Activity;".equals(desc)
                || "Landroidx/appcompat/app/AppCompatActivity;".equals(desc)
                || "Landroidx/fragment/app/FragmentActivity;".equals(desc)
                || "Landroidx/activity/ComponentActivity;".equals(desc)
                || desc.endsWith("Activity;")
                || desc.endsWith("Context;")) {
            return true;
        }
        if (desc.startsWith("Ljava/") || desc.startsWith("Landroid/") || desc.startsWith("Lkotlin/")) {
            return false;
        }
        DexClassInfo ci = findClassAcrossDexes(images, desc);
        if (ci != null && ci.superDescriptor != null && !ci.superDescriptor.startsWith("Ljava/")) {
            return isContextDescriptor(ci.superDescriptor, images, depth + 1);
        }
        return false;
    }

    private static String descriptorToClassName(String desc) {
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1).replace('/', '.');
        }
        return desc;
    }

    private static String classNameToDescriptor(String name) {
        return "L" + name.replace('.', '/') + ";";
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream src = in; ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(4096, src.available()))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = src.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static final class DexFieldInfo {
        final String name;
        final String typeDescriptor;

        DexFieldInfo(String name, String typeDescriptor) {
            this.name = name;
            this.typeDescriptor = typeDescriptor;
        }
    }

    private static final class DexFieldRef {
        final String name;
        final String type;

        DexFieldRef(String name, String type) {
            this.name = name;
            this.type = type;
        }
    }

    private static final class DexMethodInfo {
        final DexImage image;
        final String name;
        final String proto;
        final int access;
        final int codeOffset;

        DexMethodInfo(DexImage image, String name, String proto, int access, int codeOffset) {
            this.image = image;
            this.name = name;
            this.proto = proto;
            this.access = access;
            this.codeOffset = codeOffset;
        }
    }

    private static final class DexClassInfo {
        final String descriptor;
        final String superDescriptor;
        final List<String> interfaces;
        final List<DexFieldInfo> instanceFields;
        final List<DexMethodInfo> methods;

        DexClassInfo(
                String descriptor,
                String superDescriptor,
                List<String> interfaces,
                List<DexFieldInfo> instanceFields,
                List<DexMethodInfo> methods) {
            this.descriptor = descriptor;
            this.superDescriptor = superDescriptor;
            this.interfaces = interfaces;
            this.instanceFields = instanceFields;
            this.methods = methods;
        }

        boolean implementsInterface(String ifaceDesc) {
            return interfaces.contains(ifaceDesc);
        }

        String findUniqueInstanceFieldByType(String typeDesc) {
            String found = null;
            for (DexFieldInfo f : instanceFields) {
                if (typeDesc.equals(f.typeDescriptor)) {
                    if (found != null) return null;
                    found = f.name;
                }
            }
            return found;
        }

        DexMethodInfo findExecuteBindings(Set<String> vdbAbstractVoidMethods) {
            DexMethodInfo best = null;
            int bestInsns = -1;
            for (DexMethodInfo m : methods) {
                if (!"()V".equals(m.proto) || m.codeOffset == 0) continue;
                if (!vdbAbstractVoidMethods.isEmpty() && !vdbAbstractVoidMethods.contains(m.name)) continue;
                int insns = m.image.codeInsnSize(m.codeOffset);
                if (insns > bestInsns) {
                    bestInsns = insns;
                    best = m;
                }
            }
            return best;
        }

        DexMethodInfo findMethodReferencingString(String target) {
            for (DexMethodInfo m : methods) {
                if (m.codeOffset != 0 && m.image.codeReferencesString(m.codeOffset, target)) {
                    return m;
                }
            }
            return null;
        }
    }

    private static final class DexImage {
        private final byte[] bytes;
        private final ByteBuffer buf;
        private final int strCount, strOff;
        private final int typeCount, typeOff;
        private final int protoCount, protoOff;
        private final int fieldCount, fieldOff;
        private final int methodCount, methodOff;
        private final int classCount, classOff;
        private final String[] strCache;

        DexImage(byte[] bytes) {
            this.bytes = bytes;
            this.buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            strCount = buf.getInt(56);
            strOff = buf.getInt(60);
            typeCount = buf.getInt(64);
            typeOff = buf.getInt(68);
            protoCount = buf.getInt(72);
            protoOff = buf.getInt(76);
            fieldCount = buf.getInt(80);
            fieldOff = buf.getInt(84);
            methodCount = buf.getInt(88);
            methodOff = buf.getInt(92);
            classCount = buf.getInt(96);
            classOff = buf.getInt(100);
            strCache = new String[strCount];
        }

        private String getString(int idx) {
            if (idx < 0 || idx >= strCount) return "";
            String s = strCache[idx];
            if (s != null) return s;
            int off = buf.getInt(strOff + idx * 4);
            int p = off;
            while (p < bytes.length && (bytes[p++] & 0x80) != 0) {}
            int start = p;
            while (p < bytes.length && bytes[p] != 0) p++;
            s = new String(bytes, start, p - start, StandardCharsets.UTF_8);
            strCache[idx] = s;
            return s;
        }

        private String getType(int typeIdx) {
            if (typeIdx < 0 || typeIdx >= typeCount) return "";
            return getString(buf.getInt(typeOff + typeIdx * 4));
        }

        private int findTypeIndex(String desc) {
            for (int i = 0; i < typeCount; i++) {
                if (desc.equals(getString(buf.getInt(typeOff + i * 4)))) return i;
            }
            return -1;
        }

        private int findStringIndex(String value) {
            for (int i = 0; i < strCount; i++) {
                if (value.equals(getString(i))) return i;
            }
            return -1;
        }

        private String getProto(int protoIdx) {
            if (protoIdx < 0 || protoIdx >= protoCount) return "()";
            int base = protoOff + protoIdx * 12;
            int retTypeIdx = buf.getInt(base + 4);
            int paramOff = buf.getInt(base + 8);
            StringBuilder sb = new StringBuilder("(");
            if (paramOff != 0) {
                int len = buf.getInt(paramOff);
                for (int j = 0; j < len; j++) {
                    int ti = buf.getShort(paramOff + 4 + j * 2) & 0xFFFF;
                    sb.append(getType(ti));
                }
            }
            sb.append(')').append(getType(retTypeIdx));
            return sb.toString();
        }

        private int readUleb128(int[] pos) {
            int p = pos[0];
            int res = 0;
            int shift = 0;
            while (p < bytes.length) {
                int b = bytes[p++] & 0xFF;
                res |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
            }
            pos[0] = p;
            return res;
        }

        void pass1(ResolvedNames out) {
            int minimalSeekBarIdx = findTypeIndex(MINIMAL_SEEK_BAR);
            int viewDataBindingIdx = findTypeIndex(VIEW_DATA_BINDING);
            int stringArrayIdx = findTypeIndex("[Ljava/lang/String;");
            int listIdx = findTypeIndex("Ljava/util/List;");
            int voidIdx = findTypeIndex("V");
            int intIdx = findTypeIndex("I");
            int pairIdx = findTypeIndex("Lkotlin/Pair;");
            int mapIdx = findTypeIndex("Ljava/util/Map;");
            int contextIdx = findTypeIndex("Landroid/content/Context;");
            int charSeqIdx = findTypeIndex("Ljava/lang/CharSequence;");
            int dialogListenerIdx = findTypeIndex("Landroid/content/DialogInterface$OnClickListener;");
            int hlsPlaylistDataIdx = findTypeIndex("Lcom/apple/android/music/playback/player/HlsPlaylistData;");
            int navHostFragmentIdx = findTypeIndex("Landroidx/navigation/fragment/NavHostFragment;");

            Set<Integer> selectorChooseProtos = new LinkedHashSet<>();
            Set<Integer> selectorPlaylistProtos = new LinkedHashSet<>();
            Set<Integer> navHelperProtos = new LinkedHashSet<>();
            Set<Integer> navRefProtos = new LinkedHashSet<>();
            Set<Integer> voidZeroProtos = new LinkedHashSet<>();
            Set<Integer> intZeroProtos = new LinkedHashSet<>();
            Set<Integer> dialogPosProtos = new LinkedHashSet<>();
            Set<Integer> dialogNegCharSeqProtos = new LinkedHashSet<>();

            for (int p = 0; p < protoCount; p++) {
                int base = protoOff + p * 12;
                int ret = buf.getInt(base + 4);
                int paramOff = buf.getInt(base + 8);
                int pLen = paramOff == 0 ? 0 : buf.getInt(paramOff);
                int p0 = pLen >= 1 ? (buf.getShort(paramOff + 4) & 0xFFFF) : -1;
                int p1 = pLen >= 2 ? (buf.getShort(paramOff + 6) & 0xFFFF) : -1;

                if (pLen == 0 && ret == voidIdx) voidZeroProtos.add(p);
                if (pLen == 0 && ret == intIdx) intZeroProtos.add(p);
                if (pLen == 2 && p0 == intIdx && p1 == mapIdx && ret == pairIdx) selectorChooseProtos.add(p);
                if (pLen == 2 && p0 == contextIdx && p1 == intIdx && ret == voidIdx) navHelperProtos.add(p);
                if (pLen == 2 && p0 == intIdx && p1 == dialogListenerIdx) dialogPosProtos.add(p);
                if (pLen == 2 && p0 == charSeqIdx && p1 == dialogListenerIdx) dialogNegCharSeqProtos.add(p);
                if (hlsPlaylistDataIdx >= 0) {
                    if (ret == hlsPlaylistDataIdx) {
                        selectorPlaylistProtos.add(p);
                    } else if (paramOff != 0) {
                        for (int j = 0; j < pLen; j++) {
                            if ((buf.getShort(paramOff + 4 + j * 2) & 0xFFFF) == hlsPlaylistDataIdx) {
                                selectorPlaylistProtos.add(p);
                                break;
                            }
                        }
                    }
                }
                if (navHostFragmentIdx >= 0 && ret == navHostFragmentIdx) {
                    navRefProtos.add(p);
                }
            }

            int[] pos = new int[1];
            for (int c = 0; c < classCount; c++) {
                int base = classOff + c * 32;
                int typeIdx = buf.getInt(base);
                int superIdx = buf.getInt(base + 8);
                int cdo = buf.getInt(base + 24);
                if (cdo == 0) continue;

                pos[0] = cdo;
                int sfCnt = readUleb128(pos);
                int ifCnt = readUleb128(pos);
                int dmCnt = readUleb128(pos);
                int vmCnt = readUleb128(pos);

                int fIdx = 0;
                int staticLists = 0;
                for (int j = 0; j < sfCnt; j++) {
                    fIdx += readUleb128(pos);
                    readUleb128(pos);
                    if ((buf.getShort(fieldOff + fIdx * 8 + 2) & 0xFFFF) == listIdx) staticLists++;
                }

                int strArrCount = 0, instanceLists = 0;
                boolean hasMinimalSeekBar = false;
                boolean extendsVdb = superIdx == viewDataBindingIdx && viewDataBindingIdx >= 0;

                fIdx = 0;
                for (int j = 0; j < ifCnt; j++) {
                    fIdx += readUleb128(pos);
                    readUleb128(pos);
                    int fTypeIdx = buf.getShort(fieldOff + fIdx * 8 + 2) & 0xFFFF;
                    if (fTypeIdx == stringArrayIdx) strArrCount++;
                    if (fTypeIdx == listIdx) instanceLists++;
                    if (extendsVdb && fTypeIdx == minimalSeekBarIdx && minimalSeekBarIdx >= 0) {
                        hasMinimalSeekBar = true;
                    }
                }
                if (hasMinimalSeekBar && out.badgeBaseClass == null) {
                    out.badgeBaseClass = descriptorToClassName(getType(typeIdx));
                }

                boolean hasPairChoose = false;
                boolean hasPlaylistMethod = false;
                boolean hasZeroVoidCtor = false;
                int zeroVoidCtorCode = 0;
                boolean hasStaticNav = false;
                boolean hasNavRef = false;
                boolean hasSetPos = false;
                boolean hasSetNegCharSeq = false;
                boolean hasCreate = false;
                String chooseMethodName = null;
                String qualityMethodName = null;
                int intZeroCnt = 0;
                String navMethodName = null;

                for (int kind = 0; kind < 2; kind++) {
                    int cnt = kind == 0 ? dmCnt : vmCnt;
                    int mIdx = 0;
                    for (int j = 0; j < cnt; j++) {
                        mIdx += readUleb128(pos);
                        int ma = readUleb128(pos);
                        int mco = readUleb128(pos);
                        int mBase = methodOff + mIdx * 8;
                        int pIdx = buf.getShort(mBase + 2) & 0xFFFF;
                        int mNameIdx = buf.getInt(mBase + 4);

                        if (selectorChooseProtos.contains(pIdx)) {
                            hasPairChoose = true;
                            chooseMethodName = getString(mNameIdx);
                        }
                        if (selectorPlaylistProtos.contains(pIdx)) hasPlaylistMethod = true;
                        if (intZeroProtos.contains(pIdx)) {
                            intZeroCnt++;
                            qualityMethodName = getString(mNameIdx);
                        }
                        if (kind == 0 && voidZeroProtos.contains(pIdx) && mco != 0
                                && "<init>".equals(getString(mNameIdx))) {
                            hasZeroVoidCtor = true;
                            zeroVoidCtorCode = mco;
                        }
                        if (navHelperProtos.contains(pIdx) && (ma & 0x08) != 0) {
                            hasStaticNav = true;
                            navMethodName = getString(mNameIdx);
                        }
                        if (navRefProtos.contains(pIdx)) hasNavRef = true;
                        if (dialogPosProtos.contains(pIdx) && "setPositiveButton".equals(getString(mNameIdx))) {
                            hasSetPos = true;
                        }
                        if (dialogNegCharSeqProtos.contains(pIdx)) hasSetNegCharSeq = true;
                        if ((ma & 0x08) == 0 && "create".equals(getString(mNameIdx))) {
                            int paramOff = buf.getInt(protoOff + pIdx * 12 + 8);
                            if (paramOff == 0 || buf.getInt(paramOff) == 0) hasCreate = true;
                        }
                    }
                }

                if (out.selectorClass == null && hasPairChoose && hasPlaylistMethod) {
                    out.selectorClass = descriptorToClassName(getType(typeIdx));
                    out.selectorChooseMethod = chooseMethodName;
                    if (intZeroCnt == 1) out.selectorQualityMethod = qualityMethodName;
                }
                boolean listFlavors = instanceLists == 2 && staticLists == 3 && strArrCount == 0;
                if (out.flavorClass == null && (strArrCount == 2 || listFlavors) && hasZeroVoidCtor) {
                    if (codeReferencesAnyString(zeroVoidCtorCode, "HIGH_QUALITY", "LOSSLESS", "HIGH_RES_LOSSLESS")) {
                        String classDesc = getType(typeIdx);
                        String flavorType = listFlavors ? "Ljava/util/List;" : "[Ljava/lang/String;";
                        List<DexFieldRef> writes = extractFieldWrites(zeroVoidCtorCode, classDesc);
                        for (int k = writes.size() - 1; k >= 0; k--) {
                            if (flavorType.equals(writes.get(k).type)) {
                                out.flavorClass = descriptorToClassName(classDesc);
                                out.flavorField = writes.get(k).name;
                                break;
                            }
                        }
                    }
                }
                if (out.navClass == null && hasStaticNav && hasNavRef) {
                    out.navClass = descriptorToClassName(getType(typeIdx));
                    out.navMethod = navMethodName;
                }
                if (hasSetPos && hasSetNegCharSeq && hasCreate) {
                    String cn = descriptorToClassName(getType(typeIdx));
                    if (out.dialogClass == null || cn.startsWith("androidx.appcompat.")) {
                        out.dialogClass = cn;
                    }
                }
            }
        }

        void collectSubclasses(String superDesc, List<DexClassInfo> out) {
            int superIdxTarget = findTypeIndex(superDesc);
            if (superIdxTarget < 0) return;
            for (int c = 0; c < classCount; c++) {
                int base = classOff + c * 32;
                if (buf.getInt(base + 8) == superIdxTarget) {
                    out.add(readClassDef(c));
                }
            }
        }

        DexClassInfo loadClassInfo(String desc) {
            int targetIdx = findTypeIndex(desc);
            if (targetIdx < 0) return null;
            for (int c = 0; c < classCount; c++) {
                if (buf.getInt(classOff + c * 32) == targetIdx) {
                    return readClassDef(c);
                }
            }
            return null;
        }

        private DexClassInfo readClassDef(int c) {
            int base = classOff + c * 32;
            String classDesc = getType(buf.getInt(base));
            int superIdx = buf.getInt(base + 8);
            String superDesc = superIdx >= 0 ? getType(superIdx) : null;
            List<String> interfaces = readInterfaces(buf.getInt(base + 12));
            int cdo = buf.getInt(base + 24);
            if (cdo == 0) {
                return new DexClassInfo(classDesc, superDesc, interfaces, Collections.emptyList(), Collections.emptyList());
            }
            int[] pos = new int[]{cdo};
            int sfCnt = readUleb128(pos);
            int ifCnt = readUleb128(pos);
            int dmCnt = readUleb128(pos);
            int vmCnt = readUleb128(pos);
            int fIdx = 0;
            for (int j = 0; j < sfCnt; j++) {
                fIdx += readUleb128(pos);
                readUleb128(pos);
            }
            List<DexFieldInfo> instFields = new ArrayList<>(ifCnt);
            fIdx = 0;
            for (int j = 0; j < ifCnt; j++) {
                fIdx += readUleb128(pos);
                readUleb128(pos);
                int fBase = fieldOff + fIdx * 8;
                instFields.add(new DexFieldInfo(
                        getString(buf.getInt(fBase + 4)),
                        getType(buf.getShort(fBase + 2) & 0xFFFF)));
            }
            List<DexMethodInfo> methods = new ArrayList<>(dmCnt + vmCnt);
            for (int kind = 0; kind < 2; kind++) {
                int cnt = kind == 0 ? dmCnt : vmCnt;
                int mIdx = 0;
                for (int j = 0; j < cnt; j++) {
                    mIdx += readUleb128(pos);
                    int ma = readUleb128(pos);
                    int mco = readUleb128(pos);
                    int mBase = methodOff + mIdx * 8;
                    methods.add(new DexMethodInfo(
                            this,
                            getString(buf.getInt(mBase + 4)),
                            getProto(buf.getShort(mBase + 2) & 0xFFFF),
                            ma,
                            mco));
                }
            }
            return new DexClassInfo(classDesc, superDesc, interfaces, instFields, methods);
        }

        private List<String> readInterfaces(int ifacesOff) {
            if (ifacesOff == 0) return Collections.emptyList();
            int len = buf.getInt(ifacesOff);
            List<String> list = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                list.add(getType(buf.getShort(ifacesOff + 4 + i * 2) & 0xFFFF));
            }
            return list;
        }

        LyricsCode lyricsCode(int codeOff) {
            LyricsCode result = new LyricsCode();
            int count = codeInsnSize(codeOff), start = codeOff + 16;
            for (int pc = 0; pc + 1 < count; ) {
                int offset = start + pc * 2;
                int unit = buf.getShort(offset) & 0xffff, op = unit & 0xff;
                int index = buf.getShort(offset + 2) & 0xffff;
                if (op == 0x14 && pc + 2 < count) { // const
                    int value = buf.getInt(offset + 2);
                    if ((value >>> 24) == 0x7f) result.ids.add(value);
                } else if (op == 0x22) { // new-instance
                    result.created.add(getType(index));
                } else if ((op == 0x6e || op == 0x74) && index < methodCount) { // invoke-virtual[/range]
                    result.calls.add(getString(buf.getInt(methodOff + index * 8 + 4)));
                }
                pc += dalvikInsnWidth(start, count, pc, unit);
            }
            return result;
        }

        int codeInsnSize(int codeOff) {
            return codeOff == 0 ? 0 : buf.getInt(codeOff + 12);
        }

        boolean codeReferencesString(int codeOff, String target) {
            return codeReferencesAnyString(codeOff, target);
        }

        boolean codeReferencesAnyString(int codeOff, String... targets) {
            if (codeOff == 0) return false;
            int[] targetIndices = new int[targets.length];
            boolean anyFound = false;
            for (int i = 0; i < targets.length; i++) {
                targetIndices[i] = findStringIndex(targets[i]);
                if (targetIndices[i] >= 0) anyFound = true;
            }
            if (!anyFound) return false;
            int count = buf.getInt(codeOff + 12);
            int start = codeOff + 16;
            int pc = 0;
            while (pc < count) {
                int unit = buf.getShort(start + pc * 2) & 0xFFFF;
                int op = unit & 0xFF;
                if (op == 0x1a && pc + 1 < count) {
                    int idx = buf.getShort(start + (pc + 1) * 2) & 0xFFFF;
                    for (int ti : targetIndices) if (idx == ti) return true;
                } else if (op == 0x1b && pc + 2 < count) {
                    int idx = buf.getInt(start + (pc + 1) * 2);
                    for (int ti : targetIndices) if (idx == ti) return true;
                }
                pc += dalvikInsnWidth(start, count, pc, unit);
            }
            return false;
        }

        List<DexFieldRef> extractFieldReads(int codeOff, String ownerDesc) {
            return extractFieldOps(codeOff, ownerDesc, true);
        }

        List<DexFieldRef> extractFieldWrites(int codeOff, String ownerDesc) {
            return extractFieldOps(codeOff, ownerDesc, false);
        }

        private List<DexFieldRef> extractFieldOps(int codeOff, String ownerDesc, boolean reads) {
            List<DexFieldRef> out = new ArrayList<>();
            if (codeOff == 0) return out;
            int ownerTypeIdx = findTypeIndex(ownerDesc);
            if (ownerTypeIdx < 0) return out;
            int count = buf.getInt(codeOff + 12);
            int start = codeOff + 16;
            int pc = 0;
            while (pc < count) {
                int unit = buf.getShort(start + pc * 2) & 0xFFFF;
                int op = unit & 0xFF;
                boolean match = reads ? (op >= 0x52 && op <= 0x58) : (op >= 0x59 && op <= 0x5f);
                if (match && pc + 1 < count) {
                    int fi = buf.getShort(start + (pc + 1) * 2) & 0xFFFF;
                    if (fi < fieldCount) {
                        int fBase = fieldOff + fi * 8;
                        int ci = buf.getShort(fBase) & 0xFFFF;
                        if (ci == ownerTypeIdx) {
                            int ti = buf.getShort(fBase + 2) & 0xFFFF;
                            int ni = buf.getInt(fBase + 4);
                            out.add(new DexFieldRef(getString(ni), getType(ti)));
                        }
                    }
                }
                pc += dalvikInsnWidth(start, count, pc, unit);
            }
            return out;
        }

        private int dalvikInsnWidth(int baseOffset, int count, int pc, int unit) {
            int op = unit & 0xFF;
            if (op == 0x00) {
                if (unit == 0x0100 && pc + 1 < count) {
                    int size = buf.getShort(baseOffset + (pc + 1) * 2) & 0xFFFF;
                    return 4 + size * 2;
                }
                if (unit == 0x0200 && pc + 1 < count) {
                    int size = buf.getShort(baseOffset + (pc + 1) * 2) & 0xFFFF;
                    return 2 + size * 4;
                }
                if (unit == 0x0300 && pc + 3 < count) {
                    int elemWidth = buf.getShort(baseOffset + (pc + 1) * 2) & 0xFFFF;
                    int size = buf.getInt(baseOffset + (pc + 2) * 2);
                    return 4 + (elemWidth * size + 1) / 2;
                }
                return 1;
            }
            switch (op) {
                case 0x01: case 0x04: case 0x07: case 0x0a: case 0x0b: case 0x0c: case 0x0d:
                case 0x0e: case 0x0f: case 0x10: case 0x11: case 0x12:
                case 0x1d: case 0x1e: case 0x21: case 0x27: case 0x28:
                    return 1;
                case 0x18:
                    return 5;
                case 0xfa: case 0xfb:
                    return 4;
                case 0x03: case 0x06: case 0x09: case 0x14: case 0x17: case 0x1b:
                case 0x24: case 0x25: case 0x26: case 0x2a: case 0x2b: case 0x2c:
                case 0x6e: case 0x6f: case 0x70: case 0x71: case 0x72:
                case 0x74: case 0x75: case 0x76: case 0x77: case 0x78:
                    return 3;
                default:
                    if ((op >= 0x3e && op <= 0x43) || (op >= 0x7b && op <= 0x8f)
                            || (op >= 0xb0 && op <= 0xcf) || op >= 0xe3) {
                        return 1;
                    }
                    return 2;
            }
        }
    }
}
