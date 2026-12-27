/*
 * Material 3 Expressive Main Screen & Navigation Host for AM++ Sing.
 * Frontend architecture and UX logic adapted from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 */
package com.excent.audioenhancer

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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

private const val UPSTREAM_SING_GITHUB_URL = "https://github.com/22cms/sing-for-android"

@Composable
internal fun SingModulePage(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    onBack: () -> Unit,
    modelSelection: Boolean,
    onOpenModelSelection: () -> Unit,
    onSettingsChanged: () -> Unit,
) {
    var saved by remember { mutableStateOf(plugin.currentSettings()) }
    var moduleStatus by remember { mutableStateOf(safeModuleStatus(plugin, Settings.Feature.SING)) }
    var busy by remember { mutableStateOf(false) }
    var singState by remember { mutableStateOf(plugin.singUiState()) }

    val singEnabled = saved.checked(Settings.Feature.SING)
    val controller = plugin.singController()
    val deviceProfile = remember(controller) { controller?.deviceProfile ?: SingDeviceProfile.detect() }
    val rootScope = rememberCoroutineScope()

    fun toggleMasterModule(nextEnabled: Boolean) {
        if (busy) return
        busy = true
        rootScope.launch {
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
    }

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

    SingM3eTheme {
        if (!modelSelection) {
            SingMainScreen(
                singState = singState,
                singEnabled = singEnabled,
                busy = busy,
                moduleStatus = moduleStatus,
                controller = controller,
                deviceProfile = deviceProfile,
                toast = toast,
                bottomPadding = bottomPadding,
                onBack = onBack,
                onOpenModelSelection = onOpenModelSelection,
                onToggleMaster = ::toggleMasterModule,
            )

        } else {
            SingModelSelectionScreen(
                singState = singState,
                singEnabled = singEnabled,
                controller = controller,
                deviceProfile = deviceProfile,
                toast = toast,
                bottomPadding = bottomPadding,
                onBack = onBack,
            )
        }
    }
}

// Checking multi-megabyte weights must not block Compose or repeat for every progress tick.
@Composable
internal fun rememberSingIntegrity(
    manager: SingModelManager?,
    version: SingModelVersion?,
    state: SingUiState,
): SingModelIntegrity {
    var result by remember(manager, version) { mutableStateOf(SingModelIntegrity.MISSING) }
    LaunchedEffect(manager, version, state.isDownloading, state.lastMessage) {
        if (manager != null && version != null && !state.isDownloading) {
            result = withContext(Dispatchers.IO) { manager.checkIntegrity(version) }
        }
    }
    return result
}

@Composable
private fun SingMainScreen(
    singState: SingUiState,
    singEnabled: Boolean,
    busy: Boolean,
    moduleStatus: String,
    controller: SingController?,
    deviceProfile: SingDeviceProfile,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    onBack: () -> Unit,
    onOpenModelSelection: () -> Unit,
    onToggleMaster: (Boolean) -> Unit,
) {
    val colors = LocalSingM3eColors.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val scrollState = rememberScrollState()
    val density = LocalDensity.current

    val collapseRangePx = with(density) { 56.dp.toPx() }
    val collapseProgress = (scrollState.value / collapseRangePx).coerceIn(0f, 1f)

    val selectedEntry = remember(singState.catalog, singState.config.selectedModelId) {
        singState.catalog.findModel(singState.config.selectedModelId)
    }
    val selectedVersion = remember(selectedEntry, singState.config.selectedVersionFile, deviceProfile, singState.config.hardwareTarget) {
        if (selectedEntry == null) {
            null
        } else if (singState.config.selectedVersionFile.isNotBlank()) {
            selectedEntry.versions.firstOrNull { it.fileName == singState.config.selectedVersionFile }
                ?: SingModelCatalog.selectRecommendedVersion(selectedEntry, deviceProfile, singState.config.hardwareTarget)
        } else {
            SingModelCatalog.selectRecommendedVersion(selectedEntry, deviceProfile, singState.config.hardwareTarget)
        }
    }
    val selectedIntegrity = rememberSingIntegrity(controller?.modelManager, selectedVersion, singState)

    val isViNNetModel = selectedEntry?.isViNNetModel == true || selectedVersion?.isVinet == true
    val isMnnModel = selectedVersion?.isMnn == true
    val isOnnxModel = selectedVersion?.isOnnx == true || (selectedVersion == null && !isViNNetModel)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        // Collapsing M3E Top App Bar
        SingMainTopBar(
            collapseProgress = collapseProgress,
            onBack = onBack,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scrollState),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                // Large expressive title that smoothly collapses into the top bar
                if (collapseProgress < 0.99f) {
                    val expand = 1f - collapseProgress
                    SingText(
                        text = "人声分离",
                        color = colors.onSurface,
                        fontSize = (28f - 4f * collapseProgress).sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .padding(start = 6.dp, top = (4f * expand).dp, bottom = (14f * expand).dp)
                            .graphicsLayer { alpha = expand },
                    )
                }

                // 1. Status & Active Model Card (Upstream StatusCard grouped section)
                SingStatusAndModelSection(
                    singState = singState,
                    singEnabled = singEnabled,
                    busy = busy,
                    moduleStatus = moduleStatus,
                    selectedEntry = selectedEntry,
                    selectedVersion = selectedVersion,
                    selectedIntegrity = selectedIntegrity,
                    onToggleMaster = onToggleMaster,
                    onOpenModelSelection = onOpenModelSelection,
                    onCancelDownload = { controller?.cancelDownload() },
                    onInstall = { controller?.installRuntimeAsync() },
                    downloadSize = controller?.runtimeManager?.dspDownloadSize,
                    abi = controller?.runtimeManager?.abi.orEmpty(),
                )

                // 2. Quick Actions Row (Upstream QuickActionsRow)
                SingQuickActionsRow(
                    singEnabled = singEnabled,
                    singState = singState,
                    hasReadyModel = selectedIntegrity == SingModelIntegrity.READY,
                    busy = busy,
                    onToggleSeparation = {
                        if (!singEnabled || controller == null) {
                            toast.show("请先开启人声分离")
                            return@SingQuickActionsRow
                        }
                        if (!singState.separationActive && selectedIntegrity != SingModelIntegrity.READY) {
                            toast.show("请先下载并选择分离模型")
                            onOpenModelSelection()
                            return@SingQuickActionsRow
                        }
                        val wantActive = !singState.separationActive
                        scope.launch {
                            val msg = withContext(Dispatchers.IO) {
                                controller.toggleSeparationFromUi(wantActive)
                            }
                            toast.show(msg)
                        }
                    },
                    onOpenModelSelection = onOpenModelSelection,
                    onVerifyModel = {
                        if (!singEnabled || controller == null) {
                            toast.show("请先开启人声分离")
                        } else {
                            scope.launch {
                                val msg = withContext(Dispatchers.IO) { controller.verifySelectedModelIntegrity() }
                                toast.show(msg)
                            }
                        }
                    },
                )

                // Status / error notice strip
                if (singState.lastError.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.errorContainer)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        SingText(
                            text = singState.lastError,
                            color = colors.onErrorContainer,
                            fontSize = 12.5.sp,
                            lineHeight = 17.sp,
                        )
                    }
                } else if (singState.lastMessage.isNotBlank() && singEnabled) {
                    SingText(
                        text = singState.lastMessage,
                        color = colors.onSurfaceVariant,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 4.dp),
                    )
                }

                // 3. Real-time Dual-Stem Mixer Card
                SingLiveMixerSection(
                    singEnabled = singEnabled,
                    singState = singState,
                    onVocalChange = { controller?.setVocalVolume(it) },
                    onAccompanimentChange = { controller?.setAccompanimentVolume(it) },
                    onPreset = { v, a -> controller?.setStemVolumes(v, a) },
                )

                // 4. Sing Settings Section (Upstream SingSettingsCard)
                SingSettingsSection(
                    singEnabled = singEnabled && !busy && !singState.isDownloading,
                    config = singState.config,
                    onPreserveSideChange = { v -> controller?.updateConfig({ it.copy(preserveSide = v) }) },
                    onTwoWaySliderChange = { v -> controller?.updateConfig({ it.copy(twoWaySlider = v) }) },
                    onAllowZeroFloorChange = { v -> controller?.updateConfig({ it.copy(allowZeroFloor = v) }) },
                    onMicFadeChange = { v -> controller?.updateConfig({ it.copy(micFade = v) }) },
                    onPreferSingChange = { v -> controller?.updateConfig({ it.copy(preferSing = v) }) },
                    onSmoothVocalRampChange = { v -> controller?.updateConfig({ it.copy(smoothVocalRamp = v) }) },
                )

                // 5. Performance & Hardware Section (Upstream PerformanceSettingsCard, model-aware)
                SingPerformanceSection(
                    singEnabled = singEnabled && !busy && !singState.isDownloading,
                    config = singState.config,
                    isOnnxModel = isOnnxModel,
                    isMnnModel = isMnnModel,
                    isViNNetModel = isViNNetModel,
                    mdx = selectedEntry?.takeUnless { it.isTimeDomain || it.isVrModel },
                    onPassesChange = { v -> controller?.updateConfig({ it.copy(mdxPasses = v) }) },
                    onCleanChange = { v -> controller?.updateConfig({ it.copy(cleanVocals = v) }) },
                    onEcoModeChange = { v -> controller?.updateConfig({ it.copy(ecoMode = v) }) },
                    onHardwareTargetChange = { target ->
                        val msg = controller?.updateConfig(
                            transform = { it.copy(hardwareTarget = target) },
                            reloadBackend = true,
                        )
                        toast.show(msg)
                    },
                    onMnnLowPrecisionChange = { v ->
                        val msg = controller?.updateConfig(
                            transform = { it.copy(mnnLowPrecision = v) },
                            reloadBackend = true,
                        )
                        toast.show(msg)
                    },
                    onCpuThreadsChange = { threads -> controller?.setCpuThreads(threads) },
                )

                // 6. Processing & Pipeline Details Card (Upstream PipelineDetailsCard)
                SingPipelineDetailsSection(
                    controller = controller,
                    singState = singState,
                    deviceProfile = deviceProfile,
                )

                // 7. Upstream Project Attribution Card
                SingCreditSection(
                    onOpenGitHub = { openUpstreamSingLink(context, toast) },
                )

                Spacer(Modifier.height(24.dp + bottomPadding))
            }
        }
    }
}

@Composable
private fun SingMainTopBar(
    collapseProgress: Float,
    onBack: () -> Unit,
) {
    val colors = LocalSingM3eColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.background)
            .statusBarsPadding()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .semantics { contentDescription = "返回" }
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            SingBackIcon(tint = colors.onSurface)
        }
        Spacer(Modifier.width(6.dp))
        if (collapseProgress > 0.35f) {
            val alpha = ((collapseProgress - 0.35f) / 0.65f).coerceIn(0f, 1f)
            SingText(
                text = "人声分离",
                color = colors.onSurface,
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .graphicsLayer { this.alpha = alpha },
            )
        }
    }
}

@Composable
private fun SingStatusAndModelSection(
    singState: SingUiState,
    singEnabled: Boolean,
    busy: Boolean,
    moduleStatus: String,
    selectedEntry: SingModelEntry?,
    selectedVersion: SingModelVersion?,
    selectedIntegrity: SingModelIntegrity,
    onToggleMaster: (Boolean) -> Unit,
    onOpenModelSelection: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstall: () -> Unit,
    downloadSize: String?,
    abi: String,
) {
    val colors = LocalSingM3eColors.current
    val hasIssue = moduleStatus.isNotBlank()
    val statusTitle = when {
        hasIssue -> "暂时无法使用人声分离"
        !singEnabled -> "人声分离"
        singState.transitioning -> "歌曲过渡中"
        singState.runtimeChecking -> "正在检查运行库…"
        !singState.runtimeReady && downloadSize == null -> "此设备暂不支持人声分离"
        singState.isDownloading && !singState.runtimeReady -> "正在安装运行库…"
        singState.isDownloading -> "正在准备模型…"
        !singState.runtimeReady -> "需要安装运行库"
        singState.missingDependencies.isNotBlank() -> "需要安装模型运行库"
        singState.separationActive -> "正在分离人声"
        singState.engineLoading -> "正在加载模型…"
        singState.engineReady -> "人声分离已就绪"
        selectedEntry == null -> "请选择分离模型"
        selectedIntegrity == SingModelIntegrity.MISSING -> "需要下载模型"
        selectedIntegrity != SingModelIntegrity.READY -> "请重新下载模型"
        else -> "人声分离已启用"
    }
    val statusSub = when {
        hasIssue -> moduleStatus
        !singEnabled -> "分别调节人声与伴奏音量。首次使用需下载运行库和模型。"
        singState.transitioning -> "混音或交叉渐变结束后，可点按麦克风重新开启。"
        singState.runtimeChecking -> "正在验证本地文件。"
        singState.isDownloading -> "下载完成后将自动校验文件。"
        !singState.runtimeReady -> if (downloadSize == null) "暂无适用的运行库。" else "安装完成后即可选择模型。"
        singState.missingDependencies.isNotBlank() -> "安装完成后可使用所选模型。"
        singState.dolbyOverrideActive -> "分离期间使用立体声音轨。"
        singState.engineReady && !singState.separationActive -> "点按「开启分离」或歌词页的麦克风即可使用。"
        singState.engineReady -> singState.backendSummary
        selectedEntry == null -> "在下方选择一个分离模型。"
        else -> singState.deviceSummary
    }

    val badgeBg = when {
        hasIssue -> colors.warning.copy(alpha = if (colors.isDark) 0.22f else 0.18f)
        !singEnabled -> colors.surfaceContainerHigh
        singState.separationActive -> colors.primary
        singState.engineReady -> colors.primaryContainer
        else -> colors.surfaceContainerHigh
    }
    val badgeFg = when {
        hasIssue -> colors.warning
        !singEnabled -> colors.onSurfaceVariant
        singState.separationActive -> colors.onPrimary
        singState.engineReady -> colors.onPrimaryContainer
        else -> colors.primary
    }

    SingGroupedSection(title = null) {
        // Item 1: Module Status + Master Switch
        item(key = "status_master") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !busy, role = Role.Switch) { onToggleMaster(!singEnabled) }
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(badgeBg),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        hasIssue -> SingWarningIcon(tint = badgeFg, size = 22.dp)
                        singEnabled -> SingCheckIcon(tint = badgeFg, size = 22.dp)
                        else -> SingXMarkIcon(tint = badgeFg, size = 20.dp)
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    SingText(
                        text = statusTitle,
                        color = colors.onSurface,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    SingText(
                        text = statusSub,
                        color = if (hasIssue) colors.warning else colors.onSurfaceVariant,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                SingM3eSwitch(
                    checked = singEnabled,
                    enabled = !busy,
                    onCheckedChange = onToggleMaster,
                )
            }
        }

        if (singEnabled && !singState.runtimeChecking && downloadSize != null &&
            (!singState.runtimeReady || singState.missingDependencies.isNotBlank())) {
            item(key = "runtime_install") {
                val prompt = when {
                    !singState.runtimeReady -> "将从 Sing for Android 下载约 $downloadSize 的安装包（$abi），仅提取 DSP 和 MNN 相关组件，无需安装该应用。"
                    else -> "将从 Maven Central 下载所选模型需要的 ${singState.missingDependencies}。"
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp)) {
                    SingText(text = prompt, color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 18.sp)
                    if (!singState.isDownloading) {
                        Spacer(Modifier.height(8.dp))
                        SingM3eActionButton(
                            onClick = onInstall,
                            enabled = !busy,
                            emphasized = true,
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) { fg ->
                            SingText(text = if (singState.lastError.isBlank()) "下载并安装" else "重试下载",
                                color = fg, fontSize = 14.sp)
                        }
                    }
                }
            }
        }

        // Item 2: Neural Model Selector Row (navigates to dedicated ModelSelectionScreen)
        item(key = "neural_model") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onOpenModelSelection)
                    .padding(horizontal = 18.dp, vertical = 15.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(colors.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        SingNeuralIcon(tint = colors.onSurface, size = 22.dp)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        SingText(
                            text = when {
                                !singState.backendDeferred -> "分离模型"
                                singState.separationActive -> "分离模型（关麦后应用）"
                                else -> "分离模型（等待缓冲结束）"
                            },
                            color = colors.onSurface,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val summaryLine = if (selectedEntry != null && selectedVersion != null) {
                            "${selectedEntry.name}\n${selectedVersion.shortDisplayTitle} · ${selectedVersion.sizeFormatted}"
                        } else {
                            "浏览可用模型"
                        }
                        SingText(
                            text = summaryLine,
                            color = colors.onSurfaceVariant,
                            fontSize = 12.sp,
                            lineHeight = 16.5.sp,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    if (selectedEntry != null && singEnabled) {
                        val stateBadge = when (selectedIntegrity) {
                            SingModelIntegrity.READY -> "已下载"
                            SingModelIntegrity.MISSING -> "未下载"
                            SingModelIntegrity.SIZE_MISMATCH -> "不完整"
                            SingModelIntegrity.CORRUPTED -> "已损坏"
                        }
                        SingStatusBadge(
                            text = stateBadge,
                            highlighted = selectedIntegrity == SingModelIntegrity.READY,
                            warning = selectedIntegrity == SingModelIntegrity.SIZE_MISMATCH ||
                                selectedIntegrity == SingModelIntegrity.CORRUPTED,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    SingChevronRightIcon(tint = colors.onSurfaceVariant)
                }

                // Inline live download banner when downloading in background
                val prog = singState.downloadProgress
                if (singState.isDownloading && prog != null) {
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SingText(
                            text = prog.stage.ifBlank { "正在下载…" },
                            color = colors.primary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        SingText(
                            text = "${(prog.fraction * 100f).roundToInt().coerceIn(0, 100)}%",
                            color = colors.primary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.width(8.dp))
                        SingText(
                            text = "取消",
                            color = colors.error,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(role = Role.Button, onClick = onCancelDownload)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    SingM3eWavyProgressBar(progress = prog.fraction.coerceIn(0f, 1f))
                }
            }
        }
    }
}

@Composable
private fun SingQuickActionsRow(
    singEnabled: Boolean,
    singState: SingUiState,
    hasReadyModel: Boolean,
    busy: Boolean,
    onToggleSeparation: () -> Unit,
    onOpenModelSelection: () -> Unit,
    onVerifyModel: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val toggleLabel = when {
            singState.transitioning -> "过渡中"
            singState.engineLoading -> "加载中…"
            singState.separationActive -> "停止分离"
            else -> "开启分离"
        }
        SingM3eActionButton(
            onClick = onToggleSeparation,
            enabled = singEnabled && !busy && !singState.engineLoading && !singState.transitioning &&
                singState.runtimeReady && singState.missingDependencies.isBlank(),
            emphasized = singState.separationActive,
            modifier = Modifier.weight(1.1f),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) { fg ->
            SingMicIcon(tint = fg, size = 16.dp)
            Spacer(Modifier.width(5.dp))
            SingText(
                text = toggleLabel,
                color = fg,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        SingM3eActionButton(
            onClick = onOpenModelSelection,
            enabled = true,
            emphasized = false,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) { fg ->
            SingNeuralIcon(tint = fg, size = 16.dp)
            Spacer(Modifier.width(5.dp))
            SingText(
                text = "选择模型",
                color = fg,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        SingM3eActionButton(
            onClick = onVerifyModel,
            enabled = singEnabled && hasReadyModel && !singState.isDownloading,
            emphasized = false,
            modifier = Modifier.weight(0.95f),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) { fg ->
            SingShieldCheckIcon(tint = fg, size = 16.dp)
            Spacer(Modifier.width(5.dp))
            SingText(
                text = "校验模型",
                color = fg,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SingLiveMixerSection(
    singEnabled: Boolean,
    singState: SingUiState,
    onVocalChange: (Float) -> Unit,
    onAccompanimentChange: (Float) -> Unit,
    onPreset: (Float, Float) -> Unit,
) {
    val colors = LocalSingM3eColors.current
    val vocalPct = (singState.config.vocalVolume * 100f).roundToInt().coerceIn(0, 100)
    val instPct = (singState.config.accompanimentVolume * 100f).roundToInt().coerceIn(0, 100)
    val presets = remember {
        listOf(
            Triple("纯伴奏", 0.0f, 1.0f),
            Triple("跟唱", 0.15f, 1.0f),
            Triple("原唱", 1.0f, 1.0f),
            Triple("纯人声", 1.0f, 0.0f),
        )
    }
    val activePresetIdx = presets.indexOfFirst { (_, pv, pa) ->
        abs(singState.config.vocalVolume - pv) <= 0.02f &&
            abs(singState.config.accompanimentVolume - pa) <= 0.02f
    }

    SingGroupedSection(title = "实时混音") {
        item(key = "mixer_controls") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            ) {
                // Vocal Volume
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SingMicIcon(tint = colors.onSurface, size = 18.dp)
                    Spacer(Modifier.width(10.dp))
                    SingText(
                        text = "人声音量",
                        color = colors.onSurface,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    SingText(
                        text = "$vocalPct%",
                        color = if (singEnabled) colors.primary else colors.onSurfaceVariant,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(4.dp))
                SingM3eSlider(
                    value = singState.config.vocalVolume,
                    onValueChange = onVocalChange,
                    valueRange = 0f..1f,
                    enabled = singEnabled,
                )

                Spacer(Modifier.height(10.dp))

                // Accompaniment Volume
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SingMusicIcon(tint = colors.onSurface, size = 18.dp)
                    Spacer(Modifier.width(10.dp))
                    SingText(
                        text = "伴奏音量",
                        color = colors.onSurface,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    SingText(
                        text = "$instPct%",
                        color = if (singEnabled) colors.primary else colors.onSurfaceVariant,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(4.dp))
                SingM3eSlider(
                    value = singState.config.accompanimentVolume,
                    onValueChange = onAccompanimentChange,
                    valueRange = 0f..1f,
                    enabled = singEnabled,
                )

                Spacer(Modifier.height(14.dp))

                SingM3eConnectedButtonGroup(
                    items = presets,
                    selectedIndex = activePresetIdx,
                    labelOf = { it.first },
                    enabled = singEnabled,
                    onSelect = { _, preset -> onPreset(preset.second, preset.third) },
                )
            }
        }
    }
}

@Composable
private fun SingSettingsSection(
    singEnabled: Boolean,
    config: SingConfig,
    onPreserveSideChange: (Boolean) -> Unit,
    onTwoWaySliderChange: (Boolean) -> Unit,
    onAllowZeroFloorChange: (Boolean) -> Unit,
    onMicFadeChange: (Boolean) -> Unit,
    onPreferSingChange: (Boolean) -> Unit,
    onSmoothVocalRampChange: (Boolean) -> Unit,
) {
    SingGroupedSection(title = "分离设置") {
        item(key = "preserve_side") {
            SingSettingSwitchRow(
                icon = { SingPreserveSideIcon(tint = it) },
                title = "保留左右声道和声",
                description = "降低居中的人声，尽量保留左右声道中的和声与伴唱。",
                checked = config.preserveSide,
                enabled = singEnabled,
                onCheckedChange = onPreserveSideChange,
            )
        }
        item(key = "two_way_slider") {
            SingSettingSwitchRow(
                icon = { SingSliderIcon(tint = it) },
                title = "双向音量滑块",
                description = "歌词页滑块居中时保留人声和伴奏。向上滑动可降低伴奏，向下滑动可降低人声。",
                checked = config.twoWaySlider,
                enabled = singEnabled,
                onCheckedChange = onTwoWaySliderChange,
            )
        }
        item(key = "allow_zero_floor") {
            SingSettingSwitchRow(
                icon = { SingMicIcon(tint = it, size = 22.dp) },
                title = "允许将人声音量调至 0%",
                description = "将歌词页滑块拖到底部可静音分离出的人声。伴奏中仍可能听到部分原唱。",
                checked = config.allowZeroFloor,
                enabled = singEnabled,
                onCheckedChange = onAllowZeroFloorChange,
            )
        }
        item(key = "smooth_ramp") {
            SingSettingSwitchRow(
                icon = { SingWaveIcon(tint = it) },
                title = "平滑调节音量",
                description = "调节人声或伴奏时，用短暂渐变减少音量突变。",
                checked = config.smoothVocalRamp,
                enabled = singEnabled,
                onCheckedChange = onSmoothVocalRampChange,
            )
        }
        item(key = "mic_fade") {
            SingSettingSwitchRow(
                icon = { SingMicIcon(tint = it, size = 22.dp) },
                title = "开关麦渐变",
                description = "开麦后用 0.6 秒从原声过渡到分离。关麦时使用已有缓冲淡出，缓冲不足时会缩短。",
                checked = config.micFade,
                enabled = singEnabled,
                onCheckedChange = onMicFadeChange,
            )
        }
        item(key = "prefer_sing") {
            SingSettingSwitchRow(
                icon = { SingWaveIcon(tint = it) },
                title = "切歌时优先人声分离",
                description = "分离期间跳过新的智能混音和交叉淡化。已安排的过渡仍由播放器完成，届时会关闭分离。",
                checked = config.preferSing,
                enabled = singEnabled,
                onCheckedChange = onPreferSingChange,
            )
        }
    }
}

@Composable
private fun SingPerformanceSection(
    singEnabled: Boolean,
    config: SingConfig,
    isOnnxModel: Boolean,
    isMnnModel: Boolean,
    isViNNetModel: Boolean,
    mdx: SingModelEntry?,
    onPassesChange: (Int) -> Unit,
    onCleanChange: (Boolean) -> Unit,
    onEcoModeChange: (Boolean) -> Unit,
    onHardwareTargetChange: (SingConfig.HardwareTarget) -> Unit,
    onMnnLowPrecisionChange: (Boolean) -> Unit,
    onCpuThreadsChange: (Int) -> Unit,
) {
    val colors = LocalSingM3eColors.current
    val targets = SingConfig.HardwareTarget.entries
    val effectiveTarget = config.hardwareTarget
    val selectedTargetIdx = targets.indexOf(effectiveTarget)

    SingGroupedSection(
        title = "性能与硬件加速",
        sectionKey = "$isViNNetModel-$isMnnModel-$isOnnxModel",
    ) {
        if (mdx != null) {
            item(key = "mdx_passes") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 15.dp)) {
                    SingText(text = "MDX 推理次数", color = colors.onSurface, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold)
                    SingText(text = "2× 对反相结果取平均，4× 再交换左右声道。多次推理更耗电，卡顿时请选择 1×。",
                        color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 16.sp)
                    Spacer(Modifier.height(12.dp))
                    val passes = listOf(1, 2, 4)
                    SingM3eConnectedButtonGroup(
                        items = passes, selectedIndex = passes.indexOf(config.mdxPasses).coerceAtLeast(0),
                        labelOf = { "$it×" }, enabled = singEnabled,
                        onSelect = { _, n -> onPassesChange(n) },
                    )
                }
            }
            if (!mdx.isInstrumental) {
                item(key = "clean_vocals") {
                    SingSettingSwitchRow(
                        icon = { SingWaveIcon(tint = it) },
                        title = "人声净化（实验性）",
                        description = "减弱人声轨里残留的伴奏。较轻的人声也可能被削弱，听伴奏时可能保留更多原唱。",
                        checked = config.cleanVocals, enabled = singEnabled,
                        onCheckedChange = onCleanChange,
                    )
                }
            }
        }
        item(key = "eco_mode") {
            SingSettingSwitchRow(
                icon = { SingEcoIcon(tint = it) },
                title = "节能模式",
                description = "缓冲充足时降低处理频率，以减少耗电。",
                checked = config.ecoMode,
                enabled = singEnabled,
                onCheckedChange = onEcoModeChange,
            )
        }
        if (!isViNNetModel) {
            item(key = "hardware_target") {
                val targetDesc = when (effectiveTarget) {
                    SingConfig.HardwareTarget.AUTO -> "根据模型和设备选择加速方式。硬件加速不可用时，尝试使用 CPU。"
                    SingConfig.HardwareTarget.NPU -> if (isMnnModel) "优先使用 NPU。不可用时尝试使用 GPU 或 CPU。"
                        else "在支持的骁龙设备上优先使用 QNN。实际加速效果取决于模型和驱动。"
                    SingConfig.HardwareTarget.GPU -> if (isMnnModel) "优先使用 GPU。不可用时尝试使用 CPU。"
                        else "ONNX 通过 Android NNAPI 请求加速，由系统选择可用硬件。"
                    SingConfig.HardwareTarget.NNAPI -> "通过 Android NNAPI 请求硬件加速，由系统选择可用硬件。"
                    SingConfig.HardwareTarget.CPU -> "使用 CPU 处理音频。可在下方调整线程数。"
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 15.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SingCpuIcon(tint = colors.onSurface.copy(alpha = if (singEnabled) 1f else 0.4f))
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            SingText(
                                text = "加速偏好",
                                color = colors.onSurface.copy(alpha = if (singEnabled) 1f else 0.4f),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            SingText(
                                text = targetDesc,
                                color = colors.onSurfaceVariant.copy(alpha = if (singEnabled) 1f else 0.4f),
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    SingM3eConnectedButtonGroup(
                        items = targets,
                        selectedIndex = selectedTargetIdx,
                        labelOf = { target ->
                            when (target) {
                                SingConfig.HardwareTarget.AUTO -> "自动"
                                SingConfig.HardwareTarget.NPU -> "NPU"
                                SingConfig.HardwareTarget.GPU -> "GPU"
                                SingConfig.HardwareTarget.NNAPI -> "NNAPI"
                                SingConfig.HardwareTarget.CPU -> "CPU"
                            }
                        },
                        enabled = singEnabled,
                        onSelect = { _, target -> onHardwareTargetChange(target) },
                    )
                }
            }
        }
        if (!isViNNetModel && isMnnModel) {
            item(key = "mnn_fp16") {
                SingSettingSwitchRow(
                    icon = { SingGridIcon(tint = it) },
                    title = "MNN 低精度计算",
                    description = "允许 MNN 在支持的设备上降低计算精度，可能影响分离效果。",
                    checked = config.mnnLowPrecision,
                    enabled = singEnabled,
                    onCheckedChange = onMnnLowPrecisionChange,
                )
            }
        }
        item(key = "cpu_threads") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 15.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SingLayersIcon(tint = colors.onSurface.copy(alpha = if (singEnabled) 1f else 0.4f))
                    Spacer(Modifier.width(16.dp))
                    SingText(
                        text = "CPU 线程数",
                        color = colors.onSurface.copy(alpha = if (singEnabled) 1f else 0.4f),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    SingText(
                        text = "${config.cpuThreads} 线程",
                        color = if (singEnabled) colors.primary else colors.onSurfaceVariant,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(8.dp))
                SingM3eSlider(
                    value = config.cpuThreads.toFloat(),
                    onValueChange = { raw -> onCpuThreadsChange(raw.roundToInt()) },
                    valueRange = SingConfig.MIN_CPU_THREADS.toFloat()..SingConfig.MAX_CPU_THREADS.toFloat(),
                    steps = SingConfig.MAX_CPU_THREADS - SingConfig.MIN_CPU_THREADS - 1,
                    enabled = singEnabled,
                )
                SingText(
                    text = "仅在使用 CPU 处理时生效。增加线程数可能提高耗电量。",
                    color = colors.onSurfaceVariant.copy(alpha = if (singEnabled) 1f else 0.4f),
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
        }
    }
}

@Composable
private fun SingPipelineDetailsSection(
    controller: SingController?,
    singState: SingUiState,
    deviceProfile: SingDeviceProfile,
) {
    val colors = LocalSingM3eColors.current
    val loaded = singState.loadedModel

    SingGroupedSection(title = "运行详情") {
        item(key = "pipeline_details") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SingSpeedometerIcon(tint = colors.onSurface, size = 22.dp)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        SingText(
                            text = "设备信息",
                            color = colors.onSurface,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        SingText(
                            text = deviceProfile.summaryText,
                            color = colors.onSurfaceVariant,
                            fontSize = 12.sp,
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                SingM3eDivider(alpha = 0.45f)
                Spacer(Modifier.height(8.dp))

                SingPipelineSpecRow(label = "已加载模型", value = loaded?.entry?.name ?: "未加载")
                if (loaded != null) {
                    SingPipelineSpecRow(label = "模型版本", value = loaded.version.shortDisplayTitle)
                    SingPipelineSpecRow(label = "处理方式", value = loaded.method)
                    SingPipelineSpecRow(label = "模型输入", value = loaded.inputFormat)
                }
                SingPipelineSpecRow(label = "当前引擎", value = singState.backendSummary)
                if (singState.engineReady && controller != null) {
                    SingLivePerformance(controller, singState.separationActive, loaded)
                }
                SingPipelineSpecRow(
                    label = "音轨选择",
                    value = when {
                        singState.dolbyOverrideActive -> "分离期间仅使用立体声"
                        singState.currentTrackIsDolby -> "开启分离时切换至立体声"
                        else -> "按播放设置选择"
                    },
                )
            }
        }
    }
}

@Composable
private fun SingLivePerformance(controller: SingController, active: Boolean, loaded: SingLoadedModel?) {
    var stats by remember(controller, active, loaded) { mutableStateOf(controller.performanceSnapshot()) }
    LaunchedEffect(controller, active, loaded) {
        while (active) {
            stats = controller.performanceSnapshot()
            kotlinx.coroutines.delay(1000L)
        }
    }
    val s = stats
    if (s == null) {
        SingPipelineSpecRow(label = "播放实测", value = "开麦播放后显示")
        return
    }
    fun ms(value: Long) = if (value < 0) "—" else "$value ms"
    fun speed(value: Double?) = value?.let { String.format(java.util.Locale.US, "%.2f×", it) } ?: "—"
    SingPipelineSpecRow(label = "首块收集 / 送入速度", value = "${ms(s.inputMs)} / ${speed(s.inputSpeed)}")
    SingPipelineSpecRow(label = "首次推理", value = if (s.firstInferenceNs < 0) "—"
        else String.format(java.util.Locale.US, "%.1f ms", s.firstInferenceNs / 1e6))
    SingPipelineSpecRow(label = "首块就绪 / 首次输出", value = "${ms(s.firstReadyMs)} / ${ms(s.firstOutputMs)}")
    SingPipelineSpecRow(label = "推理速度（${s.blocks} 块）", value = speed(s.backendSpeed))
    SingPipelineSpecRow(label = "待播放 / 已分离", value = "${ms(s.bufferedMs)} / ${ms(s.readyMs)}")
    SingPipelineSpecRow(label = "分离缓冲耗尽", value = "${s.gaps} 次")
    SingPipelineSpecRow(label = "AudioTrack 欠载增量", value = s.underruns?.let { "$it 次" } ?: "—")
    SingText(text = "从收到音频开始计时。推理速度按模型步长估算，未计入编解码和音频设备延迟。缓冲耗尽时设备可能仍有余量。",
        color = LocalSingM3eColors.current.onSurfaceVariant, fontSize = 12.sp, lineHeight = 16.sp)
}

@Composable
private fun SingCreditSection(
    onOpenGitHub: () -> Unit,
) {
    val colors = LocalSingM3eColors.current
    SingGroupedSection(title = "关于此功能") {
        item(key = "upstream_credit") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onOpenGitHub)
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SingGitHubIcon(tint = colors.onSurface, size = 26.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        SingText(
                            text = "Sing for Android",
                            color = colors.onSurface,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        SingText(
                            text = "Original project by 22cms · GPL-3.0",
                            color = colors.onSurfaceVariant,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    SingExternalLinkIcon(tint = colors.onSurfaceVariant, size = 18.dp)
                }
                SingText(
                    text = "基于开源项目 Sing for Android 开发。",
                    color = colors.onSurfaceVariant,
                    fontSize = 12.sp,
                    lineHeight = 16.5.sp,
                )
            }
        }
    }
}

private fun openUpstreamSingLink(context: Context, toast: SettingsToastPresenter) {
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
