package com.excent.audioenhancer

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import com.excent.audioenhancer.atmos.AtmosConfig
import com.excent.audioenhancer.atmos.AtmosHrtf
import com.excent.audioenhancer.atmos.AtmosRenderMode
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
internal fun AtmosModulePage(
    plugin: QualityPlugin,
    toast: SettingsToastPresenter,
    bottomPadding: Dp,
    nestedScroll: NestedScrollConnection,
    wide: Boolean,
    onSettingsChanged: () -> Unit,
) {
    val runner = rememberSwitchRunner(plugin, Settings.Feature.ATMOS, toast, onSettingsChanged)
    val enabled = runner.saved.checked(Settings.Feature.ATMOS)
    val controller = if (enabled) plugin.atmosController() else null
    val activity = PlayerBadgeResources.findActivity(LocalContext.current)
    DisposableEffect(controller) {
        onDispose { controller?.leaveSettings() }
    }
    ModulePageContainer(nestedScroll, bottomPadding, wide) {
        ModuleMasterSection(
            summary = "用 OpenJOC 软件渲染杜比全景声：接管 Apple Music 播放，或试听本地 E-AC-3 JOC 音轨",
            checked = enabled,
            enabled = !runner.busy,
            status = runner.status,
            onCheckedChange = { runner.toggle(Settings.Feature.ATMOS, it) },
        )
        if (controller == null) return@ModulePageContainer
        val state = controller.state
        val config = state.config
        val editable = !runner.busy && !state.busy
        SmallTitle("接管播放")
        Card(Modifier.fillMaxWidth()) {
            SwitchPreference(
                title = "强开杜比全景声", summary = "播放 Apple Music 曲库时以软件渲染替代原生音频，需要订阅与运行库",
                checked = config.takeover, enabled = editable && state.installed,
                onCheckedChange = { controller.save(config.copy(takeover = it)) },
            )
            SettingsNoticeText(
                when {
                    state.takeoverStatus.isEmpty() -> "开启后自动跟随 Apple Music 的播放、暂停与进度。"
                    state.takeoverActive -> state.takeoverStatus + "：OpenJOC 正在代替 Apple Music 原生音频播放"
                    else -> state.takeoverStatus
                },
                isError = false,
            )
            val limits = (AtmosConfig.CACHE_CHOICES_MB.toList() + config.cacheLimitMb).distinct().sorted()
            OverlayDropdownPreference(
                title = "音轨缓存上限", items = limits.map { "$it MiB" },
                selectedIndex = limits.indexOf(config.cacheLimitMb), enabled = editable,
                onSelectedIndexChange = { controller.save(config.copy(cacheLimitMb = limits[it])) },
            )
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = editable && state.cacheBytes > 0L,
                onClick = { controller.clearCache() },
            ) {
                Text("清理音轨缓存（${state.cacheBytes / (1024L * 1024L)} MiB）")
            }
        }
        SmallTitle(if (state.installed) "运行库与本地试听" else "杜比全景声运行库")
        SettingsNoticeText(state.message, isError = state.error)
        state.boundTitle?.let { title ->
            SettingsNoticeText("《$title》使用本地音轨，可返回 Apple Music 播放页控制。切歌后恢复原生播放。", isError = false)
        }
        state.local?.let { playback ->
            val duration = playback.durationMs
            val time = playbackTime(playback.positionMs)
            SettingsNoticeText(if (duration > 0) "$time / " + playbackTime(duration) else time, isError = false)
            if (duration > 0) {
                SingM3eSlider(
                    value = (playback.positionMs.toFloat() / duration).coerceIn(0f, 1f),
                    onValueChange = { controller.seekLocal((duration * it).toLong()) },
                    enabled = !playback.ended,
                )
            }
            Button(modifier = Modifier.fillMaxWidth(), enabled = !playback.ended,
                onClick = { controller.pauseLocal(!playback.paused) }) {
                Text(if (playback.paused) "继续播放" else "暂停")
            }
        }
        if (state.cancellable) {
            Button(modifier = Modifier.fillMaxWidth(), onClick = { controller.stop() }) {
                Text(if (state.boundTitle != null) "切回原生音轨" else "停止")
            }
        } else {
            if (!state.installed) {
                Button(modifier = Modifier.fillMaxWidth(), enabled = editable, onClick = { controller.download() }) {
                    Text("下载运行库（约 30 MiB）")
                }
            }
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = editable && activity != null,
                onClick = { activity?.let { controller.choose(it, !state.installed) } },
            ) {
                Text(if (state.installed) "选择 JOC 文件并试听" else "导入本地运行库 ZIP")
            }
            if (state.installed && state.canBindLocal) {
                Button(modifier = Modifier.fillMaxWidth(), enabled = editable && activity != null,
                    onClick = { activity?.let { controller.choose(it, false, bindSong = true) } }) {
                    Text("为当前歌曲选择本地 JOC")
                }
                SettingsNoticeText("请选择同一版本的未加密 MP4 或 M4A。原生播放页保留本曲的封面、歌词和队列。", isError = false)
            }
        }
        SmallTitle("渲染设置")
        Card(Modifier.fillMaxWidth()) {
            val modes = AtmosRenderMode.values()
            val profiles = AtmosHrtf.values()
            val gains = ((-24..6).map { it.toFloat() } + config.outputGainDb).distinct().sorted()
            OverlayDropdownPreference(
                title = "渲染模式", items = modes.map { it.label }, selectedIndex = config.renderMode.ordinal,
                enabled = editable,
                onSelectedIndexChange = { controller.save(config.copy(renderMode = modes[it])) },
            )
            if (config.renderMode == AtmosRenderMode.BINAURAL) {
                OverlayDropdownPreference(
                    title = "头部相关传递函数", items = profiles.map { it.label }, selectedIndex = config.hrtf.ordinal,
                    enabled = editable,
                    onSelectedIndexChange = { controller.save(config.copy(hrtf = profiles[it])) },
                )
                SwitchPreference(
                    title = "混入低频效果声道", summary = "将 LFE 等功率混入左右声道",
                    checked = config.lfeDualMono, enabled = editable,
                    onCheckedChange = { controller.save(config.copy(lfeDualMono = it)) },
                )
            }
            OverlayDropdownPreference(
                title = "输出增益", items = gains.map { it.toString().removeSuffix(".0") + " dB" },
                selectedIndex = gains.indexOf(config.outputGainDb), enabled = editable,
                onSelectedIndexChange = { controller.save(config.copy(outputGainDb = gains[it])) },
            )
            SwitchPreference(
                title = "仅限耳机", summary = "输出切换到扬声器时停止播放",
                checked = config.headphonesOnly, enabled = editable,
                onCheckedChange = { controller.save(config.copy(headphonesOnly = it)) },
            )
        }
    }
}

private fun playbackTime(ms: Long): String {
    val seconds = ms / 1000
    return (seconds / 60).toString() + ":" + (seconds % 60).toString().padStart(2, '0')
}
