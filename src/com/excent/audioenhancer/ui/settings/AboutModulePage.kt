package com.excent.audioenhancer.ui.settings

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.excent.audioenhancer.core.DiagnosticRecorderStateMachine
import com.excent.audioenhancer.core.DiagnosticRecorderStateMachine.Phase
import com.excent.audioenhancer.core.DiagnosticReportFormatter
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Pure Compose UI for the "关于" page (version metadata + continuous log recording / export).
 * Receives plain immutable display values and callbacks only so {@code ui} stays decoupled from
 * legacy root controllers and peer feature packages.
 */
@Composable
internal fun AboutModulePage(
    pluginName: String,
    pluginVersion: String,
    hostVersion: String,
    deviceSummary: String,
    repoUrl: String,
    snapshot: DiagnosticRecorderStateMachine.Snapshot,
    bufferedEventCount: Int,
    instantExporting: Boolean,
    bottomPadding: Dp,
    nestedScroll: NestedScrollConnection,
    wide: Boolean,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onExportInstant: () -> Unit,
    onShareLatest: (String) -> Unit,
    onCopySummary: () -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val scrollState = rememberScrollState()
    val horizontalPadding = if (wide) 16.dp else 12.dp
    val recording = snapshot.phase == Phase.RECORDING
    val stopping = snapshot.phase == Phase.STOPPING
    var nowMs by remember(snapshot.phase, snapshot.startedAtMs) {
        mutableLongStateOf(System.currentTimeMillis())
    }
    LaunchedEffect(recording, snapshot.startedAtMs) {
        while (recording) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    val elapsedMs = if (recording) {
        DiagnosticRecorderStateMachine.elapsedMs(snapshot.startedAtMs, nowMs)
    } else {
        0L
    }
    val onSurface = MiuixTheme.colorScheme.onSurface
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val indicatorColor = when (snapshot.phase) {
        Phase.RECORDING -> if (snapshot.truncated) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary
        Phase.STOPPING -> MiuixTheme.colorScheme.primary
        Phase.IDLE -> summaryColor.copy(alpha = 0.55f)
    }
    val dividerColor = summaryColor.copy(alpha = 0.16f)
    val lastExport = snapshot.lastExport

    Column(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(nestedScroll)
            .verticalScroll(scrollState)
            .padding(
                start = horizontalPadding,
                top = 12.dp,
                end = horizontalPadding,
                bottom = 12.dp + bottomPadding,
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SmallTitle(text = "版本与环境")
        Card(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AboutInfoRow("插件名称", "$pluginName（AudioEnhancer）")
                AboutInfoRow("插件版本", pluginVersion)
                AboutInfoRow("宿主版本", hostVersion)
                AboutInfoRow("设备环境", deviceSummary)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(0.5.dp)
                    .background(dividerColor),
            )
            ArrowPreference(
                title = "开源仓库（GitHub）",
                summary = repoUrl,
                onClick = { onOpenUrl(repoUrl) },
            )
        }

        SmallTitle(text = "诊断日志录制（.txt）")
        Card(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(indicatorColor, CircleShape),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = when (snapshot.phase) {
                            Phase.RECORDING -> if (snapshot.truncated) "已达录制上限（请停止以导出）" else "正在录制日志"
                            Phase.STOPPING -> "正在停止并导出日志…"
                            Phase.IDLE -> "未在录制"
                        },
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
                        color = onSurface,
                    )
                }
                Text(
                    text = when (snapshot.phase) {
                        Phase.RECORDING -> buildString {
                            append("已录制 ")
                            append(DiagnosticReportFormatter.formatDuration(elapsedMs))
                            append(" · ")
                            append(DiagnosticReportFormatter.formatByteSize(snapshot.bytesWritten))
                            append(" / ")
                            append(DiagnosticReportFormatter.formatByteSize(snapshot.maxBytes))
                            append(" · ")
                            append(snapshot.linesCaptured)
                            append(" 行")
                            if (snapshot.truncated) {
                                append("（已触发上限截断，省略 ")
                                append(snapshot.droppedLines)
                                append(" 行）")
                            }
                        }
                        Phase.STOPPING -> "正在附加结束快照并保存 .txt 文件，请稍候…"
                        Phase.IDLE -> "当前内存已缓存 $bufferedEventCount 条插件事件。点击「开始录制」后可切回播放或锁屏，复现问题后再点「停止录制」自动导出 .txt。"
                    },
                    style = MiuixTheme.textStyles.body2,
                    color = if (recording && snapshot.truncated) MiuixTheme.colorScheme.error else summaryColor,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        modifier = Modifier.weight(1f),
                        enabled = snapshot.phase == Phase.IDLE && !instantExporting,
                        onClick = onStartRecording,
                    ) {
                        Text("开始录制")
                    }
                    Button(
                        modifier = Modifier.weight(1f),
                        enabled = recording,
                        onClick = onStopRecording,
                    ) {
                        Text(if (stopping) "导出中…" else "停止录制")
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(0.5.dp)
                    .background(dividerColor),
            )
            ArrowPreference(
                title = if (instantExporting) "正在导出当前日志…" else "直接导出当前日志（.txt）",
                summary = "未提前点开始录制时，直接抓取当前状态快照、内存事件与进程 logcat。",
                enabled = !instantExporting && !stopping,
                onClick = onExportInstant,
            )
            val shareUri = lastExport?.shareUri
            ArrowPreference(
                title = "分享最近导出的日志",
                summary = if (!shareUri.isNullOrBlank()) {
                    "通过系统分享发送 ${lastExport.fileName}"
                } else {
                    "导出到系统下载目录后可直接调起分享"
                },
                enabled = !shareUri.isNullOrBlank() && !stopping && !instantExporting,
                onClick = { if (!shareUri.isNullOrBlank()) onShareLatest(shareUri) },
            )
            ArrowPreference(
                title = "复制诊断摘要",
                summary = "将当前环境、USB 链路与最近插件事件复制到剪贴板，方便快速粘贴反馈。",
                enabled = true,
                onClick = onCopySummary,
            )
        }

        if (lastExport != null) {
            val notice = if (lastExport.succeeded()) {
                buildString {
                    append(if (lastExport.fromRecording) "最近录制已导出：" else "最近抓取已导出：")
                    append(lastExport.displayLocation)
                    append("\n大小 ")
                    append(DiagnosticReportFormatter.formatByteSize(lastExport.bytesWritten))
                    append(" · 日志 ")
                    append(lastExport.linesCaptured)
                    append(" 行")
                    if (lastExport.durationMs > 0L) {
                        append(" · 时长 ")
                        append(DiagnosticReportFormatter.formatDuration(lastExport.durationMs))
                    }
                    if (lastExport.truncated) {
                        append("（已达 4 MB 上限截断）")
                    }
                }
            } else {
                "导出失败：${lastExport.error}"
            }
            Text(
                text = notice,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                style = MiuixTheme.textStyles.body2,
                color = if (lastExport.succeeded()) summaryColor else MiuixTheme.colorScheme.error,
            )
        }

        Text(
            text = "说明：录制期间可退出本页或锁屏后台播放；日志仅采集当前 Apple Music 进程音频/USB/插件运行日志与模块配置状态，不包含账号密码，单次上限 4 MB，插件关闭时自动停止录制并清理临时缓存。",
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            style = MiuixTheme.textStyles.body2,
            color = summaryColor,
        )
    }
}

@Composable
private fun AboutInfoRow(label: String, value: String) {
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

internal object AboutDeviceActions {
    fun formatDeviceSummary(): String {
        val abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty().ifBlank { "unknown" }
        val brand = listOfNotNull(Build.MANUFACTURER?.trim(), Build.MODEL?.trim())
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
            .ifBlank { "Android" }
        return "$brand · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · $abi"
    }

    fun shareTextUri(context: Context, uriText: String): Boolean = runCatching {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, Uri.parse(uriText))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "分享诊断日志")
        val activity = findActivity(context)
        if (activity != null) activity.startActivity(chooser)
        else context.startActivity(chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess

    fun copyText(context: Context, label: String, text: String): Boolean = runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runCatching false
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    }.getOrDefault(false)

    fun openUrl(context: Context, url: String): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        val activity = findActivity(context)
        if (activity != null) activity.startActivity(intent)
        else context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess

    private fun findActivity(context: Context): Activity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return current as? Activity
    }
}
