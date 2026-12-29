package com.excent.audioenhancer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginRegistration
import org.francasio.sing.audio.backend.InferenceBackend
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import com.excent.audioenhancer.sing.model.SingSessionStateMachine
import com.excent.audioenhancer.sing.model.SingSessionStateMachine.Load
import com.excent.audioenhancer.sing.model.SingSessionStateMachine.Playback
import java.util.function.Consumer

/**
 * Snapshot of Sing runtime state rendered by [SingModulePage] and [SingMixerOverlay].
 */
/** Captured with the backend, independent of settings saved for the next load. */
data class SingLoadedModel(val entry: SingModelEntry, val version: SingModelVersion) {
    val method: String get() = when {
        entry.isTimeDomain -> "时域分帧（${entry.blockSize} 个采样点）"
        entry.isVrModel -> "三频段频谱分离"
        else -> "频谱分离（FFT ${entry.fftSize}）"
    }
    val inputFormat: String get() = when (val rate = entry.sampleRate) {
        0 -> "—"
        else -> if (rate % 1000 == 0) "${rate / 1000} kHz · 立体声"
                else String.format(java.util.Locale.US, "%.1f kHz · 立体声", rate / 1000.0)
    }
}

data class SingUiState(
    val moduleEnabled: Boolean,
    val separationActive: Boolean,
    val transitioning: Boolean,
    val runtimeReady: Boolean,
    val runtimeChecking: Boolean,
    val missingDependencies: String,
    val engineReady: Boolean,
    val engineLoading: Boolean,
    val dolbyOverrideActive: Boolean,
    val currentTrackIsDolby: Boolean,
    val backendSummary: String,
    val deviceSummary: String,
    val config: SingConfig,
    val catalog: SingCatalogSnapshot,
    val downloadProgress: SingDownloadProgress?,
    val isDownloading: Boolean,
    val isCheckingCatalog: Boolean,
    val lastMessage: String,
    val lastError: String,
    val loadedModel: SingLoadedModel? = null,
    val backendDeferred: Boolean = false,
)

/**
 * Central Sing module coordinator owned by [QualityPlugin].
 *
 * Responsibilities:
 * - Persists Sing-specific settings in `sing-v1.properties` (never touches `modules-v2`).
 * - Manages on-demand native library & model downloads with SHA-256 verification and cancel support.
 * - Initializes/releases inference backends with automatic NPU -> GPU/NNAPI -> CPU fallback.
 * - Coordinates temporary Dolby Atmos -> Stereo switching through AM++ [StreamSelection] ONLY when
 *   real-time vocal separation is actually started, and restores original Dolby policy on stop.
 */
internal class SingController(
    private val runtime: PluginContext,
    private val hostResolver: HostResolver,
    private val selectionSupplier: () -> StreamSelection?,
) : AutoCloseable {

    private val configStore = SingConfigStore(runtime.dataDirectory)
    val deviceProfile: SingDeviceProfile = SingDeviceProfile.detect()
    val runtimeManager: SingRuntimeManager = SingRuntimeManager(runtime.cacheDirectory, deviceProfile)
    val modelManager: SingModelManager = SingModelManager(runtime.dataDirectory)
    private val backendFactory = SingBackendFactory(runtimeManager, deviceProfile)
    private val audioProcessor = SingAudioProcessor()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activationCheck: Runnable? = null
    private val session = SingSessionStateMachine()
    @Volatile private var loadedModel: SingLoadedModel? = null
    private val retryBackend = Runnable {
        synchronized(this) {
            if (session.backendDeferred && !session.closed && !session.separationActive) scheduleBackendInit()
        }
    }
    private val initExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AM++_SingInit").apply { isDaemon = true }
    }
    private val downloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AM++_SingDownload").apply { isDaemon = true }
    }
    private val observers = CopyOnWriteArrayList<Consumer<SingUiState>>()
    private val downloadCancel = AtomicBoolean(false)
    private val shutdown = AtomicBoolean(false)

    private var pipelineHooks: SingPipelineHooks? = null

    fun setLyricsTimer(timer: LyricsControls) {
        pipelineHooks?.lyricsTimer = timer
    }

    private var selectionListener: PluginRegistration? = null
    private var currentBackend: InferenceBackend? = null

    @Volatile private var config: SingConfig = loadInitialConfig()
    @Volatile private var missingDependencies = ""
    @Volatile private var downloadProgress: SingDownloadProgress? = null
    @Volatile private var isDownloading = false
    @Volatile private var isCheckingCatalog = false

    init {
        applyConfigToProcessor(config)
    }

    private fun loadInitialConfig(): SingConfig {
        return try {
            configStore.read()
        } catch (t: Throwable) {
            runtime.log("读取 Sing 配置文件失败，使用默认值", t)
            SingConfig.defaults()
        }
    }

    @Synchronized
    fun start() {
        if (session.closed || session.moduleEnabled) return
        val hooks = SingPipelineHooks(
            runtime = runtime,
            hostResolver = hostResolver,
            processor = audioProcessor,
            onTransition = ::handleTransition,
            onUserToggleSeparation = { enable -> handleSeparationToggle(enable, fromHost = true) },
            onNativeSliderLevel = { raw -> handleNativeSliderChange(raw) },
            onLongPressVocalControl = { view -> SingMixerOverlay.show(view.context, this) },
            isSingReadyForUi = { session.moduleEnabled && session.runtimeReady && audioProcessor.isEngineReady },
            sliderConfig = { config }
        )
        audioProcessor.onFallback = {
            val generation = audioProcessor.fallbackGeneration
            mainHandler.post {
                if (!session.closed && session.separationActive && audioProcessor.stillBypassing(generation)) {
                    session.lastError = if (audioProcessor.isFatalFallback(generation))
                        "人声分离音频处理失败，已停止该播放流并关闭麦克风，请重试。"
                    else "人声分离推理失败或超时，已关闭麦克风并恢复原声。"
                    deactivateSeparationInternal(session.lastError, restoreSelection = true)
                    pipelineHooks?.notifyHostSeparationState(false)
                    showToast(session.lastError)
                    publishState()
                }
            }
        }
        hooks.install()
        pipelineHooks = hooks
        session.enable()
        attachSelectionObserver()
        // Startup only checks the local cache. Network work requires an explicit action.
        publishState()
        downloadExecutor.execute {
            val cached = runtimeManager.isDspInstalled()
            synchronized(this) {
                if (session.closed) return@execute
                session.runtimeChecked(cached)
                if (cached) warmUpIfConfigured()
                publishState()
            }
        }
    }

    private fun warmUpIfConfigured() {
        if (resolveConfiguredVersion(config) != null) scheduleBackendInit()
        else session.lastMessage = "必要运行库已就绪，请选择分离模型"
    }

    @Synchronized
    fun installRuntimeAsync() {
        if (session.runtimeReady) {
            val (model, version) = resolveConfiguredVersion(config) ?: return
            if (missingDependencies.isNotBlank()) downloadModelAsync(model, version)
            return
        }
        startDownload(null, null, false)
    }

    fun refreshSelectionBinding() {
        synchronized(this) {
            if (!session.moduleEnabled || session.closed) return
            attachSelectionObserver()
        }
    }

    private fun attachSelectionObserver() {
        selectionListener?.let { try { it.close() } catch (_: Throwable) {} }
        selectionListener = null
        val sel = selectionSupplier() ?: return
        selectionListener = sel.addListener { snap ->
            handlePlaybackSnapshot(snap)
        }
        handlePlaybackSnapshot(sel.snapshot())
    }

    private fun stopForStereoFailure(reason: String, toast: Boolean = false) {
        session.lastError = reason
        deactivateSeparationInternal(reason, restoreSelection = true)
        pipelineHooks?.notifyHostSeparationState(false)
        if (toast) showToast(reason)
    }

    @Synchronized
    private fun handlePlaybackSnapshot(snap: PlaybackSession.Snapshot) {
        if (session.closed) return
        val action = session.playback(snap.isPlayingDolby(), snap.singStereoOnly, snap.switching, snap.sessionId)
        if (action == Playback.REQUIRE_STEREO || action == Playback.STOP) {
            if (action == Playback.STOP) {
                stopForStereoFailure("无法切换至立体声，已自动停止人声分离", toast = true)
                return
            }
            val hasStereo = snap.availableModes.any { it != Mode.ATMOS }
            val sel = selectionSupplier()
            if (hasStereo && sel != null) {
                runtime.log("检测到预加载的杜比全景声曲目，自动切换至普通立体声音轨以保持人声分离", null)
                session.switchingForSing = true
                val res = try { sel.setSingStereoOnly(true) } finally { session.switchingForSing = false }
                if (!res.isAccepted()) {
                    stopForStereoFailure(res.reason ?: "无法从预加载的杜比全景声切换至立体声，已自动停止人声分离")
                    return
                }
                session.dolbyOverrideActive = res.snapshot.singStereoOnly
                publishState()
                return
            }
            runtime.log("检测到无立体声音轨的杜比曲目，已自动停止人声分离以保持正常播放", null)
            stopForStereoFailure("当前曲目仅提供杜比全景声且无立体声备用轨，已自动停止人声分离")
            return
        }
        if (action == Playback.PUBLISH) publishState()
    }

    fun performanceSnapshot() = audioProcessor.performanceSnapshot()

    fun state(): SingUiState = SingUiState(
        moduleEnabled = session.moduleEnabled,
        separationActive = session.separationActive,
        transitioning = session.transitioning,
        runtimeReady = session.runtimeReady,
        runtimeChecking = session.runtimeChecking,
        missingDependencies = missingDependencies,
        engineReady = audioProcessor.isEngineReady,
        engineLoading = session.engineLoading,
        dolbyOverrideActive = session.dolbyOverrideActive,
        currentTrackIsDolby = session.currentTrackIsDolby,
        backendSummary = when {
            session.engineLoading -> "正在加载模型…"
            audioProcessor.isEngineReady -> audioProcessor.activeProviderShort
                .replace(" threads", " 线程").replace("MNN AUTO", "MNN 自动")
            else -> "未加载模型"
        },
        deviceSummary = deviceProfile.summaryText,
        config = config,
        catalog = modelManager.catalog(),
        downloadProgress = downloadProgress,
        isDownloading = isDownloading,
        isCheckingCatalog = isCheckingCatalog,
        lastMessage = session.lastMessage,
        lastError = session.lastError,
        loadedModel = loadedModel,
        backendDeferred = session.backendDeferred,
    )

    fun observe(observer: Consumer<SingUiState>): AutoCloseable {
        observers.add(observer)
        observer.accept(state())
        return AutoCloseable { observers.remove(observer) }
    }

    private fun publishState() {
        val snap = state()
        for (obs in observers) {
            try {
                obs.accept(snap)
            } catch (_: Throwable) {}
        }
    }

    @Synchronized
    fun updateConfig(transform: (SingConfig) -> SingConfig, reloadBackend: Boolean = false): String {
        if (session.closed) return "人声分离模块已关闭"
        val next = transform(config).sanitized()
        return try {
            configStore.write(next)
            val prev = config
            config = next
            applyConfigToProcessor(next)
            val backendDirty = reloadBackend ||
                prev.selectedModelId != next.selectedModelId ||
                prev.selectedVersionFile != next.selectedVersionFile ||
                prev.hardwareTarget != next.hardwareTarget ||
                prev.cpuThreads != next.cpuThreads ||
                prev.mnnLowPrecision != next.mnnLowPrecision
            if (session.moduleEnabled && session.runtimeReady && backendDirty) {
                scheduleBackendInit()
            }
            publishState()
            if (backendDirty && session.backendDeferred) "已保存，停止分离后切换模型设置" else "已保存人声分离设置"
        } catch (t: Throwable) {
            runtime.log("保存 Sing 配置失败", t)
            "无法保存设置，请重试"
        }
    }

    fun setCpuThreads(value: Int) {
        val threads = SingConfig.clampThreads(value)
        if (config.cpuThreads != threads) updateConfig({ it.copy(cpuThreads = threads) })
    }

    @Synchronized
    fun setVocalVolume(volume: Float) {
        if (session.closed) return
        val clamped = SingConfig.clampGain(volume)
        audioProcessor.vocalVolume = clamped
        val next = config.copy(vocalVolume = clamped)
        config = next
        configStore.writeLater(next) { runtime.log("保存 Sing 音量失败", it) }
        publishState()
    }

    @Synchronized
    fun setAccompanimentVolume(volume: Float) {
        if (session.closed) return
        val clamped = SingConfig.clampGain(volume)
        audioProcessor.accompanimentVolume = clamped
        val next = config.copy(accompanimentVolume = clamped)
        config = next
        configStore.writeLater(next) { runtime.log("保存 Sing 音量失败", it) }
        publishState()
    }

    @Synchronized
    fun setStemVolumes(vocal: Float, accompaniment: Float) {
        if (session.closed) return
        val v = SingConfig.clampGain(vocal)
        val a = SingConfig.clampGain(accompaniment)
        audioProcessor.setStemGains(v, a)
        val next = config.copy(vocalVolume = v, accompanimentVolume = a)
        config = next
        configStore.writeLater(next) { runtime.log("保存 Sing 音量失败", it) }
        publishState()
    }

    fun toggleSeparationFromUi(enable: Boolean): String {
        val ok = handleSeparationToggle(enable, fromHost = false)
        if (ok) {
            pipelineHooks?.notifyHostSeparationState(enable)
        }
        return if (ok) session.lastMessage else session.lastError.ifBlank { "无法切换人声分离状态" }
    }

    @Synchronized
    private fun handleTransition(active: Boolean) {
        if (session.closed || session.transitioning == active) return
        session.transitioning = active
        if (active) pipelineHooks?.cancelCorrection()
        if (active && (session.separationActive || audioProcessor.isEnabled || session.dolbyOverrideActive)) {
            session.cancelDeferredAtmosRestore()
            audioProcessor.setOnExitFadeComplete(null)
            deactivateSeparationInternal("已为歌曲过渡关闭人声分离", restoreSelection = false,
                immediateBadgeRestore = true)
            selectionSupplier()?.releaseSingForTransition()
            pipelineHooks?.notifyHostSeparationState(false)
        } else {
            publishState()
        }
    }

    @Synchronized
    private fun handleSeparationToggle(enable: Boolean, fromHost: Boolean): Boolean {
        if (!session.moduleEnabled || session.closed) {
            session.lastError = "请先启用「人声分离」模块"
            publishState()
            return false
        }
        if (!enable) {
            if (!session.separationActive && !audioProcessor.isEnabled && !session.dolbyOverrideActive) return true
            val selection = selectionSupplier()
            val song = selection?.snapshot()
            val fadingOut = session.separationActive && !session.transitioning &&
                pipelineHooks?.stopFromMic {
                    !session.closed && !session.transitioning && !session.separationActive && selectionSupplier() === selection &&
                        (selection == null || selection.canCorrectSingPosition(song))
                } == true
            val deferAtmos = fadingOut && session.dolbyOverrideActive
            deactivateSeparationInternal(reason = "已关闭人声分离", restoreSelection = !deferAtmos)
            if (deferAtmos) scheduleDeferredAtmosRestore()
            return true
        }
        session.cancelDeferredAtmosRestore()
        audioProcessor.setOnExitFadeComplete(null)
        if (!session.mayStart()) {
            if (!session.transitioning) showToast(session.lastError)
            return false
        }
        if (session.backendDeferred && !session.separationActive) {
            scheduleBackendInit()
            if (session.backendDeferred) {
                showToast("正在输出剩余音频，请稍后再开启")
                return false
            }
        }
        if (!session.backendAvailable(missingDependencies)) {
            showToast(session.lastError)
            return false
        }
        if (session.separationActive && audioProcessor.isEnabled) {
            return true
        }

        // Validate selected model integrity before activating separation.
        val resolved = resolveConfiguredVersion(config)
        if (resolved == null) {
            session.lastError = "尚未选择分离模型，请在设置中下载并选择模型"
            showToast(session.lastError)
            publishState()
            return false
        }
        val (model, version) = resolved
        if (!audioProcessor.isEngineReady) {
            // Full SHA-256 verification runs on the initialization worker.
            if (!modelManager.modelFile(version).isFile) {
                session.lastError = "模型 ${model.name} 尚未下载，请先在设置中下载"
                showToast(session.lastError)
                publishState()
                return false
            }
            scheduleBackendInit()
            showToast("正在加载模型 ${model.name}，请稍候数秒后重试")
            return false
        }

        // Dolby Atmos policy: unconditionally switch Dolby Atmos -> Stereo when starting Sing,
        // and restore original Dolby policy when Sing stops.
        val result = selectionSupplier()?.setSingStereoOnly(true)
        val applied = result?.status == PlaybackSession.SwitchResult.Status.APPLIED
        if (!session.acceptStereo(result != null, result?.isAccepted() == true, applied,
                result?.snapshot?.singStereoOnly == true, result?.reason, result?.sessionId ?: 0L)) {
            showToast(session.lastError)
            publishState()
            return false
        }
        if (applied && fromHost) showToast(session.lastMessage)
        audioProcessor.setStemGains(config.vocalVolume, config.accompanimentVolume)
        pipelineHooks?.cancelCorrection()
        session.separationActive = true
        val inputAtStart = audioProcessor.totalProcessedFrames
        val outputAtStart = audioProcessor.separatedFrames
        pipelineHooks?.beginInputCheck()
        audioProcessor.isEnabled = true
        val check = Runnable {
            if (session.closed || !session.separationActive || !audioProcessor.isEnabled) return@Runnable
            val message = when {
                audioProcessor.totalProcessedFrames == inputAtStart ->
                    "人声分离尚未收到音频：${pipelineHooks?.inputDiagnostic() ?: "音频处理链未安装"}。"
                audioProcessor.separatedFrames == outputAtStart ->
                    "人声分离正在等待模型输出。"
                config.vocalVolume == 1f && config.accompanimentVolume == 1f ->
                    "人声与伴奏均为 100%，当前听到的是原声。请调低人声音量。"
                else -> return@Runnable
            }
            runtime.log(message, null)
            showToast(message)
        }
        activationCheck = check
        mainHandler.postDelayed(check, 5000L)
        SingBadgeState.onSingModeChanged(true)
        runtime.log(
            "Sing 实时人声分离已启动 (provider=${audioProcessor.activeProviderShort}, vocal=${config.vocalVolume}, inst=${config.accompanimentVolume})",
            null
        )
        publishState()
        return true
    }

    @Synchronized
    private fun scheduleDeferredAtmosRestore() {
        val seq = session.deferAtmosRestore()
        audioProcessor.setOnExitFadeComplete { mainHandler.post { completeDeferredAtmosRestore(seq) } }
        if (!audioProcessor.isExitFading) { completeDeferredAtmosRestore(seq); return }
        mainHandler.postDelayed({ completeDeferredAtmosRestore(seq) }, 750L)
    }

    @Synchronized
    private fun completeDeferredAtmosRestore(seq: Long) {
        if (!session.consumeDeferredAtmosRestore(seq)) return
        audioProcessor.setOnExitFadeComplete(null)
        val result = selectionSupplier()?.setSingStereoOnly(false, 0L)
        session.restored(result?.snapshot?.singStereoOnly == true,
            result?.status == PlaybackSession.SwitchResult.Status.APPLIED, result?.reason, "已关闭人声分离")
        if (session.backendDeferred && !session.closed) scheduleBackendInit()
        publishState()
    }

    @Synchronized
    private fun deactivateSeparationInternal(
        reason: String, restoreSelection: Boolean, waitReloadMs: Long = 0L, immediateBadgeRestore: Boolean = false
    ) {
        session.separationActive = false
        activationCheck?.let { mainHandler.removeCallbacks(it) }
        activationCheck = null
        audioProcessor.isEnabled = false
        if (immediateBadgeRestore) SingBadgeState.resetImmediate() else SingBadgeState.onSingModeChanged(false)
        SingClockSync.reset()
        val result = if (restoreSelection) selectionSupplier()?.setSingStereoOnly(false, waitReloadMs) else null
        if (restoreSelection) {
            session.restored(result?.snapshot?.singStereoOnly == true,
                result?.status == PlaybackSession.SwitchResult.Status.APPLIED, result?.reason, reason)
        } else {
            session.reportSuccess(reason)
        }
        if (session.backendDeferred && !session.closed) scheduleBackendInit()
        publishState()
    }

    private fun handleNativeSliderChange(rawLevel: Float) {
        val cfg = config
        val mapped = SingStemMixer.mapNativeSlider(rawLevel, cfg.twoWaySlider, cfg.accompanimentVolume)
        // The lyrics gesture and the playback controller can report the same position.
        if (mapped.vocalGain == cfg.vocalVolume && mapped.accompanimentGain == cfg.accompanimentVolume) return
        setStemVolumes(mapped.vocalGain, mapped.accompanimentGain)
    }

    @Synchronized
    fun selectModel(modelId: String, versionFile: String = ""): String {
        val cat = modelManager.catalog()
        val entry = cat.findModel(modelId) ?: return "未找到模型：$modelId"
        val version = if (versionFile.isNotBlank()) {
            entry.versions.firstOrNull { it.fileName == versionFile }
        } else {
            SingModelCatalog.selectRecommendedVersion(entry, deviceProfile, config.hardwareTarget)
        } ?: return "未找到可用模型版本"

        return updateConfig(
            transform = { it.copy(selectedModelId = entry.id, selectedVersionFile = version.fileName) },
            reloadBackend = true
        )
    }

    fun downloadModelAsync(model: SingModelEntry, version: SingModelVersion, autoSelect: Boolean = true) {
        if (session.runtimeReady) startDownload(model, version, autoSelect)
    }

    private fun needsQnn(version: SingModelVersion, cfg: SingConfig) =
        SingBackendPlanner.planFallbackChain(cfg.hardwareTarget, version, deviceProfile)
            .contains(SingBackendPlanner.ProviderAttempt.QNN_HTP_STRICT)

    @Synchronized
    private fun startDownload(model: SingModelEntry?, version: SingModelVersion?, autoSelect: Boolean) {
        if (session.closed || !session.moduleEnabled || isDownloading || session.runtimeChecking) return
        val file = version?.fileName ?: "DSP + MNN"
        val size = version?.sizeBytes ?: 0L
        val cfg = config
        downloadCancel.set(false)
        isDownloading = true
        session.reportSuccess("正在准备下载…")
        downloadProgress = SingDownloadProgress(file, 0L, size, 0f, session.lastMessage)
        publishState()
        downloadExecutor.execute {
            try {
                val runtimeProgress = { stage: String, fraction: Float ->
                    if (downloadCancel.get()) throw IOException("下载已取消")
                    val progress = if (version == null) fraction else fraction * 0.25f
                    downloadProgress = SingDownloadProgress(file, 0L, size, progress, stage)
                    publishState()
                }
                if (version != null && version.isOnnx) {
                    runtimeManager.ensureOnnxReady(needsQnn(version, cfg), downloadCancel, runtimeProgress)
                } else {
                    runtimeManager.ensureDspReady(downloadCancel, runtimeProgress)
                }
                if (version != null) {
                    modelManager.downloadModel(version, downloadCancel) { prog ->
                        downloadProgress = prog.copy(fraction = 0.25f + prog.fraction * 0.75f)
                        publishState()
                    }
                }
                synchronized(this) {
                    if (session.closed) return@execute
                    if (downloadCancel.get()) throw IOException("下载已取消")
                    session.runtimeChecked(true)
                    isDownloading = false
                    downloadProgress = null
                    session.lastError = ""
                    if (model == null || version == null) {
                        warmUpIfConfigured()
                    } else {
                        session.lastMessage = "${model.name} (${version.precision.uppercase()}) 下载并校验完成"
                        if (autoSelect && config.selectedModelId == cfg.selectedModelId &&
                            config.selectedVersionFile == cfg.selectedVersionFile) {
                            val next = config.copy(selectedModelId = model.id, selectedVersionFile = version.fileName).sanitized()
                            config = next
                            persistQuietly(next)
                            scheduleBackendInit()
                        }
                    }
                    publishState()
                }
            } catch (t: Throwable) {
                synchronized(this) {
                    if (session.closed) return@execute
                    isDownloading = false
                    downloadProgress = null
                    if (downloadCancel.get()) {
                        session.lastMessage = "已取消下载，可随时重试"
                        session.lastError = ""
                    } else {
                        session.lastError = when {
                            t is LinkageError -> "无法加载运行库，请检查设备兼容性。"
                            t.message?.contains("校验") == true -> "文件校验失败，请重新下载。"
                            t.message?.contains("架构") == true -> "当前设备没有可用的运行库。"
                            t.message?.contains("空间") == true || t.message?.contains("ENOSPC") == true ->
                                "存储空间不足，请清理空间后重试。"
                            else -> "下载失败，请检查网络连接和可用空间后重试。"
                        }
                        runtime.log("Sing 模型/运行库下载失败", t)
                    }
                    publishState()
                }
            }
        }
    }

    fun cancelDownload() {
        downloadCancel.set(true)
        session.lastMessage = "正在取消下载…"
        publishState()
    }

    @Synchronized
    fun deleteModel(version: SingModelVersion): String {
        if (session.closed || isDownloading) return "当前无法删除模型"
        val currentSelected = resolveConfiguredVersion(config)?.second?.fileName == version.fileName
        if (currentSelected && session.separationActive) {
            deactivateSeparationInternal("模型已删除，已停止人声分离", restoreSelection = true)
        }
        val ok = modelManager.deleteModel(version)
        if (currentSelected) {
            session.cancelBackend()
            missingDependencies = ""
            releaseBackendQuietly()
        }
        session.lastMessage = if (ok) "已删除 ${version.shortDisplayTitle} 版本" else "删除模型文件失败"
        publishState()
        return session.lastMessage
    }

    @Synchronized
    fun checkCatalogUpdatesAsync() {
        if (session.closed || isCheckingCatalog) return
        isCheckingCatalog = true
        session.lastError = ""
        publishState()
        downloadExecutor.execute {
            try {
                val previousCatalog = modelManager.catalog()
                val res = modelManager.refreshCatalog(shutdown)
                if (session.closed) return@execute
                isCheckingCatalog = false
                session.lastMessage = res.message
                synchronized(this) {
                    if (session.closed) return@execute
                    if (res.snapshot.version > config.catalogVersion) {
                        val next = config.copy(catalogVersion = res.snapshot.version)
                        config = next
                        persistQuietly(next)
                    }
                    val oldSelected = resolveConfiguredVersion(config, previousCatalog)
                    val newSelected = resolveConfiguredVersion(config)
                    fun identity(pair: Pair<SingModelEntry, SingModelVersion>?) =
                        pair?.let { it.first.toModelSpec(it.second) to it.second }
                    if (identity(oldSelected) != identity(newSelected) && session.runtimeReady) scheduleBackendInit()
                }
                publishState()
            } catch (t: Throwable) {
                isCheckingCatalog = false
                session.lastError = "无法更新模型目录，请检查网络连接后重试。"
                runtime.log("检查 Sing 模型目录更新失败", t)
                publishState()
            }
        }
    }

    fun verifySelectedModelIntegrity(): String {
        val resolved = resolveConfiguredVersion(config)
            ?: return "尚未选择模型"
        val (model, version) = resolved
        val status = modelManager.checkIntegrity(version)
        val msg = when (status) {
            SingModelIntegrity.READY -> "${model.name}（${version.shortDisplayTitle}）校验通过"
            SingModelIntegrity.MISSING -> "未找到模型文件，请重新下载。"
            SingModelIntegrity.SIZE_MISMATCH -> "模型文件不完整，请重新下载。"
            SingModelIntegrity.CORRUPTED -> "模型校验失败，请重新下载。"
        }
        if (status == SingModelIntegrity.READY) session.reportSuccess(msg) else session.lastError = msg
        publishState()
        return msg
    }

    @Synchronized
    private fun scheduleBackendInit() {
        if (session.closed || !session.runtimeReady) return
        mainHandler.removeCallbacks(retryBackend)
        val load = session.requestBackend(!session.separationActive && audioProcessor.backendBusy)
        if (load != Load.START) {
            session.lastMessage = "已保存，停止分离后切换模型设置"
            if (load == Load.POLL) mainHandler.postDelayed(retryBackend, 500L)
            return
        }
        missingDependencies = ""
        val gen = session.generation
        val snapConfig = config
        val resolved = resolveConfiguredVersion(snapConfig)
        if (resolved == null) {
            releaseBackendQuietly()
            session.engineLoading = false
            publishState()
            return
        }
        val (entry, version) = resolved
        session.engineLoading = true
        session.reportSuccess("正在加载 ${entry.name}…")
        publishState()

        initExecutor.execute {
            if (!session.current(gen)) return@execute
            try {
                val needs = mutableListOf<String>()
                val integrity = modelManager.checkIntegrity(version)
                val ready = integrity == SingModelIntegrity.READY
                if (version.isOnnx && !runtimeManager.isOnnxInstalled()) needs.add("ONNX Runtime")
                if (needsQnn(version, snapConfig) && !runtimeManager.isQnnInstalled()) needs.add("QNN")
                if (!ready || needs.isNotEmpty()) {
                    synchronized(this) {
                        if (!session.current(gen)) return@execute
                        if (session.separationActive) {
                            deactivateSeparationInternal("已暂停人声分离", restoreSelection = true)
                            pipelineHooks?.notifyHostSeparationState(false)
                        }
                        releaseBackendQuietly()
                        session.engineLoading = false
                        if (ready) missingDependencies = needs.joinToString("、")
                        session.lastMessage = when (integrity) {
                            SingModelIntegrity.READY -> "请安装所选模型需要的运行库"
                            SingModelIntegrity.MISSING -> "请下载所选模型"
                            else -> "模型校验失败，请重新下载"
                        }
                        publishState()
                    }
                    return@execute
                }
                if (!session.current(gen)) return@execute
                val file = modelManager.modelFile(version)
                val backend = backendFactory.createBackend(entry, version, file, snapConfig)
                var attached = false
                try {
                    synchronized(this) {
                        if (!session.current(gen)) return@execute
                        audioProcessor.attachBackend(backend)
                        currentBackend = backend
                        loadedModel = SingLoadedModel(entry, version)
                        attached = true
                        session.engineLoading = false
                        session.reportSuccess("已加载 ${entry.name}（${version.shortDisplayTitle}）")
                        runtime.log("Sing 推理引擎就绪: ${backend.providerName}", null)
                        publishState()
                    }
                } finally {
                    if (!attached) runCatching { backend.close() }
                }
            } catch (t: Throwable) {
                synchronized(this) {
                    if (!session.current(gen)) return@execute
                    session.engineLoading = false
                    if (session.separationActive) {
                        deactivateSeparationInternal("已停止人声分离", restoreSelection = true)
                        pipelineHooks?.notifyHostSeparationState(false)
                    }
                    releaseBackendQuietly()
                    session.lastError = "无法加载模型。请尝试其他模型版本，或将加速偏好设为「自动」。"
                    runtime.log("Sing 推理后端初始化失败", t)
                    publishState()
                }
            }
        }
    }

    private fun resolveConfiguredVersion(cfg: SingConfig, cat: SingCatalogSnapshot = modelManager.catalog()): Pair<SingModelEntry, SingModelVersion>? {
        if (cfg.selectedModelId.isBlank()) return null
        val entry = cat.findModel(cfg.selectedModelId) ?: return null
        val ver = cfg.selectedVersionFile.takeIf { it.isNotBlank() }?.let { f -> entry.versions.firstOrNull { it.fileName == f } }
            ?: SingModelCatalog.selectRecommendedVersion(entry, deviceProfile, cfg.hardwareTarget)
        return if (SingModelCatalog.validResolvedModel(entry, ver)) entry to ver else null
    }

    private fun applyConfigToProcessor(cfg: SingConfig) {
        audioProcessor.setStemGains(cfg.vocalVolume, cfg.accompanimentVolume)
        audioProcessor.smoothRamp = cfg.smoothVocalRamp
        audioProcessor.micFade = cfg.micFade
        audioProcessor.configureMdx(cfg.mdxPasses, cfg.cleanVocals)
        audioProcessor.preserveSide = cfg.preserveSide
        audioProcessor.ecoMode = cfg.ecoMode
    }

    private fun persistQuietly(cfg: SingConfig) {
        try { configStore.write(cfg) } catch (t: Throwable) { runtime.log("后台持久化 Sing 配置失败", t) }
    }

    private fun releaseBackendQuietly() {
        synchronized(this) { audioProcessor.detachBackend(); currentBackend = null; loadedModel = null }
    }

    private fun showToast(text: String) {
        if (text.isBlank()) return
        val ctx: Context = runtime.application ?: return
        mainHandler.post { runCatching { Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show() } }
    }

    @Synchronized
    override fun close() {
        if (session.closed) return
        session.close()
        audioProcessor.onFallback = null
        audioProcessor.setOnExitFadeComplete(null)
        shutdown.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        downloadCancel.set(true)
        selectionListener?.let { runCatching { it.close() } }
        selectionListener = null
        val failure = QualityPlugin.closeSteps(
            { deactivateSeparationInternal("Sing 模块已停用", restoreSelection = true, waitReloadMs = 600L, immediateBadgeRestore = true) },
            { try { pipelineHooks?.close() } finally { pipelineHooks = null } },
            { audioProcessor.release() },
            { configStore.close() },
            { currentBackend = null; loadedModel = null },
            { initExecutor.shutdownNow() },
            { downloadExecutor.shutdownNow() },
            { runtimeManager.close() },
            { observers.clear() }
        )
        if (failure != null) runtime.log("Sing 关闭时部分清理未确认", failure)
    }
}
