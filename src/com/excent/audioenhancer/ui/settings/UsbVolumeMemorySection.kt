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
    val note = when {
        value == null -> "USB 独占播放时可调节"
        !systemVolumeLink -> if (muted) "系统音量联动已关闭 · 已静音，拖动仅调节当前 USB 设备"
            else "系统音量联动已关闭 · 仅独立调节当前 USB 设备"
        !following -> if (muted) "未与系统联动 · 已静音，拖动仅调节当前 USB 设备"
            else "未与系统联动 · 仅调节当前 USB 设备"
        else -> {
            val state = if (verified) "已与系统双向联动" else "跟随系统媒体音量"
            "$state（$target）· 拖动滑条或按音量键将直接同步系统媒体音量"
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
    controlsEnabled: Boolean,
    onSystemVolumeLinkChanged: (Boolean) -> Unit,
) {
    SwitchPreference(
        title = "系统音量联动",
        summary = "开启后与手机音量键及系统媒体音量直接双向绝对同步；关闭后仅通过上方滑条独立调节当前 USB DAC 音量。",
        checked = systemVolumeLink,
        enabled = controlsEnabled,
        onCheckedChange = onSystemVolumeLinkChanged,
    )
}
