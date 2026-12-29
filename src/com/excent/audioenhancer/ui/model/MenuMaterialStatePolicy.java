package com.excent.audioenhancer.ui.model;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure level-triggered policy for audio-quality menu surface material resolution, Kifranei
 * settings JSON parsing, and host Backdrop Kotlin {@code $default} bitmask / ABI signature checks.
 *
 * <p>100% pure JVM domain logic (zero Android, Compose, Handler, Thread, or reflection references;
 * zero mutable fields).
 */
public final class MenuMaterialStatePolicy {
    public static final int DEFAULT_PANEL_BLUR_DP = 4;
    public static final int MAX_PANEL_BLUR_DP = 24;
    public static final int DEFAULT_DIFFUSION_PERCENT = 50;
    public static final int MIN_GLASS_SDK_INT = 33;

    private static final Pattern PLAYER_GLASS_PATTERN = boolPattern("player_glass");
    private static final Pattern[] LEGACY_GLASS_PATTERNS = {
        boolPattern("quality_glass"),
        boolPattern("more_glass"),
        boolPattern("confirmation_glass"),
        boolPattern("sleep_glass"),
    };
    private static final Pattern POPUP_STYLE_PATTERN =
            Pattern.compile("\"popup_glass_style\"\\s*:\\s*\"([^\"]+)\"");

    private MenuMaterialStatePolicy() {}

    /** Pure material tier corresponding to {@code MenuMaterialTier}. */
    public enum Tier {
        AMPP_BOTTOM_BAR_GLASS,
        MIUIX_MENU,
        APPLE_MUSIC_BOTTOM_BAR,
        UNAVAILABLE
    }

    /** Pure popup glass style corresponding to Kifranei {@code PopupGlassStyle}. */
    public enum KifraneiStyle {
        BOTTOM_BAR("bottom_bar"),
        MORE_MENU("more_menu"),
        NO_FROST("no_frost");

        private final String key;

        KifraneiStyle(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }

        public static KifraneiStyle fromKey(String rawKey) {
            if (rawKey != null) {
                String trimmed = rawKey.trim();
                for (KifraneiStyle value : values()) {
                    if (value.key.equalsIgnoreCase(trimmed)) {
                        return value;
                    }
                }
            }
            return BOTTOM_BAR;
        }
    }

    /** Immutable capability probe inputs for deterministic material-tier resolution. */
    public record Probe(
            int sdkInt,
            boolean hardwareAccelerated,
            boolean amppGlassEnabledInPrefs,
            boolean amppGlassRuntimeHealthy,
            boolean amppBackdropAvailable,
            int amppPanelBlurDp,
            boolean miuixAvailable,
            Integer appleMusicBottomBarColor,
            boolean liquidGlassMenuEnabled,
            int amppDiffusionPercent,
            boolean amppClearMaterial,
            KifraneiStyle kifraneiPopupGlassStyle) {}

    /** Immutable resolved material decision. */
    public record Decision(
            Tier tier,
            int panelBlurDp,
            Integer appleMusicSurfaceColor,
            String reason,
            int diffusionPercent,
            boolean clearMaterial,
            KifraneiStyle kifraneiPopupGlassStyle) {}

    /**
     * Resolves menu surface material strictly in priority order:
     * <ol>
     *   <li>When liquid glass menu is OFF: Apple Music native bottom bar (or UNAVAILABLE).</li>
     *   <li>When liquid glass menu is ON:
     *     <ol>
     *       <li>Kifranei popup glass style if active and host backdrop is available</li>
     *       <li>AM++ native liquid glass (Regular or Clear)</li>
     *       <li>Miuix menu material</li>
     *       <li>Apple Music native bottom bar</li>
     *     </ol>
     *   </li>
     * </ol>
     */
    public static Decision resolve(Probe probe) {
        if (probe == null) {
            return new Decision(
                    Tier.UNAVAILABLE,
                    0,
                    null,
                    "Material probe missing",
                    DEFAULT_DIFFUSION_PERCENT,
                    false,
                    null);
        }
        if (!probe.liquidGlassMenuEnabled()) {
            if (probe.appleMusicBottomBarColor() != null) {
                return new Decision(
                        Tier.APPLE_MUSIC_BOTTOM_BAR,
                        0,
                        probe.appleMusicBottomBarColor(),
                        "Liquid glass menu disabled; using Apple Music native style",
                        DEFAULT_DIFFUSION_PERCENT,
                        false,
                        null);
            }
            return new Decision(
                    Tier.UNAVAILABLE,
                    0,
                    null,
                    "Liquid glass menu disabled and Apple Music native surface color unresolved",
                    DEFAULT_DIFFUSION_PERCENT,
                    false,
                    null);
        }

        // Priority 1a: Kifranei media plugin popup glass style takes precedence when active.
        if (probe.sdkInt() >= MIN_GLASS_SDK_INT
                && probe.hardwareAccelerated()
                && probe.kifraneiPopupGlassStyle() != null
                && probe.amppBackdropAvailable()) {
            KifraneiStyle style = probe.kifraneiPopupGlassStyle();
            return new Decision(
                    Tier.AMPP_BOTTOM_BAR_GLASS,
                    clamp(probe.amppPanelBlurDp(), 0, MAX_PANEL_BLUR_DP),
                    probe.appleMusicBottomBarColor(),
                    "Kifranei popup liquid glass (" + style.key() + ")",
                    clamp(probe.amppDiffusionPercent(), 0, 100),
                    style == KifraneiStyle.NO_FROST,
                    style);
        }

        // Priority 1b: AM++ native liquid glass (Regular or Clear material style).
        if (probe.sdkInt() >= MIN_GLASS_SDK_INT
                && probe.hardwareAccelerated()
                && probe.amppGlassEnabledInPrefs()
                && probe.amppGlassRuntimeHealthy()
                && probe.amppBackdropAvailable()) {
            String styleLabel = probe.amppClearMaterial() ? "clear" : "regular";
            return new Decision(
                    Tier.AMPP_BOTTOM_BAR_GLASS,
                    clamp(probe.amppPanelBlurDp(), 0, MAX_PANEL_BLUR_DP),
                    probe.appleMusicBottomBarColor(),
                    "AM++ bottom-bar liquid glass (" + styleLabel + ")",
                    clamp(probe.amppDiffusionPercent(), 0, 100),
                    probe.amppClearMaterial(),
                    null);
        }

        if (probe.miuixAvailable()) {
            return new Decision(
                    Tier.MIUIX_MENU,
                    0,
                    probe.appleMusicBottomBarColor(),
                    "Miuix menu surfaceContainer material",
                    DEFAULT_DIFFUSION_PERCENT,
                    false,
                    null);
        }

        if (probe.appleMusicBottomBarColor() != null) {
            return new Decision(
                    Tier.APPLE_MUSIC_BOTTOM_BAR,
                    0,
                    probe.appleMusicBottomBarColor(),
                    "Apple Music native bottom bar surface",
                    DEFAULT_DIFFUSION_PERCENT,
                    false,
                    null);
        }

        return new Decision(
                Tier.UNAVAILABLE,
                0,
                null,
                "AM++ glass unavailable/disabled, Miuix unavailable, and Apple Music bottom bar color unresolved",
                DEFAULT_DIFFUSION_PERCENT,
                false,
                null);
    }

    /**
     * Pure-JVM parser for Kifranei {@code dev.kifranei.ampp.media/settings.json}. Returns the
     * selected {@link KifraneiStyle} when {@code player_glass} (or legacy glass keys) is enabled,
     * or {@code null} when Kifranei popup glass is turned off.
     */
    public static KifraneiStyle parseKifraneiGlassStyleJson(String jsonText) {
        if (jsonText == null || jsonText.isEmpty()) {
            return null;
        }
        Boolean explicitPlayerGlass = findBoolField(PLAYER_GLASS_PATTERN, jsonText);
        boolean glassEnabled;
        if (explicitPlayerGlass != null) {
            glassEnabled = explicitPlayerGlass;
        } else {
            glassEnabled = false;
            for (Pattern legacy : LEGACY_GLASS_PATTERNS) {
                if (Boolean.TRUE.equals(findBoolField(legacy, jsonText))) {
                    glassEnabled = true;
                    break;
                }
            }
        }
        if (!glassEnabled) {
            return null;
        }
        Matcher styleMatch = POPUP_STYLE_PATTERN.matcher(jsonText);
        String rawStyle = styleMatch.find() ? styleMatch.group(1) : null;
        return KifraneiStyle.fromKey(rawStyle);
    }

    /** Returns the canonical style key string for {@link #parseKifraneiGlassStyleJson(String)}, or {@code null}. */
    public static String parseKifraneiGlassStyleKey(String jsonText) {
        KifraneiStyle style = parseKifraneiGlassStyleJson(jsonText);
        return style != null ? style.key() : null;
    }

    /**
     * Computes Kotlin {@code $default} bitmask for
     * {@code com.kyant.backdrop.regular.RegularGlassKt.regularGlass-*$default}.
     * Explicit parameters are backdrop(1), shape(2), isDark(3), diffusion(4), clear(5).
     */
    public static int regularGlassDefaultMask(int totalParams) {
        int declaredParams = totalParams - 3; // exclude receiver, mask, marker
        if (declaredParams <= 0 || declaredParams >= 31) {
            return 0;
        }
        return ((1 << declaredParams) - 1) & ~0b11111;
    }

    /**
     * Computes Kotlin {@code $default} bitmask for
     * {@code com.kyant.backdrop.DrawBackdropModifierKt.drawBackdrop-*$default}.
     * Parameter 0 is the Modifier receiver (not counted in mask).
     * Explicit parameters are backdrop(1), shape(2), effects(3), and onDrawSurface(surfaceParamIndex).
     */
    public static int drawBackdropDefaultMask(int totalParams, int surfaceParamIndex) {
        int optionalCount = totalParams - 2; // exclude mask & marker; includes receiver at index 0
        int declaredParams = optionalCount - 1;
        if (declaredParams <= 0 || declaredParams >= 31) {
            return 0;
        }
        int mask = (1 << declaredParams) - 1;
        // Clear bits for explicit declared params: backdrop(0), shape(1), effects(2), onDrawSurface(surfaceParamIndex - 1).
        mask &= ~0b111;
        if (surfaceParamIndex >= 1 && surfaceParamIndex - 1 < 31) {
            mask &= ~(1 << (surfaceParamIndex - 1));
        }
        return mask;
    }

    public static int findOnDrawSurfaceParamIndex(List<String> parameterTypeNames) {
        if (parameterTypeNames == null) {
            return -1;
        }
        int firstFunction2 = parameterTypeNames.indexOf("kotlin.jvm.functions.Function2");
        if (firstFunction2 <= 3 || firstFunction2 + 1 >= parameterTypeNames.size() - 2) {
            return -1;
        }
        return "kotlin.jvm.functions.Function1".equals(parameterTypeNames.get(firstFunction2 + 1))
                ? firstFunction2 + 1
                : -1;
    }

    /**
     * Verifies AM++ host {@code com.kyant.backdrop.catalog.components.LiquidButtonKt.LiquidButton-*}
     * signature ({@code onClick, backdrop, modifier, isInteractive, tint, surfaceColor, content,
     * composer, changed, default}).
     */
    public static boolean isLiquidButtonSignature(String methodName, List<String> parameterTypeNames) {
        if (methodName == null || !methodName.startsWith("LiquidButton-")
                || parameterTypeNames == null || parameterTypeNames.size() != 10) {
            return false;
        }
        return "kotlin.jvm.functions.Function0".equals(parameterTypeNames.get(0))
                && "com.kyant.backdrop.Backdrop".equals(parameterTypeNames.get(1))
                && "androidx.compose.ui.Modifier".equals(parameterTypeNames.get(2))
                && "boolean".equals(parameterTypeNames.get(3))
                && "long".equals(parameterTypeNames.get(4))
                && "long".equals(parameterTypeNames.get(5))
                && "kotlin.jvm.functions.Function3".equals(parameterTypeNames.get(6))
                && "androidx.compose.runtime.Composer".equals(parameterTypeNames.get(7))
                && "int".equals(parameterTypeNames.get(8))
                && "int".equals(parameterTypeNames.get(9));
    }

    /**
     * Verifies Kifranei {@code dev.kifranei.ampp.media.GlassPlayerDialogKt.popupGlass} (including
     * Kotlin {@code internal} mangled forms like {@code popupGlass$media_plugin_release}).
     */
    public static boolean isKifraneiPopupGlassSignature(
            String methodName,
            List<String> parameterTypeNames,
            String returnTypeName) {
        if (methodName == null || parameterTypeNames == null || returnTypeName == null) {
            return false;
        }
        if (!"popupGlass".equals(methodName) && !methodName.startsWith("popupGlass$")) {
            return false;
        }
        if (methodName.endsWith("$default") || parameterTypeNames.size() != 4) {
            return false;
        }
        return "androidx.compose.ui.Modifier".equals(returnTypeName)
                && "androidx.compose.ui.Modifier".equals(parameterTypeNames.get(0))
                && "com.kyant.backdrop.Backdrop".equals(parameterTypeNames.get(1))
                && "androidx.compose.ui.graphics.Shape".equals(parameterTypeNames.get(2))
                && "dev.kifranei.ampp.media.PopupGlassStyle".equals(parameterTypeNames.get(3));
    }

    private static Pattern boolPattern(String key) {
        return Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)", Pattern.CASE_INSENSITIVE);
    }

    private static Boolean findBoolField(Pattern pattern, String jsonText) {
        Matcher m = pattern.matcher(jsonText);
        if (!m.find()) {
            return null;
        }
        return "true".equalsIgnoreCase(m.group(1));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
