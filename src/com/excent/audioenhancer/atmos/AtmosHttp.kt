package com.excent.audioenhancer.atmos

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

internal class AtmosHttpResponse(val code: Int, val body: ByteArray) {
    val isOk: Boolean get() = code in 200..299
}

/**
 * A response body read while it arrives. [close] is safe from any thread and ends a
 * read that is blocked, which is how a cancelled download gives up at once.
 */
internal class AtmosHttpStream internal constructor(
    val code: Int,
    private val connection: HttpURLConnection,
    private val body: InputStream?,
    /** Bytes the server announced, or -1 when it did not. */
    val length: Long,
    private val limit: Long,
    private val isCancelled: () -> Boolean,
) : Closeable {
    val isOk: Boolean get() = code in 200..299

    /** Bytes handed out so far. */
    var received: Long = 0
        private set

    @Volatile
    private var closed = false

    /** True once the body was read to its end: its connection may serve the next request. */
    @Volatile
    private var consumed = false

    /** Reads into [buffer] at [offset] and returns the count, or -1 at the end. */
    @Throws(IOException::class)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val input = body ?: return -1
        if (closed || isCancelled()) throw IOException("已取消")
        val read = input.read(buffer, offset, length)
        if (read < 0) consumed = true
        if (read > 0) {
            received += read
            if (received > limit) throw IOException("响应体超过大小上限")
        }
        return read
    }

    /**
     * From any thread, and without waiting for the server. A body that was read to its
     * end gives its connection back for reuse. Any other is dropped where it stands:
     * closing it first would only hand what is left to the platform's keep-alive
     * cleanup, which goes on reading it. [HttpURLConnection.disconnect] also ends a read
     * that is blocked in the receiving thread.
     */
    override fun close() {
        if (closed) return
        closed = true
        if (consumed) runCatching { body?.close() } else runCatching { connection.disconnect() }
    }
}

/**
 * Blocking HTTP helper for the data layer. Mirrors the download rules of
 * SingRuntimeManager (bounded manual redirects, per-read cancellation) with the
 * AMDL request headers. Only ever called from an Atmos worker thread.
 */
internal class AtmosHttp(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 20_000,
    private val maxBytes: Long = 256L * 1024L * 1024L,
    private val isCancelled: () -> Boolean = { false },
) {
    @Throws(IOException::class)
    fun get(url: String, headers: Map<String, String>): AtmosHttpResponse =
        send(url, headers, null).use { response -> AtmosHttpResponse(response.code, readAll(response)) }

    @Throws(IOException::class)
    fun post(url: String, headers: Map<String, String>, contentType: String, body: ByteArray): AtmosHttpResponse =
        send(url, headers, contentType to body).use { response -> AtmosHttpResponse(response.code, readAll(response)) }

    /** Opens a GET response to be read while it arrives; the caller closes it. */
    @Throws(IOException::class)
    fun open(url: String, headers: Map<String, String>): AtmosHttpStream = send(url, headers, null)

    private fun send(
        startUrl: String,
        headers: Map<String, String>,
        payload: Pair<String, ByteArray>?,
    ): AtmosHttpStream {
        var current = startUrl
        var currentPayload = payload
        repeat(MAX_REDIRECTS + 1) {
            if (isCancelled()) throw IOException("已取消")
            val connection = URL(current).openConnection() as HttpURLConnection
            var handed = false
            try {
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                connection.instanceFollowRedirects = false
                connection.requestMethod = if (currentPayload == null) "GET" else "POST"
                for ((name, value) in headers) connection.setRequestProperty(name, value)
                currentPayload?.let { (type, bytes) ->
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(bytes.size)
                    connection.setRequestProperty("Content-Type", type)
                    connection.outputStream.use { it.write(bytes) }
                }
                val code = connection.responseCode
                if (code in 301..308) {
                    val location = connection.getHeaderField("Location") ?: throw IOException("重定向缺少 Location")
                    current = URL(URL(current), location).toString()
                    currentPayload = null
                    return@repeat
                }
                val ok = code in 200..299
                val response = AtmosHttpStream(
                    code,
                    connection,
                    (if (ok) connection.inputStream else connection.errorStream),
                    connection.getHeaderFieldLong("Content-Length", -1L),
                    if (ok) maxBytes else ERROR_BODY_LIMIT,
                    isCancelled,
                )
                handed = true
                return response
            } finally {
                if (!handed) connection.disconnect()
            }
        }
        throw IOException("重定向次数过多: $startUrl")
    }

    private fun readAll(response: AtmosHttpStream): ByteArray {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val read = response.read(chunk, 0, chunk.size)
            if (read < 0) break
            buffer.write(chunk, 0, read)
        }
        return buffer.toByteArray()
    }

    companion object {
        private const val MAX_REDIRECTS = 6
        private const val ERROR_BODY_LIMIT = 64L * 1024L

        /** Of a failed request: the start of its body, for the error message. */
        fun hint(response: AtmosHttpStream, bytes: ByteArray): String {
            val snippet = String(bytes, Charsets.UTF_8).trim().take(160)
            return if (snippet.isEmpty() || snippet[0] == '<') "" else "：$snippet"
        }
    }
}
