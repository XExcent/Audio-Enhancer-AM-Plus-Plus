package com.excent.audioenhancer

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.function.Consumer
import kotlin.math.roundToInt

/**
 * Lightweight floating dual-slider mixer dialog shown inside Apple Music (e.g., on long-pressing
 * the lyrics-page `VocalAttenuationControl` mic button), enabling real-time independent adjustment
 * of Vocal Volume (0–100%) and Accompaniment Volume (0–100%) without leaving the player.
 */
internal object SingMixerOverlay {
    @Volatile
    private var activeDialog: Dialog? = null

    fun show(anchorContext: Context, controller: SingController) {
        val activity = findActivity(anchorContext) ?: return
        if (activity.isFinishing || activity.isDestroyed) return

        activeDialog?.let {
            try {
                if (it.isShowing) it.dismiss()
            } catch (_: Throwable) {}
            activeDialog = null
        }

        val dp = activity.resources.displayMetrics.density
        fun dpPx(v: Int): Int = (v * dp).roundToInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpPx(20), dpPx(18), dpPx(20), dpPx(16))
            background = GradientDrawable().apply {
                setColor(Color.argb(242, 28, 28, 32))
                cornerRadius = dpPx(20).toFloat()
            }
        }

        val titleView = TextView(activity).apply {
            text = "人声分离实时混音"
            textSize = 17f
            setTextColor(Color.WHITE)
        }
        val statusView = TextView(activity).apply {
            textSize = 12f
            setTextColor(Color.argb(200, 210, 214, 224))
            setPadding(0, dpPx(4), 0, dpPx(12))
        }

        val toggleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dpPx(4), 0, dpPx(10))
        }
        val toggleLabel = TextView(activity).apply {
            text = "实时人声分离"
            textSize = 15f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val activeSwitch = Switch(activity)
        toggleRow.addView(toggleLabel)
        toggleRow.addView(activeSwitch)

        val vocalLabel = TextView(activity).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, dpPx(6), 0, dpPx(4))
        }
        val vocalBar = SeekBar(activity).apply { max = 100 }

        val instLabel = TextView(activity).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, dpPx(10), 0, dpPx(4))
        }
        val instBar = SeekBar(activity).apply { max = 100 }

        val presetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dpPx(14), 0, dpPx(6))
        }
        fun addPreset(label: String, v: Float, a: Float) {
            val btn = TextView(activity).apply {
                text = label
                textSize = 13f
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dpPx(4), dpPx(9), dpPx(4), dpPx(9))
                background = GradientDrawable().apply {
                    setColor(Color.argb(56, 255, 255, 255))
                    cornerRadius = dpPx(12).toFloat()
                }
                setOnClickListener {
                    controller.setStemVolumes(v, a)
                }
            }
            presetRow.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dpPx(4), 0, dpPx(4), 0)
            })
        }
        addPreset("纯伴奏", 0.0f, 1.0f)
        addPreset("跟唱", 0.15f, 1.0f)
        addPreset("原唱", 1.0f, 1.0f)
        addPreset("纯人声", 1.0f, 0.0f)

        root.addView(titleView)
        root.addView(statusView)
        root.addView(toggleRow)
        root.addView(vocalLabel)
        root.addView(vocalBar)
        root.addView(instLabel)
        root.addView(instBar)
        root.addView(presetRow)

        var syncingUi = false
        fun render(state: SingUiState) {
            syncingUi = true
            try {
                activeSwitch.isChecked = state.separationActive
                val vPct = (state.config.vocalVolume * 100f).roundToInt().coerceIn(0, 100)
                val aPct = (state.config.accompanimentVolume * 100f).roundToInt().coerceIn(0, 100)
                vocalLabel.text = "人声音量：$vPct%"
                instLabel.text = "伴奏音量：$aPct%"
                if (vocalBar.progress != vPct) vocalBar.progress = vPct
                if (instBar.progress != aPct) instBar.progress = aPct
                statusView.text = buildString {
                    append(state.backendSummary)
                    if (state.dolbyOverrideActive) append(" · 已临时切至立体声")
                    if (state.lastMessage.isNotBlank()) {
                        append("\n")
                        append(state.lastMessage)
                    }
                }
            } finally {
                syncingUi = false
            }
        }

        activeSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingUi) return@setOnCheckedChangeListener
            val msg = controller.toggleSeparationFromUi(checked)
            if (msg.isNotBlank()) {
                Toast.makeText(activity.applicationContext, msg, Toast.LENGTH_SHORT).show()
            }
        }

        vocalBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                vocalLabel.text = "人声音量：$progress%"
                if (fromUser && !syncingUi) {
                    controller.setVocalVolume(progress / 100f)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        instBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                instLabel.text = "伴奏音量：$progress%"
                if (fromUser && !syncingUi) {
                    controller.setAccompanimentVolume(progress / 100f)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(root)
            setCanceledOnTouchOutside(true)
            window?.setBackgroundDrawableResource(android.R.color.transparent)
            window?.setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.90f).roundToInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            window?.setGravity(Gravity.BOTTOM)
        }

        val sub = controller.observe(Consumer { state ->
            activity.runOnUiThread {
                if (dialog.isShowing) render(state)
            }
        })
        dialog.setOnDismissListener {
            try { sub.close() } catch (_: Throwable) {}
            if (activeDialog === dialog) activeDialog = null
        }

        render(controller.state())
        activeDialog = dialog
        dialog.show()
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
