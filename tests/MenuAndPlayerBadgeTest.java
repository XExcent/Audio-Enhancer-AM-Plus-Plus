package com.excent.audioenhancer;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer.CapabilityPolicyFacts;
import com.excent.audioenhancer.coordinator.SpatialStartReducer;

import android.app.Application;
import android.content.Context;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHook;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginObserver;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dedicated deterministic test suite for MenuIntegration, PlayerBadgePolicy,
 * PlayerBadgeGestureState (iOS Quick Actions), MenuMaterialPolicy (3-tier material & AM++ ABI),
 * MenuSharedElementTransition (two independent optional shared-element transitions),
 * and MenuAnchorLayout.
 */
public final class MenuAndPlayerBadgeTest {
    private static int passed = 0;

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAIL: " + message);
        passed++;
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + message + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testMenuConfigAndModels();
        testRenderedFormatAndTakeover();
        testExtendedBadgePolicy();
        testSpatialBadgeLinkage();
        testCompanionV2();
        testPeriodBoundaries();
        testQuickActionsGestureStateMachine();
        testRateDwellAndSlide();
        testRatePanelGeometry();
        testMaterialPriorityAndAmppBackdropAbi(args.length > 0 ? args[0] : null);
        testSharedElementTransitions();
        testAnchorLayoutPlacement();
        testMenuIntegrationLifecycleWithNonExclusiveObserve();
        System.out.println("ALL_MENU_TESTS_PASSED checks=" + passed);
    }

    private static void testMenuConfigAndModels() {
        MenuConfig def = MenuConfig.defaults();
        assertTrue(!def.extendedBadgesEnabled, "extendedBadgesEnabled defaults false");
        assertTrue(!def.shortPressMenuEnabled, "shortPressMenuEnabled defaults false");
        assertTrue(!def.longPressMenuEnabled, "longPressMenuEnabled defaults false");
        assertTrue(!def.shortPressSharedElementEnabled, "shortPressSharedElementEnabled defaults false");
        assertTrue(!def.longPressSharedElementEnabled, "longPressSharedElementEnabled defaults false");
        assertTrue(!def.liquidGlassMenuEnabled, "liquidGlassMenuEnabled defaults false");

        MenuConfig onlyLong = def.withLongPressMenu(true);
        assertTrue(onlyLong.longPressMenuEnabled && !onlyLong.shortPressMenuEnabled,
                "short-press and long-press switches are independent");
        MenuConfig onlyGlass = def.withLiquidGlassMenu(true);
        assertTrue(onlyGlass.liquidGlassMenuEnabled && !onlyGlass.shortPressMenuEnabled,
                "liquid glass menu toggle is independent");
        MenuConfig onlyShortShared = def.withShortPressSharedElement(true);
        assertTrue(onlyShortShared.sharedElementEnabled(MenuPresentationMode.SHORT_PRESS_FULL),
                "short-press shared element enabled");
        assertTrue(!onlyShortShared.sharedElementEnabled(MenuPresentationMode.LONG_PRESS_QUICK),
                "long-press shared element stays independent");

        // Verify Settings -> MenuConfig mapping matches QualityPlugin / SettingsModulePage hierarchy.
        Settings sAllOff = Settings.defaults();
        assertEquals(MenuConfig.defaults(), MenuIntegration.fromSettings(sAllOff),
                "Settings.defaults maps to all-false MenuConfig");
        Settings sMenuAndFast = sAllOff
                .withSwitch(Settings.Feature.MENU, true)
                .withSwitch(Settings.Feature.EXTENDED_BADGE, true)
                .withSwitch(Settings.Feature.FAST_MENU, true);
        MenuConfig mapped = MenuIntegration.fromSettings(sMenuAndFast);
        assertTrue(mapped.extendedBadgesEnabled, "EXTENDED_BADGE maps to extendedBadgesEnabled");
        assertTrue(!mapped.shortPressMenuEnabled, "QUICK_MENU off keeps shortPressMenuEnabled false");
        assertTrue(!mapped.shortPressSharedElementEnabled, "shared element animation option removed (always false)");
        assertTrue(mapped.longPressMenuEnabled, "FAST_MENU maps to longPressMenuEnabled");
        assertTrue(!mapped.longPressSharedElementEnabled, "long-press shared element animation option removed (always false)");
        assertTrue(!mapped.liquidGlassMenuEnabled, "LIQUID_GLASS_MENU off keeps liquidGlassMenuEnabled false");

        // Verify Apple Music native candidate subtitle formatting:
        // Hi-Res / Lossless -> "24 位/48 kHz · ALAC · 1904 kb/s"; AAC/other -> "48 kHz · AAC · 403 kb/s" (bitrate last).
        assertEquals("24 位/48 kHz · ALAC · 1904 kb/s",
                MenuIntegration.formatCandidateSubtitle(new PlaybackSession.FormatInfo(
                        Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 1904000, 2)),
                "lossless subtitle uses Apple Music native 24 位/48 kHz · ALAC · 1904 kb/s");
        assertEquals("24 位/192 kHz · ALAC · 4608 kb/s",
                MenuIntegration.formatCandidateSubtitle(new PlaybackSession.FormatInfo(
                        Mode.HI_RES, "audio/alac", "alac", 192000, 24, 4608000, 2)),
                "hi-res subtitle uses Apple Music native 24 位/192 kHz · ALAC · 4608 kb/s");
        assertEquals("48 kHz · AAC · 403 kb/s",
                MenuIntegration.formatCandidateSubtitle(new PlaybackSession.FormatInfo(
                        Mode.HIGH, "audio/mp4a-latm", "mp4a.40.2", 48000, 0, 403000, 2)),
                "high quality subtitle uses 48 kHz · AAC · 403 kb/s");
        assertEquals("48 kHz · AAC · 138 kb/s",
                MenuIntegration.formatCandidateSubtitle(new PlaybackSession.FormatInfo(
                        Mode.EFFICIENT, "audio/mp4a-latm", "mp4a.40.5", 48000, 0, 138000, 2)),
                "efficient subtitle uses 48 kHz · AAC · 138 kb/s");

        // Verify compact quick-menu highlight-only policy (no checkmark, clears on cancel zone)
        assertTrue(QuickMenuHighlightPolicy.INSTANCE.isRowHighlighted("LOSSLESS", true, null, false),
                "compact quick menu highlights currently selected row initially");
        assertTrue(!QuickMenuHighlightPolicy.INSTANCE.isRowHighlighted("HIGH", false, null, false),
                "compact quick menu does not highlight unselected row initially");
        assertTrue(QuickMenuHighlightPolicy.INSTANCE.isRowHighlighted("HIGH", false, "HIGH", false),
                "compact quick menu highlights hovered row");
        assertTrue(!QuickMenuHighlightPolicy.INSTANCE.isRowHighlighted("LOSSLESS", true, "HIGH", false),
                "compact quick menu moves highlight off selected row when hovering another row");
        assertTrue(!QuickMenuHighlightPolicy.INSTANCE.isRowHighlighted("LOSSLESS", true, null, true),
                "compact quick menu clears ALL highlights when finger exits menu (inCancelZone=true)");
        assertTrue(!QuickMenuHighlightPolicy.INSTANCE.isRowHighlighted("HIGH", false, "HIGH", true),
                "compact quick menu clears hover highlight when inCancelZone=true");

        Settings sWithGlass = sMenuAndFast.withSwitch(Settings.Feature.LIQUID_GLASS_MENU, true);
        assertTrue(MenuIntegration.fromSettings(sWithGlass).liquidGlassMenuEnabled,
                "LIQUID_GLASS_MENU on maps to liquidGlassMenuEnabled");
        assertTrue(!MenuIntegration.fromSettings(sWithGlass.withSwitch(Settings.Feature.MENU, false)).liquidGlassMenuEnabled,
                "LIQUID_GLASS_MENU gated by MENU master switch");

        // Verify candidate order is preserved dynamically (no hardcoded static 5 tiers).
        List<MenuTrackCandidate> input = new ArrayList<>();
        input.add(new MenuTrackCandidate("c-atmos", MenuQualityTier.ATMOS, "空间音频", "Dolby Atmos", 48000, 0, 768000, "ec-3", false, true, null));
        input.add(new MenuTrackCandidate("c-lossless", MenuQualityTier.LOSSLESS, "无损", "16-bit/44.1 kHz ALAC", 44100, 16, 0, "alac", true, true, "当前"));
        MenuTakeoverState takeover = new MenuTakeoverState(true, false, false, null, "自动接管生效中");
        MenuPlaybackSnapshot snap = new MenuPlaybackSnapshot(
                new MenuRenderedFormat(MenuQualityTier.LOSSLESS, "ALAC", 44100, 16, 0, null, null, null, 42L, true),
                input, takeover, true, null);
        input.clear(); // mutate caller list to confirm defensive copy
        assertEquals(2, snap.orderedCandidates.size(), "snapshot copies dynamic candidate list");
        assertEquals("c-atmos", snap.orderedCandidates.get(0).id, "preserves coordinator order[0]");
        assertEquals("c-lossless", snap.orderedCandidates.get(1).id, "preserves coordinator order[1]");
        assertTrue(snap.takeoverState.canExitForCurrentPlay(), "can exit when autoTakeoverActive && !bypassed");

        MenuTakeoverState bypassed = new MenuTakeoverState(true, true, false, null, "本次已退出");
        assertTrue(!bypassed.canExitForCurrentPlay(), "cannot exit again when already bypassed");

        MenuPlaybackSnapshot empty = MenuPlaybackSnapshot.empty();
        assertEquals(0, empty.orderedCandidates.size(), "empty snapshot stays empty without fake 5 tiers");
        assertTrue(!empty.renderedFormat.active, "empty snapshot rendered format is inactive");

        MenuActionResult ok = MenuActionResult.accepted("ok", snap);
        assertTrue(ok.accepted && ok.updatedSnapshot == snap, "accepted result carries updated snapshot");
        MenuActionResult rej = MenuActionResult.rejected("unavailable");
        assertTrue(!rej.accepted && "unavailable".equals(rej.message), "rejected result carries message");
    }

    private static void testRenderedFormatAndTakeover() {
        PlaybackSession session = new PlaybackSession();
        session.setConfiguration(true, true, true);
        session.setHostSwitchAvailability(true, null);
        PlaybackSession.Item item = new PlaybackSession.Item(1, "id", "Song", "", 1, 0, false);
        PlaybackSession.FormatInfo format = new PlaybackSession.FormatInfo(Mode.HIGH, "audio/mp4a-latm", "mp4a", 44100, 0, 256000, 2);
        PlaybackSession.SelectionPlan plan = session.planSelection(item, 1, 1);
        session.onSelectionCompleted(plan, item, 1, 1, List.of(Mode.HIGH), java.util.Map.of(Mode.HIGH, format),
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.HIGH, format, "automatic");
        MenuPlaybackSnapshot menu = MenuIntegration.adaptSessionSnapshot(session.snapshot());
        assertTrue(!menu.renderedFormat.active && menu.takeoverState.canExitForCurrentPlay(), "selection precedes renderer confirmation");
        session.onAudioInputFormatChanged(1, format);
        session.setConfiguration(true, false, true);
        assertTrue(!MenuIntegration.adaptSessionSnapshot(session.snapshot()).takeoverState.canExitForCurrentPlay(), "automatic takeover released");
        session.requestManualMode(menu.sessionId, Mode.HIGH);
        menu = MenuIntegration.adaptSessionSnapshot(session.snapshot());
        assertTrue(menu.renderedFormat.active && menu.takeoverState.manualOverrideActive && !menu.takeoverState.canExitForCurrentPlay(),
                "manual-only menu cannot stop automatic takeover");
        session.setConfiguration(true, true, false);
        assertTrue(session.planSelection(item, 1, 1).decision == PlaybackSession.ControlMode.AUTOMATIC,
                "disabling the interactive menu releases its manual override");
    }

    private static void testExtendedBadgePolicy() {
        MenuConfig off = MenuConfig.defaults();
        MenuConfig on = MenuConfig.defaults().withExtendedBadges(true);

        for (MenuQualityTier tier : MenuQualityTier.values()) {
            MenuRenderedFormat fmt = new MenuRenderedFormat(tier, "test", 48000, 16, 256000, null, null, null, 1L, true);
            assertEquals(PlayerBadgeVisualMode.NATIVE_UNMODIFIED, PlayerBadgePolicy.INSTANCE.resolveVisualMode(off, fmt),
                    "extendedBadgesEnabled=false must leave native badge untouched for " + tier);
        }

        MenuRenderedFormat inactive = new MenuRenderedFormat(MenuQualityTier.HIGH, "AAC", 44100, 0, 256000, null, null, null, 1L, false);
        assertEquals(PlayerBadgeVisualMode.NATIVE_UNMODIFIED, PlayerBadgePolicy.INSTANCE.resolveVisualMode(on, inactive),
                "inactive rendered format leaves badge native");

        assertEquals(PlayerBadgeVisualMode.PRESERVE_LOSSLESS,
                PlayerBadgePolicy.INSTANCE.resolveVisualMode(on, activeFormat(MenuQualityTier.LOSSLESS)),
                "LOSSLESS preserves native lossless badge");
        assertEquals(PlayerBadgeVisualMode.PRESERVE_HI_RES,
                PlayerBadgePolicy.INSTANCE.resolveVisualMode(on, activeFormat(MenuQualityTier.HI_RES)),
                "HI_RES preserves native Hi-Res badge");
        assertEquals(PlayerBadgeVisualMode.EXTENDED_DOLBY,
                PlayerBadgePolicy.INSTANCE.resolveVisualMode(on, activeFormat(MenuQualityTier.ATMOS)),
                "ATMOS uses extended Dolby badge");
        assertEquals(PlayerBadgeVisualMode.EXTENDED_HIGH_QUALITY,
                PlayerBadgePolicy.INSTANCE.resolveVisualMode(on, activeFormat(MenuQualityTier.HIGH)),
                "HIGH uses extended High Quality badge");
        assertEquals(PlayerBadgeVisualMode.EXTENDED_STANDARD,
                PlayerBadgePolicy.INSTANCE.resolveVisualMode(on, activeFormat(MenuQualityTier.EFFICIENT)),
                "EFFICIENT uses extended Standard badge");

        // Verify Y0 fallback format resolution (when ExoPlayer format callback has not populated snapshot)
        MenuRenderedFormat activeSnapshot = activeFormat(MenuQualityTier.LOSSLESS);
        assertEquals(activeSnapshot,
                PlayerBadgePolicy.INSTANCE.resolveEffectiveFormat(activeSnapshot, 0, 0, 44100, "aac", true),
                "active snapshot takes precedence over Y0 variant");

        assertTrue(!PlayerBadgePolicy.INSTANCE.resolveEffectiveFormat(inactive, 0, 0, 0, null, false).active,
                "variant 0 with no active track stays inactive");
        MenuRenderedFormat eff0 = PlayerBadgePolicy.INSTANCE.resolveEffectiveFormat(inactive, 0, 0, 44100, "audio/mp4a-latm", true);
        assertEquals(MenuQualityTier.EFFICIENT, eff0.tier, "variant 0 with active Y0 track resolves to EFFICIENT");
        assertEquals(PlayerBadgeVisualMode.EXTENDED_STANDARD, PlayerBadgePolicy.INSTANCE.resolveVisualMode(on, eff0),
                "variant 0 active Y0 track shows extended Standard badge");

        MenuRenderedFormat eff1 = PlayerBadgePolicy.INSTANCE.resolveEffectiveFormat(inactive, 1, 0, 44100, null, true);
        assertEquals(MenuQualityTier.HIGH, eff1.tier, "variant 1 resolves to HIGH");
        assertEquals(PlayerBadgeVisualMode.EXTENDED_HIGH_QUALITY, PlayerBadgePolicy.INSTANCE.resolveVisualMode(on, eff1),
                "variant 1 shows extended High Quality badge");

        assertEquals(PlayerBadgeVisualMode.PRESERVE_LOSSLESS,
                PlayerBadgePolicy.INSTANCE.resolveVisualMode(on,
                        PlayerBadgePolicy.INSTANCE.resolveEffectiveFormat(inactive, 2, 24, 48000, "audio/alac", true)),
                "variant 2 preserves LOSSLESS");
        assertEquals(PlayerBadgeVisualMode.PRESERVE_HI_RES,
                PlayerBadgePolicy.INSTANCE.resolveVisualMode(on,
                        PlayerBadgePolicy.INSTANCE.resolveEffectiveFormat(inactive, 3, 24, 192000, "audio/alac", true)),
                "variant 3 preserves HI_RES");
        assertEquals(PlayerBadgeVisualMode.EXTENDED_DOLBY,
                PlayerBadgePolicy.INSTANCE.resolveVisualMode(on,
                        PlayerBadgePolicy.INSTANCE.resolveEffectiveFormat(inactive, 4, 0, 48000, "audio/eac3-joc", true)),
                "variant 4 shows extended Dolby badge");
        assertEquals(PlayerBadgeVisualMode.EXTENDED_DOLBY,
                PlayerBadgePolicy.INSTANCE.resolveVisualMode(on,
                        PlayerBadgePolicy.INSTANCE.resolveEffectiveFormat(inactive, 5, 0, 48000, "audio/eac3", true)),
                "variant 5 shows extended Dolby badge");

        assertEquals("高质量", PlayerBadgeResources.Companion.defaultBadgeLabel(MenuQualityTier.HIGH),
                "HIGH default badge label uses 高质量");
        assertEquals("高效", PlayerBadgeResources.Companion.defaultBadgeLabel(MenuQualityTier.EFFICIENT),
                "EFFICIENT default badge label uses 高效");

        assertTrue(!PlayerBadgeResources.Companion.hasDisclosureIcon(MenuQualityTier.HIGH),
                "HIGH quick menu has no lossless icon");
        assertTrue(!PlayerBadgeResources.Companion.hasDisclosureIcon(MenuQualityTier.EFFICIENT),
                "EFFICIENT quick menu has no lossless icon");
        assertTrue(!PlayerBadgeResources.Companion.hasDisclosureIcon(MenuQualityTier.OTHER),
                "OTHER quick menu has no icon");
        assertTrue(!PlayerBadgeResources.Companion.hasDisclosureIcon(MenuQualityTier.NONE),
                "NONE quick menu has no icon");
        assertTrue(PlayerBadgeResources.Companion.hasDisclosureIcon(MenuQualityTier.LOSSLESS),
                "LOSSLESS keeps lossless disclosure icon");
        assertTrue(PlayerBadgeResources.Companion.hasDisclosureIcon(MenuQualityTier.HI_RES),
                "HI_RES keeps lossless disclosure icon");
        assertTrue(PlayerBadgeResources.Companion.hasDisclosureIcon(MenuQualityTier.ATMOS),
                "ATMOS keeps Dolby disclosure icon");
    }

    private static MenuRenderedFormat activeFormat(MenuQualityTier tier) {
        return new MenuRenderedFormat(tier, "codec", 48000, 16, 256000, null, null, null, 10L, true);
    }

    private static void testQuickActionsGestureStateMachine() {
        MenuBounds anchor = new MenuBounds(100f, 500f, 220f, 540f);
        MenuBounds menu = new MenuBounds(80f, 260f, 300f, 480f);
        List<MenuHitTarget> targets = Arrays.asList(
                new MenuHitTarget("row-hi-res", new MenuBounds(80f, 280f, 300f, 340f), true),
                new MenuHitTarget("row-lossless", new MenuBounds(80f, 340f, 300f, 400f), true),
                new MenuHitTarget("row-disabled", new MenuBounds(80f, 400f, 300f, 460f), false)
        );

        // 1. Both switches off -> passthrough
        PlayerBadgeGestureState g0 = new PlayerBadgeGestureState(16f, 12f);
        assertTrue(!g0.onDown(150f, 520f, false, false), "both switches off returns false");

        // 2. Long-press ON + Short-press OFF -> short tap forwards native click (coexistence!)
        PlayerBadgeGestureState g1 = new PlayerBadgeGestureState(16f, 12f);
        assertTrue(g1.onDown(150f, 520f, false, true), "long-press only starts press");
        PlayerBadgeGestureEffect e1 = g1.onUp(152f, 521f, anchor, null, Collections.emptyList(), false);
        assertTrue(e1 instanceof PlayerBadgeGestureEffect.ForwardNativeClick,
                "short tap coexists with native click when shortPressMenuEnabled=false");

        // 3. Short-press ON + Long-press OFF -> short tap opens short-press menu, timeout ignored
        PlayerBadgeGestureState g2 = new PlayerBadgeGestureState(16f, 12f);
        assertTrue(g2.onDown(150f, 520f, true, false), "short-press only starts press");
        assertTrue(g2.onLongPressTimeout(false) instanceof PlayerBadgeGestureEffect.None,
                "long-press timeout ignored when longPressMenuEnabled=false");
        assertTrue(g2.onUp(150f, 520f, anchor, null, Collections.emptyList(), true)
                        instanceof PlayerBadgeGestureEffect.OpenShortPressMenu,
                "short tap opens short-press full menu");

        // 4. Long-press + slide into row A + slide into row B + release -> immediate commit ("滑入松手即选")
        PlayerBadgeGestureState g3 = new PlayerBadgeGestureState(16f, 12f);
        g3.onDown(150f, 520f, false, true);
        PlayerBadgeGestureEffect open = g3.onLongPressTimeout(true);
        assertTrue(open instanceof PlayerBadgeGestureEffect.OpenLongPressMenu, "long press opens quick menu");
        PlayerBadgeGestureEffect hover1 = g3.onMove(150f, 310f, anchor, menu, targets);
        assertTrue(hover1 instanceof PlayerBadgeGestureEffect.HoverChanged, "slide into row 1 triggers hover");
        PlayerBadgeGestureEffect.HoverChanged h1 = (PlayerBadgeGestureEffect.HoverChanged) hover1;
        assertEquals("row-hi-res", h1.getHoveredId(), "hovered item is row-hi-res");
        assertEquals(PlayerBadgeHaptic.SELECTION_TICK, h1.getHaptic(), "entering row triggers selection haptic");
        PlayerBadgeGestureEffect hover2 = g3.onMove(150f, 370f, anchor, menu, targets);
        PlayerBadgeGestureEffect.HoverChanged h2 = (PlayerBadgeGestureEffect.HoverChanged) hover2;
        assertEquals("row-lossless", h2.getHoveredId(), "hovered item switches to row-lossless");
        assertEquals(PlayerBadgeHaptic.SELECTION_TICK, h2.getHaptic(), "changing row triggers selection haptic");
        PlayerBadgeGestureEffect commit = g3.onUp(150f, 370f, anchor, menu, targets, false);
        assertTrue(commit instanceof PlayerBadgeGestureEffect.CommitItem, "release on hovered row commits");
        assertEquals("row-lossless", ((PlayerBadgeGestureEffect.CommitItem) commit).getItemId(), "commits row-lossless");
        assertEquals(PlayerBadgeGesturePhase.IDLE, g3.getPhase(), "resets to IDLE after commit");

        // 5. Long-press + release in place on anchor -> menu stays open ("松在原位可继续点选")
        PlayerBadgeGestureState g4 = new PlayerBadgeGestureState(16f, 12f);
        g4.onDown(150f, 520f, false, true);
        g4.onLongPressTimeout(true);
        PlayerBadgeGestureEffect stay = g4.onUp(155f, 522f, anchor, menu, targets, false);
        assertTrue(stay instanceof PlayerBadgeGestureEffect.KeepMenuOpenForTap, "release on anchor keeps menu open");
        assertEquals(PlayerBadgeGesturePhase.OPEN_PERSISTENT, g4.getPhase(), "phase becomes OPEN_PERSISTENT");

        // 6. Long-press + slide out of both anchor & menu + release -> cancel ("滑出取消")
        PlayerBadgeGestureState g5 = new PlayerBadgeGestureState(16f, 12f);
        g5.onDown(150f, 520f, false, true);
        g5.onLongPressTimeout(true);
        PlayerBadgeGestureEffect outMove = g5.onMove(10f, 10f, anchor, menu, targets);
        assertTrue(outMove instanceof PlayerBadgeGestureEffect.HoverChanged, "slide out updates cancel zone");
        assertTrue(((PlayerBadgeGestureEffect.HoverChanged) outMove).getInCancelZone(), "marks inCancelZone=true");
        PlayerBadgeGestureEffect cancel = g5.onUp(10f, 10f, anchor, menu, targets, false);
        assertTrue(cancel instanceof PlayerBadgeGestureEffect.CancelMenu, "release outside cancels menu");

        // 6b. Long-press -> slide into menu -> slide back out onto anchor -> marks inCancelZone=true (highlight disappears)
        PlayerBadgeGestureState g5b = new PlayerBadgeGestureState(16f, 12f);
        g5b.onDown(150f, 520f, false, true);
        g5b.onLongPressTimeout(true);
        g5b.onMove(150f, 310f, anchor, menu, targets); // enter menu
        PlayerBadgeGestureEffect backToAnchor = g5b.onMove(150f, 520f, anchor, menu, targets);
        assertTrue(backToAnchor instanceof PlayerBadgeGestureEffect.HoverChanged, "exiting menu back to anchor updates hover");
        assertTrue(((PlayerBadgeGestureEffect.HoverChanged) backToAnchor).getInCancelZone(),
                "sliding out of menu after entering sets inCancelZone=true so highlight vanishes");
        assertTrue(g5b.onUp(150f, 520f, anchor, menu, targets, false) instanceof PlayerBadgeGestureEffect.CancelMenu,
                "releasing after sliding out cancels with no change");

        // 7. Long-press + slide over disabled row -> does not commit disabled item
        PlayerBadgeGestureState g6 = new PlayerBadgeGestureState(16f, 12f);
        g6.onDown(150f, 520f, false, true);
        g6.onLongPressTimeout(true);
        g6.onMove(150f, 430f, anchor, menu, targets);
        assertEquals(null, g6.getHoveredItemId(), "disabled row is never highlighted as commit target");
        PlayerBadgeGestureEffect upDisabled = g6.onUp(150f, 430f, anchor, menu, targets, false);
        assertTrue(!(upDisabled instanceof PlayerBadgeGestureEffect.CommitItem), "disabled row never commits");

        // 8. Moving past touchSlop before timeout cancels pending long-press
        PlayerBadgeGestureState g7 = new PlayerBadgeGestureState(16f, 12f);
        g7.onDown(150f, 520f, true, true);
        g7.onMove(200f, 520f, anchor, null, Collections.emptyList());
        assertEquals(PlayerBadgeGesturePhase.IDLE, g7.getPhase(), "drag past touchSlop cancels pressing");
        assertTrue(g7.onLongPressTimeout(true) instanceof PlayerBadgeGestureEffect.None, "cancelled press ignores timeout");
    }

    private static void testMaterialPriorityAndAmppBackdropAbi(String backdropHostJarPath) throws Exception {
        // Tier 1: AM++ enabled + healthy + API 33+ + HW accel + backdrop available
        MenuMaterialDecision d1 = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, true, true, true, 4, true, 0xFF1C1C1E));
        assertEquals(MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS, d1.getTier(), "selects AM++ glass when enabled & usable");

        // AM++ disabled in settings -> must NOT force glass, falls back to Tier 2 (Miuix)
        MenuMaterialDecision d2 = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, false, true, true, 4, true, 0xFF1C1C1E));
        assertEquals(MenuMaterialTier.MIUIX_MENU, d2.getTier(), "falls back to Miuix when AM++ glass disabled");

        // AM++ runtime failed -> falls back to Tier 2 (Miuix)
        MenuMaterialDecision d3 = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, true, false, true, 4, true, 0xFF1C1C1E));
        assertEquals(MenuMaterialTier.MIUIX_MENU, d3.getTier(), "falls back to Miuix when AM++ glass unhealthy");

        // API < 33 -> falls back to Tier 2 (Miuix)
        MenuMaterialDecision d4 = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                31, true, true, true, true, 4, true, 0xFF1C1C1E));
        assertEquals(MenuMaterialTier.MIUIX_MENU, d4.getTier(), "falls back to Miuix below Android 13");

        // Miuix unavailable -> falls back to Tier 3 (Apple Music native bottom bar)
        MenuMaterialDecision d5 = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, false, false, false, 0, false, 0xFF1C1C1E));
        assertEquals(MenuMaterialTier.APPLE_MUSIC_BOTTOM_BAR, d5.getTier(), "falls back to Apple Music bottom bar");

        // All 3 unavailable -> UNAVAILABLE (reports to coordinator)
        MenuMaterialDecision d6 = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, false, false, false, false, 0, false, null));
        assertEquals(MenuMaterialTier.UNAVAILABLE, d6.getTier(), "reports UNAVAILABLE when all 3 tiers fail");

        // Liquid glass menu disabled -> always uses Apple Music native style (even when Kifranei or AM++ glass available)
        MenuMaterialDecision dNative = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, true, true, true, 4, true, 0xFF1C1C1E, false, 50, true, KifraneiPopupGlassStyle.NO_FROST));
        assertEquals(MenuMaterialTier.APPLE_MUSIC_BOTTOM_BAR, dNative.getTier(),
                "liquidGlassMenuEnabled=false selects Apple Music native style even when Kifranei active");

        // Priority 1a: Kifranei popup glass overrides AM++ glass (even when AM++ glass toggle is OFF)
        MenuMaterialDecision dKifMore = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, false, false, true, 4, true, 0xFF1C1C1E, true, 50, false, KifraneiPopupGlassStyle.MORE_MENU));
        assertEquals(MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS, dKifMore.getTier(), "Kifranei MORE_MENU selects glass tier");
        assertEquals(KifraneiPopupGlassStyle.MORE_MENU, dKifMore.getKifraneiPopupGlassStyle(), "preserves Kifranei MORE_MENU style");

        MenuMaterialDecision dKifNoFrost = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, true, true, true, 4, true, 0xFF1C1C1E, true, 50, false, KifraneiPopupGlassStyle.NO_FROST));
        assertEquals(KifraneiPopupGlassStyle.NO_FROST, dKifNoFrost.getKifraneiPopupGlassStyle(), "Kifranei NO_FROST takes priority over AM++");
        assertTrue(dKifNoFrost.getClearMaterial(), "Kifranei NO_FROST marks clearMaterial=true");

        // Priority 1b: Without Kifranei, follows AM++ Clear vs Regular styles faithfully
        MenuMaterialDecision dAmppClear = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, true, true, true, 4, true, 0xFF1C1C1E, true, 65, true, null));
        assertEquals(MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS, dAmppClear.getTier(), "AM++ Clear selects glass tier");
        assertEquals(null, dAmppClear.getKifraneiPopupGlassStyle(), "AM++ Clear has null Kifranei style");
        assertTrue(dAmppClear.getClearMaterial(), "AM++ Clear sets clearMaterial=true");
        assertEquals(65, dAmppClear.getDiffusionPercent(), "AM++ Clear preserves diffusionPercent");

        MenuMaterialDecision dAmppRegular = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, true, true, true, 4, true, 0xFF1C1C1E, true, 40, false, null));
        assertEquals(MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS, dAmppRegular.getTier(), "AM++ Regular selects glass tier");
        assertTrue(!dAmppRegular.getClearMaterial(), "AM++ Regular sets clearMaterial=false");

        // Kifranei settings.json parsing
        assertEquals(KifraneiPopupGlassStyle.NO_FROST,
                MenuMaterialResolver.parseKifraneiGlassStyleJson("{\"player_glass\":true,\"popup_glass_style\":\"no_frost\"}"),
                "parses Kifranei no_frost");
        assertEquals(KifraneiPopupGlassStyle.MORE_MENU,
                MenuMaterialResolver.parseKifraneiGlassStyleJson("{\"player_glass\":true,\"popup_glass_style\":\"more_menu\"}"),
                "parses Kifranei more_menu");
        assertEquals(KifraneiPopupGlassStyle.BOTTOM_BAR,
                MenuMaterialResolver.parseKifraneiGlassStyleJson("{\"quality_glass\":true}"),
                "parses legacy Kifranei glass flag with default bottom_bar");
        assertEquals(null,
                MenuMaterialResolver.parseKifraneiGlassStyleJson("{\"player_glass\":false,\"popup_glass_style\":\"no_frost\"}"),
                "Kifranei player_glass=false yields null so AM++ glass takes over");

        MenuMaterialDecision dNativeMissing = MenuMaterialPolicy.INSTANCE.resolve(new MenuMaterialProbe(
                35, true, true, true, true, 4, true, null, false));
        assertEquals(MenuMaterialTier.UNAVAILABLE, dNativeMissing.getTier(),
                "liquidGlassMenuEnabled=false reports UNAVAILABLE if native surface unresolved");

        // Verify AM++ drawBackdrop-*$default parameter index & bitmask logic for BOTH 16-param and 18-param builds.
        List<String> params16 = Arrays.asList(
                "androidx.compose.ui.Modifier", "com.kyant.backdrop.Backdrop",
                "kotlin.jvm.functions.Function0", "kotlin.jvm.functions.Function1",
                "kotlin.jvm.functions.Function0", "kotlin.jvm.functions.Function0", "kotlin.jvm.functions.Function0",
                "kotlin.jvm.functions.Function1", "int", "com.kyant.backdrop.backdrops.LayerBackdrop",
                "kotlin.jvm.functions.Function1", "kotlin.jvm.functions.Function2", "kotlin.jvm.functions.Function1",
                "kotlin.jvm.functions.Function1", "int", "java.lang.Object");
        int surf16 = MenuMaterialPolicy.INSTANCE.findOnDrawSurfaceParamIndex(params16);
        assertEquals(12, surf16, "16-param drawBackdrop onDrawSurface index is 12");
        int mask16 = MenuMaterialPolicy.INSTANCE.drawBackdropDefaultMask(16, surf16);
        assertEquals(0, mask16 & 0b111, "explicit backdrop/shape/effects bits cleared");
        assertEquals(0, mask16 & (1 << 11), "explicit onDrawSurface bit 11 cleared");
        assertTrue((mask16 & (1 << 3)) != 0, "default highlight bit 3 stays set");

        List<String> params18 = Arrays.asList(
                "androidx.compose.ui.Modifier", "com.kyant.backdrop.Backdrop",
                "kotlin.jvm.functions.Function0", "kotlin.jvm.functions.Function1",
                "kotlin.jvm.functions.Function0", "kotlin.jvm.functions.Function0", "kotlin.jvm.functions.Function0",
                "kotlin.jvm.functions.Function1", "int", "com.kyant.backdrop.backdrops.LayerBackdrop",
                "long", "kotlin.jvm.functions.Function1", "kotlin.jvm.functions.Function2",
                "kotlin.jvm.functions.Function1", "kotlin.jvm.functions.Function2", "kotlin.jvm.functions.Function1",
                "int", "java.lang.Object");
        int surf18 = MenuMaterialPolicy.INSTANCE.findOnDrawSurfaceParamIndex(params18);
        assertEquals(13, surf18, "18-param AM++ 1.7.1 drawBackdrop onDrawSurface index is 13");
        int mask18 = MenuMaterialPolicy.INSTANCE.drawBackdropDefaultMask(18, surf18);
        assertEquals(0, mask18 & (1 << 12), "18-param onDrawSurface bit 12 cleared");
        assertEquals(0x6FF8, mask18, "18-param AM++ 1.7.3 drawBackdrop mask matches 0x6FF8");

        // Guard against Apple Music dark player returning #FF000000 for android.R.attr.colorAccent
        assertTrue(!PlayerBadgeResources.isUsableAccentColor(0xFF000000), "rejects pure black accent color");
        assertTrue(!PlayerBadgeResources.isUsableAccentColor(0xFF1C1C1E), "rejects dark gray accent color");
        assertTrue(!PlayerBadgeResources.isUsableAccentColor(0x20FA233B), "rejects transparent accent color");
        assertTrue(PlayerBadgeResources.isUsableAccentColor(0xFFFA233B), "accepts Apple Music red accent color");
        assertTrue(PlayerBadgeResources.isUsableAccentColor(0xFFFFFFFF), "accepts crisp white accent color");

        // Host LiquidButton reflection signature matching (AM++ 1.7.x LiquidButton-nBX6wN0)
        List<String> liquidBtnParams = Arrays.asList(
                "kotlin.jvm.functions.Function0",
                "com.kyant.backdrop.Backdrop",
                "androidx.compose.ui.Modifier",
                "boolean",
                "long",
                "long",
                "kotlin.jvm.functions.Function3",
                "androidx.compose.runtime.Composer",
                "int",
                "int");
        assertTrue(MenuMaterialPolicy.INSTANCE.isLiquidButtonSignature("LiquidButton-nBX6wN0", liquidBtnParams),
                "matches real AM++ host LiquidButton-nBX6wN0 signature");
        assertTrue(!MenuMaterialPolicy.INSTANCE.isLiquidButtonSignature("LiquidButton", liquidBtnParams),
                "rejects unmangled LiquidButton name");
        assertTrue(!MenuMaterialPolicy.INSTANCE.isLiquidButtonSignature("LiquidButton-nBX6wN0", liquidBtnParams.subList(0, 9)),
                "rejects LiquidButton with wrong parameter count");

        // Live Kifranei plugin GlassPlayerDialogKt.popupGlass reflection signature matching
        List<String> kifraneiPopupParams = Arrays.asList(
                "androidx.compose.ui.Modifier",
                "com.kyant.backdrop.Backdrop",
                "androidx.compose.ui.graphics.Shape",
                "dev.kifranei.ampp.media.PopupGlassStyle");
        assertTrue(MenuMaterialPolicy.INSTANCE.isKifraneiPopupGlassSignature(
                "popupGlass$media_plugin_release", kifraneiPopupParams, "androidx.compose.ui.Modifier"),
                "matches Kotlin internal mangled Kifranei popupGlass method");
        assertTrue(MenuMaterialPolicy.INSTANCE.isKifraneiPopupGlassSignature(
                "popupGlass", kifraneiPopupParams, "androidx.compose.ui.Modifier"),
                "matches public Kifranei popupGlass method");
        assertTrue(!MenuMaterialPolicy.INSTANCE.isKifraneiPopupGlassSignature(
                "popupGlass$default", kifraneiPopupParams, "androidx.compose.ui.Modifier"),
                "rejects $default bridge for direct Kifranei popupGlass call");
        assertTrue(!MenuMaterialPolicy.INSTANCE.isKifraneiPopupGlassSignature(
                "popupGlass$media_plugin_release", kifraneiPopupParams, "java.lang.Object"),
                "rejects wrong return type for Kifranei popupGlass");

        // Kifranei GlassAudioQualityCard visual parity spec checks
        assertEquals(32f, KifraneiMenuVisualSpec.FULL_CORNER_DP, "Kifranei full card corner radius matches 32dp");
        assertEquals(24f, KifraneiMenuVisualSpec.QUICK_CORNER_DP, "Kifranei quick card corner radius is 24dp");
        assertEquals(360f, KifraneiMenuVisualSpec.FULL_MAX_WIDTH_DP, "Kifranei full card max width matches 360dp");
        assertEquals(48f, KifraneiMenuVisualSpec.BUTTON_HEIGHT_DP, "Kifranei LiquidButton height matches 48dp");
        assertEquals(0.15f, KifraneiMenuVisualSpec.SECONDARY_BUTTON_ALPHA, "Kifranei secondary LiquidButton surface alpha matches 0.15");
        assertEquals(0.95f, KifraneiMenuVisualSpec.PRIMARY_BUTTON_ALPHA, "Kifranei primary LiquidButton surface alpha matches 0.95");

        // If real ampp-backdrop-host.jar is supplied, verify reflection lookup against actual bytecode!
        if (backdropHostJarPath != null && new File(backdropHostJarPath).isFile()) {
            try (URLClassLoader loader = new URLClassLoader(
                    new URL[]{new File(backdropHostJarPath).toURI().toURL()},
                    MenuAndPlayerBadgeTest.class.getClassLoader())) {
                Class<?> drawOwner = Class.forName("com.kyant.backdrop.DrawBackdropModifierKt", false, loader);
                Method match = null;
                for (Method m : drawOwner.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers())
                            && m.getName().startsWith("drawBackdrop-")
                            && m.getName().endsWith("$default")) {
                        match = m;
                        break;
                    }
                }
                assertTrue(match != null, "found real drawBackdrop-*$default in ampp-backdrop-host.jar");
                List<String> realNames = new ArrayList<>();
                for (Class<?> pt : match.getParameterTypes()) realNames.add(pt.getName());
                int idx = MenuMaterialPolicy.INSTANCE.findOnDrawSurfaceParamIndex(realNames);
                assertTrue(idx > 3, "resolved real onDrawSurface index=" + idx + " in ampp-backdrop-host.jar");
            }
        }
    }

    private static void testSharedElementTransitions() {
        MenuBounds anchor = new MenuBounds(120f, 520f, 240f, 552f);
        MenuBounds menu = new MenuBounds(40f, 240f, 320f, 500f);

        MenuConfig shortOnly = MenuConfig.defaults().withShortPressSharedElement(true);
        MenuConfig longOnly = MenuConfig.defaults().withLongPressSharedElement(true);

        assertTrue(MenuSharedElementTransition.INSTANCE.isEligible(
                shortOnly, MenuPresentationMode.SHORT_PRESS_FULL, anchor, menu, false),
                "short-press shared element eligible when enabled");
        assertTrue(!MenuSharedElementTransition.INSTANCE.isEligible(
                shortOnly, MenuPresentationMode.LONG_PRESS_QUICK, anchor, menu, false),
                "long-press shared element disabled when only short-press enabled");
        assertTrue(MenuSharedElementTransition.INSTANCE.isEligible(
                longOnly, MenuPresentationMode.LONG_PRESS_QUICK, anchor, menu, false),
                "long-press shared element eligible when enabled");

        MenuSharedElementFrame start = MenuSharedElementTransition.INSTANCE.evaluate(
                shortOnly, MenuPresentationMode.SHORT_PRESS_FULL, anchor, menu, 0f, 16f, false);
        assertTrue(start.getActive() && !start.getFallbackToNativeAnimation(), "shared element active at t=0");
        assertTrue(start.getScaleX() < 1f && start.getScaleY() < 1f, "starts scaled down toward badge");

        MenuSharedElementFrame end = MenuSharedElementTransition.INSTANCE.evaluate(
                shortOnly, MenuPresentationMode.SHORT_PRESS_FULL, anchor, menu, 1f, 16f, false);
        assertTrue(end.getActive() && Math.abs(end.getScaleX() - 1f) < 1e-4f && Math.abs(end.getTranslationY()) < 1e-4f,
                "settles cleanly to target menu bounds at t=1");

        // Failure recovery -> restores native animation cleanly!
        MenuSharedElementFrame invalidBounds = MenuSharedElementTransition.INSTANCE.evaluate(
                shortOnly, MenuPresentationMode.SHORT_PRESS_FULL, new MenuBounds(0f, 0f, 0f, 0f), menu, 0.5f, 16f, false);
        assertTrue(!invalidBounds.getActive() && invalidBounds.getFallbackToNativeAnimation(),
                "zero anchor bounds falls back to native animation");

        MenuSharedElementFrame nanProgress = MenuSharedElementTransition.INSTANCE.evaluate(
                longOnly, MenuPresentationMode.LONG_PRESS_QUICK, anchor, menu, Float.NaN, 16f, false);
        assertTrue(!nanProgress.getActive() && nanProgress.getFallbackToNativeAnimation(),
                "NaN progress falls back to native animation");

        MenuSharedElementFrame afterFailure = MenuSharedElementTransition.INSTANCE.evaluate(
                longOnly, MenuPresentationMode.LONG_PRESS_QUICK, anchor, menu, 0.5f, 16f, true);
        assertTrue(!afterFailure.getActive() && afterFailure.getFallbackToNativeAnimation(),
                "previous runtime failure keeps native fallback");
    }

    private static void testRateDwellAndSlide() {
        List<Runnable> scheduled = new ArrayList<>();
        List<String> opened = new ArrayList<>();
        MenuRateDwell dwell = new MenuRateDwell(
                task -> { scheduled.add(task); return kotlin.Unit.INSTANCE; },
                task -> { scheduled.remove(task); return kotlin.Unit.INSTANCE; },
                id -> { opened.add(id); return kotlin.Unit.INSTANCE; });
        String arrow = MenuRateDwell.Companion.arrowId("LOSSLESS");
        String other = MenuRateDwell.Companion.arrowId("HI_RES");
        dwell.hover("LOSSLESS");
        assertTrue(scheduled.isEmpty(), "tier itself never schedules a submenu");
        dwell.hover(arrow);
        Runnable first = scheduled.get(0);
        dwell.hover(arrow);
        assertTrue(scheduled.size() == 1 && scheduled.get(0) == first,
                "jitter on the same arrow does not restart its timeout");
        dwell.hover(null);
        first.run();
        assertTrue(scheduled.isEmpty() && opened.isEmpty(), "passing arrow cancels even an already queued callback");
        dwell.hover(arrow);
        Runnable superseded = scheduled.get(0);
        dwell.hover(other);
        superseded.run();
        assertTrue(scheduled.size() == 1 && opened.isEmpty(), "different arrow replaces the pending open");
        Runnable duringDismiss = scheduled.get(0);
        dwell.cancel();
        duringDismiss.run();
        assertTrue(opened.isEmpty(), "cancel or song change invalidates dwell");

        PlayerBadgeGestureState gesture = new PlayerBadgeGestureState(8f, 12f);
        MenuBounds badge = new MenuBounds(95, 250, 150, 275);
        MenuBounds main = new MenuBounds(10, 30, 180, 230);
        MenuBounds both = new MenuBounds(10, 30, 295, 230);
        List<MenuHitTarget> targets = new ArrayList<>();
        targets.add(new MenuHitTarget("LOSSLESS", new MenuBounds(10, 80, 132, 130), true));
        targets.add(new MenuHitTarget(arrow, new MenuBounds(132, 80, 180, 130), true));
        gesture.onDown(125, 265, true, true);
        gesture.onLongPressTimeout(true);
        var enter = (PlayerBadgeGestureEffect.HoverChanged) gesture.onMove(132, 105, badge, main, targets);
        assertEquals(arrow, enter.getHoveredId(), "arrow wins its shared edge with tier");
        dwell.hover(enter.getHoveredId());
        assertTrue(opened.isEmpty(), "no panel before timeout");
        scheduled.remove(0).run();
        assertEquals(List.of("LOSSLESS"), opened, "stationary dwell opens without lifting the finger");
        targets.add(new MenuHitTarget("LOSSLESS:48000", new MenuBounds(186, 55, 295, 105), true));
        targets.add(new MenuHitTarget("LOSSLESS:44100", new MenuBounds(186, 105, 295, 155), true));
        var gap = (PlayerBadgeGestureEffect.HoverChanged) gesture.onMove(183, 108, badge, both, targets);
        dwell.hover(gap.getHoveredId());
        assertTrue(!gap.getInCancelZone() && gap.getHoveredId() == null && opened.size() == 1,
                "crossing empty gap keeps panel open and highlights no row");
        var rate = (PlayerBadgeGestureEffect.HoverChanged) gesture.onMove(230, 115, badge, both, targets);
        assertEquals("LOSSLESS:44100", rate.getHoveredId(), "side row is a separate hover target");
        var commit = (PlayerBadgeGestureEffect.CommitItem) gesture.onUp(230, 115, badge, both, targets, true);
        assertEquals("LOSSLESS:44100", commit.getItemId(), "release on child commits exact Hz");
        gesture.onDown(125, 265, true, true);
        gesture.onLongPressTimeout(true);
        assertTrue(gesture.onUp(167, 110, badge, main, targets, true) instanceof PlayerBadgeGestureEffect.KeepMenuOpenForTap,
                "release on arrow does not commit a tier");
        gesture.onDown(125, 265, true, true);
        gesture.onLongPressTimeout(true);
        assertTrue(gesture.onUp(183, 110, badge, both, targets, true) instanceof PlayerBadgeGestureEffect.CancelMenu,
                "release in the gap never selects a tier");
        gesture.onDown(125, 265, true, true);
        gesture.onLongPressTimeout(true);
        var tier = (PlayerBadgeGestureEffect.CommitItem) gesture.onUp(80, 110, badge, main, targets, true);
        assertEquals("LOSSLESS", tier.getItemId(), "left side keeps the original tier action");
    }

    private static void testRatePanelGeometry() {
        for (int width : new int[]{240, 320, 360, 412, 768}) {
            MenuBounds safe = new MenuBounds(8, 40, 8 + width, 600);
            MenuRateLayout noPanel = MenuRateLayout.Companion.reserve(safe, 12, 6, 0);
            assertEquals(safe, noPanel.getMainWindow(), "no reserve without multi-rate tracks");
            MenuRateLayout layout = MenuRateLayout.Companion.reserve(safe, 12, 6, 112);
            int mainWidth = Math.min(320, (int) layout.getMainWindow().getWidth() - 24);
            MenuBounds rightBadge = new MenuBounds(width - 50, 500, width, 525);
            MenuPlacementResult pos = MenuAnchorLayout.INSTANCE.calculate(
                    rightBadge, layout.getMainWindow(), mainWidth, 320, 10, 12);
            int panelX = pos.getOffsetX() + mainWidth + layout.getGap();
            assertTrue(pos.getOffsetX() >= 20 && panelX > pos.getOffsetX() + mainWidth,
                    "panel is strictly right of primary menu at width " + width);
            assertTrue(layout.getPanelWidth() > 0 && panelX + layout.getPanelWidth() <= safe.getRight() - 12,
                    "both menus fit even by the right edge at width " + width);
            assertEquals(52, layout.panelTop(45, 120, 12), "side panel clamps to upper inset");
            assertEquals(468, layout.panelTop(595, 120, 12), "side panel clamps to lower inset");
            assertEquals(175, layout.panelTop(235, 120, 12), "side panel follows its arrow's center");
        }
    }

    private static void testAnchorLayoutPlacement() {
        MenuBounds safe = new MenuBounds(0f, 80f, 1080f, 2200f);
        // Badge near lower half -> prefers above
        MenuBounds lowBadge = new MenuBounds(440f, 1500f, 640f, 1540f);
        MenuPlacementResult above = MenuAnchorLayout.INSTANCE.calculate(lowBadge, safe, 600, 420, 20, 24);
        assertTrue(above.getShowAbove(), "places menu above badge when room above exists");
        assertEquals(1060, above.getOffsetY(), "anchored 20px above badge");

        // Badge near top -> flips below
        MenuBounds topBadge = new MenuBounds(440f, 120f, 640f, 160f);
        MenuPlacementResult below = MenuAnchorLayout.INSTANCE.calculate(topBadge, safe, 600, 420, 20, 24);
        assertTrue(!below.getShowAbove(), "flips below badge when top space insufficient");
        assertEquals(180, below.getOffsetY(), "anchored 20px below badge");

        // Badge near left edge -> horizontally clamped inside safe margin
        MenuBounds edgeBadge = new MenuBounds(10f, 1500f, 90f, 1540f);
        MenuPlacementResult clamped = MenuAnchorLayout.INSTANCE.calculate(edgeBadge, safe, 600, 420, 20, 24);
        assertEquals(24, clamped.getOffsetX(), "clamped to left safe margin");
    }

    private static final class BadgePrefs implements SpatialBadgeBridge.Backend {
        final Map<String, Object> values = new HashMap<>();
        Consumer<String> listener;
        Runnable reply;
        int reads, writes;

        public Map<String, ?> snapshot() {
            reads++;
            return new HashMap<>(values);
        }
        public AutoCloseable registerListener(Consumer<String> callback) {
            listener = callback;
            return () -> listener = null;
        }
        public void writeAeState(Map<String, Object> state) {
            writes++;
            values.putAll(state);
            if (Boolean.TRUE.equals(state.get("ae_active"))) {
                assertTrue(listener != null, "listen before AE announces presence");
                listener.accept("ae_active");
                if (reply != null) reply.run();
            }
        }
        void publish(Map<String, Object> changes) {
            values.putAll(changes);
            changes.keySet().forEach(listener);
        }
    }

    private static void completePeriod(PlaybackSession s, PlaybackSession.Item item, long window) {
        var pass = s.planSelection(item, item.queueId, window);
        s.onSelectionCompleted(pass, item, item.queueId, window, List.of(Mode.LOSSLESS), Map.of(),
                PlaybackSession.ControlMode.AUTOMATIC, true, Mode.LOSSLESS,
                new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "", 44100, 16, 0, 2), "ok");
    }

    private static void testPeriodBoundaries() throws Exception {
        ClassLoader loader = MenuAndPlayerBadgeTest.class.getClassLoader();
        var runtime = (PluginContext) java.lang.reflect.Proxy.newProxyInstance(loader,
                new Class[]{PluginContext.class}, (p,m,a) -> null);
        var probe = (DolbyCapabilityManager.NativeProbe) java.lang.reflect.Proxy.newProxyInstance(loader,
                new Class[]{DolbyCapabilityManager.NativeProbe.class}, (p,m,a) -> null);
        var selection = new StreamSelection(runtime,Settings::defaults,DolbyCapabilityManager.forTesting(probe));
        var plugin = new QualityPlugin();
        var bound = QualityPlugin.class.getDeclaredField("selection"); bound.setAccessible(true);
        bound.set(plugin,selection);
        var subscription = QualityPlugin.class.getDeclaredField("networkSubscription");
        subscription.setAccessible(true); subscription.set(plugin,(AutoCloseable) () -> {});
        var network = QualityPlugin.class.getDeclaredMethod("networkChanged"); network.setAccessible(true);
        var field = StreamSelection.class.getDeclaredField("session"); field.setAccessible(true);
        var s = (PlaybackSession)field.get(selection);
        s.setConfiguration(true,true,true);
        s.setHostSwitchAvailability(true,null);
        var a = new PlaybackSession.Item(1,"101","A","",1,0,false);
        var b = new PlaybackSession.Item(2,"102","B","",1,0,false);
        var route = Settings.defaults().effective(Settings.Scene.WIFI);
        for (boolean sing : List.of(false,true)) {
            s.onExternalQueueReset();
            completePeriod(s,a,11); completePeriod(s,b,12);
            if (sing) {
                s.requestSingStereoMode(true,route);
                s.requestSingStereoMode(false,route);
            } else network.invoke(plugin);
            s.onPlaybackPositionEvent(2,b,0,false);
            assertTrue(!s.snapshot().stalePeriod && s.requestPolicyCorrection(s.snapshot().sessionId,2)==null,
                    "same stereo preload needs no corrective reload, sing=" + sing);
        }
        s.onExternalQueueReset(); completePeriod(s,a,11);
        s.onSelectionCompleted(s.planSelection(a,1,11),a,1,11,List.of(Mode.HIGH,Mode.LOSSLESS),Map.of(),
                PlaybackSession.ControlMode.AUTOMATIC,true,Mode.LOSSLESS,s.snapshot().selectedFormat,null);
        var manual = s.requestManualMode(s.snapshot().sessionId,Mode.HIGH);
        network.invoke(plugin);
        assertTrue(manual.needsHostReload && s.isReloadIdentityCurrent(manual)
                && s.snapshot().manualMode == Mode.HIGH,"network wake preserves pending manual change");
        s.onExternalQueueReset(); completePeriod(s,a,11);
        var wrong = s.planSelection(b,2,12);
        s.onPlaybackPositionEvent(2,new PlaybackSession.Item(2,"999","different","",1,0,false),0,false);
        assertTrue(!s.isSelectionPolicyCurrent(wrong),"queue id reused for different store");
        s.onExternalQueueReset(); completePeriod(s,a,11);
        var first = s.planSelection(b,2,12);
        var latest = s.planSelection(b,2,12);
        assertTrue(!s.isSelectionPolicyCurrent(first) && s.isSelectionPolicyCurrent(latest),"superseded pass");
        s.onPlaybackPositionEvent(2,b,0,false);
        s.onPlaybackPositionEvent(1,a,0,false);
        s.onPlaybackPositionEvent(2,b,0,false);
        assertTrue(!s.isSelectionPolicyCurrent(latest),"old pass cannot claim a replay");
        s.onExternalQueueReset(); completePeriod(s,a,11);
        var cold = s.planSelection(b,2,12);
        s.onPlaybackPositionEvent(2,b,0,false);
        completePeriod(s,b,13);
        assertTrue(!s.isSelectionPolicyCurrent(cold),"host-selected active window wins");
    }

    private static void testStartBridge() {
        var s = new PlaybackSession();
        s.setConfiguration(true, true, true);
        var a = new PlaybackSession.Item(8, "123", "A", "", 1, 0, false);
        var b = new PlaybackSession.Item(9, "456", "B", "", 1, 0, false);
        var c = new PlaybackSession.Item(10, "789", "C", "", 1, 0, false);
        var route = new Settings.Route(List.of(Mode.ATMOS, Mode.LOSSLESS, Mode.HIGH, Mode.HI_RES, Mode.EFFICIENT), 2);
        var cap = new CapabilityPolicyFacts(true, false, false, false, true, route);
        var prefs = new BadgePrefs();
        var log = new ArrayList<String>();
        try (var bridge = new SpatialBadgeBridge(prefs, () -> 80, event -> {}, log::add)) {
            bridge.start();
            completePeriod(s, a, 87);
            var snap = s.snapshot();
            completePeriod(s, b, 88);
            completePeriod(s, c, 89);
            assertTrue(s.isCurrent(snap) && s.snapshot().item == a, "preload never promoted or notified");
            assertTrue(s.startFacts(snap, "AUTO_DEFER", cap, -1, "").next() == null, "no queue proof");
            assertTrue(s.startFacts(snap, "AUTO_DEFER", cap, 9, "789").next() == null, "wrong target");
            var facts = s.startFacts(snap, "AUTO_DEFER", cap, 9, "456");
            var plans = bridge.plans(facts);
            assertTrue(plans.commit().isEmpty() && plans.prepare().endsWith(":9:88:456"), "stereo A prepares B before C");
            var out = new SpatialBadgeBridge.AeOutboundState(true,false,false,false,false,
                    snap.sessionId, a, "AUTO_DEFER", 0, plans);
            bridge.publishAeState(out);
            assertEquals(1, prefs.values.get("ae_start_version"), "exact Int version");
            assertEquals(prefs.values.get("ae_seq"), prefs.values.get("ae_start_seq"), "transaction seq");
            assertEquals(Boolean.FALSE, prefs.values.get("ae_owns_variants"), "variant hooks alone cannot claim capability ownership");
            int writes = prefs.writes;
            prefs.publish(Map.of("se_pid",80,"se_version",2,"se_ready",true,"se_seq",5L,
                    "se_start_version",1,"se_start_seq",5L,"se_buffered_plan",plans.prepare()));
            assertTrue(log.stream().anyMatch(v -> v.contains("buffered")), "buffered while not active");
            bridge.publishAeState(out);
            assertEquals(writes, prefs.writes, "receipts never trigger publication");
            s.onPlaybackPositionEvent(9, b, 0, false);
            var now = s.snapshot();
            var promoted = bridge.plans(s.startFacts(now, "AUTO_PREFER", cap, -1, ""));
            assertEquals(plans.prepare(), promoted.commit(), "promote without READY, even on stereo host");
            bridge.publishAeState(new SpatialBadgeBridge.AeOutboundState(true,false,false,false,false,
                    now.sessionId,b,"AUTO_PREFER",0,promoted));
            assertEquals("",prefs.values.get("ae_prepare_plan"),"consumed");
            prefs.publish(Map.of("se_active",true,"se_seq",6L,"se_start_seq",6,"se_ready_plan",promoted.commit()));
            assertTrue(log.stream().noneMatch(v -> v.contains(" ready ")), "wrong seq type");
            prefs.publish(Map.of("se_seq",7L,"se_start_seq",7L,"se_ready_plan",promoted.commit()+"0"));
            assertTrue(log.stream().noneMatch(v -> v.contains(" ready ")), "wrong plan");
            prefs.publish(Map.of("se_seq",8L,"se_start_seq",8L,"se_ready_plan",promoted.commit()));
            assertTrue(log.stream().anyMatch(v -> v.contains(" ready ")), "matching receipt");
            for (String policy : List.of("SING_BLOCKED","NATIVE_BYPASS","MANUAL_STEREO")) {
                var stopped = bridge.plans(s.startFacts(now,policy,cap,10,"789"));
                assertTrue(stopped.prepare().isEmpty() && stopped.commit().isEmpty(), "blocked " + policy);
            }
            s.onPlaybackPositionEvent(9,b,0,false);
            var repeated = bridge.plans(s.startFacts(s.snapshot(),"AUTO_PREFER",cap,-1,""));
            assertTrue(!repeated.commit().equals(promoted.commit()) && !repeated.commit().isEmpty(),"repeat identity");
            var pin = s.snapshot();
            for (var disabled : List.of(new CapabilityPolicyFacts(true,false,false,false,false,route),
                    new CapabilityPolicyFacts(true,true,false,true,false,route))) {
                var blocked = bridge.plans(s.startFacts(pin,"MANUAL_ATMOS",disabled,10,"789"));
                assertTrue(blocked.prepare().isEmpty() && blocked.commit().isEmpty(), "native and USB veto");
            }
            var stereoFirst = new CapabilityPolicyFacts(true,false,false,false,true,
                    new Settings.Route(List.of(Mode.LOSSLESS, Mode.ATMOS, Mode.HIGH, Mode.HI_RES, Mode.EFFICIENT), 2));
            assertTrue(s.startFacts(pin,"AUTO_DEFER",stereoFirst,10,"789").next() == null,
                    "lossless outranks spatial for the prepared item");
            var download = new PlaybackSession.Item(11,"999","D","",1,1,true);
            completePeriod(s,download,91);
            assertTrue(s.startFacts(pin,"AUTO_DEFER",cap,11,"999").next() == null,"no automatic download takeover");
            var old = s.planSelection(c, 10, 90);
            s.onExternalQueueReset();
            assertTrue(!s.isSelectionPolicyCurrent(old), "discard late pre-reset pass");
            assertTrue(!s.planSelection(c,10,90,false,false).activeSession, "cold preload cannot bootstrap");
            s.onPlaybackPositionEvent(10,c,0,false);
            var cold = bridge.plans(s.startFacts(s.snapshot(),"AUTO_PREFER",cap,-1,""));
            assertTrue(cold.commit().matches("[0-9]+:10:[0-9]+:789"),"unknown window cold start");
            bridge.publishAeState(new SpatialBadgeBridge.AeOutboundState(true,false,false,false,false,
                    s.snapshot().sessionId,c,"AUTO_PREFER",0,cold));
            completePeriod(s,c,93);
            var confirmed = bridge.plans(s.startFacts(s.snapshot(),"AUTO_PREFER",cap,-1,""));
            assertEquals(cold.commit(),confirmed.commit(),"late window does not restart a cold authorization");
            var coldSnap = s.snapshot();
            s.onPlayerStateChanged(false,3);
            assertTrue(s.isCurrent(coldSnap),"pause preserves current authorization");
            s.onPlayerStopped(true);
            assertTrue(s.startFacts(coldSnap,"AUTO_PREFER",cap,9,"456") == SpatialStartReducer.Facts.OFF,
                    "late callback after release");
            bridge.publishAeState(new SpatialBadgeBridge.AeOutboundState(true,false,false,false,false,
                    99,new PlaybackSession.Item(10,"bad","C","",1,0,false),"AUTO_PREFER",0));
            assertTrue(prefs.values.get("ae_start_version") == null && "".equals(prefs.values.get("ae_commit_plan")),
                    "unrepresentable authorization falls back to v2");
        }
        assertEquals("", prefs.values.get("ae_commit_plan"), "close cancels");
        assertEquals(false, prefs.values.get("ae_owns_variants"), "close yields");
    }

    private static void testCompanionV2() {
        testStartBridge();
        var prefs = new BadgePrefs();
        prefs.values.put("ae_cmd_seq", 15L);
        var events = new ArrayList<SpatialBadgeBridge.ExternalSpatialState>();
        try (var bridge = new SpatialBadgeBridge(prefs, () -> 80, events::add)) {
            bridge.start();
            assertEquals(15L, bridge.commands.get(), "continue command sequence");
            assertEquals("FOLLOW_NATIVE", prefs.values.get("ae_policy"), "no modules still linked");
            assertEquals(0L, prefs.values.get("ae_session_id"), "no session");
            assertEquals(-1L, prefs.values.get("ae_queue_id"), "no queue");
            assertEquals("", prefs.values.get("ae_track_id"), "empty Adam ID");
            var item = new PlaybackSession.Item(36, "888", "Song", "", 1, 1, true);
            var out = new SpatialBadgeBridge.AeOutboundState(true, true, false, true, true, 10, item,
                    "MANUAL_ATMOS", 16L);
            bridge.publishAeState(out);
            bridge.publishAeState(out);
            assertEquals(2, prefs.writes, "deduplicate identical AE payloads");
            assertEquals(20, prefs.values.size(), "all AE keys in one edit");
            assertEquals(10L, prefs.values.get("ae_session_id"), "session ID long");
            assertEquals(36L, prefs.values.get("ae_queue_id"), "queue ID long");
            assertEquals("888", prefs.values.get("ae_track_id"), "Adam ID");
            assertEquals("MANUAL_ATMOS", prefs.values.get("ae_policy"), "manual policy");
            for (String key : List.of("quality_enabled", "menu_enabled", "usb_exclusive", "toast_enabled", "downloaded"))
                assertEquals(true, prefs.values.get("ae_" + key), "AE flag " + key);
            assertEquals(false, prefs.values.get("ae_sing_active"), "Sing inactive");
            bridge.publishAeState(new SpatialBadgeBridge.AeOutboundState(true, true, false, true, true, 10, item,
                    "MANUAL_ATMOS", 17L));
            assertEquals(3, prefs.writes, "repeat command forces commit");
            bridge.publishAeState(new SpatialBadgeBridge.AeOutboundState(true, true, false, false, true, 10, item,
                    "MANUAL_ATMOS", 17L));
            assertEquals(false, prefs.values.get("ae_usb_exclusive"), "USB unplug");
            assertEquals(17L, prefs.values.get("ae_cmd_seq"), "USB does not issue a command");
            var published = Map.<String,Object>ofEntries(
                    Map.entry("se_version", 2), Map.entry("se_pid", 81), Map.entry("se_ready", true),
                    Map.entry("se_native_dolby", "UNSUPPORTED"), Map.entry("se_can_takeover", true),
                    Map.entry("se_unavailable_reason", "测试"), Map.entry("se_probe_track_id", "888"),
                    Map.entry("se_probe_status", "AVAILABLE"), Map.entry("se_probe_bitrate", 768000),
                    Map.entry("se_phase", "ACTIVE"), Map.entry("se_active_track_id", "888"), Map.entry("se_active", true),
                    Map.entry("se_codec", "Dolby Atmos"), Map.entry("se_sample_rate", 48000),
                    Map.entry("se_engine", "Rosella"), Map.entry("se_source_note", "SE · Rosella"),
                    Map.entry("se_error", "测试失败"), Map.entry("se_ack_cmd_seq", 17L), Map.entry("se_seq", 90L));
            prefs.publish(published);
            assertTrue(events.isEmpty(), "foreign PID v2 blocked");
            prefs.publish(Map.of("se_pid", 80, "se_seq", 91L));
            prefs.publish(Map.of("se_seq", 92L));
            assertEquals(1, events.size(), "one immutable SE update");
            var se = events.get(0);
            assertTrue(se.activeFor("888") && !se.activeFor("777") && se.version == 2 && se.ready && se.canTakeover
                    && se.ackCmdSeq == 17L && se.seq == 91L && se.probed("888", "AVAILABLE")
                    && se.probeBitrate == 768000 && se.phase.equals("ACTIVE") && se.error.equals("测试失败")
                    && se.nativeDolby.equals("UNSUPPORTED") && se.unavailableReason.equals("测试")
                    && se.sourceNote.equals("SE · Rosella") && se.engine.equals("Rosella"), "SE v2 telemetry");
            assertTrue(!se.usbSpatialEnabled, "SE v2 missing new key defaults to false");
            var ann = new PlaybackNotifications.SpatialAnnouncements();
            assertTrue(ann.update(out, se) == null && !ann.suppressClock(), "old SE USB leaves stereo visible");
            prefs.publish(Map.of("se_usb_spatial_enabled", true));
            var disabled = se;
            se = bridge.currentState();
            assertTrue(se.usbSpatialEnabled && !disabled.equals(se) && events.size() == 2, "USB toggle alone dispatched");
            prefs.publish(Map.of("se_usb_spatial_enabled", false));
            assertTrue(!bridge.currentState().usbSpatialEnabled && events.size() == 3, "v2 false dispatched");
            prefs.publish(Map.of("se_usb_spatial_enabled", true));
            assertEquals("正在播放：空间音频 · Dolby Atmos · 48000 Hz（SpatialEnhancer）", ann.update(out, se), "SE announcement");
            assertTrue(ann.suppressClock() && ann.update(out, se) == null, "no duplicate AAC or Atmos");
            var nextPlay = new SpatialBadgeBridge.AeOutboundState(true, true, false, true, true, 11,
                    new PlaybackSession.Item(37, "888", "", "", 1, 0, false), "AUTO_PREFER", 17L);
            assertTrue(ann.update(nextPlay, se) != null && ann.update(nextPlay, se) == null, "next queue gets its own announcement");
            var session = new PlaybackSession();
            session.setConfiguration(true, true, true);
            var fmt = new PlaybackSession.FormatInfo(Mode.HIGH, "audio/mp4a-latm", "mp4a", 44100, 0, 256000, 2);
            var plan = session.planSelection(item, 36, 1);
            session.onSelectionCompleted(plan, item, 36, 1, List.of(Mode.HIGH, Mode.ATMOS), Map.of(Mode.HIGH, fmt),
                    PlaybackSession.ControlMode.NATIVE, false, null, fmt, null);
            session.onAudioInputFormatChanged(36, fmt);
            var order = List.of(Mode.ATMOS, Mode.HIGH);
            var menu = MenuIntegration.adaptSessionSnapshot(session.snapshot(), false, se, order);
            try (var mgr = DolbyCapabilityManager.forTesting(new DolbyCapabilityManager.ReflectiveHostProbe(MenuAndPlayerBadgeTest.class.getClassLoader()))) {
                var nativePacket = new java.util.HashMap<String,Object>(published);
                nativePacket.put("se_native_dolby", "SUPPORTED");
                var raw = SpatialBadgeBridge.ExternalSpatialState.read(nativePacket, 81);
                mgr.updateSpatial(raw);
                mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL);
                var blocked = MenuIntegration.adaptSessionSnapshot(session.snapshot(), mgr.currentSnapshot(), raw, order);
                var row = blocked.orderedCandidates.get(0);
                assertTrue(!row.available && !row.selected && row.subtitle.contains("USB 独占")
                        && blocked.orderedCandidates.get(1).selected, "stale active SE disabled under USB block");
                mgr.updateUsb(true, UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK);
                var system = MenuIntegration.adaptSessionSnapshot(session.snapshot(), mgr.currentSnapshot(), raw, order);
                assertTrue(system.orderedCandidates.get(1).available && !system.orderedCandidates.get(1).subtitle.contains("SpatialEnhancer"),
                        "native Atmos available for Android");
                nativePacket.put("se_usb_spatial_enabled", true);
                var allowed = SpatialBadgeBridge.ExternalSpatialState.read(nativePacket, 81);
                mgr.updateSpatial(allowed);
                var soft = MenuIntegration.adaptSessionSnapshot(session.snapshot(), mgr.currentSnapshot(), allowed, order);
                assertTrue(soft.orderedCandidates.get(0).available && soft.orderedCandidates.get(0).selected
                        && soft.orderedCandidates.get(0).subtitle.contains("SpatialEnhancer"), "USB SE takes native device menu");
            }
            var atmos = menu.orderedCandidates.get(0);
            assertEquals(2, menu.orderedCandidates.size(), "only one Atmos choice");
            assertTrue(atmos.id.equals("ATMOS") && atmos.available && atmos.selected && "当前".equals(atmos.badgeTag)
                    && menu.takeoverState.canExitForCurrentPlay(), "Atmos prioritized");
            assertEquals("48 kHz · Dolby Atmos · 768 kb/s · SpatialEnhancer", atmos.subtitle, "SE bitrate");
            var local = menu.orderedCandidates.get(1);
            assertTrue(!local.selected && local.badgeTag == null && local.title.equals("本地曲目"), "clock not highlighted");
            prefs.publish(Map.of("se_active", false, "se_phase", "RESOLVING", "se_probe_bitrate", 0));
            var resolving = bridge.currentState();
            assertTrue(ann.update(out, resolving) == null && ann.suppressClock(), "suppress startup clock");
            session.requestSpatial(session.snapshot().sessionId, resolving);
            menu = MenuIntegration.adaptSessionSnapshot(session.snapshot(), false, resolving, order);
            assertEquals("切换中", menu.orderedCandidates.get(0).badgeTag, "pending command highlight");
            assertEquals("48 kHz · Dolby Atmos · SpatialEnhancer", menu.orderedCandidates.get(0).subtitle, "unknown bitrate");
            session.acknowledgeSpatial(se);
            menu = MenuIntegration.adaptSessionSnapshot(session.snapshot(), false, se, order);
            assertEquals("本次手动", menu.orderedCandidates.get(0).badgeTag, "confirmed command highlight");
            assertTrue(menu.takeoverState.canExitForCurrentPlay(), "manual SE offers restore default");
            prefs.publish(Map.of("se_active", false, "se_phase", "FAILED", "se_error", "连接中断"));
            assertEquals("连接中断", session.acknowledgeSpatial(bridge.currentState()), "failure after active rolls back");
            assertTrue(session.snapshot().manualMode == null && !session.snapshot().switching, "late failure clears manual override");
            session.requestSpatial(session.snapshot().sessionId, resolving);
            session.requestManualMode(session.snapshot().sessionId, Mode.HIGH);
            menu = MenuIntegration.adaptSessionSnapshot(session.snapshot(), false, resolving, order);
            assertTrue(menu.takeoverState.canExitForCurrentPlay() && menu.orderedCandidates.get(1).selected,
                    "manual stereo after SE still offers default");
            var lateSession = new PlaybackSession();
            lateSession.setConfiguration(true, false, true);
            lateSession.onPlaybackPositionEvent(36, item, 1, false);
            var late = MenuIntegration.adaptSessionSnapshot(lateSession.snapshot(), false, se, order);
            assertTrue(late.canSwitchTrack && late.orderedCandidates.get(1).id.equals("LOCAL"),
                    "local handback available even before format discovery");
            session.requestSingStereoMode(true, null);
            menu = MenuIntegration.adaptSessionSnapshot(session.snapshot(), false, resolving, order);
            assertTrue(!menu.orderedCandidates.get(0).available && "人声分离中".equals(menu.orderedCandidates.get(0).badgeTag),
                    "Sing blocks manual Atmos");
            prefs.publish(Map.of("se_probe_track_id", "777", "se_phase", "FAILED"));
            menu = MenuIntegration.adaptSessionSnapshot(session.snapshot(), false, bridge.currentState(), order);
            assertEquals(1, menu.orderedCandidates.size(), "wrong song probe ignored");
            ann.update(out, bridge.currentState());
            assertTrue(!ann.suppressClock(), "failed takeover releases clock");
            prefs.publish(Map.of("se_version", 1, "se_active", true));
            assertTrue(!bridge.currentState().ready && !bridge.currentState().usbSpatialEnabled && bridge.currentState().active, "v1 ignores stale v2 flags");
        }
        assertTrue(prefs.listener == null && Boolean.FALSE.equals(prefs.values.get("ae_active")), "closed companion");
    }

    private static void testSpatialBadgeLinkage() throws Exception {
        assertEquals("ampp_spatial_badge_bridge_v1", SpatialBadgeBridge.PREFS_NAME, "SE preferences name");
        BadgePrefs prefs = new BadgePrefs();
        prefs.values.putAll(Map.of("se_active", true, "se_version", 1, "se_pid", 41, "ae_seq", 8L));
        var inactive = SpatialBadgeBridge.ExternalSpatialState.INACTIVE;
        List<SpatialBadgeBridge.ExternalSpatialState> events = new ArrayList<>();
        var bridge = new SpatialBadgeBridge(prefs, () -> 42, events::add);
        bridge.start();
        bridge.start();
        assertEquals(1, prefs.writes, "announce once");
        assertEquals(2, prefs.values.get("ae_version"), "AE protocol");
        assertEquals(42, prefs.values.get("ae_pid"), "AE PID");
        assertEquals(true, prefs.values.get("ae_active"), "AE active without menu");
        assertEquals(9L, prefs.values.get("ae_seq"), "advance persisted sequence");
        assertEquals(inactive, bridge.currentState(), "stale SE pid");
        int reads = prefs.reads;
        prefs.listener.accept("ae_seq");
        prefs.listener.accept("other");
        assertEquals(reads, prefs.reads, "ignore own and unrelated notifications");
        prefs.publish(Map.of("se_pid", 42, "se_version", 3));
        assertTrue(events.isEmpty(), "unsupported protocol and stale PID ignored");
        String note = "SpatialEnhancer · joc-core · Rosella";
        prefs.publish(Map.of("se_version", 1, "se_engine", "Rosella", "se_source_note", note, "se_seq", 1L));
        prefs.publish(Map.of("se_seq", 2L));
        assertEquals(1, events.size(), "one refresh per distinct payload");
        var active = events.get(0);
        MenuRenderedFormat atmos = active.toRenderedFormat(37);
        assertTrue(atmos.active && atmos.tier == MenuQualityTier.ATMOS, "active Atmos");
        assertEquals("Dolby Atmos", atmos.codec, "default codec");
        assertEquals(48000, atmos.sampleRateHz, "default rate");
        assertEquals(note, atmos.sourceNote, "render engine source");
        assertTrue(atmos.getShowSpatialHeader() && !activeFormat(MenuQualityTier.HIGH).getShowSpatialHeader(),
                "long-press shows SE details without expanding ordinary menus");
        var policy = PlayerBadgePolicy.INSTANCE;
        var off = MenuConfig.defaults();
        assertEquals(PlayerBadgeVisualMode.EXTENDED_DOLBY, policy.resolveVisualMode(off, atmos, false, true),
                "external Atmos works with extended badge disabled");
        assertEquals(PlayerBadgeVisualMode.SING_AVOIDANCE, policy.resolveVisualMode(off, atmos, true, true),
                "Sing outranks external Atmos");
        assertEquals(PlayerBadgeVisualMode.NATIVE_UNMODIFIED, policy.resolveVisualMode(off, atmos, false, false),
                "ordinary Atmos still obeys switch");
        var raw = new MenuRenderedFormat(MenuQualityTier.EFFICIENT, "HE-AAC", 44100, 0, 64000,
                null, null, null, 37L, true);
        assertEquals(PlayerBadgeVisualMode.NATIVE_UNMODIFIED, policy.resolveVisualMode(off, raw, false, true),
                "external flag alone cannot relabel AAC");
        var tracks = List.of(new MenuTrackCandidate("high", MenuQualityTier.HIGH, "AAC", "256 kb/s",
                44100, 0, 256000, "aac", true, true, null));
        var control = new MenuTakeoverState(true, false, false, null, "automatic");
        var base = new MenuPlaybackSnapshot(raw, tracks, control, false, "busy", 64L);
        var effective = MenuIntegration.applyExternalBadgeOverride(base, active);
        assertEquals(atmos, effective.renderedFormat, "replace HE-AAC, retain queue ID");
        assertEquals(tracks, effective.orderedCandidates, "preserve candidate tracks");
        assertTrue(effective.takeoverState == control && !effective.canSwitchTrack
                && "busy".equals(effective.switchUnavailableReason) && effective.sessionId == 64L,
                "preserve session, takeover and switch availability");
        assertTrue(MenuIntegration.applyExternalBadgeOverride(base, inactive) == base, "no override identity");
        var empty = MenuIntegration.applyExternalBadgeOverride(MenuPlaybackSnapshot.empty(), active);
        assertTrue(empty.renderedFormat.active && empty.renderedFormat.tier == MenuQualityTier.ATMOS
                && empty.orderedCandidates.isEmpty() && !empty.canSwitchTrack, "badge-only snapshot");
        prefs.publish(Map.of("se_engine", "Apple Spatial"));
        assertEquals("Apple Spatial", events.get(1).engine, "engine-only change published");
        prefs.publish(Map.of("se_codec", "Dolby Atmos", "se_sample_rate", 48000, "se_active", false));
        assertEquals(List.of(active, events.get(1), inactive), events, "SE stop dispatches inactive once");
        prefs.values.put("se_active", true);
        prefs.listener.accept(null);
        assertEquals(4, events.size(), "null notification rereads state");
        var late = prefs.listener;
        bridge.close();
        bridge.close();
        late.accept("se_active");
        assertTrue(prefs.listener == null && prefs.writes == 2 && events.size() == 4, "unsubscribe and ignore late calls");
        assertEquals(false, prefs.values.get("ae_active"), "AE close announcement");
        assertEquals(10L, prefs.values.get("ae_seq"), "close sequence");
        assertEquals(true, prefs.values.get("se_active"), "SE namespace untouched");
        events.clear();
        try (var restart = new SpatialBadgeBridge(prefs, () -> 42, events::add)) {
            restart.start();
            assertEquals(1, events.size(), "initial read when SE was already active");
        }
        events.clear();
        prefs.values.clear();
        prefs.reply = () -> prefs.publish(Map.of("se_version", 1, "se_pid", 42, "se_active", true,
                "se_sample_rate", 96000, "se_engine", "Speaker 2.0"));
        try (var reply = new SpatialBadgeBridge(prefs, () -> 42, events::add)) {
            reply.start();
            assertTrue(events.size() == 1 && events.get(0).sampleRateHz == 96000, "synchronous reply plus read deduped");
        }
    }

    private static void testMenuIntegrationLifecycleWithNonExclusiveObserve() throws Exception {
        // Build an in-memory host ClassLoader with fake 1626 classes (q8.pb, q8.qb, Y0, e1) to verify
        // MenuIntegration.install uses observe (never exclusive hook) and wires close() cleanly.
        AtomicInteger observeCount = new AtomicInteger();
        AtomicInteger exclusiveHookCount = new AtomicInteger();
        AtomicBoolean regClosed = new AtomicBoolean();
        List<Runnable> closeCallbacks = new ArrayList<>();

        ClassLoader fakeHostLoader = FakeHostClasses.buildClassLoader();
        PluginContext fakeContext = new PluginContext() {
            @Override public Application getApplication() { return null; }
            @Override public ClassLoader getHostClassLoader() { return fakeHostLoader; }
            @Override public String getHostPackageName() { return "com.apple.android.music"; }
            @Override public String getHostVersionName() { return "7.0.3"; }
            @Override public long getHostVersionCode() { return 1626L; }
            @Override public File getDataDirectory() { return new File("."); }
            @Override public File getCacheDirectory() { return new File("."); }
            @Override public InputStream openAsset(String path) { return null; }
            @Override public void log(String message, Throwable error) { }
            @Override public void onClose(Runnable cleanup) { closeCallbacks.add(cleanup); }
            @Override public PluginRegistration claimResource(String key, boolean exclusive) { return () -> {}; }
            @Override public PluginHooks getHooks() {
                return new TestPluginHooks() {
                    @Override public PluginRegistration observe(Executable target, PluginObserver callback) {
                        observeCount.incrementAndGet();
                        assertEquals("q8.qb", target.getDeclaringClass().getName(), "observes q8.qb");
                        assertEquals("l", target.getName(), "observes q8.qb.l()");
                        return () -> regClosed.set(true);
                    }
                    @Override public PluginRegistration hook(Executable target, boolean exclusive, PluginHook callback) {
                        if (exclusive) exclusiveHookCount.incrementAndGet();
                        return () -> {};
                    }
                };
            }
        };

        MenuPlaybackSnapshot initial = new MenuPlaybackSnapshot(
                activeFormat(MenuQualityTier.HIGH),
                Collections.singletonList(new MenuTrackCandidate(
                        "high-aac", MenuQualityTier.HIGH, "高质量", "256 kb/s AAC", 44100, 0, 256000, "aac", true, true, null)),
                new MenuTakeoverState(true, false, false, null, "自动接管生效中"),
                true, null);

        MenuIntegration integration = MenuIntegration.install(
                fakeContext,
                MenuConfig.defaults(),
                () -> initial,
                new MenuActionDelegate() {
                    @Override public MenuActionResult onSelectCandidate(long sessionId, MenuTrackCandidate c) {
                        return MenuActionResult.accepted("selected", initial);
                    }
                    @Override public MenuActionResult onExitTakeoverForCurrentPlay(long sessionId) {
                        return MenuActionResult.accepted("exited", initial);
                    }
                });

        assertEquals(1, observeCount.get(), "registered exactly 1 non-exclusive observer");
        assertEquals(0, exclusiveHookCount.get(), "zero exclusive hooks registered (coexists with media-plugin)");
        assertEquals(1, closeCallbacks.size(), "auto-wired cleanup to context.onClose");
        assertEquals(MenuConfig.defaults(), integration.getConfig(), "initial config stored");
        assertEquals(initial, integration.getSnapshot(), "initial snapshot pulled from dataProvider");

        var active = SpatialBadgeBridge.ExternalSpatialState.read(
                Map.of("se_version", 1, "se_pid", 7, "se_active", true), 7);
        var inactive = SpatialBadgeBridge.ExternalSpatialState.INACTIVE;
        integration.updateExternalSpatialBadge(active);
        integration.refresh();
        assertEquals(MenuQualityTier.ATMOS, integration.getSnapshot().renderedFormat.tier, "provider refresh stays Atmos");
        var latest = new MenuPlaybackSnapshot(new MenuRenderedFormat(MenuQualityTier.HIGH, "AAC", 44100,
                0, 256000, null, null, null, 99L, true), initial.orderedCandidates, initial.takeoverState, true, null, 42L);
        integration.updateSnapshot(latest);
        assertEquals(active.toRenderedFormat(99L), integration.getSnapshot().renderedFormat, "new AAC callback stays Atmos");
        integration.updateExternalSpatialBadge(inactive);
        assertTrue(integration.getSnapshot() == latest, "immediate restoration of latest AAC");
        assertTrue(!regClosed.get(), "observer active before close");
        closeCallbacks.get(0).run();
        assertTrue(regClosed.get(), "observer closed");
        try (var unavailable = new SpatialBadgeBridge(fakeContext, state -> { throw new AssertionError(); })) {
            unavailable.start();
            assertEquals(inactive, unavailable.currentState(), "null application is harmless");
        }

        // Simulate a loaded plugin with every AE feature disabled, without Android AtomicFile.
        QualityPlugin plugin = new QualityPlugin();
        var runtime = QualityPlugin.class.getDeclaredField("runtime");
        runtime.setAccessible(true);
        runtime.set(plugin, fakeContext);
        var menu = QualityPlugin.class.getDeclaredField("menu");
        menu.setAccessible(true);
        regClosed.set(false);
        plugin.onExternalSpatialBadgeChanged(active);
        var temporary = (MenuIntegration) menu.get(plugin);
        assertTrue(temporary != null && temporary.getSnapshot().renderedFormat.active
                && temporary.getConfig().equals(MenuConfig.defaults()), "temporary badge, no menus");
        temporary.refresh();
        temporary.updateExternalSpatialBadge(inactive);
        assertEquals(MenuPlaybackSnapshot.empty(), temporary.getSnapshot(), "refresh never feeds override back into base");
        temporary.updateExternalSpatialBadge(active);
        assertEquals(2, observeCount.get(), "only one additional binder hook");
        for (String name : List.of("selection", "lyricsControls")) {
            var field = QualityPlugin.class.getDeclaredField(name);
            field.setAccessible(true);
            assertTrue(field.get(plugin) == null, "badge-only mode leaves " + name + " alone");
        }
        plugin.onExternalSpatialBadgeChanged(inactive);
        assertTrue(menu.get(plugin) == null && regClosed.get() && !SingBadgeState.getHasActiveBadgeBinder(),
                "deactivation unloads temporary binder and Sing ownership");
    }

    /**
     * Loads minimal bytecode stubs for q8.pb, q8.qb, com.apple.android.music.player.Y0, and e1
     * compiled dynamically into a temporary directory by run_menu_tests.py.
     */
    private static final class FakeHostClasses {
        static ClassLoader buildClassLoader() {
            return MenuAndPlayerBadgeTest.class.getClassLoader();
        }
    }
}
