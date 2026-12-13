package com.excent.audioenhancer.atmos

import java.io.IOException
import java.net.URI
import java.util.Base64

/** The track has no Dolby Atmos (E-AC-3 JOC) rendition: a normal fallback, not an error. */
internal class AtmosUnavailableException(message: String) : IOException(message)

/** A Widevine `#EXT-X-KEY` line: the PSSH and the license URI it was taken from. */
internal class WidevineKey(val pssh: ByteArray, val uri: String)

/**
 * Playlist helpers for the `enhancedHls` + CBC assets that AMDL consumes.
 *
 * Line matching follows `AmApi.getM4a` (Kyant0/AMDL): the Atmos rendition is the
 * `AUDIO="audio-atmos-` group of the master playlist, and the content key is the
 * Widevine `#EXT-X-KEY` whose URI is a base64 PSSH (a placeholder PSSH that
 * carries no key is skipped).
 */
internal object HlsParser {
    private const val ATMOS_GROUP = "AUDIO=\"audio-atmos-"
    private const val WIDEVINE_KEYFORMAT = "KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\""
    private const val PLACEHOLDER_PSSH = "URI=\"data:text/plain;base64,AAAAOHBzc2gAAAAA7e+LqXnWSs6jyCfc1R0h7QAAABgSEAAAAAAAAAAAczEvZTEgICBI88aJmwY=\""

    /** Rewrites `(P\d+)_([^/]+)(\.m3u8)` to the `_default` rendition, as AMDL does. */
    fun defaultAssetUrl(assetUrl: String): String =
        Regex("""(P\d+)_([^/]+)(\.m3u8)""").replace(assetUrl) { match ->
            "${match.groupValues[1]}_default${match.groupValues[3]}"
        }

    fun lines(text: String): List<String> = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

    /** Variant URI of the Atmos rendition in a master playlist, or null when there is none. */
    fun atmosVariantUri(masterLines: List<String>): String? {
        val index = masterLines.indexOfFirst { it.contains(ATMOS_GROUP) }
        if (index == -1) return null
        for (line in masterLines.drop(index + 1)) {
            if (line.startsWith("#")) continue
            return line
        }
        return null
    }

    fun widevineKey(variantLines: List<String>): WidevineKey? {
        val line = variantLines.firstOrNull { it.contains(WIDEVINE_KEYFORMAT) && !it.contains(PLACEHOLDER_PSSH) }
            ?: return null
        val uri = attribute(line, "URI") ?: return null
        val pssh = decodeDataUri(uri) ?: return null
        return WidevineKey(pssh, uri)
    }

    /** `#EXT-X-MAP:URI` of a variant playlist: the (whole-file) audio asset. */
    fun initSegmentUri(variantLines: List<String>): String? {
        val line = variantLines.firstOrNull { it.startsWith("#EXT-X-MAP:") } ?: return null
        return attribute(line, "URI")
    }

    fun resolve(base: String, reference: String): String {
        if (reference.startsWith("http://") || reference.startsWith("https://")) return reference
        val baseUri = URI(base)
        return baseUri.resolve(reference).toString()
    }

    private fun attribute(line: String, name: String): String? {
        val marker = "$name=\""
        val start = line.indexOf(marker)
        if (start == -1) return null
        val valueStart = start + marker.length
        val end = line.indexOf('"', valueStart)
        if (end == -1) return null
        return line.substring(valueStart, end)
    }

    private fun decodeDataUri(uri: String): ByteArray? {
        val comma = uri.indexOf(',')
        if (comma == -1 || !uri.startsWith("data:")) return null
        return try {
            Base64.getDecoder().decode(uri.substring(comma + 1))
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
