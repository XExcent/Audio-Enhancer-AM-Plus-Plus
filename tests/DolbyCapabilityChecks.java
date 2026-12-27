package com.excent.audioenhancer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.*;

/**
 * Pure-JVM verification suite for unified native Dolby Atmos capability detection & feature adaptation:
 * 1. Native Dolby Atmos supported device (no-arg & with AudioCapabilities)
 * 2. Native Dolby Atmos unsupported device (hiding options, skipping takeover/selection, truthful badge)
 * 3. Output device & audio routing changes (cache invalidation, generation bump, observer callbacks)
 * 4. Historical persisted Dolby config preserved untouched on unsupported/unknown devices
 * 5. Sing runtime stereo restriction orthogonal to device native Dolby capability
 * 6. Native capability API failure / missing host class safe degradation to UNKNOWN
 * 7. NativeQualityPage & DownloadPolicy capability gating
 */
public final class DolbyCapabilityChecks {
    private static int checks;

    private static void check(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError("FAILED: " + name);
        }
        checks++;
    }

    public static void main(String[] args) throws Throwable {
        testReflectiveHostProbeSupportedUnsupportedAndErrors();
        testAudioRouteChangeCachingAndObservers();
        testHistoricalDolbyConfigPreservation();
        testPreHookCompanionCapability();
        testMenuCandidateFilteringVsTruthfulRenderedBadge();
        testSingOrthogonalityWithNativeDolbyCapability();
        testNativeQualityPageAndDownloadPolicyCapabilityGating();
        System.out.println(checks + " Dolby capability checks passed");
    }

    // -------------------------------------------------------------------------
    // 1 & 6. ReflectiveHostProbe: supported, unsupported, per-AudioCapabilities, failure, missing class
    // -------------------------------------------------------------------------
    private static void testPreHookCompanionCapability() throws Exception {
        var mgr = DolbyCapabilityManager.forTesting(new DolbyCapabilityManager.NativeProbe() {
            public DolbyCapabilityManager.Snapshot probeNoArg(long generation, long time) {
                return new DolbyCapabilityManager.Snapshot(DolbyCapabilityManager.Status.SUPPORTED, "forced", "", generation, time);
            }
            public DolbyCapabilityManager.Snapshot probeWithAudioCapabilities(Object caps, long generation, long time) {
                return new DolbyCapabilityManager.Snapshot(DolbyCapabilityManager.Status.UNSUPPORTED, "forced", "", generation, time);
            }
        });
        var wire = new HashMap<String,Object>(Map.of("se_pid", 12, "se_version", 2, "se_ready", true,
                "se_native_dolby", "UNSUPPORTED"));
        mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(wire, 12));
        check(!mgr.isHardwareDolbySupported() && !mgr.isNativeDolbySupportedForVisibleSetting(), "ignore forced available");
        check(mgr.isStreamingDolbySupported() && mgr.isSoftwareDolbySupported(), "software for streaming only");
        var snapshot = mgr.currentSnapshot();
        check(snapshot.isStreamingDolbySupported() && !snapshot.isHardwareDolbySupported(), "download hidden");
        var only = Settings.defaults().stored(Settings.Scene.DOWNLOAD).toggle(Mode.ATMOS, true);
        var policy = new DownloadPolicy(null, null, () -> only, mgr::isHardwareDolbySupported, () -> true);
        var method = DownloadPolicy.class.getDeclaredMethod("downloadOrder");
        method.setAccessible(true);
        check(method.invoke(policy).equals(only.visibleOrder(false)), "Atmos-only download requests playable stereo");
        wire.put("se_native_dolby", "SUPPORTED");
        mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(wire, 12));
        check(mgr.isHardwareDolbySupported(new Object()) && !mgr.isSoftwareDolbySupported(), "ignore forced negative overload");
        check(method.invoke(policy).equals(List.of(Mode.ATMOS)), "real hardware download retained");
        for (boolean nativeDevice : new boolean[]{false, true}) {
            wire.put("se_native_dolby", nativeDevice ? "SUPPORTED" : "UNSUPPORTED");
            for (var usbPolicy : UsbExclusiveConfig.SpatialAudioPolicy.values()) {
                mgr.updateUsb(true, usbPolicy);
                for (boolean enabled : new boolean[]{false, true}) {
                    wire.put("se_usb_spatial_enabled", enabled);
                    mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(wire, 12));
                    var caps = mgr.currentSnapshot();
                    boolean system = !enabled && nativeDevice && usbPolicy == UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK;
                    check(caps.isSoftwareDolbySupported() == enabled && caps.nativeStreaming() == system
                            && mgr.nativeStreaming(new Object()) == system, "USB streaming path matrix");
                    check(caps.isStreamingDolbySupported() == (enabled || system)
                            && caps.systemFallback() == system, "USB online visibility");
                    check(mgr.isHardwareDolbySupported() == nativeDevice
                            && method.invoke(policy).equals(nativeDevice ? List.of(Mode.ATMOS) : only.visibleOrder(false)),
                            "hardware-only download across USB policies");
                }
            }
            mgr.updateUsb(false, UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL);
            check(mgr.nativeStreaming() == nativeDevice && mgr.isSoftwareDolbySupported() != nativeDevice,
                    "headphone or Bluetooth route unchanged on disconnect");
        }
        wire.put("se_native_dolby", "UNKNOWN");
        mgr.updateSpatial(SpatialBadgeBridge.ExternalSpatialState.read(wire, 12));
        check(mgr.isHardwareDolbySupported() && !mgr.isHardwareDolbySupported(new Object()), "unknown falls back to probes");
        mgr.close();
    }

    private static void testReflectiveHostProbeSupportedUnsupportedAndErrors() throws Exception {
        Map<String, String> hostSrc = new LinkedHashMap<>();
        hostSrc.put("com.google.android.exoplayer2.audio.AudioCapabilities",
                "package com.google.android.exoplayer2.audio;\n"
                        + "public final class AudioCapabilities {\n"
                        + "    public final boolean supportsJoc;\n"
                        + "    public AudioCapabilities(boolean supportsJoc) { this.supportsJoc = supportsJoc; }\n"
                        + "}\n");
        hostSrc.put("com.apple.android.music.util.AudioDeviceCapabilities",
                "package com.apple.android.music.util;\n"
                        + "import com.google.android.exoplayer2.audio.AudioCapabilities;\n"
                        + "public final class AudioDeviceCapabilities {\n"
                        + "    public static volatile boolean noArgResult = true;\n"
                        + "    public static volatile boolean throwOnCall = false;\n"
                        + "    public static volatile int noArgCalls = 0;\n"
                        + "    public static volatile int withCapsCalls = 0;\n"
                        + "    public static boolean isDolbyAtmosAvailable() {\n"
                        + "        noArgCalls++;\n"
                        + "        if (throwOnCall) throw new IllegalStateException(\"codec list failure\");\n"
                        + "        return noArgResult;\n"
                        + "    }\n"
                        + "    public static boolean isDolbyAtmosAvailable(AudioCapabilities caps) {\n"
                        + "        withCapsCalls++;\n"
                        + "        if (throwOnCall) throw new RuntimeException(\"direct playback check error\");\n"
                        + "        return caps != null ? caps.supportsJoc : noArgResult;\n"
                        + "    }\n"
                        + "}\n");

        Map<String, byte[]> compiled = compileInMemory(hostSrc);
        ChildFirstLoader hostLoader = new ChildFirstLoader(compiled, DolbyCapabilityChecks.class.getClassLoader());
        Class<?> capCls = hostLoader.loadClass("com.apple.android.music.util.AudioDeviceCapabilities");
        Class<?> acCls = hostLoader.loadClass("com.google.android.exoplayer2.audio.AudioCapabilities");

        Object capsTrue = acCls.getConstructor(boolean.class).newInstance(true);
        Object capsFalse = acCls.getConstructor(boolean.class).newInstance(false);

        DolbyCapabilityManager mgr = new DolbyCapabilityManager(
                null,
                new DolbyCapabilityManager.ReflectiveHostProbe(hostLoader),
                false);

        // Scenario 1: Native supported
        capCls.getField("noArgResult").setBoolean(null, true);
        capCls.getField("throwOnCall").setBoolean(null, false);
        DolbyCapabilityManager.Snapshot s1 = mgr.currentSnapshot();
        check(s1.status == DolbyCapabilityManager.Status.SUPPORTED, "no-arg SUPPORTED");
        check(s1.isNativeDolbySupported() && !s1.isKnownUnsupported() && !s1.isUnknown(), "SUPPORTED flags");
        check(mgr.isNativeDolbySupported(capsTrue), "withCaps(true) -> SUPPORTED");
        check(!mgr.isNativeDolbySupported(capsFalse), "withCaps(false) -> UNSUPPORTED");

        // Caching prevents redundant reflection calls within TTL on same routeGeneration
        int callsBefore = capCls.getField("noArgCalls").getInt(null);
        check(mgr.isNativeDolbySupported(), "cached no-arg stays SUPPORTED");
        check(capCls.getField("noArgCalls").getInt(null) == callsBefore, "no redundant native call while cached");

        // Scenario 2: Native unsupported after route refresh
        capCls.getField("noArgResult").setBoolean(null, false);
        DolbyCapabilityManager.Snapshot s2 = mgr.refresh();
        check(s2.status == DolbyCapabilityManager.Status.UNSUPPORTED, "refreshed UNSUPPORTED");
        check(!s2.isNativeDolbySupported() && s2.isKnownUnsupported(), "UNSUPPORTED flags");

        // A visible native setting can be newer than a cached unsupported/unknown route.
        int beforeVisible = capCls.getField("noArgCalls").getInt(null);
        capCls.getField("noArgResult").setBoolean(null, true);
        check(!mgr.isNativeDolbySupported(), "ordinary consumers still use negative cache");
        check(mgr.isNativeDolbySupportedForVisibleSetting(), "visible setting retries stale negative");
        check(mgr.isNativeDolbySupportedForVisibleSetting(), "second visible setting shares positive");
        check(capCls.getField("noArgCalls").getInt(null) == beforeVisible + 1,
                "one fresh host decision for both visible settings");
        capCls.getField("noArgResult").setBoolean(null, false);
        mgr.refresh();
        check(!mgr.isNativeDolbySupportedForVisibleSetting(), "visible row cannot override native unsupported");

        // Scenario 6a: Native method throws exception -> UNKNOWN, never throws
        capCls.getField("throwOnCall").setBoolean(null, true);
        DolbyCapabilityManager.Snapshot sErr = mgr.refresh();
        check(sErr.status == DolbyCapabilityManager.Status.UNKNOWN, "exception maps to UNKNOWN");
        check(!sErr.isNativeDolbySupported() && sErr.isUnknown(), "UNKNOWN disables Dolby takeover safely");
        check(sErr.detail != null && sErr.detail.contains("IllegalStateException"), "diagnostic detail recorded");

        DolbyCapabilityManager.Snapshot sCapsErr = mgr.evaluateForAudioCapabilities(capsTrue);
        check(sCapsErr.status == DolbyCapabilityManager.Status.UNKNOWN, "withCaps exception maps to UNKNOWN");
        check(!mgr.isNativeDolbySupported(capsTrue), "withCaps UNKNOWN returns false");
        check(!mgr.isNativeDolbySupportedForVisibleSetting(), "repeated native failure stays fail-open");
        capCls.getField("throwOnCall").setBoolean(null, false);
        capCls.getField("noArgResult").setBoolean(null, true);
        check(mgr.isNativeDolbySupportedForVisibleSetting(), "visible setting retries stale unknown");
        mgr.close();

        // Scenario 6b: Missing AudioDeviceCapabilities class (host version change) -> UNKNOWN, never crashes
        ClassLoader emptyLoader = new ClassLoader(null) {};
        DolbyCapabilityManager missingMgr = new DolbyCapabilityManager(
                null,
                new DolbyCapabilityManager.ReflectiveHostProbe(emptyLoader),
                false);
        DolbyCapabilityManager.Snapshot sMissing = missingMgr.currentSnapshot();
        check(sMissing.status == DolbyCapabilityManager.Status.UNKNOWN, "missing class maps to UNKNOWN");
        check(!missingMgr.isNativeDolbySupported(), "missing class returns false safely");
        check(!missingMgr.isNativeDolbySupported(new Object()), "missing class withCaps returns false safely");
        missingMgr.close();
    }

    // -------------------------------------------------------------------------
    // 3. Output device & audio routing changes
    // -------------------------------------------------------------------------
    private static void testAudioRouteChangeCachingAndObservers() throws Exception {
        AtomicReference<DolbyCapabilityManager.Status> liveStatus =
                new AtomicReference<>(DolbyCapabilityManager.Status.UNSUPPORTED);
        AtomicInteger probeCalls = new AtomicInteger(0);

        DolbyCapabilityManager mgr = DolbyCapabilityManager.forTesting(new DolbyCapabilityManager.NativeProbe() {
            @Override public DolbyCapabilityManager.Snapshot probeNoArg(long gen, long nowMs) {
                probeCalls.incrementAndGet();
                return new DolbyCapabilityManager.Snapshot(liveStatus.get(), "test-probe", null, gen, nowMs);
            }

            @Override public DolbyCapabilityManager.Snapshot probeWithAudioCapabilities(Object ac, long gen, long nowMs) {
                return probeNoArg(gen, nowMs);
            }
        });

        List<DolbyCapabilityManager.Status> observed = new ArrayList<>();
        try (AutoCloseable sub = mgr.observe(snap -> observed.add(snap.status))) {
            check(observed.size() == 1 && observed.get(0) == DolbyCapabilityManager.Status.UNSUPPORTED,
                    "observer gets initial UNSUPPORTED snapshot");
            long gen1 = mgr.currentSnapshot().routeGeneration;
            int countAfterInit = probeCalls.get();

            // Calling again hits cache
            check(!mgr.isNativeDolbySupported(), "cached UNSUPPORTED");
            check(probeCalls.get() == countAfterInit, "cache avoids redundant probe calls");

            // Connect Atmos-capable route
            liveStatus.set(DolbyCapabilityManager.Status.SUPPORTED);
            mgr.onAudioRouteChanged();
            check(mgr.isNativeDolbySupported(), "route change updates capability to SUPPORTED");
            check(mgr.currentSnapshot().routeGeneration > gen1, "routeGeneration increments on route change");
            check(observed.size() == 2 && observed.get(1) == DolbyCapabilityManager.Status.SUPPORTED,
                    "observer notified on UNSUPPORTED -> SUPPORTED");

            // Route change with same status does not spam observer
            mgr.onAudioRouteChanged();
            check(observed.size() == 2, "no duplicate observer event when status unchanged");

            // Disconnect Atmos-capable route -> back to UNSUPPORTED
            liveStatus.set(DolbyCapabilityManager.Status.UNSUPPORTED);
            mgr.onAudioRouteChanged();
            check(!mgr.isNativeDolbySupported(), "route disconnect drops back to UNSUPPORTED");
            check(observed.size() == 3 && observed.get(2) == DolbyCapabilityManager.Status.UNSUPPORTED,
                    "observer notified on SUPPORTED -> UNSUPPORTED");
        }
        mgr.close();
    }

    // -------------------------------------------------------------------------
    // 4. Historical Dolby config preserved untouched when Dolby hidden/unavailable
    // -------------------------------------------------------------------------
    private static void testHistoricalDolbyConfigPreservation() throws Exception {
        // Historical user config: ATMOS active at index 0, followed by HI_RES and LOSSLESS
        Settings.Route savedRoute = new Settings.Route(
                Arrays.asList(Mode.ATMOS, Mode.HI_RES, Mode.LOSSLESS, Mode.HIGH, Mode.EFFICIENT),
                3);
        check(!savedRoute.hasOnlyAtmosEnabled(), "[ATMOS, HI_RES, LOSSLESS] is not Atmos-only");

        // When native Dolby unavailable: ATMOS is hidden from visibleOrder & active(false)
        List<Mode> hiddenOrder = savedRoute.visibleOrder(false);
        check(hiddenOrder.size() == 4 && !hiddenOrder.contains(Mode.ATMOS),
                "Mode.ATMOS hidden from visibleOrder when unsupported");
        check(savedRoute.active(false).equals(Arrays.asList(Mode.HI_RES, Mode.LOSSLESS)),
                "active(false) excludes Mode.ATMOS while preserving stereo order");

        // Reordering visible stereo tiers (move LOSSLESS to visible index 0) preserves hidden ATMOS at index 0!
        Settings.Route reordered = savedRoute.moveActiveTier(Mode.LOSSLESS, 0, false);
        check(reordered.enabledCount == 3, "enabledCount preserved after hidden-Atmos reorder");
        check(reordered.order.equals(Arrays.asList(Mode.ATMOS, Mode.LOSSLESS, Mode.HI_RES, Mode.HIGH, Mode.EFFICIENT)),
                "hidden ATMOS pinned at index 0 while stereo tiers reordered: " + reordered.order);

        // Toggling HIGH ON while ATMOS is hidden preserves ATMOS active!
        Settings.Route toggled = reordered.toggle(Mode.HIGH, true);
        check(toggled.enabledCount == 4 && toggled.active().contains(Mode.ATMOS),
                "toggling stereo tier ON preserves hidden active ATMOS");

        // Round-trip persistence keeps ATMOS intact
        Settings persisted = Settings.defaults().withRoute(Settings.Scene.WIFI, toggled);
        Settings reloaded = Settings.decode(persisted.encode());
        check(reloaded.stored(Settings.Scene.WIFI).active().contains(Mode.ATMOS),
                "persisted Settings retains hidden ATMOS after encode/decode");
        check(reloaded.stored(Settings.Scene.WIFI).visibleOrder(true).contains(Mode.ATMOS),
                "ATMOS immediately reappears when native Dolby becomes supported again");

        // Historical Atmos-only route detection
        Settings.Route atmosOnly = new Settings.Route(
                Arrays.asList(Mode.ATMOS, Mode.HI_RES, Mode.LOSSLESS, Mode.HIGH, Mode.EFFICIENT),
                1);
        check(atmosOnly.hasOnlyAtmosEnabled(), "ATMOS-only route detected");
        check(atmosOnly.active(false).isEmpty(), "ATMOS-only route has no active stereo tiers");
    }

    // -------------------------------------------------------------------------
    // 2 (Menu). Menu candidate filtering vs truthful rendered format badge
    // -------------------------------------------------------------------------
    private static void testMenuCandidateFilteringVsTruthfulRenderedBadge() {
        PlaybackSession.Item item = new PlaybackSession.Item(101L, "song-1", "Test Song", "Artist", 1, 0, false);
        PlaybackSession.FormatInfo atmosFmt = new PlaybackSession.FormatInfo(
                Mode.ATMOS, "audio/eac3-joc", "ec+3", 48000, 0, 768000, 6);
        PlaybackSession.FormatInfo losslessFmt = new PlaybackSession.FormatInfo(
                Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 1904000, 2);
        Map<Mode, PlaybackSession.FormatInfo> candMap = new EnumMap<>(Mode.class);
        candMap.put(Mode.ATMOS, atmosFmt);
        candMap.put(Mode.LOSSLESS, losslessFmt);

        PlaybackSession.Snapshot sessionSnap = new PlaybackSession.Snapshot(
                7L, 1L, item,
                Arrays.asList(Mode.ATMOS, Mode.LOSSLESS),
                candMap,
                PlaybackSession.ControlMode.NATIVE,
                false, null, null, false, false,
                atmosFmt, atmosFmt,
                true, null, "", false);

        // Supported device: Atmos candidate visible
        MenuPlaybackSnapshot whenSupported = MenuIntegration.adaptSessionSnapshot(sessionSnap, true);
        check(whenSupported.orderedCandidates.size() == 2, "Atmos + Lossless candidates shown when supported");
        check(whenSupported.renderedFormat.tier == MenuQualityTier.ATMOS, "rendered format truthful when supported");

        // Unsupported device: Atmos candidate HIDDEN, but rendered actualFormat still truthful (never spoofed!)
        MenuPlaybackSnapshot whenUnsupported = MenuIntegration.adaptSessionSnapshot(sessionSnap, false);
        check(whenUnsupported.orderedCandidates.size() == 1
                && Mode.LOSSLESS.name().equals(whenUnsupported.orderedCandidates.get(0).id),
                "Atmos candidate hidden in Quick/Fast menus when native Dolby unsupported");
        check(whenUnsupported.renderedFormat.tier == MenuQualityTier.ATMOS,
                "actual rendered format / badge remains truthful and never spoofed");
    }

    // -------------------------------------------------------------------------
    // 5. Sing start & stop orthogonality with device native Dolby capability
    // -------------------------------------------------------------------------
    private static void testSingOrthogonalityWithNativeDolbyCapability() {
        DolbyCapabilityManager dolbyMgr = DolbyCapabilityManager.forTesting(new DolbyCapabilityManager.NativeProbe() {
            @Override public DolbyCapabilityManager.Snapshot probeNoArg(long gen, long nowMs) {
                return new DolbyCapabilityManager.Snapshot(
                        DolbyCapabilityManager.Status.SUPPORTED, "test", null, gen, nowMs);
            }
            @Override public DolbyCapabilityManager.Snapshot probeWithAudioCapabilities(Object ac, long gen, long nowMs) {
                return probeNoArg(gen, nowMs);
            }
        });

        Settings.Route userAtmosRoute = new Settings.Route(
                Arrays.asList(Mode.ATMOS, Mode.LOSSLESS, Mode.HI_RES, Mode.HIGH, Mode.EFFICIENT),
                2);
        PlaybackSession session = new PlaybackSession();
        session.setConfiguration(true, true, true);
        session.setHostSwitchAvailability(true, null);

        PlaybackSession.Item item = new PlaybackSession.Item(42L, "track-42", "Song", "Artist", 1, 0, false);
        PlaybackSession.FormatInfo atmosFmt = new PlaybackSession.FormatInfo(
                Mode.ATMOS, "audio/eac3-joc", "ec+3", 48000, 0, 768000, 6);
        PlaybackSession.FormatInfo losslessFmt = new PlaybackSession.FormatInfo(
                Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 1800000, 2);
        Map<Mode, PlaybackSession.FormatInfo> fmts = new EnumMap<>(Mode.class);
        fmts.put(Mode.ATMOS, atmosFmt);
        fmts.put(Mode.LOSSLESS, losslessFmt);

        PlaybackSession.SelectionPlan initialPlan = session.planSelection(item, 42L, 1L);
        session.onSelectionCompleted(initialPlan, item, 42L, 1L,
                Arrays.asList(Mode.ATMOS, Mode.LOSSLESS), fmts,
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.ATMOS, atmosFmt, "Atmos");
        session.onAudioInputFormatChanged(42L, atmosFmt);

        // Start Sing: session restricts Dolby, but native device capability & UI Dolby visibility stay SUPPORTED!
        PlaybackSession.ReloadRequest startSing = session.requestSingStereoMode(true, userAtmosRoute);
        check(startSing.result.isAccepted() && session.isSingStereoOnly(), "Sing enables session stereo restriction");
        check(dolbyMgr.isNativeDolbySupported(), "Sing runtime restriction does NOT mark device unsupported");
        check(userAtmosRoute.visibleOrder(dolbyMgr.isNativeDolbySupported()).contains(Mode.ATMOS),
                "Dolby setting remains visible while Sing runs on Dolby-capable device");
        check(userAtmosRoute.active().contains(Mode.ATMOS), "persisted Dolby preference unchanged during Sing");

        // Stop Sing: session restores original Dolby policy
        PlaybackSession.ReloadRequest stopSing = session.requestSingStereoMode(false, userAtmosRoute);
        check(stopSing.result.isAccepted() && !session.isSingStereoOnly(), "Stopping Sing restores Dolby session policy");
        check(dolbyMgr.isNativeDolbySupported(), "device capability remains SUPPORTED after Sing stops");
        dolbyMgr.close();
    }

    // -------------------------------------------------------------------------
    // 7. NativeQualityPage & DownloadPolicy capability gating
    // -------------------------------------------------------------------------
    private static void testNativeQualityPageAndDownloadPolicyCapabilityGating() throws Throwable {
        Map<String, String> src = new LinkedHashMap<>();
        src.put("android.content.res.Resources",
                "package android.content.res;\n"
                        + "public class Resources {\n"
                        + "  public int getIdentifier(String name, String defType, String defPackage) {\n"
                        + "    if (\"settings_dolby_atmos_preference_title\".equals(name)) return 101;\n"
                        + "    if (\"setting_dolby_atmos_download_title\".equals(name)) return 102;\n"
                        + "    if (\"settings_audio_quality_preference_title\".equals(name)) return 103;\n"
                        + "    return 0;\n"
                        + "  }\n"
                        + "  public String getString(int id) {\n"
                        + "    if (id == 101) return \"空间音频\";\n"
                        + "    if (id == 102) return \"下载空间音频\";\n"
                        + "    if (id == 103) return \"音频质量\";\n"
                        + "    return \"\";\n"
                        + "  }\n"
                        + "}\n");
        src.put("android.app.Application",
                "package android.app;\n"
                        + "public class Application {\n"
                        + "  private final android.content.res.Resources res = new android.content.res.Resources();\n"
                        + "  public android.content.res.Resources getResources() { return res; }\n"
                        + "}\n");
        String m = "com.apple.android.music.settings2.model.";
        src.put("oi.a", "package oi; public interface a { Object invoke(); }");
        src.put(m + "b$a",
                "package " + m.substring(0, m.length() - 1) + ";\n"
                        + "import java.util.List;\n"
                        + "public final class b$a {\n"
                        + "  public final String a; public final List c; public final CharSequence d;\n"
                        + "  public b$a(String a, List c, CharSequence d, int mask) { this.a = a; this.c = c; this.d = d; }\n"
                        + "}\n");
        src.put(m + "b$b$e",
                "package " + m.substring(0, m.length() - 1) + ";\n"
                        + "public final class b$b$e {\n"
                        + "  public final boolean b; public final String c; public final String d;\n"
                        + "  public final boolean e; public final oi.a f;\n"
                        + "  public b$b$e(boolean b, String c, String d, boolean e, oi.a f) {\n"
                        + "    this.b = b; this.c = c; this.d = d; this.e = e; this.f = f;\n"
                        + "  }\n"
                        + "  public String getTitle() { return c; }\n"
                        + "}\n");
        src.put(m + "b$b$b",
                "package " + m.substring(0, m.length() - 1) + ";\n"
                        + "public final class b$b$b {\n"
                        + "  public final String b, c, e; public final boolean d, g, h, i; public final Object f; public final oi.a j;\n"
                        + "  public b$b$b(String b, String c, boolean d, String e, Object f, oi.a j, int mask) {\n"
                        + "    this.b = b; this.c = c; this.d = d; this.e = e; this.f = f; this.j = j;\n"
                        + "    this.g = (mask & 64) == 0; this.h = (mask & 128) == 0; this.i = (mask & 256) == 0;\n"
                        + "  }\n"
                        + "  public String getTitle() { return b; }\n"
                        + "}\n");
        src.put(m + "SettingsViewModel",
                "package " + m.substring(0, m.length() - 1) + ";\n"
                        + "import java.util.*;\n"
                        + "public final class SettingsViewModel {\n"
                        + "  public b$a getAudioCategory(oi.a act) {\n"
                        + "    List rows = Arrays.asList(\n"
                        + "      new b$b$b(\"音频质量\", \"无损\", true, \"无损\", null, act, 0),\n"
                        + "      new b$b$e(true, \"空间音频\", \"始终开启\", true, act));\n"
                        + "    return new b$a(\"音频\", rows, null, 0);\n"
                        + "  }\n"
                        + "  public b$a getDownloadsCategory(oi.a act) {\n"
                        + "    List rows = Collections.singletonList(new b$b$e(true, \"下载空间音频\", \"开\", true, act));\n"
                        + "    return new b$a(\"下载\", rows, null, 0);\n"
                        + "  }\n"
                        + "}\n");
        src.put(m + "AudioQualitySettingsViewModel",
                "package " + m.substring(0, m.length() - 1) + ";\n"
                        + "import java.util.*;\n"
                        + "public final class AudioQualitySettingsViewModel {\n"
                        + "  public List getPreferenceItems() { return Collections.emptyList(); }\n"
                        + "}\n");

        Map<String, byte[]> compiled = compileInMemory(src);
        ChildFirstLoader loader = new ChildFirstLoader(compiled, DolbyCapabilityChecks.class.getClassLoader());
        Class<?> runnerCls = loader.loadClass(NativeTakeoverRunner.class.getName());
        int subChecks = (int) runnerCls.getDeclaredMethod("run", ClassLoader.class).invoke(null, loader);
        checks += subChecks;

        // Verify DownloadPolicy capability gating logic:
        Settings.Route dlBoth = new Settings.Route(
                Arrays.asList(Mode.ATMOS, Mode.LOSSLESS, Mode.HI_RES, Mode.HIGH, Mode.EFFICIENT),
                2);
        check(dlBoth.active(false).equals(Collections.singletonList(Mode.LOSSLESS)),
                "DownloadPolicy skips ATMOS and picks LOSSLESS when Dolby unsupported");
        Settings.Route dlOnlyAtmos = new Settings.Route(
                Arrays.asList(Mode.ATMOS, Mode.LOSSLESS, Mode.HI_RES, Mode.HIGH, Mode.EFFICIENT),
                1);
        check(dlOnlyAtmos.hasOnlyAtmosEnabled() && dlOnlyAtmos.active(false).isEmpty(),
                "DownloadPolicy detects Atmos-only saved route and falls back natively");
        check(dlBoth.active(true).equals(Arrays.asList(Mode.ATMOS, Mode.LOSSLESS)),
                "DownloadPolicy preserves ATMOS priority when Dolby supported");
    }

    public static final class NativeTakeoverRunner {
        private static final String M = "com.apple.android.music.settings2.model.";

        public static int run(ClassLoader loader) throws Throwable {
            int count = 0;
            FakePluginEnv env = new FakePluginEnv(loader);
            AtomicBoolean active = new AtomicBoolean(true);
            AtomicBoolean nativeDolby = new AtomicBoolean(false);
            NativeQualityPage page = new NativeQualityPage(env.contextProxy(), active::get, nativeDolby::get);

            Class<?> actCls = loader.loadClass("oi.a");
            Object act = Proxy.newProxyInstance(loader, new Class<?>[]{actCls}, (p, m, a) -> null);
            Object vm = loader.loadClass(M + "SettingsViewModel").getDeclaredConstructor().newInstance();
            Object audioCat = vm.getClass().getDeclaredMethod("getAudioCategory", actCls).invoke(vm, act);
            Object dlCat = vm.getClass().getDeclaredMethod("getDownloadsCategory", actCls).invoke(vm, act);

            Class<?> catCls = loader.loadClass(M + "b$a");
            Class<?> linkCls = loader.loadClass(M + "b$b$b");
            Class<?> toggleCls = loader.loadClass(M + "b$b$e");

            // When native Dolby is FALSE (unsupported or unknown):
            // - "音频质量" IS taken over
            // - "空间音频" is NOT taken over (stays enabled & original summary)
            // - "下载空间音频" is NOT taken over (returns null = unmodified)
            Object resAudioFalse = page.transformTopLevelCategory(audioCat, false);
            if (resAudioFalse == null) throw new AssertionError("audio category should still take over Audio Quality");
            count++;
            List<?> rowsFalse = (List<?>) catCls.getField("c").get(resAudioFalse);
            if (linkCls.getField("d").getBoolean(rowsFalse.get(0))) {
                throw new AssertionError("Audio Quality row should be disabled when active");
            }
            count++;
            if (!toggleCls.getField("e").getBoolean(rowsFalse.get(1))) {
                throw new AssertionError("Spatial Audio row must NOT be taken over when native Dolby unavailable");
            }
            count++;
            Object resDlFalse = page.transformTopLevelCategory(dlCat, true);
            if (resDlFalse != null) {
                throw new AssertionError("Download Spatial Audio must NOT be taken over when native Dolby unavailable");
            }
            count++;

            // When native Dolby becomes TRUE: both Spatial Audio & Download Spatial Audio ARE taken over!
            nativeDolby.set(true);
            Object resAudioTrue = page.transformTopLevelCategory(audioCat, false);
            List<?> rowsTrue = (List<?>) catCls.getField("c").get(resAudioTrue);
            if (toggleCls.getField("e").getBoolean(rowsTrue.get(1))) {
                throw new AssertionError("Spatial Audio row should be taken over when native Dolby is supported");
            }
            count++;
            Object resDlTrue = page.transformTopLevelCategory(dlCat, true);
            if (resDlTrue == null) {
                throw new AssertionError("Download Spatial Audio should be taken over when native Dolby is supported");
            }
            List<?> dlRowsTrue = (List<?>) catCls.getField("c").get(resDlTrue);
            if (toggleCls.getField("e").getBoolean(dlRowsTrue.get(0))) {
                throw new AssertionError("Download Spatial Audio row should be disabled when supported");
            }
            count++;

            page.close();
            return count;
        }
    }

    private static final class FakePluginEnv {
        private final ClassLoader loader;
        private final Object app;

        FakePluginEnv(ClassLoader loader) throws Exception {
            this.loader = loader;
            this.app = loader.loadClass("android.app.Application").getDeclaredConstructor().newInstance();
        }

        dev.amenhancer.plugin.api.PluginContext contextProxy() {
            Object hooksProxy = Proxy.newProxyInstance(
                    loader,
                    new Class<?>[]{dev.amenhancer.plugin.api.PluginHooks.class},
                    (p, m, a) -> Proxy.newProxyInstance(
                            loader,
                            new Class<?>[]{dev.amenhancer.plugin.api.PluginRegistration.class},
                            (rp, rm, ra) -> null));
            return (dev.amenhancer.plugin.api.PluginContext) Proxy.newProxyInstance(
                    loader,
                    new Class<?>[]{dev.amenhancer.plugin.api.PluginContext.class},
                    (p, m, a) -> {
                        switch (m.getName()) {
                            case "getApplication": return app;
                            case "getHostClassLoader": return loader;
                            case "getHostPackageName": return "com.apple.android.music";
                            case "getHooks": return hooksProxy;
                            default: return null;
                        }
                    });
        }
    }

    private static Map<String, byte[]> compileInMemory(Map<String, String> sources) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("JDK compiler required");
        Map<String, ByteArrayOutputStream> outputs = new LinkedHashMap<>();
        StandardJavaFileManager std = compiler.getStandardFileManager(null, null, null);
        JavaFileManager fm = new ForwardingJavaFileManager<StandardJavaFileManager>(std) {
            @Override public JavaFileObject getJavaFileForOutput(
                    Location loc, String className, JavaFileObject.Kind kind, FileObject sibling) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                outputs.put(className, out);
                return new SimpleJavaFileObject(
                        URI.create("mem:///" + className.replace('.', '/') + kind.extension), kind) {
                    @Override public OutputStream openOutputStream() { return out; }
                };
            }
        };
        List<JavaFileObject> units = new ArrayList<>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            String src = e.getValue();
            units.add(new SimpleJavaFileObject(
                    URI.create("string:///" + e.getKey().replace('.', '/') + ".java"),
                    JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return src; }
            });
        }
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        Boolean ok = compiler.getTask(null, fm, diags, Arrays.asList("--release", "21"), null, units).call();
        if (!Boolean.TRUE.equals(ok)) {
            throw new IllegalStateException("Compilation failed: " + diags.getDiagnostics());
        }
        Map<String, byte[]> result = new LinkedHashMap<>();
        for (Map.Entry<String, ByteArrayOutputStream> e : outputs.entrySet()) {
            result.put(e.getKey(), e.getValue().toByteArray());
        }
        return result;
    }

    private static final class ChildFirstLoader extends ClassLoader {
        private final Map<String, byte[]> classes;

        ChildFirstLoader(Map<String, byte[]> classes, ClassLoader parent) {
            super(parent);
            this.classes = classes;
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) return loaded;
            byte[] bytes = classes.get(name);
            if (bytes != null) {
                Class<?> c = defineClass(name, bytes, 0, bytes.length);
                if (resolve) resolveClass(c);
                return c;
            }
            if (name.startsWith("com.excent.audioenhancer.DolbyCapabilityChecks$NativeTakeoverRunner")
                    || name.startsWith("com.excent.audioenhancer.DolbyCapabilityChecks$FakePluginEnv")
                    || name.equals("com.excent.audioenhancer.NativeQualityPage")
                    || name.startsWith("com.excent.audioenhancer.NativeQualityPage$")
                    || name.equals("com.excent.audioenhancer.HookGroup")
                    || name.startsWith("com.excent.audioenhancer.HookGroup$")
                    || name.startsWith("dev.amenhancer.plugin.api.")) {
                String path = name.replace('.', '/') + ".class";
                try (java.io.InputStream in = getParent().getResourceAsStream(path)) {
                    if (in != null) {
                        byte[] b = in.readAllBytes();
                        Class<?> c = defineClass(name, b, 0, b.length);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                } catch (IOException ignored) {}
            }
            return super.loadClass(name, resolve);
        }
    }
}
