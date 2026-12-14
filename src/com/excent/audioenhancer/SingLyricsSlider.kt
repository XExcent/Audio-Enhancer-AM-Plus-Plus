package com.excent.audioenhancer

import android.view.MotionEvent
import android.view.View
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginHooks
import java.lang.reflect.Modifier

/** Translate the lyrics control position without changing the host's global minimum or animations. */
internal class SingLyricsSlider(
    private val config: () -> SingConfig,
    private val active: () -> Boolean,
    private val onDrag: (Float) -> Unit,
) {
    private val dragging = ThreadLocal<Boolean>()
    private var floor = 0f

    fun currentPosition(): Float {
        val cfg = config()
        // Invert both halves of mapNativeSlider. For independent mixes use their gain difference.
        val position = if (cfg.twoWaySlider) {
            (1f + cfg.vocalVolume - cfg.accompanimentVolume) * 0.5f
        } else cfg.vocalVolume
        return hostPosition(position.coerceIn(0f, 1f))
    }

    fun level(raw: Float): Float {
        val cfg = config()
        return when {
            cfg.allowZeroFloor && raw <= maxOf(0.005f, floor + 0.002f) -> 0f
            cfg.twoWaySlider && raw >= 0.995f -> 1f
            else -> raw.coerceIn(0f, 1f)
        }
    }

    // Apple Music treats a fraction of exactly 1 on release as a request to exit Sing.
    // Keep the view one float below that threshold, while the mixer receives exactly 1.
    fun hostPosition(level: Float): Float =
        if (level == 1f && config().twoWaySlider) Math.nextDown(1f) else level

    fun install(control: Class<*>, api: PluginHooks, group: HookGroup, gestureName: String?): Boolean {
        val floatType = Float::class.javaPrimitiveType!!
        floor = control.declaredFields.filter { Modifier.isStatic(it.modifiers) && it.type == floatType }
            .mapNotNull { runCatching { it.isAccessible = true; it.getFloat(null) }.getOrNull() }
            .filter { it in 0.02f..0.25f }.distinct().singleOrNull() ?: 0f

        val setter = control.getDeclaredMethod("setSliderFraction", floatType)
        // The anonymous listener is absent from MemberClasses. Its suffix changed in 1631.
        val scanned = gestureName?.let { name ->
            runCatching { Class.forName(name, false, control.classLoader) }.getOrNull()
        }
        val anonymous = scanned ?: runCatching {
            Class.forName("${control.name}\$e", false, control.classLoader)
        }.getOrNull()
        val scroll = (control.declaredClasses.asSequence() + listOfNotNull(anonymous)).distinct()
            .filter { View.OnTouchListener::class.java.isAssignableFrom(it) }
            .filter { listener -> listener.declaredFields.any { it.type == control } }
            .mapNotNull {
                runCatching {
                    it.getDeclaredMethod("onScroll", MotionEvent::class.java, MotionEvent::class.java, floatType, floatType)
                }.getOrNull()
            }.singleOrNull() ?: return false

        // Only setters reached from this gesture should affect the mix. The same setter is
        // also used during expand/collapse animations, including when Sing is first enabled.
        group.add(api.intercept(scroll, false) { chain ->
            if (!active() || dragging.get() == true) return@intercept chain.proceed()
            dragging.set(true)
            try {
                chain.proceed()
            } finally {
                dragging.remove()
            }
        })
        group.add(api.hook(setter, false, object : PluginHook {
            override fun before(call: PluginCall) {
                if (dragging.get() != true || !active()) return
                val raw = call.arguments.firstOrNull() as? Float ?: return
                if (!raw.isFinite()) return
                val value = level(raw)
                call.arguments[0] = hostPosition(value)
                onDrag(value)
            }
        }))
        return true
    }
}
