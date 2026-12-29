package com.excent.audioenhancer.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import top.yukonga.miuix.kmp.preference.ArrowPreference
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
    rememberDacVolume: Boolean,
    enabled: Boolean,
    onValueChange: (Int) -> Unit,
) {
    val startHint = if (rememberDacVolume) {
        "首次连接从最低非零档开始，已记住的 DAC 重插时自动恢复；切换设备期间请留意音量"
    } else {
        "新连接从最低非零档开始；设备切换期间请留意音量"
    }
    val note = when {
        value == null -> startHint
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
    rememberDacVolume: Boolean,
    capRememberedDacVolume: Boolean,
    rememberedCount: Int,
    controlsEnabled: Boolean,
    clearEnabled: Boolean,
    onRememberChanged: (Boolean) -> Unit,
    onCapChanged: (Boolean) -> Unit,
    onClearClicked: () -> Unit,
) {
    SwitchPreference(
        title = "记住各 USB DAC 音量",
        summary = "重插时恢复手动调节的 USB 音量。无记录时从最低非零档开始。没有有效序列号且硬件标识相同的 DAC 会共用记录。",
        checked = rememberDacVolume,
        enabled = controlsEnabled,
        onCheckedChange = onRememberChanged,
    )
    SwitchPreference(
        title = "重插恢复音量上限保护（60%）",
        summary = "自动恢复时将音量限制在 60% 以内，避免换接高灵敏度耳机时意外过大；仅限制自动恢复，不覆盖原始保存音量。",
        checked = capRememberedDacVolume,
        enabled = controlsEnabled && rememberDacVolume,
        onCheckedChange = onCapChanged,
    )
    ArrowPreference(
        title = "清除已记住的 DAC 音量",
        summary = if (rememberedCount > 0) {
            "已记住 $rememberedCount 台 USB DAC；点按清除后，下次重插将从最低非零档起步。"
        } else {
            "当前尚未记住任何 USB DAC 的音量。"
        },
        enabled = clearEnabled && rememberedCount > 0,
        onClick = onClearClicked,
    )
}
