package com.excent.audioenhancer.atmos

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Disk cache of the encrypted assets the module downloaded, least recently used first.
 *
 * Only ciphertext is kept: a content key lives in memory for as long as a track plays
 * and is requested again on every playback, so a hit saves the download, never the
 * licence. A cached asset is trusted only after the decrypted samples turn out to be
 * E-AC-3; anything else is dropped and downloaded again.
 */
internal class AtmosTrackCache(private val directory: File, private val limitBytes: () -> Long) {

    var onSizeChanged: ((Long) -> Unit)? = null

    @Synchronized
    fun get(trackId: String): ByteArray? {
        val file = file(trackId)
        if (!file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        file.setLastModified(System.currentTimeMillis())
        return bytes
    }

    /** Whether the asset of [trackId] is cached. Unlike [get] it reads nothing and waits for no writer. */
    fun has(trackId: String): Boolean = file(trackId).isFile

    @Synchronized
    @Throws(IOException::class)
    fun put(trackId: String, bytes: ByteArray) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建音轨缓存目录")
        val file = file(trackId)
        val staging = File.createTempFile("track-", ".tmp", directory)
        try {
            staging.writeBytes(bytes)
            java.nio.file.Files.move(staging.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            staging.delete()
        }
        trim()
    }

    /**
     * Receives an asset while it is being downloaded. Nothing is cached until
     * [Writer.commit]; a writer that is only closed leaves no trace.
     */
    @Throws(IOException::class)
    @Synchronized
    fun writer(trackId: String): Writer {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建音轨缓存目录")
        discardAbandoned()
        return Writer(File.createTempFile("track-", PART, directory), file(trackId))
    }

    @Synchronized
    fun remove(trackId: String) {
        if (file(trackId).delete()) onSizeChanged?.invoke(sizeBytes())
    }

    // Clearing also invalidates open writers on platforms that cannot unlink open files.
    private var epoch = 0L

    @Synchronized
    fun clear() {
        epoch++
        directory.listFiles()?.filter { it.name.startsWith(PREFIX) }?.forEach { it.delete() }
        onSizeChanged?.invoke(sizeBytes())
    }

    @Synchronized
    fun sizeBytes(): Long = entries().sumOf { it.length() }

    inner class Writer internal constructor(private val staging: File, private val target: File) : Closeable {
        private val output = FileOutputStream(staging)
        private var committed = false
        private val openedAt = epoch

        fun write(bytes: ByteArray, offset: Int, length: Int) {
            output.write(bytes, offset, length)
        }

        /** Caches everything written so far. */
        @Throws(IOException::class)
        fun commit() {
            output.close()
            synchronized(this@AtmosTrackCache) {
                if (openedAt != epoch) {
                    staging.delete()
                    return
                }
                java.nio.file.Files.move(staging.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                committed = true
                trim()
            }
        }

        /** Discards what was written, unless it was committed. */
        override fun close() {
            runCatching { output.close() }
            if (!committed) staging.delete()
        }
    }

    private fun file(trackId: String): File {
        require(trackId.all { it.isDigit() }) { "曲目 ID 必须是数字" }
        return File(directory, PREFIX + trackId + SUFFIX)
    }

    private fun entries(): List<File> = directory.listFiles()?.filter { it.name.startsWith(PREFIX) && it.name.endsWith(SUFFIX) }.orEmpty()

    /** Parts of downloads a former process did not finish. */
    private fun discardAbandoned() {
        val hourAgo = System.currentTimeMillis() - 3_600_000L
        directory.listFiles()
            ?.filter { it.name.startsWith(PREFIX) && it.name.endsWith(PART) && it.lastModified() < hourAgo }
            ?.forEach { it.delete() }
    }

    private fun trim() {
        var total = sizeBytes()
        val limit = limitBytes()
        for (stale in entries().sortedBy { it.lastModified() }) {
            if (total <= limit) break
            val bytes = stale.length()
            if (stale.delete()) total -= bytes
        }
        onSizeChanged?.invoke(total)
    }

    private companion object {
        const val PREFIX = "track-"
        const val SUFFIX = ".enc"
        const val PART = ".part"
    }
}
