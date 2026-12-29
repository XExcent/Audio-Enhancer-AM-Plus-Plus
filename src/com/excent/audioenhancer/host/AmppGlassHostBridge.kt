package com.excent.audioenhancer.host

import android.app.Activity
import android.os.Build
import android.view.View
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import java.lang.reflect.Modifier as ReflectModifier
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host Anti-Corruption Layer for AM++ bottom-bar liquid glass (1.7.2+ RegularGlass and
 * 1.6.9–1.7.1 DrawBackdropModifier), Kifranei {@code dev.kifranei.ampp.media} popup glass,
 * AM++ host {@code LiquidButton}, and Miuix availability checks.
 */
internal object AmppGlassHostBridge {
    private const val KIFRANEI_PLUGIN_ID = "dev.kifranei.ampp.media"
    private const val STYLE_MORE_MENU = "more_menu"
    private const val STYLE_NO_FROST = "no_frost"
    private const val STYLE_BOTTOM_BAR = "bottom_bar"

    /** Pure policy callbacks injected by the caller so {@code host} never depends on {@code ui}. */
    class PolicyCallbacks(
        val findOnDrawSurfaceIndex: (List<String>) -> Int,
        val isLiquidButton: (String, List<String>) -> Boolean,
        val regularGlassDefaultMask: (Int) -> Int,
        val drawBackdropDefaultMask: (Int, Int) -> Int,
        val isKifraneiPopupGlass: (String, List<String>, String) -> Boolean,
        val parseKifraneiStyleKey: (String) -> String?,
    )

    /** Live handle for an active AM++ ViewBackdrop recording a sibling source view. */
    class BackdropHandle(val backdropObject: Any, private val closeMethod: Method) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) runCatching { closeMethod.invoke(backdropObject) }
        }
    }

    /** Opaque handle for the resolved AM++ host {@code LiquidButton-*} method. */
    class LiquidButtonHandle internal constructor(internal val method: Method)

    private class LegacyDrawBridge(
        val drawBackdropDefault: Method, val surfaceParamIndex: Int, val vibrancyMethod: Method,
        val blurDefaultMethod: Method, val lensDefaultMethod: Method, val scopeSizeMethod: Method,
    )

    private class AmppBackdropBridge(
        val viewBackdropCtor2: Constructor<*>?, val viewBackdropCtor3: Constructor<*>?,
        val viewBackdropStart: Method, val viewBackdropClose: Method,
        val regularGlassDefault: Method?, val legacyDraw: LegacyDrawBridge?, val liquidButtonMethod: Method?,
    )

    private class GlassRuntimeHandles(
        val fragmentLoaded: Boolean, val fragmentFailedField: Field?, val fragmentSessionsField: Field?,
        val phoneFailedField: Field?, val phoneSessionsField: Field?,
    )

    private class CacheState {
        @Volatile var bridgeResolved = false
        @Volatile var bridge: AmppBackdropBridge? = null
        @Volatile var liveKifraneiLoaderRef: WeakReference<ClassLoader>? = null
        @Volatile var runtimeHandlesResolved = false
        @Volatile var runtimeHandles: GlassRuntimeHandles? = null
        @Volatile var miuixAvailable: Boolean? = null
    }

    private val cache = CacheState()

    fun detectActiveKifraneiGlassStyleKey(runtime: PluginContext?, policy: PolicyCallbacks): String? {
        if (runtime == null) {
            cache.liveKifraneiLoaderRef = null
            return null
        }
        val settingsFile = runCatching { runtime.dataDirectory?.parentFile }.getOrNull()
            ?.let { File(File(it, KIFRANEI_PLUGIN_ID), "settings.json") }

        // 1. Check live AM++ PluginManager.sessions so disabled/uninstalled/failed Kifranei never triggers.
        val liveSessionState: Pair<Boolean, Any?>? = runCatching {
            val outerField = runtime.javaClass.declaredFields.firstOrNull {
                it.type.name == "dev.amenhancer.plugin.runtime.PluginManager" || it.name == "this$0"
            } ?: return@runCatching null
            outerField.isAccessible = true
            val manager = outerField.get(runtime) ?: return@runCatching null
            val sessions = declaredField(manager.javaClass, "sessions")?.get(manager) as? Map<*, *>
                ?: return@runCatching null
            val sess = sessions[KIFRANEI_PLUGIN_ID] ?: sessions.values.firstOrNull { c ->
                c?.let { declaredField(it.javaClass, "plugin")?.get(it) }
                    ?.javaClass?.name?.startsWith("$KIFRANEI_PLUGIN_ID.") == true
            } ?: return@runCatching Pair(false, null)
            val stateName = runCatching {
                (sess.javaClass.getMethod("getState").invoke(sess) as? Enum<*>)?.name
            }.getOrNull()
            if (stateName in setOf("FAILED", "BLOCKED", "DISABLED", "UNSUPPORTED")) {
                return@runCatching Pair(false, null)
            }
            val pluginObj = declaredField(sess.javaClass, "plugin")?.get(sess)
                ?: return@runCatching Pair(false, null)
            Pair(true, pluginObj)
        }.getOrNull()

        if (liveSessionState != null && !liveSessionState.first) {
            cache.liveKifraneiLoaderRef = null
            return null
        }
        val pluginObj = liveSessionState?.second
        val kifraneiLoader = pluginObj?.javaClass?.classLoader

        // 2. Read Kifranei's live settings.json so style changes take effect immediately.
        if (settingsFile != null && settingsFile.isFile) {
            val parsedKey = runCatching { policy.parseKifraneiStyleKey(settingsFile.readText(Charsets.UTF_8)) }.getOrNull()
            cache.liveKifraneiLoaderRef = if (parsedKey != null) kifraneiLoader?.let(::WeakReference) else null
            return parsedKey
        }

        // 3. Fallback when Kifranei session is live before settings.json exists: inspect live MediaSettings.
        if (pluginObj == null || kifraneiLoader == null) {
            cache.liveKifraneiLoaderRef = null
            return null
        }
        val fromLiveConfig = runCatching {
            val cfg = declaredField(pluginObj.javaClass, "configured")?.get(pluginObj) ?: return@runCatching null
            if (cfg.javaClass.getMethod("getPlayerGlass").invoke(cfg) != true) return@runCatching null
            val styleObj = cfg.javaClass.getMethod("getPopupGlassStyle").invoke(cfg) ?: return@runCatching null
            (styleObj.javaClass.getMethod("getKey").invoke(styleObj) as? String) ?: STYLE_BOTTOM_BAR
        }.getOrNull()
        cache.liveKifraneiLoaderRef = if (fromLiveConfig != null) WeakReference(kifraneiLoader) else null
        return fromLiveConfig
    }

    fun isAmppGlassRuntimeHealthy(activity: Activity): Boolean {
        val h = resolveGlassRuntimeHandles() ?: return false
        if (runCatching { h.fragmentFailedField?.getBoolean(null) == true }.getOrDefault(false)) return false
        if (runCatching { (h.phoneFailedField?.get(null) as? Set<*>)?.contains(activity) == true }.getOrDefault(false)) {
            return false
        }
        val hasFragmentSessions = runCatching {
            (h.fragmentSessionsField?.get(null) as? Map<*, *>)?.isNotEmpty() == true
        }.getOrDefault(false)
        val hasPhoneSessions = runCatching {
            (h.phoneSessionsField?.get(null) as? WeakHashMap<*, *>)?.containsKey(activity) == true
        }.getOrDefault(false)
        return hasFragmentSessions || hasPhoneSessions || h.fragmentLoaded
    }

    fun isMiuixAvailable(): Boolean {
        cache.miuixAvailable?.let { return it }
        synchronized(this) {
            cache.miuixAvailable?.let { return it }
            val available = runCatching {
                Class.forName("top.yukonga.miuix.kmp.theme.MiuixTheme")
                Class.forName("top.yukonga.miuix.kmp.theme.ThemeController")
                Class.forName("top.yukonga.miuix.kmp.basic.Scaffold")
                true
            }.getOrDefault(false)
            cache.miuixAvailable = available
            return available
        }
    }

    fun isBackdropBridgeAvailable(policy: PolicyCallbacks): Boolean =
        resolveAmppBackdropBridge(policy) != null

    fun resolveLiquidButton(policy: PolicyCallbacks): LiquidButtonHandle? =
        resolveAmppBackdropBridge(policy)?.liquidButtonMethod?.let(::LiquidButtonHandle)

    fun invokeLiquidButton(
        handle: LiquidButtonHandle, onClick: () -> Unit, backdropObject: Any, modifier: Modifier,
        isInteractive: Boolean, tintValue: Long, surfaceColorValue: Long, content: Any, composer: Any,
    ) {
        handle.method.invoke(
            null, onClick, backdropObject, modifier, isInteractive,
            tintValue, surfaceColorValue, content, composer, 0, 0,
        )
    }

    fun startAmppBackdrop(sourceView: View, onFailure: (Throwable) -> Unit, policy: PolicyCallbacks): BackdropHandle? {
        if (Build.VERSION.SDK_INT < 33 || !sourceView.isHardwareAccelerated) return null
        val resolved = resolveAmppBackdropBridge(policy) ?: return null
        return runCatching {
            val instance = when {
                resolved.viewBackdropCtor2 != null -> resolved.viewBackdropCtor2.newInstance(sourceView, onFailure)
                resolved.viewBackdropCtor3 != null -> resolved.viewBackdropCtor3.newInstance(sourceView, onFailure, null)
                else -> return null
            }
            val handle = BackdropHandle(instance, resolved.viewBackdropClose)
            try {
                resolved.viewBackdropStart.invoke(instance)
                handle
            } catch (failure: Throwable) {
                handle.close()
                throw failure
            }
        }.getOrNull()
    }

    fun applyAmppBottomBarGlassModifier(
        modifier: Modifier, backdropObject: Any, shape: Shape, density: Density,
        panelBlurDp: Int, isDark: Boolean, diffusionPercent: Int, clearMaterial: Boolean,
        kifraneiStyleKey: String?, policy: PolicyCallbacks, onFailure: (Throwable) -> Unit,
    ): Modifier? {
        val resolved = resolveAmppBackdropBridge(policy) ?: return null
        var lastError: Throwable? = null
        val shapeProvider: () -> Shape = { shape }

        // Priority 1: Kifranei popup glass styles (vibrancy + blur + lens via host drawBackdrop).
        if (kifraneiStyleKey != null) {
            resolved.legacyDraw?.let { legacy ->
                runCatching {
                    invokeKifraneiPopupGlass(
                        modifier, backdropObject, shape, shapeProvider, density,
                        kifraneiStyleKey, legacy, policy.drawBackdropDefaultMask,
                    )
                }.onFailure { lastError = it }.getOrNull()?.let { return it }
            }
            cache.liveKifraneiLoaderRef?.get()?.let { loader ->
                invokeLiveKifraneiPluginPopupGlass(
                    modifier, backdropObject, shape, kifraneiStyleKey, loader, policy.isKifraneiPopupGlass,
                )?.let { return it }
            }
        }

        // Priority 2: AM++ 1.7.2+ Glasmio RegularGlass (supports both Regular and Clear styles).
        resolved.regularGlassDefault?.let { regular ->
            runCatching {
                val types = regular.parameterTypes
                val args = defaultArgs(types)
                args[0] = modifier
                args[1] = backdropObject
                args[2] = shapeProvider
                args[3] = isDark
                args[4] = diffusionPercent.coerceIn(0, 100) / 100f
                args[5] = clearMaterial
                args[types.size - 2] = policy.regularGlassDefaultMask(types.size)
                (regular.invoke(null, *args) as Modifier).clip(shape)
            }.onFailure { lastError = it }.getOrNull()?.let { return it }
        }

        // Priority 3: AM++ 1.6.9–1.7.1 legacy DrawBackdropModifier (also honors clearMaterial).
        resolved.legacyDraw?.let { legacy ->
            runCatching {
                val blurPx = with(density) { panelBlurDp.coerceIn(0, 24).dp.toPx() }
                val maxLensPx = with(density) { 24.dp.toPx() }
                val surfaceTint = when {
                    clearMaterial -> Color.Transparent
                    isDark -> Color(0xFF121212).copy(alpha = 0.24f)
                    else -> Color(0xFFFAFAFA).copy(alpha = 0.24f)
                }
                val effects: (Any) -> Unit = { scope ->
                    legacy.vibrancyMethod.invoke(null, scope)
                    if (blurPx > 0f) invokeBlur(legacy.blurDefaultMethod, scope, blurPx)
                    applyAutoLens(legacy, scope, maxLensPx)
                }
                val onDrawSurface: DrawScope.() -> Unit =
                    if (clearMaterial) ({}) else ({ drawRect(surfaceTint) })
                invokeLegacyDrawBackdrop(
                    modifier, backdropObject, shape, shapeProvider,
                    effects, onDrawSurface, legacy, policy.drawBackdropDefaultMask,
                )
            }.onFailure { lastError = it }.getOrNull()?.let { return it }
        }

        lastError?.let(onFailure)
        return null
    }

    fun invokeLiveKifraneiPluginPopupGlass(
        modifier: Modifier, backdropObject: Any, shape: Shape, styleKey: String,
        kifraneiLoader: ClassLoader, isKifraneiPopupGlass: (String, List<String>, String) -> Boolean,
    ): Modifier? = runCatching {
        val dialogKt = Class.forName("dev.kifranei.ampp.media.GlassPlayerDialogKt", false, kifraneiLoader)
        val styleCls = Class.forName("dev.kifranei.ampp.media.PopupGlassStyle", false, kifraneiLoader)
        val getKey = styleCls.getMethod("getKey")
        val constants = styleCls.enumConstants ?: return@runCatching null
        val styleEnum = constants.firstOrNull { (getKey.invoke(it) as? String).equals(styleKey, ignoreCase = true) }
            ?: constants.firstOrNull() ?: return@runCatching null
        val popupMethod = staticMethod(dialogKt) { m ->
            isKifraneiPopupGlass(m.name, m.parameterTypes.map { it.name }, m.returnType.name)
        } ?: return@runCatching null
        (popupMethod.invoke(null, modifier, backdropObject, shape, styleEnum) as? Modifier)?.clip(shape)
    }.getOrNull()

    private fun invokeKifraneiPopupGlass(
        modifier: Modifier, backdropObject: Any, shape: Shape, shapeProvider: () -> Shape,
        density: Density, styleKey: String, legacy: LegacyDrawBridge, drawBackdropDefaultMask: (Int, Int) -> Int,
    ): Modifier {
        val isMoreMenu = styleKey.equals(STYLE_MORE_MENU, ignoreCase = true)
        val isNoFrost = styleKey.equals(STYLE_NO_FROST, ignoreCase = true)
        val blurPx = with(density) { (if (isMoreMenu) 24 else if (isNoFrost) 20 else 4).dp.toPx() }
        val effects: (Any) -> Unit = { scope ->
            legacy.vibrancyMethod.invoke(null, scope)
            invokeBlur(legacy.blurDefaultMethod, scope, blurPx)
            when {
                isMoreMenu -> legacy.lensDefaultMethod.invoke(
                    null, scope, with(density) { 12.dp.toPx() }, with(density) { 20.dp.toPx() }, false, false, 12, null,
                )
                isNoFrost -> legacy.lensDefaultMethod.invoke(
                    null, scope, with(density) { 20.dp.toPx() }, with(density) { 32.dp.toPx() }, false, false, 12, null,
                )
                else -> applyAutoLens(legacy, scope, with(density) { 24.dp.toPx() })
            }
        }
        val surfaceTint = Color(0xFF1C1C1E).copy(alpha = 0.12f)
        val onDrawSurface: DrawScope.() -> Unit = if (isNoFrost) ({}) else ({ drawRect(surfaceTint) })
        return invokeLegacyDrawBackdrop(
            modifier, backdropObject, shape, shapeProvider, effects, onDrawSurface, legacy, drawBackdropDefaultMask,
        )
    }

    private fun applyAutoLens(legacy: LegacyDrawBridge, scope: Any, maxEdgePx: Float) {
        val packed = (legacy.scopeSizeMethod.invoke(scope) as? Long) ?: 0L
        val minDim = minOf(Float.fromBits((packed ushr 32).toInt()), Float.fromBits((packed and 0xFFFFFFFFL).toInt()))
        val edge = if (minDim > 0f) minOf(maxEdgePx, minDim * 0.375f) else maxEdgePx
        if (edge > 0f) legacy.lensDefaultMethod.invoke(null, scope, edge, edge, false, false, 12, null)
    }

    private fun invokeLegacyDrawBackdrop(
        modifier: Modifier, backdropObject: Any, shape: Shape, shapeProvider: () -> Shape,
        effects: (Any) -> Unit, onDrawSurface: DrawScope.() -> Unit,
        legacy: LegacyDrawBridge, drawBackdropDefaultMask: (Int, Int) -> Int,
    ): Modifier {
        val types = legacy.drawBackdropDefault.parameterTypes
        val args = defaultArgs(types)
        args[0] = modifier
        args[1] = backdropObject
        args[2] = shapeProvider
        args[3] = effects
        args[legacy.surfaceParamIndex] = onDrawSurface
        args[types.size - 2] = drawBackdropDefaultMask(types.size, legacy.surfaceParamIndex)
        return (legacy.drawBackdropDefault.invoke(null, *args) as Modifier).clip(shape)
    }

    private fun invokeBlur(blurDefault: Method, scope: Any, blurPx: Float) {
        val args = defaultArgs(blurDefault.parameterTypes)
        args[0] = scope
        args[1] = blurPx
        args[args.size - 2] = 2 // default tileMode (bit 1)
        blurDefault.invoke(null, *args)
    }

    private fun defaultArgs(types: Array<Class<*>>): Array<Any?> = Array(types.size) { i ->
        when (types[i]) {
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Boolean::class.javaPrimitiveType -> false
            Float::class.javaPrimitiveType -> 0f
            else -> null
        }
    }

    private fun resolveGlassRuntimeHandles(): GlassRuntimeHandles? {
        if (cache.runtimeHandlesResolved) return cache.runtimeHandles
        synchronized(this) {
            if (cache.runtimeHandlesResolved) return cache.runtimeHandles
            cache.runtimeHandles = runCatching {
                val loader = AmppPlugin::class.java.classLoader ?: return@runCatching null
                val fragmentCls = loadClass("dev.amenhancer.module.hook.FragmentGlassRuntime", loader)
                val phoneCls = loadClass("dev.amenhancer.module.hook.PhoneGlassRuntime", loader)
                GlassRuntimeHandles(
                    fragmentCls != null,
                    fragmentCls?.let { declaredField(it, "failedInstall") },
                    fragmentCls?.let { declaredField(it, "sessions") },
                    phoneCls?.let { declaredField(it, "failed") },
                    phoneCls?.let { declaredField(it, "sessions") },
                )
            }.getOrNull()
            cache.runtimeHandlesResolved = true
            return cache.runtimeHandles
        }
    }

    private fun resolveAmppBackdropBridge(policy: PolicyCallbacks): AmppBackdropBridge? {
        if (cache.bridgeResolved) return cache.bridge
        synchronized(this) {
            if (cache.bridgeResolved) return cache.bridge
            cache.bridge = runCatching {
                val loader = AmppPlugin::class.java.classLoader ?: return@runCatching null
                val viewBackdropClass = Class.forName("com.kyant.backdrop.backdrops.ViewBackdrop", false, loader)
                val ctor2 = findViewBackdropCtor(viewBackdropClass, 2)
                val ctor3 = findViewBackdropCtor(viewBackdropClass, 3)
                if (ctor2 == null && ctor3 == null) return@runCatching null
                val startMethod = viewBackdropClass.getDeclaredMethod("start").apply { isAccessible = true }
                val closeMethod = viewBackdropClass.getDeclaredMethod("close").apply { isAccessible = true }
                val regularGlass = resolveRegularGlassMethod(loader)
                val legacyDraw = resolveLegacyDrawBridge(loader, policy.findOnDrawSurfaceIndex)
                val liquidButton = resolveLiquidButtonMethod(loader, policy.isLiquidButton)
                if (regularGlass == null && legacyDraw == null) return@runCatching null
                AmppBackdropBridge(ctor2, ctor3, startMethod, closeMethod, regularGlass, legacyDraw, liquidButton)
            }.getOrNull()
            cache.bridgeResolved = true
            return cache.bridge
        }
    }

    private fun findViewBackdropCtor(cls: Class<*>, arity: Int): Constructor<*>? =
        cls.declaredConstructors.firstOrNull { c ->
            val p = c.parameterTypes
            p.size == arity && p[0] == View::class.java &&
                (1 until arity).all { p[it].name == "kotlin.jvm.functions.Function1" }
        }?.apply { isAccessible = true }

    private fun resolveRegularGlassMethod(loader: ClassLoader): Method? = runCatching {
        staticMethod(Class.forName("com.kyant.backdrop.regular.RegularGlassKt", false, loader)) { m ->
            val p = m.parameterTypes
            m.name.startsWith("regularGlass-") && m.name.endsWith("\$default") && p.size >= 8 &&
                p[0].name == "androidx.compose.ui.Modifier" && p[1].name == "com.kyant.backdrop.Backdrop" &&
                p[2].name == "kotlin.jvm.functions.Function0" && p[3] == Boolean::class.javaPrimitiveType &&
                p[4] == Float::class.javaPrimitiveType && p[5] == Boolean::class.javaPrimitiveType &&
                p[p.size - 2] == Int::class.javaPrimitiveType && p[p.size - 1] == Any::class.java
        }
    }.getOrNull()

    private fun resolveLegacyDrawBridge(
        loader: ClassLoader,
        findOnDrawSurfaceIndex: (List<String>) -> Int,
    ): LegacyDrawBridge? = runCatching {
        val drawMethod = staticMethod(Class.forName("com.kyant.backdrop.DrawBackdropModifierKt", false, loader)) { m ->
            val p = m.parameterTypes
            m.name.startsWith("drawBackdrop-") && m.name.endsWith("\$default") && p.size in 15..20 &&
                p[0].name == "androidx.compose.ui.Modifier" && p[1].name == "com.kyant.backdrop.Backdrop" &&
                p[p.size - 2] == Int::class.javaPrimitiveType && p[p.size - 1] == Any::class.java
        } ?: return@runCatching null
        val surfaceIndex = findOnDrawSurfaceIndex(drawMethod.parameterTypes.map { it.name })
        if (surfaceIndex < 0) return@runCatching null

        val scopeCls = Class.forName("com.kyant.backdrop.BackdropEffectScope", false, loader)
        val scopeSize = scopeCls.declaredMethods.firstOrNull { m ->
            m.name.startsWith("getSize-") && m.parameterTypes.isEmpty() && m.returnType == Long::class.javaPrimitiveType
        }?.apply { isAccessible = true } ?: return@runCatching null
        val vibrancy = Class.forName("com.kyant.backdrop.effects.ColorFilterKt", false, loader)
            .getDeclaredMethod("vibrancy", scopeCls).apply { isAccessible = true }
        val blur = staticMethod(Class.forName("com.kyant.backdrop.effects.BlurKt", false, loader)) { m ->
            val p = m.parameterTypes
            m.name.startsWith("blur-") && m.name.endsWith("\$default") &&
                p.size >= 4 && p[0] == scopeCls && p[1] == Float::class.javaPrimitiveType
        } ?: return@runCatching null
        val lens = staticMethod(Class.forName("com.kyant.backdrop.effects.LensKt", false, loader)) { m ->
            val p = m.parameterTypes
            m.name == "lens\$default" && p.size == 7 && p[0] == scopeCls &&
                p[1] == Float::class.javaPrimitiveType && p[2] == Float::class.javaPrimitiveType
        } ?: return@runCatching null
        LegacyDrawBridge(drawMethod, surfaceIndex, vibrancy, blur, lens, scopeSize)
    }.getOrNull()

    private fun resolveLiquidButtonMethod(
        loader: ClassLoader,
        isLiquidButton: (String, List<String>) -> Boolean,
    ): Method? = runCatching {
        staticMethod(Class.forName("com.kyant.backdrop.catalog.components.LiquidButtonKt", false, loader)) { m ->
            isLiquidButton(m.name, m.parameterTypes.map { it.name })
        }
    }.getOrNull()

    private fun staticMethod(cls: Class<*>, predicate: (Method) -> Boolean): Method? =
        cls.declaredMethods.firstOrNull { m -> ReflectModifier.isStatic(m.modifiers) && predicate(m) }
            ?.apply { isAccessible = true }

    private fun loadClass(name: String, loader: ClassLoader): Class<*>? =
        runCatching { Class.forName(name, false, loader) }.getOrNull()

    private fun declaredField(cls: Class<*>, name: String): Field? =
        runCatching { cls.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
}
