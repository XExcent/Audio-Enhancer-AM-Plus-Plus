package com.excent.audioenhancer.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
internal fun UsbVolumeSliderPreference(
    value: Int?,
    max: Int,
    following: Boolean,
    verified: Boolean,
    muted: Boolean,
    target: String,
    token: Any?,
    systemVolumeLink: Boolean,
    enabled: Boolean,
    onValueChange: (Int) -> Unit,
) {
    val startHint = "首次连接从最低非零档开始，已记住的 DAC 重插时自动恢复；切换设备期间请留意音量"
    val note = when {
        value == null -> startHint
        !systemVolumeLink -> if (muted) "系统音量联动已关闭 · 已静音，可拖动滑条明确解除"
            else "系统音量联动已关闭 · 滑条仅调节 USB（独立刻度）"
        !following -> if (muted) "系统未联动 · 已静音，可拖动滑条明确解除"
            else "系统未联动 · 滑条仅调节 USB（独立刻度）"
        else -> {
            val state = if (verified) "系统音量联动" else "相对联动，系统刻度可不同"
            "$state（$target）· $startHint"
        }
    }
    key(token) {
        SliderPreference(
            title = "USB 独占音量",
            summary = note,
            valueText = when {
                value == null -> "—"
                following -> "$value / $max"
                else -> "$value%"
            },
            value = value?.toFloat() ?: 0f,
            valueRange = 0f..max.toFloat(),
            enabled = enabled && value != null,
            onValueChange = { position ->
                if (enabled && value != null && position.isFinite()) {
                    onValueChange(Math.round(position).coerceIn(0, max))
                }
            },
        )
    }
}

@Composable
internal fun UsbVolumeMemorySection(
    systemVolumeLink: Boolean,
    capRememberedDacVolume: Boolean,
    controlsEnabled: Boolean,
    onSystemVolumeLinkChanged: (Boolean) -> Unit,
    onCapChanged: (Boolean) -> Unit,
) {
    SwitchPreference(
        title = "系统音量联动",
        summary = "开启后将手机音量键与系统媒体音量联动至当前 USB DAC；关闭后仅通过上方滑条独立调节 USB 音量。",
        checked = systemVolumeLink,
        enabled = controlsEnabled,
        onCheckedChange = onSystemVolumeLinkChanged,
    )
    SwitchPreference(
        title = "重插恢复音量上限保护（60%）",
        summary = "插件默认记住各 USB DAC 音量。开启上限保护后，重插自动恢复不会超过 60%，仅限制自动恢复，不覆盖原始保存音量。",
        checked = capRememberedDacVolume,
        enabled = controlsEnabled,
        onCheckedChange = onCapChanged,
    )
}
