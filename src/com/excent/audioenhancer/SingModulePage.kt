package com.excent.audioenhancer

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun SingModulePage(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    nestedScroll: NestedScrollConnection,
    wide: Boolean,
    onSettingsChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var saved by remember { mutableStateOf(plugin.currentSettings()) }
    var moduleStatus by remember { mutableStateOf(safeModuleStatus(plugin, Settings.Feature.SING)) }
    var busy by remember { mutableStateOf(false) }
    var singState by remember { mutableStateOf(plugin.singUiState()) }

    val singEnabled = saved.checked(Settings.Feature.SING)
    val horizontalPadding = if (wide) 16.dp else 12.dp
    val scrollState = rememberScrollState()

    DisposableEffect(plugin, singEnabled) {
        var active = true
        val handle = runCatching {
            plugin.observeSingState(Consumer { next ->
                if (active && next != null) {
                    singState = next
                }
            })
        }.getOrNull()
        onDispose {
            active = false
            runCatching { handle?.close() }
        }
    }

    val targets = remember { SingConfig.HardwareTarget.entries.toList() }
    val threadOptions = remember { (SingConfig.MIN_CPU_THREADS..SingConfig.MAX_CPU_THREADS).toList() }

    Column(
        modifier = Modifier.fillMaxSize()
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
        // 1. Master switch
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "启用人声分离",
                summary = "默认关闭；仅在开启实时分离时生效，不会强制下载模型。",
                checked = singEnabled,
                enabled = !busy,
                onCheckedChange = { nextEnabled ->
                    if (busy) return@SwitchPreference
                    busy = true
                    scope.launch {
                        val outcome = withContext(Dispatchers.IO) {
                            runCatching { plugin.setSwitch(Settings.Feature.SING, nextEnabled) }
                        }
                        saved = plugin.currentSettings()
                        moduleStatus = safeModuleStatus(plugin, Settings.Feature.SING)
                        singState = plugin.singUiState()
                        busy = false
                        onSettingsChanged()
                        toast.showOutcome(outcome)
                    }
                },
            )
        }
        if (moduleStatus.isNotBlank()) {
            SettingsNoticeText(text = moduleStatus, isError = true)
        }

        // 2. Live status & real-time separation toggle + dual volume controls
        SmallTitle(text = "实时人声分离与独立混音")
        Card(Modifier.fillMaxWidth()) {
            val stateSummary = buildString {
                append("设备：").append(singState.deviceSummary)
                append("\n后端：").append(singState.backendSummary)
                if (singState.dolbyOverrideActive) {
                    append("\n杜比兼容：已临时切换至普通立体声音轨（关闭分离后自动恢复）")
                }
            }
            SwitchPreference(
                title = "实时人声分离开关",
                summary = stateSummary,
                checked = singState.separationActive,
                enabled = singEnabled && !busy && !singState.engineLoading,
                onCheckedChange = { wantActive ->
                    scope.launch {
                        val msg = withContext(Dispatchers.IO) {
                            plugin.singController()?.toggleSeparationFromUi(wantActive) ?: "请先启用 Sing 模块"
                        }
                        singState = plugin.singUiState()
                        toast.show(msg)
                    }
                },
            )
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))

            val vocalPct = (singState.config.vocalVolume * 100f).roundToInt().coerceIn(0, 100)
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(
                    text = "人声音量：$vocalPct%",
                    style = MiuixTheme.textStyles.body1,
                )
                Slider(
                    value = singState.config.vocalVolume,
                    onValueChange = { v -> plugin.singController()?.setVocalVolume(v) },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    enabled = singEnabled,
                    valueRange = 0f..1f,
                )
            }

            val instPct = (singState.config.accompanimentVolume * 100f).roundToInt().coerceIn(0, 100)
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(
                    text = "伴奏音量：$instPct%",
                    style = MiuixTheme.textStyles.body1,
                )
                Slider(
                    value = singState.config.accompanimentVolume,
                    onValueChange = { a -> plugin.singController()?.setAccompanimentVolume(a) },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    enabled = singEnabled,
                    valueRange = 0f..1f,
                )
            }

            val presets = listOf(
                Triple("纯伴奏", 0.0f, 1.0f),
                Triple("跟唱", 0.15f, 1.0f),
                Triple("原唱", 1.0f, 1.0f),
                Triple("纯人声", 1.0f, 0.0f),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val curV = singState.config.vocalVolume
                val curA = singState.config.accompanimentVolume
                presets.forEach { (label, pv, pa) ->
                    val active = abs(curV - pv) <= 0.02f && abs(curA - pa) <= 0.02f
                    val chipShape = RoundedCornerShape(12.dp)
                    val bgColor = if (active) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.secondaryContainer
                    }
                    val fgColor = if (active) {
                        MiuixTheme.colorScheme.onPrimary
                    } else {
                        MiuixTheme.colorScheme.onSecondaryContainer
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .alpha(if (singEnabled) 1f else 0.45f)
                            .clip(chipShape)
                            .background(bgColor, chipShape)
                            .clickable(enabled = singEnabled, role = Role.Button) {
                                plugin.singController()?.setStemVolumes(pv, pa)
                            }
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            color = fgColor,
                            fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        if (singState.lastError.isNotBlank()) {
            SettingsNoticeText(text = singState.lastError, isError = true)
        } else if (singState.lastMessage.isNotBlank()) {
            SettingsNoticeText(text = singState.lastMessage)
        }

        // 3. Hardware acceleration backend & options
        SmallTitle(text = "推理后端与播放兼容")
        Card(Modifier.fillMaxWidth()) {
            OverlayDropdownPreference(
                title = "推理加速后端",
                items = targets.map { it.label },
                selectedIndex = targets.indexOf(singState.config.hardwareTarget).coerceAtLeast(0),
                enabled = singEnabled && !busy,
                onSelectedIndexChange = { idx ->
                    val chosen = targets.getOrNull(idx) ?: return@OverlayDropdownPreference
                    val msg = plugin.singController()?.updateConfig(
                        transform = { it.copy(hardwareTarget = chosen) },
                        reloadBackend = true
                    )
                    toast.show(msg)
                },
            )
            OverlayDropdownPreference(
                title = "CPU 推理线程数（回退/Native 时生效）",
                items = threadOptions.map { "$it 线程" },
                selectedIndex = threadOptions.indexOf(singState.config.cpuThreads).coerceAtLeast(0),
                enabled = singEnabled && !busy,
                onSelectedIndexChange = { idx ->
                    val threads = threadOptions.getOrNull(idx) ?: return@OverlayDropdownPreference
                    val msg = plugin.singController()?.updateConfig(
                        transform = { it.copy(cpuThreads = threads) },
                        reloadBackend = true
                    )
                    toast.show(msg)
                },
            )
            SwitchPreference(
                title = "保留侧边和声 (Preserve Side)",
                summary = "仅削弱中置主唱人声，尽量保留左右声道和声与伴唱。",
                checked = singState.config.preserveSide,
                enabled = singEnabled && !busy,
                onCheckedChange = { checked ->
                    plugin.singController()?.updateConfig({ it.copy(preserveSide = checked) })
                },
            )
            SwitchPreference(
                title = "原生滑块双向调节（伴奏 <-> 清唱）",
                summary = "在 Apple Music 歌词页单滑块上，上半段削弱伴奏（清唱），下半段削弱人声（伴奏）；长按麦克风可打开双滑块浮窗。",
                checked = singState.config.twoWaySlider,
                enabled = singEnabled && !busy,
                onCheckedChange = { checked ->
                    plugin.singController()?.updateConfig({ it.copy(twoWaySlider = checked) })
                },
            )
            SwitchPreference(
                title = "节能缓冲限速 (Eco Mode)",
                summary = "在缓冲充足后自动降低后台推理频率以减少发热和功耗。",
                checked = singState.config.ecoMode,
                enabled = singEnabled && !busy,
                onCheckedChange = { checked ->
                    plugin.singController()?.updateConfig({ it.copy(ecoMode = checked) })
                },
            )
            SwitchPreference(
                title = "MNN 低精度 (FP16) 加速",
                summary = "GPU / MNN 后端启用 FP16 计算以提升吞吐量。",
                checked = singState.config.mnnLowPrecision,
                enabled = singEnabled && !busy,
                onCheckedChange = { checked ->
                    plugin.singController()?.updateConfig(
                        transform = { it.copy(mnnLowPrecision = checked) },
                        reloadBackend = true
                    )
                },
            )
        }

        // 4. On-demand Model & Runtime Manager
        SmallTitle(text = "模型资源管理（按需下载 · 目录 v${singState.catalog.version}）")

        val progress = singState.downloadProgress
        if (singState.isDownloading && progress != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(text = progress.stage, style = MiuixTheme.textStyles.body1)
                    LinearProgressIndicator(
                        progress = progress.fraction.coerceIn(0f, 1f),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "${(progress.fraction * 100f).roundToInt()}%",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Button(onClick = { plugin.singController()?.cancelDownload() }) {
                            Text("取消下载")
                        }
                    }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = singEnabled && !singState.isCheckingCatalog && !singState.isDownloading,
                    onClick = { plugin.singController()?.checkCatalogUpdatesAsync() },
                ) {
                    Text(if (singState.isCheckingCatalog) "检查中..." else "检查目录更新")
                }
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = singEnabled && !singState.isDownloading,
                    onClick = {
                        val msg = plugin.singController()?.verifySelectedModelIntegrity() ?: "请先启用模块"
                        toast.show(msg)
                    },
                ) {
                    Text("校验当前模型")
                }
            }
        }

        val controller = plugin.singController()
        val profile = controller?.deviceProfile ?: SingDeviceProfile.detect()
        val modelMgr = controller?.modelManager

        singState.catalog.models.forEach { model ->
            val recVersion = SingModelCatalog.selectRecommendedVersion(model, profile, singState.config.hardwareTarget)
            val isSelected = singState.config.selectedModelId == model.id
            val activeVersion = if (isSelected && singState.config.selectedVersionFile.isNotBlank()) {
                model.versions.firstOrNull { it.fileName == singState.config.selectedVersionFile } ?: recVersion
            } else {
                recVersion
            }
            val integrity = modelMgr?.checkIntegrity(activeVersion) ?: SingModelIntegrity.MISSING
            val statusLabel = when (integrity) {
                SingModelIntegrity.READY -> if (isSelected) "当前使用 · 校验通过" else "已就绪"
                SingModelIntegrity.MISSING -> "未下载"
                SingModelIntegrity.SIZE_MISMATCH -> "文件不完整"
                SingModelIntegrity.CORRUPTED -> "SHA-256 校验失败"
            }

            Card(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(text = "${model.name} ($statusLabel)", style = MiuixTheme.textStyles.body1)
                    Text(
                        text = "${model.description}\n推荐版本：${activeVersion.fileName} · ${String.format("%.1f MB", activeVersion.sizeMb)}",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (integrity == SingModelIntegrity.READY) {
                            Button(
                                modifier = Modifier.weight(1f),
                                enabled = singEnabled && !isSelected && !singState.isDownloading,
                                onClick = {
                                    val msg = controller?.selectModel(model.id, activeVersion.fileName)
                                    toast.show(msg)
                                },
                            ) {
                                Text(if (isSelected) "已选用" else "切换使用")
                            }
                            Button(
                                modifier = Modifier.weight(1f),
                                enabled = singEnabled && !singState.isDownloading,
                                onClick = {
                                    val msg = controller?.deleteModel(activeVersion)
                                    toast.show(msg)
                                },
                            ) {
                                Text("删除模型")
                            }
                        } else {
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = singEnabled && !singState.isDownloading,
                                onClick = {
                                    controller?.downloadModelAsync(model, activeVersion, autoSelect = true)
                                },
                            ) {
                                Text(
                                    if (integrity == SingModelIntegrity.MISSING) "下载并启用"
                                    else "重新下载修复"
                                )
                            }
                        }
                    }
                }
            }
        }

        SettingsNoticeText(
            text = "提示：首次下载模型时将同步按需拉取上游 Sing for Android v1.2 DSP/MNN 运行库与 ONNX Runtime / 高通 QNN 运行库并执行哈希校验。下载失败或模型损坏绝不会影响 Apple Music 正常播放。",
        )

        // 5. Upstream project credit card (clickable GitHub link)
        Card(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "关于此功能",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button) {
                            openUpstreamProjectLink(context, toast)
                        }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GitHubMarkIcon(
                        tint = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.size(26.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Sing for Android",
                            style = MiuixTheme.textStyles.title4,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Original project by 22cms · GPL-3.0",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    ExternalLinkIcon(
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Text(
                    text = "本功能移植自 Sing for Android，并针对 AM++ 音质增强进行了适配与修改。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

private const val UPSTREAM_SING_GITHUB_URL = "https://github.com/22cms/sing-for-android"

private fun openUpstreamProjectLink(context: Context, toast: SettingsToastPresenter) {
    val opened = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(UPSTREAM_SING_GITHUB_URL)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)
    if (!opened) {
        toast.show("无法打开链接：$UPSTREAM_SING_GITHUB_URL")
    }
}

@Composable
private fun GitHubMarkIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val sx = size.width / 24f
        val sy = size.height / 24f
        val path = Path().apply {
            // Simplified GitHub Octocat silhouette (24x24 viewBox)
            moveTo(12f * sx, 2f * sy)
            cubicTo(6.48f * sx, 2f * sy, 2f * sx, 6.58f * sy, 2f * sx, 12.26f * sy)
            cubicTo(2f * sx, 16.79f * sy, 4.87f * sx, 20.63f * sy, 8.84f * sx, 21.99f * sy)
            cubicTo(9.34f * sx, 22.08f * sy, 9.52f * sx, 21.77f * sy, 9.52f * sx, 21.50f * sy)
            cubicTo(9.52f * sx, 21.26f * sy, 9.51f * sx, 20.46f * sy, 9.51f * sx, 19.61f * sy)
            cubicTo(6.73f * sx, 20.23f * sy, 6.14f * sx, 18.41f * sy, 6.14f * sx, 18.41f * sy)
            cubicTo(5.68f * sx, 17.23f * sy, 5.03f * sx, 16.92f * sy, 5.03f * sx, 16.92f * sy)
            cubicTo(4.12f * sx, 16.29f * sy, 5.10f * sx, 16.30f * sy, 5.10f * sx, 16.30f * sy)
            cubicTo(6.10f * sx, 16.37f * sy, 6.63f * sx, 17.36f * sy, 6.63f * sx, 17.36f * sy)
            cubicTo(7.52f * sx, 18.92f * sy, 8.97f * sx, 18.47f * sy, 9.54f * sx, 18.21f * sy)
            cubicTo(9.63f * sx, 17.55f * sy, 9.89f * sx, 17.10f * sy, 10.18f * sx, 16.84f * sy)
            cubicTo(7.96f * sx, 16.58f * sy, 5.62f * sx, 15.70f * sy, 5.62f * sx, 11.77f * sy)
            cubicTo(5.62f * sx, 10.65f * sy, 6.01f * sx, 9.74f * sy, 6.65f * sx, 9.02f * sy)
            cubicTo(6.55f * sx, 8.76f * sy, 6.20f * sx, 7.72f * sy, 6.75f * sx, 6.31f * sy)
            cubicTo(6.75f * sx, 6.31f * sy, 7.59f * sx, 6.03f * sy, 9.50f * sx, 7.36f * sy)
            cubicTo(10.30f * sx, 7.13f * sy, 11.15f * sx, 7.02f * sy, 12.00f * sx, 7.02f * sy)
            cubicTo(12.85f * sx, 7.02f * sy, 13.70f * sx, 7.13f * sy, 14.50f * sx, 7.36f * sy)
            cubicTo(16.41f * sx, 6.03f * sy, 17.25f * sx, 6.31f * sy, 17.25f * sx, 6.31f * sy)
            cubicTo(17.80f * sx, 7.72f * sy, 17.45f * sx, 8.76f * sx, 17.35f * sx, 9.02f * sy)
            cubicTo(17.99f * sx, 9.74f * sy, 18.38f * sx, 10.65f * sy, 18.38f * sx, 11.77f * sy)
            cubicTo(18.38f * sx, 15.71f * sy, 16.04f * sx, 16.58f * sy, 13.81f * sx, 16.83f * sy)
            cubicTo(14.17f * sx, 17.15f * sy, 14.49f * sx, 17.78f * sy, 14.49f * sx, 18.75f * sy)
            cubicTo(14.49f * sx, 20.13f * sy, 14.48f * sx, 21.24f * sy, 14.48f * sx, 21.50f * sy)
            cubicTo(14.48f * sx, 21.77f * sy, 14.66f * sx, 22.09f * sy, 15.17f * sx, 21.99f * sy)
            cubicTo(19.14f * sx, 20.63f * sy, 22f * sx, 16.79f * sy, 22f * sx, 12.26f * sy)
            cubicTo(22f * sx, 6.58f * sy, 17.52f * sx, 2f * sy, 12f * sx, 2f * sy)
            close()
        }
        drawPath(path = path, color = tint)
    }
}

@Composable
private fun ExternalLinkIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val boxPath = Path().apply {
            moveTo(w * 0.56f, h * 0.22f)
            lineTo(w * 0.22f, h * 0.22f)
            lineTo(w * 0.22f, h * 0.78f)
            lineTo(w * 0.78f, h * 0.78f)
            lineTo(w * 0.78f, h * 0.44f)
        }
        drawPath(path = boxPath, color = tint, style = stroke)
        val arrowHead = Path().apply {
            moveTo(w * 0.56f, h * 0.18f)
            lineTo(w * 0.82f, h * 0.18f)
            lineTo(w * 0.82f, h * 0.44f)
        }
        drawPath(path = arrowHead, color = tint, style = stroke)
        drawLine(
            color = tint,
            start = Offset(w * 0.48f, h * 0.52f),
            end = Offset(w * 0.81f, h * 0.19f),
            strokeWidth = 1.7.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
}
