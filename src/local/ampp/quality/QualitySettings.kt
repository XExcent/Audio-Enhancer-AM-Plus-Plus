package local.ampp.quality

import android.content.Context
import android.view.View
import android.widget.Toast
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.amenhancer.plugin.api.PluginSettingsSession
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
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
    var choice by remember { mutableStateOf(plugin.currentMode()) }
    var record by remember { mutableStateOf(plugin.selectionRecord()) }
    val modes = remember { Mode.values().filter { it.fallback == null } }
    val fallbacks = remember { listOf(Mode.ATMOS, Mode.ATMOS_LOSSLESS, Mode.ATMOS_HI_RES) }
    val list = rememberLazyListState()
    fun save(next: Mode) {
        if (plugin.saveMode(next)) {
            choice = plugin.currentMode()
            record = plugin.selectionRecord()
        } else Toast.makeText(context, "保存失败，请重试", Toast.LENGTH_SHORT).show()
    }
    LaunchedEffect(plugin) {
        while (true) {
            record = plugin.selectionRecord()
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
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item("quality") {
                    SmallTitle(text = "在线播放")
                    Card(modifier = Modifier.fillMaxWidth()) {
                        OverlayDropdownPreference(
                            title = "播放音质",
                            summary = "Wi-Fi 和移动数据共用所选档位",
                            items = modes.map { it.label },
                            selectedIndex = modes.indexOf(choice.primary()).coerceAtLeast(0),
                            onSelectedIndexChange = { index ->
                                modes.getOrNull(index)?.let { selected ->
                                    if (selected != choice.primary()) save(selected)
                                }
                            },
                        )
                        if (choice.primary() == Mode.ATMOS) {
                            OverlayDropdownPreference(
                                title = "杜比不可用时",
                                summary = "每首歌优先选杜比，再尝试回退档位",
                                items = listOf("停止播放", "回退到无损", "回退到 Hi-Res 无损"),
                                selectedIndex = fallbacks.indexOf(choice).coerceAtLeast(0),
                                onSelectedIndexChange = { index -> fallbacks.getOrNull(index)?.let { save(it) } },
                            )
                        }
                    }
                    Text(
                        text = "选择后自动保存。切换到一首未下载的歌曲，以新的设置选轨。",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                item("record") {
                    SmallTitle(text = "最近一次选轨")
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(text = record)
                            Text(
                                text = "此页自动更新。预载可能使记录对应下一首歌；记录反映播放器选中的输入音轨。",
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
                item("fallback-help") {
                    if (choice.fallback == Mode.HI_RES) {
                        Text(
                            text = "回退 Hi-Res 需要高于 48 kHz 的无损音轨。歌曲只提供普通无损时会停止本次选轨。",
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
}
