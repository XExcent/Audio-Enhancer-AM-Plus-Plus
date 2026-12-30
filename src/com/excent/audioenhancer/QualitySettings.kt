package com.excent.audioenhancer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.excent.audioenhancer.core.DiagnosticMetadata
import com.excent.audioenhancer.core.DiagnosticRecorderStateMachine
import com.excent.audioenhancer.core.DiagnosticRecorderStateMachine.Phase
import com.excent.audioenhancer.core.DiagnosticReportFormatter
import com.excent.audioenhancer.ui.settings.AboutDeviceActions
import com.excent.audioenhancer.ui.settings.AboutModulePage
import dev.amenhancer.plugin.api.PluginSettingsSession
import java.util.function.Consumer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

internal enum class SettingsModuleDestination(
    val feature: Settings.Feature?,
    val title: String,
) {
    QUALITY(Settings.Feature.QUALITY, "音质选择增强"),
    USB(Settings.Feature.USB, "音频输出"),
    MENU(Settings.Feature.MENU, "音质选择菜单"),
    SING(Settings.Feature.SING, "人声分离"),
    OTHER(null, "其他设置"),
    ABOUT(null, "关于"),
}

internal class SettingsToastPresenter(private val context: Context) {
    private var current: Toast? = null

    fun show(message: String?) {
        val text = message?.trim().orEmpty()
        if (text.isEmpty()) return
        current?.cancel()
        val toastContext = context.applicationContext ?: context
        current = Toast.makeText(toastContext, text, Toast.LENGTH_SHORT).also { it.show() }
    }

    fun showOutcome(outcome: Result<String?>) {
        outcome.fold(
            onSuccess = { show(it) },
            onFailure = { show(it.message?.takeIf(String::isNotBlank) ?: "操作失败") },
        )
    }

    fun cancel() {
        current?.cancel()
        current = null
    }
}

internal class QualitySettings(
    private val context: Context,
    private val plugin: QualityPlugin,
) : PluginSettingsSession {
    private val root = SettingsHostView(context)
    private val toast = SettingsToastPresenter(context)
    private var revision by mutableIntStateOf(0)
    private var activeWindow: SettingsPageWindow? = null
    private var closed = false

    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            closeActiveWindow()
        }
    }

    init {
        ScrollBridge.updateSupportsScroll(true)
        root.addOnAttachStateChangeListener(detachListener)
        root.content {
            SettingsHomePage(
                plugin = plugin,
                revision = revision,
                onOpen = ::openModulePage,
            )
        }
    }

    private fun openModulePage(destination: SettingsModuleDestination) {
        if (closed || activeWindow != null) return
        val onSettingsChanged: () -> Unit = {
            if (!closed) revision++
        }
        val opened = if (destination == SettingsModuleDestination.SING) {
            SettingsPageWindow.open(
                context = context,
                title = destination.title,
                onClosed = {
                    activeWindow = null
                    if (!closed) revision++
                },
                customContent = { bottomPadding, onBack, modelSelection, openModelSelection ->
                    SingModulePage(
                        plugin = plugin,
                        toast = toast,
                        bottomPadding = bottomPadding,
                        onBack = onBack,
                        modelSelection = modelSelection,
                        onOpenModelSelection = openModelSelection,
                        onSettingsChanged = onSettingsChanged,
                    )
                },
            )
        } else {
            SettingsPageWindow.open(
                context = context,
                title = destination.title,
                onClosed = {
                    activeWindow = null
                    if (!closed) revision++
                },
            ) { bottomPadding, nestedScroll, wide ->
                when (destination) {
                    SettingsModuleDestination.QUALITY -> QualityModulePage(
                        plugin = plugin,
                        toast = toast,
                        bottomPadding = bottomPadding,
                        nestedScroll = nestedScroll,
                        wide = wide,
                        onSettingsChanged = onSettingsChanged,
                    )
                    SettingsModuleDestination.USB -> UsbModulePage(
                        plugin = plugin,
                        toast = toast,
                        bottomPadding = bottomPadding,
                        nestedScroll = nestedScroll,
                        wide = wide,
                        onSettingsChanged = onSettingsChanged,
                    )
                    SettingsModuleDestination.MENU -> MenuModulePage(
                        plugin = plugin,
                        toast = toast,
                        bottomPadding = bottomPadding,
                        nestedScroll = nestedScroll,
                        wide = wide,
                        onSettingsChanged = onSettingsChanged,
                    )
                    SettingsModuleDestination.OTHER -> OtherSettingsPage(
                        plugin, toast, bottomPadding, nestedScroll, wide, onSettingsChanged,
                    )
                    SettingsModuleDestination.ABOUT -> AboutSettingsScreen(
                        plugin = plugin,
                        toast = toast,
                        bottomPadding = bottomPadding,
                        nestedScroll = nestedScroll,
                        wide = wide,
                    )
                    SettingsModuleDestination.SING -> Unit
                }
            }
        }
        if (opened != null) {
            activeWindow = opened
        } else {
            toast.show("无法打开设置页面")
        }
    }

    private fun closeActiveWindow() {
        val window = activeWindow
        activeWindow = null
        window?.closeImmediately()
    }

    override fun getView(): View = root

    override fun close() {
        if (closed) return
        closed = true
        root.removeOnAttachStateChangeListener(detachListener)
        closeActiveWindow()
        toast.cancel()
        root.close()
    }
}

private val ALL_DESTINATIONS = SettingsModuleDestination.values().toList()

private object ScrollBridge {
    private val bridgeClass by lazy(LazyThreadSafetyMode.NONE) {
        runCatching { Class.forName("dev.amenhancer.module.ui.PluginSettingsScrollBridge") }.getOrNull()
    }
    private val updateMethod by lazy(LazyThreadSafetyMode.NONE) {
        runCatching { bridgeClass?.getMethod("updateSupportsScroll", Boolean::class.javaPrimitiveType) }.getOrNull()
    }
    private val reportMethod by lazy(LazyThreadSafetyMode.NONE) {
        runCatching { bridgeClass?.getMethod("report", Float::class.javaPrimitiveType) }.getOrNull()
    }

    fun updateSupportsScroll(supported: Boolean) {
        runCatching { updateMethod?.invoke(null, supported) }
    }

    fun report(fraction: Float) {
        runCatching { reportMethod?.invoke(null, fraction) }
    }
}

@Composable
private fun SettingsHomePage(
    plugin: QualityPlugin,
    revision: Int,
    onOpen: (SettingsModuleDestination) -> Unit,
) {
    val saved = remember(plugin, revision) { plugin.currentSettings() }
    val scrollState = rememberScrollState()
    val themeController = remember { ThemeController(ColorSchemeMode.System) }
    var recorderState by remember(plugin) { mutableStateOf(plugin.diagnostics().snapshot()) }

    DisposableEffect(plugin) {
        val main = Handler(Looper.getMainLooper())
        var active = true
        val sub = plugin.diagnostics().observe(Consumer { next ->
            if (!active || next == null) return@Consumer
            if (Looper.myLooper() == Looper.getMainLooper()) recorderState = next
            else main.post { if (active) recorderState = next }
        })
        onDispose {
            active = false
            runCatching { sub.close() }
        }
    }

    LaunchedEffect(scrollState) {
        snapshotFlow { (scrollState.value / 220f).coerceIn(0f, 1f) }
            .collect { ScrollBridge.report(it) }
    }

    MiuixTheme(controller = themeController) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MiuixTheme.colorScheme.surface,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) { padding ->
            Column(
                modifier = Modifier.fillMaxSize()
                    .padding(padding)
                    .verticalScroll(scrollState)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Card(Modifier.fillMaxWidth()) {
                    ALL_DESTINATIONS.forEach { destination ->
                        val feature = destination.feature
                        val summary = when {
                            destination == SettingsModuleDestination.ABOUT -> when (recorderState.phase) {
                                Phase.RECORDING -> "正在录制日志 · 已录 ${DiagnosticReportFormatter.formatByteSize(recorderState.bytesWritten)}"
                                Phase.STOPPING -> "正在导出诊断日志…"
                                Phase.IDLE -> "v${DiagnosticMetadata.PLUGIN_VERSION_NAME} · 版本信息与诊断日志录制"
                            }
                            feature == null -> "音轨提示、歌词页播放控件"
                            else -> {
                                val status = remember(plugin, revision, feature) { safeModuleStatus(plugin, feature) }
                                val stateLabel = if (saved.checked(feature)) "已启用" else "未启用"
                                if (status.isBlank()) stateLabel else "$stateLabel · $status"
                            }
                        }
                        ArrowPreference(
                            title = destination.title,
                            summary = summary,
                            enabled = true,
                            onClick = { onOpen(destination) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AboutSettingsScreen(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    nestedScroll: NestedScrollConnection,
    wide: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val main = remember { Handler(Looper.getMainLooper()) }
    var snapshot by remember(plugin) { mutableStateOf(plugin.diagnostics().snapshot()) }
    var bufferedCount by remember(plugin) { mutableIntStateOf(plugin.diagnostics().bufferedEventCount()) }
    var instantExporting by remember { mutableStateOf(false) }

    DisposableEffect(plugin) {
        var active = true
        val sub = plugin.diagnostics().observe(Consumer { next ->
            if (!active || next == null) return@Consumer
            val count = plugin.diagnostics().bufferedEventCount()
            if (Looper.myLooper() == Looper.getMainLooper()) {
                snapshot = next
                bufferedCount = count
            } else {
                main.post {
                    if (active) {
                        snapshot = next
                        bufferedCount = count
                    }
                }
            }
        })
        onDispose {
            active = false
            runCatching { sub.close() }
        }
    }

    val hostVersion = remember(plugin) { "Apple Music ${plugin.hostVersionLabel()}" }
    val deviceSummary = remember { AboutDeviceActions.formatDeviceSummary() }

    AboutModulePage(
        pluginName = DiagnosticMetadata.PLUGIN_NAME,
        pluginVersion = "v${DiagnosticMetadata.PLUGIN_VERSION_NAME} (${DiagnosticMetadata.PLUGIN_VERSION_CODE})",
        hostVersion = hostVersion,
        deviceSummary = deviceSummary,
        repoUrl = DiagnosticMetadata.REPO_URL,
        snapshot = snapshot,
        bufferedEventCount = bufferedCount,
        instantExporting = instantExporting,
        bottomPadding = bottomPadding,
        nestedScroll = nestedScroll,
        wide = wide,
        onStartRecording = {
            scope.launch {
                val started = withContext(Dispatchers.IO) {
                    plugin.diagnostics().startRecording { buildDiagnosticSnapshot(plugin, "开始快照", deviceSummary) }
                }
                toast.show(if (started) "已开始录制日志" else "已在录制或无法启动录制")
            }
        },
        onStopRecording = {
            plugin.diagnostics().stopRecordingAndExportAsync(
                { buildDiagnosticSnapshot(plugin, "结束快照", deviceSummary) },
            ) { result ->
                main.post {
                    toast.show(
                        if (result.succeeded()) "日志已导出：${result.displayLocation}"
                        else "日志导出失败：${result.error}",
                    )
                }
            }
        },
        onExportInstant = {
            if (instantExporting) return@AboutModulePage
            instantExporting = true
            plugin.diagnostics().exportInstantSnapshotAsync(
                { buildDiagnosticSnapshot(plugin, "实时诊断快照", deviceSummary) },
            ) { result ->
                main.post {
                    instantExporting = false
                    toast.show(
                        if (result.succeeded()) "日志已导出：${result.displayLocation}"
                        else "日志导出失败：${result.error}",
                    )
                }
            }
        },
        onShareLatest = { uriText ->
            if (!AboutDeviceActions.shareTextUri(context, uriText)) {
                toast.show("无法调起系统分享，请在「下载/AudioEnhancer」查看文件")
            }
        },
        onCopySummary = {
            scope.launch {
                val text = withContext(Dispatchers.IO) {
                    plugin.diagnostics().buildClipboardSummary { buildDiagnosticSnapshot(plugin, "实时诊断快照", deviceSummary) }
                }
                val copied = AboutDeviceActions.copyText(context, "AudioEnhancer 诊断摘要", text)
                toast.show(if (copied) "已复制诊断摘要到剪贴板" else "复制失败")
            }
        },
        onOpenUrl = { url -> if (!AboutDeviceActions.openUrl(context, url)) toast.show("无法打开链接") },
    )
}

private fun buildDiagnosticSnapshot(plugin: QualityPlugin, sectionTitle: String, deviceSummary: String): String {
    val settings = runCatching { plugin.currentSettings() }.getOrNull()
    val switches = if (settings == null) {
        "unavailable"
    } else {
        Settings.Feature.values().joinToString(" ") { f -> "${f.name}=${settings.checked(f)}" }
    }
    val errors = Settings.Feature.values()
        .mapNotNull { f -> safeModuleStatus(plugin, f).takeIf { it.isNotBlank() }?.let { "${f.name}=$it" } }
        .joinToString("; ")
        .ifBlank { "none" }
    val usbStatus = runCatching { plugin.usbExclusiveStatus() }.getOrNull()
    val usbCfg = runCatching { plugin.usbExclusiveConfig() }.getOrNull()
    val usbSummary = buildString {
        if (usbStatus != null) {
            append("active=").append(usbStatus.active)
                .append(" supported=").append(usbStatus.supported)
                .append(" msg=").append(usbStatus.message)
            usbStatus.signalPath?.let { sp ->
                append(" badge=").append(sp.headerBadge())
                    .append(" transport=").append(sp.transportLine())
            }
        } else {
            append("unavailable")
        }
        if (usbCfg != null) {
            append(" hwVol=").append(usbCfg.hardwareVolume)
                .append(" sysLink=").append(usbCfg.systemVolumeLink)
                .append(" cap60=").append(usbCfg.capRememberedDacVolume)
                .append(" spatial=").append(usbCfg.spatialAudioPolicy)
        }
    }
    val dolby = runCatching { plugin.dolbyCapabilitySnapshot() }.getOrNull()?.let {
        "status=${it.status} hw=${it.isHardwareDolbySupported} sw=${it.isSoftwareDolbySupported} src=${it.source} detail=${it.detail}"
    } ?: "unavailable"
    val playback = runCatching { plugin.playbackSnapshot() }.getOrNull()?.let { snap ->
        val fmt = snap.actualFormat ?: snap.selectedFormat
        "session=${snap.sessionId} switching=${snap.switching} singStereo=${snap.singStereoOnly} " +
            "control=${snap.controlMode} mode=${fmt?.mode} codec=${fmt?.codecs} sr=${fmt?.sampleRate} ch=${fmt?.channelCount}"
    } ?: "idle"
    val sing = runCatching { plugin.singUiState() }.getOrNull()?.let {
        "enabled=${it.moduleEnabled} active=${it.separationActive} ready=${it.runtimeReady} backend=${it.backendSummary} err=${it.lastError}"
    } ?: "unavailable"
    return DiagnosticReportFormatter.formatSnapshot(
        sectionTitle,
        System.currentTimeMillis(),
        "Apple Music ${plugin.hostVersionLabel()}",
        deviceSummary,
        switches,
        errors,
        usbSummary,
        runCatching { plugin.usbDiagnosticDetail() }.getOrElse { "error=${it.message}" },
        playback,
        dolby,
        sing,
    )
}
