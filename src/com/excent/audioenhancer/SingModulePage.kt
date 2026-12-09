package com.excent.audioenhancer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.function.Consumer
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
                title = "启用人声分离模块 (Sing)",
                summary = "基于开源 Sing for Android 移植。默认关闭；仅启用模块不会影响杜比全景声播放，也不会强制下载模型。",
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

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = singEnabled,
                    onClick = { plugin.singController()?.setStemVolumes(0.0f, 1.0f) },
                ) { Text("纯伴奏") }
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = singEnabled,
                    onClick = { plugin.singController()?.setStemVolumes(0.15f, 1.0f) },
                ) { Text("跟唱") }
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = singEnabled,
                    onClick = { plugin.singController()?.setStemVolumes(1.0f, 1.0f) },
                ) { Text("原唱") }
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = singEnabled,
                    onClick = { plugin.singController()?.setStemVolumes(1.0f, 0.0f) },
                ) { Text("纯人声") }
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
                title = "杜比全景声临时切至立体声",
                summary = "仅在启动实时人声分离时临时覆盖杜比选轨策略，关闭人声分离后自动恢复原有杜比设置（不修改持久化配置）。",
                checked = singState.config.autoSwitchAtmosToStereo,
                enabled = singEnabled && !busy,
                onCheckedChange = { checked ->
                    plugin.singController()?.updateConfig({ it.copy(autoSwitchAtmosToStereo = checked) })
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
    }
}
