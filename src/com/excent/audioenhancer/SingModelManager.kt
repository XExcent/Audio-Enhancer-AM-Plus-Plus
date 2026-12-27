/*
 * On-demand model resource manager for AM++ Sing.
 * Separates large model weights from the base plugin ZIP, providing progress tracking,
 * cancellation, SHA-256 integrity verification, catalog update discovery, and safe failure handling.
 */
package com.excent.audioenhancer

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

data class SingDownloadProgress(
    val fileName: String,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val fraction: Float,
    val stage: String
)

data class SingCatalogUpdateResult(
    val currentVersion: Int,
    val remoteVersion: Int,
    val hasUpdate: Boolean,
    val snapshot: SingCatalogSnapshot,
    val message: String
)

class SingModelManager(
    dataDirectory: File
) {
    companion object {
        private const val TAG = "AM++_Sing_Models"
    }

    val modelsDir: File = File(dataDirectory, "sing-models")
    private val catalogCacheFile: File = File(modelsDir, "catalog-cache.json")
    private val lfsCacheFile: File = File(modelsDir, "lfs-cache.json")
    private val catalogBundleFile = File(modelsDir, "catalog-bundle.zip")

    @Volatile
    private var cachedCatalog: SingCatalogSnapshot = loadCachedOrBuiltInCatalog()

    fun catalog(): SingCatalogSnapshot = cachedCatalog

    fun modelFile(version: SingModelVersion): File {
        require(SingModelCatalog.validFileName(version.fileName)) { "非法模型文件名" }
        val target = File(modelsDir, version.fileName)
        require(target.canonicalFile.parentFile == modelsDir.canonicalFile) { "非法模型路径" }
        return target
    }

    fun checkIntegrity(version: SingModelVersion): SingModelIntegrity {
        val file = modelFile(version)
        return SingModelCatalog.verifyIntegrity(file, version)
    }

    fun isReady(version: SingModelVersion): Boolean =
        checkIntegrity(version) == SingModelIntegrity.READY

    fun statusDescription(version: SingModelVersion): String = when (checkIntegrity(version)) {
        SingModelIntegrity.READY -> "已下载并校验通过 (${formatMb(version.sizeBytes)})"
        SingModelIntegrity.MISSING -> "未下载 (${formatMb(version.sizeBytes)})"
        SingModelIntegrity.SIZE_MISMATCH -> "文件大小不匹配（可能未下载完整），请重新下载"
        SingModelIntegrity.CORRUPTED -> "SHA-256 校验失败（文件已损坏），请重新下载"
    }

    fun listInstalledFiles(): List<File> =
        modelsDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".onnx", true) ||
                f.name.endsWith(".mnn", true) ||
                f.name.endsWith(".vinet", true))
        }?.sortedBy { it.name } ?: emptyList()

    @Synchronized
    fun deleteModel(version: SingModelVersion): Boolean {
        val file = modelFile(version)
        return !file.exists() || file.delete()
    }

    /**
     * Downloads [version] atomically with progress reporting and mandatory SHA-256 verification.
     * Never corrupts an existing valid file; cleans up temporary files on failure/cancel.
     */
    @Throws(IOException::class)
    @Synchronized
    fun downloadModel(
        version: SingModelVersion,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (SingDownloadProgress) -> Unit = {}
    ): File {
        if (!modelsDir.exists() && !modelsDir.mkdirs() && !modelsDir.isDirectory) {
            throw IOException("无法创建模型目录: ${modelsDir.absolutePath}")
        }
        require(cachedCatalog.models.any { model -> model.versions.any { it == version } &&
            SingModelCatalog.validResolvedModel(model, version) }) { "模型缺少已核验的文件身份或 DSP ABI" }
        val target = modelFile(version)
        if (checkIntegrity(version) == SingModelIntegrity.READY) {
            onProgress(
                SingDownloadProgress(
                    fileName = version.fileName,
                    bytesDownloaded = target.length(),
                    totalBytes = target.length(),
                    fraction = 1.0f,
                    stage = "模型已就绪"
                )
            )
            return target
        }

        val tmp = File.createTempFile("sing-model-", ".tmp", modelsDir)
        try {
            downloadWithRedirects(version.url, tmp, version.sizeBytes, cancelFlag) { done, total ->
                val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                onProgress(
                    SingDownloadProgress(
                        fileName = version.fileName,
                        bytesDownloaded = done,
                        totalBytes = total,
                        fraction = frac * 0.92f,
                        stage = "正在下载模型（${version.shortDisplayTitle}）"
                    )
                )
            }
            if (cancelFlag.get()) throw IOException("下载已取消")
            onProgress(
                SingDownloadProgress(
                    fileName = version.fileName,
                    bytesDownloaded = tmp.length(),
                    totalBytes = version.sizeBytes.takeIf { it > 0L } ?: tmp.length(),
                    fraction = 0.95f,
                    stage = "正在校验模型文件…"
                )
            )
            val integrity = SingModelCatalog.verifyIntegrity(tmp, version)
            if (integrity != SingModelIntegrity.READY) {
                throw IOException(
                    when (integrity) {
                        SingModelIntegrity.SIZE_MISMATCH ->
                            "模型文件大小校验失败：期望 ${version.sizeBytes} B，实际 ${tmp.length()} B"
                        SingModelIntegrity.CORRUPTED ->
                            "模型 SHA-256 校验失败，文件可能损坏或下载被篡改"
                        else -> "模型文件验证失败 ($integrity)"
                    }
                )
            }
            if (cancelFlag.get()) throw IOException("下载已取消")
            if (!tmp.renameTo(target)) {
                throw IOException("无法保存已校验的模型文件: ${target.name}")
            }
            onProgress(
                SingDownloadProgress(
                    fileName = version.fileName,
                    bytesDownloaded = target.length(),
                    totalBytes = target.length(),
                    fraction = 1.0f,
                    stage = "下载并校验完成"
                )
            )
            return target
        } catch (e: IOException) {
            tmp.delete()
            throw e
        } catch (t: Throwable) {
            tmp.delete()
            throw IOException("模型下载失败: ${t.message}", t)
        }
    }

    /**
     * Fetches the latest remote catalog (`models.json` + Git-LFS SHA-256 tree) from HuggingFace.
     */
    @Throws(IOException::class)
    fun refreshCatalog(cancelFlag: AtomicBoolean = AtomicBoolean(false)): SingCatalogUpdateResult {
        val catalogText = fetchText(SingModelCatalog.REMOTE_CATALOG_URL, cancelFlag)
        val lfsText = try {
            fetchText(SingModelCatalog.REMOTE_LFS_TREE_URL, cancelFlag)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to fetch LFS tree metadata, falling back to built-in SHA-256 table: ${t.message}")
            null
        }
        val lfsMap = if (lfsText != null) {
            try {
                SingModelCatalog.parseLfsTreeJson(lfsText)
            } catch (_: Throwable) {
                emptyMap()
            }
        } else {
            emptyMap()
        }
        val parsed = SingModelCatalog.parseCatalogJson(catalogText, lfsMap)
        return acceptCatalog(SingModelCatalog.withSupplemental(parsed), catalogText, lfsText)
    }

    @Synchronized
    fun acceptCatalog(parsed: SingCatalogSnapshot, catalogText: String, lfsText: String?): SingCatalogUpdateResult {
        val currentVersion = cachedCatalog.version
        if (parsed.version < currentVersion) {
            return SingCatalogUpdateResult(currentVersion, parsed.version, false, cachedCatalog,
                "远端目录版本较旧，已保留本地模型目录 v$currentVersion")
        }
        if (!SingModelCatalog.validCatalogReplacement(cachedCatalog, parsed)) {
            throw IOException("远端模型目录缺失或 ABI 不兼容，已保留完整目录")
        }
        modelsDir.mkdirs()
        try {
            val tmp = File.createTempFile("catalog-", ".zip", modelsDir)
            try {
                java.util.zip.ZipOutputStream(FileOutputStream(tmp)).use { out ->
                    out.putNextEntry(java.util.zip.ZipEntry("catalog.json"))
                    out.write(catalogText.toByteArray(Charsets.UTF_8))
                    out.closeEntry()
                    if (lfsText != null) {
                        out.putNextEntry(java.util.zip.ZipEntry("lfs.json"))
                        out.write(lfsText.toByteArray(Charsets.UTF_8))
                        out.closeEntry()
                    }
                }
                if (!tmp.renameTo(catalogBundleFile)) throw IOException("无法保存模型目录")
            } finally { tmp.delete() }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to persist cached catalog: ${t.message}")
        }
        cachedCatalog = parsed
        val hasUpdate = parsed.version > currentVersion
        val msg = if (hasUpdate) {
            "发现新版本模型目录 v${parsed.version}（原 v$currentVersion），共 ${parsed.models.size} 个模型"
        } else {
            "模型目录已是最新 (v${parsed.version})，共 ${parsed.models.size} 个模型"
        }
        return SingCatalogUpdateResult(currentVersion, parsed.version, hasUpdate, parsed, msg)
    }

    private fun loadCachedOrBuiltInCatalog(): SingCatalogSnapshot {
        return try {
            if (catalogBundleFile.isFile) {
                java.util.zip.ZipFile(catalogBundleFile).use { zip ->
                    val catalogEntry = zip.getEntry("catalog.json") ?: throw IOException("目录缓存缺失")
                    val lfsEntry = zip.getEntry("lfs.json")
                    val catalogText = zip.getInputStream(catalogEntry).bufferedReader().use { it.readText() }
                    val lfsMap = lfsEntry?.let {
                        SingModelCatalog.parseLfsTreeJson(zip.getInputStream(it).bufferedReader().use { reader -> reader.readText() })
                    } ?: emptyMap()
                    val parsed = SingModelCatalog.withSupplemental(SingModelCatalog.parseCatalogJson(catalogText, lfsMap))
                    if (SingModelCatalog.validCatalogReplacement(SingModelCatalog.builtInCatalog(), parsed)) return parsed
                }
            } else if (catalogCacheFile.isFile) {
                val lfs = if (lfsCacheFile.isFile) {
                    try {
                        SingModelCatalog.parseLfsTreeJson(lfsCacheFile.readText(Charsets.UTF_8))
                    } catch (_: Throwable) {
                        emptyMap()
                    }
                } else {
                    emptyMap()
                }
                val parsed = SingModelCatalog.withSupplemental(SingModelCatalog.parseCatalogJson(catalogCacheFile.readText(Charsets.UTF_8), lfs))
                if (SingModelCatalog.validCatalogReplacement(SingModelCatalog.builtInCatalog(), parsed)) {
                    return parsed
                }
            }
            SingModelCatalog.builtInCatalog()
        } catch (_: Throwable) {
            SingModelCatalog.builtInCatalog()
        }
    }

    private fun fetchText(urlStr: String, cancelFlag: AtomicBoolean): String {
        val tmp = File.createTempFile("sing_cat_", ".tmp", modelsDir.apply { mkdirs() })
        try {
            downloadWithRedirects(urlStr, tmp, -1L, cancelFlag) { _, _ -> }
            return tmp.readText(Charsets.UTF_8)
        } finally {
            tmp.delete()
        }
    }

    private fun downloadWithRedirects(
        urlStr: String,
        dest: File,
        expectedSize: Long,
        cancelFlag: AtomicBoolean,
        onBytes: (Long, Long) -> Unit
    ) {
        val release = SingModelCatalog.isUvrRelease(urlStr)
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < 6) {
            if (cancelFlag.get()) throw IOException("下载已取消")
            val url = URL(currentUrl)
            val host = url.host.lowercase(java.util.Locale.ROOT)
            val trusted = if (release) {
                currentUrl == urlStr || host == "release-assets.githubusercontent.com"
            } else {
                host == "huggingface.co" || host.endsWith(".huggingface.co") ||
                    host == "hf.co" || host.endsWith(".hf.co")
            }
            require(trusted && url.protocol == "https" && url.userInfo == null && (url.port == -1 || url.port == 443)) { "不受信任的模型下载来源" }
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
                        ?: throw IOException("下载重定向缺少 Location (HTTP $code)")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("服务器返回错误 HTTP $code")
                }
                val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSize
                var downloaded = 0L
                val buf = ByteArray(65536)
                var lastReportMs = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(dest).use { output ->
                        while (true) {
                            if (cancelFlag.get()) throw IOException("下载已取消")
                            val n = input.read(buf)
                            if (n <= 0) break
                            val maxBytes = if (expectedSize > 0L) expectedSize else 8L * 1024 * 1024
                            if (downloaded + n > maxBytes) throw IOException("下载超出预期大小")
                            output.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 80L || (total > 0L && downloaded >= total)) {
                                lastReportMs = now
                                onBytes(downloaded, total)
                            }
                        }
                    }
                }
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("下载重定向次数过多")
    }

    private fun formatMb(bytes: Long): String =
        if (bytes <= 0L) "未知大小" else String.format("%.1f MB", bytes / 1_000_000.0)
}
