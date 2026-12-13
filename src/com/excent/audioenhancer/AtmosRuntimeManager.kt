package com.excent.audioenhancer

import com.excent.audioenhancer.atmos.OpenJocDecoder
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * ELF checks for a native library that will be loaded from app data.
 *
 * Returns null when the file is a little-endian AArch64 shared object with
 * every PT_LOAD segment aligned to 16 KiB, otherwise a short reason. Pure
 * (reads through [readAt]) so the rule is unit-testable on a JDK.
 */
internal object AtmosElf {
    const val REQUIRED_PAGE_ALIGN = 16384L
    private const val EM_AARCH64 = 183
    private const val ET_DYN = 3
    private const val PT_LOAD = 1L

    fun verify(fileSize: Long, readAt: (offset: Long, length: Int) -> ByteArray): String? {
        val header = readAt(0, 64)
        if (header.size < 64) return "文件过小"
        fun u16(offset: Int) = ((header[offset].toInt() and 0xFF) or ((header[offset + 1].toInt() and 0xFF) shl 8))
        fun u64(offset: Int): Long {
            var value = 0L
            for (index in 7 downTo 0) value = (value shl 8) or (header[offset + index].toLong() and 0xFF)
            return value
        }
        if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() || header[2] != 'L'.code.toByte() ||
            header[3] != 'F'.code.toByte()
        ) return "不是 ELF 文件"
        if (header[4] != 2.toByte()) return "不是 64 位 ELF"
        if (header[5] != 1.toByte()) return "不是小端 ELF"
        if (u16(16) != ET_DYN) return "不是共享对象"
        if (u16(18) != EM_AARCH64) return "不是 arm64"
        val phoff = u64(32)
        val entrySize = u16(54)
        val count = u16(56)
        if (entrySize < 56 || count == 0) return "缺少程序头表"
        val tableBytes = entrySize.toLong() * count
        if (phoff < 64 || tableBytes > 4 * 1024 * 1024 || phoff > fileSize - tableBytes) return "程序头表越界"
        val table = readAt(phoff, tableBytes.toInt())
        if (table.size != entrySize * count) return "程序头表读取失败"
        var loads = 0
        for (index in 0 until count) {
            val base = index * entrySize
            var kind = 0L
            for (byte in 3 downTo 0) kind = (kind shl 8) or (table[base + byte].toLong() and 0xFF)
            if (kind != PT_LOAD) continue
            loads++
            var align = 0L
            for (byte in 7 downTo 0) align = (align shl 8) or (table[base + 48 + byte].toLong() and 0xFF)
            if (align < REQUIRED_PAGE_ALIGN || (align and (align - 1)) != 0L) {
                return "PT_LOAD 段对齐为 $align，低于 16 KiB"
            }
        }
        return if (loads == 0) "没有 PT_LOAD 段" else null
    }

    fun verify(file: File): String? {
        RandomAccessFile(file, "r").use { handle ->
            return verify(handle.length()) { offset, length ->
                val buffer = ByteArray(length)
                handle.seek(offset)
                var done = 0
                while (done < length) {
                    val read = handle.read(buffer, done, length - done)
                    if (read < 0) break
                    done += read
                }
                if (done == length) buffer else buffer.copyOf(done)
            }
        }
    }
}

/**
 * Installs the runtime pack the project keeps in the `runtime/` directory of its repository
 * on GitHub (or from a ZIP the user picked) into the app's cache directory and loads it.
 * Blocking; call on a worker.
 *
 * The pack holds the two arm64-v8a libraries of the module. Each is checked against its
 * pinned SHA-256 the first time it is used in a process; later checks compare length and
 * modification time, so the takeover controller may poll [isInstalled] without hashing
 * 43 MiB every time.
 */
internal class AtmosRuntimeManager(cacheBaseDir: File) {
    companion object {
        const val RUNTIME_VERSION = "1"
        const val RUNTIME_ASSET = "atmos-runtime-1-arm64-v8a.zip"
        /**
         * The pack under `runtime/` of the repository, at the tag that first shipped it: a tag
         * stays where it is, the tip of a branch does not. Every version names its own file, so
         * a later runtime never replaces what an older plugin asks for.
         */
        const val RUNTIME_URL =
            "https://github.com/XExcent/Audio-Enhancer-AM-Plus-Plus/raw/v1.3.1/runtime/$RUNTIME_ASSET"

        /** Pinned by `native/build_android.py --pin`. */
        const val RUNTIME_SHA256 = "cc7d9451e2d3fe1b5e8d5c6f39e00b822f70fc9a8efe5cca3d719f0f2d20dc8d"
        const val RUNTIME_SIZE_BYTES = 31811568L

        /** `arm64-v8a/libopenjoc_jni.so`: OpenJOC C ABI and its JNI shim (chyinan/OpenJOC, Apache-2.0). */
        const val OPENJOC_LIBRARY = "libopenjoc_jni.so"
        const val OPENJOC_SHA256 = "d363e33da1cd11ad337dfb3b5036116713d48d64a0013373fb3ce8cc4d7b2575"

        /** `arm64-v8a/libamdl_jni.so`: Widevine licence exchange and sample decryption (Kyant0/AMDL, GPL-3.0). */
        const val AMDL_LIBRARY = "libamdl_jni.so"
        const val AMDL_SHA256 = "b2c3c26928e87775c32665daf1e0477972d778ffc338fb394d768e0416f025ad"

        private val LIBRARIES = listOf(OPENJOC_LIBRARY to OPENJOC_SHA256, AMDL_LIBRARY to AMDL_SHA256)
    }

    private val base = File(cacheBaseDir, "atmos_runtime")
    private val directory = File(base, "$RUNTIME_VERSION-${RUNTIME_SHA256.take(16)}")

    /** Per library, the length and modification time of the content whose digest matched in this process. */
    private val verified = HashMap<String, Long>()
    private var loaded = false

    @Volatile
    private var connectionInUse: Pair<AtomicBoolean, HttpURLConnection>? = null

    /** True when every library is present and matched its pinned digest. */
    fun isInstalled(): Boolean = LIBRARIES.all { (name, hash) -> verified(name, hash) }

    private fun verified(name: String, hash: String): Boolean = synchronized(verified) {
        val file = File(directory, name)
        if (!file.isFile || file.length() == 0L) return false
        val stamp = file.length() * 31 + file.lastModified()
        if (verified[name] == stamp) return true
        val matches = runCatching { computeSha256(file) == hash }.getOrDefault(false)
        if (matches) verified[name] = stamp
        return matches
    }

    fun cancelDownload(cancel: AtomicBoolean) {
        connectionInUse?.takeIf { it.first === cancel }?.second?.disconnect()
    }

    fun download(cancel: AtomicBoolean, progress: (Int) -> Unit) {
        var url = URL(RUNTIME_URL)
        repeat(7) {
            check(!cancel.get())
            require(url.protocol == "https")
            val connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 15_000
                instanceFollowRedirects = false
            }
            try {
                connectionInUse = cancel to connection
                check(!cancel.get())
                when (val code = connection.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: error("下载地址无效")
                        url = URL(url, location)
                    }
                    200 -> {
                        connection.inputStream.use { install(it, cancel, progress) }
                        return
                    }
                    else -> error("下载失败（HTTP $code），可选择本地运行库 ZIP")
                }
            } finally {
                connectionInUse = null
                connection.disconnect()
            }
        }
        error("下载重定向过多")
    }

    @Throws(IOException::class)
    fun install(input: InputStream, cancel: AtomicBoolean, progress: (Int) -> Unit) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建运行库目录")
        val archive = File.createTempFile("runtime-", ".zip", directory)
        try {
            var size = 0L
            var last = -1
            archive.outputStream().use { output ->
                val buffer = ByteArray(65536)
                while (!cancel.get()) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(n > 0) { "读取运行库失败" }
                    size += n
                    check(size <= RUNTIME_SIZE_BYTES) { "运行库文件过大，请选择 $RUNTIME_ASSET" }
                    output.write(buffer, 0, n)
                    val percent = (size * 100 / RUNTIME_SIZE_BYTES).toInt()
                    if (percent != last) progress(percent)
                    last = percent
                }
            }
            check(!cancel.get())
            check(size == RUNTIME_SIZE_BYTES && computeSha256(archive) == RUNTIME_SHA256) {
                "运行库校验失败，请选择 $RUNTIME_ASSET"
            }
            ZipFile(archive).use { zip ->
                for ((name, hash) in LIBRARIES) {
                    val temp = File.createTempFile("library-", ".so", directory)
                    try {
                        val entry = zip.getEntry("arm64-v8a/$name") ?: error("运行库缺少 $name")
                        zip.getInputStream(entry).use { source -> temp.outputStream().use { source.copyTo(it, 65536) } }
                        check(computeSha256(temp) == hash) { "$name 校验失败" }
                        AtmosElf.verify(temp)?.let { error(it) }
                        check(temp.setReadOnly() && temp.setExecutable(true, true)) { "无法设置运行库权限" }
                        check(!cancel.get())
                        val target = File(directory, name)
                        // Windows refuses to replace a read-only file; Android does not care.
                        if (target.exists()) check(target.setWritable(true)) { "无法替换 $name" }
                        java.nio.file.Files.move(temp.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        temp.delete()
                    }
                }
            }
            prune()
        } finally {
            archive.delete()
        }
    }

    /** Packs of earlier layouts stay in the cache until a new pack is installed. */
    private fun prune() {
        base.listFiles()?.filter { it.isDirectory && it != directory }?.forEach { leftover ->
            leftover.listFiles()?.forEach { it.delete() }
            leftover.delete()
        }
    }

    @Synchronized
    fun load() {
        if (loaded) return
        check(isInstalled()) { "请重新安装运行库" }
        for ((name, _) in LIBRARIES) System.load(File(directory, name).absolutePath)
        val (major, minor) = OpenJocDecoder.abiVersion()
        check(major == 1 && minor >= 7) { "不兼容的 OpenJOC ABI $major.$minor" }
        loaded = true
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
