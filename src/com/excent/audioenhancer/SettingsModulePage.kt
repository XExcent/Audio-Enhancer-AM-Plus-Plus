package com.excent.audioenhancer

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
import java.util.function.Consumer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val FAST_MENU_SUMMARY =
    "长按播放器中的音质标识，快速打开音质选择菜单。支持滑动选择或点击选择，无需进入完整音质菜单。"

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
    val softwareAtmos = scene != Settings.Scene.DOWNLOAD && plugin.atmosController()?.state?.config?.takeover == true
    val showAtmos = dolbySnapshot.isNativeDolbySupported || softwareAtmos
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
                    summary = "按网络与下载场景自定义音质回退顺序与档位",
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
                        title = "选择网络制式 / 下载",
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
                            title = "与 Wi-Fi 流播放相同",
                            summary = "使用 Wi-Fi 的音质顺序与开关",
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
                SmallTitle(text = "音质回退路线")
                SettingsNoticeText(
                    text = when {
                        !qualityEnabled -> "启用音质选择增强后可编辑各场景音质顺序与开关。"
                        same -> "当前采用 Wi-Fi 排序。关闭上方开关后可单独调整。"
                        else -> "从上到下依次尝试。长按左侧三横手柄拖动排序；关闭的音质移至末尾。"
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
                                            summary = if (!active) "已关闭" else when (tier) {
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
            if (softwareAtmos && !dolbySnapshot.isNativeDolbySupported) {
                item("software-atmos-notice") {
                    SettingsNoticeText(text = "空间音频由 OpenJOC 渲染。将它排在已启用的立体声音质之前可优先使用，关闭后此网络不接管。请保留一种立体声音质用于回退。")
                }
            }
            if (!showAtmos) {
                item("dolby-capability-notice") {
                    SettingsNoticeText(
                        text = if (dolbySnapshot.isUnknown) {
                            "当前无法可靠确认原生 Dolby Atmos 能力，已隐藏空间音频选项并保留 Apple Music 原生行为（不删除已保存的配置）。"
                        } else {
                            "当前设备或音频路径不支持原生 Dolby Atmos，已隐藏空间音频选项（不删除已保存的配置）。"
                        },
                    )
                }
            }
            item("save-help") {
                SettingsNoticeText(
                    text = "路线修改仅暂存在本页，点击确定后保存全部场景。关闭本模块或离开页面将丢弃未保存的修改。流播放在后续选轨时应用，下载在新任务选轨时应用。全部关闭或没有匹配音轨时，播放会停止，下载会失败。",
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
                Text(if (savingRoutes) "正在保存" else "确定")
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
    val runner = rememberSwitchRunner(plugin, Settings.Feature.USB, toast, onSettingsChanged)
    var usbStatus by remember { mutableStateOf(safeUsbStatus(plugin)) }

    val usbEnabled = runner.saved.checked(Settings.Feature.USB)
    val bitPerfectChecked = runner.saved.checked(Settings.Feature.BIT_PERFECT)
    val bitPerfectEnabled = usbEnabled && !runner.busy && (usbStatus.supported || bitPerfectChecked)

    DisposableEffect(plugin, usbEnabled) {
        var active = true
        val handle = runCatching {
            plugin.observeUsbStatus(Consumer { next ->
                if (active && next != null) {
                    usbStatus = next
                }
            })
        }.getOrNull()
        onDispose {
            active = false
            runCatching { handle?.close() }
        }
    }

    ModulePageContainer(nestedScroll = nestedScroll, bottomPadding = bottomPadding, wide = wide) {
        ModuleMasterSection(
            summary = "管理外接 USB 音频设备检测与逐比特输出选项",
            checked = usbEnabled,
            enabled = !runner.busy,
            status = runner.status,
            onCheckedChange = { runner.toggle(Settings.Feature.USB, it) },
        )
        SmallTitle(text = "USB 音频输出（实验性）")
        Card(Modifier.fillMaxWidth()) {
            val statusLine = usbStatus.message.orEmpty().ifBlank {
                if (usbEnabled) "正在检测 USB 音频设备" else "启用 USB 音频输出后可配置"
            }
            val summaryText = if (usbEnabled && bitPerfectChecked && !usbStatus.supported) {
                "$statusLine\n当前设备或系统不支持，可手动关闭此开关。"
            } else {
                statusLine
            }
            SwitchPreference(
                title = "Bit-perfect 逐比特输出",
                summary = "在 Android 14 及以上，会在音轨创建前请求与播放格式匹配的逐比特混音器，并将高解析 Float PCM 无损对齐为 USB DAC 原生支持的 24/32-bit 整数格式。系统、驱动或设备可能影响输出，部分组合会出现无声或音量异常。\n$summaryText",
                checked = bitPerfectChecked,
                enabled = bitPerfectEnabled,
                onCheckedChange = { next ->
                    if (!usbEnabled || runner.busy) return@SwitchPreference
                    if (next && !usbStatus.supported) return@SwitchPreference
                    runner.toggle(Settings.Feature.BIT_PERFECT, next)
                },
            )
        }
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
            summary = "管理播放器音质标识与快捷音质菜单入口",
            checked = menuEnabled,
            enabled = !runner.busy,
            status = runner.status,
            onCheckedChange = { runner.toggle(Settings.Feature.MENU, it) },
        )
        SmallTitle(text = "音质标识")
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "扩展音质标识",
                summary = "在播放器中扩展显示当前音轨的音质标识信息",
                checked = runner.saved.checked(Settings.Feature.EXTENDED_BADGE),
                enabled = menuEnabled && !runner.busy,
                onCheckedChange = {
                    if (!menuEnabled || runner.busy) return@SwitchPreference
                    runner.toggle(Settings.Feature.EXTENDED_BADGE, it)
                },
            )
        }
        SmallTitle(text = "快捷音质选择")
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "快捷音质选择",
                summary = "点击播放器中的音质标识时打开快捷音质选择菜单",
                checked = runner.saved.checked(Settings.Feature.QUICK_MENU),
                enabled = menuEnabled && !runner.busy,
                onCheckedChange = {
                    if (!menuEnabled || runner.busy) return@SwitchPreference
                    runner.toggle(Settings.Feature.QUICK_MENU, it)
                },
            )
        }
        SmallTitle(text = "更快的音质选择")
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "更快的音质选择",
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
                summary = "开启后优先复用 Kifranei 媒体插件的弹窗玻璃与按钮样式，未启用时跟随 AM++ 液态玻璃（支持常规与清透样式），不可用时回退至 Miuix 或原生样式",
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
internal fun ToastModulePage(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    nestedScroll: NestedScrollConnection,
    wide: Boolean,
    onSettingsChanged: () -> Unit,
) {
    val runner = rememberSwitchRunner(plugin, Settings.Feature.TOAST, toast, onSettingsChanged)
    val toastEnabled = runner.saved.checked(Settings.Feature.TOAST)

    ModulePageContainer(nestedScroll = nestedScroll, bottomPadding = bottomPadding, wide = wide) {
        ModuleMasterSection(
            summary = "切歌或音轨切换时显示当前音质与音频规格提示",
            checked = toastEnabled,
            enabled = !runner.busy,
            status = runner.status,
            onCheckedChange = { runner.toggle(Settings.Feature.TOAST, it) },
        )
        SettingsNoticeText(
            text = "仅控制播放音轨提示开关，不影响音质选择增强、USB 音频输出或音质选择菜单。",
        )
    }
}

@Stable
internal class ModuleSwitchRunner(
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
internal fun rememberSwitchRunner(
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
internal fun ModulePageContainer(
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
internal fun ModuleMasterSection(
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
