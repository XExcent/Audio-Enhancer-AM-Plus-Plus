/*
 * Material 3 Expressive Model Selection sub-screen for AM++ Sing.
 * Structure and multi-engine version picker inspired by Sing for Android's
 * ModelSelectionScreen, ModelFilterRow, and ModelGroupCard (GPL-3.0).
 */
package com.excent.audioenhancer

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
internal fun SingModelSelectionScreen(
    singState: SingUiState,
    singEnabled: Boolean,
    controller: SingController?,
    deviceProfile: SingDeviceProfile,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    onBack: () -> Unit,
) {
    val colors = LocalSingM3eColors.current
    val scrollState = rememberScrollState()
    val modelManager = controller?.modelManager

    var selectedFamilyFilter by remember { mutableStateOf<String?>(null) }
    var selectedStemFilter by remember { mutableStateOf<String?>(null) } // "vocal" | "instrumental" | null
    var backingOnly by remember { mutableStateOf(false) }

    val availableFamilies by remember(singState.catalog.models) {
        derivedStateOf {
            singState.catalog.models.map { it.familyName }.distinct().filter { it.isNotBlank() }
        }
    }

    val visibleModels by remember(
        singState.catalog.models,
        selectedFamilyFilter,
        selectedStemFilter,
        backingOnly,
    ) {
        derivedStateOf {
            singState.catalog.models.filter { entry ->
                val matchFamily = selectedFamilyFilter == null ||
                    entry.familyName.equals(selectedFamilyFilter, ignoreCase = true)
                val matchStem = selectedStemFilter == null ||
                    entry.targetStemKey.equals(selectedStemFilter, ignoreCase = true)
                val matchBacking = !backingOnly || entry.keepsBackingVocals
                matchFamily && matchStem && matchBacking
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        // Pinned M3E Top App Bar
        SingModelTopBar(
            catalogVersion = singState.catalog.version,
            isChecking = singState.isCheckingCatalog,
            canRefresh = singEnabled && controller != null && !singState.isDownloading && !singState.isCheckingCatalog,
            onBack = onBack,
            onRefresh = {
                if (!singEnabled || controller == null) {
                    toast.show("请先启用人声分离模块")
                } else {
                    controller.checkCatalogUpdatesAsync()
                    toast.show("正在检查模型目录更新...")
                }
            },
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
                    .fillMaxWidth(),
            ) {
                SingText(
                    text = "按需下载并切换分离模型与引擎版本（支持 ONNX / MNN / Native）",
                    color = colors.onSurfaceVariant,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )

                Spacer(Modifier.height(10.dp))

                // Filter Chips Bar
                SingModelFilterRow(
                    availableFamilies = availableFamilies,
                    selectedFamilyFilter = selectedFamilyFilter,
                    onFamilyFilterChange = { selectedFamilyFilter = it },
                    selectedStemFilter = selectedStemFilter,
                    onStemFilterChange = { selectedStemFilter = it },
                    backingOnly = backingOnly,
                    onBackingOnlyChange = { backingOnly = it },
                )

                Spacer(Modifier.height(14.dp))

                if (!singEnabled) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(colors.warning.copy(alpha = if (colors.isDark) 0.16f else 0.12f))
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        SingText(
                            text = "当前仅预览模型目录；返回上一页开启「启用人声分离」后即可下载并切换模型。",
                            color = colors.warning,
                            fontSize = 12.5.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                }

                if (visibleModels.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(colors.surfaceContainer)
                            .padding(horizontal = 20.dp, vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        SingText(
                            text = "没有符合当前筛选条件的模型",
                            color = colors.onSurfaceVariant,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        visibleModels.forEach { entry ->
                            SingModelGroupCard(
                                entry = entry,
                                singState = singState,
                                singEnabled = singEnabled,
                                controller = controller,
                                modelManager = modelManager,
                                deviceProfile = deviceProfile,
                                selectedFamilyFilter = selectedFamilyFilter,
                                selectedStemFilter = selectedStemFilter,
                                backingOnly = backingOnly,
                                toast = toast,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))

                // Hardware Acceleration Info Card (upstream AOSP details style)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(colors.surfaceContainer)
                        .padding(18.dp),
                ) {
                    Row(verticalAlignment = Alignment.Top) {
                        SingInfoIcon(
                            tint = colors.onSurface,
                            size = 20.dp,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            SingText(
                                text = "硬件加速与格式说明",
                                color = colors.onSurface,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(6.dp))
                            val recommendation = when {
                                deviceProfile.supportsHtpFp16 ->
                                    "当前设备支持高通 Hexagon HTP FP16（${deviceProfile.hexagonArch ?: "NPU"}），推荐优先选用 ONNX FP16 版本获得最佳能效。"
                                deviceProfile.supportsQnnHtp ->
                                    "当前设备支持高通 Hexagon HTP INT16（${deviceProfile.hexagonArch ?: "NPU"}），推荐选用 ONNX INT16 QDQ 版本。"
                                else ->
                                    "当前设备未命中高通 NPU 白名单，推荐选用 MNN FP16（GPU 加速）或 Apple Sing Vi-NNet（低延迟 CPU 原生引擎）。"
                            }
                            SingText(
                                text = "$recommendation\n首次下载模型时将同步拉取对应运行库并执行 SHA-256 校验，下载失败或取消绝不影响 Apple Music 正常播放。",
                                color = colors.onSurfaceVariant,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(24.dp + bottomPadding))
            }
        }
    }
}

@Composable
private fun SingModelTopBar(
    catalogVersion: Int,
    isChecking: Boolean,
    canRefresh: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = LocalSingM3eColors.current
    val spinTransition = rememberInfiniteTransition(label = "catalogRefreshSpin")
    val spinAngle by spinTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "spinAngle",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.background)
            .statusBarsPadding()
            .padding(horizontal = 10.dp, vertical = 10.dp),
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
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SingText(
                text = "选择模型",
                color = colors.onSurface,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            SingStatusBadge(text = "目录 v$catalogVersion", highlighted = false)
        }
        Box(
            modifier = Modifier
                .size(40.dp)
                .alpha(if (canRefresh || isChecking) 1f else 0.42f)
                .clip(CircleShape)
                .clickable(enabled = canRefresh, role = Role.Button, onClick = onRefresh),
            contentAlignment = Alignment.Center,
        ) {
            SingRefreshIcon(
                tint = colors.onSurface,
                size = 20.dp,
                modifier = if (isChecking) Modifier.rotate(spinAngle) else Modifier,
            )
        }
    }
}

@Composable
private fun SingModelFilterRow(
    availableFamilies: List<String>,
    selectedFamilyFilter: String?,
    onFamilyFilterChange: (String?) -> Unit,
    selectedStemFilter: String?,
    onStemFilterChange: (String?) -> Unit,
    backingOnly: Boolean,
    onBackingOnlyChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SingM3eFilterChip(
            selected = selectedStemFilter == "vocal",
            label = "人声输出",
            leadingIcon = { SingMicIcon(tint = it, size = 15.dp) },
            onClick = { onStemFilterChange(if (selectedStemFilter == "vocal") null else "vocal") },
        )
        SingM3eFilterChip(
            selected = selectedStemFilter == "instrumental",
            label = "伴奏输出",
            leadingIcon = { SingMusicIcon(tint = it, size = 15.dp) },
            onClick = { onStemFilterChange(if (selectedStemFilter == "instrumental") null else "instrumental") },
        )
        SingM3eFilterChip(
            selected = backingOnly,
            label = "保留和声",
            leadingIcon = { SingPreserveSideIcon(tint = it, size = 15.dp) },
            onClick = { onBackingOnlyChange(!backingOnly) },
        )
        availableFamilies.forEach { family ->
            val selected = selectedFamilyFilter.equals(family, ignoreCase = true)
            SingM3eFilterChip(
                selected = selected,
                label = family,
                leadingIcon = { SingNeuralIcon(tint = it, size = 15.dp) },
                onClick = { onFamilyFilterChange(if (selected) null else family) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SingModelGroupCard(
    entry: SingModelEntry,
    singState: SingUiState,
    singEnabled: Boolean,
    controller: SingController?,
    modelManager: SingModelManager?,
    deviceProfile: SingDeviceProfile,
    selectedFamilyFilter: String?,
    selectedStemFilter: String?,
    backingOnly: Boolean,
    toast: SettingsToastPresenter,
) {
    val colors = LocalSingM3eColors.current
    val availableEngines = remember(entry.versions) {
        entry.versions.map { it.engineKey }.distinct()
    }
    val recommendedVersion = remember(entry, deviceProfile, singState.config.hardwareTarget) {
        SingModelCatalog.selectRecommendedVersion(entry, deviceProfile, singState.config.hardwareTarget)
    }
    val isModelSelected = singState.config.selectedModelId == entry.id
    val selectedVersion = if (isModelSelected && singState.config.selectedVersionFile.isNotBlank()) {
        entry.versions.firstOrNull { it.fileName == singState.config.selectedVersionFile }
    } else {
        null
    }
    val downloadingVersion = singState.downloadProgress?.fileName?.let { activeFile ->
        entry.versions.firstOrNull { it.fileName == activeFile }
    }

    val initialEngine = remember(entry.id, selectedVersion?.fileName, downloadingVersion?.fileName) {
        downloadingVersion?.engineKey
            ?: selectedVersion?.engineKey
            ?: recommendedVersion.engineKey
    }
    var currentEngine by remember(entry.id) { mutableStateOf(initialEngine) }
    var expanded by remember(entry.id) { mutableStateOf(downloadingVersion != null) }

    LaunchedEffect(selectedVersion?.fileName, downloadingVersion?.fileName) {
        downloadingVersion?.let {
            currentEngine = it.engineKey
            expanded = true
        } ?: selectedVersion?.let {
            currentEngine = it.engineKey
        }
    }

    val hasMultipleVersions = entry.versions.size > 1
    val displayedVersions = when {
        !expanded -> listOf(downloadingVersion ?: selectedVersion ?: recommendedVersion)
        availableEngines.size > 1 -> entry.versions.filter { it.engineKey == currentEngine }
        else -> entry.versions
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(colors.surfaceContainer)
            .animateContentSize(animationSpec = singSpatialSpring()),
    ) {
        // Model Group Header
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                SingText(
                    text = entry.name,
                    color = colors.onSurface,
                    fontSize = 16.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (entry.isDefaultModel) {
                    SingStatusBadge(text = "推荐", highlighted = true)
                }
            }

            Spacer(Modifier.height(8.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SingStatusBadge(
                    text = entry.familyName,
                    highlighted = selectedFamilyFilter != null &&
                        entry.familyName.equals(selectedFamilyFilter, ignoreCase = true),
                )
                SingStatusBadge(
                    text = entry.targetStemLabel,
                    highlighted = selectedStemFilter != null &&
                        entry.targetStemKey.equals(selectedStemFilter, ignoreCase = true),
                )
                if (entry.keepsBackingVocals) {
                    SingStatusBadge(text = "保留和声", highlighted = backingOnly)
                }
            }

            if (entry.description.isNotBlank()) {
                SingText(
                    text = entry.description,
                    color = colors.onSurfaceVariant,
                    fontSize = 12.sp,
                    lineHeight = 16.5.sp,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }

        SingM3eDivider(alpha = 0.45f)

        // Multi-engine ONNX / MNN tab row when expanded
        if (expanded && availableEngines.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
            ) {
                availableEngines.forEach { engineKey ->
                    val tabSelected = currentEngine == engineKey
                    val tabColor by animateColorAsState(
                        targetValue = if (tabSelected) colors.primary else colors.onSurfaceVariant,
                        animationSpec = singEffectSpring(),
                        label = "engineTabColor",
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable(role = Role.Tab) { currentEngine = engineKey }
                            .padding(top = 11.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        SingText(
                            text = when (engineKey) {
                                "onnx" -> "ONNX"
                                "mnn" -> "MNN"
                                "native" -> "Native"
                                else -> engineKey.uppercase()
                            },
                            color = tabColor,
                            fontSize = 13.sp,
                            fontWeight = if (tabSelected) FontWeight.SemiBold else FontWeight.Medium,
                        )
                        Spacer(Modifier.height(9.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.55f)
                                .height(2.5.dp)
                                .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
                                .background(if (tabSelected) colors.primary else Color.Transparent),
                        )
                    }
                }
            }
            SingM3eDivider(alpha = 0.45f)
        }

        // Displayed Version Rows
        displayedVersions.forEachIndexed { idx, version ->
            val integrity = modelManager?.checkIntegrity(version) ?: SingModelIntegrity.MISSING
            val isThisSelected = isModelSelected &&
                (singState.config.selectedVersionFile == version.fileName ||
                    (singState.config.selectedVersionFile.isBlank() && version.fileName == recommendedVersion.fileName))
            val isThisDownloading = singState.isDownloading &&
                singState.downloadProgress?.fileName == version.fileName

            SingModelVersionRow(
                entry = entry,
                version = version,
                integrity = integrity,
                isSelected = isThisSelected,
                isRecommended = version.fileName == recommendedVersion.fileName,
                isExpanded = expanded,
                isThisDownloading = isThisDownloading,
                anyDownloading = singState.isDownloading,
                downloadProgress = if (isThisDownloading) singState.downloadProgress else null,
                singEnabled = singEnabled,
                deviceProfile = deviceProfile,
                onSelect = {
                    if (!singEnabled || controller == null) {
                        toast.show("请先启用人声分离模块")
                    } else {
                        val msg = controller.selectModel(entry.id, version.fileName)
                        toast.show(msg)
                    }
                },
                onDownload = {
                    if (!singEnabled || controller == null) {
                        toast.show("请先启用人声分离模块")
                    } else if (singState.isDownloading) {
                        toast.show("已有正在进行的下载任务")
                    } else {
                        controller.downloadModelAsync(entry, version, autoSelect = true)
                    }
                },
                onCancelDownload = {
                    controller?.cancelDownload()
                },
                onDelete = {
                    if (controller != null) {
                        val msg = controller.deleteModel(version)
                        toast.show(msg)
                    }
                },
            )

            if (idx < displayedVersions.lastIndex) {
                SingM3eDivider(
                    modifier = Modifier.padding(horizontal = 18.dp),
                    alpha = 0.35f,
                )
            }
        }

        // Expand / Collapse Footer
        if (hasMultipleVersions) {
            val arrowRotation by animateFloatAsState(
                targetValue = if (expanded) 180f else 0f,
                animationSpec = singSpatialSpring(),
                label = "expandArrow",
            )
            SingM3eDivider(alpha = 0.38f)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SingText(
                    text = if (expanded) "收起版本" else "展开全部 ${entry.versions.size} 个版本",
                    color = colors.primary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(4.dp))
                SingChevronDownIcon(
                    tint = colors.primary,
                    modifier = Modifier.rotate(arrowRotation),
                )
            }
        }
    }
}

@Composable
private fun SingModelVersionRow(
    entry: SingModelEntry,
    version: SingModelVersion,
    integrity: SingModelIntegrity,
    isSelected: Boolean,
    isRecommended: Boolean,
    isExpanded: Boolean,
    isThisDownloading: Boolean,
    anyDownloading: Boolean,
    downloadProgress: SingDownloadProgress?,
    singEnabled: Boolean,
    deviceProfile: SingDeviceProfile,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalSingM3eColors.current
    val isReady = integrity == SingModelIntegrity.READY
    val isEnginePreferred = when {
        version.isVinet -> false
        deviceProfile.supportsQnnHtp -> version.isOnnx
        else -> version.isMnn
    }
    val isPrecisionPreferred = when {
        version.isVinet -> false
        version.isOnnx -> version.precision.equals(deviceProfile.recommendedOnnxPrecision, ignoreCase = true)
        else -> version.precision.equals("fp16", ignoreCase = true)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !isThisDownloading) {
                if (isReady) onSelect() else onDownload()
            }
            .padding(horizontal = 18.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SingM3eRadioButton(
                selected = isSelected && isReady,
                enabled = isReady && !isThisDownloading,
                onClick = { if (isReady) onSelect() else onDownload() },
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                SingText(
                    text = version.shortDisplayTitle,
                    color = if (isReady) colors.onSurface else colors.onSurface.copy(alpha = 0.88f),
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(5.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SingStatusBadge(text = version.engineBadge, highlighted = isEnginePreferred)
                    SingStatusBadge(text = version.precisionBadge, highlighted = isPrecisionPreferred)
                    SingText(
                        text = "· ${version.sizeFormatted}",
                        color = colors.onSurfaceVariant,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                if (isExpanded && isRecommended) {
                    Spacer(Modifier.height(6.dp))
                    SingStatusBadge(text = "设备推荐", highlighted = true)
                }
                if (integrity == SingModelIntegrity.SIZE_MISMATCH || integrity == SingModelIntegrity.CORRUPTED) {
                    Spacer(Modifier.height(6.dp))
                    SingStatusBadge(
                        text = if (integrity == SingModelIntegrity.CORRUPTED) "SHA-256 校验失败" else "文件不完整",
                        warning = true,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            if (isReady) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (isSelected) {
                        SingCheckIcon(tint = colors.primary, size = 20.dp)
                    }
                    if (!anyDownloading) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .clickable(enabled = singEnabled, role = Role.Button, onClick = onDelete),
                            contentAlignment = Alignment.Center,
                        ) {
                            SingTrashIcon(
                                tint = colors.onSurfaceVariant.copy(alpha = if (isSelected) 0.45f else 0.72f),
                                size = 18.dp,
                            )
                        }
                    }
                }
            }
        }

        if (version.description.isNotBlank()) {
            SingText(
                text = version.description,
                color = colors.onSurfaceVariant,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(start = 36.dp, top = 6.dp),
            )
        }

        if (isThisDownloading && downloadProgress != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 36.dp, top = 10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SingText(
                        text = downloadProgress.stage.ifBlank { "正在下载..." },
                        color = colors.primary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    val pct = (downloadProgress.fraction * 100f).roundToInt().coerceIn(0, 100)
                    SingText(
                        text = "$pct%",
                        color = colors.primary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.width(10.dp))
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
                SingM3eWavyProgressBar(progress = downloadProgress.fraction.coerceIn(0f, 1f))
            }
        } else if (!isReady) {
            Spacer(Modifier.height(10.dp))
            Box(Modifier.padding(start = 36.dp)) {
                val btnEnabled = singEnabled && !anyDownloading
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .alpha(if (btnEnabled) 1f else 0.45f)
                        .clip(RoundedCornerShape(18.dp))
                        .background(colors.primary.copy(alpha = if (colors.isDark) 0.18f else 0.13f))
                        .clickable(enabled = btnEnabled, role = Role.Button, onClick = onDownload)
                        .padding(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SingDownloadIcon(tint = colors.primary, size = 16.dp)
                    Spacer(Modifier.width(6.dp))
                    SingText(
                        text = if (integrity == SingModelIntegrity.MISSING) {
                            "下载并启用 (${version.sizeFormatted})"
                        } else {
                            "重新下载修复 (${version.sizeFormatted})"
                        },
                        color = colors.primary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}
