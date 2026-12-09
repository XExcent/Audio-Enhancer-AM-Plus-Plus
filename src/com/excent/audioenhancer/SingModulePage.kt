/*
 * Material 3 Expressive Main Screen & Navigation Host for AM++ Sing.
 * Frontend architecture and UX logic adapted from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 */
package com.excent.audioenhancer

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val UPSTREAM_SING_GITHUB_URL = "https://github.com/22cms/sing-for-android"

private enum class SingPageRoute {
    MAIN,
    MODEL_SELECTION,
}

@Composable
internal fun SingModulePage(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    onBack: () -> Unit,
    setBackInterceptor: ((() -> Boolean)?) -> Unit,
    onSettingsChanged: () -> Unit,
) {
    var saved by remember { mutableStateOf(plugin.currentSettings()) }
    var moduleStatus by remember { mutableStateOf(safeModuleStatus(plugin, Settings.Feature.SING)) }
    var busy by remember { mutableStateOf(false) }
    var singState by remember { mutableStateOf(plugin.singUiState()) }
    var route by remember { mutableStateOf(SingPageRoute.MAIN) }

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

    DisposableEffect(route) {
        if (route == SingPageRoute.MODEL_SELECTION) {
            setBackInterceptor {
                route = SingPageRoute.MAIN
                true
            }
        } else {
            setBackInterceptor(null)
        }
        onDispose { setBackInterceptor(null) }
    }

    SingM3eTheme {
        AnimatedContent(
            targetState = route,
            transitionSpec = {
                if (targetState == SingPageRoute.MODEL_SELECTION) {
                    (slideInHorizontally(animationSpec = singSpatialSpring()) { it / 3 } +
                        fadeIn(animationSpec = singEffectSpring())) togetherWith
                        (slideOutHorizontally(animationSpec = singSpatialSpring()) { -it / 6 } +
                            fadeOut(animationSpec = singEffectSpring()))
                } else {
                    (slideInHorizontally(animationSpec = singSpatialSpring()) { -it / 4 } +
                        fadeIn(animationSpec = singEffectSpring())) togetherWith
                        (slideOutHorizontally(animationSpec = singSpatialSpring()) { it / 3 } +
                            fadeOut(animationSpec = singEffectSpring()))
                }
            },
            label = "singRouteTransition",
        ) { activeRoute ->
            when (activeRoute) {
                SingPageRoute.MAIN -> SingMainScreen(
                    singState = singState,
                    singEnabled = singEnabled,
                    busy = busy,
                    moduleStatus = moduleStatus,
                    controller = controller,
                    deviceProfile = deviceProfile,
                    toast = toast,
                    bottomPadding = bottomPadding,
                    onBack = onBack,
                    onOpenModelSelection = { route = SingPageRoute.MODEL_SELECTION },
                    onToggleMaster = ::toggleMasterModule,
                )

                SingPageRoute.MODEL_SELECTION -> SingModelSelectionScreen(
                    singState = singState,
                    singEnabled = singEnabled,
                    controller = controller,
                    deviceProfile = deviceProfile,
                    toast = toast,
                    bottomPadding = bottomPadding,
                    onBack = { route = SingPageRoute.MAIN },
                )
            }
        }
    }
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
    val selectedIntegrity = remember(selectedVersion, singState.isDownloading, singState.lastMessage, singEnabled) {
        if (selectedVersion == null) {
            SingModelIntegrity.MISSING
        } else {
            controller?.modelManager?.checkIntegrity(selectedVersion) ?: SingModelIntegrity.MISSING
        }
    }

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
                )

                // 2. Quick Actions Row (Upstream QuickActionsRow)
                SingQuickActionsRow(
                    singEnabled = singEnabled,
                    singState = singState,
                    hasReadyModel = selectedIntegrity == SingModelIntegrity.READY,
                    busy = busy,
                    onToggleSeparation = {
                        if (!singEnabled || controller == null) {
                            toast.show("请先开启上方「人声分离」模块开关")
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
                            toast.show("请先启用人声分离模块")
                        } else {
                            val msg = controller.verifySelectedModelIntegrity()
                            toast.show(msg)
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
                    singEnabled = singEnabled && !busy,
                    config = singState.config,
                    onPreserveSideChange = { v -> controller?.updateConfig({ it.copy(preserveSide = v) }) },
                    onTwoWaySliderChange = { v -> controller?.updateConfig({ it.copy(twoWaySlider = v) }) },
                    onAllowZeroFloorChange = { v -> controller?.updateConfig({ it.copy(allowZeroFloor = v) }) },
                    onSmoothVocalRampChange = { v -> controller?.updateConfig({ it.copy(smoothVocalRamp = v) }) },
                )

                // 5. Performance & Hardware Section (Upstream PerformanceSettingsCard, model-aware)
                SingPerformanceSection(
                    singEnabled = singEnabled && !busy,
                    config = singState.config,
                    isOnnxModel = isOnnxModel,
                    isMnnModel = isMnnModel,
                    isViNNetModel = isViNNetModel,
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
                    onCpuThreadsChange = { threads ->
                        controller?.updateConfig(
                            transform = { it.copy(cpuThreads = threads) },
                            reloadBackend = true,
                        )
                    },
                )

                // 6. Processing & Pipeline Details Card (Upstream PipelineDetailsCard)
                SingPipelineDetailsSection(
                    singState = singState,
                    selectedEntry = selectedEntry,
                    selectedVersion = selectedVersion,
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
                .size(40.dp)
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
) {
    val colors = LocalSingM3eColors.current
    val hasIssue = moduleStatus.isNotBlank()
    val statusTitle = when {
        hasIssue -> "模块状态异常"
        !singEnabled -> "人声分离未启用"
        singState.separationActive -> "实时人声分离运行中"
        singState.engineLoading -> "正在初始化推理引擎..."
        singState.engineReady -> "人声分离已就绪"
        selectedEntry == null || selectedIntegrity != SingModelIntegrity.READY -> "待下载分离模型"
        else -> "人声分离已启用"
    }
    val statusSub = when {
        hasIssue -> moduleStatus
        !singEnabled -> "默认关闭 · 启用后按需下载模型，不影响正常播放"
        singState.dolbyOverrideActive -> "${singState.backendSummary} · 已临时切至立体声"
        singState.engineReady -> singState.backendSummary
        selectedEntry == null -> "点击下方「神经网络模型」下载并选择模型"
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
                            text = "神经网络模型",
                            color = colors.onSurface,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val summaryLine = if (selectedEntry != null && selectedVersion != null) {
                            "${selectedEntry.name}\n${selectedVersion.shortDisplayTitle} · ${selectedVersion.sizeFormatted}"
                        } else {
                            "尚未选择模型，点击浏览并下载"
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
                            SingModelIntegrity.READY -> "已就绪"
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
                            text = prog.stage.ifBlank { "正在下载 ${prog.fileName}..." },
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
            singState.engineLoading -> "加载中..."
            singState.separationActive -> "停止分离"
            else -> "开启分离"
        }
        SingM3eActionButton(
            onClick = onToggleSeparation,
            enabled = singEnabled && !busy && !singState.engineLoading,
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
    onSmoothVocalRampChange: (Boolean) -> Unit,
) {
    SingGroupedSection(title = "分离设置") {
        item(key = "preserve_side") {
            SingSettingSwitchRow(
                icon = { SingPreserveSideIcon(tint = it) },
                title = "保留侧边和声",
                description = "仅削弱中置主唱人声，尽量保留左右声道和声与伴唱。",
                checked = config.preserveSide,
                enabled = singEnabled,
                onCheckedChange = onPreserveSideChange,
            )
        }
        item(key = "two_way_slider") {
            SingSettingSwitchRow(
                icon = { SingSliderIcon(tint = it) },
                title = "双向滑块模式",
                description = "在歌词页单滑块上，上半段削弱伴奏（清唱），下半段削弱人声（伴奏）；长按麦克风可呼出双滑块混音。",
                checked = config.twoWaySlider,
                enabled = singEnabled,
                onCheckedChange = onTwoWaySliderChange,
            )
        }
        item(key = "allow_zero_floor") {
            SingSettingSwitchRow(
                icon = { SingMicIcon(tint = it, size = 22.dp) },
                title = "允许完全消除人声",
                description = "解锁原生人声滑块下限至 0%，拉至底部可输出纯伴奏。",
                checked = config.allowZeroFloor,
                enabled = singEnabled,
                onCheckedChange = onAllowZeroFloorChange,
            )
        }
        item(key = "smooth_ramp") {
            SingSettingSwitchRow(
                icon = { SingWaveIcon(tint = it) },
                title = "平滑人声过渡",
                description = "调节人声音量或开关分离时平滑过渡，减少突兀的响度跳变。",
                checked = config.smoothVocalRamp,
                enabled = singEnabled,
                onCheckedChange = onSmoothVocalRampChange,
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
    onEcoModeChange: (Boolean) -> Unit,
    onHardwareTargetChange: (SingConfig.HardwareTarget) -> Unit,
    onMnnLowPrecisionChange: (Boolean) -> Unit,
    onCpuThreadsChange: (Int) -> Unit,
) {
    val colors = LocalSingM3eColors.current
    val targets = remember(isOnnxModel, isMnnModel) {
        if (isMnnModel) {
            listOf(
                SingConfig.HardwareTarget.AUTO,
                SingConfig.HardwareTarget.NPU,
                SingConfig.HardwareTarget.GPU,
                SingConfig.HardwareTarget.NNAPI,
                SingConfig.HardwareTarget.CPU,
            )
        } else {
            listOf(
                SingConfig.HardwareTarget.AUTO,
                SingConfig.HardwareTarget.NPU,
                SingConfig.HardwareTarget.GPU,
                SingConfig.HardwareTarget.CPU,
            )
        }
    }
    val effectiveTarget = if (config.hardwareTarget in targets) config.hardwareTarget else SingConfig.HardwareTarget.AUTO
    val selectedTargetIdx = targets.indexOf(effectiveTarget).coerceAtLeast(0)

    SingGroupedSection(
        title = "性能与硬件加速",
        sectionKey = "$isViNNetModel-$isMnnModel-$isOnnxModel",
    ) {
        item(key = "eco_mode") {
            SingSettingSwitchRow(
                icon = { SingEcoIcon(tint = it) },
                title = "节能缓冲限速",
                description = "缓冲充足后自动降低后台推理频率，显著减少发热与功耗。",
                checked = config.ecoMode,
                enabled = singEnabled,
                onCheckedChange = onEcoModeChange,
            )
        }
        if (!isViNNetModel) {
            item(key = "hardware_target") {
                val targetDesc = when (effectiveTarget) {
                    SingConfig.HardwareTarget.AUTO -> "自动按设备能力择优（优先高通 NPU / GPU，不可用时无缝回退 CPU）。"
                    SingConfig.HardwareTarget.NPU -> "优先使用高通 QNN Hexagon HTP NPU，功耗最低、速度最快。"
                    SingConfig.HardwareTarget.GPU -> "使用移动 GPU（OpenCL / Vulkan）执行神经网络推理。"
                    SingConfig.HardwareTarget.NNAPI -> "通过 Android NNAPI 调度硬件加速器（仅 MNN 可选）。"
                    SingConfig.HardwareTarget.CPU -> "强制使用多核 CPU（XNNPACK / NEON）推理，兼容性最高。"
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
                                text = "目标加速硬件",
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
                    title = "MNN 低精度 (FP16) 加速",
                    description = "GPU / MNN 后端启用 FP16 计算以提升实时吞吐量。",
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
                        text = "CPU 推理线程数",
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
                    onValueChange = { raw ->
                        val next = raw.roundToInt().coerceIn(SingConfig.MIN_CPU_THREADS, SingConfig.MAX_CPU_THREADS)
                        if (next != config.cpuThreads) onCpuThreadsChange(next)
                    },
                    valueRange = SingConfig.MIN_CPU_THREADS.toFloat()..SingConfig.MAX_CPU_THREADS.toFloat(),
                    steps = SingConfig.MAX_CPU_THREADS - SingConfig.MIN_CPU_THREADS - 1,
                    enabled = singEnabled,
                )
                SingText(
                    text = "在 CPU 回退、XNNPACK 或 Vi-NNet 原生引擎下生效，通常 4 线程为能效均衡点。",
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
    singState: SingUiState,
    selectedEntry: SingModelEntry?,
    selectedVersion: SingModelVersion?,
    deviceProfile: SingDeviceProfile,
) {
    val colors = LocalSingM3eColors.current
    val isViNNet = selectedEntry?.isViNNetModel == true || selectedVersion?.isVinet == true
    val isMnn = selectedVersion?.isMnn == true
    val isOnnx = selectedVersion?.isOnnx == true
    val requestedTarget = singState.config.hardwareTarget

    val engineText = when {
        selectedVersion == null -> "未选择模型"
        isViNNet -> "Native Vi-NNet (NEON C++)"
        isOnnx -> if (deviceProfile.supportsQnnHtp) "ONNX Runtime (QNN HTP)" else "ONNX Runtime"
        else -> "Alibaba MNN"
    }

    val rawPrecision = selectedVersion?.precisionBadge ?: "—"
    val precisionLabel: String
    val precisionWarn: Boolean
    when {
        selectedVersion == null -> {
            precisionLabel = "—"
            precisionWarn = false
        }
        rawPrecision == "FP32" && (requestedTarget == SingConfig.HardwareTarget.NPU || (requestedTarget == SingConfig.HardwareTarget.AUTO && deviceProfile.supportsQnnHtp)) && (isOnnx || isMnn) -> {
            precisionLabel = "FP32 → FP16"
            precisionWarn = true
        }
        isMnn && singState.config.mnnLowPrecision && rawPrecision == "FP32" -> {
            precisionLabel = "FP32 → FP16"
            precisionWarn = true
        }
        else -> {
            precisionLabel = rawPrecision
            precisionWarn = false
        }
    }

    val activeBackendText = singState.backendSummary
    val isFallback = !isViNNet && singState.engineReady && when (requestedTarget) {
        SingConfig.HardwareTarget.NPU -> !activeBackendText.contains("QNN", true) && !activeBackendText.contains("HTP", true) && !activeBackendText.contains("NPU", true)
        SingConfig.HardwareTarget.GPU -> !activeBackendText.contains("GPU", true) && !activeBackendText.contains("OpenCL", true) && !activeBackendText.contains("Vulkan", true)
        SingConfig.HardwareTarget.NNAPI -> !activeBackendText.contains("NNAPI", true)
        else -> false
    }
    val hardwareText = when {
        isViNNet -> "CPU (Vi-NNet 专用 NEON)"
        singState.engineReady -> if (isFallback) "$activeBackendText（已回退）" else activeBackendText
        requestedTarget == SingConfig.HardwareTarget.NPU && !deviceProfile.supportsQnnHtp -> "CPU / GPU（设备不支持 QNN NPU）"
        requestedTarget == SingConfig.HardwareTarget.NPU -> "Qualcomm Hexagon HTP NPU"
        requestedTarget == SingConfig.HardwareTarget.GPU -> "移动 GPU (OpenCL / Vulkan)"
        requestedTarget == SingConfig.HardwareTarget.NNAPI -> "Android NNAPI"
        requestedTarget == SingConfig.HardwareTarget.CPU -> "多核 CPU (${singState.config.cpuThreads} 线程)"
        deviceProfile.supportsQnnHtp -> "自动 (优先 Hexagon ${deviceProfile.hexagonArch ?: "HTP"})"
        else -> "自动 (GPU / CPU)"
    }

    val pipelineText = when {
        selectedEntry == null -> "KissFFT STFT → NN → iSTFT"
        selectedEntry.isTimeDomain -> "时域流式分帧 (${selectedEntry.blockSize}) → NN"
        selectedEntry.isVrModel -> "3 频段 STFT (${selectedEntry.fftSize}) → NN → iSTFT"
        else -> "KissFFT STFT (${selectedEntry.fftSize}) → NN → iSTFT"
    }
    val rate = selectedEntry?.sampleRate ?: 44100
    val rateLabel = if (rate % 1000 == 0) "${rate / 1000} kHz" else String.format(Locale.US, "%.1f kHz", rate / 1000.0)

    SingGroupedSection(title = "处理管线与引擎详情") {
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
                            text = "音频推理管线",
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

                SingPipelineSpecRow(label = "推理引擎", value = engineText)
                SingPipelineSpecRow(
                    label = "计算精度",
                    value = precisionLabel,
                    valueColor = if (precisionWarn) colors.warning else colors.onSurface,
                )
                SingPipelineSpecRow(
                    label = "运行硬件",
                    value = hardwareText,
                    valueColor = if (isFallback) colors.warning else colors.onSurface,
                )
                SingPipelineSpecRow(label = "音频管线", value = pipelineText)
                SingPipelineSpecRow(label = "音频格式", value = "$rateLabel · 立体声")
                SingPipelineSpecRow(
                    label = "杜比兼容",
                    value = if (singState.dolbyOverrideActive) "已临时切换立体声" else "开启分离时自动切立体声",
                    valueColor = if (singState.dolbyOverrideActive) colors.primary else colors.onSurface,
                )
            }
        }
    }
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
                    text = "本功能移植自 Sing for Android，并针对 AM++ 音质增强进行了适配与修改。",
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
