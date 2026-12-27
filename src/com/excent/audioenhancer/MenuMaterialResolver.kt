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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.amenhancer.plugin.api.AmppPlugin
import dev.amenhancer.plugin.api.PluginContext
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Popup liquid-glass style defined by Kifranei's `dev.kifranei.ampp.media` plugin (`PopupGlassStyle`).
 */
internal enum class KifraneiPopupGlassStyle(val key: String) {
    BOTTOM_BAR("bottom_bar"),
    MORE_MENU("more_menu"),
    NO_FROST("no_frost");

    companion object {
        fun fromKey(key: String?): KifraneiPopupGlassStyle =
            values().firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) } ?: BOTTOM_BAR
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
    val amppDiffusionPercent: Int = 50,
    val amppClearMaterial: Boolean = false,
    val kifraneiPopupGlassStyle: KifraneiPopupGlassStyle? = null,
)

internal data class MenuMaterialDecision @JvmOverloads constructor(
    val tier: MenuMaterialTier,
    val panelBlurDp: Int,
    val appleMusicSurfaceColor: Int?,
    val reason: String,
    val diffusionPercent: Int = 50,
    val clearMaterial: Boolean = false,
    val kifraneiPopupGlassStyle: KifraneiPopupGlassStyle? = null,
)

/**
 * Resolves menu surface material strictly in priority order:
 * 1. When liquid glass menu is ON:
 *    a. Kifranei (`dev.kifranei.ampp.media`) popup glass style if installed, active & `player_glass` enabled
 *    b. AM++ liquid-glass bottom bar (following AM++ Clear / Regular style & diffusion)
 *    c. Miuix menu material
 *    d. Apple Music native bottom bar
 * 2. When liquid glass menu is OFF: Apple Music native style.
 */
internal object MenuMaterialPolicy {
    fun resolve(probe: MenuMaterialProbe): MenuMaterialDecision {
        if (!probe.liquidGlassMenuEnabled) {
            if (probe.appleMusicBottomBarColor != null) {
                return MenuMaterialDecision(
                    tier = MenuMaterialTier.APPLE_MUSIC_BOTTOM_BAR,
                    panelBlurDp = 0,
                    appleMusicSurfaceColor = probe.appleMusicBottomBarColor,
                    reason = "Liquid glass menu disabled; using Apple Music native style",
                )
            }
            return MenuMaterialDecision(
                tier = MenuMaterialTier.UNAVAILABLE,
                panelBlurDp = 0,
                appleMusicSurfaceColor = null,
                reason = "Liquid glass menu disabled and Apple Music native surface color unresolved",
            )
        }
        // Priority 1a: Kifranei media plugin popup glass style takes precedence when active.
        if (probe.sdkInt >= 33 &&
            probe.hardwareAccelerated &&
            probe.kifraneiPopupGlassStyle != null &&
            probe.amppBackdropAvailable
        ) {
            return MenuMaterialDecision(
                tier = MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS,
                panelBlurDp = probe.amppPanelBlurDp.coerceIn(0, 24),
                appleMusicSurfaceColor = probe.appleMusicBottomBarColor,
                reason = "Kifranei popup liquid glass (${probe.kifraneiPopupGlassStyle.key})",
                diffusionPercent = probe.amppDiffusionPercent.coerceIn(0, 100),
                clearMaterial = probe.kifraneiPopupGlassStyle == KifraneiPopupGlassStyle.NO_FROST,
                kifraneiPopupGlassStyle = probe.kifraneiPopupGlassStyle,
            )
        }
        // Priority 1b: AM++ native liquid glass (Regular or Clear material style).
        if (probe.sdkInt >= 33 &&
            probe.hardwareAccelerated &&
            probe.amppGlassEnabledInPrefs &&
            probe.amppGlassRuntimeHealthy &&
            probe.amppBackdropAvailable
        ) {
            val styleLabel = if (probe.amppClearMaterial) "clear" else "regular"
            return MenuMaterialDecision(
                tier = MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS,
                panelBlurDp = probe.amppPanelBlurDp.coerceIn(0, 24),
                appleMusicSurfaceColor = probe.appleMusicBottomBarColor,
                reason = "AM++ bottom-bar liquid glass ($styleLabel)",
                diffusionPercent = probe.amppDiffusionPercent.coerceIn(0, 100),
                clearMaterial = probe.amppClearMaterial,
                kifraneiPopupGlassStyle = null,
            )
        }
        if (probe.miuixAvailable) {
            return MenuMaterialDecision(
                tier = MenuMaterialTier.MIUIX_MENU,
                panelBlurDp = 0,
                appleMusicSurfaceColor = probe.appleMusicBottomBarColor,
                reason = "Miuix menu surfaceContainer material",
            )
        }
        if (probe.appleMusicBottomBarColor != null) {
            return MenuMaterialDecision(
                tier = MenuMaterialTier.APPLE_MUSIC_BOTTOM_BAR,
                panelBlurDp = 0,
                appleMusicSurfaceColor = probe.appleMusicBottomBarColor,
                reason = "Apple Music native bottom bar surface",
            )
        }
        return MenuMaterialDecision(
            tier = MenuMaterialTier.UNAVAILABLE,
            panelBlurDp = 0,
            appleMusicSurfaceColor = null,
            reason = "AM++ glass unavailable/disabled, Miuix unavailable, and Apple Music bottom bar color unresolved",
        )
    }

    /**
     * Computes Kotlin `$default` bitmask for `com.kyant.backdrop.regular.RegularGlassKt.regularGlass-*$default`.
     * Explicit parameters are backdrop(1), shape(2), isDark(3), diffusion(4), clear(5).
     */
    fun regularGlassDefaultMask(totalParams: Int): Int {
        val declaredParams = totalParams - 3 // exclude receiver, mask, marker
        return ((1 shl declaredParams) - 1) and 0b11111.inv()
    }

    /**
     * Computes Kotlin `$default` bitmask for `com.kyant.backdrop.DrawBackdropModifierKt.drawBackdrop-*$default`.
     * Parameter 0 is the Modifier receiver (not counted in mask).
     * Explicit parameters are backdrop(1), shape(2), effects(3), and onDrawSurface(surfaceParamIndex).
     */
    fun drawBackdropDefaultMask(totalParams: Int, surfaceParamIndex: Int): Int {
        val optionalCount = totalParams - 2 // exclude mask & marker; includes receiver at index 0 -> bits 0..(totalParams-4)
        val declaredParams = optionalCount - 1
        var mask = (1 shl declaredParams) - 1
        // Clear bits for explicit declared params: backdrop(0), shape(1), effects(2), onDrawSurface(surfaceParamIndex - 1).
        mask = mask and 0b111.inv()
        mask = mask and (1 shl (surfaceParamIndex - 1)).inv()
        return mask
    }

    fun findOnDrawSurfaceParamIndex(parameterTypeNames: List<String>): Int {
        val firstFunction2 = parameterTypeNames.indexOfFirst { it == "kotlin.jvm.functions.Function2" }
        if (firstFunction2 <= 3 || firstFunction2 + 1 >= parameterTypeNames.size - 2) return -1
        return if (parameterTypeNames[firstFunction2 + 1] == "kotlin.jvm.functions.Function1") {
            firstFunction2 + 1
        } else {
            -1
        }
    }

    /**
     * Verifies AM++ host `com.kyant.backdrop.catalog.components.LiquidButtonKt.LiquidButton-*`
     * signature (`onClick, backdrop, modifier, isInteractive, tint, surfaceColor, content, composer, changed, default`).
     */
    fun isLiquidButtonSignature(methodName: String, parameterTypeNames: List<String>): Boolean {
        if (!methodName.startsWith("LiquidButton-") || parameterTypeNames.size != 10) return false
        return parameterTypeNames[0] == "kotlin.jvm.functions.Function0" &&
            parameterTypeNames[1] == "com.kyant.backdrop.Backdrop" &&
            parameterTypeNames[2] == "androidx.compose.ui.Modifier" &&
            parameterTypeNames[3] == "boolean" &&
            parameterTypeNames[4] == "long" &&
            parameterTypeNames[5] == "long" &&
            parameterTypeNames[6] == "kotlin.jvm.functions.Function3" &&
            parameterTypeNames[7] == "androidx.compose.runtime.Composer" &&
            parameterTypeNames[8] == "int" &&
            parameterTypeNames[9] == "int"
    }

    /**
     * Verifies Kifranei `dev.kifranei.ampp.media.GlassPlayerDialogKt.popupGlass` (including Kotlin
     * `internal` mangled forms like `popupGlass$media_plugin_release`).
     */
    fun isKifraneiPopupGlassSignature(
        methodName: String,
        parameterTypeNames: List<String>,
        returnTypeName: String,
    ): Boolean {
        if (methodName != "popupGlass" && !methodName.startsWith("popupGlass$")) return false
        if (methodName.endsWith("\$default") || parameterTypeNames.size != 4) return false
        return returnTypeName == "androidx.compose.ui.Modifier" &&
            parameterTypeNames[0] == "androidx.compose.ui.Modifier" &&
            parameterTypeNames[1] == "com.kyant.backdrop.Backdrop" &&
            parameterTypeNames[2] == "androidx.compose.ui.graphics.Shape" &&
            parameterTypeNames[3] == "dev.kifranei.ampp.media.PopupGlassStyle"
    }
}

/**
 * Live handle for an active AM++ ViewBackdrop recording a sibling source view inside the same Activity window.
 */
internal class AmppBackdropSession(
    val backdropObject: Any,
    private val closeMethod: Method,
) : AutoCloseable {
    @Volatile private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        runCatching { closeMethod.invoke(backdropObject) }
    }
}

/**
 * Runtime inspector and reflection bridge for AM++ bottom-bar liquid glass (1.7.2+ RegularGlass
 * and 1.6.9-1.7.1 DrawBackdropModifier), Miuix, and Apple Music native bottom bar material.
 */
internal object MenuMaterialResolver {
    private const val AMPP_PREFS_NAME = "ampp-embedded-settings"
    private const val KEY_PHONE_LIQUID_GLASS = "phone_liquid_glass_enabled"
    private const val KEY_PANEL_BLUR_DP = "phone_liquid_glass_panel_blur_dp"
    private const val DEFAULT_PANEL_BLUR_DP = 4
    private const val KEY_DIFFUSION_PERCENT = "phone_liquid_glass_diffusion_percent"
    private const val DEFAULT_DIFFUSION_PERCENT = 50
    private const val KEY_MATERIAL_STYLE = "phone_liquid_glass_material_style"
    private const val KIFRANEI_PLUGIN_ID = "dev.kifranei.ampp.media"

    /**
     * Pure-JVM testable parser for Kifranei `dev.kifranei.ampp.media/settings.json`.
     * Returns the selected [KifraneiPopupGlassStyle] when `player_glass` (or legacy glass keys)
     * is enabled, or `null` when Kifranei popup glass is turned off.
     */
    @JvmStatic
    fun parseKifraneiGlassStyleJson(jsonText: String): KifraneiPopupGlassStyle? {
        fun boolField(key: String): Boolean? {
            val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(true|false)", RegexOption.IGNORE_CASE)
                .find(jsonText) ?: return null
            return m.groupValues[1].equals("true", ignoreCase = true)
        }
        val explicitPlayerGlass = boolField("player_glass")
        val glassEnabled = explicitPlayerGlass ?: listOf(
            "quality_glass", "more_glass", "confirmation_glass", "sleep_glass"
        ).any { boolField(it) == true }
        if (!glassEnabled) return null
        val styleMatch = Regex("\"popup_glass_style\"\\s*:\\s*\"([^\"]+)\"").find(jsonText)
        return KifraneiPopupGlassStyle.fromKey(styleMatch?.groupValues?.get(1))
    }

    private fun detectActiveKifraneiGlassStyle(runtime: PluginContext?): KifraneiPopupGlassStyle? {
        if (runtime == null) {
            liveKifraneiLoaderRef = null
            return null
        }
        val dataParent = runCatching { runtime.dataDirectory?.parentFile }.getOrNull()
        val settingsFile = dataParent?.let { File(File(it, KIFRANEI_PLUGIN_ID), "settings.json") }

        // 1. Check live AM++ PluginManager.sessions when accessible so disabled/uninstalled/failed Kifranei never triggers.
        val liveSessionState: Pair<Boolean, Any?>? = runCatching {
            val outerField = runtime.javaClass.declaredFields.firstOrNull {
                it.type.name == "dev.amenhancer.plugin.runtime.PluginManager" || it.name == "this$0"
            } ?: return@runCatching null
            outerField.isAccessible = true
            val manager = outerField.get(runtime) ?: return@runCatching null
            val sessionsField = manager.javaClass.getDeclaredField("sessions").apply { isAccessible = true }
            val sessions = sessionsField.get(manager) as? Map<*, *> ?: return@runCatching null
            val sess = sessions[KIFRANEI_PLUGIN_ID]
                ?: sessions.values.firstOrNull { candidate ->
                    val p = runCatching {
                        candidate?.javaClass?.getDeclaredField("plugin")?.apply { isAccessible = true }?.get(candidate)
                    }.getOrNull()
                    p?.javaClass?.name?.startsWith("$KIFRANEI_PLUGIN_ID.") == true
                }
                ?: return@runCatching Pair(false, null)
            val stateName = runCatching {
                val stateMethod = sess.javaClass.getMethod("getState")
                (stateMethod.invoke(sess) as? Enum<*>)?.name
            }.getOrNull()
            if (stateName != null && (stateName == "FAILED" || stateName == "BLOCKED" || stateName == "DISABLED" || stateName == "UNSUPPORTED")) {
                return@runCatching Pair(false, null)
            }
            val pluginObj = runCatching {
                val pluginField = sess.javaClass.getDeclaredField("plugin").apply { isAccessible = true }
                pluginField.get(sess)
            }.getOrNull()
            if (pluginObj == null) {
                return@runCatching Pair(false, null)
            }
            Pair(true, pluginObj)
        }.getOrNull()

        if (liveSessionState != null && !liveSessionState.first) {
            liveKifraneiLoaderRef = null
            return null
        }

        val pluginObj = liveSessionState?.second
        val kifraneiLoader = pluginObj?.javaClass?.classLoader

        // 2. Read Kifranei's live settings.json (always fresh so style changes take effect immediately).
        if (settingsFile != null && settingsFile.isFile) {
            val parsed = runCatching { parseKifraneiGlassStyleJson(settingsFile.readText(Charsets.UTF_8)) }.getOrNull()
            if (parsed != null) {
                liveKifraneiLoaderRef = kifraneiLoader?.let { WeakReference(it) }
                return parsed
            }
            // Explicit settings file says player_glass is OFF -> fall through to AM++ glass!
            liveKifraneiLoaderRef = null
            return null
        }

        // 3. Fallback if Kifranei session is live but settings.json not yet written: inspect live configured MediaSettings.
        if (pluginObj == null || kifraneiLoader == null) {
            liveKifraneiLoaderRef = null
            return null
        }
        val fromLiveConfig = runCatching {
            val cfgField = pluginObj.javaClass.getDeclaredField("configured").apply { isAccessible = true }
            val cfg = cfgField.get(pluginObj) ?: return@runCatching null
            val glassEnabled = (cfg.javaClass.getMethod("getPlayerGlass").invoke(cfg) as? Boolean) == true
            if (!glassEnabled) return@runCatching null
            val styleObj = cfg.javaClass.getMethod("getPopupGlassStyle").invoke(cfg) ?: return@runCatching null
            val key = styleObj.javaClass.getMethod("getKey").invoke(styleObj) as? String
            KifraneiPopupGlassStyle.fromKey(key)
        }.getOrNull()
        liveKifraneiLoaderRef = if (fromLiveConfig != null) WeakReference(kifraneiLoader) else null
        return fromLiveConfig
    }

    private data class LegacyDrawBridge(
        val drawBackdropDefault: Method,
        val surfaceParamIndex: Int,
        val vibrancyMethod: Method,
        val blurDefaultMethod: Method,
        val lensDefaultMethod: Method,
        val scopeSizeMethod: Method,
    )

    private data class AmppBackdropBridge(
        val viewBackdropCtor2: Constructor<*>?,
        val viewBackdropCtor3: Constructor<*>?,
        val viewBackdropStart: Method,
        val viewBackdropClose: Method,
        val regularGlassDefault: Method?,
        val legacyDraw: LegacyDrawBridge?,
        val liquidButtonMethod: Method?,
    )

    private data class GlassRuntimeHandles(
        val fragmentLoaded: Boolean,
        val fragmentFailedField: Field?,
        val fragmentSessionsField: Field?,
        val phoneFailedField: Field?,
        val phoneSessionsField: Field?,
    )

    @Volatile private var bridgeResolved = false
    @Volatile private var bridge: AmppBackdropBridge? = null
    @Volatile private var liveKifraneiLoaderRef: WeakReference<ClassLoader>? = null
    @Volatile private var runtimeHandlesResolved = false
    @Volatile private var runtimeHandles: GlassRuntimeHandles? = null
    @Volatile private var miuixChecked = false
    @Volatile private var miuixAvailableCache = false

    fun resolveLiquidButtonMethod(): Method? = resolveAmppBackdropBridge()?.liquidButtonMethod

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
        val kifraneiStyle = detectActiveKifraneiGlassStyle(runtime)
        val prefs = runCatching {
            activity.applicationContext.getSharedPreferences(AMPP_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        val glassEnabled = runCatching {
            prefs?.getBoolean(KEY_PHONE_LIQUID_GLASS, false) ?: false
        }.getOrDefault(false)
        val panelBlurDp = runCatching {
            prefs?.getInt(KEY_PANEL_BLUR_DP, DEFAULT_PANEL_BLUR_DP) ?: DEFAULT_PANEL_BLUR_DP
        }.getOrDefault(DEFAULT_PANEL_BLUR_DP)
        val diffusionPercent = runCatching {
            prefs?.getInt(KEY_DIFFUSION_PERCENT, DEFAULT_DIFFUSION_PERCENT) ?: DEFAULT_DIFFUSION_PERCENT
        }.getOrDefault(DEFAULT_DIFFUSION_PERCENT)
        val clearMaterial = runCatching {
            prefs?.getString(KEY_MATERIAL_STYLE, "regular")?.trim().equals("clear", ignoreCase = true)
        }.getOrDefault(false)

        val runtimeHealthy = isAmppGlassRuntimeHealthy(activity)
        val needBackdrop = Build.VERSION.SDK_INT >= 33 &&
            (kifraneiStyle != null || (glassEnabled && runtimeHealthy))
        val backdropAvailable = if (needBackdrop) {
            resolveAmppBackdropBridge() != null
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
    ): AmppBackdropSession? {
        if (Build.VERSION.SDK_INT < 33 || !sourceView.isHardwareAccelerated) return null
        val resolved = resolveAmppBackdropBridge() ?: return null
        return runCatching {
            val instance = when {
                resolved.viewBackdropCtor2 != null -> resolved.viewBackdropCtor2.newInstance(sourceView, onFailure)
                resolved.viewBackdropCtor3 != null -> resolved.viewBackdropCtor3.newInstance(sourceView, onFailure, null)
                else -> return null
            }
            val session = AmppBackdropSession(instance, resolved.viewBackdropClose)
            try {
                resolved.viewBackdropStart.invoke(instance)
                session
            } catch (failure: Throwable) {
                session.close()
                throw failure
            }
        }.getOrNull()
    }

    /**
     * Applies liquid-glass material:
     * 1. When [kifraneiPopupGlassStyle] is non-null, renders Kifranei's exact `popupGlass` style
     *    (`BOTTOM_BAR`, `MORE_MENU`, or `NO_FROST`) via host `drawBackdrop` (falling back to AM++
     *    `RegularGlass` if legacy `drawBackdrop` is unavailable).
     * 2. Otherwise follows AM++'s native Glasmio `RegularGlass` (`clearMaterial` = Clear vs Regular,
     *    plus `diffusionPercent`), falling back to legacy `drawBackdrop` on AM++ 1.6.9–1.7.1.
     */
    fun applyAmppBottomBarGlassModifier(
        modifier: Modifier,
        session: AmppBackdropSession,
        shape: Shape,
        density: Density,
        panelBlurDp: Int,
        isDark: Boolean,
        diffusionPercent: Int = DEFAULT_DIFFUSION_PERCENT,
        clearMaterial: Boolean = false,
        kifraneiPopupGlassStyle: KifraneiPopupGlassStyle? = null,
        onFailure: (Throwable) -> Unit,
    ): Modifier? {
        val resolved = resolveAmppBackdropBridge() ?: return null
        var lastError: Throwable? = null
        val shapeProvider: () -> Shape = { shape }

        // Priority 1: Kifranei popup glass styles (vibrancy + blur + lens via host `drawBackdrop`).
        // Prefer our AM++ 1.7.3-verified `invokeKifraneiPopupGlass` (exact `onDrawSurface` index 13 /
        // mask 0x6FF8) so Kifranei's HostBackdropCompat index mismatch on 18-param hosts never breaks
        // surface/rim rendering, falling back to live Kifranei `popupGlass` if `legacyDraw` is absent.
        if (kifraneiPopupGlassStyle != null) {
            resolved.legacyDraw?.let { legacy ->
                val applied = runCatching {
                    invokeKifraneiPopupGlass(
                        modifier = modifier,
                        session = session,
                        shape = shape,
                        shapeProvider = shapeProvider,
                        density = density,
                        style = kifraneiPopupGlassStyle,
                        legacy = legacy,
                    )
                }.onFailure { lastError = it }.getOrNull()
                if (applied != null) return applied
            }
            val kifraneiLoader = liveKifraneiLoaderRef?.get()
            if (kifraneiLoader != null) {
                val liveApplied = invokeLiveKifraneiPluginPopupGlass(
                    modifier = modifier,
                    backdropObject = session.backdropObject,
                    shape = shape,
                    style = kifraneiPopupGlassStyle,
                    kifraneiLoader = kifraneiLoader,
                )
                if (liveApplied != null) return liveApplied
            }
        }

        // Priority 2: AM++ 1.7.2+ Glasmio RegularGlass (supports both Regular and Clear material styles)
        resolved.regularGlassDefault?.let { regular ->
            val applied = runCatching {
                val types = regular.parameterTypes
                val count = types.size
                val args = arrayOfNulls<Any>(count)
                fillDefaultPrimitives(args, types)
                args[0] = modifier
                args[1] = session.backdropObject
                args[2] = shapeProvider
                args[3] = isDark
                args[4] = diffusionPercent.coerceIn(0, 100) / 100f
                args[5] = clearMaterial
                args[count - 2] = MenuMaterialPolicy.regularGlassDefaultMask(count)
                args[count - 1] = null
                (regular.invoke(null, *args) as Modifier).clip(shape)
            }.onFailure { lastError = it }.getOrNull()
            if (applied != null) return applied
        }

        // Priority 3: AM++ 1.6.9–1.7.1 legacy DrawBackdropModifier (also honors clearMaterial)
        resolved.legacyDraw?.let { legacy ->
            val applied = runCatching {
                val blurPx = with(density) { panelBlurDp.coerceIn(0, 24).dp.toPx() }
                val maxLensPx = with(density) { 24.dp.toPx() }
                val surfaceTint = when {
                    clearMaterial -> Color.Transparent
                    isDark -> Color(0xFF121212).copy(alpha = 0.24f)
                    else -> Color(0xFFFAFAFA).copy(alpha = 0.24f)
                }
                val effects: (Any) -> Unit = { scope ->
                    legacy.vibrancyMethod.invoke(null, scope)
                    if (blurPx > 0f) {
                        invokeBlur(legacy.blurDefaultMethod, scope, blurPx)
                    }
                    val packedSize = (legacy.scopeSizeMethod.invoke(scope) as? Long) ?: 0L
                    val widthPx = Float.fromBits((packedSize ushr 32).toInt())
                    val heightPx = Float.fromBits((packedSize and 0xFFFFFFFFL).toInt())
                    val minDim = minOf(widthPx, heightPx)
                    val edge = if (minDim > 0f) minOf(maxLensPx, minDim * 0.375f) else maxLensPx
                    if (edge > 0f) {
                        legacy.lensDefaultMethod.invoke(null, scope, edge, edge, false, false, 12, null)
                    }
                }
                val onDrawSurface: DrawScope.() -> Unit = if (clearMaterial) {
                    {}
                } else {
                    { drawRect(surfaceTint) }
                }
                invokeLegacyDrawBackdrop(modifier, session, shape, shapeProvider, effects, onDrawSurface, legacy)
            }.onFailure { lastError = it }.getOrNull()
            if (applied != null) return applied
        }

        lastError?.let(onFailure)
        return null
    }

    /**
     * Directly invokes Kifranei's live `dev.kifranei.ampp.media.GlassPlayerDialogKt.popupGlass`
     * from Kifranei's loaded plugin [ClassLoader], so panel refraction, blur, tint, and rim stay
     * 100% identical to the installed Kifranei plugin version.
     */
    internal fun invokeLiveKifraneiPluginPopupGlass(
        modifier: Modifier,
        backdropObject: Any,
        shape: Shape,
        style: KifraneiPopupGlassStyle,
        kifraneiLoader: ClassLoader,
    ): Modifier? = runCatching {
        val dialogKt = Class.forName("dev.kifranei.ampp.media.GlassPlayerDialogKt", false, kifraneiLoader)
        val styleCls = Class.forName("dev.kifranei.ampp.media.PopupGlassStyle", false, kifraneiLoader)
        val getKey = styleCls.getMethod("getKey")
        val constants = styleCls.enumConstants ?: return@runCatching null
        val styleEnum = constants.firstOrNull { c ->
            (getKey.invoke(c) as? String).equals(style.key, ignoreCase = true)
        } ?: constants.firstOrNull() ?: return@runCatching null
        val popupMethod = dialogKt.declaredMethods.firstOrNull { m ->
            java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                MenuMaterialPolicy.isKifraneiPopupGlassSignature(
                    methodName = m.name,
                    parameterTypeNames = m.parameterTypes.map { it.name },
                    returnTypeName = m.returnType.name,
                )
        }?.apply { isAccessible = true } ?: return@runCatching null
        (popupMethod.invoke(null, modifier, backdropObject, shape, styleEnum) as? Modifier)?.clip(shape)
    }.getOrNull()

    private fun invokeKifraneiPopupGlass(
        modifier: Modifier,
        session: AmppBackdropSession,
        shape: Shape,
        shapeProvider: () -> Shape,
        density: Density,
        style: KifraneiPopupGlassStyle,
        legacy: LegacyDrawBridge,
    ): Modifier {
        val effects: (Any) -> Unit = when (style) {
            KifraneiPopupGlassStyle.BOTTOM_BAR -> { scope ->
                legacy.vibrancyMethod.invoke(null, scope)
                invokeBlur(legacy.blurDefaultMethod, scope, with(density) { 4.dp.toPx() })
                val packedSize = (legacy.scopeSizeMethod.invoke(scope) as? Long) ?: 0L
                val widthPx = Float.fromBits((packedSize ushr 32).toInt())
                val heightPx = Float.fromBits((packedSize and 0xFFFFFFFFL).toInt())
                val minDim = minOf(widthPx, heightPx)
                val maxEdge = with(density) { 24.dp.toPx() }
                val edge = if (minDim > 0f) minOf(maxEdge, minDim * 0.375f) else maxEdge
                if (edge > 0f) {
                    legacy.lensDefaultMethod.invoke(null, scope, edge, edge, false, false, 12, null)
                }
            }
            KifraneiPopupGlassStyle.MORE_MENU -> { scope ->
                legacy.vibrancyMethod.invoke(null, scope)
                invokeBlur(legacy.blurDefaultMethod, scope, with(density) { 24.dp.toPx() })
                val h = with(density) { 12.dp.toPx() }
                val d = with(density) { 20.dp.toPx() }
                legacy.lensDefaultMethod.invoke(null, scope, h, d, false, false, 12, null)
            }
            KifraneiPopupGlassStyle.NO_FROST -> { scope ->
                legacy.vibrancyMethod.invoke(null, scope)
                invokeBlur(legacy.blurDefaultMethod, scope, with(density) { 20.dp.toPx() })
                val h = with(density) { 20.dp.toPx() }
                val d = with(density) { 32.dp.toPx() }
                legacy.lensDefaultMethod.invoke(null, scope, h, d, false, false, 12, null)
            }
        }
        // Match Kifranei's crystal-clear vibrant popup glass on AM++ 1.7.3 (subtle dark veil so white text
        // stays crisp over bright album artwork without muddying vibrancy + lens refraction).
        val surfaceTint = Color(0xFF1C1C1E).copy(alpha = 0.12f)
        val onDrawSurface: DrawScope.() -> Unit = when (style) {
            KifraneiPopupGlassStyle.BOTTOM_BAR, KifraneiPopupGlassStyle.MORE_MENU -> {
                { drawRect(surfaceTint) }
            }
            KifraneiPopupGlassStyle.NO_FROST -> ({})
        }
        return invokeLegacyDrawBackdrop(modifier, session, shape, shapeProvider, effects, onDrawSurface, legacy)
    }

    private fun invokeLegacyDrawBackdrop(
        modifier: Modifier,
        session: AmppBackdropSession,
        shape: Shape,
        shapeProvider: () -> Shape,
        effects: (Any) -> Unit,
        onDrawSurface: DrawScope.() -> Unit,
        legacy: LegacyDrawBridge,
    ): Modifier {
        val types = legacy.drawBackdropDefault.parameterTypes
        val count = types.size
        val args = arrayOfNulls<Any>(count)
        fillDefaultPrimitives(args, types)
        args[0] = modifier
        args[1] = session.backdropObject
        args[2] = shapeProvider
        args[3] = effects
        args[legacy.surfaceParamIndex] = onDrawSurface
        args[count - 2] = MenuMaterialPolicy.drawBackdropDefaultMask(count, legacy.surfaceParamIndex)
        args[count - 1] = null
        return (legacy.drawBackdropDefault.invoke(null, *args) as Modifier).clip(shape)
    }

    private fun fillDefaultPrimitives(args: Array<Any?>, types: Array<Class<*>>) {
        for (i in types.indices) {
            when (types[i]) {
                Int::class.javaPrimitiveType -> args[i] = 0
                Long::class.javaPrimitiveType -> args[i] = 0L
                Boolean::class.javaPrimitiveType -> args[i] = false
                Float::class.javaPrimitiveType -> args[i] = 0f
            }
        }
    }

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

    private fun invokeBlur(blurDefault: Method, scope: Any, blurPx: Float) {
        val types = blurDefault.parameterTypes
        // Signature: blur-3YTHUZs$default(BackdropEffectScope, float, int tileMode, int mask, Object marker)
        val args = arrayOfNulls<Any>(types.size)
        for (i in types.indices) {
            when (types[i]) {
                Int::class.javaPrimitiveType -> args[i] = 0
                Float::class.javaPrimitiveType -> args[i] = 0f
            }
        }
        args[0] = scope
        args[1] = blurPx
        args[types.size - 2] = 2 // default tileMode (bit 1)
        args[types.size - 1] = null
        blurDefault.invoke(null, *args)
    }

    private fun resolveGlassRuntimeHandles(): GlassRuntimeHandles? {
        if (runtimeHandlesResolved) return runtimeHandles
        synchronized(this) {
            if (runtimeHandlesResolved) return runtimeHandles
            runtimeHandles = runCatching {
                val loader = AmppPlugin::class.java.classLoader ?: return@runCatching null
                val fragmentCls = runCatching {
                    Class.forName("dev.amenhancer.module.hook.FragmentGlassRuntime", false, loader)
                }.getOrNull()
                val phoneCls = runCatching {
                    Class.forName("dev.amenhancer.module.hook.PhoneGlassRuntime", false, loader)
                }.getOrNull()
                GlassRuntimeHandles(
                    fragmentLoaded = fragmentCls != null,
                    fragmentFailedField = fragmentCls?.let {
                        runCatching { it.getDeclaredField("failedInstall").apply { isAccessible = true } }.getOrNull()
                    },
                    fragmentSessionsField = fragmentCls?.let {
                        runCatching { it.getDeclaredField("sessions").apply { isAccessible = true } }.getOrNull()
                    },
                    phoneFailedField = phoneCls?.let {
                        runCatching { it.getDeclaredField("failed").apply { isAccessible = true } }.getOrNull()
                    },
                    phoneSessionsField = phoneCls?.let {
                        runCatching { it.getDeclaredField("sessions").apply { isAccessible = true } }.getOrNull()
                    },
                )
            }.getOrNull()
            runtimeHandlesResolved = true
            return runtimeHandles
        }
    }

    private fun isAmppGlassRuntimeHealthy(activity: Activity): Boolean {
        val h = resolveGlassRuntimeHandles() ?: return false
        val fragmentRuntimeFailed = runCatching {
            h.fragmentFailedField?.getBoolean(null) == true
        }.getOrDefault(false)
        if (fragmentRuntimeFailed) return false

        val phoneRuntimeFailed = runCatching {
            val failedSet = h.phoneFailedField?.get(null) as? Set<*>
            failedSet?.contains(activity) == true
        }.getOrDefault(false)
        if (phoneRuntimeFailed) return false

        val hasFragmentSessions = runCatching {
            val sessions = h.fragmentSessionsField?.get(null) as? Map<*, *>
            sessions != null && sessions.isNotEmpty()
        }.getOrDefault(false)

        val hasPhoneSessions = runCatching {
            val sessions = h.phoneSessionsField?.get(null) as? WeakHashMap<*, *>
            sessions?.containsKey(activity) == true
        }.getOrDefault(false)

        return hasFragmentSessions || hasPhoneSessions || h.fragmentLoaded
    }

    internal fun isMiuixAvailable(): Boolean {
        if (miuixChecked) return miuixAvailableCache
        synchronized(this) {
            if (miuixChecked) return miuixAvailableCache
            miuixAvailableCache = runCatching {
                Class.forName("top.yukonga.miuix.kmp.theme.MiuixTheme")
                Class.forName("top.yukonga.miuix.kmp.theme.ThemeController")
                Class.forName("top.yukonga.miuix.kmp.basic.Scaffold")
                true
            }.getOrDefault(false)
            miuixChecked = true
            return miuixAvailableCache
        }
    }

    private fun resolveAmppBackdropBridge(): AmppBackdropBridge? {
        if (bridgeResolved) return bridge
        synchronized(this) {
            if (bridgeResolved) return bridge
            bridge = runCatching {
                val loader = AmppPlugin::class.java.classLoader ?: return@runCatching null

                val viewBackdropClass = Class.forName("com.kyant.backdrop.backdrops.ViewBackdrop", false, loader)
                val ctor2 = viewBackdropClass.declaredConstructors.firstOrNull { c ->
                    c.parameterTypes.size == 2 &&
                        c.parameterTypes[0] == View::class.java &&
                        c.parameterTypes[1].name == "kotlin.jvm.functions.Function1"
                }?.apply { isAccessible = true }
                val ctor3 = viewBackdropClass.declaredConstructors.firstOrNull { c ->
                    c.parameterTypes.size == 3 &&
                        c.parameterTypes[0] == View::class.java &&
                        c.parameterTypes[1].name == "kotlin.jvm.functions.Function1" &&
                        c.parameterTypes[2].name == "kotlin.jvm.functions.Function1"
                }?.apply { isAccessible = true }
                if (ctor2 == null && ctor3 == null) return@runCatching null

                val startMethod = viewBackdropClass.getDeclaredMethod("start").apply { isAccessible = true }
                val closeMethod = viewBackdropClass.getDeclaredMethod("close").apply { isAccessible = true }

                val regularGlassDefault = runCatching {
                    val regOwner = Class.forName("com.kyant.backdrop.regular.RegularGlassKt", false, loader)
                    regOwner.declaredMethods.firstOrNull { m ->
                        val p = m.parameterTypes
                        java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                            m.name.startsWith("regularGlass-") &&
                            m.name.endsWith("\$default") &&
                            p.size >= 8 &&
                            p[0].name == "androidx.compose.ui.Modifier" &&
                            p[1].name == "com.kyant.backdrop.Backdrop" &&
                            p[2].name == "kotlin.jvm.functions.Function0" &&
                            p[3] == Boolean::class.javaPrimitiveType &&
                            p[4] == Float::class.javaPrimitiveType &&
                            p[5] == Boolean::class.javaPrimitiveType &&
                            p[p.size - 2] == Int::class.javaPrimitiveType &&
                            p[p.size - 1] == Any::class.java
                    }?.apply { isAccessible = true }
                }.getOrNull()

                val legacyDraw = runCatching {
                    val drawOwner = Class.forName("com.kyant.backdrop.DrawBackdropModifierKt", false, loader)
                    val drawMethod = drawOwner.declaredMethods.firstOrNull { m ->
                        val p = m.parameterTypes
                        java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                            m.name.startsWith("drawBackdrop-") &&
                            m.name.endsWith("\$default") &&
                            p.size in 15..20 &&
                            p[0].name == "androidx.compose.ui.Modifier" &&
                            p[1].name == "com.kyant.backdrop.Backdrop" &&
                            p[p.size - 2] == Int::class.javaPrimitiveType &&
                            p[p.size - 1] == Any::class.java
                    }?.apply { isAccessible = true } ?: return@runCatching null
                    val surfaceIndex = MenuMaterialPolicy.findOnDrawSurfaceParamIndex(
                        drawMethod.parameterTypes.map { it.name },
                    )
                    if (surfaceIndex < 0) return@runCatching null

                    val effectScopeClass = Class.forName("com.kyant.backdrop.BackdropEffectScope", false, loader)
                    val scopeSizeMethod = effectScopeClass.declaredMethods.firstOrNull { m ->
                        m.name.startsWith("getSize-") && m.parameterTypes.isEmpty() && m.returnType == Long::class.javaPrimitiveType
                    }?.apply { isAccessible = true } ?: return@runCatching null

                    val colorFilterKt = Class.forName("com.kyant.backdrop.effects.ColorFilterKt", false, loader)
                    val vibrancyMethod = colorFilterKt.getDeclaredMethod("vibrancy", effectScopeClass)
                        .apply { isAccessible = true }

                    val blurKt = Class.forName("com.kyant.backdrop.effects.BlurKt", false, loader)
                    val blurDefaultMethod = blurKt.declaredMethods.firstOrNull { m ->
                        val p = m.parameterTypes
                        java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                            m.name.startsWith("blur-") &&
                            m.name.endsWith("\$default") &&
                            p.size >= 4 &&
                            p[0] == effectScopeClass &&
                            p[1] == Float::class.javaPrimitiveType
                    }?.apply { isAccessible = true } ?: return@runCatching null

                    val lensKt = Class.forName("com.kyant.backdrop.effects.LensKt", false, loader)
                    val lensDefaultMethod = lensKt.declaredMethods.firstOrNull { m ->
                        val p = m.parameterTypes
                        java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                            m.name == "lens\$default" &&
                            p.size == 7 &&
                            p[0] == effectScopeClass &&
                            p[1] == Float::class.javaPrimitiveType &&
                            p[2] == Float::class.javaPrimitiveType
                    }?.apply { isAccessible = true } ?: return@runCatching null

                    LegacyDrawBridge(
                        drawBackdropDefault = drawMethod,
                        surfaceParamIndex = surfaceIndex,
                        vibrancyMethod = vibrancyMethod,
                        blurDefaultMethod = blurDefaultMethod,
                        lensDefaultMethod = lensDefaultMethod,
                        scopeSizeMethod = scopeSizeMethod,
                    )
                }.getOrNull()

                val liquidButtonMethod = runCatching {
                    val owner = Class.forName("com.kyant.backdrop.catalog.components.LiquidButtonKt", false, loader)
                    owner.declaredMethods.firstOrNull { m ->
                        java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                            MenuMaterialPolicy.isLiquidButtonSignature(
                                methodName = m.name,
                                parameterTypeNames = m.parameterTypes.map { it.name },
                            )
                    }?.apply { isAccessible = true }
                }.getOrNull()

                if (regularGlassDefault == null && legacyDraw == null) return@runCatching null
                AmppBackdropBridge(
                    viewBackdropCtor2 = ctor2,
                    viewBackdropCtor3 = ctor3,
                    viewBackdropStart = startMethod,
                    viewBackdropClose = closeMethod,
                    regularGlassDefault = regularGlassDefault,
                    legacyDraw = legacyDraw,
                    liquidButtonMethod = liquidButtonMethod,
                )
            }.getOrNull()
            bridgeResolved = true
            return bridge
        }
    }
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
    val method = remember { MenuMaterialResolver.resolveLiquidButtonMethod() }
    if (method != null && session != null) {
        val composer = currentComposer
        method.invoke(
            null,
            onClick,
            session.backdropObject,
            modifier,
            isInteractive,
            tint.value.toLong(),
            surfaceColor.value.toLong(),
            content,
            composer,
            0,
            0,
        )
    } else {
        fallback()
    }
}
