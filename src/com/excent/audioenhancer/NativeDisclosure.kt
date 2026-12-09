package com.excent.audioenhancer

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.graphics.Matrix
import android.view.View
import android.view.ViewGroup
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import android.view.animation.Transformation
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.TransformOrigin

/** Reuse the buttons and window animations of the 1626 AppCompat quality disclosure. */
internal class NativeDisclosure private constructor(
    val buttons: ViewGroup, val settings: View, val ok: View,
    private val enter: Animation?, private val exit: Animation?,
) {
    private val transform = Transformation()
    private val matrix = FloatArray(9)
    private var enterInitW = 0
    private var enterInitH = 0
    private var exitInitW = 0
    private var exitInitH = 0

    fun duration(entering: Boolean): Int = animation(entering)?.computeDurationHint()?.toInt() ?: 0
    private fun animation(entering: Boolean) = if (entering) enter else exit

    fun apply(layer: GraphicsLayerScope, entering: Boolean, fraction: Float) {
        val anim = animation(entering) ?: return
        val w = layer.size.width.toInt()
        val h = layer.size.height.toInt()
        if (w <= 0 || h <= 0) return
        val prevW = if (entering) enterInitW else exitInitW
        val prevH = if (entering) enterInitH else exitInitH
        if (!anim.isInitialized || prevW != w || prevH != h) {
            anim.initialize(w, h, w, h)
            anim.startTime = 0
            anim.fillAfter = true
            if (entering) {
                enterInitW = w
                enterInitH = h
            } else {
                exitInitW = w
                exitInitH = h
            }
        }
        transform.clear()
        anim.getTransformation((anim.computeDurationHint() * fraction.coerceIn(0f, 1f)).toLong(), transform)
        transform.matrix.getValues(matrix)
        with(layer) {
            transformOrigin = TransformOrigin(0f, 0f)
            scaleX = matrix[Matrix.MSCALE_X]
            scaleY = matrix[Matrix.MSCALE_Y]
            translationX = matrix[Matrix.MTRANS_X]
            translationY = matrix[Matrix.MTRANS_Y]
            alpha = transform.alpha
        }
    }

    companion object {
        fun from(
            context: Context,
            resources: PlayerBadgeResources,
            resolver: HostResolver? = null,
        ): NativeDisclosure? = runCatching {
            val click = DialogInterface.OnClickListener::class.java
            val target = resolver?.resolveDialogBuilder()
            val builder: Any
            val setPositive: java.lang.reflect.Method
            val setNegativeId: java.lang.reflect.Method?
            val setNegativeText: java.lang.reflect.Method?
            val createMethod: java.lang.reflect.Method
            if (target != null) {
                builder = target.ctor.newInstance(context)
                setPositive = target.setPositiveButton
                setNegativeId = target.setNegativeButtonId
                setNegativeText = target.setNegativeButtonText
                createMethod = target.createMethod
            } else {
                val type = context.classLoader.loadClass("androidx.appcompat.app.d\$a")
                builder = type.getConstructor(Context::class.java).newInstance(context)
                setPositive = type.getMethod("setPositiveButton", Int::class.javaPrimitiveType, click)
                setNegativeId = runCatching {
                    type.getMethod("setNegativeButton", Int::class.javaPrimitiveType, click)
                }.getOrNull()
                setNegativeText = runCatching {
                    type.getMethod("b", CharSequence::class.java, click)
                }.getOrNull()
                createMethod = type.getMethod("create")
            }
            val okId = resources.resolveStringId(context, PlayerBadgeResources.STRING_OK)
            setPositive.invoke(builder, okId, null)
            val settingsId = resources.resolveStringId(context, PlayerBadgeResources.STRING_SETTINGS)
            when {
                settingsId != 0 && setNegativeId != null -> setNegativeId.invoke(builder, settingsId, null)
                setNegativeText != null -> setNegativeText.invoke(builder, resources.settingsButtonLabel(context), null)
                setNegativeId != null -> setNegativeId.invoke(builder, android.R.string.cancel, null)
                else -> return@runCatching null
            }
            val template = createMethod.invoke(builder) as Dialog
            // Inflate the host panel without showing a second window or intercepting Dialog.show.
            template.create()
            val ok = requireNotNull(template.findViewById<View>(android.R.id.button1))
            val settings = requireNotNull(template.findViewById<View>(android.R.id.button2))
            val panel = ok.parent as ViewGroup
            require(settings.parent === panel)
            (panel.parent as ViewGroup).removeView(panel)
            ok.setOnClickListener(null)
            settings.setOnClickListener(null)
            ok.isFocusableInTouchMode = false
            settings.isFocusableInTouchMode = false
            val theme = template.context
            val windowStyle = theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowAnimationStyle))
            val style = try { windowStyle.getResourceId(0, android.R.style.Animation_Dialog) }
                        finally { windowStyle.recycle() }
            val attrs = theme.obtainStyledAttributes(style, intArrayOf(android.R.attr.windowEnterAnimation, android.R.attr.windowExitAnimation))
            fun load(index: Int) = attrs.getResourceId(index, 0).takeIf { it != 0 }?.let {
                runCatching { AnimationUtils.loadAnimation(theme, it) }.getOrNull()
            }
            try { NativeDisclosure(panel, settings, ok, load(0), load(1)) } finally { attrs.recycle() }
        }.getOrNull()
    }
}
