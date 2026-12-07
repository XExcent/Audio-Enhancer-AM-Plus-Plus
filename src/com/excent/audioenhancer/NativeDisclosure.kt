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

    fun duration(entering: Boolean): Int = animation(entering)?.computeDurationHint()?.toInt() ?: 0
    private fun animation(entering: Boolean) = if (entering) enter else exit

    fun apply(layer: GraphicsLayerScope, entering: Boolean, fraction: Float) {
        val anim = animation(entering) ?: return
        val w = layer.size.width.toInt()
        val h = layer.size.height.toInt()
        if (w <= 0 || h <= 0) return
        if (!anim.isInitialized) {
            anim.initialize(w, h, w, h)
            anim.startTime = 0
            anim.fillAfter = true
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
        fun from(context: Context, resources: PlayerBadgeResources): NativeDisclosure? = runCatching {
            val type = context.classLoader.loadClass("androidx.appcompat.app.d\$a")
            val builder = type.getConstructor(Context::class.java).newInstance(context)
            val click = DialogInterface.OnClickListener::class.java
            val okId = context.resources.getIdentifier("OK", "string", context.packageName)
            type.getMethod("setPositiveButton", Int::class.javaPrimitiveType, click).invoke(builder, okId, null)
            type.getMethod("b", CharSequence::class.java, click).invoke(builder, resources.settingsButtonLabel(context), null)
            val template = type.getMethod("create").invoke(builder) as Dialog
            // Inflate the host panel without showing a second window or intercepting Dialog.show.
            template.create()
            val ok = requireNotNull(template.findViewById<View>(android.R.id.button1))
            val settings = requireNotNull(template.findViewById<View>(android.R.id.button2))
            val panel = ok.parent as ViewGroup
            require(settings.parent === panel)
            (panel.parent as ViewGroup).removeView(panel)
            ok.setOnClickListener(null)
            settings.setOnClickListener(null)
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
