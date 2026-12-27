/*
 * On-demand native runtime downloader & loader (Scheme A) for AM++ Sing.
 * Reuses upstream Sing for Android v1.2 DSP/MNN native libraries and Maven Central
 * ONNX Runtime / Qualcomm QNN Runtime AARs without bloating the base AM++ plugin ZIP.
 */
package com.excent.audioenhancer

import android.util.Log
import org.francasio.sing.util.NativeEnv
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * Downloads, verifies, extracts, and loads native runtime `.so` libraries on demand into
 * `<cacheDir>/sing_runtime/<abi>/` with read-only (`0555`) permissions (Android 14+ W^X compliant).
 */
class SingRuntimeManager(
    cacheBaseDir: File,
    private val profile: SingDeviceProfile = SingDeviceProfile.detect()
) : AutoCloseable {
    data class RemoteArtifact(
        val id: String,
        val url: String,
        val digestAlgo: String, // All pinned runtime artifacts use SHA-256.
        val expectedDigest: String
    )

    companion object {
        private const val TAG = "AM++_Sing_Runtime"
        private const val UPSTREAM_VERSION = "v1.2"
        private const val ORT_QNN_VERSION = "1.29.0"
        private const val ORT_STD_VERSION = "1.29.0"
        private const val QNN_RUNTIME_VERSION = "2.51.0"
        // A native library cannot be unloaded/replaced safely while any controller
        // or an inference worker may still be using it. Retain leases until process exit.
        private val runtimeLock = Any()
        private val loadedArtifactDirs = HashSet<String>()

        val UPSTREAM_APK_BY_ABI: Map<String, RemoteArtifact> = mapOf(
            "arm64-v8a" to RemoteArtifact(
                id = "sing-dsp-v1.2-arm64",
                url = "https://github.com/22cms/sing-for-android/releases/download/$UPSTREAM_VERSION/app-arm64-v8a-release.apk",
                digestAlgo = "SHA-256",
                expectedDigest = "77b28b55ce21135ccd29d1ca41ca21305c4217f0113b36e2d4acd2d77c3e67de"
            ),
            "armeabi-v7a" to RemoteArtifact(
                id = "sing-dsp-v1.2-arm32",
                url = "https://github.com/22cms/sing-for-android/releases/download/$UPSTREAM_VERSION/app-armeabi-v7a-release.apk",
                digestAlgo = "SHA-256",
                expectedDigest = "d896f519328a43a84cb276125987f56ee74b0336295c60cd5b27386563947154"
            ),
            "x86_64" to RemoteArtifact(
                id = "sing-dsp-v1.2-x86_64",
                url = "https://github.com/22cms/sing-for-android/releases/download/$UPSTREAM_VERSION/app-x86_64-release.apk",
                digestAlgo = "SHA-256",
                expectedDigest = "65e1ad032a574bafcc2e070be339a1c4e01738793b32d78f7568cd464cfd90b0"
            )
        )

        val ORT_QNN_AAR = RemoteArtifact(
            id = "onnxruntime-android-qnn-$ORT_QNN_VERSION",
            url = "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android-qnn/$ORT_QNN_VERSION/onnxruntime-android-qnn-$ORT_QNN_VERSION.aar",
            digestAlgo = "SHA-256",
            expectedDigest = "cc4cfd72a47703aee65d8e6ce7448fa7488e3fff6556f9d6d354ec1687347cfd"
        )

        val ORT_STD_AAR = RemoteArtifact(
            id = "onnxruntime-android-$ORT_STD_VERSION",
            url = "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/$ORT_STD_VERSION/onnxruntime-android-$ORT_STD_VERSION.aar",
            digestAlgo = "SHA-256",
            expectedDigest = "e97540ca78fe36f6fe2013f82843414fb843b6c7681fb04644cba5e1406662dd"
        )

        val QNN_RUNTIME_AAR = RemoteArtifact(
            id = "qnn-runtime-$QNN_RUNTIME_VERSION",
            url = "https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-runtime/$QNN_RUNTIME_VERSION/qnn-runtime-$QNN_RUNTIME_VERSION.aar",
            digestAlgo = "SHA-256",
            expectedDigest = "6388face1d5aa5e8958d745e5a547e92b5bec6fc332dfb1b438b1e17ffa02861"
        )

        private val DSP_LIBS = listOf("libdl_android_stub.so", "libMNN.so", "libsing_dsp.so")
        private val ORT_LIBS = listOf("libonnxruntime.so", "libonnxruntime4j_jni.so")
        private val QNN_CORE_LIBS = listOf(
            "libc++.so", "ld-android.so", "libdl_android.so", "libbase.so",
            "libdmabufheap.so", "libcutils.so", "libvndksupport.so", "libutils.so",
            "libhardware.so", "libhidlbase.so", "libvmmem.so",
            "vendor.qti.hardware.dsp@1.0.so", "libcdsprpc.so",
            "libQnnSystem.so", "libQnnHtp.so", "libQnnHtpPrepare.so"
        )

        @JvmStatic
        fun resolveSupportedAbi(profile: SingDeviceProfile): String {
            for (abi in profile.supportedAbis) {
                if (UPSTREAM_APK_BY_ABI.containsKey(abi)) return abi
            }
            return profile.primaryAbi
        }

        @JvmStatic
        fun computeDigest(file: File, algorithm: String): String {
            val md = MessageDigest.getInstance(algorithm)
            val buf = ByteArray(65536)
            FileInputStream(file).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }

    val abi: String = resolveSupportedAbi(profile)
    val dspDownloadSize: String? get() = when (abi) {
        "arm64-v8a" -> "11.3 MB"
        "armeabi-v7a" -> "9.17 MB"
        "x86_64" -> "11.7 MB"
        else -> null
    }
    val runtimeDir: File = File(File(cacheBaseDir, "sing_runtime"), abi)
    val qnnCacheDir: File = File(cacheBaseDir, "sing_qnn_cache")

    @Volatile private var ortLoaded = false
    @Volatile private var qnnLoaded = false

    private val dspLoader = { loadDspLibraries() }
    private val mnnLoader = { loadMnnLibrary() }

    init {
        synchronized(NativeEnv) {
            NativeEnv.dspLoader = dspLoader
            NativeEnv.mnnLoader = mnnLoader
        }
    }

    override fun close() {
        synchronized(NativeEnv) {
            if (NativeEnv.dspLoader === dspLoader) NativeEnv.dspLoader = null
            if (NativeEnv.mnnLoader === mnnLoader) NativeEnv.mnnLoader = null
        }
    }

    fun artifactDir(artifact: RemoteArtifact): File =
        File(runtimeDir, "${artifact.id}-${artifact.expectedDigest}")
    private fun receipt(artifact: RemoteArtifact, directory: File = artifactDir(artifact)) =
        File(directory, "${artifact.id}.sha256")
    private val dspArtifact get() = UPSTREAM_APK_BY_ABI[abi]
    private val dspDir get() = dspArtifact?.let(::artifactDir) ?: runtimeDir
    val qnnDir get() = artifactDir(QNN_RUNTIME_AAR)
    val qnnCacheRuntimeIdentity get() = "${ortArtifact.id}-${ortArtifact.expectedDigest}-${QNN_RUNTIME_AAR.id}-${QNN_RUNTIME_AAR.expectedDigest}"
    private val ortDir get() = artifactDir(ortArtifact)

    private fun lease(artifact: RemoteArtifact, required: List<String>): File {
        check(verified(artifact, required)) { "运行库未通过完整性校验: ${artifact.id}" }
        return artifactDir(artifact).also { loadedArtifactDirs.add(it.absolutePath) }
    }

    // A cancelled extraction must never look installed. Older caches without a
    // receipt are revalidated by reinstalling once, only after confirmation.
    private fun verified(artifact: RemoteArtifact, required: List<String>,
                         directory: File = artifactDir(artifact)): Boolean = runCatching {
        val entries = receipt(artifact, directory).readLines().associate { it.substringBefore(' ') to it.substringAfter(' ') }
        entries["archive"] == artifact.expectedDigest && required.all { it in entries } &&
            directory.listFiles()?.filter { it.name.endsWith(".so") }?.all { it.name in entries } == true &&
            entries.all { (name, hash) ->
                name == "archive" || (name.endsWith(".so") && name == File(name).name &&
                    File(directory, name).canonicalFile.parentFile == directory.canonicalFile &&
                    SingModelCatalog.validDigest(hash) && computeDigest(File(directory, name), "SHA-256") == hash)
            }
    }.getOrDefault(false)

    fun isDspInstalled(): Boolean = UPSTREAM_APK_BY_ABI[abi]?.let {
        verified(it, listOf("libsing_dsp.so", "libMNN.so"))
    } == true

    private val ortArtifact get() = if (profile.isArm64 && profile.supportsQnnHtp) ORT_QNN_AAR else ORT_STD_AAR

    fun isOnnxInstalled(): Boolean =
        verified(ortArtifact, ORT_LIBS)

    fun isQnnInstalled(): Boolean {
        return profile.supportsQnnHtp && verified(QNN_RUNTIME_AAR, qnnRequired())
    }

    private fun qnnRequired(): List<String> {
        val names = mutableListOf("libQnnHtp.so", "libQnnSystem.so")
        profile.hexagonArch?.let { names.addAll(listOf("libQnnHtp${it}Stub.so", "libQnnHtp${it}Skel.so")) }
        return names
    }

    fun ensureDspReady(
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ) {
        if (!isDspInstalled()) {
            val artifact = UPSTREAM_APK_BY_ABI[abi]
                ?: throw IOException("不支持当前设备架构: $abi")
            downloadAndExtract(
                artifact = artifact,
                entryPrefix = "lib/$abi/",
                wantedNames = DSP_LIBS.toSet(),
                cancelFlag = cancelFlag,
                statusPrefix = "正在下载 DSP 与 MNN 运行库 ($abi)",
                onProgress = onProgress
            )
        }
        if (cancelFlag.get()) throw IOException("下载已取消")
        if (!loadMnnLibrary() || !loadDspLibraries()) {
            throw UnsatisfiedLinkError("无法加载 libsing_dsp.so (${runtimeDir.absolutePath})")
        }
    }

    fun ensureOnnxReady(
        requireQnn: Boolean,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ) {
        ensureDspReady(cancelFlag, onProgress)

        val useQnnBuild = profile.isArm64 && profile.supportsQnnHtp
        if (!isOnnxInstalled()) {
            downloadAndExtract(
                artifact = ortArtifact,
                entryPrefix = "jni/$abi/",
                wantedNames = ORT_LIBS.toSet(),
                cancelFlag = cancelFlag,
                statusPrefix = "正在下载 ONNX Runtime 运行库",
                onProgress = onProgress
            )
        }

        if (requireQnn && useQnnBuild && !isQnnInstalled()) {
            val wanted = LinkedHashSet<String>(QNN_CORE_LIBS)
            val arch = profile.hexagonArch
            if (arch != null) {
                wanted.add("libQnnHtp${arch}Stub.so")
                wanted.add("libQnnHtp${arch}Skel.so")
            }
            downloadAndExtract(
                artifact = QNN_RUNTIME_AAR,
                entryPrefix = "jni/$abi/",
                wantedNames = wanted,
                extraPrefix = "assets/",
                cancelFlag = cancelFlag,
                statusPrefix = "正在下载高通 QNN HTP 运行库 (${arch ?: "Hexagon"})",
                onProgress = onProgress
            )

        }

        if (cancelFlag.get()) throw IOException("下载已取消")
        configureFastRpcPaths()
        if (requireQnn && useQnnBuild && isQnnInstalled()) {
            loadQnnLibraries()
        }
        loadOnnxLibraries()
    }

    fun loadMnnLibrary(): Boolean = synchronized(runtimeLock) {
        val artifact = dspArtifact ?: return@synchronized false
        if (!isDspInstalled()) return@synchronized false
        if (NativeEnv.isMnnLoaded()) return@synchronized true
        return@synchronized try {
            val directory = lease(artifact, listOf("libsing_dsp.so", "libMNN.so"))
            System.load(File(directory, "libMNN.so").absolutePath)
            NativeEnv.markMnnLoaded()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to load libMNN.so: ${t.message}")
            false
        }
    }

    fun loadDspLibraries(): Boolean = synchronized(runtimeLock) {
        val artifact = dspArtifact ?: return@synchronized false
        if (!isDspInstalled()) return@synchronized false
        if (NativeEnv.isDspLoaded()) return@synchronized true
        if (!loadMnnLibrary()) return@synchronized false
        return@synchronized try {
            val directory = lease(artifact, listOf("libsing_dsp.so", "libMNN.so"))
            val stub = File(directory, "libdl_android_stub.so")
            if (stub.isFile) runCatching { System.load(stub.absolutePath) }
            System.load(File(directory, "libsing_dsp.so").absolutePath)
            NativeEnv.markDspLoaded()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load libsing_dsp.so: ${t.message}", t)
            false
        }
    }

    fun loadQnnLibraries(): Boolean {
        if (!isQnnInstalled()) return false
        configureFastRpcPaths()
        return synchronized(runtimeLock) {
            if (!isQnnInstalled()) return@synchronized false
            if (qnnLoaded) return@synchronized true
            val directory = lease(QNN_RUNTIME_AAR, qnnRequired())
            val loadedNames = HashSet<String>()
            for (name in QNN_CORE_LIBS) {
                val candidates = if (name == "libdl_android.so") listOf(
                    File(directory, name), File(dspDir, "libdl_android_stub.so"))
                else listOf(File(directory, name))
                for (f in candidates) {
                    if (!f.isFile) continue
                    if (f.parentFile == dspDir && !isDspInstalled()) continue
                    try {
                        System.load(f.absolutePath)
                        loadedNames.add(name)
                        break
                    } catch (t: Throwable) {
                        Log.w(TAG, "Preload ${f.name} warning: ${t.message}")
                    }
                }
                if (name !in loadedNames && (name == "libcdsprpc.so" || name == "vendor.qti.hardware.dsp@1.0.so")) {
                    runCatching { System.loadLibrary(name.removePrefix("lib").removeSuffix(".so")) }
                }
            }
            profile.hexagonArch?.let { arch ->
                val name = "libQnnHtp${arch}Stub.so"
                runCatching { System.load(File(directory, name).absolutePath) }
                    .onSuccess { loadedNames.add(name) }
            }
            // Dependency preloading can be best-effort (the platform may resolve
            // dependencies itself). Do not publish success for absent required core.
            qnnLoaded = "libQnnHtp.so" in loadedNames && "libQnnSystem.so" in loadedNames &&
                (profile.hexagonArch?.let { "libQnnHtp${it}Stub.so" in loadedNames } ?: true)
            qnnLoaded
        }
    }

    fun loadOnnxLibraries() {
        configureFastRpcPaths()
        synchronized(runtimeLock) {
            check(isOnnxInstalled()) { "ONNX Runtime 未通过完整性校验" }
            if (ortLoaded) return
            val directory = lease(ortArtifact, ORT_LIBS)
            System.setProperty("onnxruntime.native.path", directory.absolutePath)
            System.load(File(directory, "libonnxruntime.so").absolutePath)
            System.load(File(directory, "libonnxruntime4j_jni.so").absolutePath)
            initializeOnnxRuntimeApi()
            ortLoaded = true
        }
    }

    fun configureFastRpcPaths() {
        runtimeDir.mkdirs()
        qnnCacheDir.mkdirs()
        val existingLd = System.getenv("LD_LIBRARY_PATH") ?: ""
        val verifiedPaths = listOfNotNull(
            dspDir.takeIf { isDspInstalled() }, ortDir.takeIf { isOnnxInstalled() },
            qnnDir.takeIf { isQnnInstalled() }).map { it.absolutePath }
        val newLd = (verifiedPaths + existingLd.split(':').filter { it.isNotEmpty() }).distinct().joinToString(":")
        if (newLd != existingLd) NativeEnv.safeSetenv("LD_LIBRARY_PATH", newLd)
        val paths = linkedSetOf(
            qnnDir.absolutePath,
            dspDir.absolutePath,
            "/vendor/lib/rfsa/adsp",
            "/vendor/dsp/cdsp",
            "/system/lib/rfsa/adsp",
            "/system/vendor/lib/rfsa/adsp",
            "/dsp"
        )
        val joined = paths.joinToString(";")
        NativeEnv.safeSetenv("ADSP_LIBRARY_PATH", joined)
        NativeEnv.safeSetenv("DSP_LIBRARY_PATH", joined)
    }

    private fun initializeOnnxRuntimeApi() {
        val cls = Class.forName("ai.onnxruntime.OnnxRuntime", false, SingRuntimeManager::class.java.classLoader)
        synchronized(cls) {
            fun field(name: String) = cls.getDeclaredField(name).apply { isAccessible = true }
            fun method(name: String, vararg args: Class<*>) =
                cls.getDeclaredMethod(name, *args).apply { isAccessible = true }
            val loaded = field("loaded")
            val handleField = field("ortApiHandle")
            val providersField = field("providers")
            val versionField = field("version")
            fun validate(handle: Long, version: String?, providers: Collection<*>?) {
                check(handle != 0L && version == ORT_STD_VERSION && !providers.isNullOrEmpty() &&
                    providers.any { (it as? Enum<*>)?.name == "CPU" }) {
                    "ORT Java/JNI 初始化失败或版本不匹配：$version / $providers"
                }
            }
            try {
                method("init").invoke(null)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                // Upstream's Android load() calls System.loadLibrary before
                // consulting native.path. AM++ may not expose the downloaded
                // cache directory in its ClassLoader's native search path.
                // The two verified absolute-path loads already succeeded above.
                // Only recover a library-search failure; do not hide ABI/provider errors.
                val cause = e.cause
                if (cause !is UnsatisfiedLinkError || cause.message?.contains("onnxruntime4j_jni") != true) throw e
                check(!loaded.getBoolean(null))
                val intType = Int::class.javaPrimitiveType!!
                val longType = Long::class.javaPrimitiveType!!
                val handle = method("initialiseAPIBase", intType).invoke(null, 23) as Long
                check(handle != 0L) { "ORT API 23 不可用" }
                val training = method("initialiseTrainingAPIBase", longType, intType).invoke(null, handle, 23) as Long
                val compile = method("initialiseCompileAPIBase", longType).invoke(null, handle) as Long
                val providers = method("initialiseProviders", longType).invoke(null, handle) as? Collection<*>
                val version = method("initialiseVersion").invoke(null) as? String
                validate(handle, version, providers)
                // Same complete state as pinned upstream init(), publish loaded last.
                handleField.setLong(null, handle)
                field("ortTrainingApiHandle").setLong(null, training)
                field("ortCompileApiHandle").setLong(null, compile)
                field("trainingEnabled").setBoolean(null, training != 0L)
                providersField.set(null, providers)
                versionField.set(null, version)
                loaded.setBoolean(null, true)
            }
            check(loaded.getBoolean(null))
            validate(handleField.getLong(null), versionField.get(null) as? String,
                providersField.get(null) as? Collection<*>)
        }
    }

    private fun downloadAndExtract(
        artifact: RemoteArtifact,
        entryPrefix: String,
        wantedNames: Set<String>,
        extraPrefix: String? = null,
        cancelFlag: AtomicBoolean,
        statusPrefix: String,
        onProgress: (String, Float) -> Unit
    ) {
        runtimeDir.mkdirs()
        val archiveFile = File.createTempFile(artifact.id, ".tmp", runtimeDir)
        val staging = java.nio.file.Files.createTempDirectory(runtimeDir.toPath(), ".runtime-").toFile()
        try {
            downloadFile(artifact.url, archiveFile, cancelFlag) { frac ->
                onProgress(statusPrefix, frac * 0.85f)
            }
            onProgress("正在校验运行库…", 0.90f)
            val actualDigest = computeDigest(archiveFile, artifact.digestAlgo)
            if (!actualDigest.equals(artifact.expectedDigest, ignoreCase = true)) {
                throw IOException("运行库校验失败 (${artifact.id})")
            }
            onProgress("正在安装运行库…", 0.95f)
            val extracted = linkedMapOf("archive" to artifact.expectedDigest)
            ZipFile(archiveFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    if (cancelFlag.get()) throw IOException("下载已取消")
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (!name.startsWith(entryPrefix) && (extraPrefix == null || !name.startsWith(extraPrefix))) continue
                    val baseName = name.substringAfterLast('/')
                    if (baseName !in wantedNames) continue
                    if (baseName in extracted) throw IOException("运行库中存在重复文件: $baseName")
                    val target = File(staging, baseName)
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output, 65536) }
                    }
                    if (!target.setWritable(false, false)) throw IOException("无法保护运行库: $baseName")
                    target.setReadable(true, false)
                    target.setExecutable(true, false)
                    extracted[baseName] = computeDigest(target, "SHA-256")
                }
            }
            if (cancelFlag.get()) throw IOException("下载已取消")
            // Keep upstream's optional libdl_android alias, but include the derived
            // file in the same atomic receipt, never mutate a published runtime.
            if (artifact == QNN_RUNTIME_AAR && "libdl_android.so" !in extracted &&
                isDspInstalled()) {
                val stub = File(dspDir, "libdl_android_stub.so")
                if (stub.isFile) {
                    val alias = File(staging, "libdl_android.so")
                    stub.copyTo(alias)
                    check(alias.setWritable(false, false)) { "无法保护运行库别名" }
                    alias.setReadable(true, false)
                    alias.setExecutable(true, false)
                    extracted[alias.name] = computeDigest(alias, "SHA-256")
                }
            }
            val required = when (artifact) {
                QNN_RUNTIME_AAR -> qnnRequired()
                ORT_QNN_AAR, ORT_STD_AAR -> ORT_LIBS
                else -> listOf("libsing_dsp.so", "libMNN.so")
            }
            receipt(artifact, staging).writeText(extracted.entries.joinToString("\n") { "${it.key} ${it.value}" })
            check(verified(artifact, required, staging)) { "归档 ${artifact.id} 缺少目标架构的完整运行库" }
            synchronized(runtimeLock) {
                if (cancelFlag.get()) throw IOException("下载已取消")
                val destination = artifactDir(artifact)
                if (!verified(artifact, required)) {
                    check(destination.absolutePath !in loadedArtifactDirs) {
                        "运行库正在使用，须重启宿主进程后重装"
                    }
                    if (destination.exists() && !destination.deleteRecursively()) throw IOException("无法清理无效运行库")
                    if (!staging.renameTo(destination)) throw IOException("无法原子安装运行库")
                }
            }
            onProgress("运行库已安装", 1.0f)
        } finally {
            archiveFile.delete()
            staging.deleteRecursively()
        }
    }

    private fun downloadFile(
        urlStr: String,
        dest: File,
        cancelFlag: AtomicBoolean,
        onFraction: (Float) -> Unit
    ) {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < 6) {
            if (cancelFlag.get()) throw IOException("下载已取消")
            val url = URL(currentUrl)
            require(url.protocol == "https" && url.userInfo == null && (url.port == -1 || url.port == 443)) {
                "非法运行库下载地址"
            }
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "AMPlusPlus-AudioEnhancer-Sing/1.0")
            }
            try {
                val code = conn.responseCode
                if (code in 301..308) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("重定向缺少 Location: HTTP $code")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("下载失败 (HTTP $code): $currentUrl")
                }
                val total = conn.contentLengthLong
                var downloaded = 0L
                val buf = ByteArray(65536)
                conn.inputStream.use { input ->
                    FileOutputStream(dest).use { output ->
                        while (true) {
                            if (cancelFlag.get()) throw IOException("下载已取消")
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            if (total > 0L) {
                                onFraction((downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("下载重定向次数过多: $urlStr")
    }
}
