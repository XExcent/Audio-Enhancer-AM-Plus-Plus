package com.excent.audioenhancer

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.excent.audioenhancer.ui.settings.UsbBitPerfectAndAttributionSections
import com.excent.audioenhancer.ui.settings.UsbSignalPathCard
import com.excent.audioenhancer.ui.settings.UsbVolumeMemorySection
import com.excent.audioenhancer.ui.settings.UsbVolumeSliderPreference
import java.util.function.Consumer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val UPSTREAM_NERI_GITHUB_URL = "https://github.com/cwuom/NeriPlayer"

private const val FAST_MENU_SUMMARY =
    "长按音质标识后，滑动或点按即可切换本次播放的音质。"

@Composable
internal fun QualityModulePage(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    nestedScroll: NestedScrollConnection,
    wide: Boolean,
    onSettingsChanged: () -> Unit,
) {
    var saved by remember { mutableStateOf(plugin.currentSettings()) }
    var draft by remember { mutableStateOf(saved) }
    var draftVersion by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf(safeModuleStatus(plugin, Settings.Feature.QUALITY)) }
    var scene by remember { mutableStateOf(Settings.Scene.CELLULAR) }
    var busy by remember { mutableStateOf(false) }
    var savingRoutes by remember { mutableStateOf(false) }
    var dolbySnapshot by remember { mutableStateOf(safeDolbySnapshot(plugin)) }

    DisposableEffect(plugin) {
        var active = true
        runCatching { plugin.refreshDolbyCapability() }.getOrNull()?.let { dolbySnapshot = it }
        val handle = runCatching {
            plugin.observeDolbyCapability(Consumer { next ->
                if (active && next != null) {
                    dolbySnapshot = next
                }
            })
        }.getOrNull()
        onDispose {
            active = false
            runCatching { handle?.close() }
        }
    }

    val scope = rememberCoroutineScope()
    val scenes = remember { Settings.Scene.values().toList() }
    val list = rememberLazyListState()
    val qualityEnabled = saved.checked(Settings.Feature.QUALITY)
    val same = draft.same(scene)
    val route = draft.effective(scene)
    val download = scene == Settings.Scene.DOWNLOAD
    val showAtmos = if (download) dolbySnapshot.isHardwareDolbySupported else dolbySnapshot.isStreamingDolbySupported
    val visibleOrder = remember(route, showAtmos) { route.visibleOrder(showAtmos) }
    val visibleActiveCount = remember(route, showAtmos) { route.active(showAtmos).size }
    val hasChanges = !sameRoutes(draft, saved)
    val controlsEnabled = qualityEnabled && !busy
    val drag = remember(scene, same, showAtmos) { QualityDragState() }
    val currentRoute by rememberUpdatedState(route)
    val currentScene by rememberUpdatedState(scene)
    val currentControlsEnabled by rememberUpdatedState(controlsEnabled)
    val currentShowAtmos by rememberUpdatedState(showAtmos)
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val horizontalPadding = if (wide) 16.dp else 12.dp

    fun editDraft(transform: (Settings) -> Settings) {
        if (!currentControlsEnabled) return
        draft = transform(draft)
        draftVersion++
    }

    LaunchedEffect(qualityEnabled, same, busy, showAtmos) {
        if (!qualityEnabled || same || busy) {
            drag.cancel()
        }
    }

    LaunchedEffect(drag, drag.tier) {
        var previousFrame = 0L
        while (drag.tier != null) {
            val now = withFrameNanos { it }
            val elapsed = if (previousFrame == 0L) 0f else ((now - previousFrame) / 1_000_000_000f).coerceAtMost(0.05f)
            previousFrame = now
            val velocity = drag.scrollSpeed(with(density) { 64.dp.toPx() }, with(density) { 600.dp.toPx() })
            if (velocity != 0f) list.scrollBy(velocity * elapsed)
        }
    }

    val showConfirmBar = qualityEnabled && (hasChanges || savingRoutes)

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            state = list,
            modifier = Modifier.weight(1f)
                .fillMaxWidth()
                .nestedScroll(nestedScroll)
                .onGloballyPositioned { drag.viewport = it.boundsInRoot() },
            userScrollEnabled = drag.tier == null,
            contentPadding = PaddingValues(
                start = horizontalPadding,
                top = 12.dp,
                end = horizontalPadding,
                bottom = 12.dp + if (showConfirmBar) 0.dp else bottomPadding,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("master") {
                ModuleMasterSection(
                    summary = "分别设置蜂窝网络、Wi-Fi 和下载时的音质优先顺序。",
                    checked = qualityEnabled,
                    enabled = !busy && drag.tier == null,
                    status = status,
                    onCheckedChange = { nextEnabled ->
                        if (busy || drag.tier != null) return@ModuleMasterSection
                        drag.cancel()
                        busy = true
                        scope.launch {
                            val outcome = withContext(Dispatchers.IO) {
                                runCatching { plugin.setSwitch(Settings.Feature.QUALITY, nextEnabled) }
                            }
                            val latest = plugin.currentSettings()
                            saved = latest
                            status = safeModuleStatus(plugin, Settings.Feature.QUALITY)
                            if (!latest.checked(Settings.Feature.QUALITY) || nextEnabled) {
                                // Discarding draft on turn-off and restoring saved routes on re-enable.
                                drag.cancel()
                                draft = latest
                                draftVersion++
                            } else {
                                // Turning off failed and module remained enabled: keep user draft intact.
                                draft = latest.withRoutesFrom(draft)
                            }
                            busy = false
                            onSettingsChanged()
                            toast.showOutcome(outcome)
                        }
                    },
                )
            }
            item("scene") {
                SmallTitle(text = "网络与下载")
                Card(Modifier.fillMaxWidth()) {
                    OverlayDropdownPreference(
                        title = "使用场景",
                        items = scenes.map { it.label },
                        selectedIndex = scenes.indexOf(scene),
                        enabled = controlsEnabled && drag.tier == null,
                        onSelectedIndexChange = { index ->
                            if (!controlsEnabled || drag.tier != null) return@OverlayDropdownPreference
                            scenes.getOrNull(index)?.let { scene = it }
                        },
                    )
                    if (scene != Settings.Scene.WIFI) {
                        SwitchPreference(
                            title = "沿用 Wi-Fi 设置",
                            summary = "同步使用 Wi-Fi 的音质选择和排序。",
                            checked = same,
                            enabled = controlsEnabled && drag.tier == null,
                            onCheckedChange = { checked ->
                                if (!controlsEnabled || drag.tier != null) return@SwitchPreference
                                editDraft { it.withSame(currentScene, checked) }
                            },
                        )
                    }
                }
            }
            item("route") {
                SmallTitle(text = "音质优先顺序")
                SettingsNoticeText(
                    text = when {
                        !qualityEnabled -> "开启「音质选择增强」后即可调整。"
                        same -> "如需单独调整，请关闭「沿用 Wi-Fi 设置」。"
                        else -> "从上到下依次尝试已开启的音质。按住左侧的三条横线可拖动排序，关闭的音质将移至末尾。"
                    },
                )
                Card(Modifier.fillMaxWidth()) {
                    visibleOrder.forEachIndexed { index, tier ->
                        key(tier) {
                            val active = index < visibleActiveCount
                            val rowEditable = controlsEnabled && !same
                            val draggable = active && rowEditable
                            val currentDraggable by rememberUpdatedState(draggable)
                            val currentRowEditable by rememberUpdatedState(rowEditable)
                            val currentIndex by rememberUpdatedState(index)
                            var handleTop by remember { mutableFloatStateOf(0f) }
                            val handleColor = if (draggable) {
                                MiuixTheme.colorScheme.onSurfaceVariantSummary
                            } else {
                                MiuixTheme.colorScheme.disabledOnSecondaryVariant
                            }
                            // The outer slot never moves: measurement remains stable while rows preview the drop.
                            Box(
                                Modifier.fillMaxWidth()
                                    .onGloballyPositioned {
                                        val origin = it.positionInRoot()
                                        drag.bounds[tier] = Rect(
                                            origin.x,
                                            origin.y,
                                            origin.x + it.size.width,
                                            origin.y + it.size.height,
                                        )
                                    }
                                    .zIndex(if (drag.tier == tier) 1f else 0f),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth()
                                        .graphicsLayer { translationY = drag.translation(tier) }
                                        .alpha(if (same || !active) 0.4f else 1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        Modifier.padding(start = 4.dp)
                                            .size(48.dp)
                                            .onGloballyPositioned { handleTop = it.positionInRoot().y }
                                            .semantics {
                                                contentDescription = "拖动排序：" + tier.label
                                                if (!draggable) disabled()
                                                if (draggable) customActions = buildList {
                                                    if (index > 0) {
                                                        add(CustomAccessibilityAction("上移") {
                                                            if (!currentDraggable) return@CustomAccessibilityAction false
                                                            editDraft {
                                                                it.withRoute(
                                                                    currentScene,
                                                                    currentRoute.moveActiveTier(tier, currentIndex - 1, currentShowAtmos),
                                                                )
                                                            }
                                                            true
                                                        })
                                                    }
                                                    if (index + 1 < visibleActiveCount) {
                                                        add(CustomAccessibilityAction("下移") {
                                                            if (!currentDraggable) return@CustomAccessibilityAction false
                                                            editDraft {
                                                                it.withRoute(
                                                                    currentScene,
                                                                    currentRoute.moveActiveTier(tier, currentIndex + 1, currentShowAtmos),
                                                                )
                                                            }
                                                            true
                                                        })
                                                    }
                                                }
                                            }
                                            .pointerInput(drag, tier, draggable) {
                                                if (draggable) {
                                                    detectDragGesturesAfterLongPress(
                                                        onDragStart = { offset ->
                                                            if (!currentDraggable) return@detectDragGesturesAfterLongPress
                                                            drag.start(tier, handleTop + offset.y, currentRoute, currentShowAtmos)
                                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        },
                                                        onDrag = { change, amount ->
                                                            if (!currentDraggable) {
                                                                drag.cancel()
                                                                return@detectDragGesturesAfterLongPress
                                                            }
                                                            change.consume()
                                                            drag.drag(amount.y)
                                                        },
                                                        onDragEnd = {
                                                            if (currentDraggable) {
                                                                editDraft {
                                                                    it.withRoute(currentScene, drag.drop(currentRoute, currentShowAtmos))
                                                                }
                                                            } else {
                                                                drag.cancel()
                                                            }
                                                        },
                                                        onDragCancel = { drag.cancel() },
                                                    )
                                                }
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Canvas(Modifier.size(20.dp)) {
                                            for (line in 0..2) {
                                                val y = size.height * (0.25f + 0.25f * line)
                                                drawLine(
                                                    handleColor,
                                                    Offset(0f, y),
                                                    Offset(size.width, y),
                                                    strokeWidth = 2.dp.toPx(),
                                                    cap = StrokeCap.Round,
                                                )
                                            }
                                        }
                                    }
                                    Box(Modifier.weight(1f)) {
                                        SwitchPreference(
                                            title = tier.label,
                                            summary = if (!download && tier == Mode.ATMOS && dolbySnapshot.isSoftwareDolbySupported) {
                                                "Dolby Atmos · SpatialEnhancer"
                                            } else if (!active) "已关闭" else when (tier) {
                                                Mode.HI_RES -> "ALAC · 高于 48 kHz"
                                                Mode.LOSSLESS -> "ALAC · 最高 48 kHz"
                                                Mode.ATMOS -> "Dolby Atmos"
                                                Mode.HIGH -> "AAC · 至少 256 kb/s"
                                                else -> "AAC · 低于 256 kb/s"
                                            },
                                            checked = active,
                                            enabled = rowEditable && drag.tier == null,
                                            onCheckedChange = { enabled ->
                                                if (!currentRowEditable || drag.tier != null) return@SwitchPreference
                                                editDraft {
                                                    it.withRoute(currentScene, currentRoute.toggle(tier, enabled))
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (!showAtmos) {
                item("dolby-capability-notice") {
                    SettingsNoticeText(
                        text = if (download) {
                            "离线下载仅支持设备原生杜比全景声。SpatialEnhancer 仅用于联网播放。"
                        } else if (dolbySnapshot.isUsbSpatialBlocked) {
                            "当前 USB 独占策略使用立体声。可在 SpatialEnhancer 开启「允许 USB 独占输出空间音频」。"
                        } else if (dolbySnapshot.isUnknown) {
                            "暂时无法确认是否支持杜比全景声。已隐藏该选项，原设置保留。"
                        } else {
                            "当前设备或输出方式不支持杜比全景声。已隐藏该选项，原设置保留。"
                        },
                    )
                }
            }
            item("save-help") {
                SettingsNoticeText(
                    text = "点按「保存」应用所有场景的更改。离开页面或关闭此功能会放弃未保存的更改。\n新设置在下次选择音轨或开始新下载时生效。若未开启任何音质或没有匹配的音轨，播放将停止，下载可能失败。",
                )
            }
        }
        if (showConfirmBar) {
            Button(
                modifier = Modifier.fillMaxWidth()
                    .padding(
                        start = 24.dp,
                        top = 12.dp,
                        end = 24.dp,
                        bottom = 16.dp + bottomPadding,
                    ),
                enabled = qualityEnabled && hasChanges && !busy && drag.tier == null,
                onClick = {
                    if (!qualityEnabled || !hasChanges || busy || drag.tier != null) return@Button
                    val snapshot = draft
                    val versionAtStart = draftVersion
                    busy = true
                    savingRoutes = true
                    scope.launch {
                        val outcome = withContext(Dispatchers.IO) {
                            runCatching { plugin.saveRoutes(snapshot) }
                        }
                        val latest = plugin.currentSettings()
                        saved = latest
                        status = safeModuleStatus(plugin, Settings.Feature.QUALITY)
                        draft = if (draftVersion == versionAtStart && sameRoutes(latest, snapshot)) {
                            latest
                        } else {
                            // Preserve local draft if save failed or a concurrent edit occurred.
                            latest.withRoutesFrom(draft)
                        }
                        savingRoutes = false
                        busy = false
                        onSettingsChanged()
                        toast.showOutcome(outcome)
                    }
                },
            ) {
                Text(if (savingRoutes) "正在保存…" else "保存")
            }
        }
    }
}

@Composable
internal fun UsbModulePage(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    nestedScroll: NestedScrollConnection,
    wide: Boolean,
    onSettingsChanged: () -> Unit,
) {
    val context = LocalContext.current
    val runner = rememberSwitchRunner(plugin, Settings.Feature.USB, toast, onSettingsChanged)
    var usbStatus by remember { mutableStateOf(safeUsbStatus(plugin)) }
    var exclusiveStatus by remember { mutableStateOf(safeUsbExclusiveStatus(plugin)) }
    var exclusiveConfig by remember { mutableStateOf(safeUsbExclusiveConfig(plugin)) }
    var rememberedDacCount by remember { mutableIntStateOf(safeRememberedDacCount(plugin)) }
    var seUsbSpatial by remember { mutableStateOf(safeDolbySnapshot(plugin).usbSpatialEnabled) }
    DisposableEffect(plugin) {
        val handle = plugin.observeDolbyCapability { next -> seUsbSpatial = next.usbSpatialEnabled }
        onDispose { handle.close() }
    }

    val usbEnabled = runner.saved.checked(Settings.Feature.USB)
    val exclusiveChecked = runner.saved.checked(Settings.Feature.USB_EXCLUSIVE)
    val bitPerfectChecked = runner.saved.checked(Settings.Feature.BIT_PERFECT)
    val bitPerfectEnabled = usbEnabled && !runner.busy && (
        (!exclusiveChecked && usbStatus.supported) || bitPerfectChecked
    )

    fun saveExclusiveConfig(updated: UsbExclusiveConfig) {
        val msg = runCatching { plugin.updateUsbExclusiveConfig(updated) }.getOrDefault("更新设置失败")
        exclusiveConfig = safeUsbExclusiveConfig(plugin)
        rememberedDacCount = safeRememberedDacCount(plugin)
        toast.show(msg)
    }

    DisposableEffect(plugin, usbEnabled) {
        var active = true
        val bitPerfectHandle = runCatching {
            plugin.observeUsbStatus(Consumer { next ->
                if (active && next != null) usbStatus = next
            })
        }.getOrNull()
        val exclusiveHandle = runCatching {
            plugin.observeUsbExclusiveStatus(Consumer { next ->
                if (active && next != null) {
                    exclusiveStatus = next
                    rememberedDacCount = safeRememberedDacCount(plugin)
                }
            })
        }.getOrNull()
        onDispose {
            active = false
            runCatching { bitPerfectHandle?.close() }
            runCatching { exclusiveHandle?.close() }
        }
    }

    ModulePageContainer(nestedScroll = nestedScroll, bottomPadding = bottomPadding, wide = wide) {
        ModuleMasterSection(
            summary = "管理 USB 独占直出与实验性系统逐比特输出。",
            checked = usbEnabled,
            enabled = !runner.busy,
            status = runner.status,
            onCheckedChange = { runner.toggle(Settings.Feature.USB, it) },
        )

        SmallTitle(text = "USB 独占输出")
        Card(Modifier.fillMaxWidth()) {
            val exclusiveLine = exclusiveStatus.message.orEmpty().ifBlank {
                if (usbEnabled) "正在检测 USB 音频设备" else "启用音频输出后可配置"
            }
            val sp = exclusiveStatus.signalPath
            SwitchPreference(
                title = "USB 独占直出（UAC 1.0 / 2.0）",
                summary = "通过用户态 USB 传输直接驱动外接 DAC，绕过 Android 系统重采样（SRC）。兼容 Root 与免 Root 嵌入模式；开启后优先于系统逐比特输出生效。",
                checked = exclusiveChecked,
                enabled = usbEnabled && !runner.busy,
                onCheckedChange = { next ->
                    if (!usbEnabled || runner.busy) return@SwitchPreference
                    runner.toggle(Settings.Feature.USB_EXCLUSIVE, next)
                },
            )
            UsbSignalPathCard(
                badgeText = sp?.headerBadge() ?: if (usbEnabled) "正在检测" else "未启用",
                deviceLine = sp?.deviceLine() ?: "未确认",
                inputPcmLine = sp?.inputPcmLine() ?: "未确认",
                dacNegotiationLine = sp?.dacNegotiationLine() ?: "未确认",
                processingLine = sp?.processingLine() ?: "未确认",
                volumePathLine = sp?.volumePathLine() ?: "未确认",
                transportLine = sp?.transportLine() ?: "未确认",
                detailNote = sp?.detailNote() ?: exclusiveLine,
                liveTransfer = sp?.liveTransfer() == true,
            )
            ArrowPreference(
                title = "USB DAC 授权与设备重检",
                summary = if (!usbEnabled) "开启音频输出后可检测设备并申请 USB 访问权限" else "手动扫描外接 DAC 并申请 USB 访问权限",
                enabled = usbEnabled && !runner.busy,
                onClick = {
                    val prompted = runCatching { plugin.requestUsbPermission() }.getOrDefault(false)
                    toast.show(
                        if (prompted) "已发起 USB 访问权限请求或设备扫描"
                        else "当前设备已授权或未检测到待授权的 USB 音频设备",
                    )
                },
            )
            val vol = exclusiveStatus.volume
            UsbVolumeSliderPreference(
                value = vol?.value,
                max = vol?.max ?: 100,
                following = vol?.following == true,
                verified = vol?.verified == true,
                muted = vol?.muted == true,
                target = vol?.target.orEmpty(),
                token = vol?.token,
                rememberDacVolume = exclusiveConfig.rememberDacVolume,
                enabled = exclusiveStatus.active && !runner.busy,
                onValueChange = { idx -> if (vol != null) plugin.setUsbExclusiveVolume(vol, idx) },
            )
            UsbVolumeMemorySection(
                rememberDacVolume = exclusiveConfig.rememberDacVolume,
                capRememberedDacVolume = exclusiveConfig.capRememberedDacVolume,
                rememberedCount = rememberedDacCount,
                controlsEnabled = usbEnabled && exclusiveChecked && !runner.busy,
                clearEnabled = !runner.busy,
                onRememberChanged = { next ->
                    if (usbEnabled && exclusiveChecked && !runner.busy) saveExclusiveConfig(exclusiveConfig.withRememberDacVolume(next))
                },
                onCapChanged = { next ->
                    if (usbEnabled && exclusiveChecked && !runner.busy) saveExclusiveConfig(exclusiveConfig.withCapRememberedDacVolume(next))
                },
                onClearClicked = {
                    if (runner.busy) return@UsbVolumeMemorySection
                    val msg = runCatching { plugin.clearRememberedDacVolumes() }.getOrDefault("清除失败，请重试")
                    rememberedDacCount = safeRememberedDacCount(plugin)
                    toast.show(msg)
                },
            )
            SwitchPreference(
                title = "DAC 硬件音量直控",
                summary = "优先使用 DAC 硬件衰减。关闭或无法验证时使用软件音量，软件衰减时不再是逐比特输出。",
                checked = exclusiveConfig.hardwareVolume,
                enabled = usbEnabled && exclusiveChecked && !runner.busy,
                onCheckedChange = { next ->
                    if (usbEnabled && exclusiveChecked && !runner.busy) saveExclusiveConfig(exclusiveConfig.withHardwareVolume(next))
                },
            )
            val fallback = exclusiveConfig.spatialAudioPolicy == UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK
            SwitchPreference(
                title = "空间音频回退策略",
                checked = fallback,
                enabled = usbEnabled && exclusiveChecked && !runner.busy,
                summary = (if (fallback) "放行回 Android 系统音频" else "禁止空间音频（保持立体声 USB 独占）") +
                    "\n" + if (seUsbSpatial) {
                        "当前已由 SpatialEnhancer 开启「允许 USB 独占输出空间音频」，空间音频将由 SE 软解为 48 kHz PCM 并走 USB 独占直出。此回退策略仅在关闭 SE 该开关时生效。"
                    } else {
                        "关闭时使用立体声 USB 独占。开启后，原生支持杜比的设备播放空间音频时交由 Android 系统输出，其他设备仍使用立体声 USB 独占。"
                    },
                onCheckedChange = { allow ->
                    if (!usbEnabled || !exclusiveChecked || runner.busy) return@SwitchPreference
                    val policy = if (allow) UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK
                        else UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL
                    saveExclusiveConfig(exclusiveConfig.withSpatialAudioPolicy(policy))
                },
            )
        }

        UsbBitPerfectAndAttributionSections(
            usbEnabled = usbEnabled,
            exclusiveChecked = exclusiveChecked,
            bitPerfectChecked = bitPerfectChecked,
            bitPerfectSupported = usbStatus.supported,
            bitPerfectEnabled = bitPerfectEnabled,
            statusMessage = usbStatus.message.orEmpty(),
            upstreamUrl = UPSTREAM_NERI_GITHUB_URL,
            onBitPerfectChanged = { next ->
                if (!usbEnabled || runner.busy) return@UsbBitPerfectAndAttributionSections
                if (next && (exclusiveChecked || !usbStatus.supported)) return@UsbBitPerfectAndAttributionSections
                runner.toggle(Settings.Feature.BIT_PERFECT, next)
            },
            onOpenUpstreamUrl = {
                val opened = runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(UPSTREAM_NERI_GITHUB_URL))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.isSuccess
                if (!opened) toast.show("无法打开链接：$UPSTREAM_NERI_GITHUB_URL")
            },
        )
    }
}

@Composable
internal fun MenuModulePage(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    nestedScroll: NestedScrollConnection,
    wide: Boolean,
    onSettingsChanged: () -> Unit,
) {
    val runner = rememberSwitchRunner(plugin, Settings.Feature.MENU, toast, onSettingsChanged)
    val menuEnabled = runner.saved.checked(Settings.Feature.MENU)

    ModulePageContainer(nestedScroll = nestedScroll, bottomPadding = bottomPadding, wide = wide) {
        ModuleMasterSection(
            summary = "自定义播放器中的音质标识和菜单打开方式。",
            checked = menuEnabled,
            enabled = !runner.busy,
            status = runner.status,
            onCheckedChange = { runner.toggle(Settings.Feature.MENU, it) },
        )
        SmallTitle(text = "音质标识")
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "扩展音质标识",
                summary = "在播放器中显示当前音轨的更多音频规格。",
                checked = runner.saved.checked(Settings.Feature.EXTENDED_BADGE),
                enabled = menuEnabled && !runner.busy,
                onCheckedChange = {
                    if (!menuEnabled || runner.busy) return@SwitchPreference
                    runner.toggle(Settings.Feature.EXTENDED_BADGE, it)
                },
            )
        }
        SmallTitle(text = "打开菜单的方式")
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "点按打开完整菜单",
                summary = "点按音质标识，查看可用音轨和音频规格。",
                checked = runner.saved.checked(Settings.Feature.QUICK_MENU),
                enabled = menuEnabled && !runner.busy,
                onCheckedChange = {
                    if (!menuEnabled || runner.busy) return@SwitchPreference
                    runner.toggle(Settings.Feature.QUICK_MENU, it)
                },
            )
        }
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "长按快速切换",
                summary = FAST_MENU_SUMMARY,
                checked = runner.saved.checked(Settings.Feature.FAST_MENU),
                enabled = menuEnabled && !runner.busy,
                onCheckedChange = {
                    if (!menuEnabled || runner.busy) return@SwitchPreference
                    runner.toggle(Settings.Feature.FAST_MENU, it)
                },
            )
        }
        SmallTitle(text = "菜单样式")
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "液态玻璃菜单",
                summary = "优先沿用 Kifranei 的菜单样式，其次使用 AM++ 液态玻璃。不支持时使用默认样式。",
                checked = runner.saved.checked(Settings.Feature.LIQUID_GLASS_MENU),
                enabled = menuEnabled && !runner.busy,
                onCheckedChange = {
                    if (!menuEnabled || runner.busy) return@SwitchPreference
                    runner.toggle(Settings.Feature.LIQUID_GLASS_MENU, it)
                },
            )
        }
    }
}

@Composable
internal fun OtherSettingsPage(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    nestedScroll: NestedScrollConnection,
    wide: Boolean,
    onSettingsChanged: () -> Unit,
) {
    val track = rememberSwitchRunner(plugin, Settings.Feature.TOAST, toast, onSettingsChanged)
    val lyrics = rememberSwitchRunner(plugin, Settings.Feature.KEEP_LYRICS_CONTROLS, toast, onSettingsChanged)

    ModulePageContainer(nestedScroll = nestedScroll, bottomPadding = bottomPadding, wide = wide) {
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "音轨提示",
                summary = "切换歌曲或音轨时，短暂显示当前音质和音频规格。",
                checked = track.saved.checked(Settings.Feature.TOAST),
                enabled = !track.busy,
                onCheckedChange = { track.toggle(Settings.Feature.TOAST, it) },
            )
            SwitchPreference(
                title = "操作时保持播放控件显示",
                summary = "在歌词页打开翻译菜单或调节人声时，播放控件不会自动隐藏。关闭菜单或松开滑块后重新计时。",
                checked = lyrics.saved.checked(Settings.Feature.KEEP_LYRICS_CONTROLS),
                enabled = !lyrics.busy,
                onCheckedChange = { lyrics.toggle(Settings.Feature.KEEP_LYRICS_CONTROLS, it) },
            )
        }
        if (track.status.isNotBlank()) SettingsNoticeText(text = "音轨提示 · ${track.status}", isError = true)
        if (lyrics.status.isNotBlank()) SettingsNoticeText(text = "歌词页播放控件 · ${lyrics.status}", isError = true)
    }
}

@Stable
private class ModuleSwitchRunner(
    private val plugin: QualityPlugin,
    private val mainFeature: Settings.Feature,
    private val toast: SettingsToastPresenter,
    private val scope: CoroutineScope,
    private val onSettingsChanged: () -> Unit,
) {
    var saved by mutableStateOf(plugin.currentSettings())
    var status by mutableStateOf(safeModuleStatus(plugin, mainFeature))
    var busy by mutableStateOf(false)

    fun toggle(feature: Settings.Feature, nextValue: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { plugin.setSwitch(feature, nextValue) }
            }
            saved = plugin.currentSettings()
            status = safeModuleStatus(plugin, mainFeature)
            busy = false
            onSettingsChanged()
            toast.showOutcome(outcome)
        }
    }
}

@Composable
private fun rememberSwitchRunner(
    plugin: QualityPlugin,
    mainFeature: Settings.Feature,
    toast: SettingsToastPresenter,
    onSettingsChanged: () -> Unit,
): ModuleSwitchRunner {
    val scope = rememberCoroutineScope()
    return remember(plugin, mainFeature, toast, scope, onSettingsChanged) {
        ModuleSwitchRunner(plugin, mainFeature, toast, scope, onSettingsChanged)
    }
}

@Composable
private fun ModulePageContainer(
    nestedScroll: NestedScrollConnection,
    bottomPadding: Dp,
    wide: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    val horizontalPadding = if (wide) 16.dp else 12.dp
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
        content = content,
    )
}

@Composable
private fun ModuleMasterSection(
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    status: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        SwitchPreference(
            title = "启用",
            summary = summary,
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
    if (status.isNotBlank()) {
        SettingsNoticeText(text = status, isError = true)
    }
}

@Composable
internal fun SettingsNoticeText(
    text: String,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
) {
    Text(
        text = text,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        style = MiuixTheme.textStyles.body2,
        color = if (isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}

internal fun sameRoutes(first: Settings, second: Settings): Boolean {
    if (first.cellularSame != second.cellularSame || first.downloadSame != second.downloadSame) {
        return false
    }
    for (scene in Settings.Scene.values()) {
        val left = first.stored(scene)
        val right = second.stored(scene)
        if (left.enabledCount != right.enabledCount || left.order != right.order) {
            return false
        }
    }
    return true
}

internal fun safeModuleStatus(plugin: QualityPlugin, feature: Settings.Feature): String =
    runCatching { plugin.moduleStatus(feature).orEmpty().trim() }.getOrDefault("")

private fun safeUsbStatus(plugin: QualityPlugin): UsbOutput.Status =
    runCatching { plugin.usbStatus() }.getOrElse { UsbOutput.Status(false, "正在检测 USB 音频设备") }

private fun safeUsbExclusiveStatus(plugin: QualityPlugin): UsbOutput.Status =
    runCatching { plugin.usbExclusiveStatus() }.getOrElse { UsbOutput.Status(false, "正在检测 USB DAC") }

private fun safeUsbExclusiveConfig(plugin: QualityPlugin): UsbExclusiveConfig =
    runCatching { plugin.usbExclusiveConfig() }.getOrElse { UsbExclusiveConfig.defaults() }

private fun safeRememberedDacCount(plugin: QualityPlugin): Int =
    runCatching { plugin.rememberedDacVolumeCount() }.getOrDefault(0)

private fun safeDolbySnapshot(plugin: QualityPlugin): DolbyCapabilityManager.Snapshot =
    runCatching { plugin.dolbyCapabilitySnapshot() }.getOrElse {
        DolbyCapabilityManager.Snapshot(
            DolbyCapabilityManager.Status.UNKNOWN,
            "ui",
            "unavailable",
            0L,
            0L,
        )
    }
