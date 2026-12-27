package com.excent.audioenhancer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.*;

/**
 * Compatibility & graceful-degradation checks covering:
 * - Structural DEX resolution against real Apple Music 1626 and 1631 APKs
 * - Synthetic Apple Music 1629 (-repackageclasses "") multi-layout flat-package APK
 * - Renamed settings2 (um8/wm8) NativeQualityPage takeover
 * - AM++ 1.7.2/1.7.3 Glasmio RegularGlass & Backdrop masks and material fallback policy
 * - PlaybackObserver, StreamSelection, and QualityTakeover graceful degradation
 */
public final class HostCompatibilityChecks {
    private static int checks;

    private static void check(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError("FAILED: " + name);
        }
        checks++;
    }

    public static void main(String[] args) throws Exception {
        String apk1626 = args.length >= 1 && !"-".equals(args[0]) ? args[0] : null;
        String synth1629Apk = args.length >= 2 && !"-".equals(args[1]) ? args[1] : null;
        String synth1629Classes = args.length >= 3 && !"-".equals(args[2]) ? args[2] : null;

        testMaterialPolicyAndMasks();
        if (args.length >= 4 && !"-".equals(args[3])) testReal1631Scan(args[3]);
        if (apk1626 != null) {
            testReal1626ZeroHintScan(apk1626);
        }
        if (synth1629Apk != null && synth1629Classes != null) {
            testSynthetic1629RepackageClassesApk(synth1629Apk, synth1629Classes);
        }
        testRenamedSettings2NativeQualityPage();
        testPlaybackObserverDegradation();
        testStreamSelectionDegradation();
        testDynamicPlaybackQueueMediaSourceReload();
        testQualityTakeoverDegradation();

        System.out.println(checks + " host-compatibility checks passed");
    }

    // -------------------------------------------------------------------------
    // 1. Material policy & Glasmio RegularGlass / DrawBackdrop masks
    // -------------------------------------------------------------------------
    private static void testMaterialPolicyAndMasks() {
        check(MenuMaterialPolicy.INSTANCE.regularGlassDefaultMask(17) == 0x3FE0,
                "AM++ 1.7.2 regularGlass-GiqRkOo$default mask");
        check(MenuMaterialPolicy.INSTANCE.regularGlassDefaultMask(20) == 0x1FFE0,
                "AM++ 1.7.3 regularGlass-RXKJF1Y$default mask");
        check(MenuMaterialPolicy.INSTANCE.drawBackdropDefaultMask(18, 12) == (0x7FFF & ~0b111 & ~(1 << 11)),
                "AM++ DrawBackdropModifierKt mask");

        MenuMaterialDecision glass = MenuMaterialPolicy.INSTANCE.resolve(
                new MenuMaterialProbe(35, true, true, true, true, 6, true, 0xFF1C1C1E, true, 150, true));
        check(glass.getTier() == MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS, "Tier 1 resolved");
        check(glass.getDiffusionPercent() == 100 && glass.getClearMaterial(),
                "diffusionPercent clamped & clearMaterial propagated");

        MenuMaterialDecision miuix = MenuMaterialPolicy.INSTANCE.resolve(
                new MenuMaterialProbe(35, true, false, false, false, 0, true, 0xFF1C1C1E, true, 40, false));
        check(miuix.getTier() == MenuMaterialTier.MIUIX_MENU, "Tier 2 fallback when glass disabled");

        MenuMaterialDecision nativeTier = MenuMaterialPolicy.INSTANCE.resolve(
                new MenuMaterialProbe(35, true, true, true, true, 4, false, 0xFF1C1C1E, true, 50, false));
        // When Glass is disabled/unavailable & Miuix unavailable, falls back to Apple native bottom bar
        MenuMaterialDecision nativeFallback = MenuMaterialPolicy.INSTANCE.resolve(
                new MenuMaterialProbe(35, true, false, false, false, 0, false, 0xFF1C1C1E, true, 50, false));
        check(nativeTier.getTier() == MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS, "Glass beats missing Miuix");
        check(nativeFallback.getTier() == MenuMaterialTier.APPLE_MUSIC_BOTTOM_BAR,
                "Tier 3 fallback when Glass & Miuix unavailable");
    }

    // -------------------------------------------------------------------------
    // 2. Real Apple Music 1631 and 1626 DEX scans & persistent cache hit
    // -------------------------------------------------------------------------
    private static void testReal1631Scan(String apkPath) throws Exception {
        // Scan the actual DEX, then exercise the resolved constructor fields on a desktop double.
        Map<String, String> sources = Map.of("rc1", """
                import java.util.List;
                public final class rc1 {
                    public static final List<String> f = List.of("HLS"), g = List.of("HQ"), h = List.of("1080p","720p");
                    public final List<String> d = h;
                    public final List<String> e = g;
                }
                """);
        ClassLoader loader = new ChildFirstLoader(compileInMemory(sources), HostCompatibilityChecks.class.getClassLoader());
        File dir = Files.createTempDirectory("ae-1631-cache").toFile();
        try {
            HostResolver resolver = new HostResolver(loader, List.of(apkPath), dir, 1631L);
            HostResolver.LyricsTargets t = resolver.resolveLyricsControls();
            check(t.timerId == 0x7f0a077a && "P1".equals(t.cancel) && "b2".equals(t.start), "1631 timer pair");
            check("com.apple.android.music.player.fragment.q".equals(t.click), "1631 translation popup");
            check((HostResolver.VOCAL_CONTROL + "$g").equals(t.touch), "1631 Sing gesture");
            Properties props = new Properties();
            try (FileInputStream in = new FileInputStream(new File(dir, "host-targets-v2.properties"))) { props.load(in); }
            check("n99".equals(props.getProperty("selectorClass")) && "g".equals(props.getProperty("selectorChooseMethod"))
                    && "f".equals(props.getProperty("selectorQualityMethod")), "1631 download selector");
            check("cxf".equals(props.getProperty("badgeBaseClass")) && "dxf".equals(props.getProperty("badgeImplClasses"))
                    && "k".equals(props.getProperty("badgeExecuteMethods")), "1631 player badge");
            check("jyf".equals(props.getProperty("y0Class")) && "T".equals(props.getProperty("y0Variant"))
                    && "R".equals(props.getProperty("y0SampleRate")) && "Q".equals(props.getProperty("y0BitDepth"))
                    && "S".equals(props.getProperty("y0Codec")), "1631 player format metadata");
            check("rc1".equals(props.getProperty("flavorClass")) && "e".equals(props.getProperty("flavorField")),
                    "1631 list flavor class and audio field");
            HostResolver.DownloadFlavorTarget flavor = resolver.resolveDownloadFlavor();
            Object cfg = flavor.ctor.newInstance();
            Field audio = flavor.resolveAudioField(cfg);
            flavor.requestHls(cfg);
            check(List.of("HLS").equals(audio.get(cfg)), "1631 request HLS for HQ singleton");
            check(List.of("1080p", "720p").equals(cfg.getClass().getField("d").get(cfg)), "video unchanged");
            check(List.of("HQ").equals(cfg.getClass().getField("g").get(null)), "static default untouched");
            List<String> unknown = List.of("future");
            audio.set(cfg, unknown);
            flavor.requestHls(cfg);
            check(audio.get(cfg) == unknown, "unrecognized flavor left intact");
        } finally { deleteTree(dir); }
    }

    private static void testReal1626ZeroHintScan(String apkPath) throws Exception {
        File cacheDir = Files.createTempDirectory("ae-1626-cache").toFile();
        try {
            HostResolver scanner = new HostResolver(
                    HostCompatibilityChecks.class.getClassLoader(),
                    List.of(apkPath),
                    cacheDir,
                    1626L);
            scanner.resolveDownloadSelector();
            HostResolver.LyricsTargets lyrics = scanner.resolveLyricsControls();
            check(lyrics.timerId == 0x7f0a077b && "a2".equals(lyrics.start) && "O1".equals(lyrics.cancel),
                    "1626 lyrics controls fade timer");
            check("com.apple.android.music.player.fragment.Z".equals(lyrics.click),
                    "1626 translations popup click listener");
            check("com.apple.android.music.common.views.VocalAttenuationControl$e".equals(lyrics.touch),
                    "1626 lyrics slider touch listener");

            File cacheFile = new File(cacheDir, "host-targets-v2.properties");
            check(cacheFile.isFile(), "1626 host-targets-v2.properties written");

            Properties props = new Properties();
            try (FileInputStream in = new FileInputStream(cacheFile)) {
                props.load(in);
            }
            check("F8.k".equals(props.getProperty("selectorClass")),
                    "1626 zero-hint selectorClass=" + props.getProperty("selectorClass"));
            String chooseName = props.getProperty("selectorChooseMethod");
            check("g".equals(chooseName), "1626 zero-hint selectorChooseMethod=" + chooseName);
            check("f".equals(props.getProperty("selectorQualityMethod")),
                    "1626 zero-hint selectorQualityMethod=" + props.getProperty("selectorQualityMethod"));
            check("z8.b".equals(props.getProperty("flavorClass")),
                    "1626 zero-hint flavorClass=" + props.getProperty("flavorClass"));
            check(props.getProperty("flavorField") != null && !props.getProperty("flavorField").isEmpty(),
                    "1626 zero-hint flavorField");
            check("q8.pb".equals(props.getProperty("badgeBaseClass")),
                    "1626 zero-hint badgeBaseClass=" + props.getProperty("badgeBaseClass"));
            check(props.getProperty("badgeImplClasses", "").contains("q8.qb"),
                    "1626 zero-hint badgeImplClasses=" + props.getProperty("badgeImplClasses"));
            check(props.getProperty("badgeExecuteMethods", "").contains("l"),
                    "1626 zero-hint badgeExecuteMethods");
            check(props.getProperty("badgeNativeClickFields", "").contains("n0"),
                    "1626 zero-hint badgeNativeClickFields");
            check("h0".equals(props.getProperty("badgePresenterField")),
                    "1626 zero-hint badgePresenterField=" + props.getProperty("badgePresenterField"));
            String ctxMethod = props.getProperty("badgePresenterCtxMethod");
            check("K".equals(ctxMethod) || "I".equals(ctxMethod),
                    "1626 zero-hint presenterCtxMethod=" + ctxMethod);
            check("com.apple.android.music.player.Y0".equals(props.getProperty("y0Class")),
                    "1626 zero-hint y0Class=" + props.getProperty("y0Class"));
            check("W".equals(props.getProperty("y0Variant")), "1626 y0Variant=W");
            check("U".equals(props.getProperty("y0SampleRate")), "1626 y0SampleRate=U");
            check("T".equals(props.getProperty("y0BitDepth")), "1626 y0BitDepth=T");
            check("V".equals(props.getProperty("y0Codec")), "1626 y0Codec=V");
            check("c".equals(props.getProperty("y0Duration")), "1626 y0Duration=c");
            check("a".equals(props.getProperty("y0Live")), "1626 y0Live=a");
            check("M9.p".equals(props.getProperty("navClass")) && "a".equals(props.getProperty("navMethod")),
                    "1626 zero-hint navHelper=" + props.getProperty("navClass") + "." + props.getProperty("navMethod"));
            check("androidx.appcompat.app.d$a".equals(props.getProperty("dialogClass")),
                    "1626 zero-hint dialogClass=" + props.getProperty("dialogClass"));

            // Verify cache hit on subsequent HostResolver without re-scanning
            Map<String, byte[]> stub = compileInMemory(Map.of(
                    "F8.k",
                    "package F8; import java.util.Map; import kotlin.Pair;\n"
                    + "public final class k { public static Pair " + chooseName + "(int q, Map m) { return null; } }\n"));
            ChildFirstLoader f8Loader = new ChildFirstLoader(stub, HostCompatibilityChecks.class.getClassLoader());
            long stampTime = cacheFile.lastModified() - 5000L;
            cacheFile.setLastModified(stampTime);
            HostResolver cached = new HostResolver(f8Loader, List.of(apkPath), cacheDir, 1626L);
            HostResolver.DownloadSelectorTarget target = cached.resolveDownloadSelector();
            HostResolver.LyricsTargets cachedLyrics = cached.resolveLyricsControls();
            check(lyrics.click.equals(cachedLyrics.click) && lyrics.touch.equals(cachedLyrics.touch)
                            && lyrics.timerId == cachedLyrics.timerId && lyrics.start.equals(cachedLyrics.start)
                            && lyrics.cancel.equals(cachedLyrics.cancel), "lyrics targets survive cache reload");
            check(target != null && "F8.k".equals(target.owner.getName())
                    && chooseName.equals(target.chooseMethod.getName()), "1626 cache-hit live F8.k resolve");
            check(cacheFile.lastModified() == stampTime, "cache hit did not rescan APK");
            // A malformed Properties escape must not disable all host target resolution.
            Files.writeString(cacheFile.toPath(), "stamp=" + props.getProperty("stamp") + "\ninvalid=" + "\\" + "uXXXX\n");
            HostResolver corrupt = new HostResolver(f8Loader, List.of(apkPath), cacheDir, 1626L);
            check(corrupt.resolveDownloadSelector() != null, "malformed cache rescanned");
            Properties repaired = new Properties();
            try (FileInputStream in = new FileInputStream(cacheFile)) { repaired.load(in); }
            check(repaired.getProperty("selectorClass") != null, "malformed cache replaced");
        } finally {
            deleteTree(cacheDir);
        }
    }

    // -------------------------------------------------------------------------
    // 3. Synthetic 1629 (-repackageclasses "") multi-layout flat-package APK
    // -------------------------------------------------------------------------
    private static void testSynthetic1629RepackageClassesApk(String apkPath, String classesDir) throws Exception {
        File cacheDir = Files.createTempDirectory("ae-1629-cache").toFile();
        try (URLClassLoader synthLoader = new URLClassLoader(
                new URL[]{new File(classesDir).toURI().toURL()},
                HostCompatibilityChecks.class.getClassLoader())) {
            HostResolver resolver = new HostResolver(synthLoader, List.of(apkPath), cacheDir, 1629L);

            HostResolver.DownloadSelectorTarget sel = resolver.resolveDownloadSelector();
            check(sel != null && "d0".equals(sel.owner.getName())
                    && "a".equals(sel.chooseMethod.getName())
                    && sel.qualityMethod != null && "b".equals(sel.qualityMethod.getName()),
                    "1629 flat DownloadSelector resolved");

            HostResolver.DownloadFlavorTarget flav = resolver.resolveDownloadFlavor();
            check(flav != null && "f0".equals(flav.ctor.getDeclaringClass().getName()),
                    "1629 flat DownloadFlavor resolved");
            Object fInstance = flav.ctor.newInstance();
            Field audioField = flav.resolveAudioField(fInstance);
            check(audioField != null && "b".equals(audioField.getName()),
                    "1629 DownloadFlavor skips video 720p field and selects audio field b");
            flav.requestHls(fInstance);
            check(Arrays.equals(new String[]{"HLS"}, (String[]) audioField.get(fInstance)), "legacy array HLS flavor");

            HostResolver.PlayerBadgeTarget badge = resolver.resolvePlayerBadge();
            check(badge != null && "p0".equals(badge.bindingBase.getName()),
                    "1629 flat PlayerBadge base p0 resolved");
            check(badge.impls.size() == 2, "1629 multi-layout badge impl count=2, got " + badge.impls.size());
            Set<String> implNames = new HashSet<>();
            for (HostResolver.PlayerBadgeImplTarget impl : badge.impls) {
                implNames.add(impl.implClass.getName());
                check("exec".equals(impl.executeBindings.getName()),
                        "1629 impl exec method on " + impl.implClass.getName());
                check(impl.nativeClickField != null,
                        "1629 nativeClickField resolved on " + impl.implClass.getName());
            }
            check(implNames.contains("p1") && implNames.contains("p2"), "1629 badge impls p1 and p2");
            check(badge.rootViewField != null && "root".equals(badge.rootViewField.getName()),
                    "1629 ViewDataBinding rootViewField");
            check(badge.karaokeBadgeField != null && "k1".equals(badge.karaokeBadgeField.getName()),
                    "1629 karaokeBadgeField=k1");
            check(badge.stateModelField != null && "m1".equals(badge.stateModelField.getName()),
                    "1629 stateModelField=m1");
            check(badge.presenterField != null && "r1".equals(badge.presenterField.getName())
                    && badge.presenterContextMethod != null && "c".equals(badge.presenterContextMethod.getName()),
                    "1629 presenterField=r1 & presenterContextMethod=c");
            check(badge.y0Variant != null && "v".equals(badge.y0Variant.getName()), "1629 y0Variant=v");
            check(badge.y0SampleRate != null && "sr".equals(badge.y0SampleRate.getName()), "1629 y0SampleRate=sr");
            check(badge.y0BitDepth != null && "bd".equals(badge.y0BitDepth.getName()), "1629 y0BitDepth=bd");
            check(badge.y0Codec != null && "codec".equals(badge.y0Codec.getName()), "1629 y0Codec=codec");
            check(badge.y0Duration != null && "dur".equals(badge.y0Duration.getName()), "1629 y0Duration=dur");
            check(badge.y0Live != null && "live".equals(badge.y0Live.getName()), "1629 y0Live=live");

            HostResolver.NavHelperTarget nav = resolver.resolveNavHelper();
            check(nav != null && "n0".equals(nav.openMethod.getDeclaringClass().getName())
                    && "go".equals(nav.openMethod.getName()), "1629 flat NavHelper n0.go resolved");

            HostResolver.DialogBuilderTarget dlg = resolver.resolveDialogBuilder();
            check(dlg != null && "x0$a".equals(dlg.builderClass.getName())
                    && dlg.setPositiveButton != null && dlg.setNegativeButtonText != null && dlg.createMethod != null,
                    "1629 flat DialogBuilder x0$a resolved");
        } finally {
            deleteTree(cacheDir);
        }
    }

    // -------------------------------------------------------------------------
    // 4. Renamed settings2 (um8/wm8) NativeQualityPage structural takeover
    // -------------------------------------------------------------------------
    private static void testRenamedSettings2NativeQualityPage() throws Exception {
        Map<String, String> src = new LinkedHashMap<>();
        src.put("android.content.res.Resources",
                "package android.content.res;\n"
              + "public class Resources {\n"
              + "  public int getIdentifier(String n, String t, String p) {\n"
              + "    if (\"settings_dolby_atmos_preference_title\".equals(n)) return 1;\n"
              + "    if (\"setting_dolby_atmos_download_title\".equals(n)) return 2;\n"
              + "    if (\"settings_audio_quality_preference_title\".equals(n)) return 3;\n"
              + "    return 0;\n"
              + "  }\n"
              + "  public String getString(int id) {\n"
              + "    return id == 1 ? \"Dolby Atmos\" : id == 2 ? \"Download Dolby Atmos\" : id == 3 ? \"Audio Quality\" : \"\";\n"
              + "  }\n"
              + "}");
        src.put("android.content.Context", "package android.content; public class Context {}");
        src.put("android.app.Application",
                "package android.app; import android.content.res.Resources;\n"
              + "public class Application extends android.content.Context {\n"
              + "  private final Resources r = new Resources(); public Resources getResources() { return r; }\n"
              + "}");
        src.put("p.Act", "package p; public interface Act { Object invoke(); }");
        src.put("p.Chg", "package p; public interface Chg { Object invoke(Object arg); }");
        src.put("com.apple.android.music.settings2.model.BaseRow",
                "package com.apple.android.music.settings2.model; public abstract class BaseRow {}");
        src.put("com.apple.android.music.settings2.model.CatX",
                "package com.apple.android.music.settings2.model; import java.util.*;\n"
              + "public final class CatX extends BaseRow {\n"
              + "  public final String t; public final List its; public final CharSequence ft;\n"
              + "  public CatX(String t, List its, CharSequence ft, int mask) {\n"
              + "    this.t = (mask & 1) != 0 ? \"\" : t;\n"
              + "    this.its = its;\n"
              + "    this.ft = (mask & 8) != 0 ? null : ft;\n"
              + "  }\n"
              + "}");
        src.put("com.apple.android.music.settings2.model.ToggleX",
                "package com.apple.android.music.settings2.model; import p.Chg;\n"
              + "public final class ToggleX extends BaseRow {\n"
              + "  public final boolean b_on, e_en; public final String c_title, d_sum; public final Chg f_cb;\n"
              + "  public ToggleX(boolean on, String title, String sum, boolean en, Chg cb) {\n"
              + "    this.b_on = on; this.c_title = title; this.d_sum = sum; this.e_en = en; this.f_cb = cb;\n"
              + "  }\n"
              + "}");
        src.put("com.apple.android.music.settings2.model.LinkX",
                "package com.apple.android.music.settings2.model; import p.Act;\n"
              + "public final class LinkX extends BaseRow {\n"
              + "  public final String b_title, c_sum, e_v; public final boolean d_en, g_f1, h_f2, i_f3; public final Object f_art; public final Act j_cb;\n"
              + "  public LinkX(String title, String sum, boolean en, String v, Object art, Act cb, int mask) {\n"
              + "    this.b_title = title;\n"
              + "    this.c_sum = (mask & 4) != 0 ? null : sum;\n"
              + "    this.d_en = (mask & 8) != 0 ? true : en;\n"
              + "    this.e_v = (mask & 16) != 0 ? null : v;\n"
              + "    this.f_art = (mask & 32) != 0 ? null : art;\n"
              + "    this.g_f1 = (mask & 64) == 0; this.h_f2 = (mask & 128) == 0; this.i_f3 = (mask & 256) == 0;\n"
              + "    this.j_cb = (mask & 512) != 0 ? null : cb;\n"
              + "  }\n"
              + "}");
        src.put("com.apple.android.music.settings2.model.SettingsViewModel",
                "package com.apple.android.music.settings2.model; import java.util.*; import p.*;\n"
              + "public final class SettingsViewModel {\n"
              + "  public CatX getAudioCategory(Act a, Act b, Act c, String s, boolean avail, boolean on) {\n"
              + "    return new CatX(\"Audio\", List.of(new LinkX(\"Audio Quality\", \"Lossless\", true, \"Lossless\", null, a, 256),\n"
              + "        new ToggleX(on, \"Dolby Atmos\", \"Auto\", true, v -> null),\n"
              + "        new ToggleX(false, \"Crossfade\", \"Off\", true, v -> null)), null, 8);\n"
              + "  }\n"
              + "  public CatX getDownloadsCategory(Act a, Act b, Act c, String s, boolean avail, boolean on, boolean x, boolean y) {\n"
              + "    return new CatX(\"Downloads\", List.of(new ToggleX(on, \"Download Dolby Atmos\", null, true, v -> null)), null, 8);\n"
              + "  }\n"
              + "  public List<BaseRow> getPreferenceItems(Act a, Act b) { return List.of(); }\n"
              + "}");
        src.put("com.apple.android.music.settings2.model.AudioQualitySettingsViewModel",
                "package com.apple.android.music.settings2.model; import java.util.*; import p.*;\n"
              + "public final class AudioQualitySettingsViewModel {\n"
              + "  public List<BaseRow> getPreferenceItems(Act a, Act b, Act c) {\n"
              + "    return List.of(new CatX(null, List.of(\n"
              + "        new ToggleX(true, \"Lossless Audio\", \"Details\", true, v -> null),\n"
              + "        new LinkX(\"Cellular\", \"High\", true, null, null, a, 256)), null, 59));\n"
              + "  }\n"
              + "}");

        ChildFirstLoader loader = new ChildFirstLoader(compileInMemory(src), HostCompatibilityChecks.class.getClassLoader());
        Class<?> bridgeCls = loader.loadClass(Settings2Runner.class.getName());
        int passed = (int) bridgeCls.getDeclaredMethod("run", ClassLoader.class).invoke(null, loader);
        checks += passed;
    }

    public static final class Settings2Runner {
        public static int run(ClassLoader loader) throws Throwable {
            FakeHookRuntime rt = new FakeHookRuntime(loader);
            AtomicBoolean active = new AtomicBoolean(true);
            NativeQualityPage page = new NativeQualityPage(rt.contextProxy(), active::get);
            page.install();
            if (rt.hooks.size() != 3) throw new AssertionError("expected 3 hooks, got " + rt.hooks.size());
            for (HookEntry e : rt.hooks) {
                if (e.exclusive) throw new AssertionError("exclusive hook forbidden");
                if (e.target.getDeclaringClass().getSimpleName().equals("SettingsViewModel")
                        && e.target.getName().equals("getPreferenceItems")) {
                    throw new AssertionError("SettingsViewModel.getPreferenceItems must never be hooked");
                }
            }
            Object vm = loader.loadClass("com.apple.android.music.settings2.model.SettingsViewModel").getConstructor().newInstance();
            Class<?> actCls = loader.loadClass("p.Act");
            Object act = Proxy.newProxyInstance(loader, new Class<?>[]{actCls}, (p, m, a) -> null);
            Method audioCatM = vm.getClass().getDeclaredMethod("getAudioCategory", actCls, actCls, actCls, String.class, boolean.class, boolean.class);
            Object cat = rt.invokeHooked(audioCatM, vm, new Object[]{act, act, act, "", true, true},
                    () -> audioCatM.invoke(vm, act, act, act, "", true, true));
            List<?> rows = (List<?>) cat.getClass().getField("its").get(cat);
            Object link = rows.get(0);
            Object atmos = rows.get(1);
            Object crossfade = rows.get(2);
            if (link.getClass().getField("d_en").getBoolean(link)) throw new AssertionError("Audio quality link not greyed out");
            if (atmos.getClass().getField("e_en").getBoolean(atmos)) throw new AssertionError("Atmos toggle not greyed out");
            if (!crossfade.getClass().getField("e_en").getBoolean(crossfade)) throw new AssertionError("Crossfade should remain enabled");

            Object qVm = loader.loadClass("com.apple.android.music.settings2.model.AudioQualitySettingsViewModel").getConstructor().newInstance();
            Method qItems = qVm.getClass().getDeclaredMethod("getPreferenceItems", actCls, actCls, actCls);
            List<?> qCats = (List<?>) rt.invokeHooked(qItems, qVm, new Object[]{act, act, act},
                    () -> qItems.invoke(qVm, act, act, act));
            Object qCat = qCats.get(0);
            CharSequence footer = (CharSequence) qCat.getClass().getField("ft").get(qCat);
            if (!NativeQualityPage.NOTICE.equals(String.valueOf(footer))) {
                throw new AssertionError("Missing 2nd-level notice footer: " + footer);
            }
            List<?> qRows = (List<?>) qCat.getClass().getField("its").get(qCat);
            if (((boolean) qRows.get(0).getClass().getField("e_en").get(qRows.get(0)))
                    || ((boolean) qRows.get(1).getClass().getField("d_en").get(qRows.get(1)))) {
                throw new AssertionError("2nd-level rows should be disabled");
            }
            page.close();
            return 4;
        }
    }

    // -------------------------------------------------------------------------
    // 5. PlaybackObserver graceful degradation (old/changed ExoMediaPlayer)
    // -------------------------------------------------------------------------
    private static void testPlaybackObserverDegradation() throws Exception {
        Map<String, String> src = new LinkedHashMap<>();
        src.put("com.apple.android.music.playback.player.AudioCodec",
                "package com.apple.android.music.playback.player;\n"
              + "public final class AudioCodec { public static final String AUDIO_CODEC_ALAC = \"alac\"; }");
        src.put("com.google.android.exoplayer2.Format",
                "package com.google.android.exoplayer2;\n"
              + "public class Format { public String sampleMimeType, codecs; public int sampleRate, bitrate; }");
        src.put("com.apple.android.music.playback.player.ExoMediaPlayer",
                "package com.apple.android.music.playback.player; import com.google.android.exoplayer2.Format;\n"
              + "public class ExoMediaPlayer {\n"
              + "  public long playbackQueueId = 77L; public boolean playWhenReady = true; public int playbackState = 3;\n"
              + "  public void onAudioInputFormatChanged(Format f) {}\n"
              + "  public void onPlayerStateChanged(boolean r, int s) {}\n"
              + "}");
        ChildFirstLoader loader = new ChildFirstLoader(compileInMemory(src), HostCompatibilityChecks.class.getClassLoader());
        Class<?> runner = loader.loadClass(ObserverDegradeRunner.class.getName());
        checks += (int) runner.getDeclaredMethod("run", ClassLoader.class).invoke(null, loader);
    }

    public static final class ObserverDegradeRunner {
        public static int run(ClassLoader loader) throws Throwable {
            FakeHookRuntime rt = new FakeHookRuntime(loader);
            AtomicReference<PlaybackObserver.FormatSnapshot> got = new AtomicReference<>();
            PlaybackObserver obs = new PlaybackObserver(rt.contextProxy(), "test", (p, qid, st, r, fmt, reset) -> {
                if (fmt != null) got.set(fmt);
            });
            obs.install();
            Class<?> playerCls = loader.loadClass("com.apple.android.music.playback.player.ExoMediaPlayer");
            Class<?> fmtCls = loader.loadClass("com.google.android.exoplayer2.Format");
            Object player = playerCls.getConstructor().newInstance();
            Object fmt = fmtCls.getConstructor().newInstance();
            fmtCls.getField("sampleMimeType").set(fmt, "audio/alac");
            fmtCls.getField("codecs").set(fmt, "alac");
            fmtCls.getField("sampleRate").setInt(fmt, 96000);
            fmtCls.getField("bitrate").setInt(fmt, 0);
            Method fmtMethod = playerCls.getDeclaredMethod("onAudioInputFormatChanged", fmtCls);
            rt.dispatchAfterObservation(fmtMethod, player, new Object[]{fmt});
            PlaybackObserver.FormatSnapshot snap = got.get();
            if (snap == null || snap.sampleRate != 96000 || snap.bitDepth != 0) {
                throw new AssertionError("PlaybackObserver failed on 1-arg format without bitDepth");
            }
            obs.close();
            return 2;
        }
    }

    // -------------------------------------------------------------------------
    // 6. StreamSelection graceful degradation
    // -------------------------------------------------------------------------
    private static Map<String, String> baseStreamSelectionStubs(boolean includeDelegateImpl, boolean startMsExo) {
        Map<String, String> src = new LinkedHashMap<>();
        src.put("android.util.Pair",
                "package android.util; public class Pair<F, S> { public final F first; public final S second; public Pair(F f, S s) { first=f; second=s; } }");
        src.put("com.apple.android.music.playback.model.AudioQuality",
                "package com.apple.android.music.playback.model;\n"
              + "public enum AudioQuality { HIGH_EFFICIENCY(0), HIGH_QUALITY(1), LOSSLESS(2), HIGH_RES_LOSSLESS(3);\n"
              + "  private final int v; AudioQuality(int v) { this.v=v; } public int getValue() { return v; } }");
        src.put("com.apple.android.music.playback.model.DolbyAtmosState",
                "package com.apple.android.music.playback.model; public enum DolbyAtmosState { OFF, ALWAYS_ON }");
        src.put("com.google.android.exoplayer2.audio.AudioCapabilities",
                "package com.google.android.exoplayer2.audio; public class AudioCapabilities {}");
        src.put("com.apple.android.music.util.AudioDeviceCapabilities",
                "package com.apple.android.music.util; import com.google.android.exoplayer2.audio.AudioCapabilities;\n"
              + "public final class AudioDeviceCapabilities { public static boolean isDolbyAtmosAvailable() { return true; } public static boolean isDolbyAtmosAvailable(AudioCapabilities c) { return true; } }");
        src.put("com.apple.android.music.playback.model.PlayerMediaItem",
                "package com.apple.android.music.playback.model;\n"
              + "public class PlayerMediaItem { public int getType() { return 1; } public int getDownloadMediaAssetType() { return 0; }\n"
              + "  public String getSubscriptionStoreId() { return \"42\"; } public String getPlaybackStoreId() { return \"42\"; }\n"
              + "  public String getTitle() { return \"T\"; } public String getArtistName() { return \"A\"; } }");
        src.put("com.apple.android.music.playback.model.PlayerQueueItem",
                "package com.apple.android.music.playback.model;\n"
              + "public class PlayerQueueItem { public PlayerMediaItem getItem() { return new PlayerMediaItem(); } public long getPlaybackQueueId() { return 11L; } }");
        src.put("com.apple.android.music.playback.queue.PlaybackQueueManager",
                "package com.apple.android.music.playback.queue; public class PlaybackQueueManager {}");
        src.put("com.apple.android.music.playback.queue.PlaybackQueueItemProvider",
                "package com.apple.android.music.playback.queue; public class PlaybackQueueItemProvider {}");
        src.put("com.apple.android.music.playback.player.BaseMediaPlayerContext",
                "package com.apple.android.music.playback.player; import com.apple.android.music.playback.model.*;\n"
              + "public class BaseMediaPlayerContext {\n"
              + "  public boolean isConnectedToWifi() { return true; } public boolean canMakeNetworkRequestWithCurrentConditions() { return true; }\n"
              + "  public boolean isEnhancedAudioEnabled() { return true; } public AudioQuality getAudioQualitySetting() { return AudioQuality.LOSSLESS; }\n"
              + "  public DolbyAtmosState getDolbyAtmosState() { return DolbyAtmosState.OFF; } public boolean isLosslessEnabled() { return true; }\n"
              + "  public boolean shouldStreamHlsAlways() { return false; } public int getHlsVariant(boolean b) { return 2; } public int getPreferredVariant(boolean b) { return 2; }\n"
              + "}");
        // Omit PlayerHlsDataSourceFactory, Format.bitDepth, onTimelineChanged, onPlaybackQueueChanged, prepare(QueueProvider)
        src.put("com.google.android.exoplayer2.Format",
                "package com.google.android.exoplayer2;\n"
              + "public class Format { public final String sampleMimeType, codecs; public final int sampleRate, bitrate, channelCount;\n"
              + "  public Format(String m, String c, int r, int b, int ch) { sampleMimeType=m; codecs=c; sampleRate=r; bitrate=b; channelCount=ch; } }");
        src.put("com.google.android.exoplayer2.Timeline", "package com.google.android.exoplayer2; public class Timeline {}");
        src.put("com.google.android.exoplayer2.RendererCapabilities",
                "package com.google.android.exoplayer2; public interface RendererCapabilities { int getTrackType(); int supportsFormat(Format f); }");
        src.put("com.google.android.exoplayer2.Renderer",
                "package com.google.android.exoplayer2; public class Renderer implements RendererCapabilities { public int getTrackType() { return 1; } public int getState() { return 0; } public int supportsFormat(Format f) { return 4; } }");
        src.put("com.google.android.exoplayer2.ExoPlaybackException",
                "package com.google.android.exoplayer2; import java.io.IOException;\n"
              + "public class ExoPlaybackException extends Exception { public final int code; private ExoPlaybackException(Throwable c, int code) { super(c); this.code = code; }\n"
              + "  public static ExoPlaybackException createForSource(IOException e, int code) { return new ExoPlaybackException(e, code); } }");
        src.put("com.google.android.exoplayer2.source.TrackGroup",
                "package com.google.android.exoplayer2.source; import com.google.android.exoplayer2.Format;\n"
              + "public class TrackGroup { public final Format[] fs; public final int length; public TrackGroup(Format[] fs) { this.fs=fs; this.length=fs.length; } public Format getFormat(int i) { return fs[i]; } }");
        src.put("com.google.android.exoplayer2.source.TrackGroupArray",
                "package com.google.android.exoplayer2.source; public class TrackGroupArray { public final TrackGroup[] gs; public final int length; public TrackGroupArray(TrackGroup[] gs) { this.gs=gs; this.length=gs.length; } public TrackGroup get(int i) { return gs[i]; } }");
        src.put("com.google.android.exoplayer2.source.MediaSource",
                "package com.google.android.exoplayer2.source; public interface MediaSource { class MediaPeriodId { public Object periodUid = 11L; public long windowSequenceNumber = 1L; } }");
        src.put("com.google.android.exoplayer2.trackselection.TrackSelection",
                "package com.google.android.exoplayer2.trackselection; import com.google.android.exoplayer2.Format; import com.google.android.exoplayer2.source.TrackGroup;\n"
              + "public class TrackSelection { public static class Definition { public final TrackGroup group; public final int[] tracks; public Definition(TrackGroup g, int[] t) { group=g; tracks=t; } }\n"
              + "  private final Format f; public TrackSelection(Format f) { this.f=f; }\n"
              + "  public int length() { return 1; } public Format getFormat(int i) { return f; } }");
        src.put("com.google.android.exoplayer2.trackselection.MappingTrackSelector",
                "package com.google.android.exoplayer2.trackselection; import com.google.android.exoplayer2.*; import com.google.android.exoplayer2.source.*;\n"
              + "public class MappingTrackSelector { public static class MappedTrackInfo { private final TrackGroupArray tga; public MappedTrackInfo(TrackGroupArray g) { tga=g; }\n"
              + "  public int getRendererType(int r) { return 1; } public TrackGroupArray getTrackGroups(int r) { return tga; } }\n"
              + "  public Object selectTracks(RendererCapabilities[] c, TrackGroupArray g, MediaSource.MediaPeriodId p, Timeline t) { return null; } }");
        src.put("com.google.android.exoplayer2.trackselection.DefaultTrackSelector",
                "package com.google.android.exoplayer2.trackselection; import android.util.Pair; import com.google.android.exoplayer2.Format; import com.google.android.exoplayer2.source.MediaSource;\n"
              + "public class DefaultTrackSelector extends MappingTrackSelector {\n"
              + "  public static class Parameters { public boolean exceedAudioConstraintsIfNecessary = false; public boolean getRendererDisabled(int r) { return false; } }\n"
              + "  public static class AudioTrackScore { public boolean isWithinConstraints = true; public AudioTrackScore(Format f, Parameters p, int s) {} }\n"
              + "  public Parameters getParameters() { return new Parameters(); }\n"
              + "  public TrackSelection.Definition[] selectAllTracks(MappedTrackInfo m, int[][][] s, int[] f, Parameters p, MediaSource.MediaPeriodId id) { return new TrackSelection.Definition[0]; }\n"
              + "  public Pair<Object[], TrackSelection[]> selectTracks(MappedTrackInfo m, int[][][] s, int[] f, MediaSource.MediaPeriodId id) { return null; }\n"
              + "}");
        src.put("com.apple.android.music.playback.player.PlayerTrackSelector",
                "package com.apple.android.music.playback.player; import com.apple.android.music.playback.model.PlayerMediaItem;\n"
              + "import com.google.android.exoplayer2.*; import com.google.android.exoplayer2.audio.AudioCapabilities;\n"
              + "import com.google.android.exoplayer2.source.*; import com.google.android.exoplayer2.trackselection.DefaultTrackSelector; import java.util.*;\n"
              + "public class PlayerTrackSelector extends DefaultTrackSelector {\n"
              + "  public BaseMediaPlayerContext playerContext = new BaseMediaPlayerContext(); public Map<Long, Format> targetedTrackFormat = new HashMap<>();\n"
              + "  public Object player; public AudioCapabilities audioCapabilities = new AudioCapabilities(); public Renderer[] renderers = new Renderer[0];\n"
              + "  public static boolean isAac(Format f) { return \"audio/mp4a-latm\".equals(f.sampleMimeType); }\n"
              + "  public static boolean isAlac(Format f) { return \"audio/alac\".equals(f.sampleMimeType); }\n"
              + "  public boolean isDolbyAtmosStream(Format f) { return \"audio/eac3-joc\".equals(f.sampleMimeType); }\n"
              + "  public PlayerMediaItem getCurrentItem(MediaSource.MediaPeriodId id) { return new PlayerMediaItem(); }\n"
              + "  public long parseLong(String s) { return Long.parseLong(s); }\n"
              + "  public int findRenderer(RendererCapabilities[] c, TrackGroup g, int[] f, boolean b) { return 0; }\n"
              + "}");
        src.put("com.google.android.exoplayer2.ExoPlayer",
                "package com.google.android.exoplayer2; import com.google.android.exoplayer2.source.MediaSource;\n"
              + "public class ExoPlayer { public MediaSource lastSource; public boolean lastReset; public long lastStartMs = -1L; public boolean prepared;\n"
              + (startMsExo
                    ? "  public void setMediaSource(MediaSource src, long startMs) { lastSource = src; lastStartMs = startMs; }\n"
                    : "  public void setMediaSource(MediaSource src, boolean resetPos) { lastSource = src; lastReset = resetPos; }\n")
              + "  public void prepare() { prepared = true; } }");
        src.put("com.apple.android.music.playback.player.datasource.PlayerDataSourceFactory",
                "package com.apple.android.music.playback.player.datasource; public class PlayerDataSourceFactory {}");
        src.put("com.apple.android.music.playback.player.mediasource.PlaybackAssetRequestManager",
                "package com.apple.android.music.playback.player.mediasource; public class PlaybackAssetRequestManager {}");
        src.put("com.apple.android.music.playback.player.PlayerMediaItemPositionProvider",
                "package com.apple.android.music.playback.player; public interface PlayerMediaItemPositionProvider {}");
        src.put("com.apple.android.music.playback.player.PlaybackEventControl",
                "package com.apple.android.music.playback.player; public class PlaybackEventControl {}");
        src.put("com.apple.android.music.playback.player.MediaPlayer",
                "package com.apple.android.music.playback.player; public interface MediaPlayer { interface ListenerDelegate {} }");
        src.put("com.apple.android.music.playback.player.mediasource.MediaSourcePrepareListener",
                "package com.apple.android.music.playback.player.mediasource; public interface MediaSourcePrepareListener {}");
        src.put("com.google.android.exoplayer2.drm.appledrm.DrmManager",
                "package com.google.android.exoplayer2.drm.appledrm; public class DrmManager {}");
        src.put("com.apple.android.music.playback.player.ExoMediaPlayer",
                "package com.apple.android.music.playback.player; import android.os.Handler;\n"
              + "import com.apple.android.music.playback.model.PlayerQueueItem; import com.apple.android.music.playback.player.datasource.PlayerDataSourceFactory;\n"
              + "import com.apple.android.music.playback.player.mediasource.*; import com.apple.android.music.playback.queue.*;\n"
              + "import com.google.android.exoplayer2.*; import com.google.android.exoplayer2.drm.appledrm.DrmManager;\n"
              + "public class ExoMediaPlayer implements MediaSourcePrepareListener {\n"
              + (includeDelegateImpl ? "  public static class ListenerDelegateImpl implements MediaPlayer.ListenerDelegate { public ListenerDelegateImpl(ExoMediaPlayer a) {} }\n" : "")
              + "  public long playbackQueueId = 11L; public int playbackWindowCount = 1, playbackState = 3;\n"
              + "  public boolean playWhenReady = true, currentWindowDynamic = false;\n"
              + "  public PlayerQueueItem currentQueueItem = new PlayerQueueItem();\n"
              + "  public ExoPlayer player = new ExoPlayer(); public Object mediaSource = new Object();\n"
              + "  public Handler eventHandler = new Handler(android.os.Looper.getMainLooper());\n"
              + "  public PlayerTrackSelector trackSelector = new PlayerTrackSelector();\n"
              + "  public PlaybackQueueManager playbackQueueManager = new PlaybackQueueManager();\n"
              + "  public PlayerDataSourceFactory dataSourceFactory = new PlayerDataSourceFactory();\n"
              + "  public PlaybackAssetRequestManager assetRequestManager = new PlaybackAssetRequestManager();\n"
              + "  public PlaybackEventControl playbackEventControl = new PlaybackEventControl();\n"
              + "  public DrmManager drmManager = new DrmManager();\n"
              + "  public static int convertPlayerState(int s, boolean r) { return s; }\n"
              + "  public long getCurrentPosition() { return 1000L; } public long getDuration() { return 10000L; }\n"
              + "  public void onAudioInputFormatChanged(Format f) {}\n"
              + "  public void onPositionDiscontinuity(int reason) {}\n"
              + "  public void onPlayerStateChanged(boolean r, int s) {}\n"
              + "  public void onPlayerError(ExoPlaybackException e) {}\n"
              + "  public void stop() {} public void release() {}\n"
              + "}");
        return src;
    }

    private static void driveSelectionToReady(FakeHookRuntime rt, ClassLoader loader, Object emp) throws Throwable {
        Class<?> empCls = loader.loadClass("com.apple.android.music.playback.player.ExoMediaPlayer");
        Class<?> fmtCls = loader.loadClass("com.google.android.exoplayer2.Format");
        Class<?> periodCls = loader.loadClass("com.google.android.exoplayer2.source.MediaSource$MediaPeriodId");
        Class<?> mtiCls = loader.loadClass("com.google.android.exoplayer2.trackselection.MappingTrackSelector$MappedTrackInfo");
        Class<?> capsCls = loader.loadClass("com.google.android.exoplayer2.RendererCapabilities");
        Class<?> tgaCls = loader.loadClass("com.google.android.exoplayer2.source.TrackGroupArray");
        Class<?> tgCls = loader.loadClass("com.google.android.exoplayer2.source.TrackGroup");
        Class<?> tlCls = loader.loadClass("com.google.android.exoplayer2.Timeline");

        Object selector = empCls.getField("trackSelector").get(emp);
        selector.getClass().getField("player").set(selector, emp);
        Object renderer = loader.loadClass("com.google.android.exoplayer2.Renderer").getConstructor().newInstance();
        Object capsArr = java.lang.reflect.Array.newInstance(capsCls, 1);
        java.lang.reflect.Array.set(capsArr, 0, renderer);
        Object fHires = fmtCls.getConstructor(String.class, String.class, int.class, int.class, int.class)
                .newInstance("audio/alac", "alac", 192000, 0, 2);
        Object fLossless = fmtCls.getConstructor(String.class, String.class, int.class, int.class, int.class)
                .newInstance("audio/alac", "alac", 48000, 0, 2);
        Object fArr = java.lang.reflect.Array.newInstance(fmtCls, 2);
        java.lang.reflect.Array.set(fArr, 0, fHires);
        java.lang.reflect.Array.set(fArr, 1, fLossless);
        Object tg = tgCls.getConstructor(fArr.getClass()).newInstance(fArr);
        Object tgArr = java.lang.reflect.Array.newInstance(tgCls, 1);
        java.lang.reflect.Array.set(tgArr, 0, tg);
        Object tga = tgaCls.getConstructor(tgArr.getClass()).newInstance(tgArr);
        Object period = periodCls.getConstructor().newInstance();
        Object tl = tlCls.getConstructor().newInstance();
        Object mti = mtiCls.getConstructor(tgaCls).newInstance(tga);

        Method fmtObs = empCls.getDeclaredMethod("onAudioInputFormatChanged", fmtCls);
        rt.dispatchAfterObservation(fmtObs, emp, new Object[]{fHires});

        Method selBefore = loader.loadClass("com.google.android.exoplayer2.trackselection.MappingTrackSelector")
                .getDeclaredMethod("selectTracks", capsArr.getClass(), tgaCls, periodCls, tlCls);
        var interceptor = (dev.amenhancer.plugin.api.PluginInterceptor) rt.matching(selBefore).get(0).handler;
        TestPluginHooks.invoke(interceptor, selBefore, selector, new Object[]{capsArr, tga, period, tl}, () -> {
            int[][][] support = new int[][][]{ { { 4, 4 } } };
            Method selAll = loader.loadClass("com.google.android.exoplayer2.trackselection.DefaultTrackSelector")
                    .getDeclaredMethod("selectAllTracks", mtiCls, int[][][].class, int[].class,
                            loader.loadClass("com.google.android.exoplayer2.trackselection.DefaultTrackSelector$Parameters"), periodCls);
            Class<?> defCls = loader.loadClass("com.google.android.exoplayer2.trackselection.TrackSelection$Definition");
            Object initialDefs = java.lang.reflect.Array.newInstance(defCls, 1);
            Object defRes = rt.dispatchAfterHook(selAll, selector, new Object[]{mti, support, new int[]{0},
                    selector.getClass().getMethod("getParameters").invoke(selector), period}, initialDefs);
            Object chosenFmt = fHires;
            if (defRes != null && java.lang.reflect.Array.getLength(defRes) > 0) {
                Object def0 = java.lang.reflect.Array.get(defRes, 0);
                if (def0 != null) {
                    Object defGroup = def0.getClass().getField("group").get(def0);
                    int[] defTracks = (int[]) def0.getClass().getField("tracks").get(def0);
                    chosenFmt = tgCls.getMethod("getFormat", int.class).invoke(defGroup, defTracks[0]);
                }
            }
            Class<?> tsCls = loader.loadClass("com.google.android.exoplayer2.trackselection.TrackSelection");
            Object tsArr = java.lang.reflect.Array.newInstance(tsCls, 1);
            java.lang.reflect.Array.set(tsArr, 0, tsCls.getConstructor(fmtCls).newInstance(chosenFmt));
            Object pair = loader.loadClass("android.util.Pair")
                    .getConstructor(Object.class, Object.class)
                    .newInstance(new Object[1], tsArr);
            Method defSel = loader.loadClass("com.google.android.exoplayer2.trackselection.DefaultTrackSelector")
                    .getDeclaredMethod("selectTracks", mtiCls, int[][][].class, int[].class, periodCls);
            rt.dispatchAfterHook(defSel, selector, new Object[]{mti, support, new int[]{0}, period}, pair);
            return null;
        });
    }

    private static void testStreamSelectionDegradation() throws Exception {
        Map<String, String> src = baseStreamSelectionStubs(true, false);
        src.put("com.apple.android.music.playback.player.mediasource.PlaybackQueueMediaSource",
                "package com.apple.android.music.playback.player.mediasource;\n"
              + "import com.apple.android.music.playback.player.*; import com.apple.android.music.playback.player.datasource.PlayerDataSourceFactory;\n"
              + "import com.apple.android.music.playback.queue.PlaybackQueueManager; import com.google.android.exoplayer2.drm.appledrm.DrmManager;\n"
              + "import com.google.android.exoplayer2.source.MediaSource;\n"
              + "public class PlaybackQueueMediaSource implements MediaSource {\n"
              + "  public PlaybackQueueMediaSource(PlaybackQueueManager qm, PlayerDataSourceFactory dsf, PlaybackAssetRequestManager arm,\n"
              + "      PlayerMediaItemPositionProvider pp, int state, PlaybackEventControl ec, MediaPlayer.ListenerDelegate ld, MediaSourcePrepareListener pl, DrmManager dm) {}\n"
              + "}");

        ChildFirstLoader loader = new ChildFirstLoader(compileInMemory(src), HostCompatibilityChecks.class.getClassLoader());
        Class<?> runner = loader.loadClass(StreamDegradeRunner.class.getName());
        checks += (int) runner.getDeclaredMethod("run", ClassLoader.class).invoke(null, loader);
    }

    public static final class StreamDegradeRunner {
        public static int run(ClassLoader loader) throws Throwable {
            FakeHookRuntime rt = new FakeHookRuntime(loader);
            Settings settings = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withRoute(Settings.Scene.WIFI, new Settings.Route(Settings.TIERS, 2));
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> settings);
            ss.start();

            Class<?> empCls = loader.loadClass("com.apple.android.music.playback.player.ExoMediaPlayer");
            Object emp = empCls.getConstructor().newInstance();
            driveSelectionToReady(rt, loader, emp);

            PlaybackSession.Snapshot snap = ss.snapshot();
            if (!snap.switchable || !snap.availableModes.contains(Mode.LOSSLESS)) {
                throw new AssertionError("Degraded StreamSelection failed to discover tracks");
            }
            PlaybackSession.SwitchResult sw = ss.selectMode(snap.sessionId, Mode.LOSSLESS);
            Object exo = empCls.getField("player").get(emp);
            if (sw.status != PlaybackSession.SwitchResult.Status.APPLIED
                    || !exo.getClass().getField("prepared").getBoolean(exo)
                    || exo.getClass().getField("lastSource").get(exo) == null) {
                throw new AssertionError("setMediaSource+prepare reload fallback did not run");
            }
            ss.close();
            return 3;
        }
    }

    // -------------------------------------------------------------------------
    // 6b. Dynamic PlaybackQueueMediaSource.<init> capture & field synthesis
    // -------------------------------------------------------------------------
    private static void testDynamicPlaybackQueueMediaSourceReload() throws Exception {
        // Case A: Reordered constructor with extra settings and 1631's trailing snapshot provider
        Map<String, String> src1 = baseStreamSelectionStubs(true, false);
        src1.put("com.apple.android.music.playback.player.error.NetworkSnapshotProvider",
                "package com.apple.android.music.playback.player.error; public interface NetworkSnapshotProvider {}");
        src1.put("com.apple.android.music.playback.player.mediasource.PlaybackExtraConfig",
                "package com.apple.android.music.playback.player.mediasource; public class PlaybackExtraConfig {}");
        src1.put("com.apple.android.music.playback.player.mediasource.PlaybackQueueMediaSource",
                "package com.apple.android.music.playback.player.mediasource;\n"
              + "import com.apple.android.music.playback.player.*; import com.apple.android.music.playback.player.datasource.PlayerDataSourceFactory;\n"
              + "import com.apple.android.music.playback.queue.PlaybackQueueManager; import com.google.android.exoplayer2.drm.appledrm.DrmManager;\n"
              + "import com.google.android.exoplayer2.source.MediaSource;\n"
              + "public class PlaybackQueueMediaSource implements MediaSource {\n"
              + "  public final PlaybackExtraConfig extraConfig; public final boolean extraFlag;\n"
              + "  public final PlayerMediaItemPositionProvider positionProvider; public final int playbackState;\n"
              + "  public final MediaPlayer.ListenerDelegate listenerDelegate;\n"
              + "  public final com.apple.android.music.playback.player.error.NetworkSnapshotProvider snapshotProvider;\n"
              + "  public PlaybackQueueMediaSource(PlaybackExtraConfig cfg, boolean flag, DrmManager dm,\n"
              + "      PlaybackQueueManager qm, PlaybackEventControl ec, PlayerMediaItemPositionProvider pp,\n"
              + "      MediaPlayer.ListenerDelegate ld, PlayerDataSourceFactory dsf,\n"
              + "      MediaSourcePrepareListener pl, int playbackState, PlaybackAssetRequestManager arm,\n"
              + "      com.apple.android.music.playback.player.error.NetworkSnapshotProvider snapshot) {\n"
              + "    this.snapshotProvider = snapshot;\n"
              + "    this.extraConfig = cfg; this.extraFlag = flag; this.positionProvider = pp;\n"
              + "    this.playbackState = playbackState; this.listenerDelegate = ld;\n"
              + "  }\n"
              + "}");
        ChildFirstLoader loader1 = new ChildFirstLoader(compileInMemory(src1), HostCompatibilityChecks.class.getClassLoader());
        Class<?> runner1 = loader1.loadClass(DynamicObservedReloadRunner.class.getName());
        checks += (int) runner1.getDeclaredMethod("run", ClassLoader.class).invoke(null, loader1);

        // Case B: Unobserved mid-playback 10-arg ctor + absent ListenerDelegateImpl + setMediaSource(src, long)
        Map<String, String> src2 = baseStreamSelectionStubs(false, true);
        src2.put("com.apple.android.music.playback.player.mediasource.PlaybackExtraConfig",
                "package com.apple.android.music.playback.player.mediasource; public class PlaybackExtraConfig {}");
        src2.put("com.apple.android.music.playback.player.mediasource.PlaybackQueueMediaSource",
                "package com.apple.android.music.playback.player.mediasource;\n"
              + "import com.apple.android.music.playback.player.*; import com.apple.android.music.playback.player.datasource.PlayerDataSourceFactory;\n"
              + "import com.apple.android.music.playback.queue.PlaybackQueueManager;\n"
              + "import com.google.android.exoplayer2.source.MediaSource;\n"
              + "public class PlaybackQueueMediaSource implements MediaSource {\n"
              + "  public final PlaybackExtraConfig extraConfig; public final boolean extraFlag;\n"
              + "  public final PlayerMediaItemPositionProvider positionProvider; public final int playbackState;\n"
              + "  public final MediaPlayer.ListenerDelegate listenerDelegate;\n"
              + "  public PlaybackQueueMediaSource(PlaybackQueueManager qm, PlayerDataSourceFactory dsf,\n"
              + "      PlaybackExtraConfig cfg, boolean flag, PlaybackAssetRequestManager arm,\n"
              + "      PlayerMediaItemPositionProvider pp, MediaPlayer.ListenerDelegate ld,\n"
              + "      int playbackState, PlaybackEventControl ec, MediaSourcePrepareListener pl) {\n"
              + "    this.extraConfig = cfg; this.extraFlag = flag; this.positionProvider = pp;\n"
              + "    this.listenerDelegate = ld; this.playbackState = playbackState;\n"
              + "  }\n"
              + "}");
        ChildFirstLoader loader2 = new ChildFirstLoader(compileInMemory(src2), HostCompatibilityChecks.class.getClassLoader());
        Class<?> runner2 = loader2.loadClass(DynamicUnobservedReloadRunner.class.getName());
        checks += (int) runner2.getDeclaredMethod("run", ClassLoader.class).invoke(null, loader2);
    }

    public static final class DynamicObservedReloadRunner {
        public static int run(ClassLoader loader) throws Throwable {
            FakeHookRuntime rt = new FakeHookRuntime(loader);
            Settings settings = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withRoute(Settings.Scene.WIFI, new Settings.Route(Settings.TIERS, 2));
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> settings);
            ss.start();

            Class<?> empCls = loader.loadClass("com.apple.android.music.playback.player.ExoMediaPlayer");
            Class<?> pqmsCls = loader.loadClass("com.apple.android.music.playback.player.mediasource.PlaybackQueueMediaSource");
            Class<?> cfgCls = loader.loadClass("com.apple.android.music.playback.player.mediasource.PlaybackExtraConfig");
            Class<?> posProvCls = loader.loadClass("com.apple.android.music.playback.player.PlayerMediaItemPositionProvider");
            Class<?> delImplCls = loader.loadClass("com.apple.android.music.playback.player.ExoMediaPlayer$ListenerDelegateImpl");

            Object emp = empCls.getConstructor().newInstance();
            Object origCfg = cfgCls.getConstructor().newInstance();
            Object origPosProv = Proxy.newProxyInstance(loader, new Class<?>[]{posProvCls}, (p, m, a) -> null);
            Object oldDelegate = delImplCls.getConstructor(empCls).newInstance(emp);
            Constructor<?> pqmsCtor = pqmsCls.getDeclaredConstructors()[0];
            Class<?> snapshotType = loader.loadClass("com.apple.android.music.playback.player.error.NetworkSnapshotProvider");
            Object snapshot = Proxy.newProxyInstance(loader, new Class<?>[]{snapshotType}, (p, m, a) -> null);
            Object[] origArgs = new Object[]{
                    origCfg, Boolean.TRUE, empCls.getField("drmManager").get(emp),
                    empCls.getField("playbackQueueManager").get(emp), empCls.getField("playbackEventControl").get(emp),
                    origPosProv, oldDelegate, empCls.getField("dataSourceFactory").get(emp),
                    emp, Integer.valueOf(1), empCls.getField("assetRequestManager").get(emp), snapshot
            };
            Object oldSource = pqmsCtor.newInstance(origArgs);
            empCls.getField("mediaSource").set(emp, oldSource);
            rt.dispatchAfterObservation(pqmsCtor, oldSource, origArgs);

            driveSelectionToReady(rt, loader, emp);
            PlaybackSession.Snapshot snap = ss.snapshot();
            if (!snap.switchable || !snap.availableModes.contains(Mode.LOSSLESS)) {
                throw new AssertionError("Observed dynamic PlaybackQueueMediaSource host should be switchable");
            }
            PlaybackSession.SwitchResult sw = ss.selectMode(snap.sessionId, Mode.LOSSLESS);
            Object replacement = empCls.getField("mediaSource").get(emp);
            Object exo = empCls.getField("player").get(emp);
            if (sw.status != PlaybackSession.SwitchResult.Status.APPLIED
                    || replacement == null || replacement == oldSource
                    || pqmsCls.getField("positionProvider").get(replacement) != null
                    || pqmsCls.getField("extraConfig").get(replacement) != origCfg
                    || !pqmsCls.getField("extraFlag").getBoolean(replacement)
                    || pqmsCls.getField("playbackState").getInt(replacement) != 3
                    || pqmsCls.getField("listenerDelegate").get(replacement) == null
                    || pqmsCls.getField("listenerDelegate").get(replacement) == oldDelegate
                    || !exo.getClass().getField("prepared").getBoolean(exo)
                    || exo.getClass().getField("lastSource").get(exo) != replacement) {
                throw new AssertionError("Observed PlaybackQueueMediaSource reload failed");
            }
            if (pqmsCls.getField("snapshotProvider").get(replacement) != snapshot) {
                throw new AssertionError("Lost 1631 network snapshot provider on quality switch");
            }
            ss.close();
            return 7;
        }
    }

    public static final class DynamicUnobservedReloadRunner {
        public static int run(ClassLoader loader) throws Throwable {
            FakeHookRuntime rt = new FakeHookRuntime(loader);
            Settings settings = Settings.defaults()
                    .withSwitch(Settings.Feature.QUALITY, true)
                    .withRoute(Settings.Scene.WIFI, new Settings.Route(Settings.TIERS, 2));
            StreamSelection ss = new StreamSelection(rt.contextProxy(), () -> settings);
            ss.start();

            Class<?> empCls = loader.loadClass("com.apple.android.music.playback.player.ExoMediaPlayer");
            Class<?> pqmsCls = loader.loadClass("com.apple.android.music.playback.player.mediasource.PlaybackQueueMediaSource");
            Class<?> cfgCls = loader.loadClass("com.apple.android.music.playback.player.mediasource.PlaybackExtraConfig");
            Class<?> posProvCls = loader.loadClass("com.apple.android.music.playback.player.PlayerMediaItemPositionProvider");
            Class<?> delCls = loader.loadClass("com.apple.android.music.playback.player.MediaPlayer$ListenerDelegate");

            Object emp = empCls.getConstructor().newInstance();
            Object origCfg = cfgCls.getConstructor().newInstance();
            Object origPosProv = Proxy.newProxyInstance(loader, new Class<?>[]{posProvCls}, (p, m, a) -> null);
            Object oldDelegate = Proxy.newProxyInstance(loader, new Class<?>[]{delCls}, (p, m, a) -> null);
            Constructor<?> pqmsCtor = pqmsCls.getDeclaredConstructors()[0];
            Object oldSource = pqmsCtor.newInstance(
                    empCls.getField("playbackQueueManager").get(emp), empCls.getField("dataSourceFactory").get(emp),
                    origCfg, Boolean.TRUE, empCls.getField("assetRequestManager").get(emp),
                    origPosProv, oldDelegate, Integer.valueOf(2),
                    empCls.getField("playbackEventControl").get(emp), emp);
            empCls.getField("mediaSource").set(emp, oldSource);

            driveSelectionToReady(rt, loader, emp);
            PlaybackSession.Snapshot snap = ss.snapshot();
            if (!snap.switchable || !snap.availableModes.contains(Mode.LOSSLESS)) {
                throw new AssertionError("Unobserved dynamic PlaybackQueueMediaSource host should be switchable");
            }
            PlaybackSession.SwitchResult sw = ss.selectMode(snap.sessionId, Mode.LOSSLESS);
            Object replacement = empCls.getField("mediaSource").get(emp);
            Object exo = empCls.getField("player").get(emp);
            if (sw.status != PlaybackSession.SwitchResult.Status.APPLIED
                    || replacement == null || replacement == oldSource
                    || pqmsCls.getField("positionProvider").get(replacement) != null
                    || pqmsCls.getField("extraConfig").get(replacement) != origCfg
                    || !pqmsCls.getField("extraFlag").getBoolean(replacement)
                    || pqmsCls.getField("playbackState").getInt(replacement) != 3
                    || pqmsCls.getField("listenerDelegate").get(replacement) != oldDelegate
                    || !exo.getClass().getField("prepared").getBoolean(exo)
                    || exo.getClass().getField("lastStartMs").getLong(exo) != 1000L
                    || exo.getClass().getField("lastSource").get(exo) != replacement) {
                throw new AssertionError("Unobserved 10-arg PlaybackQueueMediaSource field synthesis failed");
            }
            ss.close();
            return 6;
        }
    }

    // -------------------------------------------------------------------------
    // 7. QualityTakeover independent graceful skip
    // -------------------------------------------------------------------------
    private static void testQualityTakeoverDegradation() throws Exception {
        Map<String, String> src = new LinkedHashMap<>();
        src.put("android.content.res.Resources", "package android.content.res; public class Resources {}");
        src.put("android.content.Context", "package android.content; public class Context {}");
        src.put("android.app.Application",
                "package android.app; import android.content.res.Resources;\n"
              + "public class Application extends android.content.Context {\n"
              + "  public Resources getResources() { return new Resources(); }\n"
              + "}");
        ChildFirstLoader loader = new ChildFirstLoader(compileInMemory(src), HostCompatibilityChecks.class.getClassLoader());
        Class<?> runner = loader.loadClass(TakeoverDegradeRunner.class.getName());
        checks += (int) runner.getDeclaredMethod("run", ClassLoader.class).invoke(null, loader);
    }

    public static final class TakeoverDegradeRunner {
        public static int run(ClassLoader loader) {
            FakeHookRuntime rt = new FakeHookRuntime(loader);
            HostResolver emptyResolver = new HostResolver(loader, List.of(), null, 0L);
            QualityTakeover takeover = new QualityTakeover(rt.contextProxy(), emptyResolver, Settings::defaults);
            takeover.install(); // Must not throw even when both DownloadPolicy & NativeQualityPage are absent
            takeover.close();
            if (rt.logged.size() < 2) {
                throw new AssertionError("Expected 2 logged skips, got " + rt.logged.size());
            }
            return 1;
        }
    }

    // -------------------------------------------------------------------------
    // Shared local harness helpers
    // -------------------------------------------------------------------------
    public static final class HookEntry {
        public final Executable target;
        public final boolean exclusive;
        public final Object handler;
        HookEntry(Executable target, boolean exclusive, Object handler) {
            this.target = target; this.exclusive = exclusive; this.handler = handler;
        }
    }

    public static final class FakeHookRuntime {
        public final ClassLoader loader;
        public final List<HookEntry> hooks = new ArrayList<>();
        public final List<Throwable> logged = new ArrayList<>();

        public FakeHookRuntime(ClassLoader loader) { this.loader = loader; }

        public dev.amenhancer.plugin.api.PluginContext contextProxy() {
            dev.amenhancer.plugin.api.PluginHooks reg = new TestPluginHooks() {
                @Override public dev.amenhancer.plugin.api.PluginRegistration observe(
                        Executable t, dev.amenhancer.plugin.api.PluginObserver obs) {
                    HookEntry e = new HookEntry(t, false, obs);
                    hooks.add(e);
                    return () -> hooks.remove(e);
                }
                @Override public dev.amenhancer.plugin.api.PluginRegistration hook(
                        Executable t, boolean ex, dev.amenhancer.plugin.api.PluginHook h) {
                    HookEntry e = new HookEntry(t, ex, h);
                    hooks.add(e);
                    return () -> hooks.remove(e);
                }
                @Override public dev.amenhancer.plugin.api.PluginRegistration intercept(
                        Executable t, boolean ex, dev.amenhancer.plugin.api.PluginInterceptor interceptor) {
                    HookEntry e = new HookEntry(t, ex, interceptor);
                    hooks.add(e);
                    return () -> hooks.remove(e);
                }
            };
            return (dev.amenhancer.plugin.api.PluginContext) Proxy.newProxyInstance(
                    loader, new Class<?>[]{dev.amenhancer.plugin.api.PluginContext.class}, (p, m, a) -> {
                        switch (m.getName()) {
                            case "getHostClassLoader": return loader;
                            case "getHooks": return reg;
                            case "getApplication": return loader.loadClass("android.app.Application").getConstructor().newInstance();
                            case "getHostPackageName": return "com.apple.android.music";
                            case "log":
                                logged.add(a != null && a.length >= 2 && a[1] instanceof Throwable ? (Throwable) a[1] : null);
                                return null;
                            default: return null;
                        }
                    });
        }

        public Object invokeHooked(Executable t, Object recv, Object[] args, ThrowingSupplier body) throws Throwable {
            List<HookEntry> list = matching(t);
            Object res = body.get();
            dev.amenhancer.plugin.api.PluginCall call = new dev.amenhancer.plugin.api.PluginCall(t, recv, args, res, null);
            for (HookEntry e : list) ((dev.amenhancer.plugin.api.PluginHook) e.handler).after(call);
            return call.getResult();
        }

        public void dispatchBefore(Executable t, Object recv, Object[] args) throws Throwable {
            dev.amenhancer.plugin.api.PluginCall call = new dev.amenhancer.plugin.api.PluginCall(t, recv, args, null, null);
            for (HookEntry e : matching(t)) {
                if (e.handler instanceof dev.amenhancer.plugin.api.PluginHook) {
                    ((dev.amenhancer.plugin.api.PluginHook) e.handler).before(call);
                } else {
                    ((dev.amenhancer.plugin.api.PluginObserver) e.handler).before(
                            new dev.amenhancer.plugin.api.PluginObservation(t, recv, args, null, null));
                }
            }
        }

        public Object dispatchAfterHook(Executable t, Object recv, Object[] args, Object res) throws Throwable {
            dev.amenhancer.plugin.api.PluginCall call = new dev.amenhancer.plugin.api.PluginCall(t, recv, args, res, null);
            for (HookEntry e : matching(t)) ((dev.amenhancer.plugin.api.PluginHook) e.handler).after(call);
            return call.getResult();
        }

        public void dispatchAfterObservation(Executable t, Object recv, Object[] args) throws Throwable {
            dev.amenhancer.plugin.api.PluginObservation obs = new dev.amenhancer.plugin.api.PluginObservation(t, recv, args, null, null);
            for (HookEntry e : matching(t)) ((dev.amenhancer.plugin.api.PluginObserver) e.handler).after(obs);
        }

        private List<HookEntry> matching(Executable t) {
            List<HookEntry> out = new ArrayList<>();
            for (HookEntry e : hooks) if (e.target.equals(t)) out.add(e);
            return out;
        }
    }

    @FunctionalInterface public interface ThrowingSupplier { Object get() throws Throwable; }

    private static Map<String, byte[]> compileInMemory(Map<String, String> sources) throws Exception {
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        Map<String, byte[]> out = new HashMap<>();
        List<JavaFileObject> units = new ArrayList<>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            units.add(new SimpleJavaFileObject(URI.create("string:///" + e.getKey().replace('.', '/') + ".java"),
                    JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return e.getValue(); }
            });
        }
        try (StandardJavaFileManager std = jc.getStandardFileManager(null, null, null);
             JavaFileManager fm = new ForwardingJavaFileManager<>(std) {
                 @Override public JavaFileObject getJavaFileForOutput(
                         Location loc, String clsName, JavaFileObject.Kind kind, FileObject sibling) {
                     return new SimpleJavaFileObject(URI.create("mem:///" + clsName.replace('.', '/') + ".class"), kind) {
                         @Override public OutputStream openOutputStream() {
                             return new ByteArrayOutputStream() {
                                 @Override public void close() throws IOException { out.put(clsName, toByteArray()); }
                             };
                         }
                     };
                 }
             }) {
            if (!Boolean.TRUE.equals(jc.getTask(null, fm, null, List.of("--release", "21"), null, units).call())) {
                throw new AssertionError("In-memory compilation failed");
            }
        }
        return out;
    }

    private static final class ChildFirstLoader extends ClassLoader {
        private final Map<String, byte[]> gen;
        private final Map<String, Class<?>> loaded = new HashMap<>();

        ChildFirstLoader(Map<String, byte[]> gen, ClassLoader parent) {
            super(parent);
            this.gen = gen;
        }

        @Override protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> existing = loaded.get(name);
            if (existing != null) { if (resolve) resolveClass(existing); return existing; }
            byte[] g = gen.get(name);
            if (g != null) {
                Class<?> c = defineClass(name, g, 0, g.length);
                loaded.put(name, c);
                if (resolve) resolveClass(c);
                return c;
            }
            if (name.startsWith("com.excent.audioenhancer.") || name.startsWith("dev.amenhancer.plugin.api.")) {
                try (var in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                    if (in != null) {
                        byte[] b = in.readAllBytes();
                        Class<?> c = defineClass(name, b, 0, b.length);
                        loaded.put(name, c);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
            return super.loadClass(name, resolve);
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteTree(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
