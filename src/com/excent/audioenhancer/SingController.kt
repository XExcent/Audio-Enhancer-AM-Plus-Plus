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
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer

/**
 * Snapshot of Sing runtime state rendered by [SingModulePage] and [SingMixerOverlay].
 */
data class SingUiState(
    val moduleEnabled: Boolean,
    val separationActive: Boolean,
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
    val lastError: String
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
    private val selectionSupplier: () -> StreamSelection?
) : AutoCloseable {

    private val configStore = SingConfigStore(runtime.dataDirectory)
    val deviceProfile: SingDeviceProfile = SingDeviceProfile.detect()
    val runtimeManager: SingRuntimeManager = SingRuntimeManager(runtime.cacheDirectory, deviceProfile)
    val modelManager: SingModelManager = SingModelManager(runtime.dataDirectory)
    private val backendFactory = SingBackendFactory(runtimeManager, deviceProfile)
    private val audioProcessor = SingAudioProcessor()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val initExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AM++_SingInit").apply { isDaemon = true }
    }
    private val downloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AM++_SingDownload").apply { isDaemon = true }
    }
    private val observers = CopyOnWriteArrayList<Consumer<SingUiState>>()
    private val initGeneration = AtomicLong(0L)
    private val downloadCancel = AtomicBoolean(false)

    private var pipelineHooks: SingPipelineHooks? = null
    private var selectionListener: PluginRegistration? = null
    private var currentBackend: InferenceBackend? = null

    @Volatile private var closed = false
    @Volatile private var moduleEnabled = false
    @Volatile private var config: SingConfig = loadInitialConfig()
    @Volatile private var separationActive = false
    @Volatile private var engineLoading = false
    @Volatile private var dolbyOverrideActive = false
    @Volatile private var currentTrackIsDolby = false
    @Volatile private var downloadProgress: SingDownloadProgress? = null
    @Volatile private var isDownloading = false
    @Volatile private var isCheckingCatalog = false
    @Volatile private var lastMessage = ""
    @Volatile private var lastError = ""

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
        if (closed || moduleEnabled) return
        val hooks = SingPipelineHooks(
            runtime = runtime,
            hostResolver = hostResolver,
            processor = audioProcessor,
            onUserToggleSeparation = { enable -> handleSeparationToggle(enable, fromHost = true) },
            onNativeSliderLevel = { raw -> handleNativeSliderChange(raw) },
            onLongPressVocalControl = { view -> SingMixerOverlay.show(view.context, this) },
            isSingReadyForUi = { moduleEnabled && (audioProcessor.isEngineReady || hasAnyReadyModel()) },
            allowZeroFloor = { config.allowZeroFloor },
            currentVocalVolume = { config.vocalVolume }
        )
        hooks.install()
        pipelineHooks = hooks
        moduleEnabled = true
        attachSelectionObserver()
        // Warm up backend asynchronously ONLY if a verified model is already present locally (never force download).
        if (resolveConfiguredVersion(config)?.let { modelManager.isReady(it.second) } == true) {
            scheduleBackendInit()
        }
        publishState()
    }

    fun refreshSelectionBinding() {
        synchronized(this) {
            if (!moduleEnabled || closed) return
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

    private fun handlePlaybackSnapshot(snap: PlaybackSession.Snapshot) {
        val wasDolby = currentTrackIsDolby
        val nowDolby = snap.isPlayingDolby()
        currentTrackIsDolby = nowDolby
        dolbyOverrideActive = snap.singStereoOnly

        // Always switch preloaded Dolby Atmos track to Stereo while vocal separation is active;
        // if no stereo track exists, stop vocal separation cleanly rather than feeding Atmos to stereo model.
        if (separationActive && nowDolby && !snap.switching) {
            val hasStereo = snap.availableModes.any { it != Mode.ATMOS }
            val sel = selectionSupplier()
            if (hasStereo && sel != null) {
                runtime.log("检测到预加载的杜比全景声曲目，自动切换至普通立体声音轨以保持人声分离", null)
                val res = sel.setSingStereoOnly(true)
                if (!res.isAccepted()) {
                    deactivateSeparationInternal(
                        reason = res.reason ?: "无法从预加载的杜比全景声切换至立体声，已自动停止人声分离",
                        restoreSelection = true
                    )
                    return
                }
                dolbyOverrideActive = res.snapshot.singStereoOnly
                publishState()
                return
            }
            runtime.log("检测到无立体声音轨的杜比曲目，已自动停止人声分离以保持正常播放", null)
            deactivateSeparationInternal(
                reason = "当前曲目仅提供杜比全景声且无立体声备用轨，已自动停止人声分离",
                restoreSelection = true
            )
            return
        }
        if (wasDolby != nowDolby) {
            publishState()
        }
    }

    fun state(): SingUiState = SingUiState(
        moduleEnabled = moduleEnabled,
        separationActive = separationActive,
        engineReady = audioProcessor.isEngineReady,
        engineLoading = engineLoading,
        dolbyOverrideActive = dolbyOverrideActive,
        currentTrackIsDolby = currentTrackIsDolby,
        backendSummary = when {
            engineLoading -> "正在初始化推理引擎..."
            audioProcessor.isEngineReady && separationActive ->
                "${audioProcessor.activeProviderShort} · 通道：${audioProcessor.activePathLabel}"
            audioProcessor.isEngineReady -> audioProcessor.activeProviderShort
            else -> "未加载模型"
        },
        deviceSummary = deviceProfile.summaryText,
        config = config,
        catalog = modelManager.catalog(),
        downloadProgress = downloadProgress,
        isDownloading = isDownloading,
        isCheckingCatalog = isCheckingCatalog,
        lastMessage = lastMessage,
        lastError = lastError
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

    fun updateConfig(transform: (SingConfig) -> SingConfig, reloadBackend: Boolean = false): String {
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
            if (moduleEnabled && backendDirty) {
                scheduleBackendInit()
            }
            publishState()
            "已保存 Sing 设置"
        } catch (t: Throwable) {
            runtime.log("保存 Sing 配置失败", t)
            "保存设置失败：${t.message ?: "请重试"}"
        }
    }

    fun setVocalVolume(volume: Float) {
        val clamped = SingConfig.clampGain(volume)
        audioProcessor.vocalVolume = clamped
        val next = config.copy(vocalVolume = clamped)
        config = next
        persistQuietly(next)
        publishState()
    }

    fun setAccompanimentVolume(volume: Float) {
        val clamped = SingConfig.clampGain(volume)
        audioProcessor.accompanimentVolume = clamped
        val next = config.copy(accompanimentVolume = clamped)
        config = next
        persistQuietly(next)
        publishState()
    }

    fun setStemVolumes(vocal: Float, accompaniment: Float) {
        val v = SingConfig.clampGain(vocal)
        val a = SingConfig.clampGain(accompaniment)
        audioProcessor.vocalVolume = v
        audioProcessor.accompanimentVolume = a
        val next = config.copy(vocalVolume = v, accompanimentVolume = a)
        config = next
        persistQuietly(next)
        publishState()
    }

    fun toggleSeparationFromUi(enable: Boolean): String {
        val ok = handleSeparationToggle(enable, fromHost = false)
        if (ok) {
            pipelineHooks?.notifyHostSeparationState(enable)
        }
        return if (ok) lastMessage else lastError.ifBlank { "无法切换人声分离状态" }
    }

    @Synchronized
    private fun handleSeparationToggle(enable: Boolean, fromHost: Boolean): Boolean {
        if (!moduleEnabled || closed) {
            lastError = "请先启用「人声分离」模块"
            publishState()
            return false
        }
        if (!enable) {
            if (!separationActive && !audioProcessor.isEnabled && !dolbyOverrideActive) {
                return true
            }
            deactivateSeparationInternal(reason = "已关闭人声分离，恢复原生播放链路", restoreSelection = true)
            return true
        }
        if (separationActive && audioProcessor.isEnabled) {
            return true
        }

        // Validate selected model integrity before activating separation.
        val resolved = resolveConfiguredVersion(config)
        if (resolved == null) {
            lastError = "尚未选择分离模型，请在设置中下载并选择模型"
            showToast(lastError)
            publishState()
            return false
        }
        val (model, version) = resolved
        if (!audioProcessor.isEngineReady) {
            val integrity = modelManager.checkIntegrity(version)
            if (integrity != SingModelIntegrity.READY) {
                lastError = when (integrity) {
                    SingModelIntegrity.MISSING -> "模型 ${model.name} 尚未下载，请先在设置中下载"
                    SingModelIntegrity.SIZE_MISMATCH -> "模型 ${version.fileName} 文件不完整，请重新下载"
                    SingModelIntegrity.CORRUPTED -> "模型 ${version.fileName} SHA-256 校验失败，请重新下载"
                    SingModelIntegrity.READY -> ""
                }
                showToast(lastError)
                publishState()
                return false
            }
            scheduleBackendInit()
            lastError = "正在加载模型 ${model.name}，请稍候数秒后重试"
            showToast(lastError)
            publishState()
            return false
        }

        // Dolby Atmos policy: unconditionally switch Dolby Atmos -> Stereo when starting Sing,
        // and restore original Dolby policy when Sing stops.
        val sel = selectionSupplier()
        if (sel != null) {
            val result = sel.setSingStereoOnly(true)
            if (!result.isAccepted()) {
                lastError = result.reason ?: "无法从杜比全景声切换至立体声，已中止人声分离"
                dolbyOverrideActive = false
                showToast(lastError)
                publishState()
                return false
            }
            dolbyOverrideActive = result.snapshot.singStereoOnly
            if (result.status == PlaybackSession.SwitchResult.Status.APPLIED) {
                lastMessage = result.reason ?: "已从杜比全景声切换至立体声音轨"
                if (fromHost) showToast(lastMessage)
            } else {
                lastMessage = "实时人声分离已开启 (${audioProcessor.activeProviderShort})"
            }
        } else {
            if (currentTrackIsDolby) {
                lastError = "当前正在播放杜比全景声且无法切换至立体声，已中止人声分离"
                showToast(lastError)
                publishState()
                return false
            }
            lastMessage = "实时人声分离已开启 (${audioProcessor.activeProviderShort})"
        }

        lastError = ""
        audioProcessor.vocalVolume = config.vocalVolume
        audioProcessor.accompanimentVolume = config.accompanimentVolume
        separationActive = true
        audioProcessor.isEnabled = true
        SingBadgeState.onSingModeChanged(true)
        runtime.log(
            "Sing 实时人声分离已启动 (provider=${audioProcessor.activeProviderShort}, vocal=${config.vocalVolume}, inst=${config.accompanimentVolume})",
            null
        )
        publishState()
        return true
    }

    @Synchronized
    private fun deactivateSeparationInternal(
        reason: String,
        restoreSelection: Boolean,
        waitReloadMs: Long = 0L,
        immediateBadgeRestore: Boolean = false
    ) {
        separationActive = false
        audioProcessor.isEnabled = false
        if (immediateBadgeRestore) {
            SingBadgeState.resetImmediate()
        } else {
            SingBadgeState.onSingModeChanged(false)
        }
        SingClockSync.reset()
        if (restoreSelection) {
            val sel = selectionSupplier()
            if (sel != null) {
                val res = sel.setSingStereoOnly(false, waitReloadMs)
                dolbyOverrideActive = res.snapshot.singStereoOnly
                if (res.status == PlaybackSession.SwitchResult.Status.APPLIED && !res.reason.isNullOrBlank()) {
                    lastMessage = res.reason
                } else {
                    lastMessage = reason
                }
            } else {
                dolbyOverrideActive = false
                lastMessage = reason
            }
        } else {
            dolbyOverrideActive = false
            lastMessage = reason
        }
        publishState()
    }

    private fun handleNativeSliderChange(rawLevel: Float) {
        val mapped = SingStemMixer.mapNativeSlider(rawLevel, config.twoWaySlider, config.accompanimentVolume)
        audioProcessor.vocalVolume = mapped.vocalGain
        audioProcessor.accompanimentVolume = mapped.accompanimentGain
        val next = config.copy(
            vocalVolume = mapped.vocalGain,
            accompanimentVolume = mapped.accompanimentGain
        )
        config = next
        persistQuietly(next)
        publishState()
    }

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
        if (isDownloading) return
        downloadCancel.set(false)
        isDownloading = true
        lastError = ""
        lastMessage = "准备下载 ${version.fileName}..."
        downloadProgress = SingDownloadProgress(version.fileName, 0L, version.sizeBytes, 0f, "准备下载...")
        publishState()

        downloadExecutor.execute {
            try {
                // 1. Ensure Scheme-A native runtime libraries for this model format are downloaded & verified.
                if (version.isOnnx) {
                    val wantQnn = deviceProfile.supportsQnnHtp &&
                        (config.hardwareTarget == SingConfig.HardwareTarget.AUTO ||
                            config.hardwareTarget == SingConfig.HardwareTarget.NPU)
                    runtimeManager.ensureOnnxReady(requireQnn = wantQnn, cancelFlag = downloadCancel) { stage, frac ->
                        downloadProgress = SingDownloadProgress(version.fileName, 0L, version.sizeBytes, frac * 0.25f, stage)
                        publishState()
                    }
                } else {
                    runtimeManager.ensureDspReady(cancelFlag = downloadCancel) { stage, frac ->
                        downloadProgress = SingDownloadProgress(version.fileName, 0L, version.sizeBytes, frac * 0.20f, stage)
                        publishState()
                    }
                }

                // 2. Download & SHA-256 verify the model weights.
                modelManager.downloadModel(version, downloadCancel) { prog ->
                    downloadProgress = prog.copy(fraction = 0.25f + prog.fraction * 0.75f)
                    publishState()
                }

                isDownloading = false
                downloadProgress = null
                lastError = ""
                lastMessage = "${model.name} (${version.precision.uppercase()}) 下载并校验完成"
                if (autoSelect) {
                    val next = config.copy(selectedModelId = model.id, selectedVersionFile = version.fileName).sanitized()
                    config = next
                    persistQuietly(next)
                    if (moduleEnabled) scheduleBackendInit()
                }
                publishState()
            } catch (t: Throwable) {
                isDownloading = false
                downloadProgress = null
                val cancelled = downloadCancel.get() || (t.message?.contains("取消") == true)
                if (cancelled) {
                    lastMessage = "已取消下载（不影响正常音乐播放）"
                    lastError = ""
                } else {
                    lastError = "下载失败：${t.message ?: t.javaClass.simpleName}（不影响正常音乐播放）"
                    runtime.log("Sing 模型/运行库下载失败", t)
                }
                publishState()
            }
        }
    }

    fun cancelDownload() {
        downloadCancel.set(true)
        lastMessage = "正在取消下载..."
        publishState()
    }

    fun deleteModel(version: SingModelVersion): String {
        val currentSelected = resolveConfiguredVersion(config)?.second?.fileName == version.fileName
        if (currentSelected && separationActive) {
            deactivateSeparationInternal("模型已删除，已停止人声分离", restoreSelection = true)
        }
        val ok = modelManager.deleteModel(version)
        if (currentSelected) {
            releaseBackendQuietly()
        }
        lastMessage = if (ok) "已删除模型文件 ${version.fileName}" else "删除模型文件失败"
        publishState()
        return lastMessage
    }

    fun checkCatalogUpdatesAsync() {
        if (isCheckingCatalog) return
        isCheckingCatalog = true
        lastError = ""
        publishState()
        downloadExecutor.execute {
            try {
                val res = modelManager.refreshCatalog()
                isCheckingCatalog = false
                lastMessage = res.message
                if (res.remoteVersion != config.catalogVersion) {
                    val next = config.copy(catalogVersion = res.remoteVersion)
                    config = next
                    persistQuietly(next)
                }
                publishState()
            } catch (t: Throwable) {
                isCheckingCatalog = false
                lastError = "检查模型目录更新失败：${t.message ?: t.javaClass.simpleName}"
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
            SingModelIntegrity.READY -> "${model.name} (${version.fileName}) SHA-256 校验通过"
            SingModelIntegrity.MISSING -> "模型文件缺失：${version.fileName}"
            SingModelIntegrity.SIZE_MISMATCH -> "模型文件大小异常：${version.fileName}，建议重新下载"
            SingModelIntegrity.CORRUPTED -> "模型文件已损坏（SHA-256 不匹配）：${version.fileName}，请删除后重新下载"
        }
        if (status == SingModelIntegrity.READY) {
            lastMessage = msg
            lastError = ""
        } else {
            lastError = msg
        }
        publishState()
        return msg
    }

    private fun scheduleBackendInit() {
        val gen = initGeneration.incrementAndGet()
        val snapConfig = config
        val resolved = resolveConfiguredVersion(snapConfig)
        if (resolved == null) {
            releaseBackendQuietly()
            engineLoading = false
            publishState()
            return
        }
        val (entry, version) = resolved
        val integrity = modelManager.checkIntegrity(version)
        if (integrity != SingModelIntegrity.READY) {
            releaseBackendQuietly()
            engineLoading = false
            lastError = modelManager.statusDescription(version)
            publishState()
            return
        }

        engineLoading = true
        lastError = ""
        lastMessage = "正在加载 ${entry.name} (${version.precision.uppercase()})..."
        publishState()

        initExecutor.execute {
            if (closed || gen != initGeneration.get()) return@execute
            try {
                val file = modelManager.modelFile(version)
                val backend = backendFactory.createBackend(entry, version, file, snapConfig)
                if (closed || gen != initGeneration.get()) {
                    try { backend.close() } catch (_: Throwable) {}
                    return@execute
                }
                val previous: InferenceBackend?
                synchronized(this) {
                    previous = currentBackend
                    currentBackend = backend
                    audioProcessor.attachBackend(backend)
                }
                if (previous != null && previous !== backend) {
                    try { previous.close() } catch (_: Throwable) {}
                }
                engineLoading = false
                lastError = ""
                lastMessage = "引擎就绪：${backend.shortProviderName}"
                runtime.log("Sing 推理引擎就绪: ${backend.providerName}", null)
                publishState()
            } catch (t: Throwable) {
                engineLoading = false
                lastError = "推理引擎初始化失败：${t.message ?: t.javaClass.simpleName}（不影响正常播放）"
                runtime.log("Sing 推理后端初始化失败", t)
                publishState()
            }
        }
    }

    private fun resolveConfiguredVersion(cfg: SingConfig): Pair<SingModelEntry, SingModelVersion>? {
        val cat = modelManager.catalog()
        if (cfg.selectedModelId.isBlank()) return null
        val entry = cat.findModel(cfg.selectedModelId) ?: return null
        val ver = if (cfg.selectedVersionFile.isNotBlank()) {
            entry.versions.firstOrNull { it.fileName == cfg.selectedVersionFile }
        } else {
            null
        } ?: SingModelCatalog.selectRecommendedVersion(entry, deviceProfile, cfg.hardwareTarget)
        return entry to ver
    }

    private fun hasAnyReadyModel(): Boolean {
        val resolved = resolveConfiguredVersion(config)
        return resolved != null && modelManager.isReady(resolved.second)
    }

    private fun applyConfigToProcessor(cfg: SingConfig) {
        audioProcessor.vocalVolume = cfg.vocalVolume
        audioProcessor.accompanimentVolume = cfg.accompanimentVolume
        audioProcessor.smoothRamp = cfg.smoothVocalRamp
        audioProcessor.preserveSide = cfg.preserveSide
        audioProcessor.ecoMode = cfg.ecoMode
    }

    private fun persistQuietly(cfg: SingConfig) {
        try {
            configStore.write(cfg)
        } catch (t: Throwable) {
            runtime.log("后台持久化 Sing 配置失败", t)
        }
    }

    private fun releaseBackendQuietly() {
        val old: InferenceBackend?
        synchronized(this) {
            audioProcessor.detachBackend()
            old = currentBackend
            currentBackend = null
        }
        if (old != null) {
            try { old.close() } catch (_: Throwable) {}
        }
    }

    private fun showToast(text: String) {
        if (text.isBlank()) return
        val ctx: Context = runtime.application ?: return
        mainHandler.post {
            try {
                Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {}
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        moduleEnabled = false
        downloadCancel.set(true)
        initGeneration.incrementAndGet()
        deactivateSeparationInternal(
            reason = "Sing 模块已停用",
            restoreSelection = true,
            waitReloadMs = 600L,
            immediateBadgeRestore = true
        )
        selectionListener?.let { try { it.close() } catch (_: Throwable) {} }
        selectionListener = null
        pipelineHooks?.let { try { it.close() } catch (_: Throwable) {} }
        pipelineHooks = null
        audioProcessor.release()
        currentBackend?.let { try { it.close() } catch (_: Throwable) {} }
        currentBackend = null
        initExecutor.shutdownNow()
        downloadExecutor.shutdownNow()
        observers.clear()
    }
}
