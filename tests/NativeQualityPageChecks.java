package com.excent.audioenhancer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.tools.*;

/**
 * Self-contained verification suite for 1st-level ({@code SettingsViewModel}) and
 * 2nd-level ({@code AudioQualitySettingsViewModel}) native audio quality settings takeover.
 */
public final class NativeQualityPageChecks {
    private static int checks;

    private static void check(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError("FAILED: " + name);
        }
        checks++;
    }

    public static void main(String[] args) throws Exception {
        Map<String, byte[]> hostBytes = compileInMemory(buildHostSources());
        ChildFirstLoader loader = new ChildFirstLoader(hostBytes, NativeQualityPageChecks.class.getClassLoader());
        Class<?> runner = loader.loadClass(SuiteRunner.class.getName());
        Method run = runner.getDeclaredMethod("run", ClassLoader.class);
        int passed = (int) run.invoke(null, loader);
        checks += passed;
        System.out.println(checks + " native-quality-takeover checks passed");
    }

    public static final class SuiteRunner {
        private static final String MODEL = "com.apple.android.music.settings2.model.";
        private int count;

        private void ok(boolean condition, String msg) {
            if (!condition) throw new AssertionError("FAILED: " + msg);
            count++;
        }

        public static int run(ClassLoader loader) throws Throwable {
            SuiteRunner r = new SuiteRunner();
            r.testTopAndSecondLevelTakeover(loader);
            return r.count;
        }

        @SuppressWarnings("unchecked")
        private void testTopAndSecondLevelTakeover(ClassLoader loader) throws Throwable {
            FakeRuntime rt = new FakeRuntime(loader);
            AtomicBoolean active = new AtomicBoolean(true);
            NativeQualityPage page = new NativeQualityPage(rt.contextProxy(), active::get);
            page.install();

            ok(rt.activeCount() == 3, "installs 3 hooks (audio category + downloads category + 2nd-level): " + rt.activeCount());
            ok(rt.allNonExclusive(), "all native settings hooks are non-exclusive");
            ok(rt.hasHookOn("SettingsViewModel", "getAudioCategory"), "hooks SettingsViewModel.getAudioCategory");
            ok(rt.hasHookOn("SettingsViewModel", "getDownloadsCategory"), "hooks SettingsViewModel.getDownloadsCategory");
            ok(!rt.hasHookOn("SettingsViewModel", "getPreferenceItems"), "never hooks SettingsViewModel.getPreferenceItems");
            ok(rt.hasHookOn("AudioQualitySettingsViewModel", "getPreferenceItems"), "hooks public AudioQualitySettingsViewModel.getPreferenceItems");

            Class<?> actionCls = loader.loadClass("oi.a");
            Class<?> toggleCls = loader.loadClass(MODEL + "b$b$e");
            Class<?> linkCls = loader.loadClass(MODEL + "b$b$b");
            Class<?> catCls = loader.loadClass(MODEL + "b$a");

            Object action = Proxy.newProxyInstance(loader, new Class<?>[]{actionCls}, (p, m, a) -> null);

            // 1. Active 1st-level takeover disables spatial toggles & audio quality link only
            Object topVm = loader.loadClass(MODEL + "SettingsViewModel").getDeclaredConstructor().newInstance();
            Method audioCatMethod = topVm.getClass().getDeclaredMethod(
                    "getAudioCategory", actionCls, actionCls, actionCls, String.class, boolean.class, boolean.class);
            audioCatMethod.setAccessible(true);
            Method dlCatMethod = topVm.getClass().getDeclaredMethod(
                    "getDownloadsCategory", actionCls, actionCls, actionCls, String.class,
                    boolean.class, boolean.class, boolean.class, boolean.class);
            dlCatMethod.setAccessible(true);
            Object audioCat = rt.dispatch(audioCatMethod, topVm,
                    new Object[]{action, action, action, "", true, true},
                    () -> audioCatMethod.invoke(topVm, action, action, action, "", true, true));
            Object dlCat = rt.dispatch(dlCatMethod, topVm,
                    new Object[]{action, action, action, "", true, false, false, false},
                    () -> dlCatMethod.invoke(topVm, action, action, action, "", true, false, false, false));

            List<?> audioRows = (List<?>) catCls.getField("c").get(audioCat);
            Object qualityRow = audioRows.get(0);
            Object atmosRow = audioRows.get(1);
            Object crossFadeRow = audioRows.get(2);
            ok("音频质量".equals(linkCls.getField("b").get(qualityRow)), "audio quality title kept");
            ok("请在「音质增强」插件中调整此设置".equals(linkCls.getField("c").get(qualityRow)), "audio quality shows takeover notice");
            ok(!linkCls.getField("d").getBoolean(qualityRow), "audio quality row disabled");
            ok(linkCls.getField("j").get(qualityRow) == null, "audio quality onClick cleared");
            ok("无损".equals(linkCls.getField("e").get(qualityRow)), "audio quality trailing value preserved");
            ok(linkCls.getField("g").getBoolean(qualityRow)
                    && linkCls.getField("h").getBoolean(qualityRow)
                    && !linkCls.getField("i").getBoolean(qualityRow), "link mask bits preserved");

            ok("空间音频".equals(toggleCls.getField("c").get(atmosRow)), "atmos toggle title kept");
            ok("请在「音质增强」插件中调整此设置".equals(toggleCls.getField("d").get(atmosRow)), "atmos toggle shows takeover notice");
            ok(!toggleCls.getField("e").getBoolean(atmosRow), "atmos toggle disabled");
            ok(toggleCls.getField("b").getBoolean(atmosRow), "atmos checked state preserved");
            ok(toggleCls.getField("f").get(atmosRow) != null, "atmos onChanged kept non-null");

            ok("交叉渐强".equals(toggleCls.getField("c").get(crossFadeRow)), "unrelated row untouched");
            ok(toggleCls.getField("e").getBoolean(crossFadeRow), "unrelated row stays enabled");

            List<?> dlRows = (List<?>) catCls.getField("c").get(dlCat);
            Object dlAtmosRow = dlRows.get(0);
            ok("下载空间音频".equals(toggleCls.getField("c").get(dlAtmosRow)), "download atmos title kept");
            ok("请在「音质增强」插件中调整此设置".equals(toggleCls.getField("d").get(dlAtmosRow)), "download atmos shows takeover notice");
            ok(!toggleCls.getField("e").getBoolean(dlAtmosRow), "download atmos toggle disabled");

            int[] probes = {0};
            NativeQualityPage failing = new NativeQualityPage(rt.contextProxy(), active::get, () -> {
                probes[0]++;
                throw new IllegalStateException("probe unavailable");
            });
            Object unrelated = catCls.getConstructors()[0].newInstance("下载", List.of(crossFadeRow), null, 0);
            ok(failing.transformTopLevelCategory(unrelated, true) == null && probes[0] == 0,
                    "no Dolby probe without the matching download toggle");
            Object originalAudio = audioCatMethod.invoke(topVm, action, action, action, "", true, true);
            Object partialAudio = failing.transformTopLevelCategory(originalAudio, false);
            List<?> partialRows = (List<?>) catCls.getField("c").get(partialAudio);
            ok(probes[0] == 1 && !linkCls.getField("d").getBoolean(partialRows.get(0)),
                    "failed visible-row check does not prevent Audio Quality takeover");
            ok(toggleCls.getField("e").getBoolean(partialRows.get(1))
                            && "自动".equals(toggleCls.getField("d").get(partialRows.get(1))),
                    "failed probe leaves the original spatial toggle intact");
            failing.close();

            // Apple Music 1631 Sound Check is a separate state-backed row, not a literal toggle.
            // It must not abort takeover even when mixed into the same category as supported rows.
            Object soundCheck = loader.loadClass(MODEL + "b$b$i")
                    .getConstructor(Object.class, String.class, String.class, Object.class, int.class)
                    .newInstance(new Object(), "音量平衡", "音量平衡描述", null, 24);
            List<?> mixedResult = (List<?>) catCls.getField("c").get(page.transformTopLevelCategory(
                    catCls.getConstructors()[0].newInstance("音频", List.of(soundCheck,
                            ((List<?>) catCls.getField("c").get(originalAudio)).get(1),
                            ((List<?>) catCls.getField("c").get(originalAudio)).get(0)), null, 0), false));
            ok(mixedResult.get(0) == soundCheck, "1st-level unknown state-backed row preserved by identity");
            ok(!toggleCls.getField("e").getBoolean(mixedResult.get(1))
                    && !linkCls.getField("d").getBoolean(mixedResult.get(2)),
                    "1st-level known rows are still disabled in a mixed category");

            // 2. Active 2nd-level takeover (Lossless ON: 1 toggle + 3 links)
            Object subVm = loader.loadClass(MODEL + "AudioQualitySettingsViewModel").getDeclaredConstructor().newInstance();
            Method subMethod = subVm.getClass().getDeclaredMethod("getPreferenceItems", actionCls, actionCls, actionCls);

            subVm.getClass().getField("lossless").setBoolean(subVm, true);
            List<Object> subResultOn = (List<Object>) rt.dispatch(subMethod, subVm,
                    new Object[]{action, action, action},
                    () -> subMethod.invoke(subVm, action, action, action));
            ok(subResultOn.size() == 1, "2nd-level returns 1 category");
            Object subCatOn = subResultOn.get(0);
            ok("请在「音质增强」插件中调整此设置".equals(catCls.getField("d").get(subCatOn)),
                    "2nd-level category footer shows takeover notice");
            List<?> subRowsOn = (List<?>) catCls.getField("c").get(subCatOn);
            ok(subRowsOn.size() == 4, "2nd-level Lossless-ON has 4 disabled rows");

            Object mixedSecond = catCls.getConstructors()[0].newInstance("音频质量",
                    Arrays.asList(soundCheck, null, subRowsOn.get(0), subRowsOn.get(1)), null, 0);
            Object mixedSecondResult = page.transformAudioQualityItems(List.of(mixedSecond)).get(0);
            List<?> mixedSecondRows = (List<?>) catCls.getField("c").get(mixedSecondResult);
            ok(mixedSecondRows.get(0) == soundCheck && mixedSecondRows.get(1) == null,
                    "2nd-level unknown and null rows preserved in order");
            ok(mixedSecondRows.get(2) != subRowsOn.get(0) && mixedSecondRows.get(3) != subRowsOn.get(1)
                            && NativeQualityPage.NOTICE.equals(catCls.getField("d").get(mixedSecondResult)),
                    "2nd-level known rows still transformed with takeover notice");

            Object losslessToggle = subRowsOn.get(0);
            ok("无损音频".equals(toggleCls.getField("c").get(losslessToggle)), "lossless toggle title preserved");
            ok("保留原始音频文件中的所有细节".equals(toggleCls.getField("d").get(losslessToggle)),
                    "2nd-level lossless toggle keeps original description");
            ok(!toggleCls.getField("e").getBoolean(losslessToggle), "lossless toggle greyed out / disabled");
            ok(toggleCls.getField("b").getBoolean(losslessToggle), "lossless checked state preserved");

            String[] expectedTitles = {"蜂窝网络流播放", "Wi-Fi 流播放", "下载"};
            String[] expectedSummaries = {"高效", "高解析度无损", "无损"};
            for (int i = 0; i < 3; i++) {
                Object row = subRowsOn.get(i + 1);
                ok(expectedTitles[i].equals(linkCls.getField("b").get(row)), "2nd-level row title " + i);
                ok(expectedSummaries[i].equals(linkCls.getField("c").get(row)), "2nd-level original quality summary preserved " + i);
                ok(!linkCls.getField("d").getBoolean(row), "2nd-level row disabled " + i);
                ok(linkCls.getField("j").get(row) == null, "2nd-level row click cleared " + i);
            }

            // 3. Active 2nd-level takeover (Lossless OFF: 1 toggle + 1 link)
            subVm.getClass().getField("lossless").setBoolean(subVm, false);
            List<Object> subResultOff = (List<Object>) rt.dispatch(subMethod, subVm,
                    new Object[]{action, action, action},
                    () -> subMethod.invoke(subVm, action, action, action));
            Object subCatOff = subResultOff.get(0);
            ok("请在「音质增强」插件中调整此设置".equals(catCls.getField("d").get(subCatOff)),
                    "2nd-level Lossless-OFF footer shows takeover notice");
            List<?> subRowsOff = (List<?>) catCls.getField("c").get(subCatOff);
            ok(subRowsOff.size() == 2, "2nd-level Lossless-OFF has 2 disabled rows");
            ok(!toggleCls.getField("e").getBoolean(subRowsOff.get(0)), "Lossless-OFF toggle disabled");
            ok(!linkCls.getField("d").getBoolean(subRowsOff.get(1)), "Lossless-OFF cellular row disabled");
            ok(linkCls.getField("j").get(subRowsOff.get(1)) == null, "Lossless-OFF cellular click cleared");

            // 4. Empty list while loading passes through cleanly
            subVm.getClass().getField("loading").setBoolean(subVm, true);
            List<Object> emptySub = (List<Object>) rt.dispatch(subMethod, subVm,
                    new Object[]{action, action, action},
                    () -> subMethod.invoke(subVm, action, action, action));
            ok(emptySub.isEmpty(), "empty loading list passes through unchanged");
            subVm.getClass().getField("loading").setBoolean(subVm, false);

            // 5. Inactive takeover restores both 1st-level and 2nd-level natively
            active.set(false);
            Object nativeAudioCat = rt.dispatch(audioCatMethod, topVm,
                    new Object[]{action, action, action, "", true, true},
                    () -> audioCatMethod.invoke(topVm, action, action, action, "", true, true));
            Object nativeDlCat = rt.dispatch(dlCatMethod, topVm,
                    new Object[]{action, action, action, "", true, false, false, false},
                    () -> dlCatMethod.invoke(topVm, action, action, action, "", true, false, false, false));
            List<?> nativeAudioRows = (List<?>) catCls.getField("c").get(nativeAudioCat);
            ok(linkCls.getField("d").getBoolean(nativeAudioRows.get(0)), "native 1st-level quality re-enabled");
            ok(linkCls.getField("j").get(nativeAudioRows.get(0)) != null, "native 1st-level click restored");
            ok(toggleCls.getField("e").getBoolean(nativeAudioRows.get(1)), "native 1st-level atmos re-enabled");
            List<?> nativeDlRows = (List<?>) catCls.getField("c").get(nativeDlCat);
            ok(toggleCls.getField("e").getBoolean(nativeDlRows.get(0)), "native 1st-level download atmos re-enabled");

            subVm.getClass().getField("lossless").setBoolean(subVm, true);
            List<Object> subNative = (List<Object>) rt.dispatch(subMethod, subVm,
                    new Object[]{action, action, action},
                    () -> subMethod.invoke(subVm, action, action, action));
            Object subNativeCat = subNative.get(0);
            ok(catCls.getField("d").get(subNativeCat) == null, "native 2nd-level footer cleared");
            List<?> subNativeRows = (List<?>) catCls.getField("c").get(subNativeCat);
            ok(toggleCls.getField("e").getBoolean(subNativeRows.get(0)), "native 2nd-level toggle enabled");
            ok(linkCls.getField("d").getBoolean(subNativeRows.get(1)), "native 2nd-level cellular enabled");
            ok(linkCls.getField("j").get(subNativeRows.get(1)) != null, "native 2nd-level cellular clickable");

            page.close();
            ok(rt.activeCount() == 0, "close releases all hooks");
            ok(rt.loggedErrors.isEmpty(), "no unexpected errors logged: " + rt.loggedErrors);
        }

        private static final class FakeRuntime {
            final ClassLoader loader;
            final List<RegEntry> entries = new ArrayList<>();
            final List<Throwable> loggedErrors = new ArrayList<>();

            FakeRuntime(ClassLoader loader) {
                this.loader = loader;
            }

            static final class RegEntry {
                final Executable target;
                final boolean exclusive;
                final dev.amenhancer.plugin.api.PluginHook hook;

                RegEntry(Executable target, boolean exclusive, dev.amenhancer.plugin.api.PluginHook hook) {
                    this.target = target;
                    this.exclusive = exclusive;
                    this.hook = hook;
                }
            }

            int activeCount() { return entries.size(); }

            boolean allNonExclusive() {
                for (RegEntry e : entries) if (e.exclusive) return false;
                return true;
            }

            boolean hasHookOn(String ownerSimpleName, String methodName) {
                for (RegEntry e : entries) {
                    if (e.target.getDeclaringClass().getSimpleName().equals(ownerSimpleName)
                            && e.target.getName().equals(methodName)) {
                        return true;
                    }
                }
                return false;
            }

            dev.amenhancer.plugin.api.PluginContext contextProxy() {
                dev.amenhancer.plugin.api.PluginHooks hooks = new TestPluginHooks() {
                    @Override
                    public dev.amenhancer.plugin.api.PluginRegistration observe(
                            Executable target, dev.amenhancer.plugin.api.PluginObserver observer) {
                        throw new UnsupportedOperationException("not expected");
                    }

                    @Override
                    public dev.amenhancer.plugin.api.PluginRegistration hook(
                            Executable target, boolean exclusive, dev.amenhancer.plugin.api.PluginHook hook) {
                        RegEntry e = new RegEntry(target, exclusive, hook);
                        entries.add(e);
                        return () -> entries.remove(e);
                    }
                };
                return (dev.amenhancer.plugin.api.PluginContext) Proxy.newProxyInstance(
                        loader,
                        new Class<?>[]{dev.amenhancer.plugin.api.PluginContext.class},
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "getHostClassLoader": return loader;
                                case "getHooks": return hooks;
                                case "getApplication": return loader.loadClass("android.app.Application").getDeclaredConstructor().newInstance();
                                case "getHostPackageName": return "com.apple.android.music";
                                case "log":
                                    if (args != null && args.length >= 2 && args[1] instanceof Throwable) {
                                        loggedErrors.add((Throwable) args[1]);
                                    }
                                    return null;
                                default: return null;
                            }
                        });
            }

            @FunctionalInterface
            interface Body {
                Object run() throws Throwable;
            }

            Object dispatch(Executable target, Object receiver, Object[] args, Body body) throws Throwable {
                List<RegEntry> matched = new ArrayList<>();
                for (RegEntry e : new ArrayList<>(entries)) {
                    if (e.target.equals(target)) matched.add(e);
                }
                Object result = body.run();
                dev.amenhancer.plugin.api.PluginCall call =
                        new dev.amenhancer.plugin.api.PluginCall(target, receiver, args, result, null);
                for (int i = matched.size() - 1; i >= 0; i--) {
                    matched.get(i).hook.after(call);
                }
                if (call.getThrowable() != null) throw call.getThrowable();
                return call.getResult();
            }
        }
    }

    private static final class ChildFirstLoader extends ClassLoader {
        private final Map<String, byte[]> generated;
        private final Map<String, Class<?>> loaded = new HashMap<>();

        ChildFirstLoader(Map<String, byte[]> generated, ClassLoader parent) {
            super(parent);
            this.generated = generated;
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> existing = loaded.get(name);
            if (existing != null) {
                if (resolve) resolveClass(existing);
                return existing;
            }
            byte[] gen = generated.get(name);
            if (gen != null) {
                Class<?> c = defineClass(name, gen, 0, gen.length);
                loaded.put(name, c);
                if (resolve) resolveClass(c);
                return c;
            }
            if (name.startsWith("com.excent.audioenhancer.")
                    || name.startsWith("dev.amenhancer.plugin.api.")) {
                String path = name.replace('.', '/') + ".class";
                try (var in = getParent().getResourceAsStream(path)) {
                    if (in != null) {
                        byte[] bytes = in.readAllBytes();
                        Class<?> c = defineClass(name, bytes, 0, bytes.length);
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

    private static Map<String, byte[]> compileInMemory(Map<String, String> sources) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("JDK compiler unavailable");
        Map<String, byte[]> out = new HashMap<>();
        StandardJavaFileManager std = compiler.getStandardFileManager(null, null, null);
        JavaFileManager fm = new ForwardingJavaFileManager<StandardJavaFileManager>(std) {
            @Override
            public JavaFileObject getJavaFileForOutput(Location loc, String className, JavaFileObject.Kind kind, FileObject sibling) {
                return new SimpleJavaFileObject(URI.create("mem:///" + className.replace('.', '/') + kind.extension), kind) {
                    @Override public OutputStream openOutputStream() {
                        return new ByteArrayOutputStream() {
                            @Override public void close() throws IOException {
                                super.close();
                                out.put(className, toByteArray());
                            }
                        };
                    }
                };
            }
        };
        List<JavaFileObject> units = new ArrayList<>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            units.add(new SimpleJavaFileObject(
                    URI.create("mem:///" + e.getKey().replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return e.getValue(); }
            });
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        Boolean ok = compiler.getTask(null, fm, diagnostics, List.of("--release", "17"), null, units).call();
        if (!Boolean.TRUE.equals(ok)) {
            StringBuilder sb = new StringBuilder("In-memory fake host compile failed:\n");
            for (Diagnostic<?> d : diagnostics.getDiagnostics()) sb.append(d).append('\n');
            throw new IllegalStateException(sb.toString());
        }
        Map<String, byte[]> patched = new HashMap<>(out.size());
        for (Map.Entry<String, byte[]> entry : out.entrySet()) {
            String renamedKey = rewriteClassName(entry.getKey());
            patched.put(renamedKey, rewriteClassBytes(entry.getValue()));
        }
        return patched;
    }

    private static String rewriteClassName(String name) {
        return name.replace(".b_b_b", ".b$b$b")
                .replace(".b_b_e", ".b$b$e")
                .replace(".b_a", ".b$a");
    }

    private static byte[] rewriteClassBytes(byte[] raw) {
        byte[] copy = raw.clone();
        replaceAsciiInPlace(copy, "model/b_b_b", "model/b$b$b");
        replaceAsciiInPlace(copy, "model/b_b_e", "model/b$b$e");
        replaceAsciiInPlace(copy, "model/b_a", "model/b$a");
        return copy;
    }

    private static void replaceAsciiInPlace(byte[] bytes, String from, String to) {
        byte[] src = from.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] dst = to.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (src.length != dst.length) throw new IllegalStateException("Length mismatch");
        for (int i = 0; i <= bytes.length - src.length; i++) {
            boolean match = true;
            for (int j = 0; j < src.length; j++) {
                if (bytes[i + j] != src[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                System.arraycopy(dst, 0, bytes, i, dst.length);
            }
        }
    }

    private static Map<String, String> buildHostSources() {
        Map<String, String> s = new LinkedHashMap<>();
        s.put("android.content.res.Resources",
                "package android.content.res;\n"
              + "public class Resources {\n"
              + "  public int getIdentifier(String name, String type, String pkg) {\n"
              + "    if (\"settings_dolby_atmos_preference_title\".equals(name)) return 1;\n"
              + "    if (\"setting_dolby_atmos_download_title\".equals(name)) return 2;\n"
              + "    if (\"settings_audio_quality_preference_title\".equals(name)) return 3;\n"
              + "    return 0;\n"
              + "  }\n"
              + "  public String getString(int id) {\n"
              + "    switch (id) {\n"
              + "      case 1: return \"空间音频\";\n"
              + "      case 2: return \"下载空间音频\";\n"
              + "      case 3: return \"音频质量\";\n"
              + "      default: return \"\";\n"
              + "    }\n"
              + "  }\n"
              + "}");
        s.put("android.content.Context", "package android.content; public class Context {}");
        s.put("android.app.Application",
                "package android.app;\n"
              + "import android.content.res.Resources;\n"
              + "public class Application extends android.content.Context {\n"
              + "  private final Resources res = new Resources();\n"
              + "  public Resources getResources() { return res; }\n"
              + "}");
        s.put("oi.a", "package oi; public interface a { Object invoke(); }");
        s.put("oi.l", "package oi; public interface l { Object invoke(Object arg); }");
        s.put("Sa.M", "package Sa; public final class M {}");
        s.put("com.apple.android.music.settings2.model.b",
                "package com.apple.android.music.settings2.model;\n"
              + "public abstract class b {}");
        s.put("com.apple.android.music.settings2.model.b_a",
                "package com.apple.android.music.settings2.model;\n"
              + "import java.util.*;\n"
              + "public final class b_a extends b {\n"
              + "  public final String a; public final List c; public final CharSequence d;\n"
              + "  public b_a(String title, List items, CharSequence footer, int mask) {\n"
              + "    title = (mask & 1) != 0 ? \"\" : title;\n"
              + "    footer = (mask & 8) != 0 ? null : footer;\n"
              + "    if (title == null) throw new NullPointerException(\"title\");\n"
              + "    this.a = title; this.c = items; this.d = footer;\n"
              + "  }\n"
              + "}");
        s.put("com.apple.android.music.settings2.model.b_b_b",
                "package com.apple.android.music.settings2.model;\n"
              + "import Sa.M;\n"
              + "public final class b_b_b extends b {\n"
              + "  public final String b, c, e; public final boolean d, g, h, i; public final M f; public final oi.a j;\n"
              + "  public b_b_b(String title, String summary, boolean enabled, String val, M artwork, oi.a onClick, int mask) {\n"
              + "    summary = (mask & 4) != 0 ? null : summary;\n"
              + "    enabled = (mask & 8) != 0 ? true : enabled;\n"
              + "    val = (mask & 16) != 0 ? null : val;\n"
              + "    artwork = (mask & 32) != 0 ? null : artwork;\n"
              + "    boolean g = (mask & 64) == 0, h = (mask & 128) == 0, i = (mask & 256) == 0;\n"
              + "    onClick = (mask & 512) != 0 ? null : onClick;\n"
              + "    if (title == null) throw new NullPointerException(\"title\");\n"
              + "    this.b = title; this.c = summary; this.d = enabled; this.e = val;\n"
              + "    this.f = artwork; this.g = g; this.h = h; this.i = i; this.j = onClick;\n"
              + "  }\n"
              + "}");
        s.put("com.apple.android.music.settings2.model.b_b_e",
                "package com.apple.android.music.settings2.model;\n"
              + "import oi.l;\n"
              + "public final class b_b_e extends b {\n"
              + "  public final boolean b, e; public final String c, d; public final l f;\n"
              + "  public b_b_e(boolean checked, String title, String summary, boolean enabled, l onValueChanged) {\n"
              + "    if (title == null || onValueChanged == null) throw new NullPointerException(\"toggle\");\n"
              + "    this.b = checked; this.c = title; this.d = summary; this.e = enabled; this.f = onValueChanged;\n"
              + "  }\n"
              + "}");
        s.put("com.apple.android.music.settings2.model.b$b$i",
                "package com.apple.android.music.settings2.model;\n"
              + "public final class b$b$i extends b {\n"
              + "  public final Object b; public final String c, d; public final Object e;\n"
              + "  public b$b$i(Object state, String title, String summary, Object callback, int mask) {\n"
              + "    this.b = state; this.c = title; this.d = summary; this.e = callback;\n"
              + "  }\n"
              + "}");
        s.put("com.apple.android.music.settings2.model.SettingsViewModel",
                "package com.apple.android.music.settings2.model;\n"
              + "import java.util.*; import oi.a; import oi.l;\n"
              + "public final class SettingsViewModel {\n"
              + "  private b_a getAudioCategory(a onQuality, a onCrossFade, a onEq, String cfSummary, boolean spatialAvail, boolean spatialEnabled) {\n"
              + "    l noopToggle = v -> null;\n"
              + "    int brSharedPlaylist = 256;\n"
              + "    List audio = List.of(\n"
              + "      new b_b_b(\"音频质量\", \"无损\", true, \"无损\", null, onQuality, brSharedPlaylist),\n"
              + "      new b_b_e(spatialEnabled, \"空间音频\", \"自动\", true, noopToggle),\n"
              + "      new b_b_e(false, \"交叉渐强\", \"关\", true, noopToggle)\n"
              + "    );\n"
              + "    return new b_a(\"音频\", audio, null, 8);\n"
              + "  }\n"
              + "  private b_a getDownloadsCategory(a onDownloaded, a onLoc, a onImages, String locSummary, boolean spatialAvail, boolean dlSpatialEnabled, boolean pinsEnabled, boolean pinsRowEnabled) {\n"
              + "    l noopToggle = v -> null;\n"
              + "    List dl = List.of(\n"
              + "      new b_b_e(dlSpatialEnabled, \"下载空间音频\", null, true, noopToggle)\n"
              + "    );\n"
              + "    return new b_a(\"下载\", dl, null, 8);\n"
              + "  }\n"
              + "  public final List<b> getPreferenceItems(a onQuality, a onDownloads) {\n"
              + "    return List.of(\n"
              + "      getAudioCategory(onQuality, null, null, \"\", true, true),\n"
              + "      getDownloadsCategory(onDownloads, null, null, \"\", true, false, false, false)\n"
              + "    );\n"
              + "  }\n"
              + "}");
        s.put("com.apple.android.music.settings2.model.AudioQualitySettingsViewModel",
                "package com.apple.android.music.settings2.model;\n"
              + "import java.util.*; import oi.a; import oi.l;\n"
              + "public final class AudioQualitySettingsViewModel {\n"
              + "  public boolean lossless = true;\n"
              + "  public boolean loading = false;\n"
              + "  public final List<b> getPreferenceItems(a onCell, a onWifi, a onDl) {\n"
              + "    if (loading) return List.of();\n"
              + "    l noopToggle = v -> null;\n"
              + "    int brSharedPlaylist = 256;\n"
              + "    List rows = new ArrayList();\n"
              + "    rows.add(new b_b_e(lossless, \"无损音频\", \"保留原始音频文件中的所有细节\", true, noopToggle));\n"
              + "    rows.add(new b_b_b(\"蜂窝网络流播放\", \"高效\", true, null, null, onCell, brSharedPlaylist));\n"
              + "    if (lossless) {\n"
              + "      rows.add(new b_b_b(\"Wi-Fi 流播放\", \"高解析度无损\", true, null, null, onWifi, brSharedPlaylist));\n"
              + "      rows.add(new b_b_b(\"下载\", \"无损\", true, null, null, onDl, brSharedPlaylist));\n"
              + "    }\n"
              + "    return List.of(new b_a(null, rows, null, 59));\n"
              + "  }\n"
              + "}");
        return s;
    }
}
