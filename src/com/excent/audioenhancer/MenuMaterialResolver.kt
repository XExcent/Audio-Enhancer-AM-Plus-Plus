package com.excent.audioenhancer

import android.app.Activity
import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.excent.audioenhancer.host.AmppGlassHostBridge
import com.excent.audioenhancer.ui.model.MenuMaterialStatePolicy
import dev.amenhancer.plugin.api.PluginContext

/**
 * Popup liquid-glass style defined by Kifranei's `dev.kifranei.ampp.media` plugin (`PopupGlassStyle`).
 */
internal enum class KifraneiPopupGlassStyle(val key: String) {
    BOTTOM_BAR("bottom_bar"),
    MORE_MENU("more_menu"),
    NO_FROST("no_frost");

    internal fun toPolicyStyle(): MenuMaterialStatePolicy.KifraneiStyle = when (this) {
        BOTTOM_BAR -> MenuMaterialStatePolicy.KifraneiStyle.BOTTOM_BAR
        MORE_MENU -> MenuMaterialStatePolicy.KifraneiStyle.MORE_MENU
        NO_FROST -> MenuMaterialStatePolicy.KifraneiStyle.NO_FROST
    }

    companion object {
        fun fromKey(key: String?): KifraneiPopupGlassStyle =
            fromPolicyStyle(MenuMaterialStatePolicy.KifraneiStyle.fromKey(key))

        internal fun fromPolicyStyle(style: MenuMaterialStatePolicy.KifraneiStyle): KifraneiPopupGlassStyle =
            when (style) {
                MenuMaterialStatePolicy.KifraneiStyle.BOTTOM_BAR -> BOTTOM_BAR
                MenuMaterialStatePolicy.KifraneiStyle.MORE_MENU -> MORE_MENU
                MenuMaterialStatePolicy.KifraneiStyle.NO_FROST -> NO_FROST
            }
    }
}

/**
 * Pure capability probe inputs for deterministic material-tier resolution tests.
 */
internal data class MenuMaterialProbe @JvmOverloads constructor(
    val sdkInt: Int,
    val hardwareAccelerated: Boolean,
    val amppGlassEnabledInPrefs: Boolean,
    val amppGlassRuntimeHealthy: Boolean,
    val amppBackdropAvailable: Boolean,
    val amppPanelBlurDp: Int,
    val miuixAvailable: Boolean,
    val appleMusicBottomBarColor: Int?,
    val liquidGlassMenuEnabled: Boolean = true,
    val amppDiffusionPercent: Int = MenuMaterialStatePolicy.DEFAULT_DIFFUSION_PERCENT,
    val amppClearMaterial: Boolean = false,
    val kifraneiPopupGlassStyle: KifraneiPopupGlassStyle? = null,
)

internal data class MenuMaterialDecision @JvmOverloads constructor(
    val tier: MenuMaterialTier,
    val panelBlurDp: Int,
    val appleMusicSurfaceColor: Int?,
    val reason: String,
    val diffusionPercent: Int = MenuMaterialStatePolicy.DEFAULT_DIFFUSION_PERCENT,
    val clearMaterial: Boolean = false,
    val kifraneiPopupGlassStyle: KifraneiPopupGlassStyle? = null,
)

/**
 * Pure facade delegating material-tier resolution and Backdrop ABI signature/mask math to
 * [MenuMaterialStatePolicy] while preserving legacy test/caller contracts.
 */
internal object MenuMaterialPolicy {
    fun resolve(probe: MenuMaterialProbe): MenuMaterialDecision {
        val result = MenuMaterialStatePolicy.resolve(
            MenuMaterialStatePolicy.Probe(
                probe.sdkInt,
                probe.hardwareAccelerated,
                probe.amppGlassEnabledInPrefs,
                probe.amppGlassRuntimeHealthy,
                probe.amppBackdropAvailable,
                probe.amppPanelBlurDp,
                probe.miuixAvailable,
                probe.appleMusicBottomBarColor,
                probe.liquidGlassMenuEnabled,
                probe.amppDiffusionPercent,
                probe.amppClearMaterial,
                probe.kifraneiPopupGlassStyle?.toPolicyStyle(),
            ),
        )
        return MenuMaterialDecision(
            tier = mapTier(result.tier()),
            panelBlurDp = result.panelBlurDp(),
            appleMusicSurfaceColor = result.appleMusicSurfaceColor(),
            reason = result.reason(),
            diffusionPercent = result.diffusionPercent(),
            clearMaterial = result.clearMaterial(),
            kifraneiPopupGlassStyle = result.kifraneiPopupGlassStyle()?.let {
                KifraneiPopupGlassStyle.fromPolicyStyle(it)
            },
        )
    }

    fun regularGlassDefaultMask(totalParams: Int): Int =
        MenuMaterialStatePolicy.regularGlassDefaultMask(totalParams)

    fun drawBackdropDefaultMask(totalParams: Int, surfaceParamIndex: Int): Int =
        MenuMaterialStatePolicy.drawBackdropDefaultMask(totalParams, surfaceParamIndex)

    fun findOnDrawSurfaceParamIndex(parameterTypeNames: List<String>): Int =
        MenuMaterialStatePolicy.findOnDrawSurfaceParamIndex(parameterTypeNames)

    fun isLiquidButtonSignature(methodName: String, parameterTypeNames: List<String>): Boolean =
        MenuMaterialStatePolicy.isLiquidButtonSignature(methodName, parameterTypeNames)

    fun isKifraneiPopupGlassSignature(
        methodName: String,
        parameterTypeNames: List<String>,
        returnTypeName: String,
    ): Boolean = MenuMaterialStatePolicy.isKifraneiPopupGlassSignature(
        methodName,
        parameterTypeNames,
        returnTypeName,
    )

    private fun mapTier(tier: MenuMaterialStatePolicy.Tier): MenuMaterialTier = when (tier) {
        MenuMaterialStatePolicy.Tier.AMPP_BOTTOM_BAR_GLASS -> MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS
        MenuMaterialStatePolicy.Tier.MIUIX_MENU -> MenuMaterialTier.MIUIX_MENU
        MenuMaterialStatePolicy.Tier.APPLE_MUSIC_BOTTOM_BAR -> MenuMaterialTier.APPLE_MUSIC_BOTTOM_BAR
        MenuMaterialStatePolicy.Tier.UNAVAILABLE -> MenuMaterialTier.UNAVAILABLE
    }
}

/**
 * Live handle for an active AM++ ViewBackdrop recording a sibling source view inside the same Activity window.
 */
internal class AmppBackdropSession(
    private val handle: AmppGlassHostBridge.BackdropHandle,
) : AutoCloseable {
    val backdropObject: Any
        get() = handle.backdropObject

    override fun close() {
        handle.close()
    }
}

/**
 * Thin adapter coordinating [MenuMaterialStatePolicy] decisions with [AmppGlassHostBridge]
 * host reflection and Compose fallback modifiers.
 */
internal object MenuMaterialResolver {
    private const val AMPP_PREFS_NAME = "ampp-embedded-settings"
    private const val KEY_PHONE_LIQUID_GLASS = "phone_liquid_glass_enabled"
    private const val KEY_PANEL_BLUR_DP = "phone_liquid_glass_panel_blur_dp"
    private const val KEY_DIFFUSION_PERCENT = "phone_liquid_glass_diffusion_percent"
    private const val KEY_MATERIAL_STYLE = "phone_liquid_glass_material_style"

    private val policyCallbacks = AmppGlassHostBridge.PolicyCallbacks(
        findOnDrawSurfaceIndex = { MenuMaterialStatePolicy.findOnDrawSurfaceParamIndex(it) },
        isLiquidButton = { name, params -> MenuMaterialStatePolicy.isLiquidButtonSignature(name, params) },
        regularGlassDefaultMask = { MenuMaterialStatePolicy.regularGlassDefaultMask(it) },
        drawBackdropDefaultMask = { total, idx -> MenuMaterialStatePolicy.drawBackdropDefaultMask(total, idx) },
        isKifraneiPopupGlass = { name, params, ret ->
            MenuMaterialStatePolicy.isKifraneiPopupGlassSignature(name, params, ret)
        },
        parseKifraneiStyleKey = { MenuMaterialStatePolicy.parseKifraneiGlassStyleKey(it) },
    )

    @JvmStatic
    fun parseKifraneiGlassStyleJson(jsonText: String): KifraneiPopupGlassStyle? =
        MenuMaterialStatePolicy.parseKifraneiGlassStyleJson(jsonText)
            ?.let { KifraneiPopupGlassStyle.fromPolicyStyle(it) }

    fun resolveLiquidButtonMethod(): AmppGlassHostBridge.LiquidButtonHandle? =
        AmppGlassHostBridge.resolveLiquidButton(policyCallbacks)

    fun probe(
        activity: Activity,
        sourceView: View,
        resources: PlayerBadgeResources,
        liquidGlassMenuEnabled: Boolean = true,
        runtime: PluginContext? = null,
    ): MenuMaterialDecision {
        if (!liquidGlassMenuEnabled) {
            return MenuMaterialPolicy.resolve(
                MenuMaterialProbe(
                    sdkInt = Build.VERSION.SDK_INT,
                    hardwareAccelerated = sourceView.isHardwareAccelerated,
                    amppGlassEnabledInPrefs = false,
                    amppGlassRuntimeHealthy = false,
                    amppBackdropAvailable = false,
                    amppPanelBlurDp = 0,
                    miuixAvailable = false,
                    appleMusicBottomBarColor = resources.nativeBottomBarSurfaceColor(activity),
                    liquidGlassMenuEnabled = false,
                ),
            )
        }
        val kifraneiStyle = AmppGlassHostBridge.detectActiveKifraneiGlassStyleKey(
            runtime = runtime,
            policy = policyCallbacks,
        )?.let { KifraneiPopupGlassStyle.fromKey(it) }
        val prefs = runCatching {
            activity.applicationContext.getSharedPreferences(AMPP_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        val glassEnabled = runCatching {
            prefs?.getBoolean(KEY_PHONE_LIQUID_GLASS, false) ?: false
        }.getOrDefault(false)
        val panelBlurDp = runCatching {
            prefs?.getInt(KEY_PANEL_BLUR_DP, MenuMaterialStatePolicy.DEFAULT_PANEL_BLUR_DP)
                ?: MenuMaterialStatePolicy.DEFAULT_PANEL_BLUR_DP
        }.getOrDefault(MenuMaterialStatePolicy.DEFAULT_PANEL_BLUR_DP)
        val diffusionPercent = runCatching {
            prefs?.getInt(KEY_DIFFUSION_PERCENT, MenuMaterialStatePolicy.DEFAULT_DIFFUSION_PERCENT)
                ?: MenuMaterialStatePolicy.DEFAULT_DIFFUSION_PERCENT
        }.getOrDefault(MenuMaterialStatePolicy.DEFAULT_DIFFUSION_PERCENT)
        val clearMaterial = runCatching {
            prefs?.getString(KEY_MATERIAL_STYLE, "regular")?.trim().equals("clear", ignoreCase = true)
        }.getOrDefault(false)

        val runtimeHealthy = AmppGlassHostBridge.isAmppGlassRuntimeHealthy(activity)
        val needBackdrop = Build.VERSION.SDK_INT >= MenuMaterialStatePolicy.MIN_GLASS_SDK_INT &&
            (kifraneiStyle != null || (glassEnabled && runtimeHealthy))
        val backdropAvailable = if (needBackdrop) {
            AmppGlassHostBridge.isBackdropBridgeAvailable(policyCallbacks)
        } else {
            false
        }

        val probe = MenuMaterialProbe(
            sdkInt = Build.VERSION.SDK_INT,
            hardwareAccelerated = sourceView.isHardwareAccelerated,
            amppGlassEnabledInPrefs = glassEnabled,
            amppGlassRuntimeHealthy = runtimeHealthy,
            amppBackdropAvailable = backdropAvailable,
            amppPanelBlurDp = panelBlurDp,
            miuixAvailable = isMiuixAvailable(),
            appleMusicBottomBarColor = resources.nativeBottomBarSurfaceColor(activity),
            liquidGlassMenuEnabled = true,
            amppDiffusionPercent = diffusionPercent,
            amppClearMaterial = clearMaterial,
            kifraneiPopupGlassStyle = kifraneiStyle,
        )
        return MenuMaterialPolicy.resolve(probe)
    }

    fun startAmppBackdrop(
        sourceView: View,
        onFailure: (Throwable) -> Unit,
    ): AmppBackdropSession? = AmppGlassHostBridge.startAmppBackdrop(
        sourceView = sourceView,
        onFailure = onFailure,
        policy = policyCallbacks,
    )?.let(::AmppBackdropSession)

    fun applyAmppBottomBarGlassModifier(
        modifier: Modifier,
        session: AmppBackdropSession,
        shape: Shape,
        density: Density,
        panelBlurDp: Int,
        isDark: Boolean,
        diffusionPercent: Int = MenuMaterialStatePolicy.DEFAULT_DIFFUSION_PERCENT,
        clearMaterial: Boolean = false,
        kifraneiPopupGlassStyle: KifraneiPopupGlassStyle? = null,
        onFailure: (Throwable) -> Unit,
    ): Modifier? = AmppGlassHostBridge.applyAmppBottomBarGlassModifier(
        modifier = modifier,
        backdropObject = session.backdropObject,
        shape = shape,
        density = density,
        panelBlurDp = panelBlurDp,
        isDark = isDark,
        diffusionPercent = diffusionPercent,
        clearMaterial = clearMaterial,
        kifraneiStyleKey = kifraneiPopupGlassStyle?.key,
        policy = policyCallbacks,
        onFailure = onFailure,
    )

    internal fun invokeLiveKifraneiPluginPopupGlass(
        modifier: Modifier,
        backdropObject: Any,
        shape: Shape,
        style: KifraneiPopupGlassStyle,
        kifraneiLoader: ClassLoader,
    ): Modifier? = AmppGlassHostBridge.invokeLiveKifraneiPluginPopupGlass(
        modifier = modifier,
        backdropObject = backdropObject,
        shape = shape,
        styleKey = style.key,
        kifraneiLoader = kifraneiLoader,
        isKifraneiPopupGlass = { name, params, ret ->
            MenuMaterialStatePolicy.isKifraneiPopupGlassSignature(name, params, ret)
        },
    )

    /**
     * Fallback modifier for Tier 3 (Apple Music 1626 native bottom bar surface).
     */
    fun appleMusicBottomBarModifier(
        modifier: Modifier,
        shape: Shape,
        surfaceColorArgb: Int,
        dividerColorArgb: Int,
    ): Modifier {
        val opaqueSurface = Color(surfaceColorArgb or AndroidColor.BLACK)
        val borderColor = Color(dividerColorArgb)
        return modifier
            .shadow(elevation = 12.dp, shape = shape, clip = false)
            .clip(shape)
            .background(opaqueSurface, shape)
            .border(width = 0.5.dp, color = borderColor, shape = shape)
    }

    internal fun isMiuixAvailable(): Boolean = AmppGlassHostBridge.isMiuixAvailable()
}

/**
 * Invokes AM++ host's real `com.kyant.backdrop.catalog.components.LiquidButton` (the exact liquid
 * glass pill button Kifranei's `GlassAudioQualityCard` and `GlassDeleteConfirmation` use), falling
 * back cleanly to [fallback] when running on a host build without `LiquidButtonKt`.
 */
@Composable
internal fun HostLiquidButton(
    onClick: () -> Unit,
    session: AmppBackdropSession?,
    modifier: Modifier = Modifier,
    isInteractive: Boolean = true,
    tint: Color = Color.Unspecified,
    surfaceColor: Color = Color.Unspecified,
    fallback: @Composable () -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    val handle = remember { MenuMaterialResolver.resolveLiquidButtonMethod() }
    if (handle != null && session != null) {
        val composer = currentComposer
        AmppGlassHostBridge.invokeLiquidButton(
            handle = handle,
            onClick = onClick,
            backdropObject = session.backdropObject,
            modifier = modifier,
            isInteractive = isInteractive,
            tintValue = tint.value.toLong(),
            surfaceColorValue = surfaceColor.value.toLong(),
            content = content,
            composer = composer,
        )
    } else {
        fallback()
    }
}
