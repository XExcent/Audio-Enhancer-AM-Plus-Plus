package com.excent.audioenhancer.atmos

import java.io.IOException
import java.util.Base64
import java.util.Collections

/** The two tokens AMDL sends for web playback; never logged or persisted in clear. */
internal class AtmosCredentials(val developerToken: String, val mediaUserToken: String) {
    val isComplete: Boolean get() = developerToken.isNotBlank() && mediaUserToken.isNotBlank()
}

internal data class AtmosEndpoints(
    val assets: String = "https://amp-api.music.apple.com/v1/play/assets",
    val license: String = "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense",
    val origin: String = "https://music.apple.com",
)

/** Turns a Widevine PSSH into a content key; `post` delivers the license challenge. */
internal fun interface LicenseExchange {
    fun contentKey(key: WidevineKey, trackId: String, post: (challenge: ByteArray) -> ByteArray): ByteArray
}

/** Real exchange through the AMDL-derived native CDM. */
internal object WidevineLicenseExchange : LicenseExchange {
    override fun contentKey(key: WidevineKey, trackId: String, post: (challenge: ByteArray) -> ByteArray): ByteArray {
        val cdm = AmdlBridge.createCdm()
        try {
            val (challenge, request) = AmdlBridge.licenseChallenge(cdm, key.pssh)
            return try {
                AmdlBridge.contentKey(request, post(challenge))
            } finally {
                AmdlBridge.releaseLicenseRequest(request)
            }
        } finally {
            AmdlBridge.releaseCdm(cdm)
        }
    }
}

/** A resolved Atmos asset, complete, together with what was observed on the way. */
internal class ResolvedAtmos(val trackId: String, val track: AtmosSource, val stages: List<String>)

/**
 * Data layer of the Atmos module: track id in, decrypted E-AC-3 JOC samples out.
 *
 * The request sequence is the one `AmApi.getM4a` (Kyant0/AMDL) performs:
 * play assets -> master playlist -> Atmos variant playlist -> Widevine license
 * -> whole-file asset -> per-sample decryption. The asset is received as a stream
 * and every sample is handed out as soon as it has arrived, so playback starts long
 * before the whole asset is in. Nothing downloads an asset as a whole first, the
 * track after the one playing included: it is [open]ed too and handed over as it is.
 * Pure JVM: no Android class is touched, so the flow runs unchanged in desktop checks
 * against a local server.
 */
internal class AppleMusicAtmosClient(
    private val credentials: AtmosCredentials,
    private val userAgent: String? = null,
    private val http: AtmosHttp = AtmosHttp(),
    private val endpoints: AtmosEndpoints = AtmosEndpoints(),
    private val licenseExchange: LicenseExchange = WidevineLicenseExchange,
    private val decryptor: (contentKey: ByteArray, encrypted: ByteArray) -> AtmosTrack = AmdlBridge::decryptTrack,
    /** Optional cache of the encrypted assets: a hit skips the download, never the licence. */
    private val assetCache: AtmosTrackCache? = null,
    /** Decrypts an asset while it arrives; the default waits for the whole asset. */
    private val streamDecryptor: (contentKey: ByteArray) -> AtmosStreamDecryptor = { key -> BufferingStreamDecryptor(key, decryptor) },
) {
    /** A Widevine key of a variant playlist together with the URL of the asset it protects. */
    private class Located(val key: WidevineKey, val assetUrl: String)

    /**
     * Starts receiving [trackId] on a thread of its own and returns at once. The stream
     * reports its progress, its end and its failure; the thread stops when the stream is
     * closed or its requests are cancelled. [onStage] receives short progress labels, on
     * that thread. Only a track id that cannot be requested throws here; every other
     * failure goes to the stream.
     */
    fun open(trackId: String, onStage: (String) -> Unit = {}): AtmosTrackStream {
        require(trackId.all { it.isDigit() }) { "曲目 ID 必须是数字" }
        val stream = AtmosTrackStream(trackId)
        val worker = Thread({ receive(trackId, stream, onStage) }, "AM++_AtmosFetch")
        worker.isDaemon = true
        worker.priority = Thread.NORM_PRIORITY + 1
        worker.start()
        return stream
    }

    /**
     * Resolves [trackId] to the whole decrypted track. Throws [AtmosUnavailableException]
     * when the track has no Atmos rendition (normal fallback) and [IOException] for
     * every other failure. [onStage] receives short progress labels, on another thread.
     */
    @Throws(IOException::class)
    fun resolve(trackId: String, onStage: (String) -> Unit = {}): ResolvedAtmos {
        val stages = Collections.synchronizedList(ArrayList<String>())
        val stream = open(trackId, onStage = { stages.add(it); onStage(it) })
        stream.awaitEnd()
        val problem = stream.failure
        when {
            problem is Exception -> throw problem
            problem != null -> throw IOException(TakeoverMachine.describe(problem), problem)
        }
        return ResolvedAtmos(trackId, stream, stages.toList())
    }

    /** The thread of a stream: locate, licence, then receive and decrypt. Whatever fails here goes to the stream. */
    private fun receive(trackId: String, stream: AtmosTrackStream, onStage: (String) -> Unit) {
        var response: AtmosHttpStream? = null
        var decrypter: AtmosStreamDecryptor? = null
        var writer: AtmosTrackCache.Writer? = null
        try {
            val headers = headers()
            val located = locate(trackId, headers, onStage)
            var cached = assetCache?.get(trackId)
            // The asset connection opens before the licence round trip, so the first
            // bytes travel while the licence is being requested.
            if (cached == null) response = openAsset(located.assetUrl, headers, stream)

            onStage("申请许可")
            val contentKey = try {
                licenseExchange.contentKey(located.key, trackId) { challenge -> postLicense(challenge, located.key.uri, trackId, headers) }
            } catch (failure: AtmosNativeException) {
                throw IOException(failure.message ?: "许可申请失败", failure)
            }

            onStage("下载并解密")
            try {
                if (cached != null) {
                    // AES-CTR cannot fail by itself, so a cache entry that does not decrypt to
                    // E-AC-3 is stale or damaged: drop it and download the asset again.
                    val hit = runCatching { decryptor(contentKey.copyOf(), cached) }.getOrNull()
                    if (hit != null && hit.looksLikeEc3) {
                        stream.append(hit.payload, 0, hit.frameSizes, hit.frameCount)
                    } else {
                        assetCache?.remove(trackId)
                        cached = null
                    }
                }
                if (cached == null) {
                    val body = response ?: openAsset(located.assetUrl, headers, stream).also { response = it }
                    // A cache that cannot be written must not cost the playback.
                    writer = runCatching { assetCache?.writer(trackId) }.getOrNull()
                    decrypter = streamDecryptor(contentKey.copyOf())
                    receiveAsset(body, stream, decrypter, writer)
                }
            } finally {
                contentKey.fill(0)
            }
            stream.finish()
        } catch (failure: Throwable) {
            stream.fail(failure)
        } finally {
            runCatching { decrypter?.close() }
            runCatching { writer?.close() }
            response?.let {
                runCatching { it.close() }
                stream.detach(it)
            }
        }
    }

    /** Reads the asset as it arrives: the ciphertext goes to the cache, the samples to the stream. */
    private fun receiveAsset(response: AtmosHttpStream, stream: AtmosTrackStream, decrypter: AtmosStreamDecryptor, writer: AtmosTrackCache.Writer?) {
        if (!response.isOk) throw IOException("下载音轨失败 (HTTP ${response.code})${AtmosHttp.hint(response, start(response))}")
        val buffer = ByteArray(READ_BYTES)
        var checked = false
        while (true) {
            val read = response.read(buffer, 0, buffer.size)
            if (read < 0) break
            writer?.let { runCatching { it.write(buffer, 0, read) } }
            decrypter.feed(buffer, 0, read)
            deliver(decrypter, stream)
            // A wrong key yields garbage instead of an error: refuse it after the first
            // second of audio instead of after the whole asset.
            if (!checked && stream.frameCount >= EARLY_SAMPLES) {
                checked = true
                requireEc3(stream)
            }
        }
        if (response.length >= 0 && response.received != response.length) throw IOException("音轨下载不完整")
        decrypter.finish()
        deliver(decrypter, stream)
        requireEc3(stream)
        writer?.let { runCatching { it.commit() } }
    }

    private fun deliver(decrypter: AtmosStreamDecryptor, stream: AtmosTrackStream) {
        val chunk = decrypter.take()
        if (chunk.count > 0) stream.append(chunk.payload, 0, chunk.sizes, chunk.count)
    }

    private fun requireEc3(stream: AtmosSource) {
        if (!stream.looksLikeEc3) throw IOException("解密结果不是 E-AC-3 JOC 音轨")
    }

    private fun openAsset(url: String, headers: Map<String, String>, stream: AtmosTrackStream): AtmosHttpStream =
        http.open(url, headers).also { stream.attach(it) }

    /** Of a failed response: the first bytes of its body, for the error message. */
    private fun start(response: AtmosHttpStream): ByteArray {
        val bytes = ByteArray(4096)
        val read = runCatching { response.read(bytes, 0, bytes.size) }.getOrDefault(-1)
        return if (read <= 0) ByteArray(0) else bytes.copyOf(read)
    }

    private fun headers(): Map<String, String> = buildMap {
        put("Origin", endpoints.origin)
        put("Referer", "${endpoints.origin}/")
        put("Accept", "application/json")
        put("Authorization", "Bearer ${credentials.developerToken}")
        put("Cookie", "media-user-token=${credentials.mediaUserToken}")
        userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
    }

    /** Play assets, master playlist and the Atmos variant playlist; ends with the key and the asset URL. */
    @Throws(IOException::class)
    private fun locate(trackId: String, headers: Map<String, String>, stage: (String) -> Unit): Located {
        require(trackId.all { it.isDigit() }) { "曲目 ID 必须是数字" }

        stage("解析资产")
        val assetsUrl = buildString {
            append(endpoints.assets)
            append("?id=").append(trackId)
            append("&kind=song&includeLicenseUrls=true&hlsEncryption=CBC&hlsProfile=enhancedHls")
        }
        val rawAssetUrl = MiniJson.parse(text(http.get(assetsUrl, headers), "取资产"))
            .atPath("results", "assets", "0", "url")
            .asString()
            ?: throw AtmosUnavailableException("曲目没有可播放的资产")
        val assetUrl = HlsParser.defaultAssetUrl(rawAssetUrl)

        stage("读取主播放列表")
        val variantUri = HlsParser.atmosVariantUri(HlsParser.lines(text(http.get(assetUrl, headers), "主播放列表")))
            ?: throw AtmosUnavailableException("曲目没有杜比全景声版本")
        val variantUrl = HlsParser.resolve(assetUrl, variantUri)

        stage("读取音轨列表")
        val variant = HlsParser.lines(text(http.get(variantUrl, headers), "音轨列表"))
        val key = HlsParser.widevineKey(variant) ?: throw IOException("音轨列表中没有 Widevine 密钥")
        val songUri = HlsParser.initSegmentUri(variant) ?: throw IOException("音轨列表没有 EXT-X-MAP 资产")
        return Located(key, HlsParser.resolve(assetUrl, songUri))
    }

    private fun postLicense(challenge: ByteArray, keyUri: String, trackId: String, headers: Map<String, String>): ByteArray {
        val body = buildString {
            append("{\"challenge\":\"").append(Base64.getEncoder().encodeToString(challenge)).append("\",")
            append("\"key-system\":\"com.widevine.alpha\",")
            append("\"uri\":\"").append(MiniJsonEscape.json(keyUri)).append("\",")
            append("\"adamId\":\"").append(trackId).append("\",")
            append("\"user-initiated\":true}")
        }.toByteArray(Charsets.UTF_8)
        val response = http.post(endpoints.license, headers, "application/json", body)
        val license = MiniJson.parse(text(response, "许可申请")).atPath("license").asString()
            ?: throw IOException("许可响应中没有 license 字段")
        return try {
            Base64.getDecoder().decode(license)
        } catch (failure: IllegalArgumentException) {
            throw IOException("许可响应不是合法的 base64", failure)
        }
    }

    private fun text(response: AtmosHttpResponse, what: String): String {
        if (!response.isOk) throw IOException("$what 失败 (HTTP ${response.code})${bodyHint(response)}")
        return String(response.body, Charsets.UTF_8)
    }

    private fun bodyHint(response: AtmosHttpResponse): String {
        val snippet = String(response.body, Charsets.UTF_8).trim().take(160)
        return if (snippet.isEmpty() || snippet[0] == '<') "" else "：$snippet"
    }

    private companion object {
        /** Each read hands this much of the asset to the decryptor. */
        const val READ_BYTES = 256 * 1024

        /** A second of audio: enough to tell a wrong key from a damaged sample. */
        const val EARLY_SAMPLES = 32
    }
}

/** Minimal JSON string escaping for values this module emits. */
internal object MiniJsonEscape {
    fun json(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') append(String.format("\\u%04x", ch.code)) else append(ch)
            }
        }
    }
}
