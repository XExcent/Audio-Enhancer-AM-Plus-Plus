package com.excent.audioenhancer

import android.content.Context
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.amenhancer.plugin.api.PluginSettingsSession
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

internal enum class SettingsModuleDestination(
    val feature: Settings.Feature,
    val title: String,
) {
    QUALITY(Settings.Feature.QUALITY, "音质选择增强"),
    USB(Settings.Feature.USB, "USB 音频输出"),
    MENU(Settings.Feature.MENU, "音质选择菜单"),
    TOAST(Settings.Feature.TOAST, "音轨提示"),
    SING(Settings.Feature.SING, "人声分离"),
    ATMOS(Settings.Feature.ATMOS, "杜比全景声软件渲染"),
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
                    SettingsModuleDestination.TOAST -> ToastModulePage(
                        plugin = plugin,
                        toast = toast,
                        bottomPadding = bottomPadding,
                        nestedScroll = nestedScroll,
                        wide = wide,
                        onSettingsChanged = onSettingsChanged,
                    )
                    SettingsModuleDestination.ATMOS -> AtmosModulePage(
                        plugin, toast, bottomPadding, nestedScroll, wide, onSettingsChanged,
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
                        val enabled = saved.checked(destination.feature)
                        val status = remember(plugin, revision, destination) {
                            safeModuleStatus(plugin, destination.feature)
                        }
                        val stateLabel = if (enabled) "已启用" else "未启用"
                        val summary = if (status.isNotBlank()) {
                            "$stateLabel · $status"
                        } else {
                            stateLabel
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
