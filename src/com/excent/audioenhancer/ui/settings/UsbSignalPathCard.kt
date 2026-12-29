package com.excent.audioenhancer.ui.settings

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Collapsible read-only diagnostic panel for the USB Exclusive signal path.
 * Accepts plain display values only so {@code ui} never couples to {@code usb}.
 */
@Composable
internal fun UsbSignalPathCard(
    badgeText: String,
    deviceLine: String,
    inputPcmLine: String,
    dacNegotiationLine: String,
    processingLine: String,
    volumePathLine: String,
    transportLine: String,
    detailNote: String,
    liveTransfer: Boolean,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "usbSignalPathChevron",
    )
    val onSurface = MiuixTheme.colorScheme.onSurface
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val indicatorColor = if (liveTransfer) MiuixTheme.colorScheme.primary else summaryColor.copy(alpha = 0.55f)
    val dividerColor = summaryColor.copy(alpha = 0.16f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .semantics {
                    role = Role.Button
                    contentDescription = "当前输出链路，$badgeText，点按${if (expanded) "收起" else "展开"}详情"
                }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "当前输出链路",
                    style = MiuixTheme.textStyles.body2.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
                    color = onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(indicatorColor, CircleShape),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = badgeText,
                        style = MiuixTheme.textStyles.body2,
                        color = if (liveTransfer) onSurface else summaryColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Canvas(
                modifier = Modifier
                    .size(16.dp)
                    .graphicsLayer { rotationZ = chevronRotation },
            ) {
                val stroke = 1.75.dp.toPx()
                val midX = size.width * 0.5f
                val topY = size.height * 0.34f
                val botY = size.height * 0.68f
                drawLine(summaryColor, Offset(size.width * 0.18f, topY), Offset(midX, botY), stroke, StrokeCap.Round)
                drawLine(summaryColor, Offset(midX, botY), Offset(size.width * 0.82f, topY), stroke, StrokeCap.Round)
            }
        }

        if (expanded) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(0.5.dp)
                    .background(dividerColor),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SignalPathDetailRow("USB 设备", deviceLine)
                SignalPathDetailRow("输入 PCM", inputPcmLine)
                SignalPathDetailRow("DAC 协商", dacNegotiationLine)
                SignalPathDetailRow("数字处理", processingLine)
                SignalPathDetailRow("音量路径", volumePathLine)
                SignalPathDetailRow("传输状态", transportLine)
                if (detailNote.isNotBlank()) {
                    Text(
                        text = detailNote,
                        modifier = Modifier.padding(top = 2.dp),
                        style = MiuixTheme.textStyles.body2,
                        color = summaryColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun SignalPathDetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            modifier = Modifier.width(74.dp),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
        )
    }
}

@Composable
internal fun UsbBitPerfectAndAttributionSections(
    usbEnabled: Boolean,
    exclusiveChecked: Boolean,
    bitPerfectChecked: Boolean,
    bitPerfectSupported: Boolean,
    bitPerfectEnabled: Boolean,
    statusMessage: String,
    upstreamUrl: String,
    onBitPerfectChanged: (Boolean) -> Unit,
    onOpenUpstreamUrl: () -> Unit,
) {
    SmallTitle(text = "系统逐比特输出（实验性）")
    Card(Modifier.fillMaxWidth()) {
        val statusLine = statusMessage.ifBlank {
            if (usbEnabled) "正在检测 USB 音频设备" else "启用音频输出后可配置"
        }
        val summaryText = when {
            usbEnabled && exclusiveChecked ->
                "已由「USB 独占直出」优先接管；关闭 USB 独占后恢复此实验性系统模式。\n$statusLine"
            usbEnabled && bitPerfectChecked && !bitPerfectSupported ->
                "$statusLine\n此设置暂未生效。"
            else -> statusLine
        }
        SwitchPreference(
            title = "逐比特输出（Bit-perfect · 实验性）",
            summary = "实验性功能，依赖 Android 14+ 系统 HAL 开放支持。开启后将在音轨创建前请求系统逐比特混音器，并将高解析 Float PCM 对齐为 24/32-bit 整数。如遇无声或异常，请关闭或改用上方 USB 独占。\n$summaryText",
            checked = bitPerfectChecked,
            enabled = bitPerfectEnabled,
            onCheckedChange = onBitPerfectChanged,
        )
    }

    SmallTitle(text = "关于此功能")
    Card(Modifier.fillMaxWidth()) {
        ArrowPreference(
            title = "NeriPlayer",
            summary = "USB 独占驱动来自 NeriPlayer（cwuom / ouom · GPL-3.0）和 libusb（LGPL-2.1-or-later）。\n$upstreamUrl",
            onClick = onOpenUpstreamUrl,
        )
    }
}
