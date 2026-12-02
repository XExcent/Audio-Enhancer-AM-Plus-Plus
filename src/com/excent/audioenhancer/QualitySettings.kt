package com.excent.audioenhancer

import android.content.Context
import android.view.View
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.zIndex
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.amenhancer.plugin.api.PluginSettingsSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.*

internal class QualitySettings(context: Context, plugin: QualityPlugin) : PluginSettingsSession {
    private val root = SettingsHostView(context, bleedDp = 0)
    init {
        bridge("updateSupportsScroll", Boolean::class.javaPrimitiveType!!, true)
        root.content { QualityPage(context, plugin) }
    }
    override fun getView(): View = root
    override fun close() = root.close()
}

private fun bridge(name: String, type: Class<*>, value: Any) {
    runCatching {
        Class.forName("dev.amenhancer.module.ui.PluginSettingsScrollBridge")
            .getMethod(name, type).invoke(null, value)
    }
}

@Composable
private fun QualityPage(context: Context, plugin: QualityPlugin) {
    var draft by remember { mutableStateOf(plugin.currentSettings()) }
    var scene by remember { mutableStateOf(Settings.Scene.CELLULAR) }
    var usb by remember { mutableStateOf(plugin.usbStatus()) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val scenes = remember { Settings.Scene.values().toList() }
    val list = rememberLazyListState()
    val same = draft.same(scene)
    val route = draft.effective(scene)
    val drag = remember(scene, same) { QualityDragState() }
    val currentRoute by rememberUpdatedState(route)
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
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
    LaunchedEffect(plugin) {
        while (true) {
            usb = plugin.usbStatus()
            delay(500)
        }
    }
    LaunchedEffect(list) {
        snapshotFlow {
            if (list.firstVisibleItemIndex > 0) 1f
            else (list.firstVisibleItemScrollOffset / 220f).coerceIn(0f, 1f)
        }.collect { bridge("report", Float::class.javaPrimitiveType!!, it) }
    }
    MiuixTheme(colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MiuixTheme.colorScheme.surface,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                LazyColumn(
                    state = list,
                    modifier = Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { drag.viewport = it.boundsInRoot() },
                    userScrollEnabled = drag.tier == null,
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item("scene") {
                        SmallTitle(text = "网络与下载")
                        Card(Modifier.fillMaxWidth()) {
                            OverlayDropdownPreference(
                                title = "选择网络制式 / 下载",
                                items = scenes.map { it.label },
                                selectedIndex = scenes.indexOf(scene),
                                enabled = !saving && drag.tier == null,
                                onSelectedIndexChange = { index -> scenes.getOrNull(index)?.let { scene = it } },
                            )
                            if (scene != Settings.Scene.WIFI) {
                                SwitchPreference(
                                    title = "与 Wi-Fi 流播放相同",
                                    summary = "使用 Wi-Fi 的音质顺序与开关",
                                    checked = same,
                                    enabled = !saving && drag.tier == null,
                                    onCheckedChange = { draft = draft.withSame(scene, it) },
                                )
                            }
                        }
                    }
                    item("route") {
                        SmallTitle(text = "音质回退路线")
                        Text(
                            text = if (same) "当前采用 Wi-Fi 排序。关闭上方开关后可单独调整。"
                                else "从上到下依次尝试。长按左侧三横手柄拖动排序；关闭的音质移至末尾。",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Card(Modifier.fillMaxWidth()) {
                            route.order.forEachIndexed { index, tier ->
                                key(tier) {
                                    val active = index < route.enabledCount
                                    val draggable = active && !same && !saving
                                    var handleTop by remember { mutableFloatStateOf(0f) }
                                    val handleColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                    // The outer slot never moves: measurement remains stable while rows preview the drop.
                                    Box(Modifier.fillMaxWidth()
                                        .onGloballyPositioned {
                                            val origin = it.positionInRoot()
                                            drag.bounds[tier] = Rect(origin.x, origin.y,
                                                origin.x + it.size.width, origin.y + it.size.height)
                                        }
                                        .zIndex(if (drag.tier == tier) 1f else 0f)) {
                                        Row(Modifier.fillMaxWidth()
                                            .graphicsLayer { translationY = drag.translation(tier) }
                                            .alpha(if (same || !active) 0.4f else 1f),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(Modifier.padding(start = 4.dp).size(48.dp)
                                                .onGloballyPositioned { handleTop = it.positionInRoot().y }
                                                .semantics {
                                                    contentDescription = "拖动排序：" + tier.label
                                                    if (!draggable) disabled()
                                                    if (draggable) customActions = buildList {
                                                        if (index > 0) add(CustomAccessibilityAction("上移") {
                                                            draft = draft.withRoute(scene, currentRoute.move(index, index - 1)); true
                                                        })
                                                        if (index + 1 < route.enabledCount) add(CustomAccessibilityAction("下移") {
                                                            draft = draft.withRoute(scene, currentRoute.move(index, index + 1)); true
                                                        })
                                                    }
                                                }
                                                .pointerInput(drag, tier, draggable) {
                                                    if (draggable) detectDragGesturesAfterLongPress(
                                                        onDragStart = { offset ->
                                                            drag.start(tier, handleTop + offset.y, currentRoute)
                                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        },
                                                        onDrag = { change, amount -> change.consume(); drag.drag(amount.y) },
                                                        onDragEnd = { draft = draft.withRoute(scene, drag.drop(currentRoute)) },
                                                        onDragCancel = { drag.cancel() },
                                                    )
                                                }, contentAlignment = Alignment.Center,
                                            ) {
                                                Canvas(Modifier.size(20.dp)) {
                                                    for (line in 0..2) {
                                                        val y = size.height * (0.25f + 0.25f * line)
                                                        drawLine(handleColor, Offset(0f, y), Offset(size.width, y),
                                                            strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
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
                                                    enabled = !same && !saving && drag.tier == null,
                                                    onCheckedChange = { enabled ->
                                                        draft = draft.withRoute(scene, currentRoute.toggle(tier, enabled))
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item("usb") {
                        SmallTitle(text = "USB 音频输出")
                        Card(Modifier.fillMaxWidth()) {
                            SwitchPreference(
                                title = "USB 原样输出",
                                summary = usb.message + if (draft.usbEnabled != plugin.currentSettings().usbEnabled)
                                    "\n点击确定后应用开关修改" else "",
                                checked = draft.usbEnabled,
                                enabled = usb.supported && !saving,
                                onCheckedChange = { draft = draft.withUsb(it) },
                            )
                        }
                        Text(
                            text = "连接小尾巴后自动检测。系统支持且本次输出格式匹配时申请 Bit-perfect。",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    item("save-help") {
                        Text(
                            text = "点击确定后保存全部场景。流播放在后续选轨时应用，下载在新任务选轨时应用。全部关闭或没有匹配音轨时，播放会停止，下载会失败。",
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                Button(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
                    enabled = !saving && drag.tier == null,
                    onClick = {
                        val snapshot = draft
                        saving = true
                        scope.launch {
                            val success = withContext(Dispatchers.IO) { plugin.saveSettings(snapshot) }
                            saving = false
                            Toast.makeText(context, if (success) "已保存全部音质设置" else "保存失败，请重试", Toast.LENGTH_SHORT).show()
                        }
                    },
                ) { Text(if (saving) "正在保存" else "确定") }
            }
        }
    }
}
