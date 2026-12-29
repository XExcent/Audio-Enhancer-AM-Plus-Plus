package com.excent.audioenhancer

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * M3E-styled floating dual-slider mixer bottom sheet shown inside Apple Music
 * (e.g., on long-pressing the lyrics-page `VocalAttenuationControl` mic button),
 * enabling real-time independent adjustment of Vocal Volume (0–100%) and
 * Accompaniment Volume (0–100%) with connected segmented presets and Material You accent.
 */
internal object SingMixerOverlay {
    private val activeDialog = AtomicReference<Dialog?>(null)

    fun show(anchorContext: Context, controller: SingController) {
        val activity = findActivity(anchorContext) ?: return
        if (activity.isFinishing || activity.isDestroyed) return

        activeDialog.getAndSet(null)?.let {
            try {
                if (it.isShowing) it.dismiss()
            } catch (_: Throwable) {}
        }

        val dp = activity.resources.displayMetrics.density
        fun dpPx(v: Float): Int = (v * dp).roundToInt()

        val accentColor = resolveDynamicAccent(activity)
        val onAccentColor = resolveOnAccent(activity, accentColor)
        val surfaceBg = Color.argb(246, 22, 23, 28)
        val surfaceHigh = Color.argb(255, 36, 39, 48)
        val borderStroke = Color.argb(115, 255, 255, 255)
        val textPrimary = Color.argb(255, 245, 246, 250)
        val textSecondary = Color.argb(255, 162, 168, 184)

        val outerWrap = FrameLayout(activity).apply {
            setPadding(dpPx(12f), dpPx(8f), dpPx(12f), dpPx(18f))
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpPx(20f), dpPx(12f), dpPx(20f), dpPx(18f))
            background = GradientDrawable().apply {
                setColor(surfaceBg)
                cornerRadius = dpPx(28f).toFloat()
                setStroke(dpPx(1f), Color.argb(38, 255, 255, 255))
            }
        }

        // Top drag handle pill
        val handle = View(activity).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(72, 255, 255, 255))
                cornerRadius = dpPx(2f).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dpPx(36f), dpPx(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dpPx(14f)
            }
        }
        card.addView(handle)

        // Header Row: Title + Pill Active Toggle
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleView = TextView(activity).apply {
            text = "人声与伴奏"
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        }
        val statusView = TextView(activity).apply {
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dpPx(3f), 0, 0)
        }
        titleCol.addView(titleView)
        titleCol.addView(statusView)

        val activePill = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dpPx(14f), dpPx(8f), dpPx(14f), dpPx(8f))
        }
        headerRow.addView(titleCol)
        headerRow.addView(activePill)
        card.addView(headerRow)

        // Helper for M3E-styled thick SeekBar
        fun createM3eSeekBar(): SeekBar {
            val trackBg = GradientDrawable().apply {
                setColor(Color.argb(255, 48, 52, 64))
                cornerRadius = dpPx(5f).toFloat()
                setSize(-1, dpPx(10f))
            }
            val trackFill = GradientDrawable().apply {
                setColor(accentColor)
                cornerRadius = dpPx(5f).toFloat()
                setSize(-1, dpPx(10f))
            }
            val progressLayer = LayerDrawable(
                arrayOf(trackBg, ClipDrawable(trackFill, Gravity.START, ClipDrawable.HORIZONTAL))
            ).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            val thumb = GradientDrawable().apply {
                setColor(accentColor)
                cornerRadius = dpPx(4f).toFloat()
                setSize(dpPx(8f), dpPx(24f))
                setStroke(dpPx(1.5f), surfaceBg)
            }
            return SeekBar(activity).apply {
                max = 100
                progressDrawable = progressLayer
                setThumb(thumb)
                thumbOffset = dpPx(4f)
                splitTrack = false
                setPadding(dpPx(6f), dpPx(8f), dpPx(6f), dpPx(8f))
                if (Build.VERSION.SDK_INT >= 29) {
                    minHeight = dpPx(10f)
                    maxHeight = dpPx(10f)
                }
            }
        }

        fun createSliderHeader(labelText: String): Pair<LinearLayout, TextView> {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpPx(14f), 0, dpPx(2f))
            }
            val nameTv = TextView(activity).apply {
                text = labelText
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val pctTv = TextView(activity).apply {
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accentColor)
            }
            row.addView(nameTv)
            row.addView(pctTv)
            return row to pctTv
        }

        val (vocalRow, vocalPctView) = createSliderHeader("人声音量")
        val vocalBar = createM3eSeekBar()
        val (instRow, instPctView) = createSliderHeader("伴奏音量")
        val instBar = createM3eSeekBar()

        card.addView(vocalRow)
        card.addView(vocalBar)
        card.addView(instRow)
        card.addView(instBar)

        // Connected M3E 4-segment preset bar
        val presets = listOf(
            Triple("纯伴奏", 0.0f, 1.0f),
            Triple("跟唱", 0.15f, 1.0f),
            Triple("原唱", 1.0f, 1.0f),
            Triple("纯人声", 1.0f, 0.0f),
        )
        val presetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dpPx(14f), 0, dpPx(2f))
        }
        val presetViews = ArrayList<TextView>(presets.size)
        presets.forEachIndexed { idx, (label, v, a) ->
            val btn = TextView(activity).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                gravity = Gravity.CENTER
                setPadding(dpPx(4f), dpPx(10f), dpPx(4f), dpPx(10f))
                setOnClickListener { controller.setStemVolumes(v, a) }
            }
            presetViews.add(btn)
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = if (idx == 0) 0 else dpPx(2.5f)
                marginEnd = if (idx == presets.lastIndex) 0 else dpPx(2.5f)
            }
            presetRow.addView(btn, lp)
        }
        card.addView(presetRow)

        outerWrap.addView(
            card,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        var currentActive = false
        var syncingUi = false

        fun stylePresets(vocalVol: Float, instVol: Float) {
            val outerR = dpPx(18f).toFloat()
            val innerR = dpPx(5f).toFloat()
            presets.forEachIndexed { idx, (_, pv, pa) ->
                val selected = abs(vocalVol - pv) <= 0.02f && abs(instVol - pa) <= 0.02f
                val leftR = if (selected || idx == 0) outerR else innerR
                val rightR = if (selected || idx == presets.lastIndex) outerR else innerR
                val tv = presetViews[idx]
                tv.setTextColor(if (selected) onAccentColor else textSecondary)
                tv.background = GradientDrawable().apply {
                    setColor(if (selected) accentColor else surfaceHigh)
                    cornerRadii = floatArrayOf(
                        leftR, leftR,
                        rightR, rightR,
                        rightR, rightR,
                        leftR, leftR,
                    )
                }
            }
        }

        fun render(state: SingUiState) {
            syncingUi = true
            try {
                currentActive = state.separationActive
                activePill.isEnabled = !state.transitioning && state.runtimeReady
                activePill.alpha = if (activePill.isEnabled) 1f else 0.45f
                activePill.text = when {
                    state.transitioning -> "过渡中"
                    state.engineLoading -> "加载中"
                    state.separationActive -> "停止分离"
                    else -> "开启分离"
                }
                activePill.setTextColor(if (state.separationActive) onAccentColor else textPrimary)
                activePill.background = GradientDrawable().apply {
                    setColor(if (state.separationActive) accentColor else surfaceHigh)
                    cornerRadius = dpPx(18f).toFloat()
                    if (!state.separationActive) {
                        setStroke(dpPx(1f), borderStroke and 0x33FFFFFF)
                    }
                }

                val vPct = (state.config.vocalVolume * 100f).roundToInt().coerceIn(0, 100)
                val aPct = (state.config.accompanimentVolume * 100f).roundToInt().coerceIn(0, 100)
                vocalPctView.text = "$vPct%"
                instPctView.text = "$aPct%"
                if (vocalBar.progress != vPct) vocalBar.progress = vPct
                if (instBar.progress != aPct) instBar.progress = aPct
                stylePresets(state.config.vocalVolume, state.config.accompanimentVolume)

                statusView.text = buildString {
                    append(state.backendSummary)
                    if (state.dolbyOverrideActive) append(" · 仅使用立体声")
                }
            } finally {
                syncingUi = false
            }
        }

        activePill.setOnClickListener {
            if (syncingUi) return@setOnClickListener
            val msg = controller.toggleSeparationFromUi(!currentActive)
            if (msg.isNotBlank()) {
                Toast.makeText(activity.applicationContext, msg, Toast.LENGTH_SHORT).show()
            }
        }

        vocalBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                vocalPctView.text = "$progress%"
                if (fromUser && !syncingUi) {
                    val v = progress / 100f
                    stylePresets(v, instBar.progress / 100f)
                    controller.setVocalVolume(v)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        instBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                instPctView.text = "$progress%"
                if (fromUser && !syncingUi) {
                    val a = progress / 100f
                    stylePresets(vocalBar.progress / 100f, a)
                    controller.setAccompanimentVolume(a)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(outerWrap)
            setCanceledOnTouchOutside(true)
            window?.setBackgroundDrawableResource(android.R.color.transparent)
            window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            window?.setGravity(Gravity.BOTTOM)
        }

        val sub = controller.observe(Consumer { state ->
            activity.runOnUiThread {
                if (!state.moduleEnabled) dialog.dismiss() else if (dialog.isShowing) render(state)
            }
        })
        dialog.setOnDismissListener {
            try { sub.close() } catch (_: Throwable) {}
            activeDialog.compareAndSet(dialog, null)
        }

        render(controller.state())
        activeDialog.set(dialog)
        dialog.show()
    }

    private fun resolveDynamicAccent(context: Context): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { return context.getColor(android.R.color.system_accent1_200) }
        }
        return Color.rgb(0, 145, 255)
    }

    private fun resolveOnAccent(context: Context, accentColor: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { return context.getColor(android.R.color.system_accent1_800) }
        }
        val lum = (0.299 * Color.red(accentColor) + 0.587 * Color.green(accentColor) + 0.114 * Color.blue(accentColor)) / 255.0
        return if (lum > 0.62) Color.rgb(20, 24, 34) else Color.WHITE
    }

    private fun findActivity(context: Context): Activity? {
        var cur: Context? = context
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return cur as? Activity
    }
}
